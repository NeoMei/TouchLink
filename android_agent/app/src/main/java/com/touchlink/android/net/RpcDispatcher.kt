package com.touchlink.android.net

import android.content.Context
import android.os.Build
import com.touchlink.android.BuildConfig
import com.touchlink.android.wechat.DispatchJournal
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.capture.ScreenCaptureManager
import com.touchlink.android.exec.BatchRunner
import com.touchlink.android.exec.CollectedObservation
import com.touchlink.android.exec.ExecPolicy
import com.touchlink.android.exec.HybridActionRouter
import com.touchlink.android.exec.ListReader
import com.touchlink.android.exec.ObservationCollector
import com.touchlink.android.exec.formatObserveTreeDiagnostic
import com.touchlink.android.wechat.OBSERVE_PURPOSE_UNREAD_RECONCILE
import com.touchlink.android.wechat.OBSERVE_PURPOSE_VERIFIED_SEND_CHAT
import com.touchlink.android.wechat.UnreadReconcileBindingEpoch
import com.touchlink.android.wechat.WeChatIsolationController
import com.touchlink.android.wechat.WeChatPrivateChatPreparer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/**
 * Monotonic generation fence guarding device execution against late-arriving RPCs from
 * cancelled tasks, emergency stops, or superseded leases.
 */
internal class GenerationFence {
    private val lock = Any()
    private var activeGenerationId: Long = 0L
    private var stoppedGenerationFloor: Long = 0L

    fun onStop(incomingGenerationId: Long = 0L): Long = synchronized(lock) {
        val bumped = maxOf(stoppedGenerationFloor, activeGenerationId, incomingGenerationId)
        stoppedGenerationFloor = bumped
        if (incomingGenerationId > activeGenerationId) {
            activeGenerationId = incomingGenerationId
        }
        bumped
    }

    fun checkAndAccept(incomingGenerationId: Long): Boolean = synchronized(lock) {
        if (incomingGenerationId <= 0L) return true
        if (incomingGenerationId <= stoppedGenerationFloor || incomingGenerationId < activeGenerationId) {
            return false
        }
        activeGenerationId = incomingGenerationId
        true
    }

    fun stopTask(generation: Long) = synchronized(lock) {
        if (generation > 0L) stoppedGenerationFloor = maxOf(stoppedGenerationFloor, generation)
    }

    fun snapshot(): Pair<Long, Long> = synchronized(lock) {
        activeGenerationId to stoppedGenerationFloor
    }
}

