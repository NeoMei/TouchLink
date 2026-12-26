package com.touchlink.android.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatWideBubbleAvatarSideTest {

    @Test
    fun realDeviceWideBubbleLayoutResumesExactlyOneFullInboundBelowCardFooter() {
        val w = 1080
        val h = 2376
        val canvas = 0xFFEDEDED.toInt()
        val green = 0xFF95EC69.toInt()
        val white = 0xFFFFFFFF.toInt()

        fun inRect(px: Int, py: Int, x1n: Int, y1n: Int, x2n: Int, y2n: Int): Boolean {
            val x1 = x1n * w / 1000
            val x2 = x2n * w / 1000
            val y1 = y1n * h / 1000
            val y2 = y2n * h / 1000
            return px in x1..x2 && py in y1..y2
        }

        val reader: (Int, Int) -> Int = { px, py ->
            when {
                inRect(px, py, 600, 200, 845, 260) -> green
                inRect(px, py, 869, 201, 970, 246) -> 0xFF336699.toInt()
                inRect(px, py, 157, 833, 845, 902) -> white
                inRect(px, py, 30, 834, 130, 879) -> 0xFF663322.toInt()
                else -> canvas
            }
        }

        val raw = listOf(
            OcrLineBlock("酷客", intArrayOf(450, 67, 536, 88), confidence = 1.0f),
            OcrLineBlock("收到了", intArrayOf(685, 215, 815, 245), confidence = 0.99f),
            OcrLineBlock("11:38", intArrayOf(456, 487, 536, 499), confidence = 1.0f),
            OcrLineBlock("开发者把微信 CLI开源了", intArrayOf(216, 581, 465, 595), confidence = 1.0f),
            OcrLineBlock("W Al.Easy", intArrayOf(181, 732, 331, 747), confidence = 0.30f),
            OcrLineBlock("18:49", intArrayOf(459, 792, 536, 805), confidence = 0.99f),
            OcrLineBlock("你好啊，调试好了么？怎么一直收", intArrayOf(185, 845, 813, 870), confidence = 1.0f),
            OcrLineBlock("不到你的消息", intArrayOf(187, 870, 443, 890), confidence = 1.0f),
            OcrLineBlock("可按住 转文字", intArrayOf(337, 938, 561, 957), confidence = 0.98f),
        )
        val inputBarObs = HistoryMediaBoundaryObservation(
            status = HistoryMediaBoundaryStatus.NONE,
            candidateCount = 0,
            frameWidthPx = w,
            frameHeightPx = h,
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
        val seg = LocalScreenOcrCapture.assignBubbleContainersFromSampler(
            blocks = raw.mapIndexed { idx, b -> if (idx == 0) b.copy(historyMediaBoundaryObservation = inputBarObs) else b },
            widthPx = w,
            heightPx = h,
            pixelReader = reader,
        )
        val parserInput = seg.mapIndexed { _, b ->
            if (b.historyMediaBoundaryObservation != null) b else b.copy(historyMediaBoundaryObservation = inputBarObs)
        }
        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(parserInput)
        assertTrue(parsed.errorReasonZh, parsed.ok)
        assertEquals("酷客", parsed.observedHeaderTitle)

        val belowAnchorLeft = parsed.items.filter { it.bounds[1] >= 790 && it.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND }
        assertEquals(1, belowAnchorLeft.size)
        assertEquals("你好啊，调试好了么？怎么一直收不到你的消息", belowAnchorLeft.single().text)

        val nowMs = 100_000L
        val engine = WeChatLiveReceptionEngine()
        val res = engine.resumeInterruptedOcrWithPriorTailAnchor(
            ocrBlocks = parserInput,
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowTitle = "酷客",
                windowId = 7005,
                nowMs = nowMs,
                osWindowUserMatchPrimary = true,
            ),
            guardDecision = GuardDecision(
                allowed = true,
                source = WeChatWindowSource.PRIMARY_VERIFIED,
                observedWechatId = "neomei",
                inAppAccountVerified = true,
            ),
            contactSession = VerifiedContactSession(
                verificationId = "vfy_local_kuke_1",
                role = ContactVerificationRole.CUSTOMER,
                stableContactId = "quukk2026",
                displayTitle = "酷客",
                chatWindowTitle = "酷客",
                primaryWechatId = "neomei",
                sourceProof = SOURCE_PROOF_OCR_CONTACT_PROFILE,
                verifiedAtMs = nowMs - 10_000L,
                expiresAtMs = nowMs + 280_000L,
                serverVerificationId = "ctv_fresh_kuke_1",
                subscriptionId = "svc_test_1",
                bindingVersion = 2,
                chatEntered = true,
                captureConsentMode = "explicit_one_time_user_consent",
                serverVerifiedAtMs = nowMs - 10_000L,
                serverExpiresAtMs = nowMs + 880_000L,
            ),
            wsOnline = true,
            screenUnlocked = true,
            priorTailAnchorText = "W Al.Easy",
            nowMs = nowMs,
            explicitOneTimeUserConsent = true,
        )
        assertTrue(res.messageZh + " code=" + res.errorCode, res.errorCode.isBlank())
        assertEquals(1, res.newlyQueuedCount)
        assertEquals("你好啊，调试好了么？怎么一直收不到你的消息", engine.peekNextPending()?.contentText)
    }

    @Test
    fun ambiguousSideContainerProofOverridesTextLineXCoordinate() {
        val bounds = intArrayOf(185, 171, 296, 192)
        val bubbleBounds = intArrayOf(155, 108, 845, 204)
        assertEquals(
            WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF,
            WeChatChatBackfillVerifier.classifyBoxOrContainerSide(
                bounds = bounds,
                hasBubbleContainerProof = true,
                bubbleBoundsNorm = bubbleBounds,
                provenBubbleSide = 2,
            ),
        )
    }

    @Test
    fun wrappedLineJoinDoesNotInsertSpaceInsideChineseOrAfterChinese() {
        assertEquals("怎么一直收不到你的消息", WeChatChatBackfillVerifier.normalizeWrappedBubbleLines("怎么一直收\n不到你的消息"))
        assertEquals("持续integration", WeChatChatBackfillVerifier.normalizeWrappedBubbleLines("持续\nintegration"))
        assertEquals("基于AI模型", WeChatChatBackfillVerifier.normalizeWrappedBubbleLines("基于AI\n模型"))
        assertEquals("hello world", WeChatChatBackfillVerifier.normalizeWrappedBubbleLines("hello\nworld"))
    }
}
