package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import org.json.JSONArray
import org.json.JSONObject

const val WECHAT_PACKAGE = "com.tencent.mm"
const val CAPABILITY_WECHAT_SCOPED_INGRESS_V1 = "wechat_scoped_ingress_v1"
const val SOURCE_PROOF_A11Y_CONTACT_PROFILE = "a11y_contact_profile"
const val SOURCE_PROOF_OCR_CONTACT_PROFILE = "media_projection_contact_profile"
const val SOURCE_PROOF_A11Y_LIVE_CHAT = "a11y_verified_live_chat"
const val SOURCE_PROOF_OCR_LIVE_CHAT = "media_projection_verified_live_chat"
const val WECHAT_MAX_CUSTOMER_NAME_CHARS = 128
const val WECHAT_MAX_SOURCE_MSG_ID_CHARS = 128
const val WECHAT_MAX_DEDUPE_KEY_CHARS = 160
const val WECHAT_MAX_EVENT_FRAME_BYTES = 8 * 1024 * 1024

internal fun validateWeChatWireLimits(
    eventType: String,
    payload: JSONObject,
    maxFrameBytes: Int = WECHAT_MAX_EVENT_FRAME_BYTES,
): Pair<String, String>? {
    val headerTitle = payload.optString("observed_header_title", "")
    val targetName = payload.optString("target_customer_name", "")
    if (headerTitle.length > WECHAT_MAX_CUSTOMER_NAME_CHARS || targetName.length > WECHAT_MAX_CUSTOMER_NAME_CHARS) {
        return "EVENT_PAYLOAD_TOO_LARGE" to "客户名称或会话标题超出服务端 128 字符上限，已拒绝截断上传"
    }
    if (eventType == "WECHAT_CHAT_LIVE") {
        if (payload.optString("source_msg_id", "").length > WECHAT_MAX_SOURCE_MSG_ID_CHARS ||
            payload.optString("dedupe_key", "").length > WECHAT_MAX_DEDUPE_KEY_CHARS
        ) {
            return "EVENT_PAYLOAD_TOO_LARGE" to "消息标识超出服务端字段上限，已拒绝截断上传"
        }
    } else if (eventType == "WECHAT_CHAT_BACKFILL") {
        val msgs = payload.optJSONArray("messages")
        if (msgs != null) {
            for (i in 0 until msgs.length()) {
                val item = msgs.optJSONObject(i) ?: continue
                if (item.optString("source_msg_id", "").length > WECHAT_MAX_SOURCE_MSG_ID_CHARS ||
                    item.optString("dedupe_key", "").length > WECHAT_MAX_DEDUPE_KEY_CHARS
                ) {
                    return "EVENT_PAYLOAD_TOO_LARGE" to "补收消息标识超出服务端字段上限，已拒绝截断上传"
                }
            }
        }
    }
    val frame = JSONObject().apply {
        put("jsonrpc", "2.0")
        put("id", "evt_0000000000")
        put("method", "event.push")
        put(
            "params",
            JSONObject()
                .put("type", eventType)
                .put("ts_ms", 0L)
                .put("payload", payload),
        )
    }
    val frameBytes = frame.toString().toByteArray(Charsets.UTF_8).size
    if (frameBytes > maxFrameBytes) {
        return "EVENT_PAYLOAD_TOO_LARGE" to "上传内容超出服务端单帧上限 (${frameBytes} > $maxFrameBytes bytes)，已拒绝截断上传"
    }
    return null
}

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
    val subscriptionId: String = "",
    val bindingVersion: Int? = null,
    val managedProfileActive: Boolean = false,
    val serverContactVerificationTtlMs: Long = SERVER_CONTACT_VERIFICATION_TTL_MS,
) {
    val isActive: Boolean
        get() = sameDeviceDualMode || boundAccountName.isNotBlank() || boundWechatId.isNotBlank()

    fun normalizedCsSlot(): String = if (sameDeviceDualMode) "primary" else csSlot.ifBlank { "primary" }

    fun toBindingSnapshot(): WeChatBindingSnapshot = WeChatBindingSnapshot(
        subscriptionId = subscriptionId.trim(),
        bindingVersion = bindingVersion?.takeIf { it > 0 },
        managedProfileActive = managedProfileActive,
    )
}

internal fun parsePositiveBindingVersion(obj: JSONObject, key: String = "binding_version"): Int? {
    if (!obj.has(key) || obj.isNull(key)) return null
    return when (val raw = obj.opt(key)) {
        is Int -> raw.takeIf { it > 0 }
        is Long -> if (raw in 1L..Int.MAX_VALUE.toLong()) raw.toInt() else null
        else -> null
    }
}

