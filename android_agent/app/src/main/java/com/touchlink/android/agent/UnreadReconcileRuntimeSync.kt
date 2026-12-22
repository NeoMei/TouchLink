package com.touchlink.android.agent

import com.touchlink.android.wechat.UnreadReconcileDiagKind
import com.touchlink.android.wechat.UnreadReconcileDiagState
import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer
import com.touchlink.android.wechat.WeChatListUnreadEvidenceCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates [AgentRuntime] unread-reconcile diagnostics/UI state,
 * [WeChatListUnreadEvidenceCoordinator], [WeChatListUnreadEvidenceCoordinator.UnreadReconcileExpiryScheduler],
 * and floating-hint publishing without holding locks across external calls.
 */
internal class UnreadReconcileRuntimeSync(
    private val scope: CoroutineScope,
    private val a11yConnectedFlow: StateFlow<Boolean>,
    private val coordinator: WeChatListUnreadEvidenceCoordinator,
    private val scheduler: WeChatListUnreadEvidenceCoordinator.UnreadReconcileExpiryScheduler,
    private val publishFloatingHint: (
        visible: Boolean,
        checking: Boolean,
        disclosure: String,
        resultText: String,
        stateSeq: Long,
    ) -> Unit,
) {
    private val publishLock = Any()
    private val publishSeq = AtomicLong(0L)
    private var collectorJob: Job? = null

    private data class CombineEmission(
        val diagRoundId: Long,
        val eligible: Boolean,
    )

    private data class FloatingHintSnapshot(
        val visible: Boolean,
        val checking: Boolean,
        val resultText: String,
        val seq: Long,
    )

    fun start() {
        AgentRuntime.setUnreadReconcileRoundListener { diag ->
            scheduler.onDiagObserved(diag)
            coordinator.syncObservedDiagRound(diag)
        }
        val initialDiag = AgentRuntime.unreadReconcileDiag.value
        scheduler.onDiagObserved(initialDiag)
        coordinator.syncObservedDiagRound(initialDiag)
        collectorJob?.cancel()
        collectorJob = scope.launch {
            combine(
                AgentRuntime.unreadReconcileDiag,
                AgentRuntime.wechatPrimaryVerified,
                AgentRuntime.personalJwtExpired,
                AgentRuntime.unreadListEvidenceUi,
                a11yConnectedFlow,
            ) { diag, primaryVerified, jwtExpired, _, a11yConn ->
                scheduler.onDiagObserved(diag)
                coordinator.syncObservedDiagRound(diag)
                val eligible = a11yConn &&
                    diag.kind == UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT &&
                    diag.anchorWindowId > 0 &&
                    primaryVerified &&
                    !jwtExpired
                CombineEmission(diagRoundId = diag.roundId, eligible = eligible)
            }.collect { emission ->
                if (!emission.eligible) {
                    coordinator.onBindingOrRoundInvalidatedForRound(emission.diagRoundId)
                    if (emission.diagRoundId > 0L) {
                        AgentRuntime.updateUnreadListEvidenceUiStateForRound(
                            expectedRoundId = emission.diagRoundId,
                            expectedRecordedAtMs = 0L,
                            state = AgentRuntime.UnreadListEvidenceUiState(
                                visible = false,
                                checking = false,
                                outcome = WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceOutcome.NONE,
                                resultText = "",
                            ),
                        )
                    }
                }
                publishFloatingHintFromRuntime()
            }
        }
    }

    fun onCoordinatorUiStateUpdated(
        coordState: WeChatListUnreadEvidenceCoordinator.UnreadListEvidenceCoordinatorState,
    ) {
        val diag = AgentRuntime.unreadReconcileDiag.value
        if (coordState.diagRoundId > 0L && diag.roundId != coordState.diagRoundId) {
            return
        }
        val eligible = a11yConnectedFlow.value &&
            diag.kind == UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT &&
            diag.anchorWindowId > 0 &&
            AgentRuntime.wechatPrimaryVerified.value &&
            !AgentRuntime.personalJwtExpired.value
        val cleared = !coordState.checking &&
            coordState.outcome == WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceOutcome.NONE
        if (!eligible || cleared) {
            AgentRuntime.updateUnreadListEvidenceUiStateForRound(
                expectedRoundId = coordState.diagRoundId,
                expectedRecordedAtMs = coordState.diagRecordedAtMs,
                state = AgentRuntime.UnreadListEvidenceUiState(
                    visible = eligible,
                    checking = false,
                    outcome = WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceOutcome.NONE,
                    reason = coordState.reason,
                    resultText = "",
                ),
            )
        } else {
            AgentRuntime.updateUnreadListEvidenceUiStateForRound(
                expectedRoundId = coordState.diagRoundId,
                expectedRecordedAtMs = coordState.diagRecordedAtMs,
                state = AgentRuntime.UnreadListEvidenceUiState(
                    visible = true,
                    checking = coordState.checking,
                    outcome = coordState.outcome,
                    reason = coordState.reason,
                    resultText = coordState.statusText,
                ),
            )
        }
    }

    fun onExpiredDiagCleared(expiredDiag: UnreadReconcileDiagState) {
        coordinator.onRoundExpired(expiredDiag)
        publishFloatingHintFromRuntime()
    }

    fun publishFloatingHintFromRuntime() {
        val snap = synchronized(publishLock) {
            val diag = AgentRuntime.unreadReconcileDiag.value
            val primaryVerified = AgentRuntime.wechatPrimaryVerified.value
            val jwtExpired = AgentRuntime.personalJwtExpired.value
            val evidenceUi = AgentRuntime.unreadListEvidenceUi.value
            val a11yConn = a11yConnectedFlow.value
            val eligible = a11yConn &&
                diag.kind == UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT &&
                diag.anchorWindowId > 0 &&
                primaryVerified &&
                !jwtExpired
            val sameRoundUi = evidenceUi.diagRoundId == diag.roundId
            FloatingHintSnapshot(
                visible = eligible,
                checking = eligible && sameRoundUi && evidenceUi.checking,
                resultText = if (eligible && sameRoundUi) evidenceUi.resultText else "",
                seq = publishSeq.incrementAndGet(),
            )
        }
        publishFloatingHint(
            snap.visible,
            snap.checking,
            WeChatListUnreadEvidenceAnalyzer.TEXT_LOCAL_ONLY_DISCLOSURE,
            snap.resultText,
            snap.seq,
        )
    }

    fun stop() {
        AgentRuntime.setUnreadReconcileRoundListener(null)
        collectorJob?.cancel()
        collectorJob = null
        scheduler.shutdown()
    }
}
