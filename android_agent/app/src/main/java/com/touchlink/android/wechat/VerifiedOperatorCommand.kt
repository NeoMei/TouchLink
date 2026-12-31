package com.touchlink.android.wechat

import java.security.MessageDigest

/**
 * Productized operator short-code command parser, dual-OCR corroboration/rescue selector,
 * and cross-session customer reply staging state.
 */
internal object VerifiedOperatorCommand {
    enum class Kind(val wire: String) {
        TAKEOVER("takeover"),
        HISTORY("history"),
        REPLY("reply"),
        RELEASE("release"),
    }

    data class ParsedCommand(
        val kind: Kind,
        val handleCode: String,
        val canonicalText: String,
        val replyBody: String = "",
        val page: Int = 1,
    ) {
        fun expectedDigitGroups(): List<String> = when {
            kind == Kind.HISTORY && page > 1 -> listOf(handleCode, page.toString())
            else -> listOf(handleCode)
        }

        fun redactedSummary(rescuedBySecondary: Boolean = false): String {
            val suffix = if (rescuedBySecondary) "（副引擎纠错）" else ""
            return when (kind) {
                Kind.TAKEOVER -> "接管 $handleCode$suffix"
                Kind.HISTORY -> if (page > 1) "记录 $handleCode 第${page}页$suffix" else "记录 $handleCode$suffix"
                Kind.RELEASE -> "交还 $handleCode$suffix"
                Kind.REPLY -> {
                    val charCount = replyBody.codePointCount(0, replyBody.length)
                    "代回 $handleCode（${charCount}字）"
                }
            }
        }
    }

    sealed interface CandidateResult {
        data class Ready(
            val command: ParsedCommand,
            val effectiveLine: OcrLineBlock,
            val rescuedBySecondary: Boolean,
        ) : CandidateResult

        data class Conflict(
            val errorCode: String,
            val reasonZh: String,
        ) : CandidateResult

        data class Rejected(
            val errorCode: String,
            val reasonZh: String,
        ) : CandidateResult
    }

    data class StagedManagerCommand(
        val command: ParsedCommand,
        val message: LiveInboundMessage,
        val managerVerificationId: String,
        val rescuedBySecondary: Boolean,
        val stagedAtMs: Long,
        val expiresAtMs: Long,
    ) {
        fun isAlive(nowMs: Long): Boolean = nowMs in stagedAtMs until expiresAtMs
    }

