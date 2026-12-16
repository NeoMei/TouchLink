package com.touchlink.android.exec

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.BleConnState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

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
        humanize: HumanizeMode = HumanizeMode.NATURAL,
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

        fun jitterPt(rx: Int, ry: Int): Pair<Int, Int> =
            Humanizer.jitterCoord(rx, ry, humanize, maxRadius = 6)

        return when (type) {
            "esp_tap", "tap_coord", "click_node" -> {
                val rawX = overrideCenter?.first ?: action.optInt("x", 500)
                val rawY = overrideCenter?.second ?: action.optInt("y", 500)
                val (x, y) = if (overrideCenter != null) rawX to rawY else jitterPt(rawX, rawY)
                val cmd = JSONObject().put("cmd", "tap_abs").put("x", x).put("y", y).toString()
                val ack = ble.sendCommandAndWait(cmd)
                val ok = ack != null && !ack.contains("\"ok\":false")
                AgentRuntime.log("L3", "ESP32 tap($x,$y) ok=$ok")
                ExecResult(ok, "esp32", fallbackReason, "esp_tap($x,$y)", System.currentTimeMillis() - t0, x to y)
            }
            "esp_double_tap", "double_tap" -> {
                val (x, y) = jitterPt(overrideCenter?.first ?: action.optInt("x", 500), overrideCenter?.second ?: action.optInt("y", 500))
                val cmd = JSONObject().put("cmd", "double_tap").put("x", x).put("y", y).toString()
                val ack = ble.sendCommandAndWait(cmd)
                val ok = ack != null && !ack.contains("\"ok\":false")
                ExecResult(ok, "esp32", fallbackReason, "esp_double_tap($x,$y)", System.currentTimeMillis() - t0, x to y)
            }
            "esp_long_press", "long_click_node" -> {
                val (x, y) = jitterPt(overrideCenter?.first ?: action.optInt("x", 500), overrideCenter?.second ?: action.optInt("y", 500))
                val rawMs = action.optInt("ms", 680).coerceIn(300, 2000)
                val ms = if (humanize == HumanizeMode.OFF) rawMs else Humanizer.gaussianInt(rawMs.toDouble(), 70.0, 480, 1400)
                val cmd = JSONObject().put("cmd", "long_press").put("x", x).put("y", y).put("ms", ms).toString()
                val ack = ble.sendCommandAndWait(cmd, timeoutMs = ms + 2000L)
                val ok = ack != null && !ack.contains("\"ok\":false")
                ExecResult(ok, "esp32", fallbackReason, "esp_long_press($x,$y)", System.currentTimeMillis() - t0, x to y)
            }
            "esp_swipe", "swipe_coord", "scroll_node", "drag" -> {
                val (rx1, ry1, rx2, ry2) = if (type == "scroll_node") {
                    when (action.optString("direction", "down").lowercase()) {
                        "up" -> listOf(510, 310, 495, 750)
                        "left" -> listOf(810, 510, 190, 495)
                        "right" -> listOf(190, 510, 810, 495)
                        else -> listOf(515, 755, 495, 305)
                    }
                } else {
                    listOf(
                        action.optInt("x1", 500),
                        action.optInt("y1", 760),
                        action.optInt("x2", 500),
                        action.optInt("y2", 260),
                    )
                }
                val defaultMs = if (type == "drag") 650L else 380L
                val prof = Humanizer.buildSwipeProfile(rx1, ry1, rx2, ry2, action.optLong("ms", defaultMs), humanize)
                val cmd = JSONObject()
                    .put("cmd", "swipe")
                    .put("x1", prof.x1)
                    .put("y1", prof.y1)
                    .put("x2", prof.x2)
                    .put("y2", prof.y2)
                    .put("ms", prof.durationMs.toInt().coerceIn(120, 1800))
                    .toString()
                val ack = ble.sendCommandAndWait(cmd, timeoutMs = prof.durationMs + 2200L)
                val ok = ack != null && !ack.contains("\"ok\":false")
                AgentRuntime.log("L3", "ESP32 ${if (type == "drag") "drag" else "swipe"}(${prof.x1},${prof.y1}->${prof.x2},${prof.y2}, ${prof.durationMs}ms) ok=$ok")
                ExecResult(ok, "esp32", fallbackReason, "esp_$type", System.currentTimeMillis() - t0)
            }
            "esp_scroll" -> {
                val v = action.optInt("v", -3)
                val cmd = JSONObject().put("cmd", "scroll").put("v", v).toString()
                val ack = ble.sendCommandAndWait(cmd)
                val ok = ack != null && !ack.contains("\"ok\":false")
                ExecResult(ok, "esp32", fallbackReason, "esp_scroll($v)", System.currentTimeMillis() - t0)
            }
            "esp_paste_text", "set_text" -> {
                val focusX = overrideCenter?.first ?: if (action.has("x")) action.optInt("x") else null
                val focusY = overrideCenter?.second ?: if (action.has("y")) action.optInt("y") else null
                if (focusX != null && focusY != null) {
                    val (fx, fy) = jitterPt(focusX, focusY)
                    val a11ySvc = AgentAccessibilityService.instance
                    if (type == "set_text" && humanize != HumanizeMode.STEALTH && a11ySvc != null) {
                        // Pixel-exact humanized A11y tap to focus input box before ESP32 HID keyboard paste
                        val (sx, sy) = Humanizer.tapMicroSlipPx(humanize)
                        a11ySvc.dispatchNormTap(fx, fy, Humanizer.tapDwellMs(humanize), sx, sy)
                    } else {
                        val tapCmd = JSONObject()
                            .put("cmd", "tap_abs")
                            .put("x", fx)
                            .put("y", fy)
                            .toString()
                        ble.sendCommandAndWait(tapCmd)
                    }
                    delay(Humanizer.focusToPasteDelayMs(humanize))
                }
                val text = action.optString("text", "")
                val clearFirst = action.optBoolean("clear_first", false)
                val submit = action.optBoolean("submit", false)
                val isPureAscii = text.all { it.code in 32..126 }

                if (clearFirst) {
                    ble.sendCommandAndWait(JSONObject().put("cmd", "key").put("mod", 1).put("code", 4).toString())
                    delay(Humanizer.keyCadenceDelayMs(humanize))
                    ble.sendCommandAndWait(JSONObject().put("cmd", "key").put("mod", 0).put("code", 42).toString())
                    delay(Humanizer.keyCadenceDelayMs(humanize))
                }

                val ack: String? = if (isPureAscii && text.length <= 48 && (action.optBoolean("direct_type", false) || humanize == HumanizeMode.STEALTH)) {
                    ble.sendCommandAndWait(JSONObject().put("cmd", "text").put("s", text).toString(), timeoutMs = 6000L)
                } else {
                    val clipOk = runCatching {
                        withContext(Dispatchers.Main) {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("touchlink", text))
                        }
                        true
                    }.getOrDefault(false)

                    if (clipOk) {
                        delay(Humanizer.keyCadenceDelayMs(humanize))
                        val pasteCmd = JSONObject().put("cmd", "key").put("mod", 1).put("code", 25).toString()
                        ble.sendCommandAndWait(pasteCmd)
                    } else if (isPureAscii && text.length <= 64) {
                        ble.sendCommandAndWait(JSONObject().put("cmd", "text").put("s", text).toString(), timeoutMs = 6000L)
                    } else {
                        null
                    }
                }

                if (submit) {
                    delay(Humanizer.keyCadenceDelayMs(humanize) + 90L)
                    val enterCmd = JSONObject().put("cmd", "key").put("mod", 0).put("code", 40).toString()
                    ble.sendCommandAndWait(enterCmd)
                }
                val ok = ack != null && !ack.contains("\"ok\":false")
                AgentRuntime.log("L3", "ESP32 paste_text(${text.take(12)}, clear=$clearFirst) ok=$ok")
                ExecResult(ok, "esp32", fallbackReason, "esp_paste(${text.take(12)})", System.currentTimeMillis() - t0)
            }
            "esp_text" -> {
                val s = action.optString("text", action.optString("s", ""))
                val cmd = JSONObject().put("cmd", "text").put("s", s).toString()
                val ack = ble.sendCommandAndWait(cmd, timeoutMs = 6000L)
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
            "press_key" -> {
                val key = action.optString("key", "enter").lowercase()
                val cmd = when (key) {
                    "enter", "search", "done" -> JSONObject().put("cmd", "key").put("mod", 0).put("code", 40).toString()
                    "backspace", "delete" -> JSONObject().put("cmd", "key").put("mod", 0).put("code", 42).toString()
                    "escape", "hide_keyboard" -> JSONObject().put("cmd", "key").put("mod", 0).put("code", 41).toString()
                    "back" -> JSONObject().put("cmd", "media").put("act", "back").toString()
                    "home" -> JSONObject().put("cmd", "media").put("act", "home").toString()
                    else -> JSONObject().put("cmd", "key").put("mod", 0).put("code", 40).toString()
                }
                val ack = ble.sendCommandAndWait(cmd)
                val ok = ack != null && !ack.contains("\"ok\":false")
                ExecResult(ok, "esp32", fallbackReason, "esp_press_key($key)", System.currentTimeMillis() - t0)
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
