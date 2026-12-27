package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import kotlin.math.abs

object WeChatInAppAccountDetector {
    private val PAIRING_CODE_REGEX = Regex("^\\s*绑定[\\s\\u3000]*([A-Za-z0-9]{4,16})\\s*$")
    private val WECHAT_ID_INLINE_REGEX = Regex("^(?:微信号|WeChat\\s*ID)\\s*[:：]?\\s*([A-Za-z0-9_-]{4,64})$", RegexOption.IGNORE_CASE)
    private val WECHAT_ID_VALUE_REGEX = Regex("^[A-Za-z][A-Za-z0-9_-]{3,63}$")
    private val GROUP_COUNT_REGEX = Regex(".+[\\(（]\\d+[\\)）]$")

    private val CLONE_APP_OPTION_REGEX = Regex(
        "^(?:(?:微信|WeChat)\\s*[·•\\-\\(（\\[]?\\s*(?:分身|双开|应用分身|clone|dual|multiapp)\\s*[\\)）\\]]?(?:\\s*\\d+)?|(?:分身|双开|应用分身|clone|dual|multiapp)\\s*[·•\\-\\(（]?\\s*(?:微信|WeChat)?\\s*[\\)）]?)$",
        RegexOption.IGNORE_CASE,
    )
    private val CHOOSER_EXPLICIT_PROMPTS = listOf("选择要打开的应用", "选择打开方式", "使用以下应用打开")
    private val CLONE_TITLE_KEYWORDS = listOf("分身", "双开", "应用分身", "(clone)", "clone", "dual", "multiapp")
    private val ME_TAB_LANDMARKS = setOf("服务", "支付", "收藏", "朋友圈", "卡包", "表情", "设置", "Services", "Pay", "Favorites", "Moments", "Settings")
    private val ME_TAB_EXCLUSIVE_LANDMARKS = setOf("服务", "支付", "卡包", "表情", "设置", "Services", "Pay", "Settings")
    private val CHAT_INPUT_HINTS = setOf(
        "发送", "按住 说话", "可按住 说话", "可按住 转文字", "按住 转文字",
        "输入消息", "更多功能按钮", "Send", "Hold to Talk", "切换到按住说话", "切换到键盘",
    )
    private val SWITCH_OR_LOGIN_ACTIVITY_REGEX = Regex(
        "(?:^|\\.)(?:[A-Za-z0-9_]*SwitchAccount[A-Za-z0-9_]*|[A-Za-z0-9_]*Login[A-Za-z0-9_]*UI|MobileInputUI)$",
        RegexOption.IGNORE_CASE,
    )
    private val SWITCH_ACCOUNT_HEADINGS = setOf("轻触头像以切换账号", "轻触头像切换账号", "切换账号", "切换微信号")
    private val SWITCH_ACCOUNT_ACTIONS = setOf("添加账号", "换个账号", "退出登录", "登录其他账号", "取消", "切换账号")
    private val LOGIN_MODE_LABELS = setOf(
        "微信号/QQ号/邮箱登录",
        "用微信号/QQ号/邮箱登录",
        "手机号登录",
        "用手机号登录",
        "登录微信",
        "微信登录",
        "使用其他方式登录",
        "其他方式登录",
        "国家/地区",
    )
    private val LOGIN_ACTION_LABELS = setOf(
        "登录",
        "同意并登录",
        "下一步",
        "用微信号/QQ号/邮箱登录",
        "手机号登录",
        "用手机号登录",
        "微信登录",
        "重新登录",
        "找回密码",
    )
    private val LOGIN_INPUT_HINTS = listOf("手机号", "微信号", "QQ号", "邮箱", "密码", "验证码")
    private val PROFILE_ACTION_LANDMARKS = setOf(
        "发消息",
        "音视频通话",
        "朋友权限",
        "设置备注和标签",
        "添加到通讯录",
        "更多信息",
        "Messages",
        "Audio/Video Call",
        "Friend Permissions",
        "Set Remark and Tags",
        "Add to Contacts",
    )
    private val PROFILE_NON_TITLE_LABELS = setOf(
        "返回",
        "Navigate up",
        "Back",
        "更多",
        "个人资料",
        "朋友资料",
        "朋友圈",
        "来源",
        "地区",
        "个性签名",
        "女",
        "男",
    ) + PROFILE_ACTION_LANDMARKS
    private val WECHAT_ID_LABEL_PREFIX_REGEX = Regex("^(?:微信号|WeChat\\s*ID)\\s*[:：]?\\s*(.+)$", RegexOption.IGNORE_CASE)
    private val NICKNAME_LINE_REGEX = Regex("^(?:昵称|Nickname)\\s*[:：]\\s*(.+)$", RegexOption.IGNORE_CASE)
    private val NON_CHAT_HEADER_LABELS = setOf(
        "返回",
        "Navigate up",
        "Back",
        "更多功能按钮",
        "聊天信息",
        "更多",
        "语音",
        "按住 说话",
        "发送",
        "Send",
        "表情",
        "切换到按住说话",
        "切换到键盘",
        "微信",
        "WeChat",
    )
    private val TIME_HINT_REGEX = Regex("^(?:\\d{1,2}:\\d{2}|昨天|前天|星期[一二三四五六日天]|周[一二三四五六日天])$")
    internal val SEARCH_ALLOWED_SECTION_HEADERS = setOf("联系人", "Contacts")
    internal val SEARCH_GROUP_SECTION_HEADERS = setOf("群聊", "Group Chats", "Groups")
    internal val SEARCH_FORBIDDEN_SECTION_HEADERS = setOf(
        "群聊",
        "Group Chats",
        "Groups",
        "聊天记录",
        "Chat History",
        "公众号",
        "Official Accounts",
        "小程序",
        "Mini Programs",
        "视频号",
        "Channels",
        "朋友圈",
        "Moments",
        "搜一搜",
        "Search",
        "文章",
        "Articles",
        "文件",
        "Files",
        "收藏",
        "Favorites",
        "最常使用",
        "Top Hits",
        "更多搜索结果",
        "More Results",
        "其他结果",
        "Other Results",
        "更多联系人",
        "更多聊天记录",
        "功能",
        "服务",
        "音乐",
        "表情",
        "新闻",
        "问答",
        "看一看",
        "微信豆",
        "视频",
        "直播",
        "购物",
        "游戏",
    )
    private val SEARCH_HEADER_PATTERN = Regex("^(?:更多|其他|相关).*|.*(?:搜索)?结果$")
    private val SEARCH_CHAT_SPOOF_MARKER_REGEX = Regex("(?:相关聊天记录|聊天记录|包含\\s*[:：])")

    internal data class StrictSearchRowMatch(
        val titleNode: UiNodeSummary? = null,
        val idNode: UiNodeSummary? = null,
        val matchedName: String = "",
        val matchedWechatId: String = "",
        val ambiguous: Boolean = false,
        val mismatchWechatId: String = "",
        val blockedErrorCode: String = "",
    )

