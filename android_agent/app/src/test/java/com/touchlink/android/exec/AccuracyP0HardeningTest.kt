package com.touchlink.android.exec

import com.touchlink.android.a11y.NodeResolveStatus
import com.touchlink.android.a11y.NodeSelector
import com.touchlink.android.a11y.StrictSelectorResolver
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.a11y.UiTreeSnapshot
import com.touchlink.android.capture.CausalFrameBuffer
import com.touchlink.android.capture.CausalFrameGate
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

class AccuracyP0HardeningTest {

    @Before
    fun setUp() {
        CausalFrameGate.resetForTest()
        PixelSnapshotAnchorStore.clear()
    }

    @After
    fun tearDown() {
        CausalFrameGate.resetForTest()
        PixelSnapshotAnchorStore.clear()
    }

    // ==================== TL-01: Strict STALE_REF & AMBIGUOUS_TARGET ====================

    @Test
    fun `StrictSelectorResolver collapses nested container and child text into single match`() {
        val parentContainer = UiNodeSummary(
            id = 10,
            cls = "LinearLayout",
            res = "btn_follow_wrap",
            text = "关注",
            desc = "",
            bounds = intArrayOf(700, 300, 900, 380),
            flags = listOf("clickable"),
        )
        val childText = UiNodeSummary(
            id = 11,
            cls = "TextView",
            res = "btn_follow_label",
            text = "关注",
            desc = "",
            bounds = intArrayOf(730, 320, 870, 360),
            flags = emptyList(),
        )
        val items = listOf("parent" to parentContainer, "child" to childText)
        val (status, picked, candidates) = StrictSelectorResolver.resolve(
            items = items,
            selector = NodeSelector(text = "关注", hasExplicitIndex = false),
        )
        assertEquals(NodeResolveStatus.MATCHED, status)
        assertNotNull(picked)
        assertEquals("parent", picked!!.first)
        assertTrue(candidates.isEmpty())
    }

    @Test
    fun `StrictSelectorResolver rejects multiple distinct controls without index and honors explicit index`() {
        val btn1 = UiNodeSummary(1, "Button", "btn_follow", "关注", "", intArrayOf(700, 200, 900, 270), listOf("clickable"))
        val btn2 = UiNodeSummary(2, "Button", "btn_follow", "关注", "", intArrayOf(700, 420, 900, 490), listOf("clickable"))
        val btn3 = UiNodeSummary(3, "Button", "btn_follow", "关注", "", intArrayOf(700, 640, 900, 710), listOf("clickable"))
        val items = listOf("b1" to btn1, "b2" to btn2, "b3" to btn3)

        val (ambStatus, ambPicked, ambCands) = StrictSelectorResolver.resolve(
            items = items,
            selector = NodeSelector(text = "关注", hasExplicitIndex = false),
        )
        assertEquals(NodeResolveStatus.AMBIGUOUS, ambStatus)
        assertNull(ambPicked)
        assertEquals(3, ambCands.size)

        val (idxStatus, idxPicked, _) = StrictSelectorResolver.resolve(
            items = items,
            selector = NodeSelector.fromJson(JSONObject().put("text", "关注").put("index", 1)),
        )
        assertEquals(NodeResolveStatus.MATCHED, idxStatus)
        assertEquals("b2", idxPicked!!.first)
        for (index in listOf(-1, 3, "bad", 0.5)) {
            val selector = NodeSelector.fromJson(JSONObject().put("index", index))
            assertEquals(NodeResolveStatus.STALE_REF, StrictSelectorResolver.resolve(items, selector).first)
        }
    }

