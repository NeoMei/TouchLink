package com.touchlink.android.exec

import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.NodeResolveStatus
import com.touchlink.android.a11y.NodeSelector
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.a11y.UiTreeSnapshot
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.capture.CausalFrameGate
import com.touchlink.android.capture.ScreenCaptureManager
import com.touchlink.android.wechat.SOURCE_PROOF_OCR_CONTACT_PROFILE
import com.touchlink.android.wechat.WeChatInAppAccountDetector
import com.touchlink.android.wechat.WeChatIsolationController
import com.touchlink.android.wechat.WeChatVerifiedSendOcr
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

internal data class RouterSelectorResolution(
    val center: Pair<Int, Int>?,
    val status: NodeResolveStatus = NodeResolveStatus.MATCHED,
    val candidates: List<UiNodeSummary> = emptyList(),
    val detail: String = "",
)

internal interface RouterA11yBridge {
    fun hasService(): Boolean
    fun currentPackage(): String
    suspend fun waitForUiSettled(minWaitMs: Long, quietMs: Long, maxWaitMs: Long)
    fun captureUiTree(maxNodes: Int, updateCache: Boolean): UiTreeSnapshot?
    fun getCachedSnapshot(snapshotId: String?): UiTreeSnapshot? = null
    fun eventsSince(sinceMs: Long): List<String>
    fun resolveSelectorCenter(selObj: JSONObject, humanize: HumanizeMode, snapshotId: String?): Pair<Int, Int>?
    fun resolveSelectorStrict(
        selObj: JSONObject,
        humanize: HumanizeMode,
        snapshotId: String?,
        strict: Boolean,
    ): RouterSelectorResolution {
        val center = resolveSelectorCenter(selObj, humanize, snapshotId)
        return RouterSelectorResolution(
            center = center,
            status = if (center != null) NodeResolveStatus.MATCHED else NodeResolveStatus.NOT_FOUND,
        )
    }
    fun getPixelAnchor(snapshotId: String?): GrayFrame? = null
    suspend fun captureLiveGrayFrame(): GrayFrame? = null
    fun onMutatingActionCompleted(ackMs: Long, settleFloorMs: Long) {}
}

internal object VerifiedSendRoutingPolicy {
    private val OCR_CONTROLLED_TYPES = setOf("set_text", "tap")

    fun shouldRejectHardwareExecutor(
        requireVerifiedStable: Boolean,
        type: String,
        policyExecutor: String,
    ): Boolean {
        if (!requireVerifiedStable) return false
        val cleanType = type.trim().lowercase()
        val cleanExecutor = policyExecutor.trim().lowercase()
        return cleanType.startsWith("esp_") || cleanExecutor == "esp32"
    }

    fun isVerifiedStableRequired(action: org.json.JSONObject): Boolean =
        action.optBoolean("require_verified_stable_contact", false) ||
            action.optString("expected_stable_contact_id", "").trim().isNotEmpty()

    fun canRouteToEsp32Fallback(
        requireVerifiedStable: Boolean,
        policyFallback: String,
    ): Boolean = !requireVerifiedStable && policyFallback == "esp32"

    fun canUseStealthEsp32(
        requireVerifiedStable: Boolean,
        humanize: HumanizeMode,
        policyExecutor: String,
    ): Boolean = !requireVerifiedStable && humanize == HumanizeMode.STEALTH && policyExecutor == "auto"

    fun isOcrControlledContext(
        requireVerifiedStable: Boolean,
        isOcrPrimary: Boolean,
        hasOcrContactSession: Boolean,
    ): Boolean = requireVerifiedStable && (isOcrPrimary || hasOcrContactSession)

    fun isSendRegionTap(type: String, y: Int): Boolean =
        type.trim().lowercase() == "tap" && y in 480..1000

    fun isSupportedOcrControlledType(type: String): Boolean =
        type.trim().lowercase() in OCR_CONTROLLED_TYPES

    fun isExplicitNonSendTapCoordinate(type: String, hasExplicitY: Boolean, y: Int): Boolean {
        if (type.trim().lowercase() != "tap" || !hasExplicitY) return false
        return y in 0 until 480
    }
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

    override fun getCachedSnapshot(snapshotId: String?): UiTreeSnapshot? =
        AgentAccessibilityService.instance?.getCachedSnapshot(snapshotId)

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

