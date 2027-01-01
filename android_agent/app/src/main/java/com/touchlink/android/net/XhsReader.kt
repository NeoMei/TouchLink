package com.touchlink.android.net

import android.content.Context
import android.os.Process
import android.os.UserManager
import org.json.JSONObject

/** Read-only private inbox. Never expose a feed item, follower, comment or public profile. */
interface XhsSource {
    fun current(afterSeq: Long?, operationId: String?): XhsInbox?
}

data class XhsInbox(
    val uid: Int, val account: String, val generation: String, val consented: Boolean,
    val listening: Boolean, val latestSeq: Long, val message: XhsMessage?,
    val currentPeer: String? = null, val receipt: XhsReceipt? = null,
)

data class XhsMessage(
    val seq: Long, val origin: String, val peer: String, val text: String,
    val direct: Boolean, val own: Boolean, val live: Boolean,
)

data class XhsReceipt(val operationId: String, val peer: String, val original: String, val deliveredId: String)

internal class XhsReader(private val context: Context) :
    PassiveReader("xiaohongshu.privateObservation", "passive_xhs_private_v1") {
    private val source by lazy { platformSource(XhsSource::class.java) }
    override fun available() = source != null

    override fun read(params: JSONObject): JSONObject? {
        require(Process.myUid() / 100000 == 0 && context.getSystemService(UserManager::class.java).isUserUnlocked)
        val info = context.packageManager.getApplicationInfo("com.xingin.xhs", 0)
        require(info.enabled && info.packageName == "com.xingin.xhs")
        val inbox = source?.current(if (params.has("afterSeq")) params.sequence("afterSeq") else null,
            if (params.has("operationId")) params.requiredString("operationId") else null) ?: return null
        return evidence(params, info.uid, inbox)
    }

    companion object {
        fun evidence(p: JSONObject, uid: Int, s: XhsInbox): JSONObject {
            require(p.requiredString("app") == "xiaohongshu" && p.requiredString("scope") == "private")
            require(uid in 1..99999 && s.uid == uid && s.consented && s.listening)
            require(s.account.isNotBlank() && s.generation.isNotBlank())
            val challenge = p.requiredString("challenge")
            val account = digest("xhs:account:" + s.account)
            val login = digest(account + ":login:" + s.generation)
            val result = JSONObject().put("challenge", challenge).put("loginRef", login)
                .put("observedDigest", digest("xhs:" + challenge + ":" + account))
                .put("latestSeq", s.latestSeq).put("listening", true)
            val action = p.requiredString("action")
            if (action == "authorize") return result.put("accountDigest", account)
            require(p.requiredString("loginRef") == login)
            val stream = p.requiredString("streamId")
            fun target(peer: String): String {
                require(peer.isNotBlank() && peer != s.account)
                return digest(stream + ":peer:" + peer)
            }
            if (action == "pull") {
                val after = p.sequence("afterSeq")
                if (after == s.latestSeq) return result
                val m = requireNotNull(s.message)
                require(m.direct && m.seq == after + 1 && m.seq <= s.latestSeq && m.origin.isNotBlank())
                require(m.text.isNotBlank() && m.text.length <= 4096)
                return result.put("event", JSONObject().put("seq", m.seq)
                    .put("originDigest", digest(stream + ":origin:" + m.origin))
                    .put("targetRef", target(m.peer)).put("text", m.text)
                    .put("own", m.own).put("live", m.live).put("direct", true))
            }
            if (action == "control") {
                val ref = target(requireNotNull(s.currentPeer))
                require(p.requiredString("targetRef") == ref)
                return result.put("targetRef", ref)
            }
            require(action == "receipt")
            val receipt = requireNotNull(s.receipt)
            require(s.currentPeer == receipt.peer && receipt.operationId == p.requiredString("operationId"))
            require(receipt.deliveredId.isNotBlank() && receipt.original.isNotBlank())
            val ref = target(receipt.peer)
            val original = digest(stream + ":origin:" + receipt.original)
            require(p.requiredString("targetRef") == ref && p.requiredString("originDigest") == original)
            return result.put("targetRef", ref).put("originDigest", original)
                .put("operationId", receipt.operationId)
                .put("receiptDigest", digest(stream + ":receipt:" + receipt.deliveredId))
        }
    }
}
