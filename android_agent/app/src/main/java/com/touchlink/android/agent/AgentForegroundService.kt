package com.touchlink.android.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.touchlink.android.MainActivity
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.capture.ScreenCaptureManager
import com.touchlink.android.data.SettingsStore
import com.touchlink.android.exec.A11yExecutor
import com.touchlink.android.exec.BatchRunner
import com.touchlink.android.exec.Esp32Executor
import com.touchlink.android.exec.ExecPolicy
import com.touchlink.android.exec.HybridActionRouter
import com.touchlink.android.exec.IntentExecutor
import com.touchlink.android.exec.ObservationCollector
import com.touchlink.android.llm.VisionLlmClient
import com.touchlink.android.model.AgentAction
import com.touchlink.android.model.BleConnState
import com.touchlink.android.net.RpcDispatcher
import com.touchlink.android.net.ServerWsClient
import com.touchlink.android.overlay.FloatingBallController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

class AgentForegroundService : Service() {
    companion object {
        // Remote multi-tenant Server mode
        const val ACTION_START_REMOTE = "com.touchlink.android.ACTION_START_REMOTE"
        const val ACTION_STOP_REMOTE = "com.touchlink.android.ACTION_STOP_REMOTE"
        const val ACTION_ATTACH_PROJECTION = "com.touchlink.android.ACTION_ATTACH_PROJECTION"
        const val ACTION_SELF_TEST = "com.touchlink.android.ACTION_SELF_TEST"

        // Local standalone VLM debug mode (preserved)
        const val ACTION_INIT_SESSION = "com.touchlink.android.ACTION_INIT_SESSION"
        const val ACTION_RUN_TASK = "com.touchlink.android.ACTION_RUN_TASK"
        const val ACTION_STOP_TASK = "com.touchlink.android.ACTION_STOP_TASK"
        const val ACTION_CLOSE_SESSION = "com.touchlink.android.ACTION_CLOSE_SESSION"

        const val EXTRA_GOAL = "goal"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"
        private const val CHANNEL_ID = "touchlink_agent_loop"
        private const val NOTIF_ID = 1001
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var loopJob: Job? = null
    private lateinit var capture: ScreenCaptureManager
    private lateinit var floatingBall: FloatingBallController
    private lateinit var router: HybridActionRouter
    private lateinit var observer: ObservationCollector
    private lateinit var rpcDispatcher: RpcDispatcher
    private lateinit var wsClient: ServerWsClient
    private val llm = VisionLlmClient()

    override fun onCreate() {
        super.onCreate()
        capture = ScreenCaptureManager(this)
        floatingBall = FloatingBallController(
            context = this,
            onTapOpenApp = {
                val i = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                startActivity(i)
            },
            onTapStop = {
                handleEmergencyStop("悬浮球一键物理急停")
            }
        )

        val intentExec = IntentExecutor(this)
        val a11yExec = A11yExecutor()
        val esp32Exec = Esp32Executor(this)
        router = HybridActionRouter(intentExec, a11yExec, esp32Exec)
        observer = ObservationCollector(this, capture)
        val batchRunner = BatchRunner(router, observer)

        rpcDispatcher = RpcDispatcher(
            context = this,
            scope = scope,
            router = router,
            batchRunner = batchRunner,
            observer = observer,
            screenCapture = capture,
            onTaskUiUpdate = { title, subtitle, running ->
                floatingBall.update(title, subtitle, running)
                updateNotif("$title • $subtitle")
            }
        )
        wsClient = ServerWsClient(this, scope, rpcDispatcher, capture)

        AgentAccessibilityService.eventListener = { eventType, payload ->
            wsClient.pushEvent(eventType, payload)
        }
        ensureChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_REMOTE -> startRemoteHosting()
            ACTION_STOP_REMOTE -> stopRemoteHosting("用户停止远程托管")
            ACTION_ATTACH_PROJECTION -> attachProjectionForRemote(intent)
            ACTION_SELF_TEST -> runHybridSelfTest()
            ACTION_STOP_TASK -> handleEmergencyStop("用户停止当前任务")
            ACTION_CLOSE_SESSION -> closeFullSession("已关闭全部待命会话")
            ACTION_INIT_SESSION -> initLocalSession(intent)
            ACTION_RUN_TASK -> {
                val goal = intent.getStringExtra(EXTRA_GOAL).orEmpty().trim()
                if (!AgentRuntime.sessionActive.value) {
                    AgentRuntime.log("AGT", "请先开启本地截屏待命会话")
                    return START_NOT_STICKY
                }
                if (goal.isNotBlank()) {
                    startLocalLoop(goal)
                }
            }
        }
        return START_STICKY
    }

