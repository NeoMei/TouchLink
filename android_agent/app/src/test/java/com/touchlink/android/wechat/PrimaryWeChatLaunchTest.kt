package com.touchlink.android.wechat

import android.view.accessibility.AccessibilityEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrimaryWeChatLaunchTest {
    private val pair = PrimaryWeChatLaunch.Choice(42, "选择打开的应用", listOf("微信", "另一账号"))

    @Test fun clicksAndEditsInterruptEvenWithoutTouchExploration() {
        assertTrue(PrimaryWeChatLaunch.interruptsSelection(AccessibilityEvent.TYPE_VIEW_CLICKED))
        assertTrue(PrimaryWeChatLaunch.interruptsSelection(AccessibilityEvent.TYPE_VIEW_LONG_CLICKED))
        assertTrue(PrimaryWeChatLaunch.interruptsSelection(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED))
        assertTrue(PrimaryWeChatLaunch.interruptsSelection(AccessibilityEvent.TYPE_TOUCH_INTERACTION_START))
        assertFalse(PrimaryWeChatLaunch.interruptsSelection(AccessibilityEvent.TYPE_WINDOWS_CHANGED))
    }

    @Test fun onlyAFreshSystemDialogWithTwoIdenticalObservationsMayBeSelected() {
        assertTrue(PrimaryWeChatLaunch.maySelect(pair, pair, 8, 500, true))
        assertFalse(PrimaryWeChatLaunch.maySelect(null, pair, 8, 500, true))
        assertFalse(PrimaryWeChatLaunch.maySelect(pair, pair, 8, 500, false))
        assertFalse(PrimaryWeChatLaunch.maySelect(pair.copy(window = 3), pair, 8, 500, true))
        assertFalse(PrimaryWeChatLaunch.maySelect(pair, pair, 42, 500, true))
        assertFalse(PrimaryWeChatLaunch.maySelect(pair, pair, -1, 500, true))
        assertFalse(PrimaryWeChatLaunch.maySelect(pair, pair, 8, 3001, true))
        assertFalse(PrimaryWeChatLaunch.maySelect(pair, pair, 8, -1, true))
    }

    @Test fun neverGuessFromPositionAloneOrAcceptAReversedDuplicateOrPartialDialog() {
        for (labels in listOf(
                emptyList(), listOf("微信"), listOf("微信", ""), listOf("微信", " 微信 "),
                listOf("微信", "WeChat"), listOf("微信", "2", "3"), listOf("分身", "微信"),
                listOf("微信分身", "2"), listOf("其他应用", "2"),
            )
        ) assertFalse(pair.copy(labels = labels).isPrimaryPair())
        assertFalse(pair.copy(title = "选择默认打开的应用").isPrimaryPair())
        assertFalse(pair.copy(window = -1).isPrimaryPair())
        assertFalse(PrimaryWeChatLaunch.maySelect(pair.copy(labels = listOf("微信","更名")), pair, 8, 550, true))
    }

    @Test fun selectsTopmostFocusedChooserOverBackgroundLauncherDuringLaunch() {
        val launcher = PrimaryWeChatLaunch.WindowEntry(id = 8, layer = 1, isActive = false, isFocused = false)
        val chooser = PrimaryWeChatLaunch.WindowEntry(id = 42, layer = 2, isActive = true, isFocused = true)
        assertEquals(8, PrimaryWeChatLaunch.selectForegroundWindowId(listOf(launcher.copy(isActive = true, isFocused = true)), requireSingle = true))
        assertEquals(null, PrimaryWeChatLaunch.selectForegroundWindowId(listOf(launcher, chooser), requireSingle = true))
        assertEquals(42, PrimaryWeChatLaunch.selectForegroundWindowId(listOf(launcher, chooser), requireSingle = false))
        assertEquals(null, PrimaryWeChatLaunch.selectForegroundWindowId(listOf(launcher.copy(isFocused = true), chooser), requireSingle = false))
    }
}
