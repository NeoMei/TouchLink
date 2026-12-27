package com.touchlink.android.exec

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random

enum class HumanizeMode(val wireValue: String, val label: String) {
    OFF("off", "极速(无拟人)"),
    NATURAL("natural", "自然拟人"),
    STEALTH("stealth", "深度防风控");

    companion object {
        fun fromString(raw: String?): HumanizeMode = when (raw?.trim()?.lowercase()) {
            "off", "none", "fast" -> OFF
            "natural", "balanced" -> NATURAL
            else -> STEALTH
        }
    }
}

data class HumanSwipeProfile(
    val x1: Int,
    val y1: Int,
    val ctrlX: Int,
    val ctrlY: Int,
    val x2: Int,
    val y2: Int,
    val durationMs: Long,
)

/** Unified sampled touch point (normalized 0..1000) shared by L2 A11y continueStroke & L3 ESP32 touch_stream. */
data class TouchPoint(
    val tMs: Long,
    val x: Int,
    val y: Int,
    val down: Boolean = true,
)

/**
 * Per-session motor profile for consistent handedness, swipe cadence, and tap dwell within a session
 * (real users don't flip left/right handedness on every swipe).
 */
data class SessionMotorProfile(
    val arcSign: Double,      // +1.0 or -1.0 (consistent handedness thumb-arc direction)
    val speedScale: Double,   // 0.85..1.18 personal tempo multiplier
    val dwellBiasMs: Double,  // -12..+18 ms personal finger dwell offset
    val thumbBiasX: Double,   // -0.08..+0.08 slight left/right landing preference inside bounds
)

/**
 * Biologically plausible human touch, timing, and gesture synthesizer:
 * - Session-consistent motor profile (handedness, tempo, thumb bias)
 * - Minimum-jerk velocity profile s(u) = 10u^3 - 15u^4 + 6u^5 (zero start/end jerk)
 * - Low-frequency correlated tremor (AR(1) smoothed noise) instead of white noise
 * - Optional controlled zero-velocity end-stop for deterministic list scrolling
 */
object Humanizer {
    @Volatile
    var sessionProfile: SessionMotorProfile = createSessionProfile()
        private set

    fun createSessionProfile(rng: Random = Random.Default): SessionMotorProfile {
        return SessionMotorProfile(
            arcSign = if (rng.nextDouble() < 0.78) 1.0 else -1.0,
            speedScale = 0.88 + rng.nextDouble() * 0.28,
            dwellBiasMs = -10.0 + rng.nextDouble() * 24.0,
            thumbBiasX = -0.06 + rng.nextDouble() * 0.12,
        )
    }

    fun resetSession(rng: Random = Random.Default) {
        sessionProfile = createSessionProfile(rng)
    }

    /** Minimum-jerk scalar progress s(u) in [0, 1] for u in [0, 1]: zero velocity & acceleration at endpoints. */
    fun minimumJerk(u: Double): Double {
        val c = u.coerceIn(0.0, 1.0)
        val c3 = c * c * c
        return c3 * (10.0 - 15.0 * c + 6.0 * c * c)
    }

    /** Box-Muller standard normal sample N(0, 1). */
    private fun nextGaussian(): Double {
        val u1 = Random.nextDouble(1e-7, 1.0)
        val u2 = Random.nextDouble(0.0, 1.0)
        return sqrt(-2.0 * ln(u1)) * cos(2.0 * PI * u2)
    }

    fun gaussianInt(mean: Double, stdDev: Double, minVal: Int, maxVal: Int): Int {
        if (minVal >= maxVal) return minVal
        val v = (mean + nextGaussian() * stdDev).roundToInt()
        return v.coerceIn(minVal, maxVal)
    }

    fun gaussianLong(mean: Double, stdDev: Double, minVal: Long, maxVal: Long): Long {
        if (minVal >= maxVal) return minVal
        val v = (mean + nextGaussian() * stdDev).roundToInt().toLong()
        return v.coerceIn(minVal, maxVal)
    }

