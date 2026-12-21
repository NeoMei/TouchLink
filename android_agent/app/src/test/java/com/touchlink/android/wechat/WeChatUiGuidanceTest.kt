package com.touchlink.android.wechat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatUiGuidanceTest {

    @Test
    fun managedCardAndPanelFollowProgressiveSequenceSeparateLocalVsServerAndHideSubscriptionId() {
        val secretSubId = "sub_internal_secret_98765"
        val profile = WeChatManagedProfileState(
            active = true,
            syncStatus = ManagedProfileSyncStatus.SYNCED_PENDING_VERIFY,
            deviceId = "dev_1",
            subscriptionId = secretSubId,
            bindingVersion = 4,
            cloneSlot = "primary",
            wechatId = "wxid_cs_1",
            wechatAccountName = "测试主客服",
        )

        val meta = WeChatUiGuidance.managedCardMeta(profile)
        assertFalse(meta.contains(secretSubId))
        assertTrue(meta.contains("主微信"))
        assertTrue(meta.contains("v4"))
        assertTrue(meta.contains("测试主客服"))

        val titleStep1 = WeChatUiGuidance.managedCardTitle(
            wechatPrimaryVerified = false,
            wechatContactVerified = false,
            wechatContactServerConfirmed = false,
        )
        assertTrue(titleStep1.contains("待本机核验"))
        val nextStep1 = WeChatUiGuidance.managedCardNextStep(
            a11yConnected = true,
            canOverlay = true,
            wechatPrimaryVerified = false,
            wechatContactVerified = false,
            wechatContactServerConfirmed = false,
            wsConnected = true,
        )
        assertTrue(nextStep1.contains("我") && nextStep1.contains("核验"))
        assertTrue(nextStep1.contains("单次识字"))

        val titleStep2 = WeChatUiGuidance.managedCardTitle(
            wechatPrimaryVerified = true,
            wechatContactVerified = false,
            wechatContactServerConfirmed = false,
        )
        assertTrue(titleStep2.contains("本机主微信已核实"))
        val nextStep2 = WeChatUiGuidance.managedCardNextStep(
            a11yConnected = true,
            canOverlay = true,
            wechatPrimaryVerified = true,
            wechatContactVerified = false,
            wechatContactServerConfirmed = false,
            wsConnected = true,
        )
        val chatIdx = nextStep2.indexOf("单人私聊")
        val profileIdx = nextStep2.indexOf("个人资料")
        assertTrue(chatIdx >= 0 && profileIdx > chatIdx)

        val panelBody2 = WeChatUiGuidance.managedPanelBannerBody(
            wechatPrimaryVerified = true,
            wechatContactVerified = false,
            wechatContactServerConfirmed = false,
            wsConnected = true,
        )
        assertTrue(panelBody2.indexOf("单人私聊") in 0 until panelBody2.indexOf("个人资料"))

        val titleLocalOnly = WeChatUiGuidance.managedCardTitle(
            wechatPrimaryVerified = true,
            wechatContactVerified = true,
            wechatContactServerConfirmed = false,
        )
        assertTrue(titleLocalOnly.contains("本机已核实") && titleLocalOnly.contains("等待服务端确认"))
        val statusLocalOnly = WeChatUiGuidance.contactStatusSummary(
            wechatContactVerified = true,
            wechatContactServerConfirmed = false,
            contactVerifyStatus = "已提取资料微信号",
            wsConnected = false,
        )
        assertTrue(statusLocalOnly.contains("本机已核实") && statusLocalOnly.contains("等待服务端确认"))

        val titleConfirmed = WeChatUiGuidance.managedCardTitle(
            wechatPrimaryVerified = true,
            wechatContactVerified = true,
            wechatContactServerConfirmed = true,
        )
        assertTrue(titleConfirmed.contains("本机已核实") && titleConfirmed.contains("服务端已确认"))

        val nextStepConfirmed = WeChatUiGuidance.managedCardNextStep(
            a11yConnected = true,
            canOverlay = true,
            wechatPrimaryVerified = true,
            wechatContactVerified = true,
            wechatContactServerConfirmed = true,
            wsConnected = true,
        )
        assertTrue(nextStepConfirmed.contains("未读"))
        assertTrue(nextStepConfirmed.contains("会话列表"))
        assertTrue(nextStepConfirmed.contains("回原私聊"))

        val primaryLine = WeChatUiGuidance.primaryStepStatusLine(
            wechatPrimaryVerified = true,
            managedActive = true,
            notifListenerConnected = true,
        )
        assertTrue(primaryLine.contains("本机已核实主微信"))
        assertTrue(primaryLine.contains("不作正文"))
        assertFalse(primaryLine.contains(secretSubId))
    }
}
