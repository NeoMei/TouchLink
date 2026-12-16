package com.touchlink.android.exec

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.BleConnState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class Esp32Executor(private val context: Context) {

    fun isReady(): Boolean = AgentRuntime.ble(context).state.value == BleConnState.READY

    suspend fun ensureReady(): Boolean {
        val ble = AgentRuntime.ble(context)
        if (ble.state.value == BleConnState.READY) return true
        if (ble.state.value == BleConnState.DISCONNECTED) {
            ble.connectOrScan()
        }
        repeat(12) {
            delay(200)
            if (ble.state.value == BleConnState.READY) return true
        }
        return false
    }

    /** Transforms logical viewport 0..1000 coordinates into physical panel 0..1000 HID digitizer coordinates. */
    private fun mapForRotation(x: Int, y: Int): Pair<Int, Int> {
        val rot = AgentAccessibilityService.instance?.getDisplayRotationDegrees() ?: 0
        val cx = x.coerceIn(0, 1000)
        val cy = y.coerceIn(0, 1000)
        return when (rot) {
            90 -> cy to (1000 - cx)
            180 -> (1000 - cx) to (1000 - cy)
            270 -> (1000 - cy) to cx
            else -> cx to cy
        }
    }

    private fun parseAckOk(ack: String?): Boolean {
        if (ack.isNullOrBlank()) return false
        return runCatching {
            val obj = JSONObject(ack)
            obj.optBoolean("ok", true)
        }.getOrElse { !ack.contains("\"ok\":false") }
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
                val (jx, jy) = if (overrideCenter != null) rawX to rawY else jitterPt(rawX, rawY)
                val (x, y) = mapForRotation(jx, jy)
                val cmd = JSONObject().put("cmd", "tap_abs").put("x", x).put("y", y).toString()
                val ack = ble.sendCommandAndWait(cmd)
                val ok = parseAckOk(ack)
                AgentRuntime.log("L3", "ESP32 tap($x,$y) ok=$ok")
                ExecResult(ok, "esp32", fallbackReason, "esp_tap($x,$y)", System.currentTimeMillis() - t0, jx to jy)
            }
            "esp_double_tap", "double_tap" -> {
                val (jx, jy) = jitterPt(overrideCenter?.first ?: action.optInt("x", 500), overrideCenter?.second ?: action.optInt("y", 500))
                val (x, y) = mapForRotation(jx, jy)
                val cmd = JSONObject().put("cmd", "double_tap").put("x", x).put("y", y).toString()
                val ack = ble.sendCommandAndWait(cmd)
                val ok = parseAckOk(ack)
                ExecResult(ok, "esp32", fallbackReason, "esp_double_tap($x,$y)", System.currentTimeMillis() - t0, jx to jy)
            }
            "esp_long_press", "long_click_node" -> {
                val (jx, jy) = jitterPt(overrideCenter?.first ?: action.optInt("x", 500), overrideCenter?.second ?: action.optInt("y", 500))
                val (x, y) = mapForRotation(jx, jy)
                val rawMs = action.optInt("ms", 680).coerceIn(300, 2000)
                val ms = if (humanize == HumanizeMode.OFF) rawMs else Humanizer.gaussianInt(rawMs.toDouble(), 70.0, 480, 1400)
                val cmd = JSONObject().put("cmd", "long_press").put("x", x).put("y", y).put("ms", ms).toString()
                val ack = ble.sendCommandAndWait(cmd, timeoutMs = ms + 2000L)
                val ok = parseAckOk(ack)
                ExecResult(ok, "esp32", fallbackReason, "esp_long_press($x,$y)", System.currentTimeMillis() - t0, jx to jy)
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
                val reqMs = action.optLong("ms", defaultMs)
                val precise = action.optBoolean("precise", false)

                // Try unified minimum-jerk touch_stream if it fits within MTU; fallback cleanly to firmware swipe
                val pts = Humanizer.synthesizeSwipeTrajectory(
                    rx1, ry1, rx2, ry2, reqMs, humanize, segments = 8, preciseEndStop = precise,
                )
                val ptsJson = JSONArray()
                var prevT = 0L
                for (pt in pts) {
                    val dt = (pt.tMs - prevT).coerceAtLeast(0L)
                    prevT = pt.tMs
                    val (mx, my) = mapForRotation(pt.x, pt.y)
                    ptsJson.put(JSONArray().put(dt).put(mx).put(my).put(if (pt.down) 1 else 0))
                }
                val streamCmd = JSONObject().put("cmd", "touch_stream").put("pts", ptsJson).toString()
                var ack: String? = null
                var ok = false
                if (streamCmd.toByteArray(Charsets.UTF_8).size <= ble.maxPayloadBytes() - 12) {
                    ack = ble.sendCommandAndWait(streamCmd, timeoutMs = prevT + 2200L)
                    ok = parseAckOk(ack)
                }
                if (!ok) {
                    val prof = Humanizer.buildSwipeProfile(rx1, ry1, rx2, ry2, reqMs, humanize)
                    val (mx1, my1) = mapForRotation(prof.x1, prof.y1)
                    val (mx2, my2) = mapForRotation(prof.x2, prof.y2)
                    val cmd = JSONObject()
                        .put("cmd", "swipe")
                        .put("x1", mx1)
                        .put("y1", my1)
                        .put("x2", mx2)
                        .put("y2", my2)
                        .put("ms", prof.durationMs.toInt().coerceIn(120, 1800))
                        .toString()
                    ack = ble.sendCommandAndWait(cmd, timeoutMs = prof.durationMs + 2200L)
                    ok = parseAckOk(ack)
                }
                AgentRuntime.log("L3", "ESP32 ${if (type == "drag") "drag" else "swipe"} ok=$ok")
                ExecResult(ok, "esp32", fallbackReason, "esp_$type", System.currentTimeMillis() - t0)
            }
            "esp_scroll" -> {
                val v = action.optInt("v", -3)
                val cmd = JSONObject().put("cmd", "scroll").put("v", v).toString()
                val ack = ble.sendCommandAndWait(cmd)
                val ok = parseAckOk(ack)
                ExecResult(ok, "esp32", fallbackReason, "esp_scroll($v)", System.currentTimeMillis() - t0)
            }
            "esp_pinch", "pinch" -> {
                val rawCx = action.optInt("cx", action.optInt("x", 500))
                val rawCy = action.optInt("cy", action.optInt("y", 500))
                val (cx, cy) = mapForRotation(rawCx, rawCy)
                val dir = if (action.optString("direction", action.optString("dir", "in")).lowercase() == "out") "out" else "in"
                val rawMs = action.optInt("ms", 400).coerceIn(150, 2000)
                val ms = if (humanize == HumanizeMode.OFF) rawMs else Humanizer.gaussianInt(rawMs.toDouble(), 55.0, 240, 820)
                val cmd = JSONObject()
                    .put("cmd", "pinch")
                    .put("cx", cx)
                    .put("cy", cy)
                    .put("dir", dir)
                    .put("r1", action.optInt("r1", 80))
                    .put("r2", action.optInt("r2", 280))
                    .put("ms", ms)
                    .put("angle", action.optInt("angle", 45))
                    .toString()
                val ack = ble.sendCommandAndWait(cmd, timeoutMs = ms + 2200L)
                val ok = parseAckOk(ack)
                AgentRuntime.log("L3", "ESP32 pinch($dir, $cx,$cy, ${ms}ms) ok=$ok")
                ExecResult(ok, "esp32", fallbackReason, "esp_pinch($dir)", System.currentTimeMillis() - t0)
            }
            "esp_rotate", "rotate" -> {
                val rawCx = action.optInt("cx", action.optInt("x", 500))
                val rawCy = action.optInt("cy", action.optInt("y", 500))
                val (cx, cy) = mapForRotation(rawCx, rawCy)
                val r = action.optInt("r", 180).coerceIn(60, 340)
                val deg = action.optInt("deg", 90).coerceIn(-360, 360)
                val ms = action.optInt("ms", 450).coerceIn(180, 2000)
                val cmd = JSONObject()
                    .put("cmd", "rotate")
                    .put("cx", cx)
                    .put("cy", cy)
                    .put("r", r)
                    .put("deg", deg)
                    .put("ms", ms)
                    .toString()
                val ack = ble.sendCommandAndWait(cmd, timeoutMs = ms + 2200L)
                val ok = parseAckOk(ack)
                AgentRuntime.log("L3", "ESP32 rotate(${deg}deg, $cx,$cy, ${ms}ms) ok=$ok")
                ExecResult(ok, "esp32", fallbackReason, "esp_rotate($deg)", System.currentTimeMillis() - t0)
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
                    val clipOk = try {
                        withContext(Dispatchers.Main) {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val clip = ClipData.newPlainText("touchlink", text)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                clip.description.extras = PersistableBundle().apply {
                                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                                }
                            }
                            cm.setPrimaryClip(clip)
                        }
                        true
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        false
                    }

                    if (clipOk) {
                        delay(Humanizer.keyCadenceDelayMs(humanize))
                        val pasteCmd = JSONObject().put("cmd", "key").put("mod", 1).put("code", 25).toString()
                        val pasteAck = ble.sendCommandAndWait(pasteCmd)
                        // Best-effort clipboard hygiene after paste
                        delay(80L)
                        try {
                            withContext(Dispatchers.Main) {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                    cm.clearPrimaryClip()
                                } else {
                                    cm.setPrimaryClip(ClipData.newPlainText("touchlink", ""))
                                }
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                        }
                        pasteAck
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
                val ok = parseAckOk(ack)
                AgentRuntime.log("L3", "ESP32 paste_text(len=${text.length}, clear=$clearFirst) ok=$ok")
                ExecResult(ok, "esp32", fallbackReason, "esp_paste(len=${text.length})", System.currentTimeMillis() - t0)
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
        AgentRuntime.ble(context).sendEmergencyStopWithRetry()
    }
}
