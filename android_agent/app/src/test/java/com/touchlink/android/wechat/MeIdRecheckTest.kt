package com.touchlink.android.wechat

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MeIdRecheckTest {
    private val expected = "winter_3"
    private val verifier = WeChatChatBackfillVerifier
    private val original = OcrLineBlock(
        "微信号: winter_3", intArrayOf(255, 140, 694, 160), 0.65f,
        secondaryText = "微信号：winter_3", secondaryConfidence = 0.99f,
    )
    private val page = listOf(
        original,
        OcrLineBlock("服务", intArrayOf(130, 310, 235, 330)),
        OcrLineBlock("设置", intArrayOf(130, 610, 235, 630)),
        OcrLineBlock("微信", intArrayOf(80, 945, 170, 965)),
        OcrLineBlock("通讯录", intArrayOf(310, 945, 450, 965)),
    )

    private fun check(blocks: List<OcrLineBlock>, vararg crop: OcrLineBlock) = runBlocking {
        verifier.recheckMeId(blocks) { crop.toList() }
    }

    @Test
    fun separatorDifferenceNeedsIndependentCropEvidenceAndExactAccount() {
        assertEquals("OCR_LOW_CONFIDENCE", verifier.verifyMeTabFromOcr(page, expected).errorCode)
        for (crop in listOf(
            original.copy(confidence = 0.79f, secondaryText = "", secondaryConfidence = 0f),
            original.copy(text = "微信倌号: winter_3"),
            original.copy(text = "微信号：winter_3"),
        )) {
            val checked = check(page, crop)
            assertTrue(verifier.verifyMeTabFromOcr(checked, expected).ok)
            assertFalse(verifier.verifyMeTabFromOcr(checked, "winter_2").ok)
            assertEquals(original.text, checked.first().text)
            assertEquals(original.confidence, checked.first().confidence)
            assertFalse(verifier.hasCorroboratedTextConfidence(checked.first(), true))
        }
    }

    @Test
    fun neverResolveDifferentIdsOrAnUnreliableCropByGuessing() {
        val weak = original.copy(secondaryConfidence = 0.4f)
        for (other in listOf("Winter_3", "winter_8", "winter-3", "winter_30", "winter_ 3", "winter_*")) {
            val conflict = original.copy(secondaryText = "微信号：$other")
            assertFalse(verifier.verifyMeTabFromOcr(check(page, conflict), expected).ok)
            assertFalse(verifier.verifyMeTabFromOcr(check(listOf(conflict) + page.drop(1), original), expected).ok)
        }
        for (blocks in listOf(check(page, weak), check(page), check(page, original, original))) {
            assertFalse(verifier.verifyMeTabFromOcr(blocks, expected).ok)
        }
    }

    @Test
    fun doNotRereadChatsProfilesDuplicateIdsOrInvalidScores() = runBlocking {
        for (blocks in listOf(
            page + original,
            page + OcrLineBlock("发消息", intArrayOf(400, 710, 590, 740)),
            page + OcrLineBlock("输入消息", intArrayOf(140, 865, 365, 895)),
            page + OcrLineBlock("文字", intArrayOf(140, 430, 320, 460), hasBubbleContainerProof = true),
            listOf(original.copy(confidence = Float.NaN)) + page.drop(1),
            listOf(original.copy(confidence = 0f)) + page.drop(1),
            listOf(original.copy(confidence = 0.96f)) + page.drop(1),
            listOf(original.copy(text = "微信号：winter_3")) + page.drop(1),
            page.take(1),
        )) {
            assertSame(blocks, verifier.recheckMeId(blocks) { error("unexpected crop") })
        }
    }

    @Test
    fun isolatedLeadingStrokeRequiresCleanLabelOnBothIndependentReads() {
        val stroke = original.copy(text = "|微信号: winter_3")
        val noisy = listOf(stroke) + page.drop(1)
        assertFalse(verifier.verifyMeTabFromOcr(noisy, expected).ok)
        assertTrue(verifier.verifyMeTabFromOcr(check(noisy, original), expected).ok)
        assertFalse(verifier.verifyMeTabFromOcr(check(noisy, stroke), expected).ok)
        assertFalse(verifier.verifyMeTabFromOcr(check(noisy, original.copy(confidence = 0f)), expected).ok)
        assertFalse(verifier.verifyMeTabFromOcr(check(noisy, original.copy(text = "微信号: winter_8")), expected).ok)
        for (bad in listOf("我的微信号: winter_3", "微信号: winter_ 3", "|微信号: winter_4")) {
            val other = listOf(stroke.copy(text = bad)) + page.drop(1)
            assertFalse(verifier.verifyMeTabFromOcr(check(other, original), expected).ok)
        }
    }

    @Test
    fun recheckHoldsOriginalFrameUntilItsOneReadCompletes() = runBlocking {
        var recycled = 0
        var calls = 0
        val result = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1000, heightPx = 1000,
            pixelReader = { _, _ -> 0xffffffff.toInt() },
            recycleBitmap = { recycled++ },
            secondPassFactory = { null },
            meRowReader = {
                assertEquals(0, recycled)
                calls++
                listOf(original)
            },
            startRecognition = { _, done -> done(Result.success(page)) {} },
        )
        assertTrue(verifier.verifyMeTabFromOcr(result, expected).ok)
        assertEquals(1, recycled)
        assertEquals(1, calls)
    }

    @Test
    fun highScoreWithSpuriousStrokeNeedsBothModelsAndAnExplicitRowReader() = runBlocking {
        val stroke = original.copy(text = "|微信号: winter_3", confidence = .81f, secondaryText = "", secondaryConfidence = 0f)
        val blocks = listOf(stroke) + page.drop(1)
        var peerCalls = 0
        suspend fun run(enabled: Boolean): List<OcrLineBlock> = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1000, heightPx = 1000,
            pixelReader = { _, _ -> 0xffffffff.toInt() },
            recycleBitmap = {},
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(
                        widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult {
                        peerCalls++
                        return LocalScreenOcrCapture.SecondaryLineResult(original.secondaryText, .99f)
                    }
                    override fun close() = Unit
                }
            },
            meRowReader = if (enabled) { _ -> listOf(original.copy(confidence = .9f)) } else null,
            startRecognition = { _, done -> done(Result.success(blocks)) {} },
        )
        assertFalse(verifier.verifyMeTabFromOcr(run(false), expected).ok)
        assertEquals(0, peerCalls)
        assertFalse(verifier.verifyMeTabFromOcr(check(blocks, original), expected).ok)
        assertTrue(verifier.verifyMeTabFromOcr(run(true), expected).ok)
        assertEquals(1, peerCalls)
    }
}
