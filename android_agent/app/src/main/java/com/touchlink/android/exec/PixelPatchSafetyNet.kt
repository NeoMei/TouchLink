package com.touchlink.android.exec

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Compact grayscale image buffer used for fast, allocation-light local pixel patch comparison
 * on empty-A11y-tree screens (WeChat, mini-programs, Canvas/Flutter apps, Clean-OS ESP32 pool).
 */
class GrayFrame(
    val width: Int,
    val height: Int,
    val luma: ByteArray,
    val capturedAtMs: Long,
) {
    init {
        require(width > 0 && height > 0) { "GrayFrame dimensions must be positive: ${width}x${height}" }
        require(luma.size == width * height) { "GrayFrame luma length mismatch: ${luma.size} != ${width * height}" }
    }

    fun lumaAt(x: Int, y: Int): Int {
        val cx = x.coerceIn(0, width - 1)
        val cy = y.coerceIn(0, height - 1)
        return luma[cy * width + cx].toInt() and 0xFF
    }

    companion object {
        const val DEFAULT_MAX_DIM = 280

        fun fromBitmap(
            bmp: Bitmap,
            capturedAtMs: Long = System.currentTimeMillis(),
            maxDim: Int = DEFAULT_MAX_DIM,
        ): GrayFrame {
            val srcW = max(1, bmp.width)
            val srcH = max(1, bmp.height)
            val scale = if (max(srcW, srcH) > maxDim) {
                maxDim.toFloat() / max(srcW, srcH).toFloat()
            } else {
                1f
            }
            val dstW = max(16, (srcW * scale).roundToInt())
            val dstH = max(16, (srcH * scale).roundToInt())
            val sampled = if (dstW != srcW || dstH != srcH) {
                Bitmap.createScaledBitmap(bmp, dstW, dstH, true)
            } else {
                bmp
            }
            try {
                val pixels = IntArray(dstW * dstH)
                sampled.getPixels(pixels, 0, dstW, 0, 0, dstW, dstH)
                val luma = ByteArray(pixels.size)
                for (i in pixels.indices) {
                    val p = pixels[i]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    val y = ((r * 77 + g * 150 + b * 29) shr 8).coerceIn(0, 255)
                    luma[i] = y.toByte()
                }
                return GrayFrame(dstW, dstH, luma, capturedAtMs)
            } finally {
                if (sampled !== bmp) {
                    sampled.recycle()
                }
            }
        }

        fun fromJpegBase64(
            jpegBase64: String?,
            capturedAtMs: Long = System.currentTimeMillis(),
            maxDim: Int = DEFAULT_MAX_DIM,
        ): GrayFrame? {
            if (jpegBase64.isNullOrBlank()) return null
            return runCatching {
                val bytes = Base64.decode(jpegBase64, Base64.DEFAULT)
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
                val rawMax = max(boundsOpts.outWidth, boundsOpts.outHeight)
                var sampleSize = 1
                while (rawMax / (sampleSize * 2) >= maxDim) {
                    sampleSize *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
                try {
                    fromBitmap(bmp, capturedAtMs = capturedAtMs, maxDim = maxDim)
                } finally {
                    bmp.recycle()
                }
            }.getOrNull()
        }
    }
}

/**
 * Bounded in-memory ring of recent observation grayscale anchors keyed by `snapshotId`.
 * Total RAM stays under ~650 KiB (4 entries x <= 280x280 bytes).
 */
object PixelSnapshotAnchorStore {
    private const val MAX_ANCHORS = 4
    private val lock = Any()
    private val anchors = LinkedHashMap<String, GrayFrame>(MAX_ANCHORS + 1, 0.75f, false)

    fun put(snapshotId: String?, frame: GrayFrame?) {
        val key = snapshotId?.trim().orEmpty()
        if (key.isEmpty() || frame == null) return
        synchronized(lock) {
            anchors[key] = frame
            while (anchors.size > MAX_ANCHORS) {
                val eldest = anchors.entries.iterator().next().key
                anchors.remove(eldest)
            }
        }
    }

    fun get(snapshotId: String?): GrayFrame? {
        val key = snapshotId?.trim().orEmpty()
        if (key.isEmpty()) return null
        synchronized(lock) {
            return anchors[key]
        }
    }

    fun clear() {
        synchronized(lock) {
            anchors.clear()
        }
    }
}

data class PatchDiffMetrics(
    val mad: Double,
    val dhashHamming: Int,
    val changedPixelRatio: Double,
    val frameAgeMs: Long,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("mad", (mad * 100.0).roundToInt() / 100.0)
        put("dhash_hamming", dhashHamming)
        put("changed_pixel_ratio", (changedPixelRatio * 1000.0).roundToInt() / 1000.0)
        put("frame_age_ms", frameAgeMs)
    }
}

