package com.touchlink.android.wechat

import android.content.ComponentName
import android.content.Context
import android.content.pm.LauncherApps
import android.os.Build
import android.os.Process
import android.os.UserManager
import android.provider.Settings
import com.touchlink.android.a11y.UiTreeSnapshot
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.AgentSettings
import org.json.JSONObject

object WeChatIsolationController {
    val engine = WeChatGuardEngine()

    @Volatile
    private var eventForwarder: ((eventType: String, payload: JSONObject) -> Unit)? = null

    @Volatile
    private var contactVerifyListener: ((ContactVerificationResult) -> Unit)? = null

    fun setNotificationForwarder(forwarder: ((eventType: String, payload: JSONObject) -> Unit)?) {
        eventForwarder = forwarder
    }

    fun setContactVerificationListener(listener: ((ContactVerificationResult) -> Unit)?) {
        contactVerifyListener = listener
    }

    fun pushDeviceEvent(eventType: String, payload: JSONObject) {
        eventForwarder?.invoke(eventType, payload)
    }

    fun updateRuntimeVerification(decision: GuardDecision) {
        AgentRuntime.setWechatVerification(
            verified = decision.allowed &&
                decision.source == WeChatWindowSource.PRIMARY_VERIFIED &&
                decision.inAppAccountVerified &&
                decision.observedWechatId.isNotBlank(),
            wechatId = decision.observedWechatId,
        )
        val activeContact = engine.getActiveVerifiedContact()
        AgentRuntime.setWechatContactVerification(
            verified = activeContact != null,
            stableId = activeContact?.stableContactId.orEmpty(),
            displayName = activeContact?.displayTitle.orEmpty(),
        )
    }

    fun onPassiveContactVerificationStep(windowInput: WindowObservationInput): ContactVerificationResult? {
        if (!engine.hasPendingContactVerification()) return null
        val res = engine.stepContactVerification(windowInput)
        updateContactRuntimeState(res)
        contactVerifyListener?.invoke(res)
        return res
    }

    fun updateContactRuntimeState(res: ContactVerificationResult) {
        val sess = res.session
        if (res.ok && sess != null) {
            AgentRuntime.setWechatContactVerification(true, sess.stableContactId, sess.displayTitle)
            AgentRuntime.setWechatContactVerifyStatus(res.reasonZh)
        } else {
            val active = engine.getActiveVerifiedContact()
            AgentRuntime.setWechatContactVerification(
                verified = active != null,
                stableId = active?.stableContactId.orEmpty(),
                displayName = active?.displayTitle.orEmpty(),
            )
            if (res.reasonZh.isNotBlank()) {
                AgentRuntime.setWechatContactVerifyStatus(
                    if (res.errorCode.isNotBlank()) "${res.errorCode}: ${res.reasonZh}" else res.reasonZh
                )
            }
        }
    }

    fun syncSettings(settings: AgentSettings) {
        engine.updateConfig(
            WeChatIsolationConfig(
                sameDeviceDualMode = settings.wechatDualModeSameDevice,
                csSlot = settings.wechatCsCloneSlot,
                managerSlot = "clone",
                boundAccountName = settings.wechatCsBoundName,
                boundWechatId = settings.wechatCsBoundId,
                managerDisplayName = settings.wechatManagerDisplayName,
            )
        )
    }

