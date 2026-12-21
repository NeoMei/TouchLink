package com.touchlink.android.wechat

internal object WeChatUiGuidance {

    // The floating control has only one short subtitle. Describe the next
    // action without interpolating names, account identifiers or chat text.
    fun verificationPrompt(result: ContactVerificationResult): String = when (result.errorCode) {
        "OCR_TEXT_EMPTY" -> "未读到文字，请重试"
        "OCR_LOW_CONFIDENCE" -> "识字不清，请重试"
        "OCR_ME_TAB_NOT_FOUND" -> "未读到我页账号"
        "NOT_ME_TAB_SCREEN" -> "请打开主微信我页"
        "WINDOW_CONTEXT_CHANGED" -> "核验中断，回我页重验"
        "IN_APP_ACCOUNT_SWITCHED", "WECHAT_ACCOUNT_CHANGED" -> "请切回绑定的主号"
        "CHAT_TITLE_MISMATCH" -> "请打开指定私聊"
        "NOT_CONTACT_PROFILE_PAGE" -> "请打开对方资料"
        "CONTACT_WECHAT_ID_MISMATCH" -> "资料页微信号与目标不一致"
        "CONTACT_WECHAT_ID_INVALID" -> "目标微信号格式无效"
        "CONTACT_IS_SELF_ACCOUNT" -> "不可核验客服自身微信号"
        "WECHAT_ID_UNCONFIGURED" -> "请先绑定主微信"
        "" -> when (result.step) {
            "need_private_chat" -> "已核主号，去私聊核验"
            "need_contact_profile" -> "点对方头像再核验"
            else -> WeChatPrivacySanitizer.redactStrictWeChatMessage(result.reasonZh)
        }
        else -> "${result.errorCode}: ${WeChatPrivacySanitizer.redactStrictWeChatMessage(result.reasonZh)}"
    }

    fun managedCardTitle(
        wechatPrimaryVerified: Boolean,
        wechatContactVerified: Boolean,
        wechatContactServerConfirmed: Boolean,
    ): String = when {
        !wechatPrimaryVerified -> "未核验 · 待核主微信"
        !wechatContactVerified -> "已核主号 · 待核私聊"
        !wechatContactServerConfirmed -> "已核联系人 · 待服务端确认"
        else -> "服务端已确认 · 可开始"
    }

    fun managedCardAccountLine(profile: WeChatManagedProfileState): String {
        val account = profile.wechatAccountName.trim().ifBlank { "主微信客服" }
        return "客服号：$account"
    }

    fun managedCardActionLabel(
        a11yConnected: Boolean,
        canOverlay: Boolean,
        wechatPrimaryVerified: Boolean,
    ): String = when {
        !a11yConnected -> "开启无障碍"
        !canOverlay -> "开启悬浮窗"
        !wechatPrimaryVerified -> "去核验"
        else -> "进入客服区"
    }

    fun managedConsentHint(): String =
        "每次仅选当前主微信预览。若画面黑屏，请检查系统的屏幕共享保护"

    fun managedCardNextStep(
        a11yConnected: Boolean,
        canOverlay: Boolean,
        wechatPrimaryVerified: Boolean,
        wechatContactVerified: Boolean,
        wechatContactServerConfirmed: Boolean,
        wsConnected: Boolean,
    ): String = when {
        !a11yConnected -> "下一步：先开无障碍，再到主微信「我」页点核验"
        !canOverlay -> "下一步：先开悬浮窗，再到主微信「我」页点核验"
        !wechatPrimaryVerified -> "下一步：进主微信「我」页点核验，再到指定单聊与资料页点核验"
        !wechatContactVerified -> "下一步：在指定单聊点核验，再到资料页点核验后等服务端确认"
        !wechatContactServerConfirmed -> if (!wsConnected) {
            "下一步：请点「接入 Server 托管」恢复连接，再等待服务端确认"
        } else {
            "下一步：等待服务端确认，并到工作台检查连接状态"
        }
        else -> if (!wsConnected) {
            "下一步：先点「接入 Server 托管」恢复连接，再去工作台检查；有未读回主微信会话列表核对，后回私聊补收或接待"
        } else {
            "下一步：到工作台检查连接；有未读回主微信会话列表核对，再回私聊补收或接待"
        }
    }

