package com.touchlink.android.wechat

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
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

        fun createLaunchIntent(
            context: Context,
            ocrMode: String,
            targetCustomer: String = "",
        ): Intent = Intent(context, OneShotOcrConsentActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            putExtra(EXTRA_OCR_MODE, ocrMode)
            putExtra(EXTRA_TARGET_CUSTOMER, targetCustomer)
        }
    }

    private var ocrMode: String = "chat"
    private var targetCustomer: String = ""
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
            }
            ContextCompat.startForegroundService(this, svc)
        } else {
            WeChatIsolationController.cancelOcrConsentSuspension()
            val reason = "用户取消单次屏幕采集授权，未执行本机 OCR"
            AgentRuntime.setWechatBackfillStatus(reason)
            if (ocrMode == "verify_step") {
                AgentRuntime.setWechatContactVerifyStatus(reason)
            }
            AgentRuntime.log("OCR", reason)
        }
        finish()
        overridePendingTransition(0, 0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ocrMode = intent?.getStringExtra(EXTRA_OCR_MODE).orEmpty().ifBlank { "chat" }
        targetCustomer = intent?.getStringExtra(EXTRA_TARGET_CUSTOMER).orEmpty()
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        runCatching {
            consentLauncher.launch(mgr.createScreenCaptureIntent())
        }.onFailure {
            consentResolved = true
            WeChatIsolationController.cancelOcrConsentSuspension(
                reasonZh = "屏幕采集授权弹窗启动失败，实时接待已暂停，请重新核验",
                errorCode = "OCR_CONSENT_CANCELLED",
            )
            finish()
            overridePendingTransition(0, 0)
        }
    }

    override fun onDestroy() {
        if (!consentResolved && isFinishing) {
            WeChatIsolationController.cancelOcrConsentSuspension(
                reasonZh = "屏幕采集授权流程中断，实时接待已暂停，请重新核验",
                errorCode = "OCR_CONSENT_CANCELLED",
            )
        }
        super.onDestroy()
    }
}
