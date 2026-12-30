package com.touchlink.android.exec

import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.DropOutcome
import com.touchlink.android.a11y.NativeTextDrop
import com.touchlink.android.a11y.NodeResolveStatus
import com.touchlink.android.a11y.NodeSelector
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.a11y.UiTreeSnapshot
import com.touchlink.android.a11y.isPasswordInputType
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.wechat.WeChatInAppAccountDetector
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

internal data class A11yNodeResolution(
    val node: A11yNodeHandle?,
    val summary: UiNodeSummary?,
    val status: NodeResolveStatus,
    val candidates: List<UiNodeSummary> = emptyList(),
    val detail: String = "",
)

internal interface A11yNodeHandle {
    val isPassword: Boolean
    val text: String
    val isShowingHintText: Boolean
        get() = false
    val isCheckable: Boolean
        get() = false
    val isChecked: Boolean
        get() = false
    fun refreshIsChecked(): Boolean? = if (isCheckable) isChecked else null
    fun showOnScreen(): Boolean = false
    fun performAction(actionId: Int, arguments: Bundle? = null): Boolean
    fun performClickUpTree(actionId: Int): Boolean
    fun setNodeText(text: String): Boolean
    fun verifyLiveTextMatches(expectedText: String): Boolean = true
    suspend fun dropText(text: String, target: UiTreeSnapshot, guard: () -> Boolean): DropOutcome =
        DropOutcome.UNSUPPORTED
    fun performImeEnter(): Boolean
    fun recycle()
}

internal interface A11yBridge {
    fun isAvailable(): Boolean
    fun findMatchingNode(selector: NodeSelector, snapshotId: String? = null): Pair<A11yNodeHandle?, UiNodeSummary?>
    fun resolveMatchingNode(
        selector: NodeSelector,
        snapshotId: String? = null,
        strict: Boolean = true,
    ): A11yNodeResolution {
        val (node, summary) = findMatchingNode(selector, snapshotId)
        val status = when {
            node != null -> NodeResolveStatus.MATCHED
            summary != null && (summary.src == "ocr" || summary.src == "a11y+ocr") -> NodeResolveStatus.OCR_MATCHED
            summary != null && selector.nodeId != null -> NodeResolveStatus.STALE_REF
            else -> NodeResolveStatus.NOT_FOUND
        }
        return A11yNodeResolution(node, summary, status)
    }
    fun findFocusedEditableNode(): A11yNodeHandle?
    suspend fun dispatchNormTap(normX: Int, normY: Int, durationMs: Long, slipPxX: Float = 0f, slipPxY: Float = 0f): Boolean
    suspend fun dispatchNormDoubleTap(normX: Int, normY: Int, dwellMs: Long, gapMs: Long, secondOffsetPxX: Float, secondOffsetPxY: Float): Boolean
    suspend fun dispatchNormSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean
    suspend fun dispatchNormTrajectory(points: List<TouchPoint>): Boolean
    suspend fun dispatchNormDrag(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long, dragMs: Long): Boolean
    suspend fun dispatchNormPinch(cx: Int, cy: Int, zoomIn: Boolean, durationMs: Long): Boolean
    fun performGlobalNamedAction(act: String): Boolean
    fun captureUiTree(maxNodes: Int, updateCache: Boolean): UiTreeSnapshot?
    fun currentPackage(): String
    // null means the editor is unsafe or an edit may have been applied. Never retry in that case.
    suspend fun commitTextViaInputMethod(text: String, clearFirst: Boolean = true, submit: Boolean = false): Boolean? = false
    suspend fun submitViaInputMethod(): Boolean = false
}

