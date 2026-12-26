package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.model.AgentSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class WeChatOcrLiveVerificationTest {

    private fun singleEmptyRootNode(): List<UiNodeSummary> = listOf(
        UiNodeSummary(
            id = 1,
            cls = "FrameLayout",
            res = "",
            text = "",
            desc = "",
            bounds = intArrayOf(0, 0, 1000, 1000),
            flags = listOf("clickable"),
        )
    )

    private fun newGuardEngine(): WeChatGuardEngine = WeChatGuardEngine(
        WeChatIsolationConfig(
            sameDeviceDualMode = true,
            csSlot = "primary",
            managerSlot = "clone",
            boundAccountName = "客服主号",
            boundWechatId = "wxid_cs_primary",
            subscriptionId = "sub_primary_1",
            bindingVersion = 2,
        )
    )

    @Test
    fun emptyAndSingleEmptyNodeA11yFailsClosedWhenUnverified() {
        val engine = newGuardEngine()
        val emptyDecision = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 77,
                nodeCount = 0,
                nodes = emptyList(),
                nowMs = 10_000L,
            )
        )
        assertFalse(emptyDecision.allowed)
        assertEquals("WECHAT_SOURCE_UNKNOWN", emptyDecision.errorCode)

        val singleNodeDecision = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 77,
                nodeCount = 1,
                nodes = singleEmptyRootNode(),
                nowMs = 10_500L,
            )
        )
        assertFalse(singleNodeDecision.allowed)
        assertEquals("WECHAT_SOURCE_UNKNOWN", singleNodeDecision.errorCode)

        engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "张三",
            nowMs = 10_600L,
        )
        val stepEmpty = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 77,
                nodeCount = 1,
                nodes = singleEmptyRootNode(),
                nowMs = 10_700L,
            )
        )
        assertFalse(stepEmpty.ok)
        assertEquals("WECHAT_PRIMARY_UNVERIFIED", stepEmpty.errorCode)
    }

    @Test
    fun fullOcrVerificationAndLiveBaselineIncrementWithStrictGuards() {
        val engine = newGuardEngine()
        val liveEngine = WeChatLiveReceptionEngine()

        val started = engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "林女士",
            nowMs = 20_000L,
        )
        assertFalse(started.ok)
        assertEquals("need_primary_me_tab", started.step)

        val wrongMe = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("微信号：wxid_other_acct", intArrayOf(220, 220, 720, 270)),
                OcrLineBlock("服务", intArrayOf(120, 420, 300, 470)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 20_100L),
            explicitOneTimeUserConsent = true,
        )
        assertFalse(wrongMe.ok)
        assertEquals("IN_APP_ACCOUNT_SWITCHED", wrongMe.errorCode)

        val profileAsMe = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(260, 140, 520, 200)),
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(260, 240, 700, 290)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 20_150L),
            explicitOneTimeUserConsent = true,
        )
        assertFalse(profileAsMe.ok)
        assertEquals("NOT_ME_TAB_SCREEN", profileAsMe.errorCode)

        val meOk = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("客服主号", intArrayOf(240, 150, 520, 205)),
                OcrLineBlock("微信号", intArrayOf(240, 220, 360, 265)),
                OcrLineBlock("wxid_cs_primary", intArrayOf(375, 220, 690, 265)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 20_200L),
            explicitOneTimeUserConsent = true,
        )
        assertFalse(meOk.ok)
        assertEquals("need_private_chat", meOk.step)
        assertTrue(meOk.reasonZh.contains("下一步"))
        assertTrue(engine.isOcrPrimaryVerified())

        val passiveSameWindow = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 88,
                nodeCount = 1,
                nodes = singleEmptyRootNode(),
                nowMs = 20_500L,
            )
        )
        assertTrue(passiveSameWindow.allowed)
        assertEquals(WeChatWindowSource.PRIMARY_VERIFIED, passiveSameWindow.source)
        assertEquals("wxid_cs_primary", passiveSameWindow.observedWechatId)

        engine.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 20_600L)
        val systemUiFg = engine.onForegroundOrWindowChanged(
            pkg = "com.android.systemui",
            activity = ".MediaProjectionPermissionActivity",
            windowId = 900,
            nowMs = 20_700L,
        )
        assertEquals(WeChatWindowSource.NON_WECHAT, systemUiFg.source)
        assertTrue(
            engine.restoreOcrConsentIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = 88,
                nowMs = 21_200L,
            )
        )

        val groupAnchorFail = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("VIP客户群(6)", intArrayOf(280, 55, 720, 110)),
                OcrLineBlock("你好", intArrayOf(145, 240, 400, 300)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 21_300L),
            explicitOneTimeUserConsent = true,
        )
        assertFalse(groupAnchorFail.ok)
        assertEquals("GROUP_CHAT_FORBIDDEN", groupAnchorFail.errorCode)

        val chatAnchorOk = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("10:05", intArrayOf(440, 160, 560, 200)),
                OcrLineBlock("请问有现货吗？", intArrayOf(150, 230, 560, 290)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 21_400L),
            explicitOneTimeUserConsent = true,
        )
        assertFalse(chatAnchorOk.ok)
        assertEquals("need_contact_profile", chatAnchorOk.step)
        assertTrue(chatAnchorOk.reasonZh.contains("林女士"))

        val selfProfileFail = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(280, 150, 520, 200)),
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(280, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 21_500L),
            explicitOneTimeUserConsent = true,
        )
        assertFalse(selfProfileFail.ok)
        assertEquals("CONTACT_IS_SELF_ACCOUNT", selfProfileFail.errorCode)

        val profileVerified = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(280, 150, 520, 200)),
                OcrLineBlock("微信号：wxid_lin_cust88", intArrayOf(280, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 21_600L),
            explicitOneTimeUserConsent = true,
        )
        assertTrue(profileVerified.reasonZh, profileVerified.ok)
        assertEquals("verified", profileVerified.step)
        assertEquals("wxid_lin_cust88", profileVerified.session!!.stableContactId)
        assertEquals(SOURCE_PROOF_OCR_CONTACT_PROFILE, profileVerified.session!!.sourceProof)
        assertEquals("explicit_one_time_user_consent", profileVerified.session!!.captureConsentMode)
        val ctvPayload = profileVerified.eventPayload!!
        assertEquals(SOURCE_PROOF_OCR_CONTACT_PROFILE, ctvPayload.getString("source_proof"))
        assertEquals("explicit_one_time_user_consent", ctvPayload.getString("capture_consent_mode"))
        assertEquals("primary", ctvPayload.getString("wechat_clone_slot"))
        assertEquals(0, ctvPayload.getInt("android_user_id"))
        assertTrue(ctvPayload.getBoolean("stable_contact_id_verified"))
        assertEquals("verified_device", ctvPayload.getString("identity_confidence"))

        val serverAck = JSONObject()
            .put("ok", true)
            .put("contact_verification_id", "ctv_srv_ocr_1")
            .put("subscription_id", "sub_primary_1")
            .put("binding_version", 2)
        val confirmed = engine.confirmServerContactVerification(
            localVerificationId = profileVerified.session!!.verificationId,
            serverVerificationId = serverAck.getString("contact_verification_id"),
            subscriptionId = serverAck.getString("subscription_id"),
            bindingVersion = serverAck.getInt("binding_version"),
        )
        assertNotNull(confirmed)

        val baselineInput = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 22_000L)
        val guardNow = engine.checkScreenshotAllowed(22_000L)
        val baselineRes = liveEngine.enableFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("10:05", intArrayOf(440, 160, 560, 200)),
                OcrLineBlock("请问有现货吗？", intArrayOf(150, 230, 560, 290)),
                OcrLineBlock("有现货的，今天可发", intArrayOf(340, 320, 845, 380)),
            ),
            input = baselineInput,
            guardDecision = guardNow,
            contactSession = engine.getActiveVerifiedContact(22_000L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 22_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, baselineRes.status)
        assertTrue(liveEngine.isOcrMode())
        assertNull(liveEngine.peekNextPending())
        engine.markActiveContactChatEnteredFromOcr(22_000L)
        engine.setLiveReceptionContinuity(true)

        val passiveWatch = liveEngine.step(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 88,
                nodeCount = 1,
                nodes = singleEmptyRootNode(),
                nowMs = 23_000L,
            ),
            guardDecision = engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    windowId = 88,
                    nodeCount = 1,
                    nodes = singleEmptyRootNode(),
                    nowMs = 23_000L,
                )
            ),
            contactSession = engine.getActiveVerifiedContact(23_000L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 23_000L,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, passiveWatch.status)
        assertFalse(passiveWatch.contactSessionInvalidated)

        val incRes = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("10:05", intArrayOf(440, 160, 560, 200)),
                OcrLineBlock("请问有现货吗？", intArrayOf(150, 230, 560, 290)),
                OcrLineBlock("有现货的，今天可发", intArrayOf(340, 320, 845, 380)),
                OcrLineBlock("那我要两件黑色L码", intArrayOf(150, 410, 620, 470)),
                OcrLineBlock("好的马上为您登记", intArrayOf(360, 500, 845, 560)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 24_000L),
            guardDecision = engine.checkScreenshotAllowed(24_000L),
            contactSession = engine.getActiveVerifiedContact(24_000L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 24_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(1, incRes.newlyQueuedCount)
        assertEquals(1, incRes.pendingCount)
        val msg = liveEngine.peekNextPending()!!
        assertEquals("那我要两件黑色L码", msg.contentText)
        assertEquals(SOURCE_PROOF_OCR_LIVE_CHAT, msg.sourceProof)
        assertEquals("explicit_one_time_user_consent", msg.captureConsentMode)
        val wire = msg.toWirePayload()
        assertEquals(SOURCE_PROOF_OCR_LIVE_CHAT, wire.getString("source_proof"))
        assertEquals("explicit_one_time_user_consent", wire.getString("capture_consent_mode"))
        assertEquals("sub_primary_1", wire.getString("subscription_id"))
        assertEquals(2, wire.getInt("binding_version"))
        assertEquals("wxid_cs_primary", wire.getString("verified_wechat_id"))
        assertEquals("wxid_lin_cust88", wire.getString("stable_contact_id"))
        assertEquals("ctv_srv_ocr_1", wire.getString("contact_verification_id"))
        assertEquals("primary", wire.getString("wechat_clone_slot"))
        assertEquals(0, wire.getInt("android_user_id"))
        assertFalse(wire.getBoolean("is_group"))

        val repeatRes = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("有现货的，今天可发", intArrayOf(340, 320, 845, 380)),
                OcrLineBlock("那我要两件黑色L码", intArrayOf(150, 410, 620, 470)),
                OcrLineBlock("好的马上为您登记", intArrayOf(360, 500, 845, 560)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 25_000L),
            guardDecision = engine.checkScreenshotAllowed(25_000L),
            contactSession = engine.getActiveVerifiedContact(25_000L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 25_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(0, repeatRes.newlyQueuedCount)

        liveEngine.onScrollEvent(scrolledUp = true, nowMs = 26_000L)
        val ocrScrolledSameTail = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("好的马上为您登记", intArrayOf(360, 240, 845, 300)),
                OcrLineBlock("上周历史询问1", intArrayOf(150, 330, 560, 390)),
                OcrLineBlock("上周历史询问2", intArrayOf(150, 420, 560, 480)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 29_500L),
            guardDecision = engine.checkScreenshotAllowed(29_500L),
            contactSession = engine.getActiveVerifiedContact(29_500L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 29_500L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(0, ocrScrolledSameTail.newlyQueuedCount)
        assertEquals(LiveReceptionStatus.PAUSED, ocrScrolledSameTail.status)
        assertEquals("LIVE_ANCHOR_LOST", ocrScrolledSameTail.errorCode)
        assertTrue(ocrScrolledSameTail.messageZh.contains("重新核对"))
        assertTrue(ocrScrolledSameTail.messageZh.contains("补收"))

        val reEnableBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("请问有现货吗？", intArrayOf(150, 230, 560, 290)),
            OcrLineBlock("好的马上为您登记", intArrayOf(360, 320, 845, 380)),
        )
        val reEnableInput = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 30_000L)
        val reEnableRejected = liveEngine.enableFromOcr(
            ocrBlocks = reEnableBlocks,
            input = reEnableInput,
            guardDecision = engine.checkScreenshotAllowed(30_000L),
            contactSession = engine.getActiveVerifiedContact(30_000L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 30_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, reEnableRejected.status)
        assertEquals("HISTORY_BASELINE_SCROLL_REJECTED", reEnableRejected.errorCode)
        assertEquals(0, reEnableRejected.newlyQueuedCount)
        assertTrue(reEnableRejected.awaitingBottomConfirm)

        val confirmReturn = liveEngine.confirmReturnedToLatestPosition(
            input = reEnableInput.copy(
                nowMs = 30_200L,
                osWindowUserMatchPrimary = true,
                visibleWindows = listOf(
                    VisibleWindowMeta(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = reEnableInput.windowId,
                        isFocused = true,
                        isActive = true,
                        osWindowUserMatchPrimary = true,
                        rootReadable = true,
                    )
                ),
            ),
            guardDecision = engine.checkScreenshotAllowed(30_200L),
            contactSession = engine.getActiveVerifiedContact(30_200L),
            screenUnlocked = true,
            ocrBlocks = reEnableBlocks,
            nowMs = 30_200L,
        )
        assertEquals("", confirmReturn.errorCode)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            liveEngine.enableFromOcr(
                ocrBlocks = reEnableBlocks,
                input = reEnableInput.copy(nowMs = 30_300L),
                guardDecision = engine.checkScreenshotAllowed(30_300L),
                contactSession = engine.getActiveVerifiedContact(30_300L),
                wsOnline = true,
                screenUnlocked = true,
                nowMs = 30_300L,
                explicitOneTimeUserConsent = true,
            ).status,
        )
        val ocrAnchorLost = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("完全不重合的历史消息", intArrayOf(150, 240, 580, 300)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 31_000L),
            guardDecision = engine.checkScreenshotAllowed(31_000L),
            contactSession = engine.getActiveVerifiedContact(31_000L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 31_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(0, ocrAnchorLost.newlyQueuedCount)
        assertEquals(LiveReceptionStatus.PAUSED, ocrAnchorLost.status)
        assertEquals("LIVE_ANCHOR_LOST", ocrAnchorLost.errorCode)
        assertTrue(ocrAnchorLost.messageZh.contains("重新核对"))
        assertTrue(ocrAnchorLost.messageZh.contains("补收"))
    }

    @Test
    fun ocrConsentAndLiveSessionInvalidateOnLockCloneAndWindowChange() {
        val engine = newGuardEngine()
        val liveEngine = WeChatLiveReceptionEngine()

        engine.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "张三", nowMs = 30_000L)
        engine.stepContactVerificationFromOcr(
            listOf(
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 720, 270)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 55, nowMs = 30_100L),
            explicitOneTimeUserConsent = true,
        )
        engine.beginOcrConsentSuspension(expectedWindowId = 55, nowMs = 30_200L)
        assertFalse(
            engine.restoreOcrConsentIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信(分身)",
                windowId = 55,
                nowMs = 30_300L,
            )
        )

        engine.stepContactVerificationFromOcr(
            listOf(
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 720, 270)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 55, nowMs = 31_000L),
            explicitOneTimeUserConsent = true,
        )
        engine.beginOcrConsentSuspension(expectedWindowId = 55, nowMs = 31_100L)
        assertFalse(
            engine.restoreOcrConsentIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = 99,
                nowMs = 31_200L,
            )
        )

        engine.stepContactVerificationFromOcr(
            listOf(
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 720, 270)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 55, nowMs = 32_000L),
            explicitOneTimeUserConsent = true,
        )
        engine.beginOcrConsentSuspension(expectedWindowId = 55, nowMs = 32_100L)
        engine.onScreenLockedOrOff()
        assertFalse(
            engine.restoreOcrConsentIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = 55,
                nowMs = 32_200L,
            )
        )

        val lockDenied = liveEngine.enableFromOcr(
            ocrBlocks = listOf(OcrLineBlock("张三", intArrayOf(380, 55, 620, 110))),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 55, nowMs = 32_300L),
            guardDecision = GuardDecision(allowed = false, errorCode = "WECHAT_SOURCE_UNKNOWN"),
            contactSession = null,
            wsOnline = true,
            screenUnlocked = false,
            nowMs = 32_300L,
        )
        assertEquals("SCREEN_LOCKED", lockDenied.errorCode)
    }

    @Test
    fun ocrConsentModeNeverInferredFromUnconsentedCacheOrA11y() {
        val engine = newGuardEngine()
        val liveEngine = WeChatLiveReceptionEngine()

        engine.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "林女士", nowMs = 40_000L)
        val unconsentedMe = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("客服主号", intArrayOf(240, 150, 520, 205)),
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(240, 220, 700, 265)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 40_100L),
        )
        assertFalse(unconsentedMe.ok)
        assertEquals("SCREEN_CONSENT_REQUIRED", unconsentedMe.errorCode)
        assertNull(unconsentedMe.eventPayload)

        engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("客服主号", intArrayOf(240, 150, 520, 205)),
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(240, 220, 700, 265)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 40_200L),
            explicitOneTimeUserConsent = true,
        )
        engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("你好", intArrayOf(150, 230, 420, 290)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 40_300L),
            explicitOneTimeUserConsent = true,
        )
        val unconsentedProfile = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(280, 150, 520, 200)),
                OcrLineBlock("微信号：wxid_lin_cust88", intArrayOf(280, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 40_400L),
            explicitOneTimeUserConsent = false,
        )
        assertFalse(unconsentedProfile.ok)
        assertEquals("SCREEN_CONSENT_REQUIRED", unconsentedProfile.errorCode)
        assertNull(unconsentedProfile.eventPayload)

        val consentedProfile = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(280, 150, 520, 200)),
                OcrLineBlock("微信号：wxid_lin_cust88", intArrayOf(280, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 40_500L),
            explicitOneTimeUserConsent = true,
        )
        assertTrue(consentedProfile.ok)
        assertEquals("explicit_one_time_user_consent", consentedProfile.eventPayload!!.getString("capture_consent_mode"))

        engine.confirmServerContactVerification(
            localVerificationId = consentedProfile.session!!.verificationId,
            serverVerificationId = "ctv_srv_ocr_consent",
            subscriptionId = "sub_primary_1",
            bindingVersion = 2,
        )

        val unconsentedBaseline = liveEngine.enableFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("你好", intArrayOf(150, 230, 420, 290)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 40_600L),
            guardDecision = engine.checkScreenshotAllowed(40_600L),
            contactSession = engine.getActiveVerifiedContact(40_600L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 40_600L,
            explicitOneTimeUserConsent = false,
        )
        assertEquals(LiveReceptionStatus.IDLE, unconsentedBaseline.status)
        assertEquals("SCREEN_CONSENT_REQUIRED", unconsentedBaseline.errorCode)

        val consentedBaseline = liveEngine.enableFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("你好", intArrayOf(150, 230, 420, 290)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 40_700L),
            guardDecision = engine.checkScreenshotAllowed(40_700L),
            contactSession = engine.getActiveVerifiedContact(40_700L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 40_700L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, consentedBaseline.status)
        engine.markActiveContactChatEnteredFromOcr(40_700L)
        engine.setLiveReceptionContinuity(true)

        val unconsentedStep = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("你好", intArrayOf(150, 230, 420, 290)),
                OcrLineBlock("未授权缓存新消息", intArrayOf(150, 330, 560, 390)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 40_800L),
            guardDecision = engine.checkScreenshotAllowed(40_800L),
            contactSession = engine.getActiveVerifiedContact(40_800L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 40_800L,
            explicitOneTimeUserConsent = false,
        )
        assertEquals("SCREEN_CONSENT_REQUIRED", unconsentedStep.errorCode)
        assertEquals(0, liveEngine.getPendingCount())
        assertNull(liveEngine.peekNextPending())

        val a11yPollWithNodes = liveEngine.step(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 91,
                nodeCount = 3,
                nodes = listOf(
                    UiNodeSummary(1, "TextView", "", "林女士", "", intArrayOf(380, 55, 620, 110), emptyList()),
                    UiNodeSummary(2, "TextView", "", "你好", "", intArrayOf(150, 230, 420, 290), emptyList()),
                    UiNodeSummary(3, "TextView", "", "无障碍不得推断OCR授权", "", intArrayOf(150, 330, 560, 390), emptyList()),
                ),
                nowMs = 40_900L,
            ),
            guardDecision = engine.checkScreenshotAllowed(40_900L),
            contactSession = engine.getActiveVerifiedContact(40_900L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 40_900L,
        )
        assertEquals(0, a11yPollWithNodes.newlyQueuedCount)
        assertNull(liveEngine.peekNextPending())

        val missingOcrConsentWire = LiveInboundMessage(
            sourceMsgId = "m1",
            dedupeKey = "d1",
            contentText = "hi",
            occurredAtIso = "2026-12-21T01:50:00Z",
            occurredAtMs = 41_000L,
            observedHeaderTitle = "林女士",
            verifiedWechatId = "wxid_cs_primary",
            stableContactId = "wxid_lin_cust88",
            roleWire = "customer",
            subscriptionId = "sub_primary_1",
            bindingVersion = 2,
            contactVerificationId = "ctv_srv_ocr_consent",
            sourceProof = SOURCE_PROOF_OCR_LIVE_CHAT,
            captureConsentMode = "",
        ).toWirePayload()
        assertFalse(missingOcrConsentWire.has("capture_consent_mode"))

        val a11ySpoofWire = LiveInboundMessage(
            sourceMsgId = "m2",
            dedupeKey = "d2",
            contentText = "hi",
            occurredAtIso = "2026-12-21T01:50:01Z",
            occurredAtMs = 41_001L,
            observedHeaderTitle = "林女士",
            verifiedWechatId = "wxid_cs_primary",
            stableContactId = "wxid_lin_cust88",
            roleWire = "customer",
            subscriptionId = "sub_primary_1",
            bindingVersion = 2,
            contactVerificationId = "ctv_srv_a11y",
            sourceProof = SOURCE_PROOF_A11Y_LIVE_CHAT,
            captureConsentMode = "explicit_one_time_user_consent",
        ).toWirePayload()
        assertFalse(a11ySpoofWire.has("capture_consent_mode"))
    }

    @Test
    fun ocrInboundKeywordsInPrivateChatStayActiveWhileActualNonChatPagesPause() {
        val engine = newGuardEngine()
        val liveEngine = WeChatLiveReceptionEngine()
        engine.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "林女士", nowMs = 40_000L)
        engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("客服主号", intArrayOf(240, 150, 520, 205)),
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(240, 220, 690, 265)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 66, nowMs = 40_100L),
        )
        engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("你好", intArrayOf(150, 230, 320, 290)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 66, nowMs = 40_200L),
        )
        val verified = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(280, 150, 520, 200)),
                OcrLineBlock("微信号：wxid_lin_cust88", intArrayOf(280, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 66, nowMs = 40_300L),
        )
        assertTrue(verified.ok)
        engine.confirmServerContactVerification(verified.session!!.verificationId, "cv_kw_1", "sub_primary_1", 2)

        val enterBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("在吗", intArrayOf(150, 230, 320, 290)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val enterRes = liveEngine.enableFromOcr(
            ocrBlocks = enterBlocks,
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 66, nowMs = 40_400L),
            guardDecision = engine.checkScreenshotAllowed(40_400L),
            contactSession = engine.getActiveVerifiedContact(40_400L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 40_400L,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, enterRes.status)
        engine.markActiveContactChatEnteredFromOcr(40_400L)
        engine.setLiveReceptionContinuity(true)

        val keywordBubblesBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("在吗", intArrayOf(150, 230, 320, 290)),
            OcrLineBlock("支付", intArrayOf(150, 320, 270, 380)),
            OcrLineBlock("设置", intArrayOf(150, 410, 270, 470)),
            OcrLineBlock("服务", intArrayOf(150, 500, 270, 560)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val anchorRes = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(keywordBubblesBlocks)
        assertTrue(anchorRes.reasonZh, anchorRes.isPrivateChat)
        assertTrue(anchorRes.inboundTexts.containsAll(listOf("支付", "设置", "服务")))

        val stepKeywords = liveEngine.stepFromOcr(
            ocrBlocks = keywordBubblesBlocks,
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 66, nowMs = 40_800L),
            guardDecision = engine.checkScreenshotAllowed(40_800L),
            contactSession = engine.getActiveVerifiedContact(40_800L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 40_800L,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, stepKeywords.status)
        assertFalse(stepKeywords.contactSessionInvalidated)
        assertEquals(3, stepKeywords.newlyQueuedCount)

        val singleBubbleNoChrome = listOf(
            OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("支付", intArrayOf(150, 260, 270, 320)),
        )
        assertTrue(WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(singleBubbleNoChrome, "林女士").ok)

        val settingsScreen = listOf(
            OcrLineBlock("设置", intArrayOf(420, 55, 580, 110)),
            OcrLineBlock("账号与安全", intArrayOf(120, 220, 420, 280)),
            OcrLineBlock("聊天", intArrayOf(120, 320, 260, 380)),
        )
        val settingsParsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(settingsScreen, "林女士")
        assertFalse(settingsParsed.ok)
        assertEquals("NOT_IN_PRIVATE_CHAT", settingsParsed.errorCode)

        val meTabScreen = listOf(
            OcrLineBlock("客服主号", intArrayOf(240, 150, 520, 205)),
            OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            OcrLineBlock("收藏", intArrayOf(120, 520, 280, 570)),
            OcrLineBlock("设置", intArrayOf(120, 800, 280, 850)),
            OcrLineBlock("微信", intArrayOf(60, 890, 180, 950)),
            OcrLineBlock("我", intArrayOf(820, 890, 940, 950)),
        )
        val leftToMeRes = liveEngine.stepFromOcr(
            ocrBlocks = meTabScreen,
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 66, nowMs = 41_200L),
            guardDecision = engine.checkScreenshotAllowed(41_200L),
            contactSession = engine.getActiveVerifiedContact(41_200L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 41_200L,
        )
        assertEquals(LiveReceptionStatus.PAUSED, leftToMeRes.status)
        assertTrue(leftToMeRes.contactSessionInvalidated)
    }

    @Test
    fun ocrPreservesBubbleBoundariesAndHandlesInsufficientManagerEvidenceConservatively() {
        val closeSeparateWithoutProof = listOf(
            OcrLineBlock("王经理", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("绑定 AB12CD", intArrayOf(150, 230, 420, 270)),
            OcrLineBlock("接管当前客户", intArrayOf(150, 290, 480, 330)),
            OcrLineBlock("暂停自动回复", intArrayOf(150, 352, 480, 392)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val parsedCloseNoProof = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(closeSeparateWithoutProof)
        assertTrue(parsedCloseNoProof.ok)
        assertEquals(
            listOf("绑定 AB12CD", "接管当前客户", "暂停自动回复"),
            parsedCloseNoProof.items.map { it.text },
        )
        val anchorCloseNoProof = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(closeSeparateWithoutProof)
        assertTrue(anchorCloseNoProof.isPrivateChat)
        assertEquals("AB12CD", anchorCloseNoProof.inboundPairingCode)

        val canvasRgb = 0xEDEDED
        val bubbleRgb = 0xFFFFFF
        val segmented = LocalScreenOcrCapture.assignBubbleContainersFromSampler(
            blocks = listOf(
                OcrLineBlock("王经理", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("第一行内容很长需要换行", intArrayOf(150, 220, 620, 260)),
                OcrLineBlock("第二行仍在同一个气泡内", intArrayOf(150, 268, 560, 308)),
                OcrLineBlock("绑定 AB12CD", intArrayOf(150, 334, 420, 374)),
                OcrLineBlock("接管当前客户", intArrayOf(150, 396, 480, 436)),
            ),
            widthPx = 1000,
            heightPx = 1000,
            pixelReader = { px, py ->
                when {
                    px in 135..640 && py in 210..318 -> bubbleRgb
                    px in 135..440 && py in 326..382 -> bubbleRgb
                    px in 135..500 && py in 388..444 -> bubbleRgb
                    else -> canvasRgb
                }
            },
        )
        val segmentedParsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(segmented)
        assertTrue(segmentedParsed.ok)
        assertEquals(
            listOf("第一行内容很长需要换行第二行仍在同一个气泡内", "绑定 AB12CD", "接管当前客户"),
            segmentedParsed.items.map { it.text },
        )

        val engine = newGuardEngine()
        val liveEngine = WeChatLiveReceptionEngine()
        engine.startContactVerificationFlow(ContactVerificationRole.MANAGER, "王经理", pairingCode = "AB12CD", nowMs = 50_000L)
        engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("客服主号", intArrayOf(240, 150, 520, 205)),
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(240, 220, 690, 265)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 71, nowMs = 50_100L),
        )
        val uncertainPairingBlocks = listOf(
            OcrLineBlock("王经理", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("绑定 AB12CD", intArrayOf(150, 230, 420, 270)),
            OcrLineBlock("不要执行", intArrayOf(150, 278, 360, 318)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val uncertainAnchor = engine.stepContactVerificationFromOcr(
            ocrBlocks = uncertainPairingBlocks,
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 71, nowMs = 50_150L),
        )
        assertFalse(uncertainAnchor.ok)
        assertEquals("PAIRING_CODE_NOT_OBSERVED_IN_PRIVATE_CHAT", uncertainAnchor.errorCode)

        val lowConfAnchor = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("王经理", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("绑定 AB12CD", intArrayOf(150, 230, 420, 270), confidence = 0.45f),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 71, nowMs = 50_180L),
        )
        assertFalse(lowConfAnchor.ok)
        assertEquals("PAIRING_CODE_NOT_OBSERVED_IN_PRIVATE_CHAT", lowConfAnchor.errorCode)

        val cleanAnchor = engine.stepContactVerificationFromOcr(
            ocrBlocks = closeSeparateWithoutProof,
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 71, nowMs = 50_200L),
        )
        assertEquals("need_contact_profile", cleanAnchor.step)

        val mgrProfile = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("王经理", intArrayOf(280, 150, 520, 200)),
                OcrLineBlock("微信号：wxid_wang_mgr", intArrayOf(280, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 71, nowMs = 50_300L),
        )
        assertTrue(mgrProfile.ok)
        engine.confirmServerContactVerification(mgrProfile.session!!.verificationId, "cv_mgr_ocr_1", "sub_primary_1", 2)

        val baselineOk = liveEngine.enableFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("王经理", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("绑定 AB12CD", intArrayOf(150, 230, 420, 270), bubbleId = "b1", hasBubbleContainerProof = true),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 71, nowMs = 50_400L),
            guardDecision = engine.checkScreenshotAllowed(50_400L),
            contactSession = engine.getActiveVerifiedContact(50_400L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 50_400L,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, baselineOk.status)
        engine.markActiveContactChatEnteredFromOcr(50_400L)
        engine.setLiveReceptionContinuity(true)

        val uncertainMgrStep = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("王经理", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("绑定 AB12CD", intArrayOf(150, 230, 420, 270)),
                OcrLineBlock("不要", intArrayOf(150, 310, 260, 350)),
                OcrLineBlock("退款", intArrayOf(150, 356, 260, 396)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 71, nowMs = 50_500L),
            guardDecision = engine.checkScreenshotAllowed(50_500L),
            contactSession = engine.getActiveVerifiedContact(50_500L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 50_500L,
        )
        assertEquals(LiveReceptionStatus.PAUSED, uncertainMgrStep.status)
        assertEquals("OCR_BUBBLE_BOUNDARY_UNCERTAIN", uncertainMgrStep.errorCode)
        assertEquals(0, liveEngine.getPendingCount())

        val provenTwoMgrCmds = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("王经理", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("绑定 AB12CD", intArrayOf(150, 230, 420, 270), bubbleId = "b1", hasBubbleContainerProof = true),
                OcrLineBlock("接管当前客户", intArrayOf(150, 278, 480, 318), bubbleId = "b2", hasBubbleContainerProof = true),
                OcrLineBlock("暂停自动回复", intArrayOf(150, 326, 480, 366), bubbleId = "b3", hasBubbleContainerProof = true),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 71, nowMs = 50_600L),
            guardDecision = engine.checkScreenshotAllowed(50_600L),
            contactSession = engine.getActiveVerifiedContact(50_600L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 50_600L,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, provenTwoMgrCmds.status)
        assertEquals(2, provenTwoMgrCmds.newlyQueuedCount)
        assertEquals(2, liveEngine.getPendingCount())
        val cmd1 = liveEngine.peekNextPending()!!
        assertEquals("接管当前客户", cmd1.contentText)
    }

    @Test
    fun groupChatUsesTitleBarAndStructureNotCustomerTextAcrossOcrAndA11y() {
        val engine = newGuardEngine()
        val meOcr = WeChatChatBackfillVerifier.verifyMeTabFromOcr(
            listOf(
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(240, 220, 690, 265)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            expectedWechatId = "wxid_cs_primary",
        )
        assertTrue(meOcr.ok)
        val ocrGuard = engine.verifyPrimaryFromLocalOcr(meOcr.observedWechatId, windowId = 72, nowMs = 60_000L)
        assertTrue(ocrGuard.allowed)

        val privateChatWithGroupWordBubblesOcr = listOf(
            OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("群聊里大家都在问这个怎么买", intArrayOf(150, 220, 680, 265)),
            OcrLineBlock("群聊", intArrayOf(150, 295, 280, 340)),
            OcrLineBlock("群公告发我看下", intArrayOf(150, 370, 460, 415)),
            OcrLineBlock("@所有人 那个活动还在吗", intArrayOf(150, 445, 580, 490)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val ocrAnchor = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(privateChatWithGroupWordBubblesOcr)
        assertTrue(ocrAnchor.reasonZh, ocrAnchor.isPrivateChat)
        assertFalse(ocrAnchor.isGroup)
        assertEquals(
            listOf("群聊里大家都在问这个怎么买", "群聊", "群公告发我看下", "@所有人 那个活动还在吗"),
            ocrAnchor.inboundTexts,
        )
        val ocrBackfill = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = privateChatWithGroupWordBubblesOcr,
            targetCustomerName = "林女士",
            guardDecision = ocrGuard,
            expectedWechatId = "wxid_cs_primary",
        )
        assertTrue(ocrBackfill.errorReasonZh, ocrBackfill.ok)
        assertEquals(4, ocrBackfill.inboundMessages.size)

        val privateChatWithGroupWordBubblesNodes = listOf(
            UiNodeSummary(1, "TextView", "", "林女士", "", intArrayOf(380, 55, 620, 110), emptyList()),
            UiNodeSummary(2, "TextView", "", "群聊里大家都在问这个怎么买", "", intArrayOf(150, 220, 680, 265), emptyList()),
            UiNodeSummary(3, "TextView", "", "群聊", "", intArrayOf(150, 295, 280, 340), emptyList()),
            UiNodeSummary(4, "TextView", "", "群公告发我看下", "", intArrayOf(150, 370, 460, 415), emptyList()),
            UiNodeSummary(5, "TextView", "", "@所有人 那个活动还在吗", "", intArrayOf(150, 445, 580, 490), emptyList()),
            UiNodeSummary(6, "EditText", "", "", "", intArrayOf(120, 880, 760, 960), listOf("editable"), hint = "输入消息"),
            UiNodeSummary(7, "Button", "", "发送", "", intArrayOf(800, 880, 960, 960), listOf("clickable")),
        )
        val a11yAnchor = WeChatInAppAccountDetector.detectPrivateChatState(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            nodes = privateChatWithGroupWordBubblesNodes,
        )
        assertTrue(a11yAnchor.reasonZh, a11yAnchor.isPrivateChat)
        assertFalse(a11yAnchor.isGroup)
        assertEquals(
            listOf("群聊里大家都在问这个怎么买", "群聊", "群公告发我看下", "@所有人 那个活动还在吗"),
            a11yAnchor.inboundTexts,
        )
        val a11yParsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromNodes(
            nodes = privateChatWithGroupWordBubblesNodes,
            requiredTargetName = "林女士",
        )
        assertTrue(a11yParsed.errorReasonZh, a11yParsed.ok)
        assertFalse(a11yParsed.isGroupDetected)

        val splitHeaderOcr = listOf(
            OcrLineBlock("VIP客户群", intArrayOf(300, 55, 540, 110)),
            OcrLineBlock("(6)", intArrayOf(545, 55, 630, 110)),
            OcrLineBlock("你好", intArrayOf(150, 230, 320, 280)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val splitHeaderAnchor = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(splitHeaderOcr)
        assertFalse(splitHeaderAnchor.isPrivateChat)
        assertTrue(splitHeaderAnchor.isGroup)
        assertEquals("GROUP_CHAT_FORBIDDEN", splitHeaderAnchor.errorCode)

        val centeredGroupBannerOcr = listOf(
            OcrLineBlock("项目沟通", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("张三邀请李四加入了群聊", intArrayOf(240, 175, 760, 215)),
            OcrLineBlock("欢迎进群", intArrayOf(150, 250, 420, 300)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val centeredBannerAnchor = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(centeredGroupBannerOcr)
        assertFalse(centeredBannerAnchor.isPrivateChat)
        assertTrue(centeredBannerAnchor.isGroup)
        assertEquals("GROUP_CHAT_FORBIDDEN", centeredBannerAnchor.errorCode)

        val centeredGroupBannerA11y = WeChatInAppAccountDetector.detectPrivateChatState(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            nodes = listOf(
                UiNodeSummary(1, "TextView", "", "项目沟通", "", intArrayOf(380, 55, 620, 110), emptyList()),
                UiNodeSummary(2, "TextView", "", "张三邀请李四加入了群聊", "", intArrayOf(240, 175, 760, 215), emptyList()),
                UiNodeSummary(3, "TextView", "", "欢迎进群", "", intArrayOf(150, 250, 420, 300), emptyList()),
                UiNodeSummary(4, "Button", "", "发送", "", intArrayOf(800, 880, 960, 960), listOf("clickable")),
            ),
        )
        assertFalse(centeredGroupBannerA11y.isPrivateChat)
        assertTrue(centeredGroupBannerA11y.isGroup)
        assertEquals("GROUP_CHAT_FORBIDDEN", centeredGroupBannerA11y.errorCode)

        val pinnedNoticeAndBadgeOcr = listOf(
            OcrLineBlock("项目沟通", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("群公告：明天上午十点开会", intArrayOf(80, 160, 920, 215)),
            OcrLineBlock("群主", intArrayOf(140, 240, 220, 275)),
            OcrLineBlock("张总", intArrayOf(230, 240, 340, 275)),
            OcrLineBlock("收到请回复", intArrayOf(150, 290, 420, 340)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val pinnedAnchor = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(pinnedNoticeAndBadgeOcr)
        assertFalse(pinnedAnchor.isPrivateChat)
        assertTrue(pinnedAnchor.isGroup)
        assertEquals("GROUP_CHAT_FORBIDDEN", pinnedAnchor.errorCode)

        val mentionPillNodes = listOf(
            UiNodeSummary(1, "TextView", "", "项目沟通", "", intArrayOf(380, 55, 620, 110), emptyList()),
            UiNodeSummary(2, "TextView", "", "[有人@我]", "", intArrayOf(760, 200, 960, 255), emptyList()),
            UiNodeSummary(3, "TextView", "", "收到", "", intArrayOf(150, 290, 320, 340), emptyList()),
            UiNodeSummary(4, "Button", "", "发送", "", intArrayOf(800, 880, 960, 960), listOf("clickable")),
        )
        val mentionPillA11y = WeChatInAppAccountDetector.detectPrivateChatState(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            nodes = mentionPillNodes,
        )
        assertFalse(mentionPillA11y.isPrivateChat)
        assertTrue(mentionPillA11y.isGroup)
        assertEquals("GROUP_CHAT_FORBIDDEN", mentionPillA11y.errorCode)
        val mentionPillParsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromNodes(mentionPillNodes)
        assertFalse(mentionPillParsed.ok)
        assertTrue(mentionPillParsed.isGroupDetected)
        assertEquals("GROUP_CHAT_FORBIDDEN", mentionPillParsed.errorCode)
    }

    @Test
    fun pausedOcrManagerReceptionResumesViaNewExplicitIncrementalCaptureAndBlocksAfterSwitchOrStop() {
        val engine = newGuardEngine()
        val liveEngine = WeChatLiveReceptionEngine()
        engine.startContactVerificationFlow(
            role = ContactVerificationRole.MANAGER,
            targetDisplayName = "王经理",
            pairingCode = "CD34EF",
            nowMs = 70_000L,
        )
        engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("客服主号", intArrayOf(240, 150, 520, 205)),
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(240, 220, 690, 265)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 70_100L),
        )
        val anchorRes = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("王经理", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("绑定 CD34EF", intArrayOf(150, 230, 420, 270), bubbleId = "b0", hasBubbleContainerProof = true),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 70_200L),
        )
        assertEquals("need_contact_profile", anchorRes.step)
        val profileRes = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("王经理", intArrayOf(280, 150, 520, 200)),
                OcrLineBlock("微信号：wxid_wang_mgr", intArrayOf(280, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 70_300L),
        )
        assertTrue(profileRes.ok)
        engine.confirmServerContactVerification(profileRes.session!!.verificationId, "cv_mgr_resume_1", "sub_primary_1", 2)

        val baseline = liveEngine.enableFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("王经理", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("绑定 CD34EF", intArrayOf(150, 230, 420, 270), bubbleId = "b1", hasBubbleContainerProof = true),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 70_400L),
            guardDecision = engine.checkScreenshotAllowed(70_400L),
            contactSession = engine.getActiveVerifiedContact(70_400L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 70_400L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, baseline.status)
        engine.markActiveContactChatEnteredFromOcr(70_400L)
        engine.setLiveReceptionContinuity(true)

        val lowConfPause = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("王经理", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("绑定 CD34EF", intArrayOf(150, 230, 420, 270), bubbleId = "b1", hasBubbleContainerProof = true),
                OcrLineBlock("暂停自动回复", intArrayOf(150, 300, 480, 345), confidence = 0.42f, bubbleId = "b2", hasBubbleContainerProof = true),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 70_500L),
            guardDecision = engine.checkScreenshotAllowed(70_500L),
            contactSession = engine.getActiveVerifiedContact(70_500L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 70_500L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, lowConfPause.status)
        assertEquals("OCR_LOW_CONFIDENCE", lowConfPause.errorCode)
        assertFalse(lowConfPause.contactSessionInvalidated)
        engine.setLiveReceptionContinuity(false)

        assertEquals(
            "live_increment",
            WeChatIsolationController.resolveOcrTapMode(
                guardEngine = engine,
                liveReceptionEngine = liveEngine,
                primaryVerified = true,
                nowMs = 70_600L,
            ),
        )

        val resumedAfterLowConf = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("王经理", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("绑定 CD34EF", intArrayOf(150, 230, 420, 270), bubbleId = "b1", hasBubbleContainerProof = true),
                OcrLineBlock("暂停自动回复", intArrayOf(150, 300, 480, 345), confidence = 0.96f, bubbleId = "b2", hasBubbleContainerProof = true),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 70_700L),
            guardDecision = engine.checkScreenshotAllowed(70_700L),
            contactSession = engine.getActiveVerifiedContact(70_700L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 70_700L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, resumedAfterLowConf.status)
        assertEquals(1, resumedAfterLowConf.newlyQueuedCount)
        val liveMsg = liveEngine.peekNextPending()!!
        assertEquals("暂停自动回复", liveMsg.contentText)
        assertEquals("explicit_one_time_user_consent", liveMsg.toWirePayload().getString("capture_consent_mode"))

        val boundaryPause = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("王经理", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("绑定 CD34EF", intArrayOf(150, 230, 420, 270)),
                OcrLineBlock("暂停自动回复", intArrayOf(150, 278, 480, 318)),
                OcrLineBlock("接管当前客户", intArrayOf(150, 324, 480, 364)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 70_800L),
            guardDecision = engine.checkScreenshotAllowed(70_800L),
            contactSession = engine.getActiveVerifiedContact(70_800L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 70_800L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, boundaryPause.status)
        assertEquals("OCR_BUBBLE_BOUNDARY_UNCERTAIN", boundaryPause.errorCode)
        assertFalse(boundaryPause.contactSessionInvalidated)

        assertEquals(
            "live_increment",
            WeChatIsolationController.resolveOcrTapMode(
                guardEngine = engine,
                liveReceptionEngine = liveEngine,
                primaryVerified = true,
                nowMs = 70_900L,
            ),
        )

        val switchedGuard = engine.verifyPrimaryFromLocalOcr("wxid_other_account", windowId = 88, nowMs = 71_000L)
        assertFalse(switchedGuard.allowed)
        assertEquals("IN_APP_ACCOUNT_SWITCHED", switchedGuard.errorCode)
        assertEquals(
            "me_tab",
            WeChatIsolationController.resolveOcrTapMode(
                guardEngine = engine,
                liveReceptionEngine = liveEngine,
                primaryVerified = false,
                nowMs = 71_050L,
            ),
        )
        assertFalse(
            liveEngine.canResumeOcrIncrement(
                guardDecision = engine.checkScreenshotAllowed(71_050L),
                contactSession = engine.getActiveVerifiedContact(71_050L),
            )
        )

        val restoredPrimary = engine.verifyPrimaryFromLocalOcr("wxid_cs_primary", windowId = 88, nowMs = 71_080L)
        assertTrue(restoredPrimary.allowed)
        liveEngine.resetSession("已手动停止接待当前会话")
        assertEquals(
            "chat",
            WeChatIsolationController.resolveOcrTapMode(
                guardEngine = engine,
                liveReceptionEngine = liveEngine,
                primaryVerified = true,
                nowMs = 71_100L,
            ),
        )
        assertFalse(
            liveEngine.canResumeOcrIncrement(
                guardDecision = engine.checkScreenshotAllowed(71_100L),
                contactSession = engine.getActiveVerifiedContact(71_100L),
            )
        )
    }

    @Test
    fun systemNoticeRequiresCenteredStructurePreservesBubblesCodesAndPausesConservativelyWhenUnclear() {
        val engine = newGuardEngine()
        val liveEngine = WeChatLiveReceptionEngine()

        val meOcr = WeChatChatBackfillVerifier.verifyMeTabFromOcr(
            listOf(
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(240, 220, 690, 265)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            expectedWechatId = "wxid_cs_primary",
        )
        assertTrue(meOcr.ok)
        val guardDecision = engine.verifyPrimaryFromLocalOcr(meOcr.observedWechatId, windowId = 91, nowMs = 80_000L)
        assertTrue(guardDecision.allowed)

        engine.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "林女士", nowMs = 80_050L)
        engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(240, 220, 690, 265)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 80_060L),
        )
        val chatAnchorStep = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("页面显示对方已收款，但是订单还没更新", intArrayOf(145, 220, 760, 265)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 80_100L),
        )
        assertEquals("need_contact_profile", chatAnchorStep.step)

        val profileStep = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(280, 150, 520, 200)),
                OcrLineBlock("微信号：wxid_lin_cust88", intArrayOf(280, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            explicitOneTimeUserConsent = true,
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 80_150L),
        )
        assertTrue(profileStep.ok)
        engine.confirmServerContactVerification(profileStep.session!!.verificationId, "cv_sys_1", "sub_primary_1", 2)
        val contactSession = engine.getActiveVerifiedContact(80_150L)!!

        val backfillWithBubblesAndCenteredNotices = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("你已添加了林女士，现在可以开始聊天了", intArrayOf(200, 170, 800, 205)),
                OcrLineBlock("页面显示对方已收款，", intArrayOf(145, 225, 520, 260), bubbleId = "b_pay", bubbleBoundsNorm = intArrayOf(135, 215, 540, 315), hasBubbleContainerProof = true),
                OcrLineBlock("但是订单还没更新", intArrayOf(145, 268, 460, 303), bubbleId = "b_pay", bubbleBoundsNorm = intArrayOf(135, 215, 540, 315), hasBubbleContainerProof = true),
                OcrLineBlock("\"林女士\" 拍了拍我", intArrayOf(320, 330, 680, 365)),
                OcrLineBlock("刚才是不是拍了拍我", intArrayOf(145, 390, 480, 430)),
                OcrLineBlock("对方已收款", intArrayOf(380, 455, 620, 490)),
                OcrLineBlock("验证码：884210，对方已收款请核实", intArrayOf(145, 515, 690, 555)),
                OcrLineBlock("3条新消息", intArrayOf(145, 580, 340, 620)),
                OcrLineBlock("页面显示对方已收款，我马上核实", intArrayOf(300, 645, 855, 685)),
                OcrLineBlock("你撤回了一条消息", intArrayOf(350, 710, 650, 745)),
                OcrLineBlock("—— 以下为新消息 ——", intArrayOf(330, 770, 670, 805)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            targetCustomerName = "林女士",
            guardDecision = guardDecision,
            expectedWechatId = "wxid_cs_primary",
            verifiedContact = contactSession,
        )
        assertTrue(backfillWithBubblesAndCenteredNotices.errorReasonZh, backfillWithBubblesAndCenteredNotices.ok)
        assertEquals(
            listOf(
                "页面显示对方已收款，但是订单还没更新",
                "刚才是不是拍了拍我",
                "验证码：884210，对方已收款请核实",
                "3条新消息",
            ),
            backfillWithBubblesAndCenteredNotices.inboundMessages.map { it.text },
        )
        assertEquals(1, backfillWithBubblesAndCenteredNotices.skippedSelfCount)
        assertEquals(5, backfillWithBubblesAndCenteredNotices.skippedSystemCount)
        assertEquals("wxid_lin_cust88", backfillWithBubblesAndCenteredNotices.verifiedStableContactId)
        val backfillWire = backfillWithBubblesAndCenteredNotices.toWirePayload(verifiedContact = contactSession)
        assertTrue(backfillWire.getBoolean("stable_contact_id_verified"))
        assertEquals("wxid_lin_cust88", backfillWire.getString("stable_contact_id"))

        val a11yNodes = listOf(
            UiNodeSummary(1, "TextView", "", "林女士", "", intArrayOf(380, 55, 620, 110), emptyList()),
            UiNodeSummary(2, "TextView", "", "以上是打招呼的内容", "", intArrayOf(330, 170, 670, 205), emptyList()),
            UiNodeSummary(3, "TextView", "", "页面显示对方已收款，但是订单还没更新", "", intArrayOf(145, 235, 760, 285), emptyList()),
            UiNodeSummary(4, "TextView", "", "\"林女士\"拍了拍我", "", intArrayOf(330, 315, 670, 350), emptyList()),
            UiNodeSummary(5, "TextView", "", "普通气泡里的拍了拍", "", intArrayOf(145, 380, 520, 425), emptyList()),
            UiNodeSummary(6, "TextView", "", "对方撤回了一条消息", "", intArrayOf(330, 455, 670, 490), emptyList()),
            UiNodeSummary(7, "TextView", "", "林女士开启了朋友验证，你还不是他（她）朋友", "", intArrayOf(180, 520, 820, 560), emptyList()),
            UiNodeSummary(8, "TextView", "", "绑定 AB12CD", "", intArrayOf(145, 590, 440, 635), emptyList()),
            UiNodeSummary(9, "TextView", "", "拍了拍收到", "", intArrayOf(420, 665, 855, 710), emptyList()),
            UiNodeSummary(10, "EditText", "", "", "", intArrayOf(120, 880, 760, 960), listOf("editable")),
            UiNodeSummary(11, "Button", "", "发送", "", intArrayOf(800, 880, 960, 960), listOf("clickable")),
        )
        val a11yExtract = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, activity = ".ui.LauncherUI", windowId = 91, nodeCount = a11yNodes.size, nodes = a11yNodes, nowMs = 80_200L),
            targetCustomerName = "林女士",
            guardDecision = guardDecision,
            expectedWechatId = "wxid_cs_primary",
            verifiedContact = contactSession,
        )
        assertTrue(a11yExtract.errorReasonZh, a11yExtract.ok)
        assertEquals(
            listOf("页面显示对方已收款，但是订单还没更新", "普通气泡里的拍了拍", "绑定 AB12CD"),
            a11yExtract.inboundMessages.map { it.text },
        )
        assertEquals(1, a11yExtract.skippedSelfCount)
        assertEquals(4, a11yExtract.skippedSystemCount)

        val pairingOcr = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(
            listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("绑定 AB12CD", intArrayOf(145, 230, 420, 270)),
                OcrLineBlock("对方已收款", intArrayOf(380, 300, 620, 335)),
                OcrLineBlock("页面显示对方已收款，但是订单还没更新", intArrayOf(145, 365, 760, 410)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            )
        )
        assertTrue(pairingOcr.isPrivateChat)
        assertEquals("AB12CD", pairingOcr.inboundPairingCode)

        val unclearWideTextExtract = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("页面显示对方已收款，但是订单还没更新", intArrayOf(150, 240, 850, 285)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            targetCustomerName = "林女士",
            guardDecision = guardDecision,
            expectedWechatId = "wxid_cs_primary",
            verifiedContact = contactSession,
        )
        assertFalse(unclearWideTextExtract.ok)
        assertEquals("CHAT_NOTICE_OR_BUBBLE_UNCERTAIN", unclearWideTextExtract.errorCode)

        val baselineLive = liveEngine.enableFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("请问订单发出没", intArrayOf(145, 220, 460, 260)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 80_300L),
            guardDecision = guardDecision,
            contactSession = contactSession,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 80_300L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, baselineLive.status)
        engine.markActiveContactChatEnteredFromOcr(80_300L)
        engine.setLiveReceptionContinuity(true)

        val ambiguousKeywordStep = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("请问订单发出没", intArrayOf(145, 220, 460, 260)),
                OcrLineBlock("对方已收款", intArrayOf(260, 300, 640, 345)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 80_400L),
            guardDecision = engine.checkScreenshotAllowed(80_400L),
            contactSession = engine.getActiveVerifiedContact(80_400L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 80_400L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, ambiguousKeywordStep.status)
        assertEquals("CHAT_NOTICE_OR_BUBBLE_UNCERTAIN", ambiguousKeywordStep.errorCode)
        assertFalse(ambiguousKeywordStep.contactSessionInvalidated)
        assertEquals(0, ambiguousKeywordStep.newlyQueuedCount)
        assertNull(liveEngine.peekNextPending())

        val lowConfInboundStep = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("请问订单发出没", intArrayOf(145, 220, 460, 260)),
                OcrLineBlock("验证码 667788", intArrayOf(145, 300, 440, 345), confidence = 0.42f),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 80_450L),
            guardDecision = engine.checkScreenshotAllowed(80_450L),
            contactSession = engine.getActiveVerifiedContact(80_450L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 80_450L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, lowConfInboundStep.status)
        assertEquals("OCR_LOW_CONFIDENCE", lowConfInboundStep.errorCode)
        assertFalse(lowConfInboundStep.contactSessionInvalidated)
        assertNull(liveEngine.peekNextPending())

        val clearResumedStep = liveEngine.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("请问订单发出没", intArrayOf(145, 220, 460, 260)),
                OcrLineBlock("对方已收款", intArrayOf(380, 285, 620, 320)),
                OcrLineBlock("页面显示对方已收款，但是订单还没更新", intArrayOf(145, 345, 760, 390)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 80_500L),
            guardDecision = engine.checkScreenshotAllowed(80_500L),
            contactSession = engine.getActiveVerifiedContact(80_500L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 80_500L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, clearResumedStep.status)
        assertEquals(1, clearResumedStep.newlyQueuedCount)
        assertEquals("页面显示对方已收款，但是订单还没更新", liveEngine.peekNextPending()!!.contentText)

        val bubbleProofCenteredNotice = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
            listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("对方已收款", intArrayOf(380, 260, 620, 300), bubbleId = "b_center", hasBubbleContainerProof = true),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            )
        )
        assertTrue(bubbleProofCenteredNotice.ok)
        assertTrue(bubbleProofCenteredNotice.hasUncertainNoticeOrBubble)
        assertTrue(bubbleProofCenteredNotice.items.none { it.isSystemNotice })
        assertEquals(listOf(WeChatChatBackfillVerifier.ChatBubbleSide.AMBIGUOUS), bubbleProofCenteredNotice.items.map { it.side })

        val a11yLiveEngine = WeChatLiveReceptionEngine()
        val a11yGuard = newGuardEngine()
        val a11yMeNodes = listOf(
            UiNodeSummary(1, "TextView", "", "客服", "", intArrayOf(220, 140, 520, 200), emptyList()),
            UiNodeSummary(2, "TextView", "", "微信号：wxid_cs_primary", "", intArrayOf(220, 220, 720, 270), emptyList()),
            UiNodeSummary(3, "TextView", "", "服务", "", intArrayOf(120, 420, 900, 500), listOf("clickable")),
            UiNodeSummary(4, "TextView", "", "设置", "", intArrayOf(120, 800, 900, 880), listOf("clickable")),
        )
        val a11yMeObs = WindowObservationInput(pkg = WECHAT_PACKAGE, activity = ".ui.LauncherUI", windowId = 92, nodeCount = a11yMeNodes.size, nodes = a11yMeNodes, nowMs = 81_000L)
        val a11yMeDecision = a11yGuard.onWindowObservation(a11yMeObs)
        assertTrue(a11yMeDecision.allowed)
        val a11ySess = VerifiedContactSession(
            verificationId = "v_a11y_sys",
            role = ContactVerificationRole.CUSTOMER,
            stableContactId = "wxid_lin_cust88",
            displayTitle = "林女士",
            primaryWechatId = "wxid_cs_primary",
            chatWindowTitle = "林女士",
            sourceProof = SOURCE_PROOF_A11Y_CONTACT_PROFILE,
            serverVerificationId = "cv_a11y_sys",
            verifiedAtMs = 81_050L,
            expiresAtMs = 810_000L,
        )
        val a11yBaselineNodes = listOf(
            UiNodeSummary(1, "TextView", "", "林女士", "", intArrayOf(380, 55, 620, 110), emptyList()),
            UiNodeSummary(2, "TextView", "", "在吗", "", intArrayOf(145, 220, 320, 270), emptyList()),
            UiNodeSummary(3, "EditText", "", "", "", intArrayOf(120, 880, 760, 960), listOf("editable")),
            UiNodeSummary(4, "Button", "", "发送", "", intArrayOf(800, 880, 960, 960), listOf("clickable")),
        )
        val a11yEnable = a11yLiveEngine.enable(
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, activity = ".ui.LauncherUI", windowId = 92, nodeCount = a11yBaselineNodes.size, nodes = a11yBaselineNodes, nowMs = 81_100L),
            guardDecision = a11yMeDecision,
            contactSession = a11ySess,
            wsOnline = true,
            screenUnlocked = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, a11yEnable.status)

        val a11yUnclearNodes = listOf(
            UiNodeSummary(1, "TextView", "", "林女士", "", intArrayOf(380, 55, 620, 110), emptyList()),
            UiNodeSummary(2, "TextView", "", "在吗", "", intArrayOf(145, 220, 320, 270), emptyList()),
            UiNodeSummary(3, "TextView", "", "拍了拍", "", intArrayOf(260, 300, 720, 350), emptyList()),
            UiNodeSummary(4, "EditText", "", "", "", intArrayOf(120, 880, 760, 960), listOf("editable")),
            UiNodeSummary(5, "Button", "", "发送", "", intArrayOf(800, 880, 960, 960), listOf("clickable")),
        )
        val a11yPaused = a11yLiveEngine.step(
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, activity = ".ui.LauncherUI", windowId = 92, nodeCount = a11yUnclearNodes.size, nodes = a11yUnclearNodes, nowMs = 81_200L),
            guardDecision = a11yMeDecision,
            contactSession = a11ySess,
            wsOnline = true,
            screenUnlocked = true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, a11yPaused.status)
        assertEquals("CHAT_NOTICE_OR_BUBBLE_UNCERTAIN", a11yPaused.errorCode)
        assertFalse(a11yPaused.contactSessionInvalidated)
        assertEquals(0, a11yPaused.newlyQueuedCount)
        assertNull(a11yLiveEngine.peekNextPending())

        val a11yClearNodes = listOf(
            UiNodeSummary(1, "TextView", "", "林女士", "", intArrayOf(380, 55, 620, 110), emptyList()),
            UiNodeSummary(2, "TextView", "", "在吗", "", intArrayOf(145, 220, 320, 270), emptyList()),
            UiNodeSummary(3, "TextView", "", "\"林女士\" 拍了拍我", "", intArrayOf(320, 290, 680, 330), emptyList()),
            UiNodeSummary(4, "TextView", "", "普通气泡内拍了拍", "", intArrayOf(145, 360, 480, 410), emptyList()),
            UiNodeSummary(5, "EditText", "", "", "", intArrayOf(120, 880, 760, 960), listOf("editable")),
            UiNodeSummary(6, "Button", "", "发送", "", intArrayOf(800, 880, 960, 960), listOf("clickable")),
        )
        val a11yResumed = a11yLiveEngine.step(
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, activity = ".ui.LauncherUI", windowId = 92, nodeCount = a11yClearNodes.size, nodes = a11yClearNodes, nowMs = 81_300L),
            guardDecision = a11yMeDecision,
            contactSession = a11ySess,
            wsOnline = true,
            screenUnlocked = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, a11yResumed.status)
        assertEquals(1, a11yResumed.newlyQueuedCount)
        assertEquals("普通气泡内拍了拍", a11yLiveEngine.peekNextPending()!!.contentText)
    }

    @Test
    fun recognizeWithDriverDefersDisposalUntilRecognitionAndPixelSamplingFinish() = runBlocking {
        val bitmapRecycled = AtomicBoolean(false)
        val bitmapRecycleCount = AtomicInteger(0)
        val recognizerClosed = AtomicBoolean(false)
        val recognizerCloseCount = AtomicInteger(0)
        val pixelReadAfterRecycle = AtomicBoolean(false)
        val pixelReads = AtomicInteger(0)
        val startedLatch = CountDownLatch(1)
        val onTerminalRef = AtomicReference<((Result<List<OcrLineBlock>>?, () -> Unit) -> Unit)?>(null)
        val isSubscribedRef = AtomicReference<(() -> Boolean)?>(null)

        val blocks = listOf(
            OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("你好", intArrayOf(150, 220, 320, 260)),
        )

        val resultDeferred = CompletableDeferred<List<OcrLineBlock>>()
        val job = launch(Dispatchers.Default) {
            val res = LocalScreenOcrCapture.recognizeWithDriver(
                widthPx = 1000,
                heightPx = 1000,
                pixelReader = { _, _ ->
                    pixelReads.incrementAndGet()
                    if (bitmapRecycled.get()) {
                        pixelReadAfterRecycle.set(true)
                        throw IllegalStateException("recycled")
                    }
                    0xFFFFFF
                },
                recycleBitmap = {
                    bitmapRecycled.set(true)
                    bitmapRecycleCount.incrementAndGet()
                },
                startRecognition = { isSubscribed, onTerminal ->
                    isSubscribedRef.set(isSubscribed)
                    onTerminalRef.set(onTerminal)
                    startedLatch.countDown()
                },
            )
            resultDeferred.complete(res)
        }

        assertTrue(startedLatch.await(2, TimeUnit.SECONDS))
        assertFalse(bitmapRecycled.get())
        assertFalse(recognizerClosed.get())
        assertTrue(isSubscribedRef.get()!!.invoke())

        onTerminalRef.get()!!.invoke(Result.success(blocks)) {
            recognizerClosed.set(true)
            recognizerCloseCount.incrementAndGet()
        }

        val res = resultDeferred.await()
        job.join()
        assertEquals(2, res.size)
        assertTrue(pixelReads.get() > 0)
        assertFalse(pixelReadAfterRecycle.get())
        assertTrue(bitmapRecycled.get())
        assertTrue(recognizerClosed.get())
        assertEquals(1, bitmapRecycleCount.get())
        assertEquals(1, recognizerCloseCount.get())
    }

    @Test
    fun recognizeWithDriverHandlesCancelWhileInFlightCancelDuringSamplingSyncThrowFailureAndPreCancel() = runBlocking {
        run {
            val bitmapRecycled = AtomicBoolean(false)
            val bitmapRecycleCount = AtomicInteger(0)
            val recognizerClosed = AtomicBoolean(false)
            val recognizerCloseCount = AtomicInteger(0)
            val pixelReads = AtomicInteger(0)
            val startedLatch = CountDownLatch(1)
            val subscribedAtCallback = AtomicBoolean(true)
            val onTerminalRef = AtomicReference<((Result<List<OcrLineBlock>>?, () -> Unit) -> Unit)?>(null)
            val isSubscribedRef = AtomicReference<(() -> Boolean)?>(null)
            var deliveredResult: List<OcrLineBlock>? = null
            var caughtCancel: Throwable? = null

            val job = launch(Dispatchers.Default) {
                try {
                    deliveredResult = LocalScreenOcrCapture.recognizeWithDriver(
                        widthPx = 1000,
                        heightPx = 1000,
                        pixelReader = { _, _ ->
                            pixelReads.incrementAndGet()
                            0xFFFFFF
                        },
                        recycleBitmap = {
                            bitmapRecycled.set(true)
                            bitmapRecycleCount.incrementAndGet()
                        },
                        startRecognition = { isSubscribed, onTerminal ->
                            isSubscribedRef.set(isSubscribed)
                            onTerminalRef.set(onTerminal)
                            startedLatch.countDown()
                        },
                    )
                } catch (t: Throwable) {
                    caughtCancel = t
                }
            }

            assertTrue(startedLatch.await(2, TimeUnit.SECONDS))
            job.cancel()
            job.join()

            assertTrue(caughtCancel is CancellationException)
            assertNull(deliveredResult)
            assertFalse(bitmapRecycled.get())
            assertFalse(recognizerClosed.get())
            assertFalse(isSubscribedRef.get()!!.invoke())

            subscribedAtCallback.set(isSubscribedRef.get()!!.invoke())
            onTerminalRef.get()!!.invoke(
                Result.success(listOf(OcrLineBlock("测试", intArrayOf(150, 220, 320, 260))))
            ) {
                recognizerClosed.set(true)
                recognizerCloseCount.incrementAndGet()
            }

            assertFalse(subscribedAtCallback.get())
            assertEquals(0, pixelReads.get())
            assertNull(deliveredResult)
            assertTrue(bitmapRecycled.get())
            assertTrue(recognizerClosed.get())
            assertEquals(1, bitmapRecycleCount.get())
            assertEquals(1, recognizerCloseCount.get())
        }

        run {
            val bitmapRecycled = AtomicBoolean(false)
            val recognizerClosed = AtomicBoolean(false)
            val pixelReadAfterRecycle = AtomicBoolean(false)
            val samplingEntered = CountDownLatch(1)
            val allowSamplingFinish = CountDownLatch(1)
            val callbackFinished = CountDownLatch(1)
            val onTerminalRef = AtomicReference<((Result<List<OcrLineBlock>>?, () -> Unit) -> Unit)?>(null)
            val startedLatch = CountDownLatch(1)
            var deliveredResult: List<OcrLineBlock>? = null
            var caughtCancel: Throwable? = null

            val job = launch(Dispatchers.Default) {
                try {
                    deliveredResult = LocalScreenOcrCapture.recognizeWithDriver(
                        widthPx = 1000,
                        heightPx = 1000,
                        pixelReader = { _, _ ->
                            samplingEntered.countDown()
                            assertTrue(allowSamplingFinish.await(2, TimeUnit.SECONDS))
                            if (bitmapRecycled.get()) {
                                pixelReadAfterRecycle.set(true)
                            }
                            0xFFFFFF
                        },
                        recycleBitmap = { bitmapRecycled.set(true) },
                        startRecognition = { _, onTerminal ->
                            onTerminalRef.set(onTerminal)
                            startedLatch.countDown()
                        },
                    )
                } catch (t: Throwable) {
                    caughtCancel = t
                }
            }

            assertTrue(startedLatch.await(2, TimeUnit.SECONDS))
            val callbackThread = Thread {
                onTerminalRef.get()!!.invoke(
                    Result.success(listOf(OcrLineBlock("测试", intArrayOf(150, 220, 320, 260))))
                ) {
                    recognizerClosed.set(true)
                }
                callbackFinished.countDown()
            }
            callbackThread.start()

            assertTrue(samplingEntered.await(2, TimeUnit.SECONDS))
            job.cancel()
            job.join()
            assertFalse(bitmapRecycled.get())
            assertFalse(recognizerClosed.get())

            allowSamplingFinish.countDown()
            assertTrue(callbackFinished.await(2, TimeUnit.SECONDS))
            assertFalse(pixelReadAfterRecycle.get())
            assertTrue(bitmapRecycled.get())
            assertTrue(recognizerClosed.get())
            assertTrue(caughtCancel is CancellationException)
            assertNull(deliveredResult)
        }

        run {
            val bitmapRecycled = AtomicBoolean(false)
            val recognitionStarted = AtomicBoolean(false)
            var caught: Throwable? = null
            val job = launch(Dispatchers.Unconfined) {
                coroutineContext[Job]!!.cancel()
                try {
                    LocalScreenOcrCapture.recognizeWithDriver(
                        widthPx = 1000,
                        heightPx = 1000,
                        pixelReader = { _, _ -> 0 },
                        recycleBitmap = { bitmapRecycled.set(true) },
                        startRecognition = { _, _ ->
                            recognitionStarted.set(true)
                        },
                    )
                } catch (t: Throwable) {
                    caught = t
                }
            }
            job.join()
            assertTrue(caught is CancellationException)
            assertTrue(bitmapRecycled.get())
            assertFalse(recognitionStarted.get())
        }

        run {
            val bitmapRecycled = AtomicBoolean(false)
            val bitmapRecycleCount = AtomicInteger(0)
            var caught: Throwable? = null
            try {
                LocalScreenOcrCapture.recognizeWithDriver(
                    widthPx = 1000,
                    heightPx = 1000,
                    pixelReader = { _, _ -> 0 },
                    recycleBitmap = {
                        bitmapRecycled.set(true)
                        bitmapRecycleCount.incrementAndGet()
                    },
                    startRecognition = { _, _ ->
                        throw IllegalStateException("SYNC_FAIL")
                    },
                )
            } catch (t: Throwable) {
                caught = t
            }
            assertTrue(caught is IllegalStateException)
            assertEquals("SYNC_FAIL", caught?.message)
            assertTrue(bitmapRecycled.get())
            assertEquals(1, bitmapRecycleCount.get())
        }

        run {
            val bitmapRecycled = AtomicBoolean(false)
            val recognizerClosed = AtomicBoolean(false)
            var caught: Throwable? = null
            try {
                LocalScreenOcrCapture.recognizeWithDriver(
                    widthPx = 1000,
                    heightPx = 1000,
                    pixelReader = { _, _ -> 0 },
                    recycleBitmap = { bitmapRecycled.set(true) },
                    startRecognition = { _, onTerminal ->
                        onTerminal(Result.failure(IllegalStateException("ASYNC_FAIL"))) {
                            recognizerClosed.set(true)
                        }
                    },
                )
            } catch (t: Throwable) {
                caught = t
            }
            assertTrue(caught is IllegalStateException)
            assertEquals("ASYNC_FAIL", caught?.message)
            assertTrue(bitmapRecycled.get())
            assertTrue(recognizerClosed.get())
        }

        run {
            val bitmapRecycled = AtomicBoolean(false)
            val recognizerClosed = AtomicBoolean(false)
            var caught: Throwable? = null
            try {
                LocalScreenOcrCapture.recognizeWithDriver(
                    widthPx = 1000,
                    heightPx = 1000,
                    pixelReader = { _, _ -> 0 },
                    recycleBitmap = { bitmapRecycled.set(true) },
                    startRecognition = { _, onTerminal ->
                        onTerminal(Result.failure(CancellationException("TASK_CANCELLED"))) {
                            recognizerClosed.set(true)
                        }
                    },
                )
            } catch (t: Throwable) {
                caught = t
            }
            assertTrue(caught is CancellationException)
            assertTrue(bitmapRecycled.get())
            assertTrue(recognizerClosed.get())
        }
    }

    @Test
    fun ocrConsentSuspensionPreservesSnapshotOnlyForTrustedProjectionDialogAndInvalidatesOnSecurityEvents() {
        val baseSettings = AgentSettings(
            wechatDualModeSameDevice = true,
            wechatCsCloneSlot = "primary",
            wechatCsBoundId = "wxid_cs_primary",
            wechatCsSubscriptionId = "sub_primary_1",
            wechatCsBindingVersion = 2,
        )

        fun setupActiveOcrSession(nowBase: Long) {
            WeChatIsolationController.clearManagedProfile(settings = baseSettings)
            WeChatIsolationController.disableLiveReception()
            WeChatIsolationController.cancelOcrConsentSuspension()
            WeChatIsolationController.engine.onForegroundOrWindowChanged("com.android.launcher", "", -1, nowBase - 10L)
            WeChatIsolationController.syncSettings(baseSettings)

            WeChatIsolationController.engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = "林女士",
                nowMs = nowBase,
            )
            WeChatIsolationController.onOcrContactVerificationStep(
                ocrBlocks = listOf(
                    OcrLineBlock("客服主号", intArrayOf(240, 150, 520, 205)),
                    OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(240, 220, 700, 265)),
                    OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
                ),
                windowInput = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = nowBase + 100L),
                explicitOneTimeUserConsent = true,
            )
            WeChatIsolationController.onOcrContactVerificationStep(
                ocrBlocks = listOf(
                    OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("请问有现货吗？", intArrayOf(150, 230, 560, 290)),
                ),
                windowInput = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = nowBase + 200L),
                explicitOneTimeUserConsent = true,
            )
            val profile = WeChatIsolationController.onOcrContactVerificationStep(
                ocrBlocks = listOf(
                    OcrLineBlock("林女士", intArrayOf(280, 150, 520, 200)),
                    OcrLineBlock("微信号：wxid_lin_cust88", intArrayOf(280, 220, 720, 270)),
                    OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
                ),
                windowInput = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = nowBase + 300L),
                explicitOneTimeUserConsent = true,
            )
            assertTrue(profile.ok)
            val ack = JSONObject()
                .put("ok", true)
                .put("accepted", true)
                .put("contact_verification_id", "ctv_srv_88")
                .put("subscription_id", "sub_primary_1")
                .put("binding_version", 2)
            assertTrue(WeChatIsolationController.confirmContactVerificationFromServer(profile.session!!.verificationId, ack, null).ok)

            val live = WeChatIsolationController.enableLiveReceptionFromOcr(
                ocrBlocks = listOf(
                    OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("请问有现货吗？", intArrayOf(150, 230, 560, 290)),
                    OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
                ),
                windowInput = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = nowBase + 400L),
                guardDecision = WeChatIsolationController.engine.checkScreenshotAllowed(nowBase + 400L),
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertEquals("${live.errorCode}: ${live.messageZh}", LiveReceptionStatus.ACTIVE, live.status)
        }

        try {
            setupActiveOcrSession(100_000L)
            val originalToken = WeChatIsolationController.liveEngine.currentSessionToken()
            assertTrue(originalToken > 0L)

            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 100_500L)
            val sysProjDecision = WeChatIsolationController.engine.onForegroundOrWindowChanged(
                pkg = "com.android.systemui",
                activity = "com.android.systemui.media.MediaProjectionPermissionActivity",
                windowId = 901,
                nowMs = 100_600L,
            )
            WeChatIsolationController.onWeChatWindowEvaluated(
                windowInput = WindowObservationInput(
                    pkg = "com.android.systemui",
                    activity = "com.android.systemui.media.MediaProjectionPermissionActivity",
                    windowId = 901,
                    nowMs = 100_600L,
                ),
                decision = sysProjDecision,
                wsOnline = true,
                screenUnlocked = true,
            )
            assertEquals(LiveReceptionStatus.PAUSED, WeChatIsolationController.liveEngine.getStatus())
            assertEquals("OCR_CONSENT_SUSPENDED", WeChatIsolationController.liveEngine.snapshotState().errorCode)
            assertEquals(originalToken, WeChatIsolationController.liveEngine.currentSessionToken())

            val settlingDecision = WeChatIsolationController.engine.onForegroundOrWindowChanged(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 88,
                nowMs = 100_800L,
            )
            WeChatIsolationController.onWeChatWindowEvaluated(
                windowInput = WindowObservationInput(pkg = WECHAT_PACKAGE, activity = ".ui.LauncherUI", windowId = 88, nowMs = 100_800L),
                decision = settlingDecision,
                wsOnline = true,
                screenUnlocked = true,
            )
            assertEquals("OCR_CONSENT_SUSPENDED", WeChatIsolationController.liveEngine.snapshotState().errorCode)
            assertEquals(originalToken, WeChatIsolationController.liveEngine.currentSessionToken())

            assertTrue(
                WeChatIsolationController.restoreOcrConsentIfMatching(
                    pkg = WECHAT_PACKAGE,
                    windowTitle = "微信",
                    windowId = 88,
                    nowMs = 101_000L,
                )
            )
            assertEquals(LiveReceptionStatus.ACTIVE, WeChatIsolationController.liveEngine.getStatus())
            assertEquals(originalToken, WeChatIsolationController.liveEngine.currentSessionToken())

            val stepOk = WeChatIsolationController.stepLiveReceptionFromOcr(
                ocrBlocks = listOf(
                    OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("请问有现货吗？", intArrayOf(150, 230, 560, 290)),
                    OcrLineBlock("今天能发出吗", intArrayOf(150, 320, 520, 380)),
                    OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
                ),
                windowInput = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 101_100L),
                guardDecision = WeChatIsolationController.engine.checkScreenshotAllowed(101_100L),
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(1, stepOk.newlyQueuedCount)
            assertEquals("今天能发出吗", WeChatIsolationController.liveEngine.peekNextPending()?.contentText)

            setupActiveOcrSession(110_000L)
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 110_500L)
            val chromeDec = WeChatIsolationController.engine.onForegroundOrWindowChanged(
                pkg = "com.android.chrome",
                activity = "com.google.android.apps.chrome.Main",
                windowId = 902,
                nowMs = 110_600L,
            )
            WeChatIsolationController.onWeChatWindowEvaluated(
                windowInput = WindowObservationInput(
                    pkg = "com.android.chrome",
                    activity = "com.google.android.apps.chrome.Main",
                    windowId = 902,
                    nowMs = 110_600L,
                ),
                decision = chromeDec,
                wsOnline = true,
                screenUnlocked = true,
            )
            assertEquals("LEFT_WECHAT", WeChatIsolationController.liveEngine.snapshotState().errorCode)
            assertEquals(0L, WeChatIsolationController.liveEngine.currentSessionToken())
            assertFalse(WeChatIsolationController.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 88, nowMs = 110_700L))

            setupActiveOcrSession(120_000L)
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 120_500L)
            val shadeDec = WeChatIsolationController.engine.onForegroundOrWindowChanged(
                pkg = "com.android.systemui",
                activity = "com.android.systemui.shade.NotificationShadeWindowView",
                windowId = 903,
                nowMs = 120_600L,
            )
            WeChatIsolationController.onWeChatWindowEvaluated(
                windowInput = WindowObservationInput(
                    pkg = "com.android.systemui",
                    activity = "com.android.systemui.shade.NotificationShadeWindowView",
                    windowId = 903,
                    nowMs = 120_600L,
                ),
                decision = shadeDec,
                wsOnline = true,
                screenUnlocked = true,
            )
            assertEquals("LEFT_WECHAT", WeChatIsolationController.liveEngine.snapshotState().errorCode)
            assertEquals(0L, WeChatIsolationController.liveEngine.currentSessionToken())
            assertFalse(WeChatIsolationController.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 88, nowMs = 120_700L))

            setupActiveOcrSession(130_000L)
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 130_500L)
            val projDec = WeChatIsolationController.engine.onForegroundOrWindowChanged(
                pkg = "com.android.systemui",
                activity = ".mediaprojection.permission.MediaProjectionPermissionActivity",
                windowId = 904,
                nowMs = 130_600L,
            )
            WeChatIsolationController.onWeChatWindowEvaluated(
                windowInput = WindowObservationInput(
                    pkg = "com.android.systemui",
                    activity = ".mediaprojection.permission.MediaProjectionPermissionActivity",
                    windowId = 904,
                    nowMs = 130_600L,
                ),
                decision = projDec,
                wsOnline = true,
                screenUnlocked = true,
            )
            assertEquals("OCR_CONSENT_SUSPENDED", WeChatIsolationController.liveEngine.snapshotState().errorCode)
            WeChatIsolationController.cancelOcrConsentSuspension()
            assertEquals("OCR_CONSENT_CANCELLED", WeChatIsolationController.liveEngine.snapshotState().errorCode)
            assertEquals(0L, WeChatIsolationController.liveEngine.currentSessionToken())
            assertFalse(WeChatIsolationController.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 88, nowMs = 130_700L))

            setupActiveOcrSession(140_000L)
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 140_500L)
            val projDec2 = WeChatIsolationController.engine.onForegroundOrWindowChanged(
                pkg = "com.android.systemui",
                activity = "android.app.AlertDialog",
                windowId = 905,
                nowMs = 140_600L,
                windowTitle = "要开始使用 TouchLink 录制或投射屏幕吗？",
            )
            WeChatIsolationController.onWeChatWindowEvaluated(
                windowInput = WindowObservationInput(
                    pkg = "com.android.systemui",
                    activity = "android.app.AlertDialog",
                    windowTitle = "要开始使用 TouchLink 录制或投射屏幕吗？",
                    windowId = 905,
                    nowMs = 140_600L,
                ),
                decision = projDec2,
                wsOnline = true,
                screenUnlocked = true,
            )
            assertEquals("OCR_CONSENT_SUSPENDED", WeChatIsolationController.liveEngine.snapshotState().errorCode)
            assertTrue(WeChatIsolationController.expireOcrConsentSuspensionIfNeeded(nowMs = 170_000L))
            assertEquals("OCR_CONSENT_TIMEOUT", WeChatIsolationController.liveEngine.snapshotState().errorCode)
            assertEquals(0L, WeChatIsolationController.liveEngine.currentSessionToken())
            assertFalse(WeChatIsolationController.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 88, nowMs = 170_100L))

            setupActiveOcrSession(180_000L)
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 180_500L)
            WeChatIsolationController.onScreenLockedOrOff()
            assertEquals("SCREEN_LOCKED", WeChatIsolationController.liveEngine.snapshotState().errorCode)
            assertEquals(0L, WeChatIsolationController.liveEngine.currentSessionToken())
            assertFalse(WeChatIsolationController.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 88, nowMs = 180_600L))

            setupActiveOcrSession(190_000L)
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 190_500L)
            assertFalse(WeChatIsolationController.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信(分身)", 88, nowMs = 190_600L))
            assertEquals(0L, WeChatIsolationController.liveEngine.currentSessionToken())

            setupActiveOcrSession(200_000L)
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 200_500L)
            WeChatIsolationController.syncSettings(baseSettings.copy(wechatCsBindingVersion = 3))
            assertEquals("WECHAT_CONFIG_CHANGED", WeChatIsolationController.liveEngine.snapshotState().errorCode)
            assertEquals(0L, WeChatIsolationController.liveEngine.currentSessionToken())
            assertFalse(WeChatIsolationController.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 88, nowMs = 200_600L))

            setupActiveOcrSession(210_000L)
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 210_500L)
            val projDec3 = WeChatIsolationController.engine.onForegroundOrWindowChanged(
                pkg = "com.android.systemui",
                activity = ".MediaProjectionPermissionActivity",
                windowId = 906,
                nowMs = 210_600L,
            )
            WeChatIsolationController.onWeChatWindowEvaluated(
                windowInput = WindowObservationInput(
                    pkg = "com.android.systemui",
                    activity = ".MediaProjectionPermissionActivity",
                    windowId = 906,
                    nowMs = 210_600L,
                ),
                decision = projDec3,
                wsOnline = true,
                screenUnlocked = true,
            )
            assertTrue(WeChatIsolationController.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 88, nowMs = 210_700L))
            val switchedContact = WeChatIsolationController.stepLiveReceptionFromOcr(
                ocrBlocks = listOf(
                    OcrLineBlock("张先生", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("你好", intArrayOf(150, 230, 320, 290)),
                    OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
                ),
                windowInput = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 210_800L),
                guardDecision = WeChatIsolationController.engine.checkScreenshotAllowed(210_800L),
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertTrue(switchedContact.contactSessionInvalidated)
            assertEquals("CHAT_CONTACT_CHANGED", switchedContact.errorCode)
        } finally {
            WeChatIsolationController.disableLiveReception()
            WeChatIsolationController.cancelOcrConsentSuspension()
            WeChatIsolationController.clearManagedProfile()
        }
    }

    @Test
    fun ocrConsentRestorePreservesInFlightDeliveriesAndHandlesPauseCancelTimeoutInvalidationAndSwitch() {
        val live = WeChatLiveReceptionEngine()
        val guardDecision = GuardDecision(
            allowed = true,
            source = WeChatWindowSource.PRIMARY_VERIFIED,
            activeCloneSlot = WeChatSlot.PRIMARY.wire,
            observedWechatId = "wxid_cs_primary",
            inAppAccountVerified = true,
        )
        val okAck = JSONObject().put("ok", true).put("accepted", true)
        val invalidAck = JSONObject().put("ok", false).put("accepted", false).put("error_code", "CONTACT_VERIFICATION_INVALID")
        val consentInput = WindowObservationInput(
            pkg = "com.android.systemui",
            activity = ".MediaProjectionPermissionActivity",
            windowTitle = "开始录制或投屏？",
            windowId = 909,
            nowMs = 300_350L,
        )
        val consentGuard = GuardDecision(allowed = false, source = WeChatWindowSource.NON_WECHAT)

        fun sessionFor(id: String, title: String) = VerifiedContactSession(
            verificationId = "v_$id",
            role = ContactVerificationRole.CUSTOMER,
            stableContactId = "wxid_$id",
            displayTitle = title,
            primaryWechatId = "wxid_cs_primary",
            chatWindowTitle = title,
            sourceProof = SOURCE_PROOF_OCR_CONTACT_PROFILE,
            serverVerificationId = "ctv_$id",
            subscriptionId = "sub_primary_1",
            bindingVersion = 2,
            verifiedAtMs = 300_000L,
            expiresAtMs = 900_000L,
        )

        fun chatBlocks(title: String, vararg messages: Pair<String, Float>): List<OcrLineBlock> =
            buildList {
                add(OcrLineBlock(title, intArrayOf(380, 55, 620, 110)))
                add(OcrLineBlock("初始基线", intArrayOf(150, 220, 420, 270)))
                messages.forEachIndexed { idx, (text, conf) ->
                    val top = 300 + idx * 80
                    add(OcrLineBlock(text, intArrayOf(150, top, 520, top + 50), confidence = conf))
                }
                add(OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)))
            }

        val sessA = sessionFor("cust_a", "林女士")
        val obs88 = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 300_100L)
        val t1 = live.enableFromOcr(
            ocrBlocks = chatBlocks("林女士"),
            input = obs88,
            guardDecision = guardDecision,
            contactSession = sessA,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 300_100L,
            explicitOneTimeUserConsent = true,
        ).sessionToken
        assertTrue(t1 > 0L)

        val twoMsgBlocks = chatBlocks("林女士", "第一条" to 0.99f, "第二条" to 0.99f)
        val queued = live.stepFromOcr(
            ocrBlocks = twoMsgBlocks,
            input = obs88.copy(nowMs = 300_200L),
            guardDecision = guardDecision,
            contactSession = sessA,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 300_200L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(2, queued.newlyQueuedCount)
        val pendingPair = live.peekAllPending()
        val m1 = pendingPair[0]
        val m2 = pendingPair[1]

        live.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 300_300L)
        val suspended = live.step(
            input = consentInput,
            guardDecision = consentGuard,
            contactSession = sessA,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 300_350L,
        )
        assertEquals(LiveReceptionStatus.PAUSED, suspended.status)
        assertEquals("OCR_CONSENT_SUSPENDED", suspended.errorCode)

        assertTrue(live.onLivePushOutcome(m1.dedupeKey, okAck, null, expectedSessionToken = t1).accepted)
        assertEquals(1, live.getPendingCount())
        assertEquals(1, live.getDeliveredCount())

        assertTrue(
            live.restoreOcrConsentIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = 88,
                nowMs = 300_500L,
                expectedPrimaryWechatId = "wxid_cs_primary",
                expectedStableContactId = sessA.stableContactId,
                expectedServerVerificationId = sessA.serverVerificationId,
                expectedSubscriptionId = "sub_primary_1",
                expectedBindingVersion = 2,
                enforceSubscriptionMatch = true,
            )
        )
        assertEquals(LiveReceptionStatus.ACTIVE, live.getStatus())
        assertEquals(1, live.getPendingCount())
        assertEquals(1, live.getDeliveredCount())
        assertEquals(m2.dedupeKey, live.peekNextPending()?.dedupeKey)
        assertTrue(live.getStatusMessageZh().contains("1 条"))

        assertTrue(live.onLivePushOutcome(m1.dedupeKey, okAck, null, expectedSessionToken = t1).accepted)
        assertEquals(1, live.getDeliveredCount())
        val rescanSame = live.stepFromOcr(
            ocrBlocks = twoMsgBlocks,
            input = obs88.copy(nowMs = 300_600L),
            guardDecision = guardDecision,
            contactSession = sessA,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 300_600L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(0, rescanSame.newlyQueuedCount)
        assertEquals(1, live.getPendingCount())
        assertEquals(1, live.getDeliveredCount())

        assertTrue(live.onLivePushOutcome(m2.dedupeKey, okAck, null, expectedSessionToken = t1).accepted)
        assertEquals(0, live.getPendingCount())
        assertEquals(2, live.getDeliveredCount())

        val m3Step = live.stepFromOcr(
            ocrBlocks = chatBlocks("林女士", "第一条" to 0.99f, "第二条" to 0.99f, "第三条" to 0.99f),
            input = obs88.copy(nowMs = 300_700L),
            guardDecision = guardDecision,
            contactSession = sessA,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 300_700L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(1, m3Step.newlyQueuedCount)
        val m3 = live.peekNextPending()!!
        val lowConfPause = live.stepFromOcr(
            ocrBlocks = chatBlocks("林女士", "第一条" to 0.99f, "第二条" to 0.99f, "第三条" to 0.99f, "模糊" to 0.4f),
            input = obs88.copy(nowMs = 300_800L),
            guardDecision = guardDecision,
            contactSession = sessA,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 300_800L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals("OCR_LOW_CONFIDENCE", lowConfPause.errorCode)
        live.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 300_850L)
        assertTrue(live.onLivePushOutcome(m3.dedupeKey, okAck, null, expectedSessionToken = t1).accepted)
        assertTrue(live.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 88, nowMs = 300_900L))
        assertEquals(LiveReceptionStatus.PAUSED, live.getStatus())
        assertEquals("OCR_LOW_CONFIDENCE", live.snapshotState().errorCode)
        assertEquals(0, live.getPendingCount())
        assertEquals(3, live.getDeliveredCount())

        val m4Step = live.stepFromOcr(
            ocrBlocks = chatBlocks("林女士", "第一条" to 0.99f, "第二条" to 0.99f, "第三条" to 0.99f, "第四条" to 0.99f),
            input = obs88.copy(nowMs = 301_000L),
            guardDecision = guardDecision,
            contactSession = sessA,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 301_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(1, m4Step.newlyQueuedCount)
        val m4 = live.peekNextPending()!!
        live.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 301_100L)
        assertTrue(live.onLivePushOutcome(m4.dedupeKey, okAck, null, expectedSessionToken = t1).accepted)
        assertTrue(live.expireOcrConsentSuspensionIfNeeded(nowMs = 330_000L))
        assertEquals("OCR_CONSENT_TIMEOUT", live.snapshotState().errorCode)
        assertEquals(0L, live.currentSessionToken())
        assertEquals(4, live.getDeliveredCount())
        assertTrue(live.onLivePushOutcome(m4.dedupeKey, okAck, null, expectedSessionToken = t1).staleSessionIgnored)
        assertFalse(live.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 88, nowMs = 330_100L))

        val t2 = live.enableFromOcr(
            ocrBlocks = chatBlocks("林女士"),
            input = obs88.copy(nowMs = 340_000L),
            guardDecision = guardDecision,
            contactSession = sessA,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 340_000L,
            explicitOneTimeUserConsent = true,
        ).sessionToken
        assertTrue(t2 > t1)
        val m5 = live.stepFromOcr(
            ocrBlocks = chatBlocks("林女士", "取消前消息" to 0.99f),
            input = obs88.copy(nowMs = 340_100L),
            guardDecision = guardDecision,
            contactSession = sessA,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 340_100L,
            explicitOneTimeUserConsent = true,
        ).let {
            assertEquals(1, it.newlyQueuedCount)
            live.peekNextPending()!!
        }
        live.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 340_200L)
        assertTrue(live.cancelOcrConsentSuspension())
        assertEquals("OCR_CONSENT_CANCELLED", live.snapshotState().errorCode)
        assertTrue(live.onLivePushOutcome(m5.dedupeKey, okAck, null, expectedSessionToken = t2).staleSessionIgnored)
        assertEquals(0, live.getDeliveredCount())

        val t3 = live.enableFromOcr(
            ocrBlocks = chatBlocks("林女士"),
            input = obs88.copy(nowMs = 350_000L),
            guardDecision = guardDecision,
            contactSession = sessA,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 350_000L,
            explicitOneTimeUserConsent = true,
        ).sessionToken
        val m6 = live.stepFromOcr(
            ocrBlocks = chatBlocks("林女士", "失效前消息" to 0.99f),
            input = obs88.copy(nowMs = 350_100L),
            guardDecision = guardDecision,
            contactSession = sessA,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 350_100L,
            explicitOneTimeUserConsent = true,
        ).let {
            assertEquals(1, it.newlyQueuedCount)
            live.peekNextPending()!!
        }
        live.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 350_200L)
        live.step(consentInput.copy(nowMs = 350_250L), consentGuard, sessA, wsOnline = true, screenUnlocked = true, nowMs = 350_250L)
        val invalidated = live.onLivePushOutcome(m6.dedupeKey, invalidAck, null, expectedSessionToken = t3)
        assertTrue(invalidated.shouldInvalidateContactSession)
        assertEquals(0L, live.currentSessionToken())
        assertFalse(live.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 88, nowMs = 350_300L))
        assertEquals("CONTACT_VERIFICATION_INVALID", live.snapshotState().errorCode)

        val sessB = sessionFor("cust_b", "王先生")
        val t4 = live.enableFromOcr(
            ocrBlocks = chatBlocks("王先生"),
            input = obs88.copy(nowMs = 360_000L),
            guardDecision = guardDecision,
            contactSession = sessB,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 360_000L,
            explicitOneTimeUserConsent = true,
        ).sessionToken
        assertTrue(t4 > t3)
        assertTrue(live.onLivePushOutcome(m6.dedupeKey, okAck, null, expectedSessionToken = t3).staleSessionIgnored)
        assertEquals(t4, live.currentSessionToken())
        assertEquals(0, live.getDeliveredCount())
        live.stepFromOcr(
            ocrBlocks = chatBlocks("王先生", "新会话消息" to 0.99f),
            input = obs88.copy(nowMs = 360_100L),
            guardDecision = guardDecision,
            contactSession = sessB,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 360_100L,
            explicitOneTimeUserConsent = true,
        )
        val m7 = live.peekNextPending()!!
        assertTrue(live.onLivePushOutcome(m7.dedupeKey, okAck, null, expectedSessionToken = t4).accepted)
        assertEquals(1, live.getDeliveredCount())
        assertEquals(0, live.getPendingCount())
    }

    @Test
    fun invalidAndLowOcrConfidenceNeverVerifyIdentityPersistBackfillOrTriggerReception() {
        val badScores = listOf(
            -0.1f,
            0.0f,
            0.01f,
            0.43f,
            0.699f,
            1.2f,
            Float.NaN,
            Float.POSITIVE_INFINITY,
            Float.NEGATIVE_INFINITY,
        )

        fun buildMeBlocks(wxidScore: Float, decorScore: Float = 0.2f, expectedId: String = "wxid_cs_primary") = listOf(
            OcrLineBlock("客服主号", intArrayOf(220, 140, 620, 200), 0.96f),
            OcrLineBlock("微信号：$expectedId", intArrayOf(220, 220, 760, 275), wxidScore),
            OcrLineBlock("服务", intArrayOf(120, 420, 900, 500), 0.96f),
            OcrLineBlock("设置", intArrayOf(120, 800, 900, 880), 0.96f),
            OcrLineBlock("临时标签", intArrayOf(120, 670, 550, 710), decorScore),
        )

        fun buildChatBlocks(titleScore: Float, bodyScore: Float) = listOf(
            OcrLineBlock("返回", intArrayOf(20, 50, 95, 125), 0.95f),
            OcrLineBlock("李女士", intArrayOf(180, 55, 620, 125), titleScore),
            OcrLineBlock("聊天信息", intArrayOf(890, 50, 975, 125), 0.95f),
            OcrLineBlock(
                "Blue XL 482 / 订单#1",
                intArrayOf(145, 280, 560, 340),
                bodyScore,
                bubbleId = "bubble_1",
                bubbleBoundsNorm = intArrayOf(130, 260, 580, 355),
                hasBubbleContainerProof = true,
            ),
            OcrLineBlock("发送", intArrayOf(800, 880, 960, 960), 0.95f),
        )

        fun buildProfileBlocks(wxidScore: Float, titleScore: Float = 0.96f) = listOf(
            OcrLineBlock("李女士", intArrayOf(240, 150, 640, 215), titleScore),
            OcrLineBlock("微信号：wxid_cust_88", intArrayOf(240, 235, 760, 285), wxidScore),
            OcrLineBlock("设置备注和标签", intArrayOf(120, 420, 900, 500), 0.96f),
            OcrLineBlock("发消息", intArrayOf(200, 720, 880, 810), 0.96f),
        )

        for (bad in badScores) {
            val e = newGuardEngine()
            e.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "李女士", nowMs = 10_000L)
            val obs = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 77,
                nodeCount = 0,
                nodes = emptyList(),
                nowMs = 11_000L,
                osWindowUserMatchPrimary = true,
            )
            val meFail = e.stepContactVerificationFromOcr(buildMeBlocks(bad), obs, true)
            assertFalse("bad=$bad should fail me tab", meFail.ok)
            assertEquals("need_primary_me_tab", meFail.step)
            assertFalse(e.isOcrPrimaryVerified())
            assertNull(e.getActiveVerifiedContact(11_100L))
            assertTrue(meFail.reasonZh.contains("重试") || meFail.reasonZh.contains("我"))

            val splitMeFail = WeChatChatBackfillVerifier.verifyMeTabFromOcr(
                listOf(
                    OcrLineBlock("微信号", intArrayOf(220, 220, 360, 275), 0.95f),
                    OcrLineBlock("wxid_cs_primary", intArrayOf(380, 220, 760, 275), bad),
                    OcrLineBlock("设置", intArrayOf(120, 800, 900, 880), 0.95f),
                ),
                "wxid_cs_primary",
            )
            assertFalse("split bad=$bad should fail me tab", splitMeFail.ok)
            assertEquals("OCR_LOW_CONFIDENCE", splitMeFail.errorCode)

            assertTrue(e.stepContactVerificationFromOcr(buildMeBlocks(0.96f), obs, true).step == "need_private_chat")
            val chatFail = e.stepContactVerificationFromOcr(buildChatBlocks(bad, 0.95f), obs.copy(nowMs = 12_000L), true)
            assertFalse("bad=$bad should fail chat title", chatFail.ok)
            assertEquals("OCR_LOW_CONFIDENCE", chatFail.errorCode)
            assertEquals("need_private_chat", chatFail.step)
            assertNull(e.getActiveVerifiedContact(12_100L))

            assertTrue(e.stepContactVerificationFromOcr(buildChatBlocks(0.96f, 0.95f), obs.copy(nowMs = 13_000L), true).step == "need_contact_profile")
            val profFail = e.stepContactVerificationFromOcr(buildProfileBlocks(bad), obs.copy(nowMs = 14_000L), true)
            assertFalse("bad=$bad should fail contact profile", profFail.ok)
            assertNull(profFail.eventPayload)
            assertEquals("OCR_LOW_CONFIDENCE", profFail.errorCode)
            assertNull(e.getActiveVerifiedContact(14_100L))

            val okProf = e.stepContactVerificationFromOcr(buildProfileBlocks(0.96f), obs.copy(nowMs = 15_000L), true)
            assertNotNull(okProf.eventPayload)
            val contact = e.getActiveVerifiedContact(15_000L)!!

            val extractFail = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                ocrBlocks = buildChatBlocks(0.96f, bad),
                targetCustomerName = "李女士",
                guardDecision = e.checkScreenshotAllowed(15_100L),
                expectedWechatId = "wxid_cs_primary",
                verifiedContact = contact,
            )
            assertFalse("bad=$bad should reject backfill body", extractFail.ok)
            assertEquals("OCR_LOW_CONFIDENCE", extractFail.errorCode)
            assertTrue(extractFail.inboundMessages.isEmpty())

            val mergedFail = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                ocrBlocks = listOf(
                    OcrLineBlock("李女士", intArrayOf(180, 55, 620, 125), 0.96f),
                    OcrLineBlock(
                        "第一行清晰",
                        intArrayOf(145, 220, 500, 260),
                        0.95f,
                        bubbleId = "b_mix",
                        bubbleBoundsNorm = intArrayOf(130, 210, 560, 320),
                        hasBubbleContainerProof = true,
                    ),
                    OcrLineBlock(
                        "第二行坏分",
                        intArrayOf(145, 268, 500, 308),
                        bad,
                        bubbleId = "b_mix",
                        bubbleBoundsNorm = intArrayOf(130, 210, 560, 320),
                        hasBubbleContainerProof = true,
                    ),
                ),
                targetCustomerName = "李女士",
                guardDecision = e.checkScreenshotAllowed(15_100L),
                expectedWechatId = "wxid_cs_primary",
                verifiedContact = contact,
            )
            assertFalse("merged bad=$bad should not mask invalid score", mergedFail.ok)
            assertEquals("OCR_LOW_CONFIDENCE", mergedFail.errorCode)

            val live = WeChatLiveReceptionEngine()
            e.confirmServerContactVerification(okProf.session!!.verificationId, "sv_ocr_q1", "sub_primary_1", 2)
            val confirmedContact = e.getActiveVerifiedContact(15_100L)!!
            val liveEnableFail = live.enableFromOcr(
                ocrBlocks = buildChatBlocks(0.96f, bad),
                input = obs.copy(nowMs = 15_200L),
                guardDecision = e.checkScreenshotAllowed(15_200L),
                contactSession = confirmedContact,
                wsOnline = true,
                screenUnlocked = true,
                nowMs = 15_200L,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.IDLE, liveEnableFail.status)
            assertEquals(0L, liveEnableFail.sessionToken)
            assertEquals("OCR_LOW_CONFIDENCE", liveEnableFail.errorCode)

            val liveEnabled = live.enableFromOcr(
                ocrBlocks = buildChatBlocks(0.96f, 0.95f),
                input = obs.copy(nowMs = 15_300L),
                guardDecision = e.checkScreenshotAllowed(15_300L),
                contactSession = confirmedContact,
                wsOnline = true,
                screenUnlocked = true,
                nowMs = 15_300L,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, liveEnabled.status)
            e.markActiveContactChatEnteredFromOcr(15_300L)
            e.setLiveReceptionContinuity(true)

            val liveStepFail = live.stepFromOcr(
                ocrBlocks = listOf(
                    OcrLineBlock("李女士", intArrayOf(180, 55, 620, 125), 0.96f),
                    OcrLineBlock(
                        "Blue XL 482 / 订单#1",
                        intArrayOf(145, 220, 560, 260),
                        0.95f,
                        bubbleId = "bubble_1",
                        bubbleBoundsNorm = intArrayOf(130, 210, 580, 270),
                        hasBubbleContainerProof = true,
                    ),
                    OcrLineBlock(
                        "新增坏分消息",
                        intArrayOf(145, 300, 480, 345),
                        bad,
                        bubbleId = "bubble_2",
                        bubbleBoundsNorm = intArrayOf(130, 290, 500, 355),
                        hasBubbleContainerProof = true,
                    ),
                    OcrLineBlock("发送", intArrayOf(800, 880, 960, 960), 0.95f),
                ),
                input = obs.copy(nowMs = 15_400L),
                guardDecision = e.checkScreenshotAllowed(15_400L),
                contactSession = e.getActiveVerifiedContact(15_400L),
                wsOnline = true,
                screenUnlocked = true,
                nowMs = 15_400L,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.PAUSED, liveStepFail.status)
            assertEquals("OCR_LOW_CONFIDENCE", liveStepFail.errorCode)
            assertEquals(0, liveStepFail.newlyQueuedCount)
            assertNull(live.peekNextPending())
        }

        val impEngine = newGuardEngine()
        impEngine.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "李女士", nowMs = 20_000L)
        val switchedMe = WeChatChatBackfillVerifier.verifyMeTabFromOcr(
            buildMeBlocks(wxidScore = 0.96f, expectedId = "wxid_impersonator"),
            "wxid_cs_primary",
        )
        assertFalse(switchedMe.ok)
        assertEquals("IN_APP_ACCOUNT_SWITCHED", switchedMe.errorCode)

        val cloneBlocked = impEngine.stepContactVerificationFromOcr(
            buildMeBlocks(wxidScore = 0.96f),
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 99,
                nodeCount = 0,
                nodes = emptyList(),
                nowMs = 20_100L,
                osWindowUserMatchPrimary = false,
            ),
            explicitOneTimeUserConsent = true,
        )
        assertFalse(cloneBlocked.ok)
        assertEquals("CLONE_WINDOW_FORBIDDEN", cloneBlocked.errorCode)

        val decorOkEngine = newGuardEngine()
        decorOkEngine.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "李女士", nowMs = 30_000L)
        val obsOk = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            windowId = 78,
            nodeCount = 0,
            nodes = emptyList(),
            nowMs = 31_000L,
            osWindowUserMatchPrimary = true,
        )
        assertEquals("need_private_chat", decorOkEngine.stepContactVerificationFromOcr(buildMeBlocks(0.70f, decorScore = 0.2f), obsOk, true).step)
        assertEquals("need_contact_profile", decorOkEngine.stepContactVerificationFromOcr(buildChatBlocks(0.70f, 0.70f), obsOk.copy(nowMs = 32_000L), true).step)
        val finalOk = decorOkEngine.stepContactVerificationFromOcr(buildProfileBlocks(0.70f), obsOk.copy(nowMs = 33_000L), true)
        assertNotNull(finalOk.eventPayload)
        val extractOk = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = buildChatBlocks(0.70f, 0.70f),
            targetCustomerName = "李女士",
            guardDecision = decorOkEngine.checkScreenshotAllowed(33_100L),
            expectedWechatId = "wxid_cs_primary",
            verifiedContact = decorOkEngine.getActiveVerifiedContact(33_100L),
        )
        assertTrue(extractOk.ok)
        assertEquals(listOf("Blue XL 482 / 订单#1"), extractOk.inboundMessages.map { it.text })
    }

    @Test
    fun secondPassVerificationCorroboratesLowPositiveScoresAcrossThemesAndRejectsConflicts() {
        val themes = listOf(
            0xEDEDED to 0xFFFFFF,
            0x111111 to 0x2C2C2C,
        )
        for ((idx, theme) in themes.withIndex()) {
            val (canvasRgb, bubbleRgb) = theme
            val e = WeChatGuardEngine(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    csSlot = "primary",
                    managerSlot = "clone",
                    boundAccountName = "离线测试",
                    boundWechatId = "qa782539",
                    subscriptionId = "sub_pilot_$idx",
                    bindingVersion = 2,
                )
            )
            e.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "离线测试", nowMs = 10_000L)
            val obs = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 80 + idx,
                nodeCount = 0,
                nodes = emptyList(),
                nowMs = 11_000L,
                osWindowUserMatchPrimary = true,
            )

            val meCorroborated = listOf(
                OcrLineBlock("离线测试", intArrayOf(220, 140, 620, 200), 0.57f, secondaryText = "离线测试", secondaryConfidence = 0.999f),
                OcrLineBlock("微信号:qa782539", intArrayOf(220, 220, 760, 275), 0.62f, secondaryText = "微信号：qa782539", secondaryConfidence = 0.998f),
                OcrLineBlock("服务", intArrayOf(120, 420, 900, 500), 0.51f, secondaryText = "服务", secondaryConfidence = 0.999f),
                OcrLineBlock("设置", intArrayOf(120, 800, 900, 880), 0.55f, secondaryText = "设置", secondaryConfidence = 0.999f),
            )
            assertEquals("need_private_chat", e.stepContactVerificationFromOcr(meCorroborated, obs, true).step)

            val chatSegmented = LocalScreenOcrCapture.assignBubbleContainersFromSampler(
                blocks = listOf(
                    OcrLineBlock("返回", intArrayOf(20, 50, 95, 125), 0.95f),
                    OcrLineBlock("离线测试", intArrayOf(180, 55, 620, 125), 0.55f, secondaryText = "离线测试", secondaryConfidence = 0.999f),
                    OcrLineBlock("聊天信息", intArrayOf(890, 50, 975, 125), 0.95f),
                    OcrLineBlock(
                        "请问 有现货吗 2件",
                        intArrayOf(150, 240, 620, 295),
                        0.58f,
                        secondaryText = "请问 有现货吗 2件",
                        secondaryConfidence = 0.9998f,
                    ),
                    OcrLineBlock("发送", intArrayOf(800, 880, 960, 960), 0.95f),
                ),
                widthPx = 1000,
                heightPx = 1000,
                pixelReader = { px, py -> if (px in 135..640 && py in 225..310) bubbleRgb else canvasRgb },
            )
            assertEquals("need_contact_profile", e.stepContactVerificationFromOcr(chatSegmented, obs.copy(nowMs = 12_000L), true).step)

            val profileCorroborated = listOf(
                OcrLineBlock("离线测试", intArrayOf(240, 150, 640, 215), 0.61f, secondaryText = "离线测试", secondaryConfidence = 0.999f),
                OcrLineBlock("微信号:qa813567", intArrayOf(240, 235, 760, 285), 0.60f, secondaryText = "微信号：qa813567", secondaryConfidence = 0.9996f),
                OcrLineBlock("朋友权限", intArrayOf(120, 420, 900, 500), 0.58f, secondaryText = "朋友权限", secondaryConfidence = 0.998f),
                OcrLineBlock("|发消息", intArrayOf(200, 720, 880, 810), 0.51f, secondaryText = "发消息", secondaryConfidence = 1.0f),
            )
            val verifiedRes = e.stepContactVerificationFromOcr(profileCorroborated, obs.copy(nowMs = 13_000L), true)
            assertNotNull("theme=$idx should verify with corroborated low positive scores", verifiedRes.eventPayload)
            val contact = e.getActiveVerifiedContact(13_100L)!!
            assertEquals("qa813567", contact.stableContactId)

            val extractOk = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                ocrBlocks = chatSegmented,
                targetCustomerName = "离线测试",
                guardDecision = e.checkScreenshotAllowed(13_200L),
                expectedWechatId = "qa782539",
                verifiedContact = contact,
            )
            assertTrue(extractOk.ok)
            assertEquals(listOf("请问 有现货吗 2件"), extractOk.inboundMessages.map { it.text })
        }

        val g = newGuardEngine()
        g.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "离线测试", nowMs = 20_000L)
        val obs2 = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            windowId = 90,
            nodeCount = 0,
            nodes = emptyList(),
            nowMs = 21_000L,
            osWindowUserMatchPrimary = true,
        )
        assertEquals(
            "OCR_LOW_CONFIDENCE",
            g.stepContactVerificationFromOcr(
                listOf(
                    OcrLineBlock("微信号:wxid_cs_primary", intArrayOf(220, 220, 760, 275), 0.58f, secondaryText = "微信号：wxid_other99", secondaryConfidence = 0.999f),
                    OcrLineBlock("服务", intArrayOf(120, 420, 900, 500), 0.95f),
                ),
                obs2,
                true,
            ).errorCode,
        )
        assertEquals(
            "OCR_LOW_CONFIDENCE",
            g.stepContactVerificationFromOcr(
                listOf(
                    OcrLineBlock("微信号: wxid_cs_primary", intArrayOf(220, 220, 760, 275), 0.58f, secondaryText = "微信号：wxid_cs_primary", secondaryConfidence = 0.999f),
                    OcrLineBlock("服务", intArrayOf(120, 420, 900, 500), 0.95f),
                ),
                obs2,
                true,
            ).errorCode,
        )
        assertFalse(
            WeChatChatBackfillVerifier.verifyMeTabFromOcr(
                listOf(
                    OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 760, 275), 0.0f, secondaryText = "微信号：wxid_cs_primary", secondaryConfidence = 0.999f),
                    OcrLineBlock("服务", intArrayOf(120, 420, 900, 500), 0.96f),
                ),
                "wxid_cs_primary",
            ).ok,
        )
        assertFalse(
            WeChatChatBackfillVerifier.verifyMeTabFromOcr(
                listOf(
                    OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 760, 275), Float.NaN, secondaryText = "微信号：wxid_cs_primary", secondaryConfidence = 0.999f),
                    OcrLineBlock("服务", intArrayOf(120, 420, 900, 500), 0.96f),
                ),
                "wxid_cs_primary",
            ).ok,
        )
        assertFalse(
            WeChatChatBackfillVerifier.verifyMeTabFromOcr(
                listOf(
                    OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 760, 275), 0.55f, secondaryText = "微信号：wxid_cs_primary", secondaryConfidence = 0.699f),
                    OcrLineBlock("服务", intArrayOf(120, 420, 900, 500), 0.96f),
                ),
                "wxid_cs_primary",
            ).ok,
        )

        val verifyOkMe = WeChatChatBackfillVerifier.verifyMeTabFromOcr(
            listOf(
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 760, 275), 0.96f),
                OcrLineBlock("服务", intArrayOf(120, 420, 900, 500), 0.96f),
            ),
            "wxid_cs_primary",
        )
        assertTrue(verifyOkMe.ok)
        val guardOk = g.verifyPrimaryFromLocalOcr(verifyOkMe.observedWechatId, windowId = 90, nowMs = 22_000L)

        val spaceConflict = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("离线测试", intArrayOf(180, 55, 620, 125), 0.95f),
                OcrLineBlock("请问 有现货吗", intArrayOf(150, 240, 620, 295), 0.58f, secondaryText = "请问有现货吗", secondaryConfidence = 0.9998f),
            ),
            targetCustomerName = "离线测试",
            guardDecision = guardOk,
            expectedWechatId = "wxid_cs_primary",
        )
        assertFalse(spaceConflict.ok)
        assertEquals("OCR_LOW_CONFIDENCE", spaceConflict.errorCode)

        val wordConflict = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("离线测试", intArrayOf(180, 55, 620, 125), 0.95f),
                OcrLineBlock("清间有现货吗", intArrayOf(150, 240, 620, 295), 0.58f, secondaryText = "请问有现货吗", secondaryConfidence = 0.9998f),
            ),
            targetCustomerName = "离线测试",
            guardDecision = guardOk,
            expectedWechatId = "wxid_cs_primary",
        )
        assertFalse(wordConflict.ok)
        assertEquals("OCR_LOW_CONFIDENCE", wordConflict.errorCode)

        val invalidSecondary = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("离线测试", intArrayOf(180, 55, 620, 125), 0.95f),
                OcrLineBlock("请问有现货吗", intArrayOf(150, 240, 620, 295), 0.58f, secondaryText = "请问有现货吗", secondaryConfidence = 1.2f),
            ),
            targetCustomerName = "离线测试",
            guardDecision = guardOk,
            expectedWechatId = "wxid_cs_primary",
        )
        assertFalse(invalidSecondary.ok)
        assertEquals("OCR_LOW_CONFIDENCE", invalidSecondary.errorCode)

        val lowSecondary = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("离线测试", intArrayOf(180, 55, 620, 125), 0.95f),
                OcrLineBlock("请问有现货吗", intArrayOf(150, 240, 620, 295), 0.58f, secondaryText = "请问有现货吗", secondaryConfidence = 0.65f),
            ),
            targetCustomerName = "离线测试",
            guardDecision = guardOk,
            expectedWechatId = "wxid_cs_primary",
        )
        assertFalse(lowSecondary.ok)
        assertEquals("OCR_LOW_CONFIDENCE", lowSecondary.errorCode)

        val titleConflict = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
            listOf(
                OcrLineBlock("离线測试", intArrayOf(180, 55, 620, 125), 0.55f, secondaryText = "离线测试", secondaryConfidence = 0.999f),
                OcrLineBlock("请问有现货吗", intArrayOf(150, 240, 620, 295), 0.95f),
            )
        )
        assertFalse(titleConflict.ok)
        assertEquals("OCR_LOW_CONFIDENCE", titleConflict.errorCode)

        val badLayoutShouldNotPass = WeChatChatBackfillVerifier.detectContactProfileFromOcr(
            listOf(
                OcrLineBlock("离线测试", intArrayOf(240, 150, 640, 215), 0.95f),
                OcrLineBlock("微信号:qa813567", intArrayOf(240, 235, 760, 285), 0.95f),
                OcrLineBlock("|发消息", intArrayOf(200, 720, 880, 810), 0.0f, secondaryText = "发消息", secondaryConfidence = 1.0f),
            ),
            ownWechatId = "qa782539",
        )
        assertFalse(badLayoutShouldNotPass.found)
    }

    @Test
    fun bottomWhiteBubbleMergingIntoPixelInputBarIsCorrectedByOcrChromeAnchor() {
        val obs = HistoryMediaBoundaryObservation(
            status = HistoryMediaBoundaryStatus.UNIQUE_COMPLETE,
            candidateCount = 1,
            frameWidthPx = 1080,
            frameHeightPx = 2376,
            avatarBoundsPx = intArrayOf(30, 2062, 140, 2140),
            mediaBoundsPx = intArrayOf(170, 2062, 500, 2140),
            avatarBoundsNorm = intArrayOf(28, 868, 130, 900),
            mediaBoundsNorm = intArrayOf(157, 868, 463, 900),
            hasNeutralBottomWhitespace = true,
            bottomWhitespacePx = 120,
            avatarInnerSamples = intArrayOf(),
            mediaInnerSamples = intArrayOf(),
            hasInputBarStructure = true,
            inputBarTopPx = 2062,
        )
        val blocks = listOf(
            OcrLineBlock("点点", intArrayOf(420, 68, 580, 88)),
            OcrLineBlock("22:17", intArrayOf(460, 810, 540, 826)),
            OcrLineBlock("绑定 U9JXY4", intArrayOf(181, 870, 427, 888), confidence = 0.75f, historyMediaBoundaryObservation = obs),
            OcrLineBlock("|可按住转文字", intArrayOf(339, 938, 550, 955), confidence = 0.47f, secondaryText = "可按住 转文字", secondaryConfidence = 0.93f),
        )
        val measuredTop = WeChatChatBackfillVerifier.resolveMeasuredInputBarTopNorm(blocks)
        assertEquals(918, measuredTop)
        val anchor = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(blocks)
        assertTrue(anchor.isPrivateChat)
        assertEquals("U9JXY4", anchor.inboundPairingCode)

        val normalObs = obs.copy(inputBarTopPx = 2175)
        val normalBlocks = listOf(
            OcrLineBlock("点点", intArrayOf(420, 68, 580, 88)),
            OcrLineBlock("可按住 转文字", intArrayOf(340, 939, 640, 958)),
            OcrLineBlock("x", intArrayOf(10, 10, 20, 20), historyMediaBoundaryObservation = normalObs),
        )
        assertEquals(915, WeChatChatBackfillVerifier.resolveMeasuredInputBarTopNorm(normalBlocks))
    }
}
