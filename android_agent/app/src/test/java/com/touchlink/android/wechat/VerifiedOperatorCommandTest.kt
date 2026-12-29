package com.touchlink.android.wechat

import org.junit.Assert.*
import org.junit.Test

class VerifiedOperatorCommandTest {
    @Test fun onlyConfirmedCommandMatches() {
        val id = VerifiedOperatorCommand.digest("manager|customer|回 037 谢谢分享")
        fun read(raw: String) = VerifiedOperatorCommand.confirmed(raw, "manager", "customer", id)
        assertEquals("回 037 谢谢分享", read("回037谢谢分享"))
        assertEquals("回 037 谢谢分享", read("回 037 谢谢分享"))
        assertNull(read("回 038 谢谢分享"))
        assertNull(read("回 037 谢谢分享。"))
        assertNull(read("回 037 谢谢\n分享"))
        assertNull(VerifiedOperatorCommand.confirmed("回 037 谢谢分享", "manager", "another", id))
        assertNull(VerifiedOperatorCommand.confirmed("回 037 谢谢分享", "other", "customer", id))
    }

    @Test fun preservesLeadingZeroSupportsHistoryAndRefusesAmbiguousSyntax() {
        assertEquals("接管 037", VerifiedOperatorCommand.canonical("接管037"))
        assertEquals("记录 002", VerifiedOperatorCommand.canonical("记录002"))
        assertEquals("记录 002 2", VerifiedOperatorCommand.canonical("记录 002 第2页"))
        assertEquals("交还 037", VerifiedOperatorCommand.canonical("交还 037"))
        assertNull(VerifiedOperatorCommand.canonical("接管 037 交还"))
        assertNull(VerifiedOperatorCommand.canonical("回 037"))
        assertNull(VerifiedOperatorCommand.canonical("接管O37"))
        assertNull(VerifiedOperatorCommand.canonical("回 0371234"))
    }

    @Test fun physicalDeviceCommandRequiresTwoMatchingOcrReadings() {
        val line = OcrLineBlock(
            "接管 001",
            intArrayOf(189, 869, 346, 888),
            confidence = 0.609f,
            secondaryText = "接管001",
            secondaryConfidence = 0.999f,
        )
        assertTrue(VerifiedOperatorCommand.corroborated(line))
        assertTrue(VerifiedOperatorCommand.corroborated(line.copy(text = "记录 002", secondaryText = "记录002")))
        assertTrue(VerifiedOperatorCommand.corroborated(line.copy(text = "回 001 谢谢分享", secondaryText = "回001谢谢分享")))
        assertFalse(VerifiedOperatorCommand.corroborated(line.copy(secondaryText = "接管007")))
        assertFalse(VerifiedOperatorCommand.corroborated(line.copy(secondaryConfidence = 0.65f)))
        assertFalse(VerifiedOperatorCommand.corroborated(line.copy(text = "回 001 好的", secondaryText = "回001好的啊")))
        assertFalse(VerifiedOperatorCommand.corroborated(line.copy(text = "你好", secondaryText = "你好")))
    }

