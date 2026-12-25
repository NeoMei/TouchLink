package com.touchlink.android.wechat

import com.touchlink.android.a11y.AgentAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ImeOverlayForegroundGuardTest {
    private val wechatWin = VisibleWindowMeta(
        pkg = WECHAT_PACKAGE,
        windowTitle = "酷客",
        windowId = 5800,
        isDialog = false,
        isFocused = true,
        isActive = true,
        osWindowUserMatchPrimary = true,
        rootReadable = true,
    )

    @Test
    fun wetypeImeEventOnSinglePrimaryWeChatWindow_mapsToHostWindow() {
        val host = AgentAccessibilityService.resolvePrimaryWeChatWindowForImeEvent(
            imeEventPkg = "com.tencent.wetype",
            activeImePkgs = setOf("com.tencent.wetype"),
            visibleMetas = listOf(wechatWin),
        )
        assertNotNull(host)
        assertEquals(WECHAT_PACKAGE, host!!.pkg)
        assertEquals(5800, host.windowId)
    }

    @Test
    fun thirdPartyAppSwitch_isNotTreatedAsImeOverlay() {
        // App package not in activeImePkgs -> must NOT map to WeChat
        val host = AgentAccessibilityService.resolvePrimaryWeChatWindowForImeEvent(
            imeEventPkg = "com.alibaba.android.rimet",
            activeImePkgs = setOf("com.tencent.wetype"),
            visibleMetas = listOf(wechatWin),
        )
        assertNull(host)
    }

    @Test
    fun imeEventWithMultiWindowsOrCloneMarker_isBlockedFromMapping() {
        val multi = listOf(
            wechatWin,
            VisibleWindowMeta(pkg = "com.tencent.wetype", windowId = 6001, isDialog = false),
        )
        assertNull(
            AgentAccessibilityService.resolvePrimaryWeChatWindowForImeEvent(
                imeEventPkg = "com.tencent.wetype",
                activeImePkgs = setOf("com.tencent.wetype"),
                visibleMetas = multi,
            )
        )

        val cloneWin = wechatWin.copy(osWindowUserMatchPrimary = false, windowTitle = "微信分身")
        assertNull(
            AgentAccessibilityService.resolvePrimaryWeChatWindowForImeEvent(
                imeEventPkg = "com.tencent.wetype",
                activeImePkgs = setOf("com.tencent.wetype"),
                visibleMetas = listOf(cloneWin),
            )
        )

        // Even if IME itself is a clone package, osWindowUserMatchPrimary guard holds via WeChat window
        assertNull(
            AgentAccessibilityService.resolvePrimaryWeChatWindowForImeEvent(
                imeEventPkg = WECHAT_PACKAGE,
                activeImePkgs = setOf("com.tencent.wetype"),
                visibleMetas = listOf(wechatWin),
            )
        )
    }
}
