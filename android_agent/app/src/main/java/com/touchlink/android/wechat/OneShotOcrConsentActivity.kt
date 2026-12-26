package com.touchlink.android.wechat

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.touchlink.android.agent.AgentForegroundService
import com.touchlink.android.agent.AgentRuntime

internal enum class ConfirmLaunchOutcome {
    LAUNCHED,
    NEED_RETRY_WINDOW_ID,
    NOT_READY_OR_STOPPED,
    ALREADY_HANDLED,
    SESSION_INVALID,
    ENGINE_REJECTED,
    LAUNCH_FAILED,
}

internal class OneShotOcrConsentCoordinator(
    private val isSessionActive: (requireActiveSuspension: Boolean) -> Boolean,
    private val confirmWindowWithEngine: (
        windowId: Int,
        expectedFlowId: String,
        expectedEpoch: Long,
        expectedPreviousBridgeWindowId: Int,
    ) -> Boolean,
    private val launchSystemConsent: () -> Unit,
    private val onAbortBeforeLaunch: (reasonCode: String, reasonZh: String) -> Unit,
) {
    private var ocrMode: String = "chat"
    private var expectedFlowId: String = ""
    private var expectedVerificationEpoch: Long = -1L
    private var requireActiveSuspension: Boolean = true
    private var created: Boolean = false
    private var attached: Boolean = false
    private var stoppedBeforeLaunch: Boolean = false
    private var launchStarted: Boolean = false
    private var resolved: Boolean = false
    private var aborted: Boolean = false
    private var registeredWindowId: Int = -1

    fun hasLaunched(): Boolean = launchStarted
    fun isResolved(): Boolean = resolved
    fun isAborted(): Boolean = aborted
    fun registeredWindowId(): Int = registeredWindowId
    fun requiresActiveSuspension(): Boolean = requireActiveSuspension

    fun onCreate(
        ocrMode: String,
        expectedFlowId: String,
        expectedVerificationEpoch: Long,
        restoredLaunched: Boolean = false,
        restoredResolved: Boolean = false,
        restoredWindowId: Int = -1,
        requireActiveSuspension: Boolean = true,
    ): Boolean {
        this.ocrMode = ocrMode.ifBlank { "chat" }
        this.expectedFlowId = expectedFlowId
        this.expectedVerificationEpoch = expectedVerificationEpoch
        this.requireActiveSuspension = requireActiveSuspension ||
            this.ocrMode != "me_tab" ||
            this.expectedFlowId.isNotBlank() ||
            this.expectedVerificationEpoch >= 0L
        this.created = true
        this.launchStarted = restoredLaunched
        this.resolved = restoredResolved
        if (restoredWindowId > 0) {
            this.registeredWindowId = restoredWindowId
        }
        if (!restoredLaunched && !restoredResolved && !isSessionActive(this.requireActiveSuspension)) {
            aborted = true
            resolved = true
            val isStandaloneDenied = !this.requireActiveSuspension
            onAbortBeforeLaunch(
                if (isStandaloneDenied) "OCR_CONSENT_WINDOW_REJECTED" else "OCR_CONSENT_EXPIRED",
                if (isStandaloneDenied) {
                    "OCR_CONSENT_WINDOW_REJECTED: 当前处于分身或异常微信状态，禁止发起主号识字授权"
                } else {
                    "OCR_CONSENT_EXPIRED: 单次识字授权会话已失效或已更新，请重新发起"
                },
            )
            return false
        }
        return true
    }

    fun onAttachedToWindow() {
        attached = true
    }

    fun tryConfirmAndLaunch(ownWindowId: Int): ConfirmLaunchOutcome {
        if (resolved || aborted) return ConfirmLaunchOutcome.ALREADY_HANDLED
        if (launchStarted) {
            if (!created || !attached) return ConfirmLaunchOutcome.NOT_READY_OR_STOPPED
            if (ownWindowId <= 0) {
                return if (registeredWindowId > 0 || isSessionActive(true)) {
                    ConfirmLaunchOutcome.NEED_RETRY_WINDOW_ID
                } else {
                    ConfirmLaunchOutcome.ALREADY_HANDLED
                }
            }
            if (ownWindowId != registeredWindowId) {
                if (isSessionActive(true)) {
                    if (confirmWindowWithEngine(ownWindowId, expectedFlowId, expectedVerificationEpoch, registeredWindowId)) {
                        registeredWindowId = ownWindowId
                    }
                } else if (!requireActiveSuspension) {
                    registeredWindowId = ownWindowId
                }
            }
            return ConfirmLaunchOutcome.ALREADY_HANDLED
        }
        if (!created || !attached || stoppedBeforeLaunch) {
            return ConfirmLaunchOutcome.NOT_READY_OR_STOPPED
        }
        if (ownWindowId <= 0) {
            return ConfirmLaunchOutcome.NEED_RETRY_WINDOW_ID
        }
        if (!isSessionActive(requireActiveSuspension)) {
            aborted = true
            resolved = true
            onAbortBeforeLaunch(
                if (requireActiveSuspension) "OCR_CONSENT_EXPIRED" else "OCR_CONSENT_WINDOW_REJECTED",
                if (requireActiveSuspension) {
                    "OCR_CONSENT_EXPIRED: 单次识字授权会话已失效或已更新，请重新发起"
                } else {
                    "OCR_CONSENT_WINDOW_REJECTED: 当前处于分身或异常微信状态，已取消拉起"
                },
            )
            return ConfirmLaunchOutcome.SESSION_INVALID
        }
        if (requireActiveSuspension || isSessionActive(true)) {
            if (!confirmWindowWithEngine(ownWindowId, expectedFlowId, expectedVerificationEpoch, -1)) {
                aborted = true
                resolved = true
                onAbortBeforeLaunch(
                    "OCR_CONSENT_WINDOW_REJECTED",
                    "OCR_CONSENT_WINDOW_REJECTED: 未能确认当前授权桥接窗口归属，已取消拉起",
                )
                return ConfirmLaunchOutcome.ENGINE_REJECTED
            }
        }
        registeredWindowId = ownWindowId
        launchStarted = true
        return try {
            launchSystemConsent()
            ConfirmLaunchOutcome.LAUNCHED
        } catch (_: Throwable) {
            resolved = true
            aborted = true
            onAbortBeforeLaunch(
                "OCR_CONSENT_CANCELLED",
                "OCR_CONSENT_CANCELLED: 屏幕采集授权弹窗启动失败，请重试",
            )
            ConfirmLaunchOutcome.LAUNCH_FAILED
        }
    }

    fun abortWindowAttachTimeout() {
        if (resolved || aborted || launchStarted) return
        aborted = true
        resolved = true
        onAbortBeforeLaunch(
            "OCR_CONSENT_WINDOW_UNATTACHED",
            "OCR_CONSENT_WINDOW_UNATTACHED: 授权桥接窗口未就绪，已取消拉起，请重试",
        )
    }

    fun onStoppedBeforeLaunch(isChangingConfigurations: Boolean) {
        if (isChangingConfigurations || launchStarted || resolved || aborted) return
        stoppedBeforeLaunch = true
        aborted = true
        resolved = true
        onAbortBeforeLaunch(
            "OCR_CONSENT_CANCELLED",
            "OCR_CONSENT_CANCELLED: 授权窗口已退出前台，请重试",
        )
    }

    fun onActivityResultReceived(): Boolean {
        if (resolved || aborted) return false
        resolved = true
        return true
    }

    fun onReplacedByNewIntent(): Boolean {
        if (resolved || aborted) return false
        aborted = true
        resolved = true
        return true
    }

    fun onDestroy(isFinishing: Boolean) {
        if (!resolved && !aborted && isFinishing) {
            aborted = true
            resolved = true
            onAbortBeforeLaunch(
                "OCR_CONSENT_CANCELLED",
                "OCR_CONSENT_CANCELLED: 屏幕采集授权流程中断，请重试",
            )
        }
    }
}

