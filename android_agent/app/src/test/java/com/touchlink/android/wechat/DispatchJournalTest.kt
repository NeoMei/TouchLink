package com.touchlink.android.wechat

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DispatchJournalTest {
    companion object {
        private fun live(p: JSONObject) = VerifiedContactSession(
            verificationId = "fixture", role = ContactVerificationRole.CUSTOMER, stableContactId = "wxid_dispatch_customer",
            displayTitle = "fixture", primaryWechatId = "wxid_dispatch_main",
            serverVerificationId = p.getJSONObject("dispatch").getString("contact"),
            subscriptionId = p.getString("expected_subscription_id"), bindingVersion = p.getInt("expected_binding_version"),
        )

        private fun displayed() = JSONObject().put("ok", true).put("input_ok", true)
            .put("pre_tap_target_verified", true).put("pre_tap_text_verified", true)
            .put("tap_send_ok", true).put("post_send_ui_verdict", "ui_displayed").put("post_send_ui_visible", true)

        /** Cross-runtime fixture. Each frame starts a new JVM with the same journal. No Android UI or network. */
        @JvmStatic fun main(args: Array<String>) {
            val journal = DispatchJournal(File(args.single()))
            val frame = JSONObject(readln())
            val p = frame.getJSONObject("params")
            val method = frame.getString("method")
            val result = runBlocking {
                journal.handle(method, p, true, { DispatchJournal.current(p, live(p)) }) {
                    val out = JSONObject().put("ok", true).put("transfer", p.optString("transfer"))
                    when {
                        method == DispatchJournal.TEXT -> displayed()
                        method != DispatchJournal.ATTACHMENT -> error("lookup called driver")
                        p.getString("phase") == "chunk" -> out.put("offset", p.getInt("offset") +
                            java.util.Base64.getDecoder().decode(p.getString("data")).size)
                        p.getString("phase") == "prepare" ->
                            out.put("ticket", "1".repeat(32)).put("sha256", p.getJSONObject("dispatch").getString("sha256"))
                        p.getString("phase") == "commit" -> out.put("tap_send_ok", true)
                            .put("new_outgoing_card", true).put("post_send_ui_verdict", "ui_displayed")
                            .put("binding_version", p.getInt("expected_binding_version"))
                            .put("stable_contact_id", p.getString("expected_stable_contact_id"))
                            .put("sha256", p.getJSONObject("dispatch").getString("sha256"))
                        else -> error("unexpected phase")
                    }
                }
            }
            println(result)
        }
    }

    private fun params() = JSONObject().put("target_text", "private test")
        .put("require_verified_stable_contact", true).put("expected_stable_contact_id", "wxid_dispatch_customer")
        .put("expected_subscription_id", "sub").put("expected_binding_version", 2)
        .put("dispatch", JSONObject().put("key", "a".repeat(64)).put("context", "b".repeat(64))
            .put("snapshotDigest", DispatchJournal.sha("private test")).put("expiresMs", System.currentTimeMillis() + 60000)
            .put("contact", "contact").put("loginDigest", DispatchJournal.sha("wxid_dispatch_main")))

    @Test fun requiresLiveIdentity() {
        val p = params()
        val v = live(p)
        assertTrue(DispatchJournal.current(p, v))
        listOf(v.copy(role = ContactVerificationRole.MANAGER), v.copy(cloneSlot = "clone"),
            v.copy(primaryWechatId = "other"), v.copy(androidUserId = 9), v.copy(bindingVersion = 1),
            v.copy(subscriptionId = "other"), v.copy(stableContactId = "other"), v.copy(serverVerificationId = "other"),
            v.copy(serverExpiresAtMs = 2), v.copy(expiresAtMs = 1)).forEach {
            assertFalse(DispatchJournal.current(p, it))
        }
        p.getJSONObject("dispatch").put("expiresMs", 1)
        assertFalse(DispatchJournal.current(p, v))
    }

    @Test fun raceAndReopen() = runBlocking {
        val dir = Files.createTempDirectory("dispatch").toFile()
        try {
            val p = params()
            val d = p.getJSONObject("dispatch")
            val count = AtomicInteger()
            val j = DispatchJournal(dir)
            j.handle(DispatchJournal.TEXT, p, false, { true }) { error("disabled") }
            assertFalse(j.lookup(d).has("kind"))
            (1..8).map {
                async(Dispatchers.IO) {
                    DispatchJournal(dir).handle(DispatchJournal.TEXT, p, true, { true }) {
                        count.incrementAndGet()
                        displayed()
                    }
                }
            }.awaitAll()
            assertEquals(1, count.get())
            val receipt = DispatchJournal(dir).lookup(d)
            assertEquals("observed", receipt.getString("kind"))
            val replay = j.handle(DispatchJournal.TEXT, p, true, { true }) { error("twice") }
            assertEquals(receipt.getString("nativeRef"), replay.getJSONObject("receipt").getString("nativeRef"))
            assertFalse(j.lookup(d.put("context", "c".repeat(64))).has("kind"))
            val text = dir.listFiles()!!.single().readText()
            assertFalse("private" in text || "wxid" in text || "contact" in text)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun crashAndTransportRemainUnknown() = runBlocking {
        for (crash in listOf(true, false)) {
            val dir = Files.createTempDirectory("dispatch").toFile()
            try {
                val p = params()
                runCatching {
                    DispatchJournal(dir).handle(DispatchJournal.TEXT, p, true, { true }) {
                        if (crash) error("simulated process death")
                        displayed().put("post_send_ui_visible", false)
                    }
                }
                val again = DispatchJournal(dir).handle(DispatchJournal.TEXT, p, true, { true }) { error("retried") }
                assertEquals("unknown", again.getJSONObject("receipt").getString("kind"))
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test fun mismatchNeverDrives() = runBlocking {
        val dir = Files.createTempDirectory("dispatch").toFile()
        try {
            val p = params().put("target_text", "changed")
            val out = DispatchJournal(dir).handle(DispatchJournal.TEXT, p, true, { true }) { error("changed") }
            assertEquals("not_executed", out.getJSONObject("receipt").getString("kind"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
