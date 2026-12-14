package com.touchlink.android.exec

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.BleConnState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.random.Random

class Esp32Executor(private val context: Context) {

    fun isReady(): Boolean = AgentRuntime.ble(context).state.value == BleConnState.READY

    suspend fun ensureReady(): Boolean {
        val ble = AgentRuntime.ble(context)
        if (ble.state.value == BleConnState.READY) return true
        ble.connectOrScan()
        repeat(10) {
            delay(200)
            if (ble.state.value == BleConnState.READY) return true
        }
        return false
    }

    suspend fun execute(
        action: JSONObject,
        overrideCenter: Pair<Int, Int>? = null,
        fallbackReason: String? = null,
        addHumanOffset: Boolean = true,
    ): ExecResult {
        val t0 = System.currentTimeMillis()
        if (!ensureReady()) {
            return ExecResult(
                ok = false,
                executorActual = "esp32",
                fallbackReason = fallbackReason,
                detail = "ESP32 BLE not connected",
                latencyMs = System.currentTimeMillis() - t0,
            )
        }

        val ble = AgentRuntime.ble(context)
        val type = action.optString("type", "").lowercase()

        fun jitterCoord(v: Int): Int {
            val delta = if (addHumanOffset) Random.nextInt(-2, 3) else 0
            return (v + delta).coerceIn(0, 1000)
        }

        return when (type) {
            "esp_tap", "tap_coord", "click_node" -> {
                val rawX = overrideCenter?.first ?: action.optInt("x", 500)
                val rawY = overrideCenter?.second ?: action.optInt("y", 500)
                val x = jitterCoord(rawX)
                val y = jitterCoord(rawY)
                val cmd = JSONObject().put("cmd", "tap_abs").put("x", x).put("y", y).toString()
                val ack = ble.sendCommandAndWait(cmd)
                val ok = ack != null && !ack.contains("\"ok\":false")
                AgentRuntime.log("L3", "ESP32 tap($x,$y) ok=$ok")
                ExecResult(ok, "esp32", fallbackReason, "esp_tap($x,$y)", System.currentTimeMillis() - t0, x to y)
            }
            "esp_double_tap" -> {
                val x = jitterCoord(overrideCenter?.first ?: action.optInt("x", 500))
                val y = jitterCoord(overrideCenter?.second ?: action.optInt("y", 500))
                val cmd = JSONObject().put("cmd", "double_tap").put("x", x).put("y", y).toString()
                val ack = ble.sendCommandAndWait(cmd)
                val ok = ack != null && !ack.contains("\"ok\":false")
                ExecResult(ok, "esp32", fallbackReason, "esp_double_tap($x,$y)", System.currentTimeMillis() - t0, x to y)
            }
            "esp_long_press", "long_click_node" -> {
                val x = jitterCoord(overrideCenter?.first ?: action.optInt("x", 500))
                val y = jitterCoord(overrideCenter?.second ?: action.optInt("y", 500))
                val ms = action.optInt("ms", 650).coerceIn(300, 2000)
                val cmd = JSONObject().put("cmd", "long_press").put("x", x).put("y", y).put("ms", ms).toString()
                val ack = ble.sendCommandAndWait(cmd, timeoutMs = ms + 2000L)
                val ok = ack != null && !ack.contains("\"ok\":false")
                ExecResult(ok, "esp32", fallbackReason, "esp_long_press($x,$y)", System.currentTimeMillis() - t0, x to y)
            }
            "esp_swipe", "swipe_coord", "scroll_node" -> {
                val (x1, y1, x2, y2) = if (type == "scroll_node") {
                    when (action.optString("direction", "down").lowercase()) {
                        "up" -> listOf(500, 300, 500, 760)
                        "left" -> listOf(820, 500, 180, 500)
                        "right" -> listOf(180, 500, 820, 500)
                        else -> listOf(500, 760, 500, 300)
                    }
                } else {
                    listOf(
                        action.optInt("x1", 500),
                        action.optInt("y1", 760),
                        action.optInt("x2", 500),
                        action.optInt("y2", 260),
                    )
                }
                val ms = action.optInt("ms", 280).coerceIn(100, 1500)
                val cmd = JSONObject()
                    .put("cmd", "swipe")
                    .put("x1", x1.coerceIn(0, 1000))
                    .put("y1", y1.coerceIn(0, 1000))
                    .put("x2", x2.coerceIn(0, 1000))
                    .put("y2", y2.coerceIn(0, 1000))
                    .put("ms", ms)
                    .toString()
                val ack = ble.sendCommandAndWait(cmd, timeoutMs = ms + 2000L)
                val ok = ack != null && !ack.contains("\"ok\":false")
                AgentRuntime.log("L3", "ESP32 swipe($x1,$y1->$x2,$y2) ok=$ok")
                ExecResult(ok, "esp32", fallbackReason, "esp_swipe", System.currentTimeMillis() - t0)
            }
            "esp_scroll" -> {
                val v = action.optInt("v", -3)
                val cmd = JSONObject().put("cmd", "scroll").put("v", v).toString()
                val ack = ble.sendCommandAndWait(cmd)
                val ok = ack != null && !ack.contains("\"ok\":false")
                ExecResult(ok, "esp32", fallbackReason, "esp_scroll($v)", System.currentTimeMillis() - t0)
            }
            "esp_paste_text", "set_text" -> {
                if (overrideCenter != null) {
                    val tapCmd = JSONObject()
                        .put("cmd", "tap_abs")
                        .put("x", jitterCoord(overrideCenter.first))
                        .put("y", jitterCoord(overrideCenter.second))
                        .toString()
                    ble.sendCommandAndWait(tapCmd)
                    delay(180)
                }
                val text = action.optString("text", "")
                val submit = action.optBoolean("submit", false)
                withContext(Dispatchers.Main) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("touchlink", text))
                }
                delay(120)
                val pasteCmd = JSONObject().put("cmd", "key").put("mod", 1).put("code", 25).toString()
                val ack = ble.sendCommandAndWait(pasteCmd)
                if (submit) {
                    delay(150)
                    val enterCmd = JSONObject().put("cmd", "key").put("mod", 0).put("code", 40).toString()
                    ble.sendCommandAndWait(enterCmd)
                }
                val ok = ack != null && !ack.contains("\"ok\":false")
                AgentRuntime.log("L3", "ESP32 paste_text(${text.take(12)}) ok=$ok")
                ExecResult(ok, "esp32", fallbackReason, "esp_paste(${text.take(12)})", System.currentTimeMillis() - t0)
            }
            "esp_text" -> {
                val s = action.optString("text", action.optString("s", ""))
                val cmd = JSONObject().put("cmd", "text").put("s", s).toString()
                val ack = ble.sendCommandAndWait(cmd, timeoutMs = 4000L)
                val ok = ack != null && !ack.contains("\"ok\":false")
                ExecResult(ok, "esp32", fallbackReason, "esp_text(${s.take(12)})", System.currentTimeMillis() - t0)
            }
            "esp_key" -> {
                val mod = action.optInt("mod", 0)
                val code = action.optInt("code", 0)
                val cmd = JSONObject().put("cmd", "key").put("mod", mod).put("code", code).toString()
                val ack = ble.sendCommandAndWait(cmd)
                val ok = ack != null && !ack.contains("\"ok\":false")
                ExecResult(ok, "esp32", fallbackReason, "esp_key($mod,$code)", System.currentTimeMillis() - t0)
            }
            "esp_media", "global_action" -> {
                val act = action.optString("act", "back")
                val cmd = JSONObject().put("cmd", "media").put("act", act).toString()
                val ack = ble.sendCommandAndWait(cmd)
                val ok = ack != null && !ack.contains("\"ok\":false")
                ExecResult(ok, "esp32", fallbackReason, "esp_media($act)", System.currentTimeMillis() - t0)
            }
            else -> ExecResult(
                ok = false,
                executorActual = "esp32",
                fallbackReason = fallbackReason,
                detail = "Unsupported ESP32 action: $type",
                latencyMs = System.currentTimeMillis() - t0,
            )
        }
    }

    fun emergencyStop() {
        AgentRuntime.ble(context).sendCommand("stop")
    }
}
