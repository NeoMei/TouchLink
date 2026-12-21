package com.touchlink.android.wechat

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import com.touchlink.android.overlay.CaptureOverlayGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

/** Reusable short-lived Android 14+ single-app scoped capture session (Plan A from design #180). */
object ScopedMediaProjectionConsentHelper {
    const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    const val SYSTEM_APP_SELECTOR_ACTIVITY =
        "com.android.systemui.mediaprojection.appselector.MediaProjectionAppSelectorActivity"
    private const val SYSTEM_APP_SELECTOR_REL = ".mediaprojection.appselector.MediaProjectionAppSelectorActivity"
    const val MIN_SCOPED_API_LEVEL = Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    /** Builds user-choice consent Intent on API 34+ without ever falling back to default full-screen capture. */
    fun createUserChoiceConsentIntent(
        manager: MediaProjectionManager,
        apiLevel: Int = Build.VERSION.SDK_INT,
    ): Intent? = if (apiLevel < MIN_SCOPED_API_LEVEL) null else {
        manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
    }

    internal fun isSystemAppSelectorComponent(pkg: String?, activity: String?): Boolean {
        if (pkg?.trim() != SYSTEM_UI_PACKAGE) return false
        val act = activity?.trim().orEmpty()
        return act == SYSTEM_APP_SELECTOR_ACTIVITY || act == SYSTEM_APP_SELECTOR_REL
    }
}

/** Monotonic-elapsed-time consent prompt proof; timing fields live strictly in elapsedRealtime ms domain (never wall-clock epoch ms). */
data class ScopedConsentPromptEvidence(
    val promptSeq: Long, val flowId: String, val epoch: Long, val subscriptionId: String, val bindingVersion: Int?,
    val apiLevel: Int, val registeredElapsedMs: Long, val userChoiceConfigUsed: Boolean, val selectorObservedElapsedMs: Long,
    val selectorActivity: String, val selectorBackedOut: Boolean, val consentCompletedElapsedMs: Long, val consentResultOk: Boolean,
) {
    val consentDurationMs: Long
        get() = if (consentCompletedElapsedMs >= registeredElapsedMs) consentCompletedElapsedMs - registeredElapsedMs else -1L

    fun isValidForSession(config: ScopedOcrCaptureConfig): Boolean =
        apiLevel >= ScopedMediaProjectionConsentHelper.MIN_SCOPED_API_LEVEL &&
            userChoiceConfigUsed && !selectorBackedOut && consentResultOk &&
            selectorActivity == ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY &&
            registeredElapsedMs > 0L && selectorObservedElapsedMs >= registeredElapsedMs &&
            consentCompletedElapsedMs >= selectorObservedElapsedMs &&
            (consentCompletedElapsedMs - registeredElapsedMs) <= MAX_CONSENT_DURATION_MS &&
            flowId.isNotBlank() && flowId == config.flowId && epoch >= 0L && epoch == config.epoch &&
            subscriptionId.isNotBlank() && subscriptionId == config.subscriptionId.trim() &&
            (bindingVersion ?: -1) > 0 && bindingVersion == config.bindingVersion

    override fun toString(): String =
        "ScopedConsentPromptEvidence(seq=$promptSeq, flowId=$flowId, epoch=$epoch, sub=$subscriptionId, " +
            "ver=$bindingVersion, api=$apiLevel, userChoice=$userChoiceConfigUsed, durationMs=$consentDurationMs, backedOut=$selectorBackedOut, resultOk=$consentResultOk)"

    companion object {
        const val MAX_CONSENT_DURATION_MS = 60_000L
    }
}

/** Tracks whether the current consent prompt opened and completed the system single-app selector using monotonic elapsed ms. */
class ScopedConsentEvidenceTracker(private val clockMs: () -> Long = { SystemClock.elapsedRealtime() }) {
    private val lock = Any()
    private var seq = 0L; private var active = false; private var flowId = ""; private var epoch = -1L
    private var subscriptionId = ""; private var bindingVersion: Int? = null; private var apiLevel = 0
    private var registeredElapsedMs = -1L; private var lastEventElapsedMs = -1L; private var userChoiceConfigUsed = false
    private var selectorObservedElapsedMs = -1L; private var selectorActivity = ""; private var backedOut = false

