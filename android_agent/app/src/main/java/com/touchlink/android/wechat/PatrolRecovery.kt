package com.touchlink.android.wechat

/** No payload or contact identity is retained in the recovery policy. */
internal object PatrolRecovery {
    fun shouldRebind(enabled: Boolean, connected: Boolean, elapsedMs: Long, sinceAttemptMs: Long): Boolean =
        enabled && !connected && elapsedMs >= 4_500L && sinceAttemptMs >= 30_000L

    fun mayReturnHome(autoEntered: Boolean, needClean: Boolean, candidates: Int, accepted: Int): Boolean =
        autoEntered && needClean && candidates > 0 && accepted == candidates

    fun mayReturnHomeAfterReconcile(autoEnteredForReconcile: Boolean, candidates: Int, accepted: Int): Boolean =
        autoEnteredForReconcile && candidates >= 0 && accepted == candidates

    fun matchesServerTail(text: String, preview: String, digest: String?): Boolean {
        val observed = text.trim()
        if (observed.isEmpty() || preview.isEmpty() || !observed.startsWith(preview)) return false
        if (digest != null) return VerifiedOperatorCommand.digest(observed) == digest
        // A legacy preview at the server limit may be truncated.
        return preview.codePointCount(0, preview.length) < 160 && observed == preview
    }

    fun explicitUnread(enteredFromPatrol: Boolean, directVisit: Boolean, count: Int, freshNotification: Boolean) =
        (enteredFromPatrol && !directVisit) || count > 0 || freshNotification

    fun reliableTail(
        parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen,
        blocks: List<OcrLineBlock>,
    ): Boolean = parsed.ok && !parsed.isGroupDetected && !parsed.hasUncertainInboundBoundary &&
        !parsed.hasLowConfidenceInbound && !parsed.hasUncertainNoticeOrBubble &&
        parsed.items.any { !it.isSystemNotice } &&
        !WeChatChatBackfillVerifier.hasNotAtBottomOcrEvidence(blocks) &&
        blocks.none { b ->
            val media = b.historyMediaBoundaryObservation
            media != null && (media.status != HistoryMediaBoundaryStatus.NONE || media.hasUnexplainedContentBelowMedia)
        }

    fun managerTailConfirmed(visible: List<WeChatChatBackfillVerifier.ParsedChatItem>): Boolean =
        visible.size >= 2 && visible.takeLast(2).all { it.hasCorroboratedConfidence } &&
            visible.last().side == WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF &&
            VerifiedOperatorCommand.isSystemReceiptText(visible.last().text)

    fun mayFlush(
        bindingCurrent: Boolean, verified: Boolean, sameWindow: Boolean, online: Boolean, interrupted: Boolean,
    ): Boolean = bindingCurrent && verified && sameWindow && online && !interrupted

    fun freshWake(nowMs: Long, receivedAtMs: Long): Boolean = nowMs - receivedAtMs in 0L..60_000L
}

/**
 * Epoch-scoped fail-closed tracker for direct-visit reconciliation of permanently verified
 * managed contacts when unrelated WeChat chats keep the top-bar unread count > 0.
 * Stores only opaque epoch/contact IDs (never message text or display names).
 */
internal class ManagedContactReconcileTracker {
    private var active: Boolean = false
    private var epochKey: String = ""
    private var epochValue: String = ""
    private val unresolvedVisits = mutableSetOf<String>()
    private val reconciledIds = LinkedHashSet<String>()
    private val attemptsById = HashMap<String, Int>()
    private val lastAttemptAtMsById = HashMap<String, Long>()
    private var lastCleanSentAtMs: Long = 0L

