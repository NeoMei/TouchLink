package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.agent.AgentForegroundService
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.overlay.FloatingOverlayCoordinator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatBaselineHistoryScrollGuardTest {
    private val primaryWxId = "wxid_cs_primary_01"
    private val customerWxId = "wxid_cust_lin"
    private val customerTitle = "林女士"
    private val chatWindowId = 23

    private fun primaryGuardDecision(nowMs: Long = 50_000L): GuardDecision = GuardDecision(
        allowed = true,
        source = WeChatWindowSource.PRIMARY_VERIFIED,
        activeCloneSlot = WeChatSlot.PRIMARY.wire,
        observedWechatId = primaryWxId,
        observedWechatName = "客服主号",
        inAppAccountVerified = true,
    )

    private fun verifiedCustomerSession(
        windowId: Int = chatWindowId,
        verifiedAtMs: Long = 10_600L,
    ): VerifiedContactSession = VerifiedContactSession(
        verificationId = "v_hist_1",
        role = ContactVerificationRole.CUSTOMER,
        stableContactId = customerWxId,
        displayTitle = customerTitle,
        profileNickname = customerTitle,
        primaryWechatId = primaryWxId,
        androidUserId = 0,
        cloneSlot = WeChatSlot.PRIMARY.wire,
        windowId = windowId,
        chatWindowTitle = customerTitle,
        inboundConfirmed = true,
        sourceProof = SOURCE_PROOF_OCR_CONTACT_PROFILE,
        verifiedAtMs = verifiedAtMs,
        expiresAtMs = verifiedAtMs + 900_000L,
        serverVerificationId = "cv_srv_hist_1",
        subscriptionId = "sub_hist_1",
        bindingVersion = 2,
        managedProfileActive = true,
    )

    private fun primaryWindowInput(
        nowMs: Long,
        windowId: Int = chatWindowId,
        nodes: List<UiNodeSummary> = emptyList(),
    ): WindowObservationInput = WindowObservationInput(
        pkg = WECHAT_PACKAGE,
        activity = "com.tencent.mm.ui.LauncherUI",
        windowTitle = "微信",
        windowId = windowId,
        nodeCount = nodes.size,
        nodes = nodes,
        osWindowUserMatchPrimary = true,
        nowMs = nowMs,
        visibleWindows = listOf(
            VisibleWindowMeta(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = windowId,
                isFocused = true,
                isActive = true,
                osWindowUserMatchPrimary = true,
                rootReadable = true,
            )
        ),
    )

    private fun ocrChatBlocks(
        header: String = customerTitle,
        extraBlocks: List<OcrLineBlock> = emptyList(),
    ): List<OcrLineBlock> = listOf(
        OcrLineBlock(header, intArrayOf(380, 60, 620, 110)),
        OcrLineBlock("15:10", intArrayOf(440, 170, 560, 205)),
        OcrLineBlock(
            "历史消息A",
            intArrayOf(150, 240, 560, 300),
            bubbleId = "b1",
            bubbleBoundsNorm = intArrayOf(130, 225, 580, 315),
            hasBubbleContainerProof = true,
        ),
        OcrLineBlock(
            "好的收到",
            intArrayOf(380, 330, 845, 390),
            bubbleId = "b2",
            bubbleBoundsNorm = intArrayOf(360, 315, 860, 405),
            hasBubbleContainerProof = true,
        ),
    ) + extraBlocks + listOf(
        OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
    )

    @Test
    fun scrollUpBeforeBaselineNeverClearsByTimeoutSingleScrollDownOrOldConsentAndRecoversCleanly() {
        val live = WeChatLiveReceptionEngine()
        val sess = verifiedCustomerSession()
        val guardDecision = primaryGuardDecision()
        val t0 = 50_000L

        // Unreturned upward scroll while IDLE (including during verification before clicking 接待).
        live.onScrollEvent(scrolledUp = true, nowMs = t0)

        // 1. Immediate attempt with explicitOneTimeUserConsent = true must reject conservatively with no queued items.
        val immediateReject = live.enableFromOcr(
            ocrBlocks = ocrChatBlocks(),
            input = primaryWindowInput(nowMs = t0 + 50L),
            guardDecision = guardDecision,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = t0 + 50L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.IDLE, immediateReject.status)
        assertEquals("HISTORY_BASELINE_SCROLL_REJECTED", immediateReject.errorCode)
        assertTrue(immediateReject.messageZh.contains("底部"))
        assertTrue(immediateReject.awaitingBottomConfirm)
        assertEquals(0, immediateReject.newlyQueuedCount)
        assertEquals(0, immediateReject.pendingCount)
        assertNull(live.peekNextPending())
        assertTrue(live.peekAllPending().isEmpty())
        assertFalse(immediateReject.debugDiagnostic.contains("BASELINE_SET"))
        assertEquals(
            if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=BASELINE result=REJECT detail=HISTORY_SCROLL_UNRETURNED" else "",
            immediateReject.debugDiagnostic,
        )

        // 2. Timeout alone (10 minutes later) must NOT clear the scroll-up block.
        val timeoutReject = live.enableFromOcr(
            ocrBlocks = ocrChatBlocks(),
            input = primaryWindowInput(nowMs = t0 + 600_000L),
            guardDecision = guardDecision,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = t0 + 600_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.IDLE, timeoutReject.status)
        assertEquals("HISTORY_BASELINE_SCROLL_REJECTED", timeoutReject.errorCode)
        assertEquals(0, timeoutReject.newlyQueuedCount)

        // 3. A random downward scroll event alone must NOT clear the scroll-up block.
        live.onScrollEvent(scrolledUp = false, nowMs = t0 + 601_000L)
        live.onWeChatScrollEvent(scrolledUp = false, windowId = chatWindowId, nowMs = t0 + 601_500L)
        val afterDownScrollReject = live.enableFromOcr(
            ocrBlocks = ocrChatBlocks(),
            input = primaryWindowInput(nowMs = t0 + 602_000L),
            guardDecision = guardDecision,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = t0 + 602_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.IDLE, afterDownScrollReject.status)
        assertEquals("HISTORY_BASELINE_SCROLL_REJECTED", afterDownScrollReject.errorCode)
        assertEquals(0, afterDownScrollReject.newlyQueuedCount)

        // 4. Valid confirmation in the SAME verified primary WeChat session allows retry.
        val bottomConfirmed = live.confirmReturnedToLatestPosition(
            input = primaryWindowInput(nowMs = t0 + 603_000L),
            guardDecision = guardDecision,
            contactSession = sess,
            screenUnlocked = true,
            ocrBlocks = ocrChatBlocks(),
            nowMs = t0 + 603_000L,
        )
        assertEquals("", bottomConfirmed.errorCode)
        assertFalse(bottomConfirmed.awaitingBottomConfirm)

        val enabled = live.enableFromOcr(
            ocrBlocks = ocrChatBlocks(),
            input = primaryWindowInput(nowMs = t0 + 603_100L),
            guardDecision = guardDecision,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = t0 + 603_100L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, enabled.status)
        assertEquals(
            if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=BASELINE result=OK detail=BASELINE_SET" else "",
            enabled.debugDiagnostic,
        )
        assertEquals(0, enabled.newlyQueuedCount)
        assertEquals(0, enabled.pendingCount)
        assertFalse(enabled.awaitingBottomConfirm)

        // 5. Repeated checks on baseline messages do NOT re-report old messages.
        repeat(2) { idx ->
            val stepSame = live.stepFromOcr(
                ocrBlocks = ocrChatBlocks(),
                input = primaryWindowInput(nowMs = t0 + 604_000L + idx * 500L),
                guardDecision = guardDecision,
                contactSession = sess,
                wsOnline = true,
                screenUnlocked = true,
                nowMs = t0 + 604_000L + idx * 500L,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, stepSame.status)
            assertEquals(0, stepSame.newlyQueuedCount)
            assertEquals(0, stepSame.pendingCount)
        }

        // 6. Genuinely new inbound message after baseline is queued once and never re-reported.
        val withNewInbound = ocrChatBlocks(
            extraBlocks = listOf(
                OcrLineBlock(
                    "请问今天能发货吗",
                    intArrayOf(150, 440, 580, 500),
                    bubbleId = "b3",
                    bubbleBoundsNorm = intArrayOf(130, 425, 600, 515),
                    hasBubbleContainerProof = true,
                ),
            ),
        )
        val stepNew = live.stepFromOcr(
            ocrBlocks = withNewInbound,
            input = primaryWindowInput(nowMs = t0 + 606_000L),
            guardDecision = guardDecision,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = t0 + 606_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, stepNew.status)
        assertEquals(1, stepNew.newlyQueuedCount)
        assertEquals("请问今天能发货吗", live.peekNextPending()!!.contentText)

        val repeatAfterNew = live.stepFromOcr(
            ocrBlocks = withNewInbound,
            input = primaryWindowInput(nowMs = t0 + 607_000L),
            guardDecision = guardDecision,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = t0 + 607_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(0, repeatAfterNew.newlyQueuedCount)
        assertEquals(1, repeatAfterNew.pendingCount)
    }

    @Test
    fun notAtBottomFloatingPillAndA11yForwardScrollRejectBaselineWithoutPriorScrollEvent() {
        val live = WeChatLiveReceptionEngine()
        val sess = verifiedCustomerSession()
        val guardDecision = primaryGuardDecision()

        // Right-edge floating "3条新消息" pill -> reject even without prior onScrollEvent.
        val pillBlocks = ocrChatBlocks(
            extraBlocks = listOf(
                OcrLineBlock("3条新消息", intArrayOf(710, 800, 960, 845)),
            ),
        )
        val pillRes = live.enableFromOcr(
            ocrBlocks = pillBlocks,
            input = primaryWindowInput(nowMs = 60_000L),
            guardDecision = guardDecision,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 60_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.IDLE, pillRes.status)
        assertEquals("CHAT_NOT_AT_BOTTOM", pillRes.errorCode)
        assertEquals(0, pillRes.newlyQueuedCount)
        assertEquals(0, pillRes.pendingCount)
        assertTrue(pillRes.awaitingBottomConfirm)
        assertEquals(
            if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=BASELINE result=REJECT detail=NOT_AT_BOTTOM" else "",
            pillRes.debugDiagnostic,
        )

        // Floating "回到底部" pill -> reject as well.
        val jumpBlocks = ocrChatBlocks(
            extraBlocks = listOf(
                OcrLineBlock("回到底部", intArrayOf(740, 805, 960, 845)),
            ),
        )
        val jumpRes = live.enableFromOcr(
            ocrBlocks = jumpBlocks,
            input = primaryWindowInput(nowMs = 61_000L),
            guardDecision = guardDecision,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 61_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.IDLE, jumpRes.status)
        assertEquals("CHAT_NOT_AT_BOTTOM", jumpRes.errorCode)
        assertEquals(0, jumpRes.newlyQueuedCount)

        // Customer left-side chat bubble literally saying "3条新消息" must NOT be mistaken for a floating pill.
        val bubbleNamedSame = ocrChatBlocks(
            extraBlocks = listOf(
                OcrLineBlock("3条新消息", intArrayOf(145, 440, 340, 490)),
            ),
        )
        val cleanRes = live.enableFromOcr(
            ocrBlocks = bubbleNamedSame,
            input = primaryWindowInput(nowMs = 62_000L),
            guardDecision = guardDecision,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 62_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, cleanRes.status)
        if (com.touchlink.android.BuildConfig.DEBUG) {
            assertEquals("LIVE_DIAG phase=BASELINE result=OK detail=BASELINE_SET", cleanRes.debugDiagnostic)
        } else {
            assertEquals("", cleanRes.debugDiagnostic)
        }

        // A11y mode with scrollable node having "fwd" in canScroll -> reject.
        val a11yLive = WeChatLiveReceptionEngine()
        val a11yNotBottomNodes = listOf(
            UiNodeSummary(1, "TextView", "", customerTitle, "", intArrayOf(300, 60, 700, 120), emptyList()),
            UiNodeSummary(
                2,
                "RecyclerView",
                "chat_list",
                "",
                "",
                intArrayOf(0, 148, 1000, 870),
                flags = listOf("scrollable"),
                canScroll = listOf("back", "fwd"),
            ),
            UiNodeSummary(3, "TextView", "", "历史消息A", "", intArrayOf(145, 240, 480, 310), emptyList()),
            UiNodeSummary(4, "TextView", "", "发送", "", intArrayOf(820, 900, 940, 950), emptyList()),
        )
        val a11yReject = a11yLive.enable(
            input = primaryWindowInput(nowMs = 63_000L, nodes = a11yNotBottomNodes),
            guardDecision = guardDecision,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 63_000L,
        )
        assertEquals(LiveReceptionStatus.IDLE, a11yReject.status)
        assertEquals("CHAT_NOT_AT_BOTTOM", a11yReject.errorCode)
        assertEquals(0, a11yReject.newlyQueuedCount)

        // When scrolled to bottom ("back" only, no "fwd"), A11y enable succeeds even after earlier scroll-up.
        a11yLive.onWeChatScrollEvent(scrolledUp = true, windowId = chatWindowId, nowMs = 63_500L)
        val a11yAtBottomNodes = listOf(
            UiNodeSummary(1, "TextView", "", customerTitle, "", intArrayOf(300, 60, 700, 120), emptyList()),
            UiNodeSummary(
                2,
                "RecyclerView",
                "chat_list",
                "",
                "",
                intArrayOf(0, 148, 1000, 870),
                flags = listOf("scrollable"),
                canScroll = listOf("back"),
            ),
            UiNodeSummary(3, "TextView", "", "最新消息", "", intArrayOf(145, 240, 480, 310), emptyList()),
            UiNodeSummary(4, "TextView", "", "发送", "", intArrayOf(820, 900, 940, 950), emptyList()),
        )
        val a11yAccept = a11yLive.enable(
            input = primaryWindowInput(nowMs = 64_000L, nodes = a11yAtBottomNodes),
            guardDecision = guardDecision,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 64_000L,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, a11yAccept.status)
    }

    @Test
    fun foreignWindowCloneAndUnrelatedPagesCannotClearScrollUpBlock() {
        val live = WeChatLiveReceptionEngine()
        val sess = verifiedCustomerSession()
        val guardDecision = primaryGuardDecision()
        val t0 = 70_000L
        live.onWeChatScrollEvent(scrolledUp = true, windowId = chatWindowId, nowMs = t0)

        // Other WeChat windowId -> must reject.
        val otherWin = live.confirmReturnedToLatestPosition(
            input = primaryWindowInput(nowMs = t0 + 100L, windowId = 43),
            guardDecision = guardDecision,
            contactSession = sess,
            screenUnlocked = true,
            ocrBlocks = ocrChatBlocks(),
            nowMs = t0 + 100L,
        )
        assertEquals("WINDOW_CONTEXT_CHANGED", otherWin.errorCode)

        // Foreign / multi-window overlay -> must reject.
        val multiWin = live.confirmReturnedToLatestPosition(
            input = primaryWindowInput(nowMs = t0 + 200L).copy(
                visibleWindows = listOf(
                    VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = chatWindowId, isFocused = true, isActive = true, osWindowUserMatchPrimary = true, rootReadable = true),
                    VisibleWindowMeta(pkg = "com.example.other", windowId = 88, rootReadable = true),
                ),
            ),
            guardDecision = guardDecision,
            contactSession = sess,
            screenUnlocked = true,
            ocrBlocks = ocrChatBlocks(),
            nowMs = t0 + 200L,
        )
        assertEquals("WINDOW_CONTEXT_CHANGED", multiWin.errorCode)

        // Clone window -> must reject.
        val cloneWin = live.confirmReturnedToLatestPosition(
            input = primaryWindowInput(nowMs = t0 + 300L).copy(osWindowUserMatchPrimary = false),
            guardDecision = guardDecision,
            contactSession = sess,
            screenUnlocked = true,
            ocrBlocks = ocrChatBlocks(),
            nowMs = t0 + 300L,
        )
        assertEquals("CLONE_WINDOW_FORBIDDEN", cloneWin.errorCode)

        // Unrelated page: Me tab -> must reject.
        val meTabBlocks = listOf(
            OcrLineBlock("客服主号", intArrayOf(220, 140, 560, 210)),
            OcrLineBlock("微信号：$primaryWxId", intArrayOf(220, 215, 760, 265)),
            OcrLineBlock("服务", intArrayOf(140, 420, 290, 470)),
            OcrLineBlock("微信", intArrayOf(70, 900, 190, 960)),
            OcrLineBlock("我", intArrayOf(800, 900, 920, 960)),
        )
        val meTabRes = live.confirmReturnedToLatestPosition(
            input = primaryWindowInput(nowMs = t0 + 400L),
            guardDecision = guardDecision,
            contactSession = sess,
            screenUnlocked = true,
            ocrBlocks = meTabBlocks,
            nowMs = t0 + 400L,
        )
        assertEquals("NOT_IN_PRIVATE_CHAT", meTabRes.errorCode)

        // Unrelated page: different contact's private chat -> must reject.
        val wrongContactRes = live.confirmReturnedToLatestPosition(
            input = primaryWindowInput(nowMs = t0 + 500L),
            guardDecision = guardDecision,
            contactSession = sess,
            screenUnlocked = true,
            ocrBlocks = ocrChatBlocks(header = "其他联系人"),
            nowMs = t0 + 500L,
        )
        assertEquals("CHAT_CONTACT_MISMATCH", wrongContactRes.errorCode)

        // Same private chat still showing "3条新消息" pill -> must reject.
        val stillPillRes = live.confirmReturnedToLatestPosition(
            input = primaryWindowInput(nowMs = t0 + 600L),
            guardDecision = guardDecision,
            contactSession = sess,
            screenUnlocked = true,
            ocrBlocks = ocrChatBlocks(extraBlocks = listOf(OcrLineBlock("3条新消息", intArrayOf(720, 810, 960, 850)))),
            nowMs = t0 + 600L,
        )
        assertEquals("CHAT_NOT_AT_BOTTOM", stillPillRes.errorCode)

        // Empty nodes with no OCR blocks -> must reject.
        val emptyNodesRes = live.confirmReturnedToLatestPosition(
            input = primaryWindowInput(nowMs = t0 + 700L),
            guardDecision = guardDecision,
            contactSession = sess,
            screenUnlocked = true,
            ocrBlocks = null,
            nowMs = t0 + 700L,
        )
        assertEquals("A11Y_NODES_EMPTY", emptyNodesRes.errorCode)

        // Missing visibleWindows -> must reject.
        val missingVisibleRes = live.confirmReturnedToLatestPosition(
            input = primaryWindowInput(nowMs = t0 + 720L).copy(visibleWindows = emptyList()),
            guardDecision = guardDecision,
            contactSession = sess,
            screenUnlocked = true,
            ocrBlocks = ocrChatBlocks(),
            nowMs = t0 + 720L,
        )
        assertEquals("WINDOW_CONTEXT_CHANGED", missingVisibleRes.errorCode)

        // Sole WeChat window without focus -> must reject.
        val unfocusedRes = live.confirmReturnedToLatestPosition(
            input = primaryWindowInput(nowMs = t0 + 740L).copy(
                visibleWindows = listOf(
                    VisibleWindowMeta(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = chatWindowId,
                        isFocused = false,
                        isActive = true,
                        osWindowUserMatchPrimary = true,
                        rootReadable = true,
                    )
                ),
            ),
            guardDecision = guardDecision,
            contactSession = sess,
            screenUnlocked = true,
            ocrBlocks = ocrChatBlocks(),
            nowMs = t0 + 740L,
        )
        assertEquals("WINDOW_CONTEXT_CHANGED", unfocusedRes.errorCode)

        // Sole WeChat window marked as dialog -> must reject.
        val dialogRes = live.confirmReturnedToLatestPosition(
            input = primaryWindowInput(nowMs = t0 + 760L).copy(
                visibleWindows = listOf(
                    VisibleWindowMeta(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = chatWindowId,
                        isDialog = true,
                        isFocused = true,
                        isActive = true,
                        osWindowUserMatchPrimary = true,
                        rootReadable = true,
                    )
                ),
            ),
            guardDecision = guardDecision,
            contactSession = sess,
            screenUnlocked = true,
            ocrBlocks = ocrChatBlocks(),
            nowMs = t0 + 760L,
        )
        assertEquals("WINDOW_CONTEXT_CHANGED", dialogRes.errorCode)

        // Non-positive windowId -> must reject.
        val nonPositiveWinRes = live.confirmReturnedToLatestPosition(
            input = primaryWindowInput(nowMs = t0 + 780L, windowId = 0).copy(
                visibleWindows = listOf(
                    VisibleWindowMeta(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = 0,
                        isFocused = true,
                        isActive = true,
                        osWindowUserMatchPrimary = true,
                        rootReadable = true,
                    )
                ),
            ),
            guardDecision = guardDecision,
            contactSession = sess.copy(windowId = -1),
            screenUnlocked = true,
            ocrBlocks = ocrChatBlocks(),
            nowMs = t0 + 780L,
        )
        assertEquals("WINDOW_CONTEXT_CHANGED", nonPositiveWinRes.errorCode)

        // Screen locked -> must reject.
        val lockedConfirmRes = live.confirmReturnedToLatestPosition(
            input = primaryWindowInput(nowMs = t0 + 790L),
            guardDecision = guardDecision,
            contactSession = sess,
            screenUnlocked = false,
            ocrBlocks = ocrChatBlocks(),
            nowMs = t0 + 790L,
        )
        assertEquals("SCREEN_LOCKED", lockedConfirmRes.errorCode)

        // Verify none of the invalid attempts unlocked baseline creation.
        val stillBlocked = live.enableFromOcr(
            ocrBlocks = ocrChatBlocks(),
            input = primaryWindowInput(nowMs = t0 + 800L),
            guardDecision = guardDecision,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = t0 + 800L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.IDLE, stillBlocked.status)
        assertEquals("HISTORY_BASELINE_SCROLL_REJECTED", stillBlocked.errorCode)
        assertEquals(0, stillBlocked.newlyQueuedCount)
    }

    @Test
    fun scrollUpDuringProfileVerificationWindowDoesNotPermanentlyBlockTargetChatConfirmation() {
        val live = WeChatLiveReceptionEngine()
        val sess = verifiedCustomerSession(windowId = chatWindowId)
        val guardDecision = primaryGuardDecision()

        // Scroll happened on ContactInfoUI (windowId = 25) during verification.
        live.onWeChatScrollEvent(scrolledUp = true, windowId = 25, nowMs = 80_000L)

        // First attempt on target chat window (23) still conservatively rejects.
        val firstAttempt = live.enableFromOcr(
            ocrBlocks = ocrChatBlocks(),
            input = primaryWindowInput(nowMs = 81_000L, windowId = chatWindowId),
            guardDecision = guardDecision,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 81_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.IDLE, firstAttempt.status)
        assertEquals("HISTORY_BASELINE_SCROLL_REJECTED", firstAttempt.errorCode)

        // Confirming on the verified chat window (23) succeeds and avoids permanent lock.
        val confirmOnChat = live.confirmReturnedToLatestPosition(
            input = primaryWindowInput(nowMs = 82_000L, windowId = chatWindowId),
            guardDecision = guardDecision,
            contactSession = sess,
            screenUnlocked = true,
            ocrBlocks = ocrChatBlocks(),
            nowMs = 82_000L,
        )
        assertEquals("", confirmOnChat.errorCode)

        // If the user scrolls up AGAIN before enabling, baseline must still be rejected.
        live.onWeChatScrollEvent(scrolledUp = true, windowId = chatWindowId, nowMs = 82_500L)
        val secondScrollReject = live.enableFromOcr(
            ocrBlocks = ocrChatBlocks(),
            input = primaryWindowInput(nowMs = 82_700L, windowId = chatWindowId),
            guardDecision = guardDecision,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 82_700L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.IDLE, secondScrollReject.status)
        assertEquals("HISTORY_BASELINE_SCROLL_REJECTED", secondScrollReject.errorCode)
    }

    @Test
    fun controllerConfirmAndEnableAndOverlayCoordinatorProvideActionableChinesePrompt() {
        val guard = WeChatIsolationController.engine
        try {
            guard.resetAllVerificationForManagedChange()
            guard.updateConfig(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    boundWechatId = primaryWxId,
                    subscriptionId = "sub_ctrl_1",
                    bindingVersion = 2,
                )
            )
            WeChatIsolationController.liveEngine.resetSession("init", clearHistoryScrollBlock = true)
            guard.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, customerTitle, nowMs = 90_000L)
            guard.stepContactVerificationFromOcr(
                listOf(
                    OcrLineBlock("微信号：$primaryWxId", intArrayOf(220, 220, 720, 270)),
                    OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
                ),
                primaryWindowInput(nowMs = 90_100L),
                explicitOneTimeUserConsent = true,
            )
            guard.stepContactVerificationFromOcr(
                ocrChatBlocks(),
                primaryWindowInput(nowMs = 90_200L),
                explicitOneTimeUserConsent = true,
            )
            val profileRes = guard.stepContactVerificationFromOcr(
                listOf(
                    OcrLineBlock(customerTitle, intArrayOf(260, 160, 560, 220)),
                    OcrLineBlock("微信号：$customerWxId", intArrayOf(260, 242, 760, 290)),
                    OcrLineBlock("设置备注和标签", intArrayOf(100, 420, 480, 470)),
                    OcrLineBlock("朋友权限", intArrayOf(100, 500, 340, 550)),
                    OcrLineBlock("发消息", intArrayOf(360, 690, 640, 750)),
                ),
                primaryWindowInput(nowMs = 90_300L, windowId = chatWindowId),
                explicitOneTimeUserConsent = true,
            )
            assertTrue(profileRes.reasonZh, profileRes.ok)
            guard.confirmServerContactVerification(
                profileRes.session!!.verificationId,
                "cv_ctrl_1",
                "sub_ctrl_1",
                2,
                nowMs = 90_400L,
            )
            // Return to chat window 23
            val backDecision = guard.onWindowObservation(primaryWindowInput(nowMs = 90_500L, windowId = chatWindowId))
            assertTrue(backDecision.allowed)

            // Simulate user scrolling up in WeChat while IDLE
            WeChatIsolationController.onWeChatScroll(true, windowId = chatWindowId)

            val firstEnable = WeChatIsolationController.enableLiveReceptionFromOcr(
                ocrBlocks = ocrChatBlocks(),
                windowInput = primaryWindowInput(nowMs = 90_600L, windowId = chatWindowId),
                guardDecision = guard.checkScreenshotAllowed(90_600L),
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.IDLE, firstEnable.status)
            assertEquals("HISTORY_BASELINE_SCROLL_REJECTED", firstEnable.errorCode)
            assertTrue(firstEnable.awaitingBottomConfirm)
            assertEquals(0, firstEnable.newlyQueuedCount)

            val coordinator = FloatingOverlayCoordinator()
            val renderReject = coordinator.onReceptionUpdate(
                title = "微信实时接待",
                subtitle = "${firstEnable.errorCode}: ${firstEnable.messageZh}",
                showBackfillActions = true,
                liveActive = false,
                awaitingBottomConfirm = firstEnable.awaitingBottomConfirm,
            )!!
            assertTrue(renderReject.awaitingBottomConfirm)
            assertTrue(renderReject.subtitle.contains("滑回"))
            assertFalse(renderReject.liveActive)

            val retryOk = WeChatIsolationController.confirmAndEnableLiveReceptionFromOcr(
                ocrBlocks = ocrChatBlocks(),
                windowInput = primaryWindowInput(nowMs = 91_000L, windowId = chatWindowId),
                guardDecision = guard.checkScreenshotAllowed(91_000L),
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, retryOk.status)
            assertFalse(retryOk.awaitingBottomConfirm)
            assertEquals(0, retryOk.newlyQueuedCount)

            val repeatCheck = WeChatIsolationController.stepLiveReceptionFromOcr(
                ocrBlocks = ocrChatBlocks(),
                windowInput = primaryWindowInput(nowMs = 91_500L, windowId = chatWindowId),
                guardDecision = guard.checkScreenshotAllowed(91_500L),
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, repeatCheck.status)
            assertEquals(0, repeatCheck.newlyQueuedCount)
            assertEquals(0, repeatCheck.pendingCount)
        } finally {
            WeChatIsolationController.liveEngine.resetSession("cleanup", clearHistoryScrollBlock = true)
            guard.resetAllVerificationForManagedChange()
            guard.updateConfig(WeChatIsolationConfig())
            AgentRuntime.setWechatLiveState(WeChatIsolationController.liveEngine.snapshotState())
        }
    }

    @Test
    fun pendingLiveBottomConfirmSlotNeverConsumesAcrossCustomerWindowConsentOrWithoutExplicitTap() {
        val slot = AgentForegroundService.LiveBottomConfirmSlot()
        val live = WeChatLiveReceptionEngine()
        val guardDecision = primaryGuardDecision()
        val sessA = verifiedCustomerSession(windowId = chatWindowId, verifiedAtMs = 10_600L)
        val sessB = sessA.copy(
            verificationId = "v_hist_2",
            stableContactId = "wxid_cust_wang",
            displayTitle = "王先生",
            profileNickname = "王先生",
            chatWindowTitle = "王先生",
            serverVerificationId = "cv_srv_hist_2",
            verifiedAtMs = 12_000L,
            expiresAtMs = 912_000L,
        )

        // Rejected baseline sets awaiting confirm scoped strictly to sessA + chatWindowId.
        live.onWeChatScrollEvent(scrolledUp = true, windowId = chatWindowId, nowMs = 50_000L)
        val rejectedA = live.enableFromOcr(
            ocrBlocks = ocrChatBlocks(),
            input = primaryWindowInput(nowMs = 50_100L),
            guardDecision = guardDecision,
            contactSession = sessA,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 50_100L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals("HISTORY_BASELINE_SCROLL_REJECTED", rejectedA.errorCode)
        assertTrue(live.isAwaitingLatestBottomConfirmFor(sessA, chatWindowId))
        assertFalse(live.isAwaitingLatestBottomConfirmFor(sessB, chatWindowId))
        assertFalse(live.isAwaitingLatestBottomConfirmFor(sessA, 45))
        assertFalse(live.isAwaitingLatestBottomConfirmFor(sessA, 0))

        // 1. Without explicit tap on 「已到底」, slot must NOT arm.
        assertFalse(
            slot.arm(
                AgentForegroundService.PendingLiveBottomConfirmTicket(
                    consentSessionId = 101L,
                    ocrMode = "live_baseline",
                    verificationEpoch = 7L,
                    windowId = chatWindowId,
                    primaryWechatId = sessA.primaryWechatId,
                    stableContactId = sessA.stableContactId,
                    serverVerificationId = sessA.serverVerificationId,
                    liveSessionEpoch = 3L,
                    scrollBlockAtMs = live.currentHistoryScrollBlockAtMs(),
                    explicitUserBottomConfirmTap = false,
                )
            )
        )
        assertNull(slot.peekForTest())

        // 2. Arm with explicit tap for sessA / window 23 / consent 102, then test cross-customer, cross-window, cross-consent rejections.
        fun armValidTicket(consentId: Long = 102L, scrollAtMs: Long = live.currentHistoryScrollBlockAtMs()) {
            assertTrue(
                slot.arm(
                    AgentForegroundService.PendingLiveBottomConfirmTicket(
                        consentSessionId = consentId,
                        ocrMode = "live_baseline",
                        verificationEpoch = 7L,
                        windowId = chatWindowId,
                        primaryWechatId = sessA.primaryWechatId,
                        stableContactId = sessA.stableContactId,
                        serverVerificationId = sessA.serverVerificationId,
                        liveSessionEpoch = 3L,
                        scrollBlockAtMs = scrollAtMs,
                        explicitUserBottomConfirmTap = true,
                    )
                )
            )
        }

        // Different customer -> rejected and cleared (not reusable).
        armValidTicket(102L)
        assertFalse(
            slot.consumeIfMatches(
                consentSessionId = 102L,
                ocrMode = "live_baseline",
                verificationEpoch = 7L,
                windowId = chatWindowId,
                primaryWechatId = sessB.primaryWechatId,
                stableContactId = sessB.stableContactId,
                serverVerificationId = sessB.serverVerificationId,
                liveSessionEpoch = 3L,
                scrollBlockAtMs = live.currentHistoryScrollBlockAtMs(),
                awaitingBottomConfirmActive = true,
            )
        )
        assertNull(slot.peekForTest())

        // Different window -> rejected.
        armValidTicket(103L)
        assertFalse(
            slot.consumeIfMatches(
                consentSessionId = 103L,
                ocrMode = "live_baseline",
                verificationEpoch = 7L,
                windowId = 45,
                primaryWechatId = sessA.primaryWechatId,
                stableContactId = sessA.stableContactId,
                serverVerificationId = sessA.serverVerificationId,
                liveSessionEpoch = 3L,
                scrollBlockAtMs = live.currentHistoryScrollBlockAtMs(),
                awaitingBottomConfirmActive = true,
            )
        )

        // Different consentSessionId -> rejected.
        armValidTicket(104L)
        assertFalse(
            slot.consumeIfMatches(
                consentSessionId = 105L,
                ocrMode = "live_baseline",
                verificationEpoch = 7L,
                windowId = chatWindowId,
                primaryWechatId = sessA.primaryWechatId,
                stableContactId = sessA.stableContactId,
                serverVerificationId = sessA.serverVerificationId,
                liveSessionEpoch = 3L,
                scrollBlockAtMs = live.currentHistoryScrollBlockAtMs(),
                awaitingBottomConfirmActive = true,
            )
        )

        // Different verificationEpoch -> rejected.
        armValidTicket(106L)
        assertFalse(
            slot.consumeIfMatches(
                consentSessionId = 106L,
                ocrMode = "live_baseline",
                verificationEpoch = 8L,
                windowId = chatWindowId,
                primaryWechatId = sessA.primaryWechatId,
                stableContactId = sessA.stableContactId,
                serverVerificationId = sessA.serverVerificationId,
                liveSessionEpoch = 3L,
                scrollBlockAtMs = live.currentHistoryScrollBlockAtMs(),
                awaitingBottomConfirmActive = true,
            )
        )

        // Exact match -> consumed once, and second consume fails.
        armValidTicket(107L)
        assertTrue(
            slot.consumeIfMatches(
                consentSessionId = 107L,
                ocrMode = "live_baseline",
                verificationEpoch = 7L,
                windowId = chatWindowId,
                primaryWechatId = sessA.primaryWechatId,
                stableContactId = sessA.stableContactId,
                serverVerificationId = sessA.serverVerificationId,
                liveSessionEpoch = 3L,
                scrollBlockAtMs = live.currentHistoryScrollBlockAtMs(),
                awaitingBottomConfirmActive = live.isAwaitingLatestBottomConfirmFor(sessA, chatWindowId),
            )
        )
        assertFalse(
            slot.consumeIfMatches(
                consentSessionId = 107L,
                ocrMode = "live_baseline",
                verificationEpoch = 7L,
                windowId = chatWindowId,
                primaryWechatId = sessA.primaryWechatId,
                stableContactId = sessA.stableContactId,
                serverVerificationId = sessA.serverVerificationId,
                liveSessionEpoch = 3L,
                scrollBlockAtMs = live.currentHistoryScrollBlockAtMs(),
                awaitingBottomConfirmActive = live.isAwaitingLatestBottomConfirmFor(sessA, chatWindowId),
            )
        )
    }
}