    @Test
    fun `StrictSelectorResolver distinguishes STALE_REF from virtual OCR_MATCHED nodes`() {
        val a11ySummary = UiNodeSummary(5, "Button", "btn_buy", "立即购买", "", intArrayOf(600, 880, 960, 960), listOf("clickable"), src = "a11y")
        val (staleStatus, _, _) = StrictSelectorResolver.resolve<String>(
            items = emptyList(),
            selector = NodeSelector(nodeId = 5),
            targetSummary = a11ySummary,
        )
        assertEquals(NodeResolveStatus.STALE_REF, staleStatus)

        val ocrSummary = a11ySummary.copy(src = "ocr")
        val (ocrStatus, _, _) = StrictSelectorResolver.resolve<String>(
            items = emptyList(),
            selector = NodeSelector(nodeId = 5),
            targetSummary = ocrSummary,
        )
        assertEquals(NodeResolveStatus.OCR_MATCHED, ocrStatus)
    }

    private fun newRouter(
        fakeBridge: StubP0Bridge,
        fakeEsp: StubP0EspBridge,
    ): HybridActionRouter {
        val guard = ActionIsolationGuard(
            currentPkgProvider = { fakeBridge.pkg },
            currentWindowTitleProvider = { "DemoApp" },
            currentWindowIdProvider = { 10 },
            screenLockedProvider = { false },
            nowMsProvider = { System.currentTimeMillis() },
        )
        return HybridActionRouter(
            intentExecutor = IntentExecutor(guard, StubIntentBridge()),
            a11yExecutor = A11yExecutor(guard, fakeBridge),
            esp32Executor = Esp32Executor(guard, fakeEsp, ensureReadyPollDelayMs = 10L),
            guard = guard,
            bridge = fakeBridge,
        )
    }

    @Test
    fun `HybridActionRouter blocks STALE_REF and AMBIGUOUS_TARGET with zero taps and zero ESP32 fallback`() = runBlocking {
        val fakeBridge = StubP0Bridge()
        val fakeEsp = StubP0EspBridge()
        val router = newRouter(fakeBridge, fakeEsp)

        // 1. STALE_REF on L2 auto path must NOT tap stale coords and must NOT fall back to ESP32
        fakeBridge.nextResolution = A11yNodeResolution(
            node = null,
            summary = UiNodeSummary(9, "Button", "btn_ok", "确定", "", intArrayOf(300, 500, 700, 580), listOf("clickable")),
            status = NodeResolveStatus.STALE_REF,
            detail = "Snapshot node #9 disappeared",
        )
        val staleRes = router.execute(
            JSONObject()
                .put("type", "click_node")
                .put("x", 500)
                .put("y", 540)
                .put("selector", JSONObject().put("node_id", 9)),
            ExecPolicy(executor = "auto", fallback = "esp32", humanize = HumanizeMode.NATURAL, safetyNet = false, strictRefResolution = true),
        )
        assertFalse(staleRes.ok)
        assertEquals("STALE_REF", staleRes.errorCode)
        assertEquals(0, fakeBridge.tapCalls)
        assertEquals(0, fakeEsp.sentCommands.size)

        // 2. AMBIGUOUS_TARGET on Stealth ESP32 path must ALSO be blocked with candidate metadata
        val c1 = UiNodeSummary(1, "Button", "", "关注", "", intArrayOf(700, 200, 900, 270), listOf("clickable"))
        val c2 = UiNodeSummary(2, "Button", "", "关注", "", intArrayOf(700, 500, 900, 570), listOf("clickable"))
        fakeBridge.nextRouterResolution = RouterSelectorResolution(
            center = null,
            status = NodeResolveStatus.AMBIGUOUS,
            candidates = listOf(c1, c2),
            detail = "Selector matched 2 controls",
        )
        val ambRes = router.execute(
            JSONObject()
                .put("type", "click_node")
                .put("selector", JSONObject().put("text", "关注")),
            ExecPolicy(executor = "auto", fallback = "esp32", humanize = HumanizeMode.STEALTH, safetyNet = false, strictRefResolution = true),
        )
        assertFalse(ambRes.ok)
        assertEquals("AMBIGUOUS_TARGET", ambRes.errorCode)
        assertEquals(2, ambRes.data?.optJSONArray("candidates")?.length())
        assertEquals(0, fakeBridge.tapCalls)
        assertEquals(0, fakeEsp.sentCommands.size)
    }

