package com.touchlink.android.exec

import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.agent.AgentRuntime
import kotlinx.coroutines.delay
import org.json.JSONObject
import kotlin.random.Random

class HybridActionRouter(
    val intentExecutor: IntentExecutor,
    val a11yExecutor: A11yExecutor,
    val esp32Executor: Esp32Executor,
) {
    suspend fun execute(action: JSONObject, policy: ExecPolicy): ExecResult {
        val type = action.optString("type", "").lowercase()
        val currentPkg = AgentAccessibilityService.currentPackage.value
        val humanize = policy.humanize

        // Organic human reaction/reading pacing before executing actions
        val preDelay = if (policy.jitterMaxMs > 0 && policy.jitterMaxMs >= policy.jitterMinMs) {
            if (policy.jitterMaxMs == policy.jitterMinMs) {
                policy.jitterMinMs
            } else {
                Random.nextLong(policy.jitterMinMs, policy.jitterMaxMs + 1)
            }
        } else {
            Humanizer.preActionDelayMs(type, humanize)
        }
        if (preDelay > 0) delay(preDelay)

        // Wait action runs locally
        if (type == "wait") {
            val rawMs = action.optLong("ms", action.optLong("wait_ms", 800L)).coerceIn(50L, 15_000L)
            val ms = if (humanize == HumanizeMode.OFF) {
                rawMs
            } else {
                Humanizer.gaussianLong(rawMs.toDouble(), rawMs * 0.12, (rawMs * 0.75).toLong().coerceAtLeast(80L), (rawMs * 1.35).toLong().coerceAtMost(15_000L))
            }
            delay(ms)
            return ExecResult(true, "local", detail = "wait(${ms}ms)", latencyMs = ms)
        }

        // Step 0: Direct L3 ESP32 actions or forced hardware policy
        val isExplicitEspAction = type.startsWith("esp_")
        val isPkgForcedEsp = currentPkg.isNotBlank() && currentPkg in policy.esp32OnlyPackages
        if (isExplicitEspAction || policy.executor == "esp32") {
            val center = resolvePointIfA11yAvailable(action, humanize)
            return esp32Executor.execute(
                action = action,
                overrideCenter = center,
                fallbackReason = if (isPkgForcedEsp) "pkg_forced_esp32" else null,
                humanize = humanize,
            )
        }

        // Step 1: L1 Native Intent / System API fast path
        if (intentExecutor.canHandle(type) || policy.executor == "intent") {
            val res = intentExecutor.execute(action)
            if (res.ok && (type == "open_app" || type == "open_uri")) {
                AgentAccessibilityService.instance?.waitForUiSettled(
                    minWaitMs = if (humanize == HumanizeMode.STEALTH) 550L else 380L,
                    quietMs = 300L,
                    maxWaitMs = policy.settleWaitMs.coerceAtLeast(1150L),
                )
            }
            return res
        }

        // Stealth anti-risk-control mode: prefer true kernel-level ESP32 physical HID for UI touches/swipes/typing
        // whenever ESP32 is connected, while keeping L2 A11y purely for passive UI tree & SoM reading!
        if (humanize == HumanizeMode.STEALTH && policy.executor == "auto" && esp32Executor.isReady() && canFallbackToEsp32(type)) {
            val pt = resolvePointIfA11yAvailable(action, humanize)
            val needsCoords = type in setOf("click_node", "long_click_node", "tap_coord", "double_tap")
            if (!needsCoords || pt != null) {
                AgentRuntime.log("RTR", "Stealth 防风控模式: 直走 ESP32 物理输入 ($type)")
                val res = esp32Executor.execute(action, overrideCenter = pt, fallbackReason = "stealth_hw_preferred", humanize = humanize)
                if (res.ok) {
                    AgentAccessibilityService.instance?.waitForUiSettled(minWaitMs = 260L, quietMs = 240L, maxWaitMs = policy.settleWaitMs)
                    return res
                }
            }
        }

        // If current package is marked esp32-only for UI interactions, skip L2 A11y
        if (isPkgForcedEsp) {
            AgentRuntime.log("RTR", "包名 $currentPkg 命中强制硬件策略，直走 ESP32")
            val center = resolvePointIfA11yAvailable(action, humanize)
            return esp32Executor.execute(action, overrideCenter = center, fallbackReason = "pkg_forced_esp32", humanize = humanize)
        }

        // If A11y is disabled (e.g., Clean-OS phone pool), route directly to ESP32 if allowed
        if (!a11yExecutor.isAvailable()) {
            return if (policy.fallback == "esp32" && canFallbackToEsp32(type)) {
                AgentRuntime.log("RTR", "无障碍未启用，降级至 ESP32 执行 $type")
                esp32Executor.execute(action, fallbackReason = "a11y_disabled", humanize = humanize)
            } else {
                ExecResult(false, "a11y", fallbackReason = "a11y_disabled", detail = "AccessibilityService unavailable")
            }
        }

        // Step 2: L2 Accessibility execution (humanized touch gestures!) + UI Settling & change verification
        val shouldVerify = policy.verifyChange && type in setOf("click_node", "long_click_node", "tap_coord", "double_tap")
        val a11ySvc = AgentAccessibilityService.instance
        val beforeSnap = if (shouldVerify && a11ySvc != null) a11ySvc.captureUiTree(maxNodes = 90) else null
        val beforeHash = if (beforeSnap != null && beforeSnap.nodes.isNotEmpty()) beforeSnap.treeHash else null
        val beforeEventTs = a11ySvc?.lastWindowEventTimeMs() ?: 0L

        val l2Result = a11yExecutor.execute(action, humanize = humanize)

        if (l2Result.ok) {
            if (!shouldVerify || beforeHash == null || a11ySvc == null) {
                if (a11ySvc != null && type in setOf("click_node", "tap_coord", "scroll_node", "swipe_coord", "drag", "global_action")) {
                    a11ySvc.waitForUiSettled(minWaitMs = 260L, quietMs = 240L, maxWaitMs = policy.settleWaitMs)
                }
                return l2Result
            }
            a11ySvc.waitForUiSettled(
                minWaitMs = policy.verifyWaitMs.coerceAtMost(350L),
                quietMs = 260L,
                maxWaitMs = policy.settleWaitMs,
            )
            val afterEventTs = a11ySvc.lastWindowEventTimeMs()
            val afterHash = a11ySvc.captureUiTree(maxNodes = 90).treeHash
            if (afterHash != beforeHash || afterEventTs > beforeEventTs) {
                return l2Result
            }
            // Clicked via A11y but UI showed zero change -> auto-fallback to ESP32 hardware touch!
            if (policy.fallback == "esp32" && l2Result.resolvedCenterNorm != null) {
                AgentRuntime.log("RTR", "无障碍点击后界面无变化，自动降级 ESP32 硬件点击 ${l2Result.resolvedCenterNorm}")
                return esp32Executor.execute(
                    action = action,
                    overrideCenter = l2Result.resolvedCenterNorm,
                    fallbackReason = "a11y_no_ui_change",
                    humanize = humanize,
                )
            }
            return l2Result
        }

        // Step 3: L2 failed -> auto-fallback to ESP32 when permitted & coordinates exist
        if (policy.fallback == "esp32" && canFallbackToEsp32(type)) {
            val center = l2Result.resolvedCenterNorm
                ?: if (action.has("x") && action.has("y")) action.optInt("x") to action.optInt("y") else null
            val needsCoords = type in setOf("click_node", "long_click_node", "tap_coord", "double_tap")
            if (!needsCoords || center != null) {
                val reason = l2Result.fallbackReason ?: "a11y_action_rejected"
                AgentRuntime.log("RTR", "L2($type) 失败 [$reason]，自动降级 ESP32")
                return esp32Executor.execute(
                    action = action,
                    overrideCenter = center,
                    fallbackReason = reason,
                    humanize = humanize,
                )
            }
        }

        return l2Result
    }

    private fun resolvePointIfA11yAvailable(action: JSONObject, humanize: HumanizeMode): Pair<Int, Int>? {
        val svc = AgentAccessibilityService.instance
        val selObj = action.optJSONObject("selector")
        if (svc != null && selObj != null && selObj.length() > 0) {
            val (node, summary) = svc.findMatchingNode(com.touchlink.android.a11y.NodeSelector.fromJson(selObj))
            @Suppress("DEPRECATION")
            runCatching { node?.recycle() }
            if (summary != null) {
                return Humanizer.jitterPointInBounds(summary.bounds, humanize)
            }
        }
        if (action.has("x") && action.has("y")) {
            return Humanizer.jitterCoord(action.optInt("x"), action.optInt("y"), humanize, maxRadius = 6)
        }
        return null
    }

    private fun canFallbackToEsp32(type: String): Boolean = type in setOf(
        "click_node",
        "long_click_node",
        "double_tap",
        "set_text",
        "scroll_node",
        "tap_coord",
        "swipe_coord",
        "drag",
        "press_key",
        "global_action",
    )
}