data class WeChatBindingSnapshot(
    val subscriptionId: String = "",
    val bindingVersion: Int? = null,
    val managedProfileActive: Boolean = false,
) {
    val cleanSubscriptionId: String
        get() = subscriptionId.trim()

    val validBindingVersion: Int?
        get() = bindingVersion?.takeIf { it > 0 }

    val requiresScopedIngress: Boolean
        get() = managedProfileActive || cleanSubscriptionId.isNotEmpty() || bindingVersion != null

    fun validationError(): Pair<String, String>? {
        if (!requiresScopedIngress) return null
        if (cleanSubscriptionId.isEmpty()) {
            return "SUBSCRIPTION_ID_REQUIRED" to "缺少当前客服实例 subscription_id，已拒绝降级为旧格式上报"
        }
        if (validBindingVersion == null) {
            return "BINDING_VERSION_REQUIRED" to "缺少有效的正整数 binding_version，已拒绝降级为旧格式上报"
        }
        return null
    }

    fun matches(other: WeChatBindingSnapshot): Boolean =
        cleanSubscriptionId == other.cleanSubscriptionId &&
            validBindingVersion == other.validBindingVersion &&
            managedProfileActive == other.managedProfileActive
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

data class VisibleWindowMeta(
    val pkg: String = "",
    val windowTitle: String = "",
    val windowId: Int = -1,
    val zOrder: Int = 0,
    val isDialog: Boolean = false,
    val isFocused: Boolean = false,
    val isActive: Boolean = false,
    val osWindowUserMatchPrimary: Boolean? = null,
    val rootReadable: Boolean = true,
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
    val visibleWindows: List<VisibleWindowMeta> = emptyList(),
    val sampleGuardNowInsideLock: Boolean = false,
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
    CUSTOMER("customer");

    fun liveWire(): String = if (this == MANAGER) "operator" else "customer"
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
    val primaryProofLost: Boolean = false,
    val startedAtMs: Long = System.currentTimeMillis(),
    val expectedStableContactId: String = "",
    val subscriptionId: String = "",
    val bindingVersion: Int? = null,
    val managedProfileActive: Boolean = false,
)

const val PENDING_CONTACT_VERIFICATION_FLOW_TTL_MS = 900_000L
const val SERVER_CONTACT_VERIFICATION_TTL_MS = Long.MAX_VALUE
const val SERVER_CONTACT_VERIFICATION_REUSE_MARGIN_MS = 60_000L

internal fun isPermanentVerificationExpiry(expiresAtMs: Long): Boolean =
    expiresAtMs <= 0L || expiresAtMs == Long.MAX_VALUE

internal fun addVerificationTtlMs(baseMs: Long, ttlMs: Long): Long {
    if (ttlMs <= 0L || ttlMs == Long.MAX_VALUE) return Long.MAX_VALUE
    return if (Long.MAX_VALUE - baseMs <= ttlMs) Long.MAX_VALUE else baseMs + ttlMs
}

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
    val expiresAtMs: Long = Long.MAX_VALUE,
    val dedupeKey: String = "",
    val serverVerificationId: String = "",
    val subscriptionId: String = "",
    val bindingVersion: Int? = null,
    val chatEntered: Boolean = false,
    val captureConsentMode: String = "",
    val serverVerifiedAtMs: Long = 0L,
    val serverExpiresAtMs: Long = 0L,
    val managedProfileActive: Boolean = false,
) {
    fun matchesBindingSnapshot(snapshot: WeChatBindingSnapshot): Boolean {
        if (!snapshot.requiresScopedIngress) {
            return !managedProfileActive
        }
        val snapSub = snapshot.cleanSubscriptionId
        val snapVer = snapshot.validBindingVersion
        val selfSub = subscriptionId.trim()
        val selfVer = bindingVersion?.takeIf { it > 0 }
        return selfSub == snapSub &&
            selfVer == snapVer &&
            (!snapshot.managedProfileActive || managedProfileActive)
    }

    fun isLocalExpired(nowMs: Long): Boolean =
        nowMs < verifiedAtMs || (!isPermanentVerificationExpiry(expiresAtMs) && nowMs > expiresAtMs)

    fun effectiveServerExpiresAtMs(): Long = when {
        serverExpiresAtMs in 1L until Long.MAX_VALUE -> serverExpiresAtMs
        serverExpiresAtMs == Long.MAX_VALUE && serverVerificationId.isNotBlank() -> Long.MAX_VALUE
        serverVerificationId.isNotBlank() -> addVerificationTtlMs(verifiedAtMs, SERVER_CONTACT_VERIFICATION_TTL_MS)
        else -> expiresAtMs
    }

    fun isServerReceiptExpired(nowMs: Long): Boolean {
        if (serverVerificationId.isBlank()) return false
        val exp = effectiveServerExpiresAtMs()
        return !isPermanentVerificationExpiry(exp) && nowMs >= exp
    }

    fun hasSufficientServerReceiptMargin(
        nowMs: Long,
        marginMs: Long = SERVER_CONTACT_VERIFICATION_REUSE_MARGIN_MS,
    ): Boolean {
        if (serverVerificationId.isBlank()) return false
        val exp = effectiveServerExpiresAtMs()
        if (isPermanentVerificationExpiry(exp)) return true
        return exp - nowMs > marginMs
    }

    fun toVaultJson(): JSONObject = JSONObject().apply {
        put("verification_id", verificationId)
        put("role", role.wire)
        put("stable_contact_id", stableContactId)
        put("display_title", displayTitle)
        put("profile_nickname", profileNickname)
        put("primary_wechat_id", primaryWechatId)
        put("android_user_id", androidUserId)
        put("clone_slot", cloneSlot)
        put("chat_window_title", chatWindowTitle)
        put("inbound_confirmed", inboundConfirmed)
        put("source_proof", sourceProof)
        put("verified_at_ms", verifiedAtMs)
        put("expires_at_ms", expiresAtMs)
        put("dedupe_key", dedupeKey)
        put("server_verification_id", serverVerificationId)
        put("subscription_id", subscriptionId)
        if (bindingVersion != null && bindingVersion > 0) {
            put("binding_version", bindingVersion)
        }
        put("chat_entered", chatEntered)
        put("capture_consent_mode", captureConsentMode)
        put("server_verified_at_ms", serverVerifiedAtMs)
        put("server_expires_at_ms", serverExpiresAtMs)
        put("managed_profile_active", managedProfileActive)
    }

    companion object {
        fun fromVaultJson(obj: JSONObject): VerifiedContactSession? {
            val verId = obj.optString("verification_id", "").trim()
            val roleWire = obj.optString("role", "").trim().lowercase()
            val role = when (roleWire) {
                "manager", "operator" -> ContactVerificationRole.MANAGER
                "customer" -> ContactVerificationRole.CUSTOMER
                else -> return null
            }
            val stableId = obj.optString("stable_contact_id", "").trim()
            val displayTitle = obj.optString("display_title", "").trim()
            val primaryWxid = obj.optString("primary_wechat_id", "").trim()
            val serverVerId = obj.optString("server_verification_id", "").trim()
            if (verId.isEmpty() || stableId.isEmpty() || displayTitle.isEmpty() || primaryWxid.isEmpty() || serverVerId.isEmpty()) {
                return null
            }
            return VerifiedContactSession(
                verificationId = verId,
                role = role,
                stableContactId = stableId,
                displayTitle = displayTitle,
                profileNickname = obj.optString("profile_nickname", "").trim(),
                primaryWechatId = primaryWxid,
                androidUserId = obj.optInt("android_user_id", 0),
                cloneSlot = obj.optString("clone_slot", "primary").trim().ifBlank { "primary" },
                windowId = -1,
                chatWindowTitle = obj.optString("chat_window_title", displayTitle).trim().ifBlank { displayTitle },
                inboundConfirmed = obj.optBoolean("inbound_confirmed", false),
                pairingCode = "",
                sourceProof = obj.optString("source_proof", "a11y_contact_profile").trim(),
                verifiedAtMs = obj.optLong("verified_at_ms", System.currentTimeMillis()),
                expiresAtMs = obj.optLong("expires_at_ms", Long.MAX_VALUE),
                dedupeKey = obj.optString("dedupe_key", "").trim(),
                serverVerificationId = serverVerId,
                subscriptionId = obj.optString("subscription_id", "").trim(),
                bindingVersion = parsePositiveBindingVersion(obj, "binding_version"),
                chatEntered = obj.optBoolean("chat_entered", true),
                captureConsentMode = obj.optString("capture_consent_mode", "").trim(),
                serverVerifiedAtMs = obj.optLong("server_verified_at_ms", 0L),
                serverExpiresAtMs = obj.optLong("server_expires_at_ms", Long.MAX_VALUE),
                managedProfileActive = obj.optBoolean("managed_profile_active", false),
            )
        }
    }
}