    const val TOUCHLINK_APP_PACKAGE = "com.touchlink.android"
    const val ONE_SHOT_OCR_CONSENT_ACTIVITY = "com.touchlink.android.wechat.OneShotOcrConsentActivity"

    private val SYSTEM_CONSENT_BLOCKED_MARKERS = listOf(
        "keyguard",
        "lockscreen",
        "bouncer",
        "recents",
        "notification",
        "shade",
        "volume",
        "power",
        "quicksetting",
        "qs_",
        "chooser",
        "resolver",
        "screenshot",
    )

    fun isWeChatPackage(pkg: String?): Boolean {
        val clean = pkg?.trim().orEmpty()
        return clean == WECHAT_PACKAGE || clean.startsWith("$WECHAT_PACKAGE:")
    }

    fun hasBlockedSystemConsentMarker(activity: String? = "", windowTitle: String? = ""): Boolean {
        val actLower = activity?.trim().orEmpty().lowercase()
        val titleLower = windowTitle?.trim().orEmpty().lowercase()
        return SYSTEM_CONSENT_BLOCKED_MARKERS.any { actLower.contains(it) || titleLower.contains(it) }
    }

    fun isTrustedOwnOcrConsentActivityWindow(
        pkg: String?,
        activity: String? = "",
        windowTitle: String? = "",
        windowId: Int = -1,
        expectedConsentWindowId: Int? = null,
        rootReadable: Boolean = true,
    ): Boolean {
        if (pkg?.trim() != TOUCHLINK_APP_PACKAGE) return false
        if (!rootReadable) return false
        if (hasWeChatOrCloneTitleHint(windowTitle)) return false
        if (expectedConsentWindowId == null || expectedConsentWindowId <= 0 || windowId != expectedConsentWindowId) {
            return false
        }
        val cleanAct = activity?.trim().orEmpty()
        if (cleanAct.isNotEmpty()) {
            return cleanAct == ONE_SHOT_OCR_CONSENT_ACTIVITY ||
                cleanAct == ".wechat.OneShotOcrConsentActivity"
        }
        return true
    }

    fun isTrustedSystemProjectionConsentWindow(
        pkg: String?,
        activity: String? = "",
        windowTitle: String? = "",
        projectionControlsPresent: Boolean = false,
    ): Boolean {
        val cleanPkg = pkg?.trim().orEmpty()
        if (cleanPkg != "com.android.systemui") return false
        val actLower = activity?.trim().orEmpty().lowercase()
        val titleLower = windowTitle?.trim().orEmpty().lowercase()
        if (SYSTEM_CONSENT_BLOCKED_MARKERS.any { actLower.contains(it) || titleLower.contains(it) }) {
            return false
        }
        if (projectionControlsPresent) {
            return true
        }
        val projectionActivityMarkers = listOf(
            "mediaprojection",
            "screencapture",
            "projectionpermission",
            "screencast",
        )
        if (projectionActivityMarkers.any { actLower.contains(it) }) {
            return true
        }
        // When passive probe cannot read activity name (activity=""), Android 14+'s single-app selector
        // uses window title "选择要分享的应用" (or English equivalent) rather than a "Dialog" title.
        val selectorTitleMarkers = listOf(
            "选择要分享",
            "選擇要分享",
            "select an app to share",
            "select app to share",
            "choose an app to share",
        )
        if (actLower.isEmpty() && selectorTitleMarkers.any { titleLower.contains(it) }) {
            return true
        }
        if (actLower.contains("dialog")) {
            val projectionTitleMarkers = listOf(
                "投屏",
                "录屏",
                "录制",
                "投射",
                "屏幕共享",
                "共享屏幕",
                "共享您的屏幕",
                "共享你的屏幕",
                "共享一个应用",
                "共享单个应用",
                "单个应用",
                "整个屏幕",
                "mediaprojection",
                "screen cast",
                "screencast",
                "record or cast",
                "cast your screen",
                "capture your screen",
                "share your screen",
            )
            return projectionTitleMarkers.any { titleLower.contains(it) }
        }
        return false
    }

    fun hasReadableUiNodes(nodes: List<UiNodeSummary>): Boolean =
        nodes.any { it.text.isNotBlank() || it.desc.isNotBlank() || it.hint.isNotBlank() }

    internal fun isEditableUiNode(node: UiNodeSummary): Boolean =
        node.flags.contains("editable") ||
            node.cls.substringAfterLast('.').equals("EditText", ignoreCase = true)

    internal fun findSearchEditNode(nodes: List<UiNodeSummary>): UiNodeSummary? =
        nodes.firstOrNull { n ->
            n.bounds.size == 4 &&
                n.bounds[1] <= 220 &&
                isEditableUiNode(n)
        }

    fun isSearchScreenNodes(nodes: List<UiNodeSummary>): Boolean {
        val hasBottomTabs = nodes.count { n ->
            n.bounds.size == 4 &&
                n.bounds[1] >= 860 &&
                !isEditableUiNode(n) &&
                (n.text.trim() in setOf("微信", "通讯录", "发现", "我") ||
                    n.desc.trim() in setOf("微信", "通讯录", "发现", "我"))
        } >= 2
        return !hasBottomTabs && findSearchEditNode(nodes) != null
    }

    fun hasNonHintEditableDraft(node: UiNodeSummary): Boolean {
        val isEditable = node.flags.contains("editable") ||
            node.cls.substringAfterLast('.').equals("EditText", ignoreCase = true)
        if (!isEditable) return false
        if (node.text.trim().isEmpty()) return false
        return node.flags.none { it.equals("showing_hint", ignoreCase = true) }
    }

    fun parsePairingCode(text: String?): String? {
        val match = PAIRING_CODE_REGEX.matchEntire(text.orEmpty()) ?: return null
        return match.groupValues[1].trim().uppercase()
    }

    fun hasCloneTitleMarker(title: String?): Boolean {
        val clean = title?.trim().orEmpty()
        if (clean.isEmpty()) return false
        return CLONE_TITLE_KEYWORDS.any { clean.contains(it, ignoreCase = true) }
    }

    fun hasWeChatOrCloneTitleHint(title: String?): Boolean {
        val clean = title?.trim().orEmpty()
        if (clean.isEmpty()) return false
        return hasCloneTitleMarker(clean) ||
            clean.contains("微信") ||
            clean.contains("WeChat", ignoreCase = true)
    }

    private fun isPrimaryWeChatOptionLabel(raw: String): Boolean {
        val clean = raw.trim()
        return clean.equals("微信", ignoreCase = true) || clean.equals("WeChat", ignoreCase = true)
    }

    private fun isCloneWeChatOptionLabel(raw: String): Boolean {
        val clean = raw.trim()
        if (clean.isEmpty()) return false
        return CLONE_APP_OPTION_REGEX.matches(clean)
    }

