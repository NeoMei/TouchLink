package com.touchlink.android.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatOcrChatNavigatorTest {

    private fun blk(text: String, left: Int, top: Int, right: Int, bottom: Int): OcrLineBlock {
        return OcrLineBlock(
            text = text,
            boundsNorm = intArrayOf(left, top, right, bottom),
            confidence = 0.96f,
        )
    }

    private fun frameOf(vararg blocks: OcrLineBlock): WeChatOcrChatNavigator.WindowOcrFrame {
        return WeChatOcrChatNavigator.WindowOcrFrame(
            windowId = 101,
            windowTitle = "微信",
            osWindowUserMatchPrimary = true,
            visibleWindows = emptyList(),
            blocks = blocks.toList(),
        )
    }

    @Test
    fun classifyScreenDistinguishesHomeListOtherMainTabAndSearchPage() {
        val homeFrame = frameOf(
            blk("微信(1)", 60, 55, 220, 95),
            blk("酷客", 190, 210, 320, 250),
            blk("请问蓝色衬衣有货吗", 190, 260, 560, 295),
            blk("微信", 90, 935, 165, 970),
            blk("通讯录", 335, 935, 420, 970),
            blk("发现", 585, 935, 660, 970),
            blk("我", 845, 935, 895, 970),
        )
        val homeKind = WeChatOcrChatNavigator.classifyScreen(homeFrame)
        assertTrue("Expected HomeList but got $homeKind", homeKind is WeChatOcrChatNavigator.PrimaryScreenKind.HomeList)

        val meFrame = frameOf(
            blk("梅雪峰", 260, 175, 420, 220),
            blk("微信号：neomei", 260, 235, 520, 270),
            blk("服务", 160, 380, 260, 415),
            blk("设置", 160, 680, 260, 715),
            blk("微信", 90, 935, 165, 970),
            blk("通讯录", 335, 935, 420, 970),
            blk("发现", 585, 935, 660, 970),
            blk("我", 845, 935, 895, 970),
        )
        val meKind = WeChatOcrChatNavigator.classifyScreen(meFrame)
        assertTrue("Expected OtherMainTab on Me screen but got $meKind", meKind is WeChatOcrChatNavigator.PrimaryScreenKind.OtherMainTab)

        val searchFrame = frameOf(
            blk("quukk2026", 150, 58, 520, 95),
            blk("取消", 865, 58, 955, 95),
            blk("联系人", 80, 170, 180, 205),
            blk("酷客", 200, 230, 330, 270),
        )
        val searchKind = WeChatOcrChatNavigator.classifyScreen(searchFrame)
        assertTrue("Expected SearchPage but got $searchKind", searchKind is WeChatOcrChatNavigator.PrimaryScreenKind.SearchPage)
    }

    @Test
    fun classifyScreenRecognizesPrivateChatTitle() {
        val chatFrame = frameOf(
            blk("<", 40, 58, 90, 95),
            blk("点点", 160, 58, 290, 96),
            blk("...", 900, 58, 960, 95),
            blk("22:30", 455, 180, 545, 210),
            blk("接管 H01", 175, 340, 390, 395),
        )
        val chatKind = WeChatOcrChatNavigator.classifyScreen(chatFrame)
        assertTrue("Expected PrivateChat but got $chatKind", chatKind is WeChatOcrChatNavigator.PrimaryScreenKind.PrivateChat)
        assertEquals("点点", (chatKind as WeChatOcrChatNavigator.PrimaryScreenKind.PrivateChat).chatTitle)
    }

    @Test
    fun homePreviewMatchesTailHandlesUnreadCountSpacesAndTruncation() {
        assertTrue(
            WeChatOcrChatNavigator.homePreviewMatchesTail(
                "[2条] 怎么没回音呢？ 人在吗？",
                "怎么没回音呢？人在吗？",
            )
        )
        assertTrue(
            WeChatOcrChatNavigator.homePreviewMatchesTail(
                "您好，我在的，请问有什么可以...",
                "您好，我在的，请问有什么可以帮您处理？",
            )
        )
        assertFalse(
            WeChatOcrChatNavigator.homePreviewMatchesTail(
                "怎么没回音呢？ 人在吗？",
                "谢谢分享",
            )
        )
    }

    @Test
    fun extractNotificationSenderCandidatesHandlesCountPrefixAndBundledWeChatText() {
        assertEquals(
            listOf("酷客"),
            WeChatOcrChatNavigator.extractNotificationSenderCandidates("[2条] 酷客", "怎么没回音呢？"),
        )
        assertEquals(
            listOf("酷客"),
            WeChatOcrChatNavigator.extractNotificationSenderCandidates("微信", "[2条] 酷客: 怎么没回音呢？人在吗？"),
        )
        assertTrue(
            WeChatOcrChatNavigator.extractNotificationSenderCandidates("酷客服务群(8)", "张三: 你好").isEmpty()
        )
    }

    @Test
    fun isFreshClockRowTimeAdvanceDetectsSameTextNewMessageTimestampJump() {
        assertTrue(WeChatOcrChatNavigator.isFreshClockRowTimeAdvance("昨天", "00:35"))
        assertTrue(WeChatOcrChatNavigator.isFreshClockRowTimeAdvance("00:21", "00:35"))
        assertTrue(WeChatOcrChatNavigator.isFreshClockRowTimeAdvance("上午 10:12", "下午 2:05"))
        assertFalse(WeChatOcrChatNavigator.isFreshClockRowTimeAdvance("00:35", "00:35"))
        assertFalse(WeChatOcrChatNavigator.isFreshClockRowTimeAdvance("23:58", "昨天"))
        assertFalse(WeChatOcrChatNavigator.isFreshClockRowTimeAdvance(null, "00:35"))
    }
}
