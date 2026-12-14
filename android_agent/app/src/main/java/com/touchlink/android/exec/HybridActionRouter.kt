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

        // Optional human-like pacing jitter before action
        if (policy.jitterMaxMs > 0 && policy.jitterMaxMs >= policy.jitterMinMs) {
            val jitter = if (policy.jitterMaxMs == policy.jitterMinMs) {
                policy.jitterMinMs
            } else {
                Random.nextLong(policy.jitterMinMs, policy.jitterMaxMs + 1)
            }
            if (jitter > 0) delay(jitter)
        }

        // Wait action runs locally
        if (type == "wait") {
            val ms = action.optLong("ms", action.optLong("wait_ms", 800L)).coerceIn(50L, 15_000L)
            delay(ms)
            return ExecResult(true, "local", detail = "wait(${ms}ms)", latencyMs = ms)
        }

        // Step 0: Direct L3 ESP32 actions or forced hardware policy
        val isExplicitEspAction = type.startsWith("esp_")
        val isPkgForcedEsp = currentPkg.isNotBlank() && currentPkg in policy.esp32OnlyPackages
        if (isExplicitEspAction || policy.executor == "esp32") {
            return esp32Executor.execute(
                action = action,
                fallbackReason = if (isPkgForcedEsp) "pkg_forced_esp32" else null,
            )
        }

        // Step 1: L1 Native Intent / System API fast path
        if (intentExecutor.canHandle(type) || policy.executor == "intent") {
            return intentExecutor.execute(action)
        }

        // If current package is marked esp32-only for UI interactions, skip L2 A11y
        if (isPkgForcedEsp) {
            AgentRuntime.log("RTR", "包名 $currentPkg 命中强制硬件策略，直走 ESP32")
            val center = resolveCenterIfA11yAvailable(action)
            return esp32Executor.execute(action, overrideCenter = center, fallbackReason = "pkg_forced_esp32")
        }

        // If A11y is disabled (e.g., Clean-OS phone pool), route directly to ESP32 if allowed
        if (!a11yExecutor.isAvailable()) {
            return if (policy.fallback == "esp32" && canFallbackToEsp32(type)) {
                AgentRuntime.log("RTR", "无障碍未启用，降级至 ESP32 执行 $type")
                esp32Executor.execute(action, fallbackReason = "a11y_disabled")
            } else {
                ExecResult(false, "a11y", fallbackReason = "a11y_disabled", detail = "AccessibilityService unavailable")
            }
        }

        // Step 2: L2 Accessibility execution + optional UI change verification
        val shouldVerify = policy.verifyChange && type in setOf("click_node", "long_click_node", "tap_coord")
        val a11ySvc = AgentAccessibilityService.instance
        val beforeHash = if (shouldVerify && a11ySvc != null) a11ySvc.captureUiTree(maxNodes = 90).treeHash else null
        val beforeEventTs = a11ySvc?.lastWindowEventTimeMs() ?: 0L

        val l2Result = a11yExecutor.execute(action)

        if (l2Result.ok) {
            if (!shouldVerify || beforeHash == null || a11ySvc == null) {
                return l2Result
            }
            delay(policy.verifyWaitMs)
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
                )
            }
            return l2Result
        }

        // Step 3: L2 failed -> auto-fallback to ESP32 when permitted & coordinates exist
        if (policy.fallback == "esp32" && canFallbackToEsp32(type)) {
            val center = l2Result.resolvedCenterNorm
                ?: if (action.has("x") && action.has("y")) action.optInt("x") to action.optInt("y") else null
            val needsCoords = type in setOf("click_node", "long_click_node", "tap_coord")
            if (!needsCoords || center != null) {
                val reason = l2Result.fallbackReason ?: "a11y_action_rejected"
                AgentRuntime.log("RTR", "L2($type) 失败 [$reason]，自动降级 ESP32")
                return esp32Executor.execute(
                    action = action,
                    overrideCenter = center,
                    fallbackReason = reason,
                )
            }
        }

        return l2Result
    }

    private fun resolveCenterIfA11yAvailable(action: JSONObject): Pair<Int, Int>? {
        if (action.has("x") && action.has("y")) {
            return action.optInt("x") to action.optInt("y")
        }
        val svc = AgentAccessibilityService.instance ?: return null
        val selObj = action.optJSONObject("selector") ?: return null
        val (node, summary) = svc.findMatchingNode(com.touchlink.android.a11y.NodeSelector.fromJson(selObj))
        @Suppress("DEPRECATION")
        runCatching { node?.recycle() }
        return summary?.centerNorm()
    }

    private fun canFallbackToEsp32(type: String): Boolean = type in setOf(
        "click_node",
        "long_click_node",
        "set_text",
        "scroll_node",
        "tap_coord",
        "swipe_coord",
        "global_action",
    )
}
