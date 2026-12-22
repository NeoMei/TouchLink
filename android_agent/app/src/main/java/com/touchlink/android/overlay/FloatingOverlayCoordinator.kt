package com.touchlink.android.overlay

data class FloatingOverlayRenderState(
    val isShow: Boolean,
    val title: String,
    val subtitle: String,
    val running: Boolean,
    val showBackfillActions: Boolean,
    val liveActive: Boolean,
    val awaitingBottomConfirm: Boolean = false,
    val unconfirmedCountAtInterruption: Int = 0,
)

class FloatingOverlayCoordinator {
    private data class ReceptionOverlayState(
        val title: String,
        val subtitle: String,
        val showBackfillActions: Boolean,
        val liveActive: Boolean,
        val awaitingBottomConfirm: Boolean = false,
        val unconfirmedCountAtInterruption: Int = 0,
    )

    private val lock = Any()
    private var taskRunning: Boolean = false
    private var lastReceptionState: ReceptionOverlayState? = null

    fun isTaskRunning(): Boolean = synchronized(lock) { taskRunning }

    fun onTaskUpdate(
        title: String,
        subtitle: String,
        running: Boolean,
        fallbackLiveActive: Boolean = false,
    ): FloatingOverlayRenderState = synchronized(lock) {
        if (running) {
            taskRunning = true
            return@synchronized FloatingOverlayRenderState(
                isShow = true,
                title = title,
                subtitle = subtitle,
                running = true,
                showBackfillActions = lastReceptionState?.showBackfillActions ?: false,
                liveActive = lastReceptionState?.liveActive ?: fallbackLiveActive,
            )
        }
        taskRunning = false
        val rec = lastReceptionState
        if (rec != null) {
            return@synchronized FloatingOverlayRenderState(
                isShow = false,
                title = rec.title,
                subtitle = rec.subtitle,
                running = false,
                showBackfillActions = rec.showBackfillActions,
                liveActive = rec.liveActive,
                awaitingBottomConfirm = rec.awaitingBottomConfirm,
                unconfirmedCountAtInterruption = rec.unconfirmedCountAtInterruption,
            )
        }
        FloatingOverlayRenderState(
            isShow = false,
            title = title,
            subtitle = subtitle,
            running = false,
            showBackfillActions = false,
            liveActive = fallbackLiveActive,
        )
    }

    fun onReceptionUpdate(
        title: String,
        subtitle: String,
        showBackfillActions: Boolean,
        liveActive: Boolean,
        isShow: Boolean = false,
        awaitingBottomConfirm: Boolean = false,
        unconfirmedCountAtInterruption: Int = 0,
    ): FloatingOverlayRenderState? = synchronized(lock) {
        val displaySubtitle = formatReceptionSubtitle(subtitle, unconfirmedCountAtInterruption)
        lastReceptionState = ReceptionOverlayState(
            title = title,
            subtitle = displaySubtitle,
            showBackfillActions = showBackfillActions,
            liveActive = liveActive,
            awaitingBottomConfirm = awaitingBottomConfirm,
            unconfirmedCountAtInterruption = unconfirmedCountAtInterruption,
        )
        if (taskRunning) {
            return@synchronized null
        }
        FloatingOverlayRenderState(
            isShow = isShow,
            title = title,
            subtitle = displaySubtitle,
            running = false,
            showBackfillActions = showBackfillActions,
            liveActive = liveActive,
            awaitingBottomConfirm = awaitingBottomConfirm,
            unconfirmedCountAtInterruption = unconfirmedCountAtInterruption,
        )
    }

