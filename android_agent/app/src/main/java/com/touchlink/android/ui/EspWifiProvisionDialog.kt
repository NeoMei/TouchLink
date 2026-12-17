package com.touchlink.android.ui

import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.touchlink.android.ble.EspAgentBleClient
import com.touchlink.android.ble.EspWifiAp
import com.touchlink.android.model.BleConnState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

sealed interface QrProvisionPayload {
    data class WifiCredentials(val ssid: String, val password: String) : QrProvisionPayload
    data class EspPairTarget(val bleName: String, val mac: String) : QrProvisionPayload
}

/**
 * Parses either:
 *  1) Standard Wi-Fi share QR: `WIFI:T:WPA;S:MyWifi;P:MyPass;;`
 *  2) TouchLink ESP32 setup QR: `https://touchlink.quukk.com/setup?ble=TouchLink&mac=AA:BB:...`
 *     or `touchlink://setup?ble=TouchLink&mac=AA:BB:...`
 */
fun parseProvisionQr(raw: String): QrProvisionPayload? {
    val text = raw.trim()
    if (text.isEmpty()) return null

    if (text.startsWith("WIFI:", ignoreCase = true)) {
        val body = text.substring(5)
        fun extractField(key: String): String {
            val regex = Regex("(?:^|;)$key:((?:\\\\.|[^;])*)")
            val m = regex.find(body) ?: return ""
            return m.groupValues[1].replace(Regex("\\\\([\\\\;,:])"), "$1")
        }
        val ssid = extractField("S").trim()
        val pass = extractField("P")
        if (ssid.isNotEmpty()) {
            return QrProvisionPayload.WifiCredentials(ssid, pass)
        }
        return null
    }

    if (text.startsWith("touchlink://setup", ignoreCase = true) ||
        text.contains("/setup", ignoreCase = true)
    ) {
        val uri = runCatching { Uri.parse(text) }.getOrNull() ?: return null
        val ble = uri.getQueryParameter("ble")?.trim().orEmpty().ifEmpty { EspAgentBleClient.TARGET_NAME }
        val mac = uri.getQueryParameter("mac")?.trim().orEmpty()
        return QrProvisionPayload.EspPairTarget(bleName = ble, mac = mac)
    }

    return null
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EspWifiProvisionDialog(
    ble: EspAgentBleClient,
    initialSsid: String = "",
    initialPassword: String = "",
    autoScanOnReady: Boolean = false,
    defaultServerUrl: String = "wss://touchlink.quukk.com/ws/v1/device",
    onRequestBleConnect: () -> Unit,
    onRequestScanQr: () -> Unit,
    onOpenBuyHardware: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val bleState by ble.state.collectAsState()
    val wifiStatus by ble.espWifiStatus.collectAsState()

    var ssid by remember(initialSsid) { mutableStateOf(initialSsid) }
    var password by remember(initialPassword) { mutableStateOf(initialPassword) }
    var showPass by remember { mutableStateOf(false) }
    var syncServer by remember { mutableStateOf(false) }
    var serverUrl by remember { mutableStateOf(defaultServerUrl) }

    var scanning by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var nearbyAps by remember { mutableStateOf<List<EspWifiAp>>(emptyList()) }
    var feedback by remember { mutableStateOf("") }

    LaunchedEffect(bleState, autoScanOnReady) {
        if (bleState == BleConnState.READY) {
            val st = ble.queryWifiStatus()
            if (autoScanOnReady && (st == null || !st.isConnected) && nearbyAps.isEmpty() && !scanning) {
                scanning = true
                feedback = "蓝牙已自动配对连接！正在扫描附近 2.4GHz Wi-Fi..."
                val aps = ble.scanNearbyWifi()
                nearbyAps = aps
                scanning = false
                feedback = if (aps.isNotEmpty()) {
                    "蓝牙已就绪 · 请点选下方 2.4GHz Wi-Fi 并输入密码"
                } else {
                    "蓝牙已就绪 · 请输入 Wi-Fi 名称或再扫路由器 Wi-Fi 二维码"
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = TouchLinkColors.CardBg,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("ESP32 蓝牙 / 扫码配网", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = TouchLinkColors.InkPrimary)
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (bleState == BleConnState.READY) TouchLinkColors.MintSoftBg else TouchLinkColors.GoldBg,
                ) {
                    Text(
                        text = if (bleState == BleConnState.READY) "蓝牙已就绪" else bleState.label,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (bleState == BleConnState.READY) TouchLinkColors.BrandDark else TouchLinkColors.GoldText,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Live ESP32 Wi-Fi status banner
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (wifiStatus.isConnected) TouchLinkColors.MintSoftBg else TouchLinkColors.CanvasBg,
                    border = BorderStroke(1.dp, if (wifiStatus.isConnected) TouchLinkColors.MintSoftBorder else TouchLinkColors.CardBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = when {
                                bleState != BleConnState.READY -> "尚未连接 ESP32 蓝牙（请先点下方连接或扫码）"
                                wifiStatus.isConnected -> "ESP32 已连网：${wifiStatus.ssid}"
                                wifiStatus.isConnecting -> "ESP32 正在连接：${wifiStatus.ssid}..."
                                wifiStatus.authFailed -> "Wi-Fi 密码校验失败，请重新输入"
                                else -> "ESP32 当前未连接 Wi-Fi（已保存 ${wifiStatus.savedCount} 个网络）"
                            },
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                            color = if (wifiStatus.isConnected) TouchLinkColors.BrandDark else TouchLinkColors.InkPrimary,
                        )
                        if (wifiStatus.isConnected) {
                            Text(
                                text = "IP: ${wifiStatus.ip} · 信号 ${wifiStatus.rssi} dBm",
                                fontSize = 11.sp,
                                color = TouchLinkColors.InkSecondary,
                            )
                        }
                    }
                }

                // Quick action row: Connect BLE / Scan ESP32 Nearby Wi-Fi / Scan QR
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (bleState != BleConnState.READY) {
                        Button(
                            onClick = onRequestBleConnect,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
                        ) {
                            Text("连接 ESP32", fontSize = 12.sp)
                        }
                    } else {
                        OutlinedButton(
                            enabled = !scanning,
                            onClick = {
                                scope.launch {
                                    scanning = true
                                    feedback = "正在通过蓝牙让 ESP32 扫描附近 2.4GHz Wi-Fi..."
                                    val aps = ble.scanNearbyWifi()
                                    nearbyAps = aps
                                    scanning = false
                                    feedback = if (aps.isNotEmpty()) {
                                        "已扫到 ${aps.size} 个 2.4GHz 热点，点选即可填入"
                                    } else {
                                        "暂未扫到可用热点，可直接手动输入或扫 Wi-Fi 二维码"
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(if (scanning) "扫描中..." else "扫附近 2.4G Wi-Fi", fontSize = 12.sp)
                        }
                    }
                    OutlinedButton(
                        onClick = onRequestScanQr,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text("扫二维码填入", fontSize = 12.sp)
                    }
                }

                if (nearbyAps.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        nearbyAps.forEach { ap ->
                            val selected = ssid == ap.ssid
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (selected) TouchLinkColors.MintSoftBg else TouchLinkColors.CanvasBg,
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) TouchLinkColors.BrandMint else TouchLinkColors.CardBorder,
                                ),
                                modifier = Modifier.clickable {
                                    ssid = ap.ssid
                                    feedback = "已选择「${ap.ssid}」（${ap.rssi} dBm）"
                                },
                            ) {
                                Text(
                                    text = "${if (ap.saved) "★ " else ""}${ap.ssid} (${ap.rssi}dB)",
                                    fontSize = 11.5.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (selected) TouchLinkColors.BrandDark else TouchLinkColors.InkPrimary,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = TouchLinkColors.SubtleBg)

                OutlinedTextField(
                    value = ssid,
                    onValueChange = { ssid = it },
                    label = { Text("Wi-Fi 名称 (SSID · 仅 2.4GHz)") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Wi-Fi 密码（无密码留空）") },
                    singleLine = true,
                    visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showPass = !showPass }) {
                            Text(if (showPass) "隐藏" else "显示", fontSize = 11.sp)
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { syncServer = !syncServer }
                        .background(TouchLinkColors.CanvasBg, RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("顺便同步 ESP32 云端直连地址", fontSize = 12.sp, color = TouchLinkColors.InkSecondary)
                    Text(
                        if (syncServer) "已开启" else "点击展开",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TouchLinkColors.BrandDark,
                    )
                }

                if (syncServer) {
                    OutlinedTextField(
                        value = serverUrl,
                        onValueChange = { serverUrl = it },
                        label = { Text("Server WebSocket URL") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (feedback.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(TouchLinkColors.CanvasBg, RoundedCornerShape(10.dp))
                            .padding(10.dp)
                    ) {
                        Text(feedback, fontSize = 12.sp, color = TouchLinkColors.BrandDark)
                    }
                }

                if (bleState != BleConnState.READY) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenBuyHardware)
                            .background(TouchLinkColors.MintSoftBg, RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("还没有灵指 ESP32-S3 硬件？", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = TouchLinkColors.BrandDark)
                            Text("官方物理触控执行器 · 背面一扫即连蓝牙与 Wi-Fi", fontSize = 11.sp, color = TouchLinkColors.InkSecondary)
                        }
                        Text("去购买 →", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = TouchLinkColors.BrandDark)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = bleState == BleConnState.READY && ssid.isNotBlank() && !sending,
                onClick = {
                    scope.launch {
                        sending = true
                        feedback = "正在通过蓝牙写入「${ssid.trim()}」..."
                        val ok = ble.provisionWifi(
                            ssid = ssid.trim(),
                            password = password,
                            serverUrl = if (syncServer) serverUrl.trim() else null,
                        )
                        if (!ok) {
                            feedback = "蓝牙写入失败，请确认 ESP32 蓝牙连接正常"
                            sending = false
                            return@launch
                        }
                        feedback = "凭据已下发！正在等待 ESP32 连入 Wi-Fi 并获取 IP..."
                        repeat(7) {
                            delay(1500L)
                            val st = ble.queryWifiStatus()
                            if (st != null && st.isConnected) {
                                feedback = "配网成功！ESP32 已连入「${st.ssid}」，IP: ${st.ip}"
                                sending = false
                                return@launch
                            }
                            if (st != null && st.authFailed) {
                                feedback = "Wi-Fi 密码错误，请核对后重试"
                                sending = false
                                return@launch
                            }
                        }
                        feedback = "已写入凭据，可在 ESP32 屏幕查看实时连接进度"
                        sending = false
                    }
                },
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
            ) {
                Text(if (sending) "配网中..." else "蓝牙写入并连接")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭", color = TouchLinkColors.InkSecondary)
            }
        },
    )
}
