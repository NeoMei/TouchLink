package com.touchlink.android.wechat

import com.touchlink.android.wechat.WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
import com.touchlink.android.wechat.WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
import com.touchlink.android.wechat.WeChatChatBackfillVerifier.ParsedChatItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexAuditRound1RegressionTest {
    private fun rightItem(text: String, y: Int = 510) =
        ParsedChatItem(text, RIGHT_SELF, "text", "", intArrayOf(610, y, 800, y + 50))

    private fun leftItem(text: String, y: Int = 620) =
        ParsedChatItem(text, LEFT_INBOUND, "text", "", intArrayOf(160, y, 500, y + 40))

    @Test
    fun p0_01_dualOcrAdoptionRejectsModelAlnumDecimalAmountAndNegationMutations() {
        assertFalse(
            LocalScreenOcrCapture.canAdoptHighConfidenceSecondaryOnLowPrimary(
                primaryRaw = "iPhone 16 Pro",
                primaryConf = 0.50f,
                secondaryRaw = "iPhone 16 Max",
                secondaryConf = 0.96f,
                contrastRawSamples = emptyList(),
            )
        )
        assertFalse(
            LocalScreenOcrCapture.canAdoptHighConfidenceSecondaryOnLowPrimary(
                primaryRaw = "我要购买iPhone 16 Pro",
                primaryConf = 0.50f,
                secondaryRaw = "我要购买iPhone 16 Max",
                secondaryConf = 0.96f,
                contrastRawSamples = listOf("我要购买iPhone 16 Max"),
            )
        )
        assertFalse(
            LocalScreenOcrCapture.canAdoptHighConfidenceSecondaryOnLowPrimary(
                primaryRaw = "确认型号AB12",
                primaryConf = 0.50f,
                secondaryRaw = "确认型号AC12",
                secondaryConf = 0.96f,
                contrastRawSamples = listOf("确认型号AC12"),
            )
        )
        assertFalse(
            LocalScreenOcrCapture.canAdoptHighConfidenceSecondaryOnLowPrimary(
                primaryRaw = "应付金额100元",
                primaryConf = 0.64f,
                secondaryRaw = "应付金额900元",
                secondaryConf = 0.96f,
                contrastRawSamples = listOf("应付金额900元!"),
            )
        )
        assertFalse(
            LocalScreenOcrCapture.canAdoptHighConfidenceSecondaryOnLowPrimary(
                primaryRaw = "请不要取消订单",
                primaryConf = 0.50f,
                secondaryRaw = "请取消订单",
                secondaryConf = 0.96f,
                contrastRawSamples = listOf("请取消订单"),
            )
        )
        assertFalse(
            LocalScreenOcrCapture.canAdoptHighConfidenceSecondaryOnLowPrimary(
                primaryRaw = "金额是100.00元整",
                primaryConf = 0.50f,
                secondaryRaw = "金额是10000元整",
                secondaryConf = 0.96f,
                contrastRawSamples = listOf("金额是10000元整"),
            )
        )
        assertFalse(
            LocalScreenOcrCapture.canAdoptHighConfidenceSecondaryOnLowPrimary(
                primaryRaw = "交還 003 请马上处理",
                primaryConf = 0.50f,
                secondaryRaw = "交还 003 请立刻处理",
                secondaryConf = 0.96f,
                contrastRawSamples = listOf("交还 003 请立刻处理"),
            )
        )
    }

    @Test
    fun p0_02_and_p1_02_sandwichedHistoryNeverSelfAuthenticatesAndUndeliveredGapIsRescued() {
        val nav = WeChatOcrChatNavigator
        val historyScreen = listOf(
            rightItem("收到", 320),
            leftItem("旧订单需要开票", 440),
            rightItem("我来安排处理", 560),
        )
        // 1. Cold observation
        assertEquals(
            emptyList<String>(),
            nav.collectNewInboundBubblesFromPrivateChat(
                visibleBubbles = historyScreen,
                knownAnchors = emptyList(),
                deliveredNormKeys = emptySet(),
                lastDeliveredRightSelfPair = null,
                hasExplicitUnreadTrigger = false,
                unreadCountHint = 0,
                recentSelfReplies = emptyList(),
                verifiedSentSelfReplies = emptyList(),
            ).map { it.text },
        )
        // 2. Second tick where screen bubbles are in echo-filter recentSelfReplies and tail was passively recorded
        assertEquals(
            emptyList<String>(),
            nav.collectNewInboundBubblesFromPrivateChat(
                visibleBubbles = historyScreen,
                knownAnchors = listOf("我来安排处理"),
                deliveredNormKeys = emptySet(),
                lastDeliveredRightSelfPair = null,
                hasExplicitUnreadTrigger = false,
                unreadCountHint = 0,
                recentSelfReplies = listOf("收到", "我来安排处理"),
                verifiedSentSelfReplies = emptyList(),
            ).map { it.text },
        )
        // 3. Previously sent short reply "收到" earlier in session, but trailing "我来安排处理" was NOT sent live
        assertEquals(
            emptyList<String>(),
            nav.collectNewInboundBubblesFromPrivateChat(
                visibleBubbles = historyScreen,
                knownAnchors = emptyList(),
                deliveredNormKeys = setOf("无关消息"),
                lastDeliveredRightSelfPair = null,
                hasExplicitUnreadTrigger = false,
                unreadCountHint = 0,
                recentSelfReplies = listOf("收到"),
                verifiedSentSelfReplies = listOf("收到"),
            ).map { it.text },
        )

        // 4. P1-02: Earlier undelivered message A before already-delivered B is rescued when R is verified live reply
        val deliveredSecondOnly = setOf(nav.normalizeBubbleKey("第二条已收消息"))
        assertEquals(
            listOf("第一条未送达"),
            nav.collectNewInboundBubblesFromPrivateChat(
                visibleBubbles = listOf(rightItem("收到"), leftItem("第一条未送达"), leftItem("第二条已收消息")),
                knownAnchors = listOf("第二条已收消息"),
                deliveredNormKeys = deliveredSecondOnly,
                lastDeliveredRightSelfPair = null,
                hasExplicitUnreadTrigger = false,
                unreadCountHint = 0,
                recentSelfReplies = listOf("收到"),
                verifiedSentSelfReplies = listOf("收到"),
            ).map { it.text },
        )
        assertEquals(
            listOf("第一条未送达", "后续追问"),
            nav.collectNewInboundBubblesFromPrivateChat(
                visibleBubbles = listOf(
                    rightItem("收到"),
                    leftItem("第一条未送达"),
                    leftItem("第二条已收消息"),
                    leftItem("后续追问"),
                ),
                knownAnchors = listOf("第二条已收消息"),
                deliveredNormKeys = deliveredSecondOnly,
                lastDeliveredRightSelfPair = null,
                hasExplicitUnreadTrigger = false,
                unreadCountHint = 0,
                recentSelfReplies = listOf("收到"),
                verifiedSentSelfReplies = listOf("收到"),
            ).map { it.text },
        )
    }

    @Test
    fun p0_03_and_p1_08_traditionalReleaseParsesAsCommandAndLateReplyReceiptDoesNotStrandRelease() {
        val tradEntry = VerifiedOperatorCommand.selectPendingOperatorEntry(
            visible = listOf(rightItem("[037] 已接管"), leftItem("交還 037")),
            maxLookback = 6,
            allowStickyReply = true,
        ) { _, _ -> false }
        assertTrue("Expected Command(RELEASE, 037), got $tradEntry", tradEntry is VerifiedOperatorCommand.PendingEntry.Command)
        val tradCmd = (tradEntry as VerifiedOperatorCommand.PendingEntry.Command).parsed
        assertEquals(VerifiedOperatorCommand.Kind.RELEASE, tradCmd.kind)
        assertEquals("037", tradCmd.handleCode)
        assertEquals("交还 037", tradCmd.canonicalText)

        // Normal sentence starting with "回复..." without handle digits must work as StickyReply with expectedHandleCode
        val replySentence = VerifiedOperatorCommand.selectPendingOperatorEntry(
            visible = listOf(rightItem("[037] 已接管"), leftItem("回复稍后发出")),
            maxLookback = 6,
            allowStickyReply = true,
        ) { _, _ -> false }
        assertTrue("Expected StickyReply for 回复稍后发出, got $replySentence", replySentence is VerifiedOperatorCommand.PendingEntry.StickyReply)
        assertEquals("037", (replySentence as VerifiedOperatorCommand.PendingEntry.StickyReply).expectedHandleCode)

        // Malformed Traditional command without digits must NEVER leak as StickyReply
        assertNull(
            VerifiedOperatorCommand.selectPendingOperatorEntry(
                visible = listOf(rightItem("[037] 已接管"), leftItem("交還")),
                maxLookback = 6,
                allowStickyReply = true,
            ) { _, _ -> false },
        )

        // P1-08: Late reply receipt arriving below `交还 003` must NOT strand `交还 003` or re-send `请确认明天发货`
        val overlapEntry = VerifiedOperatorCommand.selectPendingOperatorEntry(
            visible = listOf(
                rightItem("[003] 已接管", 300),
                leftItem("请确认明天发货", 420),
                leftItem("交还 003", 520),
                rightItem("[003] 正文已在客服微信界面显示（非客户已读回执）", 640),
            ),
            maxLookback = 6,
            allowStickyReply = true,
        ) { _, _ -> false }
        assertTrue("Expected Command(RELEASE, 003), got $overlapEntry", overlapEntry is VerifiedOperatorCommand.PendingEntry.Command)
        assertEquals("交还 003", overlapEntry?.canonicalText)

        val msg = LiveInboundMessage(
            sourceMsgId = "op_1",
            dedupeKey = "op:1",
            contentText = "回复稍后发出",
            occurredAtIso = "2026-12-30T00:00:00Z",
            occurredAtMs = 1000L,
            observedHeaderTitle = "点点",
            verifiedWechatId = "neomei",
            stableContactId = "DianDianMusic",
            roleWire = "operator",
            subscriptionId = "sub_1",
            bindingVersion = 2,
            contactVerificationId = "ctv_1",
            expectedStickyHandleCode = "037",
        )
        assertEquals("037", msg.toWirePayload().optString("expected_sticky_handle_code"))
    }

    @Test
    fun p1_01_fuzzyDedupeNeverSwallowsCustomerMindChanges() {
        val nav = WeChatOcrChatNavigator
        val old = "请帮我取消这笔订单"
        val delivered = setOf(nav.normalizeBubbleKey(old))
        for (changed in listOf("请不要取消这笔订单", "请帮我取消这笔订单吗", "请帮我取消这笔订单后再退款")) {
            assertFalse("Must not fuzzy-match '$old' with '$changed'", nav.bubblesMatchFuzzy(old, changed))
            val got = nav.collectNewInboundBubblesFromPrivateChat(
                visibleBubbles = listOf(rightItem("收到"), leftItem(changed)),
                knownAnchors = emptyList(),
                deliveredNormKeys = delivered,
                lastDeliveredRightSelfPair = null,
                hasExplicitUnreadTrigger = true,
                unreadCountHint = 1,
                recentSelfReplies = listOf("收到"),
            ).map { it.text }
            assertEquals(listOf(changed), got)
        }
    }

    @Test
    fun p1_04_greenBubbleClassificationRespectsLeftCardsAndSupportsAllDarkModeGreens() = runBlocking {
        for (fill in listOf(0xFF95EC69.toInt(), 0xFF2B7A4B.toInt(), 0xFF3EB575.toInt(), 0xFFFFFFFF.toInt())) {
            for (left in listOf(true, false)) {
                if (fill == 0xFFFFFFFF.toInt() && !left) continue
                val blocks = listOf(
                    OcrLineBlock("酷客", intArrayOf(460, 58, 540, 96), confidence = 0.96f),
                    OcrLineBlock(
                        "请确认订单",
                        if (left) intArrayOf(170, 665, 380, 700) else intArrayOf(585, 665, 815, 700),
                        confidence = 0.94f,
                    ),
                )
                val out = LocalScreenOcrCapture.recognizeWithDriver(
                    widthPx = 1080,
                    heightPx = 2376,
                    pixelReader = { x, y ->
                        val nx = x * 1000 / 1080
                        val ny = y * 1000 / 2376
                        when {
                            nx in (if (left) 146..414 else 555..843) && ny in 652..715 -> fill
                            nx in (if (left) 28..110 else 882..962) && ny in 652..715 -> 0xFF4A6B82.toInt()
                            else -> 0xFFEDEDED.toInt()
                        }
                    },
                    recycleBitmap = {},
                    meRowReader = null,
                    secondPassFactory = { null },
                    startRecognition = { _, done -> done(Result.success(blocks)) {} },
                )
                val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(blocks = out, requiredTargetName = "酷客")
                assertTrue(parsed.ok)
                val expectedSide = if (left) LEFT_INBOUND else RIGHT_SELF
                assertEquals(
                    "Unexpected side for fill=${fill.toUInt().toString(16)} left=$left",
                    listOf(expectedSide),
                    parsed.items.map { it.side },
                )
            }
        }

        // Wrapped short tail `(A)。` inside wide green outgoing bubble merges cleanly across all 3 greens
        for (fill in listOf(0xFF95EC69.toInt(), 0xFF2B7A4B.toInt(), 0xFF3EB575.toInt())) {
            for (av in listOf(false, true)) {
                val blocks = listOf(
                    OcrLineBlock("酷客", intArrayOf(460, 58, 540, 96), confidence = 0.96f),
                    OcrLineBlock(
                        "您刚发的几条消息都收到了，最新这句确认没有其他问题，选项为",
                        intArrayOf(171, 665, 819, 784),
                        confidence = 0.94f,
                    ),
                    OcrLineBlock("(A)。", intArrayOf(275, 802, 286, 807), confidence = 0.85f),
                )
                val out = LocalScreenOcrCapture.recognizeWithDriver(
                    widthPx = 1080,
                    heightPx = 2376,
                    pixelReader = { x, y ->
                        val nx = x * 1000 / 1080
                        val ny = y * 1000 / 2376
                        when {
                            nx in 148..842 && ny in 652..822 -> fill
                            av && nx in 882..962 && ny in 652..715 -> 0xFF4A6B82.toInt()
                            else -> if (fill == 0xFF95EC69.toInt()) 0xFFEDEDED.toInt() else 0xFF111111.toInt()
                        }
                    },
                    recycleBitmap = {},
                    meRowReader = null,
                    secondPassFactory = { null },
                    startRecognition = { _, done -> done(Result.success(blocks)) {} },
                )
                val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(blocks = out, requiredTargetName = "酷客")
                assertTrue(parsed.ok)
                assertEquals(
                    "Expected merged single RIGHT_SELF bubble for fill=${fill.toUInt().toString(16)} av=$av, got ${parsed.items}",
                    listOf(RIGHT_SELF to "您刚发的几条消息都收到了，最新这句确认没有其他问题，选项为(A)。"),
                    parsed.items.map { it.side to it.text },
                )
            }
        }
    }

    @Test
    fun p1_06_verifiedSendPolicyEnforcesStrictDigitsAndBottomMostBubble() {
        fun g(text: String, y: Int) = VerifiedSendOcrPolicy.BubbleGroupView(text, intArrayOf(450, y - 45, 820, y))
        assertFalse(VerifiedSendOcrPolicy.rightBubbleMatchesText("订单金额请确认为900元", "订单金额请确认为100元"))
        assertFalse(VerifiedSendOcrPolicy.rightBubbleMatchesText("请不要取消该笔订单", "请马上取消该笔订单"))
        assertNull(
            VerifiedSendOcrPolicy.findConfirmedNewBottomBubble(
                baselineBottomBounds = null,
                baselineBottomText = "",
                baselineMatchCount = 0,
                currentGroups = listOf(g("收到", 460), g("另一条", 700)),
                inputTextNow = "",
                expectedReply = "收到",
            )
        )
    }
}
