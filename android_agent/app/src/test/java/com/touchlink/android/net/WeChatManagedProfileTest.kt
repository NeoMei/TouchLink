package com.touchlink.android.net

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.wechat.ManagedProfileSyncStatus
import com.touchlink.android.wechat.WECHAT_PACKAGE
import com.touchlink.android.wechat.WeChatIsolationController
import com.touchlink.android.wechat.WeChatManagedProfileState
import com.touchlink.android.wechat.WeChatPrivacySanitizer
import com.touchlink.android.wechat.WindowObservationInput
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

class WeChatManagedProfileTest {
    private val manualSettings = AgentSettings(
        deviceId = "dev_managed_1",
        deviceToken = "dev_tok_secret_12345",
        sessionJwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyXzEifQ.sig_secret_abc",
        userDisplayName = "alice_operator",
        wechatDualModeSameDevice = true,
        wechatCsCloneSlot = "primary",
        wechatCsBoundName = "手动客服名",
        wechatCsBoundId = "wxid_manual_only",
        wechatCsSubscriptionId = "sub_manual_1",
        wechatCsBindingVersion = 1,
    )

    @Before
    fun setUp() {
        AgentRuntime.clearLogs()
        AgentRuntime.setPersonalJwtExpired(false)
        WeChatIsolationController.clearManagedProfile(settings = manualSettings)
        WeChatIsolationController.syncSettings(manualSettings)
    }

    @After
    fun tearDown() {
        WeChatIsolationController.clearManagedProfile(settings = manualSettings)
        AgentRuntime.setPersonalJwtExpired(false)
        AgentRuntime.clearLogs()
    }

    private fun meTabNodes(wechatId: String, nickname: String): List<UiNodeSummary> = listOf(
        UiNodeSummary(1, "TextView", "", nickname, "", intArrayOf(220, 140, 620, 200), emptyList()),
        UiNodeSummary(2, "TextView", "", "微信号：$wechatId", "", intArrayOf(220, 220, 760, 275), emptyList()),
        UiNodeSummary(3, "TextView", "", "服务", "", intArrayOf(120, 420, 900, 500), listOf("clickable")),
        UiNodeSummary(4, "TextView", "", "收藏", "", intArrayOf(120, 520, 900, 600), listOf("clickable")),
        UiNodeSummary(5, "TextView", "", "朋友圈", "", intArrayOf(120, 620, 900, 700), listOf("clickable")),
        UiNodeSummary(6, "TextView", "", "设置", "", intArrayOf(120, 800, 900, 880), listOf("clickable")),
    )

