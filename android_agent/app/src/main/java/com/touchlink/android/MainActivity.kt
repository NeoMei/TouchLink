package com.touchlink.android

import android.Manifest
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.agent.AgentForegroundService
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.data.SettingsStore
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.model.BleConnState
import com.touchlink.android.model.LlmProvider
import com.touchlink.android.model.RunMode
import com.touchlink.android.model.WsConnState

class MainActivity : ComponentActivity() {
    private lateinit var settingsStore: SettingsStore
    private var pendingGoal: String = ""
    private var captureForRemoteAttach: Boolean = false

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val denied = results.filterValues { !it }.keys
        if (denied.isEmpty()) {
            AgentRuntime.ble(this).connectOrScan()
        } else {
            AgentRuntime.log("SYS", "缺少权限: ${denied.joinToString()}")
        }
    }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val data = res.data
        if (res.resultCode == RESULT_OK && data != null) {
            val svc = Intent(this, AgentForegroundService::class.java).apply {
                action = if (captureForRemoteAttach) {
                    AgentForegroundService.ACTION_ATTACH_PROJECTION
                } else {
                    AgentForegroundService.ACTION_INIT_SESSION
                }
                putExtra(AgentForegroundService.EXTRA_GOAL, pendingGoal)
                putExtra(AgentForegroundService.EXTRA_RESULT_CODE, res.resultCode)
                putExtra(AgentForegroundService.EXTRA_PROJECTION_DATA, data)
            }
            ContextCompat.startForegroundService(this, svc)
        } else {
            AgentRuntime.log("CAP", "用户取消了屏幕录制授权")
        }
        captureForRemoteAttach = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsStore = SettingsStore(this)
        if (AgentRuntime.ble(this).state.value == BleConnState.DISCONNECTED) {
            requestBlePermissionsAndConnect()
        }
        if (intent?.getBooleanExtra("auto_start_remote", false) == true && !AgentRuntime.remoteActive.value) {
            val svc = Intent(this, AgentForegroundService::class.java).apply {
                action = AgentForegroundService.ACTION_START_REMOTE
            }
            ContextCompat.startForegroundService(this, svc)
        }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                MainScreen(
                    settingsStore = settingsStore,
                    onRequestConnect = { requestBlePermissionsAndConnect() },
                    onRequestOverlay = { openOverlaySettings() },
                    onOpenA11ySettings = { openAccessibilitySettings() },
                    onToggleRemote = { enable ->
                        val act = if (enable) {
                            AgentForegroundService.ACTION_START_REMOTE
                        } else {
                            AgentForegroundService.ACTION_STOP_REMOTE
                        }
                        val svc = Intent(this, AgentForegroundService::class.java).apply { action = act }
                        if (enable) ContextCompat.startForegroundService(this, svc) else startService(svc)
                    },
                    onAttachProjection = {
                        captureForRemoteAttach = true
                        pendingGoal = ""
                        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                        captureLauncher.launch(mgr.createScreenCaptureIntent())
                    },
                    onSelfTest = {
                        val svc = Intent(this, AgentForegroundService::class.java).apply {
                            action = AgentForegroundService.ACTION_SELF_TEST
                        }
                        ContextCompat.startForegroundService(this, svc)
                    },
                    onRunOrAuthorize = { goal -> runOrAuthorizeSession(goal) },
                    onStopTask = { sendServiceAction(AgentForegroundService.ACTION_STOP_TASK) },
                    onCloseSession = { sendServiceAction(AgentForegroundService.ACTION_CLOSE_SESSION) },
                )
            }
        }
    }

    private fun requestBlePermissionsAndConnect() {
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
        permLauncher.launch(perms)
    }

    private fun openOverlaySettings() {
        startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        )
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun runOrAuthorizeSession(goal: String) {
        if (goal.isBlank()) {
            AgentRuntime.log("AGT", "请先输入任务目标")
            return
        }
        if (settingsStore.load().apiKey.isBlank()) {
            AgentRuntime.log("LLM", "请先点击右上角「配置」填入云端模型 API Key")
            return
        }
        settingsStore.saveLastGoal(goal)

        val a11yReady = AgentAccessibilityService.connected.value
        // Zero-prompt fast path: Android 11+ AccessibilityService supports on-demand SoM screenshot + L1/L2 execution without MediaProjection or ESP32!
        if (a11yReady && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val svc = Intent(this, AgentForegroundService::class.java).apply {
                action = AgentForegroundService.ACTION_START_LOCAL_HYBRID
                putExtra(AgentForegroundService.EXTRA_GOAL, goal)
            }
            ContextCompat.startForegroundService(this, svc)
            return
        }

        if (AgentRuntime.sessionActive.value) {
            startService(
                Intent(this, AgentForegroundService::class.java).apply {
                    action = AgentForegroundService.ACTION_RUN_TASK
                    putExtra(AgentForegroundService.EXTRA_GOAL, goal)
                }
            )
            return
        }

        captureForRemoteAttach = false
        pendingGoal = goal
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        captureLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun sendServiceAction(action: String) {
        startService(Intent(this, AgentForegroundService::class.java).apply { this.action = action })
        if (action == AgentForegroundService.ACTION_STOP_TASK) {
            AgentRuntime.ble(this).sendCommand("stop")
        }
    }
}

