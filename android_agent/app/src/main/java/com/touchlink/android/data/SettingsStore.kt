package com.touchlink.android.data

import android.content.Context
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.model.LlmProvider
import com.touchlink.android.model.RunMode
import java.util.UUID

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("touchlink_prefs", Context.MODE_PRIVATE)

    fun load(): AgentSettings {
        val runModeName = prefs.getString("run_mode", RunMode.REMOTE_SERVER.name)
        val runMode = runCatching { RunMode.valueOf(runModeName ?: "") }
            .getOrDefault(RunMode.REMOTE_SERVER)

        var deviceId = prefs.getString("device_id", "").orEmpty().trim()
        if (deviceId.isEmpty()) {
            deviceId = "touchlink-" + UUID.randomUUID().toString().replace("-", "").take(8)
            prefs.edit().putString("device_id", deviceId).apply()
        }

        val providerName = prefs.getString("provider", LlmProvider.OPENAI_COMPAT.name)
        val provider = runCatching { LlmProvider.valueOf(providerName ?: "") }
            .getOrDefault(LlmProvider.OPENAI_COMPAT)

        return AgentSettings(
            runMode = runMode,
            serverWsUrl = prefs.getString("server_ws_url", "ws://192.168.1.100:8000/ws/v1/device")
                ?: "ws://192.168.1.100:8000/ws/v1/device",
            deviceId = deviceId,
            deviceToken = prefs.getString("device_token", "") ?: "",
            poolName = prefs.getString("pool_name", "standard") ?: "standard",
            provider = provider,
            baseUrl = prefs.getString("base_url", "https://open.bigmodel.cn/api/coding/paas/v4")
                ?: "https://open.bigmodel.cn/api/coding/paas/v4",
            apiKey = prefs.getString("api_key", "") ?: "",
            model = prefs.getString("model", "glm-5.3-flash") ?: "glm-5.3-flash",
            maxSteps = prefs.getInt("max_steps", 20).coerceIn(1, 50),
            stepDelayMs = prefs.getLong("step_delay_ms", 900L).coerceIn(250L, 6000L),
            humanizeMode = prefs.getString("humanize_mode", "stealth") ?: "stealth",
            lastGoal = prefs.getString("last_goal", "打开设置查看当前电池电量")
                ?: "打开设置查看当前电池电量",
        )
    }

    fun save(settings: AgentSettings) {
        prefs.edit()
            .putString("run_mode", settings.runMode.name)
            .putString("server_ws_url", settings.serverWsUrl.trim())
            .putString("device_id", settings.deviceId.trim())
            .putString("device_token", settings.deviceToken.trim())
            .putString("pool_name", settings.poolName.trim().ifEmpty { "standard" })
            .putString("provider", settings.provider.name)
            .putString("base_url", settings.baseUrl.trim())
            .putString("api_key", settings.apiKey.trim())
            .putString("model", settings.model.trim())
            .putInt("max_steps", settings.maxSteps)
            .putLong("step_delay_ms", settings.stepDelayMs)
            .putString("humanize_mode", settings.humanizeMode)
            .putString("last_goal", settings.lastGoal)
            .apply()
    }

    fun saveRunMode(mode: RunMode) {
        prefs.edit().putString("run_mode", mode.name).apply()
    }

    fun saveLastGoal(goal: String) {
        prefs.edit().putString("last_goal", goal).apply()
    }
}
