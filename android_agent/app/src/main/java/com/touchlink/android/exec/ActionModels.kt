package com.touchlink.android.exec

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.WindowManager
import com.touchlink.android.BuildConfig
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.ObserveTreeDiagStage
import com.touchlink.android.a11y.OcrTextBox
import com.touchlink.android.a11y.OcrTreeFuser
import com.touchlink.android.a11y.ScreenshotCaptureResult
import com.touchlink.android.a11y.SomAnnotator
import com.touchlink.android.a11y.UiTreeExtractDiagStats
import com.touchlink.android.a11y.UiTreeExtractor
import com.touchlink.android.a11y.UiTreeSnapshot
import com.touchlink.android.capture.CausalFrameGate
import com.touchlink.android.capture.ScreenCaptureManager
import com.touchlink.android.overlay.CaptureOverlayGate
import com.touchlink.android.wechat.GuardDecision
import com.touchlink.android.wechat.OBSERVE_PURPOSE_VERIFIED_SEND_CHAT
import com.touchlink.android.wechat.OBSERVE_PURPOSE_UNREAD_RECONCILE
import com.touchlink.android.wechat.UnreadReconcileBindingEpoch
import com.touchlink.android.wechat.VerifiedContactSession
import com.touchlink.android.wechat.VisibleWindowMeta
import com.touchlink.android.wechat.WECHAT_PACKAGE
import com.touchlink.android.wechat.WeChatActionKind
import com.touchlink.android.wechat.WeChatGuardEngine
import com.touchlink.android.wechat.WeChatInAppAccountDetector
import com.touchlink.android.wechat.WeChatIsolationController
import com.touchlink.android.wechat.WeChatReconcileOcrHomeList
import com.touchlink.android.wechat.WeChatSlot
import com.touchlink.android.wechat.WeChatVerifiedSendOcr
import com.touchlink.android.wechat.WeChatWindowSource
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max

data class ExecPolicy(
    val executor: String = "auto", // auto | intent | a11y | esp32
    val fallback: String = "esp32", // esp32 | none
    val humanize: HumanizeMode = HumanizeMode.STEALTH,
    val verifyChange: Boolean = true,
    val verifyWaitMs: Long = 380L,
    val settleWaitMs: Long = 900L,
    val esp32OnlyPackages: Set<String> = emptySet(),
    val jitterMinMs: Long = 0L,
    val jitterMaxMs: Long = 0L,
    val snapshotId: String? = null,
    val idempotent: Boolean = true,
    val expect: JSONObject? = null,
    val deadlineMs: Long = 0L,
    val safetyNet: Boolean = true,
    val strictRefResolution: Boolean = true,
    val pixelSafetyNet: Boolean = true,
    val pixelCheckMinAgeMs: Long = 1200L,
    val safetyMode: SafetyGate.Mode = SafetyGate.Mode.PAYMENTS,
    val blockedPackages: Set<String> = emptySet(),
    val approvalTreeHash: String? = null,
) {
    companion object {
        fun fromJson(obj: JSONObject?): ExecPolicy {
            if (obj == null) return ExecPolicy()
            val pkgSet = mutableSetOf<String>()
            val arr = obj.optJSONArray("esp32_only_packages")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val p = arr.optString(i, "").trim()
                    if (p.isNotEmpty()) pkgSet.add(p)
                }
            }
            val blockedSet = mutableSetOf<String>()
            val blockedArr = obj.optJSONArray("blocked_packages")
            if (blockedArr != null) {
                for (i in 0 until blockedArr.length()) {
                    val p = blockedArr.optString(i, "").trim()
                    if (p.isNotEmpty()) blockedSet.add(p)
                }
            }
            val jitter = obj.optJSONArray("human_jitter_ms")
            val jMin = if (jitter != null && jitter.length() >= 1) jitter.optLong(0, 0L) else 0L
            val jMax = if (jitter != null && jitter.length() >= 2) jitter.optLong(1, jMin) else jMin
            val humanizeRaw = if (obj.has("humanize")) obj.optString("humanize", "stealth") else "stealth"
            return ExecPolicy(
                executor = obj.optString("executor", "auto").lowercase(),
                fallback = obj.optString("fallback", "esp32").lowercase(),
                humanize = HumanizeMode.fromString(humanizeRaw),
                verifyChange = obj.optBoolean("verify_change", true),
                verifyWaitMs = obj.optLong("verify_wait_ms", 380L).coerceIn(100L, 2500L),
                settleWaitMs = obj.optLong("settle_wait_ms", 900L).coerceIn(200L, 3000L),
                esp32OnlyPackages = pkgSet,
                jitterMinMs = jMin.coerceIn(0L, 1500L),
                jitterMaxMs = jMax.coerceIn(jMin.coerceIn(0L, 1500L), 2500L),
                snapshotId = obj.optString("snapshot_id", "").ifBlank { null },
                idempotent = obj.optBoolean("idempotent", true),
                expect = obj.optJSONObject("expect"),
                deadlineMs = obj.optLong("deadline_ms", 0L).coerceIn(0L, 180_000L),
                safetyNet = obj.optBoolean("safety_net", true),
                strictRefResolution = obj.optBoolean("strict_ref_resolution", true),
                pixelSafetyNet = obj.optBoolean("pixel_safety_net", true),
                pixelCheckMinAgeMs = obj.optLong("pixel_check_min_age_ms", 1200L).coerceIn(0L, 30_000L),
                safetyMode = SafetyGate.Mode.fromString(obj.optString("safety_mode", "payments")),
                blockedPackages = blockedSet,
                approvalTreeHash = obj.optString("approval_tree_hash", "").ifBlank { null },
            )
        }
    }
}

data class ExecResult(
    val ok: Boolean,
    val executorActual: String,
    val fallbackReason: String? = null,
    val detail: String = "",
    val latencyMs: Long = 0L,
    val resolvedCenterNorm: Pair<Int, Int>? = null,
    val data: JSONObject? = null,
    val expectMet: Boolean? = null,
    val errorCode: String? = null,
    val deliveryState: String = "", // not_dispatched | dispatched_verified | dispatched_unverified
    val retryDisposition: String = "", // safe | unsafe
) {
    companion object {
        const val DELIVERY_NOT_DISPATCHED = "not_dispatched"
        const val DELIVERY_DISPATCHED_VERIFIED = "dispatched_verified"
        const val DELIVERY_DISPATCHED_UNVERIFIED = "dispatched_unverified"
        const val RETRY_SAFE = "safe"
        const val RETRY_UNSAFE = "unsafe"
    }

    fun afterDispatch(): ExecResult = copy(
        deliveryState = DELIVERY_DISPATCHED_UNVERIFIED, retryDisposition = RETRY_UNSAFE,
    )

    fun effectiveDeliveryState(): String {
        if (deliveryState.isNotBlank()) return deliveryState
        return when {
            ok -> DELIVERY_DISPATCHED_VERIFIED
            executorActual == "esp32" -> DELIVERY_DISPATCHED_UNVERIFIED
            errorCode in setOf(
                "STALE_REF",
                "AMBIGUOUS_TARGET",
                "STALE_GENERATION",
                "SAFETY_NET_OCCUPIED",
                "SAFETY_NET_DISAPPEARED",
                "PIXEL_SAFETY_NET_CHANGED",
                "SAFETY_GATE_BLOCKED",
                "A11Y_OFF",
                "VERIFIED_SEND_ACTION_REJECTED",
            ) -> DELIVERY_NOT_DISPATCHED
            fallbackReason in setOf(
                "a11y_disabled",
                "a11y_node_not_found",
                "a11y_password_field",
                "a11y_stale_ref",
                "a11y_ambiguous_target",
                "a11y_unsupported_action",
            ) -> DELIVERY_NOT_DISPATCHED
            errorCode in setOf("TEXT_EDIT_UNVERIFIED", "TEXT_DROP_STOPPED", "TOGGLE_STATE_UNCHANGED") ||
                fallbackReason in setOf("a11y_edit_unverified", "a11y_ime_unverified") -> DELIVERY_DISPATCHED_UNVERIFIED
            else -> DELIVERY_DISPATCHED_UNVERIFIED
        }
    }

    fun effectiveRetryDisposition(): String {
        if (retryDisposition.isNotBlank()) return retryDisposition
        return if (effectiveDeliveryState() == DELIVERY_NOT_DISPATCHED) RETRY_SAFE else RETRY_UNSAFE
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", ok)
        put("executor_actual", executorActual)
        if (!fallbackReason.isNullOrBlank()) put("fallback_reason", fallbackReason)
        if (!errorCode.isNullOrBlank()) put("error_code", errorCode)
        if (expectMet != null) put("expect_met", expectMet)
        if (detail.isNotBlank()) put("detail", detail)
        put("latency_ms", latencyMs)
        put("delivery_state", effectiveDeliveryState())
        put("retry_disposition", effectiveRetryDisposition())
        if (data != null) put("data", data)
    }
}

