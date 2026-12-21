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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/** Reusable short-lived Android 14+ single-app scoped capture session (Plan A from design #180). */
object ScopedMediaProjectionConsentHelper {
    const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    const val SYSTEM_APP_SELECTOR_ACTIVITY =
        "com.android.systemui.mediaprojection.appselector.MediaProjectionAppSelectorActivity"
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
        return act == SYSTEM_APP_SELECTOR_ACTIVITY ||
            act == ".mediaprojection.appselector.MediaProjectionAppSelectorActivity" ||
            act.endsWith(".MediaProjectionAppSelectorActivity")
    }
}

data class ScopedConsentPromptEvidence(
    val promptSeq: Long, val flowId: String, val epoch: Long, val subscriptionId: String, val bindingVersion: Int?,
    val apiLevel: Int, val registeredAtMs: Long, val userChoiceConfigUsed: Boolean, val selectorObservedAtMs: Long,
    val selectorActivity: String, val selectorBackedOut: Boolean, val consentCompletedAtMs: Long, val consentResultOk: Boolean,
) {
    fun isValidForSession(config: ScopedOcrCaptureConfig): Boolean =
        apiLevel >= ScopedMediaProjectionConsentHelper.MIN_SCOPED_API_LEVEL &&
            userChoiceConfigUsed && !selectorBackedOut && consentResultOk &&
            selectorActivity == ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY &&
            registeredAtMs > 0L && selectorObservedAtMs >= registeredAtMs && consentCompletedAtMs >= selectorObservedAtMs &&
            flowId.isNotBlank() && flowId == config.flowId && epoch >= 0L && epoch == config.epoch &&
            subscriptionId.isNotBlank() && subscriptionId == config.subscriptionId.trim() &&
            (bindingVersion ?: -1) > 0 && bindingVersion == config.bindingVersion

    override fun toString(): String =
        "ScopedConsentPromptEvidence(seq=$promptSeq, flowId=$flowId, epoch=$epoch, sub=$subscriptionId, " +
            "ver=$bindingVersion, api=$apiLevel, userChoice=$userChoiceConfigUsed, selectorAt=$selectorObservedAtMs, backedOut=$selectorBackedOut, resultOk=$consentResultOk)"
}

/** Tracks whether the current consent prompt opened and completed the system single-app selector without backing out. */
class ScopedConsentEvidenceTracker(private val clockMs: () -> Long = { System.currentTimeMillis() }) {
    private val lock = Any()
    private var seq = 0L; private var active = false; private var flowId = ""; private var epoch = -1L
    private var subscriptionId = ""; private var bindingVersion: Int? = null; private var apiLevel = 0
    private var registeredAtMs = -1L; private var userChoiceConfigUsed = false
    private var selectorObservedAtMs = -1L; private var selectorActivity = ""; private var backedOut = false

    fun beginPrompt(
        flowId: String, epoch: Long, subscriptionId: String, bindingVersion: Int?,
        apiLevel: Int = Build.VERSION.SDK_INT, nowMs: Long = clockMs(),
    ): Long = synchronized(lock) {
        seq++
        active = apiLevel >= ScopedMediaProjectionConsentHelper.MIN_SCOPED_API_LEVEL &&
            flowId.isNotBlank() && epoch >= 0L && subscriptionId.isNotBlank() && (bindingVersion ?: -1) > 0 && nowMs > 0L
        this.flowId = flowId.trim(); this.epoch = epoch; this.subscriptionId = subscriptionId.trim()
        this.bindingVersion = bindingVersion; this.apiLevel = apiLevel; this.registeredAtMs = nowMs
        this.userChoiceConfigUsed = false; this.selectorObservedAtMs = -1L; this.selectorActivity = ""; this.backedOut = !active; seq
    }

    fun markUserChoiceConfigUsed(expectedSeq: Long? = null): Boolean = synchronized(lock) {
        if (!active || backedOut || (expectedSeq != null && expectedSeq != seq)) return@synchronized false
        userChoiceConfigUsed = true; true
    }

