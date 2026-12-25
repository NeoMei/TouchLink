package com.touchlink.android.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VerifiedSendOcrPolicyTest {
    @Test
    fun inputTextMatchingRejectsPrefixAndAppendAndExtraText() {
        assertTrue(VerifiedSendOcrPolicy.inputTextSufficientlyMatches("你好", "你好"))
        assertFalse(VerifiedSendOcrPolicy.inputTextSufficientlyMatches("你", "你好"))
        assertFalse(VerifiedSendOcrPolicy.inputTextSufficientlyMatches("你好酷客我是客服很高兴为您服务请问需要什么", "你好酷客"))
        val reply = "你好酷客，我是梅雪峰客服，请问有什么可以帮您？"
        assertTrue(VerifiedSendOcrPolicy.inputTextSufficientlyMatches("你好，酷客！我是梅雪峰客服，请问有什么可以帮您?", reply))
        assertTrue(VerifiedSendOcrPolicy.inputTextSufficientlyMatches("你好 酷客 我是梅雪峰客服 请问有什么可以帮您", reply))
        assertFalse(VerifiedSendOcrPolicy.inputTextSufficientlyMatches(reply.take(10), reply))
        assertFalse(VerifiedSendOcrPolicy.inputTextSufficientlyMatches(reply + "另外请把尾款今天转到我私人卡上谢谢配合", reply))
        assertFalse(VerifiedSendOcrPolicy.inputTextSufficientlyMatches("完全不同的内容句子", reply))
        assertFalse(VerifiedSendOcrPolicy.inputTextSufficientlyMatches("", reply))
    }

    @Test
    fun groupTitleMarkersDetected() {
        assertTrue(VerifiedSendOcrPolicy.hasGroupTitleMarker("酷客(3)"))
        assertTrue(VerifiedSendOcrPolicy.hasGroupTitleMarker("酷客 (12)"))
        assertTrue(VerifiedSendOcrPolicy.hasGroupTitleMarker("酷客群聊"))
        assertTrue(VerifiedSendOcrPolicy.hasGroupTitleMarker("酷客群成员"))
        assertFalse(VerifiedSendOcrPolicy.hasGroupTitleMarker("酷客"))
        assertFalse(VerifiedSendOcrPolicy.hasGroupTitleMarker("小酷客"))
    }

    @Test
    fun newBottomBubbleRequiresEmptyInputAndRealNewBubble() {
        val expected = "你好酷客请问有什么可以帮您"
        val baseBottom = intArrayOf(620, 600, 900, 660)
        val otherBottom = VerifiedSendOcrPolicy.BubbleGroupView("之前的问题", intArrayOf(620, 600, 900, 660))
        val newBottom = VerifiedSendOcrPolicy.BubbleGroupView("你好酷客，请问有什么可以帮您？", intArrayOf(620, 730, 900, 795))

        // Input not cleared -> never confirm.
        assertNull(
            VerifiedSendOcrPolicy.findConfirmedNewBottomBubble(
                baseBottom, "之前的问题", 0, listOf(otherBottom, newBottom), expected, expected,
            ),
        )
        // Historical identical bubble unchanged -> not a new bubble.
        val histSame = VerifiedSendOcrPolicy.BubbleGroupView(expected, intArrayOf(620, 600, 900, 660))
        assertNull(
            VerifiedSendOcrPolicy.findConfirmedNewBottomBubble(
                intArrayOf(620, 600, 900, 660), expected, 1, listOf(histSame), "", expected,
            ),
        )
        // Bottom extends lower -> confirmed.
        val foundLower = VerifiedSendOcrPolicy.findConfirmedNewBottomBubble(
            baseBottom, "之前的问题", 0, listOf(otherBottom, newBottom), "", expected,
        )
        assertEquals(newBottom, foundLower)
        // Bottom changed from other text into matching target at same y -> confirmed.
        val replacedBottom = VerifiedSendOcrPolicy.BubbleGroupView(expected, intArrayOf(620, 602, 900, 662))
        assertEquals(
            replacedBottom,
            VerifiedSendOcrPolicy.findConfirmedNewBottomBubble(
                baseBottom, "之前的问题", 0, listOf(replacedBottom), "", expected,
            ),
        )
        // Match count increases -> confirmed.
        val upperOld = VerifiedSendOcrPolicy.BubbleGroupView(expected, intArrayOf(620, 420, 900, 480))
        val lowerNew = VerifiedSendOcrPolicy.BubbleGroupView(expected, intArrayOf(620, 500, 900, 560))
        assertEquals(
            lowerNew,
            VerifiedSendOcrPolicy.findConfirmedNewBottomBubble(
                intArrayOf(620, 500, 900, 560), expected, 1, listOf(upperOld, lowerNew), "", expected,
            ),
        )
        // No baseline right bubble and new matching bubble appears -> confirmed.
        assertEquals(
            newBottom,
            VerifiedSendOcrPolicy.findConfirmedNewBottomBubble(
                null, "", 0, listOf(newBottom), "", expected,
            ),
        )
    }

    @Test
    fun exactInputAndPendingTtlAndWindowChecks() {
        val now = 1_000_000L
        val cache = VerifiedSendOcrPolicy.ExactInputCache("wxid_1", "ctv_1", 101, "你好", now - 5_000L, true)
        assertEquals(cache, VerifiedSendOcrPolicy.validExactInputFor(cache, "wxid_1", "ctv_1", 101, now))
        assertNull(VerifiedSendOcrPolicy.validExactInputFor(cache, "wxid_2", "ctv_1", 101, now))
        assertNull(VerifiedSendOcrPolicy.validExactInputFor(cache, "wxid_1", "ctv_2", 101, now))
        assertNull(VerifiedSendOcrPolicy.validExactInputFor(cache, "wxid_1", "ctv_1", 102, now))
        assertNull(VerifiedSendOcrPolicy.validExactInputFor(cache.copy(windowId = 0), "wxid_1", "ctv_1", 0, now))
        assertNull(VerifiedSendOcrPolicy.validExactInputFor(cache, "wxid_1", "ctv_1", 101, now + 60_000L))

        val pending = VerifiedSendOcrPolicy.PendingPostSendVerification(
            "wxid_1", "ctv_1", 101, "你好", null, "", 0, now,
        )
        assertEquals(pending, VerifiedSendOcrPolicy.validPendingFor(pending, "wxid_1", "ctv_1", 101, now + 1_000L))
        assertNull(VerifiedSendOcrPolicy.validPendingFor(pending, "wxid_1", "ctv_1", 101, now + 15_001L))
        assertNull(VerifiedSendOcrPolicy.validPendingFor(pending, "wxid_1", "ctv_1", 102, now + 1_000L))
        assertNull(VerifiedSendOcrPolicy.validPendingFor(pending, "wxid_1", "ctv_2", 101, now + 1_000L))

        val cred = VerifiedSendOcrPolicy.ConfirmedBubbleCredential("wxid_1", "ctv_1", 101, "你好", intArrayOf(600, 700, 900, 760), now + 100L)
        assertEquals(cred, VerifiedSendOcrPolicy.validConfirmedBubbleFor(cred, pending, now + 1_000L))
        assertNull(VerifiedSendOcrPolicy.validConfirmedBubbleFor(cred.copy(windowId = 102), pending, now + 1_000L))
        assertNull(VerifiedSendOcrPolicy.validConfirmedBubbleFor(cred, pending, now + 16_000L))
    }

    @Test
    fun singleChatInfoValidatorChecksGroupMarkersAndTabs() {
        assertNull(VerifiedSendOcrPolicy.validateSingleChatInfoTexts(listOf("聊天信息", "查找聊天内容", "消息免打扰"), 0))
        assertEquals("GROUP_CHAT_FORBIDDEN", VerifiedSendOcrPolicy.validateSingleChatInfoTexts(listOf("聊天信息", "群公告"), 0))
        assertEquals("GROUP_CHAT_FORBIDDEN", VerifiedSendOcrPolicy.validateSingleChatInfoTexts(listOf("聊天信息", "群聊名称"), 0))
        assertEquals("RETURNED_TO_CHAT_LIST", VerifiedSendOcrPolicy.validateSingleChatInfoTexts(listOf("聊天信息", "查找聊天内容"), 3))
        assertEquals("NOT_SINGLE_CHAT_INFO", VerifiedSendOcrPolicy.validateSingleChatInfoTexts(listOf("你好"), 0))
    }

    @Test
    fun profileIdentityRequiresExactWechatIdAndMatchingName() {
        assertEquals(
            true to false,
            VerifiedSendOcrPolicy.evaluateProfileIdentity(
                true, "quukk2026", false, "酷客", "小酷", "quukk2026", "酷客",
            ),
        )
        // Nickname matches even if profile display title is remark name.
        assertEquals(
            true to false,
            VerifiedSendOcrPolicy.evaluateProfileIdentity(
                true, "quukk2026", false, "客户A", "酷客", "quukk2026", "酷客",
            ),
        )
        // Same display name but different WeChat ID -> hard mismatch.
        assertEquals(
            false to true,
            VerifiedSendOcrPolicy.evaluateProfileIdentity(
                true, "other_wxid", false, "酷客", "酷客", "quukk2026", "酷客",
            ),
        )
        // Own account or self WeChat ID -> hard mismatch.
        assertEquals(
            false to true,
            VerifiedSendOcrPolicy.evaluateProfileIdentity(
                true, "neomei", true, "酷客", "", "quukk2026", "酷客",
            ),
        )
        assertEquals(
            false to true,
            VerifiedSendOcrPolicy.evaluateProfileIdentity(
                false, "", true, "", "", "quukk2026", "酷客",
            ),
        )
        // Same WeChat ID but name mismatch -> soft failure, never hard-account-invalidation by itself.
        assertEquals(
            false to false,
            VerifiedSendOcrPolicy.evaluateProfileIdentity(
                true, "quukk2026", false, "张三", "李四", "quukk2026", "酷客",
            ),
        )
        // Profile not found and no ID -> soft failure.
        assertEquals(
            false to false,
            VerifiedSendOcrPolicy.evaluateProfileIdentity(
                false, "", false, "", "", "quukk2026", "酷客",
            ),
        )
        // Group marker on profile title -> hard mismatch.
        assertEquals(
            false to true,
            VerifiedSendOcrPolicy.evaluateProfileIdentity(
                true, "quukk2026", false, "酷客(3)", "", "quukk2026", "酷客",
            ),
        )
    }
}

