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
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

class ScreenCaptureManager(private val context: Context) {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null

    private var captureW = 720
    private var captureH = 1280

    private val frameLock = Any()
    @Volatile
    private var latestJpegB64: String? = null
    @Volatile
    private var latestFrameTimeMs: Long = 0L
    @Volatile
    private var minValidFrameTimeMs: Long = 0L
    @Volatile
    private var consecutiveBlackFrames: Int = 0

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
            rawBmp.copyPixelsFromBuffer(buffer)
            val bmp = if (rowPadding > 0) {
                Bitmap.createBitmap(rawBmp, 0, 0, captureW, captureH).also { rawBmp.recycle() }
            } else {
                rawBmp
            }

            // Skip transient pure-black transition frames
            if (isNearlyBlack(bmp)) {
                consecutiveBlackFrames++
                bmp.recycle()
                return
            }
            consecutiveBlackFrames = 0

            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 72, baos)
            bmp.recycle()

            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            synchronized(frameLock) {
                if (frameCapturedAtMs > minValidFrameTimeMs) {
                    latestJpegB64 = b64
                    latestFrameTimeMs = frameCapturedAtMs
                }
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
        synchronized(frameLock) {
            latestJpegB64 = null
            latestFrameTimeMs = 0L
            minValidFrameTimeMs = max(minValidFrameTimeMs, System.currentTimeMillis())
        }
    }

    fun invalidateFramesAtOrBefore(cutoffMs: Long) {
        if (cutoffMs <= 0L) return
        synchronized(frameLock) {
            if (cutoffMs > minValidFrameTimeMs) {
                minValidFrameTimeMs = cutoffMs
            }
            if (latestFrameTimeMs <= minValidFrameTimeMs) {
                latestJpegB64 = null
                latestFrameTimeMs = 0L
            }
        }
    }

    suspend fun captureJpegBase64(minFrameTimeMs: Long = 0L): String? {
        if (minFrameTimeMs > 0L) {
            repeat(8) {
                val fresh = synchronized(frameLock) {
                    if (latestFrameTimeMs >= minFrameTimeMs && latestFrameTimeMs > minValidFrameTimeMs) latestJpegB64 else null
                }
                if (fresh != null) {
                    return fresh
                }
                delay(45)
            }
        }
        repeat(30) {
            val cached = synchronized(frameLock) {
                if (latestFrameTimeMs > minValidFrameTimeMs) latestJpegB64 else null
            }
            if (cached != null) {
                return cached
            }
            delay(50)
        }
        return null
    }

    suspend fun captureWithStatus(minFrameTimeMs: Long = 0L): com.touchlink.android.a11y.ScreenshotCaptureResult {
        if (!isActive()) {
            return com.touchlink.android.a11y.ScreenshotCaptureResult(null, "media_projection_inactive", false)
        }
        val b64 = captureJpegBase64(minFrameTimeMs = minFrameTimeMs)
        val blocked = b64 == null && consecutiveBlackFrames >= 3
        return com.touchlink.android.a11y.ScreenshotCaptureResult(
            jpegBase64 = b64,
            source = "media_projection",
            blocked = blocked,
        )
    }

    fun stop() {
        synchronized(frameLock) {
            latestJpegB64 = null
            latestFrameTimeMs = 0L
            minValidFrameTimeMs = 0L
            consecutiveBlackFrames = 0
        }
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
