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

/**
 * Biologically plausible human touch, timing, and gesture synthesizer.
 * Replaces robotic constant-speed straight lines, exact geometric centers, and fixed delays
 * with Box-Muller Gaussian distributions, thumb-arc Bezier curves, and human reaction cadence.
 */
object Humanizer {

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
     * avoiding robotic repeated taps on the exact mathematical center.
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

        // Cap stdDev so wide full-row containers still land near a natural thumb zone
        val stdX = min(w * 0.14, if (mode == HumanizeMode.STEALTH) 36.0 else 24.0)
        val stdY = min(h * 0.14, if (mode == HumanizeMode.STEALTH) 16.0 else 12.0)
        val rx = gaussianInt(cx.toDouble(), stdX, safeMinX, safeMaxX)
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
        HumanizeMode.NATURAL -> gaussianLong(94.0, 22.0, 62L, 155L)
        HumanizeMode.STEALTH -> gaussianLong(112.0, 26.0, 74L, 178L)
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
        HumanizeMode.NATURAL -> gaussianLong(118.0, 22.0, 82L, 168L)
        HumanizeMode.STEALTH -> gaussianLong(130.0, 26.0, 90L, 185L)
    }

    /**
     * Synthesizes a curved human thumb-arc swipe profile (quadratic Bezier)
     * with slightly randomized start/end points and organic swipe speed.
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

        val endJitter = if (mode == HumanizeMode.STEALTH) 34 else 22
        val sx = gaussianInt(x1.toDouble(), endJitter * 0.5, (x1 - endJitter).coerceAtLeast(30), (x1 + endJitter).coerceAtMost(970))
        val sy = gaussianInt(y1.toDouble(), endJitter * 0.5, (y1 - endJitter).coerceAtLeast(60), (y1 + endJitter).coerceAtMost(940))
        val ex = gaussianInt(x2.toDouble(), endJitter * 0.5, (x2 - endJitter).coerceAtLeast(30), (x2 + endJitter).coerceAtMost(970))
        val ey = gaussianInt(y2.toDouble(), endJitter * 0.5, (y2 - endJitter).coerceAtLeast(60), (y2 + endJitter).coerceAtMost(940))

        // Midpoint offset perpendicular to swipe vector to emulate natural thumb arc
        val midX = (sx + ex) / 2.0
        val midY = (sy + ey) / 2.0
        val dx = (ex - sx).toDouble()
        val dy = (ey - sy).toDouble()
        val dist = max(1.0, sqrt(dx * dx + dy * dy))
        val perpX = -dy / dist
        val perpY = dx / dist
        val arcSign = if (Random.nextBoolean()) 1.0 else -1.0
        val arcMag = gaussianInt(
            mean = if (mode == HumanizeMode.STEALTH) 42.0 else 28.0,
            stdDev = 12.0,
            minVal = 12,
            maxVal = 68,
        ) * arcSign

        val ctrlX = (midX + perpX * arcMag).roundToInt().coerceIn(20, 980)
        val ctrlY = (midY + perpY * arcMag).roundToInt().coerceIn(40, 960)

        val baseMean = max(requestedMs.toDouble(), if (mode == HumanizeMode.STEALTH) 490.0 else 390.0)
        val dur = gaussianLong(baseMean, 85.0, 260L, 860L)
        return HumanSwipeProfile(sx, sy, ctrlX, ctrlY, ex, ey, dur)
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
