package com.touchlink.android.wechat

import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.WsConnState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import kotlin.math.abs

data class PreparePrivateChatRequest(
    val subscriptionId: String,
    val bindingVersion: Int,
    val verifiedWechatId: String,
    val stableContactId: String,
    val displayName: String,
    val role: ContactVerificationRole,
    val resumeOnly: Boolean = false,
)

data class PreparePrivateChatResult(
    val ok: Boolean,
    val contactVerificationId: String = "",
    val errorCode: String = "",
    val recoveryHintZh: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", ok)
        if (ok) {
            put("contact_verification_id", contactVerificationId)
        } else {
            put("error_code", errorCode)
        }
    }
}

internal interface PrepareHostBridge {
    fun isA11yConnected(): Boolean
    fun isDeviceUnlocked(): Boolean
    fun isDevicePaused(): Boolean
    fun isWsRegistered(): Boolean
    fun currentDeviceId(): String
    fun isPendingUploadActive(): Boolean
    fun captureWeChatObservation(): Pair<WindowObservationInput, GuardDecision>?
    suspend fun clickNode(summary: UiNodeSummary): Boolean
    suspend fun clickNode(summary: UiNodeSummary, allowSearchIme: Boolean): Boolean = clickNode(summary)
    suspend fun setNodeText(summary: UiNodeSummary, text: String): Boolean
    suspend fun performBack(): Boolean
    suspend fun waitSettled(minMs: Long = 220L, quietMs: Long = 200L, maxMs: Long = 900L)
    suspend fun pushContactVerifiedWithAck(payload: JSONObject, timeoutMs: Long): JSONObject
    fun prepareControlledSwitchOut(
        expectedLiveIdentity: WeChatLiveReceptionEngine.LiveReceptionIdentity,
        req: PreparePrivateChatRequest,
        nowMs: Long,
        reasonZh: String,
        windowInput: WindowObservationInput? = null,
    ): WeChatIsolationController.ControlledSwitchOutOutcome
    fun enableLiveReceptionAfterPrepare(
        windowInput: WindowObservationInput,
        decision: GuardDecision,
        resumeOnly: Boolean = false,
    ): LiveReceptionStepResult
    fun onLiveSessionStarted(sessionToken: Long)
}

internal class DefaultPrepareHostBridge(
    private val controller: WeChatIsolationController,
    private val deviceIdProvider: () -> String,
    private val isPendingFlush: () -> Boolean,
    private val pushVerifiedAck: suspend (JSONObject, Long) -> JSONObject,
    private val stopLiveLoop: () -> Unit,
    private val startLiveLoop: (Long) -> Unit,
) : PrepareHostBridge {
    override fun isA11yConnected(): Boolean =
        AgentAccessibilityService.connected.value && AgentAccessibilityService.instance != null

    override fun isDeviceUnlocked(): Boolean =
        AgentAccessibilityService.instance?.isDeviceInteractiveAndUnlocked() ?: false

    override fun isDevicePaused(): Boolean = AgentRuntime.devicePaused.value

    override fun isWsRegistered(): Boolean = AgentRuntime.wsState.value == WsConnState.REGISTERED

    override fun currentDeviceId(): String = deviceIdProvider().trim()

    override fun isPendingUploadActive(): Boolean =
        controller.liveEngine.getPendingCount() > 0 || isPendingFlush()

    override fun captureWeChatObservation(): Pair<WindowObservationInput, GuardDecision>? =
        AgentAccessibilityService.instance?.captureRawWeChatTreeForUserBackfill()

    override suspend fun clickNode(summary: UiNodeSummary): Boolean =
        clickNode(summary, allowSearchIme = false)

    override suspend fun clickNode(summary: UiNodeSummary, allowSearchIme: Boolean): Boolean =
        AgentAccessibilityService.instance?.clickUiNodeSummary(summary, allowSearchIme = allowSearchIme) ?: false

    override suspend fun setNodeText(summary: UiNodeSummary, text: String): Boolean =
        AgentAccessibilityService.instance?.setTextOnUiNodeSummary(summary, text) ?: false

    override suspend fun performBack(): Boolean =
        AgentAccessibilityService.instance?.performGlobalNamedAction("back") ?: false

    override suspend fun waitSettled(minMs: Long, quietMs: Long, maxMs: Long) {
        val svc = AgentAccessibilityService.instance
        if (svc != null) {
            svc.waitForUiSettled(minWaitMs = minMs, quietMs = quietMs, maxWaitMs = maxMs)
        } else {
            delay(minMs)
        }
    }

    override suspend fun pushContactVerifiedWithAck(payload: JSONObject, timeoutMs: Long): JSONObject =
        pushVerifiedAck(payload, timeoutMs)

    override fun prepareControlledSwitchOut(
        expectedLiveIdentity: WeChatLiveReceptionEngine.LiveReceptionIdentity,
        req: PreparePrivateChatRequest,
        nowMs: Long,
        reasonZh: String,
        windowInput: WindowObservationInput?,
    ): WeChatIsolationController.ControlledSwitchOutOutcome =
        controller.prepareControlledSwitchOut(
            expectedLiveIdentity = expectedLiveIdentity,
            expectedPrimaryWechatId = req.verifiedWechatId,
            expectedSubscriptionId = req.subscriptionId,
            expectedBindingVersion = req.bindingVersion,
            deviceId = currentDeviceId(),
            nowMs = nowMs,
            reasonZh = reasonZh,
            isExternalUploadInFlight = isPendingFlush,
            stopLiveLoop = stopLiveLoop,
            extraPrecheck = {
                when {
                    isDevicePaused() -> "DEVICE_PAUSED"
                    !isWsRegistered() -> "WS_OFFLINE"
                    !isA11yConnected() -> "A11Y_DISABLED"
                    !isDeviceUnlocked() -> "SCREEN_LOCKED"
                    else -> null
                }
            },
            windowInput = windowInput,
            resumeOnly = req.resumeOnly,
            targetStableContactId = req.stableContactId,
            targetRoleWire = req.role.liveWire(),
            targetDisplayName = req.displayName,
        )

    override fun enableLiveReceptionAfterPrepare(
        windowInput: WindowObservationInput,
        decision: GuardDecision,
        resumeOnly: Boolean,
    ): LiveReceptionStepResult = controller.enableLiveReception(
        windowInput = windowInput,
        guardDecision = decision,
        wsOnline = isWsRegistered(),
        screenUnlocked = isDeviceUnlocked(),
        resumeOnly = resumeOnly,
    )

    override fun onLiveSessionStarted(sessionToken: Long) {
        if (sessionToken > 0L) {
            startLiveLoop(sessionToken)
        }
    }
}

