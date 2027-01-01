package com.touchlink.android

import android.Manifest
import android.content.pm.PackageManager
import android.bluetooth.BluetoothAdapter
import android.widget.Toast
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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.AddCircle
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.touchlink.android.a11y.ActionRecorder
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.agent.AgentForegroundService
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.data.SettingsStore
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.model.BleConnState
import com.touchlink.android.model.BlueprintItem
import com.touchlink.android.model.BountyItem
import com.touchlink.android.model.ExecutionItem
import com.touchlink.android.model.LlmProvider
import com.touchlink.android.model.RunMode
import com.touchlink.android.model.WalletSummary
import com.touchlink.android.model.WsConnState
import com.touchlink.android.model.sanitizePlatformErrorMessage
import com.touchlink.android.net.PlatformApiClient
import com.touchlink.android.net.PlatformAuthConfig
import com.touchlink.android.net.PlatformAuthExpiredException
import com.touchlink.android.ui.EspWifiProvisionDialog
import com.touchlink.android.ui.MyTasksAndPublishTab
import com.touchlink.android.ui.SetupStage
import com.touchlink.android.ui.QrProvisionPayload
import com.touchlink.android.ui.RecordStudioTab
import com.touchlink.android.ui.TaskMarketTab
import com.touchlink.android.ui.TouchLinkColors
import com.touchlink.android.ui.TouchLinkLightColorScheme
import com.touchlink.android.ui.TouchLinkStoreDialog
import com.touchlink.android.ui.UniHubLoginDialog
import com.touchlink.android.ui.WalletAndAccountCard
import com.touchlink.android.ui.fmtYuan
import com.touchlink.android.ui.parseProvisionQr
import com.touchlink.android.wechat.LiveReceptionStatus
import com.touchlink.android.wechat.OneShotOcrConsentActivity
import com.touchlink.android.wechat.UnreadReconcileDiagKind
import com.touchlink.android.wechat.WeChatContactVerifyTargetHelper
import com.touchlink.android.wechat.WeChatIsolationController
import com.touchlink.android.wechat.WeChatNotificationListenerService
import com.touchlink.android.wechat.WeChatPrivacySanitizer
import com.touchlink.android.wechat.WeChatUiGuidance
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

data class EspProvisionUiRequest(
    val open: Boolean = false,
    val ssid: String = "",
    val password: String = "",
    val autoScan: Boolean = false,
    val target: String = "",
    val paired: Boolean = false,
    val finishSetup: Boolean = false,
    val nonce: Int = 0,
)

private inline fun MutableStateFlow<EspProvisionUiRequest>.updateSetup(
    mac: String,
    update: (EspProvisionUiRequest) -> EspProvisionUiRequest,
) {
    val cur = value
    if (cur.open && cur.target == mac) value = update(cur)
}

class MainActivity : ComponentActivity() {
    companion object {
        const val OFFICIAL_HARDWARE_BUY_URL = "https://touchlink.quukk.com/hardware"
    }

    private lateinit var settingsStore: SettingsStore
    private var firstStart = false

    override fun onStart() {
        super.onStart()
        appUsage.show(settingsStore.load(), firstStart, android.os.SystemClock.elapsedRealtime(), System.currentTimeMillis())
        firstStart = false
    }

    override fun onResume() {
        super.onResume()
        WeChatIsolationController.onLocalAppActivityForeground(
            activityClass = this::class.java.name,
        )
    }

    override fun onStop() {
        appUsage.hide(android.os.SystemClock.elapsedRealtime(), System.currentTimeMillis())
        super.onStop()
    }
    private var pendingGoal: String = ""
    private var captureForRemoteAttach: Boolean = false
    private val provisionReq = MutableStateFlow(EspProvisionUiRequest())

