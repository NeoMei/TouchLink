package com.touchlink.android.wechat

import com.touchlink.android.a11y.AgentAccessibilityService.FocusedInputCheck
import com.touchlink.android.a11y.ImeCommitPolicy
import org.junit.Assert.*
import org.junit.Test

class CodexAuditRound3RegressionTest {
    private val nav = WeChatOcrChatNavigator
    private val policy = VerifiedSendOcrPolicy

    @Test fun unavailableImeRequiresCommitEvidenceAndSearchClearRequiresFullSlice() {
        assertFalse(WeChatVerifiedSendOcr.isPostHideInputVerified(FocusedInputCheck.UNAVAILABLE, "原文", "原文", false))
        assertNull(ImeCommitPolicy.searchClearLengths(null))
        assertNull(ImeCommitPolicy.searchClearLengths(ImeCommitPolicy.parseSurroundingSlice("部分", 1, 2)))
        assertNull(ImeCommitPolicy.searchClearLengths(ImeCommitPolicy.parseSurroundingSlice("长".repeat(2048), -1, 0)))
        assertEquals(2 to 2, ImeCommitPolicy.searchClearLengths(ImeCommitPolicy.parseSurroundingSlice("搜索原文", -1, 2)))
        assertTrue(policy.hasGroupTitleMarker("客户（3）"))
    }

    @Test fun signedAmountsAndChineseNumbersSurviveOcrAndTailChecks() {
        for ((a, b) in listOf("− １００" to "100", "＋￥100" to "￥100", "一百二十" to "二百一十", "10‰" to "10")) {
            val original = "请核对本次订单的最终金额为" + a + "元"
            val altered = "请核对本次订单的最终金额为" + b + "元"
            assertFalse(a, LocalScreenOcrCapture.canWriteContrastResult(original, altered, altered))
            assertFalse(a, nav.bubblesMatchFuzzy(original, altered))
            assertFalse(a, nav.matchesVerifiedTail(altered, listOf(original)))
            assertFalse(a, policy.inputTextSufficientlyMatches(altered, original))
        }
        assertFalse(nav.matchesVerifiedTail("我们已经帮您完成售后登记", listOf("我们已经帮您完成订单登记")))
        assertTrue(nav.matchesVerifiedTail("我们已经帮您完成订单登纪", listOf("我们已经帮您完成订单登记")))
    }

    @Test fun layoutShiftAndPinnedPreviewAreNotActionEvidence() {
        val group = VerifiedSendOcrPolicy.BubbleGroupView("收到", intArrayOf(560, 600, 810, 660))
        assertNull(policy.findConfirmedNewBottomBubble(intArrayOf(560, 500, 810, 560), "收到", 1, listOf(group), "", "收到"))
        fun line(s: String, x: Int, y: Int) = OcrLineBlock(s, intArrayOf(x, y, x + 180, y + 30), .95f)
        assertNull(nav.findExpandedPinnedFoldRow(listOf(line("客户说折叠置顶聊天", 180, 650))))
        assertNull(nav.parseTopWeChatUnreadCount(listOf(line("微信", 300, 50), line("3", 490, 50))))
    }

    @Test fun packagedVerifierCannotSilentlyFailOrCorroborateConflictingAmounts() {
        val health = LocalScreenOcrCapture.SecondPassHealth(verifierExpected = true)
        val block = OcrLineBlock("实付100", intArrayOf(150, 500, 350, 535), .45f, secondPassDiagState = "VERIFIER_UNAVAILABLE")
        repeat(2) { assertFalse(health.requiresRetry(listOf(block))) }
        assertTrue(health.requiresRetry(listOf(block)))
        assertTrue(health.requiresRetry(listOf(block.copy(secondaryText = "实付900", secondaryConfidence = .99f))))
        assertFalse(health.requiresRetry(listOf(block.copy(secondPassDiagState = "LINE_BUDGET_CAP"))))
        assertEquals(0, health.consecutiveFailures)
    }

    @Test fun releasedSessionIsNotReopenedByAnOldMidSessionReceipt() {
        fun right(text: String) = WeChatChatBackfillVerifier.ParsedChatItem(
            text, WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF, "text", "", intArrayOf(500, 510, 850, 560),
        )
        val ack = right("[003] 正文已在客服微信界面显示")
        for (boundary in listOf("[003] 已交还", "[004] 已接管", "[003] 已过期")) {
            assertNull(VerifiedOperatorCommand.extractStickyActiveHandleCode(listOf(right(boundary), ack)))
        }
        assertEquals("003", VerifiedOperatorCommand.extractStickyActiveHandleCode(listOf(right("[003] 已接管"), ack)))
    }

    @Test fun customerCorrectionsAreNotStrippedAsWrappedEchoes() {
        for ((old, changed) in listOf("100" to "900", "100" to "-100", "10.50" to "1050", "AB12" to "AC12", "一百" to "二百")) {
            val recent = listOf("您好，订单余额为" + old + "元请核对")
            assertFalse(old, nav.isLikelyWrappedSelfReplyEcho("订单余额为" + changed + "元请核对", recent))
            assertTrue(old, nav.isLikelyWrappedSelfReplyEcho("|订单余额为" + old + "元请核对", recent))
        }
    }

    @Test fun hardwareDraftHasNoImplicitSurroundingProof() {
        val text = "请确认订单已经帮您登记"
        assertFalse(WeChatVerifiedSendOcr.isHardwareDraftVerified(FocusedInputCheck.UNAVAILABLE, text + "啦", text))
        assertTrue(WeChatVerifiedSendOcr.isHardwareDraftVerified(FocusedInputCheck.UNAVAILABLE, text + "!", text + "！"))
        assertFalse(WeChatVerifiedSendOcr.isHardwareDraftVerified(FocusedInputCheck.MISMATCH, text, text))
    }

    @Test fun cachedCommitAndPendingBubbleCannotCrossLocalVerificationSessions() {
        val contact = VerifiedContactSession(
            verificationId = "v", role = ContactVerificationRole.CUSTOMER, stableContactId = "customer",
            displayTitle = "客户", primaryWechatId = "wx", serverVerificationId = "s", windowId = 22,
            subscriptionId = "sub", bindingVersion = 2,
        )
        val cached = VerifiedSendOcrPolicy.ExactInputCache("customer", "s", 22, "收到", 10, true, contact)
        val pending = VerifiedSendOcrPolicy.PendingPostSendVerification("customer", "s", 22, "收到", null, "", 0, 10, contact)
        assertNotNull(policy.validExactInputFor(cached, "customer", "s", 22, 20, contact))
        assertNotNull(policy.validPendingFor(pending, "customer", "s", 22, 20, contact))
        for (other in listOf(contact.copy(verificationId = "new"), contact.copy(bindingVersion = 3))) {
            assertNull(policy.validExactInputFor(cached, "customer", "s", 22, 20, other))
            assertNull(policy.validPendingFor(pending, "customer", "s", 22, 20, other))
        }
        assertFalse(nav.isLikelyWrappedSelfReplyEcho("100元请核对", listOf("余额为￥100元请核对")))
    }
}
