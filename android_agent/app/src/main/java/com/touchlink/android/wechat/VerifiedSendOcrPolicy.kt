package com.touchlink.android.wechat

/**
 * Pure Kotlin policy helpers for controlled OCR private-chat send.
 * Must not reference android.util.Log, Context, or other Android framework runtime classes.
 */
internal object VerifiedSendOcrPolicy {
    const val EXACT_INPUT_TTL_MS: Long = 60_000L
    const val CONFIRMED_BUBBLE_TTL_MS: Long = 15_000L
    const val POST_SEND_PENDING_TTL_MS: Long = 15_000L
    const val PROFILE_RECHECK_BUDGET_MS: Long = 26_000L

    data class ExactInputCache(
        val stableContactId: String,
        val serverVerificationId: String,
        val windowId: Int,
        val text: String,
        val verifiedAtMs: Long,
        val surroundProven: Boolean = false,
        val session: VerifiedContactSession? = null,
    )

    data class ConfirmedBubbleCredential(
        val stableContactId: String,
        val serverVerificationId: String,
        val windowId: Int,
        val text: String,
        val boundsNorm: IntArray,
        val createdAtMs: Long,
    )

    data class PendingPostSendVerification(
        val stableContactId: String,
        val serverVerificationId: String,
        val windowId: Int,
        val replyText: String,
        val baselineBottomBounds: IntArray?,
        val baselineBottomText: String,
        val baselineMatchCount: Int,
        val createdAtMs: Long,
        val session: VerifiedContactSession? = null,
    )

    data class BubbleGroupView(val text: String, val bounds: IntArray)

    fun canonicalForCompare(raw: String): String {
        var s = raw.replace("\n", "").replace(" ", "").replace("\t", "").replace("\r", "")
        val map = mapOf(
            '，' to ',', '。' to '.', '！' to '!', '？' to '?', '：' to ':', '；' to ';',
            '（' to '(', '）' to ')', '【' to '[', '】' to ']', '、' to ',',
        )
        s = buildString { for (c in s) append(map[c] ?: c) }
        return s
    }

    private fun alnumCjkOnly(raw: String): String {
        val sb = StringBuilder()
        for (ch in canonicalForCompare(raw)) {
            if (ch.isLetterOrDigit() || ch.code in 0x4E00..0x9FFF) sb.append(ch)
        }
        return sb.toString()
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }

    private val ALNUM_SPACED_HYPHEN_RE = Regex("""(?<=[A-Za-z0-9])\s*-\s*(?=[A-Za-z0-9])""")
    // Never treat Chinese/ASCII sentence comma before digits ("好的，100元" -> "好的,100元") as a standalone decimal token;
    // keep internal number separators (1,000 / 10.50), leading decimals (.50), unary signs (+/- before digits), currency, and %.
    private val criticalToken = Regex(
        """[A-Za-z0-9]+(?:[.,:/_\-][A-Za-z0-9]+)*|[+\-](?=\s*(?:[¥$€£]\s*)?(?:\d|\.\s*\d))|[¥$€£%‰]|(?<![A-Za-z0-9])\.(?=\s*\d)""",
    )