data class PermanentVerificationVaultSnapshot(
    val primaryWechatId: String,
    val primaryWechatName: String = "",
    val primaryByOcr: Boolean = false,
    val primaryVerifiedAtMs: Long = 0L,
    val subscriptionId: String = "",
    val bindingVersion: Int? = null,
    val managedProfileActive: Boolean = false,
    val contacts: List<VerifiedContactSession> = emptyList(),
) {
    fun toJsonString(): String = JSONObject().apply {
        put("primary_wechat_id", primaryWechatId)
        put("primary_wechat_name", primaryWechatName)
        put("primary_by_ocr", primaryByOcr)
        put("primary_verified_at_ms", primaryVerifiedAtMs)
        put("subscription_id", subscriptionId)
        if (bindingVersion != null && bindingVersion > 0) {
            put("binding_version", bindingVersion)
        }
        put("managed_profile_active", managedProfileActive)
        val arr = org.json.JSONArray()
        for (c in contacts) {
            arr.put(c.toVaultJson())
        }
        put("contacts", arr)
    }.toString()

    companion object {
        fun fromJsonString(raw: String): PermanentVerificationVaultSnapshot? {
            val clean = raw.trim()
            if (clean.isEmpty()) return null
            return runCatching {
                val obj = JSONObject(clean)
                val primaryId = obj.optString("primary_wechat_id", "").trim()
                if (primaryId.isEmpty()) return null
                val arr = obj.optJSONArray("contacts")
                val contacts = buildList {
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            VerifiedContactSession.fromVaultJson(item)?.let { add(it) }
                        }
                    }
                }
                PermanentVerificationVaultSnapshot(
                    primaryWechatId = primaryId,
                    primaryWechatName = obj.optString("primary_wechat_name", "").trim(),
                    primaryByOcr = obj.optBoolean("primary_by_ocr", false),
                    primaryVerifiedAtMs = obj.optLong("primary_verified_at_ms", 0L),
                    subscriptionId = obj.optString("subscription_id", "").trim(),
                    bindingVersion = parsePositiveBindingVersion(obj, "binding_version"),
                    managedProfileActive = obj.optBoolean("managed_profile_active", false),
                    contacts = contacts,
                )
            }.getOrNull()
        }
    }
}

