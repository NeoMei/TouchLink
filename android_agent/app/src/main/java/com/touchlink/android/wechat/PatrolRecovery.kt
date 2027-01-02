package com.touchlink.android.wechat

/** No payload or contact identity is retained in the recovery policy. */
internal object PatrolRecovery {
    enum class NotificationRebindStrategy {
        NONE,
        REQUEST_REBIND,
        TOGGLE_COMPONENT_AND_REBIND,
    }

    fun shouldRebind(enabled: Boolean, connected: Boolean, elapsedMs: Long, sinceAttemptMs: Long): Boolean =
        enabled && !connected && elapsedMs >= 4_500L && sinceAttemptMs >= 30_000L

    /**
     * Staged notification-listener recovery:
     * 1. After the 4.5s startup grace window, try lightweight requestRebind() first.
     * 2. If still unbound 6s later (common when the process was killed/upgraded while not in AOSP's
     *    mSnoozing set, where requestRebind() is a no-op), escalate to a PackageManager component
     *    toggle to trigger ManagedServices.onPackagesChanged() -> rebindServices().
     * 3. Subsequent retries stay on a 30s cadence, with component toggles rate-limited to 60s.
     */
    fun nextRebindStrategy(
        enabled: Boolean,
        connected: Boolean,
        elapsedMs: Long,
        sinceAttemptMs: Long,
        sinceToggleMs: Long,
        consecutiveAttempts: Int,
    ): NotificationRebindStrategy {
        if (!enabled || connected || elapsedMs < 4_500L) return NotificationRebindStrategy.NONE
        if (consecutiveAttempts <= 0) {
            return if (sinceAttemptMs >= 30_000L) {
                NotificationRebindStrategy.REQUEST_REBIND
            } else {
                NotificationRebindStrategy.NONE
            }
        }
        if (consecutiveAttempts == 1 && sinceToggleMs >= 60_000L) {
            return if (sinceAttemptMs >= 6_000L) {
                NotificationRebindStrategy.TOGGLE_COMPONENT_AND_REBIND
            } else {
                NotificationRebindStrategy.NONE
            }
        }
        if (sinceAttemptMs < 30_000L) return NotificationRebindStrategy.NONE
        return if (sinceToggleMs >= 60_000L) {
            NotificationRebindStrategy.TOGGLE_COMPONENT_AND_REBIND
        } else {
            NotificationRebindStrategy.REQUEST_REBIND
        }
    }

    fun hasRebindFailed(enabled: Boolean, connected: Boolean, consecutiveAttempts: Int): Boolean =
        enabled && !connected && consecutiveAttempts >= 3

    // A LIVE acknowledgement can rotate the server proof. Stay for a fresh read,
    // without crediting the old visit to the new epoch.
    fun keepForReconcileRead(pending: Boolean, incomingText: Boolean, candidates: Int, accepted: Int): Boolean =
        pending && incomingText && candidates > 0 && accepted == candidates

    fun mayReturnHome(autoEntered: Boolean, needClean: Boolean, candidates: Int, accepted: Int): Boolean =
        autoEntered && needClean && candidates > 0 && accepted == candidates

    fun idleExitDue(elapsedMs: Long, waitingForReply: Boolean) =
        elapsedMs >= if (waitingForReply) 45_000L else 18_000L

    fun mayReturnHomeAfterReconcile(autoEnteredForReconcile: Boolean, candidates: Int, accepted: Int, pending: Boolean): Boolean =
        pending && autoEnteredForReconcile && candidates >= 0 && accepted == candidates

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

    // A card above a verified outgoing bubble can flag the entire frame as uncertain.
    // Isolate only a fully observed terminal receipt. Never feed its prefix to LIVE.
    fun confirmedTerminalReceipt(
        parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen, blocks: List<OcrLineBlock>,
        preview: String, proof: String?,
    ): Boolean = preview.length >= 16 && isolatedTerminalText(parsed, blocks, preview, proof, false)

    fun confirmedLiveText(
        parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen, blocks: List<OcrLineBlock>,
        preview: String, proof: String?,
    ): Boolean = preview.length >= 4 && isolatedTerminalText(parsed, blocks, preview, proof, true)

