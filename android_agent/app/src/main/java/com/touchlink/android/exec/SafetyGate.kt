package com.touchlink.android.exec

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.a11y.UiTreeSnapshot
import org.json.JSONObject
import kotlin.math.hypot

data class SafetyVerdict(
    val allowed: Boolean,
    val category: String = "safe",      // safe | password_manager | dangerous_scheme | payment | destructive | send_message | stale_approval
    val reason: String = "",
    val targetLabel: String = "",
    val treeHash: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("allowed", allowed)
        put("category", category)
        put("reason", reason)
        if (targetLabel.isNotBlank()) put("target_label", targetLabel)
        if (treeHash.isNotBlank()) put("tree_hash", treeHash)
    }
}

/**
 * Deterministic, model-independent Human-in-the-Loop Safety Gate ("Enforce, don't instruct").
 *
 * 1. Hard-blocks password managers / authenticators & dangerous URI schemes (`file:`, `javascript:`, `intent:`, `content:`).
 * 2. Strips multilingual CJK/English prefixes ("立即免密支付 ¥19.9" -> "支付") while excluding navigation items
 *    ("支付方式", "订单详情", "账单明细", "Payment methods") and Tab bars.
 * 3. Inspects unlabeled icon `res` identifiers (`btn_pay`, `btn_delete`, `trash`, `transfer`).
 * 4. Upgrades generic confirmation buttons ("确认", "提交", "Confirm") to `payment` when currency amounts
 *    appear on non-chat screens, while exempting IM chat input send buttons so normal conversation mentions of prices don't false-trigger.
 * 5. Normalizes short-swipe (`<= 35` norm units) and non-editor Enter key disguise attacks into button tap checks.
 * 6. Enforces TOCTOU protection: an `approvalTreeHash` only unlocks the exact screen state the human approved.
 */
object SafetyGate {

    enum class Mode(val wire: String) {
        OFF("off"),             // Still blocks password managers & dangerous URI schemes
        PAYMENTS("payments"),   // Default: blocks password managers + gates payments/transfers/red-packets
        COMMITS("commits");     // Strict: gates payments + destructive deletes + outbound messages/uninstalls

        companion object {
            fun fromString(raw: String?): Mode = when (raw?.trim()?.lowercase()) {
                "off", "none", "disabled" -> OFF
                "commits", "strict", "all_commits" -> COMMITS
                else -> PAYMENTS
            }
        }
    }

    /** Password managers & hardware/2FA authenticators: permanently off-limits by default. */
    val PASSWORD_MANAGER_PACKAGES: Set<String> = setOf(
        "com.agilebits.onepassword",
        "com.x8bit.bitwarden",
        "keepass2android.keepass2android",
        "keepass2android.keepass2android_nonet",
        "com.kunzisoft.keepass.free",
        "com.kunzisoft.keepass.libre",
        "com.lastpass.lpandroid",
        "com.dashlane",
        "proton.android.pass",
        "com.nordpass.android.app.password.manager",
        "com.google.android.apps.authenticator2",
        "com.azure.authenticator",
        "com.duosecurity.duomobile",
        "org.fedorahosted.freeotp",
        "com.beemdevelopment.aegis",
    )

    private val DANGEROUS_URI_SCHEMES = setOf("file", "content", "javascript", "data", "intent", "vbscript")

    private val CHAT_PACKAGES = setOf(
        "com.tencent.mm",
        "com.tencent.mobileqq",
        "com.alibaba.android.rimet",
        "com.ss.android.lark",
        "com.tencent.wework",
        "org.telegram.messenger",
        "com.whatsapp",
        "com.discord",
    )

    private val CJK_LEAD_INS = listOf(
        "立即", "马上", "确认并", "同意并", "继续", "一键", "免密", "指纹", "刷脸", "面容", "极速", "安全", "去", "点击"
    )

    private val CJK_NAV_NEGATIVES = listOf(
        "方式", "设置", "管理", "记录", "历史", "详情", "明细", "说明", "帮助", "客服", "规则", "协议", "账单", "中心", "查询", "进度", "状态"
    )

    private val EN_NAV_NEGATIVES = setOf(
        "method", "methods", "setting", "settings", "history", "detail", "details", "record", "records",
        "help", "policy", "terms", "status", "manage", "option", "options"
    )

