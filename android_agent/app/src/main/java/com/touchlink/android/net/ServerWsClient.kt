package com.touchlink.android.net

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.WindowManager
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.appUsage
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.capture.ScreenCaptureManager
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.model.BleConnState
import com.touchlink.android.model.WsConnState
import com.touchlink.android.wechat.WeChatInAppAccountDetector
import com.touchlink.android.wechat.WeChatIsolationController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

object WsEventAckProtocol {
    fun buildEventPushFrame(
        reqId: String,
        eventType: String,
        payload: JSONObject,
        tsMs: Long = System.currentTimeMillis(),
    ): JSONObject {
        return JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", reqId)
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

    fun extractEventPushResult(response: JSONObject): JSONObject {
        if (response.has("error") && !response.isNull("error")) {
            val msg = response.optJSONObject("error")?.optString("message", "Server rejected event") ?: "Server error"
            throw IllegalStateException(msg)
        }
        return response.optJSONObject("result")
            ?: throw IllegalStateException("SERVER_ACK_MISSING: 服务端未返回有效回执结果")
    }
}

class ServerWsClient(
    private val context: Context,
    private val scope: CoroutineScope,
    private val dispatcher: RpcDispatcher,
    private val screenCapture: ScreenCaptureManager,
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var ws: WebSocket? = null
    @Volatile
    private var shouldReconnect = false
    @Volatile
    private var currentSettings: AgentSettings? = null
    @Volatile
    private var registerReqId: String? = null

    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private var backoffMs = 1500L
    private var networkCallbackRegistered = false
    private val pendingPushAcks = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (shouldReconnect && ws == null) {
                AgentRuntime.log("WS", "检测到网络恢复，立即尝试重连...")
                backoffMs = 1500L
                reconnectJob?.cancel()
                connectInternal()
            }
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, networkCallback)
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
        currentSettings = settings
        WeChatIsolationController.syncSettings(settings)
        WeChatIsolationController.refreshSystemProbe(context)
        shouldReconnect = true
        backoffMs = 1500L
        registerNetworkCallback()
        connectInternal()
    }

    fun stop(reason: String = "用户断开托管") {
        shouldReconnect = false
        unregisterNetworkCallback()
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        dispatcher.cancelActiveWork(reason)
        val old = ws
        ws = null
        failPendingPushAcks("连接已关闭: $reason")
        runCatching { old?.close(1000, reason) }
        AgentRuntime.setWsState(WsConnState.DISCONNECTED)
        WeChatIsolationController.onConnectionStateChanged(false)
        AgentRuntime.log("WS", "已断开 Server 连接: $reason")
    }

    fun pushEvent(eventType: String, payload: JSONObject) {
        val activeWs = ws ?: return
        if (AgentRuntime.wsState.value != WsConnState.REGISTERED) return
        val frame = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("method", "event.push")
            put(
                "params",
                JSONObject()
                    .put("type", eventType)
                    .put("ts_ms", System.currentTimeMillis())
                    .put("payload", payload)
            )
        }
        activeWs.send(frame.toString())
    }

    suspend fun pushEventWithAck(
        eventType: String,
        payload: JSONObject,
        timeoutMs: Long = 10_000L,
    ): JSONObject {
        val activeWs = ws ?: throw IllegalStateException("WS_DISCONNECTED: 未连接 TouchLink Server，无法上传补收记录")
        if (AgentRuntime.wsState.value != WsConnState.REGISTERED) {
            throw IllegalStateException("WS_NOT_REGISTERED: 设备尚未完成 Server 注册，无法上传补收记录")
        }
        val reqId = "evt_" + UUID.randomUUID().toString().take(10)
        val deferred = CompletableDeferred<JSONObject>()
        pendingPushAcks[reqId] = deferred
        val frame = WsEventAckProtocol.buildEventPushFrame(reqId, eventType, payload)
        if (!activeWs.send(frame.toString())) {
            pendingPushAcks.remove(reqId)
            throw IllegalStateException("WS_SEND_FAILED: WebSocket 发送事件失败")
        }
        return try {
            withTimeout(timeoutMs) {
                val res = deferred.await()
                WsEventAckProtocol.extractEventPushResult(res)
            }
        } finally {
            pendingPushAcks.remove(reqId)
        }
    }

    private fun failPendingPushAcks(reason: String) {
        val keys = pendingPushAcks.keys().toList()
        for (k in keys) {
            pendingPushAcks.remove(k)?.completeExceptionally(IllegalStateException(reason))
        }
    }

    private fun connectInternal() {
        val s = currentSettings ?: return
        val baseUrl = s.serverWsUrl.trim()
        if (baseUrl.isEmpty()) {
            AgentRuntime.log("WS", "请先配置 Server WebSocket 地址")
            AgentRuntime.setWsState(WsConnState.DISCONNECTED)
            return
        }

        val sep = if (baseUrl.contains('?')) '&' else '?'
        val fullUrl = "${baseUrl}${sep}device_id=${s.deviceId}"

        runCatching { ws?.cancel() }
        ws = null
        AgentRuntime.setWsState(WsConnState.CONNECTING)
        AgentRuntime.log("WS", "正在连接 $fullUrl")

        val reqBuilder = Request.Builder()
            .url(fullUrl)
            .addHeader("X-Protocol-Version", "1.1")
        if (s.deviceToken.isNotBlank()) {
            reqBuilder.addHeader("Authorization", "Bearer ${s.deviceToken}")
        }

        ws = client.newWebSocket(reqBuilder.build(), wsListener)
    }

    private val wsListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (webSocket !== ws) return
            backoffMs = 1500L
            AgentRuntime.setWsState(WsConnState.CONNECTED)
            AgentRuntime.log("WS", "WebSocket 建连成功，发送设备注册...")
            sendRegister(webSocket)
            startHeartbeatLoop(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== ws) return
            runCatching {
                val obj = JSONObject(text)
                val id = if (obj.has("id") && !obj.isNull("id")) obj.optString("id") else null
                val method = obj.optString("method", "")

                // Response to our device.register or ACK-enabled event.push request
                if (method.isEmpty() && id != null) {
                    val pending = pendingPushAcks.remove(id)
                    if (pending != null) {
                        pending.complete(obj)
                        return
                    }
                    if (id == registerReqId) {
                        if (obj.has("error")) {
                            val errMsg = obj.optJSONObject("error")?.optString("message", "register failed")
                            AgentRuntime.log("WS", "设备注册失败: $errMsg")
                            webSocket.close(1000, "register failed")
                        } else {
                            AgentRuntime.setWsState(WsConnState.REGISTERED)
                            WeChatIsolationController.onConnectionStateChanged(true)
                            AgentRuntime.log("WS", "设备注册成功，已进入在线待命池！")
                        }
                        return
                    }
                }

                if (method == "server.draining") {
                    AgentRuntime.log("WS", "收到服务端维护切换通知，准备重连...")
                    backoffMs = 1000L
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
                AgentRuntime.log("WS", "解析下行消息失败: ${err.message}")
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== ws) return
            AgentRuntime.log("WS", "服务端关闭连接 ($code): $reason")
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== ws) return
            val stopRetry = (code == 4401)
            handleDisconnected("closed($code): $reason", authRejected = stopRetry)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (webSocket !== ws) return
            val httpInfo = response?.let { " HTTP ${it.code}" }.orEmpty()
            val stopRetry = (response?.code == 401 || response?.code == 403)
            handleDisconnected("${t.message ?: "network error"}$httpInfo", authRejected = stopRetry)
        }
    }

    private fun handleDisconnected(reason: String, authRejected: Boolean = false) {
        heartbeatJob?.cancel()
        ws = null
        failPendingPushAcks("连接断开: $reason")
        // Immediately stop any in-flight gestures when socket drops so phone never taps blindly!
        dispatcher.cancelActiveWork("连接断开，中止本地动作")
        AgentRuntime.setWsState(WsConnState.DISCONNECTED)
        WeChatIsolationController.onConnectionStateChanged(false)
        AgentRuntime.log("WS", "连接断开: $reason")
        if (authRejected) {
            shouldReconnect = false
            AgentRuntime.log("WS", "鉴权被拒 (4401/401)，已停止自动重连，请检查 Device ID 与 Token")
            return
        }
        if (!shouldReconnect) return

        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            // Full-jitter exponential backoff to prevent thundering-herd reconnect storms
            val waitMs = Random.nextLong(500L, backoffMs.coerceAtLeast(1000L) + 1L)
            AgentRuntime.log("WS", "${"%.1f".format(waitMs / 1000.0)}s 后自动重连...")
            delay(waitMs)
            backoffMs = min(30_000L, (backoffMs * 1.8).toLong())
            if (shouldReconnect && ws == null) {
                connectInternal()
            }
        }
    }

    private fun sendRegister(webSocket: WebSocket) {
        val s = currentSettings ?: return
        val ble = AgentRuntime.ble(context)
        val (w, h) = getDisplaySize()
        val caps = AgentRuntime.currentCapabilities(context, screenCapture.isActive())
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
        registerReqId = reqId

        val params = JSONObject().apply {
            put("device_id", s.deviceId)
            put("pool_name", s.poolName)
            put("device_type", "phone")
            put("model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            put("android_api", Build.VERSION.SDK_INT)
            put("screen_w", w)
            put("screen_h", h)
            put("capabilities", JSONArray(caps))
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
                    listOf(
                        "device.capabilities",
                        "device.list_apps",
                        "observe.snapshot",
                        "action.exec",
                        "action.batch",
                        "task.cancel",
                        "emergency.stop",
                        "env.reset",
                    )
                )
            )
        }

        val frame = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", reqId)
            put("method", "device.register")
            put("params", params)
        }
        webSocket.send(frame.toString())
    }

    private fun startHeartbeatLoop(webSocket: WebSocket) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && ws === webSocket) {
                delay(15_000L)
                val ble = AgentRuntime.ble(context)
                val caps = AgentRuntime.currentCapabilities(context, screenCapture.isActive())
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                val rawFgPkg = AgentAccessibilityService.currentPackage.value
                val wechatBlocked = WeChatInAppAccountDetector.isWeChatPackage(rawFgPkg) &&
                    !WeChatIsolationController.engine.checkScreenshotAllowed().allowed
                val params = JSONObject().apply {
                    put("foreground_pkg", if (wechatBlocked) "" else rawFgPkg)
                    put("a11y_enabled", AgentAccessibilityService.connected.value)
                    put("capabilities", JSONArray(caps))
                    put("esp32_ready", ble.state.value == BleConnState.READY)
                    put("esp32_touch_ready", ble.espTouchReady.value)
                    put("esp32_battery", ble.espBatteryPercent.value)
                    put("phone_battery", getPhoneBatteryPercent())
                    put("screen_on", pm.isInteractive)
                    put("paused", AgentRuntime.devicePaused.value)
                    put("active_task_id", AgentRuntime.activeTaskId.value ?: JSONObject.NULL)
                    if (AgentRuntime.wsState.value == WsConnState.REGISTERED && webSocket === ws) {
                        currentSettings?.let { appUsage.drain(it, System.currentTimeMillis()) }
                            ?.let { put("app_usage", it) }
                    }
                }
                val frame = JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("method", "device.heartbeat")
                    put("params", params)
                }
                if (!webSocket.send(frame.toString())) break
            }
        }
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
