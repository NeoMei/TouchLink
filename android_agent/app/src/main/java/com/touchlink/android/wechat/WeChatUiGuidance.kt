package com.touchlink.android.wechat

internal object WeChatUiGuidance {

    fun managedCardTitle(
        wechatPrimaryVerified: Boolean,
        wechatContactVerified: Boolean,
        wechatContactServerConfirmed: Boolean,
    ): String = when {
        !wechatPrimaryVerified -> "受管主微信配置 · 已同步待本机核验"
        !wechatContactVerified -> "受管主微信配置 · 本机主微信已核实（待核验私聊/联系人）"
        !wechatContactServerConfirmed -> "受管主微信配置 · 本机已核实联系人（等待服务端确认）"
        else -> "受管主微信配置 · 本机已核实且服务端已确认"
    }

    fun managedCardMeta(profile: WeChatManagedProfileState): String = buildString {
        val slot = profile.cloneSlot.ifBlank { "primary" }
        append("受管主微信通道 · v${profile.bindingVersion} · 仅主微信 ($slot)")
        if (profile.wechatAccountName.isNotBlank()) {
            append(" · ${profile.wechatAccountName}")
        }
    }

    fun managedCardNextStep(
        a11yConnected: Boolean,
        canOverlay: Boolean,
        wechatPrimaryVerified: Boolean,
        wechatContactVerified: Boolean,
        wechatContactServerConfirmed: Boolean,
        wsConnected: Boolean,
    ): String = when {
        !a11yConnected -> "下一步：请先开启「无障碍服务」，再打开主微信「我」页点「核验」"
        !canOverlay -> "下一步：请先授予「悬浮窗」权限，再打开主微信「我」页点「核验」"
        !wechatPrimaryVerified -> "下一步：在主微信「我」页点「核验」（受管配置在本机核实前不可采集；读不到界面时须本人每次选主微信做单次识字）"
        !wechatContactVerified -> "下一步：进指定单人私聊先点「核验」→ 对方个人资料再点「核验」→ 等服务端确认（单次识字须本人每次选主微信）"
        !wechatContactServerConfirmed -> if (!wsConnected) {
            "下一步：本机已核实联系人，请检查「接入 Server 托管」连接并等待服务端确认"
        } else {
            "下一步：本机已核实联系人，请等待服务端确认；确认后有未读待核时回主微信会话列表核对未读 → 回原私聊补收或接待"
        }
        else -> {
            val connHint = if (wsConnected) "工作台连接正常" else "请检查「接入 Server 托管」连接"
            "下一步：$connHint；有未读待核时回主微信会话列表核对未读 → 回原私聊点「补收」或「接待」（单次识字须本人每次选主微信）"
        }
    }

    fun managedPanelAssignmentSummary(
        profile: WeChatManagedProfileState,
        wechatPrimaryVerified: Boolean,
        manualName: String,
        manualId: String,
    ): String = when {
        profile.active -> {
            val namePart = profile.wechatAccountName.ifBlank { "主微信" }
            val verifyPart = if (wechatPrimaryVerified) "本机已核实" else "已同步待本机核实"
            "受管指派：$namePart · $verifyPart（v${profile.bindingVersion} · 仅主微信）"
        }
        manualName.isNotBlank() || manualId.isNotBlank() ->
            "当前配置：${manualName.ifBlank { manualId }} · 仅主微信接待（分身禁止读取）"
        else ->
            "请先填写主微信客服昵称与微信号（仅昵称不可用于核验）"
    }

    fun managedPanelBannerTitle(
        bindingVersion: Int,
        wechatPrimaryVerified: Boolean,
        wechatContactVerified: Boolean,
        wechatContactServerConfirmed: Boolean,
    ): String = when {
        !wechatPrimaryVerified -> "受管状态：已同步配置待本机核实 v$bindingVersion（未核实前不直接视作已核实）"
        !wechatContactVerified -> "受管状态：本机已核实主微信 v$bindingVersion（待核验私聊与联系人资料页）"
        !wechatContactServerConfirmed -> "受管状态：本机已核实主微信与联系人 v$bindingVersion（等待服务端确认）"
        else -> "受管状态：本机已核实且服务端已确认 v$bindingVersion"
    }

