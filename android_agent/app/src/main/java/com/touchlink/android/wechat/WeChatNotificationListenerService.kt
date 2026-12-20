package com.touchlink.android.wechat

import android.app.Notification
import android.os.Build
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Public-API notification isolation listener.
 * Uses OS-stamped StatusBarNotification.user (UserHandle) vs Process.myUserHandle()
 * to isolate Primary WeChat (user 0) from Clone WeChat (e.g. user 999).
 * Clone notifications are dropped immediately without reading or logging content.
 */
class WeChatNotificationListenerService : NotificationListenerService() {
    companion object {
        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        _connected.value = true
        WeChatIsolationController.onNotificationListenerStateChanged(true)
    }

    override fun onListenerDisconnected() {
        _connected.value = false
        WeChatIsolationController.onNotificationListenerStateChanged(false)
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName?.trim().orEmpty()
        if (!WeChatInAppAccountDetector.isWeChatPackage(pkg)) return

        val sbnUser = sbn.user
        val myUser = Process.myUserHandle()
        val matchesPrimary = sbnUser == myUser
        val androidUserId = if (sbn.uid >= 0) sbn.uid / 100_000 else null

        // Fail closed before reading any notification extras if not from Primary UserHandle!
        if (!matchesPrimary) {
            WeChatIsolationController.onStatusBarWeChatNotification(
                WeChatNotificationSignal(
                    pkg = pkg,
                    fromNotificationListener = true,
                    matchesPrimaryUserHandle = false,
                    androidUserId = androidUserId,
                    postTimeMs = sbn.postTime,
                )
            )
            return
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

        if (title.isEmpty() && fullText.isEmpty()) return

        WeChatIsolationController.onStatusBarWeChatNotification(
            WeChatNotificationSignal(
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
        )
    }
}
