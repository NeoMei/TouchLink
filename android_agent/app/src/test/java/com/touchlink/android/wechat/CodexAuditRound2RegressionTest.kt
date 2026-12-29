package com.touchlink.android.wechat

import com.touchlink.android.a11y.ImeCommitPolicy
import com.touchlink.android.net.WsEventAckProtocol
import com.touchlink.android.wechat.WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
import com.touchlink.android.wechat.WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
import com.touchlink.android.wechat.WeChatChatBackfillVerifier.ParsedChatItem
import com.touchlink.android.wechat.WeChatOcrChatNavigator.PrimaryScreenKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CodexAuditRound2RegressionTest {
    private val nav = WeChatOcrChatNavigator
    private val policy = VerifiedSendOcrPolicy
    private fun left(text: String) = ParsedChatItem(text, LEFT_INBOUND, "text", "", intArrayOf(160, 510, 520, 555))
    private fun right(text: String) = ParsedChatItem(text, RIGHT_SELF, "text", "", intArrayOf(610, 610, 800, 655))
    private val contact = VerifiedContactSession(
        verificationId = "v", role = ContactVerificationRole.CUSTOMER, stableContactId = "customer",
        displayTitle = "客户", primaryWechatId = "wx", serverVerificationId = "s", windowId = 22,
        subscriptionId = "sub", bindingVersion = 2,
    )

    @Test fun criticalFieldsSurviveAllOcrComparisons() {
        for ((a, b) in listOf(
            "100%" to "100", "-100元" to "100元", "+100" to "-100", "￥100元" to "$100元",
            "€10" to "£10", "实付10.50" to "实付1050", "AB12" to "AC12", "(A)" to "(^_^)",
        )) {
            val original = "请确认订单信息$a"
            val altered = "请确认订单信息$b"
            assertFalse(a, LocalScreenOcrCapture.canWriteContrastResult(original, altered, altered))
            assertFalse(a, LocalScreenOcrCapture.canAdoptHighConfidenceSecondaryOnLowPrimary(
                original, .4f, altered, .95f, listOf(altered),
            ))
            assertFalse(a, nav.bubblesMatchFuzzy(original, altered))
            assertFalse(a, policy.inputTextSufficientlyMatches(original, altered))
        }
        assertTrue(LocalScreenOcrCapture.canAdoptHighConfidenceSecondaryOnLowPrimary(
            "请确认设有错別字(A)", .46f, "请确认没有错别字(A)", .95f, emptyList(),
        ))
        assertEquals(policy.criticalTokens("￥１００．５０％"), policy.criticalTokens("¥100.50%"))
    }

    @Test fun sandwichRequiresConfirmedTailEvenWithKnownCustomerAnchor() {
        nav.recordRecentSelfReply(contact.stableContactId, "已处理")
        fun collect(proofs: List<String>) = nav.collectNewInboundBubblesFromPrivateChat(
            listOf(right("收到"), left("好的"), left("旧订单需要开票"), right("已处理")),
            listOf("好的"), emptySet(), null, false, 0, nav.getRecentSelfReplies(contact.stableContactId), proofs,
        )
        assertTrue(collect(emptyList()).isEmpty())
        assertFalse(nav.matchesVerifiedTail("好的", emptyList()))
        assertFalse(nav.matchesVerifiedTail("已处理完成", listOf("已处理完啦")))
        assertFalse(nav.matchesVerifiedTail("收到", listOf("收到", "其他回复")))
        nav.recordConfirmedReply(contact, "已处理", 1000)
        assertTrue(collect(nav.verifiedTail(contact.copy(serverVerificationId = "other"), 1100)).isEmpty())
        assertTrue(collect(nav.verifiedTail(contact, 62000)).isEmpty())
        assertEquals(1, collect(nav.verifiedTail(contact, 1100)).size)
    }

    @Test fun fullDraftAndOriginalSessionAreRequired() {
        fun matches(raw: String?, pos: Int, offset: Int = 0) =
            ImeCommitPolicy.isExactSurroundingMatch(ImeCommitPolicy.parseSurroundingSlice(raw, offset, pos), "原文")
        assertFalse(matches(null, 0))
        assertFalse(matches("原文他人草稿", 2))
        assertFalse(matches("原 文", 3))
        assertFalse(matches("原文", 0))
        assertFalse(matches("原文", 2, 1))
        assertTrue(matches("原文", 2))
        for (changed in listOf(null, contact.copy(windowId = 21), contact.copy(bindingVersion = 3),
            contact.copy(stableContactId = "other"), contact.copy(verificationId = "v2"))) {
            assertFalse(policy.sameSession(contact, changed))
        }
    }

    @Test fun lateReceiptOnlyConsumesAlreadySubmittedStickyReply() {
        val rows = listOf(right("[003] 已接管"), left("先安排发货"), left("随后发票"),
            right("[003] 正文已在客服微信界面显示（非客户已读回执）"))
        val cmd = VerifiedOperatorCommand
        assertNull(cmd.selectPendingOperatorEntry(rows, allowStickyReply = true) { _, _ -> false })
        val next = cmd.selectPendingOperatorEntry(rows, allowStickyReply = true) { _, text -> text == "先安排发货" }
        assertEquals("随后发票", next?.canonicalText)
        val other = rows.dropLast(1) + right("[004] 正文已在客服微信界面显示")
        assertNull(cmd.selectPendingOperatorEntry(other, allowStickyReply = true) { _, text -> text == "先安排发货" })
        assertNotEquals(cmd.submissionDigest("s", 1, "a", "好", "003"), cmd.submissionDigest("s", 1, "a", "好", "004"))
    }

    @Test fun shiftedHistoricalBubbleBelowBaselineIsNeverConfirmed() {
        fun group(text: String, y: Int) = VerifiedSendOcrPolicy.BubbleGroupView(text, intArrayOf(520, y, 850, y + 40))
        assertNull(policy.findConfirmedNewBottomBubble(
            group("旧", 200).bounds, "旧", 0, listOf(group("相同", 320), group("更晚", 400)), "", "相同",
        ))
    }

    @Test fun splitHeaderAndBoundedColdStartPatrol() {
        fun line(text: String, x: Int, y: Int) = OcrLineBlock(text, intArrayOf(x, y, x + 80, y + 30), confidence = .98f)
        val title = line("微信", 410, 55)
        assertEquals(3, nav.parseTopWeChatUnreadCount(listOf(title, line("(3)", 510, 60))))
        assertEquals(3, nav.parseTopWeChatUnreadCount(listOf(title, line("（", 510, 55), line("3）", 590, 55))))
        assertNull(nav.parseTopWeChatUnreadCount(listOf(title, line("（", 510, 55))))
        assertEquals(0, nav.parseTopWeChatUnreadCount(listOf(title, line("(3)", 510, 170))))
        val frame = WeChatOcrChatNavigator.WindowOcrFrame(
            10, "", true, emptyList(), listOf(title), topHeaderCleanZeroUnread = true,
        )
        assertFalse(nav.canReportClean(frame, false))
        assertFalse(nav.canReportClean(frame.copy(redBadgeTitles = setOf("客户")), true))
        assertTrue(nav.canReportClean(frame, true))
        assertEquals(4, nav.unreadJumpBudget(null, 3, 0))
        assertEquals(0, nav.unreadJumpBudget(3, 3, 0))
        assertNotNull(nav.pinnedControl(listOf(line("16个置顶聊天", 400, 230)), true))
        assertNotNull(nav.pinnedControl(listOf(line("折叠置顶聊天", 400, 420)), false))
        assertNull(nav.pinnedControl(listOf(line("客户说16个置顶聊天", 400, 230)), true))
    }

    @Test fun interruptAtLaunchOrPauseRequeuesExactlyOnce() = runBlocking {
        var count = 0
        runCatching { nav.withQueuedContact({ count++ }) { throw CancellationException("launch") } }
        nav.withQueuedContact({ count++ }) { false }
        nav.withQueuedContact({ count++ }) { true }
        assertEquals(2, count)
    }

    @Test fun backRequiresSamePageAndWindowAndNoPause() {
        val frame = WeChatOcrChatNavigator.WindowOcrFrame(10, "", true, emptyList(), emptyList())
        val search = PrimaryScreenKind.SearchPage(frame)
        assertTrue(nav.canBackAfterIme(search, search, 10, 10, 10, false))
        assertFalse(nav.canBackAfterIme(search, search, 10, 10, 10, true))
        assertFalse(nav.canBackAfterIme(search, search, 10, 11, 11, false))
        assertFalse(nav.canBackAfterIme(search, PrimaryScreenKind.SubPage(frame), 10, 10, 10, false))
    }

    @Test fun independentOrLongMediaTextCannotBeCombined() {
        fun item(text: String) = WeChatOcrChatNavigator.InboundBubbleCandidate(text, text, "", 1)
        assertFalse(nav.canMergeCard(listOf(item("卡片"), item("单独的追问"))))
        assertFalse(nav.canMergeCard(listOf(item("字".repeat(241)))))
        assertTrue(nav.canMergeCard(listOf(item("卡片"))))
    }

    @Test fun repeatedSecondaryFailuresRequireRetryUntilHealthy() {
        val health = LocalScreenOcrCapture.SecondPassHealth()
        fun block(state: String) = OcrLineBlock("低置信", intArrayOf(1, 1, 5, 5), confidence = .41f, secondPassDiagState = state)
        assertFalse(health.requiresRetry(listOf(block("TIMEOUT_INIT"))))
        assertFalse(health.requiresRetry(listOf(block("TIMEOUT_INFERENCE"))))
        assertTrue(health.requiresRetry(listOf(block("SKIPPED_IN_FLIGHT"))))
        assertEquals(2L, health.timeouts)
        assertEquals(1L, health.skips)
        assertFalse(health.requiresRetry(listOf(block("COMPLETED"))))
        assertEquals(0, health.consecutiveFailures)
    }

    @Test fun onlyEnqueuedFrameCanTimeOutWaitingForAck() = runBlocking {
        val pending = mutableMapOf<String, kotlinx.coroutines.CompletableDeferred<org.json.JSONObject>>()
        var dispatched = 0
        suspend fun attempt(send: () -> Boolean) = runCatching {
            WsEventAckProtocol.awaitAck(pending, "id", 10, { dispatched++ }, send)
        }.exceptionOrNull()
        assertTrue(attempt { false } is IllegalStateException)
        assertTrue(attempt { throw java.io.IOException("offline") } is java.io.IOException)
        assertEquals(0, dispatched)
        assertTrue(attempt { true } is WsEventAckProtocol.AckTimeout)
        assertEquals(1, dispatched)
        assertTrue(pending.isEmpty())
    }

    @Test fun round2_5_postHideImeCheckCommaNumberTokensBudgetCapAndLeftPinnedRow() {
        // 1. Chinese sentence comma before digits must not mismatch when wrapped line inserts a space
        assertEquals(policy.criticalTokens("好的，100元已帮您登记"), policy.criticalTokens("好的， 100元已帮您登记"))
        assertTrue(policy.inputTextSufficientlyMatches("好的, 100元已帮您登记!", "好的，100元已帮您登记！"))
        assertEquals(policy.criticalTokens("型号A-1确认"), policy.criticalTokens("型号A - 1确认"))
        assertEquals(listOf(".", "50"), policy.criticalTokens("折扣.50"))
        assertNotEquals(policy.criticalTokens("折扣.50"), policy.criticalTokens("折扣50"))

        // 2. Post-hide IME 3-state verification: MISMATCH always rejects; UNAVAILABLE after BACK allows surround-proven OCR match
        val check = com.touchlink.android.a11y.AgentAccessibilityService.FocusedInputCheck::class
        assertNotNull(check)
        assertFalse(
            WeChatVerifiedSendOcr.isPostHideInputVerified(
                imeCheck = com.touchlink.android.a11y.AgentAccessibilityService.FocusedInputCheck.MISMATCH,
                ocrInputText = "好的，100元",
                expectedText = "好的，100元",
                surroundProvenAtCommit = true,
            )
        )
        assertTrue(
            WeChatVerifiedSendOcr.isPostHideInputVerified(
                imeCheck = com.touchlink.android.a11y.AgentAccessibilityService.FocusedInputCheck.UNAVAILABLE,
                ocrInputText = "好的, 100元!",
                expectedText = "好的，100元！",
                surroundProvenAtCommit = true,
            )
        )
        assertFalse(
            WeChatVerifiedSendOcr.isPostHideInputVerified(
                imeCheck = com.touchlink.android.a11y.AgentAccessibilityService.FocusedInputCheck.UNAVAILABLE,
                ocrInputText = "好的, 900元!",
                expectedText = "好的，100元！",
                surroundProvenAtCommit = true,
            )
        )

        // 3. LINE_BUDGET_CAP and VERIFIER_UNAVAILABLE must never trip SecondPassHealth into permanent self-DOS
        val health = LocalScreenOcrCapture.SecondPassHealth()
        fun lowBlk(state: String, secConf: Float = Float.NaN) =
            OcrLineBlock("低置信", intArrayOf(180, 500, 620, 540), confidence = .42f, secondaryConfidence = secConf, secondPassDiagState = state)
        repeat(5) {
            assertFalse(health.requiresRetry(listOf(lowBlk("LINE_BUDGET_CAP"))))
            assertFalse(health.requiresRetry(listOf(lowBlk("VERIFIER_UNAVAILABLE"))))
        }
        assertEquals(5L, health.budgetCaps)
        assertEquals(0, health.consecutiveFailures)
        // If all blocks already have high secondary confidence, even 3 skips do not discard a corroborated frame
        val health2 = LocalScreenOcrCapture.SecondPassHealth()
        repeat(3) {
            assertFalse(health2.requiresRetry(listOf(lowBlk("SKIPPED_IN_FLIGHT", secConf = .96f))))
        }

        // 4. matchesVerifiedTail tolerates ML Kit punctuation normalization on long replies while keeping <6-char phrases strict
        assertTrue(nav.matchesVerifiedTail("您好,订单100元已经帮您确认!", listOf("您好，订单 100 元已经帮您确认！")))
        assertFalse(nav.matchesVerifiedTail("您好,订单900元已经帮您确认!", listOf("您好，订单 100 元已经帮您确认！")))
        assertFalse(nav.matchesVerifiedTail("已处理好", listOf("已处理完")))

        // 5. Left-aligned pinned row (`cx = 240 < 250`) and chevron suffix are recognized
        assertNotNull(nav.pinnedControl(listOf(OcrLineBlock("16个置顶聊天 >", intArrayOf(145, 220, 335, 255), .95f)), expand = true))
        assertNotNull(nav.pinnedControl(listOf(OcrLineBlock("^ 折叠置顶聊天", intArrayOf(150, 720, 360, 755), .95f)), expand = false))
    }
}