    // ==================== TL-02: Empty-Tree 64x64 Pixel Patch Safety Net ====================

    @Test
    fun `PixelPatchSafetyNet allows static, minor noise, and off-target edits while intercepting target occlusion`() {
        val baseFrame = buildSyntheticButtonFrame(
            capturedAtMs = 1000L,
            centerNormX = 500,
            centerNormY = 600,
            hasTargetButton = true,
            cornerBanner = false,
            lumaShift = 0,
        )

        // 1. Fresh observation (< 1200ms) skips pixel diff
        val tooFresh = PixelPatchSafetyNet.evaluate(
            refFrame = baseFrame,
            liveFrame = baseFrame,
            normX = 500,
            normY = 600,
            nowMs = 1500L,
            minAgeMs = 1200L,
        )
        assertTrue(tooFresh is PixelSafetyNetVerdict.Pass && tooFresh.skippedTooFresh)

        // 2. Mild JPEG/luminance drift (+6 luma) passes without false positive
        val noisyFrame = buildSyntheticButtonFrame(
            capturedAtMs = 3000L,
            centerNormX = 500,
            centerNormY = 600,
            hasTargetButton = true,
            cornerBanner = false,
            lumaShift = 6,
        )
        val noisyVerdict = PixelPatchSafetyNet.evaluate(
            refFrame = baseFrame,
            liveFrame = noisyFrame,
            normX = 500,
            normY = 600,
            nowMs = 3000L,
            minAgeMs = 1200L,
        )
        assertTrue(noisyVerdict is PixelSafetyNetVerdict.Pass)

        // 3. Dramatic change at top-left corner while target at (500, 600) stays untouched -> Pass
        val cornerChangedFrame = buildSyntheticButtonFrame(
            capturedAtMs = 3000L,
            centerNormX = 500,
            centerNormY = 600,
            hasTargetButton = true,
            cornerBanner = true,
            lumaShift = 0,
        )
        val cornerVerdict = PixelPatchSafetyNet.evaluate(
            refFrame = baseFrame,
            liveFrame = cornerChangedFrame,
            normX = 500,
            normY = 600,
            nowMs = 3000L,
            minAgeMs = 1200L,
        )
        assertTrue(cornerVerdict is PixelSafetyNetVerdict.Pass)

        // 4. Popup/new message replaces button at (500, 600) -> Intercepted
        val occludedFrame = buildSyntheticButtonFrame(
            capturedAtMs = 3200L,
            centerNormX = 500,
            centerNormY = 600,
            hasTargetButton = false,
            cornerBanner = false,
            lumaShift = 0,
        )
        val occludedVerdict = PixelPatchSafetyNet.evaluate(
            refFrame = baseFrame,
            liveFrame = occludedFrame,
            normX = 500,
            normY = 600,
            nowMs = 3200L,
            minAgeMs = 1200L,
        )
        assertTrue(occludedVerdict is PixelSafetyNetVerdict.Intercepted)
        val intercepted = occludedVerdict as PixelSafetyNetVerdict.Intercepted
        assertEquals("PIXEL_SAFETY_NET_CHANGED", intercepted.errorCode)
        assertTrue(intercepted.metrics.mad >= 22.0)
    }

