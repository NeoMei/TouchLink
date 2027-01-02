package com.touchlink.android.agent

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.touchlink.android.MainActivity
import com.touchlink.android.wechat.DispatchJournal
import com.touchlink.android.wechat.OwnerObserver
import com.touchlink.android.wechat.OwnerObservation
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.capture.ScreenCaptureManager
import com.touchlink.android.data.SettingsStore
import com.touchlink.android.exec.A11yExecutor
import com.touchlink.android.exec.BatchRunner
import com.touchlink.android.exec.Esp32Executor
import com.touchlink.android.exec.ExecPolicy
import com.touchlink.android.exec.HumanizeMode
import com.touchlink.android.exec.Humanizer
import com.touchlink.android.exec.HybridActionRouter
import com.touchlink.android.exec.IntentExecutor
import com.touchlink.android.exec.ObservationCollector
import com.touchlink.android.llm.VisionLlmClient
import com.touchlink.android.model.BleConnState
import com.touchlink.android.model.WsConnState
import com.touchlink.android.net.RpcDispatcher
import com.touchlink.android.net.ServerWsClient
import com.touchlink.android.overlay.FloatingBallController
import com.touchlink.android.overlay.FloatingOverlayCoordinator
import com.touchlink.android.overlay.FloatingOverlayRenderState
import com.touchlink.android.wechat.ContactVerificationResult
import com.touchlink.android.wechat.ContactVerificationRole
import com.touchlink.android.wechat.ContinuitySessionConfig
import com.touchlink.android.wechat.DefaultPrepareHostBridge
import com.touchlink.android.wechat.LiveReceptionFlushCoordinator
import com.touchlink.android.wechat.LiveReceptionStatus
import com.touchlink.android.wechat.OcrLineBlock
import com.touchlink.android.wechat.ScopedOcrCaptureConfig
import com.touchlink.android.wechat.ScopedOcrCaptureSession
import com.touchlink.android.wechat.UnreadReconcileDiagKind
import com.touchlink.android.wechat.WeChatPrivateChatPreparer
import com.touchlink.android.wechat.LocalScreenOcrCapture
import com.touchlink.android.wechat.OneShotOcrConsentActivity
import com.touchlink.android.wechat.VerificationReceipt
import com.touchlink.android.wechat.WeChatChatBackfillVerifier
import com.touchlink.android.wechat.WeChatContactVerifyTargetHelper
import com.touchlink.android.wechat.VerifiedOperatorCommand
import com.touchlink.android.wechat.WeChatEsp32PinyinDraftController
import com.touchlink.android.wechat.WeChatGuardEngine
import com.touchlink.android.wechat.AttachmentStore
import com.touchlink.android.wechat.WeChatAttachmentSender
import com.touchlink.android.wechat.WeChatVerifiedSendOcr
import com.touchlink.android.wechat.WeChatInAppAccountDetector
import com.touchlink.android.wechat.WeChatIsolationController
import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer
import com.touchlink.android.wechat.WeChatListUnreadEvidenceCoordinator
import com.touchlink.android.wechat.WeChatNotificationListenerService
import com.touchlink.android.wechat.WeChatNotificationSignal
import com.touchlink.android.wechat.WeChatOcrChatNavigator
import com.touchlink.android.wechat.WeChatPrivacySanitizer
import com.touchlink.android.wechat.WeChatUiGuidance
import com.touchlink.android.wechat.WECHAT_PACKAGE
import android.provider.Settings
import com.touchlink.android.wechat.PatrolMediaDedup
import com.touchlink.android.wechat.PatrolRecovery
import com.touchlink.android.wechat.PrimaryWeChatLaunch
import com.touchlink.android.wechat.InPlaceReply
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import kotlin.coroutines.resume

class AgentForegroundService : Service() {
    companion object {
        // Remote multi-tenant Server mode
        internal const val ACTION_RESUME_AFTER_BOOT = "com.touchlink.android.RESUME_AFTER_BOOT"
        const val ACTION_START_REMOTE = "com.touchlink.android.ACTION_START_REMOTE"
        const val ACTION_TEST_A11Y_IME_INPUT = "com.touchlink.android.ACTION_TEST_A11Y_IME_INPUT"
        const val ACTION_DIAG_OCR_STATE = "com.touchlink.android.ACTION_DIAG_OCR_STATE"
        const val ACTION_TEST_OCR_SEND_DRYRUN = "com.touchlink.android.ACTION_TEST_OCR_SEND_DRYRUN"
        const val ACTION_STOP_REMOTE = "com.touchlink.android.ACTION_STOP_REMOTE"
        const val ACTION_ATTACH_PROJECTION = "com.touchlink.android.ACTION_ATTACH_PROJECTION"
        const val ACTION_SELF_TEST = "com.touchlink.android.ACTION_SELF_TEST"
        const val ACTION_SHOW_BACKFILL_OVERLAY = "com.touchlink.android.ACTION_SHOW_BACKFILL_OVERLAY"
        const val ACTION_RUN_A11Y_BACKFILL = "com.touchlink.android.ACTION_RUN_A11Y_BACKFILL"
        const val ACTION_RUN_ONESHOT_OCR_BACKFILL = "com.touchlink.android.ACTION_RUN_ONESHOT_OCR_BACKFILL"
        const val ACTION_START_CONTACT_VERIFY = "com.touchlink.android.ACTION_START_CONTACT_VERIFY"
        const val ACTION_STEP_CONTACT_VERIFY = "com.touchlink.android.ACTION_STEP_CONTACT_VERIFY"
        const val ACTION_CANCEL_CONTACT_VERIFY = "com.touchlink.android.ACTION_CANCEL_CONTACT_VERIFY"
        const val ACTION_ENABLE_LIVE_RECEPTION = "com.touchlink.android.ACTION_ENABLE_LIVE_RECEPTION"
        const val ACTION_DISABLE_LIVE_RECEPTION = "com.touchlink.android.ACTION_DISABLE_LIVE_RECEPTION"
        const val ACTION_RETRY_LIVE_RECEPTION = "com.touchlink.android.ACTION_RETRY_LIVE_RECEPTION"
        const val ACTION_RESUME_LIVE_AFTER_EXPIRY = "com.touchlink.android.ACTION_RESUME_LIVE_AFTER_EXPIRY"
        const val EXTRA_PRIOR_TAIL_ANCHOR = "prior_tail_anchor"
        const val EXTRA_VERIFY_ROLE = "verify_role"
        const val EXTRA_VERIFY_TARGET = "verify_target"
        const val EXTRA_VERIFY_EXPECTED_STABLE_ID = "verify_expected_stable_id"
        const val EXTRA_VERIFY_PAIRING_CODE = "verify_pairing_code"

        // Local standalone hybrid agent mode (supports zero-prompt A11y + optional ESP32 or MediaProjection fallback)
        const val ACTION_START_LOCAL_HYBRID = "com.touchlink.android.ACTION_START_LOCAL_HYBRID"
        const val ACTION_INIT_SESSION = "com.touchlink.android.ACTION_INIT_SESSION"
        const val ACTION_RUN_TASK = "com.touchlink.android.ACTION_RUN_TASK"
        const val ACTION_STOP_TASK = "com.touchlink.android.ACTION_STOP_TASK"
        const val ACTION_CLOSE_SESSION = "com.touchlink.android.ACTION_CLOSE_SESSION"

        const val EXTRA_GOAL = "goal"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"
        const val EXTRA_CONSENT_SESSION_ID = "consent_session_id"
        private const val CHANNEL_ID = "touchlink_agent_loop"
        private const val NOTIF_ID = 1001

        @Volatile
        var activeInstance: AgentForegroundService? = null
            private set

        private val SAFE_OCR_THROWABLE_CODES = setOf(
            "A11Y_DISABLED",
            "SCREEN_LOCKED",
            "WINDOW_CONTEXT_CHANGED",
            "NOT_IN_WECHAT",
            "CLONE_WINDOW_FORBIDDEN",
            "WECHAT_SOURCE_UNKNOWN",
            "MEDIA_PROJECTION_UNAVAILABLE",
            "OCR_NO_FRAME",
            "OCR_BLANK_FRAME",
            "OCR_FRAME_DECODE_FAILED",
            "OCR_CONSENT_CANCELLED",
            "OCR_CONSENT_TIMEOUT",
            "OCR_CONSENT_MISMATCH",
            "CLOCK_ROLLBACK",
            "OCR_RECOGNITION_FAILED",
        )

        internal data class LiveTransientProbeStepResult(
            val eligible: Boolean,
            val shouldContinue: Boolean,
            val ok: Boolean = true,
            val clearedTransientTimer: Boolean = false,
            val errorCode: String = "",
            val reasonZh: String = "",
            val probeStopped: Boolean = false,
        )

        internal fun probeLiveTransientPrimaryMetadataOnce(
            controller: WeChatIsolationController = WeChatIsolationController,
            isUnlocked: () -> Boolean,
            preconditionProvider: () -> AgentAccessibilityService.OcrWindowPrecondition,
            clockMs: () -> Long = { System.currentTimeMillis() },
            expectedConsentSessionId: Long = -1L,
            ocrMode: String,
            expectedFlowId: String = "",
            expectedVerificationEpoch: Long = -1L,
            expectedCaptureProbeToken: Long = -1L,
            probeStoppedChecker: () -> Boolean = { false },
        ): LiveTransientProbeStepResult {
            if (probeStoppedChecker()) {
                return LiveTransientProbeStepResult(eligible = false, shouldContinue = false, probeStopped = true)
            }
            val cleanMode = ocrMode.trim()
            if (cleanMode != "live_baseline" && cleanMode != "live_increment" && cleanMode != "live_resume" && cleanMode != "operator_command") {
                return LiveTransientProbeStepResult(eligible = false, shouldContinue = false)
            }
            if (expectedConsentSessionId <= 0L) {
                return LiveTransientProbeStepResult(eligible = false, shouldContinue = false)
            }
            if (!controller.isLiveTransientMetadataProbeEligible(
                    expectedConsentSessionId = expectedConsentSessionId,
                    ocrMode = cleanMode,
                    expectedFlowId = expectedFlowId,
                    expectedVerificationEpoch = expectedVerificationEpoch,
                )
            ) {
                return LiveTransientProbeStepResult(eligible = false, shouldContinue = false)
            }
            val preSampleContext = controller.captureOcrPreSampleContext()
            if (!preSampleContext.hadActiveSnapshot ||
                preSampleContext.consentSessionId != expectedConsentSessionId ||
                preSampleContext.transientStartedAtMs == null ||
                preSampleContext.activeTransientOrigin != WeChatGuardEngine.OcrTransientWindowOrigin.EXPECTED_PRIMARY
            ) {
                return LiveTransientProbeStepResult(eligible = false, shouldContinue = false)
            }
            val sampleStartedAtMs = clockMs()
            val unlocked = isUnlocked()
            if (probeStoppedChecker()) {
                return LiveTransientProbeStepResult(eligible = false, shouldContinue = false, probeStopped = true)
            }
            if (!unlocked) {
                if (probeStoppedChecker()) {
                    return LiveTransientProbeStepResult(eligible = false, shouldContinue = false, probeStopped = true)
                }
                val res = controller.confirmTransientPrimaryWechatReadableIfMatching(
                    pkg = "",
                    windowTitle = "",
                    windowId = -1,
                    expectedFlowId = expectedFlowId,
                    expectedVerificationEpoch = expectedVerificationEpoch,
                    sampleStartedAtMs = sampleStartedAtMs,
                    triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.LIVE_METADATA_PROBE,
                    requireActiveConsent = true,
                    preSampleContext = preSampleContext,
                    timingSite = WeChatGuardEngine.LiveTimingSite.LIVE_PROBE,
                    requireFocusedPrimaryForTransientClear = true,
                    requireConfirmedLiveConsent = true,
                    expectedOcrMode = cleanMode,
                    expectedConsentSessionId = expectedConsentSessionId,
                    deviceUnlocked = false,
                    requireActiveExpectedPrimaryOrigin = true,
                    expectedCaptureProbeToken = expectedCaptureProbeToken,
                    nowMsProvider = clockMs,
                )
                if (res.probeStopped) {
                    return LiveTransientProbeStepResult(eligible = false, shouldContinue = false, probeStopped = true)
                }
                if (res.staleExpectedPrimaryProbeIgnored) {
                    val stillEligible = controller.isLiveTransientMetadataProbeEligible(
                        expectedConsentSessionId = expectedConsentSessionId,
                        ocrMode = cleanMode,
                        expectedFlowId = expectedFlowId,
                        expectedVerificationEpoch = expectedVerificationEpoch,
                    )
                    return LiveTransientProbeStepResult(
                        eligible = stillEligible,
                        shouldContinue = stillEligible,
                        ok = true,
                    )
                }
                return LiveTransientProbeStepResult(
                    eligible = true,
                    shouldContinue = false,
                    ok = false,
                    errorCode = res.errorCode.ifBlank { "SCREEN_LOCKED" },
                    reasonZh = res.reasonZh.ifBlank { "屏幕已锁定或熄屏，已中止本机识字" },
                )
            }
            val pre = preconditionProvider()
            if (probeStoppedChecker()) {
                return LiveTransientProbeStepResult(eligible = false, shouldContinue = false, probeStopped = true)
            }
            val single = pre.visibleWindows.singleOrNull()
            val stillExpectedUnreadable = !pre.ok &&
                pre.visibleWindows.size == 1 &&
                single != null &&
                !single.rootReadable &&
                preSampleContext.expectedWindowId > 0 &&
                single.windowId == preSampleContext.expectedWindowId &&
                (single.pkg.isBlank() || WeChatInAppAccountDetector.isWeChatPackage(single.pkg)) &&
                single.osWindowUserMatchPrimary != false &&
                !WeChatInAppAccountDetector.hasCloneTitleMarker(single.windowTitle) &&
                !WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(windowTitle = single.windowTitle)
            val fallbackTransitionWithoutMeta = !pre.ok &&
                pre.visibleWindows.isEmpty() &&
                pre.errorCode == "WECHAT_SOURCE_UNKNOWN" &&
                preSampleContext.expectedWindowId > 0
            if (!pre.ok && !stillExpectedUnreadable && !fallbackTransitionWithoutMeta) {
                val failPkg = when {
                    single != null && single.rootReadable && single.pkg.isNotBlank() -> single.pkg
                    pre.pkg.isNotBlank() -> pre.pkg
                    pre.errorCode == "NOT_IN_WECHAT" -> "com.android.other"
                    else -> ""
                }
                val failWinId = single?.windowId ?: pre.windowId
                val failRes = controller.confirmTransientPrimaryWechatReadableIfMatching(
                    pkg = failPkg,
                    windowTitle = single?.windowTitle ?: pre.windowTitle,
                    windowId = failWinId,
                    osWindowUserMatchPrimary = single?.osWindowUserMatchPrimary ?: pre.osWindowUserMatchPrimary,
                    visibleWindows = pre.visibleWindows,
                    expectedFlowId = expectedFlowId,
                    expectedVerificationEpoch = expectedVerificationEpoch,
                    sampleStartedAtMs = sampleStartedAtMs,
                    triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.LIVE_METADATA_PROBE,
                    requireActiveConsent = true,
                    preSampleContext = preSampleContext,
                    timingSite = WeChatGuardEngine.LiveTimingSite.LIVE_PROBE,
                    requireFocusedPrimaryForTransientClear = true,
                    requireConfirmedLiveConsent = true,
                    expectedOcrMode = cleanMode,
                    expectedConsentSessionId = expectedConsentSessionId,
                    deviceUnlocked = true,
                    requireActiveExpectedPrimaryOrigin = true,
                    expectedCaptureProbeToken = expectedCaptureProbeToken,
                    nowMsProvider = clockMs,
                )
                if (failRes.probeStopped) {
                    return LiveTransientProbeStepResult(eligible = false, shouldContinue = false, probeStopped = true)
                }
                if (failRes.staleExpectedPrimaryProbeIgnored) {
                    val stillEligible = controller.isLiveTransientMetadataProbeEligible(
                        expectedConsentSessionId = expectedConsentSessionId,
                        ocrMode = cleanMode,
                        expectedFlowId = expectedFlowId,
                        expectedVerificationEpoch = expectedVerificationEpoch,
                    )
                    return LiveTransientProbeStepResult(
                        eligible = stillEligible,
                        shouldContinue = stillEligible,
                        ok = true,
                    )
                }
                return LiveTransientProbeStepResult(
                    eligible = true,
                    shouldContinue = false,
                    ok = false,
                    errorCode = failRes.errorCode.ifBlank { pre.errorCode.ifBlank { "WECHAT_SOURCE_UNKNOWN" } },
                    reasonZh = failRes.reasonZh.ifBlank { pre.reasonZh },
                )
            }
            val effectivePkg = when {
                stillExpectedUnreadable || fallbackTransitionWithoutMeta -> WECHAT_PACKAGE
                else -> pre.pkg
            }
            val effectiveWinId = when {
                stillExpectedUnreadable -> single!!.windowId
                fallbackTransitionWithoutMeta -> preSampleContext.expectedWindowId
                else -> pre.windowId
            }
            val confirm = controller.confirmTransientPrimaryWechatReadableIfMatching(
                pkg = effectivePkg,
                windowTitle = single?.windowTitle ?: pre.windowTitle,
                windowId = effectiveWinId,
                osWindowUserMatchPrimary = single?.osWindowUserMatchPrimary ?: pre.osWindowUserMatchPrimary,
                visibleWindows = pre.visibleWindows,
                expectedFlowId = expectedFlowId,
                expectedVerificationEpoch = expectedVerificationEpoch,
                sampleStartedAtMs = sampleStartedAtMs,
                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.LIVE_METADATA_PROBE,
                requireActiveConsent = true,
                preSampleContext = preSampleContext,
                timingSite = WeChatGuardEngine.LiveTimingSite.LIVE_PROBE,
                requireFocusedPrimaryForTransientClear = true,
                requireConfirmedLiveConsent = true,
                expectedOcrMode = cleanMode,
                expectedConsentSessionId = expectedConsentSessionId,
                deviceUnlocked = true,
                requireActiveExpectedPrimaryOrigin = true,
                expectedCaptureProbeToken = expectedCaptureProbeToken,
                nowMsProvider = clockMs,
            )
            if (confirm.probeStopped) {
                return LiveTransientProbeStepResult(eligible = false, shouldContinue = false, probeStopped = true)
            }
            if (!confirm.ok) {
                return LiveTransientProbeStepResult(
                    eligible = true,
                    shouldContinue = false,
                    ok = false,
                    errorCode = confirm.errorCode,
                    reasonZh = confirm.reasonZh,
                )
            }
            val stillEligible = controller.isLiveTransientMetadataProbeEligible(
                expectedConsentSessionId = expectedConsentSessionId,
                ocrMode = cleanMode,
                expectedFlowId = expectedFlowId,
                expectedVerificationEpoch = expectedVerificationEpoch,
            )
            val shouldContinue = !confirm.clearedTransientTimer && stillEligible
            return LiveTransientProbeStepResult(
                eligible = if (confirm.staleExpectedPrimaryProbeIgnored) stillEligible else true,
                shouldContinue = shouldContinue,
                ok = true,
                clearedTransientTimer = confirm.clearedTransientTimer,
            )
        }

        internal suspend fun <R> runBoundedLiveTransientSettleAndCapture(
            controller: WeChatIsolationController = WeChatIsolationController,
            isUnlocked: () -> Boolean,
            preconditionProvider: () -> AgentAccessibilityService.OcrWindowPrecondition,
            clockMs: () -> Long = { System.currentTimeMillis() },
            expectedConsentSessionId: Long = -1L,
            ocrMode: String,
            expectedFlowId: String = "",
            expectedVerificationEpoch: Long = -1L,
            settleSliceMs: List<Long> = listOf(180L, 185L, 185L),
            captureWaitProbeDelaysMs: List<Long> = listOf(300L, 350L),
            captureBlock: suspend (captureFinishedProbeStopper: () -> Unit) -> R,
        ): R {
            val cleanMode = ocrMode.trim()
            fun ensureSameActiveSessionOrAbort() {
                if (expectedConsentSessionId <= 0L ||
                    !controller.isActiveConfirmedLiveConsentSession(
                        expectedConsentSessionId = expectedConsentSessionId,
                        ocrMode = cleanMode,
                        expectedFlowId = expectedFlowId,
                        expectedVerificationEpoch = expectedVerificationEpoch,
                    )
                ) {
                    throw IllegalStateException("OCR_CONSENT_MISMATCH: 单次授权会话标识无效或已被替换，已中止本机识字")
                }
            }
            ensureSameActiveSessionOrAbort()
            for (sliceMs in settleSliceMs) {
                ensureSameActiveSessionOrAbort()
                val step = probeLiveTransientPrimaryMetadataOnce(
                    controller = controller,
                    isUnlocked = isUnlocked,
                    preconditionProvider = preconditionProvider,
                    clockMs = clockMs,
                    expectedConsentSessionId = expectedConsentSessionId,
                    ocrMode = cleanMode,
                    expectedFlowId = expectedFlowId,
                    expectedVerificationEpoch = expectedVerificationEpoch,
                )
                if (!step.ok) {
                    throw IllegalStateException("${step.errorCode}: ${step.reasonZh}")
                }
                if (sliceMs > 0L) {
                    delay(sliceMs)
                }
                ensureSameActiveSessionOrAbort()
            }
            ensureSameActiveSessionOrAbort()
            return coroutineScope {
                val probeGateLock = Any()
                var captureStopped = false
                var probeFailure: IllegalStateException? = null
                val captureFenceToken = controller.beginLiveCaptureProbeFence()
                var companionProbeJobRef: Job? = null
                val stopProbe: () -> Unit = {
                    val shouldStop = synchronized(probeGateLock) {
                        if (captureStopped) {
                            false
                        } else {
                            captureStopped = true
                            true
                        }
                    }
                    if (shouldStop) {
                        controller.stopLiveCaptureProbeFence(captureFenceToken)
                        companionProbeJobRef?.cancel()
                    }
                }
                val isProbeStopped: () -> Boolean = {
                    synchronized(probeGateLock) { captureStopped }
                }
                val captureDeferred = async(start = CoroutineStart.LAZY) {
                    captureBlock {
                        stopProbe()
                    }
                }
                val companionProbeJob = launch(start = CoroutineStart.LAZY) {
                    fun recordProbeFailureIfActive(err: IllegalStateException, cancelMsg: String) {
                        synchronized(probeGateLock) {
                            if (!captureStopped && probeFailure == null) {
                                probeFailure = err
                                captureDeferred.cancel(CancellationException(cancelMsg))
                            }
                        }
                    }
                    for (delayMs in captureWaitProbeDelaysMs) {
                        if (isProbeStopped()) break
                        if (!controller.isActiveConfirmedLiveConsentSession(
                                expectedConsentSessionId = expectedConsentSessionId,
                                ocrMode = cleanMode,
                                expectedFlowId = expectedFlowId,
                                expectedVerificationEpoch = expectedVerificationEpoch,
                            )
                        ) {
                            recordProbeFailureIfActive(
                                IllegalStateException("OCR_CONSENT_MISMATCH: 采集期间单次授权会话已被替换，已中止本轮"),
                                "Live session superseded",
                            )
                            break
                        }
                        if (delayMs > 0L) {
                            delay(delayMs)
                        }
                        if (isProbeStopped()) break
                        if (!controller.isActiveConfirmedLiveConsentSession(
                                expectedConsentSessionId = expectedConsentSessionId,
                                ocrMode = cleanMode,
                                expectedFlowId = expectedFlowId,
                                expectedVerificationEpoch = expectedVerificationEpoch,
                            )
                        ) {
                            recordProbeFailureIfActive(
                                IllegalStateException("OCR_CONSENT_MISMATCH: 采集期间单次授权会话已被替换，已中止本轮"),
                                "Live session superseded",
                            )
                            break
                        }
                        val step = probeLiveTransientPrimaryMetadataOnce(
                            controller = controller,
                            isUnlocked = isUnlocked,
                            preconditionProvider = preconditionProvider,
                            clockMs = clockMs,
                            expectedConsentSessionId = expectedConsentSessionId,
                            ocrMode = cleanMode,
                            expectedFlowId = expectedFlowId,
                            expectedVerificationEpoch = expectedVerificationEpoch,
                            expectedCaptureProbeToken = captureFenceToken,
                            probeStoppedChecker = isProbeStopped,
                        )
                        if (step.probeStopped) {
                            break
                        }
                        if (!step.ok) {
                            recordProbeFailureIfActive(
                                IllegalStateException("${step.errorCode}: ${step.reasonZh}"),
                                "Live transient probe rejected: ${step.errorCode}",
                            )
                            break
                        }
                        if (isProbeStopped()) {
                            break
                        }
                    }
                }
                companionProbeJobRef = companionProbeJob
                companionProbeJob.start()
                captureDeferred.start()
                try {
                    val result = captureDeferred.await()
                    synchronized(probeGateLock) { probeFailure }?.let { throw it }
                    result
                } catch (ce: CancellationException) {
                    synchronized(probeGateLock) { probeFailure }?.let { throw it }
                    throw ce
                } finally {
                    stopProbe()
                    companionProbeJob.cancel()
                }
            }
        }

        internal fun evaluateAndConfirmOcrWindowPrecondition(
            controller: WeChatIsolationController = WeChatIsolationController,
            preconditionProvider: () -> AgentAccessibilityService.OcrWindowPrecondition,
            isUnlocked: (() -> Boolean)? = null,
            clockMs: () -> Long = { System.currentTimeMillis() },
            triggerPath: WeChatGuardEngine.OcrConsentTriggerPath,
            timingSite: WeChatGuardEngine.LiveTimingSite = WeChatGuardEngine.LiveTimingSite.NONE,
            expectedWindowId: Int = -1,
            expectedFlowId: String = "",
            expectedVerificationEpoch: Long = -1L,
            expectedConsentSessionId: Long = -1L,
            expectedOcrMode: String = "",
            mismatchMessage: String = "WINDOW_CONTEXT_CHANGED: 截屏前微信窗口已切换，已中止本机识字",
            requireActiveConsent: Boolean = true,
        ): Pair<AgentAccessibilityService.OcrWindowPrecondition, Long> {
            val preSampleContext = controller.captureOcrPreSampleContext()
            val sampleStartedAtMs = clockMs()
            if (isUnlocked != null && !isUnlocked()) {
                val res = controller.confirmTransientPrimaryWechatReadableIfMatching(
                    pkg = "",
                    windowTitle = "",
                    windowId = -1,
                    expectedFlowId = expectedFlowId,
                    expectedVerificationEpoch = expectedVerificationEpoch,
                    sampleStartedAtMs = sampleStartedAtMs,
                    triggerPath = triggerPath,
                    requireActiveConsent = requireActiveConsent,
                    preSampleContext = preSampleContext,
                    timingSite = timingSite,
                    expectedOcrMode = expectedOcrMode,
                    expectedConsentSessionId = expectedConsentSessionId,
                    deviceUnlocked = false,
                    nowMsProvider = clockMs,
                )
                throw IllegalStateException("${res.errorCode.ifBlank { "SCREEN_LOCKED" }}: ${res.reasonZh.ifBlank { "屏幕已锁定或熄屏，已中止本机识字" }}")
            }
            val pre = preconditionProvider()
            var sampleCompletedAtMs = 0L
            val completedClockProvider = { clockMs().also { sampleCompletedAtMs = it } }
            if (!pre.ok) {
                val staleSession = expectedConsentSessionId > 0L &&
                    controller.engine.isOcrConsentSupersededBySessionId(expectedConsentSessionId)
                if (!staleSession) {
                    controller.engine.recordCaptureCheckFailureIfNeeded(
                        reason = pre.errorCode.ifBlank { "WECHAT_SOURCE_UNKNOWN" },
                        triggerPath = triggerPath,
                        visibleWindows = pre.visibleWindows,
                        windowId = pre.windowId,
                        timingSite = timingSite,
                        nowMsProvider = completedClockProvider,
                    )
                }
                throw IllegalStateException(
                    if (staleSession) "OCR_CONSENT_MISMATCH: 检测到新一轮单次授权会话，已忽略陈旧校验"
                    else "${pre.errorCode}: ${pre.reasonZh}"
                )
            }
            if (expectedWindowId > 0 && pre.windowId > 0 && expectedWindowId != pre.windowId) {
                val staleSession = expectedConsentSessionId > 0L &&
                    controller.engine.isOcrConsentSupersededBySessionId(expectedConsentSessionId)
                if (!staleSession) {
                    controller.engine.recordCaptureCheckFailureIfNeeded(
                        reason = "WINDOW_CONTEXT_CHANGED",
                        triggerPath = triggerPath,
                        visibleWindows = pre.visibleWindows,
                        windowId = pre.windowId,
                        timingSite = timingSite,
                        nowMsProvider = completedClockProvider,
                    )
                }
                throw IllegalStateException(
                    if (staleSession) "OCR_CONSENT_MISMATCH: 检测到新一轮单次授权会话，已忽略陈旧校验"
                    else mismatchMessage
                )
            }
            val confirm = controller.confirmTransientPrimaryWechatReadableIfMatching(
                pkg = pre.pkg,
                windowTitle = pre.windowTitle,
                windowId = pre.windowId,
                osWindowUserMatchPrimary = pre.osWindowUserMatchPrimary,
                visibleWindows = pre.visibleWindows,
                expectedFlowId = expectedFlowId,
                expectedVerificationEpoch = expectedVerificationEpoch,
                sampleStartedAtMs = sampleStartedAtMs,
                triggerPath = triggerPath,
                requireActiveConsent = requireActiveConsent,
                preSampleContext = preSampleContext,
                timingSite = timingSite,
                expectedOcrMode = expectedOcrMode,
                expectedConsentSessionId = expectedConsentSessionId,
                deviceUnlocked = true,
                nowMsProvider = completedClockProvider,
            )
            if (!confirm.ok) {
                throw IllegalStateException("${confirm.errorCode}: ${confirm.reasonZh}")
            }
            return pre to sampleCompletedAtMs
        }

        internal fun probeLivePreResultWaitingWindowOnce(
            controller: WeChatIsolationController = WeChatIsolationController,
            isUnlocked: () -> Boolean,
            preconditionProvider: () -> AgentAccessibilityService.OcrWindowPrecondition,
            clockMs: () -> Long = { System.currentTimeMillis() },
            expectedConsentSessionId: Long,
            expectedFlowId: String = "",
            expectedVerificationEpoch: Long = -1L,
        ): WeChatGuardEngine.PreResultWaitRecheckOutcome {
            if (expectedConsentSessionId <= 0L) {
                return WeChatGuardEngine.PreResultWaitRecheckOutcome(ok = false, eligible = false)
            }
            if (!controller.isLivePreResultTransientRecheckEligible(expectedConsentSessionId, clockMs())) {
                return WeChatGuardEngine.PreResultWaitRecheckOutcome(ok = true, eligible = false)
            }
            val preSampleContext = controller.captureOcrPreSampleContext()
            if (!preSampleContext.hadActiveSnapshot ||
                preSampleContext.consentSessionId != expectedConsentSessionId ||
                (preSampleContext.transientStartedAtMs == null && !preSampleContext.preResultSelectorDisappearedWait)
            ) {
                return WeChatGuardEngine.PreResultWaitRecheckOutcome(ok = true, eligible = false)
            }
            val sampleStartedAtMs = clockMs()
            val unlockedBefore = isUnlocked()
            if (!unlockedBefore) {
                return controller.confirmLivePreResultWaitingWindowIfMatching(
                    pkg = "",
                    activity = "",
                    windowTitle = "",
                    windowId = -1,
                    expectedFlowId = expectedFlowId,
                    expectedVerificationEpoch = expectedVerificationEpoch,
                    expectedConsentSessionId = expectedConsentSessionId,
                    sampleStartedAtMs = sampleStartedAtMs,
                    deviceUnlocked = false,
                    preSampleContext = preSampleContext,
                    nowMsProvider = clockMs,
                )
            }
            val pre = preconditionProvider()
            val unlockedAfter = isUnlocked()
            return controller.confirmLivePreResultWaitingWindowIfMatching(
                pkg = pre.pkg,
                activity = pre.observedActivity,
                windowTitle = pre.windowTitle,
                windowId = pre.windowId,
                osWindowUserMatchPrimary = pre.osWindowUserMatchPrimary,
                visibleWindows = pre.visibleWindows,
                expectedFlowId = expectedFlowId,
                expectedVerificationEpoch = expectedVerificationEpoch,
                expectedConsentSessionId = expectedConsentSessionId,
                sampleStartedAtMs = sampleStartedAtMs,
                deviceUnlocked = unlockedBefore && unlockedAfter,
                preSampleContext = preSampleContext,
                conflictingEvidence = pre.conflictingEvidence,
                probeErrorCode = pre.errorCode,
                nowMsProvider = clockMs,
            )
        }

        internal suspend fun runBoundedLivePreResultConsentMonitor(
            controller: WeChatIsolationController = WeChatIsolationController,
            isUnlocked: () -> Boolean,
            preconditionProvider: () -> AgentAccessibilityService.OcrWindowPrecondition,
            clockMs: () -> Long = { System.currentTimeMillis() },
            expectedConsentSessionId: Long,
            expectedFlowId: String = "",
            expectedVerificationEpoch: Long = -1L,
            pollIntervalMs: Long = 280L,
            delayFn: suspend (Long) -> Unit = { delay(it) },
        ) {
            if (expectedConsentSessionId <= 0L) return
            coroutineScope {
                while (isActive && controller.isPreResultConsentMonitorNeeded(expectedConsentSessionId, clockMs())) {
                    if (controller.isLivePreResultTransientRecheckEligible(expectedConsentSessionId, clockMs())) {
                        val step = probeLivePreResultWaitingWindowOnce(
                            controller = controller,
                            isUnlocked = isUnlocked,
                            preconditionProvider = preconditionProvider,
                            clockMs = clockMs,
                            expectedConsentSessionId = expectedConsentSessionId,
                            expectedFlowId = expectedFlowId,
                            expectedVerificationEpoch = expectedVerificationEpoch,
                        )
                        if (!step.ok) {
                            break
                        }
                    }
                    if (pollIntervalMs > 0L) {
                        delayFn(pollIntervalMs)
                    } else {
                        break
                    }
                }
            }
        }
    }

    internal class PreResultMonitorSlot {
        private val lock = Any()
        private var activeJob: Job? = null
        private var activeSessionId: Long = -1L
        private var activeToken: Long = 0L

        fun replaceAndTrack(sessionId: Long, launcher: () -> Job): Job {
            val previousJob: Job?
            val token: Long
            val nextJob: Job
            synchronized(lock) {
                previousJob = activeJob
                token = ++activeToken
                activeSessionId = sessionId
                nextJob = launcher()
                activeJob = nextJob
            }
            previousJob?.cancel()
            nextJob.invokeOnCompletion {
                synchronized(lock) {
                    if (activeToken == token && activeJob === nextJob) {
                        activeJob = null
                        activeSessionId = -1L
                    }
                }
            }
            return nextJob
        }

        fun cancelIfMatches(
            expectedConsentSessionId: Long,
            superseded: Boolean = false,
        ): Boolean {
            if (superseded || expectedConsentSessionId <= 0L) {
                return false
            }
            val toCancel: Job?
            synchronized(lock) {
                if (activeSessionId != expectedConsentSessionId) {
                    return false
                }
                toCancel = activeJob
                activeJob = null
                activeSessionId = -1L
            }
            toCancel?.cancel()
            return true
        }

        fun cancelAll() {
            val toCancel: Job?
            synchronized(lock) {
                toCancel = activeJob
                activeJob = null
                activeSessionId = -1L
            }
            toCancel?.cancel()
        }

        internal fun currentSessionId(): Long = synchronized(lock) { activeSessionId }
    }

    internal data class PendingLiveBottomConfirmTicket(
        val consentSessionId: Long,
        val ocrMode: String,
        val verificationEpoch: Long,
        val windowId: Int,
        val primaryWechatId: String,
        val stableContactId: String,
        val serverVerificationId: String,
        val liveSessionEpoch: Long,
        val scrollBlockAtMs: Long,
        val explicitUserBottomConfirmTap: Boolean,
    )

    internal class LiveBottomConfirmSlot {
        private val lock = Any()
        private var pending: PendingLiveBottomConfirmTicket? = null

        fun arm(ticket: PendingLiveBottomConfirmTicket): Boolean = synchronized(lock) {
            pending = null
            if (!ticket.explicitUserBottomConfirmTap ||
                ticket.ocrMode != "live_baseline" ||
                ticket.consentSessionId <= 0L ||
                ticket.verificationEpoch < 0L ||
                ticket.windowId <= 0 ||
                ticket.primaryWechatId.isBlank() ||
                ticket.stableContactId.isBlank() ||
                ticket.serverVerificationId.isBlank()
            ) {
                return@synchronized false
            }
            pending = ticket
            true
        }

        fun clear() = synchronized(lock) {
            pending = null
        }

        fun clearIfMatches(consentSessionId: Long) = synchronized(lock) {
            val cur = pending ?: return@synchronized
            if (consentSessionId <= 0L || cur.consentSessionId == consentSessionId) {
                pending = null
            }
        }

        fun consumeIfMatches(
            consentSessionId: Long,
            ocrMode: String,
            verificationEpoch: Long,
            windowId: Int,
            primaryWechatId: String,
            stableContactId: String,
            serverVerificationId: String,
            liveSessionEpoch: Long,
            scrollBlockAtMs: Long,
            awaitingBottomConfirmActive: Boolean,
        ): Boolean = synchronized(lock) {
            val cur = pending
            pending = null
            if (cur == null || !cur.explicitUserBottomConfirmTap || !awaitingBottomConfirmActive) {
                return@synchronized false
            }
            cur.ocrMode == "live_baseline" &&
                ocrMode == "live_baseline" &&
                cur.consentSessionId > 0L &&
                cur.consentSessionId == consentSessionId &&
                cur.verificationEpoch >= 0L &&
                cur.verificationEpoch == verificationEpoch &&
                cur.windowId > 0 &&
                cur.windowId == windowId &&
                cur.primaryWechatId.isNotBlank() &&
                cur.primaryWechatId == primaryWechatId &&
                cur.stableContactId.isNotBlank() &&
                cur.stableContactId == stableContactId &&
                cur.serverVerificationId.isNotBlank() &&
                cur.serverVerificationId == serverVerificationId &&
                cur.liveSessionEpoch == liveSessionEpoch &&
                cur.scrollBlockAtMs == scrollBlockAtMs
        }

        internal fun peekForTest(): PendingLiveBottomConfirmTicket? = synchronized(lock) { pending }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var loopJob: Job? = null
    private var liveLoopJob: Job? = null
    private val preResultMonitorSlot = PreResultMonitorSlot()
    private val liveBottomConfirmSlot = LiveBottomConfirmSlot()
    private lateinit var liveFlushCoordinator: LiveReceptionFlushCoordinator
    private lateinit var capture: ScreenCaptureManager
    private lateinit var floatingBall: FloatingBallController
    private val overlayCoordinator = FloatingOverlayCoordinator()
    private lateinit var router: HybridActionRouter
    private lateinit var observer: ObservationCollector
    private lateinit var rpcDispatcher: RpcDispatcher
    private lateinit var wsClient: ServerWsClient
    private val llm = VisionLlmClient()
    private val reportedContactVerificationIds = LinkedHashSet<String>()
    private val verificationReportLock = Any()
    private val lastContactVerifyLaunchSpec =
        java.util.concurrent.atomic.AtomicReference<Pair<com.touchlink.android.wechat.WeChatContactVerifyLaunchSpec, com.touchlink.android.wechat.WeChatBindingSnapshot>?>(null)
    private lateinit var scopedVerifyCoordinator: ScopedCustomerVerificationCoordinator
    private lateinit var unreadEvidenceCoordinator: WeChatListUnreadEvidenceCoordinator
    private lateinit var unreadExpiryScheduler: WeChatListUnreadEvidenceCoordinator.UnreadReconcileExpiryScheduler
    private lateinit var unreadReconcileRuntimeSync: UnreadReconcileRuntimeSync
    private val unreadEvidenceTapToken = WeChatListUnreadEvidenceCoordinator.UserTapToken()

    private fun hasActiveMediaProjection(): Boolean =
        capture.isActive() || (::scopedVerifyCoordinator.isInitialized && scopedVerifyCoordinator.hasActiveCaptureSession())

    private val screenLockReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                clearAllOperatorStagedState()
                liveBottomConfirmSlot.clear()
                preResultMonitorSlot.cancelAll()
                AgentAccessibilityService.instance?.clearObservedWeChatActivityForLock()
                WeChatIsolationController.onScreenLockedOrOff()
                scopedVerifyCoordinator.onControllerInvalidated("SCREEN_LOCKED", "屏幕已锁定或熄屏，请解锁后重新核验")
                if (::unreadEvidenceCoordinator.isInitialized) {
                    unreadEvidenceCoordinator.onBindingOrRoundInvalidated()
                }
                stopLiveWatchLoop()
            } else if (intent?.action == Intent.ACTION_USER_PRESENT || intent?.action == Intent.ACTION_SCREEN_ON) {
                val svc = AgentAccessibilityService.instance
                if (svc != null && svc.isDeviceInteractiveAndUnlocked()) {
                    val pre = svc.evaluateOcrWindowPrecondition()
                    if (pre.ok && WeChatInAppAccountDetector.isWeChatPackage(pre.pkg) && pre.windowId > 0) {
                        if (WeChatIsolationController.engine.restorePermanentPrimaryOnSoleWindow(
                                windowId = pre.windowId,
                                osWindowUserMatchPrimary = pre.osWindowUserMatchPrimary,
                                visibleWindows = pre.visibleWindows,
                            )
                        ) {
                            WeChatIsolationController.updateRuntimeVerification(
                                WeChatIsolationController.engine.checkScreenshotAllowed()
                            )
                        }
                    }
                    autoDutyWakeChannel.trySend(Unit)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        scope.launch {
            while (kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.isActive == true) {
                AttachmentStore.reap(applicationContext)
                kotlinx.coroutines.delay(60_000L)
            }
        }
        capture = ScreenCaptureManager(this)
        floatingBall = FloatingBallController(
            context = this,
            onTapOpenApp = {
                val i = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                startActivity(i)
            },
            onTapStop = {
                handleEmergencyStop("悬浮球一键物理急停")
            },
            onTapA11yBackfill = {
                runA11ySingleChatBackfill(SettingsStore(this).load().wechatBackfillTargetCustomer)
            },
            onTapOcrBackfill = {
                scope.launch {
                    val cur = SettingsStore(this@AgentForegroundService).load()
                    WeChatIsolationController.syncSettings(cur)
                    val svc = AgentAccessibilityService.instance
                    val freshGuard = if (svc != null) {
                        kotlinx.coroutines.withContext(Dispatchers.IO) {
                            refreshPrimaryGuardFromLivePrecondition(svc).second
                        }
                    } else {
                        val g = WeChatIsolationController.engine.checkScreenshotAllowed()
                        WeChatIsolationController.updateRuntimeVerification(g)
                        g
                    }
                    val mode = WeChatIsolationController.resolveOcrTapMode(
                        primaryVerified = freshGuard.allowed && freshGuard.inAppAccountVerified,
                    )
                    mainHandler.post {
                        launchUserConsentedOneShotOcr(
                            ocrMode = mode,
                            targetCustomer = WeChatContactVerifyTargetHelper.ocrTargetForMode(
                                ocrMode = mode,
                                explicitExtraTarget = "",
                                persistedBackfillTarget = cur.wechatBackfillTargetCustomer,
                            ),
                        )
                    }
                }
            },
            onTapContactVerify = {
                runContactVerificationStep()
            },
            onTapToggleLiveReception = {
                if (WeChatIsolationController.liveEngine.isActive()) {
                    disableLiveReceptionFromUser()
                } else {
                    enableLiveReceptionFromUser(explicitBottomConfirmTap = false)
                }
            },
            onTapCheckUnreadHint = {
                if (::unreadEvidenceCoordinator.isInitialized) {
                    unreadEvidenceCoordinator.triggerFromUserClick(unreadEvidenceTapToken)
                }
            },
            onOverlayHiddenOrExited = {
                if (::unreadEvidenceCoordinator.isInitialized) {
                    unreadEvidenceCoordinator.onOverlayExited()
                }
                AgentRuntime.clearUnreadListEvidenceUiState()
            },
            onTapConfirmLatestBottom = {
                enableLiveReceptionFromUser(explicitBottomConfirmTap = true)
            },
            onTapConfirmOperatorAction = {
                confirmActiveOperatorAction()
            },
            onTapCancelOperatorAction = {
                cancelActiveOperatorAction()
            },
        )

        val intentExec = IntentExecutor(this)
        val a11yExec = A11yExecutor()
        val esp32Exec = Esp32Executor(this)
        router = HybridActionRouter(intentExec, a11yExec, esp32Exec)
        observer = ObservationCollector(this, capture, floatingBall)
        val batchRunner = BatchRunner(router, observer)

        rpcDispatcher = RpcDispatcher(
            context = this,
            scope = scope,
            router = router,
            batchRunner = batchRunner,
            observer = observer,
            screenCapture = capture,
            onTaskUiUpdate = { title, subtitle, running ->
                val render = overlayCoordinator.onTaskUpdate(
                    title = title,
                    subtitle = subtitle,
                    running = running,
                    fallbackLiveActive = WeChatIsolationController.liveEngine.isActive(),
                )
                mainHandler.post {
                    applyOverlayRenderState(render)
                    updateNotif("${render.title} • ${render.subtitle}".take(64))
                }
            }
        )
        wsClient = ServerWsClient(this, scope, rpcDispatcher, capture)
        if (com.touchlink.android.BuildConfig.SB_OWNER_EVENTS) {
            ownerObserver = OwnerObserver(
                available = {
                    AgentRuntime.wsState.value == WsConnState.REGISTERED && !AgentRuntime.devicePaused.value &&
                        !AgentRuntime.isRunning.value && !rpcDispatcher.isBusyOrRecentlyActive(5500L) &&
                        !WeChatIsolationController.isPrepareFlowActive() && !WeChatAttachmentSender.busy()
                },
                submit = { report ->
                    scope.launch {
                        val contact = report.getString("contact")
                        val accepted = OwnerObservation.deliver(report, current = {
                            OwnerObserver.active === ownerObserver && !AgentRuntime.devicePaused.value &&
                                WeChatIsolationController.engine.getActiveVerifiedContact()?.serverVerificationId == contact
                        }, send = { wsClient.pushEventWithAck(OwnerObservation.EVENT, it, timeoutMs = 4000L) })
                        if (accepted) ownerObserver?.acknowledge(contact, report.getString("nativeRef"))
                    }
                },
            )
            OwnerObserver.active = ownerObserver
        }
        liveFlushCoordinator = LiveReceptionFlushCoordinator(
            liveEngine = WeChatIsolationController.liveEngine,
            isWsOnline = { AgentRuntime.wsState.value == WsConnState.REGISTERED },
            pushLiveEvent = { msg ->
                wsClient.pushEventWithAck("WECHAT_CHAT_LIVE", msg.toWirePayload(), timeoutMs = 10_000L)
            },
            onStateSnapshot = { snap ->
                AgentRuntime.setWechatLiveState(snap)
                reportLiveOverlay(snap)
            },
            onSessionInvalidatedByServer = {
                if (WeChatIsolationController.liveEngine.currentSessionToken() == 0L &&
                    WeChatIsolationController.liveEngine.getStatus() == LiveReceptionStatus.PAUSED
                ) {
                    WeChatIsolationController.engine.onScreenLockedOrOff()
                    WeChatIsolationController.updateRuntimeVerification(
                        WeChatIsolationController.engine.checkScreenshotAllowed()
                    )
                    stopLiveWatchLoop()
                }
            },
            onConnectionDropped = { token ->
                WeChatAttachmentSender.interrupt()
                WeChatIsolationController.onConnectionStateChanged(false, expectedSessionToken = token)
            },
            onLog = { tag, msg -> AgentRuntime.log(tag, msg) },
            nowMsProvider = { System.currentTimeMillis() },
        )
        rpcDispatcher.setEsp32PinyinHandler { method, params ->
            handleEsp32PinyinRpc(method, params)
        }
        rpcDispatcher.setPrivateChatPreparer(
            WeChatPrivateChatPreparer(
                controller = WeChatIsolationController,
                host = DefaultPrepareHostBridge(
                    controller = WeChatIsolationController,
                    deviceIdProvider = { SettingsStore(this).load().deviceId },
                    isPendingFlush = { liveFlushCoordinator.isFlushing() },
                    pushVerifiedAck = { payload, timeoutMs ->
                        wsClient.pushEventWithAck("WECHAT_CONTACT_VERIFIED", payload, timeoutMs = timeoutMs)
                    },
                    stopLiveLoop = { stopLiveWatchLoop() },
                    startLiveLoop = { token -> startLiveWatchLoop(token) },
                ),
            )
        )
        WeChatIsolationController.syncSettings(SettingsStore(this).load())
        WeChatIsolationController.refreshSystemProbe(this)
        WeChatIsolationController.setNotificationForwarder { eventType, payload ->
            wsClient.pushEvent(eventType, payload)
        }
        WeChatIsolationController.setPrimaryNotificationWakeListener { signal ->
            if (PatrolRecovery.acceptWake(System.currentTimeMillis(), signal.postTimeMs,
                    signal.matchesPrimaryUserHandle, signal.androidUserId, signal.isGroupConversation) &&
                (signal.title.isNotBlank() || signal.fullText.isNotBlank() || signal.text.isNotBlank())
            ) {
                pendingPrimaryNotifications.offer(
                    PendingNotificationWake(
                        signal = signal,
                        receivedAtMs = signal.postTimeMs,
                    )
                )
                while (pendingPrimaryNotifications.size > 16) {
                    pendingPrimaryNotifications.poll()
                }
                autoDutyWakeChannel.trySend(Unit)
            }
        }
        scopedVerifyCoordinator = ScopedCustomerVerificationCoordinator(
            controller = WeChatIsolationController,
            settingsProvider = { SettingsStore(this).load() },
            a11yProvider = {
                val svc = AgentAccessibilityService.instance
                if (svc == null) {
                    ScopedA11yVerifySnapshot(
                        a11yEnabled = false,
                        screenInteractive = false,
                        unlocked = false,
                        precondition = AgentAccessibilityService.OcrWindowPrecondition(
                            ok = false,
                            errorCode = "A11Y_DISABLED",
                            reasonZh = "无障碍服务未开启",
                        ),
                    )
                } else {
                    ScopedA11yVerifySnapshot(
                        a11yEnabled = true,
                        screenInteractive = svc.isDeviceInteractiveAndUnlocked(),
                        unlocked = svc.isDeviceInteractiveAndUnlocked(),
                        precondition = svc.evaluateOcrWindowPrecondition(),
                    )
                }
            },
            launchScopedConsentActivity = { req ->
                startActivity(OneShotOcrConsentActivity.createScopedLaunchIntent(this, req))
            },
            createCaptureSession = { grant, cfg ->
                ScopedOcrCaptureSession.createAndroidSession(
                    context = this,
                    resultCode = grant.resultCode,
                    projectionData = grant.projectionData,
                    config = cfg,
                    promptEvidence = grant.evidence,
                    isDeviceLocked = {
                        AgentAccessibilityService.instance?.isDeviceInteractiveAndUnlocked() != true
                    },
                )
            },
            buildSessionConfig = { grant ->
                val dm = resources.displayMetrics
                ScopedOcrCaptureConfig(
                    flowId = grant.evidence.flowId,
                    epoch = grant.evidence.epoch,
                    subscriptionId = grant.evidence.subscriptionId,
                    bindingVersion = grant.evidence.bindingVersion,
                    widthPx = dm.widthPixels.coerceAtLeast(1),
                    heightPx = dm.heightPixels.coerceAtLeast(1),
                    densityDpi = dm.densityDpi.coerceAtLeast(120),
                    ttlMs = ContinuitySessionConfig.DEFAULT_TTL_MS,
                )
            },
            setMediaProjectionForeground = { enabled, statusText ->
                val activeSettings = SettingsStore(this).load()
                val fallbackText = statusText.ifBlank {
                    if (AgentRuntime.remoteActive.value) "服务已连接 (${activeSettings.deviceId})" else "微信实时接待就绪"
                }
                startInForeground(
                    content = fallbackText,
                    withMediaProjection = enabled || capture.isActive(),
                )
            },
            overlayGateProvider = { floatingBall },
            onUiReceipt = { title, hint, _, _, toastText ->
                val receipt = VerificationReceipt(title, hint)
                AgentRuntime.recordVerificationReceipt(receipt)
                reportVerifyOverlay(receipt.hint, receipt.title)
                if (!toastText.isNullOrBlank()) {
                    mainHandler.post {
                        Toast.makeText(applicationContext, toastText, Toast.LENGTH_LONG).show()
                    }
                }
            },
        )
        WeChatIsolationController.setContactVerificationListener { res ->
            handleContactVerificationResult(res)
        }
        WeChatIsolationController.setScopedConsentResultListener { handle ->
            scopedVerifyCoordinator.onScopedConsentResult(scope, handle)
        }
        WeChatIsolationController.setScopedContinuityInvalidationListener { code, reason ->
            scopedVerifyCoordinator.onControllerInvalidated(code, reason)
        }
        WeChatIsolationController.setScopedCaptureActiveProbe {
            scopedVerifyCoordinator.isCaptureStartedVolatile()
        }
        WeChatIsolationController.setLiveWatchLoopStopProbe {
            stopLiveWatchLoop()
        }
        WeChatIsolationController.setLiveStateListener { res ->
            reportLiveOverlay(res)
            if (res.pendingCount > 0 && res.status == LiveReceptionStatus.ACTIVE && res.sessionToken > 0L) {
                liveFlushCoordinator.launchFlush(scope, res.sessionToken)
            }
        }
        unreadEvidenceCoordinator = WeChatListUnreadEvidenceCoordinator(
            scope = scope,
            isAndroid14OrAbove = { Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            hasWindowScreenshotCapability = {
                AgentAccessibilityService.instance?.hasWindowScreenshotCapability() == true
            },
            readEnvironmentSnapshot = {
                val svc = AgentAccessibilityService.instance
                if (svc == null) {
                    WeChatListUnreadEvidenceAnalyzer.UnreadEvidenceEnvironmentSnapshot(
                        a11yEnabled = false,
                        diagState = com.touchlink.android.wechat.UnreadReconcileDiagState(kind = UnreadReconcileDiagKind.A11Y_DISABLED),
                        currentBindingEpoch = AgentRuntime.captureUnreadReconcileBindingEpoch(),
                        screenUnlocked = false,
                        wsSessionActive = false,
                        personalJwtExpired = AgentRuntime.personalJwtExpired.value,
                        activeTaskRunning = overlayCoordinator.isTaskRunning() || AgentRuntime.isRunning.value,
                        hasActiveOcrConsent = false,
                        hasActiveMediaProjection = hasActiveMediaProjection(),
                        hasActiveContinuity = false,
                        hasActiveInputting = false,
                        imeVisible = false,
                        expectedBoundWechatId = "",
                        verifiedPrimaryWechatId = "",
                        freshPrimaryProof = false,
                        guardAllowed = false,
                        guardSource = com.touchlink.android.wechat.WeChatWindowSource.UNKNOWN,
                        guardInAppVerified = false,
                        guardObservedWechatId = "",
                        inAppAccountSwitched = false,
                        cloneOrChooserActive = false,
                        visibleWindows = emptyList(),
                        hasUnexpectedNonWeChatOverlay = false,
                        observedActivity = "",
                    )
                } else {
                    svc.inspectUnreadEvidenceEnvironmentSnapshot(
                        wsSessionActive = AgentRuntime.wsState.value == WsConnState.REGISTERED &&
                            AgentRuntime.remoteActive.value,
                        personalJwtExpired = AgentRuntime.personalJwtExpired.value,
                        activeTaskRunning = overlayCoordinator.isTaskRunning() || AgentRuntime.isRunning.value,
                        hasActiveMediaProjection = hasActiveMediaProjection(),
                    )
                }
            },
            captureWindowTopBottom = { expectedWinId, beforeShotCheck ->
                val svc = AgentAccessibilityService.instance
                    ?: return@WeChatListUnreadEvidenceCoordinator WeChatListUnreadEvidenceCoordinator.WindowCaptureOutcome.Failure(
                        reason = WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.A11Y_DISABLED,
                        rejectedPreShot = true,
                    )
                val (errReason, crops) = svc.capturePrimaryWeChatWindowForUnreadEvidence(
                    expectedWindowId = expectedWinId,
                    overlayGate = floatingBall,
                    beforeShotCheck = beforeShotCheck,
                )
                if (errReason != null || crops == null) {
                    crops?.recycle()
                    WeChatListUnreadEvidenceCoordinator.WindowCaptureOutcome.Failure(
                        reason = errReason ?: WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.SCREENSHOT_UNAVAILABLE,
                        rejectedPreShot = errReason == WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.WINDOW_OR_FOCUS_CHANGED ||
                            errReason == WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.UNSUPPORTED_OS_VERSION ||
                            errReason == WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.UNSUPPORTED_LAYOUT_OR_ORIENTATION ||
                            errReason == WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.CAPABILITY_DENIED,
                    )
                } else {
                    val cropsLease = WeChatListUnreadEvidenceCoordinator.BitmapResourceLease {
                        crops.recycle()
                    }
                    WeChatListUnreadEvidenceCoordinator.WindowCaptureOutcome.Success(
                        WeChatListUnreadEvidenceCoordinator.CapturedWindowBands(
                            widthPx = crops.fullWidthPx,
                            heightPx = crops.fullHeightPx,
                            bottomPixelReader = { px, py -> crops.readBottomPixel(px, py) },
                            topOcrBlocksProvider = {
                                recognizeBitmapStripToFullWindowNorm(
                                    stripBitmap = crops.topCropBitmap,
                                    bitmapLease = cropsLease,
                                    stripTopOffsetPx = 0,
                                    fullWidthPx = crops.fullWidthPx,
                                    fullHeightPx = crops.fullHeightPx,
                                )
                            },
                            bottomOcrBlocksProvider = {
                                recognizeBitmapStripToFullWindowNorm(
                                    stripBitmap = crops.bottomCropBitmap,
                                    bitmapLease = cropsLease,
                                    stripTopOffsetPx = crops.bottomBandTopPx,
                                    fullWidthPx = crops.fullWidthPx,
                                    fullHeightPx = crops.fullHeightPx,
                                )
                            },
                            badgeCropOcrBlocksProvider = { roiNorm ->
                                recognizeBottomBadgeRoiCrop(
                                    bottomCrop = crops.bottomCropBitmap,
                                    cropsLease = cropsLease,
                                    bottomBandTopPx = crops.bottomBandTopPx,
                                    fullWidthPx = crops.fullWidthPx,
                                    fullHeightPx = crops.fullHeightPx,
                                    roiNorm = roiNorm,
                                )
                            },
                            release = { cropsLease.release() },
                        )
                    )
                }
            },
            recognizeBandsAndAnalyze = { bands ->
                val topBlocks = bands.topOcrBlocksProvider()
                val bottomBlocks = bands.bottomOcrBlocksProvider()
                val firstPass = WeChatListUnreadEvidenceAnalyzer.analyze(
                    widthPx = bands.widthPx,
                    heightPx = bands.heightPx,
                    topOcrBlocks = topBlocks,
                    bottomOcrBlocks = bottomBlocks,
                    bottomPixelReader = bands.bottomPixelReader,
                )
                val badgeRoI = firstPass.bottomBadgeRoINorm
                if (badgeRoI != null && firstPass.debugRecord.bottomBadgeValid) {
                    val badgeExtra = bands.badgeCropOcrBlocksProvider(badgeRoI)
                    if (badgeExtra.isNotEmpty()) {
                        WeChatListUnreadEvidenceAnalyzer.analyze(
                            widthPx = bands.widthPx,
                            heightPx = bands.heightPx,
                            topOcrBlocks = topBlocks,
                            bottomOcrBlocks = bottomBlocks,
                            bottomPixelReader = bands.bottomPixelReader,
                            badgeExtraOcrBlocks = badgeExtra,
                        )
                    } else {
                        firstPass
                    }
                } else {
                    firstPass
                }
            },
            onUiStateUpdated = { coordState ->
                if (::unreadReconcileRuntimeSync.isInitialized) {
                    unreadReconcileRuntimeSync.onCoordinatorUiStateUpdated(coordState)
                }
            },
            onDebugRecord = { rec ->
                if (com.touchlink.android.BuildConfig.DEBUG) {
                    AgentRuntime.log("UNREAD_EVIDENCE", rec.toSafeDebugLogString())
                }
            },
        )
        unreadExpiryScheduler = WeChatListUnreadEvidenceCoordinator.UnreadReconcileExpiryScheduler(
            scope = scope,
            pruneIfExpired = { expectedDiag, nowMs ->
                AgentRuntime.pruneExpiredUnreadReconcileDiagIfMatching(expectedDiag, nowMs)
            },
            onExpiredCleared = {},
            onExpiredDiagCleared = { expiredDiag ->
                if (::unreadReconcileRuntimeSync.isInitialized) {
                    unreadReconcileRuntimeSync.onExpiredDiagCleared(expiredDiag)
                }
            },
        )
        unreadReconcileRuntimeSync = UnreadReconcileRuntimeSync(
            scope = scope,
            a11yConnectedFlow = AgentAccessibilityService.connected,
            coordinator = unreadEvidenceCoordinator,
            scheduler = unreadExpiryScheduler,
            publishFloatingHint = { visible, checking, disclosure, resultText, stateSeq ->
                floatingBall.updateUnreadHint(
                    visible = visible,
                    checking = checking,
                    disclosure = disclosure,
                    resultText = resultText,
                    stateSeq = stateSeq,
                )
            },
        )
        unreadReconcileRuntimeSync.start()

        registerReceiver(
            screenLockReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
        )
        val bootStore = SettingsStore(applicationContext)
        WeChatIsolationController.syncSettings(bootStore.load())
        WeChatIsolationController.installPermanentVaultStore(
            load = { bootStore.loadPermanentVerificationVault() },
            save = { vault -> bootStore.savePermanentVerificationVault(vault) },
        )

        AgentAccessibilityService.eventListener = { eventType, payload ->
            wsClient.pushEvent(eventType, payload)
        }
        ensureChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            val store = SettingsStore(this)
            val saved = store.load()
            if (store.isRemoteHostingEnabled() && saved.deviceToken.isNotBlank()) {
                AgentRuntime.log("AGT", "检测到系统回收后重启服务，自动恢复远程托管")
                startRemoteHosting()
                return START_STICKY
            }
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_START_REMOTE -> startRemoteHosting()
            ACTION_RESUME_AFTER_BOOT -> {
                if (AgentRuntime.remoteActive.value || AgentRuntime.sessionActive.value) return START_STICKY
                if (!SettingsStore(this).bootResumeAllowed()) {
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                startRemoteHosting()
                restorePairedHardware()
            }
            ACTION_TEST_A11Y_IME_INPUT -> {
                val txt = intent.getStringExtra("text").orEmpty()
                val clr = intent.getBooleanExtra("clear", false)
                scope.launch {
                    val svc = com.touchlink.android.a11y.AgentAccessibilityService.instance
                    val r = if (svc == null) {
                        org.json.JSONObject().put("ok", false).put("reason", "a11y_instance_null")
                    } else {
                        svc.commitTextToFocusedInput(txt, clearExisting = clr)
                    }
                    android.util.Log.i("TouchLink", "[A11Y_IME] TEST_RESULT $r")
                }
            }
            ACTION_TEST_OCR_SEND_DRYRUN -> {
                val txt = intent.getStringExtra("text").orEmpty()
                scope.launch {
                    val svc = com.touchlink.android.a11y.AgentAccessibilityService.instance
                    if (svc == null || txt.isBlank()) {
                        android.util.Log.i("TouchLink", "[OCR_DRYRUN] skipped svcNull=${svc == null} txtBlank=${txt.isBlank()}")
                    } else {
                        try {
                            val contact = WeChatIsolationController.engine.getActiveVerifiedContact(System.currentTimeMillis())
                            val winId = contact?.windowId?.takeIf { it > 0 }
                                ?: (svc.getVisibleAppWindowMetas().singleOrNull()?.windowId ?: -1)
                            android.util.Log.i("TouchLink", "[OCR_DRYRUN] begin contact=${contact?.stableContactId} winId=$winId textLen=${txt.length}")
                            if (contact == null || winId <= 0) {
                                android.util.Log.i("TouchLink", "[OCR_DRYRUN] FAIL no active verified contact or window")
                            } else {
                                val action = org.json.JSONObject().put("text", txt).put("expected_stable_contact_id", contact.stableContactId)
                                val gdAct = WeChatIsolationController.engine.checkActionAllowed(action)
                                android.util.Log.i("TouchLink", "[OCR_DRYRUN] checkActionAllowed allowed=${gdAct.allowed} code=${gdAct.errorCode} src=${gdAct.source}")
                                val setRes = com.touchlink.android.wechat.WeChatVerifiedSendOcr.executeVerifiedOcrSetText(svc, null, action, verifyGuard = { null })
                                android.util.Log.i("TouchLink", "[OCR_DRYRUN] setRes ok=${setRes.ok} code=${setRes.errorCode} detail=${setRes.detail} ms=${setRes.latencyMs}")
                                val env = org.json.JSONObject()
                                val built = if (setRes.ok) {
                                    val gd = WeChatIsolationController.engine.checkScreenshotAllowed()
                                    com.touchlink.android.wechat.WeChatVerifiedSendOcr.captureAndBuildEnvelope(svc, null, env, gd, winId, contact)
                                } else false
                                val nodes = env.optJSONArray("nodes")
                                val nodeSummary = mutableListOf<String>()
                                var editBox: IntArray? = null
                                if (nodes != null) {
                                    for (i in 0 until nodes.length()) {
                                        val n = nodes.optJSONObject(i) ?: continue
                                        val b = n.optJSONArray("bounds")
                                        if (n.optString("cls") == "android.widget.EditText" && b != null && b.length() == 4) {
                                            editBox = intArrayOf(b.optInt(0), b.optInt(1), b.optInt(2), b.optInt(3))
                                        }
                                        nodeSummary.add("${n.optString("cls")}:${n.optString("text").take(48)}@${b?.let { "${it.optInt(0)},${it.optInt(1)},${it.optInt(2)},${it.optInt(3)}" }}")
                                    }
                                }
                                android.util.Log.i("TouchLink", "[OCR_DRYRUN] envelope built=$built nodes=$nodeSummary")
                                val tapX = editBox?.let { (it[0] + it[2]) / 2 } ?: 220
                                val tapY = editBox?.let { (it[1] + it[3]) / 2 } ?: 940
                                val tapped = svc.dispatchNormTap(tapX, tapY, durationMs = 80L)
                                kotlinx.coroutines.delay(1100L)
                                val cleared = setRes.ok && WeChatVerifiedSendOcr.clearDraftOnlyIfProvenOwnText(
                                    svc, winId, contact.stableContactId, contact.serverVerificationId, txt, System.currentTimeMillis(),
                                )
                                android.util.Log.i("TouchLink", "[OCR_DRYRUN] cleanup tapped=$tapped at=($tapX,$tapY) cleared=$cleared imeVisible=${svc.inspectImeVisibleForReconcile()}")
                                if (svc.inspectImeVisibleForReconcile()) {
                                    svc.performGlobalNamedAction("back")
                                    kotlinx.coroutines.delay(600L)
                                }
                                android.util.Log.i("TouchLink", "[OCR_DRYRUN] end imeVisible=${svc.inspectImeVisibleForReconcile()}")
                            }
                        } catch (t: Throwable) {
                            android.util.Log.w("TouchLink", "[OCR_DRYRUN] exception ${t::class.simpleName}: ${t.message}")
                        }
                    }
                }
            }
            ACTION_DIAG_OCR_STATE -> {
                val svc = com.touchlink.android.a11y.AgentAccessibilityService.instance
                val nowMs = System.currentTimeMillis()
                val guard = WeChatIsolationController.engine.checkScreenshotAllowed()
                val contact = WeChatIsolationController.engine.getActiveVerifiedContact(nowMs)
                val rep = WeChatIsolationController.evaluateCapabilities(this, svc != null)
                val metas = svc?.getVisibleAppWindowMetas().orEmpty()
                android.util.Log.i("TouchLink", "[DIAG_OCR] guard allowed=${guard.allowed} code=${guard.errorCode} src=${guard.source} win=${guard.observedWechatId} a11yCurPkg=${com.touchlink.android.a11y.AgentAccessibilityService.currentPackage.value}")
                android.util.Log.i("TouchLink", "[DIAG_OCR] contact=${contact?.stableContactId} srvIdBlank=${contact?.serverVerificationId.isNullOrBlank()} expired=${contact?.isServerReceiptExpired(nowMs)} winId=${contact?.windowId} proof=${contact?.sourceProof}")
                android.util.Log.i("TouchLink", "[DIAG_OCR] caps=${rep.capabilities} a11yOn=${svc != null} paused=${AgentRuntime.devicePaused.value}")
                android.util.Log.i("TouchLink", "[DIAG_OCR] metas=${metas.map { "pkg=${it.pkg} win=${it.windowId} foc=${it.isFocused} act=${it.isActive} dlg=${it.isDialog} rootOk=${it.rootReadable} osU=${it.osWindowUserMatchPrimary}" }}")
                android.util.Log.i("TouchLink", "[DIAG_OCR] liveDiag=${WeChatIsolationController.engine.formatLiveGuardDiagnostic(nowMs, svc?.getForegroundAppWindowMeta()?.third ?: -1, true)}")
            }
            ACTION_STOP_REMOTE -> stopRemoteHosting("用户停止远程托管")
            ACTION_ATTACH_PROJECTION -> attachProjectionForRemote(intent)
            ACTION_SELF_TEST -> runHybridSelfTest()
            ACTION_SHOW_BACKFILL_OVERLAY -> showBackfillFloatingBar()
            ACTION_RUN_A11Y_BACKFILL -> runA11ySingleChatBackfill(intent.getStringExtra(OneShotOcrConsentActivity.EXTRA_TARGET_CUSTOMER).orEmpty())
            ACTION_RUN_ONESHOT_OCR_BACKFILL -> runOneShotOcrBackfill(intent)
            ACTION_START_CONTACT_VERIFY -> startContactVerificationFromIntent(intent)
            ACTION_STEP_CONTACT_VERIFY -> runContactVerificationStep()
            ACTION_CANCEL_CONTACT_VERIFY -> {
                lastContactVerifyLaunchSpec.set(null)
                WeChatIsolationController.resetLiveForContactVerificationStart("已取消核验并停止旧实时接待会话")
                scopedVerifyCoordinator.cancelOrInvalidate(
                    reasonCode = "CONTINUITY_CANCELLED",
                    reasonZh = "已取消客户连续核验，可重新发起核验",
                    clearPendingFlow = true,
                )
            }
            ACTION_ENABLE_LIVE_RECEPTION -> enableLiveReceptionFromUser(explicitBottomConfirmTap = false)
            ACTION_DISABLE_LIVE_RECEPTION -> disableLiveReceptionFromUser()
            ACTION_RESUME_LIVE_AFTER_EXPIRY -> {
                val priorAnchor = intent.getStringExtra(EXTRA_PRIOR_TAIL_ANCHOR).orEmpty().trim()
                if (priorAnchor.isNotBlank()) {
                    launchUserConsentedOneShotOcr("live_resume", priorAnchor)
                } else {
                    reportOcrLaunchError("live_resume", "缺少 prior_tail_anchor 参数，无法定位中断前基线锚点", "RESUME_ANCHOR_INVALID")
                }
            }
            ACTION_RETRY_LIVE_RECEPTION -> {
                if (AgentRuntime.wsState.value == WsConnState.REGISTERED) {
                    val resumed = WeChatIsolationController.liveEngine.resumeForManualRetry()
                    AgentRuntime.setWechatLiveState(resumed)
                    reportLiveOverlay(resumed)
                    if (resumed.status == LiveReceptionStatus.ACTIVE && resumed.sessionToken > 0L) {
                        liveFlushCoordinator.launchFlush(scope, resumed.sessionToken)
                    }
                }
            }
            ACTION_STOP_TASK -> handleEmergencyStop("用户停止当前任务")
            ACTION_CLOSE_SESSION -> closeFullSession("已关闭全部待命会话")
            ACTION_INIT_SESSION -> initLocalSession(intent)
            ACTION_START_LOCAL_HYBRID -> {
                val goal = intent.getStringExtra(EXTRA_GOAL).orEmpty().trim()
                if (goal.isNotBlank()) {
                    startInForeground("本机混合 Agent 运行中", withMediaProjection = capture.isActive())
                    startLocalHybridLoop(goal)
                }
            }
            ACTION_RUN_TASK -> {
                val goal = intent.getStringExtra(EXTRA_GOAL).orEmpty().trim()
                if (goal.isNotBlank()) {
                    startInForeground("本机混合 Agent 运行中", withMediaProjection = capture.isActive())
                    startLocalHybridLoop(goal)
                }
            }
        }
        return START_STICKY
    }

    private fun restorePairedHardware() {
        val ble = AgentRuntime.ble(this)
        val target = ble.lastPairedAddress() ?: return
        scope.launch(Dispatchers.Main) {
            repeat(12) {
                if (!AgentRuntime.remoteActive.value || AgentRuntime.devicePaused.value ||
                    ble.state.value != BleConnState.DISCONNECTED || ble.lastPairedAddress() != target
                ) return@launch
                if (ble.bluetoothEnabled() && hasBluetoothConnectPermission()) {
                    ble.reconnectBonded(target)
                    return@launch
                }
                delay(1500)
            }
        }
    }

    private fun startRemoteHosting() {
        val store = SettingsStore(this)
        store.setRemoteHostingEnabled(true)
        val settings = store.load()
        WeChatIsolationController.syncSettings(settings)
        WeChatIsolationController.refreshSystemProbe(this)
        AgentRuntime.setDevicePaused(false)
        startInForeground(
            content = "Server 托管待命 (${settings.deviceId})",
            withMediaProjection = hasActiveMediaProjection(),
        )
        AgentRuntime.setRemoteActive(true)
        AgentRuntime.setStatus("远程托管中 (${settings.deviceId})")
        val hasTarget = settings.wechatBackfillTargetCustomer.isNotBlank() ||
            WeChatIsolationController.effectiveBoundWechatId(settings).isNotBlank()
        val render = overlayCoordinator.onStandbyShow(
            title = "灵指 · 自动值守中",
            subtitle = "新来信与经理指令均自动识别处理",
            showBackfillActions = hasTarget,
            liveActive = WeChatIsolationController.liveEngine.isActive(),
        )
        if (render != null) {
            mainHandler.post { applyOverlayRenderState(render) }
        }
        wsClient.start(settings)
        startAutoDutyWatcher()
    }

    internal fun refreshManagedStandbyOverlayIfNeeded() {
        if (!AgentRuntime.remoteActive.value || WeChatIsolationController.liveEngine.isActive()) return
        val settings = SettingsStore(this).load()
        val hasTarget = settings.wechatBackfillTargetCustomer.isNotBlank() ||
            WeChatIsolationController.effectiveBoundWechatId(settings).isNotBlank()
        if (!hasTarget) return
        val render = overlayCoordinator.onStandbyShow(
            title = "TouchLink · 灵指 · 托管",
            subtitle = if (settings.wechatBackfillTargetCustomer.isNotBlank()) {
                "实时接待与补收就绪"
            } else {
                "点击急停 / 打开面板"
            },
            showBackfillActions = true,
            liveActive = false,
        )
        if (render != null) {
            mainHandler.post { applyOverlayRenderState(render) }
        }
    }

    private fun showBackfillFloatingBar() {
        val settings = SettingsStore(this).load()
        WeChatIsolationController.syncSettings(settings)
        WeChatIsolationController.refreshSystemProbe(this)
        startInForeground(
            content = if (AgentRuntime.remoteActive.value) "服务已连接 · 微信实时接待就绪" else "微信实时接待悬浮条就绪",
            withMediaProjection = hasActiveMediaProjection(),
        )
        val verifiedLabel = if (AgentRuntime.wechatPrimaryVerified.value) {
            "主微信已核验 · 进目标私聊点核验"
        } else {
            "步骤1：请先在主微信打开「我」页"
        }
        val render = overlayCoordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = verifiedLabel,
            showBackfillActions = true,
            liveActive = WeChatIsolationController.liveEngine.isActive(),
            isShow = true,
        )
        if (render != null) {
            mainHandler.post { applyOverlayRenderState(render) }
        }
    }

    private fun runA11ySingleChatBackfill(explicitTarget: String) {
        liveBottomConfirmSlot.clear()
        val settings = SettingsStore(this).load()
        val bindingSnapshot = WeChatIsolationController.captureBindingSnapshot(settings)
        val targetCustomer = explicitTarget.trim().ifBlank { settings.wechatBackfillTargetCustomer.trim() }
        val expectedWechatId = WeChatIsolationController.effectiveBoundWechatId(settings)
        bindingSnapshot.validationError()?.let { (code, reason) ->
            reportBackfillOutcome("$code: $reason", isError = true)
            return
        }

        scope.launch {
            val svc = AgentAccessibilityService.instance
            if (svc == null) {
                val msg = "无障碍服务未开启，无法读取当前微信私聊内容"
                reportBackfillOutcome(msg, isError = true)
                return@launch
            }
            val (windowInput, decision) = svc.captureRawWeChatTreeForUserBackfill()
            val dedupKeys = WeChatIsolationController.engine.snapshotBackfillDedupKeys()
            val priorViewports = WeChatIsolationController.engine.snapshotBackfillViewports()
            val rawVerifiedContact = WeChatIsolationController.engine.getVerifiedContactForCustomer(
                customerName = targetCustomer,
                nowMs = windowInput.nowMs,
            )
            val verifiedContact = rawVerifiedContact?.takeIf { it.matchesBindingSnapshot(bindingSnapshot) }
            val extract = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
                input = windowInput,
                targetCustomerName = targetCustomer,
                guardDecision = decision,
                expectedWechatId = expectedWechatId,
                alreadyCapturedKeys = dedupKeys,
                verifiedContact = verifiedContact,
                priorViewportsByScope = priorViewports,
                bindingSnapshot = bindingSnapshot,
            )
            if (!extract.ok) {
                val safeMsg = WeChatPrivacySanitizer.redactStrictWeChatMessage(extract.errorReasonZh)
                reportBackfillOutcome("${extract.errorCode}: $safeMsg", isError = true)
                return@launch
            }
            val (_, winId) = svc.getActiveWeChatWindowMeta()
            submitVerifiedBackfill(
                extract = extract,
                captureConsentMode = "a11y_visible",
                windowId = winId,
                verifiedContact = verifiedContact,
            )
        }
    }

    private fun launchUserConsentedOneShotOcr(
        ocrMode: String,
        targetCustomer: String,
        explicitBottomConfirmTap: Boolean = false,
        expectedBottomConfirmContact: com.touchlink.android.wechat.VerifiedContactSession? = null,
    ) {
        // Collapse the floating bar before starting user-consented screen capture so it never
        // occludes WeChat bubbles or appears as an extra overlay window during authorization.
        floatingBall.hide()
        liveBottomConfirmSlot.clear()
        val svc = AgentAccessibilityService.instance
        if (svc == null) {
            val msg = "请先开启无障碍服务，再使用单次本机识字"
            reportOcrLaunchError(ocrMode, msg, "A11Y_DISABLED")
            return
        }
        if (!svc.isDeviceInteractiveAndUnlocked()) {
            val msg = "屏幕已锁定或熄屏，请解锁后再执行本机识字"
            reportOcrLaunchError(ocrMode, msg, "SCREEN_LOCKED")
            return
        }
        // Android 14+ zero-popup path: capture the single verified primary WeChat window directly
        // via AccessibilityService.takeScreenshotOfWindow instead of launching a MediaProjection dialog!
        if (WeChatOcrChatNavigator.canUseSilentWindowOcr(svc)) {
            runSilentWindowOcrDirect(
                svc = svc,
                ocrMode = ocrMode,
                targetCustomer = targetCustomer,
                explicitBottomConfirmTap = explicitBottomConfirmTap,
            )
            return
        }
        val (pre, _) = refreshPrimaryGuardFromLivePrecondition(svc)
        if (!pre.ok) {
            reportOcrLaunchError(ocrMode, "${pre.errorCode}: ${pre.reasonZh}", pre.errorCode)
            return
        }
        var capturedFlowId = ""
        val capturedEpoch = WeChatIsolationController.engine.currentContactVerificationEpoch()
        if (ocrMode == "verify_step") {
            val blocked = WeChatIsolationController.engine.expirePendingContactVerificationIfNeeded()
            if (blocked != null) {
                WeChatIsolationController.updateContactRuntimeState(blocked)
                handleContactVerificationResult(blocked)
                showVerificationReceipt(blocked.step, blocked.errorCode)
                return
            }
            capturedFlowId = WeChatIsolationController.engine.currentPendingVerificationFlowId()
        }
        WeChatIsolationController.beginOcrConsentSuspension(
            expectedWindowId = pre.windowId,
            ocrMode = ocrMode,
        )
        floatingBall.hide()
        val pendingSid = WeChatIsolationController.currentPendingConsentSessionId()
        if (ocrMode == "live_baseline" &&
            explicitBottomConfirmTap &&
            expectedBottomConfirmContact != null &&
            pendingSid > 0L &&
            pre.windowId > 0
        ) {
            val currentContact = WeChatIsolationController.engine.getActiveVerifiedContact()
            val sameContact = currentContact != null &&
                currentContact.primaryWechatId == expectedBottomConfirmContact.primaryWechatId &&
                currentContact.stableContactId == expectedBottomConfirmContact.stableContactId &&
                currentContact.serverVerificationId == expectedBottomConfirmContact.serverVerificationId &&
                currentContact.verifiedAtMs == expectedBottomConfirmContact.verifiedAtMs
            if (sameContact &&
                WeChatIsolationController.liveEngine.isAwaitingLatestBottomConfirmFor(currentContact, pre.windowId)
            ) {
                liveBottomConfirmSlot.arm(
                    PendingLiveBottomConfirmTicket(
                        consentSessionId = pendingSid,
                        ocrMode = ocrMode,
                        verificationEpoch = capturedEpoch,
                        windowId = pre.windowId,
                        primaryWechatId = currentContact.primaryWechatId,
                        stableContactId = currentContact.stableContactId,
                        serverVerificationId = currentContact.serverVerificationId,
                        liveSessionEpoch = WeChatIsolationController.currentSessionEpoch(),
                        scrollBlockAtMs = WeChatIsolationController.liveEngine.currentHistoryScrollBlockAtMs(),
                        explicitUserBottomConfirmTap = true,
                    )
                )
            }
        }
        if ((ocrMode == "live_baseline" || ocrMode == "live_increment" || ocrMode == "live_resume" || ocrMode == "operator_command") && pendingSid > 0L) {
            preResultMonitorSlot.replaceAndTrack(pendingSid) {
                scope.launch {
                    runBoundedLivePreResultConsentMonitor(
                        controller = WeChatIsolationController,
                        isUnlocked = {
                            AgentAccessibilityService.instance?.isDeviceInteractiveAndUnlocked() == true
                        },
                        preconditionProvider = {
                            AgentAccessibilityService.instance?.capturePreResultWindowProbeSample()
                                ?: AgentAccessibilityService.OcrWindowPrecondition(
                                    ok = false,
                                    errorCode = "A11Y_DISABLED",
                                    reasonZh = "无障碍服务未开启",
                                )
                        },
                        expectedConsentSessionId = pendingSid,
                        expectedFlowId = capturedFlowId,
                        expectedVerificationEpoch = capturedEpoch,
                    )
                }
            }
        } else if (ocrMode == "live_baseline" || ocrMode == "live_increment" || ocrMode == "live_resume" || ocrMode == "operator_command") {
            preResultMonitorSlot.cancelAll()
        }
        try {
            startActivity(
                OneShotOcrConsentActivity.createLaunchIntent(
                    context = this,
                    ocrMode = ocrMode,
                    targetCustomer = targetCustomer,
                    expectedFlowId = capturedFlowId,
                    expectedVerificationEpoch = capturedEpoch,
                    expectedConsentSessionId = pendingSid,
                )
            )
        } catch (_: RuntimeException) {
            liveBottomConfirmSlot.clearIfMatches(pendingSid)
            preResultMonitorSlot.cancelIfMatches(pendingSid)
            WeChatIsolationController.cancelOcrConsentSuspensionIfMatching(
                expectedConsentSessionId = pendingSid,
                expectedFlowId = capturedFlowId,
                expectedVerificationEpoch = capturedEpoch,
            )
            reportOcrLaunchError(
                ocrMode,
                "未能打开授权弹窗，请重试",
                "OCR_CONSENT_LAUNCH_FAILED",
                expectedConsentSessionId = pendingSid,
            )
        }
    }

    fun notifyOneShotOcrCancelled(
        ocrMode: String,
        message: String,
        expectedConsentSessionId: Long = -1L,
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
    ) {
        val superseded = WeChatIsolationController.engine.isOcrConsentSupersededByNewerSession(
            expectedFlowId = expectedFlowId,
            expectedVerificationEpoch = expectedVerificationEpoch,
            expectedConsentSessionId = expectedConsentSessionId,
        )
        val isLive = ocrMode == "live_baseline" || ocrMode == "live_increment" || ocrMode == "live_resume" || ocrMode == "operator_command"
        if (isLive) {
            preResultMonitorSlot.cancelIfMatches(
                expectedConsentSessionId = expectedConsentSessionId,
                superseded = superseded,
            )
            if (superseded || (expectedConsentSessionId <= 0L && preResultMonitorSlot.currentSessionId() > 0L)) {
                return
            }
        } else if (superseded) {
            return
        }
        liveBottomConfirmSlot.clearIfMatches(expectedConsentSessionId)
        reportOcrLaunchError(
            ocrMode,
            message,
            "OCR_CONSENT_CANCELLED",
            expectedConsentSessionId = expectedConsentSessionId,
        )
    }

    private fun classifySafeOcrFailure(t: Throwable): Pair<String, String> {
        if (t is LocalScreenOcrCapture.OcrCaptureException) {
            return t.errorCode to "${t.errorCode}: ${t.reasonZh}"
        }
        val raw = t.message.orEmpty().trim()
        val colonIdx = raw.indexOf(':')
        if (colonIdx in 1..40) {
            val candidateCode = raw.substring(0, colonIdx).trim()
            if (candidateCode in SAFE_OCR_THROWABLE_CODES) {
                val safeMsg = WeChatPrivacySanitizer.redactStrictWeChatMessage(raw)
                return candidateCode to safeMsg
            }
        }
        return "OCR_RECOGNITION_FAILED" to "OCR_RECOGNITION_FAILED: 本机屏幕识字失败，请重试"
    }

    private fun reportOcrLaunchError(
        ocrMode: String,
        msg: String,
        errorCode: String = "",
        expectedConsentSessionId: Long = -1L,
    ) {
        val resolvedCode = errorCode.ifBlank {
            val idx = msg.indexOf(':')
            if (idx in 1..40) msg.substring(0, idx).trim() else "PRECONDITION_FAILED"
        }
        val formattedMsg = if (resolvedCode.isNotBlank() && !msg.startsWith("$resolvedCode:")) {
            "$resolvedCode: $msg"
        } else {
            msg
        }
        when (ocrMode) {
            "verify_step" -> {
                val diag = WeChatIsolationController.engine.lastOcrConsentDiagnosticSummary()
                AgentRuntime.log("VFY", "单次核验未完成 code=$resolvedCode $diag")
                AgentRuntime.setWechatContactVerifyStatus(
                    WeChatPrivacySanitizer.redactStrictWeChatMessage(formattedMsg)
                )
                showVerificationReceipt("blocked", resolvedCode)
            }
            "operator_command" -> {
                reportOperatorOverlay("经理指令识字未完成", WeChatPrivacySanitizer.redactStrictWeChatMessage(formattedMsg))
            }
            "live_baseline", "live_increment", "live_resume" -> {
                if (expectedConsentSessionId > 0L) {
                    liveBottomConfirmSlot.clearIfMatches(expectedConsentSessionId)
                } else if (ocrMode == "live_baseline") {
                    liveBottomConfirmSlot.clear()
                }
                if (com.touchlink.android.BuildConfig.DEBUG) {
                    val guardDiag = WeChatIsolationController.engine.formatLiveGuardDiagnostic()
                    if (guardDiag.isNotBlank()) {
                        AgentRuntime.log("LIVE", guardDiag)
                    }
                    val attrDiag = WeChatIsolationController.engine.formatLiveGuardAttributionDiagnostic()
                    if (attrDiag.isNotBlank()) {
                        AgentRuntime.log("LIVE", attrDiag)
                    }
                    val timingDiag = WeChatIsolationController.engine.formatLiveTimingDiagnostic()
                    if (timingDiag.isNotBlank()) {
                        AgentRuntime.log("LIVE_TIMING", timingDiag)
                    }
                }
                val curContact = WeChatIsolationController.engine.getActiveVerifiedContact()
                val res = com.touchlink.android.wechat.LiveReceptionStepResult(
                    status = WeChatIsolationController.liveEngine.getStatus(),
                    errorCode = resolvedCode,
                    messageZh = formattedMsg,
                    awaitingBottomConfirm = WeChatIsolationController.liveEngine.isAwaitingLatestBottomConfirmFor(
                        contactSession = curContact,
                        windowId = curContact?.windowId ?: -1,
                        requirePositiveWindowId = false,
                    ),
                )
                AgentRuntime.setWechatLiveState(res)
                reportLiveOverlay(res)
            }
            else -> reportBackfillOutcome(formattedMsg, isError = true)
        }
    }

    private fun runOneShotOcrBackfill(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        @Suppress("DEPRECATION")
        val projData = intent.getParcelableExtra<Intent>(EXTRA_PROJECTION_DATA)
        val ocrMode = intent.getStringExtra(OneShotOcrConsentActivity.EXTRA_OCR_MODE).orEmpty().ifBlank { "chat" }
        val expectedFlowId = intent.getStringExtra(OneShotOcrConsentActivity.EXTRA_EXPECTED_FLOW_ID).orEmpty()
        val expectedEpoch = intent.getLongExtra(OneShotOcrConsentActivity.EXTRA_EXPECTED_VERIFICATION_EPOCH, -1L)
        val expectedConsentSessionId = intent.getLongExtra(EXTRA_CONSENT_SESSION_ID, -1L)
        val launchedConsentSessionId = intent.getLongExtra(
            OneShotOcrConsentActivity.EXTRA_EXPECTED_CONSENT_SESSION_ID,
            -1L,
        )
        val callbackSessionId = if (expectedConsentSessionId > 0L) expectedConsentSessionId else launchedConsentSessionId
        val isLiveOcrMode = ocrMode == "live_baseline" || ocrMode == "live_increment" || ocrMode == "live_resume" || ocrMode == "operator_command"
        val supersededByNewerSession = WeChatIsolationController.engine.isOcrConsentSupersededByNewerSession(
            expectedFlowId = expectedFlowId,
            expectedVerificationEpoch = expectedEpoch,
            expectedConsentSessionId = callbackSessionId,
        ) || (isLiveOcrMode && callbackSessionId <= 0L && preResultMonitorSlot.currentSessionId() > 0L)
        if (supersededByNewerSession) {
            if (isLiveOcrMode) {
                preResultMonitorSlot.cancelIfMatches(
                    expectedConsentSessionId = callbackSessionId,
                    superseded = true,
                )
            }
            return
        }
        if (isLiveOcrMode) {
            preResultMonitorSlot.cancelIfMatches(
                expectedConsentSessionId = callbackSessionId,
                superseded = false,
            )
        }
        if (ocrMode != "live_baseline") {
            liveBottomConfirmSlot.clear()
        }
        if (projData == null) {
            liveBottomConfirmSlot.clearIfMatches(callbackSessionId)
            WeChatIsolationController.cancelOcrConsentSuspensionIfMatching(
                reasonZh = "OCR_CONSENT_CANCELLED: 缺少单次屏幕识字授权，请重试",
                errorCode = "OCR_CONSENT_CANCELLED",
                expectedConsentSessionId = callbackSessionId,
                expectedFlowId = expectedFlowId,
                expectedVerificationEpoch = expectedEpoch,
            )
            reportOcrLaunchError(
                ocrMode,
                "OCR_CONSENT_CANCELLED: 缺少单次屏幕识字授权，请重试",
                "OCR_CONSENT_CANCELLED",
                expectedConsentSessionId = callbackSessionId,
            )
            return
        }
        if (isLiveOcrMode && (expectedConsentSessionId <= 0L ||
                !WeChatIsolationController.noteLiveOcrForegroundServiceEntered(
                    expectedConsentSessionId = expectedConsentSessionId,
                    ocrMode = ocrMode,
                    expectedFlowId = expectedFlowId,
                    expectedVerificationEpoch = expectedEpoch,
                ))
        ) {
            liveBottomConfirmSlot.clearIfMatches(callbackSessionId)
            if (!WeChatIsolationController.engine.isOcrConsentSupersededByNewerSession(
                    expectedFlowId = expectedFlowId,
                    expectedVerificationEpoch = expectedEpoch,
                    expectedConsentSessionId = callbackSessionId,
                )
            ) {
                reportOcrLaunchError(
                    ocrMode,
                    "OCR_CONSENT_MISMATCH: 单次授权会话无效或已失效，请重试",
                    "OCR_CONSENT_MISMATCH",
                    expectedConsentSessionId = callbackSessionId,
                )
            }
            return
        }
        val settings = SettingsStore(this).load()
        WeChatIsolationController.syncSettings(settings)
        val targetCustomer = WeChatContactVerifyTargetHelper.ocrTargetForMode(
            ocrMode = ocrMode,
            explicitExtraTarget = intent.getStringExtra(OneShotOcrConsentActivity.EXTRA_TARGET_CUSTOMER),
            persistedBackfillTarget = settings.wechatBackfillTargetCustomer,
        )
        val expectedWechatId = WeChatIsolationController.effectiveBoundWechatId(settings)

        // Android 14+ requires FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION before getMediaProjection()
        startInForeground("单次屏幕识字处理中...", withMediaProjection = true)
        if (ocrMode == "verify_step") {
            reportVerifyOverlay("正在本机识字")
        }

        val previousReceipt = AgentRuntime.lastVerificationReceipt.value
        val requireActiveConsent = ocrMode != "me_tab"
        scope.launch {
            try {
                if (isLiveOcrMode && WeChatIsolationController.engine.isOcrConsentSupersededBySessionId(expectedConsentSessionId)) {
                    return@launch
                }
                var capturedPreWinId = -1
                val preCheckCounter = AtomicInteger(0)
                val runCapture: suspend (Long, (() -> Unit)?) -> List<com.touchlink.android.wechat.OcrLineBlock> = { settleMs, stopCompanionProbe ->
                    LocalScreenOcrCapture.captureSingleFrameAndRecognize(
                        context = this@AgentForegroundService,
                        resultCode = resultCode,
                        projectionData = projData,
                        settleDelayMs = settleMs,
                        beforeCaptureCheck = {
                            val preIdx = preCheckCounter.incrementAndGet()
                            val preSite = if (preIdx == 1) {
                                WeChatGuardEngine.LiveTimingSite.BEFORE_CAPTURE_1
                            } else {
                                WeChatGuardEngine.LiveTimingSite.BEFORE_CAPTURE_2
                            }
                            val svc = AgentAccessibilityService.instance
                                ?: run {
                                    if (!WeChatIsolationController.engine.isOcrConsentSupersededBySessionId(expectedConsentSessionId)) {
                                        WeChatIsolationController.engine.recordCaptureCheckFailureIfNeeded(
                                            reason = "A11Y_DISABLED",
                                            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                                            timingSite = preSite,
                                        )
                                    }
                                    throw IllegalStateException("A11Y_DISABLED: 无障碍服务未开启，已中止本机识字")
                                }
                            if (ocrMode == "verify_step") {
                                val tWait0 = System.currentTimeMillis()
                                var attempts = 0
                                while (System.currentTimeMillis() - tWait0 < 10_000L) {
                                    attempts++
                                    val probe = svc.evaluateOcrWindowPrecondition()
                                    val expId = WeChatIsolationController.engine.currentPendingConsentExpectedWindowIdReadOnly()
                                    val single = probe.visibleWindows.singleOrNull()
                                    val sameExpectedUnreadable = !probe.ok && expId > 0 && (
                                        (single != null && !single.rootReadable && single.windowId == expId &&
                                            !WeChatInAppAccountDetector.hasCloneTitleMarker(single.windowTitle)) ||
                                        (probe.visibleWindows.isEmpty() && probe.pkg.isBlank())
                                    )
                                    if (probe.ok) break
                                    if (!sameExpectedUnreadable) break
                                    Thread.sleep(300)
                                }
                                if (attempts > 1) {
                                    AgentRuntime.log("VFY", "verify_step 截屏前等待微信窗口可读结束 attempts=$attempts costMs=${System.currentTimeMillis() - tWait0}")
                                }
                            }
                            val (pre, _) = evaluateAndConfirmOcrWindowPrecondition(
                                preconditionProvider = { svc.evaluateOcrWindowPrecondition() },
                                isUnlocked = { svc.isDeviceInteractiveAndUnlocked() },
                                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                                timingSite = preSite,
                                expectedWindowId = capturedPreWinId,
                                expectedFlowId = expectedFlowId,
                                expectedVerificationEpoch = expectedEpoch,
                                expectedConsentSessionId = if (isLiveOcrMode) expectedConsentSessionId else -1L,
                                expectedOcrMode = if (isLiveOcrMode) ocrMode else "",
                                mismatchMessage = "WINDOW_CONTEXT_CHANGED: 截屏前微信窗口已切换，已中止本机识字",
                                requireActiveConsent = requireActiveConsent,
                            )
                            if (pre.windowId > 0) {
                                capturedPreWinId = pre.windowId
                            }
                        },
                        afterCaptureCheck = {
                            stopCompanionProbe?.invoke()
                            val svc = AgentAccessibilityService.instance
                                ?: run {
                                    if (!WeChatIsolationController.engine.isOcrConsentSupersededBySessionId(expectedConsentSessionId)) {
                                        WeChatIsolationController.engine.recordCaptureCheckFailureIfNeeded(
                                            reason = "A11Y_DISABLED",
                                            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE,
                                            timingSite = WeChatGuardEngine.LiveTimingSite.AFTER_CAPTURE,
                                        )
                                    }
                                    throw IllegalStateException("A11Y_DISABLED: 无障碍服务已断开，已中止本机识字")
                                }
                            evaluateAndConfirmOcrWindowPrecondition(
                                preconditionProvider = { svc.evaluateOcrWindowPrecondition() },
                                isUnlocked = { svc.isDeviceInteractiveAndUnlocked() },
                                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE,
                                timingSite = WeChatGuardEngine.LiveTimingSite.AFTER_CAPTURE,
                                expectedWindowId = capturedPreWinId,
                                expectedFlowId = expectedFlowId,
                                expectedVerificationEpoch = expectedEpoch,
                                expectedConsentSessionId = if (isLiveOcrMode) expectedConsentSessionId else -1L,
                                expectedOcrMode = if (isLiveOcrMode) ocrMode else "",
                                mismatchMessage = "WINDOW_CONTEXT_CHANGED: 截屏期间微信窗口已切换，已丢弃画面",
                                requireActiveConsent = requireActiveConsent,
                            )
                        },
                        overlayGate = floatingBall,
                        recheckMeId = ocrMode == "me_tab" || ocrMode == "verify_step",
                        preservePartialOnTimeout = isLiveOcrMode,
                        contrastConflictRecheck = isLiveOcrMode,
                    )
                }
                val blocks = if (isLiveOcrMode) {
                    runBoundedLiveTransientSettleAndCapture(
                        controller = WeChatIsolationController,
                        isUnlocked = {
                            AgentAccessibilityService.instance?.isDeviceInteractiveAndUnlocked() == true
                        },
                        preconditionProvider = {
                            AgentAccessibilityService.instance?.evaluateOcrWindowPrecondition()
                                ?: AgentAccessibilityService.OcrWindowPrecondition(
                                    ok = false,
                                    errorCode = "A11Y_DISABLED",
                                    reasonZh = "无障碍服务未开启，已中止本机识字",
                                )
                        },
                        expectedConsentSessionId = expectedConsentSessionId,
                        ocrMode = ocrMode,
                        expectedFlowId = expectedFlowId,
                        expectedVerificationEpoch = expectedEpoch,
                    ) { stopCompanionProbe ->
                        runCapture(0L, stopCompanionProbe)
                    }
                } else {
                    runCapture(550L, null)
                }
                val svc = AgentAccessibilityService.instance
                if (svc == null) {
                    if (!WeChatIsolationController.engine.isOcrConsentSupersededBySessionId(expectedConsentSessionId)) {
                        liveBottomConfirmSlot.clearIfMatches(expectedConsentSessionId)
                        WeChatIsolationController.cancelOcrConsentSuspension()
                        reportOcrLaunchError(
                            ocrMode,
                            "A11Y_DISABLED: 无障碍服务已断开，已中止本机识字",
                            expectedConsentSessionId = expectedConsentSessionId,
                        )
                    }
                    return@launch
                }
                val (postCheck, _) = evaluateAndConfirmOcrWindowPrecondition(
                    preconditionProvider = { svc.evaluateOcrWindowPrecondition() },
                    isUnlocked = { svc.isDeviceInteractiveAndUnlocked() },
                    triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.POST_CAPTURE_CHECK,
                    timingSite = WeChatGuardEngine.LiveTimingSite.POST_CAPTURE_CHECK,
                    expectedWindowId = capturedPreWinId,
                    expectedFlowId = expectedFlowId,
                    expectedVerificationEpoch = expectedEpoch,
                    expectedConsentSessionId = if (isLiveOcrMode) expectedConsentSessionId else -1L,
                    expectedOcrMode = if (isLiveOcrMode) ocrMode else "",
                    mismatchMessage = "WINDOW_CONTEXT_CHANGED: 识别期间微信窗口已切换，已中止处理",
                    requireActiveConsent = requireActiveConsent,
                )
                val fgPkg = postCheck.pkg
                val winTitle = postCheck.windowTitle
                val winId = postCheck.windowId
                val restored = WeChatIsolationController.restoreOcrConsentIfMatching(
                    pkg = fgPkg,
                    windowTitle = winTitle,
                    windowId = winId,
                    osWindowUserMatchPrimary = postCheck.osWindowUserMatchPrimary,
                    visibleWindows = postCheck.visibleWindows,
                )

                if (ocrMode == "me_tab") {
                    val meRes = WeChatChatBackfillVerifier.verifyMeTabFromOcr(blocks, expectedWechatId)
                    if (!meRes.ok) {
                        val safeErr = WeChatPrivacySanitizer.redactStrictWeChatMessage(meRes.reasonZh)
                        reportBackfillOutcome("${meRes.errorCode}: $safeErr", isError = true)
                        return@launch
                    }
                    val decision = WeChatIsolationController.engine.verifyPrimaryFromLocalOcr(
                        observedWechatId = meRes.observedWechatId,
                        windowId = winId,
                    )
                    WeChatIsolationController.updateRuntimeVerification(decision)
                    if (!decision.allowed) {
                        val safeErr = WeChatPrivacySanitizer.redactStrictWeChatMessage(decision.reasonZh)
                        reportBackfillOutcome("${decision.errorCode}: $safeErr", isError = true)
                        return@launch
                    }
                    val okMsg = "主微信本人已核验，下一步打开目标私聊点「核验」或「补收」"
                    reportBackfillOutcome(okMsg, isError = false)
                    return@launch
                }

                if (ocrMode == "verify_step") {
                    val diag = WeChatIsolationController.engine.lastOcrConsentDiagnosticSummary()
                    AgentRuntime.log("VFY", "核验授权恢复 restored=$restored primary=${WeChatIsolationController.engine.isOcrPrimaryVerified()} $diag")
                    val windowInput = com.touchlink.android.wechat.WindowObservationInput(
                        pkg = fgPkg,
                        windowTitle = winTitle,
                        windowId = winId,
                        nodeCount = 0,
                        nodes = emptyList(),
                        visibleWindows = postCheck.visibleWindows,
                        sampleGuardNowInsideLock = true,
                    )
                    val res = WeChatIsolationController.onOcrContactVerificationStep(
                        ocrBlocks = blocks,
                        windowInput = windowInput,
                        explicitOneTimeUserConsent = true,
                        expectedFlowId = expectedFlowId,
                        expectedVerificationEpoch = expectedEpoch,
                    )
                    if (!res.ok) showVerificationReceipt(res.step, res.errorCode)
                    if (res.errorCode == "NOT_ME_TAB_SCREEN") {
                        AgentRuntime.log("VFY", "我页判定 code=${WeChatChatBackfillVerifier.meTabRejectionCode(blocks)}")
                    }
                    if (res.step == "need_primary_me_tab" && res.errorCode == "OCR_LOW_CONFIDENCE") {
                        AgentRuntime.log("VFY", "我页判定 code=${WeChatChatBackfillVerifier.meConfidenceCode(blocks)}")
                    }
                    AgentRuntime.log("VFY", "单次核验 step=${res.step} code=${res.errorCode.ifBlank { "OK" }}")
                    return@launch
                }

                if (ocrMode == "live_baseline" || ocrMode == "live_increment" || ocrMode == "live_resume" || ocrMode == "operator_command") {
                    val detectedChat = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(blocks)
                    if (detectedChat.isPrivateChat && !detectedChat.isGroup && detectedChat.chatTitle.isNotBlank()) {
                        val preferredRole = if (ocrMode == "operator_command") ContactVerificationRole.MANAGER else ContactVerificationRole.CUSTOMER
                        WeChatIsolationController.engine.activatePermanentContactByChatTitleOnSoleWindow(
                            chatTitle = detectedChat.chatTitle,
                            windowId = winId,
                            osWindowUserMatchPrimary = postCheck.osWindowUserMatchPrimary,
                            visibleWindows = postCheck.visibleWindows,
                            preferredRole = preferredRole,
                        )
                        WeChatIsolationController.updateRuntimeVerification(
                            WeChatIsolationController.engine.checkScreenshotAllowed()
                        )
                    }
                    val windowInput = com.touchlink.android.wechat.WindowObservationInput(
                        pkg = fgPkg,
                        windowTitle = winTitle,
                        windowId = winId,
                        nodeCount = 0,
                        nodes = emptyList(),
                        visibleWindows = postCheck.visibleWindows,
                        sampleGuardNowInsideLock = true,
                    )
                    val guardDecision = WeChatIsolationController.engine.checkScreenshotAllowed()
                    val wsOnline = AgentRuntime.wsState.value == WsConnState.REGISTERED
                    val unlocked = svc.isDeviceInteractiveAndUnlocked()
                    if (ocrMode == "operator_command") {
                        stageOperatorCommandFromOcr(blocks, windowInput, guardDecision, wsOnline, unlocked)
                        return@launch
                    }
                    val res = if (ocrMode == "live_baseline") {
                        val currentContact = WeChatIsolationController.engine.getActiveVerifiedContact()
                        val currentEpoch = WeChatIsolationController.engine.currentContactVerificationEpoch()
                        val epochMatches = expectedEpoch < 0L || expectedEpoch == currentEpoch
                        val confirmReturn = if (currentContact != null && epochMatches) {
                            liveBottomConfirmSlot.consumeIfMatches(
                                consentSessionId = expectedConsentSessionId,
                                ocrMode = ocrMode,
                                verificationEpoch = currentEpoch,
                                windowId = winId,
                                primaryWechatId = currentContact.primaryWechatId,
                                stableContactId = currentContact.stableContactId,
                                serverVerificationId = currentContact.serverVerificationId,
                                liveSessionEpoch = WeChatIsolationController.currentSessionEpoch(),
                                scrollBlockAtMs = WeChatIsolationController.liveEngine.currentHistoryScrollBlockAtMs(),
                                awaitingBottomConfirmActive = WeChatIsolationController.liveEngine.isAwaitingLatestBottomConfirmFor(
                                    contactSession = currentContact,
                                    windowId = winId,
                                ),
                            )
                        } else {
                            liveBottomConfirmSlot.clearIfMatches(expectedConsentSessionId)
                            false
                        }
                        if (confirmReturn) {
                            WeChatIsolationController.confirmAndEnableLiveReceptionFromOcr(
                                ocrBlocks = blocks,
                                windowInput = windowInput,
                                guardDecision = guardDecision,
                                wsOnline = wsOnline,
                                screenUnlocked = unlocked,
                                explicitOneTimeUserConsent = true,
                            )
                        } else {
                            WeChatIsolationController.enableLiveReceptionFromOcr(
                                ocrBlocks = blocks,
                                windowInput = windowInput,
                                guardDecision = guardDecision,
                                wsOnline = wsOnline,
                                screenUnlocked = unlocked,
                                explicitOneTimeUserConsent = true,
                            )
                        }
                    } else if (ocrMode == "live_resume") {
                        WeChatIsolationController.resumeInterruptedLiveFromOcr(
                            ocrBlocks = blocks,
                            windowInput = windowInput,
                            guardDecision = guardDecision,
                            wsOnline = wsOnline,
                            screenUnlocked = unlocked,
                            priorTailAnchorText = intent.getStringExtra(OneShotOcrConsentActivity.EXTRA_TARGET_CUSTOMER).orEmpty().trim(),
                        )
                    } else {
                        WeChatIsolationController.stepLiveReceptionFromOcr(
                            ocrBlocks = blocks,
                            windowInput = windowInput,
                            guardDecision = guardDecision,
                            wsOnline = wsOnline,
                            screenUnlocked = unlocked,
                            explicitOneTimeUserConsent = true,
                        )
                    }
                    if (res.status == LiveReceptionStatus.ACTIVE && res.sessionToken > 0L) {
                        startLiveWatchLoop(res.sessionToken)
                        if (res.pendingCount > 0) {
                            liveFlushCoordinator.launchFlush(scope, res.sessionToken)
                        }
                    } else if (res.contactSessionInvalidated) {
                        stopLiveWatchLoop()
                    }
                    reportLiveOverlay(res)
                    if (com.touchlink.android.BuildConfig.DEBUG) {
                        val timingDiag = WeChatIsolationController.engine.formatLiveTimingDiagnostic()
                        if (timingDiag.isNotBlank()) {
                            AgentRuntime.log("LIVE_TIMING", timingDiag)
                        }
                    }
                    return@launch
                }

                var matchedPermanentCustomerTitle = ""
                val detectedChatForBackfill = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(blocks)
                if (detectedChatForBackfill.isPrivateChat && !detectedChatForBackfill.isGroup && detectedChatForBackfill.chatTitle.isNotBlank()) {
                    val matchedPermanent = WeChatIsolationController.engine.activatePermanentContactByChatTitleOnSoleWindow(
                        chatTitle = detectedChatForBackfill.chatTitle,
                        windowId = winId,
                        osWindowUserMatchPrimary = postCheck.osWindowUserMatchPrimary,
                        visibleWindows = postCheck.visibleWindows,
                    )
                    if (matchedPermanent?.role == ContactVerificationRole.CUSTOMER) {
                        matchedPermanentCustomerTitle = matchedPermanent.displayTitle.trim()
                    }
                    WeChatIsolationController.updateRuntimeVerification(
                        WeChatIsolationController.engine.checkScreenshotAllowed()
                    )
                    if (matchedPermanent?.role == ContactVerificationRole.MANAGER &&
                        !WeChatIsolationController.liveEngine.isActive()
                    ) {
                        val opWindowInput = com.touchlink.android.wechat.WindowObservationInput(
                            pkg = fgPkg,
                            windowTitle = winTitle,
                            windowId = winId,
                            nodeCount = 0,
                            nodes = emptyList(),
                            visibleWindows = postCheck.visibleWindows,
                            sampleGuardNowInsideLock = true,
                        )
                        stageOperatorCommandFromOcr(
                            blocks,
                            opWindowInput,
                            WeChatIsolationController.engine.checkScreenshotAllowed(),
                            AgentRuntime.wsState.value == WsConnState.REGISTERED,
                            svc.isDeviceInteractiveAndUnlocked(),
                        )
                        return@launch
                    }
                }
                val decision = WeChatIsolationController.engine.checkScreenshotAllowed()
                val latestSettings = SettingsStore(this@AgentForegroundService).load()
                val bindingSnapshot = WeChatIsolationController.captureBindingSnapshot(latestSettings)
                bindingSnapshot.validationError()?.let { (code, reason) ->
                    reportBackfillOutcome("$code: $reason", isError = true)
                    return@launch
                }
                val effectiveTargetCustomer = targetCustomer.ifBlank { matchedPermanentCustomerTitle }
                val rawVerifiedContact = WeChatIsolationController.engine.getVerifiedContactForCustomer(effectiveTargetCustomer)
                val verifiedContact = rawVerifiedContact?.takeIf { it.matchesBindingSnapshot(bindingSnapshot) }
                val extract = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                    ocrBlocks = blocks,
                    targetCustomerName = effectiveTargetCustomer,
                    guardDecision = decision,
                    expectedWechatId = WeChatIsolationController.effectiveBoundWechatId(latestSettings),
                    pkgHint = fgPkg,
                    windowTitleHint = winTitle,
                    alreadyCapturedKeys = WeChatIsolationController.engine.snapshotBackfillDedupKeys(),
                    verifiedContact = verifiedContact,
                    priorViewportsByScope = WeChatIsolationController.engine.snapshotBackfillViewports(),
                    visibleWindows = postCheck.visibleWindows,
                    bindingSnapshot = bindingSnapshot,
                )
                if (!extract.ok) {
                    val safeErr = WeChatPrivacySanitizer.redactStrictWeChatMessage(extract.errorReasonZh)
                    reportBackfillOutcome("${extract.errorCode}: $safeErr", isError = true)
                    return@launch
                }
                submitVerifiedBackfill(
                    extract = extract,
                    captureConsentMode = "explicit_one_time_user_consent",
                    windowId = winId,
                    verifiedContact = verifiedContact,
                )
            } catch (ce: CancellationException) {
                if (!WeChatIsolationController.engine.isOcrConsentSupersededBySessionId(expectedConsentSessionId)) {
                    liveBottomConfirmSlot.clearIfMatches(expectedConsentSessionId)
                    WeChatIsolationController.cancelOcrConsentSuspension()
                }
                throw ce
            } catch (t: Throwable) {
                if (!WeChatIsolationController.engine.isOcrConsentSupersededBySessionId(expectedConsentSessionId)) {
                    liveBottomConfirmSlot.clearIfMatches(expectedConsentSessionId)
                    val (errCode, safeMsg) = classifySafeOcrFailure(t)
                    WeChatIsolationController.engine.recordCaptureCheckFailureIfNeeded(
                        reason = errCode,
                        triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.CAPTURE_FAILED,
                    )
                    WeChatIsolationController.cancelOcrConsentSuspension(
                        reasonZh = safeMsg,
                        errorCode = errCode,
                    )
                    reportOcrLaunchError(
                        ocrMode,
                        safeMsg,
                        errCode,
                        expectedConsentSessionId = expectedConsentSessionId,
                    )
                }
            } finally {
                // Drop elevated MediaProjection foreground type immediately once one-shot frame is disposed
                val activeSettings = SettingsStore(this@AgentForegroundService).load()
                val receipt = AgentRuntime.lastVerificationReceipt.value
                val standby = if (AgentRuntime.remoteActive.value) "服务已连接 (${activeSettings.deviceId})" else "微信实时接待就绪"
                startInForeground(
                    content = if (ocrMode == "verify_step" && receipt.isNotBlank() && receipt != previousReceipt) {
                        "上次核验  $receipt"
                    } else standby,
                    withMediaProjection = capture.isActive(),
                )
            }
        }
    }

    private suspend fun submitVerifiedBackfill(
        extract: com.touchlink.android.wechat.ChatBackfillExtractResult,
        captureConsentMode: String,
        windowId: Int,
        verifiedContact: com.touchlink.android.wechat.VerifiedContactSession? = null,
    ) {
        val originSnap = extract.bindingSnapshot()
        originSnap.validationError()?.let { (code, reason) ->
            reportBackfillOutcome("$code: $reason", isError = true)
            return
        }
        val resolvedContact = (verifiedContact
            ?: WeChatIsolationController.engine.getVerifiedContactForCustomer(extract.observedHeaderTitle))
            ?.takeIf { it.matchesBindingSnapshot(originSnap) }
        val payload = runCatching {
            extract.toWirePayload(
                androidUserId = 0,
                captureConsentMode = captureConsentMode,
                windowId = windowId,
                verifiedContact = resolvedContact,
            )
        }.getOrElse { err ->
            val msg = err.message ?: "BINDING_VERSION_REQUIRED: 历史补收缺少有效实例绑定快照"
            reportBackfillOutcome(msg, isError = true)
            return
        }
        com.touchlink.android.wechat.validateWeChatWireLimits("WECHAT_CHAT_BACKFILL", payload)?.let { (code, reason) ->
            reportBackfillOutcome("$code: $reason", isError = true)
            return
        }
        if (!WeChatIsolationController.isBindingSnapshotStillCurrent(
                originSnap,
                SettingsStore(this@AgentForegroundService).load(),
            )
        ) {
            reportBackfillOutcome("BINDING_VERSION_CHANGED: 绑定已变更或受管配置失效，已中止发送旧绑定补收", isError = true)
            return
        }
        var ackObj: JSONObject? = null
        var errObj: Throwable? = null
        try {
            ackObj = wsClient.pushEventWithAck("WECHAT_CHAT_BACKFILL", payload, timeoutMs = 10_000L)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            errObj = t
        }
        val eval = WeChatIsolationController.confirmBackfillFromServer(
            extract = extract,
            ack = ackObj,
            error = errObj,
            loadSettings = { SettingsStore(this@AgentForegroundService).load() },
        )
        if (eval.staleSessionIgnored) {
            return
        }
        if (!eval.ok) {
            reportBackfillOutcome("${eval.errorCode}: ${eval.reasonZh}", isError = true)
            return
        }
        val msg = "历史补收成功：入库 ${eval.ingestedCount} 条，去重 ${eval.deduplicatedCount} 条，已排除己方 ${extract.skippedSelfCount} 条（仅只读归档）"
        reportBackfillOutcome(msg, isError = false)
    }

    private fun reportBackfillOutcome(msg: String, isError: Boolean) {
        val safeMsg = WeChatPrivacySanitizer.redactStrictWeChatMessage(msg)
        AgentRuntime.setWechatBackfillStatus(safeMsg)
        AgentRuntime.log(if (isError) "ISO" else "BKF", safeMsg)
        val render = overlayCoordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = safeMsg,
            showBackfillActions = true,
            liveActive = WeChatIsolationController.liveEngine.isActive(),
            isShow = true,
        ) ?: return
        mainHandler.post {
            applyOverlayRenderState(render)
            updateNotif(safeMsg.take(64))
        }
    }

    private fun startContactVerificationFromIntent(intent: Intent) {
        WeChatIsolationController.resetLiveForContactVerificationStart()
        scopedVerifyCoordinator.cancelOrInvalidate(
            reasonCode = "CONTACT_VERIFICATION_SUPERSEDED",
            reasonZh = "核验目标已更新，已结束旧连续核验",
            clearPendingFlow = true,
            notifyListener = false,
            emitUi = false,
        )
        val settings = SettingsStore(this).load()
        WeChatIsolationController.syncSettings(settings)
        WeChatIsolationController.refreshSystemProbe(this)
        val launchSpec = WeChatContactVerifyTargetHelper.fromIntentExtras(
            roleWire = intent.getStringExtra(EXTRA_VERIFY_ROLE),
            targetDisplayName = intent.getStringExtra(EXTRA_VERIFY_TARGET),
            expectedStableContactId = intent.getStringExtra(EXTRA_VERIFY_EXPECTED_STABLE_ID),
            pairingCode = intent.getStringExtra(EXTRA_VERIFY_PAIRING_CODE),
        )
        val res = WeChatIsolationController.engine.startContactVerificationFlow(
            role = launchSpec.role,
            targetDisplayName = launchSpec.targetDisplayName,
            pairingCode = launchSpec.pairingCode,
            expectedStableContactId = launchSpec.expectedStableContactId,
        )
        if (res.ok) {
            lastContactVerifyLaunchSpec.set(
                launchSpec.copy(pairingCode = "") to WeChatIsolationController.engine.currentBindingSnapshot(),
            )
        }
        WeChatIsolationController.updateContactRuntimeState(res)
        startInForeground(
            content = if (AgentRuntime.remoteActive.value) "Server 托管 + 联系人核验就绪" else "微信联系人核验就绪",
            withMediaProjection = hasActiveMediaProjection(),
        )
        val label = if (launchSpec.role == ContactVerificationRole.MANAGER) "核验经理" else "核验客户"
        val subtitle = if (WeChatIsolationController.evaluateContinuousCustomerOcrEligibility()) {
            "去我页点核验 · 选主微信单应用(2分可取消)"
        } else {
            WeChatUiGuidance.verificationPrompt(res)
        }
        val render = overlayCoordinator.onReceptionUpdate(
            title = label,
            subtitle = subtitle,
            showBackfillActions = true,
            liveActive = WeChatIsolationController.liveEngine.isActive(),
            isShow = true,
        )
        if (render != null) {
            mainHandler.post {
                updateNotif("${render.title} · ${render.subtitle}".take(64))
                applyOverlayRenderState(render)
            }
            Toast.makeText(applicationContext, subtitle, Toast.LENGTH_LONG).show()
        }
    }

    private fun runContactVerificationStep() {
        liveBottomConfirmSlot.clear()
        AgentRuntime.log("VFY", "核验点击")
        floatingBall.hide()
        reportVerifyOverlay("正在检查当前页面", isShow = false)
        val settings = SettingsStore(this).load()
        WeChatIsolationController.syncSettings(settings)
        scope.launch {
            AgentRuntime.log("VFY", "step_diag enter")
            val svc = AgentAccessibilityService.instance
            if (svc == null) {
                AgentRuntime.log("VFY", "step_diag abort a11y_null")
                if (scopedVerifyCoordinator.isScopedRoundActive()) {
                    scopedVerifyCoordinator.onControllerInvalidated("A11Y_DISABLED", "无障碍服务未开启")
                    return@launch
                }
                val msg = "请先开启无障碍服务后再核验微信联系人"
                AgentRuntime.setWechatContactVerifyStatus(msg)
                showVerificationReceipt("blocked", "A11Y_DISABLED")
                return@launch
            }
            if (!svc.isDeviceInteractiveAndUnlocked()) {
                AgentRuntime.log("VFY", "step_diag abort screen_locked")
                if (scopedVerifyCoordinator.isScopedRoundActive()) {
                    scopedVerifyCoordinator.onControllerInvalidated("SCREEN_LOCKED", "屏幕已锁定或熄屏")
                    return@launch
                }
                val msg = "SCREEN_LOCKED: 屏幕已锁定或熄屏，请解锁后重试"
                AgentRuntime.setWechatContactVerifyStatus(msg)
                showVerificationReceipt("blocked", "SCREEN_LOCKED")
                return@launch
            }
            // Manager verification always uses OCR evidence; skip full A11Y tree traversal here
            // because cross-process node queries on ColorOS can stall Binder and trigger ANR.
            var pendingMeta = WeChatIsolationController.engine.currentPendingVerificationFlowMeta()
            if (pendingMeta == null || pendingMeta.expired) {
                val nowAutoMs = System.currentTimeMillis()
                val pendingReply = pendingOperatorReply.get()?.takeIf { it.isAlive(nowAutoMs) }
                if (pendingReply != null) {
                    val autoRes = WeChatIsolationController.engine.startContactVerificationFlow(
                        role = ContactVerificationRole.CUSTOMER,
                        targetDisplayName = pendingReply.customerDisplayName,
                        pairingCode = "",
                        expectedStableContactId = pendingReply.customerId,
                    )
                    WeChatIsolationController.updateContactRuntimeState(autoRes)
                    pendingMeta = WeChatIsolationController.engine.currentPendingVerificationFlowMeta()
                    AgentRuntime.log("VFY", "已根据暂存代回自动初始化客户核验 handle=${pendingReply.handleCode}")
                } else {
                    val savedRenewal = lastContactVerifyLaunchSpec.get()
                    val curBinding = WeChatIsolationController.engine.currentBindingSnapshot()
                    val activeNow = WeChatIsolationController.engine.getActiveVerifiedContact(nowAutoMs)
                    val renewSpec = if (savedRenewal != null && savedRenewal.second == curBinding) {
                        savedRenewal.first
                    } else if (activeNow != null) {
                        WeChatContactVerifyTargetHelper.buildLaunchSpec(
                            roleWire = activeNow.role.wire,
                            customerWechatId = "",
                            pairingCode = "",
                        )
                    } else {
                        null
                    }
                    if (renewSpec != null) {
                        val renewRes = WeChatIsolationController.engine.startContactVerificationFlow(
                            role = renewSpec.role,
                            targetDisplayName = renewSpec.targetDisplayName,
                            pairingCode = "",
                            expectedStableContactId = renewSpec.expectedStableContactId,
                        )
                        if (renewRes.ok) {
                            WeChatIsolationController.updateContactRuntimeState(renewRes)
                            pendingMeta = WeChatIsolationController.engine.currentPendingVerificationFlowMeta()
                            AgentRuntime.log("VFY", "已主动重新发起联系人核验 role=${renewSpec.role.wire}")
                        }
                    }
                }
            }
            AgentRuntime.log("VFY", "step_diag role=${pendingMeta?.role} expired=${pendingMeta?.expired}")
            if (pendingMeta != null && !pendingMeta.expired &&
                pendingMeta.role == com.touchlink.android.wechat.ContactVerificationRole.MANAGER
            ) {
                val blocked = WeChatIsolationController.engine.expirePendingContactVerificationIfNeeded()
                if (blocked != null) {
                    AgentRuntime.log("VFY", "step_diag manager expired code=${blocked.errorCode}")
                    WeChatIsolationController.updateContactRuntimeState(blocked)
                    handleContactVerificationResult(blocked)
                    showVerificationReceipt(blocked.step, blocked.errorCode)
                    return@launch
                }
                val pre = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    kotlinx.coroutines.withTimeoutOrNull(4000L) { svc.evaluateOcrWindowPrecondition() }
                }
                AgentRuntime.log("VFY", "step_diag manager pre ok=${pre?.ok} code=${pre?.errorCode} win=${pre?.windowId}")
                if (pre == null) {
                    reportOcrLaunchError("verify_step", "检查当前微信窗口超时，请重试", "WECHAT_SOURCE_UNKNOWN")
                    return@launch
                }
                if (!pre.ok) {
                    reportOcrLaunchError("verify_step", "${pre.errorCode}: ${pre.reasonZh}", pre.errorCode)
                    return@launch
                }
                AgentRuntime.log("VFY", "核验需要单次识字 role=manager primary=true")
                AgentRuntime.setWechatContactVerifyStatus("请确认单次识别")
                reportVerifyOverlay("请确认单次识别")
                launchUserConsentedOneShotOcr("verify_step", "")
                return@launch
            }
            if (scopedVerifyCoordinator.isScopedRoundActive()) {
                AgentRuntime.log("VFY", "step_diag scoped round active")
                val snap = ScopedA11yVerifySnapshot(
                    a11yEnabled = true,
                    screenInteractive = true,
                    unlocked = true,
                    precondition = svc.evaluateOcrWindowPrecondition(),
                )
                if (scopedVerifyCoordinator.handleVerifyTap(scope, snap, needsOcr = true) == VerifyTapDispatchOutcome.HANDLED) {
                    return@launch
                }
            }
            AgentRuntime.log("VFY", "step_diag before captureRawWeChatTree")
            val captured = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                kotlinx.coroutines.withTimeoutOrNull(5000L) { svc.captureRawWeChatTreeForUserBackfill() }
            }
            AgentRuntime.log("VFY", "step_diag after captureRawWeChatTree null=${captured == null}")
            if (captured == null) {
                reportOcrLaunchError("verify_step", "读取微信窗口结构超时，请重试", "WECHAT_SOURCE_UNKNOWN")
                return@launch
            }
            val (windowInput, decision) = captured
            if (!com.touchlink.android.wechat.WeChatInAppAccountDetector.isWeChatPackage(windowInput.pkg)) {
                WeChatOcrChatNavigator.launchPrimaryWeChatHome(this@AgentForegroundService)
                val msg = "已自动切到主微信，请打开目标页面后自动完成核验"
                AgentRuntime.setWechatContactVerifyStatus(msg)
                reportVerifyOverlay(msg)
                return@launch
            }
            val blocked = WeChatIsolationController.engine.expirePendingContactVerificationIfNeeded(windowInput.nowMs)
            if (blocked != null) {
                WeChatIsolationController.updateContactRuntimeState(blocked)
                handleContactVerificationResult(blocked)
                showVerificationReceipt(blocked.step, blocked.errorCode)
                return@launch
            }
            val needsOcr = WeChatIsolationController.needsVerificationOcr(windowInput, decision)
            if (!WeChatOcrChatNavigator.canUseSilentWindowOcr(svc) &&
                needsOcr &&
                WeChatIsolationController.evaluateContinuousCustomerOcrEligibility(nowMs = windowInput.nowMs)
            ) {
                val snap = ScopedA11yVerifySnapshot(
                    a11yEnabled = true,
                    screenInteractive = true,
                    unlocked = true,
                    precondition = svc.evaluateOcrWindowPrecondition(),
                )
                if (scopedVerifyCoordinator.handleVerifyTap(scope, snap, needsOcr = true) == VerifyTapDispatchOutcome.HANDLED) {
                    return@launch
                }
            }
            if (!decision.allowed && !needsOcr) {
                reportOcrLaunchError("verify_step", decision.reasonZh, decision.errorCode)
                return@launch
            }
            if (!needsOcr) {
                val result = WeChatIsolationController.stepForegroundContactVerification(windowInput)
                if (result == null) {
                    showVerificationReceipt("blocked", "WECHAT_SOURCE_UNKNOWN")
                } else if (!result.ok) {
                    showVerificationReceipt(result.step, result.errorCode)
                }
                return@launch
            }
            AgentRuntime.log("VFY", "核验执行本机单窗口识字 primary=${decision.inAppAccountVerified}")
            launchUserConsentedOneShotOcr("verify_step", "")
        }
    }

    private fun markContactVerificationReported(verificationId: String): Boolean {
        val cleanId = verificationId.trim()
        if (cleanId.isEmpty()) return false
        return synchronized(verificationReportLock) {
            if (cleanId in reportedContactVerificationIds) {
                false
            } else {
                reportedContactVerificationIds.add(cleanId)
                while (reportedContactVerificationIds.size > 16) {
                    val first = reportedContactVerificationIds.firstOrNull() ?: break
                    reportedContactVerificationIds.remove(first)
                }
                true
            }
        }
    }

    private fun handleContactVerificationResult(res: ContactVerificationResult) {
        val payload = res.eventPayload
        if (!res.ok || payload == null) {
            if (res.reasonZh.isNotBlank()) {
                reportVerifyOverlay(WeChatUiGuidance.verificationPrompt(res))
            }
            return
        }
        val sess = res.session ?: return
        if (!markContactVerificationReported(sess.verificationId)) {
            AgentRuntime.log("VFY", "duplicate_contact_verified_ignored")
            return
        }
        showVerificationReceipt("verified", "")
        val originSub = sess.subscriptionId.trim()
        val originVer = sess.bindingVersion?.takeIf { it > 0 }
        if (sess.managedProfileActive || originSub.isNotEmpty() || sess.bindingVersion != null) {
            if (originSub.isEmpty() || originVer == null ||
                payload.optString("subscription_id", "").trim() != originSub ||
                com.touchlink.android.wechat.parsePositiveBindingVersion(payload, "binding_version") != originVer
            ) {
                AgentRuntime.setWechatContactVerifyStatus("缺少有效实例绑定快照，无法上报联系人核验")
                showVerificationReceipt("blocked", "SERVER_UNCONFIRMED")
                return
            }
        }
        scope.launch {
            if (!WeChatIsolationController.isContactSessionValidBeforeSend(
                    localVerificationId = sess.verificationId,
                    loadSettings = { SettingsStore(this@AgentForegroundService).load() },
                )
            ) {
                return@launch
            }
            var ackObj: JSONObject? = null
            var errObj: Throwable? = null
            try {
                ackObj = wsClient.pushEventWithAck("WECHAT_CONTACT_VERIFIED", payload, timeoutMs = 10_000L)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                errObj = t
            }
            val eval = WeChatIsolationController.confirmContactVerificationFromServer(
                localVerificationId = sess.verificationId,
                ack = ackObj,
                error = errObj,
                loadSettings = { SettingsStore(this@AgentForegroundService).load() },
                saveSettings = { updated -> SettingsStore(this@AgentForegroundService).save(updated) },
                nowMs = System.currentTimeMillis(),
            )
            if (eval.staleSessionIgnored) {
                return@launch
            }
            if (!eval.ok) {
                AgentRuntime.setWechatContactVerifyStatus(eval.reasonZh)
                AgentRuntime.log("VFY", "联系人核验未获服务端确认 code=${eval.errorCode}")
                showVerificationReceipt("blocked", "SERVER_UNCONFIRMED")
                return@launch
            }
            val okMsg = "✓ 联系人已永久核验，新来信与指令将自动处理"
            AgentRuntime.setWechatContactVerifyStatus(okMsg)
            AgentRuntime.log("VFY", "联系人核验已确认 role=${sess.role.liveWire()}")
            showVerificationReceipt("confirmed", "")
            floatingBall.clearGuidanceAction()
            refreshOperatorActionOverlayPrompt()
        }
    }

    private fun enableLiveReceptionFromUser(explicitBottomConfirmTap: Boolean = false) {
        val settings = SettingsStore(this).load()
        WeChatIsolationController.syncSettings(settings)
        scope.launch {
            val svc = AgentAccessibilityService.instance
            if (svc == null) {
                val res = com.touchlink.android.wechat.LiveReceptionStepResult(
                    status = LiveReceptionStatus.PAUSED,
                    errorCode = "A11Y_DISABLED",
                    messageZh = "无障碍服务未开启，无法读取当前私聊窗口",
                )
                AgentRuntime.setWechatLiveState(res)
                reportLiveOverlay(res)
                return@launch
            }
            val (windowInput, decision) = svc.captureRawWeChatTreeForUserBackfill()
            val wsOnline = AgentRuntime.wsState.value == WsConnState.REGISTERED
            val unlocked = svc.isDeviceInteractiveAndUnlocked()
            if (com.touchlink.android.wechat.WeChatInAppAccountDetector.hasReadableUiNodes(windowInput.nodes)) {
                liveBottomConfirmSlot.clear()
                val contact = WeChatIsolationController.engine.getActiveVerifiedContact(windowInput.nowMs)
                if (explicitBottomConfirmTap &&
                    WeChatIsolationController.liveEngine.isAwaitingLatestBottomConfirmFor(contact, windowInput.windowId)
                ) {
                    val confirmRes = WeChatIsolationController.confirmLiveReturnedToLatestPosition(
                        windowInput = windowInput,
                        guardDecision = decision,
                        screenUnlocked = unlocked,
                    )
                    if (confirmRes.errorCode.isNotBlank()) {
                        reportLiveOverlay(confirmRes)
                        return@launch
                    }
                }
                val res = WeChatIsolationController.enableLiveReception(
                    windowInput = windowInput,
                    guardDecision = decision,
                    wsOnline = wsOnline,
                    screenUnlocked = unlocked,
                )
                if (res.status == LiveReceptionStatus.ACTIVE && res.sessionToken > 0L) {
                    startLiveWatchLoop(res.sessionToken)
                }
                reportLiveOverlay(res)
                return@launch
            }
            val pre = svc.evaluateOcrWindowPrecondition()
            if (pre.ok && WeChatInAppAccountDetector.isWeChatPackage(pre.pkg) && pre.windowId > 0) {
                WeChatIsolationController.engine.restorePermanentPrimaryOnSoleWindow(
                    windowId = pre.windowId,
                    osWindowUserMatchPrimary = pre.osWindowUserMatchPrimary,
                    visibleWindows = pre.visibleWindows,
                    nowMs = windowInput.nowMs,
                )
            }
            val effectiveDecision = WeChatIsolationController.engine.checkScreenshotAllowed(windowInput.nowMs)
            WeChatIsolationController.updateRuntimeVerification(effectiveDecision)
            val contact = WeChatIsolationController.engine.getActiveVerifiedContact(windowInput.nowMs)
            val hasPermanentContacts = WeChatIsolationController.engine.hasAnyPermanentVerifiedContacts(windowInput.nowMs)
            val preCheckRes = when {
                !unlocked -> com.touchlink.android.wechat.LiveReceptionStepResult(
                    status = LiveReceptionStatus.IDLE,
                    errorCode = "SCREEN_LOCKED",
                    messageZh = "屏幕已锁定或熄屏，请解锁后再开启实时接待",
                )
                !wsOnline -> com.touchlink.android.wechat.LiveReceptionStepResult(
                    status = LiveReceptionStatus.IDLE,
                    errorCode = "WS_OFFLINE",
                    messageZh = "当前未连接服务端，请先上线后再点「接待」",
                )
                !effectiveDecision.allowed || effectiveDecision.source != com.touchlink.android.wechat.WeChatWindowSource.PRIMARY_VERIFIED || !effectiveDecision.inAppAccountVerified ->
                    com.touchlink.android.wechat.LiveReceptionStepResult(
                        status = LiveReceptionStatus.IDLE,
                        errorCode = effectiveDecision.errorCode.ifBlank { "WECHAT_PRIMARY_UNVERIFIED" },
                        messageZh = "主微信尚未核验，下一步请打开主微信「我」页并点「核验」",
                    )
                (contact == null || contact.stableContactId.isBlank() || contact.serverVerificationId.isBlank()) && !hasPermanentContacts ->
                    com.touchlink.android.wechat.LiveReceptionStepResult(
                        status = LiveReceptionStatus.IDLE,
                        errorCode = "CONTACT_UNVERIFIED",
                        messageZh = "尚未完成联系人核验，下一步请在私聊与资料页点「核验」",
                    )
                else -> null
            }
            if (preCheckRes != null) {
                liveBottomConfirmSlot.clear()
                AgentRuntime.setWechatLiveState(preCheckRes)
                reportLiveOverlay(preCheckRes)
                return@launch
            }
            val confirmAttempt = explicitBottomConfirmTap &&
                WeChatIsolationController.liveEngine.isAwaitingLatestBottomConfirmFor(
                    contactSession = contact,
                    windowId = windowInput.windowId,
                    requirePositiveWindowId = false,
                )
            val waitMsg = com.touchlink.android.wechat.LiveReceptionStepResult(
                status = LiveReceptionStatus.IDLE,
                messageZh = if (confirmAttempt) {
                    "请在弹窗同意单次本机识字，以核验已回到本私聊最新位置并建立基线"
                } else {
                    "请在弹窗同意单次本机识字，以建立当前私聊基线"
                },
                awaitingBottomConfirm = confirmAttempt,
            )
            AgentRuntime.setWechatLiveState(waitMsg)
            reportLiveOverlay(waitMsg)
            launchUserConsentedOneShotOcr(
                ocrMode = "live_baseline",
                targetCustomer = "",
                explicitBottomConfirmTap = confirmAttempt,
                expectedBottomConfirmContact = if (confirmAttempt) contact else null,
            )
        }
    }

    private val stagedOperatorCommand = AtomicReference<VerifiedOperatorCommand.StagedManagerCommand?>(null)
    private val pendingOperatorReply = AtomicReference<VerifiedOperatorCommand.Pending?>(null)
    private val stagedHardwareDraft = AtomicReference<WeChatEsp32PinyinDraftController.StagedHardwareDraft?>(null)
    private val hardwareDraftCancelled = AtomicBoolean(false)
    private val submittedOperatorDedupeKeys = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
    private val operatorActionInFlight = AtomicBoolean(false)

    private fun refreshPrimaryGuardFromLivePrecondition(
        svc: AgentAccessibilityService,
    ): Pair<AgentAccessibilityService.OcrWindowPrecondition, com.touchlink.android.wechat.GuardDecision> {
        val pre = svc.evaluateOcrWindowPrecondition()
        if (pre.ok && pre.pkg == WECHAT_PACKAGE && pre.windowId > 0) {
            WeChatIsolationController.engine.restorePermanentPrimaryOnSoleWindow(
                windowId = pre.windowId,
                osWindowUserMatchPrimary = pre.osWindowUserMatchPrimary,
                visibleWindows = pre.visibleWindows,
            )
            val winIn = com.touchlink.android.wechat.WindowObservationInput(
                pkg = pre.pkg,
                windowTitle = pre.windowTitle,
                windowId = pre.windowId,
                nodeCount = 0,
                nodes = emptyList(),
                visibleWindows = pre.visibleWindows,
                sampleGuardNowInsideLock = true,
            )
            val evaluated = WeChatIsolationController.engine.onWindowObservation(winIn)
            WeChatIsolationController.updateRuntimeVerification(evaluated)
        }
        val freshGuard = WeChatIsolationController.engine.checkScreenshotAllowed()
        WeChatIsolationController.updateRuntimeVerification(freshGuard)
        return pre to freshGuard
    }

    private fun clearAllOperatorStagedState() {
        hardwareDraftCancelled.set(true)
        stagedHardwareDraft.set(null)
        stagedOperatorCommand.set(null)
        pendingOperatorReply.set(null)
        operatorActionInFlight.set(false)
        if (::floatingBall.isInitialized) {
            floatingBall.clearOperatorActionPrompt()
        }
    }

    private fun rememberSubmittedOperatorDedupeKey(dedupeKey: String): Boolean {
        val clean = dedupeKey.trim()
        if (clean.isEmpty()) return false
        synchronized(submittedOperatorDedupeKeys) {
            if (clean in submittedOperatorDedupeKeys) {
                return false
            }
            submittedOperatorDedupeKeys.add(clean)
            while (submittedOperatorDedupeKeys.size > 64) {
                val oldest = submittedOperatorDedupeKeys.firstOrNull() ?: break
                submittedOperatorDedupeKeys.remove(oldest)
            }
            return true
        }
    }

    private fun reportOperatorOverlay(title: String, subtitle: String) {
        val safeSub = WeChatPrivacySanitizer.redactStrictWeChatMessage(subtitle)
        val render = overlayCoordinator.onReceptionUpdate(
            title = title,
            subtitle = safeSub,
            showBackfillActions = true,
            liveActive = WeChatIsolationController.liveEngine.isActive(),
            isShow = true,
        ) ?: return
        mainHandler.post {
            applyOverlayRenderState(render)
            updateNotif("${render.title} · ${render.subtitle}".take(64))
        }
    }

    private fun refreshOperatorActionOverlayPrompt() {
        val now = System.currentTimeMillis()
        val staged = stagedOperatorCommand.get()
        if (staged != null) {
            if (!staged.isAlive(now)) {
                stagedOperatorCommand.compareAndSet(staged, null)
            } else {
                val confirmLbl = if (staged.command.kind == VerifiedOperatorCommand.Kind.REPLY) "确认暂存" else "确认执行"
                floatingBall.updateOperatorActionPrompt(
                    visible = true,
                    summaryText = "待确认：${staged.command.redactedSummary(staged.rescuedBySecondary)}",
                    confirmLabel = confirmLbl,
                    busy = operatorActionInFlight.get(),
                )
                return
            }
        }
        val pending = pendingOperatorReply.get()
        if (pending != null) {
            if (!pending.isAlive(now)) {
                pendingOperatorReply.compareAndSet(pending, null)
                floatingBall.clearOperatorActionPrompt()
                return
            }
            val contact = WeChatIsolationController.engine.getActiveVerifiedContact(now)
            val custLabel = pending.customerDisplayName.ifBlank { "目标客户" }
            if (contact != null && pending.matches(contact, now)) {
                floatingBall.updateOperatorActionPrompt(
                    visible = true,
                    summaryText = "待发送：代回 ${pending.handleCode} → $custLabel（${pending.replyCharCount}字）",
                    confirmLabel = "确认发送",
                    busy = operatorActionInFlight.get(),
                )
                reportOperatorOverlay(
                    title = "经理代回待确认",
                    subtitle = "请在「$custLabel」私聊页点击「确认发送」",
                )
            } else {
                floatingBall.updateOperatorActionPrompt(
                    visible = true,
                    summaryText = "已暂存代回 ${pending.handleCode} → $custLabel · 请先核验客户",
                    confirmLabel = "去核验",
                    busy = false,
                )
            }
            return
        }
        val hwDraft = stagedHardwareDraft.get()
        if (hwDraft != null) {
            if (!hwDraft.isAlive(now)) {
                stagedHardwareDraft.compareAndSet(hwDraft, null)
                floatingBall.clearOperatorActionPrompt()
                return
            }
            floatingBall.updateOperatorActionPrompt(
                visible = true,
                summaryText = "待发送：${hwDraft.redactedSummary()}",
                confirmLabel = "确认发送",
                busy = operatorActionInFlight.get(),
            )
            return
        }
        floatingBall.clearOperatorActionPrompt()
    }

    // Automatic OCR manager command recognizer & executor: validates dual-OCR corroboration
    // and short-code command syntax, then executes immediately on the server without forcing
    // a human at the primary WeChat phone to tap "确认执行 / 确认暂存 / 确认发送".
    private fun stageOperatorCommandFromOcr(
        blocks: List<OcrLineBlock>,
        input: com.touchlink.android.wechat.WindowObservationInput,
        decision: com.touchlink.android.wechat.GuardDecision,
        online: Boolean,
        unlocked: Boolean,
        silentAutoPoll: Boolean = false,
        reconcileOnly: Boolean = false,
        releaseProof: String? = null,
    ): Boolean {
        fun reject(code: String, reasonZh: String, verifiedCleanNoPending: Boolean = false): Boolean {
            val quietDuringIdlePoll = silentAutoPoll && (
                code.startsWith("UNCONFIRMED_TAIL_") ||
                    code == "NOT_OPERATOR_COMMAND" ||
                    code == "DUPLICATE_OPERATOR_COMMAND" ||
                    code == "NO_UNIQUE_NEW_COMMAND" ||
                    code == "EMPTY"
                )
            if (!quietDuringIdlePoll) {
                AgentRuntime.log("RELAY", "capture rejected code=$code")
                reportOperatorOverlay("经理指令未就绪", reasonZh)
            }
            return verifiedCleanNoPending
        }

        val now = System.currentTimeMillis()
        val contact = WeChatIsolationController.engine.getActiveVerifiedContact(now)
            ?: return reject("NO_CONTACT", "尚未完成经理联系人核验")
        if (contact.role != ContactVerificationRole.MANAGER ||
            contact.androidUserId != 0 ||
            contact.cloneSlot != "primary" ||
            !contact.hasSufficientServerReceiptMargin(now) ||
            !online ||
            !unlocked ||
            operatorActionInFlight.get()
        ) {
            return if (!silentAutoPoll) reject("MANAGER_REQUIRED", "当前不在已核验的主微信经理私聊") else false
        }

        var rescuedVerbBlockText: String? = null
        val conflictBlocks = ArrayList<Pair<IntArray, VerifiedOperatorCommand.CandidateResult.Conflict>>()
        val readings = blocks.map { blk ->
            when (val cand = VerifiedOperatorCommand.extractCandidate(blk)) {
                is VerifiedOperatorCommand.CandidateResult.Ready -> {
                    if (cand.rescuedBySecondary) {
                        rescuedVerbBlockText = cand.effectiveLine.text.trim()
                        cand.effectiveLine
                    } else {
                        blk
                    }
                }
                is VerifiedOperatorCommand.CandidateResult.Conflict -> {
                    conflictBlocks.add(blk.boundsNorm to cand)
                    blk
                }
                is VerifiedOperatorCommand.CandidateResult.Rejected -> blk
            }
        }

        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
            readings,
            conservativeManagerMode = true,
        )
        if (!parsed.ok || parsed.isGroupDetected) {
            val code = parsed.errorCode.ifBlank { "NOT_PRIVATE" }
            return reject(code, "当前界面不是有效经理单聊窗口（$code）")
        }
        val visible = parsed.items.filter {
            !it.isSystemNotice && (
                it.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND ||
                    it.side == WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
                )
        }
        val latestItem = visible.lastOrNull() ?: return reject("EMPTY", "未识别到经理聊天消息气泡")
        if (visible.size < 2) {
            return reject(
                "UNCONFIRMED_TAIL_" + latestItem.side.name,
                "最新消息气泡不足，无法锚定经理指令",
            )
        }
        if (reconcileOnly && conflictBlocks.isEmpty() && pendingOperatorReply.get() == null &&
            stagedOperatorCommand.get() == null && PatrolRecovery.confirmedRelease(
                parsed, readings, contact.subscriptionId, contact.bindingVersion, releaseProof,
            )
        ) return true
        val visibleHandle = VerifiedOperatorCommand.extractStickyActiveHandleCode(visible).orEmpty()
        val pendingEntry = VerifiedOperatorCommand.selectPendingOperatorEntry(
            visible = visible,
            maxLookback = 6,
            allowStickyReply = true,
            isAlreadySubmitted = { anchorText, canonicalText ->
                val hash = VerifiedOperatorCommand.submissionDigest(
                    contact.subscriptionId, contact.bindingVersion, anchorText, canonicalText,
                    if (VerifiedOperatorCommand.parse(canonicalText) == null) visibleHandle else "",
                )
                "op:$hash" in submittedOperatorDedupeKeys
            },
        )
        if (pendingEntry == null) {
            val code = if (latestItem.side != WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND &&
                !VerifiedOperatorCommand.isSystemReceiptText(latestItem.text)
            ) {
                "UNCONFIRMED_TAIL_" + latestItem.side.name
            } else {
                "NOT_OPERATOR_COMMAND"
            }
            val confirmed = conflictBlocks.isEmpty() && PatrolRecovery.reliableTail(parsed, readings) &&
                PatrolRecovery.managerTailConfirmed(visible) && pendingOperatorReply.get() == null &&
                stagedOperatorCommand.get() == null
            return reject(code, "未检测到待执行的有效短号指令或接管会话回复", verifiedCleanNoPending = confirmed)
        }
        // Opening a contact to check an old tail is not a live instruction.
        if (reconcileOnly) return false
        val selectedIdx = pendingEntry.index
        val targetItem = visible[selectedIdx]
        val priorAnchor = visible[selectedIdx - 1]

        val overlappingConflict = conflictBlocks.firstOrNull { (bBounds, _) ->
            bBounds.size == 4 && targetItem.bounds.size == 4 &&
                bBounds[3] >= targetItem.bounds[1] - 12 && bBounds[1] <= targetItem.bounds[3] + 12
        }?.second
        if (overlappingConflict != null) {
            return reject(overlappingConflict.errorCode, overlappingConflict.reasonZh)
        }

        if (!targetItem.hasCorroboratedConfidence && !WeChatChatBackfillVerifier.hasValidHighConfidence(targetItem.confidence)) {
            return reject("OCR_LOW_CONFIDENCE", "经理消息识字置信度不足")
        }

        val canonicalOut = pendingEntry.canonicalText
        val usedSecondaryRescue = pendingEntry is VerifiedOperatorCommand.PendingEntry.Command &&
            rescuedVerbBlockText != null &&
            VerifiedOperatorCommand.canonical(rescuedVerbBlockText!!) == canonicalOut

        if (WeChatChatBackfillVerifier.hasNotAtBottomOcrEvidence(readings)) {
            return reject("CHAT_NOT_AT_BOTTOM", "当前会话不在底部最新消息处")
        }
        val readingsForTarget = if (selectedIdx < visible.lastIndex && targetItem.bounds.size == 4) {
            // Preserve header, anchor, target bubble, and bottom input chrome while excluding
            // newer trailing bubbles/receipts below targetItem so single-command resume verifies cleanly.
            readings.filter { blk ->
                blk.boundsNorm.size != 4 ||
                    blk.boundsNorm[1] <= targetItem.bounds[3] + 4 ||
                    blk.boundsNorm[1] >= 890
            }
        } else {
            readings
        }

        val reader = com.touchlink.android.wechat.WeChatLiveReceptionEngine()
        val result = reader.resumeInterruptedOcrWithPriorTailAnchor(
            ocrBlocks = readingsForTarget,
            input = input,
            guardDecision = decision,
            contactSession = contact,
            wsOnline = online,
            screenUnlocked = unlocked,
            nowMs = now,
            priorTailAnchorText = "",
            resolvedOperatorAnchor = priorAnchor,
            explicitOneTimeUserConsent = true,
        )
        if (result.status != LiveReceptionStatus.ACTIVE || result.pendingCount != 1) {
            val code = result.errorCode.ifBlank { "NO_UNIQUE_NEW_COMMAND" }
            return reject(code, "未能唯一锚定经理消息（$code）")
        }
        val msg = reader.peekAllPending().singleOrNull()
            ?: return reject("QUEUE_CHANGED", "指令提取队列状态变化")
        if (msg.contentText != targetItem.text ||
            msg.roleWire != "operator" ||
            WeChatIsolationController.engine.getActiveVerifiedContact()?.serverVerificationId != msg.contactVerificationId
        ) {
            return reject("CONTACT_CHANGED", "识别期间经理核验状态已变化")
        }

        val expectedStickyHandle = (pendingEntry as? VerifiedOperatorCommand.PendingEntry.StickyReply)
            ?.expectedHandleCode
            .orEmpty()
            .trim()
        val idHash = VerifiedOperatorCommand.submissionDigest(
            msg.subscriptionId, msg.bindingVersion, priorAnchor.text, canonicalOut, expectedStickyHandle,
        )
        val dedupeKey = "op:$idHash"
        if (dedupeKey in submittedOperatorDedupeKeys) {
            return reject("DUPLICATE_OPERATOR_COMMAND", "该条经理指令已提交，等待确认")
        }
        val verifiedMsg = msg.copy(
            contentText = canonicalOut,
            sourceMsgId = "op_$idHash",
            dedupeKey = dedupeKey,
            expectedStickyHandleCode = expectedStickyHandle,
        )
        if (!operatorActionInFlight.compareAndSet(false, true)) return false
        stagedOperatorCommand.set(null)
        pendingOperatorReply.set(null)
        floatingBall.clearOperatorActionPrompt()
        val summary = when (pendingEntry) {
            is VerifiedOperatorCommand.PendingEntry.Command -> pendingEntry.parsed.redactedSummary(usedSecondaryRescue)
            is VerifiedOperatorCommand.PendingEntry.StickyReply -> pendingEntry.summaryLabel
        }
        val logKind = when (pendingEntry) {
            is VerifiedOperatorCommand.PendingEntry.Command -> pendingEntry.parsed.kind.wire
            is VerifiedOperatorCommand.PendingEntry.StickyReply -> "sticky_reply"
        }
        val logHandle = when (pendingEntry) {
            is VerifiedOperatorCommand.PendingEntry.Command -> pendingEntry.parsed.handleCode
            is VerifiedOperatorCommand.PendingEntry.StickyReply -> expectedStickyHandle.ifEmpty { "auto" }
        }
        AgentRuntime.log("RELAY", "auto-executing manager command kind=$logKind handle=$logHandle rescued=$usedSecondaryRescue")
        reportOperatorOverlay("正在自动执行经理指令", summary)
        scope.launch {
            try {
                val outcome = submitOperatorCommandResult(
                    msg = verifiedMsg,
                    notifyManager = true,
                    dedupeKeyToRememberOnDeliveredOrUnknown = dedupeKey,
                )
                reportOperatorOverlay(outcome.first, outcome.second)
            } finally {
                operatorActionInFlight.set(false)
                refreshOperatorActionOverlayPrompt()
            }
        }
        return false
    }

    private fun cancelActiveOperatorAction() {
        if (operatorActionInFlight.get()) return
        hardwareDraftCancelled.set(true)
        val hwDraft = stagedHardwareDraft.getAndSet(null)
        val hadStaged = stagedOperatorCommand.getAndSet(null) != null
        val hadPending = pendingOperatorReply.getAndSet(null) != null
        floatingBall.clearOperatorActionPrompt()
        if (hwDraft != null) {
            scope.launch {
                val svc = AgentAccessibilityService.instance
                val cleared = if (svc != null) {
                    WeChatVerifiedSendOcr.createEsp32PinyinDraftEnvironment(
                        svc = svc,
                        overlayGate = floatingBall,
                        esp32Bridge = router.esp32Executor.internalBridge,
                    ).clearInputDraft(hwDraft)
                } else {
                    false
                }
                AgentRuntime.log("ESP32_PY", "cancelled hardware draft id=${hwDraft.draftId} cleared=$cleared")
                reportOperatorOverlay("硬件草稿已取消", if (cleared) "已清空输入框草稿，未发送任何消息" else "已取消发送，请手动核对输入框")
            }
            return
        }
        if (hadStaged || hadPending) {
            AgentRuntime.log("RELAY", "operator action cancelled staged=$hadStaged pendingReply=$hadPending")
            reportOperatorOverlay(
                title = "经理指令已取消",
                subtitle = if (hadPending) "已取消暂存代回，未向客户发送任何内容" else "已取消本次经理指令执行",
            )
        }
    }

    private fun confirmActiveOperatorAction() {
        val now = System.currentTimeMillis()
        val staged = stagedOperatorCommand.get()
        if (staged != null) {
            if (!staged.isAlive(now)) {
                stagedOperatorCommand.compareAndSet(staged, null)
                refreshOperatorActionOverlayPrompt()
                reportOperatorOverlay("经理指令已过期", "待确认指令已超时失效，请重新点击「识字」")
                return
            }
            val contact = WeChatIsolationController.engine.getActiveVerifiedContact(now)
            val svc = AgentAccessibilityService.instance
            val unlocked = svc?.isDeviceInteractiveAndUnlocked() == true
            val wsOnline = AgentRuntime.wsState.value == WsConnState.REGISTERED
            if (contact == null ||
                contact.role != ContactVerificationRole.MANAGER ||
                contact.serverVerificationId != staged.managerVerificationId ||
                !contact.hasSufficientServerReceiptMargin(now) ||
                !unlocked ||
                !wsOnline ||
                !WeChatIsolationController.engine.checkScreenshotAllowed().allowed
            ) {
                stagedOperatorCommand.compareAndSet(staged, null)
                refreshOperatorActionOverlayPrompt()
                reportOperatorOverlay("经理会话已变更", "请留在已核验的经理私聊窗口重新点击「识字」")
                return
            }
            if (!operatorActionInFlight.compareAndSet(false, true)) return
            refreshOperatorActionOverlayPrompt()
            scope.launch {
                try {
                    if (staged.command.kind == VerifiedOperatorCommand.Kind.REPLY) {
                        val resolved = resolveOperatorReplyHandleOnServer(contact, staged.command.handleCode)
                        if (!resolved.optBoolean("accepted", false)) {
                            val code = resolved.optString("error_code", "HANDLE_INVALID")
                            val detail = resolved.optString("error_detail", "短号未接管或已失效，无法代回")
                            stagedOperatorCommand.compareAndSet(staged, null)
                            AgentRuntime.log("RELAY", "resolve handle rejected code=$code")
                            reportOperatorOverlay("代回暂存被拒绝", detail)
                            return@launch
                        }
                        val customerStableId = resolved.optString("customer_stable_contact_id", "").trim()
                        val customerDisplayName = resolved.optString("customer_display_name", "").trim()
                        val takeoverVer = resolved.optInt("takeover_version", 0)
                        if (customerStableId.isEmpty()) {
                            stagedOperatorCommand.compareAndSet(staged, null)
                            reportOperatorOverlay("客户身份未核实", "目标客户缺少已核验微信号，已阻断跨会话代回")
                            return@launch
                        }
                        val expires = minOf(System.currentTimeMillis() + 300_000L, contact.effectiveServerExpiresAtMs())
                        val pending = VerifiedOperatorCommand.Pending(
                            message = staged.message,
                            customerId = customerStableId,
                            expires = expires,
                            handleCode = staged.command.handleCode,
                            customerDisplayName = customerDisplayName,
                            takeoverVersion = takeoverVer,
                            replyCharCount = staged.command.replyBody.codePointCount(0, staged.command.replyBody.length),
                        )
                        val prevPending = pendingOperatorReply.get()
                        if (prevPending != null && prevPending.isAlive(System.currentTimeMillis())) {
                            stagedOperatorCommand.compareAndSet(staged, null)
                            reportOperatorOverlay("已有暂存代回", "请先处理或取消当前暂存代回")
                            return@launch
                        }
                        pendingOperatorReply.set(pending)
                        stagedOperatorCommand.compareAndSet(staged, null)
                        AgentRuntime.log("RELAY", "staged verified reply handle=${pending.handleCode}, awaiting customer verification")
                        reportOperatorOverlay(
                            title = "已暂存代回 ${pending.handleCode}",
                            subtitle = "请切到主微信「我」页并点「核验」核实客户「${customerDisplayName.ifBlank { customerStableId }}」",
                        )
                    } else {
                        if (!stagedOperatorCommand.compareAndSet(staged, null)) return@launch
                        if (!rememberSubmittedOperatorDedupeKey(staged.message.dedupeKey)) {
                            reportOperatorOverlay("请勿重复提交", "该条经理指令已提交过")
                            return@launch
                        }
                        val outcome = submitOperatorCommandResult(staged.message, notifyManager = true)
                        reportOperatorOverlay(outcome.first, outcome.second)
                    }
                } finally {
                    operatorActionInFlight.set(false)
                    refreshOperatorActionOverlayPrompt()
                }
            }
            return
        }

        val pending = pendingOperatorReply.get()
        if (pending == null) {
            val hwDraft = stagedHardwareDraft.get() ?: return
            scope.launch { approveHardwareDraftFromUi(hwDraft) }
            return
        }
        if (!pending.isAlive(now)) {
            pendingOperatorReply.compareAndSet(pending, null)
            refreshOperatorActionOverlayPrompt()
            reportOperatorOverlay("暂存代回已过期", "暂存已超过有效期，未发送任何消息")
            return
        }
        val customer = WeChatIsolationController.engine.getActiveVerifiedContact(now)
        if (customer == null || !pending.matches(customer, now)) {
            // Operator tapped "去核验" convenience button while customer is not yet verified
            runContactVerificationStep()
            return
        }
        val svc = AgentAccessibilityService.instance
        val unlocked = svc?.isDeviceInteractiveAndUnlocked() == true
        val wsOnline = AgentRuntime.wsState.value == WsConnState.REGISTERED
        val singleWin = svc?.getVisibleAppWindowMetas()?.singleOrNull()
        val inVerifiedCustomerWindow = singleWin != null &&
            singleWin.pkg == WECHAT_PACKAGE &&
            singleWin.isFocused &&
            singleWin.isActive &&
            !singleWin.isDialog &&
            singleWin.rootReadable &&
            customer.windowId > 0 &&
            singleWin.windowId == customer.windowId
        if (!unlocked || !wsOnline || !WeChatIsolationController.engine.checkScreenshotAllowed().allowed || !inVerifiedCustomerWindow) {
            reportOperatorOverlay(
                title = "请回到客户私聊",
                subtitle = "请先切回已核验客户「${pending.customerDisplayName.ifBlank { customer.displayTitle }}」私聊窗口再点「确认发送」",
            )
            return
        }
        if (!operatorActionInFlight.compareAndSet(false, true)) return
        if (!pendingOperatorReply.compareAndSet(pending, null)) {
            operatorActionInFlight.set(false)
            return
        }
        if (!rememberSubmittedOperatorDedupeKey(pending.message.dedupeKey)) {
            operatorActionInFlight.set(false)
            refreshOperatorActionOverlayPrompt()
            reportOperatorOverlay("请勿重复发送", "该条经理代回已提交过，禁止重复发送")
            return
        }
        floatingBall.updateOperatorActionPrompt(
            visible = true,
            summaryText = "正在向「${pending.customerDisplayName.ifBlank { customer.displayTitle }}」发送代回 ${pending.handleCode}…",
            confirmLabel = "确认发送",
            busy = true,
        )
        scope.launch {
            try {
                val outcome = submitOperatorCommandResult(pending.message, notifyManager = false)
                reportOperatorOverlay(outcome.first, outcome.second)
            } finally {
                operatorActionInFlight.set(false)
                refreshOperatorActionOverlayPrompt()
            }
        }
    }

    private suspend fun resolveOperatorReplyHandleOnServer(
        managerContact: com.touchlink.android.wechat.VerifiedContactSession,
        handleCode: String,
    ): JSONObject {
        return try {
            val payload = JSONObject()
                .put("subscription_id", managerContact.subscriptionId)
                .put("binding_version", managerContact.bindingVersion ?: 0)
                .put("verified_wechat_id", managerContact.primaryWechatId)
                .put("stable_contact_id", managerContact.stableContactId)
                .put("contact_verification_id", managerContact.serverVerificationId)
                .put("wechat_clone_slot", "primary")
                .put("clone_slot", "primary")
                .put("android_user_id", 0)
                .put("is_clone", false)
                .put("handle_code", handleCode)
            wsClient.pushEventWithAck("WECHAT_OPERATOR_RESOLVE_HANDLE", payload, timeoutMs = 10_000L)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            JSONObject()
                .put("ok", false)
                .put("accepted", false)
                .put("error_code", "RESOLVE_HANDLE_TIMEOUT")
                .put("error_detail", "查询短号状态超时或离线，请确认网络后重试")
        }
    }

    private suspend fun submitOperatorCommandResult(
        msg: com.touchlink.android.wechat.LiveInboundMessage,
        notifyManager: Boolean,
        dedupeKeyToRememberOnDeliveredOrUnknown: String = "",
    ): Pair<String, String> {
        var wsDispatched = false
        return try {
            if (AgentRuntime.wsState.value != WsConnState.REGISTERED) {
                return "经理指令待重连" to "当前未连接服务端，将在重连后重新识别提交"
            }
            val ack = wsClient.pushEventWithAck(
                "WECHAT_CHAT_LIVE",
                msg.toWirePayload().put("deliver_receipt_to_device", notifyManager),
                timeoutMs = 25_000L,
                onDispatched = { wsDispatched = true },
            )
            // Server received and responded to this dedupeKey (whether accepted or deterministically rejected)
            if (dedupeKeyToRememberOnDeliveredOrUnknown.isNotBlank()) {
                rememberSubmittedOperatorDedupeKey(dedupeKeyToRememberOnDeliveredOrUnknown)
            }
            val accepted = ack.optBoolean("accepted", ack.optBoolean("ok", false))
            val errCode = ack.optString("error_code", "").trim()
            val notifStatus = ack.optString("notification_status", "").trim()
            AgentRuntime.log("RELAY", "ack accepted=$accepted code=${errCode.take(60)} notif=$notifStatus")
            if (!accepted) {
                val detail = ack.optString("error_detail", ack.optString("detail", errCode.ifBlank { "执行未通过" }))
                "经理指令未生效" to detail
            } else if (!notifyManager) {
                "代回已提交" to "已向目标客户执行受控发送（禁止重复点击）"
            } else if (notifStatus == "ui_displayed") {
                "经理指令已生效" to "业务已执行，经理私聊回执已显示"
            } else if (notifStatus.isNotEmpty()) {
                "业务已生效 · 回执未显示" to "业务状态已更新，回执状态：$notifStatus${if (errCode.isNotEmpty()) " ($errCode)" else ""}"
            } else {
                "经理指令已提交" to "业务已受理，请在会话页或工作台核对回执"
            }
        } catch (e: Exception) {
            AgentRuntime.log("RELAY", "command outcome unknown " + e.javaClass.simpleName)
            if (wsDispatched && dedupeKeyToRememberOnDeliveredOrUnknown.isNotBlank()) {
                // Frame was dispatched over an active WS session before timeout: fail closed against blind duplicate replay
                rememberSubmittedOperatorDedupeKey(dedupeKeyToRememberOnDeliveredOrUnknown)
            }
            if (e is CancellationException) throw e
            when {
                !wsDispatched -> "经理指令未发出" to "连接或提交失败，将重新识别提交"
                e is com.touchlink.android.net.WsEventAckProtocol.AckTimeout ->
                    "指令结果未知（禁重发）" to "等待服务端回执超时，请先核对工作台与微信界面"
                else -> "指令结果未知（禁重发）" to "已发出但未取得有效回执，请核对工作台与微信界面"
            }
        }
    }

    private fun serializeAuditTrail(steps: List<WeChatEsp32PinyinDraftController.AuditStep>): org.json.JSONArray {
        val arr = org.json.JSONArray()
        for (s in steps) {
            arr.put(
                JSONObject()
                    .put("seq", s.seq)
                    .put("ts_ms", s.timestampMs)
                    .put("action", s.action)
                    .put("ok", s.ok)
                    .put("detail", s.detail)
            )
        }
        return arr
    }

    private suspend fun approveHardwareDraftFromUi(
        hwDraft: WeChatEsp32PinyinDraftController.StagedHardwareDraft,
    ): JSONObject {
        val svc = AgentAccessibilityService.instance
            ?: return JSONObject().put("ok", false).put("error_code", "A11Y_DISABLED")
        if (!operatorActionInFlight.compareAndSet(false, true)) {
            return JSONObject().put("ok", false).put("error_code", "BUSY")
        }
        if (!stagedHardwareDraft.compareAndSet(hwDraft, null)) {
            operatorActionInFlight.set(false)
            return JSONObject().put("ok", false).put("error_code", "DRAFT_ALREADY_CONSUMED")
        }
        floatingBall.updateOperatorActionPrompt(
            visible = true,
            summaryText = "正在发送：${hwDraft.redactedSummary()}…",
            confirmLabel = "确认发送",
            busy = true,
        )
        return try {
            refreshPrimaryGuardFromLivePrecondition(svc)
            val env = WeChatVerifiedSendOcr.createEsp32PinyinDraftEnvironment(
                svc = svc,
                overlayGate = floatingBall,
                esp32Bridge = router.esp32Executor.internalBridge,
            )
            when (val res = WeChatEsp32PinyinDraftController.approveAndSendStagedDraft(env, hwDraft)) {
                is WeChatEsp32PinyinDraftController.SendApprovalOutcome.UiDisplayed -> {
                    AgentRuntime.log("ESP32_PY", "hardware pinyin send confirmed id=${res.draftId} steps=${res.auditTrail.size}")
                    reportOperatorOverlay("硬件拼音已发送", "已在发送侧确认右侧新气泡且输入框清空")
                    JSONObject()
                        .put("ok", true)
                        .put("draft_id", res.draftId)
                        .put("delivery_status", "ui_displayed")
                        .put("delivered_to_wechat_ui", true)
                        .put("retry_allowed", false)
                        .put("audit_steps", serializeAuditTrail(res.auditTrail))
                }
                is WeChatEsp32PinyinDraftController.SendApprovalOutcome.UnknownNoRetry -> {
                    AgentRuntime.log("ESP32_PY", "hardware pinyin send outcome unknown id=${res.draftId} code=${res.errorCode}")
                    reportOperatorOverlay("发送结果未知（禁重发）", res.reasonZh)
                    JSONObject()
                        .put("ok", false)
                        .put("draft_id", res.draftId)
                        .put("delivery_status", "unknown")
                        .put("error_code", res.errorCode)
                        .put("retry_allowed", false)
                        .put("audit_steps", serializeAuditTrail(res.auditTrail))
                }
                is WeChatEsp32PinyinDraftController.SendApprovalOutcome.RejectedBeforeTap -> {
                    AgentRuntime.log("ESP32_PY", "hardware pinyin send rejected before tap code=${res.errorCode}")
                    reportOperatorOverlay("硬件发送前拦截", res.reasonZh)
                    JSONObject()
                        .put("ok", false)
                        .put("delivery_status", "rejected")
                        .put("error_code", res.errorCode)
                        .put("error_detail", res.reasonZh)
                        .put("retry_allowed", false)
                }
            }
        } finally {
            operatorActionInFlight.set(false)
            refreshOperatorActionOverlayPrompt()
        }
    }

    private var ownerObserver: OwnerObserver? = null
    private val dispatchJournal by lazy { DispatchJournal(java.io.File(noBackupFilesDir, "dispatch")) }

    private suspend fun handleEsp32PinyinRpc(method: String, params: JSONObject): JSONObject {
        if (method == DispatchJournal.LOOKUP) return dispatchJournal.lookup(params)
        if (method == DispatchJournal.TEXT || method == DispatchJournal.ATTACHMENT) {
            val attachment = method == DispatchJournal.ATTACHMENT
            return dispatchJournal.handle(method, params, com.touchlink.android.BuildConfig.SB_DISPATCH, ready = {
                val engine = WeChatIsolationController.engine
                val live = if (attachment) engine.attachmentContact() else engine.getActiveVerifiedContact()
                !AgentRuntime.devicePaused.value && AgentAccessibilityService.instance?.isDeviceInteractiveAndUnlocked() == true &&
                    ownerObserver?.holds(live?.serverVerificationId.orEmpty()) != true && DispatchJournal.current(params, live)
            }) {
                runVerifiedRpc(if (attachment) "wechat.attachment" else "wechat.verifiedSendReply", params)
            }
        }
        if (params.has("dispatch")) return JSONObject().put("ok", false).put("error_code", "INVALID_METHOD")
        return runVerifiedRpc(method, params)
    }

    private suspend fun runVerifiedRpc(method: String, params: JSONObject): JSONObject {
        val svc = AgentAccessibilityService.instance
            ?: return JSONObject().put("ok", false).put("error_code", "A11Y_DISABLED")
        return when (method) {
            "wechat.attachment" -> WeChatAttachmentSender.handle(svc, floatingBall, params)
            "wechat.verifiedSendReply" -> {
                val guardFn: () -> com.touchlink.android.exec.ExecResult? = {
                    val actObj = JSONObject()
                        .put("type", "set_text")
                        .put("text", params.optString("target_text", ""))
                        .put("expected_stable_contact_id", params.optString("expected_stable_contact_id", ""))
                        .put("require_verified_stable_contact", params.optBoolean("require_verified_stable_contact", true))
                    val engine = WeChatIsolationController.engine
                    val gd = engine.checkActionAllowed(actObj)
                    if (params.has("dispatch") && (!svc.isDeviceInteractiveAndUnlocked() ||
                            !DispatchJournal.current(params, engine.getActiveVerifiedContact()))) {
                        com.touchlink.android.exec.ExecResult(false, "ocr_verified",
                            errorCode = "DISPATCH_STALE", detail = "出站授权或当前会话已变化")
                    } else if (!gd.allowed) {
                        com.touchlink.android.exec.ExecResult(
                            false, "ocr_verified",
                            errorCode = gd.errorCode.ifBlank { "GUARD_BLOCKED" },
                            detail = gd.reasonZh,
                        )
                    } else null
                }
                WeChatVerifiedSendOcr.executeVerifiedSendReplyCompound(
                    svc = svc,
                    overlayGate = floatingBall,
                    params = params,
                    verifyGuard = guardFn,
                )
            }
            "wechat.esp32PinyinCancel" -> {
                hardwareDraftCancelled.set(true)
                val old = stagedHardwareDraft.getAndSet(null)
                val env = WeChatVerifiedSendOcr.createEsp32PinyinDraftEnvironment(
                    svc = svc,
                    overlayGate = floatingBall,
                    esp32Bridge = router.esp32Executor.internalBridge,
                )
                val cleared = old != null && env.clearInputDraft(old)
                refreshOperatorActionOverlayPrompt()
                reportOperatorOverlay("硬件草稿已取消", if (cleared) "已清空输入框草稿" else "已取消硬件草稿")
                JSONObject()
                    .put("ok", true)
                    .put("cancelled_draft_id", old?.draftId.orEmpty())
                    .put("input_cleared", cleared)
            }
            "wechat.esp32PinyinApproveSend" -> {
                val reqDraftId = params.optString("draft_id", "").trim()
                val cur = stagedHardwareDraft.get()
                    ?: return JSONObject().put("ok", false).put("error_code", "NO_STAGED_DRAFT")
                if (reqDraftId.isNotEmpty() && cur.draftId != reqDraftId) {
                    return JSONObject().put("ok", false).put("error_code", "DRAFT_ID_MISMATCH")
                }
                approveHardwareDraftFromUi(cur)
            }
            "wechat.esp32PinyinDraft" -> {
                if (stagedHardwareDraft.get()?.isAlive(System.currentTimeMillis()) == true) {
                    return JSONObject().put("ok", false).put("error_code", "DRAFT_ALREADY_STAGED")
                }
                val expectedStableId = params.optString("stable_contact_id", "").trim()
                val targetText = params.optString("target_text", "").trim()
                val rawSegments = params.optJSONArray("segments")
                val clearOnAbort = params.optBoolean("clear_on_abort", true)
                val originalContact = WeChatIsolationController.engine.getActiveVerifiedContact()
                hardwareDraftCancelled.set(false)
                refreshPrimaryGuardFromLivePrecondition(svc)
                val env = WeChatVerifiedSendOcr.createEsp32PinyinDraftEnvironment(
                    svc = svc,
                    overlayGate = floatingBall,
                    esp32Bridge = router.esp32Executor.internalBridge,
                    cancelledChecker = { hardwareDraftCancelled.get() },
                )
                when (
                    val res = WeChatEsp32PinyinDraftController.stageControlledPinyinDraft(
                        env = env,
                        expectedStableContactId = expectedStableId,
                        targetText = targetText,
                        explicitSegments = rawSegments,
                    )
                ) {
                    is WeChatEsp32PinyinDraftController.DraftOutcome.ReadyForApproval -> {
                        stagedHardwareDraft.set(res.draft)
                        AgentRuntime.log("ESP32_PY", "staged hardware pinyin draft id=${res.draft.draftId} steps=${res.draft.auditTrail.size}")
                        refreshOperatorActionOverlayPrompt()
                        reportOperatorOverlay(
                            title = "硬件拼音草稿已核对",
                            subtitle = "整句与标点已核实，请在手机点击「确认发送」或「取消」",
                        )
                        JSONObject()
                            .put("ok", true)
                            .put("status", "ready_for_approval")
                            .put("draft_id", res.draft.draftId)
                            .put("summary", res.draft.redactedSummary())
                            .put("send_dispatched", false)
                            .put("audit_steps", serializeAuditTrail(res.draft.auditTrail))
                    }
                    is WeChatEsp32PinyinDraftController.DraftOutcome.Aborted -> {
                        val cleaned = res.partialTyped && clearOnAbort && originalContact != null &&
                            originalContact.stableContactId == expectedStableId &&
                            WeChatVerifiedSendOcr.clearDraftOnlyIfProvenOwnText(
                                svc, originalContact.windowId, expectedStableId, originalContact.serverVerificationId,
                                targetText, System.currentTimeMillis(),
                            )
                        AgentRuntime.log("ESP32_PY", "hardware pinyin draft aborted code=${res.errorCode} partial=${res.partialTyped} cleaned=$cleaned")
                        refreshOperatorActionOverlayPrompt()
                        reportOperatorOverlay("硬件拼音已中止", "${res.errorCode}: ${res.reasonZh}")
                        JSONObject()
                            .put("ok", false)
                            .put("status", "aborted")
                            .put("error_code", res.errorCode)
                            .put("error_detail", res.reasonZh)
                            .put("partial_typed", res.partialTyped)
                            .put("input_cleared", cleaned)
                            .put("send_dispatched", false)
                            .put("audit_steps", serializeAuditTrail(res.auditTrail))
                    }
                }
            }
            else -> JSONObject().put("ok", false).put("error_code", "UNSUPPORTED_METHOD")
        }
    }

    private fun disableLiveReceptionFromUser() {
        liveBottomConfirmSlot.clear()
        preResultMonitorSlot.cancelAll()
        WeChatIsolationController.cancelOcrConsentSuspension()
        stopLiveWatchLoop()
        val res = WeChatIsolationController.disableLiveReception("已手动停止接待当前会话")
        if (WeChatIsolationController.isPrepareFlowActive()) {
            rpcDispatcher.cancelActiveWork("已手动停止接待当前会话")
        }
        if (!scopedVerifyCoordinator.isScopedRoundActive() && !AgentRuntime.isRunning.value) {
            if (capture.isActive()) {
                capture.stop()
            }
            startInForeground(
                content = if (AgentRuntime.remoteActive.value) "Server 托管待命（实时接待已停止）" else "待命（实时接待已停止）",
                withMediaProjection = hasActiveMediaProjection(),
            )
        }
        reportLiveOverlay(res)
    }

    private fun startLiveWatchLoop(expectedToken: Long = WeChatIsolationController.liveEngine.currentSessionToken()) {
        liveLoopJob?.cancel()
        if (expectedToken <= 0L) {
            liveLoopJob = null
            return
        }
        liveLoopJob = scope.launch {
            while (isActive &&
                WeChatIsolationController.liveEngine.currentSessionToken() == expectedToken &&
                WeChatIsolationController.liveEngine.getStatus() != LiveReceptionStatus.IDLE
            ) {
                val svc = AgentAccessibilityService.instance
                if (svc != null) {
                    if (!svc.isDeviceInteractiveAndUnlocked()) {
                        if (WeChatIsolationController.liveEngine.currentSessionToken() == expectedToken) {
                            WeChatIsolationController.onScreenLockedOrOff()
                        }
                        break
                    }
                    if (WeChatIsolationController.liveEngine.currentSessionToken() == expectedToken &&
                        WeChatIsolationController.liveEngine.isActive()
                    ) {
                        svc.pollCurrentWeChatForLiveReception()
                        liveFlushCoordinator.flushSession(expectedToken)
                    } else if (WeChatIsolationController.liveEngine.currentSessionToken() == expectedToken) {
                        val pendingSid = WeChatIsolationController.currentPendingConsentSessionId()
                        if (pendingSid > 0L && WeChatIsolationController.isLivePreResultTransientRecheckEligible(pendingSid)) {
                            probeLivePreResultWaitingWindowOnce(
                                controller = WeChatIsolationController,
                                isUnlocked = { svc.isDeviceInteractiveAndUnlocked() },
                                preconditionProvider = { svc.capturePreResultWindowProbeSample() },
                                expectedConsentSessionId = pendingSid,
                            )
                        }
                        WeChatIsolationController.expireOcrConsentSuspensionIfNeeded()
                        WeChatIsolationController.expireLiveSessionIfReceiptExpired()
                    }
                } else {
                    if (WeChatIsolationController.liveEngine.currentSessionToken() == expectedToken) {
                        WeChatIsolationController.liveEngine.onSessionInvalidated(
                            "无障碍服务已断开，实时接待已暂停",
                            "A11Y_DISABLED",
                        )
                        AgentRuntime.setWechatLiveState(WeChatIsolationController.liveEngine.snapshotState())
                    }
                    break
                }
                delay(1000L)
            }
        }
    }

    private fun stopLiveWatchLoop() {
        liveLoopJob?.cancel()
        liveLoopJob = null
        liveFlushCoordinator.cancelActiveFlushes()
    }

    private data class PendingNotificationWake(
        val signal: WeChatNotificationSignal,
        val receivedAtMs: Long,
    )

    private var patrolBinding: com.touchlink.android.wechat.WeChatBindingSnapshot? = null
    private var autoDutyLoopJob: Job? = null
    private var listenerWatchJob: Job? = null
    private val autoDutyWakeChannel = Channel<Unit>(Channel.CONFLATED)
    private val pendingPrimaryNotifications = ConcurrentLinkedQueue<PendingNotificationWake>()
    private val pendingOpenContactQueue = LinkedHashMap<String, com.touchlink.android.wechat.VerifiedContactSession>()
    private val pendingOpenRetryCountByContact = ConcurrentHashMap<String, Int>()
    private val lastCustomerTailAnchor = ConcurrentHashMap<String, String>()
    private val homeUnreadJumps = WeChatOcrChatNavigator.HomeUnreadJumps()
    @Volatile
    private var lastHomeFoldCollapseAtMs: Long = 0L
    private var expandedByPatrolWindow: Int? = null
    private var pinnedExpansionAttempted = false
    private var pinnedScanSwipesRemaining = 0
    @Volatile
    private var notifRebindConsecutiveAttempts: Int = 0
    @Volatile
    private var lastNotifComponentToggleAtMs: Long = 0L
    @Volatile
    private var notifUnboundAlertLogged: Boolean = false
    @Volatile
    private var lastAutoVerifyFlowId: String = ""
    @Volatile
    private var autoVerifyAttemptCount: Int = 0
    @Volatile
    private var autoVerifyLastAttemptAtMs: Long = 0L
    private val lastSeenHomePreviewByContact = ConcurrentHashMap<String, String>()
    private val checkedServerTailPairByContact = ConcurrentHashMap<String, String>()
    private val lastSeenHomeRowTimeByContact = ConcurrentHashMap<String, String>()
    private val deliveredBubbleNormsByContact = ConcurrentHashMap<String, LinkedHashSet<String>>()
    private val deliveredAfterSelfPairByContact = ConcurrentHashMap<String, Pair<String, Int>>()
    private val lastMediaSynthTriggerKeyByContact = ConcurrentHashMap<String, String>()
    private val hydratedDedupScopeKeyByContact = ConcurrentHashMap<String, String>()
    private val unreadHomeTriggerAtMs = ConcurrentHashMap<String, Long>()
    private val unreadHomeTriggerCountByContact = ConcurrentHashMap<String, Int>()
    private val unreadHomePreviewByContact = ConcurrentHashMap<String, String>()
    private val unreadHomeHasEvidenceByContact = ConcurrentHashMap<String, Boolean>()
    private val wechatRichMediaPreviewRe =
        Regex("""^\[(视频号|视频|图片|动画表情|语音|音乐|链接|小程序|文件|位置|聊天记录|名片|直播)\]""")
    private val wechatCardWithOcrPreviewRe =
        Regex("""^\[(视频号|视频|链接|小程序|音乐|直播)\]""")
    private val recentNotifTextByContact = ConcurrentHashMap<String, Pair<String, Long>>()
    private val lastAutoGuidedFlowId = AtomicReference<String>("")
    private val hasReportedCleanSinceConnect = AtomicBoolean(false)
    private val managedReconcileTracker = com.touchlink.android.wechat.ManagedContactReconcileTracker()
    @Volatile
    private var autoDutyStartedAtMs: Long = 0L
    @Volatile
    private var lastNotifRebindAttemptAtMs: Long = 0L
    @Volatile
    private var showingPermissionGuidanceBanner: Boolean = false
    @Volatile
    private var showingPrimaryLoginGuidanceBanner: Boolean = false
    @Volatile
    private var lastAutoMeTabAttemptAtMs: Long = 0L
    @Volatile
    private var lastIdleScanAttemptMs = 0L
    private var pendingIdleLaunchMs = 0L
    private var lastPrivateChatAutoOcrAtMs: Long = 0L
    @Volatile
    private var lastObservedPrivateChatScreen: Boolean = false
    @Volatile
    private var lastHomeCleanReportAtMs: Long = 0L
    @Volatile
    private var lastRpcBusyAtMs: Long = 0L
    @Volatile
    private var nonHomeIdleSinceAtMs: Long = 0L
    private var waitingForReplyIn: Pair<String, Int>? = null

    private fun openSystemPermissionSettings(action: String) {
        runCatching {
            val intent = Intent(action).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }
    }

    private fun runSilentWindowOcrDirect(
        svc: AgentAccessibilityService,
        ocrMode: String,
        targetCustomer: String,
        explicitBottomConfirmTap: Boolean,
    ) {
        val settings = SettingsStore(this).load()
        WeChatIsolationController.syncSettings(settings)
        val expectedWechatId = WeChatIsolationController.effectiveBoundWechatId(settings)
        val capturedEpoch = WeChatIsolationController.engine.currentContactVerificationEpoch()
        val capturedFlowId = if (ocrMode == "verify_step") {
            val blocked = WeChatIsolationController.engine.expirePendingContactVerificationIfNeeded()
            if (blocked != null) {
                WeChatIsolationController.updateContactRuntimeState(blocked)
                handleContactVerificationResult(blocked)
                showVerificationReceipt(blocked.step, blocked.errorCode)
                return
            }
            WeChatIsolationController.engine.currentPendingVerificationFlowId()
        } else {
            ""
        }

        scope.launch {
            try {
                val requirePrimary = ocrMode != "me_tab" && ocrMode != "verify_step"
                val frame = WeChatOcrChatNavigator.captureSilentPrimaryWindowOcr(
                    svc = svc,
                    recheckMeId = ocrMode == "me_tab" || ocrMode == "verify_step",
                    requirePrimaryVerified = requirePrimary,
                    ocrTimeoutMs = 6_500L,
                )
                if (frame == null) {
                    reportOcrLaunchError(ocrMode, "未能读取当前主微信单窗口画面，请确认主微信位于前台", "OCR_WINDOW_UNAVAILABLE")
                    return@launch
                }
                val blocks = frame.blocks
                val winId = frame.windowId
                val windowInput = com.touchlink.android.wechat.WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    windowTitle = frame.windowTitle,
                    windowId = winId,
                    nodeCount = 0,
                    nodes = emptyList(),
                    visibleWindows = frame.visibleWindows,
                    sampleGuardNowInsideLock = true,
                )
                if (ocrMode == "me_tab") {
                    val meRes = WeChatChatBackfillVerifier.verifyMeTabFromOcr(blocks, expectedWechatId)
                    if (!meRes.ok) {
                        val safeErr = WeChatPrivacySanitizer.redactStrictWeChatMessage(meRes.reasonZh)
                        reportBackfillOutcome("${meRes.errorCode}: $safeErr", isError = true)
                        return@launch
                    }
                    val decision = WeChatIsolationController.engine.verifyPrimaryFromLocalOcr(
                        observedWechatId = meRes.observedWechatId,
                        windowId = winId,
                    )
                    WeChatIsolationController.updateRuntimeVerification(decision)
                    if (!decision.allowed) {
                        val safeErr = WeChatPrivacySanitizer.redactStrictWeChatMessage(decision.reasonZh)
                        reportBackfillOutcome("${decision.errorCode}: $safeErr", isError = true)
                    } else {
                        reportBackfillOutcome("✓ 主微信账号已永久核验，自动值守中", isError = false)
                    }
                    return@launch
                }

                if (ocrMode == "verify_step") {
                    var res = WeChatIsolationController.onOcrContactVerificationStep(
                        ocrBlocks = blocks,
                        windowInput = windowInput,
                        explicitOneTimeUserConsent = true,
                        expectedFlowId = capturedFlowId,
                        expectedVerificationEpoch = capturedEpoch,
                    )
                    if (!res.ok && res.step == "need_contact_profile" &&
                        WeChatOcrChatNavigator.classifyScreen(frame) is WeChatOcrChatNavigator.PrimaryScreenKind.PrivateChat
                    ) {
                        val autoProf = WeChatOcrChatNavigator.autoCompleteProfileStepFromPrivateChat(
                            svc = svc,
                            chatFrame = frame,
                            expectedFlowId = capturedFlowId,
                            expectedEpoch = capturedEpoch,
                        )
                        if (autoProf != null) {
                            res = autoProf
                        }
                    }
                    if (!res.ok) showVerificationReceipt(res.step, res.errorCode)
                    return@launch
                }

                if (ocrMode == "live_baseline" || ocrMode == "live_increment" || ocrMode == "live_resume" || ocrMode == "operator_command") {
                    val detectedChat = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(blocks)
                    if (detectedChat.isPrivateChat && !detectedChat.isGroup && detectedChat.chatTitle.isNotBlank()) {
                        val preferredRole = if (ocrMode == "operator_command") ContactVerificationRole.MANAGER else ContactVerificationRole.CUSTOMER
                        WeChatIsolationController.engine.activatePermanentContactByChatTitleOnSoleWindow(
                            chatTitle = detectedChat.chatTitle,
                            windowId = winId,
                            osWindowUserMatchPrimary = frame.osWindowUserMatchPrimary,
                            visibleWindows = frame.visibleWindows,
                            preferredRole = preferredRole,
                        )
                        WeChatIsolationController.updateRuntimeVerification(
                            WeChatIsolationController.engine.checkScreenshotAllowed()
                        )
                    }
                    val guardDecision = WeChatIsolationController.engine.checkScreenshotAllowed()
                    val wsOnline = AgentRuntime.wsState.value == WsConnState.REGISTERED
                    val unlocked = svc.isDeviceInteractiveAndUnlocked()
                    if (ocrMode == "operator_command") {
                        stageOperatorCommandFromOcr(blocks, windowInput, guardDecision, wsOnline, unlocked)
                        return@launch
                    }
                    val res = when {
                        ocrMode == "live_baseline" && explicitBottomConfirmTap ->
                            WeChatIsolationController.confirmAndEnableLiveReceptionFromOcr(
                                ocrBlocks = blocks,
                                windowInput = windowInput,
                                guardDecision = guardDecision,
                                wsOnline = wsOnline,
                                screenUnlocked = unlocked,
                                explicitOneTimeUserConsent = true,
                            )
                        ocrMode == "live_baseline" ->
                            WeChatIsolationController.enableLiveReceptionFromOcr(
                                ocrBlocks = blocks,
                                windowInput = windowInput,
                                guardDecision = guardDecision,
                                wsOnline = wsOnline,
                                screenUnlocked = unlocked,
                                explicitOneTimeUserConsent = true,
                            )
                        ocrMode == "live_resume" ->
                            WeChatIsolationController.resumeInterruptedLiveFromOcr(
                                ocrBlocks = blocks,
                                windowInput = windowInput,
                                guardDecision = guardDecision,
                                wsOnline = wsOnline,
                                screenUnlocked = unlocked,
                                priorTailAnchorText = targetCustomer.trim(),
                            )
                        else ->
                            WeChatIsolationController.stepLiveReceptionFromOcr(
                                ocrBlocks = blocks,
                                windowInput = windowInput,
                                guardDecision = guardDecision,
                                wsOnline = wsOnline,
                                screenUnlocked = unlocked,
                                explicitOneTimeUserConsent = true,
                            )
                    }
                    if (res.status == LiveReceptionStatus.ACTIVE && res.sessionToken > 0L) {
                        startLiveWatchLoop(res.sessionToken)
                        if (res.pendingCount > 0) {
                            liveFlushCoordinator.launchFlush(scope, res.sessionToken)
                        }
                    }
                    reportLiveOverlay(res)
                    return@launch
                }

                // Default single-chat OCR backfill / auto-detect
                var matchedPermanentCustomerTitle = ""
                val detectedChatForBackfill = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(blocks)
                if (detectedChatForBackfill.isPrivateChat && !detectedChatForBackfill.isGroup && detectedChatForBackfill.chatTitle.isNotBlank()) {
                    val matchedPermanent = WeChatIsolationController.engine.activatePermanentContactByChatTitleOnSoleWindow(
                        chatTitle = detectedChatForBackfill.chatTitle,
                        windowId = winId,
                        osWindowUserMatchPrimary = frame.osWindowUserMatchPrimary,
                        visibleWindows = frame.visibleWindows,
                    )
                    if (matchedPermanent?.role == ContactVerificationRole.CUSTOMER) {
                        matchedPermanentCustomerTitle = matchedPermanent.displayTitle.trim()
                    }
                    WeChatIsolationController.updateRuntimeVerification(
                        WeChatIsolationController.engine.checkScreenshotAllowed()
                    )
                    if (matchedPermanent?.role == ContactVerificationRole.MANAGER) {
                        stageOperatorCommandFromOcr(
                            blocks = blocks,
                            input = windowInput,
                            decision = WeChatIsolationController.engine.checkScreenshotAllowed(),
                            online = AgentRuntime.wsState.value == WsConnState.REGISTERED,
                            unlocked = svc.isDeviceInteractiveAndUnlocked(),
                        )
                        return@launch
                    }
                }
                val decision = WeChatIsolationController.engine.checkScreenshotAllowed()
                val latestSettings = SettingsStore(this@AgentForegroundService).load()
                val bindingSnapshot = WeChatIsolationController.captureBindingSnapshot(latestSettings)
                bindingSnapshot.validationError()?.let { (code, reason) ->
                    reportBackfillOutcome("$code: $reason", isError = true)
                    return@launch
                }
                val effectiveTargetCustomer = targetCustomer.ifBlank { matchedPermanentCustomerTitle }
                val rawVerifiedContact = WeChatIsolationController.engine.getVerifiedContactForCustomer(effectiveTargetCustomer)
                val verifiedContact = rawVerifiedContact?.takeIf { it.matchesBindingSnapshot(bindingSnapshot) }
                val extract = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                    ocrBlocks = blocks,
                    targetCustomerName = effectiveTargetCustomer,
                    guardDecision = decision,
                    expectedWechatId = WeChatIsolationController.effectiveBoundWechatId(latestSettings),
                    pkgHint = WECHAT_PACKAGE,
                    windowTitleHint = frame.windowTitle,
                    alreadyCapturedKeys = WeChatIsolationController.engine.snapshotBackfillDedupKeys(),
                    verifiedContact = verifiedContact,
                    priorViewportsByScope = WeChatIsolationController.engine.snapshotBackfillViewports(),
                    visibleWindows = frame.visibleWindows,
                    bindingSnapshot = bindingSnapshot,
                )
                if (!extract.ok) {
                    val safeErr = WeChatPrivacySanitizer.redactStrictWeChatMessage(extract.errorReasonZh)
                    reportBackfillOutcome("${extract.errorCode}: $safeErr", isError = true)
                    return@launch
                }
                submitVerifiedBackfill(
                    extract = extract,
                    captureConsentMode = "a11y_window_screenshot_consent",
                    windowId = winId,
                    verifiedContact = verifiedContact,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val (errCode, safeMsg) = classifySafeOcrFailure(t)
                reportOcrLaunchError(ocrMode, safeMsg, errCode)
            }
        }
    }

    private fun isAccessibilityEnabledInSystemSettings(): Boolean {
        val enabled = runCatching {
            Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull().orEmpty()
        return enabled.contains("$packageName/")
    }

    private fun startAutoDutyWatcher() {
        if (autoDutyLoopJob?.isActive == true) return
        autoDutyStartedAtMs = android.os.SystemClock.elapsedRealtime()
        WeChatNotificationListenerService.ensureComponentEnabled(this)
        listenerWatchJob?.cancel()
        listenerWatchJob = scope.launch {
            while (isActive && AgentRuntime.remoteActive.value) {
                checkNotificationBinding()
                delay(1_500L)
            }
        }
        autoDutyLoopJob = scope.launch {
            while (isActive && AgentRuntime.remoteActive.value) {
                try {
                    autoDutyTick()
                    // A running loop behind the system chooser is not a usable patrol.
                    // Invalidate both samples until we actually read WeChat again.
                    val blocked = AgentAccessibilityService.instance?.getVisibleAppWindowMetas()
                        ?.any { it.pkg == PrimaryWeChatLaunch.CHOOSER } == true
                    if (blocked) AgentRuntime.lastWeChatScanElapsedMs = 0L
                    AgentRuntime.lastDutyTickElapsedMs = if (blocked) 0L else android.os.SystemClock.elapsedRealtime()
                } catch (ce: CancellationException) {
                    if (!isActive) throw ce
                    AgentRuntime.log("AUTO_DUTY", "patrol_interrupted")
                } catch (e: Exception) {
                    AgentRuntime.log("AUTO_DUTY", "patrol_failed type=${e.javaClass.simpleName}")
                }
                withTimeoutOrNull(1500L) { autoDutyWakeChannel.receive() }
            }
        }
    }

    private fun stopAutoDutyWatcher() {
        listenerWatchJob?.cancel()
        listenerWatchJob = null
        autoDutyLoopJob?.cancel()
        autoDutyLoopJob = null
        AgentRuntime.lastDutyTickElapsedMs = 0L
        AgentRuntime.lastWeChatScanElapsedMs = 0L
        pendingIdleLaunchMs = 0L
        showingPermissionGuidanceBanner = false
        notifRebindConsecutiveAttempts = 0
        notifUnboundAlertLogged = false
        lastNotifRebindAttemptAtMs = 0L
        pendingPrimaryNotifications.clear()
        resetPatrolState()
        patrolBinding = null
        floatingBall.clearGuidanceAction()
    }

    // Run independently of accessibility startup and long OCR calls.
    private fun checkNotificationBinding() {
        if (WeChatNotificationListenerService.connected.value) {
            notifRebindConsecutiveAttempts = 0
            notifUnboundAlertLogged = false
            lastNotifRebindAttemptAtMs = 0L
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val listenerEnabled = WeChatIsolationController.isNotificationListenerEnabled(this)
        val strategy = PatrolRecovery.nextRebindStrategy(
            enabled = listenerEnabled,
            connected = false,
            elapsedMs = now - autoDutyStartedAtMs,
            sinceAttemptMs = if (lastNotifRebindAttemptAtMs == 0L) Long.MAX_VALUE else now - lastNotifRebindAttemptAtMs,
            sinceToggleMs = if (lastNotifComponentToggleAtMs == 0L) Long.MAX_VALUE else now - lastNotifComponentToggleAtMs,
            consecutiveAttempts = notifRebindConsecutiveAttempts,
        )
        if (strategy == PatrolRecovery.NotificationRebindStrategy.NONE) return
        lastNotifRebindAttemptAtMs = now
        val useToggle = strategy == PatrolRecovery.NotificationRebindStrategy.TOGGLE_COMPONENT_AND_REBIND
        if (useToggle) {
            lastNotifComponentToggleAtMs = now
        }
        notifRebindConsecutiveAttempts++
        WeChatNotificationListenerService.requestRebindIfEnabled(
            context = this,
            toggleComponentFallback = useToggle,
        )
        if (PatrolRecovery.hasRebindFailed(listenerEnabled, false, notifRebindConsecutiveAttempts) &&
            !notifUnboundAlertLogged
        ) {
            notifUnboundAlertLogged = true
            AgentRuntime.log("ISO", "[ALERT] 微信通知监听已授权但系统未绑定，后台通知唤醒暂不可用")
            updateNotif("通知监听未连接，请检查通知读取权限")
        }
    }

    private fun resetPatrolState() {
        WeChatOcrChatNavigator.recentArrival = null
        waitingForReplyIn = null
        nonHomeIdleSinceAtMs = 0L
        synchronized(pendingOpenContactQueue) { pendingOpenContactQueue.clear() }
        pendingOpenRetryCountByContact.clear()
        recentNotifTextByContact.clear()
        unreadHomeTriggerAtMs.clear()
        unreadHomeTriggerCountByContact.clear()
        unreadHomePreviewByContact.clear()
        lastCustomerTailAnchor.clear()
        deliveredBubbleNormsByContact.clear()
        deliveredAfterSelfPairByContact.clear()
        lastMediaSynthTriggerKeyByContact.clear()
        hydratedDedupScopeKeyByContact.clear()
        lastSeenHomePreviewByContact.clear()
        checkedServerTailPairByContact.clear()
        lastSeenHomeRowTimeByContact.clear()
        unreadHomeHasEvidenceByContact.clear()
        hasReportedCleanSinceConnect.set(false)
        managedReconcileTracker.reset()
        lastHomeCleanReportAtMs = 0L
    }

    private fun dedupPrefs() = getSharedPreferences("patrol_dedup_state_v1", MODE_PRIVATE)

    private fun dedupScopeKey(subscriptionId: String, bindingVersion: Int?, sid: String): String {
        val sub = subscriptionId.trim()
        val bv = bindingVersion ?: 0
        return if (sub.isNotEmpty() && bv > 0 && sid.isNotBlank()) "$sub|$bv|$sid" else ""
    }

    private fun hydratePatrolDedupIfNeeded(subscriptionId: String, bindingVersion: Int?, sid: String) {
        val scopeKey = dedupScopeKey(subscriptionId, bindingVersion, sid)
        if (scopeKey.isEmpty() || hydratedDedupScopeKeyByContact[sid] == scopeKey) return
        hydratedDedupScopeKeyByContact[sid] = scopeKey
        val raw = runCatching { dedupPrefs().getString(scopeKey, null) }.getOrNull().orEmpty()
        if (raw.isBlank()) return
        runCatching {
            val obj = JSONObject(raw)
            val arr = obj.optJSONArray("delivered")
            if (arr != null) {
                val set = deliveredBubbleNormsByContact.computeIfAbsent(sid) { LinkedHashSet() }
                synchronized(set) {
                    for (i in 0 until arr.length()) {
                        val v = arr.optString(i).trim()
                        if (v.isNotEmpty()) set.add(v)
                    }
                    while (set.size > 32) {
                        val it = set.iterator()
                        if (it.hasNext()) { it.next(); it.remove() } else break
                    }
                }
            }
            val tail = obj.optString("tail", "").trim()
            if (tail.isNotEmpty() && lastCustomerTailAnchor[sid].isNullOrBlank()) {
                lastCustomerTailAnchor[sid] = tail
            }
            val selfKey = obj.optString("selfKey", "").trim()
            val selfOcc = obj.optInt("selfOcc", -1)
            if (selfKey.isNotEmpty() && selfOcc >= 0 && deliveredAfterSelfPairByContact[sid] == null) {
                deliveredAfterSelfPairByContact[sid] = selfKey to selfOcc
            }
            val mediaTrigger = obj.optString("mediaTrigger", "").trim()
            if (mediaTrigger.isNotEmpty()) lastMediaSynthTriggerKeyByContact[sid] = mediaTrigger
        }
    }

    private fun persistPatrolDedup(subscriptionId: String, bindingVersion: Int?, sid: String) {
        val scopeKey = dedupScopeKey(subscriptionId, bindingVersion, sid)
        if (scopeKey.isEmpty()) return
        val delivered = deliveredBubbleNormsByContact[sid]?.let { set ->
            synchronized(set) { set.toList() }
        }.orEmpty()
        val obj = JSONObject().apply {
            put("delivered", org.json.JSONArray(delivered))
            put("tail", lastCustomerTailAnchor[sid].orEmpty())
            deliveredAfterSelfPairByContact[sid]?.let { (k, o) ->
                put("selfKey", k)
                put("selfOcc", o)
            }
            put("mediaTrigger", lastMediaSynthTriggerKeyByContact[sid].orEmpty())
        }
        runCatching { dedupPrefs().edit().putString(scopeKey, obj.toString()).apply() }
    }

    private suspend fun autoDutyTick() {
        val svc = AgentAccessibilityService.instance
        if (svc == null) {
            // Avoid flashing a false "需开启无障碍服务" banner during the first ~4s while Android binds
            // AgentAccessibilityService if the service is already enabled in Settings.Secure!
            if (isAccessibilityEnabledInSystemSettings() &&
                android.os.SystemClock.elapsedRealtime() - autoDutyStartedAtMs < 4_500L
            ) {
                return
            }
            showingPermissionGuidanceBanner = true
            floatingBall.updateGuidanceAction(
                visible = true,
                label = "去开启",
                colorHex = "#DC2626",
                onTap = { openSystemPermissionSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS) },
            )
            val render = overlayCoordinator.onReceptionUpdate(
                title = "需开启无障碍服务",
                subtitle = "点「去开启」授权后即可全自动收发",
                showBackfillActions = false,
                liveActive = false,
                isShow = true,
            )
            if (render != null) mainHandler.post { applyOverlayRenderState(render) }
            return
        }

        if (!WeChatNotificationListenerService.connected.value &&
            android.os.SystemClock.elapsedRealtime() - autoDutyStartedAtMs >= 4_500L
        ) {
            val listenerEnabled = WeChatIsolationController.isNotificationListenerEnabled(this)
            val failed = PatrolRecovery.hasRebindFailed(listenerEnabled, false, notifRebindConsecutiveAttempts)
            showingPermissionGuidanceBanner = true
            floatingBall.updateGuidanceAction(
                visible = !listenerEnabled || failed,
                label = "去开启",
                colorHex = "#D97706",
                onTap = { openSystemPermissionSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) },
            )
            val render = overlayCoordinator.onReceptionUpdate(
                title = if (failed) {
                    "通知监听重连失败"
                } else if (listenerEnabled) {
                    "通知监听正在重连"
                } else {
                    "需开启通知读取权限"
                },
                subtitle = if (listenerEnabled && !failed) {
                    "正在自动恢复微信通知监听，暂时无法接收后台提醒"
                } else if (listenerEnabled) {
                    "已授权但系统未绑定，后台通知将漏接；请点「去开启」重开开关"
                } else {
                    "点「去开启」授权后可捕获后台新消息通知"
                },
                showBackfillActions = false,
                liveActive = false,
                isShow = true,
            )
            if (render != null) mainHandler.post { applyOverlayRenderState(render) }
        } else {
            if (!WeChatIsolationController.engine.hasPendingContactVerification()) {
                floatingBall.clearGuidanceAction()
                if (showingPermissionGuidanceBanner) {
                    showingPermissionGuidanceBanner = false
                    val render = overlayCoordinator.onReceptionUpdate(
                        title = "灵指 · 自动值守中",
                        subtitle = "新来信与经理指令均自动识别处理",
                        showBackfillActions = false,
                        liveActive = true,
                        isShow = true,
                    )
                    if (render != null) mainHandler.post { applyOverlayRenderState(render) }
                }
            }
        }

        if (rpcDispatcher.isBusy()) {
            lastRpcBusyAtMs = System.currentTimeMillis()
        }
        if (AgentRuntime.devicePaused.value ||
            !svc.isDeviceInteractiveAndUnlocked() ||
            rpcDispatcher.isBusyOrRecentlyActive(5_500L) ||
            WeChatIsolationController.isPrepareFlowActive() ||
            operatorActionInFlight.get() ||
            overlayCoordinator.isTaskRunning()
        ) {
            return
        }

        // 1. If a first-time contact verification flow is pending, auto-clear if already expired or
        // already permanently verified under the current binding; otherwise auto-complete with a
        // bounded retry cap so a stuck verification can never starve AUTO_DUTY patrol forever.
        if (WeChatIsolationController.engine.hasPendingContactVerification()) {
            val expiredRes = WeChatIsolationController.engine.expirePendingContactVerificationIfNeeded()
            val pendingMeta = WeChatIsolationController.engine.currentPendingVerificationFlowMeta()
            if (expiredRes != null || pendingMeta == null || pendingMeta.expired) {
                lastAutoVerifyFlowId = ""
                autoVerifyAttemptCount = 0
                WeChatIsolationController.engine.cancelContactVerificationFlow()
                floatingBall.clearGuidanceAction()
                val render = overlayCoordinator.onReceptionUpdate(
                    title = "灵指 · 自动值守中",
                    subtitle = "新来信与经理指令均自动识别处理",
                    showBackfillActions = false,
                    liveActive = true,
                    isShow = true,
                )
                if (render != null) mainHandler.post { applyOverlayRenderState(render) }
                AgentRuntime.log("VFY", "待核验流程已过期，已自动清理并恢复正常巡检")
            } else if (pendingMeta.expectedStableContactId.isNotBlank() &&
                WeChatIsolationController.engine.isContactAlreadyPermanentlyVerified(
                    pendingMeta.role,
                    pendingMeta.expectedStableContactId,
                )
            ) {
                lastAutoVerifyFlowId = ""
                autoVerifyAttemptCount = 0
                WeChatIsolationController.engine.cancelContactVerificationFlow()
                floatingBall.clearGuidanceAction()
                val render = overlayCoordinator.onReceptionUpdate(
                    title = "灵指 · 自动值守中",
                    subtitle = "新来信与经理指令均自动识别处理",
                    showBackfillActions = false,
                    liveActive = true,
                    isShow = true,
                )
                if (render != null) mainHandler.post { applyOverlayRenderState(render) }
                AgentRuntime.log(
                    "VFY",
                    "目标联系人已存在有效永久核验凭证，自动清理冗余待核验流程 role=${pendingMeta.role.wire} stable=${pendingMeta.expectedStableContactId}",
                )
            } else {
                val flowId = pendingMeta.flowId
                val epoch = WeChatIsolationController.engine.currentContactVerificationEpoch()
                if (flowId != lastAutoVerifyFlowId) {
                    lastAutoVerifyFlowId = flowId
                    autoVerifyAttemptCount = 0
                    autoVerifyLastAttemptAtMs = 0L
                }
                if (autoVerifyAttemptCount >= 3) {
                    WeChatIsolationController.engine.cancelContactVerificationFlow()
                    lastAutoVerifyFlowId = ""
                    autoVerifyAttemptCount = 0
                    floatingBall.clearGuidanceAction()
                    val render = overlayCoordinator.onReceptionUpdate(
                        title = "灵指 · 自动值守中",
                        subtitle = "自动核验已暂停，正常巡检已恢复",
                        showBackfillActions = false,
                        liveActive = true,
                        isShow = true,
                    )
                    if (render != null) mainHandler.post { applyOverlayRenderState(render) }
                    AgentRuntime.log(
                        "VFY",
                        "[ALERT] 自动联系人核验连续失败 3 次已停止后台循环，避免阻塞正常巡检 role=${pendingMeta.role.wire}",
                    )
                } else {
                    val soleWeChat = WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc)
                    if (soleWeChat == null) {
                        if (flowId.isNotBlank() && lastAutoGuidedFlowId.getAndSet(flowId) != flowId) {
                            WeChatOcrChatNavigator.launchPrimaryWeChatHome(this@AgentForegroundService)
                        }
                        floatingBall.updateGuidanceAction(
                            visible = true,
                            label = "去微信",
                            colorHex = "#2563EB",
                            onTap = { WeChatOcrChatNavigator.launchPrimaryWeChatHome(this@AgentForegroundService) },
                        )
                        reportVerifyOverlay("请打开目标私聊窗口，打开后自动完成永久核验", "等待打开目标私聊")
                        return
                    }
                    floatingBall.updateGuidanceAction(
                        visible = true,
                        label = "立即核验",
                        colorHex = "#2563EB",
                        onTap = { runContactVerificationStep() },
                    )
                    val verifyNowMs = System.currentTimeMillis()
                    if (WeChatOcrChatNavigator.canUseSilentWindowOcr(svc) && verifyNowMs - autoVerifyLastAttemptAtMs >= 4_000L) {
                        autoVerifyLastAttemptAtMs = verifyNowMs
                        autoVerifyAttemptCount++
                        val frame = WeChatOcrChatNavigator.captureSilentPrimaryWindowOcr(
                            svc = svc,
                            recheckMeId = true,
                            requirePrimaryVerified = false,
                            ocrTimeoutMs = 5_500L,
                        )
                        if (frame != null) {
                            val winIn = com.touchlink.android.wechat.WindowObservationInput(
                                pkg = WECHAT_PACKAGE,
                                windowTitle = frame.windowTitle,
                                windowId = frame.windowId,
                                nodeCount = 0,
                                nodes = emptyList(),
                                visibleWindows = frame.visibleWindows,
                                sampleGuardNowInsideLock = true,
                            )
                            var res = WeChatIsolationController.onOcrContactVerificationStep(
                                ocrBlocks = frame.blocks,
                                windowInput = winIn,
                                explicitOneTimeUserConsent = true,
                                expectedFlowId = flowId,
                                expectedVerificationEpoch = epoch,
                            )
                            if (!res.ok && res.step == "need_contact_profile" &&
                                WeChatOcrChatNavigator.classifyScreen(frame) is WeChatOcrChatNavigator.PrimaryScreenKind.PrivateChat
                            ) {
                                WeChatOcrChatNavigator.autoCompleteProfileStepFromPrivateChat(
                                    svc = svc,
                                    chatFrame = frame,
                                    expectedFlowId = flowId,
                                    expectedEpoch = epoch,
                                )?.let { res = it }
                            }
                            if (res.ok) {
                                lastAutoVerifyFlowId = ""
                                autoVerifyAttemptCount = 0
                            }
                        }
                    }
                    return
                }
            }
        }

        if (AgentRuntime.wsState.value != WsConnState.REGISTERED) {
            WeChatOcrChatNavigator.recentArrival = null
            hasReportedCleanSinceConnect.set(false)
            managedReconcileTracker.reset()
            homeUnreadJumps.reset()
            pinnedExpansionAttempted = false
            lastHomeCleanReportAtMs = 0L
            return
        }
        if (!WeChatOcrChatNavigator.canUseSilentWindowOcr(svc)) {
            return
        }

        val settings = SettingsStore(this).load()
        val patrolSnapshot = WeChatIsolationController.captureBindingSnapshot(settings)
        if (patrolBinding != null && patrolBinding != patrolSnapshot) {
            pendingIdleLaunchMs = 0L
            pendingPrimaryNotifications.clear()
            resetPatrolState()
        }
        patrolBinding = patrolSnapshot
        val boundWechatId = WeChatIsolationController.effectiveBoundWechatId(settings).trim()
        val soleMeta = WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc)

        // 2. Auto-verify Primary WeChat `我` tab if boundWechatId is set and primary login is not yet verified!
        if (soleMeta != null && boundWechatId.isNotBlank()) {
            WeChatIsolationController.engine.restorePermanentPrimaryOnSoleWindow(
                windowId = soleMeta.first.windowId,
                osWindowUserMatchPrimary = soleMeta.first.osWindowUserMatchPrimary,
                visibleWindows = soleMeta.second,
            )
            val gd = WeChatIsolationController.engine.checkScreenshotAllowed()
            val nowMs = System.currentTimeMillis()
            if (gd.allowed && gd.inAppAccountVerified && showingPrimaryLoginGuidanceBanner) {
                showingPrimaryLoginGuidanceBanner = false
                val render = overlayCoordinator.onReceptionUpdate(
                    title = "灵指 · 自动值守中",
                    subtitle = "新来信与经理指令均自动识别处理",
                    showBackfillActions = false,
                    liveActive = true,
                    isShow = true,
                )
                if (render != null) mainHandler.post { applyOverlayRenderState(render) }
            } else if ((!gd.allowed || !gd.inAppAccountVerified) && nowMs - lastAutoMeTabAttemptAtMs >= 12_000L) {
                lastAutoMeTabAttemptAtMs = nowMs
                val (okMe, _) = WeChatOcrChatNavigator.autoVerifyPrimaryMeTab(svc, boundWechatId)
                if (okMe) {
                    showingPrimaryLoginGuidanceBanner = false
                    AgentRuntime.log("AUTO_DUTY", "主微信「我」页已自动静默核验通过 wxid=$boundWechatId")
                } else {
                    showingPrimaryLoginGuidanceBanner = true
                    val render = overlayCoordinator.onReceptionUpdate(
                        title = "请登录或切回主微信首页",
                        subtitle = "请确认已登录主微信「$boundWechatId」，进入首页后自动核验",
                        showBackfillActions = false,
                        liveActive = false,
                        isShow = true,
                    )
                    if (render != null) mainHandler.post { applyOverlayRenderState(render) }
                    return
                }
            }
        }

        val profile = WeChatIsolationController.getActiveManagedProfile()
        val needsReconcile = profile.needsUnreadReconcile
        val reconcileEpoch = profile.reconcileEpoch
        val managedSeeds = profile.permanentVerifiedContacts
        val homePackage by lazy {
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .resolveActivity(packageManager)?.packageName
        }
        fun mayLaunchPrimary() = profile.active && profile.cloneSlot == "primary" &&
            boundWechatId.isNotBlank() && boundWechatId == profile.wechatId &&
            profile.subscriptionId == patrolSnapshot.subscriptionId && profile.bindingVersion == patrolSnapshot.bindingVersion &&
            WeChatIsolationController.getActiveManagedProfile().let {
                it.active && it.cloneSlot == profile.cloneSlot && it.wechatId == boundWechatId &&
                    it.permanentVerifiedContacts == managedSeeds && it.reconcileEpoch == profile.reconcileEpoch &&
                    it.needsUnreadReconcile == needsReconcile
            } &&
            WeChatIsolationController.isBindingSnapshotStillCurrent(patrolSnapshot) &&
            AgentRuntime.remoteActive.value && AgentRuntime.wsState.value == WsConnState.REGISTERED &&
            !AgentRuntime.devicePaused.value && !rpcDispatcher.isBusyOrRecentlyActive(5_500L) &&
            !WeChatIsolationController.isPrepareFlowActive() && !operatorActionInFlight.get() &&
            !overlayCoordinator.isTaskRunning()
        fun sameRound() = WeChatIsolationController.getActiveManagedProfile().let {
            it.active && it.subscriptionId == patrolSnapshot.subscriptionId && it.bindingVersion == patrolSnapshot.bindingVersion &&
                it.reconcileEpoch == reconcileEpoch && it.permanentVerifiedContacts == managedSeeds &&
                it.reconcileTailProofs == profile.reconcileTailProofs && it.needsUnreadReconcile
        }
        val expectedReconcileIds = managedSeeds.map { it.stableContactId }.filter { it.isNotBlank() }.distinct()
        managedReconcileTracker.syncEpoch(
            subscriptionId = patrolSnapshot.subscriptionId,
            bindingVersion = patrolSnapshot.bindingVersion ?: 0,
            reconcileEpoch = reconcileEpoch,
            needsUnreadReconcile = needsReconcile,
        )

        val pushScopedReconcileCleanIfComplete: suspend (Boolean, Boolean) -> Unit = { forceNow, topHeaderClean ->
            val curTs = System.currentTimeMillis()
            val bindSnap = patrolSnapshot
            val bv = bindSnap.bindingVersion ?: 0
            val activeEpoch = managedReconcileTracker.currentEpoch()
            if (activeEpoch.isNotBlank() && sameRound() &&
                managedReconcileTracker.isComplete(expectedReconcileIds) &&
                (forceNow || managedReconcileTracker.shouldSendScopedClean(expectedReconcileIds, curTs)) &&
                !AgentRuntime.devicePaused.value &&
                WeChatIsolationController.isBindingSnapshotStillCurrent(bindSnap) &&
                !rpcDispatcher.isBusy() &&
                boundWechatId.isNotBlank() &&
                bindSnap.subscriptionId.isNotBlank() &&
                bv > 0
            ) {
                val reconciledIds = managedReconcileTracker.reconciledIdsSnapshot()
                val scopedPayload = JSONObject()
                    .put("subscription_id", bindSnap.subscriptionId)
                    .put("binding_version", bv)
                    .put("verified_wechat_id", boundWechatId)
                    .put("wechat_clone_slot", "primary")
                    .put("android_user_id", 0)
                    .put("top_header_clean", topHeaderClean)
                    .put("verified_contacts_clean", true)
                    .put("reconcile_scope", "managed_contacts_complete")
                    .put("reconcile_epoch", activeEpoch)
                    .put("reconcile_direct_visit", true)
                    .put("reconciled_stable_contact_ids", org.json.JSONArray(reconciledIds))
                runCatching {
                    managedReconcileTracker.markScopedCleanAttempt(curTs)
                    val ack = wsClient.pushEventWithAck("WECHAT_PATROL_HOME_CLEAN", scopedPayload, timeoutMs = 4_000L)
                    if (ack.opt("applied") == true && sameRound()) {
                        hasReportedCleanSinceConnect.set(true)
                        AgentRuntime.log(
                            "AUTO_DUTY",
                            "patrol_scoped_reconcile_clean_sent count=${reconciledIds.size}",
                        )
                    }
                }
            }
        }

        // 3. Process ALL fresh primary u0 notifications into a deduped FIFO queue so concurrent
        // messages from multiple customers never overwrite/drop each other.
        val nowMs = System.currentTimeMillis()
        if (managedReconcileTracker.shouldSendScopedClean(expectedReconcileIds, nowMs)) {
            pushScopedReconcileCleanIfComplete(false, false)
        }
        while (true) {
            val wake = pendingPrimaryNotifications.poll() ?: break
            if (!PatrolRecovery.freshWake(nowMs, wake.receivedAtMs)) continue
            val sig = wake.signal
            val bodyText = sig.fullText.ifBlank { sig.text }
            val candidates = WeChatOcrChatNavigator.extractNotificationSenderCandidates(sig.title, bodyText)
            val matched = candidates.firstNotNullOfOrNull { cand ->
                WeChatIsolationController.engine.findUniquePermanentContactByDisplayTitle(cand, nowMs)
            }
            if (matched == null) AgentRuntime.log("AUTO_DUTY", "patrol_contact_unresolved")
            if (matched != null) {
                recentNotifTextByContact[matched.stableContactId] = bodyText to wake.receivedAtMs
                synchronized(pendingOpenContactQueue) {
                    pendingOpenContactQueue.putIfAbsent(matched.stableContactId, matched)
                }
            }
        }
        val targetToOpen: com.touchlink.android.wechat.VerifiedContactSession? =
            if (!rpcDispatcher.isBusy() && !WeChatIsolationController.isPrepareFlowActive()) {
                synchronized(pendingOpenContactQueue) {
                    val it = pendingOpenContactQueue.entries.iterator()
                    if (it.hasNext()) {
                        val next = it.next().value
                        it.remove()
                        next
                    } else {
                        null
                    }
                }
            } else {
                null
            }
        var notificationFrame: WeChatOcrChatNavigator.WindowOcrFrame? = null
        var notificationArrivalFrame: WeChatOcrChatNavigator.WindowOcrFrame? = null
        var requestedWindow: Int? = null
        val arrivalEpoch = WeChatIsolationController.currentSessionEpoch()
        var autoEnteredFromPatrol = false
        var autoEnteredForReconcile = false
        var directVisitId: String? = null
        if (targetToOpen != null) {
            val sid = targetToOpen.stableContactId
            if (!PatrolRecovery.freshWake(nowMs, recentNotifTextByContact[sid]?.second ?: 0L)) {
                pendingOpenRetryCountByContact.remove(sid)
                return
            }
            WeChatOcrChatNavigator.withQueuedContact(requeue = {
                synchronized(pendingOpenContactQueue) { pendingOpenContactQueue.putIfAbsent(sid, targetToOpen) }
            }) {
                fun interrupted() = AgentRuntime.devicePaused.value || rpcDispatcher.isBusy() ||
                    WeChatIsolationController.isPrepareFlowActive() || svc.getVisibleAppWindowMetas().size > 1
                if (interrupted()) return@withQueuedContact false
                if (!targetToOpen.matchesBindingSnapshot(patrolSnapshot)) return@withQueuedContact true
                val notificationPost = recentNotifTextByContact[sid]?.second?.takeIf {
                    !needsReconcile && profile.active && profile.cloneSlot == "primary" &&
                        targetToOpen.role == ContactVerificationRole.CUSTOMER &&
                        targetToOpen.androidUserId == 0 && targetToOpen.cloneSlot == "primary" &&
                        targetToOpen.primaryWechatId == boundWechatId &&
                        WeChatIsolationController.engine.findUniquePermanentContactByDisplayTitle(
                            targetToOpen.displayTitle,
                        ) == targetToOpen
                }
                var openedFromNotification = false
                if (soleMeta == null) {
                    val launch = PrimaryWeChatLaunch.open(
                        svc, homePackage, ::mayLaunchPrimary,
                        notification = if (notificationPost != null && pendingOpenRetryCountByContact[sid] == null) {
                            {
                                WeChatNotificationListenerService.tryOpenRecentPrimaryChatIntent(
                                    targetToOpen.displayTitle, expectedPost = notificationPost,
                                )
                            }
                        } else null,
                    )
                    if (launch == PrimaryWeChatLaunch.Result.DEFERRED || interrupted()) return@withQueuedContact false
                    if (launch == PrimaryWeChatLaunch.Result.BLOCKED) {
                        val attempts = pendingOpenRetryCountByContact[sid] ?: 0
                        if (attempts >= 2) {
                            pendingOpenRetryCountByContact.remove(sid)
                            return@withQueuedContact true
                        }
                        pendingOpenRetryCountByContact[sid] = attempts + 1
                        return@withQueuedContact false
                    }
                    openedFromNotification = launch == PrimaryWeChatLaunch.Result.NOTIFICATION
                    if (openedFromNotification) AgentRuntime.log("AUTO_DUTY", "patrol_notification_open")
                }
                try {
                    WeChatIsolationController.setPrepareFlowActive(true)
                    val nav = WeChatOcrChatNavigator.ensureInTargetPrivateChat(
                        svc = svc,
                        targetDisplayName = targetToOpen.displayTitle,
                        targetStableContactId = targetToOpen.stableContactId,
                        notificationPost = notificationPost,
                        openedFromNotification = openedFromNotification,
                        readCurrentChat = !needsReconcile && InPlaceReply.canReadOpenContact(
                            targetToOpen, WeChatIsolationController.engine.getActiveVerifiedContact(),
                            soleMeta?.first?.windowId,
                        ),
                        checkStop = {
                            if (rpcDispatcher.isBusy() || AgentRuntime.devicePaused.value) "BUSY" else null
                        },
                    )
                    if (AgentRuntime.devicePaused.value || rpcDispatcher.isBusy() || nav.errorCode == "BUSY") {
                        return@withQueuedContact false
                    }
                    AgentRuntime.log("AUTO_DUTY", "patrol_navigation ok=${nav.ok}")
                    autoEnteredFromPatrol = nav.ok
                    if (notificationPost != null) requestedWindow = nav.windowId
                    notificationFrame = nav.frame?.takeIf { nav.ok && nav.readCurrentChat }
                    notificationArrivalFrame = nav.frame?.takeIf {
                        nav.ok && !nav.readCurrentChat && notificationPost != null &&
                            !it.replyScreenDigest.isNullOrBlank() &&
                            WeChatOcrChatNavigator.confirmedArrivalTitle(it, targetToOpen.displayTitle) &&
                            WeChatIsolationController.engine.findUniquePermanentContactByDisplayTitle(
                                targetToOpen.displayTitle,
                            ) == targetToOpen
                    }
                    val retries = pendingOpenRetryCountByContact[sid] ?: 0
                    if (nav.ok || retries >= 2) {
                        pendingOpenRetryCountByContact.remove(sid)
                        true
                    } else {
                        pendingOpenRetryCountByContact[sid] = retries + 1
                        false
                    }
                } finally {
                    WeChatIsolationController.setPrepareFlowActive(false)
                    WeChatIsolationController.engine.revokePrepareWindowTransition()
                }
            }
        }

        if (requestedWindow != null && !autoEnteredFromPatrol) return

        // 3b. When server still requires unread reconciliation (`needs_unread_reconcile=true`),
        // unrelated WeChat chats/groups can keep the global unread badge non-zero forever.
        // Proactively direct-visit each permanently verified managed contact once per reconcile_epoch
        // (without interrupting live notifications, RPCs, or unrelated user apps), then clear via scoped proof.
        if (targetToOpen == null &&
            managedReconcileTracker.isActive() &&
            !managedReconcileTracker.isComplete(expectedReconcileIds) &&
            boundWechatId.isNotBlank() &&
            svc.isDeviceInteractiveAndUnlocked() &&
            !AgentRuntime.devicePaused.value &&
            !rpcDispatcher.isBusyOrRecentlyActive(5_500L) &&
            !WeChatIsolationController.isPrepareFlowActive() &&
            !operatorActionInFlight.get()
        ) {
            if (soleMeta != null || PatrolRecovery.idleForeground(
                    PrimaryWeChatLaunch.idlePackages(svc), packageName, homePackage,
                )
            ) {
                val currentCustomer = WeChatIsolationController.engine.getActiveVerifiedContact()?.takeIf { contact ->
                    contact.role == ContactVerificationRole.CUSTOMER && contact.windowId == soleMeta?.first?.windowId &&
                        contact.matchesBindingSnapshot(patrolSnapshot) && contact.primaryWechatId == boundWechatId &&
                        managedSeeds.any { seed -> seed.liveRole == "customer" &&
                            seed.contactVerificationId == contact.serverVerificationId && seed.stableContactId == contact.stableContactId }
                }
                val nextReconcileId = managedReconcileTracker.nextPendingContactId(
                    expectedReconcileIds, System.currentTimeMillis(),
                    currentCustomerId = currentCustomer?.stableContactId,
                    // All managed visits must finish before an incoming turn can resume.
                    hasLiveInbound = managedSeeds.any { seed ->
                        seed.liveRole == "customer" &&
                            profile.reconcileTailProofs.containsKey("live:${seed.stableContactId}")
                    },
                )
                val nextSeed = nextReconcileId?.let { sid ->
                    managedSeeds.firstOrNull { it.stableContactId == sid }
                }
                if (nextSeed != null) {
                    var activeSole = soleMeta
                    if (activeSole == null) {
                        if (PrimaryWeChatLaunch.open(svc, homePackage, ::mayLaunchPrimary) !=
                            PrimaryWeChatLaunch.Result.HOME
                        ) return
                        activeSole = WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc)
                        if (activeSole != null) {
                            WeChatIsolationController.engine.restorePermanentPrimaryOnSoleWindow(
                                windowId = activeSole.first.windowId,
                                osWindowUserMatchPrimary = activeSole.first.osWindowUserMatchPrimary,
                                visibleWindows = activeSole.second,
                            )
                        }
                    }
                    val gdReconcile = WeChatIsolationController.engine.checkScreenshotAllowed()
                    if (activeSole != null && gdReconcile.allowed && gdReconcile.inAppAccountVerified &&
                        !AgentRuntime.devicePaused.value && !rpcDispatcher.isBusy() &&
                        !WeChatIsolationController.isPrepareFlowActive() && svc.getVisibleAppWindowMetas().size <= 1
                    ) {
                        try {
                            WeChatIsolationController.setPrepareFlowActive(true)
                            val nav = WeChatOcrChatNavigator.ensureInTargetPrivateChat(
                                svc = svc,
                                targetDisplayName = nextSeed.displayName,
                                targetStableContactId = nextSeed.stableContactId,
                                reconcileRead = nextSeed.liveRole == "customer",
                                reconcileInboundDigest = profile.knownContactTailDigests[nextSeed.stableContactId]?.takeIf {
                                    !profile.reconcileTailProofs["inbound:${nextSeed.stableContactId}"].isNullOrBlank()
                                },
                                expectedLiveDigest = profile.reconcileTailProofs["live:${nextSeed.stableContactId}"],
                                checkStop = {
                                    if (!sameRound() || !svc.isDeviceInteractiveAndUnlocked() ||
                                        rpcDispatcher.isBusy() || AgentRuntime.devicePaused.value
                                    ) "BUSY" else null
                                },
                            )
                            if (sameRound() && svc.isDeviceInteractiveAndUnlocked() &&
                                WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc) != null && nav.errorCode != "BUSY"
                            ) managedReconcileTracker.recordAttempt(nextSeed.stableContactId, System.currentTimeMillis())
                            AgentRuntime.log("AUTO_DUTY", "patrol_reconcile_nav role=${nextSeed.liveRole} ok=${nav.ok} err=${nav.errorCode}")
                            if (nav.ok) {
                                autoEnteredFromPatrol = true
                                directVisitId = nextSeed.stableContactId
                                managedReconcileTracker.beginVisit(nextSeed.stableContactId)
                                autoEnteredForReconcile = true
                            }
                        } finally {
                            WeChatIsolationController.setPrepareFlowActive(false)
                            WeChatIsolationController.engine.revokePrepareWindowTransition()
                        }
                    }
                }
            }
        }

        if (AgentRuntime.devicePaused.value || rpcDispatcher.isBusyOrRecentlyActive(5_500L) ||
            WeChatIsolationController.isPrepareFlowActive() || operatorActionInFlight.get()
        ) {
            return
        }
        val curWinId = WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc)?.first?.windowId ?: -1
        if (curWinId <= 0) {
            // Allow a managed, unattended phone to resume the normal unread-list scan.
            // This is never a live message trigger, nor proof that reconciliation finished.
            val elapsed = android.os.SystemClock.elapsedRealtime()
            val idleMs = elapsed - maxOf(autoDutyStartedAtMs, lastIdleScanAttemptMs, AgentRuntime.lastWeChatScanElapsedMs)
            if (targetToOpen == null && !autoEnteredForReconcile && idleMs >= 60_000L &&
                profile.active && profile.cloneSlot == "primary" && managedSeeds.isNotEmpty() &&
                profile.subscriptionId == patrolSnapshot.subscriptionId && profile.bindingVersion == patrolSnapshot.bindingVersion &&
                boundWechatId.isNotBlank() && boundWechatId == profile.wechatId &&
                WeChatIsolationController.isNotificationListenerEnabled(this)
            ) {
                if (PatrolRecovery.canStartIdleScan(
                        PrimaryWeChatLaunch.idlePackages(svc), packageName, homePackage, idleMs, mayLaunchPrimary(),
                    )
                ) {
                    lastIdleScanAttemptMs = elapsed
                    pendingIdleLaunchMs = if (PrimaryWeChatLaunch.open(svc, homePackage, ::mayLaunchPrimary) ==
                        PrimaryWeChatLaunch.Result.HOME
                    ) elapsed else 0L
                }
            }
            return
        }
        val minOcrIntervalMs = if (lastObservedPrivateChatScreen) 1_000L else 3_200L
        if (targetToOpen == null && !autoEnteredForReconcile && System.currentTimeMillis() - lastPrivateChatAutoOcrAtMs < minOcrIntervalMs) {
            return
        }

        // 4. Silent single-window OCR on current primary WeChat screen (both HomeList unread patrol & PrivateChat!)
        suspend fun capturePatrolWindow(window: Int): WeChatOcrChatNavigator.WindowOcrFrame? {
            if (window <= 0) return null
            // Consume the just-read notification frame once, never on a later tick.
            val current = notificationFrame
            notificationFrame = null
            val prior = notificationArrivalFrame?.takeIf {
                arrivalEpoch == WeChatIsolationController.currentSessionEpoch() &&
                    !WeChatIsolationController.getActiveManagedProfile().needsUnreadReconcile
            }
            notificationArrivalFrame = null
            val scan = current ?: WeChatOcrChatNavigator.captureSilentPrimaryWindowOcr(
                svc, ocrTimeoutMs = PatrolRecovery.PATROL_OCR_MS,
                recordReplyScreen = !needsReconcile, compareNotification = prior,
                reconcileReceiptName = if (autoEnteredForReconcile && needsReconcile) {
                    managedSeeds.singleOrNull { seed ->
                        seed.stableContactId == directVisitId && seed.liveRole == "customer" &&
                            profile.reconcileTailProofs.containsKey(seed.stableContactId)
                    }?.displayName
                } else null,
            ) ?: return null
            return scan.takeIf {
                PatrolRecovery.usableScan(
                    window, scan.windowId, WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc)?.first?.windowId,
                    WeChatIsolationController.isBindingSnapshotStillCurrent(patrolSnapshot) &&
                        (!autoEnteredForReconcile || sameRound()) &&
                        ((current == null && prior == null) ||
                            arrivalEpoch == WeChatIsolationController.currentSessionEpoch()),
                    AgentRuntime.devicePaused.value || rpcDispatcher.isBusy() || !svc.isDeviceInteractiveAndUnlocked() ||
                        operatorActionInFlight.get() || AgentRuntime.wsState.value != WsConnState.REGISTERED,
                )
            }
        }
        var frame = capturePatrolWindow(curWinId) ?: return
        lastPrivateChatAutoOcrAtMs = System.currentTimeMillis()
        AgentRuntime.lastWeChatScanElapsedMs = android.os.SystemClock.elapsedRealtime()
        var screen = WeChatOcrChatNavigator.classifyScreen(frame)
        // A new foreground chat cannot inherit the original notification trigger.
        if (requestedWindow != null && (requestedWindow != frame.windowId ||
                screen !is WeChatOcrChatNavigator.PrimaryScreenKind.PrivateChat ||
                screen.chatTitle != targetToOpen?.displayTitle ||
                WeChatIsolationController.engine.findUniquePermanentContactByDisplayTitle(screen.chatTitle) != targetToOpen)
        ) return
        if (com.touchlink.android.wechat.SocialTrial.isDetail(frame.activity) &&
            !needsReconcile && targetToOpen == null && !autoEnteredForReconcile &&
            pendingOpenContactQueue.isEmpty() &&
            com.touchlink.android.wechat.SocialTrial.visit(svc, rpcDispatcher, frame) {
                !operatorActionInFlight.get() && !overlayCoordinator.isTaskRunning() &&
                    !WeChatIsolationController.isPrepareFlowActive() && pendingOpenContactQueue.isEmpty() &&
                    WeChatIsolationController.isBindingSnapshotStillCurrent(patrolSnapshot)
            }
        ) return
        val idleLaunch = pendingIdleLaunchMs
        pendingIdleLaunchMs = 0L // only the first classified frame after our own launch
        lastObservedPrivateChatScreen = screen is WeChatOcrChatNavigator.PrimaryScreenKind.PrivateChat

        // 4a. When sitting on WeChat HomeList (e.g. foreground WeChat or Mac已登录 suppressing status-bar notifications),
        // automatically detect red unread badges or changed previews on permanently verified Customer / Manager rows!
        val pushHomeCleanIfApplicable: suspend (WeChatOcrChatNavigator.WindowOcrFrame, Boolean, Boolean) -> Unit = { hFrame, forceNow, verifiedClean ->
            val curTs = System.currentTimeMillis()
            val bindSnap = patrolSnapshot
            val bv = bindSnap.bindingVersion ?: 0
            if (sameRound() && !managedReconcileTracker.hasUnresolvedVisit() &&
                WeChatOcrChatNavigator.canReportClean(hFrame, verifiedClean) && !AgentRuntime.devicePaused.value &&
                WeChatIsolationController.isBindingSnapshotStillCurrent(bindSnap) && !rpcDispatcher.isBusy() &&
                boundWechatId.isNotBlank() &&
                bindSnap.subscriptionId.isNotBlank() &&
                bv > 0 &&
                (forceNow || curTs - lastHomeCleanReportAtMs >= 15_000L)
            ) {
                lastHomeCleanReportAtMs = curTs
                val cleanPayload = JSONObject()
                    .put("subscription_id", bindSnap.subscriptionId)
                    .put("binding_version", bv)
                    .put("verified_wechat_id", boundWechatId)
                    .put("wechat_clone_slot", "primary")
                    .put("android_user_id", 0)
                    .put("reconcile_epoch", reconcileEpoch)
                    .put("top_header_clean", hFrame.topHeaderCleanZeroUnread)
                    .put("verified_contacts_clean", verifiedClean)
                runCatching {
                    val ack = wsClient.pushEventWithAck("WECHAT_PATROL_HOME_CLEAN", cleanPayload, timeoutMs = 4_000L)
                    if (ack.opt("applied") == true && sameRound()) {
                        hasReportedCleanSinceConnect.set(true)
                    }
                }
            }
        }

        if (screen is WeChatOcrChatNavigator.PrimaryScreenKind.HomeList) {
            waitingForReplyIn = null
            WeChatOcrChatNavigator.recentArrival = null
            nonHomeIdleSinceAtMs = 0L
            val serverTails = WeChatIsolationController.knownManagedContactTails()
            val allowClockAdvance = (System.currentTimeMillis() - lastRpcBusyAtMs) >= 35_000L
            val hit = WeChatOcrChatNavigator.findFirstUnreadPermanentContactOnHomeList(
                frame = frame,
                lastSeenPreviews = lastSeenHomePreviewByContact,
                knownServerTails = serverTails,
                checkedServerTailPairs = checkedServerTailPairByContact,
                lastSeenRowTimes = lastSeenHomeRowTimeByContact,
                allowClockTimeAdvance = allowClockAdvance,
                nowMs = System.currentTimeMillis(),
            )
            if (AgentRuntime.devicePaused.value || rpcDispatcher.isBusy() || WeChatIsolationController.isPrepareFlowActive() ||
                WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc)?.first?.windowId != frame.windowId
            ) return
            if (hit != null) {
                homeUnreadJumps.cancel()
                if (sameRound() && hit.contact.stableContactId in expectedReconcileIds) {
                    managedReconcileTracker.beginVisit(hit.contact.stableContactId)
                    managedReconcileTracker.resetAttemptsForContact(hit.contact.stableContactId)
                }
                val knownTail = serverTails[hit.contact.stableContactId].orEmpty().trim()
                if (knownTail.isNotEmpty() && lastCustomerTailAnchor[hit.contact.stableContactId].isNullOrBlank()) {
                    lastCustomerTailAnchor[hit.contact.stableContactId] = knownTail
                }
                unreadHomeTriggerAtMs[hit.contact.stableContactId] = System.currentTimeMillis()
                unreadHomeTriggerCountByContact[hit.contact.stableContactId] = hit.unreadCountHint
                unreadHomeHasEvidenceByContact[hit.contact.stableContactId] = hit.hasUnreadEvidence
                if (hit.preview.isNotBlank()) {
                    unreadHomePreviewByContact[hit.contact.stableContactId] = hit.preview
                }
                val tapX = ((hit.rowBoundsNorm[0] + hit.rowBoundsNorm[2]) / 2).coerceIn(200, 620)
                val tapY = ((hit.rowBoundsNorm[1] + hit.rowBoundsNorm[3]) / 2).coerceIn(135, 875)
                AgentRuntime.log(
                    "AUTO_DUTY",
                    "首页检测到已核验联系人未读消息 role=${hit.contact.role.liveWire()} count=${hit.unreadCountHint}，自动进入私聊识字",
                )
                var openedFrame: WeChatOcrChatNavigator.WindowOcrFrame? = null
                try {
                    WeChatIsolationController.setPrepareFlowActive(true)
                    WeChatIsolationController.engine.authorizePrepareWindowTransition(frame.windowId)
                    if (svc.dispatchNormTap(tapX, tapY, durationMs = 75L)) {
                        delay(850L)
                        if (!rpcDispatcher.isBusy()) {
                            val win = WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc)?.first?.windowId
                            openedFrame = win?.let { capturePatrolWindow(it) }
                        }
                    }
                } finally {
                    WeChatIsolationController.setPrepareFlowActive(false)
                    WeChatIsolationController.engine.revokePrepareWindowTransition()
                }
                if (openedFrame != null) {
                    frame = openedFrame
                    screen = WeChatOcrChatNavigator.classifyScreen(frame)
                    lastObservedPrivateChatScreen = screen is WeChatOcrChatNavigator.PrimaryScreenKind.PrivateChat
                    autoEnteredFromPatrol = true
                }
            } else {
                if (!needsReconcile && targetToOpen == null && !autoEnteredForReconcile &&
                    pendingOpenContactQueue.isEmpty() &&
                    com.touchlink.android.wechat.SocialTrial.visit(svc, rpcDispatcher, frame) {
                        !operatorActionInFlight.get() && !overlayCoordinator.isTaskRunning() &&
                            !WeChatIsolationController.isPrepareFlowActive() &&
                            WeChatIsolationController.isBindingSnapshotStillCurrent(patrolSnapshot)
                    }
                ) return
                // Only report clean when topHeaderCleanZeroUnread is genuinely true (never prematurely clear needs_unread_reconcile while unread > 0 or inside collapsed pinned chats)
                pushHomeCleanIfApplicable(frame, false, true)
                // The clean report can suspend for up to four seconds.
                if (AgentRuntime.devicePaused.value ||
                    WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc)?.first?.windowId != frame.windowId
                ) return
                val patrolNow = System.currentTimeMillis()
                val topUnread = WeChatOcrChatNavigator.parseTopWeChatUnreadCount(frame.blocks)
                if (topUnread != null && homeUnreadJumps.observe(frame.windowId, topUnread)) {
                    pinnedExpansionAttempted = false
                }
                if (!rpcDispatcher.isBusy() && !WeChatIsolationController.isPrepareFlowActive()) {
                    // Scan the expanded list on a fresh frame before restoring it. If a contact
                    // was opened, restoration waits until the same home window is visible again.
                    val collapsed = WeChatOcrChatNavigator.pinnedControl(frame.blocks, expand = true)
                    if (collapsed != null) expandedByPatrolWindow = null
                    val restore = expandedByPatrolWindow == frame.windowId
                    val expandedFoldBounds = if (restore) WeChatOcrChatNavigator.pinnedControl(frame.blocks, expand = false)
                        else WeChatOcrChatNavigator.findExpandedPinnedFoldRow(frame.blocks)
                    when {
                        collapsed != null && (topUnread ?: 0) > 0 && !pinnedExpansionAttempted -> {
                            if (svc.dispatchNormTap((collapsed[0] + collapsed[2]) / 2, (collapsed[1] + collapsed[3]) / 2, durationMs = 75L)) {
                                pinnedExpansionAttempted = true
                                expandedByPatrolWindow = frame.windowId
                                pinnedScanSwipesRemaining = 3
                            }
                            lastPrivateChatAutoOcrAtMs = 0L
                        }
                        // 1. If pinned chats are expanded and pushing active chats off-screen, collapse them.
                        expandedFoldBounds != null && (restore || patrolNow - lastHomeFoldCollapseAtMs >= 12_000L) -> {
                            lastHomeFoldCollapseAtMs = patrolNow
                            val foldY = (expandedFoldBounds[1] + expandedFoldBounds[3]) / 2
                            AgentRuntime.log("AUTO_DUTY", "检测到「折叠置顶聊天」已展开遮挡列表，自动收起 y=$foldY")
                            if (svc.dispatchNormTap((expandedFoldBounds[0] + expandedFoldBounds[2]) / 2, foldY, durationMs = 75L)) {
                                expandedByPatrolWindow = null
                            }
                            lastPrivateChatAutoOcrAtMs = 0L
                        }
                        restore && pinnedScanSwipesRemaining > 0 -> {
                            // Long pinned lists may push the fold control below the viewport.
                            pinnedScanSwipesRemaining--
                            svc.dispatchNormSwipe(500, 800, 500, 360, durationMs = 300L)
                            lastPrivateChatAutoOcrAtMs = 0L
                        }
                        restore -> {
                            // A downward drag can open mini-programs even from mid-screen.
                            // Yield to normal unread navigation on the next fresh frame.
                            expandedByPatrolWindow = null
                        }
                        else -> {
                            val target = homeUnreadJumps.takeTarget(frame, android.os.SystemClock.elapsedRealtime()) ?: return
                            val x = (target.boundsNorm[0] + target.boundsNorm[2]) / 2
                            val y = (target.boundsNorm[1] + target.boundsNorm[3]) / 2
                            AgentRuntime.log("AUTO_DUTY", if (y < 120) "patrol_home_recent" else "patrol_home_next_unread")
                            if (!svc.dispatchNormTap(x, y, durationMs = 60L)) return
                            delay(120L)
                            if (AgentRuntime.devicePaused.value || rpcDispatcher.isBusy() || WeChatIsolationController.isPrepareFlowActive() ||
                                WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc)?.first?.windowId != frame.windowId
                            ) return
                            svc.dispatchNormTap(x, y, durationMs = 60L)
                            lastPrivateChatAutoOcrAtMs = 0L
                        }
                    }
                }
                return
            }
        }

        if (screen is WeChatOcrChatNavigator.PrimaryScreenKind.OtherMainTab) {
            val idleAt = nonHomeIdleSinceAtMs
            val cur = System.currentTimeMillis()
            if (idleAt <= 0L) {
                nonHomeIdleSinceAtMs = cur
            } else if (cur - idleAt >= 15_000L && !rpcDispatcher.isBusyOrRecentlyActive(5_500L)) {
                nonHomeIdleSinceAtMs = 0L
                WeChatIsolationController.engine.authorizePrepareWindowTransition(frame.windowId)
                try {
                    svc.dispatchNormTap(125, 952, durationMs = 70L)
                    delay(650L)
                } finally {
                    WeChatIsolationController.engine.revokePrepareWindowTransition()
                }
            }
            return
        }

        if (screen is WeChatOcrChatNavigator.PrimaryScreenKind.SearchPage ||
            screen is WeChatOcrChatNavigator.PrimaryScreenKind.SubPage ||
            screen is WeChatOcrChatNavigator.PrimaryScreenKind.GroupChat
        ) {
            val idleAt = nonHomeIdleSinceAtMs
            val cur = System.currentTimeMillis()
            if (idleAt <= 0L) {
                nonHomeIdleSinceAtMs = cur
            } else if (cur - idleAt >= 4_000L && !rpcDispatcher.isBusyOrRecentlyActive(5_500L)) {
                nonHomeIdleSinceAtMs = 0L
                if (!AgentRuntime.devicePaused.value && svc.inspectImeVisibleForReconcile() &&
                    WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc)?.first?.windowId == frame.windowId
                ) {
                    svc.performGlobalNamedAction("back")
                    delay(500L)
                }
                val afterImeFrame = if (!rpcDispatcher.isBusy()) {
                    WeChatOcrChatNavigator.captureSilentPrimaryWindowOcr(svc)
                } else {
                    null
                }
                val afterImeKind = afterImeFrame?.let { WeChatOcrChatNavigator.classifyScreen(it) }
                if (!rpcDispatcher.isBusy() && !svc.inspectImeVisibleForReconcile() &&
                    WeChatOcrChatNavigator.canBackAfterIme(
                        screen, afterImeKind, frame.windowId, afterImeFrame?.windowId,
                        WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc)?.first?.windowId,
                        AgentRuntime.devicePaused.value,
                    )
                ) {
                    WeChatIsolationController.engine.authorizePrepareWindowTransition(frame.windowId)
                    try {
                        svc.performGlobalNamedAction("back")
                        delay(650L)
                    } finally {
                        WeChatIsolationController.engine.revokePrepareWindowTransition()
                    }
                }
                lastPrivateChatAutoOcrAtMs = 0L
            }
            return
        }

        if (screen !is WeChatOcrChatNavigator.PrimaryScreenKind.PrivateChat) {
            return
        }
        val activeContact = WeChatIsolationController.engine.activatePermanentContactByChatTitleOnSoleWindow(
            chatTitle = screen.chatTitle,
            windowId = frame.windowId,
            osWindowUserMatchPrimary = frame.osWindowUserMatchPrimary,
            visibleWindows = frame.visibleWindows,
        ) ?: run {
            // The launcher may resume an unrelated private chat. Never read it as a managed
            // conversation. Back out once only after our own idle launch and a fresh window check.
            if (idleLaunch != 0L && targetToOpen == null && !autoEnteredForReconcile &&
                PatrolRecovery.canReturnFromIdleLaunch(android.os.SystemClock.elapsedRealtime(), idleLaunch,
                    frame.osWindowUserMatchPrimary, svc.inspectImeVisibleForReconcile()) &&
                !AgentRuntime.devicePaused.value && svc.isDeviceInteractiveAndUnlocked() &&
                !rpcDispatcher.isBusyOrRecentlyActive(5_500L) && !operatorActionInFlight.get() &&
                !WeChatIsolationController.isPrepareFlowActive() && profile.active &&
                profile == WeChatIsolationController.getActiveManagedProfile() &&
                WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc)?.first?.windowId == frame.windowId
            ) {
                WeChatIsolationController.engine.authorizePrepareWindowTransition(frame.windowId)
                try {
                    svc.performGlobalNamedAction("back")
                    lastPrivateChatAutoOcrAtMs = 0L
                    delay(650L)
                } finally {
                    WeChatIsolationController.engine.revokePrepareWindowTransition()
                }
            }
            return
        }
        if (requestedWindow != null && (targetToOpen == null ||
                !InPlaceReply.canReadOpenContact(targetToOpen, activeContact, requestedWindow))
        ) return
        if (autoEnteredForReconcile && (!sameRound() || directVisitId != activeContact.stableContactId ||
            managedSeeds.none { it.stableContactId == directVisitId &&
                it.contactVerificationId == activeContact.serverVerificationId && it.liveRole == activeContact.role.liveWire() }
        )) return
        WeChatIsolationController.updateRuntimeVerification(
            WeChatIsolationController.engine.checkScreenshotAllowed()
        )
        val winIn = com.touchlink.android.wechat.WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            windowTitle = frame.windowTitle,
            windowId = frame.windowId,
            nodeCount = 0,
            nodes = emptyList(),
            visibleWindows = frame.visibleWindows,
            sampleGuardNowInsideLock = true,
        )
        val guardDec = WeChatIsolationController.engine.checkScreenshotAllowed()
        if (!guardDec.allowed) return

        if (activeContact.role == ContactVerificationRole.MANAGER) {
            val managerId = activeContact.stableContactId
            val homeAt = unreadHomeTriggerAtMs[managerId]
            val notification = recentNotifTextByContact[managerId]
            val now = System.currentTimeMillis()
            val readOnly = PatrolRecovery.managerReadOnly(
                needsReconcile, autoEnteredForReconcile, now, homeAt, notification?.second,
            )
            val managerVerifiedClean = stageOperatorCommandFromOcr(
                blocks = frame.blocks,
                input = winIn,
                decision = guardDec,
                online = AgentRuntime.wsState.value == WsConnState.REGISTERED,
                unlocked = svc.isDeviceInteractiveAndUnlocked(),
                silentAutoPoll = true,
                reconcileOnly = readOnly,
                releaseProof = profile.reconcileTailProofs[managerId],
            )
            val consumed = managerVerifiedClean || operatorActionInFlight.get()
            if (homeAt != null && (consumed || !PatrolRecovery.freshWake(now, homeAt)) &&
                unreadHomeTriggerAtMs.remove(managerId, homeAt)
            ) {
                unreadHomeTriggerCountByContact.remove(managerId)
                unreadHomePreviewByContact.remove(managerId)
            }
            if (notification != null && (consumed || !PatrolRecovery.freshWake(now, notification.second))) {
                recentNotifTextByContact.remove(managerId, notification)
            }
            if (managerVerifiedClean && sameRound() &&
                (directVisitId == activeContact.stableContactId || managedReconcileTracker.hasUnresolvedVisitFor(activeContact.stableContactId)) &&
                WeChatIsolationController.engine.getActiveVerifiedContact()?.verificationId == activeContact.verificationId &&
                WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc)?.first?.windowId == frame.windowId &&
                managedReconcileTracker.isActive() &&
                activeContact.matchesBindingSnapshot(patrolSnapshot) &&
                WeChatIsolationController.isBindingSnapshotStillCurrent(patrolSnapshot) &&
                activeContact.primaryWechatId == boundWechatId
            ) {
                managedReconcileTracker.markReconciled(activeContact.stableContactId)
                AgentRuntime.log(
                    "AUTO_DUTY",
                    "patrol_reconcile_contact_done role=operator progress=${managedReconcileTracker.reconciledIdsSnapshot().size}/${expectedReconcileIds.size}",
                )
                if (managedReconcileTracker.isComplete(expectedReconcileIds)) {
                    pushScopedReconcileCleanIfComplete(true, false)
                }
            }
            if ((autoEnteredFromPatrol || autoEnteredForReconcile) && !rpcDispatcher.isBusyOrRecentlyActive(5_500L) && !operatorActionInFlight.get() && !svc.inspectImeVisibleForReconcile()) {
                delay(400L)
                if (!rpcDispatcher.isBusyOrRecentlyActive(5_500L) && !operatorActionInFlight.get() && !svc.inspectImeVisibleForReconcile()) {
                    WeChatIsolationController.engine.authorizePrepareWindowTransition(frame.windowId)
                    try {
                        svc.performGlobalNamedAction("back")
                        delay(650L)
                    } finally {
                        WeChatIsolationController.engine.revokePrepareWindowTransition()
                    }
                    lastPrivateChatAutoOcrAtMs = 0L
                    lastObservedPrivateChatScreen = false
                    autoDutyWakeChannel.trySend(Unit)
                }
            }
            return
        }

        if (activeContact.role == ContactVerificationRole.CUSTOMER) {
            val sid = activeContact.stableContactId
            hydratePatrolDedupIfNeeded(activeContact.subscriptionId, activeContact.bindingVersion, sid)
            val now = System.currentTimeMillis()
            if (!PatrolRecovery.freshWake(now, unreadHomeTriggerAtMs[sid] ?: 0L)) {
                unreadHomeTriggerAtMs.remove(sid)
                unreadHomeTriggerCountByContact.remove(sid)
                unreadHomePreviewByContact.remove(sid)
                unreadHomeHasEvidenceByContact.remove(sid)
            }
            val homeTriggerAtMs = unreadHomeTriggerAtMs[sid] ?: 0L
            val unreadHomeCount = unreadHomeTriggerCountByContact[sid] ?: 0
            val hasUnreadHomeEvidence = unreadHomeHasEvidenceByContact[sid] == true
            val unreadHomePreview = unreadHomePreviewByContact[sid].orEmpty().trim()
            val recentNotif = recentNotifTextByContact[sid]
            val hasFreshNotif = recentNotif != null && PatrolRecovery.freshWake(System.currentTimeMillis(), recentNotif.second)
            if (!hasFreshNotif) recentNotifTextByContact.remove(sid)
            val rawNotifText = if (hasFreshNotif) {
                recentNotif?.first.orEmpty().trim()
            } else {
                ""
            }
            val hasExplicitTrigger = PatrolRecovery.explicitUnread(
                autoEnteredFromPatrol, autoEnteredForReconcile, unreadHomeCount, hasFreshNotif,
            )
            val strippedPreview = unreadHomePreview.ifBlank { rawNotifText }
                .replace(Regex("""^\[\d+条\]\s*"""), "")
                .let { s ->
                    val pfx = "${activeContact.displayTitle}:"
                    val pfxCn = "${activeContact.displayTitle}："
                    when {
                        s.startsWith(pfx) -> s.removePrefix(pfx).trim()
                        s.startsWith(pfxCn) -> s.removePrefix(pfxCn).trim()
                        else -> s.trim()
                    }
                }
            val richMediaHint = if ((hasFreshNotif || hasUnreadHomeEvidence) &&
                wechatRichMediaPreviewRe.containsMatchIn(strippedPreview)
            ) {
                strippedPreview
            } else {
                ""
            }

            val parsedBubbles = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
                blocks = frame.blocks,
                requiredTargetName = activeContact.displayTitle,
            )
            val visibleBubbles = if (parsedBubbles.ok && !parsedBubbles.isGroupDetected) {
                parsedBubbles.items.filter {
                    !it.isSystemNotice && (
                        it.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND ||
                            it.side == WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
                        )
                }
            } else {
                emptyList()
            }

            fun stillCurrent(): Boolean {
                val decision = WeChatIsolationController.engine.checkScreenshotAllowed()
                return PatrolRecovery.mayFlush(
                    bindingCurrent = activeContact.matchesBindingSnapshot(patrolSnapshot) &&
                        WeChatIsolationController.isBindingSnapshotStillCurrent(patrolSnapshot) &&
                        activeContact.primaryWechatId == boundWechatId,
                    verified = decision.allowed && decision.inAppAccountVerified &&
                        WeChatIsolationController.engine.getActiveVerifiedContact()?.verificationId == activeContact.verificationId,
                    sameWindow = WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc)?.first?.windowId == frame.windowId,
                    online = AgentRuntime.wsState.value == WsConnState.REGISTERED,
                    interrupted = AgentRuntime.devicePaused.value || !svc.isDeviceInteractiveAndUnlocked() ||
                        rpcDispatcher.isBusyOrRecentlyActive(5_500L) || WeChatIsolationController.isPrepareFlowActive() || operatorActionInFlight.get(),
                )
            }

            suspend fun markCustomerReconciledIfApplicable(wrappedReceipt: Boolean = false) {
                if ((directVisitId == sid || managedReconcileTracker.hasUnresolvedVisitFor(sid)) && sameRound() &&
                    WeChatIsolationController.getActiveManagedProfile().knownContactTailDigests[sid] == profile.knownContactTailDigests[sid] &&
                    (wrappedReceipt || PatrolRecovery.reliableTail(parsedBubbles, frame.blocks)) &&
                    stillCurrent() && managedReconcileTracker.isActive()
                ) {
                    managedReconcileTracker.markReconciled(sid)
                    AgentRuntime.log(
                        "AUTO_DUTY",
                        "patrol_reconcile_contact_done role=customer progress=${managedReconcileTracker.reconciledIdsSnapshot().size}/${expectedReconcileIds.size}",
                    )
                    if (managedReconcileTracker.isComplete(expectedReconcileIds)) {
                        pushScopedReconcileCleanIfComplete(true, false)
                    }
                }
            }

            suspend fun exitReconcileChatIfNeeded(): Boolean {
                if (!autoEnteredForReconcile || !stillCurrent() || svc.inspectImeVisibleForReconcile()) return false
                nonHomeIdleSinceAtMs = 0L
                WeChatIsolationController.engine.authorizePrepareWindowTransition(frame.windowId)
                try {
                    svc.performGlobalNamedAction("back")
                    delay(650L)
                } finally {
                    WeChatIsolationController.engine.revokePrepareWindowTransition()
                }
                lastPrivateChatAutoOcrAtMs = 0L
                lastObservedPrivateChatScreen = false
                autoDutyWakeChannel.trySend(Unit)
                return true
            }

            if (activeContact.bindingVersion == null || (visibleBubbles.isEmpty() && richMediaHint.isEmpty())) {
                if (activeContact.bindingVersion != null && parsedBubbles.ok && !parsedBubbles.isGroupDetected) {
                    if (autoEnteredForReconcile) {
                        AgentRuntime.log(
                            "AUTO_DUTY",
                            "patrol_reconcile_no_bubbles parsed=${parsedBubbles.ok} items=${parsedBubbles.items.size}",
                        )
                    }
                    exitReconcileChatIfNeeded()
                } else if (hasExplicitTrigger || autoEnteredForReconcile) {
                    AgentRuntime.log("AUTO_DUTY", "patrol_no_bubbles parsed=${parsedBubbles.ok} group=${parsedBubbles.isGroupDetected}")
                }
                return
            }

            val trailingSelf = visibleBubbles.lastOrNull()?.side == WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
            val rawServerTail = profile.knownContactTails[sid].orEmpty().trim()
            val tailDigest = profile.knownContactTailDigests[sid]
            val serverTail = if (WeChatOcrChatNavigator.isMeaningfulTailAnchor(rawServerTail)) rawServerTail else ""
            val rawLocalAnchor = lastCustomerTailAnchor[sid].orEmpty().trim()
            val localAnchor = if (WeChatOcrChatNavigator.isMeaningfulTailAnchor(rawLocalAnchor)) rawLocalAnchor else ""
            val deliveredSet = deliveredBubbleNormsByContact.computeIfAbsent(sid) { LinkedHashSet() }
            val deliveredSnapshot = synchronized(deliveredSet) { deliveredSet.toSet() }
            val trackedPair = deliveredAfterSelfPairByContact[sid]
            val verifiedSentReplies = WeChatOcrChatNavigator.verifiedTail(activeContact)
            val effectiveRecentSelfReplies = (
                WeChatOcrChatNavigator.getRecentSelfReplies(sid) +
                    visibleBubbles.filter { it.side == WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF }.map { it.text.trim() }
                ).filter { it.isNotEmpty() }.distinct()

            val confirmedTail = trailingSelf &&
                WeChatOcrChatNavigator.matchesVerifiedTail(visibleBubbles.last().text, verifiedSentReplies)
            val rawCandidates = if (visibleBubbles.isNotEmpty() && (richMediaHint.isNotEmpty() || !trailingSelf || deliveredSnapshot.isNotEmpty() || localAnchor.isNotEmpty() || serverTail.isNotEmpty())) {
                WeChatOcrChatNavigator.collectNewInboundBubblesFromPrivateChat(
                    visibleBubbles = visibleBubbles,
                    knownAnchors = listOf(localAnchor, serverTail),
                    deliveredNormKeys = deliveredSnapshot,
                    lastDeliveredRightSelfPair = trackedPair,
                    hasExplicitUnreadTrigger = hasExplicitTrigger,
                    unreadCountHint = maxOf(1, unreadHomeCount),
                    recentSelfReplies = effectiveRecentSelfReplies,
                    verifiedSentSelfReplies = verifiedSentReplies,
                )
            } else {
                emptyList()
            }

            // Never promote passive history, including a common short reply, into a live cursor.
            if (richMediaHint.isEmpty() && trailingSelf && rawCandidates.isEmpty()) {
                waitingForReplyIn = null
                WeChatOcrChatNavigator.recentArrival = null
                if (hasExplicitTrigger) AgentRuntime.log("AUTO_DUTY", "patrol_trailing_self verified=$confirmedTail")
                if (confirmedTail) {
                    val selfTail = visibleBubbles.last().text.trim()
                    lastCustomerTailAnchor[sid] = selfTail
                    val selfKey = WeChatOcrChatNavigator.normalizeBubbleKey(selfTail).take(48)
                    if (deliveredAfterSelfPairByContact[sid]?.first != selfKey) {
                        deliveredAfterSelfPairByContact[sid] = selfKey to 0
                    }
                }
                val knownSelf = PatrolRecovery.matchesServerTail(visibleBubbles.last().text, serverTail, tailDigest)
                val terminalReceipt = autoEnteredForReconcile && !hasExplicitTrigger && !hasFreshNotif &&
                    PatrolRecovery.confirmedTerminalReceipt(parsedBubbles, frame.blocks, serverTail, profile.reconcileTailProofs[sid])
                val wrapped = autoEnteredForReconcile && !hasExplicitTrigger &&
                    PatrolRecovery.confirmedWrappedReply(parsedBubbles, frame.blocks, serverTail, profile.reconcileTailProofs[sid])
                val manualReason = if (autoEnteredForReconcile && !hasExplicitTrigger) {
                    PatrolRecovery.diagnoseAnchoredManualSelfTail(parsedBubbles, frame.blocks, serverTail, profile.reconcileTailProofs[sid])
                } else {
                    "SKIPPED"
                }
                val manualSelf = manualReason.isEmpty()
                val normalReceipt = (confirmedTail || knownSelf || wrapped || manualSelf || terminalReceipt) &&
                    !hasExplicitTrigger && visibleBubbles.last().hasCorroboratedConfidence
                suspend fun repeatOutgoingReceipt(): Boolean {
                    val proof = profile.reconcileTailProofs[sid] ?: return false
                    fun ready() = autoEnteredForReconcile && directVisitId == sid && !hasExplicitTrigger &&
                        !hasFreshNotif && pendingPrimaryNotifications.isEmpty() && sameRound() && stillCurrent() &&
                        !svc.inspectImeVisibleForReconcile() &&
                        WeChatIsolationController.getActiveManagedProfile().knownContactTailDigests[sid] == tailDigest
                    if (!ready() || serverTail.length !in 32..160 || proof != tailDigest) return false
                    val next = capturePatrolWindow(frame.windowId) ?: return false
                    if (!ready() || (WeChatOcrChatNavigator.classifyScreen(next) as?
                            WeChatOcrChatNavigator.PrimaryScreenKind.PrivateChat)?.chatTitle != activeContact.displayTitle
                    ) return false
                    val after = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
                        blocks = next.blocks, requiredTargetName = activeContact.displayTitle,
                    )
                    val ok = PatrolRecovery.confirmedRepeatedReceipt(
                        frame, next, parsedBubbles, after, activeContact.displayTitle, serverTail, proof,
                    )
                    AgentRuntime.log("AUTO_DUTY", "patrol_receipt_recheck ok=$ok")
                    return ok && ready()
                }
                if (normalReceipt || repeatOutgoingReceipt()) {
                    markCustomerReconciledIfApplicable(wrappedReceipt = !normalReceipt || wrapped || manualSelf || terminalReceipt)
                }
                if (autoEnteredForReconcile && managedReconcileTracker.hasUnresolvedVisitFor(sid)) {
                    val end = visibleBubbles.last()
                    AgentRuntime.log(
                        "AUTO_DUTY",
                        "patrol_receipt_pending verified=${profile.reconcileTailProofs[sid] != null} " +
                            "box=${end.hasBubbleContainerProof} corroborated=${end.hasCorroboratedConfidence} " +
                            "exact=$knownSelf terminal=$terminalReceipt n=${end.text.length}",
                    )
                    AgentRuntime.log(
                        "AUTO_DUTY",
                        "patrol_reconcile_customer_skip manualReason=$manualReason lowIn=${parsedBubbles.hasLowConfidenceInbound} unc=${parsedBubbles.uncertainDetail} n=${visibleBubbles.size} lastY2=${visibleBubbles.lastOrNull()?.bounds?.getOrNull(3)} srvLen=${serverTail.length}",
                    )
                }
                if (exitReconcileChatIfNeeded()) return
                val idleAt = nonHomeIdleSinceAtMs
                val cur = System.currentTimeMillis()
                if (idleAt <= 0L) {
                    nonHomeIdleSinceAtMs = cur
                } else if (PatrolRecovery.idleExitDue(cur - idleAt, waitingForReply = false) &&
                    stillCurrent() && !svc.inspectImeVisibleForReconcile()
                ) {
                    nonHomeIdleSinceAtMs = 0L
                    WeChatIsolationController.engine.authorizePrepareWindowTransition(frame.windowId)
                    try {
                        svc.performGlobalNamedAction("back")
                        delay(650L)
                    } finally {
                        WeChatIsolationController.engine.revokePrepareWindowTransition()
                    }
                    lastPrivateChatAutoOcrAtMs = 0L
                    lastObservedPrivateChatScreen = false
                }
                return
            }

            var extraNormKeysToMark: List<String> = emptyList()
            var screenTailOverride: String? = null
            var synthMediaTriggerToRecord: String? = null
            val screenContentDigest = PatrolMediaDedup.screenContentDigest(visibleBubbles, frame.blocks)
            val notifPostMs = if (hasFreshNotif) recentNotif?.second ?: 0L else 0L
            val candidates: List<WeChatOcrChatNavigator.InboundBubbleCandidate> = when {
                rawCandidates.isEmpty() && richMediaHint.isNotEmpty() -> {
                    val triggerKey = PatrolMediaDedup.mediaTriggerKey(
                        richMediaHint = richMediaHint,
                        hasFreshNotif = hasFreshNotif,
                        notifPostMs = notifPostMs,
                        homeTriggerAtMs = homeTriggerAtMs,
                        homeUnreadCount = unreadHomeCount,
                        screenDigest = screenContentDigest,
                    )
                    if (!PatrolMediaDedup.shouldSynthesizeRichMedia(
                            richMediaHint = richMediaHint,
                            hasFreshNotif = hasFreshNotif,
                            notifPostMs = notifPostMs,
                            hasUnreadHomeEvidence = hasUnreadHomeEvidence,
                            homeTriggerAtMs = homeTriggerAtMs,
                            triggerKey = triggerKey,
                            lastTriggerKey = lastMediaSynthTriggerKeyByContact[sid],
                        )
                    ) {
                        emptyList()
                    } else {
                        val lastSelfText = visibleBubbles
                            .lastOrNull { it.side == WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF }
                            ?.text
                            ?.trim()
                            .orEmpty()
                        val selfKey = if (WeChatOcrChatNavigator.matchesVerifiedTail(lastSelfText, verifiedSentReplies)) {
                            WeChatOcrChatNavigator.normalizeBubbleKey(lastSelfText).take(48)
                        } else {
                            "media_only"
                        }
                        val nonce = PatrolMediaDedup.mediaDedupeNonce(
                            hasFreshNotif = hasFreshNotif,
                            notifPostMs = notifPostMs,
                            homeTriggerAtMs = homeTriggerAtMs,
                            homeUnreadCount = unreadHomeCount,
                            screenDigest = screenContentDigest,
                        )
                        val synthText = "客户发来消息：$richMediaHint"
                        val synthKey = WeChatOcrChatNavigator.normalizeBubbleKey("$richMediaHint#$selfKey#$nonce")
                        if (synthKey in deliveredSnapshot) {
                            emptyList()
                        } else {
                            screenTailOverride = richMediaHint
                            synthMediaTriggerToRecord = triggerKey
                            listOf(
                                WeChatOcrChatNavigator.InboundBubbleCandidate(
                                    text = synthText,
                                    normKey = synthKey,
                                    rightSelfAnchorKey = selfKey,
                                    occurrenceAfterRightSelf = 0,
                                    dedupeNonce = nonce,
                                )
                            )
                        }
                    }
                }
                WeChatOcrChatNavigator.canMergeCard(rawCandidates) && richMediaHint.isNotEmpty() && wechatCardWithOcrPreviewRe.containsMatchIn(richMediaHint) -> {
                    val lastOrig = rawCandidates.last()
                    val detailSnippet = lastOrig.text.trim()
                    val combinedText = "$richMediaHint（卡片/画面文字：$detailSnippet）"
                    val combinedKey = WeChatOcrChatNavigator.normalizeBubbleKey(combinedText)
                    extraNormKeysToMark = rawCandidates.map { it.normKey }
                    screenTailOverride = lastOrig.text
                    if (combinedKey in deliveredSnapshot) {
                        emptyList()
                    } else {
                        listOf(
                            WeChatOcrChatNavigator.InboundBubbleCandidate(
                                text = combinedText,
                                normKey = combinedKey,
                                rightSelfAnchorKey = lastOrig.rightSelfAnchorKey,
                                occurrenceAfterRightSelf = lastOrig.occurrenceAfterRightSelf,
                            )
                        )
                    }
                }
                else -> rawCandidates
            }

            // Passive cold baseline inside an already-open chat when no trigger & no prior anchor existed
            if (!autoEnteredForReconcile && visibleBubbles.isNotEmpty() && candidates.isEmpty() && !hasExplicitTrigger && localAnchor.isEmpty() && serverTail.isEmpty()) {
                val passiveTail = visibleBubbles.last().text.trim()
                if (passiveTail.isNotEmpty()) {
                    lastCustomerTailAnchor[sid] = passiveTail
                }
            }

            val mediaSummaryProof = profile.reconcileTailProofs["media_summary:$sid"]
            val mediaSelfProof = profile.reconcileTailProofs["media_self:$sid"]
            val mediaSeqProofs = (0 until PatrolRecovery.MAX_MEDIA_SEQ_PROOFS)
                .mapNotNull { profile.reconcileTailProofs["media_seq:$sid:$it"] }
                .toSet()
            val confirmedMediaTail = autoEnteredForReconcile && !hasExplicitTrigger && !hasFreshNotif &&
                pendingPrimaryNotifications.isEmpty() && sameRound() &&
                PatrolRecovery.confirmedSyntheticMediaTail(
                    parsed = parsedBubbles,
                    blocks = frame.blocks,
                    serverTail = serverTail,
                    mediaSummaryProof = mediaSummaryProof,
                    mediaSeqProofs = mediaSeqProofs,
                    mediaSelfProof = mediaSelfProof,
                    tailDigest = tailDigest,
                )
            if (confirmedMediaTail) {
                markCustomerReconciledIfApplicable(wrappedReceipt = true)
                exitReconcileChatIfNeeded()
                return
            }

            if (autoEnteredForReconcile && !hasExplicitTrigger && candidates.isNotEmpty()) {
                // A passive visit cannot certify new inbound messages. Wait for live evidence.
                val tail = visibleBubbles.lastOrNull()
                val mediaObs = frame.blocks.firstNotNullOfOrNull { it.historyMediaBoundaryObservation }
                val trailingAfterSelf = visibleBubbles.let { list ->
                    val idx = list.indexOfLast { it.side == WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF }
                    if (idx >= 0) list.subList(idx + 1, list.size) else list
                }
                val seqMatched = if (mediaSeqProofs.isNotEmpty() && trailingAfterSelf.isNotEmpty()) {
                    val seqDigest = VerifiedOperatorCommand.digest(
                        trailingAfterSelf.joinToString("") {
                            VerifiedOperatorCommand.digest(PatrolRecovery.canonicalMediaText(it.text))
                        }
                    )
                    seqDigest in mediaSeqProofs
                } else false
                val lastRightRawIdx = parsedBubbles.items.indexOfLast {
                    !it.isSystemNotice && it.side == WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
                }
                var joinedSelfText = if (lastRightRawIdx >= 0) parsedBubbles.items[lastRightRawIdx].text else ""
                var selfTopY = if (lastRightRawIdx >= 0) parsedBubbles.items[lastRightRawIdx].bounds.getOrNull(1) ?: -1 else -1
                var selfMatched = mediaSelfProof != null && lastRightRawIdx >= 0 &&
                    parsedBubbles.items[lastRightRawIdx].hasBubbleContainerProof &&
                    VerifiedOperatorCommand.digest(PatrolRecovery.canonicalMediaText(joinedSelfText)) == mediaSelfProof
                if (!selfMatched && mediaSelfProof != null && lastRightRawIdx >= 0 &&
                    parsedBubbles.items[lastRightRawIdx].hasBubbleContainerProof && selfTopY >= 0
                ) {
                    for (span in 1..6) {
                        val prevIdx = lastRightRawIdx - span
                        if (prevIdx < 0) break
                        val prev = parsedBubbles.items[prevIdx]
                        if (prev.isSystemNotice || prev.side != WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF ||
                            !prev.hasBubbleContainerProof || prev.bounds.size != 4 ||
                            selfTopY - prev.bounds[3] !in -8..40
                        ) break
                        joinedSelfText = prev.text + joinedSelfText
                        selfTopY = prev.bounds[1]
                        if (VerifiedOperatorCommand.digest(PatrolRecovery.canonicalMediaText(joinedSelfText)) == mediaSelfProof) {
                            selfMatched = true
                            break
                        }
                    }
                }
                val inTopNorm = mediaObs?.let {
                    if (it.frameHeightPx > 0 && it.inputBarTopPx > 0) (it.inputBarTopPx * 1000) / it.frameHeightPx else -1
                } ?: -1
                AgentRuntime.log(
                    "AUTO_DUTY",
                    "patrol_reconcile_passive_candidates cands=${candidates.size} vis=${visibleBubbles.size} " +
                        "media=${mediaSummaryProof != null}:${mediaSeqProofs.size}:$seqMatched:$selfMatched:${trailingAfterSelf.size} " +
                        "sLen=${if (lastRightRawIdx >= 0) parsedBubbles.items[lastRightRawIdx].text.length else -1}:${joinedSelfText.length} " +
                        "bLens=${trailingAfterSelf.joinToString(".") { it.text.length.toString() }} " +
                        "endY2=${tail?.bounds?.getOrNull(3)} inTop=$inTopNorm box=${tail?.hasBubbleContainerProof} " +
                        "corrob=${tail?.hasCorroboratedConfidence} unc=${parsedBubbles.uncertainDetail} " +
                        "mStat=${mediaObs?.status} mNeut=${mediaObs?.hasNeutralBottomWhitespace} mUnexp=${mediaObs?.hasUnexplainedContentBelowMedia} " +
                        "mY2=${mediaObs?.mediaBoundsNorm?.getOrNull(3)} " +
                        "raw=${parsedBubbles.items.takeLast(8).joinToString("") {
                            when (it.side) {
                                WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF -> if (it.hasBubbleContainerProof) "R" else "r"
                                WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND -> if (it.hasBubbleContainerProof) "L" else "l"
                                else -> "X"
                            }
                        }}",
                )
                exitReconcileChatIfNeeded()
                return
            }
            if (hasExplicitTrigger) {
                AgentRuntime.log("AUTO_DUTY", "patrol_candidates count=${candidates.size} bubbles=${visibleBubbles.size}")
            }
            var freshLastAck = false
            var newlyDeliveredCount = 0
            for (cand in candidates) {
                val occSuffix = if (cand.rightSelfAnchorKey.isNotEmpty()) {
                    val occTag = cand.dedupeNonce.ifBlank { cand.occurrenceAfterRightSelf.toString() }
                    "|${cand.rightSelfAnchorKey}#$occTag"
                } else {
                    ""
                }
                val digest = VerifiedOperatorCommand.digest(
                    "${activeContact.subscriptionId}|${activeContact.bindingVersion}|$sid|${cand.text}$occSuffix"
                )
                val dKey = "auto_live:$digest"
                val nowIso = java.time.Instant.now().toString()
                val directMsg = com.touchlink.android.wechat.LiveInboundMessage(
                    sourceMsgId = "wcin_live_$digest",
                    dedupeKey = dKey,
                    contentText = cand.text,
                    occurredAtIso = nowIso,
                    occurredAtMs = System.currentTimeMillis(),
                    observedHeaderTitle = screen.chatTitle,
                    verifiedWechatId = activeContact.primaryWechatId,
                    stableContactId = sid,
                    roleWire = "customer",
                    subscriptionId = activeContact.subscriptionId,
                    bindingVersion = activeContact.bindingVersion,
                    contactVerificationId = activeContact.serverVerificationId,
                    delivered = false,
                    sourceProof = "media_projection_verified_live_chat",
                    captureConsentMode = "explicit_one_time_user_consent",
                )
                if (!stillCurrent()) {
                    AgentRuntime.log("AUTO_DUTY", "patrol_flush_context_changed")
                    return
                }
                val ack = try {
                    wsClient.pushEventWithAck("WECHAT_CHAT_LIVE", directMsg.toWirePayload(), timeoutMs = 10_000L)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    null
                }
                if (!WeChatIsolationController.isBindingSnapshotStillCurrent(patrolSnapshot)) return
                val accepted = ack != null && (ack.optBoolean("ok", false) || ack.optBoolean("accepted", false))
                if (accepted) {
                    newlyDeliveredCount++
                    freshLastAck = InPlaceReply.isFreshCustomerAck(ack, activeContact)
                    synchronized(deliveredSet) {
                        deliveredSet.add(cand.normKey)
                        for (ek in extraNormKeysToMark) {
                            deliveredSet.add(ek)
                        }
                        while (deliveredSet.size > 32) {
                            val it = deliveredSet.iterator()
                            if (it.hasNext()) {
                                it.next()
                                it.remove()
                            } else {
                                break
                            }
                        }
                    }
                    if (cand.rightSelfAnchorKey.isNotEmpty() && cand.dedupeNonce.isBlank()) {
                        deliveredAfterSelfPairByContact[sid] = cand.rightSelfAnchorKey to cand.occurrenceAfterRightSelf
                    }
                    lastCustomerTailAnchor[sid] = screenTailOverride ?: cand.text
                    synthMediaTriggerToRecord?.let { tKey ->
                        lastMediaSynthTriggerKeyByContact[sid] = tKey
                    }
                    persistPatrolDedup(activeContact.subscriptionId, activeContact.bindingVersion, sid)
                    AgentRuntime.log(
                        "AUTO_DUTY",
                        "patrol_live_ack duplicate=${ack?.optBoolean("deduplicated", false)}",
                    )
                } else {
                    // Preserve strict per-contact ACK cursor order: never advance past an unconfirmed earlier bubble (P1-02)
                    AgentRuntime.log(
                        "AUTO_DUTY",
                        "patrol_live_unconfirmed received=${ack != null}",
                    )
                    break
                }
            }

            if (confirmedTail && newlyDeliveredCount > 0 && newlyDeliveredCount == candidates.size) {
                val selfTail = visibleBubbles.last().text.trim()
                if (selfTail.isNotEmpty()) {
                    lastCustomerTailAnchor[sid] = selfTail
                    val selfKey = WeChatOcrChatNavigator.normalizeBubbleKey(selfTail).take(48)
                    deliveredAfterSelfPairByContact[sid] = selfKey to 0
                }
            }

            if (newlyDeliveredCount < candidates.size) return
            if (newlyDeliveredCount > 0 || (parsedBubbles.ok && !parsedBubbles.isGroupDetected)) {
                unreadHomeTriggerAtMs.remove(sid)
                unreadHomeTriggerCountByContact.remove(sid)
                unreadHomePreviewByContact.remove(sid)
                unreadHomeHasEvidenceByContact.remove(sid)
                if (recentNotif != null) recentNotifTextByContact.remove(sid, recentNotif)
            }
            val tail = visibleBubbles.lastOrNull()
            val matchesKnownTail = tail != null && tail.hasCorroboratedConfidence && serverTail.isNotEmpty() &&
                PatrolRecovery.matchesServerTail(tail.text, serverTail, tailDigest) && !hasExplicitTrigger
            val inboundProof = profile.reconcileTailProofs["inbound:$sid"]
            val confirmedSequence = matchesKnownTail && candidates.isEmpty() && !hasExplicitTrigger &&
                !hasFreshNotif && sameRound() && PatrolRecovery.confirmedInboundSequence(
                    parsedBubbles, frame.blocks, inboundProof,
                )
            val confirmedLive = autoEnteredForReconcile && matchesKnownTail && candidates.isEmpty() &&
                !hasExplicitTrigger && !hasFreshNotif && sameRound() && PatrolRecovery.confirmedLiveText(
                    parsedBubbles, frame.blocks, serverTail, profile.reconcileTailProofs["live:$sid"],
                )
            // Keep navigation separate from contact proof. Read a second time only
            // when a verified inbound tail is blocked solely by an older self row.
            suspend fun repeatReadForOlderSelfWarning(): Boolean {
                if (confirmedSequence || confirmedLive || !matchesKnownTail || candidates.isNotEmpty() ||
                    hasExplicitTrigger || hasFreshNotif || !autoEnteredForReconcile || directVisitId != sid ||
                    !sameRound() || inboundProof.isNullOrBlank() || !stillCurrent() ||
                    parsedBubbles.uncertainDetail != WeChatChatBackfillVerifier.PrivateChatUncertainDetail.RIGHT_SELF_LOW_CONF ||
                    pendingPrimaryNotifications.isNotEmpty() || svc.inspectImeVisibleForReconcile()
                ) {
                    if (autoEnteredForReconcile && matchesKnownTail && !confirmedSequence && !confirmedLive)
                        AgentRuntime.log("AUTO_DUTY", "patrol_repeat_blocked pending=${pendingPrimaryNotifications.isNotEmpty()} " +
                            "candidates=${candidates.size} active=${stillCurrent()} ready=${sameRound()} " +
                            "fresh=${hasFreshNotif} ime=${svc.inspectImeVisibleForReconcile()}")
                    return false
                }
                val next = capturePatrolWindow(frame.windowId) ?: return false
                if (!stillCurrent() || !sameRound() || pendingPrimaryNotifications.isNotEmpty() ||
                    svc.inspectImeVisibleForReconcile() || next.windowId != frame.windowId ||
                    (WeChatOcrChatNavigator.classifyScreen(next) as? WeChatOcrChatNavigator.PrimaryScreenKind.PrivateChat)
                        ?.chatTitle != activeContact.displayTitle
                ) return false
                val after = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
                    blocks = next.blocks, requiredTargetName = activeContact.displayTitle,
                )
                val current = WeChatIsolationController.getActiveManagedProfile()
                return PatrolRecovery.confirmedRepeatedInbound(
                    frame, next, parsedBubbles, after, activeContact.displayTitle, serverTail, tailDigest,
                    currentInbound = current.reconcileTailProofs["inbound:$sid"] == inboundProof &&
                        current.knownContactTailDigests[sid] == tailDigest,
                ).also { ok ->
                    AgentRuntime.log("AUTO_DUTY", "patrol_repeated_read ok=$ok " +
                        "boundary=${after.hasUncertainInboundBoundary} low=${after.hasLowConfidenceInbound} " +
                        "first=${PatrolRecovery.confirmedLiveText(parsedBubbles, frame.blocks, serverTail, tailDigest)} " +
                        "second=${PatrolRecovery.confirmedLiveText(after, next.blocks, serverTail, tailDigest)}")
                }
            }
            val repeated = repeatReadForOlderSelfWarning()
            if (newlyDeliveredCount > 0 || matchesKnownTail) {
                markCustomerReconciledIfApplicable(wrappedReceipt = confirmedSequence || confirmedLive || repeated)
            }
            if (autoEnteredForReconcile && managedReconcileTracker.hasUnresolvedVisitFor(sid)) {
                AgentRuntime.log("AUTO_DUTY", "patrol_customer_pending tail=$matchesKnownTail " +
                    "explicit=$hasExplicitTrigger sequence=${inboundProof != null} confirmed=$confirmedSequence " +
                    "live=${profile.reconcileTailProofs.containsKey("live:$sid")} proof=$confirmedLive " +
                    "box=${tail?.hasBubbleContainerProof} corroborated=${tail?.hasCorroboratedConfidence} " +
                    "unc=${parsedBubbles.uncertainDetail} n=${visibleBubbles.size} " +
                    "end=${tail?.bounds?.getOrNull(3)}" +
                    " raw=${parsedBubbles.items.takeLast(5).joinToString("") {
                        when (it.side) {
                            WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF -> if (it.hasBubbleContainerProof) "R" else "r"
                            WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND -> if (it.hasBubbleContainerProof) "L" else "l"
                            else -> "X"
                        }
                    }}")
            }
            val pendingRound = sameRound() && !hasReportedCleanSinceConnect.get()
            val needMoreReconcileVisits = pendingRound && managedReconcileTracker.isActive() &&
                !managedReconcileTracker.isComplete(expectedReconcileIds)
            if (newlyDeliveredCount > 0) WeChatOcrChatNavigator.recentArrival = null
            if (freshLastAck && !needsReconcile && !autoEnteredForReconcile && stillCurrent() &&
                arrivalEpoch == WeChatIsolationController.currentSessionEpoch()
            ) {
                WeChatOcrChatNavigator.rememberArrival(frame, activeContact, arrivalEpoch,
                    candidates.last().text, parsedBubbles.items.lastOrNull())
                if (WeChatOcrChatNavigator.recentArrival != null) wsClient.refreshAfterLiveArrival()
            }
            val keepForRead = PatrolRecovery.keepForReconcileRead(
                pendingRound && needMoreReconcileVisits,
                tail?.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND &&
                    tail.msgType == "text" && tail.hasCorroboratedConfidence && tail.hasBubbleContainerProof,
                candidates.size, newlyDeliveredCount,
            )
            if (keepForRead && stillCurrent()) {
                wsClient.refreshAfterLiveArrival()
                AgentRuntime.log("AUTO_DUTY", "patrol_reconcile_stay_for_read")
            }
            val shouldReturnForClean = !keepForRead && (PatrolRecovery.mayReturnHome(
                autoEnteredFromPatrol, pendingRound, candidates.size, newlyDeliveredCount,
            ) || (PatrolRecovery.mayReturnHomeAfterReconcile(
                autoEnteredForReconcile, candidates.size, newlyDeliveredCount, pendingRound,
            ) && (newlyDeliveredCount == 0 || needMoreReconcileVisits)))
            // Home clearance protects outbound replies. Never leave a verified chat before LIVE ACK.
            if (shouldReturnForClean && stillCurrent() && !svc.inspectImeVisibleForReconcile()) {
                nonHomeIdleSinceAtMs = 0L
                WeChatIsolationController.engine.authorizePrepareWindowTransition(frame.windowId)
                try {
                    svc.performGlobalNamedAction("back")
                    delay(650L)
                } finally {
                    WeChatIsolationController.engine.revokePrepareWindowTransition()
                }
                lastPrivateChatAutoOcrAtMs = 0L
                lastObservedPrivateChatScreen = false
                autoDutyWakeChannel.trySend(Unit)
            } else if (newlyDeliveredCount > 0) {
                waitingForReplyIn = if (freshLastAck && !needsReconcile && !trailingSelf) sid to frame.windowId else null
                AgentRuntime.log("AUTO_DUTY", "patrol_stay_in_chat ready=${WeChatOcrChatNavigator.recentArrival != null}")
                nonHomeIdleSinceAtMs = System.currentTimeMillis()
            } else {
                val idleAt = nonHomeIdleSinceAtMs
                val cur = System.currentTimeMillis()
                if (idleAt <= 0L) {
                    nonHomeIdleSinceAtMs = cur
                } else if (PatrolRecovery.idleExitDue(cur - idleAt,
                        waitingForReply = !needsReconcile && waitingForReplyIn == (sid to frame.windowId)) &&
                    stillCurrent() && !svc.inspectImeVisibleForReconcile()
                ) {
                    nonHomeIdleSinceAtMs = 0L
                    WeChatIsolationController.engine.authorizePrepareWindowTransition(frame.windowId)
                    try {
                        svc.performGlobalNamedAction("back")
                        delay(650L)
                    } finally {
                        WeChatIsolationController.engine.revokePrepareWindowTransition()
                    }
                    lastPrivateChatAutoOcrAtMs = 0L
                    lastObservedPrivateChatScreen = false
                }
            }
        }
    }

    private fun reportLiveOverlay(res: com.touchlink.android.wechat.LiveReceptionStepResult) {
        val active = res.status == LiveReceptionStatus.ACTIVE
        val title = when (res.status) {
            LiveReceptionStatus.ACTIVE -> "接待中 · 已收 ${res.deliveredCount} 条"
            LiveReceptionStatus.PAUSED -> "接待已暂停"
            LiveReceptionStatus.IDLE -> "微信实时接待"
        }
        val cleanMsg = WeChatPrivacySanitizer.redactStrictWeChatMessage(res.messageZh)
        val subtitleInput = if (res.errorCode.isNotBlank() && !cleanMsg.startsWith("${res.errorCode}:")) {
            "${res.errorCode}: $cleanMsg"
        } else {
            cleanMsg
        }
        val render = overlayCoordinator.onReceptionUpdate(
            title = title,
            subtitle = subtitleInput,
            showBackfillActions = true,
            liveActive = active,
            isShow = true,
            awaitingBottomConfirm = res.awaitingBottomConfirm ||
                res.errorCode == "HISTORY_BASELINE_SCROLL_REJECTED" ||
                res.errorCode == "CHAT_NOT_AT_BOTTOM",
            unconfirmedCountAtInterruption = res.unconfirmedCountAtInterruption,
        ) ?: return
        mainHandler.post {
            applyOverlayRenderState(render)
            updateNotif("$title • ${render.subtitle}".take(64))
        }
    }

    private fun showVerificationReceipt(step: String, code: String) {
        val receipt = WeChatUiGuidance.verificationReceipt(step, code)
        AgentRuntime.recordVerificationReceipt(receipt)
        reportVerifyOverlay(receipt.hint, receipt.title)
        mainHandler.post {
            Toast.makeText(applicationContext, receipt.message, Toast.LENGTH_LONG).show()
        }
    }

    private fun reportVerifyOverlay(msg: String, title: String = "联系人核验", isShow: Boolean = true) {
        val safeMsg = WeChatPrivacySanitizer.redactStrictWeChatMessage(msg)
        val render = overlayCoordinator.onReceptionUpdate(
            title = title,
            subtitle = safeMsg,
            showBackfillActions = true,
            liveActive = WeChatIsolationController.liveEngine.isActive(),
            isShow = isShow,
        ) ?: return
        if (!isShow) {
            floatingBall.hide()
        }
        mainHandler.post {
            applyOverlayRenderState(render)
            updateNotif("${render.title} · ${render.subtitle}".take(64))
        }
    }

    private fun applyOverlayRenderState(render: FloatingOverlayRenderState) {
        if (render.isShow) {
            if (::unreadEvidenceCoordinator.isInitialized) {
                unreadEvidenceCoordinator.onOverlayShown()
            }
            floatingBall.show(
                title = render.title,
                subtitle = render.subtitle,
                running = render.running,
                showBackfillActions = render.showBackfillActions,
                liveActive = render.liveActive,
                awaitingBottomConfirm = render.awaitingBottomConfirm,
            )
        } else {
            floatingBall.update(
                title = render.title,
                subtitle = render.subtitle,
                running = render.running,
                showBackfillActions = render.showBackfillActions,
                liveActive = render.liveActive,
                awaitingBottomConfirm = render.awaitingBottomConfirm,
            )
        }
    }

    private suspend fun recognizeBitmapStripToFullWindowNorm(
        stripBitmap: Bitmap,
        bitmapLease: WeChatListUnreadEvidenceCoordinator.BitmapResourceLease,
        stripTopOffsetPx: Int,
        fullWidthPx: Int,
        fullHeightPx: Int,
        scaleXOffsetPx: Int = 0,
        scaleToOriginalW: Int = fullWidthPx,
        scaleYOffsetPx: Int = stripTopOffsetPx,
        scaleToOriginalH: Int = stripBitmap.height,
    ): List<OcrLineBlock> {
        if (stripBitmap.isRecycled || fullWidthPx <= 0 || fullHeightPx <= 0) {
            return emptyList()
        }
        return runCatching {
            WeChatListUnreadEvidenceCoordinator.recognizeWithBitmapLease<List<OcrLineBlock>>(
                lease = bitmapLease,
            ) { isSubscribed, onTerminal ->
                if (stripBitmap.isRecycled) {
                    onTerminal(Result.success(emptyList())) {}
                    return@recognizeWithBitmapLease
                }
                val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                try {
                    val image = InputImage.fromBitmap(stripBitmap, 0)
                    recognizer.process(image)
                        .addOnCompleteListener { task ->
                            if (!task.isSuccessful || task.isCanceled || !isSubscribed()) {
                                onTerminal(Result.success(emptyList())) {
                                    recognizer.close()
                                }
                                return@addOnCompleteListener
                            }
                            val parsed = runCatching {
                                val srcW = stripBitmap.width.coerceAtLeast(1)
                                val srcH = stripBitmap.height.coerceAtLeast(1)
                                val out = ArrayList<OcrLineBlock>()
                                for (block in task.result.textBlocks) {
                                    for (line in block.lines) {
                                        val box = line.boundingBox ?: continue
                                        val mappedLeft = scaleXOffsetPx + ((box.left * scaleToOriginalW) / srcW)
                                        val mappedTop = scaleYOffsetPx + ((box.top * scaleToOriginalH) / srcH)
                                        val mappedRight = scaleXOffsetPx + ((box.right * scaleToOriginalW) / srcW)
                                        val mappedBottom = scaleYOffsetPx + ((box.bottom * scaleToOriginalH) / srcH)
                                        LocalScreenOcrCapture.toNormalizedLineBlock(
                                            rawText = line.text,
                                            left = mappedLeft,
                                            top = mappedTop,
                                            right = mappedRight,
                                            bottom = mappedBottom,
                                            widthPx = fullWidthPx,
                                            heightPx = fullHeightPx,
                                            rawConfidence = line.confidence,
                                        )?.let { out.add(it) }
                                    }
                                }
                                out
                            }
                            onTerminal(parsed) {
                                recognizer.close()
                            }
                        }
                } catch (t: Throwable) {
                    runCatching { recognizer.close() }
                    onTerminal(Result.success(emptyList())) {}
                }
            }
        }.getOrDefault(emptyList())
    }

    private suspend fun recognizeBottomBadgeRoiCrop(
        bottomCrop: Bitmap,
        cropsLease: WeChatListUnreadEvidenceCoordinator.BitmapResourceLease,
        bottomBandTopPx: Int,
        fullWidthPx: Int,
        fullHeightPx: Int,
        roiNorm: IntArray,
    ): List<OcrLineBlock> {
        if (roiNorm.size != 4 || fullWidthPx <= 0 || fullHeightPx <= 0) {
            return emptyList()
        }
        if (!cropsLease.tryRetain()) {
            return emptyList()
        }
        var cropsReleased = false
        fun releaseCropsOnce() {
            if (!cropsReleased) {
                cropsReleased = true
                cropsLease.release()
            }
        }
        var rawPatch: Bitmap? = null
        var upscaled: Bitmap? = null
        var patchLease: WeChatListUnreadEvidenceCoordinator.BitmapResourceLease? = null
        return try {
            if (bottomCrop.isRecycled) {
                return emptyList()
            }
            val padX = (fullWidthPx * 10) / 1000
            val padY = (fullHeightPx * 8) / 1000
            val x1 = (((roiNorm[0] * fullWidthPx) / 1000) - padX).coerceIn(0, bottomCrop.width - 1)
            val x2 = (((roiNorm[2] * fullWidthPx) / 1000) + padX).coerceIn(x1 + 1, bottomCrop.width)
            val y1Global = (((roiNorm[1] * fullHeightPx) / 1000) - padY).coerceIn(bottomBandTopPx, fullHeightPx - 1)
            val y2Global = (((roiNorm[3] * fullHeightPx) / 1000) + padY).coerceIn(y1Global + 1, fullHeightPx)
            val localY1 = (y1Global - bottomBandTopPx).coerceIn(0, bottomCrop.height - 1)
            val localY2 = (y2Global - bottomBandTopPx).coerceIn(localY1 + 1, bottomCrop.height)
            val roiW = (x2 - x1).coerceAtLeast(1)
            val roiH = (localY2 - localY1).coerceAtLeast(1)
            val patch = Bitmap.createBitmap(bottomCrop, x1, localY1, roiW, roiH)
            rawPatch = patch
            val scaled = Bitmap.createScaledBitmap(patch, (roiW * 3).coerceAtMost(360), (roiH * 3).coerceAtMost(240), true)
            upscaled = scaled
            if (scaled !== patch && !patch.isRecycled) {
                runCatching { patch.recycle() }
                rawPatch = null
            }
            // Release bottomCrop ref now that patch/scaled holds its own buffer, and keep scaled alive until MLKit finishes.
            releaseCropsOnce()
            val lease = WeChatListUnreadEvidenceCoordinator.BitmapResourceLease {
                if (!scaled.isRecycled) runCatching { scaled.recycle() }
                if (scaled !== patch && !patch.isRecycled) runCatching { patch.recycle() }
            }
            patchLease = lease
            upscaled = null
            rawPatch = null
            recognizeBitmapStripToFullWindowNorm(
                stripBitmap = scaled,
                bitmapLease = lease,
                stripTopOffsetPx = bottomBandTopPx,
                fullWidthPx = fullWidthPx,
                fullHeightPx = fullHeightPx,
                scaleXOffsetPx = x1,
                scaleToOriginalW = roiW,
                scaleYOffsetPx = y1Global,
                scaleToOriginalH = roiH,
            )
        } catch (_: Throwable) {
            emptyList()
        } finally {
            patchLease?.release()
            runCatching { if (upscaled != null && upscaled !== rawPatch && !upscaled!!.isRecycled) upscaled!!.recycle() }
            runCatching { if (rawPatch != null && !rawPatch!!.isRecycled) rawPatch!!.recycle() }
            releaseCropsOnce()
        }
    }

    private fun stopRemoteHosting(reason: String) {
        SettingsStore(this).setRemoteHostingEnabled(false)
        stopAutoDutyWatcher()
        if (::unreadEvidenceCoordinator.isInitialized) {
            unreadEvidenceCoordinator.onBindingOrRoundInvalidated()
        }
        AgentRuntime.clearUnreadListEvidenceUiState()
        liveFlushCoordinator.cancelActiveFlushes()
        wsClient.stop(reason)
        AgentRuntime.setRemoteActive(false)
        AgentRuntime.setStatus(reason)
        if (!AgentRuntime.sessionActive.value) {
            overlayCoordinator.reset()
            floatingBall.hide()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun attachProjectionForRemote(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        @Suppress("DEPRECATION")
        val projData = intent.getParcelableExtra<Intent>(EXTRA_PROJECTION_DATA) ?: return
        startInForeground("Server 托管 + 录屏兜底已就绪", withMediaProjection = true)
        runCatching {
            capture.start(resultCode, projData) {
                AgentRuntime.log("CAP", "附加录屏授权已结束")
            }
            AgentRuntime.setSessionActive(true)
            AgentRuntime.log("CAP", "纯净机录屏兜底已挂载到远程托管服务")
        }.onFailure { err ->
            AgentRuntime.log("CAP", "附加录屏失败: ${err.message}")
        }
    }

    private fun runHybridSelfTest() {
        startInForeground("本机混合执行自检中...", withMediaProjection = capture.isActive())
        scope.launch {
            AgentRuntime.log("TST", "开始本机三层混合自检 (L1 Intent -> L2 多窗口 UI 树 -> SoM)...")
            val apps = router.intentExecutor.getLaunchableApps(forceRefresh = true)
            AgentRuntime.log("TST", "L1 应用发现: 已扫描 ${apps.size} 个可启动 App")
            val openRes = router.execute(
                JSONObject().put("type", "open_app").put("package", "com.android.settings"),
                ExecPolicy(executor = "intent", fallback = "none"),
            )
            AgentRuntime.log("TST", "L1 open_app(设置): ok=${openRes.ok} (${openRes.latencyMs}ms)")
            delay(700)
            val obs = observer.collect(includeTree = true, includeScreenshot = true, maxNodes = 80, somOverlay = true, screenshotMaxDim = 1080)
            val count = obs.optInt("node_count", 0)
            val pkg = obs.optString("pkg", "")
            val hash = obs.optString("tree_hash", "")
            val som = obs.optBoolean("som_overlay", false)
            AgentRuntime.log("TST", "L2 多窗口采样: pkg=$pkg nodes=$count hash=$hash som=$som")
            delay(400)
            val backRes = router.execute(
                JSONObject().put("type", "global_action").put("act", "home"),
                ExecPolicy(executor = "auto", fallback = "esp32", verifyChange = false),
            )
            AgentRuntime.log("TST", "回桌面 (${backRes.executorActual}): ok=${backRes.ok}")
            if (!AgentRuntime.remoteActive.value && !AgentRuntime.sessionActive.value) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun handleEmergencyStop(reason: String) {
        SettingsStore(this).setRemoteHostingEnabled(false)
        clearAllOperatorStagedState()
        liveBottomConfirmSlot.clear()
        loopJob?.cancel()
        loopJob = null
        scopedVerifyCoordinator.cancelOrInvalidate(
            reasonCode = "CONTINUITY_CANCELLED",
            reasonZh = reason,
        )
        AgentRuntime.setDevicePaused(true)
        rpcDispatcher.cancelActiveWork(reason)
        wsClient.pushEvent(
            "HUMAN_STOP_TRIGGERED",
            JSONObject().put("reason", reason).put("pause_device", true),
        )
        AgentRuntime.setRunning(false, reason)
        AgentRuntime.log("AGT", "$reason（设备已暂停接单，重新点「接入 Server 托管」恢复）")
        val settings = SettingsStore(this).load()
        val hasTarget = settings.wechatBackfillTargetCustomer.isNotBlank() ||
            WeChatIsolationController.effectiveBoundWechatId(settings).isNotBlank()
        val render = overlayCoordinator.onEmergencyStop(
            reason = reason,
            fallbackShowBackfill = hasTarget,
            fallbackLiveActive = WeChatIsolationController.liveEngine.isActive(),
        )
        mainHandler.post {
            if (AgentRuntime.remoteActive.value || AgentRuntime.sessionActive.value) {
                applyOverlayRenderState(render)
                updateNotif("已暂停 • $reason")
            } else {
                overlayCoordinator.reset()
                floatingBall.hide()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun initLocalSession(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        @Suppress("DEPRECATION")
        val projData = intent.getParcelableExtra<Intent>(EXTRA_PROJECTION_DATA)
        val goal = intent.getStringExtra(EXTRA_GOAL).orEmpty().trim()

        if (projData == null) {
            AgentRuntime.log("CAP", "缺少录屏授权数据")
            closeFullSession("录屏未授权")
            return
        }

        startInForeground("本机截屏待命中（纯净硬件兜底已就绪）", withMediaProjection = true)
        try {
            capture.start(resultCode, projData) {
                closeFullSession("系统结束了录屏授权")
            }
        } catch (t: Throwable) {
            AgentRuntime.log("CAP", "启动截屏失败: ${t.message}")
            closeFullSession("截屏启动失败")
            return
        }

        AgentRuntime.setSessionActive(true)
        AgentRuntime.setStatus("本地截屏待命就绪")
        val render = overlayCoordinator.onStandbyShow(
            title = "TouchLink · 灵指",
            subtitle = "本机待命 • 轻点打开",
            showBackfillActions = false,
            liveActive = WeChatIsolationController.liveEngine.isActive(),
        )
        if (render != null) {
            mainHandler.post { applyOverlayRenderState(render) }
        }
        AgentRuntime.log("CAP", "本地常驻截屏会话已开启")

        if (goal.isNotBlank()) {
            startLocalHybridLoop(goal)
        }
    }

    /**
     * Full L1 + L2 + L3 hybrid autonomous local agent loop powered by cloud LLM/VLM API.
     * Works with zero MediaProjection popup & zero ESP32 when AccessibilityService (API 30+) is enabled,
     * and seamlessly falls back to ESP32 HID whenever connected or in Clean-OS hardware mode.
     */
    private fun startLocalHybridLoop(goal: String) {
        loopJob?.cancel()
        val settings = SettingsStore(this).load()
        val ble = AgentRuntime.ble(this)

        AgentRuntime.clearPlanState()
        AgentRuntime.setRunning(true, "本机自主执行: $goal")
        val startRender = overlayCoordinator.onTaskUpdate(
            title = "TouchLink · 自主执行",
            subtitle = goal,
            running = true,
            fallbackLiveActive = WeChatIsolationController.liveEngine.isActive(),
        )
        mainHandler.post { applyOverlayRenderState(startRender) }

        loopJob = scope.launch {
            val hasA11y = AgentAccessibilityService.instance != null
            val hasEsp32 = ble.state.value == BleConnState.READY
            if (!hasA11y && !hasEsp32) {
                handleEmergencyStop("请先开启 L2 无障碍服务，或连接 L3 ESP32 硬件")
                return@launch
            }
            if (!hasA11y && !capture.isActive()) {
                handleEmergencyStop("纯净硬件模式需先授权屏幕录制")
                return@launch
            }

            // Build concise installed apps hint so L1 open_app can jump straight to any target app
            val allApps = router.intentExecutor.getLaunchableApps()
            val appsHint = selectRelevantAppsHint(goal, allApps)

            AgentRuntime.log(
                "AGT",
                "启动本机混合 Agent [$goal] | 模型=${settings.model} | L2=${if (hasA11y) "ON" else "OFF"} L3=${if (hasEsp32) "ON" else "OFF"} | 已扫App=${allApps.size}"
            )

            val history = mutableListOf<String>()
            val workingMemory = mutableListOf<String>()
            var currentPlan = emptyList<String>()
            var prevHash = ""
            var stuckCount = 0
            var forceVisionNext = true // Start with SoM visual grounding on step 1 for accuracy
            delay(450)

            for (step in 1..settings.maxSteps) {
                if (!isActive) break

                val a11yNow = AgentAccessibilityService.instance != null
                val espNow = ble.state.value == BleConnState.READY

                mainHandler.post {
                    updateNotif("第 $step/${settings.maxSteps} 步：感知与规划...")
                    val stepRender = overlayCoordinator.onTaskUpdate(
                        title = "第 $step/${settings.maxSteps} 步",
                        subtitle = "多模态感知中...",
                        running = true,
                        fallbackLiveActive = WeChatIsolationController.liveEngine.isActive(),
                    )
                    applyOverlayRenderState(stepRender)
                }

                // Adaptive perception: capture UI tree first; attach lightweight SoM screenshot on step 1, stuck, sparse tree, or explicit request
                val preSnap = if (a11yNow) observer.collectDetailed(includeTree = true, includeScreenshot = false, maxNodes = 120) else null
                val nodeCount = preSnap?.snapshot?.nodes?.size ?: 0
                val unlabeledClickables = preSnap?.snapshot?.nodes?.count {
                    it.isInteractive() && it.text.isBlank() && it.desc.isBlank()
                } ?: 0
                val needVision = forceVisionNext || !a11yNow || stuckCount >= 1 || nodeCount < 5 || unlabeledClickables >= 5

                val obsResult = if (needVision) {
                    observer.collectDetailed(
                        includeTree = a11yNow,
                        includeScreenshot = true,
                        screenshotQuality = 78,
                        maxNodes = 120,
                        screenshotMaxDim = 1080, // Memory-friendly HD cap
                        somOverlay = a11yNow,
                    )
                } else {
                    preSnap!!
                }
                forceVisionNext = false

                if (obsResult.envelope.optBoolean("isolation_blocked", false)) {
                    val reason = obsResult.envelope.optString("block_reason")
                        .ifBlank { "微信隔离保护已阻断当前窗口采集，已停止传递至模型" }
                    handleEmergencyStop(reason)
                    return@launch
                }
                if (obsResult.screenshotBlocked) {
                    handleEmergencyStop("检测到受保护页面(FLAG_SECURE)，已交还人工接管")
                    return@launch
                }

                val curHash = obsResult.envelope.optString("tree_hash", "")
                if (step > 1 && curHash.isNotEmpty() && curHash == prevHash) {
                    stuckCount++
                } else {
                    stuckCount = 0
                }
                prevHash = curHash

                val decisionRes = llm.decideHybridAction(
                    settings = settings,
                    goal = goal,
                    obsEnvelope = obsResult.envelope,
                    screenshotBase64 = obsResult.screenshotB64,
                    somApplied = obsResult.somApplied,
                    installedAppsHint = appsHint,
                    history = history,
                    workingMemory = workingMemory,
                    currentPlan = currentPlan,
                    stuckCount = stuckCount,
                    hasA11y = a11yNow,
                    hasEsp32 = espNow,
                    stepNo = step,
                )

                val dec = decisionRes.getOrElse { err ->
                    AgentRuntime.log("LLM", "云端模型调用失败: ${err.message}")
                    handleEmergencyStop("模型调用失败：${err.message?.take(40)}")
                    return@launch
                }

                if (dec.plan.isNotEmpty()) currentPlan = dec.plan
                if (dec.memoryNote.isNotBlank() && dec.memoryNote !in workingMemory) {
                    workingMemory.add(dec.memoryNote)
                    AgentRuntime.log("MEM", dec.memoryNote)
                }
                if (dec.reflection.isNotBlank()) {
                    AgentRuntime.log("RFL", dec.reflection)
                }
                AgentRuntime.setPlanAndThought(currentPlan, dec.thought)
                AgentRuntime.log("LLM", "Step $step [${dec.decision}/${dec.executor}] ${dec.thought}")
                mainHandler.post {
                    updateNotif("第 $step 步：${dec.thought.take(28)}")
                    val thoughtRender = overlayCoordinator.onTaskUpdate(
                        title = "第 $step/${settings.maxSteps} 步",
                        subtitle = dec.thought,
                        running = true,
                        fallbackLiveActive = WeChatIsolationController.liveEngine.isActive(),
                    )
                    applyOverlayRenderState(thoughtRender)
                }

                when (dec.decision) {
                    "done" -> {
                        val msg = dec.finalAnswer.ifBlank { dec.thought }.ifBlank { "目标已达成" }
                        handleEmergencyStop("已完成：$msg")
                        return@launch
                    }
                    "human_intervention" -> {
                        handleEmergencyStop("需人工接管：${dec.thought}")
                        return@launch
                    }
                    "fail" -> {
                        handleEmergencyStop("任务中止：${dec.thought}")
                        return@launch
                    }
                    "observe_vision" -> {
                        forceVisionNext = true
                        history.add("Step $step: 申请 SoM 视觉截屏 (${dec.thought})")
                        delay(200)
                        continue
                    }
                    else -> {
                        val actionObj = dec.action
                        if (actionObj == null) {
                            forceVisionNext = true
                            history.add("Step $step: 未返回可执行动作，转为视觉重试")
                            continue
                        }
                        // Escalate to ESP32 automatically if stuck >= 2 and hardware is connected
                        val chosenExec = if (stuckCount >= 2 && espNow && dec.executor == "auto") {
                            "esp32"
                        } else if (!a11yNow && espNow) {
                            "esp32"
                        } else {
                            dec.executor
                        }
                        val localHumanize = HumanizeMode.fromString(settings.humanizeMode)
                        val policy = ExecPolicy(
                            executor = chosenExec,
                            fallback = if (espNow) "esp32" else "none",
                            humanize = localHumanize,
                            verifyChange = true,
                            verifyWaitMs = 320L,
                            settleWaitMs = 950L,
                        )
                        val execRes = router.execute(actionObj, policy)
                        val actType = actionObj.optString("type", "unknown")
                        val fbTag = if (!execRes.fallbackReason.isNullOrBlank()) " fb=${execRes.fallbackReason}" else ""
                        AgentRuntime.log("ACT", "${execRes.executorActual.uppercase()} $actType ok=${execRes.ok}$fbTag (${execRes.latencyMs}ms)")
                        history.add(
                            "Step $step: [$actType via ${execRes.executorActual} ok=${execRes.ok}$fbTag] ${dec.thought}" +
                                if (dec.expectedOutcome.isNotBlank()) " -> 预期:${dec.expectedOutcome}" else ""
                        )
                        if (!execRes.ok) {
                            forceVisionNext = true
                        }
                        val paceBase = settings.stepDelayMs.coerceIn(250L, 3000L)
                        val paceDelay = if (localHumanize == HumanizeMode.OFF) {
                            paceBase
                        } else {
                            Humanizer.gaussianLong(paceBase.toDouble(), paceBase * 0.25, 350L, 3600L)
                        }
                        delay(paceDelay)
                    }
                }
            }
            handleEmergencyStop("达到最大步数 (${settings.maxSteps})")
        }
    }

    private fun selectRelevantAppsHint(goal: String, allApps: List<com.touchlink.android.exec.InstalledAppInfo>): String {
        if (allApps.isEmpty()) return ""
        val priorityPkgs = setOf(
            "com.tencent.mm",
            "com.ss.android.ugc.aweme",
            "com.android.settings",
            "com.taobao.taobao",
            "com.eg.android.AlipayGphone",
            "com.autonavi.minimap",
            "com.sankuai.meituan",
            "com.xingin.xhs",
            "com.jingdong.app.mall",
            "com.sina.weibo",
            "tv.danmaku.bili",
            "com.alibaba.android.rimet",
            "com.ss.android.lark",
        )
        val matched = allApps.filter { app ->
            goal.contains(app.label, ignoreCase = true) ||
                app.label.length >= 2 && goal.contains(app.label.take(2), ignoreCase = true)
        }
        val common = allApps.filter { it.packageName in priorityPkgs }
        val combined = (matched + common + allApps).distinctBy { it.packageName }.take(28)
        return combined.joinToString(", ") { "${it.label}=${it.packageName}" }
    }

    private fun closeFullSession(reason: String) {
        SettingsStore(this).setRemoteHostingEnabled(false)
        liveBottomConfirmSlot.clear()
        loopJob?.cancel()
        loopJob = null
        scopedVerifyCoordinator.cancelOrInvalidate(
            reasonCode = "CONTINUITY_CANCELLED",
            reasonZh = reason,
            emitUi = false,
        )
        stopLiveWatchLoop()
        WeChatIsolationController.disableLiveReception(reason)
        wsClient.stop(reason)
        capture.stop()
        overlayCoordinator.reset()
        floatingBall.hide()
        AgentRuntime.setRemoteActive(false)
        AgentRuntime.setSessionActive(false)
        AgentRuntime.setRunning(false, reason)
        AgentRuntime.log("AGT", reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun hasBluetoothConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun startInForeground(content: String, withMediaProjection: Boolean) {
        val notif = buildNotification(content)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // On Android 14/15 (API 34/35): use SPECIAL_USE instead of DATA_SYNC (avoids 6h timeout crash),
                // and only add CONNECTED_DEVICE when Bluetooth permission is actually granted!
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                if (hasBluetoothConnectPermission()) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                }
                if (withMediaProjection) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
                startForeground(NOTIF_ID, notif, type)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                if (hasBluetoothConnectPermission()) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                }
                if (withMediaProjection) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
                startForeground(NOTIF_ID, notif, type)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (t: Throwable) {
            AgentRuntime.log("FGS", "startForeground 异常 (${t.javaClass.simpleName}): ${t.message}")
            runCatching { startForeground(NOTIF_ID, notif) }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        AgentRuntime.log("FGS", "收到系统前台服务超时回调 (type=$fgsType)，优雅退出")
        closeFullSession("系统前台服务配额超时，已安全断开")
    }

    private fun updateNotif(content: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(content))
    }

    private fun buildNotification(content: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopTaskIntent = PendingIntent.getService(
            this, 1, Intent(this, AgentForegroundService::class.java).apply { action = ACTION_STOP_TASK },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val closeIntent = PendingIntent.getService(
            this, 2, Intent(this, AgentForegroundService::class.java).apply { action = ACTION_CLOSE_SESSION },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("TouchLink · 灵指")
            .setContentText(content)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "急停任务", stopTaskIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "全部退出", closeIntent)
            .build()
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "TouchLink · 灵指 执行节点", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onDestroy() {
        if (OwnerObserver.active === ownerObserver) OwnerObserver.active = null
        clearAllOperatorStagedState()
        if (activeInstance === this) {
            activeInstance = null
        }
        runCatching { unregisterReceiver(screenLockReceiver) }
        if (::unreadReconcileRuntimeSync.isInitialized) {
            unreadReconcileRuntimeSync.stop()
        } else {
            AgentRuntime.setUnreadReconcileRoundListener(null)
            if (::unreadExpiryScheduler.isInitialized) {
                unreadExpiryScheduler.shutdown()
            }
        }
        if (::unreadEvidenceCoordinator.isInitialized) {
            unreadEvidenceCoordinator.onServiceDestroyed()
        }
        AgentRuntime.clearUnreadListEvidenceUiState()
        preResultMonitorSlot.cancelAll()
        scopedVerifyCoordinator.shutdown()
        stopAutoDutyWatcher()
        stopLiveWatchLoop()
        WeChatIsolationController.setPrimaryNotificationWakeListener(null)
        WeChatIsolationController.setScopedConsentResultListener(null)
        WeChatIsolationController.setScopedContinuityInvalidationListener(null)
        WeChatIsolationController.setScopedCaptureActiveProbe(null)
        WeChatIsolationController.setLiveWatchLoopStopProbe(null)
        WeChatIsolationController.setLiveStateListener(null)
        WeChatIsolationController.setContactVerificationListener(null)
        AgentAccessibilityService.eventListener = null
        WeChatIsolationController.setNotificationForwarder(null)
        wsClient.stop("service destroyed")
        overlayCoordinator.reset()
        floatingBall.shutdown()
        capture.stop()
        AgentRuntime.setRemoteActive(false)
        AgentRuntime.setSessionActive(false)
        scope.cancel()
        super.onDestroy()
    }
}
