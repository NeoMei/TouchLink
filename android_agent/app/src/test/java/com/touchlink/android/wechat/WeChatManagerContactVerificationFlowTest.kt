package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatManagerContactVerificationFlowTest {
    private val boundId = "neomei"
    private val pairingCode = "L256Q7"

    private fun newGuard(): WeChatGuardEngine {
        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                boundWechatId = boundId,
                subscriptionId = "svc_eeaf4b8a67914d64",
                bindingVersion = 2,
            )
        )
        guard.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true, profilesWithWeChatCount = 2))
        return guard
    }

    private fun winMeta(id: Int, title: String = "", focused: Boolean = true, active: Boolean = true) =
        VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = title,
            windowId = id,
            isFocused = focused,
            isActive = active,
            osWindowUserMatchPrimary = null,
            rootReadable = true,
        )

    private fun obs(winId: Int, title: String = "", activity: String = "", nowMs: Long = 11_000L) = WindowObservationInput(
        pkg = WECHAT_PACKAGE,
        activity = activity,
        windowTitle = title,
        windowId = winId,
        nodes = listOf(
            UiNodeSummary(1, "android.widget.TextView", "", "", "", intArrayOf(100, 200, 300, 250), emptyList()),
        ),
        visibleWindows = listOf(winMeta(winId, title)),
        nowMs = nowMs,
    )

    private val meOcr = listOf(
        OcrLineBlock("梅雪峰", intArrayOf(300, 270, 430, 315)),
        OcrLineBlock("微信号：$boundId", intArrayOf(270, 380, 580, 425)),
        OcrLineBlock("服务", intArrayOf(150, 685, 250, 730)),
        OcrLineBlock("收藏", intArrayOf(150, 860, 250, 905)),
        OcrLineBlock("朋友圈", intArrayOf(150, 1010, 290, 1055)),
        OcrLineBlock("设置", intArrayOf(150, 1465, 250, 1510)),
    )

    private val chatOcr = listOf(
        OcrLineBlock("点点", intArrayOf(440, 60, 580, 115)),
        OcrLineBlock("周一 19:41", intArrayOf(430, 180, 650, 220)),
        OcrLineBlock("你好", intArrayOf(160, 300, 240, 350)),
        OcrLineBlock("绑定 $pairingCode", intArrayOf(165, 520, 420, 575)),
        OcrLineBlock("可按住 转文字", intArrayOf(400, 2210, 680, 2260)),
        OcrLineBlock("更多功能按钮", intArrayOf(910, 2210, 1050, 2260)),
    )

    private val profileOcr = listOf(
        OcrLineBlock("点点&", intArrayOf(220, 180, 360, 235)),
        OcrLineBlock("朋友资料", intArrayOf(120, 450, 260, 495)),
        OcrLineBlock("微信号：DianDianMusic", intArrayOf(120, 560, 560, 610)),
        OcrLineBlock("地区", intArrayOf(120, 660, 220, 705)),
        OcrLineBlock("上海 浦东新区", intArrayOf(350, 660, 620, 705)),
        OcrLineBlock("发消息", intArrayOf(440, 860, 640, 920)),
        OcrLineBlock("朋友权限", intArrayOf(120, 960, 300, 1010)),
    )

    private fun startOnMe(guard: WeChatGuardEngine, meWinId: Int = 100) {
        guard.onWindowObservation(obs(meWinId, "微信", "com.tencent.mm.ui.LauncherUI", 9_900L))
        val start = guard.startContactVerificationFlow(
            role = ContactVerificationRole.MANAGER,
            targetDisplayName = "",
            pairingCode = pairingCode,
            nowMs = 10_000L,
        )
        assertEquals("need_primary_me_tab", start.step)
        val meStep = guard.stepContactVerificationFromOcr(meOcr, obs(meWinId, "微信", nowMs = 10_100L), true)
        assertEquals("need_private_chat", meStep.step)
        assertTrue(guard.isOcrPrimaryVerified())
    }

    @Test
    fun managerFlowSurvivesActivityWindowChangesAcrossMeChatInfoAndProfileWithVerifyStepConsent() {
        val guard = newGuard()
        startOnMe(guard, meWinId = 100)
        val meProofAt = 10_100L

        // Simulate passive observation on ChattingUI (windowId=200, no nodes readable yet).
        val chatObs = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.chatting.ChattingUI",
            windowTitle = "",
            windowId = 200,
            nodes = emptyList(),
            visibleWindows = listOf(winMeta(200, "")),
            nowMs = 20_000L,
        )
        val passiveChat = guard.onWindowObservation(chatObs)
        assertTrue(passiveChat.allowed)
        assertEquals(WeChatWindowSource.PRIMARY_VERIFIED, passiveChat.source)
        assertTrue(guard.isOcrPrimaryVerified())

        // User taps verify in private chat -> single-shot OCR consent on windowId=200.
        guard.beginOcrConsentSuspension(expectedWindowId = 200, nowMs = 20_100L, ocrMode = "verify_step")
        assertTrue(guard.hasActiveOcrConsentSuspension(20_200L))
        // System dialog -> app selector -> background PASSIVE_PROBE from closing windows.
        guard.onWindowObservation(
            WindowObservationInput(
                pkg = "com.android.systemui",
                activity = "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity",
                windowId = 201,
                visibleWindows = listOf(
                    VisibleWindowMeta(pkg = "com.android.systemui", windowId = 201, isFocused = true, isActive = true),
                ),
                nowMs = 20_300L,
            )
        )
        assertTrue("consent must survive system prompt passive probe", guard.hasActiveOcrConsentSuspension(20_400L))
        guard.onWindowObservation(
            WindowObservationInput(
                pkg = "com.android.systemui",
                activity = "com.android.systemui.mediaprojection.appselector.MediaProjectionAppSelectorActivity",
                windowId = 202,
                visibleWindows = listOf(
                    VisibleWindowMeta(pkg = "com.android.systemui", windowId = 202, isFocused = true, isActive = true),
                    winMeta(200, "", focused = false, active = false),
                ),
                nowMs = 20_500L,
            )
        )
        assertTrue("consent must survive app selector observation", guard.hasActiveOcrConsentSuspension(20_600L))
        // Returning WeChat window with closing system overlay in visibleWindows (PASSIVE_PROBE).
        guard.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.chatting.ChattingUI",
                windowTitle = "",
                windowId = 200,
                visibleWindows = listOf(
                    winMeta(200, ""),
                    VisibleWindowMeta(pkg = "com.android.systemui", windowId = 202, rootReadable = false, isFocused = false, isActive = true),
                ),
                nowMs = 20_700L,
            )
        )
        assertTrue("consent must survive returning-to-wechat passive probe with closing overlay", guard.hasActiveOcrConsentSuspension(20_800L))

        // Own bridge activity observation (non-focused own window metas alongside).
        guard.noteOcrConsentActivityWindow(203, 20_900L)
        guard.restoreOcrConsentIfMatching(
            pkg = WECHAT_PACKAGE,
            windowTitle = "",
            windowId = 200,
            nowMs = 21_000L,
            visibleWindows = listOf(winMeta(200, "")),
        )
        val chatStep = guard.stepContactVerificationFromOcr(
            chatOcr,
            obs(200, "", nowMs = 21_200L),
            explicitOneTimeUserConsent = true,
        )
        assertEquals("need_contact_profile, err=${chatStep.errorCode} reason=${chatStep.reasonZh}", "need_contact_profile", chatStep.step)
        assertEquals("need_contact_profile", chatStep.step)
        assertTrue(guard.isOcrPrimaryVerified())

        // Navigate to SingleChatInfoUI (windowId=300) then ContactInfoUI (windowId=400, empty windowTitle).
        val infoObs = obs(300, "聊天信息", "com.tencent.mm.ui.SingleChatInfoUI", nowMs = 22_000L)
        assertTrue(guard.onWindowObservation(infoObs).allowed)
        val profileWinObs = obs(400, "", "com.tencent.mm.ui.ContactInfoUI", nowMs = 23_000L)
        val profPassive = guard.onWindowObservation(profileWinObs)
        assertTrue(profPassive.allowed)
        assertEquals(WeChatWindowSource.PRIMARY_VERIFIED, profPassive.source)
        assertTrue("Me proof must survive activity chain transitions within flow", guard.isOcrPrimaryVerified())

        guard.beginOcrConsentSuspension(expectedWindowId = 400, nowMs = 23_100L, ocrMode = "verify_step")
        guard.noteOcrConsentActivityWindow(401, 23_200L)
        assertTrue(
            guard.restoreOcrConsentIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "",
                windowId = 400,
                nowMs = 23_300L,
                visibleWindows = listOf(winMeta(400, "")),
            )
        )
        val profStep = guard.stepContactVerificationFromOcr(
            profileOcr,
            obs(400, "", nowMs = 23_500L),
            explicitOneTimeUserConsent = true,
        )
        assertEquals("prof step err=${profStep.errorCode} reason=${profStep.reasonZh}", true, profStep.ok)
        assertEquals("verified", profStep.step)
        assertNotNull(profStep.eventPayload)
        val payload = profStep.eventPayload!!
        assertEquals("manager", payload.getString("role"))
        assertEquals("DianDianMusic", payload.getString("stable_contact_id"))
        assertEquals("neomei", payload.getString("verified_wechat_id"))
        assertEquals(pairingCode, payload.getString("pairing_code"))
        assertEquals("media_projection_contact_profile", payload.getString("source_proof"))
        assertEquals("explicit_one_time_user_consent", payload.getString("capture_consent_mode"))
        assertTrue(meProofAt > 0L)
    }

    private val realLiveMeOcr = listOf(
        OcrLineBlock("梅雪峰", intArrayOf(257, 127, 408, 152), confidence = 0.95f),
        OcrLineBlock("微信号：$boundId", intArrayOf(243, 164, 600, 182), confidence = 0.95f, secondaryText = "微信号：$boundId", secondaryConfidence = 0.98f),
        OcrLineBlock("服务", intArrayOf(45, 400, 115, 422), confidence = 0.95f, secondaryText = "服务", secondaryConfidence = 0.99f),
        OcrLineBlock("收藏", intArrayOf(45, 480, 115, 502), confidence = 0.95f, secondaryText = "收藏", secondaryConfidence = 0.99f),
        OcrLineBlock("朋友圈", intArrayOf(45, 560, 115, 582), confidence = 0.95f, secondaryText = "朋友圈", secondaryConfidence = 0.99f),
        OcrLineBlock("设置", intArrayOf(45, 720, 115, 742), confidence = 0.95f, secondaryText = "设置", secondaryConfidence = 0.99f),
        OcrLineBlock("小店与卡包", intArrayOf(45, 640, 175, 662), confidence = 0.95f, secondaryText = "小店与卡包", secondaryConfidence = 0.99f),
    )

    private val realLiveChatOcr = listOf(
        OcrLineBlock("点点", intArrayOf(452, 68, 534, 87), confidence = 0.92f),
        OcrLineBlock("22:45", intArrayOf(464, 815, 536, 824), confidence = 0.93f),
        OcrLineBlock("绑定 $pairingCode", intArrayOf(189, 869, 423, 888), confidence = 0.83f, bubbleId = "b1", bubbleBoundsNorm = intArrayOf(150, 860, 460, 900), hasBubbleContainerProof = true, provenBubbleSide = 1),
        OcrLineBlock("可按住 转文字", intArrayOf(339, 938, 550, 955), confidence = 0.92f),
    )

    // Exact structure captured from logcat 23:32 on window 8158 (after spacing fix on wxid).
    private val realLiveProfileOcr = listOf(
        OcrLineBlock("く", intArrayOf(37, 68, 60, 87), confidence = 0.18f, secondaryText = "<", secondaryConfidence = 0.99f),
        OcrLineBlock("明友资料", intArrayOf(39, 271, 186, 287), confidence = 0.65f, secondaryText = "朋友资料", secondaryConfidence = 1.0f),
        OcrLineBlock("电话", intArrayOf(44, 308, 111, 322), confidence = 0.63f, secondaryText = "电话", secondaryConfidence = 1.0f),
        OcrLineBlock("照片", intArrayOf(42, 337, 109, 353), confidence = 0.87f),
        OcrLineBlock("朋友圈", intArrayOf(41, 410, 150, 427), confidence = 0.67f, secondaryText = "朋友圈", secondaryConfidence = 1.0f),
        OcrLineBlock("视頻号", intArrayOf(39, 501, 145, 518), confidence = 0.58f, secondaryText = "视频号", secondaryConfidence = 1.0f),
        OcrLineBlock("点点息", intArrayOf(257, 127, 408, 152), confidence = 0.62f, secondaryText = "点点", secondaryConfidence = 1.0f),
        OcrLineBlock("微信号：Dian DianMusic", intArrayOf(243, 164, 663, 182), confidence = 0.728f, mlkitCropCorroborated = true),
        OcrLineBlock("地区：上海 浦东新区", intArrayOf(239, 190, 615, 208), confidence = 0.74f),
        OcrLineBlock("13917970234", intArrayOf(258, 309, 488, 321), confidence = 0.94f),
        OcrLineBlock("1张照片", intArrayOf(256, 337, 384, 354), confidence = 0.68f, secondaryText = "1张照片", secondaryConfidence = 1.0f),
        OcrLineBlock("点点爱创作", intArrayOf(258, 502, 442, 518), confidence = 0.73f),
        OcrLineBlock("O发消息", intArrayOf(400, 638, 600, 659), confidence = 0.62f, secondaryText = "发消息", secondaryConfidence = 1.0f),
        OcrLineBlock("8音视频通话", intArrayOf(356, 700, 645, 723), confidence = 0.46f, secondaryText = "音视频通话", secondaryConfidence = 1.0f),
    )

    @Test
    fun realCapturedDiandianProfileOcrExtractsDianDianMusicAndCleanTitle() {
        val normalized = WeChatChatBackfillVerifier.normalizeCorroboratedInlineWechatIdLine("微信号：Dian DianMusic")
        assertEquals("微信号:DianDianMusic", normalized)
        val check = WeChatChatBackfillVerifier.detectContactProfileFromOcr(realLiveProfileOcr, boundId)
        assertEquals("profile check err=${check.errorCode} reason=${check.reasonZh}", true, check.found)
        assertEquals("DianDianMusic", check.wechatId)
        assertEquals("点点", check.displayTitle)
    }

    @Test
    fun step2SurvivesFirstOverlayDiscardAndCrossWindowConsentRestoreWithoutReturningToMeTab() {
        verifyManagerOnNewWindow(pairingCode)
    }

    @Test
    fun reverifyBoundManagerDoesNotSubmitHistoricalPairingBubble() {
        verifyManagerOnNewWindow("")
    }

    private fun verifyManagerOnNewWindow(requestedCode: String) {
        val guard = newGuard()
        val meObs = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.LauncherUI",
            windowTitle = "微信",
            windowId = 100,
            nodes = emptyList(),
            visibleWindows = listOf(winMeta(100, "微信")),
            nowMs = 9_900L,
        )
        guard.onWindowObservation(meObs)
        guard.startContactVerificationFlow(
            role = ContactVerificationRole.MANAGER,
            targetDisplayName = "点点",
            pairingCode = requestedCode,
            nowMs = 10_000L,
        )
        val meStep = guard.stepContactVerificationFromOcr(realLiveMeOcr, meObs.copy(nowMs = 10_100L), true)
        assertEquals("me step=${meStep.step} ${meStep.errorCode}", "need_private_chat", meStep.step)

        val chatObs = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            windowId = 8127,
            nodes = emptyList(),
            visibleWindows = listOf(winMeta(8127)),
            nowMs = 10_200L,
        )
        val chatStep = guard.stepContactVerificationFromOcr(realLiveChatOcr, chatObs, true)
        assertEquals("chat step=${chatStep.step} ${chatStep.errorCode} ${chatStep.reasonZh}", "need_contact_profile", chatStep.step)

        // Navigate to profile (window 8158) and start verify_step consent.
        val profObs = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            windowId = 8158,
            nodes = emptyList(),
            visibleWindows = listOf(winMeta(8158)),
            nowMs = 10_300L,
        )
        guard.beginOcrConsentSuspension(expectedWindowId = 8158, nowMs = 10_350L, ocrMode = "verify_step")
        // Attempt 1 fails via cancelOcrConsentSuspension (system prompt overlay race).
        guard.cancelOcrConsentSuspension("UNEXPECTED_OVERLAY")

        // Attempt 2: new consent session, confirm system consent, restore on new window 8200.
        guard.beginOcrConsentSuspension(expectedWindowId = 8158, nowMs = 10_500L, ocrMode = "verify_step")
        guard.noteVerifyStepOcrSystemConsentResult(
            ocrMode = "verify_step",
            nowMs = 10_800L,
        )
        val restored = guard.restoreOcrConsentIfMatching(
            pkg = WECHAT_PACKAGE,
            windowTitle = "",
            windowId = 8200,
            nowMs = 10_900L,
            visibleWindows = listOf(winMeta(8200, "")),
        )
        assertTrue("cross-window restore must succeed", restored)

        val profStep = guard.stepContactVerificationFromOcr(
            realLiveProfileOcr,
            obs(8200, "", nowMs = 11_000L),
            explicitOneTimeUserConsent = true,
        )
        assertEquals("prof step=${profStep.step} ${profStep.errorCode} ${profStep.reasonZh}", true, profStep.ok)
        assertEquals("DianDianMusic", profStep.eventPayload?.getString("stable_contact_id"))
        assertEquals(requestedCode, profStep.eventPayload?.optString("pairing_code"))
    }

    @Test
    fun realPassiveNavigationChaosBetweenChatAndProfileKeepsAnchorAndReachesVerified() {
        val guard = newGuard()
        val meObs = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.LauncherUI",
            windowId = 8221,
            nodes = listOf(UiNodeSummary(1, "android.widget.TextView", "", "", "", intArrayOf(0, 0, 10, 10), emptyList())),
            visibleWindows = listOf(winMeta(8221)),
            nowMs = 9_900L,
        )
        guard.onWindowObservation(meObs)
        guard.startContactVerificationFlow(
            role = ContactVerificationRole.MANAGER,
            targetDisplayName = "点点",
            pairingCode = pairingCode,
            nowMs = 10_000L,
        )
        assertEquals("need_private_chat", guard.stepContactVerificationFromOcr(realLiveMeOcr, meObs.copy(nowMs = 10_100L), true).step)

        val chatObs = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            windowId = 8221,
            nodes = emptyList(),
            visibleWindows = listOf(winMeta(8221)),
            nowMs = 10_200L,
        )
        val chatStep = guard.stepContactVerificationFromOcr(realLiveChatOcr, chatObs, true)
        assertEquals("need_contact_profile", chatStep.step)

        // Now simulate real ColorOS passive events during 私聊 -> 聊天信息 -> 资料页 navigation:
        // 1) transition overlap where old & new WeChat windows both appear in visibleWindows
        val ev1 = guard.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.SingleChatInfoUI",
                windowId = 8235,
                nodes = emptyList(),
                visibleWindows = listOf(winMeta(8221, focused = false, active = false), winMeta(8235)),
                nowMs = 10_300L,
            )
        )
        assertTrue("ev1 meta=${guard.currentPendingVerificationFlowMeta(nowMs = 10_310L)} src=${ev1.source}", guard.currentPendingVerificationFlowMeta(nowMs = 10_310L)?.hasChatAnchor == true)
        // 2) unreadable tree on new window while transition settles
        val ev2 = guard.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.SingleChatInfoUI",
                windowId = 8235,
                nodes = emptyList(),
                visibleWindows = listOf(winMeta(8235)),
                nowMs = 10_400L,
            )
        )
        assertTrue("ev2 meta=${guard.currentPendingVerificationFlowMeta(nowMs = 10_410L)} src=${ev2.source} err=${ev2.errorCode} reason=${ev2.reasonZh}", guard.currentPendingVerificationFlowMeta(nowMs = 10_410L)?.hasChatAnchor == true)
        // 3) own floating bar overlay or systemui transient alongside WeChat
        val ev3 = guard.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.ContactInfoUI",
                windowId = 8243,
                nodes = listOf(UiNodeSummary(1, "android.widget.TextView", "", "", "", intArrayOf(0, 0, 10, 10), emptyList())),
                visibleWindows = listOf(
                    winMeta(8243),
                    VisibleWindowMeta(pkg = "com.touchlink.android", windowId = 8240, isFocused = false, rootReadable = true),
                ),
                nowMs = 10_500L,
            )
        )
        assertTrue("ev3 meta=${guard.currentPendingVerificationFlowMeta(nowMs = 10_510L)} src=${ev3.source} err=${ev3.errorCode}", guard.currentPendingVerificationFlowMeta(nowMs = 10_510L)?.hasChatAnchor == true)

        // Now user taps verify on profile (window 8243)
        guard.beginOcrConsentSuspension(expectedWindowId = 8243, nowMs = 10_600L, ocrMode = "verify_step")
        guard.onWindowObservation(
            WindowObservationInput(
                pkg = "com.android.systemui",
                activity = "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity",
                windowId = 8250,
                visibleWindows = listOf(VisibleWindowMeta(pkg = "com.android.systemui", windowId = 8250, isFocused = true)),
                nowMs = 10_700L,
            )
        )
        guard.noteVerifyStepOcrSystemConsentResult(ocrMode = "verify_step", nowMs = 10_800L)
        val restored = guard.restoreOcrConsentIfMatching(
            pkg = WECHAT_PACKAGE,
            windowTitle = "",
            windowId = 8243,
            nowMs = 10_900L,
            visibleWindows = listOf(winMeta(8243, "")),
        )
        assertTrue("restore must succeed", restored)
        val profStep = guard.stepContactVerificationFromOcr(
            realLiveProfileOcr,
            obs(8243, "", nowMs = 11_000L),
            explicitOneTimeUserConsent = true,
        )
        assertEquals("prof step=${profStep.step} ${profStep.errorCode} ${profStep.reasonZh}", true, profStep.ok)
        assertEquals("DianDianMusic", profStep.eventPayload?.getString("stable_contact_id"))
    }

    @Test
    fun cloneOrDualChooserStillWipesStepAnchorEvenAfterStep1Confirmed() {
        for (mode in listOf("clone", "chooser")) {
            val guard = newGuard()
            val meObs = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 100,
                nodes = listOf(UiNodeSummary(1, "android.widget.TextView", "", "", "", intArrayOf(0, 0, 10, 10), emptyList())),
                visibleWindows = listOf(winMeta(100)),
                nowMs = 9_900L,
            )
            guard.onWindowObservation(meObs)
            guard.startContactVerificationFlow(ContactVerificationRole.MANAGER, "点点", pairingCode, nowMs = 10_000L)
            assertEquals("need_private_chat", guard.stepContactVerificationFromOcr(realLiveMeOcr, meObs.copy(nowMs = 10_100L), true).step)
            assertEquals("need_contact_profile", guard.stepContactVerificationFromOcr(
                realLiveChatOcr,
                WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 100, visibleWindows = listOf(winMeta(100)), nowMs = 10_200L),
                true,
            ).step)

            if (mode == "clone") {
                guard.onWindowObservation(
                    WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        windowId = 555,
                        osWindowUserMatchPrimary = false,
                        visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 555, osWindowUserMatchPrimary = false, rootReadable = true)),
                        nowMs = 10_300L,
                    )
                )
            } else {
                guard.onWindowObservation(
                    WindowObservationInput(
                        pkg = "com.android.systemui",
                        windowId = 556,
                        nodes = listOf(
                            UiNodeSummary(1, "android.widget.TextView", "", "选择要打开的应用", "", intArrayOf(0, 0, 10, 10), emptyList(), win = "dialog"),
                            UiNodeSummary(2, "android.widget.TextView", "", "微信", "", intArrayOf(0, 20, 10, 30), emptyList(), win = "dialog"),
                            UiNodeSummary(3, "android.widget.TextView", "", "微信（分身）", "", intArrayOf(0, 40, 10, 50), emptyList(), win = "dialog"),
                        ),
                        visibleWindows = listOf(VisibleWindowMeta(pkg = "com.android.systemui", windowId = 556, rootReadable = true)),
                        nowMs = 10_300L,
                    )
                )
            }
            // Even after returning to primary WeChat profile with new consent, must NOT pass without fresh Me proof
            guard.beginOcrConsentSuspension(expectedWindowId = 100, nowMs = 10_400L, ocrMode = "verify_step")
            guard.noteVerifyStepOcrSystemConsentResult(ocrMode = "verify_step", nowMs = 10_500L)
            guard.restoreOcrConsentIfMatching(pkg = WECHAT_PACKAGE, windowTitle = "", windowId = 100, nowMs = 10_600L, visibleWindows = listOf(winMeta(100)))
            val step = guard.stepContactVerificationFromOcr(realLiveProfileOcr, obs(100, nowMs = 10_700L), true)
            assertFalse("$mode must not verify contact from preserved anchor", step.ok)
        }
    }

    @Test
    fun backgroundPassiveProbeOnOwnFloatingBarDoesNotDiscardVerifyStepConsent() {
        val guard = newGuard()
        startOnMe(guard, meWinId = 100)
        guard.beginOcrConsentSuspension(expectedWindowId = 100, nowMs = 11_000L, ocrMode = "verify_step")
        guard.noteOcrConsentActivityWindow(24, 11_200L)
        val decision = guard.onWindowObservation(
            WindowObservationInput(
                pkg = "com.touchlink.android",
                activity = "",
                windowTitle = "",
                windowId = 50,
                nodes = emptyList(),
                visibleWindows = listOf(
                    VisibleWindowMeta(pkg = "com.touchlink.android", windowId = 50, isFocused = false, isActive = false, rootReadable = true),
                ),
                nowMs = 11_400L,
            )
        )
        assertEquals("OCR_CONSENT_SUSPENDED", decision.errorCode)
        assertTrue("own floating bar window during verify_step must not kill consent", guard.hasActiveOcrConsentSuspension(11_500L))
    }

    @Test
    fun cloneUserWindowOrMultiWechatWindowStillBlocksAndClearsPrimaryProofDuringFlow() {
        val guard = newGuard()
        startOnMe(guard, meWinId = 100)
        val cloneDecision = guard.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信分身",
                windowId = 777,
                osWindowUserMatchPrimary = false,
                visibleWindows = listOf(
                    VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信分身", windowId = 777, osWindowUserMatchPrimary = false),
                ),
                nowMs = 20_000L,
            )
        )
        assertFalse(cloneDecision.allowed)
        assertFalse(guard.isOcrPrimaryVerified())
        val stepAfterClone = guard.stepContactVerificationFromOcr(
            chatOcr,
            obs(777, "微信分身", nowMs = 20_100L).copy(osWindowUserMatchPrimary = false),
            true,
        )
        assertFalse(stepAfterClone.ok)
        assertEquals("CLONE_WINDOW_FORBIDDEN", stepAfterClone.errorCode)
    }

    @Test
    fun managerChatStepRejectsWhenPairingCodeNotObservedInPrivateChat() {
        val guard = newGuard()
        startOnMe(guard, meWinId = 100)
        val withoutCode = listOf(
            OcrLineBlock("点点", intArrayOf(440, 60, 580, 115)),
            OcrLineBlock("你好呀", intArrayOf(160, 300, 260, 350)),
            OcrLineBlock("可按住 转文字", intArrayOf(400, 2210, 680, 2260)),
        )
        val res = guard.stepContactVerificationFromOcr(withoutCode, obs(200, "", nowMs = 20_000L), true)
        assertFalse(res.ok)
        assertEquals("need_private_chat", res.step)
        assertEquals("PAIRING_CODE_NOT_OBSERVED_IN_PRIVATE_CHAT", res.errorCode)
    }

    @Test
    fun titleMatchingStripsGenderIconArtifactButDoesNotCollapseRealEmojiNicks() {
        assertTrue(WeChatInAppAccountDetector.titlesMatch("点点", "点点&"))
        assertTrue(WeChatInAppAccountDetector.titlesMatch("点点", "点点＆"))
        assertTrue(WeChatInAppAccountDetector.titlesMatch("点点", "点点♀"))
        assertFalse(WeChatInAppAccountDetector.titlesMatch("点点", "点点💋"))
    }
}
