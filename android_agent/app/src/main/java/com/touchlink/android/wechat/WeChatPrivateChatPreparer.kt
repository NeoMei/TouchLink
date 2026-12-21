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
        AgentAccessibilityService.instance?.clickUiNodeSummary(summary) ?: false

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
        private val PROFILE_SEND_LABELS = setOf("发消息", "Messages", "Send Message")
        private val WECHAT_ID_LINE_REGEX = Regex("^(?:微信号|WeChat\\s*ID)\\s*[:：]?\\s*(.+)$", RegexOption.IGNORE_CASE)
        private const val MAX_LIST_STEPS = 4
        private const val MAX_SEARCH_POLLS = 5
        private const val MAX_ENTER_CHAT_POLLS = 3
        private const val MAX_PROFILE_STEPS = 4
        private const val MAX_RETURN_CHAT_STEPS = 4
        private const val VERIFY_ACK_TIMEOUT_MS = 10_000L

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
            )
            switchSucceeded = res.ok
            return res
        } finally {
            controller.finishControlledPrepareSwitch(switchSucceeded)
            controller.engine.cancelContactVerificationFlow()
        }
    }

    private suspend fun executeSwitchAndVerify(
        req: PreparePrivateChatRequest,
        disallowedOldVerificationId: String = "",
        startStopSeq: Long = controller.currentManualStopSeq(),
    ): PreparePrivateChatResult {
        var currentObs: Pair<WindowObservationInput, GuardDecision>? = null
        var onList = false
        for (step in 0 until MAX_LIST_STEPS) {
            val gate = checkGuardAndObserve(req, allowSearchInputIme = false, requireNoUserInput = false, startStopSeq = startStopSeq)
            if (gate is GuardCheck.Fail) return fail(gate.errorCode)
            val (input, decision) = (gate as GuardCheck.Ok).let { it.input to it.decision }
            currentObs = input to decision
            if (isChatListScreen(input.nodes)) {
                onList = true
                break
            }
            val nodes = input.nodes
            val wechatTab = if (hasBottomTabs(nodes)) findBottomWeChatTab(nodes) else null
            val acted = if (wechatTab != null) {
                host.clickNode(wechatTab)
            } else {
                val backBtn = findVisibleBackButton(nodes)
                if (backBtn != null) host.clickNode(backBtn) else host.performBack()
            }
            if (!acted) return fail("RETURN_TO_LIST_FAILED")
            host.waitSettled()
        }
        if (!onList) {
            val gate = checkGuardAndObserve(req, allowSearchInputIme = false, requireNoUserInput = false, startStopSeq = startStopSeq)
            if (gate is GuardCheck.Fail) return fail(gate.errorCode)
            val (input, decision) = (gate as GuardCheck.Ok).let { it.input to it.decision }
            currentObs = input to decision
            if (!isChatListScreen(input.nodes)) {
                return fail("RETURN_TO_LIST_FAILED")
            }
        }

        val listInput = currentObs!!.first
        if (!isSearchScreen(listInput.nodes)) {
            val searchTrigger = findSearchTriggerNode(listInput.nodes)
                ?: return fail("SEARCH_ENTRY_NOT_FOUND")
            if (!host.clickNode(searchTrigger)) {
                return fail("SEARCH_ENTRY_CLICK_FAILED")
            }
            host.waitSettled()
        }

        val searchOpenGate = checkGuardAndObserve(req, allowSearchInputIme = true, requireNoUserInput = false, startStopSeq = startStopSeq)
        if (searchOpenGate is GuardCheck.Fail) return fail(searchOpenGate.errorCode)
        val searchInput = (searchOpenGate as GuardCheck.Ok).input
        val searchEdit = findSearchEditNode(searchInput.nodes)
            ?: return fail("SEARCH_INPUT_NOT_FOUND")
        if (!host.setNodeText(searchEdit, req.stableContactId)) {
            return fail("SEARCH_INPUT_FAILED")
        }
        host.waitSettled(minMs = 260L, quietMs = 220L, maxMs = 1000L)

        var clickedMatch = false
        var lastMismatch = false
        for (poll in 0 until MAX_SEARCH_POLLS) {
            val pollGate = checkGuardAndObserve(req, allowSearchInputIme = true, requireNoUserInput = false, startStopSeq = startStopSeq)
            if (pollGate is GuardCheck.Fail) return fail(pollGate.errorCode)
            val nodes = (pollGate as GuardCheck.Ok).input.nodes
            val sr = WeChatInAppAccountDetector.detectSearchResultForWechatId(nodes, req.stableContactId)
            val dup = WeChatInAppAccountDetector.detectDuplicateContacts(nodes, req.displayName)
            if (sr.ambiguous || dup.ambiguous) {
                return fail("AMBIGUOUS_CONTACT_NAME")
            }
            if (sr.matchedWechatId == req.stableContactId) {
                if (sr.matchedName.isBlank() ||
                    !WeChatInAppAccountDetector.titlesMatch(sr.matchedName, req.displayName) ||
                    WeChatInAppAccountDetector.isGroupChatTitle(sr.matchedName) ||
                    dup.matchCount > 1
                ) {
                    return fail("CONTACT_TITLE_MISMATCH")
                }
                val rowNode = findMatchedSearchRowNode(nodes, sr.matchedName, req.stableContactId)
                    ?: return fail("SEARCH_ROW_NOT_FOUND")
                if (!host.clickNode(rowNode)) {
                    return fail("SEARCH_ROW_CLICK_FAILED")
                }
                host.waitSettled()
                clickedMatch = true
                break
            }
            if (sr.mismatchWechatId.isNotEmpty()) {
                lastMismatch = true
            }
            if (poll < MAX_SEARCH_POLLS - 1) {
                host.waitSettled(minMs = 240L, quietMs = 200L, maxMs = 800L)
            }
        }
        if (!clickedMatch) {
            return fail(if (lastMismatch) "CONTACT_WECHAT_ID_MISMATCH" else "CONTACT_NOT_FOUND")
        }

        var enteredChatInput: WindowObservationInput? = null
        for (poll in 0 until MAX_ENTER_CHAT_POLLS) {
            val chatGate = checkGuardAndObserve(req, allowSearchInputIme = false, requireNoUserInput = false, startStopSeq = startStopSeq)
            if (chatGate is GuardCheck.Fail) return fail(chatGate.errorCode)
            val input = (chatGate as GuardCheck.Ok).input
            val chatAnchor = WeChatInAppAccountDetector.detectPrivateChatState(input.pkg, input.activity, input.nodes)
            if (chatAnchor.isGroup) return fail("GROUP_CHAT_FORBIDDEN")
            if (chatAnchor.isPrivateChat) {
                if (!WeChatInAppAccountDetector.titlesMatch(chatAnchor.chatTitle, req.displayName)) {
                    return fail("CHAT_TITLE_MISMATCH")
                }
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
        for (step in 0 until MAX_PROFILE_STEPS) {
            val profGate = checkGuardAndObserve(req, allowSearchInputIme = false, requireNoUserInput = false, startStopSeq = startStopSeq)
            if (profGate is GuardCheck.Fail) return fail(profGate.errorCode)
            val input = (profGate as GuardCheck.Ok).input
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
            val chatState = WeChatInAppAccountDetector.detectPrivateChatState(input.pkg, input.activity, input.nodes)
            val nextTarget = when {
                chatState.isPrivateChat -> findPeerAvatarNode(input.nodes, req.displayName)
                    ?: findChatInfoButton(input.nodes)
                isChatInfoScreen(input.nodes) -> findChatInfoContactNode(input.nodes, req.displayName)
                else -> null
            } ?: return fail("PROFILE_ENTRY_NOT_FOUND")
            if (!host.clickNode(nextTarget)) {
                return fail("PROFILE_ENTRY_CLICK_FAILED")
            }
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
        for (step in 0 until MAX_RETURN_CHAT_STEPS) {
            val retGate = checkGuardAndObserve(req, allowSearchInputIme = false, requireNoUserInput = false, startStopSeq = startStopSeq)
            if (retGate is GuardCheck.Fail) {
                controller.clearContactVerificationForPrepare()
                return fail(retGate.errorCode)
            }
            val (input, decision) = (retGate as GuardCheck.Ok).let { it.input to it.decision }
            val retChat = WeChatInAppAccountDetector.detectPrivateChatState(input.pkg, input.activity, input.nodes)
            if (retChat.isGroup) {
                controller.clearContactVerificationForPrepare()
                return fail("GROUP_CHAT_FORBIDDEN")
            }
            if (retChat.isPrivateChat) {
                returnedChat = input to decision
                break
            }
            val profCheck = WeChatInAppAccountDetector.detectContactProfilePage(
                pkg = input.pkg,
                activity = input.activity,
                nodes = input.nodes,
                ownWechatId = req.verifiedWechatId,
            )
            val acted = if (profCheck.found) {
                val sendMsgBtn = findProfileSendMessageButton(input.nodes)
                if (sendMsgBtn != null) host.clickNode(sendMsgBtn) else host.performBack()
            } else {
                val backBtn = findVisibleBackButton(input.nodes)
                if (backBtn != null) host.clickNode(backBtn) else host.performBack()
            }
            if (!acted) {
                controller.clearContactVerificationForPrepare()
                return fail("RETURN_TO_PRIVATE_CHAT_FAILED")
            }
            host.waitSettled()
        }
        if (returnedChat == null) {
            val retGate = checkGuardAndObserve(req, allowSearchInputIme = false, requireNoUserInput = false, startStopSeq = startStopSeq)
            if (retGate is GuardCheck.Fail) {
                controller.clearContactVerificationForPrepare()
                return fail(retGate.errorCode)
            }
            val (input, decision) = (retGate as GuardCheck.Ok).let { it.input to it.decision }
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
        val (input, decision) = host.captureWeChatObservation()
            ?: return GuardCheck.Fail("A11Y_NODES_EMPTY")

        checkIdentityAndStopFlags(req, startStopSeq)?.let { return GuardCheck.Fail(it) }
        if (controller.engine.hasActiveOcrConsentSuspension(input.nowMs)) {
            return GuardCheck.Fail("CONSENT_DIALOG_ACTIVE")
        }
        if (input.visibleWindows.any { it.isDialog } || input.nodes.any { it.win == "dialog" }) {
            return GuardCheck.Fail("DIALOG_ACTIVE")
        }
        if (input.visibleWindows.any { !it.rootReadable || it.pkg.isBlank() } || input.visibleWindows.size > 1) {
            return GuardCheck.Fail("WECHAT_SOURCE_UNKNOWN")
        }
        if (decision.source == WeChatWindowSource.CLONE_B ||
            input.osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(input.windowTitle)
        ) {
            return GuardCheck.Fail("CLONE_WINDOW_FORBIDDEN")
        }
        if (decision.source == WeChatWindowSource.DUAL_APP_CHOOSER) {
            return GuardCheck.Fail("DUAL_APP_CHOOSER_ACTIVE")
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
        val hasDraft = if (allowSearchInputIme) {
            input.nodes.any {
                (it.bounds.size != 4 || it.bounds[1] >= 520) &&
                    WeChatInAppAccountDetector.hasNonHintEditableDraft(it)
            }
        } else {
            input.nodes.any { WeChatInAppAccountDetector.hasNonHintEditableDraft(it) }
        }
        if (hasDraft) {
            return GuardCheck.Fail("USER_INPUT_ACTIVE")
        }
        if (requireNoUserInput) {
            if (input.imeVisible || input.hasFocusedEditable || controller.engine.hasRecentUserInput(input.nowMs)) {
                return GuardCheck.Fail("USER_INPUT_ACTIVE")
            }
        } else if (!allowSearchInputIme) {
            if (input.imeVisible || input.hasFocusedEditable) {
                return GuardCheck.Fail("USER_INPUT_ACTIVE")
            }
        } else if (input.hasFocusedEditable && input.nodes.any {
                it.flags.contains("editable") && it.bounds.size == 4 && it.bounds[1] >= 520
            }
        ) {
            return GuardCheck.Fail("USER_INPUT_ACTIVE")
        }
        return GuardCheck.Ok(input, decision)
    }

    private fun fail(errorCode: String): PreparePrivateChatResult {
        val clean = errorCode.trim().ifBlank { "PREPARE_FAILED" }
        AgentRuntime.log("PREP", "切换私聊未完成 code=$clean")
        return PreparePrivateChatResult(ok = false, errorCode = clean)
    }

    private fun matchesSessionTitle(title: String, session: VerifiedContactSession): Boolean {
        return WeChatInAppAccountDetector.titlesMatch(title, session.displayTitle) ||
            WeChatInAppAccountDetector.titlesMatch(title, session.chatWindowTitle) ||
            (session.profileNickname.isNotBlank() && WeChatInAppAccountDetector.titlesMatch(title, session.profileNickname))
    }

    private fun hasBottomTabs(nodes: List<UiNodeSummary>): Boolean {
        return nodes.count { n ->
            n.bounds.size == 4 && n.bounds[1] >= 860 &&
                (n.text.trim() in MAIN_TABS || n.desc.trim() in MAIN_TABS)
        } >= 2
    }

    private fun isChatListScreen(nodes: List<UiNodeSummary>): Boolean {
        return hasBottomTabs(nodes) && !isSearchScreen(nodes) && findSearchTriggerNode(nodes) != null
    }

    private fun isSearchScreen(nodes: List<UiNodeSummary>): Boolean {
        return nodes.any { n ->
            (n.flags.contains("editable") && n.bounds.size == 4 && n.bounds[1] <= 220) ||
                n.text.trim() in setOf("联系人", "最常使用", "聊天记录")
        }
    }

    private fun findBottomWeChatTab(nodes: List<UiNodeSummary>): UiNodeSummary? {
        return nodes.firstOrNull { n ->
            n.bounds.size == 4 && n.bounds[1] >= 860 &&
                (n.text.trim() == "微信" || n.desc.trim() == "微信")
        }
    }

    private fun findVisibleBackButton(nodes: List<UiNodeSummary>): UiNodeSummary? {
        return nodes.firstOrNull { n ->
            n.bounds.size == 4 &&
                n.bounds[1] <= 170 &&
                n.bounds[0] <= 180 &&
                (n.text.trim() in BACK_LABELS || n.desc.trim() in BACK_LABELS)
        }
    }

    private fun findSearchTriggerNode(nodes: List<UiNodeSummary>): UiNodeSummary? {
        return nodes.firstOrNull { n ->
            if (n.bounds.size != 4 || n.bounds[1] > 240) return@firstOrNull false
            val t = n.text.trim()
            val d = n.desc.trim()
            t == "搜索" ||
                d == "搜索" ||
                t.equals("Search", ignoreCase = true) ||
                d.equals("Search", ignoreCase = true) ||
                d.contains("搜索") ||
                n.res.contains("search", ignoreCase = true)
        }
    }

    private fun findSearchEditNode(nodes: List<UiNodeSummary>): UiNodeSummary? {
        return nodes.firstOrNull { n ->
            n.bounds.size == 4 &&
                n.bounds[1] <= 220 &&
                n.flags.contains("editable")
        }
    }

    private fun findMatchedSearchRowNode(
        nodes: List<UiNodeSummary>,
        matchedName: String,
        targetWechatId: String,
    ): UiNodeSummary? {
        val idNode = nodes.firstOrNull { n ->
            if (n.bounds.size != 4 || n.flags.contains("editable")) return@firstOrNull false
            if (n.bounds[1] <= 140 || n.bounds[3] >= 900) return@firstOrNull false
            val candidate = n.text.trim().ifEmpty { n.desc.trim() }
            val m = WECHAT_ID_LINE_REGEX.matchEntire(candidate) ?: return@firstOrNull false
            m.groupValues[1].trim() == targetWechatId
        } ?: return null
        val idCy = (idNode.bounds[1] + idNode.bounds[3]) / 2
        val titleNode = nodes.firstOrNull { n ->
            if (n.bounds.size != 4 || n.flags.contains("editable")) return@firstOrNull false
            if (n.bounds[1] <= 140 || n.bounds[3] >= 900) return@firstOrNull false
            val cy = (n.bounds[1] + n.bounds[3]) / 2
            abs(cy - idCy) <= 95 &&
                (WeChatInAppAccountDetector.titlesMatch(n.text, matchedName) ||
                    WeChatInAppAccountDetector.titlesMatch(n.desc, matchedName))
        }
        return titleNode ?: idNode
    }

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
                (n.text.trim() == "聊天信息" || n.desc.trim() == "聊天信息")
        } && !WeChatInAppAccountDetector.detectPrivateChatState(WECHAT_PACKAGE, "", nodes).isPrivateChat
    }

    private fun findChatInfoContactNode(nodes: List<UiNodeSummary>, displayName: String): UiNodeSummary? {
        return nodes.firstOrNull { n ->
            if (n.bounds.size != 4 || n.bounds[1] < 140 || n.bounds[3] > 560) return@firstOrNull false
            val t = n.text.trim()
            val d = n.desc.trim()
            val label = t.ifEmpty { d }
            label.isNotEmpty() &&
                label !in CHAT_INFO_NON_CONTACT_LABELS &&
                (WeChatInAppAccountDetector.titlesMatch(label, displayName) ||
                    WeChatInAppAccountDetector.titlesMatch(label.removeSuffix("头像"), displayName))
        }
    }

    private fun findProfileSendMessageButton(nodes: List<UiNodeSummary>): UiNodeSummary? {
        return nodes.firstOrNull { n ->
            val t = n.text.trim()
            val d = n.desc.trim()
            t in PROFILE_SEND_LABELS || d in PROFILE_SEND_LABELS
        }
    }
}
