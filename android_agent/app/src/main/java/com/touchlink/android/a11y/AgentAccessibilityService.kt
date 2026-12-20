package com.touchlink.android.a11y

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.PowerManager
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.exec.TouchPoint
import com.touchlink.android.model.WsConnState
import com.touchlink.android.overlay.CaptureOverlayGate
import com.touchlink.android.wechat.WeChatInAppAccountDetector
import com.touchlink.android.wechat.WeChatIsolationController
import com.touchlink.android.wechat.WindowObservationInput
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.math.abs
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
    val somApplied: Boolean = false,
    val visualHash: String = "",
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

        @Volatile
        var recorderCallback: ((event: AccessibilityEvent, screenW: Int, screenH: Int) -> Unit)? = null
    }

    @Volatile
    private var lastSnapshot: UiTreeSnapshot? = null

    private val snapshotCacheLock = Any()
    private val snapshotCache = LinkedHashMap<String, UiTreeSnapshot>(6, 0.75f, false)

    private val eventBufferLock = Any()
    private val recentToasts = ArrayDeque<Pair<Long, String>>(10)
    private val recentActionEvents = ArrayDeque<Pair<Long, String>>(24)

    private val screenshotExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "touchlink-screenshot").apply { isDaemon = true }
    }

    @Volatile
    private var lastEventTimeMs: Long = 0L

    @Volatile
    private var lastContentEventTimeMs: Long = 0L

    @Volatile
    private var lastScreenshotTimeMs: Long = 0L

    @Volatile
    private var lastPassiveWeChatProbeMs: Long = 0L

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
        val now = System.currentTimeMillis()
        lastContentEventTimeMs = now

        recorderCallback?.let { cb ->
            val dm = resources.displayMetrics
            runCatching { cb.invoke(event, dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1)) }
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                lastEventTimeMs = now
                val cls = event.className?.toString().orEmpty()
                val nonWeChatWindowTitle = if (!WeChatInAppAccountDetector.isWeChatPackage(pkg)) {
                    event.text?.mapNotNull { it?.toString()?.trim() }?.filter { it.isNotEmpty() }?.joinToString(" ").orEmpty()
                } else {
                    ""
                }
                val pkgChanged = pkg != _currentPackage.value
                _currentPackage.value = pkg
                if (cls.isNotBlank() && !cls.startsWith("android.widget.") && !cls.startsWith("android.view.")) {
                    _currentActivity.value = cls
                }
                val fgDecision = WeChatIsolationController.engine.onForegroundOrWindowChanged(
                    pkg = pkg,
                    activity = cls,
                    windowId = event.windowId,
                    nowMs = now,
                    windowTitle = nonWeChatWindowTitle,
                )
                if (pkgChanged) {
                    if (!WeChatInAppAccountDetector.isWeChatPackage(pkg) || fgDecision.allowed) {
                        recordActionEvent(now, "WINDOW_STATE:$pkg")
                        eventListener?.invoke(
                            "FOREGROUND_CHANGED",
                            JSONObject().put("pkg", pkg).put("class_name", cls)
                        )
                    } else {
                        recordActionEvent(now, "WINDOW_STATE:wechat_isolated")
                    }
                }
                if (WeChatInAppAccountDetector.isWeChatPackage(pkg)) {
                    maybeRunPassiveWeChatProbe(now, force = true)
                } else {
                    WeChatIsolationController.onWeChatWindowEvaluated(
                        windowInput = WindowObservationInput(
                            pkg = pkg,
                            activity = cls,
                            windowTitle = nonWeChatWindowTitle,
                            windowId = event.windowId,
                            nowMs = now,
                        ),
                        decision = fgDecision,
                        wsOnline = AgentRuntime.wsState.value == WsConnState.REGISTERED,
                        screenUnlocked = isDeviceInteractiveAndUnlocked(),
                    )
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                lastEventTimeMs = now
                if (WeChatInAppAccountDetector.isWeChatPackage(pkg)) {
                    maybeRunPassiveWeChatProbe(now, force = false)
                }
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                lastEventTimeMs = now
                if (!WeChatInAppAccountDetector.isWeChatPackage(pkg) ||
                    WeChatIsolationController.engine.checkScreenshotAllowed(now).allowed
                ) {
                    val label = event.text?.firstOrNull()?.toString()?.take(20).orEmpty()
                    recordActionEvent(now, if (label.isNotEmpty()) "VIEW_CLICKED:$label" else "VIEW_CLICKED")
                } else {
                    recordActionEvent(now, "VIEW_CLICKED")
                }
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                lastEventTimeMs = now
                val delta = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    "(${event.scrollDeltaX},${event.scrollDeltaY})"
                } else {
                    "(${event.fromIndex}-${event.toIndex}/${event.itemCount})"
                }
                recordActionEvent(now, "VIEW_SCROLLED$delta")
                if (WeChatInAppAccountDetector.isWeChatPackage(pkg)) {
                    val scrolledUp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        event.scrollDeltaY < 0
                    } else {
                        false
                    }
                    WeChatIsolationController.onWeChatScroll(scrolledUp)
                    maybeRunPassiveWeChatProbe(now, force = false)
                }
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                lastEventTimeMs = now
                if (WeChatInAppAccountDetector.isWeChatPackage(pkg)) {
                    // Never read or log typed text in WeChat (especially clone B); only record timing signal.
                    WeChatIsolationController.engine.onWeChatInputActivity(nowMs = now, isEditable = true)
                }
                recordActionEvent(now, "VIEW_TEXT_CHANGED")
            }
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                lastEventTimeMs = now
                if (WeChatInAppAccountDetector.isWeChatPackage(pkg)) {
                    val editableFocus = runCatching {
                        val src = event.source ?: return@runCatching false
                        try {
                            src.isEditable
                        } finally {
                            @Suppress("DEPRECATION")
                            runCatching { src.recycle() }
                        }
                    }.getOrDefault(false)
                    WeChatIsolationController.engine.onWeChatInputActivity(nowMs = now, isEditable = editableFocus)
                }
                recordActionEvent(now, "VIEW_FOCUSED")
            }
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                val cls = event.className?.toString().orEmpty()
                if (WeChatInAppAccountDetector.isWeChatPackage(pkg)) {
                    if (cls.contains("Toast", ignoreCase = true)) {
                        if (WeChatIsolationController.engine.checkScreenshotAllowed(now).allowed) {
                            val texts = event.text?.mapNotNull { it?.toString()?.trim() }?.filter { it.isNotEmpty() }.orEmpty()
                            if (texts.isNotEmpty()) {
                                val joined = texts.joinToString(" | ").take(160)
                                synchronized(eventBufferLock) {
                                    while (recentToasts.size >= 8) recentToasts.removeFirst()
                                    recentToasts.addLast(now to joined)
                                }
                                recordActionEvent(now, "TOAST:${joined.take(40)}")
                            }
                        }
                    } else {
                        // AccessibilityEvent lacks Android UserHandle! Never emit NOTIFICATION_RECEIVED or log text for WeChat here.
                        WeChatIsolationController.onA11yNotificationDropped(now)
                    }
                    return
                }
                val texts = event.text?.mapNotNull { it?.toString()?.trim() }?.filter { it.isNotEmpty() }.orEmpty()
                if (texts.isNotEmpty()) {
                    val joined = texts.joinToString(" | ").take(160)
                    if (cls.contains("Toast", ignoreCase = true)) {
                        synchronized(eventBufferLock) {
                            while (recentToasts.size >= 8) recentToasts.removeFirst()
                            recentToasts.addLast(now to joined)
                        }
                        recordActionEvent(now, "TOAST:${joined.take(40)}")
                    } else {
                        eventListener?.invoke(
                            "NOTIFICATION_RECEIVED",
                            JSONObject()
                                .put("pkg", pkg)
                                .put("title", texts.firstOrNull().orEmpty())
                                .put("text", joined)
                                .put("ts_ms", now)
                        )
                    }
                }
            }
        }
    }

    private fun recordActionEvent(tsMs: Long, tag: String) {
        synchronized(eventBufferLock) {
            while (recentActionEvents.size >= 24) recentActionEvents.removeFirst()
            recentActionEvents.addLast(tsMs to tag)
        }
    }

    fun getRecentToasts(windowMs: Long = 8_000L): List<String> {
        val cutoff = System.currentTimeMillis() - windowMs
        synchronized(eventBufferLock) {
            while (recentToasts.isNotEmpty() && recentToasts.first().first < cutoff) {
                recentToasts.removeFirst()
            }
            return recentToasts.map { it.second }.distinct()
        }
    }

    fun eventsSince(sinceMs: Long): List<String> {
        synchronized(eventBufferLock) {
            return recentActionEvents.filter { it.first >= sinceMs }.map { it.second }
        }
    }

    fun getDisplayRotationDegrees(): Int {
        val rot = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display?.rotation ?: Surface.ROTATION_0
            } else {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                @Suppress("DEPRECATION")
                wm.defaultDisplay.rotation
            }
        }.getOrDefault(Surface.ROTATION_0)
        return when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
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
        runCatching { screenshotExecutor.shutdownNow() }
        super.onDestroy()
    }

    fun lastWindowEventTimeMs(): Long = lastEventTimeMs

    /**
     * Waits until UI events settle (no new accessibility events for [quietMs]),
     * bounded by [maxWaitMs]. Greatly reduces premature snapshots and false ESP32 fallbacks.
     */
    suspend fun waitForUiSettled(
        minWaitMs: Long = 180L,
        quietMs: Long = 260L,
        maxWaitMs: Long = 1200L,
    ) {
        val start = System.currentTimeMillis()
        if (minWaitMs > 0) delay(minWaitMs)
        while (true) {
            val now = System.currentTimeMillis()
            if (now - start >= maxWaitMs) break
            val quietFor = now - lastContentEventTimeMs
            if (quietFor >= quietMs) break
            delay(75L)
        }
    }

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

    private data class CollectedWindows(
        val appWindows: List<WindowRootEntry>,
        val imeVisible: Boolean,
        val imeBoundsNorm: IntArray?,
    )

    private fun collectInteractiveWindows(screenW: Int, screenH: Int): CollectedWindows {
        val winList = runCatching { windows }.getOrNull().orEmpty()
        var imeVisible = false
        var imeBoundsNorm: IntArray? = null
        val screenArea = screenW.toLong() * screenH.toLong()

        data class RawWin(
            val root: AccessibilityNodeInfo,
            val bounds: Rect,
            val layer: Int,
            val focused: Boolean,
            val active: Boolean,
        )

        val rawApps = ArrayList<RawWin>()
        for (w in winList) {
            val rect = Rect()
            w.getBoundsInScreen(rect)
            if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                if (rect.width() > 0 && rect.height() > 0) {
                    imeVisible = true
                    imeBoundsNorm = intArrayOf(
                        ((rect.left.coerceIn(0, screenW) * 1000) / screenW).coerceIn(0, 1000),
                        ((rect.top.coerceIn(0, screenH) * 1000) / screenH).coerceIn(0, 1000),
                        ((rect.right.coerceIn(0, screenW) * 1000) / screenW).coerceIn(0, 1000),
                        ((rect.bottom.coerceIn(0, screenH) * 1000) / screenH).coerceIn(0, 1000),
                    )
                }
                continue
            }
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = w.root ?: continue
            val rPkg = r.packageName?.toString().orEmpty()
            if (rPkg == OWN_PACKAGE || rPkg == "com.android.systemui") {
                @Suppress("DEPRECATION")
                runCatching { r.recycle() }
                continue
            }
            rawApps.add(RawWin(r, rect, w.layer, w.isFocused, w.isActive))
        }

        if (rawApps.isNotEmpty()) {
            // Sort highest Z-layer / focused / active first so dialogs & popups sit at zOrder=0
            rawApps.sortWith(
                compareByDescending<RawWin> { it.layer }
                    .thenByDescending { (if (it.focused) 2 else 0) + (if (it.active) 1 else 0) }
            )
            val entries = rawApps.take(4).mapIndexed { idx, rw ->
                val area = rw.bounds.width().toLong() * rw.bounds.height().toLong()
                val label = when {
                    idx == 0 && rawApps.size > 1 && area < (screenArea * 82L) / 100L -> "dialog"
                    idx == 0 && rawApps.size > 1 -> "top"
                    else -> "app"
                }
                WindowRootEntry(rw.root, rw.bounds, label, idx)
            }
            // Recycle any extra windows beyond top 4
            for (i in 4 until rawApps.size) {
                @Suppress("DEPRECATION")
                runCatching { rawApps[i].root.recycle() }
            }
            return CollectedWindows(entries, imeVisible, imeBoundsNorm)
        }

        // Fallback to single active root
        val fallback = getActiveAppRoot()
        if (fallback != null) {
            val rect = Rect()
            fallback.getBoundsInScreen(rect)
            return CollectedWindows(
                appWindows = listOf(WindowRootEntry(fallback, rect, "app", 0)),
                imeVisible = imeVisible,
                imeBoundsNorm = imeBoundsNorm,
            )
        }
        return CollectedWindows(emptyList(), imeVisible, imeBoundsNorm)
    }

    fun getActiveAppRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        val activePkg = active?.packageName?.toString().orEmpty()
        if (active != null && activePkg.isNotEmpty() && activePkg != OWN_PACKAGE && activePkg != "com.android.systemui") {
            return active
        }
        @Suppress("DEPRECATION")
        runCatching { active?.recycle() }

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

    fun getActiveWeChatWindowMeta(): Pair<String, Int> {
        val winList = runCatching { windows }.getOrNull().orEmpty()
        var bestTitle = ""
        var bestId = -1
        for (w in winList) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = w.root ?: continue
            val rPkg = r.packageName?.toString().orEmpty()
            @Suppress("DEPRECATION")
            runCatching { r.recycle() }
            if (WeChatInAppAccountDetector.isWeChatPackage(rPkg)) {
                val title = w.title?.toString()?.trim().orEmpty()
                if (w.isActive || w.isFocused || bestId < 0) {
                    bestTitle = title
                    bestId = w.id
                    if (w.isActive || w.isFocused) break
                }
            }
        }
        return bestTitle to bestId
    }

    fun getForegroundAppWindowMeta(): Triple<String, String, Int> {
        val winList = runCatching { windows }.getOrNull().orEmpty()
        var bestLayer = Int.MIN_VALUE
        var bestScore = -1
        var bestPkg = ""
        var bestTitle = ""
        var bestId = -1
        for (w in winList) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = w.root ?: continue
            val rPkg = r.packageName?.toString().orEmpty()
            @Suppress("DEPRECATION")
            runCatching { r.recycle() }
            if (rPkg.isBlank() || rPkg == OWN_PACKAGE || rPkg == "com.android.systemui") continue
            val score = (if (w.isFocused) 2 else 0) + (if (w.isActive) 1 else 0)
            if (w.layer > bestLayer || (w.layer == bestLayer && score > bestScore)) {
                bestLayer = w.layer
                bestScore = score
                bestPkg = rPkg
                bestTitle = w.title?.toString()?.trim().orEmpty()
                bestId = w.id
            }
        }
        if (bestPkg.isNotBlank()) {
            return Triple(bestPkg, bestTitle, bestId)
        }
        val active = runCatching { rootInActiveWindow }.getOrNull()
        val activePkg = active?.packageName?.toString().orEmpty()
        val activeWinId = active?.windowId ?: -1
        @Suppress("DEPRECATION")
        runCatching { active?.recycle() }
        if (activePkg.isNotBlank() && activePkg != OWN_PACKAGE && activePkg != "com.android.systemui") {
            return Triple(activePkg, "", activeWinId)
        }
        return Triple(_currentPackage.value, "", -1)
    }

    fun hasFocusedEditableInput(): Boolean {
        val focused = findFocusedEditableNode() ?: return false
        @Suppress("DEPRECATION")
        runCatching { focused.recycle() }
        return true
    }

    fun isDeviceInteractiveAndUnlocked(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val interactive = pm?.isInteractive ?: true
        val locked = km?.isKeyguardLocked ?: false
        return interactive && !locked
    }

    fun pollCurrentWeChatForLiveReception() {
        val pkg = _currentPackage.value
        if (!WeChatInAppAccountDetector.isWeChatPackage(pkg)) return
        maybeRunPassiveWeChatProbe(System.currentTimeMillis(), force = true)
    }

    private fun maybeRunPassiveWeChatProbe(nowMs: Long, force: Boolean = false) {
        if (!force && nowMs - lastPassiveWeChatProbeMs < 650L) return
        lastPassiveWeChatProbeMs = nowMs
        val (w, h) = getScreenSize()
        val rot = getDisplayRotationDegrees()
        val collected = collectInteractiveWindows(w, h)
        try {
            val snap = UiTreeExtractor.extractMultiWindow(
                windows = collected.appWindows,
                screenW = w,
                screenH = h,
                fallbackPkg = _currentPackage.value,
                activity = _currentActivity.value,
                maxNodes = 180,
                maskPasswords = true,
                imeVisible = collected.imeVisible,
                imeBounds = collected.imeBoundsNorm,
                rotation = rot,
            )
            val (winTitle, winId) = getActiveWeChatWindowMeta()
            val windowInput = WeChatIsolationController.toWindowInput(
                snapshot = snap,
                fallbackPkg = _currentPackage.value,
                fallbackActivity = _currentActivity.value,
                windowTitle = winTitle,
                windowId = winId,
                hasFocusedEditable = hasFocusedEditableInput(),
            )
            val decision = WeChatIsolationController.engine.onWindowObservation(windowInput)
            WeChatIsolationController.onWeChatWindowEvaluated(
                windowInput = windowInput,
                decision = decision,
                wsOnline = AgentRuntime.wsState.value == WsConnState.REGISTERED,
                screenUnlocked = isDeviceInteractiveAndUnlocked(),
            )
        } finally {
            for (win in collected.appWindows) {
                @Suppress("DEPRECATION")
                runCatching { win.root.recycle() }
            }
        }
    }

    /**
     * Local user-initiated single-chat backfill observation only (never exposed to remote RPCs).
     * Preserves raw nodes into [WindowObservationInput] so [WeChatChatBackfillVerifier] can
     * distinguish empty A11y nodes, clone windows, group chats, and unverified headers accurately.
     */
    fun captureRawWeChatTreeForUserBackfill(): Pair<com.touchlink.android.wechat.WindowObservationInput, com.touchlink.android.wechat.GuardDecision> {
        val (w, h) = getScreenSize()
        val rot = getDisplayRotationDegrees()
        val collected = collectInteractiveWindows(w, h)
        return try {
            val snap = UiTreeExtractor.extractMultiWindow(
                windows = collected.appWindows,
                screenW = w,
                screenH = h,
                fallbackPkg = _currentPackage.value,
                activity = _currentActivity.value,
                maxNodes = 180,
                maskPasswords = true,
                imeVisible = collected.imeVisible,
                imeBounds = collected.imeBoundsNorm,
                rotation = rot,
            )
            val (winTitle, winId) = getActiveWeChatWindowMeta()
            val hasEditableFocus = hasFocusedEditableInput()
            val windowInput = WeChatIsolationController.toWindowInput(
                snapshot = snap,
                fallbackPkg = _currentPackage.value,
                fallbackActivity = _currentActivity.value,
                windowTitle = winTitle,
                windowId = winId,
                hasFocusedEditable = hasEditableFocus,
            )
            val decision = WeChatIsolationController.engine.onWindowObservation(windowInput)
            WeChatIsolationController.updateRuntimeVerification(decision)
            if (snap.pkg.isNotBlank()) {
                _currentPackage.value = snap.pkg
            }
            windowInput to decision
        } finally {
            for (win in collected.appWindows) {
                @Suppress("DEPRECATION")
                runCatching { win.root.recycle() }
            }
        }
    }

    fun captureUiTree(
        maxNodes: Int = 140,
        maskPasswords: Boolean = true,
        updateCache: Boolean = true,
    ): UiTreeSnapshot {
        val (w, h) = getScreenSize()
        val rot = getDisplayRotationDegrees()
        val collected = collectInteractiveWindows(w, h)
        return try {
            val snap = UiTreeExtractor.extractMultiWindow(
                windows = collected.appWindows,
                screenW = w,
                screenH = h,
                fallbackPkg = _currentPackage.value,
                activity = _currentActivity.value,
                maxNodes = maxNodes,
                maskPasswords = maskPasswords,
                imeVisible = collected.imeVisible,
                imeBounds = collected.imeBoundsNorm,
                rotation = rot,
            )
            val (winTitle, winId) = getActiveWeChatWindowMeta()
            val hasEditableFocus = hasFocusedEditableInput()
            val guardDecision = WeChatIsolationController.engine.onWindowObservation(
                WeChatIsolationController.toWindowInput(
                    snapshot = snap,
                    fallbackPkg = _currentPackage.value,
                    fallbackActivity = _currentActivity.value,
                    windowTitle = winTitle,
                    windowId = winId,
                    hasFocusedEditable = hasEditableFocus,
                )
            )
            if (snap.pkg.isNotBlank()) {
                _currentPackage.value = snap.pkg
            }
            if (!guardDecision.allowed) {
                return snap.copy(
                    nodes = emptyList(),
                    treeHash = "blocked_${guardDecision.source.wire}",
                    truncatedNodes = 0,
                )
            }
            if (updateCache) {
                lastSnapshot = snap
                synchronized(snapshotCacheLock) {
                    snapshotCache[snap.snapshotId] = snap
                    while (snapshotCache.size > 4) {
                        val oldest = snapshotCache.keys.firstOrNull() ?: break
                        snapshotCache.remove(oldest)
                    }
                }
            }
            snap
        } finally {
            for (win in collected.appWindows) {
                @Suppress("DEPRECATION")
                runCatching { win.root.recycle() }
            }
        }
    }

    fun getLastSnapshot(): UiTreeSnapshot? = lastSnapshot

    fun getCachedNodeSummary(nodeId: Int, snapshotId: String? = null): UiNodeSummary? {
        val snap = if (!snapshotId.isNullOrBlank()) {
            synchronized(snapshotCacheLock) { snapshotCache[snapshotId] } ?: lastSnapshot
        } else {
            lastSnapshot
        }
        return snap?.nodes?.firstOrNull { it.id == nodeId }
    }

    /** Returns the currently input-focused editable AccessibilityNodeInfo (caller must recycle). */
    fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        val focused = runCatching { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        if (focused != null && focused.packageName?.toString() != OWN_PACKAGE && focused.isEditable) {
            return focused
        }
        @Suppress("DEPRECATION")
        runCatching { focused?.recycle() }
        return null
    }

    /**
     * Finds a live AccessibilityNodeInfo matching [selector] across all visible app windows (top-to-bottom).
     * Caller MUST recycle the returned node after use.
     */
    fun findMatchingNode(
        selector: NodeSelector,
        snapshotId: String? = null,
    ): Pair<AccessibilityNodeInfo?, UiNodeSummary?> {
        val (screenW, screenH) = getScreenSize()
        val collected = collectInteractiveWindows(screenW, screenH)
        if (collected.appWindows.isEmpty()) return null to null

        val targetSummary = selector.nodeId?.let { getCachedNodeSummary(it, snapshotId) }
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
            for (win in collected.appWindows) {
                visit(win.root, 0)
            }
        } finally {
            for (win in collected.appWindows) {
                @Suppress("DEPRECATION")
                runCatching { win.root.recycle() }
            }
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
        val boundsClose = abs(nx1 - summary.bounds[0]) <= 10 &&
            abs(ny1 - summary.bounds[1]) <= 10 &&
            abs(nx2 - summary.bounds[2]) <= 10 &&
            abs(ny2 - summary.bounds[3]) <= 10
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

    suspend fun dispatchNormTap(
        normX: Int,
        normY: Int,
        durationMs: Long = 88L,
        slipPxX: Float = 0f,
        slipPxY: Float = 0f,
    ): Boolean {
        val (w, h) = getScreenSize()
        val px = (normX.coerceIn(0, 1000) * w / 1000f).coerceIn(2f, (w - 2).toFloat())
        val py = (normY.coerceIn(0, 1000) * h / 1000f).coerceIn(2f, (h - 2).toFloat())
        val path = Path().apply {
            moveTo(px, py)
            if (slipPxX != 0f || slipPxY != 0f) {
                lineTo(
                    (px + slipPxX).coerceIn(1f, (w - 1).toFloat()),
                    (py + slipPxY).coerceIn(1f, (h - 1).toFloat()),
                )
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(30L, 2500L))
        return dispatchGestureAsync(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun dispatchNormDoubleTap(
        normX: Int,
        normY: Int,
        dwellMs: Long = 72L,
        gapMs: Long = 115L,
        secondOffsetPxX: Float = 0f,
        secondOffsetPxY: Float = 0f,
    ): Boolean {
        val (w, h) = getScreenSize()
        val px = (normX.coerceIn(0, 1000) * w / 1000f).coerceIn(2f, (w - 2).toFloat())
        val py = (normY.coerceIn(0, 1000) * h / 1000f).coerceIn(2f, (h - 2).toFloat())
        val px2 = (px + secondOffsetPxX).coerceIn(2f, (w - 2).toFloat())
        val py2 = (py + secondOffsetPxY).coerceIn(2f, (h - 2).toFloat())
        val d = dwellMs.coerceIn(35L, 160L)
        val g = gapMs.coerceIn(65L, 240L)
        val p1 = Path().apply { moveTo(px, py) }
        val p2 = Path().apply { moveTo(px2, py2) }
        val s1 = GestureDescription.StrokeDescription(p1, 0L, d)
        val s2 = GestureDescription.StrokeDescription(p2, d + g, d)
        return dispatchGestureAsync(GestureDescription.Builder().addStroke(s1).addStroke(s2).build())
    }

    suspend fun dispatchNormSwipe(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Long = 380L,
        ctrlX: Int? = null,
        ctrlY: Int? = null,
    ): Boolean {
        val (w, h) = getScreenSize()
        val px1 = (x1.coerceIn(0, 1000) * w / 1000f).coerceIn(1f, (w - 1).toFloat())
        val py1 = (y1.coerceIn(0, 1000) * h / 1000f).coerceIn(1f, (h - 1).toFloat())
        val px2 = (x2.coerceIn(0, 1000) * w / 1000f).coerceIn(1f, (w - 1).toFloat())
        val py2 = (y2.coerceIn(0, 1000) * h / 1000f).coerceIn(1f, (h - 1).toFloat())
        val path = Path().apply {
            moveTo(px1, py1)
            if (ctrlX != null && ctrlY != null) {
                val pcx = (ctrlX.coerceIn(0, 1000) * w / 1000f).coerceIn(1f, (w - 1).toFloat())
                val pcy = (ctrlY.coerceIn(0, 1000) * h / 1000f).coerceIn(1f, (h - 1).toFloat())
                quadTo(pcx, pcy, px2, py2)
            } else {
                lineTo(px2, py2)
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(80L, 2500L))
        return dispatchGestureAsync(GestureDescription.Builder().addStroke(stroke).build())
    }

    /**
     * Dispatches a multi-segment variable-velocity trajectory using API 26+ continueStroke,
     * giving L2 Accessibility gestures real acceleration/deceleration and controllable end-velocity
     * instead of Android's default constant-velocity Path interpolation.
     */
    suspend fun dispatchNormTrajectory(points: List<TouchPoint>): Boolean {
        val activePts = points.filter { it.down }
        if (activePts.size < 2) return false
        val (w, h) = getScreenSize()

        fun toPx(pt: TouchPoint): Pair<Float, Float> {
            val px = (pt.x.coerceIn(0, 1000) * w / 1000f).coerceIn(1f, (w - 1).toFloat())
            val py = (pt.y.coerceIn(0, 1000) * h / 1000f).coerceIn(1f, (h - 1).toFloat())
            return px to py
        }

        // Collapse into 4..8 velocity-shaped strokes so GestureDescription stays responsive
        val segCount = activePts.size - 1
        var prevStroke: GestureDescription.StrokeDescription? = null
        for (i in 0 until segCount) {
            val p0 = activePts[i]
            val p1 = activePts[i + 1]
            val (x0, y0) = toPx(p0)
            val (x1, y1) = toPx(p1)
            val segDur = (p1.tMs - p0.tMs).coerceIn(12L, 800L)
            val isLast = (i == segCount - 1)
            val segPath = Path().apply {
                moveTo(x0, y0)
                lineTo(x1, y1)
            }
            val stroke = if (prevStroke == null) {
                GestureDescription.StrokeDescription(segPath, 0L, segDur, !isLast)
            } else {
                prevStroke.continueStroke(segPath, 0L, segDur, !isLast)
            }
            val ok = dispatchGestureAsync(GestureDescription.Builder().addStroke(stroke).build())
            if (!ok) return false
            prevStroke = stroke
        }
        return true
    }

    suspend fun dispatchNormDrag(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        holdMs: Long = 350L,
        dragMs: Long = 450L,
    ): Boolean {
        val (w, h) = getScreenSize()
        val px1 = (x1.coerceIn(0, 1000) * w / 1000f).coerceIn(1f, (w - 1).toFloat())
        val py1 = (y1.coerceIn(0, 1000) * h / 1000f).coerceIn(1f, (h - 1).toFloat())
        val px2 = (x2.coerceIn(0, 1000) * w / 1000f).coerceIn(1f, (w - 1).toFloat())
        val py2 = (y2.coerceIn(0, 1000) * h / 1000f).coerceIn(1f, (h - 1).toFloat())
        val holdPath = Path().apply { moveTo(px1, py1) }
        val dragPath = Path().apply {
            moveTo(px1, py1)
            lineTo(px2, py2)
        }
        val sHold = GestureDescription.StrokeDescription(holdPath, 0L, holdMs.coerceIn(150L, 1500L), true)
        val sDrag = sHold.continueStroke(dragPath, 0L, dragMs.coerceIn(150L, 2000L), false)
        val okHold = dispatchGestureAsync(GestureDescription.Builder().addStroke(sHold).build())
        if (!okHold) return false
        return dispatchGestureAsync(GestureDescription.Builder().addStroke(sDrag).build())
    }

    suspend fun dispatchNormPinch(
        cx: Int = 500,
        cy: Int = 500,
        zoomIn: Boolean = true,
        durationMs: Long = 380L,
    ): Boolean {
        val (w, h) = getScreenSize()
        val pcx = (cx.coerceIn(150, 850) * w / 1000f)
        val pcy = (cy.coerceIn(150, 850) * h / 1000f)
        val near = min(w, h) * 0.08f
        val far = min(w, h) * 0.28f
        val r1 = if (zoomIn) near else far
        val r2 = if (zoomIn) far else near

        val finger1 = Path().apply {
            moveTo((pcx - r1).coerceIn(2f, w - 2f), (pcy - r1).coerceIn(2f, h - 2f))
            lineTo((pcx - r2).coerceIn(2f, w - 2f), (pcy - r2).coerceIn(2f, h - 2f))
        }
        val finger2 = Path().apply {
            moveTo((pcx + r1).coerceIn(2f, w - 2f), (pcy + r1).coerceIn(2f, h - 2f))
            lineTo((pcx + r2).coerceIn(2f, w - 2f), (pcy + r2).coerceIn(2f, h - 2f))
        }
        val dur = durationMs.coerceIn(150L, 1200L)
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(finger1, 0L, dur))
            .addStroke(GestureDescription.StrokeDescription(finger2, 0L, dur))
            .build()
        return dispatchGestureAsync(g)
    }

    private fun min(a: Int, b: Int): Int = if (a < b) a else b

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
     * Enforces Android's 1-second minimum screenshot interval (with 1 automatic backoff retry)
     * to prevent ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT on ColorOS/MIUI/AOSP.
     * Optionally draws Set-of-Mark (SoM) node ID boxes directly on the Bitmap before JPEG encoding.
     */
    suspend fun takeScreenshotJpegBase64(
        quality: Int = 84,
        maxDim: Int = 1440,
        somNodes: List<UiNodeSummary>? = null,
        overlayGate: CaptureOverlayGate? = null,
    ): ScreenshotCaptureResult {
        val guardDecision = WeChatIsolationController.engine.checkScreenshotAllowed()
        if (!guardDecision.allowed) {
            AgentRuntime.log("ISO", "[${guardDecision.errorCode}] 拦截无障碍截屏")
            return ScreenshotCaptureResult(null, "blocked_wechat_isolation", blocked = true)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ScreenshotCaptureResult(null, "a11y_unsupported", false)
        }
        val elapsed = System.currentTimeMillis() - lastScreenshotTimeMs
        if (elapsed in 0..1080L) {
            delay(1080L - elapsed)
        }
        val guardAfterThrottle = WeChatIsolationController.engine.checkScreenshotAllowed()
        if (!guardAfterThrottle.allowed) {
            AgentRuntime.log("ISO", "[${guardAfterThrottle.errorCode}] 拦截无障碍截屏")
            return ScreenshotCaptureResult(null, "blocked_wechat_isolation", blocked = true)
        }
        suspend fun captureOnceHidden(): ScreenshotCaptureResult {
            return if (overlayGate != null) {
                overlayGate.withOverlayTemporarilyHidden {
                    takeScreenshotOnce(quality, maxDim, somNodes)
                }
            } else {
                takeScreenshotOnce(quality, maxDim, somNodes)
            }
        }
        val first = captureOnceHidden()
        if (first.source == "a11y_throttled") {
            delay(1100L)
            val guardRetry = WeChatIsolationController.engine.checkScreenshotAllowed()
            if (!guardRetry.allowed) {
                AgentRuntime.log("ISO", "[${guardRetry.errorCode}] 拦截无障碍截屏")
                return ScreenshotCaptureResult(null, "blocked_wechat_isolation", blocked = true)
            }
            return captureOnceHidden()
        }
        return first
    }

    private suspend fun takeScreenshotOnce(
        quality: Int,
        maxDim: Int,
        somNodes: List<UiNodeSummary>?,
    ): ScreenshotCaptureResult {
        lastScreenshotTimeMs = System.currentTimeMillis()
        return suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    screenshotExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            lastScreenshotTimeMs = System.currentTimeMillis()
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
                                    // On API 30+, FLAG_SECURE triggers onFailure(ERROR_TAKE_SCREENSHOT_SECURE_WINDOW)
                                    // directly; do NOT misclassify legitimate dark-mode apps via brightness heuristic!
                                    val scaled = scaleBitmap(soft, maxDim)
                                    val vHash = computeDHash(scaled)
                                    val finalBmp = if (!somNodes.isNullOrEmpty()) {
                                        SomAnnotator.annotateBitmap(scaled, somNodes)
                                    } else {
                                        scaled
                                    }
                                    val baos = ByteArrayOutputStream()
                                    finalBmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(30, 95), baos)
                                    if (finalBmp !== scaled) finalBmp.recycle()
                                    if (scaled !== soft) scaled.recycle()
                                    val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                                    ScreenshotCaptureResult(
                                        jpegBase64 = b64,
                                        source = "a11y",
                                        blocked = false,
                                        somApplied = !somNodes.isNullOrEmpty(),
                                        visualHash = vHash,
                                    )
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
                            val src = if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                                "a11y_throttled"
                            } else {
                                "a11y"
                            }
                            if (cont.isActive) {
                                cont.resume(ScreenshotCaptureResult(null, src, blocked = blocked))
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

    /**
     * Fast 9x8 grayscale difference hash (dHash, 64-bit hex) on the main viewport (skipping top 6% status bar)
     * so empty-tree apps like WeChat can accurately detect real visual screen transitions.
     */
    private fun computeDHash(bmp: Bitmap): String {
        val cropTop = (bmp.height * 0.06f).roundToInt().coerceIn(0, max(0, bmp.height - 16))
        val cropH = max(8, bmp.height - cropTop)
        val cropped = Bitmap.createBitmap(bmp, 0, cropTop, bmp.width, cropH)
        val tiny = Bitmap.createScaledBitmap(cropped, 9, 8, true)
        if (cropped !== bmp) cropped.recycle()
        var bits = 0L
        var bitIdx = 0
        try {
            for (y in 0 until 8) {
                for (x in 0 until 8) {
                    val p1 = tiny.getPixel(x, y)
                    val p2 = tiny.getPixel(x + 1, y)
                    val g1 = (((p1 shr 16) and 0xFF) * 30 + ((p1 shr 8) and 0xFF) * 59 + (p1 and 0xFF) * 11) / 100
                    val g2 = (((p2 shr 16) and 0xFF) * 30 + ((p2 shr 8) and 0xFF) * 59 + (p2 and 0xFF) * 11) / 100
                    if (g1 > g2) {
                        bits = bits or (1L shl bitIdx)
                    }
                    bitIdx++
                }
            }
        } finally {
            tiny.recycle()
        }
        return String.format("%016x", bits)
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
