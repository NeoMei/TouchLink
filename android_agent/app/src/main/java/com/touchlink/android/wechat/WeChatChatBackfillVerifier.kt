package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import kotlin.math.abs

data class OcrLineBlock(
    val text: String,
    val boundsNorm: IntArray, // [x1, y1, x2, y2] normalized 0..1000
    val confidence: Float = 1.0f,
)

data class ChatBackfillMessage(
    val text: String,
    val direction: String, // strictly "inbound" for customer messages
    val msgType: String,   // text | non_text
    val sourceMsgId: String,
    val dedupeKey: String,
    val sectionTimeHint: String,
    val bounds: IntArray,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("content_text", text)
        put("direction", direction)
        put("msg_type", msgType)
        put("source_msg_id", sourceMsgId)
        put("dedupe_key", dedupeKey)
        put("section_time", sectionTimeHint)
        put("bounds", JSONArray().apply { bounds.forEach { put(it) } })
    }
}

data class ChatBackfillExtractResult(
    val ok: Boolean,
    val errorCode: String = "",
    val errorReasonZh: String = "",
    val targetCustomerName: String = "",
    val observedHeaderTitle: String = "",
    val sourceMode: String = "", // real_device_a11y | real_device_ocr
    val verifiedWechatId: String = "",
    val inboundMessages: List<ChatBackfillMessage> = emptyList(),
    val skippedSelfCount: Int = 0,
    val skippedSystemCount: Int = 0,
    val isGroupDetected: Boolean = false,
) {
    fun toWirePayload(
        androidUserId: Int = 0,
        captureConsentMode: String = "a11y_visible",
        windowId: Int = -1,
        verifiedContact: VerifiedContactSession? = null,
    ): JSONObject = JSONObject().apply {
        val contactVerified = verifiedContact != null &&
            verifiedContact.cloneSlot == WeChatSlot.PRIMARY.wire &&
            verifiedContact.primaryWechatId == verifiedWechatId &&
            verifiedContact.stableContactId.isNotBlank() &&
            (
                WeChatInAppAccountDetector.titlesMatch(verifiedContact.displayTitle, observedHeaderTitle) ||
                    WeChatInAppAccountDetector.titlesMatch(verifiedContact.chatWindowTitle, observedHeaderTitle) ||
                    (verifiedContact.profileNickname.isNotBlank() &&
                        WeChatInAppAccountDetector.titlesMatch(verifiedContact.profileNickname, observedHeaderTitle))
                )
        put("pkg", WECHAT_PACKAGE)
        put("clone_slot", WeChatSlot.PRIMARY.wire)
        put("wechat_clone_slot", WeChatSlot.PRIMARY.wire)
        put("android_user_id", androidUserId)
        put("is_clone", false)
        put("is_group", isGroupDetected)
        put("target_customer_name", targetCustomerName)
        put("observed_header_title", observedHeaderTitle)
        put("verified_wechat_id", verifiedWechatId)
        put("source_mode", sourceMode)
        put(
            "source_proof",
            if (sourceMode == "real_device_ocr") "media_projection_local_ocr" else "a11y_chat_visible",
        )
        put("capture_consent_mode", captureConsentMode)
        put("window_id", windowId)
        put("history_only", true)
        put("auto_reply_allowed", false)
        put("stable_contact_id_verified", contactVerified)
        put("stable_contact_id", if (contactVerified) verifiedContact!!.stableContactId else "")
        put("identity_confidence", if (contactVerified) "verified_device" else "unverified")
        put("skipped_self_count", skippedSelfCount)
        put("skipped_system_count", skippedSystemCount)
        put(
            "messages",
            JSONArray().apply {
                inboundMessages.forEach { put(it.toJson()) }
            },
        )
    }
}

data class MeTabOcrResult(
    val ok: Boolean,
    val observedWechatId: String = "",
    val errorCode: String = "",
    val reasonZh: String = "",
)

