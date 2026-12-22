package com.touchlink.android.agent

import android.os.Build
import com.touchlink.android.BuildConfig
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.overlay.CaptureOverlayGate
import com.touchlink.android.wechat.ClaimedScopedConsentGrant
import com.touchlink.android.wechat.ContactVerificationRole
import com.touchlink.android.wechat.ContinuityEnvironmentSnapshot
import com.touchlink.android.wechat.ContinuityProofStage
import com.touchlink.android.wechat.ContinuitySessionConfig
import com.touchlink.android.wechat.LocalScreenOcrCapture
import com.touchlink.android.wechat.ProjectionScopeSignals
import com.touchlink.android.wechat.ScopedConsentClaimHandle
import com.touchlink.android.wechat.ScopedConsentRequest
import com.touchlink.android.wechat.ScopedOcrCaptureConfig
import com.touchlink.android.wechat.ScopedOcrCaptureSession
import com.touchlink.android.wechat.WeChatInAppAccountDetector
import com.touchlink.android.wechat.WeChatIsolationController
import com.touchlink.android.wechat.WeChatPrivacySanitizer
import com.touchlink.android.wechat.WeChatUiGuidance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

internal data class ScopedA11yVerifySnapshot(
    val a11yEnabled: Boolean,
    val screenInteractive: Boolean,
    val unlocked: Boolean,
    val precondition: AgentAccessibilityService.OcrWindowPrecondition,
)

internal enum class VerifyTapDispatchOutcome {
    HANDLED,
    NOT_APPLICABLE,
}

/**
 * Coordinates Android 14+ single-app scoped CUSTOMER continuous verification in [AgentForegroundService]
 * without introducing any parallel verification engine or background capture loop.
 */