enum class UnreadCacheRereadSkipReason {
    NONE,
    NOT_UNREAD_RECONCILE,
    INCLUDE_TREE_FALSE,
    SCREENSHOT_NOT_ALLOWED,
    SCREEN_LOCKED,
    A11Y_UNAVAILABLE,
    CONSENT_OR_CONTINUITY_ACTIVE,
    BINDING_EPOCH_MISMATCH,
    BINDING_INVALID,
    SECOND_REFRESH_UNAVAILABLE,
    NOT_ZERO_CHILD,
    NO_SINGLE_WINDOW,
    INVALID_WINDOW_ID,
    NOT_PRIMARY_PACKAGE,
    NOT_FOCUSED_OR_ACTIVE,
    ROOT_UNREADABLE,
    CLONE_OR_UNVERIFIED_IDENTITY,
    OCCLUDED_OR_FALLBACK,
    WRONG_SCREEN_ACTIVITY,
    GUARD_NOT_PRIMARY_VERIFIED,
    API_BELOW_33,
    CLEAR_SUBTREE_REJECTED,
}

enum class UnreadCacheRereadOutcome {
    NOT_ATTEMPTED,
    SECOND_REFRESH_RECOVERED,
    ADOPTED,
    REJECTED_STILL_EMPTY,
    REJECTED_WINDOW_CHANGED,
    REJECTED_EPOCH_CHANGED,
    REJECTED_IDENTITY_OR_GUARD,
    REJECTED_NOT_FOCUSED,
    REJECTED_OCCLUDED_OR_CLONE,
    REJECTED_CLEAR_FAILED,
}

data class UnreadCacheRereadDiag(
    val purposeReconcile: Boolean = false,
    val attempted: Boolean = false,
    val skipReason: UnreadCacheRereadSkipReason = UnreadCacheRereadSkipReason.NONE,
    val outcome: UnreadCacheRereadOutcome = UnreadCacheRereadOutcome.NOT_ATTEMPTED,
    val clearSubtreeCalls: Int = 0,
    val clearSubtreeSucceeded: Boolean = false,
    val rereadCalls: Int = 0,
    val preRefreshCount: Int = 0,
    val rereadRefreshCount: Int = 0,
    val preZeroChildCount: Int = 0,
    val rereadZeroChildCount: Int = 0,
    val adopted: Boolean = false,
    val adoptedNodeCount: Int = 0,
) {
    companion object {
        fun forSkipped(
            purposeReconcile: Boolean,
            includeTree: Boolean,
            includeScreenshot: Boolean,
            fallbackReason: UnreadCacheRereadSkipReason? = null,
        ): UnreadCacheRereadDiag {
            val reason = when {
                !purposeReconcile -> UnreadCacheRereadSkipReason.NOT_UNREAD_RECONCILE
                !includeTree -> UnreadCacheRereadSkipReason.INCLUDE_TREE_FALSE
                includeScreenshot -> UnreadCacheRereadSkipReason.SCREENSHOT_NOT_ALLOWED
                fallbackReason != null -> fallbackReason
                else -> UnreadCacheRereadSkipReason.NONE
            }
            return UnreadCacheRereadDiag(
                purposeReconcile = purposeReconcile,
                skipReason = reason,
            )
        }
    }
}

internal fun formatUnreadCacheRereadDiagnostic(
    diag: UnreadCacheRereadDiag?,
    debugEnabled: Boolean = BuildConfig.DEBUG,
): String {
    if (!debugEnabled || diag == null) return ""
    return "OBS_CACHE purpose_reconcile=${diag.purposeReconcile} attempted=${diag.attempted} " +
        "skip=${diag.skipReason.name} outcome=${diag.outcome.name} " +
        "clear_calls=${diag.clearSubtreeCalls} clear_ok=${diag.clearSubtreeSucceeded} " +
        "reread_calls=${diag.rereadCalls} pre_ref=${diag.preRefreshCount} " +
        "reread_ref=${diag.rereadRefreshCount} pre_zero=${diag.preZeroChildCount} " +
        "reread_zero=${diag.rereadZeroChildCount} adopted=${diag.adopted} ext=${diag.adoptedNodeCount}"
}

internal data class UiTreeCaptureOutcome(
    val snapshot: UiTreeSnapshot?,
    val cacheRereadDiag: UnreadCacheRereadDiag? = null,
)

data class CollectedObservation(
    val snapshot: UiTreeSnapshot?,
    val envelope: JSONObject,
    val screenshotB64: String?,
    val screenshotBlocked: Boolean,
    val somApplied: Boolean,
    internal val treeDiagStats: UiTreeExtractDiagStats? = null,
    internal val debugDiagnostic: String = "",
    internal val bridgeNull: Boolean = false,
    internal val hasA11y: Boolean = false,
    internal val windowId: Int = -1,
    internal val cacheRereadDiag: UnreadCacheRereadDiag? = null,
    internal val cacheRereadDiagnostic: String = "",
)

internal fun formatObserveTreeDiagnostic(
    stats: UiTreeExtractDiagStats?,
    includeTree: Boolean,
    bridgeNull: Boolean,
    guardAllowed: Boolean,
    postGuardAllowed: Boolean,
    guardStrippedNodes: Boolean,
    envelopeNodeCount: Int,
    rpcNodeCount: Int,
    debugEnabled: Boolean = BuildConfig.DEBUG,
): String {
    if (!debugEnabled) return ""
    val eff = (stats ?: UiTreeExtractDiagStats()).copy(
        guardAllowed = guardAllowed,
        postGuardAllowed = postGuardAllowed,
        guardStrippedNodes = guardStrippedNodes || stats?.guardStrippedNodes == true,
    )
    val stage = eff.resolveStage(
        includeTree = includeTree,
        bridgeNull = bridgeNull,
        envelopeNodeCount = envelopeNodeCount,
        rpcNodeCount = rpcNodeCount,
    )
    return "OBS_TREE_DIAG stage=${stage.name} raw_win=${eff.rawWindowCount} app_win=${eff.appWindowCount} " +
        "meta=${eff.visibleMetaCount}/${eff.readableMetaCount} root_ok=${eff.rootNonNullCount} " +
        "root_ref=${eff.rootRefreshedCount} zero_child=${eff.rootZeroChildCount} " +
        "active_fb=${eff.usedActiveRootFallback} visit=${eff.visitedNodeCount} bounds=${eff.validBoundsCount} " +
        "mean=${eff.meaningfulCount} ime_eff=${eff.imeEffective} ime_abn=${eff.imeAbnormalBounds} " +
        "ime_drop=${eff.imeOccludedCount} modal_drop=${eff.modalOccludedCount} dedup=${eff.dedupedCount} " +
        "ext=${eff.extractedNodeCount} ext_blk=${eff.extractorBlocked} guard=${eff.guardAllowed}/${eff.postGuardAllowed} " +
        "guard_strip=${eff.guardStrippedNodes} inc_tree=$includeTree " +
        "env_n=$envelopeNodeCount rpc_n=$rpcNodeCount"
}

internal object ObservationGuardHelper {
    fun resolveGuardDecision(
        engine: WeChatGuardEngine,
        screenUnlocked: Boolean,
        hasA11y: Boolean,
        fallbackPkg: String,
        onScreenLockedOrInvalidated: () -> Unit,
        evaluateLiveTree: (() -> GuardDecision)?,
    ): GuardDecision {
        if (!screenUnlocked) {
            onScreenLockedOrInvalidated()
            return GuardDecision(
                allowed = false,
                errorCode = "SCREEN_LOCKED",
                reasonZh = "屏幕已锁定或熄屏，已阻断观测与截图",
                source = engine.checkScreenshotAllowed().source,
                activeCloneSlot = WeChatSlot.UNKNOWN.wire,
            )
        }
        if (hasA11y && evaluateLiveTree != null) {
            return evaluateLiveTree()
        }
        val current = engine.checkScreenshotAllowed()
        if (current.source != WeChatWindowSource.NON_WECHAT || WeChatInAppAccountDetector.isWeChatPackage(fallbackPkg)) {
            onScreenLockedOrInvalidated()
            return GuardDecision(
                allowed = false,
                errorCode = "WECHAT_SOURCE_UNKNOWN",
                reasonZh = "无障碍服务不可用，无法核验当前微信窗口来源，已阻断观测与截图",
                source = WeChatWindowSource.UNKNOWN,
                activeCloneSlot = WeChatSlot.UNKNOWN.wire,
            )
        }
        return current
    }

    fun canCaptureVerifiedSendOcrEnvelope(
        guardDecision: GuardDecision,
        windowId: Int,
    ): Boolean =
        guardDecision.allowed &&
            guardDecision.source == WeChatWindowSource.PRIMARY_VERIFIED &&
            guardDecision.inAppAccountVerified &&
            windowId > 0
}

