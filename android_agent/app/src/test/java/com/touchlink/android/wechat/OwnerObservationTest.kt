package com.touchlink.android.wechat

import org.junit.Assert.*
import org.junit.Test

class OwnerObservationTest {
    companion object {
        /** Synthetic frames only, for the PG/WS/TypeScript contract test. */
        @JvmStatic fun main(args: Array<String>) {
            val input = org.json.JSONObject(readln())
            val fixture = OwnerObservationTest()
            val c = fixture.session.copy(serverVerificationId = input.getString("contact"),
                primaryWechatId = input.getString("login"), stableContactId = input.getString("stable"),
                subscriptionId = input.getString("subscriptionId"), bindingVersion = input.getInt("bindingVersion"))
            val body = input.getString("text")
            val first = fixture.first.copy(session = c, outgoing = listOf("same", body))
            println(OwnerObservation.produce(fixture.before.copy(session = c, draft = body), 300,
                first, first.copy(uptime = 1100), fixture.now))
        }
    }

    private val now = System.currentTimeMillis()
    private val session = VerifiedContactSession(
        "local", ContactVerificationRole.CUSTOMER, "wxid_peer", "同名", primaryWechatId = "wxid_primary",
        serverVerificationId = "server", subscriptionId = "sub", bindingVersion = 1, windowId = 4,
        verifiedAtMs = now - 4000, managedProfileActive = true,
    )
    private val before = OwnerObservation.Frame(session, 4, "same", listOf("same"), 100)
    private val first = before.copy(uptime = 800, outgoing = listOf("same", "same"), draft = "")
    private val second = first.copy(uptime = 1100)

    @Test fun interruptedFramesReleaseOnlyTheirProvisionalHold() {
        val holds = OwnerHolds()
        val interrupted = holds.begin("server")
        assertTrue(holds.holds("server"))
        holds.finish(interrupted)
        assertFalse(holds.holds("server"))
        val confirmed = holds.begin("server")
        val rejected = holds.begin("server")
        holds.finish(confirmed, "native")
        holds.finish(rejected)
        holds.acknowledge("other", "native")
        assertTrue(holds.holds("server"))
        holds.acknowledge("server", "native")
        assertFalse(holds.holds("server"))
    }

    @Test fun lostAckRetriesOnlyTheOriginalReport() = kotlinx.coroutines.runBlocking {
        val report = OwnerObservation.produce(before, 300, first, second, now)!!
        val attempts = mutableListOf<String>()
        val ok = OwnerObservation.deliver(report, { true }, { item ->
            attempts.add(item.toString())
            if (attempts.size == 1) {
                item.put("text", "mutated")
                throw IllegalStateException("lost acknowledgement")
            }
            org.json.JSONObject().put("ok", true).put("seq", 2)
        }, {})
        assertTrue(ok)
        assertEquals(listOf(report.toString(), report.toString()), attempts)
        assertFalse(OwnerObservation.deliver(report, { false }, { error("changed contact") }, {}))
    }

    @Test fun separateTapIdentityForIdenticalText() {
        val a = OwnerObservation.produce(before, 300, first, second, now)!!
        val b = OwnerObservation.produce(before, 300, first, second, now)!!
        assertNotEquals(a.getString("nativeRef"), b.getString("nativeRef"))
        assertEquals("same", a.getString("text"))
        assertEquals("server", a.getString("contact"))
        assertFalse(a.toString().contains("wxid_primary"))
    }

    @Test fun staleAmbiguousAndCrossAccountFramesAreIgnored() {
        assertNull(OwnerObservation.produce(before, 90, first, second, now))
        for (other in listOf(
            second.copy(window = 5), second.copy(draft = "same"), second.copy(outgoing = listOf("same")),
            second.copy(session = session.copy(primaryWechatId = "other")),
            second.copy(session = session.copy(stableContactId = "other")),
            second.copy(session = session.copy(bindingVersion = 2)),
            second.copy(session = session.copy(cloneSlot = "clone")), second.copy(uptime = 4000),
        )) assertNull(OwnerObservation.produce(before, 300, first, other, now))
    }
}
