package com.touchlink.android.a11y

import com.touchlink.android.exec.SafetyGate
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.accessibilityservice.AccessibilityServiceInfo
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
import android.view.inputmethod.EditorInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.exec.TouchPoint
import com.touchlink.android.exec.UiTreeCaptureOutcome
import com.touchlink.android.exec.UnreadCacheRereadDiag
import com.touchlink.android.exec.UnreadCacheRereadOutcome
import com.touchlink.android.exec.UnreadCacheRereadSkipReason
import com.touchlink.android.model.WsConnState
import com.touchlink.android.overlay.CaptureOverlayGate
import com.touchlink.android.wechat.GuardDecision
import com.touchlink.android.wechat.OBSERVE_PURPOSE_UNREAD_RECONCILE
import com.touchlink.android.wechat.ScopedMediaProjectionConsentHelper
import com.touchlink.android.wechat.UnreadReconcileBindingEpoch
import com.touchlink.android.wechat.VisibleWindowMeta
import com.touchlink.android.wechat.WECHAT_PACKAGE
import com.touchlink.android.wechat.WeChatBindingSnapshot
import com.touchlink.android.wechat.WeChatGuardEngine
import com.touchlink.android.wechat.WeChatInAppAccountDetector
import com.touchlink.android.wechat.WeChatIsolationController
import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer
import com.touchlink.android.wechat.WeChatListUnreadEvidenceCoordinator
import com.touchlink.android.wechat.WeChatSlot
import com.touchlink.android.wechat.WeChatWindowSource
import com.touchlink.android.wechat.WindowObservationInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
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
    val hasExplicitIndex: Boolean = false,
) {
    companion object {
        fun fromJson(obj: JSONObject?): NodeSelector {
            if (obj == null) return NodeSelector()
            val explicitIdx = obj.has("index") && !obj.isNull("index")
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
                index = if (explicitIdx) obj.opt("index").toString().toIntOrNull() ?: -1 else 0,
                hasExplicitIndex = explicitIdx,
            )
        }
    }
}

enum class NodeResolveStatus {
    MATCHED,
    OCR_MATCHED,
    STALE_REF,
    AMBIGUOUS,
    NOT_FOUND,
}

data class ResolvedNodeMatch(
    val node: AccessibilityNodeInfo?,
    val summary: UiNodeSummary?,
    val status: NodeResolveStatus,
    val candidates: List<UiNodeSummary> = emptyList(),
    val detail: String = "",
)

internal object StrictSelectorResolver {
    private const val SAME_CONTROL_CENTER_DIST = 28.0
    private const val MAX_AMBIGUOUS_CANDIDATES = 5

    /**
     * Collapses nested matches that refer to the same visual control (e.g., clickable container + child TextView)
     * so strict ambiguity detection only fires when multiple distinct on-screen controls match a selector.
     */
    fun <T> collapseSameControlMatches(
        items: List<Pair<T, UiNodeSummary>>,
    ): List<Pair<T, UiNodeSummary>> {
        if (items.size <= 1) return items
        val distinct = ArrayList<Pair<T, UiNodeSummary>>(items.size)
        for (entry in items) {
            val cand = entry.second
            val existingIdx = distinct.indexOfFirst { (_, kept) -> isSameVisualControl(kept, cand) }
            if (existingIdx < 0) {
                distinct.add(entry)
            } else {
                val existing = distinct[existingIdx].second
                val candBetter = (cand.isInteractive() && !existing.isInteractive()) ||
                    (cand.isInteractive() == existing.isInteractive() && rectArea(cand.bounds) < rectArea(existing.bounds))
                if (candBetter) {
                    distinct[existingIdx] = entry
                }
            }
        }
        return distinct
    }

    fun <T> resolve(
        items: List<Pair<T, UiNodeSummary>>,
        selector: NodeSelector,
        targetSummary: UiNodeSummary? = null,
    ): Triple<NodeResolveStatus, Pair<T, UiNodeSummary>?, List<UiNodeSummary>> {
        if (items.isEmpty()) {
            if (targetSummary != null) {
                return if (targetSummary.src == "ocr" || targetSummary.src == "a11y+ocr") {
                    Triple(NodeResolveStatus.OCR_MATCHED, null, emptyList())
                } else {
                    Triple(NodeResolveStatus.STALE_REF, null, emptyList())
                }
            }
            return Triple(NodeResolveStatus.NOT_FOUND, null, emptyList())
        }

        val distinct = collapseSameControlMatches(items)
        if (distinct.size > 1 && !selector.hasExplicitIndex) {
            return Triple(
                NodeResolveStatus.AMBIGUOUS,
                null,
                distinct.map { it.second }.take(MAX_AMBIGUOUS_CANDIDATES),
            )
        }
        val pool = if (selector.hasExplicitIndex) items else distinct
        if (selector.index !in pool.indices) return Triple(NodeResolveStatus.STALE_REF, null, emptyList())
        val pickedIdx = selector.index
        return Triple(NodeResolveStatus.MATCHED, pool[pickedIdx], emptyList())
    }

    private fun isSameVisualControl(a: UiNodeSummary, b: UiNodeSummary): Boolean {
        if (a.bounds.size != 4 || b.bounds.size != 4) return false
        val (ax, ay) = a.centerNorm()
        val (bx, by) = b.centerNorm()
        val dx = (ax - bx).toDouble()
        val dy = (ay - by).toDouble()
        if (a.isInteractive() && b.isInteractive() && !a.bounds.contentEquals(b.bounds)) return false
        if (kotlin.math.hypot(dx, dy) > SAME_CONTROL_CENTER_DIST) return false
        val aContainsB = bx in (a.bounds[0] - 8)..(a.bounds[2] + 8) && by in (a.bounds[1] - 8)..(a.bounds[3] + 8)
        val bContainsA = ax in (b.bounds[0] - 8)..(b.bounds[2] + 8) && ay in (b.bounds[1] - 8)..(b.bounds[3] + 8)
        return aContainsB || bContainsA
    }

    private fun rectArea(b: IntArray): Int {
        if (b.size != 4) return Int.MAX_VALUE
        return max(1, b[2] - b[0]) * max(1, b[3] - b[1])
    }
}

data class ScreenshotCaptureResult(
    val jpegBase64: String?,
    val source: String,
    val blocked: Boolean,
    val somApplied: Boolean = false,
    val visualHash: String = "",
    val capturedAtMs: Long = 0L,
    val frameUnchangedAfterAction: Boolean = false,
)

/**
 * Event-driven short-TTL A11y tree cache (TL-08).
 * Any accessibility mutation event increments `mutationEpoch` and invalidates the cache immediately.
 * Security-sensitive callers (SafetyGate, PreExecutionSafetyNet, post-action verification, WeChat)
 * always pass `forceFresh = true` and bypass caching completely.
 */
internal class EventDrivenTreeCache(
    private val ttlMs: Long = DEFAULT_TTL_MS,
) {
    companion object {
        const val DEFAULT_TTL_MS = 1200L
    }

    private data class Entry(
        val snapshot: UiTreeSnapshot,
        val epoch: Long,
        val capturedAtMs: Long,
        val maxNodes: Int,
        val maskPasswords: Boolean,
    )

    private val mutationEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private val lock = Any()
    private var entry: Entry? = null

    fun markMutated(): Long = mutationEpoch.incrementAndGet()

    fun currentEpoch(): Long = mutationEpoch.get()

    fun put(
        snapshot: UiTreeSnapshot,
        epochBeforeCapture: Long,
        nowMs: Long = System.currentTimeMillis(),
        maxNodes: Int,
        maskPasswords: Boolean,
    ) {
        // Never cache WeChat snapshots or trees mutated mid-traversal
        if (WeChatInAppAccountDetector.isWeChatPackage(snapshot.pkg)) return
        if (mutationEpoch.get() != epochBeforeCapture) return
        synchronized(lock) {
            entry = Entry(snapshot, epochBeforeCapture, nowMs, maxNodes, maskPasswords)
        }
    }

    fun getIfFresh(
        nowMs: Long = System.currentTimeMillis(),
        maxNodes: Int,
        maskPasswords: Boolean,
        forceFresh: Boolean,
    ): UiTreeSnapshot? {
        if (forceFresh) return null
        synchronized(lock) {
            val curEpoch = mutationEpoch.get()
            val e = entry ?: return null
            if (e.epoch != curEpoch) return null
            val age = nowMs - e.capturedAtMs
            if (age < 0L || age > ttlMs) return null
            if (e.maxNodes < maxNodes || e.maskPasswords != maskPasswords) return null
            if (WeChatInAppAccountDetector.isWeChatPackage(e.snapshot.pkg)) return null
            return e.snapshot
        }
    }

    fun clear() {
        mutationEpoch.incrementAndGet()
        synchronized(lock) {
            entry = null
        }
    }
}

