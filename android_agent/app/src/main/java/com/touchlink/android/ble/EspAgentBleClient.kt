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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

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

    private var gatt: BluetoothGatt? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private var scanning = false

    private val ackMutex = Mutex()
    @Volatile
    private var pendingAck: CompletableDeferred<String>? = null

    @SuppressLint("MissingPermission")
    fun connectOrScan() {
        val bt = adapter
        if (bt == null || !bt.isEnabled) {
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
        rxChar = null
        txChar = null
        gatt?.let {
            runCatching { it.disconnect() }
            runCatching { it.close() }
        }
        gatt = null
        _state.value = BleConnState.DISCONNECTED
        _espHidReady.value = false
        _espTouchReady.value = false
    }

    @SuppressLint("MissingPermission")
    fun sendCommand(cmd: String): Boolean {
        val g = gatt ?: return false
        val rx = rxChar ?: return false
        val bytes = cmd.toByteArray(Charsets.UTF_8)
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
        if (ok) {
            AgentRuntime.log("TX", cmd)
        } else {
            AgentRuntime.log("BLE", "发送失败: $cmd")
        }
        return ok
    }

    suspend fun sendCommandAndWait(cmd: String, timeoutMs: Long = 2500L): String? = ackMutex.withLock {
        val waiter = CompletableDeferred<String>()
        pendingAck = waiter
        if (!sendCommand(cmd)) {
            pendingAck = null
            return@withLock null
        }
        val reply = withTimeoutOrNull(timeoutMs) { waiter.await() }
        if (pendingAck === waiter) {
            pendingAck = null
        }
        reply
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                AgentRuntime.log("BLE", "GATT 已连接，请求 MTU 247 并发现服务...")
                g.requestMtu(247)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                AgentRuntime.log("BLE", "GATT 已断开 (status=$status)")
                rxChar = null
                txChar = null
                _state.value = BleConnState.DISCONNECTED
                _espHidReady.value = false
                _espTouchReady.value = false
                runCatching { g.close() }
                if (gatt === g) gatt = null
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            AgentRuntime.log("BLE", "MTU=$mtu (status=$status)，开始发现服务")
            g.discoverServices()
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                AgentRuntime.log("BLE", "服务发现失败: $status")
                return
            }
            val svc = g.getService(UUID_NUS_SVC)
            if (svc == null) {
                AgentRuntime.log("BLE", "未找到 NUS 指令服务（请清除手机蓝牙缓存后重新配对 TouchLink）")
                return
            }
            rxChar = svc.getCharacteristic(UUID_NUS_RX)
            txChar = svc.getCharacteristic(UUID_NUS_TX)
            val tx = txChar
            if (tx != null) {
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
                }
            }
            _state.value = BleConnState.READY
            AgentRuntime.log("BLE", "TouchLink GATT 指令通道已就绪！")
            // Auto-sync phone wall-clock time to ESP32 PCF85063 RTC & query battery
            mainHandler.postDelayed({
                syncTimeToEsp32()
            }, 350L)
            mainHandler.postDelayed({
                sendCommand("ping")
            }, 700L)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (characteristic.uuid == UUID_NUS_TX) {
                handleTxNotify(value)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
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

    private fun handleTxNotify(value: ByteArray) {
        val text = value.toString(Charsets.UTF_8)
        AgentRuntime.log("RX", text)
        runCatching {
            val obj = org.json.JSONObject(text)
            if (obj.has("hid")) {
                _espHidReady.value = obj.optBoolean("hid", false)
            }
            if (obj.has("touch")) {
                _espTouchReady.value = obj.optBoolean("touch", false)
            }
            if (obj.has("bat")) {
                val bat = obj.optInt("bat", -1)
                val chg = obj.optBoolean("chg", false)
                if (bat >= 0) {
                    _espBatteryPercent.value = bat
                    _espBattery.value = if (chg) "⚡$bat%" else "$bat%"
                }
            }
        }
        pendingAck?.complete(text)
    }
}
