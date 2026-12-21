package com.touchlink.android.wechat

import com.touchlink.android.agent.AgentRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatMeTabReceiptTest {
    private val expected = "qa_primary"
    private fun row(text: String, x: Int, y: Int, right: Int) =
        OcrLineBlock(text, intArrayOf(x, y, right, y + 20))

    private val screen = listOf(
        row("微信号：qa_primary", 270, 130, 680),
        row("服务", 150, 310, 246),
        row("收藏", 150, 415, 246),
        row("设置", 150, 748, 246),
        row("微信", 90, 945, 160),
        row("通讯录", 315, 945, 435),
        row("发现", 590, 945, 660),
        row("我", 850, 945, 900),
    )

    private fun sample(blocks: List<OcrLineBlock>, dark: Boolean = false) =
        LocalScreenOcrCapture.assignBubbleContainersFromSampler(blocks, 1000, 1000) { x, y ->
            // A grey menu indicator fills the old single background probe at x=920.
            when {
                x in 913..928 && y in 313..327 -> 0xff909090.toInt()
                dark -> 0xff202020.toInt()
                else -> 0xffffffff.toInt()
            }
        }

    @Test
    fun menuIndicatorOnFullWidthRowDoesNotTurnVerifiedMePageIntoChat() {
        for (dark in listOf(false, true)) {
            val sampled = sample(screen, dark)
            val result = WeChatChatBackfillVerifier.verifyMeTabFromOcr(sampled, expected)
            assertTrue(result.errorCode, result.ok)
            assertEquals(expected, result.observedWechatId)
            assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(sampled, "other_id").ok)
        }
    }

    @Test
    fun chatControlsOrRealBubblesStillBlockMePageEvenWithMenuAndTabs() {
        val realBubble = LocalScreenOcrCapture.assignBubbleContainersFromSampler(screen, 1000, 1000) { x, y ->
            if (x in 120..270 && y in 300..345) 0xffffffff.toInt() else 0xffeeeeee.toInt()
        }
        assertTrue(realBubble[1].hasBubbleContainerProof)
        for (blocks in listOf(
            realBubble,
            screen + row("输入消息", 140, 817, 315),
            screen + row("发消息", 350, 735, 500),
            screen.mapIndexed { i, b -> if (i == 0) b.copy(hasBubbleContainerProof = true) else b },
            sample(screen.dropLast(4)),
            sample(screen.map { if (it.text == "服务") it.copy(confidence = 0.1f) else it }),
        )) {
            assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(blocks, expected).ok)
        }
    }

    @Test
    fun diagnosisUsesOnlyFixedCategoriesAndDoesNotConveyScreenText() {
        val annotated = sample(screen.dropLast(4))
        assertEquals("MENU_BUBBLE", WeChatChatBackfillVerifier.meTabRejectionCode(annotated))
        assertEquals("BUBBLE", WeChatChatBackfillVerifier.meTabRejectionCode(
            listOf(row("wxid_private", 130, 367, 480).copy(hasBubbleContainerProof = true))
        ))
        assertEquals("CHAT_INPUT", WeChatChatBackfillVerifier.meTabRejectionCode(
            screen + row("输入消息", 140, 830, 355)
        ))
    }

    @Test
    fun failedAttemptIsExplicitRatherThanRepeatingAnInstruction() {
        val result = ContactVerificationResult(false, "need_primary_me_tab", "NOT_ME_TAB_SCREEN", "wxid_hidden")
        val hint = WeChatUiGuidance.verificationPrompt(result)
        assertTrue(hint.contains("未识别") || hint.contains("没认出"))
        assertFalse(hint.contains("wxid"))
    }

    @Test
    fun explicitOutcomeSurvivesPassiveResetWithoutGrantingIdentityOrPublishingRawText() {
        val runtime = AgentRuntime
        val receipt = WeChatUiGuidance.verificationReceipt("need_private_chat", "")
        runtime.recordVerificationReceipt(receipt)
        runtime.setWechatVerification(false, "")
        runtime.setWechatContactVerifyStatus("WECHAT_PRIMARY_UNVERIFIED: wxid_secret")
        assertFalse(runtime.wechatPrimaryVerified.value)
        val summary = runtime.lastVerificationReceipt.value
        assertTrue(summary.contains("主号核验通过"))
        assertTrue(summary.contains("单聊"))
        assertFalse(summary.contains("wxid"))
        val failed = WeChatUiGuidance.verificationReceipt("need_primary_me_tab", "NOT_ME_TAB_SCREEN")
        runtime.recordVerificationReceipt(failed)
        assertTrue(runtime.lastVerificationReceipt.value.contains("未识别出我页"))
        assertFalse(runtime.lastVerificationReceipt.value.contains("通过"))
        val unknown = WeChatUiGuidance.verificationReceipt("blocked", "wxid_secret")
        assertFalse(unknown.message.contains("wxid"))
    }

    @Test
    fun fullWidthRowsAreNotBubblesWhenAnIconIsOppositeAnUnlistedLabelOrBadge() {
        for (dark in listOf(false, true)) {
            val background = if (dark) 0xff202020.toInt() else 0xffffffff.toInt()
            val page = screen + listOf(
                row("视频号小店", 152, 475, 389),
                row("2", 845, 407, 875),
                row("个人状态", 156, 175, 330),
            )
            val sampled = LocalScreenOcrCapture.assignBubbleContainersFromSampler(page, 1000, 1000) { x, y ->
                when {
                    x in 60..100 && y in 391..447 -> 0xff1177bb.toInt()
                    x in 913..927 && (y in 471..499 || y in 178..192) -> 0xff919191.toInt()
                    x in 550..580 && y in 405..430 -> 0xffee5555.toInt()
                    else -> background
                }
            }
            val result = WeChatChatBackfillVerifier.verifyMeTabFromOcr(sampled, expected)
            assertTrue(result.errorCode, result.ok)
            assertFalse(sampled.any { it.hasBubbleContainerProof })
            assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(sampled, "other_id").ok)
            assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(sampled + row("输入消息", 120, 908, 338), expected).ok)
        }
    }

    @Test
    fun proofStillRequiredForSplitIdAndPartiallyReadTabBar() {
        val split = screen.drop(1).dropLast(4) + listOf(
            row("微信号:", 248, 115, 362), row(expected, 370, 116, 596),
            row("表情", 150, 670, 246), row("视频号", 150, 552, 283),
        )
        fun checkPage(page: List<OcrLineBlock>) = WeChatChatBackfillVerifier.verifyMeTabFromOcr(
            LocalScreenOcrCapture.assignBubbleContainersFromSampler(page, 1000, 1000) { x, _ ->
                if (x in 910..930) 0xff808080.toInt() else 0xffffffff.toInt()
            }, expected,
        ).ok
        assertTrue(checkPage(split))
        assertFalse(checkPage(split.filterNot { it.text == "表情" }))
        assertFalse(checkPage(split.map { if (it.text == expected) it.copy(confidence = 0.15f) else it }))
        assertFalse(checkPage(split.filterNot { it.text == expected } + row(expected, 370, 62, 596)))
        assertFalse(checkPage(split.filterNot { it.text == expected } + row(expected, 590, 115, 726)))
        assertFalse(checkPage(split + row("发消息", 300, 818, 568)))
        assertFalse(checkPage(split + row("切换账号", 300, 610, 537) + row("当前使用", 375, 190, 563)))
    }

    @Test
    fun boundedBubblesOnEitherSideRemainBlockingEvenWithMenuAndTabs() {
        for (left in listOf(true, false)) {
            val text = if (left) row("内容", 155, 520, 325) else row("内容", 680, 520, 854)
            val region = if (left) 132..350 else 658..875
            val sampled = LocalScreenOcrCapture.assignBubbleContainersFromSampler(screen + text, 1000, 1000) { x, y ->
                if (x in region && y in 510..550) 0xffffffff.toInt() else 0xffededed.toInt()
            }
            assertTrue(sampled.last().hasBubbleContainerProof)
            assertEquals("BUBBLE_ON_ME_LAYOUT", WeChatChatBackfillVerifier.meTabRejectionCode(sampled))
            assertEquals("BUBBLE_INCOMPLETE_LAYOUT", WeChatChatBackfillVerifier.meTabRejectionCode(
                sampled.filterNot { it.text in setOf("通讯录", "发现", "我") }
            ))
            assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(sampled, expected).ok)
        }
    }
}
