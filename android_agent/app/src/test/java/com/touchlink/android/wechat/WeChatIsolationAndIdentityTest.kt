package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.llm.VisionLlmClient
import com.touchlink.android.model.AgentSettings
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatIsolationAndIdentityTest {

    private fun node(
        id: Int,
        text: String = "",
        desc: String = "",
        hint: String = "",
        cls: String = "TextView",
        bounds: IntArray = intArrayOf(100, 200, 700, 280),
        flags: List<String> = emptyList(),
    ) = UiNodeSummary(
        id = id,
        cls = cls,
        res = "",
        text = text,
        desc = desc,
        bounds = bounds,
        flags = flags,
        hint = hint,
    )

    private fun meTabNodes(wechatId: String, nickname: String = "测试客服A"): List<UiNodeSummary> = listOf(
        node(1, text = nickname, bounds = intArrayOf(220, 140, 620, 200)),
        node(2, text = "微信号：$wechatId", bounds = intArrayOf(220, 220, 760, 275)),
        node(3, text = "服务", bounds = intArrayOf(120, 420, 900, 500), flags = listOf("clickable")),
        node(4, text = "收藏", bounds = intArrayOf(120, 520, 900, 600), flags = listOf("clickable")),
        node(5, text = "朋友圈", bounds = intArrayOf(120, 620, 900, 700), flags = listOf("clickable")),
        node(6, text = "设置", bounds = intArrayOf(120, 800, 900, 880), flags = listOf("clickable")),
    )

    private fun chatNodes(title: String, msgText: String = "你好，咨询售后"): List<UiNodeSummary> = listOf(
        node(1, text = title, bounds = intArrayOf(300, 60, 700, 120)),
        node(2, text = msgText, bounds = intArrayOf(120, 320, 680, 410)),
        node(3, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
        node(4, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
    )

    private fun newEngine(
        boundId: String = "wxid_demo_cs_a",
        boundName: String = "测试客服A",
        dualMode: Boolean = true,
    ): WeChatGuardEngine {
        return WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = dualMode,
                csSlot = "primary",
                managerSlot = "clone",
                boundAccountName = boundName,
                boundWechatId = boundId,
                managerDisplayName = "测试经理B",
            )
        )
    }

    @Test
    fun cloneNotificationIsDroppedWithoutLeakingContentAndMarksDualPresent() {
        val engine = newEngine()
        engine.setNotificationListenerConnected(true)

        val res = engine.evaluateNotification(
            WeChatNotificationSignal(
                pkg = WECHAT_PACKAGE,
                fromNotificationListener = true,
                matchesPrimaryUserHandle = false,
                androidUserId = 999,
                title = "绝密分身联系人",
                text = "分身私密消息内容",
                fullText = "分身私密消息内容",
                postTimeMs = 1_766_220_000_000L,
            )
        )

        assertFalse(res.allowed)
        assertEquals("CLONE_NOTIFICATION_BLOCKED", res.dropReasonCode)
        assertNull(res.eventPayload)
        assertFalse(res.dropReasonZh.contains("绝密分身联系人"))
        assertFalse(res.dropReasonZh.contains("分身私密消息内容"))

        val cap = engine.evaluateCapabilities(a11yEnabled = true)
        assertTrue(cap.dualWeChatPresent)
        assertTrue("dual_wechat_present" in cap.capabilities)
        assertFalse("wechat_clone_isolation" in cap.capabilities)
    }

    @Test
    fun cloneForegroundAndManagerTypingBlocksSwitchingClickingSendingAndScreenshots() {
        val engine = newEngine()
        val rawEnvelope = JSONObject()
            .put("pkg", WECHAT_PACKAGE)
            .put("nodes", JSONArray().put(JSONObject().put("text", "经理分身聊天内容")))
            .put("node_count", 1)
            .put("recent_toasts", JSONArray().put("分身Toast"))

        val filtered = engine.filterObservationEnvelope(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowTitle = "微信(分身)",
                windowId = 9991,
                nodeCount = 4,
                imeVisible = true,
                hasFocusedEditable = true,
                nodes = chatNodes("测试内部群", "分身输入草稿"),
                nowMs = 10_000L,
            ),
            rawEnvelope = rawEnvelope,
            rawScreenshotB64 = "FAKE_SCREENSHOT_B64",
        )

        assertFalse(filtered.decision.allowed)
        assertEquals(WeChatWindowSource.CLONE_B, filtered.decision.source)
        assertEquals("MANAGER_CLONE_INPUT_ACTIVE", filtered.decision.errorCode)
        assertNull(filtered.screenshotB64)
        assertTrue(filtered.screenshotBlocked)
        assertTrue(filtered.envelope.getBoolean("isolation_blocked"))
        assertEquals("clone", filtered.envelope.getString("active_clone_slot"))
        assertEquals(0, filtered.envelope.getInt("node_count"))
        assertEquals(0, filtered.envelope.getJSONArray("nodes").length())
        assertFalse(filtered.envelope.has("recent_toasts"))
        assertEquals("blocked_wechat_isolation", filtered.envelope.getString("screenshot_source"))

        // Manager typing in Clone B: refuse switching away, clicking, or sending
        val switchDecision = engine.checkActionAllowed(
            JSONObject().put("type", "open_app").put("package", WECHAT_PACKAGE),
            nowMs = 11_000L,
        )
        assertFalse(switchDecision.allowed)
        assertEquals("MANAGER_CLONE_INPUT_ACTIVE", switchDecision.errorCode)

        val homeDecision = engine.checkActionAllowed(
            JSONObject().put("type", "global_action").put("act", "home"),
            nowMs = 11_000L,
        )
        assertFalse(homeDecision.allowed)
        assertEquals("MANAGER_CLONE_INPUT_ACTIVE", homeDecision.errorCode)

        val tapDecision = engine.checkActionAllowed(
            JSONObject().put("type", "tap_coord").put("x", 500).put("y", 500),
            nowMs = 11_000L,
        )
        assertFalse(tapDecision.allowed)
        assertEquals("MANAGER_CLONE_INPUT_ACTIVE", tapDecision.errorCode)

        val sendDecision = engine.checkActionAllowed(
            JSONObject().put("type", "set_text").put("text", "代发内容"),
            nowMs = 11_000L,
        )
        assertFalse(sendDecision.allowed)
        assertEquals("MANAGER_CLONE_INPUT_ACTIVE", sendDecision.errorCode)

        // Explicit clone launch is always forbidden
        val openClone = engine.checkActionAllowed(
            JSONObject().put("type", "open_app").put("package", WECHAT_PACKAGE).put("clone_slot", "clone"),
            nowMs = 11_000L,
        )
        assertFalse(openClone.allowed)
        assertEquals("CLONE_CONTROL_FORBIDDEN", openClone.errorCode)
    }

    @Test
    fun unknownSourceNotificationAndWindowAreBlockedLocallyWithoutAssumingPrimaryFromPkgOrConfig() {
        val engine = newEngine()

        // 1. A11y notification without UserHandle MUST be dropped
        val a11yNotif = engine.evaluateNotification(
            WeChatNotificationSignal(
                pkg = WECHAT_PACKAGE,
                fromNotificationListener = false,
                matchesPrimaryUserHandle = null,
                androidUserId = null,
                title = "未知来源客户",
                text = "未知来源消息",
            )
        )
        assertFalse(a11yNotif.allowed)
        assertEquals("WECHAT_NOTIFICATION_SOURCE_UNKNOWN", a11yNotif.dropReasonCode)
        assertNull(a11yNotif.eventPayload)

        // 2. Same package name + role config on chat window without Me-tab/OS UserHandle proof -> UNKNOWN & blocked!
        val obs = engine.filterObservationEnvelope(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowTitle = "微信",
                windowId = 501,
                nodeCount = 4,
                imeVisible = false,
                hasFocusedEditable = false,
                nodes = chatNodes("测试客户C", "微信号：wxid_demo_cs_a"), // Spoof attempt inside chat bubble!
                osWindowUserMatchPrimary = null,
                nowMs = 20_000L,
            ),
            rawEnvelope = JSONObject().put("pkg", WECHAT_PACKAGE),
            rawScreenshotB64 = "SHOULD_BE_SCRUBBED",
        )
        assertFalse(obs.decision.allowed)
        assertEquals(WeChatWindowSource.UNKNOWN, obs.decision.source)
        assertEquals("WECHAT_SOURCE_UNKNOWN", obs.decision.errorCode)
        assertEquals("unknown", obs.envelope.getString("active_clone_slot"))
        assertNull(obs.screenshotB64)
        assertTrue(obs.screenshotBlocked)

        val clickBlocked = engine.checkActionAllowed(
            JSONObject().put("type", "click_node").put("selector", JSONObject().put("text", "发送")),
            nowMs = 20_500L,
        )
        assertFalse(clickBlocked.allowed)
        assertEquals("WECHAT_SOURCE_UNKNOWN", clickBlocked.errorCode)
    }

    @Test
    fun primaryWeChatNotificationAndMeTabVerificationWorkWhilePairingBlocksWithoutStableContactId() {
        val engine = newEngine()
        engine.setNotificationListenerConnected(true)

        // 1. Primary notification via NotificationListenerService UserHandle
        val primaryNotif = engine.evaluateNotification(
            WeChatNotificationSignal(
                pkg = WECHAT_PACKAGE,
                fromNotificationListener = true,
                matchesPrimaryUserHandle = true,
                androidUserId = 0,
                title = "测试客户C",
                text = "请问发货了吗",
                fullText = "请问发货了吗",
                isGroupConversation = false,
                postTimeMs = 1_766_220_100_000L,
                sourceMsgId = "sbn_001",
            )
        )
        assertTrue(primaryNotif.allowed)
        val payload = primaryNotif.eventPayload!!
        assertEquals("primary", payload.getString("clone_slot"))
        assertEquals("primary", payload.getString("wechat_clone_slot"))
        assertEquals(0, payload.getInt("android_user_id"))
        assertFalse(payload.getBoolean("is_clone"))
        assertEquals("notification_listener_user_handle", payload.getString("source_proof"))
        assertEquals("", payload.getString("stable_contact_id"))
        assertEquals("unverified", payload.getString("identity_confidence"))

        // 2. Primary Me tab verifies logged-in WeChat ID legitimately
        val meRes = engine.filterObservationEnvelope(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowTitle = "微信",
                windowId = 101,
                nodeCount = 6,
                nodes = meTabNodes("wxid_demo_cs_a", "测试客服A"),
                nowMs = 30_000L,
            ),
            rawEnvelope = JSONObject().put("pkg", WECHAT_PACKAGE),
            rawScreenshotB64 = "PRIMARY_OK_B64",
        )
        assertTrue(meRes.decision.allowed)
        assertEquals(WeChatWindowSource.PRIMARY_VERIFIED, meRes.decision.source)
        assertEquals("primary", meRes.envelope.getString("active_clone_slot"))
        assertEquals("wxid_demo_cs_a", meRes.envelope.getString("logged_in_wechat_id"))
        assertTrue(meRes.envelope.getBoolean("in_app_account_verified"))
        assertEquals("PRIMARY_OK_B64", meRes.screenshotB64)

        val caps = engine.evaluateCapabilities(a11yEnabled = true, nowMs = 30_100L)
        assertTrue("wechat_in_app_account_check" in caps.capabilities)
        assertFalse("wechat_clone_isolation" in caps.capabilities) // No OS AccessibilityWindowInfo UserHandle
        assertFalse("wechat_stable_contact_id" in caps.capabilities)

        // 3. Pairing from Primary A private chat without stable_contact_id MUST block and remain unbound
        val pairNotifBlocked = engine.evaluateNotification(
            WeChatNotificationSignal(
                pkg = WECHAT_PACKAGE,
                fromNotificationListener = true,
                matchesPrimaryUserHandle = true,
                androidUserId = 0,
                title = "测试经理B",
                text = "绑定 AB12CD",
                fullText = "绑定 AB12CD",
                isGroupConversation = false,
                stableContactId = "",
            )
        )
        assertFalse(pairNotifBlocked.allowed)
        assertTrue(pairNotifBlocked.isPairingCommand)
        assertTrue(pairNotifBlocked.pairingBlocked)
        assertEquals("STABLE_CONTACT_EVIDENCE_MISSING", pairNotifBlocked.dropReasonCode)

        // Trying to pass nickname or pairing code as stable_contact_id also blocks!
        val spoofPair = engine.evaluatePairingCandidate(
            PairingCandidateInput(
                rawText = "绑定 AB12CD",
                fromNotificationListener = true,
                matchesPrimaryUserHandle = true,
                androidUserId = 0,
                senderDisplayName = "测试经理B",
                isGroupConversation = false,
                stableContactId = "测试经理B",
            )
        )
        assertFalse(spoofPair.allowed)
        assertEquals("STABLE_CONTACT_EVIDENCE_MISSING", spoofPair.errorCode)
        assertEquals("unbound", spoofPair.bindingState)
        assertTrue(spoofPair.lowestRiskWorkflow.isNotEmpty())

        // Pairing from group chat or clone slot also blocks
        val groupPair = engine.evaluatePairingCandidate(
            PairingCandidateInput(
                rawText = "绑定 AB12CD",
                fromNotificationListener = true,
                matchesPrimaryUserHandle = true,
                androidUserId = 0,
                senderDisplayName = "经理工作群(3)",
                isGroupConversation = true,
            )
        )
        assertFalse(groupPair.allowed)
        assertEquals("PAIRING_NOT_PRIVATE_CHAT", groupPair.errorCode)

        val clonePair = engine.evaluatePairingCandidate(
            PairingCandidateInput(
                rawText = "绑定 AB12CD",
                fromNotificationListener = true,
                matchesPrimaryUserHandle = false,
                androidUserId = 999,
                senderDisplayName = "测试经理B",
                isGroupConversation = false,
            )
        )
        assertFalse(clonePair.allowed)
        assertEquals("ACCOUNT_SLOT_MISMATCH", clonePair.errorCode)
    }

    @Test
    fun duplicateContactNamesAreDetectedAndBlockedLocally() {
        val engine = newEngine()
        // Verify primary window continuity first
        engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 101,
                nodeCount = 6,
                nodes = meTabNodes("wxid_demo_cs_a"),
                nowMs = 40_000L,
            )
        )

        val searchNodes = listOf(
            node(1, text = "同名客户", cls = "EditText", bounds = intArrayOf(120, 60, 860, 130), flags = listOf("editable")),
            node(2, text = "联系人", bounds = intArrayOf(60, 160, 300, 210)),
            node(3, text = "同名客户", bounds = intArrayOf(140, 240, 760, 310), flags = listOf("clickable")),
            node(4, text = "同名客户", bounds = intArrayOf(140, 360, 760, 430), flags = listOf("clickable")),
        )
        engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 101,
                nodeCount = searchNodes.size,
                nodes = searchNodes,
                nowMs = 40_500L,
            )
        )

        val clickDup = engine.checkActionAllowed(
            JSONObject()
                .put("type", "click_node")
                .put("selector", JSONObject().put("text", "同名客户")),
            nowMs = 40_600L,
        )
        assertFalse(clickDup.allowed)
        assertEquals("AMBIGUOUS_CONTACT_NAME", clickDup.errorCode)
        assertTrue(clickDup.reasonZh.contains("同名联系人"))
    }

    @Test
    fun inAppAccountSwitchImmediatelyInvalidatesAndBlocksActionsAndNotifications() {
        val engine = newEngine(boundId = "wxid_demo_cs_a")
        engine.setNotificationListenerConnected(true)

        // 1. Initially verified on Primary Me tab
        val okMe = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 101,
                nodeCount = 6,
                nodes = meTabNodes("wxid_demo_cs_a"),
                nowMs = 50_000L,
            )
        )
        assertTrue(okMe.allowed)

        // 2. User opens Switch Account UI -> immediate invalidation
        val switchUi = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.setting.ui.setting.SettingsSwitchAccountUI",
                windowId = 102,
                nodeCount = 3,
                nodes = listOf(node(1, text = "轻触头像以切换账号")),
                nowMs = 51_000L,
            )
        )
        assertFalse(switchUi.allowed)
        assertEquals("IN_APP_ACCOUNT_SWITCH_UI", switchUi.errorCode)

        // 3. Back to Me tab showing a DIFFERENT WeChat ID -> switched account detected & blocked!
        val switchedObs = engine.filterObservationEnvelope(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 101,
                nodeCount = 6,
                nodes = meTabNodes("wxid_switched_other_99", "小号昵称"),
                nowMs = 52_000L,
            ),
            rawEnvelope = JSONObject().put("pkg", WECHAT_PACKAGE),
            rawScreenshotB64 = "SHOULD_BLOCK",
        )
        assertFalse(switchedObs.decision.allowed)
        assertEquals("IN_APP_ACCOUNT_SWITCHED", switchedObs.decision.errorCode)
        assertEquals("wxid_switched_other_99", switchedObs.envelope.getString("logged_in_wechat_id"))
        assertNull(switchedObs.screenshotB64)

        val capAfterSwitch = engine.evaluateCapabilities(a11yEnabled = true, nowMs = 52_100L)
        assertFalse("wechat_in_app_account_check" in capAfterSwitch.capabilities)

        val actionAfterSwitch = engine.checkActionAllowed(
            JSONObject().put("type", "set_text").put("text", "你好"),
            nowMs = 52_200L,
        )
        assertFalse(actionAfterSwitch.allowed)
        assertEquals("IN_APP_ACCOUNT_SWITCHED", actionAfterSwitch.errorCode)

        val notifAfterSwitch = engine.evaluateNotification(
            WeChatNotificationSignal(
                pkg = WECHAT_PACKAGE,
                fromNotificationListener = true,
                matchesPrimaryUserHandle = true,
                androidUserId = 0,
                title = "测试客户C",
                text = "新消息",
            )
        )
        assertFalse(notifAfterSwitch.allowed)
        assertEquals("IN_APP_ACCOUNT_SWITCHED", notifAfterSwitch.dropReasonCode)
    }

    @Test
    fun foregroundSwitchInvalidatesPriorPrimaryVerification() {
        val engine = newEngine(boundId = "wxid_demo_cs_a")

        // 1. Verified on Primary Me tab
        val verified = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 101,
                nodeCount = 6,
                nodes = meTabNodes("wxid_demo_cs_a"),
                nowMs = 60_000L,
            )
        )
        assertTrue(verified.allowed)

        // 2. Foreground switches to Settings
        val settingsFg = engine.onForegroundOrWindowChanged(
            pkg = "com.android.settings",
            activity = ".Settings",
            windowId = 200,
            nowMs = 61_000L,
        )
        assertTrue(settingsFg.allowed)
        assertEquals(WeChatWindowSource.NON_WECHAT, settingsFg.source)

        // 3. Returns to a WeChat chat window (could be Clone B or Primary A) -> MUST NOT reuse stale verification!
        val returnedObs = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 101,
                nodeCount = 4,
                nodes = chatNodes("测试客户C"),
                nowMs = 62_000L,
            )
        )
        assertFalse(returnedObs.allowed)
        assertEquals(WeChatWindowSource.UNKNOWN, returnedObs.source)
        assertEquals("WECHAT_SOURCE_UNKNOWN", returnedObs.errorCode)
    }

    @Test
    fun visionLlmClientBlocksSendingBlockedOrUnverifiedWeChatObservations() = runBlocking {
        val client = VisionLlmClient()
        val settings = AgentSettings(apiKey = "sk-demo-not-used")

        val blockedResult = client.decideHybridAction(
            settings = settings,
            goal = "测试",
            obsEnvelope = JSONObject()
                .put("pkg", WECHAT_PACKAGE)
                .put("isolation_blocked", true)
                .put("block_reason", "分身微信 B 禁止传入模型")
                .put("active_clone_slot", "clone"),
            screenshotBase64 = null,
            somApplied = false,
            installedAppsHint = "",
            history = emptyList(),
            workingMemory = emptyList(),
            currentPlan = emptyList(),
            stuckCount = 0,
            hasA11y = true,
            hasEsp32 = false,
            stepNo = 1,
        )
        assertTrue(blockedResult.isFailure)
        assertTrue(blockedResult.exceptionOrNull()!!.message!!.contains("分身微信 B"))

        val unverifiedWeChatResult = client.decideHybridAction(
            settings = settings,
            goal = "测试",
            obsEnvelope = JSONObject()
                .put("pkg", WECHAT_PACKAGE)
                .put("isolation_blocked", false)
                .put("active_clone_slot", "unknown"),
            screenshotBase64 = null,
            somApplied = false,
            installedAppsHint = "",
            history = emptyList(),
            workingMemory = emptyList(),
            currentPlan = emptyList(),
            stuckCount = 0,
            hasA11y = true,
            hasEsp32 = false,
            stepNo = 1,
        )
        assertTrue(unverifiedWeChatResult.isFailure)
        assertTrue(unverifiedWeChatResult.exceptionOrNull()!!.message!!.contains("缺少主微信 A 来源证明"))
    }

    @Test
    fun capabilitiesNeverFakeUnsupportedFlagsAndBlockDualChooserCloneTap() {
        val nicknameOnlyEngine = newEngine(boundId = "", boundName = "仅填了昵称")
        nicknameOnlyEngine.setNotificationListenerConnected(true)

        val meObs = nicknameOnlyEngine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 101,
                nodeCount = 6,
                nodes = meTabNodes("wxid_demo_cs_a", "仅填了昵称"),
                nowMs = 70_000L,
            )
        )
        assertFalse(meObs.allowed)
        assertEquals("WECHAT_SOURCE_UNKNOWN", meObs.errorCode)

        val capNoId = nicknameOnlyEngine.evaluateCapabilities(a11yEnabled = true, nowMs = 70_100L)
        assertFalse("wechat_in_app_account_check" in capNoId.capabilities)
        assertFalse("wechat_clone_isolation" in capNoId.capabilities)
        assertFalse("wechat_stable_contact_id" in capNoId.capabilities)
        assertTrue(capNoId.blockers.isNotEmpty())
        assertEquals("unbound_blocked", capNoId.toStatusJson().getString("pairing_state"))

        // Dual-app chooser observed -> marks dual_wechat_present and blocks tapping clone
        val chooserNodes = listOf(
            node(1, text = "选择要打开的应用", bounds = intArrayOf(200, 500, 800, 560)),
            node(2, text = "微信", bounds = intArrayOf(200, 620, 460, 740), flags = listOf("clickable")),
            node(3, text = "微信(分身)", bounds = intArrayOf(540, 620, 800, 740), flags = listOf("clickable")),
        )
        val chooserObs = nicknameOnlyEngine.onWindowObservation(
            WindowObservationInput(
                pkg = "com.oplus.exsystemservice",
                nodeCount = 3,
                nodes = chooserNodes,
                nowMs = 71_000L,
            )
        )
        assertFalse(chooserObs.allowed)
        assertEquals(WeChatWindowSource.DUAL_APP_CHOOSER, chooserObs.source)
        assertEquals("DUAL_APP_CHOOSER_ACTIVE", chooserObs.errorCode)

        val tapCloneChoice = nicknameOnlyEngine.checkActionAllowed(
            JSONObject()
                .put("type", "click_node")
                .put("selector", JSONObject().put("text", "微信(分身)")),
            nowMs = 71_100L,
        )
        assertFalse(tapCloneChoice.allowed)
        assertEquals("CLONE_CONTROL_FORBIDDEN", tapCloneChoice.errorCode)

        val capAfterChooser = nicknameOnlyEngine.evaluateCapabilities(a11yEnabled = true, nowMs = 71_200L)
        assertTrue("dual_wechat_present" in capAfterChooser.capabilities)
        assertFalse("wechat_clone_isolation" in capAfterChooser.capabilities)
    }

    @Test
    fun singleChatBackfillVerifiesPrimaryExcludesSelfAndGroupAndSupportsOneShotOcr() {
        val engine = newEngine()
        // 1. Verify Primary A (u0) via "我" tab in windowId=42
        val meDecision = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 42,
                nodeCount = 6,
                nodes = meTabNodes("wxid_demo_cs_a"),
                nowMs = 80_000L,
            )
        )
        assertTrue(meDecision.allowed)
        assertTrue(meDecision.inAppAccountVerified)

        // 2. Empty A11y nodes inside WeChat (OnePlus ColorOS / Android 16 quirk) MUST explicitly error A11Y_NODES_EMPTY
        val emptyRes = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 42,
                nodeCount = 0,
                nodes = emptyList(),
                nowMs = 81_000L,
            ),
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertFalse(emptyRes.ok)
        assertEquals("A11Y_NODES_EMPTY", emptyRes.errorCode)

        // 3. Valid single private chat via A11y: extracts ONLY left-aligned customer messages,
        //    excludes right-aligned self replies and centered system timestamps!
        val mixedChatNodes = listOf(
            node(1, text = "返回", desc = "返回", bounds = intArrayOf(20, 45, 110, 115)),
            node(2, text = "林女士", bounds = intArrayOf(280, 50, 720, 110)),
            node(3, text = "14:20", bounds = intArrayOf(430, 175, 570, 215)),
            node(4, text = "你好，黑色风衣M码还有现货吗？", bounds = intArrayOf(145, 240, 680, 320)),
            node(5, text = "您好，黑色M码目前有现货的。", bounds = intArrayOf(290, 350, 855, 430)), // right-aligned self reply
            node(6, text = "今天顺丰能发出吗？", bounds = intArrayOf(145, 460, 540, 535)),
            node(7, text = "你已添加了林女士，现在可以开始聊天了。", bounds = intArrayOf(220, 560, 780, 600)),
            node(8, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
            node(9, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
        )
        val a11yOk = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 42,
                nodeCount = mixedChatNodes.size,
                nodes = mixedChatNodes,
                nowMs = 82_000L,
            ),
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertTrue(a11yOk.errorReasonZh, a11yOk.ok)
        assertEquals("real_device_a11y", a11yOk.sourceMode)
        assertEquals("林女士", a11yOk.observedHeaderTitle)
        assertEquals(2, a11yOk.inboundMessages.size)
        assertEquals("你好，黑色风衣M码还有现货吗？", a11yOk.inboundMessages[0].text)
        assertEquals("今天顺丰能发出吗？", a11yOk.inboundMessages[1].text)
        assertEquals(1, a11yOk.skippedSelfCount)
        val wire = a11yOk.toWirePayload(androidUserId = 0, captureConsentMode = "a11y_visible", windowId = 42)
        assertTrue(wire.getBoolean("history_only"))
        assertFalse(wire.getBoolean("auto_reply_allowed"))
        assertFalse(wire.getBoolean("stable_contact_id_verified"))
        assertEquals("primary", wire.getString("clone_slot"))

        // Repeat scan deduplicates via recorded keys
        val deduped = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 42,
                nodeCount = mixedChatNodes.size,
                nodes = mixedChatNodes,
                nowMs = 82_500L,
            ),
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
            alreadyCapturedKeys = a11yOk.inboundMessages.map { it.dedupeKey }.toSet(),
        )
        assertFalse(deduped.ok)
        assertEquals("NO_INBOUND_MESSAGES", deduped.errorCode)

        // 4. Reject group chat, header mismatch, and clone window
        val groupNodes = listOf(
            node(1, text = "售后处理群(8)", bounds = intArrayOf(280, 50, 720, 110)),
            node(2, text = "我问一下", bounds = intArrayOf(145, 240, 520, 310)),
        )
        val groupRes = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 42,
                nodeCount = groupNodes.size,
                nodes = groupNodes,
                nowMs = 83_000L,
            ),
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertFalse(groupRes.ok)
        assertEquals("GROUP_CHAT_FORBIDDEN", groupRes.errorCode)

        val wrongHeaderRes = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 42,
                nodeCount = mixedChatNodes.size,
                nodes = mixedChatNodes,
                nowMs = 83_500L,
            ),
            targetCustomerName = "张先生",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertFalse(wrongHeaderRes.ok)
        assertEquals("CHAT_TITLE_MISMATCH", wrongHeaderRes.errorCode)

        // 5. One-shot OCR verification ("我" tab + single chat multi-line bubble clustering + self exclusion)
        val ocrEngine = newEngine()
        val meOcrFail = WeChatChatBackfillVerifier.verifyMeTabFromOcr(
            listOf(OcrLineBlock("微信号：wxid_wrong_other", intArrayOf(220, 220, 720, 270))),
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertFalse(meOcrFail.ok)
        assertEquals("IN_APP_ACCOUNT_SWITCHED", meOcrFail.errorCode)

        val meOcrOk = WeChatChatBackfillVerifier.verifyMeTabFromOcr(
            listOf(
                OcrLineBlock("微信号：wxid_demo_cs_a", intArrayOf(220, 220, 720, 270)),
                OcrLineBlock("服务", intArrayOf(120, 420, 300, 470)),
            ),
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertTrue(meOcrOk.ok)
        val ocrGuard = ocrEngine.verifyPrimaryFromLocalOcr(meOcrOk.observedWechatId, windowId = 55, nowMs = 90_000L)
        assertTrue(ocrGuard.allowed)

        val chatOcrRes = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 60, 620, 110)),
                OcrLineBlock("15:10", intArrayOf(440, 170, 560, 205)),
                OcrLineBlock(
                    "请问蓝色款L码",
                    intArrayOf(150, 240, 560, 280),
                    bubbleId = "ocr_b_1",
                    bubbleBoundsNorm = intArrayOf(132, 226, 630, 338),
                    hasBubbleContainerProof = true,
                ),
                OcrLineBlock(
                    "明天能顺丰发出吗？",
                    intArrayOf(152, 285, 610, 325),
                    bubbleId = "ocr_b_1",
                    bubbleBoundsNorm = intArrayOf(132, 226, 630, 338),
                    hasBubbleContainerProof = true,
                ),
                OcrLineBlock("好的，今天安排顺丰发出", intArrayOf(340, 360, 845, 410)),
                OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
            ),
            targetCustomerName = "林女士",
            guardDecision = ocrGuard,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertTrue(chatOcrRes.errorReasonZh, chatOcrRes.ok)
        assertEquals("real_device_ocr", chatOcrRes.sourceMode)
        assertEquals(1, chatOcrRes.inboundMessages.size)
        assertTrue(chatOcrRes.inboundMessages[0].text.contains("请问蓝色款L码"))
        assertTrue(chatOcrRes.inboundMessages[0].text.contains("明天能顺丰发出吗？"))
        assertEquals(1, chatOcrRes.skippedSelfCount)
    }

    private fun contactProfileNodes(
        displayTitle: String,
        wechatIdLine: String,
        nicknameLine: String = "",
    ): List<UiNodeSummary> = buildList {
        add(node(1, text = displayTitle, bounds = intArrayOf(260, 140, 740, 200)))
        if (nicknameLine.isNotBlank()) {
            add(node(2, text = nicknameLine, bounds = intArrayOf(260, 210, 740, 255)))
        }
        add(node(3, text = wechatIdLine, bounds = intArrayOf(260, 270, 820, 320)))
        add(node(4, text = "设置备注和标签", bounds = intArrayOf(120, 440, 900, 510), flags = listOf("clickable")))
        add(node(5, text = "朋友权限", bounds = intArrayOf(120, 530, 900, 600), flags = listOf("clickable")))
        add(node(6, text = "发消息", bounds = intArrayOf(200, 780, 800, 860), flags = listOf("clickable")))
    }

    @Test
    fun userInitiatedManagerContactVerificationRequiresPrivateChatAndFullProfileWechatId() {
        val engine = newEngine(boundId = "wxid_demo_cs_a")
        engine.setNotificationListenerConnected(true)

        val cloneNotif = engine.evaluateNotification(
            WeChatNotificationSignal(
                pkg = WECHAT_PACKAGE,
                fromNotificationListener = true,
                matchesPrimaryUserHandle = false,
                androidUserId = 999,
                title = "王经理",
                text = "绑定 AB12CD",
                fullText = "绑定 AB12CD",
            )
        )
        assertFalse(cloneNotif.allowed)
        assertEquals("CLONE_NOTIFICATION_BLOCKED", cloneNotif.dropReasonCode)

        val unstarted = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 101,
                nodeCount = 6,
                nodes = contactProfileNodes("王经理", "微信号：wxid_wang_mgr"),
                nowMs = 100_000L,
            )
        )
        assertFalse(unstarted.ok)
        assertEquals("VERIFICATION_NOT_STARTED", unstarted.errorCode)

        val started = engine.startContactVerificationFlow(
            role = ContactVerificationRole.MANAGER,
            targetDisplayName = "王经理",
            pairingCode = "AB12CD",
            nowMs = 100_100L,
        )
        assertFalse(started.ok)
        assertEquals("need_primary_me_tab", started.step)

        val meOk = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 101,
                nodeCount = 6,
                nodes = meTabNodes("wxid_demo_cs_a"),
                nowMs = 100_200L,
            )
        )
        assertFalse(meOk.ok)
        assertEquals("need_private_chat", meOk.step)

        val selfBubbleChat = listOf(
            node(1, text = "王经理", bounds = intArrayOf(300, 60, 700, 120)),
            node(2, text = "绑定 AB12CD", bounds = intArrayOf(320, 320, 860, 400)),
            node(3, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
            node(4, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
        )
        val selfBubbleStep = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 101,
                nodeCount = selfBubbleChat.size,
                nodes = selfBubbleChat,
                nowMs = 100_300L,
            )
        )
        assertFalse(selfBubbleStep.ok)
        assertEquals("PAIRING_CODE_NOT_OBSERVED_IN_PRIVATE_CHAT", selfBubbleStep.errorCode)

        val inboundChat = listOf(
            node(1, text = "王经理", bounds = intArrayOf(300, 60, 700, 120)),
            node(2, text = "绑定 AB12CD", bounds = intArrayOf(140, 320, 620, 400)),
            node(3, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
            node(4, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
        )
        val chatAnchored = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 101,
                nodeCount = inboundChat.size,
                nodes = inboundChat,
                nowMs = 100_400L,
            )
        )
        assertFalse(chatAnchored.ok)
        assertEquals("need_contact_profile", chatAnchored.step)

        val maskedFail = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 101,
                nodeCount = 6,
                nodes = contactProfileNodes("王经理", "微信号：wxid_****"),
                nowMs = 100_500L,
            )
        )
        assertFalse(maskedFail.ok)
        assertEquals("CONTACT_WECHAT_ID_INCOMPLETE", maskedFail.errorCode)

        val noLabelFail = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 101,
                nodeCount = 5,
                nodes = contactProfileNodes("王经理", "地区：上海"),
                nowMs = 100_550L,
            )
        )
        assertFalse(noLabelFail.ok)
        assertEquals("CONTACT_WECHAT_ID_LABEL_MISSING", noLabelFail.errorCode)

        val ownAccountFail = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 101,
                nodeCount = 5,
                nodes = contactProfileNodes("王经理", "微信号：wxid_demo_cs_a"),
                nowMs = 100_600L,
            )
        )
        assertFalse(ownAccountFail.ok)
        assertEquals("CONTACT_IS_SELF_ACCOUNT", ownAccountFail.errorCode)

        val mismatchNameFail = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 101,
                nodeCount = 5,
                nodes = contactProfileNodes("冒名联系人", "微信号：wxid_other_1"),
                nowMs = 100_650L,
            )
        )
        assertFalse(mismatchNameFail.ok)
        assertEquals("CONTACT_PROFILE_TITLE_MISMATCH", mismatchNameFail.errorCode)

        val verified = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 101,
                nodeCount = 5,
                nodes = contactProfileNodes("王经理", "微信号：wxid_wang_mgr"),
                nowMs = 100_700L,
            )
        )
        assertTrue(verified.reasonZh, verified.ok)
        assertEquals("verified", verified.step)
        assertEquals("wxid_wang_mgr", verified.session!!.stableContactId)
        val payload = verified.eventPayload!!
        assertEquals("manager", payload.getString("role"))
        assertEquals("primary", payload.getString("wechat_clone_slot"))
        assertEquals(0, payload.getInt("android_user_id"))
        assertEquals("wxid_wang_mgr", payload.getString("stable_contact_id"))
        assertTrue(payload.getBoolean("stable_contact_id_verified"))
        assertEquals("verified_device", payload.getString("identity_confidence"))
        assertEquals("a11y_contact_profile", payload.getString("source_proof"))
        assertEquals("AB12CD", payload.getString("pairing_code"))

        val plainNotifAfterVerify = engine.evaluateNotification(
            WeChatNotificationSignal(
                pkg = WECHAT_PACKAGE,
                fromNotificationListener = true,
                matchesPrimaryUserHandle = true,
                androidUserId = 0,
                title = "王经理",
                text = "接管 037",
                fullText = "接管 037",
                stableContactId = "wxid_wang_mgr",
            )
        )
        assertTrue(plainNotifAfterVerify.allowed)
        assertEquals("unverified", plainNotifAfterVerify.eventPayload!!.getString("identity_confidence"))
        assertFalse(plainNotifAfterVerify.eventPayload!!.getBoolean("stable_contact_id_verified"))
        assertEquals("", plainNotifAfterVerify.eventPayload!!.getString("stable_contact_id"))
    }

    @Test
    fun customerVerificationGuardsOutboundAndInvalidatesOnChatWindowOrRestart() {
        val engine = newEngine(boundId = "wxid_demo_cs_a")
        engine.setNotificationListenerConnected(true)

        engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "林女士",
            nowMs = 200_000L,
        )
        engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 201,
                nodeCount = 6,
                nodes = meTabNodes("wxid_demo_cs_a"),
                nowMs = 200_100L,
            )
        )
        val linChatNodes = listOf(
            node(1, text = "林女士", bounds = intArrayOf(300, 60, 700, 120)),
            node(2, text = "请问这款什么时候发货？", bounds = intArrayOf(140, 320, 650, 400)),
            node(3, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
            node(4, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
        )
        engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 201,
                nodeCount = linChatNodes.size,
                nodes = linChatNodes,
                nowMs = 200_200L,
            )
        )
        val linProfile = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 201,
                nodeCount = 6,
                nodes = contactProfileNodes("林女士", "微信号：wxid_lin_cust", "昵称：小琳"),
                nowMs = 200_300L,
            )
        )
        assertTrue(linProfile.ok)
        assertEquals("wxid_lin_cust", linProfile.session!!.stableContactId)

        val returnToLinObs = engine.filterObservationEnvelope(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 201,
                nodeCount = linChatNodes.size,
                nodes = linChatNodes,
                nowMs = 200_400L,
            ),
            rawEnvelope = JSONObject().put("pkg", WECHAT_PACKAGE),
            rawScreenshotB64 = "OK_B64",
        )
        assertTrue(returnToLinObs.decision.allowed)
        assertTrue(returnToLinObs.envelope.getBoolean("stable_contact_id_verified"))
        assertEquals("wxid_lin_cust", returnToLinObs.envelope.getString("verified_stable_contact_id"))

        val sendOk = engine.checkActionAllowed(
            JSONObject()
                .put("type", "set_text")
                .put("text", "今天发出")
                .put("expected_stable_contact_id", "wxid_lin_cust")
                .put("require_verified_stable_contact", true),
            nowMs = 200_450L,
        )
        assertTrue(sendOk.allowed)

        val sendWrongTarget = engine.checkActionAllowed(
            JSONObject()
                .put("type", "set_text")
                .put("text", "错发测试")
                .put("expected_stable_contact_id", "wxid_wrong_target")
                .put("require_verified_stable_contact", true),
            nowMs = 200_460L,
        )
        assertFalse(sendWrongTarget.allowed)
        assertEquals("STABLE_CONTACT_MISMATCH", sendWrongTarget.errorCode)

        val backfillExtract = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 201,
                nodeCount = linChatNodes.size,
                nodes = linChatNodes,
                nowMs = 200_470L,
            ),
            targetCustomerName = "林女士",
            guardDecision = returnToLinObs.decision,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertTrue(backfillExtract.ok)
        val wire = backfillExtract.toWirePayload(
            androidUserId = 0,
            captureConsentMode = "a11y_visible",
            windowId = 201,
            verifiedContact = engine.getVerifiedContactForCustomer("林女士", nowMs = 200_470L),
        )
        assertTrue(wire.getBoolean("stable_contact_id_verified"))
        assertEquals("wxid_lin_cust", wire.getString("stable_contact_id"))
        assertEquals("verified_device", wire.getString("identity_confidence"))

        val otherChatNodes = chatNodes("张先生", "你好")
        val switchedChatObs = engine.filterObservationEnvelope(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 201,
                nodeCount = otherChatNodes.size,
                nodes = otherChatNodes,
                nowMs = 200_500L,
            ),
            rawEnvelope = JSONObject().put("pkg", WECHAT_PACKAGE),
            rawScreenshotB64 = "OK_B64",
        )
        assertFalse(switchedChatObs.envelope.getBoolean("stable_contact_id_verified"))
        assertEquals("", switchedChatObs.envelope.getString("verified_stable_contact_id"))

        val sendOtherBlocked = engine.checkActionAllowed(
            JSONObject()
                .put("type", "set_text")
                .put("text", "不应发出")
                .put("require_verified_stable_contact", true),
            nowMs = 200_550L,
        )
        assertFalse(sendOtherBlocked.allowed)
        assertEquals("STABLE_CONTACT_UNVERIFIED", sendOtherBlocked.errorCode)

        engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 202,
                nodeCount = linChatNodes.size,
                nodes = linChatNodes,
                nowMs = 200_600L,
            )
        )
        val capsAfterWinChange = engine.evaluateCapabilities(a11yEnabled = true, nowMs = 200_650L)
        assertFalse("wechat_stable_contact_id" in capsAfterWinChange.capabilities)

        val restartedEngine = newEngine(boundId = "wxid_demo_cs_a")
        val capsAfterRestart = restartedEngine.evaluateCapabilities(a11yEnabled = true, nowMs = 200_700L)
        assertFalse("wechat_stable_contact_id" in capsAfterRestart.capabilities)
        assertNull(restartedEngine.getActiveVerifiedContact(200_700L))
    }

    @Test
    fun meTabEmojiMenuRowIsNotMisclassifiedAsChatInputControl() {
        val meNodesWithEmoji = listOf(
            node(1, text = "测试客服A", bounds = intArrayOf(220, 140, 620, 200)),
            node(2, text = "微信号：wxid_demo_cs_a", bounds = intArrayOf(220, 220, 760, 275)),
            node(3, text = "服务", bounds = intArrayOf(120, 420, 900, 500), flags = listOf("clickable")),
            node(4, text = "收藏", bounds = intArrayOf(120, 520, 900, 600), flags = listOf("clickable")),
            node(5, text = "卡包", bounds = intArrayOf(120, 620, 900, 700), flags = listOf("clickable")),
            node(6, text = "表情", desc = "表情", bounds = intArrayOf(120, 720, 900, 800), flags = listOf("clickable")),
            node(7, text = "设置", bounds = intArrayOf(120, 820, 900, 900), flags = listOf("clickable")),
        )
        val acct = WeChatInAppAccountDetector.detectInAppAccount(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            nodes = meNodesWithEmoji,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertEquals(InAppAccountStatus.MATCHED, acct.status)
        assertTrue(acct.isMeTab)
        assertEquals("wxid_demo_cs_a", acct.observedWechatId)

        val chatCheck = WeChatInAppAccountDetector.detectPrivateChatState(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            nodes = meNodesWithEmoji,
        )
        assertFalse(chatCheck.isPrivateChat)
    }

    @Test
    fun backfillPreservesLeftInboundTimeAndDatePhrasesWhileFilteringCenteredTimeBars() {
        val engine = newEngine()
        val meDecision = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 43,
                nodeCount = 6,
                nodes = meTabNodes("wxid_demo_cs_a"),
                nowMs = 85_000L,
            )
        )
        assertTrue(meDecision.allowed)

        val nodes = listOf(
            node(1, text = "林女士", bounds = intArrayOf(280, 50, 720, 110)),
            node(2, text = "14:20", bounds = intArrayOf(430, 175, 570, 215)),
            node(3, text = "14:30", bounds = intArrayOf(145, 240, 290, 310)),
            node(4, text = "昨天可以", bounds = intArrayOf(145, 340, 350, 410)),
            node(5, text = "14:30", bounds = intArrayOf(710, 440, 855, 510)),
            node(6, text = "昨天 14:25", bounds = intArrayOf(380, 535, 620, 575)),
            node(7, text = "好的", bounds = intArrayOf(145, 600, 280, 670)),
            node(8, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
            node(9, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
        )
        val a11yRes = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 43,
                nodeCount = nodes.size,
                nodes = nodes,
                nowMs = 86_000L,
            ),
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertTrue(a11yRes.errorReasonZh, a11yRes.ok)
        assertEquals(listOf("14:30", "昨天可以", "好的"), a11yRes.inboundMessages.map { it.text })
        assertEquals("14:20", a11yRes.inboundMessages[0].sectionTimeHint)
        assertEquals("14:20", a11yRes.inboundMessages[1].sectionTimeHint)
        assertEquals("昨天 14:25", a11yRes.inboundMessages[2].sectionTimeHint)
        assertEquals(1, a11yRes.skippedSelfCount)

        val ocrRes = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("14:20", intArrayOf(430, 175, 570, 215)),
                OcrLineBlock("14:30", intArrayOf(145, 240, 290, 310)),
                OcrLineBlock("昨天可以", intArrayOf(145, 340, 350, 410)),
                OcrLineBlock("昨天可以", intArrayOf(400, 440, 600, 490)),
                OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
            ),
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertTrue(ocrRes.errorReasonZh, ocrRes.ok)
        assertEquals(listOf("14:30", "昨天可以"), ocrRes.inboundMessages.map { it.text })
        assertEquals("14:20", ocrRes.inboundMessages[0].sectionTimeHint)
        assertEquals("14:20", ocrRes.inboundMessages[1].sectionTimeHint)
    }

    @Test
    fun backfillPreservesShortChromeTextInValidBubblesWhileFilteringNavigationControls() {
        val engine = newEngine()
        val meDecision = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 44,
                nodeCount = 6,
                nodes = meTabNodes("wxid_demo_cs_a"),
                nowMs = 95_000L,
            )
        )
        assertTrue(meDecision.allowed)

        val a11yNodes = listOf(
            node(1, text = "返回", desc = "返回", cls = "ImageButton", bounds = intArrayOf(20, 45, 110, 115)),
            node(2, text = "林女士", bounds = intArrayOf(280, 50, 720, 110)),
            node(3, text = "聊天信息", desc = "聊天信息", cls = "ImageButton", bounds = intArrayOf(880, 45, 970, 115)),
            node(4, text = "搜索", cls = "Button", bounds = intArrayOf(145, 160, 260, 210), flags = listOf("clickable")),
            node(5, text = "我", bounds = intArrayOf(145, 240, 220, 300)),
            node(6, text = "搜索", bounds = intArrayOf(145, 320, 250, 380)),
            node(7, text = "微信", bounds = intArrayOf(145, 400, 250, 460)),
            node(8, text = "我", bounds = intArrayOf(760, 480, 855, 540)),
            node(9, text = "发送", bounds = intArrayOf(145, 560, 250, 620)),
            node(10, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
            node(11, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
        )
        val a11yRes = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 44,
                nodeCount = a11yNodes.size,
                nodes = a11yNodes,
                nowMs = 95_100L,
            ),
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertTrue(a11yRes.errorReasonZh, a11yRes.ok)
        assertEquals(listOf("我", "搜索", "微信", "发送"), a11yRes.inboundMessages.map { it.text })
        assertEquals(1, a11yRes.skippedSelfCount)

        val ocrRes = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("返回", intArrayOf(20, 45, 110, 115)),
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("我", intArrayOf(150, 230, 210, 275)),
                OcrLineBlock("搜索", intArrayOf(150, 300, 240, 345)),
                OcrLineBlock(
                    "微信",
                    intArrayOf(150, 370, 240, 410),
                    bubbleId = "b_short_1",
                    bubbleBoundsNorm = intArrayOf(132, 358, 380, 468),
                    hasBubbleContainerProof = true,
                ),
                OcrLineBlock(
                    "怎么打开",
                    intArrayOf(150, 416, 340, 456),
                    bubbleId = "b_short_1",
                    bubbleBoundsNorm = intArrayOf(132, 358, 380, 468),
                    hasBubbleContainerProof = true,
                ),
                OcrLineBlock("搜索", intArrayOf(760, 490, 855, 535)),
                OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
            ),
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertTrue(ocrRes.errorReasonZh, ocrRes.ok)
        assertEquals(listOf("我", "搜索", "微信 怎么打开"), ocrRes.inboundMessages.map { it.text })
        assertEquals(1, ocrRes.skippedSelfCount)
    }

    @Test
    fun privateChatMentioningWeChatDualAppIsNotMisclassifiedAsChooserWhileRealChooserAndCloneRemainBlocked() {
        val engine = newEngine()
        val meDecision = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 45,
                nodeCount = 6,
                nodes = meTabNodes("wxid_demo_cs_a"),
                nowMs = 96_000L,
            )
        )
        assertTrue(meDecision.allowed)
        assertTrue(meDecision.inAppAccountVerified)

        val chatNodes = listOf(
            node(1, text = "林女士", bounds = intArrayOf(300, 60, 700, 120)),
            node(2, text = "微信分身怎么设置", bounds = intArrayOf(145, 240, 560, 310)),
            node(3, text = "微信", bounds = intArrayOf(145, 340, 250, 405)),
            node(4, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
            node(5, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
        )
        assertFalse(WeChatInAppAccountDetector.isDualAppChooser(chatNodes))
        assertFalse(WeChatInAppAccountDetector.isDualAppChooser(listOf(node(1, text = "微信分身怎么设置"))))

        val chatDecision = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 45,
                nodeCount = chatNodes.size,
                nodes = chatNodes,
                nowMs = 96_100L,
            )
        )
        assertTrue(chatDecision.reasonZh, chatDecision.allowed)
        assertEquals(WeChatWindowSource.PRIMARY_VERIFIED, chatDecision.source)
        assertTrue(chatDecision.inAppAccountVerified)
        assertEquals("wxid_demo_cs_a", chatDecision.observedWechatId)

        val a11yRes = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 45,
                nodeCount = chatNodes.size,
                nodes = chatNodes,
                nowMs = 96_150L,
            ),
            targetCustomerName = "林女士",
            guardDecision = chatDecision,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertTrue(a11yRes.errorReasonZh, a11yRes.ok)
        assertEquals(listOf("微信分身怎么设置", "微信"), a11yRes.inboundMessages.map { it.text })

        val ocrChatBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("微信分身怎么设置", intArrayOf(150, 240, 560, 300)),
            OcrLineBlock("微信", intArrayOf(150, 330, 250, 385)),
            OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
        )
        assertNull(WeChatChatBackfillVerifier.detectOcrContextBlock(ocrChatBlocks))
        val ocrRes = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = ocrChatBlocks,
            targetCustomerName = "林女士",
            guardDecision = chatDecision,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertTrue(ocrRes.errorReasonZh, ocrRes.ok)
        assertEquals(listOf("微信分身怎么设置", "微信"), ocrRes.inboundMessages.map { it.text })

        val realChooserNodes = listOf(
            node(1, text = "选择要打开的应用", bounds = intArrayOf(200, 500, 800, 560)),
            node(2, text = "微信", bounds = intArrayOf(200, 620, 460, 740), flags = listOf("clickable")),
            node(3, text = "微信(分身)", bounds = intArrayOf(540, 620, 800, 740), flags = listOf("clickable")),
        )
        assertTrue(WeChatInAppAccountDetector.isDualAppChooser(realChooserNodes))
        val chooserNoPrompt = listOf(
            node(1, text = "微信", bounds = intArrayOf(200, 620, 460, 740), flags = listOf("clickable")),
            node(2, text = "微信(分身)", bounds = intArrayOf(540, 620, 800, 740), flags = listOf("clickable")),
        )
        assertTrue(WeChatInAppAccountDetector.isDualAppChooser(chooserNoPrompt))
        val realChooserOcr = listOf(
            OcrLineBlock("选择要打开的应用", intArrayOf(200, 500, 800, 560)),
            OcrLineBlock("微信", intArrayOf(200, 620, 460, 740)),
            OcrLineBlock("微信(分身)", intArrayOf(540, 620, 800, 740)),
        )
        assertEquals("DUAL_APP_CHOOSER_ACTIVE", WeChatChatBackfillVerifier.detectOcrContextBlock(realChooserOcr)?.first)

        val cloneRes = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信(分身)",
                windowId = 46,
                nodeCount = chatNodes.size,
                nodes = chatNodes,
                nowMs = 96_200L,
            )
        )
        assertFalse(cloneRes.allowed)
        assertEquals(WeChatWindowSource.CLONE_B, cloneRes.source)
        assertEquals("CLONE_WINDOW_FORBIDDEN", cloneRes.errorCode)
    }

    @Test
    fun backfillDedupeKeysIncludeVerifiedStableContactIdPreventSameNameCollisionAndAvoidUnverifiedMisattribution() {
        val engine = newEngine()
        val meDecision = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 47,
                nodeCount = 6,
                nodes = meTabNodes("wxid_demo_cs_a"),
                nowMs = 97_000L,
            )
        )
        assertTrue(meDecision.allowed)

        val sameNameNodes = listOf(
            node(1, text = "林女士", bounds = intArrayOf(300, 60, 700, 120)),
            node(2, text = "14:20", bounds = intArrayOf(430, 175, 570, 215)),
            node(3, text = "你好", bounds = intArrayOf(145, 240, 320, 310)),
            node(4, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
            node(5, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
        )
        val input = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            windowId = 47,
            nodeCount = sameNameNodes.size,
            nodes = sameNameNodes,
            nowMs = 97_100L,
        )

        val legacyExtract = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = input,
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertTrue(legacyExtract.ok)
        val legacyMsg = legacyExtract.inboundMessages.single()
        assertFalse(legacyMsg.dedupeKey.contains(":cid:"))
        assertFalse(legacyMsg.sourceMsgId.contains("_cid_"))
        val legacyWire = legacyExtract.toWirePayload(androidUserId = 0, captureConsentMode = "a11y_visible", windowId = 47)
        assertFalse(legacyWire.getBoolean("stable_contact_id_verified"))
        assertEquals("", legacyWire.getString("stable_contact_id"))
        assertEquals("unverified", legacyWire.getString("identity_confidence"))

        engine.recordBackfillDedupKeys(listOf(legacyMsg.dedupeKey))
        val legacyRepeat = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = input,
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
            alreadyCapturedKeys = engine.snapshotBackfillDedupKeys(),
        )
        assertFalse(legacyRepeat.ok)
        assertEquals("NO_INBOUND_MESSAGES", legacyRepeat.errorCode)

        val contactA = VerifiedContactSession(
            verificationId = "v_a",
            role = ContactVerificationRole.CUSTOMER,
            stableContactId = "wxid_lin_a",
            displayTitle = "林女士",
            primaryWechatId = "wxid_demo_cs_a",
            chatWindowTitle = "林女士",
        )
        val contactB = VerifiedContactSession(
            verificationId = "v_b",
            role = ContactVerificationRole.CUSTOMER,
            stableContactId = "wxid_lin_b",
            displayTitle = "林女士",
            primaryWechatId = "wxid_demo_cs_a",
            chatWindowTitle = "林女士",
        )

        val extractA = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = input,
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
            alreadyCapturedKeys = engine.snapshotBackfillDedupKeys(),
            verifiedContact = contactA,
        )
        assertTrue(extractA.errorReasonZh, extractA.ok)
        val msgA = extractA.inboundMessages.single()
        assertTrue(msgA.dedupeKey.contains(":cid:"))
        assertTrue(msgA.sourceMsgId.contains("_cid_"))
        val wireA = extractA.toWirePayload(
            androidUserId = 0,
            captureConsentMode = "a11y_visible",
            windowId = 47,
            verifiedContact = contactA,
        )
        assertTrue(wireA.getBoolean("stable_contact_id_verified"))
        assertEquals("wxid_lin_a", wireA.getString("stable_contact_id"))
        assertEquals(msgA.dedupeKey, wireA.getJSONArray("messages").getJSONObject(0).getString("dedupe_key"))
        assertEquals(msgA.sourceMsgId, wireA.getJSONArray("messages").getJSONObject(0).getString("source_msg_id"))

        engine.recordBackfillDedupKeys(listOf(msgA.dedupeKey))
        val repeatA = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = input,
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
            alreadyCapturedKeys = engine.snapshotBackfillDedupKeys(),
            verifiedContact = contactA,
        )
        assertFalse(repeatA.ok)
        assertEquals("NO_INBOUND_MESSAGES", repeatA.errorCode)

        val extractB = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = input,
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
            alreadyCapturedKeys = engine.snapshotBackfillDedupKeys(),
            verifiedContact = contactB,
        )
        assertTrue(extractB.errorReasonZh, extractB.ok)
        val msgB = extractB.inboundMessages.single()
        assertTrue(msgB.dedupeKey.contains(":cid:"))
        assertTrue(msgA.dedupeKey != msgB.dedupeKey)
        assertTrue(msgA.sourceMsgId != msgB.sourceMsgId)

        val mismatchedContact = contactA.copy(displayTitle = "王女士", chatWindowTitle = "王女士")
        val misattributionExtract = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("14:20", intArrayOf(430, 175, 570, 215)),
                OcrLineBlock("你好", intArrayOf(150, 240, 320, 300)),
                OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
            ),
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
            verifiedContact = mismatchedContact,
        )
        assertTrue(misattributionExtract.ok)
        val misMsg = misattributionExtract.inboundMessages.single()
        assertFalse(misMsg.dedupeKey.contains(":cid:"))
        assertTrue(msgA.dedupeKey != misMsg.dedupeKey)
        val misWire = misattributionExtract.toWirePayload(
            androidUserId = 0,
            captureConsentMode = "explicit_one_time_user_consent",
            windowId = 47,
            verifiedContact = mismatchedContact,
        )
        assertFalse(misWire.getBoolean("stable_contact_id_verified"))
        assertEquals("", misWire.getString("stable_contact_id"))
        assertEquals("unverified", misWire.getString("identity_confidence"))
    }

    @Test
    fun switchAndLoginDetectionDistinguishesRealScreensFromChatBodyAndMeTab() {
        assertTrue(WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(".plugin.setting.ui.setting.SettingsSwitchAccountUI", emptyList()))
        assertTrue(WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(".plugin.account.ui.LoginUI", emptyList()))
        assertTrue(WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(".plugin.account.ui.LoginInputPwdUI", emptyList()))

        val realSwitchNodes = listOf(
            node(1, text = "轻触头像以切换账号", bounds = intArrayOf(180, 180, 820, 240)),
            node(2, text = "wxid_demo_cs_a", bounds = intArrayOf(220, 320, 680, 380), flags = listOf("clickable")),
            node(3, text = "当前使用", bounds = intArrayOf(700, 320, 860, 370)),
            node(4, text = "添加账号", cls = "Button", bounds = intArrayOf(180, 560, 820, 630), flags = listOf("clickable")),
        )
        assertTrue(WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(".ui.LauncherUI", realSwitchNodes))

        val realLoginNodes = listOf(
            node(1, text = "手机号登录", bounds = intArrayOf(120, 180, 540, 240)),
            node(2, text = "", hint = "请填写手机号", cls = "EditText", bounds = intArrayOf(120, 320, 880, 400), flags = listOf("editable")),
            node(3, text = "下一步", cls = "Button", bounds = intArrayOf(120, 520, 880, 600), flags = listOf("clickable")),
        )
        assertTrue(WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(".ui.LauncherUI", realLoginNodes))

        val plainBodyNodes = listOf(
            node(1, text = "我当前使用的地址是这个", bounds = intArrayOf(145, 240, 640, 300)),
            node(2, text = "请先登录微信", bounds = intArrayOf(145, 320, 460, 380)),
            node(3, text = "当前使用", bounds = intArrayOf(145, 400, 320, 460)),
            node(4, text = "登录微信", bounds = intArrayOf(145, 480, 320, 540)),
        )
        assertFalse(WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen("", plainBodyNodes))
        assertFalse(WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(".ui.LauncherUI", plainBodyNodes))

        val chatBodyNodes = listOf(
            node(1, text = "林女士", bounds = intArrayOf(300, 60, 700, 120)),
            node(2, text = "我当前使用的地址是这个", bounds = intArrayOf(145, 200, 640, 260)),
            node(3, text = "请先登录微信", bounds = intArrayOf(145, 270, 480, 330)),
            node(4, text = "轻触头像以切换账号", bounds = intArrayOf(145, 340, 580, 400)),
            node(5, text = "当前使用", bounds = intArrayOf(145, 410, 320, 470)),
            node(6, text = "微信号/QQ号/邮箱登录", bounds = intArrayOf(145, 480, 620, 540)),
            node(7, text = "手机号登录", bounds = intArrayOf(145, 550, 400, 610)),
            node(8, text = "登录微信", bounds = intArrayOf(145, 620, 360, 680)),
            node(9, text = "切换微信号", bounds = intArrayOf(145, 690, 400, 750)),
            node(10, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
            node(11, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
        )
        assertFalse(WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(".ui.LauncherUI", chatBodyNodes))

        val dialogOverChatNodes = chatBodyNodes + listOf(
            UiNodeSummary(12, "TextView", "", "登录微信", "", intArrayOf(200, 400, 800, 460), emptyList(), win = "dialog"),
            UiNodeSummary(13, "Button", "", "重新登录", "", intArrayOf(350, 520, 650, 590), listOf("clickable"), win = "dialog"),
        )
        assertTrue(WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(".ui.LauncherUI", dialogOverChatNodes))

        val engine = newEngine()
        val meDecision = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 48,
                nodeCount = 6,
                nodes = meTabNodes("wxid_demo_cs_a"),
                nowMs = 98_000L,
            )
        )
        assertTrue(meDecision.allowed)

        val chatDecision = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 48,
                nodeCount = chatBodyNodes.size,
                nodes = chatBodyNodes,
                nowMs = 98_100L,
            )
        )
        assertTrue(chatDecision.reasonZh, chatDecision.allowed)

        val a11yRes = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 48,
                nodeCount = chatBodyNodes.size,
                nodes = chatBodyNodes,
                nowMs = 98_150L,
            ),
            targetCustomerName = "林女士",
            guardDecision = chatDecision,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertTrue(a11yRes.errorReasonZh, a11yRes.ok)
        assertEquals(8, a11yRes.inboundMessages.size)

        val ocrChatBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("我当前使用的地址是这个", intArrayOf(150, 200, 640, 245)),
            OcrLineBlock("请先登录微信", intArrayOf(150, 260, 480, 305)),
            OcrLineBlock("轻触头像以切换账号", intArrayOf(150, 320, 580, 365)),
            OcrLineBlock("当前使用", intArrayOf(150, 380, 320, 425)),
            OcrLineBlock("微信号/QQ号/邮箱登录", intArrayOf(150, 440, 620, 485)),
            OcrLineBlock("手机号登录", intArrayOf(150, 500, 400, 545)),
            OcrLineBlock("登录微信", intArrayOf(150, 560, 360, 605)),
            OcrLineBlock("切换微信号", intArrayOf(150, 620, 400, 665)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        assertNull(WeChatChatBackfillVerifier.detectOcrContextBlock(ocrChatBlocks))
        val ocrChatRes = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = ocrChatBlocks,
            targetCustomerName = "林女士",
            guardDecision = chatDecision,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertTrue(ocrChatRes.errorReasonZh, ocrChatRes.ok)
        assertEquals(8, ocrChatRes.inboundMessages.size)

        assertNull(
            WeChatChatBackfillVerifier.detectOcrContextBlock(
                listOf(
                    OcrLineBlock("我当前使用的地址是这个", intArrayOf(150, 220, 640, 265)),
                    OcrLineBlock("请先登录微信", intArrayOf(150, 290, 480, 335)),
                )
            )
        )
        assertEquals(
            "IN_APP_ACCOUNT_SWITCH_UI",
            WeChatChatBackfillVerifier.detectOcrContextBlock(
                listOf(
                    OcrLineBlock("轻触头像以切换账号", intArrayOf(180, 180, 820, 230)),
                    OcrLineBlock("当前使用", intArrayOf(700, 320, 860, 365)),
                )
            )?.first,
        )
        assertEquals(
            "IN_APP_ACCOUNT_SWITCH_UI",
            WeChatChatBackfillVerifier.detectOcrContextBlock(
                listOf(
                    OcrLineBlock("微信号/QQ号/邮箱登录", intArrayOf(120, 180, 620, 235)),
                    OcrLineBlock("请填写密码", intArrayOf(120, 360, 520, 410)),
                    OcrLineBlock("登录", intArrayOf(180, 560, 820, 620)),
                )
            )?.first,
        )

        val spoofMeChatNodes = listOf(
            node(1, text = "林女士", bounds = intArrayOf(300, 60, 700, 120)),
            node(2, text = "微信号：wxid_demo_cs_a", bounds = intArrayOf(145, 220, 620, 275)),
            node(3, text = "服务", bounds = intArrayOf(145, 310, 260, 365)),
            node(4, text = "设置", bounds = intArrayOf(145, 390, 260, 445)),
            node(5, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 540, 760, 610), flags = listOf("editable")),
        )
        val spoofMeA11y = WeChatInAppAccountDetector.detectInAppAccount(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            nodes = spoofMeChatNodes,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertEquals(InAppAccountStatus.UNOBSERVABLE, spoofMeA11y.status)
        assertFalse(spoofMeA11y.isMeTab)

        val spoofMeNoBarNodes = listOf(
            node(1, text = "林女士", bounds = intArrayOf(300, 60, 700, 120)),
            node(2, text = "微信号：wxid_demo_cs_a", bounds = intArrayOf(145, 220, 620, 275)),
            node(3, text = "服务", bounds = intArrayOf(145, 310, 260, 365)),
            node(4, text = "设置", bounds = intArrayOf(145, 390, 260, 445)),
            node(5, text = "好的", bounds = intArrayOf(720, 480, 855, 540)),
        )
        val spoofMeNoBarA11y = WeChatInAppAccountDetector.detectInAppAccount(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            nodes = spoofMeNoBarNodes,
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertEquals(InAppAccountStatus.UNOBSERVABLE, spoofMeNoBarA11y.status)
        assertFalse(spoofMeNoBarA11y.isMeTab)

        val spoofMeOcrWithChrome = WeChatChatBackfillVerifier.verifyMeTabFromOcr(
            listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("微信号：wxid_demo_cs_a", intArrayOf(150, 220, 620, 265), hasBubbleContainerProof = true, bubbleId = "b1", bubbleBoundsNorm = intArrayOf(135, 210, 640, 275)),
                OcrLineBlock("服务", intArrayOf(150, 310, 260, 355)),
                OcrLineBlock("输入消息", intArrayOf(140, 560, 400, 610)),
            ),
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertFalse(spoofMeOcrWithChrome.ok)
        assertEquals("NOT_ME_TAB_SCREEN", spoofMeOcrWithChrome.errorCode)

        val spoofMeOcrNoLandmarks = WeChatChatBackfillVerifier.verifyMeTabFromOcr(
            listOf(OcrLineBlock("微信号：wxid_demo_cs_a", intArrayOf(220, 220, 720, 270))),
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertFalse(spoofMeOcrNoLandmarks.ok)
        assertEquals("OCR_ME_TAB_NOT_FOUND", spoofMeOcrNoLandmarks.errorCode)

        val sentenceWxidOcr = WeChatChatBackfillVerifier.verifyMeTabFromOcr(
            listOf(
                OcrLineBlock("我的微信号：wxid_demo_cs_a 请核对", intArrayOf(150, 220, 720, 270)),
                OcrLineBlock("服务", intArrayOf(120, 420, 300, 470)),
            ),
            expectedWechatId = "wxid_demo_cs_a",
        )
        assertFalse(sentenceWxidOcr.ok)
        assertEquals("OCR_ME_TAB_NOT_FOUND", sentenceWxidOcr.errorCode)
    }

    @Test
    fun backfillCrossViewportUndatedSameTextUsesAdjacentContextAndOverlapContinuity() {
        val engine = newEngine()
        val meDecision = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 60,
                nodeCount = 6,
                nodes = meTabNodes("wxid_demo_cs_a"),
                nowMs = 100_000L,
            )
        )
        assertTrue(meDecision.allowed)

        val contact = VerifiedContactSession(
            verificationId = "v_lin_ctx",
            role = ContactVerificationRole.CUSTOMER,
            stableContactId = "wxid_lin_ctx",
            displayTitle = "林女士",
            primaryWechatId = "wxid_demo_cs_a",
            chatWindowTitle = "林女士",
        )

        val vp1Nodes = listOf(
            node(1, text = "林女士", bounds = intArrayOf(300, 60, 700, 120)),
            node(2, text = "明天能发货吗", bounds = intArrayOf(145, 220, 560, 280)),
            node(3, text = "明天下午发", bounds = intArrayOf(340, 310, 855, 370)),
            node(4, text = "好的", bounds = intArrayOf(145, 400, 290, 460)),
            node(5, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
            node(6, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
        )
        val vp1 = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 60,
                nodeCount = vp1Nodes.size,
                nodes = vp1Nodes,
                nowMs = 100_100L,
            ),
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
            alreadyCapturedKeys = engine.snapshotBackfillDedupKeys(),
            verifiedContact = contact,
            priorViewportsByScope = engine.snapshotBackfillViewports(),
        )
        assertTrue(vp1.errorReasonZh, vp1.ok)
        assertEquals(listOf("明天能发货吗", "好的"), vp1.inboundMessages.map { it.text })
        val vp1OkMsg = vp1.inboundMessages[1]
        engine.recordBackfillResult(vp1)

        val vp2DisjointNodes = listOf(
            node(1, text = "林女士", bounds = intArrayOf(300, 60, 700, 120)),
            node(2, text = "改发顺丰可以吗", bounds = intArrayOf(145, 220, 600, 280)),
            node(3, text = "可以的，已备注", bounds = intArrayOf(340, 310, 855, 370)),
            node(4, text = "好的", bounds = intArrayOf(145, 400, 290, 460)),
            node(5, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
            node(6, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
        )
        val vp2 = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 60,
                nodeCount = vp2DisjointNodes.size,
                nodes = vp2DisjointNodes,
                nowMs = 100_200L,
            ),
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
            alreadyCapturedKeys = engine.snapshotBackfillDedupKeys(),
            verifiedContact = contact,
            priorViewportsByScope = engine.snapshotBackfillViewports(),
        )
        assertTrue(vp2.errorReasonZh, vp2.ok)
        assertEquals(listOf("改发顺丰可以吗", "好的"), vp2.inboundMessages.map { it.text })
        val vp2OkMsg = vp2.inboundMessages[1]
        assertNotEquals(vp1OkMsg.sourceMsgId, vp2OkMsg.sourceMsgId)
        assertNotEquals(vp1OkMsg.dedupeKey, vp2OkMsg.dedupeKey)
        engine.recordBackfillResult(vp2)

        val vp3OverlapDownNodes = listOf(
            node(1, text = "林女士", bounds = intArrayOf(300, 60, 700, 120)),
            node(2, text = "可以的，已备注", bounds = intArrayOf(340, 210, 855, 270)),
            node(3, text = "好的", bounds = intArrayOf(145, 300, 290, 360)),
            node(4, text = "单号记得发我", bounds = intArrayOf(145, 390, 560, 450)),
            node(5, text = "收到后我发您", bounds = intArrayOf(340, 480, 855, 540)),
            node(6, text = "好的", bounds = intArrayOf(145, 570, 290, 630)),
            node(7, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
            node(8, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
        )
        val vp3 = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 60,
                nodeCount = vp3OverlapDownNodes.size,
                nodes = vp3OverlapDownNodes,
                nowMs = 100_300L,
            ),
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
            alreadyCapturedKeys = engine.snapshotBackfillDedupKeys(),
            verifiedContact = contact,
            priorViewportsByScope = engine.snapshotBackfillViewports(),
        )
        assertTrue(vp3.errorReasonZh, vp3.ok)
        assertEquals(listOf("单号记得发我", "好的"), vp3.inboundMessages.map { it.text })
        val vp3NewOkMsg = vp3.inboundMessages[1]
        assertNotEquals(vp1OkMsg.sourceMsgId, vp3NewOkMsg.sourceMsgId)
        assertNotEquals(vp2OkMsg.sourceMsgId, vp3NewOkMsg.sourceMsgId)
        engine.recordBackfillResult(vp3)

        val vp4ScrollUpNodes = listOf(
            node(1, text = "林女士", bounds = intArrayOf(300, 60, 700, 120)),
            node(2, text = "先确认尺码", bounds = intArrayOf(145, 200, 520, 260)),
            node(3, text = "好的", bounds = intArrayOf(145, 290, 290, 350)),
            node(4, text = "明天能发货吗", bounds = intArrayOf(145, 380, 560, 440)),
            node(5, text = "明天下午发", bounds = intArrayOf(340, 470, 855, 530)),
            node(6, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
            node(7, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
        )
        val vp4 = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 60,
                nodeCount = vp4ScrollUpNodes.size,
                nodes = vp4ScrollUpNodes,
                nowMs = 100_400L,
            ),
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
            alreadyCapturedKeys = engine.snapshotBackfillDedupKeys(),
            verifiedContact = contact,
            priorViewportsByScope = engine.snapshotBackfillViewports(),
        )
        assertTrue(vp4.errorReasonZh, vp4.ok)
        assertEquals(listOf("先确认尺码", "好的"), vp4.inboundMessages.map { it.text })
        assertNotEquals(vp1OkMsg.sourceMsgId, vp4.inboundMessages[1].sourceMsgId)
        engine.recordBackfillResult(vp4)

        val ambiguousBoundaryNodes = listOf(
            node(1, text = "林女士", bounds = intArrayOf(300, 60, 700, 120)),
            node(2, text = "好的", bounds = intArrayOf(145, 220, 290, 280)),
            node(3, text = "谢谢老板", bounds = intArrayOf(145, 310, 480, 370)),
            node(4, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
            node(5, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
        )
        val ambiguousRes = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 60,
                nodeCount = ambiguousBoundaryNodes.size,
                nodes = ambiguousBoundaryNodes,
                nowMs = 100_500L,
            ),
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
            alreadyCapturedKeys = engine.snapshotBackfillDedupKeys(),
            verifiedContact = contact,
            priorViewportsByScope = engine.snapshotBackfillViewports(),
        )
        assertFalse(ambiguousRes.ok)
        assertEquals("BACKFILL_OVERLAP_AMBIGUOUS", ambiguousRes.errorCode)

        val ocrVp1 = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("黑色风衣还有吗", intArrayOf(150, 220, 560, 275)),
                OcrLineBlock("黑色有现货", intArrayOf(360, 305, 845, 360)),
                OcrLineBlock("好的", intArrayOf(150, 390, 290, 445)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
            alreadyCapturedKeys = engine.snapshotBackfillDedupKeys(),
            verifiedContact = contact,
            priorViewportsByScope = engine.snapshotBackfillViewports(),
        )
        assertTrue(ocrVp1.errorReasonZh, ocrVp1.ok)
        assertEquals(listOf("黑色风衣还有吗", "好的"), ocrVp1.inboundMessages.map { it.text })
        engine.recordBackfillResult(ocrVp1)

        val ocrVp2 = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("黑色有现货", intArrayOf(360, 220, 845, 275)),
                OcrLineBlock("好的", intArrayOf(150, 305, 290, 360)),
                OcrLineBlock("请尽快发出", intArrayOf(150, 390, 520, 445)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            targetCustomerName = "林女士",
            guardDecision = meDecision,
            expectedWechatId = "wxid_demo_cs_a",
            alreadyCapturedKeys = engine.snapshotBackfillDedupKeys(),
            verifiedContact = contact,
            priorViewportsByScope = engine.snapshotBackfillViewports(),
        )
        assertTrue(ocrVp2.errorReasonZh, ocrVp2.ok)
        assertEquals(listOf("请尽快发出"), ocrVp2.inboundMessages.map { it.text })
    }

    @Test
    fun multiWindowVisibleWeChatCloneUnknownOrSplitBlocksWhileSingleVerifiedPrimaryAndCleanAppsStayAllowed() {
        val engine = newEngine()
        val meWin = VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 301, zOrder = 0)
        val meOk = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowTitle = "微信",
                windowId = 301,
                nodeCount = 6,
                nodes = meTabNodes("wxid_demo_cs_a"),
                nowMs = 300_000L,
                visibleWindows = listOf(meWin),
            )
        )
        assertTrue(meOk.allowed)
        assertEquals(WeChatWindowSource.PRIMARY_VERIFIED, meOk.source)

        val splitOverCloneFg = engine.onForegroundOrWindowChanged(
            pkg = "com.android.settings",
            activity = ".Settings",
            windowId = 401,
            nowMs = 300_100L,
            windowTitle = "设置",
            visibleWindows = listOf(
                VisibleWindowMeta(pkg = "com.android.settings", windowTitle = "设置", windowId = 401, zOrder = 0),
                VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信(分身)", windowId = 999, zOrder = 1),
            ),
        )
        assertFalse(splitOverCloneFg.allowed)
        assertEquals(WeChatWindowSource.CLONE_B, splitOverCloneFg.source)
        assertEquals("CLONE_WINDOW_FORBIDDEN", splitOverCloneFg.errorCode)

        val twoWeChatWins = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowTitle = "微信",
                windowId = 301,
                nodeCount = 4,
                nodes = chatNodes("林女士", "你好"),
                nowMs = 300_200L,
                visibleWindows = listOf(
                    meWin,
                    VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 302, zOrder = 1),
                ),
            )
        )
        assertFalse(twoWeChatWins.allowed)
        assertEquals("WECHAT_SOURCE_UNKNOWN", twoWeChatWins.errorCode)

        val unknownOverWeChat = engine.onWindowObservation(
            WindowObservationInput(
                pkg = "com.android.settings",
                activity = ".Settings",
                windowTitle = "设置",
                windowId = 401,
                nodeCount = 1,
                nodes = listOf(node(1, text = "设置")),
                nowMs = 300_300L,
                visibleWindows = listOf(
                    VisibleWindowMeta(pkg = "com.android.settings", windowTitle = "设置", windowId = 401, zOrder = 0),
                    VisibleWindowMeta(pkg = "", windowTitle = "", windowId = 402, zOrder = 1, rootReadable = false),
                ),
            )
        )
        assertFalse(unknownOverWeChat.allowed)
        assertEquals("WECHAT_SOURCE_UNKNOWN", unknownOverWeChat.errorCode)

        val reVerified = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowTitle = "微信",
                windowId = 301,
                nodeCount = 6,
                nodes = meTabNodes("wxid_demo_cs_a"),
                nowMs = 300_400L,
                visibleWindows = listOf(meWin),
            )
        )
        assertTrue(reVerified.allowed)
        assertEquals(WeChatWindowSource.PRIMARY_VERIFIED, reVerified.source)

        engine.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "林女士", nowMs = 300_450L)
        val ocrMultiWinBlocked = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110))),
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = 301,
                nowMs = 300_500L,
                visibleWindows = listOf(
                    meWin,
                    VisibleWindowMeta(pkg = "com.android.settings", windowTitle = "设置", windowId = 401, zOrder = 1),
                ),
            ),
            explicitOneTimeUserConsent = true,
        )
        assertFalse(ocrMultiWinBlocked.ok)
        assertEquals("WECHAT_SOURCE_UNKNOWN", ocrMultiWinBlocked.errorCode)

        engine.beginOcrConsentSuspension(expectedWindowId = 301, nowMs = 300_600L)
        assertFalse(
            engine.restoreOcrConsentIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = 301,
                nowMs = 300_650L,
                visibleWindows = listOf(
                    meWin,
                    VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信(分身)", windowId = 999, zOrder = 1),
                ),
            )
        )

        val backfillMultiWinBlocked = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
            ocrBlocks = listOf(OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110))),
            targetCustomerName = "林女士",
            guardDecision = reVerified,
            expectedWechatId = "wxid_demo_cs_a",
            visibleWindows = listOf(
                meWin,
                VisibleWindowMeta(pkg = "com.android.settings", windowTitle = "设置", windowId = 401, zOrder = 1),
            ),
        )
        assertFalse(backfillMultiWinBlocked.ok)
        assertEquals("WECHAT_SOURCE_UNKNOWN", backfillMultiWinBlocked.errorCode)

        val cleanMultiNonWeChat = engine.onWindowObservation(
            WindowObservationInput(
                pkg = "com.android.settings",
                activity = ".Settings",
                windowTitle = "应用双开",
                windowId = 405,
                nodeCount = 1,
                nodes = listOf(node(1, text = "应用双开")),
                nowMs = 300_700L,
                visibleWindows = listOf(
                    VisibleWindowMeta(pkg = "com.android.settings", windowTitle = "应用双开", windowId = 405, zOrder = 0),
                    VisibleWindowMeta(pkg = "com.android.chrome", windowTitle = "Chrome", windowId = 406, zOrder = 1),
                ),
            )
        )
        assertTrue(cleanMultiNonWeChat.allowed)
        assertEquals(WeChatWindowSource.NON_WECHAT, cleanMultiNonWeChat.source)
    }
}