    override fun resolveSelectorStrict(
        selObj: JSONObject,
        humanize: HumanizeMode,
        snapshotId: String?,
        strict: Boolean,
    ): RouterSelectorResolution {
        val svc = AgentAccessibilityService.instance
            ?: return RouterSelectorResolution(null, NodeResolveStatus.NOT_FOUND)
        val resolved = svc.resolveMatchingNode(NodeSelector.fromJson(selObj), snapshotId, strict = strict)
        @Suppress("DEPRECATION")
        runCatching { resolved.node?.recycle() }
        return RouterSelectorResolution(
            center = resolved.summary?.let { Humanizer.jitterPointInBounds(it.bounds, humanize) },
            status = resolved.status,
            candidates = resolved.candidates,
            detail = resolved.detail,
        )
    }

    override fun getPixelAnchor(snapshotId: String?): GrayFrame? = PixelSnapshotAnchorStore.get(snapshotId)

    override suspend fun captureLiveGrayFrame(): GrayFrame? {
        val svc = AgentAccessibilityService.instance
        if (svc != null && !svc.isDeviceInteractiveAndUnlocked()) return null
        val guardDecision = svc?.evaluateLiveGuardForCapture()
            ?: WeChatIsolationController.engine.checkScreenshotAllowed()
        if (!guardDecision.allowed) return null
        ScreenCaptureManager.activeInstance?.latestGrayFrame()?.let { return it }
        if (svc != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val cap = svc.takeScreenshotJpegBase64(quality = 65, maxDim = 480, somNodes = null, overlayGate = null)
            if (!cap.blocked && !cap.jpegBase64.isNullOrBlank()) {
                return GrayFrame.fromJpegBase64(
                    cap.jpegBase64,
                    capturedAtMs = if (cap.capturedAtMs > 0L) cap.capturedAtMs else System.currentTimeMillis(),
                )
            }
        }
        return null
    }

    override fun onMutatingActionCompleted(ackMs: Long, settleFloorMs: Long) {
        CausalFrameGate.recordMutatingActionAck(ackMs = ackMs, settleFloorMs = settleFloorMs)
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
        val res = executeInternal(action, policy)
        val frameAge = res.data?.optLong("frame_age_ms", -1L) ?: -1L
        ActionDiagnosticsRing.global.record(actionType = type, result = res, frameAgeMs = frameAge)
        if (res.ok &&
            res.effectiveDeliveryState() != ExecResult.DELIVERY_NOT_DISPATCHED &&
            CausalFrameGate.isMutatingAction(type)
        ) {
            bridge.onMutatingActionCompleted(
                ackMs = System.currentTimeMillis(),
                settleFloorMs = CausalFrameGate.settleFloorForExecutor(res.executorActual),
            )
        }
        return res
    }

