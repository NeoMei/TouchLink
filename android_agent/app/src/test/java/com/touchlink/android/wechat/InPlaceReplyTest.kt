package com.touchlink.android.wechat

import org.junit.Assert.*
import org.junit.Test

class InPlaceReplyTest {
    private val contact = VerifiedContactSession(
        verificationId = "local", serverVerificationId = "verified", stableContactId = "client",
        displayTitle = "客户", primaryWechatId = "account", role = ContactVerificationRole.CUSTOMER,
        windowId = 101, subscriptionId = "sub", bindingVersion = 2,
    )
    private val text = "想咨询一下营业时间"
    private val digest = VerifiedOperatorCommand.digest(text)
    private val proof = InPlaceReply(contact, 4L, 10_000L, digest, "pixels")

    @Test fun vaultRecordRequiresAnActiveContactInTheFocusedWindow() {
        val stored = contact.copy(windowId = -1)
        fun canRead(active: VerifiedContactSession?, focused: Int? = 101) =
            InPlaceReply.canReadOpenContact(stored, active, focused)
        assertTrue(canRead(contact))
        assertFalse(canRead(null))
        assertFalse(canRead(stored))
        assertFalse(canRead(contact, null))
        assertFalse(canRead(contact, 102))
        assertFalse(canRead(contact.copy(primaryWechatId = "other")))
        assertFalse(canRead(contact.copy(stableContactId = "other")))
        assertFalse(canRead(contact.copy(androidUserId = 999)))
        assertFalse(canRead(contact.copy(bindingVersion = 4)))
        assertFalse(canRead(contact.copy(role = ContactVerificationRole.MANAGER)))
        assertFalse(canRead(contact.copy(serverVerificationId = "other")))
    }

    @Test fun onlyFreshConfirmedAutoReplyBatchesRequestTheNewTail() {
        val ack = org.json.JSONObject().apply {
            put("ok", true); put("accepted", true); put("deduplicated", false)
            put("auto_reply_allowed", true); put("human_takeover", false); put("collect_only", false)
            put("role", "customer"); put("customer_ref", "stable:client")
            put("subscription_id", "sub"); put("binding_version", 2)
        }
        assertTrue(InPlaceReply.isFreshCustomerAck(ack, contact))
        for (name in ack.keys().asSequence().toList()) {
            val incomplete = org.json.JSONObject(ack.toString())
            incomplete.remove(name)
            assertFalse(name, InPlaceReply.isFreshCustomerAck(incomplete, contact))
        }
        for ((key, value) in mapOf("deduplicated" to true, "role" to "operator", "collect_only" to true,
            "human_takeover" to true, "binding_version" to 3, "customer_ref" to "stable:other")) {
            assertFalse(key, InPlaceReply.isFreshCustomerAck(org.json.JSONObject(ack.toString()).put(key,value),contact))
        }
    }

    @Test fun differentAccountCustomerWindowOrEpochCannotSkipNavigation() {
        assertTrue(proof.matches(contact, 4, 11_000, digest))
        for (other in listOf(null, contact.copy(windowId=102), contact.copy(primaryWechatId="other"),
            contact.copy(stableContactId="other"), contact.copy(displayTitle="别名"), contact.copy(cloneSlot="clone"),
            contact.copy(androidUserId=999), contact.copy(bindingVersion=3), contact.copy(subscriptionId="other"),
            contact.copy(role=ContactVerificationRole.MANAGER), contact.copy(serverVerificationId="replaced"),
            contact.copy(verificationId="new"))) {
            assertFalse(proof.matches(other, 4, 11_000, digest))
        }
        assertFalse(proof.matches(contact,5,11_000,digest))
        assertFalse(proof.matches(contact,4,9_999,digest))
        assertFalse(proof.matches(contact,4,40_001,digest))
        assertFalse(proof.matches(contact,4,11_000,null))
        assertFalse(proof.matches(contact,4,11_000,VerifiedOperatorCommand.digest(text+"呢")))
    }

    @Test fun fingerprintIncludesFirstLastAndPartialRowsAndSize() {
        val pixels = IntArray(7 * 65) { it }
        fun fingerprint(w: Int = 7, h: Int = 65) = InPlaceReply.fingerprint(w,h) { dest, y, count ->
            pixels.copyInto(dest, 0, y*w, (y+count)*w)
        }
        val initial = fingerprint()
        val route = InPlaceReply(contact, 4L, 10_000L, digest, initial)
        assertTrue(route.unchanged(fingerprint()))
        assertFalse(route.unchanged(null))
        assertFalse(route.unchanged(fingerprint(65,7)))
        for (i in listOf(0, 7*31, 7*32, 7*64, pixels.lastIndex)) {
            pixels[i]++
            assertFalse(route.unchanged(fingerprint()))
            pixels[i]--
        }
    }

