package com.touchlink.android.exec

import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.ScreenshotCaptureResult
import com.touchlink.android.capture.ScreenCaptureManager
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max

data class ExecPolicy(
    val executor: String = "auto", // auto | intent | a11y | esp32
    val fallback: String = "esp32", // esp32 | none
    val verifyChange: Boolean = true,
    val verifyWaitMs: Long = 380L,
    val esp32OnlyPackages: Set<String> = emptySet(),
    val jitterMinMs: Long = 0L,
    val jitterMaxMs: Long = 0L,
) {
    companion object {
        fun fromJson(obj: JSONObject?): ExecPolicy {
            if (obj == null) return ExecPolicy()
            val pkgSet = mutableSetOf<String>()
            val arr = obj.optJSONArray("esp32_only_packages")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val p = arr.optString(i, "").trim()
                    if (p.isNotEmpty()) pkgSet.add(p)
                }
            }
            val jitter = obj.optJSONArray("human_jitter_ms")
            val jMin = if (jitter != null && jitter.length() >= 1) jitter.optLong(0, 0L) else 0L
            val jMax = if (jitter != null && jitter.length() >= 2) jitter.optLong(1, jMin) else jMin
            return ExecPolicy(
                executor = obj.optString("executor", "auto").lowercase(),
                fallback = obj.optString("fallback", "esp32").lowercase(),
                verifyChange = obj.optBoolean("verify_change", true),
                verifyWaitMs = obj.optLong("verify_wait_ms", 380L).coerceIn(100L, 2500L),
                esp32OnlyPackages = pkgSet,
                jitterMinMs = jMin.coerceIn(0L, 1500L),
                jitterMaxMs = jMax.coerceIn(jMin.coerceIn(0L, 1500L), 2500L),
            )
        }
    }
}

data class ExecResult(
    val ok: Boolean,
    val executorActual: String,
    val fallbackReason: String? = null,
    val detail: String = "",
    val latencyMs: Long = 0L,
    val resolvedCenterNorm: Pair<Int, Int>? = null,
    val data: JSONObject? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", ok)
        put("executor_actual", executorActual)
        if (!fallbackReason.isNullOrBlank()) put("fallback_reason", fallbackReason)
        if (detail.isNotBlank()) put("detail", detail)
        put("latency_ms", latencyMs)
        if (data != null) put("data", data)
    }
}

class ObservationCollector(
    private val context: Context,
    private val screenCapture: ScreenCaptureManager?,
) {
    suspend fun collect(
        includeTree: Boolean = true,
        includeScreenshot: Boolean = false,
        screenshotQuality: Int = 84,
        maxNodes: Int = 140,
        maskPasswords: Boolean = true,
        screenshotMaxDim: Int = 1440,
    ): JSONObject {
        val a11y = AgentAccessibilityService.instance
        val envelope = if (includeTree && a11y != null) {
            a11y.captureUiTree(maxNodes = maxNodes, maskPasswords = maskPasswords).toJson()
        } else {
            val (w, h) = getDisplaySize()
            JSONObject().apply {
                put("ts_ms", System.currentTimeMillis())
                put("pkg", AgentAccessibilityService.currentPackage.value)
                put("activity", AgentAccessibilityService.currentActivity.value)
                put("screen_w", w)
                put("screen_h", h)
                put("tree_hash", "")
                put("node_count", 0)
                put("nodes", JSONArray())
            }
        }

        if (includeScreenshot) {
            val cap: ScreenshotCaptureResult = when {
                a11y != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                    val res = a11y.takeScreenshotJpegBase64(
                        quality = screenshotQuality,
                        maxDim = screenshotMaxDim,
                    )
                    if (res.jpegBase64 != null || res.blocked) {
                        res
                    } else if (screenCapture?.isActive() == true) {
                        screenCapture.captureWithStatus()
                    } else {
                        res
                    }
                }
                screenCapture?.isActive() == true -> screenCapture.captureWithStatus()
                else -> ScreenshotCaptureResult(null, "unavailable", false)
            }
            if (cap.jpegBase64 != null) {
                envelope.put("screenshot_b64", cap.jpegBase64)
            } else {
                envelope.put("screenshot_b64", JSONObject.NULL)
            }
            envelope.put("screenshot_source", cap.source)
            envelope.put("screenshot_blocked", cap.blocked)
        } else {
            envelope.put("screenshot_b64", JSONObject.NULL)
            envelope.put("screenshot_source", "none")
            envelope.put("screenshot_blocked", false)
        }

        return envelope
    }

    private fun getDisplaySize(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            max(1, b.width()) to max(1, b.height())
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            max(1, dm.widthPixels) to max(1, dm.heightPixels)
        }
    }
}
