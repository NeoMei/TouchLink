package com.touchlink.android.exec

import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.NodeSelector
import com.touchlink.android.agent.AgentRuntime
import kotlinx.coroutines.delay
import org.json.JSONObject

class A11yExecutor {

    fun isAvailable(): Boolean = AgentAccessibilityService.instance != null

    suspend fun execute(action: JSONObject, humanize: HumanizeMode = HumanizeMode.NATURAL): ExecResult {
        val t0 = System.currentTimeMillis()
        val svc = AgentAccessibilityService.instance
            ?: return ExecResult(
                ok = false,
                executorActual = "a11y",
                fallbackReason = "a11y_disabled",
                detail = "AccessibilityService not connected",
                latencyMs = System.currentTimeMillis() - t0,
            )

        val type = action.optString("type", "").lowercase()
        return when (type) {
            "click_node" -> clickNode(svc, action, longClick = false, humanize = humanize, t0 = t0)
            "long_click_node" -> clickNode(svc, action, longClick = true, humanize = humanize, t0 = t0)
            "double_tap" -> doubleTap(svc, action, humanize, t0)
            "set_text" -> setText(svc, action, humanize, t0)
            "scroll_node" -> scrollNode(svc, action, humanize, t0)
            "wait_node" -> waitNode(svc, action, t0)
            "tap_coord" -> {
                val rawX = action.optInt("x", 500)
                val rawY = action.optInt("y", 500)
                val (x, y) = Humanizer.jitterCoord(rawX, rawY, humanize, maxRadius = 6)
                val dwell = Humanizer.tapDwellMs(humanize)
                val (slipX, slipY) = Humanizer.tapMicroSlipPx(humanize)
                val ok = svc.dispatchNormTap(x, y, dwell, slipX, slipY)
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
                val prof = Humanizer.buildSwipeProfile(
                    x1 = action.optInt("x1", 500),
                    y1 = action.optInt("y1", 760),
                    x2 = action.optInt("x2", 500),
                    y2 = action.optInt("y2", 260),
                    requestedMs = action.optLong("ms", 360L),
                    mode = humanize,
                )
                val ok = svc.dispatchNormSwipe(
                    prof.x1, prof.y1, prof.x2, prof.y2, prof.durationMs,
                    ctrlX = if (humanize != HumanizeMode.OFF) prof.ctrlX else null,
                    ctrlY = if (humanize != HumanizeMode.OFF) prof.ctrlY else null,
                )
                AgentRuntime.log("L2", "a11y swipe(${prof.x1},${prof.y1}->${prof.x2},${prof.y2}, ${prof.durationMs}ms) ok=$ok")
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
                val ok = svc.dispatchNormDrag(x1, y1, x2, y2, holdMs, dragMs)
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
                val ok = svc.dispatchNormPinch(cx, cy, zoomIn, ms)
                AgentRuntime.log("L2", "a11y pinch(zoomIn=$zoomIn) ok=$ok")
                ExecResult(
                    ok = ok,
                    executorActual = "a11y",
                    fallbackReason = if (ok) null else "a11y_action_rejected",
                    detail = "a11y pinch($zoomIn)",
                    latencyMs = System.currentTimeMillis() - t0,
                )
            }
            "press_key" -> pressKey(svc, action, t0)
            "global_action" -> {
                val act = action.optString("act", "back")
                val ok = svc.performGlobalNamedAction(act)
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

    private suspend fun doubleTap(
        svc: AgentAccessibilityService,
        action: JSONObject,
        humanize: HumanizeMode,
        t0: Long,
    ): ExecResult {
        var target: Pair<Int, Int>? = null
        val selObj = action.optJSONObject("selector")
        if (selObj != null && selObj.length() > 0) {
            val (node, summary) = svc.findMatchingNode(NodeSelector.fromJson(selObj))
            @Suppress("DEPRECATION")
            runCatching { node?.recycle() }
            target = summary?.let { Humanizer.jitterPointInBounds(it.bounds, humanize) }
        }
        val (x, y) = target ?: Humanizer.jitterCoord(action.optInt("x", 500), action.optInt("y", 500), humanize, 6)
        val dwell = Humanizer.tapDwellMs(humanize).coerceAtMost(110L)
        val gap = Humanizer.doubleTapGapMs(humanize)
        val (offX, offY) = Humanizer.tapMicroSlipPx(humanize)
        val ok = svc.dispatchNormDoubleTap(x, y, dwell, gap, offX, offY)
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
        svc: AgentAccessibilityService,
        action: JSONObject,
        t0: Long,
    ): ExecResult {
        val key = action.optString("key", "enter").lowercase()
        val ok = when (key) {
            "back", "hide_keyboard" -> svc.performGlobalNamedAction("back")
            "home" -> svc.performGlobalNamedAction("home")
            "recents" -> svc.performGlobalNamedAction("recents")
            "enter", "search", "done" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val (node, _) = svc.findMatchingNode(NodeSelector(editableOnly = true))
                    if (node != null) {
                        try {
                            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                        } finally {
                            @Suppress("DEPRECATION")
                            runCatching { node.recycle() }
                        }
                    } else {
                        false
                    }
                } else {
                    false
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
        svc: AgentAccessibilityService,
        action: JSONObject,
        longClick: Boolean,
        humanize: HumanizeMode,
        t0: Long,
    ): ExecResult {
        val selector = NodeSelector.fromJson(action.optJSONObject("selector"))
        val (node, summary) = svc.findMatchingNode(selector)
        val touchPoint = summary?.let { Humanizer.jitterPointInBounds(it.bounds, humanize) }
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
                val ok = svc.dispatchNormTap(touchPoint.first, touchPoint.second, dur, sx, sy)
                AgentRuntime.log("L2", "node未命中，拟人坐标点击($touchPoint, ${dur}ms) ok=$ok")
                return ExecResult(
                    ok = ok,
                    executorActual = "a11y",
                    fallbackReason = if (ok) null else "a11y_node_not_found",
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
            // In humanized modes, dispatch real touch MotionEvent inside jittered safe bounds first
            // so risk-control SDKs observe genuine ACTION_DOWN -> ACTION_MOVE -> ACTION_UP rather than synthetic ACTION_CLICK.
            if (humanize != HumanizeMode.OFF && touchPoint != null) {
                val dur = if (longClick) {
                    Humanizer.gaussianLong(action.optLong("ms", 680L).toDouble(), 75.0, 520L, 1100L)
                } else {
                    Humanizer.tapDwellMs(humanize)
                }
                val (sx, sy) = Humanizer.tapMicroSlipPx(humanize)
                var ok = svc.dispatchNormTap(touchPoint.first, touchPoint.second, dur, sx, sy)
                if (!ok) {
                    ok = performClickUpTree(node, targetAction)
                }
                ok
            } else {
                var ok = performClickUpTree(node, targetAction)
                if (!ok && touchPoint != null) {
                    val dur = if (longClick) action.optLong("ms", 650L) else 55L
                    ok = svc.dispatchNormTap(touchPoint.first, touchPoint.second, dur)
                }
                ok
            }
        } finally {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }

        AgentRuntime.log("L2", "${if (longClick) "long_click" else "click"}_node(${humanize.wireValue}) ok=$performed pt=$touchPoint")
        return ExecResult(
            ok = performed,
            executorActual = "a11y",
            fallbackReason = if (performed) null else "a11y_action_rejected",
            detail = "node=${summary?.text?.take(20) ?: summary?.res ?: touchPoint}",
            latencyMs = System.currentTimeMillis() - t0,
            resolvedCenterNorm = touchPoint,
        )
    }

    private fun performClickUpTree(start: AccessibilityNodeInfo, actionId: Int): Boolean {
        val isLong = actionId == AccessibilityNodeInfo.ACTION_LONG_CLICK
        if ((isLong && start.isLongClickable) || (!isLong && start.isClickable)) {
            if (start.performAction(actionId)) return true
        }
        var current = start.parent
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

    private suspend fun setText(
        svc: AgentAccessibilityService,
        action: JSONObject,
        humanize: HumanizeMode,
        t0: Long,
    ): ExecResult {
        val text = action.optString("text", "")
        val clearFirst = action.optBoolean("clear_first", true)
        val append = action.optBoolean("append", false)
        val submit = action.optBoolean("submit", false)
        val selObj = action.optJSONObject("selector")
        val selector = if (selObj != null && selObj.length() > 0) {
            NodeSelector.fromJson(selObj)
        } else {
            NodeSelector(editableOnly = true)
        }
        val (node, summary) = svc.findMatchingNode(selector)
        val center = summary?.let { Humanizer.jitterPointInBounds(it.bounds, humanize) }
            ?: if (action.has("x") && action.has("y")) {
                Humanizer.jitterCoord(action.optInt("x"), action.optInt("y"), humanize, maxRadius = 6)
            } else {
                null
            }

        if (node == null) {
            return ExecResult(
                ok = false,
                executorActual = "a11y",
                fallbackReason = "a11y_node_not_found",
                detail = "editable node not found",
                latencyMs = System.currentTimeMillis() - t0,
                resolvedCenterNorm = center,
            )
        }

        val (ok, reason) = try {
            if (node.isPassword) {
                false to "a11y_password_field"
            } else {
                // Humanized focus via real touch inside input bounds first
                if (humanize != HumanizeMode.OFF && center != null) {
                    val (sx, sy) = Humanizer.tapMicroSlipPx(humanize)
                    svc.dispatchNormTap(center.first, center.second, Humanizer.tapDwellMs(humanize), sx, sy)
                    delay(Humanizer.focusToPasteDelayMs(humanize))
                } else {
                    node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    delay(80)
                }

                val existingText = node.text?.toString().orEmpty()
                val finalText = when {
                    append && !clearFirst -> existingText + text
                    else -> text
                }

                if (clearFirst && !append && existingText.isNotEmpty()) {
                    val emptyArgs = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                    }
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, emptyArgs)
                    delay(Humanizer.keyCadenceDelayMs(humanize))
                }

                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText)
                }
                val setOk = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (setOk && submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    delay(Humanizer.keyCadenceDelayMs(humanize) + 80L)
                    node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
                setOk to if (setOk) null else "a11y_action_rejected"
            }
        } finally {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }

        AgentRuntime.log("L2", "set_text(${text.take(16)}, clear=$clearFirst) ok=$ok reason=$reason")
        return ExecResult(
            ok = ok,
            executorActual = "a11y",
            fallbackReason = reason,
            detail = "set_text(${text.take(16)})",
            latencyMs = System.currentTimeMillis() - t0,
            resolvedCenterNorm = center,
        )
    }

    private suspend fun scrollNode(
        svc: AgentAccessibilityService,
        action: JSONObject,
        humanize: HumanizeMode,
        t0: Long,
    ): ExecResult {
        val dir = action.optString("direction", "down").lowercase()
        val selObj = action.optJSONObject("selector")
        val selector = if (selObj != null && selObj.length() > 0) {
            NodeSelector.fromJson(selObj)
        } else {
            NodeSelector(scrollableOnly = true)
        }

        val (x1, y1, x2, y2) = when (dir) {
            "up" -> listOf(510, 310, 495, 750)
            "left" -> listOf(810, 510, 190, 495)
            "right" -> listOf(190, 510, 810, 495)
            else -> listOf(515, 755, 495, 305)
        }

        // In humanized modes, prefer curved Bezier touch swipe (real finger scroll events) over synthetic ACTION_SCROLL
        if (humanize != HumanizeMode.OFF) {
            val prof = Humanizer.buildSwipeProfile(x1, y1, x2, y2, requestedMs = 420L, mode = humanize)
            val ok = svc.dispatchNormSwipe(
                prof.x1, prof.y1, prof.x2, prof.y2, prof.durationMs,
                ctrlX = prof.ctrlX,
                ctrlY = prof.ctrlY,
            )
            AgentRuntime.log("L2", "human_scroll($dir, ${prof.durationMs}ms) ok=$ok")
            return ExecResult(
                ok = ok,
                executorActual = "a11y",
                fallbackReason = if (ok) null else "a11y_action_rejected",
                detail = "human_scroll($dir)",
                latencyMs = System.currentTimeMillis() - t0,
            )
        }

        var ok = false
        val (node, _) = svc.findMatchingNode(selector)
        if (node != null) {
            try {
                val actId = if (dir == "up" || dir == "right") {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                }
                ok = node.performAction(actId)
            } finally {
                @Suppress("DEPRECATION")
                runCatching { node.recycle() }
            }
        }
        if (!ok) {
            ok = svc.dispatchNormSwipe(x1, y1, x2, y2, 300L)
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

    private suspend fun waitNode(
        svc: AgentAccessibilityService,
        action: JSONObject,
        t0: Long,
    ): ExecResult {
        val selector = NodeSelector.fromJson(action.optJSONObject("selector"))
        val state = action.optString("state", "appear").lowercase()
        val timeoutMs = action.optLong("timeout_ms", 5000L).coerceIn(300L, 20_000L)
        val deadline = System.currentTimeMillis() + timeoutMs

        while (System.currentTimeMillis() <= deadline) {
            val (node, summary) = svc.findMatchingNode(selector)
            val found = node != null
            @Suppress("DEPRECATION")
            runCatching { node?.recycle() }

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
