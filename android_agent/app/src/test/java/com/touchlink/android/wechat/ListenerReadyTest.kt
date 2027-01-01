package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ListenerReadyTest {
    private val profile = WeChatManagedProfileState(
        active = true, deviceId = "target", subscriptionId = "sub", bindingVersion = 2,
        cloneSlot = "primary", wechatId = "wx_target_017",
    )
    private fun request() = JSONObject().apply {
        put("deviceId", "target")
        put("subscriptionId", "sub")
        put("deviceRef", "phone")
        put("app", "wechat")
        put("slot", "primary")
        put("instanceRef", "primary")
        put("streamId", "stream")
        put("activationId", "batch")
        put("grantRev", 3)
        put("startSeq", 0)
        put("epoch", 1)
        put("authRev", 2)
        put("challenge", "a".repeat(64))
    }
    private fun me(account: String = profile.wechatId, window: Int = 10): WindowObservationInput {
        fun node(id: Int, text: String, y: Int) = UiNodeSummary(
            id, "TextView", "", text, "", intArrayOf(120, y, 810, y + 40), listOf("clickable"),
        )
        return WindowObservationInput(
            pkg = WECHAT_PACKAGE, activity = ".ui.LauncherUI", windowId = window,
            visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = window, isFocused = true)),
            nodes = listOf(node(1, "客服", 90), node(2, "微信号：$account", 150), node(3, "服务", 420),
                node(4, "收藏", 520), node(5, "设置", 820)),
        )
    }

    @Test fun exactContextAndCursor() {
        for ((key, value) in mapOf(
            "deviceId" to "other", "slot" to "clone", "app" to "other", "epoch" to 0, "authRev" to true,
            "challenge" to "abc", "activationId" to 123, "grantRev" to -1, "streamId" to "", "startSeq" to "0",
            "contact" to "x",
        )) assertNull(key, ListenerReady.parse(request().put(key, value), "target"))
        for (v in listOf(-1, 0.1, 9007199254740992L)) assertNull(ListenerReady.parse(request().put("startSeq", v), "target"))
        val input = request().put("startSeq", 9007199254740991L)
        val cmd = ListenerReady.parse(input, "target")!!
        input.put("activationId", "other")
        val result = cmd.confirm(profile, me(), me())!!
        assertEquals("batch", result.getString("activationId"))
        assertEquals(9007199254740991L, result.getLong("startSeq"))
        assertTrue(result.getBoolean("listening"))
        assertFalse(result.toString().contains(profile.wechatId))
        assertFalse(result.has("subscriptionId") || result.has("deviceId"))
    }

    @Test fun twoCurrentReadingsOfTheSamePrimaryAccount() {
        val request = ListenerReady.parse(request(), "target")!!
        val input = me()
        val window = input.visibleWindows.single()
        for (bad in listOf(
            null, me("wx_other_007"), me(window = 12), input.copy(imeVisible = true),
            input.copy(visibleWindows = listOf(window.copy(windowTitle = "微信分身"))),
            input.copy(visibleWindows = listOf(window, window)), input.copy(pkg = "other"),
            input.copy(nodes = input.nodes.take(2)), input.copy(osWindowUserMatchPrimary = false),
        )) {
            assertNull(request.confirm(profile, input, bad))
            assertNull(request.confirm(profile, bad, input))
        }
        assertNotNull(request.confirm(profile, input, me()))
    }

    @Test fun listenerMustBeCurrentAndReconciled() {
        val cmd = ListenerReady.parse(request(), "target")!!
        for (invalid in listOf(
            profile.copy(active = false), profile.copy(deviceId = "other"), profile.copy(subscriptionId = "other"),
            profile.copy(cloneSlot = "clone"), profile.copy(bindingVersion = 3), profile.copy(needsUnreadReconcile = true),
        )) {
            assertFalse(cmd.eligible(invalid, 10, 1, 1))
            assertNull(cmd.confirm(invalid, me(), me()))
        }
        assertFalse(cmd.eligible(profile, 120002, 120002, 1))
        assertFalse(cmd.eligible(profile, 60002, 1, 60002))
        assertFalse(cmd.eligible(profile, 10, 12, 1))
        assertFalse(cmd.eligible(profile, 10, 1, 0))
        assertTrue(cmd.eligible(profile, 10, 1, 1))
    }

    companion object {
        /** Test peer reads one real server command. No physical device or app. */
        @JvmStatic fun main(args: Array<String>) {
            val input = JSONObject(readln())
            val fixture = ListenerReadyTest()
            val profile = fixture.profile.copy(
                subscriptionId = input.getString("subscriptionId"), bindingVersion = 1,
            )
            val command = requireNotNull(ListenerReady.parse(input, profile.deviceId))
            require(command.eligible(profile, 10, 1, 1))
            println(requireNotNull(command.confirm(profile, fixture.me(), fixture.me())))
        }
    }
}
