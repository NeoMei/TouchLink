package com.touchlink.android.wechat

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.util.Log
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
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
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

    internal const val PIXEL_FORMAT_RGBA_8888 = 1
    internal const val MAX_FRAME_PIXELS = 67_108_864L
    internal const val DEFAULT_SECOND_PASS_TIMEOUT_MS = 1500L
    internal const val COLD_SECOND_PASS_INIT_TIMEOUT_MS = 3000L
    private const val LOG_TAG = "TouchLinkOcr"

    internal data class SecondaryLineResult(
        val text: String,
        val confidence: Float,
    )

    internal interface SecondaryLineVerifier : AutoCloseable {
        fun cancel() {}
        fun recognizeLine(
            widthPx: Int,
            heightPx: Int,
            pixelReader: (px: Int, py: Int) -> Int,
            boundsNorm: IntArray,
        ): SecondaryLineResult?

        fun recognizeLineExact(
            widthPx: Int,
            heightPx: Int,
            pixelReader: (px: Int, py: Int) -> Int,
            boundsNorm: IntArray,
        ): SecondaryLineResult? = recognizeLine(
            widthPx = widthPx,
            heightPx = heightPx,
            pixelReader = pixelReader,
            boundsNorm = boundsNorm,
        )
    }

    private class RefCountedResource(
        private val onRelease: () -> Unit,
    ) {
        private val refs = AtomicInteger(1)
        private val released = AtomicBoolean(false)

        fun tryRetain(): Boolean {
            while (true) {
                val cur = refs.get()
                if (cur <= 0) return false
                if (refs.compareAndSet(cur, cur + 1)) return true
            }
        }

        fun release() {
            val rem = refs.decrementAndGet()
            if (rem <= 0 && released.compareAndSet(false, true)) {
                runCatching { onRelease() }
            }
        }
    }

    private val secondPassInFlight = AtomicBoolean(false)

    private val secondPassExecutor = ThreadPoolExecutor(
        1,
        1,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(1),
    ) { runnable ->
        Thread(runnable, "TouchLinkSecondOcr").apply { isDaemon = true }
    }.apply {
        allowCoreThreadTimeOut(true)
    }

    private val secondPassTimer = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "TouchLinkSecondOcrTimer").apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
    }

    internal fun sanitizeOcrConfidence(rawConfidence: Float): Float =
        if (rawConfidence.isFinite() && rawConfidence in 0.0f..1.0f) rawConfidence else 0.0f

    internal fun isEligibleForSecondPass(confidence: Float): Boolean =
        confidence.isFinite() && confidence > 0.0f && confidence < WeChatChatBackfillVerifier.MIN_OCR_CONFIDENCE

    internal fun openOptionalSecondPassVerifier(context: Context): SecondaryLineVerifier? {
        return runCatching {
            val clazz = Class.forName("com.touchlink.android.wechat.PpOcrV4LineVerifier")
            val method = clazz.getMethod("open", Context::class.java)
            method.invoke(null, context.applicationContext ?: context) as? SecondaryLineVerifier
        }.getOrNull()
    }

    internal suspend fun corroborateLowConfidenceBlocks(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        verifier: SecondaryLineVerifier?,
        perStageTimeoutMs: Long = 1500L,
    ): List<OcrLineBlock> {
        if (verifier == null || blocks.isEmpty() || widthPx <= 0 || heightPx <= 0) return blocks
        return corroborateLowConfidenceBlocksWithFactory(
            blocks = blocks,
            widthPx = widthPx,
            heightPx = heightPx,
            pixelReader = pixelReader,
            verifierFactory = { verifier },
            closeVerifierInWorker = false,
            perStageTimeoutMs = perStageTimeoutMs,
        )
    }

    private fun shouldConsiderProfileRecheck(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
    ): Boolean = WeChatChatBackfillVerifier.shouldConsiderProfileIdRecheck(blocks) ||
        WeChatChatBackfillVerifier.shouldConsiderProfileTitleRecheck(
            blocks = blocks,
            widthPx = widthPx,
            heightPx = heightPx,
            pixelReader = pixelReader,
        )

    private fun needsSecondPass(block: OcrLineBlock, recheckMeId: Boolean): Boolean =
        isEligibleForSecondPass(block.confidence) ||
            (recheckMeId && WeChatChatBackfillVerifier.hasValidHighConfidence(block.confidence) &&
                WeChatChatBackfillVerifier.hasSpuriousIdStroke(block))

    private suspend fun corroborateLowConfidenceBlocksWithFactory(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        verifierFactory: () -> SecondaryLineVerifier?,
        closeVerifierInWorker: Boolean,
        perStageTimeoutMs: Long = DEFAULT_SECOND_PASS_TIMEOUT_MS,
        initTimeoutMs: Long = 0L,
        bitmapLease: RefCountedResource? = null,
        recheckMeId: Boolean = false,
        runBubbleAndProfileRecheck: Boolean = false,
    ): List<OcrLineBlock> {
        if (blocks.isEmpty() || widthPx <= 0 || heightPx <= 0) return blocks
        val shouldCheckProfile = runBubbleAndProfileRecheck &&
            shouldConsiderProfileRecheck(blocks, widthPx, heightPx, pixelReader)
        if (blocks.none { needsSecondPass(it, recheckMeId) } && !shouldCheckProfile) {
            return if (runBubbleAndProfileRecheck) {
                assignBubbleContainersFromSampler(blocks, widthPx, heightPx, pixelReader)
            } else {
                blocks
            }
        }
        coroutineContext.ensureActive()
        if (!secondPassInFlight.compareAndSet(false, true)) {
            return blocks
        }
        val workerRetainedBitmap = if (bitmapLease != null) {
            if (!bitmapLease.tryRetain()) {
                secondPassInFlight.set(false)
                return blocks
            }
            true
        } else {
            false
        }

        val aborted = AtomicBoolean(false)
        val activeVerifierRef = AtomicReference<SecondaryLineVerifier?>(null)
        fun abortActiveWork() {
            val active = synchronized(activeVerifierRef) {
                aborted.set(true)
                activeVerifierRef.get()
            }
            active?.let { v ->
                runCatching { v.cancel() }
            }
        }

        return suspendCancellableCoroutine { cont ->
            val resumed = AtomicBoolean(false)
            val timerLock = Any()
            var timerDisposed = false
            val timerFutureRef = AtomicReference<ScheduledFuture<*>?>(null)

            fun cancelScheduledTimerLocked() {
                timerFutureRef.getAndSet(null)?.cancel(false)
            }

            fun disposeTimer() {
                synchronized(timerLock) {
                    timerDisposed = true
                    cancelScheduledTimerLocked()
                }
            }

            fun finishCaller(result: List<OcrLineBlock>) {
                if (resumed.compareAndSet(false, true)) {
                    disposeTimer()
                    if (cont.isActive) {
                        cont.resume(result)
                    }
                }
            }

            fun scheduleStageTimerLocked(delayMs: Long): Boolean {
                if (timerDisposed || aborted.get() || resumed.get()) return false
                val handle = runCatching {
                    secondPassTimer.schedule(
                        {
                            abortActiveWork()
                            finishCaller(blocks)
                        },
                        delayMs,
                        TimeUnit.MILLISECONDS,
                    )
                }.getOrNull() ?: return false
                timerFutureRef.set(handle)
                if (timerDisposed || aborted.get() || resumed.get()) {
                    cancelScheduledTimerLocked()
                    return false
                }
                return true
            }

            cont.invokeOnCancellation {
                resumed.set(true)
                disposeTimer()
                abortActiveWork()
            }

            if (cont.isCancelled) {
                if (workerRetainedBitmap) {
                    bitmapLease?.release()
                }
                secondPassInFlight.set(false)
                return@suspendCancellableCoroutine
            }

            val effTimeoutMs = perStageTimeoutMs.coerceAtLeast(1L)
            val initBudgetMs = initTimeoutMs.coerceAtLeast(0L)
            val initialStageMs = if (initBudgetMs > 0L) initBudgetMs else effTimeoutMs
            val armedInitial = synchronized(timerLock) {
                scheduleStageTimerLocked(initialStageMs)
            }
            if (!armedInitial) {
                if (workerRetainedBitmap) {
                    bitmapLease?.release()
                }
                secondPassInFlight.set(false)
                finishCaller(blocks)
                return@suspendCancellableCoroutine
            }

            try {
                secondPassExecutor.execute {
                    var openedVerifier: SecondaryLineVerifier? = null
                    var output: List<OcrLineBlock> = blocks
                    try {
                        if (!aborted.get()) {
                            openedVerifier = runCatching { verifierFactory() }.getOrNull()
                            if (openedVerifier != null) {
                                val canUse = synchronized(activeVerifierRef) {
                                    if (aborted.get()) {
                                        false
                                    } else {
                                        activeVerifierRef.set(openedVerifier)
                                        true
                                    }
                                }
                                val timerReady = if (canUse && initBudgetMs > 0L) {
                                    val armedInfer = synchronized(timerLock) {
                                        cancelScheduledTimerLocked()
                                        scheduleStageTimerLocked(effTimeoutMs)
                                    }
                                    if (!armedInfer) {
                                        abortActiveWork()
                                        false
                                    } else {
                                        true
                                    }
                                } else {
                                    canUse
                                }
                                if (timerReady) {
                                    val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effTimeoutMs)
                                    var remainingLines = PpOcrV4Codec.MAX_SECOND_PASS_LINES
                                    output = blocks.map { block ->
                                        if (aborted.get() ||
                                            System.nanoTime() >= deadlineNs ||
                                            remainingLines <= 0 ||
                                            !needsSecondPass(block, recheckMeId)
                                        ) {
                                            block
                                        } else {
                                            remainingLines--
                                            val sec = runCatching {
                                                openedVerifier.recognizeLine(
                                                    widthPx = widthPx,
                                                    heightPx = heightPx,
                                                    pixelReader = pixelReader,
                                                    boundsNorm = block.boundsNorm,
                                                )
                                            }.getOrNull()
                                            if (sec == null || aborted.get()) {
                                                block
                                            } else {
                                                block.copy(
                                                    secondaryText = sec.text.trim(),
                                                    secondaryConfidence = sanitizeOcrConfidence(sec.confidence),
                                                )
                                            }
                                        }
                                    }
                                    if (runBubbleAndProfileRecheck && !aborted.get()) {
                                        val segmentedOutput = assignBubbleContainersFromSampler(
                                            blocks = output,
                                            widthPx = widthPx,
                                            heightPx = heightPx,
                                            pixelReader = pixelReader,
                                        )
                                        var remainingProfileProbes = PpOcrV4Codec.MAX_SECOND_PASS_LINES
                                        fun probeExactStrip(stripBounds: IntArray): WeChatChatBackfillVerifier.ProfileStripReadOutcome {
                                            if (aborted.get() || System.nanoTime() >= deadlineNs || remainingProfileProbes <= 0) {
                                                return WeChatChatBackfillVerifier.ProfileStripReadOutcome(interrupted = true)
                                            }
                                            remainingProfileProbes--
                                            val callResult = runCatching {
                                                openedVerifier.recognizeLineExact(
                                                    widthPx = widthPx,
                                                    heightPx = heightPx,
                                                    pixelReader = pixelReader,
                                                    boundsNorm = stripBounds,
                                                )
                                            }
                                            return if (aborted.get() || System.nanoTime() >= deadlineNs || callResult.isFailure) {
                                                WeChatChatBackfillVerifier.ProfileStripReadOutcome(interrupted = true)
                                            } else {
                                                val sec = callResult.getOrNull()
                                                WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                                                    result = sec?.let {
                                                        SecondaryLineResult(
                                                            text = it.text.trim(),
                                                            confidence = sanitizeOcrConfidence(it.confidence),
                                                        )
                                                    },
                                                    interrupted = false,
                                                )
                                            }
                                        }
                                        output = WeChatChatBackfillVerifier.recheckProfileId(
                                            blocks = segmentedOutput,
                                            widthPx = widthPx,
                                            heightPx = heightPx,
                                            pixelReader = pixelReader,
                                            readStrip = ::probeExactStrip,
                                        )
                                        if (!aborted.get() && System.nanoTime() < deadlineNs) {
                                            output = WeChatChatBackfillVerifier.recheckProfileTitle(
                                                blocks = output,
                                                widthPx = widthPx,
                                                heightPx = heightPx,
                                                pixelReader = pixelReader,
                                                readStrip = ::probeExactStrip,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } finally {
                        synchronized(activeVerifierRef) {
                            activeVerifierRef.set(null)
                        }
                        if (closeVerifierInWorker) {
                            runCatching { openedVerifier?.close() }
                        }
                        if (workerRetainedBitmap) {
                            bitmapLease?.release()
                        }
                        secondPassInFlight.set(false)
                        if (aborted.get()) {
                            finishCaller(blocks)
                        } else {
                            finishCaller(output)
                        }
                    }
                }
            } catch (_: Throwable) {
                if (workerRetainedBitmap) {
                    bitmapLease?.release()
                }
                secondPassInFlight.set(false)
                finishCaller(blocks)
            }
        }
    }

    internal fun toNormalizedLineBlock(
        rawText: String,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        widthPx: Int,
        heightPx: Int,
        rawConfidence: Float,
    ): OcrLineBlock? {
        if (widthPx <= 0 || heightPx <= 0) return null
        val txt = rawText.trim()
        if (txt.isEmpty() || right <= left || bottom <= top) return null
        val x1 = ((left.coerceIn(0, widthPx) * 1000) / widthPx).coerceIn(0, 1000)
        val y1 = ((top.coerceIn(0, heightPx) * 1000) / heightPx).coerceIn(0, 1000)
        val x2 = ((right.coerceIn(0, widthPx) * 1000) / widthPx).coerceIn(0, 1000)
        val y2 = ((bottom.coerceIn(0, heightPx) * 1000) / heightPx).coerceIn(0, 1000)
        if (x2 <= x1 || y2 <= y1) return null
        return OcrLineBlock(
            text = txt,
            boundsNorm = intArrayOf(x1, y1, x2, y2),
            confidence = sanitizeOcrConfidence(rawConfidence),
        )
    }

    class OcrCaptureException(
        val errorCode: String,
        val reasonZh: String,
    ) : IllegalStateException("$errorCode: $reasonZh")

    internal enum class FrameDecodeFailureCode {
        UNSUPPORTED_FORMAT,
        INVALID_DIMENSIONS,
        DIMENSION_OVERFLOW,
        INVALID_STRIDE,
        BUFFER_TRUNCATED,
    }

    internal data class FrameDecodeResult(
        val ok: Boolean,
        val width: Int = 0,
        val height: Int = 0,
        val pixels: IntArray? = null,
        val failureCode: FrameDecodeFailureCode? = null,
    )

    internal fun decodeRgbaFrameToArgbPixels(
        buffer: ByteBuffer?,
        width: Int,
        height: Int,
        pixelFormat: Int,
        pixelStride: Int,
        rowStride: Int,
    ): FrameDecodeResult {
        if (pixelFormat != PIXEL_FORMAT_RGBA_8888) {
            return FrameDecodeResult(ok = false, failureCode = FrameDecodeFailureCode.UNSUPPORTED_FORMAT)
        }
        if (buffer == null) {
            return FrameDecodeResult(ok = false, failureCode = FrameDecodeFailureCode.BUFFER_TRUNCATED)
        }
        if (width <= 0 || height <= 0) {
            return FrameDecodeResult(ok = false, failureCode = FrameDecodeFailureCode.INVALID_DIMENSIONS)
        }
        val pixelCountLong = width.toLong() * height.toLong()
        if (pixelCountLong <= 0L || pixelCountLong > MAX_FRAME_PIXELS || pixelCountLong > Int.MAX_VALUE.toLong()) {
            return FrameDecodeResult(ok = false, failureCode = FrameDecodeFailureCode.DIMENSION_OVERFLOW)
        }
        if (pixelStride < 4 || rowStride <= 0) {
            return FrameDecodeResult(ok = false, failureCode = FrameDecodeFailureCode.INVALID_STRIDE)
        }
        val minRowBytesLong = width.toLong() * pixelStride.toLong()
        if (minRowBytesLong <= 0L || minRowBytesLong > Int.MAX_VALUE.toLong() || rowStride.toLong() < minRowBytesLong) {
            return FrameDecodeResult(ok = false, failureCode = FrameDecodeFailureCode.INVALID_STRIDE)
        }
        val lastRowBytesLong = (width.toLong() - 1L) * pixelStride.toLong() + 4L
        if (lastRowBytesLong <= 0L || lastRowBytesLong > Int.MAX_VALUE.toLong()) {
            return FrameDecodeResult(ok = false, failureCode = FrameDecodeFailureCode.DIMENSION_OVERFLOW)
        }
        val priorRowsBytesLong = (height.toLong() - 1L) * rowStride.toLong()
        val requiredBytesLong = priorRowsBytesLong + lastRowBytesLong
        if (priorRowsBytesLong < 0L || requiredBytesLong < lastRowBytesLong) {
            return FrameDecodeResult(ok = false, failureCode = FrameDecodeFailureCode.DIMENSION_OVERFLOW)
        }

        val dup = buffer.duplicate()
        val basePos = dup.position()
        val limit = dup.limit()
        val capacity = dup.capacity()
        if (basePos < 0 || limit < basePos || limit > capacity) {
            return FrameDecodeResult(ok = false, failureCode = FrameDecodeFailureCode.BUFFER_TRUNCATED)
        }
        val remainingLong = (limit - basePos).toLong()
        if (remainingLong < requiredBytesLong) {
            return FrameDecodeResult(ok = false, failureCode = FrameDecodeFailureCode.BUFFER_TRUNCATED)
        }

        val out = IntArray(pixelCountLong.toInt())
        val rowScratch = ByteArray(lastRowBytesLong.toInt())
        var outIdx = 0
        for (y in 0 until height) {
            val rowOffsetLong = basePos.toLong() + y.toLong() * rowStride.toLong()
            dup.position(rowOffsetLong.toInt())
            dup.get(rowScratch, 0, rowScratch.size)
            var x = 0
            var pxOff = 0
            while (x < width) {
                val r = rowScratch[pxOff].toInt() and 0xFF
                val g = rowScratch[pxOff + 1].toInt() and 0xFF
                val b = rowScratch[pxOff + 2].toInt() and 0xFF
                val a = rowScratch[pxOff + 3].toInt() and 0xFF
                out[outIdx++] = (a shl 24) or (r shl 16) or (g shl 8) or b
                x++
                pxOff += pixelStride
            }
        }
        return FrameDecodeResult(
            ok = true,
            width = width,
            height = height,
            pixels = out,
        )
    }

    internal class SingleFrameCaptureState<T> {
        private val lock = Any()
        @Volatile
        private var closed: Boolean = false
        @Volatile
        private var captured: T? = null

        fun isClosed(): Boolean = closed

        fun hasCaptured(): Boolean = captured != null

        inline fun withAcceptLock(block: (canAccept: Boolean) -> Unit) {
            synchronized(lock) {
                block(!closed && captured == null)
            }
        }

        fun tryStore(frame: T, onDiscard: (T) -> Unit): Boolean = synchronized(lock) {
            if (closed || captured != null) {
                onDiscard(frame)
                false
            } else {
                captured = frame
                true
            }
        }

        fun closeAndTake(): T? = synchronized(lock) {
            closed = true
            val out = captured
            captured = null
            out
        }

        fun closeAndDiscard(onDiscard: (T) -> Unit) {
            val leftover = synchronized(lock) {
                closed = true
                val cur = captured
                captured = null
                cur
            }
            if (leftover != null) {
                onDiscard(leftover)
            }
        }
    }

    internal fun isNearlyBlackOrBlankPixels(pixels: IntArray, width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return true
        val totalLong = width.toLong() * height.toLong()
        if (totalLong <= 0L || pixels.size.toLong() < totalLong) return true
        val stepX = max(1, minOf(2, width / 16))
        val stepY = max(1, minOf(2, height / 16))
        var totalSamples = 0
        var opaqueCount = 0
        var opaqueLumaSum = 0L
        var brightSamples = 0
        var activeRows = 0
        var y = stepY / 2
        while (y < height) {
            var x = stepX / 2
            val rowBase = y * width
            var rowBright = 0
            while (x < width) {
                val p = pixels[rowBase + x]
                val a = (p ushr 24) and 0xFF
                if (a >= 16) {
                    opaqueCount++
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    val luma = (r * 299 + g * 587 + b * 114) / 1000
                    opaqueLumaSum += luma
                    if (luma >= 28) {
                        brightSamples++
                        rowBright++
                    }
                }
                totalSamples++
                x += stepX
            }
            if (rowBright >= 2) {
                activeRows++
            }
            y += stepY
        }
        if (totalSamples <= 0 || opaqueCount == 0) return true
        if (opaqueCount.toLong() * 10L < totalSamples.toLong()) return true
        if ((opaqueLumaSum / totalSamples) >= 4L) return false
        val minBrightSamples = max(24, totalSamples / 2000)
        return !(brightSamples >= minBrightSamples && activeRows >= 2)
    }

    internal fun classifyCaptureTimeoutOutcome(
        availableFrames: Int,
        decodedFrames: Int,
        blankFrames: Int,
        decodeFailures: Int,
        projectionStoppedUnexpectedly: Boolean,
    ): Pair<String, String> {
        if (projectionStoppedUnexpectedly && availableFrames <= 0) {
            return "OCR_CONSENT_CANCELLED" to "单次屏幕采集授权已中断或取消，请重试"
        }
        if (availableFrames <= 0) {
            return "OCR_NO_FRAME" to "未收到屏幕采集帧，请确认微信画面可见后重试"
        }
        if (decodedFrames > 0 && blankFrames > 0 && decodeFailures == 0) {
            return "OCR_BLANK_FRAME" to "采集到黑屏或空白画面，请确认微信在前台且非受保护页后重试"
        }
        if (decodeFailures > 0 && decodedFrames == 0) {
            return "OCR_FRAME_DECODE_FAILED" to "屏幕帧格式或缓冲区解码失败，请重试"
        }
        if (blankFrames > 0 && blankFrames >= decodeFailures) {
            return "OCR_BLANK_FRAME" to "采集到黑屏或空白画面，请确认微信在前台且非受保护页后重试"
        }
        if (decodeFailures > 0) {
            return "OCR_FRAME_DECODE_FAILED" to "屏幕帧格式或缓冲区解码失败，请重试"
        }
        return "OCR_NO_FRAME" to "未收到屏幕采集帧，请确认微信画面可见后重试"
    }

    internal fun formatSafeCaptureTelemetry(
        statusCode: String,
        availableFrames: Int,
        decodedFrames: Int,
        blankFrames: Int,
        decodeFailures: Int,
        projectionStopped: Boolean,
    ): String =
        "status=$statusCode avail=$availableFrames decoded=$decodedFrames blank=$blankFrames decode_fail=$decodeFailures proj_stop=${if (projectionStopped) 1 else 0}"

    internal fun logSafeCaptureTelemetry(
        statusCode: String,
        availableFrames: Int,
        decodedFrames: Int,
        blankFrames: Int,
        decodeFailures: Int,
        projectionStopped: Boolean,
    ) {
        val line = formatSafeCaptureTelemetry(
            statusCode = statusCode,
            availableFrames = availableFrames,
            decodedFrames = decodedFrames,
            blankFrames = blankFrames,
            decodeFailures = decodeFailures,
            projectionStopped = projectionStopped,
        )
        runCatching { Log.i(LOG_TAG, line) }
        AgentRuntime.log("OCR", line)
    }

    suspend fun captureSingleFrameAndRecognize(
        context: Context,
        resultCode: Int,
        projectionData: Intent,
        settleDelayMs: Long = 550L,
        timeoutMs: Long = 4000L,
        beforeCaptureCheck: (() -> Unit)? = null,
        afterCaptureCheck: (() -> Unit)? = null,
        overlayGate: CaptureOverlayGate? = null,
        recheckMeId: Boolean = false,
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
        return recognizeOnDevice(bitmap, captureW, captureH, context.applicationContext ?: context, recheckMeId)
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
        val captureState = SingleFrameCaptureState<Triple<Bitmap, Int, Int>>()
        val projectionStoppedUnexpectedly = AtomicBoolean(false)
        val availableFrames = AtomicInteger(0)
        val decodedFrames = AtomicInteger(0)
        val blankFrames = AtomicInteger(0)
        val decodeFailures = AtomicInteger(0)

        try {
            val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mgr.getMediaProjection(resultCode, projectionData)
                ?: run {
                    logSafeCaptureTelemetry("MEDIA_PROJECTION_UNAVAILABLE", 0, 0, 0, 0, false)
                    throw OcrCaptureException("MEDIA_PROJECTION_UNAVAILABLE", "单次屏幕采集句柄获取失败，请重试")
                }
            projection = mp

            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (!captureState.isClosed() && !captureState.hasCaptured()) {
                        projectionStoppedUnexpectedly.set(true)
                    }
                    logSafeCaptureTelemetry(
                        "OCR_PROJECTION_STOPPED",
                        availableFrames.get(),
                        decodedFrames.get(),
                        blankFrames.get(),
                        decodeFailures.get(),
                        true,
                    )
                }
            }, handler)

            val imgReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            reader = imgReader
            imgReader.setOnImageAvailableListener({ r ->
                captureState.withAcceptLock { canAccept ->
                    if (!canAccept) return@withAcceptLock
                    val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@withAcceptLock
                    availableFrames.incrementAndGet()
                    var bmp: Bitmap? = null
                    try {
                        val planes = img.planes
                        if (planes.isEmpty()) {
                            decodeFailures.incrementAndGet()
                            return@withAcceptLock
                        }
                        val plane = planes[0]
                        val frameW = if (img.width > 0) img.width else w
                        val frameH = if (img.height > 0) img.height else h
                        val decoded = decodeRgbaFrameToArgbPixels(
                            buffer = plane.buffer,
                            width = frameW,
                            height = frameH,
                            pixelFormat = img.format,
                            pixelStride = plane.pixelStride,
                            rowStride = plane.rowStride,
                        )
                        val pixels = decoded.pixels
                        if (!decoded.ok || pixels == null) {
                            decodeFailures.incrementAndGet()
                            return@withAcceptLock
                        }
                        decodedFrames.incrementAndGet()
                        if (isNearlyBlackOrBlankPixels(pixels, frameW, frameH)) {
                            blankFrames.incrementAndGet()
                            return@withAcceptLock
                        }
                        if (captureState.isClosed()) {
                            return@withAcceptLock
                        }
                        bmp = Bitmap.createBitmap(pixels, frameW, frameH, Bitmap.Config.ARGB_8888)
                        captureState.tryStore(Triple(bmp, frameW, frameH)) { rejected ->
                            runCatching { if (!rejected.first.isRecycled) rejected.first.recycle() }
                        }
                    } catch (_: Throwable) {
                        decodeFailures.incrementAndGet()
                        bmp?.let { if (!it.isRecycled) runCatching { it.recycle() } }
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
            while (!captureState.hasCaptured() &&
                !projectionStoppedUnexpectedly.get() &&
                System.currentTimeMillis() < deadline
            ) {
                delay(60L)
            }
            val captured = captureState.closeAndTake()
            if (!coroutineContext.isActive) {
                captured?.first?.let { leftover ->
                    runCatching { if (!leftover.isRecycled) leftover.recycle() }
                }
                coroutineContext.ensureActive()
            }
            if (captured == null) {
                val (errCode, errReason) = classifyCaptureTimeoutOutcome(
                    availableFrames = availableFrames.get(),
                    decodedFrames = decodedFrames.get(),
                    blankFrames = blankFrames.get(),
                    decodeFailures = decodeFailures.get(),
                    projectionStoppedUnexpectedly = projectionStoppedUnexpectedly.get(),
                )
                logSafeCaptureTelemetry(
                    statusCode = errCode,
                    availableFrames = availableFrames.get(),
                    decodedFrames = decodedFrames.get(),
                    blankFrames = blankFrames.get(),
                    decodeFailures = decodeFailures.get(),
                    projectionStopped = projectionStoppedUnexpectedly.get(),
                )
                throw OcrCaptureException(errCode, errReason)
            }
            val (finalBmp, finalW, finalH) = captured
            logSafeCaptureTelemetry(
                statusCode = "OCR_FRAME_OK",
                availableFrames = availableFrames.get(),
                decodedFrames = decodedFrames.get(),
                blankFrames = blankFrames.get(),
                decodeFailures = decodeFailures.get(),
                projectionStopped = projectionStoppedUnexpectedly.get(),
            )
            Triple(finalBmp, finalW, finalH)
        } finally {
            captureState.closeAndDiscard { leftover ->
                runCatching { if (!leftover.first.isRecycled) leftover.first.recycle() }
            }
            runCatching { virtualDisplay?.release() }
            captureState.withAcceptLock {
                runCatching { reader?.setOnImageAvailableListener(null, null) }
                runCatching { reader?.close() }
            }
            runCatching { projection?.stop() }
            runCatching { thread.quitSafely() }
        }
    }

    // Use the original in-memory bitmap while its lease is held. A row crop
    // owns its pixels and has the same cancellation/recycling path as a frame.
    private suspend fun recognizeMeRow(source: Bitmap, bounds: IntArray, context: Context): List<OcrLineBlock> {
        val rect = Rect(
            bounds[0] * source.width / 1000, bounds[1] * source.height / 1000,
            bounds[2] * source.width / 1000, bounds[3] * source.height / 1000,
        )
        if (rect.height() !in 6..96 || rect.width() !in 20..1200) return emptyList()
        val pad = rect.height() / 3
        rect.inset(-pad, -pad)
        if (!rect.intersect(0, 0, source.width, source.height)) return emptyList()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(floatArrayOf(
                2f, 0f, 0f, 0f, -245f,
                0f, 2f, 0f, 0f, -245f,
                0f, 0f, 2f, 0f, -245f,
                0f, 0f, 0f, 1f, 0f,
            ))
        }
        val crop = Bitmap.createBitmap(rect.width() * 2, rect.height() * 2, Bitmap.Config.ARGB_8888)
        try {
            Canvas(crop).drawBitmap(source, rect, Rect(0, 0, crop.width, crop.height), paint)
        } catch (t: Throwable) {
            crop.recycle()
            throw t
        }
        return recognizeOnDevice(crop, crop.width, crop.height, context, recheckMeId = false)
    }

    internal suspend fun recognizeOnDevice(
        bitmap: Bitmap,
        widthPx: Int,
        heightPx: Int,
        appContext: Context,
        recheckMeId: Boolean = false,
    ): List<OcrLineBlock> = recognizeWithDriver(
        widthPx = widthPx,
        heightPx = heightPx,
        pixelReader = { px, py -> bitmap.getPixel(px, py) },
        recycleBitmap = {
            if (!bitmap.isRecycled) bitmap.recycle()
        },
        secondPassFactory = { openOptionalSecondPassVerifier(appContext) },
        secondPassTimeoutMs = DEFAULT_SECOND_PASS_TIMEOUT_MS,
        secondPassInitTimeoutMs = COLD_SECOND_PASS_INIT_TIMEOUT_MS,
        meRowReader = if (!recheckMeId) null else { bounds ->
            withTimeoutOrNull(2200L) { recognizeMeRow(bitmap, bounds, appContext) }.orEmpty()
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
                                        val box = line.boundingBox ?: continue
                                        toNormalizedLineBlock(
                                            rawText = line.text,
                                            left = box.left,
                                            top = box.top,
                                            right = box.right,
                                            bottom = box.bottom,
                                            widthPx = widthPx,
                                            heightPx = heightPx,
                                            rawConfidence = line.confidence,
                                        )?.let { out.add(it) }
                                    }
                                }
                                onTerminal(Result.success(out), closeRecognizer)
                            } else if (task.isCanceled) {
                                onTerminal(
                                    Result.failure(CancellationException("OCR recognition task cancelled")),
                                    closeRecognizer,
                                )
                            } else {
                                logSafeCaptureTelemetry("OCR_RECOGNITION_FAILED", 1, 1, 0, 0, false)
                                onTerminal(
                                    Result.failure(OcrCaptureException("OCR_RECOGNITION_FAILED", "本机屏幕识字识别失败，请重试")),
                                    closeRecognizer,
                                )
                            }
                        } catch (t: Throwable) {
                            val mapped = if (t is CancellationException) t else OcrCaptureException("OCR_RECOGNITION_FAILED", "本机屏幕识字识别失败，请重试")
                            onTerminal(Result.failure(mapped), closeRecognizer)
                        }
                    }
            } catch (t: Throwable) {
                runCatching { recognizer.close() }
                if (t is CancellationException) throw t
                throw OcrCaptureException("OCR_RECOGNITION_FAILED", "本机屏幕识字识别失败，请重试")
            }
        },
    )

    internal suspend fun recognizeWithDriver(
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        recycleBitmap: () -> Unit,
        secondPassFactory: (() -> SecondaryLineVerifier?)? = null,
        secondPassTimeoutMs: Long = DEFAULT_SECOND_PASS_TIMEOUT_MS,
        secondPassInitTimeoutMs: Long = 0L,
        meRowReader: (suspend (IntArray) -> List<OcrLineBlock>)? = null,
        startRecognition: (
            isSubscribed: () -> Boolean,
            onTerminal: (outcome: Result<List<OcrLineBlock>>?, closeRecognizer: () -> Unit) -> Unit,
        ) -> Unit,
    ): List<OcrLineBlock> {
        val bitmapLease = RefCountedResource(recycleBitmap)
        val callerReleasedBitmap = AtomicBoolean(false)
        fun releaseCallerBitmapOnce() {
            if (callerReleasedBitmap.compareAndSet(false, true)) {
                bitmapLease.release()
            }
        }

        val primaryInFlight = AtomicBoolean(false)
        val deferredCloseRecognizer = AtomicReference<(() -> Unit)?>(null)
        fun closePrimaryRecognizerOnce() {
            deferredCloseRecognizer.getAndSet(null)?.let { closeFn ->
                runCatching { closeFn() }
            }
        }

        val (directSegmented, rawPrimaryBlocks) = try {
            suspendCancellableCoroutine<Pair<List<OcrLineBlock>?, List<OcrLineBlock>>> { cont ->
                val cancelled = AtomicBoolean(false)
                fun isSubscribed(): Boolean = !cancelled.get() && cont.isActive

                cont.invokeOnCancellation {
                    cancelled.set(true)
                }

                if (!isSubscribed()) {
                    releaseCallerBitmapOnce()
                    return@suspendCancellableCoroutine
                }

                val terminalHandled = AtomicBoolean(false)
                val onTerminal: (Result<List<OcrLineBlock>>?, () -> Unit) -> Unit = { outcome, closeRecognizer ->
                    if (terminalHandled.compareAndSet(false, true)) {
                        var segmentedDirect: List<OcrLineBlock>? = null
                        var rawBlocksForSecondPass: List<OcrLineBlock>? = null
                        var failure: Throwable? = null
                        var deferReleaseToCoroutine = false
                        try {
                            if (isSubscribed() && outcome != null) {
                                outcome.fold(
                                    onSuccess = { blocks ->
                                        if (isSubscribed()) {
                                            val needProfileCheck = (meRowReader != null) &&
                                                shouldConsiderProfileRecheck(blocks, widthPx, heightPx, pixelReader)
                                            if (secondPassFactory != null &&
                                                (blocks.any { needsSecondPass(it, meRowReader != null) } || needProfileCheck)
                                            ) {
                                                rawBlocksForSecondPass = blocks
                                                deferReleaseToCoroutine = true
                                            } else {
                                                segmentedDirect = assignBubbleContainersFromSampler(
                                                    blocks = blocks,
                                                    widthPx = widthPx,
                                                    heightPx = heightPx,
                                                    pixelReader = pixelReader,
                                                )
                                            }
                                        }
                                    },
                                    onFailure = { err ->
                                        failure = err
                                    },
                                )
                            }
                        } catch (t: Throwable) {
                            failure = t
                            deferReleaseToCoroutine = false
                        } finally {
                            if (deferReleaseToCoroutine && isSubscribed()) {
                                deferredCloseRecognizer.set(closeRecognizer)
                            } else {
                                runCatching { closeRecognizer() }
                                releaseCallerBitmapOnce()
                            }
                            primaryInFlight.set(false)
                        }
                        if (isSubscribed()) {
                            val err = failure
                            if (err != null) {
                                if (err is CancellationException) {
                                    cont.cancel(err)
                                } else {
                                    cont.resumeWithException(err)
                                }
                            } else if (segmentedDirect != null) {
                                cont.resume(segmentedDirect to emptyList())
                            } else if (rawBlocksForSecondPass != null) {
                                cont.resume(null to rawBlocksForSecondPass!!)
                            }
                        } else if (deferReleaseToCoroutine) {
                            closePrimaryRecognizerOnce()
                            releaseCallerBitmapOnce()
                        }
                    } else {
                        runCatching { closeRecognizer() }
                        releaseCallerBitmapOnce()
                    }
                }

                try {
                    primaryInFlight.set(true)
                    startRecognition(::isSubscribed, onTerminal)
                } catch (t: Throwable) {
                    primaryInFlight.set(false)
                    if (terminalHandled.compareAndSet(false, true)) {
                        releaseCallerBitmapOnce()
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
        } catch (t: Throwable) {
            closePrimaryRecognizerOnce()
            if (!primaryInFlight.get()) {
                releaseCallerBitmapOnce()
            }
            throw t
        }

        if (directSegmented != null) {
            return directSegmented
        }

        return try {
            coroutineContext.ensureActive()
            val withSecondPass = corroborateLowConfidenceBlocksWithFactory(
                blocks = rawPrimaryBlocks,
                widthPx = widthPx,
                heightPx = heightPx,
                pixelReader = pixelReader,
                verifierFactory = { secondPassFactory?.invoke() },
                closeVerifierInWorker = true,
                perStageTimeoutMs = secondPassTimeoutMs,
                initTimeoutMs = secondPassInitTimeoutMs,
                bitmapLease = bitmapLease,
                recheckMeId = meRowReader != null,
                runBubbleAndProfileRecheck = (meRowReader != null),
            )
            coroutineContext.ensureActive()
            val segmented = if (meRowReader != null) {
                if (withSecondPass.any { it.hasBubbleContainerProof }) {
                    withSecondPass
                } else {
                    assignBubbleContainersFromSampler(
                        blocks = withSecondPass,
                        widthPx = widthPx,
                        heightPx = heightPx,
                        pixelReader = pixelReader,
                    )
                }
            } else {
                assignBubbleContainersFromSampler(
                    blocks = withSecondPass,
                    widthPx = widthPx,
                    heightPx = heightPx,
                    pixelReader = pixelReader,
                )
            }
            if (meRowReader == null) segmented else WeChatChatBackfillVerifier.recheckMeId(segmented, meRowReader)
        } finally {
            closePrimaryRecognizerOnce()
            if (!primaryInFlight.get()) {
                releaseCallerBitmapOnce()
            }
        }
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

        // An icon, arrow or badge can occupy the entire three-pixel column
        // used by sampleCanvasRgb, opposite *any* OCR line on the Me page.
        // Check both margins and the interior against the candidate fill.
        // Keep the tolerance strictly below the minimum bubble contrast (24).
        fun hasFullWidthFill(cy: Int, fill: Int): Boolean {
            fun matches(x: Int) = rgbDist(readNorm(x, cy), fill) <= 12
            return listOf(16, 32, 48).count(::matches) >= 2 &&
                listOf(952, 968, 984).count(::matches) >= 2 &&
                listOf(375, 465, 555, 640, 745).count(::matches) >= 3
        }

        val menuRows = WeChatChatBackfillVerifier.meMenuRows(blocks)
        val metas = indexed.map { (origIdx, blk) ->
            val b = blk.boundsNorm
            val cy = (b[1] + b[3]) / 2
            val side = if (cy in 145..865) classifyMessageSide(b) else 0
            if (side == 0) {
                LineColorMeta(origIdx, 0, null, null)
            } else {
                val canvas = sampleCanvasRgb(side, cy)
                val bubble = if (canvas != null) sampleBubbleRgb(b, canvas) else null
                val fullWidthRow = bubble != null && menuRows.isNotEmpty() &&
                    WeChatChatBackfillVerifier.canResampleMeRow(blk, menuRows) && hasFullWidthFill(cy, bubble)
                LineColorMeta(origIdx, side, canvas, if (fullWidthRow) null else bubble)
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
