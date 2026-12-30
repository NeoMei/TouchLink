package com.touchlink.android.exec

import android.text.InputType
import com.touchlink.android.a11y.AgentAccessibilityService.Companion.EventTextCache
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.a11y.UiTreeSnapshot
import com.touchlink.android.a11y.isPasswordInputType
import com.touchlink.android.a11y.gestureSamples
import com.touchlink.android.wechat.VisibleWindowMeta
import com.touchlink.android.wechat.WeChatGuardEngine
import com.touchlink.android.wechat.WeChatIsolationConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ThirdPartyVerificationTest {
    private val pkg = "test.shop"

    private fun page(vararg labels: String, app: String = pkg): UiTreeSnapshot {
        val nodes = labels.mapIndexed { i, label ->
            UiNodeSummary(i + 1, "Button", "", label, "", intArrayOf(10, 160 + i * 90, 980, 220 + i * 90),
                listOf("clickable"))
        }
        return UiTreeSnapshot(0, app, "Catalog", 1080, 2400, "constant", nodes)
    }

    private suspend fun collect(
        pages: List<UiTreeSnapshot>,
        params: JSONObject = JSONObject(),
        fail: Boolean = false,
    ): JSONObject {
        var index = 0
        val reader = ListReader(
            collectPage = {
                val snap = pages[index]
                CollectedObservation(snap, snap.toJson(), null, false, false)
            },
            scroll = { action, _ ->
                assertEquals("scroll_node", action.getString("type"))
                assertTrue(action.getBoolean("precise"))
                assertEquals(460, action.getInt("ms"))
                index++
                ExecResult(!fail, "fake")
            },
            waitForSettle = {},
        )
        return reader.readList(params)
    }

    @Test
    fun pageProgressIgnoresQueryAndStaticTreeAndDeduplicatesOverlaps() = runBlocking {
        val pages = listOf(page("A  茶", "拿铁"), page("拿铁", "美式"), page("美式", "冷萃"),
            page("冷萃", "抹茶"), page("冷萃", "抹茶"))
        val filtered = collect(pages, JSONObject().put("query", "茶"))
        assertEquals("end_of_list", filtered.getString("stop_reason"))
        assertEquals(5, filtered.getInt("pages_visited"))
        assertEquals(2, filtered.getInt("item_count"))
        assertEquals(4, filtered.getJSONArray("items").getJSONObject(1).getInt("page"))
        val all = collect(pages)
        assertEquals(5, all.getInt("item_count"))
        assertEquals("抹茶", all.getJSONArray("items").getJSONObject(4).getString("text"))
    }

    @Test
    fun itemAndScrollLimitsFailureAndCyclesAreBounded() = runBlocking {
        val a = page("A  茶", "验证码 123456")
        val b = page("a 茶", "果汁")
        val one = collect(listOf(a), JSONObject().put("max_items", 1))
        assertEquals("max_items_reached", one.getString("stop_reason"))
        assertEquals(1, one.getInt("item_count"))
        val zero = collect(listOf(a), JSONObject().put("max_scrolls", 0).put("return_observe", false))
        assertEquals("max_scrolls_reached", zero.getString("stop_reason"))
        assertFalse(zero.toString().contains("123456"))
        val failed = collect(listOf(a), fail = true)
        assertFalse(failed.getBoolean("ok"))
        assertEquals("scroll_failed", failed.getString("stop_reason"))
        val cycle = collect(listOf(a, b, a, b))
        assertEquals(3, cycle.getInt("item_count"))
        assertEquals("end_of_list", cycle.getString("stop_reason"))
    }

    @Test
    fun listNeverReturnsRowsOrObservationFromAnotherApp() = runBlocking {
        for (app in listOf("other.app", "com.x8bit.bitwarden")) {
            val result = collect(listOf(page("列表"), page("不应采集", app = app)))
            assertFalse(result.getBoolean("ok"))
            assertFalse(result.toString().contains("不应采集"))
            assertEquals(1, result.getInt("pages_visited"))
        }
    }

    @Test
    fun listRejectsProtectedForegroundBeforeObservation() = runBlocking {
        val reader = ListReader(
            collectPage = { error("must not observe") },
            scroll = { _, _ -> error("must not scroll") },
            waitForSettle = {},
            foregroundPackage = { "test.private" },
        )
        val blocked = reader.readList(JSONObject("""{"blocked_packages":["test.private"]}"""))
        assertEquals("SAFETY_GATE_BLOCKED", blocked.getString("error_code"))
        assertEquals(0, blocked.getInt("pages_visited"))
        assertFalse(blocked.has("observation"))
        val switched = reader.readList(JSONObject().put("expected_package", pkg))
        assertEquals("package_changed", switched.getString("stop_reason"))
    }

    @Test
    fun suppliedApprovalNeedsFreshScreenEvenIfTargetIsGone() {
        val click = JSONObject("""{"type":"click_node","selector":{"node_id":1}}""")
        val snap = page("立即支付")
        assertFalse(SafetyGate.evaluate(click, snap, approvalTreeHash = "*").allowed)
        assertTrue(SafetyGate.evaluate(click, snap, approvalTreeHash = snap.treeHash).allowed)
        for (other in listOf(null, page().copy(treeHash = "next"))) {
            assertEquals("stale_approval", SafetyGate.evaluate(click, other, approvalTreeHash = snap.treeHash).category)
        }
    }

    @Test
    fun eventLabelsHaveWindowPackageExpiryAndPrivacyBoundaries() {
        val rect = intArrayOf(110, 110, 210, 210)
        EventTextCache.clear()
        try {
            EventTextCache.record(pkg, 7, rect, "筛选", 100)
            assertEquals("筛选", EventTextCache.lookup(pkg, 7, intArrayOf(112, 111, 210, 210), 101))
            assertNull(EventTextCache.lookup(pkg, 8, rect, 101))
            assertNull(EventTextCache.lookup("other.app", 7, rect, 101))
            assertNull(EventTextCache.lookup(pkg, 7, rect, 25101))
            for (ignored in listOf("com.tencent.mm", "com.touchlink.android", "com.x8bit.bitwarden")) {
                EventTextCache.record(ignored, 1, rect, "不保存", 25200)
                assertNull(EventTextCache.lookup(ignored, 1, rect, 25201))
            }
            EventTextCache.record(pkg, 7, rect, "验证码 123456", 25300)
            assertEquals("验证码 ••••••", EventTextCache.lookup(pkg, 7, rect, 25301))
        } finally {
            EventTextCache.clear()
        }
    }

    @Test
    fun inputTypeBlocksTextWebAndNumericPasswordEditors() {
        assertFalse(isPasswordInputType(InputType.TYPE_CLASS_TEXT))
        assertTrue(isPasswordInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD))
        assertTrue(isPasswordInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD))
        assertTrue(isPasswordInputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD))
    }

    @Test
    fun preciseGestureDeceleratesInScreenPixelsAndKeepsItsEndpoint() {
        for ((x, y) in listOf(500 to 250, 500 to 950, 990 to 500, 1 to 500)) {
            val start = TouchPoint(0, 500, 500)
            val end = TouchPoint(420, x, y)
            val simple = gestureSamples(listOf(start, end, end.copy(down = false)), 480, 960)
            assertEquals(listOf(0L, 420L), simple.map { it.tMs })
            val precise = gestureSamples(listOf(start, end, end.copy(tMs = 605)), 480, 960)
            val stop = precise[precise.lastIndex - 1]
            assertEquals(simple.last().x, stop.x, .51f)
            assertEquals(simple.last().y, stop.y, .51f)
            assertEquals(stop.copy(tMs = stop.tMs + 185), precise.last())
            val approach = precise[precise.lastIndex - 2]
            assertTrue(stop.tMs - approach.tMs >= 120L)
            assertTrue(kotlin.math.abs(stop.x - approach.x) <= 3f)
            assertTrue(kotlin.math.abs(stop.y - approach.y) <= 3f)
            for ((a,b) in precise.zipWithNext()) {
                assertTrue(a.tMs < b.tMs)
                assertTrue(if (x >= 500) a.x <= b.x else a.x >= b.x)
                assertTrue(if (y >= 500) a.y <= b.y else a.y >= b.y)
            }
        }
    }

    @Test
    fun unreadableClipboardIsNotAssumedEmpty() = runBlocking {
        val background = object : PasteClipboard {
            override suspend fun canCheckOwnership() = false
            override suspend fun writeIfEmpty(label: String, text: String): Boolean = error("unexpected write")
            override suspend fun owns(label: String): Boolean = error("unexpected read")
            override suspend fun clearIfOwned(label: String) = error("unexpected clear")
        }
        assertNull(background.withTemporaryText<Boolean>("茶", 0) { error("unexpected paste") })
    }

    @Test
    fun sensitiveClipboardCleanupSurvivesFailureCancellationAndReplacement() = runBlocking {
        val clip = object : PasteClipboard {
            var owner: String? = null
            var refuseClear = false
            override suspend fun writeIfEmpty(label: String, text: String): Boolean {
                if (owner != null) return false
                owner = label
                return true
            }
            override suspend fun owns(label: String) = label == owner
            override suspend fun clearIfOwned(label: String) { if (!refuseClear && owns(label)) owner = null }
        }
        assertEquals(true, clip.withTemporaryText("抹茶", 0) { true })
        assertNull(clip.owner)
        assertEquals(false, clip.withTemporaryText("抹茶", 0) { false })
        assertNull(clip.owner)
        val entered = CompletableDeferred<Unit>()
        val job = launch { clip.withTemporaryText("抹茶", 0) { entered.complete(Unit); delay(10000) } }
        entered.await()
        job.cancelAndJoin()
        assertNull(clip.owner)
        clip.withTemporaryText("抹茶", 0) { clip.owner = "user" }
        assertEquals("user", clip.owner)
        assertNull(clip.withTemporaryText<Boolean>("抹茶", 0) { error("occupied clipboard") })
        assertEquals("user", clip.owner)
        clip.owner = null
        clip.refuseClear = true
        assertNull(clip.withTemporaryText("抹茶", 0) { true })
    }

    @Test
    fun restrictedEditorBlocksFirstHidKeyAndClearAcrossAllHardwareTextPaths() = runBlocking {
        for (reason in listOf("restricted_editor_no_connection", "a11y_password_field", "editor_occluded", "window_context_changed")) {
            val sent = mutableListOf<String>()
            var clipWrites = 0
            val espBridge = object : Esp32Bridge {
                override fun isReady() = true
                override fun isDisconnected() = false
                override fun connectOrScan() {}
                override fun maxPayloadBytes() = 512
                override suspend fun sendCommandAndWait(cmd: String, timeoutMs: Long): String? {
                    sent.add(cmd)
                    return """{"ok":true}"""
                }
                override fun sendEmergencyStopWithRetry() {}
                override fun getDisplayRotationDegrees() = 0
                override fun hasA11yService() = true
                override fun checkHardwareTextTarget(requireInputConnection: Boolean): String? = reason
                override suspend fun dispatchA11yNormTap(normX: Int, normY: Int, durationMs: Long, slipPxX: Float, slipPxY: Float) = true
                override val pasteClipboard = object : PasteClipboard {
                    override suspend fun canCheckOwnership() = false
                    override suspend fun writeIfEmpty(label: String, text: String): Boolean {
                        clipWrites++
                        return false
                    }
                    override suspend fun owns(label: String) = false
                    override suspend fun clearIfOwned(label: String) {}
                }
            }
            val exec = Esp32Executor(ActionIsolationGuard(currentPkgProvider = { pkg }), espBridge, ensureReadyPollDelayMs = 1L)
            val expectedCode = if (reason == "window_context_changed") "WINDOW_CONTEXT_CHANGED" else "TEXT_EDIT_UNVERIFIED"

            val directRes = exec.execute(
                JSONObject().put("type", "set_text").put("text", "lvcha").put("clear_first", true).put("direct_type", true),
                humanize = HumanizeMode.STEALTH,
            )
            assertFalse(directRes.ok)
            assertEquals(expectedCode, directRes.errorCode)
            assertEquals(reason, directRes.fallbackReason)

            val fallbackRes = exec.execute(
                JSONObject().put("type", "esp_paste_text").put("text", "lvcha").put("clear_first", true).put("submit", true),
                humanize = HumanizeMode.NATURAL,
            )
            assertFalse(fallbackRes.ok)
            assertEquals(expectedCode, fallbackRes.errorCode)

            val rawTextRes = exec.execute(JSONObject().put("type", "esp_text").put("text", "l"), humanize = HumanizeMode.OFF)
            assertFalse(rawTextRes.ok)
            assertEquals(expectedCode, rawTextRes.errorCode)

            val rawKeyRes = exec.execute(JSONObject().put("type", "esp_key").put("mod", 0).put("code", 15), humanize = HumanizeMode.OFF)
            assertFalse(rawKeyRes.ok)
            assertEquals(expectedCode, rawKeyRes.errorCode)

            assertTrue("Zero HID keys or clears may be sent for $reason: $sent", sent.isEmpty())
            assertEquals(0, clipWrites)
        }
    }

    @Test
    fun thirdPartyWindowSwitchMultiWindowAndLostOwnershipAlwaysStopSafely() = runBlocking {
        val engine = WeChatGuardEngine(WeChatIsolationConfig(sameDeviceDualMode = false))
        engine.onForegroundOrWindowChanged(pkg, nowMs = 1000L)
        var livePkg = pkg
        var liveWinId = 41
        var visibleWindows = listOf(VisibleWindowMeta(pkg = pkg, windowTitle = "Catalog", windowId = 41, zOrder = 0))
        var singleFocused = true

        val guard = ActionIsolationGuard(
            engineProvider = { engine },
            currentPkgProvider = { livePkg },
            currentWindowTitleProvider = { "Catalog" },
            currentWindowIdProvider = { liveWinId },
            screenLockedProvider = { false },
            nowMsProvider = { 1000L },
            visibleWindowsProvider = { visibleWindows },
            singleFocusedWindowCheckProvider = { expectedPkg, expectedWinId ->
                singleFocused && expectedPkg == livePkg && expectedWinId == liveWinId
            },
        )
        val action = JSONObject().put("type", "tap_coord").put("x", 400).put("y", 400)

        val (baseline, initBlocked) = guard.begin(action)
        assertNull(initBlocked)
        assertNotNull(baseline)

        // 1. Extra application panel (e.g. IME floating panel or split window) stops with WINDOW_CONTEXT_CHANGED
        visibleWindows = listOf(
            VisibleWindowMeta(pkg = pkg, windowTitle = "Catalog", windowId = 41, zOrder = 0),
            VisibleWindowMeta(pkg = "com.baidu.input_oppo", windowTitle = "InputPanel", windowId = 42, zOrder = 1),
        )
        val blocked = guard.verify(action, baseline)!!
        assertEquals("WINDOW_CONTEXT_CHANGED", blocked.errorCode)
        assertEquals("not_dispatched", blocked.effectiveDeliveryState())
        assertEquals("safe", blocked.effectiveRetryDisposition())

        // 2. Single window but unknown/unreadable root stops
        visibleWindows = listOf(VisibleWindowMeta(pkg = "", windowTitle = "", windowId = 41, rootReadable = false))
        assertEquals("WINDOW_CONTEXT_CHANGED", guard.verify(action, baseline)?.errorCode)

        // 3. Window ID lost (-1) or package cleared ("") stops
        visibleWindows = emptyList()
        liveWinId = -1
        assertEquals("WINDOW_CONTEXT_CHANGED", guard.verify(action, baseline)?.errorCode)
        liveWinId = 41
        livePkg = ""
        assertEquals("WINDOW_CONTEXT_CHANGED", guard.verify(action, baseline)?.errorCode)

        // 4. Single-window ownership / focus / occlusion check failing stops
        livePkg = pkg
        visibleWindows = listOf(VisibleWindowMeta(pkg = pkg, windowTitle = "Catalog", windowId = 41, zOrder = 0))
        singleFocused = false
        assertEquals("WINDOW_CONTEXT_CHANGED", guard.verify(action, baseline)?.errorCode)

        // 5. ListReader stops when multi-window snapshot is observed
        val multiWinSnap = page("茶").copy(windowCount = 2)
        val listRes = collect(listOf(multiWinSnap))
        assertFalse(listRes.getBoolean("ok"))
        assertEquals("window_changed", listRes.getString("stop_reason"))
        assertEquals("LIST_WINDOW_CHANGED", listRes.getString("error_code"))
        assertEquals(0, listRes.getInt("item_count"))
    }

    @Test
    fun edgeToEdgeStatusBarAndOwnFloatingBallAreAllowedWhileOverlaysAndShadesAreBlocked() {
        val typeSystem = android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM
        val typeApp = android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
        val typeA11yOverlay = android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY

        // Allowed: edge-to-edge top StatusBar (com.android.systemui and Android 16 empty rootPkg)
        assertTrue(
            com.touchlink.android.a11y.AgentAccessibilityService.isBenignNonOccludingSystemWindow(
                windowType = typeSystem, isFocused = false, isActive = false, isPip = false,
                rootPkg = "com.android.systemui",
                otherLeft = 0, otherTop = 0, otherRight = 1080, otherBottom = 120,
                appLeft = 0, appTop = 0, appRight = 1080, appBottom = 2376,
            ),
        )
        assertTrue(
            com.touchlink.android.a11y.AgentAccessibilityService.isBenignNonOccludingSystemWindow(
                windowType = typeSystem, isFocused = false, isActive = false, isPip = false,
                rootPkg = "",
                otherLeft = 0, otherTop = 0, otherRight = 1080, otherBottom = 120,
                appLeft = 0, appTop = 0, appRight = 1080, appBottom = 2376,
            ),
        )
        // Allowed: edge-to-edge bottom NavigationBar
        assertTrue(
            com.touchlink.android.a11y.AgentAccessibilityService.isBenignNonOccludingSystemWindow(
                windowType = typeSystem, isFocused = false, isActive = false, isPip = false,
                rootPkg = "com.android.systemui",
                otherLeft = 0, otherTop = 2280, otherRight = 1080, otherBottom = 2376,
                appLeft = 0, appTop = 0, appRight = 1080, appBottom = 2376,
            ),
        )
        // Allowed: TouchLink's own small unfocused floating ball (144x144 on right edge)
        assertTrue(
            com.touchlink.android.a11y.AgentAccessibilityService.isBenignNonOccludingSystemWindow(
                windowType = typeSystem, isFocused = false, isActive = false, isPip = false,
                rootPkg = "com.touchlink.android",
                otherLeft = 912, otherTop = 1710, otherRight = 1056, otherBottom = 1854,
                appLeft = 0, appTop = 0, appRight = 1080, appBottom = 2376,
            ),
        )
        assertTrue(
            com.touchlink.android.a11y.AgentAccessibilityService.isBenignNonOccludingSystemWindow(
                windowType = typeSystem, isFocused = false, isActive = false, isPip = false,
                rootPkg = "",
                otherLeft = 912, otherTop = 1710, otherRight = 1056, otherBottom = 1854,
                appLeft = 0, appTop = 0, appRight = 1080, appBottom = 2376,
            ),
        )

        // Rejected: focused/active system bar or notification shade
        assertFalse(
            com.touchlink.android.a11y.AgentAccessibilityService.isBenignNonOccludingSystemWindow(
                windowType = typeSystem, isFocused = true, isActive = false, isPip = false,
                rootPkg = "com.android.systemui",
                otherLeft = 0, otherTop = 0, otherRight = 1080, otherBottom = 120,
                appLeft = 0, appTop = 0, appRight = 1080, appBottom = 2376,
            ),
        )
        assertFalse(
            com.touchlink.android.a11y.AgentAccessibilityService.isBenignNonOccludingSystemWindow(
                windowType = typeSystem, isFocused = false, isActive = false, isPip = false,
                rootPkg = "com.android.systemui",
                otherLeft = 0, otherTop = 0, otherRight = 1080, otherBottom = 1200,
                appLeft = 0, appTop = 0, appRight = 1080, appBottom = 2376,
            ),
        )
        // Rejected: third-party or OEM security dialog / permission overlay
        assertFalse(
            com.touchlink.android.a11y.AgentAccessibilityService.isBenignNonOccludingSystemWindow(
                windowType = typeSystem, isFocused = false, isActive = false, isPip = false,
                rootPkg = "com.oplus.safecenter",
                otherLeft = 100, otherTop = 800, otherRight = 980, otherBottom = 1500,
                appLeft = 0, appTop = 0, appRight = 1080, appBottom = 2376,
            ),
        )
        // Rejected: centered unknown overlay (not docked edge bar or tiny edge ball)
        assertFalse(
            com.touchlink.android.a11y.AgentAccessibilityService.isBenignNonOccludingSystemWindow(
                windowType = typeSystem, isFocused = false, isActive = false, isPip = false,
                rootPkg = "",
                otherLeft = 340, otherTop = 900, otherRight = 740, otherBottom = 1200,
                appLeft = 0, appTop = 0, appRight = 1080, appBottom = 2376,
            ),
        )
        // Rejected: large own-package overlay (>5% screen area)
        assertFalse(
            com.touchlink.android.a11y.AgentAccessibilityService.isBenignNonOccludingSystemWindow(
                windowType = typeSystem, isFocused = false, isActive = false, isPip = false,
                rootPkg = "com.touchlink.android",
                otherLeft = 100, otherTop = 400, otherRight = 980, otherBottom = 1600,
                appLeft = 0, appTop = 0, appRight = 1080, appBottom = 2376,
            ),
        )
        // Rejected: non-TYPE_SYSTEM overlays (TYPE_APPLICATION / TYPE_ACCESSIBILITY_OVERLAY)
        assertFalse(
            com.touchlink.android.a11y.AgentAccessibilityService.isBenignNonOccludingSystemWindow(
                windowType = typeA11yOverlay, isFocused = false, isActive = false, isPip = false,
                rootPkg = "com.touchlink.android",
                otherLeft = 912, otherTop = 1710, otherRight = 1056, otherBottom = 1854,
                appLeft = 0, appTop = 0, appRight = 1080, appBottom = 2376,
            ),
        )
        assertFalse(
            com.touchlink.android.a11y.AgentAccessibilityService.isBenignNonOccludingSystemWindow(
                windowType = typeApp, isFocused = false, isActive = false, isPip = false,
                rootPkg = "com.android.systemui",
                otherLeft = 0, otherTop = 0, otherRight = 1080, otherBottom = 120,
                appLeft = 0, appTop = 0, appRight = 1080, appBottom = 2376,
            ),
        )
    }

    @Test
    fun resolveSnapshotNodeTargetRejectsEvictedSnapshotInsteadOfFallingBackToLatest() {
        val latestSnap = com.touchlink.android.a11y.UiTreeSnapshot(
            snapshotId = "snap_34",
            pkg = "com.android.settings",
            activity = ".Settings",
            windowCount = 1,
            imeVisible = false,
            screenW = 1080,
            screenH = 2376,
            nodes = listOf(
                com.touchlink.android.a11y.UiNodeSummary(
                    id = 2,
                    cls = "TextView",
                    res = "title",
                    text = "声音与振动",
                    desc = "",
                    bounds = intArrayOf(88, 155, 761, 182),
                    flags = listOf("clickable"),
                ),
            ),
            treeHash = "hash34",
            tsMs = 2000L,
        )

        // Evicted snapshot "snap_26" must NOT silently fall back to latestSnap ("snap_34") and collide on node_id=2!
        val (staleNode, _, staleErr) = com.touchlink.android.a11y.AgentAccessibilityService.resolveSnapshotNodeTarget(
            nodeId = 2,
            snapshotId = "snap_26",
            snapshotLookup = { null },
            latestSnapshot = latestSnap,
        )
        assertNull(staleNode)
        assertTrue(staleErr.orEmpty().contains("snap_26"))

        // Missing node_id in matching snapshot also returns stale error
        val (missingNode, _, missingErr) = com.touchlink.android.a11y.AgentAccessibilityService.resolveSnapshotNodeTarget(
            nodeId = 999,
            snapshotId = "snap_34",
            snapshotLookup = { if (it == "snap_34") latestSnap else null },
            latestSnapshot = latestSnap,
        )
        assertNull(missingNode)
        assertTrue(missingErr.orEmpty().contains("#999"))

        // Valid node_id in matching snapshot succeeds
        val (okNode, _, okErr) = com.touchlink.android.a11y.AgentAccessibilityService.resolveSnapshotNodeTarget(
            nodeId = 2,
            snapshotId = "snap_34",
            snapshotLookup = { if (it == "snap_34") latestSnap else null },
            latestSnapshot = latestSnap,
        )
        assertNotNull(okNode)
        assertEquals("声音与振动", okNode!!.text)
        assertNull(okErr)
    }
}