    @Test fun extractCandidateRescuesShortVerbButBlocksConflictsAndReplyGuessing() {
        // 1. Secondary rescues short Chinese verb misread when digits match and primary confidence is medium
        val verbRescue = VerifiedOperatorCommand.extractCandidate(
            OcrLineBlock(
                "按管 002",
                intArrayOf(189, 869, 346, 888),
                confidence = 0.62f,
                secondaryText = "接管002",
                secondaryConfidence = 0.998f,
            )
        )
        assertTrue(verbRescue is VerifiedOperatorCommand.CandidateResult.Ready)
        val rescued = verbRescue as VerifiedOperatorCommand.CandidateResult.Ready
        assertTrue(rescued.rescuedBySecondary)
        assertEquals("接管 002", rescued.command.canonicalText)
        assertEquals("接管002", rescued.effectiveLine.text)
        assertEquals("接管 002（副引擎纠错）", rescued.command.redactedSummary(rescued.rescuedBySecondary))

        // 2. Secondary rescues `记录 002` verb misread ("记求 002" -> "记录 002")
        val histRescue = VerifiedOperatorCommand.extractCandidate(
            OcrLineBlock(
                "记求 002",
                intArrayOf(189, 869, 346, 888),
                confidence = 0.58f,
                secondaryText = "记录 002",
                secondaryConfidence = 0.996f,
            )
        )
        assertTrue(histRescue is VerifiedOperatorCommand.CandidateResult.Ready)
        assertEquals("记录 002", (histRescue as VerifiedOperatorCommand.CandidateResult.Ready).command.canonicalText)

        // 3. Digit conflict MUST fail closed with Conflict
        val digitConflict = VerifiedOperatorCommand.extractCandidate(
            OcrLineBlock(
                "接管 002",
                intArrayOf(189, 869, 346, 888),
                confidence = 0.91f,
                secondaryText = "接管 007",
                secondaryConfidence = 0.99f,
            )
        )
        assertTrue(digitConflict is VerifiedOperatorCommand.CandidateResult.Conflict)

        // 4. Reply body disagreement MUST fail closed with Conflict (never leak raw reply text in summary)
        val replyConflict = VerifiedOperatorCommand.extractCandidate(
            OcrLineBlock(
                "回 002 可以退款",
                intArrayOf(189, 869, 520, 888),
                confidence = 0.93f,
                secondaryText = "回 002 不可退款",
                secondaryConfidence = 0.97f,
            )
        )
        assertTrue(replyConflict is VerifiedOperatorCommand.CandidateResult.Conflict)

        // 5. Reply command where primary failed MUST NOT be rescued from secondary alone
        val replyNoGuess = VerifiedOperatorCommand.extractCandidate(
            OcrLineBlock(
                "回 002",
                intArrayOf(189, 869, 520, 888),
                confidence = 0.60f,
                secondaryText = "回 002 猜测正文",
                secondaryConfidence = 0.995f,
            )
        )
        assertTrue(replyNoGuess is VerifiedOperatorCommand.CandidateResult.Conflict)

        // 6. Corroborated reply redacts body length only in summary
        val replyOk = VerifiedOperatorCommand.extractCandidate(
            OcrLineBlock(
                "回 002 谢谢您的反馈",
                intArrayOf(189, 869, 520, 888),
                confidence = 0.88f,
                secondaryText = "回002谢谢您的反馈",
                secondaryConfidence = 0.995f,
            )
        )
        assertTrue(replyOk is VerifiedOperatorCommand.CandidateResult.Ready)
        val readyReply = replyOk as VerifiedOperatorCommand.CandidateResult.Ready
        assertEquals("代回 002（6字）", readyReply.command.redactedSummary())
        assertFalse(readyReply.command.redactedSummary().contains("谢谢"))
    }

    @Test fun validSecondaryReadingNeedsIndependentDigestAndMatchingDigits() {
        val line = OcrLineBlock(
            "按管 001",
            intArrayOf(189, 869, 346, 888),
            confidence = 0.609f,
            secondaryText = "接管001",
            secondaryConfidence = 0.999f,
        )
        fun select(l: OcrLineBlock, customer: String = "c") = VerifiedOperatorCommand.selectReading(
            l,
            "m",
            customer,
            VerifiedOperatorCommand.digest("m|c|接管 001"),
        )
        assertEquals("接管001", select(line).text)
        assertEquals(0.999f, select(line).confidence)
        assertSame(line, select(line, "not-c"))
        assertEquals("按管 001", select(line.copy(secondaryText = "按管001")).text)
        assertEquals("按管 007", select(line.copy(text = "按管 007")).text)
        assertEquals("按管 001", select(line.copy(secondaryConfidence = 0.8f)).text)
    }

