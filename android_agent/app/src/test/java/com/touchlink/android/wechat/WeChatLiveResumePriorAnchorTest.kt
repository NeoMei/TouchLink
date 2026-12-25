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
}
