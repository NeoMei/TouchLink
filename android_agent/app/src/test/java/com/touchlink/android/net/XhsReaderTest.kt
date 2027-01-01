package com.touchlink.android.net

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class XhsReaderTest {
    companion object {
        private val item = XhsMessage(1, "origin1", "p1", "synthetic", true, false, true)
        private val inbox = XhsInbox(10032, "xhs_test_1", "login_1", true, true, 1, item, "p1",
            XhsReceipt("reply_1", "p1", "origin1", "delivered"))
        @JvmStatic fun main(args: Array<String>) {
            val p = JSONObject(readLine()!!)
            val s = when {
                p.getString("action") == "authorize" -> inbox.copy(latestSeq = 0)
                p.optInt("afterSeq", -1) == 1 -> inbox.copy(latestSeq = 2, message = item.copy(
                    seq = 2, origin = "origin2", peer = "p2"))
                else -> inbox
            }
            println(XhsReader.evidence(p, inbox.uid, s))
        }
    }

    @Test fun rejectsCommentsReloginAndWrongPeerReceipts() {
        val p = JSONObject("""{"action":"authorize","app":"xiaohongshu","scope":"private","challenge":"n"}""")
        fun read(s: XhsInbox) = XhsReader.evidence(p, inbox.uid, s)
        val auth = read(inbox)
        p.put("loginRef", auth.getString("loginRef")).put("streamId", "s").put("action", "pull").put("afterSeq", 0)
        val event = read(inbox).getJSONObject("event")
        for (s in listOf(inbox.copy(consented = false), inbox.copy(listening = false),
            inbox.copy(generation = "login_2"), inbox.copy(account = "other"), inbox.copy(uid = 1010032),
            inbox.copy(message = item.copy(direct = false)), inbox.copy(message = item.copy(seq = 7)))) {
            assertTrue(runCatching { read(s) }.isFailure)
        }
        p.put("action", "receipt").put("operationId", "reply_1")
            .put("targetRef", event.getString("targetRef")).put("originDigest", event.getString("originDigest"))
        assertTrue(read(inbox).has("receiptDigest"))
        assertTrue(runCatching { read(inbox.copy(currentPeer = "p2")) }.isFailure)
        p.put("originDigest", "other")
        assertTrue(runCatching { read(inbox) }.isFailure)
    }
}
