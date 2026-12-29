package com.touchlink.android.wechat

import com.touchlink.android.exec.Esp32Bridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * Controlled, opt-in ESP32 BLE HID pinyin draft builder and verified sender for WeChat private chats.
 *
 * Strict safety boundaries:
 * 1. Explicit opt-in only (never silently replaces A11y / clipboard fallback).
 * 2. Requires verified primary u0 WeChat, verified target customer contact receipt, single focused
 *    WeChat window, BLE HID READY, and an initially EMPTY chat input box (`CUSTOMER_INPUT_DRAFT_PRESENT`
 *    aborts without overwriting existing drafts).
 * 3. Types pinyin segment-by-segment, verifies the candidate bar via OCR before selecting a candidate
 *    (HID Space for #1, HID '2'..'5' for #2..#5; NEVER uses Enter), and immediately aborts on:
 *      - candidate mismatch or homophone ambiguity (`CANDIDATE_MISMATCH_ABORT`),
 *      - English input mode (`IME_ENGLISH_MODE_DETECTED`),
 *      - unexpected surrounding/draft text (`COMMITTED_TEXT_MISMATCH`),
 *      - window/focus change (`WINDOW_CONTEXT_CHANGED`),
 *      - BLE disconnect or HID error (`BLE_DISCONNECTED_ABORT`).
 * 4. Fill-only by default: stops after verifying full sentence + punctuation + green Send button,
 *    requiring a separate explicit human send approval before dispatching a single Send tap.
 * 5. Post-send verification checks right-side outgoing bubble + cleared input box; uncertain (`unknown`)
 *    send outcomes NEVER re-tap Send.
 */
internal object WeChatEsp32PinyinDraftController {
    private const val HID_KEY_SPACE = 44
    private const val HID_KEY_BACKSPACE = 42
    private const val HID_KEY_ESCAPE = 41

    data class PinyinSegment(
        val pinyin: String,
        val expectedText: String,
        val candidateIndex: Int = 1,
        val trailingPunctuation: String = "",
    ) {
        fun expectedCombined(): String = expectedText + trailingPunctuation
    }

    data class HidKeySpec(
        val mod: Int,
        val code: Int,
        val label: String,
    )

    data class AuditStep(
        val seq: Int,
        val timestampMs: Long,
        val action: String,
        val ok: Boolean,
        val detail: String = "",
    )

    data class CandidateCheckResult(
        val ok: Boolean,
        val errorCode: String = "",
        val reasonZh: String = "",
        val matchedCandidateText: String = "",
    )

    data class ChatDraftSnapshot(
        val ok: Boolean,
        val reason: String = "",
        val titleText: String = "",
        val inputBoxNorm: IntArray? = null,
        val inputText: String = "",
        val surroundingText: String = "",
        val hasSendButton: Boolean = false,
        val sendBoundsNorm: IntArray? = null,
        val imeVisible: Boolean = false,
    )

    data class StagedHardwareDraft(
        val draftId: String,
        val targetText: String,
        val stableContactId: String,
        val displayName: String,
        val serverVerificationId: String,
        val windowId: Int,
        val sendCenterNorm: Pair<Int, Int>,
        val stagedAtMs: Long,
        val expiresAtMs: Long,
        val auditTrail: List<AuditStep>,
    ) {
        fun isAlive(nowMs: Long): Boolean = nowMs in stagedAtMs until expiresAtMs

        fun redactedSummary(): String {
            val charCount = targetText.codePointCount(0, targetText.length)
            return "硬件拼音草稿 → $displayName（${charCount}字）"
        }
    }

    sealed interface DraftOutcome {
        data class ReadyForApproval(val draft: StagedHardwareDraft) : DraftOutcome
        data class Aborted(
            val errorCode: String,
            val reasonZh: String,
            val partialTyped: Boolean,
            val auditTrail: List<AuditStep>,
        ) : DraftOutcome
    }

    sealed interface SendApprovalOutcome {
        data class UiDisplayed(
            val draftId: String,
            val sendCenterNorm: Pair<Int, Int>,
            val auditTrail: List<AuditStep>,
        ) : SendApprovalOutcome

        data class UnknownNoRetry(
            val draftId: String,
            val errorCode: String,
            val reasonZh: String,
            val auditTrail: List<AuditStep>,
        ) : SendApprovalOutcome

        data class RejectedBeforeTap(
            val errorCode: String,
            val reasonZh: String,
        ) : SendApprovalOutcome
    }

    internal interface DraftEnvironment {
        val esp32: Esp32Bridge
        fun nowMs(): Long = System.currentTimeMillis()
        fun checkPreconditions(expectedStableContactId: String): Pair<VerifiedContactSession?, String>
        suspend fun inspectChatDraft(contact: VerifiedContactSession, hideImeFirst: Boolean): ChatDraftSnapshot
        suspend fun captureCandidateBlocks(contact: VerifiedContactSession): List<OcrLineBlock>
        suspend fun readSurroundingLeftText(): String
        suspend fun clearInputDraft(draft: WeChatEsp32PinyinDraftController.StagedHardwareDraft): Boolean
        fun setControlledHardwareInputActive(active: Boolean) {}
        suspend fun tapSendAndConfirmBubble(
            contact: VerifiedContactSession,
            expectedText: String,
            sendCenterNorm: Pair<Int, Int>,
        ): Pair<Boolean, String>
        fun isCancelled(): Boolean = false
    }

    private val BUILTIN_UNAMBIGUOUS_PHRASES: List<Pair<String, String>> = listOf(
        "这是中文输入测试" to "zheshizhongwenshuruceshi",
        "谢谢您的反馈" to "xiexienindefankui",
        "马上为您处理" to "mashangweininchuli",
        "请问还有什么可以帮您" to "qingwenhaiyoushenmekeyibangnin",
        "已经为您记录" to "yijingweininjilu",
        "请稍等" to "qingshaodeng",
        "已收到" to "yishoudao",
        "您好" to "ninhao",
        "你好" to "nihao",
        "谢谢" to "xiexie",
        "好的" to "haode",
        "收到" to "shoudao",
    )

    private val PUNCTUATION_HID_MAP: Map<Char, HidKeySpec> = mapOf(
        '，' to HidKeySpec(0, 54, "comma"),
        ',' to HidKeySpec(0, 54, "comma"),
        '。' to HidKeySpec(0, 55, "period"),
        '.' to HidKeySpec(0, 55, "period"),
        '？' to HidKeySpec(2, 56, "question"),
        '?' to HidKeySpec(2, 56, "question"),
        '！' to HidKeySpec(2, 30, "exclamation"),
        '!' to HidKeySpec(2, 30, "exclamation"),
        '：' to HidKeySpec(2, 51, "colon"),
        ':' to HidKeySpec(2, 51, "colon"),
        '；' to HidKeySpec(0, 51, "semicolon"),
        ';' to HidKeySpec(0, 51, "semicolon"),
    )

    fun mapPunctuationHidKeys(punct: String): List<HidKeySpec>? {
        if (punct.isEmpty()) return emptyList()
        val out = ArrayList<HidKeySpec>(punct.length)
        for (ch in punct) {
            val spec = PUNCTUATION_HID_MAP[ch] ?: return null
            out.add(spec)
        }
        return out
    }

    fun parseExplicitSegments(targetText: String, rawSegments: JSONArray?): Result<List<PinyinSegment>> {
        val cleanTarget = targetText.trim()
        if (cleanTarget.isEmpty()) {
            return Result.failure(IllegalArgumentException("EMPTY_TARGET_TEXT: 目标中文内容为空"))
        }
        if (rawSegments == null || rawSegments.length() == 0) {
            return planBuiltinSegments(cleanTarget)
        }
        val list = ArrayList<PinyinSegment>(rawSegments.length())
        for (i in 0 until rawSegments.length()) {
            val obj = rawSegments.optJSONObject(i)
                ?: return Result.failure(IllegalArgumentException("INVALID_SEGMENT_JSON: 第${i + 1}段配置格式错误"))
            val py = obj.optString("pinyin", "").trim().lowercase()
            val exp = obj.optString("expected_text", obj.optString("expectedText", "")).trim()
            val idx = obj.optInt("candidate_index", obj.optInt("candidateIndex", 1))
            val punct = obj.optString("punctuation", obj.optString("trailingPunctuation", ""))
            if (!py.matches(Regex("^[a-z]{1,40}$"))) {
                return Result.failure(IllegalArgumentException("INVALID_PINYIN_TOKEN: 第${i + 1}段拼音仅允许 a-z 小写字母"))
            }
            if (exp.isEmpty() || exp.any { it.isISOControl() }) {
                return Result.failure(IllegalArgumentException("INVALID_EXPECTED_TEXT: 第${i + 1}段缺少目标候选词"))
            }
            if (idx !in 1..5) {
                return Result.failure(IllegalArgumentException("INVALID_CANDIDATE_INDEX: 候选序号仅支持 1..5"))
            }
            if (mapPunctuationHidKeys(punct) == null) {
                return Result.failure(IllegalArgumentException("UNSUPPORTED_PUNCTUATION: 不支持的标点符号"))
            }
            list.add(
                PinyinSegment(
                    pinyin = py,
                    expectedText = exp,
                    candidateIndex = idx,
                    trailingPunctuation = punct,
                )
            )
        }
        val reconstructed = list.joinToString("") { it.expectedCombined() }
        if (reconstructed != cleanTarget) {
            return Result.failure(
                IllegalArgumentException("SEGMENT_TARGET_MISMATCH: 分段拼接结果与目标整句不一致"),
            )
        }
        return Result.success(list)
    }

    /**
     * Conservative built-in phrase planner: matches only verified unambiguous phrases + punctuation.
     * Any out-of-vocabulary character or homophone fails closed with `HOMOPHONE_SEGMENT_PLAN_REQUIRED`
     * instead of guessing pinyin!
     */
    fun planBuiltinSegments(targetText: String): Result<List<PinyinSegment>> {
        val clean = targetText.trim()
        if (clean.isEmpty()) {
            return Result.failure(IllegalArgumentException("EMPTY_TARGET_TEXT: 目标文本为空"))
        }
        val out = ArrayList<PinyinSegment>()
        var pos = 0
        while (pos < clean.length) {
            val matchedPhrase = BUILTIN_UNAMBIGUOUS_PHRASES.firstOrNull { (zh, _) ->
                clean.startsWith(zh, startIndex = pos)
            } ?: return Result.failure(
                IllegalArgumentException(
                    "HOMOPHONE_SEGMENT_PLAN_REQUIRED: 包含未预置同音字或专名，请提供明确分段拼音计划，禁止盲猜候选",
                ),
            )
            pos += matchedPhrase.first.length
            val punctBuf = StringBuilder()
            while (pos < clean.length && PUNCTUATION_HID_MAP.containsKey(clean[pos])) {
                punctBuf.append(clean[pos])
                pos++
            }
            out.add(
                PinyinSegment(
                    pinyin = matchedPhrase.second,
                    expectedText = matchedPhrase.first,
                    candidateIndex = 1,
                    trailingPunctuation = punctBuf.toString(),
                )
            )
        }
        return Result.success(out)
    }

    /**
     * Verifies that the IME candidate bar contains `segment.expectedText` at `segment.candidateIndex`
     * and has NOT directly committed raw ASCII English letters without Chinese candidates.
     */
    fun verifyCandidateStrip(
        segment: PinyinSegment,
        committedPrefix: String,
        surroundingLeft: String,
        candidateBlocks: List<OcrLineBlock>,
    ): CandidateCheckResult {
        // 1. Detect English input mode: surrounding text directly appended plain ASCII pinyin with zero Chinese candidate
        val cleanSurrounding = surroundingLeft.replace("\u200B", "").trim()
        val candidateStripBlocks = candidateBlocks
            .filter { b ->
                val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
                cy in 350..985 && b.text.isNotBlank()
            }
            .sortedWith(compareBy<OcrLineBlock> { (it.boundsNorm[1] + it.boundsNorm[3]) / 40 }.thenBy { it.boundsNorm[0] })

        val extractedCandidates = extractOrderedCandidates(candidateStripBlocks, segment.pinyin)
        val rawAsciiDirectlyTyped = cleanSurrounding.equals(committedPrefix + segment.pinyin, ignoreCase = true)
        if (extractedCandidates.isEmpty()) {
            if (rawAsciiDirectlyTyped || candidateStripBlocks.any { it.text.trim().equals(segment.pinyin, ignoreCase = true) }) {
                return CandidateCheckResult(
                    ok = false,
                    errorCode = "IME_ENGLISH_MODE_DETECTED",
                    reasonZh = "检测到输入法处于英文模式或未弹出中文候选栏，已立即中止输入",
                )
            }
            return CandidateCheckResult(
                ok = false,
                errorCode = "CANDIDATE_BAR_UNREADABLE",
                reasonZh = "未能识别到输入法中文候选词，已立即中止以防盲选",
            )
        }

        val slotIdx = segment.candidateIndex - 1
        val actualAtSlot = extractedCandidates.getOrNull(slotIdx).orEmpty()
        if (actualAtSlot != segment.expectedText) {
            if (actualAtSlot.equals(segment.pinyin, ignoreCase = true)) {
                return CandidateCheckResult(
                    ok = false,
                    errorCode = "IME_ENGLISH_MODE_DETECTED",
                    reasonZh = "首选候选为英文原文而非中文词组，已中止输入",
                )
            }
            return CandidateCheckResult(
                ok = false,
                errorCode = "CANDIDATE_MISMATCH_ABORT",
                reasonZh = "第${segment.candidateIndex}候选词与预期不一致（同音字或词序偏差），已停止选词",
                matchedCandidateText = actualAtSlot,
            )
        }

        return CandidateCheckResult(
            ok = true,
            matchedCandidateText = actualAtSlot,
        )
    }

    internal fun extractOrderedCandidates(
        stripBlocks: List<OcrLineBlock>,
        typedPinyin: String,
    ): List<String> {
        // Supports both numbered candidates ("1你好", "1 你好 2 拟好") and unnumbered left-to-right WeType candidate chips.
        val numbered = LinkedHashMap<Int, String>()
        val unnumbered = ArrayList<String>()
        val numberedRegex = Regex("""([1-9])[.、\s]*([\u4e00-\u9fff]{1,24})""")
        val ocrOneLeadRegex = Regex("""^[lI|][.、\s]*([\u4e00-\u9fff]{1,24})$""")

        for (blk in stripBlocks) {
            val raw = blk.text.trim()
            if (raw.isEmpty()) continue
            // Skip composing syllable line (e.g. "ni'hao" or "nihao") and keyboard keycap rows ("QWERTY...", "空格", "发送")
            val alphaCollapsed = raw.replace("'", "").replace(" ", "").lowercase()
            if (alphaCollapsed == typedPinyin.lowercase()) continue
            if (raw in setOf("发送", "空格", "换行", "完成", "搜索", "中/英", "符", "123")) continue
            if (raw.matches(Regex("^[A-Za-z]{4,}$"))) continue

            val oneLeadMatch = ocrOneLeadRegex.matchEntire(raw)
            if (oneLeadMatch != null && 1 !in numbered) {
                numbered[1] = oneLeadMatch.groupValues[1]
                continue
            }

            val matches = numberedRegex.findAll(raw).toList()
            if (matches.isNotEmpty()) {
                for (m in matches) {
                    val idx = m.groupValues[1].toIntOrNull() ?: continue
                    val word = m.groupValues[2]
                    if (idx !in numbered) {
                        numbered[idx] = word
                    }
                }
            } else {
                // Unnumbered Chinese candidate chip(s) separated by whitespace
                for (part in raw.split(Regex("\\s+"))) {
                    val cleanWord = part.trim()
                    if (cleanWord.matches(Regex("^[\\u4e00-\\u9fff]{1,24}$")) && cleanWord !in unnumbered) {
                        unnumbered.add(cleanWord)
                    }
                }
            }
        }

        if (numbered.isNotEmpty()) {
            if (1 !in numbered && unnumbered.isNotEmpty()) {
                numbered[1] = unnumbered.first()
            }
            val maxIdx = numbered.keys.maxOrNull() ?: 1
            return (1..maxIdx).map { numbered[it].orEmpty() }
        }
        return unnumbered
    }

    private fun isEspAckOk(ack: String?): Boolean {
        if (ack.isNullOrBlank()) return false
        return runCatching {
            JSONObject(ack).optBoolean("ok", true)
        }.getOrElse { !ack.contains("\"ok\":false") }
    }

    suspend fun stageControlledPinyinDraft(
        env: DraftEnvironment,
        expectedStableContactId: String,
        targetText: String,
        explicitSegments: JSONArray? = null,
        settleDelayMs: Long = 520L,
        draftTtlMs: Long = 180_000L,
    ): DraftOutcome {
        val audit = ArrayList<AuditStep>()
        val seqGen = AtomicInteger(32000)
        fun record(action: String, ok: Boolean, detail: String = "") {
            audit.add(AuditStep(seqGen.getAndAdd(2), env.nowMs(), action, ok, detail))
        }

        val segPlan = parseExplicitSegments(targetText, explicitSegments).getOrElse { err ->
            val msg = err.message ?: "INVALID_SEGMENT_PLAN: 拼音分段无效"
            val code = msg.substringBefore(":").trim().ifBlank { "INVALID_SEGMENT_PLAN" }
            val reason = msg.substringAfter(":", msg).trim()
            return DraftOutcome.Aborted(code, reason, partialTyped = false, auditTrail = audit)
        }

        val (contact, preErr) = env.checkPreconditions(expectedStableContactId)
        if (contact == null) {
            val code = preErr.substringBefore(":").trim().ifBlank { "PRECONDITION_FAILED" }
            val reason = preErr.substringAfter(":", "主微信或客户联系人核验未就绪").trim()
            return DraftOutcome.Aborted(code, reason, partialTyped = false, auditTrail = audit)
        }
        if (!env.esp32.isReady()) {
            return DraftOutcome.Aborted(
                "BLE_DISCONNECTED_ABORT",
                "ESP32 蓝牙 HID 未就绪，已拒绝硬件拼音输入",
                partialTyped = false,
                auditTrail = audit,
            )
        }

        val preSnap = env.inspectChatDraft(contact, hideImeFirst = true)
        if (!preSnap.ok || preSnap.inputBoxNorm == null) {
            return DraftOutcome.Aborted(
                preSnap.reason.substringBefore(":").ifBlank { "INPUT_BOX_NOT_FOUND" },
                "未能确认目标客户唯一聊天输入框（${preSnap.reason}）",
                partialTyped = false,
                auditTrail = audit,
            )
        }
        if (preSnap.inputText.isNotEmpty() || preSnap.surroundingText.isNotEmpty()) {
            return DraftOutcome.Aborted(
                "CUSTOMER_INPUT_DRAFT_PRESENT",
                "输入框内已有草稿，已停止硬件拼音输入（不会覆盖既有草稿）",
                partialTyped = false,
                auditTrail = audit,
            )
        }

        val box = preSnap.inputBoxNorm
        val focusX = ((box[0] + box[2]) / 2).coerceIn(120, 760)
        val focusY = ((box[1] + box[3]) / 2).coerceIn(600, 975)

        var partialTyped = false
        env.setControlledHardwareInputActive(true)
        try {
            val focusCmd = JSONObject().put("cmd", "tap_abs").put("x", focusX).put("y", focusY).toString()
            val focusAck = env.esp32.sendCommandAndWait(focusCmd, timeoutMs = 3000L)
            val focusOk = isEspAckOk(focusAck)
            record("focus_tap_abs($focusX,$focusY)", focusOk)
            if (!focusOk) {
                return DraftOutcome.Aborted("ESP32_FOCUS_FAILED", "ESP32 聚焦输入框未收到回执", false, audit)
            }
            if (settleDelayMs > 0) delay(settleDelayMs + 250L)

            val committedBuilder = StringBuilder()
            for ((segIdx, seg) in segPlan.withIndex()) {
                if (env.isCancelled()) {
                    return DraftOutcome.Aborted("USER_CANCELLED", "操作员已取消硬件拼音草稿", partialTyped, audit)
                }
                if (!env.esp32.isReady()) {
                    return DraftOutcome.Aborted("BLE_DISCONNECTED_ABORT", "输入途中 ESP32 蓝牙断开，已立即急停", partialTyped, audit)
                }
                val (stillContact, guardErr) = env.checkPreconditions(expectedStableContactId)
                if (stillContact == null || stillContact.windowId != contact.windowId) {
                    val code = guardErr.substringBefore(":").ifBlank { "WINDOW_CONTEXT_CHANGED" }
                    return DraftOutcome.Aborted(code, "输入途中窗口或核验状态变化，已立即中止", partialTyped, audit)
                }

                // 1. Send ASCII pinyin string via ESP32 BLE HID keyboard
                val textCmd = JSONObject().put("cmd", "text").put("s", seg.pinyin).toString()
                val textAck = env.esp32.sendCommandAndWait(textCmd, timeoutMs = 6000L)
                val textOk = isEspAckOk(textAck)
                partialTyped = true
                record("pinyin_seg_${segIdx + 1}", textOk, "len=${seg.pinyin.length}")
                if (!textOk) {
                    return DraftOutcome.Aborted("BLE_DISCONNECTED_ABORT", "ESP32 拼音键入未获回执，已立即中止", true, audit)
                }
                if (settleDelayMs > 0) delay(settleDelayMs)

                // 2. Capture & verify candidate bar BEFORE committing candidate
                val candBlocks = env.captureCandidateBlocks(contact)
                val surroundingBeforeSelect = env.readSurroundingLeftText()
                val candVerdict = verifyCandidateStrip(
                    segment = seg,
                    committedPrefix = committedBuilder.toString(),
                    surroundingLeft = surroundingBeforeSelect,
                    candidateBlocks = candBlocks,
                )
                record("verify_candidate_${segIdx + 1}", candVerdict.ok, candVerdict.errorCode.ifBlank { "slot=${seg.candidateIndex}" })
                if (!candVerdict.ok) {
                    return DraftOutcome.Aborted(candVerdict.errorCode, candVerdict.reasonZh, true, audit)
                }

                // 3. Select candidate (Space=44 for #1, '2'..'5'=31..34 for #2..#5; NEVER Enter!)
                val selectKeyCode = if (seg.candidateIndex == 1) HID_KEY_SPACE else (30 + (seg.candidateIndex - 1))
                val selectCmd = JSONObject().put("cmd", "key").put("mod", 0).put("code", selectKeyCode).toString()
                val selectAck = env.esp32.sendCommandAndWait(selectCmd, timeoutMs = 3000L)
                val selectOk = isEspAckOk(selectAck)
                record("select_candidate_${segIdx + 1}", selectOk, "slot=${seg.candidateIndex}")
                if (!selectOk) {
                    return DraftOutcome.Aborted("BLE_DISCONNECTED_ABORT", "ESP32 选词按键未获回执，已立即中止", true, audit)
                }
                committedBuilder.append(seg.expectedText)
                if (settleDelayMs > 0) delay((settleDelayMs * 0.7f).toLong().coerceAtLeast(1L))

                val afterSelectSurrounding = env.readSurroundingLeftText().trim()
                if (afterSelectSurrounding.isNotEmpty() &&
                    VerifiedSendOcrPolicy.canonicalForCompare(afterSelectSurrounding) !=
                    VerifiedSendOcrPolicy.canonicalForCompare(committedBuilder.toString())
                ) {
                    record("verify_committed_${segIdx + 1}", false, "COMMITTED_TEXT_MISMATCH")
                    return DraftOutcome.Aborted(
                        "COMMITTED_TEXT_MISMATCH",
                        "选词后输入框文字与预期不一致，已停止后续输入与发送",
                        true,
                        audit,
                    )
                }

                // 4. Optional punctuation via HID keys
                val punctKeys = mapPunctuationHidKeys(seg.trailingPunctuation).orEmpty()
                for (pk in punctKeys) {
                    if (!env.esp32.isReady()) {
                        return DraftOutcome.Aborted("BLE_DISCONNECTED_ABORT", "标点输入前蓝牙断开，已中止", true, audit)
                    }
                    val pCmd = JSONObject().put("cmd", "key").put("mod", pk.mod).put("code", pk.code).toString()
                    val pAck = env.esp32.sendCommandAndWait(pCmd, timeoutMs = 3000L)
                    val pOk = isEspAckOk(pAck)
                    record("punct_${pk.label}", pOk)
                    if (!pOk) {
                        return DraftOutcome.Aborted("BLE_DISCONNECTED_ABORT", "标点输入未获板端回执，已中止", true, audit)
                    }
                    if (settleDelayMs > 0) delay((settleDelayMs * 0.55f).toLong().coerceAtLeast(1L))
                }
                committedBuilder.append(seg.trailingPunctuation)
            }

            // 5. Final full-sentence + punctuation + header + green Send button verification (NO SEND TAP!)
            val postSnap = env.inspectChatDraft(contact, hideImeFirst = true)
            val fullTarget = targetText.trim()
            val surroundingFinal = postSnap.surroundingText.ifBlank { env.readSurroundingLeftText() }.trim()
            val ocrMatches = postSnap.inputText.isNotEmpty() &&
                VerifiedSendOcrPolicy.inputTextSufficientlyMatches(postSnap.inputText, fullTarget)
            val surroundMatches = surroundingFinal.isNotEmpty() &&
                VerifiedSendOcrPolicy.canonicalForCompare(surroundingFinal) ==
                VerifiedSendOcrPolicy.canonicalForCompare(fullTarget)
            val sendBounds = postSnap.sendBoundsNorm
            if (!postSnap.ok || (!ocrMatches && !surroundMatches) || !postSnap.hasSendButton || sendBounds == null) {
                record("final_draft_verify", false, "ocrOk=$ocrMatches surroundOk=$surroundMatches hasSend=${postSnap.hasSendButton}")
                return DraftOutcome.Aborted(
                    "FINAL_DRAFT_MISMATCH",
                    "整句或标点复核未通过，已禁止进入发送确认",
                    true,
                    audit,
                )
            }

            val scx = (sendBounds[0] + sendBounds[2]) / 2
            val scy = (sendBounds[1] + sendBounds[3]) / 2
            record("final_draft_verify", true, "ready_for_human_approval")
            val now = env.nowMs()
            val draftId = "esp_py_" + VerifiedOperatorCommand.digest("${contact.stableContactId}|$now|$fullTarget").take(12)
            return DraftOutcome.ReadyForApproval(
                StagedHardwareDraft(
                    draftId = draftId,
                    targetText = fullTarget,
                    stableContactId = contact.stableContactId,
                    displayName = contact.displayTitle,
                    serverVerificationId = contact.serverVerificationId,
                    windowId = contact.windowId,
                    sendCenterNorm = scx to scy,
                    stagedAtMs = now,
                    expiresAtMs = minOf(now + draftTtlMs, contact.effectiveServerExpiresAtMs()),
                    auditTrail = audit.toList(),
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            record("exception", false, t::class.java.simpleName)
            return DraftOutcome.Aborted("ESP32_DRAFT_EXCEPTION", "硬件拼音草稿过程异常，已停止", partialTyped, audit)
        } finally {
            env.setControlledHardwareInputActive(false)
        }
    }

    suspend fun approveAndSendStagedDraft(
        env: DraftEnvironment,
        draft: StagedHardwareDraft,
    ): SendApprovalOutcome {
        val now = env.nowMs()
        if (!draft.isAlive(now)) {
            return SendApprovalOutcome.RejectedBeforeTap("DRAFT_EXPIRED", "硬件草稿确认已超时失效，未点击发送")
        }
        val (contact, preErr) = env.checkPreconditions(draft.stableContactId)
        if (contact == null ||
            contact.windowId != draft.windowId ||
            contact.serverVerificationId != draft.serverVerificationId
        ) {
            val code = preErr.substringBefore(":").ifBlank { "WINDOW_CONTEXT_CHANGED" }
            return SendApprovalOutcome.RejectedBeforeTap(code, "客户窗口或核验凭证已变化，已拒绝点击发送")
        }
        if (!env.esp32.isReady()) {
            return SendApprovalOutcome.RejectedBeforeTap("BLE_DISCONNECTED_ABORT", "发送前 ESP32 蓝牙已断开，未点击发送")
        }

        val checkSnap = env.inspectChatDraft(contact, hideImeFirst = true)
        val sb = checkSnap.sendBoundsNorm
        val textStillMatches = (checkSnap.inputText.isNotEmpty() &&
            VerifiedSendOcrPolicy.inputTextSufficientlyMatches(checkSnap.inputText, draft.targetText)) ||
            (checkSnap.surroundingText.isNotEmpty() &&
                VerifiedSendOcrPolicy.canonicalForCompare(checkSnap.surroundingText) ==
                VerifiedSendOcrPolicy.canonicalForCompare(draft.targetText))
        if (!checkSnap.ok || !checkSnap.hasSendButton || sb == null || !textStillMatches) {
            return SendApprovalOutcome.RejectedBeforeTap(
                "PRE_SEND_DRAFT_CHANGED",
                "发送前复核发现输入框内容或发送按钮已变化，已阻断发送",
            )
        }

        val scx = (sb[0] + sb[2]) / 2
        val scy = (sb[1] + sb[3]) / 2
        val trail = ArrayList<AuditStep>(draft.auditTrail)
        val (confirmed, detail) = env.tapSendAndConfirmBubble(contact, draft.targetText, scx to scy)
        trail.add(AuditStep(32900, env.nowMs(), "single_send_tap($scx,$scy)", confirmed, detail))
        return if (confirmed) {
            SendApprovalOutcome.UiDisplayed(
                draftId = draft.draftId,
                sendCenterNorm = scx to scy,
                auditTrail = trail,
            )
        } else {
            SendApprovalOutcome.UnknownNoRetry(
                draftId = draft.draftId,
                errorCode = detail.ifBlank { "SEND_OUTCOME_UNKNOWN" },
                reasonZh = "已执行唯一一次发送点击但未确认右侧新气泡，状态记为未知（严禁自动重发）",
                auditTrail = trail,
            )
        }
    }
}