    fun managedPanelBannerBody(
        wechatPrimaryVerified: Boolean,
        wechatContactVerified: Boolean,
        wechatContactServerConfirmed: Boolean,
        wsConnected: Boolean,
    ): String = when {
        !wechatPrimaryVerified ->
            "顺序：主微信「我」页点「核验」 → 指定单人私聊点「核验」 → 对方个人资料再点「核验」；单次识别须本人每次选择主微信（手动配置保持独立）。"
        !wechatContactVerified ->
            "下一步：请先进入指定单人私聊点「核验」，再去对方个人资料页点「核验」并等服务端确认（单次识字须本人每次选主微信）。"
        !wechatContactServerConfirmed -> if (wsConnected) {
            "下一步：请等待服务端确认；确认后到工作台检查连接，有未读待核时回主微信会话列表核对未读 → 回原私聊补收或接待。"
        } else {
            "下一步：请先检查「接入 Server 托管」连接状态并等待服务端确认，有未读待核时回主微信会话列表核对未读 → 回原私聊补收或接待。"
        }
        else ->
            "工作台检查连接${if (wsConnected) "（已连接）" else "（请确认已接入 Server 托管）"}；有未读待核时请回主微信会话列表核对未读 → 回原私聊补收或接待。"
    }

    fun primaryStepStatusLine(
        wechatPrimaryVerified: Boolean,
        managedActive: Boolean,
        notifListenerConnected: Boolean,
    ): String = buildString {
        append("步骤 1 · 主微信核验：")
        append(
            when {
                wechatPrimaryVerified -> "本机已核实主微信（下一步：进指定单人私聊点「核验」）"
                managedActive -> "已同步待本机核实（请先打开主微信「我」页点「核验」）"
                else -> "未核验（请先打开主微信「我」页点「核验」）"
            }
        )
        append(" | 通知过滤：")
        append(if (notifListenerConnected) "已开启（仅作新消息线索，不作正文）" else "未开启")
    }

    fun contactStepHeading(): String =
        "步骤 2 · 指定单人私聊点「核验」 → 对方个人资料再点「核验」（单次识字须本人每次选主微信）"

    fun contactVerifyBannerPrompt(): String =
        "已开启核验悬浮条：1.主微信「我」页点「核验」 2.进指定单人私聊先点「核验」 3.进对方个人资料再点「核验」 4.等服务端确认后检查工作台连接，有未读待核时回主微信会话列表核对未读 → 回原私聊补收或接待（读不到节点时由本人每次选主微信做单次识字）"

    fun managedGoVerifyBannerPrompt(): String =
        "已启动核验悬浮条：1.主微信「我」页点「核验」 → 2.进指定单人私聊先点「核验」 → 3.进对方个人资料再点「核验」 → 4.等服务端确认（单次识字须本人每次选择主微信）"

    fun contactStatusSummary(
        wechatContactVerified: Boolean,
        wechatContactServerConfirmed: Boolean,
        contactVerifyStatus: String,
        wsConnected: Boolean,
    ): String = when {
        wechatContactVerified && wechatContactServerConfirmed -> buildString {
            append("联系人状态：本机已核实 · 服务端已确认\n")
            append(contactVerifyStatus)
            append("\n下一步：工作台检查连接")
            append(if (wsConnected) "（已连接）" else "（请检查「接入 Server 托管」）")
            append("，有未读待核时回主微信会话列表核对未读 → 回原私聊点「补收」或「接待」")
        }
        wechatContactVerified ->
            "联系人状态：本机已核实 · 等待服务端确认\n$contactVerifyStatus\n请保持「接入 Server 托管」在线并等待服务端确认"
        else ->
            "联系人状态：未核验（$contactVerifyStatus）\n请按顺序：主微信「我」页点「核验」 → 指定单人私聊点「核验」 → 对方个人资料再点「核验」"
    }

    fun backfillOverlayLaunchedPrompt(hasTargetCustomer: Boolean): String = if (!hasTargetCustomer) {
        "已开启悬浮条，请先填写指定私聊客户备注或昵称，完成私聊与资料页核验后再补收"
    } else {
        "已开启悬浮条：有未读待核时先回主微信会话列表核对未读，再回原单聊点「补收」或「接待」（单次识字须本人每次选主微信）"
    }
}