private class ServiceA11yNodeHandle(
    private val node: AccessibilityNodeInfo,
) : A11yNodeHandle {
    override val isPassword: Boolean
        get() = node.isPassword || isPasswordInputType(node.inputType)

    override val text: String
        get() = node.text?.toString().orEmpty()

    override val isShowingHintText: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isEditable && node.isShowingHintText

    override val isCheckable: Boolean
        get() = findCheckableState(refresh = false) != null

    override val isChecked: Boolean
        get() = findCheckableState(refresh = false) ?: false

    override fun refreshIsChecked(): Boolean? = findCheckableState(refresh = true)

    override fun showOnScreen(): Boolean {
        return runCatching {
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
        }.getOrDefault(false)
    }

    private fun findCheckableState(refresh: Boolean): Boolean? {
        return runCatching {
            if (refresh && !node.refresh()) return@runCatching null
            if (node.isCheckable) return@runCatching node.isChecked
            // Check direct checkable child (common in Android preference/switch rows)
            if (node.childCount > 12) return@runCatching null
            val count = node.childCount
            var foundState: Boolean? = null
            var matchCount = 0
            for (i in 0 until count) {
                val c = node.getChild(i) ?: continue
                try {
                    if (refresh && !c.refresh()) return@runCatching null
                    if (c.isCheckable) {
                        foundState = c.isChecked
                        matchCount++
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    runCatching { c.recycle() }
                }
            }
            if (matchCount > 0) return@runCatching foundState.takeIf { matchCount == 1 }
            // Check immediate checkable parent
            val parent = node.parent
            if (parent != null) {
                try {
                    if (refresh && !parent.refresh()) return@runCatching null
                    if (parent.isCheckable) return@runCatching parent.isChecked
                } finally {
                    @Suppress("DEPRECATION")
                    runCatching { parent.recycle() }
                }
            }
            null
        }.getOrNull()
    }

    override fun performAction(actionId: Int, arguments: Bundle?): Boolean {
        return if (arguments == null) node.performAction(actionId) else node.performAction(actionId, arguments)
    }

    override fun setNodeText(text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    override fun verifyLiveTextMatches(expectedText: String): Boolean {
        return runCatching {
            if (!node.refresh()) return false
            val hintShowing = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText
            if (expectedText.isEmpty()) {
                hintShowing || node.text?.toString().isNullOrEmpty()
            } else {
                !hintShowing && node.text?.toString() == expectedText
            }
        }.getOrDefault(false)
    }

    override suspend fun dropText(text: String, target: UiTreeSnapshot, guard: () -> Boolean): DropOutcome {
        val service = AgentAccessibilityService.instance ?: return DropOutcome.INTERRUPTED
        return NativeTextDrop.perform(service, node, text, target, guard)
    }

    override fun performImeEnter(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    override fun performClickUpTree(actionId: Int): Boolean {
        val isLong = actionId == AccessibilityNodeInfo.ACTION_LONG_CLICK
        if ((isLong && node.isLongClickable) || (!isLong && node.isClickable)) {
            if (node.performAction(actionId)) return true
        }
        var current = node.parent
        var depth = 0
        while (current != null && depth < 6) {
            val nextParent = current.parent
            try {
                if ((isLong && current.isLongClickable) || (!isLong && current.isClickable)) {
                    if (current.performAction(actionId)) {
                        @Suppress("DEPRECATION")
                        runCatching { nextParent?.recycle() }
                        return true
                    }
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

    override fun recycle() {
        @Suppress("DEPRECATION")
        runCatching { node.recycle() }
    }
}

private object DefaultA11yBridge : A11yBridge {
    override fun isAvailable(): Boolean = AgentAccessibilityService.instance != null

    override fun findMatchingNode(selector: NodeSelector, snapshotId: String?): Pair<A11yNodeHandle?, UiNodeSummary?> {
        val svc = AgentAccessibilityService.instance ?: return null to null
        val (node, summary) = svc.findMatchingNode(selector, snapshotId)
        return node?.let { ServiceA11yNodeHandle(it) } to summary
    }

    override fun resolveMatchingNode(
        selector: NodeSelector,
        snapshotId: String?,
        strict: Boolean,
    ): A11yNodeResolution {
        val svc = AgentAccessibilityService.instance
            ?: return A11yNodeResolution(null, null, NodeResolveStatus.NOT_FOUND, detail = "AccessibilityService unavailable")
        val resolved = svc.resolveMatchingNode(selector, snapshotId, strict = strict)
        return A11yNodeResolution(
            node = resolved.node?.let { ServiceA11yNodeHandle(it) },
            summary = resolved.summary,
            status = resolved.status,
            candidates = resolved.candidates,
            detail = resolved.detail,
        )
    }

    override fun findFocusedEditableNode(): A11yNodeHandle? {
        val svc = AgentAccessibilityService.instance ?: return null
        return svc.findFocusedEditableNode()?.let { ServiceA11yNodeHandle(it) }
    }

    override suspend fun dispatchNormTap(
        normX: Int,
        normY: Int,
        durationMs: Long,
        slipPxX: Float,
        slipPxY: Float,
    ): Boolean = AgentAccessibilityService.instance?.dispatchNormTap(normX, normY, durationMs, slipPxX, slipPxY) ?: false

    override suspend fun dispatchNormDoubleTap(
        normX: Int,
        normY: Int,
        dwellMs: Long,
        gapMs: Long,
        secondOffsetPxX: Float,
        secondOffsetPxY: Float,
    ): Boolean = AgentAccessibilityService.instance?.dispatchNormDoubleTap(
        normX,
        normY,
        dwellMs,
        gapMs,
        secondOffsetPxX,
        secondOffsetPxY,
    ) ?: false

    override suspend fun dispatchNormSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean =
        AgentAccessibilityService.instance?.dispatchNormSwipe(x1, y1, x2, y2, durationMs) ?: false

    override suspend fun dispatchNormTrajectory(points: List<TouchPoint>): Boolean =
        AgentAccessibilityService.instance?.dispatchNormTrajectory(points) ?: false

    override suspend fun dispatchNormDrag(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long, dragMs: Long): Boolean =
        AgentAccessibilityService.instance?.dispatchNormDrag(x1, y1, x2, y2, holdMs, dragMs) ?: false

    override suspend fun dispatchNormPinch(cx: Int, cy: Int, zoomIn: Boolean, durationMs: Long): Boolean =
        AgentAccessibilityService.instance?.dispatchNormPinch(cx, cy, zoomIn, durationMs) ?: false

    override fun performGlobalNamedAction(act: String): Boolean =
        AgentAccessibilityService.instance?.performGlobalNamedAction(act) ?: false

    override fun captureUiTree(maxNodes: Int, updateCache: Boolean): UiTreeSnapshot? =
        AgentAccessibilityService.instance?.captureUiTree(maxNodes = maxNodes, updateCache = updateCache)

    override fun currentPackage(): String = AgentAccessibilityService.currentPackage.value

    override suspend fun commitTextViaInputMethod(text: String, clearFirst: Boolean, submit: Boolean): Boolean? =
        AgentAccessibilityService.instance?.commitTextForGeneralApp(text, clearFirst, submit)

    override suspend fun submitViaInputMethod(): Boolean =
        AgentAccessibilityService.instance?.submitViaInputMethod() ?: false
}

internal fun rebindAfterScroll(summary: UiNodeSummary): NodeSelector {
    val label = summary.text.takeIf { it.isNotBlank() && it != "***" }
    // nodeToSummary caps text at 240. A prefix must still resolve uniquely,
    // and the returned live summary must match before a tap is allowed.
    return NodeSelector(
        resId = summary.res.ifBlank { null },
        text = label?.takeIf { it.length < 240 },
        textContains = label?.takeIf { it.length >= 240 },
        desc = summary.desc.ifBlank { null },
        cls = summary.cls,
    )
}

class A11yExecutor internal constructor(
    private val guard: ActionIsolationGuard,
    private val bridge: A11yBridge,
) {
    constructor() : this(ActionIsolationGuard(), DefaultA11yBridge)

    fun isAvailable(): Boolean = bridge.isAvailable()

    suspend fun execute(
        action: JSONObject,
        humanize: HumanizeMode = HumanizeMode.NATURAL,
        snapshotId: String? = null,
    ): ExecResult = executeWithGuard(action, humanize, snapshotId, null)

    internal suspend fun executeWithGuard(
        action: JSONObject,
        humanize: HumanizeMode = HumanizeMode.NATURAL,
        snapshotId: String? = null,
        guardCheck: (() -> ExecResult?)? = null,
        allowClickFallback: Boolean = false,
        strictRefResolution: Boolean = true,
    ): ExecResult {
        val t0 = System.currentTimeMillis()
        val verifyGuard: () -> ExecResult? = { guardCheck?.invoke() ?: guard.verify(action) }
        verifyGuard()?.let { return it }
        if (!bridge.isAvailable()) {
            return ExecResult(
                ok = false,
                executorActual = "a11y",
                fallbackReason = "a11y_disabled",
                errorCode = "A11Y_OFF",
                detail = "AccessibilityService not connected",
                latencyMs = System.currentTimeMillis() - t0,
            )
        }

        val type = action.optString("type", "").lowercase()
        return when (type) {
            "click_node", "long_click_node" -> clickNode(
                action, type == "long_click_node", humanize, snapshotId, t0, verifyGuard, allowClickFallback, strictRefResolution,
            )
            "set_checked" -> setChecked(action, humanize, snapshotId, t0, verifyGuard, strictRefResolution)
            "double_tap" -> doubleTap(action, humanize, snapshotId, t0, verifyGuard, strictRefResolution)
            "set_text" -> setText(action, humanize, snapshotId, t0, verifyGuard, strictRefResolution)
            "scroll_node" -> scrollNode(action, humanize, snapshotId, t0, verifyGuard)
            "wait_node" -> waitNode(action, t0).copy(
                deliveryState = ExecResult.DELIVERY_NOT_DISPATCHED,
                retryDisposition = ExecResult.RETRY_SAFE,
            )
            "tap_coord" -> {
                val rawX = action.optInt("x", 500)
                val rawY = action.optInt("y", 500)
                val (x, y) = Humanizer.jitterCoord(rawX, rawY, humanize, maxRadius = 6)
                val dwell = Humanizer.tapDwellMs(humanize)
                val (slipX, slipY) = Humanizer.tapMicroSlipPx(humanize)
                verifyGuard()?.let { return it }
                val ok = bridge.dispatchNormTap(x, y, dwell, slipX, slipY)
                AgentRuntime.log("L2", "a11y tap($x,$y, ${dwell}ms) ok=$ok")
                ExecResult(
                    ok = ok,
                    executorActual = "a11y",
                    fallbackReason = if (ok) null else "a11y_action_rejected",
                    detail = "a11y tap($x,$y)",
                    latencyMs = System.currentTimeMillis() - t0,
                    resolvedCenterNorm = x to y,
                )
            }
            "swipe_coord" -> {
                val x1 = action.optInt("x1", 500)
                val y1 = action.optInt("y1", 760)
                val x2 = action.optInt("x2", 500)
                val y2 = action.optInt("y2", 260)
                val reqMs = action.optLong("ms", 360L)
                val precise = action.optBoolean("precise", false)
                val ok = if (humanize != HumanizeMode.OFF || precise) {
                    val pts = Humanizer.synthesizeSwipeTrajectory(
                        x1 = x1, y1 = y1, x2 = x2, y2 = y2,
                        requestedMs = reqMs, mode = humanize, segments = 6, preciseEndStop = precise,
                    )
                    verifyGuard()?.let { return it }
                    bridge.dispatchNormTrajectory(pts)
                } else {
                    verifyGuard()?.let { return it }
                    bridge.dispatchNormSwipe(x1, y1, x2, y2, reqMs)
                }
                AgentRuntime.log("L2", "a11y swipe($x1,$y1->$x2,$y2, precise=$precise) ok=$ok")
                ExecResult(
                    ok = ok,
                    executorActual = "a11y",
                    fallbackReason = if (ok) null else "a11y_action_rejected",
                    detail = "a11y swipe",
                    latencyMs = System.currentTimeMillis() - t0,
                )
            }
            "drag" -> {
                val x1 = action.optInt("x1", 500)
                val y1 = action.optInt("y1", 600)
                val x2 = action.optInt("x2", 500)
                val y2 = action.optInt("y2", 300)
                val holdMs = if (humanize == HumanizeMode.OFF) {
                    action.optLong("hold_ms", 350L)
                } else {
                    Humanizer.gaussianLong(action.optLong("hold_ms", 380L).toDouble(), 55.0, 260L, 620L)
                }
                val dragMs = if (humanize == HumanizeMode.OFF) {
                    action.optLong("ms", 450L)
                } else {
                    Humanizer.gaussianLong(action.optLong("ms", 500L).toDouble(), 75.0, 320L, 820L)
                }
                verifyGuard()?.let { return it }
                val ok = bridge.dispatchNormDrag(x1, y1, x2, y2, holdMs, dragMs)
                AgentRuntime.log("L2", "a11y drag($x1,$y1->$x2,$y2) ok=$ok")
                ExecResult(
                    ok = ok,
                    executorActual = "a11y",
                    fallbackReason = if (ok) null else "a11y_action_rejected",
                    detail = "a11y drag",
                    latencyMs = System.currentTimeMillis() - t0,
                )
            }
            "pinch" -> {
                val cx = action.optInt("cx", action.optInt("x", 500))
                val cy = action.optInt("cy", action.optInt("y", 500))
                val zoomIn = action.optString("direction", "in").lowercase() != "out"
                val ms = if (humanize == HumanizeMode.OFF) {
                    action.optLong("ms", 380L)
                } else {
                    Humanizer.gaussianLong(action.optLong("ms", 420L).toDouble(), 60.0, 280L, 680L)
                }
                verifyGuard()?.let { return it }
                val ok = bridge.dispatchNormPinch(cx, cy, zoomIn, ms)
                AgentRuntime.log("L2", "a11y pinch(zoomIn=$zoomIn) ok=$ok")
                ExecResult(
                    ok = ok,
                    executorActual = "a11y",
                    fallbackReason = if (ok) null else "a11y_action_rejected",
                    detail = "a11y pinch($zoomIn)",
                    latencyMs = System.currentTimeMillis() - t0,
                )
            }
            "press_key" -> pressKey(action, t0, verifyGuard)
            "global_action" -> {
                val act = action.optString("act", "back")
                verifyGuard()?.let { return it }
                val ok = bridge.performGlobalNamedAction(act)
                AgentRuntime.log("L2", "global_action($act) ok=$ok")
                ExecResult(
                    ok = ok,
                    executorActual = "a11y",
                    fallbackReason = if (ok) null else "a11y_action_rejected",
                    detail = "global($act)",
                    latencyMs = System.currentTimeMillis() - t0,
                )
            }
            else -> ExecResult(
                ok = false,
                executorActual = "a11y",
                fallbackReason = "a11y_unsupported_action",
                detail = "Unsupported a11y action: $type",
                latencyMs = System.currentTimeMillis() - t0,
            )
        }
    }

    private fun buildStrictRefFailure(
        resolution: A11yNodeResolution,
        t0: Long,
    ): ExecResult? {
        return when (resolution.status) {
            NodeResolveStatus.AMBIGUOUS -> {
                val candArr = JSONArray().apply {
                    resolution.candidates.forEach { put(it.toJson()) }
                }
                AgentRuntime.log("L2", "[AMBIGUOUS_TARGET] 命中 ${resolution.candidates.size} 个独立控件，拒绝静默盲点")
                ExecResult(
                    ok = false,
                    executorActual = "a11y",
                    fallbackReason = "a11y_ambiguous_target",
                    errorCode = "AMBIGUOUS_TARGET",
                    detail = resolution.detail.ifBlank {
                        "Selector matched ${resolution.candidates.size} distinct controls; specify selector.index or node_id"
                    },
                    latencyMs = System.currentTimeMillis() - t0,
                    data = JSONObject().put("candidates", candArr),
                )
            }
            NodeResolveStatus.NOT_FOUND, NodeResolveStatus.STALE_REF -> {
                AgentRuntime.log("L2", "[STALE_REF] 快照节点已从实屏消失，拒绝按旧坐标盲点")
                ExecResult(
                    ok = false,
                    executorActual = "a11y",
                    fallbackReason = "a11y_stale_ref",
                    errorCode = "STALE_REF",
                    detail = resolution.detail.ifBlank {
                        "Snapshot node no longer exists on live screen; re-observe before clicking"
                    },
                    latencyMs = System.currentTimeMillis() - t0,
                )
            }
            else -> null
        }
    }

    private suspend fun doubleTap(
        action: JSONObject,
        humanize: HumanizeMode,
        snapshotId: String?,
        t0: Long,
        verifyGuard: () -> ExecResult?,
        strictRefResolution: Boolean,
    ): ExecResult {
        var target: Pair<Int, Int>? = null
        val selObj = action.optJSONObject("selector")
        if (selObj != null && selObj.length() > 0) {
            val resolution = bridge.resolveMatchingNode(NodeSelector.fromJson(selObj), snapshotId, strict = strictRefResolution)
            resolution.node?.recycle()
            if (strictRefResolution &&
                (resolution.status == NodeResolveStatus.AMBIGUOUS ||
                    resolution.status in setOf(NodeResolveStatus.NOT_FOUND, NodeResolveStatus.STALE_REF))
            ) {
                buildStrictRefFailure(resolution, t0)?.let { return it }
            }
            target = resolution.summary?.let { Humanizer.jitterPointInBounds(it.bounds, humanize) }
        }
        val (x, y) = target ?: Humanizer.jitterCoord(action.optInt("x", 500), action.optInt("y", 500), humanize, 6)
        val dwell = Humanizer.tapDwellMs(humanize).coerceAtMost(110L)
        val gap = Humanizer.doubleTapGapMs(humanize)
        val (offX, offY) = Humanizer.tapMicroSlipPx(humanize)
        verifyGuard()?.let { return it }
        val ok = bridge.dispatchNormDoubleTap(x, y, dwell, gap, offX, offY)
        AgentRuntime.log("L2", "a11y double_tap($x,$y, gap=${gap}ms) ok=$ok")
        return ExecResult(
            ok = ok,
            executorActual = "a11y",
            fallbackReason = if (ok) null else "a11y_action_rejected",
            detail = "double_tap($x,$y)",
            latencyMs = System.currentTimeMillis() - t0,
            resolvedCenterNorm = x to y,
        )
    }

    private suspend fun pressKey(
        action: JSONObject,
        t0: Long,
        verifyGuard: () -> ExecResult?,
    ): ExecResult {
        val key = action.optString("key", "enter").lowercase()
        val ok = when (key) {
            "back", "hide_keyboard" -> {
                verifyGuard()?.let { return it }
                bridge.performGlobalNamedAction("back")
            }
            "home" -> {
                verifyGuard()?.let { return it }
                bridge.performGlobalNamedAction("home")
            }
            "recents" -> {
                verifyGuard()?.let { return it }
                bridge.performGlobalNamedAction("recents")
            }
            "enter", "search", "done" -> {
                // WeChat MMAccessibilityDelegateWrap intercepts performAccessibilityAction (including
                // ACTION_IME_ENTER) and returns fake true. Never send ACTION_IME_ENTER blindly on WeChat.
                if (WeChatInAppAccountDetector.isWeChatPackage(bridge.currentPackage())) {
                    false
                } else {
                    val node = bridge.findFocusedEditableNode()
                        ?: bridge.findMatchingNode(NodeSelector(editableOnly = true)).first
                    val nodeOk = if (node != null) {
                        try {
                            verifyGuard()?.let { return it }
                            node.performImeEnter()
                        } finally {
                            node.recycle()
                        }
                    } else {
                        false
                    }
                    if (nodeOk) {
                        true
                    } else {
                        verifyGuard()?.let { return it }
                        bridge.submitViaInputMethod()
                    }
                }
            }
            else -> false
        }
        AgentRuntime.log("L2", "press_key($key) ok=$ok")
        return ExecResult(
            ok = ok,
            executorActual = "a11y",
            fallbackReason = if (ok) null else "a11y_action_rejected",
            detail = "press_key($key)",
            latencyMs = System.currentTimeMillis() - t0,
        )
    }

    private suspend fun clickNode(
        action: JSONObject,
        longClick: Boolean,
        humanize: HumanizeMode,
        snapshotId: String?,
        t0: Long,
        verifyGuard: () -> ExecResult?,
        allowClickFallback: Boolean,
        strictRefResolution: Boolean,
    ): ExecResult {
        val selector = NodeSelector.fromJson(action.optJSONObject("selector"))
        val resolution = bridge.resolveMatchingNode(selector, snapshotId, strict = strictRefResolution)
        if (strictRefResolution &&
            (resolution.status == NodeResolveStatus.AMBIGUOUS ||
                resolution.status in setOf(NodeResolveStatus.NOT_FOUND, NodeResolveStatus.STALE_REF))
        ) {
            resolution.node?.recycle()
            buildStrictRefFailure(resolution, t0)?.let { return it }
        }
        val node = resolution.node
        val summary = resolution.summary
        val isEdgeClipped = summary != null && isBoundsEdgeClipped(summary.bounds)
        var effectiveSummary = summary
        var scrolled = false
        if (node != null && isEdgeClipped && (selector.nodeId == null || !summary?.res.isNullOrBlank() || !summary?.text.isNullOrBlank())) {
            verifyGuard()?.let {
                node.recycle()
                return it
            }
            if (node.showOnScreen()) {
                node.recycle()
                scrolled = true
                delay(150L)
                verifyGuard()?.let { return it.afterDispatch() }
                // Node ids are local to the old snapshot. Rebind using its semantic identity.
                val liveSelector = if (selector.nodeId == null || summary == null) selector else rebindAfterScroll(summary)
                val refreshed = bridge.resolveMatchingNode(liveSelector, snapshotId = null, strict = true)
                refreshed.node?.recycle()
                if (refreshed.status != NodeResolveStatus.MATCHED || refreshed.summary == null ||
                    (summary != null && (summary.text != refreshed.summary.text || summary.res != refreshed.summary.res ||
                        summary.desc != refreshed.summary.desc || summary.cls != refreshed.summary.cls)) ||
                    isBoundsEdgeClipped(refreshed.summary.bounds)
                ) {
                    return ExecResult(false, "a11y", errorCode = "STALE_REF", detail = "Target unavailable after scroll",
                        deliveryState = ExecResult.DELIVERY_DISPATCHED_UNVERIFIED, retryDisposition = ExecResult.RETRY_UNSAFE)
                }
                effectiveSummary = refreshed.summary
            }
        }
        val touchPoint = effectiveSummary?.let { Humanizer.jitterPointInBounds(it.bounds, humanize) }
            ?: if (action.has("x") && action.has("y")) {
                Humanizer.jitterCoord(action.optInt("x"), action.optInt("y"), humanize, maxRadius = 6)
            } else {
                null
            }

        if (node == null) {
            if (touchPoint != null) {
                val dur = if (longClick) {
                    Humanizer.gaussianLong(action.optLong("ms", 680L).toDouble(), 75.0, 520L, 1100L)
                } else {
                    Humanizer.tapDwellMs(humanize)
                }
                val (sx, sy) = Humanizer.tapMicroSlipPx(humanize)
                verifyGuard()?.let { return it }
                val ok = bridge.dispatchNormTap(touchPoint.first, touchPoint.second, dur, sx, sy)
                AgentRuntime.log("L2", "node未命中，拟人坐标点击($touchPoint, ${dur}ms) ok=$ok")
                return ExecResult(
                    ok = ok,
                    executorActual = "a11y",
                    fallbackReason = if (ok) null else "a11y_action_rejected",
                    detail = "coord_fallback($touchPoint)",
                    latencyMs = System.currentTimeMillis() - t0,
                    resolvedCenterNorm = touchPoint,
                )
            }
            return ExecResult(
                ok = false,
                executorActual = "a11y",
                fallbackReason = "a11y_node_not_found",
                detail = "node not found for selector",
                latencyMs = System.currentTimeMillis() - t0,
                resolvedCenterNorm = null,
            )
        }

        val performed = try {
            val targetAction = if (longClick) {
                AccessibilityNodeInfo.ACTION_LONG_CLICK
            } else {
                AccessibilityNodeInfo.ACTION_CLICK
            }
            if (touchPoint != null) {
                val dur = when {
                    humanize == HumanizeMode.OFF -> if (longClick) action.optLong("ms", 650L) else 80L
                    longClick -> Humanizer.gaussianLong(action.optLong("ms", 680L).toDouble(), 75.0, 520L, 1100L)
                    else -> Humanizer.tapDwellMs(humanize)
                }
                val (sx, sy) = if (humanize == HumanizeMode.OFF) 0f to 0f else Humanizer.tapMicroSlipPx(humanize)
                verifyGuard()?.let { return if (scrolled) it.afterDispatch() else it }
                bridge.dispatchNormTap(touchPoint.first, touchPoint.second, dur, sx, sy)
            } else {
                verifyGuard()?.let { return it }
                if (allowClickFallback) node.performClickUpTree(targetAction) else node.performAction(targetAction)
            }
        } finally {
            if (!scrolled) node.recycle()
        }

        AgentRuntime.log("L2", "${if (longClick) "long_click" else "click"}_node(${humanize.wireValue}) ok=$performed pt=$touchPoint")
        return ExecResult(
            ok = performed,
            executorActual = "a11y",
            fallbackReason = if (performed) null else "a11y_action_rejected",
            detail = "node=${effectiveSummary?.res?.ifBlank { null } ?: touchPoint}",
            latencyMs = System.currentTimeMillis() - t0,
            resolvedCenterNorm = touchPoint,
            deliveryState = if (performed) ExecResult.DELIVERY_DISPATCHED_VERIFIED else ExecResult.DELIVERY_DISPATCHED_UNVERIFIED,
            retryDisposition = ExecResult.RETRY_UNSAFE,
        )
    }

    private fun isBoundsEdgeClipped(bounds: IntArray): Boolean {
        if (bounds.size != 4) return false
        val height = bounds[3] - bounds[1]
        val nearTopOrBottom = bounds[1] <= 15 || bounds[3] >= 985
        return height < 24 || (nearTopOrBottom && height < 48)
    }

    private suspend fun setChecked(
        action: JSONObject,
        humanize: HumanizeMode,
        snapshotId: String?,
        t0: Long,
        verifyGuard: () -> ExecResult?,
        strictRefResolution: Boolean,
    ): ExecResult {
        val targetChecked = action.opt("checked") as? Boolean
            ?: return ExecResult(false, "a11y", errorCode = "INVALID_CHECKED", detail = "Boolean checked required",
                deliveryState = ExecResult.DELIVERY_NOT_DISPATCHED, retryDisposition = ExecResult.RETRY_SAFE)
        val selector = NodeSelector.fromJson(action.optJSONObject("selector"))
        val resolution = bridge.resolveMatchingNode(selector, snapshotId, strict = strictRefResolution)
        if (strictRefResolution &&
            (resolution.status == NodeResolveStatus.AMBIGUOUS ||
                resolution.status in setOf(NodeResolveStatus.NOT_FOUND, NodeResolveStatus.STALE_REF))
        ) {
            resolution.node?.recycle()
            buildStrictRefFailure(resolution, t0)?.let { return it }
        }
        val node = resolution.node
        val summary = resolution.summary
        if (node == null) {
            return ExecResult(
                ok = false,
                executorActual = "a11y",
                fallbackReason = "a11y_node_not_found",
                errorCode = "NODE_NOT_FOUND",
                detail = "checkable node not found for set_checked($targetChecked)",
                latencyMs = System.currentTimeMillis() - t0,
                deliveryState = ExecResult.DELIVERY_NOT_DISPATCHED,
                retryDisposition = ExecResult.RETRY_SAFE,
            )
        }
        try {
            val initialChecked = node.refreshIsChecked()
                ?: return ExecResult(false, "a11y", errorCode = "NOT_CHECKABLE", detail = "No unique live toggle",
                    deliveryState = ExecResult.DELIVERY_NOT_DISPATCHED, retryDisposition = ExecResult.RETRY_SAFE)
            if (initialChecked == targetChecked) {
                AgentRuntime.log("L2", "set_checked($targetChecked) 幂等命中，无需点击")
                return ExecResult(
                    ok = true,
                    executorActual = "a11y",
                    detail = "set_checked(already=$targetChecked)",
                    latencyMs = System.currentTimeMillis() - t0,
                    resolvedCenterNorm = summary?.centerNorm(),
                    data = JSONObject().put("noop", true).put("checked", targetChecked),
                    deliveryState = ExecResult.DELIVERY_NOT_DISPATCHED,
                    retryDisposition = ExecResult.RETRY_SAFE,
                )
            }

            // Use one semantic action. Never tap a stale position or retry a cancelled toggle.
            val pt = summary?.centerNorm()
            verifyGuard()?.let { return it }
            val clicked = node.performClickUpTree(AccessibilityNodeInfo.ACTION_CLICK)
            if (!clicked) {
                return ExecResult(
                    ok = false,
                    executorActual = "a11y",
                    fallbackReason = "a11y_action_rejected",
                    detail = "set_checked($targetChecked) click failed",
                    latencyMs = System.currentTimeMillis() - t0,
                    resolvedCenterNorm = pt,
                    deliveryState = ExecResult.DELIVERY_DISPATCHED_UNVERIFIED,
                    retryDisposition = ExecResult.RETRY_UNSAFE,
                )
            }
            delay(180L)
            val afterChecked = node.refreshIsChecked()
            val verified = afterChecked == targetChecked
            AgentRuntime.log("L2", "set_checked($targetChecked) after=$afterChecked verified=$verified")
            return ExecResult(
                ok = verified,
                executorActual = "a11y",
                errorCode = if (verified) null else "TOGGLE_STATE_UNCHANGED",
                fallbackReason = if (verified) null else "a11y_toggle_unchanged",
                detail = "set_checked(target=$targetChecked, after=$afterChecked)",
                latencyMs = System.currentTimeMillis() - t0,
                resolvedCenterNorm = pt,
                data = JSONObject().put("noop", false).put("checked", afterChecked ?: JSONObject.NULL),
                deliveryState = if (verified) ExecResult.DELIVERY_DISPATCHED_VERIFIED else ExecResult.DELIVERY_DISPATCHED_UNVERIFIED,
                retryDisposition = ExecResult.RETRY_UNSAFE,
            )
        } finally {
            node.recycle()
        }
    }

    private suspend fun setText(
        action: JSONObject,
        humanize: HumanizeMode,
        snapshotId: String?,
        t0: Long,
        checkBeforeDispatch: () -> ExecResult?,
        strictRefResolution: Boolean,
    ): ExecResult {
        val text = action.optString("text", "")
        val clearFirst = action.optBoolean("clear_first", true)
        val append = action.optBoolean("append", false)
        val submit = action.optBoolean("submit", false)
        var attempted = false
        fun verifyGuard(): ExecResult? = checkBeforeDispatch()?.let { if (attempted) it.afterDispatch() else it }
        val selObj = action.optJSONObject("selector")
        val hasExplicitSelector = selObj != null && selObj.length() > 0
        val selector = if (hasExplicitSelector) {
            NodeSelector.fromJson(selObj)
        } else {
            NodeSelector(editableOnly = true)
        }
        val useStrict = strictRefResolution && hasExplicitSelector
        val resolution = bridge.resolveMatchingNode(selector, snapshotId, strict = useStrict)
        if (useStrict &&
            (resolution.status == NodeResolveStatus.AMBIGUOUS ||
                resolution.status in setOf(NodeResolveStatus.NOT_FOUND, NodeResolveStatus.STALE_REF))
        ) {
            resolution.node?.recycle()
            buildStrictRefFailure(resolution, t0)?.let { return it }
        }
        val node = resolution.node
        val summary = resolution.summary
        val center = summary?.let { Humanizer.jitterPointInBounds(it.bounds, humanize) }
            ?: if (action.has("x") && action.has("y")) {
                Humanizer.jitterCoord(action.optInt("x"), action.optInt("y"), humanize, maxRadius = 6)
            } else {
                null
            }

        val editorPackage = bridge.currentPackage()
        val isWeChat = WeChatInAppAccountDetector.isWeChatPackage(editorPackage)

        if (node == null) {
            // Custom-drawn / Flutter / Compose / Canvas editors without A11y nodes (non-WeChat):
            // Focus via gesture tap at (x, y) and commit via Android 13+ Accessibility InputMethod!
            if (!isWeChat && center != null && text.isNotEmpty()) {
                val (sx, sy) = Humanizer.tapMicroSlipPx(humanize)
                verifyGuard()?.let { return it }
                attempted = true
                val tapped = bridge.dispatchNormTap(center.first, center.second, Humanizer.tapDwellMs(humanize), sx, sy)
                if (tapped) {
                    delay(Humanizer.focusToPasteDelayMs(humanize))
                    verifyGuard()?.let { return it }
                    val imeOk = bridge.commitTextViaInputMethod(text, clearFirst = clearFirst && !append, submit = submit)
                    if (imeOk == true) {
                        AgentRuntime.log("L2", "set_text empty-tree a11y_ime(len=${text.length}) ok=true")
                        return ExecResult(
                            ok = true,
                            executorActual = "a11y",
                            detail = "set_text(a11y_ime, len=${text.length})",
                            latencyMs = System.currentTimeMillis() - t0,
                            resolvedCenterNorm = center,
                        )
                    }
                }
            }
            return ExecResult(
                ok = false,
                executorActual = "a11y",
                fallbackReason = "a11y_node_not_found",
                detail = "editable node not found",
                deliveryState = if (attempted) ExecResult.DELIVERY_DISPATCHED_UNVERIFIED else ExecResult.DELIVERY_NOT_DISPATCHED,
                latencyMs = System.currentTimeMillis() - t0,
                resolvedCenterNorm = center,
            )
        }

        var tierUsed = "set_text"
        val (ok, reason) = try {
            if (node.isPassword) {
                false to "a11y_password_field"
            } else {
                if (humanize != HumanizeMode.OFF && center != null) {
                    val (sx, sy) = Humanizer.tapMicroSlipPx(humanize)
                    verifyGuard()?.let { return it }
                    attempted = true
                    bridge.dispatchNormTap(center.first, center.second, Humanizer.tapDwellMs(humanize), sx, sy)
                    delay(Humanizer.focusToPasteDelayMs(humanize))
                } else {
                    verifyGuard()?.let { return it }
                    attempted = true
                    node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    delay(80)
                }

                val existingText = if (node.isShowingHintText) "" else node.text
                val finalText = when {
                    append && !clearFirst -> existingText + text
                    else -> text
                }

                // Pin the screen before either editor action can cause navigation.
                val dropTarget = if (!submit && existingText.isEmpty() && finalText.isNotEmpty() &&
                    NativeTextDrop.eligiblePackage(editorPackage) && !VerifiedSendRoutingPolicy.isVerifiedStableRequired(action)
                ) bridge.captureUiTree(maxNodes = 120, updateCache = false)?.takeIf { it.pkg == editorPackage }
                else null

                // ACTION_SET_TEXT replaces the whole value. A preliminary clear can destroy a
                // draft on a third-party editor which rejects the subsequent replacement.
                if (isWeChat && clearFirst && !append && existingText.isNotEmpty()) {
                    verifyGuard()?.let { return it }
                    node.setNodeText("")
                    delay(Humanizer.keyCadenceDelayMs(humanize))
                }

                // Tier 1: ACTION_SET_TEXT + readback verification (catches custom views returning fake true)
                verifyGuard()?.let { return it }
                val rawSetOk = node.setNodeText(finalText)
                val tier1Ok = if (isWeChat) {
                    rawSetOk
                } else {
                    delay(70L)
                    (rawSetOk || !submit) && node.verifyLiveTextMatches(finalText)
                }

                if (tier1Ok) {
                    if (submit && !isWeChat) {
                        delay(Humanizer.keyCadenceDelayMs(humanize) + 80L)
                        verifyGuard()?.let { return it }
                        if (!node.performImeEnter()) {
                            bridge.submitViaInputMethod()
                        }
                    } else if (submit) {
                        delay(Humanizer.keyCadenceDelayMs(humanize) + 80L)
                        verifyGuard()?.let { return it }
                        node.performImeEnter()
                    }
                    true to null
                } else if (!isWeChat && (bridge.currentPackage() != editorPackage ||
                    !node.verifyLiveTextMatches(existingText))
                ) {
                    false to "a11y_edit_unverified"
                } else if (!isWeChat) {
                    // Tier 2: Android 13+ Accessibility InputMethod commitText (zero clipboard pollution)
                    verifyGuard()?.let { return it }
                    val tier2Ok = bridge.commitTextViaInputMethod(
                        text = finalText,
                        // finalText already contains any prefix for append. Replace once.
                        clearFirst = true,
                        submit = submit,
                    )
                    if (tier2Ok == null) {
                        false to "a11y_ime_unverified"
                    } else if (tier2Ok) {
                        tierUsed = "a11y_ime"
                        true to null
                    } else {
                        // Tier 3 is terminal. Do not replay an unverified edit, paste, or submit.
                        verifyGuard()?.let { return it }
                        tierUsed = "a11y_drop"
                        var blocked: ExecResult? = null
                        val outcome = when {
                            dropTarget == null -> DropOutcome.INELIGIBLE
                            bridge.currentPackage() != editorPackage || !node.verifyLiveTextMatches("") ->
                                DropOutcome.CHANGED
                            else -> node.dropText(finalText, dropTarget) {
                                blocked = verifyGuard()
                                blocked == null
                            }
                        }
                        blocked?.let { return it }
                        (outcome == DropOutcome.VERIFIED) to outcome.reason
                    }
                } else {
                    false to "a11y_action_rejected"
                }
            }
        } finally {
            node.recycle()
        }

        AgentRuntime.log("L2", "set_text($tierUsed, len=${text.length}, clear=$clearFirst) ok=$ok reason=$reason")
        return ExecResult(
            ok = ok,
            executorActual = "a11y",
            fallbackReason = reason,
            errorCode = when {
                !ok && tierUsed == "a11y_drop" -> "TEXT_DROP_STOPPED"
                reason == "a11y_edit_unverified" || reason == "a11y_ime_unverified" -> "TEXT_EDIT_UNVERIFIED"
                else -> null
            },
            detail = "set_text($tierUsed, len=${text.length})",
            latencyMs = System.currentTimeMillis() - t0,
            resolvedCenterNorm = center,
        )
    }

    private suspend fun scrollNode(
        action: JSONObject,
        humanize: HumanizeMode,
        snapshotId: String?,
        t0: Long,
        verifyGuard: () -> ExecResult?,
    ): ExecResult {
        val dir = action.optString("direction", "down").lowercase()
        val precise = action.optBoolean("precise", true)
        val selObj = action.optJSONObject("selector")
        val hasExplicitSel = selObj != null && selObj.length() > 0
        val selector = if (hasExplicitSel) {
            NodeSelector.fromJson(selObj)
        } else {
            NodeSelector(scrollableOnly = true)
        }

        var (x1, y1, x2, y2) = when (dir) {
            "up" -> listOf(510, 310, 495, 750)
            "left" -> listOf(810, 510, 190, 495)
            "right" -> listOf(190, 510, 810, 495)
            else -> listOf(515, 755, 495, 305)
        }
        val resolved = bridge.resolveMatchingNode(selector, snapshotId, strict = hasExplicitSel)
        if (hasExplicitSel) buildStrictRefFailure(resolved, t0)?.let {
            resolved.node?.recycle()
            return it
        }
        val (matchedNode, matchedSummary) = resolved
        if (matchedSummary != null && matchedSummary.bounds.size == 4) {
            val b = matchedSummary.bounds
            val w = (b[2] - b[0]).coerceAtLeast(100)
            val h = (b[3] - b[1]).coerceAtLeast(100)
            val cx = (b[0] + b[2]) / 2
            val cy = (b[1] + b[3]) / 2
            val padX = (w * 0.18).toInt().coerceAtLeast(20)
            val padY = (h * 0.18).toInt().coerceAtLeast(20)
            val coords = when (dir) {
                "up" -> listOf(cx, b[1] + padY, cx, b[3] - padY)
                "left" -> listOf(b[2] - padX, cy, b[0] + padX, cy)
                "right" -> listOf(b[0] + padX, cy, b[2] - padX, cy)
                else -> listOf(cx, b[3] - padY, cx, b[1] + padY)
            }
            x1 = coords[0].coerceIn(20, 980)
            y1 = coords[1].coerceIn(40, 960)
            x2 = coords[2].coerceIn(20, 980)
            y2 = coords[3].coerceIn(40, 960)
        }

        // In OFF mode preserve native ACTION_SCROLL when available, unless braking is explicit.
        if (humanize != HumanizeMode.OFF || action.optBoolean("precise", false)) {
            matchedNode?.recycle()
            val pts = Humanizer.synthesizeSwipeTrajectory(
                x1 = x1, y1 = y1, x2 = x2, y2 = y2,
                requestedMs = action.optLong("ms", 420L),
                mode = humanize,
                segments = 6,
                preciseEndStop = precise,
            )
            verifyGuard()?.let { return it }
            val ok = bridge.dispatchNormTrajectory(pts)
            AgentRuntime.log("L2", "human_scroll($dir, precise=$precise) ok=$ok")
            return ExecResult(
                ok = ok,
                executorActual = "a11y",
                fallbackReason = if (ok) null else "a11y_action_rejected",
                detail = "human_scroll($dir)",
                latencyMs = System.currentTimeMillis() - t0,
            )
        }

        var ok = false
        if (matchedNode != null) {
            try {
                val actId = if (dir == "up" || dir == "right") {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                }
                verifyGuard()?.let { return it }
                ok = matchedNode.performAction(actId)
                if (!ok) verifyGuard()?.let { return it.afterDispatch() }
            } finally {
                matchedNode.recycle()
            }
        }
        if (matchedNode == null) {
            val pts = Humanizer.synthesizeSwipeTrajectory(x1, y1, x2, y2, 320L, HumanizeMode.OFF, segments = 5, preciseEndStop = precise)
            verifyGuard()?.let { return it }
            ok = bridge.dispatchNormTrajectory(pts)
        }
        AgentRuntime.log("L2", "scroll_node($dir) ok=$ok")
        return ExecResult(
            ok = ok,
            executorActual = "a11y",
            fallbackReason = if (ok) null else "a11y_action_rejected",
            detail = "scroll($dir)",
            latencyMs = System.currentTimeMillis() - t0,
        )
    }

    /**
     * Local post-condition assertion (`expect: {type, selector, package, timeout_ms}`) so the phone
     * verifies whether an action actually achieved its intended UI outcome without extra server round-trips.
     */
    suspend fun verifyExpect(expect: JSONObject, beforeTreeHash: String? = null): Boolean {
        if (!bridge.isAvailable()) return false
        val type = expect.optString("type", "").lowercase()
        val timeoutMs = expect.optLong("timeout_ms", 2500L).coerceIn(200L, 12_000L)
        val deadline = System.currentTimeMillis() + timeoutMs
        val selObj = expect.optJSONObject("selector")
        val targetPkg = expect.optString("package", "").trim()

        while (System.currentTimeMillis() <= deadline) {
            val met = when (type) {
                "node_appears" -> {
                    val (node, _) = bridge.findMatchingNode(NodeSelector.fromJson(selObj))
                    val found = node != null
                    node?.recycle()
                    found
                }
                "node_gone" -> {
                    val (node, _) = bridge.findMatchingNode(NodeSelector.fromJson(selObj))
                    val gone = node == null
                    node?.recycle()
                    gone
                }
                "pkg_is" -> targetPkg.isNotEmpty() && bridge.currentPackage() == targetPkg
                "text_changed", "ui_changed" -> {
                    if (beforeTreeHash.isNullOrEmpty()) true
                    else (bridge.captureUiTree(maxNodes = 90, updateCache = false)?.treeHash ?: "") != beforeTreeHash
                }
                else -> true
            }
            if (met) return true
            delay(180L)
        }
        return false
    }

    private suspend fun waitNode(
        action: JSONObject,
        t0: Long,
    ): ExecResult {
        val selector = NodeSelector.fromJson(action.optJSONObject("selector"))
        val state = action.optString("state", "appear").lowercase()
        val timeoutMs = action.optLong("timeout_ms", 5000L).coerceIn(300L, 20_000L)
        val deadline = System.currentTimeMillis() + timeoutMs

        while (System.currentTimeMillis() <= deadline) {
            val (node, summary) = bridge.findMatchingNode(selector)
            val found = node != null
            node?.recycle()

            if ((state == "appear" && found) || (state == "disappear" && !found)) {
                return ExecResult(
                    ok = true,
                    executorActual = "a11y",
                    detail = "wait_node($state) matched",
                    latencyMs = System.currentTimeMillis() - t0,
                    resolvedCenterNorm = summary?.centerNorm(),
                )
            }
            delay(220L)
        }
        return ExecResult(
            ok = false,
            executorActual = "a11y",
            fallbackReason = "a11y_wait_timeout",
            detail = "wait_node($state) timed out after ${timeoutMs}ms",
            latencyMs = System.currentTimeMillis() - t0,
        )
    }
}
