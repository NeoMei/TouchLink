package com.touchlink.android.wechat

import org.junit.Assert.assertEquals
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

    @Test
    fun clusterRightBubbleGroupsSeparatesAdjacentBubblesButMergesWrappedLines() {
        fun line(text: String, left: Int, top: Int, right: Int, bottom: Int) = OcrLineBlock(
            text = text,
            boundsNorm = intArrayOf(left, top, right, bottom),
            confidence = 0.9f,
        )
        // Measured geometry from burst10-inside.png on da9b6817:
        // Separate LEFT_INBOUND bubbles sit ~41-42 norm units apart vertically,
        // while wrapped lines inside the RIGHT_SELF green bubble sit ~7-8 norm units apart.
        val blocks = listOf(
            line("快速消息回复测试 9", 189, 645, 562, 662),
            line("快速消息回复测试 10", 189, 704, 578, 721),
            line("您刚连发的测试消息（1～9）都已", 186, 821, 792, 840),
            line("收到，回复正常。还有其他需要咨", 186, 847, 792, 864),
            line("询的吗？", 186, 872, 330, 889),
        )
        val groups = WeChatVerifiedSendOcr.clusterRightBubbleGroups(blocks)
        assertEquals(3, groups.size)
        assertEquals("快速消息回复测试9", groups[0].text)
        assertEquals("快速消息回复测试10", groups[1].text)
        val expected = "您刚连发的测试消息（1～9）都已收到，回复正常。还有其他需要咨询的吗？"
        assertTrue(VerifiedSendOcrPolicy.isRightBubbleGroup(groups[2].bounds))
        assertTrue(WeChatVerifiedSendOcr.rightBubbleMatchesText(groups[2].text, expected))
    }

    @Test
    fun clusterRightBubbleGroupsMergesOffsetShortWrappedTailInsideWideBubble() {
        fun line(text: String, left: Int, top: Int, right: Int, bottom: Int) = OcrLineBlock(
            text = text,
            boundsNorm = intArrayOf(left, top, right, bottom),
            confidence = 0.9f,
        )
        val blocks = listOf(
            line("您刚发的几条消息都收到了，最新这句确认没有其他问题，选项为", 171, 665, 819, 784),
            line("(A)。", 275, 802, 286, 807),
        )
        val groups = WeChatVerifiedSendOcr.clusterRightBubbleGroups(blocks)
        assertEquals(1, groups.size)
        val expected = "您刚发的几条消息都收到了，最新这句确认没有其他问题，选项为（A）。"
        assertTrue(VerifiedSendOcrPolicy.isRightBubbleGroup(groups[0].bounds))
        assertTrue(WeChatVerifiedSendOcr.rightBubbleMatchesText(groups[0].text, expected))
    }
}
