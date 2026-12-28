package com.touchlink.android.a11y

import com.touchlink.android.exec.TouchPoint
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

internal data class GestureSample(val x: Float, val y: Float, val tMs: Long)

/**
 * A stationary accessibility stroke may emit UP without any intervening MOVE.
 * Android then retains the previous velocity. Its touch resampler can also
 * extrapolate beyond a fast endpoint, making a scroll view bounce off the edge.
 * Decelerate along the original line, with resolvable pixel steps before the hold.
 */
internal fun gestureSamples(points: List<TouchPoint>, width: Int, height: Int): List<GestureSample> {
    fun px(value: Int, size: Int) =
        (value.coerceIn(0, 1000) * size / 1000f).coerceIn(1f, (size - 1).toFloat())

    val samples = points.filter { it.down }.map {
        GestureSample(px(it.x, width), px(it.y, height), it.tMs)
    }
    if (samples.size < 3) return samples
    val hold = samples.last()
    val end = samples[samples.lastIndex - 1]
    val from = samples[samples.lastIndex - 2]
    if (hold.x != end.x || hold.y != end.y || hold.tMs - end.tMs < 150L) return samples

    val x = end.x.roundToInt()
    val y = end.y.roundToInt()
    val dx = from.x.roundToInt() - x
    val dy = from.y.roundToInt() - y
    val distance = max(abs(dx), abs(dy))
    if (distance < 2) return samples
    fun before(pixels: Int, time: Long) = GestureSample(
        (x + dx * pixels.toFloat() / distance).roundToInt().toFloat(),
        (y + dy * pixels.toFloat() / distance).roundToInt().toFloat(),
        time,
    )

    return buildList {
        addAll(samples.dropLast(2))
        var t = end.tMs
        // Leave room for the last fast MOVE to be resampled without crossing
        // the target. A short final segment already has a low approach speed.
        if (distance >= 12) {
            add(before((distance / 4).coerceIn(6, 32), t))
            t += 120L
        }
        // The last few pixels are far enough apart in time for the velocity
        // tracker to discard earlier motion. Keep the original hold duration.
        add(before(minOf(3, distance - 1), t))
        t += 160L
        add(before(0, t))
        add(before(0, t + (hold.tMs - end.tMs)))
    }
}