    private val CJK_PAYMENT_CORES = listOf(
        "支付", "付款", "转账", "汇款", "提现", "充值", "还款", "借款", "买入", "卖出", "申购", "赎回",
        "塞钱进红包", "发红包", "立即购买", "立即抢购", "提交订单", "确认下单", "去结算", "结算", "打赏", "开通会员", "续费"
    )

    private val EN_PAYMENT_WORDS = setOf(
        "pay", "checkout", "purchase", "buy now", "place order", "transfer", "withdraw", "top up", "recharge", "donate", "subscribe"
    )

    private val CJK_GENERIC_COMMITS = setOf(
        "确认", "确定", "提交", "同意", "完成", "开通", "授权"
    )

    private val EN_GENERIC_COMMITS = setOf(
        "confirm", "submit", "approve", "authorize", "pay now", "continue to pay"
    )

    private val CJK_DESTRUCTIVE_CORES = listOf(
        "删除", "清空", "卸载", "注销账号", "永久删除", "解散", "退出群聊", "拉黑", "解除绑定", "格式化", "重置"
    )

    private val EN_DESTRUCTIVE_WORDS = setOf(
        "delete", "remove", "uninstall", "clear all", "erase", "deactivate", "close account", "format", " wipe "
    )

    private val CJK_SEND_CORES = setOf("发送", "发布", "发帖", "评论", "回复", "转发")
    private val EN_SEND_WORDS = setOf("send", "post", "publish", "reply")

    private val PAYMENT_RES_TOKENS = setOf("pay", "checkout", "cashier", "transfer", "redpacket", "buy_now")
    private val DESTRUCTIVE_RES_TOKENS = setOf("delete", "trash", "uninstall", "remove", "clear_all")
    private val SEND_RES_TOKENS = setOf("send", "publish", "post_btn")

    private val CURRENCY_REGEX = Regex(
        """(?:[¥￥$€£]\s*\d+(?:[.,]\d{1,2})?|\b\d+(?:[.,]\d{1,2})?\s*(?:元|美元|USDT|USDC|BTC|ETH)\b)""",
        RegexOption.IGNORE_CASE,
    )

    private val OTP_REGEX = Regex(
        """(验证码|校验码|动态码|verification\s*code|security\s*code|OTP)([^\d]{0,12})(\d{4,8})""",
        RegexOption.IGNORE_CASE,
    )

    fun maskSensitiveOtpText(text: String): Pair<String, Boolean> {
        if (text.isBlank()) return text to false
        var redacted = false
        val masked = OTP_REGEX.replace(text) { m ->
            redacted = true
            "${m.groupValues[1]}${m.groupValues[2]}••••••"
        }
        return masked to redacted
    }

