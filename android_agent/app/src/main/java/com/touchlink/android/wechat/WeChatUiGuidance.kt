package com.touchlink.android.wechat

internal data class VerificationReceipt(val title: String, val hint: String) {
    val message: String get() = "$title · $hint"
}

internal object WeChatUiGuidance {
    // Only fixed labels may reach a toast, notification, or the last-attempt card.
    fun verificationReceipt(step: String, code: String): VerificationReceipt {
        if (code.isBlank()) {
            when (step) {
                "need_private_chat" -> return VerificationReceipt("主号核验通过", "去目标单聊点核验")
                "need_chat_info" -> return VerificationReceipt("私聊已锚定", "点聊天信息再核验")
                "need_contact_profile" -> return VerificationReceipt("单聊核验通过", "点对方头像再核验")
                "need_return_chat_info" -> return VerificationReceipt("资料页一致", "返回聊天信息点核验")
                "need_return_private_chat" -> return VerificationReceipt("回聊确认中", "回原私聊点核验")
                "verified" -> return VerificationReceipt("已核联系人", "等待服务端确认")
                "confirmed" -> return VerificationReceipt("服务端已确认", "回单聊点接待")
            }
        }
        val hint = when (code) {
            "SERVER_UNCONFIRMED" -> return VerificationReceipt("服务端未确认", "请检查连接和绑定")
            "NOT_ME_TAB_SCREEN" -> "未识别出我页"
            "OCR_BLANK_FRAME" -> "黑屏，请查共享保护"
            "OCR_CONSENT_CANCELLED", "CONTINUITY_CANCELLED" -> return VerificationReceipt("核验已取消", "可重新点核验")
            "OCR_CONSENT_INSTANCE_BUSY" -> return VerificationReceipt("授权窗口忙", "请重新点核验")
            "SCOPE_APP_SELECTOR_MISSING", "SINGLE_APP_SCOPE_UNCONFIRMED" -> "请仅选主微信单应用"
            "SCOPE_API_LEVEL_UNSUPPORTED" -> "系统版本不支持单应用授权"
            "SCOPED_GRANT_INVALID", "SCOPED_PROMPT_MISSING_OR_REBUILT", "SCOPED_PROMPT_SUPERSEDED", "SCOPED_PROMPT_ORDER_INVALID" -> "授权已失效，请重试"
            "MULTI_WINDOW_OR_RESIZE_FORBIDDEN", "UNEXPECTED_CONTENT_RESIZE" -> "禁止分屏或多窗调整"
            "SHARED_TASK_NOT_VISIBLE", "PROJECTION_STOPPED_OR_CHANGED", "PROJECTION_REVOKED", "TARGET_CONTENT_LOST" -> "共享窗口已变化或中断"
            "CLOCK_REGRESSION" -> "系统时间异常，请重试"
            "WINDOW_ID_CONTRADICTION", "WINDOW_NOT_ADVANCED_TO_CHAT_INFO", "WINDOW_NOT_ADVANCED_TO_PROFILE",
            "RETURN_CHAT_INFO_WINDOW_MISMATCH", "RETURN_CHAT_WINDOW_MISMATCH" -> "页面或窗口顺序异常，请重验"
            "RETURN_CHAT_TITLE_MISMATCH", "CONTACT_PROFILE_TITLE_MISMATCH", "CONTACT_PROFILE_TARGET_MISMATCH" -> "联系人对象不一致"
            "CHAT_MESSAGE_ANCHOR_MISMATCH", "CHAT_ANCHOR_INSUFFICIENT" -> "私聊消息锚点不匹配"
            "BINDING_VERSION_CHANGED", "MANAGED_PROFILE_REQUIRED", "DEVICE_MISMATCH" -> "主号绑定已变更"
            "CONTINUITY_VERIFICATION_ACTIVE" -> "连续核验进行中"
            "OCR_TEXT_EMPTY" -> "未读到文字，请重试"
            "OCR_LOW_CONFIDENCE" -> "识字不清，请重试"
            "OCR_ME_TAB_NOT_FOUND" -> "未读到我页账号"
            "WINDOW_CONTEXT_CHANGED", "WECHAT_PRIMARY_UNVERIFIED" -> "回我页重新核验"
            "IN_APP_ACCOUNT_SWITCHED", "IN_APP_ACCOUNT_SWITCH_UI", "WECHAT_ACCOUNT_CHANGED", "WECHAT_ACCOUNT_MISMATCH" -> "请切回绑定的主号"
            "WECHAT_ID_UNCONFIGURED" -> "请先绑定主微信"
            "A11Y_DISABLED" -> "请开启无障碍"
            "SCREEN_LOCKED" -> "解锁后重试"
            "NOT_IN_WECHAT" -> "请切回主微信"
            "CLONE_WINDOW_FORBIDDEN", "DUAL_APP_CHOOSER_ACTIVE" -> "不支持分身微信"
            "NOT_CONTACT_PROFILE_PAGE" -> "请打开对方资料"
            "CHAT_TITLE_MISMATCH", "NOT_IN_PRIVATE_CHAT", "PRIVATE_CHAT_ANCHOR_MISSING" -> "请打开指定单聊"
            "SESSION_EXPIRED", "CONTACT_SESSION_EXPIRED" -> return VerificationReceipt("核验已过期", "回灵指重新核验")
            "CONTACT_VERIFICATION_SUPERSEDED", "CONTINUITY_SESSION_SUPERSEDED" -> return VerificationReceipt("核验已变更", "请按新目标重新核验")
            "VERIFICATION_NOT_STARTED", "CONTINUITY_NOT_STARTED" -> return VerificationReceipt("未发起核验", "回灵指发起核验")
            "GROUP_CHAT_FORBIDDEN" -> "群聊无法核验"
            "OCR_NO_FRAME", "OCR_FRAME_TIMEOUT" -> "未收到共享画面"
            "OCR_FRAME_DECODE_FAILED" -> "画面解码失败"
            "WECHAT_SOURCE_UNKNOWN" -> "请单独打开主微信"
            else -> "请查看灵指核验详情"
        }
        return VerificationReceipt("核验失败", hint)
    }

