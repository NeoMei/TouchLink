package com.touchlink.android.net

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CloneReaderTest {
    companion object {
        private val app = CloneInstallation(10, 1010001, 45)
        private val window = CloneWindow(app.uid, app.serial, 33, "wx_target_017",
            "login-1", true, true, false, "private-1")

        @JvmStatic fun main(args: Array<String>) {
            val p = JSONObject(readLine()!!)
            val receipt = CloneReceipt("op1", "private-1", "text", "platform-id")
            println(CloneReader.evidence(p, app, window.copy(receipt = receipt,
                latestSeq = if (p.has("afterSeq")) 1 else 0,
                inbound = CloneInbound(1, "m1", "private-1", "synthetic", false))))
        }
    }

    @Test fun failsClosedBeforeTargetResolution() {
        val p = JSONObject("""{"systemUser":10,"slot":"clone","app":"wechat","action":"verify","challenge":"n"}""")
        val proof = CloneReader.evidence(p, app, window)
        assertFalse(proof.has("targetRef"))
        assertFalse(proof.toString().contains(window.account))
        for (wrong in listOf(window.copy(uid = 10001), window.copy(serial = 46),
            window.copy(windowId = 0), window.copy(listening = false), window.copy(loginGeneration = ""))) {
            assertTrue(runCatching { CloneReader.evidence(p, app, wrong) }.isFailure)
        }
        p.put("action", "inspect").put("streamId", "s").put("loginRef", proof.getString("loginRef"))
        val target = CloneReader.evidence(p, app, window).getString("targetRef")
        p.put("targetRef", target).put("kind", "text").put("action", "preflight")
        assertTrue(CloneReader.evidence(p, app, window).getBoolean("text"))
        for (wrong in listOf(window.copy(privateContact = "private-2"), window.copy(privateContact = null),
            window.copy(loginGeneration = "back-to-first-account"))) {
            assertTrue(runCatching { CloneReader.evidence(p, app, wrong) }.isFailure)
        }
        p.put("kind", "attachment")
        assertTrue(runCatching { CloneReader.evidence(p, app, window) }.isFailure)
        p.put("action", "receipt").put("operationId", "op1")
        assertTrue(runCatching { CloneReader.evidence(p, app, window.copy(
            receipt = CloneReceipt("op1", "private-2", "attachment", "p"))) }.isFailure)
    }
}
