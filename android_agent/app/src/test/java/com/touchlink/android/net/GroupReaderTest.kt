package com.touchlink.android.net

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GroupReaderTest {
    companion object {
        private const val room = "123@chatroom"
        private val message = RoomMessage(room, 1, "a", "origin1", "@我 synthetic", emptySet(), true)
        private val group = GroupSnapshot(10091, "wx_target_017", "login1", room, "join1",
            setOf("a", "b", "owner"), "owner", true, true, true, 1, message)

        @JvmStatic fun main(args: Array<String>) {
            val p = JSONObject(readLine()!!)
            val after = p.optInt("afterSeq", -1)
            val data = if (after < 0) group.copy(latestSeq = 0)
                else if (after == 0) group
                else group.copy(latestSeq = 2, event = message.copy(seq = 2, origin = "origin2",
                    sender = "b", mentionedMemberIds = setOf("owner")))
            println(GroupReader.evidence(p, group.uid, data))
        }
    }

    @Test fun onlyStructuredMentionsAndMembership() {
        val p = JSONObject("""{"action":"open","challenge":"n","streamId":"s","slot":"primary","app":"wechat"}""")
        fun read(s: GroupSnapshot) = GroupReader.evidence(p, group.uid, s)
        val open = read(group)
        for (k in listOf("membershipRef", "loginRef")) p.put(k, open.getString(k))
        p.put("groupRef", open.getString("groupRef")).put("action", "pull").put("afterSeq", 0)
        val text = read(group).getJSONObject("event")
        assertFalse(text.getBoolean("mentioned"))
        val actual = read(group.copy(event = message.copy(mentionedMemberIds = setOf("owner"), text = "new name")))
            .getJSONObject("event")
        assertTrue(actual.getBoolean("mentioned"))
        assertEquals(text.getString("speakerRef"), actual.getString("speakerRef"))
        assertFalse(read(group.copy(participants = setOf("owner"))).getJSONObject("event").has("text"))
        for (s in listOf(group.copy(optedIn = false), group.copy(participants = setOf("a")),
            group.copy(event = message.copy(room = "another@chatroom")), group.copy(uid = 1010091),
            group.copy(membershipGeneration = "join2"), group.copy(room = "a"), group.copy(room = "other@chatroom"))) {
            assertTrue(runCatching { read(s) }.isFailure)
        }
    }
}
