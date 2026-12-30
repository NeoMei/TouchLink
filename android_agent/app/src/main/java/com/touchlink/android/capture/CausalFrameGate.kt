package com.touchlink.android.capture

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide monotonic causal timestamp gate linking every mutating UI action ACK
 * (L1 Intent, L2 A11y gesture, L3 ESP32 BLE HID, verified OCR tap) to subsequent frame capture.
 *
 * Ensures the next observation does not mistakenly feed a pre-action cached MediaProjection frame
 * back to the cloud brain, while keeping hard isolation invalidation separate from causal freshness.
 */
object CausalFrameGate {
    const val DEFAULT_SETTLE_FLOOR_MS = 100L
    const val ESP32_SETTLE_FLOOR_MS = 120L

    val MUTATING_ACTION_TYPES = setOf(
        "click_node",
        "long_click_node",
        "double_tap",
        "set_text",
        "set_checked",
        "scroll_node",
        "tap_coord",
        "swipe_coord",
        "drag",
        "pinch",
        "rotate",
        "press_key",
        "global_action",
        "open_app",
        "open_uri",
        "tap",
    )

    private val minFreshFrameMs = AtomicLong(0L)
    private val lastActionAckMs = AtomicLong(0L)
    private val listeners = CopyOnWriteArrayList<(Long) -> Unit>()

    fun isMutatingAction(type: String): Boolean {
        val clean = type.trim().lowercase()
        return clean in MUTATING_ACTION_TYPES || clean.startsWith("esp_")
    }

    fun settleFloorForExecutor(executorActual: String): Long =
        if (executorActual.trim().lowercase() == "esp32") ESP32_SETTLE_FLOOR_MS else DEFAULT_SETTLE_FLOOR_MS

    fun recordMutatingActionAck(
        ackMs: Long = System.currentTimeMillis(),
        settleFloorMs: Long = DEFAULT_SETTLE_FLOOR_MS,
    ): Long {
        if (ackMs <= 0L) return minFreshFrameMs.get()
        lastActionAckMs.accumulateAndGet(ackMs) { cur, next -> maxOf(cur, next) }
        val cutoff = ackMs + settleFloorMs.coerceAtLeast(0L)
        val updated = minFreshFrameMs.accumulateAndGet(cutoff) { cur, next -> maxOf(cur, next) }
        for (listener in listeners) {
            runCatching { listener(updated) }
        }
        return updated
    }

    fun minRequiredFrameTimeMs(): Long = minFreshFrameMs.get()

    fun lastMutatingActionAckMs(): Long = lastActionAckMs.get()

    fun registerListener(listener: (Long) -> Unit) {
        listeners.addIfAbsent(listener)
        val current = minFreshFrameMs.get()
        if (current > 0L) {
            runCatching { listener(current) }
        }
    }

    fun unregisterListener(listener: (Long) -> Unit) {
        listeners.remove(listener)
    }

    internal fun resetForTest() {
        minFreshFrameMs.set(0L)
        lastActionAckMs.set(0L)
        listeners.clear()
    }
}