    private fun verifyPrimaryMeTab(wechatId: String, nickname: String, windowId: Int = 101) {
        val input = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            windowTitle = "微信",
            windowId = windowId,
            nodeCount = 6,
            nodes = meTabNodes(wechatId, nickname),
            osWindowUserMatchPrimary = true,
            nowMs = 100_000L,
        )
        val decision = WeChatIsolationController.engine.onWindowObservation(input)
        WeChatIsolationController.updateRuntimeVerification(decision)
    }

    private fun managedJson(
        enabled: Boolean = true,
        deviceId: String = "dev_managed_1",
        subscriptionId: String = "sub_managed_9",
        bindingVersion: Any? = 3,
        slot: String = "primary",
        wechatId: String = "wxid_managed_primary",
        accountName: String = "受管客服主号",
    ): JSONObject {
        return JSONObject().apply {
            put("enabled", enabled)
            put("device_id", deviceId)
            put("subscription_id", subscriptionId)
            if (bindingVersion != null) {
                put("binding_version", bindingVersion)
            }
            put("wechat_clone_slot", slot)
            put("wechat_id", wechatId)
            put("wechat_account_name", accountName)
        }
    }

    @Test
    fun capabilityDeclarationAndHeartbeatIdGatingMatchContract() {
        val caps = WsManagedProfileProtocol.withManagedProfileCapability(listOf("intent", "a11y"))
        assertEquals(listOf("intent", "a11y", "wechat_managed_profile_v1"), caps)
        assertEquals(caps, WsManagedProfileProtocol.withManagedProfileCapability(caps))

        val hbWithCap = WsManagedProfileProtocol.buildHeartbeatFrame("hb_101", JSONObject().put("paused", false), caps)
        assertEquals("hb_101", hbWithCap.optString("id"))
        assertEquals("device.heartbeat", hbWithCap.optString("method"))

        val hbWithoutCap = WsManagedProfileProtocol.buildHeartbeatFrame("hb_102", JSONObject().put("paused", false), listOf("intent"))
        assertFalse(hbWithoutCap.has("id"))

        val beforeManagedCaps = WsManagedProfileProtocol.withScopedIngressCapabilities(
            capabilities = listOf("intent", "a11y"),
            managedProfileActive = false,
        )
        assertFalse("wechat_scoped_ingress_v1" in beforeManagedCaps)
        assertTrue("wechat_managed_profile_v1" in beforeManagedCaps)

        val afterManagedCaps = WsManagedProfileProtocol.withScopedIngressCapabilities(
            capabilities = beforeManagedCaps,
            managedProfileActive = true,
        )
        assertTrue("wechat_scoped_ingress_v1" in afterManagedCaps)
        assertEquals(
            listOf("intent", "a11y", "wechat_managed_profile_v1"),
            WsManagedProfileProtocol.withScopedIngressCapabilities(afterManagedCaps, managedProfileActive = false),
        )
    }

    @Test
    fun newConnectionDeclaresScopedIngressOnlyAfterReceivingValidManagedProfile() {
        val mgr = WsManagedProfileSessionManager(nowProvider = { 15_000L })
        val connId = mgr.openConnection("dev_managed_1", hasDeviceAuth = true)
        assertFalse(WeChatIsolationController.hasActiveManagedProfile("dev_managed_1"))
        val registerCaps = WsManagedProfileProtocol.withScopedIngressCapabilities(
            capabilities = WeChatIsolationController.engine.evaluateCapabilities(a11yEnabled = true).capabilities,
            managedProfileActive = WeChatIsolationController.hasActiveManagedProfile("dev_managed_1"),
        )
        assertFalse("wechat_scoped_ingress_v1" in registerCaps)

        mgr.recordRegisterRequest(connId, "reg_sc_1")
        val legacyRegResp = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", "reg_sc_1")
            .put("result", JSONObject().put("ok", true).put("device_id", "dev_managed_1"))
        mgr.handleRegisterResponse(connId, "reg_sc_1", legacyRegResp, "dev_managed_1", true)
        assertFalse(WeChatIsolationController.hasActiveManagedProfile("dev_managed_1"))
        assertFalse(
            "wechat_scoped_ingress_v1" in WsManagedProfileProtocol.withScopedIngressCapabilities(
                WeChatIsolationController.engine.evaluateCapabilities(a11yEnabled = true).capabilities,
                managedProfileActive = false,
            )
        )

        mgr.handlePeerManagedProfile(
            connectionId = connId,
            reqId = "srv_sc_push",
            params = managedJson(bindingVersion = 6),
            latestDeviceId = "dev_managed_1",
            latestHasDeviceAuth = true,
        )
        assertTrue(WeChatIsolationController.hasActiveManagedProfile("dev_managed_1"))
        val updatedEngineCaps = WeChatIsolationController.engine.evaluateCapabilities(
            a11yEnabled = true,
            managedProfileActive = true,
        ).capabilities
        assertTrue("wechat_scoped_ingress_v1" in updatedEngineCaps)
        val noA11yCaps = WeChatIsolationController.engine.evaluateCapabilities(
            a11yEnabled = false,
            managedProfileActive = true,
        ).capabilities
        assertTrue("wechat_scoped_ingress_v1" in noA11yCaps)

        mgr.handlePeerManagedProfile(
            connectionId = connId,
            reqId = "srv_sc_revoke",
            params = JSONObject().put("enabled", false).put("device_id", "dev_managed_1"),
            latestDeviceId = "dev_managed_1",
            latestHasDeviceAuth = true,
        )
        assertFalse(WeChatIsolationController.hasActiveManagedProfile("dev_managed_1"))
        assertFalse(
            "wechat_scoped_ingress_v1" in WeChatIsolationController.engine.evaluateCapabilities(
                a11yEnabled = true,
                managedProfileActive = false,
            ).capabilities
        )
    }

    @Test
    fun legacyServerWithoutManagedProfileFieldRemainsFullyCompatible() {
        val mgr = WsManagedProfileSessionManager(nowProvider = { 10_000L })
        val connId = mgr.openConnection("dev_managed_1", hasDeviceAuth = true)
        assertTrue(mgr.recordRegisterRequest(connId, "reg_old_1"))

        val regResp = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", "reg_old_1")
            .put(
                "result",
                JSONObject()
                    .put("ok", true)
                    .put("device_id", "dev_managed_1")
                    .put("server_protocol_version", "1.1")
                    .put("heartbeat_interval_sec", 15)
            )
        val regMatch = mgr.handleRegisterResponse(connId, "reg_old_1", regResp, "dev_managed_1", true)
        assertEquals(WsManagedProfileSessionManager.RegisterMatchResult.Matched(ok = true), regMatch)
        assertFalse(AgentRuntime.wechatManagedProfile.value.active)
        assertEquals(ManagedProfileSyncStatus.NONE, AgentRuntime.wechatManagedProfile.value.syncStatus)
        assertEquals("wxid_manual_only", WeChatIsolationController.effectiveBoundWechatId(manualSettings))

        for (i in 1..40) {
            assertTrue(mgr.recordHeartbeatRequest(connId, "hb_unanswered_$i"))
        }
        assertTrue(mgr.recordHeartbeatRequest(connId, "hb_latest"))
        val hbResp = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", "hb_latest")
            .put("result", JSONObject().put("ok", true))
        val hbMatch = mgr.handleHeartbeatResponse(connId, "hb_latest", hbResp, "dev_managed_1", true)
        assertEquals(WsManagedProfileSessionManager.HeartbeatMatchResult.Matched(applied = false, cleared = false), hbMatch)
        assertFalse(AgentRuntime.wechatManagedProfile.value.active)
        assertEquals("wxid_manual_only", WeChatIsolationController.effectiveBoundWechatId(manualSettings))
    }

    @Test
    fun registerAndHeartbeatSyncManagedProfilePendingVerificationWithoutMarkingVerified() {
        verifyPrimaryMeTab("wxid_manual_only", "手动客服名")
        assertTrue(AgentRuntime.wechatPrimaryVerified.value)

        val mgr = WsManagedProfileSessionManager(nowProvider = { 20_000L })
        val connId = mgr.openConnection("dev_managed_1", hasDeviceAuth = true)
        mgr.recordRegisterRequest(connId, "reg_1")

        val regResp = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", "reg_1")
            .put(
                "result",
                JSONObject()
                    .put("ok", true)
                    .put("device_id", "dev_managed_1")
                    .put("wechat_managed_profile", managedJson(bindingVersion = 3))
            )
        val regRes = mgr.handleRegisterResponse(connId, "reg_1", regResp, "dev_managed_1", true)
        assertEquals(WsManagedProfileSessionManager.RegisterMatchResult.Matched(ok = true), regRes)

        val state = AgentRuntime.wechatManagedProfile.value
        assertTrue(state.active)
        assertEquals(ManagedProfileSyncStatus.SYNCED_PENDING_VERIFY, state.syncStatus)
        assertEquals("sub_managed_9", state.subscriptionId)
        assertEquals(3, state.bindingVersion)
        assertEquals("primary", state.cloneSlot)
        assertEquals("wxid_managed_primary", state.wechatId)
        assertFalse(AgentRuntime.wechatPrimaryVerified.value)
        assertEquals("wxid_managed_primary", WeChatIsolationController.effectiveBoundWechatId(manualSettings))
        assertEquals("wxid_manual_only", manualSettings.wechatCsBoundId)

        verifyPrimaryMeTab("wxid_managed_primary", "受管客服主号")
        assertTrue(AgentRuntime.wechatPrimaryVerified.value)

        mgr.recordHeartbeatRequest(connId, "hb_same")
        val sameHbResp = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", "hb_same")
            .put(
                "result",
                JSONObject()
                    .put("ok", true)
                    .put("device_id", "dev_managed_1")
                    .put("wechat_managed_profile", managedJson(bindingVersion = 3))
            )
        mgr.handleHeartbeatResponse(connId, "hb_same", sameHbResp, "dev_managed_1", true)
        assertTrue(AgentRuntime.wechatPrimaryVerified.value)

        val replayHb = mgr.handleHeartbeatResponse(connId, "hb_same", sameHbResp, "dev_managed_1", true)
        assertEquals(WsManagedProfileSessionManager.HeartbeatMatchResult.NotMatched, replayHb)

        mgr.recordHeartbeatRequest(connId, "hb_bump")
        val bumpHbResp = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", "hb_bump")
            .put(
                "result",
                JSONObject()
                    .put("ok", true)
                    .put("device_id", "dev_managed_1")
                    .put("wechat_managed_profile", managedJson(bindingVersion = 4))
            )
        val bumpRes = mgr.handleHeartbeatResponse(connId, "hb_bump", bumpHbResp, "dev_managed_1", true)
        assertEquals(WsManagedProfileSessionManager.HeartbeatMatchResult.Matched(applied = true, cleared = false), bumpRes)
        assertEquals(4, AgentRuntime.wechatManagedProfile.value.bindingVersion)
        assertFalse(AgentRuntime.wechatPrimaryVerified.value)
    }

    @Test
    fun peerWeChatManagedProfileRequestAndRevocationCompatibility() {
        val mgr = WsManagedProfileSessionManager(nowProvider = { 30_000L })
        val connId = mgr.openConnection("dev_managed_1", hasDeviceAuth = true)

        val earlyReply = mgr.handlePeerManagedProfile(
            connectionId = connId,
            reqId = "srv_1",
            params = managedJson(),
            latestDeviceId = "dev_managed_1",
            latestHasDeviceAuth = true,
        )
        assertNotNull(earlyReply)
        assertTrue(earlyReply!!.has("error"))
        assertFalse(AgentRuntime.wechatManagedProfile.value.active)

        mgr.recordRegisterRequest(connId, "reg_ok")
        mgr.handleRegisterResponse(
            connId,
            "reg_ok",
            JSONObject().put("id", "reg_ok").put("result", JSONObject().put("ok", true)),
            "dev_managed_1",
            true,
        )

        val wrappedReply = mgr.handlePeerManagedProfile(
            connectionId = connId,
            reqId = "srv_2",
            params = JSONObject().put("wechat_managed_profile", managedJson(bindingVersion = 5)),
            latestDeviceId = "dev_managed_1",
            latestHasDeviceAuth = true,
        )
        assertNotNull(wrappedReply)
        assertTrue(wrappedReply!!.optJSONObject("result")?.optBoolean("ok") == true)
        assertTrue(AgentRuntime.wechatManagedProfile.value.active)
        assertEquals(5, AgentRuntime.wechatManagedProfile.value.bindingVersion)

        verifyPrimaryMeTab("wxid_managed_primary", "受管客服主号")
        assertTrue(AgentRuntime.wechatPrimaryVerified.value)

        val disableReply = mgr.handlePeerManagedProfile(
            connectionId = connId,
            reqId = "srv_3",
            params = JSONObject().put("enabled", false).put("device_id", "dev_managed_1"),
            latestDeviceId = "dev_managed_1",
            latestHasDeviceAuth = true,
        )
        assertTrue(disableReply!!.optJSONObject("result")?.optBoolean("cleared") == true)
        assertFalse(AgentRuntime.wechatManagedProfile.value.active)
        assertFalse(AgentRuntime.wechatPrimaryVerified.value)
        assertEquals("wxid_manual_only", WeChatIsolationController.effectiveBoundWechatId(manualSettings))
    }

    @Test
    fun strictValidationRejectsMismatchedDeviceSlotVersionAndUnauthenticatedChannel() {
        val mgr = WsManagedProfileSessionManager(nowProvider = { 40_000L })
        val connId = mgr.openConnection("dev_managed_1", hasDeviceAuth = true)
        mgr.recordRegisterRequest(connId, "reg_1")
        mgr.handleRegisterResponse(
            connId,
            "reg_1",
            JSONObject().put("id", "reg_1").put("result", JSONObject().put("ok", true).put("wechat_managed_profile", managedJson(bindingVersion = 4))),
            "dev_managed_1",
            true,
        )
        assertTrue(AgentRuntime.wechatManagedProfile.value.active)

        val downgrade = mgr.handlePeerManagedProfile(
            connectionId = connId,
            reqId = "srv_down",
            params = managedJson(bindingVersion = 3),
            latestDeviceId = "dev_managed_1",
            latestHasDeviceAuth = true,
        )
        assertEquals("STALE_BINDING_VERSION", downgrade!!.optJSONObject("error")?.optString("message"))
        assertEquals(4, AgentRuntime.wechatManagedProfile.value.bindingVersion)

        val cloneReply = mgr.handlePeerManagedProfile(
            connectionId = connId,
            reqId = "srv_clone",
            params = managedJson(slot = "clone", bindingVersion = 5),
            latestDeviceId = "dev_managed_1",
            latestHasDeviceAuth = true,
        )
        assertEquals("INVALID_CLONE_SLOT", cloneReply!!.optJSONObject("error")?.optString("message"))
        assertFalse(AgentRuntime.wechatManagedProfile.value.active)

        val wrongDevReply = mgr.handlePeerManagedProfile(
            connectionId = connId,
            reqId = "srv_dev",
            params = managedJson(deviceId = "dev_other", bindingVersion = 5),
            latestDeviceId = "dev_managed_1",
            latestHasDeviceAuth = true,
        )
        assertEquals("DEVICE_ID_MISMATCH", wrongDevReply!!.optJSONObject("error")?.optString("message"))
        assertFalse(AgentRuntime.wechatManagedProfile.value.active)

        val noAuthDecision = WsManagedProfileProtocol.validatePayload(
            rawValue = managedJson(),
            expectedDeviceId = "dev_managed_1",
            hasDeviceAuth = false,
            currentActiveProfile = null,
        )
        assertEquals(
            WsManagedProfileProtocol.ValidationDecision.Reject("DEVICE_UNAUTHENTICATED", discardExisting = true),
            noAuthDecision,
        )
    }

    @Test
    fun disconnectAndDeviceChangeDiscardManagedStateAndStopOldVerification() {
        val mgr = WsManagedProfileSessionManager(nowProvider = { 50_000L })
        val connId = mgr.openConnection("dev_managed_1", hasDeviceAuth = true)
        mgr.recordRegisterRequest(connId, "reg_1")
        mgr.handleRegisterResponse(
            connId,
            "reg_1",
            JSONObject().put("id", "reg_1").put("result", JSONObject().put("ok", true).put("wechat_managed_profile", managedJson())),
            "dev_managed_1",
            true,
        )
        verifyPrimaryMeTab("wxid_managed_primary", "受管客服主号")
        assertTrue(AgentRuntime.wechatPrimaryVerified.value)
        assertTrue(AgentRuntime.wechatManagedProfile.value.active)

        mgr.onDisconnected(connId, "ws closed")
        assertFalse(AgentRuntime.wechatManagedProfile.value.active)
        assertFalse(AgentRuntime.wechatPrimaryVerified.value)
        assertEquals("wxid_manual_only", WeChatIsolationController.effectiveBoundWechatId(manualSettings))

        val connId2 = mgr.openConnection("dev_managed_1", hasDeviceAuth = true)
        mgr.recordRegisterRequest(connId2, "reg_2")
        mgr.handleRegisterResponse(
            connId2,
            "reg_2",
            JSONObject().put("id", "reg_2").put("result", JSONObject().put("ok", true).put("wechat_managed_profile", managedJson())),
            "dev_managed_1",
            true,
        )
        verifyPrimaryMeTab("wxid_managed_primary", "受管客服主号")
        assertTrue(AgentRuntime.wechatPrimaryVerified.value)

        WeChatIsolationController.syncSettings(manualSettings.copy(deviceId = "dev_managed_2"))
        assertFalse(AgentRuntime.wechatManagedProfile.value.active)
        assertFalse(AgentRuntime.wechatPrimaryVerified.value)
    }

    @Test
    fun personalJwtExpiryDoesNotAffectManagedProfileAndLogsNeverLeakSecrets() = runBlocking {
        val mgr = WsManagedProfileSessionManager(nowProvider = { 60_000L })
        val connId = mgr.openConnection("dev_managed_1", hasDeviceAuth = true)
        mgr.recordRegisterRequest(connId, "reg_1")
        mgr.handleRegisterResponse(
            connId,
            "reg_1",
            JSONObject().put("id", "reg_1").put("result", JSONObject().put("ok", true).put("wechat_managed_profile", managedJson())),
            "dev_managed_1",
            true,
        )
        assertTrue(AgentRuntime.wechatManagedProfile.value.active)

        val serverSocket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val exec = Executors.newSingleThreadExecutor()
        exec.execute {
            runCatching {
                serverSocket.accept().use { sock ->
                    val input = BufferedInputStream(sock.getInputStream())
                    val buf = ByteArray(2048)
                    input.read(buf)
                    val body = JSONObject().put("detail", "Token expired for alice_operator wxid_managed_primary").toString()
                    val payload = body.toByteArray(StandardCharsets.UTF_8)
                    val resp = "HTTP/1.1 401 Unauthorized\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${payload.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    sock.getOutputStream().write(resp.toByteArray(StandardCharsets.ISO_8859_1))
                    sock.getOutputStream().write(payload)
                    sock.getOutputStream().flush()
                }
            }
        }
        try {
            val api = PlatformApiClient {
                manualSettings.copy(serverWsUrl = "http://127.0.0.1:${serverSocket.localPort}/ws/v1/device")
            }
            var caught: Throwable? = null
            try {
                api.listBounties()
            } catch (t: Throwable) {
                caught = t
            }
            assertTrue(caught is PlatformAuthExpiredException)
            assertFalse(caught!!.message.orEmpty().contains("alice_operator"))
            assertFalse(caught.message.orEmpty().contains("wxid_managed_primary"))

            AgentRuntime.setPersonalJwtExpired(true)
            assertTrue(AgentRuntime.wechatManagedProfile.value.active)
            assertEquals("wxid_managed_primary", WeChatIsolationController.effectiveBoundWechatId(manualSettings))
        } finally {
            runCatching { serverSocket.close() }
            exec.shutdownNow()
        }

        AgentRuntime.log(
            "TEST",
            "user=alice_operator wechat_id=wxid_managed_primary account_name=受管客服主号 Bearer ${manualSettings.sessionJwt} device_token=${manualSettings.deviceToken}"
        )
        val logged = AgentRuntime.logs.value.last().message
        assertFalse(logged.contains("alice_operator"))
        assertFalse(logged.contains("wxid_managed_primary"))
        assertFalse(logged.contains("受管客服主号"))
        assertFalse(logged.contains("sig_secret_abc"))
        assertFalse(logged.contains("dev_tok_secret_12345"))
        assertNull(
            WsManagedProfileProtocol.validatePayload(
                rawValue = JSONObject.NULL,
                expectedDeviceId = "dev_managed_1",
                hasDeviceAuth = true,
                currentActiveProfile = null,
            ).let { it as? WsManagedProfileProtocol.ValidationDecision.Apply }
        )
    }

    @Test
    fun personalAuthClearDoesNotDisturbManagedProfileAndRevocationNeverFallsBackToClearedCache() {
        verifyPrimaryMeTab("wxid_manual_only", "手动客服名")
        assertTrue(AgentRuntime.wechatPrimaryVerified.value)

        val clearedNoManaged = WeChatIsolationController.clearPersonalBindingOnAuthFailure(manualSettings)
        assertEquals("", clearedNoManaged.wechatCsBoundId)
        assertEquals("", clearedNoManaged.wechatCsBoundName)
        assertEquals("", clearedNoManaged.wechatCsSubscriptionId)
        assertEquals(0, clearedNoManaged.wechatCsBindingVersion)
        assertFalse(AgentRuntime.wechatPrimaryVerified.value)
        assertEquals("", WeChatIsolationController.effectiveBoundWechatId(clearedNoManaged))

        WeChatIsolationController.syncSettings(manualSettings)
        val mgr = WsManagedProfileSessionManager(nowProvider = { 70_000L })
        val connId = mgr.openConnection("dev_managed_1", hasDeviceAuth = true)
        mgr.recordRegisterRequest(connId, "reg_keep")
        mgr.handleRegisterResponse(
            connId,
            "reg_keep",
            JSONObject().put("id", "reg_keep").put("result", JSONObject().put("ok", true).put("wechat_managed_profile", managedJson(bindingVersion = 7))),
            "dev_managed_1",
            true,
        )
        assertTrue(AgentRuntime.wechatManagedProfile.value.active)
        assertEquals(ManagedProfileSyncStatus.SYNCED_PENDING_VERIFY, AgentRuntime.wechatManagedProfile.value.syncStatus)
        assertFalse(AgentRuntime.wechatPrimaryVerified.value)

        verifyPrimaryMeTab("wxid_managed_primary", "受管客服主号")
        assertTrue(AgentRuntime.wechatPrimaryVerified.value)

        val clearedWithManaged = WeChatIsolationController.clearPersonalBindingOnAuthFailure(manualSettings)
        assertEquals("", clearedWithManaged.wechatCsBoundId)
        assertEquals("", clearedWithManaged.wechatCsBoundName)
        assertEquals(0, clearedWithManaged.wechatCsBindingVersion)
        assertTrue(AgentRuntime.wechatManagedProfile.value.active)
        assertTrue(AgentRuntime.wechatPrimaryVerified.value)
        assertEquals("wxid_managed_primary", WeChatIsolationController.effectiveBoundWechatId(clearedWithManaged))

        val emptyPlatformWithManaged = WeChatIsolationController.syncPrimaryBindingFromPlatform(
            previous = manualSettings,
            synced = WeChatCsBindingInfo(
                accountName = "旧个人名",
                wechatId = "",
                cloneSlot = "primary",
                subscriptionId = "sub_personal",
                bindingVersion = 2,
                boundDeviceId = "dev_managed_1",
            ),
        )
        assertEquals("", emptyPlatformWithManaged.wechatCsBoundName)
        assertEquals("", emptyPlatformWithManaged.wechatCsBoundId)
        assertEquals(0, emptyPlatformWithManaged.wechatCsBindingVersion)
        assertTrue(AgentRuntime.wechatManagedProfile.value.active)
        assertTrue(AgentRuntime.wechatPrimaryVerified.value)
        assertEquals("wxid_managed_primary", WeChatIsolationController.effectiveBoundWechatId(emptyPlatformWithManaged))

        mgr.handlePeerManagedProfile(
            connectionId = connId,
            reqId = "srv_revoke",
            params = JSONObject().put("enabled", false).put("device_id", "dev_managed_1"),
            latestDeviceId = "dev_managed_1",
            latestHasDeviceAuth = true,
        )
        assertFalse(AgentRuntime.wechatManagedProfile.value.active)
        assertFalse(AgentRuntime.wechatPrimaryVerified.value)
        assertEquals("", WeChatIsolationController.effectiveBoundWechatId(emptyPlatformWithManaged))
    }

    @Test
    fun reconcileStateUpdatesRefreshWithoutResettingPrimaryVerification() {
        val mgr = WsManagedProfileSessionManager(nowProvider = { 20_000L })
        val connId = mgr.openConnection("dev_managed_1", hasDeviceAuth = true)
        mgr.recordRegisterRequest(connId, "reg_rec_1")
        val initialPayload = managedJson(bindingVersion = 7).apply {
            put("needs_unread_reconcile", true)
            put("reconcile_tail_proofs", JSONObject().put("quukk2026", "a".repeat(64)).put("removed", "b".repeat(64)))
            put("reconcile_epoch", "v7:r:2026-12-31T09:40:00+00:00")
            put(
                "permanent_verified_contacts",
                JSONArray().put(
                    JSONObject()
                        .put("contact_verification_id", "ctv_1")
                        .put("stable_contact_id", "quukk2026")
                        .put("contact_display_name", "酷客")
                        .put("live_role", "customer")
                ),
            )
        }
        mgr.handleRegisterResponse(
            connId,
            "reg_rec_1",
            JSONObject().put("id", "reg_rec_1").put("result", JSONObject().put("ok", true).put("wechat_managed_profile", initialPayload)),
            "dev_managed_1",
            true,
        )
        verifyPrimaryMeTab("wxid_managed_primary", "受管客服主号")
        assertTrue(AgentRuntime.wechatPrimaryVerified.value)
        assertTrue(WeChatIsolationController.managedNeedsUnreadReconcile())
        assertEquals("v7:r:2026-12-31T09:40:00+00:00", WeChatIsolationController.managedReconcileEpoch())
        assertEquals(mapOf("quukk2026" to "a".repeat(64)), WeChatIsolationController.getActiveManagedProfile().reconcileTailProofs)
        assertEquals(listOf("quukk2026"), WeChatIsolationController.managedPermanentContacts().map { it.stableContactId })

        val updatedPayload = managedJson(bindingVersion = 7).apply {
            put("needs_unread_reconcile", false)
            put("reconcile_epoch", "v7:r:2026-12-31T09:40:00+00:00")
            put(
                "permanent_verified_contacts",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("contact_verification_id", "ctv_1")
                            .put("stable_contact_id", "quukk2026")
                            .put("contact_display_name", "酷客")
                            .put("live_role", "customer")
                    )
                    .put(
                        JSONObject()
                            .put("contact_verification_id", "ctv_2")
                            .put("stable_contact_id", "DianDianMusic")
                            .put("contact_display_name", "点点")
                            .put("live_role", "operator")
                    ),
            )
        }
        mgr.handlePeerManagedProfile(
            connectionId = connId,
            reqId = "srv_rec_update",
            params = updatedPayload,
            latestDeviceId = "dev_managed_1",
            latestHasDeviceAuth = true,
        )
        assertTrue(AgentRuntime.wechatPrimaryVerified.value)
        assertFalse(WeChatIsolationController.managedNeedsUnreadReconcile())
        assertTrue(WeChatIsolationController.getActiveManagedProfile().reconcileTailProofs.isEmpty())
        assertEquals(
            listOf("quukk2026", "DianDianMusic"),
            WeChatIsolationController.managedPermanentContacts().map { it.stableContactId },
        )
    }

    @Test fun authoritativeEmptyHeartbeatRevokesVaultAndEngineWithoutDroppingPrimary() {
        var vault: com.touchlink.android.wechat.PermanentVerificationVaultSnapshot? = null
        WeChatIsolationController.installPermanentVaultStore({ vault }, { vault = it })
        try {
            val mgr = WsManagedProfileSessionManager(nowProvider = { 20_000L })
            val conn = mgr.openConnection("dev_managed_1", hasDeviceAuth = true)
            mgr.recordRegisterRequest(conn, "reg")
            val profile = managedJson().put("reconcile_epoch", "scope1").put(
                "permanent_verified_contacts",
                JSONArray().put(JSONObject().put("contact_verification_id", "receipt")
                    .put("stable_contact_id", "stable1").put("contact_display_name", "测试甲").put("live_role", "customer")),
            )
            mgr.handleRegisterResponse(conn, "reg", JSONObject().put("id", "reg").put("result",
                JSONObject().put("ok", true).put("wechat_managed_profile", profile)), "dev_managed_1", true)
            verifyPrimaryMeTab("wxid_managed_primary", "受管客服主号")
            assertEquals(1, vault?.contacts?.size)
            assertTrue(WeChatIsolationController.engine.hasAnyPermanentVerifiedContacts())
            mgr.handlePeerManagedProfile(conn, "revoke", managedJson().put("reconcile_epoch", "scope2"), "dev_managed_1", true)
            assertEquals(0, vault?.contacts?.size)
            assertFalse(WeChatIsolationController.engine.hasAnyPermanentVerifiedContacts())
            // A fresh Me-tab check remains valid. No permanent proof survives without a receipt.
            assertFalse(WeChatIsolationController.engine.hasPermanentPrimaryProof())
            assertTrue(AgentRuntime.wechatPrimaryVerified.value)
        } finally {
            WeChatIsolationController.installPermanentVaultStore({ null }, {})
        }
    }
}
