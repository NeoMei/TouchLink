package com.touchlink.android.agent

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.touchlink.android.MainActivity
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.capture.ScreenCaptureManager
import com.touchlink.android.data.SettingsStore
import com.touchlink.android.exec.A11yExecutor
import com.touchlink.android.exec.BatchRunner
import com.touchlink.android.exec.Esp32Executor
import com.touchlink.android.exec.ExecPolicy
import com.touchlink.android.exec.HumanizeMode
import com.touchlink.android.exec.Humanizer
import com.touchlink.android.exec.HybridActionRouter
import com.touchlink.android.exec.IntentExecutor
import com.touchlink.android.exec.ObservationCollector
import com.touchlink.android.llm.VisionLlmClient
import com.touchlink.android.model.BleConnState
import com.touchlink.android.net.RpcDispatcher
import com.touchlink.android.net.ServerWsClient
import com.touchlink.android.overlay.FloatingBallController
import com.touchlink.android.wechat.ContactVerificationResult
import com.touchlink.android.wechat.ContactVerificationRole
import com.touchlink.android.wechat.LocalScreenOcrCapture
import com.touchlink.android.wechat.OneShotOcrConsentActivity
import com.touchlink.android.wechat.WeChatChatBackfillVerifier
import com.touchlink.android.wechat.WeChatIsolationController
import com.touchlink.android.wechat.WeChatWindowSource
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
        const val ACTION_SHOW_BACKFILL_OVERLAY = "com.touchlink.android.ACTION_SHOW_BACKFILL_OVERLAY"
        const val ACTION_RUN_A11Y_BACKFILL = "com.touchlink.android.ACTION_RUN_A11Y_BACKFILL"
        const val ACTION_RUN_ONESHOT_OCR_BACKFILL = "com.touchlink.android.ACTION_RUN_ONESHOT_OCR_BACKFILL"
        const val ACTION_START_CONTACT_VERIFY = "com.touchlink.android.ACTION_START_CONTACT_VERIFY"
        const val ACTION_STEP_CONTACT_VERIFY = "com.touchlink.android.ACTION_STEP_CONTACT_VERIFY"
        const val EXTRA_VERIFY_ROLE = "verify_role"
        const val EXTRA_VERIFY_TARGET = "verify_target"
        const val EXTRA_VERIFY_PAIRING_CODE = "verify_pairing_code"

        // Local standalone hybrid agent mode (supports zero-prompt A11y + optional ESP32 or MediaProjection fallback)
        const val ACTION_START_LOCAL_HYBRID = "com.touchlink.android.ACTION_START_LOCAL_HYBRID"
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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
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
            },
            onTapA11yBackfill = {
                runA11ySingleChatBackfill(SettingsStore(this).load().wechatBackfillTargetCustomer)
            },
            onTapOcrBackfill = {
                val cur = SettingsStore(this).load()
                val mode = if (AgentRuntime.wechatPrimaryVerified.value) "chat" else "me_tab"
                startActivity(
                    OneShotOcrConsentActivity.createLaunchIntent(
                        context = this,
                        ocrMode = mode,
                        targetCustomer = cur.wechatBackfillTargetCustomer,
                    )
                )
            },
            onTapContactVerify = {
                runContactVerificationStep()
            },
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
                mainHandler.post {
                    floatingBall.update(title, subtitle, running)
                    updateNotif("$title • $subtitle")
                }
            }
        )
        wsClient = ServerWsClient(this, scope, rpcDispatcher, capture)
        WeChatIsolationController.syncSettings(SettingsStore(this).load())
        WeChatIsolationController.refreshSystemProbe(this)
        WeChatIsolationController.setNotificationForwarder { eventType, payload ->
            wsClient.pushEvent(eventType, payload)
        }
        WeChatIsolationController.setContactVerificationListener { res ->
            handleContactVerificationResult(res)
        }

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
            ACTION_SHOW_BACKFILL_OVERLAY -> showBackfillFloatingBar()
            ACTION_RUN_A11Y_BACKFILL -> runA11ySingleChatBackfill(intent.getStringExtra(OneShotOcrConsentActivity.EXTRA_TARGET_CUSTOMER).orEmpty())
            ACTION_RUN_ONESHOT_OCR_BACKFILL -> runOneShotOcrBackfill(intent)
            ACTION_START_CONTACT_VERIFY -> startContactVerificationFromIntent(intent)
            ACTION_STEP_CONTACT_VERIFY -> runContactVerificationStep()
            ACTION_STOP_TASK -> handleEmergencyStop("用户停止当前任务")
            ACTION_CLOSE_SESSION -> closeFullSession("已关闭全部待命会话")
            ACTION_INIT_SESSION -> initLocalSession(intent)
            ACTION_START_LOCAL_HYBRID -> {
                val goal = intent.getStringExtra(EXTRA_GOAL).orEmpty().trim()
                if (goal.isNotBlank()) {
                    startInForeground("本机混合 Agent 运行中", withMediaProjection = capture.isActive())
                    startLocalHybridLoop(goal)
                }
            }
            ACTION_RUN_TASK -> {
                val goal = intent.getStringExtra(EXTRA_GOAL).orEmpty().trim()
                if (goal.isNotBlank()) {
                    startInForeground("本机混合 Agent 运行中", withMediaProjection = capture.isActive())
                    startLocalHybridLoop(goal)
                }
            }
        }
        return START_STICKY
    }

    private fun startRemoteHosting() {
        val settings = SettingsStore(this).load()
        WeChatIsolationController.syncSettings(settings)
        WeChatIsolationController.refreshSystemProbe(this)
        AgentRuntime.setDevicePaused(false)
        startInForeground(
            content = "Server 托管待命 (${settings.deviceId})",
            withMediaProjection = capture.isActive(),
        )
        AgentRuntime.setRemoteActive(true)
        AgentRuntime.setStatus("远程托管中 (${settings.deviceId})")
        val hasTarget = settings.wechatBackfillTargetCustomer.isNotBlank() || settings.wechatCsBoundId.isNotBlank()
        floatingBall.show(
            title = "TouchLink · 灵指 · 托管",
            subtitle = if (hasTarget && settings.wechatBackfillTargetCustomer.isNotBlank()) {
                "单聊补收: ${settings.wechatBackfillTargetCustomer}"
            } else {
                "点击急停 / 打开面板"
            },
            running = false,
            showBackfillActions = hasTarget,
        )
        wsClient.start(settings)
    }

    private fun showBackfillFloatingBar() {
        val settings = SettingsStore(this).load()
        WeChatIsolationController.syncSettings(settings)
        WeChatIsolationController.refreshSystemProbe(this)
        startInForeground(
            content = if (AgentRuntime.remoteActive.value) "Server 托管 + 微信单聊核对就绪" else "微信单聊核对悬浮窗就绪",
            withMediaProjection = capture.isActive(),
        )
        val verifiedLabel = if (AgentRuntime.wechatPrimaryVerified.value) {
            "u0已核验(${AgentRuntime.wechatVerifiedId.value})"
        } else {
            "请先在主微信u0点「我」核验"
        }
        val target = settings.wechatBackfillTargetCustomer.ifBlank { "未指定客户" }
        floatingBall.show(
            title = "补收: $target",
            subtitle = verifiedLabel,
            running = false,
            showBackfillActions = true,
        )
    }

    private fun runA11ySingleChatBackfill(explicitTarget: String) {
        val settings = SettingsStore(this).load()
        WeChatIsolationController.syncSettings(settings)
        val targetCustomer = explicitTarget.trim().ifBlank { settings.wechatBackfillTargetCustomer.trim() }
        val expectedWechatId = settings.wechatCsBoundId.trim()

        scope.launch {
            val svc = AgentAccessibilityService.instance
            if (svc == null) {
                val msg = "A11Y_DISABLED: 无障碍服务未开启，无法读取微信可见节点"
                reportBackfillOutcome(msg, isError = true)
                return@launch
            }
            val (windowInput, decision) = svc.captureRawWeChatTreeForUserBackfill()
            val dedupKeys = WeChatIsolationController.engine.snapshotBackfillDedupKeys()
            val extract = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
                input = windowInput,
                targetCustomerName = targetCustomer,
                guardDecision = decision,
                expectedWechatId = expectedWechatId,
                alreadyCapturedKeys = dedupKeys,
            )
            if (!extract.ok) {
                val msg = "${extract.errorCode}: ${extract.errorReasonZh}"
                reportBackfillOutcome(msg, isError = true)
                return@launch
            }
            val (_, winId) = svc.getActiveWeChatWindowMeta()
            submitVerifiedBackfill(extract, captureConsentMode = "a11y_visible", windowId = winId)
        }
    }

    private fun runOneShotOcrBackfill(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        @Suppress("DEPRECATION")
        val projData = intent.getParcelableExtra<Intent>(EXTRA_PROJECTION_DATA)
        if (projData == null) {
            reportBackfillOutcome("MEDIA_PROJECTION_MISSING: 缺少单次屏幕采集授权句柄", isError = true)
            return
        }
        val settings = SettingsStore(this).load()
        WeChatIsolationController.syncSettings(settings)
        val ocrMode = intent.getStringExtra(OneShotOcrConsentActivity.EXTRA_OCR_MODE).orEmpty().ifBlank { "chat" }
        val targetCustomer = intent.getStringExtra(OneShotOcrConsentActivity.EXTRA_TARGET_CUSTOMER).orEmpty()
            .trim().ifBlank { settings.wechatBackfillTargetCustomer.trim() }
        val expectedWechatId = settings.wechatCsBoundId.trim()

        // Android 14+ requires FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION before getMediaProjection()
        startInForeground("单次屏幕识别(本地OCR)处理中...", withMediaProjection = true)

        scope.launch {
            try {
                val blocks = LocalScreenOcrCapture.captureSingleFrameAndRecognize(
                    context = this@AgentForegroundService,
                    resultCode = resultCode,
                    projectionData = projData,
                )
                val svc = AgentAccessibilityService.instance
                val (winTitle, winId) = svc?.getActiveWeChatWindowMeta() ?: ("" to -1)
                val pkg = AgentAccessibilityService.currentPackage.value.ifBlank { "com.tencent.mm" }

                if (ocrMode == "me_tab") {
                    val meRes = WeChatChatBackfillVerifier.verifyMeTabFromOcr(blocks, expectedWechatId)
                    if (!meRes.ok) {
                        reportBackfillOutcome("${meRes.errorCode}: ${meRes.reasonZh}", isError = true)
                        return@launch
                    }
                    val decision = WeChatIsolationController.engine.verifyPrimaryFromLocalOcr(
                        observedWechatId = meRes.observedWechatId,
                        windowId = winId,
                    )
                    WeChatIsolationController.updateRuntimeVerification(decision)
                    if (!decision.allowed) {
                        reportBackfillOutcome("${decision.errorCode}: ${decision.reasonZh}", isError = true)
                        return@launch
                    }
                    val okMsg = "OCR核验主微信(u0)成功: ${meRes.observedWechatId}，请打开客户单聊后点「OCR」补收"
                    reportBackfillOutcome(okMsg, isError = false)
                    return@launch
                }

                val decision = WeChatIsolationController.engine.checkScreenshotAllowed()
                val extract = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                    ocrBlocks = blocks,
                    targetCustomerName = targetCustomer,
                    guardDecision = decision,
                    expectedWechatId = expectedWechatId,
                    pkgHint = pkg,
                    windowTitleHint = winTitle,
                    alreadyCapturedKeys = WeChatIsolationController.engine.snapshotBackfillDedupKeys(),
                )
                if (!extract.ok) {
                    reportBackfillOutcome("${extract.errorCode}: ${extract.errorReasonZh}", isError = true)
                    return@launch
                }
                submitVerifiedBackfill(extract, captureConsentMode = "explicit_one_time_user_consent", windowId = winId)
            } catch (t: Throwable) {
                reportBackfillOutcome("OCR_FAILED: ${t.message ?: "单次识别失败"}", isError = true)
            } finally {
                // Drop elevated MediaProjection foreground type immediately once one-shot frame is disposed
                val activeSettings = SettingsStore(this@AgentForegroundService).load()
                startInForeground(
                    content = if (AgentRuntime.remoteActive.value) "Server 托管待命 (${activeSettings.deviceId})" else "微信单聊核对就绪",
                    withMediaProjection = capture.isActive(),
                )
            }
        }
    }

    private suspend fun submitVerifiedBackfill(
        extract: com.touchlink.android.wechat.ChatBackfillExtractResult,
        captureConsentMode: String,
        windowId: Int,
    ) {
        val verifiedContact = WeChatIsolationController.engine.getVerifiedContactForCustomer(extract.observedHeaderTitle)
        val payload = extract.toWirePayload(
            androidUserId = 0,
            captureConsentMode = captureConsentMode,
            windowId = windowId,
            verifiedContact = verifiedContact,
        )
        runCatching {
            wsClient.pushEventWithAck("WECHAT_CHAT_BACKFILL", payload, timeoutMs = 10_000L)
        }.onSuccess { ack ->
            if (!ack.optBoolean("ok", true)) {
                val code = ack.optString("error_code", "SERVER_REJECTED")
                val detail = ack.optString("error_detail", "服务端拒绝入库")
                reportBackfillOutcome("$code: $detail", isError = true)
                return
            }
            WeChatIsolationController.engine.recordBackfillDedupKeys(extract.inboundMessages.map { it.dedupeKey })
            val ingested = ack.optInt("ingested_count", extract.inboundMessages.size)
            val deduped = ack.optInt("deduplicated_count", 0)
            val msg = "补收成功(${extract.sourceMode}): 客户「${extract.observedHeaderTitle}」入库 $ingested 条，去重 $deduped 条，排除己方 ${extract.skippedSelfCount} 条（仅历史入库，不自动外发）"
            reportBackfillOutcome(msg, isError = false)
        }.onFailure { err ->
            reportBackfillOutcome("BACKFILL_UPLOAD_FAILED: ${err.message}", isError = true)
        }
    }

    private fun reportBackfillOutcome(msg: String, isError: Boolean) {
        AgentRuntime.setWechatBackfillStatus(msg)
        AgentRuntime.log(if (isError) "ISO" else "BKF", msg)
        val settings = SettingsStore(this).load()
        val target = settings.wechatBackfillTargetCustomer.ifBlank { "微信单聊" }
        mainHandler.post {
            floatingBall.update(
                title = "补收: $target",
                subtitle = msg.take(36),
                running = false,
                showBackfillActions = true,
            )
            updateNotif(msg.take(64))
        }
    }

    private fun startContactVerificationFromIntent(intent: Intent) {
        val settings = SettingsStore(this).load()
        WeChatIsolationController.syncSettings(settings)
        WeChatIsolationController.refreshSystemProbe(this)
        val roleRaw = intent.getStringExtra(EXTRA_VERIFY_ROLE).orEmpty().trim().lowercase()
        val role = if (roleRaw == ContactVerificationRole.MANAGER.wire) {
            ContactVerificationRole.MANAGER
        } else {
            ContactVerificationRole.CUSTOMER
        }
        val target = intent.getStringExtra(EXTRA_VERIFY_TARGET).orEmpty().trim()
        val pairingCode = intent.getStringExtra(EXTRA_VERIFY_PAIRING_CODE).orEmpty().trim()
        val res = WeChatIsolationController.engine.startContactVerificationFlow(
            role = role,
            targetDisplayName = target,
            pairingCode = pairingCode,
        )
        WeChatIsolationController.updateContactRuntimeState(res)
        startInForeground(
            content = if (AgentRuntime.remoteActive.value) "Server 托管 + 联系人核验就绪" else "微信联系人核验就绪",
            withMediaProjection = capture.isActive(),
        )
        val label = if (role == ContactVerificationRole.MANAGER) "核验经理" else "核验客户"
        floatingBall.show(
            title = if (target.isNotBlank()) "$label: $target" else label,
            subtitle = res.reasonZh.take(36),
            running = false,
            showBackfillActions = true,
        )
    }

    private fun runContactVerificationStep() {
        val settings = SettingsStore(this).load()
        WeChatIsolationController.syncSettings(settings)
        scope.launch {
            val svc = AgentAccessibilityService.instance
            if (svc == null) {
                val msg = "A11Y_DISABLED: 无障碍服务未开启，无法通过公开无障碍接口核验微信资料页"
                AgentRuntime.setWechatContactVerifyStatus(msg)
                reportVerifyOverlay(msg)
                return@launch
            }
            if (!WeChatIsolationController.engine.hasPendingContactVerification()) {
                WeChatIsolationController.engine.startContactVerificationFlow(
                    role = ContactVerificationRole.CUSTOMER,
                    targetDisplayName = settings.wechatBackfillTargetCustomer.trim(),
                )
            }
            val (windowInput, _) = svc.captureRawWeChatTreeForUserBackfill()
            val res = WeChatIsolationController.onPassiveContactVerificationStep(windowInput)
            if (res != null && res.eventPayload == null) {
                reportVerifyOverlay(
                    if (res.errorCode.isNotBlank()) "${res.errorCode}: ${res.reasonZh}" else res.reasonZh
                )
            }
        }
    }

    private fun handleContactVerificationResult(res: ContactVerificationResult) {
        val payload = res.eventPayload
        if (!res.ok || payload == null) {
            if (res.reasonZh.isNotBlank()) {
                reportVerifyOverlay(
                    if (res.errorCode.isNotBlank()) "${res.errorCode}: ${res.reasonZh}" else res.reasonZh
                )
            }
            return
        }
        scope.launch {
            runCatching {
                wsClient.pushEventWithAck("WECHAT_CONTACT_VERIFIED", payload, timeoutMs = 10_000L)
            }.onSuccess { ack ->
                if (!ack.optBoolean("ok", true)) {
                    val code = ack.optString("error_code", "SERVER_REJECTED")
                    val detail = ack.optString("error_detail", "服务端拒绝联系人核验证据")
                    val err = "$code: $detail"
                    AgentRuntime.setWechatContactVerifyStatus(err)
                    reportVerifyOverlay(err)
                    return@onSuccess
                }
                val sess = res.session
                val okMsg = "已上传设备核验证据：${sess?.displayTitle.orEmpty()} (${sess?.stableContactId.orEmpty()})"
                AgentRuntime.setWechatContactVerifyStatus(okMsg)
                AgentRuntime.log("VFY", okMsg)
                reportVerifyOverlay(okMsg)
            }.onFailure { err ->
                val errMsg = "CONTACT_VERIFY_UPLOAD_FAILED: ${err.message}"
                AgentRuntime.setWechatContactVerifyStatus(errMsg)
                AgentRuntime.log("ISO", errMsg)
                reportVerifyOverlay(errMsg)
            }
        }
    }

    private fun reportVerifyOverlay(msg: String) {
        mainHandler.post {
            floatingBall.update(
                title = "联系人核验",
                subtitle = msg.take(36),
                running = false,
                showBackfillActions = true,
            )
            updateNotif(msg.take(64))
        }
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
            AgentRuntime.log("TST", "开始本机三层混合自检 (L1 Intent -> L2 多窗口 UI 树 -> SoM)...")
            val apps = router.intentExecutor.getLaunchableApps(forceRefresh = true)
            AgentRuntime.log("TST", "L1 应用发现: 已扫描 ${apps.size} 个可启动 App")
            val openRes = router.execute(
                JSONObject().put("type", "open_app").put("package", "com.android.settings"),
                ExecPolicy(executor = "intent", fallback = "none"),
            )
            AgentRuntime.log("TST", "L1 open_app(设置): ok=${openRes.ok} (${openRes.latencyMs}ms)")
            delay(700)
            val obs = observer.collect(includeTree = true, includeScreenshot = true, maxNodes = 80, somOverlay = true, screenshotMaxDim = 1080)
            val count = obs.optInt("node_count", 0)
            val pkg = obs.optString("pkg", "")
            val hash = obs.optString("tree_hash", "")
            val som = obs.optBoolean("som_overlay", false)
            AgentRuntime.log("TST", "L2 多窗口采样: pkg=$pkg nodes=$count hash=$hash som=$som")
            delay(400)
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
        AgentRuntime.setDevicePaused(true)
        rpcDispatcher.cancelActiveWork(reason)
        wsClient.pushEvent(
            "HUMAN_STOP_TRIGGERED",
            JSONObject().put("reason", reason).put("pause_device", true),
        )
        AgentRuntime.setRunning(false, reason)
        AgentRuntime.log("AGT", "$reason（设备已暂停接单，重新点「接入 Server 托管」恢复）")
        mainHandler.post {
            if (AgentRuntime.remoteActive.value || AgentRuntime.sessionActive.value) {
                floatingBall.update("TouchLink · 已暂停", reason, running = false)
                updateNotif("已暂停 • $reason")
            } else {
                floatingBall.hide()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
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

        startInForeground("本机截屏待命中（纯净硬件兜底已就绪）", withMediaProjection = true)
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
        AgentRuntime.setStatus("本地截屏待命就绪")
        floatingBall.show("TouchLink · 灵指", "本机待命 • 轻点打开", running = false)
        AgentRuntime.log("CAP", "本地常驻截屏会话已开启")

        if (goal.isNotBlank()) {
            startLocalHybridLoop(goal)
        }
    }

    /**
     * Full L1 + L2 + L3 hybrid autonomous local agent loop powered by cloud LLM/VLM API.
     * Works with zero MediaProjection popup & zero ESP32 when AccessibilityService (API 30+) is enabled,
     * and seamlessly falls back to ESP32 HID whenever connected or in Clean-OS hardware mode.
     */
    private fun startLocalHybridLoop(goal: String) {
        loopJob?.cancel()
        val settings = SettingsStore(this).load()
        val ble = AgentRuntime.ble(this)

        AgentRuntime.clearPlanState()
        AgentRuntime.setRunning(true, "本机自主执行: $goal")
        floatingBall.show("TouchLink · 自主执行", goal, running = true)

        loopJob = scope.launch {
            val hasA11y = AgentAccessibilityService.instance != null
            val hasEsp32 = ble.state.value == BleConnState.READY
            if (!hasA11y && !hasEsp32) {
                handleEmergencyStop("请先开启 L2 无障碍服务，或连接 L3 ESP32 硬件")
                return@launch
            }
            if (!hasA11y && !capture.isActive()) {
                handleEmergencyStop("纯净硬件模式需先授权屏幕录制")
                return@launch
            }

            // Build concise installed apps hint so L1 open_app can jump straight to any target app
            val allApps = router.intentExecutor.getLaunchableApps()
            val appsHint = selectRelevantAppsHint(goal, allApps)

            AgentRuntime.log(
                "AGT",
                "启动本机混合 Agent [$goal] | 模型=${settings.model} | L2=${if (hasA11y) "ON" else "OFF"} L3=${if (hasEsp32) "ON" else "OFF"} | 已扫App=${allApps.size}"
            )

            val history = mutableListOf<String>()
            val workingMemory = mutableListOf<String>()
            var currentPlan = emptyList<String>()
            var prevHash = ""
            var stuckCount = 0
            var forceVisionNext = true // Start with SoM visual grounding on step 1 for accuracy
            delay(450)

            for (step in 1..settings.maxSteps) {
                if (!isActive) break

                val a11yNow = AgentAccessibilityService.instance != null
                val espNow = ble.state.value == BleConnState.READY

                mainHandler.post {
                    updateNotif("第 $step/${settings.maxSteps} 步：感知与规划...")
                    floatingBall.update("第 $step/${settings.maxSteps} 步", "多模态感知中...", running = true)
                }

                // Adaptive perception: capture UI tree first; attach lightweight SoM screenshot on step 1, stuck, sparse tree, or explicit request
                val preSnap = if (a11yNow) observer.collectDetailed(includeTree = true, includeScreenshot = false, maxNodes = 120) else null
                val nodeCount = preSnap?.snapshot?.nodes?.size ?: 0
                val unlabeledClickables = preSnap?.snapshot?.nodes?.count {
                    it.isInteractive() && it.text.isBlank() && it.desc.isBlank()
                } ?: 0
                val needVision = forceVisionNext || !a11yNow || stuckCount >= 1 || nodeCount < 5 || unlabeledClickables >= 5

                val obsResult = if (needVision) {
                    observer.collectDetailed(
                        includeTree = a11yNow,
                        includeScreenshot = true,
                        screenshotQuality = 78,
                        maxNodes = 120,
                        screenshotMaxDim = 1080, // Memory-friendly HD cap
                        somOverlay = a11yNow,
                    )
                } else {
                    preSnap!!
                }
                forceVisionNext = false

                if (obsResult.envelope.optBoolean("isolation_blocked", false)) {
                    val reason = obsResult.envelope.optString("block_reason")
                        .ifBlank { "微信隔离保护已阻断当前窗口采集，已停止传递至模型" }
                    handleEmergencyStop(reason)
                    return@launch
                }
                if (obsResult.screenshotBlocked) {
                    handleEmergencyStop("检测到受保护页面(FLAG_SECURE)，已交还人工接管")
                    return@launch
                }

                val curHash = obsResult.envelope.optString("tree_hash", "")
                if (step > 1 && curHash.isNotEmpty() && curHash == prevHash) {
                    stuckCount++
                } else {
                    stuckCount = 0
                }
                prevHash = curHash

                val decisionRes = llm.decideHybridAction(
                    settings = settings,
                    goal = goal,
                    obsEnvelope = obsResult.envelope,
                    screenshotBase64 = obsResult.screenshotB64,
                    somApplied = obsResult.somApplied,
                    installedAppsHint = appsHint,
                    history = history,
                    workingMemory = workingMemory,
                    currentPlan = currentPlan,
                    stuckCount = stuckCount,
                    hasA11y = a11yNow,
                    hasEsp32 = espNow,
                    stepNo = step,
                )

                val dec = decisionRes.getOrElse { err ->
                    AgentRuntime.log("LLM", "云端模型调用失败: ${err.message}")
                    handleEmergencyStop("模型调用失败：${err.message?.take(40)}")
                    return@launch
                }

                if (dec.plan.isNotEmpty()) currentPlan = dec.plan
                if (dec.memoryNote.isNotBlank() && dec.memoryNote !in workingMemory) {
                    workingMemory.add(dec.memoryNote)
                    AgentRuntime.log("MEM", dec.memoryNote)
                }
                if (dec.reflection.isNotBlank()) {
                    AgentRuntime.log("RFL", dec.reflection)
                }
                AgentRuntime.setPlanAndThought(currentPlan, dec.thought)
                AgentRuntime.log("LLM", "Step $step [${dec.decision}/${dec.executor}] ${dec.thought}")
                mainHandler.post {
                    updateNotif("第 $step 步：${dec.thought.take(28)}")
                    floatingBall.update("第 $step/${settings.maxSteps} 步", dec.thought, running = true)
                }

                when (dec.decision) {
                    "done" -> {
                        val msg = dec.finalAnswer.ifBlank { dec.thought }.ifBlank { "目标已达成" }
                        handleEmergencyStop("已完成：$msg")
                        return@launch
                    }
                    "human_intervention" -> {
                        handleEmergencyStop("需人工接管：${dec.thought}")
                        return@launch
                    }
                    "fail" -> {
                        handleEmergencyStop("任务中止：${dec.thought}")
                        return@launch
                    }
                    "observe_vision" -> {
                        forceVisionNext = true
                        history.add("Step $step: 申请 SoM 视觉截屏 (${dec.thought})")
                        delay(200)
                        continue
                    }
                    else -> {
                        val actionObj = dec.action
                        if (actionObj == null) {
                            forceVisionNext = true
                            history.add("Step $step: 未返回可执行动作，转为视觉重试")
                            continue
                        }
                        // Escalate to ESP32 automatically if stuck >= 2 and hardware is connected
                        val chosenExec = if (stuckCount >= 2 && espNow && dec.executor == "auto") {
                            "esp32"
                        } else if (!a11yNow && espNow) {
                            "esp32"
                        } else {
                            dec.executor
                        }
                        val localHumanize = HumanizeMode.fromString(settings.humanizeMode)
                        val policy = ExecPolicy(
                            executor = chosenExec,
                            fallback = if (espNow) "esp32" else "none",
                            humanize = localHumanize,
                            verifyChange = true,
                            verifyWaitMs = 320L,
                            settleWaitMs = 950L,
                        )
                        val execRes = router.execute(actionObj, policy)
                        val actType = actionObj.optString("type", "unknown")
                        val fbTag = if (!execRes.fallbackReason.isNullOrBlank()) " fb=${execRes.fallbackReason}" else ""
                        AgentRuntime.log("ACT", "${execRes.executorActual.uppercase()} $actType ok=${execRes.ok}$fbTag (${execRes.latencyMs}ms)")
                        history.add(
                            "Step $step: [$actType via ${execRes.executorActual} ok=${execRes.ok}$fbTag] ${dec.thought}" +
                                if (dec.expectedOutcome.isNotBlank()) " -> 预期:${dec.expectedOutcome}" else ""
                        )
                        if (!execRes.ok) {
                            forceVisionNext = true
                        }
                        val paceBase = settings.stepDelayMs.coerceIn(250L, 3000L)
                        val paceDelay = if (localHumanize == HumanizeMode.OFF) {
                            paceBase
                        } else {
                            Humanizer.gaussianLong(paceBase.toDouble(), paceBase * 0.25, 350L, 3600L)
                        }
                        delay(paceDelay)
                    }
                }
            }
            handleEmergencyStop("达到最大步数 (${settings.maxSteps})")
        }
    }

    private fun selectRelevantAppsHint(goal: String, allApps: List<com.touchlink.android.exec.InstalledAppInfo>): String {
        if (allApps.isEmpty()) return ""
        val priorityPkgs = setOf(
            "com.tencent.mm",
            "com.ss.android.ugc.aweme",
            "com.android.settings",
            "com.taobao.taobao",
            "com.eg.android.AlipayGphone",
            "com.autonavi.minimap",
            "com.sankuai.meituan",
            "com.xingin.xhs",
            "com.jingdong.app.mall",
            "com.sina.weibo",
            "tv.danmaku.bili",
            "com.alibaba.android.rimet",
            "com.ss.android.lark",
        )
        val matched = allApps.filter { app ->
            goal.contains(app.label, ignoreCase = true) ||
                app.label.length >= 2 && goal.contains(app.label.take(2), ignoreCase = true)
        }
        val common = allApps.filter { it.packageName in priorityPkgs }
        val combined = (matched + common + allApps).distinctBy { it.packageName }.take(28)
        return combined.joinToString(", ") { "${it.label}=${it.packageName}" }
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

    private fun hasBluetoothConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun startInForeground(content: String, withMediaProjection: Boolean) {
        val notif = buildNotification(content)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // On Android 14/15 (API 34/35): use SPECIAL_USE instead of DATA_SYNC (avoids 6h timeout crash),
                // and only add CONNECTED_DEVICE when Bluetooth permission is actually granted!
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                if (hasBluetoothConnectPermission()) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                }
                if (withMediaProjection) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
                startForeground(NOTIF_ID, notif, type)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                if (hasBluetoothConnectPermission()) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                }
                if (withMediaProjection) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
                startForeground(NOTIF_ID, notif, type)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (t: Throwable) {
            AgentRuntime.log("FGS", "startForeground 异常 (${t.javaClass.simpleName}): ${t.message}")
            runCatching { startForeground(NOTIF_ID, notif) }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        AgentRuntime.log("FGS", "收到系统前台服务超时回调 (type=$fgsType)，优雅退出")
        closeFullSession("系统前台服务配额超时，已安全断开")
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
        WeChatIsolationController.setNotificationForwarder(null)
        wsClient.stop("service destroyed")
        floatingBall.hide()
        capture.stop()
        AgentRuntime.setRemoteActive(false)
        AgentRuntime.setSessionActive(false)
        scope.cancel()
        super.onDestroy()
    }
}
