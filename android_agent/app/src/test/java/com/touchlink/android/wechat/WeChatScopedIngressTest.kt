package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.net.WsEventAckProtocol
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WeChatScopedIngressTest {
    private val deviceId = "dev_scope_1"
    private val primaryWxid = "wxid_cs_primary_scope"

    private fun baseSettings(
        subId: String = "",
        bindingVersion: Int = 0,
    ) = AgentSettings(
        deviceId = deviceId,
        deviceToken = "tok_scope_secret",
        wechatDualModeSameDevice = true,
        wechatCsCloneSlot = "primary",
        wechatCsBoundName = "受管主客服",
        wechatCsBoundId = primaryWxid,
        wechatCsSubscriptionId = subId,
        wechatCsBindingVersion = bindingVersion,
    )

    private fun managedProfile(
        subscriptionId: String = "sub_scope_1",
        bindingVersion: Int = 2,
        wechatId: String = primaryWxid,
    ) = WeChatManagedProfileState(
        active = true,
        syncStatus = ManagedProfileSyncStatus.SYNCED_PENDING_VERIFY,
        deviceId = deviceId,
        subscriptionId = subscriptionId,
        bindingVersion = bindingVersion,
        cloneSlot = "primary",
        wechatId = wechatId,
        wechatAccountName = "受管主客服",
        syncedAtMs = 10_000L,
    )

    @Before
    fun setUp() {
        AgentRuntime.clearLogs()
        WeChatIsolationController.setPrepareFlowActive(false)
        WeChatIsolationController.disableLiveReception("setup")
        WeChatIsolationController.clearManagedProfile(settings = baseSettings())
        WeChatIsolationController.syncSettings(baseSettings())
    }

    @After
    fun tearDown() {
        WeChatIsolationController.setPrepareFlowActive(false)
        WeChatIsolationController.disableLiveReception("teardown")
        WeChatIsolationController.clearManagedProfile(settings = baseSettings())
        AgentRuntime.clearLogs()
    }

    private fun node(
        id: Int,
        text: String = "",
        desc: String = "",
        cls: String = "TextView",
        res: String = "",
        bounds: IntArray = intArrayOf(120, 220, 720, 290),
        flags: List<String> = emptyList(),
        hint: String = "",
    ) = UiNodeSummary(
        id = id,
        cls = cls,
        res = res,
        text = text,
        desc = desc,
        bounds = bounds,
        flags = flags,
        win = "app",
        hint = hint,
    )

    private fun meTabNodes(wechatId: String = primaryWxid): List<UiNodeSummary> = listOf(
        node(1, text = "受管主客服", bounds = intArrayOf(220, 140, 620, 200)),
        node(2, text = "微信号：$wechatId", bounds = intArrayOf(220, 220, 760, 275)),
        node(3, text = "服务", bounds = intArrayOf(120, 420, 900, 500), flags = listOf("clickable")),
        node(4, text = "收藏", bounds = intArrayOf(120, 520, 900, 600), flags = listOf("clickable")),
        node(5, text = "朋友圈", bounds = intArrayOf(120, 620, 900, 700), flags = listOf("clickable")),
        node(6, text = "设置", bounds = intArrayOf(120, 800, 900, 880), flags = listOf("clickable")),
    )

    private fun privateChatNodes(
        customerName: String = "张女士",
        inboundText: String = "你好，咨询报价",
    ): List<UiNodeSummary> = listOf(
        node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")),
        node(2, text = customerName, bounds = intArrayOf(180, 55, 620, 125)),
        node(3, desc = "聊天信息", cls = "ImageButton", bounds = intArrayOf(890, 50, 975, 125), flags = listOf("clickable")),
        node(4, text = inboundText, bounds = intArrayOf(145, 280, 700, 340)),
        node(5, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
        node(6, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
    )

    private fun profileNodes(
        customerName: String = "张女士",
        stableWechatId: String = "wxid_cust_scope_01",
    ): List<UiNodeSummary> = listOf(
        node(1, desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 50, 95, 125), flags = listOf("clickable")),
        node(2, text = customerName, bounds = intArrayOf(240, 150, 640, 215)),
        node(3, text = "微信号：$stableWechatId", bounds = intArrayOf(240, 235, 760, 285)),
        node(4, text = "发消息", bounds = intArrayOf(200, 720, 880, 810), flags = listOf("clickable")),
    )

    private fun meTabOcr(wechatId: String = primaryWxid): List<OcrLineBlock> = listOf(
        OcrLineBlock("受管主客服", intArrayOf(220, 140, 620, 200), 0.96f),
        OcrLineBlock("微信号：$wechatId", intArrayOf(220, 220, 760, 275), 0.96f),
        OcrLineBlock("服务", intArrayOf(120, 420, 900, 500), 0.96f),
        OcrLineBlock("收藏", intArrayOf(120, 520, 900, 600), 0.96f),
        OcrLineBlock("朋友圈", intArrayOf(120, 620, 900, 700), 0.96f),
        OcrLineBlock("设置", intArrayOf(120, 800, 900, 880), 0.96f),
    )

    private fun profileOcr(
        customerName: String = "张女士",
        stableWechatId: String = "wxid_cust_scope_ocr",
    ): List<OcrLineBlock> = listOf(
        OcrLineBlock(customerName, intArrayOf(240, 150, 640, 215), 0.96f),
        OcrLineBlock("微信号：$stableWechatId", intArrayOf(240, 235, 760, 285), 0.96f),
        OcrLineBlock("设置备注和标签", intArrayOf(120, 420, 900, 500), 0.96f),
        OcrLineBlock("发消息", intArrayOf(200, 720, 880, 810), 0.96f),
    )

    private fun chatOcr(
        customerName: String = "张女士",
        inboundText: String = "OCR 历史消息",
    ): List<OcrLineBlock> = listOf(
        OcrLineBlock("返回", intArrayOf(20, 50, 95, 125), 0.95f),
        OcrLineBlock(customerName, intArrayOf(180, 55, 620, 125), 0.96f),
        OcrLineBlock("聊天信息", intArrayOf(890, 50, 975, 125), 0.95f),
        OcrLineBlock(inboundText, intArrayOf(145, 280, 700, 340), 0.96f, hasBubbleContainerProof = true),
        OcrLineBlock("发送", intArrayOf(800, 880, 960, 960), 0.95f),
    )

    private fun verifyPrimaryAndExtractManualContactA11y(
        customerName: String = "张女士",
        stableId: String = "wxid_cust_scope_01",
        nowStartMs: Long = 100_000L,
    ): ContactVerificationResult {
        val meIn = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            windowTitle = "微信",
            windowId = 101,
            nodeCount = 6,
            nodes = meTabNodes(),
            osWindowUserMatchPrimary = true,
            nowMs = nowStartMs,
        )
        val start = WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = customerName,
            nowMs = nowStartMs,
        )
        assertFalse(start.step == "blocked")
        val meDecision = WeChatIsolationController.engine.onWindowObservation(meIn)
        assertTrue(meDecision.allowed)

        val chatStep = WeChatIsolationController.engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.chatting.ChattingUI",
                windowTitle = customerName,
                windowId = 101,
                nodeCount = 6,
                nodes = privateChatNodes(customerName),
                osWindowUserMatchPrimary = true,
                nowMs = nowStartMs + 500L,
            )
        )
        assertEquals("need_contact_profile", chatStep.step)

        return WeChatIsolationController.engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowTitle = customerName,
                windowId = 101,
                nodeCount = 4,
                nodes = profileNodes(customerName, stableId),
                osWindowUserMatchPrimary = true,
                nowMs = nowStartMs + 1_000L,
            )
        )
    }

    @Test
    fun legacyAndScopedWireSerializationAcrossManualA11yAndOcrPaths() {
        val legacyEngine = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                csSlot = "primary",
                boundAccountName = "旧版个人客服",
                boundWechatId = primaryWxid,
            )
        )
        legacyEngine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "张女士",
            nowMs = 50_000L,
        )
        val legMe = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            windowId = 51,
            nodeCount = 6,
            nodes = meTabNodes(),
            osWindowUserMatchPrimary = true,
            nowMs = 50_000L,
        )
        legacyEngine.onWindowObservation(legMe)
        legacyEngine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 51,
                nodeCount = 6,
                nodes = privateChatNodes(),
                osWindowUserMatchPrimary = true,
                nowMs = 50_200L,
            )
        )
        val legVerify = legacyEngine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 51,
                nodeCount = 4,
                nodes = profileNodes(),
                osWindowUserMatchPrimary = true,
                nowMs = 50_400L,
            )
        )
        assertTrue(legVerify.ok)
        val legPayload = legVerify.eventPayload!!
        assertFalse(legPayload.has("subscription_id"))
        assertFalse(legPayload.has("binding_version"))
        assertFalse(CAPABILITY_WECHAT_SCOPED_INGRESS_V1 in legacyEngine.evaluateCapabilities(a11yEnabled = true, nowMs = 50_500L).capabilities)

        val legBkf = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 51,
                nodeCount = 6,
                nodes = privateChatNodes(),
                osWindowUserMatchPrimary = true,
                nowMs = 50_600L,
            ),
            targetCustomerName = "张女士",
            guardDecision = legacyEngine.checkScreenshotAllowed(50_600L),
            expectedWechatId = primaryWxid,
            bindingSnapshot = legacyEngine.currentBindingSnapshot(),
        )
        assertTrue(legBkf.ok)
        val legBkfWire = legBkf.toWirePayload()
        assertFalse(legBkfWire.has("subscription_id"))
        assertFalse(legBkfWire.has("binding_version"))

        WeChatIsolationController.applyManagedProfile(managedProfile(subscriptionId = "sub_scope_1", bindingVersion = 4), baseSettings())
        val a11yVerify = verifyPrimaryAndExtractManualContactA11y()
        assertTrue(a11yVerify.reasonZh, a11yVerify.ok)
        val a11yVerifyJson = JSONObject(
            WsEventAckProtocol.buildValidatedEventPushFrameText("evt_ctv_1", "WECHAT_CONTACT_VERIFIED", a11yVerify.eventPayload!!)
        ).getJSONObject("params").getJSONObject("payload")
        assertEquals("sub_scope_1", a11yVerifyJson.getString("subscription_id"))
        assertEquals(4, parsePositiveBindingVersion(a11yVerifyJson, "binding_version"))

        val snap = WeChatIsolationController.captureBindingSnapshot(baseSettings())
        val a11yExtract = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 101,
                nodeCount = 6,
                nodes = privateChatNodes(),
                osWindowUserMatchPrimary = true,
                nowMs = 101_500L,
            ),
            targetCustomerName = "张女士",
            guardDecision = WeChatIsolationController.engine.checkScreenshotAllowed(101_500L),
            expectedWechatId = primaryWxid,
            bindingSnapshot = snap,
        )
        assertTrue(a11yExtract.errorReasonZh, a11yExtract.ok)
        val a11yBkfWire = JSONObject(
            WsEventAckProtocol.buildValidatedEventPushFrameText(
                "evt_bkf_1",
                "WECHAT_CHAT_BACKFILL",
                a11yExtract.toWirePayload(),
            )
        ).getJSONObject("params").getJSONObject("payload")
        assertEquals("sub_scope_1", a11yBkfWire.getString("subscription_id"))
        assertEquals(4, parsePositiveBindingVersion(a11yBkfWire, "binding_version"))
        assertTrue(a11yBkfWire.getBoolean("history_only"))
        assertFalse(a11yBkfWire.getBoolean("auto_reply_allowed"))
        assertEquals("primary", a11yBkfWire.getString("wechat_clone_slot"))

        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "张女士",
            nowMs = 102_000L,
        )
        val ocrResDenied = WeChatIsolationController.engine.stepContactVerificationFromOcr(
            ocrBlocks = profileOcr(),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 102, nowMs = 102_050L),
            explicitOneTimeUserConsent = false,
        )
        assertFalse(ocrResDenied.ok)
        assertEquals("SCREEN_CONSENT_REQUIRED", ocrResDenied.errorCode)

        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "张女士",
            nowMs = 102_100L,
        )
        WeChatIsolationController.engine.stepContactVerificationFromOcr(
            ocrBlocks = meTabOcr(),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 102, nowMs = 102_150L),
            explicitOneTimeUserConsent = true,
        )
        WeChatIsolationController.engine.stepContactVerificationFromOcr(
            ocrBlocks = chatOcr(),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 102, nowMs = 102_200L),
            explicitOneTimeUserConsent = true,
        )
        val ocrVerify = WeChatIsolationController.engine.stepContactVerificationFromOcr(
            ocrBlocks = profileOcr(),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 102, nowMs = 102_250L),
            explicitOneTimeUserConsent = true,
        )
        assertTrue(ocrVerify.reasonZh, ocrVerify.ok)
        val ocrVerifyPayload = ocrVerify.eventPayload!!
        assertEquals("sub_scope_1", ocrVerifyPayload.getString("subscription_id"))
        assertEquals(4, parsePositiveBindingVersion(ocrVerifyPayload, "binding_version"))
        assertEquals("explicit_one_time_user_consent", ocrVerifyPayload.getString("capture_consent_mode"))

        val ocrExtract = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = chatOcr(),
            targetCustomerName = "张女士",
            guardDecision = WeChatIsolationController.engine.checkScreenshotAllowed(102_300L),
            expectedWechatId = primaryWxid,
            bindingSnapshot = snap,
        )
        assertTrue(ocrExtract.errorReasonZh, ocrExtract.ok)
        val ocrWire = ocrExtract.toWirePayload(captureConsentMode = "explicit_one_time_user_consent")
        assertEquals("sub_scope_1", ocrWire.getString("subscription_id"))
        assertEquals(4, parsePositiveBindingVersion(ocrWire, "binding_version"))
        assertEquals("explicit_one_time_user_consent", ocrWire.getString("capture_consent_mode"))
    }

    @Test
    fun rebindBeforeSendAndDelayedPreRebindReceiptsNeverMutateOrAdoptNewConfig() {
        WeChatIsolationController.applyManagedProfile(managedProfile(subscriptionId = "sub_rebind_1", bindingVersion = 2), baseSettings())
        val v2Verify = verifyPrimaryAndExtractManualContactA11y(nowStartMs = 200_000L)
        assertTrue(v2Verify.ok)
        val v2Payload = v2Verify.eventPayload!!
        val v2SessId = v2Verify.session!!.verificationId
        val v2Snap = WeChatIsolationController.captureBindingSnapshot(baseSettings())
        val v2Extract = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 101,
                nodeCount = 6,
                nodes = privateChatNodes(),
                osWindowUserMatchPrimary = true,
                nowMs = 201_200L,
            ),
            targetCustomerName = "张女士",
            guardDecision = WeChatIsolationController.engine.checkScreenshotAllowed(201_200L),
            expectedWechatId = primaryWxid,
            bindingSnapshot = v2Snap,
        )
        assertTrue(v2Extract.ok)

        WeChatIsolationController.applyManagedProfile(managedProfile(subscriptionId = "sub_rebind_1", bindingVersion = 3), baseSettings())
        assertEquals("sub_rebind_1", v2Payload.getString("subscription_id"))
        assertEquals(2, v2Payload.getInt("binding_version"))
        val v2WireAfterRebind = v2Extract.toWirePayload()
        assertEquals("sub_rebind_1", v2WireAfterRebind.getString("subscription_id"))
        assertEquals(2, v2WireAfterRebind.getInt("binding_version"))
        assertFalse(WeChatIsolationController.isContactSessionValidBeforeSend(v2SessId) { baseSettings() })
        assertFalse(WeChatIsolationController.isBindingSnapshotStillCurrent(v2Snap, baseSettings()))

        val v3Verify = verifyPrimaryAndExtractManualContactA11y(
            customerName = "新客户李先生",
            stableId = "wxid_cust_v3",
            nowStartMs = 210_000L,
        )
        assertTrue(v3Verify.ok)
        val v3SessId = v3Verify.session!!.verificationId
        val confirmV3 = WeChatIsolationController.confirmContactVerificationFromServer(
            localVerificationId = v3SessId,
            ack = JSONObject()
                .put("ok", true)
                .put("contact_verification_id", "cv_srv_v3")
                .put("subscription_id", "sub_rebind_1")
                .put("binding_version", 3),
            error = null,
            loadSettings = { baseSettings() },
            nowMs = 211_500L,
        )
        assertTrue(confirmV3.ok)
        assertEquals("cv_srv_v3", WeChatIsolationController.engine.getActiveVerifiedContact(211_600L)?.serverVerificationId)

        val delayedV2Ok = WeChatIsolationController.confirmContactVerificationFromServer(
            localVerificationId = v2SessId,
            ack = JSONObject()
                .put("ok", true)
                .put("contact_verification_id", "cv_srv_v2_late")
                .put("subscription_id", "sub_rebind_1")
                .put("binding_version", 2),
            error = null,
            loadSettings = { baseSettings() },
            nowMs = 211_700L,
        )
        assertFalse(delayedV2Ok.ok)
        assertTrue(delayedV2Ok.staleSessionIgnored)

        val delayedV2Err = WeChatIsolationController.confirmContactVerificationFromServer(
            localVerificationId = v2SessId,
            ack = JSONObject()
                .put("ok", false)
                .put("error_code", "BINDING_VERSION_MISMATCH")
                .put("error_detail", "旧绑定版本已过期"),
            error = null,
            loadSettings = { baseSettings() },
            nowMs = 211_800L,
        )
        assertFalse(delayedV2Err.ok)
        assertTrue(delayedV2Err.staleSessionIgnored)

        val activeAfterDelayed = WeChatIsolationController.engine.getActiveVerifiedContact(211_900L)
        assertNotNull(activeAfterDelayed)
        assertEquals("cv_srv_v3", activeAfterDelayed!!.serverVerificationId)
        assertEquals("wxid_cust_v3", activeAfterDelayed.stableContactId)
        assertEquals(3, activeAfterDelayed.bindingVersion)

        val delayedBkf = WeChatIsolationController.confirmBackfillFromServer(
            extract = v2Extract,
            ack = JSONObject().put("ok", true).put("ingested_count", 1),
            error = null,
            loadSettings = { baseSettings() },
        )
        assertFalse(delayedBkf.ok)
        assertTrue(delayedBkf.staleSessionIgnored)
        assertTrue(WeChatIsolationController.engine.snapshotBackfillDedupKeys().isEmpty())

        val v3Snap = WeChatIsolationController.captureBindingSnapshot(baseSettings())
        val v3Extract = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 101,
                nodeCount = 6,
                nodes = privateChatNodes(customerName = "张女士"),
                osWindowUserMatchPrimary = true,
                nowMs = 212_000L,
            ),
            targetCustomerName = "张女士",
            guardDecision = WeChatIsolationController.engine.checkScreenshotAllowed(212_000L),
            expectedWechatId = primaryWxid,
            alreadyCapturedKeys = WeChatIsolationController.engine.snapshotBackfillDedupKeys(),
            priorViewportsByScope = WeChatIsolationController.engine.snapshotBackfillViewports(),
            bindingSnapshot = v3Snap,
        )
        assertTrue(v3Extract.ok)
        assertNotEquals(v2Extract.scopeKey, v3Extract.scopeKey)
        val okBkf = WeChatIsolationController.confirmBackfillFromServer(
            extract = v3Extract,
            ack = JSONObject()
                .put("ok", true)
                .put("subscription_id", "sub_rebind_1")
                .put("binding_version", 3)
                .put("ingested_count", 1),
            error = null,
            loadSettings = { baseSettings() },
        )
        assertTrue(okBkf.ok)
        assertEquals(1, WeChatIsolationController.engine.snapshotBackfillDedupKeys().size)
    }

    @Test
    fun lostOrPartialBindingConfigNeverDowngradesToLegacyFormat() {
        val partialEngine = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                csSlot = "primary",
                boundWechatId = primaryWxid,
                subscriptionId = "sub_partial",
                bindingVersion = null,
                managedProfileActive = false,
            )
        )
        val startPartial = partialEngine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "张女士",
        )
        assertFalse(startPartial.ok)
        assertEquals("BINDING_VERSION_REQUIRED", startPartial.errorCode)

        val managedLostEngine = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                csSlot = "primary",
                boundWechatId = primaryWxid,
                subscriptionId = "",
                bindingVersion = null,
                managedProfileActive = true,
            )
        )
        val startManagedLost = managedLostEngine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "张女士",
        )
        assertFalse(startManagedLost.ok)
        assertEquals("SUBSCRIPTION_ID_REQUIRED", startManagedLost.errorCode)

        val partialSnap = WeChatBindingSnapshot(
            subscriptionId = "sub_partial",
            bindingVersion = 0,
            managedProfileActive = false,
        )
        val partialA11y = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 1,
                nodeCount = 6,
                nodes = privateChatNodes(),
                osWindowUserMatchPrimary = true,
            ),
            targetCustomerName = "张女士",
            guardDecision = GuardDecision(allowed = true, source = WeChatWindowSource.PRIMARY_VERIFIED, observedWechatId = primaryWxid, inAppAccountVerified = true),
            expectedWechatId = primaryWxid,
            bindingSnapshot = partialSnap,
        )
        assertFalse(partialA11y.ok)
        assertEquals("BINDING_VERSION_REQUIRED", partialA11y.errorCode)

        val lostWire = ChatBackfillExtractResult(
            ok = true,
            targetCustomerName = "张女士",
            observedHeaderTitle = "张女士",
            sourceMode = "real_device_a11y",
            verifiedWechatId = primaryWxid,
            managedProfileActive = true,
            subscriptionId = "",
            bindingVersion = null,
        )
        val thrown = runCatching { lostWire.toWirePayload() }.exceptionOrNull()
        assertNotNull(thrown)
        assertTrue(thrown!!.message.orEmpty().contains("SUBSCRIPTION_ID_REQUIRED"))

        WeChatIsolationController.applyManagedProfile(managedProfile(subscriptionId = "sub_drop_1", bindingVersion = 2), baseSettings())
        val preDropVerify = verifyPrimaryAndExtractManualContactA11y(nowStartMs = 300_000L)
        assertTrue(preDropVerify.ok)
        val preDropSessId = preDropVerify.session!!.verificationId
        val preDropSnap = WeChatIsolationController.captureBindingSnapshot(baseSettings())

        WeChatIsolationController.clearManagedProfile("配置下发丢失", baseSettings())
        assertFalse(WeChatIsolationController.isContactSessionValidBeforeSend(preDropSessId) { baseSettings() })
        assertFalse(WeChatIsolationController.isBindingSnapshotStillCurrent(preDropSnap, baseSettings()))
        assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(301_500L))
    }

    @Test
    fun autoPrepareCarriesOriginSnapshotAndRejectsDowngradedOrConflictAck() = runBlocking {
        WeChatIsolationController.applyManagedProfile(managedProfile(subscriptionId = "sub_prep_scope", bindingVersion = 7), baseSettings())
        val req = PreparePrivateChatRequest(
            subscriptionId = "sub_prep_scope",
            bindingVersion = 7,
            verifiedWechatId = primaryWxid,
            stableContactId = "wxid_cust_prep_scope",
            displayName = "张女士",
            role = ContactVerificationRole.CUSTOMER,
        )
        WeChatIsolationController.engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 201,
                nodeCount = 6,
                nodes = meTabNodes(),
                osWindowUserMatchPrimary = true,
                nowMs = 400_000L,
            )
        )
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "张女士",
            nowMs = 400_100L,
            expectedStableContactId = req.stableContactId,
        )
        val anchorRes = WeChatIsolationController.stepContactVerificationForPrepare(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.chatting.ChattingUI",
                windowId = 201,
                nodeCount = 6,
                nodes = privateChatNodes("张女士"),
                osWindowUserMatchPrimary = true,
                nowMs = 400_200L,
            )
        )
        assertEquals("need_contact_profile", anchorRes.step)
        val profRes = WeChatIsolationController.stepContactVerificationForPrepare(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 201,
                nodeCount = 4,
                nodes = profileNodes("张女士", req.stableContactId),
                osWindowUserMatchPrimary = true,
                nowMs = 400_300L,
            )
        )
        assertTrue(profRes.ok)
        val payload = profRes.eventPayload!!
        assertEquals("sub_prep_scope", payload.getString("subscription_id"))
        assertEquals(7, parsePositiveBindingVersion(payload, "binding_version"))

        val oldServerConfirm = WeChatIsolationController.confirmContactVerificationFromServer(
            localVerificationId = profRes.session!!.verificationId,
            ack = JSONObject()
                .put("ok", true)
                .put("contact_verification_id", "cv_old_srv_compat")
                .put("subscription_id", "sub_prep_scope"),
            error = null,
            loadSettings = { baseSettings() },
            nowMs = 400_400L,
        )
        assertTrue(oldServerConfirm.ok)
        assertEquals("sub_prep_scope", WeChatIsolationController.engine.getActiveVerifiedContact(400_450L)?.subscriptionId)
        assertEquals(7, WeChatIsolationController.engine.getActiveVerifiedContact(400_450L)?.bindingVersion)
    }
}
