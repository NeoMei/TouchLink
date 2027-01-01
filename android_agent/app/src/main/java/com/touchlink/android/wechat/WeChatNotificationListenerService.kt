package com.touchlink.android.wechat

import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.touchlink.android.agent.AgentRuntime
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Public-API notification isolation listener.
 * Uses OS-stamped StatusBarNotification.user (UserHandle) vs Process.myUserHandle()
 * to isolate Primary WeChat (user 0) from Clone WeChat (e.g. user 999).
 * Clone notifications are dropped immediately without reading or logging content.
 */
class WeChatNotificationListenerService : NotificationListenerService() {
    private data class CachedChatIntent(
        val pendingIntent: PendingIntent,
        val postTimeMs: Long,
        val recordedAtMs: Long,
    )

    companion object {
        private val rebindLock = Any()
        private var owner: WeChatNotificationListenerService? = null
        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()
        private val recentPrimaryChatIntents = ConcurrentHashMap<String, CachedChatIntent>()

        private val TITLE_COUNT_PREFIX_RE = Regex("""^\[\d+条\]\s*""")

        private fun normalizeTitleKey(raw: String): String =
            raw.trim().replace(TITLE_COUNT_PREFIX_RE, "").trim()

        fun ensureComponentEnabled(context: Context) {
            runCatching {
                val appContext = context.applicationContext ?: context
                val component = ComponentName(appContext, WeChatNotificationListenerService::class.java)
                val pm = appContext.packageManager
                if (pm.getComponentEnabledSetting(component) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                    pm.setComponentEnabledSetting(
                        component,
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP,
                    )
                    AgentRuntime.log("ISO", "检测到微信通知监听组件处于禁用态，已自动恢复启用")
                }
            }
        }

        fun requestRebindIfEnabled(
            context: Context,
            toggleComponentFallback: Boolean = false,
        ): Boolean {
            if (_connected.value) return false
            val appContext = context.applicationContext ?: context
            if (!WeChatIsolationController.isNotificationListenerEnabled(appContext)) return false
            return synchronized(rebindLock) {
                if (_connected.value || !WeChatIsolationController.isNotificationListenerEnabled(appContext)) return@synchronized false
                val component = ComponentName(appContext, WeChatNotificationListenerService::class.java)
                if (toggleComponentFallback) {
                    runCatching {
                        val pm = appContext.packageManager
                        try {
                            pm.setComponentEnabledSetting(
                                component,
                                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                                PackageManager.DONT_KILL_APP,
                            )
                        } finally {
                            pm.setComponentEnabledSetting(
                                component,
                                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                                PackageManager.DONT_KILL_APP,
                            )
                        }
                        requestRebind(component)
                        AgentRuntime.log("ISO", "已通过组件状态翻转请求系统强制重绑微信通知监听服务")
                        true
                    }.onFailure { err ->
                        ensureComponentEnabled(appContext)
                        AgentRuntime.log("ISO", "强制翻转组件重绑微信通知监听失败: ${err::class.simpleName}")
                    }.getOrDefault(false)
                } else {
                    ensureComponentEnabled(appContext)
                    runCatching {
                        requestRebind(component)
                        AgentRuntime.log("ISO", "已请求系统重新绑定微信通知监听服务")
                        true
                    }.onFailure { err ->
                        AgentRuntime.log("ISO", "请求重新绑定微信通知监听失败: ${err::class.simpleName}")
                    }.getOrDefault(false)
                }
            }
        }

        fun tryOpenRecentPrimaryChatIntent(
            title: String, maxAgeMs: Long = 45_000L, expectedPost: Long? = null,
        ): Boolean {
            val cleanTitle = normalizeTitleKey(title)
            if (cleanTitle.isEmpty()) return false
            val now = System.currentTimeMillis()
            val entry = recentPrimaryChatIntents[cleanTitle] ?: return false
            if (now - entry.recordedAtMs > maxAgeMs) {
                recentPrimaryChatIntents.remove(cleanTitle, entry)
                return false
            }
            if (!PatrolRecovery.matchesNotificationIntent(
                    now, entry.postTimeMs, expectedPost ?: entry.postTimeMs, entry.pendingIntent.creatorPackage,
                    entry.pendingIntent.creatorUserHandle == Process.myUserHandle(),
                )
            ) return false
            if (expectedPost != null && !recentPrimaryChatIntents.remove(cleanTitle, entry)) return false
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val opts = ActivityOptions.makeBasic().apply {
                        pendingIntentBackgroundActivityStartMode =
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    }
                    entry.pendingIntent.send(null, 0, null, null, null, null, opts.toBundle())
                } else {
                    entry.pendingIntent.send()
                }
                true
            }.getOrDefault(false)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        owner = this
        _connected.value = true
        WeChatIsolationController.onNotificationListenerStateChanged(true)
        // A rebind need not replay onNotificationPosted. Only wake the verified OCR path.
        // Never report these active notifications as new events or extend their original TTL.
        val profile = WeChatIsolationController.getActiveManagedProfile()
        if (!profile.active || profile.cloneSlot != "primary" || profile.syncedAtMs <= 0L) return
        val now = System.currentTimeMillis()
        runCatching { activeNotifications }.getOrNull().orEmpty()
            .filter { it.packageName == "com.tencent.mm" && it.postTime >= profile.syncedAtMs &&
                PatrolRecovery.freshWake(now, it.postTime) && it.user == Process.myUserHandle() }
            .sortedBy { it.postTime }.takeLast(16)
            .forEach { item ->
                if (owner !== this || profile != WeChatIsolationController.getActiveManagedProfile()) return
                val signal = parseWeChatStatusBarNotification(item, cacheContentIntent = false) ?: return@forEach
                if (PatrolRecovery.acceptWake(now, signal.postTimeMs, signal.matchesPrimaryUserHandle,
                        signal.androidUserId, signal.isGroupConversation)) {
                    WeChatIsolationController.onPrimaryNotificationWakeOnly(signal)
                }
            }
    }

    private fun detach() {
        // A late destroy from a previous binding must not clear a newer listener.
        if (owner !== this) return
        owner = null
        _connected.value = false
        recentPrimaryChatIntents.clear()
        WeChatIsolationController.onNotificationListenerStateChanged(false)
        requestRebindIfEnabled(this)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        detach()
    }

    override fun onDestroy() {
        detach()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn?.packageName == WECHAT_PACKAGE) WeChatAttachmentSender.interrupt()
        val parsed = parseWeChatStatusBarNotification(sbn, cacheContentIntent = true) ?: return
        WeChatIsolationController.onStatusBarWeChatNotification(parsed)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // When a customer message is read on another logged-in client (Mac / PC / iPad WeChat),
        // WeChat cancels the status-bar notification on Android and clears the HomeList red dot.
        // Waking AutoDutyWatcher here ensures cross-client-read messages are still checked immediately.
        val parsed = parseWeChatStatusBarNotification(sbn, cacheContentIntent = false) ?: return
        if (parsed.matchesPrimaryUserHandle == true) {
            WeChatIsolationController.onPrimaryNotificationWakeOnly(parsed)
        }
    }

    private fun parseWeChatStatusBarNotification(
        sbn: StatusBarNotification?,
        cacheContentIntent: Boolean,
    ): WeChatNotificationSignal? {
        if (sbn == null) return null
        val pkg = sbn.packageName?.trim().orEmpty()
        if (!WeChatInAppAccountDetector.isWeChatPackage(pkg)) return null

        val sbnUser = sbn.user
        val myUser = Process.myUserHandle()
        val matchesPrimary = sbnUser == myUser
        val androidUserId = if (sbn.uid >= 0) sbn.uid / 100_000 else null

        // Fail closed before reading any notification extras if not from Primary UserHandle!
        if (!matchesPrimary) {
            return WeChatNotificationSignal(
                pkg = pkg,
                fromNotificationListener = true,
                matchesPrimaryUserHandle = false,
                androidUserId = androidUserId,
                postTimeMs = sbn.postTime,
            )
        }

        val notif = sbn.notification
        val extras = notif?.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val isGroup = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && extras?.containsKey(Notification.EXTRA_IS_GROUP_CONVERSATION) == true) {
            extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)
        } else {
            null
        }
        val fullText = bigText.ifBlank { text }

        if (title.isEmpty() && fullText.isEmpty()) return null

        val contentIntent = notif?.contentIntent
        val normalizedKey = normalizeTitleKey(title)
        if (cacheContentIntent && androidUserId == 0 && normalizedKey.isNotEmpty() &&
            isGroup != true && contentIntent != null
        ) {
            val now = System.currentTimeMillis()
            recentPrimaryChatIntents[normalizedKey] = CachedChatIntent(
                pendingIntent = contentIntent,
                postTimeMs = sbn.postTime,
                recordedAtMs = now,
            )
            if (recentPrimaryChatIntents.size > 24) {
                val cutoff = now - 60_000L
                recentPrimaryChatIntents.entries.removeIf { it.value.recordedAtMs < cutoff }
            }
        }

        return WeChatNotificationSignal(
            pkg = pkg,
            fromNotificationListener = true,
            matchesPrimaryUserHandle = true,
            androidUserId = androidUserId,
            title = title,
            text = text.take(160),
            fullText = fullText,
            isGroupConversation = isGroup,
            postTimeMs = sbn.postTime,
            // Public StatusBarNotification does not provide immutable WeChat wxid.
            stableContactId = "",
            sourceMsgId = sbn.key.orEmpty(),
        )
    }
}

/** Package replacement can leave an authorized listener disconnected before hosting starts. */
class NotificationRebindReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            WeChatNotificationListenerService.requestRebindIfEnabled(context)
        }
    }
}