    fun isDualAppChooser(nodes: List<UiNodeSummary>): Boolean {
        if (nodes.isEmpty()) return false
        val hasChatUi = nodes.any { n ->
            val label = "${n.text} ${n.desc} ${n.hint}".trim()
            (n.flags.contains("editable") && n.bounds.size == 4 && n.bounds[1] >= 520) ||
                CHAT_INPUT_HINTS.any {
                    label == it || label.contains("按住 说话") || label.contains("可按住 转文字") ||
                        label.contains("按住 转文字") || label.contains("更多功能按钮")
                }
        }
        val hasMeExclusive = nodes.any { n ->
            n.text.trim() in ME_TAB_EXCLUSIVE_LANDMARKS || n.desc.trim() in ME_TAB_EXCLUSIVE_LANDMARKS
        }
        var hasExplicitChooserPrompt = false
        var hasDialogChooserPrompt = false
        var primaryAppNodeIdx = -1
        var cloneAppNodeIdx = -1
        for ((idx, n) in nodes.withIndex()) {
            val candidates = listOf(n.text.trim(), n.desc.trim()).filter { it.isNotEmpty() }
            if (candidates.isEmpty()) continue
            val isDialogOrPrompt = n.win == "dialog" || (!hasChatUi && !hasMeExclusive)
            for (c in candidates) {
                if (CHOOSER_EXPLICIT_PROMPTS.any { c.contains(it) }) {
                    hasExplicitChooserPrompt = true
                    if (n.win == "dialog") hasDialogChooserPrompt = true
                } else if (c.contains("选择要打开") && isDialogOrPrompt) {
                    hasExplicitChooserPrompt = true
                    if (n.win == "dialog") hasDialogChooserPrompt = true
                }
                if (primaryAppNodeIdx < 0 && isPrimaryWeChatOptionLabel(c)) {
                    primaryAppNodeIdx = idx
                }
                if (cloneAppNodeIdx < 0 && isCloneWeChatOptionLabel(c)) {
                    cloneAppNodeIdx = idx
                }
            }
        }
        if (hasChatUi && !hasDialogChooserPrompt && !(hasExplicitChooserPrompt && cloneAppNodeIdx >= 0)) {
            return false
        }
        if (hasExplicitChooserPrompt && (primaryAppNodeIdx >= 0 || cloneAppNodeIdx >= 0)) {
            return true
        }
        return primaryAppNodeIdx >= 0 && cloneAppNodeIdx >= 0 && primaryAppNodeIdx != cloneAppNodeIdx
    }

    private fun isUiControlNode(n: UiNodeSummary): Boolean {
        if (n.flags.contains("clickable") || n.flags.contains("editable")) return true
        val clsLower = n.cls.lowercase()
        return clsLower.endsWith("button") ||
            clsLower.endsWith("imagebutton") ||
            clsLower.endsWith("edittext") ||
            clsLower.contains("toolbar") ||
            clsLower.contains("tab")
    }

    private fun hasChatInputChrome(nodes: List<UiNodeSummary>): Boolean {
        return nodes.any { n ->
            if (n.bounds.size == 4 && n.flags.contains("editable") && n.bounds[1] >= 520) {
                return@any true
            }
            val text = n.text.trim()
            val desc = n.desc.trim()
            val hint = n.hint.trim()
            if (n.bounds.size == 4 && n.bounds[1] <= 160 && n.bounds[0] >= 750 &&
                (text == "聊天信息" || desc == "聊天信息")
            ) {
                return@any true
            }
            val inBottomArea = n.bounds.size != 4 || n.bounds[1] >= 520
            if (inBottomArea && (isUiControlNode(n) || n.bounds.size != 4 || n.bounds[1] >= 840)) {
                val labels = listOf(text, desc, hint).filter { it.isNotEmpty() }
                return@any labels.any { it in CHAT_INPUT_HINTS || it.contains("按住 说话") }
            }
            false
        }
    }

    fun isSwitchAccountOrLoginScreen(activity: String, nodes: List<UiNodeSummary>): Boolean {
        val act = activity.trim()
        if (act.isNotEmpty() && SWITCH_OR_LOGIN_ACTIVITY_REGEX.containsMatchIn(act)) {
            return true
        }
        if (nodes.isEmpty()) return false
        val hasChatUi = hasChatInputChrome(nodes)
        val candidateNodes = if (hasChatUi) {
            nodes.filter { it.win == "dialog" }
        } else {
            nodes
        }
        if (candidateNodes.isEmpty()) return false

        var hasSwitchHeading = false
        var hasCurrentUseBadge = false
        var hasSwitchAction = false
        var hasClickableAccountRow = false

        var loginModeHits = 0
        var hasLoginInput = false
        var hasLoginAction = false

        for (n in candidateNodes) {
            val text = n.text.trim()
            val desc = n.desc.trim()
            val hint = n.hint.trim()
            val resLower = n.res.lowercase()
            val clsLower = n.cls.lowercase()
            val isControl = isUiControlNode(n) || n.win == "dialog"

            val labelCandidates = listOf(text, desc).filter { it.isNotEmpty() }
            if (labelCandidates.any { it in SWITCH_ACCOUNT_HEADINGS }) {
                hasSwitchHeading = true
            }
            if (labelCandidates.any { it == "当前使用" }) {
                hasCurrentUseBadge = true
            }
            if ((isControl || resLower.contains("switch_account")) &&
                labelCandidates.any { it in SWITCH_ACCOUNT_ACTIONS }
            ) {
                hasSwitchAction = true
            }
            if ((n.flags.contains("clickable") || clsLower.endsWith("linearlayout") || clsLower.endsWith("relativelayout")) &&
                labelCandidates.any { WECHAT_ID_VALUE_REGEX.matches(it) || WECHAT_ID_INLINE_REGEX.matches(it) }
            ) {
                hasClickableAccountRow = true
            }

            if (labelCandidates.any { it in LOGIN_MODE_LABELS }) {
                loginModeHits++
            }
            val isEditable = n.flags.contains("editable") || clsLower.endsWith("edittext")
            if (isEditable && (n.bounds.size != 4 || n.bounds[1] < 800)) {
                val fieldText = "$text $desc $hint $resLower"
                if (LOGIN_INPUT_HINTS.any { fieldText.contains(it) } ||
                    resLower.contains("login") ||
                    resLower.contains("pwd") ||
                    resLower.contains("password") ||
                    resLower.contains("mobile") ||
                    resLower.contains("phone") ||
                    resLower.contains("account")
                ) {
                    hasLoginInput = true
                }
            }
            if (isControl && labelCandidates.any { it in LOGIN_ACTION_LABELS }) {
                hasLoginAction = true
            }
        }

        val isSwitchUi = (hasSwitchHeading && (hasCurrentUseBadge || hasSwitchAction || hasClickableAccountRow)) ||
            (hasCurrentUseBadge && hasSwitchAction)
        val isLoginUi = (loginModeHits >= 1 && (hasLoginInput || hasLoginAction || loginModeHits >= 2)) ||
            (hasLoginInput && hasLoginAction)
        return isSwitchUi || isLoginUi
    }

