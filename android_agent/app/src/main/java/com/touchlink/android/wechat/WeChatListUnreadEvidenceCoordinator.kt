package com.touchlink.android.wechat

import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadEvidenceEnvironmentSnapshot
import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadEvidenceRoundAnchor
import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceDebugRecord
import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceOutcome
import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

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
    )

    private val stateLock = Any()
    private var generationEpoch: Long = 0L
    private var inFlight: Boolean = false
    private var activeJob: Job? = null
    private var overlayVisible: Boolean = true
    private var serviceAlive: Boolean = true
    private var lastTriggerMs: Long = Long.MIN_VALUE
    private var currentState = UnreadListEvidenceCoordinatorState()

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
        invalidateAndClear(UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED)
    }

    private fun invalidateAndClear(
        reason: UnreadListEvidenceReason,
        markOverlayHidden: Boolean = false,
        markServiceDead: Boolean = false,
    ) {
        val jobToCancel: Job?
        val clearedState: UnreadListEvidenceCoordinatorState
        val emitDropDebug: Boolean
        synchronized(stateLock) {
            generationEpoch++
            inFlight = false
            jobToCancel = activeJob
            activeJob = null
            if (markOverlayHidden) overlayVisible = false
            if (markServiceDead) serviceAlive = false
            emitDropDebug = currentState.checking || currentState.outcome != UnreadListEvidenceOutcome.NONE
            clearedState = UnreadListEvidenceCoordinatorState()
            currentState = clearedState
        }
        jobToCancel?.cancel(CancellationException("Unread evidence invalidated: ${reason.name}"))
        onUiStateUpdated(clearedState)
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
        synchronized(stateLock) {
            if (!serviceAlive || !overlayVisible) {
                return false
            }
            if (inFlight || (lastTriggerMs != Long.MIN_VALUE && (nowMs - lastTriggerMs) in 0 until minTapIntervalMs)) {
                onDebugRecord(
                    UnreadListEvidenceDebugRecord(
                        outcome = currentState.outcome,
                        reason = UnreadListEvidenceReason.DUPLICATE_TAP_IGNORED,
                    )
                )
                return false
            }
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

        var failUiState: UnreadListEvidenceCoordinatorState? = null
        var duplicateOrInactive = false
        var myEpoch = -1L
        var anchor: UnreadEvidenceRoundAnchor? = null
        var checkingUiState: UnreadListEvidenceCoordinatorState? = null

        synchronized(stateLock) {
            if (!serviceAlive || !overlayVisible) {
                duplicateOrInactive = true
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
                    )
                    currentState = s
                    failUiState = s
                } else {
                    anchor = WeChatListUnreadEvidenceAnalyzer.buildRoundAnchor(initialEnv)
                    lastTriggerMs = nowMs
                    inFlight = true
                    myEpoch = ++generationEpoch
                    val s = UnreadListEvidenceCoordinatorState(
                        checking = true,
                        outcome = UnreadListEvidenceOutcome.CHECKING,
                        reason = UnreadListEvidenceReason.NONE,
                        statusText = WeChatListUnreadEvidenceAnalyzer.TEXT_CHECKING_UNREAD_HINT,
                    )
                    currentState = s
                    checkingUiState = s
                }
            }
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
        failUiState?.let { s ->
            onUiStateUpdated(s)
            s.lastDebugRecord?.let(onDebugRecord)
            return false
        }
        checkingUiState?.let(onUiStateUpdated)

        val validAnchor = anchor ?: return false
        val launchedJob = scope.launch {
            executeCheckRound(myEpoch, validAnchor)
        }
        synchronized(stateLock) {
            if (generationEpoch == myEpoch && inFlight) {
                activeJob = launchedJob
            } else {
                launchedJob.cancel()
            }
        }
        return true
    }

    private fun isStillCurrentAndValid(
        expectedEpoch: Long,
        anchor: UnreadEvidenceRoundAnchor,
    ): Pair<Boolean, UnreadListEvidenceReason?> {
        val lockBlock = synchronized(stateLock) {
            when {
                !serviceAlive -> UnreadListEvidenceReason.SERVICE_DESTROYED
                !overlayVisible -> UnreadListEvidenceReason.OVERLAY_EXITED
                generationEpoch != expectedEpoch || !inFlight -> UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED
                else -> null
            }
        }
        if (lockBlock != null) {
            return false to lockBlock
        }
        val env = readEnvironmentSnapshot()
        val envBlock = WeChatListUnreadEvidenceAnalyzer.verifyEnvironmentConsistency(
            anchor = anchor,
            env = env,
            nowMs = clockMs(),
        )
        return if (envBlock != null) {
            false to envBlock
        } else {
            true to null
        }
    }

    private suspend fun executeCheckRound(
        expectedEpoch: Long,
        anchor: UnreadEvidenceRoundAnchor,
    ) {
        var bandsToRelease: CapturedWindowBands? = null
        try {
            val (preOk, preErr) = isStillCurrentAndValid(expectedEpoch, anchor)
            if (!preOk) {
                commitDroppedOrFailed(expectedEpoch, preErr ?: UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED, usedShot = false)
                return
            }

            val captureRes = captureWindowTopBottom(anchor.anchorWindowId) {
                val (immOk, _) = isStillCurrentAndValid(expectedEpoch, anchor)
                immOk && isAndroid14OrAbove() && hasWindowScreenshotCapability()
            }

            when (captureRes) {
                is WindowCaptureOutcome.Failure -> {
                    val (_, envErr) = isStillCurrentAndValid(expectedEpoch, anchor)
                    val reason = envErr ?: captureRes.reason
                    commitDroppedOrFailed(expectedEpoch, reason, usedShot = !captureRes.rejectedPreShot)
                    return
                }
                is WindowCaptureOutcome.Success -> {
                    bandsToRelease = captureRes.bands
                }
            }

            coroutineContext.ensureActive()
            val (postShotOk, postShotErr) = isStillCurrentAndValid(expectedEpoch, anchor)
            if (!postShotOk) {
                commitDroppedOrFailed(expectedEpoch, postShotErr ?: UnreadListEvidenceReason.WINDOW_OR_FOCUS_CHANGED, usedShot = true)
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
            var stateToEmit: UnreadListEvidenceCoordinatorState? = null
            var recordToEmit: UnreadListEvidenceDebugRecord? = null
            synchronized(stateLock) {
                if (!serviceAlive || !overlayVisible) {
                    inFlight = false
                    if (activeJob === coroutineContext[Job]) {
                        activeJob = null
                    }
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
                    if (preDisplayErr != null) {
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
                        )
                        currentState = failState
                        stateToEmit = failState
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
                        )
                        currentState = finalState
                        stateToEmit = finalState
                        recordToEmit = analysis.debugRecord
                    }
                }
            }
            stateToEmit?.let(onUiStateUpdated)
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
    ) {
        var uiToEmit: UnreadListEvidenceCoordinatorState? = null
        var recordToEmit: UnreadListEvidenceDebugRecord? = null
        synchronized(stateLock) {
            if (!serviceAlive || !overlayVisible) {
                inFlight = false
                activeJob = null
                currentState = UnreadListEvidenceCoordinatorState()
                uiToEmit = currentState
                recordToEmit = UnreadListEvidenceDebugRecord(
                    outcome = UnreadListEvidenceOutcome.NONE,
                    reason = if (!serviceAlive) UnreadListEvidenceReason.SERVICE_DESTROYED else UnreadListEvidenceReason.OVERLAY_EXITED,
                    usedWindowScreenshot = usedShot,
                    droppedByStateChange = true,
                )
            } else if (generationEpoch == expectedEpoch && inFlight) {
                inFlight = false
                activeJob = null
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
                )
                currentState = failState
                uiToEmit = failState
                recordToEmit = failRecord
            }
        }
        uiToEmit?.let(onUiStateUpdated)
        recordToEmit?.let(onDebugRecord)
    }

    internal fun snapshotState(): UnreadListEvidenceCoordinatorState = synchronized(stateLock) { currentState }
}