    fun criticalTokens(raw: String): List<String> {
        val normalized = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFKC)
            .replace('−', '-')
            .let { ALNUM_SPACED_HYPHEN_RE.replace(it, "-") }
        return criticalToken.findAll(normalized).map { it.value }.toList()
    }

    fun sameSession(expected: VerifiedContactSession, live: VerifiedContactSession?): Boolean =
        live != null && expected.windowId > 0 && expected.windowId == live.windowId &&
            expected.stableContactId == live.stableContactId && expected.verificationId == live.verificationId &&
            expected.serverVerificationId.isNotBlank() && expected.serverVerificationId == live.serverVerificationId &&
            expected.subscriptionId == live.subscriptionId && expected.bindingVersion == live.bindingVersion &&
            expected.primaryWechatId == live.primaryWechatId && expected.role == live.role

    private val DIGIT_SEQ_RE = Regex("""\d+(?:\.\d+)?""")
    // Preserve order too: "一百二十" and "二百一十" have identical character counts.
    fun criticalHan(raw: String): String = raw.filter { it in "不无未非勿零一二三四五六七八九十百千万亿两" }

    /**
     * Strict-but-OCR-tolerant text equivalence. Never uses substring/prefix containment.
     * Short strings (<4 alnum/CJK chars) require exact normalized equality.
     * All numeric tokens and negation markers must match identically.
     */
    fun inputTextSufficientlyMatches(actual: String, expected: String): Boolean {
        if (actual.isBlank() || expected.isBlank()) return false
        if (criticalTokens(actual) != criticalTokens(expected)) return false
        val ca = canonicalForCompare(actual)
        val cb = canonicalForCompare(expected)
        if (ca == cb) return true
        val digitsA = DIGIT_SEQ_RE.findAll(ca).map { it.value }.toList()
        val digitsB = DIGIT_SEQ_RE.findAll(cb).map { it.value }.toList()
        if (digitsA != digitsB) return false
        if (criticalHan(ca) != criticalHan(cb)) return false
        val a = alnumCjkOnly(actual)
        val b = alnumCjkOnly(expected)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        if (b.length < 4) return false
        val maxAllowedDiff = maxOf(2, (b.length * 0.12f).toInt())
        if (kotlin.math.abs(a.length - b.length) > maxAllowedDiff) return false
        val maxLen = maxOf(a.length, b.length)
        val ratio = 1.0 - levenshtein(a, b).toDouble() / maxLen.toDouble()
        return ratio >= 0.90
    }

    /**
     * When WeChat's EditText scrolls older lines above the viewport for a long/multi-line reply
     * (after A11Y_IME commit was ALREADY proven by exact surrounding text), verify that the visible
     * bottom lines cleanly match the trailing suffix of [expected] with identical critical tokens/negations.
     */
    fun scrolledMultiLineSuffixMatches(actual: String, expected: String): Boolean {
        if (actual.isBlank() || expected.isBlank()) return false
        if (expected.length < 48 && !expected.contains('\n')) return false
        val a = alnumCjkOnly(actual)
        val b = alnumCjkOnly(expected)
        if (a.length < 14 || a.length >= b.length) return false
        val suffix = b.takeLast(a.length)
        if (criticalHan(a) != criticalHan(suffix)) return false
        val maxAllowedDiff = maxOf(2, (a.length * 0.12f).toInt())
        val dist = levenshtein(a, suffix)
        if (dist > maxAllowedDiff) return false
        val rawSuffixStart = (expected.length - (actual.length + 12)).coerceAtLeast(0)
        val rawSuffix = expected.substring(rawSuffixStart)
        val actualTokens = criticalTokens(actual)
        if (actualTokens.isNotEmpty()) {
            val expectedSuffixTokens = criticalTokens(rawSuffix)
            if (!actualTokens.all { it in expectedSuffixTokens }) return false
        }
        return true
    }

    fun rightBubbleMatchesText(ocrGroupText: String, expectedReply: String): Boolean {
        return inputTextSufficientlyMatches(ocrGroupText, expectedReply)
    }

    fun hasGroupTitleMarker(title: String): Boolean {
        val t = title.trim()
        if (t.isEmpty()) return false
        if (Regex("""[（(]\s*\d+\s*[）)]$""").containsMatchIn(t)) return true
        if (t.contains("群聊") || t.contains("群成员") || t.contains("人已加入群")) return true
        return false
    }

    fun isRightBubbleGroup(bounds: IntArray): Boolean {
        if (bounds.size != 4) return false
        val cy = (bounds[1] + bounds[3]) / 2
        return cy in 135..955 && (bounds[0] >= 380 || (bounds[0] + bounds[2]) / 2 >= 480)
    }

    fun matchingRightBubbles(groups: List<BubbleGroupView>, expectedReply: String): List<BubbleGroupView> {
        return groups.filter { isRightBubbleGroup(it.bounds) && rightBubbleMatchesText(it.text, expectedReply) }
            .sortedBy { it.bounds[3] }
    }

    /**
     * Confirms a NEW bottom right-side bubble appeared after tapping Send, never a historical bubble.
     */
    fun findConfirmedNewBottomBubble(
        baselineBottomBounds: IntArray?,
        baselineBottomText: String,
        baselineMatchCount: Int,
        currentGroups: List<BubbleGroupView>,
        inputTextNow: String,
        expectedReply: String,
    ): BubbleGroupView? {
        if (canonicalForCompare(inputTextNow).isNotEmpty()) return null
        val rightGroups = currentGroups.filter { isRightBubbleGroup(it.bounds) }.sortedBy { it.bounds[3] }
        val matches = matchingRightBubbles(rightGroups, expectedReply)
        val bottomMatch = matches.lastOrNull() ?: return null

        if (bottomMatch !== rightGroups.lastOrNull()) return null
        if (baselineBottomBounds == null) return bottomMatch
        // Hiding the input panel can shift the entire history downward, including the last bubble.
        val bottomTextChanged = !rightBubbleMatchesText(baselineBottomText, expectedReply)
        if (bottomTextChanged) return bottomMatch
        if (matches.size > baselineMatchCount) return bottomMatch
        return null
    }

    fun validExactInputFor(
        cache: ExactInputCache?,
        stableContactId: String,
        serverVerificationId: String,
        windowId: Int,
        nowMs: Long,
        live: VerifiedContactSession? = null,
    ): ExactInputCache? {
        cache ?: return null
        if (cache.session != null && !sameSession(cache.session, live)) return null
        if (cache.stableContactId != stableContactId || cache.serverVerificationId != serverVerificationId ||
            cache.windowId != windowId || windowId <= 0
        ) return null
        if (nowMs < cache.verifiedAtMs || nowMs - cache.verifiedAtMs > EXACT_INPUT_TTL_MS) return null
        if (cache.text.isBlank()) return null
        return cache
    }

    fun validConfirmedBubbleFor(
        cred: ConfirmedBubbleCredential?,
        pending: PendingPostSendVerification?,
        nowMs: Long,
    ): ConfirmedBubbleCredential? {
        cred ?: return null
        pending ?: return null
        if (cred.stableContactId != pending.stableContactId ||
            cred.serverVerificationId != pending.serverVerificationId ||
            cred.windowId != pending.windowId ||
            cred.text != pending.replyText
        ) return null
        if (nowMs < cred.createdAtMs || nowMs - cred.createdAtMs > CONFIRMED_BUBBLE_TTL_MS) return null
        if (nowMs < pending.createdAtMs || nowMs - pending.createdAtMs > POST_SEND_PENDING_TTL_MS) return null
        return cred
    }

    fun validPendingFor(
        pending: PendingPostSendVerification?,
        stableContactId: String,
        serverVerificationId: String,
        windowId: Int,
        nowMs: Long,
        live: VerifiedContactSession? = null,
    ): PendingPostSendVerification? {
        pending ?: return null
        if (pending.session != null && !sameSession(pending.session, live)) return null
        if (pending.stableContactId != stableContactId ||
            pending.serverVerificationId != serverVerificationId ||
            pending.windowId != windowId
        ) return null
        if (nowMs < pending.createdAtMs || nowMs - pending.createdAtMs > POST_SEND_PENDING_TTL_MS) return null
        return pending
    }

    /** Whether set_text / tap / send-envelope may run (never inside profile recheck or IME foreground). */
    fun isSendActionContextReady(
        prepareFlowActive: Boolean,
        contactWindowId: Int,
        currentSingleWindowId: Int,
        hasHomeTabs: Boolean,
        title: String,
        expectedTitle: String,
    ): Boolean {
        if (prepareFlowActive) return false
        if (contactWindowId <= 0 || currentSingleWindowId <= 0 || contactWindowId != currentSingleWindowId) return false
        if (hasHomeTabs || hasGroupTitleMarker(title)) return false
        return WeChatInAppAccountDetector.titlesMatch(title, expectedTitle) || canonicalForCompare(title) == canonicalForCompare(expectedTitle)
    }

    // ---- Single-chat-info page OCR helpers for in-chat profile recheck ----

    /**
     * Pure identity decision for ContactInfoUI OCR result during controlled private-chat prepare.
     * Returns (ok, hardIdentityMismatch). Only returns ok=true when the profile's extracted WeChat ID
     * exactly equals expectedStableId AND the profile display title or nickname matches expectedDisplayName.
     */
    fun evaluateProfileIdentity(
        profileFound: Boolean,
        profileWechatId: String,
        profileIsOwnAccount: Boolean,
        profileDisplayTitle: String,
        profileNickname: String,
        expectedStableId: String,
        expectedDisplayName: String,
    ): Pair<Boolean, Boolean> {
        if (profileIsOwnAccount) return false to true
        val observedId = profileWechatId.trim()
        val expectedId = expectedStableId.trim()
        val expectedName = expectedDisplayName.trim()
        if (observedId.isNotEmpty() && observedId != expectedId) return false to true
        if (hasGroupTitleMarker(profileDisplayTitle)) return false to true
        if (!profileFound || expectedId.isEmpty() || expectedName.isEmpty() || observedId != expectedId) {
            return false to false
        }
        val nameMatches = (profileDisplayTitle.isNotBlank() &&
            WeChatInAppAccountDetector.titlesMatch(profileDisplayTitle, expectedName)) ||
            (profileNickname.isNotBlank() &&
                WeChatInAppAccountDetector.titlesMatch(profileNickname, expectedName))
        if (!nameMatches) return false to false
        return true to false
    }

    private val SINGLE_CHAT_INFO_LANDMARKS = setOf(
        "聊天信息", "查找聊天内容", "消息免打扰", "置顶聊天", "设置当前聊天背景", "清空聊天记录", "投诉",
    )
    private val GROUP_INFO_MARKERS = listOf("群聊名称", "群二维码", "群公告", "群管理", "我在本群的昵称", "群主")

    /**
     * Returns null when blocks look like a non-group SingleChatInfoUI page; otherwise error code.
     * Pure text-based (no confidence cutoff beyond non-empty text) to work with ML Kit region OCR.
     */
    fun validateSingleChatInfoTexts(texts: List<String>, bottomTabCount: Int): String? {
        val clean = texts.map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.isEmpty()) return "OCR_TEXT_EMPTY"
        if (clean.any { t -> GROUP_INFO_MARKERS.any { m -> t.contains(m) } }) return "GROUP_CHAT_FORBIDDEN"
        if (clean.any { t -> t.startsWith("微信号：") || t.startsWith("微信号:") || t == "朋友权限" }) {
            // ContactInfoUI profile page also has "发消息" and "朋友权限"/"微信号："; distinguish via landmarks.
            val infoHitsEarly = SINGLE_CHAT_INFO_LANDMARKS.count { mark -> clean.any { it.contains(mark) } }
            if (infoHitsEarly < 2) return "NOT_SINGLE_CHAT_INFO"
        }
        if (bottomTabCount >= 2) return "RETURNED_TO_CHAT_LIST"
        val hits = SINGLE_CHAT_INFO_LANDMARKS.count { mark -> clean.any { it.contains(mark) } }
        return if (hits >= 2) null else "NOT_SINGLE_CHAT_INFO"
    }
}
