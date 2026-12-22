package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.AgentSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class WeChatSwitchContinuityTest {
    private val settings = AgentSettings(
        deviceId = "dev_switch_1",
        deviceToken = "tok_secret_switch",
        wechatDualModeSameDevice = true,
        wechatCsCloneSlot = "primary",
        wechatCsBoundName = "受管主客服",
        wechatCsBoundId = "wxid_primary_cs_01",
        wechatCsSubscriptionId = "sub_sw_1",
        wechatCsBindingVersion = 7,
    )

    private val managedProfile = WeChatManagedProfileState(
        active = true,
        syncStatus = ManagedProfileSyncStatus.SYNCED_PENDING_VERIFY,
        deviceId = "dev_switch_1",
        subscriptionId = "sub_sw_1",
        bindingVersion = 7,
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
        WeChatIsolationController.clearManagedProfile(settings = settings)
        WeChatIsolationController.syncSettings(settings)
        WeChatIsolationController.applyManagedProfile(managedProfile, settings)
    }

    @After
    fun tearDown() {
        WeChatIsolationController.setPrepareFlowActive(false)
        WeChatIsolationController.finishControlledPrepareSwitch(false)
        WeChatIsolationController.disableLiveReception("test teardown")
        WeChatIsolationController.clearManagedProfile(settings = settings)
        AgentRuntime.setDevicePaused(false)
        AgentRuntime.clearLogs()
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
    ) = UiNodeSummary(
        id = id,
        cls = cls,
        res = res,
        text = text,
        desc = desc,
        bounds = bounds,
        flags = flags,
        win = win,
    )

    private fun inboundBubble(id: Int, text: String, top: Int, bottom: Int): UiNodeSummary =
        node(id = id, text = text, bounds = intArrayOf(145, top, 580, bottom))

    private fun meTabNodes(wechatId: String = "wxid_primary_cs_01", nickname: String = "受管主客服"): List<UiNodeSummary> = listOf(
        node(1, text = nickname, bounds = intArrayOf(220, 140, 620, 200)),
        node(2, text = "微信号：$wechatId", bounds = intArrayOf(220, 220, 760, 275)),
        node(3, text = "服务", bounds = intArrayOf(120, 420, 900, 500), flags = listOf("clickable")),
        node(4, text = "收藏", bounds = intArrayOf(120, 520, 900, 600), flags = listOf("clickable")),
        node(5, text = "朋友圈", bounds = intArrayOf(120, 620, 900, 700), flags = listOf("clickable")),
        node(6, text = "设置", bounds = intArrayOf(120, 800, 900, 880), flags = listOf("clickable")),
    )

    private fun chatNodes(title: String, bodyNodes: List<UiNodeSummary>): List<UiNodeSummary> = buildList {
        add(node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")))
        add(node(2, text = title, bounds = intArrayOf(180, 55, 620, 125)))
        add(node(3, desc = "聊天信息", cls = "ImageButton", bounds = intArrayOf(890, 50, 975, 125), flags = listOf("clickable")))
        addAll(bodyNodes)
        add(node(90, text = "", cls = "EditText", bounds = intArrayOf(140, 890, 760, 960), flags = listOf("editable")))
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

    private fun searchScreenNodes(query: String, results: List<UiNodeSummary>): List<UiNodeSummary> = buildList {
        add(node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")))
        add(node(2, text = query, cls = "EditText", res = "search_input", bounds = intArrayOf(120, 55, 860, 130), flags = listOf("editable")))
        if (results.isNotEmpty()) {
            add(node(3, text = "联系人", bounds = intArrayOf(40, 160, 260, 205)))
            addAll(results)
        }
    }

    private fun profileNodes(displayTitle: String, wechatId: String): List<UiNodeSummary> = listOf(
        node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")),
        node(2, text = displayTitle, bounds = intArrayOf(240, 170, 680, 240)),
        node(3, text = "微信号：$wechatId", bounds = intArrayOf(240, 320, 760, 380)),
        node(4, text = "发消息", cls = "Button", bounds = intArrayOf(120, 640, 880, 720), flags = listOf("clickable")),
    )

    private fun chatInfoNodes(contactTitle: String): List<UiNodeSummary> = listOf(
        node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")),
        node(2, text = "聊天信息", bounds = intArrayOf(180, 55, 450, 125)),
        node(3, text = contactTitle, bounds = intArrayOf(80, 240, 260, 340), flags = listOf("clickable")),
    )

    private fun obsInput(
        nodes: List<UiNodeSummary>,
        nowMs: Long = 100_000L,
        pkg: String = WECHAT_PACKAGE,
        windowTitle: String = "微信",
        windowId: Int = 101,
        visibleWindows: List<VisibleWindowMeta>? = null,
    ) = WindowObservationInput(
        pkg = pkg,
        activity = if (pkg == WECHAT_PACKAGE) ".ui.LauncherUI" else ".Launcher",
        windowTitle = windowTitle,
        windowId = windowId,
        nodeCount = nodes.size,
        imeVisible = false,
        hasFocusedEditable = false,
        nodes = nodes,
        nowMs = nowMs,
        visibleWindows = visibleWindows ?: listOf(
            VisibleWindowMeta(
                pkg = pkg,
                windowTitle = windowTitle,
                windowId = windowId,
                isFocused = true,
                isActive = true,
                rootReadable = true,
            )
        ),
    )

    private data class TargetSpec(
        val stableId: String,
        val displayName: String,
        val role: ContactVerificationRole,
        var bodyNodes: List<UiNodeSummary>,
        var profileWechatIdOverride: String? = null,
    )

    private enum class ScreenMode {
        CHAT,
        CHAT_LIST,
        SEARCH,
        CHAT_INFO,
        PROFILE,
    }

    private inner class MultiTargetPrepareHost(
        private val targets: Map<String, TargetSpec>,
        initialTargetId: String,
    ) : PrepareHostBridge {
        var currentTargetId: String = initialTargetId
        var screen: ScreenMode = ScreenMode.CHAT
        var searchQuery: String = ""
        var matchedTargetId: String? = null
        var nowMs: Long = 200_000L
        var a11yConnected: Boolean = true
        var deviceUnlocked: Boolean = true
        var devicePaused: Boolean = false
        var wsRegistered: Boolean = true
        var pendingUpload: Boolean = false
        var verifySeq: Int = 10
        var deviceIdOverride: String = "dev_switch_1"
        var onStepCapture: ((ScreenMode) -> Unit)? = null
        var onBeforeSwitchOut: (() -> Unit)? = null
        val actions = mutableListOf<String>()
        val issuedReceipts = mutableListOf<String>()
        val startedTokens = mutableListOf<Long>()
        var stoppedLiveCount = 0

        override fun isA11yConnected(): Boolean = a11yConnected
        override fun isDeviceUnlocked(): Boolean = deviceUnlocked
        override fun isDevicePaused(): Boolean = devicePaused || AgentRuntime.devicePaused.value
        override fun isWsRegistered(): Boolean = wsRegistered
        override fun currentDeviceId(): String = deviceIdOverride
        override fun isPendingUploadActive(): Boolean =
            pendingUpload || WeChatIsolationController.liveEngine.getPendingCount() > 0

        override fun captureWeChatObservation(): Pair<WindowObservationInput, GuardDecision>? {
            onStepCapture?.invoke(screen)
            nowMs += 40L
            val cur = targets.getValue(currentTargetId)
            val nodes = when (screen) {
                ScreenMode.CHAT -> chatNodes(cur.displayName, cur.bodyNodes)
                ScreenMode.CHAT_LIST -> chatListNodes()
                ScreenMode.SEARCH -> {
                    val found = targets.values.firstOrNull { it.stableId == searchQuery }
                    searchScreenNodes(
                        query = searchQuery,
                        results = if (found != null) {
                            listOf(
                                node(10, text = found.displayName, bounds = intArrayOf(150, 240, 560, 295), flags = listOf("clickable")),
                                node(11, text = "微信号：${found.stableId}", bounds = intArrayOf(150, 300, 640, 345)),
                            )
                        } else {
                            emptyList()
                        },
                    )
                }
                ScreenMode.CHAT_INFO -> chatInfoNodes(cur.displayName)
                ScreenMode.PROFILE -> profileNodes(
                    displayTitle = cur.displayName,
                    wechatId = cur.profileWechatIdOverride ?: cur.stableId,
                )
            }
            val input = obsInput(nodes = nodes, nowMs = nowMs)
            val decision = WeChatIsolationController.engine.onWindowObservation(input)
            WeChatIsolationController.updateRuntimeVerification(decision)
            return input to decision
        }

        override suspend fun clickNode(summary: UiNodeSummary): Boolean {
            actions.add("click:${summary.text.ifBlank { summary.desc }}")
            when (screen) {
                ScreenMode.CHAT -> {
                    if (summary.desc == "返回") {
                        screen = ScreenMode.CHAT_LIST
                    } else if (summary.desc == "聊天信息") {
                        screen = ScreenMode.CHAT_INFO
                    }
                }
                ScreenMode.CHAT_LIST -> {
                    if (summary.desc == "搜索" || summary.res == "search_btn") {
                        searchQuery = ""
                        screen = ScreenMode.SEARCH
                    }
                }
                ScreenMode.SEARCH -> {
                    val found = targets.values.firstOrNull { it.displayName == summary.text }
                    if (found != null) {
                        matchedTargetId = found.stableId
                        currentTargetId = found.stableId
                        screen = ScreenMode.CHAT
                    }
                }
                ScreenMode.CHAT_INFO -> {
                    val cur = targets.getValue(currentTargetId)
                    if (summary.text == cur.displayName) {
                        screen = ScreenMode.PROFILE
                    }
                }
                ScreenMode.PROFILE -> {
                    if (summary.text == "发消息") {
                        screen = ScreenMode.CHAT
                    }
                }
            }
            return true
        }

        override suspend fun setNodeText(summary: UiNodeSummary, text: String): Boolean {
            if (screen == ScreenMode.SEARCH) {
                searchQuery = text
                return true
            }
            return false
        }

        override suspend fun performBack(): Boolean {
            when (screen) {
                ScreenMode.CHAT -> screen = ScreenMode.CHAT_LIST
                ScreenMode.CHAT_INFO -> screen = ScreenMode.CHAT
                ScreenMode.PROFILE -> screen = ScreenMode.CHAT
                else -> Unit
            }
            return true
        }

        override suspend fun waitSettled(minMs: Long, quietMs: Long, maxMs: Long) {
            nowMs += minMs
        }

        override suspend fun pushContactVerifiedWithAck(payload: JSONObject, timeoutMs: Long): JSONObject {
            val id = "cv_srv_${++verifySeq}"
            issuedReceipts.add(id)
            return JSONObject()
                .put("ok", true)
                .put("accepted", true)
                .put("contact_verification_id", id)
                .put("subscription_id", "sub_sw_1")
                .put("binding_version", 7)
        }

        override fun prepareControlledSwitchOut(
            expectedLiveIdentity: WeChatLiveReceptionEngine.LiveReceptionIdentity,
            req: PreparePrivateChatRequest,
            nowMs: Long,
            reasonZh: String,
            windowInput: WindowObservationInput?,
        ): WeChatIsolationController.ControlledSwitchOutOutcome {
            onBeforeSwitchOut?.invoke()
            return WeChatIsolationController.prepareControlledSwitchOut(
                expectedLiveIdentity = expectedLiveIdentity,
                expectedPrimaryWechatId = req.verifiedWechatId,
                expectedSubscriptionId = req.subscriptionId,
                expectedBindingVersion = req.bindingVersion,
                deviceId = currentDeviceId(),
                nowMs = nowMs,
                reasonZh = reasonZh,
                isExternalUploadInFlight = { pendingUpload },
                stopLiveLoop = { stoppedLiveCount++ },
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
        }

        override fun enableLiveReceptionAfterPrepare(
            windowInput: WindowObservationInput,
            decision: GuardDecision,
            resumeOnly: Boolean,
        ): LiveReceptionStepResult {
            return WeChatIsolationController.enableLiveReception(
                windowInput = windowInput,
                guardDecision = decision,
                wsOnline = wsRegistered,
                screenUnlocked = deviceUnlocked,
                resumeOnly = resumeOnly,
            )
        }

        override fun onLiveSessionStarted(sessionToken: Long) {
            startedTokens.add(sessionToken)
        }
    }

    private fun prepareParams(spec: TargetSpec, roleOverride: String? = null): JSONObject = JSONObject().apply {
        put("subscription_id", "sub_sw_1")
        put("binding_version", 7)
        put("verified_wechat_id", "wxid_primary_cs_01")
        put("stable_contact_id", spec.stableId)
        put("display_name", spec.displayName)
        put("role", roleOverride ?: spec.role.liveWire())
    }

    private fun seedInitialLive(spec: TargetSpec, receiptId: String, nowMs: Long = 100_000L) {
        val meInput = obsInput(meTabNodes(), nowMs = nowMs)
        val meDec = WeChatIsolationController.engine.onWindowObservation(meInput)
        assertTrue(meDec.allowed)
        WeChatIsolationController.updateRuntimeVerification(meDec)

        val chatIn = obsInput(chatNodes(spec.displayName, spec.bodyNodes), nowMs = nowMs + 100L)
        val profIn = obsInput(profileNodes(spec.displayName, spec.stableId), nowMs = nowMs + 200L)
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = spec.role,
            targetDisplayName = spec.displayName,
            nowMs = nowMs + 80L,
            expectedStableContactId = spec.stableId,
        )
        WeChatIsolationController.stepContactVerificationForPrepare(chatIn)
        val verified = WeChatIsolationController.stepContactVerificationForPrepare(profIn)
        assertTrue(verified.ok)
        val eval = WeChatIsolationController.confirmContactVerificationFromServer(
            localVerificationId = verified.session!!.verificationId,
            ack = JSONObject()
                .put("ok", true)
                .put("accepted", true)
                .put("contact_verification_id", receiptId)
                .put("subscription_id", "sub_sw_1")
                .put("binding_version", 7),
            error = null,
            nowMs = nowMs + 250L,
        )
        assertTrue(eval.ok)

        val enterIn = obsInput(chatNodes(spec.displayName, spec.bodyNodes), nowMs = nowMs + 300L)
        val enterDec = WeChatIsolationController.engine.onWindowObservation(enterIn)
        val liveRes = WeChatIsolationController.enableLiveReception(
            windowInput = enterIn,
            guardDecision = enterDec,
            wsOnline = true,
            screenUnlocked = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, liveRes.status)
        assertEquals(0, liveRes.newlyQueuedCount)
    }

    private fun observeActiveStep(spec: TargetSpec, nowMs: Long): LiveReceptionStepResult {
        val input = obsInput(chatNodes(spec.displayName, spec.bodyNodes), nowMs = nowMs)
        val dec = WeChatIsolationController.engine.onWindowObservation(input)
        WeChatIsolationController.onWeChatWindowEvaluated(
            windowInput = input,
            decision = dec,
            wsOnline = true,
            screenUnlocked = true,
        )
        return WeChatIsolationController.liveEngine.snapshotState()
    }

    private suspend fun flushAndVerify(
        coordinator: LiveReceptionFlushCoordinator,
        deliveredPayloads: List<JSONObject>,
    ) {
        val token = WeChatIsolationController.liveEngine.currentSessionToken()
        assertTrue(token > 0L)
        coordinator.flushSession(token)
        assertEquals(0, WeChatIsolationController.liveEngine.getPendingCount())
        assertTrue(deliveredPayloads.isNotEmpty())
    }

    @Test
    fun customerToManagerToCustomerEnqueuesAwayMessagesInOrderWithNewReceiptAndNeverReplays() = runBlocking {
        val custA = TargetSpec(
            stableId = "wxid_cust_a_01",
            displayName = "客户甲",
            role = ContactVerificationRole.CUSTOMER,
            bodyNodes = listOf(inboundBubble(10, "你好", 220, 280)),
        )
        val mgrM = TargetSpec(
            stableId = "wxid_mgr_m_01",
            displayName = "张经理",
            role = ContactVerificationRole.MANAGER,
            bodyNodes = listOf(inboundBubble(10, "历史经理消息", 220, 280)),
        )
        seedInitialLive(custA, "cv_cust_init")

        val delivered = CopyOnWriteArrayList<JSONObject>()
        val coordinator = LiveReceptionFlushCoordinator(
            liveEngine = WeChatIsolationController.liveEngine,
            isWsOnline = { true },
            pushLiveEvent = { msg ->
                delivered.add(msg.toWirePayload())
                JSONObject().put("ok", true).put("accepted", true)
            },
            onStateSnapshot = {},
            onSessionInvalidatedByServer = {},
            onConnectionDropped = {},
            retryDelayMs = 0L,
        )

        custA.bodyNodes = custA.bodyNodes + listOf(inboundBubble(11, "问题1", 310, 370))
        observeActiveStep(custA, 110_000L)
        flushAndVerify(coordinator, delivered)
        assertEquals(listOf("问题1"), delivered.map { it.getString("content_text") })
        delivered.clear()

        val host = MultiTargetPrepareHost(
            targets = mapOf(custA.stableId to custA, mgrM.stableId to mgrM),
            initialTargetId = custA.stableId,
        )
        val preparer = WeChatPrivateChatPreparer(WeChatIsolationController, host)

        val toMgr = preparer.prepare(prepareParams(mgrM))
        assertTrue(toMgr.ok)
        assertEquals(0, WeChatIsolationController.liveEngine.getPendingCount())

        mgrM.bodyNodes = mgrM.bodyNodes + listOf(inboundBubble(11, "先报199套餐", 310, 370))
        host.nowMs += 100L
        observeActiveStep(mgrM, host.nowMs)
        flushAndVerify(coordinator, delivered)
        assertEquals(listOf("先报199套餐"), delivered.map { it.getString("content_text") })
        assertEquals("operator", delivered.single().getString("role"))
        delivered.clear()

        custA.bodyNodes = listOf(
            inboundBubble(10, "你好", 160, 220),
            inboundBubble(11, "问题1", 250, 310),
            inboundBubble(12, "离开期间问题2", 340, 400),
            inboundBubble(13, "离开期间问题3", 430, 490),
        )
        val backToCust = preparer.prepare(prepareParams(custA))
        assertTrue(backToCust.ok)
        assertNotEquals("cv_cust_init", backToCust.contactVerificationId)

        val pendingBeforeFlush = WeChatIsolationController.liveEngine.peekAllPending()
        assertEquals(listOf("离开期间问题2", "离开期间问题3"), pendingBeforeFlush.map { it.contentText })
        flushAndVerify(coordinator, delivered)
        assertEquals(listOf("离开期间问题2", "离开期间问题3"), delivered.map { it.getString("content_text") })
        assertTrue(delivered.all { it.getString("role") == "customer" })
        assertTrue(delivered.all { it.getString("contact_verification_id") == backToCust.contactVerificationId })
        assertTrue(delivered.all { it.getString("source_proof") == SOURCE_PROOF_A11Y_LIVE_CHAT })
        assertNotEquals(delivered[0].getString("source_msg_id"), delivered[1].getString("source_msg_id"))
        assertNotEquals(delivered[0].getString("dedupe_key"), delivered[1].getString("dedupe_key"))

        val logs = AgentRuntime.logs.value.joinToString("\n") { it.message }
        assertFalse(logs.contains("离开期间问题2"))
        assertFalse(logs.contains("wxid_cust_a_01"))
        assertFalse(logs.contains("客户甲"))
    }

    @Test
    fun managerToCustomerToManagerEnqueuesAwayManagerInstructionsInOrderWithNewReceipt() = runBlocking {
        val mgrM = TargetSpec(
            stableId = "wxid_mgr_m_02",
            displayName = "李经理",
            role = ContactVerificationRole.MANAGER,
            bodyNodes = listOf(inboundBubble(10, "值班开始", 220, 280)),
        )
        val custB = TargetSpec(
            stableId = "wxid_cust_b_02",
            displayName = "客户乙",
            role = ContactVerificationRole.CUSTOMER,
            bodyNodes = listOf(inboundBubble(10, "老客户问候", 220, 280)),
        )
        seedInitialLive(mgrM, "cv_mgr_init")

        val delivered = CopyOnWriteArrayList<JSONObject>()
        val coordinator = LiveReceptionFlushCoordinator(
            liveEngine = WeChatIsolationController.liveEngine,
            isWsOnline = { true },
            pushLiveEvent = { msg ->
                delivered.add(msg.toWirePayload())
                JSONObject().put("ok", true).put("accepted", true)
            },
            onStateSnapshot = {},
            onSessionInvalidatedByServer = {},
            onConnectionDropped = {},
            retryDelayMs = 0L,
        )

        mgrM.bodyNodes = mgrM.bodyNodes + listOf(inboundBubble(11, "指令1", 310, 370))
        observeActiveStep(mgrM, 110_000L)
        flushAndVerify(coordinator, delivered)
        delivered.clear()

        val host = MultiTargetPrepareHost(
            targets = mapOf(mgrM.stableId to mgrM, custB.stableId to custB),
            initialTargetId = mgrM.stableId,
        )
        val preparer = WeChatPrivateChatPreparer(WeChatIsolationController, host)

        assertTrue(preparer.prepare(prepareParams(custB)).ok)
        assertEquals(0, WeChatIsolationController.liveEngine.getPendingCount())

        mgrM.bodyNodes = listOf(
            inboundBubble(10, "值班开始", 160, 220),
            inboundBubble(11, "指令1", 250, 310),
            inboundBubble(12, "改报169元", 340, 400),
            inboundBubble(13, "加赠运费险", 430, 490),
        )
        val backToMgr = preparer.prepare(prepareParams(mgrM))
        assertTrue(backToMgr.ok)
        assertNotEquals("cv_mgr_init", backToMgr.contactVerificationId)

        flushAndVerify(coordinator, delivered)
        assertEquals(listOf("改报169元", "加赠运费险"), delivered.map { it.getString("content_text") })
        assertTrue(delivered.all { it.getString("role") == "operator" })
        assertTrue(delivered.all { it.getString("contact_verification_id") == backToMgr.contactVerificationId })
    }

    @Test
    fun alreadyReceivedMessagesDoNotReplayAndDuplicateTextHandlesUniqueVsAmbiguous() = runBlocking {
        val custA = TargetSpec(
            stableId = "wxid_cust_dup_01",
            displayName = "客户丙",
            role = ContactVerificationRole.CUSTOMER,
            bodyNodes = listOf(
                inboundBubble(10, "你好", 220, 280),
                inboundBubble(11, "好的", 310, 370),
            ),
        )
        val mgrM = TargetSpec(
            stableId = "wxid_mgr_dup_01",
            displayName = "王经理",
            role = ContactVerificationRole.MANAGER,
            bodyNodes = listOf(inboundBubble(10, "收到", 220, 280)),
        )
        seedInitialLive(custA, "cv_dup_init")

        val host = MultiTargetPrepareHost(
            targets = mapOf(custA.stableId to custA, mgrM.stableId to mgrM),
            initialTargetId = custA.stableId,
        )
        val preparer = WeChatPrivateChatPreparer(WeChatIsolationController, host)

        assertTrue(preparer.prepare(prepareParams(mgrM)).ok)
        val backNoNew = preparer.prepare(prepareParams(custA))
        assertTrue(backNoNew.ok)
        assertEquals(0, WeChatIsolationController.liveEngine.getPendingCount())

        assertTrue(preparer.prepare(prepareParams(mgrM)).ok)
        custA.bodyNodes = listOf(
            inboundBubble(10, "你好", 220, 280),
            inboundBubble(11, "好的", 310, 370),
            inboundBubble(12, "好的", 400, 460),
            inboundBubble(13, "好的", 490, 550),
        )
        val backStationaryDups = preparer.prepare(prepareParams(custA))
        assertTrue(backStationaryDups.ok)
        val dupQueued = WeChatIsolationController.liveEngine.peekAllPending()
        assertEquals(listOf("好的", "好的"), dupQueued.map { it.contentText })
        assertNotEquals(dupQueued[0].sourceMsgId, dupQueued[1].sourceMsgId)
        assertNotEquals(dupQueued[0].dedupeKey, dupQueued[1].dedupeKey)
        assertTrue(dupQueued.all { it.contactVerificationId == backStationaryDups.contactVerificationId })

        val coordinator = LiveReceptionFlushCoordinator(
            liveEngine = WeChatIsolationController.liveEngine,
            isWsOnline = { true },
            pushLiveEvent = { JSONObject().put("ok", true).put("accepted", true) },
            onStateSnapshot = {},
            onSessionInvalidatedByServer = {},
            onConnectionDropped = {},
            retryDelayMs = 0L,
        )
        coordinator.flushSession(WeChatIsolationController.liveEngine.currentSessionToken())
        assertEquals(0, WeChatIsolationController.liveEngine.getPendingCount())

        custA.bodyNodes = listOf(
            inboundBubble(10, "好的", 220, 280),
            inboundBubble(11, "好的", 310, 370),
        )
        WeChatIsolationController.disableLiveReception("reset for ambiguous tail test")
        seedInitialLive(custA, "cv_ambig_init", nowMs = host.nowMs + 100L)
        host.nowMs += 500L
        assertTrue(preparer.prepare(prepareParams(mgrM)).ok)

        custA.bodyNodes = listOf(
            inboundBubble(10, "好的", 150, 210),
            inboundBubble(11, "好的", 240, 300),
            inboundBubble(12, "好的", 330, 390),
        )
        val backAmbiguous = preparer.prepare(prepareParams(custA))
        assertFalse(backAmbiguous.ok)
        assertEquals("LIVE_ANCHOR_LOST", backAmbiguous.errorCode)
        assertEquals(0, WeChatIsolationController.liveEngine.getPendingCount())
        assertEquals(LiveReceptionStatus.PAUSED, AgentRuntime.wechatLiveStatus.value)
        assertTrue(AgentRuntime.wechatLiveStatusText.value.contains("核对"))
        assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(host.nowMs + 10L))
    }

    @Test
    fun wrongAccountRoleChangeAndInsufficientEvidenceNeverGuessOrReplay() = runBlocking {
        val custA = TargetSpec(
            stableId = "wxid_cust_w_01",
            displayName = "客户丁",
            role = ContactVerificationRole.CUSTOMER,
            bodyNodes = listOf(
                inboundBubble(10, "消息1", 220, 280),
                inboundBubble(11, "消息2", 310, 370),
            ),
        )
        val mgrM = TargetSpec(
            stableId = "wxid_mgr_w_01",
            displayName = "周经理",
            role = ContactVerificationRole.MANAGER,
            bodyNodes = listOf(inboundBubble(10, "经理1", 220, 280)),
        )
        seedInitialLive(custA, "cv_wrong_init")

        val host = MultiTargetPrepareHost(
            targets = mapOf(custA.stableId to custA, mgrM.stableId to mgrM),
            initialTargetId = custA.stableId,
        )
        val preparer = WeChatPrivateChatPreparer(WeChatIsolationController, host)

        assertTrue(preparer.prepare(prepareParams(mgrM)).ok)
        val roleChanged = preparer.prepare(prepareParams(custA, roleOverride = "operator"))
        assertTrue(roleChanged.ok)
        assertEquals(0, WeChatIsolationController.liveEngine.getPendingCount())

        WeChatIsolationController.disableLiveReception("reset")
        seedInitialLive(custA, "cv_wrong_2", nowMs = host.nowMs + 100L)
        host.nowMs += 500L
        assertTrue(preparer.prepare(prepareParams(mgrM)).ok)
        custA.profileWechatIdOverride = "wxid_imposter_99"
        val wrongAccount = preparer.prepare(prepareParams(custA))
        assertFalse(wrongAccount.ok)
        assertEquals("CONTACT_WECHAT_ID_MISMATCH", wrongAccount.errorCode)
        assertFalse(
            WeChatIsolationController.liveEngine.hasSwitchCheckpointForTest(
                subscriptionId = "sub_sw_1",
                bindingVersion = 7,
                primaryWechatId = "wxid_primary_cs_01",
                stableContactId = custA.stableId,
                roleWire = "customer",
            )
        )
        custA.profileWechatIdOverride = null

        WeChatIsolationController.disableLiveReception("reset")
        host.currentTargetId = custA.stableId
        host.screen = ScreenMode.CHAT
        seedInitialLive(custA, "cv_lost_init", nowMs = host.nowMs + 100L)
        host.nowMs += 500L
        assertTrue(preparer.prepare(prepareParams(mgrM)).ok)
        custA.bodyNodes = listOf(
            inboundBubble(12, "新消息10", 220, 280),
            inboundBubble(13, "新消息11", 310, 370),
        )
        val lostAnchor = preparer.prepare(prepareParams(custA))
        assertFalse(lostAnchor.ok)
        assertEquals("LIVE_ANCHOR_LOST", lostAnchor.errorCode)
        assertEquals(0, WeChatIsolationController.liveEngine.getPendingCount())
        assertTrue(AgentRuntime.wechatLiveStatusText.value.contains("核对"))
    }

    @Test
    fun invalidationTriggersClearTemporaryCheckpointAndPreventRestore() = runBlocking {
        val custA = TargetSpec(
            stableId = "wxid_cust_inv_01",
            displayName = "客户戊",
            role = ContactVerificationRole.CUSTOMER,
            bodyNodes = listOf(inboundBubble(10, "原消息", 220, 280)),
        )
        val mgrM = TargetSpec(
            stableId = "wxid_mgr_inv_01",
            displayName = "赵经理",
            role = ContactVerificationRole.MANAGER,
            bodyNodes = listOf(inboundBubble(10, "经理消息", 220, 280)),
        )

        suspend fun setupSwitchedOutToManager(host: MultiTargetPrepareHost): WeChatPrivateChatPreparer {
            WeChatIsolationController.disableLiveReception("reset")
            WeChatIsolationController.applyManagedProfile(managedProfile, settings)
            seedInitialLive(custA, "cv_inv_a", nowMs = host.nowMs + 100L)
            host.nowMs += 500L
            host.currentTargetId = custA.stableId
            host.screen = ScreenMode.CHAT
            val preparer = WeChatPrivateChatPreparer(WeChatIsolationController, host)
            assertTrue(preparer.prepare(prepareParams(mgrM)).ok)
            assertTrue(
                WeChatIsolationController.liveEngine.hasSwitchCheckpointForTest(
                    subscriptionId = "sub_sw_1",
                    bindingVersion = 7,
                    primaryWechatId = "wxid_primary_cs_01",
                    stableContactId = custA.stableId,
                    roleWire = "customer",
                )
            )
            return preparer
        }

        fun assertCheckpointCleared() {
            assertFalse(
                WeChatIsolationController.liveEngine.hasSwitchCheckpointForTest(
                    subscriptionId = "sub_sw_1",
                    bindingVersion = 7,
                    primaryWechatId = "wxid_primary_cs_01",
                    stableContactId = custA.stableId,
                    roleWire = "customer",
                )
            )
        }

        val host = MultiTargetPrepareHost(
            targets = mapOf(custA.stableId to custA, mgrM.stableId to mgrM),
            initialTargetId = custA.stableId,
        )

        setupSwitchedOutToManager(host)
        val leftInput = obsInput(emptyList(), nowMs = host.nowMs + 10L, pkg = "com.android.launcher", windowTitle = "Launcher")
        val leftDec = WeChatIsolationController.engine.onWindowObservation(leftInput)
        WeChatIsolationController.onWeChatWindowEvaluated(leftInput, leftDec, wsOnline = true, screenUnlocked = true)
        assertCheckpointCleared()

        setupSwitchedOutToManager(host)
        WeChatIsolationController.onScreenLockedOrOff()
        assertCheckpointCleared()

        setupSwitchedOutToManager(host)
        WeChatIsolationController.disableLiveReception("用户停止接待")
        assertCheckpointCleared()

        setupSwitchedOutToManager(host)
        WeChatIsolationController.onAccessibilityAuthorizationLost()
        assertCheckpointCleared()

        setupSwitchedOutToManager(host)
        WeChatIsolationController.applyManagedProfile(managedProfile.copy(bindingVersion = 8), settings)
        assertCheckpointCleared()

        setupSwitchedOutToManager(host)
        WeChatIsolationController.onConnectionStateChanged(false)
        assertCheckpointCleared()
        WeChatIsolationController.onConnectionStateChanged(true)
        assertCheckpointCleared()

        setupSwitchedOutToManager(host)
        AgentRuntime.setDevicePaused(true)
        assertCheckpointCleared()
        AgentRuntime.setDevicePaused(false)

        val preparer = setupSwitchedOutToManager(host)
        host.pendingUpload = true
        val pendingBlocked = preparer.prepare(prepareParams(custA))
        assertFalse(pendingBlocked.ok)
        assertEquals("PENDING_LIVE_UPLOAD", pendingBlocked.errorCode)
        host.pendingUpload = false

        WeChatIsolationController.onConnectionStateChanged(false)
        assertCheckpointCleared()
        WeChatIsolationController.onConnectionStateChanged(true)
        custA.bodyNodes = listOf(
            inboundBubble(10, "原消息", 220, 280),
            inboundBubble(11, "断线后消息", 310, 370),
        )
        val backAfterDisconnect = preparer.prepare(prepareParams(custA))
        assertTrue(backAfterDisconnect.ok)
        assertEquals(0, WeChatIsolationController.liveEngine.getPendingCount())

        setupSwitchedOutToManager(host)
        val versionMismatch = preparer.prepare(prepareParams(custA).put("binding_version", 99))
        assertFalse(versionMismatch.ok)
        assertEquals("BINDING_VERSION_MISMATCH", versionMismatch.errorCode)
    }

    @Test
    fun strictResumeOnlyRequiresValidContinuityNeverLeavesOnRejectAndNeverFallsBackToFreshBaseline() = runBlocking {
        val custA = TargetSpec(
            stableId = "wxid_cust_f_01",
            displayName = "客户己",
            role = ContactVerificationRole.CUSTOMER,
            bodyNodes = listOf(
                inboundBubble(10, "你好", 220, 280),
                inboundBubble(11, "问价格", 310, 370),
            ),
        )
        val mgrM = TargetSpec(
            stableId = "wxid_mgr_f_01",
            displayName = "孙经理",
            role = ContactVerificationRole.MANAGER,
            bodyNodes = listOf(inboundBubble(10, "在线接待", 220, 280)),
        )
        val unknownB = TargetSpec(
            stableId = "wxid_cust_unknown_02",
            displayName = "陌生人",
            role = ContactVerificationRole.CUSTOMER,
            bodyNodes = listOf(inboundBubble(10, "新客", 220, 280)),
        )
        seedInitialLive(custA, "cv_follow_init")

        val host = MultiTargetPrepareHost(
            targets = mapOf(
                custA.stableId to custA,
                mgrM.stableId to mgrM,
                unknownB.stableId to unknownB,
            ),
            initialTargetId = custA.stableId,
        )
        val preparer = WeChatPrivateChatPreparer(WeChatIsolationController, host)

        val reuseSame = preparer.prepare(prepareParams(custA).put("resume_only", true))
        assertTrue(reuseSame.ok)
        assertEquals("cv_follow_init", reuseSame.contactVerificationId)
        assertTrue(host.actions.isEmpty())

        assertTrue(preparer.prepare(prepareParams(mgrM).put("resume_only", false)).ok)
        host.actions.clear()

        val unknownFollow = preparer.prepare(prepareParams(unknownB).put("resume_only", true))
        assertFalse(unknownFollow.ok)
        assertEquals("FOLLOW_CHECKPOINT_MISSING", unknownFollow.errorCode)
        assertTrue(host.actions.isEmpty())
        assertEquals(ScreenMode.CHAT, host.screen)
        assertEquals(mgrM.stableId, host.currentTargetId)
        assertEquals(LiveReceptionStatus.ACTIVE, WeChatIsolationController.liveEngine.getStatus())

        val wrongRole = preparer.prepare(prepareParams(custA, roleOverride = "operator").put("resume_only", true))
        assertFalse(wrongRole.ok)
        assertEquals("FOLLOW_CHECKPOINT_MISSING", wrongRole.errorCode)
        assertTrue(host.actions.isEmpty())
        assertEquals(mgrM.stableId, host.currentTargetId)
        assertEquals(LiveReceptionStatus.ACTIVE, WeChatIsolationController.liveEngine.getStatus())

        val wrongName = preparer.prepare(prepareParams(custA).put("display_name", "错昵称").put("resume_only", true))
        assertFalse(wrongName.ok)
        assertEquals("FOLLOW_TARGET_MISMATCH", wrongName.errorCode)
        assertTrue(host.actions.isEmpty())
        assertEquals(mgrM.stableId, host.currentTargetId)
        assertEquals(LiveReceptionStatus.ACTIVE, WeChatIsolationController.liveEngine.getStatus())

        host.deviceIdOverride = "dev_other_9"
        val wrongDev = preparer.prepare(prepareParams(custA).put("resume_only", true))
        assertFalse(wrongDev.ok)
        assertEquals("MANAGED_PROFILE_REQUIRED", wrongDev.errorCode)
        assertTrue(host.actions.isEmpty())
        host.deviceIdOverride = "dev_switch_1"

        val missingStableId = preparer.prepare(prepareParams(custA).put("stable_contact_id", "客户己").put("resume_only", true))
        assertFalse(missingStableId.ok)
        assertEquals("INVALID_STABLE_CONTACT_ID", missingStableId.errorCode)
        assertTrue(host.actions.isEmpty())

        custA.bodyNodes = listOf(
            inboundBubble(10, "你好", 160, 220),
            inboundBubble(11, "问价格", 250, 310),
            inboundBubble(12, "跟进消息", 340, 400),
        )
        val validFollow = preparer.prepare(prepareParams(custA).put("resume_only", true))
        assertTrue(validFollow.ok)
        assertNotEquals("cv_follow_init", validFollow.contactVerificationId)
        assertEquals(custA.stableId, host.currentTargetId)
        assertEquals(LiveReceptionStatus.ACTIVE, WeChatIsolationController.liveEngine.getStatus())
        assertEquals(listOf("跟进消息"), WeChatIsolationController.liveEngine.peekAllPending().map { it.contentText })

        val coordinator = LiveReceptionFlushCoordinator(
            liveEngine = WeChatIsolationController.liveEngine,
            isWsOnline = { true },
            pushLiveEvent = { JSONObject().put("ok", true).put("accepted", true) },
            onStateSnapshot = {},
            onSessionInvalidatedByServer = {},
            onConnectionDropped = {},
            retryDelayMs = 0L,
        )
        coordinator.flushSession(WeChatIsolationController.liveEngine.currentSessionToken())
        assertEquals(0, WeChatIsolationController.liveEngine.getPendingCount())

        repeat(10) {
            host.nowMs += 60_000L
            assertEquals(LiveReceptionStatus.ACTIVE, observeActiveStep(custA, host.nowMs).status)
        }
        repeat(4) {
            host.nowMs += 60_000L
            assertEquals(LiveReceptionStatus.ACTIVE, observeActiveStep(custA, host.nowMs).status)
        }
        host.nowMs += 10_000L
        assertTrue(preparer.prepare(prepareParams(custA).put("resume_only", true)).ok)
        repeat(14) {
            host.nowMs += 60_000L
            assertEquals(LiveReceptionStatus.ACTIVE, observeActiveStep(custA, host.nowMs).status)
        }
        host.nowMs += 10_000L
        assertTrue(preparer.prepare(prepareParams(custA).put("resume_only", true)).ok)
        repeat(3) {
            host.nowMs += 60_000L
            assertEquals(LiveReceptionStatus.ACTIVE, observeActiveStep(custA, host.nowMs).status)
        }
        host.actions.clear()

        val expiredFollow = preparer.prepare(prepareParams(mgrM).put("resume_only", true))
        assertFalse(expiredFollow.ok)
        assertEquals("FOLLOW_CHECKPOINT_EXPIRED", expiredFollow.errorCode)
        assertTrue(host.actions.none { it == "click:孙经理" })
        assertEquals(custA.stableId, host.currentTargetId)
        assertEquals(LiveReceptionStatus.ACTIVE, WeChatIsolationController.liveEngine.getStatus())
    }

    @Test
    fun midFlightCheckpointLossOrEmergencyStopNeverSkipsContinuityUnderResumeOnly() = runBlocking {
        val custA = TargetSpec(
            stableId = "wxid_cust_m_01",
            displayName = "客户庚",
            role = ContactVerificationRole.CUSTOMER,
            bodyNodes = listOf(inboundBubble(10, "首句", 220, 280)),
        )
        val mgrM = TargetSpec(
            stableId = "wxid_mgr_m_09",
            displayName = "吴经理",
            role = ContactVerificationRole.MANAGER,
            bodyNodes = listOf(inboundBubble(10, "经理首句", 220, 280)),
        )
        seedInitialLive(custA, "cv_mid_init")
        val host = MultiTargetPrepareHost(
            targets = mapOf(custA.stableId to custA, mgrM.stableId to mgrM),
            initialTargetId = custA.stableId,
        )
        val preparer = WeChatPrivateChatPreparer(WeChatIsolationController, host)
        assertTrue(preparer.prepare(prepareParams(mgrM)).ok)

        host.onStepCapture = { mode ->
            if (mode == ScreenMode.PROFILE) {
                WeChatIsolationController.liveEngine.clearSwitchCheckpoints()
            }
        }
        val midCleared = preparer.prepare(prepareParams(custA).put("resume_only", true))
        assertFalse(midCleared.ok)
        assertEquals("FOLLOW_CHECKPOINT_MISSING", midCleared.errorCode)
        assertEquals(LiveReceptionStatus.PAUSED, WeChatIsolationController.liveEngine.getStatus())
        assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(host.nowMs + 10L))

        host.onStepCapture = null
        host.currentTargetId = custA.stableId
        host.screen = ScreenMode.CHAT
        seedInitialLive(custA, "cv_stop_init", nowMs = host.nowMs + 100L)
        host.nowMs += 500L
        assertTrue(preparer.prepare(prepareParams(mgrM)).ok)

        host.onStepCapture = { mode ->
            if (mode == ScreenMode.SEARCH) {
                WeChatIsolationController.disableLiveReception("急停停止")
            }
        }
        val stopped = preparer.prepare(prepareParams(custA).put("resume_only", true))
        assertFalse(stopped.ok)
        assertEquals("LIVE_RECEPTION_STOPPED", stopped.errorCode)
        assertEquals(LiveReceptionStatus.IDLE, WeChatIsolationController.liveEngine.getStatus())
        assertFalse(
            WeChatIsolationController.liveEngine.hasSwitchCheckpointForTest(
                subscriptionId = "sub_sw_1",
                bindingVersion = 7,
                primaryWechatId = "wxid_primary_cs_01",
                stableContactId = custA.stableId,
                roleWire = "customer",
                deviceId = "dev_switch_1",
            )
        )

        host.onStepCapture = null
        host.currentTargetId = custA.stableId
        host.screen = ScreenMode.CHAT
        seedInitialLive(custA, "cv_pause_init", nowMs = host.nowMs + 100L)
        host.nowMs += 500L
        assertTrue(preparer.prepare(prepareParams(mgrM)).ok)

        host.onStepCapture = { mode ->
            if (mode == ScreenMode.PROFILE) {
                AgentRuntime.setDevicePaused(true)
            }
        }
        val pausedMid = preparer.prepare(prepareParams(custA).put("resume_only", true))
        assertFalse(pausedMid.ok)
        assertEquals("DEVICE_PAUSED", pausedMid.errorCode)
        assertEquals(LiveReceptionStatus.IDLE, WeChatIsolationController.liveEngine.getStatus())
    }

    @Test
    fun atomicSwitchConflictNeverCreatesCheckpointOrDropsQueue() = runBlocking {
        val custA = TargetSpec(
            stableId = "wxid_cust_atom_01",
            displayName = "客户辛",
            role = ContactVerificationRole.CUSTOMER,
            bodyNodes = listOf(inboundBubble(10, "首句", 220, 280)),
        )
        val mgrM = TargetSpec(
            stableId = "wxid_mgr_atom_01",
            displayName = "郑经理",
            role = ContactVerificationRole.MANAGER,
            bodyNodes = listOf(inboundBubble(10, "经理首句", 220, 280)),
        )
        seedInitialLive(custA, "cv_atom_init")
        val initialToken = WeChatIsolationController.liveEngine.currentSessionToken()

        val host = MultiTargetPrepareHost(
            targets = mapOf(custA.stableId to custA, mgrM.stableId to mgrM),
            initialTargetId = custA.stableId,
        )
        host.onBeforeSwitchOut = {
            val epoch = WeChatIsolationController.currentSessionEpoch()
            val lateInput = obsInput(
                chatNodes(
                    custA.displayName,
                    listOf(
                        inboundBubble(10, "首句", 220, 280),
                        inboundBubble(11, "原子切出前新消息", 310, 370),
                    ),
                ),
                nowMs = host.nowMs + 20L,
            )
            val lateDec = WeChatIsolationController.engine.onWindowObservation(lateInput)
            WeChatIsolationController.onWeChatWindowEvaluated(
                windowInput = lateInput,
                decision = lateDec,
                wsOnline = true,
                screenUnlocked = true,
                expectedSessionEpoch = epoch,
            )
        }
        val preparer = WeChatPrivateChatPreparer(WeChatIsolationController, host)
        val conflictRes = preparer.prepare(prepareParams(mgrM))
        assertFalse(conflictRes.ok)
        assertEquals("PENDING_LIVE_UPLOAD", conflictRes.errorCode)
        assertEquals(0, host.stoppedLiveCount)
        assertEquals(LiveReceptionStatus.ACTIVE, WeChatIsolationController.liveEngine.getStatus())
        assertEquals(initialToken, WeChatIsolationController.liveEngine.currentSessionToken())
        assertEquals(
            listOf("原子切出前新消息"),
            WeChatIsolationController.liveEngine.peekAllPending().map { it.contentText },
        )
        assertFalse(
            WeChatIsolationController.liveEngine.hasSwitchCheckpointForTest(
                subscriptionId = "sub_sw_1",
                bindingVersion = 7,
                primaryWechatId = "wxid_primary_cs_01",
                stableContactId = custA.stableId,
                roleWire = "customer",
                deviceId = "dev_switch_1",
            )
        )

        host.onBeforeSwitchOut = null
        val ackGate = CompletableDeferred<Unit>()
        val coordinator = LiveReceptionFlushCoordinator(
            liveEngine = WeChatIsolationController.liveEngine,
            isWsOnline = { true },
            pushLiveEvent = {
                ackGate.await()
                JSONObject().put("ok", true).put("accepted", true)
            },
            onStateSnapshot = {},
            onSessionInvalidatedByServer = {},
            onConnectionDropped = {},
            retryDelayMs = 0L,
        )
        val flushScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val flushJob = flushScope.launch { coordinator.flushSession(initialToken) }
            var waited = 0
            while (!coordinator.isFlushing() && waited < 40) {
                delay(10L)
                waited++
            }
            assertTrue(coordinator.isFlushing())
            val inFlightReject = WeChatIsolationController.prepareControlledSwitchOut(
                expectedLiveIdentity = WeChatIsolationController.liveEngine.snapshotIdentity(),
                expectedPrimaryWechatId = "wxid_primary_cs_01",
                expectedSubscriptionId = "sub_sw_1",
                expectedBindingVersion = 7,
                deviceId = "dev_switch_1",
                nowMs = host.nowMs + 50L,
                reasonZh = "test",
                isExternalUploadInFlight = { coordinator.isFlushing() },
                stopLiveLoop = {},
                windowInput = obsInput(
                    chatNodes(custA.displayName, listOf(inboundBubble(10, "首句", 220, 280), inboundBubble(11, "原子切出前新消息", 310, 370))),
                    nowMs = host.nowMs + 50L,
                ),
            )
            assertFalse(inFlightReject.ok)
            assertEquals("PENDING_LIVE_UPLOAD", inFlightReject.errorCode)
            assertFalse(
                WeChatIsolationController.liveEngine.hasSwitchCheckpointForTest(
                    subscriptionId = "sub_sw_1",
                    bindingVersion = 7,
                    primaryWechatId = "wxid_primary_cs_01",
                    stableContactId = custA.stableId,
                    roleWire = "customer",
                    deviceId = "dev_switch_1",
                )
            )
            ackGate.complete(Unit)
            withTimeout(2_000L) { flushJob.join() }
        } finally {
            flushScope.cancel()
        }

        custA.bodyNodes = listOf(
            inboundBubble(10, "首句", 220, 280),
            inboundBubble(11, "原子切出前新消息", 310, 370),
        )
        assertTrue(preparer.prepare(prepareParams(mgrM)).ok)
        assertTrue(
            WeChatIsolationController.liveEngine.hasSwitchCheckpointForTest(
                subscriptionId = "sub_sw_1",
                bindingVersion = 7,
                primaryWechatId = "wxid_primary_cs_01",
                stableContactId = custA.stableId,
                roleWire = "customer",
                deviceId = "dev_switch_1",
            )
        )

        custA.bodyNodes = listOf(
            inboundBubble(10, "首句", 160, 220),
            inboundBubble(11, "原子切出前新消息", 250, 310),
            inboundBubble(12, "切走后新消息", 340, 400),
        )
        val resumeBack = preparer.prepare(prepareParams(custA).put("resume_only", true))
        assertTrue(resumeBack.ok)
        assertEquals(
            listOf("切走后新消息"),
            WeChatIsolationController.liveEngine.peekAllPending().map { it.contentText },
        )
    }

    @Test
    fun managerAutoSwitchRejectsSameNameWrongProfileWechatIdAndAcceptsOwnId() = runBlocking {
        val custA = TargetSpec(
            stableId = "wxid_cust_a_01",
            displayName = "客户甲",
            role = ContactVerificationRole.CUSTOMER,
            bodyNodes = listOf(inboundBubble(10, "你好", 220, 280)),
        )
        val mgrM = TargetSpec(
            stableId = "wxid_mgr_m_01",
            displayName = "张经理",
            role = ContactVerificationRole.MANAGER,
            bodyNodes = listOf(inboundBubble(10, "历史经理消息", 220, 280)),
            profileWechatIdOverride = "wxid_mgr_imposter_99",
        )
        seedInitialLive(custA, "cv_cust_init")

        val host = MultiTargetPrepareHost(
            targets = mapOf(custA.stableId to custA, mgrM.stableId to mgrM),
            initialTargetId = custA.stableId,
        )
        val preparer = WeChatPrivateChatPreparer(WeChatIsolationController, host)

        val wrongProfileRes = preparer.prepare(prepareParams(mgrM))
        assertFalse(wrongProfileRes.ok)
        assertEquals("CONTACT_WECHAT_ID_MISMATCH", wrongProfileRes.errorCode)
        assertTrue(host.issuedReceipts.isEmpty())
        assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(nowMs = host.nowMs))

        mgrM.profileWechatIdOverride = null
        seedInitialLive(custA, "cv_cust_init_2", nowMs = host.nowMs + 100L)
        host.nowMs += 500L
        host.currentTargetId = custA.stableId
        host.screen = ScreenMode.CHAT
        val rightProfileRes = preparer.prepare(prepareParams(mgrM))
        assertTrue(rightProfileRes.errorCode, rightProfileRes.ok)
        assertEquals(1, host.issuedReceipts.size)
        val activeMgr = WeChatIsolationController.engine.getActiveVerifiedContact(nowMs = host.nowMs)
        assertEquals(ContactVerificationRole.MANAGER, activeMgr?.role)
        assertEquals("wxid_mgr_m_01", activeMgr?.stableContactId)
    }
}
