package com.touchlink.android.agent

import android.content.Context
import android.os.Build
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.ble.EspAgentBleClient
import com.touchlink.android.model.BleConnState
import com.touchlink.android.model.LogLine
import com.touchlink.android.model.WsConnState
import com.touchlink.android.wechat.VerificationReceipt
import com.touchlink.android.wechat.LiveReceptionStatus
import com.touchlink.android.wechat.LiveReceptionStepResult
import com.touchlink.android.wechat.WeChatIsolationController
import com.touchlink.android.wechat.WeChatManagedProfileState
import com.touchlink.android.wechat.WeChatPrivacySanitizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AgentRuntime {
    @Volatile
    private var bleClient: EspAgentBleClient? = null

    private val _sessionActive = MutableStateFlow(false)
    val sessionActive: StateFlow<Boolean> = _sessionActive.asStateFlow()

    private val _remoteActive = MutableStateFlow(false)
    val remoteActive: StateFlow<Boolean> = _remoteActive.asStateFlow()

    private val _wsState = MutableStateFlow(WsConnState.DISCONNECTED)
    val wsState: StateFlow<WsConnState> = _wsState.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _devicePaused = MutableStateFlow(false)
    val devicePaused: StateFlow<Boolean> = _devicePaused.asStateFlow()

    private val _wechatPrimaryVerified = MutableStateFlow(false)
    val wechatPrimaryVerified: StateFlow<Boolean> = _wechatPrimaryVerified.asStateFlow()

    private val _wechatVerifiedId = MutableStateFlow("")
    val wechatVerifiedId: StateFlow<String> = _wechatVerifiedId.asStateFlow()

    private val _wechatBackfillStatus = MutableStateFlow("尚未执行单聊核对/补收")
    val wechatBackfillStatus: StateFlow<String> = _wechatBackfillStatus.asStateFlow()

    private val _wechatContactVerified = MutableStateFlow(false)
    val wechatContactVerified: StateFlow<Boolean> = _wechatContactVerified.asStateFlow()

    private val _wechatContactStableId = MutableStateFlow("")
    val wechatContactStableId: StateFlow<String> = _wechatContactStableId.asStateFlow()

    private val _wechatContactDisplayName = MutableStateFlow("")
    val wechatContactDisplayName: StateFlow<String> = _wechatContactDisplayName.asStateFlow()

    private val _lastVerificationReceipt = MutableStateFlow("")
    val lastVerificationReceipt: StateFlow<String> = _lastVerificationReceipt.asStateFlow()

    internal fun recordVerificationReceipt(receipt: VerificationReceipt) {
        _lastVerificationReceipt.value = "${timeFmt.get()!!.format(Date())}  ${receipt.message}"
    }

    private val _wechatContactVerifyStatus = MutableStateFlow("未核验联系人微信号")
    val wechatContactVerifyStatus: StateFlow<String> = _wechatContactVerifyStatus.asStateFlow()

    private val _wechatContactServerConfirmed = MutableStateFlow(false)
    val wechatContactServerConfirmed: StateFlow<Boolean> = _wechatContactServerConfirmed.asStateFlow()

    private val _wechatContactRole = MutableStateFlow("")
    val wechatContactRole: StateFlow<String> = _wechatContactRole.asStateFlow()

    private val _wechatLiveStatus = MutableStateFlow(LiveReceptionStatus.IDLE)
    val wechatLiveStatus: StateFlow<LiveReceptionStatus> = _wechatLiveStatus.asStateFlow()

    private val _wechatLiveStatusText = MutableStateFlow("尚未开启当前会话实时接待")
    val wechatLiveStatusText: StateFlow<String> = _wechatLiveStatusText.asStateFlow()

    private val _wechatLiveDeliveredCount = MutableStateFlow(0)
    val wechatLiveDeliveredCount: StateFlow<Int> = _wechatLiveDeliveredCount.asStateFlow()

    private val _wechatLivePendingCount = MutableStateFlow(0)
    val wechatLivePendingCount: StateFlow<Int> = _wechatLivePendingCount.asStateFlow()

    private val _wechatManagedProfile = MutableStateFlow(WeChatManagedProfileState())
    val wechatManagedProfile: StateFlow<WeChatManagedProfileState> = _wechatManagedProfile.asStateFlow()

    private val _personalJwtExpired = MutableStateFlow(false)
    val personalJwtExpired: StateFlow<Boolean> = _personalJwtExpired.asStateFlow()

    @Volatile
    private var sensitiveValuesSnapshot: Set<String> = emptySet()

    private val _activeTaskId = MutableStateFlow<String?>(null)
    val activeTaskId: StateFlow<String?> = _activeTaskId.asStateFlow()

    private val _statusText = MutableStateFlow("空闲")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private val _currentPlan = MutableStateFlow<List<String>>(emptyList())
    val currentPlan: StateFlow<List<String>> = _currentPlan.asStateFlow()

    private val _lastThought = MutableStateFlow("")
    val lastThought: StateFlow<String> = _lastThought.asStateFlow()

    private val _logs = MutableStateFlow<List<LogLine>>(emptyList())
    val logs: StateFlow<List<LogLine>> = _logs.asStateFlow()

    private val logLock = Any()
    private val timeFmt = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss", Locale.US) }

    fun setDevicePaused(paused: Boolean) {
        _devicePaused.value = paused
        if (paused) {
            WeChatIsolationController.liveEngine.clearSwitchCheckpoints()
        }
    }

    fun setWechatVerification(verified: Boolean, wechatId: String) {
        _wechatPrimaryVerified.value = verified
        _wechatVerifiedId.value = if (verified) wechatId else ""
        if (!verified) {
            _wechatContactVerified.value = false
            _wechatContactStableId.value = ""
            _wechatContactDisplayName.value = ""
            _wechatContactServerConfirmed.value = false
            _wechatContactRole.value = ""
        }
    }

    fun setWechatContactVerification(
        verified: Boolean,
        stableId: String,
        displayName: String,
        serverConfirmed: Boolean = false,
        roleWire: String = "",
    ) {
        _wechatContactVerified.value = verified
        _wechatContactStableId.value = if (verified) stableId else ""
        _wechatContactDisplayName.value = if (verified) displayName else ""
        _wechatContactServerConfirmed.value = verified && serverConfirmed
        _wechatContactRole.value = if (verified) roleWire else ""
    }

    fun setWechatLiveState(res: LiveReceptionStepResult) {
        _wechatLiveStatus.value = res.status
        _wechatLiveStatusText.value = res.messageZh
        _wechatLiveDeliveredCount.value = res.deliveredCount
        _wechatLivePendingCount.value = res.pendingCount
    }

    fun setWechatContactVerifyStatus(msg: String) {
        _wechatContactVerifyStatus.value = msg
    }

    fun setWechatBackfillStatus(msg: String) {
        _wechatBackfillStatus.value = msg
    }

    fun setWechatManagedProfile(state: WeChatManagedProfileState) {
        val old = _wechatManagedProfile.value
        if (old.subscriptionId != state.subscriptionId || old.bindingVersion != state.bindingVersion ||
            old.wechatId != state.wechatId || old.deviceId != state.deviceId || old.active != state.active
        ) _lastVerificationReceipt.value = ""
        _wechatManagedProfile.value = state
    }

    fun setPersonalJwtExpired(expired: Boolean) {
        _personalJwtExpired.value = expired
    }

    fun updateSensitiveContext(vararg values: String) {
        sensitiveValuesSnapshot = values
            .map { it.trim() }
            .filter { it.length >= 3 }
            .toSet()
    }

    fun ble(context: Context): EspAgentBleClient {
        return bleClient ?: synchronized(this) {
            bleClient ?: EspAgentBleClient(context.applicationContext).also { bleClient = it }
        }
    }

    fun setSessionActive(active: Boolean) {
        _sessionActive.value = active
        if (!active) {
            _isRunning.value = false
        }
    }

    fun setRemoteActive(active: Boolean) {
        _remoteActive.value = active
        if (!active) {
            _wsState.value = WsConnState.DISCONNECTED
            _activeTaskId.value = null
            _isRunning.value = false
        }
    }

    fun setWsState(state: WsConnState) {
        _wsState.value = state
    }

    fun setActiveTask(taskId: String?) {
        _activeTaskId.value = taskId
        _isRunning.value = !taskId.isNullOrBlank()
    }

    fun setRunning(running: Boolean, status: String = if (running) "运行中" else "空闲") {
        _isRunning.value = running
        _statusText.value = status
    }

    fun setStatus(status: String) {
        _statusText.value = status
    }

    fun setPlanAndThought(plan: List<String>, thought: String) {
        if (plan.isNotEmpty()) _currentPlan.value = plan
        if (thought.isNotBlank()) _lastThought.value = thought
    }

    fun clearPlanState() {
        _currentPlan.value = emptyList()
        _lastThought.value = ""
    }

    fun currentCapabilities(context: Context, mediaProjectionActive: Boolean): List<String> {
        val ble = ble(context)
        val a11yOn = AgentAccessibilityService.connected.value
        val bleReady = ble.state.value == BleConnState.READY
        val touchReady = ble.espTouchReady.value
        return buildList {
            add("intent")
            if (a11yOn) {
                add("a11y")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    add("a11y_screenshot")
                }
            } else {
                add("clean_os")
            }
            if (mediaProjectionActive) {
                add("media_projection")
            }
            if (bleReady) {
                add("esp32_hid")
                if (touchReady) add("esp32_touch")
                if (ble.espMultitouchReady.value) add("esp32_multitouch")
            }
            val wechatReport = WeChatIsolationController.evaluateCapabilities(context, a11yOn)
            for (cap in wechatReport.capabilities) {
                if (!contains(cap)) add(cap)
            }
        }
    }

    fun log(tag: String, message: String) {
        val safeMsg = WeChatPrivacySanitizer.redact(message, sensitiveValuesSnapshot)
        runCatching { android.util.Log.i("TouchLink", "[$tag] $safeMsg") }
        val entry = LogLine(
            time = timeFmt.get()!!.format(Date()),
            tag = tag,
            message = safeMsg,
        )
        synchronized(logLock) {
            val cur = _logs.value
            val next = if (cur.size >= 200) cur.drop(cur.size - 199) + entry else cur + entry
            _logs.value = next
        }
    }

    fun clearLogs() {
        synchronized(logLock) {
            _logs.value = emptyList()
        }
    }
}
