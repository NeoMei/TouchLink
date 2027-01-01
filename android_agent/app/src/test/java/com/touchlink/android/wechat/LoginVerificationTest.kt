package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.capture.ScreenCaptureManager
import com.touchlink.android.exec.A11yExecutor
import com.touchlink.android.exec.BatchRunner
import com.touchlink.android.exec.Esp32Executor
import com.touchlink.android.exec.HybridActionRouter
import com.touchlink.android.exec.IntentExecutor
import com.touchlink.android.exec.ObservationCollector
import com.touchlink.android.net.RpcDispatcher
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest
import java.time.Instant

class LoginVerificationTest {
    // Pipe actual server frames through the production parser, Me-tab detector and encoder.
    // This test-only peer substitutes synthetic accessibility nodes for a physical device.
    companion object {
        @JvmStatic fun main(args: Array<String>) {
            val fixture = LoginVerificationTest()
            val params = JSONObject(readln())
            val check = requireNotNull(LoginVerification.parse(params, "target", System.currentTimeMillis(), 0, allowOwner = true))
            val observed = requireNotNull(check.read(fixture.me(), check.challenge).digest)
            println(check.event("acknowledged"))
            println(check.event("returning"))
            println(check.event("confirmed", digest = observed))
            do {
                val fresh = JSONObject(readlnOrNull() ?: break)
                require(check.matches(fresh))
                val proof = requireNotNull(check.read(fixture.me(), fresh.getString("challenge")).digest)
                println(JSONObject().put("verificationId", check.id).put("observedDigest", proof))
            } while (check.ownerContext != null)
        }
    }

