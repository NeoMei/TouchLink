package com.touchlink.android.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.BleConnState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

data class EspWifiStatus(
    val state: Int = 0, // 0=disconnected, 1=connecting, 2=connected
    val ssid: String = "",
    val ip: String = "",
    val rssi: Int = 0,
    val savedCount: Int = 0,
    val autoConnect: Boolean = true,
    val authFailed: Boolean = false,
) {
    val isConnected: Boolean get() = state == 2
    val isConnecting: Boolean get() = state == 1
}

data class EspWifiAp(
    val ssid: String,
    val rssi: Int,
    val encrypted: Boolean,
    val saved: Boolean,
)

class EspAgentBleClient(private val context: Context) {
    companion object {
        const val TARGET_NAME = "TouchLink"
        val UUID_NUS_SVC: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val UUID_NUS_RX: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
        val UUID_NUS_TX: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
    }

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager.adapter
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(BleConnState.DISCONNECTED)
    val state: StateFlow<BleConnState> = _state.asStateFlow()

    private val _deviceInfo = MutableStateFlow("未连接")
    val deviceInfo: StateFlow<String> = _deviceInfo.asStateFlow()

    private val _espBattery = MutableStateFlow("--")
    val espBattery: StateFlow<String> = _espBattery.asStateFlow()

    private val _espBatteryPercent = MutableStateFlow(-1)
    val espBatteryPercent: StateFlow<Int> = _espBatteryPercent.asStateFlow()

    private val _espHidReady = MutableStateFlow(false)
    val espHidReady: StateFlow<Boolean> = _espHidReady.asStateFlow()

    private val _espTouchReady = MutableStateFlow(false)
    val espTouchReady: StateFlow<Boolean> = _espTouchReady.asStateFlow()

    private val _espMultitouchReady = MutableStateFlow(false)
    val espMultitouchReady: StateFlow<Boolean> = _espMultitouchReady.asStateFlow()

    private val _espWifiStatus = MutableStateFlow(EspWifiStatus())
    val espWifiStatus: StateFlow<EspWifiStatus> = _espWifiStatus.asStateFlow()

    @Volatile
    private var gatt: BluetoothGatt? = null
    @Volatile
    private var rxChar: BluetoothGattCharacteristic? = null
    @Volatile
    private var txChar: BluetoothGattCharacteristic? = null
    @Volatile
    private var negotiatedMtu: Int = 23
    @Volatile
    private var scanning = false

    private val ackMutex = Mutex()
    private val cmdSeq = java.util.concurrent.atomic.AtomicInteger(1)
    @Volatile
    private var pendingAckId: Int? = null
    @Volatile
    private var pendingAck: CompletableDeferred<String>? = null
    @Volatile
    private var readyFallbackRunnable: Runnable? = null

    @SuppressLint("MissingPermission")
    fun connectOrScan() {
        val pinned = preferredTarget
        if (pinned.isNotEmpty()) {
            connectAddress(pinned)
            return
        }
        val bt = adapter
        if (bt == null || !bluetoothEnabled()) {
            AgentRuntime.log("BLE", "请先打开手机蓝牙")
            return
        }

        // 1. Fast path: already paired to Android HID (ESP32 won't advertise while connected!)
        val bonded = bt.bondedDevices?.firstOrNull {
            it.name?.equals(TARGET_NAME, ignoreCase = true) == true
        }
        if (bonded != null) {
            AgentRuntime.log("BLE", "发现已配对设备 ${bonded.name} (${bonded.address})，直连 GATT...")
            connectToDevice(bonded)
            return
        }

        // 2. Fallback: BLE scan for TouchLink
        startScan(bt)
    }

    private val config = context.getSharedPreferences("esp_setup", Context.MODE_PRIVATE)
    @Volatile private var preferredTarget = config.getString("paired_mac", "").orEmpty()

    @SuppressLint("MissingPermission")
    fun bluetoothEnabled(): Boolean = runCatching { adapter?.isEnabled == true }.getOrDefault(false)

    fun matchesAddress(mac: String): Boolean = gatt?.device?.address == mac