    fun isGroupChatTitle(title: String?): Boolean {
        val clean = title?.trim().orEmpty()
        if (clean.isEmpty()) return false
        return GROUP_COUNT_REGEX.matches(clean)
    }

    fun detectInAppAccount(
        pkg: String,
        activity: String,
        nodes: List<UiNodeSummary>,
        expectedWechatId: String,
    ): InAppAccountCheckResult {
        if (!isWeChatPackage(pkg)) {
            return InAppAccountCheckResult(InAppAccountStatus.NOT_APPLICABLE)
        }
        if (isSwitchAccountOrLoginScreen(activity, nodes)) {
            return InAppAccountCheckResult(
                status = InAppAccountStatus.SWITCH_UI_ACTIVE,
                errorCode = "IN_APP_ACCOUNT_SWITCH_UI",
                reasonZh = "检测到微信处于切换账号或登录界面，历史账号核验已立即失效",
            )
        }

        val hasChatUi = hasChatInputChrome(nodes)
        val hasProfileActions = nodes.any { n ->
            val txt = n.text.trim()
            val desc = n.desc.trim()
            txt in PROFILE_ACTION_LANDMARKS || desc in PROFILE_ACTION_LANDMARKS
        }
        fun isMeTabLandmarkNode(n: UiNodeSummary, candidates: Set<String>): Boolean {
            val txt = n.text.trim()
            val desc = n.desc.trim()
            if (txt !in candidates && desc !in candidates) return false
            if (n.flags.contains("editable")) return false
            if (n.bounds.size == 4 &&
                !isUiControlNode(n) &&
                n.bounds[1] in 148..859 &&
                n.bounds[0] >= 135 &&
                n.bounds[2] <= 855
            ) {
                return false
            }
            return true
        }
        val hasRightSelfBubble = nodes.any { n ->
            if (n.bounds.size != 4 || isUiControlNode(n)) return@any false
            if (n.bounds[1] !in 148..859) return@any false
            val txt = n.text.trim()
            if (txt.isEmpty() || txt in ME_TAB_LANDMARKS) return@any false
            val x1 = n.bounds[0].coerceIn(0, 1000)
            val x2 = n.bounds[2].coerceIn(0, 1000)
            val marginRight = 1000 - x2
            marginRight <= 235 && x1 >= marginRight + 45 && x1 >= 145
        }
        val hasMeExclusive = nodes.any { isMeTabLandmarkNode(it, ME_TAB_EXCLUSIVE_LANDMARKS) }
        val landmarkHits = nodes.count { isMeTabLandmarkNode(it, ME_TAB_LANDMARKS) }
        val isMeTab = !hasChatUi && !hasProfileActions && !hasRightSelfBubble && hasMeExclusive && landmarkHits >= 2
        if (!isMeTab) {
            return InAppAccountCheckResult(
                status = InAppAccountStatus.UNOBSERVABLE,
                isMeTab = false,
                reasonZh = "当前微信页面非「我」标签页（未显示可核验微信号）",
            )
        }

        var observedId = ""
        var labelNodeY: Int? = null
        for (n in nodes) {
            if (n.flags.contains("editable")) continue
            if (n.bounds.size == 4 && n.bounds[1] > 460) continue
            val candidate = n.text.trim().ifEmpty { n.desc.trim() }
            if (candidate.isEmpty()) continue
            val inlineMatch = WECHAT_ID_INLINE_REGEX.matchEntire(candidate)
            if (inlineMatch != null) {
                observedId = inlineMatch.groupValues[1].trim()
                labelNodeY = n.bounds[1]
                break
            }
            if (candidate == "微信号" || candidate == "微信号：" || candidate.equals("WeChat ID", ignoreCase = true)) {
                labelNodeY = n.bounds[1]
            }
        }
        if (observedId.isEmpty() && labelNodeY != null) {
            for (n in nodes) {
                if (n.bounds[1] > 460) continue
                if (abs(n.bounds[1] - labelNodeY) > 65) continue
                val t = n.text.trim()
                if (t != "微信号" && t != "微信号：" && WECHAT_ID_VALUE_REGEX.matches(t)) {
                    observedId = t
                    break
                }
            }
        }

        if (observedId.isEmpty()) {
            return InAppAccountCheckResult(
                status = InAppAccountStatus.UNOBSERVABLE,
                isMeTab = true,
                reasonZh = "虽在微信「我」页面，但未提取到合法微信号字段",
            )
        }

        val nickname = nodes
            .filter { n ->
                n.bounds[1] in 60..320 &&
                    n.text.isNotBlank() &&
                    !n.text.contains("微信号") &&
                    n.text != observedId &&
                    !n.text.contains("状态") &&
                    n.text.trim() !in ME_TAB_LANDMARKS
            }
            .minByOrNull { it.bounds[1] }
            ?.text
            ?.trim()
            .orEmpty()

        val expected = expectedWechatId.trim()
        if (expected.isEmpty()) {
            return InAppAccountCheckResult(
                status = InAppAccountStatus.UNCONFIGURED_EXPECTED_ID,
                observedWechatId = observedId,
                observedNickname = nickname,
                isMeTab = true,
                errorCode = "WECHAT_ID_UNCONFIGURED",
                reasonZh = "未配置绑定客服微信号（仅凭昵称不可核验身份）",
            )
        }

        if (observedId != expected) {
            return InAppAccountCheckResult(
                status = InAppAccountStatus.SWITCHED,
                observedWechatId = observedId,
                observedNickname = nickname,
                isMeTab = true,
                errorCode = "IN_APP_ACCOUNT_SWITCHED",
                reasonZh = "检测到微信应用内已切换账号（当前=$observedId，绑定=$expected），已阻断操作",
            )
        }

        return InAppAccountCheckResult(
            status = InAppAccountStatus.MATCHED,
            observedWechatId = observedId,
            observedNickname = nickname,
            isMeTab = true,
        )
    }

