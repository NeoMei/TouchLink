package com.touchlink.android.wechat

import com.touchlink.android.a11y.AgentAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FullAuditRegressionsTest {

    @Test
    fun homePreviewMatchesTailDoesNotFalseMatchShortReplies() {
        // Short reply "好" or "好的" must NOT falsely match longer prior AI reply "好的，马上帮您查"
        assertFalse(WeChatOcrChatNavigator.homePreviewMatchesTail("好", "好的，马上帮您查"))
        assertFalse(WeChatOcrChatNavigator.homePreviewMatchesTail("好的", "好的，马上帮您查"))
        assertFalse(WeChatOcrChatNavigator.homePreviewMatchesTail("1", "123456订单已确认"))
        // Exact short equality still matches
        assertTrue(WeChatOcrChatNavigator.homePreviewMatchesTail("好的", "好的"))
        // Ellipsized long preview still matches
        assertTrue(
            WeChatOcrChatNavigator.homePreviewMatchesTail(
                "理解您的担心，刚才回复不及时确实...",
                "理解您的担心，刚才回复不及时确实影响体验，抱歉。",
            )
        )
    }

    @Test
    fun scrolledMultiLineSuffixMatchesLongReplyAfterImeHide() {
        val fullReply = "您好，感谢您的耐心等待！\n第一项：您的订单 20261231001 已经为您加急安排发出。\n第二项：预计明天下午 15:00 前送达，请保持手机畅通。\n第三项：如有任何其他需要，随时联系我为您处理。"
        val visibleBottomLines = "第二项：预计明天下午 15:00 前送达，请保持手机畅通。 第三项：如有任何其他需要，随时联系我为您处理。"
        assertTrue(VerifiedSendOcrPolicy.scrolledMultiLineSuffixMatches(visibleBottomLines, fullReply))
        assertTrue(
            WeChatVerifiedSendOcr.isPostHideInputVerified(
                imeCheck = AgentAccessibilityService.FocusedInputCheck.UNAVAILABLE,
                ocrInputText = visibleBottomLines,
                expectedText = fullReply,
                surroundProvenAtCommit = true,
            )
        )
        // Must still fail closed if surrounding text was NOT proven at commit
        assertFalse(
            WeChatVerifiedSendOcr.isPostHideInputVerified(
                imeCheck = AgentAccessibilityService.FocusedInputCheck.UNAVAILABLE,
                ocrInputText = visibleBottomLines,
                expectedText = fullReply,
                surroundProvenAtCommit = false,
            )
        )
        // Must fail closed if a critical digit in the visible suffix differs
        val wrongTime = visibleBottomLines.replace("15:00", "16:00")
        assertFalse(VerifiedSendOcrPolicy.scrolledMultiLineSuffixMatches(wrongTime, fullReply))
    }

    @Test
    fun voiceModePhraseDetectedSeparatelyFromUserDraft() {
        assertTrue(WeChatVerifiedSendOcr.isVoiceModeInputText("按住 说话"))
        assertTrue(WeChatVerifiedSendOcr.isVoiceModeInputText("按住说话"))
        assertTrue(WeChatVerifiedSendOcr.isVoiceModeInputText("Hold to Talk"))
        assertFalse(WeChatVerifiedSendOcr.isVoiceModeInputText("你好，请问在吗"))
    }

    @Test
    fun multiLineOperatorReplyCommandParsesCleanly() {
        val parsed = VerifiedOperatorCommand.parse("回 003 第一行说明\n第二行补充信息")
        assertNotNull(parsed)
        assertEquals(VerifiedOperatorCommand.Kind.REPLY, parsed!!.kind)
        assertEquals("003", parsed.handleCode)
        assertEquals("第一行说明\n第二行补充信息", parsed.replyBody)
    }

    @Test
    fun anchoredManualSelfTailAcceptsShortChatAndResettableTracker() {
        val aiText = "您好，请问有什么可以帮您？"
        val aiProof = VerifiedOperatorCommand.digest(aiText)
        val aiItem = WeChatChatBackfillVerifier.ParsedChatItem(
            aiText,
            WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF,
            "text",
            "",
            intArrayOf(240, 220, 810, 280),
            hasBubbleContainerProof = true,
            hasCorroboratedConfidence = true,
        )
        val manualShort = WeChatChatBackfillVerifier.ParsedChatItem(
            "好",
            WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF,
            "text",
            "",
            intArrayOf(710, 310, 810, 360),
            hasBubbleContainerProof = true,
            hasCorroboratedConfidence = true,
        )
        val frame = WeChatChatBackfillVerifier.ParsedPrivateChatScreen(
            ok = true,
            items = listOf(aiItem, manualShort),
        )
        val blocks = listOf(
            OcrLineBlock(aiItem.text, aiItem.bounds),
            OcrLineBlock(manualShort.text, manualShort.bounds),
        )
        // Short chat where last bubble ends at y2=360 (< 800) with nothing below must pass
        assertEquals("", PatrolRecovery.diagnoseAnchoredManualSelfTail(frame, blocks, aiText, aiProof))

        // ManagedContactReconcileTracker: unresolved visit + hardCap reset on fresh trigger
        val tracker = ManagedContactReconcileTracker()
        tracker.syncEpoch("sub_1", 1, "epoch_1", true)
        for (i in 1..6) {
            tracker.recordAttempt("wx_a", i * 1_000_000L)
        }
        assertEquals(null, tracker.nextPendingContactId(listOf("wx_a"), 10_000_000L))
        tracker.resetAttemptsForContact("wx_a")
        assertEquals("wx_a", tracker.nextPendingContactId(listOf("wx_a"), 10_000_000L))
        tracker.beginVisit("wx_a")
        assertTrue(tracker.hasUnresolvedVisitFor("wx_a"))
        tracker.markReconciled("wx_a")
        assertFalse(tracker.hasUnresolvedVisitFor("wx_a"))
        assertTrue(tracker.isComplete(listOf("wx_a")))
    }

    @Test
    fun ftsUniqueSearchResultSupportsMagnifierMergedLeftBoundAndIgnoresClock() {
        val blocks = listOf(
            OcrLineBlock("20:15", intArrayOf(95, 32, 165, 52), confidence = 0.99f),
            OcrLineBlock("<", intArrayOf(28, 65, 78, 105), confidence = 0.99f),
            OcrLineBlock("Q wx_cust_01", intArrayOf(55, 65, 420, 105), confidence = 0.99f),
            OcrLineBlock("联系人", intArrayOf(40, 145, 130, 175), confidence = 0.99f),
            OcrLineBlock("酷客", intArrayOf(180, 195, 290, 235), confidence = 0.99f),
            OcrLineBlock("微信号: wx_cust_01", intArrayOf(180, 236, 480, 266), confidence = 0.99f),
        )
        val hit = WeChatOcrChatNavigator.uniqueSearchResult(
            blocks = blocks,
            name = "酷客",
            sid = "wx_cust_01",
            activity = "com.tencent.mm.plugin.fts.ui.FTSMainUI",
        )
        assertNotNull(hit)
        assertEquals("酷客", hit!!.text)
    }

    @Test
    fun prepareFlowActiveIsRefCounted() {
        WeChatIsolationController.finishControlledPrepareSwitch(true)
        assertFalse(WeChatIsolationController.isPrepareFlowActive())
        WeChatIsolationController.setPrepareFlowActive(true)
        WeChatIsolationController.setPrepareFlowActive(true)
        WeChatIsolationController.setPrepareFlowActive(false)
        assertTrue(WeChatIsolationController.isPrepareFlowActive())
        WeChatIsolationController.setPrepareFlowActive(false)
        assertFalse(WeChatIsolationController.isPrepareFlowActive())
    }
}