    @Test fun dispatchRequiresFreshMatchingCustomerReceipt() {
        val msg = LiveInboundMessage("m", "d", "回 037 好的", "t", 1000L, "经理", "me", "mgr", "operator", "s", 2, "op")
        val p = VerifiedOperatorCommand.Pending(msg, "customer", 5000L)
        val c = VerifiedContactSession(
            "v",
            ContactVerificationRole.CUSTOMER,
            "customer",
            "客户",
            primaryWechatId = "me",
            verifiedAtMs = 1500L,
            serverVerificationId = "cv",
            subscriptionId = "s",
            bindingVersion = 2,
            serverExpiresAtMs = 6000L,
        )
        assertTrue(p.matches(c, 2000L))
        assertFalse(p.matches(c, 5000L))
        assertFalse(p.matches(c.copy(verifiedAtMs = 900L), 2000L))
        assertFalse(p.matches(c.copy(primaryWechatId = "other"), 2000L))
        assertFalse(p.matches(c.copy(stableContactId = "other"), 2000L))
        assertFalse(p.matches(c.copy(androidUserId = 999), 2000L))
        assertFalse(p.matches(c.copy(bindingVersion = 3), 2000L))
        assertFalse(p.matches(c.copy(serverVerificationId = ""), 2000L))
    }

    private fun item(side: WeChatChatBackfillVerifier.ChatBubbleSide, text: String, idx: Int) =
        WeChatChatBackfillVerifier.ParsedChatItem(
            side = side,
            text = text,
            msgType = "text",
            sectionTimeHint = "",
            bounds = intArrayOf(150, 150 + idx * 100, 600, 210 + idx * 100),
            confidence = 0.9f,
        )

    @Test fun selectsValidCommandBeforeNonCommandAndExecutesBurstInFifoPastReceipts() {
        val left = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
        val right = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF

        // Valid 接管 003 followed immediately by malformed 003，你好... must NOT be dropped.
        val visibleMalformedTail = listOf(
            item(right, "[003] 梅雪峰·003·酷客，等待接管。回复 接管 003", 0),
            item(left, "接管 003", 1),
            item(left, "003，你好，我是人工客服，请问有什么问题", 2),
        )
        assertEquals(
            1,
            VerifiedOperatorCommand.selectPendingOperatorCommandIndex(visibleMalformedTail) { _, _ -> false },
        )

        // Burst of 接管 003 + 回 003 你好 executes in FIFO order, even after a non-terminal [003] receipt lands below.
        val visibleBurstWithReceipt = listOf(
            item(right, "梅雪峰·003·酷客，等待接管。回复 接管 003", 0),
            item(left, "接管 003", 1),
            item(left, "回 003 你好", 2),
            item(right, "[003] 「酷客」记录（第 1/1 页）", 3),
        )
        val submitted = mutableSetOf<String>()
        val first = VerifiedOperatorCommand.selectPendingOperatorCommandIndex(visibleBurstWithReceipt) { a, c ->
            "$a|${c.canonicalText}" in submitted
        }
        assertEquals(1, first)
        submitted.add("${visibleBurstWithReceipt[0].text}|接管 003")

        val second = VerifiedOperatorCommand.selectPendingOperatorCommandIndex(visibleBurstWithReceipt) { a, c ->
            "$a|${c.canonicalText}" in submitted
        }
        assertEquals(2, second)
        submitted.add("${visibleBurstWithReceipt[1].text}|回 003 你好")

        assertNull(
            VerifiedOperatorCommand.selectPendingOperatorCommandIndex(visibleBurstWithReceipt) { a, c ->
                "$a|${c.canonicalText}" in submitted
            },
        )
    }