    fun onForegroundEvent(pkg: String?, activity: String?, windowTitle: String = "", nowMs: Long = clockMs()) = synchronized(lock) {
        if (!active || backedOut) return@synchronized
        if (nowMs < registeredAtMs) { backedOut = true; return@synchronized }
        val cleanPkg = pkg?.trim().orEmpty(); val cleanAct = activity?.trim().orEmpty()
        if (ScopedMediaProjectionConsentHelper.isSystemAppSelectorComponent(cleanPkg, cleanAct)) {
            selectorObservedAtMs = nowMs; selectorActivity = ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY; return@synchronized
        }
        if (cleanPkg == ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE &&
            WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(cleanAct, windowTitle)
        ) { backedOut = true; return@synchronized }
        if (selectorObservedAtMs > 0L && cleanPkg == ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE && cleanAct.contains("Permission", ignoreCase = true)) {
            selectorObservedAtMs = -1L; selectorActivity = ""; return@synchronized
        }
        if (selectorObservedAtMs > 0L && cleanPkg.isNotEmpty() &&
            cleanPkg != ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE && cleanPkg != WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE
        ) backedOut = true
    }
    fun cancelOrBackOut() = synchronized(lock) { backedOut = true; active = false }
    fun completeConsentResult(resultCodeOk: Boolean, hasData: Boolean, expectedSeq: Long? = null, nowMs: Long = clockMs()): ScopedConsentPromptEvidence? = synchronized(lock) {
        if (expectedSeq != null && expectedSeq != seq) return@synchronized null
        val evidence = if (active && !backedOut && resultCodeOk && hasData && userChoiceConfigUsed &&
            selectorObservedAtMs > 0L && selectorObservedAtMs >= registeredAtMs &&
            selectorActivity == ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY && nowMs >= selectorObservedAtMs
        ) ScopedConsentPromptEvidence(seq, flowId, epoch, subscriptionId, bindingVersion, apiLevel, registeredAtMs,
            userChoiceConfigUsed, selectorObservedAtMs, selectorActivity, false, nowMs, true) else null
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
    val active: Boolean, val revoked: Boolean, val closeReason: String, val expiresAtMs: Long,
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
    suspend fun acquireOneFreshFrame(timeoutMs: Long, minFrameTimestampNs: Long, shouldAbort: () -> String?): ScopedFrameAcquisition
    fun release()
}

private class AndroidScopedProjectionBackend(
    context: Context, resultCode: Int, projectionData: Intent,
    private val widthPx: Int, private val heightPx: Int, densityDpi: Int,
    callbacks: ScopedProjectionBackend.Callbacks,
) : ScopedProjectionBackend {
    private val thread = HandlerThread("TouchLinkScopedOcr").apply { start() }
    private val handler = Handler(thread.looper)
    private val projection: MediaProjection
    private val virtualDisplay: VirtualDisplay
    private val surfaceLock = Any()
    @Volatile private var released = false

    init {
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mgr.getMediaProjection(resultCode, projectionData) ?: run {
            thread.quitSafely()
            throw LocalScreenOcrCapture.OcrCaptureException("MEDIA_PROJECTION_UNAVAILABLE", "单应用屏幕采集授权句柄获取失败，请重新授权")
        }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) = callbacks.onCapturedContentVisibilityChanged(isVisible)
            override fun onCapturedContentResize(width: Int, height: Int) = callbacks.onCapturedContentResize(width, height)
            override fun onStop() = callbacks.onStop()
        }, handler)
        // Created ONCE per session with null surface: zero idle background capture.
        virtualDisplay = mp.createVirtualDisplay("TouchLinkScopedOcr", widthPx, heightPx, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, handler)
    }

    override suspend fun acquireOneFreshFrame(timeoutMs: Long, minFrameTimestampNs: Long, shouldAbort: () -> String?): ScopedFrameAcquisition {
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
                state.withAcceptLock { canAccept ->
                    if (!canAccept) return@withAcceptLock
                    val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@withAcceptLock
                    try {
                        val tsNs = runCatching { img.timestamp }.getOrDefault(0L)
                        if (tsNs > 0L && tsNs < minFrameTimestampNs) { stale.incrementAndGet(); return@withAcceptLock }
                        avail.incrementAndGet()
                        val plane = img.planes.firstOrNull() ?: run { fail.incrementAndGet(); return@withAcceptLock }
                        val fW = if (img.width > 0) img.width else widthPx
                        val fH = if (img.height > 0) img.height else heightPx
                        val dec = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(plane.buffer, fW, fH, img.format, plane.pixelStride, plane.rowStride)
                        val px = dec.pixels
                        if (!dec.ok || px == null) { fail.incrementAndGet(); return@withAcceptLock }
                        decoded.incrementAndGet()
                        if (LocalScreenOcrCapture.isNearlyBlackOrBlankPixels(px, fW, fH)) { px.fill(0); blank.incrementAndGet(); return@withAcceptLock }
                        state.tryStore(ScopedDecodedFrame(fW, fH, px, tsNs)) { it.clearMemory() }
                    } finally { runCatching { img.close() } }
                }
            }, handler)
            synchronized(surfaceLock) { if (!released) virtualDisplay.setSurface(imgReader.surface) }
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!state.hasCaptured() && shouldAbort() == null && System.currentTimeMillis() < deadline) delay(40L)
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
            runCatching { virtualDisplay.setSurface(null) }
            runCatching { virtualDisplay.release() }
            runCatching { projection.stop() }
            runCatching { thread.quitSafely() }
        }
    }
}

