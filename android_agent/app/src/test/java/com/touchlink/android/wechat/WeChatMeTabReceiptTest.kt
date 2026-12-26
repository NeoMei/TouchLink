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

    @Test
    fun continuityFailureDiagnosticsEmitOnlyFixedEnumsAndRedactAllSensitiveValues() {
        val sensitiveWxid = "wxid_secret_9981"
        val sensitiveTitle = "张敏感客户"
        val sensitiveMsg = "秘密聊天正文不要进日志"

        val meProfileAction = WeChatChatBackfillVerifier.diagnoseMeTabFailure(
            screen + row("朋友权限", 150, 610, 320),
            "NOT_ME_TAB_SCREEN",
            sensitiveWxid,
        )
        assertTrue(meProfileAction, meProfileAction.contains("me_cause=PROFILE_ACTION"))

        val meChatInput = WeChatChatBackfillVerifier.diagnoseMeTabFailure(
            screen + row("输入消息", 140, 817, 315),
            "NOT_ME_TAB_SCREEN",
            sensitiveWxid,
        )
        assertTrue(meChatInput, meChatInput.contains("me_cause=CHAT_INPUT"))

        val menuBubble = sample(screen.dropLast(4))
        val meMenuBubble = WeChatChatBackfillVerifier.diagnoseMeTabFailure(menuBubble, "NOT_ME_TAB_SCREEN", sensitiveWxid)
        assertTrue(meMenuBubble, meMenuBubble.contains("me_cause=MENU_BUBBLE"))
        assertTrue(meMenuBubble, meMenuBubble.contains("bubble_zone=MENU_ROW"))
        assertTrue(meMenuBubble, meMenuBubble.contains("bubble_class=MENU_LANDMARK_MISCLASS"))

        val upperAccountBubbleBlocks = screen.mapIndexed { idx, blk ->
            if (idx == 0) row("微信号：$sensitiveWxid", 270, 130, 680).copy(hasBubbleContainerProof = true) else blk
        }
        val upperDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(upperAccountBubbleBlocks, "NOT_ME_TAB_SCREEN", sensitiveWxid)
        assertTrue(upperDiag, upperDiag.contains("bubble_zone=UPPER_ACCOUNT_ROW"))
        assertTrue(upperDiag, upperDiag.contains("bubble_class=UPPER_ACCOUNT_ROW_MISCLASS"))

        val otherBubbleBlocks = listOf(row(sensitiveMsg, 137, 463, 519).copy(hasBubbleContainerProof = true))
        val otherDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(otherBubbleBlocks, "NOT_ME_TAB_SCREEN", sensitiveWxid)
        assertTrue(otherDiag, otherDiag.contains("me_cause=BUBBLE"))
        assertTrue(otherDiag, otherDiag.contains("bubble_zone=OTHER"))
        assertTrue(otherDiag, otherDiag.contains("bubble_class=CHAT_BUBBLE_SUSPECTED"))

        val lowConfIdBlocks = screen.mapIndexed { idx, blk ->
            if (idx == 0) row("微信号：$sensitiveWxid", 270, 130, 680).copy(confidence = 0.25f) else blk
        }
        val lowConfDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(lowConfIdBlocks, "OCR_LOW_CONFIDENCE", sensitiveWxid)
        assertTrue(lowConfDiag, lowConfDiag.contains("me_cause=LOW_CONFIDENCE"))
        assertTrue(lowConfDiag, lowConfDiag.contains("landmarks=OK"))
        assertTrue(lowConfDiag, lowConfDiag.contains("recheck=ID_SECOND_UNCLEAR"))

        val invalidScoreIdBlocks = screen.mapIndexed { idx, blk ->
            if (idx == 0) row("微信号：$sensitiveWxid", 270, 130, 680).copy(confidence = 0.0f) else blk
        }
        val invalidScoreDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(invalidScoreIdBlocks, "OCR_LOW_CONFIDENCE", sensitiveWxid)
        assertTrue(invalidScoreDiag, invalidScoreDiag.contains("recheck=ID_INVALID_SCORE"))

        val emptyChatDiag = WeChatChatBackfillVerifier.diagnosePrivateChatFailure(emptyList(), "OCR_TEXT_EMPTY")
        assertTrue(emptyChatDiag, emptyChatDiag.contains("chat_detail=NO_OCR_TEXT"))

        val ambiguousChatDiag = WeChatChatBackfillVerifier.diagnosePrivateChatFailure(
            listOf(
                row(sensitiveTitle, 380, 75, 580),
                row("语音输入", 120, 910, 320),
                row(sensitiveMsg, 360, 420, 640),
            ),
            "CHAT_ANCHOR_INSUFFICIENT",
        )
        assertTrue(ambiguousChatDiag, ambiguousChatDiag.contains("chat_detail=SIDE_AMBIGUOUS_ONLY"))
        assertTrue(ambiguousChatDiag, ambiguousChatDiag.contains("ambiguous_side=true"))

        val lowConfChatDiag = WeChatChatBackfillVerifier.diagnosePrivateChatFailure(
            listOf(
                row(sensitiveTitle, 380, 75, 580),
                row("输入消息", 140, 910, 320),
                row(sensitiveMsg, 140, 420, 620).copy(confidence = 0.2f),
            ),
            "CHAT_ANCHOR_INSUFFICIENT",
        )
        assertTrue(lowConfChatDiag, lowConfChatDiag.contains("chat_detail=MESSAGE_LOW_CONFIDENCE"))
        assertTrue(lowConfChatDiag, lowConfChatDiag.contains("low_conf=true"))

        val infoDiag = WeChatChatBackfillVerifier.diagnoseSingleChatInfoFailure(
            listOf(
                row("消息免打扰", 120, 320, 360).copy(confidence = 0.2f),
                row("置顶聊天", 120, 420, 360).copy(confidence = 0.2f),
            ),
            "NOT_SINGLE_CHAT_INFO",
        )
        assertTrue(infoDiag, infoDiag.contains("info_detail=INFO_LANDMARKS_LOW_CONFIDENCE"))

        val profileFormatDiag = WeChatChatBackfillVerifier.diagnoseContactProfileFailure(
            listOf(
                row("发消息", 360, 780, 560),
                row("微信号：ab", 140, 420, 420),
            ),
            "CONTACT_WECHAT_ID_INCOMPLETE",
        )
        assertTrue(profileFormatDiag, profileFormatDiag.contains("profile_detail=WXID_FORMAT_OR_SPLIT_INVALID"))
        assertTrue(profileFormatDiag, profileFormatDiag.contains("wxid_format_incomplete=true"))

        // Bubble without input chrome -> input_chrome MUST be false and bubbles MUST be true!
        val bubbleOnlyChatDiag = WeChatChatBackfillVerifier.diagnosePrivateChatFailure(
            listOf(
                row(sensitiveTitle, 380, 75, 580),
                row(sensitiveMsg, 140, 320, 620).copy(hasBubbleContainerProof = true, confidence = 0.25f),
            ),
            "CHAT_ANCHOR_INSUFFICIENT",
        )
        assertTrue(bubbleOnlyChatDiag, bubbleOnlyChatDiag.contains("input_chrome=false"))
        assertTrue(bubbleOnlyChatDiag, bubbleOnlyChatDiag.contains("bubbles=true"))
        assertTrue(bubbleOnlyChatDiag, bubbleOnlyChatDiag.contains("chat_detail=MESSAGE_LOW_CONFIDENCE"))

        // Input chrome without bubbles -> input_chrome MUST be true and bubbles MUST be false!
        val inputOnlyChatDiag = WeChatChatBackfillVerifier.diagnosePrivateChatFailure(
            listOf(
                row(sensitiveTitle, 380, 75, 580),
                row("按住 说话", 220, 910, 780),
            ),
            "CHAT_ANCHOR_INSUFFICIENT",
        )
        assertTrue(inputOnlyChatDiag, inputOnlyChatDiag.contains("input_chrome=true"))
        assertTrue(inputOnlyChatDiag, inputOnlyChatDiag.contains("bubbles=false"))
        assertTrue(inputOnlyChatDiag, inputOnlyChatDiag.contains("chat_detail=NO_MESSAGE_ITEMS"))

        // Chat info landmark coverage:
        // 1) A single low-confidence landmark OR repeated instances of ONE same landmark -> INFO_LANDMARKS_MISSING (<2 distinct)
        // 2) >= 2 distinct landmarks in raw text with < 2 high-confidence -> INFO_LANDMARKS_LOW_CONFIDENCE
        val singleLowMarkDiag = WeChatChatBackfillVerifier.diagnoseSingleChatInfoFailure(
            listOf(row("设置当前聊天背景", 120, 320, 420).copy(confidence = 0.2f)),
            "NOT_SINGLE_CHAT_INFO",
        )
        assertTrue(singleLowMarkDiag, singleLowMarkDiag.contains("info_detail=INFO_LANDMARKS_MISSING"))
        assertTrue(singleLowMarkDiag, singleLowMarkDiag.contains("raw_info_landmarks=false"))

        val repeatedSameHighMarkDiag = WeChatChatBackfillVerifier.diagnoseSingleChatInfoFailure(
            listOf(
                row("聊天信息", 120, 120, 420),
                row("聊天信息", 120, 320, 420),
            ),
            "NOT_SINGLE_CHAT_INFO",
        )
        assertTrue(repeatedSameHighMarkDiag, repeatedSameHighMarkDiag.contains("info_detail=INFO_LANDMARKS_MISSING"))
        assertTrue(repeatedSameHighMarkDiag, repeatedSameHighMarkDiag.contains("raw_info_landmarks=false"))

        val twoDistinctLowMarksDiag = WeChatChatBackfillVerifier.diagnoseSingleChatInfoFailure(
            listOf(
                row("设置当前聊天背景", 120, 320, 420).copy(confidence = 0.2f),
                row("投诉", 120, 420, 420).copy(confidence = 0.2f),
            ),
            "NOT_SINGLE_CHAT_INFO",
        )
        assertTrue(twoDistinctLowMarksDiag, twoDistinctLowMarksDiag.contains("info_detail=INFO_LANDMARKS_LOW_CONFIDENCE"))
        assertTrue(twoDistinctLowMarksDiag, twoDistinctLowMarksDiag.contains("raw_info_landmarks=true"))

        for (mark in listOf("聊天信息", "查找聊天内容", "消息免打扰", "置顶聊天", "设置当前聊天背景", "清空聊天记录", "投诉")) {
            val pairMark = if (mark == "投诉") "清空聊天记录" else "投诉"
            val markDiag = WeChatChatBackfillVerifier.diagnoseSingleChatInfoFailure(
                listOf(
                    row(mark, 120, 320, 420).copy(confidence = 0.2f),
                    row(pairMark, 120, 420, 420).copy(confidence = 0.2f),
                ),
                "NOT_SINGLE_CHAT_INFO",
            )
            assertTrue("$mark -> $markDiag", markDiag.contains("info_detail=INFO_LANDMARKS_LOW_CONFIDENCE"))
            assertTrue("$mark -> $markDiag", markDiag.contains("raw_info_landmarks=true"))
        }

        // Split WeChat ID on Contact Profile: high-confidence label + low-confidence adjacent value
        // MUST diagnose as WXID_LOW_CONFIDENCE (wxid_low_conf=true), NEVER PROFILE_TITLE_LOW_CONFIDENCE!
        val splitLowConfWxidBlocks = listOf(
            row(sensitiveTitle, 140, 200, 420),
            row("微信号：", 120, 360, 260),
            row(sensitiveWxid, 280, 360, 620).copy(confidence = 0.25f),
            row("发消息", 360, 780, 560),
        )
        val splitProfileVerdict = WeChatChatBackfillVerifier.detectContactProfileFromOcr(splitLowConfWxidBlocks, expected)
        assertFalse(splitProfileVerdict.found)
        assertEquals("OCR_LOW_CONFIDENCE", splitProfileVerdict.errorCode)
        val splitProfileDiag = WeChatChatBackfillVerifier.diagnoseContactProfileFailure(splitLowConfWxidBlocks, splitProfileVerdict.errorCode)
        assertTrue(splitProfileDiag, splitProfileDiag.contains("profile_detail=WXID_LOW_CONFIDENCE"))
        assertTrue(splitProfileDiag, splitProfileDiag.contains("wxid_low_conf=true"))

        // High-confidence split label + high-confidence adjacent wxid + low-confidence title -> PROFILE_TITLE_LOW_CONFIDENCE
        val splitTitleLowConfBlocks = listOf(
            row(sensitiveTitle, 140, 200, 420).copy(confidence = 0.25f),
            row("微信号：", 120, 360, 260),
            row(sensitiveWxid, 280, 360, 620),
            row("发消息", 360, 780, 560),
        )
        val splitTitleVerdict = WeChatChatBackfillVerifier.detectContactProfileFromOcr(splitTitleLowConfBlocks, expected)
        assertFalse(splitTitleVerdict.found)
        assertEquals("OCR_LOW_CONFIDENCE", splitTitleVerdict.errorCode)
        val splitTitleDiag = WeChatChatBackfillVerifier.diagnoseContactProfileFailure(splitTitleLowConfBlocks, splitTitleVerdict.errorCode)
        assertTrue(splitTitleDiag, splitTitleDiag.contains("profile_detail=PROFILE_TITLE_LOW_CONFIDENCE"))
        assertTrue(splitTitleDiag, splitTitleDiag.contains("wxid_low_conf=false"))

        // Unknown / unexpected errorCode must NEVER pass through verbatim — must fold to closed fallback enum
        val unknownSecret = "UNEXPECTED_LEAK_TOKEN_XYZ"
        val nonEmptyBlocks = listOf(row(sensitiveTitle, 380, 75, 580))
        val unknownChatDiag = WeChatChatBackfillVerifier.diagnosePrivateChatFailure(nonEmptyBlocks, unknownSecret)
        assertTrue(unknownChatDiag, unknownChatDiag.contains("chat_detail=PRIVATE_CHAT_CHECK_FAILED"))
        assertFalse(unknownChatDiag, unknownChatDiag.contains(unknownSecret))
        val unknownInfoDiag = WeChatChatBackfillVerifier.diagnoseSingleChatInfoFailure(nonEmptyBlocks, unknownSecret)
        assertTrue(unknownInfoDiag, unknownInfoDiag.contains("info_detail=CHAT_INFO_CHECK_FAILED"))
        assertFalse(unknownInfoDiag, unknownInfoDiag.contains(unknownSecret))
        val unknownProfileDiag = WeChatChatBackfillVerifier.diagnoseContactProfileFailure(nonEmptyBlocks, unknownSecret)
        assertTrue(unknownProfileDiag, unknownProfileDiag.contains("profile_detail=PROFILE_CHECK_FAILED"))
        assertFalse(unknownProfileDiag, unknownProfileDiag.contains(unknownSecret))

        // BuildConfig.DEBUG & debug-only gating verification across both Debug and Release variants
        assertEquals(
            com.touchlink.android.BuildConfig.DEBUG,
            com.touchlink.android.agent.ScopedCustomerVerificationCoordinator.buildScopedDiagLogLine(
                debugBuild = com.touchlink.android.BuildConfig.DEBUG,
                eventName = "scoped_manual_step_diag",
                attemptStage = ContinuityProofStage.NEED_PRIVATE_CHAT,
                resultStage = ContinuityProofStage.INVALIDATED,
                errorCode = "CHAT_ANCHOR_INSUFFICIENT",
                diagnosticDetail = bubbleOnlyChatDiag,
            ) != null,
        )
        assertEquals(
            null,
            com.touchlink.android.agent.ScopedCustomerVerificationCoordinator.buildScopedDiagLogLine(
                debugBuild = false,
                eventName = "scoped_manual_step_diag",
                attemptStage = ContinuityProofStage.NEED_PRIVATE_CHAT,
                resultStage = ContinuityProofStage.INVALIDATED,
                errorCode = "CHAT_ANCHOR_INSUFFICIENT",
                diagnosticDetail = bubbleOnlyChatDiag,
            ),
        )
        val sanitizedUnknownDiag = com.touchlink.android.agent.ScopedCustomerVerificationCoordinator.buildScopedDiagLogLine(
            debugBuild = true,
            eventName = "scoped_manual_step_diag",
            attemptStage = ContinuityProofStage.NEED_PRIVATE_CHAT,
            resultStage = ContinuityProofStage.INVALIDATED,
            errorCode = unknownSecret,
            diagnosticDetail = "chat_detail=$unknownSecret",
        )!!
        assertTrue(sanitizedUnknownDiag, sanitizedUnknownDiag.contains("code=OTHER_STEP_FAILURE"))
        assertTrue(sanitizedUnknownDiag, sanitizedUnknownDiag.contains("guard_detail=OTHER_STEP_FAILURE"))
        assertFalse(sanitizedUnknownDiag, sanitizedUnknownDiag.contains(unknownSecret))

        val allDiags = listOf(
            meProfileAction, meChatInput, meMenuBubble, upperDiag, otherDiag, lowConfDiag,
            emptyChatDiag, ambiguousChatDiag, lowConfChatDiag, infoDiag, profileFormatDiag,
            bubbleOnlyChatDiag, inputOnlyChatDiag, singleLowMarkDiag, repeatedSameHighMarkDiag,
            twoDistinctLowMarksDiag, splitProfileDiag, splitTitleDiag, unknownChatDiag,
            unknownInfoDiag, unknownProfileDiag, sanitizedUnknownDiag,
        )
        for (d in allDiags) {
            assertFalse(d, d.contains(sensitiveWxid))
            assertFalse(d, d.contains(sensitiveTitle))
            assertFalse(d, d.contains(sensitiveMsg))
            assertFalse(d, d.contains("137"))
            assertFalse(d, d.contains("463"))
            assertFalse(d, d.contains("519"))
            assertFalse(d, d.any { it.isDigit() })
        }
    }

    @Test
    fun onePlusMeLayoutRecoveryAndClosedSetLayoutTimeoutDiagnosticsPreserveIdentityStrength() {
        val sensitiveWxid = "wxid_oneplus_secret_77"
        val onePlusMeBlocks = listOf(
            OcrLineBlock("微信号：$sensitiveWxid", intArrayOf(250, 161, 539, 181), confidence = 0.58f),
            OcrLineBlock("服务", intArrayOf(137, 287, 223, 307), confidence = 0.88f),
            OcrLineBlock("收藏", intArrayOf(137, 362, 223, 382), confidence = 0.52f),
            OcrLineBlock("表情", intArrayOf(140, 617, 226, 637), confidence = 0.51f),
            OcrLineBlock("设置", intArrayOf(140, 692, 226, 712), confidence = 0.49f),
            OcrLineBlock("微信", intArrayOf(90, 956, 160, 976), confidence = 0.55f),
            OcrLineBlock("通讯录", intArrayOf(315, 956, 435, 976), confidence = 0.55f),
            OcrLineBlock("发现", intArrayOf(590, 956, 660, 976), confidence = 0.55f),
            OcrLineBlock("我", intArrayOf(850, 956, 900, 976), confidence = 0.55f),
        )
        // Before second pass: only 服务 is high-conf -> landmarks=OK, me_layout=MENU_ROWS_INSUFFICIENT, recheck=ID_INCOMPLETE_LAYOUT
        val preSecondPassFail = WeChatChatBackfillVerifier.verifyMeTabFromOcr(onePlusMeBlocks, sensitiveWxid)
        assertFalse(preSecondPassFail.ok)
        assertEquals("OCR_LOW_CONFIDENCE", preSecondPassFail.errorCode)
        val preDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(onePlusMeBlocks, preSecondPassFail.errorCode, sensitiveWxid)
        assertTrue(preDiag, preDiag.contains("landmarks=OK"))
        assertTrue(preDiag, preDiag.contains("recheck=ID_INCOMPLETE_LAYOUT"))
        assertTrue(preDiag, preDiag.contains("me_layout=MENU_ROWS_INSUFFICIENT"))
        assertTrue(preDiag, preDiag.contains("second_pass=NOT_RUN"))

        // Corroborated via second pass + bottom tab secondary corroboration + sampled full-width Me rows -> PASSES!
        val corroboratedOnePlus = onePlusMeBlocks.map { blk ->
            when (blk.text) {
                "微信号：$sensitiveWxid" -> blk.copy(secondaryText = blk.text, secondaryConfidence = 0.96f)
                "收藏", "表情", "设置", "微信", "通讯录" -> blk.copy(secondaryText = blk.text, secondaryConfidence = 0.94f)
                "发现" -> blk.copy(text = "发现.", secondaryText = "发现", secondaryConfidence = 0.94f)
                else -> blk
            }
        }
        val sampledOnePlus = LocalScreenOcrCapture.assignBubbleContainersFromSampler(corroboratedOnePlus, 1080, 2376) { px, py ->
            when {
                px in 990..1010 && (py in 680..720 || py in 860..900) -> 0xFF909090.toInt()
                else -> 0xFFFFFFFF.toInt()
            }
        }
        assertFalse(sampledOnePlus.any { it.hasBubbleContainerProof })
        assertTrue(WeChatChatBackfillVerifier.meMenuRows(sampledOnePlus).size >= 4)
        val okRes = WeChatChatBackfillVerifier.verifyMeTabFromOcr(sampledOnePlus, sensitiveWxid)
        assertTrue(okRes.errorCode, okRes.ok)
        assertEquals(sensitiveWxid, okRes.observedWechatId)

        // Negative: wrong ID or chat controls mixed in STILL reject even on corroborated OnePlus layout!
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(sampledOnePlus, "other_account_id").ok)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(sampledOnePlus + row("输入消息", 140, 817, 315), sensitiveWxid).ok)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(sampledOnePlus + row("发消息", 350, 735, 500), sensitiveWxid).ok)

        // Negative diagnostics distinguish ID_LABEL_MISSING, MENU_ROWS_INSUFFICIENT, BOTTOM_TABS_MISSING, MENU_ALIGNMENT_INVALID, and second_pass states
        val missingLabelBlocks = onePlusMeBlocks.mapIndexed { idx, b ->
            if (idx == 0) b.copy(boundsNorm = intArrayOf(250, 320, 539, 340)) else b
        }
        val missingLabelDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(missingLabelBlocks, "OCR_LOW_CONFIDENCE", sensitiveWxid)
        assertTrue(missingLabelDiag, missingLabelDiag.contains("me_layout=ID_LABEL_MISSING"))

        val bottomTabsMissingBlocks = onePlusMeBlocks.map { blk ->
            when (blk.text) {
                "收藏" -> blk.copy(confidence = 0.90f)
                else -> blk
            }
        }
        val bottomTabsDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(bottomTabsMissingBlocks, "OCR_LOW_CONFIDENCE", sensitiveWxid)
        assertTrue(bottomTabsDiag, bottomTabsDiag.contains("recheck=ID_INCOMPLETE_LAYOUT"))
        assertTrue(bottomTabsDiag, bottomTabsDiag.contains("me_layout=BOTTOM_TABS_MISSING"))

        val misalignedMenuBlocks = listOf(
            OcrLineBlock("微信号：$sensitiveWxid", intArrayOf(250, 161, 539, 181), confidence = 0.58f),
            OcrLineBlock("服务", intArrayOf(100, 287, 190, 307), confidence = 0.88f),
            OcrLineBlock("收藏", intArrayOf(190, 362, 280, 382), confidence = 0.88f),
            OcrLineBlock("表情", intArrayOf(140, 617, 226, 637), confidence = 0.88f),
            OcrLineBlock("设置", intArrayOf(140, 692, 226, 712), confidence = 0.88f),
        )
        val misalignedDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(misalignedMenuBlocks, "OCR_LOW_CONFIDENCE", sensitiveWxid)
        assertTrue(misalignedDiag, misalignedDiag.contains("me_layout=MENU_ALIGNMENT_INVALID"))

        for (spState in WeChatChatBackfillVerifier.OcrSecondPassDiagState.entries) {
            val withSp = onePlusMeBlocks.mapIndexed { idx, b ->
                if (idx == 0) b.copy(secondPassDiagState = spState.name) else b
            }
            val spDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(withSp, "OCR_LOW_CONFIDENCE", sensitiveWxid)
            assertTrue(spDiag, spDiag.contains("second_pass=${spState.name}"))
            val coordLog = com.touchlink.android.agent.ScopedCustomerVerificationCoordinator.buildScopedDiagLogLine(
                debugBuild = true,
                eventName = "scoped_manual_step_diag",
                attemptStage = ContinuityProofStage.NEED_PRIMARY_ME_TAB,
                resultStage = ContinuityProofStage.NEED_PRIMARY_ME_TAB,
                errorCode = "OCR_LOW_CONFIDENCE",
                diagnosticDetail = spDiag,
            )!!
            assertTrue(coordLog, coordLog.contains("second_pass=${spState.name}"))
            assertTrue(coordLog, coordLog.contains("me_layout=MENU_ROWS_INSUFFICIENT"))
            assertFalse(coordLog, coordLog.contains("guard_detail="))
            assertFalse(coordLog, coordLog.contains(sensitiveWxid))
            assertFalse(coordLog, spDiag.any { it.isDigit() })
        }
        assertEquals(
            null,
            com.touchlink.android.agent.ScopedCustomerVerificationCoordinator.buildScopedDiagLogLine(
                debugBuild = false,
                eventName = "scoped_manual_step_diag",
                attemptStage = ContinuityProofStage.NEED_PRIMARY_ME_TAB,
                resultStage = ContinuityProofStage.NEED_PRIMARY_ME_TAB,
                errorCode = "OCR_LOW_CONFIDENCE",
                diagnosticDetail = preDiag,
            ),
        )

        for (menuState in WeChatChatBackfillVerifier.MeMenuRegionRecheckState.entries) {
            val withMenuState = onePlusMeBlocks.mapIndexed { idx, b ->
                if (idx == 0) b.copy(menuRegionRecheckState = menuState.name) else b
            }
            assertEquals(menuState, WeChatChatBackfillVerifier.resolveMenuRegionRecheckState(withMenuState, debugBuild = true))
            assertEquals(WeChatChatBackfillVerifier.MeMenuRegionRecheckState.NOT_RUN, WeChatChatBackfillVerifier.resolveMenuRegionRecheckState(withMenuState, debugBuild = false))

            val menuDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(withMenuState, "OCR_LOW_CONFIDENCE", sensitiveWxid, debugBuild = true)
            assertTrue(menuDiag, menuDiag.contains("menu_recheck=${menuState.name}"))
            assertFalse(menuDiag, menuDiag.any { it.isDigit() })
            assertFalse(menuDiag, menuDiag.contains(sensitiveWxid))

            val releaseDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(withMenuState, "OCR_LOW_CONFIDENCE", sensitiveWxid, debugBuild = false)
            assertFalse(releaseDiag, releaseDiag.contains("menu_recheck="))

            val coordMenuLog = com.touchlink.android.agent.ScopedCustomerVerificationCoordinator.buildScopedDiagLogLine(
                debugBuild = true,
                eventName = "scoped_manual_step_diag",
                attemptStage = ContinuityProofStage.NEED_PRIMARY_ME_TAB,
                resultStage = ContinuityProofStage.NEED_PRIMARY_ME_TAB,
                errorCode = "OCR_LOW_CONFIDENCE",
                diagnosticDetail = menuDiag,
            )!!
            assertTrue(coordMenuLog, coordMenuLog.contains("menu_recheck=${menuState.name}"))
            assertFalse(coordMenuLog, coordMenuLog.contains("guard_detail="))
        }

        // Security invariants for recheckedMeMenuLandmark: reject bubble, low confidence, out-of-bounds, and non-whitelist
        val bubbledRecheck = listOf(
            OcrLineBlock("微信号：$sensitiveWxid", intArrayOf(250, 161, 539, 181), confidence = 0.92f),
            OcrLineBlock("", intArrayOf(137, 287, 223, 307), confidence = 0.0f, secondaryText = "服务", secondaryConfidence = 0.95f, recheckedMeMenuLandmark = "服务", hasBubbleContainerProof = true),
            OcrLineBlock("", intArrayOf(137, 362, 223, 382), confidence = 0.0f, secondaryText = "收藏", secondaryConfidence = 0.95f, recheckedMeMenuLandmark = "收藏"),
            OcrLineBlock("", intArrayOf(140, 617, 226, 637), confidence = 0.0f, secondaryText = "表情", secondaryConfidence = 0.95f, recheckedMeMenuLandmark = "表情"),
            OcrLineBlock("", intArrayOf(140, 692, 226, 712), confidence = 0.0f, secondaryText = "设置", secondaryConfidence = 0.95f, recheckedMeMenuLandmark = "设置"),
        )
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(bubbledRecheck, sensitiveWxid).ok)
        val lowConfRecheck = bubbledRecheck.mapIndexed { idx, b ->
            if (idx == 1) b.copy(hasBubbleContainerProof = false, secondaryConfidence = 0.65f) else b
        }
        assertTrue(WeChatChatBackfillVerifier.meMenuRows(lowConfRecheck).isEmpty())

        val outOfBoundsRecheck = listOf(
            OcrLineBlock("微信号：$sensitiveWxid", intArrayOf(250, 161, 539, 181), confidence = 0.92f),
            OcrLineBlock("", intArrayOf(680, 287, 820, 307), confidence = 0.0f, secondaryText = "服务", secondaryConfidence = 0.95f, recheckedMeMenuLandmark = "服务"),
        )
        assertTrue(WeChatChatBackfillVerifier.meMenuRows(outOfBoundsRecheck).isEmpty())
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(outOfBoundsRecheck, sensitiveWxid).ok)
    }

    @Test
    fun meNonMeContextSourceEnumsAreClosedDebugOnlyAndHiddenInRelease() {
        val sensitiveWxid = "wxid_oneplus_secret_77"
        val baseBlocks = listOf(
            OcrLineBlock("微信号：$sensitiveWxid", intArrayOf(250, 161, 539, 181), confidence = 0.58f),
            OcrLineBlock("服务", intArrayOf(137, 287, 223, 307), confidence = 0.88f),
            OcrLineBlock("微信", intArrayOf(90, 956, 160, 976), confidence = 0.92f),
            OcrLineBlock("通讯录", intArrayOf(315, 956, 435, 976), confidence = 0.92f),
            OcrLineBlock("发现", intArrayOf(590, 956, 660, 976), confidence = 0.92f),
            OcrLineBlock("我", intArrayOf(850, 956, 900, 976), confidence = 0.92f),
        )
        for (nonMeSource in WeChatChatBackfillVerifier.MeNonMeContextSource.entries) {
            val withNonMeSource = baseBlocks.mapIndexed { idx, b ->
                if (idx == 0) {
                    b.copy(
                        menuRegionRecheckState = WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT.name,
                        menuNonMeContextSource = nonMeSource.name,
                    )
                } else {
                    b
                }
            }
            assertEquals(nonMeSource, WeChatChatBackfillVerifier.resolveMenuNonMeContextSource(withNonMeSource, debugBuild = true))
            assertEquals(WeChatChatBackfillVerifier.MeNonMeContextSource.NONE, WeChatChatBackfillVerifier.resolveMenuNonMeContextSource(withNonMeSource, debugBuild = false))

            val srcDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(withNonMeSource, "OCR_LOW_CONFIDENCE", sensitiveWxid, debugBuild = true)
            assertTrue(srcDiag, srcDiag.contains("menu_recheck=SKIPPED_NON_ME_CONTEXT"))
            assertTrue(srcDiag, srcDiag.contains("non_me_source=${nonMeSource.name}"))
            assertFalse(srcDiag, srcDiag.any { it.isDigit() })
            assertFalse(srcDiag, srcDiag.contains(sensitiveWxid))

            val srcReleaseDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(withNonMeSource, "OCR_LOW_CONFIDENCE", sensitiveWxid, debugBuild = false)
            assertFalse(srcReleaseDiag, srcReleaseDiag.contains("menu_recheck="))
            assertFalse(srcReleaseDiag, srcReleaseDiag.contains("non_me_source="))

            val coordSrcLog = com.touchlink.android.agent.ScopedCustomerVerificationCoordinator.buildScopedDiagLogLine(
                debugBuild = true,
                eventName = "scoped_manual_step_diag",
                attemptStage = ContinuityProofStage.NEED_PRIMARY_ME_TAB,
                resultStage = ContinuityProofStage.NEED_PRIMARY_ME_TAB,
                errorCode = "OCR_LOW_CONFIDENCE",
                diagnosticDetail = srcDiag,
            )!!
            assertTrue(coordSrcLog, coordSrcLog.contains("non_me_source=${nonMeSource.name}"))
            assertFalse(coordSrcLog, coordSrcLog.contains("guard_detail="))
        }

        // Default BuildConfig.DEBUG behavior: release builds never expose menu_recheck or non_me_source
        val attached = WeChatChatBackfillVerifier.attachMenuRegionRecheckState(
            baseBlocks,
            WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT,
            nonMeContextSource = WeChatChatBackfillVerifier.MeNonMeContextSource.RIGHT_SUSPECTED_BUBBLE,
        )
        val defaultDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(attached, "OCR_LOW_CONFIDENCE", sensitiveWxid)
        if (com.touchlink.android.BuildConfig.DEBUG) {
            assertTrue(defaultDiag, defaultDiag.contains("menu_recheck=SKIPPED_NON_ME_CONTEXT"))
            assertTrue(defaultDiag, defaultDiag.contains("non_me_source=RIGHT_SUSPECTED_BUBBLE"))
        } else {
            assertEquals(WeChatChatBackfillVerifier.MeNonMeContextSource.NONE, WeChatChatBackfillVerifier.resolveMenuNonMeContextSource(attached))
            assertFalse(defaultDiag, defaultDiag.contains("menu_recheck="))
            assertFalse(defaultDiag, defaultDiag.contains("non_me_source="))
            assertEquals(null, com.touchlink.android.agent.ScopedCustomerVerificationCoordinator.buildScopedDiagLogLine(
                eventName = "scoped_manual_step_diag",
                attemptStage = ContinuityProofStage.NEED_PRIMARY_ME_TAB,
                resultStage = ContinuityProofStage.NEED_PRIMARY_ME_TAB,
                errorCode = "OCR_LOW_CONFIDENCE",
                diagnosticDetail = defaultDiag,
            ))
        }
    }

    @Test
    fun continuityStageReceiptAfterSingleAppConsentClarifiesNoReconsentNeededOnNonMeScreen() {
        val receipt = WeChatUiGuidance.continuityStageReceipt(
            ContinuityProofStage.NEED_PRIMARY_ME_TAB,
            "NOT_ME_TAB_SCREEN",
        )
        assertEquals("单应用已授权", receipt.title)
        assertTrue(receipt.message, receipt.message.contains("免重选"))
        assertTrue(receipt.message, receipt.message.contains("我"))
    }
}