    fun beginPrompt(
        flowId: String, epoch: Long, subscriptionId: String, bindingVersion: Int?,
        apiLevel: Int = Build.VERSION.SDK_INT, nowMs: Long = clockMs(),
    ): Long = synchronized(lock) {
        seq++
        active = apiLevel >= ScopedMediaProjectionConsentHelper.MIN_SCOPED_API_LEVEL &&
            flowId.isNotBlank() && epoch >= 0L && subscriptionId.isNotBlank() && (bindingVersion ?: -1) > 0 && nowMs > 0L
        this.flowId = flowId.trim(); this.epoch = epoch; this.subscriptionId = subscriptionId.trim()
        this.bindingVersion = bindingVersion; this.apiLevel = apiLevel; this.registeredElapsedMs = nowMs; this.lastEventElapsedMs = nowMs
        this.userChoiceConfigUsed = false; this.selectorObservedElapsedMs = -1L; this.selectorActivity = ""; this.backedOut = !active; seq
    }

    fun markUserChoiceConfigUsed(expectedSeq: Long? = null): Boolean = synchronized(lock) {
        if (!active || backedOut || (expectedSeq != null && expectedSeq != seq)) return@synchronized false
        userChoiceConfigUsed = true; true
    }

    fun onForegroundEvent(pkg: String?, activity: String?, windowTitle: String = "", nowMs: Long = clockMs()) = synchronized(lock) {
        if (!active || backedOut) return@synchronized
        if (nowMs < registeredElapsedMs || nowMs < lastEventElapsedMs || (nowMs - registeredElapsedMs) > ScopedConsentPromptEvidence.MAX_CONSENT_DURATION_MS) {
            backedOut = true; return@synchronized
        }
        lastEventElapsedMs = nowMs
        val cleanPkg = pkg?.trim().orEmpty(); val cleanAct = activity?.trim().orEmpty()
        if (ScopedMediaProjectionConsentHelper.isSystemAppSelectorComponent(cleanPkg, cleanAct)) {
            selectorObservedElapsedMs = nowMs; selectorActivity = ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY; return@synchronized
        }
        if (cleanPkg != ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE && cleanPkg != WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE) {
            backedOut = true; return@synchronized
        }
        if (cleanPkg == ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE &&
            WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(cleanAct, windowTitle)
        ) { backedOut = true; return@synchronized }
        if (selectorObservedElapsedMs > 0L && cleanPkg == ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE && cleanAct.contains("Permission", ignoreCase = true)) {
            selectorObservedElapsedMs = -1L; selectorActivity = ""; backedOut = true
        }
    }

    fun cancelOrBackOut() = synchronized(lock) { backedOut = true; active = false }

    fun completeConsentResult(resultCodeOk: Boolean, hasData: Boolean, expectedSeq: Long? = null, nowMs: Long = clockMs()): ScopedConsentPromptEvidence? = synchronized(lock) {
        if (expectedSeq != null && expectedSeq != seq) return@synchronized null
        val timingOk = nowMs >= registeredElapsedMs && nowMs >= lastEventElapsedMs &&
            nowMs >= selectorObservedElapsedMs && (nowMs - registeredElapsedMs) <= ScopedConsentPromptEvidence.MAX_CONSENT_DURATION_MS
        val evidence = if (active && !backedOut && resultCodeOk && hasData && userChoiceConfigUsed &&
            selectorObservedElapsedMs > 0L && selectorObservedElapsedMs >= registeredElapsedMs &&
            selectorActivity == ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY && timingOk
        ) ScopedConsentPromptEvidence(seq, flowId, epoch, subscriptionId, bindingVersion, apiLevel, registeredElapsedMs,
            userChoiceConfigUsed, selectorObservedElapsedMs, selectorActivity, false, nowMs, true) else null
        active = false; evidence
    }
}

