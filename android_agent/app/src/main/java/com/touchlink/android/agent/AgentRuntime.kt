package com.touchlink.android.agent

import android.content.Context
import android.os.Build
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.ble.EspAgentBleClient
import com.touchlink.android.model.BleConnState
import com.touchlink.android.model.LogLine
import com.touchlink.android.model.WsConnState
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
        }
    }

    fun log(tag: String, message: String) {
        android.util.Log.i("TouchLink", "[$tag] $message")
        val entry = LogLine(
            time = timeFmt.get()!!.format(Date()),
            tag = tag,
            message = message,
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