    fun managedPanelAssignmentSummary(
        profile: WeChatManagedProfileState,
        wechatPrimaryVerified: Boolean,
        manualName: String,
        manualId: String,
    ): String = when {
        profile.active -> {
            val namePart = profile.wechatAccountName.trim().ifBlank { "主微信客服" }
            val verifyPart = if (wechatPrimaryVerified) "已核主微信" else "待核主微信"
            "客服号：$namePart · $verifyPart"
        }
        manualName.isNotBlank() || manualId.isNotBlank() ->
            "当前客服号：${manualName.ifBlank { manualId }}（仅主微信）"
        else ->
            "请先填写主微信客服昵称与微信号（仅昵称不可核验）"
    }

    fun managedPanelBannerTitle(
        wechatPrimaryVerified: Boolean,
        wechatContactVerified: Boolean,
        wechatContactServerConfirmed: Boolean,
    ): String = managedCardTitle(
        wechatPrimaryVerified = wechatPrimaryVerified,
        wechatContactVerified = wechatContactVerified,
        wechatContactServerConfirmed = wechatContactServerConfirmed,
    )

    fun managedPanelBannerBody(
        wechatPrimaryVerified: Boolean,
        wechatContactVerified: Boolean,
        wechatContactServerConfirmed: Boolean,
        wsConnected: Boolean,
    ): String = managedCardNextStep(
        a11yConnected = true,
        canOverlay = true,
        wechatPrimaryVerified = wechatPrimaryVerified,
        wechatContactVerified = wechatContactVerified,
        wechatContactServerConfirmed = wechatContactServerConfirmed,
        wsConnected = wsConnected,
    )

    fun primaryStepStatusLine(
        wechatPrimaryVerified: Boolean,
        managedActive: Boolean,
        notifListenerConnected: Boolean,
    ): String = buildString {
        append("步骤 1 · 主微信：")
        append(
            when {
                wechatPrimaryVerified -> "本机已核主号（待进指定单聊点核验）"
                managedActive -> "待在主微信「我」页点核验"
                else -> "待在主微信「我」页点核验"
            }
        )
        append(" | 通知监听：")
        append(if (notifListenerConnected) "仅作提醒，不作正文" else "未开启")
    }

    fun contactStepHeading(): String =
        "步骤 2 · 指定单聊点核验 → 资料页点核验 → 等服务端确认"

    fun contactVerifyBannerPrompt(): String =
        "已开启核验悬浮条：1.主微信「我」页点核验 → 2.指定单聊点核验 → 3.资料页点核验 → 4.等服务端确认后到工作台检查连接；有未读回主微信会话列表核对，后回私聊补收或接待"

    fun managedGoVerifyBannerPrompt(): String =
        "已开启核验悬浮条：请先在主微信「我」页点核验，再在指定单聊和资料页点核验"

    fun contactStatusSummary(
        wechatContactVerified: Boolean,
        wechatContactServerConfirmed: Boolean,
        contactVerifyStatus: String,
        wsConnected: Boolean,
    ): String = when {
        wechatContactVerified && wechatContactServerConfirmed -> buildString {
            append("联系人：本机已核 · 服务端已确认（")
            append(contactVerifyStatus)
            append("）\n")
            if (!wsConnected) {
                append("请点「接入 Server 托管」恢复连接，再到工作台检查；")
            } else {
                append("请到工作台检查连接；")
            }
            append("有未读回主微信会话列表核对，后回私聊补收或接待")
        }
        wechatContactVerified -> {
            val connTip = if (!wsConnected) "请点「接入 Server 托管」恢复连接，等待服务端确认" else "请到工作台检查连接，等待服务端确认"
            "联系人：本机已核 · 待服务端确认（$contactVerifyStatus）\n$connTip"
        }
        else ->
            "联系人：$contactVerifyStatus\n顺序：主微信「我」页点核验 → 指定单聊点核验 → 资料页点核验"
    }

    fun backfillOverlayLaunchedPrompt(hasTargetCustomer: Boolean): String = if (!hasTargetCustomer) {
        "已开启悬浮条：请先填写指定私聊客户备注或昵称，完成私聊与资料页核验"
    } else {
        "已开启悬浮条：有未读回主微信会话列表核对，后回私聊点补收或接待"
    }
}
