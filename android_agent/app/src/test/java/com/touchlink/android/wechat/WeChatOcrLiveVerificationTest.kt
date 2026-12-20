package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatOcrLiveVerificationTest {

    private fun singleEmptyRootNode(): List<UiNodeSummary> = listOf(
        UiNodeSummary(
            id = 1,
            cls = "FrameLayout",
            res = "",
            text = "",
            desc = "",
            bounds = intArrayOf(0, 0, 1000, 1000),
            flags = listOf("clickable"),
        )
    )

    private fun newGuardEngine(): WeChatGuardEngine = WeChatGuardEngine(
        WeChatIsolationConfig(
            sameDeviceDualMode = true,
            csSlot = "primary",
            managerSlot = "clone",
            boundAccountName = "客服主号",
            boundWechatId = "wxid_cs_primary",
            subscriptionId = "sub_primary_1",
            bindingVersion = 2,
        )
    )

    @Test
    fun emptyAndSingleEmptyNodeA11yFailsClosedWhenUnverified() {
        val engine = newGuardEngine()
        val emptyDecision = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 77,
                nodeCount = 0,
                nodes = emptyList(),
                nowMs = 10_000L,
            )
        )
        assertFalse(emptyDecision.allowed)
        assertEquals("WECHAT_SOURCE_UNKNOWN", emptyDecision.errorCode)

        val singleNodeDecision = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 77,
                nodeCount = 1,
                nodes = singleEmptyRootNode(),
                nowMs = 10_500L,
            )
        )
        assertFalse(singleNodeDecision.allowed)
        assertEquals("WECHAT_SOURCE_UNKNOWN", singleNodeDecision.errorCode)

        engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "张三",
            nowMs = 10_600L,
        )
        val stepEmpty = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 77,
                nodeCount = 1,
                nodes = singleEmptyRootNode(),
                nowMs = 10_700L,
            )
        )
        assertFalse(stepEmpty.ok)
        assertEquals("WECHAT_PRIMARY_UNVERIFIED", stepEmpty.errorCode)
    }

    @Test
    fun fullOcrVerificationAndLiveBaselineIncrementWithStrictGuards() {
        val engine = newGuardEngine()
        val liveEngine = WeChatLiveReceptionEngine()

        val started = engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "林女士",
            nowMs = 20_000L,
        )
        assertFalse(started.ok)
        assertEquals("need_primary_me_tab", started.step)

        val wrongMe = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("微信号：wxid_other_acct", intArrayOf(220, 220, 720, 270)),
                OcrLineBlock("服务", intArrayOf(120, 420, 300, 470)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 20_100L),
        )
        assertFalse(wrongMe.ok)
        assertEquals("IN_APP_ACCOUNT_SWITCHED", wrongMe.errorCode)

        val profileAsMe = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(260, 140, 520, 200)),
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(260, 240, 700, 290)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 20_150L),
        )
        assertFalse(profileAsMe.ok)
        assertEquals("NOT_ME_TAB_SCREEN", profileAsMe.errorCode)

        val meOk = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("客服主号", intArrayOf(240, 150, 520, 205)),
                OcrLineBlock("微信号", intArrayOf(240, 220, 360, 265)),
                OcrLineBlock("wxid_cs_primary", intArrayOf(375, 220, 690, 265)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 20_200L),
        )
        assertFalse(meOk.ok)
        assertEquals("need_private_chat", meOk.step)
        assertTrue(meOk.reasonZh.contains("下一步"))
        assertTrue(engine.isOcrPrimaryVerified())

        val passiveSameWindow = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 88,
                nodeCount = 1,
                nodes = singleEmptyRootNode(),
                nowMs = 20_500L,
            )
        )
        assertTrue(passiveSameWindow.allowed)
        assertEquals(WeChatWindowSource.PRIMARY_VERIFIED, passiveSameWindow.source)
        assertEquals("wxid_cs_primary", passiveSameWindow.observedWechatId)

        engine.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 20_600L)
        val systemUiFg = engine.onForegroundOrWindowChanged(
            pkg = "com.android.systemui",
            activity = ".MediaProjectionPermissionActivity",
            windowId = 900,
            nowMs = 20_700L,
        )
        assertEquals(WeChatWindowSource.NON_WECHAT, systemUiFg.source)
        assertTrue(
            engine.restoreOcrConsentIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = 88,
                nowMs = 21_200L,
            )
        )

        val groupAnchorFail = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("VIP客户群(6)", intArrayOf(280, 55, 720, 110)),
                OcrLineBlock("你好", intArrayOf(145, 240, 400, 300)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 21_300L),
        )
        assertFalse(groupAnchorFail.ok)
        assertEquals("GROUP_CHAT_FORBIDDEN", groupAnchorFail.errorCode)

        val chatAnchorOk = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("10:05", intArrayOf(440, 160, 560, 200)),
                OcrLineBlock("请问有现货吗？", intArrayOf(150, 230, 560, 290)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 21_400L),
        )
        assertFalse(chatAnchorOk.ok)
        assertEquals("need_contact_profile", chatAnchorOk.step)
        assertTrue(chatAnchorOk.reasonZh.contains("林女士"))

        val selfProfileFail = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(280, 150, 520, 200)),
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(280, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 21_500L),
        )
        assertFalse(selfProfileFail.ok)
        assertEquals("CONTACT_IS_SELF_ACCOUNT", selfProfileFail.errorCode)

        val profileVerified = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(280, 150, 520, 200)),
                OcrLineBlock("微信号：wxid_lin_cust88", intArrayOf(280, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 21_600L),
        )
        assertTrue(profileVerified.reasonZh, profileVerified.ok)
        assertEquals("verified", profileVerified.step)
        assertEquals("wxid_lin_cust88", profileVerified.session!!.stableContactId)
        assertEquals(SOURCE_PROOF_OCR_CONTACT_PROFILE, profileVerified.session!!.sourceProof)
        val ctvPayload = profileVerified.eventPayload!!
        assertEquals(SOURCE_PROOF_OCR_CONTACT_PROFILE, ctvPayload.getString("source_proof"))
        assertEquals("primary", ctvPayload.getString("wechat_clone_slot"))
        assertEquals(0, ctvPayload.getInt("android_user_id"))
        assertTrue(ctvPayload.getBoolean("stable_contact_id_verified"))
        assertEquals("verified_device", ctvPayload.getString("identity_confidence"))

        val serverAck = JSONObject()
            .put("ok", true)
            .put("contact_verification_id", "ctv_srv_ocr_1")
            .put("subscription_id", "sub_primary_1")
            .put("binding_version", 2)
        val confirmed = engine.confirmServerContactVerification(
            localVerificationId = profileVerified.session!!.verificationId,
            serverVerificationId = serverAck.getString("contact_verification_id"),
            subscriptionId = serverAck.getString("subscription_id"),
            bindingVersion = serverAck.getInt("binding_version"),
        )
        assertNotNull(confirmed)

        val baselineInput = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 22_000L)
        val guardNow = engine.checkScreenshotAllowed(22_000L)
        val baselineRes = liveEngine.enableFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("10:05", intArrayOf(440, 160, 560, 200)),
                OcrLineBlock("请问有现货吗？", intArrayOf(150, 230, 560, 290)),
                OcrLineBlock("有现货的，今天可发", intArrayOf(340, 320, 845, 380)),
            ),
            input = baselineInput,
            guardDecision = guardNow,
            contactSession = engine.getActiveVerifiedContact(22_000L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 22_000L,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, baselineRes.status)
        assertTrue(liveEngine.isOcrMode())
        assertNull(liveEngine.peekNextPending())
        engine.markActiveContactChatEnteredFromOcr(22_000L)
        engine.setLiveReceptionContinuity(true)

        val passiveWatch = liveEngine.step(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 88,
                nodeCount = 1,
                nodes = singleEmptyRootNode(),
                nowMs = 23_000L,
            ),
            guardDecision = engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    windowId = 88,
                    nodeCount = 1,
                    nodes = singleEmptyRootNode(),
                    nowMs = 23_000L,
                )
            ),
            contactSession = engine.getActiveVerifiedContact(23_000L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 23_000L,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, passiveWatch.status)
        assertFalse(passiveWatch.contactSessionInvalidated)

        val incRes = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("10:05", intArrayOf(440, 160, 560, 200)),
                OcrLineBlock("请问有现货吗？", intArrayOf(150, 230, 560, 290)),
                OcrLineBlock("有现货的，今天可发", intArrayOf(340, 320, 845, 380)),
                OcrLineBlock("那我要两件黑色L码", intArrayOf(150, 410, 620, 470)),
                OcrLineBlock("好的马上为您登记", intArrayOf(360, 500, 845, 560)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 24_000L),
            guardDecision = engine.checkScreenshotAllowed(24_000L),
            contactSession = engine.getActiveVerifiedContact(24_000L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 24_000L,
        )
        assertEquals(1, incRes.newlyQueuedCount)
        assertEquals(1, incRes.pendingCount)
        val msg = liveEngine.peekNextPending()!!
        assertEquals("那我要两件黑色L码", msg.contentText)
        assertEquals(SOURCE_PROOF_OCR_LIVE_CHAT, msg.sourceProof)
        val wire = msg.toWirePayload()
        assertEquals(SOURCE_PROOF_OCR_LIVE_CHAT, wire.getString("source_proof"))
        assertEquals("sub_primary_1", wire.getString("subscription_id"))
        assertEquals(2, wire.getInt("binding_version"))
        assertEquals("wxid_cs_primary", wire.getString("verified_wechat_id"))
        assertEquals("wxid_lin_cust88", wire.getString("stable_contact_id"))
        assertEquals("ctv_srv_ocr_1", wire.getString("contact_verification_id"))
        assertEquals("primary", wire.getString("wechat_clone_slot"))
        assertEquals(0, wire.getInt("android_user_id"))
        assertFalse(wire.getBoolean("is_group"))

        val repeatRes = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("有现货的，今天可发", intArrayOf(340, 320, 845, 380)),
                OcrLineBlock("那我要两件黑色L码", intArrayOf(150, 410, 620, 470)),
                OcrLineBlock("好的马上为您登记", intArrayOf(360, 500, 845, 560)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 25_000L),
            guardDecision = engine.checkScreenshotAllowed(25_000L),
            contactSession = engine.getActiveVerifiedContact(25_000L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 25_000L,
        )
        assertEquals(0, repeatRes.newlyQueuedCount)

        liveEngine.onScrollEvent(scrolledUp = true, nowMs = 26_000L)
        val ocrScrolledSameTail = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("好的马上为您登记", intArrayOf(360, 240, 845, 300)),
                OcrLineBlock("上周历史询问1", intArrayOf(150, 330, 560, 390)),
                OcrLineBlock("上周历史询问2", intArrayOf(150, 420, 560, 480)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 29_500L),
            guardDecision = engine.checkScreenshotAllowed(29_500L),
            contactSession = engine.getActiveVerifiedContact(29_500L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 29_500L,
        )
        assertEquals(0, ocrScrolledSameTail.newlyQueuedCount)
        assertEquals(LiveReceptionStatus.PAUSED, ocrScrolledSameTail.status)
        assertEquals("LIVE_ANCHOR_LOST", ocrScrolledSameTail.errorCode)
        assertTrue(ocrScrolledSameTail.messageZh.contains("重新核对"))
        assertTrue(ocrScrolledSameTail.messageZh.contains("补收"))

        liveEngine.enableFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("请问有现货吗？", intArrayOf(150, 230, 560, 290)),
                OcrLineBlock("好的马上为您登记", intArrayOf(360, 320, 845, 380)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 30_000L),
            guardDecision = engine.checkScreenshotAllowed(30_000L),
            contactSession = engine.getActiveVerifiedContact(30_000L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 30_000L,
        )
        val ocrAnchorLost = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("完全不重合的历史消息", intArrayOf(150, 240, 580, 300)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 31_000L),
            guardDecision = engine.checkScreenshotAllowed(31_000L),
            contactSession = engine.getActiveVerifiedContact(31_000L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 31_000L,
        )
        assertEquals(0, ocrAnchorLost.newlyQueuedCount)
        assertEquals(LiveReceptionStatus.PAUSED, ocrAnchorLost.status)
        assertEquals("LIVE_ANCHOR_LOST", ocrAnchorLost.errorCode)
        assertTrue(ocrAnchorLost.messageZh.contains("重新核对"))
        assertTrue(ocrAnchorLost.messageZh.contains("补收"))
    }

    @Test
    fun ocrConsentAndLiveSessionInvalidateOnLockCloneAndWindowChange() {
        val engine = newGuardEngine()
        val liveEngine = WeChatLiveReceptionEngine()

        engine.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "张三", nowMs = 30_000L)
        engine.stepContactVerificationFromOcr(
            listOf(
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 720, 270)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 55, nowMs = 30_100L),
        )
        engine.beginOcrConsentSuspension(expectedWindowId = 55, nowMs = 30_200L)
        assertFalse(
            engine.restoreOcrConsentIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信(分身)",
                windowId = 55,
                nowMs = 30_300L,
            )
        )

        engine.stepContactVerificationFromOcr(
            listOf(
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 720, 270)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 55, nowMs = 31_000L),
        )
        engine.beginOcrConsentSuspension(expectedWindowId = 55, nowMs = 31_100L)
        assertFalse(
            engine.restoreOcrConsentIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = 99,
                nowMs = 31_200L,
            )
        )

        engine.stepContactVerificationFromOcr(
            listOf(
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 720, 270)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 55, nowMs = 32_000L),
        )
        engine.beginOcrConsentSuspension(expectedWindowId = 55, nowMs = 32_100L)
        engine.onScreenLockedOrOff()
        assertFalse(
            engine.restoreOcrConsentIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = 55,
                nowMs = 32_200L,
            )
        )

        val lockDenied = liveEngine.enableFromOcr(
            ocrBlocks = listOf(OcrLineBlock("张三", intArrayOf(380, 55, 620, 110))),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 55, nowMs = 32_300L),
            guardDecision = GuardDecision(allowed = false, errorCode = "WECHAT_SOURCE_UNKNOWN"),
            contactSession = null,
            wsOnline = true,
            screenUnlocked = false,
            nowMs = 32_300L,
        )
        assertEquals("SCREEN_LOCKED", lockDenied.errorCode)
    }
}
