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

    @Test fun reconcileReturnHomeAllowsZeroCandidatesOnlyForReconcileVisit() {
        assertFalse(PatrolRecovery.mayReturnHomeAfterReconcile(false, 0, 0))
        assertTrue(PatrolRecovery.mayReturnHomeAfterReconcile(true, 0, 0))
        assertFalse(PatrolRecovery.mayReturnHomeAfterReconcile(true, 2, 1))
        assertTrue(PatrolRecovery.mayReturnHomeAfterReconcile(true, 2, 2))
    }

    @Test fun managedContactReconcileTrackerEnforcesEpochCompletenessAndRetries() {
        val tracker = ManagedContactReconcileTracker()
        val expected = listOf("quukk2026", "DianDianMusic")
        assertFalse(tracker.isActive())
        assertFalse(tracker.isComplete(expected))

        tracker.syncEpoch("sub_1", 2, "v2:r:2026-12-31T09:40:00+00:00", needsUnreadReconcile = true)
        assertTrue(tracker.isActive())
        assertEquals("quukk2026", tracker.nextPendingContactId(expected, 10_000L))

        // Attempt backoff respects cooldown and advances to next contact while cooling down
        tracker.recordAttempt("quukk2026", 10_000L)
        assertEquals("DianDianMusic", tracker.nextPendingContactId(expected, 15_000L))
        assertEquals("quukk2026", tracker.nextPendingContactId(expected, 25_000L))

        // Marking one contact reconciled is NOT complete yet
        tracker.markReconciled("quukk2026")
        assertFalse(tracker.isComplete(expected))
        assertFalse(tracker.shouldSendScopedClean(expected, 26_000L))
        assertEquals("DianDianMusic", tracker.nextPendingContactId(expected, 26_000L))

        // Marking all expected contacts reconciled unlocks scoped clean
        tracker.markReconciled("DianDianMusic")
        assertTrue(tracker.isComplete(expected))
        assertEquals(listOf("DianDianMusic", "quukk2026"), tracker.reconciledIdsSnapshot())
        assertTrue(tracker.shouldSendScopedClean(expected, 27_000L))

        // Resend throttle after sending
        tracker.markScopedCleanSent(27_000L)
        assertFalse(tracker.shouldSendScopedClean(expected, 35_000L))
        assertTrue(tracker.shouldSendScopedClean(expected, 42_000L))

        // Adding a new expected contact invalidates completeness until visited
        assertFalse(tracker.isComplete(expected + "new_cust_3"))

        // Server clearing needs_unread_reconcile resets tracker so future reconcile starts fresh
        tracker.syncEpoch("sub_1", 2, "v2:r:2026-12-31T09:40:00+00:00", needsUnreadReconcile = false)
        assertFalse(tracker.isActive())
        tracker.syncEpoch("sub_1", 2, "v2:r:2026-12-31T09:40:00+00:00", needsUnreadReconcile = true)
        assertFalse(tracker.isComplete(expected))

        // Epoch change resets progress and bounds max retries per epoch
        tracker.markReconciled("quukk2026")
        tracker.syncEpoch("sub_1", 2, "v2:r:2026-12-31T09:55:00+00:00", needsUnreadReconcile = true)
        assertFalse(tracker.isComplete(listOf("quukk2026")))
        tracker.recordAttempt("quukk2026", 100_000L)
        tracker.recordAttempt("quukk2026", 120_000L)
        tracker.recordAttempt("quukk2026", 140_000L)
        assertNull(tracker.nextPendingContactId(listOf("quukk2026"), 200_000L, maxAttemptsPerEpoch = 3))
    }
}
