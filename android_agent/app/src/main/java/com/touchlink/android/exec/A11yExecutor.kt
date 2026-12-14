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

    suspend fun execute(action: JSONObject): ExecResult {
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
            "click_node" -> clickNode(svc, action, longClick = false, t0 = t0)
            "long_click_node" -> clickNode(svc, action, longClick = true, t0 = t0)
            "set_text" -> setText(svc, action, t0)
            "scroll_node" -> scrollNode(svc, action, t0)
            "wait_node" -> waitNode(svc, action, t0)
            "tap_coord" -> {
                val x = action.optInt("x", 500)
                val y = action.optInt("y", 500)
                val ok = svc.dispatchNormTap(x, y)
                AgentRuntime.log("L2", "a11y tap($x,$y) ok=$ok")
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
                val ms = action.optLong("ms", 280L)
                val ok = svc.dispatchNormSwipe(x1, y1, x2, y2, ms)
                AgentRuntime.log("L2", "a11y swipe($x1,$y1->$x2,$y2) ok=$ok")
                ExecResult(
                    ok = ok,
                    executorActual = "a11y",
                    fallbackReason = if (ok) null else "a11y_action_rejected",
                    detail = "a11y swipe",
                    latencyMs = System.currentTimeMillis() - t0,
                )
            }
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

    private suspend fun clickNode(
        svc: AgentAccessibilityService,
        action: JSONObject,
        longClick: Boolean,
        t0: Long,
    ): ExecResult {
        val selector = NodeSelector.fromJson(action.optJSONObject("selector"))
        val (node, summary) = svc.findMatchingNode(selector)
        val center = summary?.centerNorm()
            ?: if (action.has("x") && action.has("y")) action.optInt("x") to action.optInt("y") else null

        if (node == null) {
            return ExecResult(
                ok = false,
                executorActual = "a11y",
                fallbackReason = "a11y_node_not_found",
                detail = "node not found for selector",
                latencyMs = System.currentTimeMillis() - t0,
                resolvedCenterNorm = center,
            )
        }

        val performed = try {
            val targetAction = if (longClick) {
                AccessibilityNodeInfo.ACTION_LONG_CLICK
            } else {
                AccessibilityNodeInfo.ACTION_CLICK
            }
            var ok = performClickUpTree(node, targetAction)
            if (!ok && center != null) {
                val dur = if (longClick) action.optLong("ms", 650L) else 55L
                ok = svc.dispatchNormTap(center.first, center.second, dur)
            }
            ok
        } finally {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }

        AgentRuntime.log("L2", "${if (longClick) "long_click" else "click"}_node ok=$performed center=$center")
        return ExecResult(
            ok = performed,
            executorActual = "a11y",
            fallbackReason = if (performed) null else "a11y_action_rejected",
            detail = "node=${summary?.text?.take(20) ?: summary?.res ?: center}",
            latencyMs = System.currentTimeMillis() - t0,
            resolvedCenterNorm = center,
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
        t0: Long,
    ): ExecResult {
        val text = action.optString("text", "")
        val submit = action.optBoolean("submit", false)
        val selObj = action.optJSONObject("selector")
        val selector = if (selObj != null && selObj.length() > 0) {
            NodeSelector.fromJson(selObj)
        } else {
            NodeSelector(editableOnly = true)
        }
        val (node, summary) = svc.findMatchingNode(selector)
        val center = summary?.centerNorm()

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
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                val setOk = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (setOk && submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    delay(120)
                    node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
                setOk to if (setOk) null else "a11y_action_rejected"
            }
        } finally {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }

        AgentRuntime.log("L2", "set_text(${text.take(16)}) ok=$ok reason=$reason")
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
        t0: Long,
    ): ExecResult {
        val dir = action.optString("direction", "down").lowercase()
        val selObj = action.optJSONObject("selector")
        val selector = if (selObj != null && selObj.length() > 0) {
            NodeSelector.fromJson(selObj)
        } else {
            NodeSelector(scrollableOnly = true)
        }

        // Prefer smooth gesture swipe for predictable paging distance
        val (x1, y1, x2, y2) = when (dir) {
            "up" -> listOf(500, 300, 500, 760)
            "left" -> listOf(820, 500, 180, 500)
            "right" -> listOf(180, 500, 820, 500)
            else -> listOf(500, 760, 500, 300) // "down" scrolls content downwards (finger swipes up)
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
