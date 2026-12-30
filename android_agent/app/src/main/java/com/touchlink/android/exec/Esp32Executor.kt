package com.touchlink.android.exec

import android.content.Context
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.BleConnState
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

internal interface Esp32Bridge {
    fun isReady(): Boolean
    fun isDisconnected(): Boolean
    fun connectOrScan()
    fun maxPayloadBytes(): Int
    suspend fun sendCommandAndWait(cmd: String, timeoutMs: Long = 2500L): String?
    fun sendEmergencyStopWithRetry()
    fun getDisplayRotationDegrees(): Int
    fun hasA11yService(): Boolean
    fun checkHardwareTextTarget(requireInputConnection: Boolean): String? = null
    suspend fun dispatchA11yNormTap(normX: Int, normY: Int, durationMs: Long, slipPxX: Float, slipPxY: Float): Boolean
    val pasteClipboard: PasteClipboard
}

private class DefaultEsp32Bridge(private val context: Context) : Esp32Bridge {
    override fun isReady(): Boolean = AgentRuntime.ble(context).state.value == BleConnState.READY

    override fun isDisconnected(): Boolean = AgentRuntime.ble(context).state.value == BleConnState.DISCONNECTED

    override fun connectOrScan() {
        AgentRuntime.ble(context).connectOrScan()
    }

    override fun maxPayloadBytes(): Int = AgentRuntime.ble(context).maxPayloadBytes()

    override suspend fun sendCommandAndWait(cmd: String, timeoutMs: Long): String? =
        AgentRuntime.ble(context).sendCommandAndWait(cmd, timeoutMs)

    override fun sendEmergencyStopWithRetry() {
        AgentRuntime.ble(context).sendEmergencyStopWithRetry()
    }

    override fun getDisplayRotationDegrees(): Int =
        AgentAccessibilityService.instance?.getDisplayRotationDegrees() ?: 0

    override fun hasA11yService(): Boolean = AgentAccessibilityService.instance != null

    override fun checkHardwareTextTarget(requireInputConnection: Boolean): String? =
        AgentAccessibilityService.instance?.checkHardwareTextTarget(requireInputConnection)

    override suspend fun dispatchA11yNormTap(
        normX: Int,
        normY: Int,
        durationMs: Long,
        slipPxX: Float,
        slipPxY: Float,
    ): Boolean = AgentAccessibilityService.instance?.dispatchNormTap(normX, normY, durationMs, slipPxX, slipPxY) ?: false

    override val pasteClipboard by lazy { AndroidPasteClipboard(context) }
}