    fun continuityStageStepName(stage: ContinuityProofStage): String = when (stage) {
        ContinuityProofStage.NEED_PRIMARY_ME_TAB -> "need_primary_me_tab"
        ContinuityProofStage.NEED_PRIVATE_CHAT -> "need_private_chat"
        ContinuityProofStage.NEED_CHAT_INFO -> "need_chat_info"
        ContinuityProofStage.NEED_CONTACT_PROFILE -> "need_contact_profile"
        ContinuityProofStage.NEED_RETURN_CHAT_INFO -> "need_return_chat_info"
        ContinuityProofStage.NEED_RETURN_PRIVATE_CHAT -> "need_return_private_chat"
        ContinuityProofStage.VERIFIED -> "verified"
        ContinuityProofStage.INVALIDATED -> "blocked"
    }

    fun continuityStageReceipt(
        stage: ContinuityProofStage,
        code: String = "",
    ): VerificationReceipt {
        if (code.isBlank()) {
            return when (stage) {
                ContinuityProofStage.NEED_PRIMARY_ME_TAB -> VerificationReceipt("步骤1/6", "打开主微信「我」页点核验")
                ContinuityProofStage.NEED_PRIVATE_CHAT -> VerificationReceipt("步骤2/6", "打开目标单聊点核验")
                ContinuityProofStage.NEED_CHAT_INFO -> VerificationReceipt("步骤3/6", "点右上角聊天信息再核验")
                ContinuityProofStage.NEED_CONTACT_PROFILE -> VerificationReceipt("步骤4/6", "点对方头像进资料页点核验")
                ContinuityProofStage.NEED_RETURN_CHAT_INFO -> VerificationReceipt("步骤5/6", "返回聊天信息点核验")
                ContinuityProofStage.NEED_RETURN_PRIVATE_CHAT -> VerificationReceipt("步骤6/6", "退回原私聊点核验完成")
                ContinuityProofStage.VERIFIED -> VerificationReceipt("已核联系人", "等待服务端确认")
                ContinuityProofStage.INVALIDATED -> VerificationReceipt("核验已中止", "回灵指重新核验")
            }
        }
        if (stage != ContinuityProofStage.INVALIDATED && code == "NOT_ME_TAB_SCREEN") {
            return VerificationReceipt("单应用已授权", "免重选 · 点右下角「我」再点核验")
        }
        return verificationReceipt(continuityStageStepName(stage), code)
    }

    fun scopedConsentDisclosure(): String =
        "本次仅选主微信单应用：每次点核验取1帧，最长2分钟，可随时取消"