data class ScopedOcrCaptureConfig(
    val flowId: String, val epoch: Long, val subscriptionId: String, val bindingVersion: Int?,
    val widthPx: Int, val heightPx: Int, val densityDpi: Int,
    val ttlMs: Long = DEFAULT_SESSION_TTL_MS, val captureTimeoutMs: Long = DEFAULT_CAPTURE_TIMEOUT_MS,
) {
    val boundedTtlMs: Long = ttlMs.coerceIn(MIN_SESSION_TTL_MS, MAX_SESSION_TTL_MS)
    companion object {
        const val MIN_SESSION_TTL_MS = 10_000L; const val DEFAULT_SESSION_TTL_MS = 120_000L
        const val MAX_SESSION_TTL_MS = 120_000L; const val DEFAULT_CAPTURE_TIMEOUT_MS = 3_500L
    }
}
data class ScopedCaptureStatusSnapshot(
    val active: Boolean, val revoked: Boolean, val closeReason: String, val remainingTtlMs: Long,
    val visibilityCallbackCount: Int, val currentContentVisible: Boolean, val resizeCallbackCount: Int,
    val captureCount: Int, val discardedStaleFrames: Int, val hasPositiveScopeProof: Boolean,
)
internal class ScopedDecodedFrame(val width: Int, val height: Int, val pixels: IntArray, val timestampNs: Long) {
    fun clearMemory() = pixels.fill(0)
}
internal data class ScopedFrameAcquisition(
    val frame: ScopedDecodedFrame?, val errorCode: String = "", val reasonZh: String = "",
    val availableFrames: Int = 0, val decodedFrames: Int = 0, val blankFrames: Int = 0,
    val decodeFailures: Int = 0, val discardedStaleFrames: Int = 0,
)
internal interface ScopedProjectionBackend {
    interface Callbacks {
        fun onCapturedContentVisibilityChanged(isVisible: Boolean); fun onCapturedContentResize(width: Int, height: Int); fun onStop()
    }
    suspend fun acquireOneFreshFrame(
        timeoutMs: Long, canAcceptFrames: () -> Boolean, minAcceptedFrameNs: () -> Long, shouldAbort: () -> String?,
    ): ScopedFrameAcquisition
    fun release()
}

internal class AndroidProjectionInitResources(
    val threadQuit: () -> Unit,
    val projectionStop: () -> Unit,
    val virtualDisplayRelease: () -> Unit,
)

internal fun <T> acquireProjectionWithLeakGuard(
    getManager: () -> MediaProjectionManager?,
    startWorkerThread: () -> Handler?,
    quitWorkerThread: () -> Unit,
    createSessionResources: (MediaProjectionManager, Handler) -> T,
): T {
    val mgr = try {
        getManager()
    } catch (t: Throwable) {
        quitWorkerThread(); throw t
    } ?: run {
        quitWorkerThread()
        throw LocalScreenOcrCapture.OcrCaptureException("MEDIA_PROJECTION_SERVICE_UNAVAILABLE", "系统投屏服务不可用")
    }
    val handler = try {
        startWorkerThread()
    } catch (t: Throwable) {
        quitWorkerThread(); throw t
    } ?: run {
        quitWorkerThread()
        throw LocalScreenOcrCapture.OcrCaptureException("MEDIA_PROJECTION_THREAD_UNAVAILABLE", "屏幕采集线程初始化失败")
    }
    return try {
        createSessionResources(mgr, handler)
    } catch (t: Throwable) {
        runCatching { quitWorkerThread() }; throw t
    }
}

