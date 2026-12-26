package com.touchlink.android.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatOcrContactSessionWindowTransferTest {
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

    private fun emptyObs(
        winId: Int,
        title: String = "",
        activity: String = "",
        nowMs: Long,
        metas: List<VisibleWindowMeta> = listOf(winMeta(winId, title)),
    ) = WindowObservationInput(
        pkg = WECHAT_PACKAGE,
        activity = activity,
        windowTitle = title,
        windowId = winId,
        nodes = emptyList(),
        visibleWindows = metas,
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
        OcrLineBlock("绑定 $pairingCode", intArrayOf(165, 520, 420, 575)),
        OcrLineBlock("可按住 转文字", intArrayOf(400, 2210, 680, 2260)),
    )

    private val profileOcr = listOf(
        OcrLineBlock("点点", intArrayOf(220, 180, 360, 235)),
        OcrLineBlock("朋友资料", intArrayOf(120, 450, 260, 495)),
        OcrLineBlock("微信号：DianDianMusic", intArrayOf(120, 560, 560, 610)),
        OcrLineBlock("发消息", intArrayOf(440, 860, 640, 920)),
    )

    private fun reachServerConfirmedProfileSession(
        guard: WeChatGuardEngine,
        baseMs: Long = 10_000L,
        serverTtlMsOverride: Long? = null,
    ): VerifiedContactSession {
        guard.onWindowObservation(emptyObs(100, "微信", "com.tencent.mm.ui.LauncherUI", baseMs - 100))
        val start = guard.startContactVerificationFlow(
            role = ContactVerificationRole.MANAGER,
            targetDisplayName = "",
            pairingCode = pairingCode,
            nowMs = baseMs,
        )
        assertEquals("need_primary_me_tab", start.step)
        assertEquals(
            "need_private_chat",
            guard.stepContactVerificationFromOcr(meOcr, emptyObs(100, "微信", nowMs = baseMs + 100), true).step,
        )
        assertTrue(guard.onWindowObservation(emptyObs(200, "", "com.tencent.mm.ui.LauncherUI", baseMs + 500)).allowed)
        val chatStep = guard.stepContactVerificationFromOcr(
            chatOcr,
            emptyObs(200, "", "com.tencent.mm.ui.LauncherUI", baseMs + 1_000),
            true,
        )
        assertEquals("chatStep=${chatStep.errorCode}", "need_contact_profile", chatStep.step)
        guard.beginOcrConsentSuspension(expectedWindowId = 400, nowMs = baseMs + 1_600, ocrMode = "verify_step")
        guard.noteVerifyStepOcrSystemConsentResult(ocrMode = "verify_step", nowMs = baseMs + 1_700)
        assertTrue(
            guard.restoreOcrConsentIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "",
                windowId = 400,
                nowMs = baseMs + 1_800,
                visibleWindows = listOf(winMeta(400, "")),
            )
        )
        guard.onWindowObservation(emptyObs(400, "", "com.tencent.mm.plugin.profile.ui.ContactInfoUI", baseMs + 1_900))
        val profStep = guard.stepContactVerificationFromOcr(
            profileOcr,
            emptyObs(400, "", "com.tencent.mm.plugin.profile.ui.ContactInfoUI", baseMs + 2_000),
            true,
        )
        assertTrue("profStep=${profStep.errorCode} ${profStep.reasonZh}", profStep.ok)
        assertEquals("verified", profStep.step)
        val localId = profStep.session!!.verificationId
        guard.cancelOcrConsentSuspension("OCR_STEP_CONSENT_CONSUMED")
        val confirmed = guard.confirmServerContactVerification(
            localVerificationId = localId,
            serverVerificationId = "ctv_hub_test_01",
            subscriptionId = "svc_eeaf4b8a67914d64",
            bindingVersion = 2,
            nowMs = baseMs + 2_500,
            serverTtlMsOverride = serverTtlMsOverride,
        )
        assertNotNull(confirmed)
        assertEquals("ctv_hub_test_01", confirmed!!.serverVerificationId)
        assertEquals("点点", confirmed.displayTitle)
        return confirmed
    }

    @Test
    fun profileSessionSurvivesReturnToPrivateChatWindowInOnWindowObservation() {
        val guard = newGuard()
        val saved = reachServerConfirmedProfileSession(guard)
        val decision = guard.onWindowObservation(
            emptyObs(500, "", "com.tencent.mm.ui.LauncherUI", 14_000L)
        )
        assertTrue("decision=$decision", decision.allowed)
        assertEquals(WeChatWindowSource.PRIMARY_VERIFIED, decision.source)
        assertEquals("neomei", decision.observedWechatId)
        assertTrue(guard.isOcrPrimaryVerified())
        val active = guard.getActiveVerifiedContact(14_500L)
        assertNotNull("active OCR session must survive window change", active)
        assertEquals(saved.serverVerificationId, active!!.serverVerificationId)
        assertEquals("DianDianMusic", active.stableContactId)
        assertEquals("点点", active.displayTitle)
        assertEquals(500, active.windowId)
        val cap = guard.evaluateCapabilities(
            a11yEnabled = true,
            nowMs = 14_600L,
            managedProfileActive = true,
            liveReceptionActive = false,
            devicePaused = false,
            screenUnlocked = true,
        )
        assertTrue("verified manager OCR session should advertise verified_chat_prepare_v1", "wechat_verified_chat_prepare_v1" in cap.capabilities)
        assertFalse("manager OCR session must NOT advertise customer follow wake capability", "wechat_verified_chat_follow_v1" in cap.capabilities)
    }

    @Test
    fun profileSessionSurvivesReturnViaOnForegroundOrWindowChanged() {
        val guard = newGuard()
        val saved = reachServerConfirmedProfileSession(guard)
        val decision = guard.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.LauncherUI",
            windowId = 600,
            nowMs = 14_000L,
            visibleWindows = listOf(winMeta(600)),
        )
        assertTrue("decision=$decision", decision.allowed)
        assertEquals(WeChatWindowSource.PRIMARY_VERIFIED, decision.source)
        val active = guard.getActiveVerifiedContact(14_500L)
        assertNotNull(active)
        assertEquals(saved.serverVerificationId, active!!.serverVerificationId)
        assertEquals(600, active.windowId)
    }

    @Test
    fun profileSessionDoesNotTransferToCloneOrMultiWindowOrSwitchAccountOrExpiredReceipt() {
        // Clone title marker
        run {
            val guard = newGuard()
            reachServerConfirmedProfileSession(guard)
            val cloneMeta = VisibleWindowMeta(
                pkg = WECHAT_PACKAGE,
                windowTitle = "分身",
                windowId = 700,
                isFocused = true,
                isActive = true,
            )
            val d = guard.onWindowObservation(
                emptyObs(700, "分身", "com.tencent.mm.ui.LauncherUI", 14_000L, listOf(cloneMeta))
            )
            assertFalse(d.allowed)
            assertNull(guard.getActiveVerifiedContact(14_500L))
        }
        // Multiple visible WeChat windows
        run {
            val guard = newGuard()
            reachServerConfirmedProfileSession(guard)
            val d = guard.onWindowObservation(
                emptyObs(
                    700,
                    "",
                    "com.tencent.mm.ui.LauncherUI",
                    14_000L,
                    listOf(winMeta(700), winMeta(401, focused = false, active = false)),
                )
            )
            assertFalse(d.allowed)
            assertNull(guard.getActiveVerifiedContact(14_500L))
        }
        // Switch-account screen
        run {
            val guard = newGuard()
            reachServerConfirmedProfileSession(guard)
            guard.onWindowObservation(
                emptyObs(
                    700,
                    "",
                    "com.tencent.mm.ui.account.SwitchAccountUI",
                    14_000L,
                )
            )
            assertNull(guard.getActiveVerifiedContact(14_500L))
        }
        // Default permanent server receipt survives far into the future across primary window transfer
        run {
            val guard = newGuard()
            reachServerConfirmedProfileSession(guard)
            val farFuture = 1_000_000_000_000L
            val d = guard.onWindowObservation(
                emptyObs(700, "", "com.tencent.mm.ui.LauncherUI", farFuture)
            )
            assertTrue(d.allowed)
            assertNotNull(guard.getActiveVerifiedContact(farFuture + 100L))
        }
        // Explicitly finite expired server receipt does NOT transfer
        run {
            val guard = newGuard()
            reachServerConfirmedProfileSession(guard, serverTtlMsOverride = 900_000L)
            val farFuture = 1_000_000_000_000L
            guard.onWindowObservation(
                emptyObs(700, "", "com.tencent.mm.ui.LauncherUI", farFuture)
            )
            assertNull(guard.getActiveVerifiedContact(farFuture + 100L))
        }
    }

    @Test
    fun profileSessionSurvivesColorOsBackNavigationTrailingWindowEventAndTransientUnreadableRoot() {
        val guard = newGuard()
        val saved = reachServerConfirmedProfileSession(guard)

        // 1) ColorOS transient unreadable single-window frame during ContactInfoUI (400) -> SingleChatInfoUI (500) close
        val unreadable500 = VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = "",
            windowId = 500,
            isFocused = true,
            isActive = true,
            osWindowUserMatchPrimary = null,
            rootReadable = false,
        )
        val dTransient = guard.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.SingleChatInfoUI",
            windowId = 400,
            nowMs = 13_000L,
            visibleWindows = listOf(unreadable500),
        )
        assertFalse("Actions must remain blocked during transient unreadable frame", dTransient.allowed)
        assertEquals("WECHAT_WINDOW_TRANSITION_UNVERIFIED", dTransient.errorCode)

        // 2) Trailing event from closing windowId=400 while SingleChatInfoUI windowId=500 is now readable & sole visible
        val dInfo = guard.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.SingleChatInfoUI",
            windowId = 400,
            nowMs = 13_120L,
            visibleWindows = listOf(winMeta(500)),
        )
        assertTrue("Trailing closing-window event must transfer cleanly to sole primary window 500: $dInfo", dInfo.allowed)
        assertEquals(500, guard.getActiveVerifiedContact(13_150L)?.windowId)

        // 3) Second Back: SingleChatInfoUI (500) -> LauncherUI private chat (600) with trailing windowId=500
        val dChat = guard.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.LauncherUI",
            windowId = 500,
            nowMs = 13_800L,
            visibleWindows = listOf(winMeta(600)),
        )
        assertTrue("Second Back must transfer cleanly to private chat window 600: $dChat", dChat.allowed)
        val active = guard.getActiveVerifiedContact(13_900L)
        assertNotNull(active)
        assertEquals(saved.serverVerificationId, active!!.serverVerificationId)
        assertEquals(600, active.windowId)

        // 4) Sustained (>2000ms) unreadable window must still fail closed and clear the session
        val unreadable601 = unreadable500.copy(windowId = 601)
        guard.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.LauncherUI",
            windowId = 601,
            nowMs = 15_000L,
            visibleWindows = listOf(unreadable601),
        )
        val dExpiredUnreadable = guard.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.LauncherUI",
            windowId = 601,
            nowMs = 17_500L,
            visibleWindows = listOf(unreadable601),
        )
        assertFalse(dExpiredUnreadable.allowed)
        assertEquals("WECHAT_SOURCE_UNKNOWN", dExpiredUnreadable.errorCode)
        assertNull(guard.getActiveVerifiedContact(17_600L))
    }
}
