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
    OPENAI_COMPAT("OpenAI 兼容 (GLM/Qwen-VL/豆包/GPT)"),
    GEMINI("Google Gemini API"),
}

data class AgentSettings(
    val runMode: RunMode = RunMode.REMOTE_SERVER,
    val serverWsUrl: String = "ws://192.168.1.100:8000/ws/v1/device",
    val deviceId: String = "",
    val deviceToken: String = "",
    val poolName: String = "standard",
    val provider: LlmProvider = LlmProvider.OPENAI_COMPAT,
    val baseUrl: String = "https://open.bigmodel.cn/api/coding/paas/v4",
    val apiKey: String = "",
    val model: String = "glm-5.3-flash",
    val maxSteps: Int = 20,
    val stepDelayMs: Long = 900L,
    val humanizeMode: String = "stealth", // stealth | natural | off
    val lastGoal: String = "打开设置查看当前电池电量",
)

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
