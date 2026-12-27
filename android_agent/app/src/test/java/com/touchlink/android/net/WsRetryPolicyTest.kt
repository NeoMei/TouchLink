package com.touchlink.android.net

import org.junit.Assert.*
import org.junit.Test

class WsRetryPolicyTest {
    @Test fun httpUpgradeWithoutSustainedHeartbeatsDoesNotEraseBackoff() {
        val retry = WsRetryPolicy()
        val first = retry.schedule()
        assertTrue(retry.take(first))
        retry.opened(0)
        retry.heartbeat(15_000)
        val second = retry.schedule()
        assertTrue(second.maxDelayMs > first.maxDelayMs)
        assertTrue(retry.take(second))
        retry.opened(20_000)
        retry.heartbeat(80_000)
        assertEquals(first.maxDelayMs, retry.schedule().maxDelayMs)
    }

    @Test fun captivePortalAndRepeatedNotificationsDoNotBypassBackoff() {
        val retry = WsRetryPolicy()
        val pending = retry.schedule()
        assertFalse(retry.network(1, validated = false))
        assertTrue(retry.network(1, validated = true))
        assertFalse(retry.take(pending))
        val later = retry.schedule()
        assertFalse(retry.network(1, validated = true))
        assertTrue(retry.take(later))
        assertFalse(retry.take(later))
    }

    @Test fun wifiRoamAndOldTimerCannotBothStartConnections() {
        val retry = WsRetryPolicy()
        assertFalse(retry.network(1, validated = true))
        val older = retry.schedule()
        assertTrue(retry.network(2, validated = true))
        val fresh = retry.schedule()
        assertFalse(retry.take(older))
        assertTrue(retry.take(fresh))
        assertFalse(retry.network(3, validated = true))
    }

    @Test fun cancelledRetryDoesNotWakeUpWhenDefaultNetworkReturns() {
        val retry = WsRetryPolicy()
        val pending = retry.schedule()
        retry.reset()
        assertFalse(retry.network(85, validated = true))
        assertFalse(retry.take(pending))
    }
}