    // The floating control has only one short subtitle. Describe the next
    // action without interpolating names, account identifiers or chat text.
    fun verificationPrompt(result: ContactVerificationResult): String = when (result.errorCode) {
        "OCR_TEXT_EMPTY" -> "未读到文字，请重试"
        "OCR_LOW_CONFIDENCE" -> "识字不清，请重试"
        "OCR_ME_TAB_NOT_FOUND" -> "未读到我页账号"
        "NOT_ME_TAB_SCREEN" -> "未识别出我页"
        "WINDOW_CONTEXT_CHANGED" -> "核验中断，回我页重验"
        "IN_APP_ACCOUNT_SWITCHED", "WECHAT_ACCOUNT_CHANGED" -> "请切回绑定的主号"
        "CHAT_TITLE_MISMATCH" -> "请打开指定私聊"
        "NOT_CONTACT_PROFILE_PAGE" -> "请打开对方资料"
        "CONTACT_WECHAT_ID_MISMATCH" -> "资料页微信号与目标不一致"
        "CONTACT_WECHAT_ID_INVALID" -> "目标微信号格式无效"
        "CONTACT_IS_SELF_ACCOUNT" -> "不可核验客服自身微信号"
        "CONTACT_SESSION_EXPIRED" -> "核验已过期，请回灵指重开"
        "CONTACT_VERIFICATION_SUPERSEDED" -> "核验目标已变更，请重新点核验"
        "VERIFICATION_NOT_STARTED" -> "请先回灵指发起核验"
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

    internal data class UnreadReconcileUiSummary(
        val kind: UnreadReconcileDiagKind,
        val title: String,
        val guidance: String,
    )

    internal fun unreadReconcileDiagnosticSummary(
        a11yConnected: Boolean,
        diag: UnreadReconcileDiagState,
    ): UnreadReconcileUiSummary? {
        val effectiveKind = if (!a11yConnected) {
            UnreadReconcileDiagKind.A11Y_DISABLED
        } else {
            diag.kind
        }
        return when (effectiveKind) {
            UnreadReconcileDiagKind.NONE -> null
            UnreadReconcileDiagKind.A11Y_DISABLED -> UnreadReconcileUiSummary(
                kind = UnreadReconcileDiagKind.A11Y_DISABLED,
                title = "未读核对：未启用",
                guidance = "无障碍服务未启用，暂无法读取主微信会话列表；请先开启无障碍后再核对未读。",
            )
            UnreadReconcileDiagKind.WINDOW_OR_ACCOUNT_SWITCHED -> UnreadReconcileUiSummary(
                kind = UnreadReconcileDiagKind.WINDOW_OR_ACCOUNT_SWITCHED,
                title = "未读核对：窗口切换",
                guidance = "核对时未停留在已核验主微信窗口（无需重开无障碍）。请切回主微信会话列表，或转到已核验客户私聊使用「接待/识字」，自动发送保持暂停。",
            )
            UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT -> UnreadReconcileUiSummary(
                kind = UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT,
                title = "未读核对：主微信未提供列表内容",
                guidance = "最近一次核对时手机未提供可读的会话列表（无需重开无障碍权限），自动发送保持暂停。请切回主微信重新核验，或前往已核验客户私聊使用「接待/识字」。",
            )
        }
    }

    fun prepareRecoveryHint(errorCode: String): String = when (errorCode.trim()) {
        "USER_INPUT_ACTIVE" -> "检测到键盘展开、输入框草稿或用户正在操作，已停止自动切换；请先处理草稿并收起键盘后重试"
        "DIALOG_ACTIVE" -> "检测到微信弹窗未关闭，已停止自动切换；请先手动关闭弹窗后重试"
        "CONSENT_DIALOG_ACTIVE", "CONTINUITY_VERIFICATION_ACTIVE" ->
            "当前正在等待单应用授权或连续核验，已停止自动切换；请先完成或取消当前授权后再重试"
        "CLONE_WINDOW_FORBIDDEN", "DUAL_APP_CHOOSER_ACTIVE" ->
            "检测到分身微信或双开选择弹窗，已停止操作；请手动切回受管主微信单聊后重试"
        "WECHAT_SOURCE_UNKNOWN" ->
            "当前微信窗口来源不明确（存在多窗或不可读窗口），已停止操作；请单独保留主微信窗口后重试"
        "A11Y_NODES_EMPTY" ->
            "当前主微信页面无障碍节点不可读，已停止操作（未私自截屏或绕过授权）；请返回可读主微信页面或人工点「核验」"
        "A11Y_DISABLED" ->
            "无障碍服务未开启，已停止操作；请先开启无障碍服务并在主微信重新核验"
        "SCREEN_LOCKED" ->
            "屏幕已锁定或熄屏，已停止操作；请解锁屏幕后切回主微信重新核验"
        "DEVICE_PAUSED" ->
            "设备当前处于暂停状态，已停止自动切换；请先恢复设备接待后再试"
        "LIVE_RECEPTION_STOPPED" ->
            "实时接待已手动停止，已中止自动切换；如需恢复请回到主微信重新开启接待"
        "LIVE_RECEPTION_NOT_ACTIVE" ->
            "当前未处于实时接待中，已停止自动切换；请先在已核验主微信私聊开启接待"
        "CONTROLLED_CHAT_REQUIRED" ->
            "当前未停留在已核验的受控私聊或凭证已过期，已停止自动切换；请重新核验联系人后开启接待"
        "NOT_IN_WECHAT" ->
            "当前前台不是主微信窗口，已停止操作；请手动切回主微信后重试"
        "NOT_IN_PRIVATE_CHAT" ->
            "当前不在主微信单人私聊窗口，已停止自动切换；请先打开已核验单聊后重试"
        "GROUP_CHAT_FORBIDDEN" ->
            "检测到群聊页面，已停止操作；自动回切仅支持单人私聊，请手动切回目标客户单聊"
        "WECHAT_PRIMARY_UNVERIFIED", "IN_APP_ACCOUNT_SWITCHED", "IN_APP_ACCOUNT_SWITCH_UI" ->
            "主微信账号未核验或已切换，已停止操作；请切回绑定的主微信「我」页重新核验"
        "WINDOW_CONTEXT_CHANGED" ->
            "检测到微信窗口或页面上下文发生变化，已停止操作；请停留在主微信稳定页面后重试"
        "PENDING_LIVE_UPLOAD" ->
            "当前有待确认的实时消息正在上传，已暂停自动切换；请等待上传完成后重试"
        "RETURN_TO_LIST_FAILED" ->
            "未能从当前页面安全返回主微信会话列表（已停止防误退），请手动回到目标客户单聊并确认无草稿后重试"
        "RETURN_TO_PRIVATE_CHAT_FAILED" ->
            "未能安全返回目标客户单聊页面（已停止盲目返回），请手动点击「发消息」回到目标私聊后重试"
        "AMBIGUOUS_CONTACT_NAME" ->
            "列表或搜索结果存在重名联系人，无法唯一确认，已停止点击；请手动打开目标客户资料页核验微信号"
        "CONTACT_NOT_FOUND", "SEARCH_ROW_NOT_FOUND", "SEARCH_ENTRY_NOT_FOUND",
        "SEARCH_ENTRY_CLICK_FAILED", "SEARCH_INPUT_NOT_FOUND", "SEARCH_INPUT_FAILED",
        "SEARCH_ROW_CLICK_FAILED" ->
            "未能在主微信搜索并唯一定位目标客户，已停止操作；请手动搜索目标微信号并进入私聊后核验"
        "CONTACT_TITLE_MISMATCH", "CHAT_TITLE_MISMATCH",
        "CONTACT_PROFILE_TITLE_MISMATCH", "CONTACT_WECHAT_ID_MISMATCH" ->
            "目标客户微信号或会话标题与任务要求不一致，已停止操作；请核对当前打开的客户对象"
        "CONTACT_WECHAT_ID_LABEL_MISSING", "CONTACT_WECHAT_ID_INCOMPLETE",
        "CONTACT_WECHAT_ID_UNOBSERVABLE", "CONTACT_DISPLAY_NAME_MISSING" ->
            "联系人资料页未显示完整可核验微信号，已停止操作；请确认对方微信号完整可见后重试"
        "CONTACT_IS_SELF_ACCOUNT" ->
            "目标微信号不能为客服自身账号，已停止操作；请核对目标客户信息"
        "PROFILE_ENTRY_NOT_FOUND", "PROFILE_ENTRY_CLICK_FAILED", "PROFILE_NAVIGATION_FAILED",
        "PRIVATE_CHAT_ANCHOR_FAILED", "CONTACT_PROFILE_VERIFY_FAILED", "VERIFICATION_START_BLOCKED" ->
            "未能安全进入或完成联系人资料页微信号核验，已停止操作；请手动打开目标客户资料页完成核验"
        "SERVER_VERIFY_REJECTED", "STALE_CONTACT_VERIFICATION_ID", "SUBSCRIPTION_MISMATCH",
        "BINDING_VERSION_MISMATCH", "VERIFIED_WECHAT_ID_MISMATCH", "BINDING_IDENTITY_MISMATCH",
        "MANAGED_PROFILE_REQUIRED", "CONTACT_SESSION_INVALIDATED" ->
            "服务端确认或实例绑定核验未通过，已停止操作；请检查绑定状态与网络后重新核验"
        "WS_OFFLINE" ->
            "服务端连接已断开，已停止操作；请恢复网络连接后重试"
        "FOLLOW_CHECKPOINT_MISSING", "FOLLOW_CHECKPOINT_EXPIRED", "FOLLOW_TARGET_MISMATCH" ->
            "连续跟进检查点缺失或已失效，已停止自动回切；请手动回到目标客户单聊重新核验"
        "LIVE_RECEPTION_ENABLE_FAILED" ->
            "未能恢复目标私聊实时接待，已停止操作；请确认停留在目标客户单聊底部后重试"
        "BUSY", "PREPARE_TIMEOUT" ->
            "当前已有私聊切换任务进行中或操作超时，请等待当前操作结束后重试"
        else ->
            "未能安全回到指定客户私聊，已停在当前安全状态；请手动回到目标客户单聊并确认无编辑后重试"
    }
}