sealed class PixelSafetyNetVerdict {
    data class Pass(
        val skippedTooFresh: Boolean = false,
        val metrics: PatchDiffMetrics? = null,
    ) : PixelSafetyNetVerdict()

    data class Intercepted(
        val errorCode: String,
        val detail: String,
        val metrics: PatchDiffMetrics,
    ) : PixelSafetyNetVerdict()
}

/**
 * Empty-A11y-tree / pure-coordinate / Clean-OS pre-click 64x64 local pixel patch verifier.
 *
 * Complements [PreExecutionSafetyNet] when live Accessibility nodes are unavailable or empty:
 * before firing a physical or gesture click on an aged observation, compares a 64x64 normalized
 * local patch centered at the intended tap point between the observation frame and the live frame.
 */
object PixelPatchSafetyNet {
    const val PATCH_SIZE = 64
    const val DEFAULT_PATCH_HALF_NORM = 55
    const val DEFAULT_MIN_AGE_MS = 1200L
    const val DEFAULT_MAD_THRESHOLD = 22.0
    const val DEFAULT_MIN_HAMMING = 8
    const val DEFAULT_MIN_CHANGED_RATIO = 0.22
    private const val PIXEL_DIFF_FLOOR = 18

    val VALIDATED_ACTIONS = setOf(
        "click_node",
        "long_click_node",
        "double_tap",
        "tap_coord",
        "set_text",
        "esp_tap",
        "esp_double_tap",
        "esp_long_press",
    )

    fun extractPatch64(
        frame: GrayFrame,
        normX: Int,
        normY: Int,
        patchHalfNorm: Int = DEFAULT_PATCH_HALF_NORM,
    ): IntArray {
        val cx = normX.coerceIn(0, 1000)
        val cy = normY.coerceIn(0, 1000)
        val half = patchHalfNorm.coerceIn(20, 200)
        val nx1 = (cx - half).coerceIn(0, 1000)
        val ny1 = (cy - half).coerceIn(0, 1000)
        val nx2 = max(nx1 + 1, (cx + half).coerceIn(0, 1000))
        val ny2 = max(ny1 + 1, (cy + half).coerceIn(0, 1000))

        val x1 = (nx1 * (frame.width - 1)) / 1000.0
        val y1 = (ny1 * (frame.height - 1)) / 1000.0
        val x2 = (nx2 * (frame.width - 1)) / 1000.0
        val y2 = (ny2 * (frame.height - 1)) / 1000.0
        val spanX = max(1.0, x2 - x1)
        val spanY = max(1.0, y2 - y1)

        val out = IntArray(PATCH_SIZE * PATCH_SIZE)
        for (py in 0 until PATCH_SIZE) {
            val sy = (y1 + (py + 0.5) * spanY / PATCH_SIZE).toInt().coerceIn(0, frame.height - 1)
            val rowOffset = py * PATCH_SIZE
            for (px in 0 until PATCH_SIZE) {
                val sx = (x1 + (px + 0.5) * spanX / PATCH_SIZE).toInt().coerceIn(0, frame.width - 1)
                out[rowOffset + px] = frame.lumaAt(sx, sy)
            }
        }
        return out
    }