    fun detectDuplicateContacts(nodes: List<UiNodeSummary>, targetName: String): DuplicateContactResult {
        val target = targetName.trim()
        if (target.isEmpty() || nodes.isEmpty()) {
            return DuplicateContactResult(ambiguous = false, matchCount = 0, targetName = target)
        }

        val isSearchOrListScreen = nodes.any { n ->
            (n.flags.contains("editable") && n.bounds[1] <= 180) ||
                n.text.trim() in setOf("联系人", "最常使用", "聊天记录", "通讯录", "发起群聊")
        }
        if (!isSearchOrListScreen) {
            return DuplicateContactResult(ambiguous = false, matchCount = 0, targetName = target)
        }

        val nonContactContentHeaders = setOf(
            "聊天记录",
            "Chat History",
            "公众号",
            "Official Accounts",
            "小程序",
            "Mini Programs",
            "视频号",
            "Channels",
            "朋友圈",
            "Moments",
            "搜一搜",
            "文章",
            "Articles",
            "文件",
            "Files",
            "收藏",
            "Favorites",
            "更多搜索结果",
            "More Results",
            "其他结果",
            "Other Results",
            "更多聊天记录",
        )
        val isSearchScreen = isSearchScreenNodes(nodes)
        val sectionHeaders = if (isSearchScreen) {
            nodes.filter { h ->
                h.bounds.size == 4 &&
                    !isEditableUiNode(h) &&
                    h.bounds[1] in 120..899 &&
                    nodeDisplayLabel(h).let { lbl ->
                        lbl in SEARCH_ALLOWED_SECTION_HEADERS ||
                            lbl in SEARCH_FORBIDDEN_SECTION_HEADERS ||
                            SEARCH_HEADER_PATTERN.matches(lbl)
                    }
            }
        } else {
            emptyList()
        }

        val rowCentersY = mutableListOf<Int>()
        for (n in nodes) {
            if (n.flags.contains("editable")) continue
            if (n.bounds.size != 4 || n.bounds[1] <= 140 || n.bounds[3] >= 930) continue
            val t = n.text.trim()
            val d = n.desc.trim()
            if (t == target || d == target) {
                if (isSearchScreen && sectionHeaders.isNotEmpty()) {
                    val nearestHeader = sectionHeaders
                        .filter { it.bounds[3] <= n.bounds[1] + 6 }
                        .maxByOrNull { it.bounds[3] }
                    val headerLabel = nearestHeader?.let { nodeDisplayLabel(it) }.orEmpty()
                    if (headerLabel in nonContactContentHeaders || SEARCH_HEADER_PATTERN.matches(headerLabel)) {
                        continue
                    }
                }
                val cy = (n.bounds[1] + n.bounds[3]) / 2
                if (rowCentersY.none { abs(it - cy) <= 22 }) {
                    rowCentersY.add(cy)
                }
            }
        }
        return if (rowCentersY.size >= 2) {
            DuplicateContactResult(
                ambiguous = true,
                matchCount = rowCentersY.size,
                targetName = target,
                errorCode = "AMBIGUOUS_CONTACT_NAME",
                reasonZh = "当前搜索/联系人列表存在 ${rowCentersY.size} 个同名联系人「$target」，缺少稳定联系人 ID，已阻断自动点击或代发",
            )
        } else {
            DuplicateContactResult(ambiguous = false, matchCount = rowCentersY.size, targetName = target)
        }
    }

    private val TRAILING_GENDER_OR_ICON_GLITCH_REGEX = Regex("[\\s&＆♀♂⚤⚧⚥]+$")

    fun normalizeContactTitle(raw: String?): String {
        val collapsed = raw.orEmpty().trim().replace(Regex("\\s+"), " ").lowercase()
        return collapsed.replace(TRAILING_GENDER_OR_ICON_GLITCH_REGEX, "").trim()
    }

    fun titlesMatch(a: String?, b: String?): Boolean {
        val na = normalizeContactTitle(a)
        val nb = normalizeContactTitle(b)
        return na.isNotEmpty() && na == nb
    }

    fun isValidFullWechatId(raw: String?): Boolean {
        val clean = raw.orEmpty().trim()
        if (clean.isEmpty()) return false
        if (clean.contains("*") || clean.contains("...") || clean.contains("…")) return false
        if (clean in setOf("未设置", "暂无", "None")) return false
        return WECHAT_ID_VALUE_REGEX.matches(clean)
    }

    fun detectPrivateChatState(
        pkg: String,
        activity: String,
        nodes: List<UiNodeSummary>,
    ): PrivateChatAnchorResult {
        if (!isWeChatPackage(pkg) || nodes.isEmpty()) {
            return PrivateChatAnchorResult(
                isPrivateChat = false,
                errorCode = if (nodes.isEmpty()) "A11Y_NODES_EMPTY" else "NOT_IN_WECHAT",
                reasonZh = if (nodes.isEmpty()) "当前微信窗口无障碍节点为空，无法核对私聊窗口" else "当前前台不是微信窗口",
            )
        }
        if (isDualAppChooser(nodes) || isSwitchAccountOrLoginScreen(activity, nodes)) {
            return PrivateChatAnchorResult(
                isPrivateChat = false,
                errorCode = "WECHAT_CONTEXT_INVALID",
                reasonZh = "当前处于双开选择或切号界面，非私聊窗口",
            )
        }

        val bottomTabCount = nodes.count { n ->
            n.bounds.size == 4 && n.bounds[1] >= 860 && n.text.trim() in setOf("微信", "通讯录", "发现", "我")
        }
        if (bottomTabCount >= 2) {
            return PrivateChatAnchorResult(
                isPrivateChat = false,
                errorCode = "NOT_IN_PRIVATE_CHAT",
                reasonZh = "当前位于微信主页底栏而非私聊窗口，请打开目标联系人私聊",
            )
        }

        val hasChatChrome = nodes.any { n ->
            val label = "${n.text} ${n.desc} ${n.hint}".trim()
            (n.flags.contains("editable") && n.bounds.size == 4 && n.bounds[1] >= 520) ||
                CHAT_INPUT_HINTS.any { label == it || label.contains("按住 说话") || label.contains("更多功能按钮") }
        }
        if (!hasChatChrome) {
            return PrivateChatAnchorResult(
                isPrivateChat = false,
                errorCode = "NOT_IN_PRIVATE_CHAT",
                reasonZh = "未检测到聊天输入栏，当前不是私聊窗口",
            )
        }

        val headerCandidates = nodes.filter { n ->
            if (n.bounds.size != 4) return@filter false
            val txt = n.text.trim()
            val cy = (n.bounds[1] + n.bounds[3]) / 2
            val cx = (n.bounds[0] + n.bounds[2]) / 2
            txt.isNotEmpty() && cy in 25..148 && cx in 100..875 &&
                !WeChatChatBackfillVerifier.isTopLeftBackUnreadBadge(txt, cx) &&
                txt !in NON_CHAT_HEADER_LABELS && !TIME_HINT_REGEX.matches(txt)
        }.sortedWith(
            compareBy<UiNodeSummary> { kotlin.math.abs(((it.bounds[0] + it.bounds[2]) / 2) - 500) / 160 }
                .thenBy { it.bounds[1] }
        )

        if (headerCandidates.isEmpty()) {
            return PrivateChatAnchorResult(
                isPrivateChat = false,
                errorCode = "CHAT_HEADER_MISSING",
                reasonZh = "未读取到私聊顶部对方标题",
            )
        }

        val groupHitTitle = WeChatChatBackfillVerifier.detectGroupChatInA11yNodes(nodes, headerCandidates)
        if (groupHitTitle != null) {
            val shown = groupHitTitle.ifBlank { headerCandidates.first().text.trim() }
            return PrivateChatAnchorResult(
                isPrivateChat = false,
                chatTitle = shown,
                isGroup = true,
                errorCode = "GROUP_CHAT_FORBIDDEN",
                reasonZh = "检测到群聊「$shown」，仅支持单人私聊核验",
            )
        }

        val chatTitle = headerCandidates.first().text.trim()
        val inboundTexts = mutableListOf<String>()
        var observedPairingCode = ""
        for (n in nodes) {
            if (n.bounds.size != 4) continue
            if (n.flags.contains("editable")) continue
            val y1 = n.bounds[1]
            val y2 = n.bounds[3]
            if (y1 < 148 || y2 > 870) continue
            val x1 = n.bounds[0].coerceIn(0, 1000)
            val x2 = n.bounds[2].coerceIn(0, 1000)
            val marginLeft = x1
            val marginRight = 1000 - x2
            val isLeftInbound = marginLeft <= 235 && marginRight >= marginLeft + 45 && x2 <= 855
            if (!isLeftInbound) continue
            val txt = n.text.trim()
            if (txt.isEmpty()) continue
            val clsLower = n.cls.lowercase()
            val isControl = n.flags.contains("editable") ||
                clsLower.endsWith("button") ||
                clsLower.endsWith("imagebutton") ||
                clsLower.endsWith("imageview") ||
                clsLower.endsWith("edittext") ||
                clsLower.contains("tab") ||
                clsLower.contains("toolbar")
            if (isControl && txt in NON_CHAT_HEADER_LABELS) continue
            inboundTexts.add(txt)
            val code = parsePairingCode(txt)
            if (code != null) {
                observedPairingCode = code
            }
        }

        return PrivateChatAnchorResult(
            isPrivateChat = true,
            chatTitle = chatTitle,
            isGroup = false,
            inboundTexts = inboundTexts,
            inboundPairingCode = observedPairingCode,
        )
    }