/**
 * Pure unit-testable coordinator for [OneShotOcrConsentActivity.OCR_MODE_SCOPED_VERIFY].
 * Enforces strictly single-use, in-process request binding, user-choice intent creation (never
 * full-screen fallback), and clean rejection of cancel/back, process rebuild, out-of-order,
 * and superseded late results.
 */
internal class ScopedConsentActivityCoordinator(
    private val isRequestActive: (
        promptSeq: Long,
        promptNonce: String,
        flowId: String,
        epoch: Long,
        subscriptionId: String,
        bindingVersion: Int?,
        allowAlreadyLaunched: Boolean,
    ) -> Boolean,
    private val markUserChoiceLaunched: (
        promptSeq: Long,
        promptNonce: String,
        flowId: String,
        epoch: Long,
        subscriptionId: String,
        bindingVersion: Int?,
    ) -> Boolean,
    private val prepareUserChoiceIntent: () -> Intent?,
    private val launchSystemConsent: (Intent) -> Unit,
    private val completeResult: (
        promptSeq: Long,
        promptNonce: String,
        flowId: String,
        epoch: Long,
        subscriptionId: String,
        bindingVersion: Int?,
        resultCode: Int,
        data: Intent?,
    ) -> ScopedConsentClaimHandle,
    private val cancelPrompt: (
        promptSeq: Long,
        promptNonce: String,
        flowId: String,
        epoch: Long,
        subscriptionId: String,
        bindingVersion: Int?,
        reasonCode: String,
        reasonZh: String,
    ) -> Unit,
    private val onTerminalAbort: (reasonCode: String, reasonZh: String) -> Unit,
) {
    private var promptSeq: Long = -1L
    private var promptNonce: String = ""
    private var expectedFlowId: String = ""
    private var expectedEpoch: Long = -1L
    private var expectedSubscriptionId: String = ""
    private var expectedBindingVersion: Int? = null

    private var created: Boolean = false
    private var attached: Boolean = false
    private var stoppedBeforeLaunch: Boolean = false
    private var launchStarted: Boolean = false
    private var resolved: Boolean = false
    private var aborted: Boolean = false
    private var registeredWindowId: Int = -1

    fun hasLaunched(): Boolean = launchStarted
    fun isResolved(): Boolean = resolved
    fun isAborted(): Boolean = aborted
    fun registeredWindowId(): Int = registeredWindowId

    fun onCreate(
        promptSeq: Long,
        promptNonce: String,
        flowId: String,
        epoch: Long,
        subscriptionId: String,
        bindingVersion: Int?,
        restoredLaunched: Boolean = false,
        restoredResolved: Boolean = false,
        restoredWindowId: Int = -1,
    ): Boolean {
        this.promptSeq = promptSeq
        this.promptNonce = promptNonce.trim()
        this.expectedFlowId = flowId.trim()
        this.expectedEpoch = epoch
        this.expectedSubscriptionId = subscriptionId.trim()
        this.expectedBindingVersion = bindingVersion?.takeIf { it > 0 }
        this.created = true
        this.launchStarted = restoredLaunched
        this.resolved = restoredResolved
        if (restoredWindowId > 0) {
            this.registeredWindowId = restoredWindowId
        }
        val validInputs = this.promptSeq > 0L &&
            this.promptNonce.isNotEmpty() &&
            this.expectedFlowId.isNotEmpty() &&
            this.expectedEpoch >= 0L &&
            this.expectedSubscriptionId.isNotEmpty() &&
            this.expectedBindingVersion != null
        if (!validInputs) {
            aborted = true
            resolved = true
            onTerminalAbort("SCOPED_PROMPT_INVALID_CONTEXT", "单应用授权请求参数缺失或无效，已拒绝拉起")
            return false
        }
        if (restoredResolved) {
            return true
        }
        if (!isRequestActive(
                this.promptSeq,
                this.promptNonce,
                this.expectedFlowId,
                this.expectedEpoch,
                this.expectedSubscriptionId,
                this.expectedBindingVersion,
                restoredLaunched,
            )
        ) {
            aborted = true
            resolved = true
            val code = if (restoredLaunched) "SCOPED_PROMPT_PROCESS_REBUILT" else "SCOPED_PROMPT_INVALID_OR_SUPERSEDED"
            val msg = if (restoredLaunched) {
                "系统重建授权页面导致进程内原授权凭据失效，请重新发起单应用授权"
            } else {
                "当前单应用授权请求已失效或被新请求覆盖，已中止拉起"
            }
            cancelPrompt(
                this.promptSeq,
                this.promptNonce,
                this.expectedFlowId,
                this.expectedEpoch,
                this.expectedSubscriptionId,
                this.expectedBindingVersion,
                code,
                msg,
            )
            onTerminalAbort(code, msg)
            return false
        }
        return true
    }

    fun onAttachedToWindow() {
        attached = true
    }

    fun tryConfirmAndLaunch(ownWindowId: Int): ConfirmLaunchOutcome {
        if (resolved || aborted) return ConfirmLaunchOutcome.ALREADY_HANDLED
        if (launchStarted) {
            return if (!created || !attached) ConfirmLaunchOutcome.NOT_READY_OR_STOPPED
            else ConfirmLaunchOutcome.ALREADY_HANDLED
        }
        if (!created || !attached || stoppedBeforeLaunch) {
            return ConfirmLaunchOutcome.NOT_READY_OR_STOPPED
        }
        if (ownWindowId <= 0) {
            return ConfirmLaunchOutcome.NEED_RETRY_WINDOW_ID
        }
        if (!isRequestActive(
                promptSeq,
                promptNonce,
                expectedFlowId,
                expectedEpoch,
                expectedSubscriptionId,
                expectedBindingVersion,
                false,
            )
        ) {
            aborted = true
            resolved = true
            cancelPrompt(
                promptSeq,
                promptNonce,
                expectedFlowId,
                expectedEpoch,
                expectedSubscriptionId,
                expectedBindingVersion,
                "SCOPED_PROMPT_INVALID_OR_SUPERSEDED",
                "单应用授权请求已失效或被替换，已取消拉起",
            )
            onTerminalAbort("SCOPED_PROMPT_INVALID_OR_SUPERSEDED", "单应用授权请求已失效或被替换，已取消拉起")
            return ConfirmLaunchOutcome.SESSION_INVALID
        }
        val consentIntent = try {
            prepareUserChoiceIntent()
        } catch (_: Throwable) {
            null
        }
        if (consentIntent == null) {
            aborted = true
            resolved = true
            cancelPrompt(
                promptSeq,
                promptNonce,
                expectedFlowId,
                expectedEpoch,
                expectedSubscriptionId,
                expectedBindingVersion,
                "SCOPE_API_LEVEL_UNSUPPORTED",
                "仅 Android 14+ 支持单应用屏幕共享选择，禁止降级整屏授权",
            )
            onTerminalAbort("SCOPE_API_LEVEL_UNSUPPORTED", "仅 Android 14+ 支持单应用屏幕共享选择，禁止降级整屏授权")
            return ConfirmLaunchOutcome.LAUNCH_FAILED
        }
        if (!markUserChoiceLaunched(
                promptSeq,
                promptNonce,
                expectedFlowId,
                expectedEpoch,
                expectedSubscriptionId,
                expectedBindingVersion,
            )
        ) {
            aborted = true
            resolved = true
            cancelPrompt(
                promptSeq,
                promptNonce,
                expectedFlowId,
                expectedEpoch,
                expectedSubscriptionId,
                expectedBindingVersion,
                "SCOPED_PROMPT_ORDER_INVALID",
                "单应用授权请求状态冲突，禁止重复拉起",
            )
            onTerminalAbort("SCOPED_PROMPT_ORDER_INVALID", "单应用授权请求状态冲突，禁止重复拉起")
            return ConfirmLaunchOutcome.ENGINE_REJECTED
        }
        registeredWindowId = ownWindowId
        launchStarted = true
        return try {
            launchSystemConsent(consentIntent)
            ConfirmLaunchOutcome.LAUNCHED
        } catch (_: Throwable) {
            resolved = true
            aborted = true
            cancelPrompt(
                promptSeq,
                promptNonce,
                expectedFlowId,
                expectedEpoch,
                expectedSubscriptionId,
                expectedBindingVersion,
                "OCR_CONSENT_CANCELLED",
                "单应用系统选择弹窗启动失败，请重试",
            )
            onTerminalAbort("OCR_CONSENT_CANCELLED", "单应用系统选择弹窗启动失败，请重试")
            ConfirmLaunchOutcome.LAUNCH_FAILED
        }
    }

    fun abortWindowAttachTimeout() {
        if (resolved || aborted || launchStarted) return
        aborted = true
        resolved = true
        cancelPrompt(
            promptSeq,
            promptNonce,
            expectedFlowId,
            expectedEpoch,
            expectedSubscriptionId,
            expectedBindingVersion,
            "OCR_CONSENT_WINDOW_UNATTACHED",
            "授权桥接窗口未就绪，已取消单应用授权，请重试",
        )
        onTerminalAbort("OCR_CONSENT_WINDOW_UNATTACHED", "授权桥接窗口未就绪，已取消单应用授权，请重试")
    }

    fun onStoppedBeforeLaunch(isChangingConfigurations: Boolean) {
        if (isChangingConfigurations || launchStarted || resolved || aborted) return
        stoppedBeforeLaunch = true
        aborted = true
        resolved = true
        cancelPrompt(
            promptSeq,
            promptNonce,
            expectedFlowId,
            expectedEpoch,
            expectedSubscriptionId,
            expectedBindingVersion,
            "OCR_CONSENT_CANCELLED",
            "授权窗口已退出前台，请重试单应用授权",
        )
        onTerminalAbort("OCR_CONSENT_CANCELLED", "授权窗口已退出前台，请重试单应用授权")
    }

    fun onActivityResultReceived(resultCode: Int, data: Intent?): ScopedConsentClaimHandle? {
        if (resolved) {
            // Duplicate / late ActivityResult after resolved or process rebuild
            return null
        }
        resolved = true
        return completeResult(
            promptSeq,
            promptNonce,
            expectedFlowId,
            expectedEpoch,
            expectedSubscriptionId,
            expectedBindingVersion,
            resultCode,
            data,
        )
    }

    fun onReplacedByNewIntent(): Boolean {
        if (resolved || aborted) return false
        aborted = true
        resolved = true
        cancelPrompt(
            promptSeq,
            promptNonce,
            expectedFlowId,
            expectedEpoch,
            expectedSubscriptionId,
            expectedBindingVersion,
            "OCR_CONSENT_SUPERSEDED",
            "已有新的授权请求，已安全终止当前单应用授权窗口",
        )
        return true
    }

    fun onDestroy(isFinishing: Boolean) {
        if (!resolved && !aborted && isFinishing) {
            aborted = true
            resolved = true
            cancelPrompt(
                promptSeq,
                promptNonce,
                expectedFlowId,
                expectedEpoch,
                expectedSubscriptionId,
                expectedBindingVersion,
                "OCR_CONSENT_CANCELLED",
                "单应用授权流程已取消或返回，请重试",
            )
            onTerminalAbort("OCR_CONSENT_CANCELLED", "单应用授权流程已取消或返回，请重试")
        }
    }
}

