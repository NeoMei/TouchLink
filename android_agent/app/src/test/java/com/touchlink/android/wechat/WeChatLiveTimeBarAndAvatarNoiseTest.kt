package com.touchlink.android.wechat

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatLiveTimeBarAndAvatarNoiseTest {
    private val canvasRgb = 0xFFEDEDED.toInt()
    private val bubbleWhite = 0xFFFFFFFF.toInt()
    private val dividerGray = 0xFFDADADA.toInt()
    private val toolbarGray = 0xFFF7F7F7.toInt()
    private val iconDark = 0xFF333333.toInt()

    private data class BoxFill(val l: Int, val t: Int, val r: Int, val b: Int, val rgb: Int) {
        fun contains(px: Int, py: Int): Boolean = px in l until r && py in t until b
    }

    private fun isInCircle(px: Int, py: Int, cx: Int, cy: Int, r: Int): Boolean {
        val dx = px - cx
        val dy = py - cy
        return dx * dx + dy * dy <= r * r
    }

    private fun buildPixels(boxes: List<BoxFill>): (Int, Int) -> Int {
        return { px, py ->
            when {
                py in 2174..2175 -> dividerGray
                py in 2176..2196 -> toolbarGray
                py == 2197 -> if (px in 133..837) canvasRgb else toolbarGray
                py in 2198..2303 && px in 133..837 -> bubbleWhite
                py == 2304 -> if (px in 133..837) canvasRgb else toolbarGray
                py in 2198..2309 -> when {
                    isInCircle(px, py, 82, 2251, 36) -> iconDark
                    isInCircle(px, py, 882, 2251, 36) -> iconDark
                    isInCircle(px, py, 990, 2251, 36) -> iconDark
                    else -> toolbarGray
                }
                py >= 2310 -> 0xFF111111.toInt()
                boxes.any { it.contains(px, py) } -> boxes.first { it.contains(px, py) }.rgb
                else -> canvasRgb
            }
        }
    }

    private fun normBox(l: Int, t: Int, r: Int, b: Int, rgb: Int): BoxFill = BoxFill(
        l = (l * 1080) / 1000,
        t = (t * 2376) / 1000,
        r = (r * 1080) / 1000,
        b = (b * 2376) / 1000,
        rgb = rgb,
    )

    private fun sampleBlocks(
        raw: List<OcrLineBlock>,
        pixels: (Int, Int) -> Int,
    ): List<OcrLineBlock> {
        val w = 1080
        val h = 2376
        val pre = LocalScreenOcrCapture.measureBottomInputBarForChat(raw, w, h, pixels)
        val seg = LocalScreenOcrCapture.assignBubbleContainersFromSamplerWithMeasurement(raw, w, h, pixels, pre)
        return LocalScreenOcrCapture.attachHistoryMediaBoundaryObservation(seg, w, h, pixels, precomputedInputBar = pre)
    }

    private fun newSessionAndGuard(nowMs: Long): Triple<VerifiedContactSession, GuardDecision, WindowObservationInput> {
        val sess = VerifiedContactSession(
            verificationId = "v_ocr_time_1",
            role = ContactVerificationRole.CUSTOMER,
            stableContactId = "quukk2026",
            displayTitle = "酷客",
            primaryWechatId = "neomei",
            chatWindowTitle = "酷客",
            sourceProof = SOURCE_PROOF_OCR_CONTACT_PROFILE,
            serverVerificationId = "cv_time_bar_1",
            subscriptionId = "sub_1",
            bindingVersion = 2,
            verifiedAtMs = nowMs - 10_000L,
            expiresAtMs = nowMs + 890_000L,
        )
        val guard = GuardDecision(
            allowed = true,
            source = WeChatWindowSource.PRIMARY_VERIFIED,
            activeCloneSlot = WeChatSlot.PRIMARY.wire,
            observedWechatId = "neomei",
            inAppAccountVerified = true,
        )
        return Triple(sess, guard, WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = nowMs))
    }

    private fun avatarFill(l: Int, t: Int, r: Int, b: Int): BoxFill = BoxFill(
        (l * 1080) / 1000,
        (t * 2376) / 1000,
        (r * 1080) / 1000,
        (b * 2376) / 1000,
        0xFFD8A898.toInt(),
    )

    @Test
    fun timeBarCorroborationAcceptsStrayTrailingStrokesAndRejectsMismatches() {
        val okBlock = OcrLineBlock("昨天 13:561", intArrayOf(432, 789, 569, 803), confidence = 0.642f, secondaryText = "昨天 13:56", secondaryConfidence = 0.973f)
        assertEquals("昨天13:56", WeChatChatBackfillVerifier.resolveCorroboratedTimeBarText(okBlock))
        assertTrue(WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(okBlock))

        val pipeSuffix = OcrLineBlock("下午 14:08|", intArrayOf(420, 300, 580, 320), confidence = 0.5f, secondaryText = "下午14:08", secondaryConfidence = 0.95f)
        assertEquals("下午14:08", WeChatChatBackfillVerifier.resolveCorroboratedTimeBarText(pipeSuffix))

        // Non-prefix or different time from secondary must never be accepted
        assertNull(
            WeChatChatBackfillVerifier.resolveCorroboratedTimeBarText(
                okBlock.copy(secondaryText = "14:00"),
            ),
        )
        assertNull(
            WeChatChatBackfillVerifier.resolveCorroboratedTimeBarText(
                okBlock.copy(text = "系统维护中", secondaryText = "昨天 13:56"),
            ),
        )
        // More than 2 trailing characters or non-stroke letters is not stroke noise
        assertNull(
            WeChatChatBackfillVerifier.resolveCorroboratedTimeBarText(
                okBlock.copy(text = "昨天 13:56123"),
            ),
        )
        assertNull(
            WeChatChatBackfillVerifier.resolveCorroboratedTimeBarText(
                okBlock.copy(text = "昨天 13:56abc"),
            ),
        )
        // Low secondary confidence or off-center lane or bubble container must reject
        assertNull(
            WeChatChatBackfillVerifier.resolveCorroboratedTimeBarText(
                okBlock.copy(secondaryConfidence = 0.60f),
            ),
        )
        assertNull(
            WeChatChatBackfillVerifier.resolveCorroboratedTimeBarText(
                okBlock.copy(boundsNorm = intArrayOf(140, 789, 380, 803)),
            ),
        )
        assertNull(
            WeChatChatBackfillVerifier.resolveCorroboratedTimeBarText(
                okBlock.copy(hasBubbleContainerProof = true),
            ),
        )
    }

    @Test
    fun realNoiseMixEnablesNormalBaselineAndCollectsOnlyNewIncomingAfterListScroll() {
        val baseRaw = listOf(
            OcrLineBlock("04:30", intArrayOf(53, 20, 141, 32), confidence = 0.901f),
            OcrLineBlock("酷客", intArrayOf(452, 67, 534, 86), confidence = 0.723f),
            OcrLineBlock("未命名11.jp2", intArrayOf(243, 104, 496, 123), confidence = 0.697f, secondaryText = "未命名11.jp2", secondaryConfidence = 0.999f),
            OcrLineBlock("21.3 KB", intArrayOf(243, 133, 360, 145), confidence = 0.907f),
            OcrLineBlock("周一18:10", intArrayOf(431, 199, 566, 212), confidence = 0.800f),
            OcrLineBlock("Q", intArrayOf(31, 490, 128, 534), confidence = 0.441f, secondaryText = "Q", secondaryConfidence = 0.952f),
            OcrLineBlock("周一18:40", intArrayOf(431, 449, 568, 460), confidence = 0.807f),
            OcrLineBlock(
                "Q",
                intArrayOf(510, 259, 792, 384),
                confidence = 0.430f,
                secondaryText = "Q",
                secondaryConfidence = 0.940f,
                bubbleId = "ocr_right_img",
                bubbleBoundsNorm = intArrayOf(498, 249, 804, 394),
                hasBubbleContainerProof = true,
                provenBubbleSide = 2,
            ),
            OcrLineBlock("|将图片 添加到备注", intArrayOf(356, 736, 642, 751), confidence = 0.702f),
            OcrLineBlock("昨天 13:561", intArrayOf(432, 789, 569, 803), confidence = 0.642f, secondaryText = "昨天 13:56", secondaryConfidence = 0.973f),
            OcrLineBlock("Q", intArrayOf(32, 834, 126, 878), confidence = 0.379f, secondaryText = "Q", secondaryConfidence = 0.950f),
            OcrLineBlock("你站着来回转圈,是在干嘛,一晚", intArrayOf(189, 846, 811, 865), confidence = 0.632f, secondaryText = "你站着来回转圈，是在干嘛，一晚", secondaryConfidence = 0.998f),
            OcrLineBlock("上了,还没搞定吗?", intArrayOf(189, 871, 548, 890), confidence = 0.605f, secondaryText = "上了，还没搞定吗？", secondaryConfidence = 0.981f),
            OcrLineBlock("|可按住转文字", intArrayOf(340, 939, 551, 954), confidence = 0.548f, secondaryText = "可按住转文字", secondaryConfidence = 1.0f),
            OcrLineBlock("+", intArrayOf(922, 939, 950, 955), confidence = 0.551f, secondaryText = "+", secondaryConfidence = 0.882f),
        )
        val baseBoxes = listOf(
            BoxFill((243 * 1080) / 1000, (98 * 2376) / 1000, (504 * 1080) / 1000, (148 * 2376) / 1000, bubbleWhite),
            BoxFill((498 * 1080) / 1000, (249 * 2376) / 1000, (804 * 1080) / 1000, (394 * 2376) / 1000, bubbleWhite),
            BoxFill((147 * 1080) / 1000, (836 * 2376) / 1000, (841 * 1080) / 1000, (900 * 2376) / 1000, bubbleWhite),
            avatarFill(29, 488, 132, 537),
            avatarFill(29, 832, 131, 881),
        )
        val basePixels = buildPixels(baseBoxes)
        val sampled = sampleBlocks(baseRaw, basePixels)

        // Left avatar rail Q blocks are removed by pixel evidence; right self bubble and real message survive
        assertFalse(sampled.any { it.boundsNorm[1] >= 148 && it.boundsNorm[0] < 60 && it.boundsNorm[2] < 145 })
        assertTrue(sampled.any { it.text.startsWith("你站着来回转圈") })

        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(sampled, requiredTargetName = "酷客")
        assertTrue(parsed.ok)
        assertFalse(parsed.hasUncertainNoticeOrBubble)
        assertFalse(parsed.hasLowConfidenceInbound)
        assertEquals("酷客", parsed.observedHeaderTitle)
        val timeItems = parsed.items.filter { it.side == WeChatChatBackfillVerifier.ChatBubbleSide.CENTER_SYSTEM }
        assertTrue("timeItems=" + timeItems.joinToString { it.text }, timeItems.any { it.text.replace(" ", "") == "昨天13:56" && it.hasCorroboratedConfidence })
        assertFalse(parsed.items.any { it.text.contains("13:561") })
        val leftItems = parsed.items.filter { it.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND }
        assertEquals(1, leftItems.size)
        assertTrue(leftItems[0].hasCorroboratedConfidence)

        val now = 1_766_900_000_000L
        val (sess, guard, obs) = newSessionAndGuard(now)
        val live = WeChatLiveReceptionEngine()
        val baseRes = live.enableFromOcr(
            ocrBlocks = sampled,
            input = obs,
            guardDecision = guard,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(baseRes.messageZh, LiveReceptionStatus.ACTIVE, baseRes.status)
        assertEquals(0, baseRes.newlyQueuedCount)
        if (com.touchlink.android.BuildConfig.DEBUG) {
            assertTrue(baseRes.debugDiagnostic.contains("BASELINE_SET"))
        } else {
            assertEquals("", baseRes.debugDiagnostic)
        }

        // New message arrives: message area shifts up; hint and top titles remain, old bubbles shift up.
        // Keep shift <= 105 so the right-card Q block (top=259) stays inside the chat band (top >= 148) instead of being parsed as header.
        val dy = 105
        val shiftedRaw = ArrayList<OcrLineBlock>()
        for (b in baseRaw) {
            val top = b.boundsNorm[1]
            val bot = b.boundsNorm[3]
            val isMsgArea = top in 150..900 || (top < 160 && bot > 148)
            if (!isMsgArea) {
                shiftedRaw.add(b)
                continue
            }
            val nb = b.boundsNorm.copyOf()
            nb[1] = top - dy
            nb[3] = bot - dy
            if (nb[3] <= 148) continue
            shiftedRaw.add(
                b.copy(
                    boundsNorm = nb,
                    bubbleId = if (b.hasBubbleContainerProof) b.bubbleId + "_s" else "",
                    bubbleBoundsNorm = b.bubbleBoundsNorm?.copyOf()?.also {
                        it[1] -= dy
                        it[3] -= dy
                    },
                ),
            )
        }
        shiftedRaw.add(
            OcrLineBlock("请问报价方便发一下吗", intArrayOf(189, 836, 560, 858), confidence = 0.97f),
        )
        val shiftedBoxes = listOf(
            normBox(240, 90 - dy, 505, 150 - dy, bubbleWhite),
            BoxFill((498 * 1080) / 1000, ((249 - dy) * 2376) / 1000, (804 * 1080) / 1000, ((394 - dy) * 2376) / 1000, bubbleWhite),
            BoxFill((147 * 1080) / 1000, ((836 - dy) * 2376) / 1000, (841 * 1080) / 1000, ((900 - dy) * 2376) / 1000, bubbleWhite),
            avatarFill(29, 488 - dy, 132, 537 - dy),
            avatarFill(29, 832 - dy, 131, 881 - dy),
            avatarFill(29, 826, 131, 872),
            normBox(147, 824, 590, 870, bubbleWhite),
        )
        val stepSampled = sampleBlocks(shiftedRaw, buildPixels(shiftedBoxes))
        val stepRes = live.stepFromOcr(
            ocrBlocks = stepSampled,
            input = obs.copy(nowMs = now + 60_000L),
            guardDecision = guard,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(stepRes.messageZh + " diag=" + stepRes.debugDiagnostic, LiveReceptionStatus.ACTIVE, stepRes.status)
        assertEquals(1, stepRes.newlyQueuedCount)
        val pendingTexts = live.peekAllPending().map { it.contentText }
        assertEquals(listOf("请问报价方便发一下吗"), pendingTexts)
    }

    @Test
    fun uncertainCenteredNoticeStillBlocksBaselineEvenIfSecondaryLooksLikeTime() {
        val boxes = listOf(
            normBox(147, 780, 560, 835, bubbleWhite),
        )
        val raw = listOf(
            OcrLineBlock("酷客", intArrayOf(452, 67, 534, 86), confidence = 0.95f),
            OcrLineBlock("居中异常提示文字", intArrayOf(360, 300, 640, 322), confidence = 0.35f, secondaryText = "昨天 13:56", secondaryConfidence = 0.97f),
            OcrLineBlock("好", intArrayOf(189, 792, 218, 814), confidence = 0.98f),
        )
        val sampled = sampleBlocks(raw, buildPixels(boxes))
        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(sampled, requiredTargetName = "酷客")
        assertTrue(parsed.ok)
        assertTrue(parsed.hasUncertainNoticeOrBubble)

        val now = 1_766_900_100_000L
        val (sess, guard, obs) = newSessionAndGuard(now)
        val live = WeChatLiveReceptionEngine()
        val res = live.enableFromOcr(sampled, obs, guard, sess, true, true, explicitOneTimeUserConsent = true)
        assertEquals(LiveReceptionStatus.IDLE, res.status)
    }

    @Test
    fun shortInboundTextAndDigitNearAvatarRailAreNeverFilteredAsAvatarTexture() {
        val boxes = listOf(
            normBox(147, 470, 360, 525, bubbleWhite),
            normBox(147, 790, 340, 845, bubbleWhite),
            avatarFill(29, 486, 128, 532),
        )
        val raw = listOf(
            OcrLineBlock("酷客", intArrayOf(452, 67, 534, 86), confidence = 0.95f),
            OcrLineBlock("好", intArrayOf(188, 484, 222, 508), confidence = 0.97f),
            OcrLineBlock("1", intArrayOf(32, 792, 64, 828), confidence = 0.55f, secondaryText = "1", secondaryConfidence = 0.95f),
            // Even an explicit bubble-proof token inside a bubble must never be dropped by rail filtering
            OcrLineBlock("A", intArrayOf(36, 484, 66, 516), confidence = 0.98f, hasBubbleContainerProof = true),
        )
        val sampled = sampleBlocks(raw, buildPixels(boxes))
        assertTrue(sampled.any { it.text == "好" })
        assertTrue(sampled.any { it.text == "1" })
        assertTrue(sampled.any { it.text == "A" })
    }

    @Test
    fun recognizeWithDriverLivePathAlsoStripsAvatarTileNoise() = runBlocking {
        val pixels = buildPixels(
            listOf(
                avatarFill(29, 488, 132, 537),
                normBox(147, 780, 560, 835, bubbleWhite),
            ),
        )
        val raw = listOf(
            OcrLineBlock("酷客", intArrayOf(452, 67, 534, 86), confidence = 0.95f),
            OcrLineBlock("Q", intArrayOf(31, 490, 128, 534), confidence = 0.441f, secondaryText = "Q", secondaryConfidence = 0.952f),
            OcrLineBlock("在吗，想确认下进度", intArrayOf(188, 792, 420, 815), confidence = 0.98f),
        )
        val out = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2376,
            pixelReader = pixels,
            recycleBitmap = {},
            startRecognition = { _, onTerminal -> onTerminal(Result.success(raw)) {} },
        )
        assertFalse(out.any { it.boundsNorm[0] < 60 && it.boundsNorm[2] < 145 })
        assertTrue(out.any { it.text == "在吗，想确认下进度" })
    }

    @Test
    fun edgeArtifactPunctuationAndDashTimeBarCorroborateWithoutRelaxingBodyOrDigits() {
        val lead1 = OcrLineBlock(
            "你好请问蓝色衬衣还有货吗?",
            intArrayOf(32, 869, 720, 888),
            confidence = 0.632f,
            secondaryText = "？你好请问蓝色衬衣还有货吗？",
            secondaryConfidence = 0.94f,
        )
        assertTrue(WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(lead1))

        val lead2 = OcrLineBlock(
            "你站着来回转圈,是在干嘛,一晚",
            intArrayOf(25, 722, 812, 742),
            confidence = 0.62f,
            secondaryText = "。你站着来回转圈，是在干嘛，一晚",
            secondaryConfidence = 0.956f,
        )
        assertTrue(WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(lead2))

        // Bracket artifact from bubble arrow tip
        val lead3 = OcrLineBlock(
            "你站着来回转圈,是在干嘛,一晚",
            intArrayOf(25, 722, 812, 742),
            confidence = 0.62f,
            secondaryText = "【你站着来回转圈，是在干嘛，一晚",
            secondaryConfidence = 0.95f,
        )
        assertTrue(WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(lead3))

        // Different body character must still reject
        assertFalse(
            WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(
                lead1.copy(secondaryText = "？你好请问白色衬衣还有货吗？"),
            ),
        )
        // Digit mismatch must still reject
        assertFalse(
            WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(
                OcrLineBlock("衬衣128元一件", intArrayOf(170, 500, 500, 525), confidence = 0.62f, secondaryText = "·衬衣129元一件", secondaryConfidence = 0.97f),
            ),
        )
        // Different short ASCII token must reject even if punctuation differs
        assertFalse(
            WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(
                OcrLineBlock("Q", intArrayOf(28, 368, 118, 412), confidence = 0.38f, secondaryText = "P", secondaryConfidence = 0.95f),
            ),
        )

        // Pure time bar corroboration with whitespace difference
        val okTime = OcrLineBlock(
            "14:08",
            intArrayOf(445, 323, 555, 338),
            confidence = 0.65f,
            secondaryText = "14:08",
            secondaryConfidence = 0.928f,
        )
        assertTrue(WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(okTime))
    }

    @Test
    fun narrowAvatarTileBoxesAreStrippedAndCurrentBottomLayoutEnablesBaselineAndStep() {
        // Narrower-than-avatar OCR boxes on left avatar rail (like [28,368,118,412] on real device)
        val avatarTiles = listOf(
            avatarFill(26, 365, 132, 416),
            avatarFill(26, 706, 132, 757),
            avatarFill(26, 852, 132, 903),
        )
        val boxes = avatarTiles + listOf(
            normBox(147, 710, 845, 780, bubbleWhite),
            normBox(147, 855, 760, 902, bubbleWhite),
        )
        val pixels = buildPixels(boxes)
        val raw = listOf(
            OcrLineBlock("酷客", intArrayOf(451, 65, 535, 88), confidence = 0.98f),
            OcrLineBlock("周一18:40", intArrayOf(431, 324, 568, 338), confidence = 0.81f),
            OcrLineBlock("Q", intArrayOf(28, 368, 118, 412), confidence = 0.44f, secondaryText = "Q", secondaryConfidence = 0.95f),
            OcrLineBlock("|将图片 添加到备注", intArrayOf(354, 611, 645, 629), confidence = 0.702f, secondaryText = "将图片 添加到备注", secondaryConfidence = 0.975f),
            OcrLineBlock("昨天 13:561", intArrayOf(400, 668, 527, 680), confidence = 0.642f, secondaryText = "昨天 13:56", secondaryConfidence = 0.974f),
            OcrLineBlock("Q", intArrayOf(28, 709, 118, 753), confidence = 0.38f, secondaryText = "Q", secondaryConfidence = 0.95f),
            OcrLineBlock("你站着来回转圈,是在干嘛,一晚", intArrayOf(32, 723, 812, 742), confidence = 0.632f, secondaryText = "你站着来回转圈，是在干嘛，一晚", secondaryConfidence = 0.997f),
            OcrLineBlock("上了,还没搞定吗?", intArrayOf(32, 747, 551, 767), confidence = 0.605f, secondaryText = "上了，还没搞定吗？", secondaryConfidence = 0.98f),
            OcrLineBlock("08:23", intArrayOf(461, 813, 538, 827), confidence = 0.88f),
            OcrLineBlock("Q", intArrayOf(28, 856, 118, 899), confidence = 0.37f, secondaryText = "Q", secondaryConfidence = 0.95f),
            OcrLineBlock("你好请问蓝色衬衣还有货吗?", intArrayOf(25, 869, 720, 888), confidence = 0.632f, secondaryText = "？你好请问蓝色衬衣还有货吗？", secondaryConfidence = 0.94f),
            OcrLineBlock("|可按住转文字", intArrayOf(340, 940, 554, 956), confidence = 0.548f, secondaryText = "可按住转文字", secondaryConfidence = 0.999f),
        )
        val sampled = sampleBlocks(raw, pixels)
        assertFalse("avatar Q tiles should be filtered", sampled.any { it.text == "Q" && it.boundsNorm[0] < 60 })
        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(sampled, requiredTargetName = "酷客")
        assertTrue(parsed.ok)
        assertEquals("uncDetail=" + parsed.uncertainDetail, false, parsed.hasLowConfidenceInbound || parsed.hasUncertainNoticeOrBubble)
        assertFalse(parsed.items.any { it.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND && !it.hasCorroboratedConfidence })

        val now = 1_766_910_000_000L
        val (sess, guard, obs) = newSessionAndGuard(now)
        val live = WeChatLiveReceptionEngine()
        val baseRes = live.enableFromOcr(sampled, obs, guard, sess, true, true, explicitOneTimeUserConsent = true)
        assertEquals(baseRes.messageZh, LiveReceptionStatus.ACTIVE, baseRes.status)
        assertEquals(0, baseRes.newlyQueuedCount)

        // Simulate a new incoming bubble appended below the existing bottom bubble with uniform scroll up
        val dy = 80
        val shifted = ArrayList<OcrLineBlock>()
        for (b in sampled) {
            if (b.boundsNorm[1] in 150..905) {
                val nb = b.boundsNorm.copyOf()
                nb[1] -= dy
                nb[3] -= dy
                if (nb[3] > 148) shifted.add(b.copy(boundsNorm = nb))
            } else {
                shifted.add(b)
            }
        }
        shifted.add(
            OcrLineBlock("蓝色衬衣还有M码吗多少钱", intArrayOf(175, 860, 660, 880), confidence = 0.97f),
        )
        val stepBoxes = listOf(normBox(147, 848, 720, 892, bubbleWhite)) + boxes
        val stepSampled = LocalScreenOcrCapture.attachHistoryMediaBoundaryObservation(
            LocalScreenOcrCapture.assignBubbleContainersFromSamplerWithMeasurement(
                shifted, 1080, 2376, buildPixels(stepBoxes),
                LocalScreenOcrCapture.measureBottomInputBarForChat(shifted, 1080, 2376, buildPixels(stepBoxes)),
            ),
            1080, 2376, buildPixels(stepBoxes),
        )
        val stepRes = live.stepFromOcr(
            stepSampled, obs.copy(nowMs = now + 60_000L), guard, sess, true, true, explicitOneTimeUserConsent = true,
        )
        assertEquals(stepRes.messageZh + " diag=" + stepRes.debugDiagnostic, LiveReceptionStatus.ACTIVE, stepRes.status)
        assertEquals(1, stepRes.newlyQueuedCount)
        assertEquals("蓝色衬衣还有M码吗多少钱", live.peekNextPending()?.contentText)
    }

    @Test
    fun livePartialTimeoutPreservesCompletedSecondPassLines() = runBlocking {
        val gate = java.util.concurrent.CountDownLatch(1)
        val raw = listOf(
            OcrLineBlock("你站着来回转圈", intArrayOf(175, 700, 600, 720), confidence = 0.62f),
            OcrLineBlock("蓝色衬衣", intArrayOf(175, 780, 450, 800), confidence = 0.62f),
        )
        val out = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2376,
            pixelReader = { _, _ -> 0xFFEDEDED.toInt() },
            recycleBitmap = {},
            secondPassTimeoutMs = 120L,
            secondPassInitTimeoutMs = 300L,
            preservePartialOnTimeout = true,
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(
                        widthPx: Int,
                        heightPx: Int,
                        pixelReader: (Int, Int) -> Int,
                        boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult {
                        return if (boundsNorm[1] == 700) {
                            LocalScreenOcrCapture.SecondaryLineResult("你站着来回转圈", 0.98f)
                        } else {
                            gate.await(1, java.util.concurrent.TimeUnit.SECONDS)
                            LocalScreenOcrCapture.SecondaryLineResult("蓝色衬衣", 0.98f)
                        }
                    }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(raw)) {} },
        )
        gate.countDown()
        val first = out.single { it.boundsNorm[1] == 700 }
        val second = out.single { it.boundsNorm[1] == 780 }
        assertEquals("你站着来回转圈", first.secondaryText)
        assertEquals(0.98f, first.secondaryConfidence, 0.001f)
        assertEquals("", second.secondaryText)
        assertTrue(WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(first))
        assertFalse(WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(second))
    }
}