class WeChatPrivateChatPreparer internal constructor(
    private val controller: WeChatIsolationController = WeChatIsolationController,
    private val host: PrepareHostBridge,
) {
    private sealed class GuardCheck {
        data class Ok(val input: WindowObservationInput, val decision: GuardDecision) : GuardCheck()
        data class Fail(val errorCode: String) : GuardCheck()
    }

    private data class ResolvedClick(
        val node: UiNodeSummary? = null,
        val errorCode: String = "",
    )

    companion object {
        private val FORBIDDEN_BODY_KEYS = setOf(
            "content_text",
            "message",
            "text",
            "body",
            "msg",
            "reply_text",
            "content",
        )
        private val BACK_LABELS = setOf("返回", "Navigate up", "Back")
        private val MAIN_TABS = setOf("微信", "通讯录", "发现", "我")
        private val OTHER_MAIN_TAB_HEADERS = setOf("通讯录", "发现", "我", "Contacts", "Discover", "Me")
        private val WECHAT_TAB_HEADER_REGEX = Regex("^(?:微信|WeChat)(?:\\s*[（(]\\s*\\d+\\s*[)）])?$", RegexOption.IGNORE_CASE)
        private val NON_CHAT_TAB_EXCLUSIVE_LANDMARKS = setOf(
            "新的朋友",
            "仅聊天的朋友",
            "群聊",
            "标签",
            "公众号",
            "企业微信联系人",
            "朋友圈",
            "扫一扫",
            "摇一摇",
            "看一看",
            "搜一搜",
            "卡包",
            "表情",
            "设置",
            "Settings",
        )
        private val CHAT_INFO_NON_CONTACT_LABELS = setOf(
            "返回",
            "Navigate up",
            "Back",
            "聊天信息",
            "查找聊天记录",
            "消息免打扰",
            "置顶聊天",
            "提醒",
            "设置当前聊天背景",
            "清空聊天记录",
            "投诉",
        )
        private val CHAT_INFO_GROUP_MARKERS = setOf(
            "群聊名称",
            "群二维码",
            "群公告",
            "群管理",
            "我在本群的昵称",
            "群聊大小",
        )
        private val PROFILE_SEND_LABELS = setOf("发消息", "Messages", "Send Message")
        private val CHAT_SEND_LABELS = setOf("发送", "Send")
        private val WECHAT_ID_LINE_REGEX = Regex("^(?:微信号|WeChat\\s*ID)\\s*[:：]?\\s*(.+)$", RegexOption.IGNORE_CASE)
        private const val MAX_LIST_STEPS = 4
        private const val MAX_SEARCH_POLLS = 5
        private const val MAX_ENTER_CHAT_POLLS = 3
        private const val MAX_PROFILE_STEPS = 4
        private const val MAX_RETURN_CHAT_STEPS = 4
        private const val VERIFY_ACK_TIMEOUT_MS = 10_000L

        internal fun isTransientOcrWindowJitter(metas: List<VisibleWindowMeta>): Boolean {
            if (metas.isEmpty()) return true
            if (metas.size != 1) return false
            val w = metas.single()
            if (w.pkg != WECHAT_PACKAGE || w.isDialog) return false
            if (w.osWindowUserMatchPrimary == false ||
                WeChatInAppAccountDetector.hasCloneTitleMarker(w.windowTitle)
            ) return false
            return !w.isFocused || !w.isActive || !w.rootReadable || w.windowId <= 0
        }

        internal fun classifyOcrSoleWindowFailure(metas: List<VisibleWindowMeta>): String? {
            if (metas.any { it.isDialog }) return "DIALOG_ACTIVE"
            if (metas.any {
                    it.osWindowUserMatchPrimary == false ||
                        WeChatInAppAccountDetector.hasCloneTitleMarker(it.windowTitle)
                }
            ) return "CLONE_WINDOW_FORBIDDEN"
            if (metas.size != 1) return "WECHAT_SOURCE_UNKNOWN"
            val w = metas.single()
            if (w.pkg != WECHAT_PACKAGE) return "NOT_IN_WECHAT"
            if (!w.isFocused || !w.isActive || !w.rootReadable || w.windowId <= 0) {
                return "WECHAT_SOURCE_UNKNOWN"
            }
            return null
        }

        fun parseRequest(params: JSONObject): Pair<PreparePrivateChatRequest?, String> {
            for (key in FORBIDDEN_BODY_KEYS) {
                if (params.has(key) && !params.isNull(key)) {
                    return null to "MESSAGE_BODY_FORBIDDEN"
                }
            }
            val subscriptionId = params.optString("subscription_id", "").trim()
            if (subscriptionId.isEmpty()) {
                return null to "MISSING_SUBSCRIPTION_ID"
            }
            if (!params.has("binding_version") || params.isNull("binding_version")) {
                return null to "INVALID_BINDING_VERSION"
            }
            val rawVersion = params.opt("binding_version")
            val bindingVersion = when (rawVersion) {
                is Int -> rawVersion
                is Long -> if (rawVersion in 1L..Int.MAX_VALUE.toLong()) rawVersion.toInt() else -1
                else -> -1
            }
            if (bindingVersion <= 0) {
                return null to "INVALID_BINDING_VERSION"
            }
            val verifiedWechatId = params.optString("verified_wechat_id", "").trim()
            if (verifiedWechatId.isEmpty()) {
                return null to "MISSING_VERIFIED_WECHAT_ID"
            }
            val stableContactId = params.optString("stable_contact_id", "").trim()
            if (!WeChatInAppAccountDetector.isValidFullWechatId(stableContactId)) {
                return null to "INVALID_STABLE_CONTACT_ID"
            }
            if (stableContactId == verifiedWechatId) {
                return null to "CONTACT_IS_SELF_ACCOUNT"
            }
            val displayName = params.optString("display_name", "").trim()
            if (displayName.isEmpty()) {
                return null to "MISSING_DISPLAY_NAME"
            }
            val role = when (params.optString("role", "").trim().lowercase()) {
                "customer" -> ContactVerificationRole.CUSTOMER
                "operator" -> ContactVerificationRole.MANAGER
                else -> return null to "INVALID_ROLE"
            }
            val resumeOnly = if (!params.has("resume_only")) {
                false
            } else {
                when (val rawResumeOnly = params.opt("resume_only")) {
                    is Boolean -> rawResumeOnly
                    else -> return null to "INVALID_RESUME_ONLY"
                }
            }
            return PreparePrivateChatRequest(
                subscriptionId = subscriptionId,
                bindingVersion = bindingVersion,
                verifiedWechatId = verifiedWechatId,
                stableContactId = stableContactId,
                displayName = displayName,
                role = role,
                resumeOnly = resumeOnly,
            ) to ""
        }
    }

    suspend fun prepare(params: JSONObject): PreparePrivateChatResult {
        val (req, parseErr) = parseRequest(params)
        if (req == null) {
            return fail(parseErr)
        }
        val startStopSeq = controller.currentManualStopSeq()

        val nowAtStart = System.currentTimeMillis()
        var existingOcrContact = controller.engine.getActiveVerifiedContact(nowAtStart)
            ?.takeIf {
                it.sourceProof == SOURCE_PROOF_OCR_CONTACT_PROFILE &&
                    it.role == req.role &&
                    it.stableContactId == req.stableContactId
            }
        if (existingOcrContact == null) {
            val cachedOcr = controller.engine.findPermanentVerifiedContact(req.role, req.stableContactId, nowAtStart)
                ?.takeIf {
                    it.sourceProof == SOURCE_PROOF_OCR_CONTACT_PROFILE &&
                        it.subscriptionId == req.subscriptionId &&
                        it.bindingVersion == req.bindingVersion &&
                        it.primaryWechatId == req.verifiedWechatId
                }
            if (cachedOcr != null) {
                val svc = AgentAccessibilityService.instance
                if (svc == null) {
                    checkIdentityAndStopFlags(req, startStopSeq)?.let { return fail(it) }
                    return fail("A11Y_DISABLED")
                }
                var metas = svc.getVisibleAppWindowMetas()
                if (isTransientOcrWindowJitter(metas)) {
                    delay(240L)
                    checkIdentityAndStopFlags(req, startStopSeq)?.let { return fail(it) }
                    metas = svc.getVisibleAppWindowMetas()
                }
                val windowErr = classifyOcrSoleWindowFailure(metas)
                if (windowErr != null) {
                    checkIdentityAndStopFlags(req, startStopSeq)?.let { return fail(it) }
                    AgentRuntime.log("PREP", "永久 OCR 核验联系人窗口未就绪 role=${req.role.liveWire()} code=$windowErr")
                    return fail(windowErr)
                }
                val singleWin = metas.single()
                existingOcrContact = controller.engine.activatePermanentContactForSoleWindow(
                    session = cachedOcr,
                    windowId = singleWin.windowId,
                    osWindowUserMatchPrimary = singleWin.osWindowUserMatchPrimary,
                    visibleWindows = metas,
                    nowMs = System.currentTimeMillis(),
                )
                if (existingOcrContact == null) {
                    checkIdentityAndStopFlags(req, startStopSeq)?.let { return fail(it) }
                    val failCode = if (cachedOcr.isServerReceiptExpired(System.currentTimeMillis())) {
                        "CONTACT_SESSION_EXPIRED"
                    } else {
                        "CONTROLLED_CHAT_REQUIRED"
                    }
                    AgentRuntime.log("PREP", "永久 OCR 核验联系人激活失败 role=${req.role.liveWire()} code=$failCode")
                    return fail(failCode)
                }
            }
        }
        if (existingOcrContact != null) {
            return prepareFromVerifiedOcrSession(req, existingOcrContact, startStopSeq)
        }

        val initGate = checkGuardAndObserve(
            req = req,
            allowSearchInputIme = false,
            requireNoUserInput = true,
            requireActiveLive = true,
            startStopSeq = startStopSeq,
        )
        if (initGate is GuardCheck.Fail) {
            return fail(initGate.errorCode)
        }
        val (initInput, _) = (initGate as GuardCheck.Ok).let { it.input to it.decision }
        val anchoredWindowId = initInput.windowId.takeIf { it > 0 } ?: -1

        val initChat = WeChatInAppAccountDetector.detectPrivateChatState(
            initInput.pkg,
            initInput.activity,
            initInput.nodes,
        )
        if (initChat.isGroup) {
            return fail("GROUP_CHAT_FORBIDDEN")
        }
        if (!initChat.isPrivateChat) {
            return fail("NOT_IN_PRIVATE_CHAT")
        }

        val activeContact = controller.engine.getActiveVerifiedContact(initInput.nowMs)
        val liveIdentity = controller.liveEngine.snapshotIdentity()
        if (liveIdentity.status != LiveReceptionStatus.ACTIVE || liveIdentity.sessionToken <= 0L) {
            return fail("LIVE_RECEPTION_NOT_ACTIVE")
        }
        if (activeContact == null ||
            activeContact.serverVerificationId.isBlank() ||
            liveIdentity.serverVerificationId.isBlank() ||
            liveIdentity.serverVerificationId != activeContact.serverVerificationId ||
            liveIdentity.stableContactId != activeContact.stableContactId ||
            liveIdentity.primaryWechatId != activeContact.primaryWechatId ||
            liveIdentity.roleWire != activeContact.role.liveWire() ||
            liveIdentity.subscriptionId != activeContact.subscriptionId ||
            liveIdentity.bindingVersion != activeContact.bindingVersion ||
            activeContact.primaryWechatId != req.verifiedWechatId ||
            activeContact.subscriptionId != req.subscriptionId ||
            activeContact.bindingVersion != req.bindingVersion ||
            (liveIdentity.headerTitle.isNotBlank() && !WeChatInAppAccountDetector.titlesMatch(initChat.chatTitle, liveIdentity.headerTitle)) ||
            !matchesSessionTitle(initChat.chatTitle, activeContact)
        ) {
            return fail("CONTROLLED_CHAT_REQUIRED")
        }

        val canReuse = activeContact.primaryWechatId == req.verifiedWechatId &&
            activeContact.stableContactId == req.stableContactId &&
            activeContact.role == req.role &&
            activeContact.subscriptionId == req.subscriptionId &&
            activeContact.bindingVersion == req.bindingVersion &&
            !activeContact.isServerReceiptExpired(initInput.nowMs) &&
            activeContact.hasSufficientServerReceiptMargin(initInput.nowMs) &&
            WeChatInAppAccountDetector.titlesMatch(initChat.chatTitle, req.displayName) &&
            matchesSessionTitle(req.displayName, activeContact)
        if (canReuse) {
            AgentRuntime.log("PREP", "复用已核验私聊回执 role=${req.role.liveWire()}")
            return PreparePrivateChatResult(
                ok = true,
                contactVerificationId = activeContact.serverVerificationId,
            )
        }

        val switchOut = host.prepareControlledSwitchOut(
            expectedLiveIdentity = liveIdentity,
            req = req,
            nowMs = initInput.nowMs,
            reasonZh = "切换目标私聊前先停止原会话",
            windowInput = initInput,
        )
        if (!switchOut.ok) {
            return fail(switchOut.errorCode)
        }
        var switchSucceeded = false
        try {
            val res = executeSwitchAndVerify(
                req = req,
                disallowedOldVerificationId = activeContact.serverVerificationId,
                startStopSeq = startStopSeq,
                anchoredWindowId = anchoredWindowId,
            )
            switchSucceeded = res.ok
            return res
        } finally {
            controller.finishControlledPrepareSwitch(switchSucceeded)
            controller.engine.cancelContactVerificationFlow()
        }
    }

    private suspend fun prepareFromVerifiedOcrSession(
        req: PreparePrivateChatRequest,
        existing: VerifiedContactSession,
        startStopSeq: Long,
    ): PreparePrivateChatResult {
        val nowMs = System.currentTimeMillis()
        checkIdentityAndStopFlags(req, startStopSeq)?.let { return fail(it) }
        if (!host.isA11yConnected()) return fail("A11Y_DISABLED")
        if (!host.isDeviceUnlocked()) return fail("SCREEN_LOCKED")
        if (host.isDevicePaused()) return fail("DEVICE_PAUSED")
        if (!host.isWsRegistered()) return fail("WS_OFFLINE")
        val svc = AgentAccessibilityService.instance ?: return fail("A11Y_DISABLED")
        if (controller.engine.hasActiveOcrConsentSuspension(nowMs) ||
            controller.scopedConsentManager.hasAnyPendingPrompt()
        ) {
            return fail("CONSENT_DIALOG_ACTIVE")
        }
        if (controller.engine.hasActiveContinuityVerification()) {
            return fail("CONTINUITY_VERIFICATION_ACTIVE")
        }
        val current = controller.engine.getActiveVerifiedContact(nowMs) ?: return fail("CONTACT_SESSION_EXPIRED")
        if (current.serverVerificationId.isBlank() ||
            current.serverVerificationId != existing.serverVerificationId ||
            current.isServerReceiptExpired(nowMs) ||
            !current.hasSufficientServerReceiptMargin(nowMs) ||
            current.stableContactId != req.stableContactId ||
            current.primaryWechatId != req.verifiedWechatId ||
            current.role != req.role ||
            current.subscriptionId != req.subscriptionId ||
            current.bindingVersion != req.bindingVersion ||
            current.windowId <= 0 ||
            current.displayTitle.trim() != req.displayName.trim()
        ) {
            return fail("CONTROLLED_CHAT_REQUIRED")
        }
        val metas = svc.getVisibleAppWindowMetas()
        val singleWin = metas.singleOrNull()
        if (metas.size != 1 || singleWin == null || singleWin.pkg != WECHAT_PACKAGE ||
            !singleWin.isFocused || !singleWin.isActive || singleWin.isDialog ||
            !singleWin.rootReadable || singleWin.osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(singleWin.windowTitle)
        ) {
            return fail("WECHAT_SOURCE_UNKNOWN")
        }
        var winId = singleWin.windowId
        if (winId <= 0 || current.windowId != winId) {
            return fail("CONTROLLED_CHAT_REQUIRED")
        }

        // Step 0: Automatically ensure WeChat is open on the target 1:1 private chat via silent window OCR
        // (even if currently sitting on WeChat Home List or on another verified contact's chat!).
        var saved = current.copy()
        if (WeChatOcrChatNavigator.canUseSilentWindowOcr(svc)) {
            val navRes: WeChatOcrChatNavigator.NavigationOutcome
            try {
                controller.setPrepareFlowActive(true)
                fun currentDigest() = WeChatOcrChatNavigator.preparationProof(
                    controller.getActiveManagedProfile(), req, saved.serverVerificationId,
                )
                val digest = currentDigest()
                fun matchesArrival(hint: InPlaceReply): Boolean =
                    hint === WeChatOcrChatNavigator.recentArrival &&
                        hint.matches(controller.engine.getActiveVerifiedContact(), controller.currentSessionEpoch(),
                            android.os.SystemClock.elapsedRealtime(), currentDigest()) &&
                        WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc)?.first?.windowId == current.windowId
                val arrival = WeChatOcrChatNavigator.recentArrival?.takeIf {
                    !req.resumeOnly && !svc.inspectImeVisibleForReconcile() &&
                        controller.engine.countPermanentContactsByDisplayTitle(req.displayName) == 1 &&
                        matchesArrival(it)
                }
                navRes = WeChatOcrChatNavigator.ensureInTargetPrivateChat(
                    svc = svc,
                    targetDisplayName = req.displayName,
                    targetStableContactId = req.stableContactId,
                    expectedLiveDigest = digest,
                    inPlace = arrival,
                    checkStop = {
                        checkIdentityAndStopFlags(req, startStopSeq)
                            ?: if ((digest != null && currentDigest() != digest) ||
                                (arrival != null && !matchesArrival(arrival))) "WINDOW_CONTEXT_CHANGED" else null
                    },
                )
            } finally {
                controller.setPrepareFlowActive(false)
                WeChatIsolationController.engine.revokePrepareWindowTransition()
            }
            if (!navRes.ok || navRes.windowId <= 0) {
                AgentRuntime.log("PREP", "OCR 自动定位目标私聊未通过 target=${req.displayName} code=${navRes.errorCode}")
                return fail(if (navRes.errorCode == "WINDOW_CONTEXT_CHANGED") navRes.errorCode else "CONTROLLED_CHAT_REQUIRED")
            }
            winId = navRes.windowId
            val freshMetas = svc.getVisibleAppWindowMetas()
            val freshSingle = freshMetas.singleOrNull()
            val activated = controller.engine.activatePermanentContactForSoleWindow(
                session = saved,
                windowId = winId,
                osWindowUserMatchPrimary = freshSingle?.osWindowUserMatchPrimary ?: singleWin.osWindowUserMatchPrimary,
                visibleWindows = freshMetas.ifEmpty { metas },
                nowMs = System.currentTimeMillis(),
            )
            if (activated != null) {
                saved = activated.copy()
            } else {
                saved = saved.copy(windowId = winId)
            }

            // Fast permanent reuse: only drill into ⋯ -> 头像 -> ContactInfoUI if multiple verified contacts
            // share the same display title! Otherwise permanent verification stays permanently effective.
            val hasSameNameAmbiguity = controller.engine.countPermanentContactsByDisplayTitle(req.displayName) > 1
            if (!hasSameNameAmbiguity) {
                val restoreNow = System.currentTimeMillis()
                val restored = controller.engine.restoreOcrContactSessionAfterProfileRecheck(
                    saved = saved,
                    windowId = winId,
                    nowMs = restoreNow,
                ) && controller.engine.refreshOcrVerifiedSendContinuity(restoreNow)
                val after = controller.engine.getActiveVerifiedContact(restoreNow)
                if (restored && after != null &&
                    after.serverVerificationId == saved.serverVerificationId &&
                    after.stableContactId == req.stableContactId &&
                    after.primaryWechatId == req.verifiedWechatId &&
                    after.windowId == winId &&
                    !after.isServerReceiptExpired(restoreNow)
                ) {
                    AgentRuntime.log(
                        "PREP",
                        "OCR 自动切入并直接复用永久核验私聊 role=${req.role.liveWire()} stable=${req.stableContactId} win=$winId",
                    )
                    return PreparePrivateChatResult(
                        ok = true,
                        contactVerificationId = saved.serverVerificationId,
                    )
                }
            }
        }

        WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()
        var outcome: ProfileRecheckOutcome = ProfileRecheckOutcome(false, reasonCode = "NOT_RUN")
        var postStopCode: String? = null
        try {
            controller.setPrepareFlowActive(true)
            outcome = WeChatOcrProfileRecheck.verifySameNameContactByProfile(
                svc = svc,
                req = req,
                saved = saved,
                checkStop = { checkIdentityAndStopFlags(req, startStopSeq) },
            )
            postStopCode = checkIdentityAndStopFlags(req, startStopSeq)
        } finally {
            controller.setPrepareFlowActive(false)
            WeChatIsolationController.engine.revokePrepareWindowTransition()
        }

        if (postStopCode != null) {
            WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()
            return fail(postStopCode)
        }
        val oc = outcome
        if (!oc.ok || oc.windowId <= 0) {
            val code = oc.reasonCode.orEmpty()
            if (oc.hardIdentityMismatch == true) {
                controller.removePermanentVerifiedContact(req.role, req.stableContactId)
            }
            if (oc.hardIdentityMismatch == true ||
                code.startsWith("RETURN_") ||
                code.startsWith("ORIGIN_PRIVATE_CHAT_MISMATCH") ||
                code == "WECHAT_FLAG_SECURE_BLOCKED"
            ) {
                controller.clearContactVerificationForPrepare()
            }
            WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()
            AgentRuntime.log("PREP", "OCR 资料页同名复核未通过 reason=" + code + " hard=" + (oc.hardIdentityMismatch == true))
            return fail("CONTROLLED_CHAT_REQUIRED")
        }

        val restoreNow = System.currentTimeMillis()
        val restored = controller.engine.restoreOcrContactSessionAfterProfileRecheck(
            saved = saved,
            windowId = oc.windowId,
            nowMs = restoreNow,
        ) && controller.engine.refreshOcrVerifiedSendContinuity(restoreNow)
        val after = controller.engine.getActiveVerifiedContact(restoreNow)
        if (!restored || after == null ||
            after.serverVerificationId != saved.serverVerificationId ||
            after.stableContactId != req.stableContactId ||
            after.primaryWechatId != req.verifiedWechatId ||
            after.windowId != oc.windowId ||
            after.isServerReceiptExpired(restoreNow)
        ) {
            controller.clearContactVerificationForPrepare()
            AgentRuntime.log("PREP", "OCR 资料页复核后联系人会话恢复失败，已清除联系人凭证")
            return fail("CONTROLLED_CHAT_REQUIRED")
        }

        AgentRuntime.log(
            "PREP",
            "OCR 资料页同名复核通过，复用原服务端回执 role=" + req.role.liveWire() +
                " stable=" + req.stableContactId + " win=" + oc.windowId,
        )
        return PreparePrivateChatResult(
            ok = true,
            contactVerificationId = saved.serverVerificationId,
        )
    }

    private suspend fun executeSwitchAndVerify(
        req: PreparePrivateChatRequest,
        disallowedOldVerificationId: String = "",
        startStopSeq: Long = controller.currentManualStopSeq(),
        anchoredWindowId: Int = -1,
    ): PreparePrivateChatResult {
        var currentObs: Pair<WindowObservationInput, GuardDecision>? = null
        var currentWindowId = anchoredWindowId
        var pendingWindowTransitionFrom = -1
        var expectedListTransitionFromActivity = ""
        var onList = false
        var lastListSig: String? = null
        val visitedListSigs = HashSet<String>()
        val prepareStartInputGen = controller.engine.currentWeChatInputGeneration()

        fun authorizeTransitionFrom(input: WindowObservationInput) {
            val winId = input.windowId.takeIf { it > 0 } ?: currentWindowId
            if (winId > 0) {
                pendingWindowTransitionFrom = winId
                controller.engine.authorizePrepareWindowTransition(winId)
            }
        }

        fun revokeTransitionAndAnchor(input: WindowObservationInput) {
            pendingWindowTransitionFrom = -1
            controller.engine.revokePrepareWindowTransition()
            if (input.windowId > 0) {
                currentWindowId = input.windowId
            }
        }

        for (step in 0 until MAX_LIST_STEPS) {
            val listTransitionFrom = pendingWindowTransitionFrom
            val gate = checkGuardAndObserve(
                req = req,
                allowSearchInputIme = false,
                requireNoUserInput = true,
                startStopSeq = startStopSeq,
                expectedWindowId = currentWindowId,
                allowWindowTransitionFrom = listTransitionFrom,
                expectedInputGeneration = prepareStartInputGen,
            )
            if (gate is GuardCheck.Fail) return fail(gate.errorCode)
            val (input, decision) = (gate as GuardCheck.Ok).let { it.input to it.decision }
            if (listTransitionFrom > 0 && input.windowId > 0 && input.windowId != listTransitionFrom) {
                val crossedOutOfChatWindow = expectedListTransitionFromActivity.contains("ChattingUI", ignoreCase = true) &&
                    !input.activity.equals(expectedListTransitionFromActivity, ignoreCase = true)
                if (!crossedOutOfChatWindow) {
                    return fail("WINDOW_CONTEXT_CHANGED")
                }
            }
            expectedListTransitionFromActivity = ""
            revokeTransitionAndAnchor(input)
            currentObs = input to decision
            if (isChatListScreen(input.nodes)) {
                onList = true
                break
            }

            val stepSig = navigationProgressSignature(input, req.verifiedWechatId)
            if (lastListSig != null && (stepSig == lastListSig || stepSig in visitedListSigs)) {
                return fail("RETURN_TO_LIST_FAILED")
            }

            val preCheck = resolveReturnToListTarget(input)
            if (preCheck.node == null) {
                return fail(preCheck.errorCode.ifBlank { "RETURN_TO_LIST_FAILED" })
            }

            val (clicked, clickErr) = verifiedClick(
                req = req,
                startStopSeq = startStopSeq,
                expectedWindowId = currentWindowId,
                expectedPreActionSig = stepSig,
                allowSearchInputIme = false,
                requireNoUserInput = true,
                userInputAfterMs = null,
                expectedInputGeneration = prepareStartInputGen,
                clickFailedError = "RETURN_TO_LIST_FAILED",
            ) { freshInput ->
                resolveReturnToListTarget(freshInput)
            }
            if (!clicked) {
                return fail(clickErr)
            }
            if (input.activity.contains("ChattingUI", ignoreCase = true)) {
                expectedListTransitionFromActivity = input.activity
                authorizeTransitionFrom(input)
            }
            lastListSig = stepSig
            visitedListSigs.add(stepSig)
            host.waitSettled()
        }

        if (!onList) {
            val listTransitionFrom = pendingWindowTransitionFrom
            val gate = checkGuardAndObserve(
                req = req,
                allowSearchInputIme = false,
                requireNoUserInput = true,
                startStopSeq = startStopSeq,
                expectedWindowId = currentWindowId,
                allowWindowTransitionFrom = listTransitionFrom,
                expectedInputGeneration = prepareStartInputGen,
            )
            if (gate is GuardCheck.Fail) return fail(gate.errorCode)
            val (input, decision) = (gate as GuardCheck.Ok).let { it.input to it.decision }
            if (listTransitionFrom > 0 && input.windowId > 0 && input.windowId != listTransitionFrom) {
                val crossedOutOfChatWindow = expectedListTransitionFromActivity.contains("ChattingUI", ignoreCase = true) &&
                    !input.activity.equals(expectedListTransitionFromActivity, ignoreCase = true)
                if (!crossedOutOfChatWindow) {
                    return fail("WINDOW_CONTEXT_CHANGED")
                }
            }
            expectedListTransitionFromActivity = ""
            revokeTransitionAndAnchor(input)
            currentObs = input to decision
            if (!isChatListScreen(input.nodes)) {
                return fail("RETURN_TO_LIST_FAILED")
            }
        }

        val listInput = currentObs!!.first
        val searchBaselineInputGen = controller.engine.currentWeChatInputGeneration()
        if (!isSearchScreen(listInput.nodes)) {
            val listSig = navigationProgressSignature(listInput, req.verifiedWechatId)
            val (clickedSearch, searchClickErr) = verifiedClick(
                req = req,
                startStopSeq = startStopSeq,
                expectedWindowId = currentWindowId,
                expectedPreActionSig = listSig,
                allowSearchInputIme = false,
                requireNoUserInput = true,
                userInputAfterMs = null,
                expectedInputGeneration = searchBaselineInputGen,
                clickFailedError = "SEARCH_ENTRY_CLICK_FAILED",
            ) { freshInput ->
                if (!isChatListScreen(freshInput.nodes)) {
                    ResolvedClick(errorCode = "RETURN_TO_LIST_FAILED")
                } else {
                    val trigger = findSearchTriggerNode(freshInput.nodes)
                    if (trigger == null) ResolvedClick(errorCode = "SEARCH_ENTRY_NOT_FOUND")
                    else ResolvedClick(node = trigger)
                }
            }
            if (!clickedSearch) return fail(searchClickErr)
            authorizeTransitionFrom(listInput)
            host.waitSettled()
        }

        val searchOpenGate = checkGuardAndObserve(
            req = req,
            allowSearchInputIme = true,
            requireNoUserInput = false,
            startStopSeq = startStopSeq,
            expectedWindowId = currentWindowId,
            allowWindowTransitionFrom = pendingWindowTransitionFrom,
            expectedInputGeneration = searchBaselineInputGen,
        )
        if (searchOpenGate is GuardCheck.Fail) return fail(searchOpenGate.errorCode)
        val searchInput = (searchOpenGate as GuardCheck.Ok).input
        revokeTransitionAndAnchor(searchInput)
        if (!isSearchScreen(searchInput.nodes)) {
            return fail("SEARCH_INPUT_NOT_FOUND")
        }
        val initialSearchEdit = findSearchEditNode(searchInput.nodes)
            ?: return fail("SEARCH_INPUT_NOT_FOUND")
        if (WeChatInAppAccountDetector.hasNonHintEditableDraft(initialSearchEdit)) {
            return fail("USER_INPUT_ACTIVE")
        }

        val searchScreenSig = navigationProgressSignature(searchInput, req.verifiedWechatId)
        val (setTextOk, setTextErr) = verifiedSetSearchText(
            req = req,
            startStopSeq = startStopSeq,
            expectedWindowId = currentWindowId,
            expectedPreActionSig = searchScreenSig,
            expectedInputGeneration = searchBaselineInputGen,
        )
        if (!setTextOk) return fail(setTextErr)
        host.waitSettled(minMs = 260L, quietMs = 220L, maxMs = 1000L)

        var searchExitInputAtMs = controller.engine.lastWeChatInputTimestampMs()
        var clickedMatch = false
        var lastMismatch = false
        var searchExitFromInput: WindowObservationInput? = null
        for (poll in 0 until MAX_SEARCH_POLLS) {
            val pollGate = checkGuardAndObserve(
                req = req,
                allowSearchInputIme = true,
                requireNoUserInput = false,
                startStopSeq = startStopSeq,
                expectedWindowId = currentWindowId,
                allowWindowTransitionFrom = -1,
                expectedInputGeneration = searchBaselineInputGen,
            )
            if (pollGate is GuardCheck.Fail) return fail(pollGate.errorCode)
            val pollInput = (pollGate as GuardCheck.Ok).input
            val nodes = pollInput.nodes
            if (!isSearchScreen(nodes)) {
                return fail("WINDOW_CONTEXT_CHANGED")
            }
            val curSearchEdit = findSearchEditNode(nodes)
                ?: return fail("SEARCH_INPUT_NOT_FOUND")
            if (!isSearchQueryExactMatch(curSearchEdit, req.stableContactId)) {
                return fail("USER_INPUT_ACTIVE")
            }

            val rowCheck = resolveUniqueSearchRow(nodes, req)
            if (rowCheck.errorCode == "__NO_MATCH_YET__") {
                val sr = WeChatInAppAccountDetector.detectSearchResultForWechatId(nodes, req.stableContactId)
                if (sr.mismatchWechatId.isNotEmpty()) {
                    lastMismatch = true
                }
                if (poll < MAX_SEARCH_POLLS - 1) {
                    host.waitSettled(minMs = 240L, quietMs = 200L, maxMs = 800L)
                }
                continue
            }
            if (rowCheck.node == null) {
                return fail(rowCheck.errorCode)
            }

            val rowStepSig = navigationProgressSignature(pollInput, req.verifiedWechatId)
            val (clickedRow, rowClickErr) = verifiedClick(
                req = req,
                startStopSeq = startStopSeq,
                expectedWindowId = currentWindowId,
                expectedPreActionSig = rowStepSig,
                allowSearchInputIme = true,
                requireNoUserInput = false,
                userInputAfterMs = null,
                expectedInputGeneration = searchBaselineInputGen,
                clickFailedError = "SEARCH_ROW_CLICK_FAILED",
            ) { freshInput ->
                if (!isSearchScreen(freshInput.nodes)) {
                    ResolvedClick(errorCode = "WINDOW_CONTEXT_CHANGED")
                } else {
                    val freshEdit = findSearchEditNode(freshInput.nodes)
                    if (freshEdit == null) {
                        ResolvedClick(errorCode = "SEARCH_INPUT_NOT_FOUND")
                    } else if (!isSearchQueryExactMatch(freshEdit, req.stableContactId)) {
                        ResolvedClick(errorCode = "USER_INPUT_ACTIVE")
                    } else {
                        val freshRow = resolveUniqueSearchRow(freshInput.nodes, req)
                        if (freshRow.node != null) freshRow
                        else ResolvedClick(errorCode = if (freshRow.errorCode == "__NO_MATCH_YET__") "CONTACT_NOT_FOUND" else freshRow.errorCode)
                    }
                }
            }
            if (!clickedRow) return fail(rowClickErr)
            searchExitFromInput = pollInput
            searchExitInputAtMs = maxOf(searchExitInputAtMs, controller.engine.lastWeChatInputTimestampMs())
            authorizeTransitionFrom(pollInput)
            host.waitSettled()
            clickedMatch = true
            break
        }
        if (!clickedMatch) {
            return fail(if (lastMismatch) "CONTACT_WECHAT_ID_MISMATCH" else "CONTACT_NOT_FOUND")
        }

        var enteredChatInput: WindowObservationInput? = null
        val searchFromWindowId = searchExitFromInput?.windowId?.takeIf { it > 0 } ?: currentWindowId
        for (poll in 0 until MAX_ENTER_CHAT_POLLS) {
            val chatGate = checkGuardAndObserve(
                req = req,
                allowSearchInputIme = true,
                requireNoUserInput = false,
                startStopSeq = startStopSeq,
                expectedWindowId = currentWindowId,
                allowWindowTransitionFrom = pendingWindowTransitionFrom,
                userInputAfterMs = searchExitInputAtMs,
                expectedInputGeneration = searchBaselineInputGen,
            )
            if (chatGate is GuardCheck.Fail) return fail(chatGate.errorCode)
            val input = (chatGate as GuardCheck.Ok).input
            if (input.windowId > 0 && input.windowId != searchFromWindowId) {
                revokeTransitionAndAnchor(input)
            }
            if (isSearchScreen(input.nodes)) {
                val curEdit = findSearchEditNode(input.nodes)
                if (curEdit != null && !isSearchQueryExactMatch(curEdit, req.stableContactId)) {
                    return fail("USER_INPUT_ACTIVE")
                }
                if (poll < MAX_ENTER_CHAT_POLLS - 1) {
                    host.waitSettled()
                    continue
                }
                return fail("NOT_IN_PRIVATE_CHAT")
            }
            val focusedNonSearch = input.hasFocusedEditable || input.nodes.any { isEditableNode(it) && it.flags.contains("focused") }
            if (input.imeVisible || focusedNonSearch) {
                return fail("USER_INPUT_ACTIVE")
            }
            val chatAnchor = WeChatInAppAccountDetector.detectPrivateChatState(input.pkg, input.activity, input.nodes)
            if (chatAnchor.isGroup) return fail("GROUP_CHAT_FORBIDDEN")
            if (chatAnchor.isPrivateChat) {
                if (!WeChatInAppAccountDetector.titlesMatch(chatAnchor.chatTitle, req.displayName)) {
                    return fail("CHAT_TITLE_MISMATCH")
                }
                revokeTransitionAndAnchor(input)
                enteredChatInput = input
                break
            }
            if (poll < MAX_ENTER_CHAT_POLLS - 1) {
                host.waitSettled()
            }
        }
        val chatInput = enteredChatInput ?: return fail("NOT_IN_PRIVATE_CHAT")

        val startRes = controller.engine.startContactVerificationFlow(
            role = req.role,
            targetDisplayName = req.displayName,
            nowMs = chatInput.nowMs,
            expectedStableContactId = req.stableContactId,
        )
        if (startRes.step == "blocked") {
            return fail(startRes.errorCode.ifBlank { "VERIFICATION_START_BLOCKED" })
        }
        val anchorRes = controller.stepContactVerificationForPrepare(chatInput)
        if (anchorRes.step != "need_contact_profile") {
            return fail(anchorRes.errorCode.ifBlank { "PRIVATE_CHAT_ANCHOR_FAILED" })
        }

        var profileInput: WindowObservationInput? = null
        var lastProfileNavSig: String? = null
        val visitedProfileSigs = HashSet<String>()
        for (step in 0 until MAX_PROFILE_STEPS) {
            val profGate = checkGuardAndObserve(
                req = req,
                allowSearchInputIme = false,
                requireNoUserInput = false,
                startStopSeq = startStopSeq,
                expectedWindowId = currentWindowId,
                allowWindowTransitionFrom = pendingWindowTransitionFrom,
                userInputAfterMs = searchExitInputAtMs,
                expectedInputGeneration = searchBaselineInputGen,
            )
            if (profGate is GuardCheck.Fail) return fail(profGate.errorCode)
            val input = (profGate as GuardCheck.Ok).input
            revokeTransitionAndAnchor(input)
            val profCheck = WeChatInAppAccountDetector.detectContactProfilePage(
                pkg = input.pkg,
                activity = input.activity,
                nodes = input.nodes,
                ownWechatId = req.verifiedWechatId,
            )
            if (profCheck.found) {
                profileInput = input
                break
            }
            if (profCheck.errorCode in setOf(
                    "CONTACT_WECHAT_ID_LABEL_MISSING",
                    "CONTACT_WECHAT_ID_INCOMPLETE",
                    "CONTACT_WECHAT_ID_UNOBSERVABLE",
                    "CONTACT_IS_SELF_ACCOUNT",
                    "CONTACT_DISPLAY_NAME_MISSING",
                )
            ) {
                return fail(profCheck.errorCode)
            }

            val stepSig = navigationProgressSignature(input, req.verifiedWechatId)
            if (lastProfileNavSig != null && (stepSig == lastProfileNavSig || stepSig in visitedProfileSigs)) {
                return fail("PROFILE_NAVIGATION_FAILED")
            }

            val preTarget = resolveProfileNavigationTarget(input, req)
            if (preTarget.node == null) {
                return fail(preTarget.errorCode.ifBlank { "PROFILE_ENTRY_NOT_FOUND" })
            }

            val (clickedProfileEntry, profClickErr) = verifiedClick(
                req = req,
                startStopSeq = startStopSeq,
                expectedWindowId = currentWindowId,
                expectedPreActionSig = stepSig,
                allowSearchInputIme = false,
                requireNoUserInput = false,
                userInputAfterMs = searchExitInputAtMs,
                expectedInputGeneration = searchBaselineInputGen,
                clickFailedError = "PROFILE_ENTRY_CLICK_FAILED",
            ) { freshInput ->
                val freshProf = WeChatInAppAccountDetector.detectContactProfilePage(
                    pkg = freshInput.pkg,
                    activity = freshInput.activity,
                    nodes = freshInput.nodes,
                    ownWechatId = req.verifiedWechatId,
                )
                if (freshProf.found) {
                    ResolvedClick(errorCode = "WINDOW_CONTEXT_CHANGED")
                } else {
                    resolveProfileNavigationTarget(freshInput, req)
                }
            }
            if (!clickedProfileEntry) {
                return fail(profClickErr)
            }
            authorizeTransitionFrom(input)
            lastProfileNavSig = stepSig
            visitedProfileSigs.add(stepSig)
            host.waitSettled()
        }
        val verifiedProfileInput = profileInput ?: return fail("PROFILE_NAVIGATION_FAILED")

        val profileVerifyRes = controller.stepContactVerificationForPrepare(verifiedProfileInput)
        val verifiedSession = profileVerifyRes.session
        val eventPayload = profileVerifyRes.eventPayload
        if (!profileVerifyRes.ok || verifiedSession == null || eventPayload == null) {
            return fail(profileVerifyRes.errorCode.ifBlank { "CONTACT_PROFILE_VERIFY_FAILED" })
        }
        if (verifiedSession.stableContactId != req.stableContactId) {
            return fail("CONTACT_WECHAT_ID_MISMATCH")
        }

        val preAckErr = checkIdentityAndStopFlags(req, startStopSeq)
        if (preAckErr != null) return fail(preAckErr)
        if (verifiedSession.subscriptionId.trim() != req.subscriptionId ||
            verifiedSession.bindingVersion != req.bindingVersion ||
            eventPayload.optString("subscription_id", "").trim() != req.subscriptionId ||
            parsePositiveBindingVersion(eventPayload, "binding_version") != req.bindingVersion
        ) {
            controller.clearContactVerificationForPrepare()
            return fail("BINDING_IDENTITY_MISMATCH")
        }

        var ackObj: JSONObject? = null
        var ackErr: Throwable? = null
        try {
            ackObj = host.pushContactVerifiedWithAck(eventPayload, VERIFY_ACK_TIMEOUT_MS)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            ackErr = t
        }

        val postAckErr = checkIdentityAndStopFlags(req, startStopSeq)
        if (postAckErr != null) {
            controller.clearContactVerificationForPrepare()
            return fail(postAckErr)
        }

        val eval = controller.confirmContactVerificationFromServer(
            localVerificationId = verifiedSession.verificationId,
            ack = ackObj,
            error = ackErr,
            nowMs = verifiedProfileInput.nowMs,
        )
        if (!eval.ok || eval.contactVerificationId.isBlank()) {
            controller.clearContactVerificationForPrepare()
            return fail(eval.errorCode.ifBlank { "SERVER_VERIFY_REJECTED" })
        }
        if (disallowedOldVerificationId.isNotBlank() && eval.contactVerificationId == disallowedOldVerificationId) {
            controller.clearContactVerificationForPrepare()
            return fail("STALE_CONTACT_VERIFICATION_ID")
        }
        if (eval.subscriptionId.isNotBlank() && eval.subscriptionId != req.subscriptionId) {
            controller.clearContactVerificationForPrepare()
            return fail("SUBSCRIPTION_MISMATCH")
        }
        if (eval.bindingVersion != null && eval.bindingVersion != req.bindingVersion) {
            controller.clearContactVerificationForPrepare()
            return fail("BINDING_VERSION_MISMATCH")
        }

        var returnedChat: Pair<WindowObservationInput, GuardDecision>? = null
        var lastReturnChatSig: String? = null
        val visitedReturnChatSigs = HashSet<String>()
        for (step in 0 until MAX_RETURN_CHAT_STEPS) {
            val retGate = checkGuardAndObserve(
                req = req,
                allowSearchInputIme = false,
                requireNoUserInput = false,
                startStopSeq = startStopSeq,
                expectedWindowId = currentWindowId,
                allowWindowTransitionFrom = pendingWindowTransitionFrom,
                userInputAfterMs = searchExitInputAtMs,
                expectedInputGeneration = searchBaselineInputGen,
            )
            if (retGate is GuardCheck.Fail) {
                controller.clearContactVerificationForPrepare()
                return fail(retGate.errorCode)
            }
            val (input, decision) = (retGate as GuardCheck.Ok).let { it.input to it.decision }
            revokeTransitionAndAnchor(input)
            val retChat = WeChatInAppAccountDetector.detectPrivateChatState(input.pkg, input.activity, input.nodes)
            if (retChat.isGroup) {
                controller.clearContactVerificationForPrepare()
                return fail("GROUP_CHAT_FORBIDDEN")
            }
            if (retChat.isPrivateChat) {
                if (!WeChatInAppAccountDetector.titlesMatch(retChat.chatTitle, req.displayName)) {
                    controller.clearContactVerificationForPrepare()
                    return fail("CHAT_TITLE_MISMATCH")
                }
                returnedChat = input to decision
                break
            }

            val stepSig = navigationProgressSignature(input, req.verifiedWechatId)
            if (lastReturnChatSig != null && (stepSig == lastReturnChatSig || stepSig in visitedReturnChatSigs)) {
                controller.clearContactVerificationForPrepare()
                return fail("RETURN_TO_PRIVATE_CHAT_FAILED")
            }

            val preReturnTarget = resolveReturnToPrivateChatTarget(input, req)
            if (preReturnTarget.node == null) {
                controller.clearContactVerificationForPrepare()
                return fail(preReturnTarget.errorCode.ifBlank { "RETURN_TO_PRIVATE_CHAT_FAILED" })
            }

            val (clickedReturn, retClickErr) = verifiedClick(
                req = req,
                startStopSeq = startStopSeq,
                expectedWindowId = currentWindowId,
                expectedPreActionSig = stepSig,
                allowSearchInputIme = false,
                requireNoUserInput = false,
                userInputAfterMs = searchExitInputAtMs,
                expectedInputGeneration = searchBaselineInputGen,
                clickFailedError = "RETURN_TO_PRIVATE_CHAT_FAILED",
            ) { freshInput ->
                val freshChat = WeChatInAppAccountDetector.detectPrivateChatState(
                    freshInput.pkg,
                    freshInput.activity,
                    freshInput.nodes,
                )
                when {
                    freshChat.isGroup -> ResolvedClick(errorCode = "GROUP_CHAT_FORBIDDEN")
                    freshChat.isPrivateChat -> ResolvedClick(errorCode = "WINDOW_CONTEXT_CHANGED")
                    else -> resolveReturnToPrivateChatTarget(freshInput, req)
                }
            }
            if (!clickedReturn) {
                controller.clearContactVerificationForPrepare()
                return fail(retClickErr)
            }
            authorizeTransitionFrom(input)
            lastReturnChatSig = stepSig
            visitedReturnChatSigs.add(stepSig)
            host.waitSettled()
        }
        if (returnedChat == null) {
            val retGate = checkGuardAndObserve(
                req = req,
                allowSearchInputIme = false,
                requireNoUserInput = false,
                startStopSeq = startStopSeq,
                expectedWindowId = currentWindowId,
                allowWindowTransitionFrom = pendingWindowTransitionFrom,
                userInputAfterMs = searchExitInputAtMs,
                expectedInputGeneration = searchBaselineInputGen,
            )
            if (retGate is GuardCheck.Fail) {
                controller.clearContactVerificationForPrepare()
                return fail(retGate.errorCode)
            }
            val (input, decision) = (retGate as GuardCheck.Ok).let { it.input to it.decision }
            revokeTransitionAndAnchor(input)
            val retChat = WeChatInAppAccountDetector.detectPrivateChatState(input.pkg, input.activity, input.nodes)
            if (!retChat.isPrivateChat || retChat.isGroup) {
                controller.clearContactVerificationForPrepare()
                return fail(if (retChat.isGroup) "GROUP_CHAT_FORBIDDEN" else "RETURN_TO_PRIVATE_CHAT_FAILED")
            }
            returnedChat = input to decision
        }

        val (finalInput, finalDecision) = returnedChat
        val finalChat = WeChatInAppAccountDetector.detectPrivateChatState(
            finalInput.pkg,
            finalInput.activity,
            finalInput.nodes,
        )
        if (!finalChat.isPrivateChat || finalChat.isGroup) {
            controller.clearContactVerificationForPrepare()
            return fail(if (finalChat.isGroup) "GROUP_CHAT_FORBIDDEN" else "RETURN_TO_PRIVATE_CHAT_FAILED")
        }
        if (!WeChatInAppAccountDetector.titlesMatch(finalChat.chatTitle, req.displayName)) {
            controller.clearContactVerificationForPrepare()
            return fail("CHAT_TITLE_MISMATCH")
        }

        val finalContact = controller.engine.getActiveVerifiedContact(finalInput.nowMs)
        if (finalContact == null ||
            finalContact.stableContactId != req.stableContactId ||
            finalContact.primaryWechatId != req.verifiedWechatId ||
            finalContact.role != req.role ||
            finalContact.serverVerificationId != eval.contactVerificationId ||
            finalContact.subscriptionId != req.subscriptionId ||
            finalContact.bindingVersion != req.bindingVersion
        ) {
            controller.clearContactVerificationForPrepare()
            return fail("CONTACT_SESSION_INVALIDATED")
        }

        val liveRes = host.enableLiveReceptionAfterPrepare(finalInput, finalDecision, resumeOnly = req.resumeOnly)
        val postEnableErr = checkIdentityAndStopFlags(req, startStopSeq)
        if (postEnableErr != null) {
            controller.disableLiveReception("操作已停止")
            controller.clearContactVerificationForPrepare()
            return fail(postEnableErr)
        }
        if (liveRes.status != LiveReceptionStatus.ACTIVE ||
            liveRes.sessionToken <= 0L ||
            (req.resumeOnly && !liveRes.restoredFromCheckpoint)
        ) {
            controller.clearContactVerificationForPrepare()
            return fail(
                liveRes.errorCode.ifBlank {
                    if (req.resumeOnly) "FOLLOW_CHECKPOINT_MISSING" else "LIVE_RECEPTION_ENABLE_FAILED"
                }
            )
        }
        host.onLiveSessionStarted(liveRes.sessionToken)
        AgentRuntime.log("PREP", "已切换并核验目标私聊 role=${req.role.liveWire()}")
        return PreparePrivateChatResult(
            ok = true,
            contactVerificationId = eval.contactVerificationId,
        )
    }

    private suspend fun verifiedClick(
        req: PreparePrivateChatRequest,
        startStopSeq: Long,
        expectedWindowId: Int,
        expectedPreActionSig: String,
        allowSearchInputIme: Boolean,
        requireNoUserInput: Boolean,
        userInputAfterMs: Long?,
        expectedInputGeneration: Long? = null,
        clickFailedError: String,
        resolveTarget: (WindowObservationInput) -> ResolvedClick,
    ): Pair<Boolean, String> {
        controller.engine.revokePrepareWindowTransition()
        val gate = checkGuardAndObserve(
            req = req,
            allowSearchInputIme = allowSearchInputIme,
            requireNoUserInput = requireNoUserInput,
            startStopSeq = startStopSeq,
            expectedWindowId = expectedWindowId,
            allowWindowTransitionFrom = -1,
            userInputAfterMs = userInputAfterMs,
            expectedInputGeneration = expectedInputGeneration,
        )
        if (gate is GuardCheck.Fail) return false to gate.errorCode
        val freshInput = (gate as GuardCheck.Ok).input
        val resolved = resolveTarget(freshInput)
        val target = resolved.node
        if (target == null) {
            val err = resolved.errorCode.ifBlank { clickFailedError }
            return false to err
        }
        val freshSig = navigationProgressSignature(freshInput, req.verifiedWechatId)
        if (expectedPreActionSig.isNotBlank() && freshSig != expectedPreActionSig) {
            return false to "WINDOW_CONTEXT_CHANGED"
        }
        if (isChatSendButton(target)) {
            return false to clickFailedError
        }
        if (expectedInputGeneration != null &&
            controller.engine.currentWeChatInputGeneration() != expectedInputGeneration
        ) {
            return false to "USER_INPUT_ACTIVE"
        }
        if (userInputAfterMs != null &&
            controller.engine.lastWeChatInputTimestampMs() > userInputAfterMs
        ) {
            return false to "USER_INPUT_ACTIVE"
        }
        val acted = host.clickNode(target, allowSearchIme = allowSearchInputIme)
        return if (acted) true to "" else false to clickFailedError
    }

    private suspend fun verifiedSetSearchText(
        req: PreparePrivateChatRequest,
        startStopSeq: Long,
        expectedWindowId: Int,
        expectedPreActionSig: String,
        expectedInputGeneration: Long? = null,
    ): Pair<Boolean, String> {
        controller.engine.revokePrepareWindowTransition()
        val gate = checkGuardAndObserve(
            req = req,
            allowSearchInputIme = true,
            requireNoUserInput = false,
            startStopSeq = startStopSeq,
            expectedWindowId = expectedWindowId,
            allowWindowTransitionFrom = -1,
            expectedInputGeneration = expectedInputGeneration,
        )
        if (gate is GuardCheck.Fail) return false to gate.errorCode
        val freshInput = (gate as GuardCheck.Ok).input
        if (!isSearchScreen(freshInput.nodes)) {
            return false to "SEARCH_INPUT_NOT_FOUND"
        }
        if (expectedPreActionSig.isNotBlank() &&
            navigationProgressSignature(freshInput, req.verifiedWechatId) != expectedPreActionSig
        ) {
            return false to "WINDOW_CONTEXT_CHANGED"
        }
        val freshSearchEdit = findSearchEditNode(freshInput.nodes)
            ?: return false to "SEARCH_INPUT_NOT_FOUND"
        if (WeChatInAppAccountDetector.hasNonHintEditableDraft(freshSearchEdit)) {
            return false to "USER_INPUT_ACTIVE"
        }
        if (expectedInputGeneration != null &&
            controller.engine.currentWeChatInputGeneration() != expectedInputGeneration
        ) {
            return false to "USER_INPUT_ACTIVE"
        }
        val ok = host.setNodeText(freshSearchEdit, req.stableContactId)
        if (!ok && expectedInputGeneration != null &&
            controller.engine.currentWeChatInputGeneration() != expectedInputGeneration
        ) {
            return false to "USER_INPUT_ACTIVE"
        }
        return if (ok) true to "" else false to "SEARCH_INPUT_FAILED"
    }

    private fun resolveReturnToListTarget(input: WindowObservationInput): ResolvedClick {
        val nodes = input.nodes
        if (isSafeOtherMainTab(nodes)) {
            val wechatTab = findBottomWeChatTab(nodes)
                ?: return ResolvedClick(errorCode = "RETURN_TO_LIST_FAILED")
            return ResolvedClick(node = wechatTab)
        }
        val chatState = WeChatInAppAccountDetector.detectPrivateChatState(input.pkg, input.activity, nodes)
        if (chatState.isGroup) {
            return ResolvedClick(errorCode = "GROUP_CHAT_FORBIDDEN")
        }
        if (chatState.isPrivateChat) {
            val backBtn = findVisibleBackButton(nodes)
                ?: return ResolvedClick(errorCode = "RETURN_TO_LIST_FAILED")
            return ResolvedClick(node = backBtn)
        }
        return ResolvedClick(errorCode = "RETURN_TO_LIST_FAILED")
    }

    private fun resolveUniqueSearchRow(
        nodes: List<UiNodeSummary>,
        req: PreparePrivateChatRequest,
    ): ResolvedClick {
        val strict = WeChatInAppAccountDetector.resolveStrictContactSearchRow(nodes, req.stableContactId)
        val dup = WeChatInAppAccountDetector.detectDuplicateContacts(nodes, req.displayName)
        if (strict.ambiguous || dup.ambiguous) {
            return ResolvedClick(errorCode = "AMBIGUOUS_CONTACT_NAME")
        }
        if (strict.blockedErrorCode == "GROUP_CHAT_FORBIDDEN") {
            return ResolvedClick(errorCode = "GROUP_CHAT_FORBIDDEN")
        }
        if (strict.blockedErrorCode.isNotEmpty()) {
            return ResolvedClick(errorCode = strict.blockedErrorCode)
        }
        if (strict.matchedWechatId != req.stableContactId || strict.titleNode == null) {
            return ResolvedClick(errorCode = "__NO_MATCH_YET__")
        }
        if (WeChatInAppAccountDetector.isGroupChatTitle(strict.matchedName)) {
            return ResolvedClick(errorCode = "GROUP_CHAT_FORBIDDEN")
        }
        if (strict.matchedName.isBlank() ||
            !WeChatInAppAccountDetector.titlesMatch(strict.matchedName, req.displayName) ||
            dup.matchCount > 1
        ) {
            return ResolvedClick(errorCode = "CONTACT_TITLE_MISMATCH")
        }
        return ResolvedClick(node = strict.titleNode)
    }

    private fun resolveProfileNavigationTarget(
        input: WindowObservationInput,
        req: PreparePrivateChatRequest,
    ): ResolvedClick {
        val chatState = WeChatInAppAccountDetector.detectPrivateChatState(input.pkg, input.activity, input.nodes)
        if (chatState.isGroup) {
            return ResolvedClick(errorCode = "GROUP_CHAT_FORBIDDEN")
        }
        if (chatState.isPrivateChat) {
            if (!WeChatInAppAccountDetector.titlesMatch(chatState.chatTitle, req.displayName)) {
                return ResolvedClick(errorCode = "CHAT_TITLE_MISMATCH")
            }
            val target = findPeerAvatarNode(input.nodes, req.displayName)
                ?: findChatInfoButton(input.nodes)
                ?: return ResolvedClick(errorCode = "PROFILE_ENTRY_NOT_FOUND")
            return ResolvedClick(node = target)
        }
        if (isChatInfoScreen(input.nodes)) {
            if (hasGroupChatInfoMarkers(input.nodes)) {
                return ResolvedClick(errorCode = "GROUP_CHAT_FORBIDDEN")
            }
            val clusters = clusterChatInfoContactTiles(findChatInfoContactNodes(input.nodes, req.displayName))
            if (clusters.size > 1) {
                return ResolvedClick(errorCode = "AMBIGUOUS_CONTACT_NAME")
            }
            val contactNode = clusters.singleOrNull()
                ?: return ResolvedClick(errorCode = "PROFILE_ENTRY_NOT_FOUND")
            return ResolvedClick(node = contactNode)
        }
        return ResolvedClick(errorCode = "PROFILE_ENTRY_NOT_FOUND")
    }

    private fun resolveReturnToPrivateChatTarget(
        input: WindowObservationInput,
        req: PreparePrivateChatRequest,
    ): ResolvedClick {
        val profCheck = WeChatInAppAccountDetector.detectContactProfilePage(
            pkg = input.pkg,
            activity = input.activity,
            nodes = input.nodes,
            ownWechatId = req.verifiedWechatId,
        )
        if (profCheck.found) {
            if (profCheck.wechatId != req.stableContactId) {
                return ResolvedClick(errorCode = "CONTACT_WECHAT_ID_MISMATCH")
            }
            val target = findProfileSendMessageButton(input.nodes)
                ?: findVisibleBackButton(input.nodes)
                ?: return ResolvedClick(errorCode = "RETURN_TO_PRIVATE_CHAT_FAILED")
            return ResolvedClick(node = target)
        }
        if (isChatInfoScreen(input.nodes)) {
            if (hasGroupChatInfoMarkers(input.nodes)) {
                return ResolvedClick(errorCode = "GROUP_CHAT_FORBIDDEN")
            }
            val backBtn = findVisibleBackButton(input.nodes)
                ?: return ResolvedClick(errorCode = "RETURN_TO_PRIVATE_CHAT_FAILED")
            return ResolvedClick(node = backBtn)
        }
        return ResolvedClick(errorCode = "RETURN_TO_PRIVATE_CHAT_FAILED")
    }

    private fun navigationProgressSignature(input: WindowObservationInput, ownWechatId: String): String {
        val nodes = input.nodes
        val chatState = WeChatInAppAccountDetector.detectPrivateChatState(input.pkg, input.activity, nodes)
        val prof = WeChatInAppAccountDetector.detectContactProfilePage(input.pkg, input.activity, nodes, ownWechatId)
        val kind = when {
            isChatListScreen(nodes) -> "CHAT_LIST"
            isSafeOtherMainTab(nodes) -> {
                val hdr = nodes.firstOrNull {
                    it.bounds.size == 4 && it.bounds[1] <= 170 &&
                        (it.text.trim() in OTHER_MAIN_TAB_HEADERS || it.desc.trim() in OTHER_MAIN_TAB_HEADERS)
                }?.let { it.text.trim().ifEmpty { it.desc.trim() } }.orEmpty()
                "MAIN_TAB:$hdr"
            }
            chatState.isPrivateChat -> "CHAT:${WeChatInAppAccountDetector.normalizeContactTitle(chatState.chatTitle)}"
            prof.found -> "PROFILE:${prof.wechatId}:${WeChatInAppAccountDetector.normalizeContactTitle(prof.displayTitle)}"
            isChatInfoScreen(nodes) -> {
                val items = nodes.filter { it.bounds.size == 4 && it.bounds[1] in 140..560 }
                    .mapNotNull { it.text.trim().ifEmpty { it.desc.trim() }.takeIf { s -> s.isNotEmpty() } }
                    .take(4)
                    .joinToString(",")
                "CHAT_INFO:$items"
            }
            isSearchScreen(nodes) -> "SEARCH:${findSearchEditNode(nodes)?.text?.trim().orEmpty()}"
            else -> {
                val topSig = nodes.take(6).joinToString("|") { "${it.cls}:${it.text.trim()}:${it.desc.trim()}" }
                "UNKNOWN:$topSig"
            }
        }
        return "${input.windowId}:${input.activity}:$kind"
    }

    private suspend fun checkIdentityAndStopFlags(
        req: PreparePrivateChatRequest,
        startStopSeq: Long = controller.currentManualStopSeq(),
    ): String? {
        currentCoroutineContext().ensureActive()
        if (host.isDevicePaused()) return "DEVICE_PAUSED"
        if (controller.isManuallyStoppedSince(startStopSeq)) return "LIVE_RECEPTION_STOPPED"
        if (!host.isWsRegistered()) return "WS_OFFLINE"
        if (!host.isA11yConnected()) return "A11Y_DISABLED"
        if (!host.isDeviceUnlocked()) return "SCREEN_LOCKED"
        val deviceId = host.currentDeviceId()
        if (!controller.hasActiveManagedProfile(deviceId)) return "MANAGED_PROFILE_REQUIRED"
        val managed = controller.getActiveManagedProfile()
        if (managed.subscriptionId != req.subscriptionId) return "SUBSCRIPTION_MISMATCH"
        if (managed.bindingVersion != req.bindingVersion) return "BINDING_VERSION_MISMATCH"
        if (managed.wechatId != req.verifiedWechatId) return "VERIFIED_WECHAT_ID_MISMATCH"
        val cfg = controller.engine.getConfig()
        if (cfg.subscriptionId != req.subscriptionId ||
            cfg.bindingVersion != req.bindingVersion ||
            cfg.boundWechatId.trim() != req.verifiedWechatId ||
            cfg.normalizedCsSlot() != "primary"
        ) {
            return "BINDING_IDENTITY_MISMATCH"
        }
        return null
    }

    private suspend fun checkGuardAndObserve(
        req: PreparePrivateChatRequest,
        allowSearchInputIme: Boolean,
        requireNoUserInput: Boolean,
        requireActiveLive: Boolean = false,
        startStopSeq: Long = controller.currentManualStopSeq(),
        expectedWindowId: Int = -1,
        allowWindowTransitionFrom: Int = -1,
        userInputAfterMs: Long? = null,
        expectedInputGeneration: Long? = null,
    ): GuardCheck {
        checkIdentityAndStopFlags(req, startStopSeq)?.let { return GuardCheck.Fail(it) }
        if (requireActiveLive &&
            (controller.liveEngine.getStatus() != LiveReceptionStatus.ACTIVE || controller.liveEngine.isOcrMode())
        ) {
            return GuardCheck.Fail("LIVE_RECEPTION_NOT_ACTIVE")
        }
        if (host.isPendingUploadActive() || controller.liveEngine.getPendingCount() > 0) {
            return GuardCheck.Fail("PENDING_LIVE_UPLOAD")
        }
        // Form A (`accinfo_clear_strike`): WeChat caches the clear-node-info random roll for 5 seconds.
        // Before feeding an observation into GuardEngine (empty roots would clear verified primary
        // proof), do a side-effect-free root check and step across at most two 5s cache windows.
        run {
            val svc = AgentAccessibilityService.instance
            if (svc != null) {
                var probe = 0
                while (probe < 2 && svc.isPrimaryWeChatEmptyShellRootNow()) {
                    val waitMs = if (probe == 0) 5_450L else 5_650L
                    android.util.Log.i("TouchLink", "[ACC_RISK] Form A empty shell root detected before prepare observe, backing off ${waitMs}ms (probe=${probe + 1}/2)")
                    checkIdentityAndStopFlags(req, startStopSeq)?.let { return GuardCheck.Fail(it) }
                    kotlinx.coroutines.delay(waitMs)
                    probe++
                }
            }
        }
        val (input, decision) = host.captureWeChatObservation()
            ?: return GuardCheck.Fail("A11Y_NODES_EMPTY")

        checkIdentityAndStopFlags(req, startStopSeq)?.let { return GuardCheck.Fail(it) }
        val guardNowMs = if (input.sampleGuardNowInsideLock) WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS else input.nowMs
        if (controller.engine.hasActiveOcrConsentSuspension(guardNowMs) ||
            controller.scopedConsentManager.hasAnyPendingPrompt()
        ) {
            return GuardCheck.Fail("CONSENT_DIALOG_ACTIVE")
        }
        if (controller.engine.hasActiveContinuityVerification() ||
            controller.hasActiveScopedCaptureOrContinuity()
        ) {
            return GuardCheck.Fail("CONTINUITY_VERIFICATION_ACTIVE")
        }
        if (input.visibleWindows.any { it.isDialog } ||
            input.nodes.any { it.win == "dialog" || it.cls.contains("Dialog", ignoreCase = true) }
        ) {
            return GuardCheck.Fail("DIALOG_ACTIVE")
        }
        if (input.visibleWindows.any {
                it.osWindowUserMatchPrimary == false ||
                    WeChatInAppAccountDetector.hasCloneTitleMarker(it.windowTitle)
            }
        ) {
            return GuardCheck.Fail("CLONE_WINDOW_FORBIDDEN")
        }
        if (input.visibleWindows.any { !it.rootReadable || it.pkg.isBlank() } || input.visibleWindows.size > 1) {
            return GuardCheck.Fail("WECHAT_SOURCE_UNKNOWN")
        }
        if (input.visibleWindows.any { !WeChatInAppAccountDetector.isWeChatPackage(it.pkg) }) {
            return GuardCheck.Fail("NOT_IN_WECHAT")
        }
        val windowChanged = expectedWindowId > 0 &&
            ((input.windowId > 0 && input.windowId != expectedWindowId) ||
                input.visibleWindows.any { it.windowId > 0 && it.windowId != expectedWindowId })
        if (windowChanged) {
            val allowedTransition = allowWindowTransitionFrom > 0 &&
                expectedWindowId == allowWindowTransitionFrom &&
                input.windowId > 0 &&
                input.visibleWindows.size == 1 &&
                input.visibleWindows.single().let { w -> w.windowId <= 0 || w.windowId == input.windowId }
            if (!allowedTransition) {
                return GuardCheck.Fail("WINDOW_CONTEXT_CHANGED")
            }
        }
        if (decision.source == WeChatWindowSource.CLONE_B ||
            input.osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(input.windowTitle)
        ) {
            return GuardCheck.Fail("CLONE_WINDOW_FORBIDDEN")
        }
        if (decision.source == WeChatWindowSource.DUAL_APP_CHOOSER ||
            WeChatInAppAccountDetector.isDualAppChooser(input.nodes)
        ) {
            return GuardCheck.Fail("DUAL_APP_CHOOSER_ACTIVE")
        }
        if (WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(input.activity, input.nodes)) {
            return GuardCheck.Fail("IN_APP_ACCOUNT_SWITCH_UI")
        }
        if (!WeChatInAppAccountDetector.isWeChatPackage(input.pkg)) {
            return GuardCheck.Fail("NOT_IN_WECHAT")
        }
        if (!decision.allowed ||
            decision.source != WeChatWindowSource.PRIMARY_VERIFIED ||
            !decision.inAppAccountVerified ||
            decision.observedWechatId != req.verifiedWechatId
        ) {
            return GuardCheck.Fail(decision.errorCode.ifBlank { "WECHAT_PRIMARY_UNVERIFIED" })
        }
        if (controller.engine.isOcrPrimaryVerified() ||
            controller.liveEngine.isOcrMode() ||
            !WeChatInAppAccountDetector.hasReadableUiNodes(input.nodes)
        ) {
            return GuardCheck.Fail("A11Y_NODES_EMPTY")
        }

        val focusedEditableInNodes = input.nodes.any {
            isEditableNode(it) && it.flags.contains("focused")
        }
        val hasFocusedEditable = input.hasFocusedEditable || focusedEditableInNodes
        val searchEditNode = if (allowSearchInputIme) findSearchEditNode(input.nodes) else null
        val hasDraft = if (allowSearchInputIme) {
            input.nodes.any { n ->
                val isSearchBar = searchEditNode != null && n === searchEditNode
                !isSearchBar && WeChatInAppAccountDetector.hasNonHintEditableDraft(n)
            }
        } else {
            input.nodes.any { WeChatInAppAccountDetector.hasNonHintEditableDraft(it) }
        }
        if (hasDraft) {
            return GuardCheck.Fail("USER_INPUT_ACTIVE")
        }
        if (expectedInputGeneration != null &&
            controller.engine.currentWeChatInputGeneration() != expectedInputGeneration
        ) {
            return GuardCheck.Fail("USER_INPUT_ACTIVE")
        }
        if (requireNoUserInput) {
            if (input.imeVisible || hasFocusedEditable || controller.engine.hasRecentUserInput(input.nowMs)) {
                return GuardCheck.Fail("USER_INPUT_ACTIVE")
            }
        } else if (!allowSearchInputIme) {
            if (input.imeVisible || hasFocusedEditable) {
                return GuardCheck.Fail("USER_INPUT_ACTIVE")
            }
            if (userInputAfterMs != null && controller.engine.lastWeChatInputTimestampMs() > userInputAfterMs) {
                return GuardCheck.Fail("USER_INPUT_ACTIVE")
            }
        } else {
            val hasNonSearchEditable = input.nodes.any { n ->
                isEditableNode(n) && (n.bounds.size != 4 || n.bounds[1] > 220)
            }
            if ((hasFocusedEditable || input.imeVisible) && (searchEditNode == null || hasNonSearchEditable)) {
                return GuardCheck.Fail("USER_INPUT_ACTIVE")
            }
        }
        return GuardCheck.Ok(input, decision)
    }

    private fun fail(errorCode: String): PreparePrivateChatResult {
        val clean = errorCode.trim().ifBlank { "PREPARE_FAILED" }
        val recoveryHint = WeChatUiGuidance.prepareRecoveryHint(clean)
        AgentRuntime.setWechatContactVerifyStatus(
            WeChatPrivacySanitizer.redactStrictWeChatMessage(recoveryHint)
        )
        AgentRuntime.log("PREP", "切换私聊未完成 code=$clean")
        return PreparePrivateChatResult(
            ok = false,
            errorCode = clean,
            recoveryHintZh = recoveryHint,
        )
    }

    private fun matchesSessionTitle(title: String, session: VerifiedContactSession): Boolean {
        return WeChatInAppAccountDetector.titlesMatch(title, session.displayTitle) ||
            WeChatInAppAccountDetector.titlesMatch(title, session.chatWindowTitle) ||
            (session.profileNickname.isNotBlank() && WeChatInAppAccountDetector.titlesMatch(title, session.profileNickname))
    }

    private fun isEditableNode(node: UiNodeSummary): Boolean =
        node.flags.contains("editable") ||
            node.cls.substringAfterLast('.').equals("EditText", ignoreCase = true)

    private fun isChatSendButton(node: UiNodeSummary): Boolean =
        node.bounds.size == 4 &&
            node.bounds[1] >= 520 &&
            (node.text.trim() in CHAT_SEND_LABELS || node.desc.trim() in CHAT_SEND_LABELS)

    private fun hasBottomTabs(nodes: List<UiNodeSummary>): Boolean {
        return nodes.count { n ->
            n.bounds.size == 4 &&
                n.bounds[1] >= 860 &&
                !isEditableNode(n) &&
                (n.text.trim() in MAIN_TABS || n.desc.trim() in MAIN_TABS)
        } >= 2
    }

    private fun hasOtherTabTopHeader(nodes: List<UiNodeSummary>): Boolean {
        return nodes.any { n ->
            n.bounds.size == 4 &&
                n.bounds[1] <= 170 &&
                !isEditableNode(n) &&
                (n.text.trim() in OTHER_MAIN_TAB_HEADERS || n.desc.trim() in OTHER_MAIN_TAB_HEADERS)
        }
    }

    private fun hasWeChatTabTopHeader(nodes: List<UiNodeSummary>): Boolean {
        return nodes.any { n ->
            if (n.bounds.size != 4 || n.bounds[1] > 170 || isEditableNode(n)) return@any false
            val t = n.text.trim()
            val d = n.desc.trim()
            WECHAT_TAB_HEADER_REGEX.matches(t) || WECHAT_TAB_HEADER_REGEX.matches(d)
        }
    }

    private fun hasMeTabWechatIdLine(nodes: List<UiNodeSummary>): Boolean {
        return nodes.any { n ->
            n.bounds.size == 4 &&
                n.bounds[1] in 140..855 &&
                !isEditableNode(n) &&
                WECHAT_ID_LINE_REGEX.matchEntire(n.text.trim().ifEmpty { n.desc.trim() }) != null
        }
    }

    private fun hasNonChatMainTabLandmarks(nodes: List<UiNodeSummary>): Boolean {
        val hits = nodes.count { n ->
            n.bounds.size == 4 &&
                n.bounds[1] in 140..855 &&
                !isEditableNode(n) &&
                (n.text.trim() in NON_CHAT_TAB_EXCLUSIVE_LANDMARKS || n.desc.trim() in NON_CHAT_TAB_EXCLUSIVE_LANDMARKS)
        }
        return hits >= 2
    }

    private fun isSafeOtherMainTab(nodes: List<UiNodeSummary>): Boolean {
        return hasBottomTabs(nodes) &&
            !isSearchScreen(nodes) &&
            !isChatListScreen(nodes) &&
            findBottomWeChatTab(nodes) != null
    }

    private fun isChatListScreen(nodes: List<UiNodeSummary>): Boolean {
        if (!hasBottomTabs(nodes) || isSearchScreen(nodes)) return false
        if (hasOtherTabTopHeader(nodes) || hasMeTabWechatIdLine(nodes)) return false
        if (findSearchTriggerNode(nodes) == null) return false
        if (hasWeChatTabTopHeader(nodes)) return true
        return !hasNonChatMainTabLandmarks(nodes)
    }

    private fun isSearchScreen(nodes: List<UiNodeSummary>): Boolean =
        WeChatInAppAccountDetector.isSearchScreenNodes(nodes)

    private fun findBottomWeChatTab(nodes: List<UiNodeSummary>): UiNodeSummary? {
        val candidates = nodes.filter { n ->
            n.bounds.size == 4 &&
                n.bounds[1] >= 860 &&
                !isEditableNode(n) &&
                (n.text.trim() == "微信" || n.desc.trim() == "微信")
        }
        return candidates.firstOrNull { it.flags.contains("clickable") } ?: candidates.firstOrNull()
    }

    private fun findVisibleBackButton(nodes: List<UiNodeSummary>): UiNodeSummary? {
        val candidates = nodes.filter { n ->
            n.bounds.size == 4 &&
                n.bounds[1] <= 170 &&
                n.bounds[0] <= 180 &&
                !isEditableNode(n) &&
                (n.text.trim() in BACK_LABELS || n.desc.trim() in BACK_LABELS)
        }
        return candidates.firstOrNull { it.flags.contains("clickable") } ?: candidates.firstOrNull()
    }

    private fun findSearchTriggerNode(nodes: List<UiNodeSummary>): UiNodeSummary? {
        val candidates = nodes.filter { n ->
            if (n.bounds.size != 4 || n.bounds[1] > 240 || isEditableNode(n)) return@filter false
            val t = n.text.trim()
            val d = n.desc.trim()
            t == "搜索" ||
                d == "搜索" ||
                t.equals("Search", ignoreCase = true) ||
                d.equals("Search", ignoreCase = true) ||
                d.contains("搜索") ||
                n.res.contains("search", ignoreCase = true)
        }
        return candidates.firstOrNull { it.flags.contains("clickable") } ?: candidates.firstOrNull()
    }

    private fun isSearchQueryExactMatch(node: UiNodeSummary?, expectedQuery: String): Boolean {
        if (node == null) return false
        val expected = expectedQuery.trim()
        if (expected.isEmpty()) return false
        if (node.flags.any { it.equals("showing_hint", ignoreCase = true) }) return false
        return node.text.trim() == expected
    }

    private fun findSearchEditNode(nodes: List<UiNodeSummary>): UiNodeSummary? =
        WeChatInAppAccountDetector.findSearchEditNode(nodes)

    private fun findPeerAvatarNode(nodes: List<UiNodeSummary>, displayName: String): UiNodeSummary? {
        return nodes.firstOrNull { n ->
            if (n.bounds.size != 4) return@firstOrNull false
            if (n.bounds[1] < 150 || n.bounds[3] > 850) return@firstOrNull false
            if (n.bounds[0] > 180 || n.bounds[2] > 240) return@firstOrNull false
            val d = n.desc.trim()
            d.isNotEmpty() && (
                d == "头像" ||
                    d.endsWith("头像") ||
                    WeChatInAppAccountDetector.titlesMatch(d.removeSuffix("头像"), displayName)
                )
        }
    }

    private fun findChatInfoButton(nodes: List<UiNodeSummary>): UiNodeSummary? {
        return nodes.firstOrNull { n ->
            if (n.bounds.size != 4 || n.bounds[1] > 170 || n.bounds[0] < 750) return@firstOrNull false
            val t = n.text.trim()
            val d = n.desc.trim()
            t == "聊天信息" || d == "聊天信息" || d.contains("聊天信息") || d.equals("Chat Info", ignoreCase = true)
        }
    }

    private fun isChatInfoScreen(nodes: List<UiNodeSummary>): Boolean {
        return nodes.any { n ->
            n.bounds.size == 4 && n.bounds[1] <= 170 &&
                (n.text.trim() == "聊天信息" || n.desc.trim() == "聊天信息" ||
                    WeChatInAppAccountDetector.isGroupChatTitle(n.text.trim()) && n.text.trim().startsWith("聊天信息"))
        } && !WeChatInAppAccountDetector.detectPrivateChatState(WECHAT_PACKAGE, "", nodes).isPrivateChat
    }

    private fun hasGroupChatInfoMarkers(nodes: List<UiNodeSummary>): Boolean {
        return nodes.any { n ->
            val t = n.text.trim()
            val d = n.desc.trim()
            t in CHAT_INFO_GROUP_MARKERS ||
                d in CHAT_INFO_GROUP_MARKERS ||
                (n.bounds.size == 4 && n.bounds[1] <= 170 &&
                    (t.startsWith("聊天信息") && WeChatInAppAccountDetector.isGroupChatTitle(t)))
        }
    }

    private fun findChatInfoContactNodes(nodes: List<UiNodeSummary>, displayName: String): List<UiNodeSummary> {
        return nodes.filter { n ->
            if (n.bounds.size != 4 || n.bounds[1] < 140 || n.bounds[3] > 560) return@filter false
            val t = n.text.trim()
            val d = n.desc.trim()
            val label = t.ifEmpty { d }
            label.isNotEmpty() &&
                label !in CHAT_INFO_NON_CONTACT_LABELS &&
                (WeChatInAppAccountDetector.titlesMatch(label, displayName) ||
                    WeChatInAppAccountDetector.titlesMatch(label.removeSuffix("头像"), displayName))
        }
    }

    private fun isChatInfoAvatarNode(node: UiNodeSummary): Boolean =
        node.cls.contains("Image", ignoreCase = true) ||
            node.desc.trim().endsWith("头像") ||
            (node.text.isBlank() && node.desc.isNotBlank())

    private fun isSameChatInfoContactTile(a: UiNodeSummary, b: UiNodeSummary): Boolean {
        if (a.bounds.size != 4 || b.bounds.size != 4) return false
        val containsOther =
            (a.bounds[0] <= b.bounds[0] && a.bounds[1] <= b.bounds[1] && a.bounds[2] >= b.bounds[2] && a.bounds[3] >= b.bounds[3]) ||
                (b.bounds[0] <= a.bounds[0] && b.bounds[1] <= a.bounds[1] && b.bounds[2] >= a.bounds[2] && b.bounds[3] >= a.bounds[3])
        val avatarPair = isChatInfoAvatarNode(a) != isChatInfoAvatarNode(b)
        if (!containsOther && !avatarPair) return false
        val xOverlap = minOf(a.bounds[2], b.bounds[2]) - maxOf(a.bounds[0], b.bounds[0])
        val cxA = (a.bounds[0] + a.bounds[2]) / 2
        val cxB = (b.bounds[0] + b.bounds[2]) / 2
        if (xOverlap <= 0 && abs(cxA - cxB) > 60) return false
        val vGap = maxOf(a.bounds[1], b.bounds[1]) - minOf(a.bounds[3], b.bounds[3])
        return vGap <= 80
    }

    private fun clusterChatInfoContactTiles(matches: List<UiNodeSummary>): List<UiNodeSummary> {
        if (matches.size <= 1) return matches
        val visited = BooleanArray(matches.size)
        val reps = mutableListOf<UiNodeSummary>()
        for (i in matches.indices) {
            if (visited[i]) continue
            val queue = ArrayDeque<Int>()
            val cluster = mutableListOf<UiNodeSummary>()
            visited[i] = true
            queue.addLast(i)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                cluster.add(matches[cur])
                for (j in matches.indices) {
                    if (!visited[j] && isSameChatInfoContactTile(matches[cur], matches[j])) {
                        visited[j] = true
                        queue.addLast(j)
                    }
                }
            }
            reps.add(cluster.firstOrNull { it.flags.contains("clickable") } ?: cluster.first())
        }
        return reps
    }

    private fun findProfileSendMessageButton(nodes: List<UiNodeSummary>): UiNodeSummary? {
        return nodes.firstOrNull { n ->
            val t = n.text.trim()
            val d = n.desc.trim()
            t in PROFILE_SEND_LABELS || d in PROFILE_SEND_LABELS
        }
    }
}