    /**
     * Picks a natural human tap point inside the safe inner 60% of a UI node's [bounds] (0..1000),
     * avoiding robotic repeated taps on the exact mathematical center while respecting session thumb bias.
     */
    fun jitterPointInBounds(bounds: IntArray, mode: HumanizeMode): Pair<Int, Int> {
        val x1 = bounds[0].coerceIn(0, 1000)
        val y1 = bounds[1].coerceIn(0, 1000)
        val x2 = bounds[2].coerceIn(x1, 1000)
        val y2 = bounds[3].coerceIn(y1, 1000)
        val cx = (x1 + x2) / 2
        val cy = (y1 + y2) / 2
        if (mode == HumanizeMode.OFF) return cx to cy

        val w = max(2, x2 - x1)
        val h = max(2, y2 - y1)
        val marginX = max(2, (w * 0.22).roundToInt())
        val marginY = max(2, (h * 0.22).roundToInt())
        val safeMinX = min(cx, x1 + marginX)
        val safeMaxX = max(cx, x2 - marginX)
        val safeMinY = min(cy, y1 + marginY)
        val safeMaxY = max(cy, y2 - marginY)

        val biasedCx = cx + (w * sessionProfile.thumbBiasX)
        val stdX = min(w * 0.14, if (mode == HumanizeMode.STEALTH) 36.0 else 24.0)
        val stdY = min(h * 0.14, if (mode == HumanizeMode.STEALTH) 16.0 else 12.0)
        val rx = gaussianInt(biasedCx, stdX, safeMinX, safeMaxX)
        val ry = gaussianInt(cy.toDouble(), stdY, safeMinY, safeMaxY)
        return rx.coerceIn(1, 999) to ry.coerceIn(1, 999)
    }

    /** Adds slight Gaussian thumb jitter around an explicit coordinate tap. */
    fun jitterCoord(x: Int, y: Int, mode: HumanizeMode, maxRadius: Int = 8): Pair<Int, Int> {
        if (mode == HumanizeMode.OFF) return x.coerceIn(0, 1000) to y.coerceIn(0, 1000)
        val radius = if (mode == HumanizeMode.STEALTH) maxRadius + 3 else maxRadius
        val std = radius * 0.45
        val rx = gaussianInt(x.toDouble(), std, (x - radius).coerceAtLeast(1), (x + radius).coerceAtMost(999))
        val ry = gaussianInt(y.toDouble(), std, (y - radius).coerceAtLeast(1), (y + radius).coerceAtMost(999))
        return rx to ry
    }

    /** Realistic human finger contact dwell duration for a single tap. */
    fun tapDwellMs(mode: HumanizeMode): Long = when (mode) {
        HumanizeMode.OFF -> 52L
        HumanizeMode.NATURAL -> gaussianLong(94.0 + sessionProfile.dwellBiasMs, 20.0, 58L, 160L)
        HumanizeMode.STEALTH -> gaussianLong(112.0 + sessionProfile.dwellBiasMs, 24.0, 70L, 185L)
    }

    /** Tiny micro-slip (in pixels) that occurs naturally between finger down and finger lift. */
    fun tapMicroSlipPx(mode: HumanizeMode): Pair<Float, Float> {
        if (mode == HumanizeMode.OFF) return 0f to 0f
        val range = if (mode == HumanizeMode.STEALTH) 4.5f else 3.0f
        val dx = ((Random.nextFloat() * 2f - 1f) * range)
        val dy = ((Random.nextFloat() * 2f - 1f) * range)
        return dx to dy
    }

    /** Gap between two taps in a human double-tap. */
    fun doubleTapGapMs(mode: HumanizeMode): Long = when (mode) {
        HumanizeMode.OFF -> 105L
        HumanizeMode.NATURAL -> gaussianLong(118.0 * sessionProfile.speedScale, 20.0, 82L, 175L)
        HumanizeMode.STEALTH -> gaussianLong(130.0 * sessionProfile.speedScale, 24.0, 90L, 195L)
    }