/**
 * Deterministic, fail-closed verifier and extractor for user-initiated single private-chat
 * verification & historical backfill from Main WeChat (u0).
 *
 * Enforces:
 * 1. Main WeChat (u0) in-app verified WeChat ID + zero clone / chooser signals.
 * 2. Exact single private-chat header match (never group chat, never generic title).
 * 3. Geometric bubble direction separation: left-aligned inbound customer messages ONLY;
 *    right-aligned self-sent messages and centered system timestamps are excluded.
 * 4. Nickname is NEVER promoted to stable_contact_id.
 */
object WeChatChatBackfillVerifier {
    private val NON_HEADER_LABELS = setOf(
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

    private val NON_MESSAGE_CHROME = setOf(
        "微信",
        "通讯录",
        "发现",
        "我",
        "搜索",
        "返回",
        "更多功能按钮",
        "聊天信息",
        "发送",
        "Send",
        "按住 说话",
        "表情",
        "更多",
        "切换到按住说话",
        "切换到键盘",
    )

    private val TIME_OR_SYSTEM_REGEX = Regex(
        "^(?:\\d{1,2}:\\d{2}|(?:昨天|前天|星期[一二三四五六日天]|周[一二三四五六日天]|\\d{4}年|\\d{1,2}月\\d{1,2}日).{0,20}|\\d{1,3}%|Wi-?Fi|5G|4G|HD)$",
        RegexOption.IGNORE_CASE,
    )

    private val SYSTEM_NOTICE_PREFIXES = listOf(
        "以上是打招呼的内容",
        "你已添加了",
        "你们已成为好友",
        "以下为新消息",
        "对方已收款",
        "你撤回了一条消息",
        "对方撤回了一条消息",
        "拍了拍",
        "开启了朋友验证",
    )

    private val GROUP_MARKERS = listOf("群公告", "群聊", "群成员", "@所有人")
    private val ME_TAB_WXID_REGEX = Regex("(?:微信号|WeChat\\s*ID)\\s*[:：]?\\s*([A-Za-z][A-Za-z0-9_-]{3,63})", RegexOption.IGNORE_CASE)
    private val NEW_MSG_PILL_REGEX = Regex("^\\d+\\s*条新消息$")
    private val NON_TEXT_PLACEHOLDERS = setOf("[图片]", "[语音]", "[视频]", "[文件]", "[动画表情]", "[位置]", "[名片]", "[链接]")

    enum class ChatBubbleSide {
        LEFT_INBOUND,
        RIGHT_SELF,
        CENTER_SYSTEM,
        AMBIGUOUS,
    }

    data class ParsedChatItem(
        val text: String,
        val side: ChatBubbleSide,
        val msgType: String,
        val sectionTimeHint: String,
        val bounds: IntArray,
        val isSystemNotice: Boolean = false,
    )

    data class ParsedPrivateChatScreen(
        val ok: Boolean,
        val errorCode: String = "",
        val errorReasonZh: String = "",
        val observedHeaderTitle: String = "",
        val isGroupDetected: Boolean = false,
        val items: List<ParsedChatItem> = emptyList(),
    )

    fun verifyMeTabFromOcr(
        blocks: List<OcrLineBlock>,
        expectedWechatId: String,
    ): MeTabOcrResult {
        val expected = expectedWechatId.trim()
        if (expected.isEmpty()) {
            return MeTabOcrResult(
                ok = false,
                errorCode = "WECHAT_ID_UNCONFIGURED",
                reasonZh = "未配置绑定客服微信号，请先在灵指中填写主微信客服微信号",
            )
        }
        if (blocks.isEmpty()) {
            return MeTabOcrResult(
                ok = false,
                errorCode = "OCR_TEXT_EMPTY",
                reasonZh = "本机 OCR 未识别到屏幕文字，请确认当前位于主微信(u0)「我」页面且亮度正常",
            )
        }

        for (b in blocks) {
            if (b.boundsNorm.size == 4 && b.boundsNorm[1] > 560) continue
            val m = ME_TAB_WXID_REGEX.find(b.text.trim()) ?: continue
            val observed = m.groupValues[1].trim()
            if (observed == expected) {
                return MeTabOcrResult(ok = true, observedWechatId = observed)
            }
            return MeTabOcrResult(
                ok = false,
                observedWechatId = observed,
                errorCode = "IN_APP_ACCOUNT_SWITCHED",
                reasonZh = "识别到当前微信账号为「$observed」，与绑定客服微信号「$expected」不符，已阻断",
            )
        }

        return MeTabOcrResult(
            ok = false,
            errorCode = "OCR_ME_TAB_NOT_FOUND",
            reasonZh = "未在屏幕上部识别到「微信号：$expected」，请打开主微信(u0)右下角「我」页后重试",
        )
    }

    fun verifyAndExtractFromA11y(
        input: WindowObservationInput,
        targetCustomerName: String,
        guardDecision: GuardDecision,
        expectedWechatId: String,
        alreadyCapturedKeys: Set<String> = emptySet(),
    ): ChatBackfillExtractResult {
        val target = targetCustomerName.trim()
        val preErr = checkCommonPreconditions(
            pkg = input.pkg,
            windowTitle = input.windowTitle,
            osWindowUserMatchPrimary = input.osWindowUserMatchPrimary,
            activity = input.activity,
            nodes = input.nodes,
            targetCustomerName = target,
            guardDecision = guardDecision,
            expectedWechatId = expectedWechatId,
            sourceMode = "real_device_a11y",
        )
        if (preErr != null) return preErr

        if (input.nodes.isEmpty()) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "A11Y_NODES_EMPTY",
                errorReasonZh = "当前微信窗口无障碍节点为空（一加 Android 16 常见系统限制），请改用「单次同意 OCR 补收」读取可见单聊",
                targetCustomerName = target,
                sourceMode = "real_device_a11y",
                verifiedWechatId = guardDecision.observedWechatId,
            )
        }

