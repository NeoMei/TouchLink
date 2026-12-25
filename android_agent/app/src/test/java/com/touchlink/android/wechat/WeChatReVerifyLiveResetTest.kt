package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.AgentSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WeChatReVerifyLiveResetTest {
    private val settings = AgentSettings(
        deviceId = "dev_reverify_1",
        deviceToken = "dev_tok_reverify_12345",
        sessionJwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyXzEifQ.sig_secret_abc",
        userDisplayName = "reverify_operator",
        wechatDualModeSameDevice = true,
        wechatCsCloneSlot = "primary",
        wechatCsBoundName = "客服小助手",
        wechatCsBoundId = "wxid_cs_primary",
        wechatCsSubscriptionId = "sub_reverify_1",
        wechatCsBindingVersion = 1,
    )

    @Before
    fun setUp() {
        AgentRuntime.clearLogs()
        WeChatIsolationController.setScopedCaptureActiveProbe { false }
        WeChatIsolationController.setLiveWatchLoopStopProbe(null)
        WeChatIsolationController.clearManagedProfile(settings = settings)
        WeChatIsolationController.syncSettings(settings)
        WeChatIsolationController.disableLiveReception()
        WeChatIsolationController.engine.cancelContactVerificationFlow()
        WeChatIsolationController.engine.onScreenLockedOrOff()
    }

    @After
    fun tearDown() {
        WeChatIsolationController.disableLiveReception()
        WeChatIsolationController.engine.cancelContactVerificationFlow()
        WeChatIsolationController.clearManagedProfile(settings = settings)
        AgentRuntime.clearLogs()
    }

    private fun node(
        id: Int,
        text: String = "",
        bounds: IntArray = intArrayOf(140, 260, 680, 340),
        flags: List<String> = emptyList(),
    ) = UiNodeSummary(
        id = id,
        cls = "TextView",
        res = "",
        text = text,
        desc = "",
        bounds = bounds,
        flags = flags,
        hint = "",
    )

    private fun meTabNodes(): List<UiNodeSummary> = listOf(
        node(1, text = "客服小助手", bounds = intArrayOf(220, 140, 620, 200)),
        node(2, text = "微信号：wxid_cs_primary", bounds = intArrayOf(220, 220, 760, 275)),
        node(3, text = "服务", bounds = intArrayOf(120, 420, 900, 500), flags = listOf("clickable")),
        node(4, text = "收藏", bounds = intArrayOf(120, 520, 900, 600), flags = listOf("clickable")),
        node(5, text = "设置", bounds = intArrayOf(120, 620, 900, 700), flags = listOf("clickable")),
    )

    private fun chatObs(body: List<UiNodeSummary>, nowMs: Long, winId: Int = 101): WindowObservationInput {
        val all = buildList {
            add(node(1, text = "酷客", bounds = intArrayOf(300, 60, 700, 120)))
            addAll(body)
            add(UiNodeSummary(90, "EditText", "", "", "", intArrayOf(120, 880, 760, 960), listOf("editable"), "输入消息"))
            add(node(91, text = "发送", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")))
        }
        return WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            windowTitle = "微信",
            windowId = winId,
            nodeCount = all.size,
            nodes = all,
            nowMs = nowMs,
            osWindowUserMatchPrimary = true,
        )
    }

    private fun profileObs(nowMs: Long, winId: Int = 101) = WindowObservationInput(
        pkg = WECHAT_PACKAGE,
        activity = ".plugin.profile.ui.ContactInfoUI",
        windowTitle = "微信",
        windowId = winId,
        nodeCount = 3,
        nodes = listOf(
            node(1, text = "酷客", bounds = intArrayOf(260, 140, 740, 200)),
            node(2, text = "微信号：quukk2026", bounds = intArrayOf(260, 270, 820, 320)),
            node(3, text = "发消息", bounds = intArrayOf(200, 780, 800, 860), flags = listOf("clickable")),
        ),
        nowMs = nowMs,
        osWindowUserMatchPrimary = true,
    )

    private fun meObs(nowMs: Long, winId: Int = 101) = WindowObservationInput(
        pkg = WECHAT_PACKAGE,
        activity = ".ui.LauncherUI",
        windowTitle = "微信",
        windowId = winId,
        nodeCount = meTabNodes().size,
        nodes = meTabNodes(),
        nowMs = nowMs,
        osWindowUserMatchPrimary = true,
    )

    private fun establishActiveLive(baseMs: Long) {
        val engine = WeChatIsolationController.engine
        engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            expectedStableContactId = "quukk2026",
            nowMs = baseMs,
        )
        engine.stepContactVerification(meObs(baseMs + 100L))
        val initialBody = listOf(node(10, text = "你好请问蓝色衬衣还有货吗？", bounds = intArrayOf(145, 220, 860, 280)))
        engine.stepContactVerification(chatObs(initialBody, baseMs + 200L))
        val localRes = engine.stepContactVerification(profileObs(baseMs + 300L))
        assertTrue(localRes.reasonZh, localRes.ok)
        val confirmed = engine.confirmServerContactVerification(
            localVerificationId = localRes.session!!.verificationId,
            serverVerificationId = "srv_$baseMs",
            subscriptionId = "sub_reverify_1",
            bindingVersion = 1,
            nowMs = baseMs + 400L,
        )
        assertNotNull(confirmed)

        val enter = chatObs(initialBody, baseMs + 500L)
        val dec = engine.onWindowObservation(enter)
        assertTrue(dec.allowed)
        val liveRes = WeChatIsolationController.liveEngine.enable(
            input = enter,
            guardDecision = dec,
            contactSession = engine.getActiveVerifiedContact(baseMs + 500L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = baseMs + 500L,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, liveRes.status)
    }

    @Test
    fun staleLiveSessionCannotWipeNewVerificationFlowOnConsentWindowObservation() {
        val base = 10_000_000L
        establishActiveLive(base)
        assertEquals(LiveReceptionStatus.ACTIVE, WeChatIsolationController.liveEngine.getStatus())

        // Start a NEW contact verification (Me tab already proven on same window 101)
        val engine = WeChatIsolationController.engine
        val meNow = base + 1_000L
        val startRes = engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            expectedStableContactId = "quukk2026",
            nowMs = meNow,
        )
        assertEquals("need_private_chat", startRes.step)
        assertTrue(engine.hasPendingContactVerification())
        val epochAtStart = engine.currentContactVerificationEpoch()

        // Consent Activity / SystemUI projection prompt comes to foreground
        val ownConsentObs = WindowObservationInput(
            pkg = "com.touchlink.android",
            activity = "com.touchlink.android.wechat.OneShotOcrConsentActivity",
            windowId = 555,
            nodeCount = 1,
            nodes = listOf(node(1, text = "共享屏幕")),
            nowMs = meNow + 200L,
            osWindowUserMatchPrimary = true,
            visibleWindows = listOf(
                VisibleWindowMeta(
                    pkg = "com.touchlink.android",
                    windowId = 555,
                    windowTitle = "",
                    isFocused = true,
                    isActive = true,
                    rootReadable = true,
                    osWindowUserMatchPrimary = true,
                )
            ),
        )
        val ownDec = engine.onWindowObservation(ownConsentObs)
        WeChatIsolationController.onWeChatWindowEvaluated(
            windowInput = ownConsentObs,
            decision = ownDec,
            wsOnline = true,
            screenUnlocked = true,
        )

        val sysuiObs = ownConsentObs.copy(
            pkg = "com.android.systemui",
            activity = "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity",
            windowId = 556,
            nowMs = meNow + 400L,
            visibleWindows = listOf(
                VisibleWindowMeta(
                    pkg = "com.android.systemui",
                    windowId = 556,
                    windowTitle = "",
                    isFocused = true,
                    isActive = true,
                    rootReadable = true,
                    osWindowUserMatchPrimary = true,
                )
            ),
        )
        val sysDec = engine.onWindowObservation(sysuiObs)
        WeChatIsolationController.onWeChatWindowEvaluated(
            windowInput = sysuiObs,
            decision = sysDec,
            wsOnline = true,
            screenUnlocked = true,
        )

        assertTrue("pending verification flow must survive scoped consent prompt", engine.hasPendingContactVerification())
        assertEquals(epochAtStart, engine.currentContactVerificationEpoch())

        // Also even if a legacy/stale live invalidation happens explicitly, pending flow is protected
        engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            expectedStableContactId = "quukk2026",
            nowMs = meNow + 500L,
        )
        val epoch2 = engine.currentContactVerificationEpoch()
        WeChatIsolationController.expireLiveSessionIfReceiptExpired(meNow + 600L)
        assertTrue(engine.hasPendingContactVerification())
        assertEquals(epoch2, engine.currentContactVerificationEpoch())
    }

    @Test
    fun resetLiveForContactVerificationStartClearsOldLiveSessionAndKeepsWindowUsable() {
        val base = 20_000_000L
        establishActiveLive(base)
        assertTrue(WeChatIsolationController.liveEngine.currentSessionToken() > 0L)

        var stoppedLoops = 0
        WeChatIsolationController.setLiveWatchLoopStopProbe { stoppedLoops++ }
        WeChatIsolationController.resetLiveForContactVerificationStart()

        assertEquals(1, stoppedLoops)
        assertEquals(LiveReceptionStatus.IDLE, WeChatIsolationController.liveEngine.getStatus())
        assertEquals(0L, WeChatIsolationController.liveEngine.currentSessionToken())
        assertEquals(0, WeChatIsolationController.liveEngine.getPendingCount())

        val engine = WeChatIsolationController.engine
        engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            expectedStableContactId = "quukk2026",
            nowMs = base + 2_000L,
        )
        val ep = engine.currentContactVerificationEpoch()
        val chatNow = chatObs(
            body = listOf(node(10, text = "你好请问蓝色衬衣还有货吗？", bounds = intArrayOf(145, 220, 860, 280))),
            nowMs = base + 2_100L,
        )
        val dec = engine.onWindowObservation(chatNow)
        WeChatIsolationController.onWeChatWindowEvaluated(
            windowInput = chatNow,
            decision = dec,
            wsOnline = true,
            screenUnlocked = true,
        )
        assertTrue(engine.hasPendingContactVerification())
        assertEquals(ep, engine.currentContactVerificationEpoch())
        assertFalse(AgentRuntime.wechatContactVerified.value)
    }
}