    fun onStandbyShow(
        title: String,
        subtitle: String,
        showBackfillActions: Boolean,
        liveActive: Boolean,
    ): FloatingOverlayRenderState? = synchronized(lock) {
        val existing = lastReceptionState
        lastReceptionState = if (existing == null) {
            ReceptionOverlayState(
                title = title,
                subtitle = subtitle,
                showBackfillActions = showBackfillActions,
                liveActive = liveActive,
            )
        } else {
            existing.copy(
                showBackfillActions = existing.showBackfillActions || showBackfillActions,
                liveActive = liveActive,
            )
        }
        if (taskRunning) {
            return@synchronized null
        }
        val active = lastReceptionState!!
        FloatingOverlayRenderState(
            isShow = true,
            title = active.title,
            subtitle = active.subtitle,
            running = false,
            showBackfillActions = active.showBackfillActions,
            liveActive = active.liveActive,
        )
    }

    fun onEmergencyStop(
        reason: String,
        fallbackShowBackfill: Boolean,
        fallbackLiveActive: Boolean,
    ): FloatingOverlayRenderState = synchronized(lock) {
        taskRunning = false
        val showBackfill = lastReceptionState?.showBackfillActions ?: fallbackShowBackfill
        lastReceptionState = lastReceptionState?.copy(liveActive = fallbackLiveActive)
        FloatingOverlayRenderState(
            isShow = false,
            title = "TouchLink · 已暂停",
            subtitle = reason,
            running = false,
            showBackfillActions = showBackfill,
            liveActive = fallbackLiveActive,
        )
    }

    fun reset() = synchronized(lock) {
        taskRunning = false
        lastReceptionState = null
    }

    private fun formatReceptionSubtitle(
        raw: String,
        unconfirmedCountAtInterruption: Int = 0,
    ): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""

        val (code, body) = extractLeadingCode(trimmed)
        mapKnownReceptionPrompt(code, body, unconfirmedCountAtInterruption)?.let { return it }

        if (code.isNotEmpty() && body.isBlank()) {
            return mapBareErrorCode(code)
        }

        if (code.isEmpty() && hasChinese(trimmed) && !hasTechnicalNoise(trimmed)) {
            return trimmed
        }

