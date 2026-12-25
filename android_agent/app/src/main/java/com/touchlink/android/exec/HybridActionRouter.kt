package com.touchlink.android.exec

import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.NodeSelector
import com.touchlink.android.a11y.UiTreeSnapshot
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.wechat.SOURCE_PROOF_OCR_CONTACT_PROFILE
import com.touchlink.android.wechat.WeChatIsolationController
import com.touchlink.android.wechat.WeChatVerifiedSendOcr
import kotlinx.coroutines.delay
import org.json.JSONObject
import kotlin.random.Random

internal interface RouterA11yBridge {
    fun hasService(): Boolean
    fun currentPackage(): String
    suspend fun waitForUiSettled(minWaitMs: Long, quietMs: Long, maxWaitMs: Long)
    fun captureUiTree(maxNodes: Int, updateCache: Boolean): UiTreeSnapshot?
    fun eventsSince(sinceMs: Long): List<String>
    fun resolveSelectorCenter(selObj: JSONObject, humanize: HumanizeMode, snapshotId: String?): Pair<Int, Int>?
}

private object DefaultRouterA11yBridge : RouterA11yBridge {
    override fun hasService(): Boolean = AgentAccessibilityService.instance != null

    override fun currentPackage(): String = AgentAccessibilityService.currentPackage.value

    override suspend fun waitForUiSettled(minWaitMs: Long, quietMs: Long, maxWaitMs: Long) {
        AgentAccessibilityService.instance?.waitForUiSettled(
            minWaitMs = minWaitMs,
            quietMs = quietMs,
            maxWaitMs = maxWaitMs,
        )
    }

    override fun captureUiTree(maxNodes: Int, updateCache: Boolean): UiTreeSnapshot? =
        AgentAccessibilityService.instance?.captureUiTree(maxNodes = maxNodes, updateCache = updateCache)

    override fun eventsSince(sinceMs: Long): List<String> =
        AgentAccessibilityService.instance?.eventsSince(sinceMs).orEmpty()

    override fun resolveSelectorCenter(
        selObj: JSONObject,
        humanize: HumanizeMode,
        snapshotId: String?,
    ): Pair<Int, Int>? {
        val svc = AgentAccessibilityService.instance ?: return null
        val (node, summary) = svc.findMatchingNode(NodeSelector.fromJson(selObj), snapshotId)
        @Suppress("DEPRECATION")
        runCatching { node?.recycle() }
        return summary?.let { Humanizer.jitterPointInBounds(it.bounds, humanize) }
    }
}