class AgentAccessibilityService : AccessibilityService() {
    companion object {
        internal const val OWN_PACKAGE = "com.touchlink.android"

        /**
         * Bounded event-driven label cache for unlabeled third-party custom views (strictly skips WeChat & passwords).
         * Inspired by Mika's AccessibilityEvent text cache: captures transient labels emitted on TYPE_VIEW_CLICKED.
         */
        internal object EventTextCache {
            private data class Entry(
                val pkg: String,
                val windowId: Int,
                val bounds: IntArray,
                val label: String,
                val tsMs: Long,
            )

            private const val MAX_ENTRIES = 48
            private const val TTL_MS = 25_000L
            private val entries = ArrayDeque<Entry>(MAX_ENTRIES)

            @Synchronized
            fun record(pkg: String, windowId: Int, bounds: IntArray, label: String, nowMs: Long = System.currentTimeMillis()) {
                val cleanPkg = pkg.trim()
                val cleanLabel = SafetyGate.maskSensitiveOtpText(label.trim()).first.take(48)
                if (windowId < 0 || cleanPkg.isEmpty() || cleanLabel.isEmpty() || bounds.size != 4) return
                if (cleanPkg in SafetyGate.PASSWORD_MANAGER_PACKAGES) return
                if (cleanPkg == OWN_PACKAGE || WeChatInAppAccountDetector.isWeChatPackage(cleanPkg)) return
                pruneLocked(nowMs)
                entries.removeAll { e ->
                    e.pkg == cleanPkg && e.windowId == windowId &&
                        abs(e.bounds[0] - bounds[0]) <= 12 &&
                        abs(e.bounds[1] - bounds[1]) <= 12 &&
                        abs(e.bounds[2] - bounds[2]) <= 12 &&
                        abs(e.bounds[3] - bounds[3]) <= 12
                }
                while (entries.size >= MAX_ENTRIES) {
                    entries.removeFirst()
                }
                entries.addLast(Entry(cleanPkg, windowId, bounds.clone(), cleanLabel, nowMs))
            }

            @Synchronized
            fun lookup(pkg: String, windowId: Int, bounds: IntArray, nowMs: Long = System.currentTimeMillis()): String? {
                if (pkg.isBlank() || WeChatInAppAccountDetector.isWeChatPackage(pkg) || bounds.size != 4) return null
                pruneLocked(nowMs)
                return entries.lastOrNull { e ->
                    e.pkg == pkg && e.windowId == windowId &&
                        abs(e.bounds[0] - bounds[0]) <= 14 &&
                        abs(e.bounds[1] - bounds[1]) <= 14 &&
                        abs(e.bounds[2] - bounds[2]) <= 14 &&
                        abs(e.bounds[3] - bounds[3]) <= 14
                }?.label
            }

            @Synchronized
            fun clear() {
                entries.clear()
            }

            private fun pruneLocked(nowMs: Long) {
                while (entries.isNotEmpty() && nowMs - entries.first().tsMs > TTL_MS) {
                    entries.removeFirst()
                }
            }
        }

        /**
         * Viewport-level 12x12 visual grid motion score (0.0..1.0) between two consecutive frames,
         * enabling video/animation/loading stability detection on custom-drawn third-party apps.
         */
        fun computeViewportGridMotion(prevBmp: Bitmap?, currBmp: Bitmap?, gridCols: Int = 12, gridRows: Int = 12): Float {
            if (prevBmp == null || currBmp == null) return 0f
            if (prevBmp.width < gridCols || prevBmp.height < gridRows ||
                currBmp.width < gridCols || currBmp.height < gridRows
            ) {
                return 0f
            }
            var movingCells = 0
            val totalCells = gridCols * gridRows
            for (gy in 0 until gridRows) {
                val py0 = ((gy + 0.5f) * prevBmp.height / gridRows).toInt().coerceIn(0, prevBmp.height - 1)
                val py1 = ((gy + 0.5f) * currBmp.height / gridRows).toInt().coerceIn(0, currBmp.height - 1)
                for (gx in 0 until gridCols) {
                    val px0 = ((gx + 0.5f) * prevBmp.width / gridCols).toInt().coerceIn(0, prevBmp.width - 1)
                    val px1 = ((gx + 0.5f) * currBmp.width / gridCols).toInt().coerceIn(0, currBmp.width - 1)
                    val c0 = prevBmp.getPixel(px0, py0)
                    val c1 = currBmp.getPixel(px1, py1)
                    val l0 = ((c0 shr 16 and 0xFF) * 77 + (c0 shr 8 and 0xFF) * 150 + (c0 and 0xFF) * 29) shr 8
                    val l1 = ((c1 shr 16 and 0xFF) * 77 + (c1 shr 8 and 0xFF) * 150 + (c1 and 0xFF) * 29) shr 8
                    if (abs(l0 - l1) >= 14) movingCells++
                }
            }
            return movingCells.toFloat() / totalCells.toFloat()
        }

        /**
         * When an IME window emits accessibility events, event.packageName is the IME package
         * (e.g. com.tencent.wetype, com.sohu.inputmethod.sogou) rather than the underlying app.
         * If the only visible non-dialog application window is a single primary WeChat window
         * (no clone marker, no multi-window overlay), that IME event belongs to a keyboard
         * overlay on top of that WeChat window rather than a foreground app switch.
         */
        internal fun resolvePrimaryWeChatWindowForImeEvent(
            imeEventPkg: String,
            activeImePkgs: Set<String>,
            visibleMetas: List<VisibleWindowMeta>,
        ): VisibleWindowMeta? {
            val cleanImePkg = imeEventPkg.trim()
            if (cleanImePkg.isEmpty() || cleanImePkg == WECHAT_PACKAGE ||
                cleanImePkg == OWN_PACKAGE || cleanImePkg == ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE
            ) {
                return null
            }
            if (cleanImePkg !in activeImePkgs) return null
            val nonDialogMetas = visibleMetas.filterNot { it.isDialog }
            if (nonDialogMetas.size != 1 || visibleMetas.size != 1) return null
            val w = nonDialogMetas.single()
            if (!WeChatInAppAccountDetector.isWeChatPackage(w.pkg)) return null
            if (w.osWindowUserMatchPrimary == false || w.isDialog) return null
            if (WeChatInAppAccountDetector.hasCloneTitleMarker(w.windowTitle) ||
                WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(w.windowTitle)
            ) {
                return null
            }
            return w
        }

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

        internal fun shouldIncludeNonAppSystemUiWindowForConsentInspection(
            hasPendingConsentSnapshot: Boolean,
            pkg: String,
            windowId: Int,
            windowTitle: String,
            isFocused: Boolean,
            isConfirmedProjectionWindow: Boolean,
            projectionControlsPresent: Boolean = false,
        ): Boolean {
            if (!hasPendingConsentSnapshot) return false
            if (pkg.trim() != "com.android.systemui") return false
            if (WeChatInAppAccountDetector.hasCloneTitleMarker(windowTitle)) return false
            if (WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(windowTitle = windowTitle)) return false
            if (windowId <= 0) return false
            return isConfirmedProjectionWindow ||
                (isFocused && WeChatInAppAccountDetector.isTrustedSystemProjectionConsentWindow(
                    pkg = pkg,
                    windowTitle = windowTitle,
                    projectionControlsPresent = projectionControlsPresent,
                ))
        }

        internal data class PassiveProbeObservationPlan(
            val useOverlayObservation: Boolean = false,
            val useDirectSuspendedWindowInput: Boolean = false,
            val pkg: String = "",
            val windowTitle: String = "",
            val windowId: Int = -1,
            val osWindowUserMatchPrimary: Boolean? = null,
        )

        internal fun extractActiveWeChatWindowMeta(metas: List<VisibleWindowMeta>): Pair<String, Int> {
            val cloneMeta = metas.firstOrNull {
                val isWx = WeChatInAppAccountDetector.isWeChatPackage(it.pkg)
                val unknown = !it.rootReadable || it.pkg.isBlank()
                (isWx || unknown) && WeChatInAppAccountDetector.hasCloneTitleMarker(it.windowTitle)
            }
            if (cloneMeta != null) {
                return cloneMeta.windowTitle to cloneMeta.windowId
            }
            val wechatMetas = metas.filter { WeChatInAppAccountDetector.isWeChatPackage(it.pkg) }
            val activeMeta = wechatMetas.firstOrNull { it.isActive || it.isFocused } ?: wechatMetas.firstOrNull()
            if (activeMeta != null) {
                return activeMeta.windowTitle to activeMeta.windowId
            }
            return "" to -1
        }

        internal fun buildPassiveProbeObservationPlan(
            visibleMetas: List<VisibleWindowMeta>,
            hasAppWindows: Boolean,
            hasActiveConsentSuspension: Boolean,
        ): PassiveProbeObservationPlan {
            val hasFocusedWeChat = visibleMetas.any {
                it.rootReadable && WeChatInAppAccountDetector.isWeChatPackage(it.pkg) && (it.isFocused || it.isActive)
            }
            val overlayMeta = visibleMetas.firstOrNull()?.takeIf {
                it.rootReadable && (it.pkg == OWN_PACKAGE || it.pkg == "com.android.systemui")
            } ?: if (!hasFocusedWeChat) {
                visibleMetas.firstOrNull {
                    it.rootReadable && (it.pkg == OWN_PACKAGE || it.pkg == "com.android.systemui") && (it.isFocused || it.isActive)
                } ?: visibleMetas.firstOrNull {
                    it.rootReadable && (it.pkg == OWN_PACKAGE || it.pkg == "com.android.systemui")
                }
            } else {
                null
            }
            if (hasActiveConsentSuspension && overlayMeta != null) {
                return PassiveProbeObservationPlan(
                    useOverlayObservation = true,
                    pkg = overlayMeta.pkg,
                    windowTitle = overlayMeta.windowTitle,
                    windowId = overlayMeta.windowId,
                    osWindowUserMatchPrimary = overlayMeta.osWindowUserMatchPrimary,
                )
            }
            if (hasActiveConsentSuspension && !hasAppWindows) {
                val chosen = visibleMetas.singleOrNull()
                    ?: visibleMetas.firstOrNull { it.isFocused || it.isActive }
                    ?: visibleMetas.firstOrNull()
                return PassiveProbeObservationPlan(
                    useDirectSuspendedWindowInput = true,
                    pkg = chosen?.pkg.orEmpty(),
                    windowTitle = chosen?.windowTitle.orEmpty(),
                    windowId = chosen?.windowId ?: -1,
                    osWindowUserMatchPrimary = chosen?.osWindowUserMatchPrimary,
                )
            }
            return PassiveProbeObservationPlan()
        }

        internal fun shouldSkipUnfocusedBridgeHandoffDirectProbe(
            plan: PassiveProbeObservationPlan,
            visibleMetas: List<VisibleWindowMeta>,
            isConfirmedOwnBridgeAwaitingSystemDialog: Boolean,
            expectedPrimaryWindowId: Int,
        ): Boolean {
            if (!plan.useDirectSuspendedWindowInput || !isConfirmedOwnBridgeAwaitingSystemDialog) return false
            if (expectedPrimaryWindowId <= 0 ||
                plan.pkg.isNotEmpty() ||
                plan.windowId != expectedPrimaryWindowId ||
                plan.osWindowUserMatchPrimary == false ||
                WeChatInAppAccountDetector.hasCloneTitleMarker(plan.windowTitle) ||
                WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(windowTitle = plan.windowTitle)
            ) {
                return false
            }
            val sole = visibleMetas.singleOrNull() ?: return false
            if (sole.rootReadable || sole.isDialog || sole.isFocused || sole.isActive) return false
            if (sole.windowId != expectedPrimaryWindowId || sole.pkg.isNotBlank()) return false
            if (sole.osWindowUserMatchPrimary == false ||
                WeChatInAppAccountDetector.hasCloneTitleMarker(sole.windowTitle) ||
                WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(windowTitle = sole.windowTitle)
            ) {
                return false
            }
            return true
        }

        internal fun shouldIncludeUnconfirmedNonAppOcclusionForConsentInspection(
            hasPendingConsentSnapshot: Boolean,
            pkg: String,
            isFocused: Boolean,
            isActive: Boolean,
        ): Boolean {
            if (!hasPendingConsentSnapshot) return false
            if (!isFocused && !isActive) return false
            if (pkg.trim() == OWN_PACKAGE && !isFocused) return false
            return true
        }

        internal fun combinePreResultWindowProbeSamples(
            metasBefore: List<VisibleWindowMeta>,
            fgPkg: String,
            fgTitle: String,
            fgWinId: Int,
            metasAfter: List<VisibleWindowMeta>? = null,
        ): OcrWindowPrecondition {
            val cleanFgPkg = fgPkg.trim()
            val hasLiveFg = cleanFgPkg.isNotBlank() || fgWinId > 0
            if (metasAfter != null && metasAfter != metasBefore) {
                val newerAbnormal = metasAfter.firstOrNull { it.pkg.trim() != "com.android.systemui" }
                    ?: metasAfter.firstOrNull()
                val effPkg = when {
                    metasAfter.isEmpty() && hasLiveFg -> cleanFgPkg
                    newerAbnormal != null && hasLiveFg && newerAbnormal.pkg.trim() == "com.android.systemui" -> cleanFgPkg
                    newerAbnormal != null -> newerAbnormal.pkg.trim()
                    else -> ""
                }
                val effWinId = when {
                    metasAfter.isEmpty() && hasLiveFg -> fgWinId
                    newerAbnormal != null && hasLiveFg && newerAbnormal.pkg.trim() == "com.android.systemui" && fgWinId > 0 -> fgWinId
                    newerAbnormal != null && newerAbnormal.windowId > 0 -> newerAbnormal.windowId
                    else -> fgWinId
                }
                val effTitle = newerAbnormal?.windowTitle?.ifBlank { fgTitle } ?: fgTitle
                return OcrWindowPrecondition(
                    ok = false,
                    pkg = effPkg,
                    windowTitle = effTitle,
                    windowId = effWinId,
                    visibleWindows = metasAfter,
                    errorCode = "WINDOW_CHANGED_DURING_PROBE",
                    observedActivity = "",
                    osWindowUserMatchPrimary = newerAbnormal?.osWindowUserMatchPrimary,
                    conflictingEvidence = true,
                )
            }

            val metas = metasAfter ?: metasBefore
            if (metas.isEmpty()) {
                if (hasLiveFg) {
                    return OcrWindowPrecondition(
                        ok = false,
                        pkg = cleanFgPkg,
                        windowTitle = fgTitle,
                        windowId = fgWinId,
                        visibleWindows = emptyList(),
                        errorCode = "CONFLICTING_WINDOW_EVIDENCE",
                        observedActivity = "",
                        conflictingEvidence = true,
                    )
                }
                return OcrWindowPrecondition(
                    ok = false,
                    visibleWindows = emptyList(),
                    observedActivity = "",
                )
            }

            if (metas.size > 1) {
                val abnormal = metas.firstOrNull { it.pkg.trim() != "com.android.systemui" } ?: metas.first()
                val readableNonSysInMetas = metas.any {
                    it.rootReadable &&
                        it.pkg.trim().isNotBlank() &&
                        it.pkg.trim() != "com.android.systemui" &&
                        it.pkg.trim() != OWN_PACKAGE
                }
                val fgMissingForReadableApp = readableNonSysInMetas && !hasLiveFg
                val fgNotMatched = hasLiveFg && metas.none {
                    it.pkg.trim() == cleanFgPkg && (fgWinId <= 0 || it.windowId == fgWinId)
                }
                val fgDisagrees = fgMissingForReadableApp || fgNotMatched
                val focusedWins = metas.filter { it.isFocused }
                val soleFocused = focusedWins.singleOrNull()
                val effPkg = when {
                    fgNotMatched -> cleanFgPkg
                    !fgDisagrees && soleFocused != null -> soleFocused.pkg.trim()
                    hasLiveFg && abnormal.pkg.trim() == "com.android.systemui" -> cleanFgPkg
                    else -> abnormal.pkg.trim()
                }
                val effWinId = when {
                    fgNotMatched && fgWinId > 0 -> fgWinId
                    !fgDisagrees && soleFocused != null && soleFocused.windowId > 0 -> soleFocused.windowId
                    hasLiveFg && fgWinId > 0 && abnormal.pkg.trim() == "com.android.systemui" -> fgWinId
                    else -> abnormal.windowId
                }
                val effTitle = when {
                    fgDisagrees && hasLiveFg && fgTitle.isNotBlank() -> fgTitle
                    !fgDisagrees && soleFocused != null -> soleFocused.windowTitle
                    else -> abnormal.windowTitle
                }
                val errCode = when {
                    fgDisagrees -> "CONFLICTING_WINDOW_EVIDENCE"
                    focusedWins.size > 1 -> "MULTIPLE_FOCUSED_WINDOWS"
                    else -> ""
                }
                return OcrWindowPrecondition(
                    ok = false,
                    pkg = effPkg,
                    windowTitle = effTitle,
                    windowId = effWinId,
                    visibleWindows = metas,
                    errorCode = errCode,
                    observedActivity = "",
                    osWindowUserMatchPrimary = if (!fgDisagrees && soleFocused != null) {
                        soleFocused.osWindowUserMatchPrimary
                    } else {
                        abnormal.osWindowUserMatchPrimary
                    },
                    conflictingEvidence = fgDisagrees,
                )
            }

            val single = metas.single()
            val singlePkg = single.pkg.trim()
            if (singlePkg == "com.android.systemui" || singlePkg == OWN_PACKAGE) {
                if (hasLiveFg) {
                    // Newer live non-system/non-own foreground window seen on second read must NEVER be masked by first read.
                    return OcrWindowPrecondition(
                        ok = false,
                        pkg = cleanFgPkg,
                        windowTitle = fgTitle,
                        windowId = fgWinId,
                        visibleWindows = metas,
                        errorCode = "CONFLICTING_WINDOW_EVIDENCE",
                        observedActivity = "",
                        conflictingEvidence = true,
                    )
                }
                return OcrWindowPrecondition(
                    ok = single.rootReadable,
                    pkg = singlePkg,
                    windowTitle = single.windowTitle,
                    windowId = single.windowId,
                    visibleWindows = metas,
                    observedActivity = "",
                    osWindowUserMatchPrimary = single.osWindowUserMatchPrimary,
                )
            }

            val fgConflicts = (!hasLiveFg && single.rootReadable) ||
                (hasLiveFg && (cleanFgPkg != singlePkg ||
                    (fgWinId > 0 && single.windowId > 0 && fgWinId != single.windowId) ||
                    !single.rootReadable))
            if (fgConflicts) {
                return OcrWindowPrecondition(
                    ok = false,
                    pkg = if (cleanFgPkg.isNotBlank()) cleanFgPkg else singlePkg,
                    windowTitle = fgTitle.ifBlank { single.windowTitle },
                    windowId = if (fgWinId > 0) fgWinId else single.windowId,
                    visibleWindows = metas,
                    errorCode = "CONFLICTING_WINDOW_EVIDENCE",
                    observedActivity = "",
                    conflictingEvidence = true,
                )
            }
            return OcrWindowPrecondition(
                ok = single.rootReadable,
                pkg = singlePkg.ifBlank { cleanFgPkg },
                windowTitle = single.windowTitle.ifBlank { fgTitle },
                windowId = if (single.windowId > 0) single.windowId else fgWinId,
                visibleWindows = metas,
                observedActivity = "",
                osWindowUserMatchPrimary = single.osWindowUserMatchPrimary,
            )
        }

        /**
         * Returns true ONLY for benign, unfocused/inactive system chrome (Android 15/16 edge-to-edge
         * StatusBar / NavigationBar) or TouchLink's own small floating status ball that naturally
         * overlaps full-screen TYPE_APPLICATION windows.
         *
         * Strictly returns false for focused/active windows, PiP, Accessibility overlays,
         * split-screen dividers, third-party overlays, permission/security dialogs, tall SystemUI
         * shades (>12% screen height), centered unknown windows, or large own-package overlays.
         */
        /**
         * Strictly resolves a [nodeId] against an explicit [snapshotId] when provided.
         * Never silently falls back to [latestSnapshot] when an explicit [snapshotId] has
         * been evicted or superseded (preventing cross-screen node_id collisions).
         */
        internal fun resolveSnapshotNodeTarget(
            nodeId: Int,
            snapshotId: String?,
            snapshotLookup: (String) -> UiTreeSnapshot?,
            latestSnapshot: UiTreeSnapshot?,
        ): Triple<UiNodeSummary?, Boolean, String?> {
            val explicitId = snapshotId?.trim()?.takeIf { it.isNotEmpty() }
            val snap = if (explicitId != null) {
                snapshotLookup(explicitId) ?: latestSnapshot?.takeIf { it.snapshotId == explicitId }
            } else {
                latestSnapshot
            }
            if (explicitId != null && snap == null) {
                return Triple(
                    null,
                    false,
                    "Snapshot '$explicitId' expired or superseded (latest='${latestSnapshot?.snapshotId ?: "none"}')",
                )
            }
            val summary = snap?.nodes?.firstOrNull { it.id == nodeId }
            if (summary == null) {
                return Triple(
                    null,
                    false,
                    "Node #$nodeId not found in snapshot '${snap?.snapshotId ?: explicitId ?: "none"}'",
                )
            }
            return Triple(summary, snap.preserveFullText, null)
        }

        internal fun isBenignNonOccludingSystemWindow(
            windowType: Int,
            isFocused: Boolean,
            isActive: Boolean,
            isPip: Boolean,
            rootPkg: String,
            otherLeft: Int,
            otherTop: Int,
            otherRight: Int,
            otherBottom: Int,
            appLeft: Int,
            appTop: Int,
            appRight: Int,
            appBottom: Int,
        ): Boolean {
            if (windowType != AccessibilityWindowInfo.TYPE_SYSTEM) return false
            if (isFocused || isActive || isPip) return false
            val appW = appRight - appLeft
            val appH = appBottom - appTop
            val otherW = otherRight - otherLeft
            val otherH = otherBottom - otherTop
            if (appW <= 0 || appH <= 0 || otherW <= 0 || otherH <= 0) return false

            val appArea = appW.toLong() * appH.toLong()
            val otherArea = otherW.toLong() * otherH.toLong()

            val edgeBall = otherArea * 50L <= appArea && otherW <= 240 && otherH <= 240 &&
                kotlin.math.abs(otherW - otherH) <= 16 &&
                (otherLeft <= appLeft + 48 || otherRight >= appRight - 48)
            if (rootPkg == OWN_PACKAGE) return edgeBall

            if (rootPkg == "com.android.systemui" || rootPkg.isEmpty()) {
                val maxBarHeight = (appH * 8) / 100
                val isWideBar = otherW * 100 >= appW * 85
                val isTopStatusBar = otherTop <= appTop + 8 && otherH <= maxBarHeight && isWideBar
                val isBottomNavBar = otherBottom >= appBottom - 8 && otherH <= maxBarHeight && isWideBar
                if (isTopStatusBar || isBottomNavBar) return true

                if (rootPkg.isEmpty()) {
                    if (edgeBall) return true
                }
            }
            return false
        }

        internal fun dispatchOwnPackageWindowStateChanged(
            cls: String,
            windowId: Int,
            nowMs: Long = WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS,
            visibleMetasProvider: () -> List<VisibleWindowMeta>,
            onScopedLeftForeground: (activity: String) -> Unit = {},
        ) {
            val isOwnMainOrActivity = cls.endsWith("MainActivity") ||
                (cls.startsWith("$OWN_PACKAGE.") &&
                    cls != WeChatInAppAccountDetector.ONE_SHOT_OCR_CONSENT_ACTIVITY &&
                    !cls.contains("Floating", ignoreCase = true) &&
                    !cls.contains("Overlay", ignoreCase = true))
            val hasSingleShotConsent = WeChatIsolationController.engine.hasActiveOcrConsentSuspension(nowMs)
            val hasScopedActive = WeChatIsolationController.hasActiveScopedCaptureOrContinuity()
            if (hasSingleShotConsent) {
                val visibleMetas = visibleMetasProvider()
                if (cls == WeChatInAppAccountDetector.ONE_SHOT_OCR_CONSENT_ACTIVITY) {
                    if (windowId > 0) {
                        WeChatIsolationController.engine.noteOcrConsentActivityWindowIfUnregistered(windowId, nowMs)
                    }
                    WeChatIsolationController.engine.onForegroundOrWindowChanged(
                        pkg = OWN_PACKAGE,
                        activity = cls,
                        windowId = windowId,
                        nowMs = nowMs,
                        visibleWindows = visibleMetas,
                    )
                } else if (isOwnMainOrActivity) {
                    if (hasScopedActive &&
                        visibleMetas.none { it.rootReadable && WeChatInAppAccountDetector.isWeChatPackage(it.pkg) }
                    ) {
                        WeChatIsolationController.onConfirmedForegroundLeftWeChat(
                            pkg = OWN_PACKAGE,
                            activity = cls,
                            reasonCode = "NOT_IN_WECHAT",
                        )
                    }
                    WeChatIsolationController.engine.onForegroundOrWindowChanged(
                        pkg = OWN_PACKAGE,
                        activity = cls,
                        windowId = windowId,
                        nowMs = nowMs,
                        visibleWindows = visibleMetas,
                    )
                }
                return
            }
            if (!isOwnMainOrActivity) {
                return
            }
            if (!hasScopedActive) {
                val visibleMetas = visibleMetasProvider()
                if (visibleMetas.none { it.rootReadable && it.pkg.isNotBlank() && it.pkg != OWN_PACKAGE }) {
                    onScopedLeftForeground(cls)
                }
                return
            }
            val visibleMetas = visibleMetasProvider()
            val cloneOrChooserMeta = visibleMetas.firstOrNull {
                it.osWindowUserMatchPrimary == false ||
                    WeChatInAppAccountDetector.hasCloneTitleMarker(it.windowTitle)
            }
            if (cloneOrChooserMeta != null) {
                WeChatIsolationController.onConfirmedForegroundLeftWeChat(
                    pkg = cloneOrChooserMeta.pkg,
                    activity = cls,
                    reasonCode = "CLONE_WINDOW_FORBIDDEN",
                    reasonZh = "检测到分身微信窗口，已中止连续核验",
                )
                return
            }
            if (visibleMetas.none { it.rootReadable && WeChatInAppAccountDetector.isWeChatPackage(it.pkg) }) {
                val interrupted = WeChatIsolationController.onConfirmedForegroundLeftWeChat(
                    pkg = OWN_PACKAGE,
                    activity = cls,
                    reasonCode = "NOT_IN_WECHAT",
                )
                if (interrupted) {
                    onScopedLeftForeground(cls)
                }
            }
        }

        internal fun shouldRecoverStaleEmptyRoot(
            singleWindowPkg: String,
            primaryRootPkg: String,
            primaryRootChildCount: Int,
            singleWindowId: Int,
            primaryRootWindowId: Int,
            activeRootPkg: String,
            activeRootWindowId: Int,
            activeRootChildCount: Int,
            activeRootRefreshed: Boolean,
            isFocusedOrActive: Boolean,
            visibleWindowCount: Int,
            appWindowCount: Int,
            hasCloneOrUncertainIdentity: Boolean = false,
            isOccluded: Boolean = false,
        ): Boolean {
            if (!WeChatInAppAccountDetector.isWeChatPackage(singleWindowPkg)) return false
            if (visibleWindowCount != 1 || appWindowCount != 1) return false
            if (hasCloneOrUncertainIdentity || isOccluded || !isFocusedOrActive) return false
            if (primaryRootChildCount > 0 || activeRootChildCount <= 0 || !activeRootRefreshed) return false
            if (singleWindowId <= 0 || primaryRootWindowId <= 0 || activeRootWindowId <= 0) return false
            if (singleWindowId != primaryRootWindowId || primaryRootWindowId != activeRootWindowId) return false
            if (primaryRootPkg != singleWindowPkg || activeRootPkg != singleWindowPkg) return false
            return true
        }

        internal fun matchesSummaryValues(
            summary: UiNodeSummary,
            cls: String,
            rawText: String,
            rawDesc: String,
            boundsNorm: IntArray,
            preserveFullText: Boolean,
        ): Boolean {
            if (summary.bounds.size != 4 || boundsNorm.size != 4) return false
            val boundsClose = abs(boundsNorm[0] - summary.bounds[0]) <= 10 &&
                abs(boundsNorm[1] - summary.bounds[1]) <= 10 &&
                abs(boundsNorm[2] - summary.bounds[2]) <= 10 &&
                abs(boundsNorm[3] - summary.bounds[3]) <= 10
            if (!boundsClose) return false
            if (summary.cls.isNotEmpty() && cls != summary.cls) return false
            if (summary.text.isNotEmpty() && summary.text != "***") {
                val expectedText = UiTreeExtractor.boundNodeText(
                    rawText = rawText,
                    isPassword = false,
                    maskPasswords = false,
                    preserveFullText = preserveFullText,
                )
                if (expectedText != summary.text) return false
            }
            if (summary.desc.isNotEmpty()) {
                val expectedDesc = UiTreeExtractor.boundNodeDesc(
                    rawDesc = rawDesc,
                    preserveFullText = preserveFullText,
                )
                if (expectedDesc != summary.desc) return false
            }
            return true
        }

        internal fun isAllowedUnreadListActivity(activity: String): Boolean {
            val clean = activity.trim()
            if (clean.isEmpty()) return false
            if (WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(clean, emptyList())) return false
            return clean.substringAfterLast('.') == "LauncherUI"
        }

        private fun hasValidBindingAndEpochConsistency(
            epoch: UnreadReconcileBindingEpoch,
            binding: WeChatBindingSnapshot,
            observedWechatId: String,
        ): Boolean {
            val epSub = epoch.subscriptionId.trim()
            val epDev = epoch.deviceId.trim()
            val epWx = epoch.primaryWechatId.trim()
            val epVer = epoch.bindingVersion
            if (epSub.isEmpty() || epDev.isEmpty() || epVer <= 0 || epWx.isEmpty()) return false
            if (!binding.managedProfileActive) return false
            if (binding.cleanSubscriptionId != epSub) return false
            if (binding.validBindingVersion != epVer) return false
            if (observedWechatId.trim() != epWx) return false
            return true
        }

        internal fun <T> evaluateUnreadReconcilePreRereadEligibility(
            purpose: String,
            includeTree: Boolean,
            includeScreenshot: Boolean,
            expectedBindingEpoch: UnreadReconcileBindingEpoch?,
            pass1: UnreadReconcileWindowSnapshot<T>,
            apiLevel: Int = Build.VERSION.SDK_INT,
        ): UnreadCacheRereadSkipReason {
            if (purpose.trim() != OBSERVE_PURPOSE_UNREAD_RECONCILE) {
                return UnreadCacheRereadSkipReason.NOT_UNREAD_RECONCILE
            }
            if (!includeTree) return UnreadCacheRereadSkipReason.INCLUDE_TREE_FALSE
            if (includeScreenshot) return UnreadCacheRereadSkipReason.SCREENSHOT_NOT_ALLOWED
            if (!pass1.screenUnlocked) return UnreadCacheRereadSkipReason.SCREEN_LOCKED
            if (pass1.consentOrContinuityActive) return UnreadCacheRereadSkipReason.CONSENT_OR_CONTINUITY_ACTIVE
            if (expectedBindingEpoch == null || expectedBindingEpoch != pass1.bindingEpoch) {
                return UnreadCacheRereadSkipReason.BINDING_EPOCH_MISMATCH
            }
            if (pass1.visibleWindowCount != 1 || pass1.appWindowCount != 1 || pass1.rootNonNullCount != 1) {
                return UnreadCacheRereadSkipReason.NO_SINGLE_WINDOW
            }
            if (pass1.windowId <= 0 || pass1.entryWindowId != pass1.windowId || pass1.rootWindowId != pass1.windowId) {
                return UnreadCacheRereadSkipReason.INVALID_WINDOW_ID
            }
            if (pass1.pkg != WECHAT_PACKAGE || pass1.entryPkg != WECHAT_PACKAGE || pass1.rootPkg != WECHAT_PACKAGE) {
                return UnreadCacheRereadSkipReason.NOT_PRIMARY_PACKAGE
            }
            if (!pass1.isFocused || !pass1.isActive) {
                return UnreadCacheRereadSkipReason.NOT_FOCUSED_OR_ACTIVE
            }
            if (!pass1.rootReadable) return UnreadCacheRereadSkipReason.ROOT_UNREADABLE
            if (pass1.osWindowUserMatchPrimary == false ||
                WeChatInAppAccountDetector.hasCloneTitleMarker(pass1.windowTitle) ||
                WeChatInAppAccountDetector.hasCloneTitleMarker(pass1.entryTitle)
            ) {
                return UnreadCacheRereadSkipReason.CLONE_OR_UNVERIFIED_IDENTITY
            }
            if (pass1.usedActiveRootFallback || pass1.abnormalImeBounds) {
                return UnreadCacheRereadSkipReason.OCCLUDED_OR_FALLBACK
            }
            if (!isAllowedUnreadListActivity(pass1.activity)) {
                return UnreadCacheRereadSkipReason.WRONG_SCREEN_ACTIVITY
            }
            val zeroChildStaleRoot = pass1.rootZeroChildCount == 1 && pass1.snapshot.nodes.isEmpty()
            val staleZeroRootUnclassified = zeroChildStaleRoot &&
                pass1.osWindowUserMatchPrimary == true &&
                pass1.guardDecision.source == WeChatWindowSource.UNKNOWN &&
                pass1.guardDecision.errorCode in setOf("WECHAT_SOURCE_UNKNOWN", "WECHAT_PRIMARY_UNVERIFIED")
            val pass1AlreadyPrimary = pass1.guardDecision.allowed &&
                pass1.guardDecision.source == WeChatWindowSource.PRIMARY_VERIFIED &&
                pass1.guardDecision.inAppAccountVerified &&
                pass1.guardDecision.observedWechatId.isNotBlank()
            if (!pass1AlreadyPrimary && !staleZeroRootUnclassified) {
                return UnreadCacheRereadSkipReason.GUARD_NOT_PRIMARY_VERIFIED
            }
            val bindingCheckWxId = pass1.guardDecision.observedWechatId.trim().ifBlank {
                pass1.bindingEpoch.primaryWechatId.trim()
            }
            if (pass1AlreadyPrimary) {
                if (!hasValidBindingAndEpochConsistency(
                        epoch = pass1.bindingEpoch,
                        binding = pass1.bindingSnapshot,
                        observedWechatId = pass1.guardDecision.observedWechatId,
                    )
                ) {
                    return UnreadCacheRereadSkipReason.BINDING_INVALID
                }
            } else {
                val epSub = pass1.bindingEpoch.subscriptionId.trim()
                val epDev = pass1.bindingEpoch.deviceId.trim()
                val epVer = pass1.bindingEpoch.bindingVersion
                if (epSub.isEmpty() || epDev.isEmpty() || epVer <= 0 || bindingCheckWxId.isEmpty() ||
                    !pass1.bindingSnapshot.managedProfileActive ||
                    pass1.bindingSnapshot.cleanSubscriptionId != epSub ||
                    pass1.bindingSnapshot.validBindingVersion != epVer
                ) {
                    return UnreadCacheRereadSkipReason.BINDING_INVALID
                }
            }
            // Check non-empty first read after full security/binding/window guards on all Android API levels.
            if (pass1.rootZeroChildCount != 1 || pass1.rootToken == null || pass1.snapshot.nodes.isNotEmpty()) {
                return UnreadCacheRereadSkipReason.NOT_ZERO_CHILD
            }
            if (apiLevel < Build.VERSION_CODES.TIRAMISU) {
                return UnreadCacheRereadSkipReason.API_BELOW_33
            }
            return UnreadCacheRereadSkipReason.NONE
        }

        internal fun <T> evaluateUnreadReconcilePostRereadAdoption(
            pass1: UnreadReconcileWindowSnapshot<T>,
            pass2: UnreadReconcileWindowSnapshot<T>,
        ): UnreadCacheRereadOutcome {
            val pass1ExpectedWxId = pass1.guardDecision.observedWechatId.trim()
                .ifBlank { pass1.bindingEpoch.primaryWechatId.trim() }
            if (pass2.consentOrContinuityActive ||
                !pass2.screenUnlocked ||
                !pass2.guardDecision.allowed ||
                pass2.guardDecision.source != WeChatWindowSource.PRIMARY_VERIFIED ||
                !pass2.guardDecision.inAppAccountVerified ||
                pass2.guardDecision.observedWechatId.isBlank() ||
                pass1ExpectedWxId.isBlank() ||
                pass2.guardDecision.observedWechatId != pass1ExpectedWxId
            ) {
                return UnreadCacheRereadOutcome.REJECTED_IDENTITY_OR_GUARD
            }
            if (pass2.bindingEpoch != pass1.bindingEpoch ||
                pass2.bindingSnapshot != pass1.bindingSnapshot ||
                !hasValidBindingAndEpochConsistency(
                    epoch = pass2.bindingEpoch,
                    binding = pass2.bindingSnapshot,
                    observedWechatId = pass2.guardDecision.observedWechatId,
                )
            ) {
                return UnreadCacheRereadOutcome.REJECTED_EPOCH_CHANGED
            }
            if (pass2.visibleWindowCount != 1 ||
                pass2.appWindowCount != 1 ||
                pass2.usedActiveRootFallback ||
                pass2.abnormalImeBounds ||
                pass2.osWindowUserMatchPrimary == false ||
                WeChatInAppAccountDetector.hasCloneTitleMarker(pass2.windowTitle) ||
                WeChatInAppAccountDetector.hasCloneTitleMarker(pass2.entryTitle)
            ) {
                return UnreadCacheRereadOutcome.REJECTED_OCCLUDED_OR_CLONE
            }
            if (pass2.windowId <= 0 ||
                pass2.windowId != pass1.windowId ||
                pass2.entryWindowId != pass1.windowId ||
                pass2.rootWindowId != pass1.windowId ||
                pass2.pkg != WECHAT_PACKAGE ||
                pass2.entryPkg != WECHAT_PACKAGE ||
                pass2.rootPkg != WECHAT_PACKAGE ||
                !isAllowedUnreadListActivity(pass2.activity)
            ) {
                return UnreadCacheRereadOutcome.REJECTED_WINDOW_CHANGED
            }
            if (!pass2.isFocused || !pass2.isActive) {
                return UnreadCacheRereadOutcome.REJECTED_NOT_FOCUSED
            }
            if (!pass2.rootReadable ||
                pass2.rootNonNullCount != 1 ||
                pass2.rootZeroChildCount > 0 ||
                pass2.snapshot.nodes.isEmpty()
            ) {
                return UnreadCacheRereadOutcome.REJECTED_STILL_EMPTY
            }
            return UnreadCacheRereadOutcome.ADOPTED
        }

        internal fun <T> shouldPersistUnreadReconcileSnapshotCache(
            flowRes: UnreadReconcileRereadFlowResult<T>,
        ): Boolean {
            val chosen = flowRes.selectedPass
            if (!chosen.guardDecision.allowed ||
                !chosen.screenUnlocked ||
                chosen.osWindowUserMatchPrimary == false ||
                WeChatInAppAccountDetector.hasCloneTitleMarker(chosen.windowTitle) ||
                WeChatInAppAccountDetector.hasCloneTitleMarker(chosen.entryTitle)
            ) {
                return false
            }
            return flowRes.adopted ||
                chosen.snapshot.nodes.isEmpty() ||
                (!flowRes.diag.attempted &&
                    flowRes.diag.outcome == UnreadCacheRereadOutcome.NOT_ATTEMPTED &&
                    flowRes.diag.skipReason != UnreadCacheRereadSkipReason.NONE &&
                    flowRes.diag.skipReason != UnreadCacheRereadSkipReason.INCLUDE_TREE_FALSE &&
                    flowRes.diag.skipReason != UnreadCacheRereadSkipReason.SECOND_REFRESH_UNAVAILABLE &&
                    chosen.snapshot.nodes.isNotEmpty())
        }

        private fun <T> safeEmptyFallbackSnapshot(pass: UnreadReconcileWindowSnapshot<T>): UnreadReconcileWindowSnapshot<T> {
            if (pass.snapshot.nodes.isEmpty()) return pass
            val stats = pass.snapshot.debugStats?.copy(extractedNodeCount = 0)
            return pass.copy(
                snapshot = pass.snapshot.copy(
                    nodes = emptyList(),
                    truncatedNodes = 0,
                    debugStats = stats,
                )
            )
        }

        internal fun <T> executeUnreadReconcileSubtreeRereadFlow(
            purpose: String,
            includeTree: Boolean,
            includeScreenshot: Boolean,
            expectedBindingEpoch: UnreadReconcileBindingEpoch?,
            pass1: UnreadReconcileWindowSnapshot<T>,
            apiLevel: Int = Build.VERSION.SDK_INT,
            secondNormalRefreshAndRecheck: (T) -> UnreadReconcileWindowSnapshot<T>? = { null },
            clearSubtreeOnce: (T) -> Boolean,
            recyclePass1: () -> Unit = {},
            recollectOnce: () -> UnreadReconcileWindowSnapshot<T>?,
            recyclePass2: () -> Unit = {},
        ): UnreadReconcileRereadFlowResult<T> {
            val isReconcile = purpose.trim() == OBSERVE_PURPOSE_UNREAD_RECONCILE
            val skipReason = evaluateUnreadReconcilePreRereadEligibility(
                purpose = purpose,
                includeTree = includeTree,
                includeScreenshot = includeScreenshot,
                expectedBindingEpoch = expectedBindingEpoch,
                pass1 = pass1,
                apiLevel = apiLevel,
            )
            // Only attempt 2nd normal refresh if every non-API pre-check already passed cleanly.
            val canTrySecondNormalRefresh = (skipReason == UnreadCacheRereadSkipReason.NONE ||
                skipReason == UnreadCacheRereadSkipReason.API_BELOW_33) &&
                pass1.rootRefreshedCount < 2 &&
                pass1.rootToken != null
            var basePass = pass1
            if (canTrySecondNormalRefresh) {
                val afterSecondRefresh = secondNormalRefreshAndRecheck(pass1.rootToken!!)
                if (afterSecondRefresh == null || afterSecondRefresh.rootRefreshedCount < 2) {
                    return UnreadReconcileRereadFlowResult(
                        selectedPass = safeEmptyFallbackSnapshot(pass1),
                        adopted = false,
                        diag = UnreadCacheRereadDiag(
                            purposeReconcile = isReconcile,
                            attempted = false,
                            skipReason = UnreadCacheRereadSkipReason.SECOND_REFRESH_UNAVAILABLE,
                            outcome = UnreadCacheRereadOutcome.NOT_ATTEMPTED,
                            preRefreshCount = afterSecondRefresh?.rootRefreshedCount ?: pass1.rootRefreshedCount,
                            preZeroChildCount = pass1.rootZeroChildCount,
                        ),
                    )
                }
                val secondCheckOutcome = evaluateUnreadReconcilePostRereadAdoption(pass1, afterSecondRefresh)
                if (secondCheckOutcome == UnreadCacheRereadOutcome.ADOPTED) {
                    return UnreadReconcileRereadFlowResult(
                        selectedPass = afterSecondRefresh,
                        adopted = true,
                        diag = UnreadCacheRereadDiag(
                            purposeReconcile = isReconcile,
                            attempted = false,
                            skipReason = UnreadCacheRereadSkipReason.NONE,
                            outcome = UnreadCacheRereadOutcome.SECOND_REFRESH_RECOVERED,
                            preRefreshCount = afterSecondRefresh.rootRefreshedCount,
                            preZeroChildCount = pass1.rootZeroChildCount,
                            adopted = true,
                            adoptedNodeCount = afterSecondRefresh.snapshot.nodes.size,
                        ),
                    )
                }
                // Still empty? Re-verify ALL pre-reread eligibility & match with pass1 BEFORE allowing clearCachedSubtree!
                if (secondCheckOutcome != UnreadCacheRereadOutcome.REJECTED_STILL_EMPTY ||
                    afterSecondRefresh.rootZeroChildCount != 1 ||
                    afterSecondRefresh.snapshot.nodes.isNotEmpty()
                ) {
                    val chosenErrPass = if (!afterSecondRefresh.guardDecision.allowed) {
                        safeEmptyFallbackSnapshot(afterSecondRefresh)
                    } else {
                        safeEmptyFallbackSnapshot(pass1)
                    }
                    val mappedSkip = when (secondCheckOutcome) {
                        UnreadCacheRereadOutcome.REJECTED_EPOCH_CHANGED -> UnreadCacheRereadSkipReason.BINDING_EPOCH_MISMATCH
                        UnreadCacheRereadOutcome.REJECTED_NOT_FOCUSED -> UnreadCacheRereadSkipReason.NOT_FOCUSED_OR_ACTIVE
                        UnreadCacheRereadOutcome.REJECTED_OCCLUDED_OR_CLONE -> UnreadCacheRereadSkipReason.OCCLUDED_OR_FALLBACK
                        UnreadCacheRereadOutcome.REJECTED_WINDOW_CHANGED -> UnreadCacheRereadSkipReason.NOT_PRIMARY_PACKAGE
                        else -> UnreadCacheRereadSkipReason.GUARD_NOT_PRIMARY_VERIFIED
                    }
                    return UnreadReconcileRereadFlowResult(
                        selectedPass = chosenErrPass,
                        adopted = false,
                        diag = UnreadCacheRereadDiag(
                            purposeReconcile = isReconcile,
                            attempted = false,
                            skipReason = mappedSkip,
                            outcome = secondCheckOutcome,
                            preRefreshCount = afterSecondRefresh.rootRefreshedCount,
                            preZeroChildCount = afterSecondRefresh.rootZeroChildCount,
                        ),
                    )
                }
                val secondPreSkip = evaluateUnreadReconcilePreRereadEligibility(
                    purpose = purpose,
                    includeTree = includeTree,
                    includeScreenshot = includeScreenshot,
                    expectedBindingEpoch = expectedBindingEpoch,
                    pass1 = afterSecondRefresh,
                    apiLevel = apiLevel,
                )
                if (secondPreSkip != UnreadCacheRereadSkipReason.NONE) {
                    return UnreadReconcileRereadFlowResult(
                        selectedPass = safeEmptyFallbackSnapshot(pass1),
                        adopted = false,
                        diag = UnreadCacheRereadDiag(
                            purposeReconcile = isReconcile,
                            attempted = false,
                            skipReason = secondPreSkip,
                            outcome = UnreadCacheRereadOutcome.NOT_ATTEMPTED,
                            preRefreshCount = afterSecondRefresh.rootRefreshedCount,
                            preZeroChildCount = afterSecondRefresh.rootZeroChildCount,
                        ),
                    )
                }
                basePass = afterSecondRefresh
            }

            if (skipReason != UnreadCacheRereadSkipReason.NONE) {
                // Separate reread eligibility from normal first-read delivery:
                // if no extra reread was attempted and the existing guard allowed an unlocked non-clone non-empty tree
                // (e.g. NON_WECHAT desktop/app, valid firstValid WeChat list, or allowed activeRoot fallback),
                // preserve the original first-read tree, diagnostics, and normal cache behavior.
                val preserveAllowedFirstRead = includeTree &&
                    skipReason != UnreadCacheRereadSkipReason.INCLUDE_TREE_FALSE &&
                    basePass.guardDecision.allowed &&
                    basePass.screenUnlocked &&
                    basePass.osWindowUserMatchPrimary != false &&
                    !WeChatInAppAccountDetector.hasCloneTitleMarker(basePass.windowTitle) &&
                    !WeChatInAppAccountDetector.hasCloneTitleMarker(basePass.entryTitle) &&
                    basePass.snapshot.nodes.isNotEmpty()
                return UnreadReconcileRereadFlowResult(
                    selectedPass = if (preserveAllowedFirstRead) basePass else safeEmptyFallbackSnapshot(basePass),
                    adopted = false,
                    diag = UnreadCacheRereadDiag(
                        purposeReconcile = isReconcile,
                        attempted = false,
                        skipReason = skipReason,
                        outcome = UnreadCacheRereadOutcome.NOT_ATTEMPTED,
                        preRefreshCount = basePass.rootRefreshedCount,
                        preZeroChildCount = basePass.rootZeroChildCount,
                    ),
                )
            }

            val targetRoot = basePass.rootToken
                ?: return UnreadReconcileRereadFlowResult(
                    selectedPass = safeEmptyFallbackSnapshot(basePass),
                    adopted = false,
                    diag = UnreadCacheRereadDiag(
                        purposeReconcile = isReconcile,
                        skipReason = UnreadCacheRereadSkipReason.NO_SINGLE_WINDOW,
                        preRefreshCount = basePass.rootRefreshedCount,
                        preZeroChildCount = basePass.rootZeroChildCount,
                    ),
                )

            val cleared = runCatching { clearSubtreeOnce(targetRoot) }.getOrDefault(false)
            if (!cleared) {
                return UnreadReconcileRereadFlowResult(
                    selectedPass = safeEmptyFallbackSnapshot(basePass),
                    adopted = false,
                    diag = UnreadCacheRereadDiag(
                        purposeReconcile = isReconcile,
                        attempted = true,
                        skipReason = UnreadCacheRereadSkipReason.CLEAR_SUBTREE_REJECTED,
                        outcome = UnreadCacheRereadOutcome.REJECTED_CLEAR_FAILED,
                        clearSubtreeCalls = 1,
                        clearSubtreeSucceeded = false,
                        rereadCalls = 0,
                        preRefreshCount = basePass.rootRefreshedCount,
                        preZeroChildCount = basePass.rootZeroChildCount,
                    ),
                )
            }

            recyclePass1()
            val pass2 = recollectOnce()
            if (pass2 == null) {
                return UnreadReconcileRereadFlowResult(
                    selectedPass = safeEmptyFallbackSnapshot(basePass),
                    adopted = false,
                    diag = UnreadCacheRereadDiag(
                        purposeReconcile = isReconcile,
                        attempted = true,
                        skipReason = UnreadCacheRereadSkipReason.NONE,
                        outcome = UnreadCacheRereadOutcome.REJECTED_STILL_EMPTY,
                        clearSubtreeCalls = 1,
                        clearSubtreeSucceeded = true,
                        rereadCalls = 1,
                        preRefreshCount = basePass.rootRefreshedCount,
                        preZeroChildCount = basePass.rootZeroChildCount,
                    ),
                )
            }

            val outcome = evaluateUnreadReconcilePostRereadAdoption(basePass, pass2)
            if (outcome == UnreadCacheRereadOutcome.ADOPTED) {
                return UnreadReconcileRereadFlowResult(
                    selectedPass = pass2,
                    adopted = true,
                    diag = UnreadCacheRereadDiag(
                        purposeReconcile = isReconcile,
                        attempted = true,
                        skipReason = UnreadCacheRereadSkipReason.NONE,
                        outcome = UnreadCacheRereadOutcome.ADOPTED,
                        clearSubtreeCalls = 1,
                        clearSubtreeSucceeded = true,
                        rereadCalls = 1,
                        preRefreshCount = basePass.rootRefreshedCount,
                        rereadRefreshCount = pass2.rootRefreshedCount,
                        preZeroChildCount = basePass.rootZeroChildCount,
                        rereadZeroChildCount = pass2.rootZeroChildCount,
                        adopted = true,
                        adoptedNodeCount = pass2.snapshot.nodes.size,
                    ),
                )
            }

            // If guard itself blocked on pass2 (e.g. clone/other app appeared), MUST honor pass2 blocked decision!
            val fallbackPass = if (!pass2.guardDecision.allowed) {
                safeEmptyFallbackSnapshot(pass2)
            } else {
                recyclePass2()
                safeEmptyFallbackSnapshot(basePass)
            }
            return UnreadReconcileRereadFlowResult(
                selectedPass = fallbackPass,
                adopted = false,
                diag = UnreadCacheRereadDiag(
                    purposeReconcile = isReconcile,
                    attempted = true,
                    skipReason = UnreadCacheRereadSkipReason.NONE,
                    outcome = outcome,
                    clearSubtreeCalls = 1,
                    clearSubtreeSucceeded = true,
                    rereadCalls = 1,
                    preRefreshCount = basePass.rootRefreshedCount,
                    rereadRefreshCount = pass2.rootRefreshedCount,
                    preZeroChildCount = basePass.rootZeroChildCount,
                    rereadZeroChildCount = pass2.rootZeroChildCount,
                    adopted = false,
                    adoptedNodeCount = 0,
                ),
            )
        }

        /**
         * Bridges an asynchronous single-window screenshot callback into a cancellable coroutine
         * using `CancellableContinuation.resume(value, onCancellation)`.
         *
         * If the coroutine is cancelled before the callback fires OR after `resume` is called while
         * the continuation is still queued on the dispatcher (before delivery to the caller),
         * `onCancellation` safely recycles any non-null crop resource strictly once.
         */
        internal suspend fun <R : Any> awaitSingleWindowCropsCapture(
            recycleResource: (R) -> Unit,
            requestCapture: (
                onOutcome: (Pair<WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason?, R?>) -> Unit,
            ) -> Unit,
        ): Pair<WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason?, R?> {
            return suspendCancellableCoroutine { cont ->
                val resumed = AtomicBoolean(false)
                val releasedLock = Any()
                val releasedResources = java.util.Collections.newSetFromMap(
                    java.util.IdentityHashMap<R, Boolean>(),
                )
                fun releaseResourceOnce(resource: R?) {
                    if (resource == null) return
                    val shouldRelease = synchronized(releasedLock) {
                        releasedResources.add(resource)
                    }
                    if (shouldRelease) {
                        runCatching { recycleResource(resource) }
                    }
                }
                val deliverOutcome: (Pair<WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason?, R?>) -> Unit =
                    { outcome ->
                        if (resumed.compareAndSet(false, true)) {
                            cont.resume(outcome) { _, undelivered, _ ->
                                releaseResourceOnce(undelivered.second)
                            }
                        } else {
                            releaseResourceOnce(outcome.second)
                        }
                    }
                try {
                    requestCapture(deliverOutcome)
                } catch (_: Throwable) {
                    deliverOutcome(
                        WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.SCREENSHOT_UNAVAILABLE to null,
                    )
                }
            }
        }
    }

