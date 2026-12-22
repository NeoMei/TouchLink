package com.touchlink.android.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatUiGuidanceTest {

    @Test
    fun managedCardAndPanelStayPureChineseConciseHideTechnicalFieldsAndNeverClaimWorkbenchHealthy() {
        val secretSubId = "sub_internal_secret_98765"
        val secretWxid = "wxid_cs_secret_99"
        val profile = WeChatManagedProfileState(
            active = true,
            syncStatus = ManagedProfileSyncStatus.SYNCED_PENDING_VERIFY,
            deviceId = "dev_1",
            subscriptionId = secretSubId,
            bindingVersion = 2,
            cloneSlot = "primary",
            wechatId = secretWxid,
            wechatAccountName = "测试主客服号很长的昵称",
        )

        val accountLine = WeChatUiGuidance.managedCardAccountLine(profile)
        val panelSummary = WeChatUiGuidance.managedPanelAssignmentSummary(profile, true, "", "")
        for (txt in listOf(accountLine, panelSummary)) {
            assertFalse("must not contain primary: $txt", txt.contains("primary", ignoreCase = true))
            assertFalse("must not contain v2: $txt", txt.contains("v2", ignoreCase = true))
            assertFalse("must not contain subId: $txt", txt.contains(secretSubId))
            assertFalse("must not contain wxid: $txt", txt.contains(secretWxid))
            assertTrue(txt.contains("测试主客服号很长的昵称"))
        }

        val t1 = WeChatUiGuidance.managedCardTitle(false, false, false)
        val t2 = WeChatUiGuidance.managedCardTitle(true, false, false)
        val t3 = WeChatUiGuidance.managedCardTitle(true, true, false)
        val t4 = WeChatUiGuidance.managedCardTitle(true, true, true)
        assertEquals(4, setOf(t1, t2, t3, t4).size)
        assertTrue(t1.contains("未核验"))
        assertTrue(t2.contains("待核私聊"))
        assertTrue(t3.contains("待服务端确认"))
        assertTrue(t4.contains("服务端已确认"))

        assertEquals("去核验", WeChatUiGuidance.managedCardActionLabel(true, true, false))
        assertEquals("进入客服区", WeChatUiGuidance.managedCardActionLabel(true, true, true))

        val n1 = WeChatUiGuidance.managedCardNextStep(true, true, false, false, false, true)
        assertTrue(n1.contains("我") && n1.contains("核验"))
        assertFalse(n1.contains("primary") || n1.contains("v2"))

        val n2 = WeChatUiGuidance.managedCardNextStep(true, true, true, false, false, true)
        assertTrue(n2.indexOf("单聊") in 0 until n2.indexOf("资料页"))
        assertTrue(n2.contains("服务端确认"))

        val n3Disconnected = WeChatUiGuidance.managedCardNextStep(true, true, true, true, false, false)
        assertTrue(n3Disconnected.contains("接入 Server 托管"))
        assertTrue(n3Disconnected.contains("服务端确认"))

        val n4Connected = WeChatUiGuidance.managedCardNextStep(true, true, true, true, true, true)
        assertFalse("must not claim workbench connection is healthy", n4Connected.contains("工作台连接正常"))
        assertFalse("must not claim workbench connected", n4Connected.contains("已连接"))
        assertTrue(n4Connected.contains("工作台检查连接"))
        assertTrue(n4Connected.contains("未读"))
        assertTrue(n4Connected.contains("会话列表"))
        assertTrue(n4Connected.contains("补收") && n4Connected.contains("接待"))

        val n4Disconnected = WeChatUiGuidance.managedCardNextStep(true, true, true, true, true, false)
        assertTrue(n4Disconnected.contains("接入 Server 托管"))
        assertTrue(n4Disconnected.contains("工作台检查"))

        val consentHint = WeChatUiGuidance.managedConsentHint()
        assertTrue(consentHint.contains("主微信"))

        val statusConnected = WeChatUiGuidance.contactStatusSummary(true, true, "已确认", true)
        assertFalse(statusConnected.contains("已连接"))
        assertTrue(statusConnected.contains("工作台检查连接"))
        assertTrue(statusConnected.contains("未读"))

        val statusDisconnected = WeChatUiGuidance.contactStatusSummary(true, true, "已确认", false)
        assertTrue(statusDisconnected.contains("接入 Server 托管"))

        val secretCustomer = "客户张三"
        assertEquals(
            null,
            WeChatUiGuidance.unreadReconcileDiagnosticSummary(
                a11yConnected = true,
                diag = UnreadReconcileDiagState(kind = UnreadReconcileDiagKind.NONE),
            ),
        )
        val disabledUi = WeChatUiGuidance.unreadReconcileDiagnosticSummary(
            a11yConnected = false,
            diag = UnreadReconcileDiagState(kind = UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT),
        )!!
        assertEquals(UnreadReconcileDiagKind.A11Y_DISABLED, disabledUi.kind)
        assertTrue(disabledUi.title.contains("未启用"))
        assertFalse(disabledUi.guidance.contains("无需重开"))

        val switchedUi = WeChatUiGuidance.unreadReconcileDiagnosticSummary(
            a11yConnected = true,
            diag = UnreadReconcileDiagState(kind = UnreadReconcileDiagKind.WINDOW_OR_ACCOUNT_SWITCHED),
        )!!
        assertEquals(UnreadReconcileDiagKind.WINDOW_OR_ACCOUNT_SWITCHED, switchedUi.kind)
        assertTrue(switchedUi.title.contains("窗口切换"))
        assertTrue(switchedUi.guidance.contains("接待/识字"))
        assertTrue(switchedUi.guidance.contains("自动发送保持暂停"))
        assertTrue(switchedUi.guidance.contains("无需重开无障碍"))

        val zeroChildUi = WeChatUiGuidance.unreadReconcileDiagnosticSummary(
            a11yConnected = true,
            diag = UnreadReconcileDiagState(kind = UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT),
        )!!
        assertEquals(UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT, zeroChildUi.kind)
        assertTrue(zeroChildUi.title.contains("主微信未提供列表内容"))
        assertTrue(zeroChildUi.guidance.contains("手机未提供可读的会话列表"))
        assertTrue(zeroChildUi.guidance.contains("无需重开无障碍"))
        assertTrue(zeroChildUi.guidance.contains("已核验客户私聊"))
        assertTrue(zeroChildUi.guidance.contains("接待/识字"))
        assertTrue(zeroChildUi.guidance.contains("自动发送保持暂停"))
        assertFalse(zeroChildUi.guidance.contains("子节点"))
        assertFalse(zeroChildUi.guidance.contains("主号已确认"))
        for (txt in listOf(disabledUi.title, disabledUi.guidance, switchedUi.title, switchedUi.guidance, zeroChildUi.title, zeroChildUi.guidance)) {
            assertFalse(txt.contains(secretSubId))
            assertFalse(txt.contains(secretWxid))
            assertFalse(txt.contains(secretCustomer))
            assertFalse(txt.contains("ZERO_CHILD_ROOT"))
        }
    }
}
