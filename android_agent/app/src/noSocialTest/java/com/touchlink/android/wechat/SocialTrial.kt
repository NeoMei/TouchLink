package com.touchlink.android.wechat

import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.net.RpcDispatcher

/** The normal APK never carries the trial runner, targets or dispatch logic. */
@Suppress("UNUSED_PARAMETER")
internal object SocialTrial {
    fun isDetail(activity: String) = false
    fun posted(signal: WeChatNotificationSignal) = Unit
    suspend fun visit(
        svc: AgentAccessibilityService, rpc: RpcDispatcher,
        home: WeChatOcrChatNavigator.WindowOcrFrame, available: () -> Boolean,
    ): Boolean = false
}
