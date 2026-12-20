package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import org.json.JSONArray
import org.json.JSONObject

const val WECHAT_PACKAGE = "com.tencent.mm"

enum class WeChatSlot(val wire: String) {
    PRIMARY("primary"),
    CLONE("clone"),
    UNKNOWN("unknown"),
}

enum class WeChatWindowSource(val wire: String) {
    NON_WECHAT("non_wechat"),
    DUAL_APP_CHOOSER("dual_app_chooser"),
    PRIMARY_VERIFIED("primary_verified"),
    CLONE_B("clone_b"),
    UNKNOWN("unknown"),
}

enum class WeChatActionKind {
    SAFE_READONLY,
    SWITCH_APP,
    CLICK_OR_GESTURE,
    INPUT_OR_SEND,
}

enum class InAppAccountStatus {
    NOT_APPLICABLE,
    UNOBSERVABLE,
    UNCONFIGURED_EXPECTED_ID,
    MATCHED,
    SWITCHED,
    SWITCH_UI_ACTIVE,
}

data class WeChatIsolationConfig(
    val sameDeviceDualMode: Boolean = true,
    val csSlot: String = "primary",
    val managerSlot: String = "clone",
    val boundAccountName: String = "",
    val boundWechatId: String = "",
    val managerDisplayName: String = "",
    val meTabProofTtlMs: Long = 120_000L,
) {
    val isActive: Boolean
        get() = sameDeviceDualMode || boundAccountName.isNotBlank() || boundWechatId.isNotBlank()

    fun normalizedCsSlot(): String = if (sameDeviceDualMode) "primary" else csSlot.ifBlank { "primary" }
}

data class ProfileProbeSnapshot(
    val profilesWithWeChatCount: Int = 0,
    val cloneProfileDetected: Boolean = false,
    val primaryUserId: Int = 0,
    val probeMethod: String = "unprobed",
    val probeDetail: String = "",
)

data class WeChatNotificationSignal(
    val pkg: String,
    val fromNotificationListener: Boolean,
    val matchesPrimaryUserHandle: Boolean?,
    val androidUserId: Int?,
    val title: String = "",
    val text: String = "",
    val fullText: String = "",
    val isGroupConversation: Boolean? = null,
    val postTimeMs: Long = System.currentTimeMillis(),
    val stableContactId: String = "",
    val sourceMsgId: String = "",
)

data class NotificationFilterResult(
    val allowed: Boolean,
    val dropReasonCode: String = "",
    val dropReasonZh: String = "",
    val isPairingCommand: Boolean = false,
    val pairingBlocked: Boolean = false,
    val eventPayload: JSONObject? = null,
)

data class WindowObservationInput(
    val pkg: String,
    val activity: String = "",
    val windowTitle: String = "",
    val windowId: Int = -1,
    val nodeCount: Int = 0,
    val imeVisible: Boolean = false,
    val hasFocusedEditable: Boolean = false,
    val nodes: List<UiNodeSummary> = emptyList(),
    val osWindowUserMatchPrimary: Boolean? = null,
    val nowMs: Long = System.currentTimeMillis(),
)

data class InAppAccountCheckResult(
    val status: InAppAccountStatus,
    val observedWechatId: String = "",
    val observedNickname: String = "",
    val isMeTab: Boolean = false,
    val errorCode: String = "",
    val reasonZh: String = "",
)

data class DuplicateContactResult(
    val ambiguous: Boolean,
    val matchCount: Int,
    val targetName: String,
    val errorCode: String = "",
    val reasonZh: String = "",
)

data class GuardDecision(
    val allowed: Boolean,
    val errorCode: String = "",
    val reasonZh: String = "",
    val source: WeChatWindowSource = WeChatWindowSource.NON_WECHAT,
    val activeCloneSlot: String = "",
    val observedWechatId: String = "",
    val observedWechatName: String = "",
    val inAppAccountVerified: Boolean = false,
)

data class PairingCandidateInput(
    val rawText: String,
    val fromNotificationListener: Boolean,
    val matchesPrimaryUserHandle: Boolean?,
    val androidUserId: Int?,
    val senderDisplayName: String,
    val isGroupConversation: Boolean?,
    val stableContactId: String = "",
    val senderWechatId: String = "",
    val duplicateNameDetected: Boolean = false,
)