internal data class ParsedConsentRequest(
    val ocrMode: String,
    val targetCustomer: String,
    val expectedFlowId: String,
    val expectedVerificationEpoch: Long,
    val requireActiveSuspension: Boolean,
    val scopedPromptSeq: Long,
    val scopedPromptNonce: String,
    val expectedSubscriptionId: String,
    val expectedBindingVersion: Int?,
    val expectedConsentSessionId: Long = -1L,
) {
    val isScopedMode: Boolean get() = ocrMode == OneShotOcrConsentActivity.OCR_MODE_SCOPED_VERIFY
}

/**
 * Coordinates singleInstance `onNewIntent` arrivals while an older consent prompt is in flight:
 * freezes and closes the old request so late ActivityResults cannot bind to the new request, and
 * emits an explicit retry signal for the new request so it never gets dropped silently.
 */
internal class ConsentSingleInstanceRouter(
    private val legacyCoordinator: OneShotOcrConsentCoordinator,
    private val scopedCoordinator: ScopedConsentActivityCoordinator,
    private val cancelPendingAttach: () -> Unit,
    private val onAbortCurrentLegacy: (code: String, reason: String) -> Unit,
    private val onRejectIncomingScoped: (request: ParsedConsentRequest, code: String, reason: String) -> Unit,
    private val onRejectIncomingLegacy: (request: ParsedConsentRequest, code: String, reason: String) -> Unit,
    private val finishHost: () -> Unit,
) {
    fun onNewIntent(currentIsScoped: Boolean, incoming: ParsedConsentRequest) {
        cancelPendingAttach()
        if (currentIsScoped) {
            scopedCoordinator.onReplacedByNewIntent()
        } else if (legacyCoordinator.onReplacedByNewIntent()) {
            onAbortCurrentLegacy(
                "OCR_CONSENT_SUPERSEDED",
                "OCR_CONSENT_SUPERSEDED: 已有新的授权请求，已安全终止当前识字窗口",
            )
        }
        val busyCode = "OCR_CONSENT_INSTANCE_BUSY"
        if (incoming.isScopedMode) {
            onRejectIncomingScoped(
                incoming,
                busyCode,
                "已有授权弹窗正在进行或关闭中，已安全结束旧窗口，请重新发起单应用授权",
            )
        } else {
            onRejectIncomingLegacy(
                incoming,
                busyCode,
                "$busyCode: 已有授权弹窗正在进行或关闭中，已安全结束旧窗口，请重试",
            )
        }
        finishHost()
    }
}

