package com.touchlink.android

import com.touchlink.android.model.AgentSettings
import com.touchlink.android.model.RunMode
import com.touchlink.android.model.TOUCHLINK_APP_ID
import com.touchlink.android.model.UNIHUB_ORIGIN
import org.json.JSONArray
import org.json.JSONObject

// Transport is the paired Android client's existing connection. No new timer or disk queue.
internal class AppUsage {
    private var owner: String? = null
    private var remote = false
    private var launchPending = false
    private var visibleSince: Long? = null
    private val pending = ArrayDeque<JSONObject>()

    private fun scope(settings: AgentSettings): String? = settings.deviceId.takeIf {
        it.isNotBlank() && settings.deviceToken.isNotBlank() &&
            settings.serverWsUrl == "wss://touchlink.quukk.com/ws/v1/device" &&
            settings.unihubOrigin.trimEnd('/') == UNIHUB_ORIGIN && settings.unihubAppId == TOUCHLINK_APP_ID
    }

    @Synchronized
    fun show(settings: AgentSettings, launch: Boolean, elapsed: Long, now: Long, visible: Boolean = true) {
        val next = scope(settings)
        if (next != owner) {
            reset()
            owner = next
            launchPending = next != null
        }
        if (owner == null) return
        // A still-connected service can hold settings from before the mode switch.
        remote = settings.runMode == RunMode.REMOTE_SERVER
        if (!remote || !visible) {
            hide(elapsed, now)
            if (launch) launchPending = true
            return
        }
        if (visibleSince != null) return
        visibleSince = elapsed
        if (launch || launchPending) add(JSONObject().put("name", "app_started").put("at", now))
        launchPending = false
    }

    @Synchronized
    fun hide(elapsed: Long, now: Long) {
        val start = visibleSince ?: return
        visibleSince = null
        val seconds = (elapsed - start) / 1000
        if (seconds in 1L..86400L) {
            add(JSONObject().put("name", "app_foreground").put("at", now).put("seconds", seconds))
        }
    }

    private fun add(item: JSONObject) {
        if (pending.size < 20) pending.addLast(item)
    }

    @Synchronized
    fun drain(settings: AgentSettings, now: Long): JSONArray? {
        if (!remote || settings.runMode != RunMode.REMOTE_SERVER || pending.isEmpty() ||
            owner == null || scope(settings) != owner) return null
        val batch = JSONArray()
        while (pending.isNotEmpty()) {
            val event = pending.removeFirst()
            if (now - event.getLong("at") in 0L..300000L) batch.put(event)
        }
        return batch.takeIf { it.length() > 0 }
    }

    @Synchronized
    fun reset() {
        pending.clear()
        visibleSince = null
        owner = null
        remote = false
        launchPending = false
    }
}

internal val appUsage = AppUsage()