        val sanitized = sanitizeErrorText(body.ifBlank { trimmed })
        if (!hasChinese(sanitized) || isOnlyMaskTokens(sanitized)) {
            return fallbackChineseForError(trimmed, sanitized)
        }
        if (sanitized in BARE_EXCEPTION_LABELS) {
            return "$sanitized，请重试"
        }
        return sanitized
    }

    private fun extractLeadingCode(text: String): Pair<String, String> {
        LEADING_BRACKET_CODE_REGEX.matchEntire(text)?.let { m ->
            return m.groupValues[1] to m.groupValues[2].trim()
        }
        LEADING_COLON_CODE_REGEX.matchEntire(text)?.let { m ->
            return m.groupValues[1] to m.groupValues[2].trim()
        }
        BARE_CODE_REGEX.matchEntire(text)?.let { m ->
            return m.groupValues[1] to ""
        }
        return "" to text
    }

    private fun mapKnownReceptionPrompt(
        code: String,
        body: String,
        unconfirmedCountAtInterruption: Int = 0,
    ): String? {
        OCR_CAPTURE_PROMPTS[code]?.let { return it }

        val isPrimaryUnverified =
            code == "WECHAT_PRIMARY_UNVERIFIED" ||
                code.startsWith("WECHAT_PRIMARY_U") ||
                (code.isEmpty() && body.contains("主微信") && (
                    body.contains("尚未核验") ||
                        body.contains("未核验") ||
                        body.contains("已失效") ||
                        body.contains("我」页核验") ||
                        body.contains("我页核验")
                    ))
        if (isPrimaryUnverified) {
            return "去我页核验主微信"
        }

        val parsedUnconfirmed = INTERRUPTED_UNCONFIRMED_COUNT_REGEX.find(body)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?.coerceAtLeast(0)
            ?: 0
        val effectiveUnconfirmed = if (unconfirmedCountAtInterruption > 0) {
            unconfirmedCountAtInterruption
        } else {
            parsedUnconfirmed
        }
        val isReceiptRejectionCode = code in setOf("STABLE_CONTACT_MISMATCH", "BINDING_VERSION_MISMATCH")
        val isExpired =
            code in EXPIRED_CONTACT_CODES ||
                (code.contains("EXPIRED") && !code.contains("PERSONAL_AUTH")) ||
                (isReceiptRejectionCode && (effectiveUnconfirmed > 0 || body.contains("核对中断期间消息") || body.contains("联系回执"))) ||
                ((body.contains("联系人") || body.contains("联系会话") || body.contains("核验会话") || body.contains("联系回执")) &&
                    (body.contains("过期") || body.contains("失效"))) ||
                body.contains("核验已过期") ||
                body.contains("会话已过期") ||
                body.contains("重新核验联系人")
        if (isExpired) {
            if (effectiveUnconfirmed > 0) {
                return "有 ${effectiveUnconfirmed} 条未确认，请重新核验同一客户并核对中断期间消息"
            }
            if (body.contains("重新核验同一客户") && body.contains("核对中断期间消息")) {
                return "请重新核验同一客户并核对中断期间消息"
            }
            return "重新核验联系人"
        }

        val isWaitingConsent =
            code in CONSENT_WAITING_CODES ||
                (body.contains("等待") && (body.contains("授权") || body.contains("识别") || body.contains("识字"))) ||
                body.contains("弹窗同意单次") ||
                body.contains("单次明确授权")
        if (isWaitingConsent) {
            return "请确认单次识别"
        }

        if (code == "A11Y_NODES_EMPTY" || body.contains("无障碍节点为空") || body.contains("节点不可读")) {
            return "界面文本受限，改用单次识字"
        }

        if (code.isEmpty() && body.contains("检测到消息气泡与系统通知")) {
            return "气泡不清，调整后重试"
        }

        return null
    }

    private fun mapBareErrorCode(code: String): String {
        BARE_CODE_HINTS[code]?.let { return it }
        if (code.startsWith("PAIRING_CODE")) return "请核对私聊配对码"
        return "操作失败，请重试"
    }

    private fun hasChinese(text: String): Boolean = text.any { it in '\u4e00'..'\u9fff' }

    private fun hasTechnicalNoise(text: String): Boolean =
        EXCEPTION_CLASS_REGEX.containsMatchIn(text) ||
            STACK_FRAME_REGEX.containsMatchIn(text) ||
            CAUSED_BY_REGEX.containsMatchIn(text) ||
            PACKAGE_PATH_REGEX.containsMatchIn(text) ||
            WXID_REGEX.containsMatchIn(text) ||
            TECH_KV_REGEX.containsMatchIn(text) ||
            PREFIXED_ID_REGEX.containsMatchIn(text) ||
            UUID_REGEX.containsMatchIn(text) ||
            JWT_REGEX.containsMatchIn(text) ||
            SK_KEY_REGEX.containsMatchIn(text) ||
            BEARER_REGEX.containsMatchIn(text) ||
            URL_REGEX.containsMatchIn(text) ||
            IPV4_REGEX.containsMatchIn(text) ||
            EMBEDDED_UPPER_CODE_REGEX.containsMatchIn(text)

    private fun isOnlyMaskTokens(text: String): Boolean {
        val stripped = text.replace("*", "").replace(MASK_TOKEN_PUNCT_REGEX, "").trim()
        return stripped.isEmpty()
    }

    private fun sanitizeErrorText(text: String): String {
        var out = STACK_FRAME_REGEX.replace(text, "")
        out = CAUSED_BY_REGEX.replace(out, "")
        out = EXCEPTION_WITH_CHINESE_REGEX.replace(out, "")
        out = EXCEPTION_WITH_DETAIL_REGEX.replace(out) { m -> exceptionLabelZh(m.groupValues[0]) }
        out = JWT_REGEX.replace(out, "***")
        out = SK_KEY_REGEX.replace(out, "***")
        out = BEARER_REGEX.replace(out, "***")
        out = WXID_REGEX.replace(out, "***")
        out = TECH_KV_REGEX.replace(out, "***")
        out = PREFIXED_ID_REGEX.replace(out, "***")
        out = UUID_REGEX.replace(out, "***")
        out = URL_REGEX.replace(out, "***")
        out = IPV4_REGEX.replace(out, "***")
        out = PACKAGE_PATH_REGEX.replace(out, "***")
        out = EMBEDDED_UPPER_CODE_REGEX.replace(out, "***")
        out = TRAILING_ASCII_ERR_TAIL_REGEX.replace(out) { m ->
            val tail = m.groupValues[1]
            if (ASCII_WORD_REGEX.findAll(tail).count() >= 2) {
                "：${fallbackShortClauseZh(tail)}"
            } else {
                m.value
            }
        }
        out = MULTI_MASK_REGEX.replace(out, "***")
        out = MULTI_SPACE_REGEX.replace(out, " ").trim()
        out = out.trimEnd(',', '，', ';', '；', ':', '：', '-')
        return out.trim()
    }

    private fun exceptionLabelZh(rawException: String): String {
        val lower = rawException.lowercase()
        return when {
            "timeout" in lower || "timed out" in lower -> "连接超时"
            "connect" in lower || "socket" in lower || "unknownhost" in lower || "network" in lower || "ssl" in lower || "ioexception" in lower -> "网络异常"
            "json" in lower || "parse" in lower -> "数据异常"
            "security" in lower || "permission" in lower -> "权限异常"
            else -> "系统异常"
        }
    }

    private fun fallbackShortClauseZh(tail: String): String {
        val lower = tail.lowercase()
        return when {
            "timeout" in lower || "timed out" in lower -> "连接超时"
            "connect" in lower || "socket" in lower || "network" in lower || "host" in lower || "refused" in lower || "http" in lower || "gateway" in lower -> "网络异常"
            else -> "处理异常"
        }
    }

    private fun fallbackChineseForError(raw: String, sanitized: String): String {
        val combined = "$raw $sanitized".lowercase()
        return when {
            "timeout" in combined || "timed out" in combined -> "连接超时，请重试"
            "connect" in combined || "socket" in combined || "unknownhost" in combined || "network" in combined || "http" in combined || "refused" in combined || "ssl" in combined || "gateway" in combined -> "网络异常，请重试"
            "permission" in combined || "security" in combined || "denied" in combined || "unauthorized" in combined -> "权限异常，请重试"
            "系统异常" in sanitized || EXCEPTION_CLASS_REGEX.containsMatchIn(raw) -> "系统异常，请重试"
            else -> "操作失败，请重试"
        }
    }

    private companion object {
        private val INTERRUPTED_UNCONFIRMED_COUNT_REGEX = Regex("中断前有\\s*(\\d+)\\s*条消息尚未确认")
        private val LEADING_BRACKET_CODE_REGEX = Regex("^\\s*\\[([A-Z][A-Z0-9_]{2,})]\\s*(.*)$", RegexOption.DOT_MATCHES_ALL)
        private val LEADING_COLON_CODE_REGEX = Regex("^\\s*([A-Z][A-Z0-9_]{2,})\\s*[:：\\-]\\s*(.*)$", RegexOption.DOT_MATCHES_ALL)
        private val BARE_CODE_REGEX = Regex("^\\s*([A-Z][A-Z0-9_]{2,})(?:\\.{3}|…)?\\s*$")

        private val EXPIRED_CONTACT_CODES = setOf(
            "CONTACT_SESSION_EXPIRED",
            "CONTACT_VERIFICATION_EXPIRED",
            "CONTACT_VERIFICATION_INVALID",
            "CONTACT_VERIFICATION_NOT_FOUND",
            "VERIFICATION_EXPIRED",
            "SESSION_EXPIRED",
            "CONTACT_EXPIRED",
        )

        private val CONSENT_WAITING_CODES = setOf(
            "SCREEN_CONSENT_REQUIRED",
            "OCR_CONSENT_REQUIRED",
            "OCR_CONSENT_SUSPENDED",
            "CONSENT_REQUIRED",
            "SCREEN_CAPTURE_CONSENT_REQUIRED",
        )

        private val BARE_EXCEPTION_LABELS = setOf(
            "系统异常",
            "连接超时",
            "网络异常",
            "数据异常",
            "权限异常",
            "操作超时",
        )

        private val OCR_CAPTURE_PROMPTS = mapOf(
            "OCR_NO_FRAME" to "未收到屏幕画面，请重试",
            "OCR_FRAME_TIMEOUT" to "未收到屏幕画面，请重试",
            "OCR_BLANK_FRAME" to "黑屏，请查共享保护",
            "OCR_FRAME_DECODE_FAILED" to "屏幕帧解码失败，请重试",
            "OCR_CONSENT_CANCELLED" to "已取消单次识别",
            "OCR_CONSENT_TIMEOUT" to "授权超时，请重试",
            "MEDIA_PROJECTION_UNAVAILABLE" to "录屏授权初始化失败",
            "OCR_RECOGNITION_FAILED" to "本机识字失败，请重试",
            "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN" to "气泡不清，调整后重试",
            "OCR_BUBBLE_BOUNDARY_UNCERTAIN" to "气泡边界不清，请重试",
        )

        private val BARE_CODE_HINTS = mapOf(
            "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN" to "气泡不清，调整后重试",
            "OCR_BUBBLE_BOUNDARY_UNCERTAIN" to "气泡边界不清，请重试",
            "HISTORY_BASELINE_SCROLL_REJECTED" to "曾上翻历史，滑回底部后点「已到底」",
            "CHAT_NOT_AT_BOTTOM" to "当前未到底部，滑回最新消息后重试",
            "CHAT_CONTACT_MISMATCH" to "非已核联系人私聊",
            "CHAT_CONTACT_CHANGED" to "聊天对象已切换，请重验",
            "LIVE_NOT_ACTIVE" to "请先开启实时接待",
            "CONTACT_UNVERIFIED" to "请先核验联系人",
            "STABLE_CONTACT_UNVERIFIED" to "请先核验联系人",
            "VERIFICATION_NOT_STARTED" to "请先核验联系人",
            "NOT_IN_PRIVATE_CHAT" to "请打开单人私聊",
            "PRIVATE_CHAT_ANCHOR_MISSING" to "请打开单人私聊",
            "CHAT_HEADER_MISSING" to "请打开单人私聊",
            "PAIRING_NOT_PRIVATE_CHAT" to "请打开单人私聊",
            "NOT_CONTACT_PROFILE_PAGE" to "请打开联系人资料页",
            "NOT_IN_WECHAT" to "请切回主微信窗口",
            "WECHAT_CONTEXT_INVALID" to "请切回主微信窗口",
            "NOT_ME_TAB_SCREEN" to "请打开主微信我页",
            "OCR_ME_TAB_NOT_FOUND" to "请打开主微信我页",
            "SCREEN_LOCKED" to "请先解锁屏幕",
            "A11Y_DISABLED" to "请开启无障碍服务",
            "A11Y_NODES_EMPTY" to "界面文本受限，改用单次识字",
            "A11Y_OFF" to "请开启无障碍服务",
            "WS_OFFLINE" to "服务未连接，请先上线",
            "SERVER_ACK_TIMEOUT" to "服务暂未响应，请重试",
            "SERVER_ACK_MISSING" to "服务暂未响应，请重试",
            "SERVER_ACK_UNSUPPORTED" to "服务暂未响应，请重试",
            "ACK_RETRY_WAIT" to "服务暂未响应，请重试",
            "CLONE_WINDOW_FORBIDDEN" to "不支持分身微信",
            "CLONE_CONTROL_FORBIDDEN" to "不支持分身微信",
            "DUAL_APP_CHOOSER_ACTIVE" to "不支持分身微信",
            "GROUP_CHAT_FORBIDDEN" to "暂不支持群聊",
            "IN_APP_ACCOUNT_SWITCHED" to "账号已切换，请重验",
            "IN_APP_ACCOUNT_SWITCH_UI" to "账号已切换，请重验",
            "ACCOUNT_SLOT_MISMATCH" to "账号已切换，请重验",
            "OCR_NO_FRAME" to "未收到屏幕画面，请重试",
            "OCR_FRAME_TIMEOUT" to "未收到屏幕画面，请重试",
            "OCR_BLANK_FRAME" to "黑屏，请查共享保护",
            "OCR_FRAME_DECODE_FAILED" to "屏幕帧解码失败，请重试",
            "OCR_CONSENT_CANCELLED" to "已取消单次识别",
            "OCR_CONSENT_TIMEOUT" to "授权超时，请重试",
            "MEDIA_PROJECTION_UNAVAILABLE" to "录屏授权初始化失败",
            "OCR_RECOGNITION_FAILED" to "本机识字失败，请重试",
            "OCR_LOW_CONFIDENCE" to "画面识别失败，请重试",
            "OCR_TEXT_EMPTY" to "画面识别失败，请重试",
            "WECHAT_ID_UNCONFIGURED" to "请先完善绑定配置",
            "TARGET_CUSTOMER_REQUIRED" to "请先完善绑定配置",
            "CONTACT_WECHAT_ID_MISMATCH" to "资料页微信号与目标不一致",
            "CONTACT_WECHAT_ID_INVALID" to "目标微信号格式无效",
            "CONTACT_IS_SELF_ACCOUNT" to "不可核验客服自身微信号",
            "SCOPE_APP_SELECTOR_MISSING" to "请仅选主微信单应用",
            "SINGLE_APP_SCOPE_UNCONFIRMED" to "请仅选主微信单应用",
            "OCR_CONSENT_INSTANCE_BUSY" to "授权窗口忙，请重验",
            "MULTI_WINDOW_OR_RESIZE_FORBIDDEN" to "禁止分屏或多窗调整",
            "UNEXPECTED_CONTENT_RESIZE" to "禁止分屏或多窗调整",
            "SHARED_TASK_NOT_VISIBLE" to "共享窗口已变化或中断",
            "PROJECTION_STOPPED_OR_CHANGED" to "共享窗口已变化或中断",
            "PROJECTION_REVOKED" to "共享窗口已变化或中断",
            "TARGET_CONTENT_LOST" to "共享窗口已变化或中断",
            "CLOCK_REGRESSION" to "系统时间异常，请重试",
            "WINDOW_ID_CONTRADICTION" to "窗口顺序异常，请重验",
            "CONTINUITY_CANCELLED" to "核验已取消，可重验",
            "SESSION_EXPIRED" to "核验已过期，请重验",
            "BINDING_VERSION_CHANGED" to "主号绑定已变更",
            "USER_INPUT_ACTIVE" to "正在输入或有草稿，已停止",
            "DIALOG_ACTIVE" to "存在弹窗，请关闭后重试",
            "CONSENT_DIALOG_ACTIVE" to "等待授权中，已停止切换",
            "CONTINUITY_VERIFICATION_ACTIVE" to "连续核验中，已停止切换",
            "RETURN_TO_LIST_FAILED" to "未能安全返回会话列表",
            "RETURN_TO_PRIVATE_CHAT_FAILED" to "未能安全返回目标私聊",
            "WINDOW_CONTEXT_CHANGED" to "微信窗口已变化，请重试",
            "AMBIGUOUS_CONTACT_NAME" to "存在重名联系人，请手动核验",
            "CONTACT_NOT_FOUND" to "未搜到唯一目标客户",
            "CONTROLLED_CHAT_REQUIRED" to "请先停留在已核验私聊",
            "LIVE_RECEPTION_NOT_ACTIVE" to "请先开启实时接待",
            "LIVE_RECEPTION_STOPPED" to "实时接待已停止",
            "PENDING_LIVE_UPLOAD" to "消息上传中，请稍后重试",
        )

        private val STACK_FRAME_REGEX = Regex("\\s+at\\s+[A-Za-z0-9_.$]+\\([^)]*\\).*", RegexOption.DOT_MATCHES_ALL)
        private val CAUSED_BY_REGEX = Regex("\\s*Caused\\s+by:.*", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val EXCEPTION_WITH_CHINESE_REGEX = Regex("(?:[a-z_][a-z0-9_]*\\.)*[A-Z][A-Za-z0-9_]*(?:Exception|Error|Throwable)\\s*[:：]\\s*(?=[^\n]*[\\u4e00-\\u9fff])")
        private val EXCEPTION_WITH_DETAIL_REGEX = Regex("(?:[a-z_][a-z0-9_]*\\.)*[A-Z][A-Za-z0-9_]*(?:Exception|Error|Throwable)(?:\\s*[:：]\\s*[^\\u4e00-\\u9fff\\n]*)?")
        private val EXCEPTION_CLASS_REGEX = Regex("\\b(?:[a-z_][a-z0-9_]*\\.)*[A-Z][A-Za-z0-9_]*(?:Exception|Error|Throwable)\\b")
        private val PACKAGE_PATH_REGEX = Regex("\\b(?:com\\.touchlink|java|javax|kotlin|kotlinx|android|androidx|okhttp3)\\.[A-Za-z0-9_.$]+")
        private val WXID_REGEX = Regex("\\bwxid_[A-Za-z0-9_-]{3,}\\b", RegexOption.IGNORE_CASE)
        private val TECH_KV_REGEX = Regex("\\b(?:wechat_id|wechatId|wechat_account_name|stable_contact_id|stableContactId|verified_wechat_id|verification_id|verificationId|server_verification_id|contact_verification_id|session_id|sessionId|device_id|deviceId|subscription_id|subscriptionId|window_id|windowId|user_id|userId|account_name|username|user_name|pairing_code|pairingCode|device_token|session_jwt|access_token|unihub_access_token|api_key|apiKey|request_id|req_id|reqId|trace_id|token|secret)\\s*[:=]\\s*[\"']?[^\\s,;\\])】\"']+[\"']?", RegexOption.IGNORE_CASE)
        private val PREFIXED_ID_REGEX = Regex("\\b(?:ver|sess|dev|sub|usr|cust|msg|evt|req|task|acct|contact)_[A-Za-z0-9_-]{4,}\\b", RegexOption.IGNORE_CASE)
        private val UUID_REGEX = Regex("\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b")
        private val JWT_REGEX = Regex("\\beyJ[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{3,}\\b")
        private val SK_KEY_REGEX = Regex("\\bsk-[A-Za-z0-9_-]{6,}\\b")
        private val BEARER_REGEX = Regex("\\bBearer\\s+[A-Za-z0-9._-]{4,}", RegexOption.IGNORE_CASE)
        private val URL_REGEX = Regex("(?:https?|wss?)://\\S+", RegexOption.IGNORE_CASE)
        private val IPV4_REGEX = Regex("\\b\\d{1,3}(?:\\.\\d{1,3}){3}(?::\\d+)?\\b")
        private val EMBEDDED_UPPER_CODE_REGEX = Regex("\\b[A-Z]{2,}(?:_[A-Z0-9]{2,})+\\b")
        private val TRAILING_ASCII_ERR_TAIL_REGEX = Regex("\\s*[:：]\\s*([A-Za-z0-9_.,/\\-()\\s*]+)$")
        private val ASCII_WORD_REGEX = Regex("\\b[A-Za-z]{2,}\\b")
        private val MULTI_MASK_REGEX = Regex("\\*{3}(?:\\s*[,，:：]\\s*\\*{3})+")
        private val MULTI_SPACE_REGEX = Regex("\\s{2,}")
        private val MASK_TOKEN_PUNCT_REGEX = Regex("[\\s\\p{Punct}（）【】，：。]+")
    }
}
