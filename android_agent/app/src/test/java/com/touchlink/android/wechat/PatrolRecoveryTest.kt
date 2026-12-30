package com.touchlink.android.wechat

import org.junit.Assert.*
import org.junit.Test

class PatrolRecoveryTest {
    @Test fun unconfirmedOrEmptyOcrNeverTriggersEarlyExit() {
        assertFalse(PatrolRecovery.mayReturnHome(true, true, 0, 0))
        assertFalse(PatrolRecovery.mayReturnHome(true, true, 2, 1))
        assertFalse(PatrolRecovery.mayReturnHome(true, true, 1, 0))
        assertTrue(PatrolRecovery.mayReturnHome(true, true, 1, 1))
        assertFalse(PatrolRecovery.mayReturnHome(false, true, 1, 1))
        assertFalse(PatrolRecovery.mayReturnHome(true, false, 1, 1))
    }

    @Test fun inboundRequiresCurrentVerifiedWindowRegardlessOfHomeCount() {
        for (bits in 0..31) {
            assertEquals(bits == 15, PatrolRecovery.mayFlush(
                bits and 1 != 0, bits and 2 != 0, bits and 4 != 0, bits and 8 != 0, bits and 16 != 0,
            ))
        }
        assertFalse(PatrolRecovery.freshWake(10, 11))
        assertFalse(PatrolRecovery.freshWake(70_001, 10_000))
        assertTrue(PatrolRecovery.freshWake(70_000, 10_000))
    }

    @Test fun retryOnlyForAuthorizedUnboundListenerWithCooldown() {
        assertFalse(PatrolRecovery.shouldRebind(false, false, 60_000, 60_000))
        assertFalse(PatrolRecovery.shouldRebind(true, true, 60_000, 60_000))
        assertFalse(PatrolRecovery.shouldRebind(true, false, 4_499, 60_000))
        assertFalse(PatrolRecovery.shouldRebind(true, false, 60_000, 29_999))
        assertTrue(PatrolRecovery.shouldRebind(true, false, 4_500, 30_000))
    }
}