private val QUICK_TASKS = listOf(
    "查电池" to "回到桌面，打开设置并查看电池信息",
    "开微信" to "回到桌面并打开微信",
    "开抖音" to "回到桌面并打开抖音并点击消息",
    "回桌面" to "直接回到手机桌面即可",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(
    settingsStore: SettingsStore,
    onRequestConnect: () -> Unit,
    onRequestOverlay: () -> Unit,
    onOpenA11ySettings: () -> Unit,
    onToggleRemote: (Boolean) -> Unit,
    onAttachProjection: () -> Unit,
    onSelfTest: () -> Unit,
    onRunOrAuthorize: (String) -> Unit,
    onStopTask: () -> Unit,
    onCloseSession: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val ble = remember { AgentRuntime.ble(context) }
    val bleState by ble.state.collectAsState()
    val espBat by ble.espBattery.collectAsState()
    val a11yConnected by AgentAccessibilityService.connected.collectAsState()
    val wsState by AgentRuntime.wsState.collectAsState()
    val remoteActive by AgentRuntime.remoteActive.collectAsState()
    val sessionActive by AgentRuntime.sessionActive.collectAsState()
    val isRunning by AgentRuntime.isRunning.collectAsState()
    val statusText by AgentRuntime.statusText.collectAsState()
    val currentPlan by AgentRuntime.currentPlan.collectAsState()
    val lastThought by AgentRuntime.lastThought.collectAsState()
    val logs by AgentRuntime.logs.collectAsState()

    var currentSettings by remember { mutableStateOf(settingsStore.load()) }
    var goalText by remember { mutableStateOf(currentSettings.lastGoal) }
    var showSettings by remember { mutableStateOf(false) }
    val canOverlay = Settings.canDrawOverlays(context)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("TouchLink · 灵指", fontWeight = FontWeight.Bold) },
                actions = {
                    if (!canOverlay) {
                        TextButton(onClick = onRequestOverlay) { Text("悬浮球") }
                    }
                    TextButton(onClick = { showSettings = true }) { Text("配置") }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Mode Switcher
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RunMode.entries.forEach { mode ->
                    FilterChip(
                        selected = currentSettings.runMode == mode,
                        onClick = {
                            currentSettings = currentSettings.copy(runMode = mode)
                            settingsStore.saveRunMode(mode)
                        },
                        label = { Text(mode.label, fontSize = 13.sp) }
                    )
                }
            }

            // 1. Hardware & Permission Layer Status Card (A11y + ESP32)
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF162033))
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("L2 无障碍执行层", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text(
                                text = if (a11yConnected) "已启用 • 支持精简 UI 树与高效节点操控" else "未启用 • 纯净硬件模式（仅 ESP32）",
                                fontSize = 12.sp,
                                color = if (a11yConnected) Color(0xFF34D399) else Color(0xFFFBBF24)
                            )
                        }
                        OutlinedButton(onClick = onOpenA11ySettings) {
                            Text(if (a11yConnected) "设置" else "去开启", fontSize = 12.sp)
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("L3 ESP32 硬件兜底 • 电量 $espBat", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text(
                                text = bleState.label,
                                fontSize = 12.sp,
                                color = if (bleState == BleConnState.READY) Color(0xFF34D399) else Color(0xFF94A3B8)
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (bleState == BleConnState.READY) {
                                OutlinedButton(onClick = { ble.sendCommand("ping") }) {
                                    Text("Ping", fontSize = 12.sp)
                                }
                            }
                            Button(onClick = {
                                if (bleState == BleConnState.READY) ble.disconnect() else onRequestConnect()
                            }) {
                                Text(if (bleState == BleConnState.READY) "断开" else "连接", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }

            // 2. Mode-Specific Control Card
            if (currentSettings.runMode == RunMode.REMOTE_SERVER) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF162033))
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("多租户 Server 反向长连接", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                                Text(
                                    text = "${wsState.label} • ID: ${currentSettings.deviceId}",
                                    fontSize = 12.sp,
                                    color = when (wsState) {
                                        WsConnState.REGISTERED -> Color(0xFF34D399)
                                        WsConnState.CONNECTING, WsConnState.CONNECTED -> Color(0xFFFBBF24)
                                        WsConnState.DISCONNECTED -> Color(0xFF94A3B8)
                                    }
                                )
                                Text(
                                    text = currentSettings.serverWsUrl,
                                    fontSize = 11.sp,
                                    color = Color(0xFF64748B)
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { onToggleRemote(!remoteActive) },
                                modifier = Modifier.weight(1f),
                                colors = if (remoteActive) {
                                    ButtonDefaults.buttonColors(containerColor = Color(0xFF334155))
                                } else {
                                    ButtonDefaults.buttonColors()
                                }
                            ) {
                                Text(if (remoteActive) "停止远程托管" else "接入 Server 托管")
                            }
                            Button(
                                onClick = onStopTask,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))
                            ) {
                                Text("急停")
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = onSelfTest,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("本机混合自检", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = onAttachProjection,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(if (sessionActive) "录屏兜底已挂载" else "挂载录屏(纯净机)", fontSize = 12.sp)
                            }
                        }

                        Text(
                            text = statusText,
                            fontSize = 12.sp,
                            color = Color(0xFF38BDF8)
                        )
                    }
                }
            } else {
                // Upgraded Local Standalone Hybrid Agent Card (Cloud API + L1/L2/L3 + SoM)
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF162033))
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("本机混合自主 Agent (${currentSettings.model})", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                                Text(
                                    text = when {
                                        a11yConnected && bleState == BleConnState.READY -> "L1 Intent + L2 无障碍 SoM + L3 ESP32 全通道就绪"
                                        a11yConnected -> "L1 Intent + L2 无障碍 SoM 就绪（免录屏弹窗 / 无需硬件）"
                                        bleState == BleConnState.READY -> "纯净硬件模式（录屏 + L3 ESP32）"
                                        else -> "请先开启 L2 无障碍服务或连接 ESP32 硬件"
                                    },
                                    fontSize = 11.sp,
                                    color = if (a11yConnected || bleState == BleConnState.READY) Color(0xFF34D399) else Color(0xFFFBBF24)
                                )
                            }
                            if (sessionActive) {
                                TextButton(onClick = onCloseSession) {
                                    Text("退出待命", color = Color(0xFF94A3B8), fontSize = 12.sp)
                                }
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            QUICK_TASKS.forEach { (label, prompt) ->
                                AssistChip(
                                    onClick = {
                                        goalText = prompt
                                        settingsStore.saveLastGoal(prompt)
                                    },
                                    label = { Text(label, fontSize = 12.sp) }
                                )
                            }
                        }
                        OutlinedTextField(
                            value = goalText,
                            onValueChange = { goalText = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("输入任意跨 App 任务目标") },
                            maxLines = 2
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val canLaunch = !isRunning && (a11yConnected || bleState == BleConnState.READY)
                            val btnLabel = when {
                                isRunning -> "执行中..."
                                a11yConnected && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> "直接自主执行"
                                sessionActive -> "直接执行"
                                else -> "授权截屏并启动"
                            }
                            Button(
                                onClick = { onRunOrAuthorize(goalText) },
                                enabled = canLaunch,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(btnLabel)
                            }
                            Button(
                                onClick = onStopTask,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))
                            ) {
                                Text("急停")
                            }
                        }
                        if (currentPlan.isNotEmpty() || lastThought.isNotBlank()) {
                            Text(
                                text = buildString {
                                    if (currentPlan.isNotEmpty()) append("计划: ${currentPlan.take(3).joinToString(" → ")}\n")
                                    if (lastThought.isNotBlank()) append("思考: $lastThought")
                                }.trim(),
                                fontSize = 11.sp,
                                color = Color(0xFF38BDF8)
                            )
                        }
                    }
                }
            }

            // 3. Live Log
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("实时运行日志", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                TextButton(onClick = { AgentRuntime.clearLogs() }) { Text("清空") }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(Color(0xFF0B1120), RoundedCornerShape(10.dp))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(logs.asReversed()) { line ->
                    Text(
                        text = "[${line.time}] ${line.tag}: ${line.message}",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = when (line.tag) {
                            "WS", "RPC" -> Color(0xFFA78BFA)
                            "L1", "L2", "A11Y" -> Color(0xFF34D399)
                            "L3", "RTR" -> Color(0xFFFBBF24)
                            "MEM", "RFL", "ACT" -> Color(0xFF38BDF8)
                            "TX" -> Color(0xFF38BDF8)
                            else -> Color(0xFFCBD5E1)
                        }
                    )
                }
            }
        }
    }

    if (showSettings) {
        SettingsDialog(
            initial = currentSettings,
            onDismiss = { showSettings = false },
            onSave = { updated ->
                settingsStore.save(updated)
                currentSettings = updated
                showSettings = false
                AgentRuntime.log("SYS", "已保存配置: Server=${updated.serverWsUrl} / Device=${updated.deviceId}")
            }
        )
    }
}

