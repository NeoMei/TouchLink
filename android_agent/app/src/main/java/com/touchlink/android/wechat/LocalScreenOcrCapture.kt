package com.touchlink.android.wechat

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
import android.util.DisplayMetrics
import android.view.WindowManager
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.touchlink.android.agent.AgentRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max

/**
 * Privacy-preserving, one-time-consented on-device screen capture & offline OCR extractor.
 *
 * Guarantees:
 * - Only invoked after an explicit one-time Android MediaProjection user consent.
 * - Captures at most ONE non-black frame, immediately stops & releases MediaProjection,
 *   VirtualDisplay and ImageReader, and immediately recycles the in-memory Bitmap.
 * - Runs ML Kit Chinese Text Recognition strictly on-device; zero images or non-target screen text
 *   ever leave the device or hit disk.
 */
object LocalScreenOcrCapture {

    suspend fun captureSingleFrameAndRecognize(
        context: Context,
        resultCode: Int,
        projectionData: Intent,
        settleDelayMs: Long = 550L,
        timeoutMs: Long = 4000L,
        beforeCaptureCheck: (() -> Unit)? = null,
    ): List<OcrLineBlock> {
        if (settleDelayMs > 0) {
            delay(settleDelayMs)
        }
        beforeCaptureCheck?.invoke()
        val (bitmap, captureW, captureH) = captureSingleBitmapOnce(context, resultCode, projectionData, timeoutMs)
        try {
            return recognizeOnDevice(bitmap, captureW, captureH)
        } finally {
            runCatching {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    private suspend fun captureSingleBitmapOnce(
        context: Context,
        resultCode: Int,
        projectionData: Intent,
        timeoutMs: Long,
    ): Triple<Bitmap, Int, Int> = withContext(Dispatchers.Default) {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        val w = max(360, dm.widthPixels)
        val h = max(640, dm.heightPixels)

        val thread = HandlerThread("TouchLinkOneShotOcr").apply { start() }
        val handler = Handler(thread.looper)
        var projection: MediaProjection? = null
        var reader: ImageReader? = null
        var virtualDisplay: VirtualDisplay? = null
        val capturedRef = AtomicReference<Bitmap?>(null)

        try {
            val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mgr.getMediaProjection(resultCode, projectionData)
                ?: throw IllegalStateException("MEDIA_PROJECTION_UNAVAILABLE: 单次屏幕采集句柄获取失败")
            projection = mp

            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    AgentRuntime.log("OCR", "单次屏幕采集授权已结束释放")
                }
            }, handler)

            val imgReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            reader = imgReader
            imgReader.setOnImageAvailableListener({ r ->
                if (capturedRef.get() != null) return@setOnImageAvailableListener
                val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    val plane = img.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * w
                    val rawBmp = Bitmap.createBitmap(
                        w + rowPadding / pixelStride,
                        h,
                        Bitmap.Config.ARGB_8888,
                    )
                    rawBmp.copyPixelsFromBuffer(buffer)
                    val bmp = if (rowPadding > 0) {
                        Bitmap.createBitmap(rawBmp, 0, 0, w, h).also { rawBmp.recycle() }
                    } else {
                        rawBmp
                    }
                    if (isNearlyBlack(bmp)) {
                        bmp.recycle()
                    } else if (!capturedRef.compareAndSet(null, bmp)) {
                        bmp.recycle()
                    }
                } catch (_: Throwable) {
                    // Ignore transient resize frame
                } finally {
                    img.close()
                }
            }, handler)

            virtualDisplay = mp.createVirtualDisplay(
                "TouchLinkOneShotOcr",
                w,
                h,
                dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imgReader.surface,
                null,
                handler,
            )

            val deadline = System.currentTimeMillis() + timeoutMs
            while (capturedRef.get() == null && System.currentTimeMillis() < deadline) {
                delay(60L)
            }
            val finalBmp = capturedRef.getAndSet(null)
                ?: throw IllegalStateException("OCR_FRAME_TIMEOUT: 未采集到有效非黑屏画面，请确认屏幕上已显示微信内容后重试")
            Triple(finalBmp, w, h)
        } finally {
            runCatching { reader?.setOnImageAvailableListener(null, null) }
            runCatching { virtualDisplay?.release() }
            runCatching { reader?.close() }
            runCatching { projection?.stop() }
            runCatching { thread.quitSafely() }
        }
    }

    private suspend fun recognizeOnDevice(
        bitmap: Bitmap,
        widthPx: Int,
        heightPx: Int,
    ): List<OcrLineBlock> = suspendCancellableCoroutine { cont ->
        val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { result ->
                val out = mutableListOf<OcrLineBlock>()
                for (block in result.textBlocks) {
                    for (line in block.lines) {
                        val txt = line.text.trim()
                        val box = line.boundingBox ?: continue
                        if (txt.isEmpty() || box.width() <= 0 || box.height() <= 0) continue
                        val x1 = ((box.left.coerceIn(0, widthPx) * 1000) / widthPx).coerceIn(0, 1000)
                        val y1 = ((box.top.coerceIn(0, heightPx) * 1000) / heightPx).coerceIn(0, 1000)
                        val x2 = ((box.right.coerceIn(0, widthPx) * 1000) / widthPx).coerceIn(0, 1000)
                        val y2 = ((box.bottom.coerceIn(0, heightPx) * 1000) / heightPx).coerceIn(0, 1000)
                        if (x2 > x1 && y2 > y1) {
                            out.add(OcrLineBlock(text = txt, boundsNorm = intArrayOf(x1, y1, x2, y2)))
                        }
                    }
                }
                runCatching { recognizer.close() }
                if (cont.isActive) cont.resume(out)
            }
            .addOnFailureListener { exc ->
                runCatching { recognizer.close() }
                if (cont.isActive) cont.resumeWithException(exc)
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
}
