package com.touchlink.android.net

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import com.touchlink.android.wechat.DispatchJournal
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.BuildConfig
import com.touchlink.android.wechat.LoginVerification
import com.touchlink.android.wechat.ListenerReady
import com.touchlink.android.appUsage
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.capture.ScreenCaptureManager
import com.touchlink.android.data.SettingsStore
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.model.BleConnState
import com.touchlink.android.model.WsConnState
import com.touchlink.android.wechat.ManagedPermanentContactSeed
import com.touchlink.android.wechat.ManagedProfileSyncStatus
import com.touchlink.android.wechat.WECHAT_MAX_EVENT_FRAME_BYTES
import com.touchlink.android.wechat.WeChatNotificationListenerService
import com.touchlink.android.wechat.WeChatOcrChatNavigator
import com.touchlink.android.wechat.WeChatInAppAccountDetector
import com.touchlink.android.wechat.WeChatIsolationController
import com.touchlink.android.wechat.WeChatManagedProfileState
import com.touchlink.android.wechat.WeChatPrivacySanitizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.random.Random

object WsEventAckProtocol {
    const val MAX_EVENT_FRAME_BYTES = WECHAT_MAX_EVENT_FRAME_BYTES

    fun buildEventPushFrame(
        reqId: String,
        eventType: String,
        payload: JSONObject,
        tsMs: Long = System.currentTimeMillis(),
    ): JSONObject {
        return JSONObject().apply {
            put("jsonrpc", "2.0")
            if (reqId.isNotBlank()) put("id", reqId)
            put("method", "event.push")
            put(
                "params",
                JSONObject()
                    .put("type", eventType)
                    .put("ts_ms", tsMs)
                    .put("payload", payload)
            )
        }
    }

    fun buildValidatedEventPushFrameText(
        reqId: String,
        eventType: String,
        payload: JSONObject,
        tsMs: Long = System.currentTimeMillis(),
        maxFrameBytes: Int = MAX_EVENT_FRAME_BYTES,
    ): String {
        val text = buildEventPushFrame(reqId, eventType, payload, tsMs).toString()
        val byteLen = text.toByteArray(Charsets.UTF_8).size
        if (byteLen > maxFrameBytes) {
            throw IllegalStateException("EVENT_PAYLOAD_TOO_LARGE: 上传事件超出服务端单帧上限 ($byteLen > $maxFrameBytes bytes)，已拒绝截断上传")
        }
        return text
    }

    fun extractEventPushResult(response: JSONObject): JSONObject {
        if (response.has("error") && !response.isNull("error")) {
            val errObj = response.optJSONObject("error")
            val code = errObj?.optInt("code", 0) ?: 0
            val msg = errObj?.optString("message", "Server rejected event") ?: "Server error"
            val safeMsg = WeChatPrivacySanitizer.redactStrictWeChatMessage(msg)
            if (code == -32601 || msg.contains("Method not found", ignoreCase = true)) {
                throw IllegalStateException("SERVER_ACK_UNSUPPORTED: 服务端不支持事件回执 ($safeMsg)")
            }
            throw IllegalStateException(safeMsg)
        }
        return response.optJSONObject("result")
            ?: throw IllegalStateException("SERVER_ACK_MISSING: 服务端未返回有效回执结果（服务端可能暂不支持 event.push 回执）")
    }

    class AckTimeout : IllegalStateException("SERVER_ACK_TIMEOUT: 事件已发出，等待服务端回执超时，结果未知")

    suspend fun awaitAck(
        pendingMap: MutableMap<String, CompletableDeferred<JSONObject>>,
        reqId: String,
        timeoutMs: Long,
        onDispatched: () -> Unit = {},
        sendFrame: () -> Boolean,
    ): JSONObject {
        val deferred = CompletableDeferred<JSONObject>()
        pendingMap[reqId] = deferred
        return try {
            if (!sendFrame()) throw IllegalStateException("WS_SEND_FAILED: WebSocket 发送事件失败")
            onDispatched()
            val res = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: throw AckTimeout()
            extractEventPushResult(res)
        } finally {
            pendingMap.remove(reqId)
        }
    }
}

object WsManagedProfileProtocol {
    const val CAPABILITY_WECHAT_MANAGED_PROFILE_V1 = "wechat_managed_profile_v1"
    const val CAPABILITY_WECHAT_SCOPED_INGRESS_V1 = "wechat_scoped_ingress_v1"
    const val METHOD_WECHAT_MANAGED_PROFILE = "wechat.managedProfile"
    private const val MAX_PENDING_HEARTBEATS = 32

    fun withManagedProfileCapability(capabilities: List<String>): List<String> {
        return if (CAPABILITY_WECHAT_MANAGED_PROFILE_V1 in capabilities) {
            capabilities
        } else {
            capabilities + CAPABILITY_WECHAT_MANAGED_PROFILE_V1
        }
    }

    fun withScopedIngressCapabilities(
        capabilities: List<String>,
        managedProfileActive: Boolean,
    ): List<String> {
        val base = withManagedProfileCapability(capabilities)
            .filterNot { it == CAPABILITY_WECHAT_SCOPED_INGRESS_V1 }
        return if (managedProfileActive) {
            base + CAPABILITY_WECHAT_SCOPED_INGRESS_V1
        } else {
            base
        }
    }

