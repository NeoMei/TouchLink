package com.touchlink.android.wechat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatVerifiedSendOcrTest {
    @Test
    fun canonicalCompareNormalizesFullWidthPunctuationAndSpaces() {
        val expected = "你好，酷客！我是梅雪峰客服，很高兴为你服务。请问有什么可以帮你的？"
        val ocrish = "你好, 酷客! 我是梅雪峰客服, 很高兴为你服务. 请问有什么可以帮你的?"
        assertTrue(WeChatVerifiedSendOcr.canonicalForCompare(expected) == WeChatVerifiedSendOcr.canonicalForCompare(ocrish))
    }

    @Test
    fun rightBubbleMatchesMultilineGroup() {
        val expected = "你好，酷客！我是梅雪峰客服，很高兴为你服务。请问有什么可以帮你的？"
        val multiline = "你好,酷客!我是梅雪峰客服,很高兴为你服务。请问有什么可以帮你的?"
        assertTrue(WeChatVerifiedSendOcr.rightBubbleMatchesText(multiline, expected))
        assertFalse(WeChatVerifiedSendOcr.rightBubbleMatchesText("你好,这是酷客发过来的消息", expected))
    }
}
