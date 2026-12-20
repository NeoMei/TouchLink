package com.touchlink.android.exec

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.wechat.ContactVerificationRole
import com.touchlink.android.wechat.WECHAT_PACKAGE
import com.touchlink.android.wechat.WeChatGuardEngine
import com.touchlink.android.wechat.WeChatIsolationConfig
import com.touchlink.android.wechat.WeChatWindowSource
import com.touchlink.android.wechat.WindowObservationInput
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
}
