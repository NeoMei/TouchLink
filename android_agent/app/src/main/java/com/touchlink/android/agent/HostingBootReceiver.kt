package com.touchlink.android.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.touchlink.android.data.SettingsStore
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.model.RunMode

internal fun canResumeHostingAfterBoot(
    optedIn: Boolean, hosting: Boolean, paused: Boolean, settings: AgentSettings,
): Boolean = optedIn && hosting && !paused && settings.runMode == RunMode.REMOTE_SERVER &&
    settings.deviceId.isNotBlank() && settings.deviceToken.isNotBlank()

internal fun SettingsStore.bootResumeAllowed() = canResumeHostingAfterBoot(
    isBootResumeEnabled(), isRemoteHostingEnabled(), AgentRuntime.devicePaused.value, load(),
)

/** Only after credential storage becomes available. Never launch an activity from boot. */
class HostingBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED || AgentRuntime.remoteActive.value) return
        val store = SettingsStore(context)
        if (!store.isBootResumeEnabled() || !store.bootResumeAllowed()) return
        try {
            ContextCompat.startForegroundService(context, Intent(context, AgentForegroundService::class.java)
                .setAction(AgentForegroundService.ACTION_RESUME_AFTER_BOOT))
        } catch (e: IllegalStateException) {
            AgentRuntime.log("AGT", "系统未允许开机恢复，请在设备页手动接入")
        } catch (e: SecurityException) {
            AgentRuntime.log("AGT", "开机恢复权限不可用，请在设备页手动接入")
        }
    }
}
