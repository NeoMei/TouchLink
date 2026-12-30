package com.touchlink.android.exec

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.touchlink.android.a11y.DropOutcome
import com.touchlink.android.a11y.NodeSelector
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.a11y.UiTreeSnapshot
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.wechat.ContactVerificationRole
import com.touchlink.android.wechat.VisibleWindowMeta
import com.touchlink.android.wechat.WECHAT_PACKAGE
import com.touchlink.android.wechat.WeChatGuardEngine
import com.touchlink.android.wechat.WeChatIsolationConfig
import com.touchlink.android.wechat.WindowObservationInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HybridActionRouterIsolationTest {

    private class FakeA11yNode(
        override val isPassword: Boolean = false,
        override val text: String = "",
        override val isShowingHintText: Boolean = false,
    ) : A11yNodeHandle {
        var performActionCalls = 0
        var clickUpTreeCalls = 0
        var readback = true
        val dropped = mutableListOf<String>()
        var dropOutcome = DropOutcome.UNSUPPORTED
        var liveText = if (isShowingHintText) "" else text
        override fun verifyLiveTextMatches(expectedText: String) = readback || liveText == expectedText
        override suspend fun dropText(text: String, target: UiTreeSnapshot, guard: () -> Boolean): DropOutcome {
            if (!guard()) return DropOutcome.CHANGED
            dropped.add(text)
            return dropOutcome
        }
        var setTextCalls = 0
        val setTexts = mutableListOf<String>()
        var imeEnterCalls = 0
        var lastActionId = -1
        var recycled = false
        var onPerformAction: ((Int, Bundle?) -> Boolean)? = null
        var onClickUpTree: ((Int) -> Boolean)? = null

        override fun performAction(actionId: Int, arguments: Bundle?): Boolean {
            performActionCalls++
            lastActionId = actionId
            return onPerformAction?.invoke(actionId, arguments) ?: true
        }

        override fun performClickUpTree(actionId: Int): Boolean {
            clickUpTreeCalls++
            lastActionId = actionId
            return onClickUpTree?.invoke(actionId) ?: true
        }

        override fun setNodeText(text: String): Boolean {
            setTextCalls++
            setTexts.add(text)
            return true
        }

        override fun performImeEnter(): Boolean {
            imeEnterCalls++
            return true
        }

        override fun recycle() {
            recycled = true
        }
    }

    private class FakeA11yBridge : A11yBridge, RouterA11yBridge {
        var available = true
        var pkg = WECHAT_PACKAGE
        var matchedNode: FakeA11yNode? = null
        var matchedSummary: UiNodeSummary? = UiNodeSummary(
            id = 1,
            cls = "Button",
            res = "btn_send",
            text = "发送",
            desc = "",
            bounds = intArrayOf(800, 880, 960, 960),
            flags = listOf("clickable"),
        )
        var focusedEditable: FakeA11yNode? = null

        var imeResult: Boolean? = false
        val imeTexts = mutableListOf<String>()
        override suspend fun commitTextViaInputMethod(text: String, clearFirst: Boolean, submit: Boolean): Boolean? {
            imeTexts.add(text)
            return imeResult
        }
        var lastPoints = emptyList<TouchPoint>()
        var cached: UiTreeSnapshot? = null
        override fun getCachedSnapshot(snapshotId: String?) = cached
        var tapCalls = 0
        var doubleTapCalls = 0
        var swipeCalls = 0
        var trajectoryCalls = 0
        var dragCalls = 0
        var pinchCalls = 0
        var globalActionCalls = 0
        var uiTreeCalls = 0
        var waitSettledCalls = 0

        var onDispatchTap: (() -> Boolean)? = null
        var onDispatchTrajectory: (() -> Boolean)? = null
        var onWaitForUiSettled: (suspend () -> Unit)? = null
        var onCaptureUiTree: (() -> UiTreeSnapshot?)? = null
        var eventsToReturn: List<String> = emptyList()

        fun totalDispatches(): Int {
            val nodeCalls = (matchedNode?.performActionCalls ?: 0) +
                (matchedNode?.clickUpTreeCalls ?: 0) +
                (matchedNode?.setTextCalls ?: 0) +
                (matchedNode?.imeEnterCalls ?: 0) +
                (focusedEditable?.performActionCalls ?: 0) +
                (focusedEditable?.imeEnterCalls ?: 0)
            return tapCalls + doubleTapCalls + swipeCalls + trajectoryCalls +
                dragCalls + pinchCalls + globalActionCalls + nodeCalls
        }

        override fun isAvailable(): Boolean = available

        override fun hasService(): Boolean = available

        override fun currentPackage(): String = pkg

        override fun findMatchingNode(selector: NodeSelector, snapshotId: String?): Pair<A11yNodeHandle?, UiNodeSummary?> {
            return matchedNode to matchedSummary
        }

        override fun findFocusedEditableNode(): A11yNodeHandle? = focusedEditable

        override suspend fun dispatchNormTap(
            normX: Int,
            normY: Int,
            durationMs: Long,
            slipPxX: Float,
            slipPxY: Float,
        ): Boolean {
            tapCalls++
            return onDispatchTap?.invoke() ?: true
        }

        override suspend fun dispatchNormDoubleTap(
            normX: Int,
            normY: Int,
            dwellMs: Long,
            gapMs: Long,
            secondOffsetPxX: Float,
            secondOffsetPxY: Float,
        ): Boolean {
            doubleTapCalls++
            return true
        }

        override suspend fun dispatchNormSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
            swipeCalls++
            return true
        }

        override suspend fun dispatchNormTrajectory(points: List<TouchPoint>): Boolean {
            lastPoints = points
            trajectoryCalls++
            return onDispatchTrajectory?.invoke() ?: true
        }

        override suspend fun dispatchNormDrag(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long, dragMs: Long): Boolean {
            dragCalls++
            return true
        }

        override suspend fun dispatchNormPinch(cx: Int, cy: Int, zoomIn: Boolean, durationMs: Long): Boolean {
            pinchCalls++
            return true
        }

        override fun performGlobalNamedAction(act: String): Boolean {
            globalActionCalls++
            return true
        }

        override fun captureUiTree(maxNodes: Int, updateCache: Boolean): UiTreeSnapshot? {
            uiTreeCalls++
            onCaptureUiTree?.let { return it() }
            return UiTreeSnapshot(
                tsMs = 1000L,
                pkg = pkg,
                activity = ".ui.LauncherUI",
                screenW = 1080,
                screenH = 2400,
                treeHash = "hash_static",
                nodes = listOf(
                    UiNodeSummary(1, "TextView", "", "林女士", "", intArrayOf(300, 60, 700, 120), emptyList())
                ),
                snapshotId = "snap_$uiTreeCalls",
            )
        }

        override suspend fun waitForUiSettled(minWaitMs: Long, quietMs: Long, maxWaitMs: Long) {
            waitSettledCalls++
            onWaitForUiSettled?.invoke()
        }

        override fun eventsSince(sinceMs: Long): List<String> = eventsToReturn

        override fun resolveSelectorCenter(
            selObj: JSONObject,
            humanize: HumanizeMode,
            snapshotId: String?,
        ): Pair<Int, Int>? = matchedSummary?.centerNorm()
    }

    private class FakeEsp32Bridge : Esp32Bridge {
        var ready = true
        var disconnected = false
        var maxPayload = 512
        var displayRotation = 0
        var hasA11y = false
        var hardwareTextBlockReason: String? = null
        val sentCommands = ArrayList<String>()
        var clipWriteCount = 0
        var clipClearCount = 0
        var a11yTapCount = 0
        var onFocus: (() -> Unit)? = null
        var emergencyStopCount = 0
        var onConnectOrScan: (() -> Unit)? = null
        var onSendCommand: ((String) -> String?)? = null

        override fun isReady(): Boolean = ready

        override fun isDisconnected(): Boolean = disconnected

        override fun connectOrScan() {
            onConnectOrScan?.invoke()
        }

        override fun maxPayloadBytes(): Int = maxPayload

        override suspend fun sendCommandAndWait(cmd: String, timeoutMs: Long): String? {
            sentCommands.add(cmd)
            return onSendCommand?.invoke(cmd) ?: """{"ok":true}"""
        }

        override fun sendEmergencyStopWithRetry() {
            emergencyStopCount++
        }

        override fun getDisplayRotationDegrees(): Int = displayRotation

        override fun hasA11yService(): Boolean = hasA11y
        override fun checkHardwareTextTarget(requireInputConnection: Boolean): String? =
            if (hasA11y) hardwareTextBlockReason else null

        override suspend fun dispatchA11yNormTap(
            normX: Int,
            normY: Int,
            durationMs: Long,
            slipPxX: Float,
            slipPxY: Float,
        ): Boolean {
            a11yTapCount++
            onFocus?.invoke()
            return true
        }

        var canReadClipboard = true
        override val pasteClipboard = object : PasteClipboard {
            private var owner: String? = null
            override suspend fun canCheckOwnership(): Boolean = canReadClipboard
            override suspend fun writeIfEmpty(label: String, text: String): Boolean {
                owner = label
                clipWriteCount++
                return true
            }
            override suspend fun owns(label: String) = owner == label
            override suspend fun clearIfOwned(label: String) {
                if (owner == label) {
                    owner = null
                    clipClearCount++
                }
            }
        }
    }

    private class FakeIntentBridge : IntentBridge {
        var launchAppCalls = 0
        var openUriCalls = 0
        var clipSetCalls = 0
        var wakeCalls = 0
        var installedPackages = mutableSetOf(WECHAT_PACKAGE, "com.android.settings")
        var onBeforeClipboardWrite: (() -> Unit)? = null
        var onLaunchApp: ((String, String, Boolean) -> Boolean)? = null

        fun totalMutatingCalls(): Int = launchAppCalls + openUriCalls + clipSetCalls

        override fun getLaunchableApps(forceRefresh: Boolean): List<InstalledAppInfo> =
            installedPackages.map { InstalledAppInfo(it, it) }

        override fun isPackageInstalled(pkg: String): Boolean = pkg in installedPackages

        override fun launchApp(resolvedPkg: String, activity: String, isWeChatPrimary: Boolean): Boolean {
            launchAppCalls++
            return onLaunchApp?.invoke(resolvedPkg, activity, isWeChatPrimary) ?: isWeChatPrimary
        }

        override fun openUri(uriStr: String, pkg: String) {
            openUriCalls++
        }

        override suspend fun setClipboard(text: String, beforeWriteCheck: () -> ExecResult?): ExecResult? {
            onBeforeClipboardWrite?.invoke()
            beforeWriteCheck()?.let { return it }
            clipSetCalls++
            return null
        }

        override suspend fun getClipboard(): String = ""

        override fun wakeScreen(): Boolean {
            wakeCalls++
            return true
        }
    }

    private data class Harness(
        val engine: WeChatGuardEngine,
        val a11yBridge: FakeA11yBridge,
        val esp32Bridge: FakeEsp32Bridge,
        val intentBridge: FakeIntentBridge,
        val router: HybridActionRouter,
        val a11yExecutor: A11yExecutor,
        val esp32Executor: Esp32Executor,
        val intentExecutor: IntentExecutor,
        var livePkg: String = WECHAT_PACKAGE,
        var liveWinTitle: String = "微信",
        var liveWinId: Int = 41,
        var screenLocked: Boolean = false,
        var nowMs: Long = 20_000L,
    )

    private fun node(
        id: Int,
        text: String = "",
        hint: String = "",
        cls: String = "TextView",
        bounds: IntArray = intArrayOf(100, 200, 700, 280),
        flags: List<String> = emptyList(),
    ) = UiNodeSummary(
        id = id,
        cls = cls,
        res = "",
        text = text,
        desc = "",
        bounds = bounds,
        flags = flags,
        hint = hint,
    )

    private fun meNodes(wechatId: String): List<UiNodeSummary> = listOf(
        node(1, text = "客服A", bounds = intArrayOf(220, 140, 620, 200)),
        node(2, text = "微信号：$wechatId", bounds = intArrayOf(220, 220, 760, 275)),
        node(3, text = "服务", bounds = intArrayOf(120, 420, 900, 500)),
        node(4, text = "设置", bounds = intArrayOf(120, 800, 900, 880)),
    )

    private fun chatNodes(title: String, msg: String = "你好"): List<UiNodeSummary> = listOf(
        node(1, text = title, bounds = intArrayOf(300, 60, 700, 120)),
        node(2, text = msg, bounds = intArrayOf(145, 240, 560, 310)),
        node(3, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
        node(4, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
    )

    private fun profileNodes(title: String, wechatId: String): List<UiNodeSummary> = listOf(
        node(1, text = title, bounds = intArrayOf(260, 140, 740, 200)),
        node(2, text = "微信号：$wechatId", bounds = intArrayOf(260, 270, 820, 320)),
        node(3, text = "发消息", bounds = intArrayOf(200, 780, 800, 860)),
    )

    private fun createHarness(verifyPrimary: Boolean = true, verifyContact: Boolean = false): Harness {
        val engine = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                csSlot = "primary",
                boundAccountName = "客服A",
                boundWechatId = "wxid_cs_primary",
                subscriptionId = "sub_1",
                bindingVersion = 1,
            )
        )
        val a11yBridge = FakeA11yBridge()
        val esp32Bridge = FakeEsp32Bridge()
        val intentBridge = FakeIntentBridge()
        lateinit var harness: Harness
        val guard = ActionIsolationGuard(
            engineProvider = { harness.engine },
            currentPkgProvider = { harness.livePkg },
            currentWindowTitleProvider = { harness.liveWinTitle },
            currentWindowIdProvider = { harness.liveWinId },
            screenLockedProvider = { harness.screenLocked },
            nowMsProvider = { harness.nowMs },
        )
        val a11yExecutor = A11yExecutor(guard, a11yBridge)
        val esp32Executor = Esp32Executor(guard, esp32Bridge, ensureReadyPollDelayMs = 15L)
        val intentExecutor = IntentExecutor(guard, intentBridge)
        val router = HybridActionRouter(intentExecutor, a11yExecutor, esp32Executor, guard, a11yBridge)
        harness = Harness(
            engine = engine,
            a11yBridge = a11yBridge,
            esp32Bridge = esp32Bridge,
            intentBridge = intentBridge,
            router = router,
            a11yExecutor = a11yExecutor,
            esp32Executor = esp32Executor,
            intentExecutor = intentExecutor,
        )
        if (verifyPrimary) {
            engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = ".ui.LauncherUI",
                    windowId = 41,
                    nodeCount = 4,
                    nodes = meNodes("wxid_cs_primary"),
                    nowMs = harness.nowMs,
                )
            )
        }
        if (verifyContact) {
            engine.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "林女士", nowMs = harness.nowMs)
            engine.stepContactVerification(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = ".ui.LauncherUI",
                    windowId = 41,
                    nodeCount = 4,
                    nodes = meNodes("wxid_cs_primary"),
                    nowMs = harness.nowMs + 10L,
                )
            )
            engine.stepContactVerification(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = ".ui.LauncherUI",
                    windowId = 41,
                    nodeCount = 4,
                    nodes = chatNodes("林女士"),
                    nowMs = harness.nowMs + 20L,
                )
            )
            val res = engine.stepContactVerification(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = ".plugin.profile.ui.ContactInfoUI",
                    windowId = 41,
                    nodeCount = 3,
                    nodes = profileNodes("林女士", "wxid_lin_1"),
                    nowMs = harness.nowMs + 30L,
                )
            )
            assertTrue(res.ok)
            engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = ".ui.LauncherUI",
                    windowId = 41,
                    nodeCount = 4,
                    nodes = chatNodes("林女士"),
                    nowMs = harness.nowMs + 40L,
                )
            )
            harness.nowMs += 50L
        }
        return harness
    }

    private fun switchToCloneB(h: Harness, typing: Boolean = false) {
        h.livePkg = WECHAT_PACKAGE
        h.liveWinTitle = "微信(分身)"
        h.liveWinId = 9991
        h.engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowTitle = "微信(分身)",
                windowId = 9991,
                nodeCount = 4,
                imeVisible = typing,
                hasFocusedEditable = typing,
                nodes = chatNodes("经理内部群", "经理私聊草稿"),
                nowMs = h.nowMs + 100L,
            )
        )
    }

    @Test
    fun switchToCloneDuringPreDelayAbortsWithZeroExecutionsAndZeroFallbacks() = runBlocking {
        val h = createHarness(verifyPrimary = true, verifyContact = true)
        h.a11yBridge.matchedNode = FakeA11yNode()
        val action = JSONObject()
            .put("type", "click_node")
            .put("selector", JSONObject().put("text", "发送"))
            .put("expected_stable_contact_id", "wxid_lin_1")
            .put("require_verified_stable_contact", true)
        val policy = ExecPolicy(
            executor = "auto",
            fallback = "esp32",
            humanize = HumanizeMode.NATURAL,
            jitterMinMs = 80L,
            jitterMaxMs = 80L,
        )

        val job = launch {
            kotlinx.coroutines.delay(20L)
            switchToCloneB(h, typing = true)
        }
        val res = h.router.execute(action, policy)
        job.join()

        assertFalse(res.ok)
        assertEquals("local", res.executorActual)
        assertEquals("MANAGER_CLONE_INPUT_ACTIVE", res.errorCode)
        assertEquals(0, h.a11yBridge.totalDispatches())
        assertEquals(0, h.esp32Bridge.sentCommands.size)
        assertEquals(0, h.intentBridge.totalMutatingCalls())
    }

    @Test
    fun switchFromNonWeChatToCloneDuringPreDelayBlocksOpenAppAndTap() = runBlocking {
        val h = createHarness(verifyPrimary = false)
        h.livePkg = "com.android.settings"
        h.liveWinTitle = "Settings"
        h.liveWinId = 10
        h.engine.onForegroundOrWindowChanged("com.android.settings", nowMs = h.nowMs)

        val openAction = JSONObject().put("type", "open_app").put("package", WECHAT_PACKAGE)
        val policy = ExecPolicy(executor = "auto", fallback = "esp32", humanize = HumanizeMode.OFF, jitterMinMs = 60L, jitterMaxMs = 60L)

        val job = launch {
            kotlinx.coroutines.delay(15L)
            switchToCloneB(h, typing = false)
        }
        val res = h.router.execute(openAction, policy)
        job.join()

        assertFalse(res.ok)
        assertEquals("local", res.executorActual)
        assertEquals("CLONE_WINDOW_FORBIDDEN", res.errorCode)
        assertEquals(0, h.intentBridge.totalMutatingCalls())
        assertEquals(0, h.a11yBridge.totalDispatches())
        assertEquals(0, h.esp32Bridge.sentCommands.size)
    }

    @Test
    fun accountSwitchConfigChangeContactMismatchAndLockDuringPreDelayAllRejectWithZeroExecutions() = runBlocking {
        val action = JSONObject().put("type", "tap_coord").put("x", 500).put("y", 500)
        val policy = ExecPolicy(executor = "auto", fallback = "esp32", humanize = HumanizeMode.OFF, jitterMinMs = 60L, jitterMaxMs = 60L)

        val hAcct = createHarness(verifyPrimary = true)
        val j1 = launch {
            kotlinx.coroutines.delay(15L)
            hAcct.engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = ".ui.LauncherUI",
                    windowId = 41,
                    nodeCount = 4,
                    nodes = meNodes("wxid_other_user"),
                    nowMs = hAcct.nowMs + 50L,
                )
            )
        }
        val r1 = hAcct.router.execute(action, policy)
        j1.join()
        assertFalse(r1.ok)
        assertEquals("IN_APP_ACCOUNT_SWITCHED", r1.errorCode)
        assertEquals(0, hAcct.a11yBridge.totalDispatches())
        assertEquals(0, hAcct.esp32Bridge.sentCommands.size)

        val hCfg = createHarness(verifyPrimary = true)
        val j2 = launch {
            kotlinx.coroutines.delay(15L)
            hCfg.engine.updateConfig(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    csSlot = "primary",
                    boundAccountName = "客服B",
                    boundWechatId = "wxid_cs_secondary",
                    subscriptionId = "sub_2",
                    bindingVersion = 2,
                )
            )
        }
        val r2 = hCfg.router.execute(action, policy)
        j2.join()
        assertFalse(r2.ok)
        assertEquals("WECHAT_CONFIG_CHANGED", r2.errorCode)
        assertEquals(0, hCfg.a11yBridge.totalDispatches())
        assertEquals(0, hCfg.esp32Bridge.sentCommands.size)

        val hContact = createHarness(verifyPrimary = true, verifyContact = true)
        val j3 = launch {
            kotlinx.coroutines.delay(15L)
            hContact.engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = ".ui.LauncherUI",
                    windowId = 41,
                    nodeCount = 4,
                    nodes = chatNodes("张先生"),
                    nowMs = hContact.nowMs + 50L,
                )
            )
        }
        val r3 = hContact.router.execute(action, policy)
        j3.join()
        assertFalse(r3.ok)
        assertEquals("STABLE_CONTACT_UNVERIFIED", r3.errorCode)
        assertEquals(0, hContact.a11yBridge.totalDispatches())
        assertEquals(0, hContact.esp32Bridge.sentCommands.size)

        val hLock = createHarness(verifyPrimary = true)
        val j4 = launch {
            kotlinx.coroutines.delay(15L)
            hLock.screenLocked = true
        }
        val r4 = hLock.router.execute(action, policy)
        j4.join()
        assertFalse(r4.ok)
        assertEquals("SCREEN_LOCKED", r4.errorCode)
        assertEquals(0, hLock.a11yBridge.totalDispatches())
        assertEquals(0, hLock.esp32Bridge.sentCommands.size)
    }

    @Test
    fun stealthEnsureReadyCloneSwitchBlocksBleAndDoesNotFallThroughToA11y() = runBlocking {
        val h = createHarness(verifyPrimary = true)
        h.a11yBridge.matchedNode = FakeA11yNode()
        h.esp32Bridge.ready = false
        h.esp32Bridge.disconnected = false
        h.esp32Bridge.onConnectOrScan = null

        val espReadyBridge = FakeEsp32Bridge().apply {
            ready = true
        }
        var pollCount = 0
        val delayedBridge = object : Esp32Bridge by espReadyBridge {
            override fun isReady(): Boolean {
                pollCount++
                if (pollCount == 1) return true
                if (pollCount == 2) return false
                if (pollCount >= 4) {
                    switchToCloneB(h)
                    return true
                }
                return false
            }
        }
        val espExec = Esp32Executor(
            ActionIsolationGuard(
                engineProvider = { h.engine },
                currentPkgProvider = { h.livePkg },
                currentWindowTitleProvider = { h.liveWinTitle },
                currentWindowIdProvider = { h.liveWinId },
                screenLockedProvider = { h.screenLocked },
                nowMsProvider = { h.nowMs },
            ),
            delayedBridge,
            ensureReadyPollDelayMs = 10L,
        )
        val guard = ActionIsolationGuard(
            engineProvider = { h.engine },
            currentPkgProvider = { h.livePkg },
            currentWindowTitleProvider = { h.liveWinTitle },
            currentWindowIdProvider = { h.liveWinId },
            screenLockedProvider = { h.screenLocked },
            nowMsProvider = { h.nowMs },
        )
        val router = HybridActionRouter(h.intentExecutor, h.a11yExecutor, espExec, guard, h.a11yBridge)
        val res = router.execute(
            JSONObject().put("type", "tap_coord").put("x", 500).put("y", 500),
            ExecPolicy(executor = "auto", fallback = "esp32", humanize = HumanizeMode.STEALTH, jitterMinMs = 0L, jitterMaxMs = 0L),
        )

        assertFalse(res.ok)
        assertEquals("local", res.executorActual)
        assertEquals("CLONE_WINDOW_FORBIDDEN", res.errorCode)
        assertEquals(0, espReadyBridge.sentCommands.size)
        assertEquals(0, h.a11yBridge.totalDispatches())
    }

    @Test
    fun stealthNormalFailureReverifiesBeforeFallingThroughToA11y() = runBlocking {
        val h = createHarness(verifyPrimary = true)
        h.a11yBridge.matchedNode = FakeA11yNode()
        h.esp32Bridge.ready = true
        h.esp32Bridge.onSendCommand = {
            switchToCloneB(h)
            """{"ok":false}"""
        }

        val res = h.router.execute(
            JSONObject().put("type", "tap_coord").put("x", 500).put("y", 500),
            ExecPolicy(executor = "auto", fallback = "esp32", humanize = HumanizeMode.STEALTH, jitterMinMs = 0L, jitterMaxMs = 0L),
        )

        assertFalse(res.ok)
        assertEquals("CLONE_WINDOW_FORBIDDEN", res.errorCode)
        assertEquals(1, h.esp32Bridge.sentCommands.size)
        assertEquals(0, h.a11yBridge.totalDispatches())
    }

    @Test
    fun l2FailureBlocksStep3Esp32FallbackWhenSwitchedToCloneDuringL2() = runBlocking {
        val h = createHarness(verifyPrimary = true)
        h.esp32Bridge.ready = true
        h.a11yBridge.matchedNode = null
        h.a11yBridge.matchedSummary = null
        h.a11yBridge.onDispatchTap = {
            switchToCloneB(h)
            false
        }

        val res = h.router.execute(
            JSONObject().put("type", "tap_coord").put("x", 500).put("y", 500),
            ExecPolicy(executor = "auto", fallback = "esp32", humanize = HumanizeMode.NATURAL, verifyChange = false, jitterMinMs = 0L, jitterMaxMs = 0L),
        )

        assertFalse(res.ok)
        assertEquals("local", res.executorActual)
        assertEquals("CLONE_WINDOW_FORBIDDEN", res.errorCode)
        assertEquals(1, h.a11yBridge.tapCalls)
        assertEquals(0, h.esp32Bridge.sentCommands.size)
    }

    @Test
    fun l2NoUiChangeFallbackToEsp32IsBlockedWhenSwitchedToCloneDuringWaitForUiSettled() = runBlocking {
        val h = createHarness(verifyPrimary = true)
        h.esp32Bridge.ready = true
        val btn = FakeA11yNode().apply {
            onClickUpTree = { true }
        }
        h.a11yBridge.matchedNode = btn
        h.a11yBridge.eventsToReturn = emptyList()
        h.a11yBridge.onWaitForUiSettled = {
            switchToCloneB(h)
        }

        val res = h.router.execute(
            JSONObject().put("type", "click_node").put("selector", JSONObject().put("text", "发送")),
            ExecPolicy(executor = "auto", fallback = "esp32", humanize = HumanizeMode.NATURAL, verifyChange = true, idempotent = true, jitterMinMs = 0L, jitterMaxMs = 0L),
        )

        assertFalse(res.ok)
        assertEquals("local", res.executorActual)
        assertEquals("CLONE_WINDOW_FORBIDDEN", res.errorCode)
        assertEquals(0, h.esp32Bridge.sentCommands.size)
    }

    @Test
    fun l2ExpectNotMetFallbackToEsp32IsBlockedWhenSwitchedToCloneDuringVerifyExpect() = runBlocking {
        val h = createHarness(verifyPrimary = true)
        h.esp32Bridge.ready = true
        h.a11yBridge.matchedNode = FakeA11yNode()
        var captureCalls = 0
        h.a11yBridge.onCaptureUiTree = {
            captureCalls++
            if (captureCalls >= 2) {
                switchToCloneB(h)
            }
            UiTreeSnapshot(
                tsMs = 1000L,
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                screenW = 1080,
                screenH = 2400,
                treeHash = "same_hash",
                nodes = listOf(
                    UiNodeSummary(1, "TextView", "", "林女士", "", intArrayOf(300, 60, 700, 120), emptyList())
                ),
                snapshotId = "s$captureCalls",
            )
        }

        val res = h.router.execute(
            JSONObject().put("type", "tap_coord").put("x", 500).put("y", 500),
            ExecPolicy(
                executor = "auto",
                fallback = "esp32",
                humanize = HumanizeMode.OFF,
                idempotent = true,
                expect = JSONObject().put("type", "ui_changed").put("timeout_ms", 250L),
                jitterMinMs = 0L,
                jitterMaxMs = 0L,
            ),
        )

        assertFalse(res.ok)
        assertEquals("local", res.executorActual)
        assertEquals("CLONE_WINDOW_FORBIDDEN", res.errorCode)
        assertEquals(0, h.esp32Bridge.sentCommands.size)
    }

    @Test
    fun internalRetriesAndMultiStepDelaysInA11yAndEsp32AndIntentBlockOnCloneSwitch() = runBlocking {
        val h1 = createHarness(verifyPrimary = true)
        val clickNode = FakeA11yNode()
        h1.a11yBridge.matchedNode = clickNode
        h1.a11yBridge.onDispatchTap = {
            switchToCloneB(h1)
            false
        }
        val r1 = h1.router.execute(
            JSONObject().put("type", "click_node").put("selector", JSONObject().put("text", "发送")),
            ExecPolicy(executor = "auto", fallback = "esp32", humanize = HumanizeMode.NATURAL, verifyChange = false, jitterMinMs = 0L, jitterMaxMs = 0L),
        )
        assertFalse(r1.ok)
        assertEquals("CLONE_WINDOW_FORBIDDEN", r1.errorCode)
        assertEquals("dispatched_unverified", r1.effectiveDeliveryState())
        assertEquals(1, h1.a11yBridge.tapCalls)
        assertEquals(0, clickNode.clickUpTreeCalls)
        assertEquals(0, h1.esp32Bridge.sentCommands.size)

        val h2 = createHarness(verifyPrimary = true)
        val nonHumanNode = FakeA11yNode().apply {
            onClickUpTree = {
                switchToCloneB(h2)
                false
            }
        }
        h2.a11yBridge.matchedNode = nonHumanNode
        // A cancelled gesture may already have landed. Never issue a second ACTION_CLICK.
        h2.a11yBridge.onDispatchTap = { false }
        val r2 = h2.router.execute(
            JSONObject().put("type", "click_node").put("selector", JSONObject().put("text", "发送")),
            ExecPolicy(executor = "auto", fallback = "esp32", humanize = HumanizeMode.OFF, verifyChange = false, jitterMinMs = 0L, jitterMaxMs = 0L),
        )
        assertFalse(r2.ok)
        assertEquals("dispatched_unverified", r2.effectiveDeliveryState())
        assertEquals("unsafe", r2.effectiveRetryDisposition())
        assertEquals(0, nonHumanNode.clickUpTreeCalls)
        assertEquals(1, h2.a11yBridge.tapCalls)
        assertEquals(0, h2.esp32Bridge.sentCommands.size)

        val h3 = createHarness(verifyPrimary = true)
        val editNode = FakeA11yNode(text = "old")
        h3.a11yBridge.matchedNode = editNode
        h3.a11yBridge.onDispatchTap = {
            switchToCloneB(h3)
            true
        }
        val r3 = h3.router.execute(
            JSONObject().put("type", "set_text").put("text", "隐私回复内容").put("clear_first", true).put("submit", true),
            ExecPolicy(executor = "auto", fallback = "esp32", humanize = HumanizeMode.NATURAL, jitterMinMs = 0L, jitterMaxMs = 0L),
        )
        assertFalse(r3.ok)
        assertEquals("CLONE_WINDOW_FORBIDDEN", r3.errorCode)
        assertEquals(1, h3.a11yBridge.tapCalls)
        assertEquals(0, editNode.performActionCalls)
        assertEquals(0, editNode.setTextCalls)
        assertEquals(0, editNode.imeEnterCalls)
        assertEquals(0, h3.esp32Bridge.sentCommands.size)
        assertTrue(AgentRuntime.logs.value.none { it.message.contains("隐私回复内容") })

        val h4 = createHarness(verifyPrimary = true)
        val scrollNode = FakeA11yNode().apply {
            onPerformAction = { _, _ ->
                switchToCloneB(h4)
                false
            }
        }
        h4.a11yBridge.matchedNode = scrollNode
        val r4 = h4.router.execute(
            JSONObject().put("type", "scroll_node").put("direction", "down"),
            ExecPolicy(executor = "auto", fallback = "esp32", humanize = HumanizeMode.OFF, jitterMinMs = 0L, jitterMaxMs = 0L),
        )
        assertFalse(r4.ok)
        assertEquals("CLONE_WINDOW_FORBIDDEN", r4.errorCode)
        assertEquals(1, scrollNode.performActionCalls)
        assertEquals(0, h4.a11yBridge.trajectoryCalls)
        assertEquals(0, h4.esp32Bridge.sentCommands.size)

        val h5 = createHarness(verifyPrimary = true)
        h5.esp32Bridge.onSendCommand = { cmd ->
            if (cmd.contains("touch_stream")) {
                switchToCloneB(h5)
                """{"ok":false}"""
            } else {
                """{"ok":true}"""
            }
        }
        val r5 = h5.router.execute(
            JSONObject().put("type", "esp_swipe").put("x1", 500).put("y1", 700).put("x2", 500).put("y2", 300),
            ExecPolicy(executor = "esp32", humanize = HumanizeMode.OFF, jitterMinMs = 0L, jitterMaxMs = 0L),
        )
        assertFalse(r5.ok)
        assertEquals("CLONE_WINDOW_FORBIDDEN", r5.errorCode)
        assertEquals(1, h5.esp32Bridge.sentCommands.size)
        assertTrue(h5.esp32Bridge.sentCommands.single().contains("touch_stream"))

        val h6 = createHarness(verifyPrimary = true)
        h6.esp32Bridge.onSendCommand = { cmd ->
            if (cmd.contains("tap_abs")) {
                switchToCloneB(h6)
            }
            """{"ok":true}"""
        }
        val r6 = h6.router.execute(
            JSONObject().put("type", "esp_paste_text").put("x", 300).put("y", 900).put("text", "secret").put("clear_first", true).put("submit", true),
            ExecPolicy(executor = "esp32", humanize = HumanizeMode.NATURAL, jitterMinMs = 0L, jitterMaxMs = 0L),
        )
        assertFalse(r6.ok)
        assertEquals("CLONE_WINDOW_FORBIDDEN", r6.errorCode)
        assertEquals(1, h6.esp32Bridge.sentCommands.size)
        assertTrue(h6.esp32Bridge.sentCommands.single().contains("tap_abs"))
        assertEquals(0, h6.esp32Bridge.clipWriteCount)

        val h7 = createHarness(verifyPrimary = true)
        h7.intentBridge.onBeforeClipboardWrite = {
            switchToCloneB(h7)
        }
        val r7 = h7.router.execute(
            JSONObject().put("type", "clipboard_set").put("text", "私聊敏感消息"),
            ExecPolicy(executor = "intent", humanize = HumanizeMode.OFF, jitterMinMs = 0L, jitterMaxMs = 0L),
        )
        assertFalse(r7.ok)
        assertEquals("CLONE_WINDOW_FORBIDDEN", r7.errorCode)
        assertEquals(0, h7.intentBridge.clipSetCalls)
    }

    @Test
    fun optionalNodeTimeoutCanContinueWithoutReportingInput() = runBlocking {
        val h = sandbox()
        val runner = BatchRunner(h.router, ObservationCollector(android.app.Application(), null))
        val wait = JSONObject().put("type", "wait_node").put("timeout_ms", 300)
            .put("selector", JSONObject().put("text", "absent"))
        val result = runner.executeBatch(JSONObject().put("return_final_observe", false)
            .put("policy", JSONObject().put("humanize", "off"))
            .put("steps", JSONArray().put(JSONObject().put("action", wait).put("on_fail", "continue"))
                .put(JSONObject(wait.toString()).put("state", "disappear"))))
        assertFalse(result.getBoolean("ok"))
        assertEquals(2, result.getInt("executed_steps"))
        assertEquals("not_dispatched", result.getString("delivery_state"))
        assertEquals("safe", result.getString("retry_disposition"))
        assertTrue(h.esp32Bridge.sentCommands.isEmpty())
    }

    @Test
    fun batchRunnerAbortsImmediatelyOnIsolationRejectionEvenWhenStopOnErrorFalse() = runBlocking {
        val h = createHarness(verifyPrimary = true)
        val batchRunner = BatchRunner(h.router, ObservationCollector(android.app.Application(), null))
        val steps = JSONArray()
            .put(
                JSONObject()
                    .put("action", JSONObject().put("type", "tap_coord").put("x", 400).put("y", 500))
                    .put("on_fail", "continue")
            )
            .put(
                JSONObject()
                    .put("action", JSONObject().put("type", "tap_coord").put("x", 600).put("y", 500))
                    .put("on_fail", "continue")
            )
        val params = JSONObject()
            .put("steps", steps)
            .put("stop_on_error", false)
            .put("return_final_observe", false)
            .put("policy", JSONObject().put("executor", "auto").put("fallback", "esp32").put("humanize", "off").put("human_jitter_ms", JSONArray().put(50).put(50)))

        val job = launch {
            kotlinx.coroutines.delay(15L)
            switchToCloneB(h)
        }
        val batchRes = batchRunner.executeBatch(params)
        job.join()

        assertFalse(batchRes.getBoolean("ok"))
        assertEquals(1, batchRes.getInt("executed_steps"))
        assertEquals("CLONE_WINDOW_FORBIDDEN", batchRes.getString("error_code"))
        assertEquals(0, h.a11yBridge.totalDispatches())
        assertEquals(0, h.esp32Bridge.sentCommands.size)
    }

    @Test
    fun normalPrimaryOperationsAndConcurrentServerConfirmPreserveOriginalBehavior() = runBlocking {
        val h = createHarness(verifyPrimary = true, verifyContact = true)
        val localVerId = h.engine.getActiveVerifiedContact(h.nowMs)!!.verificationId
        val editNode = FakeA11yNode(text = "draft")
        h.a11yBridge.matchedNode = editNode
        h.a11yBridge.eventsToReturn = listOf("VIEW_TEXT_CHANGED")

        val gate = CompletableDeferred<Unit>()
        val job = launch {
            kotlinx.coroutines.delay(15L)
            h.engine.confirmServerContactVerification(
                localVerificationId = localVerId,
                serverVerificationId = "srv_ver_1",
                subscriptionId = "sub_1",
                bindingVersion = 1,
            )
            gate.complete(Unit)
        }
        val setRes = h.router.execute(
            JSONObject()
                .put("type", "set_text")
                .put("text", "正常回复")
                .put("clear_first", true)
                .put("expected_stable_contact_id", "wxid_lin_1")
                .put("require_verified_stable_contact", true),
            ExecPolicy(executor = "auto", fallback = "esp32", humanize = HumanizeMode.NATURAL, jitterMinMs = 50L, jitterMaxMs = 50L),
        )
        job.join()
        assertTrue(gate.isCompleted)
        assertTrue(setRes.ok)
        assertEquals("a11y", setRes.executorActual)
        assertEquals(1, h.a11yBridge.tapCalls)
        assertEquals(2, editNode.setTextCalls)
        assertEquals(0, h.esp32Bridge.sentCommands.size)

        val hFallback = createHarness(verifyPrimary = true)
        val btn = FakeA11yNode().apply {
            onClickUpTree = { true }
        }
        hFallback.a11yBridge.matchedNode = btn
        hFallback.a11yBridge.eventsToReturn = emptyList()
        val fbRes = hFallback.router.execute(
            JSONObject().put("type", "click_node").put("selector", JSONObject().put("text", "发送")),
            ExecPolicy(executor = "auto", fallback = "esp32", humanize = HumanizeMode.NATURAL, verifyChange = true, verifyWaitMs = 100L, settleWaitMs = 200L, idempotent = true, jitterMinMs = 0L, jitterMaxMs = 0L),
        )
        assertTrue(fbRes.ok)
        assertEquals("a11y", fbRes.executorActual)
        assertEquals("dispatched_unverified", fbRes.effectiveDeliveryState())
        assertEquals("unsafe", fbRes.effectiveRetryDisposition())
        assertEquals(0, hFallback.esp32Bridge.sentCommands.size)

        val waitRes = h.router.execute(
            JSONObject().put("type", "wait").put("ms", 50L),
            ExecPolicy(humanize = HumanizeMode.OFF, jitterMinMs = 0L, jitterMaxMs = 0L),
        )
        assertTrue(waitRes.ok)
        assertEquals("local", waitRes.executorActual)

        val hNonWechat = createHarness(verifyPrimary = false)
        hNonWechat.livePkg = "com.android.settings"
        hNonWechat.liveWinTitle = "Settings"
        hNonWechat.liveWinId = 10
        hNonWechat.engine.onForegroundOrWindowChanged("com.android.settings", nowMs = hNonWechat.nowMs)
        val openRes = hNonWechat.router.execute(
            JSONObject().put("type", "open_app").put("package", WECHAT_PACKAGE),
            ExecPolicy(executor = "auto", humanize = HumanizeMode.OFF, jitterMinMs = 0L, jitterMaxMs = 0L),
        )
        assertTrue(openRes.ok)
        assertEquals("intent", openRes.executorActual)
        assertEquals(1, hNonWechat.intentBridge.launchAppCalls)
    }

    @Test
    fun actionGuardBlocksSplitScreenCloneWeChatUnderNonWeChatTopWindow() = runBlocking {
        val h = createHarness(verifyPrimary = false)
        h.livePkg = "com.android.settings"
        h.liveWinTitle = "设置"
        h.liveWinId = 10
        h.engine.onForegroundOrWindowChanged("com.android.settings", nowMs = h.nowMs)

        var visibleWindows = listOf(
            VisibleWindowMeta(pkg = "com.android.settings", windowTitle = "设置", windowId = 10, zOrder = 0),
            VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信(分身)", windowId = 999, zOrder = 1),
        )
        val guard = ActionIsolationGuard(
            engineProvider = { h.engine },
            currentPkgProvider = { h.livePkg },
            currentWindowTitleProvider = { h.liveWinTitle },
            currentWindowIdProvider = { h.liveWinId },
            screenLockedProvider = { h.screenLocked },
            nowMsProvider = { h.nowMs },
            visibleWindowsProvider = { visibleWindows },
        )
        val router = HybridActionRouter(
            intentExecutor = IntentExecutor(guard, h.intentBridge),
            a11yExecutor = A11yExecutor(guard, h.a11yBridge),
            esp32Executor = Esp32Executor(guard, h.esp32Bridge),
            guard = guard,
            bridge = h.a11yBridge,
        )

        val blocked = router.execute(
            JSONObject().put("type", "tap_coord").put("x", 500).put("y", 500),
            ExecPolicy(executor = "auto", humanize = HumanizeMode.OFF, jitterMinMs = 0L, jitterMaxMs = 0L),
        )
        assertFalse(blocked.ok)
        assertEquals("CLONE_WINDOW_FORBIDDEN", blocked.errorCode)
        assertEquals(0, h.a11yBridge.totalDispatches())
        assertEquals(0, h.esp32Bridge.sentCommands.size)

        visibleWindows = listOf(
            VisibleWindowMeta(pkg = "com.android.settings", windowTitle = "设置", windowId = 10, zOrder = 0),
        )
        val okNonWechat = router.execute(
            JSONObject().put("type", "tap_coord").put("x", 500).put("y", 500),
            ExecPolicy(executor = "auto", humanize = HumanizeMode.OFF, jitterMinMs = 0L, jitterMaxMs = 0L),
        )
        assertTrue(okNonWechat.ok)
    }

    @Test
    fun setTextRespectsShowingHintAndRawWhitespaceDraftConsistency() = runBlocking {
        val h = createHarness(verifyPrimary = true, verifyContact = true)
        val policy = ExecPolicy(executor = "a11y", fallback = "none", humanize = HumanizeMode.OFF, jitterMinMs = 0L, jitterMaxMs = 0L)

        val hintClearNode = FakeA11yNode(text = "输入消息", isShowingHintText = true)
        h.a11yBridge.matchedNode = hintClearNode
        val resHintClear = h.router.execute(
            JSONObject()
                .put("type", "set_text")
                .put("text", "新回复")
                .put("clear_first", true)
                .put("expected_stable_contact_id", "wxid_lin_1")
                .put("require_verified_stable_contact", true),
            policy,
        )
        assertTrue(resHintClear.ok)
        assertEquals(listOf("新回复"), hintClearNode.setTexts)

        val hintAppendNode = FakeA11yNode(text = "输入消息", isShowingHintText = true)
        h.a11yBridge.matchedNode = hintAppendNode
        val resHintAppend = h.router.execute(
            JSONObject()
                .put("type", "set_text")
                .put("text", "新回复")
                .put("clear_first", false)
                .put("append", true)
                .put("expected_stable_contact_id", "wxid_lin_1")
                .put("require_verified_stable_contact", true),
            policy,
        )
        assertTrue(resHintAppend.ok)
        assertEquals(listOf("新回复"), hintAppendNode.setTexts)

        val sameTextDraftNode = FakeA11yNode(text = "输入消息", isShowingHintText = false)
        h.a11yBridge.matchedNode = sameTextDraftNode
        val resSameClear = h.router.execute(
            JSONObject()
                .put("type", "set_text")
                .put("text", "新回复")
                .put("clear_first", true)
                .put("expected_stable_contact_id", "wxid_lin_1")
                .put("require_verified_stable_contact", true),
            policy,
        )
        assertTrue(resSameClear.ok)
        assertEquals(listOf("", "新回复"), sameTextDraftNode.setTexts)

        val wsDraftClearNode = FakeA11yNode(text = " \n ", isShowingHintText = false)
        h.a11yBridge.matchedNode = wsDraftClearNode
        val resWsClear = h.router.execute(
            JSONObject()
                .put("type", "set_text")
                .put("text", "新回复")
                .put("clear_first", true)
                .put("expected_stable_contact_id", "wxid_lin_1")
                .put("require_verified_stable_contact", true),
            policy,
        )
        assertTrue(resWsClear.ok)
        assertEquals(listOf("", "新回复"), wsDraftClearNode.setTexts)

        val wsDraftAppendNode = FakeA11yNode(text = " \n ", isShowingHintText = false)
        h.a11yBridge.matchedNode = wsDraftAppendNode
        val resWsAppend = h.router.execute(
            JSONObject()
                .put("type", "set_text")
                .put("text", "新回复")
                .put("clear_first", false)
                .put("append", true)
                .put("expected_stable_contact_id", "wxid_lin_1")
                .put("require_verified_stable_contact", true),
            policy,
        )
        assertTrue(resWsAppend.ok)
        assertEquals(listOf(" \n 新回复"), wsDraftAppendNode.setTexts)
    }

    @Test
    fun verifiedSendRoutingPolicyRejectsHardwareExecutorWhenRequired() {
        assertTrue(
            VerifiedSendRoutingPolicy.shouldRejectHardwareExecutor(
                requireVerifiedStable = true,
                type = "set_text",
                policyExecutor = "esp32",
            )
        )
        assertTrue(
            VerifiedSendRoutingPolicy.shouldRejectHardwareExecutor(
                requireVerifiedStable = true,
                type = "esp_paste_text",
                policyExecutor = "auto",
            )
        )
        assertTrue(
            VerifiedSendRoutingPolicy.shouldRejectHardwareExecutor(
                requireVerifiedStable = true,
                type = "esp_tap",
                policyExecutor = "a11y",
            )
        )

        // Normal a11y sessions send require_verified_stable_contact=true with policy.executor="auto".
        assertFalse(
            VerifiedSendRoutingPolicy.shouldRejectHardwareExecutor(
                requireVerifiedStable = true,
                type = "set_text",
                policyExecutor = "auto",
            )
        )
        assertFalse(
            VerifiedSendRoutingPolicy.shouldRejectHardwareExecutor(
                requireVerifiedStable = true,
                type = "tap",
                policyExecutor = "a11y",
            )
        )
        assertFalse(
            VerifiedSendRoutingPolicy.shouldRejectHardwareExecutor(
                requireVerifiedStable = false,
                type = "esp_paste_text",
                policyExecutor = "esp32",
            )
        )
    }

    @Test
    fun verifiedSendRoutingPolicyOcrContextAndTypeAllowlist() {
        assertTrue(VerifiedSendRoutingPolicy.isOcrControlledContext(true, true, false))
        assertTrue(VerifiedSendRoutingPolicy.isOcrControlledContext(true, false, true))
        assertTrue(VerifiedSendRoutingPolicy.isOcrControlledContext(true, true, true))
        assertFalse(VerifiedSendRoutingPolicy.isOcrControlledContext(true, false, false))
        assertFalse(VerifiedSendRoutingPolicy.isOcrControlledContext(false, true, true))

        assertTrue(VerifiedSendRoutingPolicy.isSupportedOcrControlledType("set_text"))
        assertTrue(VerifiedSendRoutingPolicy.isSupportedOcrControlledType("tap"))
        assertFalse(VerifiedSendRoutingPolicy.isSupportedOcrControlledType("tap_coord"))
        assertFalse(VerifiedSendRoutingPolicy.isSupportedOcrControlledType("click_node"))
        assertFalse(VerifiedSendRoutingPolicy.isSupportedOcrControlledType("press_key"))
        assertFalse(VerifiedSendRoutingPolicy.isSupportedOcrControlledType("global_action"))
        assertFalse(VerifiedSendRoutingPolicy.isSupportedOcrControlledType("long_click_node"))
        assertFalse(VerifiedSendRoutingPolicy.isSupportedOcrControlledType("swipe_coord"))
        assertFalse(VerifiedSendRoutingPolicy.isSupportedOcrControlledType("esp_paste_text"))
        assertFalse(VerifiedSendRoutingPolicy.isSupportedOcrControlledType(""))

        assertFalse(VerifiedSendRoutingPolicy.isSendRegionTap("tap", 300))
        assertTrue(VerifiedSendRoutingPolicy.isSendRegionTap("tap", 948))
        assertTrue(VerifiedSendRoutingPolicy.isSendRegionTap("tap", 480))
        assertFalse(VerifiedSendRoutingPolicy.isSendRegionTap("tap", 479))
        assertFalse(VerifiedSendRoutingPolicy.isSendRegionTap("tap", -1))
        assertFalse(VerifiedSendRoutingPolicy.isSendRegionTap("click_node", 948))

        assertTrue(VerifiedSendRoutingPolicy.isExplicitNonSendTapCoordinate("tap", true, 300))
        assertFalse(VerifiedSendRoutingPolicy.isExplicitNonSendTapCoordinate("tap", true, 948))
        assertFalse(VerifiedSendRoutingPolicy.isExplicitNonSendTapCoordinate("tap", false, -1))
    }

    @Test
    fun requireVerifiedStableRejectsEspActionsAndForcedEsp32PolicyWithoutEspCommands() = runBlocking {
        val h = createHarness(verifyPrimary = true, verifyContact = true)
        h.esp32Bridge.ready = true
        val policyAuto = ExecPolicy(
            executor = "auto",
            fallback = "esp32",
            humanize = HumanizeMode.OFF,
            jitterMinMs = 0L,
            jitterMaxMs = 0L,
        )

        val espPaste = h.router.execute(
            JSONObject()
                .put("type", "esp_paste_text")
                .put("text", "blocked paste")
                .put("x", 300)
                .put("y", 900)
                .put("expected_stable_contact_id", "wxid_lin_1")
                .put("require_verified_stable_contact", true),
            policyAuto,
        )
        assertFalse(espPaste.ok)
        assertEquals("local", espPaste.executorActual)
        assertEquals("VERIFIED_SEND_ACTION_REJECTED", espPaste.errorCode)
        assertTrue(h.esp32Bridge.sentCommands.isEmpty())
        assertEquals(0, h.esp32Bridge.clipWriteCount)
        assertEquals(0, h.a11yBridge.totalDispatches())

        val forcedEspPolicy = ExecPolicy(
            executor = "esp32",
            fallback = "esp32",
            humanize = HumanizeMode.OFF,
            jitterMinMs = 0L,
            jitterMaxMs = 0L,
        )
        val forcedSetText = h.router.execute(
            JSONObject()
                .put("type", "set_text")
                .put("text", "blocked set_text")
                .put("expected_stable_contact_id", "wxid_lin_1")
                .put("require_verified_stable_contact", true),
            forcedEspPolicy,
        )
        assertFalse(forcedSetText.ok)
        assertEquals("local", forcedSetText.executorActual)
        assertEquals("VERIFIED_SEND_ACTION_REJECTED", forcedSetText.errorCode)
        assertTrue(h.esp32Bridge.sentCommands.isEmpty())
        assertEquals(0, h.esp32Bridge.clipWriteCount)
        assertEquals(0, h.a11yBridge.totalDispatches())
    }
    @Test
    fun nonOcrVerifiedStableRejectsEspFallbackWhenA11yUnavailableOrFailedAndMarksIsolation() = runBlocking {
        val policy = ExecPolicy(
            executor = "auto",
            fallback = "esp32",
            humanize = HumanizeMode.OFF,
            jitterMinMs = 0L,
            jitterMaxMs = 0L,
        )

        // 1. A11y unavailable -> must NOT fall back to ESP32, returns VERIFIED_SEND_ACTION_REJECTED (a11y).
        val hOff = createHarness(verifyPrimary = true, verifyContact = true)
        hOff.a11yBridge.available = false
        hOff.esp32Bridge.ready = true
        val rOffSet = hOff.router.execute(
            JSONObject()
                .put("type", "set_text")
                .put("text", "草稿")
                .put("expected_stable_contact_id", "wxid_lin_1")
                .put("require_verified_stable_contact", true),
            policy,
        )
        assertFalse(rOffSet.ok)
        assertEquals("VERIFIED_SEND_ACTION_REJECTED", rOffSet.errorCode)
        assertTrue(hOff.esp32Bridge.sentCommands.isEmpty())
        assertEquals(0, hOff.esp32Bridge.clipWriteCount)

        val rOffTap = hOff.router.execute(
            JSONObject()
                .put("type", "tap")
                .put("x", 930)
                .put("y", 900)
                .put("expected_stable_contact_id", "wxid_lin_1")
                .put("require_verified_stable_contact", true),
            policy,
        )
        assertFalse(rOffTap.ok)
        assertEquals("VERIFIED_SEND_ACTION_REJECTED", rOffTap.errorCode)
        assertTrue(hOff.esp32Bridge.sentCommands.isEmpty())

        // ActionIsolationGuard.isBlockedResult must treat VERIFIED_SEND_ACTION_REJECTED as blocked
        // both when executorActual="local" and when it came from "a11y".
        assertTrue(
            ActionIsolationGuard.isBlockedResult(
                ExecResult(false, "local", errorCode = "VERIFIED_SEND_ACTION_REJECTED"),
            ),
        )
        assertTrue(
            ActionIsolationGuard.isBlockedResult(
                ExecResult(false, "a11y", errorCode = "VERIFIED_SEND_ACTION_REJECTED"),
            ),
        )
        assertTrue(
            ActionIsolationGuard.isBlockedResult(
                ExecResult(false, "ocr_verified", errorCode = "VERIFIED_SEND_ACTION_REJECTED"),
            ),
        )

        // 2. Non-OCR session where guard rejects or A11y fails: guard-blocked tap never reaches ESP32.
        val hBlocked = createHarness(verifyPrimary = true, verifyContact = false)
        hBlocked.esp32Bridge.ready = true
        val rGuardBlocked = hBlocked.router.execute(
            JSONObject()
                .put("type", "tap")
                .put("x", 930)
                .put("y", 900)
                .put("expected_stable_contact_id", "wxid_not_verified")
                .put("require_verified_stable_contact", true),
            policy,
        )
        assertFalse(rGuardBlocked.ok)
        assertEquals(0, hBlocked.esp32Bridge.sentCommands.size)
        assertTrue(hBlocked.esp32Bridge.sentCommands.isEmpty())
        assertEquals(0, hBlocked.esp32Bridge.clipWriteCount)

        // 3. Pure policy helper checks for routing fallbacks.
        assertFalse(VerifiedSendRoutingPolicy.canRouteToEsp32Fallback(true, "esp32"))
        assertTrue(VerifiedSendRoutingPolicy.canRouteToEsp32Fallback(false, "esp32"))
        assertFalse(VerifiedSendRoutingPolicy.canUseStealthEsp32(true, HumanizeMode.STEALTH, "auto"))
    }

    @Test
    fun openAppReusesVerifiedPrimaryWeChatWithoutTriggeringChooserAndReportsExplicitErrorCodes() = runBlocking {
        val policy = ExecPolicy(
            executor = "auto",
            fallback = "esp32",
            humanize = HumanizeMode.OFF,
            jitterMinMs = 0L,
            jitterMaxMs = 0L,
        )

        // 1. Primary WeChat is already verified and in the foreground -> open_app reuses foreground window with zero launchApp calls!
        val hForeground = createHarness(verifyPrimary = true, verifyContact = true)
        val rReuse = hForeground.router.execute(
            JSONObject().put("type", "open_app").put("package", WECHAT_PACKAGE).put("clone_slot", "primary"),
            policy,
        )
        assertTrue(rReuse.ok)
        assertEquals("intent", rReuse.executorActual)
        assertEquals(0, hForeground.intentBridge.launchAppCalls)

        // 2. When not in WeChat and primary launch fails in dual-WeChat mode -> returns explicit WECHAT_OPEN_APP_FAILED / DUAL_WECHAT_LAUNCH_BLOCKED (never null errorCode / ACTION_FAILED!)
        val hFail = createHarness(verifyPrimary = false)
        hFail.livePkg = "com.android.launcher"
        hFail.liveWinTitle = "Launcher"
        hFail.liveWinId = 12
        hFail.engine.onForegroundOrWindowChanged("com.android.launcher", nowMs = hFail.nowMs)
        hFail.intentBridge.onLaunchApp = { _, _, _ ->
            throw IllegalStateException("DUAL_WECHAT_LAUNCH_BLOCKED: multi-app resolver blocked")
        }
        val rBlocked = hFail.router.execute(
            JSONObject().put("type", "open_app").put("package", WECHAT_PACKAGE).put("clone_slot", "primary"),
            policy,
        )
        assertFalse(rBlocked.ok)
        assertEquals("DUAL_WECHAT_LAUNCH_BLOCKED", rBlocked.errorCode)

        hFail.intentBridge.onLaunchApp = { _, _, _ ->
            throw SecurityException("LauncherApps startMainActivity denied")
        }
        val rDenied = hFail.router.execute(
            JSONObject().put("type", "open_app").put("package", WECHAT_PACKAGE).put("clone_slot", "primary"),
            policy,
        )
        assertFalse(rDenied.ok)
        assertEquals("WECHAT_OPEN_APP_FAILED", rDenied.errorCode)
    }

    private fun sandbox(): Harness = createHarness(verifyPrimary = false).apply {
        livePkg = "test.shop"
        liveWinTitle = "Catalog"
        a11yBridge.pkg = livePkg
        engine.onWindowObservation(WindowObservationInput(
            pkg = livePkg, activity = liveWinTitle, windowId = liveWinId, nodeCount = 1,
            nodes = listOf(node(1, "测试列表")), nowMs = nowMs,
        ))
    }

    @Test
    fun thirdPartyChineseEditorUsesOnlyOneSuccessfulTier() = runBlocking {
        val value = "茉莉花茶🍵"
        val edit = JSONObject().put("type", "set_text").put("text", value)
        for (tier in listOf("set_text", "a11y_ime", "a11y_drop", "unverified", "password")) {
            val h = sandbox()
            val field = FakeA11yNode(isPassword = tier == "password").apply {
                readback = tier == "set_text"
                dropOutcome = DropOutcome.VERIFIED
            }
            h.a11yBridge.matchedNode = field
            h.a11yBridge.imeResult = when (tier) {
                "a11y_ime" -> true
                "unverified" -> null
                else -> false
            }
            val result = h.router.execute(edit, ExecPolicy(humanize = HumanizeMode.OFF))
            assertEquals(tier, tier !in listOf("unverified", "password"), result.ok)
            if (result.ok) assertTrue(result.detail.contains(tier))
            assertEquals(if (tier == "password") emptyList() else listOf(value), field.setTexts)
            assertEquals(if (tier in listOf("set_text", "password")) emptyList() else listOf(value), h.a11yBridge.imeTexts)
            assertEquals(if (tier == "a11y_drop") listOf(value) else emptyList(), field.dropped)
            assertTrue(h.esp32Bridge.sentCommands.isEmpty())
            assertTrue(field.recycled)
        }
        val h = sandbox()
        h.a11yBridge.matchedSummary = null
        h.a11yBridge.imeResult = true
        val focused = h.router.execute(edit.put("x", 300).put("y", 250), ExecPolicy(jitterMinMs = 1, jitterMaxMs = 1))
        assertTrue(focused.ok)
        assertEquals(1, h.a11yBridge.tapCalls)
        assertEquals(listOf(value), h.a11yBridge.imeTexts)
        assertEquals(0, h.esp32Bridge.clipWriteCount)
        assertTrue(AgentRuntime.logs.value.none { it.message.contains(value) })
    }

    @Test
    fun unsupportedEditorStopsTheBatchWithoutPasteOrHardware() = runBlocking {
        val h = sandbox()
        val field = FakeA11yNode().apply { readback = false }
        h.a11yBridge.matchedNode = field
        val batch = BatchRunner(h.router, ObservationCollector(android.app.Application(), null))
        val result = batch.executeBatch(JSONObject()
            .put("stop_on_error", false).put("return_final_observe", false)
            .put("policy", JSONObject().put("humanize", "off"))
            .put("steps", JSONArray()
                .put(JSONObject().put("type", "set_text").put("text", "冷泡茶").put("on_fail", "continue"))
                .put(JSONObject().put("type", "wait").put("ms", 60))))
        assertFalse(result.getBoolean("ok"))
        assertEquals(1, result.getInt("executed_steps"))
        assertEquals("TEXT_DROP_STOPPED", result.getString("error_code"))
        assertTrue(h.esp32Bridge.sentCommands.isEmpty())
        assertEquals(0, h.esp32Bridge.clipWriteCount)
    }

    @Test
    fun thirdPartyUnsupportedDropCannotEraseOrRetry() = runBlocking {
        val h = sandbox()
        val editor = FakeA11yNode().apply {
            readback = false
            dropOutcome = DropOutcome.UNSUPPORTED
        }
        h.a11yBridge.matchedNode = editor
        h.a11yBridge.imeResult = false
        val edit = JSONObject().put("type", "set_text").put("text", "茶").put("clear_first", true)
        val result = h.router.execute(edit, ExecPolicy(humanize = HumanizeMode.OFF))
        assertFalse(result.ok)
        assertEquals("a11y_drop_unsupported", result.fallbackReason)
        assertEquals("TEXT_DROP_STOPPED", result.errorCode)
        assertEquals(listOf("茶"), editor.dropped)
        assertTrue(h.esp32Bridge.sentCommands.isEmpty())

        h.esp32Bridge.canReadClipboard = false
        val hardware = h.esp32Executor.execute(edit, humanize = HumanizeMode.OFF)
        assertFalse(hardware.ok)
        assertEquals("clipboard_unavailable", hardware.fallbackReason)
        assertEquals(0, h.esp32Bridge.clipWriteCount)
        assertTrue(h.esp32Bridge.sentCommands.isEmpty())
    }

    @Test
    fun dropNeverClearsDraftSubmitsOrRetriesAnAmbiguousEdit() = runBlocking {
        for (scenario in listOf("draft", "append", "partial", "submit", "ime_unknown")) {
            val h = sandbox()
            val original = if (scenario == "draft" || scenario == "append") "原文" else ""
            val field = FakeA11yNode(text = original).apply {
                readback = false
                dropOutcome = DropOutcome.VERIFIED
                if (scenario == "partial") liveText = "半"
            }
            h.a11yBridge.matchedNode = field
            if (scenario == "ime_unknown") h.a11yBridge.imeResult = null
            val edit = JSONObject().put("type", "set_text").put("text", "冷泡茶")
                .put("submit", scenario == "submit").put("append", scenario == "append")
                .put("clear_first", scenario != "append")
            val result = h.router.execute(edit, ExecPolicy(humanize = HumanizeMode.OFF))
            assertFalse(scenario, result.ok)
            assertTrue(field.dropped.isEmpty())
            assertEquals(listOf(if (scenario == "append") "原文冷泡茶" else "冷泡茶"), field.setTexts)
            assertEquals(0, field.imeEnterCalls)
            if (scenario == "partial") assertTrue(h.a11yBridge.imeTexts.isEmpty())
            assertTrue(h.esp32Bridge.sentCommands.isEmpty())
            assertEquals(0, h.esp32Bridge.clipWriteCount)
        }
    }

    @Test
    fun failedPostconditionNeverReplaysSuccessfulDropThroughHardware() = runBlocking {
        val h = sandbox()
        val field = FakeA11yNode().apply { readback = false; dropOutcome = DropOutcome.VERIFIED }
        h.a11yBridge.matchedNode = field
        val policy = ExecPolicy(humanize = HumanizeMode.OFF, idempotent = true,
            expect = JSONObject().put("type", "pkg_is").put("package", "absent").put("timeout_ms", 200))
        val result = h.router.execute(JSONObject().put("type", "set_text").put("text", "tea"), policy)
        assertTrue(result.ok)
        assertEquals(false, result.expectMet)
        assertEquals(listOf("tea"), field.dropped)
        assertTrue(h.esp32Bridge.sentCommands.isEmpty())
    }

    @Test
    fun uncertainDropIsTerminalEvenForStealthAndAscii() = runBlocking {
        for (outcome in listOf(DropOutcome.CHANGED, DropOutcome.BUSY, DropOutcome.UNVERIFIED, DropOutcome.INTERRUPTED)) {
            val h = sandbox()
            val field = FakeA11yNode().apply { readback = false; dropOutcome = outcome }
            h.a11yBridge.matchedNode = field
            val result = h.router.execute(JSONObject().put("type", "set_text").put("text", "tea"),
                ExecPolicy(humanize = HumanizeMode.STEALTH, jitterMinMs = 1, jitterMaxMs = 1))
            assertFalse(result.ok)
            assertEquals(outcome.reason, result.fallbackReason)
            assertEquals("TEXT_DROP_STOPPED", result.errorCode)
            assertEquals(listOf("tea"), field.dropped)
            assertTrue(h.esp32Bridge.sentCommands.isEmpty())
        }
    }

    @Test
    fun missingPostTapTreeDoesNotProveChangeOrAllowReplay() = runBlocking {
        val h = createHarness(verifyPrimary = true)
        h.a11yBridge.matchedNode = FakeA11yNode().apply { onClickUpTree = { true } }
        h.a11yBridge.onWaitForUiSettled = { h.a11yBridge.onCaptureUiTree = { null } }
        val result = h.router.execute(
            JSONObject().put("type", "click_node").put("selector", JSONObject().put("text", "fixture")),
            ExecPolicy(verifyChange = true, humanize = HumanizeMode.NATURAL, jitterMinMs = 0L, jitterMaxMs = 0L),
        )
        assertEquals("dispatched_unverified", result.effectiveDeliveryState())
        assertEquals("unsafe", result.effectiveRetryDisposition())
        assertTrue(h.esp32Bridge.sentCommands.isEmpty())
    }

    @Test
    fun rawHardwareCommandsRequireBooleanAcknowledgement() = runBlocking {
        for (type in listOf("esp_text", "esp_key", "press_key", "esp_media", "global_action")) {
            val h = sandbox()
            for (ack in listOf("bad", "{}", """{"ok": false}""", """{"ok":"true"}""")) {
                h.esp32Bridge.onSendCommand = { ack }
                val result = h.esp32Executor.execute(JSONObject().put("type", type).put("text", "fixture"))
                assertFalse(type, result.ok)
                assertEquals("dispatched_unverified", result.effectiveDeliveryState())
                assertEquals("unsafe", result.effectiveRetryDisposition())
            }
            assertEquals(type, 4, h.esp32Bridge.sentCommands.size)
        }
    }

    @Test
    fun hardwareFocusLossAndMalformedAcknowledgementsStopInput() = runBlocking {
        val h = createHarness(verifyPrimary = true)
        h.esp32Bridge.hasA11y = true
        h.esp32Bridge.onFocus = { switchToCloneB(h) }
        val result = h.esp32Executor.execute(
            JSONObject().put("type", "set_text").put("x", 450).put("y", 500).put("text", "fixture"),
            humanize = HumanizeMode.NATURAL,
        )
        assertEquals(1, h.esp32Bridge.a11yTapCount)
        assertEquals("CLONE_WINDOW_FORBIDDEN", result.errorCode)
        assertEquals("dispatched_unverified", result.effectiveDeliveryState())
        assertEquals("unsafe", result.effectiveRetryDisposition())
        assertTrue(h.esp32Bridge.sentCommands.isEmpty())

        for (ack in listOf("bad", "{}", """{"ok":false}""")) {
            val demo = sandbox()
            demo.esp32Bridge.onSendCommand = { ack }
            val swipe = demo.esp32Executor.execute(JSONObject().put("type", "esp_swipe"))
            assertFalse(swipe.ok)
            assertEquals(1, demo.esp32Bridge.sentCommands.size)
        }
    }

    @Test
    fun thirdPartyScrollBrakingDefaultsAndExplicitOptOut() = runBlocking {
        val h = sandbox()
        val act = JSONObject().put("type", "scroll_node")
        h.esp32Bridge.maxPayload = 20 // also exercise the firmware swipe fallback
        for (precise in listOf(true, false)) {
            if (!precise) act.put("precise", false)
            assertTrue(h.a11yExecutor.execute(act, HumanizeMode.NATURAL).ok)
            val pressed = h.a11yBridge.lastPoints.filter { it.down }
            assertEquals(precise, pressed.last().tMs - pressed[pressed.lastIndex - 1].tMs == 185L)
            assertTrue(h.esp32Executor.execute(act, humanize = HumanizeMode.OFF).ok)
            assertEquals(precise, JSONObject(h.esp32Bridge.sentCommands.last()).getBoolean("precise"))
        }
        h.esp32Bridge.maxPayload = 512
        act.remove("precise")
        assertTrue(h.esp32Executor.execute(act, humanize = HumanizeMode.OFF).ok)
        val pts = JSONObject(h.esp32Bridge.sentCommands.last()).getJSONArray("pts")
        assertEquals(185, pts.getJSONArray(pts.length() - 2).getInt(0))
    }

    @Test
    fun thirdPartyGateChecksLivePageAndNeverPassesOneApprovalDownABurst() = runBlocking {
        val h = sandbox()
        val snap = UiTreeSnapshot(0, h.livePkg, "checkout", 1080, 2400, "A",
            listOf(node(1, "立即支付", flags = listOf("clickable"))))
        h.a11yBridge.cached = snap
        h.a11yBridge.onCaptureUiTree = { snap.copy(treeHash = "B", nodes = emptyList()) }
        val click = JSONObject("""{"type":"click_node","selector":{"node_id":1}}""")
        val policy = ExecPolicy(humanize = HumanizeMode.OFF, approvalTreeHash = "A", safetyNet = false)
        val denied = h.router.execute(click, policy)
        assertEquals("SAFETY_GATE_BLOCKED", denied.errorCode)
        assertEquals("stale_approval", denied.data?.getString("category"))
        assertEquals(0, h.a11yBridge.totalDispatches())
        assertTrue(h.esp32Bridge.sentCommands.isEmpty())

        h.a11yBridge.onCaptureUiTree = { snap }
        val burst = JSONObject().put("burst", true).put("return_final_observe", false).put("stop_on_error", false)
            .put("policy", JSONObject().put("approval_tree_hash", "A"))
            .put("steps", JSONArray().put(click).put(click))
        val runner = BatchRunner(h.router, ObservationCollector(android.app.Application(), null))
        val result = runner.executeBatch(burst)
        assertEquals("SAFETY_GATE_BLOCKED", result.getString("error_code"))
        assertEquals(1, result.getInt("executed_steps"))
        assertEquals(0, h.a11yBridge.totalDispatches())
        assertTrue(h.esp32Bridge.sentCommands.isEmpty())

        val target = FakeA11yNode()
        h.a11yBridge.matchedNode = target
        h.a11yBridge.matchedSummary = snap.nodes.single()
        h.a11yBridge.onDispatchTap = { false }
        assertFalse(h.router.execute(click, policy).ok)
        assertEquals(1, h.a11yBridge.tapCalls)
        assertEquals(0, target.clickUpTreeCalls)
        assertTrue(h.esp32Bridge.sentCommands.isEmpty())
    }
}
