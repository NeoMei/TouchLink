package com.touchlink.android.wechat

import android.app.Activity
import android.content.Intent
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.AgentSettings
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ScopedConsentPipelineTest {
    private val deviceId = "dev_scoped_prompt_1"
    private val primaryWxid = "wxid_cs_primary"
    private val subId = "sub_scoped_prompt_1"
    private val bindingVer = 3

    private fun fakeIntent(): Intent {
        val unsafeCls = Class.forName("sun.misc.Unsafe")
        val f = unsafeCls.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = f.get(null)
        val alloc = unsafeCls.getMethod("allocateInstance", Class::class.java)
        return alloc.invoke(unsafe, Intent::class.java) as Intent
    }

    private fun baseSettings(
        sub: String = subId,
        ver: Int = bindingVer,
    ) = AgentSettings(
        deviceId = deviceId,
        deviceToken = "tok_scoped_secret",
        wechatDualModeSameDevice = true,
        wechatCsCloneSlot = "primary",
        wechatCsBoundName = "受管客服主号",
        wechatCsBoundId = primaryWxid,
        wechatCsSubscriptionId = sub,
        wechatCsBindingVersion = ver,
    )

    private fun managedProfile(
        subscriptionId: String = subId,
        bindingVersion: Int = bindingVer,
    ) = WeChatManagedProfileState(
        active = true,
        syncStatus = ManagedProfileSyncStatus.SYNCED_PENDING_VERIFY,
        deviceId = deviceId,
        subscriptionId = subscriptionId,
        bindingVersion = bindingVersion,
        cloneSlot = "primary",
        wechatId = primaryWxid,
        wechatAccountName = "受管客服主号",
        syncedAtMs = 10_000L,
    )

    private fun block(
        text: String,
        yTop: Int,
        yBottom: Int,
        xLeft: Int = 100,
        xRight: Int = 860,
        bubbleId: String = "",
        bubbleBounds: IntArray = intArrayOf(),
        bubbleContainerProof: Boolean = false,
    ) = OcrLineBlock(
        text = text,
        boundsNorm = intArrayOf(xLeft, yTop, xRight, yBottom),
        confidence = 0.94f,
        bubbleId = bubbleId,
        bubbleBoundsNorm = bubbleBounds,
        hasBubbleContainerProof = bubbleContainerProof,
    )

    @Before
    fun setUp() {
        AgentRuntime.clearLogs()
        WeChatIsolationController.setScopedConsentResultListener(null)
        WeChatIsolationController.scopedConsentManager.invalidateAll()
        WeChatIsolationController.clearManagedProfile(settings = baseSettings(sub = "", ver = 0))
        WeChatIsolationController.syncSettings(baseSettings(sub = "", ver = 0))
        val cleanNow = maxOf(100_000L, WeChatIsolationController.engine.latestProofTimestampMs() + 100L)
        WeChatIsolationController.engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowTitle = "微信",
                windowId = 101,
                osWindowUserMatchPrimary = true,
                nowMs = cleanNow,
            )
        )
    }

    @After
    fun tearDown() {
        WeChatIsolationController.setScopedConsentResultListener(null)
        WeChatIsolationController.scopedConsentManager.invalidateAll()
        WeChatIsolationController.clearManagedProfile(settings = baseSettings(sub = "", ver = 0))
        WeChatIsolationController.syncSettings(baseSettings(sub = "", ver = 0))
        val cleanNow = maxOf(100_000L, WeChatIsolationController.engine.latestProofTimestampMs() + 100L)
        WeChatIsolationController.engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowTitle = "微信",
                windowId = 101,
                osWindowUserMatchPrimary = true,
                nowMs = cleanNow,
            )
        )
    }

    @Test
    fun endToEndScopedConsentPipelineWithOverlapAndAtomicOneToOneClaim() {
        WeChatIsolationController.applyManagedProfile(managedProfile(), baseSettings())

        val handles = mutableListOf<ScopedConsentClaimHandle>()
        WeChatIsolationController.setScopedConsentResultListener { handles += it }

        val flowId = "vf_scoped_1"
        val epoch = 5L
        val (req, beginErr) = WeChatIsolationController.beginScopedConsentPrompt(
            flowId = flowId,
            epoch = epoch,
            subscriptionId = subId,
            bindingVersion = bindingVer,
            apiLevel = 34,
            deviceId = deviceId,
        )
        assertNull(beginErr)
        assertNotNull(req)
        val promptReq = req!!

        val launchedIntents = mutableListOf<Intent>()
        val coordinator = ScopedConsentActivityCoordinator(
            isRequestActive = WeChatIsolationController::isScopedConsentPromptActive,
            markUserChoiceLaunched = WeChatIsolationController::markScopedConsentUserChoiceLaunched,
            prepareUserChoiceIntent = { fakeIntent() },
            launchSystemConsent = { launchedIntents += it },
            completeResult = { seq, nonce, fid, ep, sId, ver, code, data ->
                WeChatIsolationController.completeScopedConsentPromptResult(
                    seq, nonce, fid, ep, sId, ver, code, data, notifyListener = true,
                )
            },
            cancelPrompt = { seq, nonce, fid, ep, sId, ver, code, msg ->
                WeChatIsolationController.cancelScopedConsentPrompt(
                    seq, nonce, fid, ep, sId, ver, code, msg, notifyListener = true,
                )
            },
            onTerminalAbort = { _, _ -> },
        )

        assertTrue(
            coordinator.onCreate(
                promptSeq = promptReq.promptSeq,
                promptNonce = promptReq.promptNonce,
                flowId = flowId,
                epoch = epoch,
                subscriptionId = subId,
                bindingVersion = bindingVer,
            )
        )
        coordinator.onAttachedToWindow()
        assertEquals(ConfirmLaunchOutcome.LAUNCHED, coordinator.tryConfirmAndLaunch(24))
        assertEquals(1, launchedIntents.size)

        // SystemUI permission -> App selector -> ~0.36s returning overlap into primary WeChat before ActivityResult
        WeChatIsolationController.onScopedConsentForegroundEvent(
            pkg = ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            activity = "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity",
        )
        WeChatIsolationController.onScopedConsentForegroundEvent(
            pkg = ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            activity = ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        WeChatIsolationController.onScopedConsentForegroundEvent(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.LauncherUI",
            hasCloneOrChooser = false,
        )

        val consentData = fakeIntent()
        val resultHandle = coordinator.onActivityResultReceived(Activity.RESULT_OK, consentData)!!
        assertTrue(resultHandle.reasonZh, resultHandle.ok)
        assertTrue(resultHandle.claimToken.isNotBlank())
        assertEquals(listOf(resultHandle), handles)

        // Forged token rejected; mismatched context rejected (and burns token if attempted, so test forged first)
        assertNull(
            WeChatIsolationController.claimScopedConsentGrant(
                claimToken = "forged_token_xyz",
                expectedFlowId = flowId,
                expectedEpoch = epoch,
                expectedSubscriptionId = subId,
                expectedBindingVersion = bindingVer,
            )
        )

        // Atomic 1-to-1 claim with matching context succeeds ONCE and cannot be reused
        val grant = WeChatIsolationController.claimScopedConsentGrant(
            claimToken = resultHandle.claimToken,
            expectedFlowId = flowId,
            expectedEpoch = epoch,
            expectedSubscriptionId = subId,
            expectedBindingVersion = bindingVer,
        )
        assertNotNull(grant)
        assertTrue(grant!!.evidence.userChoiceConfigUsed)
        assertEquals(ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY, grant.evidence.selectorActivity)
        assertEquals(flowId, grant.evidence.flowId)
        assertEquals(epoch, grant.evidence.epoch)

        val reused = WeChatIsolationController.claimScopedConsentGrant(
            claimToken = resultHandle.claimToken,
            expectedFlowId = flowId,
            expectedEpoch = epoch,
            expectedSubscriptionId = subId,
            expectedBindingVersion = bindingVer,
        )
        assertNull("claimToken must be strictly single-use", reused)

        // Claiming with wrong flowId/epoch/binding burns the token and rejects
        val (req2, _) = WeChatIsolationController.beginScopedConsentPrompt(flowId, epoch + 1L, subId, bindingVer, apiLevel = 34)
        WeChatIsolationController.markScopedConsentUserChoiceLaunched(req2!!.promptSeq, req2.promptNonce, flowId, epoch + 1L, subId, bindingVer)
        WeChatIsolationController.onScopedConsentForegroundEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val handle2 = WeChatIsolationController.completeScopedConsentPromptResult(
            req2.promptSeq, req2.promptNonce, flowId, epoch + 1L, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
        )
        assertTrue(handle2.ok)
        assertNull(
            WeChatIsolationController.claimScopedConsentGrant(
                claimToken = handle2.claimToken,
                expectedFlowId = "vf_other_flow",
                expectedEpoch = epoch + 1L,
                expectedSubscriptionId = subId,
                expectedBindingVersion = bindingVer,
            )
        )
        // Token was burned on failed mismatch attempt
        assertNull(
            WeChatIsolationController.claimScopedConsentGrant(
                claimToken = handle2.claimToken,
                expectedFlowId = flowId,
                expectedEpoch = epoch + 1L,
                expectedSubscriptionId = subId,
                expectedBindingVersion = bindingVer,
            )
        )
    }

    @Test
    fun scopedSessionBuildProjectionScopeSignalsProvesContinuousVisibilityWithoutHardcodedOcclusionDrop() = runBlocking {
        var nowMs = 10_000L
        var nanoNow = 1_000_000_000L
        val mgr = ScopedConsentPromptSessionManager(clockMs = { nowMs })
        val (req, err) = mgr.beginScopedConsentRequest("flow_scope_sig", 9L, subId, bindingVer, apiLevel = 34)
        assertNull(err)
        assertTrue(mgr.markUserChoiceConfigLaunched(req!!.promptSeq, req.promptNonce, "flow_scope_sig", 9L, subId, bindingVer))
        nowMs += 150L
        mgr.onForegroundWindowEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        nowMs += 200L
        val handle = mgr.completeConsentResult(
            req.promptSeq, req.promptNonce, "flow_scope_sig", 9L, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
        )
        assertTrue(handle.ok)
        val grant = mgr.claimGrant(handle.claimToken, "flow_scope_sig", 9L, subId, bindingVer)!!

        lateinit var callbacks: ScopedProjectionBackend.Callbacks
        var locked = false
        val session = ScopedOcrCaptureSession(
            config = ScopedOcrCaptureConfig("flow_scope_sig", 9L, subId, bindingVer, 1080, 2400, 420),
            promptEvidence = grant.evidence,
            isDeviceLocked = { locked },
            clockMs = { nowMs },
            nanoClock = { nanoNow },
            backendFactory = { cbs ->
                callbacks = cbs
                object : ScopedProjectionBackend {
                    override suspend fun acquireOneFreshFrame(
                        timeoutMs: Long,
                        canAcceptFrames: () -> Boolean,
                        minAcceptedFrameNs: () -> Long,
                        shouldAbort: () -> String?,
                    ) = ScopedFrameAcquisition(null, "NOOP")
                    override fun release() {}
                }
            },
            frameRecognizer = { _, _ -> emptyList() },
        )

        // Before visibility callback: NOT confirmed, occludedVisibilityDropObserved stays false
        val preVisSignals = session.buildProjectionScopeSignals("proj_real_1")
        assertFalse(preVisSignals.occludedVisibilityDropObserved)
        assertFalse(preVisSignals.continuousSurfaceVisibilityConfirmed)
        assertFalse(preVisSignals.isSingleAppScopePositivelyConfirmed())

        // Simulate real first-attach positive visibility WITHOUT any false drop
        nanoNow += 5_000_000L
        callbacks.onCapturedContentVisibilityChanged(true)
        val activeSignals = session.buildProjectionScopeSignals("proj_real_1")
        assertFalse("Must NOT hardcode occludedVisibilityDropObserved=true", activeSignals.occludedVisibilityDropObserved)
        assertTrue(activeSignals.continuousSurfaceVisibilityConfirmed)
        assertTrue(activeSignals.capturedContentVisible)
        assertEquals(1, activeSignals.visibilityCallbackCount)
        assertTrue(activeSignals.isSingleAppScopePositivelyConfirmed())

        // Verify WeChatProjectionContinuityProof accepts these genuine session signals across all 6 steps
        val proof = WeChatProjectionContinuityProof(
            ContinuitySessionConfig(
                flowId = "flow_scope_sig",
                role = ContactVerificationRole.CUSTOMER,
                epoch = 9L,
                boundPrimaryWechatId = primaryWxid,
                bindingSnapshot = WeChatBindingSnapshot(subId, bindingVer, managedProfileActive = true),
                projectionSessionId = "proj_real_1",
                startedAtMs = nowMs,
                expectedTargetName = "林女士",
                expectedStableContactId = "wxid_cust_real_1",
            )
        )
        fun mkEnv(act: String = "com.tencent.mm.ui.LauncherUI", winId: Int = 101): ContinuityEnvironmentSnapshot {
            nowMs += 100L
            return ContinuityEnvironmentSnapshot(
                nowMs = nowMs,
                flowId = "flow_scope_sig",
                role = ContactVerificationRole.CUSTOMER,
                epoch = 9L,
                bindingSnapshot = WeChatBindingSnapshot(subId, bindingVer, managedProfileActive = true),
                scopeSignals = session.buildProjectionScopeSignals("proj_real_1"),
                observedPkg = WECHAT_PACKAGE,
                observedActivity = act,
                reportedWindowId = winId,
                visibleWindows = listOf(VisibleWindowMeta(windowId = winId, isFocused = true, isActive = true, rootReadable = false)),
            )
        }
        val meOcr = listOf(
            block("微信号：$primaryWxid", 225, 275, 220, 760),
            block("服务", 420, 470, 140, 290),
            block("收藏", 520, 570, 140, 290),
            block("微信", 910, 960, 80, 180),
            block("我", 910, 960, 820, 920),
        )
        val chatOcr = listOf(
            block("林女士", 60, 110, 380, 620),
            block("15:10", 170, 205, 440, 560),
            block("你好，帮我查下订单进度", 240, 290, 150, 610, bubbleId = "b1", bubbleBounds = intArrayOf(132, 226, 640, 310), bubbleContainerProof = true),
            block("好的，马上核对", 360, 410, 340, 845),
            block("发送", 900, 950, 820, 940),
        )
        val infoOcr = listOf(
            block("聊天信息", 55, 105, 120, 360),
            block("林女士", 180, 225, 100, 240),
            block("查找聊天内容", 360, 410, 100, 420),
            block("消息免打扰", 480, 530, 100, 380),
        )
        val profOcr = listOf(
            block("林女士", 160, 220, 260, 560),
            block("微信号：wxid_cust_real_1", 235, 285, 260, 760),
            block("设置备注和标签", 420, 470, 100, 480),
            block("朋友权限", 500, 550, 100, 340),
            block("发消息", 690, 750, 360, 640),
        )
        assertTrue(proof.step(mkEnv(), meOcr).ok)
        assertTrue(proof.step(mkEnv(), chatOcr).ok)
        assertTrue(proof.step(mkEnv("com.tencent.mm.ui.chatting.SingleChatInfoUI", 102), infoOcr).ok)
        assertTrue(proof.step(mkEnv("com.tencent.mm.plugin.profile.ui.ContactInfoUI", 103), profOcr).ok)
        assertTrue(proof.step(mkEnv("com.tencent.mm.ui.chatting.SingleChatInfoUI", 102), infoOcr).ok)
        val s6 = proof.step(mkEnv(), chatOcr)
        assertTrue(s6.errorCode, s6.verified)

        // When target visibility drops or projection stops -> signals immediately become invalid
        callbacks.onCapturedContentVisibilityChanged(false)
        val lostSignals = session.buildProjectionScopeSignals("proj_real_1")
        assertTrue(lostSignals.targetDisappearedObserved)
        assertTrue(lostSignals.projectionStopped)
        assertFalse(lostSignals.continuousSurfaceVisibilityConfirmed)
        assertFalse(lostSignals.isSingleAppScopePositivelyConfirmed())
    }

    @Test
    fun rejectsCancelBackProcessRebuildOutOfOrderLateAndApiBelow34WithoutFullScreenFallback() {
        var nowMs = 10_000L
        val mgr = ScopedConsentPromptSessionManager(clockMs = { nowMs })

        // 1. API < 34 rejected cleanly with no full-screen fallback
        val (apiReq, apiErr) = mgr.beginScopedConsentRequest("f1", 1L, subId, bindingVer, apiLevel = 33)
        assertNull(apiReq)
        assertEquals("SCOPE_API_LEVEL_UNSUPPORTED", apiErr!!.errorCode)

        // Coordinator also refuses when prepareUserChoiceIntent returns null (e.g. API < 34)
        val (rApi34, _) = mgr.beginScopedConsentRequest("f1", 1L, subId, bindingVer, apiLevel = 34)
        val aborts = mutableListOf<String>()
        val api33Coord = ScopedConsentActivityCoordinator(
            isRequestActive = mgr::isPendingRequestActive,
            markUserChoiceLaunched = mgr::markUserChoiceConfigLaunched,
            prepareUserChoiceIntent = { null },
            launchSystemConsent = { throw AssertionError("Must never launch when user-choice intent is null") },
            completeResult = { _, _, _, _, _, _, _, _ -> throw AssertionError("Unreachable") },
            cancelPrompt = { seq, nonce, _, _, _, _, _, _ -> mgr.cancelPendingPrompt(seq, nonce) },
            onTerminalAbort = { code, _ -> aborts += code },
        )
        assertTrue(api33Coord.onCreate(rApi34!!.promptSeq, rApi34.promptNonce, "f1", 1L, subId, bindingVer))
        api33Coord.onAttachedToWindow()
        assertEquals(ConfirmLaunchOutcome.LAUNCH_FAILED, api33Coord.tryConfirmAndLaunch(24))
        assertEquals(listOf("SCOPE_API_LEVEL_UNSUPPORTED"), aborts)

        // 2. Process rebuild (savedInstanceState restoredLaunched=true while in-memory manager has no matching pending) -> aborts cleanly
        val rebuiltAborts = mutableListOf<String>()
        val rebuiltCoord = ScopedConsentActivityCoordinator(
            isRequestActive = mgr::isPendingRequestActive,
            markUserChoiceLaunched = mgr::markUserChoiceConfigLaunched,
            prepareUserChoiceIntent = { fakeIntent() },
            launchSystemConsent = { throw AssertionError("Must not re-launch after process rebuild") },
            completeResult = { _, _, _, _, _, _, _, _ -> throw AssertionError("Unreachable") },
            cancelPrompt = { seq, nonce, _, _, _, _, _, _ -> mgr.cancelPendingPrompt(seq, nonce) },
            onTerminalAbort = { code, _ -> rebuiltAborts += code },
        )
        assertFalse(
            rebuiltCoord.onCreate(
                promptSeq = 999L,
                promptNonce = "lost_in_old_process",
                flowId = "f_lost",
                epoch = 1L,
                subscriptionId = subId,
                bindingVersion = bindingVer,
                restoredLaunched = true,
            )
        )
        assertEquals(listOf("SCOPED_PROMPT_PROCESS_REBUILT"), rebuiltAborts)

        // 3. Cancel / Back / blocked entire-screen dialog / third-party interruption all produce non-ok & ZERO grants
        fun runAbortScenario(simulate: (ScopedConsentRequest) -> Unit, resCode: Int = Activity.RESULT_OK, hasData: Boolean = true): ScopedConsentClaimHandle {
            val (req, _) = mgr.beginScopedConsentRequest("f_neg", 2L, subId, bindingVer, apiLevel = 34)
            assertTrue(mgr.markUserChoiceConfigLaunched(req!!.promptSeq, req.promptNonce, "f_neg", 2L, subId, bindingVer))
            simulate(req)
            return mgr.completeConsentResult(
                req.promptSeq, req.promptNonce, "f_neg", 2L, subId, bindingVer,
                resCode, if (hasData) fakeIntent() else null,
            )
        }
        assertEquals("OCR_CONSENT_CANCELLED", runAbortScenario({
            mgr.onForegroundWindowEvent(ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE, ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY)
        }, resCode = Activity.RESULT_CANCELED).errorCode)
        assertEquals("SCOPE_APP_SELECTOR_MISSING", runAbortScenario({
            mgr.onForegroundWindowEvent(ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE, ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY)
            mgr.onForegroundWindowEvent(ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE, "MediaProjectionPermissionActivity")
        }).errorCode)
        assertEquals("SCOPE_APP_SELECTOR_MISSING", runAbortScenario({
            mgr.onForegroundWindowEvent(ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE, "MediaProjectionPermissionActivity", windowTitle = "共享整个屏幕")
            mgr.onForegroundWindowEvent(ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE, ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY)
        }).errorCode)
        assertEquals("SCOPE_APP_SELECTOR_MISSING", runAbortScenario({
            mgr.onForegroundWindowEvent(ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE, ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY)
            mgr.onForegroundWindowEvent("com.example.other", "OtherActivity")
        }).errorCode)
        val cloneCode = runAbortScenario({
            mgr.onForegroundWindowEvent(ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE, ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY, hasCloneOrChooser = true)
        }).errorCode
        assertTrue(cloneCode in setOf("SCOPE_APP_SELECTOR_MISSING", "SCOPED_PROMPT_MISSING_OR_REBUILT"))

        // 4. Out-of-order: completion before launch marked -> rejected; late result from superseded seq #1 never breaks #2
        val (rOrder, _) = mgr.beginScopedConsentRequest("f_ord", 3L, subId, bindingVer, apiLevel = 34)
        val outOfOrder = mgr.completeConsentResult(rOrder!!.promptSeq, rOrder.promptNonce, "f_ord", 3L, subId, bindingVer, Activity.RESULT_OK, fakeIntent())
        assertFalse(outOfOrder.ok)
        assertEquals("SCOPED_PROMPT_ORDER_INVALID", outOfOrder.errorCode)

        val (r1, _) = mgr.beginScopedConsentRequest("f_a", 10L, subId, bindingVer, apiLevel = 34)
        assertTrue(mgr.markUserChoiceConfigLaunched(r1!!.promptSeq, r1.promptNonce, "f_a", 10L, subId, bindingVer))
        val (r2, _) = mgr.beginScopedConsentRequest("f_b", 11L, subId, bindingVer, apiLevel = 34)
        assertTrue(mgr.markUserChoiceConfigLaunched(r2!!.promptSeq, r2.promptNonce, "f_b", 11L, subId, bindingVer))

        // Late cancel and late completion for old r1 must fail as superseded without touching active r2!
        assertFalse(mgr.cancelPendingPrompt(r1.promptSeq, r1.promptNonce))
        val lateR1 = mgr.completeConsentResult(r1.promptSeq, r1.promptNonce, "f_a", 10L, subId, bindingVer, Activity.RESULT_OK, fakeIntent())
        assertFalse(lateR1.ok)
        assertEquals("SCOPED_PROMPT_SUPERSEDED", lateR1.errorCode)

        nowMs += 50L
        mgr.onForegroundWindowEvent(ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE, ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY)
        nowMs += 100L
        val okR2 = mgr.completeConsentResult(r2.promptSeq, r2.promptNonce, "f_b", 11L, subId, bindingVer, Activity.RESULT_OK, fakeIntent())
        assertTrue(okR2.ok)
        assertNotNull(mgr.claimGrant(okR2.claimToken, "f_b", 11L, subId, bindingVer))

        // 5. Rebinding / lockscreen invalidates unclaimed grant token
        WeChatIsolationController.applyManagedProfile(managedProfile(), baseSettings())
        val (rRebind, _) = WeChatIsolationController.beginScopedConsentPrompt("f_rb", 12L, subId, bindingVer, apiLevel = 34)
        WeChatIsolationController.markScopedConsentUserChoiceLaunched(rRebind!!.promptSeq, rRebind.promptNonce, "f_rb", 12L, subId, bindingVer)
        WeChatIsolationController.onScopedConsentForegroundEvent(ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE, ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY)
        val rebindHandle = WeChatIsolationController.completeScopedConsentPromptResult(
            rRebind.promptSeq, rRebind.promptNonce, "f_rb", 12L, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
        )
        assertTrue(rebindHandle.ok)
        WeChatIsolationController.onScreenLockedOrOff()
        assertNull(
            WeChatIsolationController.claimScopedConsentGrant(
                rebindHandle.claimToken, "f_rb", 12L, subId, bindingVer,
            )
        )
    }

    @Test
    fun beforeVsAfterSelectorTimingSeparatesUptimeFromElapsedAndIgnoresPreLaunchOrLateEventsAndOldCancels() {
        // Deliberately separate elapsedRealtime (~5_000_000ms, including deep sleep) from A11y eventTime uptimeMillis (~120_000ms).
        var elapsedNowMs = 5_000_000L
        var uptimeNowMs = 120_000L
        val mgr = ScopedConsentPromptSessionManager(
            clockMs = { elapsedNowMs },
            uptimeClockMs = { uptimeNowMs },
        )

        // 1A (BEFORE): Premature selector arrives after beginScopedConsentRequest BEFORE markUserChoiceConfigLaunched;
        // then launch runs and NO post-launch selector arrives -> MUST reject with SCOPE_APP_SELECTOR_MISSING!
        val (rPreOnly, errPre) = mgr.beginScopedConsentRequest("f_pre", 20L, subId, bindingVer, apiLevel = 34)
        assertNull(errPre)
        elapsedNowMs += 20L
        uptimeNowMs += 20L
        mgr.onForegroundWindowEvent(
            pkg = ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            activity = ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
            eventUptimeMs = uptimeNowMs,
        )
        elapsedNowMs += 30L
        uptimeNowMs += 30L
        assertTrue(mgr.markUserChoiceConfigLaunched(rPreOnly!!.promptSeq, rPreOnly.promptNonce, "f_pre", 20L, subId, bindingVer))
        elapsedNowMs += 80L
        val preOnlyRes = mgr.completeConsentResult(
            rPreOnly.promptSeq, rPreOnly.promptNonce, "f_pre", 20L, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
        )
        assertFalse(preOnlyRes.ok)
        assertEquals("SCOPE_APP_SELECTOR_MISSING", preOnlyRes.errorCode)
        assertNull(mgr.claimGrant(preOnlyRes.claimToken, "f_pre", 20L, subId, bindingVer))

        // 1B (AFTER comparison): Same premature selector before launch, THEN launch, THEN genuine post-launch selector -> SUCCEEDS!
        elapsedNowMs += 500L
        uptimeNowMs += 100L
        val (rPreThenPost, errAfter) = mgr.beginScopedConsentRequest("f_after", 21L, subId, bindingVer, apiLevel = 34)
        assertNull(errAfter)
        elapsedNowMs += 15L
        uptimeNowMs += 15L
        mgr.onForegroundWindowEvent(
            pkg = ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            activity = ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
            eventUptimeMs = uptimeNowMs,
        )
        elapsedNowMs += 25L
        uptimeNowMs += 25L
        assertTrue(mgr.markUserChoiceConfigLaunched(rPreThenPost!!.promptSeq, rPreThenPost.promptNonce, "f_after", 21L, subId, bindingVer))
        elapsedNowMs += 40L
        uptimeNowMs += 40L
        mgr.onForegroundWindowEvent(
            pkg = ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            activity = ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
            eventUptimeMs = uptimeNowMs,
        )
        elapsedNowMs += 100L
        val preThenPostRes = mgr.completeConsentResult(
            rPreThenPost.promptSeq, rPreThenPost.promptNonce, "f_after", 21L, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
        )
        assertTrue(preThenPostRes.reasonZh, preThenPostRes.ok)
        assertNotNull(mgr.claimGrant(preThenPostRes.claimToken, "f_after", 21L, subId, bindingVer))

        // 2A (Delayed stale A11y event): event occurred in uptimeMillis BEFORE launchUptimeMs, delivered AFTER launch -> REJECTED!
        elapsedNowMs += 500L
        uptimeNowMs += 100L
        val (rLateOnly, _) = mgr.beginScopedConsentRequest("f_late_only", 22L, subId, bindingVer, apiLevel = 34)
        elapsedNowMs += 10L
        uptimeNowMs += 10L
        val stalePreLaunchUptime = uptimeNowMs - 40L
        assertTrue(mgr.markUserChoiceConfigLaunched(rLateOnly!!.promptSeq, rLateOnly.promptNonce, "f_late_only", 22L, subId, bindingVer))
        elapsedNowMs += 50L
        mgr.onForegroundWindowEvent(
            pkg = ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            activity = ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
            eventUptimeMs = stalePreLaunchUptime,
        )
        elapsedNowMs += 50L
        val lateOnlyRes = mgr.completeConsentResult(
            rLateOnly.promptSeq, rLateOnly.promptNonce, "f_late_only", 22L, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
        )
        assertFalse(lateOnlyRes.ok)
        assertEquals("SCOPE_APP_SELECTOR_MISSING", lateOnlyRes.errorCode)

        // 2B (Out-of-order stale event ignored + real post-launch selector accepted, even when uptimeMillis << elapsedRealtime):
        elapsedNowMs += 500L
        uptimeNowMs += 100L
        val (rDisjoint, _) = mgr.beginScopedConsentRequest("f_disjoint", 23L, subId, bindingVer, apiLevel = 34)
        val launchUptime = uptimeNowMs
        assertTrue(mgr.markUserChoiceConfigLaunched(rDisjoint!!.promptSeq, rDisjoint.promptNonce, "f_disjoint", 23L, subId, bindingVer))
        elapsedNowMs += 20L
        // Stale delayed selector from before launch (uptime < launchUptime) is ignored cleanly
        mgr.onForegroundWindowEvent(
            pkg = ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            activity = ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
            eventUptimeMs = launchUptime - 15L,
        )
        // Also stale full-screen/permission event from before launch must not poison new launch
        mgr.onForegroundWindowEvent(
            pkg = ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            activity = "MediaProjectionPermissionActivity",
            windowTitle = "共享整个屏幕",
            eventUptimeMs = launchUptime - 10L,
        )
        // Real post-launch selector arrives cleanly (uptime >= launchUptime, despite uptime << registeredElapsedMs)
        elapsedNowMs += 30L
        uptimeNowMs += 30L
        mgr.onForegroundWindowEvent(
            pkg = ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            activity = ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
            eventUptimeMs = uptimeNowMs,
        )
        // Delayed older PermissionActivity (uptime between launch and selector) must not count as backing out from selector
        mgr.onForegroundWindowEvent(
            pkg = ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            activity = "MediaProjectionPermissionActivity",
            eventUptimeMs = launchUptime + 5L,
        )
        elapsedNowMs += 80L
        val disjointRes = mgr.completeConsentResult(
            rDisjoint.promptSeq, rDisjoint.promptNonce, "f_disjoint", 23L, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
        )
        assertTrue(disjointRes.reasonZh, disjointRes.ok)

        // 3. Old cancel from earlier request MUST NOT clear new valid grant even with clearGrants = true!
        assertFalse(mgr.cancelPendingPrompt(rPreOnly.promptSeq, rPreOnly.promptNonce, clearGrants = true))
        assertFalse(mgr.cancelPendingPrompt(promptSeq = null, promptNonce = rPreOnly.promptNonce, clearGrants = true))
        val preservedGrant = mgr.claimGrant(disjointRes.claimToken, "f_disjoint", 23L, subId, bindingVer)
        assertNotNull(preservedGrant)
        assertEquals("f_disjoint", preservedGrant!!.evidence.flowId)

        // 4. Controller integration: premature selector before markScopedConsentUserChoiceLaunched also rejected
        WeChatIsolationController.applyManagedProfile(managedProfile(), baseSettings())
        val (ctrlPre, _) = WeChatIsolationController.beginScopedConsentPrompt("f_ctrl_pre", 30L, subId, bindingVer, apiLevel = 34)
        WeChatIsolationController.onScopedConsentForegroundEvent(
            pkg = ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            activity = ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(ctrlPre!!.promptSeq, ctrlPre.promptNonce, "f_ctrl_pre", 30L, subId, bindingVer))
        val ctrlPreRes = WeChatIsolationController.completeScopedConsentPromptResult(
            ctrlPre.promptSeq, ctrlPre.promptNonce, "f_ctrl_pre", 30L, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
        )
        assertFalse(ctrlPreRes.ok)
        assertEquals("SCOPE_APP_SELECTOR_MISSING", ctrlPreRes.errorCode)
    }

    @Test
    fun singleInstanceOnNewIntentFreezesInFlightPromptPreventsLateResultCrossBindingAndNeverDropsIncomingRequest() {
        WeChatIsolationController.applyManagedProfile(managedProfile(), baseSettings())
        val scopedHandles = mutableListOf<ScopedConsentClaimHandle>()
        WeChatIsolationController.setScopedConsentResultListener { scopedHandles += it }

        // 1. Scoped A launched & in-flight waiting on system UI; incoming Scoped B arrives via onNewIntent
        val (reqA, errA) = WeChatIsolationController.beginScopedConsentPrompt("f_si_a", 40L, subId, bindingVer, apiLevel = 34)
        assertNull(errA)
        val scopedCoordA = ScopedConsentActivityCoordinator(
            isRequestActive = WeChatIsolationController::isScopedConsentPromptActive,
            markUserChoiceLaunched = WeChatIsolationController::markScopedConsentUserChoiceLaunched,
            prepareUserChoiceIntent = { fakeIntent() },
            launchSystemConsent = { },
            completeResult = { seq, nonce, fid, ep, sId, ver, code, data ->
                WeChatIsolationController.completeScopedConsentPromptResult(seq, nonce, fid, ep, sId, ver, code, data, notifyListener = true)
            },
            cancelPrompt = { seq, nonce, fid, ep, sId, ver, code, msg ->
                WeChatIsolationController.cancelScopedConsentPrompt(seq, nonce, fid, ep, sId, ver, code, msg, notifyListener = true)
            },
            onTerminalAbort = { _, _ -> },
        )
        val legacyCoordIdle = OneShotOcrConsentCoordinator(
            isSessionActive = { false },
            confirmWindowWithEngine = { _, _, _, _ -> false },
            launchSystemConsent = { },
            onAbortBeforeLaunch = { _, _ -> },
        )
        assertTrue(scopedCoordA.onCreate(reqA!!.promptSeq, reqA.promptNonce, "f_si_a", 40L, subId, bindingVer))
        scopedCoordA.onAttachedToWindow()
        assertEquals(ConfirmLaunchOutcome.LAUNCHED, scopedCoordA.tryConfirmAndLaunch(24))

        // Service initiates B while A is still in-flight, and Android routes B to existing singleInstance Activity via onNewIntent
        val (reqB, errB) = WeChatIsolationController.beginScopedConsentPrompt("f_si_b", 41L, subId, bindingVer, apiLevel = 34)
        assertNull(errB)
        var attachCancelled = 0
        var hostFinished = 0
        val legacyAborts = mutableListOf<String>()
        val incomingLegacyRejections = mutableListOf<Pair<String, String>>()
        val router1 = ConsentSingleInstanceRouter(
            legacyCoordinator = legacyCoordIdle,
            scopedCoordinator = scopedCoordA,
            cancelPendingAttach = { attachCancelled++ },
            onAbortCurrentLegacy = { code, _ -> legacyAborts += code },
            onRejectIncomingScoped = { req, code, reason ->
                val cancelled = WeChatIsolationController.cancelScopedConsentPrompt(
                    promptSeq = req.scopedPromptSeq,
                    promptNonce = req.scopedPromptNonce,
                    flowId = req.expectedFlowId,
                    epoch = req.expectedVerificationEpoch,
                    subscriptionId = req.expectedSubscriptionId,
                    bindingVersion = req.expectedBindingVersion,
                    reasonCode = code,
                    reasonZh = reason,
                    notifyListener = true,
                )
                if (!cancelled) {
                    WeChatIsolationController.notifyScopedConsentBusyIfIdle(
                        promptSeq = req.scopedPromptSeq,
                        flowId = req.expectedFlowId,
                        epoch = req.expectedVerificationEpoch,
                        subscriptionId = req.expectedSubscriptionId,
                        bindingVersion = req.expectedBindingVersion,
                        reasonCode = code,
                        reasonZh = reason,
                    )
                }
            },
            onRejectIncomingLegacy = { req, code, _ -> incomingLegacyRejections += req.ocrMode to code },
            finishHost = { hostFinished++ },
        )

        router1.onNewIntent(
            currentIsScoped = true,
            incoming = ParsedConsentRequest(
                ocrMode = OneShotOcrConsentActivity.OCR_MODE_SCOPED_VERIFY,
                targetCustomer = "",
                expectedFlowId = "f_si_b",
                expectedVerificationEpoch = 41L,
                requireActiveSuspension = false,
                scopedPromptSeq = reqB!!.promptSeq,
                scopedPromptNonce = reqB.promptNonce,
                expectedSubscriptionId = subId,
                expectedBindingVersion = bindingVer,
            ),
        )
        assertEquals(1, attachCancelled)
        assertEquals(1, hostFinished)
        assertTrue(scopedCoordA.isResolved())
        assertTrue(scopedCoordA.isAborted())
        assertFalse(WeChatIsolationController.scopedConsentManager.hasAnyPendingPrompt())
        // B must NEVER be silently lost: listener explicitly notified with OCR_CONSENT_INSTANCE_BUSY!
        assertEquals(1, scopedHandles.size)
        assertFalse(scopedHandles.single().ok)
        assertEquals("f_si_b", scopedHandles.single().flowId)
        assertEquals("OCR_CONSENT_INSTANCE_BUSY", scopedHandles.single().errorCode)

        // Late RESULT_OK from A's ActivityResultLauncher must drop completely and NEVER bind to B!
        assertNull(scopedCoordA.onActivityResultReceived(Activity.RESULT_OK, fakeIntent()))
        scopedCoordA.onDestroy(isFinishing = true)
        assertEquals(1, scopedHandles.size)

        // Clean retry C in a fresh Activity succeeds 1-to-1
        val (reqC, errC) = WeChatIsolationController.beginScopedConsentPrompt("f_si_c", 42L, subId, bindingVer, apiLevel = 34)
        assertNull(errC)
        val scopedCoordC = ScopedConsentActivityCoordinator(
            isRequestActive = WeChatIsolationController::isScopedConsentPromptActive,
            markUserChoiceLaunched = WeChatIsolationController::markScopedConsentUserChoiceLaunched,
            prepareUserChoiceIntent = { fakeIntent() },
            launchSystemConsent = { },
            completeResult = { seq, nonce, fid, ep, sId, ver, code, data ->
                WeChatIsolationController.completeScopedConsentPromptResult(seq, nonce, fid, ep, sId, ver, code, data, notifyListener = true)
            },
            cancelPrompt = { seq, nonce, fid, ep, sId, ver, code, msg ->
                WeChatIsolationController.cancelScopedConsentPrompt(seq, nonce, fid, ep, sId, ver, code, msg, notifyListener = true)
            },
            onTerminalAbort = { _, _ -> },
        )
        assertTrue(scopedCoordC.onCreate(reqC!!.promptSeq, reqC.promptNonce, "f_si_c", 42L, subId, bindingVer))
        scopedCoordC.onAttachedToWindow()
        assertEquals(ConfirmLaunchOutcome.LAUNCHED, scopedCoordC.tryConfirmAndLaunch(24))
        WeChatIsolationController.onScopedConsentForegroundEvent(
            pkg = ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            activity = ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val resC = scopedCoordC.onActivityResultReceived(Activity.RESULT_OK, fakeIntent())!!
        assertTrue(resC.ok)
        assertNotNull(WeChatIsolationController.claimScopedConsentGrant(resC.claimToken, "f_si_c", 42L, subId, bindingVer))

        // 2. Legacy A in-flight + incoming Legacy B AND incoming Scoped B:
        //    A frozen so late RESULT_OK returns false (never starts backfill service); B explicitly notified.
        scopedHandles.clear()
        val legacyCoordA = OneShotOcrConsentCoordinator(
            isSessionActive = { true },
            confirmWindowWithEngine = { _, _, _, _ -> true },
            launchSystemConsent = { },
            onAbortBeforeLaunch = { _, _ -> },
        )
        assertTrue(legacyCoordA.onCreate("verify_step", "f_leg_a", 50L, requireActiveSuspension = true))
        legacyCoordA.onAttachedToWindow()
        assertEquals(ConfirmLaunchOutcome.LAUNCHED, legacyCoordA.tryConfirmAndLaunch(31))

        val router2 = ConsentSingleInstanceRouter(
            legacyCoordinator = legacyCoordA,
            scopedCoordinator = scopedCoordC, // already resolved
            cancelPendingAttach = { attachCancelled++ },
            onAbortCurrentLegacy = { code, _ -> legacyAborts += code },
            onRejectIncomingScoped = { req, code, reason ->
                WeChatIsolationController.notifyScopedConsentBusyIfIdle(
                    req.scopedPromptSeq, req.expectedFlowId, req.expectedVerificationEpoch,
                    req.expectedSubscriptionId, req.expectedBindingVersion, code, reason,
                )
            },
            onRejectIncomingLegacy = { req, code, _ -> incomingLegacyRejections += req.ocrMode to code },
            finishHost = { hostFinished++ },
        )
        router2.onNewIntent(
            currentIsScoped = false,
            incoming = ParsedConsentRequest(
                ocrMode = "verify_step",
                targetCustomer = "",
                expectedFlowId = "f_leg_b",
                expectedVerificationEpoch = 51L,
                requireActiveSuspension = true,
                scopedPromptSeq = -1L,
                scopedPromptNonce = "",
                expectedSubscriptionId = "",
                expectedBindingVersion = null,
            ),
        )
        assertEquals(listOf("OCR_CONSENT_SUPERSEDED"), legacyAborts)
        assertEquals(listOf("verify_step" to "OCR_CONSENT_INSTANCE_BUSY"), incomingLegacyRejections)
        assertFalse(legacyCoordA.onActivityResultReceived())

        // 3. Scoped A BEFORE launch (not yet launched) + incoming Legacy B -> attach cancelled, A aborted, B notified
        val (reqPreAttach, _) = WeChatIsolationController.beginScopedConsentPrompt("f_pre_att", 60L, subId, bindingVer, apiLevel = 34)
        val preAttachCoord = ScopedConsentActivityCoordinator(
            isRequestActive = WeChatIsolationController::isScopedConsentPromptActive,
            markUserChoiceLaunched = WeChatIsolationController::markScopedConsentUserChoiceLaunched,
            prepareUserChoiceIntent = { fakeIntent() },
            launchSystemConsent = { throw AssertionError("Must never launch after onNewIntent") },
            completeResult = { seq, nonce, fid, ep, sId, ver, code, data ->
                WeChatIsolationController.completeScopedConsentPromptResult(seq, nonce, fid, ep, sId, ver, code, data, notifyListener = true)
            },
            cancelPrompt = { seq, nonce, fid, ep, sId, ver, code, msg ->
                WeChatIsolationController.cancelScopedConsentPrompt(seq, nonce, fid, ep, sId, ver, code, msg, notifyListener = true)
            },
            onTerminalAbort = { _, _ -> },
        )
        assertTrue(preAttachCoord.onCreate(reqPreAttach!!.promptSeq, reqPreAttach.promptNonce, "f_pre_att", 60L, subId, bindingVer))
        preAttachCoord.onAttachedToWindow()
        val router3 = ConsentSingleInstanceRouter(
            legacyCoordinator = legacyCoordA,
            scopedCoordinator = preAttachCoord,
            cancelPendingAttach = { attachCancelled++ },
            onAbortCurrentLegacy = { code, _ -> legacyAborts += code },
            onRejectIncomingScoped = { _, _, _ -> },
            onRejectIncomingLegacy = { req, code, _ -> incomingLegacyRejections += req.ocrMode to code },
            finishHost = { hostFinished++ },
        )
        router3.onNewIntent(
            currentIsScoped = true,
            incoming = ParsedConsentRequest(
                ocrMode = "chat",
                targetCustomer = "客户",
                expectedFlowId = "f_chat_b",
                expectedVerificationEpoch = 61L,
                requireActiveSuspension = true,
                scopedPromptSeq = -1L,
                scopedPromptNonce = "",
                expectedSubscriptionId = "",
                expectedBindingVersion = null,
            ),
        )
        assertFalse(WeChatIsolationController.scopedConsentManager.hasAnyPendingPrompt())
        assertEquals(ConfirmLaunchOutcome.ALREADY_HANDLED, preAttachCoord.tryConfirmAndLaunch(25))
        assertEquals("chat" to "OCR_CONSENT_INSTANCE_BUSY", incomingLegacyRejections.last())
    }
}