    fun buildRegisterFrame(reqId: String, params: JSONObject): JSONObject {
        return JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", reqId)
            put("method", "device.register")
            put("params", params)
        }
    }

    fun buildHeartbeatFrame(
        reqId: String,
        params: JSONObject,
        capabilities: List<String>,
    ): JSONObject {
        return JSONObject().apply {
            put("jsonrpc", "2.0")
            if (CAPABILITY_WECHAT_MANAGED_PROFILE_V1 in capabilities && reqId.isNotBlank()) {
                put("id", reqId)
            }
            put("method", "device.heartbeat")
            put("params", params)
        }
    }

    sealed class ValidationDecision {
        data object Absent : ValidationDecision()
        data class Apply(val profile: WeChatManagedProfileState) : ValidationDecision()
        data class Disable(val reasonCode: String) : ValidationDecision()
        data class Reject(val errorCode: String, val discardExisting: Boolean) : ValidationDecision()
    }

    fun validatePayload(
        rawValue: Any?,
        expectedDeviceId: String,
        hasDeviceAuth: Boolean,
        currentActiveProfile: WeChatManagedProfileState?,
        nowMs: Long = System.currentTimeMillis(),
    ): ValidationDecision {
        if (rawValue == null || rawValue === JSONObject.NULL) {
            return ValidationDecision.Disable("MANAGED_PROFILE_CLEARED")
        }
        if (rawValue !is JSONObject) {
            return ValidationDecision.Reject("INVALID_MANAGED_PROFILE_FORMAT", discardExisting = true)
        }
        if (!rawValue.has("enabled") || rawValue.isNull("enabled")) {
            return ValidationDecision.Reject("MISSING_ENABLED_FLAG", discardExisting = true)
        }
        val enabledRaw = rawValue.opt("enabled")
        val enabled = enabledRaw as? Boolean
            ?: return ValidationDecision.Reject("INVALID_ENABLED_FLAG", discardExisting = true)

        val payloadDeviceId = rawValue.optString("device_id", "").trim()
        if (!enabled) {
            if (payloadDeviceId.isNotEmpty() && payloadDeviceId != expectedDeviceId) {
                return ValidationDecision.Reject("DEVICE_ID_MISMATCH", discardExisting = true)
            }
            return ValidationDecision.Disable("MANAGED_PROFILE_DISABLED")
        }

        if (!hasDeviceAuth || expectedDeviceId.isBlank()) {
            return ValidationDecision.Reject("DEVICE_UNAUTHENTICATED", discardExisting = true)
        }
        if (payloadDeviceId.isEmpty() || payloadDeviceId != expectedDeviceId) {
            return ValidationDecision.Reject("DEVICE_ID_MISMATCH", discardExisting = true)
        }
        val slot = rawValue.optString("wechat_clone_slot", "").trim()
        if (slot != "primary") {
            return ValidationDecision.Reject("INVALID_CLONE_SLOT", discardExisting = true)
        }
        val subscriptionId = rawValue.optString("subscription_id", "").trim()
        if (subscriptionId.isEmpty()) {
            return ValidationDecision.Reject("MISSING_SUBSCRIPTION_ID", discardExisting = true)
        }
        if (!rawValue.has("binding_version") || rawValue.isNull("binding_version")) {
            return ValidationDecision.Reject("INVALID_BINDING_VERSION", discardExisting = true)
        }
        val rawVersion = rawValue.opt("binding_version")
        val bindingVersion = when (rawVersion) {
            is Int -> rawVersion
            is Long -> if (rawVersion in 1L..Int.MAX_VALUE.toLong()) rawVersion.toInt() else -1
            else -> -1
        }
        if (bindingVersion <= 0) {
            return ValidationDecision.Reject("INVALID_BINDING_VERSION", discardExisting = true)
        }
        val wechatId = rawValue.optString("wechat_id", "").trim()
        if (wechatId.isEmpty()) {
            return ValidationDecision.Reject("MISSING_WECHAT_ID", discardExisting = true)
        }
        val accountName = rawValue.optString("wechat_account_name", "").trim()
        val tailsMap = LinkedHashMap<String, String>()
        val rawTails = rawValue.optJSONObject("known_contact_tails")
        if (rawTails != null) {
            val keys = rawTails.keys()
            while (keys.hasNext()) {
                val k = keys.next().trim()
                val v = rawTails.optString(k, "").trim()
                if (k.isNotEmpty() && v.isNotEmpty()) {
                    tailsMap[k] = v
                }
            }
        }

        val digestMap = rawValue.optJSONObject("known_contact_tail_digests")?.let { raw ->
            tailsMap.keys.associateWith { sid -> raw.optString(sid, "") }
        }.orEmpty()
        val rawPermContacts = rawValue.optJSONArray("permanent_verified_contacts")
        val permContacts = mutableListOf<ManagedPermanentContactSeed>()
        if (rawPermContacts != null) {
            for (i in 0 until rawPermContacts.length()) {
                val item = rawPermContacts.optJSONObject(i) ?: continue
                val ctvId = item.optString("contact_verification_id", "").trim()
                val sid = item.optString("stable_contact_id", "").trim()
                val dname = item.optString("contact_display_name", "").trim()
                val lrole = item.optString("live_role", "").trim()
                if (ctvId.isNotEmpty() && sid.isNotEmpty() && dname.isNotEmpty() && (lrole == "customer" || lrole == "operator")) {
                    permContacts.add(
                        ManagedPermanentContactSeed(
                            contactVerificationId = ctvId,
                            stableContactId = sid,
                            displayName = dname,
                            liveRole = lrole,
                            sourceProof = item.optString("source_proof", "media_projection_contact_profile").trim()
                                .ifBlank { "media_projection_contact_profile" },
                            dedupeKey = item.optString("dedupe_key", "").trim(),
                        )
                    )
                }
            }
        }

        if (currentActiveProfile != null &&
            currentActiveProfile.active &&
            currentActiveProfile.deviceId == expectedDeviceId &&
            currentActiveProfile.subscriptionId == subscriptionId
        ) {
            if (bindingVersion < currentActiveProfile.bindingVersion) {
                return ValidationDecision.Reject("STALE_BINDING_VERSION", discardExisting = false)
            }
            if (bindingVersion == currentActiveProfile.bindingVersion &&
                wechatId != currentActiveProfile.wechatId
            ) {
                return ValidationDecision.Reject("BINDING_IDENTITY_CONFLICT", discardExisting = true)
            }
        }

        val needsUnreadReconcile = rawValue.optBoolean("needs_unread_reconcile", false)
        val reconcileEpoch = rawValue.optString("reconcile_epoch", "").trim()

        return ValidationDecision.Apply(
            WeChatManagedProfileState(
                active = true,
                syncStatus = ManagedProfileSyncStatus.SYNCED_PENDING_VERIFY,
                deviceId = payloadDeviceId,
                subscriptionId = subscriptionId,
                bindingVersion = bindingVersion,
                cloneSlot = "primary",
                wechatId = wechatId,
                wechatAccountName = accountName,
                syncedAtMs = nowMs,
                knownContactTails = tailsMap,
                knownContactTailDigests = digestMap,
                permanentVerifiedContacts = permContacts,
                needsUnreadReconcile = needsUnreadReconcile,
                reconcileEpoch = reconcileEpoch,
                reconcileTailProofs = rawValue.optJSONObject("reconcile_tail_proofs")?.let { raw ->
                    permContacts.flatMap { item ->
                        val id = item.stableContactId
                        if (item.liveRole == "customer") {
                            buildList {
                                add(id)
                                add("inbound:$id")
                                add("live:$id")
                                add("media_summary:$id")
                                add("media_self:$id")
                                for (idx in 0 until com.touchlink.android.wechat.PatrolRecovery.MAX_MEDIA_SEQ_PROOFS) {
                                    add("media_seq:$id:$idx")
                                }
                                for (idx in 0 until com.touchlink.android.wechat.PatrolRecovery.MAX_CHANNELS_EDGE_PROOFS) {
                                    add("media_channels_edges:$id:$idx")
                                }
                            }
                        } else {
                            listOf(id)
                        }
                    }.mapNotNull { id ->
                        val digest = raw.opt(id) as? String ?: return@mapNotNull null
                        if (Regex("[0-9a-f]{64}").matches(digest)) id to digest else null
                    }.toMap()
                }.orEmpty(),
            )
        )
    }

    internal fun trimHeartbeatQueue(queue: LinkedHashSet<String>) {
        while (queue.size > MAX_PENDING_HEARTBEATS) {
            val it = queue.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            } else {
                break
            }
        }
    }
}