    /**
     * Synthesizes a curved human thumb-arc swipe profile (quadratic Bezier)
     * with session-consistent arc direction and organic swipe duration.
     */
    fun buildSwipeProfile(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        requestedMs: Long,
        mode: HumanizeMode,
    ): HumanSwipeProfile {
        if (mode == HumanizeMode.OFF) {
            return HumanSwipeProfile(
                x1 = x1.coerceIn(0, 1000),
                y1 = y1.coerceIn(0, 1000),
                ctrlX = (x1 + x2) / 2,
                ctrlY = (y1 + y2) / 2,
                x2 = x2.coerceIn(0, 1000),
                y2 = y2.coerceIn(0, 1000),
                durationMs = requestedMs.coerceIn(100L, 2000L),
            )
        }

        val endJitter = if (mode == HumanizeMode.STEALTH) 30 else 20
        val sx = gaussianInt(x1.toDouble(), endJitter * 0.5, (x1 - endJitter).coerceAtLeast(30), (x1 + endJitter).coerceAtMost(970))
        val sy = gaussianInt(y1.toDouble(), endJitter * 0.5, (y1 - endJitter).coerceAtLeast(60), (y1 + endJitter).coerceAtMost(940))
        val ex = gaussianInt(x2.toDouble(), endJitter * 0.5, (x2 - endJitter).coerceAtLeast(30), (x2 + endJitter).coerceAtMost(970))
        val ey = gaussianInt(y2.toDouble(), endJitter * 0.5, (y2 - endJitter).coerceAtLeast(60), (y2 + endJitter).coerceAtMost(940))

        // Midpoint offset perpendicular to swipe vector using session-consistent handedness arcSign
        val midX = (sx + ex) / 2.0
        val midY = (sy + ey) / 2.0
        val dx = (ex - sx).toDouble()
        val dy = (ey - sy).toDouble()
        val dist = max(1.0, sqrt(dx * dx + dy * dy))
        val perpX = -dy / dist
        val perpY = dx / dist
        val arcSign = sessionProfile.arcSign
        val arcMag = gaussianInt(
            mean = if (mode == HumanizeMode.STEALTH) 40.0 else 26.0,
            stdDev = 10.0,
            minVal = 10,
            maxVal = 64,
        ) * arcSign

        val ctrlX = (midX + perpX * arcMag).roundToInt().coerceIn(20, 980)
        val ctrlY = (midY + perpY * arcMag).roundToInt().coerceIn(40, 960)

        val baseMean = max(requestedMs.toDouble(), if (mode == HumanizeMode.STEALTH) 480.0 else 380.0) * sessionProfile.speedScale
        val dur = gaussianLong(baseMean, 75.0, 240L, 920L)
        return HumanSwipeProfile(sx, sy, ctrlX, ctrlY, ex, ey, dur)
    }

