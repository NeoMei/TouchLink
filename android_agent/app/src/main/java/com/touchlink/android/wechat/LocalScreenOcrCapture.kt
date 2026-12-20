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
import com.touchlink.android.overlay.CaptureOverlayGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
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
        afterCaptureCheck: (() -> Unit)? = null,
        overlayGate: CaptureOverlayGate? = null,
    ): List<OcrLineBlock> {
        if (settleDelayMs > 0) {
            delay(settleDelayMs)
        }
        currentCoroutineContext().ensureActive()
        beforeCaptureCheck?.invoke()
        currentCoroutineContext().ensureActive()
        val (bitmap, captureW, captureH) = if (overlayGate != null) {
            overlayGate.withOverlayTemporarilyHidden {
                beforeCaptureCheck?.invoke()
                currentCoroutineContext().ensureActive()
                captureSingleBitmapOnce(context, resultCode, projectionData, timeoutMs)
            }
        } else {
            captureSingleBitmapOnce(context, resultCode, projectionData, timeoutMs)
        }
        try {
            afterCaptureCheck?.invoke()
            currentCoroutineContext().ensureActive()
        } catch (t: Throwable) {
            if (!bitmap.isRecycled) {
                runCatching { bitmap.recycle() }
            }
            throw t
        }
        return recognizeOnDevice(bitmap, captureW, captureH)
    }

    private suspend fun captureSingleBitmapOnce(
        context: Context,
        resultCode: Int,
        projectionData: Intent,
        timeoutMs: Long,
    ): Triple<Bitmap, Int, Int> = withContext(Dispatchers.Default) {
        coroutineContext.ensureActive()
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
        val closed = AtomicBoolean(false)
        val captureLock = Any()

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
                synchronized(captureLock) {
                    if (closed.get() || capturedRef.get() != null) return@setOnImageAvailableListener
                    val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                    var rawBmp: Bitmap? = null
                    var bmp: Bitmap? = null
                    try {
                        val plane = img.planes[0]
                        val buffer = plane.buffer
                        val pixelStride = plane.pixelStride
                        val rowStride = plane.rowStride
                        val rowPadding = rowStride - pixelStride * w
                        rawBmp = Bitmap.createBitmap(
                            w + rowPadding / pixelStride,
                            h,
                            Bitmap.Config.ARGB_8888,
                        )
                        rawBmp.copyPixelsFromBuffer(buffer)
                        bmp = if (rowPadding > 0) {
                            Bitmap.createBitmap(rawBmp, 0, 0, w, h).also { rawBmp.recycle() }
                        } else {
                            rawBmp
                        }
                        if (closed.get() || isNearlyBlack(bmp)) {
                            bmp.recycle()
                        } else if (!capturedRef.compareAndSet(null, bmp)) {
                            bmp.recycle()
                        }
                    } catch (_: Throwable) {
                        bmp?.let { if (!it.isRecycled) runCatching { it.recycle() } }
                        rawBmp?.let { if (it !== bmp && !it.isRecycled) runCatching { it.recycle() } }
                    } finally {
                        runCatching { img.close() }
                    }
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
            coroutineContext.ensureActive()
            val finalBmp = capturedRef.getAndSet(null)
                ?: throw IllegalStateException("OCR_FRAME_TIMEOUT: 未采集到有效非黑屏画面，请确认屏幕上已显示微信内容后重试")
            if (!coroutineContext.isActive) {
                runCatching { if (!finalBmp.isRecycled) finalBmp.recycle() }
                coroutineContext.ensureActive()
            }
            Triple(finalBmp, w, h)
        } finally {
            closed.set(true)
            runCatching { virtualDisplay?.release() }
            synchronized(captureLock) {
                runCatching { reader?.setOnImageAvailableListener(null, null) }
                runCatching { reader?.close() }
                capturedRef.getAndSet(null)?.let { leftover ->
                    runCatching { if (!leftover.isRecycled) leftover.recycle() }
                }
            }
            runCatching { projection?.stop() }
            runCatching { thread.quitSafely() }
        }
    }

    private suspend fun recognizeOnDevice(
        bitmap: Bitmap,
        widthPx: Int,
        heightPx: Int,
    ): List<OcrLineBlock> = recognizeWithDriver(
        widthPx = widthPx,
        heightPx = heightPx,
        pixelReader = { px, py -> bitmap.getPixel(px, py) },
        recycleBitmap = {
            if (!bitmap.isRecycled) bitmap.recycle()
        },
        startRecognition = { isSubscribed, onTerminal ->
            val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            try {
                val image = InputImage.fromBitmap(bitmap, 0)
                recognizer.process(image)
                    .addOnCompleteListener { task ->
                        val closeRecognizer = {
                            runCatching { recognizer.close() }
                            Unit
                        }
                        try {
                            if (!isSubscribed()) {
                                onTerminal(null, closeRecognizer)
                                return@addOnCompleteListener
                            }
                            if (task.isSuccessful) {
                                val out = mutableListOf<OcrLineBlock>()
                                val result = task.result
                                for (block in result.textBlocks) {
                                    if (!isSubscribed()) {
                                        onTerminal(null, closeRecognizer)
                                        return@addOnCompleteListener
                                    }
                                    for (line in block.lines) {
                                        val txt = line.text.trim()
                                        val box = line.boundingBox ?: continue
                                        if (txt.isEmpty() || box.width() <= 0 || box.height() <= 0) continue
                                        val x1 = ((box.left.coerceIn(0, widthPx) * 1000) / widthPx).coerceIn(0, 1000)
                                        val y1 = ((box.top.coerceIn(0, heightPx) * 1000) / heightPx).coerceIn(0, 1000)
                                        val x2 = ((box.right.coerceIn(0, widthPx) * 1000) / widthPx).coerceIn(0, 1000)
                                        val y2 = ((box.bottom.coerceIn(0, heightPx) * 1000) / heightPx).coerceIn(0, 1000)
                                        if (x2 > x1 && y2 > y1) {
                                            val conf = line.confidence.takeIf { !it.isNaN() && it > 0f } ?: 1.0f
                                            out.add(OcrLineBlock(text = txt, boundsNorm = intArrayOf(x1, y1, x2, y2), confidence = conf))
                                        }
                                    }
                                }
                                onTerminal(Result.success(out), closeRecognizer)
                            } else if (task.isCanceled) {
                                onTerminal(
                                    Result.failure(CancellationException("OCR recognition task cancelled")),
                                    closeRecognizer,
                                )
                            } else {
                                onTerminal(
                                    Result.failure(task.exception ?: IllegalStateException("OCR_RECOGNITION_FAILED")),
                                    closeRecognizer,
                                )
                            }
                        } catch (t: Throwable) {
                            onTerminal(Result.failure(t), closeRecognizer)
                        }
                    }
            } catch (t: Throwable) {
                runCatching { recognizer.close() }
                throw t
            }
        },
    )

    internal suspend fun recognizeWithDriver(
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        recycleBitmap: () -> Unit,
        startRecognition: (
            isSubscribed: () -> Boolean,
            onTerminal: (outcome: Result<List<OcrLineBlock>>?, closeRecognizer: () -> Unit) -> Unit,
        ) -> Unit,
    ): List<OcrLineBlock> = suspendCancellableCoroutine { cont ->
        val cancelled = AtomicBoolean(false)
        val bitmapReleased = AtomicBoolean(false)
        fun releaseBitmapOnce() {
            if (bitmapReleased.compareAndSet(false, true)) {
                runCatching { recycleBitmap() }
            }
        }
        fun isSubscribed(): Boolean = !cancelled.get() && cont.isActive

        cont.invokeOnCancellation {
            cancelled.set(true)
        }

        if (!isSubscribed()) {
            releaseBitmapOnce()
            return@suspendCancellableCoroutine
        }

        val terminalHandled = AtomicBoolean(false)
        val onTerminal: (Result<List<OcrLineBlock>>?, () -> Unit) -> Unit = { outcome, closeRecognizer ->
            if (terminalHandled.compareAndSet(false, true)) {
                var segmented: List<OcrLineBlock>? = null
                var failure: Throwable? = null
                try {
                    if (isSubscribed() && outcome != null) {
                        outcome.fold(
                            onSuccess = { blocks ->
                                if (isSubscribed()) {
                                    segmented = assignBubbleContainersFromSampler(
                                        blocks = blocks,
                                        widthPx = widthPx,
                                        heightPx = heightPx,
                                        pixelReader = pixelReader,
                                    )
                                }
                            },
                            onFailure = { err ->
                                failure = err
                            },
                        )
                    }
                } catch (t: Throwable) {
                    failure = t
                } finally {
                    runCatching { closeRecognizer() }
                    releaseBitmapOnce()
                }
                if (isSubscribed()) {
                    val err = failure
                    if (err != null) {
                        if (err is CancellationException) {
                            cont.cancel(err)
                        } else {
                            cont.resumeWithException(err)
                        }
                    } else if (segmented != null) {
                        cont.resume(segmented!!)
                    }
                }
            } else {
                runCatching { closeRecognizer() }
                releaseBitmapOnce()
            }
        }

        try {
            startRecognition(::isSubscribed, onTerminal)
        } catch (t: Throwable) {
            if (terminalHandled.compareAndSet(false, true)) {
                releaseBitmapOnce()
                if (isSubscribed()) {
                    if (t is CancellationException) {
                        cont.cancel(t)
                    } else {
                        cont.resumeWithException(t)
                    }
                }
            }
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

    internal fun assignBubbleContainersFromSampler(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
    ): List<OcrLineBlock> {
        if (blocks.isEmpty() || widthPx <= 0 || heightPx <= 0) return blocks
        fun readNorm(nx: Int, ny: Int): Int {
            val px = ((nx.coerceIn(0, 999) * widthPx) / 1000).coerceIn(0, widthPx - 1)
            val py = ((ny.coerceIn(0, 999) * heightPx) / 1000).coerceIn(0, heightPx - 1)
            return pixelReader(px, py)
        }
        fun rgbDist(c1: Int, c2: Int): Int {
            val r = abs(((c1 shr 16) and 0xFF) - ((c2 shr 16) and 0xFF))
            val g = abs(((c1 shr 8) and 0xFF) - ((c2 shr 8) and 0xFF))
            val b = abs((c1 and 0xFF) - (c2 and 0xFF))
            return r + g + b
        }
        fun classifyMessageSide(b: IntArray): Int {
            if (b.size != 4) return 0
            val x1 = b[0].coerceIn(0, 1000)
            val x2 = b[2].coerceIn(0, 1000)
            val cx = (x1 + x2) / 2
            val ml = x1
            val mr = 1000 - x2
            if (abs(ml - mr) <= 45 && cx in 310..690) return 0
            if (ml <= 235 && mr >= ml + 45 && x2 <= 855) return 1
            if (mr <= 235 && ml >= mr + 45 && x1 >= 145) return 2
            return 0
        }
        fun sampleCanvasRgb(side: Int, cy: Int): Int? {
            val gx = if (side == 1) 920 else 80
            val c1 = readNorm(gx, (cy - 4).coerceIn(0, 999))
            val c2 = readNorm(gx, cy.coerceIn(0, 999))
            val c3 = readNorm(gx, (cy + 4).coerceIn(0, 999))
            return if (rgbDist(c1, c2) <= 24 && rgbDist(c2, c3) <= 24 && rgbDist(c1, c3) <= 24) c2 else null
        }
        fun sampleBubbleRgb(b: IntArray, canvasRgb: Int): Int? {
            val cy = ((b[1] + b[3]) / 2).coerceIn(0, 999)
            val midX = ((b[0] + b[2]) / 2).coerceIn(0, 999)
            val candidates = listOf(
                readNorm((b[0] - 8).coerceIn(0, 999), cy),
                readNorm((b[2] + 8).coerceIn(0, 999), cy),
                readNorm(midX, (b[1] - 4).coerceIn(0, 999)),
                readNorm(midX, (b[3] + 4).coerceIn(0, 999)),
            ).filter { rgbDist(it, canvasRgb) >= 24 }
            if (candidates.size < 2) return null
            for (c in candidates) {
                if (candidates.count { rgbDist(it, c) <= 24 } >= 2) return c
            }
            return null
        }
        fun hasContinuousInteriorGap(
            prev: IntArray,
            curr: IntArray,
            side: Int,
            bubbleRgb: Int,
            canvasRgb: Int,
        ): Boolean {
            val startY = (prev[3] + 1).coerceAtMost(curr[1])
            val endY = (curr[1] - 1).coerceAtLeast(startY)
            val overlapLeft = maxOf(prev[0], curr[0])
            val overlapRight = minOf(prev[2], curr[2])
            if (overlapRight <= overlapLeft + 10) return false
            val xs = listOf(
                (overlapLeft + 8).coerceIn(0, 999),
                ((overlapLeft + overlapRight) / 2).coerceIn(0, 999),
                (overlapRight - 8).coerceIn(0, 999),
            )
            val padEdgeX = if (side == 1) {
                (overlapLeft - 6).coerceIn(0, 999)
            } else {
                (overlapRight + 6).coerceIn(0, 999)
            }
            val step = ((endY - startY) / 4).coerceAtLeast(1)
            var y = startY
            while (y <= endY) {
                var mismatchCount = 0
                for (x in xs) {
                    val px = readNorm(x, y)
                    if (rgbDist(px, canvasRgb) <= 24 || rgbDist(px, bubbleRgb) > 28) {
                        mismatchCount++
                    }
                }
                if (mismatchCount >= 2) return false
                val edgePx = readNorm(padEdgeX, y)
                if (rgbDist(edgePx, canvasRgb) <= 24 || rgbDist(edgePx, bubbleRgb) > 30) {
                    return false
                }
                if (y == endY) break
                y = (y + step).coerceAtMost(endY)
            }
            return true
        }

        val indexed = blocks.mapIndexed { idx, blk -> idx to blk }
            .filter { (_, blk) -> blk.text.trim().isNotEmpty() && blk.boundsNorm.size == 4 }
            .sortedWith(compareBy<Pair<Int, OcrLineBlock>> { it.second.boundsNorm[1] }.thenBy { it.second.boundsNorm[0] })

        data class LineColorMeta(
            val origIdx: Int,
            val side: Int,
            val canvasRgb: Int?,
            val bubbleRgb: Int?,
        )

        val metas = indexed.map { (origIdx, blk) ->
            val b = blk.boundsNorm
            val cy = (b[1] + b[3]) / 2
            val side = if (cy in 145..865) classifyMessageSide(b) else 0
            if (side == 0) {
                LineColorMeta(origIdx, 0, null, null)
            } else {
                val canvas = sampleCanvasRgb(side, cy)
                val bubble = if (canvas != null) sampleBubbleRgb(b, canvas) else null
                LineColorMeta(origIdx, side, canvas, bubble)
            }
        }

        val groupAssignments = IntArray(indexed.size) { -1 }
        val groupBounds = HashMap<Int, IntArray>()
        var nextGroupId = 1

        for (i in indexed.indices) {
            val meta = metas[i]
            val blk = indexed[i].second
            if (meta.side == 0 || meta.canvasRgb == null || meta.bubbleRgb == null) {
                continue
            }
            var joinedGroup = -1
            if (i > 0) {
                val prevMeta = metas[i - 1]
                val prevBlk = indexed[i - 1].second
                if (prevMeta.side == meta.side &&
                    prevMeta.canvasRgb != null &&
                    prevMeta.bubbleRgb != null &&
                    groupAssignments[i - 1] > 0 &&
                    rgbDist(prevMeta.bubbleRgb, meta.bubbleRgb) <= 24
                ) {
                    val gapY = blk.boundsNorm[1] - prevBlk.boundsNorm[3]
                    val leftDiff = abs(blk.boundsNorm[0] - prevBlk.boundsNorm[0])
                    val rightDiff = abs(blk.boundsNorm[2] - prevBlk.boundsNorm[2])
                    val aligned = leftDiff <= 45 || (meta.side == 2 && rightDiff <= 45)
                    if (gapY in -8..30 && aligned &&
                        hasContinuousInteriorGap(prevBlk.boundsNorm, blk.boundsNorm, meta.side, meta.bubbleRgb, meta.canvasRgb)
                    ) {
                        joinedGroup = groupAssignments[i - 1]
                    }
                }
            }
            val gid = if (joinedGroup > 0) joinedGroup else nextGroupId++
            groupAssignments[i] = gid
            val curBox = intArrayOf(
                (blk.boundsNorm[0] - 12).coerceIn(0, 1000),
                (blk.boundsNorm[1] - 10).coerceIn(0, 1000),
                (blk.boundsNorm[2] + 12).coerceIn(0, 1000),
                (blk.boundsNorm[3] + 10).coerceIn(0, 1000),
            )
            val existing = groupBounds[gid]
            if (existing == null) {
                groupBounds[gid] = curBox
            } else {
                existing[0] = minOf(existing[0], curBox[0])
                existing[1] = minOf(existing[1], curBox[1])
                existing[2] = maxOf(existing[2], curBox[2])
                existing[3] = maxOf(existing[3], curBox[3])
            }
        }

        val result = blocks.toMutableList()
        for (i in indexed.indices) {
            val gid = groupAssignments[i]
            if (gid > 0) {
                val origIdx = indexed[i].first
                val bBox = groupBounds[gid]
                result[origIdx] = blocks[origIdx].copy(
                    bubbleId = "ocr_b_$gid",
                    bubbleBoundsNorm = bBox?.copyOf(),
                    hasBubbleContainerProof = true,
                )
            }
        }
        return result
    }
}
