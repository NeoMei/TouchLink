package com.touchlink.android.exec

import android.app.Application
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.ObserveTreeDiagStage
import com.touchlink.android.a11y.ScreenshotCaptureResult
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.a11y.UiTreeExtractDiagStats
import com.touchlink.android.a11y.UiTreeSnapshot
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.capture.ScreenCaptureManager
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.net.RpcDispatcher
import com.touchlink.android.overlay.CaptureOverlayGate
import com.touchlink.android.wechat.ContactVerificationRole
import com.touchlink.android.wechat.GuardDecision
import com.touchlink.android.wechat.OBSERVE_PURPOSE_UNREAD_RECONCILE
import com.touchlink.android.wechat.ProfileProbeSnapshot
import com.touchlink.android.wechat.ScopedMediaProjectionConsentHelper
import com.touchlink.android.wechat.UNREAD_RECONCILE_DIAG_TTL_MS
import com.touchlink.android.wechat.UnreadReconcileBindingEpoch
import com.touchlink.android.wechat.UnreadReconcileDiagKind
import com.touchlink.android.wechat.VisibleWindowMeta
import com.touchlink.android.wechat.WECHAT_PACKAGE
import com.touchlink.android.wechat.WeChatBindingSnapshot
import com.touchlink.android.wechat.WeChatGuardEngine
import com.touchlink.android.wechat.WeChatIsolationConfig
import com.touchlink.android.wechat.WeChatIsolationController
import com.touchlink.android.wechat.WeChatManagedProfileState
import com.touchlink.android.wechat.WeChatUiGuidance
import com.touchlink.android.wechat.WeChatWindowSource
import com.touchlink.android.wechat.WindowObservationInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ObservationGuardHelperTest {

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

    private fun chatNodes(title: String, msg: String): List<UiNodeSummary> = listOf(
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

    @Test
    fun imageOnlyObservationPreservesVerificationAndEnforcesAccountWindowAndLockGuards() {
        val engine = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundAccountName = "客服A",
                boundWechatId = "wxid_cs_primary",
            )
        )
        engine.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "林女士", nowMs = 10_000L)
        engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 41,
                nodeCount = 4,
                nodes = meNodes("wxid_cs_primary"),
                nowMs = 10_100L,
            )
        )
        engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 41,
                nodeCount = 4,
                nodes = chatNodes("林女士", "你好"),
                nowMs = 10_200L,
            )
        )
        val verified = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 41,
                nodeCount = 3,
                nodes = profileNodes("林女士", "wxid_lin_1"),
                nowMs = 10_300L,
            )
        )
        assertTrue(verified.ok)

        val preserved = ObservationGuardHelper.resolveGuardDecision(
            engine = engine,
            screenUnlocked = true,
            hasA11y = true,
            fallbackPkg = WECHAT_PACKAGE,
            onScreenLockedOrInvalidated = { engine.onScreenLockedOrOff() },
            evaluateLiveTree = {
                engine.onWindowObservation(
                    WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        activity = ".ui.LauncherUI",
                        windowId = 41,
                        nodeCount = 4,
                        nodes = chatNodes("林女士", "你好"),
                        nowMs = 10_400L,
                    )
                )
            },
        )
        assertTrue(preserved.allowed)
        assertEquals(WeChatWindowSource.PRIMARY_VERIFIED, preserved.source)
        assertNotNull(engine.getActiveVerifiedContact(10_400L))

        val accountSwitched = ObservationGuardHelper.resolveGuardDecision(
            engine = engine,
            screenUnlocked = true,
            hasA11y = true,
            fallbackPkg = WECHAT_PACKAGE,
            onScreenLockedOrInvalidated = { engine.onScreenLockedOrOff() },
            evaluateLiveTree = {
                engine.onWindowObservation(
                    WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        activity = ".ui.LauncherUI",
                        windowId = 41,
                        nodeCount = 4,
                        nodes = meNodes("wxid_other_account"),
                        nowMs = 10_500L,
                    )
                )
            },
        )
        assertFalse(accountSwitched.allowed)
        assertEquals("IN_APP_ACCOUNT_SWITCHED", accountSwitched.errorCode)
        assertNull(engine.getActiveVerifiedContact(10_500L))

        engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 42,
                nodeCount = 4,
                nodes = meNodes("wxid_cs_primary"),
                nowMs = 11_000L,
            )
        )
        val windowChanged = ObservationGuardHelper.resolveGuardDecision(
            engine = engine,
            screenUnlocked = true,
            hasA11y = true,
            fallbackPkg = WECHAT_PACKAGE,
            onScreenLockedOrInvalidated = { engine.onScreenLockedOrOff() },
            evaluateLiveTree = {
                engine.onWindowObservation(
                    WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        activity = ".ui.LauncherUI",
                        windowId = 99,
                        nodeCount = 4,
                        nodes = chatNodes("林女士", "你好"),
                        nowMs = 11_100L,
                    )
                )
            },
        )
        assertFalse(windowChanged.allowed)
        assertEquals("WECHAT_SOURCE_UNKNOWN", windowChanged.errorCode)

        engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 43,
                nodeCount = 4,
                nodes = meNodes("wxid_cs_primary"),
                nowMs = 12_000L,
            )
        )
        val locked = ObservationGuardHelper.resolveGuardDecision(
            engine = engine,
            screenUnlocked = false,
            hasA11y = true,
            fallbackPkg = WECHAT_PACKAGE,
            onScreenLockedOrInvalidated = { engine.onScreenLockedOrOff() },
            evaluateLiveTree = {
                engine.checkScreenshotAllowed(12_100L)
            },
        )
        assertFalse(locked.allowed)
        assertEquals("SCREEN_LOCKED", locked.errorCode)
        assertFalse(engine.checkScreenshotAllowed(12_200L).allowed)

        engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 44,
                nodeCount = 4,
                nodes = meNodes("wxid_cs_primary"),
                nowMs = 13_000L,
            )
        )
        val noA11yOnWeChat = ObservationGuardHelper.resolveGuardDecision(
            engine = engine,
            screenUnlocked = true,
            hasA11y = false,
            fallbackPkg = WECHAT_PACKAGE,
            onScreenLockedOrInvalidated = { engine.onScreenLockedOrOff() },
            evaluateLiveTree = null,
        )
        assertFalse(noA11yOnWeChat.allowed)
        assertEquals("WECHAT_SOURCE_UNKNOWN", noA11yOnWeChat.errorCode)
        assertFalse(engine.checkScreenshotAllowed(13_100L).allowed)

        engine.onForegroundOrWindowChanged("com.android.settings", nowMs = 14_000L)
        val nonWeChatNoA11y = ObservationGuardHelper.resolveGuardDecision(
            engine = engine,
            screenUnlocked = true,
            hasA11y = false,
            fallbackPkg = "com.android.settings",
            onScreenLockedOrInvalidated = { engine.onScreenLockedOrOff() },
            evaluateLiveTree = null,
        )
        assertTrue(nonWeChatNoA11y.allowed)
        assertEquals(WeChatWindowSource.NON_WECHAT, nonWeChatNoA11y.source)
    }

    private class FakeObservationBridge(
        private val engine: WeChatGuardEngine,
    ) : ObservationBridge {
        var unlocked = true
        var pkg = "com.android.settings"
        var activity = ".Settings"
        var windowId = 10
        var visibleWindows: List<VisibleWindowMeta> = emptyList()
        var nodes: List<UiNodeSummary> = emptyList()
        var toasts: List<String> = emptyList()
        var events: List<String> = emptyList()
        var a11yShotResult = ScreenshotCaptureResult("A11Y_B64", "a11y", blocked = false, visualHash = "vh_1")
        var projectionActive = false
        var projectionResult = ScreenshotCaptureResult("PROJ_B64", "media_projection", blocked = false)
        var onBeforeTakeScreenshot: (() -> Unit)? = null
        var onBeforeMediaProjection: (() -> Unit)? = null
        var clearObsCachesCalls = 0
        var clearCapCacheCalls = 0
        var invalidatedBeforeCutoffs = mutableListOf<Long>()
        var nowMs = 50_000L
        var a11yEnabled = true
        var returnNullTreeSnapshot = false
        var customDebugStats: UiTreeExtractDiagStats? = null

        override fun hasA11y(): Boolean = a11yEnabled
        override fun isDeviceUnlocked(): Boolean = unlocked
        override fun currentPackage(): String = pkg
        override fun currentActivity(): String = activity
        override fun currentActiveWindowId(): Int = windowId

        override fun captureUiTree(maxNodes: Int, maskPasswords: Boolean, updateCache: Boolean): UiTreeSnapshot? {
            if (returnNullTreeSnapshot) return null
            val dec = evaluateLiveGuard()
            return if (!dec.allowed) {
                UiTreeSnapshot(
                    tsMs = nowMs,
                    pkg = if (dec.source == WeChatWindowSource.NON_WECHAT) pkg else WECHAT_PACKAGE,
                    activity = "",
                    screenW = 1080,
                    screenH = 2400,
                    treeHash = "blocked_${dec.source.wire}",
                    nodes = emptyList(),
                    windowCount = visibleWindows.size.coerceAtLeast(1),
                    snapshotId = "snap_blocked",
                )
            } else {
                UiTreeSnapshot(
                    tsMs = nowMs,
                    pkg = pkg,
                    activity = activity,
                    screenW = 1080,
                    screenH = 2400,
                    treeHash = "hash_${pkg}_$windowId",
                    nodes = nodes,
                    windowCount = visibleWindows.size.coerceAtLeast(1),
                    snapshotId = "snap_${pkg}_$windowId",
                    debugStats = customDebugStats,
                )
            }
        }

        override fun evaluateLiveGuard(): GuardDecision {
            return engine.onWindowObservation(
                WindowObservationInput(
                    pkg = pkg,
                    activity = activity,
                    windowId = windowId,
                    nodeCount = nodes.size,
                    nodes = nodes,
                    nowMs = nowMs,
                    visibleWindows = visibleWindows,
                )
            )
        }

        override fun getRecentToasts(windowMs: Long): List<String> = toasts
        override fun eventsSince(sinceMs: Long): List<String> = events
        override fun clearObservationCaches() { clearObsCachesCalls++ }
        override fun getDisplaySize(): Pair<Int, Int> = 1080 to 2400
        override fun supportsA11yScreenshot(): Boolean = true

        override suspend fun takeA11yScreenshot(
            quality: Int,
            maxDim: Int,
            somNodes: List<UiNodeSummary>?,
            overlayGate: CaptureOverlayGate?,
        ): ScreenshotCaptureResult {
            onBeforeTakeScreenshot?.invoke()
            return a11yShotResult
        }

        override fun isScreenCaptureActive(): Boolean = projectionActive
        override fun invalidateScreenCaptureAtOrBefore(cutoffMs: Long) { invalidatedBeforeCutoffs.add(cutoffMs) }
        override fun clearScreenCaptureCache() { clearCapCacheCalls++ }

        override suspend fun captureMediaProjection(
            somNodes: List<UiNodeSummary>?,
            quality: Int,
            minFrameTimeMs: Long,
        ): ScreenshotCaptureResult {
            onBeforeMediaProjection?.invoke()
            return projectionResult
        }
    }

    @Test
    fun observationCollectorBlocksMultiWindowCloneScrubsAllDerivedDataAndDetectsCaptureWindowChange() = runBlocking {
        val engine = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundAccountName = "客服A",
                boundWechatId = "wxid_cs_primary",
            )
        )
        val bridge = FakeObservationBridge(engine)
        val collector = ObservationCollector(engine, bridge)

        bridge.pkg = WECHAT_PACKAGE
        bridge.activity = ".ui.LauncherUI"
        bridge.windowId = 41
        bridge.visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 41, zOrder = 0))
        bridge.nodes = meNodes("wxid_cs_primary")
        val primaryMeObs = collector.collectDetailed(includeTree = true, includeScreenshot = true)
        assertFalse(primaryMeObs.screenshotBlocked)
        assertEquals("A11Y_B64", primaryMeObs.screenshotB64)
        assertNotNull(primaryMeObs.snapshot)
        assertEquals(4, primaryMeObs.envelope.getInt("node_count"))

        bridge.pkg = "com.android.settings"
        bridge.activity = ".Settings"
        bridge.windowId = 201
        bridge.visibleWindows = listOf(
            VisibleWindowMeta(pkg = "com.android.settings", windowTitle = "设置", windowId = 201, zOrder = 0),
            VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信(分身)", windowId = 999, zOrder = 1),
        )
        bridge.nodes = listOf(node(1, text = "分身私密标题正文"))
        bridge.toasts = listOf("分身Toast")
        bridge.events = listOf("VIEW_CLICKED:分身")
        val splitCloneObs = collector.collectDetailed(includeTree = true, includeScreenshot = true)
        assertNull(splitCloneObs.snapshot)
        assertNull(splitCloneObs.screenshotB64)
        assertTrue(splitCloneObs.screenshotBlocked)
        assertTrue(splitCloneObs.envelope.getBoolean("isolation_blocked"))
        assertEquals("CLONE_WINDOW_FORBIDDEN", splitCloneObs.envelope.getString("block_error_code"))
        assertEquals(0, splitCloneObs.envelope.getInt("node_count"))
        assertEquals(0, splitCloneObs.envelope.getJSONArray("nodes").length())
        assertEquals("", splitCloneObs.envelope.getString("activity"))
        assertFalse(splitCloneObs.envelope.has("ui_diff"))
        assertFalse(splitCloneObs.envelope.has("recent_toasts"))
        assertFalse(splitCloneObs.envelope.has("last_action_events"))
        assertFalse(splitCloneObs.envelope.has("window_title"))
        assertEquals("blocked_wechat_isolation", splitCloneObs.envelope.getString("screenshot_source"))
        assertTrue(bridge.clearObsCachesCalls >= 1)
        assertTrue(bridge.clearCapCacheCalls >= 1)

        bridge.pkg = "com.android.settings"
        bridge.activity = ".Settings"
        bridge.windowId = 202
        bridge.visibleWindows = listOf(
            VisibleWindowMeta(pkg = "com.android.settings", windowTitle = "设置", windowId = 202, zOrder = 0),
            VisibleWindowMeta(pkg = "com.android.chrome", windowTitle = "Chrome", windowId = 203, zOrder = 1),
        )
        bridge.nodes = listOf(node(1, text = "WLAN"))
        bridge.toasts = emptyList()
        bridge.events = emptyList()
        val cleanNonWeChatObs = collector.collectDetailed(includeTree = true, includeScreenshot = true)
        assertFalse(cleanNonWeChatObs.screenshotBlocked)
        assertEquals("A11Y_B64", cleanNonWeChatObs.screenshotB64)
        assertFalse(cleanNonWeChatObs.envelope.has("ui_diff"))

        bridge.onBeforeTakeScreenshot = {
            bridge.visibleWindows = listOf(
                VisibleWindowMeta(pkg = "com.android.settings", windowTitle = "设置", windowId = 202, zOrder = 0),
                VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信(分身)", windowId = 999, zOrder = 1),
            )
            bridge.nowMs += 50L
        }
        val switchedMidShot = collector.collectDetailed(includeTree = true, includeScreenshot = true)
        assertNull(switchedMidShot.snapshot)
        assertNull(switchedMidShot.screenshotB64)
        assertTrue(switchedMidShot.screenshotBlocked)
        assertTrue(switchedMidShot.envelope.getBoolean("isolation_blocked"))
        assertEquals("CLONE_WINDOW_FORBIDDEN", switchedMidShot.envelope.getString("block_error_code"))
        assertFalse(switchedMidShot.envelope.has("ui_diff"))
        assertEquals(0, switchedMidShot.envelope.getInt("node_count"))

        bridge.onBeforeTakeScreenshot = null
        bridge.pkg = WECHAT_PACKAGE
        bridge.activity = ".ui.LauncherUI"
        bridge.windowId = 41
        bridge.visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 41, zOrder = 0))
        bridge.nodes = meNodes("wxid_cs_primary")
        bridge.nowMs += 100L
        val verifiedSetup = collector.collectDetailed(includeTree = true, includeScreenshot = false)
        assertFalse(verifiedSetup.screenshotBlocked)

        bridge.nodes = chatNodes("林女士", "你好")
        bridge.a11yShotResult = ScreenshotCaptureResult(null, "a11y", blocked = false)
        bridge.projectionActive = true
        bridge.onBeforeMediaProjection = {
            bridge.windowId = 77
            bridge.visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 77, zOrder = 0))
            bridge.nowMs += 50L
        }
        val projWinChanged = collector.collectDetailed(includeTree = true, includeScreenshot = true)
        assertNull(projWinChanged.snapshot)
        assertNull(projWinChanged.screenshotB64)
        assertTrue(projWinChanged.screenshotBlocked)
        assertTrue(projWinChanged.envelope.getBoolean("isolation_blocked"))
        assertTrue(bridge.invalidatedBeforeCutoffs.isNotEmpty())
    }

    @Test
    fun observeTreeDiagnosticsClassifyAllStagesContainCountsAndEnumsOnlyAndExcludeRelease() {
        val engine = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundAccountName = "客服A",
                boundWechatId = "wxid_cs_primary",
            )
        )
        val bridge = FakeObservationBridge(engine)
        val collector = ObservationCollector(engine, bridge)

        // 1. Positive: primary verified WeChat session returns non-empty nodes & OK stage
        bridge.pkg = WECHAT_PACKAGE
        bridge.activity = ".ui.LauncherUI"
        bridge.windowId = 41
        bridge.visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信(2)", windowId = 41, zOrder = 0))
        bridge.nodes = meNodes("wxid_cs_primary")
        val okObs = runBlocking { collector.collectDetailed(includeTree = true, includeScreenshot = false, maxNodes = 120) }
        assertTrue(okObs.envelope.getJSONArray("nodes").length() > 0)
        assertEquals("primary_verified", okObs.envelope.getString("wechat_window_source"))
        assertFalse(okObs.envelope.getBoolean("isolation_blocked"))
        assertEquals(ObserveTreeDiagStage.OK, okObs.treeDiagStats?.resolveStage(true, false, okObs.envelope.getJSONArray("nodes").length(), okObs.envelope.getJSONArray("nodes").length()))
        if (com.touchlink.android.BuildConfig.DEBUG) assertTrue(okObs.debugDiagnostic.startsWith("OBS_TREE_DIAG stage=OK ")) else assertEquals("", okObs.debugDiagnostic)

        // 2. Empty nodes while source verified via OCR fallback (simulated verifiedPrimaryByOcr -> empty tree):
        // verify each failure stage classification without leaking secrets or touching guards.
        val forbiddenTokens = listOf("微信(2)", "wxid_cs_primary", "林女士", "客服A", "41", "com.tencent.mm")
        val stageCases = listOf(
            ObserveTreeDiagStage.EMPTY_WINDOWS to UiTreeExtractDiagStats(
                rawWindowCount = 0, appWindowCount = 0, guardAllowed = true, postGuardAllowed = true,
            ),
            ObserveTreeDiagStage.NO_APP_ROOT to UiTreeExtractDiagStats(
                rawWindowCount = 2, appWindowCount = 0, visibleMetaCount = 1, readableMetaCount = 1, guardAllowed = true, postGuardAllowed = true,
            ),
            ObserveTreeDiagStage.ZERO_CHILD_ROOT to UiTreeExtractDiagStats(
                rawWindowCount = 1, appWindowCount = 1, visibleMetaCount = 1, readableMetaCount = 1,
                rootNonNullCount = 1, rootZeroChildCount = 1, visitedNodeCount = 1, guardAllowed = true, postGuardAllowed = true,
            ),
            ObserveTreeDiagStage.IME_OCCLUDED_ALL to UiTreeExtractDiagStats(
                rawWindowCount = 2, appWindowCount = 1, visibleMetaCount = 1, readableMetaCount = 1,
                rootNonNullCount = 1, visitedNodeCount = 24, validBoundsCount = 18, meaningfulCount = 8,
                imeEffective = true, imeAbnormalBounds = false, imeOccludedCount = 8, extractedNodeCount = 0, guardAllowed = true, postGuardAllowed = true,
            ),
            ObserveTreeDiagStage.IME_ABNORMAL_OCCLUDED_ALL to UiTreeExtractDiagStats(
                rawWindowCount = 2, appWindowCount = 1, visibleMetaCount = 1, readableMetaCount = 1,
                rootNonNullCount = 1, visitedNodeCount = 24, validBoundsCount = 18, meaningfulCount = 8,
                imeEffective = true, imeAbnormalBounds = true, imeOccludedCount = 8, extractedNodeCount = 0, guardAllowed = true, postGuardAllowed = true,
            ),
            ObserveTreeDiagStage.FILTERED_EMPTY to UiTreeExtractDiagStats(
                rawWindowCount = 1, appWindowCount = 1, visibleMetaCount = 1, readableMetaCount = 1,
                rootNonNullCount = 1, visitedNodeCount = 15, validBoundsCount = 0, meaningfulCount = 0,
                extractedNodeCount = 0, guardAllowed = true, postGuardAllowed = true,
            ),
            ObserveTreeDiagStage.BLOCKED_EXTRACTOR to UiTreeExtractDiagStats(
                rawWindowCount = 2, appWindowCount = 2, extractorBlocked = true, guardAllowed = true, postGuardAllowed = true,
            ),
            ObserveTreeDiagStage.GUARD_BLOCKED to UiTreeExtractDiagStats(
                rawWindowCount = 1, appWindowCount = 1, extractedNodeCount = 5, guardAllowed = false, postGuardAllowed = false, guardStrippedNodes = true,
            ),
        )
        val diagPattern = Regex(
            "^OBS_TREE_DIAG stage=[A-Z_]+ raw_win=\\d+ app_win=\\d+ meta=\\d+/\\d+ " +
                "root_ok=\\d+ root_ref=\\d+ zero_child=\\d+ active_fb=(true|false) " +
                "visit=\\d+ bounds=\\d+ mean=\\d+ ime_eff=(true|false) ime_abn=(true|false) ime_drop=\\d+ " +
                "modal_drop=\\d+ dedup=\\d+ ext=\\d+ ext_blk=(true|false) " +
                "guard=(true|false)/(true|false) guard_strip=(true|false) inc_tree=(true|false) env_n=\\d+ rpc_n=\\d+$"
        )
        for ((expectedStage, stats) in stageCases) {
            val line = formatObserveTreeDiagnostic(
                stats = stats,
                includeTree = true,
                bridgeNull = false,
                guardAllowed = stats.guardAllowed,
                postGuardAllowed = stats.postGuardAllowed,
                guardStrippedNodes = stats.guardStrippedNodes,
                envelopeNodeCount = 0,
                rpcNodeCount = 0,
                debugEnabled = true,
            )
            assertTrue("$expectedStage bad format: $line", diagPattern.matches(line))
            assertTrue("$expectedStage wrong stage: $line", line.contains("stage=${expectedStage.name} "))
            for (secret in forbiddenTokens) {
                assertFalse("Diagnostic leaked '$secret': $line", line.contains(secret))
            }
            // Release exclusion: debugEnabled=false MUST emit empty string
            assertEquals(
                "",
                formatObserveTreeDiagnostic(
                    stats = stats,
                    includeTree = true,
                    bridgeNull = false,
                    guardAllowed = stats.guardAllowed,
                    postGuardAllowed = stats.postGuardAllowed,
                    guardStrippedNodes = stats.guardStrippedNodes,
                    envelopeNodeCount = 0,
                    rpcNodeCount = 0,
                    debugEnabled = false,
                ),
            )
        }

        // 3. OCR-verified primary session + empty nodes reproduces "source allowed, empty nodes" with exact debug classification (never cache substitution)
        val ocrEngine = WeChatGuardEngine(WeChatIsolationConfig(boundWechatId = "wxid_cs_primary")).also { eng ->
            eng.verifyPrimaryFromLocalOcr("wxid_cs_primary", windowId = 41, nowMs = bridge.nowMs)
        }
        val verifiedCollector = ObservationCollector(ocrEngine, bridge)
        bridge.pkg = WECHAT_PACKAGE
        bridge.activity = ".ui.LauncherUI"
        bridge.visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信(2)", windowId = 41, zOrder = 0))
        bridge.nodes = emptyList()
        bridge.windowId = 41
        val emptyLive = runBlocking { verifiedCollector.collectDetailed(includeTree = true, includeScreenshot = false, maxNodes = 120) }
        assertEquals("primary_verified", emptyLive.envelope.getString("wechat_window_source"))
        assertFalse(emptyLive.envelope.getBoolean("isolation_blocked"))
        assertEquals(0, emptyLive.envelope.getJSONArray("nodes").length())
        assertEquals(0, emptyLive.envelope.getInt("node_count"))
        if (com.touchlink.android.BuildConfig.DEBUG) {
            assertTrue(emptyLive.debugDiagnostic.contains("guard=true/true"))
            assertTrue(emptyLive.debugDiagnostic.contains("stage="))
        } else {
            assertEquals("", emptyLive.debugDiagnostic)
        }
        // Wire envelope MUST NOT contain debug diagnostic fields
        assertFalse(emptyLive.envelope.has("debugStats"))
        assertFalse(emptyLive.envelope.has("debug_tree_diag"))
    }

    @Test
    fun rpcObserveDiagnosticDistinguishesBridgeNullEmptyWindowsAndBlockedWithoutReleaseLeak() {
        val engine = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundAccountName = "客服A",
                boundWechatId = "wxid_cs_primary",
            )
        )
        val bridge = FakeObservationBridge(engine)
        val collector = ObservationCollector(engine, bridge)
        val app = Application()
        val sc = ScreenCaptureManager(app)
        val router = HybridActionRouter(IntentExecutor(app), A11yExecutor(), Esp32Executor(app))
        val rpcScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val dispatcher = RpcDispatcher(
                context = app,
                scope = rpcScope,
                router = router,
                batchRunner = BatchRunner(router, ObservationCollector(app, sc, null)),
                observer = ObservationCollector(app, sc, null),
                screenCapture = sc,
                onTaskUiUpdate = { _, _, _ -> },
            )

            // 1. Unblocked + bridge returns null snapshot -> collectDetailed populates default non-null treeDiagStats,
            //    yet RpcDispatcher MUST classify BRIDGE_NULL (NOT EMPTY_WINDOWS)
            bridge.pkg = "com.android.settings"
            bridge.activity = ".Settings"
            bridge.windowId = 10
            bridge.a11yEnabled = false
            val bridgeNullObs = runBlocking { collector.collectDetailed(includeTree = true, includeScreenshot = false) }
            assertNull(bridgeNullObs.snapshot)
            assertNotNull(bridgeNullObs.treeDiagStats)
            assertTrue(bridgeNullObs.bridgeNull)
            if (com.touchlink.android.BuildConfig.DEBUG) assertTrue(bridgeNullObs.debugDiagnostic.contains("stage=BRIDGE_NULL")) else assertEquals("", bridgeNullObs.debugDiagnostic)

            AgentRuntime.clearLogs()
            val bridgeNullRpc = dispatcher.buildObserveRpcResult(bridgeNullObs, includeTree = true, debugEnabled = true)
            assertTrue(bridgeNullRpc.getBoolean("ok"))
            val bridgeNullLogs = AgentRuntime.logs.value.filter { it.tag == "OBS_DIAG" }
            assertEquals(1, bridgeNullLogs.size)
            assertTrue(bridgeNullLogs[0].message.contains("stage=BRIDGE_NULL"))
            assertFalse(bridgeNullLogs[0].message.contains("stage=EMPTY_WINDOWS"))
            assertEquals("OBS_TREE_DIAG stage=BRIDGE_NULL", bridgeNullLogs[0].message.substringBefore(" raw_win="))
            assertFalse(bridgeNullRpc.getJSONObject("observation").has("debugDiagnostic"))
            assertFalse(bridgeNullRpc.getJSONObject("observation").has("debugStats"))

            // Also verify captureUiTree == null while a11yEnabled == true (unblocked) -> BRIDGE_NULL
            bridge.a11yEnabled = true
            bridge.returnNullTreeSnapshot = true
            val captureNullObs = runBlocking { collector.collectDetailed(includeTree = true, includeScreenshot = false) }
            assertNull(captureNullObs.snapshot)
            assertNotNull(captureNullObs.treeDiagStats)
            assertTrue(captureNullObs.bridgeNull)
            val captureNullDiag = dispatcher.resolveObserveRpcDiagnostic(captureNullObs, includeTree = true, rpcNodeCount = 0, debugEnabled = true)
            assertNotNull(captureNullDiag)
            assertTrue(captureNullDiag!!.contains("stage=BRIDGE_NULL"))

            // 2. Unblocked + non-null empty snapshot (0 windows) -> EMPTY_WINDOWS (not BRIDGE_NULL)
            bridge.returnNullTreeSnapshot = false
            bridge.visibleWindows = emptyList()
            bridge.nodes = emptyList()
            val emptyWinObs = runBlocking { collector.collectDetailed(includeTree = true, includeScreenshot = false) }
            assertNotNull(emptyWinObs.snapshot)
            assertFalse(emptyWinObs.bridgeNull)
            if (com.touchlink.android.BuildConfig.DEBUG) assertTrue(emptyWinObs.debugDiagnostic.contains("stage=EMPTY_WINDOWS")) else assertEquals("", emptyWinObs.debugDiagnostic)

            AgentRuntime.clearLogs()
            val emptyWinRpc = dispatcher.buildObserveRpcResult(emptyWinObs, includeTree = true, debugEnabled = true)
            val emptyWinLogs = AgentRuntime.logs.value.filter { it.tag == "OBS_DIAG" }
            assertEquals(1, emptyWinLogs.size)
            assertTrue(emptyWinLogs[0].message.contains("stage=EMPTY_WINDOWS"))
            assertFalse(emptyWinLogs[0].message.contains("stage=BRIDGE_NULL"))
            assertFalse(emptyWinRpc.getJSONObject("observation").has("debugDiagnostic"))

            // 3. Blocked (clone / unverified WeChat) where capturedForGuard != null but returnBlocked clears snapshot ->
            //    MUST classify GUARD_BLOCKED (NOT BRIDGE_NULL), preserve isolation & redact any sensitive text
            bridge.pkg = WECHAT_PACKAGE
            bridge.activity = ".ui.LauncherUI"
            bridge.windowId = 99
            bridge.visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信(分身)", windowId = 99, zOrder = 0))
            bridge.nodes = chatNodes("机密客户B", "私密正文不能泄露")
            val blockedObs = runBlocking { collector.collectDetailed(includeTree = true, includeScreenshot = false) }
            assertNull(blockedObs.snapshot)
            assertFalse(blockedObs.bridgeNull)
            assertTrue(blockedObs.envelope.getBoolean("isolation_blocked"))
            assertEquals(0, blockedObs.envelope.getInt("node_count"))
            if (com.touchlink.android.BuildConfig.DEBUG) assertTrue(blockedObs.debugDiagnostic.contains("stage=GUARD_BLOCKED")) else assertEquals("", blockedObs.debugDiagnostic)

            AgentRuntime.clearLogs()
            val blockedRpc = dispatcher.buildObserveRpcResult(blockedObs, includeTree = true, debugEnabled = true)
            val blockedLogs = AgentRuntime.logs.value.filter { it.tag == "OBS_DIAG" }
            assertEquals(1, blockedLogs.size)
            assertTrue(blockedLogs[0].message.contains("stage=GUARD_BLOCKED"))
            assertFalse(blockedLogs[0].message.contains("stage=BRIDGE_NULL"))
            assertFalse(blockedLogs[0].message.contains("机密客户B"))
            assertFalse(blockedLogs[0].message.contains("私密正文不能泄露"))
            val blockedWireObs = blockedRpc.getJSONObject("observation")
            assertTrue(blockedWireObs.getBoolean("isolation_blocked"))
            assertEquals(0, blockedWireObs.getJSONArray("nodes").length())
            assertFalse(blockedWireObs.toString().contains("私密正文不能泄露"))
            assertFalse(blockedWireObs.has("debugDiagnostic"))
            assertFalse(blockedWireObs.has("debugStats"))

            // 4. Release mode (debugEnabled = false) MUST NOT emit any OBS_DIAG log or diagnostic payload
            AgentRuntime.clearLogs()
            val releaseRpc = dispatcher.buildObserveRpcResult(bridgeNullObs, includeTree = true, debugEnabled = false)
            assertEquals(0, AgentRuntime.logs.value.count { it.tag == "OBS_DIAG" })
            assertNull(dispatcher.resolveObserveRpcDiagnostic(bridgeNullObs, includeTree = true, rpcNodeCount = 0, debugEnabled = false))
            assertFalse(releaseRpc.getJSONObject("observation").toString().contains("OBS_TREE_DIAG"))
            assertFalse(releaseRpc.getJSONObject("observation").has("debugDiagnostic"))
        } finally {
            rpcScope.cancel()
        }
    }

    @Test
    fun unreadReconcileZeroChildDiagIsPurposeScopedAndInvalidatesOnEpochWindowContentAndTtl() {
        val engine = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundAccountName = "客服A",
                boundWechatId = "wxid_primary_1",
                subscriptionId = "sub_1",
                bindingVersion = 1,
                managedProfileActive = true,
            )
        ).also { eng ->
            eng.verifyPrimaryFromLocalOcr("wxid_primary_1", windowId = 41, nowMs = 50_000L)
        }
        val bridge = FakeObservationBridge(engine)
        val collector = ObservationCollector(engine, bridge)
        val app = Application()
        val sc = ScreenCaptureManager(app)
        val router = HybridActionRouter(IntentExecutor(app), A11yExecutor(), Esp32Executor(app))
        val rpcScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val dispatcher = RpcDispatcher(
                context = app,
                scope = rpcScope,
                router = router,
                batchRunner = BatchRunner(router, ObservationCollector(app, sc, null)),
                observer = ObservationCollector(app, sc, null),
                screenCapture = sc,
                onTaskUiUpdate = { _, _, _ -> },
            )
            val baseT = 1_000_000L
            AgentRuntime.resetUnreadReconcileDiag()
            AgentRuntime.updateBindingEpochIdentity("sub_1", "dev_1", 1, "wxid_primary_1")

            // 1. Non-reconcile observe RPC (empty WeChat ZERO_CHILD_ROOT or empty Settings) MUST NOT populate unread reconcile diag
            bridge.pkg = WECHAT_PACKAGE
            bridge.activity = ".ui.LauncherUI"
            bridge.windowId = 41
            bridge.visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 41, zOrder = 0))
            bridge.nodes = emptyList()
            bridge.customDebugStats = UiTreeExtractDiagStats(
                rawWindowCount = 1, appWindowCount = 1, visibleMetaCount = 1, readableMetaCount = 1,
                rootNonNullCount = 1, rootRefreshedCount = 2, rootZeroChildCount = 1, visitedNodeCount = 1,
            )
            val zeroChildObs = runBlocking { collector.collectDetailed(includeTree = true, includeScreenshot = false) }
            dispatcher.recordUnreadReconcileIfRequested(org.json.JSONObject(), zeroChildObs, includeTree = true, nowMs = baseT)
            dispatcher.recordUnreadReconcileIfRequested(
                org.json.JSONObject().put("purpose", "workflow_observe"),
                zeroChildObs,
                includeTree = true,
                nowMs = baseT,
            )
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, baseT).kind)

            // 2. Empty non-WeChat app WITH purpose=unread_reconcile MUST report WINDOW_OR_ACCOUNT_SWITCHED (never WECHAT_ZERO_CHILD_ROOT)
            bridge.pkg = "com.android.settings"
            bridge.activity = ".Settings"
            bridge.windowId = 12
            bridge.visibleWindows = listOf(VisibleWindowMeta(pkg = "com.android.settings", windowTitle = "设置", windowId = 12, zOrder = 0))
            val nonWeChatObs = runBlocking { collector.collectDetailed(includeTree = true, includeScreenshot = false) }
            dispatcher.recordUnreadReconcileIfRequested(
                org.json.JSONObject().put("purpose", OBSERVE_PURPOSE_UNREAD_RECONCILE),
                nonWeChatObs,
                includeTree = true,
                nowMs = baseT,
            )
            assertEquals(
                UnreadReconcileDiagKind.WINDOW_OR_ACCOUNT_SWITCHED,
                AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, baseT + 100L).kind,
            )

            // 3. Reconcile observe when a11y disabled -> A11Y_DISABLED
            bridge.a11yEnabled = false
            val noA11yObs = runBlocking { collector.collectDetailed(includeTree = true, includeScreenshot = false) }
            dispatcher.recordUnreadReconcileIfRequested(
                org.json.JSONObject().put("purpose", OBSERVE_PURPOSE_UNREAD_RECONCILE),
                noA11yObs,
                includeTree = true,
                nowMs = baseT + 200L,
            )
            assertEquals(
                UnreadReconcileDiagKind.A11Y_DISABLED,
                AgentRuntime.resolveEffectiveUnreadReconcileDiag(false, baseT + 250L).kind,
            )

            // Helper to arm verified primary ZERO_CHILD_ROOT state cleanly
            fun armZeroChild(atMs: Long) {
                bridge.a11yEnabled = true
                bridge.nowMs = atMs
                engine.updateConfig(
                    WeChatIsolationConfig(
                        sameDeviceDualMode = true,
                        boundAccountName = "客服A",
                        boundWechatId = "wxid_primary_1",
                        subscriptionId = "sub_1",
                        bindingVersion = 1,
                        managedProfileActive = true,
                    )
                )
                engine.verifyPrimaryFromLocalOcr("wxid_primary_1", windowId = 41, nowMs = atMs)
                AgentRuntime.updateBindingEpochIdentity("sub_1", "dev_1", 1, "wxid_primary_1")
                AgentRuntime.onAccessibilityConnectedChanged(true)
                bridge.pkg = WECHAT_PACKAGE
                bridge.activity = ".ui.LauncherUI"
                bridge.windowId = 41
                bridge.visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 41, zOrder = 0))
                bridge.nodes = emptyList()
                bridge.customDebugStats = UiTreeExtractDiagStats(
                    rawWindowCount = 1, appWindowCount = 1, visibleMetaCount = 1, readableMetaCount = 1,
                    rootNonNullCount = 1, rootRefreshedCount = 2, rootZeroChildCount = 1, visitedNodeCount = 1,
                )
                val obs = runBlocking { collector.collectDetailed(includeTree = true, includeScreenshot = false) }
                dispatcher.recordUnreadReconcileIfRequested(
                    org.json.JSONObject().put("purpose", OBSERVE_PURPOSE_UNREAD_RECONCILE),
                    obs,
                    includeTree = true,
                    nowMs = atMs,
                )
                assertEquals(
                    UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT,
                    AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, atMs + 100L).kind,
                )
            }

            // 4. Positive persistence when switching into TouchLink own UI, plus invalidation across every boundary:
            armZeroChild(baseT + 1_000L)
            AgentRuntime.onLiveWindowOrContentObserved(
                pkg = AgentAccessibilityService.OWN_PACKAGE,
                activity = ".MainActivity",
                windowId = 55,
                nodeCount = 12,
                isWeChatAllowed = false,
                isOwnApp = true,
                nowMs = baseT + 1_500L,
            )
            assertEquals(
                UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT,
                AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, baseT + 1_600L).kind,
            )

            // 4a. TTL expiry clears old hint (and clock regression clears too)
            assertEquals(
                UnreadReconcileDiagKind.NONE,
                AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, baseT + 1_000L + UNREAD_RECONCILE_DIAG_TTL_MS).kind,
            )
            armZeroChild(baseT + 2_000L)
            assertEquals(
                UnreadReconcileDiagKind.NONE,
                AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, baseT + 1_900L).kind,
            )

            // 4b. Cross-account / subscription / device / binding version / login epoch changes clear old hint
            armZeroChild(baseT + 3_000L)
            AgentRuntime.updateBindingEpochIdentity("sub_2", "dev_1", 1, "wxid_primary_1")
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, baseT + 3_100L).kind)

            armZeroChild(baseT + 4_000L)
            AgentRuntime.updateBindingEpochIdentity("sub_1", "dev_2", 1, "wxid_primary_1")
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, baseT + 4_100L).kind)

            armZeroChild(baseT + 5_000L)
            AgentRuntime.updateBindingEpochIdentity("sub_1", "dev_1", 1, "wxid_primary_other")
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, baseT + 5_100L).kind)

            armZeroChild(baseT + 6_000L)
            AgentRuntime.bumpLoginEpoch()
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, baseT + 6_100L).kind)

            // 4c. Device WS session change clears old hint
            armZeroChild(baseT + 7_000L)
            AgentRuntime.bumpWsSessionEpoch()
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, baseT + 7_100L).kind)

            // 4d. Window change (windowId, activity, or another external app) clears old hint
            armZeroChild(baseT + 8_000L)
            AgentRuntime.onLiveWindowOrContentObserved(
                pkg = WECHAT_PACKAGE, activity = ".ui.ChattingUI", windowId = 41, nodeCount = 0,
                isWeChatAllowed = true, isOwnApp = false, nowMs = baseT + 8_100L,
            )
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, baseT + 8_200L).kind)

            armZeroChild(baseT + 9_000L)
            AgentRuntime.onLiveWindowOrContentObserved(
                pkg = WECHAT_PACKAGE, activity = ".ui.LauncherUI", windowId = 42, nodeCount = 0,
                isWeChatAllowed = true, isOwnApp = false, nowMs = baseT + 9_100L,
            )
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, baseT + 9_200L).kind)

            armZeroChild(baseT + 10_000L)
            AgentRuntime.onLiveWindowOrContentObserved(
                pkg = "com.android.chrome", activity = ".Main", windowId = 77, nodeCount = 5,
                isWeChatAllowed = false, isOwnApp = false, nowMs = baseT + 10_100L,
            )
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, baseT + 10_200L).kind)

            // 4e. WeChat content appearing (nodeCount > 0) clears old hint
            armZeroChild(baseT + 11_000L)
            AgentRuntime.onLiveWindowOrContentObserved(
                pkg = WECHAT_PACKAGE, activity = ".ui.LauncherUI", windowId = 41, nodeCount = 6,
                isWeChatAllowed = true, isOwnApp = false, nowMs = baseT + 11_100L,
            )
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, baseT + 11_200L).kind)
        } finally {
            AgentRuntime.resetUnreadReconcileDiag()
            rpcScope.cancel()
        }
    }

    @Test
    fun unreadReconcileUiClockRaceAndAsyncRpcEpochChangeDoNotCorruptOrOverwrite() {
        val engine = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundAccountName = "客服A",
                boundWechatId = "wxid_async_1",
                subscriptionId = "sub_async_1",
                bindingVersion = 1,
                managedProfileActive = true,
            )
        )
        val bridge = FakeObservationBridge(engine)
        val collector = ObservationCollector(engine, bridge)
        val app = Application()
        val sc = ScreenCaptureManager(app)
        val router = HybridActionRouter(IntentExecutor(app), A11yExecutor(), Esp32Executor(app))
        val rpcScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val dispatcher = RpcDispatcher(
                context = app,
                scope = rpcScope,
                router = router,
                batchRunner = BatchRunner(router, collector),
                observer = collector,
                screenCapture = sc,
                onTaskUiUpdate = { _, _, _ -> },
            )
            val wallNow = System.currentTimeMillis()
            AgentRuntime.resetUnreadReconcileDiag()
            AgentRuntime.clearLogs()
            AgentRuntime.onAccessibilityConnectedChanged(true)

            // Part 1: Compose UI read-only clock & expiry timing (never wipe new state with stale tick T0 during composition)
            val t0PriorComposition = wallNow - 10_000L
            bridge.nowMs = wallNow
            engine.verifyPrimaryFromLocalOcr("wxid_async_1", windowId = 41, nowMs = wallNow)
            AgentRuntime.updateBindingEpochIdentity("sub_async_1", "dev_async_1", 1, "wxid_async_1")
            bridge.pkg = WECHAT_PACKAGE
            bridge.activity = ".ui.LauncherUI"
            bridge.windowId = 41
            bridge.visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 41, zOrder = 0))
            bridge.nodes = emptyList()
            bridge.customDebugStats = UiTreeExtractDiagStats(
                rawWindowCount = 1, appWindowCount = 1, visibleMetaCount = 1, readableMetaCount = 1,
                rootNonNullCount = 1, rootRefreshedCount = 2, rootZeroChildCount = 1, visitedNodeCount = 1,
            )

            runBlocking {
                dispatcher.handleObserve(
                    org.json.JSONObject()
                        .put("include_tree", true)
                        .put("include_screenshot", false)
                        .put("purpose", OBSERVE_PURPOSE_UNREAD_RECONCILE)
                )
            }
            val rawAfterRecord = AgentRuntime.unreadReconcileDiag.value
            assertEquals(UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT, rawAfterRecord.kind)

            // Simulated read-only composition check with stale timestamp T0 MUST NOT mutate backing state!
            assertEquals(
                UnreadReconcileDiagKind.NONE,
                AgentRuntime.evaluateUnreadReconcileDiagForUi(true, rawAfterRecord, nowMs = t0PriorComposition).kind,
            )
            assertEquals(
                "Read-only UI evaluation must not wipe backing state",
                UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT,
                AgentRuntime.unreadReconcileDiag.value.kind,
            )
            // Real-clock evaluation right at composition & before TTL returns WECHAT_ZERO_CHILD_ROOT ("first != NONE")
            val firstEval = AgentRuntime.evaluateUnreadReconcileDiagForUi(
                true,
                rawAfterRecord,
                nowMs = maxOf(System.currentTimeMillis(), rawAfterRecord.recordedAtMs),
            )
            assertEquals(UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT, firstEval.kind)
            // LaunchedEffect prunes only after TTL expiry ("later == NONE") or true clock regression
            AgentRuntime.pruneExpiredUnreadReconcileDiag(rawAfterRecord.expiresAtMs - 1L)
            assertEquals(UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT, AgentRuntime.unreadReconcileDiag.value.kind)
            AgentRuntime.pruneExpiredUnreadReconcileDiag(rawAfterRecord.expiresAtMs)
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)

            // Re-arm and confirm true clock regression pruning outside composition clears state cleanly
            val tClockRegress = System.currentTimeMillis()
            bridge.nowMs = tClockRegress
            engine.verifyPrimaryFromLocalOcr("wxid_async_1", windowId = 41, nowMs = tClockRegress)
            runBlocking {
                dispatcher.handleObserve(
                    org.json.JSONObject()
                        .put("include_tree", true)
                        .put("include_screenshot", false)
                        .put("purpose", OBSERVE_PURPOSE_UNREAD_RECONCILE)
                )
            }
            val raw2 = AgentRuntime.unreadReconcileDiag.value
            assertEquals(UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT, raw2.kind)
            AgentRuntime.pruneExpiredUnreadReconcileDiag(raw2.recordedAtMs - 1L)
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)

            // Part 2: Async RpcDispatcher.handleObserve epoch TOCTOU — mid-flight subscription / WS / login switch
            // 2a) Mid-flight subscription & primary WeChat switch + fresh state on sub_async_2 MUST NOT be overwritten
            AgentRuntime.resetUnreadReconcileDiag()
            val tAsync = System.currentTimeMillis()
            bridge.nowMs = tAsync
            engine.updateConfig(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    boundAccountName = "客服A",
                    boundWechatId = "wxid_async_1",
                    subscriptionId = "sub_async_1",
                    bindingVersion = 1,
                    managedProfileActive = true,
                )
            )
            engine.verifyPrimaryFromLocalOcr("wxid_async_1", windowId = 41, nowMs = tAsync)
            AgentRuntime.updateBindingEpochIdentity("sub_async_1", "dev_async_1", 1, "wxid_async_1")
            bridge.onBeforeTakeScreenshot = {
                // Simulate mid-flight subscription/account switch while collectDetailed is running for sub_async_1
                AgentRuntime.updateBindingEpochIdentity("sub_async_2", "dev_async_1", 1, "wxid_async_2")
                val freshOtherAppObs = CollectedObservation(
                    snapshot = null,
                    envelope = org.json.JSONObject().put("pkg", "com.android.settings").put("wechat_window_source", "non_wechat"),
                    screenshotB64 = null,
                    screenshotBlocked = false,
                    somApplied = false,
                    hasA11y = true,
                )
                AgentRuntime.recordUnreadReconcileObservation(
                    purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                    includeTree = true,
                    hasA11y = true,
                    obs = freshOtherAppObs,
                    nowMs = tAsync + 50L,
                )
            }
            runBlocking {
                dispatcher.handleObserve(
                    org.json.JSONObject()
                        .put("include_tree", true)
                        .put("include_screenshot", true)
                        .put("purpose", OBSERVE_PURPOSE_UNREAD_RECONCILE)
                )
            }
            val afterSubSwitch = AgentRuntime.unreadReconcileDiag.value
            assertEquals("sub_async_2", afterSubSwitch.bindingEpoch.subscriptionId)
            assertEquals(UnreadReconcileDiagKind.WINDOW_OR_ACCOUNT_SWITCHED, afterSubSwitch.kind)

            // 2b) Mid-flight WS session reconnect (bumpWsSessionEpoch) discards stale ZERO_CHILD_ROOT result
            AgentRuntime.resetUnreadReconcileDiag()
            val tWs = System.currentTimeMillis()
            bridge.nowMs = tWs
            engine.verifyPrimaryFromLocalOcr("wxid_async_1", windowId = 41, nowMs = tWs)
            AgentRuntime.updateBindingEpochIdentity("sub_async_1", "dev_async_1", 1, "wxid_async_1")
            bridge.onBeforeTakeScreenshot = {
                AgentRuntime.bumpWsSessionEpoch()
            }
            runBlocking {
                dispatcher.handleObserve(
                    org.json.JSONObject()
                        .put("include_tree", true)
                        .put("include_screenshot", true)
                        .put("purpose", OBSERVE_PURPOSE_UNREAD_RECONCILE)
                )
            }
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)

            // 2c) Mid-flight login epoch change (bumpLoginEpoch) discards stale result
            AgentRuntime.resetUnreadReconcileDiag()
            val tLogin = System.currentTimeMillis()
            bridge.nowMs = tLogin
            engine.verifyPrimaryFromLocalOcr("wxid_async_1", windowId = 41, nowMs = tLogin)
            bridge.onBeforeTakeScreenshot = {
                AgentRuntime.bumpLoginEpoch()
            }
            runBlocking {
                dispatcher.handleObserve(
                    org.json.JSONObject()
                        .put("include_tree", true)
                        .put("include_screenshot", true)
                        .put("purpose", OBSERVE_PURPOSE_UNREAD_RECONCILE)
                )
            }
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)

            // 2d) Non-reconcile observe RPC leaves unread diag unaffected and never stores plain text or wxid in logs/UI
            bridge.onBeforeTakeScreenshot = null
            runBlocking {
                dispatcher.handleObserve(
                    org.json.JSONObject()
                        .put("include_tree", true)
                        .put("include_screenshot", false)
                        .put("purpose", "other_rpc")
                )
            }
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)
            val logJoined = AgentRuntime.logs.value.joinToString("\n") { it.message }
            for (secret in listOf("wxid_async_1", "wxid_async_2", "sub_async_1", "sub_async_2")) {
                assertFalse(logJoined.contains(secret))
            }
        } finally {
            bridge.onBeforeTakeScreenshot = null
            AgentRuntime.resetUnreadReconcileDiag()
            rpcScope.cancel()
        }
    }

    @Test
    fun unreadReconcileRejectsStaleObservationAcrossAbaIdentityRoundTripsAndPreservesSameTupleRefresh() {
        val engine = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundAccountName = "客服A",
                boundWechatId = "wxid_aba_1",
                subscriptionId = "sub_aba_1",
                bindingVersion = 1,
                managedProfileActive = true,
            )
        )
        val bridge = FakeObservationBridge(engine)
        val collector = ObservationCollector(engine, bridge)
        val app = Application()
        val sc = ScreenCaptureManager(app)
        val router = HybridActionRouter(IntentExecutor(app), A11yExecutor(), Esp32Executor(app))
        val rpcScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        AgentRuntime.setWechatManagedProfile(WeChatManagedProfileState())
        AgentRuntime.resetUnreadReconcileDiag()
        try {
            val dispatcher = RpcDispatcher(
                context = app,
                scope = rpcScope,
                router = router,
                batchRunner = BatchRunner(router, collector),
                observer = collector,
                screenCapture = sc,
                onTaskUiUpdate = { _, _, _ -> },
            )

            val t0 = System.currentTimeMillis()
            fun collectWeChatZeroChildObs(atMs: Long): CollectedObservation {
                bridge.a11yEnabled = true
                bridge.nowMs = atMs
                engine.verifyPrimaryFromLocalOcr("wxid_aba_1", windowId = 41, nowMs = atMs)
                AgentRuntime.onAccessibilityConnectedChanged(true)
                bridge.pkg = WECHAT_PACKAGE
                bridge.activity = ".ui.LauncherUI"
                bridge.windowId = 41
                bridge.visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 41, zOrder = 0))
                bridge.nodes = emptyList()
                bridge.customDebugStats = UiTreeExtractDiagStats(
                    rawWindowCount = 1, appWindowCount = 1, visibleMetaCount = 1, readableMetaCount = 1,
                    rootNonNullCount = 1, rootRefreshedCount = 2, rootZeroChildCount = 1, visitedNodeCount = 1,
                )
                return runBlocking { collector.collectDetailed(includeTree = true, includeScreenshot = false) }
            }

            // Initial tuple A
            AgentRuntime.setWechatManagedProfile(
                WeChatManagedProfileState(
                    active = true,
                    subscriptionId = "sub_aba_1",
                    deviceId = "dev_aba_1",
                    bindingVersion = 1,
                    wechatId = "wxid_aba_1",
                )
            )
            val zeroChildObs = collectWeChatZeroChildObs(t0)

            // 1) Same-tuple idempotent refresh MUST NOT increment bindingIdentityEpoch or wipe valid state
            val epochBeforeRefresh = AgentRuntime.captureUnreadReconcileBindingEpoch()
            assertTrue(
                AgentRuntime.recordUnreadReconcileObservation(
                    purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                    includeTree = true,
                    hasA11y = true,
                    obs = zeroChildObs,
                    nowMs = t0 + 100L,
                    expectedBindingEpoch = epochBeforeRefresh,
                ),
            )
            assertEquals(UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT, AgentRuntime.unreadReconcileDiag.value.kind)
            AgentRuntime.updateBindingEpochIdentity(" sub_aba_1 ", " dev_aba_1 ", 1, " wxid_aba_1 ")
            AgentRuntime.setWechatManagedProfile(
                WeChatManagedProfileState(
                    active = true,
                    subscriptionId = "sub_aba_1",
                    deviceId = "dev_aba_1",
                    bindingVersion = 1,
                    wechatId = "wxid_aba_1",
                )
            )
            val epochAfterRefresh = AgentRuntime.captureUnreadReconcileBindingEpoch()
            assertEquals(epochBeforeRefresh, epochAfterRefresh)
            assertEquals(UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT, AgentRuntime.unreadReconcileDiag.value.kind)
            AgentRuntime.resetUnreadReconcileDiag()

            // 2) ABA across deviceId, subscriptionId, primaryWechatId, and bindingVersion:
            //    oldEpoch captured before A -> B -> A MUST NOT match after switching back to A, and fresh state is preserved.
            val abaTransitions = listOf(
                "device_aba" to arrayOf("sub_aba_1", "dev_aba_2", 1, "wxid_aba_1"),
                "subscription_aba" to arrayOf("sub_aba_2", "dev_aba_1", 1, "wxid_aba_1"),
                "primary_wechat_aba" to arrayOf("sub_aba_1", "dev_aba_1", 1, "wxid_aba_2"),
                "binding_version_aba" to arrayOf("sub_aba_1", "dev_aba_1", 2, "wxid_aba_1"),
            )
            for ((label, alt) in abaTransitions) {
                AgentRuntime.updateBindingEpochIdentity("sub_aba_1", "dev_aba_1", 1, "wxid_aba_1")
                AgentRuntime.resetUnreadReconcileDiag()
                val oldEpoch = AgentRuntime.captureUnreadReconcileBindingEpoch()
                AgentRuntime.updateBindingEpochIdentity(
                    subscriptionId = alt[0] as String,
                    deviceId = alt[1] as String,
                    bindingVersion = alt[2] as Int,
                    primaryWechatId = alt[3] as String,
                )
                AgentRuntime.updateBindingEpochIdentity("sub_aba_1", "dev_aba_1", 1, "wxid_aba_1")
                val newEpoch = AgentRuntime.captureUnreadReconcileBindingEpoch()
                assertTrue(
                    "$label expected strictly increasing bindingIdentityEpoch: old=${oldEpoch.bindingIdentityEpoch}, new=${newEpoch.bindingIdentityEpoch}",
                    newEpoch.bindingIdentityEpoch > oldEpoch.bindingIdentityEpoch,
                )
                assertFalse(
                    "$label expected stale oldEpoch after ABA switch to be rejected",
                    AgentRuntime.recordUnreadReconcileObservation(
                        purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                        includeTree = true,
                        hasA11y = true,
                        obs = zeroChildObs,
                        nowMs = t0 + 200L,
                        expectedBindingEpoch = oldEpoch,
                    ),
                )
                assertEquals(label, UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)

                // Record fresh post-switch observation under newEpoch, then prove late stale oldEpoch CANNOT overwrite it.
                val freshOtherObs = CollectedObservation(
                    envelope = org.json.JSONObject()
                        .put("pkg", "com.android.settings")
                        .put("activity", ".Settings")
                        .put("isolation_blocked", true)
                        .put("block_error_code", "NOT_IN_WECHAT")
                        .put("node_count", 0),
                    snapshot = null,
                    treeDiagStats = null,
                    screenshotB64 = null,
                    screenshotBlocked = false,
                    somApplied = false,
                    hasA11y = true,
                )
                assertTrue(
                    label,
                    AgentRuntime.recordUnreadReconcileObservation(
                        purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                        includeTree = true,
                        hasA11y = true,
                        obs = freshOtherObs,
                        nowMs = t0 + 250L,
                        expectedBindingEpoch = newEpoch,
                    ),
                )
                assertEquals(label, UnreadReconcileDiagKind.WINDOW_OR_ACCOUNT_SWITCHED, AgentRuntime.unreadReconcileDiag.value.kind)
                assertEquals(label, newEpoch.bindingIdentityEpoch, AgentRuntime.unreadReconcileDiag.value.bindingEpoch.bindingIdentityEpoch)

                assertFalse(
                    label,
                    AgentRuntime.recordUnreadReconcileObservation(
                        purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                        includeTree = true,
                        hasA11y = true,
                        obs = zeroChildObs,
                        nowMs = t0 + 300L,
                        expectedBindingEpoch = oldEpoch,
                    ),
                )
                assertEquals(label, UnreadReconcileDiagKind.WINDOW_OR_ACCOUNT_SWITCHED, AgentRuntime.unreadReconcileDiag.value.kind)
                assertEquals(label, newEpoch.bindingIdentityEpoch, AgentRuntime.unreadReconcileDiag.value.bindingEpoch.bindingIdentityEpoch)
            }

            // 3) Async RpcDispatcher.handleObserve pinned before A -> B -> A mid-flight switch drops stale frame and preserves fresh state
            AgentRuntime.updateBindingEpochIdentity("sub_aba_1", "dev_aba_1", 1, "wxid_aba_1")
            AgentRuntime.resetUnreadReconcileDiag()
            bridge.onBeforeTakeScreenshot = {
                AgentRuntime.updateBindingEpochIdentity("sub_aba_1", "dev_aba_2", 1, "wxid_aba_1")
                AgentRuntime.updateBindingEpochIdentity("sub_aba_1", "dev_aba_1", 1, "wxid_aba_1")
                val freshEpoch = AgentRuntime.captureUnreadReconcileBindingEpoch()
                val freshObs = CollectedObservation(
                    envelope = org.json.JSONObject()
                        .put("pkg", WECHAT_PACKAGE)
                        .put("activity", ".ui.LauncherUI")
                        .put("wechat_window_source", "clone_b")
                        .put("isolation_blocked", true)
                        .put("block_error_code", "CLONE_WINDOW_FORBIDDEN")
                        .put("node_count", 0),
                    snapshot = null,
                    treeDiagStats = null,
                    screenshotB64 = null,
                    screenshotBlocked = false,
                    somApplied = false,
                    hasA11y = true,
                )
                AgentRuntime.recordUnreadReconcileObservation(
                    purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                    includeTree = true,
                    hasA11y = true,
                    obs = freshObs,
                    nowMs = t0 + 400L,
                    expectedBindingEpoch = freshEpoch,
                )
            }
            runBlocking {
                dispatcher.handleObserve(
                    org.json.JSONObject()
                        .put("include_tree", true)
                        .put("include_screenshot", true)
                        .put("purpose", OBSERVE_PURPOSE_UNREAD_RECONCILE)
                )
            }
            assertEquals(UnreadReconcileDiagKind.WINDOW_OR_ACCOUNT_SWITCHED, AgentRuntime.unreadReconcileDiag.value.kind)
        } finally {
            bridge.onBeforeTakeScreenshot = null
            AgentRuntime.setWechatManagedProfile(WeChatManagedProfileState())
            AgentRuntime.resetUnreadReconcileDiag()
            rpcScope.cancel()
        }
    }

    @Test
    fun controllerWindowEvalPreservesZeroChildHintOnlyOnLegitimateOwnReturnAndClearsRealVerification() {
        val baseSettings = AgentSettings(
            wechatDualModeSameDevice = true,
            wechatCsCloneSlot = "primary",
            wechatCsBoundId = "wxid_ctrl_1",
            wechatCsSubscriptionId = "sub_ctrl_1",
            wechatCsBindingVersion = 1,
        )
        val t0 = System.currentTimeMillis()
        try {
            fun prepareAndRecordZeroChild(atMs: Long) {
                WeChatIsolationController.clearManagedProfile(settings = baseSettings)
                WeChatIsolationController.disableLiveReception("test setup")
                WeChatIsolationController.syncSettings(baseSettings)
                AgentRuntime.updateBindingEpochIdentity("sub_ctrl_1", "dev_ctrl_1", 1, "wxid_ctrl_1")
                AgentRuntime.onAccessibilityConnectedChanged(true)
                WeChatIsolationController.engine.verifyPrimaryFromLocalOcr("wxid_ctrl_1", windowId = 71, nowMs = atMs - 5L)

                val wechatInput = WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = ".ui.LauncherUI",
                    windowTitle = "微信",
                    windowId = 71,
                    nodes = meNodes("wxid_ctrl_1"),
                    nodeCount = 2,
                    osWindowUserMatchPrimary = true,
                    nowMs = atMs,
                    visibleWindows = listOf(
                        VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 71, isFocused = true, isActive = true, osWindowUserMatchPrimary = true, rootReadable = true),
                    ),
                )
                val wechatDec = WeChatIsolationController.engine.onWindowObservation(wechatInput)
                assertTrue(wechatDec.allowed)
                WeChatIsolationController.onWeChatWindowEvaluated(
                    windowInput = wechatInput,
                    decision = wechatDec,
                    wsOnline = true,
                    screenUnlocked = true,
                )
                assertTrue(AgentRuntime.wechatPrimaryVerified.value)
                assertEquals("wxid_ctrl_1", AgentRuntime.wechatVerifiedId.value)

                AgentRuntime.setWechatContactVerification(
                    verified = true,
                    stableId = "ctv_ctrl_1",
                    displayName = "客户张",
                    serverConfirmed = true,
                    roleWire = "customer",
                )
                assertTrue(AgentRuntime.wechatContactVerified.value)

                val epoch = AgentRuntime.captureUnreadReconcileBindingEpoch()
                val zeroChildObs = CollectedObservation(
                    envelope = org.json.JSONObject()
                        .put("pkg", WECHAT_PACKAGE)
                        .put("activity", ".ui.LauncherUI")
                        .put("wechat_window_source", "primary_verified")
                        .put("isolation_blocked", false)
                        .put("node_count", 0),
                    snapshot = null,
                    treeDiagStats = UiTreeExtractDiagStats(
                        rawWindowCount = 1,
                        appWindowCount = 1,
                        visibleMetaCount = 1,
                        readableMetaCount = 1,
                        rootNonNullCount = 1,
                        rootRefreshedCount = 1,
                        rootZeroChildCount = 1,
                        visitedNodeCount = 1,
                    ),
                    screenshotB64 = null,
                    screenshotBlocked = false,
                    somApplied = false,
                    hasA11y = true,
                    windowId = 71,
                )
                assertTrue(
                    AgentRuntime.recordUnreadReconcileObservation(
                        purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                        includeTree = true,
                        hasA11y = true,
                        obs = zeroChildObs,
                        nowMs = atMs + 10L,
                        expectedBindingEpoch = epoch,
                    ),
                )
                assertEquals(UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT, AgentRuntime.unreadReconcileDiag.value.kind)
            }

            // 1) Legitimate return to TouchLink foreground (passive SystemUI statusbar allowed in visibleWindows):
            // MUST clear all real primary/contact/engine verification states, while preserving local WECHAT_ZERO_CHILD_ROOT hint.
            prepareAndRecordZeroChild(t0)
            WeChatIsolationController.onConfirmedForegroundLeftWeChat(
                pkg = AgentAccessibilityService.OWN_PACKAGE,
                activity = ".MainActivity",
                reasonCode = "NOT_IN_WECHAT",
            )
            val ownInput = WindowObservationInput(
                pkg = AgentAccessibilityService.OWN_PACKAGE,
                activity = ".MainActivity",
                windowId = 900,
                nodes = listOf(node(1, text = "灵指")),
                nodeCount = 1,
                osWindowUserMatchPrimary = true,
                nowMs = t0 + 200L,
                visibleWindows = listOf(
                    VisibleWindowMeta(
                        pkg = AgentAccessibilityService.OWN_PACKAGE,
                        windowTitle = "灵指",
                        windowId = 900,
                        isFocused = true,
                        isActive = true,
                        osWindowUserMatchPrimary = true,
                        rootReadable = true,
                    ),
                    VisibleWindowMeta(
                        pkg = ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
                        windowTitle = "StatusBar",
                        windowId = 901,
                        isFocused = false,
                        isActive = false,
                        rootReadable = true,
                    ),
                ),
            )
            val ownDecision = WeChatIsolationController.engine.onWindowObservation(ownInput)
            assertEquals(WeChatWindowSource.NON_WECHAT, ownDecision.source)
            assertEquals("", ownDecision.errorCode)
            WeChatIsolationController.onWeChatWindowEvaluated(
                windowInput = ownInput,
                decision = ownDecision,
                wsOnline = true,
                screenUnlocked = true,
            )
            assertFalse(AgentRuntime.wechatPrimaryVerified.value)
            assertEquals("", AgentRuntime.wechatVerifiedId.value)
            assertFalse(AgentRuntime.wechatContactVerified.value)
            assertEquals("", AgentRuntime.wechatContactStableId.value)
            val postLeaveDec = WeChatIsolationController.engine.checkScreenshotAllowed(t0 + 200L)
            assertEquals(WeChatWindowSource.NON_WECHAT, postLeaveDec.source)
            assertFalse(postLeaveDec.inAppAccountVerified)
            assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(t0 + 200L))
            assertFalse(WeChatIsolationController.engine.hasActiveContinuityVerification())

            val preservedDiag = AgentRuntime.unreadReconcileDiag.value
            assertEquals(UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT, preservedDiag.kind)
            val uiDiag = AgentRuntime.evaluateUnreadReconcileDiagForUi(
                a11yConnected = true,
                diag = preservedDiag,
                nowMs = t0 + 200L,
            )
            val summary = WeChatUiGuidance.unreadReconcileDiagnosticSummary(
                a11yConnected = true,
                diag = uiDiag,
            )!!
            assertEquals(UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT, summary.kind)
            assertTrue(summary.guidance.contains("手机未提供可读的会话列表"))
            assertFalse(summary.guidance.contains("主号已确认"))

            // 2) Clone window MUST clear diag via onWeChatWindowEvaluated
            prepareAndRecordZeroChild(t0 + 1_000L)
            val cloneInput = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowTitle = "微信(分身)",
                windowId = 72,
                osWindowUserMatchPrimary = false,
                nowMs = t0 + 1_100L,
            )
            val cloneDecision = WeChatIsolationController.engine.onWindowObservation(cloneInput)
            WeChatIsolationController.onWeChatWindowEvaluated(cloneInput, cloneDecision, wsOnline = true, screenUnlocked = true)
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)
            assertFalse(AgentRuntime.wechatPrimaryVerified.value)

            // 3) Dual-app chooser MUST clear diag via onWeChatWindowEvaluated
            prepareAndRecordZeroChild(t0 + 2_000L)
            val chooserInput = WindowObservationInput(
                pkg = "com.miui.securitycenter",
                activity = ".ChooserActivity",
                windowTitle = "选择应用",
                windowId = 73,
                nodes = listOf(node(1, text = "微信"), node(2, text = "微信分身")),
                nodeCount = 2,
                nowMs = t0 + 2_100L,
            )
            val chooserDecision = GuardDecision(
                allowed = false,
                source = WeChatWindowSource.DUAL_APP_CHOOSER,
                errorCode = "DUAL_APP_CHOOSER_ACTIVE",
                reasonZh = "检测到双开选择器",
            )
            WeChatIsolationController.onWeChatWindowEvaluated(chooserInput, chooserDecision, wsOnline = true, screenUnlocked = true)
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)

            // 4) In-app account switch MUST clear diag via onWeChatWindowEvaluated
            prepareAndRecordZeroChild(t0 + 3_000L)
            val switchInput = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowTitle = "微信",
                windowId = 71,
                nodes = meNodes("wxid_other_2"),
                nodeCount = 2,
                osWindowUserMatchPrimary = true,
                nowMs = t0 + 3_100L,
            )
            val switchDecision = WeChatIsolationController.engine.onWindowObservation(switchInput)
            WeChatIsolationController.onWeChatWindowEvaluated(switchInput, switchDecision, wsOnline = true, screenUnlocked = true)
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)

            // 5) Split-screen / visible window conflict alongside OWN_PACKAGE MUST clear diag
            val conflictWindowsList = listOf(
                VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 71, rootReadable = true),
                VisibleWindowMeta(pkg = "com.android.settings", windowId = 801, rootReadable = true),
                VisibleWindowMeta(pkg = AgentAccessibilityService.OWN_PACKAGE, windowId = 900, osWindowUserMatchPrimary = false, rootReadable = true),
                VisibleWindowMeta(pkg = AgentAccessibilityService.OWN_PACKAGE, windowId = 900, rootReadable = false),
            )
            conflictWindowsList.forEachIndexed { idx, conflictMeta ->
                val baseMs = t0 + 4_000L + idx * 500L
                prepareAndRecordZeroChild(baseMs)
                val splitOwnInput = ownInput.copy(
                    nowMs = baseMs + 100L,
                    visibleWindows = listOf(
                        VisibleWindowMeta(pkg = AgentAccessibilityService.OWN_PACKAGE, windowId = 900, isFocused = true, isActive = true, osWindowUserMatchPrimary = true, rootReadable = true),
                        conflictMeta,
                    ),
                )
                val splitDec = WeChatIsolationController.engine.onWindowObservation(splitOwnInput)
                WeChatIsolationController.onWeChatWindowEvaluated(splitOwnInput, splitDec, wsOnline = true, screenUnlocked = true)
                assertEquals("conflictIdx=$idx", UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)
            }

            // 6) Other app foreground (Settings & SystemUI) MUST clear diag
            for ((idx, otherPkg) in listOf("com.android.settings", ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE).withIndex()) {
                val baseMs = t0 + 7_000L + idx * 500L
                prepareAndRecordZeroChild(baseMs)
                val otherInput = WindowObservationInput(pkg = otherPkg, activity = ".Panel", windowId = 810 + idx, nowMs = baseMs + 100L)
                val otherDec = WeChatIsolationController.engine.onWindowObservation(otherInput)
                WeChatIsolationController.onWeChatWindowEvaluated(otherInput, otherDec, wsOnline = true, screenUnlocked = true)
                assertEquals(otherPkg, UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)
            }

            // 7) Accessibility authorization lost MUST clear diag and report A11Y_DISABLED in UI eval
            prepareAndRecordZeroChild(t0 + 9_000L)
            WeChatIsolationController.onAccessibilityAuthorizationLost()
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)
            assertEquals(
                UnreadReconcileDiagKind.A11Y_DISABLED,
                AgentRuntime.evaluateUnreadReconcileDiagForUi(
                    a11yConnected = false,
                    diag = AgentRuntime.unreadReconcileDiag.value,
                    nowMs = t0 + 9_100L,
                ).kind,
            )

            // 8) TTL expiry and clock regression on OWN_PACKAGE return MUST clear diag
            prepareAndRecordZeroChild(t0 + 10_000L)
            val expiredOwnInput = ownInput.copy(nowMs = t0 + 10_010L + UNREAD_RECONCILE_DIAG_TTL_MS)
            WeChatIsolationController.onWeChatWindowEvaluated(
                expiredOwnInput,
                WeChatIsolationController.engine.onWindowObservation(expiredOwnInput),
                wsOnline = true,
                screenUnlocked = true,
            )
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)

            prepareAndRecordZeroChild(t0 + 11_000L)
            val regressedOwnInput = ownInput.copy(nowMs = t0 + 11_005L) // < recordedAtMs (t0 + 11_010L)
            WeChatIsolationController.onWeChatWindowEvaluated(
                regressedOwnInput,
                WeChatIsolationController.engine.onWindowObservation(regressedOwnInput),
                wsOnline = true,
                screenUnlocked = true,
            )
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)

            // 9) Binding/WS/login epoch change MUST clear diag on return to OWN_PACKAGE
            prepareAndRecordZeroChild(t0 + 12_000L)
            AgentRuntime.bumpWsSessionEpoch()
            WeChatIsolationController.onWeChatWindowEvaluated(
                ownInput.copy(nowMs = t0 + 12_100L),
                WeChatIsolationController.engine.onWindowObservation(ownInput.copy(nowMs = t0 + 12_100L)),
                wsOnline = true,
                screenUnlocked = true,
            )
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)

            prepareAndRecordZeroChild(t0 + 13_000L)
            AgentRuntime.bumpLoginEpoch()
            WeChatIsolationController.onWeChatWindowEvaluated(
                ownInput.copy(nowMs = t0 + 13_100L),
                WeChatIsolationController.engine.onWindowObservation(ownInput.copy(nowMs = t0 + 13_100L)),
                wsOnline = true,
                screenUnlocked = true,
            )
            assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)
        } finally {
            WeChatIsolationController.disableLiveReception("test cleanup")
            WeChatIsolationController.clearManagedProfile(settings = null)
            WeChatIsolationController.onAccessibilityAuthorizationLost()
            AgentRuntime.onAccessibilityConnectedChanged(true)
            AgentRuntime.setWechatManagedProfile(WeChatManagedProfileState())
            AgentRuntime.resetUnreadReconcileDiag()
        }
    }

    @Test
    fun unreadReconcileSubtreeCacheRereadStrictlyEnforcesPrePostDoubleCheckAndDiagnostics() {
        val epoch1 = UnreadReconcileBindingEpoch(
            subscriptionId = "sub_cache_1",
            deviceId = "dev_cache_1",
            bindingVersion = 2,
            primaryWechatId = "wxid_cs_primary",
            bindingIdentityEpoch = 1L,
            wsSessionEpoch = 1L,
            loginEpoch = 1L,
        )
        val binding1 = WeChatBindingSnapshot(
            subscriptionId = "sub_cache_1",
            bindingVersion = 2,
            managedProfileActive = true,
        )
        val primaryAllowed = GuardDecision(
            allowed = true,
            source = WeChatWindowSource.PRIMARY_VERIFIED,
            observedWechatId = "wxid_cs_primary",
            inAppAccountVerified = true,
        )
        val emptyStats = UiTreeExtractDiagStats(
            rawWindowCount = 1,
            appWindowCount = 1,
            visibleMetaCount = 1,
            readableMetaCount = 1,
            rootNonNullCount = 1,
            rootRefreshedCount = 2,
            rootZeroChildCount = 1,
            visitedNodeCount = 1,
            extractedNodeCount = 0,
            guardAllowed = true,
            postGuardAllowed = true,
        )
        val emptySnap = UiTreeSnapshot(
            tsMs = 1_000L,
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.LauncherUI",
            screenW = 1080,
            screenH = 2400,
            treeHash = "empty_h",
            nodes = emptyList(),
            windowCount = 1,
            snapshotId = "snap_empty",
            debugStats = emptyStats,
        )
        val populatedNodes = listOf(node(1, text = "林女士", bounds = intArrayOf(40, 220, 980, 340)))
        val populatedStats = emptyStats.copy(
            rootRefreshedCount = 1,
            rootZeroChildCount = 0,
            visitedNodeCount = 12,
            validBoundsCount = 8,
            meaningfulCount = 2,
            extractedNodeCount = 1,
        )
        val populatedSnap = emptySnap.copy(
            tsMs = 1_020L,
            treeHash = "pop_h",
            nodes = populatedNodes,
            snapshotId = "snap_pop",
            debugStats = populatedStats,
        )

        fun makePass(
            rootToken: String? = "root_w41",
            snapshot: UiTreeSnapshot = emptySnap,
            guardDecision: GuardDecision = primaryAllowed,
            pkg: String = WECHAT_PACKAGE,
            entryPkg: String = WECHAT_PACKAGE,
            rootPkg: String = WECHAT_PACKAGE,
            windowId: Int = 41,
            entryWindowId: Int = 41,
            rootWindowId: Int = 41,
            activity: String = "com.tencent.mm.ui.LauncherUI",
            isFocused: Boolean = true,
            isActive: Boolean = true,
            rootReadable: Boolean = true,
            osWindowUserMatchPrimary: Boolean? = true,
            windowTitle: String = "微信",
            entryTitle: String = "微信",
            visibleWindowCount: Int = 1,
            appWindowCount: Int = 1,
            rootNonNullCount: Int = 1,
            rootRefreshedCount: Int = 2,
            rootZeroChildCount: Int = 1,
            usedActiveRootFallback: Boolean = false,
            abnormalImeBounds: Boolean = false,
            bindingEpoch: com.touchlink.android.wechat.UnreadReconcileBindingEpoch = epoch1,
            bindingSnapshot: WeChatBindingSnapshot = binding1,
            screenUnlocked: Boolean = true,
            consentOrContinuityActive: Boolean = false,
        ) = AgentAccessibilityService.UnreadReconcileWindowSnapshot(
            rootToken = rootToken,
            snapshot = snapshot,
            guardDecision = guardDecision,
            pkg = pkg,
            entryPkg = entryPkg,
            rootPkg = rootPkg,
            windowId = windowId,
            entryWindowId = entryWindowId,
            rootWindowId = rootWindowId,
            activity = activity,
            isFocused = isFocused,
            isActive = isActive,
            rootReadable = rootReadable,
            osWindowUserMatchPrimary = osWindowUserMatchPrimary,
            windowTitle = windowTitle,
            entryTitle = entryTitle,
            visibleWindowCount = visibleWindowCount,
            appWindowCount = appWindowCount,
            rootNonNullCount = rootNonNullCount,
            rootRefreshedCount = rootRefreshedCount,
            rootZeroChildCount = rootZeroChildCount,
            usedActiveRootFallback = usedActiveRootFallback,
            abnormalImeBounds = abnormalImeBounds,
            bindingEpoch = bindingEpoch,
            bindingSnapshot = bindingSnapshot,
            screenUnlocked = screenUnlocked,
            consentOrContinuityActive = consentOrContinuityActive,
        )

        // 1) Positive: OnePlus ZERO_CHILD_ROOT -> clearCachedSubtree ONCE on stale root -> reread passes ALL double-checks -> ADOPTED
        val events = mutableListOf<String>()
        var clearedTarget: String? = null
        val pass1 = makePass()
        val pass2 = makePass(
            rootToken = "root_w41_reread",
            snapshot = populatedSnap,
            rootRefreshedCount = 1,
            rootZeroChildCount = 0,
        )
        val posRes = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
            purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
            includeTree = true,
            includeScreenshot = false,
            expectedBindingEpoch = epoch1,
            pass1 = pass1,
            apiLevel = 33,
            clearSubtreeOnce = { token ->
                clearedTarget = token
                events += "clear"
                true
            },
            recyclePass1 = { events += "recycle1" },
            recollectOnce = {
                events += "recollect"
                pass2
            },
            recyclePass2 = { events += "recycle2" },
        )
        assertTrue(posRes.adopted)
        assertEquals(populatedSnap, posRes.selectedPass.snapshot)
        assertEquals("root_w41", clearedTarget)
        assertEquals(listOf("clear", "recycle1", "recollect"), events)
        assertEquals(UnreadCacheRereadOutcome.ADOPTED, posRes.diag.outcome)
        assertEquals(UnreadCacheRereadSkipReason.NONE, posRes.diag.skipReason)
        assertEquals(1, posRes.diag.clearSubtreeCalls)
        assertTrue(posRes.diag.clearSubtreeSucceeded)
        assertEquals(1, posRes.diag.rereadCalls)
        assertEquals(1, posRes.diag.adoptedNodeCount)
        val cacheDiag = formatUnreadCacheRereadDiagnostic(posRes.diag, debugEnabled = true)
        assertTrue(cacheDiag, cacheDiag.startsWith("OBS_CACHE "))
        assertTrue(cacheDiag, cacheDiag.contains("outcome=ADOPTED"))
        assertTrue(cacheDiag, cacheDiag.contains("clear_calls=1 clear_ok=true reread_calls=1"))
        assertTrue(cacheDiag, cacheDiag.contains("adopted=true ext=1"))
        assertEquals("", formatUnreadCacheRereadDiagnostic(posRes.diag, debugEnabled = false))
        for (secret in listOf("41", "wxid_cs_primary", "林女士", "com.tencent.mm", "微信", "sub_cache_1")) {
            assertFalse("leaked $secret in $cacheDiag", cacheDiag.contains(secret))
        }

        // 2) Positive: if only 1 normal refresh had occurred, 2nd normal refresh recovers WITHOUT calling clearCachedSubtree
        var clearCallsSecondRef = 0
        val secondRefRes = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
            purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
            includeTree = true,
            includeScreenshot = false,
            expectedBindingEpoch = epoch1,
            pass1 = makePass(rootRefreshedCount = 1),
            apiLevel = 31, // even below API 33, normal 2nd refresh still works
            secondNormalRefreshAndRecheck = {
                makePass(snapshot = populatedSnap, rootRefreshedCount = 2, rootZeroChildCount = 0)
            },
            clearSubtreeOnce = {
                clearCallsSecondRef++
                true
            },
            recollectOnce = { error("must not recollect") },
        )
        assertTrue(secondRefRes.adopted)
        assertEquals(0, clearCallsSecondRef)
        assertEquals(UnreadCacheRereadOutcome.SECOND_REFRESH_RECOVERED, secondRefRes.diag.outcome)

        // 3) Negative pre-checks: ALL skip cases MUST NOT call clearCachedSubtree or recollect
        val preRejectCases = listOf(
            UnreadCacheRereadSkipReason.NOT_UNREAD_RECONCILE to Triple("", true, false),
            UnreadCacheRereadSkipReason.INCLUDE_TREE_FALSE to Triple(OBSERVE_PURPOSE_UNREAD_RECONCILE, false, false),
            UnreadCacheRereadSkipReason.SCREENSHOT_NOT_ALLOWED to Triple(OBSERVE_PURPOSE_UNREAD_RECONCILE, true, true),
        )
        for ((expectedReason, tuple) in preRejectCases) {
            var clears = 0
            val r = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
                purpose = tuple.first,
                includeTree = tuple.second,
                includeScreenshot = tuple.third,
                expectedBindingEpoch = epoch1,
                pass1 = pass1,
                apiLevel = 35,
                clearSubtreeOnce = { clears++; true },
                recollectOnce = { error("must not recollect") },
            )
            assertFalse(r.adopted)
            assertEquals(0, clears)
            assertEquals(expectedReason, r.diag.skipReason)
            assertEquals(UnreadCacheRereadOutcome.NOT_ATTEMPTED, r.diag.outcome)
        }

        val badPasses = listOf(
            UnreadCacheRereadSkipReason.SCREEN_LOCKED to makePass(screenUnlocked = false),
            UnreadCacheRereadSkipReason.CONSENT_OR_CONTINUITY_ACTIVE to makePass(consentOrContinuityActive = true),
            UnreadCacheRereadSkipReason.NO_SINGLE_WINDOW to makePass(visibleWindowCount = 2),
            UnreadCacheRereadSkipReason.INVALID_WINDOW_ID to makePass(windowId = -1),
            UnreadCacheRereadSkipReason.INVALID_WINDOW_ID to makePass(entryWindowId = 99),
            UnreadCacheRereadSkipReason.NOT_PRIMARY_PACKAGE to makePass(pkg = "com.android.settings"),
            UnreadCacheRereadSkipReason.NOT_FOCUSED_OR_ACTIVE to makePass(isFocused = false),
            UnreadCacheRereadSkipReason.ROOT_UNREADABLE to makePass(rootReadable = false),
            UnreadCacheRereadSkipReason.CLONE_OR_UNVERIFIED_IDENTITY to makePass(osWindowUserMatchPrimary = false),
            UnreadCacheRereadSkipReason.CLONE_OR_UNVERIFIED_IDENTITY to makePass(windowTitle = "微信(分身)"),
            UnreadCacheRereadSkipReason.OCCLUDED_OR_FALLBACK to makePass(usedActiveRootFallback = true),
            UnreadCacheRereadSkipReason.OCCLUDED_OR_FALLBACK to makePass(abnormalImeBounds = true),
            UnreadCacheRereadSkipReason.WRONG_SCREEN_ACTIVITY to makePass(activity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI"),
            UnreadCacheRereadSkipReason.WRONG_SCREEN_ACTIVITY to makePass(activity = ""),
            UnreadCacheRereadSkipReason.GUARD_NOT_PRIMARY_VERIFIED to makePass(
                guardDecision = GuardDecision(allowed = false, errorCode = "CLONE_WINDOW_FORBIDDEN", source = WeChatWindowSource.CLONE_B)
            ),
            UnreadCacheRereadSkipReason.GUARD_NOT_PRIMARY_VERIFIED to makePass(
                guardDecision = primaryAllowed.copy(observedWechatId = "")
            ),
            UnreadCacheRereadSkipReason.BINDING_INVALID to makePass(bindingSnapshot = WeChatBindingSnapshot()),
            UnreadCacheRereadSkipReason.BINDING_INVALID to makePass(
                guardDecision = primaryAllowed.copy(observedWechatId = "wxid_other_owner")
            ),
        )
        for ((expectedReason, badPass) in badPasses) {
            var clears = 0
            val r = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
                purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                includeTree = true,
                includeScreenshot = false,
                expectedBindingEpoch = epoch1,
                pass1 = badPass,
                apiLevel = 35,
                clearSubtreeOnce = { clears++; true },
                recollectOnce = { error("must not recollect") },
            )
            assertFalse("expected no adopt for $expectedReason", r.adopted)
            assertEquals(0, clears)
            assertEquals(expectedReason, r.diag.skipReason)
            assertTrue(r.selectedPass.snapshot.nodes.isEmpty())
        }

        // 3b) Normal first-read-already-succeeded (firstValid / firstValidOld on both API>=33 and API<33):
        // MUST preserve nodes, stats, and cache persistence while forbidding 2nd refresh / clear / recollect;
        // UNLESS a security/identity/binding guard failed (then non-empty nodes MUST still be stripped).
        for ((api, refreshed) in listOf(36 to 2, 32 to 2, 36 to 1, 32 to 1)) {
            var secondRefreshCalls = 0
            var clearCalls = 0
            var rereadCalls = 0
            val validFirstRes = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
                purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                includeTree = true,
                includeScreenshot = false,
                expectedBindingEpoch = epoch1,
                pass1 = makePass(
                    snapshot = populatedSnap,
                    rootRefreshedCount = refreshed,
                    rootZeroChildCount = 0,
                ),
                apiLevel = api,
                secondNormalRefreshAndRecheck = {
                    secondRefreshCalls++
                    error("must not do 2nd refresh when first read already succeeded")
                },
                clearSubtreeOnce = {
                    clearCalls++
                    true
                },
                recollectOnce = {
                    rereadCalls++
                    error("must not recollect when first read already succeeded")
                },
            )
            assertFalse(validFirstRes.adopted)
            assertEquals(UnreadCacheRereadSkipReason.NOT_ZERO_CHILD, validFirstRes.diag.skipReason)
            assertEquals(UnreadCacheRereadOutcome.NOT_ATTEMPTED, validFirstRes.diag.outcome)
            assertEquals(0, secondRefreshCalls)
            assertEquals(0, clearCalls)
            assertEquals(0, rereadCalls)
            assertEquals(populatedNodes, validFirstRes.selectedPass.snapshot.nodes)
            assertEquals(populatedStats, validFirstRes.selectedPass.snapshot.debugStats)
            assertTrue(AgentAccessibilityService.shouldPersistUnreadReconcileSnapshotCache(validFirstRes))
        }

        val blockedPopulatedPasses = listOf(
            UnreadCacheRereadSkipReason.SCREEN_LOCKED to makePass(
                snapshot = populatedSnap,
                rootZeroChildCount = 0,
                screenUnlocked = false,
            ),
            UnreadCacheRereadSkipReason.CLONE_OR_UNVERIFIED_IDENTITY to makePass(
                snapshot = populatedSnap,
                rootZeroChildCount = 0,
                osWindowUserMatchPrimary = false,
            ),
            UnreadCacheRereadSkipReason.CLONE_OR_UNVERIFIED_IDENTITY to makePass(
                snapshot = populatedSnap,
                rootZeroChildCount = 0,
                windowTitle = "微信(分身)",
            ),
            UnreadCacheRereadSkipReason.GUARD_NOT_PRIMARY_VERIFIED to makePass(
                snapshot = populatedSnap,
                rootZeroChildCount = 0,
                guardDecision = GuardDecision(
                    allowed = false,
                    errorCode = "CLONE_WINDOW_FORBIDDEN",
                    source = WeChatWindowSource.CLONE_B,
                ),
            ),
        )
        for ((expectedReason, blockedPass) in blockedPopulatedPasses) {
            var clears = 0
            val res = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
                purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                includeTree = true,
                includeScreenshot = false,
                expectedBindingEpoch = epoch1,
                pass1 = blockedPass,
                apiLevel = 35,
                clearSubtreeOnce = { clears++; true },
                recollectOnce = { error("must not recollect") },
            )
            assertFalse(res.adopted)
            assertEquals(0, clears)
            assertEquals(expectedReason, res.diag.skipReason)
            assertTrue("blocked pass $expectedReason must strip nodes", res.selectedPass.snapshot.nodes.isEmpty())
            assertFalse(AgentAccessibilityService.shouldPersistUnreadReconcileSnapshotCache(res))
        }

        // Desktop / other NON_WECHAT app and primary WeChat activeRoot fallback allowed by existing guard
        // MUST preserve valid first-read nodes and cache behavior on BOTH API 32 and API 36 without attempting reread.
        val desktopNodes = listOf(node(10, text = "微信", bounds = intArrayOf(100, 400, 260, 560)))
        val desktopSnap = populatedSnap.copy(
            pkg = "com.android.launcher3",
            activity = "com.android.launcher3.Launcher",
            nodes = desktopNodes,
            snapshotId = "snap_desktop",
        )
        for (api in listOf(32, 36)) {
            var desktopClears = 0
            val desktopRes = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
                purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                includeTree = true,
                includeScreenshot = false,
                expectedBindingEpoch = epoch1,
                pass1 = makePass(
                    snapshot = desktopSnap,
                    guardDecision = GuardDecision(allowed = true, source = WeChatWindowSource.NON_WECHAT),
                    pkg = "com.android.launcher3",
                    entryPkg = "com.android.launcher3",
                    rootPkg = "com.android.launcher3",
                    activity = "com.android.launcher3.Launcher",
                    windowTitle = "桌面",
                    entryTitle = "桌面",
                    rootRefreshedCount = 1,
                    rootZeroChildCount = 0,
                ),
                apiLevel = api,
                secondNormalRefreshAndRecheck = { error("desktop NON_WECHAT must not trigger 2nd refresh") },
                clearSubtreeOnce = { desktopClears++; true },
                recollectOnce = { error("desktop NON_WECHAT must not trigger recollect") },
            )
            assertFalse("api=$api", desktopRes.adopted)
            assertEquals("api=$api", 0, desktopClears)
            assertEquals("api=$api", 0, desktopRes.diag.rereadCalls)
            assertEquals("api=$api", desktopNodes, desktopRes.selectedPass.snapshot.nodes)
            assertTrue("api=$api desktop cache preserved", AgentAccessibilityService.shouldPersistUnreadReconcileSnapshotCache(desktopRes))

            for (zeroCnt in listOf(0, 1)) {
                var fbClears = 0
                val fallbackRes = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
                    purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                    includeTree = true,
                    includeScreenshot = false,
                    expectedBindingEpoch = epoch1,
                    pass1 = makePass(
                        snapshot = populatedSnap.copy(snapshotId = "snap_fb_${api}_$zeroCnt"),
                        rootRefreshedCount = 1,
                        rootZeroChildCount = zeroCnt,
                        usedActiveRootFallback = true,
                    ),
                    apiLevel = api,
                    secondNormalRefreshAndRecheck = { error("activeRoot fallback must not trigger 2nd refresh") },
                    clearSubtreeOnce = { fbClears++; true },
                    recollectOnce = { error("activeRoot fallback must not trigger recollect") },
                )
                assertFalse("api=$api z=$zeroCnt", fallbackRes.adopted)
                assertEquals("api=$api z=$zeroCnt", 0, fbClears)
                assertEquals("api=$api z=$zeroCnt", 0, fallbackRes.diag.rereadCalls)
                assertEquals("api=$api z=$zeroCnt", UnreadCacheRereadSkipReason.OCCLUDED_OR_FALLBACK, fallbackRes.diag.skipReason)
                assertEquals("api=$api z=$zeroCnt", populatedNodes, fallbackRes.selectedPass.snapshot.nodes)
                assertTrue("api=$api z=$zeroCnt fallback cache preserved", AgentAccessibilityService.shouldPersistUnreadReconcileSnapshotCache(fallbackRes))
            }
        }

        // 3c) Second normal refresh risk scenarios (empty first pass with rootRefreshedCount=1 -> risky 2nd pass)
        val secondPassRiskCases = listOf(
            "secondNull" to (36 to { null }),
            "secondMiss" to (36 to { makePass(rootRefreshedCount = 1) }),
            "secondEpoch" to (36 to { makePass(bindingEpoch = epoch1.copy(loginEpoch = 6L)) }),
            "secondClone" to (36 to { makePass(osWindowUserMatchPrimary = false) }),
            "secondForeign" to (36 to { makePass(rootPkg = "qa.other") }),
            "secondOverlay" to (36 to { makePass(visibleWindowCount = 2) }),
            "secondWrongWithNodes" to (36 to { makePass(snapshot = populatedSnap, rootPkg = "qa.other", rootZeroChildCount = 0) }),
            "secondReplacedWithNodes" to (36 to { makePass(snapshot = populatedSnap, bindingEpoch = epoch1.copy(wsSessionEpoch = 8L), rootZeroChildCount = 0) }),
            "secondIdWithNodes" to (36 to { makePass(snapshot = populatedSnap, windowId = 64, entryWindowId = 64, rootWindowId = 64, rootZeroChildCount = 0) }),
            "secondWrongWithNodesOldApi" to (32 to { makePass(snapshot = populatedSnap, rootPkg = "qa.other", rootZeroChildCount = 0) }),
            "secondEmptyOld" to (32 to { makePass() }),
            "secondNotFocused" to (36 to { makePass(isFocused = false) }),
            "secondBoundChanged" to (36 to { makePass(bindingSnapshot = binding1.copy(bindingVersion = 4)) }),
        )
        for ((label, apiAndProvider) in secondPassRiskCases) {
            val (api, secondProvider) = apiAndProvider
            var clears = 0
            var rereads = 0
            val res = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
                purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                includeTree = true,
                includeScreenshot = false,
                expectedBindingEpoch = epoch1,
                pass1 = makePass(rootRefreshedCount = 1),
                apiLevel = api,
                secondNormalRefreshAndRecheck = { secondProvider() },
                clearSubtreeOnce = { clears++; true },
                recollectOnce = { rereads++; populatedSnap.let { makePass(snapshot = it, rootZeroChildCount = 0) } },
            )
            assertFalse(label, res.adopted)
            assertEquals(label, 0, clears)
            assertEquals(label, 0, rereads)
            assertTrue(label, res.selectedPass.snapshot.nodes.isEmpty())
        }

        // Empty on 1st and 2nd normal refresh on API>=33 recovers via clearCachedSubtree ONCE
        run {
            var clears = 0
            var rereads = 0
            val secondEmptyRecovers = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
                purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                includeTree = true,
                includeScreenshot = false,
                expectedBindingEpoch = epoch1,
                pass1 = makePass(rootRefreshedCount = 1),
                apiLevel = 36,
                secondNormalRefreshAndRecheck = { makePass(rootRefreshedCount = 2) },
                clearSubtreeOnce = { clears++; true },
                recollectOnce = { rereads++; makePass(snapshot = populatedSnap, rootRefreshedCount = 1, rootZeroChildCount = 0) },
            )
            assertTrue(secondEmptyRecovers.adopted)
            assertEquals(1, clears)
            assertEquals(1, rereads)
            assertEquals(populatedNodes, secondEmptyRecovers.selectedPass.snapshot.nodes)
            assertTrue(AgentAccessibilityService.shouldPersistUnreadReconcileSnapshotCache(secondEmptyRecovers))
        }

        // API < 33 & binding epoch mismatch & clearCachedSubtree returning false
        run {
            var clears = 0
            val rApi = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
                purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                includeTree = true,
                includeScreenshot = false,
                expectedBindingEpoch = epoch1,
                pass1 = pass1,
                apiLevel = 32,
                clearSubtreeOnce = { clears++; true },
                recollectOnce = { error("must not recollect") },
            )
            assertFalse(rApi.adopted)
            assertEquals(0, clears)
            assertEquals(UnreadCacheRereadSkipReason.API_BELOW_33, rApi.diag.skipReason)

            val rEpoch = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
                purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                includeTree = true,
                includeScreenshot = false,
                expectedBindingEpoch = epoch1.copy(wsSessionEpoch = epoch1.wsSessionEpoch + 1),
                pass1 = pass1,
                apiLevel = 35,
                clearSubtreeOnce = { clears++; true },
                recollectOnce = { error("must not recollect") },
            )
            assertFalse(rEpoch.adopted)
            assertEquals(0, clears)
            assertEquals(UnreadCacheRereadSkipReason.BINDING_EPOCH_MISMATCH, rEpoch.diag.skipReason)

            val rNoEpoch = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
                purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                includeTree = true,
                includeScreenshot = false,
                expectedBindingEpoch = null,
                pass1 = pass1,
                apiLevel = 35,
                clearSubtreeOnce = { clears++; true },
                recollectOnce = { error("must not recollect") },
            )
            assertFalse(rNoEpoch.adopted)
            assertEquals(0, clears)
            assertEquals(UnreadCacheRereadSkipReason.BINDING_EPOCH_MISMATCH, rNoEpoch.diag.skipReason)

            var rereads = 0
            val rClearFalse = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
                purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                includeTree = true,
                includeScreenshot = false,
                expectedBindingEpoch = epoch1,
                pass1 = pass1,
                apiLevel = 35,
                clearSubtreeOnce = { false },
                recollectOnce = { rereads++; pass2 },
            )
            assertFalse(rClearFalse.adopted)
            assertEquals(0, rereads)
            assertEquals(UnreadCacheRereadSkipReason.CLEAR_SUBTREE_REJECTED, rClearFalse.diag.skipReason)
            assertEquals(UnreadCacheRereadOutcome.REJECTED_CLEAR_FAILED, rClearFalse.diag.outcome)
        }

        // 4) Negative post-checks: if window switched, epoch/binding changed, focus lost, occluded/clone, still empty, or guard blocked -> REJECT!
        val postRejectCases = listOf(
            UnreadCacheRereadOutcome.REJECTED_STILL_EMPTY to makePass(snapshot = emptySnap, rootZeroChildCount = 1),
            UnreadCacheRereadOutcome.REJECTED_WINDOW_CHANGED to makePass(snapshot = populatedSnap, windowId = 42, entryWindowId = 42, rootWindowId = 42, rootZeroChildCount = 0),
            UnreadCacheRereadOutcome.REJECTED_WINDOW_CHANGED to makePass(snapshot = populatedSnap, activity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", rootZeroChildCount = 0),
            UnreadCacheRereadOutcome.REJECTED_NOT_FOCUSED to makePass(snapshot = populatedSnap, isFocused = false, rootZeroChildCount = 0),
            UnreadCacheRereadOutcome.REJECTED_EPOCH_CHANGED to makePass(snapshot = populatedSnap, bindingEpoch = epoch1.copy(wsSessionEpoch = epoch1.wsSessionEpoch + 1), rootZeroChildCount = 0),
            UnreadCacheRereadOutcome.REJECTED_EPOCH_CHANGED to makePass(snapshot = populatedSnap, bindingSnapshot = binding1.copy(bindingVersion = 9), rootZeroChildCount = 0),
            UnreadCacheRereadOutcome.REJECTED_OCCLUDED_OR_CLONE to makePass(snapshot = populatedSnap, visibleWindowCount = 2, rootZeroChildCount = 0),
            UnreadCacheRereadOutcome.REJECTED_OCCLUDED_OR_CLONE to makePass(snapshot = populatedSnap, osWindowUserMatchPrimary = false, rootZeroChildCount = 0),
        )
        for ((expectedOutcome, badPass2) in postRejectCases) {
            var recycled2 = false
            val r = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
                purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                includeTree = true,
                includeScreenshot = false,
                expectedBindingEpoch = epoch1,
                pass1 = pass1,
                apiLevel = 35,
                clearSubtreeOnce = { true },
                recollectOnce = { badPass2 },
                recyclePass2 = { recycled2 = true },
            )
            assertFalse("must reject $expectedOutcome", r.adopted)
            assertEquals(expectedOutcome, r.diag.outcome)
            assertTrue(recycled2)
            assertTrue(r.selectedPass.snapshot.nodes.isEmpty())
        }

        // If pass2 triggers isolation block (e.g. switched to clone during reread), MUST return blocked pass2 decision!
        val blockedPass2 = makePass(
            snapshot = emptySnap.copy(pkg = WECHAT_PACKAGE, treeHash = "blocked_clone_b"),
            guardDecision = GuardDecision(allowed = false, errorCode = "CLONE_WINDOW_FORBIDDEN", source = WeChatWindowSource.CLONE_B),
            osWindowUserMatchPrimary = false,
            rootZeroChildCount = 0,
        )
        val blockedRes = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
            purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
            includeTree = true,
            includeScreenshot = false,
            expectedBindingEpoch = epoch1,
            pass1 = pass1,
            apiLevel = 35,
            clearSubtreeOnce = { true },
            recollectOnce = { blockedPass2 },
        )
        assertFalse(blockedRes.adopted)
        assertEquals(UnreadCacheRereadOutcome.REJECTED_IDENTITY_OR_GUARD, blockedRes.diag.outcome)
        assertFalse(blockedRes.selectedPass.guardDecision.allowed)
        assertEquals("CLONE_WINDOW_FORBIDDEN", blockedRes.selectedPass.guardDecision.errorCode)

        // 5) Stale zero-child root with UNKNOWN source + WECHAT_SOURCE_UNKNOWN: allow clearCachedSubtree reread,
        // but only adopt when pass2 proves PRIMARY_VERIFIED with the bound primaryWechatId from bindingEpoch.
        val staleUnknownPass1 = makePass(
            guardDecision = GuardDecision(
                allowed = false,
                errorCode = "WECHAT_SOURCE_UNKNOWN",
                source = WeChatWindowSource.UNKNOWN,
            ),
        )
        val staleOkRes = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
            purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
            includeTree = true,
            includeScreenshot = false,
            expectedBindingEpoch = epoch1,
            pass1 = staleUnknownPass1,
            apiLevel = 35,
            clearSubtreeOnce = { true },
            recollectOnce = {
                makePass(
                    rootToken = "root_recovered",
                    snapshot = populatedSnap,
                    rootZeroChildCount = 0,
                )
            },
        )
        assertTrue(staleOkRes.adopted)
        assertEquals(populatedSnap, staleOkRes.selectedPass.snapshot)

        // Must NOT reread stale UNKNOWN if osWindowUserMatchPrimary is not explicitly true
        val staleWrongUser = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
            purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
            includeTree = true,
            includeScreenshot = false,
            expectedBindingEpoch = epoch1,
            pass1 = staleUnknownPass1.copy(osWindowUserMatchPrimary = false),
            apiLevel = 35,
            clearSubtreeOnce = { error("must not clear for non-primary user") },
            recollectOnce = { error("must not recollect for non-primary user") },
        )
        assertFalse(staleWrongUser.adopted)

        // Must NOT adopt pass2 whose resolved WeChat id differs from bindingEpoch.primaryWechatId
        val staleWrongId = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
            purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
            includeTree = true,
            includeScreenshot = false,
            expectedBindingEpoch = epoch1,
            pass1 = staleUnknownPass1,
            apiLevel = 35,
            clearSubtreeOnce = { true },
            recollectOnce = {
                makePass(
                    rootToken = "root_wrong_id",
                    snapshot = populatedSnap,
                    rootZeroChildCount = 0,
                    guardDecision = primaryAllowed.copy(observedWechatId = "wxid_attacker_other"),
                )
            },
        )
        assertFalse(staleWrongId.adopted)
        assertEquals(UnreadCacheRereadOutcome.REJECTED_IDENTITY_OR_GUARD, staleWrongId.diag.outcome)
    }

    @Test
    fun rpcDispatcherPlumbsPurposeAndScreenshotFlagWithoutChangingNonReconcileBehavior() {
        val engine = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundWechatId = "wxid_cs_primary",
                subscriptionId = "sub_rpc_cache",
                bindingVersion = 1,
                managedProfileActive = true,
            )
        )
        engine.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
        val winMeta = VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 51, rootReadable = true, isFocused = true, isActive = true)
        val chatNodesList = listOf(node(1, text = "林女士", bounds = intArrayOf(40, 220, 980, 340)))
        val nowMs = System.currentTimeMillis()
        engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.LauncherUI",
                windowTitle = "微信",
                windowId = 51,
                nodeCount = 4,
                nodes = meNodes("wxid_cs_primary"),
                nowMs = nowMs,
                visibleWindows = listOf(winMeta),
            )
        )
        assertTrue(engine.verifyPrimaryFromLocalOcr("wxid_cs_primary", windowId = 51, nowMs = nowMs).allowed)

        val seenPurposes = mutableListOf<String>()
        val seenScreenshotFlags = mutableListOf<Boolean>()
        val bridge = object : ObservationBridge {
            override fun hasA11y(): Boolean = true
            override fun isDeviceUnlocked(): Boolean = true
            override fun currentPackage(): String = WECHAT_PACKAGE
            override fun currentActivity(): String = "com.tencent.mm.ui.LauncherUI"
            override fun currentActiveWindowId(): Int = 51
            override fun captureUiTree(maxNodes: Int, maskPasswords: Boolean, updateCache: Boolean): UiTreeSnapshot? = null
            override fun captureUiTreeForObserve(
                maxNodes: Int,
                maskPasswords: Boolean,
                updateCache: Boolean,
                purpose: String,
                includeScreenshot: Boolean,
                expectedBindingEpoch: com.touchlink.android.wechat.UnreadReconcileBindingEpoch?,
            ): UiTreeCaptureOutcome {
                seenPurposes += purpose
                seenScreenshotFlags += includeScreenshot
                val stats = UiTreeExtractDiagStats(
                    rawWindowCount = 1,
                    appWindowCount = 1,
                    visibleMetaCount = 1,
                    readableMetaCount = 1,
                    rootNonNullCount = 1,
                    rootRefreshedCount = 2,
                    rootZeroChildCount = 0,
                    visitedNodeCount = 10,
                    validBoundsCount = 4,
                    meaningfulCount = 2,
                    extractedNodeCount = 1,
                    guardAllowed = true,
                    postGuardAllowed = true,
                )
                val obsDecision = engine.onWindowObservation(
                    WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        activity = "com.tencent.mm.ui.LauncherUI",
                        windowTitle = "微信",
                        windowId = 51,
                        nodeCount = chatNodesList.size,
                        nodes = chatNodesList,
                        nowMs = System.currentTimeMillis(),
                        visibleWindows = listOf(winMeta),
                    )
                )
                val snap = UiTreeSnapshot(
                    tsMs = System.currentTimeMillis(),
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    screenW = 1080,
                    screenH = 2400,
                    treeHash = "h_ok",
                    nodes = if (obsDecision.allowed) chatNodesList else emptyList(),
                    windowCount = 1,
                    snapshotId = "s_ok",
                    debugStats = stats.copy(
                        guardAllowed = obsDecision.allowed,
                        postGuardAllowed = obsDecision.allowed,
                    ),
                )
                val diag = if (purpose == OBSERVE_PURPOSE_UNREAD_RECONCILE && updateCache && !includeScreenshot) {
                    UnreadCacheRereadDiag(
                        purposeReconcile = true,
                        attempted = true,
                        outcome = UnreadCacheRereadOutcome.ADOPTED,
                        clearSubtreeCalls = 1,
                        clearSubtreeSucceeded = true,
                        rereadCalls = 1,
                        preRefreshCount = 2,
                        rereadRefreshCount = 1,
                        preZeroChildCount = 1,
                        rereadZeroChildCount = 0,
                        adopted = true,
                        adoptedNodeCount = 1,
                    )
                } else {
                    UnreadCacheRereadDiag.forSkipped(
                        purposeReconcile = purpose == OBSERVE_PURPOSE_UNREAD_RECONCILE,
                        includeTree = updateCache,
                        includeScreenshot = includeScreenshot,
                    )
                }
                return UiTreeCaptureOutcome(snapshot = snap, cacheRereadDiag = diag)
            }
            override fun evaluateLiveGuard(): GuardDecision = engine.checkScreenshotAllowed(System.currentTimeMillis())
            override fun getRecentToasts(windowMs: Long): List<String> = emptyList()
            override fun eventsSince(sinceMs: Long): List<String> = emptyList()
            override fun clearObservationCaches() {}
            override fun getDisplaySize(): Pair<Int, Int> = 1080 to 2400
            override fun supportsA11yScreenshot(): Boolean = false
            override suspend fun takeA11yScreenshot(quality: Int, maxDim: Int, somNodes: List<UiNodeSummary>?, overlayGate: CaptureOverlayGate?) =
                ScreenshotCaptureResult(null, "none", false)
            override fun isScreenCaptureActive(): Boolean = false
            override fun invalidateScreenCaptureAtOrBefore(cutoffMs: Long) {}
            override fun clearScreenCaptureCache() {}
            override suspend fun captureMediaProjection(somNodes: List<UiNodeSummary>?, quality: Int, minFrameTimeMs: Long) =
                ScreenshotCaptureResult(null, "none", false)
        }
        val collector = ObservationCollector(engine, bridge)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val app = Application()
        val router = HybridActionRouter(IntentExecutor(app), A11yExecutor(), Esp32Executor(app))
        val dispatcher = RpcDispatcher(
            context = app,
            scope = scope,
            router = router,
            batchRunner = BatchRunner(router, collector),
            observer = collector,
            screenCapture = ScreenCaptureManager(app),
            onTaskUiUpdate = { _, _, _ -> },
        )
        try {
            // Non-reconcile request emits ZERO OBS_CACHE logs
            AgentRuntime.clearLogs()
            val nonRecRes = runBlocking {
                dispatcher.handleObserve(
                    org.json.JSONObject()
                        .put("include_tree", true)
                        .put("include_screenshot", false)
                )
            }
            assertTrue(nonRecRes.getBoolean("ok"))
            assertEquals(listOf(""), seenPurposes)
            assertEquals(0, AgentRuntime.logs.value.count { it.tag == "OBS_CACHE" })

            // unread_reconcile with screenshot=true skips reread cleanly
            AgentRuntime.clearLogs()
            runBlocking {
                dispatcher.handleObserve(
                    org.json.JSONObject()
                        .put("purpose", OBSERVE_PURPOSE_UNREAD_RECONCILE)
                        .put("include_tree", true)
                        .put("include_screenshot", true)
                )
            }
            val scrLogs = AgentRuntime.logs.value.filter { it.tag == "OBS_CACHE" }
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertEquals(1, scrLogs.size)
                assertTrue(scrLogs[0].message.contains("skip=SCREENSHOT_NOT_ALLOWED"))
                assertTrue(scrLogs[0].message.contains("attempted=false"))
            } else {
                assertEquals(0, scrLogs.size)
            }

            // unread_reconcile non-screenshot runs reread path and emits sanitized OBS_CACHE without wire leakage
            AgentRuntime.clearLogs()
            val recRes = runBlocking {
                dispatcher.handleObserve(
                    org.json.JSONObject()
                        .put("purpose", OBSERVE_PURPOSE_UNREAD_RECONCILE)
                        .put("include_tree", true)
                        .put("include_screenshot", false)
                )
            }
            val obsJson = recRes.getJSONObject("observation")
            assertEquals(1, obsJson.getJSONArray("nodes").length())
            assertFalse(obsJson.has("cacheRereadDiag"))
            assertFalse(obsJson.has("cacheRereadDiagnostic"))
            val cacheLogs = AgentRuntime.logs.value.filter { it.tag == "OBS_CACHE" }
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertEquals(1, cacheLogs.size)
                assertTrue(cacheLogs[0].message.contains("outcome=ADOPTED"))
            } else {
                assertEquals(0, cacheLogs.size)
            }

            // Release mode (debugEnabled = false) emits ZERO OBS_CACHE / OBS_DIAG logs
            AgentRuntime.clearLogs()
            val relCollect = runBlocking {
                collector.collectDetailedForPurpose(
                    includeTree = true,
                    includeScreenshot = false,
                    purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                )
            }
            dispatcher.buildObserveRpcResult(
                obs = relCollect,
                includeTree = true,
                debugEnabled = false,
                purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
            )
            assertEquals(0, AgentRuntime.logs.value.count { it.tag == "OBS_CACHE" || it.tag == "OBS_DIAG" })
        } finally {
            scope.cancel()
            AgentRuntime.clearLogs()
            AgentRuntime.resetUnreadReconcileDiag()
        }
    }

    @Test
    fun normalUnreadListFirstValidAndSecondPassRiskThroughFinalRpcFlowRegression() {
        val engine = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundWechatId = "wxid_cs_primary",
                subscriptionId = "sub_rpc_first_valid",
                bindingVersion = 2,
                managedProfileActive = true,
            )
        )
        engine.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
        val winMeta = VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 57, rootReadable = true, isFocused = true, isActive = true)
        val nowMs = System.currentTimeMillis()
        engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.LauncherUI",
                windowTitle = "微信",
                windowId = 57,
                nodeCount = 4,
                nodes = meNodes("wxid_cs_primary"),
                nowMs = nowMs,
                visibleWindows = listOf(winMeta),
            )
        )
        assertTrue(engine.verifyPrimaryFromLocalOcr("wxid_cs_primary", windowId = 57, nowMs = nowMs).allowed)
        AgentRuntime.updateBindingEpochIdentity(
            subscriptionId = "sub_rpc_first_valid",
            deviceId = "dev_rpc_1",
            bindingVersion = 2,
            primaryWechatId = "wxid_cs_primary",
        )
        val listNodes = listOf(
            node(1, text = "林女士", bounds = intArrayOf(40, 220, 980, 320)),
            node(2, text = "请问这款还在吗", bounds = intArrayOf(40, 340, 980, 420)),
        )

        var scenarioApi = 36
        var currentWindowPkg = WECHAT_PACKAGE
        var currentWindowAct = "com.tencent.mm.ui.LauncherUI"
        var currentWindowId = 57
        var scenarioPass1Factory: (UnreadReconcileBindingEpoch) -> AgentAccessibilityService.UnreadReconcileWindowSnapshot<String> = { error("unset") }
        var scenarioSecondFactory: ((UnreadReconcileBindingEpoch) -> AgentAccessibilityService.UnreadReconcileWindowSnapshot<String>?) = { null }
        var secondRefreshCalls = 0
        var clearCalls = 0
        var rereadCalls = 0
        var cachedSnapshot: UiTreeSnapshot? = null

        val bridge = object : ObservationBridge {
            override fun hasA11y(): Boolean = true
            override fun isDeviceUnlocked(): Boolean = true
            override fun currentPackage(): String = currentWindowPkg
            override fun currentActivity(): String = currentWindowAct
            override fun currentActiveWindowId(): Int = currentWindowId
            override fun captureUiTree(maxNodes: Int, maskPasswords: Boolean, updateCache: Boolean): UiTreeSnapshot? = null
            override fun captureUiTreeForObserve(
                maxNodes: Int,
                maskPasswords: Boolean,
                updateCache: Boolean,
                purpose: String,
                includeScreenshot: Boolean,
                expectedBindingEpoch: UnreadReconcileBindingEpoch?,
            ): UiTreeCaptureOutcome {
                val epoch = AgentRuntime.captureUnreadReconcileBindingEpoch()
                val p1 = scenarioPass1Factory(epoch)
                val flowRes = AgentAccessibilityService.executeUnreadReconcileSubtreeRereadFlow(
                    purpose = purpose,
                    includeTree = updateCache,
                    includeScreenshot = includeScreenshot,
                    expectedBindingEpoch = expectedBindingEpoch,
                    pass1 = p1,
                    apiLevel = scenarioApi,
                    secondNormalRefreshAndRecheck = {
                        secondRefreshCalls++
                        scenarioSecondFactory(epoch)
                    },
                    clearSubtreeOnce = {
                        clearCalls++
                        true
                    },
                    recollectOnce = {
                        rereadCalls++
                        null
                    },
                )
                if (AgentAccessibilityService.shouldPersistUnreadReconcileSnapshotCache(flowRes)) {
                    cachedSnapshot = flowRes.selectedPass.snapshot
                }
                return UiTreeCaptureOutcome(
                    snapshot = flowRes.selectedPass.snapshot,
                    cacheRereadDiag = flowRes.diag,
                )
            }
            override fun evaluateLiveGuard(): GuardDecision = engine.checkScreenshotAllowed(System.currentTimeMillis())
            override fun getRecentToasts(windowMs: Long): List<String> = emptyList()
            override fun eventsSince(sinceMs: Long): List<String> = emptyList()
            override fun clearObservationCaches() { cachedSnapshot = null }
            override fun getDisplaySize(): Pair<Int, Int> = 1080 to 2400
            override fun supportsA11yScreenshot(): Boolean = false
            override suspend fun takeA11yScreenshot(quality: Int, maxDim: Int, somNodes: List<UiNodeSummary>?, overlayGate: CaptureOverlayGate?) =
                ScreenshotCaptureResult(null, "none", false)
            override fun isScreenCaptureActive(): Boolean = false
            override fun invalidateScreenCaptureAtOrBefore(cutoffMs: Long) {}
            override fun clearScreenCaptureCache() {}
            override suspend fun captureMediaProjection(somNodes: List<UiNodeSummary>?, quality: Int, minFrameTimeMs: Long) =
                ScreenshotCaptureResult(null, "none", false)
        }

        val collector = ObservationCollector(engine, bridge)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val app = Application()
        val router = HybridActionRouter(IntentExecutor(app), A11yExecutor(), Esp32Executor(app))
        val dispatcher = RpcDispatcher(
            context = app,
            scope = scope,
            router = router,
            batchRunner = BatchRunner(router, collector),
            observer = collector,
            screenCapture = ScreenCaptureManager(app),
            onTaskUiUpdate = { _, _, _ -> },
        )

        fun buildSnapshot(
            epoch: UnreadReconcileBindingEpoch,
            nodes: List<UiNodeSummary>,
            refreshedCount: Int,
            zeroChildCount: Int,
            rootPkg: String = WECHAT_PACKAGE,
            winId: Int = 57,
            bindingEpochOverride: UnreadReconcileBindingEpoch = epoch,
        ): AgentAccessibilityService.UnreadReconcileWindowSnapshot<String> {
            val obsDecision = engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowTitle = "微信",
                    windowId = winId,
                    nodeCount = nodes.size,
                    nodes = nodes,
                    nowMs = System.currentTimeMillis(),
                    visibleWindows = listOf(winMeta.copy(windowId = winId)),
                )
            )
            val stats = UiTreeExtractDiagStats(
                rawWindowCount = 1,
                appWindowCount = 1,
                visibleMetaCount = 1,
                readableMetaCount = 1,
                rootNonNullCount = 1,
                rootRefreshedCount = refreshedCount,
                rootZeroChildCount = zeroChildCount,
                visitedNodeCount = if (nodes.isEmpty()) 1 else 14,
                validBoundsCount = nodes.size,
                meaningfulCount = nodes.size,
                extractedNodeCount = nodes.size,
                guardAllowed = obsDecision.allowed,
                postGuardAllowed = obsDecision.allowed,
            )
            val snap = UiTreeSnapshot(
                tsMs = System.currentTimeMillis(),
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.LauncherUI",
                screenW = 1080,
                screenH = 2400,
                treeHash = if (nodes.isEmpty()) "h_empty" else "h_list",
                nodes = if (obsDecision.allowed) nodes else emptyList(),
                windowCount = 1,
                snapshotId = if (nodes.isEmpty()) "s_empty" else "s_list",
                debugStats = stats,
            )
            return AgentAccessibilityService.UnreadReconcileWindowSnapshot(
                rootToken = "old_root",
                snapshot = snap,
                guardDecision = obsDecision,
                pkg = WECHAT_PACKAGE,
                entryPkg = WECHAT_PACKAGE,
                rootPkg = rootPkg,
                windowId = winId,
                entryWindowId = winId,
                rootWindowId = winId,
                activity = "com.tencent.mm.ui.LauncherUI",
                isFocused = true,
                isActive = true,
                rootReadable = true,
                osWindowUserMatchPrimary = true,
                windowTitle = "微信",
                entryTitle = "微信",
                visibleWindowCount = 1,
                appWindowCount = 1,
                rootNonNullCount = 1,
                rootRefreshedCount = refreshedCount,
                rootZeroChildCount = zeroChildCount,
                usedActiveRootFallback = false,
                abnormalImeBounds = false,
                bindingEpoch = bindingEpochOverride,
                bindingSnapshot = engine.currentBindingSnapshot(),
                screenUnlocked = true,
                consentOrContinuityActive = false,
            )
        }

        try {
            fun resetBridgeToPrimaryWeChat() {
                currentWindowPkg = WECHAT_PACKAGE
                currentWindowAct = "com.tencent.mm.ui.LauncherUI"
                currentWindowId = 57
            }

            // 1. firstValid (API 36) & firstValidOld (API 32) through full applyDecisionToObservation + RpcDispatcher.handleObserve
            for (api in listOf(36, 32)) {
                resetBridgeToPrimaryWeChat()
                scenarioApi = api
                secondRefreshCalls = 0
                clearCalls = 0
                rereadCalls = 0
                cachedSnapshot = null
                scenarioPass1Factory = { ep -> buildSnapshot(ep, listNodes, refreshedCount = 2, zeroChildCount = 0) }
                AgentRuntime.clearLogs()
                val res = runBlocking {
                    dispatcher.handleObserve(
                        org.json.JSONObject()
                            .put("purpose", OBSERVE_PURPOSE_UNREAD_RECONCILE)
                            .put("include_tree", true)
                            .put("include_screenshot", false)
                    )
                }
                assertTrue("api=$api ok", res.getBoolean("ok"))
                assertEquals("api=$api secondRefresh", 0, secondRefreshCalls)
                assertEquals("api=$api clearCalls", 0, clearCalls)
                assertEquals("api=$api rereadCalls", 0, rereadCalls)
                val rpcNodes = res.getJSONObject("observation").getJSONArray("nodes")
                assertEquals("api=$api final RPC nodes preserved", 2, rpcNodes.length())
                assertEquals("林女士", rpcNodes.getJSONObject(0).getString("text"))
                assertEquals("请问这款还在吗", rpcNodes.getJSONObject(1).getString("text"))
                assertNotNull("api=$api cache updated", cachedSnapshot)
                assertEquals(2, cachedSnapshot!!.nodes.size)
                assertEquals(
                    0,
                    AgentRuntime.logs.value.count {
                        it.tag == "OBS_DIAG" && !it.message.startsWith("OBS_RPC purpose_reconcile=true")
                    }
                )
                val cacheLogs = AgentRuntime.logs.value.filter { it.tag == "OBS_CACHE" }
                if (com.touchlink.android.BuildConfig.DEBUG) {
                    assertEquals(1, cacheLogs.size)
                    assertTrue(cacheLogs[0].message.contains("skip=NOT_ZERO_CHILD"))
                    assertTrue(cacheLogs[0].message.contains("clear_calls=0"))
                } else {
                    assertEquals(0, cacheLogs.size)
                }
            }

            // 2. Desktop / NON_WECHAT app (API 32 & 36) MUST preserve desktop nodes & normal cache through final RPC so server can open WeChat
            val desktopNodes = listOf(node(11, text = "微信", bounds = intArrayOf(120, 420, 260, 560)))
            for (api in listOf(32, 36)) {
                scenarioApi = api
                secondRefreshCalls = 0
                clearCalls = 0
                rereadCalls = 0
                cachedSnapshot = null
                currentWindowPkg = "com.android.launcher3"
                currentWindowAct = "com.android.launcher3.Launcher"
                currentWindowId = 12
                scenarioPass1Factory = { ep ->
                    val desktopDec = engine.onWindowObservation(
                        WindowObservationInput(
                            pkg = "com.android.launcher3",
                            activity = "com.android.launcher3.Launcher",
                            windowTitle = "桌面",
                            windowId = 12,
                            nodeCount = desktopNodes.size,
                            nodes = desktopNodes,
                            nowMs = System.currentTimeMillis(),
                            visibleWindows = listOf(VisibleWindowMeta(pkg = "com.android.launcher3", windowId = 12, rootReadable = true, isFocused = true, isActive = true)),
                        )
                    )
                    assertTrue(desktopDec.allowed)
                    assertEquals(WeChatWindowSource.NON_WECHAT, desktopDec.source)
                    AgentAccessibilityService.UnreadReconcileWindowSnapshot(
                        rootToken = "desktop_root",
                        snapshot = UiTreeSnapshot(
                            tsMs = System.currentTimeMillis(),
                            pkg = "com.android.launcher3",
                            activity = "com.android.launcher3.Launcher",
                            screenW = 1080,
                            screenH = 2400,
                            treeHash = "h_desktop_$api",
                            nodes = desktopNodes,
                            windowCount = 1,
                            snapshotId = "s_desktop_$api",
                            debugStats = UiTreeExtractDiagStats(
                                rawWindowCount = 1,
                                appWindowCount = 1,
                                visibleMetaCount = 1,
                                readableMetaCount = 1,
                                rootNonNullCount = 1,
                                rootRefreshedCount = 1,
                                rootZeroChildCount = 0,
                                extractedNodeCount = desktopNodes.size,
                                guardAllowed = true,
                                postGuardAllowed = true,
                            ),
                        ),
                        guardDecision = desktopDec,
                        pkg = "com.android.launcher3",
                        entryPkg = "com.android.launcher3",
                        rootPkg = "com.android.launcher3",
                        windowId = 12,
                        entryWindowId = 12,
                        rootWindowId = 12,
                        activity = "com.android.launcher3.Launcher",
                        isFocused = true,
                        isActive = true,
                        rootReadable = true,
                        osWindowUserMatchPrimary = true,
                        windowTitle = "桌面",
                        entryTitle = "桌面",
                        visibleWindowCount = 1,
                        appWindowCount = 1,
                        rootNonNullCount = 1,
                        rootRefreshedCount = 1,
                        rootZeroChildCount = 0,
                        usedActiveRootFallback = false,
                        abnormalImeBounds = false,
                        bindingEpoch = ep,
                        bindingSnapshot = engine.currentBindingSnapshot(),
                        screenUnlocked = true,
                        consentOrContinuityActive = false,
                    )
                }
                val deskRpc = runBlocking {
                    dispatcher.handleObserve(
                        org.json.JSONObject()
                            .put("purpose", OBSERVE_PURPOSE_UNREAD_RECONCILE)
                            .put("include_tree", true)
                            .put("include_screenshot", false)
                    )
                }
                assertTrue(deskRpc.getBoolean("ok"))
                assertEquals(0, secondRefreshCalls)
                assertEquals(0, clearCalls)
                assertEquals(0, rereadCalls)
                val rpcDeskNodes = deskRpc.getJSONObject("observation").getJSONArray("nodes")
                assertEquals("api=$api desktop RPC nodes preserved", 1, rpcDeskNodes.length())
                assertEquals("微信", rpcDeskNodes.getJSONObject(0).getString("text"))
                assertNotNull("api=$api desktop cache updated", cachedSnapshot)
                assertEquals(1, cachedSnapshot!!.nodes.size)
            }

            // Re-verify Primary WeChat after returning from launcher (since NON_WECHAT clears ephemeral primary proof)
            resetBridgeToPrimaryWeChat()
            val reverifyNow = System.currentTimeMillis()
            engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowTitle = "微信",
                    windowId = 57,
                    nodeCount = 4,
                    nodes = meNodes("wxid_cs_primary"),
                    nowMs = reverifyNow,
                    visibleWindows = listOf(winMeta),
                )
            )
            assertTrue(engine.verifyPrimaryFromLocalOcr("wxid_cs_primary", windowId = 57, nowMs = reverifyNow).allowed)

            // 3. Primary WeChat activeRoot fallback (API 32 & 36) MUST preserve nodes & cache without reread
            for (api in listOf(32, 36)) {
                scenarioApi = api
                secondRefreshCalls = 0
                clearCalls = 0
                rereadCalls = 0
                cachedSnapshot = null
                scenarioPass1Factory = { ep ->
                    buildSnapshot(ep, listNodes, refreshedCount = 1, zeroChildCount = 0).copy(usedActiveRootFallback = true)
                }
                val fbRpc = runBlocking {
                    dispatcher.handleObserve(
                        org.json.JSONObject()
                            .put("purpose", OBSERVE_PURPOSE_UNREAD_RECONCILE)
                            .put("include_tree", true)
                            .put("include_screenshot", false)
                    )
                }
                assertTrue(fbRpc.getBoolean("ok"))
                assertEquals(0, secondRefreshCalls)
                assertEquals(0, clearCalls)
                assertEquals(0, rereadCalls)
                val rpcFbNodes = fbRpc.getJSONObject("observation").getJSONArray("nodes")
                assertEquals("api=$api activeRoot fallback RPC nodes preserved", 2, rpcFbNodes.length())
                assertNotNull("api=$api activeRoot fallback cache updated", cachedSnapshot)
            }

            // 4. Existing guard blocked (clone / multi-window) MUST NEVER output nodes or update cache
            run {
                scenarioApi = 36
                secondRefreshCalls = 0
                clearCalls = 0
                rereadCalls = 0
                cachedSnapshot = null
                scenarioPass1Factory = { ep ->
                    val blockedDec = GuardDecision(
                        allowed = false,
                        errorCode = "CLONE_WINDOW_FORBIDDEN",
                        source = WeChatWindowSource.CLONE_B,
                    )
                    buildSnapshot(ep, listNodes, refreshedCount = 1, zeroChildCount = 0).copy(
                        guardDecision = blockedDec,
                        osWindowUserMatchPrimary = false,
                    )
                }
                val blockedRpc = runBlocking {
                    dispatcher.handleObserve(
                        org.json.JSONObject()
                            .put("purpose", OBSERVE_PURPOSE_UNREAD_RECONCILE)
                            .put("include_tree", true)
                            .put("include_screenshot", false)
                    )
                }
                assertTrue(blockedRpc.getBoolean("ok"))
                assertEquals(0, clearCalls)
                assertEquals(0, rereadCalls)
                assertEquals(0, blockedRpc.getJSONObject("observation").getJSONArray("nodes").length())
                assertNull(cachedSnapshot)
            }

            // Re-verify Primary WeChat after clone cleared verification
            val reverify2 = System.currentTimeMillis()
            engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowTitle = "微信",
                    windowId = 57,
                    nodeCount = 4,
                    nodes = meNodes("wxid_cs_primary"),
                    nowMs = reverify2,
                    visibleWindows = listOf(winMeta),
                )
            )
            assertTrue(engine.verifyPrimaryFromLocalOcr("wxid_cs_primary", windowId = 57, nowMs = reverify2).allowed)

            // 5. Empty first pass -> second pass risky with nodes & empty stillEmpty -> strictly blocks and returns 0 RPC nodes
            for (api in listOf(36, 32)) {
                scenarioApi = api
                secondRefreshCalls = 0
                clearCalls = 0
                rereadCalls = 0
                cachedSnapshot = null
                scenarioPass1Factory = { ep -> buildSnapshot(ep, emptyList(), refreshedCount = 1, zeroChildCount = 1) }
                scenarioSecondFactory = { ep -> buildSnapshot(ep, listNodes, refreshedCount = 2, zeroChildCount = 0, rootPkg = "qa.other") }
                AgentRuntime.clearLogs()
                val res = runBlocking {
                    dispatcher.handleObserve(
                        org.json.JSONObject()
                            .put("purpose", OBSERVE_PURPOSE_UNREAD_RECONCILE)
                            .put("include_tree", true)
                            .put("include_screenshot", false)
                    )
                }
                assertTrue(res.getBoolean("ok"))
                assertEquals(1, secondRefreshCalls)
                assertEquals(0, clearCalls)
                assertEquals(0, rereadCalls)
                assertEquals(0, res.getJSONObject("observation").getJSONArray("nodes").length())
            }
        } finally {
            scope.cancel()
            AgentRuntime.clearLogs()
            AgentRuntime.resetUnreadReconcileDiag()
            AgentRuntime.updateBindingEpochIdentity("", "", 0, "")
        }
    }
}
