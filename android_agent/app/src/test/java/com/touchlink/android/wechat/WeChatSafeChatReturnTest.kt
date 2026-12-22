package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.AgentSettings
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WeChatSafeChatReturnTest {
    private val settings = AgentSettings(
        deviceId = "dev_safe_ret_1",
        deviceToken = "tok_secret_safe_ret",
        wechatDualModeSameDevice = true,
        wechatCsCloneSlot = "primary",
        wechatCsBoundName = "受管主客服",
        wechatCsBoundId = "wxid_primary_cs_01",
        wechatCsSubscriptionId = "sub_safe_1",
        wechatCsBindingVersion = 9,
    )

    private val managedProfile = WeChatManagedProfileState(
        active = true,
        syncStatus = ManagedProfileSyncStatus.SYNCED_PENDING_VERIFY,
        deviceId = "dev_safe_ret_1",
        subscriptionId = "sub_safe_1",
        bindingVersion = 9,
        cloneSlot = "primary",
        wechatId = "wxid_primary_cs_01",
        wechatAccountName = "受管主客服",
        syncedAtMs = 10_000L,
    )

    @Before
    fun setUp() {
        AgentRuntime.clearLogs()
        AgentRuntime.setDevicePaused(false)
        WeChatIsolationController.setPrepareFlowActive(false)
        WeChatIsolationController.finishControlledPrepareSwitch(false)
        WeChatIsolationController.scopedConsentManager.invalidateAll()
        WeChatIsolationController.clearManagedProfile(settings = settings)
        WeChatIsolationController.syncSettings(settings)
        WeChatIsolationController.applyManagedProfile(managedProfile, settings)
    }

    @After
    fun tearDown() {
        WeChatIsolationController.setPrepareFlowActive(false)
        WeChatIsolationController.finishControlledPrepareSwitch(false)
        WeChatIsolationController.scopedConsentManager.invalidateAll()
        WeChatIsolationController.disableLiveReception("test teardown")
        WeChatIsolationController.onScreenLockedOrOff()
        WeChatIsolationController.clearManagedProfile(settings = settings)
        AgentRuntime.setDevicePaused(false)
        AgentRuntime.clearLogs()
    }

    companion object {
        private var sharedTestNowMs = 1_000_000L
    }

    private fun nextBaseMs(): Long {
        sharedTestNowMs += 50_000L
        return sharedTestNowMs
    }

    private fun node(
        id: Int,
        text: String = "",
        desc: String = "",
        cls: String = "TextView",
        res: String = "",
        bounds: IntArray = intArrayOf(120, 220, 720, 290),
        flags: List<String> = emptyList(),
        win: String = "app",
        hint: String = "",
    ) = UiNodeSummary(
        id = id,
        cls = cls,
        res = res,
        text = text,
        desc = desc,
        bounds = bounds,
        flags = flags,
        win = win,
        hint = hint,
    )

    private fun meTabNodes(wechatId: String = "wxid_primary_cs_01", nickname: String = "受管主客服"): List<UiNodeSummary> = listOf(
        node(1, text = nickname, bounds = intArrayOf(220, 140, 620, 200)),
        node(2, text = "微信号：$wechatId", bounds = intArrayOf(220, 220, 760, 275)),
        node(3, text = "服务", bounds = intArrayOf(120, 420, 900, 500), flags = listOf("clickable")),
        node(4, text = "收藏", bounds = intArrayOf(120, 520, 900, 600), flags = listOf("clickable")),
        node(5, text = "朋友圈", bounds = intArrayOf(120, 620, 900, 700), flags = listOf("clickable")),
        node(6, text = "设置", bounds = intArrayOf(120, 800, 900, 880), flags = listOf("clickable")),
    )

    private fun chatNodes(
        title: String,
        bodyNodes: List<UiNodeSummary> = listOf(node(10, text = "你好", bounds = intArrayOf(145, 240, 480, 300))),
        withBackButton: Boolean = true,
        inputText: String = "",
        inputFlags: List<String> = listOf("editable"),
    ): List<UiNodeSummary> = buildList {
        if (withBackButton) {
            add(node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")))
        }
        add(node(2, text = title, bounds = intArrayOf(180, 55, 620, 125)))
        add(node(3, desc = "聊天信息", cls = "ImageButton", bounds = intArrayOf(890, 50, 975, 125), flags = listOf("clickable")))
        addAll(bodyNodes)
        add(
            node(
                90,
                text = inputText,
                hint = "输入消息",
                cls = "EditText",
                bounds = intArrayOf(140, 890, 760, 960),
                flags = inputFlags,
            )
        )
        add(node(91, text = "发送", cls = "Button", bounds = intArrayOf(800, 890, 950, 960), flags = listOf("clickable")))
    }

    private fun chatListNodes(): List<UiNodeSummary> = listOf(
        node(1, text = "微信", bounds = intArrayOf(60, 55, 200, 125)),
        node(2, desc = "搜索", cls = "ImageButton", res = "search_btn", bounds = intArrayOf(820, 55, 900, 125), flags = listOf("clickable")),
        node(3, text = "客户甲", bounds = intArrayOf(150, 220, 480, 280), flags = listOf("clickable")),
        node(4, text = "微信", bounds = intArrayOf(60, 900, 200, 970), flags = listOf("clickable")),
        node(5, text = "通讯录", bounds = intArrayOf(300, 900, 450, 970), flags = listOf("clickable")),
        node(6, text = "发现", bounds = intArrayOf(550, 900, 700, 970), flags = listOf("clickable")),
        node(7, text = "我", bounds = intArrayOf(800, 900, 940, 970), flags = listOf("clickable")),
    )

    private fun contactsTabNodes(): List<UiNodeSummary> = listOf(
        node(1, text = "通讯录", bounds = intArrayOf(60, 55, 260, 125)),
        node(2, desc = "搜索", cls = "ImageButton", res = "search_btn", bounds = intArrayOf(820, 55, 900, 125), flags = listOf("clickable")),
        node(3, text = "新的朋友", bounds = intArrayOf(150, 200, 480, 260), flags = listOf("clickable")),
        node(4, text = "群聊", bounds = intArrayOf(150, 290, 480, 350), flags = listOf("clickable")),
        node(5, text = "微信", bounds = intArrayOf(60, 900, 200, 970), flags = listOf("clickable")),
        node(6, text = "通讯录", bounds = intArrayOf(300, 900, 450, 970), flags = listOf("clickable")),
        node(7, text = "发现", bounds = intArrayOf(550, 900, 700, 970), flags = listOf("clickable")),
        node(8, text = "我", bounds = intArrayOf(800, 900, 940, 970), flags = listOf("clickable")),
    )

    private fun unknownPageNodes(withBackButton: Boolean = true): List<UiNodeSummary> = buildList {
        if (withBackButton) {
            add(node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")))
        }
        add(node(2, text = "外部网页活动页", bounds = intArrayOf(180, 55, 620, 125)))
        add(node(3, text = "立即领取优惠", bounds = intArrayOf(180, 420, 680, 490), flags = listOf("clickable")))
    }

    private fun searchScreenNodes(
        query: String = "",
        results: List<UiNodeSummary> = emptyList(),
        sectionTitle: String? = "联系人",
    ): List<UiNodeSummary> = buildList {
        add(node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")))
        add(node(2, text = query, cls = "EditText", res = "search_input", bounds = intArrayOf(120, 55, 860, 130), flags = listOf("editable")))
        if (results.isNotEmpty()) {
            if (!sectionTitle.isNullOrBlank()) {
                add(node(3, text = sectionTitle, bounds = intArrayOf(40, 160, 260, 205)))
            }
            addAll(results)
        }
    }

    private fun chatInfoNodes(contactTitle: String): List<UiNodeSummary> = listOf(
        node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")),
        node(2, text = "聊天信息", bounds = intArrayOf(180, 55, 450, 125)),
        node(3, text = contactTitle, bounds = intArrayOf(80, 240, 260, 340), flags = listOf("clickable")),
    )

    private fun profileNodes(displayTitle: String, wechatIdLine: String): List<UiNodeSummary> = listOf(
        node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")),
        node(2, text = displayTitle, bounds = intArrayOf(240, 170, 680, 240)),
        node(3, text = wechatIdLine, bounds = intArrayOf(240, 320, 760, 380)),
        node(4, text = "发消息", cls = "Button", bounds = intArrayOf(120, 640, 880, 720), flags = listOf("clickable")),
        node(5, text = "音视频通话", cls = "Button", bounds = intArrayOf(120, 740, 880, 820), flags = listOf("clickable")),
    )

    private fun obsInput(
        nodes: List<UiNodeSummary>,
        nowMs: Long = 100_000L,
        pkg: String = WECHAT_PACKAGE,
        activity: String = ".ui.LauncherUI",
        imeVisible: Boolean = false,
        hasFocusedEditable: Boolean = false,
        windowTitle: String = "微信",
        windowId: Int = 101,
        osWindowUserMatchPrimary: Boolean? = null,
        visibleWindows: List<VisibleWindowMeta>? = null,
    ) = WindowObservationInput(
        pkg = pkg,
        activity = activity,
        windowTitle = windowTitle,
        windowId = windowId,
        nodeCount = nodes.size,
        imeVisible = imeVisible,
        hasFocusedEditable = hasFocusedEditable,
        nodes = nodes,
        osWindowUserMatchPrimary = osWindowUserMatchPrimary,
        nowMs = nowMs,
        visibleWindows = visibleWindows ?: listOf(
            VisibleWindowMeta(
                pkg = pkg,
                windowTitle = windowTitle,
                windowId = windowId,
                isFocused = true,
                isActive = true,
                osWindowUserMatchPrimary = osWindowUserMatchPrimary,
                rootReadable = true,
            )
        ),
    )

    private enum class Screen {
        CHAT_OTHER,
        CONTACTS_TAB,
        CHAT_LIST,
        SEARCH,
        CHAT_TARGET,
        CHAT_INFO_TARGET,
        PROFILE_TARGET,
        UNKNOWN_PAGE,
    }

    private inner class SafeReturnHost(
        initialScreen: Screen = Screen.CHAT_OTHER,
        private val otherChatName: String = "张经理",
        private val targetName: String = "客户林女士",
        private val targetWechatId: String = "wxid_cust_lin_88",
    ) : PrepareHostBridge {
        var screen: Screen = initialScreen
        var nowMs: Long = 100_000L
        var searchQuery: String = ""
        var otherChatBody: List<UiNodeSummary> = listOf(node(10, text = "先报价199", bounds = intArrayOf(145, 240, 480, 300)))
        var targetChatBody: List<UiNodeSummary> = listOf(
            node(10, text = "你好", bounds = intArrayOf(145, 200, 480, 260)),
            node(11, text = "请问有货吗", bounds = intArrayOf(145, 290, 520, 350)),
        )
        var otherChatWithBackButton: Boolean = true
        var noProgressOnOtherChatBack: Boolean = false
        var noProgressOnProfileReturn: Boolean = false
        var backFromOtherLandsOnContactsTab: Boolean = false
        var backFromOtherLandsOnUnknown: Boolean = false
        var unknownHasBackButton: Boolean = true
        var imeVisible: Boolean = false
        var focusedEditable: Boolean = false
        var otherChatInputText: String = ""
        var targetChatInputText: String = ""
        var windowIdOverride: Int = 101
        var activityOverride: String = ".ui.LauncherUI"
        var windowTitleOverride: String = "微信"
        var osWindowMatchOverride: Boolean? = null
        var visibleWindowsOverride: List<VisibleWindowMeta>? = null
        var customNodesOverride: List<UiNodeSummary>? = null
        var chatListNodesOverride: List<UiNodeSummary>? = null
        var chatInfoNodesOverride: List<UiNodeSummary>? = null
        var searchResultsOverride: List<UiNodeSummary>? = null
        var searchSectionTitle: String? = "联系人"
        var profileWechatIdOverride: String? = null
        var profileWithoutSendBtn: Boolean = false
        var verifyAckId: String = "cv_srv_lin_1"
        var captureCount = 0
        var onCaptureWithIndex: ((Screen, Int) -> Unit)? = null
        var onClickHook: ((Screen, UiNodeSummary) -> Unit)? = null

        val actions = mutableListOf<String>()
        var performBackCount = 0
        var stoppedLiveCount = 0
        val startedTokens = mutableListOf<Long>()

        override fun isA11yConnected(): Boolean = true
        override fun isDeviceUnlocked(): Boolean = true
        override fun isDevicePaused(): Boolean = AgentRuntime.devicePaused.value
        override fun isWsRegistered(): Boolean = true
        override fun currentDeviceId(): String = "dev_safe_ret_1"
        override fun isPendingUploadActive(): Boolean = WeChatIsolationController.liveEngine.getPendingCount() > 0

        override fun captureWeChatObservation(): Pair<WindowObservationInput, GuardDecision>? {
            captureCount++
            onCaptureWithIndex?.invoke(screen, captureCount)
            nowMs += 50L
            val nodes = customNodesOverride ?: when (screen) {
                Screen.CHAT_OTHER -> chatNodes(
                    title = otherChatName,
                    bodyNodes = otherChatBody,
                    withBackButton = otherChatWithBackButton,
                    inputText = otherChatInputText,
                )
                Screen.CONTACTS_TAB -> contactsTabNodes()
                Screen.CHAT_LIST -> chatListNodesOverride ?: chatListNodes()
                Screen.SEARCH -> searchScreenNodes(
                    query = searchQuery,
                    sectionTitle = searchSectionTitle,
                    results = searchResultsOverride ?: if (searchQuery == targetWechatId) {
                        listOf(
                            node(10, text = targetName, bounds = intArrayOf(150, 240, 560, 295), flags = listOf("clickable")),
                            node(11, text = "微信号：$targetWechatId", bounds = intArrayOf(150, 300, 640, 345)),
                        )
                    } else {
                        emptyList()
                    },
                )
                Screen.CHAT_TARGET -> chatNodes(
                    title = targetName,
                    bodyNodes = targetChatBody,
                    inputText = targetChatInputText,
                )
                Screen.CHAT_INFO_TARGET -> chatInfoNodesOverride ?: chatInfoNodes(targetName)
                Screen.PROFILE_TARGET -> {
                    val base = profileNodes(targetName, profileWechatIdOverride ?: "微信号：$targetWechatId")
                    if (profileWithoutSendBtn) base.filterNot { it.text == "发消息" } else base
                }
                Screen.UNKNOWN_PAGE -> unknownPageNodes(withBackButton = unknownHasBackButton)
            }
            val input = obsInput(
                nodes = nodes,
                nowMs = nowMs,
                activity = activityOverride,
                imeVisible = imeVisible,
                hasFocusedEditable = focusedEditable,
                windowTitle = windowTitleOverride,
                windowId = windowIdOverride,
                osWindowUserMatchPrimary = osWindowMatchOverride,
                visibleWindows = visibleWindowsOverride,
            )
            val decision = WeChatIsolationController.engine.onWindowObservation(input)
            WeChatIsolationController.updateRuntimeVerification(decision)
            return input to decision
        }

        override suspend fun clickNode(summary: UiNodeSummary): Boolean {
            actions.add("click:${summary.text.ifBlank { summary.desc }}")
            val prevScreen = screen
            when (screen) {
                Screen.CHAT_OTHER -> {
                    if (summary.desc == "返回") {
                        when {
                            noProgressOnOtherChatBack -> Unit
                            backFromOtherLandsOnUnknown -> screen = Screen.UNKNOWN_PAGE
                            backFromOtherLandsOnContactsTab -> screen = Screen.CONTACTS_TAB
                            else -> screen = Screen.CHAT_LIST
                        }
                    }
                }
                Screen.CONTACTS_TAB -> {
                    if (summary.text == "微信") {
                        screen = Screen.CHAT_LIST
                    }
                }
                Screen.CHAT_LIST -> {
                    if (summary.desc == "搜索" || summary.res == "search_btn") {
                        screen = Screen.SEARCH
                    }
                }
                Screen.SEARCH -> {
                    if (summary.text == targetName) {
                        imeVisible = false
                        focusedEditable = false
                        screen = Screen.CHAT_TARGET
                    }
                }
                Screen.CHAT_TARGET -> {
                    if (summary.desc == "聊天信息") {
                        screen = Screen.CHAT_INFO_TARGET
                    }
                }
                Screen.CHAT_INFO_TARGET -> {
                    if (summary.text == targetName || summary.desc == "${targetName}头像" || summary.desc == targetName) {
                        screen = Screen.PROFILE_TARGET
                    }
                }
                Screen.PROFILE_TARGET -> {
                    if (!noProgressOnProfileReturn && (summary.text == "发消息" || summary.desc == "返回")) {
                        screen = Screen.CHAT_TARGET
                    }
                }
                Screen.UNKNOWN_PAGE -> Unit
            }
            onClickHook?.invoke(prevScreen, summary)
            return true
        }

        override suspend fun setNodeText(summary: UiNodeSummary, text: String): Boolean {
            actions.add("setText:${summary.res}:$text")
            if (screen == Screen.SEARCH) {
                searchQuery = text
                return true
            }
            return false
        }

        override suspend fun performBack(): Boolean {
            performBackCount++
            actions.add("GLOBAL_BACK")
            return true
        }

        override suspend fun waitSettled(minMs: Long, quietMs: Long, maxMs: Long) {
            nowMs += minMs
        }

        override suspend fun pushContactVerifiedWithAck(payload: JSONObject, timeoutMs: Long): JSONObject {
            return JSONObject()
                .put("ok", true)
                .put("accepted", true)
                .put("contact_verification_id", verifyAckId)
                .put("subscription_id", "sub_safe_1")
                .put("binding_version", 9)
        }

        override fun prepareControlledSwitchOut(
            expectedLiveIdentity: WeChatLiveReceptionEngine.LiveReceptionIdentity,
            req: PreparePrivateChatRequest,
            nowMs: Long,
            reasonZh: String,
            windowInput: WindowObservationInput?,
        ): WeChatIsolationController.ControlledSwitchOutOutcome {
            return WeChatIsolationController.prepareControlledSwitchOut(
                expectedLiveIdentity = expectedLiveIdentity,
                expectedPrimaryWechatId = req.verifiedWechatId,
                expectedSubscriptionId = req.subscriptionId,
                expectedBindingVersion = req.bindingVersion,
                deviceId = currentDeviceId(),
                nowMs = nowMs,
                reasonZh = reasonZh,
                isExternalUploadInFlight = { false },
                stopLiveLoop = { stoppedLiveCount++ },
                windowInput = windowInput,
                resumeOnly = req.resumeOnly,
                targetStableContactId = req.stableContactId,
                targetRoleWire = req.role.liveWire(),
                targetDisplayName = req.displayName,
            )
        }

        override fun enableLiveReceptionAfterPrepare(
            windowInput: WindowObservationInput,
            decision: GuardDecision,
            resumeOnly: Boolean,
        ): LiveReceptionStepResult {
            return WeChatIsolationController.enableLiveReception(
                windowInput = windowInput,
                guardDecision = decision,
                wsOnline = true,
                screenUnlocked = true,
                resumeOnly = resumeOnly,
            )
        }

        override fun onLiveSessionStarted(sessionToken: Long) {
            startedTokens.add(sessionToken)
        }
    }

    private fun seedCustomerThenManagerActive(
        nowMs: Long = nextBaseMs(),
        custBody: List<UiNodeSummary> = listOf(node(10, text = "你好", bounds = intArrayOf(145, 200, 480, 260))),
    ): Long {
        val meInput = obsInput(meTabNodes(), nowMs = nowMs)
        val meDec = WeChatIsolationController.engine.onWindowObservation(meInput)
        assertTrue(meDec.allowed)
        WeChatIsolationController.updateRuntimeVerification(meDec)

        fun verifyAndActivate(
            role: ContactVerificationRole,
            name: String,
            wxid: String,
            body: List<UiNodeSummary>,
            receiptId: String,
            baseMs: Long,
        ) {
            val chatIn = obsInput(chatNodes(name, body), nowMs = baseMs + 20L)
            val profIn = obsInput(profileNodes(name, "微信号：$wxid"), nowMs = baseMs + 40L)
            WeChatIsolationController.engine.startContactVerificationFlow(
                role = role,
                targetDisplayName = name,
                nowMs = baseMs,
                expectedStableContactId = wxid,
            )
            WeChatIsolationController.stepContactVerificationForPrepare(chatIn)
            val ver = WeChatIsolationController.stepContactVerificationForPrepare(profIn)
            assertTrue(ver.ok)
            val eval = WeChatIsolationController.confirmContactVerificationFromServer(
                localVerificationId = ver.session!!.verificationId,
                ack = JSONObject()
                    .put("ok", true)
                    .put("accepted", true)
                    .put("contact_verification_id", receiptId)
                    .put("subscription_id", "sub_safe_1")
                    .put("binding_version", 9),
                error = null,
                nowMs = baseMs + 60L,
            )
            assertTrue(eval.ok)
            val enterIn = obsInput(chatNodes(name, body), nowMs = baseMs + 80L)
            val enterDec = WeChatIsolationController.engine.onWindowObservation(enterIn)
            val live = WeChatIsolationController.enableLiveReception(enterIn, enterDec, wsOnline = true, screenUnlocked = true)
            assertEquals(LiveReceptionStatus.ACTIVE, live.status)
        }

        verifyAndActivate(
            role = ContactVerificationRole.CUSTOMER,
            name = "客户林女士",
            wxid = "wxid_cust_lin_88",
            body = custBody,
            receiptId = "cv_seed_cust",
            baseMs = nowMs + 100L,
        )
        val custChatIn = obsInput(chatNodes("客户林女士", custBody), nowMs = nowMs + 200L)
        val custDec = WeChatIsolationController.engine.onWindowObservation(custChatIn)
        assertTrue(custDec.allowed)
        val out = WeChatIsolationController.prepareControlledSwitchOut(
            expectedLiveIdentity = WeChatIsolationController.liveEngine.snapshotIdentity(),
            expectedPrimaryWechatId = "wxid_primary_cs_01",
            expectedSubscriptionId = "sub_safe_1",
            expectedBindingVersion = 9,
            deviceId = "dev_safe_ret_1",
            nowMs = nowMs + 220L,
            reasonZh = "test switch to manager",
            isExternalUploadInFlight = { false },
            stopLiveLoop = {},
            windowInput = custChatIn,
        )
        assertTrue(out.ok)
        verifyAndActivate(
            role = ContactVerificationRole.MANAGER,
            name = "张经理",
            wxid = "wxid_mgr_z_01",
            body = listOf(node(10, text = "先报价199", bounds = intArrayOf(145, 240, 480, 300))),
            receiptId = "cv_seed_mgr",
            baseMs = nowMs + 300L,
        )
        WeChatIsolationController.finishControlledPrepareSwitch(true)
        return nowMs + 500L
    }

    private fun targetParams(
        stableContactId: String = "wxid_cust_lin_88",
        displayName: String = "客户林女士",
        role: String = "customer",
        resumeOnly: Boolean = false,
    ): JSONObject = JSONObject().apply {
        put("subscription_id", "sub_safe_1")
        put("binding_version", 9)
        put("verified_wechat_id", "wxid_primary_cs_01")
        put("stable_contact_id", stableContactId)
        put("display_name", displayName)
        put("role", role)
        if (resumeOnly) put("resume_only", true)
    }

    @Test
    fun safeReturnFromMisplacedManagerChatViaContactsTabRestoresCustomerWithServerConfirmAndZeroGlobalBack() = runBlocking {
        val baseNow = seedCustomerThenManagerActive()
        val host = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = baseNow
            backFromOtherLandsOnContactsTab = true
            targetChatBody = listOf(
                node(10, text = "你好", bounds = intArrayOf(145, 200, 480, 260)),
                node(11, text = "请问能便宜点吗", bounds = intArrayOf(145, 290, 520, 350)),
            )
        }
        val preparer = WeChatPrivateChatPreparer(WeChatIsolationController, host)
        val res = preparer.prepare(targetParams(resumeOnly = true))

        assertTrue(res.errorCode, res.ok)
        assertEquals("cv_srv_lin_1", res.contactVerificationId)
        assertEquals(0, host.performBackCount)
        assertEquals(
            listOf(
                "click:返回",
                "click:微信",
                "click:搜索",
                "setText:search_input:wxid_cust_lin_88",
                "click:客户林女士",
                "click:聊天信息",
                "click:客户林女士",
                "click:发消息",
            ),
            host.actions,
        )
        assertTrue(host.actions.none { it.contains("发送") })
        assertEquals(LiveReceptionStatus.ACTIVE, WeChatIsolationController.liveEngine.getStatus())
        assertEquals("wxid_cust_lin_88", WeChatIsolationController.liveEngine.snapshotIdentity().stableContactId)
        assertEquals(
            listOf("请问能便宜点吗"),
            WeChatIsolationController.liveEngine.peekAllPending().map { it.contentText },
        )
    }

    @Test
    fun unknownPageOrMissingBackButtonNeverExecutesGlobalBackAndStopsWithActionableHint() = runBlocking {
        val base1 = seedCustomerThenManagerActive()
        val hostUnknown = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base1
            backFromOtherLandsOnUnknown = true
            unknownHasBackButton = true
        }
        val resUnknown = WeChatPrivateChatPreparer(WeChatIsolationController, hostUnknown).prepare(targetParams())
        assertFalse(resUnknown.ok)
        assertEquals("RETURN_TO_LIST_FAILED", resUnknown.errorCode)
        assertEquals(0, hostUnknown.performBackCount)
        assertEquals(listOf("click:返回"), hostUnknown.actions)
        assertTrue(resUnknown.recoveryHintZh.contains("会话列表"))
        assertTrue(AgentRuntime.wechatContactVerifyStatus.value.contains("会话列表"))
        assertEquals(setOf("ok", "error_code"), resUnknown.toJson().keys().asSequence().toSet())

        val base2 = seedCustomerThenManagerActive(nowMs = hostUnknown.nowMs + 5_000L)
        val hostNoBackBtn = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base2
            otherChatWithBackButton = false
        }
        val resNoBack = WeChatPrivateChatPreparer(WeChatIsolationController, hostNoBackBtn).prepare(targetParams())
        assertFalse(resNoBack.ok)
        assertEquals("RETURN_TO_LIST_FAILED", resNoBack.errorCode)
        assertEquals(0, hostNoBackBtn.performBackCount)
        assertTrue(hostNoBackBtn.actions.isEmpty())
    }

    @Test
    fun noProgressRepeatedBackStopsAfterSingleAttemptEvenWithNewChatMessage() = runBlocking {
        val base1 = seedCustomerThenManagerActive()
        val host = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base1
            noProgressOnOtherChatBack = true
            onCaptureWithIndex = { s, count ->
                if (s == Screen.CHAT_OTHER && count > 2) {
                    otherChatBody = listOf(
                        node(10, text = "先报价199", bounds = intArrayOf(145, 240, 480, 300)),
                        node(11, text = "刚收到一条新消息", bounds = intArrayOf(145, 330, 560, 390)),
                    )
                }
            }
        }
        val res = WeChatPrivateChatPreparer(WeChatIsolationController, host).prepare(targetParams())
        assertFalse(res.ok)
        assertEquals("RETURN_TO_LIST_FAILED", res.errorCode)
        assertEquals(0, host.performBackCount)
        assertEquals(1, host.actions.count { it == "click:返回" })
        assertTrue(res.recoveryHintZh.contains("防误退"))

        val base2 = seedCustomerThenManagerActive(nowMs = host.nowMs + 5_000L)
        val hostProfileStuck = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base2
            noProgressOnProfileReturn = true
        }
        val resProfileStuck = WeChatPrivateChatPreparer(WeChatIsolationController, hostProfileStuck).prepare(targetParams())
        assertFalse(resProfileStuck.ok)
        assertEquals("RETURN_TO_PRIVATE_CHAT_FAILED", resProfileStuck.errorCode)
        assertEquals(0, hostProfileStuck.performBackCount)
        assertEquals(1, hostProfileStuck.actions.count { it == "click:发消息" })
        assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(hostProfileStuck.nowMs + 10L))
    }

    @Test
    fun preActionRaceWithKeyboardFocusDraftUserInputAndWindowChangeAbortsBeforeClick() = runBlocking {
        // Race 1: keyboard appears right before verifiedClick on CHAT_OTHER (3rd capture)
        val base1 = seedCustomerThenManagerActive()
        val hostImeRace = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base1
            onCaptureWithIndex = { s, count ->
                if (s == Screen.CHAT_OTHER && count == 3) {
                    imeVisible = true
                }
            }
        }
        val resIme = WeChatPrivateChatPreparer(WeChatIsolationController, hostImeRace).prepare(targetParams())
        assertFalse(resIme.ok)
        assertEquals("USER_INPUT_ACTIVE", resIme.errorCode)
        assertTrue(hostImeRace.actions.isEmpty())
        assertTrue(resIme.recoveryHintZh.contains("键盘"))

        // Race 2: user types/focuses input (onWeChatInputActivity) while on CHAT_LIST before search click
        val base2 = seedCustomerThenManagerActive(nowMs = hostImeRace.nowMs + 5_000L)
        val hostUserInput = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base2
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.CHAT_LIST) {
                    WeChatIsolationController.engine.onWeChatInputActivity(nowMs = nowMs + 10L, isEditable = true)
                }
            }
        }
        val resUserInput = WeChatPrivateChatPreparer(WeChatIsolationController, hostUserInput).prepare(targetParams())
        assertFalse(resUserInput.ok)
        assertEquals("USER_INPUT_ACTIVE", resUserInput.errorCode)
        assertFalse(hostUserInput.actions.contains("click:搜索"))

        // Race 3: user modifies search query text during search polling
        val base3 = seedCustomerThenManagerActive(nowMs = hostUserInput.nowMs + 5_000L)
        val hostSearchTamper = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base3
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.SEARCH && searchQuery == "wxid_cust_lin_88") {
                    searchQuery = "wxid_user_edited"
                }
            }
        }
        val resTamper = WeChatPrivateChatPreparer(WeChatIsolationController, hostSearchTamper).prepare(targetParams())
        assertFalse(resTamper.ok)
        assertEquals("USER_INPUT_ACTIVE", resTamper.errorCode)
        assertFalse(hostSearchTamper.actions.contains("click:客户林女士"))

        // Race 4: windowId changes mid-flight
        val base4 = seedCustomerThenManagerActive(nowMs = hostSearchTamper.nowMs + 5_000L)
        val hostWinChange = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base4
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.CHAT_LIST) {
                    windowIdOverride = 202
                }
            }
        }
        val resWin = WeChatPrivateChatPreparer(WeChatIsolationController, hostWinChange).prepare(targetParams())
        assertFalse(resWin.ok)
        assertTrue(resWin.errorCode in setOf("WINDOW_CONTEXT_CHANGED", "WECHAT_PRIMARY_UNVERIFIED"))
        assertFalse(hostWinChange.actions.contains("click:搜索"))
    }

    @Test
    fun dialogConsentWaitingUnknownSourceDualChooserAndEmptyNodesStopWithoutBypassOrScreenshot() = runBlocking {
        // 1. Dialog node (win = "dialog")
        val base1 = seedCustomerThenManagerActive()
        val hostDialog = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base1
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.CHAT_LIST) {
                    customNodesOverride = chatListNodes() + node(99, text = "确认退出？", win = "dialog")
                }
            }
        }
        val resDialog = WeChatPrivateChatPreparer(WeChatIsolationController, hostDialog).prepare(targetParams())
        assertFalse(resDialog.ok)
        assertEquals("DIALOG_ACTIVE", resDialog.errorCode)
        assertTrue(resDialog.recoveryHintZh.contains("弹窗"))

        // 2. Consent waiting (scopedConsentManager pending prompt)
        val base2 = seedCustomerThenManagerActive(nowMs = hostDialog.nowMs + 5_000L)
        val beginConsent = WeChatIsolationController.scopedConsentManager.beginScopedConsentRequest(
            flowId = "flow_wait_1",
            epoch = 1L,
            subscriptionId = "sub_safe_1",
            bindingVersion = 9,
            apiLevel = 35,
        )
        assertNotNull(beginConsent.first)
        val hostConsent = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base2
        }
        val resConsent = WeChatPrivateChatPreparer(WeChatIsolationController, hostConsent).prepare(targetParams())
        assertFalse(resConsent.ok)
        assertEquals("CONSENT_DIALOG_ACTIVE", resConsent.errorCode)
        assertTrue(hostConsent.actions.isEmpty())
        assertTrue(resConsent.recoveryHintZh.contains("授权"))
        WeChatIsolationController.scopedConsentManager.invalidateAll()

        // 3. Unknown source (multiple visible windows)
        val base3 = seedCustomerThenManagerActive(nowMs = hostConsent.nowMs + 5_000L)
        val hostMultiWin = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base3
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.CHAT_LIST) {
                    visibleWindowsOverride = listOf(
                        VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 101, isFocused = true, isActive = true, rootReadable = true),
                        VisibleWindowMeta(pkg = "com.other.app", windowTitle = "浮窗", windowId = 102, rootReadable = true),
                    )
                }
            }
        }
        val resMultiWin = WeChatPrivateChatPreparer(WeChatIsolationController, hostMultiWin).prepare(targetParams())
        assertFalse(resMultiWin.ok)
        assertEquals("WECHAT_SOURCE_UNKNOWN", resMultiWin.errorCode)
        assertFalse(hostMultiWin.actions.contains("click:搜索"))

        // 4. Dual-app chooser
        val base4 = seedCustomerThenManagerActive(nowMs = hostMultiWin.nowMs + 5_000L)
        val hostChooser = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base4
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.CHAT_LIST) {
                    customNodesOverride = listOf(
                        node(1, text = "选择要打开的应用", win = "app"),
                        node(2, text = "微信", flags = listOf("clickable")),
                        node(3, text = "微信(分身)", flags = listOf("clickable")),
                    )
                }
            }
        }
        val resChooser = WeChatPrivateChatPreparer(WeChatIsolationController, hostChooser).prepare(targetParams())
        assertFalse(resChooser.ok)
        assertEquals("DUAL_APP_CHOOSER_ACTIVE", resChooser.errorCode)

        // 5. Unreadable / empty A11y nodes never bypass consent or screenshot
        val base5 = seedCustomerThenManagerActive(nowMs = hostChooser.nowMs + 5_000L)
        val hostEmpty = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base5
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.CHAT_LIST) {
                    osWindowMatchOverride = true
                    customNodesOverride = emptyList()
                }
            }
        }
        val resEmpty = WeChatPrivateChatPreparer(WeChatIsolationController, hostEmpty).prepare(targetParams())
        assertFalse(resEmpty.ok)
        assertEquals("A11Y_NODES_EMPTY", resEmpty.errorCode)
        assertFalse(WeChatIsolationController.scopedConsentManager.hasAnyPendingPrompt())
        assertTrue(resEmpty.recoveryHintZh.contains("未私自截屏"))
    }

    @Test
    fun searchNeverClicksByTitleOnlyOrGroupSectionAndRejectsGroupOrMismatch() = runBlocking {
        // 1. Title-only row without 微信号 line -> CONTACT_NOT_FOUND, never clicked
        val base1 = seedCustomerThenManagerActive()
        val hostTitleOnly = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base1
            searchResultsOverride = listOf(
                node(10, text = "客户林女士", bounds = intArrayOf(150, 240, 560, 295), flags = listOf("clickable")),
            )
        }
        val resTitleOnly = WeChatPrivateChatPreparer(WeChatIsolationController, hostTitleOnly).prepare(targetParams())
        assertFalse(resTitleOnly.ok)
        assertEquals("CONTACT_NOT_FOUND", resTitleOnly.errorCode)
        assertFalse(hostTitleOnly.actions.contains("click:客户林女士"))

        // 2. Row under "群聊" section -> GROUP_CHAT_FORBIDDEN, never clicked
        val base2 = seedCustomerThenManagerActive(nowMs = hostTitleOnly.nowMs + 5_000L)
        val hostGroupSection = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base2
            searchSectionTitle = "群聊"
        }
        val resGroupSection = WeChatPrivateChatPreparer(WeChatIsolationController, hostGroupSection).prepare(targetParams())
        assertFalse(resGroupSection.ok)
        assertEquals("GROUP_CHAT_FORBIDDEN", resGroupSection.errorCode)
        assertFalse(hostGroupSection.actions.contains("click:客户林女士"))

        // 3. Profile incomplete/masked 微信号 -> stops cleanly
        val base3 = seedCustomerThenManagerActive(nowMs = hostGroupSection.nowMs + 5_000L)
        val hostMaskedId = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base3
            profileWechatIdOverride = "微信号：wxid_cust_***"
        }
        val resMasked = WeChatPrivateChatPreparer(WeChatIsolationController, hostMaskedId).prepare(targetParams())
        assertFalse(resMasked.ok)
        assertEquals("CONTACT_WECHAT_ID_INCOMPLETE", resMasked.errorCode)
        assertEquals(LiveReceptionStatus.IDLE, WeChatIsolationController.liveEngine.getStatus())
        assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(hostMaskedId.nowMs + 10L))
    }

    @Test
    fun profileReturnFallsBackToVerifiedBackButtonWhenSendButtonAbsentWithoutGlobalBack() = runBlocking {
        val base1 = seedCustomerThenManagerActive()
        val host = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base1
            profileWithoutSendBtn = true
        }
        val res = WeChatPrivateChatPreparer(WeChatIsolationController, host).prepare(targetParams())
        assertTrue(res.errorCode, res.ok)
        assertEquals(0, host.performBackCount)
        assertTrue(host.actions.last() == "click:返回")
        assertEquals(LiveReceptionStatus.ACTIVE, WeChatIsolationController.liveEngine.getStatus())
    }

    @Test
    fun duplicateListRowsGroupChatAndUnknownReturnPageStopSafelyWithActionableHints() = runBlocking {
        // 1. Duplicate displayName in search (one matching wxid, one different wxid) -> AMBIGUOUS_CONTACT_NAME
        val base1 = seedCustomerThenManagerActive()
        val hostDup = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base1
            searchResultsOverride = listOf(
                node(10, text = "客户林女士", bounds = intArrayOf(150, 240, 560, 295), flags = listOf("clickable")),
                node(11, text = "微信号：wxid_cust_lin_88", bounds = intArrayOf(150, 300, 640, 345)),
                node(12, text = "客户林女士", bounds = intArrayOf(150, 440, 560, 495), flags = listOf("clickable")),
                node(13, text = "微信号：wxid_other_lin_02", bounds = intArrayOf(150, 500, 640, 545)),
            )
        }
        val resDup = WeChatPrivateChatPreparer(WeChatIsolationController, hostDup).prepare(targetParams())
        assertFalse(resDup.ok)
        assertEquals("AMBIGUOUS_CONTACT_NAME", resDup.errorCode)
        assertFalse(hostDup.actions.contains("click:客户林女士"))
        assertTrue(resDup.recoveryHintZh.contains("重名"))

        // 2. Group chat entered after search -> GROUP_CHAT_FORBIDDEN
        val base2 = seedCustomerThenManagerActive(nowMs = nextBaseMs())
        val hostGroup = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base2
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.CHAT_TARGET) {
                    customNodesOverride = chatNodes("客户林女士(3)")
                }
            }
        }
        val resGroup = WeChatPrivateChatPreparer(WeChatIsolationController, hostGroup).prepare(targetParams())
        assertFalse(resGroup.ok)
        assertEquals("GROUP_CHAT_FORBIDDEN", resGroup.errorCode)
        assertFalse(hostGroup.actions.contains("click:聊天信息"))
        assertTrue(resGroup.recoveryHintZh.contains("群聊"))

        // 3. Returning from profile lands on unknown page -> clears verification, never calls global Back
        val base3 = seedCustomerThenManagerActive(nowMs = nextBaseMs())
        var sentVerifyAck = false
        val hostUnknownReturn = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base3
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.CHAT_TARGET && sentVerifyAck) {
                    customNodesOverride = unknownPageNodes(withBackButton = true)
                } else if (s == Screen.PROFILE_TARGET) {
                    sentVerifyAck = true
                }
            }
        }
        val resUnknownRet = WeChatPrivateChatPreparer(WeChatIsolationController, hostUnknownReturn).prepare(targetParams())
        assertFalse(resUnknownRet.ok)
        assertEquals("RETURN_TO_PRIVATE_CHAT_FAILED", resUnknownRet.errorCode)
        assertEquals(0, hostUnknownReturn.performBackCount)
        assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(hostUnknownReturn.nowMs + 10L))
        assertTrue(resUnknownRet.recoveryHintZh.contains("返回"))
    }

    @Test
    fun draftInMisplacedChatStopsBeforeSwitchOutAndAllRecoveryHintsAreCleanChinese() = runBlocking {
        val base1 = seedCustomerThenManagerActive()
        val hostDraft = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base1
            otherChatInputText = "正在编辑的经理指令草稿"
        }
        val resDraft = WeChatPrivateChatPreparer(WeChatIsolationController, hostDraft).prepare(targetParams())
        assertFalse(resDraft.ok)
        assertEquals("USER_INPUT_ACTIVE", resDraft.errorCode)
        assertEquals(0, hostDraft.stoppedLiveCount)
        assertTrue(hostDraft.actions.isEmpty())
        assertEquals(LiveReceptionStatus.ACTIVE, WeChatIsolationController.liveEngine.getStatus())
        assertTrue(resDraft.recoveryHintZh.contains("草稿"))

        val codes = listOf(
            "USER_INPUT_ACTIVE",
            "DIALOG_ACTIVE",
            "CONSENT_DIALOG_ACTIVE",
            "CONTINUITY_VERIFICATION_ACTIVE",
            "CLONE_WINDOW_FORBIDDEN",
            "DUAL_APP_CHOOSER_ACTIVE",
            "WECHAT_SOURCE_UNKNOWN",
            "A11Y_NODES_EMPTY",
            "A11Y_DISABLED",
            "SCREEN_LOCKED",
            "DEVICE_PAUSED",
            "LIVE_RECEPTION_STOPPED",
            "LIVE_RECEPTION_NOT_ACTIVE",
            "CONTROLLED_CHAT_REQUIRED",
            "NOT_IN_WECHAT",
            "NOT_IN_PRIVATE_CHAT",
            "GROUP_CHAT_FORBIDDEN",
            "WECHAT_PRIMARY_UNVERIFIED",
            "WINDOW_CONTEXT_CHANGED",
            "PENDING_LIVE_UPLOAD",
            "RETURN_TO_LIST_FAILED",
            "RETURN_TO_PRIVATE_CHAT_FAILED",
            "AMBIGUOUS_CONTACT_NAME",
            "CONTACT_NOT_FOUND",
            "CONTACT_WECHAT_ID_MISMATCH",
            "CONTACT_WECHAT_ID_INCOMPLETE",
            "PROFILE_NAVIGATION_FAILED",
            "SERVER_VERIFY_REJECTED",
            "FOLLOW_CHECKPOINT_MISSING",
            "PREPARE_FAILED",
        )
        for (code in codes) {
            val hint = WeChatUiGuidance.prepareRecoveryHint(code)
            assertTrue("Missing Chinese recovery hint for $code", hint.any { it in '\u4e00'..'\u9fff' })
            assertFalse(hint.contains("wxid_"))
            assertFalse(hint.contains(code))
        }
    }

    @Test
    fun searchRequiresExplicitContactsSectionAndSameRowWithoutCrossSectionOrChatSpoofing() = runBlocking {
        // 1. Disallowed/unknown/missing section headers even with exact name + full wxid must never click
        for (badHeader in listOf("文件", "更多搜索结果", "其他结果", "最常使用", "聊天记录", "未知分区", null)) {
            val base = seedCustomerThenManagerActive(nowMs = nextBaseMs())
            val host = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
                nowMs = base
                searchSectionTitle = badHeader
            }
            val res = WeChatPrivateChatPreparer(WeChatIsolationController, host).prepare(targetParams())
            assertFalse("Section header=$badHeader must be rejected", res.ok)
            assertEquals("Section header=$badHeader errorCode", "SEARCH_ROW_NOT_FOUND", res.errorCode)
            assertFalse("Section header=$badHeader must not click", host.actions.contains("click:客户林女士"))
        }

        // 2. Cross-section: 联系人 header above, then 文件 / 聊天记录 / 未知分区 before target row -> rejected
        val baseCross = seedCustomerThenManagerActive(nowMs = nextBaseMs())
        val hostCross = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = baseCross
            searchSectionTitle = "联系人"
            searchResultsOverride = listOf(
                node(10, text = "张三", bounds = intArrayOf(150, 220, 480, 270), flags = listOf("clickable")),
                node(11, text = "微信号：wxid_other_zhang", bounds = intArrayOf(150, 275, 620, 315)),
                node(12, text = "文件", bounds = intArrayOf(40, 340, 260, 385)),
                node(13, text = "客户林女士", bounds = intArrayOf(150, 410, 560, 465), flags = listOf("clickable")),
                node(14, text = "微信号：wxid_cust_lin_88", bounds = intArrayOf(150, 470, 640, 515)),
            )
        }
        val resCross = WeChatPrivateChatPreparer(WeChatIsolationController, hostCross).prepare(targetParams())
        assertFalse(resCross.ok)
        assertEquals("SEARCH_ROW_NOT_FOUND", resCross.errorCode)
        assertFalse(hostCross.actions.contains("click:客户林女士"))

        // 3a. Cross-row mismatch: Row 1 has target name + wrong wxid, Row 2 has other name + target wxid -> CONTACT_TITLE_MISMATCH
        val baseMismatchRow = seedCustomerThenManagerActive(nowMs = nextBaseMs())
        val hostMismatchRow = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = baseMismatchRow
            searchSectionTitle = "联系人"
            searchResultsOverride = listOf(
                node(10, text = "客户林女士", bounds = intArrayOf(150, 220, 560, 270), flags = listOf("clickable")),
                node(11, text = "微信号：wxid_wrong_lin", bounds = intArrayOf(150, 275, 640, 310)),
                node(12, text = "张某", bounds = intArrayOf(150, 325, 420, 365), flags = listOf("clickable")),
                node(13, text = "微信号：wxid_cust_lin_88", bounds = intArrayOf(150, 370, 640, 410)),
            )
        }
        val resMismatchRow = WeChatPrivateChatPreparer(WeChatIsolationController, hostMismatchRow).prepare(targetParams())
        assertFalse(resMismatchRow.ok)
        assertEquals("CONTACT_TITLE_MISMATCH", resMismatchRow.errorCode)
        assertFalse(hostMismatchRow.actions.contains("click:客户林女士"))
        assertFalse(hostMismatchRow.actions.contains("click:张某"))

        // 3b. Cross-row pairing trap: Row 1 name + wrong wxid, followed by orphan target wxid within 95px -> SEARCH_ROW_NOT_FOUND
        val baseOrphanId = seedCustomerThenManagerActive(nowMs = nextBaseMs())
        val hostOrphanId = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = baseOrphanId
            searchSectionTitle = "联系人"
            searchResultsOverride = listOf(
                node(10, text = "客户林女士", bounds = intArrayOf(150, 220, 560, 265), flags = listOf("clickable")),
                node(11, text = "微信号：wxid_wrong_lin", bounds = intArrayOf(150, 270, 640, 305)),
                node(12, text = "微信号：wxid_cust_lin_88", bounds = intArrayOf(150, 315, 640, 350)),
            )
        }
        val resOrphanId = WeChatPrivateChatPreparer(WeChatIsolationController, hostOrphanId).prepare(targetParams())
        assertFalse(resOrphanId.ok)
        assertEquals("SEARCH_ROW_NOT_FOUND", resOrphanId.errorCode)
        assertFalse(hostOrphanId.actions.contains("click:客户林女士"))

        // 4. Chat-body spoofing: timestamp / 相关聊天记录 marker in the row -> rejected
        val baseSpoof = seedCustomerThenManagerActive(nowMs = nextBaseMs())
        val hostSpoof = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = baseSpoof
            searchSectionTitle = "联系人"
            searchResultsOverride = listOf(
                node(10, text = "客户林女士", bounds = intArrayOf(150, 240, 560, 295), flags = listOf("clickable")),
                node(11, text = "17:30", bounds = intArrayOf(780, 245, 920, 285)),
                node(12, text = "微信号：wxid_cust_lin_88", bounds = intArrayOf(150, 300, 640, 345)),
                node(13, text = "3条相关聊天记录", bounds = intArrayOf(150, 355, 520, 395)),
            )
        }
        val resSpoof = WeChatPrivateChatPreparer(WeChatIsolationController, hostSpoof).prepare(targetParams())
        assertFalse(resSpoof.ok)
        assertEquals("SEARCH_ROW_NOT_FOUND", resSpoof.errorCode)
        assertFalse(hostSpoof.actions.contains("click:客户林女士"))

        // 5. Real FTSMainUI layout: 联系人 section above (non-clickable TextViews inside row),
        //    聊天记录 section below ALSO containing 客户林女士 summary -> picks 联系人 row cleanly
        val baseReal = seedCustomerThenManagerActive(nowMs = nextBaseMs())
        val hostRealFts = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = baseReal
            windowIdOverride = 101
            activityOverride = ".ui.chatting.ChattingUI"
            searchSectionTitle = "联系人"
            searchResultsOverride = listOf(
                node(10, text = "客户林女士", bounds = intArrayOf(150, 240, 560, 295), flags = emptyList()),
                node(11, text = "微信号：wxid_cust_lin_88", bounds = intArrayOf(150, 300, 640, 345), flags = emptyList()),
                node(12, text = "聊天记录", bounds = intArrayOf(40, 390, 260, 435), flags = emptyList()),
                node(13, text = "客户林女士", bounds = intArrayOf(150, 460, 560, 515), flags = listOf("clickable")),
                node(14, text = "2条相关聊天记录", bounds = intArrayOf(150, 520, 640, 565), flags = emptyList()),
            )
            onClickHook = { prev, _ ->
                when (prev) {
                    Screen.CHAT_OTHER -> {
                        windowIdOverride = 102
                        activityOverride = ".ui.LauncherUI"
                    }
                    Screen.CHAT_LIST -> {
                        windowIdOverride = 103
                        activityOverride = ".plugin.fts.ui.FTSMainUI"
                        imeVisible = true
                        focusedEditable = true
                    }
                    Screen.SEARCH -> {
                        windowIdOverride = 104
                        activityOverride = ".ui.chatting.ChattingUI"
                    }
                    Screen.CHAT_TARGET -> {
                        windowIdOverride = 105
                        activityOverride = ".ui.chatting.SingleChatInfoUI"
                    }
                    Screen.CHAT_INFO_TARGET -> {
                        windowIdOverride = 106
                        activityOverride = ".plugin.profile.ui.ContactInfoUI"
                    }
                    Screen.PROFILE_TARGET -> {
                        windowIdOverride = 107
                        activityOverride = ".ui.chatting.ChattingUI"
                    }
                    else -> Unit
                }
            }
        }
        val resReal = WeChatPrivateChatPreparer(WeChatIsolationController, hostRealFts).prepare(targetParams())
        assertTrue(resReal.errorCode, resReal.ok)
        assertEquals("cv_srv_lin_1", resReal.contactVerificationId)
        assertEquals(LiveReceptionStatus.ACTIVE, WeChatIsolationController.liveEngine.getStatus())
    }

    @Test
    fun preActionRecheckBlocksUnexpectedWindowOrPageChangeWhileAuthorizedTransitionsSucceed() = runBlocking {
        // 1. Unexpected page change right before click (same windowId, page switches right before click)
        val base1 = seedCustomerThenManagerActive()
        val hostPreActionChange = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base1
            onCaptureWithIndex = { s, count ->
                if (s == Screen.CHAT_OTHER && count == 3) {
                    customNodesOverride = chatNodes("李四")
                }
            }
        }
        val resPreChange = WeChatPrivateChatPreparer(WeChatIsolationController, hostPreActionChange).prepare(targetParams())
        assertFalse(resPreChange.ok)
        assertEquals("WINDOW_CONTEXT_CHANGED", resPreChange.errorCode)
        assertTrue(hostPreActionChange.actions.isEmpty())

        // 2. Unexpected windowId change during search polling (without navigation action) -> blocked
        val base2 = seedCustomerThenManagerActive(nowMs = nextBaseMs())
        val hostPollWinChange = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base2
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.SEARCH && searchQuery == "wxid_cust_lin_88") {
                    windowIdOverride = 299
                }
            }
        }
        val resPollWin = WeChatPrivateChatPreparer(WeChatIsolationController, hostPollWinChange).prepare(targetParams())
        assertFalse(resPollWin.ok)
        assertTrue(resPollWin.errorCode in setOf("WINDOW_CONTEXT_CHANGED", "WECHAT_PRIMARY_UNVERIFIED"))
        assertFalse(hostPollWinChange.actions.contains("click:客户林女士"))
    }

    @Test
    fun chatInfoSingleTileAvatarAndNameDeduplicatesWhileTrueDuplicatesStillBlock() = runBlocking {
        // 1. Single contact tile with ImageView avatar (desc="客户林女士头像") + TextView ("客户林女士") -> succeeds
        val base1 = seedCustomerThenManagerActive()
        val hostAvatarPlusName = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base1
            chatInfoNodesOverride = listOf(
                node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")),
                node(2, text = "聊天信息", bounds = intArrayOf(180, 55, 450, 125)),
                node(3, desc = "客户林女士头像", cls = "ImageView", bounds = intArrayOf(80, 180, 220, 310), flags = listOf("clickable")),
                node(4, text = "客户林女士", cls = "TextView", bounds = intArrayOf(80, 320, 220, 365), flags = emptyList()),
                node(5, text = "查找聊天记录", bounds = intArrayOf(80, 580, 450, 640), flags = listOf("clickable")),
            )
        }
        val resSingleTile = WeChatPrivateChatPreparer(WeChatIsolationController, hostAvatarPlusName).prepare(targetParams())
        assertTrue(resSingleTile.errorCode, resSingleTile.ok)
        assertTrue(hostAvatarPlusName.actions.contains("click:客户林女士头像"))

        // 2. Two distinct contact tiles with same displayName -> AMBIGUOUS_CONTACT_NAME
        val base2 = seedCustomerThenManagerActive(nowMs = nextBaseMs())
        val hostTwoTiles = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base2
            chatInfoNodesOverride = listOf(
                node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")),
                node(2, text = "聊天信息", bounds = intArrayOf(180, 55, 450, 125)),
                node(3, desc = "客户林女士头像", cls = "ImageView", bounds = intArrayOf(80, 180, 220, 310), flags = listOf("clickable")),
                node(4, text = "客户林女士", cls = "TextView", bounds = intArrayOf(80, 320, 220, 365), flags = emptyList()),
                node(5, desc = "客户林女士头像", cls = "ImageView", bounds = intArrayOf(300, 180, 440, 310), flags = listOf("clickable")),
                node(6, text = "客户林女士", cls = "TextView", bounds = intArrayOf(300, 320, 440, 365), flags = emptyList()),
            )
        }
        val resTwoTiles = WeChatPrivateChatPreparer(WeChatIsolationController, hostTwoTiles).prepare(targetParams())
        assertFalse(resTwoTiles.ok)
        assertEquals("AMBIGUOUS_CONTACT_NAME", resTwoTiles.errorCode)
    }

    @Test
    fun passiveSearchSamplingAndImeCollapseDoNotFalseTriggerWhileRealUserInputBlocks() = runBlocking {
        // 1. Passive sampling while on SEARCH with IME open & 1-poll search IME collapse -> must NOT false-trigger 1325
        val base1 = seedCustomerThenManagerActive()
        var delayedChatEnter = false
        val hostPassiveIme = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base1
            onClickHook = { prev, _ ->
                if (prev == Screen.CHAT_LIST) {
                    imeVisible = true
                    focusedEditable = true
                } else if (prev == Screen.SEARCH) {
                    // Simulate search screen still settling/collapsing IME on first enter-chat poll
                    screen = Screen.SEARCH
                    imeVisible = true
                    focusedEditable = true
                    delayedChatEnter = true
                }
            }
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.SEARCH && searchQuery == "wxid_cust_lin_88") {
                    if (delayedChatEnter) {
                        // On next capture after the settling poll, transition to CHAT_TARGET with IME closed
                        delayedChatEnter = false
                    } else {
                        // Passive window observation during search polling with IME visible
                        WeChatIsolationController.engine.onWindowObservation(
                            obsInput(
                                nodes = searchScreenNodes(
                                    query = "wxid_cust_lin_88",
                                    results = listOf(
                                        node(10, text = "客户林女士", bounds = intArrayOf(150, 240, 560, 295), flags = listOf("clickable")),
                                        node(11, text = "微信号：wxid_cust_lin_88", bounds = intArrayOf(150, 300, 640, 345)),
                                    ),
                                ),
                                nowMs = nowMs + 10L,
                                imeVisible = true,
                                hasFocusedEditable = true,
                                windowId = windowIdOverride,
                            )
                        )
                    }
                }
            }
        }
        // Adjust hook so poll 0 sees SEARCH with IME, then waitSettled moves to CHAT_TARGET with IME closed
        val hostSettlingIme = object : PrepareHostBridge by hostPassiveIme {
            var enterPollsAfterClick = 0
            override suspend fun clickNode(summary: UiNodeSummary): Boolean = hostPassiveIme.clickNode(summary)
            override suspend fun clickNode(summary: UiNodeSummary, allowSearchIme: Boolean): Boolean {
                val ok = hostPassiveIme.clickNode(summary)
                if (delayedChatEnter) enterPollsAfterClick = 1
                return ok
            }
            override suspend fun waitSettled(minMs: Long, quietMs: Long, maxMs: Long) {
                hostPassiveIme.waitSettled(minMs, quietMs, maxMs)
                if (enterPollsAfterClick > 0) {
                    enterPollsAfterClick++
                    if (enterPollsAfterClick >= 3) {
                        hostPassiveIme.imeVisible = false
                        hostPassiveIme.focusedEditable = false
                        hostPassiveIme.screen = Screen.CHAT_TARGET
                        enterPollsAfterClick = 0
                    }
                }
            }
        }
        val resPassiveOk = WeChatPrivateChatPreparer(WeChatIsolationController, hostSettlingIme).prepare(targetParams())
        assertTrue(resPassiveOk.errorCode, resPassiveOk.ok)

        // 2. Real user input intervention after leaving search -> MUST block with USER_INPUT_ACTIVE
        val base2 = seedCustomerThenManagerActive(nowMs = nextBaseMs())
        val hostRealInput = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base2
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.CHAT_TARGET) {
                    WeChatIsolationController.engine.onWeChatInputActivity(nowMs = nowMs + 15L, isEditable = true)
                }
            }
        }
        val resRealInput = WeChatPrivateChatPreparer(WeChatIsolationController, hostRealInput).prepare(targetParams())
        assertFalse(resRealInput.ok)
        assertEquals("USER_INPUT_ACTIVE", resRealInput.errorCode)
        assertFalse(hostRealInput.actions.contains("click:聊天信息"))
    }

    @Test
    fun chatListRowsContainingServiceOrPayDoNotMisclassifyAsOtherMainTab() = runBlocking {
        val base1 = seedCustomerThenManagerActive()
        val hostServicePayList = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base1
            chatListNodesOverride = listOf(
                node(1, text = "微信(2)", bounds = intArrayOf(60, 55, 240, 125)),
                node(2, desc = "搜索", cls = "ImageButton", res = "search_btn", bounds = intArrayOf(820, 55, 900, 125), flags = listOf("clickable")),
                node(3, text = "微信支付", bounds = intArrayOf(150, 210, 480, 260), flags = listOf("clickable")),
                node(4, text = "支付", bounds = intArrayOf(150, 270, 560, 315)),
                node(5, text = "服务", bounds = intArrayOf(150, 360, 480, 415), flags = listOf("clickable")),
                node(6, text = "微信", bounds = intArrayOf(60, 900, 200, 970), flags = listOf("clickable")),
                node(7, text = "通讯录", bounds = intArrayOf(300, 900, 450, 970), flags = listOf("clickable")),
                node(8, text = "发现", bounds = intArrayOf(550, 900, 700, 970), flags = listOf("clickable")),
                node(9, text = "我", bounds = intArrayOf(800, 900, 940, 970), flags = listOf("clickable")),
            )
        }
        val res = WeChatPrivateChatPreparer(WeChatIsolationController, hostServicePayList).prepare(targetParams())
        assertTrue(res.errorCode, res.ok)
        assertEquals("click:搜索", hostServicePayList.actions[1])
        assertFalse(hostServicePayList.actions.drop(1).contains("click:微信"))
    }

    @Test
    fun prefillEarlyClearAndSameTextTypedNeverStealSearchInputOrClickStaleContact() = runBlocking {
        // 1. prefill (with onWeChatInputActivity on first search screen capture) -> must NOT call setNodeText or click customer
        val base1 = seedCustomerThenManagerActive()
        var searchCount1 = 0
        val hostPrefillEvent = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base1
            osWindowMatchOverride = true
            onClickHook = { _, _ ->
                when (screen) {
                    Screen.SEARCH -> { activityOverride = ".plugin.fts.ui.FTSMainUI"; windowIdOverride = 103 }
                    Screen.CHAT_TARGET -> { activityOverride = ".ui.chatting.ChattingUI"; windowIdOverride = 104 }
                    else -> Unit
                }
            }
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.SEARCH) {
                    searchCount1++
                    if (searchCount1 == 1) {
                        searchQuery = "user_draft"
                        WeChatIsolationController.engine.onWeChatInputActivity(nowMs = nowMs, isEditable = true)
                    }
                }
            }
        }
        val resPrefillEvent = WeChatPrivateChatPreparer(WeChatIsolationController, hostPrefillEvent).prepare(targetParams(resumeOnly = true))
        assertFalse(resPrefillEvent.ok)
        assertEquals("USER_INPUT_ACTIVE", resPrefillEvent.errorCode)
        assertFalse(hostPrefillEvent.actions.any { it.startsWith("setText:") })
        assertFalse(hostPrefillEvent.actions.contains("click:客户林女士"))

        // 2. prefill (non-empty real initial text even without a new input event) -> must NOT overwrite
        val base2 = seedCustomerThenManagerActive(nowMs = nextBaseMs())
        var searchCount2 = 0
        val hostPrefillTextOnly = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base2
            osWindowMatchOverride = true
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.SEARCH) {
                    searchCount2++
                    if (searchCount2 == 1) {
                        searchQuery = "user_existing_query"
                    }
                }
            }
        }
        val resPrefillText = WeChatPrivateChatPreparer(WeChatIsolationController, hostPrefillTextOnly).prepare(targetParams(resumeOnly = true))
        assertFalse(resPrefillText.ok)
        assertEquals("USER_INPUT_ACTIVE", resPrefillText.errorCode)
        assertFalse(hostPrefillTextOnly.actions.any { it.startsWith("setText:") })
        assertFalse(hostPrefillTextOnly.actions.contains("click:客户林女士"))

        // 3. earlyclear (search box cleared at first result poll while stale contact + chat-history rows still visible) -> must NOT click
        val base3 = seedCustomerThenManagerActive(nowMs = nextBaseMs())
        var searchCount3 = 0
        val hostEarlyClear = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base3
            osWindowMatchOverride = true
            onClickHook = { _, _ ->
                when (screen) {
                    Screen.SEARCH -> { activityOverride = ".plugin.fts.ui.FTSMainUI"; windowIdOverride = 103 }
                    Screen.CHAT_TARGET -> { activityOverride = ".ui.chatting.ChattingUI"; windowIdOverride = 104 }
                    else -> Unit
                }
            }
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.SEARCH) {
                    searchCount3++
                }
                if (s == Screen.SEARCH && searchQuery.isNotEmpty()) {
                    if (searchCount3 >= 3) {
                        searchQuery = ""
                        WeChatIsolationController.engine.onWeChatInputActivity(nowMs = nowMs, isEditable = true)
                    }
                    searchResultsOverride = listOf(
                        node(10, text = "客户林女士", bounds = intArrayOf(191, 226, 459, 259), flags = listOf("clickable")),
                        node(11, text = "微信号：wxid_cust_lin_88", bounds = intArrayOf(191, 266, 738, 294)),
                        node(12, text = "聊天记录", bounds = intArrayOf(42, 333, 201, 354)),
                        node(13, text = "客户林女士", bounds = intArrayOf(191, 380, 459, 404)),
                    )
                }
            }
        }
        val resEarlyClear = WeChatPrivateChatPreparer(WeChatIsolationController, hostEarlyClear).prepare(targetParams(resumeOnly = true))
        assertFalse(resEarlyClear.ok)
        assertEquals("USER_INPUT_ACTIVE", resEarlyClear.errorCode)
        assertFalse(hostEarlyClear.actions.contains("click:客户林女士"))

        // 4. earlyclear with showing_hint restored and no input event -> still must NOT click stale results
        val base4 = seedCustomerThenManagerActive(nowMs = nextBaseMs())
        var searchCount4 = 0
        val hostHintClear = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base4
            osWindowMatchOverride = true
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.SEARCH) {
                    searchCount4++
                }
                if (s == Screen.SEARCH && searchCount4 >= 3) {
                    customNodesOverride = listOf(
                        node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")),
                        node(2, text = "搜索", cls = "EditText", res = "search_input", bounds = intArrayOf(120, 52, 860, 97), flags = listOf("editable", "showing_hint")),
                        node(3, text = "联系人", bounds = intArrayOf(40, 144, 250, 164)),
                        node(10, text = "客户林女士", bounds = intArrayOf(191, 186, 459, 209), flags = listOf("clickable")),
                        node(11, text = "微信号：wxid_cust_lin_88", bounds = intArrayOf(191, 216, 738, 234)),
                    )
                }
            }
        }
        val resHintClear = WeChatPrivateChatPreparer(WeChatIsolationController, hostHintClear).prepare(targetParams(resumeOnly = true))
        assertFalse(resHintClear.ok)
        assertEquals("USER_INPUT_ACTIVE", resHintClear.errorCode)
        assertFalse(hostHintClear.actions.contains("click:客户林女士"))

        // 5. typed (onWeChatInputActivity fires at same nowMs while text happens to match target wxid) -> must abort via input generation
        val base5 = seedCustomerThenManagerActive(nowMs = nextBaseMs())
        var searchCount5 = 0
        val hostTypedSameText = SafeReturnHost(initialScreen = Screen.CHAT_OTHER).apply {
            nowMs = base5
            osWindowMatchOverride = true
            onCaptureWithIndex = { s, _ ->
                if (s == Screen.SEARCH) {
                    searchCount5++
                }
                if (s == Screen.SEARCH && searchQuery.isNotEmpty()) {
                    WeChatIsolationController.engine.onWeChatInputActivity(nowMs = nowMs, isEditable = true)
                    searchResultsOverride = listOf(
                        node(10, text = "客户林女士", bounds = intArrayOf(191, 226, 459, 259), flags = listOf("clickable")),
                        node(11, text = "微信号：wxid_cust_lin_88", bounds = intArrayOf(191, 266, 738, 294)),
                        node(12, text = "聊天记录", bounds = intArrayOf(42, 333, 201, 354)),
                        node(13, text = "客户林女士", bounds = intArrayOf(191, 380, 459, 404)),
                    )
                }
            }
        }
        val resTyped = WeChatPrivateChatPreparer(WeChatIsolationController, hostTypedSameText).prepare(targetParams(resumeOnly = true))
        assertFalse(resTyped.ok)
        assertEquals("USER_INPUT_ACTIVE", resTyped.errorCode)
        assertFalse(hostTypedSameText.actions.contains("click:客户林女士"))
    }

    @Test
    fun programmaticSearchTrackerDistinguishesPassiveImeFromHumanClearAndClearsQueryState() {
        val tracker = WeChatProgrammaticSearchTracker()

        // 1. Passive search-open focus on empty/hint search bar is consumed once; prefilled text is NOT swallowed
        tracker.armSearchOpenFocus(nowMs = 1_000L)
        assertTrue(
            tracker.onSearchEvent(
                prepareFlowActive = true,
                primaryVerified = true,
                isTopSearchEditable = true,
                eventWindowId = 103,
                isTextChanged = false,
                currentText = "搜索",
                isShowingHint = true,
                nowMs = 1_050L,
            )
        )
        assertFalse(
            tracker.onSearchEvent(
                prepareFlowActive = true,
                primaryVerified = true,
                isTopSearchEditable = true,
                eventWindowId = 103,
                isTextChanged = false,
                currentText = "",
                isShowingHint = false,
                nowMs = 1_080L,
            )
        )
        tracker.armSearchOpenFocus(nowMs = 2_000L)
        assertFalse(
            tracker.onSearchEvent(
                prepareFlowActive = true,
                primaryVerified = true,
                isTopSearchEditable = true,
                eventWindowId = 103,
                isTextChanged = false,
                currentText = "user_draft",
                isShowingHint = false,
                nowMs = 2_020L,
            )
        )

        // 2. armSetText consumes only the single matching echo and clears query hash immediately;
        //    empty clear or new input within 700ms is NEVER swallowed
        tracker.armSetText(windowId = 103, expectedText = "wxid_cust_lin_88", nowMs = 3_000L)
        assertTrue(tracker.hasRetainedQuery())

        // User clears before echo -> never swallowed
        assertFalse(
            tracker.onSearchEvent(
                prepareFlowActive = true,
                primaryVerified = true,
                isTopSearchEditable = true,
                eventWindowId = 103,
                isTextChanged = true,
                currentText = "",
                isShowingHint = false,
                nowMs = 3_020L,
            )
        )
        // Single programmatic echo matches once -> consumed and hash cleared
        assertTrue(
            tracker.onSearchEvent(
                prepareFlowActive = true,
                primaryVerified = true,
                isTopSearchEditable = true,
                eventWindowId = 103,
                isTextChanged = true,
                currentText = "wxid_cust_lin_88",
                isShowingHint = false,
                nowMs = 3_030L,
            )
        )
        assertFalse(tracker.hasRetainedQuery())

        // Within 700ms after echo: user clear, new text, or re-typing same text -> NEVER swallowed
        assertFalse(
            tracker.onSearchEvent(
                prepareFlowActive = true,
                primaryVerified = true,
                isTopSearchEditable = true,
                eventWindowId = 103,
                isTextChanged = true,
                currentText = "",
                isShowingHint = false,
                nowMs = 3_120L,
            )
        )
        assertFalse(
            tracker.onSearchEvent(
                prepareFlowActive = true,
                primaryVerified = true,
                isTopSearchEditable = true,
                eventWindowId = 103,
                isTextChanged = true,
                currentText = "wxid_cust_lin_88",
                isShowingHint = false,
                nowMs = 3_150L,
            )
        )

        // Non-search editable is never swallowed, and controller finish clears any pending tracker state
        WeChatIsolationController.setPrepareFlowActive(true)
        WeChatIsolationController.programmaticSearchTracker.armSetText(windowId = 103, expectedText = "wxid_cust_lin_88", nowMs = 4_000L)
        assertFalse(
            WeChatIsolationController.programmaticSearchTracker.onSearchEvent(
                prepareFlowActive = true,
                primaryVerified = true,
                isTopSearchEditable = false,
                eventWindowId = 103,
                isTextChanged = true,
                currentText = "wxid_cust_lin_88",
                isShowingHint = false,
                nowMs = 4_010L,
            )
        )
        WeChatIsolationController.finishControlledPrepareSwitch(false)
        assertFalse(WeChatIsolationController.programmaticSearchTracker.hasRetainedQuery())
    }

    @Test
    fun crossWindowSearchAndTileGeometryCasesEnforceAllInputAndSectionGuards() = runBlocking {
        val cases = listOf(
            "still" to true,
            "switch" to true,
            "service" to true,
            "tile" to true,
            "english" to true,
            "popular" to false,
            "wrong" to false,
            "gap" to false,
            "onlyName" to false,
            "draft" to false,
            "ime" to false,
            "changed" to false,
            "clone" to false,
            "typed" to false,
            "rewrite" to false,
            "prior" to false,
            "clear" to false,
            "prefill" to false,
            "earlyclear" to false,
        )
        for ((k, expected) in cases) {
            val tm = seedCustomerThenManagerActive(nowMs = nextBaseMs())
            val host = SafeReturnHost().apply {
                nowMs = tm
                osWindowMatchOverride = true
                searchSectionTitle = when (k) {
                    "popular" -> "最常使用"
                    "english" -> "Contacts"
                    else -> "联系人"
                }
                if (k == "draft") otherChatInputText = "草稿"
                if (k == "ime") imeVisible = true
                if (k == "service") {
                    chatListNodesOverride = chatListNodes() +
                        node(40, text = "支付", bounds = intArrayOf(198, 455, 498, 490)) +
                        node(39, text = "服务", bounds = intArrayOf(198, 360, 498, 398))
                }
                if (k == "tile") {
                    chatInfoNodesOverride = chatInfoNodes("客户林女士") +
                        node(17, desc = "客户林女士头像", cls = "ImageView", bounds = intArrayOf(80, 174, 259, 242))
                }
                onClickHook = { _, _ ->
                    if (k != "still") {
                        when (screen) {
                            Screen.SEARCH -> { activityOverride = ".plugin.fts.ui.FTSMainUI"; windowIdOverride = 103 }
                            Screen.CHAT_TARGET -> { activityOverride = ".ui.chatting.ChattingUI"; windowIdOverride = 104 }
                            Screen.CHAT_INFO_TARGET -> { activityOverride = ".chatroom.ui.SingleChatInfoUI"; windowIdOverride = 105 }
                            Screen.PROFILE_TARGET -> { activityOverride = ".plugin.profile.ui.ContactInfoUI"; windowIdOverride = 106 }
                            else -> Unit
                        }
                    }
                }
                var searchCount = 0
                onCaptureWithIndex = { s, _ ->
                    if (s == Screen.SEARCH) {
                        searchCount++
                        if ((k == "prior" && searchCount == 2) || (k == "prefill" && searchCount == 1)) {
                            searchQuery = "user_draft"
                            WeChatIsolationController.engine.onWeChatInputActivity(nowMs = nowMs, isEditable = true)
                        }
                    }
                    if (s == Screen.SEARCH && searchQuery.isNotEmpty()) {
                        if (k == "changed") windowIdOverride = 200
                        if (k == "clone") osWindowMatchOverride = false
                        if (k == "typed") WeChatIsolationController.engine.onWeChatInputActivity(nowMs = nowMs, isEditable = true)
                        if ((k == "clear" && searchCount >= 4) || (k == "earlyclear" && searchCount >= 3)) {
                            searchQuery = ""
                            WeChatIsolationController.engine.onWeChatInputActivity(nowMs = nowMs, isEditable = true)
                        }
                        if (k == "rewrite") searchQuery = "bad_rewrite"
                        customNodesOverride = buildList {
                            add(node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")))
                            add(node(2, text = searchQuery, cls = "EditText", res = "search_input", bounds = intArrayOf(120, 52, 860, 97), flags = listOf("editable")))
                            add(node(3, text = searchSectionTitle.orEmpty(), bounds = intArrayOf(40, 144, 250, 164)))
                            add(node(10, text = "客户林女士", bounds = intArrayOf(191, 186, 459, 209), flags = listOf("clickable")))
                            if (k == "gap") add(node(41, text = "其他客户", bounds = intArrayOf(191, 211, 413, 215)))
                            if (k != "onlyName") {
                                add(
                                    node(
                                        11,
                                        text = "微信号：" + (if (k == "wrong") "wxid_other999" else "wxid_cust_lin_88"),
                                        bounds = intArrayOf(191, 216, 738, 234),
                                    )
                                )
                            }
                            add(node(12, text = "聊天记录", bounds = intArrayOf(42, 273, 201, 294)))
                            add(node(13, text = "客户林女士", bounds = intArrayOf(191, 320, 459, 344)))
                        }
                    } else {
                        customNodesOverride = null
                    }
                }
            }
            val res = WeChatPrivateChatPreparer(WeChatIsolationController, host).prepare(targetParams(resumeOnly = true))
            val touched = host.actions.any { it == "click:客户林女士" }
            val restored = res.ok &&
                res.contactVerificationId == "cv_srv_lin_1" &&
                WeChatIsolationController.liveEngine.snapshotIdentity().stableContactId == "wxid_cust_lin_88" &&
                WeChatIsolationController.liveEngine.getStatus() == LiveReceptionStatus.ACTIVE
            assertEquals(0, host.performBackCount)
            assertFalse(host.actions.any { it.contains("发送") })
            if (k == "prior" || k == "prefill") {
                assertFalse(host.actions.any { it.startsWith("setText:") })
            }
            assertEquals("touched mismatch for $k", expected, touched)
            assertEquals("restored mismatch for $k", expected, restored)
            assertFalse(WeChatIsolationController.programmaticSearchTracker.hasRetainedQuery())
        }
    }
}