    private val title = OcrLineBlock("客户", intArrayOf(447,60,549,92), confidence=0.96f)
    private val tail = OcrLineBlock(text, intArrayOf(182,851,616,881), confidence=0.96f,
        bubbleId="incoming", hasBubbleContainerProof=true, bubbleBoundsNorm=intArrayOf(151,831,641,895),
        provenBubbleSide=1)
    private val input = OcrLineBlock("按住说话",intArrayOf(365,932,599,963), confidence=0.96f)
    private val frame = WeChatOcrChatNavigator.WindowOcrFrame(101,"微信",true,emptyList(),
        listOf(title,tail,input), replyScreenDigest="pixels",readAtElapsed=10_000)
    private val nav = WeChatOcrChatNavigator

    @Test fun onlyTheAcceptedVisibleTailCanPrimeAnArrival() {
        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(frame.blocks, "客户")
        val last = parsed.items.last()
        try {
            nav.rememberArrival(frame, contact, 4, text, last)
            assertTrue(nav.recentArrival!!.matches(contact,4,11_000,digest))
            for (other in listOf(last.copy(text="另一条"), last.copy(hasBubbleContainerProof=false),
                last.copy(hasCorroboratedConfidence=false), last.copy(side=WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF))) {
                nav.rememberArrival(frame, contact, 4, text, other)
                assertNull(nav.recentArrival)
            }
            nav.rememberArrival(frame.copy(windowId=999),contact,4,text,last)
            assertNull(nav.recentArrival)
        } finally {
            nav.recentArrival = null
        }
    }

    @Test fun changedScreenRequiresAnExactLatestBubbleAndUnambiguousTitle() {
        assertTrue(nav.matchesLatestIncoming(frame,"客户",digest))
        assertFalse(nav.matchesLatestIncoming(frame,"客户",digest.reversed()))
        assertFalse(nav.matchesLatestIncoming(frame.copy(osWindowUserMatchPrimary=false),"客户",digest))
        assertFalse(nav.matchesLatestIncoming(frame.copy(blocks=listOf(title,tail.copy(text="新的消息"),input)),"客户",digest))
        assertTrue(nav.confirmedArrivalTitle(frame, "客户"))
        val weak = title.copy(confidence=0.546875f)
        fun header(b:OcrLineBlock) = nav.confirmedArrivalTitle(frame.copy(blocks=listOf(b,tail,input)), "客户")
        assertFalse(header(weak))
        assertTrue(header(weak.copy(secondaryConfidence=0.96f,secondaryText="客户")))
        assertFalse(header(weak.copy(secondaryConfidence=0.96f,secondaryText="其他")))
        assertFalse(nav.confirmedArrivalTitle(frame.copy(blocks=frame.blocks+title), "客户"))
        assertFalse(header(title.copy(text="客户(3)")))
    }

    @Test fun desktopStartsWithTheNotificationAndNeverLaunchesHomeOnSuccess() {
        val actions = mutableListOf<String>()
        fun run(available: Boolean, windows: List<String> = listOf("launcher"), eligible: Boolean = true) =
            PatrolRecovery.openFromIdle(windows, "agent", "launcher", eligible,
                openNotification = { actions.add("chat"); available }, launchHome = { actions.add("home") })
        assertTrue(run(true))
        assertEquals(listOf("chat"), actions)
        actions.clear()
        assertFalse(run(false))
        assertEquals(listOf("chat","home"), actions)
        for (windows in listOf(listOf("other"), listOf("com.oplus.multiapp"), emptyList(), listOf("launcher","other"))) {
            actions.clear()
            assertFalse(run(true, windows))
            assertTrue(actions.isEmpty())
        }
        actions.clear()
        assertFalse(run(true, eligible = false))
        assertFalse("chat" in actions)
    }

    @Test fun cachedNotificationMustBelongToThisPrimaryWechatPost() {
        fun usable(expected: Long = 9_900, at: Long = 10_000, creator: String? = WECHAT_PACKAGE, primary: Boolean = true) =
            PatrolRecovery.matchesNotificationIntent(at, 9_900, expected, creator, primary)
        assertTrue(usable())
        assertFalse(usable(9_899))
        assertFalse(usable(0))
        assertFalse(usable(at = 9_899))
        assertFalse(usable(at = 54_901))
        assertFalse(usable(creator = "other"))
        assertFalse(usable(creator = null))
        assertFalse(usable(primary = false))
    }

    @Test fun openedWindowRequiresANewIdenticalScreenshotBeforeReusingOcr() {
        fun reusable(window: Int = 101, at: Long = 14_000, pixels: String? = "pixels",
                     source: WeChatOcrChatNavigator.WindowOcrFrame = frame) =
            nav.canReuseNotificationRead(source, window, at, pixels)
        assertTrue(reusable())
        assertFalse(reusable(window = 102))
        assertFalse(reusable(at = 9_999))
        assertFalse(reusable(at = 22_001))
        assertFalse(reusable(pixels = null))
        assertFalse(reusable(pixels = "new tail"))
        assertFalse(reusable(source = frame.copy(osWindowUserMatchPrimary = false)))
        assertFalse(reusable(source = frame.copy(replyScreenDigest = null)))
        assertFalse(reusable(source = frame.copy(readAtElapsed = 0)))
    }
}