    @Synchronized
    fun syncEpoch(
        subscriptionId: String,
        bindingVersion: Int,
        reconcileEpoch: String,
        needsUnreadReconcile: Boolean,
    ) {
        val cleanSub = subscriptionId.trim()
        val cleanEpoch = reconcileEpoch.trim()
        if (!needsUnreadReconcile || cleanSub.isEmpty() || bindingVersion <= 0 || cleanEpoch.isEmpty()) {
            reset()
            return
        }
        val nextKey = "$cleanSub|$bindingVersion|$cleanEpoch"
        if (!active || epochKey != nextKey) {
            active = true
            epochKey = nextKey
            epochValue = cleanEpoch
            unresolvedVisits.clear()
            reconciledIds.clear()
            attemptsById.clear()
            lastAttemptAtMsById.clear()
            lastCleanSentAtMs = 0L
        }
    }

    @Synchronized
    fun reset() {
        active = false
        epochKey = ""
        epochValue = ""
        unresolvedVisits.clear()
        reconciledIds.clear()
        attemptsById.clear()
        lastAttemptAtMsById.clear()
        lastCleanSentAtMs = 0L
    }

    @Synchronized
    fun isActive(): Boolean = active

    @Synchronized
    fun currentEpoch(): String = if (active) epochValue else ""

    @Synchronized
    fun beginVisit(sid: String) {
        if (active) {
            unresolvedVisits.add(sid)
            reconciledIds.remove(sid)
        }
    }

    @Synchronized
    fun hasUnresolvedVisit(): Boolean = unresolvedVisits.isNotEmpty()

    @Synchronized
    fun markReconciled(stableContactId: String) {
        val sid = stableContactId.trim()
        if (!active || sid.isEmpty()) return
        unresolvedVisits.remove(sid)
        reconciledIds.add(sid)
        attemptsById.remove(sid)
        lastAttemptAtMsById.remove(sid)
    }

    @Synchronized
    fun isComplete(expectedIds: Collection<String>): Boolean {
        if (!active || expectedIds.isEmpty()) return false
        var hasValid = false
        for (raw in expectedIds) {
            val sid = raw.trim()
            if (sid.isEmpty()) return false
            hasValid = true
            if (sid !in reconciledIds) return false
        }
        return hasValid && unresolvedVisits.isEmpty() && expectedIds.toSet() == reconciledIds
    }

    @Synchronized
    fun reconciledIdsSnapshot(): List<String> = if (active) reconciledIds.sorted() else emptyList()

    @Synchronized
    fun nextPendingContactId(
        expectedIds: List<String>,
        nowMs: Long,
        retryCooldownMs: Long = 15_000L,
        maxAttemptsPerEpoch: Int = 3,
    ): String? {
        if (!active || expectedIds.isEmpty()) return null
        for (raw in expectedIds) {
            val sid = raw.trim()
            if (sid.isEmpty() || sid in reconciledIds) continue
            val attempts = attemptsById[sid] ?: 0
            val lastAt = lastAttemptAtMsById[sid] ?: 0L
            val exhausted = attempts >= maxAttemptsPerEpoch
            val cooldown = if (exhausted) maxOf(120_000L, retryCooldownMs) else retryCooldownMs
            if (lastAt > 0L && nowMs >= lastAt && nowMs - lastAt < cooldown) continue
            if (exhausted) attemptsById.remove(sid)
            return sid
        }
        return null
    }

    @Synchronized
    fun recordAttempt(stableContactId: String, nowMs: Long) {
        val sid = stableContactId.trim()
        if (!active || sid.isEmpty()) return
        attemptsById[sid] = (attemptsById[sid] ?: 0) + 1
        lastAttemptAtMsById[sid] = nowMs
    }

    @Synchronized
    fun shouldSendScopedClean(
        expectedIds: Collection<String>,
        nowMs: Long,
        resendIntervalMs: Long = 15_000L,
    ): Boolean {
        if (!isComplete(expectedIds)) return false
        return lastCleanSentAtMs <= 0L || nowMs - lastCleanSentAtMs >= resendIntervalMs
    }

    @Synchronized
    fun markScopedCleanAttempt(nowMs: Long) {
        if (active) {
            lastCleanSentAtMs = nowMs
        }
    }
}