private class AndroidScopedProjectionBackend(
    context: Context, resultCode: Int, projectionData: Intent,
    private val widthPx: Int, private val heightPx: Int, densityDpi: Int,
    private val monotonicClockMs: () -> Long,
    callbacks: ScopedProjectionBackend.Callbacks,
) : ScopedProjectionBackend {
    private val thread: HandlerThread
    private val handler: Handler
    private val projection: MediaProjection
    private val virtualDisplay: VirtualDisplay
    private val surfaceLock = Any()
    @Volatile private var released = false

    init {
        var workerThread: HandlerThread? = null
        val (builtThread, builtHandler, builtProj, builtVd) = acquireProjectionWithLeakGuard(
            getManager = { context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager },
            startWorkerThread = {
                HandlerThread("TouchLinkScopedOcr").also { it.start(); workerThread = it }.let { Handler(it.looper) }
            },
            quitWorkerThread = { runCatching { workerThread?.quitSafely() } },
            createSessionResources = { mgr, h ->
                val mp = mgr.getMediaProjection(resultCode, projectionData)
                    ?: throw LocalScreenOcrCapture.OcrCaptureException("MEDIA_PROJECTION_UNAVAILABLE", "单应用屏幕采集授权句柄获取失败，请重新授权")
                var vd: VirtualDisplay? = null
                try {
                    mp.registerCallback(object : MediaProjection.Callback() {
                        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) = callbacks.onCapturedContentVisibilityChanged(isVisible)
                        override fun onCapturedContentResize(width: Int, height: Int) = callbacks.onCapturedContentResize(width, height)
                        override fun onStop() = callbacks.onStop()
                    }, h)
                    vd = mp.createVirtualDisplay("TouchLinkScopedOcr", widthPx, heightPx, densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, h)
                    Array<Any>(4) { idx -> when (idx) { 0 -> workerThread!!; 1 -> h; 2 -> mp; else -> vd!! } }
                } catch (t: Throwable) {
                    runCatching { vd?.release() }; runCatching { mp.stop() }; throw t
                }
            },
        )
        thread = builtThread as HandlerThread; handler = builtHandler as Handler
        projection = builtProj as MediaProjection; virtualDisplay = builtVd as VirtualDisplay
    }

    private fun normalizeFrameTimestampNs(rawTsNs: Long, monoNowNs: Long): Long {
        if (rawTsNs <= 0L) return 0L
        val bootOffsetNs = (SystemClock.elapsedRealtimeNanos() - monoNowNs).coerceAtLeast(0L)
        return if (bootOffsetNs > 5_000_000_000L && rawTsNs > monoNowNs + bootOffsetNs / 2L) rawTsNs - bootOffsetNs else rawTsNs
    }

    override suspend fun acquireOneFreshFrame(
        timeoutMs: Long, canAcceptFrames: () -> Boolean, minAcceptedFrameNs: () -> Long, shouldAbort: () -> String?,
    ): ScopedFrameAcquisition {
        if (released) return ScopedFrameAcquisition(null, "SESSION_CLOSED", "单应用核验会话已关闭")
        val state = LocalScreenOcrCapture.SingleFrameCaptureState<ScopedDecodedFrame>()
        val avail = AtomicInteger(0); val decoded = AtomicInteger(0); val blank = AtomicInteger(0)
        val fail = AtomicInteger(0); val stale = AtomicInteger(0)
        fun out(frame: ScopedDecodedFrame? = null, err: String = "", msg: String = "") =
            ScopedFrameAcquisition(frame, err, msg, avail.get(), decoded.get(), blank.get(), fail.get(), stale.get())
        var reader: ImageReader? = null
        try {
            val imgReader = ImageReader.newInstance(widthPx, heightPx, PixelFormat.RGBA_8888, 2).also { reader = it }
            imgReader.setOnImageAvailableListener({ r ->
                state.withAcceptLock { canStore ->
                    if (!canStore) return@withAcceptLock
                    val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@withAcceptLock
                    var candidatePixels: IntArray? = null
                    try {
                        if (!canAcceptFrames()) { stale.incrementAndGet(); return@withAcceptLock }
                        val minNs = minAcceptedFrameNs()
                        val tsNs = normalizeFrameTimestampNs(runCatching { img.timestamp }.getOrDefault(0L), System.nanoTime())
                        if (tsNs <= 0L || tsNs <= minNs) { stale.incrementAndGet(); return@withAcceptLock }
                        avail.incrementAndGet()
                        val plane = img.planes.firstOrNull() ?: run { fail.incrementAndGet(); return@withAcceptLock }
                        val fW = if (img.width > 0) img.width else widthPx
                        val fH = if (img.height > 0) img.height else heightPx
                        val dec = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(plane.buffer, fW, fH, img.format, plane.pixelStride, plane.rowStride)
                        val px = dec.pixels
                        if (!dec.ok || px == null) { fail.incrementAndGet(); return@withAcceptLock }
                        candidatePixels = px; decoded.incrementAndGet()
                        if (LocalScreenOcrCapture.isNearlyBlackOrBlankPixels(px, fW, fH)) { blank.incrementAndGet(); return@withAcceptLock }
                        candidatePixels = null
                        state.tryStore(ScopedDecodedFrame(fW, fH, px, tsNs)) { it.clearMemory() }
                    } catch (_: Throwable) { fail.incrementAndGet() }
                    finally { candidatePixels?.fill(0); runCatching { img.close() } }
                }
            }, handler)
            synchronized(surfaceLock) { if (!released) virtualDisplay.setSurface(imgReader.surface) }
            val startMonoMs = monotonicClockMs(); val deadline = startMonoMs + timeoutMs
            while (!state.hasCaptured() && shouldAbort() == null) {
                val nowMono = monotonicClockMs()
                if (nowMono < startMonoMs || nowMono >= deadline) break
                delay(40L)
            }
            val captured = state.closeAndTake()
            shouldAbort()?.let { code -> captured?.clearMemory(); return out(err = code, msg = "单应用采集条件已失效($code)，已安全终止") }
            if (captured == null) {
                val (code, reason) = LocalScreenOcrCapture.classifyCaptureTimeoutOutcome(avail.get(), decoded.get(), blank.get(), fail.get(), false)
                return out(err = code, msg = reason)
            }
            return out(frame = captured)
        } finally {
            state.closeAndDiscard { it.clearMemory() }
            synchronized(surfaceLock) {
                runCatching { if (!released) virtualDisplay.setSurface(null) }
                state.withAcceptLock { runCatching { reader?.setOnImageAvailableListener(null, null) }; runCatching { reader?.close() } }
            }
        }
    }

    override fun release() {
        synchronized(surfaceLock) {
            if (released) return
            released = true
            runCatching { virtualDisplay.setSurface(null) }; runCatching { virtualDisplay.release() }
            runCatching { projection.stop() }; runCatching { thread.quitSafely() }
        }
    }
}