    private suspend fun executeInternal(action: JSONObject, policy: ExecPolicy): ExecResult {
        val rawType = action.optString("type", "").lowercase()
        val requireVerifiedStable = VerifiedSendRoutingPolicy.isVerifiedStableRequired(action)
        val expectedStable = action.optString("expected_stable_contact_id", "").trim()
        val type = rawType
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

        if (VerifiedSendRoutingPolicy.shouldRejectHardwareExecutor(requireVerifiedStable, type, policy.executor)) {
            AgentRuntime.log("ISO", "[VERIFIED_SEND_ACTION_REJECTED] 已阻断已核验发送上下文中的硬件执行路径($type)")
            return ExecResult(
                ok = false,
                executorActual = "local",
                errorCode = "VERIFIED_SEND_ACTION_REJECTED",
                detail = "hardware executor rejected when require_verified_stable_contact=true: type=$type, executor=${policy.executor}",
            )
        }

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
        val engine = guard.currentEngine()
        val nowMs = guard.currentNowMs()
        val rawActiveContact = engine.getActiveVerifiedContact(nowMs)
        val isOcrPrimaryProof = engine.isOcrPrimaryVerified()
        val isOcrContactSession = rawActiveContact?.sourceProof == SOURCE_PROOF_OCR_CONTACT_PROFILE
        val isOcrControlled = VerifiedSendRoutingPolicy.isOcrControlledContext(
            requireVerifiedStable = requireVerifiedStable,
            isOcrPrimary = isOcrPrimaryProof,
            hasOcrContactSession = isOcrContactSession,
        )
        if (isOcrControlled) {
            if (expectedStable.isBlank()) {
                return ExecResult(
                    false, "local",
                    errorCode = "STABLE_CONTACT_UNVERIFIED",
                    detail = "expected_stable_contact_id is required in OCR verified-send context",
                )
            }
            val activeOcrContact = rawActiveContact?.takeIf {
                it.sourceProof == SOURCE_PROOF_OCR_CONTACT_PROFILE &&
                    it.serverVerificationId.isNotBlank() &&
                    !it.isServerReceiptExpired(nowMs)
            }
            if (activeOcrContact == null) {
                return ExecResult(
                    false, "local",
                    errorCode = "STABLE_CONTACT_UNVERIFIED",
                    detail = "valid server-confirmed OCR contact session is missing in OCR verified-send context",
                )
            }
            if (activeOcrContact.stableContactId != expectedStable) {
                return ExecResult(
                    false, "local",
                    errorCode = "STABLE_CONTACT_MISMATCH",
                    detail = "active OCR contact (${activeOcrContact.stableContactId}) does not match expected ($expectedStable)",
                )
            }
            if (!VerifiedSendRoutingPolicy.isSupportedOcrControlledType(type)) {
                return ExecResult(
                    false, "local",
                    errorCode = "VERIFIED_SEND_ACTION_REJECTED",
                    detail = "unsupported action type in OCR verified-send context: $type",
                )
            }
            if (type == "set_text" && action.optBoolean("submit", false)) {
                return ExecResult(
                    false, "ocr_verified",
                    errorCode = "VERIFIED_SEND_ACTION_REJECTED",
                    detail = "submit not allowed in controlled set_text",
                )
            }
            val explicitY = action.optInt("y", -1)
            if (VerifiedSendRoutingPolicy.isExplicitNonSendTapCoordinate(type, action.has("y"), explicitY)) {
                return ExecResult(
                    false, "ocr_verified",
                    errorCode = "VERIFIED_SEND_ACTION_REJECTED",
                    detail = "non-send tap coordinate rejected in OCR verified-send context",
                )
            }
            val svc = AgentAccessibilityService.instance
                ?: return ExecResult(
                    false, "local",
                    errorCode = "WECHAT_PRIMARY_UNVERIFIED",
                    detail = "AccessibilityService unavailable in OCR verified-send context",
                )
            if (type == "set_text") {
                val r = WeChatVerifiedSendOcr.executeVerifiedOcrSetText(svc, null, action, ::verifyGuard)
                if (r.ok) {
                    svc.waitForUiSettled(minWaitMs = 260L, quietMs = 240L, maxWaitMs = policy.settleWaitMs)
                }
                return r
            }
            // Only tap and set_text pass isSupportedOcrControlledType above.
            val r = WeChatVerifiedSendOcr.executeVerifiedOcrTap(svc, null, action, ::verifyGuard)
            if (r.ok) {
                svc.waitForUiSettled(minWaitMs = 260L, quietMs = 240L, maxWaitMs = policy.settleWaitMs)
            }
            return r
        }

        verifyGuard()?.let { return it }

        val currentPkg = bridge.currentPackage()

        // Pre-execution Safety Net (target drift self-healing & unexpected dialog/disappearance interception)
        var effectiveAction = action
        val approved = !policy.approvalTreeHash.isNullOrBlank()
        var effectivePolicy = if (approved) policy.copy(idempotent = false, fallback = "none") else policy
        var healedCenterOverride: Pair<Int, Int>? = null
        var preValidatedLiveSnap: UiTreeSnapshot? = null
        if (!requireVerifiedStable && bridge.hasService() && PreExecutionSafetyNet.shouldValidate(action, policy)) {
            val refSnap = bridge.getCachedSnapshot(policy.snapshotId)
            val liveSnap = bridge.captureUiTree(maxNodes = 120, updateCache = false)
            preValidatedLiveSnap = liveSnap
            when (val verdict = PreExecutionSafetyNet.evaluate(action, refSnap, liveSnap, humanize)) {
                is SafetyNetVerdict.Intercepted -> {
                    AgentRuntime.log("SAFE", "[${verdict.errorCode}] 执行前安全网拦截($type): ${verdict.detail}")
                    return ExecResult(
                        ok = false,
                        executorActual = "safety_net",
                        fallbackReason = "safety_net_${verdict.category}",
                        errorCode = verdict.errorCode,
                        detail = verdict.detail,
                    )
                }
                is SafetyNetVerdict.Pass -> {
                    effectiveAction = verdict.action
                    healedCenterOverride = verdict.healedCenter
                    if (verdict.wasShifted) {
                        // Target shifted on live screen: drop stale snapshotId so executors bind against live coordinates/tree
                        effectivePolicy = effectivePolicy.copy(snapshotId = null)
                        AgentRuntime.log("SAFE", "执行前安全网坐标自愈($type): ${verdict.note}")
                    }
                }
            }
        }

        // Deterministic Human-in-the-Loop Safety Gate (blocks password managers, dangerous URI schemes, and unapproved payments)
        if (!requireVerifiedStable) {
            val safetySnap: UiTreeSnapshot? = if (bridge.hasService() && type !in setOf("wait", "list_packages")) {
                preValidatedLiveSnap
                    ?: (if (approved || !effectivePolicy.safetyNet || effectivePolicy.snapshotId == null) null
                        else bridge.getCachedSnapshot(effectivePolicy.snapshotId))
                    ?: if (approved || effectivePolicy.safetyMode != SafetyGate.Mode.OFF || currentPkg in SafetyGate.PASSWORD_MANAGER_PACKAGES || currentPkg in effectivePolicy.blockedPackages) {
                        bridge.captureUiTree(maxNodes = 120, updateCache = false).also { preValidatedLiveSnap = it }
                    } else {
                        null
                    }
            } else {
                null
            }
            val safetyVerdict = SafetyGate.evaluate(
                action = effectiveAction,
                snapshot = safetySnap,
                mode = effectivePolicy.safetyMode,
                blockedPackages = effectivePolicy.blockedPackages,
                approvalTreeHash = effectivePolicy.approvalTreeHash,
            )
            if (!safetyVerdict.allowed) {
                AgentRuntime.log("SAFE", "[SAFETY_GATE_BLOCKED] 安全门禁拦截($type/${safetyVerdict.category}): ${safetyVerdict.reason}")
                return ExecResult(
                    ok = false,
                    executorActual = "safety_gate",
                    fallbackReason = "safety_${safetyVerdict.category}",
                    errorCode = "SAFETY_GATE_BLOCKED",
                    detail = safetyVerdict.reason,
                    data = safetyVerdict.toJson(),
                )
            }
        }

        // Empty-A11y-tree / Clean-OS / pure-coordinate 64x64 local pixel patch verifier (TL-02)
        if (!requireVerifiedStable &&
            effectivePolicy.safetyNet &&
            effectivePolicy.pixelSafetyNet &&
            type in PixelPatchSafetyNet.VALIDATED_ACTIONS &&
            !effectivePolicy.snapshotId.isNullOrBlank() &&
            (preValidatedLiveSnap == null || preValidatedLiveSnap.nodes.isEmpty())
        ) {
            val targetPt = resolvePixelCheckPoint(effectiveAction, healedCenterOverride)
            if (targetPt != null) {
                val refFrame = bridge.getPixelAnchor(effectivePolicy.snapshotId)
                if (refFrame != null) {
                    val nowCheckMs = System.currentTimeMillis()
                    if (effectivePolicy.pixelCheckMinAgeMs == 0L ||
                        (nowCheckMs - refFrame.capturedAtMs) >= effectivePolicy.pixelCheckMinAgeMs
                    ) {
                        val liveFrame = bridge.captureLiveGrayFrame()
                        if (liveFrame != null) {
                            when (val pVerdict = PixelPatchSafetyNet.evaluate(
                                refFrame = refFrame,
                                liveFrame = liveFrame,
                                normX = targetPt.first,
                                normY = targetPt.second,
                                nowMs = nowCheckMs,
                                minAgeMs = effectivePolicy.pixelCheckMinAgeMs,
                            )) {
                                is PixelSafetyNetVerdict.Intercepted -> {
                                    AgentRuntime.log("SAFE", "[${pVerdict.errorCode}] 空树像素终审拦截($type): ${pVerdict.detail}")
                                    return ExecResult(
                                        ok = false,
                                        executorActual = "pixel_safety_net",
                                        fallbackReason = "pixel_safety_net_changed",
                                        errorCode = pVerdict.errorCode,
                                        detail = pVerdict.detail,
                                        data = pVerdict.metrics.toJson(),
                                    )
                                }
                                is PixelSafetyNetVerdict.Pass -> Unit
                            }
                        }
                    }
                }
            }
        }

        // Step 0: Direct L3 ESP32 actions or forced hardware policy
        val isExplicitEspAction = type.startsWith("esp_")
        val isPkgForcedEsp = currentPkg.isNotBlank() && currentPkg in effectivePolicy.esp32OnlyPackages
        if (!requireVerifiedStable && (isExplicitEspAction || effectivePolicy.executor == "esp32")) {
            val (center, strictErr) = resolvePointWithStrictCheck(
                effectiveAction, humanize, effectivePolicy.snapshotId, effectivePolicy.strictRefResolution,
                healedCenterOverride,
            )
            if (strictErr != null) return strictErr
            verifyGuard()?.let { return it }
            val espRes = esp32Executor.executeWithGuard(
                action = effectiveAction,
                overrideCenter = center,
                fallbackReason = if (isPkgForcedEsp) "pkg_forced_esp32" else null,
                humanize = humanize,
                guardCheck = dispatchGuard,
            )
            if (!espRes.ok && ActionIsolationGuard.isBlockedResult(espRes)) return espRes
            return attachExpectIfNeeded(espRes, effectivePolicy, beforeHash = null)
        }

        // Step 1: L1 Native Intent / System API fast path
        if (!requireVerifiedStable && (intentExecutor.canHandle(type) || effectivePolicy.executor == "intent")) {
            verifyGuard()?.let { return it }
            val res = intentExecutor.executeWithGuard(effectiveAction, dispatchGuard)
            if (!res.ok && ActionIsolationGuard.isBlockedResult(res)) return res
            if (res.ok && (type == "open_app" || type == "open_uri")) {
                bridge.waitForUiSettled(
                    minWaitMs = if (humanize == HumanizeMode.STEALTH) 550L else 380L,
                    quietMs = 300L,
                    maxWaitMs = effectivePolicy.settleWaitMs.coerceAtLeast(1150L),
                )
            }
            return attachExpectIfNeeded(res, effectivePolicy, beforeHash = null)
        }

        // Stealth hardware-preferred mode: use ESP32 HID directly when ready
        // Give ordinary third-party editors the verified set-text/IME path before any clipboard write.
        val preferEditor = type == "set_text" && bridge.hasService() &&
            !WeChatInAppAccountDetector.isWeChatPackage(currentPkg)
        if (!approved && !preferEditor && VerifiedSendRoutingPolicy.canUseStealthEsp32(requireVerifiedStable, humanize, effectivePolicy.executor) &&
            esp32Executor.isReady() && canFallbackToEsp32(type)
        ) {
            val (pt, strictErr) = resolvePointWithStrictCheck(
                effectiveAction, humanize, effectivePolicy.snapshotId, effectivePolicy.strictRefResolution,
                healedCenterOverride,
            )
            if (strictErr != null) return strictErr
            val needsCoords = type in setOf("click_node", "long_click_node", "tap_coord", "double_tap")
            if (!needsCoords || pt != null) {
                verifyGuard()?.let { return it }
                AgentRuntime.log("RTR", "Stealth 模式: 直走 ESP32 物理输入 ($type)")
                val res = esp32Executor.executeWithGuard(
                    action = effectiveAction,
                    overrideCenter = pt,
                    fallbackReason = "stealth_hw_preferred",
                    humanize = humanize,
                    guardCheck = dispatchGuard,
                )
                if (!res.ok && ActionIsolationGuard.isBlockedResult(res)) return res
                if (res.ok) {
                    bridge.waitForUiSettled(minWaitMs = 260L, quietMs = 240L, maxWaitMs = effectivePolicy.settleWaitMs)
                    return attachExpectIfNeeded(res, effectivePolicy, beforeHash = null)
                }
                verifyGuard()?.let { return it }
            }
        }

        // If current package is marked esp32-only for UI interactions, skip L2 A11y
        if (!requireVerifiedStable && isPkgForcedEsp) {
            AgentRuntime.log("RTR", "包名 $currentPkg 命中强制硬件策略，直走 ESP32")
            val (center, strictErr) = resolvePointWithStrictCheck(
                effectiveAction, humanize, effectivePolicy.snapshotId, effectivePolicy.strictRefResolution,
                healedCenterOverride,
            )
            if (strictErr != null) return strictErr
            verifyGuard()?.let { return it }
            val res = esp32Executor.executeWithGuard(
                action = effectiveAction,
                overrideCenter = center,
                fallbackReason = "pkg_forced_esp32",
                humanize = humanize,
                guardCheck = dispatchGuard,
            )
            if (!res.ok && ActionIsolationGuard.isBlockedResult(res)) return res
            return attachExpectIfNeeded(res, effectivePolicy, beforeHash = null)
        }

        // If A11y is disabled (e.g., Clean-OS phone pool), route directly to ESP32 if allowed
        if (!a11yExecutor.isAvailable()) {
            return if (VerifiedSendRoutingPolicy.canRouteToEsp32Fallback(requireVerifiedStable, effectivePolicy.fallback) &&
                canFallbackToEsp32(type)
            ) {
                verifyGuard()?.let { return it }
                AgentRuntime.log("RTR", "无障碍未启用，降级至 ESP32 执行 $type")
                esp32Executor.executeWithGuard(
                    action = effectiveAction,
                    overrideCenter = healedCenterOverride,
                    fallbackReason = "a11y_disabled",
                    humanize = humanize,
                    guardCheck = dispatchGuard,
                )
            } else {
                ExecResult(
                    ok = false,
                    executorActual = "a11y",
                    fallbackReason = "a11y_disabled",
                    errorCode = if (requireVerifiedStable) "VERIFIED_SEND_ACTION_REJECTED" else "A11Y_OFF",
                    detail = if (requireVerifiedStable) {
                        "verified-send requires guard-checked A11y execution, ESP32 fallback forbidden (a11y unavailable)"
                    } else {
                        "AccessibilityService unavailable"
                    },
                )
            }
        }

        // Step 2: L2 Accessibility execution + safe change/expect verification (never overwrites snapshot cache!)
        val shouldVerify = effectivePolicy.verifyChange && type in setOf("click_node", "long_click_node", "tap_coord", "double_tap")
        val hasBridgeSvc = bridge.hasService()
        val beforeSnap = if ((shouldVerify || effectivePolicy.expect != null) && hasBridgeSvc) {
            preValidatedLiveSnap ?: bridge.captureUiTree(maxNodes = 90, updateCache = false)
        } else null
        val beforeHash = if (beforeSnap != null && beforeSnap.nodes.isNotEmpty()) beforeSnap.treeHash else null
        val beforeActionTs = System.currentTimeMillis()

        verifyGuard()?.let { return it }
        val a11yAction = if (requireVerifiedStable && type == "tap") {
            JSONObject(effectiveAction.toString()).put("type", "tap_coord")
        } else {
            effectiveAction
        }
        val l2Result = a11yExecutor.executeWithGuard(
            action = a11yAction,
            humanize = humanize,
            snapshotId = effectivePolicy.snapshotId,
            guardCheck = dispatchGuard,
            allowClickFallback = !approved,
            strictRefResolution = effectivePolicy.strictRefResolution,
        )
        if (!l2Result.ok && ActionIsolationGuard.isBlockedResult(l2Result)) return l2Result
        if (!l2Result.ok && isStrictRefFailure(l2Result)) return l2Result
        if (!l2Result.ok && isUnsafeReplayFailure(l2Result, effectivePolicy)) return l2Result
        if (requireVerifiedStable && !l2Result.ok) {
            verifyGuard()?.let { return it }
            return l2Result.copy(
                errorCode = "VERIFIED_SEND_ACTION_REJECTED",
                detail = "verified-send A11y action failed (" +
                    "${l2Result.fallbackReason ?: l2Result.errorCode ?: "rejected"}); ESP32 fallback forbidden",
            )
        }

        // Even a failed expect after a verified edit must not trigger a second input via HID.
        if (preferEditor) return attachExpectIfNeeded(l2Result, effectivePolicy, beforeHash)

        if (l2Result.ok) {
            // If caller specified an explicit post-condition (`expect`), verify it directly!
            if (effectivePolicy.expect != null && hasBridgeSvc) {
                val met = a11yExecutor.verifyExpect(effectivePolicy.expect, beforeHash)
                if (met || !effectivePolicy.idempotent ||
                    !VerifiedSendRoutingPolicy.canRouteToEsp32Fallback(requireVerifiedStable, effectivePolicy.fallback) ||
                    l2Result.resolvedCenterNorm == null
                ) {
                    return l2Result.copy(expectMet = met)
                }
                verifyGuard()?.let { return it }
                AgentRuntime.log("RTR", "动作未达成 expect 断言，安全降级 ESP32 重试")
                val espRes = esp32Executor.executeWithGuard(
                    action = effectiveAction,
                    overrideCenter = healedCenterOverride ?: l2Result.resolvedCenterNorm,
                    fallbackReason = "expect_not_met",
                    humanize = humanize,
                    guardCheck = dispatchGuard,
                )
                if (!espRes.ok && ActionIsolationGuard.isBlockedResult(espRes)) return espRes
                val metAfter = a11yExecutor.verifyExpect(effectivePolicy.expect, beforeHash)
                return espRes.copy(expectMet = metAfter)
            }

            if (!shouldVerify || beforeHash == null || !hasBridgeSvc) {
                if (hasBridgeSvc && type in setOf("click_node", "tap_coord", "scroll_node", "swipe_coord", "drag", "global_action")) {
                    bridge.waitForUiSettled(minWaitMs = 260L, quietMs = 240L, maxWaitMs = effectivePolicy.settleWaitMs)
                }
                return l2Result
            }
            bridge.waitForUiSettled(
                minWaitMs = effectivePolicy.verifyWaitMs.coerceAtMost(350L),
                quietMs = 260L,
                maxWaitMs = effectivePolicy.settleWaitMs,
            )

            // Guard against accidental double-tap on non-idempotent buttons (send/submit/pay):
            // 1) If idempotent == false -> NEVER blindly double-tap with ESP32.
            // 2) If system delivered VIEW_CLICKED / VIEW_SCROLLED / VIEW_TEXT_CHANGED / WINDOW_STATE / TOAST -> action succeeded!
            val deliveredEvents = bridge.eventsSince(beforeActionTs)
            val afterHash = bridge.captureUiTree(maxNodes = 90, updateCache = false)?.treeHash ?: ""
            if (!effectivePolicy.idempotent || deliveredEvents.isNotEmpty() || afterHash != beforeHash) {
                return l2Result
            }
            // Genuine zero-effect click on an idempotent target -> safe fallback to ESP32 hardware touch
            if (VerifiedSendRoutingPolicy.canRouteToEsp32Fallback(requireVerifiedStable, effectivePolicy.fallback) &&
                l2Result.resolvedCenterNorm != null
            ) {
                verifyGuard()?.let { return it }
                AgentRuntime.log("RTR", "无障碍点击后零事件且界面无变化，自动降级 ESP32 硬件点击 ${l2Result.resolvedCenterNorm}")
                return esp32Executor.executeWithGuard(
                    action = effectiveAction,
                    overrideCenter = healedCenterOverride ?: l2Result.resolvedCenterNorm,
                    fallbackReason = "a11y_no_ui_change",
                    humanize = humanize,
                    guardCheck = dispatchGuard,
                )
            }
            return l2Result
        }

        // Step 3: L2 failed -> auto-fallback to ESP32 when permitted & coordinates exist
        if (VerifiedSendRoutingPolicy.canRouteToEsp32Fallback(requireVerifiedStable, effectivePolicy.fallback) &&
            canFallbackToEsp32(type)
        ) {
            val center = healedCenterOverride ?: l2Result.resolvedCenterNorm
                ?: if (effectiveAction.has("x") && effectiveAction.has("y")) effectiveAction.optInt("x") to effectiveAction.optInt("y") else null
            val needsCoords = type in setOf("click_node", "long_click_node", "tap_coord", "double_tap")
            if (!needsCoords || center != null) {
                verifyGuard()?.let { return it }
                val reason = l2Result.fallbackReason ?: "a11y_action_rejected"
                AgentRuntime.log("RTR", "L2($type) 失败 [$reason]，自动降级 ESP32")
                val espRes = esp32Executor.executeWithGuard(
                    action = a11yAction,
                    overrideCenter = center,
                    fallbackReason = reason,
                    humanize = humanize,
                    guardCheck = dispatchGuard,
                )
                if (!espRes.ok && ActionIsolationGuard.isBlockedResult(espRes)) return espRes
                return attachExpectIfNeeded(espRes, effectivePolicy, beforeHash)
            }
        }

        return l2Result
    }

