package com.touchlink.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.touchlink.android.EspProvisionUiRequest
import com.touchlink.android.ble.EspAgentBleClient
import com.touchlink.android.ble.EspWifiAp
import com.touchlink.android.ble.EspWifiStatus
import com.touchlink.android.model.BleConnState
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal fun EspWifiStatus.confirmedNetwork(expected: String?): Boolean =
    isConnected && !authFailed && ssid.isNotBlank() && ip.isNotBlank() &&
        ip != "0.0.0.0" && (expected == null || ssid == expected)

@Composable
fun DeviceSetupDialog(
    ble: EspAgentBleClient,
    request: EspProvisionUiRequest,
    connect: () -> Unit,
    scan: () -> Unit,
    dismiss: () -> Unit,
    onPaired: () -> Unit,
    onReady: () -> Unit,
) {
    val state by ble.state.collectAsState()
    val mac = request.target
    var ssid by remember(request.nonce) { mutableStateOf(request.ssid) }
    var password by remember(request.nonce) { mutableStateOf(request.password) }
    var networks by remember { mutableStateOf(emptyList<EspWifiAp>()) }
    var paired by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var confirmed by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    var write by remember { mutableStateOf(false) }
    var attempted by remember { mutableStateOf<String?>(null) }

    // This effect belongs to the selected peripheral, not to the global Bluetooth status.
    LaunchedEffect(state, retry, request.nonce) {
        paired = false
        confirmed = ""
        checking = true
        val send = write
        write = false
        try {
            message = "请确认系统蓝牙配对"
            if (state != BleConnState.READY) {
                message = if (state == BleConnState.CONNECTING) "正在连接蓝牙，请确认配对" else "请打开蓝牙，确认设备已通电"
                return@LaunchedEffect
            }
            if (withTimeoutOrNull(18000L) {
                    while (!ble.pairedWith(mac)) delay(250)
                    true
                } != true) {
                message = "尚未完成配对，请重新连接这台设备"
                return@LaunchedEffect
            }
            paired = true
            if (send) {
                attempted = ssid
                message = "正在通过蓝牙设置 Wi-Fi"
                if (!ble.provisionWifi(ssid, password, targetMac = mac)) {
                    message = "未收到硬件确认，请检查蓝牙后重试"
                    return@LaunchedEffect
                }
            }
            message = "正在核实 ESP32 联网状态"
            if (send) delay(1200)
            for (i in 0 until 10) {
                val st = ble.queryWifiStatus()
                if (!ble.pairedWith(mac)) {
                    paired = false
                    message = "蓝牙已断开，请重新连接"
                    return@LaunchedEffect
                }
                if (st != null) {
                    ble.rememberPaired(mac)
                    onPaired()
                }
                if (st?.confirmedNetwork(attempted) == true && (send || request.ssid.isBlank() || st.ssid == request.ssid)) {
                    password = ""
                    confirmed = st.ssid
                    onReady()
                    message = "蓝牙配对成功，ESP32 已连接「"+st.ssid+"」"
                    return@LaunchedEffect
                }
                if (st?.authFailed == true && attempted != null) {
                    message = "Wi-Fi 密码有误，请重新输入。蓝牙已保留。"
                    return@LaunchedEffect
                }
                if (!send && st != null && !st.isConnecting) break
                if (!send && st == null && i >= 1) break
                delay(1100)
            }
            if (send) {
                message = "未确认已连接选定的网络，请检查 Wi-Fi 后重试"
            } else if (request.ssid.isBlank()) {
                message = "已配对，正在查找 2.4 GHz 网络"
                networks = ble.scanNearbyWifi().distinctBy { it.ssid }
                message = if (networks.isEmpty()) "蓝牙已连接，可输入网络名称或扫 Wi-Fi 分享码" else "请选择 2.4 GHz 网络，或扫描 Wi-Fi 分享码"
            } else {
                message = "已读取 Wi-Fi 分享码，请核对网络名称"
            }
        } catch (e: SecurityException) {
            paired = false
            message = "请允许访问附近设备后重试"
        } finally {
            checking = false
        }
    }

    AlertDialog(
        onDismissRequest = dismiss,
        containerColor = TouchLinkColors.CardBg,
        title = { Text(if (confirmed.isNotEmpty()) "设备已联网" else "连接 ESP32 · " + mac.replace(":", "").takeLast(4)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(message)
                if (paired && confirmed.isEmpty() && !checking) {
                    networks.forEach { ap ->
                        TextButton(onClick = {
                            if (ssid != ap.ssid) password = ""
                            ssid = ap.ssid
                        }) { Text((if (ssid == ap.ssid) "✓ " else "") + ap.ssid) }
                    }
                    OutlinedTextField(ssid, {
                        if (ssid != it) password = ""
                        ssid = it
                    }, label = { Text("Wi-Fi 名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(password, { password = it }, label = { Text("密码（开放网络可留空）") },
                        singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    TextButton(onClick = scan) { Text("扫 Wi-Fi 分享码填入") }
                    if (request.paired) TextButton(onClick = onReady) { Text("稍后再配网，使用手机网络") }
                }
            }
        },
        confirmButton = {
            when {
                confirmed.isNotEmpty() -> Button(onClick = dismiss) { Text("完成") }
                !paired -> Button(enabled = !checking, onClick = { connect(); retry++ }) { Text("连接 ESP32") }
                else -> Button(enabled = !checking && ssid.isNotBlank() && ssid.toByteArray().size <= 32,
                    onClick = { write = true; retry++ }) { Text(if (checking) "请稍候" else "连接 Wi-Fi") }
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("关闭") } },
    )
}
