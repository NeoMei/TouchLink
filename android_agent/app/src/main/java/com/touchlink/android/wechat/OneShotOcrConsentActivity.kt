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

    fun onActivityResultReceived() {
        resolved = true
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
 * Transparent activity used ONLY to obtain explicit one-time MediaProjection consent
 * without pulling the user away from WeChat when triggering local OCR verification/backfill
 * from the floating control bar.
 */
class OneShotOcrConsentActivity : ComponentActivity() {
    companion object {
        const val EXTRA_OCR_MODE = "ocr_mode" // "chat" | "me_tab"
        const val EXTRA_TARGET_CUSTOMER = "target_customer"
        const val EXTRA_EXPECTED_FLOW_ID = "expected_flow_id"
        const val EXTRA_EXPECTED_VERIFICATION_EPOCH = "expected_verification_epoch"
        const val EXTRA_REQUIRE_ACTIVE_SUSPENSION = "require_active_suspension"
        private const val KEY_CONSENT_LAUNCHED = "consent_launched"
        private const val KEY_CONSENT_RESOLVED = "consent_resolved"
        private const val KEY_CONSENT_WINDOW_ID = "consent_window_id"
        private const val MAX_ATTACH_ID_RETRIES = 20
        private const val ATTACH_RETRY_DELAY_MS = 16L

        fun createLaunchIntent(
            context: Context,
            ocrMode: String,
            targetCustomer: String = "",
            expectedFlowId: String = "",
            expectedVerificationEpoch: Long = -1L,
            requireActiveSuspension: Boolean = true,
        ): Intent = Intent(context, OneShotOcrConsentActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            putExtra(EXTRA_OCR_MODE, ocrMode)
            putExtra(EXTRA_TARGET_CUSTOMER, targetCustomer)
            putExtra(EXTRA_EXPECTED_FLOW_ID, expectedFlowId)
            putExtra(EXTRA_EXPECTED_VERIFICATION_EPOCH, expectedVerificationEpoch)
            putExtra(EXTRA_REQUIRE_ACTIVE_SUSPENSION, requireActiveSuspension)
        }
    }

    private var ocrMode: String = "chat"
    private var targetCustomer: String = ""
    private var expectedFlowId: String = ""
    private var expectedVerificationEpoch: Long = -1L
    private var pendingAttachRunnable: Runnable? = null

    private val consentLauncher: ActivityResultLauncher<Intent> = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        coordinator.onActivityResultReceived()
        val data = res.data
        if (res.resultCode == RESULT_OK && data != null) {
            val svc = Intent(this, AgentForegroundService::class.java).apply {
                action = AgentForegroundService.ACTION_RUN_ONESHOT_OCR_BACKFILL
                putExtra(AgentForegroundService.EXTRA_RESULT_CODE, res.resultCode)
                putExtra(AgentForegroundService.EXTRA_PROJECTION_DATA, data)
                putExtra(EXTRA_OCR_MODE, ocrMode)
                putExtra(EXTRA_TARGET_CUSTOMER, targetCustomer)
                putExtra(EXTRA_EXPECTED_FLOW_ID, expectedFlowId)
                putExtra(EXTRA_EXPECTED_VERIFICATION_EPOCH, expectedVerificationEpoch)
            }
            ContextCompat.startForegroundService(this, svc)
        } else {
            cancelAndRecordTelemetry(
                errorCode = "OCR_CONSENT_CANCELLED",
                reason = "OCR_CONSENT_CANCELLED: 用户取消单次屏幕采集授权，未执行本机 OCR",
            )
        }
        finish()
        overridePendingTransition(0, 0)
    }

    private val coordinator: OneShotOcrConsentCoordinator = OneShotOcrConsentCoordinator(
        isSessionActive = { requireSuspension ->
            if (requireSuspension) {
                WeChatIsolationController.engine.hasActiveOcrConsentSuspensionFor(
                    expectedFlowId = expectedFlowId,
                    expectedVerificationEpoch = expectedVerificationEpoch,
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

    private fun cancelAndRecordTelemetry(errorCode: String, reason: String) {
        if (!WeChatIsolationController.engine.isOcrConsentSupersededByNewerSession(
                expectedFlowId = expectedFlowId,
                expectedVerificationEpoch = expectedVerificationEpoch,
            )
        ) {
            WeChatIsolationController.cancelOcrConsentSuspension(
                reasonZh = reason,
                errorCode = errorCode,
            )
        }
        AgentRuntime.setWechatBackfillStatus(reason)
        if (ocrMode == "verify_step") {
            AgentRuntime.setWechatContactVerifyStatus(reason)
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
        AgentForegroundService.activeInstance?.notifyOneShotOcrCancelled(ocrMode, reason)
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
            when (coordinator.tryConfirmAndLaunch(ownId)) {
                ConfirmLaunchOutcome.NEED_RETRY_WINDOW_ID -> {
                    if (attempt < MAX_ATTACH_ID_RETRIES) {
                        scheduleAttachConfirm(attempt + 1)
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
        coordinator.onAttachedToWindow()
        scheduleAttachConfirm(0)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !coordinator.isResolved() && !coordinator.isAborted() && !isFinishing && !isDestroyed &&
            runCatching { window.decorView.isAttachedToWindow }.getOrDefault(false)
        ) {
            scheduleAttachConfirm(0)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ocrMode = intent?.getStringExtra(EXTRA_OCR_MODE).orEmpty().ifBlank { "chat" }
        targetCustomer = intent?.getStringExtra(EXTRA_TARGET_CUSTOMER).orEmpty()
        expectedFlowId = intent?.getStringExtra(EXTRA_EXPECTED_FLOW_ID).orEmpty()
        expectedVerificationEpoch = intent?.getLongExtra(EXTRA_EXPECTED_VERIFICATION_EPOCH, -1L) ?: -1L
        val extraRequireSuspension = intent?.getBooleanExtra(EXTRA_REQUIRE_ACTIVE_SUSPENSION, true) ?: true
        val restoredLaunched = savedInstanceState?.getBoolean(KEY_CONSENT_LAUNCHED) == true
        val restoredResolved = savedInstanceState?.getBoolean(KEY_CONSENT_RESOLVED) == true
        val restoredWindowId = savedInstanceState?.getInt(KEY_CONSENT_WINDOW_ID, -1) ?: -1
        coordinator.onCreate(
            ocrMode = ocrMode,
            expectedFlowId = expectedFlowId,
            expectedVerificationEpoch = expectedVerificationEpoch,
            restoredLaunched = restoredLaunched,
            restoredResolved = restoredResolved,
            restoredWindowId = restoredWindowId,
            requireActiveSuspension = extraRequireSuspension,
        )
    }

    override fun onStop() {
        super.onStop()
        if (!coordinator.hasLaunched()) {
            pendingAttachRunnable?.let { runCatching { window.decorView.removeCallbacks(it) } }
            pendingAttachRunnable = null
        }
        coordinator.onStoppedBeforeLaunch(isChangingConfigurations)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_CONSENT_LAUNCHED, coordinator.hasLaunched())
        outState.putBoolean(KEY_CONSENT_RESOLVED, coordinator.isResolved())
        outState.putInt(KEY_CONSENT_WINDOW_ID, coordinator.registeredWindowId())
    }

    override fun onDestroy() {
        pendingAttachRunnable?.let { runCatching { window.decorView.removeCallbacks(it) } }
        pendingAttachRunnable = null
        coordinator.onDestroy(isFinishing)
        super.onDestroy()
    }
}
