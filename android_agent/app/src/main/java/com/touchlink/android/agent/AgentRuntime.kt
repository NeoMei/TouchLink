package com.touchlink.android.agent

import android.content.Context
import android.os.Build
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.ble.EspAgentBleClient
import com.touchlink.android.exec.CollectedObservation
import com.touchlink.android.model.BleConnState
import com.touchlink.android.model.LogLine
import com.touchlink.android.model.WsConnState
import com.touchlink.android.wechat.VerificationReceipt
import com.touchlink.android.wechat.LiveReceptionStatus
import com.touchlink.android.wechat.LiveReceptionStepResult
import com.touchlink.android.wechat.OBSERVE_PURPOSE_UNREAD_RECONCILE
import com.touchlink.android.wechat.UNREAD_RECONCILE_DIAG_TTL_MS
import com.touchlink.android.wechat.UnreadReconcileBindingEpoch
import com.touchlink.android.wechat.UnreadReconcileDiagKind
import com.touchlink.android.wechat.UnreadReconcileDiagState
import com.touchlink.android.wechat.WeChatInAppAccountDetector
import com.touchlink.android.wechat.WeChatIsolationController
import com.touchlink.android.wechat.WeChatManagedProfileState
import com.touchlink.android.wechat.WeChatPrivacySanitizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AgentRuntime {
    @Volatile var lastDutyTickElapsedMs = 0L
    @Volatile var lastWeChatScanElapsedMs = 0L
    @Volatile
    private var bleClient: EspAgentBleClient? = null

    private val _sessionActive = MutableStateFlow(false)
    val sessionActive: StateFlow<Boolean> = _sessionActive.asStateFlow()

    private val _remoteActive = MutableStateFlow(false)
    val remoteActive: StateFlow<Boolean> = _remoteActive.asStateFlow()

    private val _wsState = MutableStateFlow(WsConnState.DISCONNECTED)
    val wsState: StateFlow<WsConnState> = _wsState.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _devicePaused = MutableStateFlow(false)
    val devicePaused: StateFlow<Boolean> = _devicePaused.asStateFlow()

    private val _wechatPrimaryVerified = MutableStateFlow(false)
    val wechatPrimaryVerified: StateFlow<Boolean> = _wechatPrimaryVerified.asStateFlow()

    private val _wechatVerifiedId = MutableStateFlow("")
    val wechatVerifiedId: StateFlow<String> = _wechatVerifiedId.asStateFlow()

    private val _wechatBackfillStatus = MutableStateFlow("尚未执行单聊核对/补收")
    val wechatBackfillStatus: StateFlow<String> = _wechatBackfillStatus.asStateFlow()

    private val _wechatContactVerified = MutableStateFlow(false)
    val wechatContactVerified: StateFlow<Boolean> = _wechatContactVerified.asStateFlow()

    private val _wechatContactStableId = MutableStateFlow("")
    val wechatContactStableId: StateFlow<String> = _wechatContactStableId.asStateFlow()

    private val _wechatContactDisplayName = MutableStateFlow("")
    val wechatContactDisplayName: StateFlow<String> = _wechatContactDisplayName.asStateFlow()

    private val _lastVerificationReceipt = MutableStateFlow("")
    val lastVerificationReceipt: StateFlow<String> = _lastVerificationReceipt.asStateFlow()

    internal fun recordVerificationReceipt(receipt: VerificationReceipt) {
        _lastVerificationReceipt.value = "${timeFmt.get()!!.format(Date())}  ${receipt.message}"
    }

    private val _wechatContactVerifyStatus = MutableStateFlow("未核验联系人微信号")
    val wechatContactVerifyStatus: StateFlow<String> = _wechatContactVerifyStatus.asStateFlow()

    private val _wechatContactServerConfirmed = MutableStateFlow(false)
    val wechatContactServerConfirmed: StateFlow<Boolean> = _wechatContactServerConfirmed.asStateFlow()

    private val _wechatContactRole = MutableStateFlow("")
    val wechatContactRole: StateFlow<String> = _wechatContactRole.asStateFlow()

    private val _wechatLiveStatus = MutableStateFlow(LiveReceptionStatus.IDLE)
    val wechatLiveStatus: StateFlow<LiveReceptionStatus> = _wechatLiveStatus.asStateFlow()

    private val _wechatLiveStatusText = MutableStateFlow("尚未开启当前会话实时接待")
    val wechatLiveStatusText: StateFlow<String> = _wechatLiveStatusText.asStateFlow()

    private val _wechatLiveDeliveredCount = MutableStateFlow(0)
    val wechatLiveDeliveredCount: StateFlow<Int> = _wechatLiveDeliveredCount.asStateFlow()

    private val _wechatLivePendingCount = MutableStateFlow(0)
    val wechatLivePendingCount: StateFlow<Int> = _wechatLivePendingCount.asStateFlow()

    private val _wechatLiveInterruptedUnconfirmedCount = MutableStateFlow(0)
    val wechatLiveInterruptedUnconfirmedCount: StateFlow<Int> = _wechatLiveInterruptedUnconfirmedCount.asStateFlow()

    private val _wechatManagedProfile = MutableStateFlow(WeChatManagedProfileState())
    val wechatManagedProfile: StateFlow<WeChatManagedProfileState> = _wechatManagedProfile.asStateFlow()

    private val _personalJwtExpired = MutableStateFlow(false)
    val personalJwtExpired: StateFlow<Boolean> = _personalJwtExpired.asStateFlow()

    internal data class UnreadListEvidenceUiState(
        val visible: Boolean = false,
        val checking: Boolean = false,
        val outcome: com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceOutcome =
            com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceOutcome.NONE,
        val reason: com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason =
            com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason.NONE,
        val actionLabel: String =
            com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.TEXT_ACTION_CHECK_UNREAD_HINT,
        val disclosureText: String =
            com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.TEXT_LOCAL_ONLY_DISCLOSURE,
        val resultText: String = "",
        val diagRoundId: Long = 0L,
    )

    private val unreadReconcileLock = Any()
    private var unreadSubscriptionId: String = ""
    private var unreadDeviceId: String = ""
    private var unreadBindingVersion: Int = 0
    private var unreadPrimaryWechatId: String = ""
    private var unreadBindingIdentityEpoch: Long = 0L
    private var unreadWsSessionEpoch: Long = 0L
    private var unreadLoginEpoch: Long = 0L
    private var unreadDiagRoundSeq: Long = 0L
    private val _unreadReconcileDiag = MutableStateFlow(UnreadReconcileDiagState())
    internal val unreadReconcileDiag: StateFlow<UnreadReconcileDiagState> = _unreadReconcileDiag.asStateFlow()
    private val _unreadListEvidenceUi = MutableStateFlow(UnreadListEvidenceUiState())
    internal val unreadListEvidenceUi: StateFlow<UnreadListEvidenceUiState> = _unreadListEvidenceUi.asStateFlow()

    @Volatile
    private var unreadRoundChangeListener: ((UnreadReconcileDiagState) -> Unit)? = null

    internal fun setUnreadReconcileRoundListener(listener: ((UnreadReconcileDiagState) -> Unit)?) {
        unreadRoundChangeListener = listener
    }

    private fun notifyUnreadRoundListenerCurrent() {
        val listener = unreadRoundChangeListener ?: return
        val latest = synchronized(unreadReconcileLock) { _unreadReconcileDiag.value }
        listener.invoke(latest)
    }

    @Volatile
    private var sensitiveValuesSnapshot: Set<String> = emptySet()

    private val _activeTaskId = MutableStateFlow<String?>(null)
    val activeTaskId: StateFlow<String?> = _activeTaskId.asStateFlow()

    private val _statusText = MutableStateFlow("空闲")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private val _currentPlan = MutableStateFlow<List<String>>(emptyList())
    val currentPlan: StateFlow<List<String>> = _currentPlan.asStateFlow()

    private val _lastThought = MutableStateFlow("")
    val lastThought: StateFlow<String> = _lastThought.asStateFlow()

    private val _logs = MutableStateFlow<List<LogLine>>(emptyList())
    val logs: StateFlow<List<LogLine>> = _logs.asStateFlow()

    private val logLock = Any()
    private val timeFmt = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss", Locale.US) }

    fun setDevicePaused(paused: Boolean) {
        _devicePaused.value = paused
        if (paused) {
            WeChatIsolationController.liveEngine.clearSwitchCheckpoints()
        }
    }

    fun setWechatVerification(
        verified: Boolean,
        wechatId: String,
        preserveUnreadReconcileDiag: Boolean = false,
    ) {
        val prevVerified = _wechatPrimaryVerified.value
        val prevId = _wechatVerifiedId.value
        _wechatPrimaryVerified.value = verified
        _wechatVerifiedId.value = if (verified) wechatId else ""
        if (!verified) {
            _wechatContactVerified.value = false
            _wechatContactStableId.value = ""
            _wechatContactDisplayName.value = ""
            _wechatContactServerConfirmed.value = false
            _wechatContactRole.value = ""
        }
        if ((prevVerified && !verified && !preserveUnreadReconcileDiag) ||
            (verified && prevId.isNotBlank() && prevId != wechatId)
        ) {
            resetUnreadReconcileDiag()
        }
    }

    fun setWechatContactVerification(
        verified: Boolean,
        stableId: String,
        displayName: String,
        serverConfirmed: Boolean = false,
        roleWire: String = "",
    ) {
        _wechatContactVerified.value = verified
        _wechatContactStableId.value = if (verified) stableId else ""
        _wechatContactDisplayName.value = if (verified) displayName else ""
        _wechatContactServerConfirmed.value = verified && serverConfirmed
        _wechatContactRole.value = if (verified) roleWire else ""
    }

    fun setWechatLiveState(res: LiveReceptionStepResult) {
        _wechatLiveStatus.value = res.status
        _wechatLiveStatusText.value = res.messageZh
        _wechatLiveDeliveredCount.value = res.deliveredCount
        _wechatLivePendingCount.value = res.pendingCount
        _wechatLiveInterruptedUnconfirmedCount.value = res.unconfirmedCountAtInterruption
    }

    fun setWechatContactVerifyStatus(msg: String) {
        _wechatContactVerifyStatus.value = msg
    }

    fun setWechatBackfillStatus(msg: String) {
        _wechatBackfillStatus.value = msg
    }

    fun setWechatManagedProfile(state: WeChatManagedProfileState) {
        val old = _wechatManagedProfile.value
        val changed = old.subscriptionId != state.subscriptionId || old.bindingVersion != state.bindingVersion ||
            old.wechatId != state.wechatId || old.deviceId != state.deviceId || old.active != state.active
        if (changed) _lastVerificationReceipt.value = ""
        _wechatManagedProfile.value = state
        synchronized(unreadReconcileLock) {
            if (state.active) {
                updateBindingEpochIdentityLocked(
                    subscriptionId = state.subscriptionId,
                    deviceId = state.deviceId,
                    bindingVersion = state.bindingVersion,
                    primaryWechatId = state.wechatId,
                )
            } else if (old.active) {
                updateBindingEpochIdentityLocked(
                    subscriptionId = "",
                    deviceId = state.deviceId,
                    bindingVersion = 0,
                    primaryWechatId = "",
                )
            }
        }
    }

    fun setPersonalJwtExpired(expired: Boolean) {
        val wasExpired = _personalJwtExpired.value
        _personalJwtExpired.value = expired
        if (expired && !wasExpired) {
            bumpLoginEpoch()
        }
    }

    private fun clearUnreadReconcileDiagAndEvidenceLocked() {
        unreadDiagRoundSeq++
        _unreadReconcileDiag.value = UnreadReconcileDiagState(roundId = unreadDiagRoundSeq)
        _unreadListEvidenceUi.value = UnreadListEvidenceUiState(diagRoundId = unreadDiagRoundSeq)
    }

    internal fun updateUnreadListEvidenceUiState(state: UnreadListEvidenceUiState) {
        synchronized(unreadReconcileLock) {
            _unreadListEvidenceUi.value = state
        }
    }

    internal fun updateUnreadListEvidenceUiStateForRound(
        expectedRoundId: Long,
        expectedRecordedAtMs: Long,
        state: UnreadListEvidenceUiState,
    ): Boolean {
        synchronized(unreadReconcileLock) {
            val curDiag = _unreadReconcileDiag.value
            if (curDiag.kind != UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT ||
                (expectedRoundId > 0L && curDiag.roundId != expectedRoundId) ||
                (expectedRecordedAtMs > 0L && curDiag.recordedAtMs != expectedRecordedAtMs) ||
                (expectedRoundId <= 0L && curDiag.roundId > 0L)
            ) {
                return false
            }
            val isCleared = !state.checking &&
                state.outcome == com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceOutcome.NONE
            if (isCleared) {
                val eligibleNow = state.visible && curDiag.kind == UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT
                _unreadListEvidenceUi.value = UnreadListEvidenceUiState(
                    visible = eligibleNow,
                    checking = false,
                    outcome = com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceOutcome.NONE,
                    reason = state.reason,
                    resultText = "",
                    diagRoundId = curDiag.roundId,
                )
                return true
            }
            _unreadListEvidenceUi.value = state.copy(diagRoundId = curDiag.roundId)
            return true
        }
    }

    internal fun clearUnreadListEvidenceUiState() {
        synchronized(unreadReconcileLock) {
            _unreadListEvidenceUi.value = UnreadListEvidenceUiState()
        }
    }

    private fun currentBindingEpochLocked(): UnreadReconcileBindingEpoch = UnreadReconcileBindingEpoch(
        subscriptionId = unreadSubscriptionId,
        deviceId = unreadDeviceId,
        bindingVersion = unreadBindingVersion,
        primaryWechatId = unreadPrimaryWechatId,
        bindingIdentityEpoch = unreadBindingIdentityEpoch,
        wsSessionEpoch = unreadWsSessionEpoch,
        loginEpoch = unreadLoginEpoch,
    )

    private fun updateBindingEpochIdentityLocked(
        subscriptionId: String,
        deviceId: String,
        bindingVersion: Int,
        primaryWechatId: String,
    ) {
        val s = subscriptionId.trim()
        val d = deviceId.trim()
        val v = bindingVersion.coerceAtLeast(0)
        val w = primaryWechatId.trim()
        if (s != unreadSubscriptionId || d != unreadDeviceId || v != unreadBindingVersion || w != unreadPrimaryWechatId) {
            unreadSubscriptionId = s
            unreadDeviceId = d
            unreadBindingVersion = v
            unreadPrimaryWechatId = w
            unreadBindingIdentityEpoch++
            clearUnreadReconcileDiagAndEvidenceLocked()
        }
    }

    internal fun updateBindingEpochIdentity(
        subscriptionId: String,
        deviceId: String,
        bindingVersion: Int,
        primaryWechatId: String,
    ) {
        synchronized(unreadReconcileLock) {
            updateBindingEpochIdentityLocked(subscriptionId, deviceId, bindingVersion, primaryWechatId)
        }
    }

    internal fun bumpWsSessionEpoch() {
        synchronized(unreadReconcileLock) {
            unreadWsSessionEpoch++
            clearUnreadReconcileDiagAndEvidenceLocked()
        }
    }

    internal fun bumpLoginEpoch() {
        synchronized(unreadReconcileLock) {
            unreadLoginEpoch++
            clearUnreadReconcileDiagAndEvidenceLocked()
        }
    }

    internal fun resetUnreadReconcileDiag() {
        synchronized(unreadReconcileLock) {
            clearUnreadReconcileDiagAndEvidenceLocked()
        }
    }

    internal fun onAccessibilityConnectedChanged(connected: Boolean) {
        synchronized(unreadReconcileLock) {
            val cur = _unreadReconcileDiag.value
            if (!connected || cur.kind == UnreadReconcileDiagKind.A11Y_DISABLED) {
                clearUnreadReconcileDiagAndEvidenceLocked()
            }
        }
    }

    internal fun captureUnreadReconcileBindingEpoch(): UnreadReconcileBindingEpoch =
        synchronized(unreadReconcileLock) { currentBindingEpochLocked() }

    internal fun recordUnreadReconcileObservation(
        purpose: String,
        includeTree: Boolean,
        hasA11y: Boolean,
        obs: CollectedObservation,
        nowMs: Long = System.currentTimeMillis(),
        expectedBindingEpoch: UnreadReconcileBindingEpoch? = null,
    ): Boolean {
        if (!includeTree) return false
        val cleanPurpose = purpose.trim()
        if (cleanPurpose != OBSERVE_PURPOSE_UNREAD_RECONCILE) {
            // Never attribute other RPCs or other apps' empty trees to unread reconciliation;
            // only clear an existing zero-child hint if live WeChat now exposes nodes.
            val snap = obs.snapshot
            if (snap != null && WeChatInAppAccountDetector.isWeChatPackage(snap.pkg) && snap.nodes.isNotEmpty()) {
                onLiveWindowOrContentObserved(
                    pkg = snap.pkg,
                    activity = snap.activity,
                    windowId = obs.windowId,
                    nodeCount = snap.nodes.size,
                    isWeChatAllowed = !obs.envelope.optBoolean("isolation_blocked", false),
                    isOwnApp = false,
                    nowMs = nowMs,
                )
            }
            return false
        }
        var shouldNotifyListener = false
        synchronized(unreadReconcileLock) {
            if (expectedBindingEpoch != null && expectedBindingEpoch != currentBindingEpochLocked()) {
                return false
            }
            val pkg = obs.envelope.optString("pkg", "").trim()
            val activity = obs.envelope.optString("activity", "").trim()
            val winSource = obs.envelope.optString("wechat_window_source", "").trim()
            val isoBlocked = obs.envelope.optBoolean("isolation_blocked", false)
            val blockCode = obs.envelope.optString("block_error_code", "").trim()
            val nodeCount = obs.envelope.optJSONArray("nodes")?.length()
                ?: obs.envelope.optInt("node_count", 0)
            val kind = when {
                !hasA11y || blockCode == "A11Y_DISABLED" || blockCode == "A11Y_OFF" ->
                    UnreadReconcileDiagKind.A11Y_DISABLED
                isoBlocked || !WeChatInAppAccountDetector.isWeChatPackage(pkg) || winSource != "primary_verified" ->
                    UnreadReconcileDiagKind.WINDOW_OR_ACCOUNT_SWITCHED
                nodeCount > 0 -> {
                    clearUnreadReconcileDiagAndEvidenceLocked()
                    shouldNotifyListener = true
                    null
                }
                else -> {
                    val stats = obs.treeDiagStats
                    val isZeroChildRoot = stats != null &&
                        stats.rootNonNullCount > 0 &&
                        stats.rootZeroChildCount > 0 &&
                        stats.extractedNodeCount == 0
                    if (isZeroChildRoot) {
                        UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT
                    } else {
                        UnreadReconcileDiagKind.WINDOW_OR_ACCOUNT_SWITCHED
                    }
                }
            }
            if (kind != null) {
                val nextRoundId = ++unreadDiagRoundSeq
                _unreadListEvidenceUi.value = UnreadListEvidenceUiState(diagRoundId = nextRoundId)
                _unreadReconcileDiag.value = UnreadReconcileDiagState(
                    kind = kind,
                    roundId = nextRoundId,
                    bindingEpoch = currentBindingEpochLocked(),
                    anchorPkg = pkg,
                    anchorWindowId = obs.windowId,
                    anchorActivity = activity,
                    recordedAtMs = nowMs,
                    expiresAtMs = nowMs + UNREAD_RECONCILE_DIAG_TTL_MS,
                )
                shouldNotifyListener = true
            }
        }
        if (shouldNotifyListener) {
            notifyUnreadRoundListenerCurrent()
        }
        return true
    }

    internal fun onLiveWindowOrContentObserved(
        pkg: String,
        activity: String,
        windowId: Int,
        nodeCount: Int,
        isWeChatAllowed: Boolean,
        isOwnApp: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(unreadReconcileLock) {
            val cur = _unreadReconcileDiag.value
            if (cur.kind == UnreadReconcileDiagKind.NONE) return
            if (nowMs >= cur.expiresAtMs ||
                nowMs < cur.recordedAtMs ||
                cur.bindingEpoch != currentBindingEpochLocked()
            ) {
                clearUnreadReconcileDiagAndEvidenceLocked()
                return
            }
            if (isOwnApp) {
                return
            }
            val cleanPkg = pkg.trim()
            if (WeChatInAppAccountDetector.isWeChatPackage(cleanPkg)) {
                val windowMoved = windowId > 0 && cur.anchorWindowId > 0 && windowId != cur.anchorWindowId
                val activityMoved = activity.isNotBlank() && cur.anchorActivity.isNotBlank() && activity != cur.anchorActivity
                if (!isWeChatAllowed || nodeCount > 0 || windowMoved || activityMoved) {
                    clearUnreadReconcileDiagAndEvidenceLocked()
                }
            } else if (cleanPkg.isNotBlank()) {
                clearUnreadReconcileDiagAndEvidenceLocked()
            }
        }
    }

    private fun isUnreadReconcileDiagExpiredOrStaleLocked(
        cur: UnreadReconcileDiagState,
        nowMs: Long,
    ): Boolean = cur.kind == UnreadReconcileDiagKind.NONE ||
        nowMs >= cur.expiresAtMs ||
        nowMs < cur.recordedAtMs ||
        cur.bindingEpoch != currentBindingEpochLocked() ||
        cur.kind == UnreadReconcileDiagKind.A11Y_DISABLED

    internal fun evaluateUnreadReconcileDiagForUi(
        a11yConnected: Boolean,
        diag: UnreadReconcileDiagState,
        nowMs: Long = System.currentTimeMillis(),
    ): UnreadReconcileDiagState = synchronized(unreadReconcileLock) {
        if (!a11yConnected) {
            return@synchronized UnreadReconcileDiagState(kind = UnreadReconcileDiagKind.A11Y_DISABLED)
        }
        if (diag.kind == UnreadReconcileDiagKind.NONE) return@synchronized diag
        if (isUnreadReconcileDiagExpiredOrStaleLocked(diag, nowMs)) {
            return@synchronized UnreadReconcileDiagState()
        }
        diag
    }

    internal fun pruneExpiredUnreadReconcileDiag(nowMs: Long = System.currentTimeMillis()): Boolean {
        synchronized(unreadReconcileLock) {
            val cur = _unreadReconcileDiag.value
            if (cur.kind == UnreadReconcileDiagKind.NONE) return false
            if (isUnreadReconcileDiagExpiredOrStaleLocked(cur, nowMs)) {
                clearUnreadReconcileDiagAndEvidenceLocked()
                return true
            }
            return false
        }
    }

    internal fun pruneExpiredUnreadReconcileDiagIfMatching(
        expectedDiag: UnreadReconcileDiagState,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        synchronized(unreadReconcileLock) {
            val cur = _unreadReconcileDiag.value
            if (cur.kind == UnreadReconcileDiagKind.NONE) return false
            if (cur != expectedDiag) {
                return false
            }
            if (isUnreadReconcileDiagExpiredOrStaleLocked(cur, nowMs)) {
                clearUnreadReconcileDiagAndEvidenceLocked()
                return true
            }
            return false
        }
    }

    internal fun resolveEffectiveUnreadReconcileDiag(
        a11yConnected: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): UnreadReconcileDiagState {
        synchronized(unreadReconcileLock) {
            if (!a11yConnected) {
                return UnreadReconcileDiagState(kind = UnreadReconcileDiagKind.A11Y_DISABLED)
            }
            val cur = _unreadReconcileDiag.value
            if (cur.kind == UnreadReconcileDiagKind.NONE) return cur
            if (isUnreadReconcileDiagExpiredOrStaleLocked(cur, nowMs)) {
                clearUnreadReconcileDiagAndEvidenceLocked()
                return _unreadReconcileDiag.value
            }
            return cur
        }
    }

    fun updateSensitiveContext(vararg values: String) {
        sensitiveValuesSnapshot = values
            .map { it.trim() }
            .filter { it.length >= 3 }
            .toSet()
    }

    fun ble(context: Context): EspAgentBleClient {
        return bleClient ?: synchronized(this) {
            bleClient ?: EspAgentBleClient(context.applicationContext).also { bleClient = it }
        }
    }

    fun setSessionActive(active: Boolean) {
        val wasActive = _sessionActive.value
        _sessionActive.value = active
        if (!active) {
            _isRunning.value = false
            if (wasActive) bumpWsSessionEpoch()
        }
    }

    fun setRemoteActive(active: Boolean) {
        val wasActive = _remoteActive.value
        _remoteActive.value = active
        if (!active) {
            _wsState.value = WsConnState.DISCONNECTED
            _activeTaskId.value = null
            _isRunning.value = false
            if (wasActive) bumpWsSessionEpoch()
        }
    }

    fun setWsState(state: WsConnState) {
        _wsState.value = state
    }

    fun setActiveTask(taskId: String?) {
        _activeTaskId.value = taskId
        _isRunning.value = !taskId.isNullOrBlank()
    }

    fun setRunning(running: Boolean, status: String = if (running) "运行中" else "空闲") {
        _isRunning.value = running
        _statusText.value = status
    }

    fun setStatus(status: String) {
        _statusText.value = status
    }

    fun setPlanAndThought(plan: List<String>, thought: String) {
        if (plan.isNotEmpty()) _currentPlan.value = plan
        if (thought.isNotBlank()) _lastThought.value = thought
    }

    fun clearPlanState() {
        _currentPlan.value = emptyList()
        _lastThought.value = ""
    }

    fun currentCapabilities(context: Context, mediaProjectionActive: Boolean): List<String> {
        val ble = ble(context)
        val a11yOn = AgentAccessibilityService.connected.value
        val bleReady = ble.state.value == BleConnState.READY
        val touchReady = ble.espTouchReady.value
        return buildList {
            add("intent")
            add("safety_gate")
            if (a11yOn) {
                add("a11y")
                add("read_list")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    add("a11y_screenshot")
                    add("ocr")
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add("a11y_ime")
                }
            } else {
                add("clean_os")
            }
            if (mediaProjectionActive) {
                add("media_projection")
                if (!contains("ocr")) add("ocr")
            }
            if (bleReady) {
                add("esp32_hid")
                if (touchReady) add("esp32_touch")
                if (ble.espMultitouchReady.value) add("esp32_multitouch")
            }
            val wechatReport = WeChatIsolationController.evaluateCapabilities(context, a11yOn)
            for (cap in wechatReport.capabilities) {
                if (!contains(cap)) add(cap)
            }
        }
    }

    fun log(tag: String, message: String) {
        val safeMsg = WeChatPrivacySanitizer.redact(message, sensitiveValuesSnapshot)
        runCatching { android.util.Log.i("TouchLink", "[$tag] $safeMsg") }
        val entry = LogLine(
            time = timeFmt.get()!!.format(Date()),
            tag = tag,
            message = safeMsg,
        )
        synchronized(logLock) {
            val cur = _logs.value
            val next = if (cur.size >= 200) cur.drop(cur.size - 199) + entry else cur + entry
            _logs.value = next
        }
    }

    fun clearLogs() {
        synchronized(logLock) {
            _logs.value = emptyList()
        }
    }
}
