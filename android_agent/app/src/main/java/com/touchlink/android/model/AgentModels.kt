package com.touchlink.android.model

import org.json.JSONObject

enum class RunMode(val label: String) {
    REMOTE_SERVER("Server 托管"),
    LOCAL_STANDALONE("本机自主 Agent"),
}

enum class WsConnState(val label: String) {
    DISCONNECTED("未连接"),
    CONNECTING("连接 Server..."),
    CONNECTED("已建连，注册中..."),
    REGISTERED("已注册在线"),
}

enum class LlmProvider(val displayName: String) {
    OPENAI_COMPAT("OpenAI 兼容 (DeepSeek 1214/GLM/Qwen-VL)"),
    GEMINI("Google Gemini API"),
}

const val TOUCHLINK_APP_ID = "d68c0fb2-2465-4d8d-bb69-8db65d921602"
const val UNIHUB_ORIGIN = "https://unihub.quukk.com"

fun appForAuthority(origin: String, configured: String): String =
    if (origin.trim().trimEnd('/').equals(UNIHUB_ORIGIN, ignoreCase = true)) TOUCHLINK_APP_ID
    else configured.trim()

private val UNIHUB_URL_REGEX = Regex("https?://\\S*unihub\\S*", RegexOption.IGNORE_CASE)
private val UNIHUB_GUIVI_REGEX = Regex("归一\\s*[（(]?\\s*UniHub\\s*[）)]?", RegexOption.IGNORE_CASE)
private val UNIHUB_WORD_REGEX = Regex("unihub(?:\\.[a-z0-9.-]+)*", RegexOption.IGNORE_CASE)
private val UNIHUB_ENV_REGEX = Regex("UNIHUB_[A-Z0-9_]+", RegexOption.IGNORE_CASE)

fun sanitizePlatformErrorMessage(raw: String?): String {
    val msg = raw?.trim().orEmpty()
    if (msg.isEmpty()) return ""
    val lower = msg.lowercase()
    if ("not configured" in lower || "credentials missing" in lower || UNIHUB_ENV_REGEX.containsMatchIn(msg)) {
        return "灵指账号服务暂未就绪，请稍后重试"
    }
    if ("token does not match current touchlink user" in lower) {
        return "当前登录凭证与 TouchLink 账号不匹配，请重新登录"
    }
    if ("device session missing user.id" in lower || "exchange response missing userid" in lower) {
        return "登录会话校验失败，请重新登录"
    }
    if ("请使用" in msg && "touchlink" in lower && "unihub" in lower) {
        return "请重新登录灵指账号"
    }
    return msg
        .let { UNIHUB_URL_REGEX.replace(it, "灵指账号服务") }
        .let { UNIHUB_GUIVI_REGEX.replace(it, "灵指账号") }
        .let { UNIHUB_WORD_REGEX.replace(it, "灵指账号") }
        .replace("归一", "灵指")
        .trim()
}

data class AgentSettings(
    val runMode: RunMode = RunMode.REMOTE_SERVER,
    val serverWsUrl: String = "wss://touchlink.quukk.com/ws/v1/device",
    val deviceId: String = "",
    val deviceToken: String = "",
    val poolName: String = "standard",
    val provider: LlmProvider = LlmProvider.OPENAI_COMPAT,
    val baseUrl: String = "https://api.deepseek.com",
    val apiKey: String = "",
    val model: String = "deepseek-flash",
    val maxSteps: Int = 20,
    val stepDelayMs: Long = 900L,
    val humanizeMode: String = "stealth", // stealth | natural | off
    val lastGoal: String = "打开设置查看当前电池电量",
    // Platform & UniHub unified session
    val sessionJwt: String = "",
    val unihubAccessToken: String = "",
    val unihubOrigin: String = "https://unihub.quukk.com",
    val unihubAppId: String = TOUCHLINK_APP_ID,
    val userDisplayName: String = "",
    val userRole: String = "",
    // WeChat CS same-device dual-WeChat isolation config (role config is never source proof)
    val wechatDualModeSameDevice: Boolean = true,
    val wechatCsCloneSlot: String = "primary",
    val wechatCsBoundName: String = "",
    val wechatCsBoundId: String = "",
    val wechatManagerDisplayName: String = "",
    val wechatBackfillTargetCustomer: String = "",
    val wechatCsSubscriptionId: String = "",
    val wechatCsBindingVersion: Int = 0,
) {
    fun serverHttpBase(): String {
        val raw = serverWsUrl.trim()
        val http = when {
            raw.startsWith("wss://") -> "https://" + raw.removePrefix("wss://")
            raw.startsWith("ws://") -> "http://" + raw.removePrefix("ws://")
            raw.startsWith("http://") || raw.startsWith("https://") -> raw
            else -> "http://$raw"
        }
        val idx = http.indexOf("/ws/")
        return (if (idx > 0) http.substring(0, idx) else http).trimEnd('/')
    }
}

