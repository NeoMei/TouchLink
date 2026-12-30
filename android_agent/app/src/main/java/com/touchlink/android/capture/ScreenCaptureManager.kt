package com.touchlink.android.capture

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.exec.GrayFrame
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure JVM-testable frame cache separating hard security/isolation invalidation (`minValidFrameTimeMs`)
 * from post-action causal freshness waits (`causalMinFrameTimeMs`).
 */
internal class CausalFrameBuffer {
    data class SelectedFrame(
        val jpegB64: String,
        val capturedAtMs: Long,
        val unchangedAfterAction: Boolean,
    )

    private val lock = Any()
    private var latestJpegB64: String? = null
    private var latestGrayFrame: GrayFrame? = null
    private var latestFrameTimeMs: Long = 0L
    private var minValidFrameTimeMs: Long = 0L
    private var causalMinFrameTimeMs: Long = 0L

    fun onFrame(jpegB64: String, grayFrame: GrayFrame?, frameCapturedAtMs: Long): Boolean {
        synchronized(lock) {
            if (frameCapturedAtMs > minValidFrameTimeMs && frameCapturedAtMs >= latestFrameTimeMs) {
                latestJpegB64 = jpegB64
                latestGrayFrame = grayFrame
                latestFrameTimeMs = frameCapturedAtMs
                return true
            }
            return false
        }
    }

    fun clearAll(nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            latestJpegB64 = null
            latestGrayFrame = null
            latestFrameTimeMs = 0L
            minValidFrameTimeMs = max(minValidFrameTimeMs, nowMs)
        }
    }

    fun invalidateHardAtOrBefore(cutoffMs: Long) {
        if (cutoffMs <= 0L) return
        synchronized(lock) {
            if (cutoffMs > minValidFrameTimeMs) {
                minValidFrameTimeMs = cutoffMs
            }
            if (latestFrameTimeMs <= minValidFrameTimeMs) {
                latestJpegB64 = null
                latestGrayFrame = null
                latestFrameTimeMs = 0L
            }
        }
    }

    fun advanceCausalCutoff(cutoffMs: Long) {
        if (cutoffMs <= 0L) return
        synchronized(lock) {
            if (cutoffMs > causalMinFrameTimeMs) {
                causalMinFrameTimeMs = cutoffMs
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            latestJpegB64 = null
            latestGrayFrame = null
            latestFrameTimeMs = 0L
            minValidFrameTimeMs = 0L
            causalMinFrameTimeMs = 0L
        }
    }

    fun effectiveFreshMinTime(explicitMinFrameTimeMs: Long): Long = synchronized(lock) {
        max(explicitMinFrameTimeMs, causalMinFrameTimeMs)
    }

    fun tryGetStrictlyFresh(requiredMinTimeMs: Long): SelectedFrame? = synchronized(lock) {
        val b64 = latestJpegB64 ?: return null
        if (latestFrameTimeMs > minValidFrameTimeMs && latestFrameTimeMs >= max(requiredMinTimeMs, causalMinFrameTimeMs)) {
            SelectedFrame(b64, latestFrameTimeMs, unchangedAfterAction = false)
        } else {
            null
        }
    }

    fun tryGetValidFallback(hadCausalWait: Boolean): SelectedFrame? = synchronized(lock) {
        val b64 = latestJpegB64 ?: return null
        if (latestFrameTimeMs > minValidFrameTimeMs) {
            SelectedFrame(b64, latestFrameTimeMs, unchangedAfterAction = hadCausalWait)
        } else {
            null
        }
    }

    fun getValidGrayFrame(): GrayFrame? = synchronized(lock) {
        if (latestFrameTimeMs > minValidFrameTimeMs && latestFrameTimeMs >= causalMinFrameTimeMs) latestGrayFrame else null
    }
}

