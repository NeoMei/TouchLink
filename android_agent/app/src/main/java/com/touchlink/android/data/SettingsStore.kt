package com.touchlink.android.data

import android.content.Context
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.model.UNIHUB_ORIGIN
import com.touchlink.android.model.appForAuthority
import com.touchlink.android.model.LlmProvider
import com.touchlink.android.model.RunMode
import com.touchlink.android.wechat.PermanentVerificationVaultSnapshot
import java.util.UUID

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("touchlink_prefs", Context.MODE_PRIVATE)

    // Private to this installation. Never put the proof in a URL, device model or diagnostics.
    @Synchronized
    fun installationKey(): String {
        val saved = prefs.getString("qr_installation_key", null)
        if (saved != null) return saved
        val key = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "")
        check(prefs.edit().putString("qr_installation_key", key).commit())
        return key
    }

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

        val rawWsUrl = prefs.getString("server_ws_url", "wss://touchlink.quukk.com/ws/v1/device")
            ?.trim()
            .orEmpty()
        val effectiveWsUrl = if (rawWsUrl.isEmpty() || rawWsUrl == "ws://192.168.1.100:8000/ws/v1/device") {
            "wss://touchlink.quukk.com/ws/v1/device"
        } else {
            rawWsUrl
        }

        val origin = prefs.getString("unihub_origin", null).orEmpty().trim().ifBlank { UNIHUB_ORIGIN }
        val previous = prefs.getString("unihub_app_id", null).orEmpty().trim()
        val appId = appForAuthority(origin, previous)
        if (previous != appId) {
            // Only the old UniHub bearer belongs to another application.
            prefs.edit().remove("unihub_access_token").putString("unihub_app_id", appId).apply()
        }
        return AgentSettings(
            runMode = runMode,
            serverWsUrl = effectiveWsUrl,
            deviceId = deviceId,
            deviceToken = prefs.getString("device_token", "") ?: "",
            poolName = prefs.getString("pool_name", "standard") ?: "standard",
            provider = provider,
            baseUrl = prefs.getString("base_url", "https://api.deepseek.com")
                ?: "https://api.deepseek.com",
            apiKey = prefs.getString("api_key", "") ?: "",
            model = prefs.getString("model", "deepseek-flash") ?: "deepseek-flash",
            maxSteps = prefs.getInt("max_steps", 20).coerceIn(1, 50),
            stepDelayMs = prefs.getLong("step_delay_ms", 900L).coerceIn(250L, 6000L),
            humanizeMode = prefs.getString("humanize_mode", "stealth") ?: "stealth",
            lastGoal = prefs.getString("last_goal", "打开设置查看当前电池电量")
                ?: "打开设置查看当前电池电量",
            sessionJwt = prefs.getString("session_jwt", "") ?: "",
            unihubAccessToken = prefs.getString("unihub_access_token", "") ?: "",
            unihubOrigin = origin,
            unihubAppId = appId,
            userDisplayName = prefs.getString("user_display_name", "") ?: "",
            userRole = prefs.getString("user_role", "") ?: "",
            wechatDualModeSameDevice = prefs.getBoolean("wechat_dual_mode_same_device", true),
            wechatCsCloneSlot = prefs.getString("wechat_cs_clone_slot", "primary") ?: "primary",
            wechatCsBoundName = prefs.getString("wechat_cs_bound_name", "") ?: "",
            wechatCsBoundId = prefs.getString("wechat_cs_bound_id", "") ?: "",
            wechatManagerDisplayName = prefs.getString("wechat_manager_display_name", "") ?: "",
            wechatBackfillTargetCustomer = prefs.getString("wechat_backfill_target_customer", "") ?: "",
            wechatCsSubscriptionId = prefs.getString("wechat_cs_subscription_id", "") ?: "",
            wechatCsBindingVersion = prefs.getInt("wechat_cs_binding_version", 0).coerceAtLeast(0),
        )
    }

    fun save(settings: AgentSettings) {
        val resetResume = settings.runMode != RunMode.REMOTE_SERVER ||
            settings.deviceId.trim() != prefs.getString("device_id", "") ||
            settings.deviceToken.trim() != prefs.getString("device_token", "") ||
            settings.serverWsUrl.trim() != prefs.getString("server_ws_url", "")
        prefs.edit()
            .apply { if (resetResume) remove("resume_after_boot") }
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
            .putString("session_jwt", settings.sessionJwt.trim())
            .putString("unihub_access_token", settings.unihubAccessToken.trim())
            .putString("unihub_origin", settings.unihubOrigin.trim())
            .putString("unihub_app_id", settings.unihubAppId.trim())
            .putString("user_display_name", settings.userDisplayName.trim())
            .putString("user_role", settings.userRole.trim())
            .putBoolean("wechat_dual_mode_same_device", settings.wechatDualModeSameDevice)
            .putString("wechat_cs_clone_slot", settings.wechatCsCloneSlot.trim().ifEmpty { "primary" })
            .putString("wechat_cs_bound_name", settings.wechatCsBoundName.trim())
            .putString("wechat_cs_bound_id", settings.wechatCsBoundId.trim())
            .putString("wechat_manager_display_name", settings.wechatManagerDisplayName.trim())
            .putString("wechat_backfill_target_customer", settings.wechatBackfillTargetCustomer.trim())
            .putString("wechat_cs_subscription_id", settings.wechatCsSubscriptionId.trim())
            .putInt("wechat_cs_binding_version", settings.wechatCsBindingVersion.coerceAtLeast(0))
            .apply()
    }

    fun clearSession() {
        prefs.edit()
            .remove("session_jwt")
            .remove("unihub_access_token")
            .remove("user_display_name")
            .remove("user_role")
            .apply()
    }

    fun saveRunMode(mode: RunMode) {
        prefs.edit().putString("run_mode", mode.name).apply()
    }

    fun saveLastGoal(goal: String) {
        prefs.edit().putString("last_goal", goal).apply()
    }

    fun isRemoteHostingEnabled(): Boolean = prefs.getBoolean("remote_hosting_enabled", false)

    fun setRemoteHostingEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("remote_hosting_enabled", enabled)
            .apply { if (!enabled) remove("resume_after_boot") }.apply()
    }

    fun isBootResumeEnabled(): Boolean = prefs.getBoolean("resume_after_boot", false)

    fun setBootResumeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("resume_after_boot", enabled && isRemoteHostingEnabled()).apply()
    }

    fun loadPermanentVerificationVault(): PermanentVerificationVaultSnapshot? {
        val raw = prefs.getString("permanent_wechat_verifications_json", "").orEmpty()
        return PermanentVerificationVaultSnapshot.fromJsonString(raw)
    }

    fun savePermanentVerificationVault(vault: PermanentVerificationVaultSnapshot?) {
        if (vault == null || vault.primaryWechatId.isBlank()) {
            prefs.edit().remove("permanent_wechat_verifications_json").apply()
        } else {
            prefs.edit().putString("permanent_wechat_verifications_json", vault.toJsonString()).apply()
        }
    }
}
