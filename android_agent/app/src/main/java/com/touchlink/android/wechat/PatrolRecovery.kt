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

    // A timed-out capture may already have consumed the badge. Authorize a retry
    // only from recent evidence for this contact, never from navigation alone.
    fun managerReadOnly(
        needsReconcile: Boolean, directVisit: Boolean, now: Long, homeAt: Long?, notificationAt: Long?,
    ): Boolean = (needsReconcile || directVisit) &&
        !(homeAt != null && freshWake(now, homeAt)) &&
        !(notificationAt != null && freshWake(now, notificationAt))

    // Only a terminal, server-proven pair may supersede a weak *older* self message.
    // Never skip uncertain inbound content, media, a group, or a newer row below the proof.
    private fun terminalFrame(
        parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen, blocks: List<OcrLineBlock>,
    ): Boolean {
        if (!parsed.ok || parsed.isGroupDetected || parsed.hasUncertainInboundBoundary ||
            parsed.hasLowConfidenceInbound || parsed.items.isEmpty() ||
            WeChatChatBackfillVerifier.hasNotAtBottomOcrEvidence(blocks)
        ) return false
        if (parsed.hasUncertainNoticeOrBubble &&
            parsed.uncertainDetail != WeChatChatBackfillVerifier.PrivateChatUncertainDetail.RIGHT_SELF_LOW_CONF
        ) return false
        val last = parsed.items.last()
        if (last.bounds.size != 4 || last.bounds[3] !in 800..895 || !last.hasBubbleContainerProof ||
            !last.hasCorroboratedConfidence || last.msgType != "text"
        ) return false
        return blocks.isNotEmpty() && blocks.none { b ->
            val media = b.historyMediaBoundaryObservation
            (media != null && (media.status != HistoryMediaBoundaryStatus.NONE || media.hasUnexplainedContentBelowMedia)) ||
                b.boundsNorm.size != 4 || b.boundsNorm[1] in (last.bounds[3] + 1)..895
        }
    }

    fun confirmedRelease(
        parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen, blocks: List<OcrLineBlock>,
        subscription: String, binding: Int?, proof: String?,
    ): Boolean {
        if (proof.isNullOrBlank() || binding == null || binding <= 0 || subscription.isBlank() ||
            parsed.items.size < 2 || !terminalFrame(parsed, blocks) ||
            parsed.items.any { it.side == WeChatChatBackfillVerifier.ChatBubbleSide.AMBIGUOUS }
        ) return false
        val (anchor, last) = parsed.items.takeLast(2)
        if (anchor.text.isBlank() || anchor.msgType != "text" || !anchor.hasCorroboratedConfidence ||
            !anchor.hasBubbleContainerProof || anchor.bounds.size != 4 || anchor.bounds[3] >= last.bounds[1] ||
            last.side != WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
        ) return false
        val command = VerifiedOperatorCommand.parse(last.text) ?: return false
        return command.kind == VerifiedOperatorCommand.Kind.RELEASE &&
            VerifiedOperatorCommand.submissionDigest(subscription, binding, anchor.text, command.canonicalText, "") == proof
    }

    fun confirmedWrappedReply(
        parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen, blocks: List<OcrLineBlock>,
        preview: String, proof: String?,
    ): Boolean {
        if (proof.isNullOrBlank() || preview.length < 16 ||
            !terminalFrame(parsed, blocks) || parsed.items.size < 3
        ) return false
        // One OCR line can lose its green container between two verified right-side fragments.
        val (start, gap, end) = parsed.items.takeLast(3)
        val right = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
        val ambiguous = WeChatChatBackfillVerifier.ChatBubbleSide.AMBIGUOUS
        if (start.side != right || end.side != right || gap.side != ambiguous || gap.hasBubbleContainerProof ||
            !start.hasBubbleContainerProof || !start.hasCorroboratedConfidence || start.msgType != "text" ||
            !WeChatChatBackfillVerifier.hasValidHighConfidence(gap.confidence) ||
            parsed.items.dropLast(3).any { it.side == ambiguous } ||
            start.bounds.size != 4 || gap.bounds.size != 4 ||
            gap.bounds[1] - start.bounds[3] !in 0..12 || end.bounds[1] - gap.bounds[3] !in 0..12 ||
            kotlin.math.abs(gap.bounds[0] - end.bounds[0]) > 35 ||
            kotlin.math.abs(gap.bounds[0] - start.bounds[0]) > 35
        ) return false
        val row = blocks.singleOrNull { it.boundsNorm.contentEquals(gap.bounds) } ?: return false
        if (row.provenBubbleSide != 0 || row.hasBubbleContainerProof || row.text.trim() != gap.text ||
            row.secondaryConfidence !in 0.96f..1f || row.secondaryText.trim() != gap.text
        ) return false
        val joined = start.text + gap.text + end.text
        // The preview is bounded to 160 code points. Only the full joined text
        // can prove a longer reply. Punctuation folding needs a complete server copy.
        if (matchesServerTail(joined, preview, proof)) return true
        return VerifiedOperatorCommand.digest(preview) == proof &&
            VerifiedSendOcrPolicy.criticalTokens(joined) == VerifiedSendOcrPolicy.criticalTokens(preview) &&
            VerifiedSendOcrPolicy.canonicalForCompare(joined) == VerifiedSendOcrPolicy.canonicalForCompare(preview)
    }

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