    internal data class UnreadReconcileWindowSnapshot<T>(
        val rootToken: T?,
        val snapshot: UiTreeSnapshot,
        val guardDecision: GuardDecision,
        val pkg: String,
        val entryPkg: String,
        val rootPkg: String,
        val windowId: Int,
        val entryWindowId: Int,
        val rootWindowId: Int,
        val activity: String,
        val isFocused: Boolean,
        val isActive: Boolean,
        val rootReadable: Boolean,
        val osWindowUserMatchPrimary: Boolean?,
        val windowTitle: String,
        val entryTitle: String,
        val visibleWindowCount: Int,
        val appWindowCount: Int,
        val rootNonNullCount: Int,
        val rootRefreshedCount: Int,
        val rootZeroChildCount: Int,
        val usedActiveRootFallback: Boolean,
        val abnormalImeBounds: Boolean,
        val bindingEpoch: UnreadReconcileBindingEpoch,
        val bindingSnapshot: WeChatBindingSnapshot,
        val screenUnlocked: Boolean,
        val consentOrContinuityActive: Boolean,
    )

    internal data class UnreadReconcileRereadFlowResult<T>(
        val selectedPass: UnreadReconcileWindowSnapshot<T>,
        val adopted: Boolean,
        val diag: UnreadCacheRereadDiag,
    )

    @Volatile
    private var lastSnapshot: UiTreeSnapshot? = null

    private val snapshotCacheLock = Any()
    private val snapshotCache = LinkedHashMap<String, UiTreeSnapshot>(6, 0.75f, false)
    internal val eventTreeCache = EventDrivenTreeCache()

    private val eventBufferLock = Any()
    private val recentToasts = ArrayDeque<Pair<Long, String>>(10)
    private val recentActionEvents = ArrayDeque<Pair<Long, String>>(24)