    fun detectContactProfilePage(
        pkg: String,
        activity: String,
        nodes: List<UiNodeSummary>,
        ownWechatId: String,
    ): ContactProfileCheckResult {
        if (!isWeChatPackage(pkg) || nodes.isEmpty()) {
            return ContactProfileCheckResult(
                found = false,
                errorCode = if (nodes.isEmpty()) "A11Y_NODES_EMPTY" else "NOT_IN_WECHAT",
                reasonZh = if (nodes.isEmpty()) "无障碍节点为空，无法读取联系人个人资料页" else "当前不在微信界面",
            )
        }
        if (isDualAppChooser(nodes) || isSwitchAccountOrLoginScreen(activity, nodes)) {
            return ContactProfileCheckResult(
                found = false,
                errorCode = "WECHAT_CONTEXT_INVALID",
                reasonZh = "当前处于双开选择或切号界面，禁止核验联系人资料",
            )
        }

        val hasMeExclusive = nodes.any { n ->
            n.text.trim() in ME_TAB_EXCLUSIVE_LANDMARKS || n.desc.trim() in ME_TAB_EXCLUSIVE_LANDMARKS
        }
        if (hasMeExclusive) {
            return ContactProfileCheckResult(
                found = false,
                errorCode = "NOT_CONTACT_PROFILE_PAGE",
                reasonZh = "当前位于「我」页面而非联系人个人资料页，请打开对方聊天资料页",
            )
        }

        if (hasChatInputChrome(nodes)) {
            return ContactProfileCheckResult(
                found = false,
                errorCode = "NOT_CONTACT_PROFILE_PAGE",
                reasonZh = "当前位于聊天窗口，请点击对方头像或右上角进入个人资料页（可见微信号）",
            )
        }

        val hasProfileLandmark = nodes.any { n ->
            val t = n.text.trim()
            val d = n.desc.trim()
            t in PROFILE_ACTION_LANDMARKS || d in PROFILE_ACTION_LANDMARKS
        }
        if (!hasProfileLandmark) {
            return ContactProfileCheckResult(
                found = false,
                errorCode = "NOT_CONTACT_PROFILE_PAGE",
                reasonZh = "未检测到微信联系人个人资料页特征（发消息/朋友权限/设置备注等）",
            )
        }

        var sawWechatLabel = false
        var incompleteWechatId = false
        var extractedId = ""
        var labelRowY: Int? = null
        var labelRightX = 0
        var extractedNickname = ""

        for (n in nodes) {
            if (n.bounds.size != 4) continue
            val candidate = n.text.trim().ifEmpty { n.desc.trim() }
            if (candidate.isEmpty()) continue

            val nickMatch = NICKNAME_LINE_REGEX.matchEntire(candidate)
            if (nickMatch != null && extractedNickname.isEmpty()) {
                extractedNickname = nickMatch.groupValues[1].trim()
            }

            if (n.bounds[1] > 760) continue

            val inlineMatch = WECHAT_ID_LABEL_PREFIX_REGEX.matchEntire(candidate)
            if (inlineMatch != null) {
                sawWechatLabel = true
                val rhs = inlineMatch.groupValues[1].trim()
                if (isValidFullWechatId(rhs)) {
                    extractedId = rhs
                    break
                } else {
                    incompleteWechatId = true
                    labelRowY = (n.bounds[1] + n.bounds[3]) / 2
                    labelRightX = n.bounds[0]
                }
            } else if (candidate == "微信号" || candidate == "微信号：" || candidate.equals("WeChat ID", ignoreCase = true)) {
                sawWechatLabel = true
                labelRowY = (n.bounds[1] + n.bounds[3]) / 2
                labelRightX = n.bounds[0]
            }
        }

        if (extractedId.isEmpty() && labelRowY != null) {
            for (n in nodes) {
                if (n.bounds.size != 4 || n.bounds[1] > 760) continue
                val cy = (n.bounds[1] + n.bounds[3]) / 2
                if (abs(cy - labelRowY) > 65) continue
                if (n.bounds[0] < labelRightX) continue
                val t = n.text.trim().ifEmpty { n.desc.trim() }
                if (t.isEmpty() || t == "微信号" || t == "微信号：" || t.equals("WeChat ID", ignoreCase = true)) continue
                if (isValidFullWechatId(t)) {
                    extractedId = t
                    break
                } else {
                    incompleteWechatId = true
                }
            }
        }

        if (!sawWechatLabel) {
            return ContactProfileCheckResult(
                found = false,
                errorCode = "CONTACT_WECHAT_ID_LABEL_MISSING",
                reasonZh = "资料页未显示「微信号」标签（严禁以昵称或备注代替稳定身份）",
            )
        }

        if (extractedId.isEmpty()) {
            return ContactProfileCheckResult(
                found = false,
                errorCode = if (incompleteWechatId) "CONTACT_WECHAT_ID_INCOMPLETE" else "CONTACT_WECHAT_ID_UNOBSERVABLE",
                reasonZh = "检测到「微信号」标签但号码不完整、被遮挡或未公开，保持未验证状态",
            )
        }

        val ownClean = ownWechatId.trim()
        if (ownClean.isNotEmpty() && extractedId == ownClean) {
            return ContactProfileCheckResult(
                found = false,
                wechatId = extractedId,
                isOwnAccount = true,
                errorCode = "CONTACT_IS_SELF_ACCOUNT",
                reasonZh = "当前资料页微信号（$extractedId）为客服自身账号，不可作为对方联系人证据",
            )
        }

        val displayTitle = nodes
            .filter { n ->
                if (n.bounds.size != 4) return@filter false
                val t = n.text.trim()
                t.isNotEmpty() &&
                    n.bounds[1] in 60..460 &&
                    t !in PROFILE_NON_TITLE_LABELS &&
                    t != extractedId &&
                    !t.startsWith("微信号") &&
                    !t.startsWith("WeChat ID", ignoreCase = true) &&
                    !t.startsWith("昵称") &&
                    !t.startsWith("地区")
            }
            .minByOrNull { it.bounds[1] }
            ?.text
            ?.trim()
            .orEmpty()

        if (displayTitle.isEmpty()) {
            return ContactProfileCheckResult(
                found = false,
                wechatId = extractedId,
                errorCode = "CONTACT_DISPLAY_NAME_MISSING",
                reasonZh = "资料页缺少可见联系人名称，无法与私聊窗口核对一致",
            )
        }

        return ContactProfileCheckResult(
            found = true,
            wechatId = extractedId,
            displayTitle = displayTitle,
            nickname = extractedNickname,
        )
    }

