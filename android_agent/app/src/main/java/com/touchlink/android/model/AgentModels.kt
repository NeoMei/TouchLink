package com.touchlink.android.model

enum class RunMode(val label: String) {
    REMOTE_SERVER("Server 托管"),
    LOCAL_STANDALONE("本地调试"),
}

enum class WsConnState(val label: String) {
    DISCONNECTED("未连接"),
    CONNECTING("连接 Server..."),
    CONNECTED("已建连，注册中..."),
    REGISTERED("已注册在线"),
}

enum class LlmProvider(val displayName: String) {
    OPENAI_COMPAT("OpenAI 兼容 (Qwen-VL/豆包/GPT)"),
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
    val maxSteps: Int = 15,
    val stepDelayMs: Long = 1600L,
    val lastGoal: String = "回到桌面，打开设置并查看电池信息",
)

enum class BleConnState(val label: String) {
    DISCONNECTED("未连接"),
    SCANNING("搜索 TouchLink..."),
    CONNECTING("连接 GATT..."),
    READY("已就绪 (GATT)"),
}

data class AgentAction(
    val thought: String,
    val cmd: String,
    val x: Int = 500,
    val y: Int = 500,
    val x1: Int = 500,
    val y1: Int = 750,
    val x2: Int = 500,
    val y2: Int = 250,
    val ms: Int = 260,
    val text: String = "",
    val submit: Boolean = false,
    val act: String = "",
    val waitMs: Long = 1000L,
)

data class LogLine(
    val time: String,
    val tag: String,
    val message: String,
)