enum class BleConnState(val label: String) {
    DISCONNECTED("未连接"),
    SCANNING("搜索 TouchLink..."),
    CONNECTING("连接 GATT..."),
    READY("已就绪 (GATT)"),
}

data class HybridAgentDecision(
    val decision: String, // act | observe_vision | done | human_intervention | fail
    val thought: String,
    val reflection: String = "",
    val plan: List<String> = emptyList(),
    val memoryNote: String = "",
    val expectedOutcome: String = "",
    val executor: String = "auto", // auto | intent | a11y | esp32
    val action: JSONObject? = null,
    val finalAnswer: String = "",
)

data class LogLine(
    val time: String,
    val tag: String,
    val message: String,
)

data class BlueprintItem(
    val id: String,
    val code: String,
    val name: String,
    val description: String,
    val sourceType: String,
    val visibility: String,
    val targetPackages: List<String>,
)

data class BountyItem(
    val id: String,
    val blueprintId: String,
    val blueprintName: String,
    val publisherName: String,
    val title: String,
    val description: String,
    val visibility: String,
    val dispatchMode: String,
    val quotaTotal: Int,
    val quotaClaimed: Int,
    val quotaCompleted: Int,
    val remainingQuota: Int,
    val rewardCents: Int,
    val hwBonusCents: Int,
    val verifyMode: String,
    val status: String,
    val deviceEligible: Boolean = true,
    val ineligibleReason: String = "",
)

data class ExecutionItem(
    val id: String,
    val bountyId: String,
    val bountyTitle: String,
    val status: String,
    val stepCount: Int,
    val maxSteps: Int,
    val rewardCents: Int,
    val outputResultJson: String,
    val errorMessage: String,
    val reviewStatus: String = "",
    val rewardStatus: String = "",
    val rewardAmountCents: Int = 0,
)

data class WalletSummary(
    val availableCents: Int = 0,
    val frozenEscrowCents: Int = 0,
    val pendingClaimCents: Int = 0,
    val totalEarnedCents: Int = 0,
    val claimableCount: Int = 0,
    val tokenCredits: Int = 0,
)

data class StoreSkuItem(
    val skuId: String,
    val category: String, // bounty_fund | ai_token | hardware
    val name: String,
    val badge: String,
    val priceCents: Int,
    val originalPriceCents: Int,
    val highlight: String,
    val description: String,
    val requiresShipping: Boolean,
)

data class StoreCheckoutResult(
    val orderId: String,
    val orderNo: String,
    val title: String,
    val totalCents: Int,
    val provider: String,
    val codeUrl: String,
    val canDevComplete: Boolean,
)

data class RecordedActionItem(
    val id: String,
    val op: String, // open_app | tap | long_click | set_text | swipe | extract_text | clipboard_get
    val name: String,
    val pkg: String = "",
    val text: String = "",
    val resId: String = "",
    val desc: String = "",
    val cls: String = "",
    val x: Int = 500,
    val y: Int = 500,
    val waitAfterMs: Int = 900,
    val isVariable: Boolean = false,
    val varName: String = "",
    val isExtract: Boolean = false,
    val extractKey: String = "",
)
