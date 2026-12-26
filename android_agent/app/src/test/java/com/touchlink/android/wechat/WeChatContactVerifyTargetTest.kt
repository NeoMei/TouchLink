package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatContactVerifyTargetTest {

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

    private fun newGuardEngine(
        boundWechatId: String = "wxid_cs_primary",
        subscriptionId: String = "sub_target_1",
        bindingVersion: Int = 2,
    ) = WeChatGuardEngine(
        WeChatIsolationConfig(
            sameDeviceDualMode = true,
            csSlot = "primary",
            managerSlot = "clone",
            boundAccountName = "客服主号",
            boundWechatId = boundWechatId,
            subscriptionId = subscriptionId,
            bindingVersion = bindingVersion,
        )
    )

    private fun meTabNodes(wechatId: String = "wxid_cs_primary"): List<UiNodeSummary> = listOf(
        node(1, text = "客服主号", bounds = intArrayOf(220, 140, 620, 200)),
        node(2, text = "微信号：$wechatId", bounds = intArrayOf(220, 220, 760, 275)),
        node(3, text = "服务", bounds = intArrayOf(120, 420, 900, 500)),
        node(4, text = "设置", bounds = intArrayOf(120, 800, 900, 880)),
    )

    private fun privateChatNodes(title: String, msg: String = "您好，我想咨询一下"): List<UiNodeSummary> = listOf(
        node(1, text = title, bounds = intArrayOf(300, 60, 700, 120)),
        node(2, text = msg, bounds = intArrayOf(140, 320, 620, 400)),
        node(3, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
        node(4, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
    )

    private fun contactProfileNodes(
        displayTitle: String,
        wechatId: String,
        nickname: String = "",
    ): List<UiNodeSummary> = buildList {
        add(node(1, text = displayTitle, bounds = intArrayOf(220, 150, 700, 210)))
        if (nickname.isNotBlank()) {
            add(node(2, text = "昵称：$nickname", bounds = intArrayOf(220, 225, 700, 275)))
        }
        add(node(3, text = "微信号：$wechatId", bounds = intArrayOf(220, 290, 760, 345)))
        add(node(4, text = "设置备注和标签", bounds = intArrayOf(120, 440, 900, 510), flags = listOf("clickable")))
        add(node(5, text = "发消息", bounds = intArrayOf(220, 820, 820, 900), flags = listOf("clickable")))
    }

    @Test
    fun helperIsolatesCustomerWechatIdBackfillTargetAndManagerPairing() {
        val customerWithId = WeChatContactVerifyTargetHelper.buildLaunchSpec(
            roleWire = "customer",
            customerWechatId = "  wxid_lin_target_2 ",
            pairingCode = "AB12CD",
        )
        assertEquals(ContactVerificationRole.CUSTOMER, customerWithId.role)
        assertEquals("", customerWithId.targetDisplayName)
        assertEquals("wxid_lin_target_2", customerWithId.expectedStableContactId)
        assertEquals("", customerWithId.pairingCode)

        val customerOptionalBlank = WeChatContactVerifyTargetHelper.buildLaunchSpec(
            roleWire = "customer",
            customerWechatId = "   ",
            pairingCode = "AB12CD",
        )
        assertEquals(ContactVerificationRole.CUSTOMER, customerOptionalBlank.role)
        assertEquals("", customerOptionalBlank.targetDisplayName)
        assertEquals("", customerOptionalBlank.expectedStableContactId)
        assertEquals("", customerOptionalBlank.pairingCode)

        val managerSpec = WeChatContactVerifyTargetHelper.buildLaunchSpec(
            roleWire = "manager",
            customerWechatId = "wxid_lin_target_2",
            pairingCode = " ab12cd ",
        )
        assertEquals(ContactVerificationRole.MANAGER, managerSpec.role)
        assertEquals("", managerSpec.targetDisplayName)
        assertEquals("", managerSpec.expectedStableContactId)
        assertEquals("ab12cd", managerSpec.pairingCode)

        val managerExtras = WeChatContactVerifyTargetHelper.fromIntentExtras(
            roleWire = "manager",
            targetDisplayName = "旧手动补拉客户",
            expectedStableContactId = "wxid_lin_target_2",
            pairingCode = " XY89ZT ",
        )
        assertEquals(ContactVerificationRole.MANAGER, managerExtras.role)
        assertEquals("", managerExtras.targetDisplayName)
        assertEquals("", managerExtras.expectedStableContactId)
        assertEquals("XY89ZT", managerExtras.pairingCode)

        val toManager = WeChatContactVerifyTargetHelper.switchRole(
            nextRoleWire = "manager",
            customerWechatId = "wxid_lin_target_2",
            pairingCode = "AB12CD",
        )
        assertEquals(ContactVerificationRole.MANAGER, toManager.role)
        assertEquals("", toManager.customerWechatId)
        assertEquals("AB12CD", toManager.pairingCode)

        val toCustomer = WeChatContactVerifyTargetHelper.switchRole(
            nextRoleWire = "customer",
            customerWechatId = "wxid_lin_target_2",
            pairingCode = "AB12CD",
        )
        assertEquals(ContactVerificationRole.CUSTOMER, toCustomer.role)
        assertEquals("wxid_lin_target_2", toCustomer.customerWechatId)
        assertEquals("", toCustomer.pairingCode)

        assertEquals("", WeChatContactVerifyTargetHelper.ocrTargetForMode("verify_step", "", "旧补拉客户"))
        assertEquals("", WeChatContactVerifyTargetHelper.ocrTargetForMode("verify_step", "旧补拉客户", "旧补拉客户"))
        assertEquals("", WeChatContactVerifyTargetHelper.ocrTargetForMode("me_tab", "旧补拉客户", "旧补拉客户"))
        assertEquals("", WeChatContactVerifyTargetHelper.ocrTargetForMode("live_ocr", "旧补拉客户", "旧补拉客户"))
        assertEquals("手动客户B", WeChatContactVerifyTargetHelper.ocrTargetForMode("chat", "手动客户B", "旧补拉客户"))
        assertEquals("旧补拉客户", WeChatContactVerifyTargetHelper.ocrTargetForMode("chat", "", "旧补拉客户"))
    }

    @Test
    fun a11yRejectsSameNameDifferentWechatIdAndSpoofedChatHeaderThenConfirmsMatchingTarget() {
        val engine = newGuardEngine()
        val start = engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "",
            expectedStableContactId = "wxid_lin_target_2",
            nowMs = 10_000L,
        )
        assertFalse(start.ok)
        assertEquals("need_primary_me_tab", start.step)

        val meOk = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 41,
                nodeCount = 4,
                nodes = meTabNodes(),
                nowMs = 10_100L,
            )
        )
        assertFalse(meOk.ok)
        assertEquals("need_private_chat", meOk.step)

        // Spoofed contact whose display title mimics the expected WeChat ID must NOT confirm without exact profile ID match.
        val spoofChat = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 41,
                nodeCount = 4,
                nodes = privateChatNodes("wxid_lin_target_2", "你好，这是冒充会话"),
                nowMs = 10_200L,
            )
        )
        assertFalse(spoofChat.ok)
        assertEquals("need_contact_profile", spoofChat.step)
        assertNull(engine.getActiveVerifiedContact(nowMs = 10_200L))

        val spoofProfile = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 41,
                nodeCount = 5,
                nodes = contactProfileNodes("wxid_lin_target_2", "wxid_imposter_9"),
                nowMs = 10_300L,
            )
        )
        assertFalse(spoofProfile.ok)
        assertEquals("CONTACT_WECHAT_ID_MISMATCH", spoofProfile.errorCode)
        assertTrue(engine.hasPendingContactVerification())
        assertNull(engine.getActiveVerifiedContact(nowMs = 10_300L))
        val spoofPrompt = WeChatUiGuidance.verificationPrompt(spoofProfile)
        assertFalse(spoofPrompt.contains("wxid_lin_target_2"))
        assertFalse(spoofPrompt.contains("wxid_imposter_9"))

        // Same display name ("林女士") with a different WeChat ID must be rejected.
        val wrongLinChat = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 41,
                nodeCount = 4,
                nodes = privateChatNodes("林女士", "我是另一个林女士"),
                nowMs = 10_400L,
            )
        )
        assertFalse(wrongLinChat.ok)
        assertEquals("need_contact_profile", wrongLinChat.step)

        val wrongLinProfile = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 41,
                nodeCount = 5,
                nodes = contactProfileNodes("林女士", "wxid_lin_other_1", nickname = "林女士"),
                nowMs = 10_500L,
            )
        )
        assertFalse(wrongLinProfile.ok)
        assertEquals("CONTACT_WECHAT_ID_MISMATCH", wrongLinProfile.errorCode)
        assertNull(engine.getActiveVerifiedContact(nowMs = 10_500L))
        assertTrue(engine.hasPendingContactVerification())

        // Opening the real target ("林女士" with wxid_lin_target_2) preserves the active target and confirms.
        val rightLinChat = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 41,
                nodeCount = 4,
                nodes = privateChatNodes("林女士", "我刚才发过微信号给您"),
                nowMs = 10_600L,
            )
        )
        assertFalse(rightLinChat.ok)
        assertEquals("need_contact_profile", rightLinChat.step)

        val rightLinProfile = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 41,
                nodeCount = 5,
                nodes = contactProfileNodes("林女士", "wxid_lin_target_2", nickname = "林女士"),
                nowMs = 10_700L,
            )
        )
        assertTrue(rightLinProfile.reasonZh, rightLinProfile.ok)
        assertEquals("verified", rightLinProfile.step)
        assertEquals("wxid_lin_target_2", rightLinProfile.session?.stableContactId)
        assertEquals("林女士", rightLinProfile.session?.displayTitle)

        val confirm = engine.confirmServerContactVerification(
            localVerificationId = rightLinProfile.session!!.verificationId,
            serverVerificationId = "srv_lin_2",
            subscriptionId = "sub_target_1",
            bindingVersion = 2,
            nowMs = 10_800L,
        )
        assertNotNull(confirm)
        assertEquals("wxid_lin_target_2", engine.getActiveVerifiedContact(nowMs = 10_900L)?.stableContactId)
    }

    @Test
    fun ocrRejectsMismatchAndConfirmsRemarkDifferingFromNicknameAndWechatIdAcrossConsentSuspension() {
        val engine = newGuardEngine()
        engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "",
            expectedStableContactId = "wxid_vip_zhao_88",
            nowMs = 20_000L,
        )

        val meOcr = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("客服主号", intArrayOf(220, 140, 560, 200)),
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 720, 270)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 20_100L),
            explicitOneTimeUserConsent = true,
        )
        assertFalse(meOcr.ok)
        assertEquals("need_private_chat", meOcr.step)

        // Simulate OneShotOcrConsentActivity suspension + restore on WeChat window 88.
        engine.beginOcrConsentSuspension(expectedWindowId = 88, nowMs = 20_150L)
        engine.noteOcrConsentActivityWindow(windowId = 900, nowMs = 20_160L)
        val systemFg = engine.onForegroundOrWindowChanged(
            pkg = "com.android.systemui",
            activity = ".MediaProjectionPermissionActivity",
            windowId = 901,
            nowMs = 20_170L,
        )
        assertEquals(WeChatWindowSource.NON_WECHAT, systemFg.source)
        assertTrue(
            engine.restoreOcrConsentIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = 88,
                nowMs = 20_200L,
            )
        )

        val chatOcr = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("VIP-赵总", intArrayOf(360, 55, 640, 110)),
                OcrLineBlock("请按这个微信号核对", intArrayOf(150, 230, 620, 290)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 20_300L),
            explicitOneTimeUserConsent = true,
        )
        assertFalse(chatOcr.ok)
        assertEquals("need_contact_profile", chatOcr.step)

        // Wrong contact sharing remark "VIP-赵总" with wrong WeChat ID must fail in OCR too.
        val wrongProfileOcr = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("VIP-赵总", intArrayOf(240, 150, 620, 205)),
                OcrLineBlock("昵称：赵总", intArrayOf(240, 215, 620, 260)),
                OcrLineBlock("微信号：wxid_zhao_wrong_1", intArrayOf(240, 270, 720, 320)),
                OcrLineBlock("发消息", intArrayOf(300, 820, 720, 890)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 20_400L),
            explicitOneTimeUserConsent = true,
        )
        assertFalse(wrongProfileOcr.ok)
        assertEquals("CONTACT_WECHAT_ID_MISMATCH", wrongProfileOcr.errorCode)
        assertNull(engine.getActiveVerifiedContact(nowMs = 20_400L))
        assertFalse(wrongProfileOcr.reasonZh.contains("wxid_vip_zhao_88"))
        assertFalse(wrongProfileOcr.reasonZh.contains("wxid_zhao_wrong_1"))

        // Mismatched profile title vs observed chat ("VIP-赵总") must fail.
        val wrongTitleProfileOcr = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("其他客户", intArrayOf(240, 150, 620, 205)),
                OcrLineBlock("昵称：小赵", intArrayOf(240, 215, 620, 260)),
                OcrLineBlock("微信号：wxid_vip_zhao_88", intArrayOf(240, 270, 720, 320)),
                OcrLineBlock("发消息", intArrayOf(300, 820, 720, 890)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 20_450L),
            explicitOneTimeUserConsent = true,
        )
        assertFalse(wrongTitleProfileOcr.ok)
        assertEquals("CONTACT_PROFILE_TITLE_MISMATCH", wrongTitleProfileOcr.errorCode)

        // Matching remark ("VIP-赵总"), differing nickname ("小赵"), and exact expected WeChat ID succeeds.
        val matchedProfileOcr = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("VIP-赵总", intArrayOf(240, 150, 620, 205)),
                OcrLineBlock("昵称：小赵", intArrayOf(240, 215, 620, 260)),
                OcrLineBlock("微信号：wxid_vip_zhao_88", intArrayOf(240, 270, 720, 320)),
                OcrLineBlock("发消息", intArrayOf(300, 820, 720, 890)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 88, nowMs = 20_500L),
            explicitOneTimeUserConsent = true,
        )
        assertTrue(matchedProfileOcr.reasonZh, matchedProfileOcr.ok)
        assertEquals("verified", matchedProfileOcr.step)
        assertEquals("wxid_vip_zhao_88", matchedProfileOcr.session?.stableContactId)
        assertEquals("VIP-赵总", matchedProfileOcr.session?.displayTitle)
        assertEquals("小赵", matchedProfileOcr.session?.profileNickname)
    }

    @Test
    fun a11yAllowsOptionalBlankWechatIdAndRemarkDifferingFromNickname() {
        val engine = newGuardEngine()
        engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "",
            expectedStableContactId = "",
            nowMs = 30_000L,
        )
        engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 51,
                nodeCount = 4,
                nodes = meTabNodes(),
                nowMs = 30_100L,
            )
        )
        val chatStep = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 51,
                nodeCount = 4,
                nodes = privateChatNodes("华东渠道-备注名", "请帮忙核对订单"),
                nowMs = 30_200L,
            )
        )
        assertEquals("need_contact_profile", chatStep.step)

        val profileStep = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 51,
                nodeCount = 5,
                nodes = contactProfileNodes("华东渠道-备注名", "wxid_lee_900", nickname = "小李"),
                nowMs = 30_300L,
            )
        )
        assertTrue(profileStep.reasonZh, profileStep.ok)
        assertEquals("verified", profileStep.step)
        assertEquals("华东渠道-备注名", profileStep.session?.displayTitle)
        assertEquals("小李", profileStep.session?.profileNickname)
        assertEquals("wxid_lee_900", profileStep.session?.stableContactId)
    }

    @Test
    fun switchTargetRoleManagerIsolationValidationAndExpiryNeverConfirmOrReuseStalePerson() {
        val engine = newGuardEngine()

        // Invalid & self-account expected WeChat ID must fail cleanly without leaking raw IDs.
        val invalidId = engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            expectedStableContactId = "123",
            nowMs = 40_000L,
        )
        assertFalse(invalidId.ok)
        assertEquals("CONTACT_WECHAT_ID_INVALID", invalidId.errorCode)
        assertTrue(WeChatUiGuidance.verificationPrompt(invalidId).contains("微信号"))

        val selfId = engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            expectedStableContactId = "wxid_cs_primary",
            nowMs = 40_050L,
        )
        assertFalse(selfId.ok)
        assertEquals("CONTACT_IS_SELF_ACCOUNT", selfId.errorCode)
        assertFalse(WeChatUiGuidance.verificationPrompt(selfId).contains("wxid_cs_primary"))

        // Verify and server-confirm Customer A.
        engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            expectedStableContactId = "wxid_cust_a_1",
            nowMs = 40_100L,
        )
        engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 61,
                nodeCount = 4,
                nodes = meTabNodes(),
                nowMs = 40_150L,
            )
        )
        engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 61,
                nodeCount = 4,
                nodes = privateChatNodes("客户A", "你好"),
                nowMs = 40_200L,
            )
        )
        val verifiedA = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 61,
                nodeCount = 5,
                nodes = contactProfileNodes("客户A", "wxid_cust_a_1"),
                nowMs = 40_250L,
            )
        )
        assertTrue(verifiedA.ok)
        val confirmedA = engine.confirmServerContactVerification(
            localVerificationId = verifiedA.session!!.verificationId,
            serverVerificationId = "srv_cust_a",
            subscriptionId = "sub_target_1",
            bindingVersion = 2,
            nowMs = 40_300L,
        )
        assertNotNull(confirmedA)

        // Active confirmed session stays reusable while viewing the verified contact's chat before expiry.
        val activeObs = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 61,
                nodeCount = 4,
                nodes = privateChatNodes("客户A", "继续咨询"),
                nowMs = 40_350L,
            )
        )
        assertTrue(activeObs.allowed)
        assertEquals("wxid_cust_a_1", engine.getActiveVerifiedContact(nowMs = 40_400L)?.stableContactId)

        // Switching to Customer B clears Customer A's session and requires fresh verification.
        val switchToB = engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            expectedStableContactId = "wxid_cust_b_2",
            nowMs = 40_500L,
        )
        assertFalse(switchToB.ok)
        assertEquals("need_private_chat", switchToB.step)
        assertNull(engine.getActiveVerifiedContact(nowMs = 40_500L))

        // Expired pending flow must fail on both A11y and OCR and never confirm.
        val expiredA11y = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 61,
                nodeCount = 5,
                nodes = contactProfileNodes("客户B", "wxid_cust_b_2"),
                nowMs = 40_500L + PENDING_CONTACT_VERIFICATION_FLOW_TTL_MS + 1_000L,
            )
        )
        assertFalse(expiredA11y.ok)
        assertEquals("CONTACT_SESSION_EXPIRED", expiredA11y.errorCode)
        assertNull(engine.getActiveVerifiedContact(nowMs = 40_500L + PENDING_CONTACT_VERIFICATION_FLOW_TTL_MS + 1_000L))

        engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            expectedStableContactId = "wxid_cust_b_2",
            nowMs = 2_000_000L,
        )
        val expiredOcr = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("客户B", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("你好", intArrayOf(150, 230, 560, 290)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 61,
                nowMs = 2_000_000L + PENDING_CONTACT_VERIFICATION_FLOW_TTL_MS + 1_000L,
            ),
            explicitOneTimeUserConsent = true,
        )
        assertFalse(expiredOcr.ok)
        assertEquals("CONTACT_SESSION_EXPIRED", expiredOcr.errorCode)

        // Verify manual manager pairing via helper-sanitized UI/Intent inputs strips customer target/ID.
        val mgrSpecFromUi = WeChatContactVerifyTargetHelper.buildLaunchSpec(
            roleWire = "manager",
            customerWechatId = "wxid_cust_b_2",
            pairingCode = "AB12CD",
        )
        assertEquals(ContactVerificationRole.MANAGER, mgrSpecFromUi.role)
        assertEquals("", mgrSpecFromUi.targetDisplayName)
        assertEquals("", mgrSpecFromUi.expectedStableContactId)
        assertEquals("AB12CD", mgrSpecFromUi.pairingCode)

        val mgrSpecFromIntent = WeChatContactVerifyTargetHelper.fromIntentExtras(
            roleWire = "manager",
            targetDisplayName = "旧客户备注",
            expectedStableContactId = "wxid_cust_b_2",
            pairingCode = "AB12CD",
        )
        assertEquals(mgrSpecFromUi, mgrSpecFromIntent)

        val startManager = engine.startContactVerificationFlow(
            role = mgrSpecFromIntent.role,
            targetDisplayName = mgrSpecFromIntent.targetDisplayName,
            pairingCode = mgrSpecFromIntent.pairingCode,
            expectedStableContactId = mgrSpecFromIntent.expectedStableContactId,
            nowMs = 3_000_000L,
        )
        assertFalse(startManager.ok)
        assertEquals("need_primary_me_tab", startManager.step)

        val mgrMe = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 61,
                nodeCount = 4,
                nodes = meTabNodes(),
                nowMs = 3_000_050L,
            )
        )
        assertEquals("need_private_chat", mgrMe.step)

        val mgrChat = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 61,
                nodeCount = 4,
                nodes = privateChatNodes("运营经理", "绑定 AB12CD"),
                nowMs = 3_000_100L,
            )
        )
        assertEquals("need_contact_profile", mgrChat.step)

        val mgrProfile = engine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 61,
                nodeCount = 5,
                nodes = contactProfileNodes("运营经理", "wxid_mgr_real_7"),
                nowMs = 3_000_200L,
            )
        )
        assertTrue(mgrProfile.reasonZh, mgrProfile.ok)
        assertEquals("verified", mgrProfile.step)
        assertEquals(ContactVerificationRole.MANAGER, mgrProfile.session?.role)
        assertEquals("wxid_mgr_real_7", mgrProfile.session?.stableContactId)
        assertNotNull(engine.getActiveVerifiedContact(nowMs = 3_000_200L))
    }

    @Test
    fun managerAutoSwitchAndOcrEnforceExpectedManagerWechatId() {
        val ocrEngine = newGuardEngine()
        val ocrStart = ocrEngine.startContactVerificationFlow(
            role = ContactVerificationRole.MANAGER,
            targetDisplayName = "运营经理",
            expectedStableContactId = "wxid_mgr_real_7",
            nowMs = 10_000L,
        )
        assertEquals("need_primary_me_tab", ocrStart.step)
        assertEquals(
            "need_private_chat",
            ocrEngine.stepContactVerificationFromOcr(
                ocrBlocks = listOf(
                    OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 720, 270)),
                    OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
                ),
                input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 71, nowMs = 10_100L),
                explicitOneTimeUserConsent = true,
            ).step,
        )
        assertEquals(
            "need_contact_profile",
            ocrEngine.stepContactVerificationFromOcr(
                ocrBlocks = listOf(
                    OcrLineBlock("运营经理", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("收到，正在处理", intArrayOf(150, 230, 560, 290)),
                ),
                input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 71, nowMs = 10_200L),
                explicitOneTimeUserConsent = true,
            ).step,
        )

        val ocrWrongMgr = ocrEngine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("运营经理", intArrayOf(240, 150, 620, 205)),
                OcrLineBlock("微信号：wxid_mgr_other_9", intArrayOf(240, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 71, nowMs = 10_300L),
            explicitOneTimeUserConsent = true,
        )
        assertFalse(ocrWrongMgr.ok)
        assertEquals("CONTACT_WECHAT_ID_MISMATCH", ocrWrongMgr.errorCode)
        assertNull(ocrWrongMgr.eventPayload)
        assertNull(ocrEngine.getActiveVerifiedContact(nowMs = 10_300L))

        val ocrRightMgr = ocrEngine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("运营经理", intArrayOf(240, 150, 620, 205)),
                OcrLineBlock("微信号：wxid_mgr_real_7", intArrayOf(240, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 71, nowMs = 10_400L),
            explicitOneTimeUserConsent = true,
        )
        assertTrue(ocrRightMgr.reasonZh, ocrRightMgr.ok)
        assertEquals(ContactVerificationRole.MANAGER, ocrRightMgr.session?.role)
        assertEquals("wxid_mgr_real_7", ocrRightMgr.session?.stableContactId)

        // A11y manager auto-switch target check (e.g., from WeChatPrivateChatPreparer) must also reject wrong IDs.
        val a11yEngine = newGuardEngine()
        a11yEngine.startContactVerificationFlow(
            role = ContactVerificationRole.MANAGER,
            targetDisplayName = "运营经理",
            expectedStableContactId = "wxid_mgr_real_7",
            nowMs = 20_000L,
        )
        assertEquals(
            "need_private_chat",
            a11yEngine.stepContactVerification(
                WindowObservationInput(pkg = WECHAT_PACKAGE, activity = ".ui.LauncherUI", windowId = 72, nodeCount = 4, nodes = meTabNodes(), nowMs = 20_100L)
            ).step,
        )
        assertEquals(
            "need_contact_profile",
            a11yEngine.stepContactVerification(
                WindowObservationInput(pkg = WECHAT_PACKAGE, activity = ".ui.LauncherUI", windowId = 72, nodeCount = 4, nodes = privateChatNodes("运营经理", "请处理"), nowMs = 20_200L)
            ).step,
        )
        val a11yWrongMgr = a11yEngine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 72,
                nodeCount = 5,
                nodes = contactProfileNodes("运营经理", "wxid_mgr_other_9"),
                nowMs = 20_300L,
            )
        )
        assertFalse(a11yWrongMgr.ok)
        assertEquals("CONTACT_WECHAT_ID_MISMATCH", a11yWrongMgr.errorCode)
        assertNull(a11yEngine.getActiveVerifiedContact(nowMs = 20_300L))

        val a11yRightMgr = a11yEngine.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = 72,
                nodeCount = 5,
                nodes = contactProfileNodes("运营经理", "wxid_mgr_real_7"),
                nowMs = 20_400L,
            )
        )
        assertTrue(a11yRightMgr.reasonZh, a11yRightMgr.ok)
        assertEquals(ContactVerificationRole.MANAGER, a11yRightMgr.session?.role)
        assertEquals("wxid_mgr_real_7", a11yRightMgr.session?.stableContactId)
    }

    @Test
    fun expiredCustomerAndClockRegressionStayBlockedAcrossA11yAndOcrUntilExplicitRestart() {
        val controller = WeChatIsolationController
        controller.engine.updateConfig(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                csSlot = "primary",
                managerSlot = "clone",
                boundAccountName = "客服主号",
                boundWechatId = "wxid_cs_primary",
                subscriptionId = "sub_target_exp_1",
                bindingVersion = 2,
            )
        )
        try {
            // 1) Timeout > 15 min clears flow and keeps both A11y foreground tap and OCR blocked.
            controller.engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = "",
                expectedStableContactId = "wxid_cust_locked_1",
                nowMs = 100_000L,
            )
            assertEquals(
                "need_private_chat",
                controller.stepForegroundContactVerification(
                    WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        activity = ".ui.LauncherUI",
                        windowId = 81,
                        nodeCount = 4,
                        nodes = meTabNodes(),
                        nowMs = 100_100L,
                    )
                )?.step,
            )

            val timedOutA11y = controller.stepForegroundContactVerification(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = ".ui.LauncherUI",
                    windowId = 81,
                    nodeCount = 4,
                    nodes = privateChatNodes("其他客户", "你好"),
                    nowMs = 100_000L + PENDING_CONTACT_VERIFICATION_FLOW_TTL_MS + 1_000L,
                )
            )
            assertFalse(timedOutA11y!!.ok)
            assertEquals("CONTACT_SESSION_EXPIRED", timedOutA11y.errorCode)
            assertFalse(controller.engine.hasPendingContactVerification())
            assertTrue(controller.engine.isPendingContactVerificationExpired())
            assertTrue(WeChatUiGuidance.verificationPrompt(timedOutA11y).contains("过期"))
            assertTrue(WeChatUiGuidance.verificationPrompt(timedOutA11y).contains("灵指"))
            val receipt = WeChatUiGuidance.verificationReceipt(timedOutA11y.step, timedOutA11y.errorCode)
            assertTrue(receipt.message.contains("已过期"))
            assertTrue(receipt.message.contains("灵指"))

            // Subsequent floating-bar A11y tap must stay blocked and NEVER silently start an unconstrained flow.
            val retryA11yAfterExpiry = controller.stepForegroundContactVerification(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = ".plugin.profile.ui.ContactInfoUI",
                    windowId = 81,
                    nodeCount = 5,
                    nodes = contactProfileNodes("其他客户", "wxid_unwanted_99"),
                    nowMs = 100_000L + PENDING_CONTACT_VERIFICATION_FLOW_TTL_MS + 2_000L,
                )
            )
            assertFalse(retryA11yAfterExpiry!!.ok)
            assertEquals("CONTACT_SESSION_EXPIRED", retryA11yAfterExpiry.errorCode)
            assertFalse(controller.engine.hasPendingContactVerification())
            assertNull(controller.engine.getActiveVerifiedContact(nowMs = 100_000L + PENDING_CONTACT_VERIFICATION_FLOW_TTL_MS + 2_000L))

            // Subsequent OCR verify_step callback must ALSO stay blocked (no silent unconstrained CUSTOMER start).
            val retryOcrAfterExpiry = controller.onOcrContactVerificationStep(
                ocrBlocks = listOf(
                    OcrLineBlock("其他客户", intArrayOf(240, 150, 620, 205)),
                    OcrLineBlock("微信号：wxid_unwanted_99", intArrayOf(240, 220, 720, 270)),
                    OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
                ),
                windowInput = WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    windowId = 81,
                    nowMs = 100_000L + PENDING_CONTACT_VERIFICATION_FLOW_TTL_MS + 3_000L,
                ),
                explicitOneTimeUserConsent = true,
            )
            assertFalse(retryOcrAfterExpiry.ok)
            assertEquals("CONTACT_SESSION_EXPIRED", retryOcrAfterExpiry.errorCode)
            assertNull(retryOcrAfterExpiry.eventPayload)
            assertFalse(controller.engine.hasPendingContactVerification())

            // 2) Explicit restart in TouchLink clears expired state and restores strict target enforcement.
            val restarted = controller.engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = "",
                expectedStableContactId = "wxid_cust_locked_1",
                nowMs = 2_000_000L,
            )
            assertEquals("need_primary_me_tab", restarted.step)
            assertFalse(controller.engine.isPendingContactVerificationExpired())
            assertTrue(controller.engine.hasPendingContactVerification())

            // 3) Backwards observation clock (nowMs < startedAtMs) ALSO expires and blocks until explicit restart.
            val clockBackwards = controller.stepForegroundContactVerification(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = ".ui.LauncherUI",
                    windowId = 81,
                    nodeCount = 4,
                    nodes = meTabNodes(),
                    nowMs = 1_999_999L,
                )
            )
            assertFalse(clockBackwards!!.ok)
            assertEquals("CONTACT_SESSION_EXPIRED", clockBackwards.errorCode)
            assertTrue(controller.engine.isPendingContactVerificationExpired())

            val retryAfterClockJump = controller.onOcrContactVerificationStep(
                ocrBlocks = listOf(
                    OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 720, 270)),
                    OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
                ),
                windowInput = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 81, nowMs = 2_000_100L),
                explicitOneTimeUserConsent = true,
            )
            assertFalse(retryAfterClockJump.ok)
            assertEquals("CONTACT_SESSION_EXPIRED", retryAfterClockJump.errorCode)

            // Explicit restart succeeds cleanly.
            controller.engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                targetDisplayName = "",
                expectedStableContactId = "wxid_cust_locked_1",
                nowMs = 2_000_200L,
            )
            assertEquals(
                "need_private_chat",
                controller.stepForegroundContactVerification(
                    WindowObservationInput(pkg = WECHAT_PACKAGE, activity = ".ui.LauncherUI", windowId = 82, nodeCount = 4, nodes = meTabNodes(), nowMs = 2_000_250L)
                )?.step,
            )
            assertEquals(
                "need_contact_profile",
                controller.stepForegroundContactVerification(
                    WindowObservationInput(pkg = WECHAT_PACKAGE, activity = ".ui.LauncherUI", windowId = 82, nodeCount = 4, nodes = privateChatNodes("指定客户", "在的"), nowMs = 2_000_300L)
                )?.step,
            )
            val verifiedOk = controller.stepForegroundContactVerification(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = ".plugin.profile.ui.ContactInfoUI",
                    windowId = 82,
                    nodeCount = 5,
                    nodes = contactProfileNodes("指定客户", "wxid_cust_locked_1"),
                    nowMs = 2_000_350L,
                )
            )
            assertTrue(verifiedOk!!.reasonZh, verifiedOk.ok)
            assertEquals("wxid_cust_locked_1", verifiedOk.session?.stableContactId)
        } finally {
            controller.engine.cancelContactVerificationFlow()
            controller.cancelOcrConsentSuspension()
        }
    }

    @Test
    fun managerExpiryAndUnstartedTriggerNeverDowngradeToCustomerAndAlignedClockSucceeds() {
        val controller = WeChatIsolationController
        controller.engine.updateConfig(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                csSlot = "primary",
                managerSlot = "clone",
                boundAccountName = "客服主号",
                boundWechatId = "wxid_cs_primary",
                subscriptionId = "sub_target_mgr_1",
                bindingVersion = 3,
            )
        )
        controller.engine.cancelContactVerificationFlow()
        try {
            // Unstarted foreground tap and OCR verify_step must block with VERIFICATION_NOT_STARTED instead of silent CUSTOMER start.
            val unstartedA11y = controller.stepForegroundContactVerification(
                WindowObservationInput(pkg = WECHAT_PACKAGE, activity = ".ui.LauncherUI", windowId = 91, nodeCount = 4, nodes = meTabNodes(), nowMs = 10_000L)
            )
            assertFalse(unstartedA11y!!.ok)
            assertEquals("VERIFICATION_NOT_STARTED", unstartedA11y.errorCode)
            assertTrue(WeChatUiGuidance.verificationPrompt(unstartedA11y).contains("灵指"))
            assertFalse(controller.engine.hasPendingContactVerification())

            val unstartedOcr = controller.onOcrContactVerificationStep(
                ocrBlocks = listOf(
                    OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 720, 270)),
                    OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
                ),
                windowInput = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 10_050L),
                explicitOneTimeUserConsent = true,
            )
            assertFalse(unstartedOcr.ok)
            assertEquals("VERIFICATION_NOT_STARTED", unstartedOcr.errorCode)
            assertFalse(controller.engine.hasPendingContactVerification())

            // Manager pairing flow expires (>15m) -> must stay blocked (never silently downgrade to CUSTOMER).
            val mgrStart = controller.engine.startContactVerificationFlow(
                role = ContactVerificationRole.MANAGER,
                targetDisplayName = "",
                pairingCode = "ZX78CV",
                nowMs = 20_000L,
            )
            assertEquals("need_primary_me_tab", mgrStart.step)
            val mgrMe = controller.stepForegroundContactVerification(
                WindowObservationInput(pkg = WECHAT_PACKAGE, activity = ".ui.LauncherUI", windowId = 91, nodeCount = 4, nodes = meTabNodes(), nowMs = 20_000L)
            )
            // Exact timestamp alignment (windowInput.nowMs == flow.startedAtMs) must NOT falsely expire!
            assertEquals("need_private_chat", mgrMe?.step)

            val mgrExpired = controller.stepForegroundContactVerification(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = ".ui.LauncherUI",
                    windowId = 91,
                    nodeCount = 4,
                    nodes = privateChatNodes("运营经理", "绑定 ZX78CV"),
                    nowMs = 20_000L + PENDING_CONTACT_VERIFICATION_FLOW_TTL_MS + 1L,
                )
            )
            assertFalse(mgrExpired!!.ok)
            assertEquals("CONTACT_SESSION_EXPIRED", mgrExpired.errorCode)
            assertTrue(controller.engine.isPendingContactVerificationExpired())

            // Retrying without pairing in OCR must still fail expired, never accept unverified contact as CUSTOMER.
            val retryAfterMgrExpiry = controller.onOcrContactVerificationStep(
                ocrBlocks = listOf(
                    OcrLineBlock("普通人", intArrayOf(240, 150, 620, 205)),
                    OcrLineBlock("微信号：wxid_random_1", intArrayOf(240, 220, 720, 270)),
                    OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
                ),
                windowInput = WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    windowId = 91,
                    nowMs = 20_000L + PENDING_CONTACT_VERIFICATION_FLOW_TTL_MS + 500L,
                ),
                explicitOneTimeUserConsent = true,
            )
            assertFalse(retryAfterMgrExpiry.ok)
            assertEquals("CONTACT_SESSION_EXPIRED", retryAfterMgrExpiry.errorCode)

            // Aligned OCR consent suspension & restore + explicit manager restart works cleanly end-to-end.
            val tAligned = 1_000_000L
            controller.engine.startContactVerificationFlow(
                role = ContactVerificationRole.MANAGER,
                targetDisplayName = "",
                pairingCode = "ZX78CV",
                nowMs = tAligned,
            )
            controller.beginOcrConsentSuspension(expectedWindowId = 91, nowMs = tAligned + 100L)
            assertTrue(
                controller.restoreOcrConsentIfMatching(
                    pkg = WECHAT_PACKAGE,
                    windowTitle = "微信",
                    windowId = 91,
                    nowMs = tAligned + 200L,
                )
            )
            val ocrMe = controller.onOcrContactVerificationStep(
                ocrBlocks = listOf(
                    OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 720, 270)),
                    OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
                ),
                windowInput = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = tAligned + 200L),
                explicitOneTimeUserConsent = true,
            )
            assertEquals("need_private_chat", ocrMe.step)

            val ocrChat = controller.onOcrContactVerificationStep(
                ocrBlocks = listOf(
                    OcrLineBlock("运营经理", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("绑定 ZX78CV", intArrayOf(150, 230, 560, 290)),
                ),
                windowInput = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = tAligned + 300L),
                explicitOneTimeUserConsent = true,
            )
            assertEquals("need_contact_profile", ocrChat.step)

            val ocrMgrOk = controller.onOcrContactVerificationStep(
                ocrBlocks = listOf(
                    OcrLineBlock("运营经理", intArrayOf(240, 150, 620, 205)),
                    OcrLineBlock("微信号：wxid_mgr_real_8", intArrayOf(240, 220, 720, 270)),
                    OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
                ),
                windowInput = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = tAligned + 400L),
                explicitOneTimeUserConsent = true,
            )
            assertTrue(ocrMgrOk.reasonZh, ocrMgrOk.ok)
            assertEquals(ContactVerificationRole.MANAGER, ocrMgrOk.session?.role)
            assertEquals("wxid_mgr_real_8", ocrMgrOk.session?.stableContactId)
        } finally {
            controller.engine.cancelContactVerificationFlow()
            controller.cancelOcrConsentSuspension()
        }
    }

    @Test
    fun ocrSuspensionAndStaleResultCannotResurrectOldCustomerOrMergeAcrossCancelSwitchExpiryOrRestart() {
        val meOcr = listOf(
            OcrLineBlock("客服主号", intArrayOf(220, 140, 560, 200)),
            OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 720, 270)),
            OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
        )
        val chatAOcr = listOf(
            OcrLineBlock("合成客户A", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("你好，请核对A", intArrayOf(150, 230, 560, 290)),
        )
        val profileAOcr = listOf(
            OcrLineBlock("合成客户A", intArrayOf(240, 150, 620, 205)),
            OcrLineBlock("微信号：wxid_synth_a_1", intArrayOf(240, 220, 720, 270)),
            OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
        )

        fun prepareSuspendedAtProfileStep(): Triple<WeChatGuardEngine, String, Long> {
            val engine = newGuardEngine()
            engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                expectedStableContactId = "wxid_synth_a_1",
                nowMs = 10_000L,
            )
            assertEquals(
                "need_private_chat",
                engine.stepContactVerificationFromOcr(
                    meOcr,
                    WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 43, nowMs = 10_010L),
                    explicitOneTimeUserConsent = true,
                ).step,
            )
            assertEquals(
                "need_contact_profile",
                engine.stepContactVerificationFromOcr(
                    chatAOcr,
                    WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 43, nowMs = 10_020L),
                    explicitOneTimeUserConsent = true,
                ).step,
            )
            val flowIdA = engine.currentPendingVerificationFlowId()
            val epochA = engine.currentContactVerificationEpoch()
            engine.beginOcrConsentSuspension(expectedWindowId = 43, nowMs = 10_050L)
            engine.onForegroundOrWindowChanged(
                pkg = "com.android.systemui",
                activity = ".MediaProjectionPermissionActivity",
                windowId = 900,
                nowMs = 10_055L,
            )
            return Triple(engine, flowIdA, epochA)
        }

        // Case 1: cancelContactVerificationFlow() during suspension -> restoreOcrConsentIfMatching MUST return false and A cannot verify.
        run {
            val (engine, flowIdA, epochA) = prepareSuspendedAtProfileStep()
            engine.cancelContactVerificationFlow()
            assertFalse(engine.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 43, nowMs = 10_060L))
            val resDirect = engine.stepContactVerificationFromOcr(
                profileAOcr,
                WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 43, nowMs = 10_070L),
                explicitOneTimeUserConsent = true,
            )
            assertFalse(resDirect.ok)
            assertEquals("VERIFICATION_NOT_STARTED", resDirect.errorCode)
            assertNull(resDirect.eventPayload)
            assertNull(engine.getActiveVerifiedContact(10_070L))

            val resWithToken = engine.stepContactVerificationFromOcr(
                profileAOcr,
                WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 43, nowMs = 10_075L),
                explicitOneTimeUserConsent = true,
                expectedFlowId = flowIdA,
                expectedVerificationEpoch = epochA,
            )
            assertFalse(resWithToken.ok)
            assertEquals("VERIFICATION_NOT_STARTED", resWithToken.errorCode)
            assertNull(engine.getActiveVerifiedContact(10_075L))
        }

        // Case 2: startContactVerificationFlow(... B) during suspension -> restore MUST return false; B cannot accept A's old profile.
        run {
            val (engine, flowIdA, epochA) = prepareSuspendedAtProfileStep()
            engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                expectedStableContactId = "wxid_synth_b_2",
                nowMs = 10_058L,
            )
            assertFalse(engine.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 43, nowMs = 10_060L))

            val directOldA = engine.stepContactVerificationFromOcr(
                profileAOcr,
                WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 43, nowMs = 10_070L),
                explicitOneTimeUserConsent = true,
            )
            assertFalse(directOldA.ok)
            assertNull(directOldA.eventPayload)
            assertNull(engine.getActiveVerifiedContact(10_070L))

            // Even after B reaches need_contact_profile (same display title), stale OCR token from A MUST be rejected without merging into B.
            assertEquals(
                "need_private_chat",
                engine.stepContactVerificationFromOcr(
                    meOcr,
                    WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 43, nowMs = 10_080L),
                    explicitOneTimeUserConsent = true,
                ).step,
            )
            assertEquals(
                "need_contact_profile",
                engine.stepContactVerificationFromOcr(
                    chatAOcr,
                    WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 43, nowMs = 10_090L),
                    explicitOneTimeUserConsent = true,
                ).step,
            )
            val staleFromA = engine.stepContactVerificationFromOcr(
                profileAOcr,
                WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 43, nowMs = 10_100L),
                explicitOneTimeUserConsent = true,
                expectedFlowId = flowIdA,
                expectedVerificationEpoch = epochA,
            )
            assertFalse(staleFromA.ok)
            assertEquals("CONTACT_VERIFICATION_SUPERSEDED", staleFromA.errorCode)
            assertNull(staleFromA.eventPayload)
            assertTrue(WeChatUiGuidance.verificationPrompt(staleFromA).contains("变更"))
            assertTrue(engine.hasPendingContactVerification())

            // New target B completes cleanly with its own flowId/epoch and profile B.
            val profileBOcr = listOf(
                OcrLineBlock("合成客户A", intArrayOf(240, 150, 620, 205)),
                OcrLineBlock("微信号：wxid_synth_b_2", intArrayOf(240, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            )
            val flowIdB = engine.currentPendingVerificationFlowId()
            val epochB = engine.currentContactVerificationEpoch()
            val verifyB = engine.stepContactVerificationFromOcr(
                profileBOcr,
                WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 43, nowMs = 10_110L),
                explicitOneTimeUserConsent = true,
                expectedFlowId = flowIdB,
                expectedVerificationEpoch = epochB,
            )
            assertTrue(verifyB.reasonZh, verifyB.ok)
            assertEquals("wxid_synth_b_2", verifyB.session?.stableContactId)
        }

        // Case 3: Switch from Customer A to Manager during suspension OR explicit restart of A -> never resurrect A or merge stale OCR.
        run {
            val (engine, flowIdA, epochA) = prepareSuspendedAtProfileStep()
            engine.startContactVerificationFlow(
                role = ContactVerificationRole.MANAGER,
                pairingCode = "M8877",
                nowMs = 10_058L,
            )
            assertFalse(engine.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 43, nowMs = 10_060L))
            val directOldA = engine.stepContactVerificationFromOcr(
                profileAOcr,
                WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 43, nowMs = 10_070L),
                explicitOneTimeUserConsent = true,
            )
            assertFalse(directOldA.ok)
            assertNull(directOldA.eventPayload)

            // Explicit restart for Customer A also supersedes old token and prevents stale callback merge.
            engine.startContactVerificationFlow(
                role = ContactVerificationRole.CUSTOMER,
                expectedStableContactId = "wxid_synth_a_1",
                nowMs = 10_100L,
            )
            val staleRestartA = engine.stepContactVerificationFromOcr(
                profileAOcr,
                WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 43, nowMs = 10_110L),
                explicitOneTimeUserConsent = true,
                expectedFlowId = flowIdA,
                expectedVerificationEpoch = epochA,
            )
            assertFalse(staleRestartA.ok)
            assertEquals("CONTACT_VERIFICATION_SUPERSEDED", staleRestartA.errorCode)
        }

        // Case 4: Normal same-session cross-system-dialog consent recovery still works across all 3 steps.
        run {
            val (engine, flowIdA, epochA) = prepareSuspendedAtProfileStep()
            assertTrue(engine.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 43, nowMs = 10_060L))
            val resA = engine.stepContactVerificationFromOcr(
                profileAOcr,
                WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 43, nowMs = 10_070L),
                explicitOneTimeUserConsent = true,
                expectedFlowId = flowIdA,
                expectedVerificationEpoch = epochA,
            )
            assertTrue(resA.reasonZh, resA.ok)
            assertEquals("wxid_synth_a_1", resA.session?.stableContactId)
        }
    }
}