class ScreenCaptureManager(private val context: Context) {
    companion object {
        @Volatile
        internal var activeInstance: ScreenCaptureManager? = null
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null

    private var captureW = 720
    private var captureH = 1280

    private val frameBuffer = CausalFrameBuffer()
    @Volatile
    private var consecutiveBlackFrames: Int = 0
    private val causalListener: (Long) -> Unit = { cutoffMs ->
        frameBuffer.advanceCausalCutoff(cutoffMs)
    }

    fun isActive(): Boolean = projection != null && virtualDisplay != null

    fun start(resultCode: Int, data: Intent, onStopped: () -> Unit) {
        stop()

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)

        val scale = 720f / max(dm.widthPixels, dm.heightPixels).toFloat()
        captureW = max(240, (dm.widthPixels * scale).roundToInt())
        captureH = max(240, (dm.heightPixels * scale).roundToInt())

        val thread = HandlerThread("ScreenCapture").apply { start() }
        val h = Handler(thread.looper)
        handlerThread = thread
        handler = h

        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mgr.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("MediaProjection 获取失败")
        projection = mp

        // Mandatory on Android 14+ before createVirtualDisplay
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                AgentRuntime.log("CAP", "系统停止了屏幕录制授权")
                stop()
                onStopped()
            }
        }, h)

        val reader = ImageReader.newInstance(captureW, captureH, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r ->
            processIncomingFrame(r)
        }, h)
        imageReader = reader

        virtualDisplay = mp.createVirtualDisplay(
            "TouchLinkCapture",
            captureW,
            captureH,
            dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            h
        )
        activeInstance = this
        CausalFrameGate.registerListener(causalListener)
        AgentRuntime.log("CAP", "后台截屏已就绪 (${captureW}x${captureH}, 自动过滤黑屏帧)")
    }

    private fun processIncomingFrame(reader: ImageReader) {
        val frameCapturedAtMs = System.currentTimeMillis()
        val img = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        try {
            val plane = img.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * captureW

            val rawBmp = Bitmap.createBitmap(
                captureW + rowPadding / pixelStride,
                captureH,
                Bitmap.Config.ARGB_8888
            )
            try {
                rawBmp.copyPixelsFromBuffer(buffer)
                val bmp = if (rowPadding > 0) Bitmap.createBitmap(rawBmp, 0, 0, captureW, captureH) else rawBmp
                try {
                    if (isNearlyBlack(bmp)) {
                        consecutiveBlackFrames++
                        if (consecutiveBlackFrames >= 3) frameBuffer.clearAll()
                        return
                    }
                    consecutiveBlackFrames = 0
                    val grayFrame = runCatching { GrayFrame.fromBitmap(bmp, capturedAtMs = frameCapturedAtMs) }.getOrNull()
                    val baos = ByteArrayOutputStream()
                    if (!bmp.compress(Bitmap.CompressFormat.JPEG, 72, baos)) return
                    val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                    frameBuffer.onFrame(b64, grayFrame, frameCapturedAtMs)
                } finally {
                    if (bmp !== rawBmp) bmp.recycle()
                }
            } finally {
                rawBmp.recycle()
            }
        } catch (_: Throwable) {
            // Ignore transient surface resize frames
        } finally {
            img.close()
        }
    }

    private fun isNearlyBlack(bmp: Bitmap): Boolean {
        val stepX = max(1, bmp.width / 10)
        val stepY = max(1, bmp.height / 12)
        var sum = 0L
        var count = 0
        var y = stepY / 2
        while (y < bmp.height) {
            var x = stepX / 2
            while (x < bmp.width) {
                val p = bmp.getPixel(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                sum += (r + g + b) / 3
                count++
                x += stepX
            }
            y += stepY
        }
        return count > 0 && (sum / count) < 4L
    }

    fun clearCachedFrame() {
        frameBuffer.clearAll(System.currentTimeMillis())
    }

    fun invalidateFramesAtOrBefore(cutoffMs: Long) {
        frameBuffer.invalidateHardAtOrBefore(cutoffMs)
    }

    fun advanceCausalActionCutoff(cutoffMs: Long) {
        frameBuffer.advanceCausalCutoff(cutoffMs)
    }

    fun latestGrayFrame(): GrayFrame? = if (isActive()) frameBuffer.getValidGrayFrame() else null

    suspend fun captureJpegBase64(minFrameTimeMs: Long = 0L): String? {
        return captureFrameInternal(minFrameTimeMs)?.jpegB64
    }

    private suspend fun captureFrameInternal(minFrameTimeMs: Long): CausalFrameBuffer.SelectedFrame? {
        val effectiveMin = frameBuffer.effectiveFreshMinTime(minFrameTimeMs)
        if (effectiveMin > 0L) {
            repeat(8) {
                frameBuffer.tryGetStrictlyFresh(effectiveMin)?.let { return it }
                delay(45)
            }
            // If screen stayed visually static (VirtualDisplay emitted no new buffer), fall back to
            // valid non-blocked frame with unchanged flag instead of stalling 1.5s and returning null.
            return frameBuffer.tryGetValidFallback(hadCausalWait = true)
        }
        repeat(30) {
            frameBuffer.tryGetValidFallback(hadCausalWait = effectiveMin > 0L)?.let { return it }
            delay(50)
        }
        return null
    }

    suspend fun captureWithStatus(minFrameTimeMs: Long = 0L): com.touchlink.android.a11y.ScreenshotCaptureResult {
        if (!isActive()) {
            return com.touchlink.android.a11y.ScreenshotCaptureResult(null, "media_projection_inactive", false)
        }
        val selected = captureFrameInternal(minFrameTimeMs = minFrameTimeMs)
        val blocked = selected == null && consecutiveBlackFrames >= 3
        return com.touchlink.android.a11y.ScreenshotCaptureResult(
            jpegBase64 = selected?.jpegB64,
            source = "media_projection",
            blocked = blocked,
            capturedAtMs = selected?.capturedAtMs ?: 0L,
            frameUnchangedAfterAction = selected?.unchangedAfterAction ?: false,
        )
    }

    fun stop() {
        CausalFrameGate.unregisterListener(causalListener)
        if (activeInstance === this) {
            activeInstance = null
        }
        frameBuffer.reset()
        consecutiveBlackFrames = 0
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.setOnImageAvailableListener(null, null) }
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { projection?.stop() }
        projection = null
        runCatching { handlerThread?.quitSafely() }
        handlerThread = null
        handler = null
    }
}