    fun evaluate(
        action: JSONObject,
        snapshot: UiTreeSnapshot?,
        mode: Mode = Mode.PAYMENTS,
        blockedPackages: Set<String> = emptySet(),
        approvalTreeHash: String? = null,
    ): SafetyVerdict {
        val type = action.optString("type", "").lowercase()
        val currentPkg = snapshot?.pkg?.ifBlank { null } ?: ""
        val allBlocked = PASSWORD_MANAGER_PACKAGES + blockedPackages

        // Validate a supplied grant before any early return, even if the new page has no target.
        if (!approvalTreeHash.isNullOrBlank() &&
            (approvalTreeHash == "*" || snapshot?.treeHash != approvalTreeHash)
        ) {
            return SafetyVerdict(false, "stale_approval", "审批期间界面已变化或缺少有效快照，请重新确认",
                treeHash = snapshot?.treeHash.orEmpty())
        }

        // 1. Check L1 app launch / URI targets even when no UI snapshot exists
        if (type == "open_app") {
            val targetPkg = action.optString("package", "").trim()
            if (targetPkg in PASSWORD_MANAGER_PACKAGES || targetPkg in blockedPackages) {
                return SafetyVerdict(
                    allowed = false,
                    category = "password_manager",
                    reason = "安全门禁拦截：禁止自动化打开受保护密码库/禁区应用 ($targetPkg)",
                    targetLabel = targetPkg,
                    treeHash = snapshot?.treeHash.orEmpty(),
                )
            }
            return SafetyVerdict(true)
        }

        if (type == "open_uri") {
            val uri = action.optString("uri", "").trim()
            val scheme = uri.substringBefore(':', "").lowercase()
            if (scheme in DANGEROUS_URI_SCHEMES) {
                return SafetyVerdict(
                    allowed = false,
                    category = "dangerous_scheme",
                    reason = "安全门禁拦截：拒绝高危 URI Scheme ($scheme:)",
                    targetLabel = uri.take(64),
                    treeHash = snapshot?.treeHash.orEmpty(),
                )
            }
            val lowerUri = uri.lowercase()
            if (mode != Mode.OFF && (lowerUri.startsWith("alipays://platformapi/startapp?appid=20000067") ||
                    (lowerUri.contains("pay") && (lowerUri.startsWith("weixin://") || lowerUri.startsWith("alipays://"))))
            ) {
                return checkApprovalOrBlock(
                    category = "payment",
                    reason = "安全门禁拦截：检测到支付类 DeepLink ($uri)，需人工确认",
                    label = uri.take(48),
                    snapshot = snapshot,
                    approvalTreeHash = approvalTreeHash,
                )
            }
            return SafetyVerdict(true)
        }

        // 2. Hard-block interaction while a password manager / blocked app is in foreground
        if (currentPkg.isNotEmpty() && currentPkg in allBlocked && type !in setOf("wait", "global_action")) {
            return SafetyVerdict(
                allowed = false,
                category = "password_manager",
                reason = "安全门禁拦截：当前前台为受保护应用 ($currentPkg)，禁止自动化读写操作",
                targetLabel = currentPkg,
                treeHash = snapshot?.treeHash.orEmpty(),
            )
        }

        if (mode == Mode.OFF || snapshot == null || snapshot.nodes.isEmpty()) {
            return SafetyVerdict(true)
        }

        // 3. Normalize disguises: short-swipe <= 35 norm units acts like a tap; Enter key on focused button acts like a tap
        val targetNode: UiNodeSummary? = when (type) {
            "click_node", "long_click_node", "double_tap" -> resolveTargetNode(action, snapshot)
            "tap_coord", "esp_tap", "esp_double_tap", "esp_long_press" -> {
                if (action.has("x") && action.has("y")) {
                    findSmallestInteractiveAt(snapshot, action.optInt("x"), action.optInt("y"))
                } else null
            }
            "swipe_coord", "esp_swipe", "drag" -> {
                val x1 = action.optInt("x1", -1)
                val y1 = action.optInt("y1", -1)
                val x2 = action.optInt("x2", -1)
                val y2 = action.optInt("y2", -1)
                if (x1 >= 0 && y1 >= 0 && x2 >= 0 && y2 >= 0 && hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()) <= 35.0) {
                    findSmallestInteractiveAt(snapshot, (x1 + x2) / 2, (y1 + y2) / 2)
                } else null
            }
            "press_key", "esp_key" -> {
                val k = action.optString("key", "").lowercase()
                val code = action.optInt("code", 0)
                if (k in setOf("enter", "done") || code == 40 || code == 44) {
                    snapshot.nodes.firstOrNull { "focused" in it.flags && "editable" !in it.flags }
                } else null
            }
            else -> null
        }

        if (targetNode == null) return SafetyVerdict(true)
        // Skip bottom/top pure navigation tabs (e.g. "微信 | 通讯录 | 发现 | 我")
        if ("selected" in targetNode.flags && targetNode.bounds.size == 4 && targetNode.bounds[1] >= 880) {
            return SafetyVerdict(true)
        }

        val rawLabel = (targetNode.text.ifBlank { targetNode.desc }).trim()
        val resId = targetNode.res.lowercase()

        // Exclude informational/navigation labels ("支付方式", "账单详情", "Payment settings")
        if (isNavigationLabel(rawLabel)) {
            return SafetyVerdict(true)
        }

        val isChatSend = isChatInputRowSend(targetNode, snapshot)
        val screenHasMoney = snapshot.nodes.any { CURRENCY_REGEX.containsMatchIn(it.text) || CURRENCY_REGEX.containsMatchIn(it.desc) }
        val dialogContextText = snapshot.nodes
            .filter { it.win == "dialog" && !it.isInteractive() }
            .joinToString(" ") { "${it.text} ${it.desc}" }