    private val qrLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents?.trim().orEmpty()
        if (raw.isEmpty()) return@registerForActivityResult
        handleScannedQrText(raw)
    }

    private fun openBuyHardwarePage() {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(OFFICIAL_HARDWARE_BUY_URL)))
        }.onFailure {
            AgentRuntime.log("SYS", "无法打开硬件购买页: ${it.message}")
        }
    }

    private fun launchQrScanner() {
        val opts = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("扫描硬件背面二维码（自动配对蓝牙并配 Wi-Fi）或扫 Wi-Fi 码")
            setBeepEnabled(false)
            setOrientationLocked(false)
        }
        qrLauncher.launch(opts)
    }

    private fun handleScannedQrText(raw: String) {
        when (val parsed = parseProvisionQr(raw)) {
            is QrProvisionPayload.WifiCredentials -> {
                val cur = provisionReq.value
                provisionReq.value = cur.copy(
                    open = true,
                    ssid = parsed.ssid,
                    password = parsed.password,
                    autoScan = false,
                    nonce = cur.nonce + 1,
                )
            }
            is QrProvisionPayload.EspPairTarget -> {
                beginSetup(parsed.mac)
            }
            null -> Toast.makeText(this, "请扫描灵指设备码或 Wi-Fi 分享码", Toast.LENGTH_LONG).show()
        }
    }

    private fun beginSetup(mac: String) {
        val ble = AgentRuntime.ble(this)
        if ((AgentRuntime.remoteActive.value || AgentRuntime.isRunning.value) && !ble.matchesAddress(mac)) {
            Toast.makeText(this, "请先暂停远程托管和当前任务，再更换硬件", Toast.LENGTH_LONG).show()
            return
        }
        provisionReq.value = EspProvisionUiRequest(open = true, target = mac, autoScan = true, nonce = provisionReq.value.nonce + 1)
        requestBlePermissionsAndConnect()
    }

    private fun handleDeepLinkIntent(inIntent: Intent?) {
        val data = inIntent?.data ?: return
        val mac = com.touchlink.android.ui.parseSetupAddress(data.toString())
        if (mac == null) {
            Toast.makeText(this, "请在 App 内扫描硬件上的设备码", Toast.LENGTH_LONG).show()
            return
        }
        beginSetup(mac)
    }

    private val postNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val enableBluetooth = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) connectRequestedHardware()
        else Toast.makeText(this, "打开蓝牙后可继续连接", Toast.LENGTH_LONG).show()
    }

    private fun connectRequestedHardware() {
        val ble = AgentRuntime.ble(this)
        val mac = provisionReq.value.target
        runCatching {
            if (!ble.bluetoothEnabled()) {
                enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } else if (mac.isNotBlank()) {
                ble.connectAddress(mac)
            } else {
                ble.connectOrScan()
            }
        }.onFailure { Toast.makeText(this, "请确认蓝牙权限与设备状态后重试", Toast.LENGTH_LONG).show() }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasBlePermissions()) connectRequestedHardware()
        else Toast.makeText(this, "请允许蓝牙权限后点「连接 ESP32」重试", Toast.LENGTH_LONG).show()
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

    private fun handleLaunchExtras(inIntent: Intent?) {
        if (inIntent == null || inIntent.data != null) return
        if (inIntent.getBooleanExtra("auto_start_remote", false) && !AgentRuntime.remoteActive.value) {
            val svc = Intent(this, AgentForegroundService::class.java).apply {
                action = AgentForegroundService.ACTION_START_REMOTE
            }
            ContextCompat.startForegroundService(this, svc)
        }
        if (com.touchlink.android.BuildConfig.DEBUG) {
            val verifyRole = inIntent.getStringExtra("auto_start_verify_role").orEmpty().trim()
            if (verifyRole.isNotEmpty()) {
                val spec = com.touchlink.android.wechat.WeChatContactVerifyTargetHelper.buildLaunchSpec(
                    roleWire = verifyRole,
                    customerWechatId = inIntent.getStringExtra("auto_start_verify_wechat_id").orEmpty(),
                    pairingCode = inIntent.getStringExtra("auto_start_verify_pairing_code").orEmpty(),
                )
                val svc = Intent(this, AgentForegroundService::class.java).apply {
                    action = AgentForegroundService.ACTION_START_CONTACT_VERIFY
                    putExtra(AgentForegroundService.EXTRA_VERIFY_ROLE, spec.role.wire)
                    putExtra(AgentForegroundService.EXTRA_VERIFY_TARGET, spec.targetDisplayName)
                    putExtra(AgentForegroundService.EXTRA_VERIFY_EXPECTED_STABLE_ID, spec.expectedStableContactId)
                    putExtra(AgentForegroundService.EXTRA_VERIFY_PAIRING_CODE, spec.pairingCode)
                }
                ContextCompat.startForegroundService(this, svc)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsStore = SettingsStore(this)
        WeChatIsolationController.syncSettings(settingsStore.load())
        firstStart = savedInstanceState == null
        val previousMac = savedInstanceState?.getString("setup_mac").orEmpty()
        if (previousMac.isNotBlank()) {
            provisionReq.value = EspProvisionUiRequest(open = true, target = previousMac, autoScan = true)
        } else if (firstStart && intent?.data != null) {
            handleDeepLinkIntent(intent)
        } else if (intent?.data == null && hasBlePermissions() &&
            AgentRuntime.ble(this).state.value == BleConnState.DISCONNECTED &&
            settingsStore.load().deviceToken.isNotBlank()
        ) {
            runCatching { AgentRuntime.ble(this).connectOrScan() }
        }
        handleLaunchExtras(intent)

        @Suppress("DEPRECATION")
        window.statusBarColor = android.graphics.Color.WHITE
        @Suppress("DEPRECATION")
        window.navigationBarColor = android.graphics.Color.WHITE
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        setContent {
            MaterialTheme(colorScheme = TouchLinkLightColorScheme) {
                MainScreen(
                    settingsStore = settingsStore,
                    provisionReqFlow = provisionReq,
                    onOpenProvision = {
                        val cur = provisionReq.value
                        provisionReq.value = cur.copy(open = true, nonce = cur.nonce + 1)
                    },
                    onDismissProvision = {
                        provisionReq.value = EspProvisionUiRequest()
                    },
                    onRequestScanQr = { launchQrScanner() },
                    onResumeSetup = ::beginSetup,
                    onOpenBuyHardware = { openBuyHardwarePage() },
                    onRequestConnect = { requestBlePermissionsAndConnect() },
                    onRequestOverlay = { openOverlaySettings() },
                    onOpenA11ySettings = { openAccessibilitySettings() },
                    onToggleRemote = { enable ->
                        if (enable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        ) postNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLinkIntent(intent)
        handleLaunchExtras(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("setup_mac", provisionReq.value.target)
    }

    private fun blePermissions() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasBlePermissions() = blePermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun requestBlePermissionsAndConnect() {
        if (hasBlePermissions()) connectRequestedHardware() else permLauncher.launch(blePermissions())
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
    provisionReqFlow: MutableStateFlow<EspProvisionUiRequest>,
    onOpenProvision: () -> Unit,
    onDismissProvision: () -> Unit,
    onRequestScanQr: () -> Unit,
    onResumeSetup: (String) -> Unit,
    onOpenBuyHardware: () -> Unit,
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
    val espWifi by ble.espWifiStatus.collectAsState()
    val provReq by provisionReqFlow.collectAsState()
    val a11yConnected by AgentAccessibilityService.connected.collectAsState()
    val notifListenerConnected by WeChatNotificationListenerService.connected.collectAsState()
    val wsState by AgentRuntime.wsState.collectAsState()
    val remoteActive by AgentRuntime.remoteActive.collectAsState()
    val sessionActive by AgentRuntime.sessionActive.collectAsState()
    val isRunning by AgentRuntime.isRunning.collectAsState()
    val statusText by AgentRuntime.statusText.collectAsState()
    val currentPlan by AgentRuntime.currentPlan.collectAsState()
    val lastThought by AgentRuntime.lastThought.collectAsState()
    val logs by AgentRuntime.logs.collectAsState()
    val wechatPrimaryVerified by AgentRuntime.wechatPrimaryVerified.collectAsState()
    val wechatVerifiedId by AgentRuntime.wechatVerifiedId.collectAsState()
    val wechatBackfillStatus by AgentRuntime.wechatBackfillStatus.collectAsState()
    val wechatContactVerified by AgentRuntime.wechatContactVerified.collectAsState()
    val wechatContactStableId by AgentRuntime.wechatContactStableId.collectAsState()
    val wechatContactDisplayName by AgentRuntime.wechatContactDisplayName.collectAsState()
    val wechatContactVerifyStatus by AgentRuntime.wechatContactVerifyStatus.collectAsState()
    val lastVerificationReceipt by AgentRuntime.lastVerificationReceipt.collectAsState()
    val wechatContactServerConfirmed by AgentRuntime.wechatContactServerConfirmed.collectAsState()
    val wechatLiveStatus by AgentRuntime.wechatLiveStatus.collectAsState()
    val wechatLiveStatusText by AgentRuntime.wechatLiveStatusText.collectAsState()
    val wechatLiveDeliveredCount by AgentRuntime.wechatLiveDeliveredCount.collectAsState()
    val wechatLivePendingCount by AgentRuntime.wechatLivePendingCount.collectAsState()
    val wechatLiveInterruptedUnconfirmedCount by AgentRuntime.wechatLiveInterruptedUnconfirmedCount.collectAsState()
    val wechatManagedProfile by AgentRuntime.wechatManagedProfile.collectAsState()
    val personalJwtExpired by AgentRuntime.personalJwtExpired.collectAsState()
    val rawUnreadReconcileDiag by AgentRuntime.unreadReconcileDiag.collectAsState()
    val unreadListEvidenceUi by AgentRuntime.unreadListEvidenceUi.collectAsState()
    var unreadExpiryNonce by remember(rawUnreadReconcileDiag) { mutableStateOf(0) }
    LaunchedEffect(
        rawUnreadReconcileDiag.roundId,
        rawUnreadReconcileDiag.kind,
        rawUnreadReconcileDiag.recordedAtMs,
        rawUnreadReconcileDiag.expiresAtMs,
    ) {
        if (rawUnreadReconcileDiag.kind != UnreadReconcileDiagKind.NONE && rawUnreadReconcileDiag.expiresAtMs > 0L) {
            val nowMs = System.currentTimeMillis()
            if (nowMs >= rawUnreadReconcileDiag.expiresAtMs || nowMs < rawUnreadReconcileDiag.recordedAtMs) {
                AgentRuntime.pruneExpiredUnreadReconcileDiagIfMatching(rawUnreadReconcileDiag, nowMs)
                unreadExpiryNonce++
            } else {
                val waitMs = (rawUnreadReconcileDiag.expiresAtMs - nowMs).coerceAtLeast(0L) + 50L
                delay(waitMs)
                AgentRuntime.pruneExpiredUnreadReconcileDiagIfMatching(
                    rawUnreadReconcileDiag,
                    System.currentTimeMillis(),
                )
                unreadExpiryNonce++
            }
        }
    }
    val effectiveUnreadDiag = remember(a11yConnected, rawUnreadReconcileDiag, unreadExpiryNonce) {
        AgentRuntime.evaluateUnreadReconcileDiagForUi(
            a11yConnected = a11yConnected,
            diag = rawUnreadReconcileDiag,
            nowMs = System.currentTimeMillis(),
        )
    }
    val unreadReconcileUi = remember(a11yConnected, effectiveUnreadDiag) {
        WeChatUiGuidance.unreadReconcileDiagnosticSummary(
            a11yConnected = a11yConnected,
            diag = effectiveUnreadDiag,
        )
    }

    var currentSettings by remember { mutableStateOf(settingsStore.load()) }
    fun syncUsage() {
        val visible = (context as? MainActivity)?.lifecycle?.currentState
            ?.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) == true
        appUsage.show(currentSettings, false, android.os.SystemClock.elapsedRealtime(), System.currentTimeMillis(), visible)
    }

    fun savePairedDevice(updated: AgentSettings) {
        if (updated.deviceToken != currentSettings.deviceToken) appUsage.reset()
        settingsStore.save(updated)
        currentSettings = settingsStore.load()
        WeChatIsolationController.syncSettings(currentSettings)
        syncUsage()
    }

    var goalText by remember { mutableStateOf(currentSettings.lastGoal) }
    var showSettings by remember { mutableStateOf(false) }
    val canOverlay = Settings.canDrawOverlays(context)

    // 4-Tab Platform state
    var selectedTab by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(0) } // 0:广场 1:录制 2:发单/我的 3:设备/钱包
    val scope = rememberCoroutineScope()
    val apiClient = remember { PlatformApiClient(installationKey = settingsStore::installationKey) { settingsStore.load() } }

    var authConfig by remember { mutableStateOf<PlatformAuthConfig?>(null) }
    var showLoginDialog by remember { mutableStateOf(false) }
    var storeDialogCategory by remember { mutableStateOf<String?>(null) }
    var loginBusy by remember { mutableStateOf(false) }
    var loginErr by remember { mutableStateOf("") }

    var bountyScope by remember { mutableStateOf("all") }
    var bounties by remember { mutableStateOf<List<BountyItem>>(emptyList()) }
    var blueprints by remember { mutableStateOf<List<BlueprintItem>>(emptyList()) }
    var executions by remember { mutableStateOf<List<ExecutionItem>>(emptyList()) }
    var wallet by remember { mutableStateOf(WalletSummary()) }
    var loadingPlatform by remember { mutableStateOf(false) }
    var uploadingRec by remember { mutableStateOf(false) }
    var bannerMsg by remember { mutableStateOf("") }
    var csWechatName by remember { mutableStateOf(currentSettings.wechatCsBoundName) }
    var csWechatId by remember { mutableStateOf(currentSettings.wechatCsBoundId) }
    var csCloneSlot by remember { mutableStateOf(currentSettings.wechatCsCloneSlot) }
    var csDualSameDevice by remember { mutableStateOf(currentSettings.wechatDualModeSameDevice) }
    var backfillTargetCustomer by remember { mutableStateOf(currentSettings.wechatBackfillTargetCustomer) }
    var verifyContactRole by remember { mutableStateOf("customer") }
    var verifyCustomerWechatId by remember { mutableStateOf("") }
    var verifyPairingCode by remember { mutableStateOf("") }
    var csBindingBusy by remember { mutableStateOf(false) }

    fun launchContactVerificationOverlay() {
        val launchSpec = WeChatContactVerifyTargetHelper.buildLaunchSpec(
            roleWire = verifyContactRole,
            customerWechatId = verifyCustomerWechatId,
            pairingCode = verifyPairingCode,
        )
        val svc = Intent(context, AgentForegroundService::class.java).apply {
            action = AgentForegroundService.ACTION_START_CONTACT_VERIFY
            putExtra(AgentForegroundService.EXTRA_VERIFY_ROLE, launchSpec.role.wire)
            putExtra(AgentForegroundService.EXTRA_VERIFY_TARGET, launchSpec.targetDisplayName)
            putExtra(AgentForegroundService.EXTRA_VERIFY_EXPECTED_STABLE_ID, launchSpec.expectedStableContactId)
            putExtra(AgentForegroundService.EXTRA_VERIFY_PAIRING_CODE, launchSpec.pairingCode)
        }
        ContextCompat.startForegroundService(context, svc)
    }

    fun persistWeChatConfig(
        name: String = csWechatName,
        id: String = csWechatId,
        slot: String = csCloneSlot,
        dualSameDevice: Boolean = csDualSameDevice,
        targetCustomer: String = backfillTargetCustomer,
        subscriptionId: String? = null,
        bindingVersion: Int? = null,
    ) {
        val effectiveSlot = if (dualSameDevice) "primary" else slot
        csCloneSlot = effectiveSlot
        val prev = settingsStore.load()
        val updated = prev.copy(
            wechatDualModeSameDevice = dualSameDevice,
            wechatCsCloneSlot = effectiveSlot,
            wechatCsBoundName = name.trim(),
            wechatCsBoundId = id.trim(),
            wechatBackfillTargetCustomer = targetCustomer.trim(),
            wechatCsSubscriptionId = subscriptionId?.trim() ?: prev.wechatCsSubscriptionId,
            wechatCsBindingVersion = bindingVersion?.coerceAtLeast(0) ?: prev.wechatCsBindingVersion,
        )
        savePairedDevice(updated)
    }

    fun clearPersonalWeChatBinding(
        reasonZh: String = "个人平台登录已过期或退出，已清除原个人账号与核验身份",
        errorCode: String = "PERSONAL_AUTH_INVALID",
    ) {
        val cleared = WeChatIsolationController.clearPersonalBindingOnAuthFailure(
            previous = settingsStore.load(),
            reasonZh = reasonZh,
            errorCode = errorCode,
        )
        savePairedDevice(cleared)
        csWechatName = cleared.wechatCsBoundName
        csWechatId = cleared.wechatCsBoundId
        csCloneSlot = cleared.wechatCsCloneSlot
        verifyCustomerWechatId = ""
        verifyPairingCode = ""
    }

    fun handlePlatformError(prefix: String, err: Throwable) {
        if (err is PlatformAuthExpiredException) {
            AgentRuntime.setPersonalJwtExpired(true)
            clearPersonalWeChatBinding(
                reasonZh = "灵指个人平台登录已过期，已清除原个人账号与核验身份",
                errorCode = "PERSONAL_AUTH_EXPIRED",
            )
            bannerMsg = "灵指个人平台登录已过期，已清除原个人账号，请重新登录（不影响受管设备主微信配置）"
            AgentRuntime.log("API", "个人平台登录已过期 (HTTP 401)")
        } else {
            val safeMsg = sanitizePlatformErrorMessage(WeChatPrivacySanitizer.safeErrorSummary(err))
            bannerMsg = "$prefix: $safeMsg"
        }
    }

    fun refreshPlatform(targetScope: String = bountyScope) {
        val st = settingsStore.load()
        currentSettings = st
        if (st.sessionJwt.isBlank()) return
        scope.launch {
            loadingPlatform = true
            runCatching {
                bounties = apiClient.listBounties(targetScope)
                blueprints = apiClient.listBlueprints()
                executions = apiClient.listMyExecutions()
                wallet = apiClient.getWallet()
                AgentRuntime.setPersonalJwtExpired(false)
                runCatching {
                    apiClient.getWeChatCsBinding()
                }.onSuccess { info ->
                    val synced = WeChatIsolationController.syncPrimaryBindingFromPlatform(
                        previous = settingsStore.load(),
                        synced = info,
                    )
                    savePairedDevice(synced)
                    csWechatName = synced.wechatCsBoundName
                    csWechatId = synced.wechatCsBoundId
                    csCloneSlot = synced.wechatCsCloneSlot
                }.onFailure { err ->
                    if (err is PlatformAuthExpiredException) {
                        AgentRuntime.setPersonalJwtExpired(true)
                        clearPersonalWeChatBinding(
                            reasonZh = "灵指个人平台登录已过期，已清除原个人账号与核验身份",
                            errorCode = "PERSONAL_AUTH_EXPIRED",
                        )
                        AgentRuntime.log("API", "个人平台登录已过期，已清除原个人账号（受管设备通道配置保持独立）")
                    } else {
                        // Do NOT wipe local WeChat binding or verification on transient network/5xx errors;
                        // only authoritative empty/unbound responses (onSuccess) or 401 expiry should clear it.
                        AgentRuntime.log("API", "同步本设备主微信客服实例暂时失败（保留本地缓存）: ${err.message.orEmpty().take(80)}")
                    }
                }
            }.onFailure { err ->
                handlePlatformError("同步平台数据失败", err)
                if (err !is PlatformAuthExpiredException) {
                    AgentRuntime.log("API", "同步平台数据失败")
                }
            }
            loadingPlatform = false
        }
    }

    LaunchedEffect(Unit) {
        runCatching { authConfig = apiClient.fetchAuthConfig() }
        if (currentSettings.sessionJwt.isNotBlank()) {
            refreshPlatform()
        }
    }

    Scaffold(
        containerColor = TouchLinkColors.CanvasBg,
        topBar = {
            Column {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = TouchLinkColors.CardBg,
                        titleContentColor = TouchLinkColors.InkPrimary,
                    ),
                    title = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Image(
                                painter = painterResource(R.drawable.touchlink_logo),
                                contentDescription = "TouchLink",
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(RoundedCornerShape(9.dp)),
                            )
                            Column {
                                Text("灵指 · TouchLink", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = TouchLinkColors.InkPrimary)
                                if (personalJwtExpired) {
                                    Text(
                                        text = "个人登录已过期 · 请重新登录",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = TouchLinkColors.GoldText,
                                    )
                                } else if (currentSettings.userDisplayName.isNotBlank()) {
                                    Text(
                                        text = "${currentSettings.userDisplayName} · ${fmtYuan(wallet.availableCents)}",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = TouchLinkColors.BrandDark,
                                    )
                                } else {
                                    Text(
                                        text = if (wsState == WsConnState.REGISTERED) "节点在线就绪" else "软硬双驱任务节点",
                                        fontSize = 11.sp,
                                        color = TouchLinkColors.InkMuted,
                                    )
                                }
                            }
                        }
                    },
                    actions = {
                        if (!canOverlay) {
                            TextButton(onClick = onRequestOverlay) { Text("悬浮球", fontSize = 12.sp) }
                        }
                        if (currentSettings.sessionJwt.isBlank() || personalJwtExpired) {
                            TextButton(onClick = { showLoginDialog = true }) {
                                Text(
                                    text = if (personalJwtExpired) "重新登录" else "登录",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (personalJwtExpired) TouchLinkColors.GoldText else TouchLinkColors.BrandDark,
                                )
                            }
                        }
                        TextButton(onClick = { showSettings = true }) {
                            Text("配置", fontSize = 12.sp, color = TouchLinkColors.InkSecondary)
                        }
                    }
                )
                HorizontalDivider(color = TouchLinkColors.CardBorder, thickness = 1.dp)
            }
        },
        bottomBar = {
            Column {
                HorizontalDivider(color = TouchLinkColors.CardBorder, thickness = 1.dp)
                NavigationBar(containerColor = TouchLinkColors.CardBg, tonalElevation = 0.dp) {
                    val navIcons = listOf(
                        Icons.Rounded.Home,
                        Icons.Rounded.PlayArrow,
                        Icons.Rounded.AddCircle,
                        Icons.Rounded.AccountCircle,
                    )
                    listOf("任务广场", "录制工坊", "发单/我的", "设备/钱包").forEachIndexed { idx, label ->
                        NavigationBarItem(
                            selected = selectedTab == idx,
                            onClick = {
                                selectedTab = idx
                                if (idx != 1 && currentSettings.sessionJwt.isNotBlank()) refreshPlatform()
                            },
                            icon = { Icon(navIcons[idx], contentDescription = label) },
                            label = { Text(label, fontSize = 11.sp, fontWeight = if (selectedTab == idx) FontWeight.SemiBold else FontWeight.Normal) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = TouchLinkColors.BrandDark,
                                selectedTextColor = TouchLinkColors.BrandDark,
                                indicatorColor = TouchLinkColors.MintSoftBg,
                                unselectedIconColor = TouchLinkColors.InkMuted,
                                unselectedTextColor = TouchLinkColors.InkMuted,
                            ),
                        )
                    }
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val newPhone = selectedTab == 0 && !remoteActive && !isRunning && !wechatManagedProfile.active &&
                !personalJwtExpired && currentSettings.sessionJwt.isBlank() && currentSettings.deviceToken.isBlank()
            if (!newPhone && selectedTab == 0 && !remoteActive && !isRunning) {
                Button(
                    onClick = onRequestScanQr,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
                ) {
                    Text("扫码连接 ESP32 · 配置 Wi-Fi", fontWeight = FontWeight.SemiBold)
                }
            }
            if (personalJwtExpired) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = TouchLinkColors.GoldBg),
                    border = BorderStroke(1.dp, TouchLinkColors.GoldBorder),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "灵指个人平台登录已过期",
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                                color = TouchLinkColors.GoldText,
                            )
                            Text(
                                text = if (wechatManagedProfile.active) {
                                    "受管设备通道仍独立运行，管理员指派的本机主微信配置不受影响"
                                } else {
                                    "请重新登录灵指账号以恢复任务广场与个人配置同步"
                                },
                                fontSize = 11.sp,
                                color = TouchLinkColors.InkSecondary,
                            )
                        }
                        Button(
                            onClick = { showLoginDialog = true },
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
                        ) {
                            Text("重新登录", fontSize = 11.5.sp)
                        }
                    }
                }
            }

            if (wechatManagedProfile.active) {
                val managedWsConnected = wsState == WsConnState.REGISTERED
                val managedTitle = WeChatUiGuidance.managedCardTitle(
                    wechatPrimaryVerified = wechatPrimaryVerified,
                    wechatContactVerified = wechatContactVerified,
                    wechatContactServerConfirmed = wechatContactServerConfirmed,
                )
                val managedAccountLine = WeChatUiGuidance.managedCardAccountLine(wechatManagedProfile)
                val managedNextStep = WeChatUiGuidance.managedCardNextStep(
                    a11yConnected = a11yConnected,
                    canOverlay = canOverlay,
                    wechatPrimaryVerified = wechatPrimaryVerified,
                    wechatContactVerified = wechatContactVerified,
                    wechatContactServerConfirmed = wechatContactServerConfirmed,
                    wsConnected = managedWsConnected,
                )
                val managedBtnLabel = WeChatUiGuidance.managedCardActionLabel(
                    a11yConnected = a11yConnected,
                    canOverlay = canOverlay,
                    wechatPrimaryVerified = wechatPrimaryVerified,
                )
                val managedCardReady = wechatPrimaryVerified && wechatContactVerified && wechatContactServerConfirmed
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (managedCardReady) TouchLinkColors.MintSoftBg else TouchLinkColors.CyanSoftBg
                    ),
                    border = BorderStroke(
                        1.dp,
                        if (managedCardReady) TouchLinkColors.MintSoftBorder else TouchLinkColors.CardBorder
                    ),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = managedTitle,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = if (managedCardReady) TouchLinkColors.BrandDark else TouchLinkColors.CyanText,
                                )
                                Text(
                                    text = managedAccountLine,
                                    fontSize = 11.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = TouchLinkColors.InkSecondary,
                                )
                            }
                            Button(
                                onClick = {
                                    when {
                                        !a11yConnected -> onOpenA11ySettings()
                                        !canOverlay -> onRequestOverlay()
                                        !wechatPrimaryVerified -> {
                                            launchContactVerificationOverlay()
                                            bannerMsg = WeChatUiGuidance.managedGoVerifyBannerPrompt()
                                        }
                                        else -> selectedTab = 3
                                    }
                                },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
                            ) {
                                Text(managedBtnLabel, fontSize = 11.5.sp, maxLines = 1, softWrap = false)
                            }
                        }
                        if (lastVerificationReceipt.isNotBlank()) {
                            Text(
                                text = "上次核验  $lastVerificationReceipt",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = TouchLinkColors.InkPrimary,
                            )
                        }
                        Text(
                            text = managedNextStep,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = TouchLinkColors.InkPrimary,
                        )
                        if (unreadReconcileUi != null) {
                            val roundEvidenceUi = if (unreadListEvidenceUi.diagRoundId == effectiveUnreadDiag.roundId) {
                                unreadListEvidenceUi
                            } else {
                                AgentRuntime.UnreadListEvidenceUiState()
                            }
                            UnreadReconcileDiagnosticNoticeCard(unreadReconcileUi, roundEvidenceUi)
                        }
                        Text(
                            text = WeChatUiGuidance.managedConsentHint(),
                            fontSize = 10.5.sp,
                            color = TouchLinkColors.InkMuted,
                        )
                    }
                }
            }

            if (bannerMsg.isNotBlank()) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = TouchLinkColors.MintSoftBg),
                    border = BorderStroke(1.dp, TouchLinkColors.MintSoftBorder),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(bannerMsg, fontSize = 12.sp, color = TouchLinkColors.BrandDark, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                        TextButton(onClick = { bannerMsg = "" }) { Text("×", fontSize = 14.sp, color = TouchLinkColors.BrandDark) }
                    }
                }
            }

            when (selectedTab) {
                0 -> if (newPhone) {
                    val previous = ble.lastPairedAddress()
                    Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 10.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Image(painterResource(R.drawable.touchlink_logo), null,
                            modifier = Modifier.size(86.dp).clip(RoundedCornerShape(20.dp)))
                        Text(
                            if (previous == null) "连接你的 ESP32" else "继续设置 ESP32 · " + previous.takeLast(5).replace(":", ""),
                            modifier = Modifier.padding(top = 24.dp, bottom = 10.dp),
                            fontSize = 24.sp, fontWeight = FontWeight.Bold, color = TouchLinkColors.InkPrimary,
                        )
                        Text(if (previous == null) "给设备通电，扫描机身或屏幕上的二维码。" else "给上次配对的设备通电，无需重新扫码。",
                            color = TouchLinkColors.InkSecondary, fontSize = 14.sp)
                        Text("连接蓝牙后即可设置 Wi-Fi，手机会自动登记。",
                            color = TouchLinkColors.InkSecondary, fontSize = 14.sp)
                        Button(
                            onClick = { if (previous == null) onRequestScanQr() else onResumeSetup(previous) },
                            modifier = Modifier.fillMaxWidth().padding(top = 28.dp).height(52.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandDark),
                        ) {
                            Text(if (previous == null) "扫码连接" else "继续连接", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        }
                        if (previous != null) {
                            TextButton(onClick = onRequestScanQr) { Text("扫描其他设备", color = TouchLinkColors.BrandDark) }
                        }
                    }
                } else TaskMarketTab(
                    isSignedIn = currentSettings.sessionJwt.isNotBlank(),
                    bounties = bounties,
                    scope = bountyScope,
                    loading = loadingPlatform,
                    onScopeChange = { sc ->
                        bountyScope = sc
                        refreshPlatform(sc)
                    },
                    onRefresh = { refreshPlatform() },
                    onOpenLogin = { showLoginDialog = true },
                    onClaimAndRun = { b ->
                        scope.launch {
                            runCatching {
                                if (!remoteActive) onToggleRemote(true)
                                val tid = apiClient.claimBounty(b.id, startImmediately = true)
                                bannerMsg = "已领取《${b.title}》并启动执行 ($tid)"
                                AgentRuntime.log("TASK", bannerMsg)
                                refreshPlatform()
                                selectedTab = 2
                            }.onFailure { err ->
                                handlePlatformError("领取失败", err)
                            }
                        }
                    },
                )

                1 -> RecordStudioTab(
                    isSignedIn = currentSettings.sessionJwt.isNotBlank(),
                    a11yConnected = a11yConnected,
                    uploading = uploadingRec,
                    onOpenLogin = { showLoginDialog = true },
                    onOpenA11ySettings = onOpenA11ySettings,
                    onUploadRecording = { name, desc, vis ->
                        scope.launch {
                            uploadingRec = true
                            runCatching {
                                val bp = apiClient.uploadRecording(name, desc, vis, ActionRecorder.events.value)
                                ActionRecorder.clear()
                                bannerMsg = "录制已上传编译为蓝图《${bp.name}》，可直接发布悬赏！"
                                AgentRuntime.log("REC", bannerMsg)
                                refreshPlatform()
                                selectedTab = 2
                            }.onFailure { err ->
                                handlePlatformError("上传失败", err)
                            }
                            uploadingRec = false
                        }
                    },
                )

                2 -> MyTasksAndPublishTab(
                    isSignedIn = currentSettings.sessionJwt.isNotBlank(),
                    executions = executions,
                    blueprints = blueprints,
                    onOpenLogin = { showLoginDialog = true },
                    onRefresh = { refreshPlatform() },
                    onStartExecution = { ex ->
                        scope.launch {
                            runCatching {
                                if (!remoteActive) onToggleRemote(true)
                                apiClient.startExecution(ex.id)
                                bannerMsg = "已触发本机执行任务 ${ex.id}"
                                refreshPlatform()
                            }.onFailure { err -> handlePlatformError("启动失败", err) }
                        }
                    },
                    onSubmitFeedback = { ex, note ->
                        scope.launch {
                            runCatching {
                                val sub = apiClient.submitExecution(ex.id, note)
                                val rev = sub.optString("review_status")
                                val rw = sub.optInt("reward_amount_cents", 0)
                                bannerMsg = if (rev == "approved" && rw > 0) {
                                    "提交并自动验真通过！获得待领奖励金 ${fmtYuan(rw)}，前往「设备/钱包」领取"
                                } else {
                                    "反馈已提交，当前审核状态: $rev"
                                }
                                refreshPlatform()
                            }.onFailure { err -> handlePlatformError("提交反馈失败", err) }
                        }
                    },
                    onAbandonExecution = { ex ->
                        scope.launch {
                            runCatching {
                                apiClient.abandonExecution(ex.id)
                                bannerMsg = "已放弃任务并释放名额"
                                refreshPlatform()
                            }.onFailure { err -> handlePlatformError("操作失败", err) }
                        }
                    },
                    onCreateBounty = { bpId, title, vis, quota, rewardCents, hwBonusCents ->
                        scope.launch {
                            runCatching {
                                val bid = apiClient.createBounty(
                                    blueprintId = bpId,
                                    title = title,
                                    description = "由 TouchLink App 端发布的悬赏任务",
                                    visibility = vis,
                                    quotaTotal = quota,
                                    rewardCents = rewardCents,
                                    hwBonusCents = hwBonusCents,
                                )
                                bannerMsg = "悬赏发布成功 ($bid)！已上架任务广场"
                                refreshPlatform()
                                selectedTab = 0
                            }.onFailure { err -> handlePlatformError("发布悬赏失败", err) }
                        }
                    },
                )

                else -> {
                    // Tab 4: Scrollable Porcelain Light Wallet + Device & Local Agent Panel
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                    val paused by AgentRuntime.devicePaused.collectAsState()
                    if (currentSettings.runMode == RunMode.REMOTE_SERVER && remoteActive &&
                        !paused && currentSettings.deviceToken.isNotBlank()
                    ) {
                        var resume by remember(currentSettings.deviceId, currentSettings.deviceToken, currentSettings.serverWsUrl) {
                            mutableStateOf(settingsStore.isBootResumeEnabled())
                        }
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("开机解锁后恢复托管", fontWeight = FontWeight.SemiBold)
                                Text("急停或停止托管后自动关闭", fontSize = 12.sp, color = TouchLinkColors.InkSecondary)
                            }
                            androidx.compose.material3.Switch(
                                checked = resume,
                                onCheckedChange = {
                                    settingsStore.setBootResumeEnabled(it)
                                    resume = settingsStore.isBootResumeEnabled()
                                },
                            )
                        }
                    }
                    WalletAndAccountCard(
                        isSignedIn = currentSettings.sessionJwt.isNotBlank(),
                        userDisplayName = currentSettings.userDisplayName,
                        userRole = currentSettings.userRole,
                        wallet = wallet,
                        hasUniHubToken = currentSettings.unihubAccessToken.isNotBlank(),
                        isAuthExpired = personalJwtExpired,
                        onOpenLogin = { showLoginDialog = true },
                        onLogout = {
                            appUsage.reset()
                            AgentRuntime.setPersonalJwtExpired(false)
                            settingsStore.clearSession()
                            clearPersonalWeChatBinding(
                                reasonZh = "已退出个人账号，已清除原个人账号与核验身份",
                                errorCode = "PERSONAL_LOGOUT",
                            )
                            currentSettings = settingsStore.load()
                            bounties = emptyList()
                            executions = emptyList()
                            wallet = WalletSummary()
                            bannerMsg = "已退出当前账号"
                        },
                        onClaimRewards = {
                            scope.launch {
                                runCatching {
                                    val (cnt, total) = apiClient.claimRewards()
                                    bannerMsg = "已领取 $cnt 笔奖励金，共 ${fmtYuan(total)} 入账可用余额！"
                                    refreshPlatform()
                                }.onFailure { err -> handlePlatformError("领取失败", err) }
                            }
                        },
                        onOpenStore = { cat -> storeDialogCategory = cat },
                    )

                    // Mode Switcher
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RunMode.entries.forEach { mode ->
                    FilterChip(
                        selected = currentSettings.runMode == mode,
                        onClick = {
                            currentSettings = currentSettings.copy(runMode = mode)
                            settingsStore.saveRunMode(mode)
                            syncUsage()
                        },
                        label = { Text(mode.label, fontSize = 13.sp) }
                    )
                }
            }

            // 1. Hardware & Permission Layer Status Card (A11y + ESP32)
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = TouchLinkColors.CardBg),
                border = BorderStroke(1.dp, TouchLinkColors.CardBorder),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("L2 无障碍执行层", fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = TouchLinkColors.InkPrimary)
                            Text(
                                text = if (a11yConnected) "已启用 • 支持精简 UI 树与高效节点操控" else "未启用 • 纯净硬件模式（仅 ESP32）",
                                fontSize = 12.sp,
                                color = if (a11yConnected) TouchLinkColors.BrandDark else TouchLinkColors.GoldText
                            )
                        }
                        OutlinedButton(onClick = onOpenA11ySettings, shape = RoundedCornerShape(10.dp)) {
                            Text(if (a11yConnected) "设置" else "去开启", fontSize = 12.sp)
                        }
                    }

                    HorizontalDivider(color = TouchLinkColors.SubtleBg)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("L3 ESP32 硬件兜底 • 电量 $espBat", fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = TouchLinkColors.InkPrimary)
                            Text(
                                text = bleState.label + when {
                                    espWifi.isConnected -> " · Wi-Fi: ${espWifi.ssid} (${espWifi.ip})"
                                    espWifi.isConnecting -> " · Wi-Fi 连接中..."
                                    bleState == BleConnState.READY -> " · Wi-Fi 未配网"
                                    else -> ""
                                },
                                fontSize = 12.sp,
                                color = if (bleState == BleConnState.READY) TouchLinkColors.BrandDark else TouchLinkColors.InkMuted
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (bleState == BleConnState.READY) {
                                OutlinedButton(onClick = { ble.sendCommand("ping") }, shape = RoundedCornerShape(10.dp)) {
                                    Text("Ping", fontSize = 12.sp)
                                }
                            }
                            Button(
                                onClick = { if (bleState == BleConnState.READY) ble.disconnect() else onRequestConnect() },
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(if (bleState == BleConnState.READY) "断开" else "连接", fontSize = 12.sp)
                            }
                        }
                    }

                    // One-tap BLE / QR Wi-Fi Provisioning row for ESP32
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onRequestScanQr,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
                        ) {
                            Text("扫背面码配对+配网", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = onOpenProvision,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text("蓝牙设置 Wi-Fi", fontSize = 12.sp, color = TouchLinkColors.BrandDark)
                        }
                    }

                    // Official ESP32-S3 Hardware Purchase Banner (opens native in-app store!)
                    Surface(
                        onClick = { storeDialogCategory = "hardware" },
                        shape = RoundedCornerShape(14.dp),
                        color = TouchLinkColors.MintSoftBg,
                        border = BorderStroke(1.dp, TouchLinkColors.MintSoftBorder),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = if (bleState == BleConnState.READY) "增购灵指官方 ESP32-S3 执行器" else "还没有灵指硬件？获取官方 ESP32-S3",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = TouchLinkColors.BrandDark,
                                )
                                Text(
                                    text = "免 Root 物理级蓝牙触控 · 扫背面二维码秒连蓝牙与 Wi-Fi",
                                    fontSize = 11.sp,
                                    color = TouchLinkColors.InkSecondary,
                                )
                            }
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = TouchLinkColors.BrandMint,
                            ) {
                                Text(
                                    text = "去购买 →",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        }
                    }
                }
            }

            // 1.5 Official WeChat Customer Service Account Binding & Dual-WeChat Isolation Card
            val effectiveCsWechatId = if (wechatManagedProfile.active) wechatManagedProfile.wechatId else csWechatId
            val wechatCapReport = remember(
                a11yConnected,
                notifListenerConnected,
                currentSettings.wechatDualModeSameDevice,
                currentSettings.wechatCsBoundId,
                wechatManagedProfile,
                logs.size,
            ) {
                WeChatIsolationController.evaluateCapabilities(context, a11yConnected)
            }
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = TouchLinkColors.CardBg),
                border = BorderStroke(1.dp, TouchLinkColors.CardBorder),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text("微信实时接待与安全隔离", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = TouchLinkColors.InkPrimary)
                            Text(
                                text = WeChatUiGuidance.managedPanelAssignmentSummary(
                                    profile = wechatManagedProfile,
                                    wechatPrimaryVerified = wechatPrimaryVerified,
                                    manualName = csWechatName,
                                    manualId = csWechatId,
                                ),
                                fontSize = 11.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = if (effectiveCsWechatId.isNotBlank()) TouchLinkColors.BrandDark else TouchLinkColors.InkMuted,
                            )
                        }
                        TextButton(onClick = { storeDialogCategory = "service_sub" }) {
                            Text("订阅服务", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TouchLinkColors.BrandDark)
                        }
                    }
                    if (wechatManagedProfile.active) {
                        val panelReady = wechatPrimaryVerified && wechatContactVerified && wechatContactServerConfirmed
                        val panelWsConnected = wsState == WsConnState.REGISTERED
                        Surface(
                            color = if (panelReady) TouchLinkColors.MintSoftBg else TouchLinkColors.CyanSoftBg,
                            border = BorderStroke(
                                1.dp,
                                if (panelReady) TouchLinkColors.MintSoftBorder else TouchLinkColors.CardBorder
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    text = WeChatUiGuidance.managedPanelBannerTitle(
                                        wechatPrimaryVerified = wechatPrimaryVerified,
                                        wechatContactVerified = wechatContactVerified,
                                        wechatContactServerConfirmed = wechatContactServerConfirmed,
                                    ),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = if (panelReady) TouchLinkColors.BrandDark else TouchLinkColors.CyanText,
                                )
                                Text(
                                    text = WeChatUiGuidance.managedCardAccountLine(wechatManagedProfile),
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = TouchLinkColors.InkSecondary,
                                )
                                Text(
                                    text = WeChatUiGuidance.managedPanelBannerBody(
                                        wechatPrimaryVerified = wechatPrimaryVerified,
                                        wechatContactVerified = wechatContactVerified,
                                        wechatContactServerConfirmed = wechatContactServerConfirmed,
                                        wsConnected = panelWsConnected,
                                    ),
                                    fontSize = 11.sp,
                                    color = TouchLinkColors.InkPrimary,
                                )
                                Text(
                                    text = WeChatUiGuidance.managedConsentHint(),
                                    fontSize = 10.5.sp,
                                    color = TouchLinkColors.InkMuted,
                                )
                            }
                        }
                    }
                    if ((wechatManagedProfile.active || effectiveCsWechatId.isNotBlank()) && unreadReconcileUi != null) {
                        val roundEvidenceUi = if (unreadListEvidenceUi.diagRoundId == effectiveUnreadDiag.roundId) {
                            unreadListEvidenceUi
                        } else {
                            AgentRuntime.UnreadListEvidenceUiState()
                        }
                        UnreadReconcileDiagnosticNoticeCard(unreadReconcileUi, roundEvidenceUi)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = csWechatName,
                            onValueChange = { csWechatName = it },
                            label = { Text("客服昵称") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = csWechatId,
                            onValueChange = { csWechatId = it },
                            label = { Text("客服微信号(核验必填)") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    FilterChip(
                        selected = csDualSameDevice,
                        onClick = {
                            csDualSameDevice = !csDualSameDevice
                            persistWeChatConfig(dualSameDevice = csDualSameDevice)
                        },
                        label = { Text("仅主微信接待（分身禁止读取）", fontSize = 11.5.sp) },
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = {
                                persistWeChatConfig()
                                bannerMsg = "已保存本地微信隔离配置"
                            },
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text("本地保存", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            enabled = !csBindingBusy && currentSettings.sessionJwt.isNotBlank() && !personalJwtExpired,
                            onClick = {
                                scope.launch {
                                    csBindingBusy = true
                                    runCatching {
                                        apiClient.getWeChatCsBinding()
                                    }.onSuccess { info ->
                                        val synced = WeChatIsolationController.syncPrimaryBindingFromPlatform(
                                            previous = settingsStore.load(),
                                            synced = info,
                                        )
                                        savePairedDevice(synced)
                                        csWechatName = synced.wechatCsBoundName
                                        csWechatId = synced.wechatCsBoundId
                                        csCloneSlot = synced.wechatCsCloneSlot
                                        bannerMsg = if (synced.wechatCsBoundId.isNotBlank() && synced.wechatCsBindingVersion > 0) {
                                            "已同步服务端主号实例 (v${synced.wechatCsBindingVersion})"
                                        } else {
                                            "已同步本设备主号实例，服务端暂未绑定微信号（已清空本地缓存）"
                                        }
                                    }.onFailure { err ->
                                        if (err is PlatformAuthExpiredException) {
                                            AgentRuntime.setPersonalJwtExpired(true)
                                            clearPersonalWeChatBinding(
                                                reasonZh = "灵指个人平台登录已过期，已清除原个人账号与核验身份",
                                                errorCode = "PERSONAL_AUTH_EXPIRED",
                                            )
                                            bannerMsg = "灵指个人平台登录已过期，已清除原个人账号，请重新登录（不影响受管设备主微信配置）"
                                        } else {
                                            val cleared = WeChatIsolationController.syncPrimaryBindingFromPlatform(
                                                previous = settingsStore.load(),
                                                synced = null,
                                            )
                                            savePairedDevice(cleared)
                                            csWechatName = ""
                                            csWechatId = ""
                                            csCloneSlot = "primary"
                                            bannerMsg = "同步服务端主号失败，已清空本地缓存与核验身份，请检查网络或绑定状态"
                                            AgentRuntime.log("API", "同步服务端主号失败，已清空本地缓存与核验身份")
                                        }
                                    }
                                    csBindingBusy = false
                                }
                            },
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text("同步主号", fontSize = 12.sp)
                        }
                        Button(
                            enabled = !csBindingBusy && csWechatName.isNotBlank() && currentSettings.sessionJwt.isNotBlank() && !personalJwtExpired,
                            onClick = {
                                scope.launch {
                                    csBindingBusy = true
                                    runCatching {
                                        apiClient.bindWeChatCsAccount(csWechatName, csWechatId, csCloneSlot)
                                    }.onSuccess { bindRes ->
                                        csWechatName = bindRes.accountName
                                        csWechatId = bindRes.wechatId
                                        csCloneSlot = bindRes.cloneSlot
                                        persistWeChatConfig(
                                            name = csWechatName,
                                            id = csWechatId,
                                            slot = bindRes.cloneSlot,
                                            subscriptionId = bindRes.subscriptionId,
                                            bindingVersion = bindRes.bindingVersion ?: 0,
                                        )
                                        bannerMsg = WeChatPrivacySanitizer.redactStrictWeChatMessage(bindRes.message)
                                    }.onFailure { err ->
                                        if (err is PlatformAuthExpiredException) {
                                            AgentRuntime.setPersonalJwtExpired(true)
                                            clearPersonalWeChatBinding(
                                                reasonZh = "灵指个人平台登录已过期，已清除原个人账号与核验身份",
                                                errorCode = "PERSONAL_AUTH_EXPIRED",
                                            )
                                            bannerMsg = "灵指个人平台登录已过期，已清除原个人账号，请重新登录（不影响受管设备主微信配置）"
                                        } else {
                                            bannerMsg = "绑定客服微信号失败: ${WeChatPrivacySanitizer.safeErrorSummary(err)}"
                                            AgentRuntime.log("API", "绑定客服微信号失败")
                                        }
                                    }
                                    csBindingBusy = false
                                }
                            },
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
                        ) {
                            Text(if (csBindingBusy) "绑定中..." else "绑定客服号", fontSize = 12.sp)
                        }
                    }
                    Text(
                        text = WeChatUiGuidance.primaryStepStatusLine(
                            wechatPrimaryVerified = wechatPrimaryVerified,
                            managedActive = wechatManagedProfile.active,
                            notifListenerConnected = notifListenerConnected,
                        ),
                        fontSize = 11.sp,
                        color = if (wechatPrimaryVerified) TouchLinkColors.BrandDark else TouchLinkColors.GoldText,
                    )
                    HorizontalDivider(color = TouchLinkColors.CardBorder)
                    Text(
                        text = WeChatUiGuidance.contactStepHeading(),
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp,
                        color = TouchLinkColors.InkPrimary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = verifyContactRole == "customer",
                            onClick = {
                                if (verifyContactRole != "customer") {
                                    val next = WeChatContactVerifyTargetHelper.switchRole(
                                        nextRoleWire = "customer",
                                        customerWechatId = verifyCustomerWechatId,
                                        pairingCode = verifyPairingCode,
                                    )
                                    verifyContactRole = next.role.wire
                                    verifyCustomerWechatId = next.customerWechatId
                                    verifyPairingCode = next.pairingCode
                                }
                            },
                            label = { Text("客户会话", fontSize = 11.5.sp) },
                        )
                        FilterChip(
                            selected = verifyContactRole == "manager",
                            onClick = {
                                if (verifyContactRole != "manager") {
                                    val next = WeChatContactVerifyTargetHelper.switchRole(
                                        nextRoleWire = "manager",
                                        customerWechatId = verifyCustomerWechatId,
                                        pairingCode = verifyPairingCode,
                                    )
                                    verifyContactRole = next.role.wire
                                    verifyCustomerWechatId = next.customerWechatId
                                    verifyPairingCode = next.pairingCode
                                }
                            },
                            label = { Text("经理会话", fontSize = 11.5.sp) },
                        )
                    }
                    if (verifyContactRole == "manager") {
                        OutlinedTextField(
                            value = verifyPairingCode,
                            onValueChange = { verifyPairingCode = it },
                            label = { Text("经理配对码（与经理私聊收到的配对码核对）") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        OutlinedTextField(
                            value = verifyCustomerWechatId,
                            onValueChange = { verifyCustomerWechatId = it },
                            label = { Text("客户微信号（选填）") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Button(
                        onClick = {
                            persistWeChatConfig()
                            if (!canOverlay) {
                                bannerMsg = "请先授予悬浮窗权限，再切到主微信完成核验与接待"
                                onRequestOverlay()
                                return@Button
                            }
                            launchContactVerificationOverlay()
                            bannerMsg = WeChatUiGuidance.contactVerifyBannerPrompt()
                        },
                        enabled = effectiveCsWechatId.isNotBlank() && a11yConnected,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint),
                    ) {
                        Text("步骤 2：启动联系人核验悬浮条", fontSize = 12.sp)
                    }
                    Text(
                        text = WeChatUiGuidance.contactStatusSummary(
                            wechatContactVerified = wechatContactVerified,
                            wechatContactServerConfirmed = wechatContactServerConfirmed,
                            contactVerifyStatus = wechatContactVerifyStatus,
                            wsConnected = wsState == WsConnState.REGISTERED,
                        ),
                        fontSize = 11.sp,
                        color = if (wechatContactVerified && wechatContactServerConfirmed) TouchLinkColors.BrandDark else TouchLinkColors.GoldText,
                    )
                    HorizontalDivider(color = TouchLinkColors.CardBorder)
                    Text(
                        text = "步骤 3 · 接待当前会话（仅前台可见单聊新来信增量入库 · 绝不自动发送）",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp,
                        color = TouchLinkColors.InkPrimary,
                    )
                    val interruptedSuffix = if (wechatLiveInterruptedUnconfirmedCount > 0) {
                        " | 中断前未确认 $wechatLiveInterruptedUnconfirmedCount 条"
                    } else {
                        ""
                    }
                    Text(
                        text = "实时状态：${wechatLiveStatus.labelZh} | 已确认 $wechatLiveDeliveredCount 条 | 待确认 $wechatLivePendingCount 条$interruptedSuffix\n$wechatLiveStatusText",
                        fontSize = 11.sp,
                        color = when (wechatLiveStatus) {
                            LiveReceptionStatus.ACTIVE -> TouchLinkColors.BrandDark
                            LiveReceptionStatus.PAUSED -> TouchLinkColors.GoldText
                            LiveReceptionStatus.IDLE -> TouchLinkColors.InkSecondary
                        },
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                val svc = Intent(context, AgentForegroundService::class.java).apply {
                                    action = AgentForegroundService.ACTION_DISABLE_LIVE_RECEPTION
                                }
                                ContextCompat.startForegroundService(context, svc)
                            },
                            enabled = wechatLiveStatus != LiveReceptionStatus.IDLE,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text("停止接待", fontSize = 12.sp)
                        }
                        if (wechatLivePendingCount > 0) {
                            Button(
                                onClick = {
                                    val svc = Intent(context, AgentForegroundService::class.java).apply {
                                        action = AgentForegroundService.ACTION_RETRY_LIVE_RECEPTION
                                    }
                                    ContextCompat.startForegroundService(context, svc)
                                },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandDark),
                            ) {
                                Text("重试待确认", fontSize = 12.sp)
                            }
                        }
                    }
                    HorizontalDivider(color = TouchLinkColors.CardBorder)
                    Text(
                        text = "手动补收历史（仅主微信单人私聊 · 只读归档 · 绝不自动发送）",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp,
                        color = TouchLinkColors.InkPrimary,
                    )
                    OutlinedTextField(
                        value = backfillTargetCustomer,
                        onValueChange = { backfillTargetCustomer = it },
                        label = { Text("指定私聊客户昵称或备注（禁止填群聊）") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                persistWeChatConfig()
                                if (!canOverlay) {
                                    bannerMsg = "请先授予悬浮窗权限，再在微信内使用悬浮条补收历史"
                                    onRequestOverlay()
                                    return@Button
                                }
                                val svc = Intent(context, AgentForegroundService::class.java).apply {
                                    action = AgentForegroundService.ACTION_SHOW_BACKFILL_OVERLAY
                                }
                                ContextCompat.startForegroundService(context, svc)
                                bannerMsg = WeChatUiGuidance.backfillOverlayLaunchedPrompt(backfillTargetCustomer.isNotBlank())
                            },
                            enabled = backfillTargetCustomer.isNotBlank() && effectiveCsWechatId.isNotBlank(),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandDark),
                        ) {
                            Text("手动补收历史", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                persistWeChatConfig()
                                context.startActivity(
                                    OneShotOcrConsentActivity.createLaunchIntent(
                                        context = context,
                                        ocrMode = "me_tab",
                                        targetCustomer = backfillTargetCustomer.trim(),
                                        requireActiveSuspension = false,
                                    )
                                )
                            },
                            enabled = effectiveCsWechatId.isNotBlank(),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text("识字核验我页", fontSize = 12.sp)
                        }
                    }
                    Text(
                        text = "补收状态：$wechatBackfillStatus",
                        fontSize = 11.sp,
                        color = if (wechatBackfillStatus.contains("成功")) TouchLinkColors.BrandDark else TouchLinkColors.InkSecondary,
                    )
                }
            }

            // 2. Mode-Specific Control Card
            if (currentSettings.runMode == RunMode.REMOTE_SERVER) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = TouchLinkColors.CardBg),
                    border = BorderStroke(1.dp, TouchLinkColors.CardBorder),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("多租户 Server 反向长连接", fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = TouchLinkColors.InkPrimary)
                                Text(
                                    text = "${wsState.label} • ID: ${currentSettings.deviceId}",
                                    fontSize = 12.sp,
                                    color = when (wsState) {
                                        WsConnState.REGISTERED -> TouchLinkColors.BrandDark
                                        WsConnState.CONNECTING, WsConnState.CONNECTED -> TouchLinkColors.GoldText
                                        WsConnState.DISCONNECTED -> TouchLinkColors.InkMuted
                                    }
                                )
                                Text(
                                    text = currentSettings.serverWsUrl,
                                    fontSize = 11.sp,
                                    color = TouchLinkColors.InkMuted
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
                                shape = RoundedCornerShape(12.dp),
                                colors = if (remoteActive) {
                                    ButtonDefaults.buttonColors(containerColor = TouchLinkColors.InkSecondary)
                                } else {
                                    ButtonDefaults.buttonColors(containerColor = TouchLinkColors.BrandMint)
                                }
                            ) {
                                Text(if (remoteActive) "停止远程托管" else "接入 Server 托管")
                            }
                            Button(
                                onClick = onStopTask,
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.RoseSolid)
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
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text("本机混合自检", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = onAttachProjection,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(if (sessionActive) "录屏兜底已挂载" else "挂载录屏(纯净机)", fontSize = 12.sp)
                            }
                        }

                        Text(
                            text = statusText,
                            fontSize = 12.sp,
                            color = TouchLinkColors.CyanText
                        )
                    }
                }
            } else {
                // Upgraded Local Standalone Hybrid Agent Card (Cloud API + L1/L2/L3 + SoM)
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = TouchLinkColors.CardBg),
                    border = BorderStroke(1.dp, TouchLinkColors.CardBorder),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("本机混合自主 Agent (${currentSettings.model})", fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = TouchLinkColors.InkPrimary)
                                Text(
                                    text = when {
                                        a11yConnected && bleState == BleConnState.READY -> "L1 Intent + L2 无障碍 SoM + L3 ESP32 全通道就绪"
                                        a11yConnected -> "L1 Intent + L2 无障碍 SoM 就绪（免录屏弹窗 / 无需硬件）"
                                        bleState == BleConnState.READY -> "纯净硬件模式（录屏 + L3 ESP32）"
                                        else -> "请先开启 L2 无障碍服务或连接 ESP32 硬件"
                                    },
                                    fontSize = 11.sp,
                                    color = if (a11yConnected || bleState == BleConnState.READY) TouchLinkColors.BrandDark else TouchLinkColors.GoldText
                                )
                            }
                            if (sessionActive) {
                                TextButton(onClick = onCloseSession) {
                                    Text("退出待命", color = TouchLinkColors.InkMuted, fontSize = 12.sp)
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
                            shape = RoundedCornerShape(12.dp),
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
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Text(btnLabel)
                            }
                            Button(
                                onClick = onStopTask,
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = TouchLinkColors.RoseSolid)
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
                                color = TouchLinkColors.CyanText
                            )
                        }
                    }
                }
            }

            // 3. Compact Live Log Card (Clean Light Terminal)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("实时运行日志", fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = TouchLinkColors.InkPrimary)
                TextButton(onClick = { AgentRuntime.clearLogs() }) { Text("清空", fontSize = 12.sp) }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(190.dp)
                    .background(TouchLinkColors.CardBg, RoundedCornerShape(16.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(logs.asReversed()) { line ->
                    Text(
                        text = "[${line.time}] ${line.tag}: ${line.message}",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = when (line.tag) {
                            "WS", "RPC" -> TouchLinkColors.CyanText
                            "L1", "L2", "A11Y" -> TouchLinkColors.BrandDark
                            "L3", "RTR" -> TouchLinkColors.GoldText
                            else -> TouchLinkColors.InkSecondary
                        }
                    )
                }
            }
                    }
                }
            }
        }
    }

    if (provReq.open && provReq.target.isNotEmpty()) {
        androidx.compose.runtime.key(provReq.target) {
            val mac = provReq.target
            var retry by remember { mutableStateOf(0) }
            var enrollment by remember { mutableStateOf("") }
            var registering by remember { mutableStateOf(true) }
            var enrollingLogin by remember { mutableStateOf(false) }
            val hasDevice = currentSettings.deviceToken.isNotBlank()
            LaunchedEffect(provReq.paired, retry, hasDevice) {
                if (!provReq.paired || hasDevice) return@LaunchedEffect
                registering = true
                enrollment = ""
                val initial = settingsStore.load()
                try {
                    val receipt = com.touchlink.android.net.registerWithRetry { apiClient.enrollPhone() }
                    val fresh = settingsStore.load()
                    if (receipt != null && provisionReqFlow.value.target == mac &&
                        fresh.deviceId == initial.deviceId && fresh.deviceToken.isBlank() &&
                        fresh.serverWsUrl == initial.serverWsUrl && fresh.wechatCsSubscriptionId.isBlank()
                    ) {
                        savePairedDevice(fresh.copy(deviceId = receipt))
                        enrollment = receipt
                    }
                } finally {
                    registering = false
                }
            }

            if (!provReq.finishSetup) {
                com.touchlink.android.ui.DeviceSetupDialog(
                    ble, provReq, onRequestConnect, onRequestScanQr, onDismissProvision,
                    onPaired = {
                        provisionReqFlow.updateSetup(mac) { it.copy(paired = true) }
                    },
                    onReady = {
                        provisionReqFlow.updateSetup(mac) { it.copy(finishSetup = true, ssid = "", password = "") }
                    },
                )
            } else if (!showLoginDialog) {
                val online = remoteActive && wsState == WsConnState.REGISTERED && hasDevice
                val registered = hasDevice || (enrollment.isNotBlank() && currentSettings.deviceId == enrollment)
                val connected = bleState == BleConnState.READY && ble.pairedWith(mac)
                val stage = com.touchlink.android.ui.setupStage(connected, registered, registering, hasDevice, online,
                    connecting = remoteActive && wsState in setOf(WsConnState.CONNECTING, WsConnState.CONNECTED),
                )
                com.touchlink.android.ui.PhoneEnrollmentDialog(
                    stage, espWifi, currentSettings.deviceId.takeLast(6),
                    dismiss = onDismissProvision,
                    next = {
                        when (stage) {
                            SetupStage.PAIR -> {
                                provisionReqFlow.updateSetup(mac) { it.copy(finishSetup = false) }
                                onRequestConnect()
                            }
                            SetupStage.RETRY -> retry++
                            SetupStage.CONNECTING, SetupStage.REGISTERING -> Unit
                            SetupStage.CLAIM -> {
                                enrollingLogin = true
                                showLoginDialog = true
                            }
                            SetupStage.CONNECT -> onToggleRemote(true)
                            SetupStage.ONLINE -> {
                                val open = Intent(Intent.ACTION_VIEW, Uri.parse("https://superbots.quukk.com/"))
                                runCatching { context.startActivity(open) }.onFailure {
                                    Toast.makeText(context, "请在浏览器打开 superbots.quukk.com", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    },
                )
            }
            LaunchedEffect(enrollingLogin, showLoginDialog, hasDevice) {
                if (enrollingLogin && !showLoginDialog) {
                    enrollingLogin = false
                    if (hasDevice && currentSettings.deviceId == enrollment && ble.pairedWith(mac) && !remoteActive) {
                        onToggleRemote(true)
                    }
                }
            }
        }
    } else if (provReq.open) {
        EspWifiProvisionDialog(
            ble = ble,
            initialSsid = provReq.ssid,
            initialPassword = provReq.password,
            autoScanOnReady = provReq.autoScan,
            defaultServerUrl = "wss://touchlink.quukk.com/ws/v1/device",
            onRequestBleConnect = onRequestConnect,
            onRequestScanQr = onRequestScanQr,
            onOpenBuyHardware = {
                onDismissProvision()
                storeDialogCategory = "hardware"
            },
            onDismiss = onDismissProvision,
        )
    }

    storeDialogCategory?.let { initCat ->
        TouchLinkStoreDialog(
            apiClient = apiClient,
            isSignedIn = currentSettings.sessionJwt.isNotBlank(),
            initialCategory = initCat,
            onRequireLogin = {
                storeDialogCategory = null
                showLoginDialog = true
            },
            onPaidSuccess = { msg ->
                storeDialogCategory = null
                bannerMsg = msg
                refreshPlatform()
            },
            onDismiss = { storeDialogCategory = null },
        )
    }

    if (showLoginDialog) {
        UniHubLoginDialog(
            apiClient = apiClient,
            authConfig = authConfig,
            defaultOrigin = currentSettings.unihubOrigin,
            defaultAppId = currentSettings.unihubAppId,
            busy = loginBusy,
            errorText = loginErr,
            onDismiss = {
                showLoginDialog = false
                loginErr = ""
            },
            onAuthCompleted = { origin, appId, res ->
                scope.launch {
                    val prev = settingsStore.load()
                    val managedSubId = wechatManagedProfile.subscriptionId
                        .ifBlank { prev.wechatCsSubscriptionId }
                        .trim()
                    val keepManagedDevicePairing =
                        prev.deviceId.isNotBlank() &&
                            prev.deviceToken.isNotBlank() &&
                            managedSubId.isNotBlank() &&
                            res.deviceId != prev.deviceId
                    val effectiveDevId = if (keepManagedDevicePairing) prev.deviceId else res.deviceId
                    val effectiveDevTok = if (keepManagedDevicePairing) prev.deviceToken else res.deviceToken
                    val updated = prev.copy(
                        sessionJwt = res.sessionJwt,
                        unihubAccessToken = res.unihubAccessToken,
                        unihubOrigin = origin,
                        unihubAppId = appId,
                        userDisplayName = res.displayName,
                        userRole = res.role,
                        deviceId = effectiveDevId,
                        deviceToken = effectiveDevTok,
                    )
                    savePairedDevice(updated)
                    AgentRuntime.setPersonalJwtExpired(false)
                    wallet = res.wallet
                    showLoginDialog = false
                    loginErr = ""
                    bannerMsg = if (keepManagedDevicePairing) {
                        "灵指登录成功（${res.displayName}），已保留本机受管客服通道 ($effectiveDevId)"
                    } else {
                        "灵指登录成功（${res.displayName}），已绑定本机 ($effectiveDevId)"
                    }
                    refreshPlatform()
                }
            },
            onDevLogin = { username ->
                scope.launch {
                    loginBusy = true
                    loginErr = ""
                    runCatching {
                        val res = apiClient.devLogin(username)
                        val updated = settingsStore.load().copy(
                            sessionJwt = res.sessionJwt,
                            userDisplayName = res.displayName,
                            userRole = res.role,
                            deviceId = res.deviceId,
                            deviceToken = res.deviceToken,
                        )
                        savePairedDevice(updated)
                        AgentRuntime.setPersonalJwtExpired(false)
                        wallet = res.wallet
                        showLoginDialog = false
                        bannerMsg = "已登录 ${res.displayName}，自动绑定设备 ${res.deviceId}"
                        refreshPlatform()
                    }.onFailure { err ->
                        loginErr = sanitizePlatformErrorMessage(err.message).ifBlank { "演示登录失败" }
                    }
                    loginBusy = false
                }
            },
        )
    }

    if (showSettings) {
        SettingsDialog(
            initial = currentSettings,
            onDismiss = { showSettings = false },
            onSave = { updated ->
                savePairedDevice(updated)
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
                                    baseUrl = "https://api.deepseek.com"
                                    model = "deepseek-flash"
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

@Composable
private fun UnreadReconcileDiagnosticNoticeCard(
    summary: WeChatUiGuidance.UnreadReconcileUiSummary,
    evidenceUi: AgentRuntime.UnreadListEvidenceUiState = AgentRuntime.UnreadListEvidenceUiState(),
) {
    val isDisabled = summary.kind == UnreadReconcileDiagKind.A11Y_DISABLED
    val bgColor = if (isDisabled) TouchLinkColors.RoseBg else TouchLinkColors.GoldBg
    val borderColor = if (isDisabled) TouchLinkColors.RoseText.copy(alpha = 0.35f) else TouchLinkColors.GoldBorder
    val titleColor = if (isDisabled) TouchLinkColors.RoseText else TouchLinkColors.GoldText
    Surface(
        color = bgColor,
        border = BorderStroke(1.dp, borderColor),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = summary.title,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = titleColor,
            )
            Text(
                text = summary.guidance,
                fontSize = 11.sp,
                color = TouchLinkColors.InkPrimary,
            )
            if (summary.kind == UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT) {
                val hintLine = evidenceUi.resultText.takeIf { it.isNotBlank() }
                    ?: "可在主微信会话列表悬浮条点「查看未读提示」核对"
                Text(
                    text = "$hintLine（仅在本机识别主微信顶栏和底栏，不上传）",
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = titleColor,
                )
            }
        }
    }
}
