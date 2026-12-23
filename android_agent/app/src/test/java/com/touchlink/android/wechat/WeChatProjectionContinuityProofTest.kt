package com.touchlink.android.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatProjectionContinuityProofTest {
    private val boundWechatId = "wxid_cs_primary"
    private val binding = WeChatBindingSnapshot(
        subscriptionId = "sub_proof_1",
        bindingVersion = 3,
        managedProfileActive = true,
    )
    private val singleAppSignals = ProjectionScopeSignals(
        projectionSessionId = "proj_sess_1",
        userChoiceConfigUsed = true,
        callbackRegistered = true,
        projectionActive = true,
        projectionStopped = false,
        capturedContentVisible = true,
        occludedVisibilityDropObserved = true,
        unexpectedResizeObserved = false,
        systemAppSelectorSucceeded = true,
        selectorBackedOut = false,
        selectorActivityName = ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY,
        selectorPromptFlowId = "flow_182",
        selectorPromptEpoch = 7L,
        visibilityCallbackCount = 1,
        targetDisappearedObserved = false,
    )

    private fun spec(
        role: ContactVerificationRole = ContactVerificationRole.CUSTOMER,
        pairingCode: String = "",
        expectedTargetName: String = "林女士",
        expectedStableContactId: String = "",
        ttlMs: Long = 120_000L,
    ) = ContinuitySessionConfig(
        flowId = "flow_182",
        role = role,
        epoch = 7L,
        boundPrimaryWechatId = boundWechatId,
        bindingSnapshot = binding,
        projectionSessionId = "proj_sess_1",
        startedAtMs = 10_000L,
        ttlMs = ttlMs,
        expectedTargetName = expectedTargetName,
        pairingCode = pairingCode,
        expectedStableContactId = expectedStableContactId,
    )

    private fun env(
        nowMs: Long = 11_000L,
        role: ContactVerificationRole = ContactVerificationRole.CUSTOMER,
        flowId: String = "flow_182",
        epoch: Long = 7L,
        bindingSnapshot: WeChatBindingSnapshot = binding,
        signals: ProjectionScopeSignals = singleAppSignals,
        activity: String = "com.tencent.mm.ui.LauncherUI",
        reportedWindowId: Int = 101,
        taskId: Int = 55,
        osMatch: Boolean? = null,
        visibleWindows: List<VisibleWindowMeta> = listOf(
            VisibleWindowMeta(
                pkg = "",
                windowId = reportedWindowId,
                isFocused = true,
                isActive = true,
                osWindowUserMatchPrimary = null,
                rootReadable = false, // A11y tree often empty on OnePlus
            )
        ),
        pkg: String = WECHAT_PACKAGE,
        screenInteractive: Boolean = true,
        deviceLocked: Boolean = false,
        windowTitle: String = "",
        dualAppChooserActive: Boolean = false,
        notifCode: String = "",
    ) = ContinuityEnvironmentSnapshot(
        nowMs = nowMs,
        flowId = flowId,
        role = role,
        epoch = epoch,
        bindingSnapshot = bindingSnapshot,
        scopeSignals = signals,
        screenInteractive = screenInteractive,
        deviceLocked = deviceLocked,
        observedPkg = pkg,
        observedActivity = activity,
        reportedWindowId = reportedWindowId,
        taskId = taskId,
        osWindowUserMatchPrimary = osMatch,
        windowTitle = windowTitle,
        visibleWindows = visibleWindows,
        dualAppChooserActive = dualAppChooserActive,
        verifiedNotificationPairingCode = notifCode,
    )

    private val meBlocks = listOf(
        OcrLineBlock("昵称：客服主号", intArrayOf(220, 170, 620, 215)),
        OcrLineBlock("微信号：$boundWechatId", intArrayOf(220, 225, 760, 275)),
        OcrLineBlock("服务", intArrayOf(140, 420, 290, 470)),
        OcrLineBlock("收藏", intArrayOf(140, 520, 290, 570)),
        OcrLineBlock("微信", intArrayOf(80, 910, 180, 960)),
        OcrLineBlock("我", intArrayOf(820, 910, 920, 960)),
    )

    private fun chatBlocks(
        title: String = "林女士",
        inboundLine: String = "你好，帮我查下订单进度",
        outboundLine: String = "好的，马上核对",
    ): List<OcrLineBlock> = listOf(
        OcrLineBlock(title, intArrayOf(380, 60, 620, 110)),
        OcrLineBlock("15:10", intArrayOf(440, 170, 560, 205)),
        OcrLineBlock(
            inboundLine,
            intArrayOf(150, 240, 610, 290),
            bubbleId = "ocr_b_1",
            bubbleBoundsNorm = intArrayOf(132, 226, 640, 310),
            hasBubbleContainerProof = true,
        ),
        OcrLineBlock(outboundLine, intArrayOf(340, 360, 845, 410)),
        OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
    )

    private val singleChatInfoBlocks = listOf(
        OcrLineBlock("聊天信息", intArrayOf(120, 55, 360, 105)),
        OcrLineBlock("林女士", intArrayOf(100, 180, 240, 225)),
        OcrLineBlock("查找聊天内容", intArrayOf(100, 360, 420, 410)),
        OcrLineBlock("消息免打扰", intArrayOf(100, 480, 380, 530)),
        OcrLineBlock("置顶聊天", intArrayOf(100, 560, 340, 610)),
    )

    private fun profileBlocks(
        displayName: String = "林女士",
        wxid: String = "wxid_cust_alpha_1",
    ) = listOf(
        OcrLineBlock(displayName, intArrayOf(260, 160, 560, 220)),
        OcrLineBlock("微信号：$wxid", intArrayOf(260, 235, 760, 285)),
        OcrLineBlock("设置备注和标签", intArrayOf(100, 420, 480, 470)),
        OcrLineBlock("朋友权限", intArrayOf(100, 500, 340, 550)),
        OcrLineBlock("发消息", intArrayOf(360, 690, 640, 750)),
    )

    private fun advanceToReturnReady(
        proof: WeChatProjectionContinuityProof,
        role: ContactVerificationRole = ContactVerificationRole.CUSTOMER,
        chatMessages: List<OcrLineBlock> = chatBlocks(),
        wxid: String = "wxid_cust_alpha_1",
        notifCode: String = "",
    ) {
        assertFalse(proof.allowAutomationAction())
        val s1 = proof.step(env(nowMs = 10_200L, role = role, reportedWindowId = 101), meBlocks)
        assertTrue(s1.ok)
        assertEquals(ContinuityProofStage.NEED_PRIVATE_CHAT, s1.stage)
        assertNull(s1.receipt)

        val s2 = proof.step(
            env(nowMs = 10_400L, role = role, reportedWindowId = 101, notifCode = notifCode),
            chatMessages,
        )
        assertTrue(s2.ok)
        assertEquals(ContinuityProofStage.NEED_CHAT_INFO, s2.stage)
        assertTrue(s2.anchorCount >= 1)
        assertNull(s2.receipt)

        val s3 = proof.step(
            env(nowMs = 10_600L, role = role, activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 102),
            singleChatInfoBlocks,
        )
        assertTrue(s3.ok)
        assertEquals(ContinuityProofStage.NEED_CONTACT_PROFILE, s3.stage)
        assertNull(s3.receipt)

        val s4 = proof.step(
            env(nowMs = 10_800L, role = role, activity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 103),
            profileBlocks(wxid = wxid),
        )
        assertTrue(s4.ok)
        assertEquals(ContinuityProofStage.NEED_RETURN_CHAT_INFO, s4.stage)
        assertFalse(s4.verified)
        assertNull(s4.receipt) // Must NOT emit before returning through chat info to original chat

        val s5 = proof.step(
            env(nowMs = 11_000L, role = role, activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 102),
            singleChatInfoBlocks,
        )
        assertTrue(s5.ok)
        assertEquals(ContinuityProofStage.NEED_RETURN_PRIVATE_CHAT, s5.stage)
        assertNull(s5.receipt)
    }

    @Test
    fun `customer flow succeeds across 3 OnePlus windowIds with empty a11y trees and null osMatch and keeps outcomes redacted`() {
        val proof = WeChatProjectionContinuityProof(spec())
        advanceToReturnReady(proof)

        val finalRes = proof.step(
            env(nowMs = 11_200L, activity = "com.tencent.mm.ui.LauncherUI", reportedWindowId = 101),
            chatBlocks(),
        )
        assertTrue(finalRes.ok)
        assertTrue(finalRes.verified)
        assertFalse(finalRes.actionsAllowed)
        assertEquals(ContinuityProofStage.VERIFIED, finalRes.stage)
        assertTrue(finalRes.matchedReturnAnchorCount >= 1)
        val receipt = finalRes.receipt
        assertNotNull(receipt)
        assertEquals("wxid_cust_alpha_1", receipt!!.stableContactId)
        assertEquals(101, receipt.chatWindowId)
        assertEquals(102, receipt.chatInfoWindowId)
        assertEquals(103, receipt.profileWindowId)

        // Outcome, receipt, config, and env summaries contain zero raw message bodies, display names, or stable WeChat IDs.
        assertFalse(finalRes.toString().contains("帮我查下订单进度"))
        assertFalse(finalRes.toString().contains("林女士"))
        assertFalse(finalRes.toString().contains("wxid_cust_alpha_1"))
        assertFalse(receipt.toString().contains("wxid_cust_alpha_1"))
        val replay = proof.step(env(nowMs = 11_300L, reportedWindowId = 101), chatBlocks())
        assertFalse(replay.ok)
        assertEquals("SESSION_ALREADY_COMPLETED", replay.errorCode)
        assertNull(replay.receipt)

        // Return-to-chat anchor continuity across CJK fullwidth <-> halfwidth punctuation & post-comma bearing space jitter
        val jitterProof = WeChatProjectionContinuityProof(spec())
        val step2CorroboratedChat = listOf(
            OcrLineBlock("林女士", intArrayOf(380, 60, 620, 110)),
            OcrLineBlock("15：10", intArrayOf(440, 170, 560, 205), confidence = 0.61f, secondaryText = "15:10", secondaryConfidence = 0.96f),
            OcrLineBlock(
                text = "你好，帮我查下订单进度？",
                boundsNorm = intArrayOf(150, 240, 610, 290),
                confidence = 0.58f,
                bubbleId = "ocr_b_1",
                bubbleBoundsNorm = intArrayOf(132, 226, 640, 310),
                hasBubbleContainerProof = true,
                secondaryText = "你好,帮我查下订单进度?",
                secondaryConfidence = 0.97f,
            ),
            OcrLineBlock("好的，马上核对！", intArrayOf(340, 360, 845, 410), confidence = 0.60f, secondaryText = "好的,马上核对!", secondaryConfidence = 0.96f),
            OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
        )
        advanceToReturnReady(jitterProof, chatMessages = step2CorroboratedChat)
        val jitterReturnRes = jitterProof.step(
            env(nowMs = 11_200L, activity = "com.tencent.mm.ui.LauncherUI", reportedWindowId = 101),
            chatBlocks(inboundLine = "你好, 帮我查下订单进度?", outboundLine = "好的, 马上核对!"),
        )
        assertTrue(jitterReturnRes.ok)
        assertTrue(jitterReturnRes.verified)
        assertEquals(ContinuityProofStage.VERIFIED, jitterReturnRes.stage)
        assertTrue(jitterReturnRes.matchedReturnAnchorCount >= 1)
    }

    @Test
    fun `manager flow requires pairing code and rejects missing or mismatched code`() {
        val okProof = WeChatProjectionContinuityProof(
            spec(role = ContactVerificationRole.MANAGER, pairingCode = "AB12", expectedTargetName = "王经理")
        )
        val mgrChat = chatBlocks(title = "王经理", inboundLine = "绑定 AB12", outboundLine = "收到")
        assertTrue(okProof.step(env(nowMs = 10_200L, role = ContactVerificationRole.MANAGER, reportedWindowId = 101), meBlocks).ok)
        assertTrue(okProof.step(env(nowMs = 10_400L, role = ContactVerificationRole.MANAGER, reportedWindowId = 101), mgrChat).ok)
        assertTrue(okProof.step(env(nowMs = 10_600L, role = ContactVerificationRole.MANAGER, activity = "SingleChatInfoUI", reportedWindowId = 102), singleChatInfoBlocks).ok)
        assertTrue(
            okProof.step(
                env(nowMs = 10_800L, role = ContactVerificationRole.MANAGER, activity = "ContactInfoUI", reportedWindowId = 103),
                profileBlocks(displayName = "王经理", wxid = "wxid_mgr_1"),
            ).ok
        )
        assertTrue(okProof.step(env(nowMs = 11_000L, role = ContactVerificationRole.MANAGER, activity = "SingleChatInfoUI", reportedWindowId = 102), singleChatInfoBlocks).ok)
        val verified = okProof.step(env(nowMs = 11_200L, role = ContactVerificationRole.MANAGER, reportedWindowId = 101), mgrChat)
        assertTrue(verified.ok && verified.verified)

        val missingCodeProof = WeChatProjectionContinuityProof(
            spec(role = ContactVerificationRole.MANAGER, pairingCode = "AB12", expectedTargetName = "王经理")
        )
        assertTrue(missingCodeProof.step(env(nowMs = 10_200L, role = ContactVerificationRole.MANAGER, reportedWindowId = 101), meBlocks).ok)
        val badChat = missingCodeProof.step(
            env(nowMs = 10_400L, role = ContactVerificationRole.MANAGER, reportedWindowId = 101),
            chatBlocks(title = "王经理", inboundLine = "普通消息无配对码"),
        )
        assertFalse(badChat.ok)
        assertEquals("PAIRING_CODE_MISMATCH_OR_MISSING", badChat.errorCode)
        assertEquals(ContinuityProofStage.INVALIDATED, missingCodeProof.currentStage())
    }

    @Test
    fun `rejects unproven single app scope including visibility-only or resize-only signals`() {
        val visOnly = singleAppSignals.copy(occludedVisibilityDropObserved = false)
        val p1 = WeChatProjectionContinuityProof(spec())
        val r1 = p1.step(env(signals = visOnly), meBlocks)
        assertFalse(r1.ok)
        assertEquals("SINGLE_APP_SCOPE_UNCONFIRMED", r1.errorCode)
        assertEquals(ContinuityProofStage.INVALIDATED, p1.currentStage())

        val resizeOnly = singleAppSignals.copy(
            occludedVisibilityDropObserved = false,
            unexpectedResizeObserved = true,
        )
        val p2 = WeChatProjectionContinuityProof(spec())
        val r2 = p2.step(env(signals = resizeOnly), meBlocks)
        assertFalse(r2.ok)
        assertEquals("MULTI_WINDOW_OR_RESIZE_FORBIDDEN", r2.errorCode)

        val hiddenTask = singleAppSignals.copy(capturedContentVisible = false)
        val p3 = WeChatProjectionContinuityProof(spec())
        val r3 = p3.step(env(signals = hiddenTask), meBlocks)
        assertFalse(r3.ok)
        assertEquals("SHARED_TASK_NOT_VISIBLE", r3.errorCode)
    }

    @Test
    fun `prevents same-name contact misbinding across return window change and message anchor mismatch`() {
        // Case 1: Backed into a DIFFERENT chat windowId even with identical contact name & message text.
        val pDiffWin = WeChatProjectionContinuityProof(spec())
        advanceToReturnReady(pDiffWin, wxid = "wxid_cust_alpha_1")
        val rDiffWin = pDiffWin.step(
            env(nowMs = 11_200L, reportedWindowId = 199),
            chatBlocks(title = "林女士"),
        )
        assertFalse(rDiffWin.ok)
        assertEquals("RETURN_CHAT_WINDOW_MISMATCH", rDiffWin.errorCode)

        // Case 2: Same windowId 101 & same display name "林女士", but swapped to another conversation's messages!
        val pDiffMsgs = WeChatProjectionContinuityProof(spec())
        advanceToReturnReady(pDiffMsgs, wxid = "wxid_cust_beta_2")
        val rDiffMsgs = pDiffMsgs.step(
            env(nowMs = 11_200L, reportedWindowId = 101),
            chatBlocks(title = "林女士", inboundLine = "另一位同名客户的全新对话", outboundLine = "完全不重合"),
        )
        assertFalse(rDiffMsgs.ok)
        assertEquals("CHAT_MESSAGE_ANCHOR_MISMATCH", rDiffMsgs.errorCode)
        assertEquals(ContinuityProofStage.INVALIDATED, pDiffMsgs.currentStage())
    }

    @Test
    fun `rejects out of order reverse skip timeout context mismatch and contradiction`() {
        // Skip SingleChatInfoUI directly from PrivateChat to ContactInfoUI -> invalidated
        val pSkip = WeChatProjectionContinuityProof(spec())
        assertTrue(pSkip.step(env(nowMs = 10_200L, reportedWindowId = 101), meBlocks).ok)
        assertTrue(pSkip.step(env(nowMs = 10_400L, reportedWindowId = 101), chatBlocks()).ok)
        val rSkip = pSkip.step(
            env(nowMs = 10_600L, activity = "ContactInfoUI", reportedWindowId = 103),
            profileBlocks(),
        )
        assertFalse(rSkip.ok)
        assertEquals("UNEXPECTED_ACTIVITY_ORDER", rSkip.errorCode)

        // Skip ReturnChatInfo directly to ReturnPrivateChat -> invalidated
        val pReverseSkip = WeChatProjectionContinuityProof(spec())
        assertTrue(pReverseSkip.step(env(nowMs = 10_200L, reportedWindowId = 101), meBlocks).ok)
        assertTrue(pReverseSkip.step(env(nowMs = 10_400L, reportedWindowId = 101), chatBlocks()).ok)
        assertTrue(pReverseSkip.step(env(nowMs = 10_600L, activity = "SingleChatInfoUI", reportedWindowId = 102), singleChatInfoBlocks).ok)
        assertTrue(pReverseSkip.step(env(nowMs = 10_800L, activity = "ContactInfoUI", reportedWindowId = 103), profileBlocks()).ok)
        val rRev = pReverseSkip.step(env(nowMs = 11_000L, activity = "LauncherUI", reportedWindowId = 101), chatBlocks())
        assertFalse(rRev.ok)
        assertEquals("UNEXPECTED_ACTIVITY_ORDER", rRev.errorCode)

        // Timeout invalidates immediately
        val pTimeout = WeChatProjectionContinuityProof(spec(ttlMs = 5_000L))
        assertTrue(pTimeout.step(env(nowMs = 10_200L, reportedWindowId = 101), meBlocks).ok)
        val rExp = pTimeout.step(env(nowMs = 20_000L, reportedWindowId = 101), chatBlocks())
        assertFalse(rExp.ok)
        assertEquals("SESSION_EXPIRED", rExp.errorCode)

        // Task mismatch, epoch/subscription mismatch, and qapicker scenario 18 windowId contradiction
        val pTask = WeChatProjectionContinuityProof(spec())
        assertTrue(pTask.step(env(nowMs = 10_200L, taskId = 55, reportedWindowId = 101), meBlocks).ok)
        assertEquals("TASK_ID_MISMATCH", pTask.step(env(nowMs = 10_300L, taskId = 88, reportedWindowId = 101), chatBlocks()).errorCode)

        val pCtx = WeChatProjectionContinuityProof(spec())
        assertEquals("SESSION_CONTEXT_MISMATCH", pCtx.step(env(bindingSnapshot = binding.copy(bindingVersion = 4)), meBlocks).errorCode)

        val pContra = WeChatProjectionContinuityProof(spec())
        val rContra = pContra.step(
            env(
                reportedWindowId = 101,
                visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 202, rootReadable = true)),
            ),
            meBlocks,
        )
        assertFalse(rContra.ok)
        assertEquals("WINDOW_ID_CONTRADICTION", rContra.errorCode)
    }

    @Test
    fun `rejects screen lock clone account switch group chat chat list and overlays`() {
        val lockP = WeChatProjectionContinuityProof(spec())
        assertEquals("SCREEN_LOCKED", lockP.step(env(deviceLocked = true), meBlocks).errorCode)

        val cloneP = WeChatProjectionContinuityProof(spec())
        assertEquals("CLONE_OR_CHOOSER_FORBIDDEN", cloneP.step(env(osMatch = false), meBlocks).errorCode)

        val multiWinP = WeChatProjectionContinuityProof(spec())
        assertEquals(
            "MULTIPLE_OR_OVERLAY_WINDOWS_FORBIDDEN",
            multiWinP.step(
                env(
                    visibleWindows = listOf(
                        VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, rootReadable = true),
                        VisibleWindowMeta(pkg = "com.other.overlay", windowId = 201, rootReadable = true),
                    )
                ),
                meBlocks,
            ).errorCode,
        )

        val grpP = WeChatProjectionContinuityProof(spec())
        assertTrue(grpP.step(env(nowMs = 10_200L, reportedWindowId = 101), meBlocks).ok)
        assertTrue(grpP.step(env(nowMs = 10_400L, reportedWindowId = 101), chatBlocks()).ok)
        val grpRes = grpP.step(
            env(nowMs = 10_600L, activity = "SingleChatInfoUI", reportedWindowId = 102),
            listOf(OcrLineBlock("群聊名称", intArrayOf(100, 200, 300, 250)), OcrLineBlock("群二维码", intArrayOf(100, 300, 300, 350))),
        )
        assertFalse(grpRes.ok)
        assertEquals("GROUP_CHAT_FORBIDDEN", grpRes.errorCode)

        val listP = WeChatProjectionContinuityProof(spec())
        assertTrue(listP.step(env(nowMs = 10_200L, reportedWindowId = 101), meBlocks).ok)
        val listRes = listP.step(
            env(nowMs = 10_400L, reportedWindowId = 101),
            listOf(
                OcrLineBlock("微信", intArrayOf(80, 900, 180, 950)),
                OcrLineBlock("通讯录", intArrayOf(300, 900, 420, 950)),
                OcrLineBlock("发现", intArrayOf(560, 900, 680, 950)),
            ),
        )
        assertFalse(listRes.ok)
        assertEquals("NOT_IN_PRIVATE_CHAT", listRes.errorCode)

        val switchP = WeChatProjectionContinuityProof(spec())
        assertTrue(switchP.step(env(nowMs = 10_200L, reportedWindowId = 101), meBlocks).ok)
        val switchRes = switchP.step(
            env(nowMs = 10_400L, reportedWindowId = 101),
            listOf(
                OcrLineBlock("切换账号", intArrayOf(300, 200, 600, 260)),
                OcrLineBlock("添加账号", intArrayOf(300, 400, 600, 460)),
            ),
        )
        assertFalse(switchRes.ok)
        assertEquals("IN_APP_ACCOUNT_SWITCH_UI", switchRes.errorCode)
    }

    @Test
    fun `rejects missing visible window blank activity inactive unfocused window and clock regression`() {
        val baseSpec = spec(expectedStableContactId = "wxid_cust_alpha_1")

        // Case 1 & 4: missing visibleWindows (both with blank activity and with valid activity)
        val pEmptyWinAndAct = WeChatProjectionContinuityProof(baseSpec)
        advanceToReturnReady(pEmptyWinAndAct)
        val rEmptyWinAndAct = pEmptyWinAndAct.step(
            env(nowMs = 11_200L, activity = "", reportedWindowId = 101, taskId = -1, visibleWindows = emptyList()),
            chatBlocks(),
        )
        assertFalse(rEmptyWinAndAct.ok)
        assertFalse(rEmptyWinAndAct.verified)
        assertEquals("OBSERVED_ACTIVITY_REQUIRED", rEmptyWinAndAct.errorCode)

        val pEmptyWin = WeChatProjectionContinuityProof(baseSpec)
        advanceToReturnReady(pEmptyWin)
        val rEmptyWin = pEmptyWin.step(
            env(nowMs = 11_200L, reportedWindowId = 101, visibleWindows = emptyList()),
            chatBlocks(),
        )
        assertFalse(rEmptyWin.ok)
        assertFalse(rEmptyWin.verified)
        assertEquals("VISIBLE_WINDOW_REQUIRED", rEmptyWin.errorCode)

        // Case 2: non-monotonic backward timestamp
        val pTimeBack = WeChatProjectionContinuityProof(baseSpec)
        advanceToReturnReady(pTimeBack)
        val rTimeBack = pTimeBack.step(
            env(nowMs = 10_205L, reportedWindowId = 101),
            chatBlocks(),
        )
        assertFalse(rTimeBack.ok)
        assertFalse(rTimeBack.verified)
        assertEquals("TIMESTAMP_REGRESSION", rTimeBack.errorCode)

        // Case 3: sole visible window neither active nor focused
        val pInactive = WeChatProjectionContinuityProof(baseSpec)
        advanceToReturnReady(pInactive)
        val rInactive = pInactive.step(
            env(
                nowMs = 11_200L,
                reportedWindowId = 101,
                visibleWindows = listOf(
                    VisibleWindowMeta(
                        pkg = WECHAT_PACKAGE,
                        windowId = 101,
                        isFocused = false,
                        isActive = false,
                        rootReadable = false,
                    )
                ),
            ),
            chatBlocks(),
        )
        assertFalse(rInactive.ok)
        assertFalse(rInactive.verified)
        assertEquals("WINDOW_NOT_ACTIVE_OR_FOCUSED", rInactive.errorCode)

        // Case 5: blank observedActivity on non-empty visible window
        val pBlankAct = WeChatProjectionContinuityProof(baseSpec)
        advanceToReturnReady(pBlankAct)
        val rBlankAct = pBlankAct.step(
            env(nowMs = 11_200L, activity = "", reportedWindowId = 101),
            chatBlocks(),
        )
        assertFalse(rBlankAct.ok)
        assertFalse(rBlankAct.verified)
        assertEquals("OBSERVED_ACTIVITY_REQUIRED", rBlankAct.errorCode)

        // Cases 7-12 at return step: chooser, epoch switch, task change, screen off, window contradiction
        val normalReturnEnv = env(nowMs = 11_200L, reportedWindowId = 101)
        val returnCases = listOf(
            normalReturnEnv.copy(dualAppChooserActive = true) to "CLONE_OR_CHOOSER_FORBIDDEN",
            normalReturnEnv.copy(epoch = 8L) to "SESSION_CONTEXT_MISMATCH",
            normalReturnEnv.copy(taskId = 66) to "TASK_ID_MISMATCH",
            normalReturnEnv.copy(screenInteractive = false) to "SCREEN_LOCKED",
            normalReturnEnv.copy(reportedWindowId = 107) to "WINDOW_ID_CONTRADICTION",
        )
        for ((badEnv, err) in returnCases) {
            val p = WeChatProjectionContinuityProof(baseSpec)
            advanceToReturnReady(p)
            val r = p.step(badEnv, chatBlocks())
            assertFalse(r.ok)
            assertFalse(r.verified)
            assertFalse(r.actionsAllowed)
            assertEquals(err, r.errorCode)
        }
    }

    @Test
    fun `redacts config env receipt toString and rejects single generic phrase overlap or weak scope signals`() {
        val sensitiveSpec = spec(
            role = ContactVerificationRole.MANAGER,
            pairingCode = "ZX89",
            expectedTargetName = "陈经理",
            expectedStableContactId = "wxid_sensitive_target",
        )
        val sensitiveEnv = env(
            windowTitle = "陈经理的秘密窗",
            notifCode = "ZX89",
            visibleWindows = listOf(
                VisibleWindowMeta(
                    pkg = WECHAT_PACKAGE,
                    windowTitle = "陈经理的秘密窗",
                    windowId = 101,
                    isFocused = true,
                    isActive = true,
                )
            ),
        )
        assertFalse(sensitiveSpec.toString().contains(boundWechatId))
        assertFalse(sensitiveSpec.toString().contains("ZX89"))
        assertFalse(sensitiveSpec.toString().contains("陈经理"))
        assertFalse(sensitiveSpec.toString().contains("wxid_sensitive_target"))
        assertFalse(sensitiveEnv.toString().contains("ZX89"))
        assertFalse(sensitiveEnv.toString().contains("陈经理的秘密窗"))

        // Single-app scope requires ALL independent verifiable signals (selector proof bound to this session + visibility feedback)
        val minimalUnprovenSignals = ProjectionScopeSignals(
            projectionSessionId = "proj_sess_1",
            userChoiceConfigUsed = true,
            callbackRegistered = true,
            projectionActive = true,
            capturedContentVisible = true,
            occludedVisibilityDropObserved = true,
        )
        assertFalse(minimalUnprovenSignals.isSingleAppScopePositivelyConfirmed())
        val weakVariants = listOf(
            minimalUnprovenSignals to "SINGLE_APP_SCOPE_UNCONFIRMED",
            singleAppSignals.copy(userChoiceConfigUsed = false) to "SINGLE_APP_SCOPE_UNCONFIRMED",
            singleAppSignals.copy(callbackRegistered = false) to "SINGLE_APP_SCOPE_UNCONFIRMED",
            singleAppSignals.copy(systemAppSelectorSucceeded = false) to "SINGLE_APP_SCOPE_UNCONFIRMED",
            singleAppSignals.copy(selectorBackedOut = true) to "SINGLE_APP_SCOPE_UNCONFIRMED",
            singleAppSignals.copy(selectorActivityName = "com.android.systemui.FallbackActivity") to "SINGLE_APP_SCOPE_UNCONFIRMED",
            singleAppSignals.copy(selectorPromptFlowId = "flow_other") to "SINGLE_APP_SCOPE_UNCONFIRMED",
            singleAppSignals.copy(selectorPromptEpoch = 99L) to "SINGLE_APP_SCOPE_UNCONFIRMED",
            singleAppSignals.copy(visibilityCallbackCount = 0) to "SINGLE_APP_SCOPE_UNCONFIRMED",
            singleAppSignals.copy(targetDisappearedObserved = true) to "SHARED_TASK_NOT_VISIBLE",
            singleAppSignals.copy(projectionActive = false) to "PROJECTION_STOPPED_OR_CHANGED",
            singleAppSignals.copy(projectionStopped = true) to "PROJECTION_STOPPED_OR_CHANGED",
            singleAppSignals.copy(projectionSessionId = "other_session") to "PROJECTION_STOPPED_OR_CHANGED",
        )
        for ((sig, expectedErr) in weakVariants) {
            val p = WeChatProjectionContinuityProof(spec())
            val res = p.step(env(signals = sig), meBlocks)
            assertFalse(res.ok)
            assertEquals(expectedErr, res.errorCode)
        }

        // Reject single generic short phrase overlap (e.g., "收到" matching across same-name people)
        val initialBlocks = chatBlocks(
            title = "林女士",
            inboundLine = "帮我确认一号合同条款",
            outboundLine = "收到",
        )
        val swappedSameNameBlocks = chatBlocks(
            title = "林女士",
            inboundLine = "请发二号账户发票",
            outboundLine = "收到",
        )
        val pGeneric = WeChatProjectionContinuityProof(spec())
        advanceToReturnReady(pGeneric, chatMessages = initialBlocks)
        val rGeneric = pGeneric.step(
            env(nowMs = 11_200L, reportedWindowId = 101),
            swappedSameNameBlocks,
        )
        assertFalse(rGeneric.ok)
        assertFalse(rGeneric.verified)
        assertEquals("CHAT_MESSAGE_ANCHOR_MISMATCH", rGeneric.errorCode)
        assertNull(rGeneric.receipt)
        // Reject single AND multiple generic short phrases overlapping alone (e.g. "你好" + "收到" across same-name people)
        val multiGenericChat = chatBlocks(
            title = "林女士",
            inboundLine = "你好",
            outboundLine = "收到",
        ).map {
            if (it.text == "收到") it.copy(bubbleId = "b2", bubbleBoundsNorm = intArrayOf(330, 345, 866, 450), hasBubbleContainerProof = true) else it
        }
        val pMultiGeneric = WeChatProjectionContinuityProof(spec())
        advanceToReturnReady(pMultiGeneric, chatMessages = multiGenericChat)
        val rMultiGeneric = pMultiGeneric.step(env(nowMs = 11_200L, reportedWindowId = 101), multiGenericChat)
        assertFalse(rMultiGeneric.ok)
        assertFalse(rMultiGeneric.verified)
        assertEquals("CHAT_MESSAGE_ANCHOR_MISMATCH", rMultiGeneric.errorCode)
        assertNull(rMultiGeneric.receipt)

        // ChatInfo OCR must enforce explicit shared high-confidence bounds [0.70..1.0], rejecting 0, <0, NaN, +Inf, >1, low
        for (badConf in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, 1.1f, 0.15f)) {
            val pLowConf = WeChatProjectionContinuityProof(spec())
            assertTrue(pLowConf.step(env(nowMs = 10_200L), meBlocks).ok)
            assertTrue(pLowConf.step(env(nowMs = 10_400L), chatBlocks()).ok)
            val rLow = pLowConf.step(
                env(nowMs = 10_600L, activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 102),
                singleChatInfoBlocks.map { it.copy(confidence = badConf) },
            )
            assertFalse("bad confidence=$badConf should fail", rLow.ok)
            assertEquals("OCR_LOW_CONFIDENCE", rLow.errorCode)
            assertNull(rLow.receipt)
        }
    }

    @Test
    fun profileSecondPassRecheckCompletesSixStepVerificationAndRefusesMismatches() {
        val profileMissingLabel = listOf(
            OcrLineBlock("林女士", intArrayOf(255, 110, 408, 134), 0.99f),
            OcrLineBlock("朋友资料", intArrayOf(85, 250, 280, 280), 0.98f),
            OcrLineBlock("设置备注和标签", intArrayOf(85, 320, 390, 350), 0.98f),
            OcrLineBlock("朋友权限", intArrayOf(85, 390, 280, 420), 0.99f),
            OcrLineBlock("发消息", intArrayOf(380, 690, 560, 735), 0.99f),
            OcrLineBlock("音视频通话", intArrayOf(350, 760, 590, 800), 0.99f),
        )
        val w = 1080
        val h = 2400
        val profilePixels: (Int, Int) -> Int = { px, py ->
            val nx1 = (256 * w) / 1000
            val ny1 = (165 * h) / 1000
            val nx2 = (583 * w + 999) / 1000
            val ny2 = (183 * h + 999) / 1000
            if (px in nx1 until nx2 && py in ny1 until ny2 && ((px - nx1) % 4 < 3)) 0xFF333333.toInt()
            else 0xFFFFFFFF.toInt()
        }

        fun advanceToStep4(proof: WeChatProjectionContinuityProof) {
            assertTrue(proof.step(env(nowMs = 10_200L, reportedWindowId = 101), meBlocks).ok)
            assertTrue(proof.step(env(nowMs = 10_400L, reportedWindowId = 101), chatBlocks()).ok)
            val s3 = proof.step(
                env(nowMs = 10_600L, activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 102),
                singleChatInfoBlocks,
            )
            assertTrue(s3.ok)
            assertEquals(ContinuityProofStage.NEED_CONTACT_PROFILE, s3.stage)
        }

        // 1. Without second-pass recheck, Step 4 rejects missing label and reports clean diagnostic.
        val proofMissing = WeChatProjectionContinuityProof(spec())
        advanceToStep4(proofMissing)
        val rMissing = proofMissing.step(
            env(nowMs = 10_800L, activity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 103),
            profileMissingLabel,
        )
        assertFalse(rMissing.ok)
        assertEquals("CONTACT_WECHAT_ID_LABEL_MISSING", rMissing.errorCode)
        assertTrue(
            WeChatChatBackfillVerifier.diagnoseContactProfileFailure(profileMissingLabel, rMissing.errorCode)
                .contains("has_wxid_label=false"),
        )

        // 2. Multi-padding high-confidence profile recheck recovers exact target ID and completes Steps 4->5->6.
        val recoveredBlocks = WeChatChatBackfillVerifier.recheckProfileId(
            blocks = profileMissingLabel,
            widthPx = w,
            heightPx = h,
            pixelReader = profilePixels,
        ) { bounds ->
            val res = if (bounds[1] <= 178 && bounds[3] >= 172 && bounds[2] - bounds[0] < 400) {
                LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_cust_alpha_1", 0.99f)
            } else {
                LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
            }
            WeChatChatBackfillVerifier.ProfileStripReadOutcome(res)
        }
        val proofOk = WeChatProjectionContinuityProof(spec())
        advanceToStep4(proofOk)
        val s4 = proofOk.step(
            env(nowMs = 10_800L, activity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 103),
            recoveredBlocks,
        )
        assertTrue(s4.ok)
        assertEquals(ContinuityProofStage.NEED_RETURN_CHAT_INFO, s4.stage)
        val s5 = proofOk.step(
            env(nowMs = 11_000L, activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 102),
            singleChatInfoBlocks,
        )
        assertTrue(s5.ok)
        assertEquals(ContinuityProofStage.NEED_RETURN_PRIVATE_CHAT, s5.stage)
        val s6 = proofOk.step(env(nowMs = 11_200L, reportedWindowId = 101), chatBlocks())
        assertTrue(s6.ok)
        assertTrue(s6.verified)
        assertEquals("wxid_cust_alpha_1", s6.receipt?.stableContactId)

        // 3. Wrong case / different ID / self-account recovered via recheck must be strictly rejected at Step 4.
        for ((badId, expectedCode) in listOf(
            "Wxid_cust_alpha_1" to "CONTACT_WECHAT_ID_MISMATCH",
            "wxid_other_2" to "CONTACT_WECHAT_ID_MISMATCH",
            boundWechatId to "CONTACT_IS_SELF_ACCOUNT",
        )) {
            val badBlocks = WeChatChatBackfillVerifier.recheckProfileId(
                blocks = profileMissingLabel,
                widthPx = w,
                heightPx = h,
                pixelReader = profilePixels,
            ) { bounds ->
                val res = if (bounds[1] <= 178 && bounds[3] >= 172 && bounds[2] - bounds[0] < 400) {
                    LocalScreenOcrCapture.SecondaryLineResult("微信号：$badId", 0.99f)
                } else {
                    LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
                }
                WeChatChatBackfillVerifier.ProfileStripReadOutcome(res)
            }
            val pBad = WeChatProjectionContinuityProof(spec(expectedStableContactId = "wxid_cust_alpha_1"))
            advanceToStep4(pBad)
            val rBad = pBad.step(
                env(nowMs = 10_800L, activity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 103),
                badBlocks,
            )
            assertFalse("badId=$badId must fail", rBad.ok)
            assertEquals(expectedCode, rBad.errorCode)
            assertNull(rBad.receipt)
        }
    }

    @Test
    fun profileTitleIconRecheckCompletesSixStepVerificationAndRefusesNoFuzzyOrColoredTextBypass() {
        val w = 1080
        val h = 2376
        val namePixelsWithBlueIcon: (Int, Int) -> Int = { px, py ->
            val nx1 = (257 * w) / 1000
            val ny1 = (128 * h) / 1000
            val nx2 = (363 * w) / 1000
            val ny2 = (152 * h) / 1000
            val iconX1 = (381 * w) / 1000
            val iconSide = maxOf(10, ((ny2 - ny1) * 38) / 56)
            val iconY1 = (ny1 + ny2) / 2 - iconSide / 2
            when {
                px in nx1 until nx2 && py in ny1 until ny2 && ((px - nx1) % 4 < 3) -> 0xFF222222.toInt()
                px in iconX1 until (iconX1 + iconSide) && py in iconY1 until (iconY1 + iconSide) -> 0xFF589BEE.toInt()
                else -> 0xFFFFFFFF.toInt()
            }
        }

        fun advanceToStep4(proof: WeChatProjectionContinuityProof) {
            assertTrue(proof.step(env(nowMs = 10_200L, reportedWindowId = 101), meBlocks).ok)
            assertTrue(proof.step(env(nowMs = 10_400L, reportedWindowId = 101), chatBlocks()).ok)
            val s3 = proof.step(
                env(nowMs = 10_600L, activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 102),
                singleChatInfoBlocks,
            )
            assertTrue(s3.ok)
            assertEquals(ContinuityProofStage.NEED_CONTACT_PROFILE, s3.stage)
        }

        val pollutedBlocks = listOf(
            OcrLineBlock("林女士Q", intArrayOf(257, 128, 416, 152), 0.99f),
            OcrLineBlock("微信号：wxid_cust_alpha_1", intArrayOf(257, 170, 580, 189), 0.99f),
            OcrLineBlock("朋友资料", intArrayOf(85, 250, 280, 280), 0.98f),
            OcrLineBlock("发消息", intArrayOf(380, 690, 560, 735), 0.99f),
            OcrLineBlock("音视频通话", intArrayOf(350, 760, 590, 800), 0.99f),
        )

        // 1. Without icon-excluded recheck, Step 4 accurately rejects CONTACT_PROFILE_TITLE_MISMATCH (no blind char trim).
        val pNoRecheck = WeChatProjectionContinuityProof(spec())
        advanceToStep4(pNoRecheck)
        val rFail = pNoRecheck.step(
            env(nowMs = 10_800L, activity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 103),
            pollutedBlocks,
        )
        assertFalse(rFail.ok)
        assertEquals("CONTACT_PROFILE_TITLE_MISMATCH", rFail.errorCode)

        // 2. With icon-excluded recheck recovering clean "林女士", Steps 4->5->6 succeed cleanly!
        val recheckedBlocks = WeChatChatBackfillVerifier.recheckProfileTitle(
            blocks = pollutedBlocks,
            widthPx = w,
            heightPx = h,
            pixelReader = namePixelsWithBlueIcon,
        ) { bounds ->
            val ok = bounds[2] <= 379 && bounds[0] >= 240
            WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                LocalScreenOcrCapture.SecondaryLineResult(if (ok) "林女士" else "林女士Q", if (ok) 0.999f else 0.91f),
            )
        }
        val pOk = WeChatProjectionContinuityProof(spec())
        advanceToStep4(pOk)
        val s4 = pOk.step(
            env(nowMs = 10_800L, activity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 103),
            recheckedBlocks,
        )
        assertTrue(s4.ok)
        assertEquals(ContinuityProofStage.NEED_RETURN_CHAT_INFO, s4.stage)
        val s5 = pOk.step(
            env(nowMs = 11_000L, activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 102),
            singleChatInfoBlocks,
        )
        assertTrue(s5.ok)
        assertEquals(ContinuityProofStage.NEED_RETURN_PRIVATE_CHAT, s5.stage)
        val s6 = pOk.step(env(nowMs = 11_200L, reportedWindowId = 101), chatBlocks())
        assertTrue(s6.ok)
        assertTrue(s6.verified)
        assertEquals("wxid_cust_alpha_1", s6.receipt?.stableContactId)

        // 3. Different person even WITH blue icon (reads "林某") still fails exact title check.
        val wrongPersonBlocks = WeChatChatBackfillVerifier.recheckProfileTitle(
            blocks = pollutedBlocks.mapIndexed { idx, b -> if (idx == 0) b.copy(text = "林某Q") else b },
            widthPx = w,
            heightPx = h,
            pixelReader = namePixelsWithBlueIcon,
        ) {
            WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                LocalScreenOcrCapture.SecondaryLineResult("林某", 0.999f),
            )
        }
        val pWrongTitle = WeChatProjectionContinuityProof(spec())
        advanceToStep4(pWrongTitle)
        val rWrongTitle = pWrongTitle.step(
            env(nowMs = 10_800L, activity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 103),
            wrongPersonBlocks,
        )
        assertFalse(rWrongTitle.ok)
        assertEquals("CONTACT_PROFILE_TITLE_MISMATCH", rWrongTitle.errorCode)
        assertNull(rWrongTitle.receipt)
    }

    @Test
    fun `rejects all orderings and forms of conflicting Me-tab WeChat IDs while preserving duplicate same-ID pass`() {
        val bound = OcrLineBlock("微信号：$boundWechatId", intArrayOf(220, 136, 636, 164), confidence = 0.98f)
        val otherId = "wxid_qa_other"
        val other = OcrLineBlock("微信号：$otherId", intArrayOf(220, 191, 645, 220), confidence = 0.98f)
        val splitLabel = OcrLineBlock("微信号：", intArrayOf(220, 191, 357, 220), confidence = 0.96f)
        val splitOther = other.copy(text = otherId, boundsNorm = intArrayOf(365, 191, 645, 220))
        val splitBound = bound.copy(text = boundWechatId, boundsNorm = intArrayOf(365, 191, 645, 220))
        val menu = listOf(
            OcrLineBlock("服务", intArrayOf(140, 420, 240, 456)),
            OcrLineBlock("收藏", intArrayOf(140, 520, 240, 556)),
            OcrLineBlock("微信", intArrayOf(80, 910, 180, 960)),
            OcrLineBlock("我", intArrayOf(820, 910, 920, 960)),
        )

        fun stepMe(idBlocks: List<OcrLineBlock>, withMenu: Boolean = true): ContinuityStepOutcome {
            val proof = WeChatProjectionContinuityProof(spec())
            val blocks = if (withMenu) idBlocks + menu else idBlocks
            val res = proof.step(env(nowMs = 10_200L, reportedWindowId = 101), blocks)
            assertNull(res.receipt)
            return res
        }

        // Passing baseline: single valid ID and same-ID duplicates (inline+inline, inline+split)
        for (okCase in listOf(
            listOf(bound),
            listOf(bound, bound.copy(boundsNorm = other.boundsNorm)),
            listOf(bound, splitLabel, splitBound),
        )) {
            val res = stepMe(okCase)
            assertTrue(res.errorCode, res.ok)
            assertEquals(ContinuityProofStage.NEED_PRIVATE_CHAT, res.stage)
        }

        // Clean wrong ID invalidates immediately
        val wrongOnly = stepMe(listOf(other))
        assertFalse(wrongOnly.ok)
        assertEquals(ContinuityProofStage.INVALIDATED, wrongOnly.stage)
        assertEquals("IN_APP_ACCOUNT_SWITCHED", wrongOnly.errorCode)

        // All 5 conflict variants + reverse orderings + split+split MUST reject without advancing to NEED_PRIVATE_CHAT
        val lowCorroboratedBound = bound.copy(confidence = 0.55f, secondaryText = bound.text, secondaryConfidence = 0.96f)
        val lowOther = other.copy(confidence = 0.58f)
        val secondaryConflict = bound.copy(secondaryText = other.text, secondaryConfidence = 0.97f)
        val splitLabel1 = OcrLineBlock("微信号：", intArrayOf(220, 136, 357, 164), confidence = 0.96f)
        val splitBound1 = bound.copy(text = boundWechatId, boundsNorm = intArrayOf(365, 136, 636, 164))

        val conflictCases = listOf(
            "first" to listOf(bound, other),
            "second" to listOf(other, bound),
            "lowFirst" to listOf(lowCorroboratedBound, other),
            "lowFirstReverse" to listOf(other, lowCorroboratedBound),
            "lowOther" to listOf(bound, lowOther),
            "lowOtherReverse" to listOf(lowOther, bound),
            "secondary" to listOf(secondaryConflict),
            "split" to listOf(bound, splitLabel, splitOther),
            "splitReverse" to listOf(splitLabel, splitOther, bound),
            "splitBoth" to listOf(splitLabel1, splitBound1, splitLabel, splitOther),
            "splitLowOther" to listOf(bound, splitLabel, splitOther.copy(confidence = 0.58f)),
            "splitSecondaryConflict" to listOf(splitLabel1, splitBound1.copy(secondaryText = otherId, secondaryConfidence = 0.97f)),
        )
        for ((name, blocks) in conflictCases) {
            val direct = WeChatChatBackfillVerifier.verifyMeTabFromOcr(blocks + menu, boundWechatId)
            assertFalse("$name verifyMeTabFromOcr must reject", direct.ok)
            assertEquals("$name errorCode", "OCR_LOW_CONFIDENCE", direct.errorCode)

            val res = stepMe(blocks)
            assertFalse("$name step must reject", res.ok)
            assertEquals("$name stage", ContinuityProofStage.NEED_PRIMARY_ME_TAB, res.stage)
            assertEquals("$name step errorCode", "OCR_LOW_CONFIDENCE", res.errorCode)
        }

        // Missing, incomplete, and unlabeled noise must never match on their own
        for (invalidCase in listOf(
            emptyList(),
            listOf(OcrLineBlock("微信号：", intArrayOf(220, 136, 357, 164), confidence = 0.98f)),
            listOf(OcrLineBlock("微信号：ab", intArrayOf(220, 136, 500, 164), confidence = 0.98f)),
            listOf(OcrLineBlock("微信号：wxid_***", intArrayOf(220, 136, 500, 164), confidence = 0.98f)),
            listOf(OcrLineBlock(boundWechatId, intArrayOf(220, 136, 500, 164), confidence = 0.98f)),
            listOf(OcrLineBlock("我的微信号：$boundWechatId 请核对", intArrayOf(220, 136, 700, 164), confidence = 0.98f)),
        )) {
            val res = stepMe(invalidCase)
            assertFalse("incomplete/noise must reject", res.ok)
            assertEquals(ContinuityProofStage.NEED_PRIMARY_ME_TAB, res.stage)
        }
        assertFalse(stepMe(listOf(bound), withMenu = false).ok)
    }
}
