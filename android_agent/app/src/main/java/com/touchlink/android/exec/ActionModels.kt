package com.touchlink.android.exec

import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.ScreenshotCaptureResult
import com.touchlink.android.a11y.SomAnnotator
import com.touchlink.android.a11y.UiTreeExtractor
import com.touchlink.android.a11y.UiTreeSnapshot
import com.touchlink.android.capture.ScreenCaptureManager
import com.touchlink.android.wechat.WeChatIsolationController
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max

data class ExecPolicy(
    val executor: String = "auto", // auto | intent | a11y | esp32
    val fallback: String = "esp32", // esp32 | none
    val humanize: HumanizeMode = HumanizeMode.STEALTH,
    val verifyChange: Boolean = true,
    val verifyWaitMs: Long = 380L,
    val settleWaitMs: Long = 900L,
    val esp32OnlyPackages: Set<String> = emptySet(),
    val jitterMinMs: Long = 0L,
    val jitterMaxMs: Long = 0L,
    val snapshotId: String? = null,
    val idempotent: Boolean = true,
    val expect: JSONObject? = null,
    val deadlineMs: Long = 0L,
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
            val humanizeRaw = if (obj.has("humanize")) obj.optString("humanize", "stealth") else "stealth"
            return ExecPolicy(
                executor = obj.optString("executor", "auto").lowercase(),
                fallback = obj.optString("fallback", "esp32").lowercase(),
                humanize = HumanizeMode.fromString(humanizeRaw),
                verifyChange = obj.optBoolean("verify_change", true),
                verifyWaitMs = obj.optLong("verify_wait_ms", 380L).coerceIn(100L, 2500L),
                settleWaitMs = obj.optLong("settle_wait_ms", 900L).coerceIn(200L, 3000L),
                esp32OnlyPackages = pkgSet,
                jitterMinMs = jMin.coerceIn(0L, 1500L),
                jitterMaxMs = jMax.coerceIn(jMin.coerceIn(0L, 1500L), 2500L),
                snapshotId = obj.optString("snapshot_id", "").ifBlank { null },
                idempotent = obj.optBoolean("idempotent", true),
                expect = obj.optJSONObject("expect"),
                deadlineMs = obj.optLong("deadline_ms", 0L).coerceIn(0L, 180_000L),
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
    val expectMet: Boolean? = null,
    val errorCode: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", ok)
        put("executor_actual", executorActual)
        if (!fallbackReason.isNullOrBlank()) put("fallback_reason", fallbackReason)
        if (!errorCode.isNullOrBlank()) put("error_code", errorCode)
        if (expectMet != null) put("expect_met", expectMet)
        if (detail.isNotBlank()) put("detail", detail)
        put("latency_ms", latencyMs)
        if (data != null) put("data", data)
    }
}

data class CollectedObservation(
    val snapshot: UiTreeSnapshot?,
    val envelope: JSONObject,
    val screenshotB64: String?,
    val screenshotBlocked: Boolean,
    val somApplied: Boolean,
)

