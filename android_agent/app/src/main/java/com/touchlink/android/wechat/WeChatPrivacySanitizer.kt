package com.touchlink.android.wechat

object WeChatPrivacySanitizer {
    private val WXID_REGEX = Regex("\\bwxid_[A-Za-z0-9_-]{3,}\\b", RegexOption.IGNORE_CASE)
    private val WECHAT_ID_KV_REGEX = Regex("(微信号|WeChat\\s*ID|verified_wechat_id|stable_contact_id|wechat_id|wechat_account_name|account_name|username|user_name)\\s*[:：=]?\\s*\"?([A-Za-z0-9_.*-]{3,64}|[^\"\\s,;}\\]）]{2,64})\"?", RegexOption.IGNORE_CASE)
    private val JSON_SENSITIVE_KV_REGEX = Regex("\"(wechat_id|wechat_account_name|account_name|username|user_name|device_token|session_jwt|access_token|unihub_access_token)\"\\s*:\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val PAIRING_KV_REGEX = Regex("(配对码|pairing_code)\\s*[:：=「]?\\s*([A-Za-z0-9]{4,16})」?", RegexOption.IGNORE_CASE)
    private val BINDING_CMD_REGEX = Regex("绑定[\\s\\u3000]+([A-Za-z0-9]{4,16})")
    private val SECRET_KV_REGEX = Regex("(Bearer\\s+|device_token=|deviceToken=|api_key=|apiKey=|session_jwt=|access_token=|unihub_access_token=|token=|secret=)([A-Za-z0-9._-]{4,})", RegexOption.IGNORE_CASE)
    private val JWT_REGEX = Regex("\\beyJ[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{3,}\\b")
    private val SK_KEY_REGEX = Regex("\\bsk-[A-Za-z0-9_-]{6,}\\b")
    private val BRACKETED_VALUE_REGEX = Regex("「[^」]{1,64}」")

    fun redact(raw: String, sensitiveValues: Collection<String> = emptyList()): String {
        var out = raw
        for (secret in sensitiveValues) {
            val clean = secret.trim()
            if (clean.length >= 2) {
                out = out.replace(clean, "***")
            }
        }
        out = JWT_REGEX.replace(out, "[凭据已脱敏]")
        out = JSON_SENSITIVE_KV_REGEX.replace(out) { m -> "\"${m.groupValues[1]}\":\"***\"" }
        out = WXID_REGEX.replace(out, "[微信号已脱敏]")
        out = WECHAT_ID_KV_REGEX.replace(out) { m -> "${m.groupValues[1]}:[已脱敏]" }
        out = PAIRING_KV_REGEX.replace(out) { m -> "${m.groupValues[1]}:[已脱敏]" }
        out = BINDING_CMD_REGEX.replace(out, "绑定 [已脱敏]")
        out = SECRET_KV_REGEX.replace(out) { m -> "${m.groupValues[1]}***" }
        out = SK_KEY_REGEX.replace(out, "sk-***")
        return out
    }

    fun safeErrorSummary(err: Throwable?, sensitiveValues: Collection<String> = emptyList()): String {
        val raw = err?.message.orEmpty().trim()
        if (raw.isEmpty()) {
            return err?.javaClass?.simpleName ?: "请求失败"
        }
        return redactStrictWeChatMessage(raw, sensitiveValues)
    }

    fun redactStrictWeChatMessage(raw: String, sensitiveValues: Collection<String> = emptyList()): String {
        val step1 = redact(raw, sensitiveValues)
        return BRACKETED_VALUE_REGEX.replace(step1, "[已脱敏]")
    }
}