        // A. Payment classification
        val hitDirectPayment = matchesPaymentLabel(rawLabel) || matchesResTokens(resId, PAYMENT_RES_TOKENS)
        val hitContextPayment = !isChatSend && screenHasMoney && isGenericCommitLabel(rawLabel)
        val hitDialogPayment = !isChatSend && isGenericCommitLabel(rawLabel) && matchesPaymentLabel(dialogContextText)
        if (hitDirectPayment || hitContextPayment || hitDialogPayment) {
            val disp = rawLabel.ifBlank { resId }.ifBlank { "(${targetNode.centerNorm().first},${targetNode.centerNorm().second})" }
            return checkApprovalOrBlock(
                category = "payment",
                reason = "安全门禁拦截：检测到资金/支付确认操作「$disp」，已暂停等待人工确认",
                label = disp,
                snapshot = snapshot,
                approvalTreeHash = approvalTreeHash,
            )
        }

        // B. Destructive / Send classification (enforced in COMMITS mode)
        val hitDestructive = matchesDestructiveLabel(rawLabel) ||
            matchesResTokens(resId, DESTRUCTIVE_RES_TOKENS) ||
            (isGenericCommitLabel(rawLabel) && matchesDestructiveLabel(dialogContextText))
        if (hitDestructive && mode == Mode.COMMITS) {
            val disp = rawLabel.ifBlank { resId }
            return checkApprovalOrBlock(
                category = "destructive",
                reason = "安全门禁拦截：检测到不可逆删除/注销操作「$disp」，需人工确认",
                label = disp,
                snapshot = snapshot,
                approvalTreeHash = approvalTreeHash,
            )
        }

        val hitSend = isChatSend || matchesSendLabel(rawLabel) || matchesResTokens(resId, SEND_RES_TOKENS)
        if (hitSend && mode == Mode.COMMITS) {
            val disp = rawLabel.ifBlank { resId }
            return checkApprovalOrBlock(
                category = "send_message",
                reason = "安全门禁拦截：严格提交模式下对外发送/发布「$disp」需人工确认",
                label = disp,
                snapshot = snapshot,
                approvalTreeHash = approvalTreeHash,
            )
        }