class ObservationCollector(
    private val context: Context,
    private val screenCapture: ScreenCaptureManager?,
) {
    @Volatile
    private var previousObservedSnapshot: UiTreeSnapshot? = null

    @Volatile
    private var lastEventCursorMs: Long = 0L

    suspend fun collect(
        includeTree: Boolean = true,
        includeScreenshot: Boolean = false,
        screenshotQuality: Int = 84,
        maxNodes: Int = 140,
        maskPasswords: Boolean = true,
        screenshotMaxDim: Int = 1440,
        somOverlay: Boolean = false,
    ): JSONObject {
        return collectDetailed(
            includeTree = includeTree,
            includeScreenshot = includeScreenshot,
            screenshotQuality = screenshotQuality,
            maxNodes = maxNodes,
            maskPasswords = maskPasswords,
            screenshotMaxDim = screenshotMaxDim,
            somOverlay = somOverlay,
        ).envelope
    }

    suspend fun collectDetailed(
        includeTree: Boolean = true,
        includeScreenshot: Boolean = false,
        screenshotQuality: Int = 84,
        maxNodes: Int = 140,
        maskPasswords: Boolean = true,
        screenshotMaxDim: Int = 1440,
        somOverlay: Boolean = false,
    ): CollectedObservation {
        val a11y = AgentAccessibilityService.instance
        val snap: UiTreeSnapshot? = if (includeTree && a11y != null) {
            a11y.captureUiTree(maxNodes = maxNodes, maskPasswords = maskPasswords, updateCache = true)
        } else {
            null
        }

        val envelope = if (snap != null) {
            snap.toJson().apply {
                val diff = UiTreeExtractor.computeUiDiff(previousObservedSnapshot, snap)
                if (diff != null) put("ui_diff", diff)
                previousObservedSnapshot = snap
            }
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
                put("ime_visible", false)
                put("window_count", 0)
                put("nodes", JSONArray())
            }
        }

        val guardDecision = if (includeTree && a11y != null) {
            WeChatIsolationController.engine.checkScreenshotAllowed()
        } else {
            val (winTitle, winId) = a11y?.getActiveWeChatWindowMeta() ?: ("" to -1)
            val hasFocusEdit = a11y?.hasFocusedEditableInput() ?: false
            WeChatIsolationController.engine.onWindowObservation(
                WeChatIsolationController.toWindowInput(
                    snapshot = snap,
                    fallbackPkg = AgentAccessibilityService.currentPackage.value,
                    fallbackActivity = AgentAccessibilityService.currentActivity.value,
                    windowTitle = winTitle,
                    windowId = winId,
                    hasFocusedEditable = hasFocusEdit,
                )
            )
        }

        // Attach recent Toasts and system action feedback events ONLY when not blocked by WeChat isolation
        if (a11y != null && guardDecision.allowed) {
            val toasts = a11y.getRecentToasts(windowMs = 8_000L)
            if (toasts.isNotEmpty()) {
                envelope.put("recent_toasts", JSONArray(toasts))
            }
            val nowMs = System.currentTimeMillis()
            val evts = a11y.eventsSince(lastEventCursorMs)
            lastEventCursorMs = nowMs
            if (evts.isNotEmpty()) {
                envelope.put("last_action_events", JSONArray(evts.takeLast(12)))
            }
        }

        var finalB64: String? = null
        var blocked = !guardDecision.allowed
        var somApplied = false

        if (!guardDecision.allowed) {
            val filtered = WeChatIsolationController.engine.applyDecisionToObservation(
                decision = guardDecision,
                rawEnvelope = envelope,
                rawScreenshotB64 = null,
            )
            return CollectedObservation(
                snapshot = if (snap != null) snap.copy(nodes = emptyList()) else null,
                envelope = filtered.envelope,
                screenshotB64 = null,
                screenshotBlocked = true,
                somApplied = false,
            )
        }

        if (includeScreenshot) {
            val somNodes = if (somOverlay && snap != null && snap.nodes.isNotEmpty()) snap.nodes else null
            val cap: ScreenshotCaptureResult = when {
                a11y != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                    val res = a11y.takeScreenshotJpegBase64(
                        quality = screenshotQuality,
                        maxDim = screenshotMaxDim,
                        somNodes = somNodes,
                    )
                    if (res.jpegBase64 != null || res.blocked) {
                        res
                    } else if (screenCapture?.isActive() == true) {
                        captureMediaProjectionMaybeSom(screenCapture, somNodes, screenshotQuality)
                    } else {
                        res
                    }
                }
                screenCapture?.isActive() == true -> {
                    captureMediaProjectionMaybeSom(screenCapture, somNodes, screenshotQuality)
                }
                else -> ScreenshotCaptureResult(null, "unavailable", false)
            }
            finalB64 = cap.jpegBase64
            blocked = cap.blocked
            somApplied = cap.somApplied
            if (cap.jpegBase64 != null) {
                envelope.put("screenshot_b64", cap.jpegBase64)
            } else {
                envelope.put("screenshot_b64", JSONObject.NULL)
            }
            envelope.put("screenshot_source", cap.source)
            envelope.put("screenshot_blocked", cap.blocked)
            envelope.put("som_overlay", cap.somApplied)
            envelope.put("visual_hash", cap.visualHash)
        } else {
            envelope.put("screenshot_b64", JSONObject.NULL)
            envelope.put("screenshot_source", "none")
            envelope.put("screenshot_blocked", false)
            envelope.put("som_overlay", false)
            envelope.put("visual_hash", "")
        }

        val annotated = WeChatIsolationController.engine.applyDecisionToObservation(
            decision = guardDecision,
            rawEnvelope = envelope,
            rawScreenshotB64 = finalB64,
        )

        return CollectedObservation(
            snapshot = snap,
            envelope = annotated.envelope,
            screenshotB64 = annotated.screenshotB64,
            screenshotBlocked = annotated.screenshotBlocked,
            somApplied = somApplied,
        )
    }

    private suspend fun captureMediaProjectionMaybeSom(
        capture: ScreenCaptureManager,
        somNodes: List<com.touchlink.android.a11y.UiNodeSummary>?,
        quality: Int,
    ): ScreenshotCaptureResult {
        val raw = capture.captureWithStatus()
        if (raw.jpegBase64 != null && !somNodes.isNullOrEmpty()) {
            val annotated = SomAnnotator.annotateJpegBase64(raw.jpegBase64, somNodes, quality)
            return raw.copy(jpegBase64 = annotated, somApplied = true)
        }
        return raw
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