@Composable
private fun SettingsDialog(
    initial: AgentSettings,
    onDismiss: () -> Unit,
    onSave: (AgentSettings) -> Unit,
) {
    var serverWsUrl by remember { mutableStateOf(initial.serverWsUrl) }
    var deviceId by remember { mutableStateOf(initial.deviceId) }
    var deviceToken by remember { mutableStateOf(initial.deviceToken) }
    var poolName by remember { mutableStateOf(initial.poolName) }

    var provider by remember { mutableStateOf(initial.provider) }
    var baseUrl by remember { mutableStateOf(initial.baseUrl) }
    var apiKey by remember { mutableStateOf(initial.apiKey) }
    var model by remember { mutableStateOf(initial.model) }
    var maxSteps by remember { mutableStateOf(initial.maxSteps.toString()) }
    var humanizeMode by remember { mutableStateOf(initial.humanizeMode) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Server 与模型配置") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("多租户 Server 托管配置", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = Color(0xFF38BDF8))
                OutlinedTextField(
                    value = serverWsUrl,
                    onValueChange = { serverWsUrl = it },
                    label = { Text("Server WS 地址 (ws://host:8000/ws/v1/device)") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = deviceId,
                    onValueChange = { deviceId = it },
                    label = { Text("Device ID") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = deviceToken,
                    onValueChange = { deviceToken = it },
                    label = { Text("Device Bearer Token") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = poolName,
                    onValueChange = { poolName = it },
                    label = { Text("设备池名 (standard / clean_hw)") },
                    singleLine = true
                )

                Text("本地调试视觉模型（可选）", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = Color(0xFFFBBF24))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    LlmProvider.entries.forEach { p ->
                        FilterChip(
                            selected = provider == p,
                            onClick = {
                                provider = p
                                if (p == LlmProvider.GEMINI && !baseUrl.contains("googleapis")) {
                                    baseUrl = "https://generativelanguage.googleapis.com"
                                    model = "gemini-4-hydrogen"
                                } else if (p == LlmProvider.OPENAI_COMPAT && baseUrl.contains("googleapis")) {
                                    baseUrl = "https://open.bigmodel.cn/api/coding/paas/v4"
                                    model = "glm-5.3-flash"
                                }
                            },
                            label = { Text(if (p == LlmProvider.GEMINI) "Gemini" else "OpenAI 兼容", fontSize = 12.sp) }
                        )
                    }
                }
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("Base URL") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("模型名") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("API Key") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = maxSteps,
                    onValueChange = { maxSteps = it.filter { ch -> ch.isDigit() } },
                    label = { Text("本地最大步数") },
                    singleLine = true
                )
                Text("防风控拟人化等级", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = Color(0xFF34D399))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("natural" to "自然拟人", "stealth" to "深度防风控", "off" to "极速").forEach { (key, label) ->
                        FilterChip(
                            selected = humanizeMode == key,
                            onClick = { humanizeMode = key },
                            label = { Text(label, fontSize = 12.sp) }
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                onSave(
                    initial.copy(
                        serverWsUrl = serverWsUrl,
                        deviceId = deviceId,
                        deviceToken = deviceToken,
                        poolName = poolName,
                        provider = provider,
                        baseUrl = baseUrl,
                        apiKey = apiKey,
                        model = model,
                        maxSteps = maxSteps.toIntOrNull()?.coerceIn(1, 50) ?: 20,
                        humanizeMode = humanizeMode,
                    )
                )
            }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