    private fun nodeDisplayLabel(node: UiNodeSummary): String =
        node.text.trim().ifEmpty { node.desc.trim() }

    private fun isSearchTitleCandidateCompatible(
        titleNode: UiNodeSummary,
        idNode: UiNodeSummary,
    ): Boolean {
        if (titleNode === idNode || titleNode.bounds.size != 4 || idNode.bounds.size != 4) return false
        if (isEditableUiNode(titleNode)) return false
        if (titleNode.cls.contains("Image", ignoreCase = true) && titleNode.text.isBlank()) return false
        val rawTitle = nodeDisplayLabel(titleNode)
        if (rawTitle.isEmpty()) return false
        if (titleNode.text.isBlank() && rawTitle.endsWith("头像")) return false
        if (WECHAT_ID_LABEL_PREFIX_REGEX.matchEntire(rawTitle) != null) return false
        if (rawTitle in SEARCH_ALLOWED_SECTION_HEADERS ||
            rawTitle in SEARCH_FORBIDDEN_SECTION_HEADERS ||
            SEARCH_HEADER_PATTERN.matches(rawTitle) ||
            TIME_HINT_REGEX.matches(rawTitle) ||
            SEARCH_CHAT_SPOOF_MARKER_REGEX.containsMatchIn(rawTitle)
        ) {
            return false
        }

        val tCy = (titleNode.bounds[1] + titleNode.bounds[3]) / 2
        val idCy = (idNode.bounds[1] + idNode.bounds[3]) / 2
        val stackedSameRow = titleNode.bounds[1] <= idNode.bounds[1] &&
            tCy < idCy &&
            (idNode.bounds[1] - titleNode.bounds[3]) in -12..55 &&
            (idCy - tCy) in 10..95 &&
            minOf(titleNode.bounds[2], idNode.bounds[2]) > maxOf(titleNode.bounds[0], idNode.bounds[0]) &&
            abs(titleNode.bounds[0] - idNode.bounds[0]) <= 120
        val inlineSameRow = abs(tCy - idCy) <= 18 &&
            titleNode.bounds[2] <= idNode.bounds[0] + 24 &&
            (idNode.bounds[0] - titleNode.bounds[2]) in -24..120
        return stackedSameRow || inlineSameRow
    }

    private fun hasInterveningOrChatSpoofNodeInRow(
        nodes: List<UiNodeSummary>,
        titleNode: UiNodeSummary,
        idNode: UiNodeSummary,
    ): Boolean {
        val rowTop = minOf(titleNode.bounds[1], idNode.bounds[1])
        val rowBottom = maxOf(titleNode.bounds[3], idNode.bounds[3])
        for (n in nodes) {
            if (n === titleNode || n === idNode || n.bounds.size != 4 || isEditableUiNode(n)) continue
            val label = nodeDisplayLabel(n)
            if (label.isEmpty()) continue
            if (n.cls.contains("Image", ignoreCase = true) && n.text.isBlank()) continue
            val cy = (n.bounds[1] + n.bounds[3]) / 2
            if (cy in (rowTop - 6)..(rowBottom + 6)) {
                if (label in SEARCH_ALLOWED_SECTION_HEADERS ||
                    label in SEARCH_FORBIDDEN_SECTION_HEADERS ||
                    SEARCH_HEADER_PATTERN.matches(label) ||
                    WECHAT_ID_LABEL_PREFIX_REGEX.matchEntire(label) != null ||
                    SEARCH_CHAT_SPOOF_MARKER_REGEX.containsMatchIn(label) ||
                    TIME_HINT_REGEX.matches(label)
                ) {
                    return true
                }
                if (cy in (titleNode.bounds[3] - 4)..(idNode.bounds[1] + 4)) {
                    return true
                }
            }
            if (n.bounds[1] in idNode.bounds[3]..(idNode.bounds[3] + 55) &&
                label !in SEARCH_FORBIDDEN_SECTION_HEADERS &&
                label !in SEARCH_ALLOWED_SECTION_HEADERS &&
                !SEARCH_HEADER_PATTERN.matches(label) &&
                minOf(n.bounds[2], idNode.bounds[2]) > maxOf(n.bounds[0], idNode.bounds[0]) &&
                abs(n.bounds[0] - idNode.bounds[0]) <= 120 &&
                SEARCH_CHAT_SPOOF_MARKER_REGEX.containsMatchIn(label)
            ) {
                return true
            }
        }
        return false
    }

