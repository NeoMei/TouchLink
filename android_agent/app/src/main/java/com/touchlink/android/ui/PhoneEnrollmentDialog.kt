package com.touchlink.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.touchlink.android.ble.EspWifiStatus

internal enum class SetupStage(val title: String, val detail: String, val action: String) {
    PAIR("蓝牙已断开", "保留已完成的登记，重新连接原设备。", "重新连接"),
    REGISTERING("正在登记这台手机", "通过手机网络连接 TouchLink，暂未开启远程操作。", "正在登记"),
    RETRY("还没收到登记回执", "已保留蓝牙配对和 Wi-Fi 设置。请确认手机已联网。", "重新登记"),
    CLAIM("手机已登记", "登录后将这台手机关联到你的账号，允许 TouchLink 远程操作。微信收发需另行授权。", "登录并允许远程接入"),
    CONNECT("手机已登记", "允许 TouchLink 通过当前设备账号远程操作这台手机。可随时停止托管。", "允许远程接入"),
    CONNECTING("连接服务中", "正在等待服务端确认，暂未开启微信接待。", "正在连接"),
    ONLINE("手机已上线", "可在 SuperBots 的「连接客服微信」中继续核对账号和授权范围。", "打开 SuperBots"),
}

internal fun setupStage(connected: Boolean, registered: Boolean, registering: Boolean,
                        hasDevice: Boolean, online: Boolean, connecting: Boolean = false) = when {
    !connected -> SetupStage.PAIR
    !registered && registering -> SetupStage.REGISTERING
    !registered -> SetupStage.RETRY
    !hasDevice -> SetupStage.CLAIM
    online -> SetupStage.ONLINE
    connecting -> SetupStage.CONNECTING
    else -> SetupStage.CONNECT
}

@Composable
internal fun PhoneEnrollmentDialog(
    stage: SetupStage,
    wifi: EspWifiStatus,
    suffix: String,
    dismiss: () -> Unit,
    next: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = dismiss,
        containerColor = TouchLinkColors.CardBg,
        title = { Text(stage.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (stage != SetupStage.PAIR) {
                    Text(if (wifi.confirmedNetwork(null)) "蓝牙已配对 · Wi-Fi 已连接「"+wifi.ssid+"」"
                         else "蓝牙已配对 · ESP32 待配网")
                }
                if (stage in setOf(SetupStage.CLAIM, SetupStage.CONNECT, SetupStage.ONLINE)) {
                    Text("手机编号尾号 " + suffix)
                }
                Text(stage.detail)
            }
        },
        confirmButton = {
            Button(onClick = next, enabled = stage != SetupStage.REGISTERING && stage != SetupStage.CONNECTING) {
                Text(stage.action)
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("关闭") } },
    )
}