/**
 * Transparent activity used ONLY to obtain explicit one-time MediaProjection consent
 * without pulling the user away from WeChat when triggering local OCR verification/backfill
 * from the floating control bar.
 */
class OneShotOcrConsentActivity : ComponentActivity() {
    companion object {
        const val EXTRA_OCR_MODE = "ocr_mode" // "chat" | "me_tab" | "scoped_verify"
        const val OCR_MODE_SCOPED_VERIFY = "scoped_verify"
        const val EXTRA_TARGET_CUSTOMER = "target_customer"
        const val EXTRA_EXPECTED_FLOW_ID = "expected_flow_id"
        const val EXTRA_EXPECTED_VERIFICATION_EPOCH = "expected_verification_epoch"
        const val EXTRA_REQUIRE_ACTIVE_SUSPENSION = "require_active_suspension"
        const val EXTRA_SCOPED_PROMPT_SEQ = "scoped_prompt_seq"
        const val EXTRA_SCOPED_PROMPT_NONCE = "scoped_prompt_nonce"
        const val EXTRA_EXPECTED_SUBSCRIPTION_ID = "expected_subscription_id"
        const val EXTRA_EXPECTED_BINDING_VERSION = "expected_binding_version"
        const val EXTRA_EXPECTED_CONSENT_SESSION_ID = "expected_consent_session_id"
        private const val KEY_CONSENT_LAUNCHED = "consent_launched"
        private const val KEY_CONSENT_RESOLVED = "consent_resolved"
        private const val KEY_CONSENT_WINDOW_ID = "consent_window_id"
        private const val KEY_CONSENT_SESSION_ID = "consent_session_id_state"
        private const val KEY_SCOPED_PROMPT_SEQ = "scoped_prompt_seq_state"
        private const val KEY_SCOPED_PROMPT_NONCE = "scoped_prompt_nonce_state"
        private const val MAX_ATTACH_ID_RETRIES = 20
        private const val ATTACH_RETRY_DELAY_MS = 16L

        fun createLaunchIntent(
            context: Context,
            ocrMode: String,
            targetCustomer: String = "",
            expectedFlowId: String = "",
            expectedVerificationEpoch: Long = -1L,
            requireActiveSuspension: Boolean = true,
            expectedConsentSessionId: Long = -1L,
        ): Intent = Intent(context, OneShotOcrConsentActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            putExtra(EXTRA_OCR_MODE, ocrMode)
            putExtra(EXTRA_TARGET_CUSTOMER, targetCustomer)
            putExtra(EXTRA_EXPECTED_FLOW_ID, expectedFlowId)
            putExtra(EXTRA_EXPECTED_VERIFICATION_EPOCH, expectedVerificationEpoch)
            putExtra(EXTRA_REQUIRE_ACTIVE_SUSPENSION, requireActiveSuspension)
            putExtra(EXTRA_EXPECTED_CONSENT_SESSION_ID, expectedConsentSessionId)
        }

        fun createScopedLaunchIntent(
            context: Context,
            request: ScopedConsentRequest,
        ): Intent = Intent(context, OneShotOcrConsentActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            putExtra(EXTRA_OCR_MODE, OCR_MODE_SCOPED_VERIFY)
            putExtra(EXTRA_EXPECTED_FLOW_ID, request.flowId)
            putExtra(EXTRA_EXPECTED_VERIFICATION_EPOCH, request.epoch)
            putExtra(EXTRA_SCOPED_PROMPT_SEQ, request.promptSeq)
            putExtra(EXTRA_SCOPED_PROMPT_NONCE, request.promptNonce)
            putExtra(EXTRA_EXPECTED_SUBSCRIPTION_ID, request.subscriptionId)
            putExtra(EXTRA_EXPECTED_BINDING_VERSION, request.bindingVersion)
        }
    }

