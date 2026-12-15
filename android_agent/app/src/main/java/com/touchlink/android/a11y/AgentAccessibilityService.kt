package com.touchlink.android.a11y

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.touchlink.android.agent.AgentRuntime
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.roundToInt

data class NodeSelector(
    val nodeId: Int? = null,
    val resId: String? = null,
    val text: String? = null,
    val textContains: String? = null,
    val desc: String? = null,
    val descContains: String? = null,
    val cls: String? = null,
    val clickableOnly: Boolean = false,
    val editableOnly: Boolean = false,
    val scrollableOnly: Boolean = false,
    val index: Int = 0,
) {
    companion object {
        fun fromJson(obj: JSONObject?): NodeSelector {
            if (obj == null) return NodeSelector()
            return NodeSelector(
                nodeId = if (obj.has("node_id") && !obj.isNull("node_id")) obj.optInt("node_id") else null,
                resId = obj.optString("res_id", "").ifBlank { null },
                text = obj.optString("text", "").ifBlank { null },
                textContains = obj.optString("text_contains", "").ifBlank { null },
                desc = obj.optString("desc", "").ifBlank { null },
                descContains = obj.optString("desc_contains", "").ifBlank { null },
                cls = obj.optString("cls", "").ifBlank { null },
                clickableOnly = obj.optBoolean("clickable_only", false),
                editableOnly = obj.optBoolean("editable_only", false),
                scrollableOnly = obj.optBoolean("scrollable_only", false),
                index = obj.optInt("index", 0).coerceAtLeast(0),
            )
        }
    }
}

data class ScreenshotCaptureResult(
    val jpegBase64: String?,
    val source: String,
    val blocked: Boolean,
)

class AgentAccessibilityService : AccessibilityService() {
    companion object {
        private const val OWN_PACKAGE = "com.touchlink.android"

        @Volatile
        var instance: AgentAccessibilityService? = null
            private set

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        private val _currentPackage = MutableStateFlow("")
        val currentPackage: StateFlow<String> = _currentPackage.asStateFlow()

        private val _currentActivity = MutableStateFlow("")
        val currentActivity: StateFlow<String> = _currentActivity.asStateFlow()

        @Volatile
        var eventListener: ((eventType: String, payload: JSONObject) -> Unit)? = null
    }

    @Volatile
    private var lastSnapshot: UiTreeSnapshot? = null

