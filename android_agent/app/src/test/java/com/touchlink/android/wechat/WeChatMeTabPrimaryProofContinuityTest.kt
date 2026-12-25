package com.touchlink.android.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatMeTabPrimaryProofContinuityTest {
    private val boundWechatId = "neomei"
    private val subId = "svc_test_primary_proof"
    private val bindingVer = 2

    private fun block(
        text: String,
        yTop: Int,
        yBottom: Int,
        xLeft: Int = 100,
        xRight: Int = 860,
        conf: Float = 0.98f,
    ) = OcrLineBlock(
        text = text,
        boundsNorm = intArrayOf(xLeft, yTop, xRight, yBottom),
        confidence = conf,
    )

    private fun meTabBlocks() = listOf(
        block("梅雪峰", 140, 210, xLeft = 220, xRight = 560),
        block("微信号：$boundWechatId", 215, 265, xLeft = 220, xRight = 760),
        block("服务", 420, 470, xLeft = 140, xRight = 290),
        block("收藏", 520, 570, xLeft = 140, xRight = 290),
        block("微信", 900, 960, xLeft = 70, xRight = 190),
        block("通讯录", 900, 960, xLeft = 320, xRight = 460),
        block("发现", 900, 960, xLeft = 560, xRight = 700),
        block("我", 900, 960, xLeft = 800, xRight = 920),
    )

    private fun newEngine(): WeChatGuardEngine {
        val cfg = WeChatIsolationConfig(
            sameDeviceDualMode = true,
            csSlot = "primary",
            boundWechatId = boundWechatId,
            subscriptionId = subId,
            bindingVersion = bindingVer,
            managedProfileActive = true,
        )
        val engine = WeChatGuardEngine(cfg)
        val start = engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "酷客",
            expectedStableContactId = "quukk2026",
            nowMs = 1_000_000L,
        )
        assertEquals("need_primary_me_tab", start.step)
        return engine
    }

    private fun env(
        flowId: String,
        epoch: Long,
        nowMs: Long,
        winId: Int = 101,
        activity: String = "com.tencent.mm.ui.LauncherUI",
    ) = ContinuityEnvironmentSnapshot(
        nowMs = nowMs,
        flowId = flowId,
        role = ContactVerificationRole.CUSTOMER,
        epoch = epoch,
        bindingSnapshot = WeChatBindingSnapshot(
            subscriptionId = subId,
            bindingVersion = bindingVer,
            managedProfileActive = true,
        ),
        scopeSignals = ProjectionScopeSignals(
            projectionSessionId = "proj_test_me_proof",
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
            selectorPromptFlowId = flowId,
            selectorPromptEpoch = epoch,
            visibilityCallbackCount = 1,
            targetDisappearedObserved = false,
        ),
        screenInteractive = true,
        deviceLocked = false,
        observedPkg = WECHAT_PACKAGE,
        observedActivity = activity,
        reportedWindowId = winId,
        taskId = 3527,
        osWindowUserMatchPrimary = null,
        visibleWindows = listOf(
            VisibleWindowMeta(
                pkg = WECHAT_PACKAGE,
                windowId = winId,
                isFocused = true,
                isActive = true,
                osWindowUserMatchPrimary = null,
                rootReadable = true,
            )
        ),
    )

    @Test
    fun continuityStep1PublishesFreshPrimaryProofSurvivesSameWindowReturnAndExpires() {
        val engine = newEngine()
        val begin = engine.beginContinuityContactVerification(
            projectionSessionId = "proj_test_me_proof",
            startedAtMs = 1_000_100L,
            nowMs = 1_000_100L,
        )
        assertTrue(begin.reasonZh, begin.ok)
        val info = begin.session!!
        val t1 = 1_000_500L

        val step1 = engine.stepContinuityContactVerification(
            env = env(info.flowId, info.epoch, t1),
            ocrBlocks = meTabBlocks(),
            nowMs = t1,
        )
        assertTrue(step1.reasonZh, step1.ok)
        assertEquals(ContinuityProofStage.NEED_PRIVATE_CHAT, step1.stage)

        // Cancel continuity (as our reconcile flow does) and return to main list in the same window.
        engine.cancelContinuityContactVerification(
            reasonCode = "CONTINUITY_CANCELLED",
            reasonZh = "已取消客户连续核验",
            clearPendingFlow = true,
        )
        assertFalse(engine.hasActiveContinuityVerification())

        val singleWin = listOf(
            VisibleWindowMeta(
                pkg = WECHAT_PACKAGE,
                windowId = 101,
                isFocused = true,
                isActive = true,
                osWindowUserMatchPrimary = null,
                rootReadable = true,
            )
        )
        // Passive empty-tree observation on the main list window.
        val obsEmpty = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.LauncherUI",
                windowId = 101,
                nodes = emptyList(),
                visibleWindows = singleWin,
                osWindowUserMatchPrimary = null,
                nowMs = t1 + 2_000L,
            )
        )
        assertTrue("empty-tree observation should be PRIMARY_VERIFIED: $obsEmpty", obsEmpty.allowed)
        assertEquals(WeChatWindowSource.PRIMARY_VERIFIED, obsEmpty.source)
        assertTrue(obsEmpty.inAppAccountVerified)
        assertEquals(boundWechatId, obsEmpty.observedWechatId)

        // Passive TYPE_WINDOW_STATE_CHANGED on same window (the path that previously downgraded to UNKNOWN).
        val fgDecision = engine.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.LauncherUI",
            windowId = 101,
            visibleWindows = singleWin,
            nowMs = t1 + 3_000L,
        )
        assertTrue(fgDecision.allowed)
        assertEquals(WeChatWindowSource.PRIMARY_VERIFIED, fgDecision.source)
        assertEquals(boundWechatId, fgDecision.observedWechatId)
        assertEquals(WeChatWindowSource.PRIMARY_VERIFIED, engine.checkScreenshotAllowed(t1 + 3_100L).source)
        assertTrue(engine.checkScreenshotAllowed(t1 + 3_100L).inAppAccountVerified)

        // After TTL expiry, primary verification must no longer be reported as verified.
        val expiredCheck = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.LauncherUI",
                windowId = 101,
                nodes = emptyList(),
                visibleWindows = singleWin,
                osWindowUserMatchPrimary = null,
                nowMs = t1 + 200_000L,
            )
        )
        assertFalse(expiredCheck.allowed)
    }

    @Test
    fun primaryProofDoesNotSurviveRealWindowSwitchOrCloneSignal() {
        val engine = newEngine()
        val begin = engine.beginContinuityContactVerification(
            projectionSessionId = "proj_test_me_proof",
            startedAtMs = 1_000_100L,
            nowMs = 1_000_100L,
        )
        val info = begin.session!!
        val t1 = 1_000_500L
        assertTrue(engine.stepContinuityContactVerification(env(info.flowId, info.epoch, t1), meTabBlocks(), t1).ok)
        engine.cancelContinuityContactVerification(clearPendingFlow = true)

        val cloneWin = listOf(
            VisibleWindowMeta(
                pkg = WECHAT_PACKAGE,
                windowId = 202,
                isFocused = true,
                isActive = true,
                osWindowUserMatchPrimary = false,
                windowTitle = "微信分身",
                rootReadable = true,
            )
        )
        val cloneDec = engine.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.LauncherUI",
            windowId = 202,
            visibleWindows = cloneWin,
            nowMs = t1 + 2_000L,
        )
        assertFalse(cloneDec.allowed)
        assertEquals(WeChatWindowSource.CLONE_B, cloneDec.source)

        val after = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.LauncherUI",
                windowId = 101,
                nodes = emptyList(),
                visibleWindows = listOf(
                    VisibleWindowMeta(
                        pkg = WECHAT_PACKAGE,
                        windowId = 101,
                        isFocused = true,
                        isActive = true,
                        rootReadable = true,
                    )
                ),
                nowMs = t1 + 3_000L,
            )
        )
        assertFalse(after.allowed)
    }
}
