package com.touchlink.android.wechat

import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadEvidenceEnvironmentSnapshot
import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadEvidenceRoundAnchor
import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceDebugRecord
import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceOutcome
import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Pure single-flight, user-tap-only coordinator for local WeChat list unread-indicator checks.
 *
 * Guarantees:
 * - Only runs when explicitly triggered by user click with a package-private tap token (never RPC).
 * - Debounces double-taps and concurrent clicks; prevents duplicate captures.
 * - Immediately aborts and discards any stale result on overlay hide/exit, service destruction,
 *   or any change across PRE_CAPTURE / IMMEDIATE_BEFORE_SHOT / POST_CAPTURE / POST_RECOGNIZE / PRE_DISPLAY.
 * - Releases captured top/bottom buffers cleanly in finally regardless of success, error, or cancellation.
 */
internal class WeChatListUnreadEvidenceCoordinator(
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val minTapIntervalMs: Long = 1_500L,
    private val isAndroid14OrAbove: () -> Boolean,
    private val hasWindowScreenshotCapability: () -> Boolean,
    private val readEnvironmentSnapshot: () -> UnreadEvidenceEnvironmentSnapshot,
    private val captureWindowTopBottom: suspend (
        expectedWindowId: Int,
        beforeShotCheck: () -> Boolean,
    ) -> WindowCaptureOutcome,
    private val recognizeBandsAndAnalyze: suspend (CapturedWindowBands) -> WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceAnalysisResult,
    private val onUiStateUpdated: (UnreadListEvidenceCoordinatorState) -> Unit,
    private val onDebugRecord: (UnreadListEvidenceDebugRecord) -> Unit = {},
) {

    class UserTapToken internal constructor()

    internal class UnreadReconcileExpiryScheduler(
        private val scope: CoroutineScope,
        private val clockMs: () -> Long = { System.currentTimeMillis() },
        private val delayFn: suspend (Long) -> Unit = { delay(it) },
        private val pruneIfExpired: (expectedDiag: UnreadReconcileDiagState, nowMs: Long) -> Boolean,
        private val onExpiredCleared: () -> Unit,
        private val onExpiredDiagCleared: ((UnreadReconcileDiagState) -> Unit)? = null,
    ) {
        private val lock = Any()
        private var activeJob: Job? = null
        private var activeToken: Long = 0L
        private var activeDiag: UnreadReconcileDiagState? = null
        private var highestSeenRoundId: Long = 0L
        private var expiredUpToRoundId: Long = 0L
        private var stopped: Boolean = false

        fun onDiagObserved(diag: UnreadReconcileDiagState) {
            val isEmptyOrUnbounded = diag.kind == UnreadReconcileDiagKind.NONE || diag.expiresAtMs <= 0L
            val nowMs = if (isEmptyOrUnbounded) 0L else clockMs()
            val prevToCancel: Job?
            var immediatePruneToken = -1L
            var newToken = -1L
            var newJob: Job? = null
            synchronized(lock) {
                if (stopped) return
                if (diag.roundId < highestSeenRoundId) {
                    return
                }
                if (diag.roundId > 0L && diag.roundId <= expiredUpToRoundId) {
                    return
                }
                if (diag.roundId > highestSeenRoundId) {
                    highestSeenRoundId = diag.roundId
                }
                if (isEmptyOrUnbounded) {
                    activeToken++
                    prevToCancel = activeJob
                    activeJob = null
                    activeDiag = null
                } else if (nowMs >= diag.expiresAtMs || nowMs < diag.recordedAtMs) {
                    immediatePruneToken = ++activeToken
                    prevToCancel = activeJob
                    activeJob = null
                    activeDiag = null
                } else {
                    if (activeDiag == diag && activeJob?.isActive == true) {
                        return
                    }
                    prevToCancel = activeJob
                    val token = ++activeToken
                    newToken = token
                    activeDiag = diag
                    val launched = scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            while (isActive) {
                                val curNow = clockMs()
                                if (curNow >= diag.expiresAtMs || curNow < diag.recordedAtMs) {
                                    val isCurrentBeforePrune = synchronized(lock) {
                                        !stopped &&
                                            activeToken == token &&
                                            activeDiag == diag &&
                                            diag.roundId >= highestSeenRoundId
                                    }
                                    if (isCurrentBeforePrune && pruneIfExpired(diag, curNow)) {
                                        val isCurrentAfterPrune = synchronized(lock) {
                                            if (diag.roundId > expiredUpToRoundId) {
                                                expiredUpToRoundId = diag.roundId
                                            }
                                            !stopped &&
                                                activeToken == token &&
                                                diag.roundId >= highestSeenRoundId
                                        }
                                        if (isCurrentAfterPrune) {
                                            onExpiredCleared()
                                            onExpiredDiagCleared?.invoke(diag)
                                        }
                                    }
                                    break
                                }
                                val remainingMs = (diag.expiresAtMs - curNow).coerceAtLeast(1L)
                                delayFn(remainingMs)
                            }
                        } finally {
                            synchronized(lock) {
                                if (activeToken == token && activeJob === coroutineContext[Job]) {
                                    activeJob = null
                                    activeDiag = null
                                }
                            }
                        }
                    }
                    activeJob = launched
                    newJob = launched
                }
            }
            prevToCancel?.cancel()
            if (immediatePruneToken > 0L) {
                if (pruneIfExpired(diag, nowMs)) {
                    val isCurrentAfterPrune = synchronized(lock) {
                        if (diag.roundId > expiredUpToRoundId) {
                            expiredUpToRoundId = diag.roundId
                        }
                        !stopped &&
                            activeToken == immediatePruneToken &&
                            diag.roundId >= highestSeenRoundId
                    }
                    if (isCurrentAfterPrune) {
                        onExpiredCleared()
                        onExpiredDiagCleared?.invoke(diag)
                    }
                }
                return
            }
            val jobToStart = newJob ?: return
            val canStart = synchronized(lock) { !stopped && activeToken == newToken && activeJob === jobToStart }
            if (canStart) {
                jobToStart.start()
            } else {
                jobToStart.cancel()
            }
        }

        fun shutdown() {
            val toCancel: Job?
            synchronized(lock) {
                stopped = true
                activeToken++
                toCancel = activeJob
                activeJob = null
                activeDiag = null
            }
            toCancel?.cancel()
        }
    }

    internal class BitmapResourceLease(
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

    companion object {
        /**
         * Retains [lease] across an asynchronous bitmap recognition callback (such as MLKit TextRecognizer.process)
         * and releases the task's reference strictly after the recognition driver completes (even if cancelled early),
         * guaranteeing underlying bitmap recycling happens at most once and never while recognition is reading pixels.
         */
        internal suspend fun <T> recognizeWithBitmapLease(
            lease: BitmapResourceLease,
            startRecognition: (
                isSubscribed: () -> Boolean,
                onTerminal: (outcome: Result<T>?, closeRecognizer: () -> Unit) -> Unit,
            ) -> Unit,
        ): T {
            coroutineContext.ensureActive()
            if (!lease.tryRetain()) {
                throw IllegalStateException("BitmapResourceLease already released")
            }
            val taskReleased = AtomicBoolean(false)
            fun releaseTaskOnce() {
                if (taskReleased.compareAndSet(false, true)) {
                    lease.release()
                }
            }
            return suspendCancellableCoroutine { cont ->
                val cancelled = AtomicBoolean(false)
                fun isSubscribed(): Boolean = !cancelled.get() && cont.isActive
                cont.invokeOnCancellation {
                    cancelled.set(true)
                }
                if (!isSubscribed()) {
                    releaseTaskOnce()
                    return@suspendCancellableCoroutine
                }
                val terminalHandled = AtomicBoolean(false)
                val onTerminal: (Result<T>?, () -> Unit) -> Unit = { outcome, closeRecognizer ->
                    if (terminalHandled.compareAndSet(false, true)) {
                        try {
                            runCatching { closeRecognizer() }
                        } finally {
                            releaseTaskOnce()
                        }
                        if (isSubscribed()) {
                            when {
                                outcome == null -> cont.cancel()
                                outcome.isSuccess -> cont.resume(outcome.getOrThrow())
                                else -> {
                                    val err = outcome.exceptionOrNull()!!
                                    if (err is CancellationException) {
                                        cont.cancel(err)
                                    } else {
                                        cont.resumeWithException(err)
                                    }
                                }
                            }
                        }
                    }
                }
                try {
                    startRecognition(::isSubscribed, onTerminal)
                } catch (t: Throwable) {
                    if (terminalHandled.compareAndSet(false, true)) {
                        releaseTaskOnce()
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
        }
    }

    internal data class CapturedWindowBands(
        val widthPx: Int,
        val heightPx: Int,
        val bottomPixelReader: (px: Int, py: Int) -> Int,
        val topOcrBlocksProvider: suspend () -> List<OcrLineBlock>,
        val bottomOcrBlocksProvider: suspend () -> List<OcrLineBlock>,
        val badgeCropOcrBlocksProvider: suspend (IntArray) -> List<OcrLineBlock> = { emptyList() },
        val release: () -> Unit,
    )

    internal sealed class WindowCaptureOutcome {
        data class Success(val bands: CapturedWindowBands) : WindowCaptureOutcome()
        data class Failure(
            val reason: UnreadListEvidenceReason,
            val rejectedPreShot: Boolean = false,
        ) : WindowCaptureOutcome()
    }

    internal data class UnreadListEvidenceCoordinatorState(
        val checking: Boolean = false,
        val outcome: UnreadListEvidenceOutcome = UnreadListEvidenceOutcome.NONE,
        val reason: UnreadListEvidenceReason = UnreadListEvidenceReason.NONE,
        val statusText: String = "",
        val lastDebugRecord: UnreadListEvidenceDebugRecord? = null,
        val diagRoundId: Long = 0L,
        val diagRecordedAtMs: Long = 0L,
        val diagExpiresAtMs: Long = 0L,
    )

    private data class DiagRoundKey(
        val roundId: Long,
        val recordedAtMs: Long,
        val expiresAtMs: Long,
        val anchorWindowId: Int,
        val bindingEpoch: UnreadReconcileBindingEpoch,
    ) {
        companion object {
            fun from(diag: UnreadReconcileDiagState): DiagRoundKey = DiagRoundKey(
                roundId = diag.roundId,
                recordedAtMs = diag.recordedAtMs,
                expiresAtMs = diag.expiresAtMs,
                anchorWindowId = diag.anchorWindowId,
                bindingEpoch = diag.bindingEpoch,
            )

            fun from(anchor: UnreadEvidenceRoundAnchor): DiagRoundKey = DiagRoundKey(
                roundId = anchor.diagRoundId,
                recordedAtMs = anchor.diagRecordedAtMs,
                expiresAtMs = anchor.diagExpiresAtMs,
                anchorWindowId = anchor.anchorWindowId,
                bindingEpoch = anchor.bindingEpoch,
            )
        }
    }

    private val stateLock = Any()
    private val uiPublishLock = Any()
    private var generationEpoch: Long = 0L
    private var stateSeq: Long = 0L
    private var lastPublishedSeq: Long = 0L
    private var inFlight: Boolean = false
    private var activeJob: Job? = null
    private var overlayVisible: Boolean = true
    private var serviceAlive: Boolean = true
    private var lastTriggerMs: Long = Long.MIN_VALUE
    private var boundDiagKey: DiagRoundKey? = null
    private var highestSeenRoundId: Long = 0L
    private var expiredUpToRoundId: Long = 0L
    private var currentState = UnreadListEvidenceCoordinatorState()

    private fun publishStateInOrder() {
        synchronized(uiPublishLock) {
            val (latestSeq, latestState) = synchronized(stateLock) {
                stateSeq to currentState
            }
            if (latestSeq <= lastPublishedSeq) {
                return
            }
            lastPublishedSeq = latestSeq
            onUiStateUpdated(latestState)
        }
    }

    internal fun onOverlayShown() {
        synchronized(stateLock) {
            overlayVisible = true
        }
    }

    internal fun onOverlayExited() {
        invalidateAndClear(UnreadListEvidenceReason.OVERLAY_EXITED, markOverlayHidden = true)
    }

    internal fun onServiceDestroyed() {
        invalidateAndClear(UnreadListEvidenceReason.SERVICE_DESTROYED, markServiceDead = true)
    }

    internal fun onBindingOrRoundInvalidated() {
        invalidateAndClear(UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED, nextBoundKey = null)
    }

    internal fun onBindingOrRoundInvalidatedForRound(expectedRoundId: Long) {
        invalidateAndClear(
            UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED,
            nextBoundKey = null,
            maxInvalidatableRoundId = expectedRoundId,
        )
    }

    internal fun onRoundExpired(expiredDiag: UnreadReconcileDiagState) {
        invalidateAndClear(
            UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED,
            nextBoundKey = null,
            maxInvalidatableRoundId = expiredDiag.roundId,
            markExpiredRoundId = expiredDiag.roundId,
        )
    }

    internal fun syncObservedDiagRound(diag: UnreadReconcileDiagState) {
        val validZeroChild = diag.kind == UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT && diag.anchorWindowId > 0
        val newKey = if (validZeroChild) DiagRoundKey.from(diag) else null
        var jobToCancel: Job? = null
        var emitDropDebug = false
        var shouldPublish = false
        synchronized(stateLock) {
            if (diag.roundId < highestSeenRoundId) {
                return
            }
            if (diag.roundId > 0L && diag.roundId <= expiredUpToRoundId) {
                return
            }
            if (diag.roundId > highestSeenRoundId) {
                highestSeenRoundId = diag.roundId
            }
            val curBound = boundDiagKey
            if (!validZeroChild) {
                val needClear = curBound != null || inFlight || currentState.checking || currentState.outcome != UnreadListEvidenceOutcome.NONE
                if (!needClear) {
                    return
                }
                val res = applyInvalidationLocked(
                    nextBoundKey = null,
                    applyNextBoundKey = true,
                )
                jobToCancel = res.first
                emitDropDebug = res.second
                shouldPublish = true
            } else {
                val key = newKey!!
                if (curBound == key) {
                    return
                }
                if (curBound == null && !inFlight && !currentState.checking && currentState.outcome == UnreadListEvidenceOutcome.NONE) {
                    boundDiagKey = key
                    return
                }
                val res = applyInvalidationLocked(
                    nextBoundKey = key,
                    applyNextBoundKey = true,
                )
                jobToCancel = res.first
                emitDropDebug = res.second
                shouldPublish = true
            }
        }
        if (shouldPublish) {
            jobToCancel?.cancel(CancellationException("Unread evidence invalidated: ${UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED.name}"))
            publishStateInOrder()
            if (emitDropDebug) {
                onDebugRecord(
                    UnreadListEvidenceDebugRecord(
                        outcome = UnreadListEvidenceOutcome.NONE,
                        reason = UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED,
                        droppedByStateChange = true,
                    )
                )
            }
        }
    }

    private fun applyInvalidationLocked(
        markOverlayHidden: Boolean = false,
        markServiceDead: Boolean = false,
        nextBoundKey: DiagRoundKey? = null,
        applyNextBoundKey: Boolean = true,
    ): Pair<Job?, Boolean> {
        generationEpoch++
        stateSeq++
        inFlight = false
        val jobToCancel = activeJob
        activeJob = null
        if (markOverlayHidden) overlayVisible = false
        if (markServiceDead) serviceAlive = false
        if (applyNextBoundKey) {
            boundDiagKey = nextBoundKey
        }
        val emitDropDebug = currentState.checking || currentState.outcome != UnreadListEvidenceOutcome.NONE
        currentState = UnreadListEvidenceCoordinatorState(
            diagRoundId = nextBoundKey?.roundId ?: 0L,
            diagRecordedAtMs = nextBoundKey?.recordedAtMs ?: 0L,
            diagExpiresAtMs = nextBoundKey?.expiresAtMs ?: 0L,
        )
        return jobToCancel to emitDropDebug
    }

    private fun invalidateAndClear(
        reason: UnreadListEvidenceReason,
        markOverlayHidden: Boolean = false,
        markServiceDead: Boolean = false,
        nextBoundKey: DiagRoundKey? = null,
        applyNextBoundKey: Boolean = true,
        maxInvalidatableRoundId: Long? = null,
        markExpiredRoundId: Long? = null,
    ) {
        val jobToCancel: Job?
        val emitDropDebug: Boolean
        synchronized(stateLock) {
            val curBound = boundDiagKey
            if (maxInvalidatableRoundId != null) {
                if (highestSeenRoundId > maxInvalidatableRoundId ||
                    (curBound != null && curBound.roundId > maxInvalidatableRoundId)
                ) {
                    return
                }
            }
            if (markExpiredRoundId != null && markExpiredRoundId > 0L) {
                if (markExpiredRoundId > expiredUpToRoundId) {
                    expiredUpToRoundId = markExpiredRoundId
                }
                if (markExpiredRoundId > highestSeenRoundId) {
                    highestSeenRoundId = markExpiredRoundId
                }
            }
            if (applyNextBoundKey &&
                nextBoundKey != null &&
                curBound != null &&
                nextBoundKey.roundId > 0L &&
                curBound.roundId > nextBoundKey.roundId
            ) {
                return
            }
            val res = applyInvalidationLocked(
                markOverlayHidden = markOverlayHidden,
                markServiceDead = markServiceDead,
                nextBoundKey = nextBoundKey,
                applyNextBoundKey = applyNextBoundKey,
            )
            jobToCancel = res.first
            emitDropDebug = res.second
        }
        jobToCancel?.cancel(CancellationException("Unread evidence invalidated: ${reason.name}"))
        publishStateInOrder()
        if (emitDropDebug) {
            onDebugRecord(
                UnreadListEvidenceDebugRecord(
                    outcome = UnreadListEvidenceOutcome.NONE,
                    reason = reason,
                    droppedByStateChange = true,
                )
            )
        }
    }

    internal fun triggerFromUserClick(tapToken: UserTapToken?): Boolean {
        if (tapToken == null) {
            onDebugRecord(
                UnreadListEvidenceDebugRecord(
                    outcome = UnreadListEvidenceOutcome.BLOCKED,
                    reason = UnreadListEvidenceReason.USER_TAP_REQUIRED,
                )
            )
            return false
        }
        val nowMs = clockMs()
        var duplicateOutcome: UnreadListEvidenceOutcome? = null
        val entryEpoch = synchronized(stateLock) {
            if (!serviceAlive || !overlayVisible) {
                return false
            }
            if (inFlight || (lastTriggerMs != Long.MIN_VALUE && (nowMs - lastTriggerMs) in 0 until minTapIntervalMs)) {
                duplicateOutcome = currentState.outcome
                -1L
            } else {
                generationEpoch
            }
        }
        duplicateOutcome?.let { out ->
            onDebugRecord(
                UnreadListEvidenceDebugRecord(
                    outcome = out,
                    reason = UnreadListEvidenceReason.DUPLICATE_TAP_IGNORED,
                )
            )
            return false
        }
        // Snapshot external environment outside stateLock (no IPC/system calls under lock).
        val initialEnv = readEnvironmentSnapshot()
        val preBlock = WeChatListUnreadEvidenceAnalyzer.verifyEnvironmentConsistency(
            anchor = null,
            env = initialEnv,
            nowMs = nowMs,
        )
        val osSupported = isAndroid14OrAbove()
        val capSupported = hasWindowScreenshotCapability()

        var failRecord: UnreadListEvidenceDebugRecord? = null
        var duplicateOrInactive = false
        var invalidatedDuringSnapshot = false
        var myEpoch = -1L
        var anchor: UnreadEvidenceRoundAnchor? = null
        var shouldEmitCheckingUi = false

        synchronized(stateLock) {
            val snapDiagKey = DiagRoundKey.from(initialEnv.diagState)
            val staleSnapRound = (boundDiagKey != null && snapDiagKey.roundId > 0L && boundDiagKey!!.roundId > snapDiagKey.roundId) ||
                snapDiagKey.roundId < highestSeenRoundId ||
                (snapDiagKey.roundId > 0L && snapDiagKey.roundId <= expiredUpToRoundId)
            if (!serviceAlive || !overlayVisible || generationEpoch != entryEpoch || staleSnapRound) {
                invalidatedDuringSnapshot = true
            } else if (inFlight || (lastTriggerMs != Long.MIN_VALUE && (nowMs - lastTriggerMs) in 0 until minTapIntervalMs)) {
                duplicateOrInactive = true
            } else {
                val rejectReason = preBlock
                    ?: if (!osSupported) UnreadListEvidenceReason.UNSUPPORTED_OS_VERSION
                    else if (!capSupported) UnreadListEvidenceReason.CAPABILITY_DENIED
                    else null
                if (rejectReason != null) {
                    val rec = UnreadListEvidenceDebugRecord(
                        outcome = UnreadListEvidenceOutcome.UNVERIFIED,
                        reason = rejectReason,
                    )
                    val s = UnreadListEvidenceCoordinatorState(
                        checking = false,
                        outcome = UnreadListEvidenceOutcome.UNVERIFIED,
                        reason = rejectReason,
                        statusText = WeChatListUnreadEvidenceAnalyzer.TEXT_RESULT_UNVERIFIED,
                        lastDebugRecord = rec,
                        diagRoundId = initialEnv.diagState.roundId,
                        diagRecordedAtMs = initialEnv.diagState.recordedAtMs,
                        diagExpiresAtMs = initialEnv.diagState.expiresAtMs,
                    )
                    stateSeq++
                    currentState = s
                    failRecord = rec
                } else {
                    boundDiagKey = snapDiagKey
                    if (snapDiagKey.roundId > highestSeenRoundId) {
                        highestSeenRoundId = snapDiagKey.roundId
                    }
                    anchor = WeChatListUnreadEvidenceAnalyzer.buildRoundAnchor(initialEnv)
                    lastTriggerMs = nowMs
                    inFlight = true
                    myEpoch = ++generationEpoch
                    stateSeq++
                    currentState = UnreadListEvidenceCoordinatorState(
                        checking = true,
                        outcome = UnreadListEvidenceOutcome.CHECKING,
                        reason = UnreadListEvidenceReason.NONE,
                        statusText = WeChatListUnreadEvidenceAnalyzer.TEXT_CHECKING_UNREAD_HINT,
                        diagRoundId = initialEnv.diagState.roundId,
                        diagRecordedAtMs = initialEnv.diagState.recordedAtMs,
                        diagExpiresAtMs = initialEnv.diagState.expiresAtMs,
                    )
                    shouldEmitCheckingUi = true
                }
            }
        }
        if (invalidatedDuringSnapshot) {
            return false
        }
        if (duplicateOrInactive) {
            onDebugRecord(
                UnreadListEvidenceDebugRecord(
                    outcome = snapshotState().outcome,
                    reason = UnreadListEvidenceReason.DUPLICATE_TAP_IGNORED,
                )
            )
            return false
        }
        failRecord?.let { rec ->
            publishStateInOrder()
            onDebugRecord(rec)
            return false
        }
        if (shouldEmitCheckingUi) {
            publishStateInOrder()
        }

        val validAnchor = anchor ?: return false
        val launchedJob = scope.launch(start = CoroutineStart.LAZY) {
            executeCheckRound(myEpoch, validAnchor)
        }
        val shouldStart = synchronized(stateLock) {
            if (generationEpoch == myEpoch && inFlight && serviceAlive && overlayVisible) {
                activeJob = launchedJob
                true
            } else {
                false
            }
        }
        if (shouldStart) {
            launchedJob.start()
        } else {
            launchedJob.cancel()
        }
        return true
    }

    private data class RoundCheckStatus(
        val valid: Boolean,
        val failureReason: UnreadListEvidenceReason? = null,
        val supersededByDiag: UnreadReconcileDiagState? = null,
    )

    private fun isStillCurrentAndValid(
        expectedEpoch: Long,
        anchor: UnreadEvidenceRoundAnchor,
    ): RoundCheckStatus {
        val lockBlock = synchronized(stateLock) {
            when {
                !serviceAlive -> UnreadListEvidenceReason.SERVICE_DESTROYED
                !overlayVisible -> UnreadListEvidenceReason.OVERLAY_EXITED
                generationEpoch != expectedEpoch || !inFlight -> UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED
                else -> null
            }
        }
        if (lockBlock != null) {
            return RoundCheckStatus(valid = false, failureReason = lockBlock)
        }
        val env = readEnvironmentSnapshot()
        val envBlock = WeChatListUnreadEvidenceAnalyzer.verifyEnvironmentConsistency(
            anchor = anchor,
            env = env,
            nowMs = clockMs(),
        )
        return if (envBlock != null) {
            val supersededDiag = env.diagState.takeIf { d ->
                d.kind == UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT &&
                    DiagRoundKey.from(d) != DiagRoundKey.from(anchor)
            }
            RoundCheckStatus(valid = false, failureReason = envBlock, supersededByDiag = supersededDiag)
        } else {
            RoundCheckStatus(valid = true)
        }
    }

    private suspend fun executeCheckRound(
        expectedEpoch: Long,
        anchor: UnreadEvidenceRoundAnchor,
    ) {
        var bandsToRelease: CapturedWindowBands? = null
        try {
            val preCheck = isStillCurrentAndValid(expectedEpoch, anchor)
            if (!preCheck.valid) {
                commitDroppedOrFailed(
                    expectedEpoch = expectedEpoch,
                    reason = preCheck.failureReason ?: UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED,
                    usedShot = false,
                    supersededByDiag = preCheck.supersededByDiag,
                )
                return
            }

            val captureRes = captureWindowTopBottom(anchor.anchorWindowId) {
                val immCheck = isStillCurrentAndValid(expectedEpoch, anchor)
                immCheck.valid && isAndroid14OrAbove() && hasWindowScreenshotCapability()
            }

            when (captureRes) {
                is WindowCaptureOutcome.Failure -> {
                    val postCheck = isStillCurrentAndValid(expectedEpoch, anchor)
                    val reason = postCheck.failureReason ?: captureRes.reason
                    commitDroppedOrFailed(
                        expectedEpoch = expectedEpoch,
                        reason = reason,
                        usedShot = !captureRes.rejectedPreShot,
                        supersededByDiag = postCheck.supersededByDiag,
                    )
                    return
                }
                is WindowCaptureOutcome.Success -> {
                    bandsToRelease = captureRes.bands
                }
            }

            coroutineContext.ensureActive()
            val postShotCheck = isStillCurrentAndValid(expectedEpoch, anchor)
            if (!postShotCheck.valid) {
                commitDroppedOrFailed(
                    expectedEpoch = expectedEpoch,
                    reason = postShotCheck.failureReason ?: UnreadListEvidenceReason.WINDOW_OR_FOCUS_CHANGED,
                    usedShot = true,
                    supersededByDiag = postShotCheck.supersededByDiag,
                )
                return
            }

            val analysis = recognizeBandsAndAnalyze(bandsToRelease)

            coroutineContext.ensureActive()
            val envFinal = readEnvironmentSnapshot()
            val preDisplayErr = WeChatListUnreadEvidenceAnalyzer.verifyEnvironmentConsistency(
                anchor = anchor,
                env = envFinal,
                nowMs = clockMs(),
            )
            val supersededByDiag = if (preDisplayErr != null) {
                envFinal.diagState.takeIf { d ->
                    d.kind == UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT &&
                        DiagRoundKey.from(d) != DiagRoundKey.from(anchor)
                }
            } else {
                null
            }
            var shouldPublishUi = false
            var recordToEmit: UnreadListEvidenceDebugRecord? = null
            synchronized(stateLock) {
                if (!serviceAlive || !overlayVisible) {
                    inFlight = false
                    if (activeJob === coroutineContext[Job]) {
                        activeJob = null
                    }
                    stateSeq++
                    currentState = UnreadListEvidenceCoordinatorState()
                    shouldPublishUi = true
                    recordToEmit = analysis.debugRecord.copy(
                        outcome = UnreadListEvidenceOutcome.NONE,
                        reason = if (!serviceAlive) UnreadListEvidenceReason.SERVICE_DESTROYED else UnreadListEvidenceReason.OVERLAY_EXITED,
                        droppedByStateChange = true,
                    )
                } else if (generationEpoch == expectedEpoch && inFlight) {
                    inFlight = false
                    if (activeJob === coroutineContext[Job]) {
                        activeJob = null
                    }
                    if (supersededByDiag != null) {
                        val nextKey = DiagRoundKey.from(supersededByDiag)
                        val validSuperseded = nextKey.roundId >= highestSeenRoundId &&
                            !(nextKey.roundId > 0L && nextKey.roundId <= expiredUpToRoundId)
                        if (validSuperseded) {
                            boundDiagKey = nextKey
                            if (nextKey.roundId > highestSeenRoundId) {
                                highestSeenRoundId = nextKey.roundId
                            }
                            val droppedRecord = UnreadListEvidenceDebugRecord(
                                outcome = UnreadListEvidenceOutcome.NONE,
                                reason = UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED,
                                usedWindowScreenshot = true,
                                droppedByStateChange = true,
                            )
                            stateSeq++
                            currentState = UnreadListEvidenceCoordinatorState(
                                diagRoundId = nextKey.roundId,
                                diagRecordedAtMs = nextKey.recordedAtMs,
                                diagExpiresAtMs = nextKey.expiresAtMs,
                            )
                            shouldPublishUi = true
                            recordToEmit = droppedRecord
                        }
                    } else if (preDisplayErr != null) {
                        val droppedRecord = UnreadListEvidenceDebugRecord(
                            outcome = UnreadListEvidenceOutcome.UNVERIFIED,
                            reason = preDisplayErr,
                            usedWindowScreenshot = true,
                            droppedByStateChange = true,
                        )
                        val failState = UnreadListEvidenceCoordinatorState(
                            checking = false,
                            outcome = UnreadListEvidenceOutcome.UNVERIFIED,
                            reason = preDisplayErr,
                            statusText = WeChatListUnreadEvidenceAnalyzer.TEXT_RESULT_UNVERIFIED,
                            lastDebugRecord = droppedRecord,
                            diagRoundId = anchor.diagRoundId,
                            diagRecordedAtMs = anchor.diagRecordedAtMs,
                            diagExpiresAtMs = anchor.diagExpiresAtMs,
                        )
                        stateSeq++
                        currentState = failState
                        shouldPublishUi = true
                        recordToEmit = droppedRecord
                    } else {
                        val finalText = when (analysis.outcome) {
                            UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE ->
                                WeChatListUnreadEvidenceAnalyzer.TEXT_RESULT_HAS_UNREAD
                            else -> WeChatListUnreadEvidenceAnalyzer.TEXT_RESULT_UNVERIFIED
                        }
                        val finalState = UnreadListEvidenceCoordinatorState(
                            checking = false,
                            outcome = analysis.outcome,
                            reason = analysis.reason,
                            statusText = finalText,
                            lastDebugRecord = analysis.debugRecord,
                            diagRoundId = anchor.diagRoundId,
                            diagRecordedAtMs = anchor.diagRecordedAtMs,
                            diagExpiresAtMs = anchor.diagExpiresAtMs,
                        )
                        stateSeq++
                        currentState = finalState
                        shouldPublishUi = true
                        recordToEmit = analysis.debugRecord
                    }
                }
            }
            if (shouldPublishUi) {
                publishStateInOrder()
            }
            recordToEmit?.let(onDebugRecord)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            commitDroppedOrFailed(expectedEpoch, UnreadListEvidenceReason.OCR_FAILED, usedShot = bandsToRelease != null)
        } finally {
            runCatching { bandsToRelease?.release() }
            synchronized(stateLock) {
                if (generationEpoch == expectedEpoch && inFlight) {
                    inFlight = false
                    if (activeJob === kotlin.coroutines.coroutineContext[Job]) {
                        activeJob = null
                    }
                }
            }
        }
    }

    private fun commitDroppedOrFailed(
        expectedEpoch: Long,
        reason: UnreadListEvidenceReason,
        usedShot: Boolean,
        supersededByDiag: UnreadReconcileDiagState? = null,
    ) {
        var shouldPublishUi = false
        var recordToEmit: UnreadListEvidenceDebugRecord? = null
        synchronized(stateLock) {
            if (!serviceAlive || !overlayVisible) {
                inFlight = false
                activeJob = null
                stateSeq++
                currentState = UnreadListEvidenceCoordinatorState()
                shouldPublishUi = true
                recordToEmit = UnreadListEvidenceDebugRecord(
                    outcome = UnreadListEvidenceOutcome.NONE,
                    reason = if (!serviceAlive) UnreadListEvidenceReason.SERVICE_DESTROYED else UnreadListEvidenceReason.OVERLAY_EXITED,
                    usedWindowScreenshot = usedShot,
                    droppedByStateChange = true,
                )
            } else if (generationEpoch == expectedEpoch && inFlight) {
                inFlight = false
                activeJob = null
                if (supersededByDiag != null) {
                    val nextKey = DiagRoundKey.from(supersededByDiag)
                    val validSuperseded = nextKey.roundId >= highestSeenRoundId &&
                        !(nextKey.roundId > 0L && nextKey.roundId <= expiredUpToRoundId)
                    if (validSuperseded) {
                        boundDiagKey = nextKey
                        if (nextKey.roundId > highestSeenRoundId) {
                            highestSeenRoundId = nextKey.roundId
                        }
                        stateSeq++
                        currentState = UnreadListEvidenceCoordinatorState(
                            diagRoundId = nextKey.roundId,
                            diagRecordedAtMs = nextKey.recordedAtMs,
                            diagExpiresAtMs = nextKey.expiresAtMs,
                        )
                        shouldPublishUi = true
                        recordToEmit = UnreadListEvidenceDebugRecord(
                            outcome = UnreadListEvidenceOutcome.NONE,
                            reason = UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED,
                            usedWindowScreenshot = usedShot,
                            droppedByStateChange = true,
                        )
                    }
                } else {
                    val failRecord = UnreadListEvidenceDebugRecord(
                        outcome = UnreadListEvidenceOutcome.UNVERIFIED,
                        reason = reason,
                        usedWindowScreenshot = usedShot,
                        droppedByStateChange = reason == UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED ||
                            reason == UnreadListEvidenceReason.WINDOW_OR_FOCUS_CHANGED ||
                            reason == UnreadListEvidenceReason.WINDOW_OCCLUDED ||
                            reason == UnreadListEvidenceReason.CLONE_OR_CHOOSER ||
                            reason == UnreadListEvidenceReason.DEVICE_LOCKED ||
                            reason == UnreadListEvidenceReason.SESSION_OR_LOGIN_CHANGED ||
                            reason == UnreadListEvidenceReason.ACTIVE_CONSENT_OR_SHARING ||
                            reason == UnreadListEvidenceReason.ACTIVE_INPUTTING,
                    )
                    val failState = UnreadListEvidenceCoordinatorState(
                        checking = false,
                        outcome = UnreadListEvidenceOutcome.UNVERIFIED,
                        reason = reason,
                        statusText = WeChatListUnreadEvidenceAnalyzer.TEXT_RESULT_UNVERIFIED,
                        lastDebugRecord = failRecord,
                        diagRoundId = currentState.diagRoundId,
                        diagRecordedAtMs = currentState.diagRecordedAtMs,
                        diagExpiresAtMs = currentState.diagExpiresAtMs,
                    )
                    stateSeq++
                    currentState = failState
                    shouldPublishUi = true
                    recordToEmit = failRecord
                }
            }
        }
        if (shouldPublishUi) {
            publishStateInOrder()
        }
        recordToEmit?.let(onDebugRecord)
    }

    internal fun snapshotState(): UnreadListEvidenceCoordinatorState = synchronized(stateLock) { currentState }
}