    private val screenshotExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "touchlink-screenshot").apply { isDaemon = true }
    }

    private val windowScreenshotMutex = kotlinx.coroutines.sync.Mutex()

    @Volatile
    private var lastEventTimeMs: Long = 0L

    @Volatile
    private var lastContentEventTimeMs: Long = 0L

    @Volatile
    private var lastScreenshotTimeMs: Long = 0L

    @Volatile
    private var lastPassiveWeChatProbeMs: Long = 0L

    private fun isTopSearchEditableNode(node: AccessibilityNodeInfo?): Boolean {
        if (node == null || !node.isEditable) return false
        val (_, screenH) = getScreenSize()
        if (screenH <= 0) return false
        val r = Rect()
        node.getBoundsInScreen(r)
        val ny1 = (r.top.coerceIn(0, screenH) * 1000) / screenH
        return ny1 <= 220
    }

    private fun isTopSearchTriggerSummary(summary: UiNodeSummary): Boolean {
        if (summary.bounds.size != 4 || summary.bounds[1] > 240) return false
        val t = summary.text.trim()
        val d = summary.desc.trim()
        return t == "搜索" ||
            d == "搜索" ||
            t.equals("Search", ignoreCase = true) ||
            d.equals("Search", ignoreCase = true) ||
            d.contains("搜索") ||
            summary.res.contains("search", ignoreCase = true)
    }

    private fun isSelfTriggeredProgrammaticSearchEvent(
        event: AccessibilityEvent,
        now: Long,
        isTextChanged: Boolean,
    ): Boolean {
        if (!WeChatIsolationController.isPrepareFlowActive()) return false
        val decision = WeChatIsolationController.engine.checkScreenshotAllowed()
        val primaryVerified = decision.source == WeChatWindowSource.PRIMARY_VERIFIED
        if (!primaryVerified) return false
        val src = event.source ?: return false
        return try {
            val isTopSearch = isTopSearchEditableNode(src)
            if (!isTopSearch) {
                false
            } else {
                val curText = src.text?.toString()?.trim().orEmpty()
                val isShowingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && src.isShowingHintText
                WeChatIsolationController.programmaticSearchTracker.onSearchEvent(
                    prepareFlowActive = true,
                    primaryVerified = true,
                    isTopSearchEditable = true,
                    eventWindowId = event.windowId,
                    isTextChanged = isTextChanged,
                    currentText = curText,
                    isShowingHint = isShowingHint,
                    nowMs = now,
                )
            }
        } finally {
            @Suppress("DEPRECATION")
            runCatching { src.recycle() }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                val info = serviceInfo
                if (info != null && (info.flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR) == 0) {
                    info.flags = info.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                    setServiceInfo(info)
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            // Keep on-screen soft keyboard visible even when ESP32-S3 BLE HID keyboard is paired & connected!
            runCatching {
                softKeyboardController.showMode = SHOW_MODE_IGNORE_HARD_KEYBOARD
            }
        }
        instance = this
        _connected.value = true
        AgentRuntime.onAccessibilityConnectedChanged(true)
        AgentRuntime.log("A11Y", "无障碍服务已连接 (API ${Build.VERSION.SDK_INT})")
        eventListener?.invoke("A11Y_STATE_CHANGED", JSONObject().put("enabled", true))
    }

    private fun hasProjectionControlsInRoot(root: AccessibilityNodeInfo?, windowId: Int): Boolean = runCatching {
        if (root == null || windowId <= 0) return false
        if (root.packageName?.toString() != "com.android.systemui" || root.windowId != windowId) return false
        listOf(
            "screen_share_permission_dialog",
            "screen_share_mode_options",
            "screen_share_dialog_title",
            "media_projection_app_selector_content",
            "media_projection_recent_tasks_recycler",
            "media_projection_app_selector_icon",
            "media_projection_app_selector_title",
        ).any { id ->
            val matches = root.findAccessibilityNodeInfosByViewId("com.android.systemui:id/$id")
            val found = matches.any { it.windowId == windowId && it.packageName?.toString() == "com.android.systemui" }
            @Suppress("DEPRECATION")
            matches.forEach { it.recycle() }
            found
        }
    }.getOrDefault(false)

    // An OEM can expose the permission prompt as a plain Dialog with no title.
    // Only look for SystemUI's own share controls in that exact event window.
    // Never traverse the underlying app or read the dialog's labels.
    private fun hasProjectionControls(windowId: Int): Boolean = runCatching {
        if (windowId <= 0) return false
        val root = windows.firstOrNull {
            it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.id == windowId
        }?.root ?: return false
        try {
            hasProjectionControlsInRoot(root, windowId)
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }.getOrDefault(false)

    // Read and advanced on the service main thread. Never retain text from focus changes.
    internal var editorContextVersion: Long = 0
        private set
    internal var loginChangeEpoch: Long = 0
        private set
    internal var windowContextVersion: Long = 0
        private set

    @Volatile internal var selectionInputVersion: Long = 0
        private set

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (com.touchlink.android.BuildConfig.SB_OWNER_EVENTS) {
            com.touchlink.android.wechat.OwnerObserver.active?.event(this, event)
        }
        if (com.touchlink.android.wechat.PrimaryWeChatLaunch.interruptsSelection(event.eventType)) {
            selectionInputVersion++
        }
        if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) {
            com.touchlink.android.wechat.WeChatAttachmentSender.interrupt()
            return
        }
        val pkg = event.packageName?.toString().orEmpty()
        val now = System.currentTimeMillis()
        if (pkg == OWN_PACKAGE) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                dispatchOwnPackageWindowStateChanged(
                    cls = event.className?.toString().orEmpty(),
                    windowId = event.windowId,
                    visibleMetasProvider = { getVisibleAppWindowMetas() },
                    onScopedLeftForeground = { act ->
                        _currentPackage.value = pkg
                        _currentActivity.value = act
                        clearObservedWeChatActivityForLock()
                    },
                )
            }
            return
        }
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED, AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ->
                editorContextVersion++
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                editorContextVersion++
                windowContextVersion++
            }
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            lastEventTimeMs = now
            lastContentEventTimeMs = now
            val visibleMetas = getVisibleAppWindowMetas()
            val cloneOrChooserMeta = visibleMetas.firstOrNull {
                it.osWindowUserMatchPrimary == false ||
                    WeChatInAppAccountDetector.hasCloneTitleMarker(it.windowTitle)
            }
            if (cloneOrChooserMeta != null) {
                loginChangeEpoch++
                WeChatIsolationController.onConfirmedForegroundLeftWeChat(
                    pkg = cloneOrChooserMeta.pkg,
                    reasonCode = "CLONE_WINDOW_FORBIDDEN",
                    reasonZh = "检测到分身微信窗口，已中止连续核验",
                )
            } else if (WeChatIsolationController.hasActiveScopedCaptureOrContinuity() &&
                visibleMetas.isNotEmpty() &&
                visibleMetas.none {
                    WeChatInAppAccountDetector.isWeChatPackage(it.pkg) || !it.rootReadable || it.pkg.isBlank()
                }
            ) {
                val nonSystemFocused = visibleMetas.firstOrNull {
                    (it.isFocused || it.isActive) &&
                        it.rootReadable &&
                        it.pkg.isNotBlank() &&
                        it.pkg != ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE
                }
                if (nonSystemFocused != null) {
                    WeChatIsolationController.onConfirmedForegroundLeftWeChat(
                        pkg = nonSystemFocused.pkg,
                        reasonCode = "NOT_IN_WECHAT",
                    )
                }
            }
            val hasWeChatOrUnknown = visibleMetas.any {
                WeChatInAppAccountDetector.isWeChatPackage(it.pkg) ||
                    !it.rootReadable ||
                    it.pkg.isBlank() ||
                    WeChatInAppAccountDetector.hasCloneTitleMarker(it.windowTitle)
            }
            if (hasWeChatOrUnknown ||
                WeChatInAppAccountDetector.isWeChatPackage(pkg) ||
                WeChatIsolationController.hasActiveScopedCaptureOrContinuity() ||
                WeChatIsolationController.engine.checkScreenshotAllowed().source != WeChatWindowSource.NON_WECHAT
            ) {
                maybeRunPassiveWeChatProbe(System.currentTimeMillis(), force = true)
            }
            return
        }
        if (pkg.isBlank()) return
        lastContentEventTimeMs = now
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            -> eventTreeCache.markMutated()
        }

        recorderCallback?.let { cb ->
            val dm = resources.displayMetrics
            runCatching { cb.invoke(event, dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1)) }
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                EventTextCache.clear()
                lastEventTimeMs = now
                val cls = event.className?.toString().orEmpty()
                val visibleMetas = getVisibleAppWindowMetas()
                val imeHostWin = resolvePrimaryWeChatWindowForImeEvent(
                    imeEventPkg = pkg,
                    activeImePkgs = activeInputMethodWindowPkgs(),
                    visibleMetas = visibleMetas,
                )
                val popupHostWin = if (imeHostWin == null &&
                    pkg == WECHAT_PACKAGE &&
                    !WeChatIsolationController.engine.hasPendingOcrConsentSnapshotReadOnly() &&
                    !WeChatIsolationController.hasActiveScopedCaptureOrContinuity() &&
                    visibleMetas.size == 1
                ) {
                    visibleMetas.single().takeIf { m ->
                        m.pkg == WECHAT_PACKAGE &&
                            m.rootReadable &&
                            m.isFocused &&
                            !m.isDialog &&
                            !WeChatInAppAccountDetector.hasCloneTitleMarker(m.windowTitle) &&
                            event.windowId > 0 &&
                            event.windowId != m.windowId &&
                            (cls.contains("PopupWindow") || !cls.contains(".ui."))
                    }
                } else {
                    null
                }
                val normalizedHostWin = imeHostWin ?: popupHostWin
                val eventPkg = if (normalizedHostWin != null) {
                    if (imeHostWin != null && WeChatIsolationController.isPrepareFlowActive()) {
                        AgentRuntime.log("ISO", "IME 键盘浮层事件归一化到主微信窗口 (imePkg=$pkg -> host=${imeHostWin.pkg})")
                    }
                    normalizedHostWin.pkg
                } else {
                    pkg
                }
                val eventWinId = if (normalizedHostWin != null) normalizedHostWin.windowId else event.windowId
                val imeActivityKeep: String? = if (normalizedHostWin != null) {
                    val trackedAct = getObservedWeChatActivityForWindow(normalizedHostWin.windowId)
                    trackedAct.ifBlank {
                        val curAct = _currentActivity.value
                        if (curAct.startsWith("com.tencent.mm") || curAct.startsWith(".ui.")) curAct else ""
                    }
                } else {
                    null
                }
                val eventCls = imeActivityKeep ?: cls
                val hasWeChatVisible = WeChatInAppAccountDetector.isWeChatPackage(pkg) ||
                    visibleMetas.any {
                        WeChatInAppAccountDetector.isWeChatPackage(it.pkg) ||
                            ((!it.rootReadable || it.pkg.isBlank()) && WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(it.windowTitle))
                    }
                val nonWeChatWindowTitle = if (!hasWeChatVisible || pkg == ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE) {
                    event.text?.mapNotNull { it?.toString()?.trim() }?.filter { it.isNotEmpty() }?.joinToString(" ").orEmpty()
                } else {
                    ""
                }
                val fgDecision = WeChatIsolationController.engine.onForegroundOrWindowChanged(
                    pkg = eventPkg,
                    activity = eventCls,
                    windowId = eventWinId,
                    windowTitle = nonWeChatWindowTitle,
                    visibleWindows = visibleMetas,
                    projectionControlsPresent = pkg == "com.android.systemui" &&
                        WeChatIsolationController.engine.hasPendingOcrConsentSnapshotReadOnly() &&
                        hasProjectionControls(event.windowId),
                )
                val systemUiTitleForScoped = if (pkg == ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE) {
                    event.text?.mapNotNull { it?.toString()?.trim() }?.filter { it.isNotEmpty() }?.joinToString(" ").orEmpty()
                } else {
                    ""
                }
                val cloneOrChooserForScoped = fgDecision.source == WeChatWindowSource.CLONE_B ||
                    fgDecision.source == WeChatWindowSource.DUAL_APP_CHOOSER ||
                    visibleMetas.any {
                        it.osWindowUserMatchPrimary == false ||
                            WeChatInAppAccountDetector.hasCloneTitleMarker(it.windowTitle)
                    } ||
                    WeChatInAppAccountDetector.hasCloneTitleMarker(nonWeChatWindowTitle)
                // A switch away and back must invalidate an in-flight identity check.
                if (cloneOrChooserForScoped || (eventPkg == WECHAT_PACKAGE &&
                    WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(eventCls, emptyList()))
                ) loginChangeEpoch++
                WeChatIsolationController.onScopedConsentForegroundEvent(
                    pkg = eventPkg,
                    activity = eventCls,
                    windowTitle = systemUiTitleForScoped,
                    hasCloneOrChooser = cloneOrChooserForScoped,
                    eventUptimeMs = event.eventTime.takeIf { it > 0L },
                )
                val isTransientOverlayClass = cls.startsWith("android.widget.") ||
                    cls.startsWith("android.view.") ||
                    cls.startsWith("android.inputmethodservice.")
                if (cloneOrChooserForScoped) {
                    val riskCode = if (fgDecision.source == WeChatWindowSource.DUAL_APP_CHOOSER) {
                        "DUAL_APP_CHOOSER_ACTIVE"
                    } else {
                        "CLONE_WINDOW_FORBIDDEN"
                    }
                    WeChatIsolationController.onConfirmedForegroundLeftWeChat(
                        pkg = pkg,
                        activity = cls,
                        reasonCode = riskCode,
                        reasonZh = fgDecision.reasonZh.ifBlank { "检测到分身微信或双开选择器，已中止连续核验" },
                    )
                } else if (!hasWeChatVisible &&
                    pkg != ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE &&
                    !isTransientOverlayClass &&
                    visibleMetas.none { !it.rootReadable || it.pkg.isBlank() }
                ) {
                    WeChatIsolationController.onConfirmedForegroundLeftWeChat(
                        pkg = pkg,
                        activity = cls,
                        reasonCode = "NOT_IN_WECHAT",
                    )
                }
                val effectivePkg = if (!fgDecision.allowed && hasWeChatVisible) WECHAT_PACKAGE else eventPkg
                val pkgChanged = effectivePkg != _currentPackage.value
                _currentPackage.value = effectivePkg
                if (!fgDecision.allowed) {
                    _currentActivity.value = ""
                    clearObservationCaches()
                } else if (eventCls.isNotBlank() && !eventCls.startsWith("android.widget.") && !eventCls.startsWith("android.view.")) {
                    _currentActivity.value = eventCls
                }
                if (WeChatInAppAccountDetector.isWeChatPackage(eventPkg) &&
                    !cloneOrChooserForScoped &&
                    !WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(eventCls, emptyList())
                ) {
                    if (eventCls.isNotBlank() && !eventCls.startsWith("android.widget.") && !eventCls.startsWith("android.view.") && !eventCls.startsWith("androidx.")) {
                        observedWeChatActivity = eventCls
                        observedWeChatWindowId = eventWinId
                    }
                } else if (cloneOrChooserForScoped ||
                    (!WeChatInAppAccountDetector.isWeChatPackage(eventPkg) &&
                        pkg != ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE &&
                        pkg != OWN_PACKAGE)
                ) {
                    observedWeChatActivity = ""
                    observedWeChatWindowId = -1
                }
                if (pkgChanged) {
                    if (!hasWeChatVisible && fgDecision.allowed) {
                        recordActionEvent(now, "WINDOW_STATE:$effectivePkg")
                        eventListener?.invoke(
                            "FOREGROUND_CHANGED",
                            JSONObject().put("pkg", effectivePkg).put("class_name", cls)
                        )
                    } else if (WeChatInAppAccountDetector.isWeChatPackage(effectivePkg) && fgDecision.allowed) {
                        recordActionEvent(now, "WINDOW_STATE:$effectivePkg")
                        eventListener?.invoke(
                            "FOREGROUND_CHANGED",
                            JSONObject().put("pkg", effectivePkg).put("class_name", cls)
                        )
                    } else {
                        recordActionEvent(now, "WINDOW_STATE:wechat_isolated")
                    }
                }
                if (hasWeChatVisible) {
                    maybeRunPassiveWeChatProbe(System.currentTimeMillis(), force = true)
                } else {
                    WeChatIsolationController.onWeChatWindowEvaluated(
                        windowInput = WindowObservationInput(
                            pkg = effectivePkg,
                            activity = if (fgDecision.allowed) cls else "",
                            windowTitle = if (fgDecision.allowed) nonWeChatWindowTitle else "",
                            windowId = event.windowId,
                            visibleWindows = visibleMetas,
                            sampleGuardNowInsideLock = true,
                        ),
                        decision = fgDecision,
                        wsOnline = AgentRuntime.wsState.value == WsConnState.REGISTERED,
                        screenUnlocked = isDeviceInteractiveAndUnlocked(),
                    )
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                lastEventTimeMs = now
                if (WeChatInAppAccountDetector.isWeChatPackage(pkg) ||
                    WeChatIsolationController.engine.checkScreenshotAllowed().source != WeChatWindowSource.NON_WECHAT
                ) {
                    maybeRunPassiveWeChatProbe(System.currentTimeMillis(), force = false)
                }
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                lastEventTimeMs = now
                val visibleMetas = getVisibleAppWindowMetas()
                val hasWeChatOrClone = WeChatInAppAccountDetector.isWeChatPackage(pkg) ||
                    visibleMetas.any {
                        WeChatInAppAccountDetector.isWeChatPackage(it.pkg) ||
                            !it.rootReadable ||
                            it.pkg.isBlank() ||
                            WeChatInAppAccountDetector.hasCloneTitleMarker(it.windowTitle)
                    }
                val label = if (!hasWeChatOrClone && !event.isPassword && pkg != OWN_PACKAGE &&
                    pkg !in SafetyGate.PASSWORD_MANAGER_PACKAGES
                ) {
                    runCatching {
                        val src = event.source ?: return@runCatching ""
                        try {
                            if (src.isPassword || isPasswordInputType(src.inputType) || src.isEditable ||
                                src.packageName?.toString() != pkg ||
                                src.windowId != event.windowId
                            ) return@runCatching ""
                            val raw = event.text.firstOrNull()?.toString().orEmpty()
                            val safe = SafetyGate.maskSensitiveOtpText(raw).first.take(48)
                            val r = Rect()
                            src.getBoundsInScreen(r)
                            val (sw, sh) = getScreenSize()
                            if (r.width() > 0 && r.height() > 0 && sw > 0 && sh > 0) {
                                val bounds = intArrayOf(
                                    (r.left.coerceIn(0, sw) * 1000) / sw,
                                    (r.top.coerceIn(0, sh) * 1000) / sh,
                                    (r.right.coerceIn(0, sw) * 1000) / sw,
                                    (r.bottom.coerceIn(0, sh) * 1000) / sh,
                                )
                                EventTextCache.record(pkg, event.windowId, bounds, safe, now)
                            }
                            safe
                        } finally {
                            @Suppress("DEPRECATION")
                            src.recycle()
                        }
                    }.getOrDefault("")
                } else ""
                recordActionEvent(now, if (label.isNotEmpty()) "VIEW_CLICKED:${label.take(20)}" else "VIEW_CLICKED")
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                EventTextCache.clear()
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
                    WeChatIsolationController.onWeChatScroll(scrolledUp, windowId = event.windowId)
                    maybeRunPassiveWeChatProbe(System.currentTimeMillis(), force = false)
                }
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                lastEventTimeMs = now
                if (WeChatInAppAccountDetector.isWeChatPackage(pkg) &&
                    !isSelfTriggeredProgrammaticSearchEvent(event, now, isTextChanged = true)
                ) {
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
                    if (!editableFocus || !isSelfTriggeredProgrammaticSearchEvent(event, now, isTextChanged = false)) {
                        WeChatIsolationController.engine.onWeChatInputActivity(nowMs = now, isEditable = editableFocus)
                    }
                }
                recordActionEvent(now, "VIEW_FOCUSED")
            }
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                val cls = event.className?.toString().orEmpty()
                val visibleMetas = getVisibleAppWindowMetas()
                val wechatVisible = WeChatInAppAccountDetector.isWeChatPackage(pkg) ||
                    visibleMetas.any {
                        WeChatInAppAccountDetector.isWeChatPackage(it.pkg) ||
                            !it.rootReadable ||
                            it.pkg.isBlank() ||
                            WeChatInAppAccountDetector.hasCloneTitleMarker(it.windowTitle)
                    }
                if (wechatVisible) {
                    if (cls.contains("Toast", ignoreCase = true)) {
                        val toastSafe = visibleMetas.size <= 1 &&
                            WeChatIsolationController.engine.checkScreenshotAllowed().allowed &&
                            visibleMetas.none { WeChatInAppAccountDetector.hasCloneTitleMarker(it.windowTitle) }
                        if (toastSafe) {
                            val texts = event.text?.mapNotNull { it?.toString()?.trim() }?.filter { it.isNotEmpty() }.orEmpty()
                            if (texts.isNotEmpty()) {
                                val joined = texts.joinToString(" | ").take(160)
                                synchronized(eventBufferLock) {
                                    while (recentToasts.size >= 8) recentToasts.removeFirst()
                                    recentToasts.addLast(now to joined)
                                }
                                recordActionEvent(now, "TOAST:${SafetyGate.maskSensitiveOtpText(joined).first.take(40)}")
                            }
                        }
                    } else if (WeChatInAppAccountDetector.isWeChatPackage(pkg)) {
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
                        recordActionEvent(now, "TOAST:${SafetyGate.maskSensitiveOtpText(joined).first.take(40)}")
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
        EventTextCache.clear()
        WeChatIsolationController.onAccessibilityAuthorizationLost()
        AgentRuntime.log("A11Y", "无障碍服务被中断")
    }

    override fun onDestroy() {
        EventTextCache.clear()
        WeChatIsolationController.onAccessibilityAuthorizationLost()
        if (instance === this) {
            instance = null
        }
        _connected.value = false
        AgentRuntime.onAccessibilityConnectedChanged(false)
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

    @Volatile
    private var observedWeChatActivity: String = ""

    @Volatile
    private var observedWeChatWindowId: Int = -1

    fun clearObservedWeChatActivityForLock() {
        observedWeChatActivity = ""
        observedWeChatWindowId = -1
    }

    fun getObservedWeChatActivityForWindow(windowId: Int): String {
        val tracked = observedWeChatActivity
        val trackedWin = observedWeChatWindowId
        if (tracked.isBlank()) return ""
        if (windowId > 0 && trackedWin > 0 && trackedWin != windowId) return ""
        return tracked
    }

    data class OcrWindowPrecondition(
        val ok: Boolean,
        val pkg: String = "",
        val windowTitle: String = "",
        val windowId: Int = -1,
        val visibleWindows: List<VisibleWindowMeta> = emptyList(),
        val errorCode: String = "",
        val reasonZh: String = "",
        val observedActivity: String = "",
        val osWindowUserMatchPrimary: Boolean? = null,
        val conflictingEvidence: Boolean = false,
    )

    private data class WindowCollectDiag(
        val rawWindowCount: Int = 0,
        val rootNonNullCount: Int = 0,
        val rootRefreshedCount: Int = 0,
        val rootZeroChildCount: Int = 0,
        val usedActiveRootFallback: Boolean = false,
    )

    private data class CollectedWindows(
        val appWindows: List<WindowRootEntry>,
        val visibleMetas: List<VisibleWindowMeta>,
        val imeVisible: Boolean,
        val imeBoundsNorm: IntArray?,
        val diag: WindowCollectDiag = WindowCollectDiag(),
    )

    private fun collectInteractiveWindows(screenW: Int, screenH: Int): CollectedWindows =
        inspectWindowsInternal(screenW, screenH, retainRoots = true)

    fun getVisibleAppWindowMetas(): List<VisibleWindowMeta> {
        val (w, h) = getScreenSize()
        return inspectWindowsInternal(w, h, retainRoots = false).visibleMetas
    }

    /**
     * Read-only check for WeChat Form A empty shell root (`needClearNodeInfo` skip).
     * Never feeds `WeChatGuardEngine`, so probing here cannot clear existing PRIMARY_VERIFIED proof.
     */
    fun isPrimaryWeChatEmptyShellRootNow(): Boolean {
        if (!isDeviceInteractiveAndUnlocked()) return false
        val (w, h) = getScreenSize()
        val collected = collectInteractiveWindows(w, h)
        return try {
            if (collected.appWindows.size != 1 || collected.visibleMetas.size != 1) return false
            val meta = collected.visibleMetas.single()
            if (meta.pkg != WECHAT_PACKAGE || !meta.isFocused || !meta.rootReadable) return false
            if (meta.osWindowUserMatchPrimary == false ||
                WeChatInAppAccountDetector.hasCloneTitleMarker(meta.windowTitle)
            ) return false
            val root = collected.appWindows.single().root
            val vr = Rect()
            root.getBoundsInScreen(vr)
            root.childCount == 0 && vr.width() == 0 && vr.height() == 0
        } finally {
            for (win in collected.appWindows) {
                @Suppress("DEPRECATION")
                runCatching { win.root.recycle() }
            }
        }
    }

    /** Fresh local evidence only. Never update the reception guard, caches or screenshots. */
    internal fun readLoginWindow(): WindowObservationInput? {
        if (!isDeviceInteractiveAndUnlocked()) return null
        val (width, height) = getScreenSize()
        val collected = collectInteractiveWindows(width, height)
        try {
            val meta = collected.visibleMetas.singleOrNull() ?: return null
            val app = collected.appWindows.singleOrNull() ?: return null
            if (collected.diag.usedActiveRootFallback || collected.imeVisible ||
                !meta.isFocused || !meta.rootReadable || meta.isDialog || meta.pkg != WECHAT_PACKAGE ||
                meta.osWindowUserMatchPrimary == false || meta.windowId <= 0 || meta.windowId != app.windowId ||
                app.pkg != WECHAT_PACKAGE || app.root.windowId != meta.windowId ||
                WeChatInAppAccountDetector.hasCloneTitleMarker(meta.windowTitle) ||
                !app.root.refresh() || app.root.packageName?.toString() != WECHAT_PACKAGE
            ) return null
            val activity = getObservedWeChatActivityForWindow(meta.windowId)
            val snapshot = UiTreeExtractor.extractMultiWindow(
                windows = collected.appWindows, screenW = width, screenH = height,
                fallbackPkg = "", activity = activity, maxNodes = 180, preserveFullText = true,
            )
            if (snapshot.pkg != WECHAT_PACKAGE || !isDeviceInteractiveAndUnlocked() ||
                getVisibleAppWindowMetas().singleOrNull() != meta
            ) return null
            return WindowObservationInput(
                pkg = snapshot.pkg, activity = activity, windowId = meta.windowId,
                visibleWindows = collected.visibleMetas, nodes = snapshot.nodes,
            )
        } finally {
            for (entry in collected.appWindows) {
                @Suppress("DEPRECATION")
                runCatching { entry.root.recycle() }
            }
        }
    }

    internal fun activeInputMethodWindowPkgs(): Set<String> {
        val winList = runCatching { windows }.getOrNull().orEmpty()
        val out = HashSet<String>()
        for (w in winList) {
            if (w.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            val r = runCatching { w.root }.getOrNull()
            var p = r?.packageName?.toString()?.trim().orEmpty()
            @Suppress("DEPRECATION")
            runCatching { r?.recycle() }
            if (p.isEmpty()) {
                // Fallback: match common IME package prefix via window title or visible bounds presence
                val t = w.title?.toString()?.trim().orEmpty()
                if (t.contains("InputMethod", ignoreCase = true) || t.contains("输入法")) {
                    p = "__ime_window__"
                }
            }
            if (p.isNotEmpty()) out.add(p)
        }
        // Also check default_input_method setting as a corroborating system IME package id
        val defaultIme = runCatching {
            android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD)
                ?.substringBefore('/')
                ?.trim()
                .orEmpty()
        }.getOrDefault("")
        if (defaultIme.isNotEmpty() && out.isNotEmpty()) {
            out.add(defaultIme)
        }
        return out
    }

    internal fun inspectImeVisibleForReconcile(): Boolean {
        val (w, h) = getScreenSize()
        return inspectWindowsInternal(w, h, retainRoots = false).imeVisible
    }

    internal data class ImeWindowBoundsInfo(
        val visible: Boolean,
        val boundsNorm: IntArray?,
    )

    internal fun inspectImeWindowBounds(): ImeWindowBoundsInfo {
        val (w, h) = getScreenSize()
        val res = inspectWindowsInternal(w, h, retainRoots = false)
        return ImeWindowBoundsInfo(res.imeVisible, res.imeBoundsNorm)
    }

    /**
     * Captures ONLY the specified single verified primary WeChat window into an in-memory software
     * ARGB_8888 bitmap and runs [block] before recycling it. Never touches MediaProjection or disk.
     */
    internal suspend fun <T> withSingleWeChatWindowBitmap(
        expectedWindowId: Int,
        overlayGate: CaptureOverlayGate? = null,
        beforeShotCheck: () -> Boolean,
        block: suspend (Bitmap) -> T,
    ): T? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        if (!hasWindowScreenshotCapability() || expectedWindowId <= 0) return null
        suspend fun takeShotLockedOnce(): Bitmap? {
            return windowScreenshotMutex.lock().let {
                try {
                    val elapsed = System.currentTimeMillis() - lastScreenshotTimeMs
                    if (elapsed in 0..1080L) delay(1080L - elapsed)
                    if (!beforeShotCheck()) {
                        delay(140L)
                        if (!beforeShotCheck()) return null
                    }
                    lastScreenshotTimeMs = System.currentTimeMillis()
                    suspendCancellableCoroutine<Bitmap?> { cont ->
                        takeScreenshotOfWindow(
                            expectedWindowId,
                            screenshotExecutor,
                            object : TakeScreenshotCallback {
                                override fun onSuccess(screenshot: ScreenshotResult) {
                                    lastScreenshotTimeMs = System.currentTimeMillis()
                                    var hwBitmap: Bitmap? = null
                                    var softBitmap: Bitmap? = null
                                    try {
                                        hwBitmap = try {
                                            Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                                        } finally {
                                            runCatching { screenshot.hardwareBuffer.close() }
                                        }
                                        val hw = hwBitmap
                                        if (hw == null) {
                                            if (cont.isActive) cont.resume(null) {}
                                            return
                                        }
                                        softBitmap = hw.copy(Bitmap.Config.ARGB_8888, false)
                                        runCatching { hw.recycle() }
                                        hwBitmap = null
                                        val soft = softBitmap
                                        if (soft == null) {
                                            if (cont.isActive) cont.resume(null) {}
                                            return
                                        }
                                        softBitmap = null
                                        if (cont.isActive) {
                                            cont.resume(soft) {}
                                        } else {
                                            soft.recycle()
                                        }
                                    } catch (t: Throwable) {
                                        if (cont.isActive) cont.resume(null) {}
                                    } finally {
                                        runCatching { hwBitmap?.let { if (!it.isRecycled) it.recycle() } }
                                        runCatching { softBitmap?.let { if (!it.isRecycled) it.recycle() } }
                                    }
                                }

                                override fun onFailure(errorCode: Int) {
                                    if (cont.isActive) cont.resume(null) {}
                                }
                            },
                        )
                    }
                } finally {
                    windowScreenshotMutex.unlock()
                }
            }
        }

        suspend fun runOnce(): T? {
            var bmp = takeShotLockedOnce()
            if (bmp == null) {
                delay(1100L)
                bmp = takeShotLockedOnce()
            }
            if (bmp == null) return null
            return try {
                var postOk = beforeShotCheck()
                if (!postOk) {
                    delay(120L)
                    postOk = beforeShotCheck()
                }
                if (!postOk) null else block(bmp)
            } finally {
                runCatching { if (!bmp.isRecycled) bmp.recycle() }
            }
        }

        return if (overlayGate != null) {
            overlayGate.withOverlayTemporarilyHidden { runOnce() }
        } else {
            runOnce()
        }
    }

    /**
     * Captures ONLY the currently visible TYPE_INPUT_METHOD window (`w.id`) for controlled
     * hardware pinyin candidate-bar verification without ever taking a full-display screenshot.
     */
    internal suspend fun <T> withActiveImeWindowBitmap(
        overlayGate: CaptureOverlayGate? = null,
        beforeShotCheck: () -> Boolean,
        block: suspend (Bitmap, IntArray) -> T,
    ): T? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        if (!hasWindowScreenshotCapability()) return null
        val (sw, sh) = getScreenSize()
        val imeWin = runCatching { windows }.getOrNull().orEmpty().firstOrNull { w ->
            if (w.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD || w.id <= 0) return@firstOrNull false
            val r = Rect()
            w.getBoundsInScreen(r)
            // ColorOS InputMethod surface uses full-screen translucent bounds (e.g. 0,0 - 1080,2256)
            // with the candidate strip drawn near the bottom; opaque-row detection crops the visible strip.
            r.width() >= (sw * 0.45f).toInt() && r.height() >= 90
        } ?: return null
        val imeRect = Rect().also { imeWin.getBoundsInScreen(it) }
        val imeBoundsNorm = intArrayOf(
            (imeRect.left * 1000 / sw.coerceAtLeast(1)).coerceIn(0, 1000),
            (imeRect.top * 1000 / sh.coerceAtLeast(1)).coerceIn(0, 1000),
            (imeRect.right * 1000 / sw.coerceAtLeast(1)).coerceIn(0, 1000),
            (imeRect.bottom * 1000 / sh.coerceAtLeast(1)).coerceIn(0, 1000),
        )
        val imeWindowId = imeWin.id
        val elapsed = System.currentTimeMillis() - lastScreenshotTimeMs
        if (elapsed in 0..1060L) delay(1060L - elapsed)

        suspend fun runOnce(): T? {
            if (!beforeShotCheck()) return null
            lastScreenshotTimeMs = System.currentTimeMillis()
            val bmp: Bitmap? = suspendCancellableCoroutine { cont ->
                takeScreenshotOfWindow(
                    imeWindowId,
                    screenshotExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            lastScreenshotTimeMs = System.currentTimeMillis()
                            var hwBitmap: Bitmap? = null
                            var softBitmap: Bitmap? = null
                            try {
                                hwBitmap = try {
                                    Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                                } finally {
                                    runCatching { screenshot.hardwareBuffer.close() }
                                }
                                val hw = hwBitmap
                                if (hw == null) {
                                    if (cont.isActive) cont.resume(null) {}
                                    return
                                }
                                softBitmap = hw.copy(Bitmap.Config.ARGB_8888, false)
                                runCatching { hw.recycle() }
                                hwBitmap = null
                                val soft = softBitmap
                                if (soft == null) {
                                    if (cont.isActive) cont.resume(null) {}
                                    return
                                }
                                softBitmap = null
                                if (cont.isActive) {
                                    cont.resume(soft) {}
                                } else {
                                    soft.recycle()
                                }
                            } catch (_: Throwable) {
                                if (cont.isActive) cont.resume(null) {}
                            } finally {
                                runCatching { hwBitmap?.let { if (!it.isRecycled) it.recycle() } }
                                runCatching { softBitmap?.let { if (!it.isRecycled) it.recycle() } }
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(null) {}
                        }
                    },
                )
            }
            if (bmp == null) return null
            return try {
                if (!beforeShotCheck()) null else block(bmp, imeBoundsNorm)
            } finally {
                runCatching { if (!bmp.isRecycled) bmp.recycle() }
            }
        }

        return if (overlayGate != null) {
            overlayGate.withOverlayTemporarilyHidden { runOnce() }
        } else {
            runOnce()
        }
    }

    internal fun hasUnexpectedOverlayForOcrReconcile(screenW: Int, screenH: Int): Boolean {
        val winList = runCatching { windows }.getOrNull().orEmpty()
        for (w in winList) {
            val rect = Rect()
            w.getBoundsInScreen(rect)
            val hasVisibleBounds = rect.width() > 0 && rect.height() > 0 &&
                rect.right > 0 && rect.bottom > 0 &&
                rect.left < screenW && rect.top < screenH
            val title = w.title?.toString()?.trim().orEmpty()
            val rootNode = runCatching { w.root }.getOrNull()
            val rPkg = rootNode?.packageName?.toString()?.trim().orEmpty()
            @Suppress("DEPRECATION")
            runCatching { rootNode?.recycle() }
            when (w.type) {
                AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> return true
                AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY,
                -> {
                    if (hasVisibleBounds && rPkg != OWN_PACKAGE) return true
                }
                AccessibilityWindowInfo.TYPE_APPLICATION -> {
                    if (hasVisibleBounds && rPkg == OWN_PACKAGE) {
                        val (sw, sh) = getScreenSize()
                        val wNormH = (rect.height() * 1000) / sh.coerceAtLeast(1)
                        val rectNormTop = (rect.top.coerceAtLeast(0) * 1000) / sh.coerceAtLeast(1)
                        if (wNormH > 60 && rectNormTop < 130) return true
                    }
                    if (w.isFocused && w.isActive && rPkg == OWN_PACKAGE) return true
                }
                else -> {
                    if (w.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD && hasVisibleBounds && rPkg != OWN_PACKAGE) {
                        if (rPkg == "com.android.systemui") {
                            if (WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(windowTitle = title)) return true
                        } else if (rPkg.isNotEmpty() || WeChatInAppAccountDetector.hasCloneTitleMarker(title)) {
                            return true
                        }
                    }
                }
            }
        }
        return false
    }

    private fun inspectWindowsInternal(
        screenW: Int,
        screenH: Int,
        retainRoots: Boolean,
    ): CollectedWindows {
        val winList = runCatching { windows }.getOrNull().orEmpty()
        var imeVisible = false
        var imeBoundsNorm: IntArray? = null
        val screenArea = screenW.toLong() * screenH.toLong()

        data class RawWin(
            val root: AccessibilityNodeInfo?,
            val bounds: Rect,
            val layer: Int,
            val focused: Boolean,
            val active: Boolean,
            val pkg: String,
            val title: String,
            val winId: Int,
            val rootReadable: Boolean,
            val parentWinId: Int = -1,
        )

        val rawApps = ArrayList<RawWin>()
        val rawMetas = ArrayList<RawWin>()
        var rootNonNullCount = 0
        var rootRefreshedCount = 0
        val hasPendingConsent = WeChatIsolationController.engine.hasPendingOcrConsentSnapshotReadOnly()
        for (w in winList) {
            val rect = Rect()
            w.getBoundsInScreen(rect)
            if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                // ColorOS keeps a hidden GONE InputMethod window in windows with full-height bounds
                // and IME window never has focus (WeChat EditText holds focus). Real displayed IME sits
                // in the bottom band with height 180..75% of screen and top >= 25% of screen.
                val isRealImeRect = rect.height() in 180..(screenH * 0.75f).toInt() &&
                    rect.top >= (screenH * 0.25f).toInt() &&
                    rect.bottom >= (screenH * 0.85f).toInt() &&
                    rect.width() >= (screenW * 0.5f).toInt()
                if (isRealImeRect) {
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
            val title = w.title?.toString()?.trim().orEmpty()
            val winId = w.id
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) {
                val r = runCatching { w.root }.getOrNull()
                val rPkg = r?.packageName?.toString()?.trim().orEmpty()
                val nonAppProjControls = hasPendingConsent &&
                    rPkg == "com.android.systemui" &&
                    w.isFocused &&
                    winId > 0 &&
                    hasProjectionControlsInRoot(r, winId)
                @Suppress("DEPRECATION")
                runCatching { r?.recycle() }
                if (rPkg != OWN_PACKAGE &&
                    (WeChatInAppAccountDetector.isWeChatPackage(rPkg) ||
                        WeChatInAppAccountDetector.hasCloneTitleMarker(title))
                ) {
                    rawMetas.add(
                        RawWin(
                            root = null,
                            bounds = rect,
                            layer = w.layer,
                            focused = w.isFocused,
                            active = w.isActive,
                            pkg = rPkg,
                            title = title,
                            winId = winId,
                            rootReadable = false,
                        )
                    )
                } else if (shouldIncludeNonAppSystemUiWindowForConsentInspection(
                        hasPendingConsentSnapshot = hasPendingConsent,
                        pkg = rPkg,
                        windowId = winId,
                        windowTitle = title,
                        isFocused = w.isFocused,
                        isConfirmedProjectionWindow = WeChatIsolationController.engine.isConfirmedOcrProjectionWindowId(winId),
                        projectionControlsPresent = nonAppProjControls,
                    )
                ) {
                    rawMetas.add(
                        RawWin(
                            root = null,
                            bounds = rect,
                            layer = w.layer,
                            focused = w.isFocused,
                            active = w.isActive,
                            pkg = rPkg,
                            title = title,
                            winId = winId,
                            rootReadable = true,
                        )
                    )
                } else if (shouldIncludeUnconfirmedNonAppOcclusionForConsentInspection(
                        hasPendingConsentSnapshot = hasPendingConsent,
                        pkg = rPkg,
                        isFocused = w.isFocused,
                        isActive = w.isActive,
                    )
                ) {
                    rawMetas.add(
                        RawWin(
                            root = null,
                            bounds = rect,
                            layer = w.layer,
                            focused = w.isFocused,
                            active = w.isActive,
                            pkg = rPkg,
                            title = title,
                            winId = winId,
                            rootReadable = false,
                        )
                    )
                }
                continue
            }
            val r = w.root
            if (r != null) {
                rootNonNullCount++
                val prePkg = r.packageName?.toString()?.trim().orEmpty()
                if ((retainRoots && WeChatInAppAccountDetector.isWeChatPackage(prePkg)) ||
                    (hasPendingConsent && prePkg.isEmpty())
                ) {
                    if (runCatching { r.refresh() }.getOrDefault(false)) {
                        rootRefreshedCount++
                    }
                }
            }
            val rPkg = r?.packageName?.toString()?.trim().orEmpty()
            val hasVisibleBounds = rect.width() > 0 && rect.height() > 0 &&
                rect.right > 0 && rect.bottom > 0 &&
                rect.left < screenW && rect.top < screenH
            if (rPkg == OWN_PACKAGE ||
                (rPkg == "com.android.systemui" && !WeChatInAppAccountDetector.hasCloneTitleMarker(title))
            ) {
                @Suppress("DEPRECATION")
                runCatching { r?.recycle() }
                val ownMainForeground = rPkg == OWN_PACKAGE &&
                    WeChatIsolationController.hasActiveScopedCaptureOrContinuity() &&
                    !WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(title) &&
                    hasVisibleBounds &&
                    rect.width() >= screenW / 2 &&
                    rect.height() >= screenH / 2 &&
                    (w.isFocused || w.isActive)
                if ((WeChatIsolationController.engine.hasPendingOcrConsentSnapshotReadOnly() &&
                        (hasVisibleBounds || w.isActive || w.isFocused)) ||
                    ownMainForeground
                ) {
                    rawMetas.add(
                        RawWin(
                            root = null,
                            bounds = rect,
                            layer = w.layer,
                            focused = w.isFocused,
                            active = w.isActive,
                            pkg = rPkg,
                            title = title,
                            winId = winId,
                            rootReadable = true,
                        )
                    )
                }
                continue
            }
            if (!hasVisibleBounds &&
                !w.isActive &&
                !w.isFocused &&
                !WeChatInAppAccountDetector.hasCloneTitleMarker(title)
            ) {
                @Suppress("DEPRECATION")
                runCatching { r?.recycle() }
                continue
            }
            val parentWinId = runCatching { w.parent?.id ?: -1 }.getOrDefault(-1)
            if (r == null || rPkg.isEmpty()) {
                @Suppress("DEPRECATION")
                runCatching { r?.recycle() }
                rawMetas.add(
                    RawWin(
                        root = null,
                        bounds = rect,
                        layer = w.layer,
                        focused = w.isFocused,
                        active = w.isActive,
                        pkg = rPkg,
                        title = title,
                        winId = winId,
                        rootReadable = false,
                        parentWinId = parentWinId,
                    )
                )
                continue
            }
            val entry = RawWin(
                root = if (retainRoots) r else null,
                bounds = rect,
                layer = w.layer,
                focused = w.isFocused,
                active = w.isActive,
                pkg = rPkg,
                title = title,
                winId = winId,
                rootReadable = true,
                parentWinId = parentWinId,
            )
            if (!retainRoots) {
                @Suppress("DEPRECATION")
                runCatching { r.recycle() }
            } else {
                rawApps.add(entry)
            }
            rawMetas.add(entry)
        }

        if (rawMetas.isNotEmpty() || rawApps.isNotEmpty()) {
            if (!hasPendingConsent && !WeChatIsolationController.hasActiveScopedCaptureOrContinuity() && rawMetas.size > 1) {
                val fullFocusedPrimaryHost = rawMetas.firstOrNull { rm ->
                    val area = rm.bounds.width().toLong() * rm.bounds.height().toLong()
                    rm.pkg == WECHAT_PACKAGE &&
                        rm.rootReadable &&
                        rm.focused &&
                        area >= (screenArea * 82L) / 100L &&
                        !WeChatInAppAccountDetector.hasCloneTitleMarker(rm.title)
                }
                if (fullFocusedPrimaryHost != null) {
                    fun isTinyUnfocusedWeChatPopup(rm: RawWin): Boolean {
                        if (rm.winId == fullFocusedPrimaryHost.winId) return false
                        val area = rm.bounds.width().toLong().coerceAtLeast(0L) * rm.bounds.height().toLong().coerceAtLeast(0L)
                        val samePrimaryTokenOrReadable =
                            rm.parentWinId == fullFocusedPrimaryHost.winId ||
                                (rm.pkg == WECHAT_PACKAGE && rm.rootReadable)
                        return samePrimaryTokenOrReadable &&
                            !rm.focused &&
                            !WeChatInAppAccountDetector.hasCloneTitleMarker(rm.title) &&
                            area in 0L..((screenArea * 18L) / 100L)
                    }
                    val removedApps = rawApps.filter { isTinyUnfocusedWeChatPopup(it) }
                    for (rem in removedApps) {
                        @Suppress("DEPRECATION")
                        runCatching { rem.root?.recycle() }
                    }
                    rawApps.removeAll { isTinyUnfocusedWeChatPopup(it) }
                    rawMetas.removeAll { isTinyUnfocusedWeChatPopup(it) }
                }
            }
            val orderComparator = compareByDescending<RawWin> { it.layer }
                .thenByDescending { (if (it.focused) 2 else 0) + (if (it.active) 1 else 0) }
            rawMetas.sortWith(orderComparator)
            val metas = rawMetas.mapIndexed { idx, rm ->
                val area = rm.bounds.width().toLong() * rm.bounds.height().toLong()
                val isDialog = idx == 0 && rawMetas.size > 1 && area < (screenArea * 82L) / 100L
                VisibleWindowMeta(
                    pkg = rm.pkg,
                    windowTitle = rm.title,
                    windowId = rm.winId,
                    zOrder = idx,
                    isDialog = isDialog,
                    isFocused = rm.focused,
                    isActive = rm.active,
                    rootReadable = rm.rootReadable,
                )
            }
            if (!retainRoots) {
                return CollectedWindows(
                    emptyList(),
                    metas,
                    imeVisible,
                    imeBoundsNorm,
                    WindowCollectDiag(
                        rawWindowCount = winList.size,
                        rootNonNullCount = rootNonNullCount,
                        rootRefreshedCount = rootRefreshedCount,
                    ),
                )
            }
            rawApps.sortWith(orderComparator)
            var usedActiveRootFallback = false
            if (rawApps.size == 1 && metas.size == 1) {
                val primary = rawApps[0]
                val primaryRoot = primary.root
                if (primaryRoot != null &&
                    WeChatInAppAccountDetector.isWeChatPackage(primary.pkg) &&
                    primaryRoot.childCount == 0
                ) {
                    val primaryRootPkg = primaryRoot.packageName?.toString()?.trim().orEmpty()
                    val primaryRootWinId = primaryRoot.windowId
                    val hasCloneOrUncertain = !primary.rootReadable ||
                        WeChatInAppAccountDetector.hasCloneTitleMarker(primary.title)
                    val imeAbn = UiTreeExtractor.isAbnormalImeBounds(imeVisible, imeBoundsNorm)
                    val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
                    if (activeRoot != null) {
                        val activeRefreshed = runCatching { activeRoot.refresh() }.getOrDefault(false)
                        if (activeRefreshed) rootRefreshedCount++
                        val activePkg = activeRoot.packageName?.toString()?.trim().orEmpty()
                        val accept = shouldRecoverStaleEmptyRoot(
                            singleWindowPkg = primary.pkg,
                            primaryRootPkg = primaryRootPkg,
                            primaryRootChildCount = primaryRoot.childCount,
                            singleWindowId = primary.winId,
                            primaryRootWindowId = primaryRootWinId,
                            activeRootPkg = activePkg,
                            activeRootWindowId = activeRoot.windowId,
                            activeRootChildCount = activeRoot.childCount,
                            activeRootRefreshed = activeRefreshed,
                            isFocusedOrActive = primary.focused || primary.active,
                            visibleWindowCount = metas.size,
                            appWindowCount = rawApps.size,
                            hasCloneOrUncertainIdentity = hasCloneOrUncertain,
                            isOccluded = imeAbn,
                        )
                        if (accept) {
                            @Suppress("DEPRECATION")
                            runCatching { primaryRoot.recycle() }
                            val fbRect = Rect(primary.bounds)
                            if (fbRect.isEmpty) activeRoot.getBoundsInScreen(fbRect)
                            rawApps[0] = primary.copy(root = activeRoot, bounds = fbRect)
                            usedActiveRootFallback = true
                        } else {
                            @Suppress("DEPRECATION")
                            runCatching { activeRoot.recycle() }
                        }
                    }
                }
            }
            var zeroChildCount = 0
            val entries = rawApps.take(4).mapIndexed { idx, rw ->
                val rootNode = rw.root!!
                if (rootNode.childCount == 0) zeroChildCount++
                val area = rw.bounds.width().toLong() * rw.bounds.height().toLong()
                val label = when {
                    idx == 0 && rawApps.size > 1 && area < (screenArea * 82L) / 100L -> "dialog"
                    idx == 0 && rawApps.size > 1 -> "top"
                    else -> "app"
                }
                WindowRootEntry(
                    root = rootNode,
                    bounds = rw.bounds,
                    label = label,
                    zOrder = idx,
                    pkg = rw.pkg,
                    windowTitle = rw.title,
                    windowId = rw.winId,
                )
            }
            for (i in 4 until rawApps.size) {
                @Suppress("DEPRECATION")
                runCatching { rawApps[i].root?.recycle() }
            }
            return CollectedWindows(
                entries,
                metas,
                imeVisible,
                imeBoundsNorm,
                WindowCollectDiag(
                    rawWindowCount = winList.size,
                    rootNonNullCount = rootNonNullCount,
                    rootRefreshedCount = rootRefreshedCount,
                    rootZeroChildCount = zeroChildCount,
                    usedActiveRootFallback = usedActiveRootFallback,
                ),
            )
        }

        if (winList.isNotEmpty()) {
            return CollectedWindows(
                emptyList(),
                emptyList(),
                imeVisible,
                imeBoundsNorm,
                WindowCollectDiag(
                    rawWindowCount = winList.size,
                    rootNonNullCount = rootNonNullCount,
                    rootRefreshedCount = rootRefreshedCount,
                ),
            )
        }

        val fallback = getActiveAppRoot()
        if (fallback != null) {
            val preFbPkg = fallback.packageName?.toString()?.trim().orEmpty()
            if (retainRoots && WeChatInAppAccountDetector.isWeChatPackage(preFbPkg)) {
                if (runCatching { fallback.refresh() }.getOrDefault(false)) {
                    rootRefreshedCount++
                }
            }
            val rect = Rect()
            fallback.getBoundsInScreen(rect)
            val fbPkg = fallback.packageName?.toString()?.trim().orEmpty()
            val fbMeta = VisibleWindowMeta(
                pkg = fbPkg,
                windowTitle = "",
                windowId = fallback.windowId,
                zOrder = 0,
                isDialog = false,
                isFocused = true,
                isActive = true,
                rootReadable = fbPkg.isNotEmpty(),
            )
            if (!retainRoots) {
                @Suppress("DEPRECATION")
                runCatching { fallback.recycle() }
                return CollectedWindows(
                    emptyList(),
                    listOf(fbMeta),
                    imeVisible,
                    imeBoundsNorm,
                    WindowCollectDiag(
                        rawWindowCount = winList.size,
                        rootNonNullCount = rootNonNullCount + 1,
                        rootRefreshedCount = rootRefreshedCount,
                        usedActiveRootFallback = true,
                    ),
                )
            }
            return CollectedWindows(
                appWindows = listOf(
                    WindowRootEntry(
                        root = fallback,
                        bounds = rect,
                        label = "app",
                        zOrder = 0,
                        pkg = fbPkg,
                        windowTitle = "",
                        windowId = fallback.windowId,
                    )
                ),
                visibleMetas = listOf(fbMeta),
                imeVisible = imeVisible,
                imeBoundsNorm = imeBoundsNorm,
                diag = WindowCollectDiag(
                    rawWindowCount = winList.size,
                    rootNonNullCount = rootNonNullCount + 1,
                    rootRefreshedCount = rootRefreshedCount,
                    rootZeroChildCount = if (fallback.childCount == 0) 1 else 0,
                    usedActiveRootFallback = true,
                ),
            )
        }
        return CollectedWindows(
            emptyList(),
            emptyList(),
            imeVisible,
            imeBoundsNorm,
            WindowCollectDiag(
                rawWindowCount = winList.size,
                rootNonNullCount = rootNonNullCount,
                rootRefreshedCount = rootRefreshedCount,
            ),
        )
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

    fun getActiveWeChatWindowMeta(): Pair<String, Int> =
        extractActiveWeChatWindowMeta(getVisibleAppWindowMetas())

    fun evaluateOcrWindowPrecondition(): OcrWindowPrecondition {
        val metas = getVisibleAppWindowMetas()
        if (metas.isEmpty()) {
            val (fgPkg, fgTitle, fgWinId) = getForegroundAppWindowMeta()
            if (fgPkg.isBlank() || !WeChatInAppAccountDetector.isWeChatPackage(fgPkg)) {
                return OcrWindowPrecondition(
                    ok = false,
                    errorCode = if (fgPkg.isBlank()) "WECHAT_SOURCE_UNKNOWN" else "NOT_IN_WECHAT",
                    reasonZh = if (fgPkg.isBlank()) "无法识别当前前台窗口包名，已拒绝读取" else "当前前台不是微信窗口，请切到主微信后再点击",
                )
            }
            if (fgWinId <= 0) {
                return OcrWindowPrecondition(
                    ok = false,
                    errorCode = "WECHAT_SOURCE_UNKNOWN",
                    reasonZh = "无法确认当前微信窗口标识，已拒绝读取",
                )
            }
            if (WeChatInAppAccountDetector.hasCloneTitleMarker(fgTitle)) {
                return OcrWindowPrecondition(
                    ok = false,
                    errorCode = "CLONE_WINDOW_FORBIDDEN",
                    reasonZh = "检测到分身微信窗口，已禁止本机识字读取",
                )
            }
            return OcrWindowPrecondition(
                ok = true,
                pkg = fgPkg,
                windowTitle = fgTitle,
                windowId = fgWinId,
                observedActivity = getObservedWeChatActivityForWindow(fgWinId),
                osWindowUserMatchPrimary = null,
            )
        }
        val hasClone = metas.any { w ->
            val isWx = WeChatInAppAccountDetector.isWeChatPackage(w.pkg)
            val unknown = !w.rootReadable || w.pkg.isBlank()
            w.osWindowUserMatchPrimary == false ||
                ((isWx || unknown) && WeChatInAppAccountDetector.hasCloneTitleMarker(w.windowTitle))
        }
        if (hasClone) {
            return OcrWindowPrecondition(
                ok = false,
                visibleWindows = metas,
                errorCode = "CLONE_WINDOW_FORBIDDEN",
                reasonZh = "检测到分身微信窗口，已禁止本机识字读取",
            )
        }
        val unknownWins = metas.filter { !it.rootReadable || it.pkg.isBlank() }
        if (unknownWins.isNotEmpty()) {
            return OcrWindowPrecondition(
                ok = false,
                visibleWindows = metas,
                errorCode = "WECHAT_SOURCE_UNKNOWN",
                reasonZh = "检测到身份不明或跨用户隔离窗口，已禁止本机识字读取",
            )
        }
        val wechatWins = metas.filter { WeChatInAppAccountDetector.isWeChatPackage(it.pkg) }
        if (wechatWins.isEmpty()) {
            return OcrWindowPrecondition(
                ok = false,
                visibleWindows = metas,
                errorCode = "NOT_IN_WECHAT",
                reasonZh = "当前前台不是微信窗口，请切到主微信后再点击",
            )
        }
        if (wechatWins.size > 1 || metas.size > 1) {
            return OcrWindowPrecondition(
                ok = false,
                visibleWindows = metas,
                errorCode = "WECHAT_SOURCE_UNKNOWN",
                reasonZh = "检测到多窗口或浮窗与微信同时可见，无法确认单一主微信 A，已禁止本机识字读取",
            )
        }
        val single = wechatWins.single()
        return OcrWindowPrecondition(
            ok = true,
            pkg = single.pkg,
            windowTitle = single.windowTitle,
            windowId = single.windowId,
            visibleWindows = metas,
            observedActivity = getObservedWeChatActivityForWindow(single.windowId),
            osWindowUserMatchPrimary = single.osWindowUserMatchPrimary,
        )
    }

    internal fun capturePreResultWindowProbeSample(): OcrWindowPrecondition {
        val metasBefore = getVisibleAppWindowMetas()
        val (fgPkg, fgTitle, fgWinId) = getForegroundAppWindowMeta(includeCurrentPackageFallback = false)
        val metasAfter = getVisibleAppWindowMetas()
        return combinePreResultWindowProbeSamples(
            metasBefore = metasBefore,
            fgPkg = fgPkg,
            fgTitle = fgTitle,
            fgWinId = fgWinId,
            metasAfter = metasAfter,
        )
    }

    fun getForegroundAppWindowMeta(
        includeCurrentPackageFallback: Boolean = true,
    ): Triple<String, String, Int> {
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
        return if (includeCurrentPackageFallback) {
            Triple(_currentPackage.value, "", -1)
        } else {
            Triple("", "", -1)
        }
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
        val metas = getVisibleAppWindowMetas()
        val hasWeChat = WeChatInAppAccountDetector.isWeChatPackage(pkg) ||
            metas.any { WeChatInAppAccountDetector.isWeChatPackage(it.pkg) || !it.rootReadable || it.pkg.isBlank() }
        if (!hasWeChat) return
        maybeRunPassiveWeChatProbe(System.currentTimeMillis(), force = true)
    }

    private fun maybeRunPassiveWeChatProbe(nowMs: Long, force: Boolean = false) {
        if (!force && nowMs - lastPassiveWeChatProbeMs < 650L) return
        if (WeChatIsolationController.isPrepareFlowActive()) return
        val epochBefore = WeChatIsolationController.currentSessionEpoch()
        lastPassiveWeChatProbeMs = nowMs
        val (w, h) = getScreenSize()
        val rot = getDisplayRotationDegrees()
        val collected = collectInteractiveWindows(w, h)
        try {
            val hasActiveSuspension = WeChatIsolationController.engine.hasActiveOcrConsentSuspension()
            val plan = buildPassiveProbeObservationPlan(
                visibleMetas = collected.visibleMetas,
                hasAppWindows = collected.appWindows.isNotEmpty(),
                hasActiveConsentSuspension = hasActiveSuspension,
            )
            if (plan.useOverlayObservation) {
                val windowInput = WindowObservationInput(
                    pkg = plan.pkg,
                    activity = "",
                    windowTitle = plan.windowTitle,
                    windowId = plan.windowId,
                    nodeCount = 0,
                    nodes = emptyList(),
                    visibleWindows = collected.visibleMetas,
                    sampleGuardNowInsideLock = true,
                )
                val projControls = plan.pkg == "com.android.systemui" && hasProjectionControls(plan.windowId)
                val decision = WeChatIsolationController.engine.onWindowObservation(
                    windowInput,
                    projectionControlsPresent = projControls,
                )
                if (!decision.allowed) {
                    clearObservationCaches()
                }
                WeChatIsolationController.onWeChatWindowEvaluated(
                    windowInput = windowInput,
                    decision = decision,
                    wsOnline = AgentRuntime.wsState.value == WsConnState.REGISTERED,
                    screenUnlocked = isDeviceInteractiveAndUnlocked(),
                    expectedSessionEpoch = epochBefore,
                )
                return
            }
            if (plan.useDirectSuspendedWindowInput) {
                val handoffExpectedWinId = WeChatIsolationController.engine
                    .confirmOwnBridgeAwaitingSystemDialogExpectedWindowIdReadOnly()
                if (shouldSkipUnfocusedBridgeHandoffDirectProbe(
                        plan = plan,
                        visibleMetas = collected.visibleMetas,
                        isConfirmedOwnBridgeAwaitingSystemDialog = handoffExpectedWinId > 0,
                        expectedPrimaryWindowId = handoffExpectedWinId,
                    )
                ) {
                    return
                }
                val windowInput = WindowObservationInput(
                    pkg = plan.pkg,
                    activity = "",
                    windowTitle = plan.windowTitle,
                    windowId = plan.windowId,
                    osWindowUserMatchPrimary = plan.osWindowUserMatchPrimary,
                    nodeCount = 0,
                    nodes = emptyList(),
                    visibleWindows = collected.visibleMetas,
                    sampleGuardNowInsideLock = true,
                )
                if (WeChatIsolationController.isPrepareFlowActive() ||
                    epochBefore != WeChatIsolationController.currentSessionEpoch()
                ) {
                    return
                }
                val decision = WeChatIsolationController.engine.onWindowObservation(windowInput)
                if (!decision.allowed) {
                    clearObservationCaches()
                }
                WeChatIsolationController.onWeChatWindowEvaluated(
                    windowInput = windowInput,
                    decision = decision,
                    wsOnline = AgentRuntime.wsState.value == WsConnState.REGISTERED,
                    screenUnlocked = isDeviceInteractiveAndUnlocked(),
                    expectedSessionEpoch = epochBefore,
                )
                return
            }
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
                preserveFullText = true,
            )
            val (winTitle, winId) = extractActiveWeChatWindowMeta(collected.visibleMetas)
            val windowInput = WeChatIsolationController.toWindowInput(
                snapshot = snap,
                fallbackPkg = _currentPackage.value,
                fallbackActivity = _currentActivity.value,
                windowTitle = winTitle,
                windowId = winId,
                hasFocusedEditable = hasFocusedEditableInput(),
                visibleWindows = collected.visibleMetas,
            )
            if (WeChatIsolationController.isPrepareFlowActive() ||
                epochBefore != WeChatIsolationController.currentSessionEpoch()
            ) {
                return
            }
            val decision = WeChatIsolationController.engine.onWindowObservation(windowInput)
            if (!decision.allowed) {
                clearObservationCaches()
            }
            WeChatIsolationController.onWeChatWindowEvaluated(
                windowInput = windowInput,
                decision = decision,
                wsOnline = AgentRuntime.wsState.value == WsConnState.REGISTERED,
                screenUnlocked = isDeviceInteractiveAndUnlocked(),
                expectedSessionEpoch = epochBefore,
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
                preserveFullText = true,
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
                visibleWindows = collected.visibleMetas,
            )
            val decision = WeChatIsolationController.engine.onWindowObservation(windowInput)
            if (!decision.allowed) {
                clearObservationCaches()
            }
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

    fun clearObservationCaches() {
        lastSnapshot = null
        eventTreeCache.clear()
        synchronized(snapshotCacheLock) {
            snapshotCache.clear()
        }
        synchronized(eventBufferLock) {
            recentToasts.clear()
        }
    }

    fun evaluateLiveGuardForCapture(): GuardDecision {
        if (!isDeviceInteractiveAndUnlocked()) {
            WeChatIsolationController.onScreenLockedOrOff()
            clearObservationCaches()
            return GuardDecision(
                allowed = false,
                errorCode = "SCREEN_LOCKED",
                reasonZh = "屏幕已锁定或熄屏，已阻断观测与截图",
                source = WeChatIsolationController.engine.checkScreenshotAllowed().source,
                activeCloneSlot = WeChatSlot.UNKNOWN.wire,
            )
        }
        return captureUiTreeWithDecision(
            maxNodes = 60,
            maskPasswords = true,
            updateCache = false,
        ).second
    }

    fun captureUiTree(
        maxNodes: Int = 140,
        maskPasswords: Boolean = true,
        updateCache: Boolean = true,
        forceFresh: Boolean = true,
    ): UiTreeSnapshot {
        eventTreeCache.getIfFresh(
            nowMs = System.currentTimeMillis(),
            maxNodes = maxNodes,
            maskPasswords = maskPasswords,
            forceFresh = forceFresh,
        )?.let { return it }
        val epochBefore = eventTreeCache.currentEpoch()
        val snap = captureUiTreeWithDecision(maxNodes, maskPasswords, updateCache).first
        eventTreeCache.put(snap, epochBefore, System.currentTimeMillis(), maxNodes, maskPasswords)
        return snap
    }

    /**
     * Drills into a specific container node from a prior snapshot (`rootNodeId`) and extracts its
     * full A11y subtree with dedicated node budget (TL-07 Skeleton Drilling).
     */
    fun captureSubtree(
        rootNodeId: Int,
        snapshotId: String? = null,
        maxNodes: Int = 180,
        maskPasswords: Boolean = true,
        updateCache: Boolean = true,
    ): UiTreeSnapshot? {
        if (rootNodeId <= 0 || snapshotId.isNullOrBlank()) return null
        val (w, h) = getScreenSize()
        val rot = getDisplayRotationDegrees()
        val resolved = resolveMatchingNode(NodeSelector(nodeId = rootNodeId), snapshotId, strict = true)
        val rootNode = resolved.node ?: return null
        return try {
            val nodePkg = rootNode.packageName?.toString()?.trim().orEmpty().ifBlank { _currentPackage.value }
            // Subtree extraction does not implement the scoped WeChat redaction path.
            if (nodePkg.isBlank() || WeChatInAppAccountDetector.isWeChatPackage(nodePkg) ||
                getCachedSnapshot(snapshotId)?.pkg != nodePkg
            ) return null
            val snap = UiTreeExtractor.extract(
                root = rootNode,
                screenW = w,
                screenH = h,
                fallbackPkg = nodePkg,
                activity = _currentActivity.value,
                maxNodes = maxNodes,
                maskPasswords = maskPasswords,
                rotation = rot,
            )
            if (snap.pkg != nodePkg || _currentPackage.value != nodePkg ||
                !evaluateLiveGuardForCapture().allowed
            ) return null
            if (updateCache) updateCachedSnapshot(snap)
            snap
        } finally {
            @Suppress("DEPRECATION")
            runCatching { rootNode.recycle() }
        }
    }

    internal fun captureUiTreeForObserve(
        maxNodes: Int = 140,
        maskPasswords: Boolean = true,
        updateCache: Boolean = true,
        observePurpose: String = "",
        includeScreenshot: Boolean = false,
        expectedBindingEpoch: UnreadReconcileBindingEpoch? = null,
        forceFresh: Boolean = true,
    ): UiTreeCaptureOutcome {
        val cleanPurpose = observePurpose.trim()
        if (cleanPurpose != OBSERVE_PURPOSE_UNREAD_RECONCILE || !updateCache || includeScreenshot) {
            val snap = captureUiTree(
                maxNodes = maxNodes,
                maskPasswords = maskPasswords,
                updateCache = updateCache,
                forceFresh = forceFresh,
            )
            return UiTreeCaptureOutcome(
                snapshot = snap,
                cacheRereadDiag = UnreadCacheRereadDiag.forSkipped(
                    purposeReconcile = cleanPurpose == OBSERVE_PURPOSE_UNREAD_RECONCILE,
                    includeTree = updateCache,
                    includeScreenshot = includeScreenshot,
                ),
            )
        }
        val (w, h) = getScreenSize()
        val rot = getDisplayRotationDegrees()
        fun capturePass(
            extraRefreshCount: Int = 0,
            reuseCollected: CollectedWindows? = null,
        ): Pair<CollectedWindows, UnreadReconcileWindowSnapshot<AccessibilityNodeInfo>> {
            val collected = reuseCollected ?: collectInteractiveWindows(w, h)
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
            val currentEpoch = AgentRuntime.captureUnreadReconcileBindingEpoch()
            val bindingSnap = WeChatIsolationController.engine.currentBindingSnapshot()
            val unlocked = isDeviceInteractiveAndUnlocked()
            val consentOrCont = WeChatIsolationController.engine.hasPendingOcrConsentSnapshotReadOnly() ||
                WeChatIsolationController.engine.hasActiveContinuityVerification()
            val guardDecision = WeChatIsolationController.engine.onWindowObservation(
                WeChatIsolationController.toWindowInput(
                    snapshot = snap,
                    fallbackPkg = _currentPackage.value,
                    fallbackActivity = _currentActivity.value,
                    windowTitle = winTitle,
                    windowId = winId,
                    hasFocusedEditable = hasEditableFocus,
                    visibleWindows = collected.visibleMetas,
                )
            )
            val readableMetaCount = collected.visibleMetas.count { it.rootReadable }
            val totalRefreshCount = collected.diag.rootRefreshedCount + extraRefreshCount
            val mergedStats = (snap.debugStats ?: UiTreeExtractDiagStats()).copy(
                rawWindowCount = collected.diag.rawWindowCount,
                appWindowCount = collected.appWindows.size,
                visibleMetaCount = collected.visibleMetas.size,
                readableMetaCount = readableMetaCount,
                rootNonNullCount = collected.diag.rootNonNullCount,
                rootRefreshedCount = totalRefreshCount,
                rootZeroChildCount = collected.diag.rootZeroChildCount,
                usedActiveRootFallback = collected.diag.usedActiveRootFallback,
                guardAllowed = guardDecision.allowed,
                postGuardAllowed = guardDecision.allowed,
                guardStrippedNodes = !guardDecision.allowed && snap.nodes.isNotEmpty(),
            )
            val singleMeta = collected.visibleMetas.singleOrNull()
            val singleEntry = collected.appWindows.singleOrNull()
            val rootNode = singleEntry?.root
            val effectiveSnapshot = if (!guardDecision.allowed) {
                snap.copy(
                    activity = "",
                    nodes = emptyList(),
                    imeVisible = false,
                    imeBounds = null,
                    loading = false,
                    treeHash = "blocked_${guardDecision.source.wire}",
                    truncatedNodes = 0,
                    debugStats = mergedStats,
                )
            } else {
                snap.copy(debugStats = mergedStats)
            }
            val obsActivity = if (singleEntry != null && singleEntry.windowId > 0) {
                getObservedWeChatActivityForWindow(singleEntry.windowId).ifBlank { _currentActivity.value }
            } else {
                _currentActivity.value
            }
            val passSnap = UnreadReconcileWindowSnapshot(
                rootToken = rootNode,
                snapshot = effectiveSnapshot,
                guardDecision = guardDecision,
                pkg = singleMeta?.pkg ?: snap.pkg,
                entryPkg = singleEntry?.pkg.orEmpty(),
                rootPkg = runCatching { rootNode?.packageName?.toString()?.trim().orEmpty() }.getOrDefault(""),
                windowId = singleMeta?.windowId ?: winId,
                entryWindowId = singleEntry?.windowId ?: -1,
                rootWindowId = runCatching { rootNode?.windowId ?: -1 }.getOrDefault(-1),
                activity = obsActivity,
                isFocused = singleMeta?.isFocused ?: false,
                isActive = singleMeta?.isActive ?: false,
                rootReadable = singleMeta?.rootReadable ?: false,
                osWindowUserMatchPrimary = singleMeta?.osWindowUserMatchPrimary,
                windowTitle = singleMeta?.windowTitle.orEmpty(),
                entryTitle = singleEntry?.windowTitle.orEmpty(),
                visibleWindowCount = collected.visibleMetas.size,
                appWindowCount = collected.appWindows.size,
                rootNonNullCount = collected.diag.rootNonNullCount,
                rootRefreshedCount = totalRefreshCount,
                rootZeroChildCount = collected.diag.rootZeroChildCount,
                usedActiveRootFallback = collected.diag.usedActiveRootFallback,
                abnormalImeBounds = UiTreeExtractor.isAbnormalImeBounds(collected.imeVisible, collected.imeBoundsNorm),
                bindingEpoch = currentEpoch,
                bindingSnapshot = bindingSnap,
                screenUnlocked = unlocked,
                consentOrContinuityActive = consentOrCont,
            )
            return collected to passSnap
        }

        var pass1Collected: CollectedWindows? = null
        var pass2Collected: CollectedWindows? = null
        var pass1Recycled = false
        var pass2Recycled = false
        fun recycleWindows(c: CollectedWindows?) {
            if (c == null) return
            for (win in c.appWindows) {
                @Suppress("DEPRECATION")
                runCatching { win.root.recycle() }
            }
        }

        return try {
            val (c1, p1) = capturePass()
            pass1Collected = c1
            val flowRes = executeUnreadReconcileSubtreeRereadFlow(
                purpose = cleanPurpose,
                includeTree = updateCache,
                includeScreenshot = includeScreenshot,
                expectedBindingEpoch = expectedBindingEpoch,
                pass1 = p1,
                secondNormalRefreshAndRecheck = { rootNode ->
                    val refreshed = runCatching { rootNode.refresh() }.getOrDefault(false)
                    // Re-inspect real live visible windows/focus/occlusion rather than reusing stale c1 metadata.
                    val freshMetaCheck = inspectWindowsInternal(w, h, retainRoots = false)
                    val refreshedCount = c1.diag.rootRefreshedCount + (if (refreshed) 1 else 0)
                    val refreshedZeroCount = if (rootNode.childCount == 0) 1 else 0
                    val updatedEntryPkg = runCatching { rootNode.packageName?.toString()?.trim().orEmpty() }.getOrDefault("")
                    val updatedEntryWinId = runCatching { rootNode.windowId }.getOrDefault(-1)
                    val updatedEntries = if (c1.appWindows.size == 1 && freshMetaCheck.visibleMetas.size == 1) {
                        val fm = freshMetaCheck.visibleMetas.single()
                        listOf(
                            c1.appWindows.single().copy(
                                pkg = updatedEntryPkg.ifBlank { fm.pkg },
                                windowTitle = fm.windowTitle,
                                windowId = if (updatedEntryWinId > 0) updatedEntryWinId else fm.windowId,
                            )
                        )
                    } else {
                        c1.appWindows
                    }
                    val freshCollected = CollectedWindows(
                        appWindows = updatedEntries,
                        visibleMetas = freshMetaCheck.visibleMetas,
                        imeVisible = freshMetaCheck.imeVisible,
                        imeBoundsNorm = freshMetaCheck.imeBoundsNorm,
                        diag = WindowCollectDiag(
                            rawWindowCount = freshMetaCheck.diag.rawWindowCount,
                            rootNonNullCount = c1.diag.rootNonNullCount,
                            rootRefreshedCount = refreshedCount,
                            rootZeroChildCount = refreshedZeroCount,
                            usedActiveRootFallback = c1.diag.usedActiveRootFallback || freshMetaCheck.diag.usedActiveRootFallback,
                        ),
                    )
                    capturePass(reuseCollected = freshCollected).second
                },
                clearSubtreeOnce = { rootNode ->
                    // Re-verify live windows/focus/occlusion & API 33+ right before touching clearCachedSubtree!
                    val preClearMetas = inspectWindowsInternal(w, h, retainRoots = false)
                    val preClearSingle = preClearMetas.visibleMetas.singleOrNull()
                    val preClearUnlocked = isDeviceInteractiveAndUnlocked()
                    val preClearEpoch = AgentRuntime.captureUnreadReconcileBindingEpoch()
                    val preClearBinding = WeChatIsolationController.engine.currentBindingSnapshot()
                    val preClearAbnormalIme = UiTreeExtractor.isAbnormalImeBounds(preClearMetas.imeVisible, preClearMetas.imeBoundsNorm)
                    val preClearSafe = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        preClearUnlocked &&
                        !WeChatIsolationController.engine.hasActiveOcrConsentSuspension() &&
                        !WeChatIsolationController.engine.hasActiveContinuityVerification() &&
                        preClearEpoch == p1.bindingEpoch &&
                        preClearBinding == p1.bindingSnapshot &&
                        preClearSingle != null &&
                        preClearSingle.windowId == p1.windowId &&
                        preClearSingle.pkg == WECHAT_PACKAGE &&
                        preClearSingle.isFocused &&
                        preClearSingle.isActive &&
                        preClearSingle.rootReadable &&
                        preClearSingle.osWindowUserMatchPrimary == true &&
                        !WeChatInAppAccountDetector.hasCloneTitleMarker(preClearSingle.windowTitle) &&
                        !preClearAbnormalIme
                    if (preClearSafe) {
                        clearCachedSubtree(rootNode)
                    } else {
                        false
                    }
                },
                recyclePass1 = {
                    recycleWindows(pass1Collected)
                    pass1Recycled = true
                },
                recollectOnce = {
                    val (c2, p2) = capturePass()
                    pass2Collected = c2
                    p2
                },
                recyclePass2 = {
                    recycleWindows(pass2Collected)
                    pass2Recycled = true
                },
            )
            val chosen = flowRes.selectedPass
            if (chosen.snapshot.pkg.isNotBlank()) {
                _currentPackage.value = chosen.snapshot.pkg
            }
            if (!chosen.guardDecision.allowed) {
                _currentActivity.value = ""
                clearObservationCaches()
            } else if (shouldPersistUnreadReconcileSnapshotCache(flowRes)) {
                lastSnapshot = chosen.snapshot
                synchronized(snapshotCacheLock) {
                    snapshotCache[chosen.snapshot.snapshotId] = chosen.snapshot
                    while (snapshotCache.size > 4) {
                        val oldest = snapshotCache.keys.firstOrNull() ?: break
                        snapshotCache.remove(oldest)
                    }
                }
            }
            UiTreeCaptureOutcome(
                snapshot = chosen.snapshot,
                cacheRereadDiag = flowRes.diag,
            )
        } finally {
            if (!pass1Recycled) recycleWindows(pass1Collected)
            if (!pass2Recycled) recycleWindows(pass2Collected)
        }
    }

    private fun captureUiTreeWithDecision(
        maxNodes: Int = 140,
        maskPasswords: Boolean = true,
        updateCache: Boolean = true,
    ): Pair<UiTreeSnapshot, GuardDecision> {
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
                    visibleWindows = collected.visibleMetas,
                )
            )
            val readableMetaCount = collected.visibleMetas.count { it.rootReadable }
            val mergedStats = (snap.debugStats ?: com.touchlink.android.a11y.UiTreeExtractDiagStats()).copy(
                rawWindowCount = collected.diag.rawWindowCount,
                appWindowCount = collected.appWindows.size,
                visibleMetaCount = collected.visibleMetas.size,
                readableMetaCount = readableMetaCount,
                rootNonNullCount = collected.diag.rootNonNullCount,
                rootRefreshedCount = collected.diag.rootRefreshedCount,
                rootZeroChildCount = collected.diag.rootZeroChildCount,
                usedActiveRootFallback = collected.diag.usedActiveRootFallback,
                guardAllowed = guardDecision.allowed,
                postGuardAllowed = guardDecision.allowed,
                guardStrippedNodes = !guardDecision.allowed && snap.nodes.isNotEmpty(),
            )
            if (snap.pkg.isNotBlank()) {
                _currentPackage.value = snap.pkg
            }
            if (!guardDecision.allowed) {
                _currentActivity.value = ""
                clearObservationCaches()
                return snap.copy(
                    activity = "",
                    nodes = emptyList(),
                    imeVisible = false,
                    imeBounds = null,
                    loading = false,
                    treeHash = "blocked_${guardDecision.source.wire}",
                    truncatedNodes = 0,
                    debugStats = mergedStats,
                ) to guardDecision
            }
            val finalSnap = snap.copy(debugStats = mergedStats)
            if (updateCache) {
                lastSnapshot = finalSnap
                synchronized(snapshotCacheLock) {
                    snapshotCache[finalSnap.snapshotId] = finalSnap
                    while (snapshotCache.size > 4) {
                        val oldest = snapshotCache.keys.firstOrNull() ?: break
                        snapshotCache.remove(oldest)
                    }
                }
            }
            finalSnap to guardDecision
        } finally {
            for (win in collected.appWindows) {
                @Suppress("DEPRECATION")
                runCatching { win.root.recycle() }
            }
        }
    }

    fun getLastSnapshot(): UiTreeSnapshot? = lastSnapshot

    fun getCachedSnapshot(snapshotId: String? = null): UiTreeSnapshot? {
        return if (!snapshotId.isNullOrBlank()) {
            synchronized(snapshotCacheLock) { snapshotCache[snapshotId] } ?: lastSnapshot?.takeIf { it.snapshotId == snapshotId }
        } else {
            lastSnapshot
        }
    }

    fun updateCachedSnapshot(snapshot: UiTreeSnapshot) {
        lastSnapshot = snapshot
        if (snapshot.snapshotId.isNotBlank()) {
            synchronized(snapshotCacheLock) {
                snapshotCache[snapshot.snapshotId] = snapshot
                while (snapshotCache.size > 4) {
                    val oldest = snapshotCache.keys.firstOrNull() ?: break
                    snapshotCache.remove(oldest)
                }
            }
        }
    }

    fun getCachedNodeSummary(nodeId: Int, snapshotId: String? = null): UiNodeSummary? =
        getCachedNodeSummaryWithMode(nodeId, snapshotId)?.first

    private fun getCachedNodeSummaryWithMode(nodeId: Int, snapshotId: String? = null): Pair<UiNodeSummary, Boolean>? {
        val snap = getCachedSnapshot(snapshotId)
        val summary = snap?.nodes?.firstOrNull { it.id == nodeId } ?: return null
        return summary to snap.preserveFullText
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
        val resolved = resolveMatchingNode(selector, snapshotId, strict = false)
        return resolved.node to resolved.summary
    }

    fun resolveMatchingNode(
        selector: NodeSelector,
        snapshotId: String? = null,
        strict: Boolean = true,
    ): ResolvedNodeMatch {
        val (screenW, screenH) = getScreenSize()
        val collected = collectInteractiveWindows(screenW, screenH)
        if (collected.appWindows.isEmpty()) {
            return ResolvedNodeMatch(null, null, if (selector.nodeId != null) NodeResolveStatus.STALE_REF else NodeResolveStatus.NOT_FOUND, detail = "No active app windows")
        }

        val targetSummary: UiNodeSummary?
        val targetPreserveFullText: Boolean
        var expectedPackage = ""
        if (selector.nodeId != null) {
            val reference = getCachedSnapshot(snapshotId)
            val (resolvedSummary, preserveFull, staleReason) = resolveSnapshotNodeTarget(
                nodeId = selector.nodeId,
                snapshotId = snapshotId,
                snapshotLookup = { id -> reference?.takeIf { it.snapshotId == id } },
                latestSnapshot = reference,
            )
            if (resolvedSummary == null || (strict && reference != null &&
                    (reference.pkg.isNotBlank() && collected.appWindows.none { it.root.packageName?.toString() == reference.pkg } ||
                        reference.rotation != getDisplayRotationDegrees()))
            ) {
                for (win in collected.appWindows) {
                    @Suppress("DEPRECATION")
                    runCatching { win.root.recycle() }
                }
                return ResolvedNodeMatch(
                    node = null,
                    summary = null,
                    status = NodeResolveStatus.STALE_REF,
                    detail = staleReason ?: "Node #${selector.nodeId} stale or missing",
                )
            }
            expectedPackage = reference?.pkg.orEmpty()
            targetSummary = resolvedSummary
            targetPreserveFullText = preserveFull
        } else {
            targetSummary = null
            targetPreserveFullText = false
        }
        val matches = ArrayList<AccessibilityNodeInfo>()
        val rect = Rect()

        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 42) return
            if (node.packageName?.toString() == OWN_PACKAGE) return

            val matched = if (strict && expectedPackage.isNotEmpty() && node.packageName?.toString() != expectedPackage) {
                false
            } else if (targetSummary != null) {
                matchesSummary(node, targetSummary, screenW, screenH, rect, preserveFullText = targetPreserveFullText)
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

        if (matches.isEmpty()) {
            if (targetSummary != null) {
                return if (targetSummary.src == "ocr" || targetSummary.src == "a11y+ocr") {
                    ResolvedNodeMatch(null, targetSummary, NodeResolveStatus.OCR_MATCHED)
                } else {
                    ResolvedNodeMatch(
                        node = null,
                        summary = targetSummary,
                        status = NodeResolveStatus.STALE_REF,
                        detail = "Snapshot node #${targetSummary.id} no longer exists on live screen",
                    )
                }
            }
            val cachedMatches = getCachedSnapshot(snapshotId)?.nodes?.filter { n ->
                (n.src == "ocr" || n.src == "a11y+ocr") && OcrTreeFuser.matchesSelectorOnSummary(n, selector)
            }.orEmpty()
            if (cachedMatches.isNotEmpty()) {
                if (strict && cachedMatches.size > 1 && !selector.hasExplicitIndex) {
                    return ResolvedNodeMatch(
                        node = null,
                        summary = null,
                        status = NodeResolveStatus.AMBIGUOUS,
                        candidates = cachedMatches.take(5),
                        detail = "Selector matched ${cachedMatches.size} OCR nodes; specify selector.index or node_id",
                    )
                }
                if (strict && selector.index !in cachedMatches.indices) {
                    return ResolvedNodeMatch(null, null, NodeResolveStatus.STALE_REF)
                }
                val idx = selector.index.coerceIn(0, cachedMatches.size - 1)
                return ResolvedNodeMatch(null, cachedMatches[idx], NodeResolveStatus.OCR_MATCHED)
            }
            return ResolvedNodeMatch(null, null, NodeResolveStatus.NOT_FOUND, detail = "No matching live node")
        }

        val summaries = matches.map { nodeToSummary(it, screenW, screenH) }
        if (strict) {
            val paired = matches.indices.map { i -> matches[i] to summaries[i] }
            val (status, pickedPair, candidates) = StrictSelectorResolver.resolve(paired, selector, targetSummary)
            if (status == NodeResolveStatus.AMBIGUOUS) {
                for (m in matches) {
                    @Suppress("DEPRECATION")
                    runCatching { m.recycle() }
                }
                return ResolvedNodeMatch(
                    node = null,
                    summary = null,
                    status = NodeResolveStatus.AMBIGUOUS,
                    candidates = candidates,
                    detail = "Selector matched ${candidates.size} distinct controls; specify selector.index or node_id",
                )
            }
            val pickedNode = pickedPair?.first
            for (m in matches) {
                if (m !== pickedNode) {
                    @Suppress("DEPRECATION")
                    runCatching { m.recycle() }
                }
            }
            return ResolvedNodeMatch(pickedNode, pickedPair?.second, status)
        }

        val pickedIdx = selector.index.coerceIn(0, matches.size - 1)
        val picked = matches[pickedIdx]
        for (i in matches.indices) {
            if (i != pickedIdx) {
                @Suppress("DEPRECATION")
                runCatching { matches[i].recycle() }
            }
        }
        val summary = targetSummary ?: summaries[pickedIdx]
        return ResolvedNodeMatch(picked, summary, NodeResolveStatus.MATCHED)
    }

    private fun matchesSummary(
        node: AccessibilityNodeInfo,
        summary: UiNodeSummary,
        screenW: Int,
        screenH: Int,
        rect: Rect,
        preserveFullText: Boolean = false,
    ): Boolean {
        node.getBoundsInScreen(rect)
        val nx1 = ((rect.left.coerceIn(0, screenW) * 1000) / screenW)
        val ny1 = ((rect.top.coerceIn(0, screenH) * 1000) / screenH)
        val nx2 = ((rect.right.coerceIn(0, screenW) * 1000) / screenW)
        val ny2 = ((rect.bottom.coerceIn(0, screenH) * 1000) / screenH)
        val cls = node.className?.toString().orEmpty().substringAfterLast('.')
        val rawText = UiTreeExtractor.extractNodeRawText(node.text, node.isEditable)
        val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
        if (summary.res.isNotBlank() && node.viewIdResourceName.orEmpty().substringAfter(":id/") != summary.res.substringAfter(":id/")) return false
        return matchesSummaryValues(
            summary = summary,
            cls = cls,
            rawText = rawText,
            rawDesc = rawDesc,
            boundsNorm = intArrayOf(nx1, ny1, nx2, ny2),
            preserveFullText = preserveFullText,
        )
    }

    private fun isSafeSinglePrimaryWeChatCollectedWindow(
        collected: CollectedWindows,
        screenW: Int,
        screenH: Int,
        allowSearchIme: Boolean,
    ): Boolean {
        if (!isDeviceInteractiveAndUnlocked()) return false
        if (collected.appWindows.size != 1 || collected.visibleMetas.size != 1) return false
        val meta = collected.visibleMetas.single()
        if (meta.isDialog ||
            !meta.rootReadable ||
            meta.pkg.isBlank() ||
            !WeChatInAppAccountDetector.isWeChatPackage(meta.pkg) ||
            meta.osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(meta.windowTitle)
        ) {
            return false
        }
        if (WeChatIsolationController.engine.hasActiveOcrConsentSuspension() ||
            WeChatIsolationController.scopedConsentManager.hasAnyPendingPrompt() ||
            WeChatIsolationController.engine.hasActiveContinuityVerification()
        ) {
            return false
        }
        val focused = findFocusedEditableNode()
        val focusedOutOfSearch = try {
            if (focused == null) {
                false
            } else if (!allowSearchIme) {
                true
            } else {
                val r = Rect()
                focused.getBoundsInScreen(r)
                val ny1 = if (screenH > 0) (r.top.coerceIn(0, screenH) * 1000) / screenH else 0
                ny1 > 220
            }
        } finally {
            @Suppress("DEPRECATION")
            runCatching { focused?.recycle() }
        }
        if (focusedOutOfSearch) return false
        if (!allowSearchIme && collected.imeVisible) return false
        return true
    }

    suspend fun clickUiNodeSummary(
        summary: UiNodeSummary,
        allowSearchIme: Boolean = false,
    ): Boolean {
        if (summary.bounds.size == 4 && summary.bounds[1] >= 520 &&
            summary.text.trim() in setOf("发送", "Send")
        ) {
            return false
        }
        val (screenW, screenH) = getScreenSize()
        val collected = collectInteractiveWindows(screenW, screenH)
        if (collected.appWindows.isEmpty()) return false
        val rect = Rect()
        var matched: AccessibilityNodeInfo? = null
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (matched != null || depth > 42) return
            if (node.packageName?.toString() == OWN_PACKAGE) return
            if (matchesSummary(node, summary, screenW, screenH, rect, preserveFullText = true)) {
                matched = AccessibilityNodeInfo.obtain(node)
                return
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
            if (!isSafeSinglePrimaryWeChatCollectedWindow(collected, screenW, screenH, allowSearchIme = allowSearchIme)) {
                return false
            }
            for (win in collected.appWindows) {
                visit(win.root, 0)
                if (matched != null) break
            }
        } finally {
            for (win in collected.appWindows) {
                @Suppress("DEPRECATION")
                runCatching { win.root.recycle() }
            }
        }
        val target = matched ?: return false
        return try {
            val targetPkg = target.packageName?.toString().orEmpty()
            if (!WeChatInAppAccountDetector.isWeChatPackage(targetPkg)) {
                false
            } else {
                if (WeChatIsolationController.isPrepareFlowActive()) {
                    if (allowSearchIme) {
                        WeChatIsolationController.programmaticSearchTracker.armSearchExitFocus(
                            windowId = target.windowId,
                            nowMs = System.currentTimeMillis(),
                        )
                    } else if (isTopSearchTriggerSummary(summary)) {
                        WeChatIsolationController.programmaticSearchTracker.armSearchOpenFocus(
                            nowMs = System.currentTimeMillis(),
                        )
                    }
                }
                // Anti-automation safe click: WeChat MMAccessibilityDelegateWrap can swallow
                // performAccessibilityAction(ACTION_CLICK) and still return true (fake success),
                // and each ACTION_CLICK increments MMKV MarkPerformAction counters.
                // dispatchNormTap (system GestureDescription -> InputDispatcher MotionEvent) bypasses
                // performAccessibilityAction entirely. Try gesture at fresh node bounds first.
                val vr = Rect()
                target.getBoundsInScreen(vr)
                val nx = if (screenW > 0) (((vr.left + vr.right) / 2).coerceIn(0, screenW) * 1000 / screenW) else -1
                val ny = if (screenH > 0) (((vr.top + vr.bottom) / 2).coerceIn(0, screenH) * 1000 / screenH) else -1
                val hasValidBounds = vr.width() > 4 && vr.height() > 4 && nx in 1..999 && ny in 1..999
                if (hasValidBounds) {
                    android.util.Log.i("TouchLink", "[A11Y_SAFE_CLICK] gesture-first at norm=($nx,$ny) allowSearchIme=$allowSearchIme")
                    val tapped = dispatchNormTap(nx, ny, durationMs = 85L)
                    if (tapped) {
                        true
                    } else {
                        android.util.Log.w("TouchLink", "[A11Y_SAFE_CLICK] dispatchNormTap returned false, single ACTION_CLICK fallback")
                        performClickUpTree(target)
                    }
                } else {
                    performClickUpTree(target)
                }
            }
        } finally {
            @Suppress("DEPRECATION")
            runCatching { target.recycle() }
        }
    }

    suspend fun setTextOnUiNodeSummary(summary: UiNodeSummary, text: String): Boolean {
        if (summary.bounds.size != 4 || summary.bounds[1] > 220) {
            return false
        }
        val (screenW, screenH) = getScreenSize()
        val collected = collectInteractiveWindows(screenW, screenH)
        if (collected.appWindows.isEmpty()) return false
        val rect = Rect()
        var matched: AccessibilityNodeInfo? = null
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (matched != null || depth > 42) return
            if (node.packageName?.toString() == OWN_PACKAGE) return
            if (node.isEditable && matchesSummary(node, summary, screenW, screenH, rect, preserveFullText = true)) {
                matched = AccessibilityNodeInfo.obtain(node)
                return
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
            if (!isSafeSinglePrimaryWeChatCollectedWindow(collected, screenW, screenH, allowSearchIme = true)) {
                return false
            }
            for (win in collected.appWindows) {
                visit(win.root, 0)
                if (matched != null) break
            }
        } finally {
            for (win in collected.appWindows) {
                @Suppress("DEPRECATION")
                runCatching { win.root.recycle() }
            }
        }
        val target = matched ?: return false
        return try {
            target.getBoundsInScreen(rect)
            val ny1 = if (screenH > 0) (rect.top.coerceIn(0, screenH) * 1000) / screenH else 999
            val targetPkg = target.packageName?.toString().orEmpty()
            val isShowingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && target.isShowingHintText
            val existingTrimmed = target.text?.toString()?.trim().orEmpty()
            if (target.isPassword ||
                !target.isEditable ||
                ny1 > 220 ||
                !WeChatInAppAccountDetector.isWeChatPackage(targetPkg) ||
                (existingTrimmed.isNotEmpty() && !isShowingHint)
            ) {
                false
            } else {
                // Primary write path: focus via gesture tap (avoids performAccessibilityAction intercept
                // & fake true) then commit exact text through Android 13+ accessibility InputMethod pipe
                // (InputConnection.commitText bypasses MMEditText.setText's isEvilTraceNow stack check).
                val vr2 = Rect()
                target.getBoundsInScreen(vr2)
                val hasBounds = vr2.width() > 4 && vr2.height() > 4
                if (hasBounds) {
                    val nx = (((vr2.left + vr2.right) / 2).coerceIn(0, screenW) * 1000) / screenW.coerceAtLeast(1)
                    val ny = (((vr2.top + vr2.bottom) / 2).coerceIn(0, screenH) * 1000) / screenH.coerceAtLeast(1)
                    val tapped = dispatchNormTap(nx, ny, durationMs = 80L)
                    android.util.Log.i("TouchLink", "[A11Y_SAFE_INPUT] focus tap ($nx,$ny) ok=$tapped")
                    kotlinx.coroutines.delay(900L)
                } else {
                    target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    kotlinx.coroutines.delay(300L)
                }

                // Arm right before text insertion so the 700ms echo window covers commitText events.
                WeChatIsolationController.programmaticSearchTracker.armSetText(
                    windowId = target.windowId,
                    expectedText = text,
                    nowMs = System.currentTimeMillis(),
                )
                val imeRes = commitTextToFocusedInput(text)
                val committed = imeRes.optBoolean("committed")
                val verifiedSurround = imeRes.optBoolean("verifiedBySurrounding")
                android.util.Log.i(
                    "TouchLink",
                    "[A11Y_SAFE_INPUT] commitText committed=$committed verifiedBySurrounding=$verifiedSurround reason=${imeRes.optString("reason", "")}",
                )
                if (committed) {
                    // Never blind re-commit (would duplicate). Require EXACT node or surrounding text match (no prefix/contains).
                    val nodeText = target.text?.toString()?.trim().orEmpty()
                    val cleanTarget = text.trim()
                    val surround = imeRes.optString("surroundingText")
                    val selStart = imeRes.optInt("selectionStart", -1)
                    val nodeMatches = ImeCommitPolicy.nodeTextMatchesExact(nodeText, cleanTarget)
                    val surroundMatches = ImeCommitPolicy.surroundingTextMatchesExact(
                        surround,
                        selStart,
                        cleanTarget,
                        verifiedSurround,
                    )
                    val okIme = nodeMatches || surroundMatches
                    if (!okIme) {
                        WeChatIsolationController.programmaticSearchTracker.abortSetText()
                    }
                    okIme
                } else if (ImeCommitPolicy.shouldRetryImeCommit(
                        commitInvoked = imeRes.optBoolean("commitInvoked", false),
                        committed = committed,
                        verifiedBySurrounding = verifiedSurround,
                    ) && !imeRes.optBoolean("clearInvoked", false)
                ) {
                    // Only when commitText was NEVER invoked (e.g. input_not_started): single ACTION_SET_TEXT attempt.
                    if (!target.isFocused) {
                        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        kotlinx.coroutines.delay(200L)
                    }
                    val setArgs = android.os.Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    }
                    val setOk = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
                    android.util.Log.i("TouchLink", "[A11Y_SAFE_INPUT] fallback ACTION_SET_TEXT ok=$setOk")
                    if (!setOk) {
                        WeChatIsolationController.programmaticSearchTracker.abortSetText()
                        false
                    } else {
                        kotlinx.coroutines.delay(250L)
                        val readBack = target.text?.toString()
                        val okSet = ImeCommitPolicy.nodeTextMatchesExact(readBack, text)
                        if (!okSet) {
                            WeChatIsolationController.programmaticSearchTracker.abortSetText()
                        }
                        okSet
                    }
                } else {
                    // commitText was already invoked: state may contain partial/full text. Never write again.
                    WeChatIsolationController.programmaticSearchTracker.abortSetText()
                    false
                }
            }
        } finally {
            @Suppress("DEPRECATION")
            runCatching { target.recycle() }
        }
    }

    private fun performClickUpTree(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        var current = node.parent
        var depth = 0
        while (current != null && depth < 6) {
            val nextParent = current.parent
            try {
                if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    @Suppress("DEPRECATION")
                    runCatching { nextParent?.recycle() }
                    return true
                }
            } finally {
                @Suppress("DEPRECATION")
                runCatching { current.recycle() }
            }
            current = nextParent
            depth++
        }
        @Suppress("DEPRECATION")
        runCatching { current?.recycle() }
        return false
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
        val isPassword = node.isPassword
        val rawText = UiTreeExtractor.extractNodeRawText(node.text, node.isEditable)
        val nodePkg = node.packageName?.toString().orEmpty()
        val isShowingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText
        return UiNodeSummary(
            id = 0,
            cls = node.className?.toString().orEmpty().substringAfterLast('.'),
            res = rawRes.substringAfter(":id/", rawRes),
            text = if (isPassword) "***" else UiTreeExtractor.boundNodeText(rawText, isPassword = false, maskPasswords = false, preserveFullText = false),
            desc = node.contentDescription?.toString()?.trim().orEmpty(),
            bounds = intArrayOf(nx1, ny1, nx2, ny2),
            flags = buildList {
                if (node.isClickable) add("clickable")
                if (node.isEditable) add("editable")
                if (node.isScrollable) add("scrollable")
                if (isPassword) add("password")
                if (UiTreeExtractor.shouldReportShowingHint(nodePkg, node.isEditable, isShowingHint)) {
                    add("showing_hint")
                }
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
        val (w, h) = getScreenSize()
        val path = gestureSamples(points, w, h)
        if (path.size < 2) return false
        var prevStroke: GestureDescription.StrokeDescription? = null
        for (i in 1..path.lastIndex) {
            val start = path[i - 1]
            val end = path[i]
            val segDur = (end.tMs - start.tMs).coerceIn(12L, 800L)
            val isLast = i == path.lastIndex
            val segPath = Path().apply {
                moveTo(start.x, start.y)
                lineTo(end.x, end.y)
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
        // Single continuous stroke: hold in place for holdMs, then optionally finish at target.
        // (Avoids split-stroke timing pitfalls where continueStroke with 0L short-circuits the hold.)
        val holdDur = holdMs.coerceIn(150L, 2500L)
        val totalDur = if (x1 != x2 || y1 != y2) holdDur + dragMs.coerceIn(50L, 2000L) else holdDur
        val path = Path().apply {
            moveTo(px1, py1)
            if (x1 != x2 || y1 != y2) {
                // Keep stationary during hold phase by inserting a near-duplicate point first.
                lineTo(px1 + 0.4f, py1 + 0.4f)
                val px2 = (x2.coerceIn(0, 1000) * w / 1000f).coerceIn(1f, (w - 1).toFloat())
                val py2 = (y2.coerceIn(0, 1000) * h / 1000f).coerceIn(1f, (h - 1).toFloat())
                lineTo(px2, py2)
            } else {
                // 0.5px stationary micro-segment keeps the finger down for the full duration.
                lineTo((px1 + 0.5f).coerceAtMost(w - 1f), (py1 + 0.5f).coerceAtMost(h - 1f))
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, totalDur, false)
        val single = GestureDescription.Builder().addStroke(stroke).build()
        android.util.Log.i("TouchLink", "[OCR_SEND] dispatchNormDrag start ($x1,$y1)->($x2,$y2) dur=${totalDur}ms")
        return dispatchGestureAsync(single)
    }

    /**
     * Sets text on the single visible primary WeChat bottom chat input field via ACTION_SET_TEXT
     * without requiring keyboard focus. Returns (ok, nodeTextAfterWrite, reasonTag).
     * Guard invariants: single primary WeChat window, no clone markers, non-password editable node
     * in bottom band, refuses to overwrite existing non-hint user draft.
     */
    fun setBottomChatInputText(text: String): Triple<Boolean, String, String> {
        val (screenW, screenH) = getScreenSize()
        if (!isDeviceInteractiveAndUnlocked()) return Triple(false, "", "screen_not_interactive")
        val collected = collectInteractiveWindows(screenW, screenH)
        val targets = ArrayList<AccessibilityNodeInfo>()
        val diagSamples = ArrayList<String>()
        try {
            if (collected.appWindows.size != 1 || collected.visibleMetas.size != 1) {
                return Triple(false, "", "multi_windows:${collected.visibleMetas.size}")
            }
            val meta = collected.visibleMetas.single()
            if (!WeChatInAppAccountDetector.isWeChatPackage(meta.pkg) ||
                meta.osWindowUserMatchPrimary == false ||
                WeChatInAppAccountDetector.hasCloneTitleMarker(meta.windowTitle)
            ) {
                return Triple(false, "", "not_primary_wechat")
            }
            val vr = Rect()
            var visited = 0
            fun visit(node: AccessibilityNodeInfo, depth: Int, inheritedPkg: String) {
                if (depth > 45 || visited > 2500) return
                visited++
                node.getBoundsInScreen(vr)
                val nodePkg = node.packageName?.toString()?.takeIf { it.isNotBlank() } ?: inheritedPkg
                // Prune only on the child's OWN non-empty bounds clearly outside the bottom chat bar band.
                val ownHasArea = vr.width() > 0 && vr.height() > 0
                val childInBottomBand = ownHasArea &&
                    (vr.bottom >= screenH * 0.55f) && (vr.top <= screenH * 0.995f)
                val mayDescend = !ownHasArea || childInBottomBand || depth <= 2
                if (mayDescend) {
                    val cls = node.className?.toString().orEmpty()
                    val supportsSetText = runCatching {
                        node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
                    }.getOrDefault(false)
                    val isInputCandidate = !node.isPassword &&
                        (node.isEditable || cls.contains("EditText", ignoreCase = true) || supportsSetText)
                    if (isInputCandidate && vr.top * 1000 / screenH > 220) {
                        val ny1 = if (screenH > 0) vr.top * 1000 / screenH else 0
                        val ny2 = if (screenH > 0) vr.bottom * 1000 / screenH else 0
                        val nx1 = if (screenW > 0) vr.left * 1000 / screenW else 0
                        val nx2 = if (screenW > 0) vr.right * 1000 / screenW else 0
                        val actIds = runCatching { node.actionList.map { it.id } }.getOrDefault(emptyList())
                        if (diagSamples.size < 12) {
                            diagSamples.add("cls=${cls.substringAfterLast('.')} b=[$nx1,$ny1,$nx2,$ny2] ed=${node.isEditable} set=$supportsSetText pkg=$nodePkg acts=$actIds txt=${node.text?.toString()?.take(12).orEmpty()} hint=${node.hintText?.toString()?.take(8).orEmpty()}")
                        }
                        if (nodePkg == WECHAT_PACKAGE && ny1 in 550..990 && ny2 >= 600 && nx2 >= 450 && (nx2 - nx1) >= 200) {
                            targets.add(AccessibilityNodeInfo.obtain(node))
                        }
                    }
                    val cnt = node.childCount
                    for (i in 0 until cnt) {
                        val c = node.getChild(i) ?: continue
                        try {
                            visit(c, depth + 1, nodePkg)
                        } finally {
                            @Suppress("DEPRECATION")
                            runCatching { c.recycle() }
                        }
                    }
                }
            }
            try {
                visit(collected.appWindows.single().root, 0, meta.pkg)
                if (targets.isEmpty()) {
                    val f = runCatching { rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
                    if (f != null) {
                        try {
                            f.getBoundsInScreen(vr)
                            val ny1 = vr.top * 1000 / screenH
                            if (!f.isPassword && ny1 in 550..990) {
                                targets.add(AccessibilityNodeInfo.obtain(f))
                                diagSamples.add("fallback FOCUS_INPUT b=[$vr] cls=${f.className} pkg=${f.packageName}")
                            }
                        } finally {
                            @Suppress("DEPRECATION")
                            runCatching { f.recycle() }
                        }
                    }
                }
            } finally {
                for (win in collected.appWindows) {
                    @Suppress("DEPRECATION")
                    runCatching { win.root.recycle() }
                }
            }
            android.util.Log.i("TouchLink", "[OCR_SEND] bottom input candidates=${targets.size} visited=$visited samples=$diagSamples")
            if (targets.size != 1) {
                return Triple(false, "", "editable_candidates:${targets.size}")
            }
            val target = targets[0]
            val cur = target.text?.toString().orEmpty()
            val isHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && target.isShowingHintText
            val hintStr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) target.hintText?.toString().orEmpty() else ""
            val curCompact = cur.replace(" ", "").trim()
            val isKnownPlaceholder = isHint ||
                (hintStr.isNotBlank() && cur == hintStr) ||
                curCompact in setOf("可按住转文字", "按住转文字", "发消息", "发送消息")
            if (cur.isNotEmpty() && !isKnownPlaceholder) {
                return Triple(false, cur, "existing_draft")
            }
            WeChatIsolationController.programmaticSearchTracker.armSetText(
                windowId = target.windowId,
                expectedText = text,
                nowMs = System.currentTimeMillis(),
            )
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val setArgs = android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
            if (!ok) WeChatIsolationController.programmaticSearchTracker.abortSetText()
            Thread.sleep(250L)
            if (inspectImeVisibleForReconcile()) {
                performGlobalNamedAction("back")
                Thread.sleep(380L)
            }
            val rawAfter = target.text?.toString().orEmpty()
            val rawAfterCompact = rawAfter.replace(" ", "").trim()
            val after = if (rawAfterCompact in setOf("可按住转文字", "按住转文字", "发消息", "发送消息")) "" else rawAfter
            android.util.Log.i("TouchLink", "[OCR_SEND] bottom ACTION_SET_TEXT ok=$ok afterLen=${after.length}")
            val afterCompact = after.replace(" ", "")
            val targetCompact = text.replace(" ", "")
            val matchesExact = after == text || afterCompact == targetCompact
            if (ok && after.isNotEmpty() && !matchesExact && afterCompact.length >= (targetCompact.length / 2)) {
                val clearArgs = android.os.Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                }
                target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
                return Triple(false, "", "set_text_partial_rolled_back")
            }
            return Triple(ok && (matchesExact || after.isEmpty()), after, if (ok) "set_text_ok" else "set_text_action_false")
        } finally {
            for (t in targets) runCatching { @Suppress("DEPRECATION") t.recycle() }
        }
    }

    /**
     * Reads bottom chat input EditText text if a unique primary WeChat bottom editable node exists.
     * Returns null when node tree does not expose a unique bottom editable field.
     */
    fun readBottomChatInputNodeText(): String? {
        val (screenW, screenH) = getScreenSize()
        val collected = collectInteractiveWindows(screenW, screenH)
        val found = ArrayList<String>()
        val vr = Rect()
        fun visit(node: AccessibilityNodeInfo, depth: Int, inheritedPkg: String) {
            if (depth > 45) return
            node.getBoundsInScreen(vr)
            val ownHasArea = vr.width() > 0 && vr.height() > 0
            val mayDescend = !ownHasArea || (vr.bottom >= screenH * 0.55f && vr.top <= screenH * 0.995f) || depth <= 2
            if (!mayDescend) return
            val nodePkg = node.packageName?.toString()?.takeIf { it.isNotBlank() } ?: inheritedPkg
            val cls = node.className?.toString().orEmpty()
            val supportsSetText = runCatching {
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
            }.getOrDefault(false)
            if (!node.isPassword && (node.isEditable || cls.contains("EditText", ignoreCase = true) || supportsSetText) && nodePkg == WECHAT_PACKAGE) {
                val r = vr
                val ny1 = if (screenH > 0) r.top * 1000 / screenH else 0
                if (ny1 in 550..990 && r.width() > 0) {
                    val t = node.text?.toString().orEmpty()
                    val isHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText
                    val hintStr = node.hintText?.toString().orEmpty()
                    found.add(if (isHint || (t.isNotEmpty() && t == hintStr)) "" else t)
                }
            }
            val cnt = node.childCount
            for (i in 0 until cnt) {
                val c = node.getChild(i) ?: continue
                try {
                    visit(c, depth + 1, nodePkg)
                } finally {
                    @Suppress("DEPRECATION")
                    runCatching { c.recycle() }
                }
            }
        }
        try {
            if (collected.appWindows.size == 1) {
                val pkg = runCatching { collected.appWindows.single().root.packageName?.toString() }.getOrNull().orEmpty()
                visit(collected.appWindows.single().root, 0, pkg)
            }
        } finally {
            for (win in collected.appWindows) {
                @Suppress("DEPRECATION")
                runCatching { win.root.recycle() }
            }
        }
        return if (found.size == 1) found[0] else null
    }

    /**
     * Searches primary WeChat popup/dialog windows (type WINDOW/TYPE_APPLICATION overlays owned by
     * com.tencent.mm) for a clickable "粘贴"/"Paste" label. Safe only when primary WeChat main window
     * is focused and no clone/unknown app window is visible. Returns norm center (x, y) or null.
     */
    fun findPasteMenuInWeChatWindows(): Pair<Int, Int>? {
        val (screenW, screenH) = getScreenSize()
        val winList = runCatching { windows }.getOrNull().orEmpty()
        var pastePos: Pair<Int, Int>? = null
        var mainWechatFocused = false
        for (w in winList) {
            if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            val r = runCatching { w.root }.getOrNull() ?: continue
            try {
                val pkg = r.packageName?.toString().orEmpty()
                if (WeChatInAppAccountDetector.isWeChatPackage(pkg) && w.type == AccessibilityWindowInfo.TYPE_APPLICATION && w.isFocused) {
                    mainWechatFocused = true
                }
                if (!WeChatInAppAccountDetector.isWeChatPackage(pkg)) continue
                if (WeChatInAppAccountDetector.hasCloneTitleMarker(w.title?.toString().orEmpty())) continue
                val labels = ArrayList<AccessibilityNodeInfo>()
                fun visit(n: AccessibilityNodeInfo, depth: Int) {
                    if (depth > 30 || labels.isNotEmpty()) return
                    val txt = n.text?.toString()?.replace(" ", "")?.trim().orEmpty()
                    val desc = n.contentDescription?.toString()?.replace(" ", "")?.trim().orEmpty()
                    val matched = ((txt.contains("粘贴") || desc.contains("粘贴")) &&
                        !txt.contains("粘贴为") && !txt.contains("粘贴到")) ||
                        txt.equals("Paste", ignoreCase = true) || desc.equals("Paste", ignoreCase = true)
                    if (matched) {
                        labels.add(n)
                        return
                    }
                    val cnt = n.childCount
                    for (i in 0 until cnt) {
                        val c = n.getChild(i) ?: continue
                        try {
                            visit(c, depth + 1)
                        } finally {
                            @Suppress("DEPRECATION")
                            runCatching { c.recycle() }
                        }
                    }
                }
                visit(r, 0)
                if (labels.isNotEmpty() && pastePos == null) {
                    val target = labels[0]
                    val rr = Rect()
                    target.getBoundsInScreen(rr)
                    val cx = ((rr.left + rr.right) / 2).coerceIn(0, screenW)
                    val cy = ((rr.top + rr.bottom) / 2).coerceIn(0, screenH)
                    if (rr.width() > 0 && rr.height() > 0) {
                        pastePos = (cx * 1000 / screenW) to (cy * 1000 / screenH)
                        android.util.Log.i("TouchLink", "[OCR_SEND] found 粘贴 via a11y window bounds=$rr pos=$pastePos")
                    }
                }
                for (l in labels) @Suppress("DEPRECATION") runCatching { l.recycle() }
            } finally {
                @Suppress("DEPRECATION")
                runCatching { r.recycle() }
            }
        }
        return if (mainWechatFocused) pastePos else null
    }

    /**
     * Performs ACTION_PASTE directly on the single bottom chat EditText of primary WeChat.
     * Runs inside WeChat's own view so clipboard read permission is governed by WeChat focus.
     */
    fun pasteClipboardToBottomChatInput(): Boolean {
        val (screenW, screenH) = getScreenSize()
        val collected = collectInteractiveWindows(screenW, screenH)
        val targets = ArrayList<AccessibilityNodeInfo>()
        val vr = Rect()
        fun visit(node: AccessibilityNodeInfo, depth: Int, inheritedPkg: String) {
            if (depth > 45) return
            node.getBoundsInScreen(vr)
            val ownHasArea = vr.width() > 0 && vr.height() > 0
            val mayDescend = !ownHasArea || (vr.bottom >= screenH * 0.55f && vr.top <= screenH * 0.995f) || depth <= 2
            if (!mayDescend) return
            val nodePkg = node.packageName?.toString()?.takeIf { it.isNotBlank() } ?: inheritedPkg
            val cls = node.className?.toString().orEmpty()
            val supportsPaste = runCatching {
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_PASTE }
            }.getOrDefault(false)
            val supportsSetText = runCatching {
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
            }.getOrDefault(false)
            if (!node.isPassword && (node.isEditable || cls.contains("EditText", ignoreCase = true) || supportsPaste || supportsSetText) && nodePkg == WECHAT_PACKAGE) {
                val r = vr
                val ny1 = if (screenH > 0) r.top * 1000 / screenH else 0
                if (ny1 >= 550 && ny1 <= 990 && r.width() > screenW * 0.25) {
                    targets.add(AccessibilityNodeInfo.obtain(node))
                }
            }
            val cnt = node.childCount
            for (i in 0 until cnt) {
                val c = node.getChild(i) ?: continue
                try {
                    visit(c, depth + 1, nodePkg)
                } finally {
                    @Suppress("DEPRECATION")
                    runCatching { c.recycle() }
                }
            }
        }
        try {
            if (collected.appWindows.size != 1) return false
            val pkg = runCatching { collected.appWindows.single().root.packageName?.toString() }.getOrNull().orEmpty()
            visit(collected.appWindows.single().root, 0, pkg)
            if (targets.size != 1) return false
            val t = targets[0]
            val ok = t.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            android.util.Log.i("TouchLink", "[OCR_SEND] bottom ACTION_PASTE ok=$ok")
            return ok
        } finally {
            for (t in targets) @Suppress("DEPRECATION") runCatching { t.recycle() }
            for (win in collected.appWindows) {
                @Suppress("DEPRECATION")
                runCatching { win.root.recycle() }
            }
        }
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

    internal suspend fun dispatchGestureAsync(gesture: GestureDescription): Boolean =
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
        val guardDecision = evaluateLiveGuardForCapture()
        if (!guardDecision.allowed) {
            AgentRuntime.log("ISO", "[${guardDecision.errorCode}] 拦截无障碍截屏")
            return ScreenshotCaptureResult(null, "blocked_wechat_isolation", blocked = true)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ScreenshotCaptureResult(null, "a11y_unsupported", false)
        }
        val nowBeforeShot = System.currentTimeMillis()
        val causalMinMs = com.touchlink.android.capture.CausalFrameGate.minRequiredFrameTimeMs()
        val causalDelayMs = (causalMinMs - nowBeforeShot).coerceIn(0L, 400L)
        val elapsed = nowBeforeShot - lastScreenshotTimeMs
        val throttleDelayMs = if (elapsed in 0..1080L) 1080L - elapsed else 0L
        val waitMs = max(causalDelayMs, throttleDelayMs)
        if (waitMs > 0L) {
            delay(waitMs)
        }
        val guardAfterThrottle = evaluateLiveGuardForCapture()
        if (!guardAfterThrottle.allowed) {
            AgentRuntime.log("ISO", "[${guardAfterThrottle.errorCode}] 拦截无障碍截屏")
            return ScreenshotCaptureResult(null, "blocked_wechat_isolation", blocked = true)
        }
        suspend fun captureOnceHidden(): ScreenshotCaptureResult {
            val captured = if (overlayGate != null) {
                overlayGate.withOverlayTemporarilyHidden {
                    val preShot = evaluateLiveGuardForCapture()
                    if (!preShot.allowed) {
                        AgentRuntime.log("ISO", "[${preShot.errorCode}] 拦截无障碍截屏")
                        ScreenshotCaptureResult(null, "blocked_wechat_isolation", blocked = true)
                    } else {
                        takeScreenshotOnce(quality, maxDim, somNodes)
                    }
                }
            } else {
                val preShot = evaluateLiveGuardForCapture()
                if (!preShot.allowed) {
                    AgentRuntime.log("ISO", "[${preShot.errorCode}] 拦截无障碍截屏")
                    ScreenshotCaptureResult(null, "blocked_wechat_isolation", blocked = true)
                } else {
                    takeScreenshotOnce(quality, maxDim, somNodes)
                }
            }
            val postShot = evaluateLiveGuardForCapture()
            if (!postShot.allowed) {
                AgentRuntime.log("ISO", "[${postShot.errorCode}] 截屏后复核不通过，已丢弃画面")
                return ScreenshotCaptureResult(null, "blocked_wechat_isolation", blocked = true)
            }
            return captured
        }
        val first = captureOnceHidden()
        if (first.blocked) return first
        if (first.source == "a11y_throttled") {
            delay(1100L)
            val guardRetry = evaluateLiveGuardForCapture()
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
                                        capturedAtMs = System.currentTimeMillis(),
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

    /**
     * Captures the full display via AccessibilityService.takeScreenshot for locating WeChat's own
     * paste context menu (which is rendered in a child PopupWindow window, invisible to single-window
     * windowId screenshots). Security invariants preserved:
     * - screen unlocked and interactive
     * - guard engine still reports PRIMARY_VERIFIED and allowed
     * - current foreground app package is still com.tencent.mm (no other app in front)
     * - IME keyboard not visible
     * - no unexpected non-WeChat overlay occluding the screen
     * WeChat's own small PopupWindow is allowed during this narrow lookup.
     */
    inner class TouchLinkEditorInputMethod(service: AccessibilityService) : InputMethod(service) {
        @Volatile
        var generation: Long = 0L
            private set

        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            generation += 1
            android.util.Log.i(
                "TouchLink",
                "[A11Y_IME] onStartInput pkg=${attribute?.packageName} restarting=$restarting gen=$generation",
            )
        }

        override fun onFinishInput() {
            super.onFinishInput()
            generation += 1
            android.util.Log.i("TouchLink", "[A11Y_IME] onFinishInput gen=$generation")
        }
    }

    private val touchLinkImeSession = TouchLinkEditorInputMethod(this)

    override fun onCreateInputMethod(): InputMethod {
        android.util.Log.i("TouchLink", "[A11Y_IME] onCreateInputMethod called by framework")
        return touchLinkImeSession
    }

    private fun readFocusedSurroundingSliceOrNull(beforeLen: Int, afterLen: Int): ImeCommitPolicy.SurroundingSlice? {
        if (Build.VERSION.SDK_INT < 33) return null
        val im = inputMethod as? TouchLinkEditorInputMethod ?: return null
        if (!im.currentInputStarted) return null
        val conn = im.currentInputConnection ?: return null
        return try {
            val st = conn.getSurroundingText(beforeLen, afterLen, 0) ?: return null
            if (st.selectionStart != st.selectionEnd) return null
            ImeCommitPolicy.parseSurroundingSlice(st.text?.toString(), st.offset, st.selectionStart)
        } catch (_: Throwable) {
            null
        }
    }

    private fun sendImeKeyToFocusedInput(keyCode: Int) {
        if (Build.VERSION.SDK_INT < 33) return
        val im = inputMethod as? TouchLinkEditorInputMethod ?: return
        val conn = im.currentInputConnection ?: return
        runCatching { conn.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, keyCode)) }
        runCatching { conn.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, keyCode)) }
    }

    /**
     * Commits [text] directly into the currently focused editor through Android 13+ accessibility
     * InputMethod pipe (FLAG_INPUT_METHOD_EDITOR). Does not replace the on-screen keyboard.
     * Verifies via getSurroundingText when editor provides it.
     */
    suspend fun readFocusedLeftOfCaret(): String? = withContext(Dispatchers.Main) {
        val slice = readFocusedSurroundingSliceOrNull(4096, 512) ?: return@withContext null
        if (!ImeCommitPolicy.sliceCoversFullLeftOfCaret(slice)) return@withContext null
        return@withContext slice.leftOfCaret
    }

    enum class FocusedInputCheck {
        EXACT_MATCH,
        MISMATCH,
        UNAVAILABLE,
    }

    suspend fun inspectFocusedInputMatch(expected: String): FocusedInputCheck = withContext(Dispatchers.Main) {
        if (Build.VERSION.SDK_INT < 33) return@withContext FocusedInputCheck.UNAVAILABLE
        val im = inputMethod as? TouchLinkEditorInputMethod ?: return@withContext FocusedInputCheck.UNAVAILABLE
        if (!im.currentInputStarted) return@withContext FocusedInputCheck.UNAVAILABLE
        val conn = im.currentInputConnection ?: return@withContext FocusedInputCheck.UNAVAILABLE
        val pkg = im.currentInputEditorInfo?.packageName
        if (!pkg.isNullOrBlank() && pkg != WECHAT_PACKAGE) return@withContext FocusedInputCheck.MISMATCH
        return@withContext try {
            val st = conn.getSurroundingText(16384, 16384, 0)
                ?: return@withContext FocusedInputCheck.UNAVAILABLE
            if (st.selectionStart != st.selectionEnd) return@withContext FocusedInputCheck.MISMATCH
            val slice = ImeCommitPolicy.parseSurroundingSlice(st.text?.toString(), st.offset, st.selectionStart)
                ?: return@withContext FocusedInputCheck.MISMATCH
            if (ImeCommitPolicy.isExactSurroundingMatch(slice, expected)) {
                FocusedInputCheck.EXACT_MATCH
            } else {
                FocusedInputCheck.MISMATCH
            }
        } catch (_: Throwable) {
            FocusedInputCheck.UNAVAILABLE
        }
    }

    suspend fun focusedInputExactlyMatches(expected: String): Boolean =
        inspectFocusedInputMatch(expected) == FocusedInputCheck.EXACT_MATCH

    suspend fun clearFocusedInputAndVerify(expected: String, stillOwned: () -> Boolean): Boolean =
        withContext(Dispatchers.Main) {
            if (Build.VERSION.SDK_INT < 33 || expected.isBlank()) return@withContext false
            val im = inputMethod as? TouchLinkEditorInputMethod ?: return@withContext false
            val generation = im.generation
            val conn = im.currentInputConnection ?: return@withContext false
            if (!focusedInputExactlyMatches(expected) || !stillOwned() || generation != im.generation) {
                return@withContext false
            }
            // A failed or unreadable recheck must never trigger another delete.
            conn.deleteSurroundingText(expected.length, 0)
            delay(250L)
            generation == im.generation && stillOwned() && focusedInputExactlyMatches("")
        }

    suspend fun commitTextToFocusedInput(
        text: String,
        clearExisting: Boolean = false,
        requireEmpty: Boolean = false,
        stillOwned: () -> Boolean = { true },
    ): JSONObject = withContext(Dispatchers.Main) {
        val res = JSONObject()
        if (Build.VERSION.SDK_INT < 33) {
            return@withContext res.put("ok", false).put("reason", "api_below_33")
        }
        val im = inputMethod as? TouchLinkEditorInputMethod
        if (im == null) {
            return@withContext res.put("ok", false).put("reason", "input_method_null")
        }
        val conn = im.currentInputConnection
        val started = im.currentInputStarted
        val pkg = im.currentInputEditorInfo?.packageName
        android.util.Log.i(
            "TouchLink",
            "[A11Y_IME] commitTextToFocusedInput started=$started pkg=$pkg connNull=${conn == null} textLen=${text.length}",
        )
        if (!started || conn == null) {
            return@withContext res.put("ok", false).put("reason", "input_not_started").put("started", started).put("pkg", pkg ?: "")
        }
        if (pkg != null && pkg.isNotBlank() && pkg != WECHAT_PACKAGE) {
            return@withContext res.put("ok", false).put("reason", "focused_pkg_not_wechat").put("pkg", pkg)
        }
        res.put("commitInvoked", false).put("committed", false).put("commitStateUnknown", false)
            .put("clearInvoked", false).put("verifiedBySurrounding", false)
        var commitInvoked = false
        var clearInvoked = false
        try {
            val genBefore = im.generation
            fun sameEditor() = genBefore == im.generation && im.currentInputStarted && stillOwned() &&
                (!(requireEmpty || clearExisting) || im.currentInputEditorInfo?.packageName == WECHAT_PACKAGE)
            if (!sameEditor()) return@withContext res.put("ok", false).put("reason", "editor_changed")
            if (requireEmpty) {
                // Before BACK we need positive evidence that no hidden draft or selection exists.
                if (!focusedInputExactlyMatches("")) {
                    return@withContext res.put("ok", false).put("reason", "existing_input_not_proven_empty")
                }
            } else if (clearExisting) {
                val (left, right) = ImeCommitPolicy.searchClearLengths(readFocusedSurroundingSliceOrNull(8192, 8192))
                    ?: return@withContext res.put("ok", false).put("reason", "search_input_unreadable")
                if (left + right > 0) {
                    if (!sameEditor()) return@withContext res.put("ok", false).put("reason", "editor_changed")
                    clearInvoked = true
                    res.put("clearInvoked", true)
                    conn.deleteSurroundingText(left, right)
                    delay(200L)
                    if (!sameEditor() || !focusedInputExactlyMatches("")) {
                        return@withContext res.put("ok", false).put("reason", "clear_existing_incomplete")
                    }
                }
            }
            if (!sameEditor()) return@withContext res.put("ok", false).put("reason", "editor_changed").put("genChanged", im.generation != genBefore)
            commitInvoked = true
            res.put("commitInvoked", true).put("committed", true).put("commitStateUnknown", true)
            conn.commitText(text, 1, null)
            delay(450L)
            val slice = readFocusedSurroundingSliceOrNull(8192, 8192)
            val genChanged = im.generation != genBefore
            val verified = sameEditor() && ImeCommitPolicy.isExactSurroundingMatch(slice, text)
            val leftText = slice?.leftOfCaret
            android.util.Log.i(
                "TouchLink",
                "[A11Y_IME] commit result: genChanged=" + genChanged +
                    " verifiedBySurrounding=" + verified +
                    " leftLen=" + (leftText?.length ?: -1) +
                    " rightLen=" + (slice?.rightOfCaret?.length ?: -1) +
                    " offset=" + (slice?.offset ?: -99) +
                    " sliceLen=" + (slice?.text?.length ?: -1),
            )
            return@withContext res
                .put("ok", true)
                .put("committed", true)
                .put("commitInvoked", commitInvoked)
                .put("commitStateUnknown", !verified)
                .put("clearInvoked", clearInvoked)
                .put("genChanged", genChanged)
                .put("verifiedBySurrounding", verified)
                .put("surroundingText", leftText ?: "")
                .put("selectionStart", leftText?.length ?: -1)
                .put("pkg", pkg ?: "")
        } catch (ce: kotlinx.coroutines.CancellationException) {
            res.put("ok", false).put("commitInvoked", commitInvoked)
                .put("committed", commitInvoked || clearInvoked)
                .put("commitStateUnknown", commitInvoked || clearInvoked)
                .put("reason", "cancelled")
            throw ce
        } catch (t: Throwable) {
            android.util.Log.w("TouchLink", "[A11Y_IME] commitText failed: ${t.message}")
            return@withContext res.put("ok", false)
                .put("commitInvoked", commitInvoked)
                .put("committed", commitInvoked || clearInvoked)
                .put("commitStateUnknown", commitInvoked || clearInvoked)
                .put("clearInvoked", clearInvoked)
                .put("reason", "exception:" + (t.message ?: t.javaClass.simpleName))
        }
    }

    private fun isEditorConnectedForPackage(pkg: String): Boolean {
        if (pkg.isBlank()) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        val im = inputMethod as? TouchLinkEditorInputMethod ?: return false
        if (!im.currentInputStarted || im.currentInputConnection == null) return false
        val info = im.currentInputEditorInfo ?: return false
        val editorPkg = info.packageName?.trim().orEmpty()
        return editorPkg == pkg && !isPasswordInputType(info.inputType)
    }

    /**
     * Checks strict single-window ownership for third-party app operations:
     * requires unlocked interactive screen, one focused & active TYPE_APPLICATION window
     * on default display owned by [expectedPkg], and no other focused/active/overlay windows.
     */
    internal fun hasSingleFocusedAppWindow(expectedPkg: String, expectedWindowId: Int = -1): Boolean {
        if (expectedPkg.isBlank() || !isDeviceInteractiveAndUnlocked()) return false
        val winList = runCatching { windows }.getOrNull() ?: return false
        try {
            var target: AccessibilityWindowInfo? = null
            for (w in winList) {
                if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    if (target != null) return false
                    target = w
                }
            }
            val appWin = target ?: return false
            if (!appWin.isFocused || !appWin.isActive) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && appWin.displayId != Display.DEFAULT_DISPLAY) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && appWin.isInPictureInPictureMode) return false
            if (expectedWindowId > 0 && appWin.id != expectedWindowId) return false
            val root = runCatching { appWin.root }.getOrNull() ?: return false
            val rootMatches = try {
                root.packageName?.toString()?.trim() == expectedPkg && root.windowId == appWin.id
            } finally {
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            }
            if (!rootMatches) return false
            val appRect = Rect().also { appWin.getBoundsInScreen(it) }
            val otherRect = Rect()
            for (w in winList) {
                if (w.id == appWin.id) continue
                if (w.isFocused || w.isActive) return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && w.isInPictureInPictureMode) return false
                if (w.layer > appWin.layer && w.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    if (w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                        w.type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER ||
                        w.type < 0
                    ) {
                        return false
                    }
                    w.getBoundsInScreen(otherRect)
                    if (!appRect.isEmpty && Rect.intersects(otherRect, appRect)) {
                        val otherRoot = runCatching { w.root }.getOrNull()
                        val otherRootPkg = try {
                            otherRoot?.packageName?.toString()?.trim().orEmpty()
                        } finally {
                            @Suppress("DEPRECATION")
                            runCatching { otherRoot?.recycle() }
                        }
                        val isPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && w.isInPictureInPictureMode
                        val benign = isBenignNonOccludingSystemWindow(
                            windowType = w.type,
                            isFocused = w.isFocused,
                            isActive = w.isActive,
                            isPip = isPip,
                            rootPkg = otherRootPkg,
                            otherLeft = otherRect.left,
                            otherTop = otherRect.top,
                            otherRight = otherRect.right,
                            otherBottom = otherRect.bottom,
                            appLeft = appRect.left,
                            appTop = appRect.top,
                            appRight = appRect.right,
                            appBottom = appRect.bottom,
                        )
                        if (!benign) return false
                    }
                }
            }
            return true
        } finally {
            for (w in winList) {
                @Suppress("DEPRECATION")
                runCatching { w.recycle() }
            }
        }
    }

    /**
     * Pre-flight guard before dispatching hardware HID text/key events.
     * Prevents first-key writes into restricted boxes (no InputConnection), password/sensitive fields,
     * occluded editors, or switched/multi-window states.
     */
    internal fun checkHardwareTextTarget(requireInputConnection: Boolean): String? {
        if (!isDeviceInteractiveAndUnlocked()) return "screen_locked"
        val livePkg = _currentPackage.value.trim()
        if (livePkg in SafetyGate.PASSWORD_MANAGER_PACKAGES || livePkg == OWN_PACKAGE) {
            return "protected_package"
        }
        val winList = runCatching { windows }.getOrNull() ?: return "window_context_changed"
        try {
            var target: AccessibilityWindowInfo? = null
            for (w in winList) {
                if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    if (target != null) return "window_context_changed"
                    target = w
                }
            }
            val appWin = target ?: return "window_context_changed"
            if (!appWin.isFocused || !appWin.isActive) return "window_context_changed"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && appWin.displayId != Display.DEFAULT_DISPLAY) {
                return "window_context_changed"
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && appWin.isInPictureInPictureMode) {
                return "window_context_changed"
            }
            for (w in winList) {
                if (w.id == appWin.id) continue
                if (w.isFocused || w.isActive) return "window_context_changed"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && w.isInPictureInPictureMode) {
                    return "window_context_changed"
                }
            }
            val root = runCatching { appWin.root }.getOrNull()
            val rootPkg = try {
                root?.packageName?.toString()?.trim().orEmpty()
            } finally {
                @Suppress("DEPRECATION")
                runCatching { root?.recycle() }
            }
            if (rootPkg.isBlank() || (livePkg.isNotBlank() && rootPkg != livePkg)) {
                return "window_context_changed"
            }
            if (rootPkg in SafetyGate.PASSWORD_MANAGER_PACKAGES || rootPkg == OWN_PACKAGE) {
                return "protected_package"
            }

            val focused = findFocusedEditableNode()
            if (focused != null) {
                try {
                    if (focused.isPassword || isPasswordInputType(focused.inputType)) return "a11y_password_field"
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && focused.isAccessibilityDataSensitive) {
                        return "a11y_sensitive_field"
                    }
                    if (!focused.isEnabled || !focused.isVisibleToUser || !focused.isFocused || !focused.isEditable) {
                        return "editor_not_ready"
                    }
                    val nodePkg = focused.packageName?.toString()?.trim().orEmpty()
                    if (nodePkg != rootPkg || focused.windowId != appWin.id) return "window_context_changed"
                    val bounds = Rect().also { focused.getBoundsInScreen(it) }
                    if (bounds.isEmpty) return "editor_not_ready"
                    val otherRect = Rect()
                    for (w in winList) {
                        if (w.id == appWin.id) continue
                        if (w.layer > appWin.layer && w.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                            if (w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY || w.type < 0) {
                                return "editor_occluded"
                            }
                            w.getBoundsInScreen(otherRect)
                            if (Rect.intersects(otherRect, bounds)) return "editor_occluded"
                        }
                    }
                    if (requireInputConnection &&
                        !WeChatInAppAccountDetector.isWeChatPackage(nodePkg) &&
                        !isEditorConnectedForPackage(nodePkg)
                    ) {
                        return "restricted_editor_no_connection"
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    runCatching { focused.recycle() }
                }
            } else if (requireInputConnection &&
                !WeChatInAppAccountDetector.isWeChatPackage(rootPkg) &&
                !isEditorConnectedForPackage(rootPkg)
            ) {
                return "restricted_editor_no_connection"
            }
            return null
        } finally {
            for (w in winList) {
                @Suppress("DEPRECATION")
                runCatching { w.recycle() }
            }
        }
    }

    /**
     * General third-party app text injection via Android 13+ Accessibility InputMethod (FLAG_INPUT_METHOD_EDITOR).
     * Never writes to WeChat (which uses dedicated verified WeChat input guards) or password managers.
     */
    suspend fun commitTextForGeneralApp(
        text: String,
        clearFirst: Boolean = true,
        submit: Boolean = false,
    ): Boolean? = withContext(Dispatchers.Main) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@withContext false
        val im = inputMethod as? TouchLinkEditorInputMethod ?: return@withContext false
        if (!im.currentInputStarted) return@withContext false
        val conn = im.currentInputConnection ?: return@withContext false
        val editor = im.currentInputEditorInfo ?: return@withContext false
        val pkg = editor.packageName?.trim().orEmpty()
        if (!isGeneralEditor(pkg, editor.inputType)) return@withContext null
        val startWinVersion = windowContextVersion
        if (!hasSingleFocusedAppWindow(pkg)) return@withContext null
        fun stillFocused() = im.currentInputStarted && im.currentInputEditorInfo === editor &&
            pkg == _currentPackage.value && windowContextVersion == startWinVersion &&
            hasSingleFocusedAppWindow(pkg)
        var attempted = false
        try {
            val before = readFocusedSurroundingSliceOrNull(4096, 4096)
            if (clearFirst) {
                if (before == null || !ImeCommitPolicy.sliceCoversFullLeftOfCaret(before) ||
                    before.rightOfCaret.length >= 4096
                ) return@withContext false
                if (before.text.isNotEmpty()) {
                    if (!stillFocused()) return@withContext null
                    attempted = true
                    conn.deleteSurroundingText(before.leftOfCaret.length, before.rightOfCaret.length)
                    delay(60L)
                    if (!stillFocused() || readFocusedSurroundingSliceOrNull(4096, 4096)?.text != "") {
                        return@withContext null
                    }
                }
            }
            if (!stillFocused()) return@withContext null
            attempted = true
            conn.commitText(text, 1, null)
            delay(120L)
            if (!stillFocused()) return@withContext null
            val after = readFocusedSurroundingSliceOrNull(4096, 4096)
            val expected = if (clearFirst) text else before?.let { it.leftOfCaret + text + it.rightOfCaret }
            if (expected == null || after?.text != expected) return@withContext null
            if (submit && !submitViaInputMethod()) null else true
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            if (attempted) null else false
        }
    }

    private fun isGeneralEditor(pkg: String, inputType: Int): Boolean =
        pkg.isNotBlank() && pkg == _currentPackage.value &&
            !WeChatInAppAccountDetector.isWeChatPackage(pkg) && pkg !in SafetyGate.PASSWORD_MANAGER_PACKAGES &&
            !isPasswordInputType(inputType)

    /** Submits the currently focused non-WeChat editor via Accessibility InputMethod performEditorAction / Enter. */
    suspend fun submitViaInputMethod(): Boolean = withContext(Dispatchers.Main) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@withContext false
        val im = inputMethod as? TouchLinkEditorInputMethod ?: return@withContext false
        if (!im.currentInputStarted) return@withContext false
        val conn = im.currentInputConnection ?: return@withContext false
        val editorInfo = im.currentInputEditorInfo
        val pkg = editorInfo?.packageName?.trim().orEmpty()
        if (editorInfo == null || !isGeneralEditor(pkg, editorInfo.inputType)) return@withContext false
        if (!hasSingleFocusedAppWindow(pkg)) return@withContext false
        return@withContext try {
            val actionId = (editorInfo?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
            if (actionId != EditorInfo.IME_ACTION_NONE && actionId != EditorInfo.IME_ACTION_UNSPECIFIED) {
                conn.performEditorAction(actionId)
            } else {
                sendImeKeyToFocusedInput(android.view.KeyEvent.KEYCODE_ENTER)
            }
            true
        } catch (_: Throwable) {
            false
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

    internal data class UnreadEvidenceWindowCrops(
        val fullWidthPx: Int,
        val fullHeightPx: Int,
        val topBandBottomPx: Int,
        val bottomBandTopPx: Int,
        val topCropBitmap: Bitmap,
        val bottomCropBitmap: Bitmap,
        val bottomPixels: IntArray,
    ) {
        private val bottomCropH: Int get() = (fullHeightPx - bottomBandTopPx).coerceAtLeast(1)
        private val recycled = AtomicBoolean(false)

        fun readBottomPixel(px: Int, py: Int): Int {
            if (px !in 0 until fullWidthPx) return 0
            val localY = py - bottomBandTopPx
            if (localY !in 0 until bottomCropH) return 0
            val idx = localY * fullWidthPx + px
            return if (idx in bottomPixels.indices) bottomPixels[idx] else 0
        }

        fun recycle() {
            if (!recycled.compareAndSet(false, true)) return
            if (!topCropBitmap.isRecycled) runCatching { topCropBitmap.recycle() }
            if (!bottomCropBitmap.isRecycled) runCatching { bottomCropBitmap.recycle() }
        }
    }

    internal fun hasWindowScreenshotCapability(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val caps = runCatching { serviceInfo?.capabilities ?: 0 }.getOrDefault(0)
        return (caps and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) != 0
    }

    internal fun inspectUnreadEvidenceEnvironmentSnapshot(
        wsSessionActive: Boolean,
        personalJwtExpired: Boolean,
        activeTaskRunning: Boolean,
        hasActiveMediaProjection: Boolean,
        nowMs: Long = WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS,
    ): WeChatListUnreadEvidenceAnalyzer.UnreadEvidenceEnvironmentSnapshot {
        val (screenW, screenH) = getScreenSize()
        val inspected = inspectWindowsInternal(screenW, screenH, retainRoots = false)
        val winList = runCatching { windows }.getOrNull().orEmpty()
        var unexpectedNonWeChatOverlay = false
        for (w in winList) {
            val rect = Rect()
            w.getBoundsInScreen(rect)
            val hasVisibleBounds = rect.width() > 0 && rect.height() > 0 &&
                rect.right > 0 && rect.bottom > 0 &&
                rect.left < screenW && rect.top < screenH
            val title = w.title?.toString()?.trim().orEmpty()
            val rootNode = runCatching { w.root }.getOrNull()
            val rPkg = rootNode?.packageName?.toString()?.trim().orEmpty()
            @Suppress("DEPRECATION")
            runCatching { rootNode?.recycle() }
            when (w.type) {
                AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> {
                    unexpectedNonWeChatOverlay = true
                }
                AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY -> {
                    if (hasVisibleBounds && rPkg != OWN_PACKAGE) {
                        unexpectedNonWeChatOverlay = true
                    }
                }
                AccessibilityWindowInfo.TYPE_APPLICATION -> {
                    if (hasVisibleBounds && rPkg == OWN_PACKAGE) {
                        unexpectedNonWeChatOverlay = true
                    }
                }
                else -> {
                    if (w.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                        hasVisibleBounds &&
                        rPkg != OWN_PACKAGE
                    ) {
                        if (rPkg == "com.android.systemui") {
                            if (WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(windowTitle = title)) {
                                unexpectedNonWeChatOverlay = true
                            }
                        } else if (rPkg.isNotEmpty() || WeChatInAppAccountDetector.hasCloneTitleMarker(title)) {
                            unexpectedNonWeChatOverlay = true
                        }
                    }
                }
            }
        }

        val engineState = WeChatIsolationController.engine.snapshotUnreadEvidenceEngineState(nowMs)
        val diagNowMs = if (nowMs == WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS) System.currentTimeMillis() else nowMs
        val diagState = AgentRuntime.resolveEffectiveUnreadReconcileDiag(
            a11yConnected = connected.value && instance != null,
            nowMs = diagNowMs,
        )
        val bindingEpoch = AgentRuntime.captureUnreadReconcileBindingEpoch()
        val singleWinId = inspected.visibleMetas.singleOrNull()?.windowId ?: -1
        val observedAct = if (singleWinId > 0) {
            getObservedWeChatActivityForWindow(singleWinId).ifBlank { engineState.currentActivity }
        } else {
            engineState.currentActivity
        }
        return WeChatListUnreadEvidenceAnalyzer.UnreadEvidenceEnvironmentSnapshot(
            a11yEnabled = connected.value && instance != null,
            diagState = diagState,
            currentBindingEpoch = bindingEpoch,
            screenUnlocked = isDeviceInteractiveAndUnlocked(),
            wsSessionActive = wsSessionActive,
            personalJwtExpired = personalJwtExpired,
            activeTaskRunning = activeTaskRunning,
            hasActiveOcrConsent = engineState.hasOcrConsentSuspension,
            hasActiveMediaProjection = hasActiveMediaProjection,
            hasActiveContinuity = engineState.hasContinuityVerification,
            hasActiveInputting = engineState.hasActiveInputting,
            imeVisible = inspected.imeVisible,
            expectedBoundWechatId = engineState.boundWechatId,
            verifiedPrimaryWechatId = engineState.verifiedPrimaryWechatId,
            freshPrimaryProof = engineState.freshPrimaryProof,
            guardAllowed = engineState.decision.allowed,
            guardSource = engineState.currentSource,
            guardInAppVerified = engineState.decision.inAppAccountVerified,
            guardObservedWechatId = engineState.decision.observedWechatId,
            inAppAccountSwitched = engineState.inAppAccountSwitched,
            cloneOrChooserActive = engineState.cloneOrChooserActive,
            visibleWindows = inspected.visibleMetas,
            hasUnexpectedNonWeChatOverlay = unexpectedNonWeChatOverlay,
            observedActivity = observedAct,
        )
    }

    /**
     * Captures ONLY the specified verified primary WeChat window via official Android 14+
     * AccessibilityService.takeScreenshotOfWindow(windowId, ...).
     * Never falls back to full-display capture, never downgrades, never bypasses secure flags,
     * and extracts ONLY small top and bottom strips in memory before releasing hardware/full buffers.
     */
    internal suspend fun capturePrimaryWeChatWindowForUnreadEvidence(
        expectedWindowId: Int,
        overlayGate: CaptureOverlayGate? = null,
        beforeShotCheck: () -> Boolean,
    ): Pair<WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason?, UnreadEvidenceWindowCrops?> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.UNSUPPORTED_OS_VERSION to null
        }
        if (!hasWindowScreenshotCapability()) {
            return WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.CAPABILITY_DENIED to null
        }
        if (expectedWindowId <= 0) {
            return WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.WINDOW_OR_FOCUS_CHANGED to null
        }
        fun isLayoutSupportedPreShot(): Boolean {
            val (screenW, screenH) = getScreenSize()
            if (WeChatListUnreadEvidenceAnalyzer.computeBandSlices(screenW, screenH) == null) {
                return false
            }
            val winList = runCatching { windows }.getOrNull().orEmpty()
            val targetWin = winList.firstOrNull { it.id == expectedWindowId }
            if (targetWin != null) {
                val rect = Rect()
                targetWin.getBoundsInScreen(rect)
                if (WeChatListUnreadEvidenceAnalyzer.computeBandSlices(rect.width(), rect.height()) == null) {
                    return false
                }
            }
            return true
        }
        if (!isLayoutSupportedPreShot()) {
            return WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.UNSUPPORTED_LAYOUT_OR_ORIENTATION to null
        }
        val nowBeforeShot = System.currentTimeMillis()
        val causalMinMs = com.touchlink.android.capture.CausalFrameGate.minRequiredFrameTimeMs()
        val causalDelayMs = (causalMinMs - nowBeforeShot).coerceIn(0L, 400L)
        val elapsed = nowBeforeShot - lastScreenshotTimeMs
        val throttleDelayMs = if (elapsed in 0..1080L) 1080L - elapsed else 0L
        val waitMs = max(causalDelayMs, throttleDelayMs)
        if (waitMs > 0L) {
            delay(waitMs)
        }
        suspend fun runHiddenShot(): Pair<WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason?, UnreadEvidenceWindowCrops?> {
            if (!isLayoutSupportedPreShot()) {
                return WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.UNSUPPORTED_LAYOUT_OR_ORIENTATION to null
            }
            if (!beforeShotCheck()) {
                return WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.WINDOW_OR_FOCUS_CHANGED to null
            }
            return takeSingleWindowCropsOnce(expectedWindowId)
        }
        return if (overlayGate != null) {
            overlayGate.withOverlayTemporarilyHidden {
                runHiddenShot()
            }
        } else {
            runHiddenShot()
        }
    }

    private suspend fun takeSingleWindowCropsOnce(
        windowId: Int,
    ): Pair<WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason?, UnreadEvidenceWindowCrops?> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.UNSUPPORTED_OS_VERSION to null
        }
        lastScreenshotTimeMs = System.currentTimeMillis()
        return awaitSingleWindowCropsCapture(
            recycleResource = { it.recycle() },
        ) { onOutcome ->
            takeScreenshotOfWindow(
                windowId,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        lastScreenshotTimeMs = System.currentTimeMillis()
                        var hwBitmap: Bitmap? = null
                        var softBitmap: Bitmap? = null
                        var topCrop: Bitmap? = null
                        var bottomCrop: Bitmap? = null
                        val outcome = runCatching {
                            hwBitmap = try {
                                Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace,
                                )
                            } finally {
                                runCatching { screenshot.hardwareBuffer.close() }
                            }
                            val hw = hwBitmap
                                ?: return@runCatching WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.SCREENSHOT_UNAVAILABLE to null
                            val soft = hw.copy(Bitmap.Config.ARGB_8888, false)
                                ?: return@runCatching WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.SCREENSHOT_UNAVAILABLE to null
                            softBitmap = soft
                            runCatching { hw.recycle() }
                            hwBitmap = null

                            val w = soft.width
                            val h = soft.height
                            val slices = WeChatListUnreadEvidenceAnalyzer.computeBandSlices(w, h)
                                ?: return@runCatching WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.UNSUPPORTED_LAYOUT_OR_ORIENTATION to null
                            val tH = (slices.topBandBottomPx - slices.topBandTopPx).coerceAtLeast(1)
                            val bH = (slices.bottomBandBottomPx - slices.bottomBandTopPx).coerceAtLeast(1)
                            val tCrop = Bitmap.createBitmap(soft, 0, slices.topBandTopPx, w, tH)
                            topCrop = tCrop
                            val bCrop = Bitmap.createBitmap(soft, 0, slices.bottomBandTopPx, w, bH)
                            bottomCrop = bCrop
                            val bPixels = IntArray(w * bH)
                            bCrop.getPixels(bPixels, 0, w, 0, 0, w, bH)
                            val resCrops = UnreadEvidenceWindowCrops(
                                fullWidthPx = w,
                                fullHeightPx = h,
                                topBandBottomPx = slices.topBandBottomPx,
                                bottomBandTopPx = slices.bottomBandTopPx,
                                topCropBitmap = tCrop,
                                bottomCropBitmap = bCrop,
                                bottomPixels = bPixels,
                            )
                            topCrop = null
                            bottomCrop = null
                            null to resCrops
                        }.getOrElse {
                            runCatching { screenshot.hardwareBuffer.close() }
                            WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.SCREENSHOT_UNAVAILABLE to null
                        }
                        runCatching { hwBitmap?.recycle() }
                        runCatching { softBitmap?.recycle() }
                        if (outcome.second == null) {
                            runCatching { topCrop?.recycle() }
                            runCatching { bottomCrop?.recycle() }
                        }
                        onOutcome(outcome)
                    }

                    override fun onFailure(errorCode: Int) {
                        val reason = if (errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                            WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.CAPTURE_REJECTED
                        } else {
                            WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.SCREENSHOT_UNAVAILABLE
                        }
                        onOutcome(reason to null)
                    }
                },
            )
        }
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
