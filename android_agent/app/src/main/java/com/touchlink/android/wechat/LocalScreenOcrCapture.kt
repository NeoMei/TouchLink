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
    internal const val DEFAULT_SECOND_PASS_TIMEOUT_MS = 3600L
    internal const val COLD_SECOND_PASS_INIT_TIMEOUT_MS = 3000L
    private const val LOG_TAG = "TouchLinkOcr"

    internal class SecondPassHealth(private val verifierExpected: Boolean = false) {
        var timeouts = 0L
            private set
        var skips = 0L
            private set
        var budgetCaps = 0L
            private set
        var consecutiveFailures = 0
            private set

        @Synchronized
        fun record(state: String): Boolean {
            when (state) {
                "TIMEOUT_INFERENCE", "PARTIAL_TIMEOUT_INFERENCE", "TIMEOUT_INIT" -> timeouts++
                "SKIPPED_IN_FLIGHT" -> skips++
                "VERIFIER_UNAVAILABLE" -> {
                    skips++
                    if (!verifierExpected) return false
                }
                "LINE_BUDGET_CAP" -> {
                    // LINE_BUDGET_CAP means PP-OCRv4 ran healthy and verified all priority lines up to MAX_SECOND_PASS_LINES!
                    budgetCaps++
                    consecutiveFailures = 0
                    return false
                }
                "COMPLETED" -> { consecutiveFailures = 0; return false }
                else -> return consecutiveFailures >= 3
            }
            consecutiveFailures++
            return consecutiveFailures >= 3
        }

        fun requiresRetry(blocks: List<OcrLineBlock>): Boolean =
            record(blocks.firstOrNull { it.secondPassDiagState.isNotEmpty() }?.secondPassDiagState.orEmpty()) &&
                blocks.any {
                    it.text.isNotBlank() &&
                        !WeChatChatBackfillVerifier.hasValidHighConfidence(it.confidence) &&
                        (!WeChatChatBackfillVerifier.hasValidHighConfidence(it.secondaryConfidence) ||
                            (it.secondaryText.isNotBlank() && hasSemanticOrTokenConflictForOcrAdoption(it.text, it.secondaryText)))
                }
    }

    private val secondPassHealth = SecondPassHealth(com.touchlink.android.BuildConfig.PPOCR_ENABLED)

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

    private fun attachSecondPassDiagState(
        blocks: List<OcrLineBlock>,
        state: WeChatChatBackfillVerifier.OcrSecondPassDiagState,
    ): List<OcrLineBlock> {
        if (blocks.isEmpty()) return blocks
        val out = blocks.toMutableList()
        out[0] = out[0].copy(secondPassDiagState = state.name)
        return out
    }

    private fun secondPassLinePriority(
        block: OcrLineBlock,
        prioritizeIdentity: Boolean,
    ): Int {
        if (!prioritizeIdentity) {
            val b = block.boundsNorm
            if (b.size != 4) return 3
            // Prioritize in-message-band bubble/CJK text lines so partial completion on timeout
            // covers customer bubbles before chrome or status-bar tokens.
            if (b[1] <= 160 || b[1] >= 650) return 0
            val inTimeBarLane = !WeChatChatBackfillVerifier.hasBubbleContainerEvidence(block) &&
                b[0] >= 250 && b[2] <= 750 &&
                (abs(b[0] - (1000 - b[2])) <= 45 || WeChatChatBackfillVerifier.isTimeBarTextForSampling(block.text))
            return if (inTimeBarLane) 1 else 2
        }
        val txt = block.text.trim()
        if (block.boundsNorm.size == 4 && block.boundsNorm[1] <= 560 && (
                txt.contains("微信号") ||
                    txt.contains("WeChat", ignoreCase = true) ||
                    WeChatChatBackfillVerifier.hasSpuriousIdStroke(block) ||
                    WeChatInAppAccountDetector.isValidFullWechatId(txt.removePrefix("|"))
                )
        ) {
            return 0
        }
        return if (WeChatChatBackfillVerifier.isSecondPassPriorityLandmark(block)) 1 else 2
    }

    private fun extractBitmapPixelsOrNull(
        bitmap: Bitmap,
        widthPx: Int,
        heightPx: Int,
    ): IntArray? {
        if (widthPx <= 0 || heightPx <= 0 || bitmap.isRecycled) return null
        if (bitmap.width != widthPx || bitmap.height != heightPx) return null
        val total = widthPx.toLong() * heightPx.toLong()
        if (total <= 0L || total > 16_777_216L) return null
        return runCatching {
            IntArray(total.toInt()).also { pixels ->
                bitmap.getPixels(pixels, 0, widthPx, 0, 0, widthPx, heightPx)
            }
        }.getOrNull()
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

    private fun attachMeMenuSkipReasonIfDebug(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
    ): List<OcrLineBlock> {
        val skip = WeChatChatBackfillVerifier.classifyMeMenuRecheckSkipDecision(
            blocks = blocks,
            widthPx = widthPx,
            heightPx = heightPx,
            pixelReader = pixelReader,
        ) ?: return blocks
        return WeChatChatBackfillVerifier.attachMenuRegionRecheckState(
            blocks = blocks,
            state = skip.state,
            nonMeContextSource = skip.nonMeSource,
        )
    }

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
        preservePartialOnTimeout: Boolean = false,
    ): List<OcrLineBlock> {
        if (blocks.isEmpty() || widthPx <= 0 || heightPx <= 0) return blocks
        val shouldCheckProfile = runBubbleAndProfileRecheck &&
            shouldConsiderProfileRecheck(blocks, widthPx, heightPx, pixelReader)
        val shouldCheckMeMenu = recheckMeId &&
            WeChatChatBackfillVerifier.shouldConsiderMeMenuRegionRecheck(blocks, widthPx, heightPx, pixelReader)
        if (blocks.none { needsSecondPass(it, recheckMeId) } && !shouldCheckProfile && !shouldCheckMeMenu) {
            val base = attachSecondPassDiagState(blocks, WeChatChatBackfillVerifier.OcrSecondPassDiagState.NOT_NEEDED).let {
                if (recheckMeId) attachMeMenuSkipReasonIfDebug(it, widthPx, heightPx, pixelReader) else it
            }
            return if (runBubbleAndProfileRecheck) {
                assignBubbleContainersFromSampler(base, widthPx, heightPx, pixelReader)
            } else {
                base
            }
        }
        coroutineContext.ensureActive()
        if (!secondPassInFlight.compareAndSet(false, true)) {
            return attachSecondPassDiagState(blocks, WeChatChatBackfillVerifier.OcrSecondPassDiagState.SKIPPED_IN_FLIGHT)
        }
        val workerRetainedBitmap = if (bitmapLease != null) {
            if (!bitmapLease.tryRetain()) {
                secondPassInFlight.set(false)
                return attachSecondPassDiagState(blocks, WeChatChatBackfillVerifier.OcrSecondPassDiagState.CANCELLED)
            }
            true
        } else {
            false
        }

        val aborted = AtomicBoolean(false)
        val enteredInference = AtomicBoolean(false)
        val partialLock = Any()
        val partialBlocks = blocks.toMutableList()
        var completedStepBBlocks: List<OcrLineBlock>? = null
        var stepBMenuSkipOverride: WeChatChatBackfillVerifier.MeMenuRegionRecheckState? = null
        var completedLinesCount = 0
        val activeVerifierRef = AtomicReference<SecondaryLineVerifier?>(null)
        fun snapshotTimedOutOutput(): List<OcrLineBlock> {
            val inferred = enteredInference.get()
            val (lineSnap, stepBSnap, skipOverride) = synchronized(partialLock) {
                val lines = if (inferred && completedLinesCount > 0) partialBlocks.toList() else null
                Triple(lines, completedStepBBlocks, stepBMenuSkipOverride)
            }
            val snap = stepBSnap ?: lineSnap
            val canPreserve = recheckMeId &&
                snap != null &&
                WeChatChatBackfillVerifier.canPreservePartialMeTabOnTimeout(snap)
            val state = when {
                canPreserve -> WeChatChatBackfillVerifier.OcrSecondPassDiagState.PARTIAL_TIMEOUT_INFERENCE
                inferred -> WeChatChatBackfillVerifier.OcrSecondPassDiagState.TIMEOUT_INFERENCE
                else -> WeChatChatBackfillVerifier.OcrSecondPassDiagState.TIMEOUT_INIT
            }
            val keepPartialLive = preservePartialOnTimeout && !recheckMeId && inferred && lineSnap != null
            val baseOut = attachSecondPassDiagState(
                if (canPreserve || keepPartialLive) (snap ?: lineSnap)!! else blocks,
                state,
            )
            return if (!canPreserve && !keepPartialLive && recheckMeId && baseOut.none { it.menuRegionRecheckState.isNotEmpty() }) {
                val menuTimeoutState = skipOverride ?: if (inferred) {
                    WeChatChatBackfillVerifier.MeMenuRegionRecheckState.ABORTED_TIMEOUT
                } else {
                    null
                }
                if (menuTimeoutState != null) {
                    WeChatChatBackfillVerifier.attachMenuRegionRecheckState(baseOut, menuTimeoutState)
                } else {
                    baseOut
                }
            } else {
                baseOut
            }
        }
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
                            finishCaller(snapshotTimedOutOutput())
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
                finishCaller(attachSecondPassDiagState(blocks, WeChatChatBackfillVerifier.OcrSecondPassDiagState.CANCELLED))
                return@suspendCancellableCoroutine
            }

            try {
                secondPassExecutor.execute {
                    var openedVerifier: SecondaryLineVerifier? = null
                    var output: List<OcrLineBlock> = blocks
                    var diagState = WeChatChatBackfillVerifier.OcrSecondPassDiagState.VERIFIER_UNAVAILABLE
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
                                    enteredInference.set(true)
                                    val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effTimeoutMs)
                                    val prioritizeIdentity = recheckMeId || runBubbleAndProfileRecheck
                                    val eligibleIndices = blocks.indices
                                        .filter { needsSecondPass(blocks[it], recheckMeId) }
                                        .sortedWith(compareBy<Int>(
                                            { secondPassLinePriority(blocks[it], prioritizeIdentity) },
                                            { it },
                                        ))
                                    var remainingLines = PpOcrV4Codec.MAX_SECOND_PASS_LINES
                                    var skippedForBudget = false
                                    var hitDeadline = false
                                    fun runSecondPassLineIndices(
                                        indices: List<Int>,
                                        targetBlocks: MutableList<OcrLineBlock>,
                                        syncStepB: Boolean,
                                    ) {
                                        for (idx in indices) {
                                            if (aborted.get() || System.nanoTime() >= deadlineNs) {
                                                hitDeadline = true
                                                break
                                            }
                                            if (remainingLines <= 0) {
                                                skippedForBudget = true
                                                break
                                            }
                                            remainingLines--
                                            val block = targetBlocks[idx]
                                            val sec = runCatching {
                                                openedVerifier.recognizeLine(
                                                    widthPx = widthPx,
                                                    heightPx = heightPx,
                                                    pixelReader = pixelReader,
                                                    boundsNorm = block.boundsNorm,
                                                )
                                            }.getOrNull()
                                            if (aborted.get()) {
                                                hitDeadline = true
                                                break
                                            }
                                            if (sec != null) {
                                                synchronized(partialLock) {
                                                    if (!aborted.get()) {
                                                        val updated = block.copy(
                                                            secondaryText = sec.text.trim(),
                                                            secondaryConfidence = sanitizeOcrConfidence(sec.confidence),
                                                        )
                                                        targetBlocks[idx] = updated
                                                        if (idx < partialBlocks.size) {
                                                            partialBlocks[idx] = partialBlocks[idx].copy(
                                                                secondaryText = updated.secondaryText,
                                                                secondaryConfidence = updated.secondaryConfidence,
                                                            )
                                                        }
                                                        if (syncStepB) {
                                                            completedStepBBlocks = targetBlocks.toList()
                                                        }
                                                        completedLinesCount++
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    val exactProbeCache = HashMap<String, WeChatChatBackfillVerifier.ProfileStripReadOutcome>()
                                    fun readExactStrip(
                                        stripBounds: IntArray,
                                        menuBudgetRemaining: (() -> Boolean)? = null,
                                        onMenuBudgetConsume: (() -> Unit)? = null,
                                    ): WeChatChatBackfillVerifier.ProfileStripReadOutcome {
                                        if (aborted.get() || System.nanoTime() >= deadlineNs) {
                                            hitDeadline = true
                                            return WeChatChatBackfillVerifier.ProfileStripReadOutcome(interrupted = true)
                                        }
                                        val cacheKey = if (stripBounds.size == 4) {
                                            "${stripBounds[0]},${stripBounds[1]},${stripBounds[2]},${stripBounds[3]}"
                                        } else {
                                            null
                                        }
                                        if (cacheKey != null) {
                                            exactProbeCache[cacheKey]?.let { return it }
                                        }
                                        if (menuBudgetRemaining != null && !menuBudgetRemaining()) {
                                            return WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                                                interrupted = true,
                                                budgetExhausted = true,
                                            )
                                        }
                                        if (remainingLines <= 0) {
                                            skippedForBudget = true
                                            return WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                                                interrupted = true,
                                                budgetExhausted = true,
                                            )
                                        }
                                        remainingLines--
                                        onMenuBudgetConsume?.invoke()
                                        val callResult = runCatching {
                                            openedVerifier.recognizeLineExact(
                                                widthPx = widthPx,
                                                heightPx = heightPx,
                                                pixelReader = pixelReader,
                                                boundsNorm = stripBounds,
                                            )
                                        }
                                        return if (aborted.get() || System.nanoTime() >= deadlineNs) {
                                            hitDeadline = true
                                            WeChatChatBackfillVerifier.ProfileStripReadOutcome(interrupted = true)
                                        } else if (callResult.isFailure) {
                                            WeChatChatBackfillVerifier.ProfileStripReadOutcome(interrupted = true)
                                        } else {
                                            val sec = callResult.getOrNull()
                                            val outcome = WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                                                result = sec?.let {
                                                    SecondaryLineResult(
                                                        text = it.text.trim(),
                                                        confidence = sanitizeOcrConfidence(it.confidence),
                                                    )
                                                },
                                                interrupted = false,
                                            )
                                            if (cacheKey != null) {
                                                exactProbeCache[cacheKey] = outcome
                                            }
                                            outcome
                                        }
                                    }

                                    fun runProfileRecheck(currentBlocks: List<OcrLineBlock>): List<OcrLineBlock> {
                                        val segmentedOutput = assignBubbleContainersFromSampler(
                                            blocks = currentBlocks,
                                            widthPx = widthPx,
                                            heightPx = heightPx,
                                            pixelReader = pixelReader,
                                        )
                                        fun probeExactStrip(stripBounds: IntArray): WeChatChatBackfillVerifier.ProfileStripReadOutcome =
                                            readExactStrip(stripBounds)
                                        val idRechecked = WeChatChatBackfillVerifier.recheckProfileId(
                                            blocks = segmentedOutput,
                                            widthPx = widthPx,
                                            heightPx = heightPx,
                                            pixelReader = pixelReader,
                                            readStrip = ::probeExactStrip,
                                        )
                                        return if (!aborted.get() && !hitDeadline && System.nanoTime() < deadlineNs && remainingLines > 0) {
                                            WeChatChatBackfillVerifier.recheckProfileTitle(
                                                blocks = idRechecked,
                                                widthPx = widthPx,
                                                heightPx = heightPx,
                                                pixelReader = pixelReader,
                                                readStrip = ::probeExactStrip,
                                            )
                                        } else {
                                            idRechecked
                                        }
                                    }

                                    if (!recheckMeId) {
                                        runSecondPassLineIndices(eligibleIndices, partialBlocks, syncStepB = false)
                                        output = synchronized(partialLock) { partialBlocks.toList() }
                                        if (runBubbleAndProfileRecheck &&
                                            !aborted.get() &&
                                            !hitDeadline &&
                                            System.nanoTime() < deadlineNs &&
                                            remainingLines > 0 &&
                                            shouldConsiderProfileRecheck(output, widthPx, heightPx, pixelReader)
                                        ) {
                                            output = runProfileRecheck(output)
                                        }
                                    } else {
                                        val priorityIndices = eligibleIndices.filter {
                                            secondPassLinePriority(blocks[it], prioritizeIdentity = true) <= 1
                                        }
                                        val deferredIndices = eligibleIndices.filter {
                                            secondPassLinePriority(blocks[it], prioritizeIdentity = true) > 1
                                        }
                                        runSecondPassLineIndices(priorityIndices, partialBlocks, syncStepB = false)
                                        output = synchronized(partialLock) { partialBlocks.toList() }
                                        var profileRecheckAttempted = false
                                        var meMenuConfirmed = false
                                        if (!aborted.get() && !hitDeadline) {
                                            if (runBubbleAndProfileRecheck &&
                                                shouldConsiderProfileRecheck(output, widthPx, heightPx, pixelReader)
                                            ) {
                                                if (System.nanoTime() < deadlineNs && remainingLines > 0) {
                                                    profileRecheckAttempted = true
                                                    output = WeChatChatBackfillVerifier.attachMenuRegionRecheckState(
                                                        runProfileRecheck(output),
                                                        WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_PROFILE_CONTEXT,
                                                    )
                                                    synchronized(partialLock) {
                                                        completedStepBBlocks = output
                                                    }
                                                } else if (System.nanoTime() >= deadlineNs) {
                                                    synchronized(partialLock) {
                                                        stepBMenuSkipOverride = WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_BUDGET
                                                    }
                                                    hitDeadline = true
                                                } else {
                                                    skippedForBudget = true
                                                    output = WeChatChatBackfillVerifier.attachMenuRegionRecheckState(
                                                        output,
                                                        WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_BUDGET,
                                                    )
                                                }
                                            } else {
                                                val skipDecision = WeChatChatBackfillVerifier.classifyMeMenuRecheckSkipDecision(
                                                    blocks = output,
                                                    widthPx = widthPx,
                                                    heightPx = heightPx,
                                                    pixelReader = pixelReader,
                                                )
                                                if (skipDecision != null) {
                                                    if (skipDecision.state == WeChatChatBackfillVerifier.MeMenuRegionRecheckState.ALREADY_COMPLETE) {
                                                        meMenuConfirmed = true
                                                    }
                                                    output = WeChatChatBackfillVerifier.attachMenuRegionRecheckState(
                                                        blocks = output,
                                                        state = skipDecision.state,
                                                        nonMeContextSource = skipDecision.nonMeSource,
                                                    )
                                                    synchronized(partialLock) {
                                                        completedStepBBlocks = output
                                                    }
                                                } else if (System.nanoTime() < deadlineNs && remainingLines > 0) {
                                                    var remainingMenuProbes = 12
                                                    fun probeMenuStrip(stripBounds: IntArray): WeChatChatBackfillVerifier.ProfileStripReadOutcome =
                                                        readExactStrip(
                                                            stripBounds = stripBounds,
                                                            menuBudgetRemaining = { remainingMenuProbes > 0 },
                                                            onMenuBudgetConsume = { remainingMenuProbes-- },
                                                        )
                                                    output = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
                                                        blocks = output,
                                                        widthPx = widthPx,
                                                        heightPx = heightPx,
                                                        pixelReader = pixelReader,
                                                        readStrip = ::probeMenuStrip,
                                                    )
                                                    if (WeChatChatBackfillVerifier.meMenuRows(output).isNotEmpty()) {
                                                        meMenuConfirmed = true
                                                    }
                                                    synchronized(partialLock) {
                                                        completedStepBBlocks = output
                                                    }
                                                } else if (aborted.get() || System.nanoTime() >= deadlineNs) {
                                                    val reason = if (aborted.get()) {
                                                        WeChatChatBackfillVerifier.MeMenuRegionRecheckState.ABORTED_TIMEOUT
                                                    } else {
                                                        WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_BUDGET
                                                    }
                                                    synchronized(partialLock) {
                                                        stepBMenuSkipOverride = reason
                                                    }
                                                    hitDeadline = true
                                                } else {
                                                    skippedForBudget = true
                                                    output = WeChatChatBackfillVerifier.attachMenuRegionRecheckState(
                                                        output,
                                                        WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_BUDGET,
                                                    )
                                                }
                                            }
                                        }
                                        if (!aborted.get() && !hitDeadline && deferredIndices.isNotEmpty()) {
                                            val preStepCBlocks = output
                                            val stepCMutable = output.toMutableList()
                                            runSecondPassLineIndices(deferredIndices, stepCMutable, syncStepB = true)
                                            output = stepCMutable.toList()
                                            val newlyObtainedProfileActionEvidence = !aborted.get() &&
                                                !hitDeadline &&
                                                runBubbleAndProfileRecheck &&
                                                !profileRecheckAttempted &&
                                                !meMenuConfirmed &&
                                                WeChatChatBackfillVerifier.meMenuRows(output).isEmpty() &&
                                                deferredIndices.any { idx ->
                                                    idx < preStepCBlocks.size &&
                                                        idx < output.size &&
                                                        !WeChatChatBackfillVerifier.isHighConfidenceProfileActionBlock(preStepCBlocks[idx]) &&
                                                        WeChatChatBackfillVerifier.isHighConfidenceProfileActionBlock(output[idx])
                                                }
                                            if (newlyObtainedProfileActionEvidence &&
                                                shouldConsiderProfileRecheck(output, widthPx, heightPx, pixelReader)
                                            ) {
                                                if (aborted.get() || System.nanoTime() >= deadlineNs) {
                                                    hitDeadline = true
                                                } else if (remainingLines <= 0) {
                                                    skippedForBudget = true
                                                } else {
                                                    profileRecheckAttempted = true
                                                    val rechecked = runProfileRecheck(output)
                                                    val currentMenuState = WeChatChatBackfillVerifier.resolveMenuRegionRecheckState(
                                                        rechecked,
                                                        debugBuild = true,
                                                    )
                                                    output = if (rechecked.none { it.menuRegionRecheckState.isNotEmpty() } ||
                                                        currentMenuState == WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_ID_LABEL_MISSING
                                                    ) {
                                                        WeChatChatBackfillVerifier.attachMenuRegionRecheckState(
                                                            rechecked,
                                                            WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_PROFILE_CONTEXT,
                                                        )
                                                    } else {
                                                        rechecked
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    diagState = when {
                                        hitDeadline || aborted.get() -> {
                                            output = snapshotTimedOutOutput()
                                            WeChatChatBackfillVerifier.resolveSecondPassDiagState(output)
                                        }
                                        skippedForBudget -> WeChatChatBackfillVerifier.OcrSecondPassDiagState.LINE_BUDGET_CAP
                                        else -> WeChatChatBackfillVerifier.OcrSecondPassDiagState.COMPLETED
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
                            finishCaller(snapshotTimedOutOutput())
                        } else if (diagState == WeChatChatBackfillVerifier.OcrSecondPassDiagState.PARTIAL_TIMEOUT_INFERENCE ||
                            diagState == WeChatChatBackfillVerifier.OcrSecondPassDiagState.TIMEOUT_INFERENCE
                        ) {
                            finishCaller(output)
                        } else {
                            finishCaller(attachSecondPassDiagState(output, diagState))
                        }
                    }
                }
            } catch (_: Throwable) {
                if (workerRetainedBitmap) {
                    bitmapLease?.release()
                }
                secondPassInFlight.set(false)
                finishCaller(attachSecondPassDiagState(blocks, WeChatChatBackfillVerifier.OcrSecondPassDiagState.SKIPPED_IN_FLIGHT))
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
                block(!closed)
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

        fun tryStoreLatest(frame: T, onDiscardPrevious: (T) -> Unit): Boolean = synchronized(lock) {
            if (closed) {
                onDiscardPrevious(frame)
                false
            } else {
                val prev = captured
                captured = frame
                if (prev != null) onDiscardPrevious(prev)
                true
            }
        }

        fun <R> peekDigest(block: (T) -> R): R? = synchronized(lock) {
            captured?.let(block)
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

    private fun frameStabilityDigest(bmp: Bitmap): Long {
        if (bmp.isRecycled) return 0L
        var h = 1125899906842597L
        val w = bmp.width
        val hgt = bmp.height
        if (w <= 0 || hgt <= 0) return h
        var py = 0
        while (py < hgt) {
            var px = 0
            while (px < w) {
                val c = bmp.getPixel(px, py)
                h = h * 31L + (c and 0x00FFFFFF).toLong()
                px += 32
            }
            py += 32
        }
        return h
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
        preservePartialOnTimeout: Boolean = false,
        contrastConflictRecheck: Boolean = false,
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
        return recognizeOnDevice(
            bitmap,
            captureW,
            captureH,
            context.applicationContext ?: context,
            recheckMeId,
            preservePartialOnTimeout,
            contrastConflictRecheck,
        )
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

            val createdAtMs = System.currentTimeMillis()
            val minAcceptAtMs = createdAtMs + 500L
            val hardDeadlineAcceptMs = createdAtMs + 1800L
            val lastAcceptedFrameAtMs = java.util.concurrent.atomic.AtomicLong(0L)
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
                        val nowStoreMs = System.currentTimeMillis()
                        if (!captureState.hasCaptured()) {
                            // Always keep the first decoded frame as a fallback so static surfaces never yield OCR_NO_FRAME.
                            lastAcceptedFrameAtMs.set(0L)
                            captureState.tryStoreLatest(Triple(bmp, frameW, frameH)) { rejected ->
                                runCatching { if (!rejected.first.isRecycled) rejected.first.recycle() }
                            }
                        } else if (nowStoreMs >= minAcceptAtMs) {
                            // Prefer fresher frames once window transition settles (or force accept after hard cap).
                            val prevArrival = lastAcceptedFrameAtMs.get()
                            if (prevArrival == 0L || nowStoreMs >= hardDeadlineAcceptMs || prevArrival >= minAcceptAtMs) {
                                lastAcceptedFrameAtMs.set(nowStoreMs)
                            }
                            captureState.tryStoreLatest(Triple(bmp, frameW, frameH)) { rejected ->
                                runCatching { if (!rejected.first.isRecycled) rejected.first.recycle() }
                            }
                        } else {
                            runCatching { if (!bmp.isRecycled) bmp.recycle() }
                        }
                        bmp = null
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

            val deadline = createdAtMs + maxOf(timeoutMs, 3200L)
            while (
                !projectionStoppedUnexpectedly.get() &&
                System.currentTimeMillis() < deadline
            ) {
                val nowMs = System.currentTimeMillis()
                val lastArrival = lastAcceptedFrameAtMs.get()
                if (captureState.hasCaptured() && nowMs >= minAcceptAtMs) {
                    if (lastArrival > 0L && nowMs - lastArrival >= 260L) break
                    if (nowMs >= hardDeadlineAcceptMs) break
                }
                delay(50L)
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
        val maxRowHeightPx = max(120, source.height / 16)
        val maxRowWidthPx = max(1200, source.width)
        if (rect.height() !in 6..maxRowHeightPx || rect.width() !in 20..maxRowWidthPx) return emptyList()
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
        preservePartialOnTimeout: Boolean = false,
        contrastConflictRecheck: Boolean = false,
        recycleBitmapOnExit: Boolean = true,
    ): List<OcrLineBlock> {
        val cachedPixels = AtomicReference(extractBitmapPixelsOrNull(bitmap, widthPx, heightPx))
        try {
        val baseRecognized = recognizeWithDriver(
            widthPx = widthPx,
            heightPx = heightPx,
            pixelReader = { px, py ->
                val arr = cachedPixels.get()
                if (arr != null && px in 0 until widthPx && py in 0 until heightPx) {
                    arr[py * widthPx + px]
                } else {
                    bitmap.getPixel(px, py)
                }
            },
            recycleBitmap = {
                // Deferred to recognizeOnDevice finally block so optional contrast recheck can still read pixels
            },
        secondPassFactory = { openOptionalSecondPassVerifier(appContext) },
        secondPassTimeoutMs = DEFAULT_SECOND_PASS_TIMEOUT_MS,
        secondPassInitTimeoutMs = COLD_SECOND_PASS_INIT_TIMEOUT_MS,
        meRowReader = if (!recheckMeId) null else { bounds ->
            withTimeoutOrNull(2200L) { recognizeMeRow(bitmap, bounds, appContext) }.orEmpty()
        },
        preservePartialOnTimeout = preservePartialOnTimeout,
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

        // Reject the whole ambiguous frame. Dropping individual bubbles could advance the cursor past them.
        if (secondPassHealth.requiresRetry(baseRecognized)) {
            Log.w(LOG_TAG, "OCR retry: timeouts=${secondPassHealth.timeouts} skips=${secondPassHealth.skips}")
            throw OcrCaptureException("OCR_SECOND_PASS_DEGRADED", "二次识字连续未完成，低置信度画面须重新核验")
        }
        val contrastChecked = if (contrastConflictRecheck && !recheckMeId) {
            runContrastConflictMlKitRecheck(bitmap, widthPx, heightPx, baseRecognized)
        } else {
            baseRecognized
        }
        return corroborateWithMlKitCropFallback(contrastChecked, bitmap, appContext)
        } finally {
            cachedPixels.set(null)
            if (recycleBitmapOnExit && !bitmap.isRecycled) bitmap.recycle()
        }
    }


    internal fun shouldRunContrastConflictMlKitRecheck(block: OcrLineBlock): Boolean {
        if (WeChatChatBackfillVerifier.hasOrthographicVariantCorroboration(block)) return false
        val p = block.text.trim()
        val s = block.secondaryText.trim()
        if (p.length !in 2..80 || s.length !in 2..80) return false
        if (block.confidence.isFinite() && block.confidence >= 0.70f) return false
        if (!block.secondaryConfidence.isFinite() || block.secondaryConfidence < 0.90f || block.secondaryConfidence > 1.0f) return false
        if (p.contains("微信号") || p.contains("wechat", ignoreCase = true)) return false
        if (s.contains("微信号") || s.contains("wechat", ignoreCase = true)) return false
        if (block.boundsNorm.size != 4) return false
        val cy = (block.boundsNorm[1] + block.boundsNorm[3]) / 2
        if (cy !in 145..915) return false
        val cp = WeChatChatBackfillVerifier.canonicalizeCjkSentencePunctuationLine(p)
        val cs = WeChatChatBackfillVerifier.canonicalizeCjkSentencePunctuationLine(s)
        if (cp != null && cs != null && cp == cs) return false
        return p != s
    }

    private fun foldCommonTraditionalHan(ch: Char): Char = when (ch) {
        '別' -> '别'
        '錯' -> '错'
        '認' -> '认'
        '請' -> '请'
        '確' -> '确'
        '戶' -> '户'
        '讀' -> '读'
        '執' -> '执'
        '顯' -> '显'
        '處' -> '处'
        '隊' -> '队'
        '復' -> '复'
        '發' -> '发'
        '動' -> '动'
        '經' -> '经'
        '著' -> '着'
        '於' -> '于'
        '臺' -> '台'
        '裡' -> '里'
        '羣' -> '群'
        '門' -> '门'
        '個' -> '个'
        '見' -> '见'
        '問' -> '问'
        '說' -> '说'
        '還' -> '还'
        '這' -> '这'
        '會' -> '会'
        '時' -> '时'
        '過' -> '过'
        '長' -> '长'
        '開' -> '开'
        '關' -> '关'
        '錄', '録' -> '录'
        '記' -> '记'
        '紀' -> '纪'
        '綁' -> '绑'
        '測' -> '测'
        '連' -> '连'
        '遠' -> '远'
        '號' -> '号'
        '單' -> '单'
        '額' -> '额'
        '購' -> '购'
        '買' -> '买'
        '價' -> '价'
        '錢' -> '钱'
        '萬' -> '万'
        '億' -> '亿'
        '兩' -> '两'
        '嗎' -> '吗'
        else -> ch
    }

    private fun normalizeFullWidthAsciiForOcrCompare(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                in '０'..'９' -> sb.append(('0'.code + (ch.code - '０'.code)).toChar())
                in 'Ａ'..'Ｚ' -> sb.append(('A'.code + (ch.code - 'Ａ'.code)).toChar())
                in 'ａ'..'ｚ' -> sb.append(('a'.code + (ch.code - 'ａ'.code)).toChar())
                '．' -> sb.append('.')
                '：' -> sb.append(':')
                '／' -> sb.append('/')
                '％' -> sb.append('%')
                '－' -> sb.append('-')
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private val SEMANTIC_CRITICAL_HAN_CHARS = setOf(
        '不', '无', '未', '非', '勿', '吗', '呢',
        '零', '一', '二', '三', '四', '五', '六', '七', '八', '九', '十', '百', '千', '万', '亿', '两',
    )

    internal fun hasSemanticOrTokenConflictForOcrAdoption(primaryRaw: String, secondaryRaw: String): Boolean {
        val pTrim = primaryRaw.trim()
        val sTrim = secondaryRaw.trim()
        if (VerifiedSendOcrPolicy.criticalTokens(pTrim) != VerifiedSendOcrPolicy.criticalTokens(sTrim)) return true

        val pFolded = pTrim.map { foldCommonTraditionalHan(it) }.joinToString("")
        val sFolded = sTrim.map { foldCommonTraditionalHan(it) }.joinToString("")
        if (VerifiedSendOcrPolicy.criticalHan(pFolded) != VerifiedSendOcrPolicy.criticalHan(sFolded)) return true
        for (ch in SEMANTIC_CRITICAL_HAN_CHARS) {
            if (pFolded.count { it == ch } != sFolded.count { it == ch }) return true
        }
        // Guard '别' unless it is part of '错别字' in both strings
        val pBie = pFolded.replace("错别字", "").count { it == '别' }
        val sBie = sFolded.replace("错别字", "").count { it == '别' }
        if (pBie != sBie) return true
        for (kw in listOf("取消", "退款", "退货", "确认", "发货", "开票")) {
            if (pFolded.contains(kw) != sFolded.contains(kw)) return true
        }
        return false
    }

    internal fun extractFoldedHanAndDigits(raw: String): Pair<String, String> {
        val norm = normalizeFullWidthAsciiForOcrCompare(raw)
        val han = StringBuilder()
        val digits = StringBuilder()
        for (ch in norm) {
            if (ch in '0'..'9') {
                digits.append(ch)
                han.append(ch)
            } else if (ch.isHanIdeograph()) {
                han.append(foldCommonTraditionalHan(ch))
            }
        }
        return han.toString() to digits.toString()
    }

    internal fun canAdoptHighConfidenceSecondaryOnLowPrimary(
        primaryRaw: String,
        primaryConf: Float,
        secondaryRaw: String,
        secondaryConf: Float,
        contrastRawSamples: List<String>,
    ): Boolean {
        if (secondaryConf !in 0.90f..1f) return false
        if (primaryConf.isFinite() && primaryConf >= 0.65f) return false
        val p = primaryRaw.trim()
        val s = secondaryRaw.trim()
        if (p.isEmpty() || s.isEmpty()) return false
        if (p.contains("微信号") || s.contains("微信号") ||
            p.contains("wechat", ignoreCase = true) || s.contains("wechat", ignoreCase = true)
        ) {
            return false
        }
        val pFolded = normalizeFullWidthAsciiForOcrCompare(p).map { foldCommonTraditionalHan(it) }.joinToString("")
        val sFolded = normalizeFullWidthAsciiForOcrCompare(s).map { foldCommonTraditionalHan(it) }.joinToString("")
        // Never rewrite operator commands (including Traditional 交還/記錄/綁定) without strict command corroboration
        val cmdPrefixRe = Regex("""^\s*(?:接管|交还|记录|纪录|绑定|回\s*\d{1,6})""")
        if (cmdPrefixRe.containsMatchIn(pFolded) || cmdPrefixRe.containsMatchIn(sFolded)) return false

        // Strictly reject ANY model/alphanumeric/decimal/amount/negation discrepancy BEFORE contrast or edit-distance checks!
        if (hasSemanticOrTokenConflictForOcrAdoption(p, s)) return false

        val (priCore, priDigits) = extractFoldedHanAndDigits(p)
        val (secCore, secDigits) = extractFoldedHanAndDigits(s)
        if (priDigits != secDigits) return false
        val secHanCount = secCore.count { it.isHanIdeograph() }
        if (secHanCount < 4) return false
        // Forbid Han insertions/deletions (e.g. "请不要取消订单" -> "请取消订单"): require exact Han+digit core length equality
        if (priCore.length != secCore.length) return false

        // 1. If any contrast-enhanced ML Kit sample matches PP-OCRv4's exact Han+Digit core and tokens (e.g. trailing kaomoji differed)
        for (sample in contrastRawSamples) {
            if (hasSemanticOrTokenConflictForOcrAdoption(sample, s)) continue
            val (sampleCore, sampleDigits) = extractFoldedHanAndDigits(sample)
            if (sampleDigits == secDigits && sampleCore == secCore) {
                return true
            }
        }

        // 2. Digit-safe high-confidence PP-OCRv4 rescue when primary ML Kit is weak (<0.62) and reads the same-length Han sentence with 1-2 CJK visual typos (e.g. 设->没, 清->请)
        if (primaryConf.isFinite() && primaryConf >= 0.62f) return false
        val maxLen = secCore.length
        val allowedDist = if (maxLen >= 7) 2 else 1
        return WeChatOcrChatNavigator.boundedEditDistanceForOcr(priCore, secCore, allowedDist) <= allowedDist
    }

    internal fun canWriteContrastResult(primary: String, secondary: String, contrast: String): Boolean =
        !hasSemanticOrTokenConflictForOcrAdoption(primary, secondary) &&
            !hasSemanticOrTokenConflictForOcrAdoption(contrast, secondary) &&
            extractFoldedHanAndDigits(primary).first.length == extractFoldedHanAndDigits(secondary).first.length

    private suspend fun runContrastConflictMlKitRecheck(
        sourceBitmap: Bitmap,
        widthPx: Int,
        heightPx: Int,
        blocks: List<OcrLineBlock>,
    ): List<OcrLineBlock> {
        if (sourceBitmap.isRecycled) return blocks
        val candidates = blocks.mapIndexedNotNull { idx, b ->
            if (hasUsableContrastBounds(b.boundsNorm) && shouldRunContrastConflictMlKitRecheck(b)) idx to b else null
        }.sortedByDescending { it.second.boundsNorm[1] }.take(8)
        Log.i(
            LOG_TAG,
            "[LIVE_OCR_RECHECK] candidates=${candidates.size} details=" + candidates.joinToString(",") { (_, b) ->
                "pConf=%.3f,secConf=%.3f,b=%s".format(b.confidence, b.secondaryConfidence, b.boundsNorm.joinToString("."))
            },
        )
        if (candidates.isEmpty()) return blocks
        val out = blocks.toMutableList()
        for ((idx, blk) in candidates) {
            val rect = Rect(
                blk.boundsNorm[0] * widthPx / 1000,
                blk.boundsNorm[1] * heightPx / 1000,
                blk.boundsNorm[2] * widthPx / 1000,
                computeContrastRecheckCropBottomNorm(blk.boundsNorm) * heightPx / 1000,
            )
            if (rect.width() < 20 || rect.height() !in 8..200) continue
            val padX = 12
            val padY = (rect.height() * 0.1f).toInt().coerceAtLeast(2)
            rect.inset(-padX, -padY)
            if (!rect.intersect(0, 0, widthPx, heightPx)) continue
            val secCanon = canonicalizeForContrastMatch(blk.secondaryText)
            var best: OcrLineBlock? = null
            val contrastSamples = mutableListOf<String>()
            val contrastRawSamples = mutableListOf<String>()
            for (contrastParam in listOf(2.2f to -180f, 3.5f to -420f, 1.5f to -70f)) {
                if (best != null) break
                val enhanced = runCatching { buildContrastEnhancedRowBitmap(sourceBitmap, rect, contrastParam.first, contrastParam.second) }.getOrNull() ?: continue
                val lines = withTimeoutOrNull(1500L) {
                    recognizeMlKitPlainLines(enhanced, recycleBitmapOnComplete = true)
                }.orEmpty()
                val firstRaw = lines.firstOrNull()?.text?.trim().orEmpty()
                if (firstRaw.isNotEmpty()) contrastRawSamples.add(firstRaw)
                canonicalizeForContrastMatch(firstRaw)?.let { contrastSamples.add(it) }
                best = lines.firstOrNull { line ->
                    val lc = canonicalizeForContrastMatch(line.text)
                    lc != null && secCanon != null && lc == secCanon
                }
                if (best == null) {
                    Log.i(
                        LOG_TAG,
                        "[LIVE_OCR_RECHECK] miss param=$contrastParam count=${lines.size}",
                    )
                }
            }
            if (best == null && secCanon != null &&
                !hasSemanticOrTokenConflictForOcrAdoption(blk.text, blk.secondaryText) &&
                isCrossEngineSingleCharConfirmed(contrastSamples, secCanon, blk.secondaryConfidence)
            ) {
                best = OcrLineBlock(
                    text = blk.secondaryText.trim(),
                    boundsNorm = blk.boundsNorm.copyOf(),
                    confidence = 0.7f,
                )
                Log.i(LOG_TAG, "[LIVE_OCR_RECHECK] cross-engine single-char confirmed via repeated ML Kit samples secConf=${blk.secondaryConfidence}")
            }
            if (best == null &&
                canAdoptHighConfidenceSecondaryOnLowPrimary(
                    primaryRaw = blk.text,
                    primaryConf = blk.confidence,
                    secondaryRaw = blk.secondaryText,
                    secondaryConf = blk.secondaryConfidence,
                    contrastRawSamples = contrastRawSamples,
                )
            ) {
                best = OcrLineBlock(
                    text = blk.secondaryText.trim(),
                    boundsNorm = blk.boundsNorm.copyOf(),
                    confidence = 0.75f,
                )
                Log.i(LOG_TAG, "[LIVE_OCR_RECHECK] adopted high-conf PP-OCRv4 secondary on weak primary pConf=${blk.confidence} secConf=${blk.secondaryConfidence}")
            }
            if (best != null && canWriteContrastResult(blk.text, blk.secondaryText, best.text)) {
                out[idx] = blk.copy(
                    text = blk.secondaryText.trim(),
                    confidence = best.confidence.coerceIn(0.7f, 1.0f),
                    anchorPrimaryText = if (blk.anchorPrimaryText.isNotEmpty()) blk.anchorPrimaryText else blk.text,
                )
                Log.i(
                    LOG_TAG,
                    "[LIVE_OCR_RECHECK] matched secondary via contrast ML Kit secConf=${blk.secondaryConfidence} newConf=${out[idx].confidence} len=${out[idx].text.length}",
                )
            }
        }
        return out
    }

    /**
     * Input blocks reaching contrast recheck are already merged multi-line clusters whose boundsNorm[3]
     * is the bottom of the last physical line. Multiplying height by lineCount previously doubled the
     * height and cropped the next timestamp / message below the bubble, making an exact match impossible.
     */
    internal fun hasUsableContrastBounds(b: IntArray): Boolean =
        b.size == 4 && b[0] in 0..999 && b[2] in (b[0] + 1)..1000 &&
            b[1] in 0..887 && b[3] in (b[1] + 1)..1000

    internal fun computeContrastRecheckCropBottomNorm(boundsNorm: IntArray): Int {
        if (boundsNorm.size != 4) return 895
        val top = boundsNorm[1].coerceIn(0, 895)
        if (top + 8 > 895) return 895
        return boundsNorm[3].coerceIn(top + 8, 895)
    }

    /**
     * Cross-engine corroboration for contrast recheck only (never alters general low-conf policy):
     * require at least two independent contrast-enhanced ML Kit passes to produce the exact same
     * canonical line, which matches the high-confidence (>=0.98) secondary pass on every char except
     * a single Han character substitution on a sufficiently long line (>=12 canonical chars).
     */
    internal fun isCrossEngineSingleCharConfirmed(
        contrastSamplesCanon: List<String>,
        secCanon: String,
        secondaryConf: Float,
    ): Boolean {
        if (!secondaryConf.isFinite() || secondaryConf < 0.98f) return false
        if (secCanon.length < 12) return false
        if (contrastSamplesCanon.count { it == secCanon } >= 2) return true
        val matchingOthers = contrastSamplesCanon.filter { cand ->
            if (cand.length != secCanon.length) return@filter false
            var diffs = 0
            for (i in secCanon.indices) {
                val a = cand[i]
                val b = secCanon[i]
                if (a != b) {
                    if (!a.isHanIdeograph() || !b.isHanIdeograph()) return@filter false
                    if (foldCommonTraditionalHan(a) in SEMANTIC_CRITICAL_HAN_CHARS ||
                        foldCommonTraditionalHan(b) in SEMANTIC_CRITICAL_HAN_CHARS
                    ) {
                        return@filter false
                    }
                    diffs++
                }
            }
            diffs == 1
        }
        return matchingOthers.distinct().size >= 1 && matchingOthers.size >= 2
    }

    private fun Char.isHanIdeograph(): Boolean =
        Character.UnicodeScript.of(code) == Character.UnicodeScript.HAN

    internal fun canonicalizeForContrastMatch(raw: String): String? {
        val perLine = raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val sb = StringBuilder()
        for (ln in perLine) {
            val c = WeChatChatBackfillVerifier.canonicalizeCjkSentencePunctuationLine(ln) ?: return null
            val compact = c.filter { ch -> !ch.isWhitespace() }
            for (i in compact.indices) {
                var ch = compact[i]
                if (ch == '著') ch = '着'
                if (ch == '-' || ch == '–' || ch == '－') {
                    val prevCjk = i > 0 && Character.UnicodeScript.of(compact[i - 1].code) == Character.UnicodeScript.HAN
                    val nextCjk = i + 1 < compact.length && Character.UnicodeScript.of(compact[i + 1].code) == Character.UnicodeScript.HAN
                    if (prevCjk || nextCjk) {
                        sb.append('一')
                        continue
                    }
                }
                sb.append(ch)
            }
        }
        return sb.toString().takeIf { it.isNotEmpty() }
    }

    private fun buildContrastEnhancedRowBitmap(source: Bitmap, rect: Rect, scale: Float, bias: Float): Bitmap {
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(
                floatArrayOf(
                    scale, 0f, 0f, 0f, bias,
                    0f, scale, 0f, 0f, bias,
                    0f, 0f, scale, 0f, bias,
                    0f, 0f, 0f, 1f, 0f,
                ),
            )
        }
        val crop = Bitmap.createBitmap(rect.width() * 2, rect.height() * 2, Bitmap.Config.ARGB_8888)
        try {
            Canvas(crop).drawBitmap(source, rect, Rect(0, 0, crop.width, crop.height), paint)
            return crop
        } catch (t: Throwable) {
            crop.recycle()
            throw t
        }
    }

    private suspend fun recognizeMlKitPlainLines(
        bitmap: Bitmap,
        recycleBitmapOnComplete: Boolean = false,
    ): List<OcrLineBlock> =
        suspendCancellableCoroutine { cont ->
            val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            val widthSnapshot = bitmap.width
            val heightSnapshot = bitmap.height
            var ownedByCallback = false
            try {
                val task = recognizer.process(InputImage.fromBitmap(bitmap, 0))
                ownedByCallback = true
                task.addOnCompleteListener { completedTask ->
                    try {
                        runCatching { recognizer.close() }
                        if (!cont.isActive) return@addOnCompleteListener
                        if (completedTask.isSuccessful) {
                            val list = mutableListOf<OcrLineBlock>()
                            for (tb in completedTask.result.textBlocks) {
                                for (ln in tb.lines) {
                                    val bb = ln.boundingBox ?: continue
                                    val nb = toNormalizedLineBlock(
                                        rawText = ln.text,
                                        left = bb.left,
                                        top = bb.top,
                                        right = bb.right,
                                        bottom = bb.bottom,
                                        widthPx = widthSnapshot,
                                        heightPx = heightSnapshot,
                                        rawConfidence = ln.confidence,
                                    ) ?: continue
                                    list.add(nb)
                                }
                            }
                            list.sortWith(compareBy<OcrLineBlock> { it.boundsNorm[1] }.thenBy { it.boundsNorm[0] })
                            val singleLineText = if (list.size == 1) list[0].text.trim() else null
                            if (singleLineText != null) {
                                cont.resume(listOf(list[0].copy(text = singleLineText)))
                            } else {
                                // Preserve original concatenated order when ML Kit splits into multiple fragments
                                val joined = list.joinToString("") { it.text.trim() }.trim()
                                if (joined.isNotEmpty()) {
                                    cont.resume(listOf(list.first().copy(text = joined)))
                                } else {
                                    cont.resume(emptyList())
                                }
                            }
                        } else {
                            cont.resume(emptyList())
                        }
                    } finally {
                        if (recycleBitmapOnComplete) {
                            runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
                        }
                    }
                }
            } catch (t: Throwable) {
                runCatching { recognizer.close() }
                if (recycleBitmapOnComplete && !ownedByCallback) {
                    runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
                }
                if (cont.isActive) cont.resume(emptyList())
            }
        }

    internal suspend fun recognizeWithDriver(
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        recycleBitmap: () -> Unit,
        secondPassFactory: (() -> SecondaryLineVerifier?)? = null,
        secondPassTimeoutMs: Long = DEFAULT_SECOND_PASS_TIMEOUT_MS,
        secondPassInitTimeoutMs: Long = 0L,
        meRowReader: (suspend (IntArray) -> List<OcrLineBlock>)? = null,
        preservePartialOnTimeout: Boolean = false,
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
                                            val needMeMenuCheck = (meRowReader != null) &&
                                                WeChatChatBackfillVerifier.shouldConsiderMeMenuRegionRecheck(blocks, widthPx, heightPx, pixelReader)
                                            if (secondPassFactory != null &&
                                                (blocks.any { needsSecondPass(it, meRowReader != null) } || needProfileCheck || needMeMenuCheck)
                                            ) {
                                                rawBlocksForSecondPass = blocks
                                                deferReleaseToCoroutine = true
                                            } else {
                                                val baseBlocks = attachSecondPassDiagState(
                                                    blocks,
                                                    WeChatChatBackfillVerifier.OcrSecondPassDiagState.NOT_NEEDED,
                                                ).let {
                                                    if (meRowReader != null) attachMeMenuSkipReasonIfDebug(it, widthPx, heightPx, pixelReader) else it
                                                }
                                                val preBar = if (meRowReader == null && widthPx >= 200 && heightPx >= 300) {
                                                    measureBottomInputBarForChat(
                                                        blocks = baseBlocks,
                                                        widthPx = widthPx,
                                                        heightPx = heightPx,
                                                        pixelReader = pixelReader,
                                                        isCancelled = { !isSubscribed() },
                                                    )
                                                } else {
                                                    null
                                                }
                                                val bubbleSegmented = assignBubbleContainersFromSamplerWithMeasurement(
                                                    blocks = baseBlocks,
                                                    widthPx = widthPx,
                                                    heightPx = heightPx,
                                                    pixelReader = pixelReader,
                                                    precomputedInputBar = preBar,
                                                )
                                                segmentedDirect = if (meRowReader == null) {
                                                    attachHistoryMediaBoundaryObservation(
                                                        blocks = bubbleSegmented,
                                                        widthPx = widthPx,
                                                        heightPx = heightPx,
                                                        pixelReader = pixelReader,
                                                        isCancelled = { !isSubscribed() },
                                                        precomputedInputBar = preBar,
                                                    )
                                                } else {
                                                    bubbleSegmented
                                                }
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
                preservePartialOnTimeout = preservePartialOnTimeout,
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
                val callerCtx = coroutineContext
                val preBar = if (widthPx >= 200 && heightPx >= 300) {
                    measureBottomInputBarForChat(
                        blocks = withSecondPass,
                        widthPx = widthPx,
                        heightPx = heightPx,
                        pixelReader = pixelReader,
                        isCancelled = { !callerCtx.isActive },
                    )
                } else {
                    null
                }
                val bubbleSegmented = assignBubbleContainersFromSamplerWithMeasurement(
                    blocks = withSecondPass,
                    widthPx = widthPx,
                    heightPx = heightPx,
                    pixelReader = pixelReader,
                    precomputedInputBar = preBar,
                )
                val trailingExactUsed = AtomicBoolean(false)
                val trailingExactReader: ((IntArray) -> SecondaryLineResult?)? = if (secondPassFactory == null) {
                    null
                } else {
                    { probeBounds ->
                        if (!callerCtx.isActive || !trailingExactUsed.compareAndSet(false, true)) {
                            null
                        } else {
                            runBoundedSingleExactProbe(
                                boundsNorm = probeBounds,
                                widthPx = widthPx,
                                heightPx = heightPx,
                                pixelReader = pixelReader,
                                verifierFactory = { secondPassFactory.invoke() },
                                bitmapLease = bitmapLease,
                                timeoutMs = 800L,
                                isCancelled = { !callerCtx.isActive },
                            )
                        }
                    }
                }
                attachHistoryMediaBoundaryObservation(
                    blocks = bubbleSegmented,
                    widthPx = widthPx,
                    heightPx = heightPx,
                    pixelReader = pixelReader,
                    isCancelled = { !callerCtx.isActive },
                    precomputedInputBar = preBar,
                    trailingRowExactReader = trailingExactReader,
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

    private fun canonicalForCropCompare(raw: String): String =
        raw.replace('：', ':').replace(Regex("\\s+"), "").trim()

    private fun matchesCropCorroborationText(orig: String, crop: String, isWxId: Boolean): Boolean {
        if (canonicalForCropCompare(orig) == canonicalForCropCompare(crop)) return true
        if (isWxId) return false
        val c1 = WeChatChatBackfillVerifier.canonicalizeCjkSentencePunctuationLine(orig) ?: return false
        val c2 = WeChatChatBackfillVerifier.canonicalizeCjkSentencePunctuationLine(crop) ?: return false
        return c1 == c2
    }

    private fun isSingleNonDigitCjkDiff(orig: String, crop: String): Boolean {
        val a = canonicalForCropCompare(orig)
        val b = canonicalForCropCompare(crop)
        if (a.length != b.length || a.length < 8) return false
        var diffs = 0
        var cjkCount = 0
        for (i in a.indices) {
            if (a[i].code in 0x4E00..0x9FFF) cjkCount++
            if (a[i] != b[i]) {
                if (a[i].isDigit() || b[i].isDigit() || a[i] in 'A'..'Z' || a[i] in 'a'..'z' || b[i] in 'A'..'Z' || b[i] in 'a'..'z') return false
                diffs++
                if (diffs > 1) return false
            }
        }
        return diffs == 1 && cjkCount >= 6
    }

    private fun cropDiffDiag(orig: String, crop: String): String {
        val a = canonicalForCropCompare(orig)
        val b = canonicalForCropCompare(crop)
        val minLen = minOf(a.length, b.length)
        var diffs = kotlin.math.abs(a.length - b.length)
        var digitDiff = false
        for (i in 0 until minLen) {
            if (a[i] != b[i]) {
                diffs++
                if (a[i].isDigit() || b[i].isDigit()) digitDiff = true
            }
        }
        return "diffs=$diffs digitDiff=$digitDiff"
    }

    /**
     * When the optional PpOcr second-pass model is not packaged in the build, secondaryText stays empty
     * for every line and any line scoring in [0.40, 0.70) would otherwise fail closed forever.
     * Re-crop the exact line on an independent 2x contrast-enhanced bitmap and run ML Kit again:
     * mark mlkitCropCorroborated only when the two independent reads agree on the exact canonical text.
     */
    private suspend fun corroborateWithMlKitCropFallback(
        blocks: List<OcrLineBlock>,
        source: Bitmap,
        context: Context,
    ): List<OcrLineBlock> {
        if (blocks.isEmpty() || source.isRecycled) return blocks
        val candidates = blocks.withIndex().filter { (_, b) ->
            if (b.boundsNorm.size != 4 || b.mlkitCropCorroborated) return@filter false
            val t = b.text.trim()
            if (t.isEmpty() || !b.confidence.isFinite() || b.confidence < 0.40f) return@filter false
            val isWxId = t.startsWith("微信号") || t.startsWith("WeChat ID")
            if (isWxId && b.confidence < 0.88f) return@filter true
            b.confidence < WeChatChatBackfillVerifier.MIN_OCR_CONFIDENCE &&
                (b.secondaryText.isBlank() || b.secondaryConfidence < WeChatChatBackfillVerifier.MIN_OCR_CONFIDENCE) &&
                (b.boundsNorm[1] in 75..890 ||
                    (b.boundsNorm[1] in 35..74 && b.boundsNorm[0] >= 20 && b.boundsNorm[2] <= 885 &&
                        !Regex("""^\d{1,2}:\d{2}$""").matches(t))) &&
                b.boundsNorm[2] > b.boundsNorm[0] &&
                b.boundsNorm[3] > b.boundsNorm[1]
        }.sortedWith(compareBy<IndexedValue<OcrLineBlock>> {
            val t = it.value.text.trim()
            when {
                t.startsWith("微信号") -> 0
                VerifiedOperatorCommand.parse(t) != null -> 0
                t.startsWith("绑定") -> 1
                // Always corroborate newest bottom chat lines (both left inbound and right manual self)
                // before older lines above so a crowded screen can never starve the latest message past .take(12).
                it.value.boundsNorm[1] >= 550 && (it.value.boundsNorm[0] in 100..300 || it.value.boundsNorm[2] >= 700) -> 1
                it.value.boundsNorm[1] in 95..200 && it.value.text.length <= 10 -> 2
                it.value.boundsNorm[1] < 460 && it.value.text.length <= 12 -> 3
                else -> 4
            }
        }.thenByDescending { it.value.boundsNorm[1] }.thenBy { it.index }).take(12)

        if (candidates.isEmpty()) return blocks
        val updated = blocks.toMutableList()
        for (entry in candidates) {
            coroutineContext.ensureActive()
            if (source.isRecycled) break
            val orig = updated[entry.index]
            val isWxId = orig.text.trim().startsWith("微信号") || orig.text.trim().startsWith("WeChat ID")
            val isOpCmd = VerifiedOperatorCommand.parse(orig.text) != null ||
                (orig.boundsNorm[1] >= 550 && orig.boundsNorm[0] in 100..300 && orig.text.trim().length in 2..80)
            val lines = withTimeoutOrNull(1800L) {
                recognizeContrastRowCrop(source, orig.boundsNorm, context)
            }.orEmpty()
            val texts = lines.map { it.text.trim() }.filter { it.isNotEmpty() }
            if (texts.isEmpty()) continue
            val joined = texts.joinToString("")
            val minCropConf = lines.minOf { it.confidence }
            val matched = matchesCropCorroborationText(orig.text, joined, isWxId) && minCropConf >= 0.45f
            if (isOpCmd && !matched) {
                // Contrast matrix (2x - 245) can clip thin CJK/digit strokes on crisp WeChat bubbles.
                // Confirm with an independent unenhanced 2x crop using the same CJK punctuation folding.
                val linesRaw = withTimeoutOrNull(1800L) {
                    recognizeContrastRowCrop(source, orig.boundsNorm, context, tight = false, enhance = false)
                }.orEmpty()
                val textsRaw = linesRaw.map { it.text.trim() }.filter { it.isNotEmpty() }
                val joinedRaw = textsRaw.joinToString("")
                val minConfRaw = linesRaw.minOfOrNull { it.confidence } ?: 0f
                val matchRaw = textsRaw.isNotEmpty() &&
                    matchesCropCorroborationText(orig.text, joinedRaw, isWxId = false) &&
                    minConfRaw >= 0.45f
                val isStrictCmd = VerifiedOperatorCommand.parse(orig.text) != null
                val cropsAgree = !isStrictCmd && textsRaw.isNotEmpty() &&
                    matchesCropCorroborationText(joined, joinedRaw, isWxId = false) &&
                    minCropConf >= 0.45f && minConfRaw >= 0.45f
                val singleCjkJitter = !isStrictCmd && textsRaw.isNotEmpty() &&
                    isSingleNonDigitCjkDiff(orig.text, joinedRaw) &&
                    orig.confidence >= 0.55f && minConfRaw >= 0.55f
                android.util.Log.i(
                    "TouchLink",
                    "[OCR] mlkit_op_fb matchRaw=$matchRaw cropsAgree=$cropsAgree singleCjk=$singleCjkJitter origConf=${"%.3f".format(orig.confidence)} c1=${"%.3f".format(minCropConf)} cRaw=${"%.3f".format(minConfRaw)} origLen=${orig.text.length} rawLen=${joinedRaw.length} ${cropDiffDiag(orig.text, joinedRaw)}",
                )
                if (matchRaw) {
                    updated[entry.index] = orig.copy(mlkitCropCorroborated = true)
                } else if (cropsAgree) {
                    // Two independent 2x crops agree verbatim -> trust their consensus over full-frame jitter.
                    updated[entry.index] = orig.copy(text = joinedRaw, mlkitCropCorroborated = true)
                } else if (singleCjkJitter) {
                    updated[entry.index] = orig.copy(mlkitCropCorroborated = true)
                }
                continue
            }
            if (isWxId && !matched) {
                // High-confidence single OCR error on 微信号 (e.g. missing a letter). Try a tighter crop without contrast filter.
                val lines2 = withTimeoutOrNull(1800L) {
                    recognizeContrastRowCrop(source, orig.boundsNorm, context, tight = true, enhance = false)
                }.orEmpty()
                val texts2 = lines2.map { it.text.trim() }.filter { it.isNotEmpty() }
                val joined2 = texts2.joinToString("")
                val minConf2 = lines2.minOfOrNull { it.confidence } ?: 0f
                val match2 = texts2.isNotEmpty() &&
                    canonicalForCropCompare(joined) == canonicalForCropCompare(joined2) &&
                    minCropConf >= 0.45f && minConf2 >= 0.45f &&
                    Regex("""^(?:微信号|WeChat\s*ID)\s*[:：]?\s*[A-Za-z][A-Za-z0-9_-]{3,63}$""", RegexOption.IGNORE_CASE).matches(joined2)
                android.util.Log.i("TouchLink", "[OCR] mlkit_wxid_mismatch_fix match2=$match2 origConf=${"%.3f".format(orig.confidence)} c1=${"%.3f".format(minCropConf)} c2=${"%.3f".format(minConf2)} len1=${joined.length} len2=${joined2.length}")
                if (match2) {
                    updated[entry.index] = orig.copy(text = joined2, mlkitCropCorroborated = true)
                } else {
                    // Cannot confirm exact ID -> do not let unverified high-confidence wrong ID pass
                    updated[entry.index] = orig.copy(confidence = 0.55f, mlkitCropCorroborated = false)
                }
                continue
            }
            android.util.Log.i("TouchLink", "[OCR] mlkit_crop_fb match=$matched origConf=${"%.3f".format(orig.confidence)} cropConf=${"%.3f".format(minCropConf)} matchLen=${orig.text.length==joined.length}")
            if (matched) {
                if (isWxId) {
                    val cleanLine = WeChatChatBackfillVerifier.normalizeCorroboratedInlineWechatIdLine(orig.text)
                        ?: WeChatChatBackfillVerifier.normalizeCorroboratedInlineWechatIdLine(joined)
                    if (cleanLine != null) {
                        updated[entry.index] = orig.copy(
                            text = cleanLine,
                            mlkitCropCorroborated = true,
                        )
                        continue
                    }
                    updated[entry.index] = orig.copy(confidence = 0.55f, mlkitCropCorroborated = false)
                    continue
                }
                // For profile title line (short non-label text in top band), also expose confirmed clean text via recheckedProfileTitle
                val isProfileTitleCandidate = !isWxId && !orig.text.trim().startsWith("绑定") &&
                    orig.boundsNorm[1] in 95..195 && orig.text.trim().length <= 8 && orig.secondaryText.isBlank()
                updated[entry.index] = orig.copy(
                    mlkitCropCorroborated = true,
                    recheckedProfileTitle = if (isProfileTitleCandidate) joined else orig.recheckedProfileTitle,
                    profileTitleRecheckState = if (isProfileTitleCandidate) "CONFIRMED" else orig.profileTitleRecheckState,
                )
            }
        }
        return updated
    }

    private suspend fun recognizeContrastRowCrop(source: Bitmap, boundsNorm: IntArray, context: Context, tight: Boolean = false, enhance: Boolean = true): List<OcrLineBlock> =
        withContext(Dispatchers.Default) {
            val rect = android.graphics.Rect(
                boundsNorm[0] * source.width / 1000, boundsNorm[1] * source.height / 1000,
                boundsNorm[2] * source.width / 1000, boundsNorm[3] * source.height / 1000,
            )
            val maxRowHeightPx = max(120, source.height / 12)
            if (rect.height() !in 6..maxRowHeightPx || rect.width() !in 12..source.width) return@withContext emptyList()
            val pad = if (tight) 2 else (rect.height() / 4).coerceAtLeast(4)
            rect.inset(-pad, -pad)
            if (!rect.intersect(0, 0, source.width, source.height)) return@withContext emptyList()
            val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG).apply {
                if (enhance) {
                    colorFilter = android.graphics.ColorMatrixColorFilter(
                        floatArrayOf(
                            2f, 0f, 0f, 0f, -245f,
                            0f, 2f, 0f, 0f, -245f,
                            0f, 0f, 2f, 0f, -245f,
                            0f, 0f, 0f, 1f, 0f,
                        ),
                    )
                }
            }
            val crop = android.graphics.Bitmap.createBitmap(rect.width() * 2, rect.height() * 2, android.graphics.Bitmap.Config.ARGB_8888)
            var cropOwnedByCallback = false
            try {
                android.graphics.Canvas(crop).drawBitmap(source, rect, android.graphics.Rect(0, 0, crop.width, crop.height), paint)
                // Plain ML Kit pass on the crop (no second pass inside crop)
                runCatching {
                    kotlinx.coroutines.suspendCancellableCoroutine<List<OcrLineBlock>> { cont ->
                        val recognizer = com.google.mlkit.vision.text.TextRecognition.getClient(
                            com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions.Builder().build(),
                        )
                        try {
                            val image = com.google.mlkit.vision.common.InputImage.fromBitmap(crop, 0)
                            val task = recognizer.process(image)
                            cropOwnedByCallback = true
                            task.addOnCompleteListener { completedTask ->
                                val cw = crop.width
                                val ch = crop.height
                                try {
                                    runCatching { recognizer.close() }
                                    if (!cont.isActive) return@addOnCompleteListener
                                    if (completedTask.isSuccessful) {
                                        val out = mutableListOf<OcrLineBlock>()
                                        for (blk in completedTask.result.textBlocks) {
                                            for (ln in blk.lines) {
                                                val box = ln.boundingBox ?: continue
                                                toNormalizedLineBlock(ln.text, box.left, box.top, box.right, box.bottom, cw, ch, ln.confidence)?.let { out.add(it) }
                                            }
                                        }
                                        cont.resume(out) {}
                                    } else {
                                        cont.resume(emptyList()) {}
                                    }
                                } finally {
                                    if (!crop.isRecycled) {
                                        runCatching { crop.recycle() }
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            runCatching { recognizer.close() }
                            throw t
                        }
                    }
                }.getOrDefault(emptyList())
            } finally {
                if (!cropOwnedByCallback && !crop.isRecycled) {
                    crop.recycle()
                }
            }
        }

    internal data class BottomInputBarMeasurement(
        val canvasRgb: Int,
        val bandTopPx: Int,
        val ocrInputChromeTopNorm: Int?,
        val ocrInputChromeTopPx: Int?,
        val detectedPixelInputBarTopPx: Int?,
        val hasInputBarStructure: Boolean,
        val credibleInputTopPx: Int?,
        val credibleInputTopNorm: Int?,
        val inputBarCategory: MediaProbeInputBarCategory = MediaProbeInputBarCategory.UNMEASURED,
        val inputTopBucket: MediaProbeInputTopBucket = MediaProbeInputTopBucket.NONE,
        val aspectBucket: MediaProbeFrameAspectBucket = MediaProbeFrameAspectBucket.UNKNOWN,
        val marginBucket: MediaProbeFrameMarginBucket = MediaProbeFrameMarginBucket.UNKNOWN,
    )

    internal fun classifyFrameAspectBucket(widthPx: Int, heightPx: Int): MediaProbeFrameAspectBucket {
        if (widthPx <= 0 || heightPx <= 0) return MediaProbeFrameAspectBucket.UNKNOWN
        val ratioMilli = (heightPx.toLong() * 1000L) / widthPx.toLong()
        return when {
            ratioMilli < 1200L -> MediaProbeFrameAspectBucket.LANDSCAPE_OR_SQ
            ratioMilli < 1800L -> MediaProbeFrameAspectBucket.PORTRAIT_COMPACT
            ratioMilli < 2100L -> MediaProbeFrameAspectBucket.PORTRAIT_STD
            ratioMilli < 2500L -> MediaProbeFrameAspectBucket.PORTRAIT_TALL
            else -> MediaProbeFrameAspectBucket.PORTRAIT_ULTRA_TALL
        }
    }

    private fun classifyInputTopBucket(topNorm: Int?): MediaProbeInputTopBucket = when {
        topNorm == null -> MediaProbeInputTopBucket.NONE
        topNorm < 865 -> MediaProbeInputTopBucket.LT_865
        topNorm <= 904 -> MediaProbeInputTopBucket.B865_904
        topNorm <= 965 -> MediaProbeInputTopBucket.B905_965
        else -> MediaProbeInputTopBucket.GT_965
    }

    private fun classifyFrameMarginBucket(
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        canvasRgb: Int?,
    ): MediaProbeFrameMarginBucket {
        if (widthPx < 200 || heightPx < 300) return MediaProbeFrameMarginBucket.UNKNOWN
        fun rgbLuma(c: Int): Int = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
        fun fromNormX(nx: Int): Int = ((nx.coerceIn(0, 1000) * widthPx) / 1000).coerceIn(0, widthPx - 1)
        fun fromNormY(ny: Int): Int = ((ny.coerceIn(0, 1000) * heightPx) / 1000).coerceIn(0, heightPx - 1)

        val midYs = intArrayOf(fromNormY(300), fromNormY(450), fromNormY(600), fromNormY(750))
        val innerRightX = fromNormX(880)
        var innerLightHits = 0
        for (py in midYs) {
            if (rgbLuma(pixelReader(innerRightX, py)) >= 140) innerLightHits++
        }
        val leftOuterDark = run {
            val x1 = fromNormX(2)
            val x2 = fromNormX(8)
            midYs.count { py -> rgbLuma(pixelReader(x1, py)) <= 32 || rgbLuma(pixelReader(x2, py)) <= 32 } >= 3
        }
        val rightOuterDark = run {
            val x1 = fromNormX(992)
            val x2 = fromNormX(998)
            midYs.count { py -> rgbLuma(pixelReader(x1, py)) <= 32 || rgbLuma(pixelReader(x2, py)) <= 32 } >= 3
        }

        if (canvasRgb == null) {
            return if ((leftOuterDark || rightOuterDark) && innerLightHits >= 3) {
                MediaProbeFrameMarginBucket.SIDE_DARK_PILLAR
            } else {
                MediaProbeFrameMarginBucket.MARGIN_NON_UNIFORM
            }
        }
        val probeXs = intArrayOf(fromNormX(200), fromNormX(400), fromNormX(600), fromNormX(800))
        val topYs = intArrayOf(fromNormY(6), fromNormY(14))
        var topDarkCount = 0
        for (py in topYs) {
            for (px in probeXs) {
                if (rgbLuma(pixelReader(px, py)) <= 32) topDarkCount++
            }
        }
        val topDark = topDarkCount >= 7

        val canvasLuma = rgbLuma(canvasRgb)
        if (canvasLuma <= 32 && innerLightHits >= 3) {
            return if (topDark) {
                MediaProbeFrameMarginBucket.TOP_AND_SIDE_DARK
            } else {
                MediaProbeFrameMarginBucket.SIDE_DARK_PILLAR
            }
        }
        if (canvasLuma < 140) {
            return MediaProbeFrameMarginBucket.NORMAL_CANVAS
        }

        val botYs = intArrayOf(fromNormY(986), fromNormY(994))
        var botDarkCount = 0
        for (py in botYs) {
            for (px in probeXs) {
                if (rgbLuma(pixelReader(px, py)) <= 32) botDarkCount++
            }
        }
        val bottomDark = botDarkCount >= 7
        val sideDark = leftOuterDark || rightOuterDark
        return when {
            topDark && sideDark -> MediaProbeFrameMarginBucket.TOP_AND_SIDE_DARK
            sideDark -> MediaProbeFrameMarginBucket.SIDE_DARK_PILLAR
            topDark -> MediaProbeFrameMarginBucket.TOP_DARK_BAR
            bottomDark -> MediaProbeFrameMarginBucket.BOTTOM_DARK_ONLY
            else -> MediaProbeFrameMarginBucket.NORMAL_CANVAS
        }
    }

    internal fun measureBottomInputBarForChat(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        isCancelled: () -> Boolean = { false },
    ): BottomInputBarMeasurement? = measureBottomInputBarWithProbe(
        blocks = blocks,
        widthPx = widthPx,
        heightPx = heightPx,
        pixelReader = pixelReader,
        isCancelled = isCancelled,
    ).first

    private fun measureBottomInputBarWithProbe(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        isCancelled: () -> Boolean = { false },
    ): Pair<BottomInputBarMeasurement?, HistoryMediaBaselineProbe> {
        val aspectBucket = classifyFrameAspectBucket(widthPx, heightPx)
        fun failProbe(
            reason: MediaProbeRejectReason,
            marginBucket: MediaProbeFrameMarginBucket = MediaProbeFrameMarginBucket.UNKNOWN,
        ): Pair<BottomInputBarMeasurement?, HistoryMediaBaselineProbe> = null to HistoryMediaBaselineProbe(
            stage = MediaProbeStage.INPUT_BAR_MEASURE,
            reason = reason,
            aspectBucket = aspectBucket,
            marginBucket = marginBucket,
        )
        if (blocks.isEmpty() || widthPx < 200 || heightPx < 300) {
            return failProbe(MediaProbeRejectReason.MEAS_INVALID_FRAME)
        }
        if (isCancelled()) return failProbe(MediaProbeRejectReason.MEAS_CANCELLED)
        if (!WeChatChatBackfillVerifier.looksLikeChatScreenForMediaSampling(blocks)) {
            return failProbe(MediaProbeRejectReason.MEAS_NOT_CHAT_SCREEN)
        }

        fun rgbDist(c1: Int, c2: Int): Int {
            val r = abs(((c1 shr 16) and 0xFF) - ((c2 shr 16) and 0xFF))
            val g = abs(((c1 shr 8) and 0xFF) - ((c2 shr 8) and 0xFF))
            val b = abs((c1 and 0xFF) - (c2 and 0xFF))
            return r + g + b
        }

        fun isNeutralRgb(c: Int): Boolean {
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            return maxOf(r, g, b) - minOf(r, g, b) <= 24
        }

        fun rgbLuma(c: Int): Int = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
        fun toNormY(py: Int): Int = ((py.coerceIn(0, heightPx) * 1000) / heightPx).coerceIn(0, 1000)
        fun fromNormX(nx: Int): Int = ((nx.coerceIn(0, 1000) * widthPx) / 1000).coerceIn(0, widthPx - 1)
        fun fromNormY(ny: Int): Int = ((ny.coerceIn(0, 1000) * heightPx) / 1000).coerceIn(0, heightPx - 1)

        val headerBottomNorm = blocks.filter { b ->
            b.boundsNorm.size == 4 && ((b.boundsNorm[1] + b.boundsNorm[3]) / 2) in 25..148
        }.maxOfOrNull { it.boundsNorm[3] } ?: 135
        val bandTopNorm = maxOf(148, headerBottomNorm + 4)

        val ocrInputChromeTopNorm = WeChatChatBackfillVerifier.findOcrInputTopNormFromBlocks(blocks)
        val preBandBottomNorm = minOf(915, (ocrInputChromeTopNorm ?: 915) - 2)
        if (preBandBottomNorm <= bandTopNorm + 80) {
            return failProbe(MediaProbeRejectReason.MEAS_BAND_TOO_SMALL)
        }

        val bandTopPx = fromNormY(bandTopNorm)
        val preBandBottomPx = fromNormY(preBandBottomNorm)

        val marginXs = listOf(
            max(1, (widthPx * 6) / 1000),
            max(2, (widthPx * 12) / 1000),
            widthPx - 1 - max(2, (widthPx * 12) / 1000),
            widthPx - 1 - max(1, (widthPx * 6) / 1000),
        ).distinct()
        val marginSamples = ArrayList<Int>(marginXs.size * 24)
        for (i in 0 until 24) {
            if (isCancelled()) return failProbe(MediaProbeRejectReason.MEAS_CANCELLED)
            val py = bandTopPx + ((preBandBottomPx - bandTopPx) * i) / 23
            for (mx in marginXs) {
                marginSamples.add(pixelReader(mx, py))
            }
        }
        if (marginSamples.isEmpty()) {
            return failProbe(MediaProbeRejectReason.MEAS_CANVAS_UNSTABLE)
        }
        var bestCanvasRgb = marginSamples[0]
        var bestCount = 0
        for (cand in marginSamples) {
            val cnt = marginSamples.count { rgbDist(it, cand) <= 14 }
            if (cnt > bestCount) {
                bestCount = cnt
                bestCanvasRgb = cand
            }
        }
        if (bestCount < (marginSamples.size * 3) / 4 || !isNeutralRgb(bestCanvasRgb)) {
            val mBucket = classifyFrameMarginBucket(widthPx, heightPx, pixelReader, null)
            return failProbe(MediaProbeRejectReason.MEAS_CANVAS_UNSTABLE, mBucket)
        }

        val canvasRgb = bestCanvasRgb
        fun isCanvas(rgb: Int): Boolean = rgbDist(rgb, canvasRgb) <= 18
        val wsStepY = max(2, heightPx / 650)
        val ocrInputChromeTopPx = ocrInputChromeTopNorm?.let { fromNormY(it) }
        val inputProbeCols = IntArray(24) { i -> fromNormX(40 + (920 * i) / 23) }

        fun isSolidBarRow(y: Int): Boolean {
            if (y !in 0 until heightPx) return false
            var nonCanvas = 0
            var neutral = 0
            for (px in inputProbeCols) {
                val c = pixelReader(px, y)
                if (!isCanvas(c)) {
                    nonCanvas++
                    if (isNeutralRgb(c)) neutral++
                }
            }
            return nonCanvas >= 20 && neutral >= 18
        }

        fun isInputBoxBodyRow(y: Int): Boolean {
            if (y !in 0 until heightPx) return false
            var run = 0
            var maxRun = 0
            for (i in 4..18) {
                val c = pixelReader(inputProbeCols[i], y)
                if (!isCanvas(c) && isNeutralRgb(c)) {
                    run++
                    if (run > maxRun) maxRun = run
                } else {
                    run = 0
                }
            }
            return maxRun >= 10
        }

        fun hasFlankInputControls(yStart: Int): Boolean {
            val yEnd = minOf(heightPx - 1, yStart + max(48, heightPx / 42))
            var leftFound = false
            var rightFound = false
            var ry = yStart
            while (ry <= yEnd && !(leftFound && rightFound)) {
                if (!leftFound) {
                    for (i in 0..3) {
                        if (!isCanvas(pixelReader(inputProbeCols[i], ry))) {
                            leftFound = true
                            break
                        }
                    }
                }
                if (!rightFound) {
                    for (i in 19..23) {
                        if (!isCanvas(pixelReader(inputProbeCols[i], ry))) {
                            rightFound = true
                            break
                        }
                    }
                }
                ry += wsStepY
            }
            return leftFound && rightFound
        }

        fun readOuterFrameRgb(y: Int): Int? {
            if (y !in 0 until heightPx) return null
            val l0 = pixelReader(inputProbeCols[0], y)
            val l1 = pixelReader(inputProbeCols[1], y)
            val r0 = pixelReader(inputProbeCols[22], y)
            val r1 = pixelReader(inputProbeCols[23], y)
            val samples = listOf(l0, l1, r0, r1)
            val leftOk = (!isCanvas(l0) && isNeutralRgb(l0)) || (!isCanvas(l1) && isNeutralRgb(l1))
            val rightOk = (!isCanvas(r0) && isNeutralRgb(r0)) || (!isCanvas(r1) && isNeutralRgb(r1))
            if (!leftOk || !rightOk) return null
            val valid = samples.filter { !isCanvas(it) && isNeutralRgb(it) }
            if (valid.size < 3) return null
            val ref = valid[0]
            return if (valid.count { rgbDist(it, ref) <= 36 } >= 3) ref else null
        }

        fun findBottomInputBarTopPx(): Int? {
            val searchStart = max(bandTopPx + 40, fromNormY(780))
            val searchEnd = minOf(heightPx - 1, fromNormY(975))
            val solidSustain = max(12, heightPx / 120)
            val boxSustain = max(28, heightPx / 50)
            val hairlineMaxGap = max(4, heightPx / 500)
            val minUpperToolbarSeg = max(8, heightPx / 250)
            val boxMinY = minOf(
                fromNormY(830),
                ocrInputChromeTopPx?.let { max(searchStart, it - max(45, heightPx / 45)) } ?: fromNormY(830),
            )

            fun isSegmentRow(y: Int): Boolean =
                isSolidBarRow(y) || (y >= boxMinY && isInputBoxBodyRow(y))

            fun isUniformDarkRow(y: Int): Boolean {
                if (y !in 0 until heightPx) return false
                var darkCount = 0
                for (px in inputProbeCols) {
                    val c = pixelReader(px, y)
                    if (!isCanvas(c) && isNeutralRgb(c) && rgbLuma(c) <= 55) darkCount++
                }
                return darkCount >= 20
            }

            fun hasDarkNavTransition(yA: Int, yB: Int): Boolean {
                if (rgbLuma(canvasRgb) < 140) return false
                val aDark = isUniformDarkRow(yA)
                val bDark = isUniformDarkRow(yB)
                if (aDark == bDark) return false
                val lightY = if (aDark) yB else yA
                val lightOuter = readOuterFrameRgb(lightY) ?: return false
                return rgbLuma(lightOuter) >= 140
            }

            data class BarBand(
                val topY: Int,
                val botY: Int,
                val topOuterRgb: Int?,
                val botOuterRgb: Int?,
            )
            val rawBands = ArrayList<BarBand>()
            var sy = searchStart
            while (sy <= searchEnd) {
                if (isCancelled()) return null
                var matched = false
                if (isSolidBarRow(sy)) {
                    var okCount = 1
                    for (k in 1..3) {
                        val cy = minOf(heightPx - 1, sy + (solidSustain * k) / 3)
                        if (isSolidBarRow(cy)) okCount++
                    }
                    if (okCount >= 3) matched = true
                }
                if (!matched && sy >= boxMinY && isInputBoxBodyRow(sy) && hasFlankInputControls(sy)) {
                    var okCount = 1
                    for (k in 1..3) {
                        val cy = minOf(heightPx - 1, sy + (boxSustain * k) / 3)
                        if (isInputBoxBodyRow(cy) || isSolidBarRow(cy)) okCount++
                    }
                    if (okCount >= 3) matched = true
                }
                if (!matched) {
                    sy += wsStepY
                    continue
                }

                var segTop = sy
                while (segTop > searchStart && isSegmentRow(segTop - 1)) {
                    if (hasDarkNavTransition(segTop, segTop - 1)) break
                    segTop--
                }
                var segBot = sy
                val tailAnchorY = minOf(heightPx - 1, sy + solidSustain)
                while (segBot < heightPx - 1) {
                    val nextY = segBot + 1
                    if (!isSegmentRow(nextY) && !(nextY <= tailAnchorY && isSolidBarRow(nextY))) break
                    if (hasDarkNavTransition(segBot, nextY)) break
                    segBot = nextY
                }
                rawBands.add(
                    BarBand(
                        topY = segTop,
                        botY = segBot,
                        topOuterRgb = readOuterFrameRgb(segTop) ?: readOuterFrameRgb(minOf(segBot, segTop + 2)),
                        botOuterRgb = readOuterFrameRgb(segBot) ?: readOuterFrameRgb(max(segTop, segBot - 2)),
                    )
                )
                sy = segBot + wsStepY
            }
            if (rawBands.isEmpty()) return null

            // Merge sub-bands separated only by short inner border hairlines with matching outer toolbar sides
            val mergedBands = ArrayList<BarBand>(rawBands.size)
            for (band in rawBands) {
                val prev = mergedBands.lastOrNull()
                val gap = if (prev != null) band.topY - prev.botY - 1 else Int.MAX_VALUE
                if (prev != null &&
                    gap in 0..hairlineMaxGap &&
                    !hasDarkNavTransition(prev.botY, band.topY) &&
                    prev.botOuterRgb != null &&
                    band.topOuterRgb != null &&
                    rgbDist(prev.botOuterRgb, band.topOuterRgb) <= 40 &&
                    (prev.botY + 1 until band.topY).all { hy ->
                        val ho = readOuterFrameRgb(hy)
                        ho != null && rgbDist(ho, prev.botOuterRgb) <= 40
                    }
                ) {
                    mergedBands[mergedBands.lastIndex] = prev.copy(
                        botY = band.botY,
                        botOuterRgb = band.botOuterRgb ?: prev.botOuterRgb,
                    )
                } else {
                    mergedBands.add(band)
                }
            }

            fun isLikelySystemNavBar(band: BarBand): Boolean {
                val reachesBottom = band.botY >= heightPx - max(4, heightPx / 400)
                if (!reachesBottom) return false
                val topNorm = toNormY(band.topY)
                val heightNorm = toNormY(band.botY) - topNorm
                val bh = (band.botY - band.topY).coerceAtLeast(1)
                val sampleYs = listOf(
                    band.topY + bh / 4,
                    band.topY + bh / 2,
                    band.topY + (bh * 3) / 4,
                )
                var darkOuterThirds = 0
                var editBoxThirds = 0
                for (sampleY in sampleYs) {
                    val leftOut = pixelReader(inputProbeCols[0], sampleY)
                    val rightOut = pixelReader(inputProbeCols[23], sampleY)
                    if (!isCanvas(leftOut) && rgbLuma(leftOut) <= 55 &&
                        !isCanvas(rightOut) && rgbLuma(rightOut) <= 55
                    ) {
                        darkOuterThirds++
                    }
                    val outerLumaMean = (rgbLuma(leftOut) + rgbLuma(rightOut)) / 2
                    val centerLightCols = (6..17).count { idx ->
                        rgbLuma(pixelReader(inputProbeCols[idx], sampleY)) - outerLumaMean >= 45
                    }
                    if (centerLightCols >= 8) {
                        editBoxThirds++
                    }
                }
                val hasDistinctEditBox = editBoxThirds >= 2
                if (rgbLuma(canvasRgb) >= 140 && darkOuterThirds >= 2 && !hasDistinctEditBox && topNorm >= 900) {
                    return true
                }
                if (topNorm >= 935 && heightNorm <= 70 && !hasDistinctEditBox) {
                    return true
                }
                return false
            }

            val nonSystemBands = mergedBands.filterNot(::isLikelySystemNavBar)
            val chosen = nonSystemBands.lastOrNull() ?: return null

            var bodyTop = chosen.topY
            var refOuter = chosen.topOuterRgb
            while (bodyTop > searchStart) {
                if (isSegmentRow(bodyTop - 1)) {
                    if (hasDarkNavTransition(bodyTop, bodyTop - 1)) break
                    if (refOuter == null) refOuter = readOuterFrameRgb(bodyTop - 1)
                    bodyTop--
                    continue
                }
                // Bridge short central border hairline (1..4px) into a sustained upper toolbar segment
                if (refOuter != null) {
                    var gapBottom = bodyTop - 1
                    var bridgedTop = -1
                    var gapCount = 0
                    while (gapBottom >= searchStart && gapCount < hairlineMaxGap) {
                        if (isSegmentRow(gapBottom)) break
                        val ho = readOuterFrameRgb(gapBottom)
                        if (ho == null || rgbDist(ho, refOuter) > 40) {
                            gapBottom = -1
                            break
                        }
                        gapCount++
                        gapBottom--
                    }
                    if (gapBottom >= searchStart && gapCount in 1..hairlineMaxGap && isSegmentRow(gapBottom)) {
                        var upperTop = gapBottom
                        while (upperTop > searchStart && isSegmentRow(upperTop - 1)) {
                            if (hasDarkNavTransition(upperTop, upperTop - 1)) break
                            upperTop--
                        }
                        val upperOuter = readOuterFrameRgb(upperTop) ?: readOuterFrameRgb(gapBottom)
                        if (gapBottom - upperTop + 1 >= minUpperToolbarSeg &&
                            upperOuter != null &&
                            rgbDist(upperOuter, refOuter) <= 40
                        ) {
                            bridgedTop = upperTop
                        }
                    }
                    if (bridgedTop >= 0) {
                        bodyTop = bridgedTop
                        continue
                    }
                }
                break
            }

            // Check for an optional full-width thin horizontal divider just above the input box
            val dividerSearchLimit = max(searchStart, bodyTop - max(44, heightPx / 45))
            var dy = bodyTop - 1
            while (dy >= dividerSearchLimit) {
                if (isSolidBarRow(dy)) {
                    var divTop = dy
                    while (divTop > dividerSearchLimit && isSolidBarRow(divTop - 1)) divTop--
                    val divThick = dy - divTop + 1
                    val aboveClean = divTop > 0 && (0 until 24).count { idx -> isCanvas(pixelReader(inputProbeCols[idx], divTop - 1)) } >= 20
                    if (divThick <= max(6, heightPx / 320) && aboveClean) {
                        return divTop
                    }
                    break
                }
                dy--
            }
            return bodyTop
        }

        val detectedPixelInputBarTopPx = findBottomInputBarTopPx()
        val hasInputBarStructure = detectedPixelInputBarTopPx != null || ocrInputChromeTopPx != null
        val credibleInputTopPx = detectedPixelInputBarTopPx ?: ocrInputChromeTopPx
        val credibleInputTopNorm = credibleInputTopPx
            ?.takeIf { hasInputBarStructure && it > 0 }
            ?.let { ((it * 1000) / heightPx).coerceIn(780, 975) }
        val inputBarCategory = when {
            detectedPixelInputBarTopPx != null && ocrInputChromeTopNorm != null -> MediaProbeInputBarCategory.PIXEL_AND_OCR
            detectedPixelInputBarTopPx != null -> MediaProbeInputBarCategory.PIXEL_ONLY
            ocrInputChromeTopNorm != null -> MediaProbeInputBarCategory.OCR_ONLY_NO_PIXEL
            else -> MediaProbeInputBarCategory.NONE_FALLBACK
        }
        val effectiveTopNormForBucket = detectedPixelInputBarTopPx?.let { toNormY(it) } ?: ocrInputChromeTopNorm
        val inputTopBucket = classifyInputTopBucket(effectiveTopNormForBucket)
        val marginBucket = classifyFrameMarginBucket(widthPx, heightPx, pixelReader, canvasRgb)

        val meas = BottomInputBarMeasurement(
            canvasRgb = canvasRgb,
            bandTopPx = bandTopPx,
            ocrInputChromeTopNorm = ocrInputChromeTopNorm,
            ocrInputChromeTopPx = ocrInputChromeTopPx,
            detectedPixelInputBarTopPx = detectedPixelInputBarTopPx,
            hasInputBarStructure = hasInputBarStructure,
            credibleInputTopPx = credibleInputTopPx,
            credibleInputTopNorm = credibleInputTopNorm,
            inputBarCategory = inputBarCategory,
            inputTopBucket = inputTopBucket,
            aspectBucket = aspectBucket,
            marginBucket = marginBucket,
        )
        return meas to HistoryMediaBaselineProbe(
            inputBarCategory = inputBarCategory,
            inputTopBucket = inputTopBucket,
            aspectBucket = aspectBucket,
            marginBucket = marginBucket,
        )
    }

    internal fun assignBubbleContainersFromSampler(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
    ): List<OcrLineBlock> = assignBubbleContainersFromSamplerWithMeasurement(
        blocks = blocks,
        widthPx = widthPx,
        heightPx = heightPx,
        pixelReader = pixelReader,
        precomputedInputBar = null,
    )

    internal fun assignBubbleContainersFromSamplerWithMeasurement(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        precomputedInputBar: BottomInputBarMeasurement? = null,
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
            if (ml <= 235 && mr >= ml + 45 && x2 in 146..855) return 1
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
        fun isCardFillPx(px: Int, bubbleRgb: Int, canvasRgb: Int): Boolean {
            val dCv = rgbDist(px, canvasRgb)
            val dFill = rgbDist(px, bubbleRgb)
            return dCv >= 16 && dFill <= 26 && dFill + 4 < dCv
        }
        fun hasContinuousCardSpanGap(
            prev: IntArray,
            curr: IntArray,
            spanLeft: Int,
            spanRight: Int,
            bubbleRgb: Int,
            canvasRgb: Int,
        ): Boolean {
            if (spanRight - spanLeft < 160) return false
            val innerL = (spanLeft + 14).coerceIn(0, 999)
            val innerR = (spanRight - 14).coerceIn(0, 999)
            if (innerR <= innerL + 20) return false
            fun rowFitsCardSpan(box: IntArray): Boolean {
                val cy = ((box[1] + box[3]) / 2).coerceIn(0, 999)
                val ys = listOf(box[1].coerceIn(0, 999), cy, box[3].coerceIn(0, 999))
                val leftOk = ys.count { rgbDist(readNorm(innerL, it), canvasRgb) >= 16 } >= 2
                val rightOk = ys.count { rgbDist(readNorm(innerR, it), canvasRgb) >= 16 } >= 2
                return leftOk && rightOk
            }
            if (!rowFitsCardSpan(prev) || !rowFitsCardSpan(curr)) return false

            val rimL = (spanLeft + 10).coerceIn(0, 999)
            val rimR = (spanRight - 10).coerceIn(0, 999)
            val xs = (0 until 5).map { k -> (innerL + ((innerR - innerL) * k) / 4).coerceIn(0, 999) }

            if (curr[1] <= prev[3] + 1) {
                if (curr[1] < prev[1] - 4) return false
                val overlapTop = maxOf(prev[1], curr[1])
                val overlapBot = minOf(prev[3], curr[3])
                val midY = (if (overlapBot >= overlapTop) (overlapTop + overlapBot) / 2 else (prev[3] + curr[1]) / 2)
                    .coerceIn(0, 999)
                val sepLeft = minOf(prev[2], curr[2]) + 6
                val sepRight = maxOf(prev[0], curr[0]) - 6
                if (sepRight >= sepLeft + 8) {
                    val hXs = (0 until 5).map { k -> (sepLeft + ((sepRight - sepLeft) * k) / 4).coerceIn(0, 999) }.distinct()
                    if (hXs.any { rgbDist(readNorm(it, midY), canvasRgb) < 16 }) return false
                    return hXs.count { isCardFillPx(readNorm(it, midY), bubbleRgb, canvasRgb) } >= (hXs.size + 1) / 2
                }
                val canvasHits = xs.count { rgbDist(readNorm(it, midY), canvasRgb) < 16 }
                if (canvasHits >= 2) return false
                val fillHits = xs.count { isCardFillPx(readNorm(it, midY), bubbleRgb, canvasRgb) } +
                    (if (isCardFillPx(readNorm(rimL, midY), bubbleRgb, canvasRgb)) 1 else 0) +
                    (if (isCardFillPx(readNorm(rimR, midY), bubbleRgb, canvasRgb)) 1 else 0)
                return fillHits >= 2
            }

            val startY = (prev[3] + 1).coerceIn(0, 999)
            val endY = (curr[1] - 1).coerceIn(startY, 999)
            var dividerRows = 0
            val allowSingleDivider = endY - startY >= 6
            var y = startY
            while (y <= endY) {
                val rimLCv = rgbDist(readNorm(rimL, y), canvasRgb) < 16
                val rimRCv = rgbDist(readNorm(rimR, y), canvasRgb) < 16
                if (rimLCv && rimRCv) return false
                val canvasHits = xs.count { rgbDist(readNorm(it, y), canvasRgb) < 16 }
                if (canvasHits >= 2) return false
                val rimLFill = isCardFillPx(readNorm(rimL, y), bubbleRgb, canvasRgb)
                val rimRFill = isCardFillPx(readNorm(rimR, y), bubbleRgb, canvasRgb)
                val fillHits = xs.count { isCardFillPx(readNorm(it, y), bubbleRgb, canvasRgb) } +
                    (if (rimLFill) 1 else 0) + (if (rimRFill) 1 else 0)
                if (fillHits < 3) {
                    if (allowSingleDivider && dividerRows == 0 && canvasHits == 0 && (rimLFill || rimRFill)) {
                        dividerRows++
                    } else {
                        return false
                    }
                }
                if (y == endY) break
                y = (y + 2).coerceAtMost(endY)
            }
            return true
        }

        val indexed = blocks.mapIndexed { idx, blk -> idx to blk }
            .filter { (_, blk) -> (blk.text.trim().isNotEmpty() || blk.recheckedMeMenuLandmark.isNotEmpty()) && blk.boundsNorm.size == 4 }
            .sortedWith(compareBy<Pair<Int, OcrLineBlock>> { it.second.boundsNorm[1] }.thenBy { it.second.boundsNorm[0] })

        data class LineColorMeta(
            val origIdx: Int,
            val side: Int,
            val canvasRgb: Int?,
            val bubbleRgb: Int?,
            val cardLeftNorm: Int? = null,
            val cardRightNorm: Int? = null,
        )

        // An icon, arrow or badge can occupy the entire three-pixel column
        // used by sampleCanvasRgb, opposite *any* OCR line on the Me page.
        // Check both margins and the clear interior against the candidate fill
        // without sampling inside any overlapping OCR text block or right-margin icons.
        // Keep the tolerance strictly below the minimum bubble contrast (24).
        fun hasFullWidthFill(b: IntArray, side: Int, cy: Int, fill: Int): Boolean {
            fun matches(x: Int, y: Int = cy) = rgbDist(readNorm(x, y), fill) <= 12
            if (listOf(16, 32, 48).count { matches(it) } < 2) return false
            val overlappingSpans = indexed.mapNotNull { (_, other) ->
                val ob = other.boundsNorm
                if (ob.size == 4 && cy in (ob[1] - 2)..(ob[3] + 2)) {
                    (ob[0] - 8)..(ob[2] + 8)
                } else {
                    null
                }
            }
            val clearPool = (125..880 step 15).filter { x ->
                overlappingSpans.none { span -> x in span }
            }
            val interiorXs = if (clearPool.size >= 5) {
                (0 until 5).map { i -> clearPool[(i * (clearPool.size - 1)) / 4] }
            } else {
                clearPool
            }
            if (interiorXs.size < 3 || interiorXs.count { matches(it) } < minOf(3, interiorXs.size)) {
                return false
            }
            val farRightMatches = listOf(952, 968, 984).count { matches(it) }
            if (farRightMatches >= 2) return true
            if (b[2] >= 940) return false
            val corrPool = ((b[2] + 12).coerceAtMost(935)..935 step 15).filter { x ->
                overlappingSpans.none { span -> x in span }
            }
            val corrXs = if (corrPool.size >= 5) {
                (0 until 5).map { i -> corrPool[(i * (corrPool.size - 1)) / 4] }
            } else {
                corrPool
            }
            val corrMatches = corrXs.count { matches(it) }
            val outerEdgeMatch = matches(990) || matches(995)
            val rightIconVerticalMatch = matches(965, (b[1] - 10).coerceAtLeast(0)) &&
                matches(965, (b[3] + 10).coerceAtMost(999))
            return corrXs.size >= 3 && corrMatches >= minOf(3, corrXs.size) && (outerEdgeMatch || rightIconVerticalMatch)
        }

        val measuredInputBarTopNorm = WeChatChatBackfillVerifier.resolveMeasuredInputBarTopNorm(blocks)
            ?: precomputedInputBar?.credibleInputTopNorm
            ?: if (widthPx >= 200 && heightPx >= 300) {
                measureBottomInputBarForChat(
                    blocks = blocks,
                    widthPx = widthPx,
                    heightPx = heightPx,
                    pixelReader = pixelReader,
                )?.credibleInputTopNorm
            } else {
                null
            }
        val measuredMaxBubbleY = if (measuredInputBarTopNorm != null) {
            WeChatChatBackfillVerifier.computeCredibleMaxMessageBottomNorm(
                measuredInputBarTopNorm = measuredInputBarTopNorm,
                ocrInputTopY = precomputedInputBar?.ocrInputChromeTopNorm
                    ?: WeChatChatBackfillVerifier.findOcrInputTopNormFromBlocks(blocks, measuredInputBarTopNorm),
            )
        } else {
            null
        }

        val menuRows = WeChatChatBackfillVerifier.meMenuRows(blocks)
        val allowChatCardExtentSide = menuRows.isEmpty() &&
            WeChatChatBackfillVerifier.looksLikeChatScreenForMediaSampling(blocks)

        fun isWeChatOutgoingGreenFill(c: Int): Boolean {
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            // Light-mode WeChat outgoing green (#95EC69) or dark-mode outgoing green (#2B7A4B / #3EB575)
            if (g >= 185 && g - r >= 40 && r - b >= 15 && g - b >= 55) return true
            if (g in 70..195 && r <= 95 && g - r >= 25 && g - b >= 30) return true
            return false
        }

        fun greenFillExtendsToRightBubbleZone(b: IntArray, cy: Int): Boolean {
            if (b[2] >= 700) return true
            val probeYs = intArrayOf(
                cy.coerceIn(145, 950),
                (b[1] - 4).coerceIn(145, 950),
                (b[3] + 4).coerceIn(145, 950),
            )
            var furthestGreenX = b[2].coerceIn(0, 999)
            var misses = 0
            var nx = (b[2] + 8).coerceIn(0, 900)
            while (nx <= 885) {
                if (probeYs.any { py -> isWeChatOutgoingGreenFill(readNorm(nx, py)) }) {
                    furthestGreenX = nx
                    misses = 0
                } else {
                    misses++
                    if (misses > 6) break
                }
                nx += 8
            }
            return furthestGreenX >= 700
        }

        fun isChatBubbleFillColor(c: Int): Boolean {
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val maxC = maxOf(r, maxOf(g, b))
            val minC = minOf(r, minOf(g, b))
            // Light-mode white bubble (#FFFFFF) or dark-mode neutral bubble (#2A2A2A-ish)
            if (r >= 246 && g >= 246 && b >= 246 && maxC - minC <= 9) return true
            if (r in 36..58 && abs(r - g) <= 6 && abs(g - b) <= 6) return true
            return isWeChatOutgoingGreenFill(c)
        }

        fun resolveChatCardExtentMeta(origIdx: Int, blk: OcrLineBlock, b: IntArray, cy: Int): LineColorMeta? {
            if (!allowChatCardExtentSide) return null
            val txt = blk.text.trim()
            if (txt.isEmpty() || WeChatChatBackfillVerifier.isTimeBarTextForSampling(txt)) return null
            if (WeChatChatBackfillVerifier.isRiskSignalTextForMediaBypass(txt)) return null
            if (blk.secondaryText.isNotEmpty() && WeChatChatBackfillVerifier.isRiskSignalTextForMediaBypass(blk.secondaryText)) {
                return null
            }
            val outerSamples = listOf(
                readNorm(8, (cy - 6).coerceIn(0, 999)),
                readNorm(8, cy.coerceIn(0, 999)),
                readNorm(8, (cy + 6).coerceIn(0, 999)),
                readNorm(16, (cy - 6).coerceIn(0, 999)),
                readNorm(16, cy.coerceIn(0, 999)),
                readNorm(16, (cy + 6).coerceIn(0, 999)),
            )
            val cv = outerSamples.firstOrNull { ref -> outerSamples.count { rgbDist(it, ref) <= 20 } >= 4 }
                ?: sampleCanvasRgb(2, cy)
                ?: return null
            val cx = ((b[0] + b[2]) / 2).coerceIn(0, 999)
            val tightProbes = listOf(
                readNorm((b[0] - 10).coerceIn(0, 999), cy.coerceIn(0, 999)),
                readNorm((b[2] + 10).coerceIn(0, 999), cy.coerceIn(0, 999)),
                readNorm(cx, (b[1] - 6).coerceIn(0, 999)),
                readNorm(cx, (b[3] + 6).coerceIn(0, 999)),
            ).filter { rgbDist(it, cv) >= 18 }
            val tightConsensus = tightProbes.firstOrNull { ref -> tightProbes.count { rgbDist(it, ref) <= 20 } >= 2 }
            // Only probe slightly wider for outgoing green bubble background on tiny wrapped tail fragments (e.g. "(A)。" 11x5)
            // where tight probes can hit adjacent glyph ink; never override a valid gray notice pill consensus with white!
            val isTinyFragment = (b[2] - b[0]) < 45 && (b[3] - b[1]) < 18
            val greenTailFill = if (isTinyFragment && (tightConsensus == null || !isChatBubbleFillColor(tightConsensus))) {
                listOf(
                    readNorm((b[0] - 10).coerceIn(0, 999), cy.coerceIn(0, 999)),
                    readNorm((b[2] + 18).coerceIn(0, 999), cy.coerceIn(0, 999)),
                    readNorm(cx, (b[1] - 8).coerceIn(0, 999)),
                    readNorm(cx, (b[3] + 8).coerceIn(0, 999)),
                ).firstOrNull { isWeChatOutgoingGreenFill(it) }
            } else {
                null
            }
            val fill = greenTailFill ?: tightConsensus ?: return null
            val railTop = (b[1] - 6).coerceIn(145, 950)
            val railMid = cy.coerceIn(145, 950)
            val railBot = (b[3] + 6).coerceIn(145, 950)
            val rails = intArrayOf(railMid, railTop, railBot)
            fun isCardPx(nx: Int, ny: Int): Boolean {
                val p = readNorm(nx, ny)
                val dCv = rgbDist(p, cv)
                val dFill = rgbDist(p, fill)
                return dCv >= 16 && dFill <= 24 && dFill < dCv
            }
            fun isCanvasPx(nx: Int, ny: Int): Boolean = rgbDist(readNorm(nx, ny), cv) <= 16

            var rx = b[2].coerceIn(0, 999)
            var gapR = 0
            var nxR = (b[2] + 6).coerceAtMost(920)
            while (nxR <= 915) {
                if (rails.any { isCardPx(nxR, it) }) {
                    rx = nxR
                    gapR = 0
                } else if (rails.all { isCanvasPx(nxR, it) }) {
                    break
                } else {
                    gapR++
                    if (gapR > 14) break
                }
                nxR += 6
            }

            var lx = b[0].coerceIn(0, 999)
            var gapL = 0
            var nxL = (b[0] - 6).coerceAtLeast(20)
            while (nxL >= 20) {
                if (rails.any { isCardPx(nxL, it) }) {
                    lx = nxL
                    gapL = 0
                } else if (rails.all { isCanvasPx(nxL, it) }) {
                    break
                } else {
                    gapL++
                    if (gapL > 14) break
                }
                nxL -= 6
            }

            var cardTopNorm = b[1].coerceIn(145, 950)
            var nyUp = (b[1] - 8).coerceAtLeast(145)
            var gapUp = 0
            while (nyUp >= 145) {
                if (isCardPx(cx, nyUp) || isCardPx(((lx + cx) / 2).coerceIn(0, 999), nyUp)) {
                    cardTopNorm = nyUp
                    gapUp = 0
                } else if (isCanvasPx(cx, nyUp)) {
                    break
                } else {
                    gapUp++
                    if (gapUp > 8) break
                }
                nyUp -= 8
            }

            val ml = lx.coerceIn(0, 1000)
            val mr = 1000 - rx.coerceIn(0, 1000)
            val avatarProbeMaxNorm = (measuredInputBarTopNorm?.minus(3) ?: 868).coerceIn(145, 950)
            var cardBottomNorm = b[3].coerceIn(145, avatarProbeMaxNorm)
            var nyDown = (b[3] + 8).coerceAtMost(avatarProbeMaxNorm)
            var gapDown = 0
            while (nyDown <= avatarProbeMaxNorm) {
                if (isCardPx(cx, nyDown) || isCardPx(((lx + cx) / 2).coerceIn(0, 999), nyDown)) {
                    cardBottomNorm = nyDown
                    gapDown = 0
                } else if (isCanvasPx(cx, nyDown)) {
                    break
                } else {
                    gapDown++
                    if (gapDown > 8) break
                }
                nyDown += 8
            }
            val avatarProbeYs = intArrayOf(
                railMid.coerceIn(145, avatarProbeMaxNorm),
                (b[1] - 32).coerceIn(145, avatarProbeMaxNorm),
                (b[3] + 32).coerceIn(145, avatarProbeMaxNorm),
                (cardTopNorm + 14).coerceIn(145, avatarProbeMaxNorm),
                (cardTopNorm + 32).coerceIn(145, avatarProbeMaxNorm),
                (cardTopNorm + 50).coerceIn(145, avatarProbeMaxNorm),
            )
            fun hasSquareAvatarInSlot(
                slotLeftNorm: Int,
                slotRightNorm: Int,
                isLeftSlot: Boolean,
                requireStrictTopAlign: Boolean,
            ): Boolean {
                val px0 = ((slotLeftNorm * widthPx) / 1000).coerceIn(2, widthPx - 3)
                val px1 = ((slotRightNorm * widthPx) / 1000).coerceIn(2, widthPx - 3)
                if (px1 <= px0 + 12) return false
                val cardTopPx = ((cardTopNorm * heightPx) / 1000).coerceIn(0, heightPx - 1)
                val cardBottomPx = ((cardBottomNorm * heightPx) / 1000).coerceIn(cardTopPx, heightPx - 1)
                val maxAvPx = max(24, (widthPx * 138) / 1000)
                val minAvPx = max(14, (widthPx * 65) / 1000)
                val effectiveInputTopNorm = measuredInputBarTopNorm ?: 870
                val barLimitPx = (((effectiveInputTopNorm - 2) * heightPx) / 1000).coerceIn(2, heightPx - 2)
                val inputGuardPx = ((effectiveInputTopNorm * heightPx) / 1000 - 3).coerceIn(2, heightPx - 2)
                val py0 = (cardTopPx - max(14, maxAvPx / 3)).coerceAtLeast((140 * heightPx) / 1000)
                val searchBottomTarget = if (requireStrictTopAlign) {
                    cardTopPx + maxAvPx + max(14, maxAvPx / 3)
                } else {
                    maxOf(cardTopPx + maxAvPx + max(14, maxAvPx / 3), cardBottomPx + max(14, maxAvPx / 4))
                }
                val py1 = searchBottomTarget.coerceAtMost(barLimitPx)
                if (py1 <= py0 + 12) return false
                val stepPx = max(2, widthPx / 260)
                var cL = Int.MAX_VALUE
                var cR = Int.MIN_VALUE
                var cT = Int.MAX_VALUE
                var cB = Int.MIN_VALUE
                var py = py0
                while (py <= py1) {
                    var px = px0
                    while (px <= px1) {
                        if (rgbDist(pixelReader(px, py), cv) >= 20) {
                            if (px < cL) cL = px
                            if (px > cR) cR = px
                            if (py < cT) cT = py
                            if (py > cB) cB = py
                        }
                        px += stepPx
                    }
                    py += stepPx
                }
                if (cL > cR || cT > cB) return false
                val cw = cR - cL + 1
                val ch = cB - cT + 1
                if (cw !in minAvPx..(maxAvPx + stepPx * 2) || ch !in minAvPx..(maxAvPx + stepPx * 2)) return false
                if (abs(cw - ch) > max(8, (maxOf(cw, ch) * 24) / 100)) return false
                val maxAllowedTopPx = if (requireStrictTopAlign) {
                    cardTopPx + max(16, ch / 2)
                } else {
                    maxOf(cardTopPx + max(16, ch / 2), cardBottomPx - ch / 2)
                }
                if (cT < cardTopPx - max(16, ch / 2) || cT > maxAllowedTopPx) return false
                val termY = (cB + max(2, stepPx)).coerceAtMost(inputGuardPx)
                if (termY <= cB) return false
                val belowHits = (0 until 4).count { gx ->
                    val sx = cL + ((cw * (15 + gx * 23)) / 100).coerceIn(0, cw - 1)
                    rgbDist(pixelReader(sx, termY), cv) >= 20
                }
                if (belowHits > 1) return false
                val minGapPx = max(6, widthPx / 120)
                val gapPx = if (isLeftSlot) {
                    val bubLeftPx = ((lx * widthPx) / 1000).coerceIn(2, widthPx - 3)
                    if (bubLeftPx - cR < minGapPx) return false
                    (cR + bubLeftPx) / 2
                } else {
                    val bubRightPx = ((rx * widthPx) / 1000).coerceIn(2, widthPx - 3)
                    if (cL - bubRightPx < minGapPx) return false
                    (bubRightPx + cL) / 2
                }
                val gapNonCanvas = (0..4).count { k ->
                    val gy = cT + ((cB - cT) * k) / 4
                    rgbDist(pixelReader(gapPx, gy), cv) > 20
                }
                if (gapNonCanvas > 1) return false
                var fillHits = 0
                for (gy in 0 until 4) {
                    val sy = cT + ((ch * (15 + gy * 23)) / 100).coerceIn(0, ch - 1)
                    for (gx in 0 until 4) {
                        val sx = cL + ((cw * (15 + gx * 23)) / 100).coerceIn(0, cw - 1)
                        if (rgbDist(pixelReader(sx, sy), cv) >= 20) fillHits++
                    }
                }
                return fillHits >= 6
            }

            val isOutgoingGreenCard = menuRows.isEmpty() &&
                isWeChatOutgoingGreenFill(fill) &&
                WeChatChatBackfillVerifier.looksLikeChatScreenForMediaSampling(blocks)
            val leftAvatarOnlyOnGreen = isOutgoingGreenCard &&
                lx >= 132 && rx <= 865 && mr >= 135 &&
                hasSquareAvatarInSlot(18, (lx - 10).coerceAtLeast(24), isLeftSlot = true, requireStrictTopAlign = false) &&
                !hasSquareAvatarInSlot((rx + 10).coerceAtMost(975), 988, isLeftSlot = false, requireStrictTopAlign = false)
            val rightAnchoredOutgoingGreen = isOutgoingGreenCard && rx >= 700 && mr <= 235 && !leftAvatarOnlyOnGreen
            val rawCSide = when {
                rightAnchoredOutgoingGreen && lx >= 130 && rx <= 910 -> 2
                mr <= 235 && ml >= mr + 45 && lx >= 145 -> 2
                ml <= 235 && mr >= ml + 45 && rx in 146..855 -> 1
                rx - lx >= 600 && ml in 115..235 && mr in 115..235 -> {
                    val strictLeftTopAlign = !(mr >= 170 && mr >= ml + 24)
                    val strictRightTopAlign = !(ml >= 170 && ml >= mr + 24)
                    val leftSqAv = lx >= 132 && rx <= 865 && mr >= 135 &&
                        hasSquareAvatarInSlot(18, (lx - 10).coerceAtLeast(24), isLeftSlot = true, requireStrictTopAlign = strictLeftTopAlign)
                    val rightClear = (880..968 step 22).count { ax ->
                        rgbDist(readNorm(ax, railMid), cv) <= 20
                    } >= 4 && avatarProbeYs.all { ay ->
                        (888..968 step 20).count { ax -> rgbDist(readNorm(ax, ay), cv) >= 24 } <= 1
                    }
                    val rightSqAv = rx <= 885 && lx >= 135 && ml >= 135 &&
                        hasSquareAvatarInSlot((rx + 10).coerceAtMost(975), 988, isLeftSlot = false, requireStrictTopAlign = strictRightTopAlign)
                    val leftClear = (32..120 step 22).count { ax ->
                        rgbDist(readNorm(ax, railMid), cv) <= 20
                    } >= 4 && avatarProbeYs.all { ay ->
                        (32..112 step 20).count { ax -> rgbDist(readNorm(ax, ay), cv) >= 24 } <= 1
                    }
                    when {
                        leftSqAv && rightClear && !rightSqAv -> 1
                        rightSqAv && leftClear && !leftSqAv -> 2
                        else -> 0
                    }
                }
                else -> 0
            }
            // Only override to RIGHT_SELF when green container actually reaches the right bubble rail without a left-only avatar
            val cSide = if (rightAnchoredOutgoingGreen && rawCSide == 1) 2 else rawCSide
            if (cSide == 2) {
                if (rx > 910) return null
                val leftMarginChecks = listOf(16, 48, 88, (lx - 18).coerceAtLeast(16))
                if (leftMarginChecks.count { rgbDist(readNorm(it, railMid), cv) <= 20 } < 3) return null
                return LineColorMeta(origIdx, 2, cv, fill, cardLeftNorm = lx, cardRightNorm = rx)
            }
            if (cSide == 1) {
                if (lx < 110) return null
                val rightMarginChecks = listOf(984, 952, 912, (rx + 18).coerceAtMost(984))
                if (rightMarginChecks.count { rgbDist(readNorm(it, railMid), cv) <= 20 } < 3) return null
                return LineColorMeta(origIdx, 1, cv, fill, cardLeftNorm = lx, cardRightNorm = rx)
            }
            return null
        }

        fun looksLikeWideTextBubbleBounds(b: IntArray): Boolean {
            if (b.size != 4) return false
            val x1 = b[0]
            val x2 = b[2]
            // Wide bubble text on modern WeChat spans roughly x=185..815 (norm); require
            // start near left text column and exclude pure far-right labels or tiny icons.
            return x1 in 165..235 && x2 <= 860 && (x2 - x1) >= 80
        }

        /**
         * On wide-bubble WeChat layouts (both left and right bubbles span ~155..845 norm),
         * classifySide() mistakes a full line for CENTER_SYSTEM and a short trailing line for
         * LEFT_INBOUND. Resolve true bubble ownership by locating the bubble fill rectangle
         * and checking which adjacent avatar rail (left vs right) holds a solid avatar aligned
         * with the bubble top. Returns null when ambiguous so callers stay conservative.
         */
        fun resolveWideBubbleAvatarSideMeta(
            origIdx: Int,
            blk: OcrLineBlock,
            b: IntArray,
            cy: Int,
            knownFill: Int? = null,
        ): LineColorMeta? {
            if (!looksLikeWideTextBubbleBounds(b)) return null
            if (menuRows.isNotEmpty()) return null
            if (!WeChatChatBackfillVerifier.looksLikeChatScreenForMediaSampling(blocks)) return null
            val txt = blk.text.trim()
            if (txt.isEmpty() || WeChatChatBackfillVerifier.isTimeBarTextForSampling(txt)) return null
            if (WeChatChatBackfillVerifier.isRiskSignalTextForMediaBypass(txt)) return null
            if (WeChatChatBackfillVerifier.isNonMessageChromeForSampling(blk, measuredMaxBubbleY ?: 916, measuredInputBarTopNorm)) {
                return null
            }
            val cands = listOf(
                readNorm((b[0] - 10).coerceIn(0, 999), cy),
                readNorm((b[2] + 10).coerceIn(0, 999), cy),
                readNorm((b[0] + 8).coerceIn(0, 999), (b[1] - 6).coerceIn(0, 999)),
                readNorm((b[0] + 8).coerceIn(0, 999), (b[3] + 6).coerceIn(0, 999)),
                readNorm((b[2] - 8).coerceIn(0, 999), (b[1] - 6).coerceIn(0, 999)),
                readNorm((b[2] - 8).coerceIn(0, 999), (b[3] + 6).coerceIn(0, 999)),
            )
            val fill = knownFill?.takeIf { isChatBubbleFillColor(it) } ?: cands.firstOrNull { cand ->
                isChatBubbleFillColor(cand) && cands.count { o -> rgbDist(cand, o) <= 20 } >= 2
            } ?: return null

            val cvL = readNorm(12, cy)
            val cvR = readNorm(988, cy)
            if (rgbDist(cvL, cvR) > 20) return null
            val cv = cvL
            if (rgbDist(fill, cv) < 24) return null

            val ys = (b[1] - 2..b[3] + 2 step 2).toList()
            if (ys.isEmpty()) return null
            fun colFillFrac(nx: Int): Float {
                if (nx < 0 || nx > 999) return 0f
                return ys.count { yy -> rgbDist(readNorm(nx, yy), fill) <= 24 }.toFloat() / ys.size
            }
            var lx = b[0] - 2
            while (lx > 118 && colFillFrac(lx) >= 0.5f) lx -= 2
            var rx = b[2] + 2
            while (rx < 882 && colFillFrac(rx) >= 0.5f) rx += 2
            if (lx <= 118 || rx >= 882) return null

            val padL = b[0] - lx
            if (padL !in 16..44) return null

            fun rowFillPresent(ny: Int): Boolean {
                val xs = listOf((lx + 5).coerceIn(0, 999), (lx + 18).coerceAtMost(b[2] - 6).coerceIn(0, 999))
                return xs.any { sx -> rgbDist(readNorm(sx, ny), fill) <= 24 }
            }
            var ty = b[1] - 2
            var non = 0
            while (ty > 100) {
                if (rowFillPresent(ty)) non = 0 else {
                    non++
                    if (non >= 3) break
                }
                ty -= 2
            }
            val top = (ty + 4).coerceAtLeast(101)
            var by = b[3] + 2
            non = 0
            while (by < 918) {
                if (rowFillPresent(by)) non = 0 else {
                    non++
                    if (non >= 3) break
                }
                by += 2
            }
            val bot = (by - 4).coerceAtMost(918)
            if (bot - top < 16) return null

            val ay0 = maxOf(105, top)
            val ay1 = minOf(bot, top + 56)
            if (ay1 <= ay0 + 4) return null
            val lxs = (26..minOf(132, lx - 10) step 3).toList()
            val rxs = (maxOf(868, rx + 10)..976 step 3).toList()
            val ays = (ay0 until ay1 step 3).toList()
            if (lxs.isEmpty() || rxs.isEmpty() || ays.isEmpty()) return null
            fun nonCanvasRatio(xs: List<Int>): Float {
                var hits = 0
                for (ax in xs) {
                    for (ay in ays) {
                        if (rgbDist(readNorm(ax, ay), cv) > 24) hits++
                    }
                }
                return hits.toFloat() / (xs.size * ays.size)
            }
            val lf = nonCanvasRatio(lxs)
            val rf = nonCanvasRatio(rxs)
            val provenSide = when {
                lf >= 0.30f && rf <= 0.05f -> 1
                rf >= 0.30f && lf <= 0.05f -> 2
                else -> return null
            }
            return LineColorMeta(
                origIdx = origIdx,
                side = provenSide,
                canvasRgb = cv,
                bubbleRgb = fill,
                cardLeftNorm = lx,
                cardRightNorm = rx,
            )
        }

        val metas = indexed.map { (origIdx, blk) ->
            if (WeChatChatBackfillVerifier.hasBubbleContainerEvidence(blk)) {
                return@map LineColorMeta(origIdx, 0, null, null)
            }
            val b = blk.boundsNorm
            val cy = (b[1] + b[3]) / 2
            val inBand = if (measuredMaxBubbleY != null) {
                b[1] >= 145 && b[3] <= measuredMaxBubbleY &&
                    !WeChatChatBackfillVerifier.isNonMessageChromeForSampling(blk, measuredMaxBubbleY, measuredInputBarTopNorm)
            } else {
                cy in 145..865
            }
            val side = if (inBand) classifyMessageSide(b) else 0
            if (side == 0) {
                if (inBand) {
                    resolveWideBubbleAvatarSideMeta(origIdx, blk, b, cy)
                        ?: resolveChatCardExtentMeta(origIdx, blk, b, cy)
                        ?: LineColorMeta(origIdx, 0, null, null)
                } else {
                    LineColorMeta(origIdx, 0, null, null)
                }
            } else {
                val canvas = sampleCanvasRgb(side, cy)
                val bubble = if (canvas != null) sampleBubbleRgb(b, canvas) else null
                val avatarProvenSide = if (bubble != null && menuRows.isEmpty() &&
                    WeChatChatBackfillVerifier.looksLikeChatScreenForMediaSampling(blocks)
                ) {
                    val greenConfirmed = isWeChatOutgoingGreenFill(bubble) && (
                        isWeChatOutgoingGreenFill(readNorm((b[2] + 22).coerceAtMost(840), cy.coerceIn(0, 999))) ||
                            isWeChatOutgoingGreenFill(readNorm(((b[0] + b[2]) / 2).coerceIn(0, 999), (b[3] + 6).coerceIn(0, 999)))
                        ) && greenFillExtendsToRightBubbleZone(b, cy)
                    if (greenConfirmed) {
                        2
                    } else if (looksLikeWideTextBubbleBounds(b)) {
                        resolveWideBubbleAvatarSideMeta(origIdx, blk, b, cy, knownFill = bubble)?.side ?: 0
                    } else {
                        0
                    }
                } else {
                    0
                }
                val effectiveSide = if (avatarProvenSide in 1..2) avatarProvenSide else side
                val fullWidthRow = bubble != null && menuRows.isNotEmpty() &&
                    WeChatChatBackfillVerifier.canResampleMeRow(blk, menuRows) &&
                    (
                        hasFullWidthFill(b, side, cy, bubble) ||
                            WeChatChatBackfillVerifier.isEmbeddedMeRowMediaThumbnailFromPixels(
                                boundsNorm = b,
                                widthPx = widthPx,
                                heightPx = heightPx,
                                pixelReader = pixelReader,
                            ) ||
                            WeChatChatBackfillVerifier.isUnborderedMeRowPlainTextOnPixels(
                                boundsNorm = b,
                                widthPx = widthPx,
                                heightPx = heightPx,
                                pixelReader = pixelReader,
                            ) ||
                            WeChatChatBackfillVerifier.isCompositeMeRowSummaryAndThumbnailOnPixels(
                                boundsNorm = b,
                                widthPx = widthPx,
                                heightPx = heightPx,
                                pixelReader = pixelReader,
                            )
                        )
                LineColorMeta(origIdx, effectiveSide, canvas, if (fullWidthRow) null else bubble)
            }
        }

        val groupAssignments = IntArray(indexed.size) { -1 }
        val groupBounds = HashMap<Int, IntArray>()
        val groupCardSpan = HashMap<Int, IntArray>()
        val groupProvenSides = HashMap<Int, Int>()
        var nextGroupId = 1

        for (i in indexed.indices) {
            val meta = metas[i]
            val blk = indexed[i].second
            if (meta.side == 0 || meta.canvasRgb == null || meta.bubbleRgb == null) {
                continue
            }
            var joinedGroup = -1
            for (j in i - 1 downTo 0) {
                val prevBlk = indexed[j].second
                val gapY = blk.boundsNorm[1] - prevBlk.boundsNorm[3]
                if (gapY > 130) break
                if (gapY > 48) continue
                val prevGid = groupAssignments[j]
                if (prevGid <= 0) continue
                val prevMeta = metas[j]
                if (prevMeta.side != meta.side) break
                if (prevMeta.canvasRgb != null &&
                    prevMeta.bubbleRgb != null &&
                    rgbDist(prevMeta.bubbleRgb, meta.bubbleRgb) <= 24
                ) {
                    val leftDiff = abs(blk.boundsNorm[0] - prevBlk.boundsNorm[0])
                    val rightDiff = abs(blk.boundsNorm[2] - prevBlk.boundsNorm[2])
                    val containedInWidePrev = (prevBlk.boundsNorm[2] - prevBlk.boundsNorm[0]) >= 240 &&
                        blk.boundsNorm[0] >= prevBlk.boundsNorm[0] - 20 &&
                        blk.boundsNorm[2] <= prevBlk.boundsNorm[2] + 20
                    val aligned = leftDiff <= 45 || (meta.side == 2 && rightDiff <= 45) || containedInWidePrev
                    if (j == i - 1 && gapY in -8..30 && aligned &&
                        hasContinuousInteriorGap(prevBlk.boundsNorm, blk.boundsNorm, meta.side, meta.bubbleRgb, meta.canvasRgb)
                    ) {
                        joinedGroup = prevGid
                        break
                    }
                    val prevSpan = groupCardSpan[prevGid]
                        ?: if (prevMeta.cardLeftNorm != null && prevMeta.cardRightNorm != null) {
                            intArrayOf(prevMeta.cardLeftNorm, prevMeta.cardRightNorm)
                        } else {
                            null
                        }
                    val curSpan = if (meta.cardLeftNorm != null && meta.cardRightNorm != null) {
                        intArrayOf(meta.cardLeftNorm, meta.cardRightNorm)
                    } else {
                        null
                    }
                    if (prevSpan != null || curSpan != null) {
                        val anchorMatches = if (prevSpan != null && curSpan != null) {
                            if (meta.side == 1) {
                                abs(prevSpan[0] - curSpan[0]) <= 28
                            } else {
                                abs(prevSpan[1] - curSpan[1]) <= 28
                            }
                        } else {
                            true
                        }
                        val spanLeft = when {
                            prevSpan != null && curSpan != null -> minOf(prevSpan[0], curSpan[0])
                            prevSpan != null -> prevSpan[0]
                            else -> curSpan!![0]
                        }
                        val spanRight = when {
                            prevSpan != null && curSpan != null -> maxOf(prevSpan[1], curSpan[1])
                            prevSpan != null -> prevSpan[1]
                            else -> curSpan!![1]
                        }
                        val bothInsideSpan = prevBlk.boundsNorm[0] >= spanLeft - 8 &&
                            prevBlk.boundsNorm[2] <= spanRight + 8 &&
                            blk.boundsNorm[0] >= spanLeft - 8 &&
                            blk.boundsNorm[2] <= spanRight + 8
                        if (anchorMatches && bothInsideSpan &&
                            hasContinuousCardSpanGap(
                                prev = prevBlk.boundsNorm,
                                curr = blk.boundsNorm,
                                spanLeft = spanLeft,
                                spanRight = spanRight,
                                bubbleRgb = meta.bubbleRgb,
                                canvasRgb = meta.canvasRgb,
                            )
                        ) {
                            joinedGroup = prevGid
                            break
                        }
                    }
                }
            }
            val gid = if (joinedGroup > 0) joinedGroup else nextGroupId++
            groupAssignments[i] = gid
            groupProvenSides[gid] = meta.side
            if (meta.cardLeftNorm != null && meta.cardRightNorm != null) {
                val existingSpan = groupCardSpan[gid]
                if (existingSpan == null) {
                    groupCardSpan[gid] = intArrayOf(meta.cardLeftNorm, meta.cardRightNorm)
                } else {
                    existingSpan[0] = minOf(existingSpan[0], meta.cardLeftNorm)
                    existingSpan[1] = maxOf(existingSpan[1], meta.cardRightNorm)
                }
            }
            val appliedSpan = groupCardSpan[gid]
            val curLeft = (blk.boundsNorm[0] - 12).coerceIn(0, 1000)
            val curRight = (blk.boundsNorm[2] + 12).coerceIn(0, 1000)
            val curBox = intArrayOf(
                if (appliedSpan != null) minOf(curLeft, appliedSpan[0]) else curLeft,
                (blk.boundsNorm[1] - 10).coerceIn(0, 1000),
                if (appliedSpan != null) maxOf(curRight, appliedSpan[1]) else curRight,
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
                    provenBubbleSide = groupProvenSides[gid] ?: 0,
                )
            }
        }
        return result
    }

    internal fun sampleChatBlocksWithMediaBoundaryFromSampler(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
    ): List<OcrLineBlock> {
        val preBar = measureBottomInputBarForChat(
            blocks = blocks,
            widthPx = widthPx,
            heightPx = heightPx,
            pixelReader = pixelReader,
        )
        val segmented = assignBubbleContainersFromSamplerWithMeasurement(
            blocks = blocks,
            widthPx = widthPx,
            heightPx = heightPx,
            pixelReader = pixelReader,
            precomputedInputBar = preBar,
        )
        return attachHistoryMediaBoundaryObservation(
            blocks = segmented,
            widthPx = widthPx,
            heightPx = heightPx,
            pixelReader = pixelReader,
            precomputedInputBar = preBar,
        )
    }

    private fun runBoundedSingleExactProbe(
        boundsNorm: IntArray,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        verifierFactory: () -> SecondaryLineVerifier?,
        bitmapLease: RefCountedResource?,
        timeoutMs: Long = 800L,
        isCancelled: () -> Boolean = { false },
    ): SecondaryLineResult? {
        if (isCancelled() || boundsNorm.size != 4 || widthPx <= 0 || heightPx <= 0) return null
        if (!secondPassInFlight.compareAndSet(false, true)) return null
        val retained = if (bitmapLease != null) {
            if (!bitmapLease.tryRetain()) {
                secondPassInFlight.set(false)
                return null
            }
            true
        } else {
            false
        }
        val aborted = AtomicBoolean(false)
        val activeRef = AtomicReference<SecondaryLineVerifier?>(null)
        val doneLatch = java.util.concurrent.CountDownLatch(1)
        val resultRef = AtomicReference<SecondaryLineResult?>(null)
        fun abortProbe() {
            val active = synchronized(activeRef) {
                aborted.set(true)
                activeRef.get()
            }
            active?.let { runCatching { it.cancel() } }
        }
        val timerHandle = runCatching {
            secondPassTimer.schedule(
                {
                    abortProbe()
                    doneLatch.countDown()
                },
                timeoutMs.coerceAtLeast(1L),
                TimeUnit.MILLISECONDS,
            )
        }.getOrNull()
        if (timerHandle == null) {
            if (retained) bitmapLease?.release()
            secondPassInFlight.set(false)
            return null
        }
        try {
            secondPassExecutor.execute {
                var opened: SecondaryLineVerifier? = null
                try {
                    if (!aborted.get() && !isCancelled()) {
                        opened = runCatching { verifierFactory() }.getOrNull()
                        if (opened != null) {
                            val canRun = synchronized(activeRef) {
                                if (aborted.get() || isCancelled()) {
                                    false
                                } else {
                                    activeRef.set(opened)
                                    true
                                }
                            }
                            if (canRun) {
                                val sec = runCatching {
                                    opened.recognizeLineExact(widthPx, heightPx, pixelReader, boundsNorm)
                                }.getOrNull()
                                if (!aborted.get() && !isCancelled() && sec != null) {
                                    resultRef.set(
                                        SecondaryLineResult(
                                            text = sec.text.trim(),
                                            confidence = sanitizeOcrConfidence(sec.confidence),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                } finally {
                    synchronized(activeRef) { activeRef.set(null) }
                    runCatching { opened?.close() }
                    if (retained) bitmapLease?.release()
                    secondPassInFlight.set(false)
                    timerHandle.cancel(false)
                    doneLatch.countDown()
                }
            }
        } catch (_: Throwable) {
            timerHandle.cancel(false)
            if (retained) bitmapLease?.release()
            secondPassInFlight.set(false)
            return null
        }
        val waitDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L) + 50L)
        while (doneLatch.count > 0L) {
            if (isCancelled() || System.nanoTime() >= waitDeadlineNs) {
                abortProbe()
                timerHandle.cancel(false)
                return null
            }
            try {
                if (doneLatch.await(25L, TimeUnit.MILLISECONDS)) break
            } catch (_: InterruptedException) {
                abortProbe()
                timerHandle.cancel(false)
                Thread.currentThread().interrupt()
                return null
            }
        }
        return if (aborted.get() || isCancelled()) null else resultRef.get()
    }

    internal fun attachHistoryMediaBoundaryObservation(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        isCancelled: () -> Boolean = { false },
        precomputedInputBar: BottomInputBarMeasurement? = null,
        trailingRowExactReader: ((IntArray) -> SecondaryLineResult?)? = null,
    ): List<OcrLineBlock> {
        val filtered = filterIsolatedAvatarTextureNoiseBlocks(blocks, widthPx, heightPx, pixelReader)
        if (filtered.isEmpty()) return filtered
        val (obs, probe) = detectHistoryMediaBoundaryObservationWithProbe(
            blocks = filtered,
            widthPx = widthPx,
            heightPx = heightPx,
            pixelReader = pixelReader,
            isCancelled = isCancelled,
            precomputedInputBar = precomputedInputBar,
            trailingRowExactReader = trailingRowExactReader,
        )
        val out = filtered.toMutableList()
        out[0] = out[0].copy(
            historyMediaBoundaryObservation = obs,
            historyMediaBaselineProbe = probe,
        )
        return out
    }

    /**
     * Remove OCR blocks where ML Kit treats an entire square avatar tile on the left avatar rail
     * as a tiny 1-3 char ASCII token (e.g. a magnifier logo read as "Q").
     * Strict pixel evidence is required:
     *  - block lies strictly inside the left avatar rail (no overlap with bubble text starting at x>=147 norm),
     *  - no bubble container evidence, short ASCII letter-containing token (never CJK or pure digits),
     *  - near-square tile size matching an avatar (36..170 px),
     *  - interior ring and inner grid are filled with non-canvas image pixels,
     *  - surrounding outer ring is clean canvas background (isolated tile, not a bubble row).
     */
    internal fun filterIsolatedAvatarTextureNoiseBlocks(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
    ): List<OcrLineBlock> {
        if (blocks.isEmpty() || widthPx < 200 || heightPx < 300) return blocks
        fun rgbAtNorm(nx: Double, ny: Double): Int {
            val px = (nx * widthPx / 1000.0).toInt().coerceIn(0, widthPx - 1)
            val py = (ny * heightPx / 1000.0).toInt().coerceIn(0, heightPx - 1)
            return pixelReader(px, py)
        }
        fun rgbDist(c1: Int, c2: Int): Int {
            val r = abs(((c1 shr 16) and 0xFF) - ((c2 shr 16) and 0xFF))
            val g = abs(((c1 shr 8) and 0xFF) - ((c2 shr 8) and 0xFF))
            val b = abs((c1 and 0xFF) - (c2 and 0xFF))
            return r + g + b
        }
        fun isShortAsciiAlphaToken(raw: String): Boolean {
            val compact = raw.trim().replace(Regex("\\s+"), "")
            if (compact.length !in 1..3) return false
            var hasAlpha = false
            for (ch in compact) {
                if (ch !in 'A'..'Z' && ch !in 'a'..'z' && ch !in '0'..'9') return false
                if (ch in 'A'..'Z' || ch in 'a'..'z') hasAlpha = true
            }
            return hasAlpha
        }
        val fractionsY = doubleArrayOf(0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7)
        val fractionsX = doubleArrayOf(0.12, 0.28, 0.5, 0.72, 0.88)
        return blocks.filter { blk ->
            val b = blk.boundsNorm
            if (b.size != 4 || b[2] <= b[0] || b[3] <= b[1]) return@filter true
            val x0 = b[0].toDouble()
            val y0 = b[1].toDouble()
            val x1 = b[2].toDouble()
            val y1 = b[3].toDouble()
            if (x0 < 15.0 || x0 > 60.0 || x1 < 90.0 || x1 > 145.0 || y0 < 145.0 || y1 > 900.0) return@filter true
            if (WeChatChatBackfillVerifier.hasBubbleContainerEvidence(blk)) return@filter true
            if (WeChatChatBackfillVerifier.isRiskSignalTextForMediaBypass(blk.text) ||
                (blk.secondaryText.isNotEmpty() && WeChatChatBackfillVerifier.isRiskSignalTextForMediaBypass(blk.secondaryText))
            ) {
                return@filter true
            }
            if (!isShortAsciiAlphaToken(blk.text)) return@filter true
            if (blk.secondaryText.isNotBlank() && !isShortAsciiAlphaToken(blk.secondaryText)) return@filter true
            val wn = x1 - x0
            val hn = y1 - y0
            val wPx = wn * widthPx / 1000.0
            val hPx = hn * heightPx / 1000.0

            // Left avatar rail short Latin-letter token (e.g. magnifier logo read as "Q"):
            // Geometry alone identifies an avatar tile when the box lies strictly on the left
            // avatar rail, is near-square avatar-sized, and carries no bubble container proof.
            // Pure digits (price/size codes) and bubble-contained tokens are already protected above.
            if (x0 >= 15.0 && x0 <= 65.0 && x1 >= 85.0 && x1 <= 146.0 &&
                wPx >= 36.0 && wPx <= 175.0 && hPx >= 36.0 && hPx <= 175.0 &&
                abs(wPx - hPx) <= maxOf(22.0, minOf(wPx, hPx) * 0.45)
            ) {
                return@filter false
            }

            if (wPx < 36.0 || wPx > 170.0 || hPx < 36.0 || hPx > 170.0 ||
                abs(wPx - hPx) > maxOf(10.0, minOf(wPx, hPx) * 0.22)
            ) {
                return@filter true
            }
            val ix = maxOf(3.0, wn * 0.04)
            val iy = maxOf(2.0, hn * 0.07)
            val inRing = ArrayList<Pair<Double, Double>>(24)
            for (f in fractionsY) {
                inRing.add((x0 + ix) to (y0 + hn * f))
                inRing.add((x1 - ix) to (y0 + hn * f))
            }
            for (f in fractionsX) {
                inRing.add((x0 + wn * f) to (y0 + iy))
                inRing.add((x0 + wn * f) to (y1 - iy))
            }
            val ox = maxOf(5.0, wn * 0.06)
            val oy = maxOf(4.0, hn * 0.05)
            val outRing = ArrayList<Pair<Double, Double>>(24)
            for (f in fractionsY) {
                outRing.add((x0 - ox) to (y0 + hn * f))
                outRing.add((x1 + ox) to (y0 + hn * f))
            }
            for (f in fractionsX) {
                outRing.add((x0 + wn * f) to (y0 - oy))
                outRing.add((x0 + wn * f) to (y1 + oy))
            }
            val outColors = outRing.map { (nx, ny) -> rgbAtNorm(nx, ny) }
            var canvasRgb = outColors.first()
            var bestCount = -1
            for (cand in outColors) {
                val cnt = outColors.count { rgbDist(it, cand) <= 24 }
                if (cnt > bestCount) {
                    bestCount = cnt
                    canvasRgb = cand
                }
            }
            if (bestCount < 20) return@filter true
            val inNonCanvas = inRing.count { (nx, ny) -> rgbDist(rgbAtNorm(nx, ny), canvasRgb) >= 24 }
            if (inNonCanvas < 19) return@filter true
            var gridNonCanvas = 0
            for (i in 0 until 4) {
                for (j in 0 until 4) {
                    val nx = x0 + wn * (0.15 + 0.23 * i)
                    val ny = y0 + hn * (0.15 + 0.23 * j)
                    if (rgbDist(rgbAtNorm(nx, ny), canvasRgb) >= 24) gridNonCanvas++
                }
            }
            if (gridNonCanvas < 12) return@filter true
            val outNonCanvas = outColors.count { rgbDist(it, canvasRgb) >= 24 }
            outNonCanvas > 3
        }
    }

    internal fun detectHistoryMediaBoundaryObservation(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        isCancelled: () -> Boolean = { false },
        precomputedInputBar: BottomInputBarMeasurement? = null,
    ): HistoryMediaBoundaryObservation? = detectHistoryMediaBoundaryObservationWithProbe(
        blocks = blocks,
        widthPx = widthPx,
        heightPx = heightPx,
        pixelReader = pixelReader,
        isCancelled = isCancelled,
        precomputedInputBar = precomputedInputBar,
        trailingRowExactReader = null,
    ).first

    internal fun detectHistoryMediaBoundaryObservationWithProbe(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        isCancelled: () -> Boolean = { false },
        precomputedInputBar: BottomInputBarMeasurement? = null,
        trailingRowExactReader: ((IntArray) -> SecondaryLineResult?)? = null,
    ): Pair<HistoryMediaBoundaryObservation?, HistoryMediaBaselineProbe> {
        val aspectBucket = classifyFrameAspectBucket(widthPx, heightPx)
        if (blocks.isEmpty() || widthPx < 200 || heightPx < 300) {
            return null to HistoryMediaBaselineProbe(
                stage = MediaProbeStage.INPUT_BAR_MEASURE,
                reason = MediaProbeRejectReason.MEAS_INVALID_FRAME,
                aspectBucket = aspectBucket,
            )
        }
        if (isCancelled()) {
            return null to HistoryMediaBaselineProbe(
                stage = MediaProbeStage.INPUT_BAR_MEASURE,
                reason = MediaProbeRejectReason.MEAS_CANCELLED,
                aspectBucket = aspectBucket,
            )
        }
        val (bar, measProbe) = if (precomputedInputBar != null) {
            precomputedInputBar to HistoryMediaBaselineProbe(
                inputBarCategory = precomputedInputBar.inputBarCategory,
                inputTopBucket = precomputedInputBar.inputTopBucket,
                aspectBucket = precomputedInputBar.aspectBucket,
                marginBucket = precomputedInputBar.marginBucket,
            )
        } else {
            measureBottomInputBarWithProbe(
                blocks = blocks,
                widthPx = widthPx,
                heightPx = heightPx,
                pixelReader = pixelReader,
                isCancelled = isCancelled,
            )
        }
        if (bar == null) {
            return null to measProbe
        }

        fun rgbDist(c1: Int, c2: Int): Int {
            val r = abs(((c1 shr 16) and 0xFF) - ((c2 shr 16) and 0xFF))
            val g = abs(((c1 shr 8) and 0xFF) - ((c2 shr 8) and 0xFF))
            val b = abs((c1 and 0xFF) - (c2 and 0xFF))
            return r + g + b
        }

        fun isNeutralRgb(c: Int): Boolean {
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            return maxOf(r, g, b) - minOf(r, g, b) <= 24
        }

        fun toNormX(px: Int): Int = ((px.coerceIn(0, widthPx) * 1000) / widthPx).coerceIn(0, 1000)
        fun toNormY(py: Int): Int = ((py.coerceIn(0, heightPx) * 1000) / heightPx).coerceIn(0, 1000)
        fun fromNormX(nx: Int): Int = ((nx.coerceIn(0, 1000) * widthPx) / 1000).coerceIn(0, widthPx - 1)
        fun fromNormY(ny: Int): Int = ((ny.coerceIn(0, 1000) * heightPx) / 1000).coerceIn(0, heightPx - 1)

        val headerBottomNorm = blocks.filter { b ->
            b.boundsNorm.size == 4 && ((b.boundsNorm[1] + b.boundsNorm[3]) / 2) in 25..148
        }.maxOfOrNull { it.boundsNorm[3] } ?: 135
        val bandTopNorm = maxOf(148, headerBottomNorm + 4)
        val bandTopPx = bar.bandTopPx
        val canvasRgb = bar.canvasRgb
        fun isCanvas(rgb: Int): Boolean = rgbDist(rgb, canvasRgb) <= 18
        fun rgbLuma(c: Int): Int = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
        val wsStepY = max(2, heightPx / 650)
        val ocrInputChromeTopNorm = bar.ocrInputChromeTopNorm
        val ocrInputChromeTopPx = bar.ocrInputChromeTopPx
        val detectedPixelInputBarTopPx = bar.detectedPixelInputBarTopPx
        val hasInputBarStructure = bar.hasInputBarStructure
        val effectiveInputChromeTopNorm = detectedPixelInputBarTopPx?.let { toNormY(it) }
            ?: ocrInputChromeTopNorm
            ?: 885
        val maxBubbleNorm = minOf(955, effectiveInputChromeTopNorm - 2)
        val bandBottomNorm = minOf(960, effectiveInputChromeTopNorm - 2)
        if (bandBottomNorm <= bandTopNorm + 80) {
            return null to measProbe.copy(
                stage = MediaProbeStage.INPUT_BAR_MEASURE,
                reason = MediaProbeRejectReason.MEAS_BAND_TOO_SMALL,
            )
        }
        val bandBottomPx = fromNormY(bandBottomNorm)

        fun rowNonCanvasFraction(
            y: Int,
            xStart: Int,
            xEnd: Int,
            sampleCount: Int = 11,
            insetPct: Int = 5,
        ): Float {
            if (y < 0 || y >= heightPx || xEnd <= xStart) return 0f
            val span = (xEnd - xStart).coerceAtLeast(1)
            val lo = (xStart + (span * insetPct) / 100).coerceIn(0, widthPx - 1)
            val hi = (xEnd - (span * insetPct) / 100).coerceIn(lo, widthPx - 1)
            var nonCanvas = 0
            for (i in 0 until sampleCount) {
                val px = if (sampleCount == 1) (lo + hi) / 2 else lo + ((hi - lo) * i) / (sampleCount - 1)
                if (!isCanvas(pixelReader(px, y))) nonCanvas++
            }
            return nonCanvas.toFloat() / sampleCount.toFloat()
        }

        fun colNonCanvasFraction(
            x: Int,
            yStart: Int,
            yEnd: Int,
            sampleCount: Int = 11,
            insetPct: Int = 5,
        ): Float {
            if (x < 0 || x >= widthPx || yEnd <= yStart) return 0f
            val span = (yEnd - yStart).coerceAtLeast(1)
            val lo = (yStart + (span * insetPct) / 100).coerceIn(0, heightPx - 1)
            val hi = (yEnd - (span * insetPct) / 100).coerceIn(lo, heightPx - 1)
            var nonCanvas = 0
            for (i in 0 until sampleCount) {
                val py = if (sampleCount == 1) (lo + hi) / 2 else lo + ((hi - lo) * i) / (sampleCount - 1)
                if (!isCanvas(pixelReader(x, py))) nonCanvas++
            }
            return nonCanvas.toFloat() / sampleCount.toFloat()
        }

        val stepX = max(3, widthPx / 120)
        val stepY = max(3, heightPx / 280)
        val xScanStart = fromNormX(95)
        val xScanEnd = fromNormX(795)
        val gridCols = ((xScanEnd - xScanStart) / stepX) + 1
        val gridRows = ((bandBottomPx - bandTopPx) / stepY) + 1
        if (gridCols < 4 || gridRows < 4) {
            return null to measProbe.copy(
                stage = MediaProbeStage.INPUT_BAR_MEASURE,
                reason = MediaProbeRejectReason.MEAS_BAND_TOO_SMALL,
            )
        }

        val nonCanvasGrid = BooleanArray(gridRows * gridCols)
        for (r in 0 until gridRows) {
            if (r % 16 == 0 && isCancelled()) {
                return null to measProbe.copy(
                    stage = MediaProbeStage.INPUT_BAR_MEASURE,
                    reason = MediaProbeRejectReason.MEAS_CANCELLED,
                )
            }
            val py = (bandTopPx + r * stepY).coerceAtMost(bandBottomPx)
            val rowOff = r * gridCols
            for (c in 0 until gridCols) {
                val px = (xScanStart + c * stepX).coerceAtMost(xScanEnd)
                nonCanvasGrid[rowOff + c] = !isCanvas(pixelReader(px, py))
            }
        }

        data class CoarseBox(
            var left: Int,
            var top: Int,
            var right: Int,
            var bottom: Int,
            var cellCount: Int,
        )

        val visited = BooleanArray(gridRows * gridCols)
        val rawComponents = ArrayList<CoarseBox>()
        val queue = IntArray(gridRows * gridCols)
        var sawOutOfLaneWideOrShifted = false
        var sawSmallComponent = false

        for (sr in 0 until gridRows) {
            for (sc in 0 until gridCols) {
                val startIdx = sr * gridCols + sc
                if (!nonCanvasGrid[startIdx] || visited[startIdx]) continue
                var qHead = 0
                var qTail = 0
                queue[qTail++] = startIdx
                visited[startIdx] = true
                var minR = sr
                var maxR = sr
                var minC = sc
                var maxC = sc
                var count = 0
                while (qHead < qTail) {
                    val idx = queue[qHead++]
                    val cr = idx / gridCols
                    val cc = idx % gridCols
                    minR = minOf(minR, cr)
                    maxR = maxOf(maxR, cr)
                    minC = minOf(minC, cc)
                    maxC = maxOf(maxC, cc)
                    count++
                    for (dr in -1..1) {
                        val nr = cr + dr
                        if (nr !in 0 until gridRows) continue
                        for (dc in -1..1) {
                            if (dr == 0 && dc == 0) continue
                            val nc = cc + dc
                            if (nc !in 0 until gridCols) continue
                            val nIdx = nr * gridCols + nc
                            if (nonCanvasGrid[nIdx] && !visited[nIdx]) {
                                visited[nIdx] = true
                                queue[qTail++] = nIdx
                            }
                        }
                    }
                }
                if (count < 4) continue
                val cLeft = (xScanStart + minC * stepX).coerceAtMost(xScanEnd)
                val cRight = (xScanStart + maxC * stepX).coerceAtMost(xScanEnd)
                val cTop = (bandTopPx + minR * stepY).coerceAtMost(bandBottomPx)
                val cBottom = (bandTopPx + maxR * stepY).coerceAtMost(bandBottomPx)
                val ln = toNormX(cLeft)
                val rn = toNormX(cRight)
                if (ln in 85..285 && rn <= 800 && (rn - ln) >= 100) {
                    rawComponents.add(CoarseBox(cLeft, cTop, cRight, cBottom, count))
                } else if ((rn - ln) >= 100) {
                    sawOutOfLaneWideOrShifted = true
                } else {
                    sawSmallComponent = true
                }
            }
        }

        val messageOcrBlocks = blocks.filter { b ->
            if (b.boundsNorm.size != 4 || b.text.trim().isEmpty()) return@filter false
            val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
            cy in 148..maxBubbleNorm && !WeChatChatBackfillVerifier.isChatInputChromeBlockForSampling(b)
        }

        fun overlappingMessageOcrBlocks(boxNorm: IntArray, padNorm: Int = 4): List<OcrLineBlock> =
            messageOcrBlocks.filter { blk ->
                val ob = blk.boundsNorm
                ob.size == 4 &&
                    ob[0] <= boxNorm[2] + padNorm &&
                    ob[2] >= boxNorm[0] - padNorm &&
                    ob[1] <= boxNorm[3] + padNorm &&
                    ob[3] >= boxNorm[1] - padNorm
            }

        fun overlapsAnyMessageOcr(boxNorm: IntArray, padNorm: Int = 4): Boolean =
            overlappingMessageOcrBlocks(boxNorm, padNorm).isNotEmpty()

        fun hasEdgeContinuityBetween(upper: CoarseBox, lower: CoarseBox): Boolean {
            val gap = lower.top - upper.bottom
            if (gap <= 0) return true
            if (gap > max(120, (heightPx * 12) / 100)) return false
            val mergedLeft = minOf(upper.left, lower.left)
            val mergedRight = maxOf(upper.right, lower.right)
            val ov = minOf(upper.right, lower.right) - maxOf(upper.left, lower.left)
            val maxW = maxOf(upper.right - upper.left, lower.right - lower.left).coerceAtLeast(1)
            if (ov < (maxW * 55) / 100) return false
            if (abs(upper.left - lower.left) > max(24, widthPx / 30)) return false
            if (abs(upper.right - lower.right) > max(24, widthPx / 30)) return false

            val upperBotNorm = toNormY(upper.bottom)
            val lowerTopNorm = toNormY(lower.top)
            val mergedLeftNorm = toNormX(mergedLeft)
            val mergedRightNorm = toNormX(mergedRight)
            if (messageOcrBlocks.any { blk ->
                    val ob = blk.boundsNorm
                    ob[0] <= mergedRightNorm + 4 && ob[2] >= mergedLeftNorm - 4 &&
                        ob[3] >= upperBotNorm && ob[1] <= lowerTopNorm
                }
            ) {
                return false
            }

            val probeBand = max(14, (mergedRight - mergedLeft) / 10).coerceAtMost(36)
            val leftProbeStart = max(0, mergedLeft - stepX)
            val leftProbeEnd = minOf(widthPx - 1, mergedLeft + probeBand)
            val rightProbeStart = max(0, mergedRight - probeBand)
            val rightProbeEnd = minOf(widthPx - 1, mergedRight + stepX)
            val edgeStepX = max(1, minOf(2, widthPx / 500))
            val gStepY = max(2, stepY / 3)

            var totalRows = 0
            var bothEdgesHitRows = 0
            var consecutiveCleanSepRows = 0
            var gy = upper.bottom
            while (gy <= lower.top) {
                if (totalRows % 16 == 0 && isCancelled()) return false
                totalRows++

                var leftHit = false
                var px = leftProbeStart
                while (px <= leftProbeEnd) {
                    if (!isCanvas(pixelReader(px, gy))) {
                        leftHit = true
                        break
                    }
                    px += edgeStepX
                }

                var rightHit = false
                px = rightProbeStart
                while (px <= rightProbeEnd) {
                    if (!isCanvas(pixelReader(px, gy))) {
                        rightHit = true
                        break
                    }
                    px += edgeStepX
                }

                val midNonCanvas = rowNonCanvasFraction(gy, mergedLeft, mergedRight, sampleCount = 13, insetPct = 2)
                if (!leftHit && !rightHit && midNonCanvas <= 0.08f) {
                    consecutiveCleanSepRows++
                    if (consecutiveCleanSepRows >= 2) {
                        return false
                    }
                } else {
                    consecutiveCleanSepRows = 0
                }
                if (leftHit && rightHit) {
                    bothEdgesHitRows++
                }
                gy += gStepY
            }
            return totalRows > 0 && bothEdgesHitRows * 10 >= totalRows * 8
        }

        // Sort components top-to-bottom and merge only those bridged by continuous outer vertical edges
        rawComponents.sortWith(compareBy<CoarseBox> { it.top }.thenBy { it.left })
        val mergedBoxes = ArrayList<CoarseBox>(rawComponents.size)
        val mergedFlags = BooleanArray(rawComponents.size)
        for (i in rawComponents.indices) {
            if (mergedFlags[i]) continue
            val curr = rawComponents[i].copy()
            mergedFlags[i] = true
            var changed = true
            while (changed) {
                changed = false
                for (j in (i + 1) until rawComponents.size) {
                    if (mergedFlags[j]) continue
                    val cand = rawComponents[j]
                    if (cand.top - curr.bottom > max(120, (heightPx * 12) / 100)) break
                    if (hasEdgeContinuityBetween(curr, cand)) {
                        curr.left = minOf(curr.left, cand.left)
                        curr.right = maxOf(curr.right, cand.right)
                        curr.top = minOf(curr.top, cand.top)
                        curr.bottom = maxOf(curr.bottom, cand.bottom)
                        curr.cellCount += cand.cellCount
                        mergedFlags[j] = true
                        changed = true
                    }
                }
            }
            mergedBoxes.add(curr)
        }

        fun rowHasMediaSpan(y: Int, xLeft: Int, xRight: Int): Boolean {
            if (y < 0 || y >= heightPx || xRight <= xLeft) return false
            if (rowNonCanvasFraction(y, xLeft, xRight, sampleCount = 13, insetPct = 3) >= 0.23f) return true
            val span = (xRight - xLeft).coerceAtLeast(1)
            val borderW = max(8, span / 12).coerceAtMost(24)
            val borderStep = max(1, minOf(2, widthPx / 500))
            var leftHit = false
            for (px in max(0, xLeft - 2)..minOf(widthPx - 1, xLeft + borderW) step borderStep) {
                if (!isCanvas(pixelReader(px, y))) {
                    leftHit = true
                    break
                }
            }
            if (!leftHit) return false
            for (px in max(0, xRight - borderW)..minOf(widthPx - 1, xRight + 2) step borderStep) {
                if (!isCanvas(pixelReader(px, y))) return true
            }
            return false
        }

        fun colHasMediaSpan(x: Int, yTop: Int, yBottom: Int): Boolean {
            if (x < 0 || x >= widthPx || yBottom <= yTop) return false
            if (colNonCanvasFraction(x, yTop, yBottom, sampleCount = 13, insetPct = 3) >= 0.23f) return true
            val span = (yBottom - yTop).coerceAtLeast(1)
            val borderH = max(8, span / 12).coerceAtMost(24)
            val borderStep = max(1, minOf(2, heightPx / 800))
            var topHit = false
            for (py in max(0, yTop - 2)..minOf(heightPx - 1, yTop + borderH) step borderStep) {
                if (!isCanvas(pixelReader(x, py))) {
                    topHit = true
                    break
                }
            }
            if (!topHit) return false
            for (py in max(0, yBottom - borderH)..minOf(heightPx - 1, yBottom + 2) step borderStep) {
                if (!isCanvas(pixelReader(x, py))) return true
            }
            return false
        }

        data class ValidCandidate(
            val avatarPx: IntArray,
            val mediaPx: IntArray,
            val avatarNorm: IntArray,
            val mediaNorm: IntArray,
            val avatarTextureOcrBlock: OcrLineBlock? = null,
            val avatarSilhouetteProof: AvatarSilhouetteProof? = null,
        )

        val validCandidates = ArrayList<ValidCandidate>()
        val minMediaHeightPx = max(24, (heightPx * 70) / 1000)
        val minMediaWidthPx = max(40, (widthPx * 120) / 1000)
        val maxExpandY = max(120, (heightPx * 12) / 100)
        val maxExpandX = max(16, widthPx / 50)
        var bestRejectDepth = 0
        var bestRejectStage = MediaProbeStage.COARSE_COMPONENT
        var bestRejectReason = when {
            mergedBoxes.isNotEmpty() -> MediaProbeRejectReason.COARSE_TOO_SMALL
            sawOutOfLaneWideOrShifted -> MediaProbeRejectReason.COARSE_OUT_OF_LANE
            sawSmallComponent -> MediaProbeRejectReason.COARSE_TOO_SMALL
            else -> MediaProbeRejectReason.NO_COARSE_COMPONENT
        }
        fun recordCandidateReject(depth: Int, stage: MediaProbeStage, reason: MediaProbeRejectReason) {
            if (depth > bestRejectDepth) {
                bestRejectDepth = depth
                bestRejectStage = stage
                bestRejectReason = reason
            }
        }

        for (coarse in mergedBoxes) {
            if (isCancelled()) {
                return null to measProbe.copy(
                    stage = MediaProbeStage.INPUT_BAR_MEASURE,
                    reason = MediaProbeRejectReason.MEAS_CANCELLED,
                )
            }
            if ((coarse.bottom - coarse.top + 1) < minMediaHeightPx / 2 ||
                (coarse.right - coarse.left + 1) < minMediaWidthPx / 2
            ) {
                recordCandidateReject(1, MediaProbeStage.COARSE_COMPONENT, MediaProbeRejectReason.COARSE_TOO_SMALL)
                continue
            }

            // Outward contour expansion up to clean background boundary, then 1px trim
            var refinedTop = coarse.top
            var missTop = 0
            val topExpandLimit = max(bandTopPx, coarse.top - maxExpandY)
            for (ry in coarse.top downTo topExpandLimit) {
                if (rowHasMediaSpan(ry, coarse.left, coarse.right)) {
                    refinedTop = ry
                    missTop = 0
                } else if (++missTop >= 3) {
                    break
                }
            }
            if (!rowHasMediaSpan(refinedTop, coarse.left, coarse.right)) {
                val topTrimEnd = minOf(coarse.bottom, coarse.top + 2 * stepY)
                var foundTop = -1
                for (ry in refinedTop..topTrimEnd) {
                    if (rowHasMediaSpan(ry, coarse.left, coarse.right)) {
                        foundTop = ry
                        break
                    }
                }
                if (foundTop < 0) {
                    recordCandidateReject(2, MediaProbeStage.MEDIA_BOUNDS_OR_CLIP, MediaProbeRejectReason.CONTOUR_TRIM_FAILED)
                    continue
                }
                refinedTop = foundTop
            }

            var refinedBottom = coarse.bottom
            var missBot = 0
            val botExpandLimit = minOf(bandBottomPx, coarse.bottom + maxExpandY)
            for (ry in coarse.bottom..botExpandLimit) {
                if (rowHasMediaSpan(ry, coarse.left, coarse.right)) {
                    refinedBottom = ry
                    missBot = 0
                } else if (++missBot >= 3) {
                    break
                }
            }
            if (!rowHasMediaSpan(refinedBottom, coarse.left, coarse.right)) {
                val botTrimEnd = max(refinedTop, coarse.bottom - 2 * stepY)
                var foundBot = -1
                for (ry in refinedBottom downTo botTrimEnd) {
                    if (rowHasMediaSpan(ry, coarse.left, coarse.right)) {
                        foundBot = ry
                        break
                    }
                }
                if (foundBot <= refinedTop) {
                    recordCandidateReject(2, MediaProbeStage.MEDIA_BOUNDS_OR_CLIP, MediaProbeRejectReason.CONTOUR_TRIM_FAILED)
                    continue
                }
                refinedBottom = foundBot
            }
            if (refinedBottom <= refinedTop) {
                recordCandidateReject(2, MediaProbeStage.MEDIA_BOUNDS_OR_CLIP, MediaProbeRejectReason.CONTOUR_TRIM_FAILED)
                continue
            }

            var refinedLeft = coarse.left
            var missLeft = 0
            val leftExpandLimit = max(xScanStart / 2, coarse.left - maxExpandX)
            for (rx in coarse.left downTo leftExpandLimit) {
                if (colHasMediaSpan(rx, refinedTop, refinedBottom)) {
                    refinedLeft = rx
                    missLeft = 0
                } else if (++missLeft >= 3) {
                    break
                }
            }
            if (!colHasMediaSpan(refinedLeft, refinedTop, refinedBottom)) {
                val leftTrimEnd = minOf(coarse.right, coarse.left + 2 * stepX)
                var foundLeft = -1
                for (rx in refinedLeft..leftTrimEnd) {
                    if (colHasMediaSpan(rx, refinedTop, refinedBottom)) {
                        foundLeft = rx
                        break
                    }
                }
                if (foundLeft < 0) {
                    recordCandidateReject(2, MediaProbeStage.MEDIA_BOUNDS_OR_CLIP, MediaProbeRejectReason.CONTOUR_TRIM_FAILED)
                    continue
                }
                refinedLeft = foundLeft
            }

            var refinedRight = coarse.right
            var missRight = 0
            val rightExpandLimit = minOf(widthPx - 12, coarse.right + maxExpandX)
            for (rx in coarse.right..rightExpandLimit) {
                if (colHasMediaSpan(rx, refinedTop, refinedBottom)) {
                    refinedRight = rx
                    missRight = 0
                } else if (++missRight >= 3) {
                    break
                }
            }
            if (!colHasMediaSpan(refinedRight, refinedTop, refinedBottom)) {
                val rightTrimEnd = max(refinedLeft, coarse.right - 2 * stepX)
                var foundRight = -1
                for (rx in refinedRight downTo rightTrimEnd) {
                    if (colHasMediaSpan(rx, refinedTop, refinedBottom)) {
                        foundRight = rx
                        break
                    }
                }
                if (foundRight <= refinedLeft) {
                    recordCandidateReject(2, MediaProbeStage.MEDIA_BOUNDS_OR_CLIP, MediaProbeRejectReason.CONTOUR_TRIM_FAILED)
                    continue
                }
                refinedRight = foundRight
            }
            if (refinedRight <= refinedLeft) {
                recordCandidateReject(2, MediaProbeStage.MEDIA_BOUNDS_OR_CLIP, MediaProbeRejectReason.CONTOUR_TRIM_FAILED)
                continue
            }

            val mW = refinedRight - refinedLeft + 1
            val mH = refinedBottom - refinedTop + 1
            if (mW < minMediaWidthPx || mH < minMediaHeightPx) {
                recordCandidateReject(3, MediaProbeStage.MEDIA_BOUNDS_OR_CLIP, MediaProbeRejectReason.MEDIA_TOO_SMALL)
                continue
            }

            val mediaNorm = intArrayOf(
                toNormX(refinedLeft),
                toNormY(refinedTop),
                toNormX(refinedRight + 1),
                toNormY(refinedBottom + 1),
            )
            if (mediaNorm[0] !in 105..265 || mediaNorm[2] > 780 ||
                (mediaNorm[2] - mediaNorm[0]) < 135 || (mediaNorm[3] - mediaNorm[1]) < 80
            ) {
                recordCandidateReject(4, MediaProbeStage.MEDIA_STRUCTURE, MediaProbeRejectReason.MEDIA_NORM_BOUNDS_OUT)
                continue
            }
            if (mediaNorm[1] < bandTopNorm + 2 || mediaNorm[3] > maxBubbleNorm) {
                recordCandidateReject(5, MediaProbeStage.MEDIA_BOUNDS_OR_CLIP, MediaProbeRejectReason.TRUNCATED_BAND_OR_INPUT_BAR)
                continue
            }

            // Verify clean canvas borders above and below media (unclipped)
            val borderOff1 = max(4, heightPx / 450)
            val borderOff2 = max(8, heightPx / 250)
            if (refinedTop < borderOff2 || refinedBottom > heightPx - borderOff2 - 1) {
                recordCandidateReject(6, MediaProbeStage.MEDIA_BOUNDS_OR_CLIP, MediaProbeRejectReason.TRUNCATED_FRAME_EDGE)
                continue
            }
            if (rowNonCanvasFraction(refinedTop - borderOff1, refinedLeft, refinedRight, 13, insetPct = 5) > 0.15f ||
                rowNonCanvasFraction(refinedTop - borderOff2, refinedLeft, refinedRight, 13, insetPct = 5) > 0.15f ||
                rowNonCanvasFraction(refinedBottom + borderOff1, refinedLeft, refinedRight, 13, insetPct = 5) > 0.15f ||
                rowNonCanvasFraction(refinedBottom + borderOff2, refinedLeft, refinedRight, 13, insetPct = 5) > 0.15f
            ) {
                val hitsBandEdge = refinedTop <= bandTopPx + borderOff2 || refinedBottom >= bandBottomPx - borderOff2
                recordCandidateReject(
                    7,
                    MediaProbeStage.MEDIA_BOUNDS_OR_CLIP,
                    if (hitsBandEdge) {
                        MediaProbeRejectReason.TRUNCATED_BAND_OR_INPUT_BAR
                    } else {
                        MediaProbeRejectReason.CLIPPED_ABOVE_OR_BELOW_DIRTY
                    },
                )
                continue
            }

            // Verify right side of media row is clean canvas
            val rightCheckXs = listOf(550, 650, 750, 850, 950)
                .map { fromNormX(it) }
                .filter { it >= refinedRight + max(12, widthPx / 80) && it <= widthPx - 12 }
            if (rightCheckXs.isEmpty()) {
                recordCandidateReject(8, MediaProbeStage.MEDIA_STRUCTURE, MediaProbeRejectReason.MEDIA_RIGHT_NOT_CANVAS)
                continue
            }
            var rightCanvasHits = 0
            var rightTotalChecks = 0
            for (i in 0 until 7) {
                val py = refinedTop + ((refinedBottom - refinedTop) * i) / 6
                for (rx in rightCheckXs) {
                    rightTotalChecks++
                    if (isCanvas(pixelReader(rx, py))) rightCanvasHits++
                }
            }
            if (rightCanvasHits * 10 < rightTotalChecks * 9) {
                recordCandidateReject(8, MediaProbeStage.MEDIA_STRUCTURE, MediaProbeRejectReason.MEDIA_RIGHT_NOT_CANVAS)
                continue
            }

            // Verify interior & inner-edge structure (tolerant of light interior texture / white blocks)
            var interiorNonCanvas = 0
            for (iy in 0 until 8) {
                val py = refinedTop + ((mH * (12 + iy * 10)) / 100).coerceIn(0, mH - 1)
                for (ix in 0 until 8) {
                    val px = refinedLeft + ((mW * (12 + ix * 10)) / 100).coerceIn(0, mW - 1)
                    if (!isCanvas(pixelReader(px, py))) interiorNonCanvas++
                }
            }
            if (interiorNonCanvas < 16) {
                recordCandidateReject(9, MediaProbeStage.MEDIA_STRUCTURE, MediaProbeRejectReason.MEDIA_INTERIOR_OR_EDGE_WEAK)
                continue // >= 25% of 64 interior points
            }

            val edgeInsetX1 = max(2, minOf(3, mW / 60))
            val edgeInsetX2 = max(3, minOf(5, mW / 40))
            val edgeInsetY1 = max(2, minOf(3, mH / 60))
            val edgeInsetY2 = max(3, minOf(5, mH / 40))
            var topEdgeHits = 0
            var botEdgeHits = 0
            var leftEdgeHits = 0
            var rightEdgeHits = 0
            for (k in 0 until 8) {
                val frac = 12 + k * 10
                val hx = refinedLeft + (mW * frac) / 100
                val vy = refinedTop + (mH * frac) / 100
                if (!isCanvas(pixelReader(hx, (refinedTop + edgeInsetY1).coerceAtMost(refinedBottom))) ||
                    !isCanvas(pixelReader(hx, (refinedTop + edgeInsetY2).coerceAtMost(refinedBottom)))
                ) topEdgeHits++
                if (!isCanvas(pixelReader(hx, (refinedBottom - edgeInsetY1).coerceAtLeast(refinedTop))) ||
                    !isCanvas(pixelReader(hx, (refinedBottom - edgeInsetY2).coerceAtLeast(refinedTop)))
                ) botEdgeHits++
                if (!isCanvas(pixelReader((refinedLeft + edgeInsetX1).coerceAtMost(refinedRight), vy)) ||
                    !isCanvas(pixelReader((refinedLeft + edgeInsetX2).coerceAtMost(refinedRight), vy))
                ) leftEdgeHits++
                if (!isCanvas(pixelReader((refinedRight - edgeInsetX1).coerceAtLeast(refinedLeft), vy)) ||
                    !isCanvas(pixelReader((refinedRight - edgeInsetX2).coerceAtLeast(refinedLeft), vy))
                ) rightEdgeHits++
            }
            val innerEdgeTotal = topEdgeHits + botEdgeHits + leftEdgeHits + rightEdgeHits
            val perimeterOk = innerEdgeTotal >= 18 ||
                (topEdgeHits >= 4 && botEdgeHits >= 4 && leftEdgeHits >= 5 && rightEdgeHits >= 5)
            if (!perimeterOk) {
                recordCandidateReject(9, MediaProbeStage.MEDIA_STRUCTURE, MediaProbeRejectReason.MEDIA_INTERIOR_OR_EDGE_WEAK)
                continue
            }

            if (overlapsAnyMessageOcr(mediaNorm)) {
                recordCandidateReject(10, MediaProbeStage.MEDIA_OCR_OVERLAP, MediaProbeRejectReason.MEDIA_OCR_OVERLAP)
                continue
            }

            // Detect paired independent square left avatar aligned with media top
            val minGapPx = max(8, widthPx / 100)
            val axSearchStart = max(4, fromNormX(10))
            val axSearchEnd = refinedLeft - minGapPx
            if (axSearchEnd <= axSearchStart + max(16, (widthPx * 5) / 100)) {
                recordCandidateReject(11, MediaProbeStage.AVATAR_SEARCH, MediaProbeRejectReason.AVATAR_MISSING)
                continue
            }
            val aySearchStart = max(bandTopPx, refinedTop - max(12, (heightPx * 8) / 1000))
            val aySearchEnd = minOf(refinedBottom, refinedTop + (widthPx * 220) / 1000)
            if (aySearchEnd <= aySearchStart + 16) {
                recordCandidateReject(11, MediaProbeStage.AVATAR_SEARCH, MediaProbeRejectReason.AVATAR_MISSING)
                continue
            }

            val aStep = max(2, widthPx / 260)
            var aCoarseLeft = Int.MAX_VALUE
            var aCoarseRight = Int.MIN_VALUE
            var aCoarseTop = Int.MAX_VALUE
            var aCoarseBottom = Int.MIN_VALUE
            var ay = aySearchStart
            while (ay <= aySearchEnd) {
                var ax = axSearchStart
                while (ax <= axSearchEnd) {
                    if (!isCanvas(pixelReader(ax, ay))) {
                        aCoarseLeft = minOf(aCoarseLeft, ax)
                        aCoarseRight = maxOf(aCoarseRight, ax)
                        aCoarseTop = minOf(aCoarseTop, ay)
                        aCoarseBottom = maxOf(aCoarseBottom, ay)
                    }
                    ax += aStep
                }
                ay += aStep
            }
            if (aCoarseLeft > aCoarseRight || aCoarseTop > aCoarseBottom) {
                recordCandidateReject(11, MediaProbeStage.AVATAR_SEARCH, MediaProbeRejectReason.AVATAR_MISSING)
                continue
            }

            var aTop = aCoarseTop
            for (ry in max(0, aCoarseTop - aStep)..minOf(aCoarseBottom, aCoarseTop + aStep)) {
                if (rowNonCanvasFraction(ry, aCoarseLeft, aCoarseRight, 7) >= 0.25f) {
                    aTop = ry
                    break
                }
            }
            var aBottom = aCoarseBottom
            for (ry in minOf(heightPx - 1, aCoarseBottom + aStep) downTo max(aTop, aCoarseBottom - aStep)) {
                if (rowNonCanvasFraction(ry, aCoarseLeft, aCoarseRight, 7) >= 0.25f) {
                    aBottom = ry
                    break
                }
            }
            var aLeft = aCoarseLeft
            for (rx in max(0, aCoarseLeft - aStep)..minOf(aCoarseRight, aCoarseLeft + aStep)) {
                if (colNonCanvasFraction(rx, aTop, aBottom, 7) >= 0.25f) {
                    aLeft = rx
                    break
                }
            }
            var aRight = aCoarseRight
            for (rx in minOf(widthPx - 1, aCoarseRight + aStep) downTo max(aLeft, aCoarseRight - aStep)) {
                if (colNonCanvasFraction(rx, aTop, aBottom, 7) >= 0.25f) {
                    aRight = rx
                    break
                }
            }

            val aW = aRight - aLeft + 1
            val aH = aBottom - aTop + 1
            val minAvatarPx = max(16, (widthPx * 50) / 1000)
            val maxAvatarPx = (widthPx * 180) / 1000
            if (aW !in minAvatarPx..maxAvatarPx || aH !in minAvatarPx..maxAvatarPx ||
                abs(aW - aH) > max(6, (maxOf(aW, aH) * 18) / 100) ||
                mH < (aH * 12) / 10 ||
                abs(aTop - refinedTop) > max(6, (aH * 14) / 100)
            ) {
                recordCandidateReject(12, MediaProbeStage.AVATAR_STRUCTURE, MediaProbeRejectReason.AVATAR_SHAPE_OR_ALIGN)
                continue
            }

            val avatarNorm = intArrayOf(
                toNormX(aLeft),
                toNormY(aTop),
                toNormX(aRight + 1),
                toNormY(aBottom + 1),
            )
            if (avatarNorm[0] !in 8..95 || avatarNorm[2] > 210) {
                recordCandidateReject(12, MediaProbeStage.AVATAR_STRUCTURE, MediaProbeRejectReason.AVATAR_SHAPE_OR_ALIGN)
                continue
            }

            // Check avatar isolation: left, right gap to media, above, and below down to mediaBottom
            if (aLeft < 4 || aTop < 8) {
                recordCandidateReject(13, MediaProbeStage.AVATAR_STRUCTURE, MediaProbeRejectReason.AVATAR_ISOLATION_OR_FILL)
                continue
            }
            val leftGapX = max(1, aLeft - 4)
            if (colNonCanvasFraction(leftGapX, aTop, aBottom, 7) > 0.15f ||
                rowNonCanvasFraction(aTop - 4, aLeft, aRight, 7) > 0.15f
            ) {
                recordCandidateReject(13, MediaProbeStage.AVATAR_STRUCTURE, MediaProbeRejectReason.AVATAR_ISOLATION_OR_FILL)
                continue
            }

            val gapWidth = refinedLeft - aRight - 1
            if (gapWidth < minGapPx) {
                recordCandidateReject(13, MediaProbeStage.AVATAR_STRUCTURE, MediaProbeRejectReason.AVATAR_ISOLATION_OR_FILL)
                continue
            }
            val gapMidX = (aRight + 1 + refinedLeft - 1) / 2
            if (colNonCanvasFraction(gapMidX, aTop, aBottom, 7) > 0.12f) {
                recordCandidateReject(13, MediaProbeStage.AVATAR_STRUCTURE, MediaProbeRejectReason.AVATAR_ISOLATION_OR_FILL)
                continue
            }

            // Space below avatar and left of media must be neutral canvas
            val belowAvatarStart = aBottom + 4
            if (belowAvatarStart < refinedBottom - 4) {
                var belowNonCanvas = 0
                var belowTotal = 0
                for (i in 0 until 6) {
                    val py = belowAvatarStart + ((refinedBottom - belowAvatarStart) * i) / 5
                    for (j in 0 until 4) {
                        val px = aLeft + ((refinedLeft - 3 - aLeft) * j) / 3
                        belowTotal++
                        if (!isCanvas(pixelReader(px, py))) belowNonCanvas++
                    }
                }
                if (belowTotal > 0 && belowNonCanvas * 10 > belowTotal) {
                    recordCandidateReject(13, MediaProbeStage.AVATAR_STRUCTURE, MediaProbeRejectReason.AVATAR_ISOLATION_OR_FILL)
                    continue
                }
            }

            // Avatar interior fill check
            var avatarNonCanvas = 0
            for (iy in 0 until 6) {
                val py = aTop + ((aH * (15 + iy * 14)) / 100).coerceIn(0, aH - 1)
                for (ix in 0 until 6) {
                    val px = aLeft + ((aW * (15 + ix * 14)) / 100).coerceIn(0, aW - 1)
                    if (!isCanvas(pixelReader(px, py))) avatarNonCanvas++
                }
            }
            if (avatarNonCanvas < 14) {
                recordCandidateReject(13, MediaProbeStage.AVATAR_STRUCTURE, MediaProbeRejectReason.AVATAR_ISOLATION_OR_FILL)
                continue // >= ~39% of 36 samples
            }

            data class AvatarSilhouetteEvaluation(
                val geometryOk: Boolean,
                val outsideOcrTotal: Int,
                val outsideOcrOk: Boolean,
                val fullBoxNaturalOk: Boolean,
                val proof: AvatarSilhouetteProof?,
            )

            // Evaluate proportional rounded-avatar silhouette proof (independent of device resolution):
            // clean outer ring + 4 continuous edges + 4 rounded corners + sufficient multi-tone / natural interior info.
            fun evaluateRoundedAvatarSilhouette(ocrPxBounds: IntArray?): AvatarSilhouetteEvaluation {
                val failEval = AvatarSilhouetteEvaluation(
                    geometryOk = false,
                    outsideOcrTotal = 0,
                    outsideOcrOk = false,
                    fullBoxNaturalOk = false,
                    proof = null,
                )
                val minSide = minOf(aW, aH)
                val maxSide = maxOf(aW, aH)
                val gapPx = refinedLeft - aRight - 1
                val topOffsetDiffPx = abs(aTop - refinedTop)
                if (minSide < 36 ||
                    abs(aW - aH) > max(4, (maxSide * 10) / 100) ||
                    mH < (aH * 12) / 10 ||
                    topOffsetDiffPx > max(4, (aH * 10) / 100) ||
                    gapPx < max(8, widthPx / 100)
                ) {
                    return failEval
                }

                val ringPx = max(4, minOf(8, minSide / 16))
                if (aLeft - ringPx < 2 ||
                    aTop - ringPx < 2 ||
                    aRight + ringPx >= refinedLeft - 1 ||
                    aBottom + ringPx >= heightPx - 2
                ) {
                    return failEval
                }

                var d1Total = 0
                var d1NonCanvas = 0
                for (x in (aLeft - 1)..(aRight + 1)) {
                    d1Total += 2
                    if (!isCanvas(pixelReader(x, aTop - 1))) d1NonCanvas++
                    if (!isCanvas(pixelReader(x, aBottom + 1))) d1NonCanvas++
                }
                for (y in aTop..aBottom) {
                    d1Total += 2
                    if (!isCanvas(pixelReader(aLeft - 1, y))) d1NonCanvas++
                    if (!isCanvas(pixelReader(aRight + 1, y))) d1NonCanvas++
                }
                if (d1Total == 0 || d1NonCanvas * 10 > d1Total) {
                    return failEval
                }

                var outerRingHits = 0
                var hasPrevHit = false
                var prevHitX = 0
                var prevHitY = 0
                for (y in (aTop - ringPx)..(aBottom + ringPx)) {
                    for (x in (aLeft - ringPx)..(aRight + ringPx)) {
                        if (x in (aLeft - 1)..(aRight + 1) && y in (aTop - 1)..(aBottom + 1)) continue
                        if (!isCanvas(pixelReader(x, y))) {
                            outerRingHits++
                            if (outerRingHits > 1 || (hasPrevHit && abs(x - prevHitX) <= 2 && abs(y - prevHitY) <= 2)) {
                                return failEval
                            }
                            hasPrevHit = true
                            prevHitX = x
                            prevHitY = y
                        }
                    }
                }

                val trimX = (aW * 15) / 100
                val trimY = (aH * 15) / 100
                fun checkEdgeContinuityPct(
                    count: Int,
                    outerAt: (Int) -> Boolean,
                    inwardAt: (Int) -> Boolean,
                ): Int {
                    if (count <= 0) return -1
                    var outerHits = 0
                    var bandHits = 0
                    var curGap = 0
                    var maxGap = 0
                    val maxAllowedGap = max(2, count / 25)
                    for (i in 0 until count) {
                        val o = outerAt(i)
                        val b = o || inwardAt(i)
                        if (o) outerHits++
                        if (b) {
                            bandHits++
                            curGap = 0
                        } else {
                            curGap++
                            if (curGap > maxGap) maxGap = curGap
                        }
                    }
                    val outerPct = (outerHits * 100) / count
                    val bandPct = (bandHits * 100) / count
                    return if (outerPct >= 75 && bandPct >= 90 && maxGap <= maxAllowedGap) outerPct else -1
                }

                val hCount = (aRight - trimX) - (aLeft + trimX) + 1
                val vCount = (aBottom - trimY) - (aTop + trimY) + 1
                val topEdgePct = checkEdgeContinuityPct(
                    hCount,
                    { i -> !isCanvas(pixelReader(aLeft + trimX + i, aTop)) },
                    { i -> !isCanvas(pixelReader(aLeft + trimX + i, aTop + 1)) },
                )
                val botEdgePct = checkEdgeContinuityPct(
                    hCount,
                    { i -> !isCanvas(pixelReader(aLeft + trimX + i, aBottom)) },
                    { i -> !isCanvas(pixelReader(aLeft + trimX + i, aBottom - 1)) },
                )
                val leftEdgePct = checkEdgeContinuityPct(
                    vCount,
                    { i -> !isCanvas(pixelReader(aLeft, aTop + trimY + i)) },
                    { i -> !isCanvas(pixelReader(aLeft + 1, aTop + trimY + i)) },
                )
                val rightEdgePct = checkEdgeContinuityPct(
                    vCount,
                    { i -> !isCanvas(pixelReader(aRight, aTop + trimY + i)) },
                    { i -> !isCanvas(pixelReader(aRight - 1, aTop + trimY + i)) },
                )
                if (topEdgePct < 0 || botEdgePct < 0 || leftEdgePct < 0 || rightEdgePct < 0) {
                    return failEval
                }
                val minEdgeFgPct = minOf(topEdgePct, botEdgePct, leftEdgePct, rightEdgePct)

                val cOuter = max(2, (minSide * 2) / 100)
                val cMid = max(cOuter + 2, (minSide * 5 + 50) / 100)
                val cInner = max(cMid + 3, (minSide * 9 + 50) / 100)
                fun cornerFgCount(cornerIdx: Int, k: Int): Int {
                    val x0 = if (cornerIdx == 0 || cornerIdx == 2) aLeft else (aRight - k + 1)
                    val y0 = if (cornerIdx == 0 || cornerIdx == 1) aTop else (aBottom - k + 1)
                    var fg = 0
                    for (dy in 0 until k) {
                        for (dx in 0 until k) {
                            if (!isCanvas(pixelReader(x0 + dx, y0 + dy))) fg++
                        }
                    }
                    return fg
                }
                var maxOuterCornerFgCount = 0
                var maxMidCornerFgPct = 0
                var minInnerCornerFgPct = 100
                var maxInnerCornerFgPct = 0
                val midArea = cMid * cMid
                val innerArea = cInner * cInner
                for (c in 0 until 4) {
                    val outerFg = cornerFgCount(c, cOuter)
                    if (outerFg > 0) return failEval
                    maxOuterCornerFgCount = maxOf(maxOuterCornerFgCount, outerFg)
                    val midPct = (cornerFgCount(c, cMid) * 100) / midArea
                    if (midPct > 25) return failEval
                    maxMidCornerFgPct = maxOf(maxMidCornerFgPct, midPct)
                    val innerPct = (cornerFgCount(c, cInner) * 100) / innerArea
                    if (innerPct !in 35..85 || innerPct - midPct < 25) return failEval
                    minInnerCornerFgPct = minOf(minInnerCornerFgPct, innerPct)
                    maxInnerCornerFgPct = maxOf(maxInnerCornerFgPct, innerPct)
                }
                if (maxInnerCornerFgPct - minInnerCornerFgPct > 25) {
                    return failEval
                }

                val insetPadX = max(4, aW / 12)
                val insetPadY = max(4, aH / 12)
                val inL = (aLeft + insetPadX).coerceAtMost(aRight)
                val inR = (aRight - insetPadX).coerceAtLeast(inL)
                val inT = (aTop + insetPadY).coerceAtMost(aBottom)
                val inB = (aBottom - insetPadY).coerceAtLeast(inT)
                val inW = (inR - inL).coerceAtLeast(1)
                val inH = (inB - inT).coerceAtLeast(1)

                var intTotal = 0
                var intFg = 0
                var outTotal = 0
                var outFg = 0
                val clusterCenters = ArrayList<Int>(8)
                val clusterCounts = ArrayList<Int>(8)
                var minR = 255
                var maxR = 0
                var minG = 255
                var maxG = 0
                var minB = 255
                var maxB = 0
                var minLuma = 255
                var maxLuma = 0

                for (iy in 0 until 8) {
                    val py = inT + (inH * iy) / 7
                    for (ix in 0 until 8) {
                        val px = inL + (inW * ix) / 7
                        val rgb = pixelReader(px, py)
                        val isFg = !isCanvas(rgb)
                        intTotal++
                        if (isFg) intFg++
                        val insideOcr = ocrPxBounds != null &&
                            px in (ocrPxBounds[0] - 1)..(ocrPxBounds[2] + 1) &&
                            py in (ocrPxBounds[1] - 1)..(ocrPxBounds[3] + 1)
                        if (!insideOcr) {
                            outTotal++
                            if (isFg) {
                                outFg++
                                val r = (rgb shr 16) and 0xFF
                                val g = (rgb shr 8) and 0xFF
                                val b = rgb and 0xFF
                                minR = minOf(minR, r)
                                maxR = maxOf(maxR, r)
                                minG = minOf(minG, g)
                                maxG = maxOf(maxG, g)
                                minB = minOf(minB, b)
                                maxB = maxOf(maxB, b)
                                val luma = rgbLuma(rgb)
                                minLuma = minOf(minLuma, luma)
                                maxLuma = maxOf(maxLuma, luma)
                                var matchedIdx = -1
                                for (ci in clusterCenters.indices) {
                                    if (rgbDist(rgb, clusterCenters[ci]) <= 24) {
                                        matchedIdx = ci
                                        break
                                    }
                                }
                                if (matchedIdx >= 0) {
                                    clusterCounts[matchedIdx] = clusterCounts[matchedIdx] + 1
                                } else {
                                    clusterCenters.add(rgb)
                                    clusterCounts.add(1)
                                }
                            }
                        }
                    }
                }
                val interiorNonCanvasPct = if (intTotal > 0) (intFg * 100) / intTotal else 0
                val outsideOcrNonCanvasPct = if (outTotal > 0) (outFg * 100) / outTotal else 0
                val significantClusters = clusterCounts.count { it >= 2 }
                val distinctClusters = clusterCenters.size
                val maxClusterCount = clusterCounts.maxOrNull() ?: 0
                val nonDominantFg = (outFg - maxClusterCount).coerceAtLeast(0)
                val hasMultiToneInterior = significantClusters >= 2 ||
                    (distinctClusters >= 6 && outFg > 0 && nonDominantFg >= maxOf(6, outFg / 4))
                val colorSpan = if (outFg > 0) (maxR - minR) + (maxG - minG) + (maxB - minB) else 0
                val lumaSpread = if (outFg > 0) maxLuma - minLuma else 0
                val outsideOcrOk = interiorNonCanvasPct >= 75 &&
                    outTotal >= 12 &&
                    outsideOcrNonCanvasPct >= 70 &&
                    hasMultiToneInterior &&
                    (colorSpan >= 28 || lumaSpread >= 18)

                val fullAnalysis = AvatarNaturalTextureAnalyzer.analyzeFullGrid(
                    aLeft = aLeft,
                    aTop = aTop,
                    aRight = aRight,
                    aBottom = aBottom,
                    inL = inL,
                    inT = inT,
                    inR = inR,
                    inB = inB,
                    isCanvas = ::isCanvas,
                    pixelReader = pixelReader,
                )

                val proof = AvatarSilhouetteProof(
                    avatarWidthPx = aW,
                    avatarHeightPx = aH,
                    mediaHeightPx = mH,
                    topOffsetDiffPx = topOffsetDiffPx,
                    avatarMediaGapPx = gapPx,
                    minEdgeFgPct = minEdgeFgPct,
                    maxOuterCornerFgCount = maxOuterCornerFgCount,
                    maxMidCornerFgPct = maxMidCornerFgPct,
                    minInnerCornerFgPct = minInnerCornerFgPct,
                    maxInnerCornerFgPct = maxInnerCornerFgPct,
                    outerRingClean = true,
                    interiorNonCanvasPct = interiorNonCanvasPct,
                    outsideOcrNonCanvasPct = outsideOcrNonCanvasPct,
                    interiorColorClusterCount = significantClusters,
                    interiorColorSpan = colorSpan,
                    interiorLumaSpread = lumaSpread,
                    interiorDistinctClusterCount = distinctClusters,
                    interiorNonDominantFgCount = nonDominantFg,
                    interiorOutsideOcrFgCount = outFg,
                    fullGridSampleCount = fullAnalysis.fullGridSampleCount,
                    fullGridNonCanvasPct = fullAnalysis.fullGridNonCanvasPct,
                    fullGridMinQuadrantNonCanvasPct = fullAnalysis.fullGridMinQuadrantNonCanvasPct,
                    fullGridActiveMultiToneQuadrants = fullAnalysis.fullGridActiveMultiToneQuadrants,
                    fullGridClusterCount = fullAnalysis.fullGridClusterCount,
                    fullGridSignificantClusterCount = fullAnalysis.fullGridSignificantClusterCount,
                    fullGridDominantClusterPct = fullAnalysis.fullGridDominantClusterPct,
                    fullGridTopTwoClustersPct = fullAnalysis.fullGridTopTwoClustersPct,
                    fullGridOpponentColorSpan = fullAnalysis.fullGridOpponentColorSpan,
                    fullGridFlatCount = fullAnalysis.fullGridFlatCount,
                    fullGridSmoothLinearCount = fullAnalysis.fullGridSmoothLinearCount,
                    fullGridNonLinearTextureCount = fullAnalysis.fullGridNonLinearTextureCount,
                    fullGridTextureClusterCount = fullAnalysis.fullGridTextureClusterCount,
                    fullGridTextureTopOnePct = fullAnalysis.fullGridTextureTopOnePct,
                    fullGridTextureTopTwoPct = fullAnalysis.fullGridTextureTopTwoPct,
                    fullGridMaxPeriodicMatchPct = fullAnalysis.fullGridMaxPeriodicMatchPct,
                    dominantDispersedProof = fullAnalysis.dominantDispersedProof,
                )
                val fullBoxNaturalOk = proof.hasAnyOversizeNaturalTextureProofFields()
                return AvatarSilhouetteEvaluation(
                    geometryOk = true,
                    outsideOcrTotal = outTotal,
                    outsideOcrOk = outsideOcrOk,
                    fullBoxNaturalOk = fullBoxNaturalOk,
                    proof = proof,
                )
            }

            fun mapAvatarOcrRejectReason(kind: WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind): MediaProbeRejectReason = when (kind) {
                WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.RISK -> MediaProbeRejectReason.AVATAR_OCR_RISK
                WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.BUBBLE_EVIDENCE -> MediaProbeRejectReason.AVATAR_OCR_OVERLAP
                WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.OUTER_TOUCH -> MediaProbeRejectReason.AVATAR_OCR_OUTER_TOUCH
                WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.INNER_NO_SILHOUETTE -> MediaProbeRejectReason.AVATAR_OCR_INNER_NO_SILHOUETTE
                WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.CROSS_OUT -> MediaProbeRejectReason.AVATAR_OCR_CROSS_OUT
                WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.LONG_TEXT -> MediaProbeRejectReason.AVATAR_OCR_LONG_TEXT
                WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.EDGE_OVERSIZE -> MediaProbeRejectReason.AVATAR_OCR_EDGE_OVERSIZE
                WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.LARGE_BOX -> MediaProbeRejectReason.AVATAR_OCR_LARGE_BOX
                WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.SILHOUETTE_LARGE_BOX -> MediaProbeRejectReason.AVATAR_OCR_SILHOUETTE_LARGE_BOX
                WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.SILHOUETTE_LOW_TEXTURE -> MediaProbeRejectReason.AVATAR_OCR_SILHOUETTE_LOW_TEXTURE
                WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.INTERNAL -> MediaProbeRejectReason.AVATAR_OCR_INTERNAL
                WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.NONE -> MediaProbeRejectReason.NONE
            }

            // Only after pixels prove an independent, complete avatar may a single very short text token inside it
            // (strictly inset, or touching inner edge/rounding on a proven rounded-avatar silhouette) be treated as avatar texture;
            // all other collisions are classified and rejected.
            val avatarCollidingBlocks = overlappingMessageOcrBlocks(avatarNorm, padNorm = 4)
            var avatarTextureOcrBlock: OcrLineBlock? = null
            var candidateSilhouetteProof: AvatarSilhouetteProof? = null
            if (avatarCollidingBlocks.isNotEmpty()) {
                val quickClassifications = avatarCollidingBlocks.map { blk ->
                    blk to WeChatChatBackfillVerifier.classifyAvatarTextureOcrCandidate(blk, avatarNorm, allowSilhouetteEdgeTouch = false)
                }
                if (quickClassifications.any { it.second == WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.RISK }) {
                    recordCandidateReject(14, MediaProbeStage.AVATAR_OCR_OVERLAP, MediaProbeRejectReason.AVATAR_OCR_RISK)
                    continue
                }
                if (avatarCollidingBlocks.size > 1) {
                    recordCandidateReject(14, MediaProbeStage.AVATAR_OCR_OVERLAP, MediaProbeRejectReason.AVATAR_OCR_MULTIPLE)
                    continue
                }

                // Peel any outer satellite strip separated from the avatar body by an all-canvas column/row
                // so detached lines outside the avatar can never inflate bounds and masquerade edge-touching OCR
                // as strictly inset.
                fun colHasAnyNonCanvas(x: Int, y0: Int, y1: Int): Boolean {
                    if (x !in 0 until widthPx || y1 < y0) return false
                    for (py in y0..y1) {
                        if (!isCanvas(pixelReader(x, py))) return true
                    }
                    return false
                }

                fun rowHasAnyNonCanvas(y: Int, x0: Int, x1: Int): Boolean {
                    if (y !in 0 until heightPx || x1 < x0) return false
                    for (px in x0..x1) {
                        if (!isCanvas(pixelReader(px, y))) return true
                    }
                    return false
                }

                var coreL = aLeft
                var coreR = aRight
                var coreT = aTop
                var coreB = aBottom
                val maxTrimX = minOf(aW / 3, max(10, aW / 4))
                val maxTrimY = minOf(aH / 3, max(10, aH / 4))
                var trimmed = true
                while (trimmed) {
                    trimmed = false
                    while (coreL < coreR && coreL - aLeft < maxTrimX && !colHasAnyNonCanvas(coreL, coreT, coreB)) {
                        coreL++
                        trimmed = true
                    }
                    run {
                        var sawFg = false
                        val limitX = minOf(coreR, aLeft + maxTrimX)
                        var x = coreL
                        while (x <= limitX) {
                            if (colHasAnyNonCanvas(x, coreT, coreB)) {
                                sawFg = true
                                x++
                            } else if (sawFg) {
                                var nextFg = x + 1
                                while (nextFg <= coreR && !colHasAnyNonCanvas(nextFg, coreT, coreB)) {
                                    nextFg++
                                }
                                if (nextFg <= coreR) {
                                    coreL = nextFg
                                    trimmed = true
                                }
                                break
                            } else {
                                x++
                            }
                        }
                    }
                    while (coreR > coreL && aRight - coreR < maxTrimX && !colHasAnyNonCanvas(coreR, coreT, coreB)) {
                        coreR--
                        trimmed = true
                    }
                    run {
                        var sawFg = false
                        val limitX = maxOf(coreL, aRight - maxTrimX)
                        var x = coreR
                        while (x >= limitX) {
                            if (colHasAnyNonCanvas(x, coreT, coreB)) {
                                sawFg = true
                                x--
                            } else if (sawFg) {
                                var nextFg = x - 1
                                while (nextFg >= coreL && !colHasAnyNonCanvas(nextFg, coreT, coreB)) {
                                    nextFg--
                                }
                                if (nextFg >= coreL) {
                                    coreR = nextFg
                                    trimmed = true
                                }
                                break
                            } else {
                                x--
                            }
                        }
                    }
                    while (coreT < coreB && coreT - aTop < maxTrimY && !rowHasAnyNonCanvas(coreT, coreL, coreR)) {
                        coreT++
                        trimmed = true
                    }
                    run {
                        var sawFg = false
                        val limitY = minOf(coreB, aTop + maxTrimY)
                        var y = coreT
                        while (y <= limitY) {
                            if (rowHasAnyNonCanvas(y, coreL, coreR)) {
                                sawFg = true
                                y++
                            } else if (sawFg) {
                                var nextFg = y + 1
                                while (nextFg <= coreB && !rowHasAnyNonCanvas(nextFg, coreL, coreR)) {
                                    nextFg++
                                }
                                if (nextFg <= coreB) {
                                    coreT = nextFg
                                    trimmed = true
                                }
                                break
                            } else {
                                y++
                            }
                        }
                    }
                    while (coreB > coreT && aBottom - coreB < maxTrimY && !rowHasAnyNonCanvas(coreB, coreL, coreR)) {
                        coreB--
                        trimmed = true
                    }
                    run {
                        var sawFg = false
                        val limitY = maxOf(coreT, aBottom - maxTrimY)
                        var y = coreB
                        while (y >= limitY) {
                            if (rowHasAnyNonCanvas(y, coreL, coreR)) {
                                sawFg = true
                                y--
                            } else if (sawFg) {
                                var nextFg = y - 1
                                while (nextFg >= coreT && !rowHasAnyNonCanvas(nextFg, coreL, coreR)) {
                                    nextFg--
                                }
                                if (nextFg >= coreT) {
                                    coreB = nextFg
                                    trimmed = true
                                }
                                break
                            } else {
                                y--
                            }
                        }
                    }
                }

                val peeledDetachedSatellite = coreL != aLeft || coreR != aRight || coreT != aTop || coreB != aBottom
                val coreW = coreR - coreL + 1
                val coreH = coreB - coreT + 1
                if (coreW < minAvatarPx || coreH < minAvatarPx) {
                    recordCandidateReject(13, MediaProbeStage.AVATAR_STRUCTURE, MediaProbeRejectReason.AVATAR_ISOLATION_OR_FILL)
                    continue
                }
                val coreNorm = if (peeledDetachedSatellite) {
                    intArrayOf(
                        toNormX(coreL),
                        toNormY(coreT),
                        toNormX(coreR + 1),
                        toNormY(coreB + 1),
                    )
                } else {
                    avatarNorm
                }

                val blk = avatarCollidingBlocks[0]
                val ob = blk.boundsNorm
                if (ob.size != 4 || ob[2] <= ob[0] || ob[3] <= ob[1]) {
                    recordCandidateReject(14, MediaProbeStage.AVATAR_OCR_OVERLAP, MediaProbeRejectReason.AVATAR_OCR_INTERNAL)
                    continue
                }
                val obPxL = fromNormX(ob[0])
                val obPxT = fromNormY(ob[1])
                val obPxR = fromNormX(ob[2])
                val obPxB = fromNormY(ob[3])
                val silEval = if (peeledDetachedSatellite) {
                    null
                } else {
                    evaluateRoundedAvatarSilhouette(intArrayOf(obPxL, obPxT, obPxR, obPxB))
                }
                val allowSilhouette = silEval != null && silEval.geometryOk && silEval.outsideOcrOk
                val allowOversizeNatural = silEval != null && silEval.geometryOk && silEval.fullBoxNaturalOk
                candidateSilhouetteProof = if (allowSilhouette || allowOversizeNatural) silEval?.proof else null
                val sharedReject = WeChatChatBackfillVerifier.classifyAvatarTextureOcrCandidate(
                    blk = blk,
                    avatarNorm = coreNorm,
                    allowSilhouetteEdgeTouch = allowSilhouette,
                    allowOversizeNaturalTexture = allowOversizeNatural,
                )
                if (sharedReject != WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.NONE) {
                    val mappedReason = if ((sharedReject == WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.EDGE_OVERSIZE ||
                            sharedReject == WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.LARGE_BOX) &&
                        silEval != null && silEval.geometryOk && !peeledDetachedSatellite &&
                        !allowOversizeNatural && silEval.outsideOcrTotal < 12
                    ) {
                        MediaProbeRejectReason.AVATAR_OCR_SILHOUETTE_LOW_TEXTURE
                    } else {
                        mapAvatarOcrRejectReason(sharedReject)
                    }
                    recordCandidateReject(14, MediaProbeStage.AVATAR_OCR_OVERLAP, mappedReason)
                    continue
                }

                val obPxW = (obPxR - obPxL).coerceAtLeast(1)
                val obPxH = (obPxB - obPxT).coerceAtLeast(1)
                val isPxOversize = obPxW * 100 > coreW * 65 ||
                    obPxH * 100 > coreH * 50 ||
                    (obPxW * obPxH) * 100 > (coreW * coreH) * 28
                val isPxNearFullAvatar = obPxW * 100 >= coreW * 80 &&
                    obPxH * 100 >= coreH * 80
                if (isPxOversize) {
                    val quantTolPxX = max(1, widthPx / 1000)
                    val quantTolPxY = max(1, heightPx / 1000)
                    if (ob[0] < coreNorm[0] || ob[2] > coreNorm[2] ||
                        ob[1] < coreNorm[1] || ob[3] > coreNorm[3] ||
                        obPxL < coreL - quantTolPxX ||
                        obPxR > (coreR + 1) + quantTolPxX ||
                        obPxT < coreT - quantTolPxY ||
                        obPxB > (coreB + 1) + quantTolPxY
                    ) {
                        recordCandidateReject(14, MediaProbeStage.AVATAR_OCR_OVERLAP, MediaProbeRejectReason.AVATAR_OCR_CROSS_OUT)
                        continue
                    }
                    if (!allowOversizeNatural || !isPxNearFullAvatar) {
                        val minPxInsetX = max(2, coreW / 30)
                        val minPxInsetY = max(2, coreH / 30)
                        val pxTouchesEdge = obPxL < coreL + minPxInsetX ||
                            obPxR > (coreR + 1) - minPxInsetX ||
                            obPxT < coreT + minPxInsetY ||
                            obPxB > (coreB + 1) - minPxInsetY
                        val reason = when {
                            allowSilhouette -> MediaProbeRejectReason.AVATAR_OCR_SILHOUETTE_LARGE_BOX
                            silEval != null && silEval.geometryOk && !peeledDetachedSatellite &&
                                !allowOversizeNatural && silEval.outsideOcrTotal < 12 ->
                                MediaProbeRejectReason.AVATAR_OCR_SILHOUETTE_LOW_TEXTURE
                            pxTouchesEdge -> MediaProbeRejectReason.AVATAR_OCR_EDGE_OVERSIZE
                            else -> MediaProbeRejectReason.AVATAR_OCR_LARGE_BOX
                        }
                        recordCandidateReject(14, MediaProbeStage.AVATAR_OCR_OVERLAP, reason)
                        continue
                    }
                } else if (!allowSilhouette) {
                    val minPxInsetX = max(2, coreW / 30)
                    val minPxInsetY = max(2, coreH / 30)
                    val pxTouchesEdge = obPxL < coreL + minPxInsetX ||
                        obPxR > (coreR + 1) - minPxInsetX ||
                        obPxT < coreT + minPxInsetY ||
                        obPxB > (coreB + 1) - minPxInsetY
                    if (pxTouchesEdge) {
                        recordCandidateReject(14, MediaProbeStage.AVATAR_OCR_OVERLAP, MediaProbeRejectReason.AVATAR_OCR_INNER_NO_SILHOUETTE)
                        continue
                    }
                } else {
                    val roundTolPxX = max(2, (widthPx + 999) / 1000 + 1)
                    val roundTolPxY = max(2, (heightPx + 999) / 1000 + 1)
                    if (obPxL < coreL - roundTolPxX ||
                        obPxR > (coreR + 1) + roundTolPxX ||
                        obPxT < coreT - roundTolPxY ||
                        obPxB > (coreB + 1) + roundTolPxY
                    ) {
                        recordCandidateReject(14, MediaProbeStage.AVATAR_OCR_OVERLAP, MediaProbeRejectReason.AVATAR_OCR_CROSS_OUT)
                        continue
                    }
                }

                // Also reject any detached satellite line/artifact separated by a canvas moat in the immediate outer ring
                // (even if coarse sampling skipped it and the OCR block itself was strictly inset).
                fun hasDetachedOuterRingSatellite(): Boolean {
                    if (peeledDetachedSatellite) return true
                    val outerPad = max(5, minOf(8, minOf(coreW, coreH) / 16))
                    var hits = 0
                    val leftX0 = max(0, coreL - outerPad)
                    val leftX1 = coreL - 2
                    if (leftX1 >= leftX0) {
                        for (py in coreT..coreB) {
                            if (!isCanvas(pixelReader(coreL - 1, py))) continue
                            for (px in leftX0..leftX1) {
                                if (!isCanvas(pixelReader(px, py)) && ++hits > 1) return true
                            }
                        }
                    }
                    val rightX0 = coreR + 2
                    val rightX1 = minOf(refinedLeft - 1, coreR + outerPad)
                    if (rightX1 >= rightX0) {
                        for (py in coreT..coreB) {
                            if (!isCanvas(pixelReader(coreR + 1, py))) continue
                            for (px in rightX0..rightX1) {
                                if (!isCanvas(pixelReader(px, py)) && ++hits > 1) return true
                            }
                        }
                    }
                    val topY0 = max(0, coreT - outerPad)
                    val topY1 = coreT - 2
                    if (topY1 >= topY0) {
                        for (px in coreL..coreR) {
                            if (!isCanvas(pixelReader(px, coreT - 1))) continue
                            for (py in topY0..topY1) {
                                if (!isCanvas(pixelReader(px, py)) && ++hits > 1) return true
                            }
                        }
                    }
                    val botY0 = coreB + 2
                    val botY1 = minOf(heightPx - 1, coreB + outerPad)
                    if (botY1 >= botY0) {
                        for (px in coreL..coreR) {
                            if (!isCanvas(pixelReader(px, coreB + 1))) continue
                            for (py in botY0..botY1) {
                                if (!isCanvas(pixelReader(px, py)) && ++hits > 1) return true
                            }
                        }
                    }
                    return false
                }
                if (hasDetachedOuterRingSatellite()) {
                    recordCandidateReject(13, MediaProbeStage.AVATAR_STRUCTURE, MediaProbeRejectReason.AVATAR_ISOLATION_OR_FILL)
                    continue
                }

                var outsideOcrTotal = 0
                var outsideOcrNonCanvas = 0
                for (iy in 0 until 6) {
                    val py = aTop + ((aH * (15 + iy * 14)) / 100).coerceIn(0, aH - 1)
                    for (ix in 0 until 6) {
                        val px = aLeft + ((aW * (15 + ix * 14)) / 100).coerceIn(0, aW - 1)
                        if (px in (obPxL - 1)..(obPxR + 1) && py in (obPxT - 1)..(obPxB + 1)) continue
                        outsideOcrTotal++
                        if (!isCanvas(pixelReader(px, py))) outsideOcrNonCanvas++
                    }
                }
                val minOutsidePct = if (allowSilhouette || allowOversizeNatural) 65 else 35
                val minOutsideHits = if (allowSilhouette) 12 else 10
                val outsideFillFail = if (allowOversizeNatural) {
                    outsideOcrTotal > 0 && outsideOcrNonCanvas * 100 < outsideOcrTotal * 65
                } else {
                    outsideOcrTotal == 0 || outsideOcrNonCanvas < max(minOutsideHits, (outsideOcrTotal * minOutsidePct) / 100)
                }
                if (outsideFillFail) {
                    recordCandidateReject(13, MediaProbeStage.AVATAR_STRUCTURE, MediaProbeRejectReason.AVATAR_ISOLATION_OR_FILL)
                    continue
                }
                avatarTextureOcrBlock = blk
            } else {
                val silEval = evaluateRoundedAvatarSilhouette(null)
                candidateSilhouetteProof = if (silEval.geometryOk && (silEval.outsideOcrOk || silEval.fullBoxNaturalOk)) {
                    silEval.proof
                } else {
                    null
                }
            }

            validCandidates.add(
                ValidCandidate(
                    avatarPx = intArrayOf(aLeft, aTop, aRight, aBottom),
                    mediaPx = intArrayOf(refinedLeft, refinedTop, refinedRight, refinedBottom),
                    avatarNorm = avatarNorm,
                    mediaNorm = mediaNorm,
                    avatarTextureOcrBlock = avatarTextureOcrBlock,
                    avatarSilhouetteProof = candidateSilhouetteProof,
                )
            )
        }

        val noValidCandidateBucket = when (mergedBoxes.size) {
            0 -> MediaProbeCandidateBucket.ZERO
            1 -> MediaProbeCandidateBucket.COARSE_1_VALID_0
            else -> MediaProbeCandidateBucket.COARSE_2_PLUS_VALID_0
        }

        if (validCandidates.isEmpty()) {
            val inputTopPx = bar.credibleInputTopPx ?: 0
            var noneNeutralBottom = false
            var noneBottomWsPx = 0
            if (hasInputBarStructure && inputTopPx > 0 && !isCancelled()) {
                val maxBubbleBottomNorm = blocks.filter { b ->
                    b.boundsNorm.size == 4 && b.boundsNorm[1] >= 140 && b.boundsNorm[3] <= 895
                }.maxOfOrNull { b ->
                    val bb = b.bubbleBoundsNorm
                    if (bb != null && bb.size == 4 && bb[3] in b.boundsNorm[3]..910) bb[3] else b.boundsNorm[3]
                } ?: -1
                if (maxBubbleBottomNorm in 700..910) {
                    val gapStartPx = fromNormY(maxBubbleBottomNorm) + max(6, heightPx / 250)
                    val gapEndPx = inputTopPx - max(3, heightPx / 600)
                    if (gapStartPx > gapEndPx) {
                        noneNeutralBottom = true
                        noneBottomWsPx = (inputTopPx - fromNormY(maxBubbleBottomNorm)).coerceAtLeast(0)
                    } else {
                        val stepY = max(2, heightPx / 600)
                        val stepX = max(4, widthPx / 180)
                        val xLeft = fromNormX(25)
                        val xRight = fromNormX(975)
                        var sawNonCanvas = false
                        var py = gapStartPx
                        while (py <= gapEndPx && !sawNonCanvas && !isCancelled()) {
                            var px = xLeft
                            while (px <= xRight) {
                                if (!isCanvas(pixelReader(px, py))) {
                                    sawNonCanvas = true
                                    break
                                }
                                px += stepX
                            }
                            py += stepY
                        }
                        if (!sawNonCanvas && !isCancelled()) {
                            noneNeutralBottom = true
                            noneBottomWsPx = (gapEndPx - gapStartPx + 1).coerceAtLeast(0)
                        }
                    }
                }
            }
            val probe = measProbe.copy(
                stage = bestRejectStage,
                reason = bestRejectReason,
                candidateBucket = noValidCandidateBucket,
            )
            return HistoryMediaBoundaryObservation(
                status = HistoryMediaBoundaryStatus.NONE,
                candidateCount = 0,
                frameWidthPx = widthPx,
                frameHeightPx = heightPx,
                avatarBoundsPx = IntArray(0),
                mediaBoundsPx = IntArray(0),
                avatarBoundsNorm = IntArray(0),
                mediaBoundsNorm = IntArray(0),
                hasNeutralBottomWhitespace = noneNeutralBottom,
                bottomWhitespacePx = noneBottomWsPx,
                avatarInnerSamples = IntArray(0),
                mediaInnerSamples = IntArray(0),
                hasInputBarStructure = hasInputBarStructure,
                inputBarTopPx = inputTopPx,
                rejectReasonCode = "NO_MEDIA_CANDIDATE",
                baselineProbe = probe,
            ) to probe
        }
        if (validCandidates.size > 1) {
            val probe = measProbe.copy(
                stage = MediaProbeStage.MULTI_CANDIDATE,
                reason = MediaProbeRejectReason.MULTI_CANDIDATE,
                candidateBucket = MediaProbeCandidateBucket.VALID_2_PLUS,
            )
            return HistoryMediaBoundaryObservation(
                status = HistoryMediaBoundaryStatus.DUPLICATE_OR_AMBIGUOUS,
                candidateCount = validCandidates.size,
                frameWidthPx = widthPx,
                frameHeightPx = heightPx,
                avatarBoundsPx = IntArray(0),
                mediaBoundsPx = IntArray(0),
                avatarBoundsNorm = IntArray(0),
                mediaBoundsNorm = IntArray(0),
                hasNeutralBottomWhitespace = false,
                bottomWhitespacePx = 0,
                avatarInnerSamples = IntArray(0),
                mediaInnerSamples = IntArray(0),
                hasInputBarStructure = hasInputBarStructure,
                inputBarTopPx = bar.credibleInputTopPx ?: 0,
                rejectReasonCode = "DUPLICATE_MEDIA",
                baselineProbe = probe,
            ) to probe
        }

        val unique = validCandidates[0]
        val av = unique.avatarPx
        val md = unique.mediaPx
        val mLeft = md[0]
        val mTop = md[1]
        val mRight = md[2]
        val mBottom = md[3]
        val mW = mRight - mLeft + 1
        val mH = mBottom - mTop + 1

        val inputBarTopPx = when {
            detectedPixelInputBarTopPx != null -> detectedPixelInputBarTopPx
            ocrInputChromeTopPx != null -> {
                val btnTopLimit = max(mBottom + 2, ocrInputChromeTopPx - max(24, heightPx / 60))
                var btnTop = ocrInputChromeTopPx
                var by = ocrInputChromeTopPx
                while (by >= btnTopLimit) {
                    var hitCols = 0
                    for (i in 0 until 8) {
                        val px = fromNormX(180 + (640 * i) / 7)
                        if (!isCanvas(pixelReader(px, by))) hitCols++
                    }
                    if (hitCols >= 5) {
                        btnTop = by
                        by -= wsStepY
                    } else {
                        break
                    }
                }
                btnTop
            }
            else -> fromNormY(885)
        }
        val parserMeasuredInputTopNorm = if (hasInputBarStructure && inputBarTopPx > 0) {
            ((inputBarTopPx * 1000) / heightPx).coerceIn(780, 975)
        } else {
            null
        }
        val parserOcrInputTopNorm = WeChatChatBackfillVerifier.findOcrInputTopNormFromBlocks(blocks, parserMeasuredInputTopNorm)
        val credibleMaxBubbleNorm = WeChatChatBackfillVerifier.computeCredibleMaxMessageBottomNorm(
            measuredInputBarTopNorm = parserMeasuredInputTopNorm,
            ocrInputTopY = parserOcrInputTopNorm,
        )
        fun isInCrediblePostMediaParserBand(blk: OcrLineBlock): Boolean =
            blk.boundsNorm.size == 4 &&
                blk.boundsNorm[1] >= 148 &&
                blk.boundsNorm[3] <= credibleMaxBubbleNorm &&
                !WeChatChatBackfillVerifier.isNonMessageChromeForSampling(blk, credibleMaxBubbleNorm, parserMeasuredInputTopNorm)

        data class BelowMsgCoverInfo(
            val topPx: Int,
            val bottomPx: Int,
            val isLeftBubble: Boolean,
            val isCompleteContainer: Boolean,
            val ocrBlocks: List<OcrLineBlock>,
        )

        // Build tight evidence-backed exclusion rects ONLY for corroborated left/right bubbles (+ paired avatars)
        // or verified section-time bars below media. Arbitrary centered text rows are NOT skipped here.
        val coveredRects = ArrayList<IntArray>()
        val msgCoverInfos = ArrayList<BelowMsgCoverInfo>()
        val coveredMsgBlockSet = HashSet<OcrLineBlock>()
        val belowOcrBlocks = messageOcrBlocks.filter { it.boundsNorm[1] >= unique.mediaNorm[3] - 6 }
        val belowGroups = LinkedHashMap<String, MutableList<OcrLineBlock>>()
        for ((idx, blk) in belowOcrBlocks.withIndex()) {
            if (!WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(blk)) continue
            val key = if (blk.hasBubbleContainerProof && blk.bubbleId.isNotBlank()) {
                "bid:${blk.bubbleId}"
            } else {
                val matchedSplitKey = belowGroups.entries.firstOrNull { (k, existing) ->
                    k.startsWith("idx:") &&
                        existing.size == 1 &&
                        WeChatChatBackfillVerifier.isVerifiedSplitSectionTimeGroupForMediaBypass(existing[0], blk)
                }?.key
                matchedSplitKey ?: "idx:$idx"
            }
            belowGroups.getOrPut(key) { ArrayList() }.add(blk)
        }

        val avW = av[2] - av[0] + 1
        val avH = av[3] - av[1] + 1
        val minGapPx = max(6, widthPx / 120)
        val aStep = max(2, widthPx / 260)

        for (group in belowGroups.values) {
            var tLeft = Int.MAX_VALUE
            var tTop = Int.MAX_VALUE
            var tRight = Int.MIN_VALUE
            var tBottom = Int.MIN_VALUE
            var normLeft = Int.MAX_VALUE
            var normRight = Int.MIN_VALUE
            var containerNormLeft = Int.MAX_VALUE
            var containerNormRight = Int.MIN_VALUE
            var allHaveContainerBounds = group.isNotEmpty()
            var allTimeBar = true
            var groupProvenSide = -1
            for (blk in group) {
                val b = blk.boundsNorm
                normLeft = minOf(normLeft, b[0])
                normRight = maxOf(normRight, b[2])
                tLeft = minOf(tLeft, fromNormX(b[0]))
                tTop = minOf(tTop, fromNormY(b[1]))
                tRight = maxOf(tRight, fromNormX(b[2]))
                tBottom = maxOf(tBottom, fromNormY(b[3]))
                val cb = blk.bubbleBoundsNorm
                if (blk.hasBubbleContainerProof && cb != null && cb.size == 4) {
                    containerNormLeft = minOf(containerNormLeft, cb[0])
                    containerNormRight = maxOf(containerNormRight, cb[2])
                    allTimeBar = false
                    groupProvenSide = when {
                        blk.provenBubbleSide <= 0 -> 0
                        groupProvenSide == -1 -> blk.provenBubbleSide
                        groupProvenSide == blk.provenBubbleSide -> groupProvenSide
                        else -> 0
                    }
                } else {
                    allHaveContainerBounds = false
                    groupProvenSide = 0
                }
                val ml = b[0].coerceIn(0, 1000)
                val mr = 1000 - b[2].coerceIn(0, 1000)
                val cx = (b[0] + b[2]) / 2
                val isCentered = abs(ml - mr) <= 45 && cx in 310..690
                if (!isCentered) allTimeBar = false
            }
            if (tLeft > tRight || tTop > tBottom) continue

            val isSplitVerifiedTimeBarGroup = group.size == 2 &&
                !allHaveContainerBounds &&
                WeChatChatBackfillVerifier.isVerifiedSplitSectionTimeGroupForMediaBypass(group[0], group[1])
            if (allTimeBar || isSplitVerifiedTimeBarGroup) {
                if (group.all { isInCrediblePostMediaParserBand(it) } &&
                    (isSplitVerifiedTimeBarGroup ||
                        group.all { WeChatChatBackfillVerifier.isVerifiedSectionTimeTextForMediaBypass(it) })
                ) {
                    val r = intArrayOf(
                        max(0, tLeft - 4),
                        max(mBottom + 1, tTop - 4),
                        minOf(widthPx - 1, tRight + 4),
                        minOf(inputBarTopPx - 1, tBottom + 4),
                    )
                    coveredRects.add(r)
                    coveredMsgBlockSet.addAll(group)
                }
                continue
            }

            val ml = normLeft.coerceIn(0, 1000)
            val mr = 1000 - normRight.coerceIn(0, 1000)
            val hasProvenContainerSpan = allHaveContainerBounds && containerNormLeft <= containerNormRight
            val provenContainerSide = if (hasProvenContainerSpan) {
                WeChatChatBackfillVerifier.classifyBoxOrContainerSide(
                    bounds = intArrayOf(normLeft, 500, normRight, 520),
                    hasBubbleContainerProof = true,
                    bubbleBoundsNorm = intArrayOf(containerNormLeft, 490, containerNormRight, 530),
                    provenBubbleSide = groupProvenSide.coerceAtLeast(0),
                )
            } else {
                WeChatChatBackfillVerifier.ChatBubbleSide.AMBIGUOUS
            }
            val isLeftBubble = (ml <= 245 && mr >= ml + 45 && normRight <= 855) ||
                provenContainerSide == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
            val isRightBubble = (mr <= 245 && ml >= mr + 45 && normLeft >= 145) ||
                provenContainerSide == WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
            if (!isLeftBubble && !isRightBubble) continue

            // Determine bubble background color adjacent to text if drawn
            val cyMid = ((tTop + tBottom) / 2).coerceIn(0, heightPx - 1)
            val cxMid = ((tLeft + tRight) / 2).coerceIn(0, widthPx - 1)
            val bubbleProbes = listOf(
                pixelReader((tLeft - 6).coerceIn(0, widthPx - 1), cyMid),
                pixelReader((tRight + 6).coerceIn(0, widthPx - 1), cyMid),
                pixelReader(cxMid, (tTop - 4).coerceIn(0, heightPx - 1)),
                pixelReader(cxMid, (tBottom + 4).coerceIn(0, heightPx - 1)),
            ).filter { !isCanvas(it) }
            val bubbleRgb = bubbleProbes.firstOrNull { cand ->
                bubbleProbes.count { rgbDist(it, cand) <= 24 } >= 2
            }

            fun isPartOfBubble(px: Int, py: Int): Boolean {
                val c = pixelReader(px, py)
                if (isCanvas(c)) return false
                return bubbleRgb == null || rgbDist(c, bubbleRgb) <= 32
            }

            val maxPadX = if (bubbleRgb != null) max(28, widthPx / 16) else max(12, widthPx / 60)
            val maxPadY = if (bubbleRgb != null) max(28, heightPx / 30) else max(10, heightPx / 100)

            val searchLeftBound = if (bubbleRgb != null && hasProvenContainerSpan) {
                minOf(max(0, tLeft - maxPadX), max(0, fromNormX(containerNormLeft) - 8))
            } else {
                max(0, tLeft - maxPadX)
            }
            val searchRightBound = if (bubbleRgb != null && hasProvenContainerSpan) {
                maxOf(minOf(widthPx - 1, tRight + maxPadX), minOf(widthPx - 1, fromNormX(containerNormRight) + 8))
            } else {
                minOf(widthPx - 1, tRight + maxPadX)
            }
            var bubLeft = tLeft
            for (rx in tLeft downTo searchLeftBound) {
                var hits = 0
                for (i in 0 until 5) {
                    val py = tTop + ((tBottom - tTop) * i) / 4
                    if (isPartOfBubble(rx, py)) hits++
                }
                if (hits >= 2) bubLeft = rx else if (rx < tLeft - 2) break
            }
            var bubRight = tRight
            for (rx in tRight..searchRightBound) {
                var hits = 0
                for (i in 0 until 5) {
                    val py = tTop + ((tBottom - tTop) * i) / 4
                    if (isPartOfBubble(rx, py)) hits++
                }
                if (hits >= 2) bubRight = rx else if (rx > tRight + 2) break
            }
            var bubTop = tTop
            for (ry in tTop downTo max(mBottom + 2, tTop - maxPadY)) {
                var hits = 0
                for (i in 0 until 5) {
                    val px = bubLeft + ((bubRight - bubLeft) * i) / 4
                    if (isPartOfBubble(px, ry)) hits++
                }
                if (hits >= 2) bubTop = ry else if (ry < tTop - 2) break
            }
            var bubBottom = tBottom
            for (ry in tBottom..minOf(inputBarTopPx - 1, tBottom + maxPadY)) {
                var hits = 0
                for (i in 0 until 5) {
                    val px = bubLeft + ((bubRight - bubLeft) * i) / 4
                    if (isPartOfBubble(px, ry)) hits++
                }
                if (hits >= 2) bubBottom = ry else if (ry > tBottom + 2) break
            }

            coveredRects.add(
                intArrayOf(
                    max(0, bubLeft - 2),
                    max(mBottom + 1, bubTop - 2),
                    minOf(widthPx - 1, bubRight + 2),
                    minOf(inputBarTopPx - 1, bubBottom + 2),
                )
            )

            // Also cover ONLY a valid square avatar top-aligned with this corroborated bubble
            var pairedAvatarTop = bubTop
            var pairedAvatarBottom = bubBottom
            var pairedAvatarFound = false
            val axS = if (isLeftBubble) {
                max(2, av[0] - max(12, avW / 4))
            } else {
                max(bubRight + minGapPx, widthPx - av[2] - max(16, avW / 3))
            }
            val axE = if (isLeftBubble) {
                minOf(bubLeft - minGapPx, av[2] + max(12, avW / 4))
            } else {
                minOf(widthPx - 3, widthPx - av[0] + max(12, avW / 4))
            }
            val ayS = max(mBottom + 2, bubTop - max(14, avH / 3))
            val ayE = minOf(inputBarTopPx - 1, bubTop + avH + max(14, avH / 3))
            if (axE > axS + 12 && ayE > ayS + 12) {
                var cL = Int.MAX_VALUE
                var cR = Int.MIN_VALUE
                var cT = Int.MAX_VALUE
                var cB = Int.MIN_VALUE
                var ay2 = ayS
                while (ay2 <= ayE) {
                    var ax2 = axS
                    while (ax2 <= axE) {
                        if (!isCanvas(pixelReader(ax2, ay2))) {
                            cL = minOf(cL, ax2)
                            cR = maxOf(cR, ax2)
                            cT = minOf(cT, ay2)
                            cB = maxOf(cB, ay2)
                        }
                        ax2 += aStep
                    }
                    ay2 += aStep
                }
                if (cL <= cR && cT <= cB) {
                    val cw = cR - cL + 1
                    val ch = cB - cT + 1
                    val sizeOk = cw in (avW * 75) / 100..(avW * 125) / 100 + aStep * 2 &&
                        ch in (avH * 75) / 100..(avH * 125) / 100 + aStep * 2 &&
                        abs(cw - ch) <= max(8, (maxOf(cw, ch) * 24) / 100)
                    val alignedOk = abs(cT - bubTop) <= max(16, avH / 2)
                    val gapOk = if (isLeftBubble) {
                        bubLeft - cR >= minGapPx && colNonCanvasFraction((cR + bubLeft) / 2, cT, cB, 5) <= 0.2f
                    } else {
                        cL - bubRight >= minGapPx && colNonCanvasFraction((bubRight + cL) / 2, cT, cB, 5) <= 0.2f
                    }
                    if (sizeOk && alignedOk && gapOk) {
                        pairedAvatarFound = true
                        pairedAvatarTop = cT
                        pairedAvatarBottom = cB
                        coveredRects.add(
                            intArrayOf(
                                max(0, cL - aStep),
                                max(mBottom + 1, cT - aStep),
                                minOf(widthPx - 1, cR + aStep),
                                minOf(inputBarTopPx - 1, cB + aStep),
                            )
                        )
                    }
                }
            }
            val clipGuard = max(2, heightPx / 500)
            val allInCredibleParserBand = group.all { isInCrediblePostMediaParserBand(it) }
            val isCompleteContainer = bubbleRgb != null &&
                pairedAvatarFound &&
                allInCredibleParserBand &&
                bubBottom < inputBarTopPx - clipGuard &&
                pairedAvatarBottom < inputBarTopPx - clipGuard
            msgCoverInfos.add(
                BelowMsgCoverInfo(
                    topPx = minOf(bubTop, pairedAvatarTop),
                    bottomPx = maxOf(bubBottom, pairedAvatarBottom),
                    isLeftBubble = isLeftBubble,
                    isCompleteContainer = isCompleteContainer,
                    ocrBlocks = group.toList(),
                )
            )
            coveredMsgBlockSet.addAll(group)
        }

        // Dense local scan over [mBottom + 2 .. inputBarTopPx - 1] so narrow (e.g. 36px) stickers anywhere cannot pass
        val denseStepX = max(4, minOf(10, widthPx / 100))
        val denseStepY = max(4, minOf(9, heightPx / 260))
        val scanLeft = max(2, fromNormX(10))
        val scanRight = minOf(widthPx - 3, widthPx - 1 - fromNormX(10))
        fun isCoveredByRects(px: Int, py: Int, rects: List<IntArray>): Boolean =
            rects.any { r -> px in r[0]..r[2] && py in r[1]..r[3] }

        fun findFirstUncoveredHit(rects: List<IntArray>, startY: Int = mBottom + 2): Pair<Int, Int>? {
            var wy = startY
            var scanRowIdx = 0
            while (wy < inputBarTopPx) {
                if (scanRowIdx % 16 == 0 && isCancelled()) return -1 to -1
                scanRowIdx++
                var wx = scanLeft
                while (wx <= scanRight) {
                    if (!isCoveredByRects(wx, wy, rects) && !isCanvas(pixelReader(wx, wy))) {
                        var clusterHits = 1
                        val nx = minOf(scanRight, wx + max(2, denseStepX / 2))
                        val ny = minOf(inputBarTopPx - 1, wy + max(2, denseStepY / 2))
                        if (nx != wx && !isCoveredByRects(nx, wy, rects) && !isCanvas(pixelReader(nx, wy))) clusterHits++
                        if (ny != wy && !isCoveredByRects(wx, ny, rects) && !isCanvas(pixelReader(wx, ny))) clusterHits++
                        if (clusterHits >= 2) {
                            return wx to wy
                        }
                    }
                    wx += denseStepX
                }
                wy += denseStepY
            }
            return null
        }

        val firstHit = if (!hasInputBarStructure || inputBarTopPx <= mBottom + 2) null else findFirstUncoveredHit(coveredRects)
        if (firstHit != null && firstHit.first == -1) {
            return null to measProbe.copy(
                stage = MediaProbeStage.INPUT_BAR_MEASURE,
                reason = MediaProbeRejectReason.MEAS_CANCELLED,
            )
        }

        var trailingRowObs: TrailingHistoryRowObservation? = null
        var matchedTrailingOcrBlock: OcrLineBlock? = null
        var hasUnexplainedContentBelowMedia = !hasInputBarStructure || inputBarTopPx <= mBottom + 2
        var rejectReasonCode = when {
            !hasInputBarStructure -> "NO_INPUT_BAR"
            inputBarTopPx <= mBottom + 2 -> "NO_BOTTOM_WHITESPACE"
            else -> ""
        }
        var bottomWhitespacePx = (firstHit?.second ?: inputBarTopPx) - (mBottom + 1)

        if (firstHit != null && !hasUnexplainedContentBelowMedia) {
            fun tryValidateTrailingRow(hitX: Int, hitY: Int): Pair<TrailingHistoryRowObservation, OcrLineBlock>? {
                val minRowGapPx = max(8, (heightPx * 6) / 1000)
                if (hitY - (mBottom + 1) < minRowGapPx || hitY - (mBottom + 1) > max(160, (heightPx * 10) / 100)) {
                    rejectReasonCode = "TRAILING_MORPHOLOGY"
                    return null
                }
                val midScanLeft = fromNormX(120)
                val midScanRight = fromNormX(880)
                if (hitX !in midScanLeft..midScanRight) {
                    rejectReasonCode = "TRAILING_MORPHOLOGY"
                    return null
                }
                val fineX = max(1, minOf(2, widthPx / 540))
                val fineY = max(1, minOf(2, heightPx / 1200))
                val blankBreakRows = max(3, heightPx / 500)
                val maxSingleRowH = minOf(max(52, (heightPx * 24) / 1000), max(28, (avH * 65) / 100))
                val minSingleRowH = max(10, (heightPx * 5) / 1000)

                fun rowHitBounds(py: Int): Pair<Int, Int>? {
                    if (py <= mBottom + 1 || py >= inputBarTopPx) return null
                    var minX = Int.MAX_VALUE
                    var maxX = Int.MIN_VALUE
                    var px = midScanLeft
                    while (px <= midScanRight) {
                        if (!isCoveredByRects(px, py, coveredRects) && !isCanvas(pixelReader(px, py))) {
                            if (px < minX) minX = px
                            if (px > maxX) maxX = px
                        }
                        px += fineX
                    }
                    return if (minX <= maxX) minX to maxX else null
                }

                var rowT = hitY
                var rowB = hitY
                var rowL = Int.MAX_VALUE
                var rowR = Int.MIN_VALUE
                var blankCount = 0
                var py = hitY
                val upLimit = max(mBottom + 2, hitY - maxSingleRowH)
                while (py >= upLimit) {
                    val rb = rowHitBounds(py)
                    if (rb != null) {
                        rowT = py
                        rowL = minOf(rowL, rb.first)
                        rowR = maxOf(rowR, rb.second)
                        blankCount = 0
                    } else {
                        blankCount++
                        if (blankCount >= blankBreakRows) break
                    }
                    py -= fineY
                }
                blankCount = 0
                py = hitY + fineY
                val downLimit = minOf(inputBarTopPx - 1, rowT + maxSingleRowH + blankBreakRows * fineY + 8)
                while (py <= downLimit) {
                    val rb = rowHitBounds(py)
                    if (rb != null) {
                        rowB = py
                        rowL = minOf(rowL, rb.first)
                        rowR = maxOf(rowR, rb.second)
                        blankCount = 0
                    } else {
                        blankCount++
                        if (blankCount >= blankBreakRows) break
                    }
                    py += fineY
                }
                if (rowL > rowR) {
                    rejectReasonCode = "TRAILING_MORPHOLOGY"
                    return null
                }
                val rW = rowR - rowL + 1
                val rH = rowB - rowT + 1
                val minSingleRowW = max(48, (widthPx * 55) / 1000)
                val maxSingleRowW = (widthPx * 76) / 100
                if (rH !in minSingleRowH..maxSingleRowH || rW !in minSingleRowW..maxSingleRowW) {
                    rejectReasonCode = "TRAILING_MORPHOLOGY"
                    return null
                }
                val marginLeft = rowL
                val marginRight = (widthPx - 1) - rowR
                val cxNorm = toNormX((rowL + rowR) / 2)
                if (toNormX(rowL) < 135 || toNormX(rowR) > 865 || cxNorm !in 370..630 ||
                    abs(marginLeft - marginRight) > max(45, widthPx / 15)
                ) {
                    rejectReasonCode = "TRAILING_MORPHOLOGY"
                    return null
                }
                if (rowT - (mBottom + 1) < minRowGapPx) {
                    rejectReasonCode = "TRAILING_MORPHOLOGY"
                    return null
                }
                // Ensure clean left/right margins beside this row (rejects stickers/avatars sharing the same band)
                val sideBandTop = max(mBottom + 2, rowT - 6)
                val sideBandBot = minOf(inputBarTopPx - 1, rowB + 6)
                var sy2 = sideBandTop
                while (sy2 <= sideBandBot) {
                    var sx = scanLeft
                    while (sx < midScanLeft) {
                        if (!isCoveredByRects(sx, sy2, coveredRects) && !isCanvas(pixelReader(sx, sy2))) {
                            rejectReasonCode = "UNEXPLAINED_BELOW"
                            return null
                        }
                        sx += fineX * 2
                    }
                    sx = midScanRight + 1
                    while (sx <= scanRight) {
                        if (!isCoveredByRects(sx, sy2, coveredRects) && !isCanvas(pixelReader(sx, sy2))) {
                            rejectReasonCode = "UNEXPLAINED_BELOW"
                            return null
                        }
                        sx += fineX * 2
                    }
                    sy2 += fineY * 2
                }

                // Ensure NO other unexplained content exists anywhere between media and input bar
                val expandedRects = ArrayList<IntArray>(coveredRects.size + 1).apply {
                    addAll(coveredRects)
                    add(intArrayOf(max(0, rowL - 2), max(mBottom + 1, rowT - 2), minOf(widthPx - 1, rowR + 2), minOf(inputBarTopPx - 1, rowB + 2)))
                }
                val secondHit = findFirstUncoveredHit(expandedRects)
                if (secondHit != null) {
                    rejectReasonCode = "UNEXPLAINED_BELOW"
                    return null
                }

                // Any corroborated below-media message bubbles MUST lie strictly below the trailing row,
                // be left-aligned inbound bubbles, and possess complete bubble + avatar containers
                val minGapBelow = max(6, (heightPx * 5) / 1000)
                if (msgCoverInfos.any { !it.isLeftBubble || !it.isCompleteContainer || it.topPx < rowB + minGapBelow }) {
                    rejectReasonCode = "UNEXPLAINED_BELOW"
                    return null
                }
                val nextTopPx = msgCoverInfos.minOfOrNull { it.topPx } ?: inputBarTopPx
                if (nextTopPx - (rowB + 1) < minGapBelow) {
                    rejectReasonCode = "TRAILING_MORPHOLOGY"
                    return null
                }

                // Pixel appearance check:
                // 1) Original strict neutral muted gray (>=85% neutral non-canvas glyphs)
                // 2) Narrow dual-verified exception: muted gray prefix + single WeChat link blue-gray (#576b95 / AA) suffix
                fun isWeChatLinkBlueGrayRgb(c: Int): Boolean {
                    if (isNeutralRgb(c)) return false
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    if (b <= g || g < r - 2) return false
                    val bMinusG = b - g
                    val gMinusR = g - r
                    val bMinusR = b - r
                    if (bMinusG < 6 || gMinusR < (bMinusG / 4) - 4) return false
                    if (bMinusR !in 25..88) return false
                    if (b > 215 || bMinusR * 100 > max(1, b) * 58) return false
                    return true
                }

                var totalGrid = 0
                var canvasGrid = 0
                var nonCanvasGrid = 0
                var neutralNonCanvas = 0
                var linkBlueNonCanvas = 0
                var otherColoredNonCanvas = 0
                var lumaSum = 0L
                for (gy in 0 until 6) {
                    val pyGrid = rowT + ((rH * (10 + gy * 16)) / 100).coerceIn(0, rH - 1)
                    for (gx in 0 until 18) {
                        val pxGrid = rowL + ((rW * (3 + gx * 5)) / 100).coerceIn(0, rW - 1)
                        val c = pixelReader(pxGrid, pyGrid)
                        totalGrid++
                        if (isCanvas(c)) {
                            canvasGrid++
                        } else {
                            nonCanvasGrid++
                            when {
                                isNeutralRgb(c) -> neutralNonCanvas++
                                isWeChatLinkBlueGrayRgb(c) -> linkBlueNonCanvas++
                                else -> otherColoredNonCanvas++
                            }
                            lumaSum += rgbLuma(c)
                        }
                    }
                }
                if (nonCanvasGrid < 8 || canvasGrid * 100 < totalGrid * 18) {
                    rejectReasonCode = "TRAILING_MORPHOLOGY"
                    return null
                }

                var isDualToneLinkRow = false
                var splitNormX = -1
                val neutralOk = neutralNonCanvas * 100 >= nonCanvasGrid * 85
                if (!neutralOk) {
                    val basicCountsOk = neutralNonCanvas >= 6 &&
                        linkBlueNonCanvas >= 4 &&
                        otherColoredNonCanvas == 0 &&
                        (neutralNonCanvas + linkBlueNonCanvas) * 100 >= nonCanvasGrid * 94
                    if (!basicCountsOk) {
                        rejectReasonCode = "TRAILING_MORPHOLOGY"
                        return null
                    }
                    // Verify spatial left-gray-prefix -> single right-blue-gray-link-suffix order across 24 columns
                    val sweepCols = 24
                    val colTypes = IntArray(sweepCols) // 0=gap, 1=gray, 2=link
                    val colLinkHits = IntArray(sweepCols)
                    val colNonCanvasHits = IntArray(sweepCols)
                    var sweepOtherColored = 0
                    for (ci in 0 until sweepCols) {
                        val cx = rowL + ((rW * (2 + (ci * 96) / (sweepCols - 1))) / 100).coerceIn(0, rW - 1)
                        var cGray = 0
                        var cLink = 0
                        for (ry in 0 until 8) {
                            val py = rowT + ((rH * (10 + ry * 11)) / 100).coerceIn(0, rH - 1)
                            val pc = pixelReader(cx, py)
                            if (isCanvas(pc)) continue
                            when {
                                isNeutralRgb(pc) -> cGray++
                                isWeChatLinkBlueGrayRgb(pc) -> cLink++
                                else -> sweepOtherColored++
                            }
                        }
                        colLinkHits[ci] = cLink
                        colNonCanvasHits[ci] = cGray + cLink
                        colTypes[ci] = when {
                            cLink > 0 -> 2
                            cGray > 0 -> 1
                            else -> 0
                        }
                    }
                    if (sweepOtherColored > 0) {
                        rejectReasonCode = "TRAILING_MORPHOLOGY"
                        return null
                    }
                    val firstLinkCol = colTypes.indexOfFirst { it == 2 }
                    if (firstLinkCol !in 3 until (sweepCols - 3)) {
                        rejectReasonCode = "TRAILING_MORPHOLOGY"
                        return null
                    }
                    var leftGrayCols = 0
                    for (i in 0 until firstLinkCol) {
                        if (colTypes[i] == 1) leftGrayCols++
                    }
                    if (leftGrayCols < 3) {
                        rejectReasonCode = "TRAILING_MORPHOLOGY"
                        return null
                    }
                    var rightLinkCols = 0
                    var rightLinkHitSum = 0
                    var rightNonCanvasSum = 0
                    var consecGray = 0
                    var hasTrailingGrayRun = false
                    for (i in firstLinkCol until sweepCols) {
                        rightLinkHitSum += colLinkHits[i]
                        rightNonCanvasSum += colNonCanvasHits[i]
                        when (colTypes[i]) {
                            2 -> {
                                rightLinkCols++
                                consecGray = 0
                            }
                            1 -> {
                                consecGray++
                                if (consecGray >= 2 || colNonCanvasHits[i] >= 3) {
                                    hasTrailingGrayRun = true
                                    break
                                }
                            }
                            else -> Unit
                        }
                    }
                    if (hasTrailingGrayRun ||
                        rightLinkCols < 3 ||
                        rightNonCanvasSum <= 0 ||
                        rightLinkHitSum * 100 < rightNonCanvasSum * 35
                    ) {
                        rejectReasonCode = "TRAILING_MORPHOLOGY"
                        return null
                    }
                    // Verify the link-blue suffix renders actual glyph strokes with interior/inter-char canvas gaps
                    // (rejects solid #576b95 blocks covering the suffix while keeping real CJK/ASCII glyphs)
                    val denseStepX = max(1, rW / 180)
                    val denseStepY = max(1, rH / 16)
                    var linkMinX = Int.MAX_VALUE
                    var linkMaxX = Int.MIN_VALUE
                    var linkMinY = Int.MAX_VALUE
                    var linkMaxY = Int.MIN_VALUE
                    var pxScan = rowL
                    while (pxScan <= rowR) {
                        var pyScan = rowT
                        while (pyScan <= rowB) {
                            if (isWeChatLinkBlueGrayRgb(pixelReader(pxScan, pyScan))) {
                                if (pxScan < linkMinX) linkMinX = pxScan
                                if (pxScan > linkMaxX) linkMaxX = pxScan
                                if (pyScan < linkMinY) linkMinY = pyScan
                                if (pyScan > linkMaxY) linkMaxY = pyScan
                            }
                            pyScan += denseStepY
                        }
                        pxScan += denseStepX
                    }
                    if (linkMinX > linkMaxX || linkMinY > linkMaxY) {
                        rejectReasonCode = "TRAILING_MORPHOLOGY"
                        return null
                    }
                    val linkW = linkMaxX - linkMinX + 1
                    val linkH = linkMaxY - linkMinY + 1
                    if (linkW < max(16, rW / 7) || linkH < max(8, rH / 3)) {
                        rejectReasonCode = "TRAILING_MORPHOLOGY"
                        return null
                    }
                    val insetY = max(1, linkH / 6)
                    val coreTop = if (linkMinY + insetY <= linkMaxY - insetY) linkMinY + insetY else linkMinY
                    val coreBot = if (linkMinY + insetY <= linkMaxY - insetY) linkMaxY - insetY else linkMaxY
                    val sx = max(1, linkW / 120)
                    val sy = max(1, linkH / 16)
                    var suffixTotal = 0
                    var suffixCanvas = 0
                    var coreTotal = 0
                    var coreCanvas = 0
                    var colCount = 0
                    var openCols = 0
                    var gapCols = 0
                    var denseSolidCols = 0
                    val qTotal = IntArray(4)
                    val qCanvas = IntArray(4)
                    val qCoreTotal = IntArray(4)
                    val qCoreCanvas = IntArray(4)
                    var xCol = linkMinX
                    while (xCol <= linkMaxX) {
                        val q = (((xCol - linkMinX) * 4) / linkW).coerceIn(0, 3)
                        var colTotal = 0
                        var colCanvas = 0
                        var yRow = linkMinY
                        while (yRow <= linkMaxY) {
                            val isCv = isCanvas(pixelReader(xCol, yRow))
                            suffixTotal++
                            qTotal[q]++
                            colTotal++
                            if (isCv) {
                                suffixCanvas++
                                qCanvas[q]++
                                colCanvas++
                            }
                            if (yRow in coreTop..coreBot) {
                                coreTotal++
                                qCoreTotal[q]++
                                if (isCv) {
                                    coreCanvas++
                                    qCoreCanvas[q]++
                                }
                            }
                            yRow += sy
                        }
                        if (colTotal > 0) {
                            colCount++
                            if (colCanvas * 100 >= colTotal * 30) openCols++
                            if (colCanvas * 100 >= colTotal * 65) gapCols++
                            if (colCanvas * 100 <= colTotal * 12) denseSolidCols++
                        }
                        xCol += sx
                    }
                    val quartersHaveBg = (0 until 4).all { q ->
                        qTotal[q] > 0 && qCanvas[q] * 100 >= qTotal[q] * 18 &&
                            qCoreTotal[q] > 0 && qCoreCanvas[q] * 100 >= qCoreTotal[q] * 12
                    }
                    val suffixGlyphMorphologyOk =
                        suffixTotal > 0 &&
                            coreTotal > 0 &&
                            colCount >= 8 &&
                            suffixCanvas * 100 >= suffixTotal * 28 &&
                            coreCanvas * 100 >= coreTotal * 22 &&
                            quartersHaveBg &&
                            openCols * 100 >= colCount * 40 &&
                            gapCols >= 2 &&
                            gapCols * 100 >= colCount * 4 &&
                            denseSolidCols * 100 <= colCount * 45
                    if (!suffixGlyphMorphologyOk) {
                        rejectReasonCode = "TRAILING_MORPHOLOGY"
                        return null
                    }
                    isDualToneLinkRow = true
                    splitNormX = toNormX(rowL + (rW * firstLinkCol) / sweepCols)
                }

                val meanNonCanvasLuma = (lumaSum / nonCanvasGrid).toInt()
                val canvasLuma = rgbLuma(canvasRgb)
                val lumaContrast = abs(meanNonCanvasLuma - canvasLuma)
                val validGrayTone = when {
                    canvasLuma > 180 -> meanNonCanvasLuma in 50..(canvasLuma - 14)
                    canvasLuma < 80 -> meanNonCanvasLuma in (canvasLuma + 14)..210
                    else -> lumaContrast >= 14
                }
                if (!validGrayTone) {
                    rejectReasonCode = "TRAILING_MORPHOLOGY"
                    return null
                }

                // Strict OCR single-line corroboration (no OCR text -> conservatively reject!)
                val rowNorm = intArrayOf(toNormX(rowL), toNormY(rowT), toNormX(rowR + 1), toNormY(rowB + 1))
                val rowHNorm = max(1, rowNorm[3] - rowNorm[1])
                val rowWNorm = max(1, rowNorm[2] - rowNorm[0])
                val rowCyNorm = (rowNorm[1] + rowNorm[3]) / 2
                val matchingBlocks = messageOcrBlocks.filter { blk ->
                    val b = blk.boundsNorm
                    val ovY = minOf(b[3], rowNorm[3]) - maxOf(b[1], rowNorm[1])
                    val ovX = minOf(b[2], rowNorm[2]) - maxOf(b[0], rowNorm[0])
                    val bCy = (b[1] + b[3]) / 2
                    val bCx = (b[0] + b[2]) / 2
                    val minOvY = max(2, (minOf(b[3] - b[1], rowHNorm) * 40) / 100)
                    val minOvX = max(4, (minOf(b[2] - b[0], rowWNorm) * 35) / 100)
                    (ovY >= minOvY || abs(bCy - rowCyNorm) <= 10) &&
                        (ovX >= minOvX || bCx in (rowNorm[0] - 20)..(rowNorm[2] + 20))
                }
                if (matchingBlocks.isEmpty()) {
                    rejectReasonCode = "TRAILING_NO_TEXT"
                    return null
                }
                if (matchingBlocks.size != 1) {
                    rejectReasonCode = "TRAILING_MULTI_OR_AMBIGUOUS"
                    return null
                }
                val blk = matchingBlocks[0]
                val b = blk.boundsNorm
                val blkW = b[2] - b[0]
                val blkH = b[3] - b[1]
                val blkCx = (b[0] + b[2]) / 2
                if (blk.hasBubbleContainerProof ||
                    blkH > 32 ||
                    b[0] < 130 ||
                    b[2] > 870 ||
                    blkCx !in 360..640 ||
                    abs(b[0] - (1000 - b[2])) > 75 ||
                    abs(blkW - rowWNorm) > 110
                ) {
                    rejectReasonCode = "TRAILING_MULTI_OR_AMBIGUOUS"
                    return null
                }
                if (WeChatChatBackfillVerifier.isRiskSignalTextForMediaBypass(blk.text) ||
                    (blk.secondaryText.isNotEmpty() && WeChatChatBackfillVerifier.isRiskSignalTextForMediaBypass(blk.secondaryText))
                ) {
                    rejectReasonCode = "TRAILING_RISK_TEXT"
                    return null
                }
                var corroboratedTrailingText = WeChatChatBackfillVerifier.resolveCorroboratedTrailingImageHintText(
                    blk = blk,
                    exactRowProbe = null,
                )
                if (corroboratedTrailingText == null &&
                    trailingRowExactReader != null &&
                    !isCancelled() &&
                    WeChatChatBackfillVerifier.isEligibleForSecondPass(blk.confidence)
                ) {
                    val padX = max(4, rH / 3)
                    val padY = max(2, rH / 4)
                    val pL = (rowL - padX).coerceIn(0, widthPx - 1)
                    val pT = (rowT - padY).coerceAtLeast(mBottom + 1).coerceIn(0, heightPx - 1)
                    val pR = (rowR + 1 + padX).coerceIn(pL + 1, widthPx)
                    val pB = (rowB + 1 + padY).coerceAtMost(inputBarTopPx - 1).coerceIn(pT + 1, heightPx)
                    val probeNorm = intArrayOf(toNormX(pL), toNormY(pT), toNormX(pR), toNormY(pB))
                    val probeRes = if (probeNorm[2] > probeNorm[0] && probeNorm[3] > probeNorm[1]) {
                        trailingRowExactReader(probeNorm)
                    } else {
                        null
                    }
                    if (probeRes != null &&
                        probeRes.text.isNotEmpty() &&
                        WeChatChatBackfillVerifier.isRiskSignalTextForMediaBypass(probeRes.text)
                    ) {
                        rejectReasonCode = "TRAILING_RISK_TEXT"
                        return null
                    }
                    corroboratedTrailingText = WeChatChatBackfillVerifier.resolveCorroboratedTrailingImageHintText(
                        blk = blk,
                        exactRowProbe = probeRes,
                    )
                }
                if (corroboratedTrailingText == null) {
                    rejectReasonCode = "TRAILING_LOW_CONF"
                    return null
                }
                if (isDualToneLinkRow) {
                    if (!WeChatChatBackfillVerifier.isTrailingImageHintTextForMediaBoundary(blk.text) &&
                        !WeChatChatBackfillVerifier.isTrailingImageHintTextForMediaBoundary(corroboratedTrailingText)
                    ) {
                        rejectReasonCode = "TRAILING_MORPHOLOGY"
                        return null
                    }
                    if (b[0] > splitNormX - 25 ||
                        b[2] < splitNormX + 25 ||
                        abs(blkW - rowWNorm) > 65 ||
                        abs(b[0] - rowNorm[0]) > 35 ||
                        abs(b[2] - rowNorm[2]) > 35
                    ) {
                        rejectReasonCode = "TRAILING_MULTI_OR_AMBIGUOUS"
                        return null
                    }
                }

                // Sample compact local 8x3 cell-averaged RGB signature (in-memory only) before bitmap recycle
                val cellSamples = IntArray(24)
                var sIdx = 0
                for (cyCell in 0 until 3) {
                    val pyCell = rowT + ((rH * (18 + cyCell * 32)) / 100).coerceIn(0, rH - 1)
                    for (cxCell in 0 until 8) {
                        val pxCell = rowL + ((rW * (7 + cxCell * 12)) / 100).coerceIn(0, rW - 1)
                        var sumR = 0
                        var sumG = 0
                        var sumB = 0
                        var cnt = 0
                        for (dyPatch in -1..1) {
                            val syPatch = (pyCell + dyPatch).coerceIn(rowT, rowB)
                            for (dxPatch in -1..1) {
                                val sxPatch = (pxCell + dxPatch).coerceIn(rowL, rowR)
                                val pc = pixelReader(sxPatch, syPatch)
                                sumR += (pc shr 16) and 0xFF
                                sumG += (pc shr 8) and 0xFF
                                sumB += pc and 0xFF
                                cnt++
                            }
                        }
                        cellSamples[sIdx++] = (0xFF shl 24) or ((sumR / cnt) shl 16) or ((sumG / cnt) shl 8) or (sumB / cnt)
                    }
                }
                val obsTrailing = TrailingHistoryRowObservation(
                    boundsPx = intArrayOf(rowL, rowT, rowR, rowB),
                    boundsNorm = rowNorm,
                    textHash = WeChatChatBackfillVerifier.sha256TextForMediaBoundary(blk.text),
                    samples = cellSamples,
                    meanLumaDiffFromCanvas = lumaContrast,
                    strokeDensityPct = (nonCanvasGrid * 100) / totalGrid,
                    canonicalTextHash = WeChatChatBackfillVerifier.sha256CompactTextForMediaBoundary(corroboratedTrailingText),
                )
                return obsTrailing to blk
            }

            val validated = tryValidateTrailingRow(firstHit.first, firstHit.second)
            if (validated != null) {
                trailingRowObs = validated.first
                matchedTrailingOcrBlock = validated.second
                hasUnexplainedContentBelowMedia = false
                bottomWhitespacePx = validated.first.boundsPx[1] - (mBottom + 1)
            } else {
                hasUnexplainedContentBelowMedia = true
                if (rejectReasonCode.isEmpty()) rejectReasonCode = "UNEXPLAINED_BELOW"
            }
        } else if (!hasUnexplainedContentBelowMedia && msgCoverInfos.isNotEmpty()) {
            val minGapBelow = max(6, (heightPx * 5) / 1000)
            if (msgCoverInfos.any { !it.isLeftBubble || !it.isCompleteContainer || it.topPx < mBottom + 1 + minGapBelow }) {
                hasUnexplainedContentBelowMedia = true
                if (rejectReasonCode.isEmpty()) rejectReasonCode = "UNEXPLAINED_BELOW"
            }
        }

        val minWhitespacePx = max(8, (heightPx * 6) / 1000)
        val extraOcrBelowMedia = messageOcrBlocks.any { blk ->
            blk.boundsNorm[1] >= unique.mediaNorm[3] - 4 &&
                blk !== matchedTrailingOcrBlock &&
                blk !in coveredMsgBlockSet
        }
        val hasNeutralBottomWhitespace =
            hasInputBarStructure &&
                !hasUnexplainedContentBelowMedia &&
                bottomWhitespacePx >= minWhitespacePx &&
                !extraOcrBelowMedia
        if (rejectReasonCode.isEmpty()) {
            rejectReasonCode = when {
                hasNeutralBottomWhitespace -> "OK"
                extraOcrBelowMedia -> "OCR_BELOW_MEDIA"
                else -> "NO_BOTTOM_WHITESPACE"
            }
        }

        // Sample compact inner-edge & interior pixel signatures before Bitmap recycling
        val avSamples = IntArray(48)
        var avIdx = 0
        for (iy in 0 until 6) {
            val py = av[1] + ((avH * (15 + iy * 14)) / 100).coerceIn(0, avH - 1)
            for (ix in 0 until 6) {
                val px = av[0] + ((avW * (15 + ix * 14)) / 100).coerceIn(0, avW - 1)
                avSamples[avIdx++] = pixelReader(px, py)
            }
        }
        val avInX = max(3, minOf(8, avW / 10))
        val avInY = max(3, minOf(8, avH / 10))
        for (k in 0 until 3) {
            val frac = 25 + k * 25
            val hx = av[0] + (avW * frac) / 100
            val vy = av[1] + (avH * frac) / 100
            avSamples[avIdx++] = pixelReader(hx, (av[1] + avInY).coerceAtMost(av[3]))
            avSamples[avIdx++] = pixelReader(hx, (av[3] - avInY).coerceAtLeast(av[1]))
            avSamples[avIdx++] = pixelReader((av[0] + avInX).coerceAtMost(av[2]), vy)
            avSamples[avIdx++] = pixelReader((av[2] - avInX).coerceAtLeast(av[0]), vy)
        }

        val mdSamples = IntArray(80)
        var mdIdx = 0
        for (iy in 0 until 8) {
            val py = mTop + ((mH * (12 + iy * 10)) / 100).coerceIn(0, mH - 1)
            for (ix in 0 until 8) {
                val px = mLeft + ((mW * (12 + ix * 10)) / 100).coerceIn(0, mW - 1)
                mdSamples[mdIdx++] = pixelReader(px, py)
            }
        }
        val mdInX = max(3, minOf(10, mW / 18))
        val mdInY = max(3, minOf(10, mH / 18))
        for (k in 0 until 4) {
            val frac = 20 + k * 20
            val hx = mLeft + (mW * frac) / 100
            val vy = mTop + (mH * frac) / 100
            mdSamples[mdIdx++] = pixelReader(hx, (mTop + mdInY).coerceAtMost(mBottom))
            mdSamples[mdIdx++] = pixelReader(hx, (mBottom - mdInY).coerceAtLeast(mTop))
            mdSamples[mdIdx++] = pixelReader((mLeft + mdInX).coerceAtMost(mRight), vy)
            mdSamples[mdIdx++] = pixelReader((mRight - mdInX).coerceAtLeast(mLeft), vy)
        }

        val finalProbe = measProbe.copy(
            stage = if (hasNeutralBottomWhitespace) MediaProbeStage.NONE else MediaProbeStage.TRAILING_OR_BOTTOM,
            reason = if (hasNeutralBottomWhitespace) MediaProbeRejectReason.NONE else MediaProbeRejectReason.TRAILING_OR_BOTTOM,
            candidateBucket = MediaProbeCandidateBucket.VALID_1,
        )
        val ignoredAvatarOcrBlk = unique.avatarTextureOcrBlock
        return HistoryMediaBoundaryObservation(
            status = HistoryMediaBoundaryStatus.UNIQUE_COMPLETE,
            candidateCount = 1,
            frameWidthPx = widthPx,
            frameHeightPx = heightPx,
            avatarBoundsPx = av,
            mediaBoundsPx = md,
            avatarBoundsNorm = unique.avatarNorm,
            mediaBoundsNorm = unique.mediaNorm,
            hasNeutralBottomWhitespace = hasNeutralBottomWhitespace,
            bottomWhitespacePx = bottomWhitespacePx,
            avatarInnerSamples = avSamples,
            mediaInnerSamples = mdSamples,
            hasUnexplainedContentBelowMedia = hasUnexplainedContentBelowMedia,
            // History rejects right-side messages. Preserve that veto and separately identify
            // a single complete outgoing bubble only when the rest of the scan was empty.
            coveredSelfTopNorm = msgCoverInfos.singleOrNull()?.takeIf { info ->
                firstHit == null && hasInputBarStructure && !extraOcrBelowMedia &&
                    !info.isLeftBubble && info.isCompleteContainer &&
                    info.topPx >= mBottom + 1 + max(6, (heightPx * 5) / 1000) &&
                    info.bottomPx < inputBarTopPx && info.ocrBlocks.all { it.provenBubbleSide == 2 }
            }?.ocrBlocks?.minOfOrNull { it.boundsNorm[1] },
            hasInputBarStructure = hasInputBarStructure,
            inputBarTopPx = if (hasInputBarStructure) inputBarTopPx else 0,
            trailingRow = trailingRowObs,
            rejectReasonCode = rejectReasonCode,
            baselineProbe = finalProbe,
            ignoredAvatarTextureOcrBoundsNorm = ignoredAvatarOcrBlk?.boundsNorm?.copyOf(),
            ignoredAvatarTextureOcrTextHash = ignoredAvatarOcrBlk?.let {
                WeChatChatBackfillVerifier.sha256TextForMediaBoundary(it.text)
            } ?: "",
            avatarSilhouetteProof = unique.avatarSilhouetteProof,
        ) to finalProbe
    }
}
