package com.touchlink.android.exec

import com.touchlink.android.agent.AgentRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

class BatchRunner(
    private val router: HybridActionRouter,
    private val observer: ObservationCollector,
) {
    suspend fun executeBatch(params: JSONObject): JSONObject {
        val t0 = System.currentTimeMillis()
        val stepsArr = params.optJSONArray("steps") ?: JSONArray()
        val stopOnError = params.optBoolean("stop_on_error", true)
        val burst = params.optBoolean("burst", false)
        val returnFinalObserve = params.optBoolean("return_final_observe", true)
        val includeScreenshot = params.optBoolean("include_screenshot", false)
        val somOverlay = params.optBoolean("som_overlay", false)
        val fuseOcr = params.optBoolean("fuse_ocr", false)
        val maxNodes = params.optInt("max_nodes", 140)
        val basePolicy = ExecPolicy.fromJson(params.optJSONObject("policy"))
        val defaultPolicy = if (burst) {
            // Fast-action burst for transient UI controls: skip per-step safety-net dumps & verification waits
            basePolicy.copy(
                safetyNet = false,
                verifyChange = false,
                settleWaitMs = 200L,
                jitterMinMs = 80L,
                jitterMaxMs = 140L,
            )
        } else {
            basePolicy
        }

        var dispatched = false
        var unverified = false
        val stepResults = JSONArray()
        var allOk = true
        var lastActualExecutor = "none"
        var lastFallbackReason: String? = null
        var lastErrorCode: String? = null
        var lastErrorDetail: String? = null

        for (i in 0 until stepsArr.length()) {
            currentCoroutineContext().ensureActive()
            val stepObj = stepsArr.optJSONObject(i) ?: continue
            val actionObj = stepObj.optJSONObject("action") ?: stepObj
            val requestedPolicy = if (stepObj.has("policy")) {
                ExecPolicy.fromJson(stepObj.optJSONObject("policy"))
            } else {
                defaultPolicy
            }
            // An approval can only travel in a one-action RPC. Per-step options cannot grant one.
            val stepPolicy = requestedPolicy.copy(
                approvalTreeHash = defaultPolicy.approvalTreeHash?.takeIf { stepsArr.length() == 1 },
                blockedPackages = requestedPolicy.blockedPackages + defaultPolicy.blockedPackages,
                safetyMode = maxOf(requestedPolicy.safetyMode, defaultPolicy.safetyMode),
            )
            val onFail = stepObj.optString("on_fail", if (stopOnError) "abort" else "continue").lowercase()
            val waitAfterMs = stepObj.optLong("wait_after_ms", 0L).coerceIn(0L, 10_000L)

            val res = try {
                router.execute(actionObj, stepPolicy)
            } catch (ce: CancellationException) {
                router.esp32Executor.emergencyStop()
                throw ce
            }

            lastActualExecutor = res.executorActual
            if (!res.fallbackReason.isNullOrBlank()) {
                lastFallbackReason = res.fallbackReason
            }
            if (!res.ok) {
                lastErrorCode = res.errorCode
                lastErrorDetail = res.detail
            }

            dispatched = dispatched || res.effectiveDeliveryState() != ExecResult.DELIVERY_NOT_DISPATCHED
            unverified = unverified || res.effectiveDeliveryState() == ExecResult.DELIVERY_DISPATCHED_UNVERIFIED
            stepResults.put(
                res.toJson().apply {
                    put("index", i)
                    put("type", actionObj.optString("type", ""))
                }
            )

            if (!res.ok) {
                allOk = false
                AgentRuntime.log("BAT", "Batch 第 ${i + 1} 步失败: ${res.errorCode ?: "ERROR"}")
                if (res.effectiveRetryDisposition() == ExecResult.RETRY_UNSAFE || res.errorCode == "SAFETY_GATE_BLOCKED" || res.errorCode == "TEXT_DROP_STOPPED" ||
                    res.errorCode == "TEXT_EDIT_UNVERIFIED" || ActionIsolationGuard.isBlockedResult(res) || onFail == "abort"
                ) break
            } else if (waitAfterMs > 0) {
                delay(waitAfterMs)
            }
        }

        val observation = if (returnFinalObserve) {
            observer.collect(
                includeTree = true,
                includeScreenshot = includeScreenshot,
                maxNodes = maxNodes,
                somOverlay = somOverlay,
                fuseOcr = fuseOcr,
            )
        } else {
            null
        }

        return JSONObject().apply {
            put("ok", allOk)
            put("delivery_state", when {
                !dispatched -> ExecResult.DELIVERY_NOT_DISPATCHED
                unverified || !allOk -> ExecResult.DELIVERY_DISPATCHED_UNVERIFIED
                else -> ExecResult.DELIVERY_DISPATCHED_VERIFIED
            })
            put("retry_disposition", if (dispatched) ExecResult.RETRY_UNSAFE else ExecResult.RETRY_SAFE)
            put("executed_steps", stepResults.length())
            put("total_steps", stepsArr.length())
            put("executor_actual", lastActualExecutor)
            if (!lastFallbackReason.isNullOrBlank()) put("fallback_reason", lastFallbackReason)
            if (!lastErrorCode.isNullOrBlank()) put("error_code", lastErrorCode)
            if (!lastErrorDetail.isNullOrBlank()) put("detail", lastErrorDetail)
            put("latency_ms", System.currentTimeMillis() - t0)
            put("steps", stepResults)
            if (observation != null) put("observation", observation)
        }
    }
}