class RpcDispatcher(
    private val context: Context,
    private val scope: CoroutineScope,
    private val router: HybridActionRouter,
    private val batchRunner: BatchRunner,
    private val observer: ObservationCollector,
    private val screenCapture: ScreenCaptureManager,
    private val onTaskUiUpdate: (title: String, subtitle: String, running: Boolean) -> Unit,
) {
    companion object {
        private val DEFAULT_PROBE_PACKAGES = listOf(
            "com.tencent.mm",
            "com.ss.android.ugc.aweme",
            "com.android.settings",
            "com.taobao.taobao",
            "com.eg.android.AlipayGphone",
        )
        private const val MAX_IDEMPOTENCY_ENTRIES = 64
    }

    private val execMutex = Mutex()
    internal val generationFence = GenerationFence()
    private val listReader = ListReader(router, observer)
    private val cacheLock = Any()
    private val stepResultCache = object : LinkedHashMap<String, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > MAX_IDEMPOTENCY_ENTRIES
        }
    }

    @Volatile
    private var activeExecJob: Job? = null

    private val inFlightMutatingCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val lastMutatingAtMs = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var activeExecTaskId: String? = null

    @Volatile
    private var privateChatPreparer: WeChatPrivateChatPreparer? = null

    @Volatile
    private var esp32PinyinHandler: (suspend (String, JSONObject) -> JSONObject)? = null

    fun setPrivateChatPreparer(preparer: WeChatPrivateChatPreparer?) {
        privateChatPreparer = preparer
    }

    fun setEsp32PinyinHandler(handler: (suspend (String, JSONObject) -> JSONObject)?) {
        esp32PinyinHandler = handler
    }

    @Volatile
    private var loginPromptOwner: Any? = null

    @Synchronized
    internal fun reserveLoginPrompt(owner: Any): Boolean {
        if (isBusyOrRecentlyActive() || execMutex.isLocked) return false
        loginPromptOwner = owner
        return true
    }

    @Synchronized
    internal fun releaseLoginPrompt(owner: Any) {
        if (loginPromptOwner === owner) loginPromptOwner = null
    }

    // Own the same lock used by RPC mutations. Pending RPCs take priority over a local trial.
    internal suspend fun tryLocalTrial(action: suspend () -> Unit): Boolean {
        if (isBusyOrRecentlyActive() || !execMutex.tryLock()) return false
        try {
            if (isBusyOrRecentlyActive()) return false
            action()
            return true
        } finally {
            execMutex.unlock()
        }
    }

    fun isBusy(): Boolean = loginPromptOwner != null || activeExecJob?.isActive == true || inFlightMutatingCount.get() > 0 ||
        com.touchlink.android.wechat.WeChatAttachmentSender.busy()

    fun isBusyOrRecentlyActive(cooldownMs: Long = 5_500L): Boolean {
        if (isBusy()) return true
        val last = lastMutatingAtMs.get()
        return last > 0L && (System.currentTimeMillis() - last) in 0 until cooldownMs
    }

    @Synchronized
    fun cancelActiveWork(
        reason: String,
        onlyForTaskId: String? = null,
        incomingGenerationId: Long = 0L,
    ) {
        val currentTid = activeExecTaskId
        if (!onlyForTaskId.isNullOrBlank() && currentTid != onlyForTaskId) {
            if (currentTid == null && activeExecJob == null) generationFence.stopTask(incomingGenerationId)
            AgentRuntime.log("RPC", "忽略过期任务取消 ($onlyForTaskId != $currentTid)")
            return
        }
        generationFence.onStop(incomingGenerationId)
        activeExecJob?.cancel(CancellationException(reason))
        activeExecJob = null
        activeExecTaskId = null
        router.esp32Executor.emergencyStop()
        AgentRuntime.setActiveTask(null)
        AgentRuntime.setStatus(reason)
        onTaskUiUpdate("TouchLink · 灵指 · 在线", reason, false)
    }

    private fun idempotencyKey(method: String, params: JSONObject): String? {
        if (method != "action.exec" && method != "action.batch" && method != "action.read_list") return null
        val tid = params.optString("task_id", "").trim()
        val sid = params.optInt("step_id", -1)
        if (tid.isEmpty() || sid <= 0) return null
        return "$tid:$sid:$method"
    }

    @Synchronized
    fun dispatchAsync(
        reqId: String?,
        method: String,
        params: JSONObject,
        sendReply: (JSONObject) -> Unit,
    ) {
        if (method == "task.cancel" || method == "emergency.stop") {
            com.touchlink.android.wechat.WeChatAttachmentSender.interrupt()
            val reason = params.optString("reason", "服务端下发取消")
            val incomingGen = params.optLong("generation_id", 0L)
            val targetTid = if (method == "task.cancel") params.optString("task_id", "").ifBlank { null } else null
            cancelActiveWork(reason, onlyForTaskId = targetTid, incomingGenerationId = incomingGen)
            if (reqId != null) {
                sendReply(rpcSuccess(reqId, JSONObject().put("ok", true).put("reason", reason)))
            }
            return
        }

        if (loginPromptOwner != null) {
            if (reqId != null) sendReply(rpcError(reqId, -32012, "BUSY: local login verification"))
            return
        }

        val incomingGenId = params.optLong("generation_id", 0L)
        val isFencedAction = method == "action.exec" || method == "action.batch" || method == "action.read_list"
        // Fast idempotency hit: if server retried the same (task_id, step_id) after a brief reconnect, return cached result!
        val idemKey = idempotencyKey(method, params)
        if (idemKey != null) {
            val cached = synchronized(cacheLock) { stepResultCache[idemKey] }
            if (cached != null) {
                AgentRuntime.log("RPC", "命中幂等缓存 $idemKey，跳过重复执行")
                if (reqId != null) {
                    sendReply(rpcSuccess(reqId, JSONObject(cached)))
                }
                return
            }
        }

        val isSerializedExec = method == "action.exec" ||
            method == "action.batch" ||
            method == "action.read_list" ||
            method == "wechat.preparePrivateChat" ||
            method == DispatchJournal.TEXT || method == DispatchJournal.ATTACHMENT ||
            method == "wechat.attachment" ||
            method == "wechat.verifiedSendReply" ||
            method == "wechat.esp32PinyinDraft" ||
            method == "wechat.esp32PinyinApproveSend" ||
            method == "wechat.esp32PinyinCancel"
        val pickerBusy = method != DispatchJournal.ATTACHMENT && method != "wechat.attachment" && com.touchlink.android.wechat.WeChatAttachmentSender.busy()
        if (isSerializedExec && (activeExecJob?.isActive == true || pickerBusy)) {
            AgentRuntime.log("RPC", "拒绝并发 $method：已有动作正在执行")
            if (reqId != null) {
                if (method == DispatchJournal.TEXT || method == DispatchJournal.ATTACHMENT ||
                    method == "wechat.attachment" || method == "wechat.preparePrivateChat" || method == "wechat.verifiedSendReply" || method.startsWith("wechat.esp32Pinyin")) {
                    sendReply(rpcSuccess(reqId, JSONObject().put("ok", false).put("error_code", "BUSY")))
                } else {
                    sendReply(rpcError(reqId, -32012, "BUSY: another action is already in flight"))
                }
            }
            return
        }

        if (isFencedAction && incomingGenId > 0L && !generationFence.checkAndAccept(incomingGenId)) {
            val (curGen, stopFloor) = generationFence.snapshot()
            AgentRuntime.log("RPC", "[STALE_GENERATION] 拒收过期代际 $method (gen=$incomingGenId, active=$curGen, stopFloor=$stopFloor)")
            if (reqId != null) {
                val rejected = com.touchlink.android.exec.ExecResult(
                    ok = false,
                    executorActual = "rpc_fence",
                    fallbackReason = "stale_generation",
                    errorCode = "STALE_GENERATION",
                    detail = "Rejected stale generation_id=$incomingGenId (active=$curGen, stopped_floor=$stopFloor)",
                    deliveryState = com.touchlink.android.exec.ExecResult.DELIVERY_NOT_DISPATCHED,
                    retryDisposition = com.touchlink.android.exec.ExecResult.RETRY_SAFE,
                )
                sendReply(rpcSuccess(reqId, rejected.toJson()))
            }
            return
        }

        // env.reset MUST abort any leftover execution job first
        if (method == "env.reset") {
            activeExecJob?.cancel(CancellationException("Interrupted by env.reset"))
            activeExecJob = null
            activeExecTaskId = null
        }

        val job = scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
            val taskId = params.optString("task_id", "").ifBlank { null }
            val deadlineMs = params.optLong("deadline_ms", 0L).coerceIn(0L, 180_000L)
            val isMutating = method in setOf(
                "observe.snapshot",
                "action.exec",
                "action.batch",
                "action.read_list",
                "env.reset",
                "wechat.preparePrivateChat",
                "wechat.verifiedSendReply", "wechat.attachment", DispatchJournal.TEXT, DispatchJournal.ATTACHMENT,
                "wechat.esp32PinyinDraft",
                "wechat.esp32PinyinApproveSend",
                "wechat.esp32PinyinCancel",
            )
            if (isMutating) {
                inFlightMutatingCount.incrementAndGet()
                lastMutatingAtMs.set(System.currentTimeMillis())
            }

            suspend fun runHandler(): JSONObject {
                if (taskId != null) {
                    AgentRuntime.setActiveTask(taskId)
                }
                return when (method) {
                    "device.capabilities" -> handleCapabilities(params)
                    "device.diagnostics" -> handleDiagnostics(params)
                    "device.list_apps" -> handleListApps(params)
                    "observe.snapshot" -> handleObserve(params)
                    "action.exec" -> handleExec(params)
                    "action.batch" -> handleBatch(params)
                    "action.read_list" -> handleReadList(params)
                    "env.reset" -> handleEnvReset(params)
                    DispatchJournal.LOOKUP -> handleEsp32PinyinRpc(method, params)
                    "wechat.preparePrivateChat" -> handlePreparePrivateChat(params)
                    "wechat.verifiedSendReply", "wechat.attachment", DispatchJournal.TEXT, DispatchJournal.ATTACHMENT,
                    "wechat.esp32PinyinDraft",
                    "wechat.esp32PinyinApproveSend",
                    "wechat.esp32PinyinCancel",
                    -> handleEsp32PinyinRpc(method, params)
                    else -> throw IllegalArgumentException("METHOD_NOT_FOUND:$method")
                }
            }

            try {
                val result = if (isMutating) {
                    execMutex.withLock {
                        if (deadlineMs > 0L) withTimeout(deadlineMs) { runHandler() } else runHandler()
                    }
                } else {
                    runHandler()
                }

                if (idemKey != null) {
                    synchronized(cacheLock) {
                        stepResultCache[idemKey] = result.toString()
                    }
                }
                if (reqId != null) {
                    sendReply(rpcSuccess(reqId, result))
                }
            } catch (te: TimeoutCancellationException) {
                if (isFencedAction) generationFence.stopTask(incomingGenId)
                if (isSerializedExec) router.esp32Executor.emergencyStop()
                AgentRuntime.log("RPC", "$method 超时 (${deadlineMs}ms)")
                if (reqId != null) {
                    if (method == "wechat.preparePrivateChat") {
                        sendReply(rpcSuccess(reqId, JSONObject().put("ok", false).put("error_code", "PREPARE_TIMEOUT")))
                    } else {
                        sendReply(rpcError(reqId, -32008, "Step deadline exceeded (${deadlineMs}ms)"))
                    }
                }
            } catch (ce: CancellationException) {
                router.esp32Executor.emergencyStop()
                if (reqId != null) {
                    sendReply(rpcError(reqId, -32001, "Cancelled: ${ce.message ?: "aborted"}"))
                }
            } catch (iae: IllegalArgumentException) {
                if (iae.message?.startsWith("METHOD_NOT_FOUND:") == true) {
                    if (reqId != null) {
                        sendReply(rpcError(reqId, -32601, "Method not found: $method"))
                    }
                } else {
                    AgentRuntime.log("RPC", "$method 参数异常: ${iae.message}")
                    if (reqId != null) {
                        sendReply(rpcError(reqId, -32602, iae.message ?: "Invalid params"))
                    }
                }
            } catch (t: Throwable) {
                AgentRuntime.log("RPC", "$method 异常: ${t::class.simpleName}")
                if (reqId != null) {
                    if (method == "wechat.preparePrivateChat") {
                        sendReply(rpcSuccess(reqId, JSONObject().put("ok", false).put("error_code", "PREPARE_FAILED")))
                    } else {
                        sendReply(rpcError(reqId, -32000, t.message ?: "Execution failed"))
                    }
                }
            } finally {
                if (isMutating) {
                    lastMutatingAtMs.set(System.currentTimeMillis())
                    inFlightMutatingCount.decrementAndGet()
                }
                if (isSerializedExec) {
                    val ownJob = coroutineContext[Job]
                    synchronized(this@RpcDispatcher) {
                        if (activeExecJob === ownJob) {
                            activeExecJob = null
                            activeExecTaskId = null
                            AgentRuntime.setActiveTask(null)
                            onTaskUiUpdate("TouchLink · 灵指 · 在线", "等待 Server 下发任务", false)
                        }
                    }
                }
                if (method == "env.reset") {
                    AgentRuntime.setActiveTask(null)
                    onTaskUiUpdate("TouchLink · 灵指 · 在线", "等待 Server 下发任务", false)
                }
            }
        }

        if (isSerializedExec) {
            activeExecTaskId = params.optString("task_id", "").ifBlank { null }
            activeExecJob = job
        }
        job.start()
    }

    private fun handleDiagnostics(params: JSONObject): JSONObject {
        if (params.optBoolean("clear", false)) {
            com.touchlink.android.exec.ActionDiagnosticsRing.global.clear()
        }
        return com.touchlink.android.exec.ActionDiagnosticsRing.global.toJsonPayload()
    }

    private fun handleCapabilities(params: JSONObject): JSONObject {
        val probeArr = params.optJSONArray("probe_packages")
        val toProbe = if (probeArr != null && probeArr.length() > 0) {
            List(probeArr.length()) { i -> probeArr.optString(i, "") }.filter { it.isNotBlank() }
        } else {
            DEFAULT_PROBE_PACKAGES
        }
        val installed = toProbe.filter { router.intentExecutor.isPackageInstalled(it) }
        val a11yOn = AgentAccessibilityService.connected.value
        val caps = AgentRuntime.currentCapabilities(context, screenCapture.isActive())
        val wechatReport = WeChatIsolationController.evaluateCapabilities(context, a11yOn)
        return JSONObject().apply {
            put("capabilities", JSONArray(caps))
            put("installed_packages", JSONArray(installed))
            put("android_api", Build.VERSION.SDK_INT)
            put("model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            put("foreground_pkg", AgentAccessibilityService.currentPackage.value)
            put("wechat_isolation", wechatReport.toStatusJson())
        }
    }

    private fun handleListApps(params: JSONObject): JSONObject {
        val query = params.optString("query", "").trim()
        val limit = params.optInt("limit", 150).coerceIn(10, 400)
        val apps = router.intentExecutor.getLaunchableApps(forceRefresh = params.optBoolean("refresh", false))
        val filtered = if (query.isNotEmpty()) {
            apps.filter { it.label.contains(query, ignoreCase = true) || it.packageName.contains(query, ignoreCase = true) }
        } else {
            apps
        }
        val arr = JSONArray()
        for (app in filtered.take(limit)) {
            arr.put(JSONObject().put("package", app.packageName).put("label", app.label))
        }
        return JSONObject().put("ok", true).put("count", arr.length()).put("apps", arr)
    }

    internal suspend fun handleObserve(params: JSONObject): JSONObject {
        val includeTree = params.optBoolean("include_tree", true)
        val includeScreenshot = params.optBoolean("include_screenshot", false)
        val somOverlay = params.optBoolean("som_overlay", false)
        val fuseOcr = params.optBoolean("fuse_ocr", false)
        val cropArr = params.optJSONArray("crop_box")
        val cropBox = if (cropArr != null && cropArr.length() == 4) {
            intArrayOf(
                cropArr.optInt(0, 0),
                cropArr.optInt(1, 0),
                cropArr.optInt(2, 1000),
                cropArr.optInt(3, 1000),
            )
        } else {
            null
        }
        val quality = params.optInt("screenshot_quality", 84)
        val maxDim = params.optInt("screenshot_max_dim", 1440).coerceIn(480, 2400)
        val maxNodes = params.optInt("max_nodes", 140)
        val maskPwd = params.optBoolean("mask_passwords", true)
        val rootNodeId = if (params.has("root_node_id") && !params.isNull("root_node_id")) {
            params.optInt("root_node_id", 0).takeIf { it > 0 }
        } else {
            null
        }
        val rootSnapshotId = params.optString("root_snapshot_id", params.optString("snapshot_id", "")).ifBlank { null }
        val rawPurpose = params.optString("purpose", "").trim()
        val purpose = if (rawPurpose.isEmpty() &&
            (params.optBoolean("require_verified_stable_contact", false) ||
                params.optString("expected_stable_contact_id", "").trim().isNotEmpty())
        ) {
            OBSERVE_PURPOSE_VERIFIED_SEND_CHAT
        } else {
            rawPurpose
        }
        val preCaptureEpoch = if (includeTree && purpose == OBSERVE_PURPOSE_UNREAD_RECONCILE) {
            AgentRuntime.captureUnreadReconcileBindingEpoch()
        } else {
            null
        }
        val obs = observer.collectDetailedForPurpose(
            includeTree = includeTree,
            includeScreenshot = includeScreenshot,
            screenshotQuality = quality,
            maxNodes = maxNodes,
            maskPasswords = maskPwd,
            screenshotMaxDim = maxDim,
            somOverlay = somOverlay,
            purpose = purpose,
            expectedBindingEpoch = preCaptureEpoch,
            fuseOcr = fuseOcr,
            cropBox = cropBox,
            rootNodeId = rootNodeId,
            rootSnapshotId = rootSnapshotId,
        )
        recordUnreadReconcileIfRequested(params, obs, includeTree, expectedBindingEpoch = preCaptureEpoch)
        return buildObserveRpcResult(obs, includeTree, purpose = purpose)
    }

    internal fun recordUnreadReconcileIfRequested(
        params: JSONObject,
        obs: CollectedObservation,
        includeTree: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        expectedBindingEpoch: UnreadReconcileBindingEpoch? = null,
    ): Boolean {
        return AgentRuntime.recordUnreadReconcileObservation(
            purpose = params.optString("purpose", ""),
            includeTree = includeTree,
            hasA11y = obs.hasA11y,
            obs = obs,
            nowMs = nowMs,
            expectedBindingEpoch = expectedBindingEpoch,
        )
    }

    internal fun buildObserveRpcResult(
        obs: CollectedObservation,
        includeTree: Boolean,
        debugEnabled: Boolean = BuildConfig.DEBUG,
        purpose: String = "",
    ): JSONObject {
        val result = JSONObject().put("ok", true).put("observation", obs.envelope)
        if (debugEnabled && includeTree) {
            val rpcCount = result.optJSONObject("observation")?.optJSONArray("nodes")?.length() ?: 0
            if (purpose.trim() == OBSERVE_PURPOSE_UNREAD_RECONCILE) {
                val o = result.optJSONObject("observation")
                AgentRuntime.log("OBS_DIAG", "OBS_RPC purpose_reconcile=true rpc_n=$rpcCount node_count=${o?.optInt("node_count")} pkg=${o?.optString("pkg")} src=${o?.optString("wechat_window_source")} wxid=${o?.optString("logged_in_wechat_id")}")
            }
            val diag = resolveObserveRpcDiagnostic(
                obs = obs,
                includeTree = includeTree,
                rpcNodeCount = rpcCount,
                debugEnabled = true,
            )
            if (!diag.isNullOrBlank()) {
                AgentRuntime.log("OBS_DIAG", diag)
            }
        }
        if (debugEnabled &&
            (purpose.trim() == OBSERVE_PURPOSE_UNREAD_RECONCILE || obs.cacheRereadDiag?.purposeReconcile == true) &&
            obs.cacheRereadDiagnostic.isNotBlank()
        ) {
            AgentRuntime.log("OBS_CACHE", obs.cacheRereadDiagnostic)
        }
        return result
    }

    internal fun resolveObserveRpcDiagnostic(
        obs: CollectedObservation,
        includeTree: Boolean,
        rpcNodeCount: Int,
        debugEnabled: Boolean = BuildConfig.DEBUG,
    ): String? {
        if (!debugEnabled || !includeTree || rpcNodeCount != 0) return null
        val envCount = obs.envelope.optJSONArray("nodes")?.length() ?: 0
        if (obs.debugDiagnostic.isNotBlank() && envCount == rpcNodeCount) {
            return obs.debugDiagnostic
        }
        return formatObserveTreeDiagnostic(
            stats = obs.treeDiagStats,
            includeTree = true,
            bridgeNull = obs.bridgeNull || (obs.snapshot == null && obs.treeDiagStats == null),
            guardAllowed = obs.treeDiagStats?.guardAllowed ?: !obs.envelope.optBoolean("isolation_blocked", false),
            postGuardAllowed = obs.treeDiagStats?.postGuardAllowed ?: !obs.envelope.optBoolean("isolation_blocked", false),
            guardStrippedNodes = obs.treeDiagStats?.guardStrippedNodes ?: false,
            envelopeNodeCount = envCount,
            rpcNodeCount = rpcNodeCount,
            debugEnabled = true,
        )
    }

    private suspend fun handleExec(params: JSONObject): JSONObject {
        val actionObj = params.optJSONObject("action") ?: params
        val policy = ExecPolicy.fromJson(params.optJSONObject("policy") ?: params)
        val returnObserve = params.optBoolean("return_observe", true)
        val includeScreenshot = params.optBoolean("include_screenshot", false)
        val somOverlay = params.optBoolean("som_overlay", false)
        val fuseOcr = params.optBoolean("fuse_ocr", false)
        val cropArr = params.optJSONArray("crop_box")
        val cropBox = if (cropArr != null && cropArr.length() == 4) {
            intArrayOf(
                cropArr.optInt(0, 0),
                cropArr.optInt(1, 0),
                cropArr.optInt(2, 1000),
                cropArr.optInt(3, 1000),
            )
        } else {
            null
        }
        val quality = params.optInt("screenshot_quality", 78)
        val maxDim = params.optInt("screenshot_max_dim", 1080).coerceIn(480, 2400)
        val maxNodes = params.optInt("max_nodes", 140)

        val actType = actionObj.optString("type", "unknown")
        if (actType.equals("read_list", ignoreCase = true)) {
            val listParams = JSONObject(actionObj.toString())
            listParams.put("policy", params.optJSONObject("policy") ?: params)
            if (params.has("return_observe")) listParams.put("return_observe", returnObserve)
            return handleReadList(listParams)
        }
        AgentRuntime.setStatus("远程执行: $actType")
        onTaskUiUpdate("远程任务执行中", "动作: $actType", true)

        val res = router.execute(actionObj, policy)
        val out = res.toJson()
        if (returnObserve) {
            val explicitPurpose = params.optString("purpose", actionObj.optString("purpose", "")).trim()
            val useVerifiedSendOcr = explicitPurpose == OBSERVE_PURPOSE_VERIFIED_SEND_CHAT ||
                actionObj.optBoolean("require_verified_stable_contact", false)
            if (useVerifiedSendOcr) {
                val obs = observer.collectDetailedForPurpose(
                    includeTree = true,
                    includeScreenshot = includeScreenshot,
                    screenshotQuality = quality,
                    maxNodes = maxNodes,
                    screenshotMaxDim = maxDim,
                    somOverlay = somOverlay,
                    purpose = OBSERVE_PURPOSE_VERIFIED_SEND_CHAT,
                )
                out.put("observation", obs.envelope)
            } else {
                val obs = observer.collect(
                    includeTree = true,
                    includeScreenshot = includeScreenshot,
                    screenshotQuality = quality,
                    maxNodes = maxNodes,
                    screenshotMaxDim = maxDim,
                    somOverlay = somOverlay,
                    fuseOcr = fuseOcr,
                )
                out.put("observation", obs)
            }
        }
        return out
    }

    private suspend fun handleBatch(params: JSONObject): JSONObject {
        val count = params.optJSONArray("steps")?.length() ?: 0
        AgentRuntime.setStatus("执行端侧宏 ($count 步)")
        onTaskUiUpdate("远程宏执行中", "共 $count 步", true)
        return batchRunner.executeBatch(params)
    }

    private suspend fun handleReadList(params: JSONObject): JSONObject {
        val maxScrolls = params.optInt("max_scrolls", 5)
        AgentRuntime.setStatus("多页列表采集中 ($maxScrolls 页)")
        onTaskUiUpdate("长列表自动翻页采集中", "上限 $maxScrolls 页", true)
        return listReader.readList(params)
    }

    private suspend fun handleEnvReset(params: JSONObject): JSONObject {
        val goHome = params.optBoolean("go_home", true)
        val clearClipboard = params.optBoolean("clear_clipboard", true)
        val releaseBle = params.optBoolean("release_ble", true)

        if (releaseBle) {
            router.esp32Executor.emergencyStop()
        }
        if (clearClipboard) {
            router.intentExecutor.execute(JSONObject().put("type", "clipboard_set").put("text", ""))
        }
        if (goHome) {
            router.execute(
                JSONObject().put("type", "global_action").put("act", "home"),
                ExecPolicy(executor = "auto", fallback = "esp32", verifyChange = false),
            )
        }
        AgentRuntime.log("RST", "已完成跨任务环境清理")
        return JSONObject().put("ok", true)
    }

    private suspend fun handlePreparePrivateChat(params: JSONObject): JSONObject {
        val preparer = privateChatPreparer
            ?: return JSONObject().put("ok", false).put("error_code", "UNSUPPORTED")
        return preparer.prepare(params).toJson()
    }

    private suspend fun handleEsp32PinyinRpc(method: String, params: JSONObject): JSONObject {
        val handler = esp32PinyinHandler
            ?: return JSONObject().put("ok", false).put("error_code", "UNSUPPORTED")
        return handler(method, params)
    }

    private fun rpcSuccess(id: String, result: JSONObject): JSONObject = JSONObject().apply {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", result)
    }

    private fun rpcError(id: String, code: Int, message: String): JSONObject = JSONObject().apply {
        put("jsonrpc", "2.0")
        put("id", id)
        put(
            "error",
            JSONObject()
                .put("code", code)
                .put("message", message)
        )
    }
}