    private suspend fun attachExpectIfNeeded(res: ExecResult, policy: ExecPolicy, beforeHash: String?): ExecResult {
        if (!res.ok || policy.expect == null) return res
        val met = a11yExecutor.verifyExpect(policy.expect, beforeHash)
        return res.copy(expectMet = met)
    }

    private fun isStrictRefFailure(res: ExecResult): Boolean =
        res.errorCode in setOf("STALE_REF", "AMBIGUOUS_TARGET") ||
            res.fallbackReason in setOf("a11y_stale_ref", "a11y_ambiguous_target")

    private fun isUnsafeReplayFailure(res: ExecResult, policy: ExecPolicy): Boolean {
        if (res.errorCode in setOf("TEXT_EDIT_UNVERIFIED", "TEXT_DROP_STOPPED", "TOGGLE_STATE_UNCHANGED")) {
            return true
        }
        if (!policy.idempotent &&
            (res.effectiveDeliveryState() == ExecResult.DELIVERY_DISPATCHED_UNVERIFIED ||
                res.effectiveRetryDisposition() == ExecResult.RETRY_UNSAFE)
        ) {
            return true
        }
        return false
    }

    private fun resolvePixelCheckPoint(
        action: JSONObject,
        healedCenter: Pair<Int, Int>?,
    ): Pair<Int, Int>? {
        if (healedCenter != null) return healedCenter
        val x = if (action.has("x")) action.optInt("x", -1) else -1
        val y = if (action.has("y")) action.optInt("y", -1) else -1
        if (x in 0..1000 && y in 0..1000) return x to y
        return null
    }