        val chatElements = nodesToVisibleBoxes(input.nodes)

        return extractVerifiedInbound(
            boxes = chatElements,
            targetCustomerName = target,
            verifiedWechatId = guardDecision.observedWechatId.ifBlank { expectedWechatId.trim() },
            sourceMode = "real_device_a11y",
            alreadyCapturedKeys = alreadyCapturedKeys,
        )
    }

    fun parseVisiblePrivateChatFromNodes(
        nodes: List<UiNodeSummary>,
        requiredTargetName: String? = null,
    ): ParsedPrivateChatScreen {
        return parseVisiblePrivateChat(
            boxes = nodesToVisibleBoxes(nodes),
            requiredTargetName = requiredTargetName,
        )
    }

    private fun nodesToVisibleBoxes(nodes: List<UiNodeSummary>): List<VisibleTextBox> {
        return nodes.mapNotNull { n ->
            val rawText = n.text.trim().ifBlank { n.desc.trim() }
            if (rawText.isEmpty() || n.bounds.size != 4) return@mapNotNull null
            if (n.flags.contains("editable")) return@mapNotNull null
            if (n.bounds[2] <= n.bounds[0] || n.bounds[3] <= n.bounds[1]) return@mapNotNull null
            val isAvatarImage = n.cls.endsWith("ImageView") &&
                n.text.isBlank() &&
                (
                    rawText == "头像" ||
                        rawText.endsWith("头像") ||
                        rawText.equals("avatar", ignoreCase = true) ||
                        (n.bounds[2] <= 140 && (n.bounds[2] - n.bounds[0]) <= 130)
                    )
            if (isAvatarImage) return@mapNotNull null
            VisibleTextBox(
                text = rawText,
                cls = n.cls,
                bounds = n.bounds,
                fromEditable = n.flags.contains("editable"),
            )
        }
    }

    fun verifyAndExtractFromOcr(
        ocrBlocks: List<OcrLineBlock>,
        targetCustomerName: String,
        guardDecision: GuardDecision,
        expectedWechatId: String,
        pkgHint: String = WECHAT_PACKAGE,
        windowTitleHint: String = "",
        osWindowUserMatchPrimary: Boolean? = null,
        alreadyCapturedKeys: Set<String> = emptySet(),
    ): ChatBackfillExtractResult {
        val target = targetCustomerName.trim()
        val preErr = checkCommonPreconditions(
            pkg = pkgHint,
            windowTitle = windowTitleHint,
            osWindowUserMatchPrimary = osWindowUserMatchPrimary,
            activity = "",
            nodes = emptyList(),
            targetCustomerName = target,
            guardDecision = guardDecision,
            expectedWechatId = expectedWechatId,
            sourceMode = "real_device_ocr",
        )
        if (preErr != null) return preErr

        if (ocrBlocks.isEmpty()) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "OCR_TEXT_EMPTY",
                errorReasonZh = "单次屏幕识别未提取到文字（可能处于熄屏、隐私遮罩或画面加载中）",
                targetCustomerName = target,
                sourceMode = "real_device_ocr",
                verifiedWechatId = guardDecision.observedWechatId.ifBlank { expectedWechatId.trim() },
            )
        }

        val mergedBoxes = clusterOcrLineBoxes(ocrBlocks)
        return extractVerifiedInbound(
            boxes = mergedBoxes,
            targetCustomerName = target,
            verifiedWechatId = guardDecision.observedWechatId.ifBlank { expectedWechatId.trim() },
            sourceMode = "real_device_ocr",
            alreadyCapturedKeys = alreadyCapturedKeys,
        )
    }

    private fun checkCommonPreconditions(
        pkg: String,
        windowTitle: String,
        osWindowUserMatchPrimary: Boolean?,
        activity: String,
        nodes: List<UiNodeSummary>,
        targetCustomerName: String,
        guardDecision: GuardDecision,
        expectedWechatId: String,
        sourceMode: String,
    ): ChatBackfillExtractResult? {
        if (expectedWechatId.trim().isEmpty()) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "WECHAT_ID_UNCONFIGURED",
                errorReasonZh = "未配置绑定客服微信号（仅凭昵称不可核验主微信身份）",
                targetCustomerName = targetCustomerName,
                sourceMode = sourceMode,
            )
        }

        if (targetCustomerName.isEmpty() || targetCustomerName in setOf("微信", "WeChat")) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "TARGET_CUSTOMER_REQUIRED",
                errorReasonZh = "请先在灵指中指定单个私聊客户昵称或备注，禁止无目标全量扫屏",
                targetCustomerName = targetCustomerName,
                sourceMode = sourceMode,
            )
        }

        if (WeChatInAppAccountDetector.isGroupChatTitle(targetCustomerName) || GROUP_MARKERS.any { targetCustomerName.contains(it) }) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "GROUP_CHAT_FORBIDDEN",
                errorReasonZh = "目标名称包含群聊人数或群特征，已拒绝补收群聊内容",
                targetCustomerName = targetCustomerName,
                sourceMode = sourceMode,
                isGroupDetected = true,
            )
        }

        if (!WeChatInAppAccountDetector.isWeChatPackage(pkg)) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "NOT_IN_WECHAT",
                errorReasonZh = "当前前台不是微信窗口（pkg=${pkg.ifBlank { "未知" }}），请在主微信(u0)打开指定单聊后再触发补收",
                targetCustomerName = targetCustomerName,
                sourceMode = sourceMode,
            )
        }

        if (osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(windowTitle) ||
            guardDecision.source == WeChatWindowSource.CLONE_B
        ) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "CLONE_WINDOW_FORBIDDEN",
                errorReasonZh = "检测到当前处于经理分身微信 B（u999），已禁止读取与采集",
                targetCustomerName = targetCustomerName,
                sourceMode = sourceMode,
            )
        }

        if (guardDecision.source == WeChatWindowSource.DUAL_APP_CHOOSER ||
            WeChatInAppAccountDetector.isDualAppChooser(nodes)
        ) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "DUAL_APP_CHOOSER_ACTIVE",
                errorReasonZh = "当前处于双开选择弹窗，无法确定为主微信(u0)，已阻断补收",
                targetCustomerName = targetCustomerName,
                sourceMode = sourceMode,
            )
        }

        if (guardDecision.errorCode == "IN_APP_ACCOUNT_SWITCHED" ||
            guardDecision.errorCode == "IN_APP_ACCOUNT_SWITCH_UI" ||
            WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(activity, nodes)
        ) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "IN_APP_ACCOUNT_SWITCHED",
                errorReasonZh = guardDecision.reasonZh.ifBlank { "检测到微信切换账号/登录界面或微信号不符，已阻断补收" },
                targetCustomerName = targetCustomerName,
                sourceMode = sourceMode,
            )
        }

        if (!guardDecision.allowed ||
            guardDecision.source != WeChatWindowSource.PRIMARY_VERIFIED ||
            !guardDecision.inAppAccountVerified ||
            guardDecision.observedWechatId != expectedWechatId.trim()
        ) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "WECHAT_PRIMARY_UNVERIFIED",
                errorReasonZh = "缺少有效的主微信(u0)「我」页微信号核验凭证，请先在主微信(u0)「我」页完成核验后再进入该客户单聊补收",
                targetCustomerName = targetCustomerName,
                sourceMode = sourceMode,
            )
        }

        return null
    }

    private data class VisibleTextBox(
        val text: String,
        val cls: String,
        val bounds: IntArray,
        val fromEditable: Boolean = false,
    )

    private fun clusterOcrLineBoxes(blocks: List<OcrLineBlock>): List<VisibleTextBox> {
        val sorted = blocks
            .filter { it.text.trim().isNotEmpty() && it.boundsNorm.size == 4 }
            .sortedWith(compareBy<OcrLineBlock> { it.boundsNorm[1] }.thenBy { it.boundsNorm[0] })

        val clustered = mutableListOf<VisibleTextBox>()
        for (blk in sorted) {
            val txt = blk.text.trim()
            val b = blk.boundsNorm
            val cy = (b[1] + b[3]) / 2
            val marginLeft = b[0]
            val marginRight = 1000 - b[2]

            // Keep top header and bottom chrome individual; only merge message-area multi-line bubbles with matching side
            val inMessageBand = cy in 145..865
            val side = classifySide(b)
            val prev = clustered.lastOrNull()
            if (inMessageBand && prev != null && (side == ChatBubbleSide.LEFT_INBOUND || side == ChatBubbleSide.RIGHT_SELF)) {
                val prevSide = classifySide(prev.bounds)
                val gapY = b[1] - prev.bounds[3]
                val alignDiff = if (side == ChatBubbleSide.LEFT_INBOUND) {
                    abs(b[0] - prev.bounds[0])
                } else {
                    abs(b[2] - prev.bounds[2])
                }
                if (prevSide == side && gapY in -8..26 && alignDiff <= 55 && !TIME_OR_SYSTEM_REGEX.matches(txt)) {
                    prev.bounds[0] = minOf(prev.bounds[0], b[0])
                    prev.bounds[1] = minOf(prev.bounds[1], b[1])
                    prev.bounds[2] = maxOf(prev.bounds[2], b[2])
                    prev.bounds[3] = maxOf(prev.bounds[3], b[3])
                    clustered[clustered.lastIndex] = prev.copy(text = "${prev.text}\n$txt")
                    continue
                }
            }
            clustered.add(VisibleTextBox(text = txt, cls = "OcrLine", bounds = b.copyOf()))
        }
        return clustered
    }

    private fun classifySide(bounds: IntArray): ChatBubbleSide {
        val x1 = bounds[0].coerceIn(0, 1000)
        val x2 = bounds[2].coerceIn(0, 1000)
        val cx = (x1 + x2) / 2
        val marginLeft = x1
        val marginRight = 1000 - x2

        // Centered banners / timestamps
        if (abs(marginLeft - marginRight) <= 45 && cx in 310..690) {
            return ChatBubbleSide.CENTER_SYSTEM
        }
        // Clear left-aligned inbound bubble (customer avatar on left ~25..135, text starts ~135..220)
        if (marginLeft <= 235 && marginRight >= marginLeft + 45 && x2 <= 855) {
            return ChatBubbleSide.LEFT_INBOUND
        }
        // Clear right-aligned outbound bubble (self avatar on right ~865..975, bubble ends ~765..865)
        if (marginRight <= 235 && marginLeft >= marginRight + 45 && x1 >= 145) {
            return ChatBubbleSide.RIGHT_SELF
        }
        return ChatBubbleSide.AMBIGUOUS
    }

    private fun parseVisiblePrivateChat(
        boxes: List<VisibleTextBox>,
        requiredTargetName: String?,
    ): ParsedPrivateChatScreen {
        val headerCandidates = boxes
            .filter { box ->
                val cy = (box.bounds[1] + box.bounds[3]) / 2
                val cx = (box.bounds[0] + box.bounds[2]) / 2
                cy in 25..148 && cx in 100..875 &&
                    box.text !in NON_HEADER_LABELS &&
                    !TIME_OR_SYSTEM_REGEX.matches(box.text)
            }
            .sortedBy { it.bounds[1] }

        if (headerCandidates.isEmpty()) {
            return ParsedPrivateChatScreen(
                ok = false,
                errorCode = "CHAT_HEADER_MISSING",
                errorReasonZh = "未读取到聊天窗口顶部对方标题，无法确认当前单聊对象",
            )
        }

        for (h in headerCandidates) {
            if (WeChatInAppAccountDetector.isGroupChatTitle(h.text) || GROUP_MARKERS.any { h.text.contains(it) }) {
                return ParsedPrivateChatScreen(
                    ok = false,
                    errorCode = "GROUP_CHAT_FORBIDDEN",
                    errorReasonZh = "检测到当前为微信群聊，仅支持单个私聊窗口",
                    observedHeaderTitle = h.text,
                    isGroupDetected = true,
                )
            }
        }

        val primaryHeader: String
        if (requiredTargetName != null) {
            val normTarget = normalizeTitle(requiredTargetName)
            val matchedHeader = headerCandidates.firstOrNull { normalizeTitle(it.text) == normTarget }
            primaryHeader = matchedHeader?.text ?: headerCandidates.first().text
            if (matchedHeader == null) {
                return ParsedPrivateChatScreen(
                    ok = false,
                    errorCode = "CHAT_TITLE_MISMATCH",
                    errorReasonZh = "当前单聊顶部标题「$primaryHeader」与指定对象「$requiredTargetName」不一致，已阻断采集",
                    observedHeaderTitle = primaryHeader,
                )
            }
        } else {
            primaryHeader = headerCandidates.first().text.trim()
        }

        val bottomTabCount = boxes.count { b ->
            b.bounds[1] >= 860 && b.text in setOf("微信", "通讯录", "发现", "我")
        }
        if (bottomTabCount >= 2) {
            return ParsedPrivateChatScreen(
                ok = false,
                errorCode = "NOT_IN_PRIVATE_CHAT",
                errorReasonZh = "当前位于微信主页而非私聊页，请进入目标私聊窗口",
                observedHeaderTitle = primaryHeader,
            )
        }

        val inputTopY = boxes
            .filter { b ->
                b.bounds[1] >= 520 && (b.fromEditable || b.text in setOf("发送", "Send", "按住 说话"))
            }
            .minOfOrNull { it.bounds[1] } ?: 870
        val maxBubbleY = minOf(870, inputTopY - 8)

        val messageCandidates = boxes
            .filter { b ->
                b.bounds[1] >= 148 && b.bounds[3] <= maxBubbleY &&
                    b.text !in NON_MESSAGE_CHROME &&
                    !NEW_MSG_PILL_REGEX.matches(b.text) &&
                    !b.fromEditable
            }
            .sortedWith(compareBy<VisibleTextBox> { it.bounds[1] }.thenBy { it.bounds[0] })

        val parsedItems = mutableListOf<ParsedChatItem>()
        var currentSectionTime = ""

        for (box in messageCandidates) {
            val txt = box.text.trim()
            if (txt.isEmpty()) continue
            if (txt in GROUP_MARKERS || GROUP_MARKERS.any { txt.startsWith(it) }) {
                return ParsedPrivateChatScreen(
                    ok = false,
                    errorCode = "GROUP_CHAT_FORBIDDEN",
                    errorReasonZh = "聊天正文区发现群聊特征，已中止单聊采集",
                    observedHeaderTitle = primaryHeader,
                    isGroupDetected = true,
                )
            }

            if (SYSTEM_NOTICE_PREFIXES.any { txt.contains(it) }) {
                parsedItems.add(
                    ParsedChatItem(
                        text = txt,
                        side = ChatBubbleSide.CENTER_SYSTEM,
                        msgType = "system",
                        sectionTimeHint = currentSectionTime,
                        bounds = box.bounds.copyOf(),
                        isSystemNotice = true,
                    )
                )
                continue
            }

            val side = classifySide(box.bounds)
            if (side == ChatBubbleSide.CENTER_SYSTEM || TIME_OR_SYSTEM_REGEX.matches(txt)) {
                if (TIME_OR_SYSTEM_REGEX.matches(txt) && !txt.endsWith("%")) {
                    currentSectionTime = txt
                }
                parsedItems.add(
                    ParsedChatItem(
                        text = txt,
                        side = ChatBubbleSide.CENTER_SYSTEM,
                        msgType = "system",
                        sectionTimeHint = currentSectionTime,
                        bounds = box.bounds.copyOf(),
                        isSystemNotice = false,
                    )
                )
                continue
            }

            if (side == ChatBubbleSide.RIGHT_SELF) {
                val normText = txt.replace(Regex("\\s+"), " ").trim()
                if (normText.isNotEmpty()) {
                    parsedItems.add(
                        ParsedChatItem(
                            text = normText,
                            side = ChatBubbleSide.RIGHT_SELF,
                            msgType = if (normText in NON_TEXT_PLACEHOLDERS) "non_text" else "text",
                            sectionTimeHint = currentSectionTime,
                            bounds = box.bounds.copyOf(),
                        )
                    )
                }
                continue
            }

            if (side != ChatBubbleSide.LEFT_INBOUND) {
                parsedItems.add(
                    ParsedChatItem(
                        text = txt.replace(Regex("\\s+"), " ").trim(),
                        side = ChatBubbleSide.AMBIGUOUS,
                        msgType = "ambiguous",
                        sectionTimeHint = currentSectionTime,
                        bounds = box.bounds.copyOf(),
                    )
                )
                continue
            }

            val normText = txt.replace(Regex("\\s+"), " ").trim()
            if (normText.isEmpty()) continue
            val msgType = if (normText in NON_TEXT_PLACEHOLDERS) "non_text" else "text"
            parsedItems.add(
                ParsedChatItem(
                    text = normText,
                    side = ChatBubbleSide.LEFT_INBOUND,
                    msgType = msgType,
                    sectionTimeHint = currentSectionTime,
                    bounds = box.bounds.copyOf(),
                )
            )
        }

        return ParsedPrivateChatScreen(
            ok = true,
            observedHeaderTitle = primaryHeader,
            isGroupDetected = false,
            items = parsedItems,
        )
    }

    private fun extractVerifiedInbound(
        boxes: List<VisibleTextBox>,
        targetCustomerName: String,
        verifiedWechatId: String,
        sourceMode: String,
        alreadyCapturedKeys: Set<String>,
    ): ChatBackfillExtractResult {
        val parsed = parseVisiblePrivateChat(boxes = boxes, requiredTargetName = targetCustomerName)
        if (!parsed.ok) {
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = parsed.errorCode,
                errorReasonZh = parsed.errorReasonZh,
                targetCustomerName = targetCustomerName,
                observedHeaderTitle = parsed.observedHeaderTitle,
                sourceMode = sourceMode,
                verifiedWechatId = verifiedWechatId,
                isGroupDetected = parsed.isGroupDetected,
            )
        }

        val inbound = mutableListOf<ChatBackfillMessage>()
        var skippedSelf = 0
        var skippedSystem = 0
        val perMessageOccurrences = HashMap<String, Int>()
        val targetHash = sha256Hex(targetCustomerName).take(12)
        val accountHash = sha256Hex(verifiedWechatId).take(12)

        for (item in parsed.items) {
            when {
                item.isSystemNotice || item.side == ChatBubbleSide.CENTER_SYSTEM || item.side == ChatBubbleSide.AMBIGUOUS -> {
                    skippedSystem++
                }
                item.side == ChatBubbleSide.RIGHT_SELF -> {
                    skippedSelf++
                }
                item.side == ChatBubbleSide.LEFT_INBOUND -> {
                    val occKey = "${item.sectionTimeHint}|${item.text}"
                    val occIdx = perMessageOccurrences.getOrDefault(occKey, 0)
                    perMessageOccurrences[occKey] = occIdx + 1

                    val contentHash = sha256Hex(occKey).take(16)
                    val sourceMsgId = "bkf_${accountHash}_${targetHash}_${contentHash}_$occIdx"
                    val dedupeKey = "bkf:primary:$accountHash:$targetHash:$contentHash:$occIdx"
                    if (dedupeKey in alreadyCapturedKeys) {
                        continue
                    }

                    inbound.add(
                        ChatBackfillMessage(
                            text = item.text,
                            direction = "inbound",
                            msgType = item.msgType,
                            sourceMsgId = sourceMsgId,
                            dedupeKey = dedupeKey,
                            sectionTimeHint = item.sectionTimeHint,
                            bounds = item.bounds.copyOf(),
                        )
                    )
                }
            }
        }

        if (inbound.isEmpty()) {
            val detail = if (skippedSelf > 0) {
                "当前可见画面仅包含自己发出的消息（已排除 $skippedSelf 条己方气泡）或无新增客户来信"
            } else {
                "当前可见单聊窗口中未读取到新的客户来信气泡"
            }
            return ChatBackfillExtractResult(
                ok = false,
                errorCode = "NO_INBOUND_MESSAGES",
                errorReasonZh = detail,
                targetCustomerName = targetCustomerName,
                observedHeaderTitle = parsed.observedHeaderTitle,
                sourceMode = sourceMode,
                verifiedWechatId = verifiedWechatId,
                skippedSelfCount = skippedSelf,
                skippedSystemCount = skippedSystem,
            )
        }

        return ChatBackfillExtractResult(
            ok = true,
            targetCustomerName = targetCustomerName,
            observedHeaderTitle = parsed.observedHeaderTitle,
            sourceMode = sourceMode,
            verifiedWechatId = verifiedWechatId,
            inboundMessages = inbound,
            skippedSelfCount = skippedSelf,
            skippedSystemCount = skippedSystem,
            isGroupDetected = false,
        )
    }

    private fun normalizeTitle(raw: String): String = raw.trim().replace(Regex("\\s+"), " ").lowercase()

    private fun sha256Hex(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