    @Test
    fun `HybridActionRouter intercepts empty-A11y tap when local 64x64 pixel patch mutated`() = runBlocking {
        val fakeBridge = StubP0Bridge().apply {
            emptyLiveTree = true
            pixelAnchor = buildSyntheticButtonFrame(
                capturedAtMs = System.currentTimeMillis() - 2500L,
                centerNormX = 500,
                centerNormY = 600,
                hasTargetButton = true,
                cornerBanner = false,
                lumaShift = 0,
            )
            liveGrayFrame = buildSyntheticButtonFrame(
                capturedAtMs = System.currentTimeMillis(),
                centerNormX = 500,
                centerNormY = 600,
                hasTargetButton = false,
                cornerBanner = false,
                lumaShift = 0,
            )
        }
        val fakeEsp = StubP0EspBridge()
        val router = newRouter(fakeBridge, fakeEsp)

        val res = router.execute(
            JSONObject().put("type", "tap_coord").put("x", 500).put("y", 600),
            ExecPolicy(
                executor = "auto",
                fallback = "esp32",
                humanize = HumanizeMode.STEALTH,
                snapshotId = "snap_empty_wechat_1",
                safetyNet = true,
                pixelSafetyNet = true,
                pixelCheckMinAgeMs = 1200L,
            ),
        )
        assertFalse(res.ok)
        assertEquals("PIXEL_SAFETY_NET_CHANGED", res.errorCode)
        assertEquals("pixel_safety_net", res.executorActual)
        fakeBridge.liveGrayFrame = null
        val unavailable = router.execute(
            JSONObject().put("type", "tap_coord").put("x", 500).put("y", 600),
            ExecPolicy(snapshotId = "snap_empty_wechat_1", safetyNet = true, pixelCheckMinAgeMs = 0L),
        )
        assertEquals("STALE_REF", unavailable.errorCode)
        assertEquals("not_dispatched", unavailable.effectiveDeliveryState())
        assertEquals(0, fakeBridge.tapCalls)
        assertEquals(0, fakeEsp.sentCommands.size)
    }

    // ==================== TL-03: Causal Action-ACK Frame Timestamp Gating ====================

    @Test
    fun `CausalFrameGate and CausalFrameBuffer enforce freshness while preserving static fallback and hard security wipe`() {
        val buf = CausalFrameBuffer()
        val listener: (Long) -> Unit = { cutoff -> buf.advanceCausalCutoff(cutoff) }
        CausalFrameGate.registerListener(listener)

        // Frame captured before action at t=1000
        assertTrue(buf.onFrame("frame_before", null, 1000L))
        assertEquals("frame_before", buf.tryGetStrictlyFresh(0L)?.jpegB64)

        // ESP32 mutating action ACK at t=1050 -> cutoff becomes 1050 + 120 = 1170
        val cutoff = CausalFrameGate.recordMutatingActionAck(
            ackMs = 1050L,
            settleFloorMs = CausalFrameGate.settleFloorForExecutor("esp32"),
        )
        assertEquals(1170L, cutoff)
        assertEquals(1170L, buf.effectiveFreshMinTime(0L))

        // Pre-action frame must NOT satisfy strictly fresh check
        assertNull(buf.tryGetStrictlyFresh(1170L))

        // If screen stayed static (no new buffer arrived), fallback returns frame flagged unchangedAfterAction=true
        val staticFallback = buf.tryGetValidFallback(hadCausalWait = true)
        assertNotNull(staticFallback)
        assertEquals("frame_before", staticFallback!!.jpegB64)
        assertTrue(staticFallback.unchangedAfterAction)

        // Post-action frame at t=1180 satisfies strictly fresh check with unchangedAfterAction=false
        assertTrue(buf.onFrame("frame_after", null, 1180L))
        val fresh = buf.tryGetStrictlyFresh(1170L)
        assertNotNull(fresh)
        assertEquals("frame_after", fresh!!.jpegB64)
        assertFalse(buf.onFrame("late", null, 1010L))
        assertEquals("frame_after", buf.tryGetStrictlyFresh(0L)?.jpegB64)
        assertFalse(fresh.unchangedAfterAction)

        // Hard security/isolation invalidation completely wipes even fallback frames (zero leak)
        buf.invalidateHardAtOrBefore(1200L)
        assertNull(buf.tryGetStrictlyFresh(0L))
        assertNull(buf.tryGetValidFallback(hadCausalWait = false))
        assertFalse(buf.onFrame("stale_blocked_frame", null, 1195L))
    }