    /**
     * Computes a 64-bit horizontal gradient hash (dHash) on an 8x9 block-averaged grid
     * over the 64x64 local patch so structural shifts stand out while 1px noise is smoothed out.
     */
    fun computePatchDHash(patch64: IntArray): Long {
        require(patch64.size == PATCH_SIZE * PATCH_SIZE) { "Expected 64x64 patch" }
        val cols = 9
        val rows = 8
        val grid = IntArray(rows * cols)
        for (gy in 0 until rows) {
            val yStart = (gy * PATCH_SIZE) / rows
            val yEnd = max(yStart + 1, ((gy + 1) * PATCH_SIZE) / rows)
            for (gx in 0 until cols) {
                val xStart = (gx * PATCH_SIZE) / cols
                val xEnd = max(xStart + 1, ((gx + 1) * PATCH_SIZE) / cols)
                var sum = 0
                var cnt = 0
                for (y in yStart until yEnd) {
                    val ro = y * PATCH_SIZE
                    for (x in xStart until xEnd) {
                        sum += patch64[ro + x]
                        cnt++
                    }
                }
                grid[gy * cols + gx] = if (cnt > 0) sum / cnt else 0
            }
        }
        var bits = 0L
        var bitIdx = 0
        for (gy in 0 until rows) {
            val ro = gy * cols
            for (gx in 0 until 8) {
                if (grid[ro + gx] < grid[ro + gx + 1]) {
                    bits = bits or (1L shl bitIdx)
                }
                bitIdx++
            }
        }
        return bits
    }

    fun comparePatches(
        refPatch: IntArray,
        livePatch: IntArray,
        frameAgeMs: Long = 0L,
    ): PatchDiffMetrics {
        require(refPatch.size == PATCH_SIZE * PATCH_SIZE && livePatch.size == PATCH_SIZE * PATCH_SIZE)
        var sumAbs = 0L
        var changedCount = 0
        for (i in refPatch.indices) {
            val diff = abs(refPatch[i] - livePatch[i])
            sumAbs += diff
            if (diff >= PIXEL_DIFF_FLOOR) changedCount++
        }
        val total = refPatch.size.toDouble()
        val mad = sumAbs.toDouble() / total
        val ratio = changedCount.toDouble() / total
        val h1 = computePatchDHash(refPatch)
        val h2 = computePatchDHash(livePatch)
        val hamming = java.lang.Long.bitCount(h1 xor h2)
        return PatchDiffMetrics(
            mad = mad,
            dhashHamming = hamming,
            changedPixelRatio = ratio,
            frameAgeMs = max(0L, frameAgeMs),
        )
    }

    fun evaluate(
        refFrame: GrayFrame,
        liveFrame: GrayFrame,
        normX: Int,
        normY: Int,
        nowMs: Long = System.currentTimeMillis(),
        minAgeMs: Long = DEFAULT_MIN_AGE_MS,
        madThreshold: Double = DEFAULT_MAD_THRESHOLD,
        minHamming: Int = DEFAULT_MIN_HAMMING,
        minChangedRatio: Double = DEFAULT_MIN_CHANGED_RATIO,
        patchHalfNorm: Int = DEFAULT_PATCH_HALF_NORM,
    ): PixelSafetyNetVerdict {
        val ageMs = max(0L, nowMs - refFrame.capturedAtMs)
        if (minAgeMs > 0L && ageMs < minAgeMs) {
            return PixelSafetyNetVerdict.Pass(skippedTooFresh = true)
        }
        val refPatch = extractPatch64(refFrame, normX, normY, patchHalfNorm)
        val livePatch = extractPatch64(liveFrame, normX, normY, patchHalfNorm)
        val metrics = comparePatches(refPatch, livePatch, frameAgeMs = ageMs)

        val structuralShift = metrics.mad >= madThreshold &&
            metrics.dhashHamming >= minHamming &&
            metrics.changedPixelRatio >= minChangedRatio
        // Also catch stark uniform cover/popup (e.g., solid overlay replacing text button) where dHash may be sparse
        val solidOcclusion = metrics.mad >= max(42.0, madThreshold * 1.8) &&
            metrics.changedPixelRatio >= max(0.55, minChangedRatio * 2.0)

        return if (structuralShift || solidOcclusion) {
            PixelSafetyNetVerdict.Intercepted(
                errorCode = "PIXEL_SAFETY_NET_CHANGED",
                detail = "Local 64x64 target patch at ($normX,$normY) changed before tap " +
                    "(mad=${"%.1f".format(metrics.mad)}, dhash=${metrics.dhashHamming}, " +
                    "changed=${"%.0f".format(metrics.changedPixelRatio * 100)}%, age=${metrics.frameAgeMs}ms)",
                metrics = metrics,
            )
        } else {
            PixelSafetyNetVerdict.Pass(skippedTooFresh = false, metrics = metrics)
        }
    }
}
