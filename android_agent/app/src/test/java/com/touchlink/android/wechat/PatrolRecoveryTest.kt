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
        tracker.markScopedCleanAttempt(27_000L)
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

    @Test fun longReplyRequiresTheEntireServerTail() {
        val preview = "长".repeat(160)
        val digest = VerifiedOperatorCommand.digest(preview + "末尾")
        assertTrue(PatrolRecovery.matchesServerTail(preview + "末尾", preview, digest))
        assertFalse(PatrolRecovery.matchesServerTail(preview + "不同", preview, digest))
        assertFalse(PatrolRecovery.matchesServerTail(preview, preview, digest))
        assertFalse(PatrolRecovery.matchesServerTail(preview, preview, null))
        assertTrue(PatrolRecovery.matchesServerTail("短消息", "短消息", null))
    }

    @Test fun directVisitsDoNotInventUnreadEvidence() {
        assertFalse(PatrolRecovery.explicitUnread(true, true, 0, false))
        assertTrue(PatrolRecovery.explicitUnread(true, true, 1, false))
        assertTrue(PatrolRecovery.explicitUnread(true, true, 0, true))
        assertTrue(PatrolRecovery.explicitUnread(true, false, 0, false))
    }

    @Test fun retryBudgetRecoversAndOpenedChatsCannotBeSilentlySkipped() {
        val tracker = ManagedContactReconcileTracker()
        tracker.syncEpoch("s", 2, "epoch", true)
        val ids = listOf("a")
        repeat(3) { tracker.recordAttempt("a", 10_000L + it * 15_000L) }
        assertNull(tracker.nextPendingContactId(ids, 159_999L))
        assertEquals("a", tracker.nextPendingContactId(ids, 160_000L))
        tracker.beginVisit("a")
        assertTrue(tracker.hasUnresolvedVisit())
        tracker.markReconciled("a")
        assertTrue(tracker.isComplete(ids))
        tracker.beginVisit("a")
        assertFalse(tracker.isComplete(ids))
        tracker.syncEpoch("s", 2, "epoch2", true)
        assertFalse(tracker.hasUnresolvedVisit())
        assertFalse(tracker.isComplete(ids))
    }

    @Test fun incompleteManagerAndCustomerTailsRemainPending() {
        val item = WeChatChatBackfillVerifier.ParsedChatItem(
            "fixture", WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND, "text", "", intArrayOf(120, 300, 400, 340),
        )
        val receipt = item.copy(text = "[005] 已交还", side = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF)
        val parsed = WeChatChatBackfillVerifier.ParsedPrivateChatScreen(ok = true)
        assertFalse(PatrolRecovery.managerTailConfirmed(emptyList()))
        assertFalse(PatrolRecovery.managerTailConfirmed(listOf(receipt)))
        assertFalse(PatrolRecovery.managerTailConfirmed(listOf(receipt, item)))
        assertFalse(PatrolRecovery.managerTailConfirmed(listOf(item, receipt.copy(hasCorroboratedConfidence = false))))
        assertTrue(PatrolRecovery.managerTailConfirmed(listOf(item, receipt)))
        assertFalse(PatrolRecovery.reliableTail(parsed, emptyList()))
        val confirmed = parsed.copy(items = listOf(item))
        assertFalse(PatrolRecovery.reliableTail(confirmed.copy(hasLowConfidenceInbound = true), emptyList()))
        assertFalse(PatrolRecovery.reliableTail(confirmed.copy(hasUncertainInboundBoundary = true), emptyList()))
        assertFalse(PatrolRecovery.reliableTail(confirmed.copy(isGroupDetected = true), emptyList()))
        assertTrue(PatrolRecovery.reliableTail(confirmed, emptyList()))
    }
}