    @Test
    fun `HybridActionRouter notifies causal frame gate for mutating L2 and ESP32 actions but not wait`() = runBlocking {
        val fakeBridge = StubP0Bridge()
        val fakeEsp = StubP0EspBridge()
        val router = newRouter(fakeBridge, fakeEsp)

        // 1. wait is non-mutating -> must NOT advance causal gate
        val waitRes = router.execute(
            JSONObject().put("type", "wait").put("ms", 50),
            ExecPolicy(humanize = HumanizeMode.OFF),
        )
        assertTrue(waitRes.ok)
        assertTrue(fakeBridge.causalCompletions.isEmpty())

        // 2. L2 tap_coord -> advances causal gate with 100ms settle floor
        val l2Res = router.execute(
            JSONObject().put("type", "tap_coord").put("x", 500).put("y", 500),
            ExecPolicy(executor = "a11y", humanize = HumanizeMode.OFF, verifyChange = false, safetyNet = false),
        )
        assertTrue(l2Res.ok)
        assertEquals(1, fakeBridge.causalCompletions.size)
        assertEquals(CausalFrameGate.DEFAULT_SETTLE_FLOOR_MS, fakeBridge.causalCompletions.last().second)

        // 3. ESP32 esp_tap -> advances causal gate with 120ms settle floor
        val espRes = router.execute(
            JSONObject().put("type", "esp_tap").put("x", 400).put("y", 400),
            ExecPolicy(executor = "esp32", humanize = HumanizeMode.OFF, verifyChange = false, safetyNet = false),
        )
        assertTrue(espRes.ok)
        assertEquals(2, fakeBridge.causalCompletions.size)
        assertEquals(CausalFrameGate.ESP32_SETTLE_FLOOR_MS, fakeBridge.causalCompletions.last().second)
    }

    // ==================== Synthetic Helpers ====================