internal data class ActionExecutionBaseline(
    val action: JSONObject,
    val kind: WeChatActionKind,
    val requireUnlocked: Boolean,
    val initialPkg: String,
    val initialWindowId: Int,
    val initialSource: WeChatWindowSource,
    val initialActiveCloneSlot: String,
    val initialObservedWechatId: String,
    val initialInAppAccountVerified: Boolean,
    val initialBoundWechatId: String,
    val initialSubscriptionId: String,
    val initialBindingVersion: Int?,
    val initialCsSlot: String,
    val initialSameDeviceDualMode: Boolean,
    val initialContact: VerifiedContactSession?,
)

internal class ActionIsolationGuard(
    private val engineProvider: () -> WeChatGuardEngine = { WeChatIsolationController.engine },
    private val currentPkgProvider: () -> String = { AgentAccessibilityService.currentPackage.value },
    private val currentWindowTitleProvider: () -> String = {
        AgentAccessibilityService.instance?.getForegroundAppWindowMeta()?.second.orEmpty()
    },
    private val currentWindowIdProvider: () -> Int = {
        AgentAccessibilityService.instance?.getForegroundAppWindowMeta()?.third ?: -1
    },
    private val screenLockedProvider: () -> Boolean = { defaultScreenLocked() },
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
    private val visibleWindowsProvider: () -> List<VisibleWindowMeta> = {
        AgentAccessibilityService.instance?.getVisibleAppWindowMetas().orEmpty()
    },
    private val singleFocusedWindowCheckProvider: (expectedPkg: String, expectedWinId: Int) -> Boolean = { pkg, winId ->
        AgentAccessibilityService.instance?.hasSingleFocusedAppWindow(pkg, winId) ?: true
    },
) {
    fun begin(action: JSONObject): Pair<ActionExecutionBaseline?, ExecResult?> {
        val blocked = verify(action, baseline = null)
        if (blocked != null) {
            return null to blocked
        }
        val nowMs = nowMsProvider()
        val engine = engineProvider()
        val type = action.optString("type", "").lowercase()
        val cfg = engine.getConfig()
        val windowDecision = engine.checkScreenshotAllowed(nowMs)
        val baseline = ActionExecutionBaseline(
            action = action,
            kind = engine.classifyActionKind(action),
            requireUnlocked = type !in LOCK_EXEMPT_TYPES,
            initialPkg = currentPkgProvider().trim(),
            initialWindowId = currentWindowIdProvider(),
            initialSource = windowDecision.source,
            initialActiveCloneSlot = windowDecision.activeCloneSlot,
            initialObservedWechatId = windowDecision.observedWechatId.trim(),
            initialInAppAccountVerified = windowDecision.inAppAccountVerified,
            initialBoundWechatId = cfg.boundWechatId.trim(),
            initialSubscriptionId = cfg.subscriptionId.trim(),
            initialBindingVersion = cfg.bindingVersion,
            initialCsSlot = cfg.normalizedCsSlot(),
            initialSameDeviceDualMode = cfg.sameDeviceDualMode,
            initialContact = engine.getActiveVerifiedContact(nowMs),
        )
        return baseline to null
    }

    fun verify(action: JSONObject, baseline: ActionExecutionBaseline? = null): ExecResult? {
        val nowMs = nowMsProvider()
        val engine = engineProvider()
        val type = action.optString("type", "").lowercase()
        val kind = engine.classifyActionKind(action)
        val actionDecision = engine.checkActionAllowed(action, nowMs)
        if (!actionDecision.allowed) {
            return blockedResult(
                errorCode = actionDecision.errorCode.ifBlank { "WECHAT_ISOLATION_BLOCKED" },
                detail = actionDecision.reasonZh.ifBlank { "已拦截未核验动作" },
            )
        }
        val requireUnlocked = baseline?.requireUnlocked ?: (type !in LOCK_EXEMPT_TYPES)
        if (requireUnlocked && screenLockedProvider()) {
            return blockedResult(
                errorCode = "SCREEN_LOCKED",
                detail = "Device keyguard is locked; wake/unlock required",
            )
        }
        if (kind == WeChatActionKind.SAFE_READONLY) {
            return null
        }

        val livePkg = currentPkgProvider().trim()
        val liveWinTitle = currentWindowTitleProvider().trim()
        val liveWinId = currentWindowIdProvider()
        val visibleWindows = visibleWindowsProvider()
        val windowDecision = engine.checkScreenshotAllowed(nowMs)

        if (visibleWindows.isNotEmpty()) {
            val hasClone = visibleWindows.any { w ->
                val isWx = WeChatInAppAccountDetector.isWeChatPackage(w.pkg)
                val unknown = !w.rootReadable || w.pkg.isBlank()
                w.osWindowUserMatchPrimary == false ||
                    ((isWx || unknown) && WeChatInAppAccountDetector.hasCloneTitleMarker(w.windowTitle))
            }
            if (hasClone) {
                return blockedResult(
                    errorCode = "CLONE_WINDOW_FORBIDDEN",
                    detail = "检测到分身微信 B 窗口可见（仅由经理操作），已拒绝执行",
                )
            }
            val wechatWins = visibleWindows.filter { w ->
                WeChatInAppAccountDetector.isWeChatPackage(w.pkg) ||
                    ((!w.rootReadable || w.pkg.isBlank()) && WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(w.windowTitle))
            }
            val unknownWins = visibleWindows.filter { !it.rootReadable || it.pkg.isBlank() }
            if (unknownWins.isNotEmpty() && (
                    wechatWins.isNotEmpty() ||
                        visibleWindows.size > 1 ||
                        (livePkg.isNotBlank() && WeChatInAppAccountDetector.isWeChatPackage(livePkg))
                    )
            ) {
                return blockedResult(
                    errorCode = "WECHAT_SOURCE_UNKNOWN",
                    detail = "检测到身份不明或跨用户隔离窗口，已安全拒绝",
                )
            }
            if (wechatWins.size > 1 || (wechatWins.isNotEmpty() && visibleWindows.size > 1)) {
                return blockedResult(
                    errorCode = "WECHAT_SOURCE_UNKNOWN",
                    detail = "检测到多窗口或浮窗与微信同时可见，无法确认单一主微信 A 隔离边界，已安全拒绝",
                )
            }
            if (wechatWins.size == 1 && windowDecision.source == WeChatWindowSource.NON_WECHAT) {
                return blockedResult(
                    errorCode = "WECHAT_SOURCE_UNKNOWN",
                    detail = "检测到微信窗口可见但缺少主微信 A 来源证明，已安全拒绝",
                )
            }
            if (wechatWins.isEmpty()) {
                if (visibleWindows.size > 1) {
                    return blockedResult(
                        errorCode = "WINDOW_CONTEXT_CHANGED",
                        detail = "检测到多窗口或附加面板同时可见，已安全停止",
                    )
                }
                if (unknownWins.isNotEmpty()) {
                    return blockedResult(
                        errorCode = "WINDOW_CONTEXT_CHANGED",
                        detail = "检测到身份不明或不可读应用窗口，已安全停止",
                    )
                }
                if (baseline != null) {
                    val sole = visibleWindows.single()
                    if (baseline.initialPkg.isNotBlank() && sole.pkg != baseline.initialPkg) {
                        return blockedResult(
                            errorCode = "WINDOW_CONTEXT_CHANGED",
                            detail = "执行期间可见应用窗口已切换，已安全停止",
                        )
                    }
                    if (baseline.initialWindowId > 0 && sole.windowId > 0 && sole.windowId != baseline.initialWindowId) {
                        return blockedResult(
                            errorCode = "WINDOW_CONTEXT_CHANGED",
                            detail = "执行期间前台窗口标识已变更，已安全停止",
                        )
                    }
                }
            }
        }

        if (livePkg.isNotBlank() && WeChatInAppAccountDetector.isWeChatPackage(livePkg)) {
            if (WeChatInAppAccountDetector.hasCloneTitleMarker(liveWinTitle)) {
                return blockedResult(
                    errorCode = "CLONE_WINDOW_FORBIDDEN",
                    detail = "当前前台为分身微信 B（仅由经理操作），已拒绝执行",
                )
            }
            if (windowDecision.source == WeChatWindowSource.NON_WECHAT) {
                return blockedResult(
                    errorCode = "WECHAT_SOURCE_UNKNOWN",
                    detail = "当前前台已切入微信但缺少主微信 A 来源证明，已安全拒绝",
                )
            }
        }

        if (baseline != null) {
            val cfg = engine.getConfig()
            if (cfg.boundWechatId.trim() != baseline.initialBoundWechatId ||
                cfg.subscriptionId.trim() != baseline.initialSubscriptionId ||
                cfg.bindingVersion != baseline.initialBindingVersion ||
                cfg.normalizedCsSlot() != baseline.initialCsSlot ||
                cfg.sameDeviceDualMode != baseline.initialSameDeviceDualMode
            ) {
                return blockedResult(
                    errorCode = "WECHAT_CONFIG_CHANGED",
                    detail = "执行期间微信账号或分身绑定配置已变更，已安全拒绝",
                )
            }
            if (windowDecision.source != baseline.initialSource) {
                val code = if (!windowDecision.allowed && windowDecision.errorCode.isNotBlank()) {
                    windowDecision.errorCode
                } else {
                    "WECHAT_WINDOW_CONTEXT_CHANGED"
                }
                val detail = if (!windowDecision.allowed && windowDecision.reasonZh.isNotBlank()) {
                    windowDecision.reasonZh
                } else {
                    "执行期间窗口来源已变化，已安全拒绝"
                }
                return blockedResult(code, detail)
            }
            if (baseline.initialActiveCloneSlot.isNotBlank() &&
                windowDecision.activeCloneSlot != baseline.initialActiveCloneSlot
            ) {
                return blockedResult(
                    errorCode = "CLONE_SLOT_CHANGED",
                    detail = "执行期间微信分身槽位状态已变化，已安全拒绝",
                )
            }
            if (baseline.initialPkg.isNotBlank() && livePkg != baseline.initialPkg) {
                return blockedResult(
                    errorCode = "WINDOW_CONTEXT_CHANGED",
                    detail = "执行期间前台应用已切换，已安全拒绝",
                )
            }
            if (baseline.initialWindowId > 0 && liveWinId != baseline.initialWindowId) {
                return blockedResult(
                    errorCode = "WINDOW_CONTEXT_CHANGED",
                    detail = "执行期间前台窗口已切换，已安全拒绝",
                )
            }
            if (baseline.initialSource == WeChatWindowSource.NON_WECHAT &&
                baseline.initialPkg.isNotBlank() &&
                baseline.initialPkg != "com.android.systemui" &&
                baseline.initialPkg != "com.touchlink.android" &&
                !singleFocusedWindowCheckProvider(baseline.initialPkg, baseline.initialWindowId)
            ) {
                return blockedResult(
                    errorCode = "WINDOW_CONTEXT_CHANGED",
                    detail = "执行期间目标窗口焦点、归属或遮挡状态已变更，已安全停止",
                )
            }
            if (baseline.initialSource == WeChatWindowSource.PRIMARY_VERIFIED) {
                if (baseline.initialObservedWechatId.isNotBlank() &&
                    windowDecision.observedWechatId.trim() != baseline.initialObservedWechatId
                ) {
                    return blockedResult(
                        errorCode = "IN_APP_ACCOUNT_SWITCHED",
                        detail = "执行期间主微信登录账号已变更，已安全拒绝",
                    )
                }
                if (baseline.initialInAppAccountVerified && !windowDecision.inAppAccountVerified) {
                    return blockedResult(
                        errorCode = "WECHAT_PRIMARY_UNVERIFIED",
                        detail = "执行期间主微信核验状态已失效，已安全拒绝",
                    )
                }
                val currentContact = engine.getActiveVerifiedContact(nowMs)
                if (baseline.initialContact != null) {
                    if (currentContact == null) {
                        return blockedResult(
                            errorCode = "STABLE_CONTACT_UNVERIFIED",
                            detail = "执行期间目标联系人核验已失效，已安全拒绝",
                        )
                    }
                    if (currentContact.stableContactId != baseline.initialContact.stableContactId ||
                        currentContact.verificationId != baseline.initialContact.verificationId ||
                        currentContact.primaryWechatId != baseline.initialContact.primaryWechatId ||
                        currentContact.windowId != baseline.initialContact.windowId ||
                        currentContact.role != baseline.initialContact.role
                    ) {
                        return blockedResult(
                            errorCode = "STABLE_CONTACT_MISMATCH",
                            detail = "执行期间目标联系人或身份核验已变更，已安全拒绝",
                        )
                    }
                } else if (currentContact != null) {
                    return blockedResult(
                        errorCode = "STABLE_CONTACT_MISMATCH",
                        detail = "执行期间当前聊天联系人状态已变化，已安全拒绝",
                    )
                }
            }
        }
        return null
    }

    private fun blockedResult(errorCode: String, detail: String): ExecResult = ExecResult(
        ok = false,
        executorActual = "local",
        errorCode = errorCode,
        detail = detail,
        deliveryState = ExecResult.DELIVERY_NOT_DISPATCHED,
        retryDisposition = ExecResult.RETRY_SAFE,
    )

    fun currentEngine(): WeChatGuardEngine = engineProvider()

    fun currentNowMs(): Long = nowMsProvider()

    fun isVerifiedPrimaryWeChatForeground(): Boolean {
        if (screenLockedProvider()) return false
        val livePkg = currentPkgProvider().trim()
        if (!WeChatInAppAccountDetector.isWeChatPackage(livePkg)) return false
        val liveWinTitle = currentWindowTitleProvider().trim()
        if (WeChatInAppAccountDetector.hasCloneTitleMarker(liveWinTitle)) return false
        val nowMs = nowMsProvider()
        val engine = engineProvider()
        val decision = engine.checkScreenshotAllowed(nowMs)
        if (!decision.allowed || decision.source != WeChatWindowSource.PRIMARY_VERIFIED || !decision.inAppAccountVerified) {
            return false
        }
        val visibleWindows = visibleWindowsProvider()
        if (visibleWindows.isNotEmpty()) {
            val only = visibleWindows.singleOrNull() ?: return false
            if (!WeChatInAppAccountDetector.isWeChatPackage(only.pkg) ||
                only.osWindowUserMatchPrimary == false ||
                WeChatInAppAccountDetector.hasCloneTitleMarker(only.windowTitle)
            ) {
                return false
            }
        }
        return true
    }

    companion object {
        private val LOCK_EXEMPT_TYPES = setOf(
            "wake_screen",
            "wait",
            "list_packages",
            "clipboard_set",
            "clipboard_get",
        )

        private val BLOCKED_ERROR_CODES = setOf(
            "SCREEN_LOCKED",
            "CLONE_CONTROL_FORBIDDEN",
            "CLONE_WINDOW_FORBIDDEN",
            "MANAGER_CLONE_INPUT_ACTIVE",
            "WECHAT_SOURCE_UNKNOWN",
            "MANAGER_INPUT_SOURCE_UNKNOWN",
            "IN_APP_ACCOUNT_SWITCHED",
            "IN_APP_ACCOUNT_SWITCH_UI",
            "DUAL_APP_CHOOSER_ACTIVE",
            "AMBIGUOUS_CONTACT_NAME",
            "STABLE_CONTACT_UNVERIFIED",
            "STABLE_CONTACT_MISMATCH",
            "WECHAT_ID_UNCONFIGURED",
            "WECHAT_PRIMARY_UNVERIFIED",
            "VERIFIED_SEND_ACTION_REJECTED",
            "WECHAT_CONFIG_CHANGED",
            "WECHAT_WINDOW_CONTEXT_CHANGED",
            "CLONE_SLOT_CHANGED",
            "WINDOW_CONTEXT_CHANGED",
            "WECHAT_ISOLATION_BLOCKED",
        )

        fun isBlockedResult(res: ExecResult): Boolean {
            if (res.ok) return false
            val code = res.errorCode?.trim().orEmpty()
            if (code in BLOCKED_ERROR_CODES) return true
            return res.executorActual == "local" && code.isNotEmpty()
        }

        fun defaultScreenLocked(): Boolean {
            val ctx = AgentAccessibilityService.instance ?: return false
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
            return km.isKeyguardLocked
        }
    }
}