interface ManagedProfileSink {
    fun apply(profile: WeChatManagedProfileState): WeChatIsolationController.ManagedApplyOutcome
    fun clear(reasonZh: String): Boolean
}

class WsManagedProfileSessionManager(
    private val sink: ManagedProfileSink = object : ManagedProfileSink {
        override fun apply(profile: WeChatManagedProfileState): WeChatIsolationController.ManagedApplyOutcome {
            return WeChatIsolationController.applyManagedProfile(profile)
        }

        override fun clear(reasonZh: String): Boolean {
            return WeChatIsolationController.clearManagedProfile(reasonZh)
        }
    },
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
) {
    private class ConnectionState(
        val connectionId: String,
        val expectedDeviceId: String,
        val hasDeviceAuth: Boolean,
    ) {
        var registered: Boolean = false
        var registerReqId: String? = null
        val pendingHeartbeatIds = LinkedHashSet<String>()
        var activeProfile: WeChatManagedProfileState? = null
    }

    sealed class RegisterMatchResult {
        data object NotMatched : RegisterMatchResult()
        data class Matched(
            val ok: Boolean,
            val errorCode: String = "",
        ) : RegisterMatchResult()
    }

    sealed class HeartbeatMatchResult {
        data object NotMatched : HeartbeatMatchResult()
        data class Matched(val applied: Boolean, val cleared: Boolean) : HeartbeatMatchResult()
    }

    private val lock = Any()
    private var activeConnection: ConnectionState? = null

    fun openConnection(deviceId: String, hasDeviceAuth: Boolean): String = synchronized(lock) {
        val cleanDev = deviceId.trim()
        val validAuth = hasDeviceAuth && cleanDev.isNotEmpty()
        val prev = activeConnection
        if (prev != null) {
            activeConnection = null
            if (prev.activeProfile?.active == true && (!validAuth || prev.expectedDeviceId != cleanDev)) {
                sink.clear("连接切换且设备或凭据变更，已丢弃旧受管配置并停止旧核验")
            }
        }
        val connId = "ws_" + UUID.randomUUID().toString().take(12)
        activeConnection = ConnectionState(
            connectionId = connId,
            expectedDeviceId = cleanDev,
            hasDeviceAuth = validAuth,
        )
        connId
    }

    fun recordRegisterRequest(connectionId: String, reqId: String): Boolean = synchronized(lock) {
        val conn = activeConnection ?: return@synchronized false
        if (conn.connectionId != connectionId) return@synchronized false
        conn.registerReqId = reqId
        true
    }

    fun recordHeartbeatRequest(connectionId: String, reqId: String): Boolean = synchronized(lock) {
        val conn = activeConnection ?: return@synchronized false
        if (conn.connectionId != connectionId) return@synchronized false
        conn.pendingHeartbeatIds.add(reqId)
        WsManagedProfileProtocol.trimHeartbeatQueue(conn.pendingHeartbeatIds)
        true
    }

    fun onSettingsUpdated(latestDeviceId: String, latestHasDeviceAuth: Boolean): Boolean = synchronized(lock) {
        val conn = activeConnection
        val cleanDev = latestDeviceId.trim()
        if (conn != null && (conn.expectedDeviceId != cleanDev || !latestHasDeviceAuth)) {
            conn.activeProfile = null
            sink.clear("设备已更换或认证已失效，已丢弃受管配置并停止旧核验")
            return@synchronized true
        }
        false
    }

    fun onDisconnected(
        connectionId: String?,
        reasonZh: String = "设备连接已断开",
        preserveForReconnect: Boolean = false,
    ): Boolean = synchronized(lock) {
        val conn = activeConnection
        if (connectionId != null && conn != null && conn.connectionId != connectionId) {
            return@synchronized false
        }
        activeConnection = null
        if (preserveForReconnect) {
            return@synchronized false
        }
        sink.clear(reasonZh)
    }

    fun handleRegisterResponse(
        connectionId: String,
        reqId: String,
        response: JSONObject,
        latestDeviceId: String,
        latestHasDeviceAuth: Boolean,
    ): RegisterMatchResult = synchronized(lock) {
        val conn = activeConnection ?: return@synchronized RegisterMatchResult.NotMatched
        if (conn.connectionId != connectionId || conn.registerReqId != reqId) {
            return@synchronized RegisterMatchResult.NotMatched
        }
        conn.registerReqId = null
        if (response.has("error") && !response.isNull("error")) {
            conn.activeProfile = null
            sink.clear("设备注册被拒，已丢弃受管配置")
            return@synchronized RegisterMatchResult.Matched(ok = false, errorCode = "REGISTER_ERROR")
        }
        val result = response.optJSONObject("result")
        if (result != null && result.has("ok") && !result.optBoolean("ok", true)) {
            conn.activeProfile = null
            sink.clear("设备注册未通过，已丢弃受管配置")
            return@synchronized RegisterMatchResult.Matched(ok = false, errorCode = "REGISTER_REJECTED")
        }
        val respDeviceId = result?.optString("device_id", "")?.trim().orEmpty()
        val cleanLatestDev = latestDeviceId.trim()
        if (!latestHasDeviceAuth || cleanLatestDev != conn.expectedDeviceId) {
            conn.activeProfile = null
            sink.clear("设备已更换或认证已失效，已丢弃受管配置")
            return@synchronized RegisterMatchResult.Matched(ok = false, errorCode = "DEVICE_CHANGED")
        }
        if (respDeviceId.isNotEmpty() && respDeviceId != conn.expectedDeviceId) {
            conn.activeProfile = null
            sink.clear("注册响应设备不匹配，已丢弃受管配置")
            return@synchronized RegisterMatchResult.Matched(ok = false, errorCode = "DEVICE_ID_MISMATCH")
        }

        conn.registered = true
        if (result != null && result.has("wechat_managed_profile")) {
            applyDecisionLocked(
                conn = conn,
                rawValue = result.opt("wechat_managed_profile"),
                latestDeviceId = cleanLatestDev,
                latestHasDeviceAuth = latestHasDeviceAuth,
            )
        }
        RegisterMatchResult.Matched(ok = true)
    }

    fun handleHeartbeatResponse(
        connectionId: String,
        reqId: String,
        response: JSONObject,
        latestDeviceId: String,
        latestHasDeviceAuth: Boolean,
    ): HeartbeatMatchResult = synchronized(lock) {
        val conn = activeConnection ?: return@synchronized HeartbeatMatchResult.NotMatched
        if (conn.connectionId != connectionId) return@synchronized HeartbeatMatchResult.NotMatched
        if (!conn.pendingHeartbeatIds.remove(reqId)) {
            return@synchronized HeartbeatMatchResult.NotMatched
        }
        if (!conn.registered) {
            return@synchronized HeartbeatMatchResult.Matched(applied = false, cleared = false)
        }
        if (response.has("error") && !response.isNull("error")) {
            return@synchronized HeartbeatMatchResult.Matched(applied = false, cleared = false)
        }
        val cleanLatestDev = latestDeviceId.trim()
        if (!latestHasDeviceAuth || cleanLatestDev != conn.expectedDeviceId) {
            conn.activeProfile = null
            val cleared = sink.clear("设备已更换或认证已失效，已丢弃受管配置")
            return@synchronized HeartbeatMatchResult.Matched(applied = false, cleared = cleared)
        }
        val result = response.optJSONObject("result")
            ?: return@synchronized HeartbeatMatchResult.Matched(applied = false, cleared = false)
        val respDeviceId = result.optString("device_id", "").trim()
        if (respDeviceId.isNotEmpty() && respDeviceId != conn.expectedDeviceId) {
            conn.activeProfile = null
            val cleared = sink.clear("心跳响应设备不匹配，已丢弃受管配置")
            return@synchronized HeartbeatMatchResult.Matched(applied = false, cleared = cleared)
        }
        if (!result.has("wechat_managed_profile")) {
            return@synchronized HeartbeatMatchResult.Matched(applied = false, cleared = false)
        }
        val outcome = applyDecisionLocked(
            conn = conn,
            rawValue = result.opt("wechat_managed_profile"),
            latestDeviceId = cleanLatestDev,
            latestHasDeviceAuth = latestHasDeviceAuth,
        )
        HeartbeatMatchResult.Matched(applied = outcome.applied, cleared = outcome.cleared)
    }

    fun handlePeerManagedProfile(
        connectionId: String,
        reqId: String?,
        params: JSONObject,
        latestDeviceId: String,
        latestHasDeviceAuth: Boolean,
    ): JSONObject? = synchronized(lock) {
        val conn = activeConnection
        if (conn == null || conn.connectionId != connectionId) {
            return@synchronized reqId?.let { rpcError(it, -32002, "INACTIVE_CONNECTION") }
        }
        if (!conn.registered) {
            return@synchronized reqId?.let { rpcError(it, -32002, "DEVICE_NOT_REGISTERED") }
        }
        val cleanLatestDev = latestDeviceId.trim()
        if (!latestHasDeviceAuth || cleanLatestDev != conn.expectedDeviceId) {
            conn.activeProfile = null
            sink.clear("设备已更换或认证已失效，已丢弃受管配置")
            return@synchronized reqId?.let { rpcError(it, -32002, "DEVICE_CHANGED") }
        }
        val rawValue: Any? = if (params.has("wechat_managed_profile")) {
            params.opt("wechat_managed_profile")
        } else {
            params
        }
        val outcome = applyDecisionLocked(
            conn = conn,
            rawValue = rawValue,
            latestDeviceId = cleanLatestDev,
            latestHasDeviceAuth = latestHasDeviceAuth,
        )
        if (reqId == null) return@synchronized null
        if (outcome.errorCode.isNotEmpty()) {
            rpcError(reqId, -32602, outcome.errorCode)
        } else {
            JSONObject().apply {
                put("jsonrpc", "2.0")
                put("id", reqId)
                put(
                    "result",
                    JSONObject()
                        .put("ok", true)
                        .put("applied", outcome.applied)
                        .put("cleared", outcome.cleared)
                        .put("active", conn.activeProfile?.active == true)
                )
            }
        }
    }

    private data class ApplyInternalResult(
        val applied: Boolean,
        val cleared: Boolean,
        val errorCode: String = "",
    )

    private fun applyDecisionLocked(
        conn: ConnectionState,
        rawValue: Any?,
        latestDeviceId: String,
        latestHasDeviceAuth: Boolean,
    ): ApplyInternalResult {
        val validAuth = conn.hasDeviceAuth && latestHasDeviceAuth && latestDeviceId == conn.expectedDeviceId
        val decision = WsManagedProfileProtocol.validatePayload(
            rawValue = rawValue,
            expectedDeviceId = conn.expectedDeviceId,
            hasDeviceAuth = validAuth,
            currentActiveProfile = conn.activeProfile,
            nowMs = nowProvider(),
        )
        return when (decision) {
            WsManagedProfileProtocol.ValidationDecision.Absent -> {
                ApplyInternalResult(applied = false, cleared = false)
            }
            is WsManagedProfileProtocol.ValidationDecision.Disable -> {
                conn.activeProfile = null
                val cleared = sink.clear("受管主微信配置已停用或撤销，已停止旧核验")
                ApplyInternalResult(applied = false, cleared = cleared)
            }
            is WsManagedProfileProtocol.ValidationDecision.Reject -> {
                var cleared = false
                if (decision.discardExisting) {
                    conn.activeProfile = null
                    cleared = sink.clear("受管配置校验失败 (${decision.errorCode})，已停止旧核验")
                }
                ApplyInternalResult(applied = false, cleared = cleared, errorCode = decision.errorCode)
            }
            is WsManagedProfileProtocol.ValidationDecision.Apply -> {
                val res = sink.apply(decision.profile)
                if (res.accepted) {
                    conn.activeProfile = decision.profile
                    ApplyInternalResult(applied = true, cleared = false)
                } else {
                    conn.activeProfile = null
                    ApplyInternalResult(applied = false, cleared = true, errorCode = res.errorCode)
                }
            }
        }
    }

    private fun rpcError(id: String, code: Int, message: String): JSONObject {
        return JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", id)
            put("error", JSONObject().put("code", code).put("message", message))
        }
    }
}