class Esp32Executor internal constructor(
    private val guard: ActionIsolationGuard,
    private val bridge: Esp32Bridge,
    private val ensureReadyPollDelayMs: Long = 200L,
) {
    constructor(context: Context) : this(ActionIsolationGuard(), DefaultEsp32Bridge(context))

    internal val internalBridge: Esp32Bridge get() = bridge

    fun isReady(): Boolean = bridge.isReady()

    suspend fun ensureReady(): Boolean {
        if (bridge.isReady()) return true
        if (bridge.isDisconnected()) {
            bridge.connectOrScan()
        }
        repeat(12) {
            delay(ensureReadyPollDelayMs)
            if (bridge.isReady()) return true
        }
        return false
    }

    /** Transforms logical viewport 0..1000 coordinates into physical panel 0..1000 HID digitizer coordinates. */
    private fun mapForRotation(x: Int, y: Int): Pair<Int, Int> {
        val rot = bridge.getDisplayRotationDegrees()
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
            obj.opt("ok") == true
        }.getOrDefault(false)
    }

    suspend fun execute(
        action: JSONObject,
        overrideCenter: Pair<Int, Int>? = null,
        fallbackReason: String? = null,
        humanize: HumanizeMode = HumanizeMode.NATURAL,
    ): ExecResult = executeWithGuard(action, overrideCenter, fallbackReason, humanize, null)

    internal suspend fun executeWithGuard(
        action: JSONObject,
        overrideCenter: Pair<Int, Int>? = null,
        fallbackReason: String? = null,
        humanize: HumanizeMode = HumanizeMode.NATURAL,
        guardCheck: (() -> ExecResult?)? = null,
    ): ExecResult {
        val t0 = System.currentTimeMillis()
        var attempted = false
        suspend fun sendOnce(cmd: String, timeoutMs: Long = 2500L): String? {
            attempted = true
            return bridge.sendCommandAndWait(cmd, timeoutMs)
        }
        val verifyGuard: () -> ExecResult? = {
            (guardCheck?.invoke() ?: guard.verify(action))?.let { if (attempted) it.afterDispatch() else it }
        }
        verifyGuard()?.let { return it }
        if (!ensureReady()) {
            return ExecResult(
                ok = false,
                executorActual = "esp32",
                fallbackReason = fallbackReason,
                detail = "ESP32 BLE not connected",
                deliveryState = ExecResult.DELIVERY_NOT_DISPATCHED,
                retryDisposition = ExecResult.RETRY_SAFE,
                latencyMs = System.currentTimeMillis() - t0,
            )
        }
        verifyGuard()?.let { return it }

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
                verifyGuard()?.let { return it }
                val ack = sendOnce(cmd)
                val ok = parseAckOk(ack)
                AgentRuntime.log("L3", "ESP32 tap($x,$y) ok=$ok")
                ExecResult(ok, "esp32", fallbackReason, "esp_tap($x,$y)", System.currentTimeMillis() - t0, jx to jy)
            }
            "esp_double_tap", "double_tap" -> {
                val (jx, jy) = jitterPt(overrideCenter?.first ?: action.optInt("x", 500), overrideCenter?.second ?: action.optInt("y", 500))
                val (x, y) = mapForRotation(jx, jy)
                val cmd = JSONObject().put("cmd", "double_tap").put("x", x).put("y", y).toString()
                verifyGuard()?.let { return it }
                val ack = sendOnce(cmd)
                val ok = parseAckOk(ack)
                ExecResult(ok, "esp32", fallbackReason, "esp_double_tap($x,$y)", System.currentTimeMillis() - t0, jx to jy)
            }
            "esp_long_press", "long_click_node" -> {
                val (jx, jy) = jitterPt(overrideCenter?.first ?: action.optInt("x", 500), overrideCenter?.second ?: action.optInt("y", 500))
                val (x, y) = mapForRotation(jx, jy)
                val rawMs = action.optInt("ms", 680).coerceIn(300, 2000)
                val ms = if (humanize == HumanizeMode.OFF) rawMs else Humanizer.gaussianInt(rawMs.toDouble(), 70.0, 480, 1400)
                val cmd = JSONObject().put("cmd", "long_press").put("x", x).put("y", y).put("ms", ms).toString()
                verifyGuard()?.let { return it }
                val ack = sendOnce(cmd, timeoutMs = ms + 2000L)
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
                val precise = action.optBoolean("precise", type == "scroll_node")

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
                if (streamCmd.toByteArray(Charsets.UTF_8).size <= bridge.maxPayloadBytes() - 12) {
                    verifyGuard()?.let { return it }
                    ack = sendOnce(streamCmd, timeoutMs = prevT + 2200L)
                    ok = parseAckOk(ack)
                }
                if (!ok) {
                    verifyGuard()?.let { return it }
                    if (attempted) return ExecResult(false, "esp32", detail = "Swipe ACK missing").afterDispatch()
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
                        .put("precise", precise)
                        .toString()
                    ack = sendOnce(cmd, timeoutMs = prof.durationMs + 2200L)
                    ok = parseAckOk(ack)
                }
                AgentRuntime.log("L3", "ESP32 ${if (type == "drag") "drag" else "swipe"} ok=$ok")
                ExecResult(ok, "esp32", fallbackReason, "esp_$type", System.currentTimeMillis() - t0)
            }
            "esp_scroll" -> {
                val v = action.optInt("v", -3)
                val cmd = JSONObject().put("cmd", "scroll").put("v", v).toString()
                verifyGuard()?.let { return it }
                val ack = sendOnce(cmd)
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
                verifyGuard()?.let { return it }
                val ack = sendOnce(cmd, timeoutMs = ms + 2200L)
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
                verifyGuard()?.let { return it }
                val ack = sendOnce(cmd, timeoutMs = ms + 2200L)
                val ok = parseAckOk(ack)
                AgentRuntime.log("L3", "ESP32 rotate(${deg}deg, $cx,$cy, ${ms}ms) ok=$ok")
                ExecResult(ok, "esp32", fallbackReason, "esp_rotate($deg)", System.currentTimeMillis() - t0)
            }
            "esp_paste_text", "set_text" -> {
                val focusX = overrideCenter?.first ?: if (action.has("x")) action.optInt("x") else null
                val focusY = overrideCenter?.second ?: if (action.has("y")) action.optInt("y") else null
                if (focusX != null && focusY != null) {
                    val (fx, fy) = jitterPt(focusX, focusY)
                    verifyGuard()?.let { return it }
                    if (type == "set_text" && humanize != HumanizeMode.STEALTH && bridge.hasA11yService()) {
                        val (sx, sy) = Humanizer.tapMicroSlipPx(humanize)
                        attempted = true
                        if (!bridge.dispatchA11yNormTap(fx, fy, Humanizer.tapDwellMs(humanize), sx, sy)) {
                            return ExecResult(false, "esp32", detail = "Focus gesture unconfirmed").afterDispatch()
                        }
                    } else {
                        val tapCmd = JSONObject()
                            .put("cmd", "tap_abs")
                            .put("x", fx)
                            .put("y", fy)
                            .toString()
                        if (!parseAckOk(sendOnce(tapCmd))) {
                            return ExecResult(false, "esp32", detail = "Focus ACK missing").afterDispatch()
                        }
                    }
                    delay(Humanizer.focusToPasteDelayMs(humanize))
                    verifyGuard()?.let { return it }
                }
                val text = action.optString("text", "")
                val clearFirst = action.optBoolean("clear_first", false)
                val submit = action.optBoolean("submit", false)
                val isPureAscii = text.all { it.code in 32..126 }
                val wantsDirectType = isPureAscii && text.length <= 48 &&
                    (action.optBoolean("direct_type", false) || humanize == HumanizeMode.STEALTH)

                fun checkTarget(requireConn: Boolean): ExecResult? {
                    val blockReason = bridge.checkHardwareTextTarget(requireConn) ?: return null
                    return ExecResult(
                        ok = false,
                        executorActual = "esp32",
                        fallbackReason = blockReason,
                        errorCode = if (blockReason == "window_context_changed") "WINDOW_CONTEXT_CHANGED" else "TEXT_EDIT_UNVERIFIED",
                        detail = "Hardware text blocked before keystroke ($blockReason)",
                        latencyMs = System.currentTimeMillis() - t0,
                    )
                }

                // Refuse password, occluded, switched-window, or restricted no-connection editors before any clear/keystroke.
                checkTarget(wantsDirectType)?.let { return it }

                // Do not erase the editor if the only input route cannot safely use the clipboard or direct HID typing.
                val canClipboard = bridge.pasteClipboard.canCheckOwnership()
                if (!wantsDirectType && !canClipboard) {
                    val canAsciiFallback = isPureAscii && text.length <= 64 &&
                        bridge.checkHardwareTextTarget(requireInputConnection = true) == null
                    if (!canAsciiFallback) {
                        val fallbackTargetErr = if (isPureAscii && text.length <= 64) {
                            checkTarget(true)
                        } else null
                        return fallbackTargetErr ?: ExecResult(false, "esp32", fallbackReason = "clipboard_unavailable",
                            detail = "Clipboard ownership unavailable", latencyMs = System.currentTimeMillis() - t0)
                    }
                }
                if (clearFirst) {
                    verifyGuard()?.let { return it }
                    checkTarget(wantsDirectType)?.let { return it }
                    if (!parseAckOk(sendOnce(JSONObject().put("cmd", "key").put("mod", 1).put("code", 4).toString()))) return ExecResult(false, "esp32", detail = "Edit ACK missing").afterDispatch()
                    delay(Humanizer.keyCadenceDelayMs(humanize))
                    verifyGuard()?.let { return it }
                    if (!parseAckOk(sendOnce(JSONObject().put("cmd", "key").put("mod", 0).put("code", 42).toString()))) return ExecResult(false, "esp32", detail = "Edit ACK missing").afterDispatch()
                    delay(Humanizer.keyCadenceDelayMs(humanize))
                    verifyGuard()?.let { return it }
                }

                val ack: String? = if (wantsDirectType) {
                    verifyGuard()?.let { return it }
                    checkTarget(true)?.let { return it }
                    sendOnce(JSONObject().put("cmd", "text").put("s", text).toString(), timeoutMs = 6000L)
                } else {
                    verifyGuard()?.let { return it }
                    var pasteAttempted = false
                    val pasteAck = bridge.pasteClipboard.withTemporaryText(text, Humanizer.keyCadenceDelayMs(humanize)) {
                        verifyGuard()?.let { return it }
                        checkTarget(false)?.let { return it }
                        pasteAttempted = true
                        val pasteCmd = JSONObject().put("cmd", "key").put("mod", 1).put("code", 25).toString()
                        sendOnce(pasteCmd)
                    }
                    if (!pasteAttempted && isPureAscii && text.length <= 64) {
                        verifyGuard()?.let { return it }
                        checkTarget(true)?.let { return it }
                        sendOnce(JSONObject().put("cmd", "text").put("s", text).toString(), timeoutMs = 6000L)
                    } else pasteAck
                }

                if (submit && parseAckOk(ack)) {
                    delay(Humanizer.keyCadenceDelayMs(humanize) + 90L)
                    verifyGuard()?.let { return it }
                    val enterCmd = JSONObject().put("cmd", "key").put("mod", 0).put("code", 40).toString()
                    if (!parseAckOk(sendOnce(enterCmd))) return ExecResult(false, "esp32", detail = "Submit ACK missing").afterDispatch()
                }
                val ok = parseAckOk(ack)
                AgentRuntime.log("L3", "ESP32 paste_text(len=${text.length}, clear=$clearFirst) ok=$ok")
                ExecResult(ok, "esp32", fallbackReason, "esp_paste(len=${text.length})", System.currentTimeMillis() - t0)
            }
            "esp_text" -> {
                val s = action.optString("text", action.optString("s", ""))
                val cmd = JSONObject().put("cmd", "text").put("s", s).toString()
                verifyGuard()?.let { return it }
                bridge.checkHardwareTextTarget(requireInputConnection = true)?.let { reason ->
                    return ExecResult(
                        ok = false,
                        executorActual = "esp32",
                        fallbackReason = reason,
                        errorCode = if (reason == "window_context_changed") "WINDOW_CONTEXT_CHANGED" else "TEXT_EDIT_UNVERIFIED",
                        detail = "Hardware text blocked before keystroke ($reason)",
                        latencyMs = System.currentTimeMillis() - t0,
                    )
                }
                val ack = sendOnce(cmd, timeoutMs = 6000L)
                val ok = ack != null && !ack.contains("\"ok\":false")
                ExecResult(ok, "esp32", fallbackReason, "esp_text(len=${s.length})", System.currentTimeMillis() - t0)
            }
            "esp_key" -> {
                val mod = action.optInt("mod", 0)
                val code = action.optInt("code", 0)
                val cmd = JSONObject().put("cmd", "key").put("mod", mod).put("code", code).toString()
                verifyGuard()?.let { return it }
                val isTextKey = (mod == 0 || mod == 2) && (code in 4..39 || code in 44..56 || code == 42)
                if (isTextKey) {
                    bridge.checkHardwareTextTarget(requireInputConnection = true)?.let { reason ->
                        return ExecResult(
                            ok = false,
                            executorActual = "esp32",
                            fallbackReason = reason,
                            errorCode = if (reason == "window_context_changed") "WINDOW_CONTEXT_CHANGED" else "TEXT_EDIT_UNVERIFIED",
                            detail = "Hardware key blocked before keystroke ($reason)",
                            latencyMs = System.currentTimeMillis() - t0,
                        )
                    }
                }
                val ack = sendOnce(cmd)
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
                verifyGuard()?.let { return it }
                val ack = sendOnce(cmd)
                val ok = ack != null && !ack.contains("\"ok\":false")
                ExecResult(ok, "esp32", fallbackReason, "esp_press_key($key)", System.currentTimeMillis() - t0)
            }
            "esp_media", "global_action" -> {
                val act = action.optString("act", "back")
                val cmd = JSONObject().put("cmd", "media").put("act", act).toString()
                verifyGuard()?.let { return it }
                val ack = sendOnce(cmd)
                val ok = ack != null && !ack.contains("\"ok\":false")
                ExecResult(ok, "esp32", fallbackReason, "esp_media($act)", System.currentTimeMillis() - t0)
            }
            "esp_shortcut" -> {
                val act = action.optString("act", "paste")
                val cmdObj = JSONObject().put("cmd", "shortcut").put("act", act)
                val os = action.optString("os", "").trim()
                if (os.isNotEmpty()) cmdObj.put("os", os)
                verifyGuard()?.let { return it }
                val ack = sendOnce(cmdObj.toString())
                val ok = parseAckOk(ack)
                ExecResult(ok, "esp32", fallbackReason, "esp_shortcut($act)", System.currentTimeMillis() - t0)
            }
            "esp_set_os" -> {
                val os = action.optString("os", "android")
                val cmd = JSONObject().put("cmd", "set_os").put("os", os).toString()
                verifyGuard()?.let { return it }
                val ack = sendOnce(cmd)
                val ok = parseAckOk(ack)
                ExecResult(ok, "esp32", fallbackReason, "esp_set_os($os)", System.currentTimeMillis() - t0)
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
        bridge.sendEmergencyStopWithRetry()
    }
}
