package com.touchlink.android.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatLiveResumePriorAnchorTest {

    private val priorTail = "你好请问蓝色衬衣还有货吗？"
    private val kukeNewMessage = "你好，这是酷客发过来的消息"

    private val inputBarObs = HistoryMediaBoundaryObservation(
        status = HistoryMediaBoundaryStatus.NONE,
        candidateCount = 0,
        frameWidthPx = 1080,
        frameHeightPx = 2376,
        avatarBoundsPx = intArrayOf(),
        mediaBoundsPx = intArrayOf(),
        avatarBoundsNorm = intArrayOf(),
        mediaBoundsNorm = intArrayOf(),
        hasNeutralBottomWhitespace = true,
        bottomWhitespacePx = 0,
        avatarInnerSamples = intArrayOf(),
        mediaInnerSamples = intArrayOf(),
        hasInputBarStructure = true,
        inputBarTopPx = 2220,
    )

    private fun withInputBar(list: List<OcrLineBlock>): List<OcrLineBlock> =
        list.mapIndexed { idx, b -> if (idx == 0) b.copy(historyMediaBoundaryObservation = inputBarObs) else b }

    private fun blocks(extraAfterAnchor: List<OcrLineBlock> = defaultNewBlocks()): List<OcrLineBlock> = withInputBar(listOf(
        OcrLineBlock("酷客", intArrayOf(440, 65, 490, 90)),
        OcrLineBlock("周一18:40", intArrayOf(430, 195, 510, 212)),
        OcrLineBlock("昨天13:56", intArrayOf(445, 545, 505, 565)),
        OcrLineBlock("你站着来回转圈，是在干嘛，一晚", intArrayOf(145, 595, 720, 625)),
        OcrLineBlock("上了，还没搞定吗？", intArrayOf(145, 630, 475, 655)),
        OcrLineBlock("08:23", intArrayOf(455, 683, 490, 700)),
        OcrLineBlock(priorTail, intArrayOf(145, 745, 735, 770), confidence = 0.97f),
        OcrLineBlock("19:08", intArrayOf(455, 818, 495, 833)),
    )) + extraAfterAnchor

    private fun defaultNewBlocks() = listOf(
        OcrLineBlock(kukeNewMessage, intArrayOf(145, 870, 775, 895), confidence = 1.0f),
    )

    @Test
    fun verifiedOperatorUsesSameFrameBubbleBeforeTheCommand() {
        val engine = WeChatLiveReceptionEngine()
        val now = 100_000L
        val ocr = withInputBar(listOf(
            OcrLineBlock("点点", intArrayOf(440, 65, 560, 90)),
            OcrLineBlock("这里是经理核对通知", intArrayOf(530, 668, 810, 692),
                bubbleId="old", hasBubbleContainerProof=true, provenBubbleSide=2),
            OcrLineBlock("10:56", intArrayOf(460, 815, 540, 831), confidence=0.51f),
            OcrLineBlock("接管001", intArrayOf(189,869,346,888), confidence=0.999f, bubbleId="cmd",
                hasBubbleContainerProof=true, provenBubbleSide=1),
        ))
        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(ocr, conservativeManagerMode=true)
        val previous = parsed.items.first { it.side == WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF }
        val res = engine.resumeInterruptedOcrWithPriorTailAnchor(
            ocrBlocks=ocr, input=input(now).copy(windowTitle="点点"), guardDecision=guard(now),
            contactSession=session(now).copy(role=ContactVerificationRole.MANAGER,
                stableContactId="DianDianMusic", displayTitle="点点", chatWindowTitle="点点"),
            wsOnline=true, screenUnlocked=true, priorTailAnchorText="", nowMs=now,
            explicitOneTimeUserConsent=true, resolvedOperatorAnchor=previous)
        assertTrue(res.errorCode, res.errorCode.isBlank())
        assertEquals("接管001",engine.peekAllPending().single().contentText)
    }

    @Test
    fun resumeSkipsCenteredTimeBarBetweenAnchorAndNewInbound() {
        val engine = WeChatLiveReceptionEngine()
        val nowMs = 100_000L
        val ocr = withInputBar(listOf(
            OcrLineBlock("酷客", intArrayOf(440, 65, 560, 90), confidence = 1.0f),
            OcrLineBlock(priorTail, intArrayOf(145, 745, 735, 770), confidence = 0.97f),
            // Strictly centered time bar (cx=500, marginLeft=480, marginRight=480 -> CENTER_SYSTEM)
            OcrLineBlock("19:08", intArrayOf(480, 818, 520, 833), confidence = 0.99f),
            OcrLineBlock(kukeNewMessage, intArrayOf(145, 870, 775, 895), confidence = 1.0f),
        ))
        val res = engine.resumeInterruptedOcrWithPriorTailAnchor(
            ocrBlocks = ocr,
            input = input(nowMs),
            guardDecision = guard(nowMs),
            contactSession = session(nowMs),
            wsOnline = true,
            screenUnlocked = true,
            priorTailAnchorText = priorTail,
            nowMs = nowMs,
            explicitOneTimeUserConsent = true,
        )
        assertTrue(res.messageZh, res.errorCode.isBlank())
        assertEquals(LiveReceptionStatus.ACTIVE, res.status)
        assertEquals(1, res.newlyQueuedCount)
        assertEquals(kukeNewMessage, engine.peekNextPending()?.contentText)
    }

    private fun guard(nowMs: Long) = GuardDecision(
        allowed = true,
        source = WeChatWindowSource.PRIMARY_VERIFIED,
        observedWechatId = "neomei",
        inAppAccountVerified = true,
    )

    private fun session(nowMs: Long, serverId: String = "ctv_fresh_kuke_1") = VerifiedContactSession(
        verificationId = "vfy_local_kuke_1",
        role = ContactVerificationRole.CUSTOMER,
        stableContactId = "quukk2026",
        displayTitle = "酷客",
        chatWindowTitle = "酷客",
        primaryWechatId = "neomei",
        sourceProof = SOURCE_PROOF_OCR_CONTACT_PROFILE,
        verifiedAtMs = nowMs - 10_000L,
        expiresAtMs = nowMs + 280_000L,
        serverVerificationId = serverId,
        subscriptionId = "svc_test_1",
        bindingVersion = 2,
        chatEntered = true,
        captureConsentMode = "explicit_one_time_user_consent",
        serverVerifiedAtMs = nowMs - 10_000L,
        serverExpiresAtMs = nowMs + 880_000L,
    )

    private fun input(nowMs: Long, winId: Int = 42) = WindowObservationInput(
        pkg = WECHAT_PACKAGE,
        activity = ".ui.LauncherUI",
        windowTitle = "酷客",
        windowId = winId,
        nowMs = nowMs,
        osWindowUserMatchPrimary = true,
    )

    @Test
    fun resumeQueuesOnlyBubblesBelowPriorTailAnchorUnderFreshReceipt() {
        val engine = WeChatLiveReceptionEngine()
        val nowMs = 100_000L
        val ocr = blocks(
            listOf(
                OcrLineBlock(kukeNewMessage, intArrayOf(145, 870, 775, 895), confidence = 1.0f),
                OcrLineBlock("好的我先看看", intArrayOf(330, 900, 650, 925), confidence = 0.98f),
            )
        )
        val res = engine.resumeInterruptedOcrWithPriorTailAnchor(
            ocrBlocks = ocr,
            input = input(nowMs),
            guardDecision = guard(nowMs),
            contactSession = session(nowMs),
            wsOnline = true,
            screenUnlocked = true,
            priorTailAnchorText = priorTail,
            nowMs = nowMs,
            explicitOneTimeUserConsent = true,
        )
        assertTrue(res.messageZh, res.errorCode.isBlank())
        assertEquals(LiveReceptionStatus.ACTIVE, res.status)
        assertEquals(1, res.newlyQueuedCount)
        val msg = engine.peekNextPending()
        assertEquals(kukeNewMessage, msg?.contentText)
        assertEquals("ctv_fresh_kuke_1", msg?.contactVerificationId)
        assertEquals("quukk2026", msg?.stableContactId)
        assertEquals(SOURCE_PROOF_OCR_LIVE_CHAT, msg?.sourceProof)
        assertEquals("explicit_one_time_user_consent", msg?.captureConsentMode)
        val wire = msg!!.toWirePayload()
        assertEquals("media_projection_verified_live_chat", wire.getString("source_proof"))
        assertEquals("explicit_one_time_user_consent", wire.getString("capture_consent_mode"))
        assertEquals("inbound", wire.getString("direction"))

        // Following normal incremental step must NOT re-queue baseline or already queued message
        val step2 = engine.stepFromOcr(
            ocrBlocks = ocr,
            input = input(nowMs + 5_000L),
            guardDecision = guard(nowMs + 5_000L),
            contactSession = session(nowMs + 5_000L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = nowMs + 5_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(0, step2.newlyQueuedCount)
    }

    @Test
    fun resumeRejectsWhenPriorTailAnchorMissingOrAmbiguous() {
        val nowMs = 200_000L
        val missingEngine = WeChatLiveReceptionEngine()
        val missing = missingEngine.resumeInterruptedOcrWithPriorTailAnchor(
            ocrBlocks = withInputBar(listOf(
                OcrLineBlock("酷客", intArrayOf(440, 65, 490, 90)),
                OcrLineBlock(kukeNewMessage, intArrayOf(145, 870, 775, 895), confidence = 1.0f),
            )),
            input = input(nowMs),
            guardDecision = guard(nowMs),
            contactSession = session(nowMs),
            wsOnline = true,
            screenUnlocked = true,
            priorTailAnchorText = priorTail,
            nowMs = nowMs,
            explicitOneTimeUserConsent = true,
        )
        assertEquals("RESUME_ANCHOR_NOT_FOUND", missing.errorCode)
        assertEquals(0, missing.newlyQueuedCount)
        assertNull(missingEngine.peekNextPending())

        val dupEngine = WeChatLiveReceptionEngine()
        val dup = dupEngine.resumeInterruptedOcrWithPriorTailAnchor(
            ocrBlocks = blocks(
                listOf(
                    OcrLineBlock(priorTail, intArrayOf(145, 825, 735, 850), confidence = 0.98f),
                    OcrLineBlock(kukeNewMessage, intArrayOf(145, 870, 775, 895), confidence = 1.0f),
                )
            ),
            input = input(nowMs),
            guardDecision = guard(nowMs),
            contactSession = session(nowMs),
            wsOnline = true,
            screenUnlocked = true,
            priorTailAnchorText = priorTail,
            nowMs = nowMs,
            explicitOneTimeUserConsent = true,
        )
        assertEquals("RESUME_ANCHOR_AMBIGUOUS", dup.errorCode)
        assertNull(dupEngine.peekNextPending())
    }

    @Test
    fun resumeRejectsLowConfidenceNewInboundOrWrongHeaderWithoutWipingContact() {
        val nowMs = 300_000L
        val lowConfEngine = WeChatLiveReceptionEngine()
        val lowConf = lowConfEngine.resumeInterruptedOcrWithPriorTailAnchor(
            ocrBlocks = blocks(
                listOf(OcrLineBlock("模糊来信", intArrayOf(145, 870, 555, 895), confidence = 0.55f))
            ),
            input = input(nowMs),
            guardDecision = guard(nowMs),
            contactSession = session(nowMs),
            wsOnline = true,
            screenUnlocked = true,
            priorTailAnchorText = priorTail,
            nowMs = nowMs,
            explicitOneTimeUserConsent = true,
        )
        assertEquals("OCR_LOW_CONFIDENCE", lowConf.errorCode)
        assertFalse(lowConf.contactSessionInvalidated)
        assertNull(lowConfEngine.peekNextPending())

        val wrongHeaderEngine = WeChatLiveReceptionEngine()
        val wrongBlocks = listOf(OcrLineBlock("别人", intArrayOf(440, 65, 490, 90))) + blocks().drop(1)
        val wrongHeader = wrongHeaderEngine.resumeInterruptedOcrWithPriorTailAnchor(
            ocrBlocks = wrongBlocks,
            input = input(nowMs),
            guardDecision = guard(nowMs),
            contactSession = session(nowMs),
            wsOnline = true,
            screenUnlocked = true,
            priorTailAnchorText = priorTail,
            nowMs = nowMs,
            explicitOneTimeUserConsent = true,
        )
        assertEquals("CHAT_CONTACT_MISMATCH", wrongHeader.errorCode)
        assertFalse(wrongHeader.contactSessionInvalidated)
        assertNull(wrongHeaderEngine.peekNextPending())
    }

    @Test
    fun contrastRecheckCropBottomDoesNotDoubleMultilineHeight() {
        // Two-line merged bubble block: y1=480, y2=574 must not expand to 480 + 94*2 = 668 (cropping next time bar).
        assertEquals(574, LocalScreenOcrCapture.computeContrastRecheckCropBottomNorm(intArrayOf(189, 480, 812, 574)))
        assertEquals(290, LocalScreenOcrCapture.computeContrastRecheckCropBottomNorm(intArrayOf(150, 230, 560, 290)))
        assertEquals(895, LocalScreenOcrCapture.computeContrastRecheckCropBottomNorm(intArrayOf(150, 860, 560, 920)))
        assertEquals(895, LocalScreenOcrCapture.computeContrastRecheckCropBottomNorm(intArrayOf(176, 888, 548, 910)))
        assertEquals(895, LocalScreenOcrCapture.computeContrastRecheckCropBottomNorm(intArrayOf(176, 905, 548, 935)))
    }

    private fun realisticTwoLineBubbleFrame(correctionApplied: Boolean, extra: List<OcrLineBlock> = emptyList()): List<OcrLineBlock> {
        val primary = "你站著来回转圈,是在干嘛,一晚" + "\n" + "上了，还没搞定吗？"
        val corrected = "你站着来回转圈，是在干嘛，一晚" + "\n" + "上了，还没搞定吗？"
        val blocks = withInputBar(
            listOf(
                OcrLineBlock("酷客", intArrayOf(440, 65, 560, 90), confidence = 1.0f),
                OcrLineBlock("周三 13:56", intArrayOf(440, 180, 560, 200), confidence = 0.99f),
                OcrLineBlock(
                    text = if (correctionApplied) corrected else primary,
                    boundsNorm = intArrayOf(189, 225, 812, 295),
                    confidence = if (correctionApplied) 0.7f else 0.53f,
                    secondaryText = corrected,
                    secondaryConfidence = 0.981f,
                    anchorPrimaryText = primary,
                ),
                OcrLineBlock("昨天 08:23", intArrayOf(440, 320, 560, 340), confidence = 0.99f),
                OcrLineBlock(priorTail, intArrayOf(189, 365, 735, 405), confidence = 0.98f),
            )
        )
        return blocks + extra
    }

    @Test
    fun verifiedTwoLineSecondaryCorrectionKeepsStableAnchorAndQueuesOnlyNewInbound() {
        // After contrast recheck matches the secondary result, the block becomes high-confidence and
        // its anchor hash must equal the anchor hash when correction is not applied on another frame.
        val correctedParsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
            realisticTwoLineBubbleFrame(correctionApplied = true),
        )
        assertTrue(correctedParsed.ok)
        assertFalse(correctedParsed.hasLowConfidenceInbound)
        assertFalse(correctedParsed.hasUncertainNoticeOrBubble)

        val engine = WeChatLiveReceptionEngine()
        val nowMs = 400_000L
        val base = engine.enableFromOcr(
            ocrBlocks = realisticTwoLineBubbleFrame(correctionApplied = true),
            input = input(nowMs),
            guardDecision = guard(nowMs),
            contactSession = session(nowMs),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = nowMs,
            explicitOneTimeUserConsent = true,
        )
        assertTrue(base.messageZh, base.errorCode.isBlank())
        assertEquals(LiveReceptionStatus.ACTIVE, base.status)
        assertEquals(0, base.newlyQueuedCount)

        val withNew = realisticTwoLineBubbleFrame(
            correctionApplied = true,
            extra = listOf(OcrLineBlock(kukeNewMessage, intArrayOf(189, 430, 650, 470), confidence = 0.99f)),
        )
        val step = engine.stepFromOcr(
            ocrBlocks = withNew,
            input = input(nowMs + 2_000L),
            guardDecision = guard(nowMs + 2_000L),
            contactSession = session(nowMs + 2_000L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = nowMs + 2_000L,
            explicitOneTimeUserConsent = true,
        )
        assertTrue(step.messageZh, step.errorCode.isBlank())
        assertEquals(LiveReceptionStatus.ACTIVE, step.status)
        assertEquals(1, step.newlyQueuedCount)
        assertEquals(kukeNewMessage, engine.peekNextPending()?.contentText)

        val repeat = engine.stepFromOcr(
            ocrBlocks = withNew,
            input = input(nowMs + 3_000L),
            guardDecision = guard(nowMs + 3_000L),
            contactSession = session(nowMs + 3_000L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = nowMs + 3_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(0, repeat.newlyQueuedCount)
    }

    @Test
    fun orthographicVariantCorroborationAcceptsHighConfidenceSecondaryVariantOnly() {
        val good = OcrLineBlock(
            text = "你站著来回转圈,是在干嘛,一晚",
            boundsNorm = intArrayOf(189, 225, 812, 260),
            confidence = 0.534f,
            secondaryText = "你站着来回转圈，是在干嘛，一晚",
            secondaryConfidence = 0.981f,
        )
        assertTrue(WeChatChatBackfillVerifier.hasOrthographicVariantCorroboration(good))
        assertTrue(WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(good))
        assertFalse(LocalScreenOcrCapture.shouldRunContrastConflictMlKitRecheck(good))

        // Homophone typo (清 vs 请 / 间 vs 问) must never be treated as orthographic variant.
        assertFalse(
            WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(
                good.copy(
                    text = "清间有现货吗现在可以发货吗",
                    secondaryText = "请问有现货吗现在可以发货吗",
                    secondaryConfidence = 0.999f,
                ),
            ),
        )
        // Secondary pass must be >= 0.96.
        assertFalse(
            WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(good.copy(secondaryConfidence = 0.94f)),
        )
        // More than one differing character must be rejected.
        assertFalse(
            WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(
                good.copy(text = "你站著来回转圈,是在干麻,一晚"),
            ),
        )
        // Short strings (<8 CJK) must be rejected.
        assertFalse(
            WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(
                good.copy(
                    text = "你站著在这",
                    secondaryText = "你站着在这",
                    boundsNorm = intArrayOf(189, 225, 420, 260),
                ),
            ),
        )
        // WeChat ID labels never bypass strict matching.
        assertFalse(
            WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(
                good.copy(text = "微信号著quukk2026x", secondaryText = "微信号着quukk2026x"),
            ),
        )
    }

    @Test
    fun twoSeparatePhysicalLinesWithOrthographicVariantEnableLiveBaseline() {
        fun frame(extra: List<OcrLineBlock> = emptyList()) = withInputBar(
            listOf(
                OcrLineBlock("酷客", intArrayOf(440, 65, 560, 90), confidence = 1.0f),
                OcrLineBlock("昨天 08:23", intArrayOf(440, 180, 560, 200), confidence = 0.99f),
                OcrLineBlock(
                    text = "你站著来回转圈,是在干嘛,一晚",
                    boundsNorm = intArrayOf(189, 225, 812, 260),
                    confidence = 0.534f,
                    secondaryText = "你站着来回转圈，是在干嘛，一晚",
                    secondaryConfidence = 0.981f,
                ),
                OcrLineBlock(
                    text = "上了,还没搞定吗?",
                    boundsNorm = intArrayOf(189, 263, 560, 298),
                    confidence = 0.99f,
                ),
            ) + extra,
        )
        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(frame())
        assertTrue(parsed.ok)
        assertFalse(parsed.hasLowConfidenceInbound)

        val engine = WeChatLiveReceptionEngine()
        val nowMs = 500_000L
        val base = engine.enableFromOcr(
            ocrBlocks = frame(),
            input = input(nowMs),
            guardDecision = guard(nowMs),
            contactSession = session(nowMs),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = nowMs,
            explicitOneTimeUserConsent = true,
        )
        assertTrue(base.messageZh, base.errorCode.isBlank())
        assertEquals(LiveReceptionStatus.ACTIVE, base.status)

        val step = engine.stepFromOcr(
            ocrBlocks = frame(listOf(OcrLineBlock(kukeNewMessage, intArrayOf(189, 330, 650, 370), confidence = 0.99f))),
            input = input(nowMs + 2_000L),
            guardDecision = guard(nowMs + 2_000L),
            contactSession = session(nowMs + 2_000L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = nowMs + 2_000L,
            explicitOneTimeUserConsent = true,
        )
        assertTrue(step.messageZh, step.errorCode.isBlank())
        assertEquals(LiveReceptionStatus.ACTIVE, step.status)
        assertEquals(1, step.newlyQueuedCount)
        assertEquals(kukeNewMessage, engine.peekNextPending()?.contentText)
    }

    @Test
    fun contrastMatchCanonicalizesCjkAdjacentDashToYiForInkStroke() {
        assertEquals(
            WeChatChatBackfillVerifier.canonicalizeCjkSentencePunctuationLine("你站着来回转圈，是在干嘛，一晚"),
            LocalScreenOcrCapture.canonicalizeForContrastMatch("你站着来回转圈,是在干嘛,-晚"),
        )
        assertEquals("转圈一是在干嘛一晚了", LocalScreenOcrCapture.canonicalizeForContrastMatch("转圈-是在干嘛-晚了"))
        assertEquals(
            LocalScreenOcrCapture.canonicalizeForContrastMatch("你站着来回转圈，是在干嘛，一晚"),
            LocalScreenOcrCapture.canonicalizeForContrastMatch("你站著来回转圈,是在干嘛,一晚"),
        )
        // Pure ASCII codes without adjacent CJK keep '-' intact.
        assertEquals("货号A-1", LocalScreenOcrCapture.canonicalizeForContrastMatch("货号A-1"))
    }

    @Test
    fun crossEngineSingleCharConfirmationRequiresRepeatedAgreementAndHighSecondaryConfidence() {
        val sec = LocalScreenOcrCapture.canonicalizeForContrastMatch("你好请问蓝色衬衣还有货吗?")!!
        val mlkit = LocalScreenOcrCapture.canonicalizeForContrastMatch("你好请问蓝色村衣还有货吗?")!!
        assertTrue(LocalScreenOcrCapture.isCrossEngineSingleCharConfirmed(listOf(mlkit, mlkit, mlkit), sec, 0.991f))
        // Single isolated ML Kit sample only -> reject.
        assertFalse(LocalScreenOcrCapture.isCrossEngineSingleCharConfirmed(listOf(mlkit, "其他不同结果文字甲乙丙丁戊"), sec, 0.991f))
        // Low secondary confidence -> reject.
        assertFalse(LocalScreenOcrCapture.isCrossEngineSingleCharConfirmed(listOf(mlkit, mlkit), sec, 0.97f))
        // Punctuation difference must never pass.
        val mlkitPunct = LocalScreenOcrCapture.canonicalizeForContrastMatch("你好请问蓝色衬衣还有货吗!")!!
        assertFalse(LocalScreenOcrCapture.isCrossEngineSingleCharConfirmed(listOf(mlkitPunct, mlkitPunct), sec, 0.99f))
        // Short line (<12 chars) -> reject.
        val shortSec = LocalScreenOcrCapture.canonicalizeForContrastMatch("请问有货吗?")!!
        val shortMl = LocalScreenOcrCapture.canonicalizeForContrastMatch("清问有货吗?")!!
        assertFalse(LocalScreenOcrCapture.isCrossEngineSingleCharConfirmed(listOf(shortMl, shortMl), shortSec, 0.99f))
    }
}