    fun digest(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    internal fun normalizeOperatorCommandInput(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                in '０'..'９' -> sb.append(('0'.code + (ch.code - '０'.code)).toChar())
                '［' -> sb.append('[')
                '］' -> sb.append(']')
                '還' -> sb.append('还')
                '錄', '録' -> sb.append('录')
                '記' -> sb.append('记')
                '紀' -> sb.append('纪')
                '綁' -> sb.append('绑')
                '頁' -> sb.append('页')
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    // OCR may omit the spaces separating Chinese command words and the short code.
    // Never guess digits, punctuation, or the reply body.
    fun parse(text: String): ParsedCommand? {
        val rawTrimmed = text.trim()
        if (rawTrimmed.isEmpty() || rawTrimmed.any { it.isISOControl() && it != '\n' && it != '\r' }) return null
        val norm = normalizeOperatorCommandInput(rawTrimmed)
        Regex("""(接管|交还)[\s\u3000]*(\d{1,6})[\s\u3000。.！!]*""").matchEntire(norm)?.let { m ->
            val verb = m.groupValues[1]
            val code = m.groupValues[2]
            val kind = if (verb == "接管") Kind.TAKEOVER else Kind.RELEASE
            return ParsedCommand(
                kind = kind,
                handleCode = code,
                canonicalText = "$verb $code",
            )
        }
        Regex("""(?:记录|纪录)[\s\u3000]*(\d{1,6})(?:[\s\u3000]+(?:第)?(\d{1,4})页?)?[\s\u3000。.！!]*""").matchEntire(norm)?.let { m ->
            val code = m.groupValues[1]
            val rawPage = m.groupValues[2]
            val pageNum = if (rawPage.isEmpty()) 1 else rawPage.toIntOrNull()?.takeIf { it >= 1 } ?: return null
            val canonical = if (rawPage.isEmpty()) "记录 $code" else "记录 $code $pageNum"
            return ParsedCommand(
                kind = Kind.HISTORY,
                handleCode = code,
                canonicalText = canonical,
                page = pageNum,
            )
        }
        // Extract replyBody from original rawTrimmed so Traditional/full-width chars and newlines inside customer reply body stay intact!
        Regex("""回[\s\u3000]*([0-9０-９]{1,6})(?:[ \u3000]*[,，:：、][ \u3000]*| +|(?=[一-鿿]))(.{1,160})""", RegexOption.DOT_MATCHES_ALL).matchEntire(rawTrimmed)?.let { m ->
            val code = normalizeOperatorCommandInput(m.groupValues[1])
            val body = m.groupValues[2]
            return ParsedCommand(
                kind = Kind.REPLY,
                handleCode = code,
                canonicalText = "回 $code $body",
                replyBody = body,
            )
        }
        return null
    }

    fun canonical(text: String): String? = parse(text)?.canonicalText

    fun corroborated(line: OcrLineBlock): Boolean {
        if (line.confidence !in 0.50f..1f || line.secondaryConfidence !in 0.95f..1f) return false
        val primary = canonical(line.text) ?: return false
        return primary == canonical(line.secondaryText)
    }

    /**
     * Productized dual-OCR candidate extractor without host precomputed digests:
     * - Corroborates matching primary ML Kit + secondary PP-OCRv4 readings.
     * - Allows >=0.95 secondary PP-OCRv4 to rescue short command verb misreads (接管/记录/交还)
     *   ONLY when primary confidence is below standalone high-confidence threshold AND digit groups match.
     * - Never guesses or rescues a missing/conflicting `回 <短号> <正文>` reply body.
     * - Fails closed with `Conflict` whenever primary and secondary disagree on digits, command, or reply body.
     */
    fun extractCandidate(line: OcrLineBlock): CandidateResult {
        val primary = parse(line.text)
        val hasSecondary = line.secondaryText.isNotBlank() && line.secondaryConfidence >= 0.80f
        val secondary = if (hasSecondary) parse(line.secondaryText) else null

        if (primary != null && secondary != null) {
            if (primary.canonicalText != secondary.canonicalText) {
                return CandidateResult.Conflict(
                    errorCode = "OCR_DUAL_ENGINE_CONFLICT",
                    reasonZh = "主副识字引擎结果不一致，已阻断自动执行，请重新点击「识字」核对",
                )
            }
            if (line.confidence !in 0.50f..1.0f && !WeChatChatBackfillVerifier.hasValidHighConfidence(line.confidence)) {
                return CandidateResult.Rejected(
                    errorCode = "OCR_LOW_CONFIDENCE",
                    reasonZh = "经理指令识字置信度不足，请重新点击「识字」",
                )
            }
            return CandidateResult.Ready(
                command = primary,
                effectiveLine = line,
                rescuedBySecondary = false,
            )
        }

        if (primary != null && secondary == null) {
            if (hasSecondary) {
                val secDigits = Regex("[0-9]+").findAll(line.secondaryText).map { it.value }.toList()
                if (secDigits.isNotEmpty() && secDigits != primary.expectedDigitGroups()) {
                    return CandidateResult.Conflict(
                        errorCode = "OCR_DIGIT_CONFLICT",
                        reasonZh = "短号数字主副识字不一致，已阻断执行，请重新点击「识字」",
                    )
                }
                if (primary.kind == Kind.REPLY && line.secondaryConfidence >= 0.90f) {
                    return CandidateResult.Conflict(
                        errorCode = "OCR_REPLY_BODY_CONFLICT",
                        reasonZh = "代回正文主副识字不一致，为防错发已阻断，请重新点击「识字」",
                    )
                }
            }
            if (!WeChatChatBackfillVerifier.hasValidHighConfidence(line.confidence)) {
                return CandidateResult.Rejected(
                    errorCode = "OCR_LOW_CONFIDENCE",
                    reasonZh = "经理指令识字置信度不足，请重新点击「识字」",
                )
            }
            return CandidateResult.Ready(
                command = primary,
                effectiveLine = line,
                rescuedBySecondary = false,
            )
        }

        if (primary == null && secondary != null) {
            if (secondary.kind == Kind.REPLY) {
                return CandidateResult.Conflict(
                    errorCode = "OCR_REPLY_PRIMARY_UNREADABLE",
                    reasonZh = "代回指令主引擎未能完整识别，禁止猜测正文，请重新点击「识字」",
                )
            }
            val priDigits = Regex("[0-9]+").findAll(line.text).map { it.value }.toList()
            if (priDigits != secondary.expectedDigitGroups()) {
                return CandidateResult.Conflict(
                    errorCode = "OCR_DIGIT_CONFLICT",
                    reasonZh = "短号数字主副识字不一致，已阻断执行，请重新点击「识字」",
                )
            }
            if (line.secondaryConfidence !in 0.95f..1.0f ||
                line.confidence !in 0.01f..1.0f ||
                WeChatChatBackfillVerifier.hasValidHighConfidence(line.confidence)
            ) {
                return CandidateResult.Conflict(
                    errorCode = "OCR_VERB_UNCORROBORATED",
                    reasonZh = "指令动词主副识字不一致，请重新点击「识字」确认",
                )
            }
            val swapped = line.copy(
                text = line.secondaryText,
                confidence = line.secondaryConfidence,
                secondaryText = line.text,
                secondaryConfidence = line.confidence,
                anchorPrimaryText = line.secondaryText,
            )
            return CandidateResult.Ready(
                command = secondary,
                effectiveLine = swapped,
                rescuedBySecondary = true,
            )
        }

        return CandidateResult.Rejected(
            errorCode = "NOT_OPERATOR_COMMAND",
            reasonZh = "最新左气泡不是有效经理短号指令（支持：接管/记录/回/交还 + 短号）",
        )
    }

    fun confirmed(raw: String, managerId: String, customerId: String, expected: String): String? {
        val text = canonical(raw) ?: return null
        if (managerId.isBlank() || customerId.isBlank() || managerId == customerId) return null
        return text.takeIf { digest("$managerId|$customerId|$it") == expected }
    }

    // Compatibility helper kept for existing digest-bound tests; never fills a missing reply body.
    fun selectReading(line: OcrLineBlock, manager: String, customer: String, expected: String): OcrLineBlock {
        if (line.secondaryConfidence !in 0.95f..1f || line.confidence !in 0.01f..1f) return line
        if (confirmed(line.text, manager, customer, expected) != null) return line
        if (WeChatChatBackfillVerifier.hasValidHighConfidence(line.confidence)) return line
        val secondary = confirmed(line.secondaryText, manager, customer, expected) ?: return line
        val digits = Regex("[0-9]+").find(line.text)?.value ?: return line
        if (digits != secondary.split(" ")[1]) return line
        return line.copy(
            text = line.secondaryText,
            confidence = line.secondaryConfidence,
            secondaryText = line.text,
            secondaryConfidence = line.confidence,
            anchorPrimaryText = line.secondaryText,
        )
    }

    private val SYSTEM_RECEIPT_PREFIX_RE = Regex("""^\s*\[(\d{1,6})\]\s*""")
    // Session lifecycle boundary receipts stop ALL backward scanning (preventing replay of historical 接管/交还 above session start/end).
    private val SESSION_BOUNDARY_RECEIPT_RE = Regex(
        """^\s*\[\d{1,6}\]\s*(?:已接管|已交还|已作废|已过期|尚未接管|不可交还|未指定|.*已处于.{0,12}人工接管)""",
    )
    // Mid-session receipts (customer follow-ups or reply delivery receipts) bound bare-text StickyReply
    // so an already-receipted reply is not re-sent, while still allowing explicit commands (`交还 003` / `记录 003`)
    // typed just before a late delivery receipt arrived to be scanned and executed!
    private val MID_SESSION_RECEIPT_RE = Regex(
        """^\s*\[\d{1,6}\]\s*(?:.*新消息|.*追问|正文已在客服微信界面显示|已受理经理回复|已发给|已转达|已发送|已记录)""",
    )
    private val ACTIVE_TAKEOVER_RECEIPT_RE = Regex(
        """^\s*\[(\d{1,6})\]\s*(?:已接管|.*已处于.{0,12}人工接管|.*新消息|.*追问|已受理经理回复|正文已在客服微信界面显示|已发给|已转达|已发送|已记录)""",
    )
    private val CLOSED_TAKEOVER_RECEIPT_RE = Regex(
        """^\s*\[\d{1,6}\]\s*(?:已交还|已作废|已过期|尚未接管|不可交还|未指定)""",
    )
    // Block malformed command-like prefixes (including Traditional variants), while allowing normal conversational
    // sentences starting with "回复..." / "回来..." that are NOT followed by a handle number!
    private val COMMAND_VERB_PREFIX_RE = Regex(
        """^\s*(?:接管|交还|记录|纪录|绑定|回(?:[\s\u3000,，:：、]*\d|$))""",
    )
    private val RECEIPT_TAIL_ECHO_RE = Regex(
        """(?:已[读讀]回[执執]|非客[户戶]已|客服微信界面[显顯]示|已[处處]于.{0,12}人工接管|已取消排[队隊]AI|智能体可恢复接待|已受理[经經]理回[复復]|禁止自[动動]重[发發])""",
    )

    fun isLikelyReceiptEchoText(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        return RECEIPT_TAIL_ECHO_RE.containsMatchIn(t)
    }

    sealed interface PendingEntry {
        val index: Int
        val canonicalText: String
        val summaryLabel: String

        data class Command(
            override val index: Int,
            val parsed: ParsedCommand,
        ) : PendingEntry {
            override val canonicalText: String get() = parsed.canonicalText
            override val summaryLabel: String get() = parsed.redactedSummary(false)
        }

        data class StickyReply(
            override val index: Int,
            val text: String,
            val expectedHandleCode: String = "",
        ) : PendingEntry {
            override val canonicalText: String get() = text
            override val summaryLabel: String get() = "直发回复（${text.codePointCount(0, text.length)}字）"
        }
    }

    fun isSystemReceiptText(text: String): Boolean =
        SYSTEM_RECEIPT_PREFIX_RE.containsMatchIn(normalizeOperatorCommandInput(text))

    fun extractStickyActiveHandleCode(visible: List<WeChatChatBackfillVerifier.ParsedChatItem>): String? {
        var recentHandle: String? = null
        for (i in visible.lastIndex downTo 0) {
            val item = visible[i]
            if (item.side != WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF) continue
            val t = normalizeOperatorCommandInput(item.text)
            if (CLOSED_TAKEOVER_RECEIPT_RE.containsMatchIn(t) || t.contains("等待接管")) return null
            val code = ACTIVE_TAKEOVER_RECEIPT_RE.find(t)?.groupValues?.get(1) ?: continue
            // A delivery receipt may arrive after release or after a different takeover.
            if (recentHandle != null && recentHandle != code) return null
            if (SESSION_BOUNDARY_RECEIPT_RE.containsMatchIn(t)) return code
            recentHandle = code
        }
        return recentHandle
    }

    fun submissionDigest(subscription: String, binding: Int?, anchor: String, text: String, stickyHandle: String): String {
        val scope = if (stickyHandle.isBlank()) "" else "sticky:$stickyHandle|"
        return digest("$subscription|$binding|$scope${anchor.trim()}|$text")
    }

    fun isStickyTakeoverActive(visible: List<WeChatChatBackfillVerifier.ParsedChatItem>): Boolean =
        extractStickyActiveHandleCode(visible) != null

    /**
     * Selects the oldest unexecuted operator command or (when a live `[NNN] 已接管` receipt is the
     * latest receipt on screen) a sticky bare-text reply among trailing LEFT_INBOUND bubbles.
     * Stops strictly at `[NNN] 已接管` / `[NNN] 已交还` session boundary receipts and any non-receipt RIGHT_SELF bubble
     * so historical `接管` bubbles above a receipt are never re-scanned or replayed, while explicit `交还 NNN` / `记录 NNN`
     * commands typed right before an async reply receipt (`正文已在客服微信界面显示`) are never stranded.
     */
    fun selectPendingOperatorEntry(
        visible: List<WeChatChatBackfillVerifier.ParsedChatItem>,
        maxLookback: Int = 6,
        allowStickyReply: Boolean = false,
        isAlreadySubmitted: (anchorText: String, canonicalText: String) -> Boolean,
    ): PendingEntry? {
        if (visible.size < 2) return null
        val leftIndices = ArrayList<Int>()
        var latestMidSessionReceiptIdx = -1
        var boundaryHandle: String? = null
        var idx = visible.lastIndex
        var seen = 0
        while (idx >= 1 && seen < maxLookback) {
            val item = visible[idx]
            seen++
            when (item.side) {
                WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND -> leftIndices.add(idx)
                WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF -> {
                    val normRight = normalizeOperatorCommandInput(item.text)
                    if (SESSION_BOUNDARY_RECEIPT_RE.containsMatchIn(normRight) || normRight.contains("等待接管")) {
                        boundaryHandle = ACTIVE_TAKEOVER_RECEIPT_RE.find(normRight)?.groupValues?.get(1)
                        break
                    }
                    if (!isSystemReceiptText(normRight)) break
                    if (latestMidSessionReceiptIdx < 0 && MID_SESSION_RECEIPT_RE.containsMatchIn(normRight)) {
                        latestMidSessionReceiptIdx = idx
                    }
                }
                else -> break
            }
            idx--
        }
        val activeStickyHandle = if (allowStickyReply) extractStickyActiveHandleCode(visible) else null
        if (idx == 0 && visible.first().side == WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF) {
            val first = normalizeOperatorCommandInput(visible.first().text)
            if (SESSION_BOUNDARY_RECEIPT_RE.containsMatchIn(first)) {
                boundaryHandle = ACTIVE_TAKEOVER_RECEIPT_RE.find(first)?.groupValues?.get(1)
            }
        }
        val stickyEnabled = activeStickyHandle != null && (boundaryHandle == null || activeStickyHandle == boundaryHandle)
        var hasSubmittedSticky = false
        for (candIdx in leftIndices.asReversed()) {
            val rawText = visible[candIdx].text.trim()
            val normText = normalizeOperatorCommandInput(rawText)
            val anchorText = visible[candIdx - 1].text.trim()
            val parsed = parse(rawText)
            if (parsed != null) {
                if (!isAlreadySubmitted(anchorText, parsed.canonicalText)) {
                    return PendingEntry.Command(candIdx, parsed)
                }
                continue
            }
            if (stickyEnabled &&
                rawText.isNotEmpty() &&
                !COMMAND_VERB_PREFIX_RE.containsMatchIn(normText) &&
                !isLikelyReceiptEchoText(rawText)
            ) {
                if (isAlreadySubmitted(anchorText, rawText)) {
                    hasSubmittedSticky = true
                } else if (candIdx > latestMidSessionReceiptIdx || hasSubmittedSticky) {
                    // A delayed receipt can belong to an earlier submitted reply. Without
                    // a submission record keep the conservative cold-start boundary.
                    return PendingEntry.StickyReply(
                        index = candIdx,
                        text = rawText,
                        expectedHandleCode = activeStickyHandle.orEmpty(),
                    )
                }
            }
        }
        return null
    }

    fun selectPendingOperatorCommandIndex(
        visible: List<WeChatChatBackfillVerifier.ParsedChatItem>,
        maxLookback: Int = 6,
        isAlreadySubmitted: (anchorText: String, parsed: ParsedCommand) -> Boolean,
    ): Int? {
        val entry = selectPendingOperatorEntry(
            visible = visible,
            maxLookback = maxLookback,
            allowStickyReply = false,
            isAlreadySubmitted = { anchorText, canonicalText ->
                val cmd = parse(canonicalText) ?: return@selectPendingOperatorEntry true
                isAlreadySubmitted(anchorText, cmd)
            },
        )
        return (entry as? PendingEntry.Command)?.index
    }

    data class Pending(
        val message: LiveInboundMessage,
        val customerId: String,
        val expires: Long,
        val handleCode: String = "",
        val customerDisplayName: String = "",
        val takeoverVersion: Int = 0,
        val replyCharCount: Int = 0,
    ) {
        fun isAlive(now: Long): Boolean = now in message.occurredAtMs until expires

        fun matches(contact: VerifiedContactSession, now: Long): Boolean =
            now in message.occurredAtMs until expires &&
                !contact.isServerReceiptExpired(now) && contact.serverVerificationId.isNotBlank() &&
                contact.primaryWechatId == message.verifiedWechatId && contact.cloneSlot == "primary" &&
                contact.androidUserId == 0 && contact.subscriptionId == message.subscriptionId &&
                contact.bindingVersion == message.bindingVersion && contact.role == ContactVerificationRole.CUSTOMER &&
                contact.stableContactId == customerId && contact.verifiedAtMs >= message.occurredAtMs
    }
}
