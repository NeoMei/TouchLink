package com.touchlink.android.exec

import com.touchlink.android.a11y.ScreenshotCaptureResult
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.a11y.UiTreeSnapshot
import com.touchlink.android.overlay.CaptureOverlayGate
import com.touchlink.android.wechat.ContactVerificationRole
import com.touchlink.android.wechat.GuardDecision
import com.touchlink.android.wechat.VisibleWindowMeta
import com.touchlink.android.wechat.WECHAT_PACKAGE
import com.touchlink.android.wechat.WeChatGuardEngine
import com.touchlink.android.wechat.WeChatIsolationConfig
import com.touchlink.android.wechat.WeChatWindowSource
import com.touchlink.android.wechat.WindowObservationInput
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

        override fun hasA11y(): Boolean = true
        override fun isDeviceUnlocked(): Boolean = unlocked
        override fun currentPackage(): String = pkg
        override fun currentActivity(): String = activity
        override fun currentActiveWindowId(): Int = windowId

        override fun captureUiTree(maxNodes: Int, maskPasswords: Boolean, updateCache: Boolean): UiTreeSnapshot? {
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
}
