package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.net.WsManagedProfileSessionManager
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WeChatPermanentVerificationTest {
    private val baseSettings = AgentSettings(
        deviceId = "dev_perm_01",
        deviceToken = "tok_perm_secret_01",
        wechatDualModeSameDevice = true,
        wechatCsCloneSlot = "primary",
        wechatCsBoundName = "梅雪峰",
        wechatCsBoundId = "neomei",
        wechatCsSubscriptionId = "sub_perm_1",
        wechatCsBindingVersion = 3,
    )

    private val managedProfile = WeChatManagedProfileState(
        active = true,
        syncStatus = ManagedProfileSyncStatus.SYNCED_PENDING_VERIFY,
        deviceId = "dev_perm_01",
        subscriptionId = "sub_perm_1",
        bindingVersion = 3,
        cloneSlot = "primary",
        wechatId = "neomei",
        wechatAccountName = "梅雪峰",
        syncedAtMs = 10_000L,
    )

    @Before
    fun setUp() {
        AgentRuntime.clearLogs()
        WeChatIsolationController.installPermanentVaultStore({ null }, {})
        WeChatIsolationController.clearManagedProfile(settings = baseSettings)
        WeChatIsolationController.syncSettings(baseSettings)
        WeChatIsolationController.applyManagedProfile(managedProfile, baseSettings)
    }

    @After
    fun tearDown() {
        WeChatIsolationController.installPermanentVaultStore({ null }, {})
        WeChatIsolationController.disableLiveReception("teardown")
        WeChatIsolationController.clearManagedProfile(settings = baseSettings)
        AgentRuntime.clearLogs()
    }

    private fun soleWeChatWin(windowId: Int) = listOf(
        VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = windowId,
            isFocused = true,
            isActive = true,
            isDialog = false,
            osWindowUserMatchPrimary = true,
            rootReadable = true,
        )
    )

    private fun verifyOcrTarget(
        engine: WeChatGuardEngine,
        role: ContactVerificationRole,
        displayTitle: String,
        stableContactId: String,
        serverId: String,
        windowId: Int,
        nowMs: Long,
        pairingCode: String = "",
    ): VerifiedContactSession {
        val start = engine.startContactVerificationFlow(
            role = role,
            targetDisplayName = displayTitle,
            pairingCode = pairingCode,
            expectedStableContactId = stableContactId,
            nowMs = nowMs,
        )
        assertFalse(start.ok)

        engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("梅雪峰", intArrayOf(220, 140, 620, 200)),
                OcrLineBlock("微信号：neomei", intArrayOf(220, 220, 720, 270)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = windowId,
                nowMs = nowMs + 100L,
                visibleWindows = soleWeChatWin(windowId),
            ),
            explicitOneTimeUserConsent = true,
        )

        val bubbleText = if (pairingCode.isNotBlank()) "绑定 $pairingCode" else "你好"
        val stepChat = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock(displayTitle, intArrayOf(380, 55, 620, 110)),
                OcrLineBlock(bubbleText, intArrayOf(150, 240, 560, 295)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = windowId,
                nowMs = nowMs + 200L,
                visibleWindows = soleWeChatWin(windowId),
            ),
            explicitOneTimeUserConsent = true,
        )
        assertEquals("need_contact_profile", stepChat.step)

        val stepProfile = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock(displayTitle, intArrayOf(240, 150, 620, 205)),
                OcrLineBlock("微信号：$stableContactId", intArrayOf(240, 220, 760, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = windowId,
                nowMs = nowMs + 300L,
                visibleWindows = soleWeChatWin(windowId),
            ),
            explicitOneTimeUserConsent = true,
        )
        assertTrue(stepProfile.reasonZh, stepProfile.ok)

        val confirmed = engine.confirmServerContactVerification(
            localVerificationId = stepProfile.session!!.verificationId,
            serverVerificationId = serverId,
            subscriptionId = "sub_perm_1",
            bindingVersion = 3,
            nowMs = nowMs + 400L,
        )
        assertNotNull(confirmed)
        return confirmed!!
    }

    @Test
    fun permanentMultiContactVerificationsNeverExpireAndSurviveChatSwitchReconnectAndRestart() {
        var persistedJson = ""
        WeChatIsolationController.installPermanentVaultStore(
            load = { PermanentVerificationVaultSnapshot.fromJsonString(persistedJson) },
            save = { vault -> persistedJson = vault?.toJsonString().orEmpty() },
        )

        val engine = WeChatIsolationController.engine
        val t0 = 1_000_000L

        // 1. Verify Customer 酷客 (quukk2026) and Manager 点点 (DianDianMusic) once
        val cust = verifyOcrTarget(
            engine = engine,
            role = ContactVerificationRole.CUSTOMER,
            displayTitle = "酷客",
            stableContactId = "quukk2026",
            serverId = "ctv_perm_cust_1",
            windowId = 101,
            nowMs = t0,
        )
        assertEquals(Long.MAX_VALUE, cust.effectiveServerExpiresAtMs())
        assertFalse(cust.isServerReceiptExpired(t0 + 30L * 86_400_000L))
        assertTrue(cust.hasSufficientServerReceiptMargin(t0 + 30L * 86_400_000L))

        val mgr = verifyOcrTarget(
            engine = engine,
            role = ContactVerificationRole.MANAGER,
            displayTitle = "点点",
            stableContactId = "DianDianMusic",
            serverId = "ctv_perm_mgr_1",
            windowId = 102,
            nowMs = t0 + 5_000L,
            pairingCode = "AB12CD",
        )
        assertEquals(Long.MAX_VALUE, mgr.effectiveServerExpiresAtMs())
        assertNotNull(WeChatIsolationController.engine.exportPermanentVerificationVault())
        persistedJson = engine.exportPermanentVerificationVault()!!.toJsonString()
        assertTrue(persistedJson.isNotEmpty())

        // Both contacts coexist permanently in the vault!
        val thirtyDaysLater = t0 + 30L * 86_400_000L
        assertNotNull(engine.findPermanentVerifiedContact(ContactVerificationRole.CUSTOMER, "quukk2026", thirtyDaysLater))
        assertNotNull(engine.findPermanentVerifiedContact(ContactVerificationRole.MANAGER, "DianDianMusic", thirtyDaysLater))

        // 2. Navigate back to home list, lock & unlock screen, then switch freely between 酷客 and 点点 without re-verifying!
        engine.onScreenLockedOrOff()
        assertNull(engine.getActiveVerifiedContact(thirtyDaysLater))

        val restoredCust = engine.activatePermanentContactByChatTitleOnSoleWindow(
            chatTitle = "酷客",
            windowId = 205,
            osWindowUserMatchPrimary = true,
            visibleWindows = soleWeChatWin(205),
            nowMs = thirtyDaysLater + 1_000L,
        )
        assertNotNull(restoredCust)
        assertEquals("quukk2026", restoredCust!!.stableContactId)
        assertEquals("ctv_perm_cust_1", restoredCust.serverVerificationId)
        assertEquals("quukk2026", engine.getActiveVerifiedContact(thirtyDaysLater + 2_000L)?.stableContactId)

        val restoredMgr = engine.activatePermanentContactByChatTitleOnSoleWindow(
            chatTitle = "点点",
            windowId = 206,
            osWindowUserMatchPrimary = true,
            visibleWindows = soleWeChatWin(206),
            nowMs = thirtyDaysLater + 3_000L,
        )
        assertNotNull(restoredMgr)
        assertEquals("DianDianMusic", restoredMgr!!.stableContactId)
        assertEquals("ctv_perm_mgr_1", restoredMgr.serverVerificationId)

        // Unknown / unverified contact name MUST NOT match!
        assertNull(
            engine.activatePermanentContactByChatTitleOnSoleWindow(
                chatTitle = "未核验陌生人",
                windowId = 207,
                osWindowUserMatchPrimary = true,
                visibleWindows = soleWeChatWin(207),
                nowMs = thirtyDaysLater + 4_000L,
            )
        )

        // 3. Transient WebSocket disconnect & reconnect with same binding preserves managed profile & permanent vault!
        val wsMgr = WsManagedProfileSessionManager(nowProvider = { thirtyDaysLater + 5_000L })
        val conn1 = wsMgr.openConnection("dev_perm_01", hasDeviceAuth = true)
        wsMgr.recordRegisterRequest(conn1, "reg_1")
        val managedPayload = JSONObject()
            .put("enabled", true)
            .put("device_id", "dev_perm_01")
            .put("subscription_id", "sub_perm_1")
            .put("binding_version", 3)
            .put("wechat_clone_slot", "primary")
            .put("wechat_id", "neomei")
            .put("wechat_account_name", "梅雪峰")
        wsMgr.handleRegisterResponse(
            conn1,
            "reg_1",
            JSONObject().put("id", "reg_1").put("result", JSONObject().put("ok", true).put("wechat_managed_profile", managedPayload)),
            "dev_perm_01",
            true,
        )
        wsMgr.onDisconnected(conn1, "network blip", preserveForReconnect = true)
        assertTrue(WeChatIsolationController.hasActiveManagedProfile("dev_perm_01"))
        val conn2 = wsMgr.openConnection("dev_perm_01", hasDeviceAuth = true)
        wsMgr.recordRegisterRequest(conn2, "reg_2")
        wsMgr.handleRegisterResponse(
            conn2,
            "reg_2",
            JSONObject().put("id", "reg_2").put("result", JSONObject().put("ok", true).put("wechat_managed_profile", managedPayload)),
            "dev_perm_01",
            true,
        )
        assertNotNull(engine.findPermanentVerifiedContact(ContactVerificationRole.CUSTOMER, "quukk2026", thirtyDaysLater + 6_000L))
        assertNotNull(engine.findPermanentVerifiedContact(ContactVerificationRole.MANAGER, "DianDianMusic", thirtyDaysLater + 6_000L))

        // 4. Simulate cold app restart: fresh WeChatGuardEngine hydrates from persisted SettingsStore JSON!
        val coldEngine = WeChatGuardEngine(engine.getConfig())
        val hydrated = coldEngine.hydratePermanentVerificationVault(
            PermanentVerificationVaultSnapshot.fromJsonString(persistedJson)!!
        )
        assertTrue(hydrated)
        val coldActivated = coldEngine.activatePermanentContactByChatTitleOnSoleWindow(
            chatTitle = "酷客",
            windowId = 301,
            osWindowUserMatchPrimary = true,
            visibleWindows = soleWeChatWin(301),
            nowMs = thirtyDaysLater + 10_000L,
        )
        assertNotNull(coldActivated)
        assertEquals("ctv_perm_cust_1", coldActivated!!.serverVerificationId)

        // 5. In-app account switch or binding version change MUST immediately wipe permanent vault!
        val switchedDec = coldEngine.verifyPrimaryFromLocalOcr(
            observedWechatId = "wxid_different_account",
            windowId = 301,
            nowMs = thirtyDaysLater + 11_000L,
        )
        assertFalse(switchedDec.allowed)
        assertNull(coldEngine.findPermanentVerifiedContact(ContactVerificationRole.CUSTOMER, "quukk2026", thirtyDaysLater + 11_000L))
        assertNull(coldEngine.exportPermanentVerificationVault())

        // Binding version bump on controller also wipes permanent vault and persisted JSON
        val bumpedPayload = JSONObject(managedPayload.toString()).put("binding_version", 4)
        wsMgr.recordHeartbeatRequest(conn2, "hb_bump")
        wsMgr.handleHeartbeatResponse(
            conn2,
            "hb_bump",
            JSONObject().put("id", "hb_bump").put("result", JSONObject().put("ok", true).put("wechat_managed_profile", bumpedPayload)),
            "dev_perm_01",
            true,
        )
        assertNull(engine.findPermanentVerifiedContact(ContactVerificationRole.CUSTOMER, "quukk2026", thirtyDaysLater + 12_000L))
        assertNull(engine.findPermanentVerifiedContact(ContactVerificationRole.MANAGER, "DianDianMusic", thirtyDaysLater + 12_000L))
        assertEquals("", persistedJson)
    }
}