class ServerWsClient(
    private val context: Context,
    private val scope: CoroutineScope,
    private val dispatcher: RpcDispatcher,
    private val screenCapture: ScreenCaptureManager,
    private val settingsProvider: () -> AgentSettings = { SettingsStore(context).load() },
) {
    private val client = newDeviceWsClient()

    @Volatile
    private var ws: WebSocket? = null
    @Volatile
    private var shouldReconnect = false
    @Volatile
    private var currentSettings: AgentSettings? = null
    @Volatile
    private var activeConnectionId: String? = null
    private val passiveReaders = buildList<PassiveReader> {
        if (BuildConfig.CLONE_RECEPTION) add(CloneReader(context))
        if (BuildConfig.XHS_RECEPTION) add(XhsReader(context))
        if (BuildConfig.GROUP_RECEPTION) add(GroupReader(context))
    }
    private fun readCapabilities() = passiveReaders.filter { it.available() }.map { it.capability }

    private val managedSessionManager = WsManagedProfileSessionManager()
    private val loginVerification = LoginVerificationController(
        context, scope, dispatcher, settingsProvider,
        connected = { id -> id == activeConnectionId && AgentRuntime.wsState.value == WsConnState.REGISTERED },
        send = { id, frame ->
            synchronized(connectLock) { id == activeConnectionId && ws?.send(frame.toString()) == true }
        },
    )

    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private val retry = WsRetryPolicy()
    private var networkCallbackRegistered = false
    private val connectLock = Any()
    @Volatile
    private var lastInboundAtMs: Long = 0L
    private val pendingPushAcks = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            synchronized(connectLock) {
                if (!shouldReconnect || !retry.network(network.networkHandle, validated)) return
                reconnectJob?.cancel()
                AgentRuntime.log("WS", "默认网络已通过验证，提前重连")
                connectInternalLocked()
            }
        }

        override fun onLost(network: Network) {
            synchronized(connectLock) { retry.network(network.networkHandle, validated = false) }
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(networkCallback)
        }
        networkCallbackRegistered = false
    }

    fun start(settings: AgentSettings) {
        synchronized(connectLock) {
            val prevSettings = currentSettings
            val sameTarget = prevSettings != null &&
                prevSettings.serverWsUrl.trim() == settings.serverWsUrl.trim() &&
                prevSettings.deviceId.trim() == settings.deviceId.trim() &&
                prevSettings.deviceToken == settings.deviceToken
            currentSettings = settings
            WeChatIsolationController.syncSettings(settings)
            WeChatIsolationController.refreshSystemProbe(context)
            managedSessionManager.onSettingsUpdated(settings.deviceId, settings.deviceToken.isNotBlank())
            shouldReconnect = true
            registerNetworkCallback()
            if (sameTarget && ws != null) {
                AgentRuntime.log("WS", "远程连接已在运行且目标一致，忽略重复启动（保持当前会话与核验凭证）")
                return
            }
            retry.reset()
            reconnectJob?.cancel()
            connectInternalLocked()
        }
    }

    fun stop(reason: String = "用户断开托管") {
        val old: WebSocket?
        val connId: String?
        synchronized(connectLock) {
            shouldReconnect = false
            unregisterNetworkCallback()
            retry.reset()
            reconnectJob?.cancel()
            heartbeatJob?.cancel()
            old = ws
            connId = activeConnectionId
            ws = null
            activeConnectionId = null
            failPendingPushAcks("连接已关闭: $reason")
            runCatching { old?.cancel() }
        }
        dispatcher.cancelActiveWork(reason)
        AgentRuntime.setWsState(WsConnState.DISCONNECTED)
        loginVerification.disconnected(connId)
        managedSessionManager.onDisconnected(connId, "连接已断开，已丢弃受管配置并停止旧核验")
        WeChatIsolationController.onConnectionStateChanged(false)
        AgentRuntime.log("WS", "已断开 Server 连接: $reason")
    }

    fun pushEvent(eventType: String, payload: JSONObject) {
        val activeWs = ws ?: return
        if (AgentRuntime.wsState.value != WsConnState.REGISTERED) return
        val frameText = runCatching {
            WsEventAckProtocol.buildValidatedEventPushFrameText("", eventType, payload)
        }.getOrElse { return }
        activeWs.send(frameText)
    }

    suspend fun pushEventWithAck(
        eventType: String,
        payload: JSONObject,
        timeoutMs: Long = 10_000L,
        onDispatched: () -> Unit = {},
    ): JSONObject {
        val activeWs = ws ?: throw IllegalStateException("WS_DISCONNECTED: 未连接 TouchLink Server，无法上传补收记录")
        if (AgentRuntime.wsState.value != WsConnState.REGISTERED) {
            throw IllegalStateException("WS_NOT_REGISTERED: 设备尚未完成 Server 注册，无法上传补收记录")
        }
        val reqId = "evt_" + UUID.randomUUID().toString().take(10)
        val frameText = WsEventAckProtocol.buildValidatedEventPushFrameText(reqId, eventType, payload)
        return WsEventAckProtocol.awaitAck(
            pendingMap = pendingPushAcks,
            reqId = reqId,
            timeoutMs = timeoutMs,
            onDispatched = onDispatched,
            sendFrame = { activeWs.send(frameText) },
        )
    }

    private fun failPendingPushAcks(reason: String) {
        val keys = pendingPushAcks.keys().toList()
        for (k in keys) {
            pendingPushAcks.remove(k)?.completeExceptionally(IllegalStateException(reason))
        }
    }

    private fun connectInternalLocked() {
        if (ws != null) return
        val s = currentSettings ?: return
        val baseUrl = s.serverWsUrl.trim()
        if (baseUrl.isEmpty()) {
            AgentRuntime.log("WS", "请先配置 Server WebSocket 地址")
            AgentRuntime.setWsState(WsConnState.DISCONNECTED)
            return
        }

        val sep = if (baseUrl.contains('?')) '&' else '?'
        val fullUrl = "${baseUrl}${sep}device_id=${s.deviceId}"

        AgentRuntime.setWsState(WsConnState.CONNECTING)
        AgentRuntime.log("WS", "正在连接 $fullUrl")

        val reqBuilder = Request.Builder()
            .url(fullUrl)
            .addHeader("X-Protocol-Version", "1.1")
        if (s.deviceToken.isNotBlank()) {
            reqBuilder.addHeader("Authorization", "Bearer ${s.deviceToken}")
        }

        lastInboundAtMs = SystemClock.elapsedRealtime()
        ws = client.newWebSocket(reqBuilder.build(), wsListener)
    }

    private val wsListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val connId = synchronized(connectLock) {
                if (webSocket !== ws) return
                lastInboundAtMs = SystemClock.elapsedRealtime()
                retry.opened(lastInboundAtMs)
                val s = currentSettings ?: settingsProvider()
                val id = managedSessionManager.openConnection(s.deviceId, s.deviceToken.isNotBlank())
                activeConnectionId = id
                AgentRuntime.bumpWsSessionEpoch()
                AgentRuntime.setWsState(WsConnState.CONNECTED)
                id
            }
            AgentRuntime.log("WS", "WebSocket 建连成功，发送设备注册...")
            sendRegister(webSocket, connId)
            startHeartbeatLoop(webSocket, connId)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== ws) return
            lastInboundAtMs = SystemClock.elapsedRealtime()
            val connId = activeConnectionId ?: return
            runCatching {
                val obj = JSONObject(text)
                val id = if (obj.has("id") && !obj.isNull("id")) obj.optString("id") else null
                val method = obj.optString("method", "")
                val latest = runCatching { settingsProvider() }.getOrElse { currentSettings ?: AgentSettings() }
                val latestDeviceId = latest.deviceId.trim()
                val latestHasAuth = latest.deviceToken.isNotBlank()

                if (method.isEmpty() && id != null) {
                    val pending = pendingPushAcks.remove(id)
                    if (pending != null) {
                        pending.complete(obj)
                        return
                    }
                    val hadManagedBefore = WeChatIsolationController.hasActiveManagedProfile(latestDeviceId)
                    when (val regRes = managedSessionManager.handleRegisterResponse(connId, id, obj, latestDeviceId, latestHasAuth)) {
                        is WsManagedProfileSessionManager.RegisterMatchResult.Matched -> {
                            if (!regRes.ok) {
                                AgentRuntime.log("WS", "设备注册失败: ${regRes.errorCode}")
                                webSocket.close(1000, "register failed")
                            } else {
                                AgentRuntime.setWsState(WsConnState.REGISTERED)
                                WeChatIsolationController.onConnectionStateChanged(true)
                                val hasManagedNow = WeChatIsolationController.hasActiveManagedProfile(latestDeviceId)
                                if (hasManagedNow && !hadManagedBefore) {
                                    sendHeartbeatFrame(webSocket, connId, includeAppUsage = false)
                                    com.touchlink.android.agent.AgentForegroundService.activeInstance?.refreshManagedStandbyOverlayIfNeeded()
                                }
                                if (hasManagedNow) {
                                    AgentRuntime.log("WS", "设备注册成功，已同步受管主微信配置（待核实）")
                                } else {
                                    AgentRuntime.log("WS", "设备注册成功，已进入在线待命池！")
                                }
                            }
                            return
                        }
                        WsManagedProfileSessionManager.RegisterMatchResult.NotMatched -> Unit
                    }
                    when (val hbRes = managedSessionManager.handleHeartbeatResponse(connId, id, obj, latestDeviceId, latestHasAuth)) {
                        is WsManagedProfileSessionManager.HeartbeatMatchResult.Matched -> {
                            synchronized(connectLock) {
                                if (webSocket !== ws) return
                                if (!obj.has("error")) retry.heartbeat(SystemClock.elapsedRealtime())
                            }
                            val hasManagedNow = WeChatIsolationController.hasActiveManagedProfile(latestDeviceId)
                            if (hasManagedNow != hadManagedBefore) {
                                sendHeartbeatFrame(webSocket, connId, includeAppUsage = false)
                                if (hasManagedNow) {
                                    com.touchlink.android.agent.AgentForegroundService.activeInstance?.refreshManagedStandbyOverlayIfNeeded()
                                }
                            }
                            if (hbRes.applied) {
                                AgentRuntime.log("WS", "已通过心跳通道同步受管主微信配置")
                            } else if (hbRes.cleared) {
                                AgentRuntime.log("WS", "受管主微信配置已撤销或停用，已停止旧核验")
                            }
                            return
                        }
                        WsManagedProfileSessionManager.HeartbeatMatchResult.NotMatched -> Unit
                    }
                }

                passiveReaders.firstOrNull { it.method == method }?.let { reader ->
                    val params = obj.optJSONObject("params") ?: return
                    if (id == null || !latestHasAuth) return
                    scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        fun current() = connId == activeConnectionId && webSocket === ws &&
                            AgentRuntime.wsState.value == WsConnState.REGISTERED &&
                            currentSettings?.deviceToken == latest.deviceToken &&
                            currentSettings?.deviceId == latestDeviceId &&
                            runCatching { settingsProvider().let {
                                it.deviceId == latestDeviceId && it.deviceToken == latest.deviceToken
                            } }.getOrDefault(false)
                        val reply = reader.respond(context, dispatcher, id, latestDeviceId, params, ::current)
                        if (current()) webSocket.send(reply.toString())
                    }
                    return
                }
                if (method == ListenerReady.METHOD) {
                    if (BuildConfig.LISTENER_READY && id != null && latestHasAuth &&
                        currentSettings?.deviceToken == latest.deviceToken
                    ) {
                        loginVerification.ready(connId, latestDeviceId, id, obj.optJSONObject("params") ?: return)
                    }
                    return
                }
                if (method == LoginVerification.METHOD && BuildConfig.LOGIN_VERIFICATION) {
                    val params = obj.optJSONObject("params") ?: return
                    if (latestHasAuth && currentSettings?.deviceToken == latest.deviceToken) {
                        loginVerification.receive(connId, latestDeviceId, id, params)
                    }
                    return
                }
                if (method == WsManagedProfileProtocol.METHOD_WECHAT_MANAGED_PROFILE) {
                    val hadManagedBefore = WeChatIsolationController.hasActiveManagedProfile(latestDeviceId)
                    val params = obj.optJSONObject("params") ?: JSONObject()
                    val reply = managedSessionManager.handlePeerManagedProfile(
                        connectionId = connId,
                        reqId = id,
                        params = params,
                        latestDeviceId = latestDeviceId,
                        latestHasDeviceAuth = latestHasAuth,
                    )
                    if (reply != null && webSocket === ws) {
                        webSocket.send(reply.toString())
                    }
                    val hasManagedNow = WeChatIsolationController.hasActiveManagedProfile(latestDeviceId)
                    if (hasManagedNow != hadManagedBefore && webSocket === ws) {
                        sendHeartbeatFrame(webSocket, connId, includeAppUsage = false)
                    }
                    return
                }

                if (method == "server.draining") {
                    AgentRuntime.log("WS", "收到服务端维护切换通知，准备重连...")
                    synchronized(connectLock) { if (webSocket === ws) retry.draining() }
                    return
                }

                if (method.isNotEmpty()) {
                    val params = obj.optJSONObject("params") ?: JSONObject()
                    dispatcher.dispatchAsync(id, method, params) { reply ->
                        if (webSocket === ws) {
                            webSocket.send(reply.toString())
                        }
                    }
                }
            }.onFailure { err ->
                AgentRuntime.log("WS", "解析下行消息失败: ${err::class.simpleName}")
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            synchronized(connectLock) {
                if (webSocket !== ws) return
                if (code == 4401) shouldReconnect = false
                lastInboundAtMs = SystemClock.elapsedRealtime()
            }
            AgentRuntime.log("WS", "服务端关闭连接 ($code): $reason")
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            val stopRetry = (code == 4401)
            handleDisconnected("closed($code): $reason", authRejected = stopRetry, deadSocket = webSocket)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val httpInfo = response?.let { " HTTP ${it.code}" }.orEmpty()
            // Only permanently stop reconnecting on explicit 401 auth rejection; transient proxy/WAF 403 must back off and retry.
            val stopRetry = (response?.code == 401)
            handleDisconnected("${t.message ?: "network error"}$httpInfo", authRejected = stopRetry, deadSocket = webSocket)
        }
    }

    private fun handleDisconnected(reason: String, authRejected: Boolean = false, deadSocket: WebSocket? = null) {
        val connId: String?
        val cleanReason = WeChatPrivacySanitizer.redactStrictWeChatMessage(reason)
        synchronized(connectLock) {
            if (deadSocket != null && ws !== deadSocket) {
                runCatching { deadSocket.cancel() }
                return
            }
            heartbeatJob?.cancel()
            connId = activeConnectionId
            ws = null
            activeConnectionId = null
            failPendingPushAcks("连接断开: $cleanReason")
            AgentRuntime.bumpWsSessionEpoch()
            AgentRuntime.setWsState(WsConnState.DISCONNECTED)
            if (authRejected) {
                shouldReconnect = false
            }
            // Do not let a route callback race the cleanup of the old session.
            reconnectJob?.cancel()
            runCatching { deadSocket?.cancel() }
        }
        dispatcher.cancelActiveWork("连接断开，中止本地动作")
        loginVerification.disconnected(connId)
        managedSessionManager.onDisconnected(
            connId,
            "连接已断开，已丢弃受管配置并停止旧核验",
            preserveForReconnect = shouldReconnect && !authRejected,
        )
        WeChatIsolationController.onConnectionStateChanged(false)
        synchronized(connectLock) {
            if (shouldReconnect && ws == null) {
                val ticket = retry.schedule()
                reconnectJob = scope.launch {
                    val waitMs = Random.nextLong(500L, ticket.maxDelayMs + 1L)
                    AgentRuntime.log("WS", "${"%.1f".format(waitMs / 1000.0)}s 后自动重连...")
                    delay(waitMs)
                    synchronized(connectLock) {
                        if (shouldReconnect && ws == null && retry.take(ticket)) connectInternalLocked()
                    }
                }
            }
        }
        AgentRuntime.log("WS", "连接断开: $cleanReason")
        if (authRejected) {
            AgentRuntime.log("WS", "鉴权被拒 (4401/401)，已停止自动重连，请检查 Device ID 与 Token")
        }
    }

    private fun sendRegister(webSocket: WebSocket, connectionId: String) {
        val s = currentSettings ?: return
        val ble = AgentRuntime.ble(context)
        val (w, h) = getDisplaySize()
        val caps = WsManagedProfileProtocol.withScopedIngressCapabilities(
            capabilities = AgentRuntime.currentCapabilities(context, screenCapture.isActive()) + loginVerification.capabilities() + readCapabilities(),
            managedProfileActive = WeChatIsolationController.hasActiveManagedProfile(s.deviceId),
        )
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val pm = context.packageManager
        val launchablePkgs = runCatching {
            pm.queryIntentActivities(mainIntent, 0)
                .mapNotNull { it.activityInfo?.packageName?.trim() }
                .filter { it.isNotEmpty() && it != context.packageName }
                .distinct()
                .take(160)
        }.getOrDefault(emptyList())
        val installed = if (launchablePkgs.isNotEmpty()) {
            launchablePkgs
        } else {
            listOf("com.tencent.mm", "com.ss.android.ugc.aweme", "com.android.settings").filter { pkg ->
                runCatching { pm.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
            }
        }

        val reqId = "reg_" + UUID.randomUUID().toString().take(8)
        managedSessionManager.recordRegisterRequest(connectionId, reqId)

        val params = JSONObject().apply {
            put("device_id", s.deviceId)
            put("pool_name", s.poolName)
            put("device_type", "phone")
            put("model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            put("android_api", Build.VERSION.SDK_INT)
            put("screen_w", w)
            put("screen_h", h)
            put("capabilities", JSONArray(caps).apply {
                if (BuildConfig.SB_DISPATCH) put(DispatchJournal.CAPABILITY)
                if (BuildConfig.SB_OWNER_EVENTS) put(com.touchlink.android.wechat.OwnerObservation.CAPABILITY)
            })
            put("installed_packages", JSONArray(installed))
            put("esp32_ready", ble.state.value == BleConnState.READY)
            put("esp32_touch_ready", ble.espTouchReady.value)
            put("esp32_battery", ble.espBatteryPercent.value)
            put("phone_battery", getPhoneBatteryPercent())
            put("app_version", context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty())
            put("protocol_version", "1.1")
            put(
                "supported_methods",
                JSONArray(
                    passiveReaders.filter { it.available() }.map { it.method } +
                    (if (BuildConfig.LISTENER_READY) listOf(ListenerReady.METHOD) else emptyList()) + listOf(
                        "device.capabilities",
                        "device.list_apps",
                        "observe.snapshot",
                        "action.exec",
                        "action.batch",
                        "action.read_list",
                        "task.cancel",
                        "emergency.stop",
                        "env.reset",
                        WsManagedProfileProtocol.METHOD_WECHAT_MANAGED_PROFILE,
                        "wechat.preparePrivateChat",
                        "wechat.verifiedSendReply", "wechat.attachment",
                        "wechat.esp32PinyinDraft",
                        "wechat.esp32PinyinApproveSend",
                        "wechat.esp32PinyinCancel",
                        DispatchJournal.LOOKUP,
                    ) + (if (BuildConfig.LOGIN_VERIFICATION) listOf(LoginVerification.METHOD) else emptyList()) +
                        (if (BuildConfig.SB_DISPATCH) listOf(DispatchJournal.TEXT, DispatchJournal.ATTACHMENT) else emptyList())
                )
            )
        }

        val frame = WsManagedProfileProtocol.buildRegisterFrame(reqId, params)
        webSocket.send(frame.toString())
    }

    // The normal 15s heartbeat often lands after the reply. Request the
    // authoritative tail via the existing ordered heartbeat protocol, once per
    // acknowledged batch. Do not delay the reply or upload app usage here.
    internal fun refreshAfterLiveArrival() {
        val (socket, id) = synchronized(connectLock) {
            (ws ?: return) to (activeConnectionId ?: return)
        }
        scope.launch {
            if (socket !== ws || activeConnectionId != id || AgentRuntime.wsState.value != WsConnState.REGISTERED)
                return@launch
            runCatching { sendHeartbeatFrame(socket, id, includeAppUsage = false) }
        }
    }

    private fun startHeartbeatLoop(webSocket: WebSocket, connectionId: String) {
        synchronized(connectLock) {
            if (webSocket !== ws) return
            heartbeatJob?.cancel()
            val openedAtMs = SystemClock.elapsedRealtime()
            lastInboundAtMs = openedAtMs
            heartbeatJob = scope.launch {
                while (isActive) {
                    val stillAlive = synchronized(connectLock) { ws === webSocket }
                    if (!stillAlive) break
                    delay(15_000L)
                    val aliveAfterWait = synchronized(connectLock) { ws === webSocket }
                    if (!aliveAfterWait) break
                    val nowEl = SystemClock.elapsedRealtime()
                    // Guard against zombie CONNECTED (never REGISTERED) sessions if device.register response was dropped.
                    if (AgentRuntime.wsState.value != WsConnState.REGISTERED && nowEl - openedAtMs >= 25_000L) {
                        AgentRuntime.log("WS", "设备注册超时未完成，主动重建连接")
                        handleDisconnected("device.register acknowledgment timeout", deadSocket = webSocket)
                        break
                    }
                    val sinceInbound = nowEl - lastInboundAtMs
                    if (sinceInbound > 95_000L) {
                        AgentRuntime.log("WS", "超过 ${sinceInbound}ms 未收到服务端任何消息，主动重建连接")
                        handleDisconnected("application heartbeat watchdog timeout (${sinceInbound}ms)", deadSocket = webSocket)
                        break
                    }
                    val latest = runCatching { settingsProvider() }.getOrElse { currentSettings ?: AgentSettings() }
                    if (managedSessionManager.onSettingsUpdated(latest.deviceId, latest.deviceToken.isNotBlank())) {
                        currentSettings = latest
                        handleDisconnected("device settings changed", deadSocket = webSocket)
                        break
                    }
                    if (!sendHeartbeatFrame(webSocket, connectionId, includeAppUsage = true)) {
                        AgentRuntime.log("WS", "心跳帧发送失败，主动重建连接")
                        handleDisconnected("heartbeat send returned false", deadSocket = webSocket)
                        break
                    }
                }
            }
        }
    }

    private fun sendHeartbeatFrame(
        webSocket: WebSocket,
        connectionId: String,
        includeAppUsage: Boolean,
    ): Boolean {
        val latest = runCatching { settingsProvider() }.getOrElse { currentSettings ?: AgentSettings() }
        val ble = AgentRuntime.ble(context)
        val caps = WsManagedProfileProtocol.withScopedIngressCapabilities(
            capabilities = AgentRuntime.currentCapabilities(context, screenCapture.isActive()) + loginVerification.capabilities() + readCapabilities(),
            managedProfileActive = WeChatIsolationController.hasActiveManagedProfile(latest.deviceId),
        )
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val rawFgPkg = AgentAccessibilityService.currentPackage.value
        val wechatBlocked = WeChatInAppAccountDetector.isWeChatPackage(rawFgPkg) &&
            !WeChatIsolationController.engine.checkScreenshotAllowed().allowed
        val params = JSONObject().apply {
            val now = SystemClock.elapsedRealtime()
            fun age(at: Long) = if (at in 1L..now) now - at else -1L
            put("wechat_listener_enabled", WeChatIsolationController.isNotificationListenerEnabled(context))
            put("wechat_listener_connected", WeChatNotificationListenerService.connected.value)
            put("wechat_window_ocr", WeChatOcrChatNavigator.canUseSilentWindowOcr(AgentAccessibilityService.instance))
            put("wechat_unlocked", AgentAccessibilityService.instance?.isDeviceInteractiveAndUnlocked() == true)
            put("wechat_patrol_age_ms", age(AgentRuntime.lastDutyTickElapsedMs))
            put("wechat_scan_age_ms", age(AgentRuntime.lastWeChatScanElapsedMs))
            put("foreground_pkg", if (wechatBlocked) "" else rawFgPkg)
            put("a11y_enabled", AgentAccessibilityService.connected.value)
            put("capabilities", JSONArray(caps).apply {
                if (BuildConfig.SB_DISPATCH) put(DispatchJournal.CAPABILITY)
                if (BuildConfig.SB_OWNER_EVENTS) put(com.touchlink.android.wechat.OwnerObservation.CAPABILITY)
            })
            put("esp32_ready", ble.state.value == BleConnState.READY)
            put("esp32_touch_ready", ble.espTouchReady.value)
            put("esp32_battery", ble.espBatteryPercent.value)
            put("phone_battery", getPhoneBatteryPercent())
            put("screen_on", pm.isInteractive)
            put("paused", AgentRuntime.devicePaused.value)
            put("active_task_id", AgentRuntime.activeTaskId.value ?: JSONObject.NULL)
            if (includeAppUsage && AgentRuntime.wsState.value == WsConnState.REGISTERED && webSocket === ws) {
                currentSettings?.let { appUsage.drain(it, System.currentTimeMillis()) }
                    ?.let { put("app_usage", it) }
            }
        }
        val hbReqId = "hb_" + UUID.randomUUID().toString().take(8)
        managedSessionManager.recordHeartbeatRequest(connectionId, hbReqId)
        val frame = WsManagedProfileProtocol.buildHeartbeatFrame(hbReqId, params, caps)
        return webSocket.send(frame.toString())
    }

    private fun getPhoneBatteryPercent(): Int {
        return runCatching {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            if (level >= 0 && scale > 0) (level * 100) / scale else -1
        }.getOrDefault(-1)
    }

    private fun getDisplaySize(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            max(1, b.width()) to max(1, b.height())
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            max(1, dm.widthPixels) to max(1, dm.heightPixels)
        }
    }
}
