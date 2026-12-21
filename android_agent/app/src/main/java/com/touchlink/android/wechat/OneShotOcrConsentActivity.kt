package com.touchlink.android.wechat

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.touchlink.android.agent.AgentForegroundService
import com.touchlink.android.agent.AgentRuntime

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

        fun createLaunchIntent(
            context: Context,
            ocrMode: String,
            targetCustomer: String = "",
            expectedFlowId: String = "",
            expectedVerificationEpoch: Long = -1L,
        ): Intent = Intent(context, OneShotOcrConsentActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            putExtra(EXTRA_OCR_MODE, ocrMode)
            putExtra(EXTRA_TARGET_CUSTOMER, targetCustomer)
            putExtra(EXTRA_EXPECTED_FLOW_ID, expectedFlowId)
            putExtra(EXTRA_EXPECTED_VERIFICATION_EPOCH, expectedVerificationEpoch)
        }
    }

    private var ocrMode: String = "chat"
    private var targetCustomer: String = ""
    private var expectedFlowId: String = ""
    private var expectedVerificationEpoch: Long = -1L
    private var consentResolved: Boolean = false

    private val consentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        consentResolved = true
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
            val reason = "OCR_CONSENT_CANCELLED: 用户取消单次屏幕采集授权，未执行本机 OCR"
            WeChatIsolationController.cancelOcrConsentSuspension(
                reasonZh = reason,
                errorCode = "OCR_CONSENT_CANCELLED",
            )
            AgentRuntime.setWechatBackfillStatus(reason)
            if (ocrMode == "verify_step") {
                AgentRuntime.setWechatContactVerifyStatus(reason)
            }
            val telemetry = LocalScreenOcrCapture.formatSafeCaptureTelemetry(
                statusCode = "OCR_CONSENT_CANCELLED",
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
        finish()
        overridePendingTransition(0, 0)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // The service's event debounce can coalesce this activity with the
        // projection dialog. Identify our own attached decor directly instead.
        val decor = window.decorView
        decor.post {
            if (!decor.isAttachedToWindow || isFinishing || isDestroyed) return@post
            val node = runCatching { decor.createAccessibilityNodeInfo() }.getOrNull() ?: return@post
            val ownId = node.windowId
            @Suppress("DEPRECATION")
            node.recycle()
            WeChatIsolationController.engine.noteOcrConsentActivityWindow(ownId)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ocrMode = intent?.getStringExtra(EXTRA_OCR_MODE).orEmpty().ifBlank { "chat" }
        targetCustomer = intent?.getStringExtra(EXTRA_TARGET_CUSTOMER).orEmpty()
        expectedFlowId = intent?.getStringExtra(EXTRA_EXPECTED_FLOW_ID).orEmpty()
        expectedVerificationEpoch = intent?.getLongExtra(EXTRA_EXPECTED_VERIFICATION_EPOCH, -1L) ?: -1L
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        runCatching {
            consentLauncher.launch(mgr.createScreenCaptureIntent())
        }.onFailure {
            consentResolved = true
            val reason = "OCR_CONSENT_CANCELLED: 屏幕采集授权弹窗启动失败，请重试"
            WeChatIsolationController.cancelOcrConsentSuspension(
                reasonZh = reason,
                errorCode = "OCR_CONSENT_CANCELLED",
            )
            AgentRuntime.setWechatBackfillStatus(reason)
            if (ocrMode == "verify_step") {
                AgentRuntime.setWechatContactVerifyStatus(reason)
            }
            val telemetry = LocalScreenOcrCapture.formatSafeCaptureTelemetry(
                statusCode = "OCR_CONSENT_CANCELLED",
                availableFrames = 0,
                decodedFrames = 0,
                blankFrames = 0,
                decodeFailures = 0,
                projectionStopped = false,
            )
            runCatching { Log.i("TouchLinkOcr", telemetry) }
            AgentRuntime.log("OCR", telemetry)
            AgentForegroundService.activeInstance?.notifyOneShotOcrCancelled(ocrMode, reason)
            finish()
            overridePendingTransition(0, 0)
        }
    }

    override fun onDestroy() {
        if (!consentResolved && isFinishing) {
            val reason = "OCR_CONSENT_CANCELLED: 屏幕采集授权流程中断，请重试"
            WeChatIsolationController.cancelOcrConsentSuspension(
                reasonZh = reason,
                errorCode = "OCR_CONSENT_CANCELLED",
            )
            AgentRuntime.setWechatBackfillStatus(reason)
            if (ocrMode == "verify_step") {
                AgentRuntime.setWechatContactVerifyStatus(reason)
            }
            val telemetry = LocalScreenOcrCapture.formatSafeCaptureTelemetry(
                statusCode = "OCR_CONSENT_CANCELLED",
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
        super.onDestroy()
    }
}