enum class LiveReceptionStatus(val labelZh: String) {
    IDLE("未开启"),
    ACTIVE("接待中"),
    PAUSED("已暂停"),
}

data class LiveInboundMessage(
    val sourceMsgId: String,
    val dedupeKey: String,
    val contentText: String,
    val occurredAtIso: String,
    val occurredAtMs: Long,
    val observedHeaderTitle: String,
    val verifiedWechatId: String,
    val stableContactId: String,
    val roleWire: String,
    val subscriptionId: String,
    val bindingVersion: Int?,
    val contactVerificationId: String,
    val delivered: Boolean = false,
    val sourceProof: String = SOURCE_PROOF_A11Y_LIVE_CHAT,
    val captureConsentMode: String = "",
    val expectedStickyHandleCode: String = "",
) {
    fun toWirePayload(): JSONObject = JSONObject().apply {
        if (subscriptionId.isNotBlank()) {
            put("subscription_id", subscriptionId)
        }
        if (bindingVersion != null && bindingVersion > 0) {
            put("binding_version", bindingVersion)
        }
        put("verified_wechat_id", verifiedWechatId)
        put("wechat_clone_slot", WeChatSlot.PRIMARY.wire)
        put("android_user_id", 0)
        put("stable_contact_id_verified", true)
        put("identity_confidence", "verified_device")
        put("stable_contact_id", stableContactId)
        put("role", roleWire)
        put("observed_header_title", observedHeaderTitle)
        put("source_proof", sourceProof)
        if (sourceProof == SOURCE_PROOF_OCR_LIVE_CHAT &&
            captureConsentMode == "explicit_one_time_user_consent"
        ) {
            put("capture_consent_mode", captureConsentMode)
        }
        put("source_msg_id", sourceMsgId)
        put("content_text", contentText)
        put("occurred_at", occurredAtIso)
        put("direction", "inbound")
        put("is_group", false)
        put("dedupe_key", dedupeKey)
        put("contact_verification_id", contactVerificationId)
        if (expectedStickyHandleCode.isNotBlank()) {
            put("expected_sticky_handle_code", expectedStickyHandleCode.trim())
        }
    }
}

data class LiveAckEvaluation(
    val accepted: Boolean,
    val errorCode: String = "",
    val recoverableHintZh: String = "",
    val shouldInvalidateContactSession: Boolean = false,
    val staleSessionIgnored: Boolean = false,
)