/** Explicit-trigger-only, 120s-bounded Android 14+ single-app OCR capture session. */
class ScopedOcrCaptureSession internal constructor(
    private val config: ScopedOcrCaptureConfig, private val promptEvidence: ScopedConsentPromptEvidence,
    private val isDeviceLocked: () -> Boolean, private val clockMs: () -> Long, private val nanoClock: () -> Long,
    backendFactory: (ScopedProjectionBackend.Callbacks) -> ScopedProjectionBackend,
    private val frameRecognizer: suspend (ScopedDecodedFrame, recheckMeId: Boolean) -> List<OcrLineBlock>,
) : AutoCloseable {
    private val lock = Any()
    private val startedAtMs: Long = clockMs()
    private val expiresAtMs: Long = startedAtMs + config.boundedTtlMs
    private val inFlightCapture = AtomicBoolean(false); private val captureCount = AtomicInteger(0)
    private val discardedStaleFramesTotal = AtomicInteger(0); private val initialSize = AtomicInteger(0)
    private val lastActiveNano = AtomicLong(0L)
    @Volatile private var closed = false; @Volatile private var revoked = false; @Volatile private var closeReason = ""
    @Volatile private var visibilityCallbacks = 0; @Volatile private var resizeCallbacks = 0
    @Volatile private var hasBecomeVisible = false; @Volatile private var currentVisible = false
    @Volatile private var targetLost = false; @Volatile private var unexpectedResize = false
    private val backend: ScopedProjectionBackend

    init {
        if (config.flowId.isBlank() || config.epoch < 0L || config.subscriptionId.isBlank() ||
            (config.bindingVersion ?: -1) <= 0 || config.widthPx <= 0 || config.heightPx <= 0
        ) throw LocalScreenOcrCapture.OcrCaptureException("INVALID_SCOPED_CONFIG", "单应用核验会话配置无效")
        if (!promptEvidence.isValidForSession(config)) {
            throw LocalScreenOcrCapture.OcrCaptureException("SCOPE_CONSENT_EVIDENCE_MISSING", "未确认本次单应用系统选择器授权，拒绝建立核验会话")
        }
        if (isDeviceLocked()) throw LocalScreenOcrCapture.OcrCaptureException("SCREEN_LOCKED", "设备已锁屏或熄屏，已中止采集")
        backend = backendFactory(object : ScopedProjectionBackend.Callbacks {
            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) = synchronized(lock) {
                if (closed) return@synchronized
                visibilityCallbacks++; currentVisible = isVisible
                if (isVisible) hasBecomeVisible = true else if (hasBecomeVisible) { targetLost = true; closeLocked("TARGET_CONTENT_LOST") }
            }
            override fun onCapturedContentResize(width: Int, height: Int) = synchronized(lock) {
                if (closed) return@synchronized
                resizeCallbacks++
                val packed = ((width.coerceAtLeast(0) and 0xFFFF) shl 16) or (height.coerceAtLeast(0) and 0xFFFF)
                val prev = initialSize.get()
                if (width <= 0 || height <= 0 || (prev != 0 && prev != packed)) { unexpectedResize = true; closeLocked("UNEXPECTED_CONTENT_RESIZE") }
                else if (prev == 0) initialSize.compareAndSet(0, packed)
            }
            override fun onStop() = synchronized(lock) { revoked = true; closeLocked("PROJECTION_REVOKED") }
        })
    }

    fun isActive(nowMs: Long = clockMs()): Boolean = synchronized(lock) { abortCodeLocked(nowMs) == null }
    fun hasPositiveScopeProof(): Boolean = synchronized(lock) {
        !closed && !revoked && !targetLost && !unexpectedResize && promptEvidence.isValidForSession(config) && visibilityCallbacks > 0 && currentVisible
    }
    fun onDeviceScreenLocked() = close("SCREEN_LOCKED")
    fun onTargetLost() = synchronized(lock) { targetLost = true; closeLocked("TARGET_CONTENT_LOST") }
    fun onSessionContextChanged(flowId: String, epoch: Long, subscriptionId: String, bindingVersion: Int?) {
        if (flowId != config.flowId || epoch != config.epoch || subscriptionId.trim() != config.subscriptionId.trim() || bindingVersion != config.bindingVersion) {
            close("SESSION_CONTEXT_CHANGED")
        }
    }
    fun statusSnapshot(nowMs: Long = clockMs()) = ScopedCaptureStatusSnapshot(
        isActive(nowMs), revoked, closeReason, expiresAtMs, visibilityCallbacks,
        currentVisible, resizeCallbacks, captureCount.get(), discardedStaleFramesTotal.get(), hasPositiveScopeProof(),
    )

    suspend fun captureAndRecognizeStep(
        beforeCaptureCheck: (() -> Unit)? = null, afterCaptureCheck: (() -> Unit)? = null,
        overlayGate: CaptureOverlayGate? = null, recheckMeId: Boolean = false,
    ): List<OcrLineBlock> {
        currentCoroutineContext().ensureActive()
        preflightError(clockMs())?.let { throw LocalScreenOcrCapture.OcrCaptureException(it, "单应用范围核验未就绪($it)") }
        if (!inFlightCapture.compareAndSet(false, true)) throw LocalScreenOcrCapture.OcrCaptureException("CAPTURE_CONCURRENT_REJECTED", "上一帧识字尚未结束")
        var acquired: ScopedDecodedFrame? = null
        try {
            suspend fun captureBlock(): ScopedFrameAcquisition {
                preflightError(clockMs())?.let { throw LocalScreenOcrCapture.OcrCaptureException(it, "单应用状态失效($it)") }
                beforeCaptureCheck?.invoke()
                val triggerNs = nanoClock().coerceAtLeast(lastActiveNano.get() + 1L)
                lastActiveNano.set(triggerNs)
                return backend.acquireOneFreshFrame(config.captureTimeoutMs, triggerNs) { abortCodeLocked(clockMs()) }
            }
            val acq = overlayGate?.withOverlayTemporarilyHidden { captureBlock() } ?: captureBlock()
            discardedStaleFramesTotal.addAndGet(acq.discardedStaleFrames)
            acquired = acq.frame
            if (acquired == null) {
                val err = acq.errorCode.ifBlank { "OCR_NO_FRAME" }
                LocalScreenOcrCapture.logSafeCaptureTelemetry(err, acq.availableFrames, acq.decodedFrames, acq.blankFrames, acq.decodeFailures, revoked)
                throw LocalScreenOcrCapture.OcrCaptureException(err, acq.reasonZh.ifBlank { "未取得有效微信帧" })
            }
            afterCaptureCheck?.invoke()
            preflightError(clockMs())?.let { throw LocalScreenOcrCapture.OcrCaptureException(it, "取帧后会话失效($it)，已丢弃画面") }
            currentCoroutineContext().ensureActive()
            val frameForOcr = acquired; acquired = null
            return try {
                frameRecognizer(frameForOcr, recheckMeId).also {
                    captureCount.incrementAndGet()
                    LocalScreenOcrCapture.logSafeCaptureTelemetry("SCOPED_OCR_OK", acq.availableFrames, acq.decodedFrames, acq.blankFrames, acq.decodeFailures, revoked)
                }
            } finally { frameForOcr.clearMemory() }
        } catch (ce: CancellationException) {
            acquired?.clearMemory(); throw ce
        } finally { acquired?.clearMemory(); inFlightCapture.set(false) }
    }

    private fun preflightError(nowMs: Long): String? = synchronized(lock) {
        abortCodeLocked(nowMs)?.let { return@synchronized it }
        if (!promptEvidence.isValidForSession(config)) return@synchronized "SCOPE_APP_SELECTOR_MISSING"
        if (visibilityCallbacks <= 0) return@synchronized "SCOPE_VISIBILITY_FEEDBACK_MISSING"
        if (!currentVisible) return@synchronized "TARGET_CONTENT_NOT_VISIBLE"
        null
    }

    private fun abortCodeLocked(nowMs: Long): String? = synchronized(lock) {
        if (revoked) return@synchronized "PROJECTION_REVOKED"
        if (closed) return@synchronized closeReason.ifBlank { "SESSION_CLOSED" }
        if (targetLost) return@synchronized "TARGET_CONTENT_LOST"
        if (unexpectedResize) return@synchronized "UNEXPECTED_CONTENT_RESIZE"
        if (nowMs < startedAtMs || nowMs >= expiresAtMs) { closeLocked("SESSION_EXPIRED"); return@synchronized "SESSION_EXPIRED" }
        if (isDeviceLocked()) { closeLocked("SCREEN_LOCKED"); return@synchronized "SCREEN_LOCKED" }
        null
    }

    fun close(reasonCode: String = "SESSION_CLOSED") = synchronized(lock) { closeLocked(reasonCode) }
    override fun close() = close("SESSION_CLOSED")
    private fun closeLocked(reasonCode: String) {
        if (closeReason.isBlank()) closeReason = reasonCode.ifBlank { "SESSION_CLOSED" }
        if (closed) return
        closed = true; backend.release()
    }

    companion object {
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
                clockMs = { System.currentTimeMillis() }, nanoClock = { SystemClock.elapsedRealtimeNanos() },
                backendFactory = { AndroidScopedProjectionBackend(appCtx, resultCode, projectionData, resolved.widthPx, resolved.heightPx, resolved.densityDpi, it) },
                frameRecognizer = { frame, recheckMeId ->
                    val bmp = Bitmap.createBitmap(frame.pixels, frame.width, frame.height, Bitmap.Config.ARGB_8888)
                    frame.clearMemory()
                    try { LocalScreenOcrCapture.recognizeOnDevice(bmp, frame.width, frame.height, appCtx, recheckMeId) }
                    catch (t: Throwable) { if (!bmp.isRecycled) runCatching { bmp.recycle() }; throw t }
                },
            )
        }
    }
}