    @SuppressLint("MissingPermission")
    fun pairedWith(mac: String): Boolean = runCatching {
        val device = gatt?.device ?: return false
        _state.value == BleConnState.READY && device.address == mac && device.bondState == BluetoothDevice.BOND_BONDED
    }.getOrDefault(false)

    fun lastPairedAddress(): String? =
        config.getString("paired_mac", null)?.takeIf { BluetoothAdapter.checkBluetoothAddress(it) }

    // Recovery must never pair a new peripheral or select another one by advertised name.
    @SuppressLint("MissingPermission")
    internal fun reconnectBonded(mac: String) {
        if (mac != lastPairedAddress() || _state.value != BleConnState.DISCONNECTED) return
        try {
            val device = adapter?.getRemoteDevice(mac) ?: return
            if (device.bondState == BluetoothDevice.BOND_BONDED) connectToDevice(device)
        } catch (_: SecurityException) {
            AgentRuntime.log("BLE", "请在设备页确认蓝牙权限")
        }
    }

    fun rememberPaired(mac: String) {
        if (pairedWith(mac)) config.edit().putString("paired_mac", mac).apply()
    }

    @SuppressLint("MissingPermission")
    fun connectAddress(mac: String) {
        val bt = adapter ?: return
        if (!bluetoothEnabled()) return
        // Never fall back to a nearby device with the same advertised name.
        val device = bt.getRemoteDevice(mac)
        preferredTarget = mac
        if (pairedWith(mac)) return
        if (device.bondState == BluetoothDevice.BOND_NONE) device.createBond()
        connectToDevice(device)
    }

    @SuppressLint("MissingPermission")
    private fun startScan(bt: BluetoothAdapter) {
        val scanner = bt.bluetoothLeScanner
        if (scanner == null) {
            AgentRuntime.log("BLE", "无法获取 BLE Scanner")
            return
        }
        stopScan()
        scanning = true
        _state.value = BleConnState.SCANNING
        AgentRuntime.log("BLE", "正在扫描 $TARGET_NAME（建议先在系统蓝牙配对它以启用 HID 触控）...")

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner.startScan(null, settings, scanCallback)
        mainHandler.postDelayed({
            if (scanning) {
                stopScan()
                _state.value = BleConnState.DISCONNECTED
                AgentRuntime.log("BLE", "扫描超时：请确认 ESP32 已上电并先在系统蓝牙中配对 TouchLink")
            }
        }, 10_000L)
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        if (!scanning) return
        scanning = false
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!scanning || preferredTarget.isNotEmpty()) return
            val dev = result.device ?: return
            val name = dev.name ?: result.scanRecord?.deviceName ?: return
            if (name.equals(TARGET_NAME, ignoreCase = true)) {
                stopScan()
                AgentRuntime.log("BLE", "扫描到 $name (${dev.address})，开始连接...")
                connectToDevice(dev)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice) {
        disconnect()
        _state.value = BleConnState.CONNECTING
        _deviceInfo.value = "${device.name ?: TARGET_NAME} (${device.address})"
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        stopScan()
        readyFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        readyFallbackRunnable = null
        _espWifiStatus.value = EspWifiStatus()
        pendingAck?.complete("")
        pendingAck = null
        pendingAckId = null
        rxChar = null
        txChar = null
        val old = gatt
        gatt = null
        old?.let {
            runCatching { it.disconnect() }
            runCatching { it.close() }
        }
        _state.value = BleConnState.DISCONNECTED
        _espHidReady.value = false
        _espTouchReady.value = false
        _espMultitouchReady.value = false
    }