    // The server supplies a current inbound sequence only for verified live customer
    // events with no newer hint, reply or takeover. Verify the full tail digest on
    // two independent reads. This is never evidence for creating a new message.
    fun confirmedRepeatedInbound(
        first: WeChatOcrChatNavigator.WindowOcrFrame, second: WeChatOcrChatNavigator.WindowOcrFrame,
        before: WeChatChatBackfillVerifier.ParsedPrivateChatScreen,
        after: WeChatChatBackfillVerifier.ParsedPrivateChatScreen,
        name: String, preview: String, digest: String?, currentInbound: Boolean,
    ): Boolean {
        if (!currentInbound || name.isBlank() || preview.length !in 4..160 ||
            first.windowId <= 0 || first.windowId != second.windowId ||
            first.osWindowUserMatchPrimary == false || second.osWindowUserMatchPrimary == false ||
            first.readAtElapsed <= 0 || second.readAtElapsed - first.readAtElapsed !in 1..PATROL_OCR_MS ||
            after.uncertainDetail != WeChatChatBackfillVerifier.PrivateChatUncertainDetail.RIGHT_SELF_LOW_CONF
        ) return false
        fun matches(chat: WeChatChatBackfillVerifier.ParsedPrivateChatScreen, blocks: List<OcrLineBlock>): Boolean =
            chat.observedHeaderTitle.trim() == name &&
                !chat.hasUncertainInboundBoundary && !chat.hasLowConfidenceInbound &&
                (!chat.hasUncertainNoticeOrBubble ||
                    chat.uncertainDetail == WeChatChatBackfillVerifier.PrivateChatUncertainDetail.RIGHT_SELF_LOW_CONF) &&
                blocks.none { it.historyMediaBoundaryObservation?.let { media ->
                    media.status != HistoryMediaBoundaryStatus.NONE || media.hasUnexplainedContentBelowMedia
                } == true } && confirmedLiveText(chat, blocks, preview, digest)
        if (!matches(before, first.blocks) || !matches(after, second.blocks)) return false
        val start = before.items.last().bounds
        val end = after.items.last().bounds
        return start.indices.all { kotlin.math.abs(start[it] - end[it]) <= 8 }
    }

    // Reconciliation only. A low confidence line in a long outgoing receipt must
    // match the entire server-proven reply on two fresh, stable reads. Never use
    // this for a new inbound event, an unread notification or a send decision.
    fun confirmedRepeatedReceipt(
        first: WeChatOcrChatNavigator.WindowOcrFrame, second: WeChatOcrChatNavigator.WindowOcrFrame,
        before: WeChatChatBackfillVerifier.ParsedPrivateChatScreen,
        after: WeChatChatBackfillVerifier.ParsedPrivateChatScreen,
        name: String, preview: String, proof: String?,
    ): Boolean {
        val cropA = first.outgoingReadback ?: return false
        val cropB = second.outgoingReadback ?: return false
        if (cropA.name != name || cropB.name != name || cropA.text != cropB.text ||
            cropA.bounds != before.items.lastOrNull()?.bounds?.toList() ||
            cropB.bounds != after.items.lastOrNull()?.bounds?.toList() ||
            name.isBlank() || preview.length !in 32..160 || preview.count { it in '\u4e00'..'\u9fff' } < 24 ||
            first.windowId <= 0 || first.windowId != second.windowId ||
            first.osWindowUserMatchPrimary == false || second.osWindowUserMatchPrimary == false ||
            first.readAtElapsed <= 0 || second.readAtElapsed - first.readAtElapsed !in 1..PATROL_OCR_MS ||
            before.observedHeaderTitle.trim() != name || after.observedHeaderTitle.trim() != name ||
            !isolatedTerminalText(before, first.blocks, preview, proof, false, cropA.text) ||
            !isolatedTerminalText(after, second.blocks, preview, proof, false, cropB.text)
        ) return false
        val a = before.items.last()
        val b = after.items.last()
        return a.text == b.text && a.bounds.indices.all { kotlin.math.abs(a.bounds[it] - b.bounds[it]) <= 8 }
    }

    private fun sameReceiptText(text: String, preview: String): Boolean {
        fun canonical(s: String) = VerifiedSendOcrPolicy.canonicalForCompare(s).replace('～', '~').replace('〜', '~')
        return canonical(text) == canonical(preview) &&
            VerifiedSendOcrPolicy.criticalTokens(text) == VerifiedSendOcrPolicy.criticalTokens(preview)
    }