    private fun startRemoteHosting() {
        val settings = SettingsStore(this).load()
        startInForeground(
            content = "Server 托管待命 (${settings.deviceId})",
            withMediaProjection = capture.isActive(),
        )
        AgentRuntime.setRemoteActive(true)
        AgentRuntime.setStatus("远程托管中 (${settings.deviceId})")
        floatingBall.show("TouchLink · 灵指 · 托管", "点击急停 / 打开面板", running = false)
        wsClient.start(settings)
    }

    private fun stopRemoteHosting(reason: String) {
        wsClient.stop(reason)
        AgentRuntime.setRemoteActive(false)
        AgentRuntime.setStatus(reason)
        if (!AgentRuntime.sessionActive.value) {
            floatingBall.hide()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun attachProjectionForRemote(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        @Suppress("DEPRECATION")
        val projData = intent.getParcelableExtra<Intent>(EXTRA_PROJECTION_DATA) ?: return
        startInForeground("Server 托管 + 录屏兜底已就绪", withMediaProjection = true)
        runCatching {
            capture.start(resultCode, projData) {
                AgentRuntime.log("CAP", "附加录屏授权已结束")
            }
            AgentRuntime.setSessionActive(true)
            AgentRuntime.log("CAP", "纯净机录屏兜底已挂载到远程托管服务")
        }.onFailure { err ->
            AgentRuntime.log("CAP", "附加录屏失败: ${err.message}")
        }
    }

    private fun runHybridSelfTest() {
        startInForeground("本机混合执行自检中...", withMediaProjection = capture.isActive())
        scope.launch {
            AgentRuntime.log("TST", "开始本机三层混合自检 (L1 Intent -> L2 A11y UI树)...")
            val openRes = router.execute(
                JSONObject().put("type", "open_app").put("package", "com.android.settings"),
                ExecPolicy(executor = "intent", fallback = "none"),
            )
            AgentRuntime.log("TST", "L1 open_app(设置): ok=${openRes.ok} (${openRes.latencyMs}ms)")
            delay(900)
            val obs = observer.collect(includeTree = true, includeScreenshot = false, maxNodes = 80)
            val count = obs.optInt("node_count", 0)
            val pkg = obs.optString("pkg", "")
            val hash = obs.optString("tree_hash", "")
            AgentRuntime.log("TST", "L2 UI 树采样: pkg=$pkg nodes=$count hash=$hash")
            delay(500)
            val backRes = router.execute(
                JSONObject().put("type", "global_action").put("act", "home"),
                ExecPolicy(executor = "auto", fallback = "esp32", verifyChange = false),
            )
            AgentRuntime.log("TST", "回桌面 (${backRes.executorActual}): ok=${backRes.ok}")
            if (!AgentRuntime.remoteActive.value && !AgentRuntime.sessionActive.value) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun handleEmergencyStop(reason: String) {
        loopJob?.cancel()
        loopJob = null
        rpcDispatcher.cancelActiveWork(reason)
        wsClient.pushEvent("HUMAN_STOP_TRIGGERED", JSONObject().put("reason", reason))
        AgentRuntime.setRunning(false, reason)
        AgentRuntime.log("AGT", reason)
        if (AgentRuntime.remoteActive.value || AgentRuntime.sessionActive.value) {
            floatingBall.update("TouchLink · 灵指", reason, running = false)
            updateNotif("待命 • $reason")
        }
    }

    private fun initLocalSession(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        @Suppress("DEPRECATION")
        val projData = intent.getParcelableExtra<Intent>(EXTRA_PROJECTION_DATA)
        val goal = intent.getStringExtra(EXTRA_GOAL).orEmpty().trim()

        if (projData == null) {
            AgentRuntime.log("CAP", "缺少录屏授权数据")
            closeFullSession("录屏未授权")
            return
        }

        startInForeground("本地截屏待命中（后续任务免授权）", withMediaProjection = true)
        try {
            capture.start(resultCode, projData) {
                closeFullSession("系统结束了录屏授权")
            }
        } catch (t: Throwable) {
            AgentRuntime.log("CAP", "启动截屏失败: ${t.message}")
            closeFullSession("截屏启动失败")
            return
        }

        AgentRuntime.setSessionActive(true)
        AgentRuntime.setStatus("本地待命就绪")
        floatingBall.show("TouchLink · 灵指", "本地待命 • 轻点打开", running = false)
        AgentRuntime.log("CAP", "本地常驻截屏会话已开启")

        if (goal.isNotBlank()) {
            startLocalLoop(goal)
        }
    }

    private fun startLocalLoop(goal: String) {
        loopJob?.cancel()
        val settings = SettingsStore(this).load()
        val ble = AgentRuntime.ble(this)

        AgentRuntime.setRunning(true, "本地执行中: $goal")
        floatingBall.show("TouchLink · 灵指 · 本地", goal, running = true)
        AgentRuntime.log("AGT", "开始本地调试任务 [$goal]，模型=${settings.model}")

        loopJob = scope.launch {
            val history = mutableListOf<String>()
            delay(650)

            for (step in 1..settings.maxSteps) {
                if (!isActive) break

                if (ble.state.value != BleConnState.READY) {
                    AgentRuntime.log("AGT", "TouchLink BLE 未就绪，尝试重连...")
                    ble.connectOrScan()
                    delay(1800)
                    if (ble.state.value != BleConnState.READY) {
                        handleEmergencyStop("TouchLink 蓝牙未连接")
                        return@launch
                    }
                }

                updateNotif("第 $step/${settings.maxSteps} 步：思考中...")
                floatingBall.update("第 $step/${settings.maxSteps} 步", "观察屏幕...", running = true)

                val jpegB64 = capture.captureJpegBase64()
                if (jpegB64 == null) {
                    AgentRuntime.log("CAP", "暂未捕获有效画面，重试...")
                    delay(400)
                    continue
                }

                val decision = llm.decideNextAction(settings, goal, jpegB64, history)
                val action = decision.getOrElse { err ->
                    AgentRuntime.log("LLM", "调用失败: ${err.message}")
                    handleEmergencyStop("模型调用失败：${err.message?.take(30)}")
                    return@launch
                }

                AgentRuntime.log("LLM", "Step $step [${action.cmd}] ${action.thought}")
                updateNotif("第 $step 步：${action.thought.take(28)}")
                floatingBall.update("第 $step/${settings.maxSteps} 步", action.thought, running = true)

                when (action.cmd) {
                    "done" -> {
                        handleEmergencyStop("已完成：${action.thought}")
                        return@launch
                    }
                    "fail" -> {
                        handleEmergencyStop("已交还人工：${action.thought}")
                        return@launch
                    }
                    "wait" -> {
                        history.add("wait(${action.waitMs}ms): ${action.thought}")
                        delay(action.waitMs.coerceIn(300L, 4000L))
                    }
                    else -> {
                        val summary = dispatchToEsp32(action)
                        history.add("$summary (${action.thought})")
                        delay(settings.stepDelayMs)
                    }
                }
            }
            handleEmergencyStop("达到最大步数 (${settings.maxSteps})")
        }
    }

    private suspend fun dispatchToEsp32(action: AgentAction): String {
        val ble = AgentRuntime.ble(this)
        return when (action.cmd) {
            "tap_abs" -> {
                ble.sendCommandAndWait(
                    JSONObject().put("cmd", "tap_abs").put("x", action.x.coerceIn(0, 1000)).put("y", action.y.coerceIn(0, 1000)).toString()
                )
                "tap(${action.x},${action.y})"
            }
            "double_tap" -> {
                ble.sendCommandAndWait(
                    JSONObject().put("cmd", "double_tap").put("x", action.x.coerceIn(0, 1000)).put("y", action.y.coerceIn(0, 1000)).toString()
                )
                "dbltap(${action.x},${action.y})"
            }
            "long_press" -> {
                ble.sendCommandAndWait(
                    JSONObject().put("cmd", "long_press").put("x", action.x.coerceIn(0, 1000)).put("y", action.y.coerceIn(0, 1000)).put("ms", action.ms.coerceIn(300, 2000)).toString()
                )
                "hold(${action.x},${action.y})"
            }
            "swipe" -> {
                ble.sendCommandAndWait(
                    JSONObject().put("cmd", "swipe").put("x1", action.x1.coerceIn(0, 1000)).put("y1", action.y1.coerceIn(0, 1000)).put("x2", action.x2.coerceIn(0, 1000)).put("y2", action.y2.coerceIn(0, 1000)).put("ms", action.ms.coerceIn(100, 1500)).toString()
                )
                "swipe(${action.x1},${action.y1}->${action.x2},${action.y2})"
            }
            "paste_text" -> {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("touchlink", action.text))
                delay(120)
                ble.sendCommandAndWait(JSONObject().put("cmd", "key").put("mod", 1).put("code", 25).toString())
                if (action.submit) {
                    delay(140)
                    ble.sendCommandAndWait(JSONObject().put("cmd", "key").put("mod", 0).put("code", 40).toString())
                }
                "paste(${action.text.take(12)})"
            }
            "text" -> {
                ble.sendCommandAndWait(JSONObject().put("cmd", "text").put("s", action.text).toString())
                "text(${action.text.take(12)})"
            }
            "media" -> {
                ble.sendCommandAndWait(JSONObject().put("cmd", "media").put("act", action.act).toString())
                "media(${action.act})"
            }
            else -> "noop"
        }
    }

    private fun closeFullSession(reason: String) {
        loopJob?.cancel()
        loopJob = null
        wsClient.stop(reason)
        capture.stop()
        floatingBall.hide()
        AgentRuntime.setRemoteActive(false)
        AgentRuntime.setSessionActive(false)
        AgentRuntime.setRunning(false, reason)
        AgentRuntime.log("AGT", reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startInForeground(content: String, withMediaProjection: Boolean) {
        val notif = buildNotification(content)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            if (withMediaProjection) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIF_ID, notif, type)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotif(content: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(content))
    }

    private fun buildNotification(content: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopTaskIntent = PendingIntent.getService(
            this, 1, Intent(this, AgentForegroundService::class.java).apply { action = ACTION_STOP_TASK },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val closeIntent = PendingIntent.getService(
            this, 2, Intent(this, AgentForegroundService::class.java).apply { action = ACTION_CLOSE_SESSION },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("TouchLink · 灵指")
            .setContentText(content)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "急停任务", stopTaskIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "全部退出", closeIntent)
            .build()
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "TouchLink · 灵指 执行节点", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onDestroy() {
        AgentAccessibilityService.eventListener = null
        wsClient.stop("service destroyed")
        floatingBall.hide()
        capture.stop()
        AgentRuntime.setRemoteActive(false)
        AgentRuntime.setSessionActive(false)
        scope.cancel()
        super.onDestroy()
    }
}