    @Test fun parsesVoicePunctuationAndHandlesStickyRepliesAfterTakeover() {
        val left = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
        val right = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF

        assertEquals(
            "回 003 你收到我发的信息了吗？",
            VerifiedOperatorCommand.parse("回 003，你收到我发的信息了吗？")?.canonicalText,
        )
        assertEquals(
            "回 003 你好",
            VerifiedOperatorCommand.parse("回003: 你好")?.canonicalText,
        )
        assertEquals("接管 003", VerifiedOperatorCommand.parse("接管 003。")?.canonicalText)
        assertEquals("交还 003", VerifiedOperatorCommand.parse("交还003！")?.canonicalText)

        // Does NOT re-scan old 接管 003 above `[003] 已接管`, and DOES accept bare-text sticky reply below it!
        val afterTakeover = listOf(
            item(right, "梅雪峰·003·酷客，等待接管。回复 接管 003", 0),
            item(left, "接管 003", 1),
            item(right, "[003] 已接管客户「酷客」", 2),
        )
        assertNull(
            VerifiedOperatorCommand.selectPendingOperatorEntry(afterTakeover, allowStickyReply = true) { _, _ -> false },
        )
        val stickyScreen = afterTakeover + item(left, "你好，请问有什么问题？", 3)
        val entry = VerifiedOperatorCommand.selectPendingOperatorEntry(stickyScreen, allowStickyReply = true) { _, _ -> false }
        assertTrue(entry is VerifiedOperatorCommand.PendingEntry.StickyReply)
        assertEquals("你好，请问有什么问题？", entry?.canonicalText)

        // After `[003] 已交还`, sticky mode is OFF again!
        val afterRelease = stickyScreen + item(right, "[003] 已交还客户「酷客」", 4) + item(left, "随便一句话", 5)
        assertFalse(VerifiedOperatorCommand.isStickyTakeoverActive(afterRelease))
        assertNull(
            VerifiedOperatorCommand.selectPendingOperatorEntry(afterRelease, allowStickyReply = true) { _, _ -> false },
        )

        // Real live receipts: `已处于您的人工接管中` and `新消息(#2307)` keep sticky mode ON
        // and stop backward scanning so older messages above the receipt are NOT re-sent.
        val liveForwardScreen = listOf(
            item(left, "酷客，你接到看到我说话了吗？", 0),
            item(right, "[003] 客户「酷客」已处于您的人工接管中 (v8)", 1),
            item(right, "[003] 客户「酷客」新消息(#2307): 我要转人工", 2),
            item(left, "嗯，我已经对接了。", 3),
        )
        assertTrue(VerifiedOperatorCommand.isStickyTakeoverActive(liveForwardScreen))
        val liveEntry = VerifiedOperatorCommand.selectPendingOperatorEntry(liveForwardScreen, allowStickyReply = true) { _, _ -> false }
        assertTrue(liveEntry is VerifiedOperatorCommand.PendingEntry.StickyReply)
        assertEquals(3, liveEntry?.index)
        assertEquals("嗯，我已经对接了。", liveEntry?.canonicalText)

        // Wrapped receipt tail `(非客户已读回执)` / Traditional OCR `(非客戶已读回执)` must NEVER be forwarded!
        assertTrue(VerifiedOperatorCommand.isLikelyReceiptEchoText("(非客戶已读回执)"))
        val echoScreen = liveForwardScreen + item(left, "(非客户已读回执)", 4)
        assertNull(
            VerifiedOperatorCommand.selectPendingOperatorEntry(echoScreen, allowStickyReply = true) { a, t ->
                a == liveForwardScreen[2].text && t == "嗯，我已经对接了。"
            },
        )
    }

    @Test fun stopsBeforeNonReceiptSelfBubbleToPreventReplay() {
        val left = WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
        val right = WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
        val visible = listOf(
            item(right, "梅雪峰·003·酷客，等待接管。回复 接管 003", 0),
            item(left, "接管 003", 1),
            item(right, "我是人工客服，你有什么问题", 2),
        )
        assertNull(
            VerifiedOperatorCommand.selectPendingOperatorCommandIndex(visible) { _, _ -> false },
        )
    }
}