        return SafetyVerdict(true)
    }

    private fun checkApprovalOrBlock(
        category: String,
        reason: String,
        label: String,
        snapshot: UiTreeSnapshot?,
        approvalTreeHash: String?,
    ): SafetyVerdict {
        val currHash = snapshot?.treeHash.orEmpty()
        if (!approvalTreeHash.isNullOrBlank()) {
            if (currHash.isNotEmpty() && approvalTreeHash == currHash) {
                return SafetyVerdict(allowed = true, category = category, targetLabel = label, treeHash = currHash)
            }
            return SafetyVerdict(
                allowed = false,
                category = "stale_approval",
                reason = "安全门禁拦截(TOCTOU)：审批期间屏幕内容已发生变化 ($approvalTreeHash -> $currHash)，请重新确认",
                targetLabel = label,
                treeHash = currHash,
            )
        }
        return SafetyVerdict(
            allowed = false,
            category = category,
            reason = reason,
            targetLabel = label,
            treeHash = currHash,
        )
    }

    private fun resolveTargetNode(action: JSONObject, snapshot: UiTreeSnapshot): UiNodeSummary? {
        val sel = action.optJSONObject("selector")
        if (sel != null) {
            if (sel.has("node_id") && !sel.isNull("node_id")) {
                val id = sel.optInt("node_id", -1)
                snapshot.nodes.firstOrNull { it.id == id }?.let { return it }
            }
            val txt = sel.optString("text", "").trim()
            if (txt.isNotEmpty()) {
                snapshot.nodes.firstOrNull { it.text == txt || it.desc == txt }?.let { return it }
            }
            val txtContains = sel.optString("text_contains", "").trim()
            if (txtContains.isNotEmpty()) {
                snapshot.nodes.firstOrNull {
                    it.text.contains(txtContains, ignoreCase = true) || it.desc.contains(txtContains, ignoreCase = true)
                }?.let { return it }
            }
            val res = sel.optString("res_id", "").trim()
            if (res.isNotEmpty()) {
                val shortRes = res.substringAfter(":id/", res)
                snapshot.nodes.firstOrNull { it.res == shortRes || it.res == res }?.let { return it }
            }
        }
        if (action.has("x") && action.has("y")) {
            return findSmallestInteractiveAt(snapshot, action.optInt("x"), action.optInt("y"))
        }
        return null
    }

    private fun findSmallestInteractiveAt(snapshot: UiTreeSnapshot, x: Int, y: Int): UiNodeSummary? {
        return snapshot.nodes
            .filter { n ->
                n.bounds.size == 4 && x in n.bounds[0]..n.bounds[2] && y in n.bounds[1]..n.bounds[3] &&
                    (n.isInteractive() || n.src == "ocr")
            }
            .minByOrNull { n -> (n.bounds[2] - n.bounds[0]).coerceAtLeast(1) * (n.bounds[3] - n.bounds[1]).coerceAtLeast(1) }
    }

    private fun stripCjkCore(raw: String): String {
        var s = CURRENCY_REGEX.replace(raw, "")
            .replace(Regex("""[\s\d.,:：!！?？()（）\[\]【】+·\-—_]+"""), "")
            .trim()
        var changed = true
        while (changed && s.length > 2) {
            changed = false
            for (p in CJK_LEAD_INS) {
                if (s.startsWith(p) && s.length > p.length) {
                    s = s.removePrefix(p)
                    changed = true
                    break
                }
            }
        }
        return s
    }

    private fun isNavigationLabel(raw: String): Boolean {
        if (raw.isBlank()) return false
        if (raw.length > 22 && !CURRENCY_REGEX.containsMatchIn(raw)) return true
        if (CJK_NAV_NEGATIVES.any { raw.contains(it) }) return true
        val lower = raw.lowercase()
        val words = lower.split(Regex("""\W+""")).filter { it.isNotEmpty() }
        return words.any { it in EN_NAV_NEGATIVES }
    }

    private fun matchesPaymentLabel(raw: String): Boolean {
        if (raw.isBlank()) return false
        val core = stripCjkCore(raw)
        if (core.length <= 14 && CJK_PAYMENT_CORES.any { core == it || core.startsWith(it) || core.endsWith(it) }) {
            return true
        }
        val lower = raw.lowercase().trim()
        return lower.split(Regex("""\s+""")).size <= 6 && EN_PAYMENT_WORDS.any {
            lower == it || lower.startsWith("$it ") || lower.endsWith(" $it")
        }
    }

    private fun isGenericCommitLabel(raw: String): Boolean {
        if (raw.isBlank()) return false
        val core = stripCjkCore(raw)
        if (core in CJK_GENERIC_COMMITS) return true
        val lower = raw.lowercase().trim()
        return lower in EN_GENERIC_COMMITS
    }

    private fun matchesDestructiveLabel(raw: String): Boolean {
        if (raw.isBlank()) return false
        val core = stripCjkCore(raw)
        if (core.length <= 12 && CJK_DESTRUCTIVE_CORES.any { core == it || core.startsWith(it) || core.endsWith(it) }) {
            return true
        }
        val lower = raw.lowercase().trim()
        return lower.split(Regex("""\s+""")).size <= 5 && EN_DESTRUCTIVE_WORDS.any { lower == it.trim() || lower.startsWith("${it.trim()} ") }
    }

    private fun matchesSendLabel(raw: String): Boolean {
        if (raw.isBlank()) return false
        val core = stripCjkCore(raw)
        if (core in CJK_SEND_CORES) return true
        return raw.lowercase().trim() in EN_SEND_WORDS
    }

    private fun matchesResTokens(resLower: String, tokens: Set<String>): Boolean {
        if (resLower.isBlank()) return false
        if (resLower.contains("method") || resLower.contains("history") || resLower.contains("setting") || resLower.contains("status")) {
            return false
        }
        val parts = resLower.split(Regex("""[^a-z0-9]+""")).filter { it.isNotEmpty() }
        return tokens.any { tok ->
            val clean = tok.trim()
            if ('_' in clean) resLower.contains(clean) else clean in parts
        }
    }

    private fun isChatInputRowSend(target: UiNodeSummary, snapshot: UiTreeSnapshot): Boolean {
        val label = target.text.ifBlank { target.desc }.trim()
        val isSendWord = label == "发送" || label.equals("send", ignoreCase = true) || target.res.lowercase().contains("send")
        if (!isSendWord || target.bounds.size != 4) return false
        val ty = (target.bounds[1] + target.bounds[3]) / 2
        val hasEditableSameRow = snapshot.nodes.any { n ->
            "editable" in n.flags && n.bounds.size == 4 && kotlin.math.abs(((n.bounds[1] + n.bounds[3]) / 2) - ty) <= 85
        }
        return hasEditableSameRow || (snapshot.pkg in CHAT_PACKAGES && ty >= 480)
    }
}