    /**
     * Unified trajectory generator shared by L2 A11y (segmented continueStroke) and L3 ESP32 (touch_stream).
     * Applies Minimum-Jerk velocity curve + smooth AR(1) correlated tremor + optional zero-velocity end hold
     * (prevents inertial fling overshoot when precise list pagination is desired).
     */
    fun synthesizeSwipeTrajectory(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        requestedMs: Long,
        mode: HumanizeMode,
        segments: Int = 10,
        preciseEndStop: Boolean = false,
    ): List<TouchPoint> {
        val prof = buildSwipeProfile(x1, y1, x2, y2, requestedMs, mode)
        val n = segments.coerceIn(4, 24)
        val pts = ArrayList<TouchPoint>(n + 3)

        pts.add(TouchPoint(0L, prof.x1, prof.y1, down = true))

        // Correlated AR(1) tremor state (smooth low-frequency hand micro-movement, zero at endpoints)
        var tremorX = 0.0
        var tremorY = 0.0
        val tremorScale = when (mode) {
            HumanizeMode.OFF -> 0.0
            HumanizeMode.NATURAL -> 2.2
            HumanizeMode.STEALTH -> 3.5
        }

        for (i in 1..n) {
            val u = i.toDouble() / n.toDouble()
            val s = if (mode == HumanizeMode.OFF) u else minimumJerk(u)
            val omt = 1.0 - s
            var bx = omt * omt * prof.x1 + 2.0 * omt * s * prof.ctrlX + s * s * prof.x2
            var by = omt * omt * prof.y1 + 2.0 * omt * s * prof.ctrlY + s * s * prof.y2

            if (tremorScale > 0.0 && i < n) {
                val env = 4.0 * u * (1.0 - u) // envelope vanishes smoothly at start & end
                tremorX = 0.65 * tremorX + nextGaussian() * tremorScale
                tremorY = 0.65 * tremorY + nextGaussian() * tremorScale
                bx += tremorX * env
                by += tremorY * env
            }
            val tMs = (prof.durationMs * u).roundToInt().toLong().coerceAtLeast(pts.last().tMs + 10L)
            pts.add(
                TouchPoint(
                    tMs = tMs,
                    x = bx.roundToInt().coerceIn(1, 999),
                    y = by.roundToInt().coerceIn(1, 999),
                    down = true,
                )
            )
        }

        if (preciseEndStop) {
            // 185ms stationary dwell at destination exceeds Android VelocityTracker's 100ms fling horizon -> zero inertia!
            val last = pts.last()
            pts.add(TouchPoint(last.tMs + 185L, last.x, last.y, down = true))
        }
        val finalPt = pts.last()
        pts.add(TouchPoint(finalPt.tMs + 15L, finalPt.x, finalPt.y, down = false))
        return pts
    }

    /**
     * Realistic human reaction / visual scan pause before executing an action.
     * Includes a ~12% chance of a slightly longer "human reading glance" pause.
     */
    fun preActionDelayMs(actionType: String, mode: HumanizeMode): Long {
        if (mode == HumanizeMode.OFF || actionType == "wait" || actionType == "list_packages") return 0L

        val isReadingGlance = Random.nextFloat() < (if (mode == HumanizeMode.STEALTH) 0.18f else 0.10f)
        val base = when (actionType) {
            "open_app", "open_uri" -> if (mode == HumanizeMode.STEALTH) {
                gaussianLong(980.0, 280.0, 520L, 1850L)
            } else {
                gaussianLong(520.0, 170.0, 260L, 1050L)
            }
            "set_text", "esp_paste_text" -> if (mode == HumanizeMode.STEALTH) {
                gaussianLong(860.0, 240.0, 460L, 1550L)
            } else {
                gaussianLong(440.0, 140.0, 220L, 850L)
            }
            "scroll_node", "swipe_coord", "esp_swipe", "drag" -> if (mode == HumanizeMode.STEALTH) {
                gaussianLong(920.0, 260.0, 480L, 1700L)
            } else {
                gaussianLong(480.0, 150.0, 240L, 920L)
            }
            else -> if (mode == HumanizeMode.STEALTH) {
                gaussianLong(780.0, 240.0, 380L, 1500L)
            } else {
                gaussianLong(360.0, 130.0, 180L, 760L)
            }
        }
        return if (isReadingGlance) {
            base + gaussianLong(if (mode == HumanizeMode.STEALTH) 950.0 else 520.0, 240.0, 250L, 1600L)
        } else {
            base
        }
    }

    /** Natural pause between focusing an input field and pasting/typing text. */
    fun focusToPasteDelayMs(mode: HumanizeMode): Long = when (mode) {
        HumanizeMode.OFF -> 160L
        HumanizeMode.NATURAL -> gaussianLong(280.0, 65.0, 180L, 450L)
        HumanizeMode.STEALTH -> gaussianLong(420.0, 110.0, 260L, 700L)
    }

    /** Natural pause between setting clipboard and pressing Ctrl+V / Enter. */
    fun keyCadenceDelayMs(mode: HumanizeMode): Long = when (mode) {
        HumanizeMode.OFF -> 120L
        HumanizeMode.NATURAL -> gaussianLong(190.0, 45.0, 120L, 320L)
        HumanizeMode.STEALTH -> gaussianLong(290.0, 75.0, 170L, 480L)
    }
}
