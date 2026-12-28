package com.touchlink.android.wechat

import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.a11y.UiTreeExtractor
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.capture.ScreenCaptureManager
import com.touchlink.android.exec.A11yExecutor
import com.touchlink.android.exec.BatchRunner
import com.touchlink.android.exec.Esp32Executor
import com.touchlink.android.exec.HybridActionRouter
import com.touchlink.android.exec.IntentExecutor
import com.touchlink.android.exec.ObservationCollector
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.net.RpcDispatcher
import com.touchlink.android.net.WsEventAckProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class WeChatPreparePrivateChatTest {
    private val settings = AgentSettings(
        deviceId = "dev_prep_1",
        deviceToken = "tok_secret_prep",
        wechatDualModeSameDevice = true,
        wechatCsCloneSlot = "primary",
        wechatCsBoundName = "受管主客服",
        wechatCsBoundId = "wxid_primary_cs_01",
        wechatCsSubscriptionId = "sub_prep_1",
        wechatCsBindingVersion = 5,
    )

    private val managedProfile = WeChatManagedProfileState(
        active = true,
        syncStatus = ManagedProfileSyncStatus.SYNCED_PENDING_VERIFY,
        deviceId = "dev_prep_1",
        subscriptionId = "sub_prep_1",
        bindingVersion = 5,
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
        WeChatIsolationController.clearManagedProfile(settings = settings)
        WeChatIsolationController.syncSettings(settings)
        WeChatIsolationController.applyManagedProfile(managedProfile, settings)
    }

    @After
    fun tearDown() {
        WeChatIsolationController.setPrepareFlowActive(false)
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
        bodyNodes: List<UiNodeSummary> = emptyList(),
        withPeerAvatar: Boolean = false,
        imeFocusedEditable: Boolean = false,
        inputEditText: String = "",
        inputEditHint: String = "输入消息",
        inputEditFlags: List<String> = listOf("editable"),
    ): List<UiNodeSummary> = buildList {
        add(node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")))
        add(node(2, text = title, bounds = intArrayOf(180, 55, 620, 125)))
        add(node(3, desc = "聊天信息", cls = "ImageButton", bounds = intArrayOf(890, 50, 975, 125), flags = listOf("clickable")))
        if (withPeerAvatar) {
            add(node(4, desc = "${title}头像", cls = "ImageView", bounds = intArrayOf(25, 240, 115, 330), flags = listOf("clickable")))
        }
        addAll(bodyNodes)
        add(
            node(
                90,
                text = inputEditText,
                hint = inputEditHint,
                cls = "EditText",
                bounds = intArrayOf(140, 890, 760, 960),
                flags = inputEditFlags,
            )
        )
        add(node(91, text = "发送", cls = "Button", bounds = intArrayOf(800, 890, 950, 960), flags = listOf("clickable")))
        if (imeFocusedEditable) {
            add(node(92, text = "输入中", bounds = intArrayOf(140, 600, 500, 660)))
        }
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

    private fun searchScreenNodes(
        query: String = "",
        results: List<UiNodeSummary> = emptyList(),
    ): List<UiNodeSummary> = buildList {
        add(node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")))
        add(node(2, text = query, cls = "EditText", res = "search_input", bounds = intArrayOf(120, 55, 860, 130), flags = listOf("editable")))
        if (results.isNotEmpty()) {
            add(node(3, text = "联系人", bounds = intArrayOf(40, 160, 260, 205)))
            addAll(results)
        }
    }

    private fun profileNodes(displayTitle: String, wechatIdLine: String, nickname: String = ""): List<UiNodeSummary> = buildList {
        add(node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")))
        add(node(2, text = displayTitle, bounds = intArrayOf(240, 170, 680, 240)))
        if (nickname.isNotBlank()) {
            add(node(3, text = "昵称：$nickname", bounds = intArrayOf(240, 250, 680, 300)))
        }
        add(node(4, text = wechatIdLine, bounds = intArrayOf(240, 320, 760, 380)))
        add(node(5, text = "发消息", cls = "Button", bounds = intArrayOf(120, 640, 880, 720), flags = listOf("clickable")))
        add(node(6, text = "音视频通话", cls = "Button", bounds = intArrayOf(120, 740, 880, 820), flags = listOf("clickable")))
    }

    private fun chatInfoNodes(contactTitle: String): List<UiNodeSummary> = listOf(
        node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")),
        node(2, text = "聊天信息", bounds = intArrayOf(180, 55, 450, 125)),
        node(3, text = contactTitle, bounds = intArrayOf(80, 240, 260, 340), flags = listOf("clickable")),
        node(4, text = "查找聊天记录", bounds = intArrayOf(80, 480, 450, 540), flags = listOf("clickable")),
    )

    private fun obsInput(
        nodes: List<UiNodeSummary>,
        nowMs: Long = 100_000L,
        imeVisible: Boolean = false,
        hasFocusedEditable: Boolean = false,
        windowTitle: String = "微信",
        windowId: Int = 101,
        visibleWindows: List<VisibleWindowMeta> = listOf(
            VisibleWindowMeta(
                pkg = WECHAT_PACKAGE,
                windowTitle = windowTitle,
                windowId = windowId,
                isFocused = true,
                isActive = true,
                rootReadable = true,
            )
        ),
    ) = WindowObservationInput(
        pkg = WECHAT_PACKAGE,
        activity = ".ui.LauncherUI",
        windowTitle = windowTitle,
        windowId = windowId,
        nodeCount = nodes.size,
        imeVisible = imeVisible,
        hasFocusedEditable = hasFocusedEditable,
        nodes = nodes,
        nowMs = nowMs,
        visibleWindows = visibleWindows,
    )

    private enum class ScreenState {
        CHAT_A,
        CHAT_LIST,
        SEARCH,
        CHAT_B,
        CHAT_INFO_B,
        PROFILE_B,
    }

    private inner class FakeWeChatPrepareHost(
        initialScreen: ScreenState = ScreenState.CHAT_A,
        private val targetNameB: String = "林女士",
        private val targetWechatIdB: String = "wxid_lin_b_99",
        private val pushAckHandler: suspend (JSONObject, Long) -> JSONObject = { _, _ ->
            JSONObject()
                .put("ok", true)
                .put("accepted", true)
                .put("contact_verification_id", "cv_srv_new_b")
                .put("subscription_id", "sub_prep_1")
                .put("binding_version", 5)
        },
    ) : PrepareHostBridge {
        var screen: ScreenState = initialScreen
        var searchQuery: String = ""
        var nowMs: Long = 100_000L
        var a11yConnected: Boolean = true
        var deviceUnlocked: Boolean = true
        var devicePaused: Boolean = false
        var wsRegistered: Boolean = true
        var deviceId: String = "dev_prep_1"
        var pendingUpload: Boolean = false
        var imeVisible: Boolean = false
        var focusedEditable: Boolean = false
        var visibleWindowsOverride: List<VisibleWindowMeta>? = null
        var windowTitleOverride: String = "微信"
        var searchResultsOverride: List<UiNodeSummary>? = null
        var profileWechatIdOverride: String? = null
        var profileTitleOverride: String? = null
        var chatAInputText: String = ""
        var chatAInputHint: String = "输入消息"
        var chatAInputFlags: List<String> = listOf("editable")
        var chatBInputText: String = ""
        var chatBInputHint: String = "输入消息"
        var chatBInputFlags: List<String> = listOf("editable")
        var onStepCapture: ((ScreenState) -> Unit)? = null
        var onBeforeSwitchOut: (() -> Unit)? = null

        val actions = mutableListOf<String>()
        var stoppedLiveCount = 0
        var startedLiveTokens = mutableListOf<Long>()

        override fun isA11yConnected(): Boolean = a11yConnected
        override fun isDeviceUnlocked(): Boolean = deviceUnlocked
        override fun isDevicePaused(): Boolean = devicePaused
        override fun isWsRegistered(): Boolean = wsRegistered
        override fun currentDeviceId(): String = deviceId
        override fun isPendingUploadActive(): Boolean =
            pendingUpload || WeChatIsolationController.liveEngine.getPendingCount() > 0

        override fun captureWeChatObservation(): Pair<WindowObservationInput, GuardDecision>? {
            onStepCapture?.invoke(screen)
            nowMs += 50L
            val nodes = when (screen) {
                ScreenState.CHAT_A -> chatNodes(
                    "客户甲",
                    listOf(node(10, text = "你好", bounds = intArrayOf(145, 240, 480, 300))),
                    inputEditText = chatAInputText,
                    inputEditHint = chatAInputHint,
                    inputEditFlags = chatAInputFlags,
                )
                ScreenState.CHAT_LIST -> chatListNodes()
                ScreenState.SEARCH -> searchScreenNodes(
                    query = searchQuery,
                    results = searchResultsOverride ?: if (searchQuery == targetWechatIdB) {
                        listOf(
                            node(10, text = targetNameB, bounds = intArrayOf(150, 240, 560, 295), flags = listOf("clickable")),
                            node(11, text = "微信号：$targetWechatIdB", bounds = intArrayOf(150, 300, 640, 345)),
                        )
                    } else {
                        emptyList()
                    },
                )
                ScreenState.CHAT_B -> chatNodes(
                    targetNameB,
                    listOf(
                        if (targetWechatIdB == "wxid_cust_a_01") {
                            node(10, text = "你好", bounds = intArrayOf(145, 240, 480, 300))
                        } else {
                            node(10, text = "请问发货了吗", bounds = intArrayOf(145, 240, 520, 305))
                        }
                    ),
                    withPeerAvatar = false,
                    inputEditText = chatBInputText,
                    inputEditHint = chatBInputHint,
                    inputEditFlags = chatBInputFlags,
                )
                ScreenState.CHAT_INFO_B -> chatInfoNodes(targetNameB)
                ScreenState.PROFILE_B -> profileNodes(
                    displayTitle = profileTitleOverride ?: targetNameB,
                    wechatIdLine = profileWechatIdOverride ?: "微信号：$targetWechatIdB",
                )
            }
            val input = obsInput(
                nodes = nodes,
                nowMs = nowMs,
                imeVisible = imeVisible,
                hasFocusedEditable = focusedEditable,
                windowTitle = windowTitleOverride,
                visibleWindows = visibleWindowsOverride ?: listOf(
                    VisibleWindowMeta(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = windowTitleOverride,
                        windowId = 101,
                        isFocused = true,
                        isActive = true,
                        rootReadable = true,
                    )
                ),
            )
            val decision = WeChatIsolationController.engine.onWindowObservation(input)
            WeChatIsolationController.updateRuntimeVerification(decision)
            return input to decision
        }

        override suspend fun clickNode(summary: UiNodeSummary): Boolean {
            actions.add("click:${summary.text.ifBlank { summary.desc }}")
            when (screen) {
                ScreenState.CHAT_A -> {
                    if (summary.desc == "返回") screen = ScreenState.CHAT_LIST
                }
                ScreenState.CHAT_LIST -> {
                    if (summary.desc == "搜索" || summary.res == "search_btn") screen = ScreenState.SEARCH
                }
                ScreenState.SEARCH -> {
                    if (summary.text == targetNameB) {
                        imeVisible = false
                        focusedEditable = false
                        screen = ScreenState.CHAT_B
                    }
                }
                ScreenState.CHAT_B -> {
                    if (summary.desc == "聊天信息") {
                        screen = ScreenState.CHAT_INFO_B
                    } else if (summary.desc.endsWith("头像")) {
                        screen = ScreenState.PROFILE_B
                    }
                }
                ScreenState.CHAT_INFO_B -> {
                    if (summary.text == targetNameB) screen = ScreenState.PROFILE_B
                }
                ScreenState.PROFILE_B -> {
                    if (summary.text == "发消息") screen = ScreenState.CHAT_B
                }
            }
            return true
        }

        override suspend fun setNodeText(summary: UiNodeSummary, text: String): Boolean {
            actions.add("setText:${summary.res}:$text")
            if (screen == ScreenState.SEARCH) {
                searchQuery = text
                return true
            }
            return false
        }

        override suspend fun performBack(): Boolean {
            actions.add("back")
            when (screen) {
                ScreenState.CHAT_A -> screen = ScreenState.CHAT_LIST
                ScreenState.PROFILE_B -> screen = ScreenState.CHAT_B
                ScreenState.CHAT_INFO_B -> screen = ScreenState.CHAT_B
                else -> Unit
            }
            return true
        }

        override suspend fun waitSettled(minMs: Long, quietMs: Long, maxMs: Long) {
            nowMs += minMs
        }

        override suspend fun pushContactVerifiedWithAck(payload: JSONObject, timeoutMs: Long): JSONObject {
            return pushAckHandler(payload, timeoutMs)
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
            startedLiveTokens.add(sessionToken)
        }
    }

    private fun seedVerifiedPrimaryAndCustomerA(nowMs: Long = 90_000L): String {
        val meInput = obsInput(meTabNodes(), nowMs = nowMs)
        val meDec = WeChatIsolationController.engine.onWindowObservation(meInput)
        assertTrue(meDec.allowed)
        WeChatIsolationController.updateRuntimeVerification(meDec)

        val chatAInput = obsInput(
            chatNodes("客户甲", listOf(node(10, text = "你好", bounds = intArrayOf(145, 240, 480, 300)))),
            nowMs = nowMs + 100L,
        )
        val profAInput = obsInput(
            profileNodes("客户甲", "微信号：wxid_cust_a_01"),
            nowMs = nowMs + 200L,
        )
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "客户甲",
            nowMs = nowMs + 90L,
            expectedStableContactId = "wxid_cust_a_01",
        )
        WeChatIsolationController.stepContactVerificationForPrepare(chatAInput)
        val verifiedA = WeChatIsolationController.stepContactVerificationForPrepare(profAInput)
        assertTrue(verifiedA.ok)
        val eval = WeChatIsolationController.confirmContactVerificationFromServer(
            localVerificationId = verifiedA.session!!.verificationId,
            ack = JSONObject()
                .put("ok", true)
                .put("accepted", true)
                .put("contact_verification_id", "cv_old_a")
                .put("subscription_id", "sub_prep_1")
                .put("binding_version", 5),
            error = null,
            nowMs = nowMs + 250L,
        )
        assertTrue(eval.ok)

        val returnA = obsInput(
            chatNodes("客户甲", listOf(node(10, text = "你好", bounds = intArrayOf(145, 240, 480, 300)))),
            nowMs = nowMs + 300L,
        )
        val returnDec = WeChatIsolationController.engine.onWindowObservation(returnA)
        val liveRes = WeChatIsolationController.enableLiveReception(
            windowInput = returnA,
            guardDecision = returnDec,
            wsOnline = true,
            screenUnlocked = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, liveRes.status)
        return "cv_old_a"
    }

    private fun prepareParams(
        subscriptionId: String = "sub_prep_1",
        bindingVersion: Any? = 5,
        verifiedWechatId: String = "wxid_primary_cs_01",
        stableContactId: String = "wxid_lin_b_99",
        displayName: String = "林女士",
        role: String = "customer",
    ): JSONObject = JSONObject().apply {
        put("subscription_id", subscriptionId)
        if (bindingVersion != null) put("binding_version", bindingVersion)
        put("verified_wechat_id", verifiedWechatId)
        put("stable_contact_id", stableContactId)
        put("display_name", displayName)
        put("role", role)
    }

    @Test
    fun capabilityGatingNeverClaimsSupportWithoutSafetyPreconditions() {
        val t = 100_000L
        val disabledCap = WeChatIsolationController.engine.evaluateCapabilities(
            a11yEnabled = false,
            nowMs = t,
            managedProfileActive = true,
            liveReceptionActive = true,
        )
        assertFalse("wechat_verified_chat_prepare_v1" in disabledCap.capabilities)
        assertFalse("wechat_verified_chat_follow_v1" in disabledCap.capabilities)

        val meInput = obsInput(meTabNodes(), nowMs = t)
        WeChatIsolationController.engine.onWindowObservation(meInput)

        val unmanagedCap = WeChatIsolationController.engine.evaluateCapabilities(
            a11yEnabled = true,
            nowMs = t + 10L,
            managedProfileActive = false,
            liveReceptionActive = true,
        )
        assertFalse("wechat_verified_chat_prepare_v1" in unmanagedCap.capabilities)
        assertFalse("wechat_verified_chat_follow_v1" in unmanagedCap.capabilities)

        val notLiveCap = WeChatIsolationController.engine.evaluateCapabilities(
            a11yEnabled = true,
            nowMs = t + 10L,
            managedProfileActive = true,
            liveReceptionActive = false,
        )
        assertFalse("wechat_verified_chat_prepare_v1" in notLiveCap.capabilities)
        assertFalse("wechat_verified_chat_follow_v1" in notLiveCap.capabilities)

        val pausedCap = WeChatIsolationController.engine.evaluateCapabilities(
            a11yEnabled = true,
            nowMs = t + 10L,
            managedProfileActive = true,
            liveReceptionActive = true,
            devicePaused = true,
        )
        assertFalse("wechat_verified_chat_prepare_v1" in pausedCap.capabilities)
        assertFalse("wechat_verified_chat_follow_v1" in pausedCap.capabilities)

        val lockedCap = WeChatIsolationController.engine.evaluateCapabilities(
            a11yEnabled = true,
            nowMs = t + 10L,
            managedProfileActive = true,
            liveReceptionActive = true,
            screenUnlocked = false,
        )
        assertFalse("wechat_verified_chat_prepare_v1" in lockedCap.capabilities)
        assertFalse("wechat_verified_chat_follow_v1" in lockedCap.capabilities)

        val okCap = WeChatIsolationController.engine.evaluateCapabilities(
            a11yEnabled = true,
            nowMs = t + 10L,
            managedProfileActive = true,
            liveReceptionActive = true,
            devicePaused = false,
            screenUnlocked = true,
        )
        assertTrue(okCap.supportsVerifiedChatPrepare)
        assertTrue(okCap.supportsVerifiedChatFollow)
        assertTrue("wechat_verified_chat_prepare_v1" in okCap.capabilities)
        assertTrue("wechat_verified_chat_follow_v1" in okCap.capabilities)

        WeChatIsolationController.engine.onWindowObservation(obsInput(emptyList(), nowMs = t + 20L))
        val emptyCap = WeChatIsolationController.engine.evaluateCapabilities(
            a11yEnabled = true,
            nowMs = t + 30L,
            managedProfileActive = true,
            liveReceptionActive = true,
        )
        assertFalse("wechat_verified_chat_prepare_v1" in emptyCap.capabilities)
        assertFalse("wechat_verified_chat_follow_v1" in emptyCap.capabilities)
    }

    @Test
    fun requestValidationRejectsInvalidParamsAndMessageBodyWithStrictResponseShape() = runBlocking {
        val host = FakeWeChatPrepareHost()
        val preparer = WeChatPrivateChatPreparer(WeChatIsolationController, host)

        val badCases = listOf(
            prepareParams(bindingVersion = "5") to "INVALID_BINDING_VERSION",
            prepareParams(bindingVersion = 0) to "INVALID_BINDING_VERSION",
            prepareParams(bindingVersion = 5.5) to "INVALID_BINDING_VERSION",
            prepareParams(subscriptionId = "") to "MISSING_SUBSCRIPTION_ID",
            prepareParams(stableContactId = "wxid_***") to "INVALID_STABLE_CONTACT_ID",
            prepareParams(stableContactId = "wxid_primary_cs_01") to "CONTACT_IS_SELF_ACCOUNT",
            prepareParams(role = "admin") to "INVALID_ROLE",
            prepareParams().put("content_text", "hi") to "MESSAGE_BODY_FORBIDDEN",
            prepareParams().put("message", "hi") to "MESSAGE_BODY_FORBIDDEN",
            prepareParams().put("resume_only", "true") to "INVALID_RESUME_ONLY",
            prepareParams().put("resume_only", "false") to "INVALID_RESUME_ONLY",
            prepareParams().put("resume_only", 1) to "INVALID_RESUME_ONLY",
            prepareParams().put("resume_only", 0) to "INVALID_RESUME_ONLY",
            prepareParams().put("resume_only", JSONObject.NULL) to "INVALID_RESUME_ONLY",
            prepareParams().put("resume_only", org.json.JSONArray()) to "INVALID_RESUME_ONLY",
            prepareParams().put("resume_only", JSONObject()) to "INVALID_RESUME_ONLY",
        )
        for ((req, expectedCode) in badCases) {
            val res = preparer.prepare(req)
            assertFalse(res.ok)
            assertEquals(expectedCode, res.errorCode)
            val json = res.toJson()
            assertEquals(setOf("ok", "error_code"), json.keys().asSequence().toSet())
        }
    }

    @Test
    fun reusesExistingVerifiedContactReceiptWithoutSwitching() = runBlocking {
        val existingId = seedVerifiedPrimaryAndCustomerA()
        val host = FakeWeChatPrepareHost(initialScreen = ScreenState.CHAT_A)
        val preparer = WeChatPrivateChatPreparer(WeChatIsolationController, host)

        val res = preparer.prepare(
            prepareParams(
                stableContactId = "wxid_cust_a_01",
                displayName = "客户甲",
                role = "customer",
            )
        )
        assertTrue(res.ok)
        assertEquals(existingId, res.contactVerificationId)
        assertEquals(0, host.stoppedLiveCount)
        assertTrue(host.actions.isEmpty())
        assertEquals(setOf("ok", "contact_verification_id"), res.toJson().keys().asSequence().toSet())
    }

    @Test
    fun preconditionsBlockVersionMismatchPendingUploadDialogUserInputAndUnreadableNodes() = runBlocking {
        seedVerifiedPrimaryAndCustomerA()
        val host = FakeWeChatPrepareHost(initialScreen = ScreenState.CHAT_A)
        val preparer = WeChatPrivateChatPreparer(WeChatIsolationController, host)

        val mismatchRes = preparer.prepare(prepareParams(bindingVersion = 4))
        assertFalse(mismatchRes.ok)
        assertEquals("BINDING_VERSION_MISMATCH", mismatchRes.errorCode)

        host.pendingUpload = true
        val pendingRes = preparer.prepare(prepareParams())
        assertFalse(pendingRes.ok)
        assertEquals("PENDING_LIVE_UPLOAD", pendingRes.errorCode)
        host.pendingUpload = false

        host.imeVisible = true
        val imeRes = preparer.prepare(prepareParams())
        assertFalse(imeRes.ok)
        assertEquals("USER_INPUT_ACTIVE", imeRes.errorCode)
        host.imeVisible = false

        host.visibleWindowsOverride = listOf(
            VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 101, isDialog = true, rootReadable = true)
        )
        val dialogRes = preparer.prepare(prepareParams())
        assertFalse(dialogRes.ok)
        assertEquals("DIALOG_ACTIVE", dialogRes.errorCode)
        host.visibleWindowsOverride = null

        WeChatIsolationController.disableLiveReception("paused for test")
        val idleRes = preparer.prepare(prepareParams())
        assertFalse(idleRes.ok)
        assertEquals("LIVE_RECEPTION_NOT_ACTIVE", idleRes.errorCode)
    }

    private class SimWsServer(
        private val onContactVerified: (JSONObject) -> JSONObject,
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = serverSocket.localPort
        val receivedFrames = CopyOnWriteArrayList<JSONObject>()
        val clientConnected = CompletableDeferred<Unit>()
        @Volatile
        private var running = true
        @Volatile
        private var activeOutput: OutputStream? = null
        private var activeSocket: Socket? = null

        fun start() {
            thread(isDaemon = true) {
                while (running) {
                    val sock = runCatching { serverSocket.accept() }.getOrNull() ?: break
                    activeSocket = sock
                    thread(isDaemon = true) { handle(sock) }
                }
            }
        }

        fun sendFrame(frame: JSONObject) {
            val out = activeOutput ?: return
            writeTextFrame(out, frame.toString())
        }

        private fun handle(sock: Socket) {
            try {
                val input = BufferedInputStream(sock.getInputStream())
                val output = sock.getOutputStream()
                activeOutput = output
                val headers = readHeaders(input)
                val wsKey = headers["sec-websocket-key"].orEmpty()
                val accept = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1")
                        .digest("${wsKey}258EAFA5-E914-47DA-95CA-C5AB0DC85B11".toByteArray(Charsets.UTF_8))
                )
                output.write(
                    (
                        "HTTP/1.1 101 Switching Protocols\r\n" +
                            "Upgrade: websocket\r\n" +
                            "Connection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: $accept\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII)
                )
                output.flush()
                clientConnected.complete(Unit)

                while (running && !sock.isClosed) {
                    val txt = readTextFrame(input) ?: break
                    val frame = JSONObject(txt)
                    receivedFrames.add(frame)
                    if (frame.optString("method") == "event.push") {
                        val id = frame.optString("id")
                        val params = frame.optJSONObject("params") ?: JSONObject()
                        if (params.optString("type") == "WECHAT_CONTACT_VERIFIED") {
                            val resultObj = onContactVerified(params.optJSONObject("payload") ?: JSONObject())
                            writeTextFrame(
                                output,
                                JSONObject()
                                    .put("jsonrpc", "2.0")
                                    .put("id", id)
                                    .put("result", resultObj)
                                    .toString(),
                            )
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { sock.close() }
            }
        }

        private fun readHeaders(input: InputStream): Map<String, String> {
            val buf = ByteArrayOutputStream()
            var state = 0
            while (true) {
                val b = input.read()
                if (b < 0) break
                buf.write(b)
                state = when {
                    state == 0 && b == '\r'.code -> 1
                    state == 1 && b == '\n'.code -> 2
                    state == 2 && b == '\r'.code -> 3
                    state == 3 && b == '\n'.code -> break
                    else -> 0
                }
            }
            val map = HashMap<String, String>()
            for (line in buf.toString(Charsets.US_ASCII.name()).split("\r\n").drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) map[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
            return map
        }

        private fun readTextFrame(input: InputStream): String? {
            val b0 = input.read()
            if (b0 < 0) return null
            val b1 = input.read()
            if (b1 < 0) return null
            if ((b0 and 0x0F) == 0x8) return null
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                val hi = input.read()
                val lo = input.read()
                if (hi < 0 || lo < 0) return null
                len = ((hi shl 8) or lo).toLong()
            }
            val mask = if (masked) ByteArray(4) { input.read().toByte() } else null
            val payload = ByteArray(len.toInt())
            var r = 0
            while (r < payload.size) {
                val n = input.read(payload, r, payload.size - r)
                if (n < 0) return null
                r += n
            }
            if (mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
            }
            return String(payload, Charsets.UTF_8)
        }

        @Synchronized
        private fun writeTextFrame(output: OutputStream, text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val header = ByteArrayOutputStream()
            header.write(0x81)
            if (bytes.size < 126) {
                header.write(bytes.size)
            } else {
                header.write(126)
                header.write((bytes.size shr 8) and 0xFF)
                header.write(bytes.size and 0xFF)
            }
            output.write(header.toByteArray())
            output.write(bytes)
            output.flush()
        }

        override fun close() {
            running = false
            runCatching { activeSocket?.close() }
            runCatching { serverSocket.close() }
        }
    }

    @Test
    fun switchContactViaRealWebSocketDoesNotDeadlockStopsOldSessionAndRedactsLogs() = runBlocking {
        val oldId = seedVerifiedPrimaryAndCustomerA()
        val server = SimWsServer { payload ->
            assertEquals("wxid_primary_cs_01", payload.getString("verified_wechat_id"))
            assertEquals("wxid_lin_b_99", payload.getString("stable_contact_id"))
            assertEquals("manager", payload.getString("role"))
            assertEquals("sub_prep_1", payload.getString("subscription_id"))
            assertEquals(5, payload.getInt("binding_version"))
            JSONObject()
                .put("ok", true)
                .put("accepted", true)
                .put("contact_verification_id", "cv_srv_new_b")
                .put("subscription_id", "sub_prep_1")
                .put("binding_version", 5)
        }
        server.start()
        val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        val pendingAcks = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val rpcReply = CompletableDeferred<JSONObject>()
        var wsRef: WebSocket? = null
        val host = FakeWeChatPrepareHost(
            initialScreen = ScreenState.CHAT_A,
            pushAckHandler = { payload, timeoutMs ->
                val activeWs = wsRef!!
                WsEventAckProtocol.awaitAck(
                    pendingMap = pendingAcks,
                    reqId = "evt_prep_1",
                    timeoutMs = timeoutMs,
                    sendFrame = {
                        activeWs.send(
                            WsEventAckProtocol.buildEventPushFrame("evt_prep_1", "WECHAT_CONTACT_VERIFIED", payload).toString()
                        )
                    },
                )
            },
        )
        val preparer = WeChatPrivateChatPreparer(WeChatIsolationController, host)
        val dispatcher = RpcDispatcher(
            context = android.app.Application(),
            scope = scope,
            router = HybridActionRouter(
                IntentExecutor(android.app.Application()),
                A11yExecutor(),
                Esp32Executor(android.app.Application()),
            ),
            batchRunner = BatchRunner(
                HybridActionRouter(
                    IntentExecutor(android.app.Application()),
                    A11yExecutor(),
                    Esp32Executor(android.app.Application()),
                ),
                ObservationCollector(android.app.Application(), ScreenCaptureManager(android.app.Application()), null),
            ),
            observer = ObservationCollector(android.app.Application(), ScreenCaptureManager(android.app.Application()), null),
            screenCapture = ScreenCaptureManager(android.app.Application()),
            onTaskUiUpdate = { _, _, _ -> },
        ).apply {
            setPrivateChatPreparer(preparer)
        }

        val wsOpen = CompletableDeferred<Unit>()
        wsRef = client.newWebSocket(
            Request.Builder().url("ws://127.0.0.1:${server.port}/ws").build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    wsOpen.complete(Unit)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val obj = JSONObject(text)
                    val id = if (obj.has("id") && !obj.isNull("id")) obj.optString("id") else null
                    val method = obj.optString("method", "")
                    if (method.isEmpty() && id != null) {
                        pendingAcks.remove(id)?.complete(obj)
                        return
                    }
                    if (method.isNotEmpty()) {
                        dispatcher.dispatchAsync(id, method, obj.optJSONObject("params") ?: JSONObject()) { reply ->
                            webSocket.send(reply.toString())
                            if (reply.optString("id") == "rpc_prep_1") {
                                rpcReply.complete(reply)
                            }
                        }
                    }
                }
            },
        )
        try {
            withTimeout(5_000L) {
                wsOpen.await()
                server.clientConnected.await()
            }
            server.sendFrame(
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", "rpc_prep_1")
                    .put("method", "wechat.preparePrivateChat")
                    .put("params", prepareParams(role = "operator"))
            )
            val reply = withTimeout(5_000L) { rpcReply.await() }
            val result = reply.getJSONObject("result")
            assertTrue(result.getBoolean("ok"))
            assertEquals("cv_srv_new_b", result.getString("contact_verification_id"))
            assertEquals(setOf("ok", "contact_verification_id"), result.keys().asSequence().toSet())
            assertEquals(1, host.stoppedLiveCount)
            assertTrue(host.actions.none { it.contains("发送") })
            assertEquals(listOf("click:返回", "click:搜索", "setText:search_input:wxid_lin_b_99", "click:林女士", "click:聊天信息", "click:林女士", "click:发消息"), host.actions)

            val activeContact = WeChatIsolationController.engine.getActiveVerifiedContact(host.nowMs + 10L)
            assertNotNull(activeContact)
            assertEquals("wxid_lin_b_99", activeContact!!.stableContactId)
            assertEquals("cv_srv_new_b", activeContact.serverVerificationId)
            assertFalse(activeContact.serverVerificationId == oldId)
            assertEquals(LiveReceptionStatus.ACTIVE, WeChatIsolationController.liveEngine.getStatus())
            assertEquals("cv_srv_new_b", WeChatIsolationController.liveEngine.snapshotIdentity().serverVerificationId)
            assertEquals(1, host.startedLiveTokens.size)

            val logJoined = AgentRuntime.logs.value.joinToString("\n") { it.message }
            assertFalse(logJoined.contains("wxid_lin_b_99"))
            assertFalse(logJoined.contains("wxid_primary_cs_01"))
            assertFalse(logJoined.contains("林女士"))
            assertFalse(logJoined.contains("你好"))
            assertFalse(logJoined.contains("请问发货了吗"))
        } finally {
            wsRef?.close(1000, "done")
            client.dispatcher.executorService.shutdownNow()
            scope.cancel()
            server.close()
        }
    }

    @Test
    fun ambiguousSearchOrProfileMismatchFailsSafelyAndNeverTransfersOldReceipt() = runBlocking {
        seedVerifiedPrimaryAndCustomerA()
        val host = FakeWeChatPrepareHost(initialScreen = ScreenState.CHAT_A)
        host.searchResultsOverride = listOf(
            node(10, text = "林女士", bounds = intArrayOf(150, 240, 560, 295), flags = listOf("clickable")),
            node(11, text = "微信号：wxid_lin_b_99", bounds = intArrayOf(150, 300, 640, 345)),
            node(12, text = "林女士", bounds = intArrayOf(150, 440, 560, 495), flags = listOf("clickable")),
            node(13, text = "微信号：wxid_lin_b_99", bounds = intArrayOf(150, 500, 640, 545)),
        )
        val preparer = WeChatPrivateChatPreparer(WeChatIsolationController, host)

        val ambigRes = preparer.prepare(prepareParams())
        assertFalse(ambigRes.ok)
        assertEquals("AMBIGUOUS_CONTACT_NAME", ambigRes.errorCode)
        assertEquals(1, host.stoppedLiveCount)
        assertEquals(LiveReceptionStatus.IDLE, WeChatIsolationController.liveEngine.getStatus())
        assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(host.nowMs + 10L))

        seedVerifiedPrimaryAndCustomerA(nowMs = host.nowMs + 100L)
        val host2 = FakeWeChatPrepareHost(initialScreen = ScreenState.CHAT_A)
        host2.nowMs = host.nowMs + 500L
        host2.profileWechatIdOverride = "微信号：wxid_other_person"
        val preparer2 = WeChatPrivateChatPreparer(WeChatIsolationController, host2)
        val mismatchRes = preparer2.prepare(prepareParams())
        assertFalse(mismatchRes.ok)
        assertEquals("CONTACT_WECHAT_ID_MISMATCH", mismatchRes.errorCode)
        assertEquals(LiveReceptionStatus.IDLE, WeChatIsolationController.liveEngine.getStatus())
        assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(host2.nowMs + 10L))
    }

    @Test
    fun midFlightCloneLockSwitchPauseAndDisconnectStopImmediately() = runBlocking {
        seedVerifiedPrimaryAndCustomerA()
        val hostClone = FakeWeChatPrepareHost(initialScreen = ScreenState.CHAT_A)
        hostClone.onStepCapture = { s ->
            if (s == ScreenState.SEARCH) {
                hostClone.windowTitleOverride = "微信(分身)"
            }
        }
        val cloneRes = WeChatPrivateChatPreparer(WeChatIsolationController, hostClone).prepare(prepareParams())
        assertFalse(cloneRes.ok)
        assertEquals("CLONE_WINDOW_FORBIDDEN", cloneRes.errorCode)

        seedVerifiedPrimaryAndCustomerA(nowMs = hostClone.nowMs + 200L)
        val hostLock = FakeWeChatPrepareHost(initialScreen = ScreenState.CHAT_A)
        hostLock.nowMs = hostClone.nowMs + 500L
        hostLock.onStepCapture = { s ->
            if (s == ScreenState.CHAT_LIST) {
                hostLock.deviceUnlocked = false
            }
        }
        val lockRes = WeChatPrivateChatPreparer(WeChatIsolationController, hostLock).prepare(prepareParams())
        assertFalse(lockRes.ok)
        assertEquals("SCREEN_LOCKED", lockRes.errorCode)

        seedVerifiedPrimaryAndCustomerA(nowMs = hostLock.nowMs + 200L)
        val hostPause = FakeWeChatPrepareHost(initialScreen = ScreenState.CHAT_A)
        hostPause.nowMs = hostLock.nowMs + 500L
        hostPause.onStepCapture = { s ->
            if (s == ScreenState.CHAT_B) {
                hostPause.devicePaused = true
            }
        }
        val pauseRes = WeChatPrivateChatPreparer(WeChatIsolationController, hostPause).prepare(prepareParams())
        assertFalse(pauseRes.ok)
        assertEquals("DEVICE_PAUSED", pauseRes.errorCode)

        seedVerifiedPrimaryAndCustomerA(nowMs = hostPause.nowMs + 200L)
        val hostWs = FakeWeChatPrepareHost(initialScreen = ScreenState.CHAT_A)
        hostWs.nowMs = hostPause.nowMs + 500L
        hostWs.onStepCapture = { s ->
            if (s == ScreenState.PROFILE_B) {
                hostWs.wsRegistered = false
            }
        }
        val wsRes = WeChatPrivateChatPreparer(WeChatIsolationController, hostWs).prepare(prepareParams())
        assertFalse(wsRes.ok)
        assertEquals("WS_OFFLINE", wsRes.errorCode)
    }

    @Test
    fun dispatcherSerializesConcurrentPreparePrivateChatCallsWithBusy() = runBlocking {
        seedVerifiedPrimaryAndCustomerA()
        val gate = CompletableDeferred<Unit>()
        val host = FakeWeChatPrepareHost(
            initialScreen = ScreenState.CHAT_A,
            pushAckHandler = { _, _ ->
                gate.await()
                JSONObject()
                    .put("ok", true)
                    .put("accepted", true)
                    .put("contact_verification_id", "cv_srv_serial")
                    .put("subscription_id", "sub_prep_1")
                    .put("binding_version", 5)
            },
        )
        val preparer = WeChatPrivateChatPreparer(WeChatIsolationController, host)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dispatcher = RpcDispatcher(
            context = android.app.Application(),
            scope = scope,
            router = HybridActionRouter(
                IntentExecutor(android.app.Application()),
                A11yExecutor(),
                Esp32Executor(android.app.Application()),
            ),
            batchRunner = BatchRunner(
                HybridActionRouter(
                    IntentExecutor(android.app.Application()),
                    A11yExecutor(),
                    Esp32Executor(android.app.Application()),
                ),
                ObservationCollector(android.app.Application(), ScreenCaptureManager(android.app.Application()), null),
            ),
            observer = ObservationCollector(android.app.Application(), ScreenCaptureManager(android.app.Application()), null),
            screenCapture = ScreenCaptureManager(android.app.Application()),
            onTaskUiUpdate = { _, _, _ -> },
        ).apply {
            setPrivateChatPreparer(preparer)
        }
        val firstReply = CompletableDeferred<JSONObject>()
        val secondReply = CompletableDeferred<JSONObject>()
        try {
            dispatcher.dispatchAsync("req_1", "wechat.preparePrivateChat", prepareParams()) {
                firstReply.complete(it)
            }
            delay(80L)
            dispatcher.dispatchAsync("req_2", "wechat.preparePrivateChat", prepareParams()) {
                secondReply.complete(it)
            }
            val r2 = withTimeout(2_000L) { secondReply.await() }
            assertFalse(r2.getJSONObject("result").getBoolean("ok"))
            assertEquals("BUSY", r2.getJSONObject("result").getString("error_code"))
            gate.complete(Unit)
            val r1 = withTimeout(3_000L) { firstReply.await() }
            assertTrue(r1.getJSONObject("result").getBoolean("ok"))
            assertEquals("cv_srv_serial", r1.getJSONObject("result").getString("contact_verification_id"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cachedObservationMatchingRestoresCollectionTruncationWhilePrepareKeepsStrictFullMatch() {
        val rawText = "T".repeat(240) + "_TAIL_TEXT"
        val rawDesc = "D".repeat(200) + "_TAIL_DESC"
        val cachedSummary = UiNodeSummary(
            id = 7,
            cls = "TextView",
            res = "",
            text = UiTreeExtractor.boundNodeText(rawText, isPassword = false, maskPasswords = true, preserveFullText = false),
            desc = UiTreeExtractor.boundNodeDesc(rawDesc, preserveFullText = false),
            bounds = intArrayOf(120, 220, 720, 290),
            flags = emptyList(),
        )
        assertEquals(240, cachedSummary.text.length)
        assertEquals(200, cachedSummary.desc.length)

        assertTrue(
            AgentAccessibilityService.matchesSummaryValues(
                summary = cachedSummary,
                cls = "TextView",
                rawText = rawText,
                rawDesc = rawDesc,
                boundsNorm = intArrayOf(120, 220, 720, 290),
                preserveFullText = false,
            )
        )
        assertFalse(
            AgentAccessibilityService.matchesSummaryValues(
                summary = cachedSummary,
                cls = "TextView",
                rawText = "X" + rawText.drop(1),
                rawDesc = rawDesc,
                boundsNorm = intArrayOf(120, 220, 720, 290),
                preserveFullText = false,
            )
        )

        val fullSummary = UiNodeSummary(
            id = 8,
            cls = "TextView",
            res = "",
            text = rawText,
            desc = rawDesc,
            bounds = intArrayOf(120, 220, 720, 290),
            flags = emptyList(),
        )
        assertTrue(
            AgentAccessibilityService.matchesSummaryValues(
                summary = fullSummary,
                cls = "TextView",
                rawText = rawText,
                rawDesc = rawDesc,
                boundsNorm = intArrayOf(120, 220, 720, 290),
                preserveFullText = true,
            )
        )
        assertFalse(
            AgentAccessibilityService.matchesSummaryValues(
                summary = fullSummary,
                cls = "TextView",
                rawText = "T".repeat(240) + "_OTHER_TEXT",
                rawDesc = rawDesc,
                boundsNorm = intArrayOf(120, 220, 720, 290),
                preserveFullText = true,
            )
        )
        assertFalse(
            AgentAccessibilityService.matchesSummaryValues(
                summary = fullSummary,
                cls = "TextView",
                rawText = rawText,
                rawDesc = "D".repeat(200) + "_OTHER_DESC",
                boundsNorm = intArrayOf(120, 220, 720, 290),
                preserveFullText = true,
            )
        )
    }

    @Test
    fun atomicSwitchRejectsPreSwitchEnqueuedMessageConflictAndBlocksCrosstalkDuringPrepare() = runBlocking {
        val oldId = seedVerifiedPrimaryAndCustomerA(nowMs = 90_000L)
        val oldToken = WeChatIsolationController.liveEngine.currentSessionToken()
        assertTrue(oldToken > 0L)

        val host = FakeWeChatPrepareHost(initialScreen = ScreenState.CHAT_A)
        host.onBeforeSwitchOut = {
            val epoch = WeChatIsolationController.currentSessionEpoch()
            val lateChatInput = obsInput(
                chatNodes(
                    "客户甲",
                    listOf(
                        node(10, text = "你好", bounds = intArrayOf(145, 240, 480, 300)),
                        node(11, text = "刚发来的未回执消息", bounds = intArrayOf(145, 330, 560, 390)),
                    ),
                ),
                nowMs = 100_120L,
            )
            val lateDecision = WeChatIsolationController.engine.onWindowObservation(lateChatInput)
            WeChatIsolationController.onWeChatWindowEvaluated(
                windowInput = lateChatInput,
                decision = lateDecision,
                wsOnline = true,
                screenUnlocked = true,
                expectedSessionEpoch = epoch,
            )
        }
        val rejectRes = WeChatPrivateChatPreparer(WeChatIsolationController, host).prepare(prepareParams())
        assertFalse(rejectRes.ok)
        assertEquals("PENDING_LIVE_UPLOAD", rejectRes.errorCode)
        assertEquals(0, host.stoppedLiveCount)
        assertEquals(LiveReceptionStatus.ACTIVE, WeChatIsolationController.liveEngine.getStatus())
        assertEquals(oldToken, WeChatIsolationController.liveEngine.currentSessionToken())
        assertEquals(oldId, WeChatIsolationController.liveEngine.snapshotIdentity().serverVerificationId)
        assertEquals(1, WeChatIsolationController.liveEngine.getPendingCount())
        assertEquals("刚发来的未回执消息", WeChatIsolationController.liveEngine.peekAllPending().single().contentText)

        val ackGate = CompletableDeferred<Unit>()
        val flushCoordinator = LiveReceptionFlushCoordinator(
            liveEngine = WeChatIsolationController.liveEngine,
            isWsOnline = { true },
            pushLiveEvent = {
                ackGate.await()
                JSONObject().put("ok", true).put("accepted", true)
            },
            onStateSnapshot = {},
            onSessionInvalidatedByServer = {},
            onConnectionDropped = {},
        )
        val watchFlushScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val directFlushJob = watchFlushScope.launch {
                flushCoordinator.flushSession(oldToken)
            }
            var waited = 0
            while (!flushCoordinator.isFlushing() && waited < 40) {
                delay(10L)
                waited++
            }
            assertTrue(flushCoordinator.isFlushing())
            val inFlightConflict = WeChatIsolationController.prepareControlledSwitchOut(
                expectedLiveIdentity = WeChatIsolationController.liveEngine.snapshotIdentity(),
                expectedPrimaryWechatId = "wxid_primary_cs_01",
                expectedSubscriptionId = "sub_prep_1",
                expectedBindingVersion = 5,
                deviceId = "dev_prep_1",
                nowMs = 100_200L,
                reasonZh = "test",
                isExternalUploadInFlight = { flushCoordinator.isFlushing() },
                stopLiveLoop = {},
            )
            assertFalse(inFlightConflict.ok)
            assertEquals("PENDING_LIVE_UPLOAD", inFlightConflict.errorCode)
            ackGate.complete(Unit)
            withTimeout(2_000L) { directFlushJob.join() }
            assertEquals(0, WeChatIsolationController.liveEngine.getPendingCount())
            assertFalse(flushCoordinator.isFlushing())
        } finally {
            watchFlushScope.cancel()
        }

        val staleEpoch = WeChatIsolationController.currentSessionEpoch()
        val stalePrePrepareInput = obsInput(
            chatNodes(
                "客户甲",
                listOf(
                    node(10, text = "你好", bounds = intArrayOf(145, 240, 480, 300)),
                    node(11, text = "切换期间旧回调串接", bounds = intArrayOf(145, 330, 620, 390)),
                ),
            ),
            nowMs = 100_260L,
        )
        val stalePrePrepareDec = WeChatIsolationController.engine.onWindowObservation(stalePrePrepareInput)
        val host2 = FakeWeChatPrepareHost(initialScreen = ScreenState.CHAT_A)
        host2.nowMs = 100_300L
        host2.onStepCapture = { s ->
            if (s == ScreenState.CHAT_B) {
                WeChatIsolationController.onWeChatWindowEvaluated(
                    windowInput = stalePrePrepareInput,
                    decision = stalePrePrepareDec,
                    wsOnline = true,
                    screenUnlocked = true,
                    expectedSessionEpoch = staleEpoch,
                )
            }
        }
        val switchOk = WeChatPrivateChatPreparer(WeChatIsolationController, host2).prepare(prepareParams())
        assertTrue(switchOk.errorCode, switchOk.ok)
        assertEquals("cv_srv_new_b", switchOk.contactVerificationId)
        assertEquals(0, WeChatIsolationController.liveEngine.getPendingCount())
        assertEquals("wxid_lin_b_99", WeChatIsolationController.liveEngine.snapshotIdentity().stableContactId)

        val staleAfterPrepareInput = obsInput(
            chatNodes(
                "客户甲",
                listOf(
                    node(10, text = "你好", bounds = intArrayOf(145, 240, 480, 300)),
                    node(11, text = "切换后延迟到达的旧回调", bounds = intArrayOf(145, 330, 640, 390)),
                ),
            ),
            nowMs = 100_900L,
        )
        val staleAfterDec = WeChatIsolationController.engine.onWindowObservation(staleAfterPrepareInput)
        WeChatIsolationController.onWeChatWindowEvaluated(
            windowInput = staleAfterPrepareInput,
            decision = staleAfterDec,
            wsOnline = true,
            screenUnlocked = true,
            expectedSessionEpoch = staleEpoch,
        )
        assertEquals(0, WeChatIsolationController.liveEngine.getPendingCount())
        assertEquals(LiveReceptionStatus.ACTIVE, WeChatIsolationController.liveEngine.getStatus())
        assertEquals("wxid_lin_b_99", WeChatIsolationController.liveEngine.snapshotIdentity().stableContactId)
    }

    @Test
    fun serverReceiptFixed900sCannotExtendForeverAndRejectsReuseWhenMarginLowOrExpired() = runBlocking {
        WeChatIsolationController.engine.updateConfig(
            WeChatIsolationController.engine.getConfig().copy(serverContactVerificationTtlMs = 900_000L)
        )
        val t0 = 90_000L
        val oldId = seedVerifiedPrimaryAndCustomerA(nowMs = t0)
        val confirmAt = t0 + 250L

        for (step in 1..13) {
            val activeNow = confirmAt + step * 60_000L
            val tickInput = obsInput(
                chatNodes("客户甲", listOf(node(10, text = "你好", bounds = intArrayOf(145, 240, 480, 300)))),
                nowMs = activeNow,
            )
            val tickDec = WeChatIsolationController.engine.onWindowObservation(tickInput)
            assertTrue(tickDec.allowed)
            val activeSess = WeChatIsolationController.engine.getActiveVerifiedContact(activeNow)
            assertNotNull(activeSess)
            assertEquals(oldId, activeSess!!.serverVerificationId)
        }

        val lowMarginNow = confirmAt + 850_000L
        var ackSeq = 0
        val hostLowMargin = FakeWeChatPrepareHost(
            initialScreen = ScreenState.CHAT_A,
            targetNameB = "客户甲",
            targetWechatIdB = "wxid_cust_a_01",
            pushAckHandler = { _, _ ->
                ackSeq++
                JSONObject()
                    .put("ok", true)
                    .put("accepted", true)
                    .put("contact_verification_id", if (ackSeq == 1) oldId else "cv_refreshed_a_2")
                    .put("subscription_id", "sub_prep_1")
                    .put("binding_version", 5)
            },
        )
        hostLowMargin.nowMs = lowMarginNow - 50L
        val sameIdRejected = WeChatPrivateChatPreparer(WeChatIsolationController, hostLowMargin).prepare(
            prepareParams(
                stableContactId = "wxid_cust_a_01",
                displayName = "客户甲",
                role = "customer",
            )
        )
        assertFalse(sameIdRejected.ok)
        assertEquals("STALE_CONTACT_VERIFICATION_ID", sameIdRejected.errorCode)
        assertEquals(1, hostLowMargin.stoppedLiveCount)

        seedVerifiedPrimaryAndCustomerA(nowMs = lowMarginNow + 1_000L)
        val confirm2 = lowMarginNow + 1_250L
        for (step in 1..13) {
            val tickInput = obsInput(
                chatNodes("客户甲", listOf(node(10, text = "你好", bounds = intArrayOf(145, 240, 480, 300)))),
                nowMs = confirm2 + step * 60_000L,
            )
            assertTrue(WeChatIsolationController.engine.onWindowObservation(tickInput).allowed)
        }
        val hostReverify = FakeWeChatPrepareHost(
            initialScreen = ScreenState.CHAT_A,
            targetNameB = "客户甲",
            targetWechatIdB = "wxid_cust_a_01",
            pushAckHandler = { _, _ ->
                JSONObject()
                    .put("ok", true)
                    .put("accepted", true)
                    .put("contact_verification_id", "cv_refreshed_a_2")
                    .put("subscription_id", "sub_prep_1")
                    .put("binding_version", 5)
            },
        )
        hostReverify.nowMs = confirm2 + 850_000L - 50L
        val reverifyOk = WeChatPrivateChatPreparer(WeChatIsolationController, hostReverify).prepare(
            prepareParams(
                stableContactId = "wxid_cust_a_01",
                displayName = "客户甲",
                role = "customer",
            )
        )
        assertTrue(reverifyOk.errorCode, reverifyOk.ok)
        assertEquals("cv_refreshed_a_2", reverifyOk.contactVerificationId)
        assertEquals(1, hostReverify.stoppedLiveCount)

        val confirm3 = WeChatIsolationController.engine.getActiveVerifiedContact(hostReverify.nowMs + 10L)!!.serverVerifiedAtMs
        for (step in 1..14) {
            val activeNow = confirm3 + step * 60_000L
            assertTrue(
                WeChatIsolationController.engine.onWindowObservation(
                    obsInput(
                        chatNodes("客户甲", listOf(node(10, text = "你好", bounds = intArrayOf(145, 240, 480, 300)))),
                        nowMs = activeNow,
                    )
                ).allowed
            )
            assertNotNull(WeChatIsolationController.engine.getActiveVerifiedContact(activeNow))
        }
        val at900 = confirm3 + 900_000L
        val hostExpired = FakeWeChatPrepareHost(
            initialScreen = ScreenState.CHAT_A,
            targetNameB = "客户甲",
            targetWechatIdB = "wxid_cust_a_01",
        )
        hostExpired.nowMs = at900
        val expiredRes = WeChatPrivateChatPreparer(WeChatIsolationController, hostExpired).prepare(
            prepareParams(
                stableContactId = "wxid_cust_a_01",
                displayName = "客户甲",
                role = "customer",
            )
        )
        assertFalse(expiredRes.ok)
        assertEquals("CONTROLLED_CHAT_REQUIRED", expiredRes.errorCode)
        assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(at900 + 50L))
    }

    @Test
    fun unfocusedHandwrittenDraftStopsSwitchOutEnterAndReuseEvenWhenTextEqualsHintUnlessShowingHint() = runBlocking {
        seedVerifiedPrimaryAndCustomerA(nowMs = 90_000L)

        val hostSwitchDraft = FakeWeChatPrepareHost(initialScreen = ScreenState.CHAT_A).apply {
            imeVisible = false
            focusedEditable = false
            chatAInputText = "输入消息"
            chatAInputHint = "输入消息"
            chatAInputFlags = listOf("editable")
        }
        val switchDraftRes = WeChatPrivateChatPreparer(WeChatIsolationController, hostSwitchDraft).prepare(prepareParams())
        assertFalse(switchDraftRes.ok)
        assertEquals("USER_INPUT_ACTIVE", switchDraftRes.errorCode)
        assertEquals(0, hostSwitchDraft.stoppedLiveCount)

        val reuseDraftRes = WeChatPrivateChatPreparer(WeChatIsolationController, hostSwitchDraft).prepare(
            prepareParams(stableContactId = "wxid_cust_a_01", displayName = "客户甲")
        )
        assertFalse(reuseDraftRes.ok)
        assertEquals("USER_INPUT_ACTIVE", reuseDraftRes.errorCode)

        val hostEnterDraft = FakeWeChatPrepareHost(initialScreen = ScreenState.CHAT_A).apply {
            nowMs = hostSwitchDraft.nowMs + 100L
            imeVisible = false
            focusedEditable = false
            chatAInputText = "输入消息"
            chatAInputHint = "输入消息"
            chatAInputFlags = listOf("editable", "showing_hint")
            chatBInputText = "未发送草稿"
            chatBInputHint = "输入消息"
            chatBInputFlags = listOf("editable")
        }
        val enterDraftRes = WeChatPrivateChatPreparer(WeChatIsolationController, hostEnterDraft).prepare(prepareParams())
        assertFalse(enterDraftRes.ok)
        assertEquals("USER_INPUT_ACTIVE", enterDraftRes.errorCode)
        assertEquals(1, hostEnterDraft.stoppedLiveCount)

        seedVerifiedPrimaryAndCustomerA(nowMs = hostEnterDraft.nowMs + 100L)
        val hostShowingHintAllowed = FakeWeChatPrepareHost(initialScreen = ScreenState.CHAT_A).apply {
            nowMs = hostEnterDraft.nowMs + 400L
            imeVisible = false
            focusedEditable = false
            chatAInputText = "输入消息"
            chatAInputHint = "输入消息"
            chatAInputFlags = listOf("editable", "showing_hint")
            chatBInputText = "输入消息"
            chatBInputHint = "输入消息"
            chatBInputFlags = listOf("editable", "showing_hint")
        }
        val reuseAllowedRes = WeChatPrivateChatPreparer(WeChatIsolationController, hostShowingHintAllowed).prepare(
            prepareParams(stableContactId = "wxid_cust_a_01", displayName = "客户甲").put("resume_only", true)
        )
        assertTrue(reuseAllowedRes.errorCode, reuseAllowedRes.ok)

        val switchAllowedRes = WeChatPrivateChatPreparer(WeChatIsolationController, hostShowingHintAllowed).prepare(prepareParams())
        assertTrue(switchAllowedRes.errorCode, switchAllowedRes.ok)
        assertEquals("cv_srv_new_b", switchAllowedRes.contactVerificationId)
    }

    @Test
    fun ocrSoleWindowHelpersDistinguishTransientJitterAndHardStops() {
        val valid = VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 42,
            isFocused = true,
            isActive = true,
            isDialog = false,
            rootReadable = true,
            osWindowUserMatchPrimary = true,
        )
        assertNull(WeChatPrivateChatPreparer.classifyOcrSoleWindowFailure(listOf(valid)))
        assertFalse(WeChatPrivateChatPreparer.isTransientOcrWindowJitter(listOf(valid)))

        // Empty list or momentary focus/active/rootReadable/windowId wobble counts as transient jitter.
        assertTrue(WeChatPrivateChatPreparer.isTransientOcrWindowJitter(emptyList()))
        assertEquals("WECHAT_SOURCE_UNKNOWN", WeChatPrivateChatPreparer.classifyOcrSoleWindowFailure(emptyList()))

        val unfocused = valid.copy(isFocused = false)
        assertTrue(WeChatPrivateChatPreparer.isTransientOcrWindowJitter(listOf(unfocused)))
        assertEquals("WECHAT_SOURCE_UNKNOWN", WeChatPrivateChatPreparer.classifyOcrSoleWindowFailure(listOf(unfocused)))

        val unreadable = valid.copy(rootReadable = false)
        assertTrue(WeChatPrivateChatPreparer.isTransientOcrWindowJitter(listOf(unreadable)))
        assertEquals("WECHAT_SOURCE_UNKNOWN", WeChatPrivateChatPreparer.classifyOcrSoleWindowFailure(listOf(unreadable)))

        val noWinId = valid.copy(windowId = 0)
        assertTrue(WeChatPrivateChatPreparer.isTransientOcrWindowJitter(listOf(noWinId)))
        assertEquals("WECHAT_SOURCE_UNKNOWN", WeChatPrivateChatPreparer.classifyOcrSoleWindowFailure(listOf(noWinId)))

        // Hard safety stops must NEVER be treated as transient jitter and must return exact codes (not LIVE_RECEPTION_NOT_ACTIVE).
        val dialog = valid.copy(isDialog = true)
        assertFalse(WeChatPrivateChatPreparer.isTransientOcrWindowJitter(listOf(dialog)))
        assertEquals("DIALOG_ACTIVE", WeChatPrivateChatPreparer.classifyOcrSoleWindowFailure(listOf(dialog)))

        val cloneUser = valid.copy(osWindowUserMatchPrimary = false)
        assertFalse(WeChatPrivateChatPreparer.isTransientOcrWindowJitter(listOf(cloneUser)))
        assertEquals("CLONE_WINDOW_FORBIDDEN", WeChatPrivateChatPreparer.classifyOcrSoleWindowFailure(listOf(cloneUser)))

        val cloneTitle = valid.copy(windowTitle = "微信 (分身)")
        assertFalse(WeChatPrivateChatPreparer.isTransientOcrWindowJitter(listOf(cloneTitle)))
        assertEquals("CLONE_WINDOW_FORBIDDEN", WeChatPrivateChatPreparer.classifyOcrSoleWindowFailure(listOf(cloneTitle)))

        val wrongPkg = valid.copy(pkg = "com.android.settings")
        assertFalse(WeChatPrivateChatPreparer.isTransientOcrWindowJitter(listOf(wrongPkg)))
        assertEquals("NOT_IN_WECHAT", WeChatPrivateChatPreparer.classifyOcrSoleWindowFailure(listOf(wrongPkg)))

        val multiWin = listOf(valid, valid.copy(windowId = 43))
        assertFalse(WeChatPrivateChatPreparer.isTransientOcrWindowJitter(multiWin))
        assertEquals("WECHAT_SOURCE_UNKNOWN", WeChatPrivateChatPreparer.classifyOcrSoleWindowFailure(multiWin))
    }
}