    private var ocrMode: String = "chat"
    private var targetCustomer: String = ""
    private var expectedFlowId: String = ""
    private var expectedVerificationEpoch: Long = -1L
    private var expectedConsentSessionId: Long = -1L
    private var scopedPromptSeq: Long = -1L
    private var scopedPromptNonce: String = ""
    private var expectedSubscriptionId: String = ""
    private var expectedBindingVersion: Int? = null
    private var pendingAttachRunnable: Runnable? = null

    private fun isScopedMode(): Boolean = ocrMode == OCR_MODE_SCOPED_VERIFY

    private val consentLauncher: ActivityResultLauncher<Intent> = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (isScopedMode()) {
            val handle = scopedCoordinator.onActivityResultReceived(res.resultCode, res.data)
            if (handle != null && !handle.ok) {
                recordSafeScopedTelemetry(handle.errorCode, handle.reasonZh)
            }
            finish()
            overridePendingTransition(0, 0)
            return@registerForActivityResult
        }
        if (!coordinator.onActivityResultReceived()) {
            finish()
            overridePendingTransition(0, 0)
            return@registerForActivityResult
        }
        val data = res.data
        if (res.resultCode == RESULT_OK && data != null) {
            val consentSessionId = if (ocrMode == "live_baseline" || ocrMode == "live_increment" || ocrMode == "live_resume" || ocrMode == "operator_command") {
                val sid = WeChatIsolationController.noteLiveOcrSystemConsentResult(
                    ocrMode = ocrMode,
                    expectedFlowId = expectedFlowId,
                    expectedVerificationEpoch = expectedVerificationEpoch,
                    ownWindowId = coordinator.registeredWindowId(),
                    expectedConsentSessionId = expectedConsentSessionId,
                )
                if (sid <= 0L && com.touchlink.android.BuildConfig.DEBUG) {
                    val timingDiag = WeChatIsolationController.engine.formatLiveTimingDiagnostic()
                    if (timingDiag.isNotBlank()) {
                        AgentRuntime.log("LIVE_TIMING", timingDiag)
                    }
                }
                sid
            } else if (ocrMode == "verify_step") {
                val confirmed = WeChatIsolationController.engine.noteVerifyStepOcrSystemConsentResult(
                    ocrMode = ocrMode,
                    expectedFlowId = expectedFlowId,
                    expectedVerificationEpoch = expectedVerificationEpoch,
                    ownWindowId = coordinator.registeredWindowId(),
                    expectedConsentSessionId = expectedConsentSessionId,
                )
                AgentRuntime.log("VFY", "verify_step 系统授权结果确认 confirmed=$confirmed sid=$expectedConsentSessionId")
                expectedConsentSessionId
            } else {
                -1L
            }
            val svc = Intent(this, AgentForegroundService::class.java).apply {
                action = AgentForegroundService.ACTION_RUN_ONESHOT_OCR_BACKFILL
                putExtra(AgentForegroundService.EXTRA_RESULT_CODE, res.resultCode)
                putExtra(AgentForegroundService.EXTRA_PROJECTION_DATA, data)
                putExtra(EXTRA_OCR_MODE, ocrMode)
                putExtra(EXTRA_TARGET_CUSTOMER, targetCustomer)
                putExtra(EXTRA_EXPECTED_FLOW_ID, expectedFlowId)
                putExtra(EXTRA_EXPECTED_VERIFICATION_EPOCH, expectedVerificationEpoch)
                putExtra(AgentForegroundService.EXTRA_CONSENT_SESSION_ID, consentSessionId)
                putExtra(EXTRA_EXPECTED_CONSENT_SESSION_ID, expectedConsentSessionId)
            }
            ContextCompat.startForegroundService(this, svc)
        } else {
            if (ocrMode == "live_baseline" || ocrMode == "live_increment" || ocrMode == "live_resume" || ocrMode == "operator_command") {
                WeChatIsolationController.noteLiveOcrSystemConsentCancelledOrEmpty(
                    ocrMode = ocrMode,
                    expectedFlowId = expectedFlowId,
                    expectedVerificationEpoch = expectedVerificationEpoch,
                    expectedConsentSessionId = expectedConsentSessionId,
                )
                if (com.touchlink.android.BuildConfig.DEBUG) {
                    val timingDiag = WeChatIsolationController.engine.formatLiveTimingDiagnostic()
                    if (timingDiag.isNotBlank()) {
                        AgentRuntime.log("LIVE_TIMING", timingDiag)
                    }
                }
            }
            cancelAndRecordTelemetry(
                errorCode = "OCR_CONSENT_CANCELLED",
                reason = "OCR_CONSENT_CANCELLED: 用户取消单次屏幕采集授权，未执行本机 OCR",
            )
        }
        finish()
        overridePendingTransition(0, 0)
    }

    private val scopedCoordinator: ScopedConsentActivityCoordinator = ScopedConsentActivityCoordinator(
        isRequestActive = { seq, nonce, flowId, epoch, subId, bindingVer, allowLaunched ->
            WeChatIsolationController.isScopedConsentPromptActive(
                promptSeq = seq,
                promptNonce = nonce,
                flowId = flowId,
                epoch = epoch,
                subscriptionId = subId,
                bindingVersion = bindingVer,
                allowAlreadyLaunched = allowLaunched,
            )
        },
        markUserChoiceLaunched = { seq, nonce, flowId, epoch, subId, bindingVer ->
            WeChatIsolationController.markScopedConsentUserChoiceLaunched(
                promptSeq = seq,
                promptNonce = nonce,
                flowId = flowId,
                epoch = epoch,
                subscriptionId = subId,
                bindingVersion = bindingVer,
            )
        },
        prepareUserChoiceIntent = {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            if (mgr == null) null else ScopedMediaProjectionConsentHelper.createUserChoiceConsentIntent(mgr)
        },
        launchSystemConsent = { intent ->
            consentLauncher.launch(intent)
        },
        completeResult = { seq, nonce, flowId, epoch, subId, bindingVer, resultCode, data ->
            WeChatIsolationController.completeScopedConsentPromptResult(
                promptSeq = seq,
                promptNonce = nonce,
                flowId = flowId,
                epoch = epoch,
                subscriptionId = subId,
                bindingVersion = bindingVer,
                resultCode = resultCode,
                projectionData = data,
                notifyListener = true,
            )
        },
        cancelPrompt = { seq, nonce, flowId, epoch, subId, bindingVer, code, reason ->
            WeChatIsolationController.cancelScopedConsentPrompt(
                promptSeq = seq,
                promptNonce = nonce,
                flowId = flowId,
                epoch = epoch,
                subscriptionId = subId,
                bindingVersion = bindingVer,
                reasonCode = code,
                reasonZh = reason,
                notifyListener = true,
            )
        },
        onTerminalAbort = { code, reason ->
            recordSafeScopedTelemetry(code, reason)
            if (!isFinishing && !isDestroyed) {
                finish()
                overridePendingTransition(0, 0)
            }
        },
    )

    private val coordinator: OneShotOcrConsentCoordinator = OneShotOcrConsentCoordinator(
        isSessionActive = { requireSuspension ->
            if (requireSuspension) {
                WeChatIsolationController.engine.hasActiveOcrConsentSuspensionFor(
                    expectedFlowId = expectedFlowId,
                    expectedVerificationEpoch = expectedVerificationEpoch,
                    expectedConsentSessionId = expectedConsentSessionId,
                )
            } else {
                WeChatIsolationController.engine.canLaunchStandaloneMeTabConsent()
            }
        },
        confirmWindowWithEngine = { winId, flowId, epoch, prevBridgeWinId ->
            WeChatIsolationController.confirmOcrConsentActivityWindow(
                windowId = winId,
                expectedFlowId = flowId,
                expectedVerificationEpoch = epoch,
                expectedPreviousBridgeWindowId = prevBridgeWinId,
                expectedConsentSessionId = expectedConsentSessionId,
            )
        },
        launchSystemConsent = {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            consentLauncher.launch(mgr.createScreenCaptureIntent())
        },
        onAbortBeforeLaunch = { code, reason ->
            cancelAndRecordTelemetry(code, reason)
            if (!isFinishing && !isDestroyed) {
                finish()
                overridePendingTransition(0, 0)
            }
        },
    )

    private val singleInstanceRouter: ConsentSingleInstanceRouter by lazy {
        ConsentSingleInstanceRouter(
            legacyCoordinator = coordinator,
            scopedCoordinator = scopedCoordinator,
            cancelPendingAttach = {
                pendingAttachRunnable?.let { runCatching { window.decorView.removeCallbacks(it) } }
                pendingAttachRunnable = null
            },
            onAbortCurrentLegacy = { code, reason ->
                cancelAndRecordTelemetryFor(
                    ocrMode,
                    expectedFlowId,
                    expectedVerificationEpoch,
                    code,
                    reason,
                    expectedConsentSessionId,
                )
            },
            onRejectIncomingScoped = { req, code, reason ->
                val cancelled = if (req.scopedPromptSeq > 0L && req.scopedPromptNonce.isNotBlank()) {
                    WeChatIsolationController.cancelScopedConsentPrompt(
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
                } else {
                    false
                }
                recordSafeScopedTelemetry(code, reason)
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
            onRejectIncomingLegacy = { req, code, reason ->
                cancelAndRecordTelemetryFor(
                    req.ocrMode,
                    req.expectedFlowId,
                    req.expectedVerificationEpoch,
                    code,
                    reason,
                    req.expectedConsentSessionId,
                )
            },
            finishHost = {
                if (!isFinishing && !isDestroyed) {
                    finish()
                    overridePendingTransition(0, 0)
                }
            },
        )
    }

    private fun parseConsentRequest(intent: Intent?): ParsedConsentRequest = ParsedConsentRequest(
        ocrMode = intent?.getStringExtra(EXTRA_OCR_MODE).orEmpty().ifBlank { "chat" },
        targetCustomer = intent?.getStringExtra(EXTRA_TARGET_CUSTOMER).orEmpty(),
        expectedFlowId = intent?.getStringExtra(EXTRA_EXPECTED_FLOW_ID).orEmpty(),
        expectedVerificationEpoch = intent?.getLongExtra(EXTRA_EXPECTED_VERIFICATION_EPOCH, -1L) ?: -1L,
        requireActiveSuspension = intent?.getBooleanExtra(EXTRA_REQUIRE_ACTIVE_SUSPENSION, true) ?: true,
        scopedPromptSeq = intent?.getLongExtra(EXTRA_SCOPED_PROMPT_SEQ, -1L) ?: -1L,
        scopedPromptNonce = intent?.getStringExtra(EXTRA_SCOPED_PROMPT_NONCE).orEmpty(),
        expectedSubscriptionId = intent?.getStringExtra(EXTRA_EXPECTED_SUBSCRIPTION_ID).orEmpty(),
        expectedBindingVersion = (intent?.getIntExtra(EXTRA_EXPECTED_BINDING_VERSION, 0) ?: 0).takeIf { it > 0 },
        expectedConsentSessionId = intent?.getLongExtra(EXTRA_EXPECTED_CONSENT_SESSION_ID, -1L) ?: -1L,
    )

    private fun recordSafeScopedTelemetry(errorCode: String, reason: String) {
        val redactedReason = WeChatPrivacySanitizer.redactStrictWeChatMessage(reason)
        AgentRuntime.setWechatContactVerifyStatus(redactedReason)
        val telemetry = LocalScreenOcrCapture.formatSafeCaptureTelemetry(
            statusCode = errorCode.ifBlank { "OCR_CONSENT_CANCELLED" },
            availableFrames = 0,
            decodedFrames = 0,
            blankFrames = 0,
            decodeFailures = 0,
            projectionStopped = false,
        )
        runCatching { Log.i("TouchLinkOcr", telemetry) }
        AgentRuntime.log("VFY", telemetry)
    }

    private fun cancelAndRecordTelemetry(errorCode: String, reason: String) {
        cancelAndRecordTelemetryFor(
            ocrMode,
            expectedFlowId,
            expectedVerificationEpoch,
            errorCode,
            reason,
            expectedConsentSessionId,
        )
    }

    private fun cancelAndRecordTelemetryFor(
        mode: String,
        flowId: String,
        epoch: Long,
        errorCode: String,
        reason: String,
        consentSessionId: Long = expectedConsentSessionId,
    ) {
        val superseded = WeChatIsolationController.engine.isOcrConsentSupersededByNewerSession(
            expectedFlowId = flowId,
            expectedVerificationEpoch = epoch,
            expectedConsentSessionId = consentSessionId,
        )
        if (!superseded) {
            WeChatIsolationController.cancelOcrConsentSuspensionIfMatching(
                reasonZh = reason,
                errorCode = errorCode,
                expectedConsentSessionId = consentSessionId,
                expectedFlowId = flowId,
                expectedVerificationEpoch = epoch,
            )
            AgentRuntime.setWechatBackfillStatus(reason)
            if (mode == "verify_step") {
                AgentRuntime.setWechatContactVerifyStatus(reason)
            }
        }
        val telemetry = LocalScreenOcrCapture.formatSafeCaptureTelemetry(
            statusCode = errorCode,
            availableFrames = 0,
            decodedFrames = 0,
            blankFrames = 0,
            decodeFailures = 0,
            projectionStopped = false,
        )
        runCatching { Log.i("TouchLinkOcr", telemetry) }
        AgentRuntime.log("OCR", telemetry)
        if (!superseded) {
            AgentForegroundService.activeInstance?.notifyOneShotOcrCancelled(
                ocrMode = mode,
                message = reason,
                expectedConsentSessionId = consentSessionId,
                expectedFlowId = flowId,
                expectedVerificationEpoch = epoch,
            )
        }
    }

    private fun scheduleAttachConfirm(attempt: Int) {
        val decor = runCatching { window.decorView }.getOrNull() ?: return
        pendingAttachRunnable?.let { decor.removeCallbacks(it) }
        val r = Runnable {
            pendingAttachRunnable = null
            if (isFinishing || isDestroyed || !decor.isAttachedToWindow) return@Runnable
            val node = runCatching { decor.createAccessibilityNodeInfo() }.getOrNull()
            val ownId = node?.windowId ?: -1
            @Suppress("DEPRECATION")
            runCatching { node?.recycle() }
            val outcome = if (isScopedMode()) {
                scopedCoordinator.tryConfirmAndLaunch(ownId)
            } else {
                coordinator.tryConfirmAndLaunch(ownId)
            }
            when (outcome) {
                ConfirmLaunchOutcome.NEED_RETRY_WINDOW_ID -> {
                    if (attempt < MAX_ATTACH_ID_RETRIES) {
                        scheduleAttachConfirm(attempt + 1)
                    } else if (isScopedMode()) {
                        scopedCoordinator.abortWindowAttachTimeout()
                    } else {
                        coordinator.abortWindowAttachTimeout()
                    }
                }
                else -> Unit
            }
        }
        pendingAttachRunnable = r
        if (attempt == 0) {
            decor.post(r)
        } else {
            decor.postDelayed(r, ATTACH_RETRY_DELAY_MS)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (isScopedMode()) {
            scopedCoordinator.onAttachedToWindow()
        } else {
            coordinator.onAttachedToWindow()
        }
        scheduleAttachConfirm(0)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        val ready = if (isScopedMode()) {
            !scopedCoordinator.isResolved() && !scopedCoordinator.isAborted()
        } else {
            !coordinator.isResolved() && !coordinator.isAborted()
        }
        if (hasFocus && ready && !isFinishing && !isDestroyed &&
            runCatching { window.decorView.isAttachedToWindow }.getOrDefault(false)
        ) {
            scheduleAttachConfirm(0)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val parsed = parseConsentRequest(intent)
        ocrMode = parsed.ocrMode
        targetCustomer = parsed.targetCustomer
        expectedFlowId = parsed.expectedFlowId
        expectedVerificationEpoch = parsed.expectedVerificationEpoch
        expectedConsentSessionId = savedInstanceState?.getLong(KEY_CONSENT_SESSION_ID, -1L)
            ?.takeIf { it > 0L }
            ?: parsed.expectedConsentSessionId
        val restoredLaunched = savedInstanceState?.getBoolean(KEY_CONSENT_LAUNCHED) == true
        val restoredResolved = savedInstanceState?.getBoolean(KEY_CONSENT_RESOLVED) == true
        val restoredWindowId = savedInstanceState?.getInt(KEY_CONSENT_WINDOW_ID, -1) ?: -1
        if (isScopedMode()) {
            scopedPromptSeq = savedInstanceState?.getLong(KEY_SCOPED_PROMPT_SEQ, -1L)
                ?.takeIf { it > 0L }
                ?: parsed.scopedPromptSeq
            scopedPromptNonce = savedInstanceState?.getString(KEY_SCOPED_PROMPT_NONCE)
                ?.takeIf { it.isNotBlank() }
                ?: parsed.scopedPromptNonce
            expectedSubscriptionId = parsed.expectedSubscriptionId
            expectedBindingVersion = parsed.expectedBindingVersion
            scopedCoordinator.onCreate(
                promptSeq = scopedPromptSeq,
                promptNonce = scopedPromptNonce,
                flowId = expectedFlowId,
                epoch = expectedVerificationEpoch,
                subscriptionId = expectedSubscriptionId,
                bindingVersion = expectedBindingVersion,
                restoredLaunched = restoredLaunched,
                restoredResolved = restoredResolved,
                restoredWindowId = restoredWindowId,
            )
            return
        }
        coordinator.onCreate(
            ocrMode = ocrMode,
            expectedFlowId = expectedFlowId,
            expectedVerificationEpoch = expectedVerificationEpoch,
            restoredLaunched = restoredLaunched,
            restoredResolved = restoredResolved,
            restoredWindowId = restoredWindowId,
            requireActiveSuspension = parsed.requireActiveSuspension,
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Never overwrite current instance fields while the prior ActivityResultLauncher may still complete;
        // terminate the old prompt safely and notify the incoming request to retry cleanly.
        singleInstanceRouter.onNewIntent(
            currentIsScoped = isScopedMode(),
            incoming = parseConsentRequest(intent),
        )
    }

    override fun onStop() {
        super.onStop()
        val launched = if (isScopedMode()) scopedCoordinator.hasLaunched() else coordinator.hasLaunched()
        if (!launched) {
            pendingAttachRunnable?.let { runCatching { window.decorView.removeCallbacks(it) } }
            pendingAttachRunnable = null
        }
        if (isScopedMode()) {
            scopedCoordinator.onStoppedBeforeLaunch(isChangingConfigurations)
        } else {
            coordinator.onStoppedBeforeLaunch(isChangingConfigurations)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (isScopedMode()) {
            outState.putBoolean(KEY_CONSENT_LAUNCHED, scopedCoordinator.hasLaunched())
            outState.putBoolean(KEY_CONSENT_RESOLVED, scopedCoordinator.isResolved())
            outState.putInt(KEY_CONSENT_WINDOW_ID, scopedCoordinator.registeredWindowId())
            outState.putLong(KEY_SCOPED_PROMPT_SEQ, scopedPromptSeq)
            outState.putString(KEY_SCOPED_PROMPT_NONCE, scopedPromptNonce)
        } else {
            outState.putBoolean(KEY_CONSENT_LAUNCHED, coordinator.hasLaunched())
            outState.putBoolean(KEY_CONSENT_RESOLVED, coordinator.isResolved())
            outState.putInt(KEY_CONSENT_WINDOW_ID, coordinator.registeredWindowId())
            outState.putLong(KEY_CONSENT_SESSION_ID, expectedConsentSessionId)
        }
    }

    override fun onDestroy() {
        pendingAttachRunnable?.let { runCatching { window.decorView.removeCallbacks(it) } }
        pendingAttachRunnable = null
        if (isScopedMode()) {
            scopedCoordinator.onDestroy(isFinishing)
        } else {
            coordinator.onDestroy(isFinishing)
        }
        super.onDestroy()
    }
}