data class ContactVerifyAckEvaluation(
    val ok: Boolean,
    val contactVerificationId: String = "",
    val subscriptionId: String = "",
    val bindingVersion: Int? = null,
    val errorCode: String = "",
    val reasonZh: String = "",
    val staleSessionIgnored: Boolean = false,
)

data class BackfillAckEvaluation(
    val ok: Boolean,
    val ingestedCount: Int = 0,
    val deduplicatedCount: Int = 0,
    val subscriptionId: String = "",
    val bindingVersion: Int? = null,
    val errorCode: String = "",
    val reasonZh: String = "",
    val staleSessionIgnored: Boolean = false,
)

data class LiveReceptionStepResult(
    val status: LiveReceptionStatus,
    val newlyQueuedCount: Int = 0,
    val pendingCount: Int = 0,
    val deliveredCount: Int = 0,
    val errorCode: String = "",
    val messageZh: String = "",
    val contactSessionInvalidated: Boolean = false,
    val sessionToken: Long = 0L,
    val restoredFromCheckpoint: Boolean = false,
    val debugDiagnostic: String = "",
    val mediaBoundaryRejectDiag: String = "",
    val mediaBoundaryProbeDiag: String = "",
    val awaitingBottomConfirm: Boolean = false,
    val unconfirmedCountAtInterruption: Int = 0,
)

data class ContactVerificationResult(
    val ok: Boolean,
    val step: String = "blocked",
    val errorCode: String = "",
    val reasonZh: String = "",
    val session: VerifiedContactSession? = null,
    val eventPayload: JSONObject? = null,
)

enum class ManagedProfileSyncStatus(val labelZh: String) {
    NONE("未同步受管配置"),
    SYNCED_PENDING_VERIFY("已同步待核实"),
}

data class ManagedPermanentContactSeed(
    val contactVerificationId: String,
    val stableContactId: String,
    val displayName: String,
    val liveRole: String,
    val sourceProof: String = SOURCE_PROOF_OCR_CONTACT_PROFILE,
    val dedupeKey: String = "",
)

data class WeChatManagedProfileState(
    val active: Boolean = false,
    val syncStatus: ManagedProfileSyncStatus = ManagedProfileSyncStatus.NONE,
    val deviceId: String = "",
    val subscriptionId: String = "",
    val bindingVersion: Int = 0,
    val cloneSlot: String = "",
    val wechatId: String = "",
    val wechatAccountName: String = "",
    val syncedAtMs: Long = 0L,
    val noticeZh: String = "",
    val knownContactTails: Map<String, String> = emptyMap(),
    val knownContactTailDigests: Map<String, String> = emptyMap(),
    val permanentVerifiedContacts: List<ManagedPermanentContactSeed> = emptyList(),
    val needsUnreadReconcile: Boolean = false,
    val reconcileEpoch: String = "",
    val reconcileTailProofs: Map<String, String> = emptyMap(),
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
    val supportsVerifiedChatPrepare: Boolean = false,
    val supportsVerifiedChatFollow: Boolean = false,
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
        put("supports_verified_chat_prepare", supportsVerifiedChatPrepare)
        put("supports_verified_chat_follow", supportsVerifiedChatFollow)
        put("pairing_state", if (supportsStableContactId && supportsCloneIsolation) "verifiable" else "unbound_blocked")
        put("blockers", JSONArray(blockers))
        put("lowest_risk_verifiable_flow", JSONArray(lowestRiskWorkflow))
    }
}

internal const val OBSERVE_PURPOSE_UNREAD_RECONCILE = "unread_reconcile"
internal const val UNREAD_RECONCILE_DIAG_TTL_MS = 60_000L

internal enum class UnreadReconcileDiagKind {
    NONE,
    A11Y_DISABLED,
    WINDOW_OR_ACCOUNT_SWITCHED,
    WECHAT_ZERO_CHILD_ROOT,
}

internal data class UnreadReconcileBindingEpoch(
    val subscriptionId: String = "",
    val deviceId: String = "",
    val bindingVersion: Int = 0,
    val primaryWechatId: String = "",
    val bindingIdentityEpoch: Long = 0L,
    val wsSessionEpoch: Long = 0L,
    val loginEpoch: Long = 0L,
)

internal data class UnreadReconcileDiagState(
    val kind: UnreadReconcileDiagKind = UnreadReconcileDiagKind.NONE,
    val roundId: Long = 0L,
    val bindingEpoch: UnreadReconcileBindingEpoch = UnreadReconcileBindingEpoch(),
    val anchorPkg: String = "",
    val anchorWindowId: Int = -1,
    val anchorActivity: String = "",
    val recordedAtMs: Long = 0L,
    val expiresAtMs: Long = 0L,
)