    private val wall = 1_800_000_000_000L
    private val account = "wx_target_017"
    private val challenge = "a".repeat(64)
    private fun hash(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun command() = JSONObject().apply {
        put("kind", "verify")
        put("deviceId", "phone1")
        put("deviceRef", "ref1")
        put("app", "wechat")
        put("slot", "primary")
        put("instanceRef", "instance1")
        put("verificationId", "verify1")
        put("candidateId", "candidate1")
        put("inventoryRev", 4)
        put("epoch", 4)
        put("authRev", 3)
        put("challenge", challenge)
        put("expectedDigest", hash("match:$challenge:$account"))
        put("maskedIdentity", "w***17")
        put("expiresAt", Instant.ofEpochMilli(wall + 120_000).toString())
    }

    private fun parse(params: JSONObject) = LoginVerification.parse(params, "phone1", wall, 1_000)
    private fun node(id: Int, text: String, y: Int) = UiNodeSummary(
        id, "TextView", "", text, "", intArrayOf(120, y, 810, y + 40), listOf("clickable"),
    )

    private fun me(id: String = account, window: Int = 10) = WindowObservationInput(
        pkg = WECHAT_PACKAGE, activity = ".ui.LauncherUI", windowId = window,
        visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = window, isFocused = true)),
        nodes = listOf(
            node(1, "客服", 90), node(2, "微信号：$id", 150),
            node(3, "服务", 420), node(4, "收藏", 520), node(5, "设置", 820),
        ),
    )

    @Test fun independentOwnerPurposeRequiresOptInAndPinsTheExactRequest() {
        val context = "c".repeat(64)
        val params = command().put("kind", "verifyOwner").put("ownerContext", context)
            .put("verificationId", "own_" + "1".repeat(32))
        assertNull(parse(params))
        val owner = LoginVerification.parse(params, "phone1", wall, 0, allowOwner = true)!!
        assertEquals(context, owner.ownerContext)
        assertFalse(owner.matches(JSONObject(params.toString()).put("ownerContext", "f".repeat(64))))
        assertNull(LoginVerification.parse(JSONObject(params.toString()).put("kind", "verify"), "phone1", wall, 0, true))
        val proof = owner.read(me(), challenge).digest
        assertEquals(hash("owner-proof:$context:$challenge:$account"), proof)
        assertFalse(owner.event("acknowledged").getJSONObject("params").has("ownerConsent"))
        owner.event("returning")
        val confirmed = owner.event("confirmed", digest = proof).getJSONObject("params")
        assertTrue(confirmed.getBoolean("ownerConsent"))
        assertEquals(context, confirmed.getString("ownerContext"))
    }

    @Test fun bindsDeviceAppSlotVersionsAndDeadline() {
        val check = parse(command())!!
        assertTrue(check.matches(command().put("kind", "cancel")))
        for ((key, value) in mapOf("deviceId" to "phone2", "slot" to "clone", "app" to "xiaohongshu", "epoch" to 0)) {
            val bad = command().put(key, value)
            assertNull(parse(bad))
            assertFalse(check.matches(bad))
        }
        for (key in listOf("verificationId", "candidateId", "deviceRef", "inventoryRev", "instanceRef", "authRev")) {
            assertFalse(check.matches(command().put(key, "other")))
        }
        assertNull(parse(command().put("expiresAt", Instant.ofEpochMilli(wall).toString())))
        assertFalse(check.expired(wall + 119_999, 120_999))
        assertTrue(check.expired(wall - 60_000, 121_000))
        assertTrue(check.expired(wall + 120_000, 1_001))
    }

    @Test fun requiresCurrentMeTabAndUniqueIdentity() {
        val check = parse(command())!!
        val input = me()
        val meta = input.visibleWindows.single()
        for (bad in listOf(
            null, me("wx_changed_017"), input.copy(pkg = "other"), input.copy(imeVisible = true),
            input.copy(visibleWindows = listOf(meta, meta)), input.copy(activity = "com.tencent.mm.LoginUI"),
            input.copy(visibleWindows = listOf(meta.copy(windowTitle = "微信分身"))),
            input.copy(visibleWindows = listOf(meta.copy(osWindowUserMatchPrimary = false))),
            input.copy(visibleWindows = listOf(meta.copy(isFocused = false))),
            input.copy(nodes = input.nodes + node(9, "微信号：wx_changed_017", 215)),
            input.copy(nodes = input.nodes.take(2)), input.copy(nodes = input.nodes.drop(2)),
        )) {
            assertNull(check.read(bad, challenge).digest)
        }
        assertEquals(hash("proof:$challenge:$account"), check.read(input, challenge).digest)
        assertEquals("IDENTITY_CHANGED", check.read(me(window = 11), challenge).error)
        assertEquals("IDENTITY_CHANGED", check.read(me("wx_changed_017"), challenge).error)
    }

    @Test fun confirmedPromptBlocksPatrolAndRemoteActionsUntilOwnerCloses() = runBlocking {
        val app = android.app.Application()
        val capture = ScreenCaptureManager(app)
        val router = HybridActionRouter(IntentExecutor(app), A11yExecutor(), Esp32Executor(app))
        val observer = ObservationCollector(app, capture, null)
        val dispatcher = RpcDispatcher(app, this, router, BatchRunner(router, observer), observer, capture) { _, _, _ -> }
        val ticket = parse(command())!!
        assertTrue(dispatcher.reserveLoginPrompt(ticket))
        ticket.event("acknowledged")
        ticket.event("returning")
        ticket.event("confirmed", digest = ticket.read(me(), challenge).digest)
        dispatcher.releaseLoginPrompt(Any())
        assertTrue(dispatcher.isBusyOrRecentlyActive(5_500))
        assertFalse(dispatcher.reserveLoginPrompt(Any()))
        for (method in listOf("action.exec", "observe.snapshot", "env.reset", "wechat.preparePrivateChat")) {
            var response: JSONObject? = null
            dispatcher.dispatchAsync("rpc", method, JSONObject()) { response = it }
            assertEquals(-32012, response!!.getJSONObject("error").getInt("code"))
        }
        dispatcher.releaseLoginPrompt(ticket)
        assertFalse(dispatcher.isBusy())
    }

    @Test fun freshNonceAndOrderedEvidenceNeverSerializeAccount() {
        val check = parse(command())!!
        assertThrows(IllegalStateException::class.java) { check.event("confirmed", digest = "b".repeat(64)) }
        val digest = check.read(me(), challenge).digest!!
        val fresh = "c".repeat(64)
        assertNotEquals(digest, check.read(me(), fresh).digest)
        val events = listOf(
            check.event("acknowledged"), check.event("returning"), check.event("confirmed", digest = digest),
            check.event("invalidated", "IDENTITY_CHANGED"),
        )
        events.forEachIndexed { index, frame ->
            assertEquals("wechat.loginVerificationEvent", frame.getString("method"))
            val params = frame.getJSONObject("params")
            assertEquals(index + 1, params.getInt("seq"))
            assertEquals("verify1", params.getString("verificationId"))
            assertFalse(frame.toString().contains(account))
            assertFalse(params.has("expectedDigest"))
            assertFalse(params.has("challenge"))
        }
        assertThrows(IllegalStateException::class.java) { check.event("confirmed", digest = digest) }
    }
}