    @Volatile
    private var lastEventTimeMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _connected.value = true
        AgentRuntime.log("A11Y", "无障碍服务已连接 (API ${Build.VERSION.SDK_INT})")
        eventListener?.invoke("A11Y_STATE_CHANGED", JSONObject().put("enabled", true))
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isBlank() || pkg == OWN_PACKAGE) return
        lastEventTimeMs = System.currentTimeMillis()

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val cls = event.className?.toString().orEmpty()
                val pkgChanged = pkg != _currentPackage.value
                _currentPackage.value = pkg
                if (cls.isNotBlank() && !cls.startsWith("android.widget.") && !cls.startsWith("android.view.")) {
                    _currentActivity.value = cls
                }
                if (pkgChanged) {
                    eventListener?.invoke(
                        "FOREGROUND_CHANGED",
                        JSONObject().put("pkg", pkg).put("class_name", cls)
                    )
                }
            }
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                val texts = event.text?.mapNotNull { it?.toString()?.trim() }?.filter { it.isNotEmpty() }.orEmpty()
                if (texts.isNotEmpty()) {
                    eventListener?.invoke(
                        "NOTIFICATION_RECEIVED",
                        JSONObject()
                            .put("pkg", pkg)
                            .put("title", texts.firstOrNull().orEmpty())
                            .put("text", texts.joinToString(" | "))
                            .put("ts_ms", System.currentTimeMillis())
                    )
                }
            }
        }
    }

    override fun onInterrupt() {
        AgentRuntime.log("A11Y", "无障碍服务被中断")
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        _connected.value = false
        eventListener?.invoke("A11Y_STATE_CHANGED", JSONObject().put("enabled", false))
        AgentRuntime.log("A11Y", "无障碍服务已断开")
        super.onDestroy()
    }

    fun lastWindowEventTimeMs(): Long = lastEventTimeMs

    fun getScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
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

    fun getActiveAppRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        val activePkg = active?.packageName?.toString().orEmpty()
        if (active != null && activePkg.isNotEmpty() && activePkg != OWN_PACKAGE && activePkg != "com.android.systemui") {
            return active
        }
        @Suppress("DEPRECATION")
        runCatching { active?.recycle() }

        // Fallback: inspect interactive windows and pick the largest non-overlay application window
        val winList = runCatching { windows }.getOrNull().orEmpty()
        var best: AccessibilityNodeInfo? = null
        var bestArea = -1L
        val rBounds = Rect()
        for (w in winList) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = w.root ?: continue
            val rPkg = r.packageName?.toString().orEmpty()
            if (rPkg == OWN_PACKAGE || rPkg == "com.android.systemui") {
                @Suppress("DEPRECATION")
                runCatching { r.recycle() }
                continue
            }
            w.getBoundsInScreen(rBounds)
            val area = rBounds.width().toLong() * rBounds.height().toLong()
            if (area > bestArea) {
                @Suppress("DEPRECATION")
                runCatching { best?.recycle() }
                best = r
                bestArea = area
            } else {
                @Suppress("DEPRECATION")
                runCatching { r.recycle() }
            }
        }
        return best
    }

    fun captureUiTree(maxNodes: Int = 140, maskPasswords: Boolean = true): UiTreeSnapshot {
        val (w, h) = getScreenSize()
        val root = getActiveAppRoot()
        return try {
            val snap = UiTreeExtractor.extract(
                root = root,
                screenW = w,
                screenH = h,
                fallbackPkg = _currentPackage.value,
                activity = _currentActivity.value,
                maxNodes = maxNodes,
                maskPasswords = maskPasswords,
            )
            lastSnapshot = snap
            if (snap.pkg.isNotBlank()) {
                _currentPackage.value = snap.pkg
            }
            snap
        } finally {
            @Suppress("DEPRECATION")
            runCatching { root?.recycle() }
        }
    }

    fun getCachedNodeSummary(nodeId: Int): UiNodeSummary? {
        return lastSnapshot?.nodes?.firstOrNull { it.id == nodeId }
    }

    /**
     * Finds a live AccessibilityNodeInfo matching [selector].
     * Caller MUST recycle the returned node after use.
     */
    fun findMatchingNode(selector: NodeSelector): Pair<AccessibilityNodeInfo?, UiNodeSummary?> {
        val (screenW, screenH) = getScreenSize()
        val root = getActiveAppRoot() ?: return null to null

        // If node_id is supplied, resolve its cached summary and locate live node by bounds/text/res
        val targetSummary = selector.nodeId?.let { getCachedNodeSummary(it) }

        val matches = ArrayList<AccessibilityNodeInfo>()
        val rect = Rect()

        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 42) return
            if (node.packageName?.toString() == OWN_PACKAGE) return

            val matched = if (targetSummary != null) {
                matchesSummary(node, targetSummary, screenW, screenH, rect)
            } else {
                matchesSelector(node, selector)
            }

            if (matched) {
                matches.add(AccessibilityNodeInfo.obtain(node))
            }

            val count = node.childCount
            for (i in 0 until count) {
                val c = node.getChild(i) ?: continue
                try {
                    visit(c, depth + 1)
                } finally {
                    @Suppress("DEPRECATION")
                    runCatching { c.recycle() }
                }
            }
        }

        try {
            visit(root, 0)
        } finally {
            @Suppress("DEPRECATION")
            runCatching { root.recycle() }
        }

        if (matches.isEmpty()) return null to targetSummary
        val pickedIdx = selector.index.coerceIn(0, matches.size - 1)
        val picked = matches[pickedIdx]
        for (i in matches.indices) {
            if (i != pickedIdx) {
                @Suppress("DEPRECATION")
                runCatching { matches[i].recycle() }
            }
        }
        val summary = targetSummary ?: nodeToSummary(picked, screenW, screenH)
        return picked to summary
    }

    private fun matchesSummary(
        node: AccessibilityNodeInfo,
        summary: UiNodeSummary,
        screenW: Int,
        screenH: Int,
        rect: Rect,
    ): Boolean {
        node.getBoundsInScreen(rect)
        val nx1 = ((rect.left.coerceIn(0, screenW) * 1000) / screenW)
        val ny1 = ((rect.top.coerceIn(0, screenH) * 1000) / screenH)
        val nx2 = ((rect.right.coerceIn(0, screenW) * 1000) / screenW)
        val ny2 = ((rect.bottom.coerceIn(0, screenH) * 1000) / screenH)
        val boundsClose = kotlin.math.abs(nx1 - summary.bounds[0]) <= 8 &&
            kotlin.math.abs(ny1 - summary.bounds[1]) <= 8 &&
            kotlin.math.abs(nx2 - summary.bounds[2]) <= 8 &&
            kotlin.math.abs(ny2 - summary.bounds[3]) <= 8
        if (!boundsClose) return false

        val cls = node.className?.toString().orEmpty().substringAfterLast('.')
        if (summary.cls.isNotEmpty() && cls != summary.cls) return false
        if (summary.text.isNotEmpty() && summary.text != "***") {
            val t = node.text?.toString()?.trim().orEmpty()
            if (t != summary.text) return false
        }
        return true
    }

    private fun matchesSelector(node: AccessibilityNodeInfo, s: NodeSelector): Boolean {
        if (s.clickableOnly && !node.isClickable) return false
        if (s.editableOnly && !node.isEditable) return false
        if (s.scrollableOnly && !node.isScrollable) return false

        if (s.cls != null) {
            val cls = node.className?.toString().orEmpty()
            if (!cls.equals(s.cls, ignoreCase = true) && !cls.substringAfterLast('.').equals(s.cls, ignoreCase = true)) {
                return false
            }
        }
        if (s.resId != null) {
            val raw = node.viewIdResourceName.orEmpty()
            val shortId = raw.substringAfter(":id/", raw)
            if (raw != s.resId && shortId != s.resId) return false
        }
        if (s.text != null) {
            val t = node.text?.toString()?.trim().orEmpty()
            if (t != s.text) return false
        }
        if (s.textContains != null) {
            val t = node.text?.toString()?.trim().orEmpty()
            if (!t.contains(s.textContains, ignoreCase = true)) return false
        }
        if (s.desc != null) {
            val d = node.contentDescription?.toString()?.trim().orEmpty()
            if (d != s.desc) return false
        }
        if (s.descContains != null) {
            val d = node.contentDescription?.toString()?.trim().orEmpty()
            if (!d.contains(s.descContains, ignoreCase = true)) return false
        }
        return s.resId != null || s.text != null || s.textContains != null ||
            s.desc != null || s.descContains != null || s.cls != null ||
            s.editableOnly || s.scrollableOnly || s.clickableOnly
    }

    private fun nodeToSummary(node: AccessibilityNodeInfo, screenW: Int, screenH: Int): UiNodeSummary {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val nx1 = ((rect.left.coerceIn(0, screenW) * 1000) / screenW).coerceIn(0, 1000)
        val ny1 = ((rect.top.coerceIn(0, screenH) * 1000) / screenH).coerceIn(0, 1000)
        val nx2 = ((rect.right.coerceIn(0, screenW) * 1000) / screenW).coerceIn(0, 1000)
        val ny2 = ((rect.bottom.coerceIn(0, screenH) * 1000) / screenH).coerceIn(0, 1000)
        val rawRes = node.viewIdResourceName.orEmpty()
        return UiNodeSummary(
            id = 0,
            cls = node.className?.toString().orEmpty().substringAfterLast('.'),
            res = rawRes.substringAfter(":id/", rawRes),
            text = if (node.isPassword) "***" else node.text?.toString()?.trim().orEmpty(),
            desc = node.contentDescription?.toString()?.trim().orEmpty(),
            bounds = intArrayOf(nx1, ny1, nx2, ny2),
            flags = buildList {
                if (node.isClickable) add("clickable")
                if (node.isEditable) add("editable")
                if (node.isScrollable) add("scrollable")
                if (node.isPassword) add("password")
            },
        )
    }

    suspend fun dispatchNormTap(normX: Int, normY: Int, durationMs: Long = 55L): Boolean {
        val (w, h) = getScreenSize()
        val px = (normX.coerceIn(0, 1000) * w / 1000f).coerceIn(1f, (w - 1).toFloat())
        val py = (normY.coerceIn(0, 1000) * h / 1000f).coerceIn(1f, (h - 1).toFloat())
        val path = Path().apply { moveTo(px, py) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(30L, 2500L))
        return dispatchGestureAsync(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun dispatchNormSwipe(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Long = 280L,
    ): Boolean {
        val (w, h) = getScreenSize()
        val px1 = (x1.coerceIn(0, 1000) * w / 1000f).coerceIn(1f, (w - 1).toFloat())
        val py1 = (y1.coerceIn(0, 1000) * h / 1000f).coerceIn(1f, (h - 1).toFloat())
        val px2 = (x2.coerceIn(0, 1000) * w / 1000f).coerceIn(1f, (w - 1).toFloat())
        val py2 = (y2.coerceIn(0, 1000) * h / 1000f).coerceIn(1f, (h - 1).toFloat())
        val path = Path().apply {
            moveTo(px1, py1)
            lineTo(px2, py2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(80L, 2000L))
        return dispatchGestureAsync(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun dispatchGestureAsync(gesture: GestureDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!dispatched && cont.isActive) {
                cont.resume(false)
            }
        }

    fun performGlobalNamedAction(act: String): Boolean {
        val actionId = when (act.lowercase()) {
            "home" -> GLOBAL_ACTION_HOME
            "back" -> GLOBAL_ACTION_BACK
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return false
        }
        return performGlobalAction(actionId)
    }

    /**
     * Zero-prompt on-demand screenshot via Android 11+ (API 30) AccessibilityService API.
     */
    suspend fun takeScreenshotJpegBase64(quality: Int = 84, maxDim: Int = 1440): ScreenshotCaptureResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ScreenshotCaptureResult(null, "a11y_unsupported", false)
        }
        return suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val result = runCatching {
                                val hw = Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace
                                )
                                screenshot.hardwareBuffer.close()
                                if (hw == null) {
                                    return@runCatching ScreenshotCaptureResult(null, "a11y", false)
                                }
                                val soft = hw.copy(Bitmap.Config.ARGB_8888, false)
                                hw.recycle()
                                try {
                                    if (isNearlyBlack(soft)) {
                                        ScreenshotCaptureResult(null, "a11y", blocked = true)
                                    } else {
                                        val scaled = scaleBitmap(soft, maxDim)
                                        val baos = ByteArrayOutputStream()
                                        scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(30, 95), baos)
                                        if (scaled !== soft) scaled.recycle()
                                        val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                                        ScreenshotCaptureResult(b64, "a11y", blocked = false)
                                    }
                                } finally {
                                    soft.recycle()
                                }
                            }.getOrElse {
                                ScreenshotCaptureResult(null, "a11y", false)
                            }
                            if (cont.isActive) cont.resume(result)
                        }

                        override fun onFailure(errorCode: Int) {
                            val blocked = errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
                            if (cont.isActive) {
                                cont.resume(ScreenshotCaptureResult(null, "a11y", blocked = blocked))
                            }
                        }
                    }
                )
            } catch (_: Throwable) {
                if (cont.isActive) {
                    cont.resume(ScreenshotCaptureResult(null, "a11y", blocked = false))
                }
            }
        }
    }

    private fun scaleBitmap(src: Bitmap, maxDim: Int): Bitmap {
        val longest = max(src.width, src.height)
        if (longest <= maxDim) return src
        val scale = maxDim.toFloat() / longest.toFloat()
        val w = max(120, (src.width * scale).roundToInt())
        val h = max(120, (src.height * scale).roundToInt())
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    private fun isNearlyBlack(bmp: Bitmap): Boolean {
        val stepX = max(1, bmp.width / 10)
        val stepY = max(1, bmp.height / 12)
        var sum = 0L
        var count = 0
        var y = stepY / 2
        while (y < bmp.height) {
            var x = stepX / 2
            while (x < bmp.width) {
                val p = bmp.getPixel(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                sum += (r + g + b) / 3
                count++
                x += stepX
            }
            y += stepY
        }
        return count > 0 && (sum / count) < 4L
    }
}
