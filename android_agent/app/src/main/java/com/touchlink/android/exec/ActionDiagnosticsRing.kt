package com.touchlink.android.exec

import org.json.JSONArray
import org.json.JSONObject

data class ActionDiagnosticEntry(
    val tsMs: Long,
    val actionType: String,
    val executorActual: String,
    val ok: Boolean,
    val deliveryState: String,
    val retryDisposition: String,
    val errorCode: String,
    val fallbackReason: String,
    val detail: String,
    val latencyMs: Long,
    val frameAgeMs: Long = -1L,
    val targetCoord: Pair<Int, Int>? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ts_ms", tsMs)
        put("action_type", actionType)
        put("executor_actual", executorActual)
        put("ok", ok)
        put("delivery_state", deliveryState)
        put("retry_disposition", retryDisposition)
        if (errorCode.isNotBlank()) put("error_code", errorCode)
        if (fallbackReason.isNotBlank()) put("fallback_reason", fallbackReason)
        if (detail.isNotBlank()) put("detail", detail)
        put("latency_ms", latencyMs)
        if (frameAgeMs >= 0L) put("frame_age_ms", frameAgeMs)
        if (targetCoord != null) {
            put("x", targetCoord.first)
            put("y", targetCoord.second)
        }
    }
}

/**
 * Bounded in-memory ring storing the last 20 sanitized action diagnostics for fast on-device
 * troubleshooting. Never records raw typed text, passwords, or OTP codes.
 */
class ActionDiagnosticsRing(
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    companion object {
        const val DEFAULT_CAPACITY = 20
        val global = ActionDiagnosticsRing(DEFAULT_CAPACITY)

        // Free-form executor details can contain arbitrary screen labels, URIs or IME text.
        // Keep only a numeric step marker and the presence of an input field.
        fun sanitizeDetail(raw: String): String {
            val step = Regex("""^step=([0-9]{1,4})\b""").find(raw.take(12))?.value.orEmpty()
            val marker = if (raw.contains("text=", ignoreCase = true)) "text=***" else ""
            return "$step $marker".trim()
        }
    }

    init { require(capacity in 1..DEFAULT_CAPACITY) }

    private val lock = Any()
    private val ring = ArrayDeque<ActionDiagnosticEntry>(capacity + 1)

    fun record(
        actionType: String,
        result: ExecResult,
        tsMs: Long = System.currentTimeMillis(),
        frameAgeMs: Long = -1L,
    ) {
        val entry = ActionDiagnosticEntry(
            tsMs = tsMs,
            actionType = actionType.trim().lowercase().take(40),
            executorActual = result.executorActual.trim().take(32),
            ok = result.ok,
            deliveryState = result.effectiveDeliveryState(),
            retryDisposition = result.effectiveRetryDisposition(),
            errorCode = result.errorCode.orEmpty().trim().take(48),
            fallbackReason = result.fallbackReason.orEmpty().trim().take(48),
            detail = sanitizeDetail(result.detail),
            latencyMs = result.latencyMs.coerceAtLeast(0L),
            frameAgeMs = frameAgeMs,
            targetCoord = result.resolvedCenterNorm,
        )
        synchronized(lock) {
            if (ring.size >= capacity) {
                ring.removeFirst()
            }
            ring.addLast(entry)
        }
    }

    fun snapshot(): List<ActionDiagnosticEntry> = synchronized(lock) {
        ring.toList()
    }

    fun toJsonPayload(): JSONObject {
        val items = snapshot()
        val arr = JSONArray().apply { items.forEach { put(it.toJson()) } }
        return JSONObject()
            .put("ok", true)
            .put("capacity", capacity)
            .put("count", items.size)
            .put("entries", arr)
    }

    fun clear() {
        synchronized(lock) {
            ring.clear()
        }
    }
}
