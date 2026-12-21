package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.net.WsEventAckProtocol
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WeChatContinuityWiringTest {
    private val deviceId = "dev_continuity_wiring_1"
    private val boundWechatId = "wxid_cs_primary_wire"
    private val customerWechatId = "wxid_cust_lin_99"
    private val customerTitle = "林女士"
    private val subId = "sub_continuity_1"
    private val bindingVer = 4

    private fun baseSettings(
        wechatId: String = boundWechatId,
        sub: String = subId,
        ver: Int = bindingVer,
        csSlot: String = "primary",
        dualMode: Boolean = true,
    ) = AgentSettings(
        deviceId = deviceId,
        deviceToken = "tok_continuity_secret",
        wechatDualModeSameDevice = dualMode,
        wechatCsCloneSlot = csSlot,
        wechatCsBoundName = "受管客服主号",
        wechatCsBoundId = wechatId,
        wechatCsSubscriptionId = sub,
        wechatCsBindingVersion = ver,
    )

    private fun managedProfile(
        subscriptionId: String = subId,
        bindingVersion: Int = bindingVer,
        wechatId: String = boundWechatId,
        cloneSlot: String = "primary",
    ) = WeChatManagedProfileState(
        active = true,
        syncStatus = ManagedProfileSyncStatus.SYNCED_PENDING_VERIFY,
        deviceId = deviceId,
        subscriptionId = subscriptionId,
        bindingVersion = bindingVersion,
        cloneSlot = cloneSlot,
        wechatId = wechatId,
        wechatAccountName = "受管客服主号",
        syncedAtMs = 10_000L,
    )

    private fun scopeSignals(
        session: WeChatGuardEngine.ContinuityVerificationSessionInfo,
        projectionSessionId: String = session.projectionSessionId,
        flowId: String = session.flowId,
        epoch: Long = session.epoch,
        occludedDrop: Boolean = true,
        selectorSucceeded: Boolean = true,
    ) = ProjectionScopeSignals(
        projectionSessionId = projectionSessionId,
        userChoiceConfigUsed = true,
        callbackRegistered = true,
        projectionActive = true,
        projectionStopped = false,
        capturedContentVisible = true,
        occludedVisibilityDropObserved = occludedDrop,
        unexpectedResizeObserved = false,
        systemAppSelectorSucceeded = selectorSucceeded,
        selectorBackedOut = false,
        selectorActivityName = ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY,
        selectorPromptFlowId = flowId,
        selectorPromptEpoch = epoch,
        visibilityCallbackCount = 1,
        targetDisappearedObserved = false,
    )

    private fun envSnapshot(
        session: WeChatGuardEngine.ContinuityVerificationSessionInfo,
        nowMs: Long,
        activity: String = "com.tencent.mm.ui.LauncherUI",
        reportedWindowId: Int = 101,
        visibleWindows: List<VisibleWindowMeta> = listOf(
            VisibleWindowMeta(
                pkg = "",
                windowId = reportedWindowId,
                isFocused = true,
                isActive = true,
                osWindowUserMatchPrimary = null,
                rootReadable = false,
            )
        ),
        pkg: String = WECHAT_PACKAGE,
        bindingSnapshot: WeChatBindingSnapshot = WeChatBindingSnapshot(
            subscriptionId = session.subscriptionId,
            bindingVersion = session.bindingVersion,
            managedProfileActive = true,
        ),
        signals: ProjectionScopeSignals = scopeSignals(session),
        screenInteractive: Boolean = true,
        deviceLocked: Boolean = false,
    ) = ContinuityEnvironmentSnapshot(
        nowMs = nowMs,
        flowId = session.flowId,
        role = ContactVerificationRole.CUSTOMER,
        epoch = session.epoch,
        bindingSnapshot = bindingSnapshot,
        scopeSignals = signals,
        screenInteractive = screenInteractive,
        deviceLocked = deviceLocked,
        observedPkg = pkg,
        observedActivity = activity,
        reportedWindowId = reportedWindowId,
        taskId = 55,
        osWindowUserMatchPrimary = null,
        visibleWindows = visibleWindows,
    )

    private fun block(
        text: String,
        yTop: Int,
        yBottom: Int,
        xLeft: Int = 100,
        xRight: Int = 860,
        conf: Float = 0.92f,
        bubbleId: String = "",
        bubbleBounds: IntArray = intArrayOf(),
        bubbleContainerProof: Boolean = false,
    ) = OcrLineBlock(
        text = text,
        boundsNorm = intArrayOf(xLeft, yTop, xRight, yBottom),
        confidence = conf,
        bubbleId = bubbleId,
        bubbleBoundsNorm = bubbleBounds,
        hasBubbleContainerProof = bubbleContainerProof,
    )

    private fun meTabBlocks(wxid: String = boundWechatId) = listOf(
        block("受管客服主号", 140, 210, xLeft = 220, xRight = 560),
        block("微信号：$wxid", 215, 265, xLeft = 220, xRight = 760),
        block("服务", 420, 470, xLeft = 140, xRight = 290),
        block("收藏", 520, 570, xLeft = 140, xRight = 290),
        block("微信", 900, 960, xLeft = 70, xRight = 190),
        block("通讯录", 900, 960, xLeft = 320, xRight = 460),
        block("发现", 900, 960, xLeft = 560, xRight = 700),
        block("我", 900, 960, xLeft = 800, xRight = 920),
    )

    private fun privateChatBlocks(
        title: String = customerTitle,
        inboundLine: String? = "请问订单什么时候可以发出",
        outboundLine: String? = "下午五点前为您发出",
    ): List<OcrLineBlock> {
        val list = mutableListOf(
            block(title, 60, 110, xLeft = 380, xRight = 620),
            block("15:10", 170, 205, xLeft = 440, xRight = 560),
        )
        if (inboundLine != null) {
            list += block(
                text = inboundLine,
                yTop = 240,
                yBottom = 300,
                xLeft = 150,
                xRight = 640,
                bubbleId = "b_in_1",
                bubbleBounds = intArrayOf(130, 225, 660, 315),
                bubbleContainerProof = true,
            )
        }
        if (outboundLine != null) {
            list += block(
                text = outboundLine,
                yTop = 360,
                yBottom = 420,
                xLeft = 340,
                xRight = 845,
                bubbleId = "b_out_1",
                bubbleBounds = intArrayOf(330, 345, 866, 440),
                bubbleContainerProof = true,
            )
        }
        list += block("发送", 900, 950, xLeft = 820, xRight = 940)
        return list
    }

    private fun singleChatInfoBlocks() = listOf(
        block("聊天信息", 55, 105, xLeft = 120, xRight = 360),
        block(customerTitle, 180, 225, xLeft = 100, xRight = 240),
        block("查找聊天内容", 360, 410, xLeft = 100, xRight = 420),
        block("消息免打扰", 480, 530, xLeft = 100, xRight = 380),
        block("置顶聊天", 560, 610, xLeft = 100, xRight = 340),
    )

    private fun contactProfileBlocks(
        title: String = customerTitle,
        wxid: String = customerWechatId,
        nickname: String = "昵称：$customerTitle",
    ) = listOf(
        block(title, 160, 220, xLeft = 260, xRight = 560),
        block(nickname, 222, 240, xLeft = 260, xRight = 580),
        block("微信号：$wxid", 242, 290, xLeft = 260, xRight = 760),
        block("设置备注和标签", 420, 470, xLeft = 100, xRight = 480),
        block("朋友权限", 500, 550, xLeft = 100, xRight = 340),
        block("发消息", 690, 750, xLeft = 360, xRight = 640),
    )

    private fun a11yNode(
        id: Int,
        text: String = "",
        desc: String = "",
        cls: String = "TextView",
        bounds: IntArray = intArrayOf(140, 240, 680, 310),
    ) = UiNodeSummary(
        id = id,
        cls = cls,
        res = "",
        text = text,
        desc = desc,
        bounds = bounds,
        flags = emptyList(),
    )

    @Before
    fun setUp() {
        AgentRuntime.clearLogs()
        WeChatIsolationController.setContactVerificationListener(null)
        WeChatIsolationController.cancelContinuityContactVerification(
            clearPendingFlow = true,
            notifyListener = false,
        )
        WeChatIsolationController.setPrepareFlowActive(false)
        WeChatIsolationController.disableLiveReception("setup")
        WeChatIsolationController.engine.onWindowObservation(
            WindowObservationInput(pkg = "com.touchlink.android", windowId = 1, nowMs = System.currentTimeMillis())
        )
        WeChatIsolationController.clearManagedProfile(settings = baseSettings(sub = "", ver = 0))
        WeChatIsolationController.syncSettings(baseSettings(sub = "", ver = 0))
    }

    @After
    fun tearDown() {
        WeChatIsolationController.setContactVerificationListener(null)
        WeChatIsolationController.cancelContinuityContactVerification(
            clearPendingFlow = true,
            notifyListener = false,
        )
        WeChatIsolationController.setPrepareFlowActive(false)
        WeChatIsolationController.disableLiveReception("teardown")
        WeChatIsolationController.engine.onWindowObservation(
            WindowObservationInput(pkg = "com.touchlink.android", windowId = 1, nowMs = System.currentTimeMillis())
        )
        WeChatIsolationController.clearManagedProfile(settings = baseSettings(sub = "", ver = 0))
        WeChatIsolationController.syncSettings(baseSettings(sub = "", ver = 0))
    }

    @Test
    fun fullCustomerSixStepContinuityEmitsVerifiedEventRequiresServerAckAndEnforcesRedaction() {
        val settings = baseSettings()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)

        val listenerEvents = mutableListOf<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { listenerEvents += it }

        val startRes = WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWechatId,
            nowMs = 1_766_300_000_000L,
        )
        assertEquals("need_primary_me_tab", startRes.step)

        val beginRes = WeChatIsolationController.beginContinuityContactVerification(
            projectionSessionId = "proj_wire_1",
            startedAtMs = 10_000L,
            nowMs = 1_766_300_000_500L,
            deviceId = deviceId,
        )
        assertTrue(beginRes.reasonZh, beginRes.ok)
        val session = beginRes.session!!
        assertEquals(ContinuityProofStage.NEED_PRIMARY_ME_TAB, session.stage)
        assertEquals(subId, session.subscriptionId)
        assertEquals(bindingVer, session.bindingVersion)

        // Cross-window locks: screenshots, automation actions, observation export, switch-out & legacy single-step blocked
        assertFalse(WeChatIsolationController.engine.checkScreenshotAllowed(1_766_300_001_000L).allowed)
        assertEquals("CONTINUITY_VERIFICATION_ACTIVE", WeChatIsolationController.engine.checkScreenshotAllowed(1_766_300_001_000L).errorCode)
        assertFalse(WeChatIsolationController.engine.checkActionAllowed(JSONObject().put("type", "tap"), 1_766_300_001_000L).allowed)
        assertFalse(WeChatIsolationController.engine.checkActionAllowed(JSONObject().put("type", "set_text").put("text", "hi"), 1_766_300_001_000L).allowed)
        assertFalse(WeChatIsolationController.engine.checkActionAllowed(JSONObject().put("type", "wait"), 1_766_300_001_000L).allowed)

        val filtered = WeChatIsolationController.engine.filterObservationEnvelope(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 101,
                nodeCount = 2,
                nodes = listOf(a11yNode(1, "林女士")),
                osWindowUserMatchPrimary = true,
                nowMs = 1_766_300_001_100L,
            ),
            rawEnvelope = JSONObject().put("pkg", WECHAT_PACKAGE),
            rawScreenshotB64 = "ZmFrZV9pbWFnZQ==",
        )
        assertFalse(filtered.decision.allowed)
        assertEquals("CONTINUITY_VERIFICATION_ACTIVE", filtered.decision.errorCode)
        assertNull(filtered.screenshotB64)
        assertTrue(filtered.screenshotBlocked)

        val legacyA11yBlocked = WeChatIsolationController.engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 101,
                nodes = listOf(a11yNode(2, "我")),
                osWindowUserMatchPrimary = true,
                nowMs = 1_766_300_001_200L,
            )
        )
        assertFalse(legacyA11yBlocked.ok)
        assertEquals("CONTINUITY_VERIFICATION_ACTIVE", legacyA11yBlocked.errorCode)

        val legacyOcrBlocked = WeChatIsolationController.onOcrContactVerificationStep(
            ocrBlocks = meTabBlocks(),
            windowInput = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 101, nowMs = 1_766_300_001_300L),
            explicitOneTimeUserConsent = true,
        )
        assertFalse(legacyOcrBlocked.ok)
        assertEquals("CONTINUITY_VERIFICATION_ACTIVE", legacyOcrBlocked.errorCode)
        assertEquals(1, listenerEvents.size)
        listenerEvents.clear()

        // Step 1: MeTab (101)
        val s1 = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(session, nowMs = 10_500L, reportedWindowId = 101),
            ocrBlocks = meTabBlocks(),
            nowMs = 1_766_300_001_500L,
            deviceId = deviceId,
        )
        assertTrue(s1.reasonZh, s1.ok)
        assertEquals(ContinuityProofStage.NEED_PRIVATE_CHAT, s1.stage)
        assertFalse(s1.terminal)
        assertTrue(listenerEvents.isEmpty())

        // Step 2: PrivateChat (101)
        val s2 = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(session, nowMs = 11_000L, reportedWindowId = 101),
            ocrBlocks = privateChatBlocks(),
            nowMs = 1_766_300_002_000L,
            deviceId = deviceId,
        )
        assertTrue(s2.reasonZh, s2.ok)
        assertEquals(ContinuityProofStage.NEED_CHAT_INFO, s2.stage)
        assertFalse(s2.terminal)
        assertTrue(listenerEvents.isEmpty())

        // Simulate empty-tree A11y transition when opening SingleChatInfoUI (102): old window proof clears, NOT forged
        val passiveWin2 = WeChatIsolationController.engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI",
                windowId = 102,
                nodeCount = 0,
                nodes = emptyList(),
                visibleWindows = listOf(
                    VisibleWindowMeta(pkg = "", windowId = 102, isFocused = true, isActive = true, rootReadable = false)
                ),
                nowMs = 1_766_300_002_200L,
            )
        )
        assertFalse(passiveWin2.allowed)
        assertEquals(WeChatWindowSource.UNKNOWN, passiveWin2.source)
        assertTrue(WeChatIsolationController.engine.hasActiveContinuityVerification())

        // Step 3: SingleChatInfoUI (102)
        val s3 = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(
                session,
                nowMs = 11_500L,
                activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI",
                reportedWindowId = 102,
            ),
            ocrBlocks = singleChatInfoBlocks(),
            nowMs = 1_766_300_002_500L,
            deviceId = deviceId,
        )
        assertTrue(s3.reasonZh, s3.ok)
        assertEquals(ContinuityProofStage.NEED_CONTACT_PROFILE, s3.stage)
        assertTrue(listenerEvents.isEmpty())

        // Step 4: ContactInfoUI (103)
        val s4 = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(
                session,
                nowMs = 12_000L,
                activity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI",
                reportedWindowId = 103,
            ),
            ocrBlocks = contactProfileBlocks(),
            nowMs = 1_766_300_003_000L,
            deviceId = deviceId,
        )
        assertTrue(s4.reasonZh, s4.ok)
        assertEquals(ContinuityProofStage.NEED_RETURN_CHAT_INFO, s4.stage)
        assertTrue(listenerEvents.isEmpty())

        // Step 5: Return SingleChatInfoUI (102)
        val s5 = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(
                session,
                nowMs = 12_500L,
                activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI",
                reportedWindowId = 102,
            ),
            ocrBlocks = singleChatInfoBlocks(),
            nowMs = 1_766_300_003_500L,
            deviceId = deviceId,
        )
        assertTrue(s5.reasonZh, s5.ok)
        assertEquals(ContinuityProofStage.NEED_RETURN_PRIVATE_CHAT, s5.stage)
        assertTrue(listenerEvents.isEmpty())
        assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(1_766_300_003_500L))

        // Step 6: Return PrivateChat (101) -> VERIFIED & single WECHAT_CONTACT_VERIFIED event emitted via listener
        val s6 = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(session, nowMs = 13_000L, reportedWindowId = 101),
            ocrBlocks = privateChatBlocks(),
            nowMs = 1_766_300_004_000L,
            deviceId = deviceId,
        )
        assertTrue(s6.reasonZh, s6.ok)
        assertTrue(s6.terminal)
        assertTrue(s6.verified)
        assertEquals(ContinuityProofStage.VERIFIED, s6.stage)
        assertFalse(WeChatIsolationController.engine.hasActiveContinuityVerification())

        assertEquals(1, listenerEvents.size)
        val verifiedEventRes = listenerEvents.single()
        assertTrue(verifiedEventRes.ok)
        assertEquals("verified", verifiedEventRes.step)
        val localSess = verifiedEventRes.session!!
        assertEquals("", localSess.serverVerificationId)
        assertEquals(customerWechatId, localSess.stableContactId)
        assertEquals(boundWechatId, localSess.primaryWechatId)
        assertTrue(localSess.inboundConfirmed)

        val wirePayload = verifiedEventRes.eventPayload!!
        val validatedWire = JSONObject(
            WsEventAckProtocol.buildValidatedEventPushFrameText(
                "evt_cont_ctv_1",
                "WECHAT_CONTACT_VERIFIED",
                wirePayload,
            )
        ).getJSONObject("params").getJSONObject("payload")
        assertEquals(subId, validatedWire.getString("subscription_id"))
        assertEquals(bindingVer, parsePositiveBindingVersion(validatedWire, "binding_version"))
        assertEquals("customer", validatedWire.getString("role"))
        assertEquals("primary", validatedWire.getString("clone_slot"))
        assertEquals(boundWechatId, validatedWire.getString("verified_wechat_id"))
        assertEquals(customerWechatId, validatedWire.getString("stable_contact_id"))
        assertTrue(validatedWire.getBoolean("stable_contact_id_verified"))
        assertEquals(customerTitle, validatedWire.getString("contact_display_name"))
        assertEquals(customerTitle, validatedWire.getString("contact_profile_title"))
        assertEquals(customerTitle, validatedWire.getString("contact_profile_nickname"))
        assertTrue(validatedWire.getBoolean("inbound_confirmed"))
        assertEquals(SOURCE_PROOF_OCR_CONTACT_PROFILE, validatedWire.getString("source_proof"))
        assertEquals("explicit_one_time_user_consent", validatedWire.getString("capture_consent_mode"))
        assertEquals(1_766_300_004_000L, validatedWire.getLong("verified_at_ms"))

        // Before server ACK: auto-reply / live reception MUST remain blocked!
        val live = WeChatLiveReceptionEngine()
        val guardAtReturn = WeChatIsolationController.engine.checkScreenshotAllowed(1_766_300_004_100L)
        assertTrue(guardAtReturn.allowed)
        val preAckLive = live.enableFromOcr(
            ocrBlocks = privateChatBlocks(),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 101, nowMs = 1_766_300_004_100L),
            guardDecision = guardAtReturn,
            contactSession = WeChatIsolationController.engine.getActiveVerifiedContact(1_766_300_004_100L),
            wsOnline = true,
            screenUnlocked = true,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.IDLE, preAckLive.status)
        assertEquals("CONTACT_SERVER_UNCONFIRMED", preAckLive.errorCode)

        // Feed original server ACK through confirmContactVerificationFromServer -> unlocks session!
        val ackEval = WeChatIsolationController.confirmContactVerificationFromServer(
            localVerificationId = localSess.verificationId,
            ack = JSONObject()
                .put("ok", true)
                .put("accepted", true)
                .put("contact_verification_id", "srv_ctv_cont_1")
                .put("subscription_id", subId)
                .put("binding_version", bindingVer),
            error = null,
            loadSettings = { settings },
            nowMs = 1_766_300_004_500L,
        )
        assertTrue(ackEval.reasonZh, ackEval.ok)
        assertTrue(AgentRuntime.wechatContactServerConfirmed.value)

        val postAckLive = live.enableFromOcr(
            ocrBlocks = privateChatBlocks(),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 101, nowMs = 1_766_300_004_600L),
            guardDecision = WeChatIsolationController.engine.checkScreenshotAllowed(1_766_300_004_600L),
            contactSession = WeChatIsolationController.engine.getActiveVerifiedContact(1_766_300_004_600L),
            wsOnline = true,
            screenUnlocked = true,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, postAckLive.status)

        // Redaction checks: zero raw wxid, customer name, or chat message text in runtime logs or toString()
        val logText = AgentRuntime.logs.value.joinToString("\n") { "${it.tag}:${it.message}" }
        val statusText = AgentRuntime.wechatContactVerifyStatus.value
        val summaryText = listOf(beginRes.toString(), s1.toString(), s4.toString(), s6.toString()).joinToString("\n")
        for (secret in listOf(boundWechatId, customerWechatId, customerTitle, "请问订单什么时候可以发出", "下午五点前为您发出")) {
            assertFalse("raw secret leaked into logs: $secret", logText.contains(secret))
            assertFalse("raw secret leaked into status: $secret", statusText.contains(secret))
            assertFalse("raw secret leaked into outcome toString: $secret", summaryText.contains(secret))
        }
    }

    @Test
    fun outboundOnlyPrivateChatReportsInboundConfirmedFalseWithoutFabrication() {
        val settings = baseSettings()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)

        val listenerEvents = mutableListOf<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { listenerEvents += it }

        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWechatId,
            nowMs = 200_000L,
        )
        val beginRes = WeChatIsolationController.beginContinuityContactVerification(
            projectionSessionId = "proj_out_only",
            startedAtMs = 20_000L,
            nowMs = 200_100L,
            deviceId = deviceId,
        )
        assertTrue(beginRes.ok)
        val sess = beginRes.session!!

        val outboundOnlyChat = privateChatBlocks(
            inboundLine = null,
            outboundLine = "一号合同补充报价已为您生成，请查收",
        )
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sess, 20_200L, reportedWindowId = 101), meTabBlocks(), 200_200L).ok)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sess, 20_400L, reportedWindowId = 101), outboundOnlyChat, 200_400L).ok)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sess, 20_600L, "com.tencent.mm.ui.chatting.SingleChatInfoUI", 102), singleChatInfoBlocks(), 200_600L).ok)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sess, 20_800L, "com.tencent.mm.plugin.profile.ui.ContactInfoUI", 103), contactProfileBlocks(), 200_800L).ok)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sess, 21_000L, "com.tencent.mm.ui.chatting.SingleChatInfoUI", 102), singleChatInfoBlocks(), 201_000L).ok)
        val finalStep = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(sess, 21_200L, reportedWindowId = 101),
            ocrBlocks = outboundOnlyChat,
            nowMs = 201_200L,
        )
        assertTrue(finalStep.verified)
        val evt = listenerEvents.single()
        assertFalse(evt.session!!.inboundConfirmed)
        assertFalse(evt.eventPayload!!.getBoolean("inbound_confirmed"))
    }

    @Test
    fun beginPreconditionsAndRoleCloneTargetGuardsAndAntiForgery() {
        val settings = baseSettings()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)

        // 1. No pendingVerificationFlow -> rejected
        val noFlow = WeChatIsolationController.beginContinuityContactVerification(
            projectionSessionId = "proj_no_flow",
            startedAtMs = 10_000L,
            nowMs = 100_000L,
        )
        assertFalse(noFlow.ok)
        assertEquals("VERIFICATION_NOT_STARTED", noFlow.errorCode)

        // 2. Manager role -> rejected without breaking legacy manager path
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.MANAGER,
            targetDisplayName = "王经理",
            pairingCode = "ABCD",
            nowMs = 100_100L,
        )
        val mgrBegin = WeChatIsolationController.beginContinuityContactVerification(
            projectionSessionId = "proj_mgr",
            startedAtMs = 10_100L,
            nowMs = 100_150L,
        )
        assertFalse(mgrBegin.ok)
        assertEquals("CONTINUITY_CUSTOMER_ONLY", mgrBegin.errorCode)
        assertFalse(WeChatIsolationController.engine.hasActiveContinuityVerification())

        // Legacy manager step still works cleanly afterwards
        val mgrMeStep = WeChatIsolationController.engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.LauncherUI",
                windowId = 501,
                nodes = listOf(
                    a11yNode(1, text = "受管客服主号", bounds = intArrayOf(220, 140, 560, 210)),
                    a11yNode(2, text = "微信号：$boundWechatId", bounds = intArrayOf(220, 215, 760, 265)),
                    a11yNode(3, text = "服务", bounds = intArrayOf(80, 420, 290, 470)),
                    a11yNode(4, text = "收藏", bounds = intArrayOf(80, 520, 290, 570)),
                    a11yNode(5, text = "微信", bounds = intArrayOf(70, 900, 190, 960)),
                    a11yNode(6, text = "我", bounds = intArrayOf(800, 900, 920, 960)),
                ),
                osWindowUserMatchPrimary = true,
                nowMs = 100_200L,
            )
        )
        assertEquals("need_private_chat", mgrMeStep.step)

        // 3. Customer missing stable target ID -> rejected
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = "",
            nowMs = 101_000L,
        )
        val noTarget = WeChatIsolationController.beginContinuityContactVerification(
            projectionSessionId = "proj_no_target",
            startedAtMs = 11_000L,
            nowMs = 101_050L,
        )
        assertFalse(noTarget.ok)
        assertEquals("TARGET_STABLE_ID_REQUIRED", noTarget.errorCode)

        // 4. Cannot jump ahead / skip MeTab or PrivateChat straight to ContactProfile
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWechatId,
            nowMs = 102_000L,
        )
        val jumpBegin = WeChatIsolationController.beginContinuityContactVerification(
            projectionSessionId = "proj_jump",
            startedAtMs = 12_000L,
            nowMs = 102_050L,
        )
        assertTrue(jumpBegin.ok)
        val jumpSess = jumpBegin.session!!
        val jumpEvents = mutableListOf<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { jumpEvents += it }
        val jumpStep = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(jumpSess, 12_200L, activity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 103),
            ocrBlocks = contactProfileBlocks(),
            nowMs = 102_200L,
        )
        assertFalse(jumpStep.ok)
        assertTrue(jumpStep.terminal)
        assertEquals("UNEXPECTED_ACTIVITY_ORDER", jumpStep.errorCode)
        assertEquals(1, jumpEvents.size)
        assertFalse(jumpEvents.single().ok)
        assertNull(jumpEvents.single().eventPayload)

        // 5. Unmanaged profile -> rejected
        WeChatIsolationController.clearManagedProfile(settings = baseSettings())
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWechatId,
            nowMs = 103_000L,
        )
        val unmanagedBegin = WeChatIsolationController.beginContinuityContactVerification(
            projectionSessionId = "proj_unmanaged",
            startedAtMs = 13_000L,
            nowMs = 103_050L,
        )
        assertFalse(unmanagedBegin.ok)
        assertEquals("MANAGED_PROFILE_REQUIRED", unmanagedBegin.errorCode)
    }

    @Test
    fun negativeCrossWindowFailuresRebindWrongWxidScopeCloneContradictionCancelAndTimeout() {
        val emitted = mutableListOf<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { emitted += it }

        fun startArmedContinuity(projId: String, nowWall: Long, monoStart: Long): WeChatGuardEngine.ContinuityVerificationSessionInfo {
            emitted.clear()
            val s = baseSettings()
            WeChatIsolationController.applyManagedProfile(managedProfile(), s)
            WeChatIsolationController.engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = customerTitle,
                expectedStableContactId = customerWechatId,
                nowMs = nowWall,
            )
            val b = WeChatIsolationController.beginContinuityContactVerification(
                projectionSessionId = projId,
                startedAtMs = monoStart,
                nowMs = nowWall + 50L,
                deviceId = deviceId,
            )
            assertTrue(b.reasonZh, b.ok)
            return b.session!!
        }

        // A. Wrong customer wxid at step 4 (same display title, different stable ID) -> blocked
        val sWrongId = startArmedContinuity("proj_wrong_id", 300_000L, 30_000L)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sWrongId, 30_100L, reportedWindowId = 101), meTabBlocks(), 300_100L).ok)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sWrongId, 30_200L, reportedWindowId = 101), privateChatBlocks(), 300_200L).ok)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sWrongId, 30_300L, "com.tencent.mm.ui.chatting.SingleChatInfoUI", 102), singleChatInfoBlocks(), 300_300L).ok)
        val wrongIdRes = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(sWrongId, 30_400L, "com.tencent.mm.plugin.profile.ui.ContactInfoUI", 103),
            ocrBlocks = contactProfileBlocks(wxid = "wxid_other_impostor"),
            nowMs = 300_400L,
        )
        assertFalse(wrongIdRes.ok)
        assertTrue(wrongIdRes.terminal)
        assertEquals("CONTACT_WECHAT_ID_MISMATCH", wrongIdRes.errorCode)
        assertEquals("CONTACT_WECHAT_ID_MISMATCH", emitted.single().errorCode)
        assertNull(emitted.single().eventPayload)

        // B. Single-app scope signal missing (e.g., occludedVisibilityDropObserved = false) -> rejected immediately
        val sScope = startArmedContinuity("proj_scope_fail", 400_000L, 40_000L)
        val badScopeRes = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(sScope, 40_100L, signals = scopeSignals(sScope, occludedDrop = false)),
            ocrBlocks = meTabBlocks(),
            nowMs = 400_100L,
        )
        assertFalse(badScopeRes.ok)
        assertTrue(badScopeRes.terminal)
        assertEquals("SINGLE_APP_SCOPE_UNCONFIRMED", badScopeRes.errorCode)

        // C. Re-binding mid-flow (bindingVersion 4 -> 5) invalidates continuity & cannot proceed
        val sRebind = startArmedContinuity("proj_rebind", 500_000L, 50_000L)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sRebind, 50_100L), meTabBlocks(), 500_100L).ok)
        WeChatIsolationController.applyManagedProfile(
            managedProfile(bindingVersion = 5),
            baseSettings(ver = 5),
        )
        assertFalse(WeChatIsolationController.engine.hasActiveContinuityVerification())
        val afterRebind = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(sRebind, 50_200L),
            ocrBlocks = privateChatBlocks(),
            nowMs = 500_200L,
        )
        assertFalse(afterRebind.ok)
        assertTrue(afterRebind.terminal)
        assertEquals("CONTINUITY_NOT_STARTED", afterRebind.errorCode)

        // D. Passive clone detection mid-flow invalidates active continuity verification & blocks re-begin while clone active
        val sClone = startArmedContinuity("proj_clone", 600_000L, 60_000L)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sClone, 60_100L), meTabBlocks(), 600_100L).ok)
        val cloneObs = WeChatIsolationController.engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 999,
                osWindowUserMatchPrimary = false,
                windowTitle = "微信(分身)",
                nowMs = 600_150L,
            )
        )
        assertFalse(cloneObs.allowed)
        assertFalse(WeChatIsolationController.engine.hasActiveContinuityVerification())
        val blockedBeginOnClone = WeChatIsolationController.beginContinuityContactVerification(
            projectionSessionId = "proj_clone_retry",
            startedAtMs = 60_200L,
            nowMs = 600_200L,
            deviceId = deviceId,
        )
        assertFalse(blockedBeginOnClone.ok)
        assertEquals("CLONE_WINDOW_FORBIDDEN", blockedBeginOnClone.errorCode)
        // Return foreground out of clone before testing next scenario
        WeChatIsolationController.engine.onWindowObservation(
            WindowObservationInput(pkg = "com.touchlink.android", windowId = 1, nowMs = 600_300L)
        )

        // E. WindowId contradiction (reportedWindowId != visibleWindows.single().windowId) -> immediate invalidation
        val sContradict = startArmedContinuity("proj_win_conflict", 700_000L, 70_000L)
        val conflictRes = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(
                sContradict,
                nowMs = 70_100L,
                reportedWindowId = 101,
                visibleWindows = listOf(VisibleWindowMeta(pkg = "", windowId = 202, isFocused = true, isActive = true, rootReadable = false)),
            ),
            ocrBlocks = meTabBlocks(),
            nowMs = 700_100L,
        )
        assertFalse(conflictRes.ok)
        assertTrue(conflictRes.terminal)
        assertEquals("WINDOW_ID_CONTRADICTION", conflictRes.errorCode)

        // F. Explicit cancel & monotonic TTL timeout
        val sCancel = startArmedContinuity("proj_cancel", 800_000L, 80_000L)
        val cancelled = WeChatIsolationController.cancelContinuityContactVerification(
            reasonCode = "USER_STOPPED_CONTINUITY",
            reasonZh = "用户手动停止连续核验",
        )
        assertEquals("USER_STOPPED_CONTINUITY", cancelled.errorCode)
        assertFalse(WeChatIsolationController.engine.hasActiveContinuityVerification())
        assertEquals("USER_STOPPED_CONTINUITY", emitted.single().errorCode)

        val sTimeout = startArmedContinuity("proj_timeout", 900_000L, 90_000L)
        val expiredRes = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(sTimeout, nowMs = 90_000L + 120_001L),
            ocrBlocks = meTabBlocks(),
            nowMs = 900_000L + 120_001L,
        )
        assertFalse(expiredRes.ok)
        assertTrue(expiredRes.terminal)
        assertEquals("SESSION_EXPIRED", expiredRes.errorCode)
    }

    @Test
    fun defaultOuterWallClockNowMsWorksWhenOmittedWhileProofRemainsMonotonic() {
        val settings = baseSettings()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)

        val listenerEvents = mutableListOf<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { listenerEvents += it }

        val wallBefore = System.currentTimeMillis()
        // Intentionally omit outer `nowMs` everywhere (simulate real caller: engine uses System.currentTimeMillis(), proof uses monotonic env.nowMs)
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWechatId,
        )
        val beginRes = WeChatIsolationController.beginContinuityContactVerification(
            projectionSessionId = "proj_default_wall_1",
            startedAtMs = 10_000L, // monotonic uptime far smaller than epoch wall-clock
            deviceId = deviceId,
        )
        assertTrue(beginRes.reasonZh, beginRes.ok)
        val session = beginRes.session!!

        // Step 1..6 via controller omitting `nowMs`
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(env = envSnapshot(session, 10_200L, reportedWindowId = 101), ocrBlocks = meTabBlocks()).ok)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(env = envSnapshot(session, 10_400L, reportedWindowId = 101), ocrBlocks = privateChatBlocks()).ok)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(env = envSnapshot(session, 10_600L, "com.tencent.mm.ui.chatting.SingleChatInfoUI", 102), ocrBlocks = singleChatInfoBlocks()).ok)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(env = envSnapshot(session, 10_800L, "com.tencent.mm.plugin.profile.ui.ContactInfoUI", 103), ocrBlocks = contactProfileBlocks()).ok)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(env = envSnapshot(session, 11_000L, "com.tencent.mm.ui.chatting.SingleChatInfoUI", 102), ocrBlocks = singleChatInfoBlocks()).ok)
        val finalStep = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(session, 11_200L, reportedWindowId = 101),
            ocrBlocks = privateChatBlocks(),
        )
        assertTrue(finalStep.reasonZh, finalStep.verified)
        val wallAfter = System.currentTimeMillis()
        val verifiedEvent = listenerEvents.single()
        val sess = verifiedEvent.session!!
        val payload = verifiedEvent.eventPayload!!
        assertTrue(
            "verifiedAtMs=${sess.verifiedAtMs} should reflect outer wall clock [$wallBefore..$wallAfter]",
            sess.verifiedAtMs in wallBefore..wallAfter,
        )
        assertEquals(sess.verifiedAtMs, payload.getLong("verified_at_ms"))

        // Monotonic TTL inside proof still expires even when outer nowMs is omitted
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWechatId,
        )
        val begin2 = WeChatIsolationController.beginContinuityContactVerification(
            projectionSessionId = "proj_default_wall_2",
            startedAtMs = 50_000L,
            deviceId = deviceId,
        )
        assertTrue(begin2.ok)
        val expiredStep = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(begin2.session!!, nowMs = 50_000L + 120_001L),
            ocrBlocks = meTabBlocks(),
        )
        assertFalse(expiredStep.ok)
        assertTrue(expiredStep.terminal)
        assertEquals("SESSION_EXPIRED", expiredStep.errorCode)
    }

    @Test
    fun assessVisibleWindowsCloneTerminatesContinuityAndClearsCredentialsOnPassiveAndForegroundPaths() {
        val settings = baseSettings()
        val cloneVisible = listOf(
            VisibleWindowMeta(
                pkg = WECHAT_PACKAGE,
                windowId = 999,
                isFocused = true,
                isActive = true,
                osWindowUserMatchPrimary = false,
                windowTitle = "微信(分身)",
                rootReadable = false,
            )
        )

        // 1. Passive observation path (`onWindowObservation` -> `assessVisibleWindowsLocked`)
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)
        // Establish primary A11y credentials first, then start continuity session
        val preDecision = WeChatIsolationController.engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.LauncherUI",
                windowId = 101,
                nodes = listOf(
                    a11yNode(1, text = "受管客服主号", bounds = intArrayOf(220, 140, 560, 210)),
                    a11yNode(2, text = "微信号：$boundWechatId", bounds = intArrayOf(220, 215, 760, 265)),
                    a11yNode(3, text = "服务", bounds = intArrayOf(80, 420, 290, 470)),
                    a11yNode(4, text = "收藏", bounds = intArrayOf(80, 520, 290, 570)),
                    a11yNode(5, text = "微信", bounds = intArrayOf(70, 900, 190, 960)),
                    a11yNode(6, text = "我", bounds = intArrayOf(800, 900, 920, 960)),
                ),
                visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, isFocused = true, isActive = true, rootReadable = true)),
                osWindowUserMatchPrimary = true,
                nowMs = 1_000_000L,
            )
        )
        assertTrue(preDecision.allowed)
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWechatId,
            nowMs = 1_000_100L,
        )
        val passiveBegin = WeChatIsolationController.beginContinuityContactVerification(
            projectionSessionId = "proj_clone_passive",
            startedAtMs = 10_000L,
            nowMs = 1_000_200L,
            deviceId = deviceId,
        )
        assertTrue(passiveBegin.ok)
        val passiveEpochBefore = passiveBegin.session!!.epoch
        val passiveCloneDecision = WeChatIsolationController.engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 999,
                nodes = emptyList(),
                osWindowUserMatchPrimary = null, // specifically test visibleWindows clone signal in assessVisibleWindowsLocked
                visibleWindows = cloneVisible,
                nowMs = 1_000_300L,
            )
        )
        assertFalse(passiveCloneDecision.allowed)
        assertEquals("CLONE_WINDOW_FORBIDDEN", passiveCloneDecision.errorCode)
        assertFalse(WeChatIsolationController.engine.hasActiveContinuityVerification())
        assertTrue(WeChatIsolationController.engine.currentContactVerificationEpoch() > passiveEpochBefore)
        assertEquals("", WeChatIsolationController.engine.checkScreenshotAllowed(1_000_350L).observedWechatId)
        assertEquals(WeChatWindowSource.CLONE_B, WeChatIsolationController.engine.checkScreenshotAllowed(1_000_350L).source)
        assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(1_000_350L))
        val passiveAfterStep = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(passiveBegin.session!!, 10_200L),
            ocrBlocks = meTabBlocks(),
            nowMs = 1_000_400L,
        )
        assertFalse(passiveAfterStep.ok)
        assertTrue(passiveAfterStep.terminal)
        assertEquals("CONTINUITY_NOT_STARTED", passiveAfterStep.errorCode)

        // Reset away from CLONE_B
        WeChatIsolationController.engine.onWindowObservation(
            WindowObservationInput(pkg = "com.touchlink.android", windowId = 1, nowMs = 1_000_500L)
        )

        // 2. Foreground change path (`onForegroundOrWindowChanged` -> `assessVisibleWindowsLocked`)
        val fgPre = WeChatIsolationController.engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.LauncherUI",
                windowId = 101,
                nodes = listOf(
                    a11yNode(1, text = "受管客服主号", bounds = intArrayOf(220, 140, 560, 210)),
                    a11yNode(2, text = "微信号：$boundWechatId", bounds = intArrayOf(220, 215, 760, 265)),
                    a11yNode(3, text = "服务", bounds = intArrayOf(80, 420, 290, 470)),
                    a11yNode(4, text = "收藏", bounds = intArrayOf(80, 520, 290, 570)),
                    a11yNode(5, text = "微信", bounds = intArrayOf(70, 900, 190, 960)),
                    a11yNode(6, text = "我", bounds = intArrayOf(800, 900, 920, 960)),
                ),
                visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, isFocused = true, isActive = true, rootReadable = true)),
                osWindowUserMatchPrimary = true,
                nowMs = 1_000_600L,
            )
        )
        assertTrue(fgPre.allowed)
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWechatId,
            nowMs = 1_000_700L,
        )
        val fgBegin = WeChatIsolationController.beginContinuityContactVerification(
            projectionSessionId = "proj_clone_fg",
            startedAtMs = 20_000L,
            nowMs = 1_000_800L,
            deviceId = deviceId,
        )
        assertTrue(fgBegin.ok)
        val fgEpochBefore = fgBegin.session!!.epoch
        val fgCloneDecision = WeChatIsolationController.engine.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.LauncherUI",
            windowId = 999,
            nowMs = 1_000_900L,
            windowTitle = "",
            visibleWindows = cloneVisible,
        )
        assertFalse(fgCloneDecision.allowed)
        assertEquals("CLONE_WINDOW_FORBIDDEN", fgCloneDecision.errorCode)
        assertFalse(WeChatIsolationController.engine.hasActiveContinuityVerification())
        assertTrue(WeChatIsolationController.engine.currentContactVerificationEpoch() > fgEpochBefore)
        assertEquals("", WeChatIsolationController.engine.checkScreenshotAllowed(1_000_950L).observedWechatId)
        assertEquals(WeChatWindowSource.CLONE_B, WeChatIsolationController.engine.checkScreenshotAllowed(1_000_950L).source)
        assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(1_000_950L))
        val fgAfterStep = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(fgBegin.session!!, 20_200L),
            ocrBlocks = meTabBlocks(),
            nowMs = 1_001_000L,
        )
        assertFalse(fgAfterStep.ok)
        assertTrue(fgAfterStep.terminal)
        assertEquals("CONTINUITY_NOT_STARTED", fgAfterStep.errorCode)
    }

    @Test
    fun lateResultsFromSupersededSessionADropBeforeProofStepWithoutDisruptingSessionBAndSameSessionAnomaliesFailClosed() {
        val settings = baseSettings()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)

        val listenerEvents = mutableListOf<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { listenerEvents += it }

        // Session A starts & advances partially
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWechatId,
            nowMs = 2_000_000L,
        )
        val sessionA = WeChatIsolationController.beginContinuityContactVerification(
            projectionSessionId = "proj_sess_A",
            startedAtMs = 30_000L,
            nowMs = 2_000_050L,
            deviceId = deviceId,
        ).session!!
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sessionA, 30_100L, reportedWindowId = 101), meTabBlocks(), 2_000_100L).ok)

        // Start Session B (supersedes A) and advance B step 1 -> NEED_PRIVATE_CHAT
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWechatId,
            nowMs = 2_000_200L,
        )
        val sessionB = WeChatIsolationController.beginContinuityContactVerification(
            projectionSessionId = "proj_sess_B",
            startedAtMs = 30_200L,
            nowMs = 2_000_250L,
            deviceId = deviceId,
        ).session!!
        assertTrue(sessionB.flowId != sessionA.flowId)
        assertTrue(sessionB.epoch > sessionA.epoch)

        val bStep1 = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(sessionB, 30_300L, reportedWindowId = 101),
            ocrBlocks = meTabBlocks(),
            nowMs = 2_000_300L,
        )
        assertTrue(bStep1.ok)
        assertEquals(ContinuityProofStage.NEED_PRIVATE_CHAT, bStep1.stage)

        // Deliver late results carrying old Session A flowId, epoch, projectionSessionId (including an invalid/locked frame for A!)
        val stalePayloads = listOf(
            envSnapshot(sessionB, 30_350L).copy(flowId = sessionA.flowId),
            envSnapshot(sessionB, 30_360L).copy(epoch = sessionA.epoch),
            envSnapshot(
                sessionB,
                30_370L,
                signals = scopeSignals(sessionB, projectionSessionId = sessionA.projectionSessionId),
            ),
            envSnapshot(sessionA, 30_380L, deviceLocked = true),
        )
        for ((idx, staleEnv) in stalePayloads.withIndex()) {
            val staleRes = WeChatIsolationController.stepContinuityContactVerification(
                env = staleEnv,
                ocrBlocks = privateChatBlocks(),
                nowMs = 2_000_400L + idx,
            )
            assertFalse("stale #$idx should not succeed", staleRes.ok)
            assertFalse("stale #$idx must NOT terminate current session B", staleRes.terminal)
            assertEquals("CONTACT_VERIFICATION_SUPERSEDED", staleRes.errorCode)
            assertEquals(ContinuityProofStage.NEED_PRIVATE_CHAT, staleRes.stage)
            assertTrue(WeChatIsolationController.engine.hasActiveContinuityVerification())
            assertEquals(sessionB.epoch, WeChatIsolationController.engine.currentContactVerificationEpoch())
            assertTrue("stale #$idx must not emit listener event", listenerEvents.isEmpty())
        }

        // Session B completes remaining steps 2..6 cleanly and confirms with server ACK!
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sessionB, 30_500L, reportedWindowId = 101), privateChatBlocks(), 2_000_500L).ok)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sessionB, 30_600L, "com.tencent.mm.ui.chatting.SingleChatInfoUI", 102), singleChatInfoBlocks(), 2_000_600L).ok)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sessionB, 30_700L, "com.tencent.mm.plugin.profile.ui.ContactInfoUI", 103), contactProfileBlocks(), 2_000_700L).ok)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sessionB, 30_800L, "com.tencent.mm.ui.chatting.SingleChatInfoUI", 102), singleChatInfoBlocks(), 2_000_800L).ok)
        val bStep6 = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(sessionB, 30_900L, reportedWindowId = 101),
            ocrBlocks = privateChatBlocks(),
            nowMs = 2_000_900L,
        )
        assertTrue(bStep6.reasonZh, bStep6.verified)
        assertEquals(1, listenerEvents.size)
        val bVerified = listenerEvents.single()
        assertTrue(
            WeChatIsolationController.confirmContactVerificationFromServer(
                localVerificationId = bVerified.session!!.verificationId,
                ack = JSONObject()
                    .put("ok", true)
                    .put("accepted", true)
                    .put("contact_verification_id", "srv_ctv_b_2")
                    .put("subscription_id", subId)
                    .put("binding_version", bindingVer),
                error = null,
                loadSettings = { settings },
                nowMs = 2_001_000L,
            ).ok
        )

        // Same-session genuine anomaly MUST still fail closed!
        listenerEvents.clear()
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWechatId,
            nowMs = 2_002_000L,
        )
        val sessionC = WeChatIsolationController.beginContinuityContactVerification(
            projectionSessionId = "proj_sess_C",
            startedAtMs = 40_000L,
            nowMs = 2_002_050L,
            deviceId = deviceId,
        ).session!!
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sessionC, 40_100L, reportedWindowId = 101), meTabBlocks(), 2_002_100L).ok)
        val realAnomaly = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(sessionC, 40_200L, reportedWindowId = 101, deviceLocked = true),
            ocrBlocks = privateChatBlocks(),
            nowMs = 2_002_200L,
        )
        assertFalse(realAnomaly.ok)
        assertTrue(realAnomaly.terminal)
        assertEquals(ContinuityProofStage.INVALIDATED, realAnomaly.stage)
        assertEquals("SCREEN_LOCKED", realAnomaly.errorCode)
        assertFalse(WeChatIsolationController.engine.hasActiveContinuityVerification())
        assertEquals("SCREEN_LOCKED", listenerEvents.single().errorCode)
    }

    @Test
    fun overlayOrMultipleWeChatWindowsTerminateContinuityInBothObservationAndForegroundPathsWhileSingleUnreadableTransitionSurvives() {
        val settings = baseSettings()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)

        fun startActiveSession(tag: String, baseTs: Long): WeChatGuardEngine.ContinuityVerificationSessionInfo {
            val primaryObs = WeChatIsolationController.engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowId = 101,
                    visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, isFocused = true, isActive = true, rootReadable = true)),
                    osWindowUserMatchPrimary = true,
                    nowMs = baseTs,
                )
            )
            assertTrue(primaryObs.allowed)
            WeChatIsolationController.engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = customerTitle,
                expectedStableContactId = customerWechatId,
                nowMs = baseTs + 10L,
            )
            val begin = WeChatIsolationController.beginContinuityContactVerification(
                projectionSessionId = "proj_$tag",
                startedAtMs = baseTs + 20L,
                nowMs = baseTs + 20L,
                deviceId = deviceId,
            )
            assertTrue(begin.reasonZh, begin.ok)
            return begin.session!!
        }

        val scenarios = listOf(
            "wechat_plus_readable_overlay" to listOf(
                VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, isFocused = true, isActive = true, rootReadable = true),
                VisibleWindowMeta(pkg = "com.example.floatapp", windowId = 301, isFocused = false, isActive = true, rootReadable = true),
            ),
            "wechat_plus_unreadable_overlay" to listOf(
                VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, isFocused = true, isActive = true, rootReadable = true),
                VisibleWindowMeta(pkg = "", windowId = 302, isFocused = false, isActive = false, rootReadable = false),
            ),
            "multiple_wechat_windows" to listOf(
                VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, isFocused = true, isActive = true, rootReadable = true),
                VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 109, isFocused = false, isActive = false, rootReadable = true),
            ),
        )

        var ts = 3_000_000L
        for ((name, windows) in scenarios) {
            // Passive observation path (`onWindowObservation` -> `assessVisibleWindowsLocked`)
            val sPassive = startActiveSession("${name}_passive", ts)
            val epochPassive = sPassive.epoch
            val obsDec = WeChatIsolationController.engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowId = 101,
                    visibleWindows = windows,
                    osWindowUserMatchPrimary = true,
                    nowMs = ts + 100L,
                )
            )
            assertFalse("passive $name must block", obsDec.allowed)
            assertFalse("passive $name must invalidate continuity", WeChatIsolationController.engine.hasActiveContinuityVerification())
            assertTrue("passive $name must bump epoch", WeChatIsolationController.engine.currentContactVerificationEpoch() > epochPassive)
            // Recovery to single primary WeChat must NOT continue the invalidated proof
            val recoverObs = WeChatIsolationController.engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowId = 101,
                    visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, isFocused = true, isActive = true, rootReadable = true)),
                    osWindowUserMatchPrimary = true,
                    nowMs = ts + 200L,
                )
            )
            assertTrue(recoverObs.allowed)
            val afterPassiveRecover = WeChatIsolationController.stepContinuityContactVerification(
                env = envSnapshot(sPassive, nowMs = ts + 250L, reportedWindowId = 101),
                ocrBlocks = meTabBlocks(),
                nowMs = ts + 250L,
            )
            assertFalse(afterPassiveRecover.ok)
            assertTrue(afterPassiveRecover.terminal)
            assertEquals("CONTINUITY_NOT_STARTED", afterPassiveRecover.errorCode)

            // Foreground change path (`onForegroundOrWindowChanged` -> `assessVisibleWindowsLocked`)
            val sFg = startActiveSession("${name}_fg", ts + 1_000L)
            val epochFg = sFg.epoch
            val fgDec = WeChatIsolationController.engine.onForegroundOrWindowChanged(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.LauncherUI",
                windowId = 101,
                nowMs = ts + 1_100L,
                visibleWindows = windows,
            )
            assertFalse("foreground $name must block", fgDec.allowed)
            assertFalse("foreground $name must invalidate continuity", WeChatIsolationController.engine.hasActiveContinuityVerification())
            assertTrue("foreground $name must bump epoch", WeChatIsolationController.engine.currentContactVerificationEpoch() > epochFg)
            val recoverFg = WeChatIsolationController.engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowId = 101,
                    visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, isFocused = true, isActive = true, rootReadable = true)),
                    osWindowUserMatchPrimary = true,
                    nowMs = ts + 1_200L,
                )
            )
            assertTrue(recoverFg.allowed)
            val afterFgRecover = WeChatIsolationController.stepContinuityContactVerification(
                env = envSnapshot(sFg, nowMs = ts + 1_250L, reportedWindowId = 101),
                ocrBlocks = meTabBlocks(),
                nowMs = ts + 1_250L,
            )
            assertFalse(afterFgRecover.ok)
            assertTrue(afterFgRecover.terminal)
            assertEquals("CONTINUITY_NOT_STARTED", afterFgRecover.errorCode)

            ts += 5_000L
        }

        // Single unreadable window transition still preserves active continuity in both foreground and passive paths
        val sSingle = startActiveSession("single_unreadable", ts)
        val singleUnreadable = listOf(VisibleWindowMeta(pkg = "", windowId = 102, isFocused = true, isActive = true, rootReadable = false))
        assertFalse(
            WeChatIsolationController.engine.onForegroundOrWindowChanged(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI",
                windowId = 102,
                nowMs = ts + 100L,
                visibleWindows = singleUnreadable,
            ).allowed
        )
        assertTrue(WeChatIsolationController.engine.hasActiveContinuityVerification())
        assertFalse(
            WeChatIsolationController.engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI",
                    windowId = 102,
                    visibleWindows = singleUnreadable,
                    nowMs = ts + 200L,
                )
            ).allowed
        )
        assertTrue(WeChatIsolationController.engine.hasActiveContinuityVerification())
        val stepAfterTransition = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(sSingle, nowMs = ts + 300L, reportedWindowId = 101),
            ocrBlocks = meTabBlocks(),
            nowMs = ts + 300L,
        )
        assertTrue(stepAfterTransition.reasonZh, stepAfterTransition.ok)
    }

    @Test
    fun nonWeChatDenialRedactsNodesAndScreenshotDuringContinuityWhilePassingThroughOutsideVerification() {
        val settings = baseSettings()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)

        val nonWeChatInput = WindowObservationInput(
            pkg = "com.android.settings",
            activity = "com.android.settings.Settings",
            windowId = 501,
            nodeCount = 1,
            nodes = listOf(a11yNode(1, "WLAN")),
            visibleWindows = listOf(VisibleWindowMeta(pkg = "com.android.settings", windowId = 501, isFocused = true, isActive = true, rootReadable = true)),
            nowMs = 4_000_000L,
        )
        fun rawNonWeChatEnvelope() = JSONObject().apply {
            put("pkg", "com.android.settings")
            put("activity", "com.android.settings.Settings")
            put("window_title", "设置")
            put("title", "设置")
            put("text", "WLAN")
            put("nodes", org.json.JSONArray().put(JSONObject().put("id", 1).put("text", "WLAN")))
            put("node_count", 1)
        }

        // 1. Outside continuity verification -> NON_WECHAT passes through untouched
        val normalFiltered = WeChatIsolationController.engine.filterObservationEnvelope(
            input = nonWeChatInput,
            rawEnvelope = rawNonWeChatEnvelope(),
            rawScreenshotB64 = "c2V0dGluZ3NfaW1n",
        )
        assertTrue(normalFiltered.decision.allowed)
        assertEquals(WeChatWindowSource.NON_WECHAT, normalFiltered.decision.source)
        assertFalse(normalFiltered.screenshotBlocked)
        assertEquals("c2V0dGluZ3NfaW1n", normalFiltered.screenshotB64)
        assertFalse(normalFiltered.envelope.getBoolean("isolation_blocked"))
        assertEquals(1, normalFiltered.envelope.getJSONArray("nodes").length())

        val normalDecision = WeChatIsolationController.engine.checkScreenshotAllowed(4_000_050L)
        assertTrue(normalDecision.allowed)
        val normalApplied = WeChatIsolationController.engine.applyDecisionToObservation(
            decision = normalDecision,
            rawEnvelope = rawNonWeChatEnvelope(),
            rawScreenshotB64 = "c2V0dGluZ3NfaW1n",
            nowMs = 4_000_050L,
        )
        assertEquals("c2V0dGluZ3NfaW1n", normalApplied.screenshotB64)
        assertEquals(1, normalApplied.envelope.getJSONArray("nodes").length())

        // 2. During continuity verification -> NON_WECHAT is denied & MUST redact nodes and screenshot on both paths
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerTitle,
            expectedStableContactId = customerWechatId,
            nowMs = 4_000_100L,
        )
        val begin = WeChatIsolationController.beginContinuityContactVerification(
            projectionSessionId = "proj_non_wx_redact",
            startedAtMs = 4_000_200L,
            nowMs = 4_000_200L,
            deviceId = deviceId,
        )
        assertTrue(begin.ok)

        val deniedFiltered = WeChatIsolationController.engine.filterObservationEnvelope(
            input = nonWeChatInput.copy(nowMs = 4_000_300L),
            rawEnvelope = rawNonWeChatEnvelope(),
            rawScreenshotB64 = "c2V0dGluZ3NfaW1n",
        )
        assertFalse(deniedFiltered.decision.allowed)
        assertEquals("CONTINUITY_VERIFICATION_ACTIVE", deniedFiltered.decision.errorCode)
        assertTrue(deniedFiltered.screenshotBlocked)
        assertNull(deniedFiltered.screenshotB64)
        assertTrue(deniedFiltered.envelope.getBoolean("isolation_blocked"))
        assertEquals(0, deniedFiltered.envelope.getJSONArray("nodes").length())
        assertEquals(0, deniedFiltered.envelope.getInt("node_count"))
        assertEquals(JSONObject.NULL, deniedFiltered.envelope.get("screenshot_b64"))

        val deniedCheckDecision = WeChatIsolationController.engine.checkScreenshotAllowed(4_000_350L)
        assertFalse(deniedCheckDecision.allowed)
        assertEquals(WeChatWindowSource.NON_WECHAT, deniedCheckDecision.source)
        assertEquals("CONTINUITY_VERIFICATION_ACTIVE", deniedCheckDecision.errorCode)
        val deniedApplied = WeChatIsolationController.engine.applyDecisionToObservation(
            decision = deniedCheckDecision,
            rawEnvelope = rawNonWeChatEnvelope(),
            rawScreenshotB64 = "c2V0dGluZ3NfaW1n",
            nowMs = 4_000_350L,
        )
        assertTrue(deniedApplied.screenshotBlocked)
        assertNull(deniedApplied.screenshotB64)
        assertTrue(deniedApplied.envelope.getBoolean("isolation_blocked"))
        assertEquals("CONTINUITY_VERIFICATION_ACTIVE", deniedApplied.envelope.getString("block_error_code"))
        assertEquals(0, deniedApplied.envelope.getJSONArray("nodes").length())
        assertEquals(0, deniedApplied.envelope.getInt("node_count"))
    }

    @Test
    fun windowIdConflictAndAccountContradictionImmediatelyInvalidateContinuityAcrossPassiveAndForegroundPathsWhileConsistentCrossWindowPasses() {
        val settings = baseSettings()
        WeChatIsolationController.applyManagedProfile(managedProfile(), settings)

        val listenerEvents = mutableListOf<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { listenerEvents += it }

        fun advanceToStep2(tag: String, baseTs: Long): WeChatGuardEngine.ContinuityVerificationSessionInfo {
            val primaryObs = WeChatIsolationController.engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowId = 101,
                    visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, isFocused = true, isActive = true, rootReadable = true)),
                    osWindowUserMatchPrimary = true,
                    nowMs = baseTs,
                )
            )
            assertTrue(primaryObs.allowed)
            WeChatIsolationController.engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = customerTitle,
                expectedStableContactId = customerWechatId,
                nowMs = baseTs + 10L,
            )
            val begin = WeChatIsolationController.beginContinuityContactVerification(
                projectionSessionId = "proj_$tag",
                startedAtMs = baseTs + 20L,
                nowMs = baseTs + 20L,
                deviceId = deviceId,
            )
            assertTrue(begin.reasonZh, begin.ok)
            val s = begin.session!!
            assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(s, baseTs + 30L, reportedWindowId = 101), meTabBlocks(), baseTs + 30L).ok)
            val step2 = WeChatIsolationController.stepContinuityContactVerification(envSnapshot(s, baseTs + 40L, reportedWindowId = 101), privateChatBlocks(), baseTs + 40L)
            assertTrue(step2.ok)
            assertEquals(ContinuityProofStage.NEED_CHAT_INFO, step2.stage)
            return s
        }

        val conflictingVisible = listOf(
            VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 109, isFocused = true, isActive = true, rootReadable = true, osWindowUserMatchPrimary = true)
        )
        val recoveringVisible = listOf(
            VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 101, isFocused = true, isActive = true, rootReadable = true, osWindowUserMatchPrimary = true)
        )

        // 1. Passive observation (`onWindowObservation` -> `detectWeChatWindowIdConflictLocked`)
        val sPassive = advanceToStep2("conflict_passive", 5_000_000L)
        val passiveEpoch = sPassive.epoch
        val passiveConflict = WeChatIsolationController.engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.LauncherUI",
                windowId = 101,
                visibleWindows = conflictingVisible,
                osWindowUserMatchPrimary = true,
                nowMs = 5_000_100L,
            )
        )
        assertFalse(passiveConflict.allowed)
        assertEquals("WECHAT_SOURCE_UNKNOWN", passiveConflict.errorCode)
        assertFalse(WeChatIsolationController.engine.hasActiveContinuityVerification())
        assertTrue(WeChatIsolationController.engine.currentContactVerificationEpoch() > passiveEpoch)
        // Recover to consistent windowId = 101: old continuity session MUST remain terminated & never emit verified
        assertTrue(
            WeChatIsolationController.engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowId = 101,
                    visibleWindows = recoveringVisible,
                    osWindowUserMatchPrimary = true,
                    nowMs = 5_000_200L,
                )
            ).allowed
        )
        val afterPassiveRecover = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(sPassive, 5_000_250L, reportedWindowId = 101),
            ocrBlocks = singleChatInfoBlocks(),
            nowMs = 5_000_250L,
        )
        assertFalse(afterPassiveRecover.ok)
        assertTrue(afterPassiveRecover.terminal)
        assertEquals("CONTINUITY_NOT_STARTED", afterPassiveRecover.errorCode)
        assertTrue(listenerEvents.none { it.step == "verified" })
        assertEquals("CONTINUITY_NOT_STARTED", listenerEvents.last().errorCode)
        listenerEvents.clear()

        // 2. Foreground change (`onForegroundOrWindowChanged` -> `detectWeChatWindowIdConflictLocked`)
        val sFg = advanceToStep2("conflict_fg", 5_100_000L)
        val fgEpoch = sFg.epoch
        val fgConflict = WeChatIsolationController.engine.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.LauncherUI",
            windowId = 101,
            nowMs = 5_100_100L,
            visibleWindows = conflictingVisible,
        )
        assertFalse(fgConflict.allowed)
        assertEquals("WECHAT_SOURCE_UNKNOWN", fgConflict.errorCode)
        assertFalse(WeChatIsolationController.engine.hasActiveContinuityVerification())
        assertTrue(WeChatIsolationController.engine.currentContactVerificationEpoch() > fgEpoch)
        assertTrue(
            WeChatIsolationController.engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowId = 101,
                    visibleWindows = recoveringVisible,
                    osWindowUserMatchPrimary = true,
                    nowMs = 5_100_200L,
                )
            ).allowed
        )
        val afterFgRecover = WeChatIsolationController.stepContinuityContactVerification(
            env = envSnapshot(sFg, 5_100_250L, reportedWindowId = 101),
            ocrBlocks = singleChatInfoBlocks(),
            nowMs = 5_100_250L,
        )
        assertFalse(afterFgRecover.ok)
        assertTrue(afterFgRecover.terminal)
        assertEquals("CONTINUITY_NOT_STARTED", afterFgRecover.errorCode)
        assertTrue(listenerEvents.none { it.step == "verified" })
        assertEquals("CONTINUITY_NOT_STARTED", listenerEvents.last().errorCode)
        listenerEvents.clear()

        // 3. Explicit account switch contradiction via verifyPrimaryFromLocalOcr invalidates active continuity too
        val sAcct = advanceToStep2("conflict_acct", 5_200_000L)
        val acctEpoch = sAcct.epoch
        val acctConflict = WeChatIsolationController.engine.verifyPrimaryFromLocalOcr("wxid_other_manager", windowId = 101, nowMs = 5_200_100L)
        assertFalse(acctConflict.allowed)
        assertEquals("IN_APP_ACCOUNT_SWITCHED", acctConflict.errorCode)
        assertFalse(WeChatIsolationController.engine.hasActiveContinuityVerification())
        assertTrue(WeChatIsolationController.engine.currentContactVerificationEpoch() > acctEpoch)
        // Restore expected primary account state before clean pass-through check
        assertTrue(WeChatIsolationController.engine.verifyPrimaryFromLocalOcr(boundWechatId, windowId = 101, nowMs = 5_200_150L).allowed)

        // 4. Positive control: matching windowId + temporary single unreadable transition + cross-window (101->102->103->102->101) completes all 6 steps
        val sOk = advanceToStep2("consistent_ok", 5_300_000L)
        val crossWinDec = WeChatIsolationController.engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI",
                windowId = 102,
                visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 102, isFocused = true, isActive = true, rootReadable = true, osWindowUserMatchPrimary = true)),
                osWindowUserMatchPrimary = true,
                nowMs = 5_300_050L,
            )
        )
        assertTrue(crossWinDec.allowed)
        WeChatIsolationController.engine.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI",
            windowId = 102,
            nowMs = 5_300_060L,
            visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 102, isFocused = true, isActive = true, rootReadable = true, osWindowUserMatchPrimary = true)),
        )
        assertEquals("", WeChatIsolationController.engine.lastOcrConsentFailureCode())
        assertTrue(WeChatIsolationController.engine.hasActiveContinuityVerification())
        assertFalse(
            WeChatIsolationController.engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.chatting.SingleChatInfoUI",
                    windowId = 102,
                    visibleWindows = listOf(VisibleWindowMeta(pkg = "", windowId = 102, isFocused = true, isActive = true, rootReadable = false)),
                    nowMs = 5_300_070L,
                )
            ).allowed
        )
        assertTrue(WeChatIsolationController.engine.hasActiveContinuityVerification())
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sOk, 5_300_100L, "com.tencent.mm.ui.chatting.SingleChatInfoUI", 102), singleChatInfoBlocks(), 5_300_100L).ok)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sOk, 5_300_150L, "com.tencent.mm.plugin.profile.ui.ContactInfoUI", 103), contactProfileBlocks(), 5_300_150L).ok)
        assertTrue(WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sOk, 5_300_200L, "com.tencent.mm.ui.chatting.SingleChatInfoUI", 102), singleChatInfoBlocks(), 5_300_200L).ok)
        val step6Ok = WeChatIsolationController.stepContinuityContactVerification(envSnapshot(sOk, 5_300_250L, reportedWindowId = 101), privateChatBlocks(), 5_300_250L)
        assertTrue(step6Ok.reasonZh, step6Ok.verified)
        assertEquals(1, listenerEvents.count { it.step == "verified" })
    }
}