    @SuppressLint("MissingPermission")
    fun sendCommand(cmd: String, target: BluetoothGatt? = null): Boolean {
        val g = gatt ?: return false
        if (target != null && g !== target) return false
        val rx = rxChar ?: return false
        val bytes = cmd.toByteArray(Charsets.UTF_8)
        val maxPayload = (negotiatedMtu - 3).coerceAtLeast(20)
        if (bytes.size > maxPayload) {
            AgentRuntime.log("BLE", "指令超 MTU (${bytes.size}B > ${maxPayload}B)")
            return false
        }
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(
                rx,
                bytes,
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            ) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            @Suppress("DEPRECATION")
            rx.value = bytes
            @Suppress("DEPRECATION")
            g.writeCharacteristic(rx)
        }
        val logSummary = redactSensitiveCmd(cmd)
        if (ok) {
            AgentRuntime.log("TX", logSummary)
        } else {
            AgentRuntime.log("BLE", "发送失败: $logSummary")
        }
        return ok
    }

    /** Sends emergency stop with brief retries so a busy GATT write queue never drops a stop! */
    fun sendEmergencyStopWithRetry() {
        val payload = """{"cmd":"stop"}"""
        if (sendCommand(payload)) return
        mainHandler.postDelayed({
            if (!sendCommand(payload)) {
                mainHandler.postDelayed({ sendCommand(payload) }, 60L)
            }
        }, 45L)
    }

    fun maxPayloadBytes(): Int = (negotiatedMtu - 3).coerceAtLeast(20)

    private fun redactSensitiveCmd(cmd: String): String {
        if (!cmd.startsWith("{")) return cmd.take(64)
        return runCatching {
            val obj = org.json.JSONObject(cmd)
            val name = obj.optString("cmd", "?")
            if (name in setOf("wifi_set", "server_set", "text")) {
                """{"cmd":"$name","redacted":true}"""
            } else {
                cmd.take(120)
            }
        }.getOrElse { cmd.take(64) }
    }

    suspend fun sendCommandAndWait(cmd: String, timeoutMs: Long = 2500L, target: BluetoothGatt? = null): String? = ackMutex.withLock {
        val seq = cmdSeq.getAndIncrement()
        val wireCmd = if (cmd.trimStart().startsWith("{")) {
            runCatching {
                org.json.JSONObject(cmd).apply {
                    if (!has("id")) put("id", seq)
                }.toString()
            }.getOrDefault(cmd)
        } else {
            cmd
        }
        val expectedId = if (wireCmd.trimStart().startsWith("{")) {
            runCatching { org.json.JSONObject(wireCmd).optInt("id", seq) }.getOrDefault(seq)
        } else null

        val waiter = CompletableDeferred<String>()
        pendingAckId = expectedId
        pendingAck = waiter
        try {
            if (!sendCommand(wireCmd, target)) return@withLock null
            withTimeoutOrNull(timeoutMs) { waiter.await().ifBlank { null } }
        } finally {
            if (pendingAck === waiter) {
                pendingAck = null
                pendingAckId = null
            }
        }
    }

    private fun markReadyAndInit() {
        readyFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        readyFallbackRunnable = null
        if (_state.value == BleConnState.READY) return
        _state.value = BleConnState.READY
        AgentRuntime.log("BLE", "TouchLink GATT 指令通道已就绪 (MTU=$negotiatedMtu)！")
        mainHandler.postDelayed({ syncTimeToEsp32() }, 250L)
        mainHandler.postDelayed({ sendCommand("""{"cmd":"ping"}""") }, 650L)
        mainHandler.postDelayed({ sendCommand("""{"cmd":"wifi_status"}""") }, 1100L)
    }

    @SuppressLint("MissingPermission")
    private fun refreshGattCacheAndRediscover(g: BluetoothGatt, reason: String): Boolean {
        if (cacheRefreshAttempted) return false
        cacheRefreshAttempted = true
        readyFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        readyFallbackRunnable = null
        rxChar = null
        txChar = null
        if (_state.value == BleConnState.READY) {
            _state.value = BleConnState.CONNECTING
        }
        val refreshed = runCatching {
            val m = g.javaClass.getMethod("refresh")
            (m.invoke(g) as? Boolean) ?: false
        }.getOrDefault(false)
        AgentRuntime.log("BLE", "检测到蓝牙 GATT 句柄变更 ($reason, refresh=$refreshed)，正在自动重新发现服务...")
        mainHandler.postDelayed({
            if (gatt === g) {
                runCatching { g.discoverServices() }
            }
        }, 160L)
        return true
    }

    @Volatile
    private var cacheRefreshAttempted = false

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (gatt !== g) return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                negotiatedMtu = 23
                cacheRefreshAttempted = false
                AgentRuntime.log("BLE", "GATT 已连接，请求 MTU 247 并发现服务...")
                if (!g.requestMtu(247)) {
                    g.discoverServices()
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                AgentRuntime.log("BLE", "GATT 已断开 (status=$status)")
                readyFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
                readyFallbackRunnable = null
                cacheRefreshAttempted = false
                rxChar = null
                txChar = null
                _espWifiStatus.value = EspWifiStatus()
                pendingAck?.complete("")
                pendingAck = null
                pendingAckId = null
                _state.value = BleConnState.DISCONNECTED
                _espHidReady.value = false
                _espTouchReady.value = false
                runCatching { g.close() }
                if (gatt === g) gatt = null
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (gatt !== g) return
            if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) {
                negotiatedMtu = mtu
            }
            AgentRuntime.log("BLE", "MTU=$negotiatedMtu (status=$status)，开始发现服务")
            g.discoverServices()
        }

        @SuppressLint("MissingPermission")
        override fun onServiceChanged(g: BluetoothGatt) {
            if (gatt !== g) return
            readyFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
            readyFallbackRunnable = null
            rxChar = null
            txChar = null
            if (_state.value == BleConnState.READY) {
                _state.value = BleConnState.CONNECTING
            }
            AgentRuntime.log("BLE", "收到固件 Service Changed (0x2A05) 通知，自动刷新 GATT 句柄...")
            mainHandler.postDelayed({
                if (gatt === g) {
                    runCatching { g.discoverServices() }
                }
            }, 120L)
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (gatt !== g) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                AgentRuntime.log("BLE", "服务发现失败: $status")
                return
            }
            val svc = g.getService(UUID_NUS_SVC)
            val rx = svc?.getCharacteristic(UUID_NUS_RX)
            val tx = svc?.getCharacteristic(UUID_NUS_TX)
            if (svc == null || rx == null || tx == null) {
                if (!refreshGattCacheAndRediscover(g, "missing_nus_characteristics")) {
                    AgentRuntime.log("BLE", "未找到 NUS 指令服务（请关闭再打开手机蓝牙后重试）")
                }
                return
            }
            rxChar = rx
            txChar = tx
            g.setCharacteristicNotification(tx, true)
            val cccd = tx.getDescriptor(UUID_CCCD)
            if (cccd != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                }
                // Wait for onDescriptorWrite, with 800ms safety fallback
                val fallback = Runnable { if (gatt === g) markReadyAndInit() }
                readyFallbackRunnable = fallback
                mainHandler.postDelayed(fallback, 800L)
                return
            }
            markReadyAndInit()
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (gatt !== g) return
            if (descriptor.uuid == UUID_CCCD) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    if (refreshGattCacheAndRediscover(g, "cccd_write_status=$status")) {
                        return
                    }
                }
                markReadyAndInit()
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (gatt !== g) return
            if (characteristic.uuid == UUID_NUS_RX && status != BluetoothGatt.GATT_SUCCESS) {
                refreshGattCacheAndRediscover(g, "rx_write_status=$status")
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (gatt !== g) return
            if (characteristic.uuid == UUID_NUS_TX) {
                handleTxNotify(value)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (gatt !== g) return
            if (characteristic.uuid == UUID_NUS_TX) {
                @Suppress("DEPRECATION")
                handleTxNotify(characteristic.value ?: return)
            }
        }
    }

    fun syncTimeToEsp32() {
        val nowSec = System.currentTimeMillis() / 1000L
        val tzOffsetSec = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000
        sendCommand("""{"cmd":"set_time","ts":$nowSec,"tz":$tzOffsetSec}""")
    }

    suspend fun queryWifiStatus(): EspWifiStatus? {
        val raw = sendCommandAndWait("""{"cmd":"wifi_status"}""", 3000L) ?: return null
        return runCatching {
            val o = org.json.JSONObject(raw)
            if (o.optString("cmd") != "wifi_status") return@runCatching null
            EspWifiStatus(
                state = o.optInt("state", 0),
                ssid = o.optString("ssid", ""),
                ip = o.optString("ip", ""),
                rssi = o.optInt("rssi", 0),
                savedCount = o.optInt("saved_count", 0),
                autoConnect = o.optBoolean("auto_connect", true),
                authFailed = o.optBoolean("auth_failed", false),
            ).also { _espWifiStatus.value = it }
        }.getOrNull()
    }

    suspend fun scanNearbyWifi(): List<EspWifiAp> {
        sendCommandAndWait("""{"cmd":"wifi_scan"}""", 2500L)
        delay(2200L)
        val raw = sendCommandAndWait("""{"cmd":"wifi_scan_results"}""", 3500L) ?: return emptyList()
        return runCatching {
            val o = org.json.JSONObject(raw)
            val arr = o.optJSONArray("aps") ?: return@runCatching emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val ssid = item.optString("s", "").trim()
                    if (ssid.isNotEmpty()) {
                        add(
                            EspWifiAp(
                                ssid = ssid,
                                rssi = item.optInt("r", -90),
                                encrypted = item.optInt("e", 1) != 0,
                                saved = item.optInt("sv", 0) != 0,
                            )
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    suspend fun provisionWifi(
        ssid: String, password: String, serverUrl: String? = null, targetMac: String = "",
    ): Boolean {
        val target = gatt ?: return false
        if (targetMac.isNotEmpty() && (target.device.address != targetMac || !pairedWith(targetMac))) return false
        val payload = org.json.JSONObject().apply {
            put("cmd", "wifi_set")
            put("ssid", ssid)
            put("pass", password)
            if (!serverUrl.isNullOrBlank()) {
                put("server_url", serverUrl.trim())
            }
        }.toString()
        val reply = sendCommandAndWait(payload, 3500L, target) ?: return false
        return runCatching { org.json.JSONObject(reply).optBoolean("ok", false) }.getOrDefault(false)
    }

    suspend fun forgetWifi(ssid: String? = null): Boolean {
        val payload = org.json.JSONObject().apply {
            put("cmd", "wifi_forget")
            if (!ssid.isNullOrBlank()) put("ssid", ssid.trim())
        }.toString()
        val reply = sendCommandAndWait(payload, 3000L) ?: return false
        return runCatching { org.json.JSONObject(reply).optBoolean("ok", false) }.getOrDefault(false)
    }

    private fun handleTxNotify(value: ByteArray) {
        val text = value.toString(Charsets.UTF_8)
        AgentRuntime.log("RX", text)
        var parsedObj: org.json.JSONObject? = null
        runCatching {
            val obj = org.json.JSONObject(text)
            parsedObj = obj
            if (obj.has("hid")) {
                _espHidReady.value = obj.optBoolean("hid", false)
            }
            if (obj.has("touch")) {
                _espTouchReady.value = obj.optBoolean("touch", false)
            }
            if (obj.has("mt")) {
                _espMultitouchReady.value = obj.optBoolean("mt", false)
            }
            if (obj.has("bat")) {
                val bat = obj.optInt("bat", -1)
                val chg = obj.optBoolean("chg", false)
                if (bat >= 0) {
                    _espBatteryPercent.value = bat
                    _espBattery.value = if (chg) "⚡$bat%" else "$bat%"
                }
            }
            if (obj.optString("cmd") == "wifi_status") {
                _espWifiStatus.value = EspWifiStatus(
                    state = obj.optInt("state", 0),
                    ssid = obj.optString("ssid", ""),
                    ip = obj.optString("ip", ""),
                    rssi = obj.optInt("rssi", 0),
                    savedCount = obj.optInt("saved_count", 0),
                    autoConnect = obj.optBoolean("auto_connect", true),
                    authFailed = obj.optBoolean("auth_failed", false),
                )
            }
        }
        val waiter = pendingAck ?: return
        val expectedId = pendingAckId
        val obj = parsedObj
        if (obj != null) {
            // Strict id matching when firmware echoes `id`; ignore unsolicited status/telemetry notifies!
            if (expectedId != null && obj.has("id")) {
                if (obj.optInt("id", -1) == expectedId) {
                    waiter.complete(text)
                }
                return
            }
            // Legacy firmware without `id`: only complete if frame actually has `ok` or `cmd`
            if (!obj.has("ok") && !obj.has("cmd")) {
                return
            }
        }
        waiter.complete(text)
    }
}