internal interface ObservationBridge {
    fun hasA11y(): Boolean
    fun isDeviceUnlocked(): Boolean
    fun currentPackage(): String
    fun currentActivity(): String
    fun currentActiveWindowId(): Int
    fun captureUiTree(maxNodes: Int, maskPasswords: Boolean, updateCache: Boolean): UiTreeSnapshot?
    fun captureSubtree(
        rootNodeId: Int,
        snapshotId: String?,
        maxNodes: Int,
        maskPasswords: Boolean,
        updateCache: Boolean,
    ): UiTreeSnapshot? = null
    fun captureUiTreeForObserve(
        maxNodes: Int,
        maskPasswords: Boolean,
        updateCache: Boolean,
        purpose: String = "",
        includeScreenshot: Boolean = false,
        expectedBindingEpoch: UnreadReconcileBindingEpoch? = null,
    ): UiTreeCaptureOutcome {
        val snap = captureUiTree(
            maxNodes = maxNodes,
            maskPasswords = maskPasswords,
            updateCache = updateCache,
        )
        val diag = UnreadCacheRereadDiag.forSkipped(
            purposeReconcile = purpose.trim() == OBSERVE_PURPOSE_UNREAD_RECONCILE,
            includeTree = updateCache,
            includeScreenshot = includeScreenshot,
            fallbackReason = if (purpose.trim() == OBSERVE_PURPOSE_UNREAD_RECONCILE && updateCache && !includeScreenshot) {
                if (snap == null) UnreadCacheRereadSkipReason.A11Y_UNAVAILABLE else UnreadCacheRereadSkipReason.NOT_ZERO_CHILD
            } else {
                null
            },
        )
        return UiTreeCaptureOutcome(snapshot = snap, cacheRereadDiag = diag)
    }
    fun evaluateLiveGuard(): GuardDecision
    fun getRecentToasts(windowMs: Long): List<String>
    fun eventsSince(sinceMs: Long): List<String>
    fun clearObservationCaches()
    fun getDisplaySize(): Pair<Int, Int>
    fun supportsA11yScreenshot(): Boolean
    suspend fun takeA11yScreenshot(
        quality: Int,
        maxDim: Int,
        somNodes: List<com.touchlink.android.a11y.UiNodeSummary>?,
        overlayGate: CaptureOverlayGate?,
    ): ScreenshotCaptureResult
    fun isScreenCaptureActive(): Boolean
    fun invalidateScreenCaptureAtOrBefore(cutoffMs: Long)
    fun clearScreenCaptureCache()
    suspend fun captureMediaProjection(
        somNodes: List<com.touchlink.android.a11y.UiNodeSummary>?,
        quality: Int,
        minFrameTimeMs: Long,
    ): ScreenshotCaptureResult
    suspend fun recognizeOfflineOcrBoxes(jpegBase64: String): List<OcrTextBox> = emptyList()
    fun updateCachedSnapshot(snapshot: UiTreeSnapshot) {}
}

