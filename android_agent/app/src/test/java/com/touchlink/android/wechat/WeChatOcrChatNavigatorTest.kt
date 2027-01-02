package com.touchlink.android.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatOcrChatNavigatorTest {
    @Test fun reconcileArrivalNeedsUniqueCorroboratedTitleAndExactInbound() {
        val name = "客户"
        val text = "这是刚刚到达的测试消息"
        val digest = VerifiedOperatorCommand.digest(text)
        val title = blk(name,447,60,549,92).copy(confidence=.61f,secondaryText=name,secondaryConfidence=.99f)
        val tail = blk(text,182,851,616,881).copy(bubbleId="incoming", hasBubbleContainerProof=true,
            bubbleBoundsNorm=intArrayOf(151,831,641,895), provenBubbleSide=1)
        val screen = frameOf(title, tail, blk("按住说话",365,932,599,963))
        fun matches(frame: WeChatOcrChatNavigator.WindowOcrFrame = screen, proof: String? = digest) =
            WeChatOcrChatNavigator.reconcileArrival(frame, name, proof)
        assertTrue(matches())
        assertFalse(matches(proof=null))
        assertFalse(matches(proof=digest.reversed()))
        assertFalse(matches(screen.copy(osWindowUserMatchPrimary=false)))
        assertFalse(matches(screen.copy(blocks=screen.blocks + title)))
        assertFalse(matches(frameOf(title.copy(secondaryText="其他"),tail)))
        assertFalse(matches(frameOf(title.copy(secondaryText=""),tail)))
        assertFalse(matches(frameOf(title.copy(text="客户(3)"),tail)))
        assertFalse(matches(frameOf(title,tail.copy(text=text+"改"))))
        assertFalse(matches(frameOf(title,tail.copy(provenBubbleSide=2))))
        assertFalse(matches(frameOf(title,tail.copy(hasBubbleContainerProof=false))))
    }

    @Test fun reconcileUsesOnlyExactCorroboratedNonBubbleLabels() {
        val b = blk("客户", 182, 460, 271, 483)
        val low = b.copy(confidence = 0.61f)
        fun usable(row: OcrLineBlock) = WeChatOcrChatNavigator.reconcileHomeLabel(row, "客户")
        assertTrue(usable(b))
        assertFalse(usable(low))
        assertTrue(usable(low.copy(secondaryText = "客户", secondaryConfidence = .99f)))
        assertFalse(usable(b.copy(secondaryText = "另一个客户", secondaryConfidence = .99f)))
        assertFalse(usable(b.copy(provenBubbleSide = 1)))
        assertFalse(usable(b.copy(hasBubbleContainerProof = true)))
        assertFalse(usable(b.copy(text = "客户(3)")))
    }

    @Test fun recentMiniProgramDrawerIsNotAChatOrATabTarget() {
        val nav = WeChatOcrChatNavigator
        val drawer = frameOf(
            blk("最近使用的小程序", 41, 211, 322, 237),
            blk("微信", 450, 943, 539, 969),
        ).copy(activity = "com.tencent.mm.ui.LauncherUI")
        assertTrue(nav.isMiniProgramDrawer(drawer.blocks))
        assertTrue(nav.classifyScreen(drawer) is WeChatOcrChatNavigator.PrimaryScreenKind.SubPage)
        assertEquals(null, nav.homeUnreadTab(drawer.blocks))
        val tabs = listOf(blk("微信", 92, 951, 159, 977), blk("通讯录", 325, 951, 418, 977),
            blk("发现", 594, 951, 654, 977), blk("我", 856, 951, 891, 977))
        val home = listOf(blk("微信(8)", 440, 65, 560, 92)) + tabs
        assertFalse(nav.isMiniProgramDrawer(home + drawer.blocks.first()))
        assertEquals(tabs.first(), nav.homeUnreadTab(home))
        assertEquals(null, nav.homeUnreadTab(home + tabs.first()))
        assertEquals(null, nav.homeUnreadTab(home.drop(2)))
        assertEquals(null, nav.homeUnreadTab(home.drop(2) + tabs.first().copy(confidence = 0.25f)))
        assertTrue(nav.classifyScreen(drawer.copy(blocks = drawer.blocks + home)) is
            WeChatOcrChatNavigator.PrimaryScreenKind.SubPage)
        assertEquals(null, nav.homeUnreadTab(drawer.blocks + home))
    }


    private fun oldList(title: String = "微信（3）") = frameOf(
        blk(title, 440, 66, 560, 94),
        blk("服务通知", 180, 122, 352, 148),
        blk("22:38", 840, 120, 939, 145),
        blk("微信", 92, 951, 159, 977), blk("通讯录", 325, 951, 418, 977),
        blk("发现", 594, 951, 654, 977), blk("我", 856, 951, 891, 977),
    ).copy(activity = "com.tencent.mm.ui.LauncherUI")

    @Test fun offscreenUnreadChecksRecentRowsBeforeCyclingAndReturnsAtEnd() {
        val f = oldList()
        val jumps = WeChatOcrChatNavigator.HomeUnreadJumps()
        fun step(ms: Long): String? {
            jumps.observe(f.windowId, 3)
            return jumps.takeTarget(f, ms)?.text
        }
        assertEquals("微信（3）", step(10_000))
        assertEquals(null, step(10_500))
        repeat(4) { assertEquals("微信", step(14_000L + it * 4000)) }
        assertEquals("微信（3）", step(30_000))
        assertEquals(null, step(35_000))
        assertEquals(null, step(100_000))
        jumps.observe(f.windowId, 4)
        assertEquals("微信(4)", jumps.takeTarget(oldList("微信(4)"), 101_000)?.text)
        jumps.cancel()
        assertEquals(null, jumps.takeTarget(f, 106_000))
    }

    @Test fun recentRowsTitleRejectsUncertainOrNonHomeTargets() {
        val f = oldList()
        val b = f.blocks
        val nav = WeChatOcrChatNavigator
        fun title(rows: List<OcrLineBlock>) = nav.recentRowsTitle(f.copy(blocks = rows))
        assertEquals(b.first(), title(b))
        val split = listOf(blk("微信", 410, 66, 495, 94), blk("（3）", 497, 66, 566, 94)) + b.drop(1)
        assertEquals(3, nav.parseTopWeChatUnreadCount(split))
        assertEquals(split.first(), title(split))
        assertEquals(null, title(b + b.first()))
        assertEquals(null, title(b + blk("16个置顶聊天", 146, 175, 430, 204)))
        assertEquals(null, title(b.take(5) + b.first().copy(text = "最近使用的小程序")))
        assertEquals(null, title(b.filterNot { it.text == "微信" }))
        assertEquals(null, title(b + blk("朋友圈", 340, 300, 450, 328)))
        assertEquals(null, nav.recentRowsTitle(f.copy(osWindowUserMatchPrimary = false)))
        assertEquals(null, nav.recentRowsTitle(f.copy(activity = "com.tencent.mm.plugin.fts.ui.FTSMainUI")))
        for (bad in listOf(
            b.first().copy(confidence = .2f),
            b.first().copy(secondaryText = "联系人", secondaryConfidence = .99f),
            b.first().copy(hasBubbleContainerProof = true),
            blk("微信(3)", 10, 60, 126, 86), blk("微信(3)", 429, 113, 561, 144),
            blk("微信(3)", 438, 0, 566, 24), blk("微信消息", 440, 66, 560, 92),
        )) assertEquals(null, title(listOf(bad) + b.drop(1)))
    }

    @Test fun alreadyRecentListKeepsNativeUnreadNavigationBounded() {
        val f = oldList()
        val anchored = f.copy(blocks = f.blocks + blk("16个置顶聊天", 146, 175, 430, 204))
        val jumps = WeChatOcrChatNavigator.HomeUnreadJumps()
        jumps.observe(f.windowId, 3)
        repeat(4) { assertEquals("微信", jumps.takeTarget(anchored, 10_000L + it * 4_000)?.text) }
        assertEquals(null, jumps.takeTarget(anchored, 30_000))
        jumps.reset()
        jumps.observe(f.windowId, 3)
        assertEquals("微信（3）", jumps.takeTarget(f, 35_000)?.text)
    }

    @Test fun jumpNeverCarriesOverToAnotherWindowOrAnEmptyUnreadList() {
        val f = oldList()
        val jumps = WeChatOcrChatNavigator.HomeUnreadJumps()
        jumps.observe(f.windowId, 3)
        assertEquals(null, jumps.takeTarget(f.copy(windowId = 77), 12_000))
        jumps.observe(f.windowId, 0)
        assertEquals(null, jumps.takeTarget(oldList("微信"), 18_000))
        jumps.observe(f.windowId, 3)
        jumps.cancel()
        jumps.observe(f.windowId, 3)
        assertEquals(null, jumps.takeTarget(f, 25_000))
    }

    private fun blk(text: String, left: Int, top: Int, right: Int, bottom: Int): OcrLineBlock {
        return OcrLineBlock(
            text = text,
            boundsNorm = intArrayOf(left, top, right, bottom),
            confidence = 0.96f,
        )
    }

    private fun frameOf(vararg blocks: OcrLineBlock): WeChatOcrChatNavigator.WindowOcrFrame {
        return WeChatOcrChatNavigator.WindowOcrFrame(
            windowId = 101,
            windowTitle = "微信",
            osWindowUserMatchPrimary = true,
            visibleWindows = emptyList(),
            blocks = blocks.toList(),
        )
    }

    @Test
    fun classifyScreenDistinguishesHomeListOtherMainTabAndSearchPage() {
        val homeFrame = frameOf(
            blk("微信(1)", 60, 55, 220, 95),
            blk("酷客", 190, 210, 320, 250),
            blk("请问蓝色衬衣有货吗", 190, 260, 560, 295),
            blk("微信", 90, 935, 165, 970),
            blk("通讯录", 335, 935, 420, 970),
            blk("发现", 585, 935, 660, 970),
            blk("我", 845, 935, 895, 970),
        )
        val homeKind = WeChatOcrChatNavigator.classifyScreen(homeFrame)
        assertTrue("Expected HomeList but got $homeKind", homeKind is WeChatOcrChatNavigator.PrimaryScreenKind.HomeList)

        val meFrame = frameOf(
            blk("梅雪峰", 260, 175, 420, 220),
            blk("微信号：neomei", 260, 235, 520, 270),
            blk("服务", 160, 380, 260, 415),
            blk("设置", 160, 680, 260, 715),
            blk("微信", 90, 935, 165, 970),
            blk("通讯录", 335, 935, 420, 970),
            blk("发现", 585, 935, 660, 970),
            blk("我", 845, 935, 895, 970),
        )
        val meKind = WeChatOcrChatNavigator.classifyScreen(meFrame)
        assertTrue("Expected OtherMainTab on Me screen but got $meKind", meKind is WeChatOcrChatNavigator.PrimaryScreenKind.OtherMainTab)

        val searchFrame = frameOf(
            blk("quukk2026", 150, 58, 520, 95),
            blk("取消", 865, 58, 955, 95),
            blk("联系人", 80, 170, 180, 205),
            blk("酷客", 200, 230, 330, 270),
        )
        val searchKind = WeChatOcrChatNavigator.classifyScreen(searchFrame)
        assertTrue("Expected SearchPage but got $searchKind", searchKind is WeChatOcrChatNavigator.PrimaryScreenKind.SearchPage)
    }

    @Test
    fun sendPreparationOnlyUsesCurrentUniqueCustomerProof() {
        val proof = VerifiedOperatorCommand.digest("新的来信")
        val seed = ManagedPermanentContactSeed("v","id","客户","customer")
        val req = PreparePrivateChatRequest("sub",2,"owner","id","客户",ContactVerificationRole.CUSTOMER)
        val profile = WeChatManagedProfileState(active=true, subscriptionId="sub", bindingVersion=2,
            cloneSlot="primary", wechatId="owner", permanentVerifiedContacts=listOf(seed),
            knownContactTailDigests=mapOf("id" to proof))
        fun check(p:WeChatManagedProfileState=profile,r:PreparePrivateChatRequest=req,v:String="v") =
            WeChatOcrChatNavigator.preparationProof(p,r,v)
        assertEquals(proof,check())
        assertEquals(null,check(profile.copy(cloneSlot="clone")))
        assertEquals(null,check(profile.copy(bindingVersion=3)))
        assertEquals(null,check(profile.copy(wechatId="other")))
        assertEquals(null,check(profile.copy(needsUnreadReconcile=true)))
        assertEquals(null,check(profile.copy(permanentVerifiedContacts=listOf(seed,seed.copy(stableContactId="other")))))
        assertEquals(null,check(r=req.copy(role=ContactVerificationRole.MANAGER)))
        assertEquals(null,check(v="other"))
    }

    @Test
    fun liveProofRequiresMatchingChatAndWindowInBothCaptures() {
        val text = "这是刚刚到达的测试消息"
        val digest = VerifiedOperatorCommand.digest(text)
        val title = blk("客户", 447, 60, 549, 92)
        val tail = blk(text, 182, 851, 616, 881).copy(
            bubbleId="incoming", hasBubbleContainerProof=true,
            bubbleBoundsNorm=intArrayOf(151,831,641,895), provenBubbleSide=1,
        )
        val chrome = blk("按住说话",365,932,599,963)
        val screen = frameOf(title, tail, chrome)
        fun matches(next: WeChatOcrChatNavigator.WindowOcrFrame, proof:String?=digest) =
            WeChatOcrChatNavigator.confirmedSearchArrival(screen, next, "客户",proof)
        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(screen.blocks, "客户")
        assertTrue(parsed.toString(),matches(screen))
        val avatar = blk("图",32,800,128,845)
        val incoming = tail.copy(boundsNorm=intArrayOf(189,810,812,830), bubbleBoundsNorm=intArrayOf(155,795,835,846))
        val withAvatar = frameOf(title,avatar,incoming,chrome)
        val real = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(withAvatar.blocks, "客户")
        assertTrue(real.items.any { it.bounds.contentEquals(avatar.boundsNorm) })
        assertTrue(WeChatOcrChatNavigator.confirmedSearchArrival(withAvatar,withAvatar,"客户",digest))
        assertFalse(WeChatOcrChatNavigator.confirmedSearchArrival(withAvatar,
            frameOf(title,avatar,incoming,blk("后来一条",187,846,520,868),chrome),"客户",digest))
        val weak = title.copy(confidence=0.546875f)
        assertTrue(matches(frameOf(weak.copy(secondaryText="客户",secondaryConfidence=0.96f),tail,chrome)))
        assertFalse(matches(frameOf(weak.copy(secondaryText="其他",secondaryConfidence=0.96f),tail,chrome)))
        assertFalse(matches(frameOf(weak,tail,chrome)))
        assertFalse(matches(screen.copy(windowId=125)))
        assertFalse(matches(screen.copy(osWindowUserMatchPrimary=false)))
        val shifted = tail.copy(boundsNorm=intArrayOf(182,835,616,865))
        assertFalse(matches(frameOf(title,shifted,chrome)))
        assertFalse(matches(frameOf(title.copy(text="其他"),tail,chrome)))
        assertFalse(matches(screen,null))
        assertFalse(matches(screen,digest.reversed()))
        assertFalse(matches(frameOf(title,tail.copy(text=text+"新"),chrome)))
        assertFalse(matches(frameOf(title,tail.copy(provenBubbleSide=2),chrome)))
    }

    @Test
    fun classifyScreenRecognizesPrivateChatTitle() {
        val chatFrame = frameOf(
            blk("<", 40, 58, 90, 95),
            blk("点点", 160, 58, 290, 96),
            blk("...", 900, 58, 960, 95),
            blk("22:30", 455, 180, 545, 210),
            blk("接管 H01", 175, 340, 390, 395),
        )
        val chatKind = WeChatOcrChatNavigator.classifyScreen(chatFrame)
        assertTrue("Expected PrivateChat but got $chatKind", chatKind is WeChatOcrChatNavigator.PrimaryScreenKind.PrivateChat)
        assertEquals("点点", (chatKind as WeChatOcrChatNavigator.PrimaryScreenKind.PrivateChat).chatTitle)
    }

    @Test
    fun homePreviewMatchesTailHandlesUnreadCountSpacesAndTruncation() {
        assertTrue(
            WeChatOcrChatNavigator.homePreviewMatchesTail(
                "[2条] 怎么没回音呢？ 人在吗？",
                "怎么没回音呢？人在吗？",
            )
        )
        assertTrue(
            WeChatOcrChatNavigator.homePreviewMatchesTail(
                "您好，我在的，请问有什么可以...",
                "您好，我在的，请问有什么可以帮您处理？",
            )
        )
        assertFalse(
            WeChatOcrChatNavigator.homePreviewMatchesTail(
                "怎么没回音呢？ 人在吗？",
                "谢谢分享",
            )
        )
    }

    @Test
    fun namedNotificationsNeverOverrideTheTitleWithAGroupMemberOrQuotedSender() {
        val title = "项目讨论"
        for (body in listOf("客户: 你好", "[2条] 客户：@值班 你好", "上一条\n客户: 你好")) {
            assertEquals(listOf(title), WeChatOcrChatNavigator.extractNotificationSenderCandidates(title, body))
        }
        assertEquals(listOf("客户"), WeChatOcrChatNavigator.extractNotificationSenderCandidates("[2条] 客户", "同事: 好"))
    }

    @Test
    fun extractNotificationSenderCandidatesHandlesCountPrefixAndBundledWeChatText() {
        assertEquals(
            listOf("酷客"),
            WeChatOcrChatNavigator.extractNotificationSenderCandidates("[2条] 酷客", "怎么没回音呢？"),
        )
        assertEquals(
            listOf("酷客"),
            WeChatOcrChatNavigator.extractNotificationSenderCandidates("微信", "[2条] 酷客: 怎么没回音呢？人在吗？"),
        )
        assertTrue(
            WeChatOcrChatNavigator.extractNotificationSenderCandidates("酷客服务群(8)", "张三: 你好").isEmpty()
        )
    }

    @Test
    fun isFreshClockRowTimeAdvanceDetectsSameTextNewMessageTimestampJump() {
        assertTrue(WeChatOcrChatNavigator.isFreshClockRowTimeAdvance("昨天", "00:35"))
        assertTrue(WeChatOcrChatNavigator.isFreshClockRowTimeAdvance("00:21", "00:35"))
        assertTrue(WeChatOcrChatNavigator.isFreshClockRowTimeAdvance("上午 10:12", "下午 2:05"))
        assertFalse(WeChatOcrChatNavigator.isFreshClockRowTimeAdvance("00:35", "00:35"))
        assertFalse(WeChatOcrChatNavigator.isFreshClockRowTimeAdvance("23:58", "昨天"))
        assertFalse(WeChatOcrChatNavigator.isFreshClockRowTimeAdvance(null, "00:35"))
    }

    @Test
    fun collectNewInboundBubblesCapturesMultiBubbleBurstAndRepeatTextAfterSelfReply() {
        fun left(txt: String, top: Int) = WeChatChatBackfillVerifier.ParsedChatItem(
            text = txt,
            side = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND,
            msgType = "text",
            sectionTimeHint = "",
            bounds = intArrayOf(60, top, 520, top + 40),
            isSystemNotice = false,
        )
        fun right(txt: String, top: Int) = WeChatChatBackfillVerifier.ParsedChatItem(
            text = txt,
            side = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF,
            msgType = "text",
            sectionTimeHint = "",
            bounds = intArrayOf(220, top, 820, top + 40),
            isSystemNotice = false,
        )

        val bubbles = listOf(
            left("怎么没回音呢？人在吗？", 100),
            right("在的，酷客！我能看到你的消息，有什么想咨询的随时发我。", 220),
            left("你终于回来了", 360),
            left("在吗", 450),
            left("怎么又没反应了？你到底是人？", 540),
        )

        // 1. Even while already sitting inside PrivateChat (hasExplicitUnreadTrigger = false),
        // ALL 3 inbound bubbles below our green RIGHT_SELF reply are collected in order!
        val firstBatch = WeChatOcrChatNavigator.collectNewInboundBubblesFromPrivateChat(
            visibleBubbles = bubbles,
            knownAnchors = listOf("在的，酷客！我能看到你的消息，有什么想咨询的随时发我。"),
            deliveredNormKeys = emptySet(),
            lastDeliveredRightSelfPair = null,
            hasExplicitUnreadTrigger = false,
            unreadCountHint = 0,
        )
        assertEquals(
            listOf("你终于回来了", "在吗", "怎么又没反应了？你到底是人？"),
            firstBatch.map { it.text },
        )

        // 2. Once those 3 are ACKed (trackedCount = 3), re-polling the exact same screen emits 0 duplicates.
        val deliveredSet = firstBatch.map { it.normKey }.toSet()
        val trackedPair = firstBatch.last().rightSelfAnchorKey to firstBatch.last().occurrenceAfterRightSelf
        val duplicatePoll = WeChatOcrChatNavigator.collectNewInboundBubblesFromPrivateChat(
            visibleBubbles = bubbles,
            knownAnchors = listOf(firstBatch.last().text),
            deliveredNormKeys = deliveredSet,
            lastDeliveredRightSelfPair = trackedPair,
            hasExplicitUnreadTrigger = false,
            unreadCountHint = 0,
        )
        assertTrue(duplicatePoll.isEmpty())

        // 3. Customer sends a 4th message with identical short text "在吗" -> trackedCount=3 < 4 catches it!
        val withRepeat = bubbles + left("在吗", 630)
        val repeatBatch = WeChatOcrChatNavigator.collectNewInboundBubblesFromPrivateChat(
            visibleBubbles = withRepeat,
            knownAnchors = listOf(firstBatch.last().text),
            deliveredNormKeys = deliveredSet,
            lastDeliveredRightSelfPair = trackedPair,
            hasExplicitUnreadTrigger = false,
            unreadCountHint = 0,
        )
        assertEquals(listOf("在吗"), repeatBatch.map { it.text })
        assertEquals(4, repeatBatch.single().occurrenceAfterRightSelf)
    }

    @Test
    fun collectNewInboundBubblesCatchesSandwichedBurstAboveTrailingSelfReply() {
        fun left(txt: String, top: Int) = WeChatChatBackfillVerifier.ParsedChatItem(
            text = txt,
            side = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND,
            msgType = "text",
            sectionTimeHint = "",
            bounds = intArrayOf(60, top, 520, top + 36),
            isSystemNotice = false,
        )
        fun right(txt: String, top: Int) = WeChatChatBackfillVerifier.ParsedChatItem(
            text = txt,
            side = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF,
            msgType = "text",
            sectionTimeHint = "",
            bounds = intArrayOf(220, top, 820, top + 50),
            isSystemNotice = false,
        )

        val screenAfterSend = listOf(
            right("收到，我在线，回复正常～", 220),
            left("快速消息回复测试 1", 400),
            left("快速消息回复测试 2", 455),
            left("快速消息回复测试 3", 515),
            left("快速消息回复测试 4", 575),
            left("快速消息回复测试 5", 635),
            left("快速消息回复测试 6", 695),
            left("快速消息回复测试 7", 755),
            right("收到「快速消息回复测试 5」，回复正常～", 820),
        )

        // Messages 1..5 were already uploaded before our reply landed at y=820; 6 & 7 must still be caught!
        val delivered1to5 = (1..5).map { WeChatOcrChatNavigator.normalizeBubbleKey("快速消息回复测试 $it") }.toSet()
        val caught = WeChatOcrChatNavigator.collectNewInboundBubblesFromPrivateChat(
            visibleBubbles = screenAfterSend,
            knownAnchors = listOf("快速消息回复测试 5"),
            deliveredNormKeys = delivered1to5,
            verifiedSentSelfReplies = listOf(screenAfterSend.last().text),
            lastDeliveredRightSelfPair = null,
            hasExplicitUnreadTrigger = false,
            unreadCountHint = 0,
        )
        assertEquals(listOf("快速消息回复测试 6", "快速消息回复测试 7"), caught.map { it.text })

        // Re-polling after 6 & 7 are ACKed must emit 0 duplicates.
        val deliveredAll = delivered1to5 + caught.map { it.normKey }.toSet()
        val repoll = WeChatOcrChatNavigator.collectNewInboundBubblesFromPrivateChat(
            visibleBubbles = screenAfterSend,
            knownAnchors = listOf("快速消息回复测试 7"),
            deliveredNormKeys = deliveredAll,
            lastDeliveredRightSelfPair = null,
            hasExplicitUnreadTrigger = false,
            unreadCountHint = 0,
        )
        assertTrue(repoll.isEmpty())

        // Cold-start screen with no matching anchor inside the slice must NOT replay history.
        val cold = WeChatOcrChatNavigator.collectNewInboundBubblesFromPrivateChat(
            visibleBubbles = screenAfterSend,
            knownAnchors = emptyList(),
            deliveredNormKeys = emptySet(),
            lastDeliveredRightSelfPair = null,
            hasExplicitUnreadTrigger = false,
            unreadCountHint = 0,
        )
        assertTrue(cold.isEmpty())

        // Even when prior anchor 6 had OCR noise ("快遠消息回复测试 6") and current screen reads clean 6,
        // fuzzy matching must anchor at 6 and emit only 7 & 8 (no re-emission of 3..6).
        val screenWith8 = listOf(
            right("收到，我在线，回复正常～", 220),
            left("快速消息回复测试 1", 340),
            left("快速消息回复测试 2", 400),
            left("快速消息回复测试 3", 460),
            left("快速消息回复测试 4", 520),
            left("快速消息回复测试 5", 580),
            left("快速消息回复测试 6", 640),
            left("快速消息回复测试 7", 700),
            left("快速消息回复测试 8", 760),
            right("您刚连发的快速消息回复测试 1～6 都收到了", 820),
        )
        val noisyDelivered1to6 = setOf(
            WeChatOcrChatNavigator.normalizeBubbleKey("快速消息回复测试1"),
            WeChatOcrChatNavigator.normalizeBubbleKey("快速消息回复测试 2"),
            WeChatOcrChatNavigator.normalizeBubbleKey("快速消息回复測试 3"),
            WeChatOcrChatNavigator.normalizeBubbleKey("快速遠消息回复测试 4"),
            WeChatOcrChatNavigator.normalizeBubbleKey("|快速連消息回复测试5"),
            WeChatOcrChatNavigator.normalizeBubbleKey("快遠消息回复测试 6"),
        )
        val caughtAfterNoisyAnchor = WeChatOcrChatNavigator.collectNewInboundBubblesFromPrivateChat(
            visibleBubbles = screenWith8,
            knownAnchors = listOf("快遠消息回复测试 6"),
            deliveredNormKeys = noisyDelivered1to6,
            verifiedSentSelfReplies = listOf(screenWith8.last().text),
            lastDeliveredRightSelfPair = null,
            hasExplicitUnreadTrigger = false,
            unreadCountHint = 0,
        )
        assertEquals(listOf("快速消息回复测试 7", "快速消息回复测试 8"), caughtAfterNoisyAnchor.map { it.text })
    }

    @Test
    fun bubblesMatchFuzzyToleratesOcrTyposButRejectsDifferentNumbers() {
        assertTrue(WeChatOcrChatNavigator.bubblesMatchFuzzy("快速消息回复測试 3", "快速消息回复测试 3"))
        assertTrue(WeChatOcrChatNavigator.bubblesMatchFuzzy("快速遠消息回复测试 4", "快速消息回复测试 4"))
        assertTrue(WeChatOcrChatNavigator.bubblesMatchFuzzy("|快速連消息回复测试5", "快速消息回复测试 5"))
        assertTrue(WeChatOcrChatNavigator.bubblesMatchFuzzy("快遠消息回复测试 6", "快速消息回复测试 6"))
        assertTrue(WeChatOcrChatNavigator.bubblesMatchFuzzy("回复測试 2", "回复测试 2"))
        assertFalse(WeChatOcrChatNavigator.bubblesMatchFuzzy("快速消息回复测试 1", "快速消息回复测试 2"))
        assertFalse(WeChatOcrChatNavigator.bubblesMatchFuzzy("回复测试 1", "回复测试 2"))
        assertFalse(WeChatOcrChatNavigator.bubblesMatchFuzzy("快速消息回复测试 6", "快速消息回复测试 7"))
        assertFalse(WeChatOcrChatNavigator.bubblesMatchFuzzy("你好", "在吗"))
    }

    @Test
    fun homeListOffscreenHelpersParseUnreadCountAndDetectExpandedPinnedFold() {
        assertEquals(
            9,
            WeChatOcrChatNavigator.parseTopWeChatUnreadCount(
                listOf(blk("微信(9)", 380, 55, 620, 95)),
            ),
        )
        assertEquals(
            0,
            WeChatOcrChatNavigator.parseTopWeChatUnreadCount(
                listOf(blk("微信", 420, 55, 580, 95)),
            ),
        )
        assertEquals(
            null,
            WeChatOcrChatNavigator.parseTopWeChatUnreadCount(
                listOf(blk("酷客", 420, 55, 580, 95)),
            ),
        )
        // Collapsed pinned fold near top (y=360) must NOT be treated as expanded.
        val collapsedBlocks = listOf(
            blk("Mac已登录", 180, 125, 420, 155),
            blk("折叠置顶聊天", 180, 355, 460, 390),
        )
        assertEquals(null, WeChatOcrChatNavigator.findExpandedPinnedFoldRow(collapsedBlocks))
        assertTrue(WeChatOcrChatNavigator.hasHomeListTopAnchor(collapsedBlocks))

        // Expanded pinned fold pushed down to y=865 (as observed in really-top-2112.png) MUST be detected.
        val expandedBlocks = listOf(
            blk("Mac已登录", 180, 125, 420, 155),
            blk("折叠置顶聊天", 180, 850, 460, 882),
        )
        val foldBounds = WeChatOcrChatNavigator.findExpandedPinnedFoldRow(expandedBlocks)
        assertTrue(foldBounds != null && foldBounds[1] == 850)

        // Scrolled-down list without Mac已登录 or 折叠置顶聊天 near top.
        val scrolledBlocks = listOf(
            blk("微信(9)", 380, 55, 620, 95),
            blk("腾讯新闻", 180, 180, 420, 215),
        )
        assertFalse(WeChatOcrChatNavigator.hasHomeListTopAnchor(scrolledBlocks))
    }

    @Test
    fun officialAccountsFeedClassifiesAsSubPageNotPrivateChat() {
        val blocks = listOf(
            blk("公众号", 420, 55, 580, 95),
            blk("17条新通知", 400, 130, 620, 162),
            blk("更多消息 >", 414, 433, 580, 448),
            blk("直击上海海思首届开发者大会", 47, 577, 598, 598),
            blk("智东西", 62, 727, 159, 742),
            blk("体能赛道可能才刚刚开始", 541, 789, 612, 807),
        )
        val frame = WeChatOcrChatNavigator.WindowOcrFrame(
            windowId = 77,
            windowTitle = "微信",
            osWindowUserMatchPrimary = true,
            visibleWindows = emptyList(),
            blocks = blocks,
            topHeaderCleanZeroUnread = false,
        )
        val kind = WeChatOcrChatNavigator.classifyScreen(frame)
        assertTrue("Expected SubPage for 公众号 feed, got $kind", kind is WeChatOcrChatNavigator.PrimaryScreenKind.SubPage)
    }

    @Test
    fun wrappedSelfReplyEchoFilterMatchesOcrNoisyTailsWithoutDroppingCustomerMessages() {
        val recentSelf = listOf(
            "收到，这条也马上接上了～反应正常，您继续发，我接着测！",
            "明白，您主要想测我的连续对话和上下文衔接能力。刚才几条我都收到了，目前能正常承接前面的内容。您继续发，我接着测～",
        )
        assertTrue(WeChatOcrChatNavigator.isLikelyWrappedSelfReplyEcho("|常,您继续发,我接看测!", recentSelf))
        assertTrue(WeChatOcrChatNavigator.isLikelyWrappedSelfReplyEcho("|常,您继续发,我接按着测!", recentSelf))
        assertTrue(WeChatOcrChatNavigator.isLikelyWrappedSelfReplyEcho("|容。您继续发,我接着测~", recentSelf))
        assertFalse(WeChatOcrChatNavigator.isLikelyWrappedSelfReplyEcho("再接一条", recentSelf))
        assertFalse(WeChatOcrChatNavigator.isLikelyWrappedSelfReplyEcho("看一下你的反应速度", recentSelf))
        assertFalse(WeChatOcrChatNavigator.isLikelyWrappedSelfReplyEcho("测试一下 2", recentSelf))
        assertFalse(WeChatOcrChatNavigator.isLikelyWrappedSelfReplyEcho("就是想看看你的连续对话的能力", recentSelf))
    }

    @Test
    fun collectNewInboundBubblesDoesNotReplayOnSingleCharOcrJitterAfterSelfAnchor() {
        val visible = listOf(
            WeChatChatBackfillVerifier.ParsedChatItem(
                side = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF,
                text = "收到，请继续发测试消息",
                msgType = "text",
                sectionTimeHint = "",
                bounds = intArrayOf(400, 300, 880, 350),
                isSystemNotice = false,
            ),
            WeChatChatBackfillVerifier.ParsedChatItem(
                side = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND,
                text = "W蒂蒂不想谈恋爱",
                msgType = "text",
                sectionTimeHint = "",
                bounds = intArrayOf(170, 500, 500, 540),
                isSystemNotice = false,
            ),
            WeChatChatBackfillVerifier.ParsedChatItem(
                side = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND,
                text = "请确认没有错别字",
                msgType = "text",
                sectionTimeHint = "",
                bounds = intArrayOf(189, 870, 675, 890),
                isSystemNotice = false,
            ),
        )
        val delivered = setOf(
            WeChatOcrChatNavigator.normalizeBubbleKey("X蒂蒂不想谈恋爱"),
            WeChatOcrChatNavigator.normalizeBubbleKey("请确认没有错别字"),
        )
        val selfKey = WeChatOcrChatNavigator.normalizeBubbleKey("收到，请继续发测试消息").take(48)
        val out = WeChatOcrChatNavigator.collectNewInboundBubblesFromPrivateChat(
            visibleBubbles = visible,
            knownAnchors = listOf("请确认没有错别字"),
            deliveredNormKeys = delivered,
            lastDeliveredRightSelfPair = selfKey to 2,
            hasExplicitUnreadTrigger = false,
            unreadCountHint = 0,
        )
        assertTrue("Expected no replayed bubbles on 1-char OCR jitter, got $out", out.isEmpty())
    }

    @Test
    fun shortParenthesizedWrappedTailEchoSuppressedWhileRealShortRepliesKept() {
        val recentSelf = listOf(
            "已确认，表述没有问题，选项为（A）。",
            "没问题，已经帮您记下了，好的！",
        )
        assertTrue(WeChatOcrChatNavigator.isLikelyWrappedSelfReplyEcho("(A)。", recentSelf))
        assertTrue(WeChatOcrChatNavigator.isLikelyWrappedSelfReplyEcho("（A）。", recentSelf))
        assertFalse(WeChatOcrChatNavigator.isLikelyWrappedSelfReplyEcho("好的！", recentSelf))
        assertFalse(WeChatOcrChatNavigator.isMeaningfulTailAnchor("(A)。"))
        assertTrue(WeChatOcrChatNavigator.isMeaningfulTailAnchor("Q"))
        assertTrue(WeChatOcrChatNavigator.isMeaningfulTailAnchor("2"))
        assertTrue(WeChatOcrChatNavigator.bubblesMatchFuzzy("请确认设有错別字、(A)", "清确认没有錯別字、(A)"))
    }

    @Test
    fun homeListTopAnchorRecognizesCollapsedPinnedCountRow() {
        val collapsedPinnedTop = listOf(
            blk("微信(3)", 420, 55, 580, 95),
            blk("16个置顶聊天", 180, 260, 420, 300),
            blk("酷客", 180, 360, 320, 405),
        )
        assertTrue(WeChatOcrChatNavigator.hasHomeListTopAnchor(collapsedPinnedTop))
    }

    @Test
    fun sandwichedSingleCustomerMessageBetweenVerifiedAndNewSelfBubblesIsRescued() {
        fun item(side: WeChatChatBackfillVerifier.ChatBubbleSide, text: String, y: Int) =
            WeChatChatBackfillVerifier.ParsedChatItem(
                text = text,
                side = side,
                msgType = "text",
                sectionTimeHint = "",
                bounds = intArrayOf(180, y, 780, y + 40),
                isSystemNotice = false,
            )
        val visible = listOf(
            item(WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF, "上一条已确认发出的客服回复", 300),
            item(WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND, "刚在发送瞬间插进来的客户新追问", 420),
            item(WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF, "刚刚点下发送的新客服回复", 540),
        )
        // Rescued when R1 is a verified anchor / recent self reply
        val rescued = WeChatOcrChatNavigator.collectNewInboundBubblesFromPrivateChat(
            visibleBubbles = visible,
            knownAnchors = listOf("上一条已确认发出的客服回复"),
            deliveredNormKeys = emptySet(),
            lastDeliveredRightSelfPair = null,
            hasExplicitUnreadTrigger = false,
            unreadCountHint = 0,
            verifiedSentSelfReplies = listOf("上一条已确认发出的客服回复", "刚刚点下发送的新客服回复"),
        )
        assertTrue("Expected single sandwiched customer message to be rescued, got $rescued", rescued.size == 1 && rescued.single().text == "刚在发送瞬间插进来的客户新追问")

        // Fails closed on cold start when R1 is unverified old history
        val coldStart = WeChatOcrChatNavigator.collectNewInboundBubblesFromPrivateChat(
            visibleBubbles = visible,
            knownAnchors = listOf("完全无关的更早锚点"),
            deliveredNormKeys = emptySet(),
            lastDeliveredRightSelfPair = null,
            hasExplicitUnreadTrigger = false,
            unreadCountHint = 0,
            recentSelfReplies = emptyList(),
        )
        assertTrue("Expected cold-start unverified history to fail closed, got $coldStart", coldStart.isEmpty())
    }

    @Test
    fun classifyScreenRecognizesModernWeChatSearchPageWithoutCancelButton() {
        fun frameOf(blocks: List<OcrLineBlock>) = WeChatOcrChatNavigator.WindowOcrFrame(
            windowId = 42,
            windowTitle = "微信",
            osWindowUserMatchPrimary = true,
            visibleWindows = emptyList(),
            blocks = blocks,
        )

        val modernEmptySearch = frameOf(
            listOf(
                blk("搜索本地或网络结果", 180, 72, 610, 102),
                blk("最近在搜", 40, 165, 220, 195),
                blk("按住说话 问AI", 340, 540, 660, 580),
            )
        )
        assertTrue(
            WeChatOcrChatNavigator.classifyScreen(modernEmptySearch) is WeChatOcrChatNavigator.PrimaryScreenKind.SearchPage,
        )

        val modernPopulatedSearch = frameOf(
            listOf(
                blk("DianDianMusic", 180, 72, 520, 102),
                blk("点点", 180, 185, 300, 212),
                blk("微信号: DianDianMusic", 180, 218, 560, 244),
                blk("查找账号:DianDianMusic", 170, 278, 650, 308),
                blk("搜索网络结果", 110, 355, 360, 382),
            )
        )
        assertTrue(
            WeChatOcrChatNavigator.classifyScreen(modernPopulatedSearch) is WeChatOcrChatNavigator.PrimaryScreenKind.SearchPage,
        )

        val homeListWithTabs = frameOf(
            listOf(
                blk("微信(13)", 400, 58, 600, 92),
                blk("Mac已登录", 180, 125, 420, 155),
                blk("微信", 80, 940, 170, 975),
                blk("通讯录", 330, 940, 440, 975),
                blk("发现", 580, 940, 670, 975),
                blk("我", 840, 940, 910, 975),
            )
        )
        assertTrue(
            WeChatOcrChatNavigator.classifyScreen(homeListWithTabs) is WeChatOcrChatNavigator.PrimaryScreenKind.HomeList,
        )
    }

    private val ftsActivity = "com.tencent.mm.plugin.fts.ui.FTSMainUI"

    @Test fun modernFtsWindowAcceptsMergedPlaceholderButNotChatBodyAlone() {
        val search = frameOf(
            blk("Q 搜索本地或网络结果", 39, 78, 575, 103).copy(confidence = 0.62f),
            blk("最近在搜", 41, 161, 194, 180).copy(confidence = 0.63f),
            blk("fixture", 31, 191, 246, 222).copy(provenBubbleSide = 1),
        )
        fun accepted(f: WeChatOcrChatNavigator.WindowOcrFrame) =
            WeChatOcrChatNavigator.classifyScreen(f) is WeChatOcrChatNavigator.PrimaryScreenKind.SearchPage
        assertFalse(accepted(search))
        val fts = search.copy(activity = ftsActivity)
        assertTrue(accepted(fts))
        assertFalse(accepted(fts.copy(blocks = fts.blocks.drop(1))))
        assertFalse(accepted(fts.copy(blocks = fts.blocks.take(1))))
        assertFalse(accepted(fts.copy(blocks = listOf(fts.blocks.first().copy(text = "名片")) + fts.blocks.drop(1))))
        assertFalse(accepted(fts.copy(blocks = listOf(fts.blocks.first().copy(provenBubbleSide = 1)) + fts.blocks.drop(1))))
    }

    @Test fun ftsContactRequiresExactQueryPairedIdAndCorroboratedTitle() {
        val q = blk("Q wx_demo", 166, 78, 472, 96).copy(confidence = 0.80f)
        val n = blk("|样例", 161, 187, 275, 207).copy(
            confidence = 0.62f, secondaryText = "样例", secondaryConfidence = 0.99f,
        )
        val id = blk("微信号：wx_demo", 178, 218, 536, 232).copy(confidence = 0.72f)
        val more = blk("查找账号:wx_demo", 60, 283, 633, 304)
        fun pick(query: OcrLineBlock = q, name: OcrLineBlock = n, label: OcrLineBlock = id,
                 extra: List<OcrLineBlock> = emptyList(), activity: String = ftsActivity) =
            WeChatOcrChatNavigator.uniqueSearchResult(listOf(query, name, label, more) + extra, "样例", "wx_demo", activity)
        assertEquals(n, pick())
        val corroborated = n.copy(text = "样例", confidence = 0.54f)
        assertEquals(corroborated, pick(name = corroborated))
        assertEquals(null, pick(activity = "com.tencent.mm.ui.LauncherUI"))
        for (wrong in listOf("Qwx_demo", "A wx_demo", "Q wx_demo1", "Q wx_Demo", "XQ wx_demo")) {
            assertEquals(null, pick(query = q.copy(text = wrong)))
        }
        assertEquals(null, pick(name = n.copy(text = "另样例")))
        assertEquals(null, pick(name = n.copy(secondaryText = "另名")))
        assertEquals(null, pick(name = n.copy(secondaryConfidence = 0.4f)))
        assertEquals(null, pick(name = n.copy(confidence = 0.9f)))
        assertEquals(null, pick(name = n.copy(hasBubbleContainerProof = true)))
        assertEquals(null, pick(label = id.copy(text = "微信号：wx_demo2")))
        assertEquals(null, pick(label = id.copy(confidence = 0.6f)))
        assertEquals(null, pick(extra = listOf(corroborated)))
        assertEquals(null, pick(extra = listOf(blk("聊天记录", 41, 145, 180, 162))))
    }

    @Test fun searchWordsInsidePrivateOrGroupChatsAreNotSearchScreens() {
        for (title in listOf("联系人甲", "讨论组(3)", "搜索")) {
            val f = frameOf(
                blk(title, 380, 60, 580, 100),
                blk("最近在搜", 180, 220, 440, 250),
                blk("查找账号:demo", 190, 320, 620, 360),
                blk("搜索网络结果", 180, 440, 450, 480),
            )
            assertFalse(WeChatOcrChatNavigator.classifyScreen(f) is WeChatOcrChatNavigator.PrimaryScreenKind.SearchPage)
        }
    }

    @Test fun selectOnlyUniqueExactContactAboveOtherSearchSections() {
        val query = blk("wx_demo", 180, 72, 460, 100)
        val name = blk("测试联系人", 182, 185, 440, 211)
        val id = blk("微信号：wx_demo", 180, 217, 530, 244)
        val more = blk("搜索网络结果", 120, 500, 550, 530)
        fun pick(vararg rows: OcrLineBlock) =
            WeChatOcrChatNavigator.uniqueSearchResult(listOf(query) + rows + more, "测试联系人", "wx_demo")
        assertEquals(name, pick(name, id))
        for (label in listOf("朋友圈运营", "公众号助手", "小程序开发", "文章编辑")) {
            val target = name.copy(text = label)
            assertEquals(target, WeChatOcrChatNavigator.uniqueSearchResult(listOf(query, target, id, more), label, "wx_demo"))
        }
        assertEquals(null, pick(name, id.copy(text = "微信号：wx_demo1")))
        assertEquals(null, pick(name.copy(confidence = 0.35f), id))
        assertEquals(null, pick(name, id.copy(secondaryText = "微信号:wx_other", secondaryConfidence = 0.95f)))
        assertEquals(null, pick(name, name, id))
        for (section in listOf("公众号", "群聊", "聊天记录", "小程序", "查找账号", "搜索网络结果")) {
            assertEquals(null, pick(blk(section, 60, 140, 380, 164), name, id))
        }
    }

    @Test fun skipInvalidOrClippedContrastCropsBeforeCreatingRects() {
        assertTrue(LocalScreenOcrCapture.hasUsableContrastBounds(intArrayOf(100, 887, 300, 910)))
        for (y in listOf(888, 895, 896, 999, Int.MAX_VALUE, -1)) {
            assertFalse(LocalScreenOcrCapture.hasUsableContrastBounds(intArrayOf(100, y, 300, 920)))
        }
        assertFalse(LocalScreenOcrCapture.hasUsableContrastBounds(intArrayOf(20, 250, 20, 300)))
        assertFalse(LocalScreenOcrCapture.hasUsableContrastBounds(intArrayOf(0, 1)))
    }

    @Test fun trustedTitleAndSearchResultAcceptCorroboratedOcrWhileStayingFailClosed() {
        val corrobHeader = blk("酷客", 447, 60, 549, 92).copy(
            confidence = 0.61f,
            secondaryText = "酷客",
            secondaryConfidence = 0.96f,
        )
        val chatFrame = frameOf(corrobHeader, blk("你好", 182, 760, 360, 800), blk("按住说话", 365, 932, 599, 963))
        assertTrue(WeChatOcrChatNavigator.trustedTitle(chatFrame, "酷客", "酷客"))
        assertFalse(WeChatOcrChatNavigator.trustedTitle(chatFrame, "酷客", "其他"))
        assertFalse(
            WeChatOcrChatNavigator.trustedTitle(
                frameOf(corrobHeader.copy(secondaryText = "", secondaryConfidence = 0f)),
                "酷客",
                "酷客",
            )
        )
        assertTrue(
            WeChatOcrChatNavigator.trustedTitle(
                frameOf(corrobHeader.copy(secondaryText = "", secondaryConfidence = 0f, mlkitCropCorroborated = true)),
                "酷客",
                "酷客",
            )
        )

        val q = blk("quukk2026", 166, 78, 472, 96).copy(confidence = 0.64f, mlkitCropCorroborated = true)
        val n = blk("酷客", 161, 187, 275, 207).copy(
            confidence = 0.62f, secondaryText = "酷客", secondaryConfidence = 0.95f,
        )
        val id = blk("微信号：quukk2026", 178, 218, 536, 232).copy(
            confidence = 0.65f, mlkitCropCorroborated = true,
        )
        val hit = WeChatOcrChatNavigator.uniqueSearchResult(
            listOf(q, n, id, blk("查找账号:quukk2026", 60, 283, 633, 304)),
            "酷客",
            "quukk2026",
            "com.tencent.mm.plugin.fts.ui.FTSMainUI",
        )
        assertEquals(n, hit)

        // Live FTS case: ML Kit reads "Q quukk2026" while PP-OCRv4 reads "quukk2026",
        // and crop-normalized "微信号:quukk2026" carries secondary "微信号：quukk2026".
        val qCross = blk("Q quukk2026", 86, 62, 472, 92).copy(
            confidence = 0.62f, secondaryText = "quukk2026", secondaryConfidence = 0.96f,
        )
        val qCompactSec = blk("Q quukk2026", 86, 62, 472, 92).copy(
            confidence = 0.62f, secondaryText = "Qquukk2026", secondaryConfidence = 0.96f,
        )
        val qClearChrome = blk("Q quukk2026 ×", 86, 62, 790, 92).copy(
            confidence = 0.85f,
        )
        val idCross = blk("微信号:quukk2026", 178, 218, 536, 232).copy(
            confidence = 0.74f, secondaryText = "微信号：quukk2026", secondaryConfidence = 0.96f,
            mlkitCropCorroborated = true,
        )
        val statusClock = blk("19:29", 40, 48, 220, 72)
        val crossHit = WeChatOcrChatNavigator.uniqueSearchResult(
            listOf(statusClock, qCross, n, idCross, blk("查找账号:quukk2026", 60, 283, 633, 304)),
            "酷客",
            "quukk2026",
            "com.tencent.mm.plugin.fts.ui.FTSMainUI",
        )
        assertEquals(n, crossHit)
        assertEquals(
            n,
            WeChatOcrChatNavigator.uniqueSearchResult(
                listOf(qCompactSec, n, idCross),
                "酷客",
                "quukk2026",
                "com.tencent.mm.plugin.fts.ui.FTSMainUI",
            ),
        )
        assertEquals(
            n,
            WeChatOcrChatNavigator.uniqueSearchResult(
                listOf(qClearChrome, n, idCross),
                "酷客",
                "quukk2026",
                "com.tencent.mm.plugin.fts.ui.FTSMainUI",
            ),
        )

        // Live WeChat 8.0.81 FTSMainUI top bar merges back arrow + magnifier + ID + blinking caret:
        // primary "くQquukk2026|" (0.55) + PP-OCRv4 secondary "<Q quukk2026" (0.98) at x=42..401.
        val qBackChevronLive = blk("くQquukk2026|", 42, 77, 401, 100).copy(
            confidence = 0.55f, secondaryText = "<Q quukk2026", secondaryConfidence = 0.98f,
        )
        assertEquals(
            n,
            WeChatOcrChatNavigator.uniqueSearchResult(
                listOf(qBackChevronLive, n, idCross),
                "酷客",
                "quukk2026",
                "com.tencent.mm.plugin.fts.ui.FTSMainUI",
            ),
        )
        // Indented box (x >= 95) or mismatched ID behind chevron must still fail closed.
        assertEquals(
            null,
            WeChatOcrChatNavigator.uniqueSearchResult(
                listOf(qBackChevronLive.copy(boundsNorm = intArrayOf(120, 77, 401, 100)), n, idCross),
                "酷客",
                "quukk2026",
                "com.tencent.mm.plugin.fts.ui.FTSMainUI",
            ),
        )
        assertEquals(
            null,
            WeChatOcrChatNavigator.uniqueSearchResult(
                listOf(qBackChevronLive.copy(secondaryText = "<Q other2026"), n, idCross),
                "酷客",
                "quukk2026",
                "com.tencent.mm.plugin.fts.ui.FTSMainUI",
            ),
        )

        val idMissingColon = blk("微信号quukk2026", 178, 218, 536, 232).copy(
            confidence = 0.62f, secondaryText = "微信号:quukk2026", secondaryConfidence = 0.96f,
        )
        assertEquals(
            n,
            WeChatOcrChatNavigator.uniqueSearchResult(
                listOf(qCross, n, idMissingColon),
                "酷客",
                "quukk2026",
                "com.tencent.mm.plugin.fts.ui.FTSMainUI",
            ),
        )

        // Conflicting IDs between primary and secondary must still fail closed.
        val idConflict = idCross.copy(secondaryText = "微信号：other2026")
        assertEquals(
            null,
            WeChatOcrChatNavigator.uniqueSearchResult(
                listOf(qCross, n, idConflict),
                "酷客",
                "quukk2026",
                "com.tencent.mm.plugin.fts.ui.FTSMainUI",
            ),
        )
        val qConflict = qCross.copy(secondaryText = "other2026")
        assertEquals(
            null,
            WeChatOcrChatNavigator.uniqueSearchResult(
                listOf(qConflict, n, idCross),
                "酷客",
                "quukk2026",
                "com.tencent.mm.plugin.fts.ui.FTSMainUI",
            ),
        )
    }

    @Test fun homePreviewMatchesSyntheticMediaPrefixWithoutSpuriousTrigger() {
        assertTrue(
            WeChatOcrChatNavigator.homePreviewMatchesTail(
                "[视频] 测试视频内容",
                "客户发来消息：[视频] 测试视频内容",
            )
        )
        assertTrue(
            WeChatOcrChatNavigator.homePreviewMatchesTail(
                "[2条] [视频] 测试视频内容",
                "客户发来消息：[视频] 测试视频内容",
            )
        )
        assertFalse(
            WeChatOcrChatNavigator.homePreviewMatchesTail(
                "[图片]",
                "客户发来消息：[视频] 测试视频内容",
            )
        )
    }

    @Test fun collectNewInboundDoesNotReplayDeliveredBubbleWhenRightSelfScrollsOff() {
        fun left(txt: String, top: Int) = WeChatChatBackfillVerifier.ParsedChatItem(
            text = txt,
            side = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND,
            msgType = "text",
            sectionTimeHint = "",
            bounds = intArrayOf(60, top, 520, top + 36),
            isSystemNotice = false,
        )
        fun right(txt: String, top: Int) = WeChatChatBackfillVerifier.ParsedChatItem(
            text = txt,
            side = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF,
            msgType = "text",
            sectionTimeHint = "",
            bounds = intArrayOf(220, top, 820, top + 50),
            isSystemNotice = false,
        )
        val alreadyDelivered = left("这是已入站的一条消息", 420)
        val newerReply = right("收到，已记录", 220)
        val deliveredSet = setOf(WeChatOcrChatNavigator.normalizeBubbleKey(alreadyDelivered.text))

        // Suppose right-self OCR jittered slightly so trackedCount=0, while alreadyDelivered was already ACKed.
        val res = WeChatOcrChatNavigator.collectNewInboundBubblesFromPrivateChat(
            visibleBubbles = listOf(newerReply, left("上一条", 330), alreadyDelivered),
            knownAnchors = listOf("上一条"),
            deliveredNormKeys = deliveredSet,
            lastDeliveredRightSelfPair = "旧的右侧回复" to 2,
            hasExplicitUnreadTrigger = false,
            unreadCountHint = 0,
        )
        assertTrue(res.isEmpty())
    }
}
