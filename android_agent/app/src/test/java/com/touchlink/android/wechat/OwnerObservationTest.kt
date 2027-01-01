package com.touchlink.android.wechat

import org.junit.Assert.*
import org.junit.Test

class OwnerObservationTest {
    private val now = System.currentTimeMillis()
    private val session = VerifiedContactSession(
        "local", ContactVerificationRole.CUSTOMER, "wxid_peer", "同名", primaryWechatId = "wxid_primary",
        serverVerificationId = "server", subscriptionId = "sub", bindingVersion = 1, windowId = 4,
        verifiedAtMs = now - 4000, managedProfileActive = true,
    )
    private val before = OwnerObservation.Frame(session, 4, "same", listOf("same"), 100)
    private val first = before.copy(uptime = 800, outgoing = listOf("same", "same"), draft = "")
    private val second = first.copy(uptime = 1100)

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
