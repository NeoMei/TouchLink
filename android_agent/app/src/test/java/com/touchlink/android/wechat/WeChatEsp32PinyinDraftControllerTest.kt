package com.touchlink.android.wechat

import com.touchlink.android.exec.Esp32Bridge
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WeChatEsp32PinyinDraftControllerTest {

    private class FakeEsp32Bridge : Esp32Bridge {
        var ready: Boolean = true
        var failAfterCommands: Int = Int.MAX_VALUE
        val sentCommands = ArrayList<JSONObject>()

        override fun isReady(): Boolean = ready
        override fun isDisconnected(): Boolean = !ready
        override fun connectOrScan() {}
        override fun maxPayloadBytes(): Int = 244
        override suspend fun sendCommandAndWait(cmd: String, timeoutMs: Long): String? {
            if (!ready || sentCommands.size >= failAfterCommands) {
                ready = false
                return null
            }
            val obj = JSONObject(cmd)
            sentCommands.add(obj)
            return JSONObject().put("ok", true).put("cmd", obj.optString("cmd")).toString()
        }
        override fun sendEmergencyStopWithRetry() {}
        override fun getDisplayRotationDegrees(): Int = 0
        override fun hasA11yService(): Boolean = true
        override suspend fun dispatchA11yNormTap(normX: Int, normY: Int, durationMs: Long, slipPxX: Float, slipPxY: Float): Boolean = true
        override val pasteClipboard: com.touchlink.android.exec.PasteClipboard
            get() = error("Pinyin draft must not access the clipboard")
    }

    private class FakeDraftEnvironment(
        override val esp32: FakeEsp32Bridge = FakeEsp32Bridge(),
    ) : WeChatEsp32PinyinDraftController.DraftEnvironment {
        var currentMs: Long = 10_000L
        var initialDraftText: String = ""
        var englishMode: Boolean = false
        var candidateOverrideByPinyin: MutableMap<String, List<OcrLineBlock>> = LinkedHashMap()
        var windowChangedMidway: Boolean = false
        var confirmBubbleAfterSend: Boolean = true
        var sendTapCount: Int = 0
        private val typedCommitted = StringBuilder()
        private var lastPendingPinyin: String = ""

        val verifiedCustomer = VerifiedContactSession(
            verificationId = "local_v1",
            role = ContactVerificationRole.CUSTOMER,
            stableContactId = "quukk2026",
            displayTitle = "酷客",
            primaryWechatId = "neomei",
            windowId = 777,
            verifiedAtMs = 5_000L,
            serverVerificationId = "srv_cv_777",
            subscriptionId = "svc_1",
            bindingVersion = 2,
            serverExpiresAtMs = 500_000L,
        )

        fun hookBridgeBehavior() {
            // Observe sent commands dynamically during test
        }

        override fun nowMs(): Long = currentMs

        override fun checkPreconditions(expectedStableContactId: String): Pair<VerifiedContactSession?, String> {
            if (windowChangedMidway && esp32.sentCommands.size >= 2) {
                return null to "WINDOW_CONTEXT_CHANGED: 聊天窗口切换"
            }
            if (expectedStableContactId.isNotEmpty() && expectedStableContactId != verifiedCustomer.stableContactId) {
                return null to "STABLE_CONTACT_MISMATCH: 微信号不匹配"
            }
            return verifiedCustomer to ""
        }

        override suspend fun inspectChatDraft(
            contact: VerifiedContactSession,
            hideImeFirst: Boolean,
        ): WeChatEsp32PinyinDraftController.ChatDraftSnapshot {
            val currentText = if (esp32.sentCommands.isEmpty()) initialDraftText else readSurroundingLeftText()
            return WeChatEsp32PinyinDraftController.ChatDraftSnapshot(
                ok = true,
                titleText = "酷客",
                inputBoxNorm = intArrayOf(140, 910, 770, 965),
                inputText = currentText,
                surroundingText = currentText,
                hasSendButton = currentText.isNotEmpty(),
                sendBoundsNorm = if (currentText.isNotEmpty()) intArrayOf(850, 910, 965, 965) else null,
            )
        }

        override suspend fun captureCandidateBlocks(contact: VerifiedContactSession): List<OcrLineBlock> {
            val lastTextCmd = esp32.sentCommands.lastOrNull { it.optString("cmd") == "text" }
            lastPendingPinyin = lastTextCmd?.optString("s").orEmpty()
            if (englishMode) {
                return emptyList()
            }
            candidateOverrideByPinyin[lastPendingPinyin]?.let { return it }
            return when (lastPendingPinyin) {
                "nihao" -> listOf(OcrLineBlock("1你好 2拟好", intArrayOf(80, 860, 420, 900), 0.99f))
                "zheshizhongwenshuruceshi" -> listOf(OcrLineBlock("1这是中文输入测试", intArrayOf(80, 860, 620, 900), 0.99f))
                else -> emptyList()
            }
        }

        override suspend fun readSurroundingLeftText(): String {
            // Reconstruct surrounding text from FakeEsp32Bridge command history
            val sb = StringBuilder(initialDraftText)
            var pendingPy = ""
            for (cmd in esp32.sentCommands) {
                when (cmd.optString("cmd")) {
                    "text" -> {
                        pendingPy = cmd.optString("s")
                        if (englishMode) {
                            sb.append(pendingPy)
                            pendingPy = ""
                        }
                    }
                    "key" -> {
                        val mod = cmd.optInt("mod")
                        val code = cmd.optInt("code")
                        if (code == 44 && pendingPy.isNotEmpty()) {
                            val word = when (pendingPy) {
                                "nihao" -> "你好"
                                "zheshizhongwenshuruceshi" -> "这是中文输入测试"
                                else -> pendingPy
                            }
                            sb.append(word)
                            pendingPy = ""
                        } else if (mod == 0 && code == 54) {
                            sb.append("，")
                        } else if (mod == 0 && code == 55) {
                            sb.append("。")
                        }
                    }
                }
            }
            return sb.toString()
        }

        override suspend fun clearInputDraft(draft: WeChatEsp32PinyinDraftController.StagedHardwareDraft): Boolean {
            initialDraftText = ""
            esp32.sentCommands.clear()
            return true
        }

        override suspend fun tapSendAndConfirmBubble(
            contact: VerifiedContactSession,
            expectedText: String,
            sendCenterNorm: Pair<Int, Int>,
        ): Pair<Boolean, String> {
            sendTapCount++
            esp32.sentCommands.add(JSONObject().put("cmd", "tap_abs").put("x", sendCenterNorm.first).put("y", sendCenterNorm.second))
            return if (confirmBubbleAfterSend) {
                true to "verified_ocr_send_tap_confirmed"
            } else {
                false to "SEND_BUBBLE_UNCONFIRMED"
            }
        }
    }

    @Test
    fun stagesFillOnlyDraftNeverAutoSendsAndSendsOnceOnlyAfterApproval() = runBlocking {
        val env = FakeDraftEnvironment()
        val res = WeChatEsp32PinyinDraftController.stageControlledPinyinDraft(
            env = env,
            expectedStableContactId = "quukk2026",
            targetText = "你好，这是中文输入测试。",
            settleDelayMs = 0L,
        )
        assertTrue(res is WeChatEsp32PinyinDraftController.DraftOutcome.ReadyForApproval)
        val draft = (res as WeChatEsp32PinyinDraftController.DraftOutcome.ReadyForApproval).draft
        // Must NOT have tapped Send during draft staging!
        assertEquals(0, env.sendTapCount)
        assertEquals("你好，这是中文输入测试。", draft.targetText)
        assertFalse(draft.redactedSummary().contains("你好"))
        // Verify zero Enter keys (code 40) were ever sent
        assertFalse(env.esp32.sentCommands.any { it.optString("cmd") == "key" && it.optInt("code") == 40 })

        // Explicit approval dispatches exactly ONE Send tap
        val sendRes = WeChatEsp32PinyinDraftController.approveAndSendStagedDraft(env, draft)
        assertTrue(sendRes is WeChatEsp32PinyinDraftController.SendApprovalOutcome.UiDisplayed)
        assertEquals(1, env.sendTapCount)
    }

    @Test
    fun abortsImmediatelyOnPreExistingDraftCandidateMismatchEnglishModeAndBleDisconnect() = runBlocking {
        // 1. Pre-existing draft in customer input box -> abort before touching ESP32
        val envDraft = FakeDraftEnvironment().apply { initialDraftText = "已有草稿" }
        val rDraft = WeChatEsp32PinyinDraftController.stageControlledPinyinDraft(
            env = envDraft,
            expectedStableContactId = "quukk2026",
            targetText = "你好。",
            settleDelayMs = 0L,
        )
        assertTrue(rDraft is WeChatEsp32PinyinDraftController.DraftOutcome.Aborted)
        assertEquals("CUSTOMER_INPUT_DRAFT_PRESENT", (rDraft as WeChatEsp32PinyinDraftController.DraftOutcome.Aborted).errorCode)
        assertTrue(envDraft.esp32.sentCommands.isEmpty())

        // 2. Candidate mismatch / homophone discrepancy -> abort BEFORE pressing Space!
        val envHomophone = FakeDraftEnvironment().apply {
            candidateOverrideByPinyin["nihao"] = listOf(OcrLineBlock("1拟好 2你好", intArrayOf(80, 860, 420, 900), 0.99f))
        }
        val rHomo = WeChatEsp32PinyinDraftController.stageControlledPinyinDraft(
            env = envHomophone,
            expectedStableContactId = "quukk2026",
            targetText = "你好。",
            settleDelayMs = 0L,
        )
        assertTrue(rHomo is WeChatEsp32PinyinDraftController.DraftOutcome.Aborted)
        assertEquals("CANDIDATE_MISMATCH_ABORT", (rHomo as WeChatEsp32PinyinDraftController.DraftOutcome.Aborted).errorCode)
        // Must NOT have sent key 44 (Space) after seeing wrong candidate #1
        assertFalse(envHomophone.esp32.sentCommands.any { it.optString("cmd") == "key" && it.optInt("code") == 44 })

        // 3. English input mode -> abort with IME_ENGLISH_MODE_DETECTED
        val envEng = FakeDraftEnvironment().apply { englishMode = true }
        val rEng = WeChatEsp32PinyinDraftController.stageControlledPinyinDraft(
            env = envEng,
            expectedStableContactId = "quukk2026",
            targetText = "你好。",
            settleDelayMs = 0L,
        )
        assertTrue(rEng is WeChatEsp32PinyinDraftController.DraftOutcome.Aborted)
        assertEquals("IME_ENGLISH_MODE_DETECTED", (rEng as WeChatEsp32PinyinDraftController.DraftOutcome.Aborted).errorCode)

        // 4. Mid-input BLE disconnect -> abort with BLE_DISCONNECTED_ABORT
        val envBle = FakeDraftEnvironment().apply { esp32.failAfterCommands = 2 }
        val rBle = WeChatEsp32PinyinDraftController.stageControlledPinyinDraft(
            env = envBle,
            expectedStableContactId = "quukk2026",
            targetText = "你好，这是中文输入测试。",
            settleDelayMs = 0L,
        )
        assertTrue(rBle is WeChatEsp32PinyinDraftController.DraftOutcome.Aborted)
        assertEquals("BLE_DISCONNECTED_ABORT", (rBle as WeChatEsp32PinyinDraftController.DraftOutcome.Aborted).errorCode)

        // 5. Out-of-vocabulary homophone without explicit segment plan -> refused before touching keyboard
        val envOov = FakeDraftEnvironment()
        val rOov = WeChatEsp32PinyinDraftController.stageControlledPinyinDraft(
            env = envOov,
            expectedStableContactId = "quukk2026",
            targetText = "郦先生您好。",
            settleDelayMs = 0L,
        )
        assertTrue(rOov is WeChatEsp32PinyinDraftController.DraftOutcome.Aborted)
        assertEquals("HOMOPHONE_SEGMENT_PLAN_REQUIRED", (rOov as WeChatEsp32PinyinDraftController.DraftOutcome.Aborted).errorCode)
        assertTrue(envOov.esp32.sentCommands.isEmpty())

        // 6. Uncertain post-send bubble outcome -> UnknownNoRetry, single tap only!
        val envUnk = FakeDraftEnvironment().apply { confirmBubbleAfterSend = false }
        val stagedOk = WeChatEsp32PinyinDraftController.stageControlledPinyinDraft(
            env = envUnk,
            expectedStableContactId = "quukk2026",
            targetText = "你好。",
            settleDelayMs = 0L,
        ) as WeChatEsp32PinyinDraftController.DraftOutcome.ReadyForApproval
        val unkSend = WeChatEsp32PinyinDraftController.approveAndSendStagedDraft(envUnk, stagedOk.draft)
        assertTrue(unkSend is WeChatEsp32PinyinDraftController.SendApprovalOutcome.UnknownNoRetry)
        assertEquals(1, envUnk.sendTapCount)
    }
}