    private fun buildSyntheticButtonFrame(
        capturedAtMs: Long,
        centerNormX: Int,
        centerNormY: Int,
        hasTargetButton: Boolean,
        cornerBanner: Boolean,
        lumaShift: Int,
    ): GrayFrame {
        val w = 200
        val h = 400
        val luma = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var v = 235 // Light background
                val nx = (x * 1000) / w
                val ny = (y * 1000) / h
                if (hasTargetButton &&
                    nx in (centerNormX - 45)..(centerNormX + 45) &&
                    ny in (centerNormY - 25)..(centerNormY + 25)
                ) {
                    // Distinct button card with high-contrast vertical stripes (simulating text glyphs)
                    v = if ((x / 3) % 2 == 0) 40 else 170
                } else if (!hasTargetButton &&
                    nx in (centerNormX - 70)..(centerNormX + 70) &&
                    ny in (centerNormY - 50)..(centerNormY + 50)
                ) {
                    // Solid dark modal dialog replacing the button
                    v = if (ny < centerNormY) 25 else 90
                }
                if (cornerBanner && nx < 220 && ny < 150) {
                    v = 15
                }
                luma[y * w + x] = (v + lumaShift).coerceIn(0, 255).toByte()
            }
        }
        return GrayFrame(w, h, luma, capturedAtMs)
    }

    private class StubIntentBridge : IntentBridge {
        override fun getLaunchableApps(forceRefresh: Boolean): List<InstalledAppInfo> = emptyList()
        override fun isPackageInstalled(pkg: String): Boolean = true
        override fun launchApp(resolvedPkg: String, activity: String, isWeChatPrimary: Boolean): Boolean = true
        override fun openUri(uriStr: String, pkg: String) {}
        override suspend fun setClipboard(text: String, beforeWriteCheck: () -> ExecResult?): ExecResult? = null
        override suspend fun getClipboard(): String = ""
        override fun wakeScreen(): Boolean = true
    }

    private class StubP0EspBridge : Esp32Bridge {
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
        override suspend fun dispatchA11yNormTap(
            normX: Int,
            normY: Int,
            durationMs: Long,
            slipPxX: Float,
            slipPxY: Float,
        ): Boolean = true
        override val pasteClipboard: PasteClipboard = object : PasteClipboard {
            override suspend fun canCheckOwnership(): Boolean = true
            override suspend fun writeIfEmpty(label: String, text: String): Boolean = true
            override suspend fun owns(label: String): Boolean = false
            override suspend fun clearIfOwned(label: String) {}
        }
    }

    private class StubP0Bridge : A11yBridge, RouterA11yBridge {
        var pkg = "com.demo.app"
        var emptyLiveTree = false
        var tapCalls = 0
        var nextResolution: A11yNodeResolution? = null
        var nextRouterResolution: RouterSelectorResolution? = null
        var pixelAnchor: GrayFrame? = null
        var liveGrayFrame: GrayFrame? = null
        val causalCompletions = mutableListOf<Pair<Long, Long>>()

        override fun isAvailable(): Boolean = true
        override fun hasService(): Boolean = true
        override fun currentPackage(): String = pkg

        override fun findMatchingNode(selector: NodeSelector, snapshotId: String?): Pair<A11yNodeHandle?, UiNodeSummary?> =
            null to null

        override fun resolveMatchingNode(
            selector: NodeSelector,
            snapshotId: String?,
            strict: Boolean,
        ): A11yNodeResolution = nextResolution ?: A11yNodeResolution(null, null, NodeResolveStatus.NOT_FOUND)

        override fun resolveSelectorCenter(selObj: JSONObject, humanize: HumanizeMode, snapshotId: String?): Pair<Int, Int>? =
            nextRouterResolution?.center

        override fun resolveSelectorStrict(
            selObj: JSONObject,
            humanize: HumanizeMode,
            snapshotId: String?,
            strict: Boolean,
        ): RouterSelectorResolution = nextRouterResolution ?: RouterSelectorResolution(null, NodeResolveStatus.NOT_FOUND)

        override fun findFocusedEditableNode(): A11yNodeHandle? = null
        override suspend fun dispatchNormTap(normX: Int, normY: Int, durationMs: Long, slipPxX: Float, slipPxY: Float): Boolean {
            tapCalls++
            return true
        }
        override suspend fun dispatchNormDoubleTap(normX: Int, normY: Int, dwellMs: Long, gapMs: Long, secondOffsetPxX: Float, secondOffsetPxY: Float): Boolean = true
        override suspend fun dispatchNormSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean = true
        override suspend fun dispatchNormTrajectory(points: List<TouchPoint>): Boolean = true
        override suspend fun dispatchNormDrag(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long, dragMs: Long): Boolean = true
        override suspend fun dispatchNormPinch(cx: Int, cy: Int, zoomIn: Boolean, durationMs: Long): Boolean = true
        override fun performGlobalNamedAction(act: String): Boolean = true
        override fun captureUiTree(maxNodes: Int, updateCache: Boolean): UiTreeSnapshot? =
            if (emptyLiveTree) {
                UiTreeSnapshot(
                    tsMs = System.currentTimeMillis(),
                    pkg = pkg,
                    activity = "MainActivity",
                    screenW = 1080,
                    screenH = 2400,
                    treeHash = "empty",
                    nodes = emptyList(),
                    snapshotId = "live_empty",
                )
            } else {
                UiTreeSnapshot(
                    tsMs = System.currentTimeMillis(),
                    pkg = pkg,
                    activity = "MainActivity",
                    screenW = 1080,
                    screenH = 2400,
                    treeHash = "hash_live",
                    nodes = listOf(UiNodeSummary(1, "TextView", "", "首页", "", intArrayOf(10, 10, 200, 80), emptyList())),
                    snapshotId = "live_1",
                )
            }

        override suspend fun waitForUiSettled(minWaitMs: Long, quietMs: Long, maxWaitMs: Long) {}
        override fun eventsSince(sinceMs: Long): List<String> = emptyList()
        override fun getPixelAnchor(snapshotId: String?): GrayFrame? = pixelAnchor
        override suspend fun captureLiveGrayFrame(): GrayFrame? = liveGrayFrame
        override fun onMutatingActionCompleted(ackMs: Long, settleFloorMs: Long) {
            causalCompletions.add(ackMs to settleFloorMs)
        }
    }
}
