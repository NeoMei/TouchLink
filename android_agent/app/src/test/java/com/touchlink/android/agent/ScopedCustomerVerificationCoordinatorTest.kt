package com.touchlink.android.agent

import android.app.Activity
import android.content.Intent
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.wechat.ContactVerificationResult
import com.touchlink.android.wechat.ContactVerificationRole
import com.touchlink.android.wechat.ContinuityProofStage
import com.touchlink.android.wechat.LocalScreenOcrCapture
import com.touchlink.android.wechat.ManagedProfileSyncStatus
import com.touchlink.android.wechat.OcrLineBlock
import com.touchlink.android.wechat.ScopedConsentRequest
import com.touchlink.android.wechat.ScopedMediaProjectionConsentHelper
import com.touchlink.android.wechat.ScopedOcrCaptureSession
import com.touchlink.android.wechat.ScopedProjectionBackend
import com.touchlink.android.wechat.VisibleWindowMeta
import com.touchlink.android.wechat.WECHAT_PACKAGE
import com.touchlink.android.wechat.WeChatIsolationController
import com.touchlink.android.wechat.WeChatManagedProfileState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ScopedCustomerVerificationCoordinatorTest {
    private val deviceId = "dev_scoped_vfy_1"
    private val primaryWxid = "wxid_cs_primary_1"
    private val customerWxid = "wxid_customer_888"
    private val customerTitle = "林女士"
    private val subId = "sub_scoped_vfy_1"
    private val bindingVer = 7

    private lateinit var testScope: CoroutineScope

    private fun fakeIntent(): Intent {
        val unsafeCls = Class.forName("sun.misc.Unsafe")
        val f = unsafeCls.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = f.get(null)
        val alloc = unsafeCls.getMethod("allocateInstance", Class::class.java)
        return alloc.invoke(unsafe, Intent::class.java) as Intent
    }

    private fun baseSettings(sub: String = subId, ver: Int = bindingVer) = AgentSettings(
        deviceId = deviceId,
        deviceToken = "tok_scoped_vfy_secret",
        wechatDualModeSameDevice = true,
        wechatCsCloneSlot = "primary",
        wechatCsBoundName = "受管客服主号",
        wechatCsBoundId = primaryWxid,
        wechatCsSubscriptionId = sub,
        wechatCsBindingVersion = ver,
    )

    private fun managedProfile(sub: String = subId, ver: Int = bindingVer) = WeChatManagedProfileState(
        active = true,
        syncStatus = ManagedProfileSyncStatus.SYNCED_PENDING_VERIFY,
        deviceId = deviceId,
        subscriptionId = sub,
        bindingVersion = ver,
        cloneSlot = "primary",
        wechatId = primaryWxid,
        wechatAccountName = "受管客服主号",
        syncedAtMs = 10_000L,
    )

    private fun block(
        text: String,
        yTop: Int,
        yBottom: Int,
        xLeft: Int = 100,
        xRight: Int = 860,
        bubbleId: String = "",
        bubbleBounds: IntArray = intArrayOf(),
        bubbleContainerProof: Boolean = false,
    ) = OcrLineBlock(
        text = text,
        boundsNorm = intArrayOf(xLeft, yTop, xRight, yBottom),
        confidence = 0.95f,
        bubbleId = bubbleId,
        bubbleBoundsNorm = bubbleBounds,
        hasBubbleContainerProof = bubbleContainerProof,
    )

    private fun meTabBlocks(wxid: String = primaryWxid) = listOf(
        block("受管客服主号", 140, 200, 220, 620),
        block("微信号：$wxid", 215, 275, 220, 780),
        block("服务", 420, 490, 120, 880),
        block("收藏", 520, 590, 120, 880),
        block("微信", 900, 960, 80, 200),
        block("我", 900, 960, 800, 930),
    )

    private fun privateChatBlocks(title: String = customerTitle) = listOf(
        block(title, 50, 110, 120, 620),
        block("请问今天有现货吗我准备下单两件", 220, 300, 100, 720, bubbleId = "b_in_1", bubbleBounds = intArrayOf(90, 210, 740, 310), bubbleContainerProof = true),
        block("顺便发一下报价和售后保修说明吧", 340, 420, 100, 740, bubbleId = "b_in_2", bubbleBounds = intArrayOf(90, 330, 760, 430), bubbleContainerProof = true),
        block("有的，稍等我核对仓库库存后发您", 460, 540, 320, 960, bubbleId = "b_out_1", bubbleBounds = intArrayOf(300, 450, 970, 550), bubbleContainerProof = true),
        block("按住 说话", 890, 960, 220, 780),
    )

    private fun singleChatInfoBlocks(member: String = customerTitle) = listOf(
        block("聊天信息", 50, 110, 160, 520),
        block(member, 180, 250, 100, 320),
        block("查找聊天内容", 420, 490, 80, 640),
        block("消息免打扰", 560, 630, 80, 640),
    )

    private fun contactProfileBlocks(title: String = customerTitle, wxid: String = customerWxid) = listOf(
        block(title, 150, 220, 240, 720),
        block("昵称：$title", 230, 280, 240, 720),
        block("微信号：$wxid", 290, 350, 240, 760),
        block("设置备注和标签", 460, 530, 100, 780),
        block("发消息", 760, 830, 220, 780),
    )

    private fun cleanPrecondition(
        pkg: String = WECHAT_PACKAGE,
        activity: String = "com.tencent.mm.ui.LauncherUI",
        windowId: Int = 101,
        ok: Boolean = true,
        errorCode: String = "",
        osUserMatch: Boolean? = null,
        visible: List<VisibleWindowMeta>? = null,
    ) = ScopedA11yVerifySnapshot(
        a11yEnabled = true,
        screenInteractive = true,
        unlocked = true,
        precondition = AgentAccessibilityService.OcrWindowPrecondition(
            ok = ok,
            pkg = pkg,
            windowTitle = "微信",
            windowId = windowId,
            visibleWindows = visible ?: if (ok) {
                listOf(VisibleWindowMeta(pkg = pkg, windowId = windowId, isFocused = true, isActive = true, rootReadable = true, osWindowUserMatchPrimary = osUserMatch))
            } else {
                emptyList()
            },
            errorCode = errorCode,
            reasonZh = if (ok) "" else "blocked",
            observedActivity = activity,
            osWindowUserMatchPrimary = osUserMatch,
        ),
    )

    private class FakeBackend(val cb: ScopedProjectionBackend.Callbacks) : ScopedProjectionBackend {
        var releasedCount = 0
        var attachCount = 0
        val scripted = ArrayDeque<Pair<Boolean, List<OcrLineBlock>>>()
        var triggerVisibilityOnAttach = false
        var visibilityTriggered = false

        override suspend fun acquireOneFreshFrame(
            timeoutMs: Long,
            canAcceptFrames: () -> Boolean,
            minAcceptedFrameNs: () -> Long,
            shouldAbort: () -> String?,
        ): com.touchlink.android.wechat.ScopedFrameAcquisition {
            attachCount++
            if (triggerVisibilityOnAttach && !visibilityTriggered) {
                visibilityTriggered = true
                cb.onCapturedContentVisibilityChanged(true)
            }
            if (!canAcceptFrames()) {
                return com.touchlink.android.wechat.ScopedFrameAcquisition(null, "SCOPE_VISIBILITY_FEEDBACK_MISSING")
            }
            val (_, _) = scripted.removeFirst()
            return com.touchlink.android.wechat.ScopedFrameAcquisition(
                frame = com.touchlink.android.wechat.ScopedDecodedFrame(1080, 2400, IntArray(16) { 0x112233 }, minAcceptedFrameNs() + 1_000_000L),
                availableFrames = 1,
                decodedFrames = 1,
            )
        }

        override fun release() {
            releasedCount++
        }
    }

    @Before
    fun setUp() {
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        AgentRuntime.clearLogs()
        WeChatIsolationController.setContactVerificationListener(null)
        WeChatIsolationController.setScopedConsentResultListener(null)
        WeChatIsolationController.setScopedContinuityInvalidationListener(null)
        WeChatIsolationController.setScopedCaptureActiveProbe(null)
        WeChatIsolationController.scopedConsentManager.invalidateAll()
        WeChatIsolationController.cancelContinuityContactVerification(
            clearPendingFlow = true,
            notifyListener = false,
        )
        WeChatIsolationController.engine.onForegroundOrWindowChanged(
            pkg = "com.touchlink.android.launcher",
            activity = "",
            windowId = 1,
            nowMs = System.currentTimeMillis(),
        )
        WeChatIsolationController.clearManagedProfile(settings = baseSettings(sub = "", ver = 0))
        WeChatIsolationController.syncSettings(baseSettings(sub = "", ver = 0))
    }

    @After
    fun tearDown() {
        testScope.cancel()
        WeChatIsolationController.setContactVerificationListener(null)
        WeChatIsolationController.setScopedConsentResultListener(null)
        WeChatIsolationController.setScopedContinuityInvalidationListener(null)
        WeChatIsolationController.setScopedCaptureActiveProbe(null)
        WeChatIsolationController.scopedConsentManager.invalidateAll()
        WeChatIsolationController.cancelContinuityContactVerification(
            clearPendingFlow = true,
            notifyListener = false,
        )
        WeChatIsolationController.engine.onForegroundOrWindowChanged(
            pkg = "com.touchlink.android.launcher",
            activity = "",
            windowId = 1,
            nowMs = System.currentTimeMillis(),
        )
        WeChatIsolationController.clearManagedProfile(settings = baseSettings(sub = "", ver = 0))
        WeChatIsolationController.syncSettings(baseSettings(sub = "", ver = 0))
    }

    @Test
    fun normalEndToEndSixStepWithOverlapSettlePostAttachVisibilityAndServerAckDedup() = runBlocking {
        val settings = baseSettings()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)

        val verifiedEvents = mutableListOf<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { verifiedEvents += it }

        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = 1_766_300_000_000L,
        )

        var wallNowMs = 1_766_300_001_000L
        var elapsedNowMs = 5_000_000L
        var a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
        val launchRequests = mutableListOf<ScopedConsentRequest>()
        val eventsLog = mutableListOf<String>()
        val foregroundCalls = mutableListOf<Boolean>()
        val uiReceipts = mutableListOf<Triple<String, String, String?>>()
        var backend: FakeBackend? = null
        val stepScript = ArrayDeque<Pair<Boolean, List<OcrLineBlock>>>()
        val recheckMeFlags = mutableListOf<Boolean>()

        // Next 6 frames: step1 (me), step2 (private chat), step3 (chat info), step4 (profile), step5 (return chat info), step6 (return chat)
        stepScript.addLast(true to meTabBlocks())
        stepScript.addLast(false to privateChatBlocks())
        stepScript.addLast(false to singleChatInfoBlocks())
        stepScript.addLast(true to contactProfileBlocks())
        stepScript.addLast(false to singleChatInfoBlocks())
        stepScript.addLast(false to privateChatBlocks())

        lateinit var coordinator: ScopedCustomerVerificationCoordinator
        coordinator = ScopedCustomerVerificationCoordinator(
            controller = WeChatIsolationController,
            wallClockMs = { wallNowMs },
            monotonicMs = { elapsedNowMs },
            apiLevelProvider = { 34 },
            settingsProvider = { settings },
            a11yProvider = { a11ySnap },
            launchScopedConsentActivity = { req -> launchRequests += req },
            createCaptureSession = { grant, cfg ->
                eventsLog += "create_session"
                ScopedOcrCaptureSession(
                    config = cfg,
                    promptEvidence = grant.evidence,
                    isDeviceLocked = { !a11ySnap.unlocked },
                    clockMs = { elapsedNowMs },
                    nanoClock = { elapsedNowMs * 1_000_000L },
                    backendFactory = { cb ->
                        FakeBackend(cb).apply {
                            triggerVisibilityOnAttach = true
                            repeat(6) { scripted.addLast(stepScript.first()) ; stepScript.removeFirst() }
                        }.also { backend = it }
                    },
                    frameRecognizer = { _, recheck ->
                        recheckMeFlags += recheck
                        stepScript // already pulled from backend scripted blocks? Return matching blocks directly:
                        when (recheckMeFlags.size) {
                            1 -> meTabBlocks()
                            2 -> privateChatBlocks()
                            3 -> singleChatInfoBlocks()
                            4 -> contactProfileBlocks()
                            5 -> singleChatInfoBlocks()
                            else -> privateChatBlocks()
                        }
                    },
                )
            },
            buildSessionConfig = { grant ->
                com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                    flowId = grant.evidence.flowId,
                    epoch = grant.evidence.epoch,
                    subscriptionId = grant.evidence.subscriptionId,
                    bindingVersion = grant.evidence.bindingVersion,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 420,
                )
            },
            setMediaProjectionForeground = { enabled, _ ->
                eventsLog += "fg_$enabled"
                foregroundCalls += enabled
            },
            onUiReceipt = { title, hint, step, _, toast ->
                uiReceipts += Triple(step, "$title|$hint", toast)
            },
            sleepMs = { ms -> elapsedNowMs += ms },
        )

        // 1. User taps "核验" on empty A11y tree -> discloses single-app/1-frame/2-min/cancel & launches scoped consent
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        assertEquals(1, launchRequests.size)
        val req = launchRequests.single()
        assertTrue(uiReceipts.any { (it.third ?: "").contains("主微信") && (it.third ?: "").contains("1帧") && (it.third ?: "").contains("2分钟") && (it.third ?: "").contains("取消") })

        // Simulate SystemUI single-app selector -> 0.36s returning overlap into primary WeChat before RESULT_OK
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer))
        WeChatIsolationController.onScopedConsentForegroundEvent(ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE, ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY)
        WeChatIsolationController.onScopedConsentForegroundEvent(WECHAT_PACKAGE, "com.tencent.mm.ui.LauncherUI")
        val consentHandle = WeChatIsolationController.completeScopedConsentPromptResult(
            req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
            notifyListener = false,
        )
        assertTrue(consentHandle.ok)

        // Initially while SystemUI overlap is still closing (precondition temporarily not ready), Step 1 waits cleanly WITHOUT capturing!
        a11ySnap = cleanPrecondition(pkg = "com.android.systemui", ok = false, errorCode = "NOT_IN_WECHAT")
        coordinator.onScopedConsentResult(testScope, consentHandle)
        // Return to clean primary WeChat LauncherUI -> Step 1 auto-captures cleanly & attaches Surface before visibility callback!
        a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
        withTimeout(3_000) {
            while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                coordinator.isStepInFlight()
            ) {
                kotlinx.coroutines.delay(10)
            }
        }
        // foreground mediaProjection MUST run BEFORE getMediaProjection (create_session)
        val fgIdx = eventsLog.indexOf("fg_true")
        val createIdx = eventsLog.indexOf("create_session")
        assertTrue(fgIdx in 0 until createIdx)
        assertEquals(1, backend!!.attachCount)
        assertEquals(listOf(true), recheckMeFlags) // Step 1 MeTab high-quality ID check

        // Verify zero background frames captured while user navigates manually between taps!
        assertEquals(1, backend!!.attachCount)

        // Step 2: Private chat (win 101)
        wallNowMs += 500L; elapsedNowMs += 500L
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        withTimeout(3_000) {
            while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_CHAT_INFO ||
                coordinator.isStepInFlight()
            ) {
                kotlinx.coroutines.delay(10)
            }
        }

        // Step 3: Chat info (win 102)
        wallNowMs += 500L; elapsedNowMs += 500L
        a11ySnap = cleanPrecondition(windowId = 102, activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI")
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        withTimeout(3_000) {
            while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_CONTACT_PROFILE ||
                coordinator.isStepInFlight()
            ) {
                kotlinx.coroutines.delay(10)
            }
        }

        // Step 4: Contact profile (win 103) -> high-quality ID recheckMeId == true!
        wallNowMs += 500L; elapsedNowMs += 500L
        a11ySnap = cleanPrecondition(windowId = 103, activity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI")
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        withTimeout(3_000) {
            while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_RETURN_CHAT_INFO ||
                coordinator.isStepInFlight()
            ) {
                kotlinx.coroutines.delay(10)
            }
        }
        assertTrue(recheckMeFlags[3])

        // Step 5: Return chat info (win 102)
        wallNowMs += 500L; elapsedNowMs += 500L
        a11ySnap = cleanPrecondition(windowId = 102, activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI")
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        withTimeout(3_000) {
            while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_RETURN_PRIVATE_CHAT ||
                coordinator.isStepInFlight()
            ) {
                kotlinx.coroutines.delay(10)
            }
        }

        // Step 6: Return private chat (win 101) -> VERIFIED ONCE!
        wallNowMs += 500L; elapsedNowMs += 500L
        a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        withTimeout(3_000) {
            while (verifiedEvents.isEmpty() || backend!!.releasedCount == 0) {
                kotlinx.coroutines.delay(10)
            }
        }

        assertEquals(6, backend!!.attachCount)
        assertEquals(1, backend!!.releasedCount)
        assertFalse(coordinator.isScopedRoundActive())
        assertFalse(foregroundCalls.last()) // dropped mediaProjection foreground immediately
        assertEquals(1, verifiedEvents.size)
        val verified = verifiedEvents.single()
        assertTrue(verified.ok)
        assertEquals("verified", verified.step)
        // Before server ACK, contact session is NOT server-confirmed
        val unacked = WeChatIsolationController.engine.getActiveVerifiedContact(wallNowMs)!!
        assertEquals("", unacked.serverVerificationId)
        assertFalse(AgentRuntime.wechatContactServerConfirmed.value)

        // Confirm with server ACK (and test duplicate/stale ACK dedup!)
        val ackRes1 = WeChatIsolationController.confirmContactVerificationFromServer(
            localVerificationId = verified.session!!.verificationId,
            ack = JSONObject()
                .put("ok", true)
                .put("accepted", true)
                .put("contact_verification_id", "srv_vfy_101")
                .put("subscription_id", subId)
                .put("binding_version", bindingVer),
            error = null,
            loadSettings = { settings },
            nowMs = wallNowMs + 100L,
        )
        assertTrue(ackRes1.ok)
        assertTrue(AgentRuntime.wechatContactServerConfirmed.value)

        // Stale wrong-id ACK ignored cleanly without disturbing confirmed session
        val staleAck = WeChatIsolationController.confirmContactVerificationFromServer(
            localVerificationId = "vcp_stale_other_999",
            ack = JSONObject().put("ok", true).put("accepted", true).put("contact_verification_id", "srv_old"),
            error = null,
            loadSettings = { settings },
            nowMs = wallNowMs + 120L,
        )
        assertTrue(staleAck.staleSessionIgnored)
        assertEquals("srv_vfy_101", WeChatIsolationController.engine.getActiveVerifiedContact(wallNowMs + 150L)?.serverVerificationId)

        // Privacy log check: no wxid, no chat snippets
        val logsJoined = AgentRuntime.logs.value.joinToString("\n")
        assertFalse(logsJoined.contains("wxid_"))
        assertFalse(logsJoined.contains("现货"))
    }

    @Test
    fun eligibilityPreservesManagerAndA11yPathsAndAnomaliesCancelExpireMixupLateAndUnbindFailClosed() = runBlocking {
        val settings = baseSettings()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)

        // 1. Manager & non-OCR A11y must NOT enter scoped customer verification
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.MANAGER,
            targetDisplayName = "经理",
            pairingCode = "ABCD12",
            nowMs = 2_000_000L,
        )
        assertFalse(WeChatIsolationController.evaluateContinuousCustomerOcrEligibility(apiLevel = 34, nowMs = 2_000_010L))

        // Customer without exact wxid or on API < 34 -> ineligible
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = "",
            nowMs = 2_000_050L,
        )
        assertFalse(WeChatIsolationController.evaluateContinuousCustomerOcrEligibility(apiLevel = 34, nowMs = 2_000_060L))

        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = 2_000_100L,
        )
        assertFalse(WeChatIsolationController.evaluateContinuousCustomerOcrEligibility(apiLevel = 33, nowMs = 2_000_110L))
        assertTrue(WeChatIsolationController.evaluateContinuousCustomerOcrEligibility(apiLevel = 34, nowMs = 2_000_110L))

        var wallNowMs = 2_000_200L
        var elapsedNowMs = 8_000_000L
        var a11ySnap = cleanPrecondition(windowId = 101)
        val backends = mutableListOf<FakeBackend>()
        val fgStates = mutableListOf<Boolean>()
        var ocrBlocksOverride: List<OcrLineBlock> = meTabBlocks()
        var lastLaunchedReq: ScopedConsentRequest? = null

        val coordinator = ScopedCustomerVerificationCoordinator(
            controller = WeChatIsolationController,
            wallClockMs = { wallNowMs },
            monotonicMs = { elapsedNowMs },
            apiLevelProvider = { 34 },
            settingsProvider = { settings },
            a11yProvider = { a11ySnap },
            launchScopedConsentActivity = { req -> lastLaunchedReq = req },
            createCaptureSession = { grant, cfg ->
                ScopedOcrCaptureSession(
                    config = cfg,
                    promptEvidence = grant.evidence,
                    isDeviceLocked = { !a11ySnap.unlocked },
                    clockMs = { elapsedNowMs },
                    nanoClock = { elapsedNowMs * 1_000_000L },
                    backendFactory = { cb ->
                        FakeBackend(cb).apply {
                            triggerVisibilityOnAttach = true
                            repeat(4) { scripted.addLast(false to ocrBlocksOverride) }
                        }.also { backends += it }
                    },
                    frameRecognizer = { _, _ -> ocrBlocksOverride },
                )
            },
            buildSessionConfig = { grant ->
                com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                    flowId = grant.evidence.flowId,
                    epoch = grant.evidence.epoch,
                    subscriptionId = grant.evidence.subscriptionId,
                    bindingVersion = grant.evidence.bindingVersion,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 420,
                )
            },
            setMediaProjectionForeground = { enabled, _ -> fgStates += enabled },
            onUiReceipt = { _, _, _, _, _ -> },
            sleepMs = { ms -> elapsedNowMs += ms },
        )

        // When needsOcr=false (normal readable A11y), shouldHandleVerifyTap returns false!
        assertFalse(coordinator.shouldHandleVerifyTap(needsOcr = false, isWeChatPkg = true))

        // Start scoped round A -> user cancels consent -> drops mediaProjection, no fallback
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        val reqA = lastLaunchedReq!!
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(reqA.promptSeq, reqA.promptNonce, reqA.flowId, reqA.epoch, subId, bindingVer))
        val pendingHandleCancel = WeChatIsolationController.completeScopedConsentPromptResult(
            promptSeq = reqA.promptSeq,
            promptNonce = reqA.promptNonce,
            flowId = reqA.flowId,
            epoch = reqA.epoch,
            subscriptionId = subId,
            bindingVersion = bindingVer,
            resultCode = Activity.RESULT_CANCELED,
            projectionData = null,
            notifyListener = false,
        )
        coordinator.onScopedConsentResult(testScope, pendingHandleCancel)
        assertFalse(coordinator.isScopedRoundActive())
        assertFalse(fgStates.last())

        // Start round B -> Step 1 succeeds -> Step 2 mixed chat / expiry / lock / unbind / cancel all release backend once!
        suspend fun beginStep1Ready(tag: String, wrongProfile: Boolean = false, expireAfterStep1: Boolean = false) {
            WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
            WeChatIsolationController.engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = customerTitle,
                expectedStableContactId = customerWxid,
                nowMs = wallNowMs,
            )
            assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
            val r = lastLaunchedReq!!
            assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(r.promptSeq, r.promptNonce, r.flowId, r.epoch, subId, bindingVer))
            WeChatIsolationController.onScopedConsentForegroundEvent(ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE, ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY)
            val h = WeChatIsolationController.completeScopedConsentPromptResult(r.promptSeq, r.promptNonce, r.flowId, r.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(), notifyListener = false)
            ocrBlocksOverride = meTabBlocks()
            coordinator.onScopedConsentResult(testScope, h)
            withTimeout(3_000) {
                while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                    coordinator.isStepInFlight()
                ) {
                    kotlinx.coroutines.delay(10)
                }
            }
            if (wrongProfile) {
                wallNowMs += 200L; elapsedNowMs += 200L
                ocrBlocksOverride = privateChatBlocks()
                coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true)
                withTimeout(3_000) {
                    while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_CHAT_INFO ||
                        coordinator.isStepInFlight()
                    ) {
                        kotlinx.coroutines.delay(10)
                    }
                }
                wallNowMs += 200L; elapsedNowMs += 200L
                a11ySnap = cleanPrecondition(windowId = 102, activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI")
                ocrBlocksOverride = singleChatInfoBlocks()
                coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true)
                withTimeout(3_000) {
                    while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_CONTACT_PROFILE ||
                        coordinator.isStepInFlight()
                    ) {
                        kotlinx.coroutines.delay(10)
                    }
                }
                wallNowMs += 200L; elapsedNowMs += 200L
                a11ySnap = cleanPrecondition(windowId = 103, activity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI")
                ocrBlocksOverride = contactProfileBlocks(wxid = "wxid_wrong_person_999")
                coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true)
            } else if (expireAfterStep1) {
                wallNowMs += 200_000L; elapsedNowMs += 200_000L
                coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true)
            }
        }

        // Wrong contact wxid (串号)
        beginStep1Ready("wrong_id", wrongProfile = true)
        withTimeout(3_000) { while (coordinator.isScopedRoundActive()) kotlinx.coroutines.delay(10) }
        assertEquals(1, backends.last().releasedCount)
        assertFalse(fgStates.last())

        // Reset clean window
        a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
        // TTL expiry
        beginStep1Ready("expired", expireAfterStep1 = true)
        withTimeout(3_000) { while (coordinator.isScopedRoundActive()) kotlinx.coroutines.delay(10) }
        assertEquals(1, backends.last().releasedCount)
        assertFalse(fgStates.last())

        // Explicit cancel & re-entry & late old consent result never pollute active session
        beginStep1Ready("cancel_case")
        coordinator.cancelOrInvalidate()
        assertFalse(coordinator.isScopedRoundActive())
        assertEquals(1, backends.last().releasedCount)

        // Start round D, deliver late failed consent handle for older epoch -> MUST NOT disturb round D!
        beginStep1Ready("reentry_d")
        assertTrue(coordinator.isScopedRoundActive())
        val lateOldHandle = com.touchlink.android.wechat.ScopedConsentClaimHandle(
            ok = false, promptSeq = 999L, flowId = "old_flow", epoch = 1L, errorCode = "OCR_CONSENT_CANCELLED",
        )
        // Late superseded handle is ignored cleanly when active session is a newer flow, OR test exact SCOPED_PROMPT_SUPERSEDED:
        coordinator.onScopedConsentResult(
            testScope,
            lateOldHandle.copy(errorCode = "SCOPED_PROMPT_SUPERSEDED"),
        )
        assertTrue(coordinator.isScopedRoundActive())

        // Unbind / clearManagedProfile invalidates active session cleanly!
        WeChatIsolationController.setScopedContinuityInvalidationListener { c, r ->
            coordinator.onControllerInvalidated(c, r)
        }
        WeChatIsolationController.clearManagedProfile(settings = baseSettings(sub = "", ver = 0))
        assertFalse(coordinator.isScopedRoundActive())
        assertEquals(1, backends.last().releasedCount)
        assertFalse(fgStates.last())
    }

    @Test
    fun idleAfterStep1ClosuresImmediatelyReleaseSessionForegroundAndContinuityWithoutPollingOrSending() = runBlocking {
        val settings = baseSettings()
        val verifiedEvents = mutableListOf<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { verifiedEvents += it }

        var wallNowMs = 3_000_000L
        var elapsedNowMs = 9_000_000L
        val a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
        val backends = mutableListOf<FakeBackend>()
        val fgStates = mutableListOf<Boolean>()
        val uiReceipts = mutableListOf<Pair<String, String>>()
        var lastLaunchedReq: ScopedConsentRequest? = null
        var nextTtlMs = 120_000L

        val coordinator = ScopedCustomerVerificationCoordinator(
            controller = WeChatIsolationController,
            wallClockMs = { wallNowMs },
            monotonicMs = { elapsedNowMs },
            apiLevelProvider = { 34 },
            settingsProvider = { settings },
            a11yProvider = { a11ySnap },
            launchScopedConsentActivity = { req -> lastLaunchedReq = req },
            createCaptureSession = { grant, cfg ->
                ScopedOcrCaptureSession(
                    config = cfg,
                    promptEvidence = grant.evidence,
                    isDeviceLocked = { false },
                    clockMs = { elapsedNowMs },
                    nanoClock = { elapsedNowMs * 1_000_000L },
                    backendFactory = { cb ->
                        FakeBackend(cb).apply {
                            triggerVisibilityOnAttach = true
                            repeat(2) { scripted.addLast(false to meTabBlocks()) }
                        }.also { backends += it }
                    },
                    frameRecognizer = { _, _ -> meTabBlocks() },
                )
            },
            buildSessionConfig = { grant ->
                com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                    flowId = grant.evidence.flowId,
                    epoch = grant.evidence.epoch,
                    subscriptionId = grant.evidence.subscriptionId,
                    bindingVersion = grant.evidence.bindingVersion,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 420,
                    ttlMs = nextTtlMs,
                )
            },
            setMediaProjectionForeground = { enabled, _ -> fgStates += enabled },
            onUiReceipt = { _, _, step, code, _ -> uiReceipts += (step to code) },
            sleepMs = { ms -> elapsedNowMs += ms },
            transitionWaitTimeoutMs = 10L,
            transitionSettleMs = 0L,
            transitionPollMs = 5L,
        )

        suspend fun runStep1Ready(ttlMs: Long = 120_000L) {
            nextTtlMs = ttlMs
            WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
            WeChatIsolationController.engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = customerTitle,
                expectedStableContactId = customerWxid,
                nowMs = wallNowMs,
            )
            assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
            val req = lastLaunchedReq!!
            assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer))
            WeChatIsolationController.onScopedConsentForegroundEvent(
                ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
                ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
            )
            val handle = WeChatIsolationController.completeScopedConsentPromptResult(
                promptSeq = req.promptSeq,
                promptNonce = req.promptNonce,
                flowId = req.flowId,
                epoch = req.epoch,
                subscriptionId = subId,
                bindingVersion = bindingVer,
                resultCode = Activity.RESULT_OK,
                projectionData = fakeIntent(),
                notifyListener = false,
            )
            coordinator.onScopedConsentResult(testScope, handle)
            withTimeout(3_000) {
                while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                    coordinator.isStepInFlight()
                ) {
                    kotlinx.coroutines.delay(10)
                }
            }
        }

        val triggers: List<Pair<String, suspend (FakeBackend) -> Unit>> = listOf(
            "onStop" to { b -> b.cb.onStop() },
            "visibility_false" to { b -> b.cb.onCapturedContentVisibilityChanged(false) },
            "unexpected_resize" to { b ->
                b.cb.onCapturedContentResize(1080, 2400)
                b.cb.onCapturedContentResize(740, 640)
            },
            "ttl_timer" to { _ ->
                wallNowMs += 15_000L
                elapsedNowMs += 15_000L
            },
        )

        for ((label, trigger) in triggers) {
            wallNowMs += 1_000L
            elapsedNowMs += 1_000L
            val ttl = if (label == "ttl_timer") 10_000L else 120_000L
            runStep1Ready(ttlMs = ttl)
            assertTrue(label, coordinator.isScopedRoundActive())
            assertTrue(label, fgStates.last())
            val b = backends.last()
            assertEquals(label, 0, b.releasedCount)
            assertEquals(label, 1, b.attachCount)

            trigger(b)
            withTimeout(14_000) {
                while (coordinator.isScopedRoundActive() || fgStates.last()) {
                    kotlinx.coroutines.delay(25)
                }
            }
            assertFalse(label, coordinator.isScopedRoundActive())
            assertFalse(label, coordinator.hasActiveCaptureSession())
            assertEquals(label, 1, b.releasedCount)
            assertEquals(label, 1, b.attachCount)
            assertFalse(label, fgStates.last())
            assertFalse(label, WeChatIsolationController.engine.hasActiveContinuityVerification())
            assertTrue(label, verifiedEvents.none { it.eventPayload != null })
            assertTrue(label, uiReceipts.last().second.isNotBlank())
        }

        // Next round after idle cleanup re-enters cleanly!
        wallNowMs += 1_000L
        elapsedNowMs += 1_000L
        runStep1Ready(ttlMs = 120_000L)
        assertTrue(coordinator.isScopedRoundActive())
        assertTrue(fgStates.last())
        coordinator.cancelOrInvalidate()
        assertFalse(coordinator.isScopedRoundActive())
        assertFalse(fgStates.last())
    }

    @Test
    fun replaySuccessAndStaleCancellationAndBlankPkgIsolationAndLegacyWordingHold() = runBlocking {
        assertEquals(
            "单聊核验通过",
            com.touchlink.android.wechat.WeChatUiGuidance.verificationReceipt("need_contact_profile", "").title,
        )

        val settings = baseSettings()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = 4_000_000L,
        )

        var wallNowMs = 4_000_100L
        var elapsedNowMs = 10_000_000L
        val a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
        val backends = mutableListOf<FakeBackend>()
        val fgStates = mutableListOf<Boolean>()
        var lastLaunchedReq: ScopedConsentRequest? = null

        val coordinator = ScopedCustomerVerificationCoordinator(
            controller = WeChatIsolationController,
            wallClockMs = { wallNowMs },
            monotonicMs = { elapsedNowMs },
            apiLevelProvider = { 34 },
            settingsProvider = { settings },
            a11yProvider = { a11ySnap },
            launchScopedConsentActivity = { req -> lastLaunchedReq = req },
            createCaptureSession = { grant, cfg ->
                ScopedOcrCaptureSession(
                    config = cfg,
                    promptEvidence = grant.evidence,
                    isDeviceLocked = { false },
                    clockMs = { elapsedNowMs },
                    nanoClock = { elapsedNowMs * 1_000_000L },
                    backendFactory = { cb ->
                        FakeBackend(cb).apply {
                            triggerVisibilityOnAttach = true
                            repeat(2) { scripted.addLast(false to meTabBlocks()) }
                        }.also { backends += it }
                    },
                    frameRecognizer = { _, _ -> meTabBlocks() },
                )
            },
            buildSessionConfig = { grant ->
                com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                    flowId = grant.evidence.flowId,
                    epoch = grant.evidence.epoch,
                    subscriptionId = grant.evidence.subscriptionId,
                    bindingVersion = grant.evidence.bindingVersion,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 420,
                )
            },
            setMediaProjectionForeground = { enabled, _ -> fgStates += enabled },
            onUiReceipt = { _, _, _, _, _ -> },
            sleepMs = { ms -> elapsedNowMs += ms },
            transitionWaitTimeoutMs = 10L,
            transitionSettleMs = 0L,
            transitionPollMs = 5L,
        )

        // Blank pkg precondition must NOT fallback to WeChat
        assertEquals(
            VerifyTapDispatchOutcome.NOT_APPLICABLE,
            coordinator.handleVerifyTap(testScope, cleanPrecondition(pkg = "", windowId = 101), needsOcr = true),
        )
        assertFalse(coordinator.isScopedRoundActive())

        // Start valid scoped round -> Step 1 succeeds
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        val req = lastLaunchedReq!!
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer))
        WeChatIsolationController.onScopedConsentForegroundEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val successHandle = WeChatIsolationController.completeScopedConsentPromptResult(
            promptSeq = req.promptSeq,
            promptNonce = req.promptNonce,
            flowId = req.flowId,
            epoch = req.epoch,
            subscriptionId = subId,
            bindingVersion = bindingVer,
            resultCode = Activity.RESULT_OK,
            projectionData = fakeIntent(),
            notifyListener = false,
        )
        coordinator.onScopedConsentResult(testScope, successHandle)
        withTimeout(3_000) {
            while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                coordinator.isStepInFlight()
            ) {
                kotlinx.coroutines.delay(10)
            }
        }
        val fgCountAfterStep1 = fgStates.size
        assertTrue(coordinator.isScopedRoundActive())
        assertTrue(fgStates.last())
        assertEquals(0, backends.last().releasedCount)

        // 1. Replay identical success handle -> must NOT switch foreground to false or tear down session
        coordinator.onScopedConsentResult(testScope, successHandle)
        kotlinx.coroutines.delay(30)
        assertTrue(coordinator.isScopedRoundActive())
        assertTrue(fgStates.last())
        assertEquals(fgCountAfterStep1, fgStates.size)
        assertEquals(0, backends.last().releasedCount)
        assertEquals(1, backends.last().attachCount)

        // 2. Stale OCR_CONSENT_CANCELLED (old flow/epoch AND older promptSeq on same flow/epoch) -> ignored!
        coordinator.onScopedConsentResult(
            testScope,
            com.touchlink.android.wechat.ScopedConsentClaimHandle(
                ok = false,
                promptSeq = 999L,
                flowId = "old_flow_99",
                epoch = 0L,
                errorCode = "OCR_CONSENT_CANCELLED",
            ),
        )
        coordinator.onScopedConsentResult(
            testScope,
            com.touchlink.android.wechat.ScopedConsentClaimHandle(
                ok = false,
                promptSeq = req.promptSeq - 1L,
                flowId = req.flowId,
                epoch = req.epoch,
                errorCode = "OCR_CONSENT_CANCELLED",
            ),
        )
        kotlinx.coroutines.delay(30)
        assertTrue(coordinator.isScopedRoundActive())
        assertTrue(fgStates.last())
        assertEquals(fgCountAfterStep1, fgStates.size)
        assertEquals(0, backends.last().releasedCount)
        assertTrue(WeChatIsolationController.engine.hasActiveContinuityVerification())

        coordinator.cancelOrInvalidate()
        assertFalse(coordinator.isScopedRoundActive())
        assertEquals(1, backends.last().releasedCount)
        assertFalse(fgStates.last())
    }

    @Test
    fun invalidationListenerDoesNotHoldManagedLockAcrossPathsAndStaleCallbackCannotRevokeNewRound() = runBlocking {
        val managedMutex = WeChatIsolationController.javaClass
            .getDeclaredField("managedLock")
            .apply { isAccessible = true }
            .get(WeChatIsolationController)!!
        val settings = baseSettings()
        val hookObservations = mutableListOf<Pair<String, Boolean>>()
        WeChatIsolationController.setScopedContinuityInvalidationListener { code, _ ->
            hookObservations += (code to Thread.holdsLock(managedMutex))
        }

        // 1. clearManagedProfile notifies once without holding managedLock; repeated clear is a no-op
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
        assertTrue(WeChatIsolationController.clearManagedProfile(settings = baseSettings(sub = "", ver = 0)))
        assertFalse(WeChatIsolationController.clearManagedProfile(settings = baseSettings(sub = "", ver = 0)))
        assertEquals(listOf("MANAGED_PROFILE_REQUIRED" to false), hookObservations)

        // 2. syncSettings with mismatched device clears managed profile and notifies ONCE without holding managedLock
        hookObservations.clear()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
        WeChatIsolationController.syncSettings(settings.copy(deviceId = "other_dev"))
        assertEquals(listOf("MANAGED_PROFILE_REQUIRED" to false), hookObservations)

        // 3. onScreenLockedOrOff and invalidateIssuedWeChatIdentity release managedLock before listener callback
        hookObservations.clear()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = 5_000_000L,
        )
        val meta = WeChatIsolationController.engine.currentPendingVerificationFlowMeta(5_000_000L)!!
        val ep = WeChatIsolationController.engine.currentContactVerificationEpoch()
        WeChatIsolationController.beginScopedConsentPrompt(meta.flowId, ep, subId, bindingVer, apiLevel = 34, deviceId = deviceId)
        WeChatIsolationController.onScreenLockedOrOff()
        assertEquals(listOf("SCREEN_LOCKED" to false), hookObservations)

        hookObservations.clear()
        WeChatIsolationController.beginScopedConsentPrompt(meta.flowId, ep, subId, bindingVer, apiLevel = 34, deviceId = deviceId)
        WeChatIsolationController.invalidateIssuedWeChatIdentity()
        assertEquals(listOf("WECHAT_PRIMARY_UNVERIFIED" to false), hookObservations)

        // 4. Stale invalidation callback arriving after a newer round starts MUST NOT revoke the new round,
        //    and real clearManagedProfile releases coordinator immediately with coordinator wired via listener.
        var wallNowMs = 5_001_000L
        var elapsedNowMs = 11_000_000L
        val a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
        val backends = mutableListOf<FakeBackend>()
        val fgStates = mutableListOf<Boolean>()
        var lastLaunchedReq: ScopedConsentRequest? = null

        val coordinator = ScopedCustomerVerificationCoordinator(
            controller = WeChatIsolationController,
            wallClockMs = { wallNowMs },
            monotonicMs = { elapsedNowMs },
            apiLevelProvider = { 34 },
            settingsProvider = { settings },
            a11yProvider = { a11ySnap },
            launchScopedConsentActivity = { req -> lastLaunchedReq = req },
            createCaptureSession = { grant, cfg ->
                ScopedOcrCaptureSession(
                    config = cfg,
                    promptEvidence = grant.evidence,
                    isDeviceLocked = { false },
                    clockMs = { elapsedNowMs },
                    nanoClock = { elapsedNowMs * 1_000_000L },
                    backendFactory = { cb ->
                        FakeBackend(cb).apply {
                            triggerVisibilityOnAttach = true
                            repeat(2) { scripted.addLast(false to meTabBlocks()) }
                        }.also { backends += it }
                    },
                    frameRecognizer = { _, _ -> meTabBlocks() },
                )
            },
            buildSessionConfig = { grant ->
                com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                    flowId = grant.evidence.flowId,
                    epoch = grant.evidence.epoch,
                    subscriptionId = grant.evidence.subscriptionId,
                    bindingVersion = grant.evidence.bindingVersion,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 420,
                )
            },
            setMediaProjectionForeground = { enabled, _ -> fgStates += enabled },
            onUiReceipt = { _, _, _, _, _ -> },
            sleepMs = { ms -> elapsedNowMs += ms },
            transitionWaitTimeoutMs = 10L,
            transitionSettleMs = 0L,
            transitionPollMs = 5L,
        )
        WeChatIsolationController.setScopedContinuityInvalidationListener { c, r ->
            assertFalse(Thread.holdsLock(managedMutex))
            coordinator.onControllerInvalidated(c, r)
        }
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = wallNowMs,
        )
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        val req = lastLaunchedReq!!
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer))
        WeChatIsolationController.onScopedConsentForegroundEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val handle = WeChatIsolationController.completeScopedConsentPromptResult(
            req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
            notifyListener = false,
        )
        coordinator.onScopedConsentResult(testScope, handle)
        withTimeout(3_000) {
            while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                coordinator.isStepInFlight()
            ) {
                kotlinx.coroutines.delay(10)
            }
        }
        assertTrue(coordinator.isScopedRoundActive())
        // Stale invalidation callback while active round is healthy in controller must be ignored!
        coordinator.onControllerInvalidated("MANAGED_PROFILE_REQUIRED", "stale callback")
        assertTrue(coordinator.isScopedRoundActive())
        assertEquals(0, backends.last().releasedCount)
        assertTrue(WeChatIsolationController.engine.hasActiveContinuityVerification())

        // Genuine clearManagedProfile immediately releases coordinator and engine without holding managedLock
        WeChatIsolationController.clearManagedProfile(settings = baseSettings(sub = "", ver = 0))
        assertFalse(coordinator.isScopedRoundActive())
        assertEquals(1, backends.last().releasedCount)
        assertFalse(fgStates.last())
    }

    @Test
    fun firstStepReTapDuringReturnWaitAndOcrShowsBusyWithoutCancellingWhileRevokedLockedUnboundStillFailClosed() = runBlocking {
        val settings = baseSettings()
        val verifiedEvents = mutableListOf<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { verifiedEvents += it }

        suspend fun runFirstStepScenario(scenario: String) {
            WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
            WeChatIsolationController.engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = customerTitle,
                expectedStableContactId = customerWxid,
                nowMs = 6_000_000L,
            )
            var wallNowMs = 6_000_100L
            var elapsedNowMs = 12_000_000L
            var a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
            val backends = mutableListOf<FakeBackend>()
            val fgStates = mutableListOf<Boolean>()
            val uiSteps = mutableListOf<Pair<String, String>>()
            var lastLaunchedReq: ScopedConsentRequest? = null
            var retapInsideOcrDone = false
            lateinit var coordinator: ScopedCustomerVerificationCoordinator

            coordinator = ScopedCustomerVerificationCoordinator(
                controller = WeChatIsolationController,
                wallClockMs = { wallNowMs },
                monotonicMs = { elapsedNowMs },
                apiLevelProvider = { 34 },
                settingsProvider = { settings },
                a11yProvider = { a11ySnap },
                launchScopedConsentActivity = { req -> lastLaunchedReq = req },
                createCaptureSession = { grant, cfg ->
                    ScopedOcrCaptureSession(
                        config = cfg,
                        promptEvidence = grant.evidence,
                        isDeviceLocked = { !a11ySnap.unlocked },
                        clockMs = { elapsedNowMs },
                        nanoClock = { elapsedNowMs * 1_000_000L },
                        backendFactory = { cb ->
                            FakeBackend(cb).apply {
                                triggerVisibilityOnAttach = true
                                repeat(2) { scripted.addLast(false to meTabBlocks()) }
                            }.also { backends += it }
                        },
                        frameRecognizer = { _, _ ->
                            if (scenario == "retap_ocr" && !retapInsideOcrDone) {
                                retapInsideOcrDone = true
                                assertEquals(
                                    VerifyTapDispatchOutcome.HANDLED,
                                    coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true),
                                )
                            } else if (scenario == "lock_ocr") {
                                a11ySnap = a11ySnap.copy(unlocked = false)
                                assertEquals(
                                    VerifyTapDispatchOutcome.HANDLED,
                                    coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true),
                                )
                            } else if (scenario == "revoke_ocr") {
                                backends.last().cb.onStop()
                            }
                            meTabBlocks()
                        },
                    )
                },
                buildSessionConfig = { grant ->
                    com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                        flowId = grant.evidence.flowId,
                        epoch = grant.evidence.epoch,
                        subscriptionId = grant.evidence.subscriptionId,
                        bindingVersion = grant.evidence.bindingVersion,
                        widthPx = 1080,
                        heightPx = 2400,
                        densityDpi = 420,
                    )
                },
                setMediaProjectionForeground = { enabled, _ -> fgStates += enabled },
                onUiReceipt = { _, _, step, code, _ -> uiSteps += (step to code) },
                sleepMs = { ms -> elapsedNowMs += ms },
            )

            assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
            val req = lastLaunchedReq!!
            assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer))
            WeChatIsolationController.onScopedConsentForegroundEvent(
                ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
                ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
            )
            val consentHandle = WeChatIsolationController.completeScopedConsentPromptResult(
                req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
                notifyListener = false,
            )

            coordinator.onScopedConsentResult(testScope, consentHandle)
            if (scenario == "retap_start") {
                assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
            } else if (scenario == "unbind_start") {
                WeChatIsolationController.clearManagedProfile(settings = baseSettings(sub = "", ver = 0))
                coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true)
            }

            if (scenario == "retap_start" || scenario == "retap_ocr") {
                withTimeout(3_000) {
                    while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                        coordinator.isStepInFlight()
                    ) {
                        kotlinx.coroutines.delay(10)
                    }
                }
                assertTrue(scenario, coordinator.isScopedRoundActive())
                assertEquals(scenario, 1, backends.last().attachCount)
                assertTrue(scenario, fgStates.last())
                assertEquals(scenario, ContinuityProofStage.NEED_PRIVATE_CHAT, WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage)
                assertTrue(scenario, uiSteps.any { it.first == "busy" })
                assertTrue(scenario, uiSteps.none { it.second == "PROJECTION_STOPPED_OR_CHANGED" })
                coordinator.cancelOrInvalidate()
            } else {
                withTimeout(3_000) {
                    while (coordinator.isScopedRoundActive() || coordinator.isStepInFlight() || fgStates.lastOrNull() == true) {
                        kotlinx.coroutines.delay(10)
                    }
                }
                assertFalse(scenario, coordinator.isScopedRoundActive())
                assertEquals(scenario, 1, backends.last().releasedCount)
                assertFalse(scenario, fgStates.last())
                assertFalse(scenario, WeChatIsolationController.engine.hasActiveContinuityVerification())
            }
            assertTrue(scenario, verifiedEvents.none { it.eventPayload != null })
            verifiedEvents.clear()
        }

        runFirstStepScenario("retap_start")
        runFirstStepScenario("retap_ocr")
        runFirstStepScenario("revoke_ocr")
        runFirstStepScenario("lock_ocr")
        runFirstStepScenario("unbind_start")
    }

    @Test
    fun earlySynchronousCloseDuringSessionBootstrapReleasesTokenForegroundAndNeverLaunchesJob() = runBlocking {
        // 1. Direct ScopedOcrCaptureSession guarantee: closing before listener registration
        //    must NOT consume closedCallbackDispatched, and subsequent registration delivers once outside lock.
        val settings = baseSettings()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = 7_000_000L,
        )
        val unitMeta = WeChatIsolationController.engine.currentPendingVerificationFlowMeta(7_000_000L)!!
        val unitEp = WeChatIsolationController.engine.currentContactVerificationEpoch()
        val (unitReq, _) = WeChatIsolationController.beginScopedConsentPrompt(unitMeta.flowId, unitEp, subId, bindingVer, apiLevel = 34, deviceId = deviceId)
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(unitReq!!.promptSeq, unitReq.promptNonce, unitReq.flowId, unitReq.epoch, subId, bindingVer))
        WeChatIsolationController.onScopedConsentForegroundEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val unitHandle = WeChatIsolationController.completeScopedConsentPromptResult(
            unitReq.promptSeq, unitReq.promptNonce, unitReq.flowId, unitReq.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
            notifyListener = false,
        )
        val unitGrant = WeChatIsolationController.claimScopedConsentGrant(
            unitHandle.claimToken, unitReq.flowId, unitReq.epoch, subId, bindingVer,
        )!!
        lateinit var directSession: ScopedOcrCaptureSession
        directSession = ScopedOcrCaptureSession(
            config = com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                flowId = unitGrant.evidence.flowId,
                epoch = unitGrant.evidence.epoch,
                subscriptionId = unitGrant.evidence.subscriptionId,
                bindingVersion = unitGrant.evidence.bindingVersion,
                widthPx = 1080,
                heightPx = 2400,
                densityDpi = 420,
            ),
            promptEvidence = unitGrant.evidence,
            isDeviceLocked = { false },
            clockMs = { 13_000_000L },
            nanoClock = { 13_000_000_000_000L },
            backendFactory = { cb ->
                FakeBackend(cb).also { cb.onStop() }
            },
            frameRecognizer = { _, _ -> meTabBlocks() },
        )
        val sessionLock = ScopedOcrCaptureSession::class.java
            .getDeclaredField("lock")
            .apply { isAccessible = true }
            .get(directSession)!!
        val directDispatches = mutableListOf<Pair<String, Boolean>>()
        directSession.setOnSessionClosedListener { reason ->
            directDispatches += (reason to Thread.holdsLock(sessionLock))
        }
        assertEquals(listOf("PROJECTION_REVOKED" to false), directDispatches)
        directSession.setOnSessionClosedListener { reason ->
            directDispatches += (reason to Thread.holdsLock(sessionLock))
        }
        assertEquals(1, directDispatches.size)

        // 2. Coordinator bootstrap regression: synchronous onStop / vis true->false / invalid size during createCaptureSession
        val verifiedEvents = mutableListOf<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { verifiedEvents += it }

        suspend fun runBootstrapCase(mode: String) {
            WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
            WeChatIsolationController.engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = customerTitle,
                expectedStableContactId = customerWxid,
                nowMs = 7_100_000L,
            )
            var elapsedNowMs = 13_000_000L
            val a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
            val backends = mutableListOf<FakeBackend>()
            val fgStates = mutableListOf<Boolean>()
            val uiReceipts = mutableListOf<Pair<String, String>>()
            var recognizerCalls = 0
            var lastLaunchedReq: ScopedConsentRequest? = null

            val coordinator = ScopedCustomerVerificationCoordinator(
                controller = WeChatIsolationController,
                wallClockMs = { 7_100_100L },
                monotonicMs = { elapsedNowMs },
                apiLevelProvider = { 34 },
                settingsProvider = { settings },
                a11yProvider = { a11ySnap },
                launchScopedConsentActivity = { req -> lastLaunchedReq = req },
                createCaptureSession = { grant, cfg ->
                    ScopedOcrCaptureSession(
                        config = cfg,
                        promptEvidence = grant.evidence,
                        isDeviceLocked = { false },
                        clockMs = { elapsedNowMs },
                        nanoClock = { elapsedNowMs * 1_000_000L },
                        backendFactory = { cb ->
                            FakeBackend(cb).apply {
                                triggerVisibilityOnAttach = true
                                repeat(2) { scripted.addLast(false to meTabBlocks()) }
                                when (mode) {
                                    "bootstrap_onStop" -> cb.onStop()
                                    "bootstrap_vis_drop" -> {
                                        cb.onCapturedContentVisibilityChanged(true)
                                        cb.onCapturedContentVisibilityChanged(false)
                                    }
                                    "bootstrap_invalid_size" -> cb.onCapturedContentResize(0, 0)
                                }
                            }.also { backends += it }
                        },
                        frameRecognizer = { _, _ ->
                            recognizerCalls++
                            meTabBlocks()
                        },
                    )
                },
                buildSessionConfig = { grant ->
                    com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                        flowId = grant.evidence.flowId,
                        epoch = grant.evidence.epoch,
                        subscriptionId = grant.evidence.subscriptionId,
                        bindingVersion = grant.evidence.bindingVersion,
                        widthPx = 1080,
                        heightPx = 2400,
                        densityDpi = 420,
                    )
                },
                setMediaProjectionForeground = { enabled, _ -> fgStates += enabled },
                onUiReceipt = { _, _, step, code, _ -> uiReceipts += (step to code) },
                sleepMs = { ms -> elapsedNowMs += ms },
                transitionWaitTimeoutMs = 100L,
                transitionSettleMs = 0L,
                transitionPollMs = 5L,
            )

            assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
            val req = lastLaunchedReq!!
            assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer))
            WeChatIsolationController.onScopedConsentForegroundEvent(
                ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
                ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
            )
            val consentHandle = WeChatIsolationController.completeScopedConsentPromptResult(
                req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
                notifyListener = false,
            )

            coordinator.onScopedConsentResult(testScope, consentHandle)
            kotlinx.coroutines.delay(50)

            if (mode == "control") {
                withTimeout(3_000) {
                    while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                        coordinator.isStepInFlight()
                    ) {
                        kotlinx.coroutines.delay(10)
                    }
                }
                assertTrue(coordinator.isScopedRoundActive())
                assertEquals(1, backends.last().attachCount)
                assertEquals(0, backends.last().releasedCount)
                assertEquals(1, recognizerCalls)
                assertTrue(fgStates.last())
                assertEquals(ContinuityProofStage.NEED_PRIVATE_CHAT, WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage)
                coordinator.cancelOrInvalidate()
            } else {
                assertFalse(mode, coordinator.isScopedRoundActive())
                assertFalse(mode, coordinator.isStepInFlight())
                assertFalse(mode, coordinator.hasActiveCaptureSession())
                assertEquals(mode, 0, backends.last().attachCount)
                assertEquals(mode, 1, backends.last().releasedCount)
                assertEquals(mode, 0, recognizerCalls)
                assertFalse(mode, fgStates.last())
                assertFalse(mode, WeChatIsolationController.engine.hasActiveContinuityVerification())
                assertTrue(mode, uiReceipts.any { it.first == "blocked" && it.second.isNotBlank() })
            }
            assertTrue(mode, verifiedEvents.none { it.eventPayload != null })
            verifiedEvents.clear()
        }

        runBootstrapCase("bootstrap_onStop")
        runBootstrapCase("bootstrap_vis_drop")
        runBootstrapCase("bootstrap_invalid_size")
        runBootstrapCase("control")
    }

    @Test
    fun accessibilityAuthorizationLostReleasesWaitingSessionConsentIdleAndGuardsDuplicatesOutsideLock() = runBlocking {
        val managedMutex = WeChatIsolationController.javaClass
            .getDeclaredField("managedLock")
            .apply { isAccessible = true }
            .get(WeChatIsolationController)!!
        val settings = baseSettings()
        val verifiedEvents = mutableListOf<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { verifiedEvents += it }

        var wallNowMs = 8_000_000L
        var elapsedNowMs = 14_000_000L
        val a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
        val backends = mutableListOf<FakeBackend>()
        val fgStates = mutableListOf<Boolean>()
        val uiReceipts = mutableListOf<Pair<String, String>>()
        val invalidations = mutableListOf<Pair<String, Boolean>>()
        var lastLaunchedReq: ScopedConsentRequest? = null

        val coordinator = ScopedCustomerVerificationCoordinator(
            controller = WeChatIsolationController,
            wallClockMs = { wallNowMs },
            monotonicMs = { elapsedNowMs },
            apiLevelProvider = { 34 },
            settingsProvider = { settings },
            a11yProvider = { a11ySnap },
            launchScopedConsentActivity = { req -> lastLaunchedReq = req },
            createCaptureSession = { grant, cfg ->
                ScopedOcrCaptureSession(
                    config = cfg,
                    promptEvidence = grant.evidence,
                    isDeviceLocked = { false },
                    clockMs = { elapsedNowMs },
                    nanoClock = { elapsedNowMs * 1_000_000L },
                    backendFactory = { cb ->
                        FakeBackend(cb).apply {
                            triggerVisibilityOnAttach = true
                            repeat(2) { scripted.addLast(false to meTabBlocks()) }
                        }.also { backends += it }
                    },
                    frameRecognizer = { _, _ -> meTabBlocks() },
                )
            },
            buildSessionConfig = { grant ->
                com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                    flowId = grant.evidence.flowId,
                    epoch = grant.evidence.epoch,
                    subscriptionId = grant.evidence.subscriptionId,
                    bindingVersion = grant.evidence.bindingVersion,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 420,
                )
            },
            setMediaProjectionForeground = { enabled, _ -> fgStates += enabled },
            onUiReceipt = { _, _, step, code, _ -> uiReceipts += (step to code) },
            sleepMs = { ms -> elapsedNowMs += ms },
            transitionWaitTimeoutMs = 10L,
            transitionSettleMs = 0L,
            transitionPollMs = 5L,
        )
        WeChatIsolationController.setScopedContinuityInvalidationListener { code, reason ->
            invalidations += (code to Thread.holdsLock(managedMutex))
            coordinator.onControllerInvalidated(code, reason)
        }

        // 1. Waiting between steps (Step 1 done -> waiting for next tap): A11y loss releases projection, foreground, and round once outside lock
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = wallNowMs,
        )
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        val req1 = lastLaunchedReq!!
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req1.promptSeq, req1.promptNonce, req1.flowId, req1.epoch, subId, bindingVer))
        WeChatIsolationController.onScopedConsentForegroundEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val handle1 = WeChatIsolationController.completeScopedConsentPromptResult(
            req1.promptSeq, req1.promptNonce, req1.flowId, req1.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
            notifyListener = false,
        )
        coordinator.onScopedConsentResult(testScope, handle1)
        withTimeout(3_000) {
            while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                coordinator.isStepInFlight()
            ) {
                kotlinx.coroutines.delay(10)
            }
        }
        assertTrue(coordinator.isScopedRoundActive())
        assertTrue(fgStates.last())
        assertEquals(0, backends.last().releasedCount)

        WeChatIsolationController.onAccessibilityAuthorizationLost()
        WeChatIsolationController.onAccessibilityAuthorizationLost() // duplicate onInterrupt + onDestroy must not double-fire
        assertEquals(listOf("A11Y_DISABLED" to false), invalidations)
        assertFalse(coordinator.isScopedRoundActive())
        assertFalse(coordinator.hasActiveCaptureSession())
        assertEquals(1, backends.last().releasedCount)
        assertFalse(fgStates.last())
        assertFalse(WeChatIsolationController.engine.hasActiveContinuityVerification())
        assertEquals("blocked" to "A11Y_DISABLED", uiReceipts.last())
        assertTrue(verifiedEvents.none { it.eventPayload != null })

        // 2. While waiting for user consent: A11y loss clears pending prompt & coordinator round
        invalidations.clear()
        uiReceipts.clear()
        wallNowMs += 1_000L
        elapsedNowMs += 1_000L
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = wallNowMs,
        )
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        assertTrue(coordinator.isScopedRoundActive())
        assertTrue(WeChatIsolationController.scopedConsentManager.hasAnyPendingPrompt())

        WeChatIsolationController.onAccessibilityAuthorizationLost()
        assertEquals(listOf("A11Y_DISABLED" to false), invalidations)
        assertFalse(coordinator.isScopedRoundActive())
        assertFalse(WeChatIsolationController.scopedConsentManager.hasAnyPendingPrompt())
        assertEquals("blocked" to "A11Y_DISABLED", uiReceipts.last())
        assertTrue(verifiedEvents.none { it.eventPayload != null })

        // 3. Stale A11Y_DISABLED callback must NOT revoke a newly started active round;
        //    and while idle, onAccessibilityAuthorizationLost emits no customer events or UI receipts
        invalidations.clear()
        uiReceipts.clear()
        wallNowMs += 1_000L
        elapsedNowMs += 1_000L
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = wallNowMs,
        )
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        val req3 = lastLaunchedReq!!
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req3.promptSeq, req3.promptNonce, req3.flowId, req3.epoch, subId, bindingVer))
        WeChatIsolationController.onScopedConsentForegroundEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val handle3 = WeChatIsolationController.completeScopedConsentPromptResult(
            req3.promptSeq, req3.promptNonce, req3.flowId, req3.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
            notifyListener = false,
        )
        coordinator.onScopedConsentResult(testScope, handle3)
        withTimeout(3_000) {
            while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                coordinator.isStepInFlight()
            ) {
                kotlinx.coroutines.delay(10)
            }
        }
        // Stale A11Y_DISABLED callback delivered when healthy round 3 is active must be ignored
        coordinator.onControllerInvalidated("A11Y_DISABLED", "stale a11y callback")
        assertTrue(coordinator.isScopedRoundActive())
        assertEquals(0, backends.last().releasedCount)
        assertTrue(fgStates.last())

        // Tear down cleanly, then invoke onAccessibilityAuthorizationLost while idle
        WeChatIsolationController.onAccessibilityAuthorizationLost()
        assertFalse(coordinator.isScopedRoundActive())
        assertFalse(fgStates.last())
        uiReceipts.clear()
        verifiedEvents.clear()
        // New prompt begins so epoch advances -> idle onAccessibilityAuthorizationLost emits no UI or customer event
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = wallNowMs + 500L,
        )
        val idleMeta = WeChatIsolationController.engine.currentPendingVerificationFlowMeta(wallNowMs + 500L)!!
        WeChatIsolationController.beginScopedConsentPrompt(idleMeta.flowId, WeChatIsolationController.engine.currentContactVerificationEpoch(), subId, bindingVer, apiLevel = 34, deviceId = deviceId)
        WeChatIsolationController.onAccessibilityAuthorizationLost()
        assertTrue(uiReceipts.isEmpty())
        assertTrue(verifiedEvents.isEmpty())
    }

    @Test
    fun emergencyCancelDuringConsentHandoffAtAllFourGapsCleanlyAbortsAndPermitsNextRound() = runBlocking {
        val settings = baseSettings()
        val verifiedEvents = mutableListOf<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { verifiedEvents += it }

        suspend fun runGapScenario(gapMode: String) {
            WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
            var wallNowMs = 9_000_000L
            var elapsedNowMs = 15_000_000L
            WeChatIsolationController.engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = customerTitle,
                expectedStableContactId = customerWxid,
                nowMs = wallNowMs,
            )

            val a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
            val backends = mutableListOf<FakeBackend>()
            val fgStates = mutableListOf<Boolean>()
            var lastLaunchedReq: ScopedConsentRequest? = null
            var buildConfigCalls = 0
            var createSessionCalls = 0
            var recognizerCalls = 0
            var cancelTriggered = false
            lateinit var coordinator: ScopedCustomerVerificationCoordinator

            coordinator = ScopedCustomerVerificationCoordinator(
                controller = WeChatIsolationController,
                wallClockMs = { wallNowMs },
                monotonicMs = { elapsedNowMs },
                apiLevelProvider = { 34 },
                settingsProvider = { settings },
                a11yProvider = { a11ySnap },
                launchScopedConsentActivity = { req -> lastLaunchedReq = req },
                createCaptureSession = { grant, cfg ->
                    createSessionCalls++
                    val sess = ScopedOcrCaptureSession(
                        config = cfg,
                        promptEvidence = grant.evidence,
                        isDeviceLocked = { false },
                        clockMs = { elapsedNowMs },
                        nanoClock = { elapsedNowMs * 1_000_000L },
                        backendFactory = { cb ->
                            FakeBackend(cb).apply {
                                triggerVisibilityOnAttach = true
                                repeat(2) { scripted.addLast(false to meTabBlocks()) }
                            }.also { backends += it }
                        },
                        frameRecognizer = { _, _ ->
                            recognizerCalls++
                            meTabBlocks()
                        },
                    )
                    if (gapMode == "during_create" && !cancelTriggered) {
                        cancelTriggered = true
                        coordinator.cancelOrInvalidate()
                    }
                    sess
                },
                buildSessionConfig = { grant ->
                    buildConfigCalls++
                    if (gapMode == "during_config" && !cancelTriggered) {
                        cancelTriggered = true
                        coordinator.cancelOrInvalidate()
                    }
                    com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                        flowId = grant.evidence.flowId,
                        epoch = grant.evidence.epoch,
                        subscriptionId = grant.evidence.subscriptionId,
                        bindingVersion = grant.evidence.bindingVersion,
                        widthPx = 1080,
                        heightPx = 2400,
                        densityDpi = 420,
                    )
                },
                setMediaProjectionForeground = { enabled, _ ->
                    fgStates += enabled
                    if (gapMode == "during_fg" && enabled && !cancelTriggered) {
                        cancelTriggered = true
                        coordinator.cancelOrInvalidate()
                    }
                },
                onUiReceipt = { _, _, _, _, _ -> },
                sleepMs = { ms -> elapsedNowMs += ms },
                transitionWaitTimeoutMs = 100L,
                transitionSettleMs = 0L,
                transitionPollMs = 5L,
            )

            // Trigger cancel on the 1st settingsProvider() call inside onScopedConsentResult (after Accepted(genBefore))
            var consentResultEntered = false
            var settingsCallsAfterConsent = 0
            val trackedCoordinator = if (gapMode == "after_validate") {
                ScopedCustomerVerificationCoordinator(
                    controller = WeChatIsolationController,
                    wallClockMs = { wallNowMs },
                    monotonicMs = { elapsedNowMs },
                    apiLevelProvider = { 34 },
                    settingsProvider = {
                        if (consentResultEntered) {
                            settingsCallsAfterConsent++
                            if (settingsCallsAfterConsent == 1 && !cancelTriggered) {
                                cancelTriggered = true
                                coordinator.cancelOrInvalidate()
                            }
                        }
                        settings
                    },
                    a11yProvider = { a11ySnap },
                    launchScopedConsentActivity = { req -> lastLaunchedReq = req },
                    createCaptureSession = { grant, cfg ->
                        createSessionCalls++
                        ScopedOcrCaptureSession(
                            config = cfg,
                            promptEvidence = grant.evidence,
                            isDeviceLocked = { false },
                            clockMs = { elapsedNowMs },
                            nanoClock = { elapsedNowMs * 1_000_000L },
                            backendFactory = { cb ->
                                FakeBackend(cb).apply {
                                    triggerVisibilityOnAttach = true
                                    repeat(2) { scripted.addLast(false to meTabBlocks()) }
                                }.also { backends += it }
                            },
                            frameRecognizer = { _, _ ->
                                recognizerCalls++
                                meTabBlocks()
                            },
                        )
                    },
                    buildSessionConfig = { grant ->
                        buildConfigCalls++
                        com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                            flowId = grant.evidence.flowId,
                            epoch = grant.evidence.epoch,
                            subscriptionId = grant.evidence.subscriptionId,
                            bindingVersion = grant.evidence.bindingVersion,
                            widthPx = 1080,
                            heightPx = 2400,
                            densityDpi = 420,
                        )
                    },
                    setMediaProjectionForeground = { enabled, _ -> fgStates += enabled },
                    onUiReceipt = { _, _, _, _, _ -> },
                    sleepMs = { ms -> elapsedNowMs += ms },
                    transitionWaitTimeoutMs = 100L,
                    transitionSettleMs = 0L,
                    transitionPollMs = 5L,
                ).also { coordinator = it }
            } else {
                coordinator
            }

            assertEquals(VerifyTapDispatchOutcome.HANDLED, trackedCoordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
            val req = lastLaunchedReq!!
            assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer))
            WeChatIsolationController.onScopedConsentForegroundEvent(
                ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
                ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
            )
            val consentHandle = WeChatIsolationController.completeScopedConsentPromptResult(
                req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
                notifyListener = false,
            )

            consentResultEntered = true
            trackedCoordinator.onScopedConsentResult(testScope, consentHandle)
            kotlinx.coroutines.delay(40)

            assertFalse(gapMode, trackedCoordinator.isScopedRoundActive())
            assertFalse(gapMode, trackedCoordinator.isStepInFlight())
            assertFalse(gapMode, trackedCoordinator.hasActiveCaptureSession())
            assertFalse(gapMode, fgStates.last())
            assertEquals(gapMode, 0, recognizerCalls)
            assertFalse(gapMode, WeChatIsolationController.engine.hasActiveContinuityVerification())
            if (gapMode == "after_validate") {
                assertTrue(settingsCallsAfterConsent == 1)
                assertTrue(true !in fgStates)
            }

            if (gapMode == "after_validate" || gapMode == "during_fg") {
                assertEquals(gapMode, 0, buildConfigCalls)
                assertEquals(gapMode, 0, createSessionCalls)
                assertTrue(gapMode, backends.isEmpty())
            } else if (gapMode == "during_config") {
                assertEquals(gapMode, 1, buildConfigCalls)
                assertEquals(gapMode, 0, createSessionCalls)
                assertTrue(gapMode, backends.isEmpty())
            } else {
                assertEquals(gapMode, 1, createSessionCalls)
                assertEquals(gapMode, 1, backends.size)
                assertEquals(gapMode, 1, backends.single().releasedCount)
                assertEquals(gapMode, 0, backends.single().attachCount)
            }

            // Replaying the same handle after emergency cancel must be ignored completely
            val fgCountBeforeReplay = fgStates.size
            val createCountBeforeReplay = createSessionCalls
            trackedCoordinator.onScopedConsentResult(testScope, consentHandle)
            kotlinx.coroutines.delay(20)
            assertEquals(gapMode, fgCountBeforeReplay, fgStates.size)
            assertEquals(gapMode, createCountBeforeReplay, createSessionCalls)
            assertFalse(gapMode, trackedCoordinator.isScopedRoundActive())

            // Subsequent clean round must succeed normally
            wallNowMs += 1_000L
            elapsedNowMs += 1_000L
            WeChatIsolationController.engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = customerTitle,
                expectedStableContactId = customerWxid,
                nowMs = wallNowMs,
            )
            assertEquals(VerifyTapDispatchOutcome.HANDLED, trackedCoordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
            val nextReq = lastLaunchedReq!!
            assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(nextReq.promptSeq, nextReq.promptNonce, nextReq.flowId, nextReq.epoch, subId, bindingVer))
            WeChatIsolationController.onScopedConsentForegroundEvent(
                ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
                ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
            )
            val nextHandle = WeChatIsolationController.completeScopedConsentPromptResult(
                nextReq.promptSeq, nextReq.promptNonce, nextReq.flowId, nextReq.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
                notifyListener = false,
            )
            trackedCoordinator.onScopedConsentResult(testScope, nextHandle)
            withTimeout(3_000) {
                while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                    trackedCoordinator.isStepInFlight()
                ) {
                    kotlinx.coroutines.delay(10)
                }
            }
            assertTrue(gapMode, trackedCoordinator.isScopedRoundActive())
            assertTrue(gapMode, fgStates.last())
            assertEquals(gapMode, 1, recognizerCalls)
            assertEquals(gapMode, 1, backends.last().attachCount)
            assertEquals(gapMode, 0, backends.last().releasedCount)

            trackedCoordinator.cancelOrInvalidate()
            assertFalse(gapMode, trackedCoordinator.isScopedRoundActive())
            assertFalse(gapMode, fgStates.last())
            assertTrue(gapMode, verifiedEvents.none { it.eventPayload != null })
            verifiedEvents.clear()
        }

        runGapScenario("after_validate")
        runGapScenario("during_fg")
        runGapScenario("during_config")
        runGapScenario("during_create")
    }

    @Test
    fun strictAwaitingPromptRejectsBeforeResultCancelRebuiltCoordinatorAndPromptLaunchCancellation() = runBlocking {
        val settings = baseSettings()
        val verifiedEvents = mutableListOf<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { verifiedEvents += it }

        // 1. Emergency stop BEFORE system consent result arrives -> valid handle delivered later MUST be ignored
        //    (no foreground true, no projection, no frames, no events) and next handleVerifyTap round succeeds!
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
        var wallNowMs = 10_000_000L
        var elapsedNowMs = 16_000_000L
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = wallNowMs,
        )
        val a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
        val backends = mutableListOf<FakeBackend>()
        val fgStates = mutableListOf<Boolean>()
        var createCalls = 0
        var recognizerCalls = 0
        var lastLaunchedReq: ScopedConsentRequest? = null

        fun buildCoordinator() = ScopedCustomerVerificationCoordinator(
            controller = WeChatIsolationController,
            wallClockMs = { wallNowMs },
            monotonicMs = { elapsedNowMs },
            apiLevelProvider = { 34 },
            settingsProvider = { settings },
            a11yProvider = { a11ySnap },
            launchScopedConsentActivity = { req -> lastLaunchedReq = req },
            createCaptureSession = { grant, cfg ->
                createCalls++
                ScopedOcrCaptureSession(
                    config = cfg,
                    promptEvidence = grant.evidence,
                    isDeviceLocked = { false },
                    clockMs = { elapsedNowMs },
                    nanoClock = { elapsedNowMs * 1_000_000L },
                    backendFactory = { cb ->
                        FakeBackend(cb).apply {
                            triggerVisibilityOnAttach = true
                            repeat(2) { scripted.addLast(false to meTabBlocks()) }
                        }.also { backends += it }
                    },
                    frameRecognizer = { _, _ ->
                        recognizerCalls++
                        meTabBlocks()
                    },
                )
            },
            buildSessionConfig = { grant ->
                com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                    flowId = grant.evidence.flowId,
                    epoch = grant.evidence.epoch,
                    subscriptionId = grant.evidence.subscriptionId,
                    bindingVersion = grant.evidence.bindingVersion,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 420,
                )
            },
            setMediaProjectionForeground = { enabled, _ -> fgStates += enabled },
            onUiReceipt = { _, _, _, _, _ -> },
            sleepMs = { ms -> elapsedNowMs += ms },
            transitionWaitTimeoutMs = 100L,
            transitionSettleMs = 0L,
            transitionPollMs = 5L,
        )

        val coordinator = buildCoordinator()
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        val req1 = lastLaunchedReq!!
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req1.promptSeq, req1.promptNonce, req1.flowId, req1.epoch, subId, bindingVer))
        WeChatIsolationController.onScopedConsentForegroundEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val validStaleHandle = WeChatIsolationController.completeScopedConsentPromptResult(
            req1.promptSeq, req1.promptNonce, req1.flowId, req1.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
            notifyListener = false,
        )

        // Cancel BEFORE onScopedConsentResult arrives, then deliver validStaleHandle
        coordinator.cancelOrInvalidate()
        val fgCountAfterCancel = fgStates.size
        coordinator.onScopedConsentResult(testScope, validStaleHandle)
        kotlinx.coroutines.delay(40)
        assertFalse(coordinator.isScopedRoundActive())
        assertFalse(coordinator.isStepInFlight())
        assertEquals(0, createCalls)
        assertEquals(0, recognizerCalls)
        assertTrue(backends.isEmpty())
        assertEquals(fgCountAfterCancel, fgStates.size)
        assertTrue(true !in fgStates)
        assertTrue(verifiedEvents.none { it.eventPayload != null })

        // 2. Service rebuild (new coordinator instance without handleVerifyTap call) MUST ignore an orphaned controller prompt handle!
        wallNowMs += 1_000L
        elapsedNowMs += 1_000L
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = wallNowMs,
        )
        val orphanMeta = WeChatIsolationController.engine.currentPendingVerificationFlowMeta(wallNowMs)!!
        val orphanEp = WeChatIsolationController.engine.currentContactVerificationEpoch()
        val (orphanReq, _) = WeChatIsolationController.beginScopedConsentPrompt(orphanMeta.flowId, orphanEp, subId, bindingVer, apiLevel = 34, deviceId = deviceId)
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(orphanReq!!.promptSeq, orphanReq.promptNonce, orphanReq.flowId, orphanReq.epoch, subId, bindingVer))
        WeChatIsolationController.onScopedConsentForegroundEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val orphanHandle = WeChatIsolationController.completeScopedConsentPromptResult(
            orphanReq.promptSeq, orphanReq.promptNonce, orphanReq.flowId, orphanReq.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
            notifyListener = false,
        )
        val rebuiltCoordinator = buildCoordinator()
        rebuiltCoordinator.onScopedConsentResult(testScope, orphanHandle)
        kotlinx.coroutines.delay(30)
        assertFalse(rebuiltCoordinator.isScopedRoundActive())
        assertEquals(0, createCalls)
        assertEquals(0, recognizerCalls)
        assertTrue(true !in fgStates)

        // 3. Cancellation inside launchScopedConsentActivity (old prompt cleanup) must not break or revoke a subsequent handleVerifyTap round
        var cancelledOnceInLaunch = false
        lateinit var launchRaceCoordinator: ScopedCustomerVerificationCoordinator
        launchRaceCoordinator = ScopedCustomerVerificationCoordinator(
            controller = WeChatIsolationController,
            wallClockMs = { wallNowMs },
            monotonicMs = { elapsedNowMs },
            apiLevelProvider = { 34 },
            settingsProvider = { settings },
            a11yProvider = { a11ySnap },
            launchScopedConsentActivity = { req ->
                lastLaunchedReq = req
                if (!cancelledOnceInLaunch) {
                    cancelledOnceInLaunch = true
                    launchRaceCoordinator.cancelOrInvalidate()
                    throw RuntimeException("simulated cancelled activity launch")
                }
            },
            createCaptureSession = { grant, cfg ->
                createCalls++
                ScopedOcrCaptureSession(
                    config = cfg,
                    promptEvidence = grant.evidence,
                    isDeviceLocked = { false },
                    clockMs = { elapsedNowMs },
                    nanoClock = { elapsedNowMs * 1_000_000L },
                    backendFactory = { cb ->
                        FakeBackend(cb).apply {
                            triggerVisibilityOnAttach = true
                            repeat(2) { scripted.addLast(false to meTabBlocks()) }
                        }.also { backends += it }
                    },
                    frameRecognizer = { _, _ ->
                        recognizerCalls++
                        meTabBlocks()
                    },
                )
            },
            buildSessionConfig = { grant ->
                com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                    flowId = grant.evidence.flowId,
                    epoch = grant.evidence.epoch,
                    subscriptionId = grant.evidence.subscriptionId,
                    bindingVersion = grant.evidence.bindingVersion,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 420,
                )
            },
            setMediaProjectionForeground = { enabled, _ -> fgStates += enabled },
            onUiReceipt = { _, _, _, _, _ -> },
            sleepMs = { ms -> elapsedNowMs += ms },
            transitionWaitTimeoutMs = 100L,
            transitionSettleMs = 0L,
            transitionPollMs = 5L,
        )
        assertEquals(VerifyTapDispatchOutcome.HANDLED, launchRaceCoordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        val cancelledReq = lastLaunchedReq!!
        assertFalse(WeChatIsolationController.scopedConsentManager.hasAnyPendingPrompt())
        assertFalse(launchRaceCoordinator.isScopedRoundActive())

        // Now next handleVerifyTap round authorizes & completes Step 1 normally!
        wallNowMs += 1_000L
        elapsedNowMs += 1_000L
        assertEquals(VerifyTapDispatchOutcome.HANDLED, launchRaceCoordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        val freshReq = lastLaunchedReq!!
        assertTrue(freshReq.promptSeq > cancelledReq.promptSeq)
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(freshReq.promptSeq, freshReq.promptNonce, freshReq.flowId, freshReq.epoch, subId, bindingVer))
        WeChatIsolationController.onScopedConsentForegroundEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val freshHandle = WeChatIsolationController.completeScopedConsentPromptResult(
            freshReq.promptSeq, freshReq.promptNonce, freshReq.flowId, freshReq.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
            notifyListener = false,
        )
        launchRaceCoordinator.onScopedConsentResult(testScope, freshHandle)
        withTimeout(3_000) {
            while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                launchRaceCoordinator.isStepInFlight()
            ) {
                kotlinx.coroutines.delay(10)
            }
        }
        assertTrue(launchRaceCoordinator.isScopedRoundActive())
        assertEquals(1, createCalls)
        assertEquals(1, recognizerCalls)
        assertEquals(1, backends.last().attachCount)
        assertTrue(fgStates.last())
        launchRaceCoordinator.cancelOrInvalidate()
        assertFalse(launchRaceCoordinator.isScopedRoundActive())
        assertFalse(fgStates.last())
        assertTrue(verifiedEvents.none { it.eventPayload != null })
    }

    @Test
    fun staleStep1BuildSignalsRaceAndManualStaleSignalsAndCompletedVerificationPreservation() = runBlocking {
        val settings = baseSettings()
        val verifiedEvents = java.util.concurrent.CopyOnWriteArrayList<ContactVerificationResult>()
        val part2VerifiedDone = kotlinx.coroutines.CompletableDeferred<ContactVerificationResult>()
        var activePhase = 1
        WeChatIsolationController.setContactVerificationListener { res ->
            verifiedEvents.add(res)
            if (activePhase == 2 && !res.ok) {
                part2VerifiedDone.complete(res)
            }
        }

        // Part 1: Step 1 interrupted RIGHT AFTER buildProjectionScopeSignals & BEFORE beginContinuityContactVerification
        // (via cancelOrInvalidate OR onStop) must NEVER leave CONTINUITY_VERIFICATION_ACTIVE or disturb next round!
        for (mode in listOf("cancel", "revoke")) {
            WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
            var wallNowMs = 11_000_000L
            var elapsedNowMs = 17_000_000L
            WeChatIsolationController.engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = customerTitle,
                expectedStableContactId = customerWxid,
                nowMs = wallNowMs,
            )
            val a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
            val backends = java.util.concurrent.CopyOnWriteArrayList<FakeBackend>()
            val fgStates = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
            val part1BlockedDone = kotlinx.coroutines.CompletableDeferred<Unit>()
            val roundBReadyDone = kotlinx.coroutines.CompletableDeferred<Unit>()
            var lastLaunchedReq: ScopedConsentRequest? = null
            var injectAfterSignals = false
            var injected = false
            var expectRoundBReady = false
            lateinit var coordinator: ScopedCustomerVerificationCoordinator

            coordinator = ScopedCustomerVerificationCoordinator(
                controller = WeChatIsolationController,
                wallClockMs = {
                    if (injectAfterSignals && !injected) {
                        injected = true
                        if (mode == "cancel") {
                            coordinator.cancelOrInvalidate()
                        } else {
                            backends.last().cb.onStop()
                        }
                    }
                    wallNowMs
                },
                monotonicMs = { elapsedNowMs },
                apiLevelProvider = { 34 },
                settingsProvider = { settings },
                a11yProvider = { a11ySnap },
                launchScopedConsentActivity = { req -> lastLaunchedReq = req },
                createCaptureSession = { grant, cfg ->
                    ScopedOcrCaptureSession(
                        config = cfg,
                        promptEvidence = grant.evidence,
                        isDeviceLocked = { false },
                        clockMs = { elapsedNowMs },
                        nanoClock = { elapsedNowMs * 1_000_000L },
                        backendFactory = { cb ->
                            FakeBackend(cb).apply {
                                triggerVisibilityOnAttach = true
                                repeat(2) { scripted.addLast(false to meTabBlocks()) }
                            }.also { backends.add(it) }
                        },
                        frameRecognizer = { _, _ ->
                            // wallClockMs() is next called right after buildProjectionScopeSignals & before beginContinuityContactVerification
                            injectAfterSignals = true
                            meTabBlocks()
                        },
                    )
                },
                buildSessionConfig = { grant ->
                    com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                        flowId = grant.evidence.flowId,
                        epoch = grant.evidence.epoch,
                        subscriptionId = grant.evidence.subscriptionId,
                        bindingVersion = grant.evidence.bindingVersion,
                        widthPx = 1080,
                        heightPx = 2400,
                        densityDpi = 420,
                    )
                },
                setMediaProjectionForeground = { enabled, _ -> fgStates.add(enabled) },
                onUiReceipt = { _, _, step, _, _ ->
                    if (injected && !expectRoundBReady && step == "blocked") {
                        part1BlockedDone.complete(Unit)
                    } else if (expectRoundBReady && step == "need_private_chat") {
                        roundBReadyDone.complete(Unit)
                    }
                },
                sleepMs = { ms -> elapsedNowMs += ms },
                transitionWaitTimeoutMs = 100L,
                transitionSettleMs = 0L,
                transitionPollMs = 5L,
            )

            assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
            val req = lastLaunchedReq!!
            assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer))
            WeChatIsolationController.onScopedConsentForegroundEvent(
                ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
                ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
            )
            val handle = WeChatIsolationController.completeScopedConsentPromptResult(
                req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
                notifyListener = false,
            )
            coordinator.onScopedConsentResult(testScope, handle)
            withTimeout(3_000) {
                part1BlockedDone.await()
                while (!injected || coordinator.isScopedRoundActive() || coordinator.isStepInFlight() || fgStates.lastOrNull() == true) {
                    kotlinx.coroutines.yield()
                }
            }

            assertFalse(mode, coordinator.isScopedRoundActive())
            assertFalse(mode, coordinator.isStepInFlight())
            assertFalse(mode, WeChatIsolationController.engine.hasActiveContinuityVerification())
            assertEquals(mode, 1, backends.last().releasedCount)
            assertFalse(mode, fgStates.last())
            assertTrue(mode, verifiedEvents.none { it.eventPayload != null })
            // Engine must NOT be wedged with CONTINUITY_VERIFICATION_ACTIVE!
            assertTrue(
                mode,
                WeChatIsolationController.engine.onWindowObservation(
                    com.touchlink.android.wechat.WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        activity = "com.tencent.mm.ui.LauncherUI",
                        windowId = 101,
                        visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, isFocused = true, isActive = true, rootReadable = true)),
                        osWindowUserMatchPrimary = true,
                        nowMs = wallNowMs + 50L,
                    )
                ).allowed,
            )

            // Subsequent fresh round B completes Step 1 cleanly without interference
            injectAfterSignals = false
            expectRoundBReady = true
            wallNowMs += 500L
            elapsedNowMs += 500L
            assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
            val reqB = lastLaunchedReq!!
            assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(reqB.promptSeq, reqB.promptNonce, reqB.flowId, reqB.epoch, subId, bindingVer))
            WeChatIsolationController.onScopedConsentForegroundEvent(
                ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
                ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
            )
            val handleB = WeChatIsolationController.completeScopedConsentPromptResult(
                reqB.promptSeq, reqB.promptNonce, reqB.flowId, reqB.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
                notifyListener = false,
            )
            coordinator.onScopedConsentResult(testScope, handleB)
            withTimeout(3_000) {
                roundBReadyDone.await()
                while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                    coordinator.isStepInFlight()
                ) {
                    kotlinx.coroutines.yield()
                }
            }
            assertTrue(mode, coordinator.isScopedRoundActive())
            assertTrue(mode, fgStates.last())
            coordinator.cancelOrInvalidate()
            verifiedEvents.clear()
        }

        // Part 2: Manual Step 2 must NOT consume stale/revoked signals;
        // and completed verification must NEVER be revoked by trailing session close or supersedeUnstartedPendingEpoch
        activePhase = 2
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
        var wallNowMs = 12_000_000L
        var elapsedNowMs = 18_000_000L
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = wallNowMs,
        )
        val a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
        val backends = java.util.concurrent.CopyOnWriteArrayList<FakeBackend>()
        val fgStates = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val part2Step1ReadyDone = kotlinx.coroutines.CompletableDeferred<Unit>()
        val part2BlockedDone = kotlinx.coroutines.CompletableDeferred<Unit>()
        var lastLaunchedReq: ScopedConsentRequest? = null
        var ocrStep = 0
        var revokeManualAtCommit = false
        var manualRevoked = false
        lateinit var coordinator: ScopedCustomerVerificationCoordinator

        coordinator = ScopedCustomerVerificationCoordinator(
            controller = WeChatIsolationController,
            wallClockMs = {
                if (revokeManualAtCommit && !manualRevoked) {
                    manualRevoked = true
                    backends.last().cb.onStop()
                }
                wallNowMs
            },
            monotonicMs = { elapsedNowMs },
            apiLevelProvider = { 34 },
            settingsProvider = { settings },
            a11yProvider = { a11ySnap },
            launchScopedConsentActivity = { req -> lastLaunchedReq = req },
            createCaptureSession = { grant, cfg ->
                ScopedOcrCaptureSession(
                    config = cfg,
                    promptEvidence = grant.evidence,
                    isDeviceLocked = { false },
                    clockMs = { elapsedNowMs },
                    nanoClock = { elapsedNowMs * 1_000_000L },
                    backendFactory = { cb ->
                        FakeBackend(cb).apply {
                            triggerVisibilityOnAttach = true
                            repeat(6) { scripted.addLast(false to meTabBlocks()) }
                        }.also { backends.add(it) }
                    },
                    frameRecognizer = { _, _ ->
                        ocrStep++
                        when (ocrStep) {
                            1 -> meTabBlocks()
                            else -> {
                                revokeManualAtCommit = true
                                privateChatBlocks()
                            }
                        }
                    },
                )
            },
            buildSessionConfig = { grant ->
                com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                    flowId = grant.evidence.flowId,
                    epoch = grant.evidence.epoch,
                    subscriptionId = grant.evidence.subscriptionId,
                    bindingVersion = grant.evidence.bindingVersion,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 420,
                )
            },
            setMediaProjectionForeground = { enabled, _ -> fgStates.add(enabled) },
            onUiReceipt = { _, _, step, _, _ ->
                if (!manualRevoked && step == "need_private_chat") {
                    part2Step1ReadyDone.complete(Unit)
                } else if (manualRevoked && step == "blocked") {
                    part2BlockedDone.complete(Unit)
                }
            },
            sleepMs = { ms -> elapsedNowMs += ms },
            transitionWaitTimeoutMs = 100L,
            transitionSettleMs = 0L,
            transitionPollMs = 5L,
        )

        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        val rManual = lastLaunchedReq!!
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(rManual.promptSeq, rManual.promptNonce, rManual.flowId, rManual.epoch, subId, bindingVer))
        WeChatIsolationController.onScopedConsentForegroundEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val hManual = WeChatIsolationController.completeScopedConsentPromptResult(
            rManual.promptSeq, rManual.promptNonce, rManual.flowId, rManual.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
            notifyListener = false,
        )
        coordinator.onScopedConsentResult(testScope, hManual)
        withTimeout(3_000) {
            part2Step1ReadyDone.await()
            while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                coordinator.isStepInFlight()
            ) {
                kotlinx.coroutines.yield()
            }
        }
        // Step 2 revoked right after buildProjectionScopeSignals -> must NOT consume stale signals into stepContinuityContactVerification!
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        withTimeout(3_000) {
            part2VerifiedDone.await()
            part2BlockedDone.await()
            while (!manualRevoked || coordinator.isScopedRoundActive() || coordinator.isStepInFlight() || fgStates.lastOrNull() == true) {
                kotlinx.coroutines.yield()
            }
        }
        assertFalse(coordinator.isScopedRoundActive())
        assertFalse(WeChatIsolationController.engine.hasActiveContinuityVerification())
        assertEquals(1, backends.last().releasedCount)
        assertFalse(fgStates.last())
        assertTrue(verifiedEvents.none { it.eventPayload != null })
    }

    @Test
    fun leavingWeChatForMainActivityOrNonWeChatOrRiskReleasesIdleSessionAndAllowsRestartWithoutFalseTriggers() = runBlocking {
        val managedMutex = WeChatIsolationController.javaClass
            .getDeclaredField("managedLock")
            .apply { isAccessible = true }
            .get(WeChatIsolationController)!!
        val settings = baseSettings()
        val verifiedEvents = mutableListOf<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { verifiedEvents += it }

        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
        var wallNowMs = 13_000_000L
        var elapsedNowMs = 19_000_000L
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = wallNowMs,
        )

        var a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
        val backends = mutableListOf<FakeBackend>()
        val fgStates = mutableListOf<Boolean>()
        val uiReceipts = mutableListOf<Pair<String, String>>()
        val invalidations = mutableListOf<Pair<String, Boolean>>()
        val createdSessions = mutableListOf<ScopedOcrCaptureSession>()
        var lastLaunchedReq: ScopedConsentRequest? = null
        var ocrBlocksOverride: List<OcrLineBlock> = meTabBlocks()
        var captureCounter = 0

        val coordinator = ScopedCustomerVerificationCoordinator(
            controller = WeChatIsolationController,
            wallClockMs = { wallNowMs },
            monotonicMs = { elapsedNowMs },
            apiLevelProvider = { 34 },
            settingsProvider = { settings },
            a11yProvider = { a11ySnap },
            launchScopedConsentActivity = { req -> lastLaunchedReq = req },
            createCaptureSession = { grant, cfg ->
                ScopedOcrCaptureSession(
                    config = cfg,
                    promptEvidence = grant.evidence,
                    isDeviceLocked = { !a11ySnap.unlocked },
                    clockMs = { elapsedNowMs },
                    nanoClock = { elapsedNowMs * 1_000_000L },
                    backendFactory = { cb ->
                        FakeBackend(cb).apply {
                            triggerVisibilityOnAttach = true
                            repeat(8) { scripted.addLast(false to ocrBlocksOverride) }
                        }.also { backends += it }
                    },
                    frameRecognizer = { _, _ ->
                        captureCounter++
                        ocrBlocksOverride
                    },
                ).also { createdSessions += it }
            },
            buildSessionConfig = { grant ->
                com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                    flowId = grant.evidence.flowId,
                    epoch = grant.evidence.epoch,
                    subscriptionId = grant.evidence.subscriptionId,
                    bindingVersion = grant.evidence.bindingVersion,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 420,
                )
            },
            setMediaProjectionForeground = { enabled, _ -> fgStates += enabled },
            onUiReceipt = { _, _, step, code, _ -> uiReceipts += (step to code) },
            sleepMs = { ms -> elapsedNowMs += ms },
            transitionWaitTimeoutMs = 200L,
            transitionSettleMs = 0L,
            transitionPollMs = 5L,
        )
        WeChatIsolationController.setScopedContinuityInvalidationListener { code, reason ->
            invalidations += (code to Thread.holdsLock(managedMutex))
            coordinator.onControllerInvalidated(code, reason)
        }
        WeChatIsolationController.setScopedCaptureActiveProbe {
            coordinator.isCaptureStartedVolatile()
        }

        // 1. Before authorization starts ("未开始授权"): MainActivity / non-WeChat foreground MUST NOT disrupt pending flow or emit noise
        assertFalse(WeChatIsolationController.onLocalAppActivityForeground("com.touchlink.android.MainActivity"))
        assertFalse(coordinator.isScopedRoundActive())
        assertTrue(invalidations.isEmpty())
        assertTrue(uiReceipts.isEmpty())
        assertNotNull(WeChatIsolationController.engine.currentPendingVerificationFlowMeta(wallNowMs))
        assertTrue(coordinator.shouldHandleVerifyTap(needsOcr = true, isWeChatPkg = true))

        // 2. Complete Step 1 -> waiting idle for next tap -> MainActivity resumes EVEN WITHOUT A11Y EVENT!
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        val req1 = lastLaunchedReq!!
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req1.promptSeq, req1.promptNonce, req1.flowId, req1.epoch, subId, bindingVer))
        WeChatIsolationController.onScopedConsentForegroundEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val handle1 = WeChatIsolationController.completeScopedConsentPromptResult(
            req1.promptSeq, req1.promptNonce, req1.flowId, req1.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
            notifyListener = false,
        )
        // False-positive guard during initial SystemUI return exit: must NOT abort
        assertFalse(
            WeChatIsolationController.onLocalAppActivityForeground(
                com.touchlink.android.wechat.OneShotOcrConsentActivity::class.java.name
            )
        )
        coordinator.onScopedConsentResult(testScope, handle1)
        withTimeout(3_000) {
            while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                coordinator.isStepInFlight()
            ) {
                kotlinx.coroutines.delay(10)
            }
        }
        val firstSession = createdSessions.last()
        assertTrue(coordinator.isScopedRoundActive())
        assertTrue(fgStates.last())
        assertEquals(0, backends.last().releasedCount)

        // Own floating overlay & normal in-WeChat transition must NOT falsely interrupt!
        assertFalse(WeChatIsolationController.onLocalAppActivityForeground("com.touchlink.android.overlay.FloatingBallController"))
        val normalInWeChatInput = com.touchlink.android.wechat.WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.chatting.ChattingUI",
            windowId = 101,
            visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, isFocused = true, isActive = true, rootReadable = true)),
            osWindowUserMatchPrimary = true,
            nowMs = wallNowMs + 50L,
        )
        val normalInWeChatDec = WeChatIsolationController.engine.onWindowObservation(normalInWeChatInput)
        WeChatIsolationController.onWeChatWindowEvaluated(normalInWeChatInput, normalInWeChatDec, wsOnline = true, screenUnlocked = true)
        assertTrue(coordinator.isScopedRoundActive())
        assertEquals(0, backends.last().releasedCount)
        assertTrue(fgStates.last())

        // Now user actively switches to TouchLink MainActivity (local foreground, zero A11y event!)
        assertTrue(WeChatIsolationController.onLocalAppActivityForeground("com.touchlink.android.MainActivity"))
        assertEquals(listOf("NOT_IN_WECHAT" to false), invalidations)
        assertFalse(coordinator.isScopedRoundActive())
        assertFalse(coordinator.hasActiveCaptureSession())
        assertFalse(coordinator.isCaptureStartedVolatile())
        assertFalse(fgStates.last())
        assertEquals(1, backends.last().releasedCount)
        assertFalse(WeChatIsolationController.engine.hasActiveContinuityVerification())
        assertFalse(WeChatIsolationController.scopedConsentManager.hasAnyPendingPrompt())
        assertFalse(firstSession.isActive())
        assertEquals("blocked" to "NOT_IN_WECHAT", uiReceipts.last())
        assertTrue(verifiedEvents.none { it.eventPayload != null })

        // Cannot replay old consent handle or re-read old closed frame!
        val captureBeforeReplay = captureCounter
        coordinator.onScopedConsentResult(testScope, handle1)
        kotlinx.coroutines.delay(20)
        assertEquals(captureBeforeReplay, captureCounter)
        assertFalse(coordinator.isScopedRoundActive())
        val threwClosed = runCatching { firstSession.captureAndRecognizeStep() }.isFailure
        assertTrue(threwClosed)

        // 3. Restart cleanly after leaving -> test confirmed non-WeChat & Clone risk interruption via A11y evaluation
        for (riskKind in listOf("other_app", "clone_b", "chooser")) {
            invalidations.clear()
            uiReceipts.clear()
            wallNowMs += 1_000L
            elapsedNowMs += 1_000L
            val returnPrimaryInput = com.touchlink.android.wechat.WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.LauncherUI",
                windowId = 101,
                visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, isFocused = true, isActive = true, rootReadable = true)),
                osWindowUserMatchPrimary = true,
                nowMs = wallNowMs,
            )
            val returnPrimaryDec = WeChatIsolationController.engine.onWindowObservation(returnPrimaryInput)
            WeChatIsolationController.onWeChatWindowEvaluated(returnPrimaryInput, returnPrimaryDec, wsOnline = true, screenUnlocked = true)
            ocrBlocksOverride = meTabBlocks()
            a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
            assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
            val rRisk = lastLaunchedReq!!
            assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(rRisk.promptSeq, rRisk.promptNonce, rRisk.flowId, rRisk.epoch, subId, bindingVer))
            WeChatIsolationController.onScopedConsentForegroundEvent(
                ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
                ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
            )
            val hRisk = WeChatIsolationController.completeScopedConsentPromptResult(
                rRisk.promptSeq, rRisk.promptNonce, rRisk.flowId, rRisk.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
                notifyListener = false,
            )
            coordinator.onScopedConsentResult(testScope, hRisk)
            withTimeout(3_000) {
                while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                    coordinator.isStepInFlight()
                ) {
                    kotlinx.coroutines.delay(10)
                }
            }
            val riskInput = when (riskKind) {
                "other_app" -> com.touchlink.android.wechat.WindowObservationInput(
                    pkg = "com.android.settings",
                    activity = "com.android.settings.Settings",
                    windowId = 505,
                    visibleWindows = listOf(VisibleWindowMeta(pkg = "com.android.settings", windowId = 505, isFocused = true, isActive = true, rootReadable = true)),
                    nowMs = wallNowMs + 100L,
                )
                "clone_b" -> com.touchlink.android.wechat.WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowId = 202,
                    visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 202, isFocused = true, isActive = true, rootReadable = true, osWindowUserMatchPrimary = false)),
                    osWindowUserMatchPrimary = false,
                    nowMs = wallNowMs + 100L,
                )
                else -> com.touchlink.android.wechat.WindowObservationInput(
                    pkg = "android",
                    activity = "com.android.internal.app.ResolverActivity",
                    windowId = 303,
                    windowTitle = "选择分身微信",
                    nodes = listOf(
                        com.touchlink.android.a11y.UiNodeSummary(id = 1, cls = "android.widget.TextView", res = "", text = "选择分身", desc = "", bounds = intArrayOf(0, 0, 100, 50), flags = emptyList()),
                        com.touchlink.android.a11y.UiNodeSummary(id = 2, cls = "android.widget.TextView", res = "", text = "微信分身", desc = "", bounds = intArrayOf(0, 60, 100, 120), flags = listOf("clickable")),
                    ),
                    visibleWindows = listOf(VisibleWindowMeta(pkg = "android", windowId = 303, windowTitle = "选择分身微信", isFocused = true, isActive = true, rootReadable = true)),
                    nowMs = wallNowMs + 100L,
                )
            }
            val riskDec = WeChatIsolationController.engine.onWindowObservation(riskInput)
            WeChatIsolationController.onWeChatWindowEvaluated(riskInput, riskDec, wsOnline = true, screenUnlocked = true)
            assertEquals(riskKind, 1, invalidations.size)
            assertFalse(riskKind, invalidations.single().second)
            assertFalse(riskKind, coordinator.isScopedRoundActive())
            assertFalse(riskKind, fgStates.last())
            assertEquals(riskKind, 1, backends.last().releasedCount)
            assertFalse(riskKind, WeChatIsolationController.engine.hasActiveContinuityVerification())
        }

        // 4. Restart & complete full 6-step verification normally (plus stale leave callback must NOT disturb new round)!
        invalidations.clear()
        uiReceipts.clear()
        verifiedEvents.clear()
        wallNowMs += 1_000L
        elapsedNowMs += 1_000L
        val restartPrimaryInput = com.touchlink.android.wechat.WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.LauncherUI",
            windowId = 101,
            visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, isFocused = true, isActive = true, rootReadable = true)),
            osWindowUserMatchPrimary = true,
            nowMs = wallNowMs,
        )
        val restartPrimaryDec = WeChatIsolationController.engine.onWindowObservation(restartPrimaryInput)
        WeChatIsolationController.onWeChatWindowEvaluated(restartPrimaryInput, restartPrimaryDec, wsOnline = true, screenUnlocked = true)
        a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
        ocrBlocksOverride = meTabBlocks()
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        val reqFull = lastLaunchedReq!!
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(reqFull.promptSeq, reqFull.promptNonce, reqFull.flowId, reqFull.epoch, subId, bindingVer))
        WeChatIsolationController.onScopedConsentForegroundEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val handleFull = WeChatIsolationController.completeScopedConsentPromptResult(
            reqFull.promptSeq, reqFull.promptNonce, reqFull.flowId, reqFull.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
            notifyListener = false,
        )
        coordinator.onScopedConsentResult(testScope, handleFull)
        withTimeout(3_000) {
            while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                coordinator.isStepInFlight()
            ) {
                kotlinx.coroutines.delay(10)
            }
        }
        // Stale NOT_IN_WECHAT callback delivered while new healthy round is active must NOT disturb it!
        coordinator.onControllerInvalidated("NOT_IN_WECHAT", "stale leave")
        assertTrue(coordinator.isScopedRoundActive())
        assertEquals(0, backends.last().releasedCount)

        // Advance steps 2..6 to completion
        suspend fun advanceStep(stageTarget: ContinuityProofStage?, blocks: List<OcrLineBlock>, winId: Int, act: String) {
            wallNowMs += 200L; elapsedNowMs += 200L
            a11ySnap = cleanPrecondition(windowId = winId, activity = act)
            ocrBlocksOverride = blocks
            assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
            withTimeout(3_000) {
                if (stageTarget != null) {
                    while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != stageTarget ||
                        coordinator.isStepInFlight()
                    ) {
                        kotlinx.coroutines.delay(10)
                    }
                } else {
                    while (coordinator.isScopedRoundActive() || coordinator.isStepInFlight()) {
                        kotlinx.coroutines.delay(10)
                    }
                }
            }
        }
        advanceStep(ContinuityProofStage.NEED_CHAT_INFO, privateChatBlocks(), 101, "com.tencent.mm.ui.LauncherUI")
        advanceStep(ContinuityProofStage.NEED_CONTACT_PROFILE, singleChatInfoBlocks(), 102, "com.tencent.mm.ui.chatting.SingleChatInfoUI")
        advanceStep(ContinuityProofStage.NEED_RETURN_CHAT_INFO, contactProfileBlocks(), 103, "com.tencent.mm.plugin.profile.ui.ContactInfoUI")
        advanceStep(ContinuityProofStage.NEED_RETURN_PRIVATE_CHAT, singleChatInfoBlocks(), 102, "com.tencent.mm.ui.chatting.SingleChatInfoUI")
        advanceStep(null, privateChatBlocks(), 101, "com.tencent.mm.ui.LauncherUI")

        val verifiedRes = verifiedEvents.single()
        assertTrue(verifiedRes.ok)
        assertEquals(1, backends.last().releasedCount)
        assertFalse(fgStates.last())
        assertFalse(coordinator.isScopedRoundActive())
        assertTrue(verifiedRes.eventPayload != null)
        val confirmedAck = WeChatIsolationController.engine.confirmServerContactVerification(
            localVerificationId = verifiedRes.session!!.verificationId,
            serverVerificationId = "sv_leave_ack_1",
            subscriptionId = subId,
            bindingVersion = bindingVer,
            nowMs = wallNowMs + 20L,
        )
        assertNotNull(confirmedAck)

        // MainActivity foreground AFTER verification completed + server ACK (both local resume AND actual A11y event path!)
        // MUST preserve verifiedContactSession & ACK, including duplicate/late events!
        WeChatIsolationController.onLocalAppActivityForeground("com.touchlink.android.MainActivity")
        assertNotNull(WeChatIsolationController.engine.getActiveVerifiedContact(wallNowMs + 50L))
        repeat(2) {
            AgentAccessibilityService.dispatchOwnPackageWindowStateChanged(
                cls = "com.touchlink.android.MainActivity",
                windowId = 901 + it,
                nowMs = wallNowMs + 60L + it,
                visibleMetasProvider = { emptyList() },
            )
            val preserved = WeChatIsolationController.engine.getActiveVerifiedContact(wallNowMs + 70L + it)
            assertNotNull("Duplicate/late A11y OWN_PACKAGE MainActivity event must preserve ACKed session", preserved)
            assertEquals("sv_leave_ack_1", preserved!!.serverVerificationId)
        }

        // Subsequent in-app account switch or pre-send recheck MUST still block after ACK + MainActivity return!
        val switchInput = com.touchlink.android.wechat.WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.plugin.setting.ui.setting.SettingsSwitchAccountUI",
            windowId = 101,
            visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, isFocused = true, isActive = true, rootReadable = true)),
            nowMs = wallNowMs + 80L,
        )
        val switchDecision = WeChatIsolationController.engine.onWindowObservation(switchInput)
        assertFalse(switchDecision.allowed)
        assertEquals("IN_APP_ACCOUNT_SWITCH_UI", switchDecision.errorCode)
        assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(wallNowMs + 90L))
        val preSendBlocked = com.touchlink.android.wechat.WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = privateChatBlocks(),
            targetCustomerName = customerTitle,
            guardDecision = switchDecision,
            expectedWechatId = primaryWxid,
            visibleWindows = switchInput.visibleWindows,
            bindingSnapshot = com.touchlink.android.wechat.WeChatBindingSnapshot(
                subscriptionId = subId,
                bindingVersion = bindingVer,
                managedProfileActive = true,
            ),
        )
        assertFalse(preSendBlocked.ok)
        assertEquals("IN_APP_ACCOUNT_SWITCHED", preSendBlocked.errorCode)

        // Original single-shot OCR consent path remains intact (clean primary WeChat -> suspend -> consent activity -> MainActivity)!
        val resetSettings = baseSettings(ver = bindingVer + 1)
        WeChatIsolationController.applyManagedProfile(managedProfile(ver = bindingVer + 1), resetSettings)
        WeChatIsolationController.engine.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.LauncherUI",
            windowId = 101,
            nowMs = wallNowMs + 100L,
            visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, isFocused = true, isActive = true, rootReadable = true)),
        )
        WeChatIsolationController.engine.beginOcrConsentSuspension(
            expectedWindowId = 101,
            nowMs = wallNowMs + 110L,
        )
        assertTrue(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(wallNowMs + 111L))
        AgentAccessibilityService.dispatchOwnPackageWindowStateChanged(
            cls = com.touchlink.android.wechat.WeChatInAppAccountDetector.ONE_SHOT_OCR_CONSENT_ACTIVITY,
            windowId = 777,
            nowMs = wallNowMs + 115L,
            visibleMetasProvider = { listOf(VisibleWindowMeta(pkg = "com.touchlink.android", windowId = 777, isFocused = true, isActive = true, rootReadable = true)) },
        )
        assertTrue(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(wallNowMs + 116L))
        AgentAccessibilityService.dispatchOwnPackageWindowStateChanged(
            cls = "com.touchlink.android.MainActivity",
            windowId = 778,
            nowMs = wallNowMs + 120L,
            visibleMetasProvider = { listOf(VisibleWindowMeta(pkg = "com.touchlink.android", windowId = 778, isFocused = true, isActive = true, rootReadable = true)) },
        )
        assertFalse(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(wallNowMs + 121L))
    }

    @Test
    fun a11yOwnMainActivityEventInterruptsActiveIdleScopedRoundAndScreenLockClearsVerifiedSession() = runBlocking {
        val settings = baseSettings()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
        var wallNowMs = 17_000_000L
        var elapsedNowMs = 23_000_000L
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = wallNowMs,
        )
        val a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
        val backends = mutableListOf<FakeBackend>()
        val fgStates = mutableListOf<Boolean>()
        val invalidations = mutableListOf<String>()
        var lastLaunchedReq: ScopedConsentRequest? = null
        val coordinator = ScopedCustomerVerificationCoordinator(
            controller = WeChatIsolationController,
            wallClockMs = { wallNowMs },
            monotonicMs = { elapsedNowMs },
            apiLevelProvider = { 34 },
            settingsProvider = { settings },
            a11yProvider = { a11ySnap },
            launchScopedConsentActivity = { req -> lastLaunchedReq = req },
            createCaptureSession = { grant, cfg ->
                ScopedOcrCaptureSession(
                    config = cfg,
                    promptEvidence = grant.evidence,
                    isDeviceLocked = { !a11ySnap.unlocked },
                    clockMs = { elapsedNowMs },
                    nanoClock = { elapsedNowMs * 1_000_000L },
                    backendFactory = { cb ->
                        FakeBackend(cb).apply {
                            triggerVisibilityOnAttach = true
                            repeat(3) { scripted.addLast(false to meTabBlocks()) }
                        }.also { backends += it }
                    },
                    frameRecognizer = { _, _ -> meTabBlocks() },
                )
            },
            buildSessionConfig = { grant ->
                com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                    flowId = grant.evidence.flowId,
                    epoch = grant.evidence.epoch,
                    subscriptionId = grant.evidence.subscriptionId,
                    bindingVersion = grant.evidence.bindingVersion,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 420,
                )
            },
            setMediaProjectionForeground = { enabled, _ -> fgStates += enabled },
            onUiReceipt = { _, _, _, _, _ -> },
            sleepMs = { ms -> elapsedNowMs += ms },
            transitionWaitTimeoutMs = 100L,
            transitionSettleMs = 0L,
            transitionPollMs = 5L,
        )
        WeChatIsolationController.setScopedContinuityInvalidationListener { code, reason ->
            invalidations += code
            coordinator.onControllerInvalidated(code, reason)
        }
        WeChatIsolationController.setScopedCaptureActiveProbe {
            coordinator.isCaptureStartedVolatile()
        }

        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        val req = lastLaunchedReq!!
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer))
        WeChatIsolationController.onScopedConsentForegroundEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val handle = WeChatIsolationController.completeScopedConsentPromptResult(
            req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
            notifyListener = false,
        )
        coordinator.onScopedConsentResult(testScope, handle)
        withTimeout(3_000) {
            while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                coordinator.isStepInFlight()
            ) {
                kotlinx.coroutines.delay(10)
            }
        }
        assertTrue(coordinator.isScopedRoundActive())

        // Actual A11y OWN_PACKAGE MainActivity event while idle scoped round is active MUST release immediately
        var leftHookCalled = 0
        AgentAccessibilityService.dispatchOwnPackageWindowStateChanged(
            cls = "com.touchlink.android.MainActivity",
            windowId = 999,
            nowMs = wallNowMs + 50L,
            visibleMetasProvider = { emptyList() },
            onScopedLeftForeground = { leftHookCalled++ },
        )
        assertEquals(1, leftHookCalled)
        assertEquals(listOf("NOT_IN_WECHAT"), invalidations)
        assertFalse(coordinator.isScopedRoundActive())
        assertFalse(fgStates.last())
        assertEquals(1, backends.last().releasedCount)
        assertFalse(WeChatIsolationController.engine.hasActiveContinuityVerification())

        // Screen lock / off still clears verified session even after ACK + MainActivity return!
        WeChatIsolationController.engine.onScreenLockedOrOff()
        assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(wallNowMs + 60L))
    }

    @Test
    fun scopedStep1MeRetryAndFollowupStepFailuresEmitSanitizedDiagnosticsWithoutAlteringVerdicts() = runBlocking {
        val settings = baseSettings()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
        var wallNowMs = 15_000_000L
        var elapsedNowMs = 21_000_000L
        val secretWxid = primaryWxid
        val secretCustomerWxid = customerWxid
        val secretCustomerName = customerTitle
        val secretMessage = "这是绝对禁止进日志的私聊原话1379"

        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = secretCustomerName,
            expectedStableContactId = secretCustomerWxid,
            nowMs = wallNowMs,
        )

        var a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
        val fgStates = mutableListOf<Boolean>()
        val uiReceipts = mutableListOf<Pair<String, String>>()
        val capturedLogs = mutableListOf<Pair<String, String>>()
        val launchReqs = mutableListOf<ScopedConsentRequest>()
        var ocrBlocksOverride: List<OcrLineBlock> = emptyList()

        val coordinator = ScopedCustomerVerificationCoordinator(
            controller = WeChatIsolationController,
            wallClockMs = { wallNowMs },
            monotonicMs = { elapsedNowMs },
            apiLevelProvider = { 34 },
            settingsProvider = { settings },
            a11yProvider = { a11ySnap },
            launchScopedConsentActivity = { req -> launchReqs += req },
            createCaptureSession = { grant, cfg ->
                ScopedOcrCaptureSession(
                    config = cfg,
                    promptEvidence = grant.evidence,
                    isDeviceLocked = { false },
                    clockMs = { elapsedNowMs },
                    nanoClock = { elapsedNowMs * 1_000_000L },
                    backendFactory = { cb ->
                        FakeBackend(cb).apply {
                            triggerVisibilityOnAttach = true
                            repeat(6) { scripted.addLast(false to ocrBlocksOverride) }
                        }
                    },
                    frameRecognizer = { _, _ -> ocrBlocksOverride },
                )
            },
            buildSessionConfig = { grant ->
                com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                    flowId = grant.evidence.flowId,
                    epoch = grant.evidence.epoch,
                    subscriptionId = grant.evidence.subscriptionId,
                    bindingVersion = grant.evidence.bindingVersion,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 420,
                )
            },
            setMediaProjectionForeground = { enabled, _ -> fgStates += enabled },
            onUiReceipt = { _, _, step, code, _ -> uiReceipts += (step to code) },
            onLog = { tag, msg -> capturedLogs += (tag to msg) },
            sleepMs = { ms -> elapsedNowMs += ms },
            transitionWaitTimeoutMs = 100L,
            transitionSettleMs = 0L,
            transitionPollMs = 5L,
        )

        // 1. Step 1 first frame fails Me tab due to menu bubble -> stays in NEED_PRIMARY_ME_TAB and emits VFY_DIAG
        ocrBlocksOverride = meTabBlocks().map { blk ->
            if (blk.text == "服务") blk.copy(hasBubbleContainerProof = true) else blk
        }
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        val req1 = launchReqs.last()
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req1.promptSeq, req1.promptNonce, req1.flowId, req1.epoch, subId, bindingVer))
        WeChatIsolationController.onScopedConsentForegroundEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val handle1 = WeChatIsolationController.completeScopedConsentPromptResult(
            req1.promptSeq, req1.promptNonce, req1.flowId, req1.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
            notifyListener = false,
        )
        coordinator.onScopedConsentResult(testScope, handle1)
        withTimeout(3_000) {
            while (coordinator.isStepInFlight() ||
                (com.touchlink.android.BuildConfig.DEBUG &&
                    capturedLogs.none { it.first == "VFY_DIAG" && it.second.startsWith("scoped_step1_diag") })
            ) {
                kotlinx.coroutines.delay(10)
            }
        }
        assertTrue(coordinator.isScopedRoundActive())
        assertEquals(ContinuityProofStage.NEED_PRIMARY_ME_TAB, WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage)
        val vfyStep1 = capturedLogs.last { it.first == "VFY" && it.second.startsWith("scoped_step1 ") }.second
        assertEquals("scoped_step1 ok=false stage=NEED_PRIMARY_ME_TAB code=NOT_ME_TAB_SCREEN", vfyStep1)
        if (com.touchlink.android.BuildConfig.DEBUG) {
            val step1Diag = capturedLogs.last { it.first == "VFY_DIAG" && it.second.startsWith("scoped_step1_diag ") }.second
            assertTrue(step1Diag, step1Diag.contains("me_cause=MENU_BUBBLE"))
            assertTrue(step1Diag, step1Diag.contains("bubble_zone=MENU_ROW"))
            assertTrue(step1Diag, step1Diag.contains("bubble_class=MENU_LANDMARK_MISCLASS"))
        } else {
            assertTrue(capturedLogs.none { it.first == "VFY_DIAG" })
        }

        // 2. Retry on Me tab fails due to upper account row bubble -> emits scoped_manual_step_diag in Debug, stripped in Release
        wallNowMs += 200L; elapsedNowMs += 200L
        ocrBlocksOverride = meTabBlocks().map { blk ->
            if (blk.text.startsWith("微信号")) blk.copy(hasBubbleContainerProof = true) else blk
        }
        val prevVfyCount = capturedLogs.count { it.first == "VFY" }
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        withTimeout(3_000) {
            while (coordinator.isStepInFlight() ||
                capturedLogs.count { it.first == "VFY" } <= prevVfyCount ||
                (com.touchlink.android.BuildConfig.DEBUG &&
                    capturedLogs.none { it.first == "VFY_DIAG" && it.second.startsWith("scoped_manual_step_diag") })
            ) {
                kotlinx.coroutines.delay(10)
            }
        }
        if (com.touchlink.android.BuildConfig.DEBUG) {
            val meRetryDiag = capturedLogs.last { it.first == "VFY_DIAG" && it.second.startsWith("scoped_manual_step_diag ") }.second
            assertTrue(meRetryDiag, meRetryDiag.contains("attempt=NEED_PRIMARY_ME_TAB"))
            assertTrue(meRetryDiag, meRetryDiag.contains("bubble_zone=UPPER_ACCOUNT_ROW"))
            assertTrue(meRetryDiag, meRetryDiag.contains("bubble_class=UPPER_ACCOUNT_ROW_MISCLASS"))
        } else {
            assertTrue(capturedLogs.none { it.first == "VFY_DIAG" })
        }

        // 3. Succeed Me tab retry, then fail Step 2 private chat on CHAT_ANCHOR_INSUFFICIENT (low confidence message)
        wallNowMs += 200L; elapsedNowMs += 200L
        ocrBlocksOverride = meTabBlocks()
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        withTimeout(3_000) {
            while (WeChatIsolationController.engine.currentContinuityVerificationSessionInfo()?.stage != ContinuityProofStage.NEED_PRIVATE_CHAT ||
                coordinator.isStepInFlight()
            ) {
                kotlinx.coroutines.delay(10)
            }
        }
        wallNowMs += 200L; elapsedNowMs += 200L
        ocrBlocksOverride = listOf(
            block(secretCustomerName, 50, 110, 120, 620),
            block(secretMessage, 220, 300, 100, 720, bubbleId = "b_low_1", bubbleBounds = intArrayOf(90, 210, 740, 310), bubbleContainerProof = true).copy(confidence = 0.25f),
            block("按住 说话", 890, 960, 220, 780),
        )
        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        withTimeout(3_000) {
            while (coordinator.isScopedRoundActive() || coordinator.isStepInFlight()) {
                kotlinx.coroutines.delay(10)
            }
        }
        val chatVfy = capturedLogs.last { it.first == "VFY" && it.second.startsWith("scoped_manual_step ") }.second
        assertEquals("scoped_manual_step ok=false stage=INVALIDATED code=CHAT_ANCHOR_INSUFFICIENT anchors=0", chatVfy)
        if (com.touchlink.android.BuildConfig.DEBUG) {
            val chatDiag = capturedLogs.last { it.first == "VFY_DIAG" && it.second.startsWith("scoped_manual_step_diag ") }.second
            assertTrue(chatDiag, chatDiag.contains("attempt=NEED_PRIVATE_CHAT"))
            assertTrue(chatDiag, chatDiag.contains("code=CHAT_ANCHOR_INSUFFICIENT"))
            assertTrue(chatDiag, chatDiag.contains("chat_detail=MESSAGE_LOW_CONFIDENCE"))
            assertTrue(chatDiag, chatDiag.contains("low_conf=true"))
        } else {
            assertTrue(capturedLogs.none { it.first == "VFY_DIAG" })
        }

        // 4. Verify zero leakage across all VFY & VFY_DIAG logs and UI receipts
        for ((tag, msg) in capturedLogs) {
            if (tag == "VFY" || tag == "VFY_DIAG") {
                assertFalse(msg, msg.contains(secretWxid))
                assertFalse(msg, msg.contains(secretCustomerWxid))
                assertFalse(msg, msg.contains(secretCustomerName))
                assertFalse(msg, msg.contains(secretMessage))
                assertFalse(msg, msg.contains("1379"))
            }
        }
        for ((_, code) in uiReceipts) {
            assertFalse(code.contains(secretWxid))
            assertFalse(code.contains(secretMessage))
        }
    }

    @Test
    fun deterministicQueuedCancelBeforeStartCleansFirstAndFollowupStepsWithoutLeavingBusyOrActiveScope() = runBlocking {
        val settings = baseSettings()
        val verifiedEvents = java.util.concurrent.CopyOnWriteArrayList<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { verifiedEvents += it }

        suspend fun runQueuedCancelCase(scenario: String) {
            WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
            var wallNowMs = 16_000_000L
            var elapsedNowMs = 22_000_000L
            WeChatIsolationController.engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = customerTitle,
                expectedStableContactId = customerWxid,
                nowMs = wallNowMs,
            )
            val a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
            val backends = java.util.concurrent.CopyOnWriteArrayList<FakeBackend>()
            val fgStates = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
            val uiReceipts = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
            var lastLaunchedReq: ScopedConsentRequest? = null

            val coordinator = ScopedCustomerVerificationCoordinator(
                controller = WeChatIsolationController,
                wallClockMs = { wallNowMs },
                monotonicMs = { elapsedNowMs },
                apiLevelProvider = { 34 },
                settingsProvider = { settings },
                a11yProvider = { a11ySnap },
                launchScopedConsentActivity = { req -> lastLaunchedReq = req },
                createCaptureSession = { grant, cfg ->
                    ScopedOcrCaptureSession(
                        config = cfg,
                        promptEvidence = grant.evidence,
                        isDeviceLocked = { !a11ySnap.unlocked },
                        clockMs = { elapsedNowMs },
                        nanoClock = { elapsedNowMs * 1_000_000L },
                        backendFactory = { cb ->
                            FakeBackend(cb).apply {
                                triggerVisibilityOnAttach = true
                                repeat(2) { scripted.addLast(false to meTabBlocks()) }
                            }.also { backends += it }
                        },
                        frameRecognizer = { _, _ -> meTabBlocks() },
                    )
                },
                buildSessionConfig = { grant ->
                    com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                        flowId = grant.evidence.flowId,
                        epoch = grant.evidence.epoch,
                        subscriptionId = grant.evidence.subscriptionId,
                        bindingVersion = grant.evidence.bindingVersion,
                        widthPx = 1080,
                        heightPx = 2400,
                        densityDpi = 420,
                    )
                },
                setMediaProjectionForeground = { enabled, _ -> fgStates += enabled },
                onUiReceipt = { _, _, step, code, _ -> uiReceipts += (step to code) },
                sleepMs = { ms -> elapsedNowMs += ms },
                transitionWaitTimeoutMs = 100L,
                transitionSettleMs = 0L,
                transitionPollMs = 5L,
            )

            assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
            val req = lastLaunchedReq!!
            assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer))
            WeChatIsolationController.onScopedConsentForegroundEvent(
                ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
                ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
            )
            val consentHandle = WeChatIsolationController.completeScopedConsentPromptResult(
                req.promptSeq, req.promptNonce, req.flowId, req.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
                notifyListener = false,
            )

            WeChatIsolationController.setScopedContinuityInvalidationListener { code, reason ->
                coordinator.onControllerInvalidated(code, reason)
            }
            verifiedEvents.clear()
            val waiting = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
            val controlled = CoroutineScope(
                SupervisorJob() + object : kotlinx.coroutines.CoroutineDispatcher() {
                    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                        waiting.offer(block)
                    }
                },
            )
            val isManual = scenario.startsWith("next_")
            val kind = scenario.removePrefix("next_")
            if (kind == "already") {
                controlled.cancel()
            }
            if (isManual) {
                coordinator.onScopedConsentResult(testScope, consentHandle)
                withTimeout(3_000) {
                    while (coordinator.isStepInFlight() || uiReceipts.isEmpty()) {
                        kotlinx.coroutines.delay(10)
                    }
                }
                assertTrue(scenario, coordinator.isScopedRoundActive())
                assertTrue(scenario, WeChatIsolationController.engine.hasActiveContinuityVerification())
                assertEquals(scenario, 0, backends.last().releasedCount)
                assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(controlled, a11ySnap, needsOcr = true))
            } else {
                coordinator.onScopedConsentResult(controlled, consentHandle)
            }
            if (kind != "already") {
                assertTrue("$scenario should have queued runnable", waiting.isNotEmpty())
            }

            when (kind) {
                "unbind" -> {
                    WeChatIsolationController.clearManagedProfile(settings = baseSettings(sub = "", ver = 0))
                    coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true)
                }
                "cancel" -> coordinator.cancelOrInvalidate()
                "stop" -> backends.last().cb.onStop()
                "disconnect" -> WeChatIsolationController.onAccessibilityAuthorizationLost()
                "lock" -> WeChatIsolationController.onScreenLockedOrOff()
                "scope", "already" -> if (kind == "scope") controlled.cancel()
                else -> coordinator.shutdown()
            }

            while (waiting.isNotEmpty()) {
                waiting.remove().run()
            }
            kotlinx.coroutines.delay(30)
            while (waiting.isNotEmpty()) {
                waiting.remove().run()
            }

            assertFalse("$scenario left isStepInFlight=true", coordinator.isStepInFlight())
            assertFalse("$scenario left isScopedRoundActive=true", coordinator.isScopedRoundActive())
            assertFalse("$scenario left foreground=true", fgStates.lastOrNull() != false)
            assertEquals("$scenario backend release count", 1, backends.last().releasedCount)
            assertFalse("$scenario left active continuity session", WeChatIsolationController.engine.hasActiveContinuityVerification())
            assertTrue(
                "$scenario must never emit success proof/payload",
                verifiedEvents.none { it.ok || it.eventPayload != null || it.session != null },
            )
            if (kind == "scope" || kind == "already") {
                assertTrue(scenario, uiReceipts.any { it.first == "blocked" && it.second == "CONTINUITY_CANCELLED" })
            }

            coordinator.shutdown()
            controlled.cancel()
            WeChatIsolationController.setScopedContinuityInvalidationListener(null)
        }

        for (prefix in listOf("", "next_")) {
            for (kind in listOf("unbind", "cancel", "stop", "disconnect", "lock", "shutdown", "scope", "already")) {
                runQueuedCancelCase(prefix + kind)
            }
        }
    }

    @Test
    fun delayedOldJobCompletionCannotClearNewJobTokenOrPendingJobAndRunningOldFrameDoesNotOverlapNewStep() = runBlocking {
        val settings = baseSettings()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
        val wallNowMs = 17_000_000L
        var elapsedNowMs = 23_000_000L
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = wallNowMs,
        )
        val a11ySnap = cleanPrecondition(windowId = 101, activity = "com.tencent.mm.ui.LauncherUI")
        val backends = java.util.concurrent.CopyOnWriteArrayList<FakeBackend>()
        val fgStates = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        var lastLaunchedReq: ScopedConsentRequest? = null
        val waitingStep2 = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        val step2Scope = CoroutineScope(
            SupervisorJob() + object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    waitingStep2.offer(block)
                }
            },
        )
        var step2Queued = false
        var recognizerCalls = 0
        lateinit var coordinator: ScopedCustomerVerificationCoordinator

        // 1. Old Step 1 emits receipt while still inside try{} and triggers Step 2 queued on step2Scope;
        //    when Step 1 finishes finally/invokeOnCompletion AFTER Step 2 launched, Step 2's token & pendingJob stay intact.
        coordinator = ScopedCustomerVerificationCoordinator(
            controller = WeChatIsolationController,
            wallClockMs = { wallNowMs },
            monotonicMs = { elapsedNowMs },
            apiLevelProvider = { 34 },
            settingsProvider = { settings },
            a11yProvider = { a11ySnap },
            launchScopedConsentActivity = { req -> lastLaunchedReq = req },
            createCaptureSession = { grant, cfg ->
                ScopedOcrCaptureSession(
                    config = cfg,
                    promptEvidence = grant.evidence,
                    isDeviceLocked = { false },
                    clockMs = { elapsedNowMs },
                    nanoClock = { elapsedNowMs * 1_000_000L },
                    backendFactory = { cb ->
                        FakeBackend(cb).apply {
                            triggerVisibilityOnAttach = true
                            repeat(3) { scripted.addLast(false to meTabBlocks()) }
                        }.also { backends += it }
                    },
                    frameRecognizer = { _, _ ->
                        recognizerCalls++
                        meTabBlocks()
                    },
                )
            },
            buildSessionConfig = { grant ->
                com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                    flowId = grant.evidence.flowId,
                    epoch = grant.evidence.epoch,
                    subscriptionId = grant.evidence.subscriptionId,
                    bindingVersion = grant.evidence.bindingVersion,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 420,
                )
            },
            setMediaProjectionForeground = { enabled, _ -> fgStates += enabled },
            onUiReceipt = { _, _, step, _, _ ->
                if (step == "need_private_chat" && !step2Queued) {
                    step2Queued = true
                    assertEquals(
                        VerifyTapDispatchOutcome.HANDLED,
                        coordinator.handleVerifyTap(step2Scope, a11ySnap, needsOcr = true),
                    )
                }
            },
            sleepMs = { ms -> elapsedNowMs += ms },
            transitionWaitTimeoutMs = 100L,
            transitionSettleMs = 0L,
            transitionPollMs = 5L,
        )

        assertEquals(VerifyTapDispatchOutcome.HANDLED, coordinator.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        val req1 = lastLaunchedReq!!
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req1.promptSeq, req1.promptNonce, req1.flowId, req1.epoch, subId, bindingVer))
        WeChatIsolationController.onScopedConsentForegroundEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val handle1 = WeChatIsolationController.completeScopedConsentPromptResult(
            req1.promptSeq, req1.promptNonce, req1.flowId, req1.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
            notifyListener = false,
        )
        coordinator.onScopedConsentResult(testScope, handle1)
        withTimeout(3_000) {
            while (!step2Queued || waitingStep2.isEmpty()) {
                kotlinx.coroutines.delay(10)
            }
        }
        // Wait briefly so Step 1's finally + invokeOnCompletion run completely after Step 2 was already launched
        kotlinx.coroutines.delay(50)
        assertTrue("Old Step 1 completion must NOT clear Step 2 activeStepToken", coordinator.isStepInFlight())
        assertTrue(coordinator.isScopedRoundActive())
        assertEquals(1, recognizerCalls)

        // Cancel Step 2 while still queued: proves Step 1 did NOT clear pendingJob pointing to Step 2
        coordinator.cancelOrInvalidate()
        while (waitingStep2.isNotEmpty()) {
            waitingStep2.remove().run()
        }
        kotlinx.coroutines.delay(30)
        assertFalse(coordinator.isStepInFlight())
        assertFalse(coordinator.isScopedRoundActive())
        assertEquals(1, recognizerCalls)
        assertEquals(1, backends.last().releasedCount)
        assertFalse(fgStates.last())
        step2Scope.cancel()

        // 2. Running old frame cancelled via onStop must NOT release activeStepToken before old frame actually exits,
        //    so a new round cannot run concurrently with the still-executing old frame.
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWxid,
            nowMs = wallNowMs + 500L,
        )
        val enteredOldFrame = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseOldFrame = kotlinx.coroutines.CompletableDeferred<Unit>()
        val frameOverlapCoord = ScopedCustomerVerificationCoordinator(
            controller = WeChatIsolationController,
            wallClockMs = { wallNowMs + 500L },
            monotonicMs = { elapsedNowMs },
            apiLevelProvider = { 34 },
            settingsProvider = { settings },
            a11yProvider = { a11ySnap },
            launchScopedConsentActivity = { req -> lastLaunchedReq = req },
            createCaptureSession = { grant, cfg ->
                ScopedOcrCaptureSession(
                    config = cfg,
                    promptEvidence = grant.evidence,
                    isDeviceLocked = { false },
                    clockMs = { elapsedNowMs },
                    nanoClock = { elapsedNowMs * 1_000_000L },
                    backendFactory = { cb ->
                        FakeBackend(cb).apply {
                            triggerVisibilityOnAttach = true
                            repeat(2) { scripted.addLast(false to meTabBlocks()) }
                        }.also { backends += it }
                    },
                    frameRecognizer = { _, _ ->
                        enteredOldFrame.complete(Unit)
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            releaseOldFrame.await()
                        }
                        meTabBlocks()
                    },
                )
            },
            buildSessionConfig = { grant ->
                com.touchlink.android.wechat.ScopedOcrCaptureConfig(
                    flowId = grant.evidence.flowId,
                    epoch = grant.evidence.epoch,
                    subscriptionId = grant.evidence.subscriptionId,
                    bindingVersion = grant.evidence.bindingVersion,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 420,
                )
            },
            setMediaProjectionForeground = { enabled, _ -> fgStates += enabled },
            onUiReceipt = { _, _, _, _, _ -> },
            sleepMs = { ms -> elapsedNowMs += ms },
            transitionWaitTimeoutMs = 100L,
            transitionSettleMs = 0L,
            transitionPollMs = 5L,
        )
        assertEquals(VerifyTapDispatchOutcome.HANDLED, frameOverlapCoord.handleVerifyTap(testScope, a11ySnap, needsOcr = true))
        val req2 = lastLaunchedReq!!
        assertTrue(WeChatIsolationController.markScopedConsentUserChoiceLaunched(req2.promptSeq, req2.promptNonce, req2.flowId, req2.epoch, subId, bindingVer))
        WeChatIsolationController.onScopedConsentForegroundEvent(
            ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
        )
        val handle2 = WeChatIsolationController.completeScopedConsentPromptResult(
            req2.promptSeq, req2.promptNonce, req2.flowId, req2.epoch, subId, bindingVer, Activity.RESULT_OK, fakeIntent(),
            notifyListener = false,
        )
        frameOverlapCoord.onScopedConsentResult(testScope, handle2)
        withTimeout(3_000) { enteredOldFrame.await() }
        backends.last().cb.onStop()
        assertFalse(frameOverlapCoord.isScopedRoundActive())
        assertTrue("Token must stay busy until running old frame exits", frameOverlapCoord.isStepInFlight())
        releaseOldFrame.complete(Unit)
        withTimeout(3_000) {
            while (frameOverlapCoord.isStepInFlight()) {
                kotlinx.coroutines.delay(10)
            }
        }
        assertFalse(frameOverlapCoord.isStepInFlight())
        assertEquals(1, backends.last().releasedCount)
    }
}