data class PairingGuardResult(
    val allowed: Boolean,
    val pairingCode: String = "",
    val errorCode: String = "",
    val reasonZh: String = "",
    val lowestRiskWorkflow: List<String> = emptyList(),
    val bindingState: String = "unbound",
)

data class FilteredObservationResult(
    val decision: GuardDecision,
    val envelope: JSONObject,
    val screenshotB64: String?,
    val screenshotBlocked: Boolean,
)

enum class ContactVerificationRole(val wire: String) {
    MANAGER("manager"),
    CUSTOMER("customer"),
}

data class ContactProfileCheckResult(
    val found: Boolean,
    val wechatId: String = "",
    val displayTitle: String = "",
    val nickname: String = "",
    val isOwnAccount: Boolean = false,
    val errorCode: String = "",
    val reasonZh: String = "",
)

data class PrivateChatAnchorResult(
    val isPrivateChat: Boolean,
    val chatTitle: String = "",
    val isGroup: Boolean = false,
    val inboundTexts: List<String> = emptyList(),
    val inboundPairingCode: String = "",
    val errorCode: String = "",
    val reasonZh: String = "",
)

data class SearchContactMatchResult(
    val matchedName: String = "",
    val matchedWechatId: String = "",
    val ambiguous: Boolean = false,
    val mismatchWechatId: String = "",
)

data class PendingVerificationFlow(
    val flowId: String,
    val role: ContactVerificationRole,
    val targetDisplayName: String = "",
    val pairingCode: String = "",
    val primaryWechatId: String = "",
    val windowId: Int = -1,
    val chatAnchorTitle: String = "",
    val chatInboundConfirmed: Boolean = false,
    val observedPairingCode: String = "",
    val startedAtMs: Long = System.currentTimeMillis(),
)

data class VerifiedContactSession(
    val verificationId: String,
    val role: ContactVerificationRole,
    val stableContactId: String,
    val displayTitle: String,
    val profileNickname: String = "",
    val primaryWechatId: String,
    val androidUserId: Int = 0,
    val cloneSlot: String = "primary",
    val windowId: Int = -1,
    val chatWindowTitle: String = "",
    val inboundConfirmed: Boolean = false,
    val pairingCode: String = "",
    val sourceProof: String = "a11y_contact_profile",
    val verifiedAtMs: Long = System.currentTimeMillis(),
    val expiresAtMs: Long = System.currentTimeMillis() + 300_000L,
    val dedupeKey: String = "",
)

data class ContactVerificationResult(
    val ok: Boolean,
    val step: String = "blocked",
    val errorCode: String = "",
    val reasonZh: String = "",
    val session: VerifiedContactSession? = null,
    val eventPayload: JSONObject? = null,
)

data class WeChatCapabilityReport(
    val capabilities: List<String>,
    val dualWeChatPresent: Boolean,
    val supportsCloneIsolation: Boolean,
    val supportsNotificationUserIsolation: Boolean,
    val supportsWindowUserIsolation: Boolean,
    val supportsInAppAccountCheck: Boolean,
    val supportsStableContactId: Boolean,
    val supportsContactProfileVerification: Boolean = false,
    val blockers: List<String>,
    val lowestRiskWorkflow: List<String>,
) {
    fun toStatusJson(): JSONObject = JSONObject().apply {
        put("capabilities", JSONArray(capabilities))
        put("dual_wechat_present", dualWeChatPresent)
        put("supports_clone_isolation", supportsCloneIsolation)
        put("supports_notification_user_isolation", supportsNotificationUserIsolation)
        put("supports_window_user_isolation", supportsWindowUserIsolation)
        put("supports_in_app_account_check", supportsInAppAccountCheck)
        put("supports_stable_contact_id", supportsStableContactId)
        put("supports_contact_profile_verification", supportsContactProfileVerification)
        put("pairing_state", if (supportsStableContactId && supportsCloneIsolation) "verifiable" else "unbound_blocked")
        put("blockers", JSONArray(blockers))
        put("lowest_risk_verifiable_flow", JSONArray(lowestRiskWorkflow))
    }
}