class HybridActionRouter internal constructor(
    val intentExecutor: IntentExecutor,
    val a11yExecutor: A11yExecutor,
    val esp32Executor: Esp32Executor,
    private val guard: ActionIsolationGuard,
    private val bridge: RouterA11yBridge,
) {
    constructor(
        intentExecutor: IntentExecutor,
        a11yExecutor: A11yExecutor,
        esp32Executor: Esp32Executor,
    ) : this(
        intentExecutor = intentExecutor,
        a11yExecutor = a11yExecutor,
        esp32Executor = esp32Executor,
        guard = ActionIsolationGuard(),
        bridge = DefaultRouterA11yBridge,
    )

    suspend fun execute(action: JSONObject, policy: ExecPolicy): ExecResult {
        val type = action.optString("type", "").lowercase()
        val humanize = policy.humanize

        val (baseline, initialBlocked) = guard.begin(action)
        if (initialBlocked != null) {
            AgentRuntime.log("ISO", "[${initialBlocked.errorCode}] 本地阻断动作($type)")
            return initialBlocked
        }

        fun verifyGuard(): ExecResult? {
            val blocked = guard.verify(action, baseline)
            if (blocked != null) {
                AgentRuntime.log("ISO", "[${blocked.errorCode}] 本地阻断动作($type)")
            }
            return blocked
        }

        val dispatchGuard: () -> ExecResult? = { verifyGuard() }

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

        // Controlled OCR verified-send path (single focused primary WeChat window, empty a11y tree).
        val requireVerifiedStable = action.optBoolean("require_verified_stable_contact", false)
        val expectedStable = action.optString("expected_stable_contact_id", "").trim()
        val activeOcrContact = WeChatIsolationController.engine.getActiveVerifiedContact(System.currentTimeMillis())
            ?.takeIf {
                it.sourceProof == SOURCE_PROOF_OCR_CONTACT_PROFILE &&
                    it.serverVerificationId.isNotBlank() &&
                    !it.isServerReceiptExpired(System.currentTimeMillis())
            }
        if (requireVerifiedStable && expectedStable.isNotEmpty() && activeOcrContact != null &&
            activeOcrContact.stableContactId == expectedStable
        ) {
            val svc = AgentAccessibilityService.instance
            if (svc != null) {
                if (type == "set_text") {
                    val r = WeChatVerifiedSendOcr.executeVerifiedOcrSetText(svc, null, action, ::verifyGuard)
                    if (r.ok) {
                        svc.waitForUiSettled(minWaitMs = 260L, quietMs = 240L, maxWaitMs = policy.settleWaitMs)
                    }
                    return r
                }
                if (type == "tap") {
                    val r = WeChatVerifiedSendOcr.executeVerifiedOcrTap(svc, null, action, ::verifyGuard)
                    if (r.ok) {
                        svc.waitForUiSettled(minWaitMs = 260L, quietMs = 240L, maxWaitMs = policy.settleWaitMs)
                    }
                    return r
                }
            }
        }

        verifyGuard()?.let { return it }

        val currentPkg = bridge.currentPackage()

        // Step 0: Direct L3 ESP32 actions or forced hardware policy
        val isExplicitEspAction = type.startsWith("esp_")
        val isPkgForcedEsp = currentPkg.isNotBlank() && currentPkg in policy.esp32OnlyPackages
        if (isExplicitEspAction || policy.executor == "esp32") {
            val center = resolvePointIfA11yAvailable(action, humanize, policy.snapshotId)
            verifyGuard()?.let { return it }
            val espRes = esp32Executor.executeWithGuard(
                action = action,
                overrideCenter = center,
                fallbackReason = if (isPkgForcedEsp) "pkg_forced_esp32" else null,
                humanize = humanize,
                guardCheck = dispatchGuard,
            )
            if (!espRes.ok && ActionIsolationGuard.isBlockedResult(espRes)) return espRes
            return attachExpectIfNeeded(espRes, policy, beforeHash = null)
        }

        // Step 1: L1 Native Intent / System API fast path
        if (intentExecutor.canHandle(type) || policy.executor == "intent") {
            verifyGuard()?.let { return it }
            val res = intentExecutor.executeWithGuard(action, dispatchGuard)
            if (!res.ok && ActionIsolationGuard.isBlockedResult(res)) return res
            if (res.ok && (type == "open_app" || type == "open_uri")) {
                bridge.waitForUiSettled(
                    minWaitMs = if (humanize == HumanizeMode.STEALTH) 550L else 380L,
                    quietMs = 300L,
                    maxWaitMs = policy.settleWaitMs.coerceAtLeast(1150L),
                )
            }
            return attachExpectIfNeeded(res, policy, beforeHash = null)
        }

        // Stealth hardware-preferred mode: use ESP32 HID directly when ready
        if (humanize == HumanizeMode.STEALTH && policy.executor == "auto" && esp32Executor.isReady() && canFallbackToEsp32(type)) {
            val pt = resolvePointIfA11yAvailable(action, humanize, policy.snapshotId)
            val needsCoords = type in setOf("click_node", "long_click_node", "tap_coord", "double_tap")
            if (!needsCoords || pt != null) {
                verifyGuard()?.let { return it }
                AgentRuntime.log("RTR", "Stealth 模式: 直走 ESP32 物理输入 ($type)")
                val res = esp32Executor.executeWithGuard(
                    action = action,
                    overrideCenter = pt,
                    fallbackReason = "stealth_hw_preferred",
                    humanize = humanize,
                    guardCheck = dispatchGuard,
                )
                if (!res.ok && ActionIsolationGuard.isBlockedResult(res)) return res
                if (res.ok) {
                    bridge.waitForUiSettled(minWaitMs = 260L, quietMs = 240L, maxWaitMs = policy.settleWaitMs)
                    return attachExpectIfNeeded(res, policy, beforeHash = null)
                }
                verifyGuard()?.let { return it }
            }
        }

        // If current package is marked esp32-only for UI interactions, skip L2 A11y
        if (isPkgForcedEsp) {
            AgentRuntime.log("RTR", "包名 $currentPkg 命中强制硬件策略，直走 ESP32")
            val center = resolvePointIfA11yAvailable(action, humanize, policy.snapshotId)
            verifyGuard()?.let { return it }
            val res = esp32Executor.executeWithGuard(
                action = action,
                overrideCenter = center,
                fallbackReason = "pkg_forced_esp32",
                humanize = humanize,
                guardCheck = dispatchGuard,
            )
            if (!res.ok && ActionIsolationGuard.isBlockedResult(res)) return res
            return attachExpectIfNeeded(res, policy, beforeHash = null)
        }

        // If A11y is disabled (e.g., Clean-OS phone pool), route directly to ESP32 if allowed
        if (!a11yExecutor.isAvailable()) {
            return if (policy.fallback == "esp32" && canFallbackToEsp32(type)) {
                verifyGuard()?.let { return it }
                AgentRuntime.log("RTR", "无障碍未启用，降级至 ESP32 执行 $type")
                esp32Executor.executeWithGuard(
                    action = action,
                    fallbackReason = "a11y_disabled",
                    humanize = humanize,
                    guardCheck = dispatchGuard,
                )
            } else {
                ExecResult(false, "a11y", fallbackReason = "a11y_disabled", errorCode = "A11Y_OFF", detail = "AccessibilityService unavailable")
            }
        }

        // Step 2: L2 Accessibility execution + safe change/expect verification (never overwrites snapshot cache!)
        val shouldVerify = policy.verifyChange && type in setOf("click_node", "long_click_node", "tap_coord", "double_tap")
        val hasBridgeSvc = bridge.hasService()
        val beforeSnap = if ((shouldVerify || policy.expect != null) && hasBridgeSvc) {
            bridge.captureUiTree(maxNodes = 90, updateCache = false)
        } else null
        val beforeHash = if (beforeSnap != null && beforeSnap.nodes.isNotEmpty()) beforeSnap.treeHash else null
        val beforeActionTs = System.currentTimeMillis()

        verifyGuard()?.let { return it }
        val l2Result = a11yExecutor.executeWithGuard(
            action = action,
            humanize = humanize,
            snapshotId = policy.snapshotId,
            guardCheck = dispatchGuard,
        )
        if (!l2Result.ok && ActionIsolationGuard.isBlockedResult(l2Result)) return l2Result

        if (l2Result.ok) {
            // If caller specified an explicit post-condition (`expect`), verify it directly!
            if (policy.expect != null && hasBridgeSvc) {
                val met = a11yExecutor.verifyExpect(policy.expect, beforeHash)
                if (met || !policy.idempotent || policy.fallback != "esp32" || l2Result.resolvedCenterNorm == null) {
                    return l2Result.copy(expectMet = met)
                }
                verifyGuard()?.let { return it }
                AgentRuntime.log("RTR", "动作未达成 expect 断言，安全降级 ESP32 重试")
                val espRes = esp32Executor.executeWithGuard(
                    action = action,
                    overrideCenter = l2Result.resolvedCenterNorm,
                    fallbackReason = "expect_not_met",
                    humanize = humanize,
                    guardCheck = dispatchGuard,
                )
                if (!espRes.ok && ActionIsolationGuard.isBlockedResult(espRes)) return espRes
                val metAfter = a11yExecutor.verifyExpect(policy.expect, beforeHash)
                return espRes.copy(expectMet = metAfter)
            }

            if (!shouldVerify || beforeHash == null || !hasBridgeSvc) {
                if (hasBridgeSvc && type in setOf("click_node", "tap_coord", "scroll_node", "swipe_coord", "drag", "global_action")) {
                    bridge.waitForUiSettled(minWaitMs = 260L, quietMs = 240L, maxWaitMs = policy.settleWaitMs)
                }
                return l2Result
            }
            bridge.waitForUiSettled(
                minWaitMs = policy.verifyWaitMs.coerceAtMost(350L),
                quietMs = 260L,
                maxWaitMs = policy.settleWaitMs,
            )

            // Guard against accidental double-tap on non-idempotent buttons (send/submit/pay):
            // 1) If idempotent == false -> NEVER blindly double-tap with ESP32.
            // 2) If system delivered VIEW_CLICKED / VIEW_SCROLLED / VIEW_TEXT_CHANGED / WINDOW_STATE / TOAST -> action succeeded!
            val deliveredEvents = bridge.eventsSince(beforeActionTs)
            val afterHash = bridge.captureUiTree(maxNodes = 90, updateCache = false)?.treeHash ?: ""
            if (!policy.idempotent || deliveredEvents.isNotEmpty() || afterHash != beforeHash) {
                return l2Result
            }
            // Genuine zero-effect click on an idempotent target -> safe fallback to ESP32 hardware touch
            if (policy.fallback == "esp32" && l2Result.resolvedCenterNorm != null) {
                verifyGuard()?.let { return it }
                AgentRuntime.log("RTR", "无障碍点击后零事件且界面无变化，自动降级 ESP32 硬件点击 ${l2Result.resolvedCenterNorm}")
                return esp32Executor.executeWithGuard(
                    action = action,
                    overrideCenter = l2Result.resolvedCenterNorm,
                    fallbackReason = "a11y_no_ui_change",
                    humanize = humanize,
                    guardCheck = dispatchGuard,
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
                verifyGuard()?.let { return it }
                val reason = l2Result.fallbackReason ?: "a11y_action_rejected"
                AgentRuntime.log("RTR", "L2($type) 失败 [$reason]，自动降级 ESP32")
                val espRes = esp32Executor.executeWithGuard(
                    action = action,
                    overrideCenter = center,
                    fallbackReason = reason,
                    humanize = humanize,
                    guardCheck = dispatchGuard,
                )
                if (!espRes.ok && ActionIsolationGuard.isBlockedResult(espRes)) return espRes
                return attachExpectIfNeeded(espRes, policy, beforeHash)
            }
        }

        return l2Result
    }

    private suspend fun attachExpectIfNeeded(res: ExecResult, policy: ExecPolicy, beforeHash: String?): ExecResult {
        if (!res.ok || policy.expect == null) return res
        val met = a11yExecutor.verifyExpect(policy.expect, beforeHash)
        return res.copy(expectMet = met)
    }

    private fun resolvePointIfA11yAvailable(
        action: JSONObject,
        humanize: HumanizeMode,
        snapshotId: String?,
    ): Pair<Int, Int>? {
        val selObj = action.optJSONObject("selector")
        if (bridge.hasService() && selObj != null && selObj.length() > 0) {
            bridge.resolveSelectorCenter(selObj, humanize, snapshotId)?.let { return it }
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
        "pinch",
        "rotate",
        "press_key",
        "global_action",
    )
}