    private fun isolatedTerminalText(
        parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen, blocks: List<OcrLineBlock>,
        preview: String, proof: String?, inbound: Boolean, readback: String? = null,
    ): Boolean {
        if (!parsed.ok || parsed.isGroupDetected || proof.isNullOrEmpty() ||
            VerifiedOperatorCommand.digest(preview) != proof || blocks.isEmpty() ||
            WeChatChatBackfillVerifier.hasNotAtBottomOcrEvidence(blocks)
        ) return false
        val last = parsed.items.lastOrNull() ?: return false
        val bounds = last.bounds
        val expectedSide = if (inbound) WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
                           else WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
        val expectedBox = if (inbound) 1 else 2
        if (last.side != expectedSide || last.isSystemNotice || (inbound && last.text.trim() != preview) ||
            !last.hasBubbleContainerProof || last.msgType != "text" ||
            bounds.size != 4 || bounds[3] !in 800..895 || bounds[1] !in 140 until bounds[3]
        ) return false
        if (readback != null) {
            if (inbound || bounds[3] !in 865..895 || !sameReceiptText(readback, preview)) return false
        } else if (!last.hasCorroboratedConfidence ||
            VerifiedSendOcrPolicy.canonicalForCompare(last.text) != VerifiedSendOcrPolicy.canonicalForCompare(preview)
        ) return false
        var sawTerminal = false
        var pairedAvatar: IntArray? = null
        for (block in blocks) {
            val box = block.boundsNorm
            val media = block.historyMediaBoundaryObservation
            if (box.size != 4) return false
            if (media != null && (media.hasUnexplainedContentBelowMedia ||
                    media.status == HistoryMediaBoundaryStatus.DUPLICATE_OR_AMBIGUOUS)
            ) {
                if (inbound || media.status != HistoryMediaBoundaryStatus.UNIQUE_COMPLETE ||
                    media.candidateCount != 1 || !media.hasInputBarStructure ||
                    media.coveredSelfTopNorm != bounds[1] || media.mediaBoundsNorm.size != 4 ||
                    media.mediaBoundsNorm[3] >= bounds[1]
                ) return false
            }
            if (box[3] < bounds[1] || box[1] > 895) continue
            // OCR can return the avatar as its own text block. It must sit entirely
            // in the left gutter, centered beside this exact confirmed incoming row.
            if (inbound && pairedAvatar == null && block.provenBubbleSide == 0 && !block.hasBubbleContainerProof &&
                block.bubbleId.isEmpty() && block.bubbleBoundsNorm == null &&
                bounds[0] in 155..265 && box[0] in 16..65 && box[2] in 100..142 &&
                box[2]-box[0] in 75..112 && box[3]-box[1] in 34..58 &&
                box[1] <= bounds[1] && box[3] >= bounds[3] &&
                kotlin.math.abs(box[1]+box[3]-bounds[1]-bounds[3]) <= 18 &&
                (media == null || media.status == HistoryMediaBoundaryStatus.NONE)
            ) {
                pairedAvatar = box
                continue
            }
            if (box[1] < bounds[1] || box[3] > bounds[3] || block.provenBubbleSide != expectedBox ||
                (media != null && media.status != HistoryMediaBoundaryStatus.NONE)
            ) return false
            sawTerminal = true
        }
        // The parser may retain that exact same avatar as an uncertain row.
        // Never exempt a second row or a real bubble at this position.
        for (other in parsed.items.dropLast(1)) {
            if (other.bounds.size != 4) return false
            if (other.bounds[3] < bounds[1]) continue
            if (other.hasBubbleContainerProof || !other.bounds.contentEquals(pairedAvatar)) return false
            pairedAvatar = null
        }
        return sawTerminal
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

    private fun matchesAnchorText(
        observed: String,
        preview: String,
        proof: String?,
        allowFuzzyRightSelf: Boolean,
    ): Boolean {
        val text = observed.trim()
        val prev = preview.trim()
        if (text.isEmpty() || prev.isEmpty()) return false
        if (matchesServerTail(text, prev, proof)) return true
        // A truncated preview cannot establish which full reply was seen. In that case
        // only the complete (possibly joined) observation above can match the server digest.
        if (proof.isNullOrBlank() || VerifiedOperatorCommand.digest(prev) != proof) return false
        if (VerifiedSendOcrPolicy.criticalTokens(text) == VerifiedSendOcrPolicy.criticalTokens(prev) &&
            VerifiedSendOcrPolicy.canonicalForCompare(text) == VerifiedSendOcrPolicy.canonicalForCompare(prev)
        ) return true
        // Compare the whole bubble, preserving negation and number order even for long replies.
        if (!allowFuzzyRightSelf || prev.length < 16) return false
        if (WeChatOcrChatNavigator.bubblesMatchFuzzy(text, prev)) return true
        return prev.length >= 24 && VerifiedSendOcrPolicy.inputTextSufficientlyMatches(text, prev)
    }

    /**
     * Evaluates whether a direct-visit frame proves a verified manual RIGHT_SELF tail after the
     * server's last known message. Returns "" when confirmed, or a non-PII diagnostic code otherwise.
     */
    fun diagnoseAnchoredManualSelfTail(
        parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen,
        blocks: List<OcrLineBlock>,
        preview: String,
        proof: String?,
    ): String {
        val cleanPreview = preview.trim()
        if (cleanPreview.isEmpty()) return "NO_PREVIEW"
        if (!parsed.ok) return "PARSE_NOT_OK"
        if (parsed.isGroupDetected) return "GROUP"
        if (parsed.hasUncertainInboundBoundary) return "UNCERTAIN_INBOUND_BOUNDARY"
        if (WeChatChatBackfillVerifier.hasNotAtBottomOcrEvidence(blocks)) return "NOT_AT_BOTTOM"
        val right = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
        val left = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
        val ambiguous = WeChatChatBackfillVerifier.ChatBubbleSide.AMBIGUOUS
        val nonSystem = parsed.items.filter {
            !it.isSystemNotice && it.side != WeChatChatBackfillVerifier.ChatBubbleSide.CENTER_SYSTEM
        }
        if (nonSystem.size < 2) return "TOO_FEW_ITEMS"
        val last = nonSystem.last()
        if (last.side != right) return "LAST_NOT_RIGHT"
        if (last.bounds.size != 4 || last.bounds[3] !in 140..895) return "LAST_Y2_OOB"
        if (!last.hasBubbleContainerProof) return "LAST_NO_CONTAINER"
        if (!last.hasCorroboratedConfidence) return "LAST_NOT_CORROB"
        if (last.msgType != "text") return "LAST_NOT_TEXT"
        if (blocks.isEmpty()) return "NO_BLOCKS"
        if (blocks.any { b ->
                val media = b.historyMediaBoundaryObservation
                media != null && (media.status != HistoryMediaBoundaryStatus.NONE || media.hasUnexplainedContentBelowMedia)
            }
        ) return "MEDIA_BOUNDARY"
        if (blocks.any { b -> b.boundsNorm.size != 4 || b.boundsNorm[1] in (last.bounds[3] + 1)..895 }) {
            return "BLOCK_BELOW_LAST"
        }

        fun noUnaccountedInboundBelow(anchorBottomY: Int): Boolean {
            if (anchorBottomY < 0) return false
            return blocks.none { b ->
                b.boundsNorm.size == 4 &&
                    b.boundsNorm[1] > anchorBottomY + 4 &&
                    b.boundsNorm[3] < last.bounds[1] - 4 &&
                    b.provenBubbleSide == 1
            }
        }

        for (endIdx in (nonSystem.lastIndex - 1) downTo 0) {
            if (endIdx < nonSystem.lastIndex - 1) {
                val suffixItem = nonSystem[endIdx + 1]
                if (suffixItem.side != right || !suffixItem.hasBubbleContainerProof || !suffixItem.hasCorroboratedConfidence) {
                    return "UNVERIFIED_SUFFIX"
                }
            }
            val cur = nonSystem[endIdx]
            val curBottom = cur.bounds.getOrNull(3) ?: -1
            if (cur.side == left) {
                return if (cur.hasBubbleContainerProof &&
                    cur.hasCorroboratedConfidence &&
                    cur.msgType == "text" &&
                    noUnaccountedInboundBelow(curBottom) &&
                    matchesAnchorText(cur.text, cleanPreview, proof, allowFuzzyRightSelf = false)
                ) {
                    ""
                } else {
                    "LEFT_MISMATCH"
                }
            }
            if (cur.side == right || cur.side == ambiguous) {
                var joined = cur.text
                var hasRightBox = cur.side == right && cur.hasBubbleContainerProof
                var prevTop = cur.bounds.getOrNull(1) ?: -1
                if (hasRightBox && cur.msgType == "text" && noUnaccountedInboundBelow(curBottom) &&
                    matchesAnchorText(joined, cleanPreview, proof, allowFuzzyRightSelf = true)
                ) {
                    return ""
                }
                for (span in 1..6) {
                    val prevIdx = endIdx - span
                    if (prevIdx < 0) break
                    val prevItem = nonSystem[prevIdx]
                    if ((prevItem.side != right && prevItem.side != ambiguous) ||
                        prevItem.bounds.size != 4 || prevTop < 0 ||
                        prevTop - prevItem.bounds[3] !in -8..40
                    ) break
                    if (prevItem.side == right && prevItem.hasBubbleContainerProof) {
                        hasRightBox = true
                    }
                    joined = prevItem.text + joined
                    prevTop = prevItem.bounds[1]
                    if (hasRightBox && noUnaccountedInboundBelow(curBottom) &&
                        matchesAnchorText(joined, cleanPreview, proof, allowFuzzyRightSelf = true)
                    ) {
                        return ""
                    }
                }
            }
            if (cur.side != right || !cur.hasBubbleContainerProof || !cur.hasCorroboratedConfidence) {
                return "UNVERIFIED_ABOVE:${cur.side}:box=${cur.hasBubbleContainerProof}:corrob=${cur.hasCorroboratedConfidence}:len=${cur.text.length}:y=${cur.bounds.getOrNull(1)}..${cur.bounds.getOrNull(3)}"
            }
        }
        return "NO_ANCHOR_MATCH"
    }

    fun confirmedAnchoredManualSelfTail(
        parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen,
        blocks: List<OcrLineBlock>,
        preview: String,
        proof: String?,
    ): Boolean = diagnoseAnchoredManualSelfTail(parsed, blocks, preview, proof).isEmpty()

    // Read-only proof for older OCR uncertainty. Never use this to enqueue an
    // inbound event. The server binds the ordered digests to the reconciliation epoch.
    fun confirmedInboundSequence(
        parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen, blocks: List<OcrLineBlock>, proof: String?,
    ): Boolean {
        if (proof.isNullOrBlank() || !parsed.ok || parsed.isGroupDetected || parsed.hasUncertainInboundBoundary ||
            blocks.isEmpty() || WeChatChatBackfillVerifier.hasNotAtBottomOcrEvidence(blocks)
        ) return false
        val chat = parsed.items.filterNot { it.isSystemNotice }
        val left = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
        val right = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
        val lastThree = chat.takeLast(3)
        val rows = if (lastThree.all { it.side == left }) lastThree else {
            // Server proof covers the last three customer turns, excluding our own replies.
            // Only accept a strict alternating suffix, never skip a new or uncertain inbound.
            val suffix = chat.takeLast(5)
            if (suffix.size != 5 || suffix.map { it.side } != listOf(left, right, left, right, left) ||
                (parsed.hasUncertainNoticeOrBubble &&
                    parsed.uncertainDetail != WeChatChatBackfillVerifier.PrivateChatUncertainDetail.RIGHT_SELF_LOW_CONF) ||
                suffix.any { it.bounds.size != 4 || it.bounds[0] >= it.bounds[2] || it.bounds[1] >= it.bounds[3] ||
                    it.msgType != "text" || it.text.isBlank() || !it.hasBubbleContainerProof } ||
                suffix.zipWithNext().any { (a, b) -> a.bounds[3] >= b.bounds[1] }
            ) return false
            suffix.filter { it.side == left }
        }
        if (rows.size != 3 || rows.any {
                it.side != WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND || it.msgType != "text" ||
                    it.text.isBlank() || !it.hasBubbleContainerProof || it.bounds.size != 4
            } || rows.zipWithNext().any { (a, b) -> a.bounds[3] >= b.bounds[1] } ||
            rows.map { it.text.trim() }.distinct().size != 3 ||
            !rows.last().hasCorroboratedConfidence || rows.last().bounds[3] !in 770..895
        ) return false
        val bottom = rows.last().bounds[3]
        if (blocks.any { b ->
                val m = b.historyMediaBoundaryObservation
                b.boundsNorm.size != 4 || b.boundsNorm[1] in (bottom + 1)..895 ||
                    (m != null && (m.status != HistoryMediaBoundaryStatus.NONE || m.hasUnexplainedContentBelowMedia))
            }) return false
        val ordered = rows.joinToString("") { VerifiedOperatorCommand.digest(it.text.trim()) }
        return VerifiedOperatorCommand.digest(ordered) == proof
    }

    const val MAX_MEDIA_SEQ_PROOFS = 4
    private val SYNTHETIC_MEDIA_SUMMARY_RE =
        Regex("""^客户发来消息：\[(视频号|视频|图片|动画表情|语音|音乐|链接|小程序|文件|位置|聊天记录|名片|直播)\]""")

    private val CHAT_TIME_DIVIDER_RE = Regex(
        "^(?:(?:凌晨|早上|上午|中午|下午|晚上)\\s*)?\\d{1,2}[:：]\\d{2}$|" +
            "^(?:昨天|前天|星期[一二三四五六日天]|周[一二三四五六日天]|\\d{4}年\\d{1,2}月\\d{1,2}日|\\d{1,2}月\\d{1,2}日)(?:\\s*(?:(?:凌晨|早上|上午|中午|下午|晚上)\\s*)?\\d{1,2}[:：]\\d{2})?$|" +
            "^\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}(?:\\s+(?:(?:凌晨|早上|上午|中午|下午|晚上)\\s*)?\\d{1,2}[:：]\\d{2})?$"
    )

    const val MAX_CHANNELS_EDGE_PROOFS = 2

    internal fun canonicalMediaText(text: String): String =
        VerifiedSendOcrPolicy.canonicalForCompare(text).replace('～', '~').replace('〜', '~')

    internal fun channelsEdgesDigest(headText: String, count: Int, footerText: String): String {
        val headDig = VerifiedOperatorCommand.digest(canonicalMediaText(headText))
        val footDig = VerifiedOperatorCommand.digest(canonicalMediaText(footerText))
        return VerifiedOperatorCommand.digest("$headDig:$count:$footDig")
    }

    /**
     * Reconstructs a multi-line boxed RIGHT_SELF anchor upward from [lastRightRawIdx].
     * Wide green self bubbles (near-symmetric left/right margins below the top avatar) can have
     * middle lines classified as AMBIGUOUS/CENTER_SYSTEM despite carrying bubble-container proof;
     * allowing adjacent boxed non-divider lines within [-8..40] permille gap and [130..885] x-band
     * remains strictly bound to the 256-bit cryptographic [mediaSelfProof].
     */
    internal fun matchJoinedSelfAnchor(
        items: List<WeChatChatBackfillVerifier.ParsedChatItem>,
        lastRightRawIdx: Int,
        mediaSelfProof: String?,
    ): Pair<Boolean, Int> {
        if (mediaSelfProof.isNullOrBlank() || lastRightRawIdx !in items.indices) return false to 0
        val selfAnchor = items[lastRightRawIdx]
        val right = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
        val left = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
        if (selfAnchor.isSystemNotice || selfAnchor.side != right ||
            !selfAnchor.hasBubbleContainerProof || selfAnchor.bounds.size != 4
        ) return false to 0
        var joinedSelf = selfAnchor.text
        var selfTopY = selfAnchor.bounds[1]
        if (VerifiedOperatorCommand.digest(canonicalMediaText(joinedSelf)) == mediaSelfProof) {
            return true to joinedSelf.length
        }
        for (span in 1..6) {
            val prevIdx = lastRightRawIdx - span
            if (prevIdx < 0) break
            val prev = items[prevIdx]
            if (prev.isSystemNotice || prev.side == left || !prev.hasBubbleContainerProof ||
                prev.bounds.size != 4 || selfTopY - prev.bounds[3] !in -8..40
            ) break
            if (prev.side != right) {
                if (CHAT_TIME_DIVIDER_RE.matches(prev.text.trim()) ||
                    prev.bounds[0] < 130 || prev.bounds[2] > 885
                ) break
            }
            joinedSelf = prev.text + joinedSelf
            selfTopY = prev.bounds[1]
            if (VerifiedOperatorCommand.digest(canonicalMediaText(joinedSelf)) == mediaSelfProof) {
                return true to joinedSelf.length
            }
        }
        return false to joinedSelf.length
    }

    /**
     * Read-only reconciliation proof when the server's latest confirmed inbound event is a
     * TouchLink synthetic rich-media summary (e.g. "客户发来消息：[视频号] ...") whose underlying
     * card OCR bubbles were already ingested in verified live chat after the last outgoing reply.
     * Binds to BOTH the visible preceding verified RIGHT_SELF anchor (current occurrence) AND exact
     * trailing sequence order, count, and multiplicity via SHA-256 sequence digests (or exact
     * head+count+creator-footer digest for multi-block Channels video cards), rejecting any
     * non-timestamp system notice (such as recall or new-message dividers) after the self anchor.
     * Never used to enqueue or synthesize any inbound event; strictly passive reconcile only.
     */
    fun confirmedSyntheticMediaTail(
        parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen,
        blocks: List<OcrLineBlock>,
        serverTail: String,
        mediaSummaryProof: String?,
        mediaSeqProofs: Set<String>,
        mediaSelfProof: String? = null,
        tailDigest: String? = null,
        mediaChannelsEdgeProofs: Set<String> = emptySet(),
    ): Boolean {
        val cleanSummary = serverTail.trim()
        val summaryMatches =
            VerifiedOperatorCommand.digest(cleanSummary) == mediaSummaryProof ||
                (!tailDigest.isNullOrBlank() &&
                    tailDigest == mediaSummaryProof &&
                    cleanSummary.codePointCount(0, cleanSummary.length) >= 160)
        if (mediaSummaryProof.isNullOrBlank() || mediaSeqProofs.isEmpty() || mediaSelfProof.isNullOrBlank() ||
            !SYNTHETIC_MEDIA_SUMMARY_RE.containsMatchIn(cleanSummary) ||
            !summaryMatches ||
            !parsed.ok || parsed.isGroupDetected || blocks.isEmpty() ||
            WeChatChatBackfillVerifier.hasNotAtBottomOcrEvidence(blocks)
        ) return false
        val left = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
        val right = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
        val ambiguous = WeChatChatBackfillVerifier.ChatBubbleSide.AMBIGUOUS
        val center = WeChatChatBackfillVerifier.ChatBubbleSide.CENTER_SYSTEM
        val lastRightRawIdx = parsed.items.indexOfLast { !it.isSystemNotice && it.side == right }
        if (lastRightRawIdx < 0) return false
        val (selfMatched, _) = matchJoinedSelfAnchor(parsed.items, lastRightRawIdx, mediaSelfProof)
        if (!selfMatched) return false
        val afterSelfAll = parsed.items.subList(lastRightRawIdx + 1, parsed.items.size)
        val trailingRaw = ArrayList<WeChatChatBackfillVerifier.ParsedChatItem>(afterSelfAll.size)
        for (item in afterSelfAll) {
            if (item.isSystemNotice || item.side == center) {
                if (!CHAT_TIME_DIVIDER_RE.matches(item.text.trim())) return false
                continue
            }
            trailingRaw.add(item)
        }
        if (trailingRaw.isEmpty()) return false
        var leftAvatar: WeChatChatBackfillVerifier.ParsedChatItem? = null
        val trailing = ArrayList<WeChatChatBackfillVerifier.ParsedChatItem>(trailingRaw.size)
        for (item in trailingRaw) {
            if (item.bounds.size != 4) return false
            if (item.side == ambiguous && leftAvatar == null && !item.hasBubbleContainerProof &&
                item.bounds[0] in 16..65 && item.bounds[2] in 100..142
            ) {
                leftAvatar = item
                continue
            }
            if (item.side != left || item.text.isBlank()) return false
            trailing.add(item)
        }
        if (trailing.isEmpty()) return false
        if (trailing.zipWithNext().any { (a, b) -> a.bounds[1] > b.bounds[1] }) return false
        val digests = trailing.map { VerifiedOperatorCommand.digest(canonicalMediaText(it.text)) }
        val sequenceDigest = VerifiedOperatorCommand.digest(digests.joinToString(""))
        val exactSeqMatched = sequenceDigest in mediaSeqProofs
        val channelsEdgeMatched = !exactSeqMatched &&
            mediaChannelsEdgeProofs.isNotEmpty() &&
            cleanSummary.startsWith("客户发来消息：[视频号]") &&
            trailing.size in 3..6 &&
            trailing.all { it.hasBubbleContainerProof && it.bounds[0] >= 120 && it.bounds[2] <= 620 } &&
            (trailing.last().bounds[3] - trailing.first().bounds[1]) in 80..280 &&
            trailing.zipWithNext().all { (a, b) ->
                (b.bounds[1] - a.bounds[3]) in -12..160 &&
                    minOf(a.bounds[2], b.bounds[2]) - maxOf(a.bounds[0], b.bounds[0]) >= 40
            } &&
            channelsEdgesDigest(trailing.first().text, trailing.size, trailing.last().text) in mediaChannelsEdgeProofs
        if (!exactSeqMatched && !channelsEdgeMatched) return false
        if (trailing.size == 1) {
            val sole = trailing[0]
            if (!sole.hasBubbleContainerProof || !sole.hasCorroboratedConfidence) return false
        } else {
            if (digests.toSet().size < 2 || trailing.none { it.hasBubbleContainerProof }) return false
        }
        val lastBottom = trailing.last().bounds[3]
        if (lastBottom !in 780..895) return false
        if (leftAvatar != null && leftAvatar.bounds[3] > lastBottom + 15) return false
        var sawVerifiedMediaCoverage = false
        for (block in blocks) {
            val box = block.boundsNorm
            if (box.size != 4) return false
            val media = block.historyMediaBoundaryObservation
            if (media != null) {
                val explicitCardCovered =
                    media.status == HistoryMediaBoundaryStatus.UNIQUE_COMPLETE &&
                        media.candidateCount == 1 &&
                        media.hasInputBarStructure &&
                        !media.hasUnexplainedContentBelowMedia &&
                        media.hasNeutralBottomWhitespace &&
                        media.mediaBoundsNorm.size == 4 &&
                        media.mediaBoundsNorm[3] <= lastBottom + 20
                val inputTopNorm = if (media.frameHeightPx > 0 && media.inputBarTopPx > 0) {
                    (media.inputBarTopPx * 1000) / media.frameHeightPx
                } else {
                    -1
                }
                val boxedFlushToInputBar =
                    media.status == HistoryMediaBoundaryStatus.NONE &&
                        media.candidateCount == 0 &&
                        media.hasInputBarStructure &&
                        !media.hasUnexplainedContentBelowMedia &&
                        media.hasNeutralBottomWhitespace &&
                        trailing.all { it.hasBubbleContainerProof } &&
                        lastBottom in 865..895 &&
                        inputTopNorm in lastBottom..(lastBottom + 35)
                if (explicitCardCovered || boxedFlushToInputBar) {
                    sawVerifiedMediaCoverage = true
                } else {
                    return false
                }
            }
            if (box[1] in (lastBottom + 1)..895) return false
        }
        return sawVerifiedMediaCoverage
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

    fun canReturnFromIdleLaunch(now: Long, launch: Long, primary: Boolean?, ime: Boolean): Boolean =
        launch > 0L && now - launch in 0L..12_000L && primary == true && !ime

    // A generic launcher intent can show ColorOS's dual-app chooser. Only try the
    // specific notification first when starting from the launcher or our own UI.
    fun openFromIdle(
        windows: List<String>, ownPackage: String, homePackage: String?, eligible: Boolean,
        openNotification: () -> Boolean, launchHome: () -> Unit,
    ): Boolean {
        if (!idleForeground(windows, ownPackage, homePackage)) return false
        if (eligible && openNotification()) return true
        launchHome()
        return false
    }

    fun matchesNotificationIntent(
        now: Long, posted: Long, expectedPost: Long, creator: String?, primaryCreator: Boolean,
    ) = posted > 0L && posted == expectedPost && now - posted in 0L..45_000L &&
        primaryCreator && creator == WECHAT_PACKAGE

    fun idleForeground(windows: List<String>, ownPackage: String, homePackage: String?) =
        windows.size == 1 &&
            (windows.single() == ownPackage || (!homePackage.isNullOrBlank() && windows.single() == homePackage))

    fun canStartIdleScan(
        windows: List<String>, ownPackage: String, homePackage: String?, idleMs: Long, managed: Boolean,
    ): Boolean = managed && idleMs >= 60_000L && idleForeground(windows, ownPackage, homePackage)

    fun acceptWake(now: Long, posted: Long, primary: Boolean?, user: Int?, group: Boolean?): Boolean =
        primary == true && user == 0 && group != true && posted > 0L && freshWake(now, posted)

    // Contrast OCR on a text-heavy chat with a video card can take 7–9 seconds
    // on the duty phone. Keep this separate from fast navigation or send timeouts.
    const val PATROL_OCR_MS = 12_000L

    fun usableScan(
        requestedWindow: Int, capturedWindow: Int, focusedWindow: Int?,
        bindingCurrent: Boolean, stopped: Boolean,
    ): Boolean = requestedWindow > 0 && requestedWindow == capturedWindow &&
        capturedWindow == focusedWindow && bindingCurrent && !stopped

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
    fun hasUnresolvedVisitFor(stableContactId: String): Boolean =
        active && stableContactId.trim() in unresolvedVisits

    @Synchronized
    fun resetAttemptsForContact(stableContactId: String) {
        val sid = stableContactId.trim()
        if (!active || sid.isEmpty()) return
        attemptsById.remove(sid)
        lastAttemptAtMsById.remove(sid)
    }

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
        hasLiveInbound: Boolean = false,
        currentCustomerId: String? = null,
    ): String? {
        if (!active || expectedIds.isEmpty()) return null
        val hardCap = maxAttemptsPerEpoch + 3
        // Only change visit order. Never insert a contact or skip its cooldown.
        val ordered = if (currentCustomerId == null) expectedIds
            else expectedIds.sortedByDescending { it == currentCustomerId }
        for (raw in ordered) {
            val sid = raw.trim()
            if (sid.isEmpty() || sid in reconciledIds) continue
            val attempts = attemptsById[sid] ?: 0
            if (attempts >= hardCap) continue
            val lastAt = lastAttemptAtMsById[sid] ?: 0L
            val cooldown = when {
                attempts < maxAttemptsPerEpoch -> retryCooldownMs
                // A proven incoming turn has a 15-minute reply window. Leave
                // room for navigation, OCR and generation within the same cap.
                hasLiveInbound && attempts == maxAttemptsPerEpoch -> maxOf(60_000L, retryCooldownMs)
                hasLiveInbound && attempts == maxAttemptsPerEpoch + 1 -> maxOf(120_000L, retryCooldownMs)
                hasLiveInbound -> maxOf(180_000L, retryCooldownMs)
                attempts == maxAttemptsPerEpoch -> maxOf(120_000L, retryCooldownMs)
                attempts == maxAttemptsPerEpoch + 1 -> maxOf(300_000L, retryCooldownMs)
                else -> maxOf(900_000L, retryCooldownMs)
            }
            if (lastAt > 0L && nowMs >= lastAt && nowMs - lastAt < cooldown) continue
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

internal object PatrolMediaDedup {
    private val CLOCK_LINE_RE = Regex("""^(?:凌晨|早上|上午|中午|下午|晚上)?\s*\d{1,2}:\d{2}$""")

    fun screenContentDigest(
        visibleBubbles: List<WeChatChatBackfillVerifier.ParsedChatItem>,
        blocks: List<OcrLineBlock>,
    ): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        fun feed(tag: String, value: String) {
            val bytes = "$tag:$value\n".toByteArray(Charsets.UTF_8)
            md.update(bytes)
        }
        for (item in visibleBubbles) {
            val norm = WeChatOcrChatNavigator.normalizeBubbleKey(item.text)
            if (norm.isNotEmpty()) {
                feed("b", "${item.side.name}:${item.msgType}:$norm")
            }
        }
        val bodyBlocks = blocks.filter { b ->
            if (b.boundsNorm.size != 4) return@filter false
            val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
            val t = b.text.trim()
            t.isNotEmpty() && cy in 135..885 && !CLOCK_LINE_RE.matches(t)
        }.sortedWith(compareBy<OcrLineBlock> { it.boundsNorm[1] }.thenBy { it.boundsNorm[0] })
        for (blk in bodyBlocks) {
            val norm = WeChatOcrChatNavigator.normalizeBubbleKey(blk.text)
            if (norm.isNotEmpty()) {
                feed("o", "${blk.provenBubbleSide}:$norm")
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun mediaTriggerKey(
        richMediaHint: String,
        hasFreshNotif: Boolean,
        notifPostMs: Long,
        homeTriggerAtMs: Long,
        homeUnreadCount: Int,
        screenDigest: String,
    ): String {
        val normHint = WeChatOcrChatNavigator.normalizeBubbleKey(richMediaHint)
        return if (hasFreshNotif && notifPostMs > 0L) {
            "notif:$notifPostMs:$normHint"
        } else {
            "home:$homeTriggerAtMs:$homeUnreadCount:$normHint:${screenDigest.take(16)}"
        }
    }

    fun mediaDedupeNonce(
        hasFreshNotif: Boolean,
        notifPostMs: Long,
        homeTriggerAtMs: Long,
        homeUnreadCount: Int,
        screenDigest: String,
    ): String = if (hasFreshNotif && notifPostMs > 0L) {
        "notif_$notifPostMs"
    } else {
        "home_${homeTriggerAtMs}_${homeUnreadCount}_${screenDigest.take(8)}"
    }

    fun shouldSynthesizeRichMedia(
        richMediaHint: String,
        hasFreshNotif: Boolean,
        notifPostMs: Long,
        hasUnreadHomeEvidence: Boolean,
        homeTriggerAtMs: Long,
        triggerKey: String,
        lastTriggerKey: String?,
    ): Boolean {
        if (richMediaHint.isBlank()) return false
        val validNotif = hasFreshNotif && notifPostMs > 0L
        val validHome = hasUnreadHomeEvidence && homeTriggerAtMs > 0L
        if (!validNotif && !validHome) return false
        if (!lastTriggerKey.isNullOrBlank() && lastTriggerKey == triggerKey) return false
        return true
    }
}
