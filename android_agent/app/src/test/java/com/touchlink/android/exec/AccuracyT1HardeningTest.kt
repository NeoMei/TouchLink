package com.touchlink.android.exec

import android.os.Bundle
import com.touchlink.android.a11y.NodeResolveStatus
import com.touchlink.android.a11y.NodeSelector
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.a11y.UiTreeSnapshot
import com.touchlink.android.capture.CausalFrameGate
import com.touchlink.android.net.GenerationFence
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AccuracyT1HardeningTest {

    @Before
    fun setUp() {
        CausalFrameGate.resetForTest()
    }

    @After
    fun tearDown() {
        CausalFrameGate.resetForTest()
    }

    // ==================== TL-04: Honest Delivery & Retry Disposition ====================

    @Test
    fun `ExecResult classifies not_dispatched as safe and dispatched_unverified as unsafe`() {
        val stale = ExecResult(ok = false, executorActual = "a11y", errorCode = "STALE_REF")
        assertEquals(ExecResult.DELIVERY_NOT_DISPATCHED, stale.effectiveDeliveryState())
        assertEquals(ExecResult.RETRY_SAFE, stale.effectiveRetryDisposition())
        val staleJson = stale.toJson()
        assertEquals("not_dispatched", staleJson.optString("delivery_state"))
        assertEquals("safe", staleJson.optString("retry_disposition"))

        val unverified = ExecResult(ok = false, executorActual = "a11y", errorCode = "TEXT_EDIT_UNVERIFIED")
        assertEquals(ExecResult.DELIVERY_DISPATCHED_UNVERIFIED, unverified.effectiveDeliveryState())
        assertEquals(ExecResult.RETRY_UNSAFE, unverified.effectiveRetryDisposition())

        val verified = ExecResult(ok = true, executorActual = "a11y")
        assertEquals(ExecResult.DELIVERY_DISPATCHED_VERIFIED, verified.effectiveDeliveryState())
        assertEquals(ExecResult.RETRY_UNSAFE, verified.effectiveRetryDisposition())
    }

    @Test
    fun `HybridActionRouter refuses L2 to ESP32 fallback on non-idempotent dispatched_unverified failure`() = runBlocking {
        val fakeNode = StubT1Node()
        val fakeBridge = StubT1Bridge(
            matchedNode = fakeNode,
            matchedSummary = UiNodeSummary(1, "Button", "btn_send", "发送", "", intArrayOf(800, 880, 960, 960), listOf("clickable")),
            dispatchTapOk = false, // gesture cancelled mid-flight -> dispatched_unverified!
        )
        val fakeEsp = StubT1EspBridge()
        val router = newRouter(fakeBridge, fakeEsp)

        val res = router.execute(
            JSONObject()
                .put("type", "click_node")
                .put("selector", JSONObject().put("text", "发送")),
            ExecPolicy(
                executor = "auto",
                fallback = "esp32",
                humanize = HumanizeMode.NATURAL,
                idempotent = false,
                safetyNet = false,
                safetyMode = SafetyGate.Mode.OFF,
            ),
        )
        assertFalse(res.ok)
        assertEquals(ExecResult.DELIVERY_DISPATCHED_UNVERIFIED, res.effectiveDeliveryState())
        assertEquals(ExecResult.RETRY_UNSAFE, res.effectiveRetryDisposition())
        assertEquals(0, fakeEsp.sentCommands.size)
        assertEquals(0, fakeNode.clickUpTreeCalls)
        assertEquals(1, fakeBridge.causalCompletions.size)
    }

    // ==================== TL-05: Monotonic Generation Fence ====================

    @Test
    fun `GenerationFence rejects stale and stopped generations while accepting newer or legacy zero`() {
        val fence = GenerationFence()
        // Legacy callers omitting generation_id (0) stay compatible
        assertTrue(fence.checkAndAccept(0L))
        // Accept generation 3
        assertTrue(fence.checkAndAccept(3L))
        // Reject older generation 2
        assertFalse(fence.checkAndAccept(2L))
        // Emergency stop bumps stop floor to 3 -> subsequent generation 3 is now rejected!
        assertEquals(3L, fence.onStop())
        assertFalse(fence.checkAndAccept(3L))
        // New task generation 4 is accepted
        assertTrue(fence.checkAndAccept(4L))
        // Stop with explicit higher generation 7 blocks <= 7 and accepts 8
        assertEquals(7L, fence.onStop(7L))
        assertFalse(fence.checkAndAccept(6L))
        assertFalse(fence.checkAndAccept(7L))
        assertTrue(fence.checkAndAccept(8L))
        fence.stopTask(3L)
        assertTrue(fence.checkAndAccept(8L))
        fence.stopTask(8L)
        assertFalse(fence.checkAndAccept(8L))
        assertTrue(fence.checkAndAccept(9L))
    }

    // ==================== TL-06: Idempotent set_checked & ACTION_SHOW_ON_SCREEN ====================

    @Test
    fun `set_checked is idempotent noop when already in target state and flips with verification when mismatched`() = runBlocking {
        // Case 1: already checked=true -> 0 clicks, ok=true, noop=true, does NOT advance causal frame gate
        val alreadyOnNode = StubT1Node(isCheckable = true, checkedState = true)
        val bridgeOn = StubT1Bridge(
            matchedNode = alreadyOnNode,
            matchedSummary = UiNodeSummary(
                2, "Switch", "sw_notify", "新消息通知", "",
                intArrayOf(750, 320, 920, 390),
                listOf("clickable", "checkable", "checked"),
            ),
        )
        val routerOn = newRouter(bridgeOn, StubT1EspBridge())
        val noopRes = routerOn.execute(
            JSONObject()
                .put("type", "set_checked")
                .put("checked", true)
                .put("selector", JSONObject().put("text", "新消息通知")),
            ExecPolicy(executor = "a11y", humanize = HumanizeMode.OFF, safetyNet = false, verifyChange = false),
        )
        assertTrue(noopRes.ok)
        assertEquals(true, noopRes.data?.optBoolean("noop"))
        assertEquals(0, bridgeOn.tapCalls)
        assertEquals(0, alreadyOnNode.clickUpTreeCalls)
        assertTrue(bridgeOn.causalCompletions.isEmpty())

        // Case 2: currently checked=false, target=true -> clicks once, flips state, verifies, advances causal gate
        val offNode = StubT1Node(isCheckable = true, checkedState = false, flipOnClick = true)
        val bridgeOff = StubT1Bridge(
            matchedNode = offNode,
            matchedSummary = UiNodeSummary(
                2, "Switch", "sw_notify", "新消息通知", "",
                intArrayOf(750, 320, 920, 390),
                listOf("clickable", "checkable", "unchecked"),
            ),
        )
        val routerOff = newRouter(bridgeOff, StubT1EspBridge())
        val flipRes = routerOff.execute(
            JSONObject()
                .put("type", "set_checked")
                .put("checked", true)
                .put("selector", JSONObject().put("text", "新消息通知")),
            ExecPolicy(executor = "a11y", humanize = HumanizeMode.OFF, safetyNet = false, verifyChange = false),
        )
        assertTrue(flipRes.ok)
        assertEquals(false, flipRes.data?.optBoolean("noop"))
        assertEquals(true, flipRes.data?.optBoolean("checked"))
        assertEquals(1, offNode.clickUpTreeCalls)
        assertEquals(1, bridgeOff.causalCompletions.size)
        for (checkable in listOf(true, false)) {
            val node = StubT1Node(isCheckable = checkable, flipOnClick = true, loseState = true)
            val bridge = StubT1Bridge(matchedNode = node, matchedSummary =
                UiNodeSummary(3, "Switch", "id", "Test", "", intArrayOf(20, 80, 500, 170), listOf("unchecked")))
            val result = newRouter(bridge, StubT1EspBridge()).execute(
                JSONObject().put("type", "set_checked").put("checked", true)
                    .put("selector", JSONObject().put("text", "Test")),
                ExecPolicy(executor = "a11y", humanize = HumanizeMode.OFF, safetyNet = false),
            )
            assertFalse(result.ok)
            assertEquals(if (checkable) "unsafe" else "safe", result.effectiveRetryDisposition())
            assertEquals(if (checkable) 1 else 0, node.clickUpTreeCalls)
            assertEquals(0, bridge.tapCalls)
        }
    }

    @Test
    fun `click_node invokes ACTION_SHOW_ON_SCREEN for edge-clipped controls before tapping`() = runBlocking {
        val clippedNode = StubT1Node()
        val bridge = StubT1Bridge(
            matchedNode = clippedNode,
            matchedSummary = UiNodeSummary(
                7, "Button", "btn_bottom", "保存", "",
                intArrayOf(200, 986, 800, 1000), // Clipped at bottom edge (height 14 < 24)
                listOf("clickable"),
            ),
            refreshedSummaryAfterShow = UiNodeSummary(
                7, "Button", "btn_bottom", "保存", "",
                intArrayOf(200, 820, 800, 900), // Scrolled cleanly into viewport
                listOf("clickable"),
            ),
        )
        val router = newRouter(bridge, StubT1EspBridge())
        val res = router.execute(
            JSONObject()
                .put("type", "click_node")
                .put("selector", JSONObject().put("text", "保存")),
            ExecPolicy(executor = "a11y", humanize = HumanizeMode.OFF, safetyNet = false, verifyChange = false),
        )
        assertTrue(res.ok)
        assertEquals(1, clippedNode.showOnScreenCalls)
        assertEquals(1, bridge.tapCalls)
        assertTrue(bridge.lastTapY in 820..900)
    }

    @Test
    fun shiftedCoordinateKeepsBoundedLabelsAndResourceIdentity() {
        for (field in listOf("text", "desc")) {
            val label = "a".repeat(if (field == "text") 240 else 200)
            val btn = UiNodeSummary(7, "Button", "demo:id/save",
                if (field == "text") label else "", if (field == "desc") label else "",
                intArrayOf(200, 200, 500, 280), listOf("clickable"))
            val ref = UiTreeSnapshot(1L, "demo", "Main", 1080, 2400, "old", listOf(btn))
            val live = ref.copy(treeHash = "new", nodes = listOf(btn.copy(bounds = intArrayOf(200, 380, 500, 460))))
            val tap = JSONObject().put("type", "tap_coord").put("x", 350).put("y", 240)
            val shifted = PreExecutionSafetyNet.evaluate(tap, ref, live, HumanizeMode.OFF) as SafetyNetVerdict.Pass
            assertTrue(shifted.wasShifted)
            val selector = shifted.action.getJSONObject("selector")
            assertEquals(btn.res, selector.getString("res_id"))
            assertFalse(selector.has(field))
            assertEquals(label, selector.getString(field + "_contains"))
            assertFalse(tap.has("selector"))
        }
    }

    @Test
    fun rebindUsesPrefixForBoundedText() {
        val label = "a".repeat(240)
        val selector = rebindAfterScroll(UiNodeSummary(1, "Button", "button", label, "",
            intArrayOf(10, 980, 500, 999), listOf("clickable")))
        assertEquals(null, selector.text)
        assertEquals(label, selector.textContains)
        assertEquals("button", selector.resId)
    }

    // ==================== Helpers ====================

    private fun newRouter(
        fakeBridge: StubT1Bridge,
        fakeEsp: StubT1EspBridge,
    ): HybridActionRouter {
        val guard = ActionIsolationGuard(
            currentPkgProvider = { "com.demo.settings" },
            currentWindowTitleProvider = { "Settings" },
            currentWindowIdProvider = { 12 },
            screenLockedProvider = { false },
            nowMsProvider = { System.currentTimeMillis() },
        )
        return HybridActionRouter(
            intentExecutor = IntentExecutor(guard, StubT1IntentBridge()),
            a11yExecutor = A11yExecutor(guard, fakeBridge),
            esp32Executor = Esp32Executor(guard, fakeEsp, ensureReadyPollDelayMs = 10L),
            guard = guard,
            bridge = fakeBridge,
        )
    }

    private class StubT1Node(
        override val isPassword: Boolean = false,
        override val text: String = "",
        override val isCheckable: Boolean = false,
        private var checkedState: Boolean = false,
        private val flipOnClick: Boolean = false,
        private val loseState: Boolean = false,
    ) : A11yNodeHandle {
        var clickUpTreeCalls = 0
        var showOnScreenCalls = 0
        override val isChecked: Boolean get() = checkedState
        override fun refreshIsChecked(): Boolean? = if (isCheckable && !(loseState && clickUpTreeCalls > 0)) checkedState else null
        override fun showOnScreen(): Boolean {
            showOnScreenCalls++
            return true
        }
        override fun performAction(actionId: Int, arguments: Bundle?): Boolean = false
        override fun performClickUpTree(actionId: Int): Boolean {
            clickUpTreeCalls++
            if (flipOnClick) checkedState = !checkedState
            return flipOnClick
        }
        override fun setNodeText(text: String): Boolean = true
        override fun performImeEnter(): Boolean = true
        override fun recycle() {}
    }

    private class StubT1IntentBridge : IntentBridge {
        override fun getLaunchableApps(forceRefresh: Boolean): List<InstalledAppInfo> = emptyList()
        override fun isPackageInstalled(pkg: String): Boolean = true
        override fun launchApp(resolvedPkg: String, activity: String, isWeChatPrimary: Boolean): Boolean = true
        override fun openUri(uriStr: String, pkg: String) {}
        override suspend fun setClipboard(text: String, beforeWriteCheck: () -> ExecResult?): ExecResult? = null
        override suspend fun getClipboard(): String = ""
        override fun wakeScreen(): Boolean = true
    }

    private class StubT1EspBridge : Esp32Bridge {
        val sentCommands = mutableListOf<String>()
        override fun isReady(): Boolean = true
        override fun isDisconnected(): Boolean = false
        override fun connectOrScan() {}
        override fun maxPayloadBytes(): Int = 512
        override suspend fun sendCommandAndWait(cmd: String, timeoutMs: Long): String {
            sentCommands.add(cmd)
            return """{"ok":true}"""
        }
        override fun sendEmergencyStopWithRetry() {}
        override fun getDisplayRotationDegrees(): Int = 0
        override fun hasA11yService(): Boolean = true
        override fun checkHardwareTextTarget(requireInputConnection: Boolean): String? = null
        override suspend fun dispatchA11yNormTap(normX: Int, normY: Int, durationMs: Long, slipPxX: Float, slipPxY: Float): Boolean = true
        override val pasteClipboard: PasteClipboard = object : PasteClipboard {
            override suspend fun canCheckOwnership(): Boolean = true
            override suspend fun writeIfEmpty(label: String, text: String): Boolean = true
            override suspend fun owns(label: String): Boolean = false
            override suspend fun clearIfOwned(label: String) {}
        }
    }

    private class StubT1Bridge(
        private val matchedNode: StubT1Node,
        private val matchedSummary: UiNodeSummary,
        private val dispatchTapOk: Boolean = true,
        private val refreshedSummaryAfterShow: UiNodeSummary? = null,
    ) : A11yBridge, RouterA11yBridge {
        var tapCalls = 0
        var lastTapY = -1
        val causalCompletions = mutableListOf<Pair<Long, Long>>()

        override fun isAvailable(): Boolean = true
        override fun hasService(): Boolean = true
        override fun currentPackage(): String = "com.demo.settings"

        override fun findMatchingNode(selector: NodeSelector, snapshotId: String?): Pair<A11yNodeHandle?, UiNodeSummary?> {
            val s = if (matchedNode.showOnScreenCalls > 0 && refreshedSummaryAfterShow != null) refreshedSummaryAfterShow else matchedSummary
            return matchedNode to s
        }

        override fun findFocusedEditableNode(): A11yNodeHandle? = null
        override suspend fun dispatchNormTap(normX: Int, normY: Int, durationMs: Long, slipPxX: Float, slipPxY: Float): Boolean {
            tapCalls++
            lastTapY = normY
            return dispatchTapOk
        }
        override suspend fun dispatchNormDoubleTap(normX: Int, normY: Int, dwellMs: Long, gapMs: Long, secondOffsetPxX: Float, secondOffsetPxY: Float): Boolean = true
        override suspend fun dispatchNormSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean = true
        override suspend fun dispatchNormTrajectory(points: List<TouchPoint>): Boolean = true
        override suspend fun dispatchNormDrag(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long, dragMs: Long): Boolean = true
        override suspend fun dispatchNormPinch(cx: Int, cy: Int, zoomIn: Boolean, durationMs: Long): Boolean = true
        override fun performGlobalNamedAction(act: String): Boolean = true
        override fun captureUiTree(maxNodes: Int, updateCache: Boolean): UiTreeSnapshot? = UiTreeSnapshot(
            tsMs = System.currentTimeMillis(),
            pkg = "com.demo.settings",
            activity = "SettingsActivity",
            screenW = 1080,
            screenH = 2400,
            treeHash = "h_t1",
            nodes = listOf(matchedSummary),
            snapshotId = "snap_t1",
        )
        override suspend fun waitForUiSettled(minWaitMs: Long, quietMs: Long, maxWaitMs: Long) {}
        override fun eventsSince(sinceMs: Long): List<String> = emptyList()
        override fun resolveSelectorCenter(selObj: JSONObject, humanize: HumanizeMode, snapshotId: String?): Pair<Int, Int>? =
            matchedSummary.centerNorm()
        override fun onMutatingActionCompleted(ackMs: Long, settleFloorMs: Long) {
            causalCompletions.add(ackMs to settleFloorMs)
        }
    }
}