/** Explicit-trigger-only, monotonic-elapsed-time-bounded (<=120s) Android 14+ single-app OCR capture session. */
class ScopedOcrCaptureSession internal constructor(
    private val config: ScopedOcrCaptureConfig, private val promptEvidence: ScopedConsentPromptEvidence,
    private val isDeviceLocked: () -> Boolean, private val clockMs: () -> Long, private val nanoClock: () -> Long,
    backendFactory: (ScopedProjectionBackend.Callbacks) -> ScopedProjectionBackend,
    private val frameRecognizer: suspend (ScopedDecodedFrame, recheckMeId: Boolean) -> List<OcrLineBlock>,
) : AutoCloseable {
    private val lock = Any()
    private val startedElapsedMs: Long = clockMs()
    private val expiresElapsedMs: Long = startedElapsedMs + config.boundedTtlMs
    private var lastObservedElapsedMs: Long = startedElapsedMs
    private val inFlightCapture = AtomicBoolean(false); private val captureCount = AtomicInteger(0)
    private val discardedStaleFramesTotal = AtomicInteger(0); private val initialSize = AtomicInteger(0)
    private val lastActiveNano = AtomicLong(0L); private val expiryFuture = AtomicReference<ScheduledFuture<*>?>(null)
    @Volatile private var closed = false; @Volatile private var revoked = false; @Volatile private var closeReason = ""
    @Volatile private var visibilityCallbacks = 0; @Volatile private var resizeCallbacks = 0
    @Volatile private var hasBecomeVisible = false; @Volatile private var currentVisible = false
    @Volatile private var visibilityConfirmedAtNs = 0L
    @Volatile private var targetLost = false; @Volatile private var unexpectedResize = false
    private var backend: ScopedProjectionBackend? = null

    init {
        if (config.flowId.isBlank() || config.epoch < 0L || config.subscriptionId.isBlank() ||
            (config.bindingVersion ?: -1) <= 0 || config.widthPx <= 0 || config.heightPx <= 0 || startedElapsedMs <= 0L
        ) throw LocalScreenOcrCapture.OcrCaptureException("INVALID_SCOPED_CONFIG", "单应用核验会话配置无效")
        if (!promptEvidence.isValidForSession(config)) {
            throw LocalScreenOcrCapture.OcrCaptureException("SCOPE_CONSENT_EVIDENCE_MISSING", "未确认本次单应用系统选择器授权，拒绝建立核验会话")
        }
        if (isDeviceLocked()) throw LocalScreenOcrCapture.OcrCaptureException("SCREEN_LOCKED", "设备已锁屏或熄屏，已中止采集")
        var created: ScopedProjectionBackend? = null
        try {
            created = backendFactory(object : ScopedProjectionBackend.Callbacks {
                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    val toRelease = synchronized(lock) {
                        if (closed) return
                        visibilityCallbacks++; currentVisible = isVisible
                        if (isVisible) {
                            hasBecomeVisible = true
                            val visNs = nanoClock().coerceAtLeast(lastActiveNano.get())
                            lastActiveNano.updateAndGet { maxOf(it, visNs) }
                            visibilityConfirmedAtNs = maxOf(visibilityConfirmedAtNs, visNs)
                            null
                        } else if (hasBecomeVisible) {
                            targetLost = true; markClosedLocked("TARGET_CONTENT_LOST")
                        } else null
                    }
                    toRelease?.release()
                }
                override fun onCapturedContentResize(width: Int, height: Int) {
                    val toRelease = synchronized(lock) {
                        if (closed) return
                        resizeCallbacks++
                        val packed = ((width.coerceAtLeast(0) and 0xFFFF) shl 16) or (height.coerceAtLeast(0) and 0xFFFF)
                        val prev = initialSize.get()
                        if (width <= 0 || height <= 0 || (prev != 0 && prev != packed)) { unexpectedResize = true; markClosedLocked("UNEXPECTED_CONTENT_RESIZE") }
                        else { if (prev == 0) initialSize.compareAndSet(0, packed); null }
                    }
                    toRelease?.release()
                }
                override fun onStop() {
                    val toRelease = synchronized(lock) { revoked = true; markClosedLocked("PROJECTION_REVOKED") }
                    toRelease?.release()
                }
            })
            val releaseEarly = synchronized(lock) { if (closed) created else { backend = created; null } }
            if (releaseEarly != null) releaseEarly.release() else scheduleExpiryCheck(config.boundedTtlMs)
        } catch (t: Throwable) {
            val stale = synchronized(lock) { closed = true; expiryFuture.getAndSet(null)?.cancel(false); val b = backend; backend = null; b ?: created }
            runCatching { stale?.release() }; throw t
        }
    }

    private fun scheduleExpiryCheck(delayMs: Long) {
        if (closed) return
        val future = runCatching {
            EXPIRY_EXECUTOR.schedule({
                val (toRelease, remaining) = synchronized(lock) {
                    if (closed) return@schedule
                    val now = runCatching { clockMs() }.getOrElse { expiresElapsedMs }
                    if (now < startedElapsedMs || now < lastObservedElapsedMs) markClosedLocked("CLOCK_REGRESSION") to 0L
                    else if (now >= expiresElapsedMs) markClosedLocked("SESSION_EXPIRED") to 0L
                    else if (runCatching { isDeviceLocked() }.getOrDefault(true)) markClosedLocked("SCREEN_LOCKED") to 0L
                    else { lastObservedElapsedMs = now; null to (expiresElapsedMs - now) }
                }
                toRelease?.release()
                if (toRelease == null && remaining > 0L && !closed) scheduleExpiryCheck(remaining)
            }, delayMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        }.getOrNull() ?: return
        expiryFuture.getAndSet(future)?.cancel(false)
        if (closed) expiryFuture.getAndSet(null)?.cancel(false)
    }

    fun isActive(): Boolean {
        val (err, toRelease) = synchronized(lock) { abortCodeLocked() }
        toRelease?.release()
        return err == null
    }
    fun hasPositiveScopeProof(): Boolean = synchronized(lock) {
        !closed && !revoked && !targetLost && !unexpectedResize && promptEvidence.isValidForSession(config) && visibilityCallbacks > 0 && currentVisible
    }
    fun onDeviceScreenLocked() = close("SCREEN_LOCKED")
    fun onTargetLost() { val b = synchronized(lock) { targetLost = true; markClosedLocked("TARGET_CONTENT_LOST") }; b?.release() }
    fun onSessionContextChanged(flowId: String, epoch: Long, subscriptionId: String, bindingVersion: Int?) {
        if (flowId != config.flowId || epoch != config.epoch || subscriptionId.trim() != config.subscriptionId.trim() || bindingVersion != config.bindingVersion) {
            close("SESSION_CONTEXT_CHANGED")
        }
    }
    fun statusSnapshot(): ScopedCaptureStatusSnapshot {
        val (snap, toRelease) = synchronized(lock) {
            val (err, rel) = abortCodeLocked()
            val activeNow = err == null
            val remaining = if (activeNow) (expiresElapsedMs - lastObservedElapsedMs).coerceAtLeast(0L) else 0L
            val positiveProof = activeNow && promptEvidence.isValidForSession(config) && visibilityCallbacks > 0 && currentVisible
            ScopedCaptureStatusSnapshot(
                activeNow, revoked, closeReason, remaining, visibilityCallbacks,
                currentVisible, resizeCallbacks, captureCount.get(), discardedStaleFramesTotal.get(), positiveProof,
            ) to rel
        }
        toRelease?.release()
        return snap
    }

    suspend fun captureAndRecognizeStep(
        beforeCaptureCheck: (() -> Unit)? = null, afterCaptureCheck: (() -> Unit)? = null,
        overlayGate: CaptureOverlayGate? = null, recheckMeId: Boolean = false,
    ): List<OcrLineBlock> {
        currentCoroutineContext().ensureActive()
        // Before attach: require selector consent & active session; visibility may arrive only after temporary surface attach on real devices.
        requireAttachPermitted("单应用范围核验未就绪")
        if (!inFlightCapture.compareAndSet(false, true)) throw LocalScreenOcrCapture.OcrCaptureException("CAPTURE_CONCURRENT_REJECTED", "上一帧识字尚未结束")
        var acquired: ScopedDecodedFrame? = null
        try {
            suspend fun captureBlock(): ScopedFrameAcquisition {
                requireAttachPermitted("单应用状态失效")
                beforeCaptureCheck?.invoke()
                val (triggerNs, activeBackend, fallbackReason) = synchronized(lock) {
                    val t = nanoClock().coerceAtLeast(lastActiveNano.get() + 1L)
                    lastActiveNano.set(t)
                    Triple(t, backend, closeReason.ifBlank { "SESSION_CLOSED" })
                }
                return activeBackend?.acquireOneFreshFrame(
                    timeoutMs = config.captureTimeoutMs,
                    canAcceptFrames = { synchronized(lock) { !closed && !revoked && !targetLost && !unexpectedResize && visibilityCallbacks > 0 && currentVisible } },
                    minAcceptedFrameNs = { synchronized(lock) { maxOf(triggerNs, visibilityConfirmedAtNs) } },
                    shouldAbort = { checkAbortAndRelease() },
                ) ?: ScopedFrameAcquisition(null, fallbackReason, "单应用核验会话已关闭")
            }
            val acq = overlayGate?.withOverlayTemporarilyHidden { captureBlock() } ?: captureBlock()
            discardedStaleFramesTotal.addAndGet(acq.discardedStaleFrames)
            acquired = acq.frame
            if (acquired == null) {
                val (scopeErr, toRelease) = synchronized(lock) {
                    val (aErr, rel) = abortCodeLocked()
                    val err = aErr ?: if (visibilityCallbacks <= 0) "SCOPE_VISIBILITY_FEEDBACK_MISSING"
                    else if (!currentVisible) "TARGET_CONTENT_NOT_VISIBLE" else null
                    err to rel
                }
                toRelease?.release()
                val err = scopeErr ?: acq.errorCode.ifBlank { "OCR_NO_FRAME" }
                LocalScreenOcrCapture.logSafeCaptureTelemetry(err, acq.availableFrames, acq.decodedFrames, acq.blankFrames, acq.decodeFailures, revoked)
                throw LocalScreenOcrCapture.OcrCaptureException(err, acq.reasonZh.ifBlank { "未确认单应用可见或未取得有效微信帧($err)" })
            }
            requirePositiveVisibilityState("取帧后未确认单应用可见")
            afterCaptureCheck?.invoke(); currentCoroutineContext().ensureActive()
            val frameForOcr = acquired; acquired = null
            val blocks = try { frameRecognizer(frameForOcr, recheckMeId) } finally { frameForOcr.clearMemory() }
            requirePositiveVisibilityState("识别完成前会话已失效"); afterCaptureCheck?.invoke(); currentCoroutineContext().ensureActive()
            captureCount.incrementAndGet()
            LocalScreenOcrCapture.logSafeCaptureTelemetry("SCOPED_OCR_OK", acq.availableFrames, acq.decodedFrames, acq.blankFrames, acq.decodeFailures, revoked)
            return blocks
        } catch (ce: CancellationException) { acquired?.clearMemory(); throw ce }
        finally { acquired?.clearMemory(); inFlightCapture.set(false) }
    }

    private fun requireAttachPermitted(prefix: String) {
        val (err, toRelease) = synchronized(lock) {
            val (aErr, rel) = abortCodeLocked()
            (aErr ?: if (!promptEvidence.isValidForSession(config)) "SCOPE_APP_SELECTOR_MISSING" else null) to rel
        }
        toRelease?.release(); if (err != null) throw LocalScreenOcrCapture.OcrCaptureException(err, "$prefix($err)")
    }
    private fun requirePositiveVisibilityState(prefix: String) {
        val (err, toRelease) = synchronized(lock) { preflightErrorLocked() }
        toRelease?.release(); if (err != null) throw LocalScreenOcrCapture.OcrCaptureException(err, "$prefix($err)")
    }
    private fun checkAbortAndRelease(): String? {
        val (err, toRelease) = synchronized(lock) { abortCodeLocked() }
        toRelease?.release(); return err
    }
    private fun preflightErrorLocked(): Pair<String?, ScopedProjectionBackend?> {
        val (abortErr, toRelease) = abortCodeLocked()
        if (abortErr != null) return abortErr to toRelease
        if (!promptEvidence.isValidForSession(config)) return "SCOPE_APP_SELECTOR_MISSING" to null
        if (visibilityCallbacks <= 0) return "SCOPE_VISIBILITY_FEEDBACK_MISSING" to null
        if (!currentVisible) return "TARGET_CONTENT_NOT_VISIBLE" to null
        return null to null
    }
    private fun abortCodeLocked(): Pair<String?, ScopedProjectionBackend?> {
        if (revoked) return "PROJECTION_REVOKED" to markClosedLocked("PROJECTION_REVOKED")
        if (closed) return closeReason.ifBlank { "SESSION_CLOSED" } to null
        if (targetLost) return "TARGET_CONTENT_LOST" to markClosedLocked("TARGET_CONTENT_LOST")
        if (unexpectedResize) return "UNEXPECTED_CONTENT_RESIZE" to markClosedLocked("UNEXPECTED_CONTENT_RESIZE")
        val nowMs = runCatching { clockMs() }.getOrElse { expiresElapsedMs }
        if (nowMs < startedElapsedMs || nowMs < lastObservedElapsedMs) return "CLOCK_REGRESSION" to markClosedLocked("CLOCK_REGRESSION")
        if (nowMs >= expiresElapsedMs) return "SESSION_EXPIRED" to markClosedLocked("SESSION_EXPIRED")
        if (runCatching { isDeviceLocked() }.getOrDefault(true)) return "SCREEN_LOCKED" to markClosedLocked("SCREEN_LOCKED")
        lastObservedElapsedMs = nowMs
        return null to null
    }

    fun close(reasonCode: String = "SESSION_CLOSED") {
        val toRelease = synchronized(lock) { markClosedLocked(reasonCode) }; toRelease?.release()
    }
    override fun close() = close("SESSION_CLOSED")
    private fun markClosedLocked(reasonCode: String): ScopedProjectionBackend? {
        if (closeReason.isBlank()) closeReason = reasonCode.ifBlank { "SESSION_CLOSED" }
        if (closed) return null
        closed = true; expiryFuture.getAndSet(null)?.cancel(false)
        return backend.also { backend = null }
    }

    companion object {
        private val EXPIRY_EXECUTOR = ScheduledThreadPoolExecutor(1) { r ->
            Thread(r, "TouchLinkScopedExpiry").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        fun createAndroidSession(
            context: Context, resultCode: Int, projectionData: Intent,
            config: ScopedOcrCaptureConfig, promptEvidence: ScopedConsentPromptEvidence, isDeviceLocked: () -> Boolean,
        ): ScopedOcrCaptureSession {
            if (resultCode != Activity.RESULT_OK) throw LocalScreenOcrCapture.OcrCaptureException("OCR_CONSENT_CANCELLED", "未获得有效系统授权结果")
            val appCtx = context.applicationContext ?: context
            val dm = DisplayMetrics().also {
                @Suppress("DEPRECATION")
                (appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(it)
            }
            val resolved = config.copy(
                widthPx = if (config.widthPx > 0) config.widthPx else max(360, dm.widthPixels),
                heightPx = if (config.heightPx > 0) config.heightPx else max(640, dm.heightPixels),
                densityDpi = if (config.densityDpi > 0) config.densityDpi else max(160, dm.densityDpi),
            )
            return ScopedOcrCaptureSession(
                config = resolved, promptEvidence = promptEvidence, isDeviceLocked = isDeviceLocked,
                clockMs = { SystemClock.elapsedRealtime() }, nanoClock = { System.nanoTime() },
                backendFactory = {
                    AndroidScopedProjectionBackend(appCtx, resultCode, projectionData, resolved.widthPx, resolved.heightPx, resolved.densityDpi, { SystemClock.elapsedRealtime() }, it)
                },
                frameRecognizer = { frame, recheckMeId ->
                    val bmp = Bitmap.createBitmap(frame.pixels, frame.width, frame.height, Bitmap.Config.ARGB_8888)
                    frame.clearMemory()
                    LocalScreenOcrCapture.recognizeOnDevice(bmp, frame.width, frame.height, appCtx, recheckMeId)
                },
            )
        }
    }
}