    private fun validateExplicitContactsSection(
        nodes: List<UiNodeSummary>,
        searchFloorY: Int,
        titleNode: UiNodeSummary,
        idNode: UiNodeSummary,
    ): String {
        val rowTopY = minOf(titleNode.bounds[1], idNode.bounds[1])
        val headerCandidates = nodes.filter { n ->
            if (n.bounds.size != 4 || isEditableUiNode(n)) return@filter false
            if (n.bounds[1] < searchFloorY - 5 || n.bounds[3] > rowTopY + 6) return@filter false
            nodeDisplayLabel(n) in SEARCH_ALLOWED_SECTION_HEADERS
        }
        val nearestGroupHeader = nodes
            .filter { n ->
                n.bounds.size == 4 &&
                    !isEditableUiNode(n) &&
                    n.bounds[1] >= searchFloorY - 5 &&
                    n.bounds[3] <= rowTopY + 6 &&
                    nodeDisplayLabel(n) in SEARCH_GROUP_SECTION_HEADERS
            }
            .maxByOrNull { it.bounds[3] }
        val allowedHeader = headerCandidates.maxByOrNull { it.bounds[3] }
        if (allowedHeader == null) {
            return if (nearestGroupHeader != null) "GROUP_CHAT_FORBIDDEN" else "SEARCH_ROW_NOT_FOUND"
        }
        if (nearestGroupHeader != null && nearestGroupHeader.bounds[3] > allowedHeader.bounds[3]) {
            return "GROUP_CHAT_FORBIDDEN"
        }

        val betweenNodes = nodes.filter { n ->
            n !== allowedHeader &&
                n !== titleNode &&
                n !== idNode &&
                n.bounds.size == 4 &&
                !isEditableUiNode(n) &&
                n.bounds[1] >= allowedHeader.bounds[3] - 6 &&
                n.bounds[3] <= rowTopY + 6
        }
        for (n in betweenNodes) {
            val label = nodeDisplayLabel(n)
            if (label.isEmpty()) continue
            if (n.cls.contains("Image", ignoreCase = true) && n.text.isBlank()) continue
            if (label in SEARCH_GROUP_SECTION_HEADERS) return "GROUP_CHAT_FORBIDDEN"
            if (label in SEARCH_FORBIDDEN_SECTION_HEADERS || SEARCH_HEADER_PATTERN.matches(label)) {
                return "SEARCH_ROW_NOT_FOUND"
            }
            if (WECHAT_ID_LABEL_PREFIX_REGEX.matchEntire(label) != null) continue
            val pairedWechatIdBelow = nodes.any { other ->
                other !== n &&
                    other.bounds.size == 4 &&
                    !isEditableUiNode(other) &&
                    other.bounds[3] <= rowTopY + 6 &&
                    WECHAT_ID_LABEL_PREFIX_REGEX.matchEntire(nodeDisplayLabel(other)) != null &&
                    isSearchTitleCandidateCompatible(n, other)
            }
            if (pairedWechatIdBelow) continue
            val looksLikeContactRowItem = n.flags.contains("clickable") &&
                n.bounds[0] > allowedHeader.bounds[0] + 40 &&
                n.bounds[0] >= titleNode.bounds[0] - 30
            if (!looksLikeContactRowItem) {
                return "SEARCH_ROW_NOT_FOUND"
            }
        }
        return ""
    }

    internal fun resolveStrictContactSearchRow(
        nodes: List<UiNodeSummary>,
        expectedWechatId: String,
    ): StrictSearchRowMatch {
        val targetId = expectedWechatId.trim()
        if (targetId.isEmpty() || nodes.isEmpty() || !isSearchScreenNodes(nodes)) {
            return StrictSearchRowMatch()
        }
        val searchEdit = findSearchEditNode(nodes)
        val searchFloorY = maxOf(120, searchEdit?.bounds?.getOrNull(3) ?: 140)
        val matchedIdNodes = mutableListOf<UiNodeSummary>()
        var mismatchId = ""
        for (n in nodes) {
            if (n.bounds.size != 4 || isEditableUiNode(n)) continue
            if (n.bounds[1] < searchFloorY || n.bounds[3] >= 900) continue
            val candidate = nodeDisplayLabel(n)
            if (candidate.isEmpty()) continue
            val m = WECHAT_ID_LABEL_PREFIX_REGEX.matchEntire(candidate) ?: continue
            val foundId = m.groupValues[1].trim()
            if (foundId == targetId) {
                val cy = (n.bounds[1] + n.bounds[3]) / 2
                if (matchedIdNodes.none { abs((it.bounds[1] + it.bounds[3]) / 2 - cy) <= 22 }) {
                    matchedIdNodes.add(n)
                }
            } else if (isValidFullWechatId(foundId)) {
                mismatchId = foundId
            }
        }

        if (matchedIdNodes.size > 1) {
            return StrictSearchRowMatch(ambiguous = true, blockedErrorCode = "AMBIGUOUS_CONTACT_NAME")
        }
        val idNode = matchedIdNodes.singleOrNull()
            ?: return StrictSearchRowMatch(mismatchWechatId = mismatchId)

        val titleCandidates = nodes.filter { n ->
            n.bounds.size == 4 &&
                n.bounds[1] >= searchFloorY &&
                n.bounds[3] < 900 &&
                isSearchTitleCandidateCompatible(n, idNode)
        }
        if (titleCandidates.isEmpty()) {
            return StrictSearchRowMatch(blockedErrorCode = "SEARCH_ROW_NOT_FOUND")
        }
        val distinctTitleYs = mutableListOf<Int>()
        for (c in titleCandidates) {
            val cy = (c.bounds[1] + c.bounds[3]) / 2
            if (distinctTitleYs.none { abs(it - cy) <= 22 }) {
                distinctTitleYs.add(cy)
            }
        }
        if (distinctTitleYs.size > 1) {
            return StrictSearchRowMatch(ambiguous = true, blockedErrorCode = "AMBIGUOUS_CONTACT_NAME")
        }
        val titleNode = titleCandidates.firstOrNull { it.flags.contains("clickable") } ?: titleCandidates.first()
        if (hasInterveningOrChatSpoofNodeInRow(nodes, titleNode, idNode)) {
            return StrictSearchRowMatch(blockedErrorCode = "SEARCH_ROW_NOT_FOUND")
        }
        val sectionErr = validateExplicitContactsSection(nodes, searchFloorY, titleNode, idNode)
        if (sectionErr.isNotEmpty()) {
            return StrictSearchRowMatch(blockedErrorCode = sectionErr)
        }
        return StrictSearchRowMatch(
            titleNode = titleNode,
            idNode = idNode,
            matchedName = nodeDisplayLabel(titleNode),
            matchedWechatId = targetId,
        )
    }

    fun detectSearchResultForWechatId(
        nodes: List<UiNodeSummary>,
        expectedWechatId: String,
    ): SearchContactMatchResult {
        val strict = resolveStrictContactSearchRow(nodes, expectedWechatId)
        if (strict.ambiguous) {
            return SearchContactMatchResult(ambiguous = true)
        }
        if (strict.titleNode != null && strict.idNode != null && strict.matchedWechatId.isNotEmpty()) {
            return SearchContactMatchResult(
                matchedName = strict.matchedName,
                matchedWechatId = strict.matchedWechatId,
                ambiguous = false,
            )
        }
        return SearchContactMatchResult(mismatchWechatId = strict.mismatchWechatId)
    }
}