private class DefaultObservationBridge(
    private val context: Context,
    private val screenCapture: ScreenCaptureManager?,
) : ObservationBridge {
    override fun hasA11y(): Boolean = AgentAccessibilityService.instance != null

    override fun isDeviceUnlocked(): Boolean {
        val a11y = AgentAccessibilityService.instance
        if (a11y != null) return a11y.isDeviceInteractiveAndUnlocked()
        val pm = runCatching { context.getSystemService(Context.POWER_SERVICE) as? PowerManager }.getOrNull()
        val km = runCatching { context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager }.getOrNull()
        val interactive = pm?.isInteractive ?: true
        val locked = km?.isKeyguardLocked ?: false
        return interactive && !locked
    }

    override fun currentPackage(): String = AgentAccessibilityService.currentPackage.value

    override fun currentActivity(): String = AgentAccessibilityService.currentActivity.value

    override fun currentActiveWindowId(): Int {
        val a11y = AgentAccessibilityService.instance ?: return -1
        val metas = a11y.getVisibleAppWindowMetas()
        val wx = metas.firstOrNull { WeChatInAppAccountDetector.isWeChatPackage(it.pkg) }
        if (wx != null) return wx.windowId
        return metas.firstOrNull()?.windowId ?: a11y.getForegroundAppWindowMeta().third
    }

    override fun captureUiTree(maxNodes: Int, maskPasswords: Boolean, updateCache: Boolean): UiTreeSnapshot? =
        AgentAccessibilityService.instance?.captureUiTree(
            maxNodes = maxNodes,
            maskPasswords = maskPasswords,
            updateCache = updateCache,
        )

    override fun captureSubtree(
        rootNodeId: Int,
        snapshotId: String?,
        maxNodes: Int,
        maskPasswords: Boolean,
        updateCache: Boolean,
    ): UiTreeSnapshot? =
        AgentAccessibilityService.instance?.captureSubtree(
            rootNodeId = rootNodeId,
            snapshotId = snapshotId,
            maxNodes = maxNodes,
            maskPasswords = maskPasswords,
            updateCache = updateCache,
        )

    override fun captureUiTreeForObserve(
        maxNodes: Int,
        maskPasswords: Boolean,
        updateCache: Boolean,
        purpose: String,
        includeScreenshot: Boolean,
        expectedBindingEpoch: UnreadReconcileBindingEpoch?,
    ): UiTreeCaptureOutcome {
        val a11y = AgentAccessibilityService.instance
            ?: return UiTreeCaptureOutcome(
                snapshot = null,
                cacheRereadDiag = UnreadCacheRereadDiag.forSkipped(
                    purposeReconcile = purpose.trim() == OBSERVE_PURPOSE_UNREAD_RECONCILE,
                    includeTree = updateCache,
                    includeScreenshot = includeScreenshot,
                    fallbackReason = UnreadCacheRereadSkipReason.A11Y_UNAVAILABLE,
                ),
            )
        return a11y.captureUiTreeForObserve(
            maxNodes = maxNodes,
            maskPasswords = maskPasswords,
            updateCache = updateCache,
            observePurpose = purpose,
            includeScreenshot = includeScreenshot,
            expectedBindingEpoch = expectedBindingEpoch,
        )
    }

    override fun evaluateLiveGuard(): GuardDecision =
        AgentAccessibilityService.instance?.evaluateLiveGuardForCapture()
            ?: WeChatIsolationController.engine.checkScreenshotAllowed()

    override fun getRecentToasts(windowMs: Long): List<String> =
        AgentAccessibilityService.instance?.getRecentToasts(windowMs = windowMs).orEmpty()

    override fun eventsSince(sinceMs: Long): List<String> =
        AgentAccessibilityService.instance?.eventsSince(sinceMs).orEmpty()

    override fun clearObservationCaches() {
        AgentAccessibilityService.instance?.clearObservationCaches()
        PixelSnapshotAnchorStore.clear()
    }

    override fun getDisplaySize(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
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

    override fun supportsA11yScreenshot(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    override suspend fun takeA11yScreenshot(
        quality: Int,
        maxDim: Int,
        somNodes: List<com.touchlink.android.a11y.UiNodeSummary>?,
        overlayGate: CaptureOverlayGate?,
    ): ScreenshotCaptureResult {
        val a11y = AgentAccessibilityService.instance
            ?: return ScreenshotCaptureResult(null, "unavailable", false)
        return a11y.takeScreenshotJpegBase64(
            quality = quality,
            maxDim = maxDim,
            somNodes = somNodes,
            overlayGate = overlayGate,
        )
    }

    override fun isScreenCaptureActive(): Boolean = screenCapture?.isActive() == true

    override fun invalidateScreenCaptureAtOrBefore(cutoffMs: Long) {
        screenCapture?.invalidateFramesAtOrBefore(cutoffMs)
    }

    override fun clearScreenCaptureCache() {
        screenCapture?.clearCachedFrame()
        PixelSnapshotAnchorStore.clear()
    }

    override suspend fun captureMediaProjection(
        somNodes: List<com.touchlink.android.a11y.UiNodeSummary>?,
        quality: Int,
        minFrameTimeMs: Long,
    ): ScreenshotCaptureResult {
        val capture = screenCapture ?: return ScreenshotCaptureResult(null, "media_projection_inactive", false)
        val raw = capture.captureWithStatus(minFrameTimeMs = minFrameTimeMs)
        if (raw.jpegBase64 != null && !somNodes.isNullOrEmpty()) {
            val annotated = SomAnnotator.annotateJpegBase64(raw.jpegBase64, somNodes, quality)
            return raw.copy(jpegBase64 = annotated, somApplied = true)
        }
        return raw
    }

    override suspend fun recognizeOfflineOcrBoxes(jpegBase64: String): List<OcrTextBox> =
        OcrTreeFuser.recognizeJpegBase64OnDevice(jpegBase64)

    override fun updateCachedSnapshot(snapshot: UiTreeSnapshot) {
        AgentAccessibilityService.instance?.updateCachedSnapshot(snapshot)
    }
}

class ObservationCollector internal constructor(
    private val engine: WeChatGuardEngine,
    private val bridge: ObservationBridge,
    private val overlayGate: CaptureOverlayGate? = null,
) {
    constructor(
        context: Context,
        screenCapture: ScreenCaptureManager?,
        overlayGate: CaptureOverlayGate? = null,
    ) : this(
        engine = WeChatIsolationController.engine,
        bridge = DefaultObservationBridge(context, screenCapture),
        overlayGate = overlayGate,
    )

    @Volatile
    private var previousObservedSnapshot: UiTreeSnapshot? = null

    @Volatile
    private var lastEventCursorMs: Long = 0L

    suspend fun collect(
        includeTree: Boolean = true,
        includeScreenshot: Boolean = false,
        screenshotQuality: Int = 84,
        maxNodes: Int = 140,
        maskPasswords: Boolean = true,
        screenshotMaxDim: Int = 1440,
        somOverlay: Boolean = false,
        fuseOcr: Boolean = false,
        cropBox: IntArray? = null,
    ): JSONObject {
        return collectDetailed(
            includeTree = includeTree,
            includeScreenshot = includeScreenshot,
            screenshotQuality = screenshotQuality,
            maxNodes = maxNodes,
            maskPasswords = maskPasswords,
            screenshotMaxDim = screenshotMaxDim,
            somOverlay = somOverlay,
            fuseOcr = fuseOcr,
            cropBox = cropBox,
        ).envelope
    }

    suspend fun collectDetailed(
        includeTree: Boolean = true,
        includeScreenshot: Boolean = false,
        screenshotQuality: Int = 84,
        maxNodes: Int = 140,
        maskPasswords: Boolean = true,
        screenshotMaxDim: Int = 1440,
        somOverlay: Boolean = false,
        fuseOcr: Boolean = false,
        cropBox: IntArray? = null,
    ): CollectedObservation = collectDetailedForPurpose(
        includeTree = includeTree,
        includeScreenshot = includeScreenshot,
        screenshotQuality = screenshotQuality,
        maxNodes = maxNodes,
        maskPasswords = maskPasswords,
        screenshotMaxDim = screenshotMaxDim,
        somOverlay = somOverlay,
        fuseOcr = fuseOcr,
        cropBox = cropBox,
    )

    internal suspend fun collectDetailedForPurpose(
        includeTree: Boolean = true,
        includeScreenshot: Boolean = false,
        screenshotQuality: Int = 84,
        maxNodes: Int = 140,
        maskPasswords: Boolean = true,
        screenshotMaxDim: Int = 1440,
        somOverlay: Boolean = false,
        purpose: String = "",
        expectedBindingEpoch: UnreadReconcileBindingEpoch? = null,
        fuseOcr: Boolean = false,
        cropBox: IntArray? = null,
        rootNodeId: Int? = null,
        rootSnapshotId: String? = null,
    ): CollectedObservation {
        val hasA11y = bridge.hasA11y()
        val screenUnlocked = bridge.isDeviceUnlocked()
        val cleanPurpose = purpose.trim()
        val isUnreadReconcile = cleanPurpose == OBSERVE_PURPOSE_UNREAD_RECONCILE
        var capturedForGuard: UiTreeSnapshot? = null
        var capturedCacheDiag: UnreadCacheRereadDiag? = null
        val invalidateLockOrMissing: () -> Unit = {
            if (engine === WeChatIsolationController.engine) {
                WeChatIsolationController.onScreenLockedOrOff()
            } else {
                engine.onScreenLockedOrOff()
            }
        }
        val guardDecision = ObservationGuardHelper.resolveGuardDecision(
            engine = engine,
            screenUnlocked = screenUnlocked,
            hasA11y = hasA11y,
            fallbackPkg = bridge.currentPackage(),
            onScreenLockedOrInvalidated = invalidateLockOrMissing,
            evaluateLiveTree = if (hasA11y) {
                {
                    val outcome = bridge.captureUiTreeForObserve(
                        maxNodes = maxNodes,
                        maskPasswords = maskPasswords,
                        updateCache = includeTree,
                        purpose = cleanPurpose,
                        includeScreenshot = includeScreenshot,
                        expectedBindingEpoch = expectedBindingEpoch,
                    )
                    capturedForGuard = outcome.snapshot
                    capturedCacheDiag = outcome.cacheRereadDiag
                    engine.checkScreenshotAllowed()
                }
            } else {
                null
            },
        )
        val effectiveCacheDiag = capturedCacheDiag ?: UnreadCacheRereadDiag.forSkipped(
            purposeReconcile = isUnreadReconcile,
            includeTree = includeTree,
            includeScreenshot = includeScreenshot,
            fallbackReason = when {
                !screenUnlocked -> UnreadCacheRereadSkipReason.SCREEN_LOCKED
                !hasA11y -> UnreadCacheRereadSkipReason.A11Y_UNAVAILABLE
                else -> null
            },
        )
        val cacheDiagLine = if (isUnreadReconcile) {
            formatUnreadCacheRereadDiagnostic(effectiveCacheDiag)
        } else {
            ""
        }
        val snap: UiTreeSnapshot? = if (includeTree) capturedForGuard else null

        fun buildBaseEnvelope(pkgValue: String, actValue: String, imeVis: Boolean): JSONObject {
            val (w, h) = bridge.getDisplaySize()
            return JSONObject().apply {
                put("ts_ms", System.currentTimeMillis())
                put("pkg", pkgValue)
                put("activity", actValue)
                put("screen_w", w)
                put("screen_h", h)
                put("tree_hash", "")
                put("node_count", 0)
                put("ime_visible", imeVis)
                put("window_count", 0)
                put("nodes", JSONArray())
            }
        }

        fun returnBlocked(
            blockedDecision: GuardDecision,
            rawEnvelope: JSONObject,
            postGuardAllowedValue: Boolean = guardDecision.allowed && blockedDecision.allowed,
        ): CollectedObservation {
            previousObservedSnapshot = null
            PixelSnapshotAnchorStore.clear()
            bridge.clearObservationCaches()
            bridge.clearScreenCaptureCache()
            val preGuardCount = rawEnvelope.optJSONArray("nodes")?.length() ?: 0
            val filtered = engine.applyDecisionToObservation(
                decision = blockedDecision,
                rawEnvelope = rawEnvelope,
                rawScreenshotB64 = null,
            )
            val postCount = filtered.envelope.optJSONArray("nodes")?.length() ?: 0
            val stripped = (capturedForGuard?.debugStats?.guardStrippedNodes == true) || preGuardCount > postCount
            val baseStats = (capturedForGuard?.debugStats ?: UiTreeExtractDiagStats()).copy(
                guardAllowed = guardDecision.allowed,
                postGuardAllowed = postGuardAllowedValue,
                guardStrippedNodes = stripped,
            )
            val bridgeNullValue = includeTree && capturedForGuard == null
            val diagLine = formatObserveTreeDiagnostic(
                stats = baseStats,
                includeTree = includeTree,
                bridgeNull = bridgeNullValue,
                guardAllowed = guardDecision.allowed,
                postGuardAllowed = postGuardAllowedValue,
                guardStrippedNodes = stripped,
                envelopeNodeCount = postCount,
                rpcNodeCount = postCount,
            )
            val activeWinId = bridge.currentActiveWindowId()
            return CollectedObservation(
                snapshot = null,
                envelope = filtered.envelope,
                screenshotB64 = null,
                screenshotBlocked = true,
                somApplied = false,
                treeDiagStats = baseStats,
                debugDiagnostic = diagLine,
                bridgeNull = bridgeNullValue,
                hasA11y = hasA11y,
                windowId = activeWinId,
                cacheRereadDiag = effectiveCacheDiag,
                cacheRereadDiagnostic = cacheDiagLine,
            )
        }

        val envelope = if (snap != null) {
            snap.toJson()
        } else {
            buildBaseEnvelope(
                pkgValue = capturedForGuard?.pkg?.ifBlank { bridge.currentPackage() } ?: bridge.currentPackage(),
                actValue = if (guardDecision.allowed) {
                    capturedForGuard?.activity?.ifBlank { bridge.currentActivity() } ?: bridge.currentActivity()
                } else {
                    ""
                },
                imeVis = if (guardDecision.allowed) (capturedForGuard?.imeVisible ?: false) else false,
            )
        }

        if (!guardDecision.allowed) {
            return returnBlocked(guardDecision, envelope)
        }

        val prePkg = capturedForGuard?.pkg?.trim().orEmpty().ifBlank { bridge.currentPackage().trim() }
        val preWinId = bridge.currentActiveWindowId()
        val isWeChatContext = WeChatInAppAccountDetector.isWeChatPackage(prePkg) ||
            guardDecision.source != WeChatWindowSource.NON_WECHAT
        val wantOcrFusion = includeTree &&
            !isWeChatContext &&
            (fuseOcr || (includeScreenshot && OcrTreeFuser.shouldAutoFuseOcr(snap)))

        var activeSnap: UiTreeSnapshot? = snap
        if (includeTree && hasA11y && rootNodeId != null && rootNodeId > 0 &&
            !rootSnapshotId.isNullOrBlank() && guardDecision.source == WeChatWindowSource.NON_WECHAT &&
            !WeChatInAppAccountDetector.isWeChatPackage(snap?.pkg.orEmpty())
        ) {
            val drilled = bridge.captureSubtree(
                rootNodeId = rootNodeId,
                snapshotId = rootSnapshotId,
                maxNodes = maxNodes,
                maskPasswords = maskPasswords,
                updateCache = true,
            )
            if (drilled != null && drilled.pkg == snap?.pkg) {
                activeSnap = drilled
                val drilledJson = drilled.toJson()
                if (drilled.snapshotId.isNotEmpty()) envelope.put("snapshot_id", drilled.snapshotId)
                envelope.put("tree_hash", drilled.treeHash)
                envelope.put("node_count", drilled.nodes.size)
                envelope.put("truncated_nodes", drilled.truncatedNodes)
                envelope.put("nodes", drilledJson.optJSONArray("nodes") ?: JSONArray())
                envelope.put("subtree_root_id", rootNodeId)
            }
        }
        var finalB64: String? = null
        var somApplied = false

        if (includeScreenshot || wantOcrFusion) {
            val somNodes = if (!wantOcrFusion && includeScreenshot && somOverlay && snap != null && snap.nodes.isNotEmpty()) {
                snap.nodes
            } else {
                null
            }
            val cap: ScreenshotCaptureResult = when {
                hasA11y && bridge.supportsA11yScreenshot() -> {
                    val res = bridge.takeA11yScreenshot(
                        quality = screenshotQuality,
                        maxDim = screenshotMaxDim,
                        somNodes = somNodes,
                        overlayGate = overlayGate,
                    )
                    if (res.jpegBase64 != null || res.blocked) {
                        res
                    } else if (bridge.isScreenCaptureActive()) {
                        captureMediaProjectionWithOverlayGate(somNodes, screenshotQuality, hasA11y, invalidateLockOrMissing)
                    } else {
                        res
                    }
                }
                bridge.isScreenCaptureActive() -> {
                    captureMediaProjectionWithOverlayGate(somNodes, screenshotQuality, hasA11y, invalidateLockOrMissing)
                }
                else -> ScreenshotCaptureResult(null, "unavailable", false)
            }

            val postUnlocked = bridge.isDeviceUnlocked()
            val postGuard = if (!postUnlocked) {
                invalidateLockOrMissing()
                GuardDecision(
                    allowed = false,
                    errorCode = "SCREEN_LOCKED",
                    reasonZh = "截屏时屏幕已锁定或熄屏，已阻断画面输出",
                    source = WeChatWindowSource.UNKNOWN,
                    activeCloneSlot = WeChatSlot.UNKNOWN.wire,
                )
            } else if (hasA11y) {
                bridge.evaluateLiveGuard()
            } else {
                val cur = engine.checkScreenshotAllowed()
                if (cur.source != WeChatWindowSource.NON_WECHAT || WeChatInAppAccountDetector.isWeChatPackage(bridge.currentPackage())) {
                    invalidateLockOrMissing()
                    GuardDecision(
                        allowed = false,
                        errorCode = "WECHAT_SOURCE_UNKNOWN",
                        reasonZh = "无障碍服务不可用，无法复核截屏窗口来源，已阻断画面输出",
                        source = WeChatWindowSource.UNKNOWN,
                        activeCloneSlot = WeChatSlot.UNKNOWN.wire,
                    )
                } else {
                    cur
                }
            }
            val postPkg = bridge.currentPackage().trim()
            val postWinId = bridge.currentActiveWindowId()
            val contextSwitchedWithWeChat =
                (guardDecision.source == WeChatWindowSource.PRIMARY_VERIFIED && (
                    postGuard.source != WeChatWindowSource.PRIMARY_VERIFIED ||
                        postGuard.observedWechatId != guardDecision.observedWechatId ||
                        (preWinId > 0 && postWinId > 0 && preWinId != postWinId) ||
                        (postPkg.isNotBlank() && prePkg.isNotBlank() && postPkg != prePkg)
                    )) ||
                    (guardDecision.source == WeChatWindowSource.NON_WECHAT && postGuard.source != WeChatWindowSource.NON_WECHAT)

            val postIsolationDecision = when {
                !postGuard.allowed -> postGuard
                cap.blocked && cap.source == "blocked_wechat_isolation" -> GuardDecision(
                    allowed = false,
                    errorCode = "WECHAT_SOURCE_UNKNOWN",
                    reasonZh = "截屏期间窗口状态受微信隔离限制，已丢弃画面",
                    source = WeChatWindowSource.UNKNOWN,
                    activeCloneSlot = WeChatSlot.UNKNOWN.wire,
                )
                contextSwitchedWithWeChat -> GuardDecision(
                    allowed = false,
                    errorCode = "WECHAT_WINDOW_CONTEXT_CHANGED",
                    reasonZh = "观察后到截屏期间窗口或账号上下文已变化，已保守丢弃画面与树",
                    source = if (postGuard.source == WeChatWindowSource.NON_WECHAT) WeChatWindowSource.UNKNOWN else postGuard.source,
                    activeCloneSlot = WeChatSlot.UNKNOWN.wire,
                )
                else -> null
            }

            if (postIsolationDecision != null) {
                if (postGuard.source != WeChatWindowSource.NON_WECHAT || guardDecision.source != WeChatWindowSource.NON_WECHAT) {
                    envelope.put("pkg", WECHAT_PACKAGE)
                } else if (postPkg.isNotBlank()) {
                    envelope.put("pkg", postPkg)
                }
                return returnBlocked(postIsolationDecision, envelope)
            }

            if (wantOcrFusion && !cap.jpegBase64.isNullOrBlank()) {
                val ocrBoxes = runCatching { bridge.recognizeOfflineOcrBoxes(cap.jpegBase64) }.getOrDefault(emptyList())
                if (ocrBoxes.isNotEmpty()) {
                    val (dispW, dispH) = bridge.getDisplaySize()
                    val baseSnap = activeSnap ?: UiTreeSnapshot(
                        tsMs = System.currentTimeMillis(),
                        pkg = prePkg,
                        activity = bridge.currentActivity(),
                        screenW = dispW,
                        screenH = dispH,
                        treeHash = "",
                        nodes = emptyList(),
                        imeVisible = false,
                        windowCount = 1,
                        snapshotId = "ocr_${System.currentTimeMillis()}",
                    )
                    val fused = OcrTreeFuser.fuse(baseSnap, ocrBoxes, maxNodes = maxNodes)
                    if (fused !== baseSnap) {
                        activeSnap = fused
                        bridge.updateCachedSnapshot(fused)
                        val fusedJson = fused.toJson()
                        if (fused.snapshotId.isNotEmpty()) envelope.put("snapshot_id", fused.snapshotId)
                        envelope.put("tree_hash", fused.treeHash)
                        envelope.put("node_count", fused.nodes.size)
                        envelope.put("truncated_nodes", fused.truncatedNodes)
                        envelope.put("nodes", fusedJson.optJSONArray("nodes") ?: JSONArray())
                    }
                }
            }

            if (includeScreenshot) {
                val frameTsMs = if (cap.capturedAtMs > 0L) cap.capturedAtMs else System.currentTimeMillis()
                // Anchor unannotated grayscale pixels under snapshot_id for empty-tree pre-tap verification
                if (!cap.jpegBase64.isNullOrBlank() && !cap.blocked) {
                    val anchorSnapId = envelope.optString("snapshot_id", "").ifBlank {
                        UiTreeExtractor.nextSnapshotId().also { envelope.put("snapshot_id", it) }
                    }
                    val anchorFrame = if (cap.source == "media_projection") {
                        ScreenCaptureManager.activeInstance?.latestGrayFrame()?.takeIf {
                            it.capturedAtMs == frameTsMs
                        }
                    } else {
                        null
                    } ?: GrayFrame.fromJpegBase64(cap.jpegBase64, capturedAtMs = frameTsMs)
                    PixelSnapshotAnchorStore.put(anchorSnapId, anchorFrame)
                }

                var outJpeg = cap.jpegBase64
                var outSom = cap.somApplied
                if (wantOcrFusion && somOverlay && outJpeg != null && activeSnap != null && activeSnap.nodes.isNotEmpty()) {
                    outJpeg = SomAnnotator.annotateJpegBase64(outJpeg, activeSnap.nodes, screenshotQuality)
                    outSom = true
                }
                if (outJpeg != null && cropBox != null && cropBox.size == 4) {
                    outJpeg = SomAnnotator.cropNormalizedJpegBase64(outJpeg, cropBox, max(screenshotQuality, 86))
                    envelope.put("crop_box", JSONArray().apply { cropBox.forEach { put(it) } })
                }
                finalB64 = outJpeg
                somApplied = outSom
                if (outJpeg != null) {
                    envelope.put("screenshot_b64", outJpeg)
                    envelope.put("captured_at_ms", frameTsMs)
                    envelope.put("frame_age_ms", max(0L, System.currentTimeMillis() - frameTsMs))
                    if (cap.frameUnchangedAfterAction) {
                        envelope.put("frame_unchanged_after_action", true)
                    }
                } else {
                    envelope.put("screenshot_b64", JSONObject.NULL)
                }
                envelope.put("screenshot_source", cap.source)
                envelope.put("screenshot_blocked", cap.blocked)
                envelope.put("som_overlay", outSom)
                envelope.put("visual_hash", cap.visualHash)
            } else {
                envelope.put("screenshot_b64", JSONObject.NULL)
                envelope.put("screenshot_source", "none")
                envelope.put("screenshot_blocked", cap.blocked)
                envelope.put("som_overlay", false)
                envelope.put("visual_hash", cap.visualHash)
            }
        } else {
            envelope.put("screenshot_b64", JSONObject.NULL)
            envelope.put("screenshot_source", "none")
            envelope.put("screenshot_blocked", false)
            envelope.put("som_overlay", false)
            envelope.put("visual_hash", "")
        }

        if (activeSnap != null) {
            val diff = UiTreeExtractor.computeUiDiff(previousObservedSnapshot, activeSnap)
            if (diff != null) envelope.put("ui_diff", diff)
            previousObservedSnapshot = activeSnap
        }

        if (hasA11y) {
            val rawToasts = bridge.getRecentToasts(8_000L)
            if (rawToasts.isNotEmpty()) {
                var redactedOtp = false
                val safeToasts = rawToasts.map { t ->
                    val (masked, didMask) = SafetyGate.maskSensitiveOtpText(t)
                    if (didMask) redactedOtp = true
                    masked
                }
                envelope.put("recent_toasts", JSONArray(safeToasts))
                if (redactedOtp) envelope.put("safety_redacted", true)
            }
            val nowMs = System.currentTimeMillis()
            val evts = bridge.eventsSince(lastEventCursorMs)
            lastEventCursorMs = nowMs
            if (evts.isNotEmpty()) {
                val masked = evts.takeLast(12).map { SafetyGate.maskSensitiveOtpText(it) }
                if (masked.any { it.second }) envelope.put("safety_redacted", true)
                envelope.put("last_action_events", JSONArray(masked.map { it.first }))
            }
        }

        val annotated = engine.applyDecisionToObservation(
            decision = guardDecision,
            rawEnvelope = envelope,
            rawScreenshotB64 = finalB64,
        )
        val needsHomeListCorroboration =
            (annotated.envelope.optJSONArray("nodes")?.length() ?: 0) == 0 ||
                !WeChatReconcileOcrHomeList.hasBottomHomeTabNodes(annotated.envelope.optJSONArray("nodes"))
        if (isUnreadReconcile && includeTree && !includeScreenshot &&
            needsHomeListCorroboration &&
            guardDecision.allowed &&
            guardDecision.source == WeChatWindowSource.PRIMARY_VERIFIED
        ) {
            val ocrNodes = try {
                val svc = AgentAccessibilityService.instance
                val metas = svc?.getVisibleAppWindowMetas().orEmpty()
                val singleWin = metas.singleOrNull()
                val engineState = engine.snapshotUnreadEvidenceEngineState()
                val activity = annotated.envelope.optString("activity", "").trim().ifBlank {
                    singleWin?.let { svc?.getObservedWeChatActivityForWindow(it.windowId) }.orEmpty()
                }
                val pkg = annotated.envelope.optString("pkg", "").trim().ifBlank { prePkg }
                WeChatReconcileOcrHomeList.resolveStructuralNodes(
                    purpose = cleanPurpose,
                    includeTree = includeTree,
                    includeScreenshot = includeScreenshot,
                    currentNodeCount = 0,
                    imeVisible = (snap?.imeVisible ?: false) || (svc?.inspectImeVisibleForReconcile() ?: true),
                    screenUnlocked = screenUnlocked && bridge.isDeviceUnlocked(),
                    hasA11y = hasA11y && svc != null,
                    pkg = pkg,
                    activity = activity,
                    guardDecision = guardDecision,
                    expectedBoundWechatId = engineState.boundWechatId,
                    cloneSlotWire = annotated.envelope.optString("active_clone_slot", guardDecision.activeCloneSlot),
                    inAppAccountSwitched = engineState.inAppAccountSwitched,
                    cloneOrChooserActive = engineState.cloneOrChooserActive,
                    hasOcrConsentOrContinuity = engineState.hasOcrConsentSuspension || engineState.hasContinuityVerification,
                    visibleWindows = metas,
                    expectedWindowId = singleWin?.windowId ?: bridge.currentActiveWindowId(),
                    loadProbe = { winId ->
                        if (svc == null) {
                            null to "no_service"
                        } else {
                            WeChatReconcileOcrHomeList.captureLiveProbe(svc, overlayGate, winId, activity)
                        }
                    },
                    postShotCheck = { winId, probe ->
                        if (svc == null || !bridge.isDeviceUnlocked()) {
                            false
                        } else {
                            WeChatReconcileOcrHomeList.verifyLivePostShot(svc, engine, engineState.boundWechatId, guardDecision, winId, probe)
                        }
                    },
                )
            } catch (t: Throwable) {
                null
            }
            if (ocrNodes != null && ocrNodes.isNotEmpty()) {
                // Ensure envelope still matches guard proof before replacing partial/non-home nodes
                val recheck = engine.checkScreenshotAllowed()
                if (recheck.allowed && recheck.source == WeChatWindowSource.PRIMARY_VERIFIED &&
                    recheck.observedWechatId.trim() == guardDecision.observedWechatId.trim()
                ) {
                    WeChatReconcileOcrHomeList.annotateEnvelopeIfNeeded(annotated.envelope, ocrNodes)
                    android.util.Log.i("TouchLink", "[OCR_REC] annotated ${ocrNodes.size} structural landmark nodes")
                }
            }
        }
        if (cleanPurpose == OBSERVE_PURPOSE_VERIFIED_SEND_CHAT && includeTree && !includeScreenshot) {
            val svc = AgentAccessibilityService.instance
            if (svc != null) {
                val singleWin = svc.getVisibleAppWindowMetas().singleOrNull { it.pkg == WECHAT_PACKAGE }
                val winId = singleWin?.windowId ?: bridge.currentActiveWindowId()
                if (ObservationGuardHelper.canCaptureVerifiedSendOcrEnvelope(guardDecision, winId)) {
                    val contact = engine.getActiveVerifiedContact(System.currentTimeMillis())
                    if (contact != null) {
                        val ok = try {
                            WeChatVerifiedSendOcr.captureAndBuildEnvelope(
                                svc = svc,
                                overlayGate = overlayGate,
                                envelope = annotated.envelope,
                                guardDecision = guardDecision,
                                expectedWindowId = winId,
                                contact = contact,
                            )
                        } catch (t: Throwable) {
                            android.util.Log.w("TouchLink", "verified send OCR snapshot error: ${t::class.simpleName} ${t.message}")
                            false
                        }
                        if (!ok) {
                            android.util.Log.w("TouchLink", "[OCR_SEND] verified_send_chat snapshot did not pass OCR verification")
                        }
                    }
                }
            }
        }
        val envNodes = annotated.envelope.optJSONArray("nodes")?.length() ?: 0
        val preAnnotatedCount = envelope.optJSONArray("nodes")?.length() ?: 0
        val stripped = (capturedForGuard?.debugStats?.guardStrippedNodes == true) || preAnnotatedCount > envNodes
        val finalStats = (capturedForGuard?.debugStats ?: UiTreeExtractDiagStats()).copy(
            guardAllowed = guardDecision.allowed,
            postGuardAllowed = true,
            guardStrippedNodes = stripped,
        )
        val bridgeNullValue = includeTree && capturedForGuard == null
        val diagLine = formatObserveTreeDiagnostic(
            stats = finalStats,
            includeTree = includeTree,
            bridgeNull = bridgeNullValue,
            guardAllowed = guardDecision.allowed,
            postGuardAllowed = true,
            guardStrippedNodes = stripped,
            envelopeNodeCount = envNodes,
            rpcNodeCount = envNodes,
        )

        val activeWinId = bridge.currentActiveWindowId()
        return CollectedObservation(
            snapshot = activeSnap,
            envelope = annotated.envelope,
            screenshotB64 = annotated.screenshotB64,
            screenshotBlocked = annotated.screenshotBlocked,
            somApplied = somApplied,
            treeDiagStats = finalStats,
            debugDiagnostic = diagLine,
            bridgeNull = bridgeNullValue,
            hasA11y = hasA11y,
            windowId = activeWinId,
            cacheRereadDiag = effectiveCacheDiag,
            cacheRereadDiagnostic = cacheDiagLine,
        )
    }

    private suspend fun captureMediaProjectionWithOverlayGate(
        somNodes: List<com.touchlink.android.a11y.UiNodeSummary>?,
        quality: Int,
        hasA11y: Boolean,
        onLocked: () -> Unit,
    ): ScreenshotCaptureResult {
        if (!bridge.isDeviceUnlocked()) {
            onLocked()
            bridge.clearScreenCaptureCache()
            return ScreenshotCaptureResult(null, "blocked_wechat_isolation", blocked = true)
        }
        val preGuard = if (hasA11y) bridge.evaluateLiveGuard() else engine.checkScreenshotAllowed()
        if (!preGuard.allowed) {
            bridge.clearScreenCaptureCache()
            return ScreenshotCaptureResult(null, "blocked_wechat_isolation", blocked = true)
        }
        bridge.invalidateScreenCaptureAtOrBefore(engine.lastIsolationBlockedAtMs())
        return if (overlayGate != null) {
            overlayGate.withOverlayTemporarilyHidden {
                val innerUnlocked = bridge.isDeviceUnlocked()
                val innerGuard = if (!innerUnlocked) {
                    onLocked()
                    null
                } else if (hasA11y) {
                    bridge.evaluateLiveGuard()
                } else {
                    engine.checkScreenshotAllowed()
                }
                if (innerGuard == null || !innerGuard.allowed) {
                    bridge.clearScreenCaptureCache()
                    ScreenshotCaptureResult(null, "blocked_wechat_isolation", blocked = true)
                } else {
                    bridge.invalidateScreenCaptureAtOrBefore(engine.lastIsolationBlockedAtMs())
                    val minFreshMs = max(System.currentTimeMillis(), CausalFrameGate.minRequiredFrameTimeMs())
                    bridge.captureMediaProjection(
                        somNodes = somNodes,
                        quality = quality,
                        minFrameTimeMs = minFreshMs,
                    )
                }
            }
        } else {
            bridge.captureMediaProjection(
                somNodes = somNodes,
                quality = quality,
                minFrameTimeMs = CausalFrameGate.minRequiredFrameTimeMs(),
            )
        }
    }
}