class ContrastConflictRecheckEligibilityTest {
    @Test
    fun contrastConflictRecheck_onlyEligibleForHighConfidenceSecondaryConflictInChatBand() {
        // Real device case: ML Kit misread 来->來 and 干->千 at 0.547 while PP-OCR read exact text at 0.990
        val realCase = OcrLineBlock(
            "你站着來回转圈,是在千嘛,一晚",
            intArrayOf(173, 723, 752, 766),
            confidence = 0.547f,
            secondaryText = "你站着来回转圈，是在干嘛，一晚",
            secondaryConfidence = 0.990f,
        )
        assertTrue(LocalScreenOcrCapture.shouldRunContrastConflictMlKitRecheck(realCase))

        // Already high confidence primary -> no recheck needed
        assertFalse(
            LocalScreenOcrCapture.shouldRunContrastConflictMlKitRecheck(
                realCase.copy(confidence = 0.85f),
            ),
        )
        // Low secondary confidence -> never recheck
        assertFalse(
            LocalScreenOcrCapture.shouldRunContrastConflictMlKitRecheck(
                realCase.copy(secondaryConfidence = 0.75f),
            ),
        )
        // Agreeing text (only punctuation differs) -> no recheck
        assertFalse(
            LocalScreenOcrCapture.shouldRunContrastConflictMlKitRecheck(
                realCase.copy(text = "你站着来回转圈，是在干嘛，一晚"),
            ),
        )
        // WeChat ID rows never go through punctuation-folded recheck
        assertFalse(
            LocalScreenOcrCapture.shouldRunContrastConflictMlKitRecheck(
                realCase.copy(text = "微信号：quukk2026", secondaryText = "微信号:quukk2026"),
            ),
        )
        // Header / input bar outside chat band -> excluded
        assertFalse(
            LocalScreenOcrCapture.shouldRunContrastConflictMlKitRecheck(
                realCase.copy(boundsNorm = intArrayOf(173, 50, 752, 95)),
            ),
        )
    }

    @Test
    fun mergedBubbleBox_carriesMatchingMultiLineSecondaryText() {
        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
            listOf(
                OcrLineBlock("酷客", intArrayOf(440, 55, 560, 90), 0.99f),
                OcrLineBlock("08:23", intArrayOf(460, 200, 540, 225), 0.98f),
                OcrLineBlock(
                    "你站着来回转圈，是在干嘛，一晚",
                    intArrayOf(175, 723, 752, 766),
                    0.632f,
                    secondaryText = "你站着来回转圈，是在干嘛，一晚",
                    secondaryConfidence = 0.998f,
                ),
                OcrLineBlock(
                    "上了，还没搞定吗？",
                    intArrayOf(175, 774, 550, 818),
                    0.605f,
                    secondaryText = "上了，还没搞定吗？",
                    secondaryConfidence = 0.981f,
                ),
                OcrLineBlock("可按住 转文字", intArrayOf(330, 939, 560, 960), 0.95f),
            ),
        )
        assertTrue(parsed.ok)
        assertFalse(parsed.hasLowConfidenceInbound)
    }
}