internal class ScopedCustomerVerificationCoordinator(
    private val controller: WeChatIsolationController = WeChatIsolationController,
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val apiLevelProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val settingsProvider: () -> AgentSettings,
    private val a11yProvider: () -> ScopedA11yVerifySnapshot,
    private val launchScopedConsentActivity: (ScopedConsentRequest) -> Unit,
    private val createCaptureSession: (ClaimedScopedConsentGrant, ScopedOcrCaptureConfig) -> ScopedOcrCaptureSession,
    private val buildSessionConfig: (ClaimedScopedConsentGrant) -> ScopedOcrCaptureConfig,
    private val setMediaProjectionForeground: (enabled: Boolean, statusText: String) -> Unit,
    private val overlayGateProvider: () -> CaptureOverlayGate? = { null },
    private val onUiReceipt: (title: String, hint: String, step: String, code: String, toastText: String?) -> Unit,
    private val onLog: (tag: String, msg: String) -> Unit = { tag, msg -> AgentRuntime.log(tag, msg) },
    private val sleepMs: suspend (Long) -> Unit = { delay(it) },
    private val transitionWaitTimeoutMs: Long = DEFAULT_TRANSITION_WAIT_TIMEOUT_MS,
    private val transitionSettleMs: Long = DEFAULT_TRANSITION_SETTLE_MS,
    private val transitionPollMs: Long = DEFAULT_TRANSITION_POLL_MS,
) {
    private data class PendingConsentPromptKey(
        val launchGen: Long,
        val promptSeq: Long,
        val flowId: String,
        val epoch: Long,
        val subscriptionId: String,
        val bindingVersion: Int,
    )

    private sealed class ConsentHandleVerdict {
        data object Ignore : ConsentHandleVerdict()
        data class Accepted(
            val genBefore: Long,
            val subscriptionId: String,
            val bindingVersion: Int?,
        ) : ConsentHandleVerdict()
    }

    private val lock = Any()
    private val generation = AtomicLong(0L)
    private val stepTokenSeq = AtomicLong(0L)
    private val activeStepToken = AtomicLong(0L)

    @Volatile
    private var awaitingPrompt: PendingConsentPromptKey? = null

    private val consumedPromptSeqs = LinkedHashSet<Long>()
    private val consumedClaimTokens = LinkedHashSet<String>()

    @Volatile
    private var activeSession: ScopedOcrCaptureSession? = null

    @Volatile
    private var activeProjectionSessionId: String = ""

    @Volatile
    private var activeFlowId: String = ""

    @Volatile
    private var activeEpoch: Long = -1L

    @Volatile
    private var inScopedRound: Boolean = false

    @Volatile
    private var consentHandoffInProgress: Boolean = false

    @Volatile
    private var activeRoundStepToken: Long = 0L

    private var stepJobLaunchingToken: Long = 0L

    @Volatile
    private var pendingJob: Job? = null

    fun hasActiveCaptureSession(): Boolean = synchronized(lock) { activeSession != null }

    fun isCaptureStartedVolatile(): Boolean = activeSession != null || consentHandoffInProgress

    fun isStepInFlight(): Boolean = activeStepToken.get() != 0L

    private fun isBusyLocked(): Boolean =
        consentHandoffInProgress ||
            stepJobLaunchingToken != 0L ||
            activeStepToken.get() != 0L ||
            pendingJob?.isActive == true

    fun isScopedRoundActive(): Boolean {
        val localActive = synchronized(lock) {
            inScopedRound || consentHandoffInProgress || awaitingPrompt != null || activeSession != null
        }
        return localActive ||
            controller.scopedConsentManager.hasAnyPendingPrompt() ||
            controller.engine.hasActiveContinuityVerification()
    }

    fun shouldHandleVerifyTap(needsOcr: Boolean, isWeChatPkg: Boolean): Boolean {
        if (isScopedRoundActive()) {
            return true
        }
        return needsOcr &&
            isWeChatPkg &&
            controller.evaluateContinuousCustomerOcrEligibility(
                apiLevel = apiLevelProvider(),
                nowMs = wallClockMs(),
            )
    }

    fun handleVerifyTap(
        scope: CoroutineScope,
        initialSnapshot: ScopedA11yVerifySnapshot,
        needsOcr: Boolean,
    ): VerifyTapDispatchOutcome {
        val isWx = WeChatInAppAccountDetector.isWeChatPackage(initialSnapshot.precondition.pkg)
        if (!shouldHandleVerifyTap(needsOcr, isWx)) {
            return VerifyTapDispatchOutcome.NOT_APPLICABLE
        }

        val (currentSess, busyNow, awaiting) = synchronized(lock) {
            Triple(activeSession, inScopedRound && isBusyLocked(), awaitingPrompt)
        }
        val hasPendingPrompt = controller.scopedConsentManager.hasAnyPendingPrompt()
        val activeEngineInfo = controller.engine.currentContinuityVerificationSessionInfo()
        val hasAnyRoundState = busyNow || currentSess != null || awaiting != null || hasPendingPrompt || activeEngineInfo != null

        // Safety fail-closed even if Step 1 or consent handoff is in flight: revoked, locked/a11y-off, or unbound.
        if (currentSess != null && !currentSess.isActive()) {
            return VerifyTapDispatchOutcome.HANDLED
        }
        if (hasAnyRoundState) {
            if (!initialSnapshot.a11yEnabled || !initialSnapshot.screenInteractive || !initialSnapshot.unlocked) {
                val code = if (!initialSnapshot.a11yEnabled) "A11Y_DISABLED" else "SCREEN_LOCKED"
                val msg = if (!initialSnapshot.a11yEnabled) "无障碍服务已断开，核验已中止" else "屏幕已锁定或熄屏，请解锁后重试"
                cancelOrInvalidate(reasonCode = code, reasonZh = msg, notifyListener = true, emitUi = true)
                return VerifyTapDispatchOutcome.HANDLED
            }
            val managedErr = controller.validateManagedPrimaryForContinuity(settingsProvider().deviceId)
            if (managedErr != null) {
                cancelOrInvalidate(
                    reasonCode = managedErr.first,
                    reasonZh = managedErr.second,
                    notifyListener = true,
                    emitUi = true,
                )
                return VerifyTapDispatchOutcome.HANDLED
            }
        }

        if (busyNow) {
            emitReceipt("正在识字", "请等待本帧识别完成", "busy", "", null)
            return VerifyTapDispatchOutcome.HANDLED
        }

        if (awaiting != null || hasPendingPrompt) {
            emitReceipt(
                title = "请选主微信单应用",
                hint = WeChatUiGuidance.scopedConsentDisclosure(),
                step = "blocked",
                code = "SCREEN_CONSENT_REQUIRED",
                toastText = null,
            )
            return VerifyTapDispatchOutcome.HANDLED
        }

        val (sessNow, recheckedBusy) = synchronized(lock) {
            activeSession to (inScopedRound && isBusyLocked())
        }
        if (recheckedBusy) {
            emitReceipt("正在识字", "请等待本帧识别完成", "busy", "", null)
            return VerifyTapDispatchOutcome.HANDLED
        }

        val activeInfo = controller.engine.currentContinuityVerificationSessionInfo()
        if (activeInfo != null || sessNow != null) {
            if (activeInfo == null || sessNow == null) {
                cancelOrInvalidate(
                    reasonCode = "PROJECTION_STOPPED_OR_CHANGED",
                    reasonZh = "单应用共享会话已结束，请重新点「核验」发起",
                    notifyListener = activeInfo != null,
                )
                return VerifyTapDispatchOutcome.HANDLED
            }
            launchManualStep(scope, sessNow, activeInfo.stage)
            return VerifyTapDispatchOutcome.HANDLED
        }

        startNewScopedConsentPrompt(initialSnapshot)
        return VerifyTapDispatchOutcome.HANDLED
    }

    private fun startNewScopedConsentPrompt(snapshot: ScopedA11yVerifySnapshot) {
        if (!snapshot.a11yEnabled) {
            emitCodeReceipt("blocked", "A11Y_DISABLED")
            return
        }
        if (!snapshot.screenInteractive || !snapshot.unlocked) {
            emitCodeReceipt("blocked", "SCREEN_LOCKED")
            return
        }
        val pre = snapshot.precondition
        if (!pre.ok || !WeChatInAppAccountDetector.isWeChatPackage(pre.pkg) || pre.windowId <= 0) {
            val code = pre.errorCode.ifBlank {
                if (!WeChatInAppAccountDetector.isWeChatPackage(pre.pkg)) "NOT_IN_WECHAT" else "WECHAT_SOURCE_UNKNOWN"
            }
            emitCodeReceipt("blocked", code)
            return
        }
        val settings = settingsProvider()
        val managedErr = controller.validateManagedPrimaryForContinuity(settings.deviceId)
        if (managedErr != null) {
            emitCodeReceipt("blocked", managedErr.first)
            return
        }
        val bindingSnap = controller.captureBindingSnapshot(settings)
        val meta = controller.engine.currentPendingVerificationFlowMeta(wallClockMs())
        if (meta == null || meta.expired || meta.role != ContactVerificationRole.CUSTOMER ||
            !WeChatInAppAccountDetector.isValidFullWechatId(meta.expectedStableContactId)
        ) {
            emitCodeReceipt("blocked", if (meta?.expired == true) "CONTACT_SESSION_EXPIRED" else "VERIFICATION_NOT_STARTED")
            return
        }
        val epoch = controller.engine.currentContactVerificationEpoch()

        var staleToClose: ScopedOcrCaptureSession? = null
        var jobToCancel: Job? = null
        val promptGen = synchronized(lock) {
            if (inScopedRound || consentHandoffInProgress || awaitingPrompt != null || activeSession != null) {
                -1L
            } else {
                val nextGen = generation.incrementAndGet()
                jobToCancel = pendingJob
                pendingJob = null
                awaitingPrompt = null
                consentHandoffInProgress = false
                staleToClose = detachSessionLocked()
                inScopedRound = true
                nextGen
            }
        }
        if (promptGen < 0L) {
            emitReceipt("正在启动核验", "请勿重复点击", "busy", "", null)
            return
        }
        jobToCancel?.cancel()
        staleToClose?.close("SESSION_SUPERSEDED")
        setMediaProjectionForeground(false, "准备发起单应用授权...")
        if (generation.get() != promptGen) {
            return
        }

        val (req, errHandle) = controller.beginScopedConsentPrompt(
            flowId = meta.flowId,
            epoch = epoch,
            subscriptionId = bindingSnap.cleanSubscriptionId,
            bindingVersion = bindingSnap.validBindingVersion,
            apiLevel = apiLevelProvider(),
            deviceId = settings.deviceId,
        )
        if (req == null) {
            val stillCurrent = synchronized(lock) {
                if (generation.get() != promptGen) {
                    false
                } else {
                    generation.incrementAndGet()
                    inScopedRound = false
                    awaitingPrompt = null
                    true
                }
            }
            if (!stillCurrent) {
                return
            }
            val code = errHandle?.errorCode.orEmpty().ifBlank { "SCOPED_PROMPT_INVALID_CONTEXT" }
            onLog("VFY", "scoped_prompt_rejected code=$code")
            emitCodeReceipt("blocked", code)
            return
        }

        val registered = synchronized(lock) {
            if (generation.get() != promptGen) {
                false
            } else {
                awaitingPrompt = PendingConsentPromptKey(
                    launchGen = promptGen,
                    promptSeq = req.promptSeq,
                    flowId = req.flowId,
                    epoch = req.epoch,
                    subscriptionId = req.subscriptionId,
                    bindingVersion = req.bindingVersion,
                )
                true
            }
        }
        if (!registered) {
            // Cancelled before awaitingPrompt was published; release ONLY this prompt without affecting any newer one.
            controller.cancelScopedConsentPrompt(
                promptSeq = req.promptSeq,
                promptNonce = req.promptNonce,
                flowId = req.flowId,
                epoch = req.epoch,
                subscriptionId = req.subscriptionId,
                bindingVersion = req.bindingVersion,
                reasonCode = "CONTINUITY_CANCELLED",
                reasonZh = "单应用授权已在发起时取消",
                notifyListener = false,
            )
            return
        }

        val disclosure = WeChatUiGuidance.scopedConsentDisclosure()
        AgentRuntime.setWechatContactVerifyStatus(disclosure)
        emitReceipt(
            title = "主微信单应用核验",
            hint = "选主微信 · 每点取1帧 · 最多2分可取消",
            step = "consent",
            code = "",
            toastText = disclosure,
        )
        onLog("VFY", "scoped_consent_launch seq=${req.promptSeq}")
        if (synchronized(lock) { generation.get() != promptGen || awaitingPrompt?.promptSeq != req.promptSeq }) {
            return
        }
        try {
            launchScopedConsentActivity(req)
        } catch (_: RuntimeException) {
            val cleanedCurrent = synchronized(lock) {
                if (generation.get() == promptGen && awaitingPrompt?.promptSeq == req.promptSeq) {
                    awaitingPrompt = null
                    inScopedRound = false
                    generation.incrementAndGet()
                    true
                } else {
                    false
                }
            }
            controller.cancelScopedConsentPrompt(
                promptSeq = req.promptSeq,
                promptNonce = req.promptNonce,
                flowId = req.flowId,
                epoch = req.epoch,
                subscriptionId = req.subscriptionId,
                bindingVersion = req.bindingVersion,
                reasonCode = "OCR_CONSENT_CANCELLED",
                reasonZh = "未能打开单应用授权弹窗，请重试",
                notifyListener = false,
            )
            if (cleanedCurrent) {
                setMediaProjectionForeground(false, "未能打开单应用授权弹窗")
                emitCodeReceipt("blocked", "OCR_CONSENT_CANCELLED")
            }
        }
    }

    fun onScopedConsentResult(scope: CoroutineScope, handle: ScopedConsentClaimHandle) {
        val verdict = validateAndConsumeHandle(handle)
        if (verdict !is ConsentHandleVerdict.Accepted) {
            return
        }
        val genBefore = verdict.genBefore

        if (!handle.ok) {
            val code = handle.errorCode.ifBlank { "OCR_CONSENT_CANCELLED" }
            var staleSess: ScopedOcrCaptureSession? = null
            var oldJob: Job? = null
            val stillCurrent = synchronized(lock) {
                if (generation.get() != genBefore) {
                    false
                } else {
                    generation.incrementAndGet()
                    oldJob = pendingJob
                    pendingJob = null
                    inScopedRound = false
                    consentHandoffInProgress = false
                    activeRoundStepToken = 0L
                    staleSess = detachSessionLocked()
                    true
                }
            }
            if (!stillCurrent) {
                onLog("VFY", "scoped_consent_abort_superseded code=$code")
                return
            }
            oldJob?.cancel()
            staleSess?.close(code)
            setMediaProjectionForeground(false, "单应用授权未完成")
            onLog("VFY", "scoped_consent_aborted code=$code")
            emitCodeReceipt("blocked", code)
            return
        }

        if (generation.get() != genBefore) {
            return
        }
        val settings = settingsProvider()
        if (generation.get() != genBefore) {
            return
        }
        val bindingSnap = controller.captureBindingSnapshot(settings)
        val managedErr = controller.validateManagedPrimaryForContinuity(settings.deviceId)
        val meta = controller.engine.currentPendingVerificationFlowMeta(wallClockMs())
        val curEpoch = controller.engine.currentContactVerificationEpoch()
        if (generation.get() != genBefore) {
            return
        }
        if (managedErr != null || meta == null || meta.expired ||
            meta.flowId != handle.flowId || curEpoch != handle.epoch ||
            bindingSnap.cleanSubscriptionId != verdict.subscriptionId ||
            bindingSnap.validBindingVersion != verdict.bindingVersion
        ) {
            val code = managedErr?.first ?: "CONTACT_VERIFICATION_SUPERSEDED"
            val clearedCurrent = synchronized(lock) {
                if (generation.get() != genBefore) {
                    false
                } else {
                    generation.incrementAndGet()
                    inScopedRound = false
                    consentHandoffInProgress = false
                    activeRoundStepToken = 0L
                    true
                }
            }
            if (!clearedCurrent) {
                onLog("VFY", "scoped_consent_context_superseded code=$code")
                return
            }
            onLog("VFY", "scoped_consent_stale_context code=$code")
            setMediaProjectionForeground(false, "核验上下文已变更")
            emitCodeReceipt("blocked", code)
            return
        }

        if (generation.get() != genBefore) {
            return
        }
        val grant = controller.claimScopedConsentGrant(
            claimToken = handle.claimToken,
            expectedFlowId = handle.flowId,
            expectedEpoch = handle.epoch,
            expectedSubscriptionId = bindingSnap.cleanSubscriptionId,
            expectedBindingVersion = bindingSnap.validBindingVersion,
        )
        if (grant == null) {
            val clearedCurrent = synchronized(lock) {
                if (generation.get() != genBefore) {
                    false
                } else {
                    generation.incrementAndGet()
                    inScopedRound = false
                    consentHandoffInProgress = false
                    activeRoundStepToken = 0L
                    true
                }
            }
            if (!clearedCurrent) {
                return
            }
            onLog("VFY", "scoped_grant_claim_failed code=SCOPED_GRANT_INVALID")
            setMediaProjectionForeground(false, "单应用授权凭据无效")
            emitCodeReceipt("blocked", "SCOPED_GRANT_INVALID")
            return
        }

        val myStepToken = stepTokenSeq.incrementAndGet()
        var prevSess: ScopedOcrCaptureSession? = null
        var prevJob: Job? = null
        val gen = synchronized(lock) {
            if (generation.get() != genBefore) {
                -1L
            } else if (!activeStepToken.compareAndSet(0L, myStepToken)) {
                generation.incrementAndGet()
                inScopedRound = false
                consentHandoffInProgress = false
                activeRoundStepToken = 0L
                -1L
            } else {
                val nextGen = generation.incrementAndGet()
                prevJob = pendingJob
                pendingJob = null
                inScopedRound = true
                consentHandoffInProgress = true
                activeRoundStepToken = myStepToken
                prevSess = detachSessionLocked()
                nextGen
            }
        }
        if (gen < 0L) {
            onLog("VFY", "scoped_consent_cancelled_before_foreground")
            return
        }
        prevJob?.cancel()
        prevSess?.close("SESSION_SUPERSEDED")

        // Android 14+ requires FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION BEFORE getMediaProjection()
        setMediaProjectionForeground(true, "单应用共享已授权，返回主微信识别第1步...")
        if (abortHandoffIfSuperseded(gen, myStepToken)) {
            return
        }

        val sessionConfig = buildSessionConfig(grant)
        if (abortHandoffIfSuperseded(gen, myStepToken)) {
            return
        }

        val session = try {
            createCaptureSession(grant, sessionConfig)
        } catch (t: Throwable) {
            val code = classifySafeErrorCode(t)
            var newerActive = false
            val stillCurrent = synchronized(lock) {
                if (gen != generation.get()) {
                    newerActive = inScopedRound || consentHandoffInProgress || awaitingPrompt != null || activeSession != null
                    false
                } else {
                    generation.incrementAndGet()
                    inScopedRound = false
                    consentHandoffInProgress = false
                    if (activeRoundStepToken == myStepToken) {
                        activeRoundStepToken = 0L
                    }
                    true
                }
            }
            activeStepToken.compareAndSet(myStepToken, 0L)
            if (stillCurrent) {
                setMediaProjectionForeground(false, "单应用共享启动失败")
                onLog("VFY", "scoped_session_create_failed code=$code")
                emitCodeReceipt("blocked", code)
            } else if (!newerActive) {
                setMediaProjectionForeground(false, "核验已中止")
            }
            return
        }

        val projId = "proj_${grant.evidence.flowId}_${grant.evidence.promptSeq}"
        var newerRoundActive = false
        val published = synchronized(lock) {
            if (gen != generation.get()) {
                newerRoundActive = inScopedRound || consentHandoffInProgress || awaitingPrompt != null || activeSession != null
                if (activeRoundStepToken == myStepToken) {
                    activeRoundStepToken = 0L
                }
                false
            } else {
                activeSession = session
                activeProjectionSessionId = projId
                activeFlowId = grant.evidence.flowId
                activeEpoch = grant.evidence.epoch
                activeRoundStepToken = myStepToken
                consentHandoffInProgress = false
                true
            }
        }
        if (!published) {
            activeStepToken.compareAndSet(myStepToken, 0L)
            session.close("SESSION_SUPERSEDED")
            if (!newerRoundActive) {
                setMediaProjectionForeground(false, "核验已取消")
            }
            return
        }
        session.setOnSessionClosedListener { closedReason ->
            onUnderlyingSessionClosed(gen, session, closedReason)
        }
        if (abortHandoffIfSuperseded(gen, myStepToken)) {
            return
        }

        if (!tryBeginStepJobLaunch(gen, myStepToken, session)) {
            abortHandoffIfSuperseded(gen, myStepToken)
            return
        }
        val jobEntered = AtomicBoolean(false)
        val jobExited = AtomicBoolean(false)
        val job = try {
            scope.launch {
                var sessionRetained = false
                var foregroundHandled = false
                val selfJob = coroutineContext[Job]
                try {
                    jobEntered.set(true)
                    val returnSnap = awaitTransitionReturnToWeChat(gen, session)
                if (returnSnap == null || gen != generation.get()) {
                    foregroundHandled = true
                    return@launch
                }
                if (!returnSnap.a11yEnabled || !returnSnap.screenInteractive || !returnSnap.unlocked) {
                    val code = if (!returnSnap.a11yEnabled) "A11Y_DISABLED" else "SCREEN_LOCKED"
                    failCurrentRound(gen, myStepToken, session, code, notifyController = false)
                    foregroundHandled = true
                    return@launch
                }
                if (!returnSnap.precondition.ok ||
                    !WeChatInAppAccountDetector.isWeChatPackage(returnSnap.precondition.pkg) ||
                    returnSnap.precondition.windowId <= 0
                ) {
                    val code = returnSnap.precondition.errorCode.ifBlank { "WECHAT_SOURCE_UNKNOWN" }
                    failCurrentRound(gen, myStepToken, session, code, notifyController = false)
                    foregroundHandled = true
                    return@launch
                }
                val preWinId = returnSnap.precondition.windowId

                val blocks = session.captureAndRecognizeStep(
                    beforeCaptureCheck = { ensureRoundValidForStep(gen, expectedWinId = preWinId) },
                    afterCaptureCheck = { ensureRoundValidForStep(gen, expectedWinId = preWinId) },
                    overlayGate = overlayGateProvider(),
                    recheckMeId = true,
                )
                ensureActiveRoundState(gen, expectedWinId = preWinId)

                val postSnap = a11yProvider()
                if (!postSnap.a11yEnabled || !postSnap.screenInteractive || !postSnap.unlocked) {
                    val code = if (!postSnap.a11yEnabled) "A11Y_DISABLED" else "SCREEN_LOCKED"
                    failCurrentRound(gen, myStepToken, session, code, notifyController = false)
                    foregroundHandled = true
                    return@launch
                }
                if (!postSnap.precondition.ok ||
                    !WeChatInAppAccountDetector.isWeChatPackage(postSnap.precondition.pkg) ||
                    postSnap.precondition.windowId <= 0 ||
                    preWinId != postSnap.precondition.windowId
                ) {
                    val code = if (!postSnap.precondition.ok) {
                        postSnap.precondition.errorCode.ifBlank { "WECHAT_SOURCE_UNKNOWN" }
                    } else if (!WeChatInAppAccountDetector.isWeChatPackage(postSnap.precondition.pkg)) {
                        "NOT_IN_WECHAT"
                    } else {
                        "WINDOW_ID_CONTRADICTION"
                    }
                    failCurrentRound(gen, myStepToken, session, code, notifyController = false)
                    foregroundHandled = true
                    return@launch
                }

                val latestSettings = settingsProvider()
                val latestManagedErr = controller.validateManagedPrimaryForContinuity(latestSettings.deviceId)
                if (latestManagedErr != null) {
                    failCurrentRound(gen, myStepToken, session, latestManagedErr.first, notifyController = false)
                    foregroundHandled = true
                    return@launch
                }

                val signals = session.buildProjectionScopeSignals(projId)
                if (!isScopeSignalsHealthy(signals) || !session.isActive()) {
                    if (gen == generation.get()) {
                        failCurrentRound(gen, myStepToken, session, "PROJECTION_STOPPED_OR_CHANGED", notifyController = false)
                    }
                    foregroundHandled = true
                    return@launch
                }
                val validBeforeBegin = synchronized(lock) {
                    gen == generation.get() && activeSession === session && activeProjectionSessionId == projId
                }
                if (!validBeforeBegin) {
                    foregroundHandled = true
                    return@launch
                }

                val nowWall = wallClockMs()
                val beginRes = controller.beginContinuityContactVerification(
                    projectionSessionId = projId,
                    startedAtMs = nowWall,
                    ttlMs = ContinuitySessionConfig.DEFAULT_TTL_MS,
                    nowMs = nowWall,
                    deviceId = latestSettings.deviceId,
                    expectedFlowId = grant.evidence.flowId,
                    expectedEpoch = grant.evidence.epoch,
                )
                if (!beginRes.ok || beginRes.session == null) {
                    if (gen == generation.get()) {
                        failCurrentRound(
                            gen,
                            myStepToken,
                            session,
                            beginRes.errorCode.ifBlank { "INVALID_SESSION_CONFIG" },
                            notifyController = false,
                        )
                    }
                    foregroundHandled = true
                    return@launch
                }

                val validAfterBegin = synchronized(lock) {
                    gen == generation.get() && activeSession === session && activeProjectionSessionId == projId
                } && session.isActive() && session.hasPositiveScopeProof()
                if (!validAfterBegin) {
                    controller.cancelOrphanContinuityIfMatches(
                        projectionSessionId = projId,
                        flowId = grant.evidence.flowId,
                        epoch = grant.evidence.epoch,
                        reasonZh = "核验已中止，已清理未提交连续核验会话",
                    )
                    if (gen == generation.get()) {
                        failCurrentRound(gen, myStepToken, session, "PROJECTION_STOPPED_OR_CHANGED", notifyController = false)
                    }
                    foregroundHandled = true
                    return@launch
                }

                val env1 = buildContinuityEnvSnapshot(
                    nowWallMs = nowWall,
                    flowId = grant.evidence.flowId,
                    epoch = grant.evidence.epoch,
                    settings = latestSettings,
                    signals = signals,
                    a11y = postSnap,
                )
                val step1 = controller.stepContinuityContactVerification(
                    env = env1,
                    ocrBlocks = blocks,
                    nowMs = nowWall,
                    deviceId = latestSettings.deviceId,
                )
                onLog("VFY", "scoped_step1 ok=${step1.ok} stage=${step1.stage.name} code=${step1.errorCode}")
                if (!step1.ok && BuildConfig.DEBUG) {
                    runCatching {
                        buildScopedDiagLogLine(
                            eventName = "scoped_step1_diag",
                            attemptStage = ContinuityProofStage.NEED_PRIMARY_ME_TAB,
                            resultStage = step1.stage,
                            errorCode = step1.errorCode,
                            diagnosticDetail = step1.diagnosticDetail,
                        )?.let { onLog("VFY_DIAG", it) }
                    }
                }

                if (gen != generation.get()) {
                    if (!step1.verified) {
                        controller.cancelOrphanContinuityIfMatches(
                            projectionSessionId = projId,
                            flowId = grant.evidence.flowId,
                            epoch = grant.evidence.epoch,
                            reasonZh = "核验已中止，已清理过期连续核验会话",
                        )
                    }
                    foregroundHandled = true
                    return@launch
                }
                val receiptToEmit = if (step1.terminal) {
                    releaseSessionIfCurrent(gen, step1.errorCode.ifBlank { "SESSION_INVALIDATED" })
                    setMediaProjectionForeground(false, "核验已中止")
                    foregroundHandled = true
                    if (!step1.verified) {
                        val r = WeChatUiGuidance.continuityStageReceipt(step1.stage, step1.errorCode)
                        Triple(r, "blocked", step1.errorCode)
                    } else {
                        null
                    }
                } else {
                    sessionRetained = true
                    setMediaProjectionForeground(true, "单应用连续核验进行中")
                    foregroundHandled = true
                    val r = WeChatUiGuidance.continuityStageReceipt(step1.stage, step1.errorCode)
                    Triple(r, WeChatUiGuidance.continuityStageStepName(step1.stage), step1.errorCode)
                }
                synchronized(lock) {
                    if (pendingJob === selfJob) {
                        pendingJob = null
                    }
                    if (activeRoundStepToken == myStepToken) {
                        activeRoundStepToken = 0L
                    }
                }
                activeStepToken.compareAndSet(myStepToken, 0L)
                receiptToEmit?.let { (r, stepName, errCode) ->
                    emitReceipt(r.title, r.hint, stepName, errCode, r.message)
                }
            } catch (ce: CancellationException) {
                if (gen == generation.get()) {
                    failCurrentRound(gen, myStepToken, session, "CONTINUITY_CANCELLED", notifyController = false)
                    foregroundHandled = true
                } else {
                    session.close("SESSION_SUPERSEDED")
                }
                throw ce
            } catch (t: Throwable) {
                if (gen == generation.get()) {
                    val code = classifySafeErrorCode(t)
                    failCurrentRound(gen, myStepToken, session, code, notifyController = controller.engine.hasActiveContinuityVerification())
                    foregroundHandled = true
                } else {
                    session.close("SESSION_SUPERSEDED")
                }
            } finally {
                activeStepToken.compareAndSet(myStepToken, 0L)
                if (!sessionRetained && gen == generation.get()) {
                    releaseSessionIfCurrent(gen, "STEP1_NOT_RETAINED")
                    if (!foregroundHandled) {
                        setMediaProjectionForeground(false, "微信实时接待就绪")
                    }
                }
                synchronized(lock) {
                    jobExited.set(true)
                    if (pendingJob === selfJob) {
                        pendingJob = null
                    }
                    if (activeRoundStepToken == myStepToken) {
                        activeRoundStepToken = 0L
                    }
                }
            }
            }
        } catch (t: Throwable) {
            synchronized(lock) {
                if (stepJobLaunchingToken == myStepToken) {
                    stepJobLaunchingToken = 0L
                }
            }
            activeStepToken.compareAndSet(myStepToken, 0L)
            throw t
        }
        registerAndObserveStepJob(
            job = job,
            gen = gen,
            myStepToken = myStepToken,
            session = session,
            jobEntered = jobEntered,
            jobExited = jobExited,
            notifyControllerOnAbort = false,
        )
    }

    private fun tryBeginStepJobLaunch(
        gen: Long,
        myStepToken: Long,
        session: ScopedOcrCaptureSession,
    ): Boolean = synchronized(lock) {
        if (gen != generation.get() || activeSession !== session || activeRoundStepToken != myStepToken) {
            false
        } else {
            stepJobLaunchingToken = myStepToken
            true
        }
    }

    private fun registerAndObserveStepJob(
        job: Job,
        gen: Long,
        myStepToken: Long,
        session: ScopedOcrCaptureSession,
        jobEntered: AtomicBoolean,
        jobExited: AtomicBoolean,
        notifyControllerOnAbort: Boolean,
    ) {
        var shouldCancelJob = false
        synchronized(lock) {
            if (stepJobLaunchingToken == myStepToken) {
                stepJobLaunchingToken = 0L
            }
            if (gen == generation.get() && !jobExited.get() && !job.isCompleted) {
                pendingJob = job
            } else if (!job.isCompleted) {
                shouldCancelJob = true
            }
        }
        job.invokeOnCompletion { cause ->
            onStepJobCompleted(
                job = job,
                gen = gen,
                myStepToken = myStepToken,
                session = session,
                entered = jobEntered.get(),
                notifyControllerOnAbort = notifyControllerOnAbort,
                cause = cause,
            )
        }
        if (shouldCancelJob) {
            job.cancel()
        }
    }

    private fun onStepJobCompleted(
        job: Job,
        gen: Long,
        myStepToken: Long,
        session: ScopedOcrCaptureSession,
        entered: Boolean,
        notifyControllerOnAbort: Boolean,
        cause: Throwable?,
    ) {
        activeStepToken.compareAndSet(myStepToken, 0L)
        val shouldTerminateUnstartedRound = synchronized(lock) {
            if (stepJobLaunchingToken == myStepToken) {
                stepJobLaunchingToken = 0L
            }
            if (pendingJob === job) {
                pendingJob = null
            }
            !entered &&
                cause != null &&
                gen == generation.get() &&
                activeRoundStepToken == myStepToken &&
                activeSession === session &&
                inScopedRound
        }
        if (shouldTerminateUnstartedRound) {
            failCurrentRound(
                gen = gen,
                myStepToken = myStepToken,
                session = session,
                code = "CONTINUITY_CANCELLED",
                notifyController = notifyControllerOnAbort,
            )
        }
    }

    private fun abortHandoffIfSuperseded(expectedGen: Long, stepToken: Long): Boolean {
        var newerActive = false
        val superseded = synchronized(lock) {
            if (generation.get() == expectedGen) {
                false
            } else {
                newerActive = inScopedRound || consentHandoffInProgress || awaitingPrompt != null || activeSession != null
                if (activeRoundStepToken == stepToken) {
                    activeRoundStepToken = 0L
                }
                true
            }
        }
        if (!superseded) {
            return false
        }
        activeStepToken.compareAndSet(stepToken, 0L)
        if (!newerActive) {
            setMediaProjectionForeground(false, "核验已取消")
        }
        return true
    }

    private fun validateAndConsumeHandle(handle: ScopedConsentClaimHandle): ConsentHandleVerdict {
        val cleanFlow = handle.flowId.trim()
        val seq = handle.promptSeq
        val ep = handle.epoch
        val cleanToken = handle.claimToken.trim()
        if (seq <= 0L || cleanFlow.isEmpty() || ep < 0L) {
            return ConsentHandleVerdict.Ignore
        }
        if (handle.ok && cleanToken.isEmpty()) {
            return ConsentHandleVerdict.Ignore
        }

        // Strict single-use match against the active unconsumed awaitingPrompt requested by handleVerifyTap.
        // Never fall back to controller pending metadata when awaitingPrompt is absent, cancelled, or rebuilt.
        return synchronized(lock) {
            if (seq in consumedPromptSeqs) {
                return@synchronized ConsentHandleVerdict.Ignore
            }
            if (handle.ok && cleanToken in consumedClaimTokens) {
                return@synchronized ConsentHandleVerdict.Ignore
            }
            val expected = awaitingPrompt ?: return@synchronized ConsentHandleVerdict.Ignore
            if (expected.launchGen != generation.get() ||
                expected.promptSeq != seq ||
                expected.flowId != cleanFlow ||
                expected.epoch != ep ||
                activeSession != null ||
                consentHandoffInProgress
            ) {
                return@synchronized ConsentHandleVerdict.Ignore
            }
            awaitingPrompt = null
            if (handle.ok) {
                inScopedRound = true
                consentHandoffInProgress = true
            }
            recordConsumedHandleLocked(seq, if (handle.ok) cleanToken else "")
            ConsentHandleVerdict.Accepted(
                genBefore = generation.get(),
                subscriptionId = expected.subscriptionId,
                bindingVersion = expected.bindingVersion,
            )
        }
    }

    private fun recordConsumedHandleLocked(seq: Long, token: String) {
        consumedPromptSeqs.add(seq)
        while (consumedPromptSeqs.size > 64) {
            val oldest = consumedPromptSeqs.firstOrNull() ?: break
            consumedPromptSeqs.remove(oldest)
        }
        if (token.isNotEmpty()) {
            consumedClaimTokens.add(token)
            while (consumedClaimTokens.size > 64) {
                val oldest = consumedClaimTokens.firstOrNull() ?: break
                consumedClaimTokens.remove(oldest)
            }
        }
    }

    private fun launchManualStep(
        scope: CoroutineScope,
        session: ScopedOcrCaptureSession,
        currentStage: ContinuityProofStage,
    ) {
        val myStepToken = stepTokenSeq.incrementAndGet()
        if (!activeStepToken.compareAndSet(0L, myStepToken)) {
            emitReceipt("正在识字", "请等待本帧识别完成", "busy", "", null)
            return
        }
        var gen = -1L
        var projId = ""
        var expectedFlow = ""
        var expectedEpoch = -1L
        val validForStep = synchronized(lock) {
            if (!inScopedRound || activeSession !== session || !session.isActive()) {
                false
            } else {
                gen = generation.get()
                projId = activeProjectionSessionId
                expectedFlow = activeFlowId
                expectedEpoch = activeEpoch
                activeRoundStepToken = myStepToken
                stepJobLaunchingToken = myStepToken
                true
            }
        }
        if (!validForStep) {
            activeStepToken.compareAndSet(myStepToken, 0L)
            return
        }

        val jobEntered = AtomicBoolean(false)
        val jobExited = AtomicBoolean(false)
        val job = try {
            scope.launch {
                val selfJob = coroutineContext[Job]
                try {
                    jobEntered.set(true)
                    val preSnap = a11yProvider()
                if (!preSnap.a11yEnabled || !preSnap.screenInteractive || !preSnap.unlocked) {
                    val code = if (!preSnap.a11yEnabled) "A11Y_DISABLED" else "SCREEN_LOCKED"
                    failCurrentRound(gen, myStepToken, session, code, notifyController = true)
                    return@launch
                }
                val preWinId = preSnap.precondition.windowId
                if (!preSnap.precondition.ok ||
                    !WeChatInAppAccountDetector.isWeChatPackage(preSnap.precondition.pkg) ||
                    preWinId <= 0
                ) {
                    val preErrCode = preSnap.precondition.errorCode.ifBlank {
                        if (!WeChatInAppAccountDetector.isWeChatPackage(preSnap.precondition.pkg)) "NOT_IN_WECHAT" else "WINDOW_ID_REQUIRED"
                    }
                    failCurrentRound(gen, myStepToken, session, preErrCode, notifyController = true)
                    return@launch
                }

                val preSettings = settingsProvider()
                val preManagedErr = controller.validateManagedPrimaryForContinuity(preSettings.deviceId)
                if (preManagedErr != null) {
                    failCurrentRound(gen, myStepToken, session, preManagedErr.first, notifyController = true)
                    return@launch
                }

                val needHighQualityId =
                    currentStage == ContinuityProofStage.NEED_PRIMARY_ME_TAB ||
                        currentStage == ContinuityProofStage.NEED_CONTACT_PROFILE

                val blocks = session.captureAndRecognizeStep(
                    beforeCaptureCheck = { ensureRoundValidForStep(gen, expectedWinId = preWinId) },
                    afterCaptureCheck = { ensureRoundValidForStep(gen, expectedWinId = preWinId) },
                    overlayGate = overlayGateProvider(),
                    recheckMeId = needHighQualityId,
                )
                ensureActiveRoundState(gen, expectedWinId = preWinId)

                val postSnap = a11yProvider()
                if (!postSnap.a11yEnabled || !postSnap.screenInteractive || !postSnap.unlocked) {
                    val code = if (!postSnap.a11yEnabled) "A11Y_DISABLED" else "SCREEN_LOCKED"
                    failCurrentRound(gen, myStepToken, session, code, notifyController = true)
                    return@launch
                }
                if (!postSnap.precondition.ok ||
                    !WeChatInAppAccountDetector.isWeChatPackage(postSnap.precondition.pkg) ||
                    postSnap.precondition.windowId <= 0 ||
                    preWinId != postSnap.precondition.windowId
                ) {
                    val postErr = if (!postSnap.precondition.ok) {
                        postSnap.precondition.errorCode.ifBlank { "WECHAT_SOURCE_UNKNOWN" }
                    } else if (!WeChatInAppAccountDetector.isWeChatPackage(postSnap.precondition.pkg)) {
                        "NOT_IN_WECHAT"
                    } else {
                        "WINDOW_ID_CONTRADICTION"
                    }
                    failCurrentRound(gen, myStepToken, session, postErr, notifyController = true)
                    return@launch
                }

                val latestSettings = settingsProvider()
                val latestManagedErr = controller.validateManagedPrimaryForContinuity(latestSettings.deviceId)
                if (latestManagedErr != null) {
                    failCurrentRound(gen, myStepToken, session, latestManagedErr.first, notifyController = true)
                    return@launch
                }

                val signals = session.buildProjectionScopeSignals(projId)
                if (!isScopeSignalsHealthy(signals) || !session.isActive()) {
                    if (gen == generation.get()) {
                        failCurrentRound(gen, myStepToken, session, "PROJECTION_STOPPED_OR_CHANGED", notifyController = true)
                    }
                    return@launch
                }
                val validBeforeCommit = synchronized(lock) {
                    gen == generation.get() && activeSession === session && activeProjectionSessionId == projId
                }
                if (!validBeforeCommit) {
                    return@launch
                }

                val nowWall = wallClockMs()
                val env = buildContinuityEnvSnapshot(
                    nowWallMs = nowWall,
                    flowId = expectedFlow,
                    epoch = expectedEpoch,
                    settings = latestSettings,
                    signals = signals,
                    a11y = postSnap,
                )
                val stepRes = controller.stepContinuityContactVerification(
                    env = env,
                    ocrBlocks = blocks,
                    nowMs = nowWall,
                    deviceId = latestSettings.deviceId,
                )
                onLog("VFY", "scoped_manual_step ok=${stepRes.ok} stage=${stepRes.stage.name} code=${stepRes.errorCode} anchors=${stepRes.anchorCount}")
                if (!stepRes.ok && BuildConfig.DEBUG) {
                    runCatching {
                        buildScopedDiagLogLine(
                            eventName = "scoped_manual_step_diag",
                            attemptStage = currentStage,
                            resultStage = stepRes.stage,
                            errorCode = stepRes.errorCode,
                            diagnosticDetail = stepRes.diagnosticDetail,
                        )?.let { onLog("VFY_DIAG", it) }
                    }
                }

                if (stepRes.terminal && stepRes.verified) {
                    val toClose = synchronized(lock) {
                        inScopedRound = false
                        if (gen == generation.get()) {
                            generation.incrementAndGet()
                        }
                        if (activeRoundStepToken == myStepToken) {
                            activeRoundStepToken = 0L
                        }
                        if (activeSession === session) detachSessionLocked() else null
                    }
                    activeStepToken.compareAndSet(myStepToken, 0L)
                    toClose?.close("CONTINUITY_VERIFIED")
                    setMediaProjectionForeground(false, "已核联系人，等待服务端确认")
                    synchronized(lock) {
                        if (pendingJob === selfJob) {
                            pendingJob = null
                        }
                    }
                    return@launch
                }

                if (gen != generation.get()) {
                    controller.cancelOrphanContinuityIfMatches(
                        projectionSessionId = projId,
                        flowId = expectedFlow,
                        epoch = expectedEpoch,
                        reasonZh = "核验已中止，已清理过期连续核验会话",
                    )
                    return@launch
                }
                val receiptToEmit = if (stepRes.terminal) {
                    releaseSessionIfCurrent(gen, stepRes.errorCode.ifBlank { "CONTINUITY_TERMINATED" })
                    setMediaProjectionForeground(false, if (stepRes.verified) "已核联系人，等待服务端确认" else "核验已中止")
                    if (!stepRes.verified) {
                        val r = WeChatUiGuidance.continuityStageReceipt(stepRes.stage, stepRes.errorCode)
                        Triple(r, "blocked", stepRes.errorCode)
                    } else {
                        null
                    }
                } else {
                    val r = WeChatUiGuidance.continuityStageReceipt(stepRes.stage, stepRes.errorCode)
                    Triple(r, WeChatUiGuidance.continuityStageStepName(stepRes.stage), stepRes.errorCode)
                }
                synchronized(lock) {
                    if (pendingJob === selfJob) {
                        pendingJob = null
                    }
                    if (activeRoundStepToken == myStepToken) {
                        activeRoundStepToken = 0L
                    }
                }
                activeStepToken.compareAndSet(myStepToken, 0L)
                receiptToEmit?.let { (r, stepName, errCode) ->
                    emitReceipt(r.title, r.hint, stepName, errCode, r.message)
                }
            } catch (ce: CancellationException) {
                if (gen == generation.get()) {
                    failCurrentRound(gen, myStepToken, session, "CONTINUITY_CANCELLED", notifyController = true)
                }
                throw ce
            } catch (t: Throwable) {
                if (gen == generation.get()) {
                    val code = classifySafeErrorCode(t)
                    failCurrentRound(gen, myStepToken, session, code, notifyController = true)
                }
            } finally {
                activeStepToken.compareAndSet(myStepToken, 0L)
                synchronized(lock) {
                    jobExited.set(true)
                    if (pendingJob === selfJob) {
                        pendingJob = null
                    }
                    if (activeRoundStepToken == myStepToken) {
                        activeRoundStepToken = 0L
                    }
                }
            }
            }
        } catch (t: Throwable) {
            synchronized(lock) {
                if (stepJobLaunchingToken == myStepToken) {
                    stepJobLaunchingToken = 0L
                }
            }
            activeStepToken.compareAndSet(myStepToken, 0L)
            throw t
        }
        registerAndObserveStepJob(
            job = job,
            gen = gen,
            myStepToken = myStepToken,
            session = session,
            jobEntered = jobEntered,
            jobExited = jobExited,
            notifyControllerOnAbort = true,
        )
    }

    private fun onUnderlyingSessionClosed(
        expectedGen: Long,
        closedSession: ScopedOcrCaptureSession,
        reasonCode: String,
    ) {
        val cleanReason = reasonCode.ifBlank { "PROJECTION_STOPPED_OR_CHANGED" }
        var jobToCancel: Job? = null
        var expectedFlow = ""
        var expectedEpoch = -1L
        var snapStepToken = 0L
        var launchingSameToken = false
        synchronized(lock) {
            if (expectedGen != generation.get() || activeSession !== closedSession) {
                return
            }
            generation.incrementAndGet()
            inScopedRound = false
            consentHandoffInProgress = false
            expectedFlow = activeFlowId
            expectedEpoch = activeEpoch
            snapStepToken = activeRoundStepToken
            launchingSameToken = snapStepToken > 0L && stepJobLaunchingToken == snapStepToken
            activeRoundStepToken = 0L
            detachSessionLocked()
            jobToCancel = pendingJob
            pendingJob = null
        }
        if (jobToCancel == null && !launchingSameToken && snapStepToken > 0L) {
            activeStepToken.compareAndSet(snapStepToken, 0L)
        }
        jobToCancel?.cancel()

        val receipt = WeChatUiGuidance.verificationReceipt("blocked", cleanReason)
        val cancelled = controller.cancelContinuityOrSupersedeEpoch(
            expectedFlowId = expectedFlow,
            expectedEpoch = expectedEpoch,
            reasonCode = cleanReason,
            reasonZh = "${receipt.title}：${receipt.hint}",
            clearPendingFlow = false,
            notifyListener = true,
            cancelOnlyIfMatchesFlow = true,
        )
        if (cancelled == null) {
            AgentRuntime.setWechatContactVerifyStatus("${receipt.title}：${receipt.hint}")
        }
        setMediaProjectionForeground(false, "核验共享已停止")
        onLog("VFY", "scoped_backend_closed code=$cleanReason")
        emitReceipt(receipt.title, receipt.hint, "blocked", cleanReason, receipt.message)
    }

    private suspend fun awaitTransitionReturnToWeChat(
        gen: Long,
        session: ScopedOcrCaptureSession,
    ): ScopedA11yVerifySnapshot? {
        val startMono = monotonicMs()
        var cleanStableSinceMono = -1L
        var lastSnapshot: ScopedA11yVerifySnapshot? = null

        while (true) {
            coroutineContext.ensureActive()
            if (gen != generation.get() || !session.isActive()) {
                return null
            }
            val nowMono = monotonicMs()
            if (nowMono < startMono || (nowMono - startMono) > transitionWaitTimeoutMs) {
                failCurrentRound(gen, 0L, session, "WECHAT_RETURN_TIMEOUT", notifyController = false)
                return null
            }
            val snap = a11yProvider()
            if (!snap.a11yEnabled || !snap.screenInteractive || !snap.unlocked) {
                val code = if (!snap.a11yEnabled) "A11Y_DISABLED" else "SCREEN_LOCKED"
                failCurrentRound(gen, 0L, session, code, notifyController = false)
                return null
            }
            val pre = snap.precondition
            if (pre.errorCode == "CLONE_WINDOW_FORBIDDEN") {
                failCurrentRound(gen, 0L, session, "CLONE_WINDOW_FORBIDDEN", notifyController = false)
                return null
            }
            val settings = settingsProvider()
            if (controller.validateManagedPrimaryForContinuity(settings.deviceId) != null) {
                failCurrentRound(gen, 0L, session, "BINDING_VERSION_CHANGED", notifyController = false)
                return null
            }
            val singleWin = pre.visibleWindows.singleOrNull()
            val readyWeChat = pre.ok &&
                WeChatInAppAccountDetector.isWeChatPackage(pre.pkg) &&
                pre.windowId > 0 &&
                (singleWin == null || (singleWin.rootReadable && WeChatInAppAccountDetector.isWeChatPackage(singleWin.pkg) && (singleWin.windowId <= 0 || singleWin.windowId == pre.windowId)))
            if (readyWeChat) {
                val prevId = lastSnapshot?.precondition?.windowId ?: -1
                if (cleanStableSinceMono < 0L || (prevId > 0 && prevId != pre.windowId)) {
                    cleanStableSinceMono = nowMono
                }
                lastSnapshot = snap
                if ((nowMono - cleanStableSinceMono) >= transitionSettleMs) {
                    return snap
                }
            } else {
                cleanStableSinceMono = -1L
                lastSnapshot = null
            }
            sleepMs(transitionPollMs)
        }
    }

    private fun ensureRoundValidForStep(gen: Long, expectedWinId: Int) {
        if (gen != generation.get()) {
            throw LocalScreenOcrCapture.OcrCaptureException("CONTACT_VERIFICATION_SUPERSEDED", "核验轮次已更新")
        }
        val snap = a11yProvider()
        if (!snap.a11yEnabled) {
            throw LocalScreenOcrCapture.OcrCaptureException("A11Y_DISABLED", "无障碍服务已断开")
        }
        if (!snap.screenInteractive || !snap.unlocked) {
            throw LocalScreenOcrCapture.OcrCaptureException("SCREEN_LOCKED", "屏幕已锁定或熄屏")
        }
        val pre = snap.precondition
        if (!pre.ok || !WeChatInAppAccountDetector.isWeChatPackage(pre.pkg) || pre.windowId <= 0) {
            val c = pre.errorCode.ifBlank {
                if (!WeChatInAppAccountDetector.isWeChatPackage(pre.pkg)) "NOT_IN_WECHAT" else "WECHAT_SOURCE_UNKNOWN"
            }
            throw LocalScreenOcrCapture.OcrCaptureException(c, pre.reasonZh.ifBlank { "微信窗口异常" })
        }
        if (expectedWinId > 0 && pre.windowId != expectedWinId) {
            throw LocalScreenOcrCapture.OcrCaptureException("WINDOW_ID_CONTRADICTION", "采集中窗口已变化")
        }
        val settings = settingsProvider()
        controller.validateManagedPrimaryForContinuity(settings.deviceId)?.let { (c, r) ->
            throw LocalScreenOcrCapture.OcrCaptureException(c, r)
        }
    }

    private fun ensureActiveRoundState(gen: Long, expectedWinId: Int) {
        ensureRoundValidForStep(gen, expectedWinId)
        val sess = synchronized(lock) { activeSession }
        if (sess == null || !sess.isActive()) {
            throw LocalScreenOcrCapture.OcrCaptureException("PROJECTION_STOPPED_OR_CHANGED", "单应用共享已停止")
        }
    }

    private fun isScopeSignalsHealthy(signals: ProjectionScopeSignals): Boolean =
        signals.projectionActive &&
            !signals.projectionStopped &&
            !signals.targetDisappearedObserved &&
            !signals.unexpectedResizeObserved &&
            signals.continuousSurfaceVisibilityConfirmed

    private fun buildContinuityEnvSnapshot(
        nowWallMs: Long,
        flowId: String,
        epoch: Long,
        settings: AgentSettings,
        signals: com.touchlink.android.wechat.ProjectionScopeSignals,
        a11y: ScopedA11yVerifySnapshot,
    ): ContinuityEnvironmentSnapshot {
        val pre = a11y.precondition
        // A11y cannot reliably inspect taskId or OS UserHandle; report -1 / null and real pkg without WeChat fallback.
        return ContinuityEnvironmentSnapshot(
            nowMs = nowWallMs,
            flowId = flowId,
            role = ContactVerificationRole.CUSTOMER,
            epoch = epoch,
            bindingSnapshot = controller.captureBindingSnapshot(settings),
            scopeSignals = signals,
            screenInteractive = a11y.screenInteractive,
            deviceLocked = !a11y.unlocked,
            observedPkg = pre.pkg.trim(),
            observedActivity = pre.observedActivity,
            reportedWindowId = pre.windowId,
            taskId = -1,
            osWindowUserMatchPrimary = pre.osWindowUserMatchPrimary,
            windowTitle = pre.windowTitle,
            visibleWindows = pre.visibleWindows,
            dualAppChooserActive = false,
            verifiedNotificationPairingCode = "",
        )
    }

    private fun failCurrentRound(
        gen: Long,
        myStepToken: Long,
        session: ScopedOcrCaptureSession,
        code: String,
        notifyController: Boolean,
    ) {
        val cleanCode = code.ifBlank { "OCR_RECOGNITION_FAILED" }
        var snapFlow = ""
        var snapEpoch = -1L
        val wasCurrent = synchronized(lock) {
            if (gen != generation.get()) {
                false
            } else {
                generation.incrementAndGet()
                inScopedRound = false
                consentHandoffInProgress = false
                if (myStepToken > 0L && activeRoundStepToken == myStepToken) {
                    activeRoundStepToken = 0L
                }
                snapFlow = activeFlowId
                snapEpoch = activeEpoch
                if (activeSession === session) {
                    detachSessionLocked()
                }
                true
            }
        }
        if (myStepToken > 0L) {
            activeStepToken.compareAndSet(myStepToken, 0L)
        }
        session.close(cleanCode)
        if (!wasCurrent) return

        val receipt = WeChatUiGuidance.verificationReceipt("blocked", cleanCode)
        val cancelled = if (notifyController) {
            controller.cancelContinuityOrSupersedeEpoch(
                expectedFlowId = snapFlow,
                expectedEpoch = snapEpoch,
                reasonCode = cleanCode,
                reasonZh = "${receipt.title}：${receipt.hint}",
                clearPendingFlow = false,
                notifyListener = true,
                cancelOnlyIfMatchesFlow = snapFlow.isNotBlank(),
            )
        } else {
            controller.supersedeUnstartedContinuityEpoch(
                expectedFlowId = snapFlow,
                expectedEpoch = snapEpoch,
            )
            null
        }
        if (cancelled == null) {
            AgentRuntime.setWechatContactVerifyStatus("${receipt.title}：${receipt.hint}")
        }
        setMediaProjectionForeground(false, "核验已中止")
        onLog("VFY", "scoped_round_failed code=$cleanCode")
        emitReceipt(receipt.title, receipt.hint, "blocked", cleanCode, receipt.message)
    }

    private fun releaseSessionIfCurrent(gen: Long, closeReason: String) {
        val toClose = synchronized(lock) {
            if (gen != generation.get()) null
            else {
                inScopedRound = false
                activeRoundStepToken = 0L
                detachSessionLocked()
            }
        }
        toClose?.close(closeReason)
    }

    private fun detachSessionLocked(): ScopedOcrCaptureSession? {
        val prev = activeSession
        activeSession = null
        activeProjectionSessionId = ""
        activeFlowId = ""
        activeEpoch = -1L
        return prev
    }

    fun onControllerInvalidated(code: String, reasonZh: String) {
        val cleanCode = code.ifBlank { "WECHAT_CONFIG_CHANGED" }
        val (snapAwaiting, snapSession, snapFlow, snapEpoch) = synchronized(lock) {
            Tuple4(awaitingPrompt, activeSession, activeFlowId, activeEpoch)
        }
        val managedHealthy = controller.validateManagedPrimaryForContinuity(settingsProvider().deviceId) == null
        if (snapAwaiting != null && managedHealthy && controller.scopedConsentManager.hasAnyPendingPrompt()) {
            return
        }
        if (snapSession != null) {
            val curInfo = controller.engine.currentContinuityVerificationSessionInfo()
            if (curInfo != null &&
                curInfo.flowId == snapFlow &&
                curInfo.epoch == snapEpoch &&
                (cleanCode != "MANAGED_PROFILE_REQUIRED" || managedHealthy)
            ) {
                return
            }
        }

        var toClose: ScopedOcrCaptureSession? = null
        var jobToCancel: Job? = null
        var hadLocalActive = false
        var snapStepToken = 0L
        var launchingSameToken = false
        synchronized(lock) {
            hadLocalActive = inScopedRound || consentHandoffInProgress || awaitingPrompt != null || activeSession != null
            generation.incrementAndGet()
            inScopedRound = false
            consentHandoffInProgress = false
            awaitingPrompt = null
            snapStepToken = activeRoundStepToken
            launchingSameToken = snapStepToken > 0L && stepJobLaunchingToken == snapStepToken
            activeRoundStepToken = 0L
            toClose = detachSessionLocked()
            jobToCancel = pendingJob
            pendingJob = null
        }
        jobToCancel?.cancel()
        toClose?.close(cleanCode)
        val hasEngineContinuity = controller.engine.hasActiveContinuityVerification()
        val hadActive = hadLocalActive || hasEngineContinuity || controller.scopedConsentManager.hasAnyPendingPrompt()
        if (hadActive) {
            if (jobToCancel == null && !launchingSameToken && snapStepToken > 0L) {
                activeStepToken.compareAndSet(snapStepToken, 0L)
            }
            if (hasEngineContinuity) {
                controller.cancelContinuityContactVerification(
                    reasonCode = cleanCode,
                    reasonZh = WeChatPrivacySanitizer.redactStrictWeChatMessage(reasonZh),
                    clearPendingFlow = false,
                    notifyListener = false,
                )
            }
            setMediaProjectionForeground(false, "核验已中止")
            onLog("VFY", "scoped_controller_invalidated code=$cleanCode")
            emitCodeReceipt("blocked", cleanCode)
        }
    }

    private data class Tuple4<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    fun cancelOrInvalidate(
        reasonCode: String = "CONTINUITY_CANCELLED",
        reasonZh: String = "已取消单应用连续核验，可重新点核验",
        clearPendingFlow: Boolean = false,
        notifyListener: Boolean = true,
        emitUi: Boolean = true,
    ) {
        val hadControllerState = controller.scopedConsentManager.hasAnyPendingPrompt() ||
            controller.engine.hasActiveContinuityVerification()
        var toClose: ScopedOcrCaptureSession? = null
        var jobToCancel: Job? = null
        var hadLocalActive = false
        var snapStepToken = 0L
        var launchingSameToken = false
        var snapFlow = ""
        var snapEpoch = -1L
        synchronized(lock) {
            hadLocalActive = inScopedRound || consentHandoffInProgress || awaitingPrompt != null || activeSession != null
            generation.incrementAndGet()
            inScopedRound = false
            consentHandoffInProgress = false
            awaitingPrompt = null
            snapStepToken = activeRoundStepToken
            launchingSameToken = snapStepToken > 0L && stepJobLaunchingToken == snapStepToken
            activeRoundStepToken = 0L
            snapFlow = activeFlowId
            snapEpoch = activeEpoch
            toClose = detachSessionLocked()
            jobToCancel = pendingJob
            pendingJob = null
        }
        val hadActive = hadLocalActive || hadControllerState
        jobToCancel?.cancel()
        toClose?.close(reasonCode)
        if (jobToCancel == null && !launchingSameToken && snapStepToken > 0L) {
            activeStepToken.compareAndSet(snapStepToken, 0L)
        }
        controller.cancelScopedConsentPrompt(
            reasonCode = reasonCode,
            reasonZh = reasonZh,
            notifyListener = false,
        )
        controller.cancelContinuityOrSupersedeEpoch(
            expectedFlowId = snapFlow,
            expectedEpoch = snapEpoch,
            reasonCode = reasonCode,
            reasonZh = reasonZh,
            clearPendingFlow = clearPendingFlow,
            notifyListener = notifyListener,
            cancelOnlyIfMatchesFlow = false,
        )
        if (hadActive) {
            setMediaProjectionForeground(false, "已取消客户核验")
            onLog("VFY", "scoped_cancelled code=$reasonCode")
            if (emitUi) {
                emitCodeReceipt("blocked", reasonCode)
            }
        }
    }

    fun shutdown() {
        cancelOrInvalidate(
            reasonCode = "SERVICE_DESTROYED",
            reasonZh = "服务已停止，核验会话已释放",
            clearPendingFlow = false,
            notifyListener = false,
            emitUi = false,
        )
    }

    private fun emitCodeReceipt(step: String, code: String) {
        val receipt = WeChatUiGuidance.verificationReceipt(step, code)
        emitReceipt(receipt.title, receipt.hint, step, code, receipt.message)
    }

    private fun emitReceipt(
        title: String,
        hint: String,
        step: String,
        code: String,
        toastText: String?,
    ) {
        val safeTitle = WeChatPrivacySanitizer.redactStrictWeChatMessage(title)
        val safeHint = WeChatPrivacySanitizer.redactStrictWeChatMessage(hint)
        val safeToast = toastText?.let { WeChatPrivacySanitizer.redactStrictWeChatMessage(it) }
        onUiReceipt(safeTitle, safeHint, step, code, safeToast)
    }

    private fun classifySafeErrorCode(t: Throwable): String {
        if (t is LocalScreenOcrCapture.OcrCaptureException && t.errorCode.isNotBlank()) {
            return t.errorCode
        }
        val raw = t.message.orEmpty().trim()
        val idx = raw.indexOf(':')
        if (idx in 1..40) {
            val code = raw.substring(0, idx).trim()
            if (SAFE_ERROR_CODE_REGEX.matches(code)) {
                return code
            }
        }
        return "OCR_RECOGNITION_FAILED"
    }

    companion object {
        private const val DEFAULT_TRANSITION_WAIT_TIMEOUT_MS = 2_500L
        private const val DEFAULT_TRANSITION_SETTLE_MS = 380L
        private const val DEFAULT_TRANSITION_POLL_MS = 60L
        private val SAFE_ERROR_CODE_REGEX = Regex("^[A-Z0-9_]{3,40}$")
        private val SAFE_DIAG_DETAIL_REGEX = Regex("^[a-z0-9_]+=[A-Za-z0-9_]+(?:\\s+[a-z0-9_]+=[A-Za-z0-9_]+)*$")

        internal enum class ScopedDiagEvent {
            SCOPED_STEP1_DIAG,
            SCOPED_MANUAL_STEP_DIAG,
        }

        internal enum class GuardStepDiagCode {
            CONTACT_SESSION_EXPIRED,
            CONTINUITY_NOT_STARTED,
            CONTINUITY_SESSION_SUPERSEDED,
            CONTACT_VERIFICATION_SUPERSEDED,
            MANAGED_PROFILE_REQUIRED,
            WECHAT_ACCOUNT_CHANGED,
            BINDING_VERSION_CHANGED,
            IN_APP_ACCOUNT_SWITCHED,
            IN_APP_ACCOUNT_SWITCH_UI,
            CLONE_WINDOW_FORBIDDEN,
            DUAL_APP_CHOOSER_ACTIVE,
            DEVICE_MISMATCH,
            WECHAT_ACCOUNT_MISMATCH,
            NOT_ME_TAB_SCREEN,
            NOT_IN_PRIVATE_CHAT,
            CHAT_ANCHOR_INSUFFICIENT,
            CHAT_MESSAGE_ANCHOR_MISMATCH,
            NOT_SINGLE_CHAT_INFO,
            NOT_CONTACT_PROFILE_PAGE,
            CONTACT_WECHAT_ID_INCOMPLETE,
            CONTACT_WECHAT_ID_LABEL_MISSING,
            CONTACT_WECHAT_ID_UNOBSERVABLE,
            OCR_TEXT_EMPTY,
            OCR_LOW_CONFIDENCE,
            OCR_ME_TAB_NOT_FOUND,
            GROUP_CHAT_FORBIDDEN,
            DIAGNOSTIC_ERROR,
            OTHER_STEP_FAILURE,
        }

        private fun mapGuardStepDiagCode(rawCode: String): GuardStepDiagCode = when (rawCode.trim()) {
            "CONTACT_SESSION_EXPIRED" -> GuardStepDiagCode.CONTACT_SESSION_EXPIRED
            "CONTINUITY_NOT_STARTED" -> GuardStepDiagCode.CONTINUITY_NOT_STARTED
            "CONTINUITY_SESSION_SUPERSEDED" -> GuardStepDiagCode.CONTINUITY_SESSION_SUPERSEDED
            "CONTACT_VERIFICATION_SUPERSEDED" -> GuardStepDiagCode.CONTACT_VERIFICATION_SUPERSEDED
            "MANAGED_PROFILE_REQUIRED" -> GuardStepDiagCode.MANAGED_PROFILE_REQUIRED
            "WECHAT_ACCOUNT_CHANGED" -> GuardStepDiagCode.WECHAT_ACCOUNT_CHANGED
            "BINDING_VERSION_CHANGED" -> GuardStepDiagCode.BINDING_VERSION_CHANGED
            "IN_APP_ACCOUNT_SWITCHED" -> GuardStepDiagCode.IN_APP_ACCOUNT_SWITCHED
            "IN_APP_ACCOUNT_SWITCH_UI" -> GuardStepDiagCode.IN_APP_ACCOUNT_SWITCH_UI
            "CLONE_WINDOW_FORBIDDEN" -> GuardStepDiagCode.CLONE_WINDOW_FORBIDDEN
            "DUAL_APP_CHOOSER_ACTIVE" -> GuardStepDiagCode.DUAL_APP_CHOOSER_ACTIVE
            "DEVICE_MISMATCH" -> GuardStepDiagCode.DEVICE_MISMATCH
            "WECHAT_ACCOUNT_MISMATCH" -> GuardStepDiagCode.WECHAT_ACCOUNT_MISMATCH
            "NOT_ME_TAB_SCREEN" -> GuardStepDiagCode.NOT_ME_TAB_SCREEN
            "NOT_IN_PRIVATE_CHAT" -> GuardStepDiagCode.NOT_IN_PRIVATE_CHAT
            "CHAT_ANCHOR_INSUFFICIENT" -> GuardStepDiagCode.CHAT_ANCHOR_INSUFFICIENT
            "CHAT_MESSAGE_ANCHOR_MISMATCH" -> GuardStepDiagCode.CHAT_MESSAGE_ANCHOR_MISMATCH
            "NOT_SINGLE_CHAT_INFO" -> GuardStepDiagCode.NOT_SINGLE_CHAT_INFO
            "NOT_CONTACT_PROFILE_PAGE" -> GuardStepDiagCode.NOT_CONTACT_PROFILE_PAGE
            "CONTACT_WECHAT_ID_INCOMPLETE" -> GuardStepDiagCode.CONTACT_WECHAT_ID_INCOMPLETE
            "CONTACT_WECHAT_ID_LABEL_MISSING" -> GuardStepDiagCode.CONTACT_WECHAT_ID_LABEL_MISSING
            "CONTACT_WECHAT_ID_UNOBSERVABLE" -> GuardStepDiagCode.CONTACT_WECHAT_ID_UNOBSERVABLE
            "OCR_TEXT_EMPTY" -> GuardStepDiagCode.OCR_TEXT_EMPTY
            "OCR_LOW_CONFIDENCE" -> GuardStepDiagCode.OCR_LOW_CONFIDENCE
            "OCR_ME_TAB_NOT_FOUND" -> GuardStepDiagCode.OCR_ME_TAB_NOT_FOUND
            "GROUP_CHAT_FORBIDDEN" -> GuardStepDiagCode.GROUP_CHAT_FORBIDDEN
            else -> GuardStepDiagCode.OTHER_STEP_FAILURE
        }

        private fun isAllowedDiagPair(key: String, value: String): Boolean = when (key) {
            "env_detail" -> value in setOf(
                "SESSION_INVALIDATED", "SESSION_EXPIRED", "TIMESTAMP_REGRESSION",
                "SESSION_CONTEXT_MISMATCH", "PROJECTION_STOPPED_OR_CHANGED",
                "MULTI_WINDOW_OR_RESIZE_FORBIDDEN", "SHARED_TASK_NOT_VISIBLE",
                "SINGLE_APP_SCOPE_UNCONFIRMED", "SCREEN_LOCKED", "TASK_ID_MISMATCH",
                "CLONE_OR_CHOOSER_FORBIDDEN", "NON_WECHAT_FOREGROUND",
                "OBSERVED_ACTIVITY_REQUIRED", "VISIBLE_WINDOW_REQUIRED",
                "OVERLAY_DIALOG_FORBIDDEN", "MULTIPLE_OR_OVERLAY_WINDOWS_FORBIDDEN",
                "WINDOW_ID_REQUIRED", "WINDOW_ID_CONTRADICTION",
                "WINDOW_NOT_ACTIVE_OR_FOCUSED", "ACTIVITY_EMPTY",
                "ACTIVITY_GROUP_OR_ROOM", "ACTIVITY_SEARCH_OR_LIST",
                "ACTIVITY_MISMATCH", "ENV_CHECK_FAILED",
            )
            "context_detail" -> value in setOf(
                "IN_APP_ACCOUNT_SWITCH_UI", "DUAL_APP_CHOOSER_ACTIVE", "CONTEXT_BLOCKED",
            )
            "me_cause" -> com.touchlink.android.wechat.WeChatChatBackfillVerifier.MeTabFailureCause.entries.any { it.name == value }
            "bubble_zone" -> com.touchlink.android.wechat.WeChatChatBackfillVerifier.MeTabBubbleZone.entries.any { it.name == value }
            "bubble_class" -> com.touchlink.android.wechat.WeChatChatBackfillVerifier.MeTabBubbleCategory.entries.any { it.name == value }
            "landmarks" -> com.touchlink.android.wechat.WeChatChatBackfillVerifier.MeTabLandmarkState.entries.any { it.name == value }
            "recheck" -> com.touchlink.android.wechat.WeChatChatBackfillVerifier.MeTabRecheckState.entries.any { it.name == value }
            "me_layout" -> com.touchlink.android.wechat.WeChatChatBackfillVerifier.MeTabLayoutFailureDetail.entries.any { it.name == value }
            "second_pass" -> com.touchlink.android.wechat.WeChatChatBackfillVerifier.OcrSecondPassDiagState.entries.any { it.name == value }
            "menu_recheck" -> com.touchlink.android.wechat.WeChatChatBackfillVerifier.MeMenuRegionRecheckState.entries.any { it.name == value }
            "non_me_source" -> com.touchlink.android.wechat.WeChatChatBackfillVerifier.MeNonMeContextSource.entries.any { it.name == value }
            "chat_detail" -> com.touchlink.android.wechat.WeChatChatBackfillVerifier.PrivateChatFailureDetail.entries.any { it.name == value }
            "info_detail" -> com.touchlink.android.wechat.WeChatChatBackfillVerifier.ChatInfoFailureDetail.entries.any { it.name == value }
            "profile_detail" -> com.touchlink.android.wechat.WeChatChatBackfillVerifier.ContactProfileFailureDetail.entries.any { it.name == value }
            "input_chrome", "bubbles", "ambiguous_side", "low_conf",
            "raw_info_landmarks", "has_wxid_label", "wxid_format_incomplete", "wxid_low_conf" ->
                value == "true" || value == "false"
            else -> false
        }

        internal fun buildScopedDiagLogLine(
            debugBuild: Boolean = BuildConfig.DEBUG,
            eventName: String,
            attemptStage: ContinuityProofStage,
            resultStage: ContinuityProofStage,
            errorCode: String,
            diagnosticDetail: String,
        ): String? {
            if (!debugBuild) return null
            return runCatching {
                val cleanEvent = if (eventName == "scoped_step1_diag") "scoped_step1_diag" else "scoped_manual_step_diag"
                val closedCode = mapGuardStepDiagCode(errorCode)
                val trimmed = diagnosticDetail.trim()
                val isValidClosedDetail = trimmed.isNotEmpty() && trimmed.split(Regex("\\s+")).all { token ->
                    val eq = token.indexOf('=')
                    eq > 0 && eq < token.lastIndex && isAllowedDiagPair(token.substring(0, eq), token.substring(eq + 1))
                }
                val safeDetail = if (isValidClosedDetail) trimmed else "guard_detail=${closedCode.name}"
                "$cleanEvent attempt=${attemptStage.name} result_stage=${resultStage.name} code=${closedCode.name} $safeDetail"
            }.getOrElse {
                "scoped_manual_step_diag attempt=${attemptStage.name} result_stage=${resultStage.name} code=${GuardStepDiagCode.DIAGNOSTIC_ERROR.name}"
            }
        }
    }
}