    fun refreshSystemProbe(context: Context): ProfileProbeSnapshot {
        val myUser = Process.myUserHandle()
        val myUserId = runCatching { Process.myUid() / 100_000 }.getOrDefault(0)
        val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
        val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager

        val profiles = runCatching {
            launcherApps?.profiles ?: userManager?.userProfiles ?: listOf(myUser)
        }.getOrDefault(listOf(myUser))

        var wechatProfiles = 0
        var cloneDetected = false
        val details = mutableListOf<String>()

        for (profile in profiles) {
            val hasWeChat = runCatching {
                launcherApps?.getActivityList(WECHAT_PACKAGE, profile)?.isNotEmpty() == true
            }.getOrDefault(false)
            if (hasWeChat) {
                wechatProfiles++
            }
            val userType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && launcherApps != null) {
                runCatching { launcherApps.getLauncherUserInfo(profile)?.userType.orEmpty() }.getOrDefault("")
            } else {
                ""
            }
            val isCloneType = userType == UserManager.USER_TYPE_PROFILE_CLONE
            if (hasWeChat && (profile != myUser || isCloneType)) {
                cloneDetected = true
            }
            details.add("${profile}(wx=$hasWeChat${if (userType.isNotEmpty()) ",type=$userType" else ""})")
        }

        val listenerEnabledInSettings = isNotificationListenerEnabled(context)
        if (!listenerEnabledInSettings && !WeChatNotificationListenerService.connected.value) {
            engine.setNotificationListenerConnected(false)
        } else if (WeChatNotificationListenerService.connected.value) {
            engine.setNotificationListenerConnected(true)
        }

        val probe = ProfileProbeSnapshot(
            profilesWithWeChatCount = wechatProfiles,
            cloneProfileDetected = cloneDetected,
            primaryUserId = myUserId,
            probeMethod = if (launcherApps != null) "launcher_apps" else "unavailable",
            probeDetail = details.joinToString("; "),
        )
        engine.updateProfileProbe(probe)
        return probe
    }

    fun isNotificationListenerEnabled(context: Context): Boolean {
        val enabled = runCatching {
            Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
        }.getOrDefault("")
        val flat = ComponentName(context, WeChatNotificationListenerService::class.java).flattenToString()
        val shortFlat = ComponentName(context, WeChatNotificationListenerService::class.java).flattenToShortString()
        return enabled.contains(flat) || enabled.contains(shortFlat)
    }

    fun onNotificationListenerStateChanged(connected: Boolean) {
        engine.setNotificationListenerConnected(connected)
        AgentRuntime.log("ISO", if (connected) "微信通知 UserHandle 隔离监听已连接" else "微信通知 UserHandle 隔离监听已断开")
    }

    fun onStatusBarWeChatNotification(signal: WeChatNotificationSignal) {
        val res = engine.evaluateNotification(signal)
        if (!res.allowed) {
            // Never log clone or unknown notification title/text!
            AgentRuntime.log("ISO", "[${res.dropReasonCode}] ${res.dropReasonZh}")
            return
        }
        val payload = res.eventPayload ?: return
        eventForwarder?.invoke("NOTIFICATION_RECEIVED", payload)
    }

    fun onA11yNotificationDropped(nowMs: Long) {
        val res = engine.onUnverifiedA11yWeChatNotification(nowMs)
        AgentRuntime.log("ISO", "[${res.dropReasonCode}] ${res.dropReasonZh}")
    }

    fun evaluateCapabilities(context: Context, a11yEnabled: Boolean): WeChatCapabilityReport {
        refreshSystemProbe(context)
        return engine.evaluateCapabilities(a11yEnabled = a11yEnabled)
    }

    fun toWindowInput(
        snapshot: UiTreeSnapshot?,
        fallbackPkg: String,
        fallbackActivity: String,
        windowTitle: String,
        windowId: Int,
        hasFocusedEditable: Boolean,
    ): WindowObservationInput {
        return WindowObservationInput(
            pkg = snapshot?.pkg?.ifBlank { fallbackPkg } ?: fallbackPkg,
            activity = snapshot?.activity?.ifBlank { fallbackActivity } ?: fallbackActivity,
            windowTitle = windowTitle,
            windowId = windowId,
            nodeCount = snapshot?.nodes?.size ?: 0,
            imeVisible = snapshot?.imeVisible ?: false,
            hasFocusedEditable = hasFocusedEditable,
            nodes = snapshot?.nodes ?: emptyList(),
            osWindowUserMatchPrimary = null, // Public AccessibilityWindowInfo does not expose UserHandle
        )
    }
}