    private fun resolvePointWithStrictCheck(
        action: JSONObject,
        humanize: HumanizeMode,
        snapshotId: String?,
        strictRefResolution: Boolean,
        healedCenterOverride: Pair<Int, Int>?,
    ): Pair<Pair<Int, Int>?, ExecResult?> {
        if (healedCenterOverride != null) return healedCenterOverride to null
        val selObj = action.optJSONObject("selector")
        if (bridge.hasService() && selObj != null && selObj.length() > 0) {
            val res = bridge.resolveSelectorStrict(selObj, humanize, snapshotId, strict = strictRefResolution)
            if (strictRefResolution) {
                if (res.status == NodeResolveStatus.AMBIGUOUS) {
                    val candArr = JSONArray().apply { res.candidates.forEach { put(it.toJson()) } }
                    return null to ExecResult(
                        ok = false,
                        executorActual = "a11y",
                        fallbackReason = "a11y_ambiguous_target",
                        errorCode = "AMBIGUOUS_TARGET",
                        detail = res.detail.ifBlank {
                            "Selector matched ${res.candidates.size} distinct controls; specify selector.index or node_id"
                        },
                        data = JSONObject().put("candidates", candArr),
                    )
                }
                if (res.status == NodeResolveStatus.STALE_REF && !action.optBoolean("allow_stale_coord_fallback", false)) {
                    return null to ExecResult(
                        ok = false,
                        executorActual = "a11y",
                        fallbackReason = "a11y_stale_ref",
                        errorCode = "STALE_REF",
                        detail = res.detail.ifBlank {
                            "Snapshot node no longer exists on live screen; re-observe before clicking"
                        },
                    )
                }
            }
            if (res.center != null) return res.center to null
        }
        if (action.has("x") && action.has("y")) {
            return Humanizer.jitterCoord(action.optInt("x"), action.optInt("y"), humanize, maxRadius = 6) to null
        }
        return null to null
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
