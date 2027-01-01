package com.touchlink.android.net

import android.content.Context
import android.os.Process
import android.os.UserManager
import com.touchlink.android.wechat.WeChatNotificationListenerService
import org.json.JSONObject

/** Compiled-in WeChat integration. Sources must be structured records, never notification text. */
interface GroupSource {
    fun current(streamId: String, groupRef: String?, afterSeq: Long?): GroupSnapshot?
}

data class GroupSnapshot(
    val uid: Int, val account: String, val loginGeneration: String, val room: String,
    val membershipGeneration: String, val participants: Set<String>, val ownerMember: String,
    val optedIn: Boolean, val listening: Boolean, val canSpeak: Boolean,
    val latestSeq: Long, val event: RoomMessage?,
)

data class RoomMessage(
    val room: String, val seq: Long, val sender: String, val origin: String, val text: String,
    val mentionedMemberIds: Set<String>, val live: Boolean,
)

internal class GroupReader(private val context: Context) :
    PassiveReader("wechat.groupObservation", "passive_wechat_group_v1") {
    private val source by lazy { platformSource(GroupSource::class.java) }
    override fun available() = source != null

    override fun read(params: JSONObject): JSONObject? {
        require(WeChatNotificationListenerService.connected.value)
        require(Process.myUid() / 100000 == 0 && context.getSystemService(UserManager::class.java).isUserUnlocked)
        val uid = context.packageManager.getApplicationInfo("com.tencent.mm", 0).uid
        val snapshot = source?.current(params.requiredString("streamId"),
            if (params.has("groupRef")) params.requiredString("groupRef") else null,
            if (params.has("afterSeq")) params.sequence("afterSeq") else null) ?: return null
        return evidence(params, uid, snapshot)
    }

    companion object {
        fun evidence(p: JSONObject, uid: Int, s: GroupSnapshot): JSONObject {
            require(p.requiredString("slot") == "primary" && p.requiredString("app") == "wechat")
            require(uid in 1..99999 && s.uid == uid && s.optedIn && s.listening)
            require(s.room.endsWith("@chatroom") && s.room.length > 9 && s.account.isNotBlank())
            require(s.ownerMember.isNotBlank() && s.ownerMember in s.participants &&
                s.loginGeneration.isNotBlank() && s.membershipGeneration.isNotBlank())
            val challenge = p.requiredString("challenge")
            val stream = p.requiredString("streamId")
            val ref = digest(stream + ":room:" + s.room)
            val membership = digest(ref + ":membership:" + s.membershipGeneration)
            val result = JSONObject().put("challenge", challenge)
                .put("observedDigest", digest("group:" + challenge + ":" + s.account))
                .put("loginRef", digest(stream + ":login:" + s.loginGeneration))
                .put("groupRef", ref).put("membershipRef", membership)
                .put("active", true).put("canSpeak", s.canSpeak).put("latestSeq", s.latestSeq)
            if (p.requiredString("action") == "open") return result
            require(p.requiredString("action") == "pull" && p.requiredString("groupRef") == ref)
            require(p.requiredString("membershipRef") == membership &&
                p.requiredString("loginRef") == result.getString("loginRef"))
            val after = p.sequence("afterSeq")
            if (after == s.latestSeq) return result
            val e = requireNotNull(s.event)
            require(e.room == s.room && e.seq == after + 1 && e.seq <= s.latestSeq && e.origin.isNotBlank())
            require(e.sender.isNotBlank() && e.text.isNotBlank() && e.text.length <= 4096)
            val active = e.sender in s.participants
            val item = JSONObject().put("seq", e.seq).put("own", e.sender == s.ownerMember)
                .put("speakerRef", digest(ref + ":member:" + e.sender))
                .put("originDigest", digest(ref + ":origin:" + e.origin))
                .put("live", e.live).put("member", active)
                .put("mentioned", active && s.ownerMember in e.mentionedMemberIds)
            if (active) item.put("text", e.text)
            return result.put("event", item)
        }
    }
}
