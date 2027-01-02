package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import org.json.JSONObject

class WeChatGuardEngine(
    initialConfig: WeChatIsolationConfig = WeChatIsolationConfig(),
) {
    private val lock = Any()

    private var config: WeChatIsolationConfig = initialConfig
    private var profileProbe: ProfileProbeSnapshot = ProfileProbeSnapshot()
    private var notificationListenerConnected: Boolean = false
    private var foreignNotificationObserved: Boolean = false
    private var dualAppChooserObserved: Boolean = false
    private var osWindowUserIsolationSupported: Boolean = false
    private var verifiedStableContactIdAvailable: Boolean = false

    private var currentPkg: String = ""
    private var currentActivity: String = ""
    private var currentWindowId: Int = -1
    private var currentSource: WeChatWindowSource = WeChatWindowSource.NON_WECHAT
    private var lastObservedNodes: List<UiNodeSummary> = emptyList()

    private data class OcrConsentSnapshot(
        val expectedWindowId: Int,
        val currentSource: WeChatWindowSource,
        val verifiedPrimaryWindowId: Int?,
        val verifiedPrimaryWechatId: String,
        val verifiedPrimaryWechatName: String,
        val verifiedPrimaryAtMs: Long,
        val verifiedPrimaryByOcr: Boolean,
        val pendingVerificationFlow: PendingVerificationFlow?,
        val verifiedContactSession: VerifiedContactSession?,
        val verifiedStableContactIdAvailable: Boolean,
        val liveReceptionContinuityActive: Boolean,
        val boundWechatId: String,
        val subscriptionId: String,
        val bindingVersion: Int?,
        val managedProfileActive: Boolean,
        val createdAtMs: Long,
        val expiresAtMs: Long,
        val consentActivityWindowId: Int? = null,
        val confirmedBridgeWindowIds: Set<Int> = emptySet(),
        val projectionDialogId: Int? = null,
        val projectionDialogActivity: String = "",
        val confirmedProjectionWindowIds: Set<Int> = emptySet(),
        val confirmedAppSelectorWindowIds: Set<Int> = emptySet(),
        val confirmedAppSelectorActivity: String = "",
        val verificationEpoch: Long = 0L,
        val transientUnreadableStartedAtMs: Long? = null,
        val transientUnreadableWindowId: Int? = null,
        val activeTransientOrigin: OcrTransientWindowOrigin = OcrTransientWindowOrigin.NONE,
        val transientUnreadableOrigin: OcrTransientWindowOrigin = OcrTransientWindowOrigin.NONE,
        val transientMonotonicFloorMs: Long? = null,
        val firstReadableCheckBucket: OcrReadableCheckBucket = OcrReadableCheckBucket.NONE,
        val firstReadableCheckTrigger: OcrConsentTriggerPath = OcrConsentTriggerPath.NONE,
        val consentSessionId: Long = 0L,
        val transientDeferralSeq: Long = 0L,
        val systemConsentConfirmed: Boolean = false,
        val consentOcrMode: String = "",
        val consentResultAtMs: Long? = null,
        val preResultSelectorDisappearedWait: Boolean = false,
        val requiresSoleReadablePrimaryOnRestore: Boolean = false,
        val requiresConfirmedSystemProjectionOnRestore: Boolean = false,
        val bridgeConfirmedAtMs: Long? = null,
    )

    companion object {
        internal const val OCR_CONSENT_TRANSIENT_UNREADABLE_GRACE_MS = 1_500L
        // verify_step (explicit one-time user contact verification) returns from the system app selector
        // on ColorOS where the WeChat A11y tree can stay unreadable for 2-5s after window focus returns.
        internal const val VERIFY_STEP_TRANSIENT_GRACE_MS = 8_000L
        internal const val AUTO_LOCK_WALL_CLOCK_MS: Long = Long.MIN_VALUE
    }

    private fun transientGraceMsFor(snap: OcrConsentSnapshot?): Long =
        if (snap?.consentOcrMode?.trim() == "verify_step") VERIFY_STEP_TRANSIENT_GRACE_MS
        else OCR_CONSENT_TRANSIENT_UNREADABLE_GRACE_MS

    private fun resolveWallNow(rawNowMs: Long): Long =
        if (rawNowMs == AUTO_LOCK_WALL_CLOCK_MS) System.currentTimeMillis() else rawNowMs

    private fun resolveInputLocked(raw: WindowObservationInput): WindowObservationInput =
        if (raw.sampleGuardNowInsideLock || raw.nowMs == AUTO_LOCK_WALL_CLOCK_MS) {
            raw.copy(nowMs = System.currentTimeMillis(), sampleGuardNowInsideLock = false)
        } else {
            raw
        }

    enum class LiveTimingMode {
        NONE,
        LIVE_BASELINE,
        LIVE_INCREMENT,
        OTHER,
    }

    enum class LiveTimingSite {
        NONE,
        LIVE_PROBE,
        BEFORE_CAPTURE_1,
        BEFORE_CAPTURE_2,
        AFTER_CAPTURE,
        POST_CAPTURE_CHECK,
        SUSPENSION_CHECK,
        FOREGROUND_OR_WINDOW,
        PASSIVE_PROBE,
        VISIBLE_WINDOWS_ASSESSMENT,
        OWN_WINDOW_CONFIRM,
        RESTORE,
        OTHER,
    }

    enum class LiveProbeOutcome {
        NONE,
        STILL_UNREADABLE,
        UNFOCUSED,
        CLEARED_READABLE,
        REJECTED,
    }

    enum class LiveConsentResultCallback {
        NONE,
        RESULT_OK,
        CANCELLED_OR_EMPTY,
    }

    enum class LiveResultRegisterFailure {
        NONE,
        INVALID_MODE,
        NO_SNAPSHOT,
        CLONE_OR_CHOOSER,
        FLOW_OR_EPOCH_MISMATCH,
        CONFIG_CHANGED,
        OWN_WINDOW_CONFLICT,
        MODE_MISMATCH,
        EXPIRED,
        CLOCK_ROLLBACK,
        TRANSIENT_TIMEOUT,
    }

    enum class LiveTimeoutRelativePhase {
        NONE,
        BEFORE_RESULT_CALLBACK,
        AFTER_RESULT_REJECTED,
        AFTER_RESULT_CONFIRMED,
    }

    enum class LivePreResultRecheckOutcome {
        NONE,
        CLEARED_SYSTEM_WAITING,
        CLEARED_PRIMARY_READABLE,
        STILL_UNREADABLE,
        REJECTED,
    }

    private data class LiveTimingState(
        val consentSessionId: Long = 0L,
        val mode: LiveTimingMode = LiveTimingMode.NONE,
        val createdAtMs: Long? = null,
        val consentResultAtMs: Long? = null,
        val firstTransientAtMs: Long? = null,
        val foregroundServiceEnteredAtMs: Long? = null,
        val liveProbeAtMs: Long? = null,
        val liveProbeOutcome: LiveProbeOutcome = LiveProbeOutcome.NONE,
        val preCheck1AtMs: Long? = null,
        val preCheck2AtMs: Long? = null,
        val afterCheckAtMs: Long? = null,
        val postCheckAtMs: Long? = null,
        val timeoutSite: LiveTimingSite = LiveTimingSite.NONE,
        val readableProofObserved: Boolean = false,
        val readableSite: LiveTimingSite = LiveTimingSite.NONE,
        val consentResultCallback: LiveConsentResultCallback = LiveConsentResultCallback.NONE,
        val resultRegisterFailure: LiveResultRegisterFailure = LiveResultRegisterFailure.NONE,
        val timeoutRelativePhase: LiveTimeoutRelativePhase = LiveTimeoutRelativePhase.NONE,
        val preResultRecheckOutcome: LivePreResultRecheckOutcome = LivePreResultRecheckOutcome.NONE,
    )

    enum class OcrConsentTimingFailureKind {
        NONE,
        TIMEOUT,
        CLOCK_ROLLBACK,
    }

    enum class OcrTransientWindowOrigin {
        NONE,
        EXPECTED_PRIMARY,
        CONFIRMED_SYSTEM,
        BRIDGE_TO_SYSTEM_PENDING,
    }

    enum class OcrReadableCheckBucket {
        NONE,
        WITHIN_500MS,
        WITHIN_1500MS,
        AFTER_1500MS,
        BEFORE_START,
    }

    internal data class OcrPreSampleContext(
        val hadActiveSnapshot: Boolean,
        val consentSessionId: Long = 0L,
        val transientDeferralSeq: Long = 0L,
        val expectedWindowId: Int = -1,
        val flowId: String = "",
        val verificationEpoch: Long = -1L,
        val transientStartedAtMs: Long? = null,
        val floorAtSampleStartMs: Long? = null,
        val activeTransientOrigin: OcrTransientWindowOrigin = OcrTransientWindowOrigin.NONE,
        val observedPkgAtStart: String = "",
        val observedWindowIdAtStart: Int = -1,
        val transientUnreadableWindowIdAtStart: Int? = null,
        val preResultSelectorDisappearedWait: Boolean = false,
    )

    internal data class TransientReadableConfirmOutcome(
        val ok: Boolean,
        val clearedTransientTimer: Boolean = false,
        val errorCode: String = "",
        val reasonZh: String = "",
        val staleExpectedPrimaryProbeIgnored: Boolean = false,
        val probeStopped: Boolean = false,
    )

    internal data class PreResultWaitRecheckOutcome(
        val ok: Boolean,
        val eligible: Boolean = true,
        val clearedToSystemWait: Boolean = false,
        val clearedToPrimaryReturn: Boolean = false,
        val shouldContinue: Boolean = false,
        val errorCode: String = "",
        val reasonZh: String = "",
    )

    enum class OcrConsentTransitionStage {
        NONE,
        SUSPENDED_PENDING,
        SUSPENDED_BRIDGE,
        SUSPENDED_SYSTEM_PROMPT,
        SUSPENDED_SYSTEM_PICKER,
        SUSPENDED_RETURNING,
        RESTORED,
        FAILED,
    }

    enum class OcrConsentWindowOwnership {
        NONE,
        PRIMARY_SOLE_READABLE,
        REGISTERED_BRIDGE_ONLY,
        REGISTERED_BRIDGE_AND_PRIMARY,
        CONFIRMED_SYSTEM_ONLY,
        CONFIRMED_SYSTEM_AND_PRIMARY,
        CONFIRMED_SYSTEM_WITH_CLOSING_BRIDGE,
        PRIMARY_WITH_CLOSING_REGISTERED,
        UNREGISTERED_UNREADABLE,
        UNEXPECTED_APP,
        CLONE_OR_CHOOSER,
        CHANGED_PRIMARY_WINDOW,
        MULTIPLE_WECHAT,
    }

    private var verifiedPrimaryWindowId: Int? = null
    private var verifiedPrimaryWechatId: String = ""
    private var verifiedPrimaryWechatName: String = ""
    private var verifiedPrimaryAtMs: Long = 0L
    private var verifiedPrimaryByOcr: Boolean = false
    private var ocrSessionUnreadableDeferStartMs: Long = 0L
    private var pendingOcrConsentSnapshot: OcrConsentSnapshot? = null
    private var consentSessionSeq: Long = 0L

    enum class OcrConsentEventKind {
        NONE,
        OWN_WINDOW_CONFIRM,
        FOREGROUND_OR_WINDOW,
        PASSIVE_OBSERVATION,
        VISIBLE_WINDOWS_ASSESSMENT,
        WINDOW_ID_CONFLICT,
        SUSPENSION_EXPIRY,
        CANCEL,
        RESTORE,
    }

    enum class OcrConsentTriggerPath {
        NONE,
        BEGIN_SUSPENSION,
        OWN_WINDOW_CONFIRM,
        FOREGROUND_OR_WINDOW,
        PASSIVE_PROBE,
        SUSPENSION_CHECK,
        VERIFY_STEP,
        LIVE_METADATA_PROBE,
        BEFORE_CAPTURE,
        AFTER_CAPTURE,
        POST_CAPTURE_CHECK,
        CAPTURE_FAILED,
        CANCEL,
        RESTORE,
    }

    internal data class OcrConsentFailureAttribution(
        val stage: OcrConsentTransitionStage,
        val ownership: OcrConsentWindowOwnership,
        val reason: String,
        val eventKind: OcrConsentEventKind,
        val ownBridgeRegistered: Boolean,
        val confirmedSystemCount: Int,
        val visibleCount: Int,
        val unreadableCount: Int,
        val unreadableMatchesExpectedPrimary: Boolean,
        val unreadableMatchesOwnBridge: Boolean,
        val unreadableMatchesConfirmedSystem: Boolean,
        val unreadableUnregistered: Boolean,
        val unreadableHasFocusOrActive: Boolean,
        val eventFocusedOrActive: Boolean,
        val hasReadablePrimaryWechat: Boolean,
        val preFailureStage: OcrConsentTransitionStage = OcrConsentTransitionStage.NONE,
        val triggerPath: OcrConsentTriggerPath = OcrConsentTriggerPath.NONE,
        val confirmedBridgeCount: Int = 0,
        val primaryWechatFocusedOrActive: Boolean = false,
        val timingFailureKind: OcrConsentTimingFailureKind = OcrConsentTimingFailureKind.NONE,
        val transientWindowOrigin: OcrTransientWindowOrigin = OcrTransientWindowOrigin.NONE,
        val firstReadableCheckBucket: OcrReadableCheckBucket = OcrReadableCheckBucket.NONE,
        val firstReadableCheckTrigger: OcrConsentTriggerPath = OcrConsentTriggerPath.NONE,
    ) {
        fun toSafeSummary(): String =
            "stage=${stage.name} pre_stage=${preFailureStage.name} ownership=${ownership.name} " +
                "reason=$reason evt=${eventKind.name} trigger=${triggerPath.name} " +
                "own_reg=$ownBridgeRegistered bridge_cnt=$confirmedBridgeCount sys_reg=$confirmedSystemCount " +
                "vis=$visibleCount unread=$unreadableCount " +
                "unread_wx=$unreadableMatchesExpectedPrimary unread_own=$unreadableMatchesOwnBridge " +
                "unread_sys=$unreadableMatchesConfirmedSystem unread_unreg=$unreadableUnregistered " +
                "unread_focus=$unreadableHasFocusOrActive evt_focus=$eventFocusedOrActive " +
                "prim_focus=$primaryWechatFocusedOrActive prim_vis=$hasReadablePrimaryWechat"
    }

    enum class LiveGuardRestoreState {
        NONE,
        OK,
        FAILED,
    }

    enum class LiveGuardConsentReason {
        NONE,
        OK,
        NO_SNAPSHOT,
        EXPIRED,
        OCR_CONSENT_CANCELLED,
        OCR_CONSENT_TIMEOUT,
        OCR_CONSENT_MISMATCH,
        CLONE,
        CLONE_OR_CHOOSER,
        ACCOUNT_OR_CHOOSER,
        OWN_WINDOW_CONFLICT,
        STALE_FLOW,
        STALE_SESSION,
        CONFIG_CHANGED,
        SYSTEM_OTHER,
        SYSTEM_DIALOG,
        OTHER_APP,
        UNREADABLE_WINDOW,
        UNREADABLE_OVERLAY,
        UNEXPECTED_OVERLAY,
        MULTIPLE_WINDOWS,
        UNEXPECTED_APP,
        WINDOW_ID_CONFLICT,
        FOREGROUND_CHANGED,
        OBSERVED_WINDOW_CHANGED,
        RETURN_WINDOW_CHANGED,
        RESTORE_REJECTED,
        WINDOW_CONTEXT_CHANGED,
        NOT_IN_WECHAT,
        SCREEN_LOCKED,
        A11Y_DISABLED,
        CAPTURE_FAILED,
        CLOCK_ROLLBACK,
        OTHER,
    }

    enum class LiveGuardPostReason {
        OK,
        CONSENT_LOST,
        RESTORE_FAILED,
        CONTINUITY_ACTIVE,
        ACCOUNT_SWITCHED,
        CLONE_OR_CHOOSER,
        PRIMARY_SOURCE_UNKNOWN,
        PRIMARY_ID_MISSING,
        PRIMARY_WINDOW_MISSING,
        PRIMARY_WINDOW_MISMATCH,
        PRIMARY_EXPIRED,
        CONTACT_MISSING,
        CONTACT_PRIMARY_MISMATCH,
        CONTACT_WINDOW_MISMATCH,
        CONTACT_EXPIRED,
        CONTACT_EMPTY_TREE_UNVERIFIED,
        CONTACT_MISMATCH_OTHER,
    }

    // Diagnostics contain fixed enum categories, booleans and small counts only —
    // never a window ID, title, package, text, profile or credential.
    private var consentFailureCode = ""
    private var consentTransitionStage: OcrConsentTransitionStage = OcrConsentTransitionStage.NONE
    private var consentWindowOwnership: OcrConsentWindowOwnership = OcrConsentWindowOwnership.NONE
    private var firstConsentFailureAttribution: OcrConsentFailureAttribution? = null
    private var consentStartedHasPrimary: Boolean = false
    private var consentStartedHasContact: Boolean = false
    private var consentRestoreState: LiveGuardRestoreState = LiveGuardRestoreState.NONE
    private var liveTimingState: LiveTimingState = LiveTimingState()

    private fun isLiveOcrConsentMode(cleanMode: String): Boolean =
        cleanMode == "live_baseline" || cleanMode == "live_increment" || cleanMode == "live_resume" || cleanMode == "operator_command"

    private fun mapLiveTimingMode(ocrMode: String): LiveTimingMode = when (ocrMode.trim()) {
        "" -> LiveTimingMode.NONE
        "live_baseline" -> LiveTimingMode.LIVE_BASELINE
        "live_increment" -> LiveTimingMode.LIVE_INCREMENT
        "live_resume", "operator_command" -> LiveTimingMode.LIVE_INCREMENT
        else -> LiveTimingMode.OTHER
    }

    private fun mapTriggerToTimingSite(
        triggerPath: OcrConsentTriggerPath,
        explicitSite: LiveTimingSite = LiveTimingSite.NONE,
    ): LiveTimingSite {
        if (explicitSite != LiveTimingSite.NONE) return explicitSite
        return when (triggerPath) {
            OcrConsentTriggerPath.LIVE_METADATA_PROBE -> LiveTimingSite.LIVE_PROBE
            OcrConsentTriggerPath.BEFORE_CAPTURE -> LiveTimingSite.BEFORE_CAPTURE_1
            OcrConsentTriggerPath.AFTER_CAPTURE -> LiveTimingSite.AFTER_CAPTURE
            OcrConsentTriggerPath.POST_CAPTURE_CHECK -> LiveTimingSite.POST_CAPTURE_CHECK
            OcrConsentTriggerPath.SUSPENSION_CHECK -> LiveTimingSite.SUSPENSION_CHECK
            OcrConsentTriggerPath.FOREGROUND_OR_WINDOW -> LiveTimingSite.FOREGROUND_OR_WINDOW
            OcrConsentTriggerPath.PASSIVE_PROBE -> LiveTimingSite.PASSIVE_PROBE
            OcrConsentTriggerPath.OWN_WINDOW_CONFIRM -> LiveTimingSite.OWN_WINDOW_CONFIRM
            OcrConsentTriggerPath.RESTORE -> LiveTimingSite.RESTORE
            else -> LiveTimingSite.OTHER
        }
    }

    private fun recordLiveTimingCheckpointLocked(
        sessionId: Long,
        site: LiveTimingSite,
        nowMs: Long,
        hasSoleReadablePrimary: Boolean = false,
        probeOutcome: LiveProbeOutcome? = null,
        timedOut: Boolean = false,
    ) {
        if (sessionId <= 0L || liveTimingState.consentSessionId != sessionId) return
        var st = liveTimingState
        when (site) {
            LiveTimingSite.LIVE_PROBE -> if (st.liveProbeAtMs == null) st = st.copy(liveProbeAtMs = nowMs)
            LiveTimingSite.BEFORE_CAPTURE_1 -> if (st.preCheck1AtMs == null) st = st.copy(preCheck1AtMs = nowMs)
            LiveTimingSite.BEFORE_CAPTURE_2 -> if (st.preCheck2AtMs == null) st = st.copy(preCheck2AtMs = nowMs)
            LiveTimingSite.AFTER_CAPTURE -> if (st.afterCheckAtMs == null) st = st.copy(afterCheckAtMs = nowMs)
            LiveTimingSite.POST_CAPTURE_CHECK -> if (st.postCheckAtMs == null) st = st.copy(postCheckAtMs = nowMs)
            else -> Unit
        }
        if (probeOutcome != null &&
            st.liveProbeOutcome != LiveProbeOutcome.CLEARED_READABLE &&
            st.liveProbeOutcome != LiveProbeOutcome.REJECTED
        ) {
            st = st.copy(liveProbeOutcome = probeOutcome)
        }
        if (hasSoleReadablePrimary && !st.readableProofObserved) {
            st = st.copy(
                readableProofObserved = true,
                readableSite = site,
            )
        }
        if (timedOut && st.timeoutSite == LiveTimingSite.NONE) {
            val snap = pendingOcrConsentSnapshot
            val relPhase = when {
                snap?.systemConsentConfirmed == true -> LiveTimeoutRelativePhase.AFTER_RESULT_CONFIRMED
                st.consentResultCallback == LiveConsentResultCallback.RESULT_OK ||
                    st.resultRegisterFailure != LiveResultRegisterFailure.NONE ->
                    LiveTimeoutRelativePhase.AFTER_RESULT_REJECTED
                else -> LiveTimeoutRelativePhase.BEFORE_RESULT_CALLBACK
            }
            st = st.copy(
                timeoutSite = site,
                timeoutRelativePhase = if (st.timeoutRelativePhase == LiveTimeoutRelativePhase.NONE) relPhase else st.timeoutRelativePhase,
            )
        }
        liveTimingState = st
    }

    internal fun formatLiveTimingDiagnostic(
        debugEnabled: Boolean = com.touchlink.android.BuildConfig.DEBUG,
    ): String {
        if (!debugEnabled) return ""
        return synchronized(lock) {
            val st = liveTimingState
            val transientVsResult = when {
                st.firstTransientAtMs == null -> "NONE"
                st.consentResultAtMs == null -> "NO_RESULT"
                st.firstTransientAtMs < st.consentResultAtMs -> "BEFORE_RESULT"
                else -> "AFTER_RESULT"
            }
            val refMs = st.firstTransientAtMs ?: st.consentResultAtMs
            fun bucketFor(ts: Long?, anchor: Long?): String {
                if (ts == null || anchor == null) return "NONE"
                return readableCheckBucketRelativeTo(anchor, ts).name
            }
            "LIVE_TIMING mode=${st.mode.name} " +
                "transient_vs_result=$transientVsResult " +
                "fgs_vs_result=${bucketFor(st.foregroundServiceEnteredAtMs, st.consentResultAtMs)} " +
                "fgs_vs_transient=${bucketFor(st.foregroundServiceEnteredAtMs, st.firstTransientAtMs)} " +
                "live_probe=${bucketFor(st.liveProbeAtMs, refMs)} " +
                "probe_outcome=${st.liveProbeOutcome.name} " +
                "pre1=${bucketFor(st.preCheck1AtMs, refMs)} " +
                "pre2=${bucketFor(st.preCheck2AtMs, refMs)} " +
                "after=${bucketFor(st.afterCheckAtMs, refMs)} " +
                "post=${bucketFor(st.postCheckAtMs, refMs)} " +
                "timeout_site=${st.timeoutSite.name} " +
                "readable_proof=${st.readableProofObserved} " +
                "readable_site=${st.readableSite.name} " +
                "result_cb=${st.consentResultCallback.name} " +
                "reg_fail=${st.resultRegisterFailure.name} " +
                "timeout_phase=${st.timeoutRelativePhase.name} " +
                "pre_recheck=${st.preResultRecheckOutcome.name}"
        }
    }

    internal fun lastOcrConsentFailureCode(): String = synchronized(lock) { consentFailureCode }
    internal fun lastOcrConsentTransitionStage(): OcrConsentTransitionStage = synchronized(lock) { consentTransitionStage }
    internal fun lastOcrConsentWindowOwnership(): OcrConsentWindowOwnership = synchronized(lock) { consentWindowOwnership }
    internal fun lastOcrConsentFailureAttribution(): OcrConsentFailureAttribution? = synchronized(lock) {
        firstConsentFailureAttribution
    }
    internal fun lastOcrConsentDiagnosticSummary(): String = synchronized(lock) {
        val first = firstConsentFailureAttribution
        if (first != null) {
            return@synchronized first.toSafeSummary()
        }
        val code = consentFailureCode.ifBlank { "OK" }
        "stage=${consentTransitionStage.name} ownership=${consentWindowOwnership.name} reason=$code"
    }

    private fun mapConsentReasonEnum(raw: String): LiveGuardConsentReason = when (raw.trim()) {
        "" -> LiveGuardConsentReason.NONE
        "OK" -> LiveGuardConsentReason.OK
        "NO_SNAPSHOT" -> LiveGuardConsentReason.NO_SNAPSHOT
        "EXPIRED" -> LiveGuardConsentReason.EXPIRED
        "OCR_CONSENT_CANCELLED" -> LiveGuardConsentReason.OCR_CONSENT_CANCELLED
        "OCR_CONSENT_TIMEOUT" -> LiveGuardConsentReason.OCR_CONSENT_TIMEOUT
        "OCR_CONSENT_MISMATCH" -> LiveGuardConsentReason.OCR_CONSENT_MISMATCH
        "CLONE" -> LiveGuardConsentReason.CLONE
        "CLONE_OR_CHOOSER" -> LiveGuardConsentReason.CLONE_OR_CHOOSER
        "ACCOUNT_OR_CHOOSER" -> LiveGuardConsentReason.ACCOUNT_OR_CHOOSER
        "OWN_WINDOW_CONFLICT" -> LiveGuardConsentReason.OWN_WINDOW_CONFLICT
        "STALE_FLOW" -> LiveGuardConsentReason.STALE_FLOW
        "STALE_SESSION" -> LiveGuardConsentReason.STALE_SESSION
        "CONFIG_CHANGED" -> LiveGuardConsentReason.CONFIG_CHANGED
        "SYSTEM_OTHER" -> LiveGuardConsentReason.SYSTEM_OTHER
        "SYSTEM_DIALOG" -> LiveGuardConsentReason.SYSTEM_DIALOG
        "OTHER_APP" -> LiveGuardConsentReason.OTHER_APP
        "UNREADABLE_WINDOW" -> LiveGuardConsentReason.UNREADABLE_WINDOW
        "UNREADABLE_OVERLAY" -> LiveGuardConsentReason.UNREADABLE_OVERLAY
        "UNEXPECTED_OVERLAY" -> LiveGuardConsentReason.UNEXPECTED_OVERLAY
        "MULTIPLE_WINDOWS" -> LiveGuardConsentReason.MULTIPLE_WINDOWS
        "UNEXPECTED_APP" -> LiveGuardConsentReason.UNEXPECTED_APP
        "WINDOW_ID_CONFLICT" -> LiveGuardConsentReason.WINDOW_ID_CONFLICT
        "FOREGROUND_CHANGED" -> LiveGuardConsentReason.FOREGROUND_CHANGED
        "OBSERVED_WINDOW_CHANGED" -> LiveGuardConsentReason.OBSERVED_WINDOW_CHANGED
        "RETURN_WINDOW_CHANGED" -> LiveGuardConsentReason.RETURN_WINDOW_CHANGED
        "RESTORE_REJECTED" -> LiveGuardConsentReason.RESTORE_REJECTED
        "WINDOW_CONTEXT_CHANGED" -> LiveGuardConsentReason.WINDOW_CONTEXT_CHANGED
        "NOT_IN_WECHAT" -> LiveGuardConsentReason.NOT_IN_WECHAT
        "SCREEN_LOCKED" -> LiveGuardConsentReason.SCREEN_LOCKED
        "A11Y_DISABLED" -> LiveGuardConsentReason.A11Y_DISABLED
        "CAPTURE_FAILED", "WECHAT_SOURCE_UNKNOWN" -> LiveGuardConsentReason.CAPTURE_FAILED
        "CLOCK_ROLLBACK" -> LiveGuardConsentReason.CLOCK_ROLLBACK
        else -> LiveGuardConsentReason.OTHER
    }

    internal fun formatLiveGuardAttributionDiagnostic(
        debugEnabled: Boolean = com.touchlink.android.BuildConfig.DEBUG,
    ): String {
        if (!debugEnabled) return ""
        return synchronized(lock) {
            val attr = firstConsentFailureAttribution
            val activeSnap = pendingOcrConsentSnapshot
            val firstFail = if (attr != null) mapConsentReasonEnum(attr.reason) else LiveGuardConsentReason.NONE
            val preStage = attr?.preFailureStage ?: consentTransitionStage
            val evt = attr?.eventKind ?: OcrConsentEventKind.NONE
            val trigger = attr?.triggerPath ?: OcrConsentTriggerPath.NONE
            val confirmedWin = attr?.let { it.ownBridgeRegistered || it.confirmedSystemCount > 0 }
                ?: (activeSnap?.let {
                    it.consentActivityWindowId != null ||
                        it.confirmedBridgeWindowIds.isNotEmpty() ||
                        it.confirmedProjectionWindowIds.isNotEmpty()
                } ?: false)
            val ownReg = attr?.ownBridgeRegistered ?: false
            val bridgeCnt = attr?.confirmedBridgeCount ?: 0
            val sysCnt = attr?.confirmedSystemCount ?: 0
            val visCnt = attr?.visibleCount ?: 0
            val unreadCnt = attr?.unreadableCount ?: 0
            val unreadWx = attr?.unreadableMatchesExpectedPrimary ?: false
            val unreadOwn = attr?.unreadableMatchesOwnBridge ?: false
            val unreadSys = attr?.unreadableMatchesConfirmedSystem ?: false
            val unreadUnreg = attr?.unreadableUnregistered ?: false
            val unreadFocus = attr?.unreadableHasFocusOrActive ?: false
            val evtFocus = attr?.eventFocusedOrActive ?: false
            val primFocus = attr?.primaryWechatFocusedOrActive ?: false
            val primVis = attr?.hasReadablePrimaryWechat ?: false
            val timing = attr?.timingFailureKind ?: OcrConsentTimingFailureKind.NONE
            val transOrigin = attr?.transientWindowOrigin
                ?: activeSnap?.activeTransientOrigin?.takeIf { it != OcrTransientWindowOrigin.NONE }
                ?: activeSnap?.transientUnreadableOrigin
                ?: OcrTransientWindowOrigin.NONE
            val firstReadBucket = attr?.firstReadableCheckBucket
                ?: activeSnap?.firstReadableCheckBucket
                ?: OcrReadableCheckBucket.NONE
            val firstReadTrigger = attr?.firstReadableCheckTrigger
                ?: activeSnap?.firstReadableCheckTrigger
                ?: OcrConsentTriggerPath.NONE
            "LIVE_GUARD_ATTR evt=${evt.name} pre_stage=${preStage.name} " +
                "confirmed_win=$confirmedWin own_reg=$ownReg bridge_cnt=$bridgeCnt sys_cnt=$sysCnt " +
                "vis=$visCnt unread=$unreadCnt unread_wx=$unreadWx unread_own=$unreadOwn " +
                "unread_sys=$unreadSys unread_unreg=$unreadUnreg " +
                "unread_focus=$unreadFocus evt_focus=$evtFocus prim_focus=$primFocus " +
                "prim_vis=$primVis first_fail=${firstFail.name} trigger=${trigger.name} " +
                "timing=${timing.name} trans_origin=${transOrigin.name} " +
                "first_read_bucket=${firstReadBucket.name} first_read_trigger=${firstReadTrigger.name}"
        }
    }

    internal fun formatLiveGuardDiagnostic(
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
        windowId: Int = -1,
        debugEnabled: Boolean = com.touchlink.android.BuildConfig.DEBUG,
    ): String {
        if (!debugEnabled) return ""
        return synchronized(lock) {
            @Suppress("NAME_SHADOWING")
            val nowMs = resolveWallNow(nowMs)
            val effWinId = if (windowId > 0) windowId else currentWindowId
            val freshPrimary = currentSource == WeChatWindowSource.PRIMARY_VERIFIED &&
                !inAppAccountSwitched &&
                hasFreshMeTabProofLocked(nowMs, effWinId)
            val activeContact = activeVerifiedContactForWindowLocked(nowMs, effWinId, lastObservedNodes) != null
            val firstAttr = firstConsentFailureAttribution
            val rawFail = firstAttr?.reason ?: consentFailureCode
            val failEnum = mapConsentReasonEnum(rawFail)
            val storedWin = verifiedPrimaryWindowId
            val sess = verifiedContactSession
            val cause = when {
                consentRestoreState == LiveGuardRestoreState.FAILED &&
                    firstAttr?.eventKind == OcrConsentEventKind.RESTORE -> LiveGuardPostReason.RESTORE_FAILED
                consentRestoreState == LiveGuardRestoreState.FAILED -> LiveGuardPostReason.CONSENT_LOST
                activeContinuityVerification != null -> LiveGuardPostReason.CONTINUITY_ACTIVE
                inAppAccountSwitched -> LiveGuardPostReason.ACCOUNT_SWITCHED
                currentSource == WeChatWindowSource.CLONE_B ||
                    currentSource == WeChatWindowSource.DUAL_APP_CHOOSER -> LiveGuardPostReason.CLONE_OR_CHOOSER
                currentSource != WeChatWindowSource.PRIMARY_VERIFIED -> LiveGuardPostReason.PRIMARY_SOURCE_UNKNOWN
                verifiedPrimaryWechatId.isBlank() -> LiveGuardPostReason.PRIMARY_ID_MISSING
                storedWin == null -> LiveGuardPostReason.PRIMARY_WINDOW_MISSING
                effWinId > 0 && storedWin > 0 && effWinId != storedWin -> LiveGuardPostReason.PRIMARY_WINDOW_MISMATCH
                !isMeTabProofWithinConfigTtlLocked(nowMs) -> LiveGuardPostReason.PRIMARY_EXPIRED
                sess == null -> LiveGuardPostReason.CONTACT_MISSING
                sess.primaryWechatId != verifiedPrimaryWechatId -> LiveGuardPostReason.CONTACT_PRIMARY_MISMATCH
                effWinId > 0 && sess.windowId > 0 && effWinId != sess.windowId -> LiveGuardPostReason.CONTACT_WINDOW_MISMATCH
                sess.isLocalExpired(nowMs) || sess.isServerReceiptExpired(nowMs) ->
                    LiveGuardPostReason.CONTACT_EXPIRED
                !WeChatInAppAccountDetector.hasReadableUiNodes(lastObservedNodes) &&
                    (!verifiedPrimaryByOcr || sess.sourceProof != SOURCE_PROOF_OCR_CONTACT_PROFILE) ->
                    LiveGuardPostReason.CONTACT_EMPTY_TREE_UNVERIFIED
                !activeContact -> LiveGuardPostReason.CONTACT_MISMATCH_OTHER
                else -> LiveGuardPostReason.OK
            }
            "LIVE_GUARD start_primary=$consentStartedHasPrimary start_contact=$consentStartedHasContact " +
                "restored=${consentRestoreState.name} stage=${consentTransitionStage.name} " +
                "owner=${consentWindowOwnership.name} fail=${failEnum.name} " +
                "post_primary=$freshPrimary post_contact=$activeContact cause=${cause.name}"
        }
    }

    private fun recordFirstFailureAttributionLocked(
        snap: OcrConsentSnapshot?,
        stage: OcrConsentTransitionStage,
        ownership: OcrConsentWindowOwnership,
        reason: String,
        eventKind: OcrConsentEventKind,
        triggerPath: OcrConsentTriggerPath = OcrConsentTriggerPath.NONE,
        visible: List<VisibleWindowMeta> = emptyList(),
        eventWindowId: Int = -1,
        timingFailureKind: OcrConsentTimingFailureKind = OcrConsentTimingFailureKind.NONE,
    ) {
        if (firstConsentFailureAttribution != null) return
        val preStage = consentTransitionStage
        val expectedId = snap?.expectedWindowId ?: -1
        val ownId = snap?.consentActivityWindowId
        val ownBridgeIds = buildSet {
            if (ownId != null && ownId > 0) add(ownId)
            snap?.confirmedBridgeWindowIds?.filterTo(this) { it > 0 }
        }
        val confirmedIds = snap?.confirmedProjectionWindowIds ?: emptySet()
        val unreadable = visible.filter { !it.rootReadable }
        val primaryWechatMatches = visible.filter {
            it.rootReadable && expectedId > 0 && it.windowId == expectedId && isWindowWeChatSignal(it)
        }
        val attribution = OcrConsentFailureAttribution(
            stage = stage,
            ownership = ownership,
            reason = reason.ifBlank { "UNKNOWN" },
            eventKind = eventKind,
            ownBridgeRegistered = ownBridgeIds.isNotEmpty(),
            confirmedSystemCount = confirmedIds.size,
            visibleCount = visible.size,
            unreadableCount = unreadable.size,
            unreadableMatchesExpectedPrimary = unreadable.any { expectedId > 0 && it.windowId == expectedId },
            unreadableMatchesOwnBridge = unreadable.any { it.windowId in ownBridgeIds },
            unreadableMatchesConfirmedSystem = unreadable.any { it.windowId > 0 && it.windowId in confirmedIds },
            unreadableUnregistered = unreadable.any { w ->
                val matchesWx = expectedId > 0 && w.windowId == expectedId
                val matchesOwn = w.windowId in ownBridgeIds
                val matchesSys = w.windowId > 0 && w.windowId in confirmedIds
                !matchesWx && !matchesOwn && !matchesSys
            },
            unreadableHasFocusOrActive = unreadable.any { it.isFocused || it.isActive },
            eventFocusedOrActive = visible.any { eventWindowId > 0 && it.windowId == eventWindowId && (it.isFocused || it.isActive) },
            hasReadablePrimaryWechat = primaryWechatMatches.isNotEmpty(),
            preFailureStage = preStage,
            triggerPath = triggerPath,
            confirmedBridgeCount = ownBridgeIds.size,
            primaryWechatFocusedOrActive = primaryWechatMatches.any { it.isFocused || it.isActive },
            timingFailureKind = timingFailureKind,
            transientWindowOrigin = snap?.activeTransientOrigin?.takeIf { it != OcrTransientWindowOrigin.NONE }
                ?: snap?.transientUnreadableOrigin
                ?: OcrTransientWindowOrigin.NONE,
            firstReadableCheckBucket = snap?.firstReadableCheckBucket ?: OcrReadableCheckBucket.NONE,
            firstReadableCheckTrigger = snap?.firstReadableCheckTrigger ?: OcrConsentTriggerPath.NONE,
        )
        firstConsentFailureAttribution = attribution
        consentFailureCode = attribution.reason
        consentTransitionStage = attribution.stage
        consentWindowOwnership = attribution.ownership
    }

    internal fun recordCaptureCheckFailureIfNeeded(
        reason: String,
        triggerPath: OcrConsentTriggerPath,
        visibleWindows: List<VisibleWindowMeta> = emptyList(),
        windowId: Int = -1,
        nowMs: Long? = null,
        timingSite: LiveTimingSite = LiveTimingSite.NONE,
        nowMsProvider: (() -> Long)? = null,
    ) = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = nowMsProvider?.invoke() ?: nowMs
        val snap = pendingOcrConsentSnapshot
        if (firstConsentFailureAttribution != null && snap == null) return@synchronized
        val timing = if (snap != null && nowMs != null) {
            classifyTimingFailureLocked(snap, nowMs)
        } else {
            OcrConsentTimingFailureKind.NONE
        }
        val effectiveSite = mapTriggerToTimingSite(triggerPath, timingSite)
        if (snap != null && nowMs != null) {
            recordLiveTimingCheckpointLocked(
                sessionId = snap.consentSessionId,
                site = effectiveSite,
                nowMs = nowMs,
                probeOutcome = if (effectiveSite == LiveTimingSite.LIVE_PROBE) LiveProbeOutcome.REJECTED else null,
                timedOut = timing == OcrConsentTimingFailureKind.TIMEOUT,
            )
        }
        val inferredOwner = when {
            visibleWindows.any { isWindowCloneSignal(it) } -> OcrConsentWindowOwnership.CLONE_OR_CHOOSER
            visibleWindows.any { !it.rootReadable } -> OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE
            visibleWindows.count { isWindowWeChatSignal(it) } > 1 -> OcrConsentWindowOwnership.MULTIPLE_WECHAT
            else -> consentWindowOwnership
        }
        if (snap != null) {
            discardConsentLocked(
                code = reason.ifBlank { "CAPTURE_FAILED" },
                ownership = inferredOwner,
                eventKind = OcrConsentEventKind.FOREGROUND_OR_WINDOW,
                triggerPath = triggerPath,
                visible = visibleWindows,
                eventWindowId = windowId,
                timingFailureKind = timing,
                timingSite = effectiveSite,
            )
        } else {
            consentRestoreState = LiveGuardRestoreState.FAILED
            recordFirstFailureAttributionLocked(
                snap = null,
                stage = OcrConsentTransitionStage.FAILED,
                ownership = inferredOwner,
                reason = reason.ifBlank { "CAPTURE_FAILED" },
                eventKind = OcrConsentEventKind.FOREGROUND_OR_WINDOW,
                triggerPath = triggerPath,
                visible = visibleWindows,
                eventWindowId = windowId,
            )
        }
    }

    private fun discardConsentLocked(
        code: String,
        ownership: OcrConsentWindowOwnership = consentWindowOwnership,
        eventKind: OcrConsentEventKind = OcrConsentEventKind.NONE,
        triggerPath: OcrConsentTriggerPath = OcrConsentTriggerPath.NONE,
        visible: List<VisibleWindowMeta> = emptyList(),
        eventWindowId: Int = -1,
        timingFailureKind: OcrConsentTimingFailureKind = OcrConsentTimingFailureKind.NONE,
        diagSnap: OcrConsentSnapshot? = null,
        timingSite: LiveTimingSite = LiveTimingSite.NONE,
        nowMs: Long = 0L,
    ) {
        val snap = diagSnap ?: pendingOcrConsentSnapshot ?: return
        pendingOcrConsentSnapshot = null
        consentRestoreState = LiveGuardRestoreState.FAILED
        if (timingFailureKind == OcrConsentTimingFailureKind.TIMEOUT &&
            liveTimingState.consentSessionId == snap.consentSessionId &&
            liveTimingState.timeoutSite == LiveTimingSite.NONE
        ) {
            val relPhase = when {
                snap.systemConsentConfirmed -> LiveTimeoutRelativePhase.AFTER_RESULT_CONFIRMED
                liveTimingState.consentResultCallback == LiveConsentResultCallback.RESULT_OK ||
                    liveTimingState.resultRegisterFailure != LiveResultRegisterFailure.NONE ->
                    LiveTimeoutRelativePhase.AFTER_RESULT_REJECTED
                else -> LiveTimeoutRelativePhase.BEFORE_RESULT_CALLBACK
            }
            liveTimingState = liveTimingState.copy(
                timeoutSite = mapTriggerToTimingSite(triggerPath, timingSite),
                timeoutRelativePhase = if (liveTimingState.timeoutRelativePhase == LiveTimeoutRelativePhase.NONE) {
                    relPhase
                } else {
                    liveTimingState.timeoutRelativePhase
                },
            )
        }
        recordFirstFailureAttributionLocked(
            snap = snap,
            stage = OcrConsentTransitionStage.FAILED,
            ownership = ownership,
            reason = code,
            eventKind = eventKind,
            triggerPath = triggerPath,
            visible = visible,
            eventWindowId = eventWindowId,
            timingFailureKind = timingFailureKind,
        )
        val effectiveNow = if (nowMs > 0L) nowMs else snap.createdAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        val hardSecurity = code in setOf(
            "CLONE",
            "CLONE_WINDOW_FORBIDDEN",
            "MANAGER_CLONE_INPUT_ACTIVE",
            "DUAL_APP_CHOOSER_ACTIVE",
            "IN_APP_ACCOUNT_SWITCH_UI",
            "IN_APP_ACCOUNT_SWITCHED",
            "BINDING_VERSION_CHANGED",
            "CONFIG_CHANGED",
            "CLOCK_ROLLBACK",
            "SCREEN_LOCKED",
        ) || currentSource == WeChatWindowSource.CLONE_B ||
            currentSource == WeChatWindowSource.DUAL_APP_CHOOSER ||
            visible.any { isWindowCloneSignal(it) }
        clearPrimaryVerificationLocked(
            preserveStepAnchorInFlow = !hardSecurity && hasVerifiedStepAnchorInFlowLocked(effectiveNow),
            nowMs = effectiveNow,
        )
        if (currentSource != WeChatWindowSource.CLONE_B && currentSource != WeChatWindowSource.DUAL_APP_CHOOSER) {
            currentSource = WeChatWindowSource.UNKNOWN
        }
    }

    private var inAppAccountSwitched: Boolean = false
    private var switchedObservedWechatId: String = ""
    private val localBackfillDedupKeys = LinkedHashSet<String>()
    private val localBackfillViewportsByScope = LinkedHashMap<String, MutableList<List<BackfillContextItem>>>()
    private var pendingVerificationFlow: PendingVerificationFlow? = null
    private var pendingVerificationFlowExpired: Boolean = false
    private var verifiedContactSession: VerifiedContactSession? = null
    private val verifiedContactsByStableId = LinkedHashMap<String, VerifiedContactSession>()
    private var permanentPrimaryWechatId: String = ""
    private var permanentPrimaryWechatName: String = ""
    private var permanentPrimaryByOcr: Boolean = false
    private var permanentPrimaryVerifiedAtMs: Long = 0L
    private var permanentBindingSnapshot: WeChatBindingSnapshot = WeChatBindingSnapshot()
    private val permanentContactsByKey = LinkedHashMap<String, VerifiedContactSession>()
    private val recentPrimaryNotifications = ArrayDeque<WeChatNotificationSignal>()
    private val uploadedVerificationDedupeKeys = LinkedHashSet<String>()

    private var liveReceptionContinuityActive: Boolean = false
    private var lastWeChatInputAtMs: Long = 0L
    private var lastWeChatInputSource: WeChatWindowSource = WeChatWindowSource.NON_WECHAT
    private var weChatInputGeneration: Long = 0L
    private var lastObservedPrimaryImeOrEditable: Boolean = false
    private var prepareWindowTransitionFromId: Int = -1
    private var currentImeVisible: Boolean = false
    private var currentFocusedEditable: Boolean = false
    private var verificationFlowSeq: Long = 0L
    private var contactVerificationEpoch: Long = 0L
    private var lastIsolationBlockedAtMs: Long = 0L
    private var activeContinuityVerification: ActiveContinuityVerification? = null

    private data class ActiveContinuityVerification(
        val flowId: String,
        val epoch: Long,
        val projectionSessionId: String,
        val boundPrimaryWechatId: String,
        val bindingSnapshot: WeChatBindingSnapshot,
        val expectedStableContactId: String,
        val expectedTargetName: String,
        val proof: WeChatProjectionContinuityProof,
        val startedAtMs: Long,
        val ttlMs: Long,
    )

    internal data class ContinuityVerificationSessionInfo(
        val flowId: String,
        val epoch: Long,
        val projectionSessionId: String,
        val role: ContactVerificationRole,
        val subscriptionId: String,
        val bindingVersion: Int?,
        val stage: ContinuityProofStage,
        val startedAtMs: Long,
        val ttlMs: Long,
    ) {
        override fun toString(): String =
            "ContinuityVerificationSessionInfo(flowId=$flowId, epoch=$epoch, " +
                "projectionSessionId=$projectionSessionId, role=$role, subscriptionId=$subscriptionId, " +
                "bindingVersion=$bindingVersion, stage=$stage, startedAtMs=$startedAtMs, ttlMs=$ttlMs)"
    }

    internal data class ContinuityBeginOutcome(
        val ok: Boolean,
        val errorCode: String = "",
        val reasonZh: String = "",
        val session: ContinuityVerificationSessionInfo? = null,
    ) {
        override fun toString(): String =
            "ContinuityBeginOutcome(ok=$ok, errorCode=$errorCode, session=$session)"
    }

    internal data class ContinuityStepResult(
        val ok: Boolean,
        val stage: ContinuityProofStage,
        val errorCode: String = "",
        val reasonZh: String = "",
        val terminal: Boolean = false,
        val verified: Boolean = false,
        val flowId: String = "",
        val epoch: Long = -1L,
        val projectionSessionId: String = "",
        val anchorCount: Int = 0,
        val matchedReturnAnchorCount: Int = 0,
        val verificationResult: ContactVerificationResult? = null,
        val diagnosticDetail: String = "",
    ) {
        override fun toString(): String =
            "ContinuityStepResult(ok=$ok, stage=$stage, errorCode=$errorCode, terminal=$terminal, " +
                "verified=$verified, flowId=$flowId, epoch=$epoch, projectionSessionId=$projectionSessionId, " +
                "anchorCount=$anchorCount, matchedReturnAnchorCount=$matchedReturnAnchorCount)"
    }

    fun updateConfig(newConfig: WeChatIsolationConfig): Boolean = synchronized(lock) {
        val changed = newConfig.boundWechatId != config.boundWechatId ||
            newConfig.sameDeviceDualMode != config.sameDeviceDualMode ||
            newConfig.csSlot != config.csSlot ||
            newConfig.subscriptionId != config.subscriptionId ||
            newConfig.bindingVersion != config.bindingVersion ||
            newConfig.managedProfileActive != config.managedProfileActive
        if (changed) {
            pendingOcrConsentSnapshot = null
            invalidateContinuityVerificationLocked()
            clearPrimaryVerificationLocked()
            clearPermanentVerificationVaultLocked()
            pendingVerificationFlow = null
            pendingVerificationFlowExpired = false
            contactVerificationEpoch++
            localBackfillDedupKeys.clear()
            localBackfillViewportsByScope.clear()
            uploadedVerificationDedupeKeys.clear()
            inAppAccountSwitched = false
            switchedObservedWechatId = ""
        }
        config = newConfig
        changed
    }

    fun getConfig(): WeChatIsolationConfig = synchronized(lock) { config }

    fun currentBindingSnapshot(): WeChatBindingSnapshot = synchronized(lock) {
        config.toBindingSnapshot()
    }

    internal fun getContactSessionSnapshot(localVerificationId: String): VerifiedContactSession? = synchronized(lock) {
        if (localVerificationId.isBlank()) return@synchronized null
        verifiedContactSession?.takeIf { it.verificationId == localVerificationId }
    }

    fun resetAllVerificationForManagedChange() = synchronized(lock) {
        pendingOcrConsentSnapshot = null
        firstConsentFailureAttribution = null
        consentFailureCode = ""
        consentTransitionStage = OcrConsentTransitionStage.NONE
        consentRestoreState = LiveGuardRestoreState.NONE
        consentStartedHasPrimary = false
        consentStartedHasContact = false
        consentWindowOwnership = OcrConsentWindowOwnership.NONE
        liveTimingState = LiveTimingState()
        invalidateContinuityVerificationLocked()
        clearPrimaryVerificationLocked()
        clearPermanentVerificationVaultLocked()
        lastObservedNodes = emptyList()
        markIsolationBlockedLocked(System.currentTimeMillis())
        pendingVerificationFlow = null
        pendingVerificationFlowExpired = false
        contactVerificationEpoch++
        localBackfillDedupKeys.clear()
        localBackfillViewportsByScope.clear()
        uploadedVerificationDedupeKeys.clear()
        inAppAccountSwitched = false
        switchedObservedWechatId = ""
    }

    fun updateProfileProbe(probe: ProfileProbeSnapshot) = synchronized(lock) {
        profileProbe = probe
    }

    fun setNotificationListenerConnected(connected: Boolean) = synchronized(lock) {
        notificationListenerConnected = connected
    }

    fun isNotificationListenerConnected(): Boolean = synchronized(lock) { notificationListenerConnected }

    fun setLiveReceptionContinuity(active: Boolean) = synchronized(lock) {
        liveReceptionContinuityActive = active
    }

    fun lastIsolationBlockedAtMs(): Long = synchronized(lock) { lastIsolationBlockedAtMs }

    fun onScreenLockedOrOff() = synchronized(lock) {
        val hadPendingConsent = pendingOcrConsentSnapshot != null
        pendingOcrConsentSnapshot = null
        invalidateContinuityVerificationLocked()
        contactVerificationEpoch++
        prepareWindowTransitionFromId = -1
        lastObservedPrimaryImeOrEditable = false
        clearPrimaryVerificationLocked()
        lastObservedNodes = emptyList()
        markIsolationBlockedLocked(System.currentTimeMillis())
        if ((hadPendingConsent || WeChatInAppAccountDetector.isWeChatPackage(currentPkg)) &&
            currentSource != WeChatWindowSource.CLONE_B &&
            currentSource != WeChatWindowSource.DUAL_APP_CHOOSER
        ) {
            currentSource = WeChatWindowSource.UNKNOWN
        }
    }

    fun authorizePrepareWindowTransition(fromWindowId: Int) = synchronized(lock) {
        prepareWindowTransitionFromId = fromWindowId.takeIf { it > 0 } ?: -1
    }

    fun revokePrepareWindowTransition() = synchronized(lock) {
        prepareWindowTransitionFromId = -1
    }

    fun isOcrPrimaryVerified(): Boolean = synchronized(lock) {
        verifiedPrimaryByOcr && currentSource == WeChatWindowSource.PRIMARY_VERIFIED
    }

    fun beginOcrConsentSuspension(
        expectedWindowId: Int,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
        ocrMode: String = "",
    ) = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        consentFailureCode = ""
        firstConsentFailureAttribution = null
        consentRestoreState = LiveGuardRestoreState.NONE
        consentStartedHasPrimary = currentSource == WeChatWindowSource.PRIMARY_VERIFIED &&
            !inAppAccountSwitched &&
            hasFreshMeTabProofLocked(nowMs, expectedWindowId)
        consentStartedHasContact = hasValidContactVerificationLocked(nowMs, expectedWindowId) != null
        val nextSessionId = ++consentSessionSeq
        liveTimingState = LiveTimingState(
            consentSessionId = nextSessionId,
            mode = mapLiveTimingMode(ocrMode),
            createdAtMs = nowMs,
        )
        if (!WeChatInAppAccountDetector.isWeChatPackage(currentPkg) ||
            currentSource == WeChatWindowSource.CLONE_B ||
            currentSource == WeChatWindowSource.DUAL_APP_CHOOSER ||
            inAppAccountSwitched
        ) {
            pendingOcrConsentSnapshot = null
            consentRestoreState = LiveGuardRestoreState.FAILED
            consentTransitionStage = OcrConsentTransitionStage.SUSPENDED_PENDING
            recordFirstFailureAttributionLocked(
                snap = null,
                stage = OcrConsentTransitionStage.FAILED,
                ownership = OcrConsentWindowOwnership.CLONE_OR_CHOOSER,
                reason = "CLONE_OR_CHOOSER",
                eventKind = OcrConsentEventKind.OWN_WINDOW_CONFIRM,
                triggerPath = OcrConsentTriggerPath.BEGIN_SUSPENSION,
                eventWindowId = expectedWindowId,
            )
            return@synchronized
        }
        consentTransitionStage = OcrConsentTransitionStage.SUSPENDED_PENDING
        consentWindowOwnership = OcrConsentWindowOwnership.PRIMARY_SOLE_READABLE
        val isVerifyStepActivePrimary = ocrMode.trim() == "verify_step" &&
            isActiveContactVerificationPrimaryFlowLocked(nowMs) &&
            currentSource == WeChatWindowSource.PRIMARY_VERIFIED &&
            expectedWindowId > 0
        val snapPrimaryWindowId = if (isVerifyStepActivePrimary) {
            verifiedPrimaryWindowId = expectedWindowId
            currentWindowId = expectedWindowId
            currentPkg = WECHAT_PACKAGE
            pendingVerificationFlow = pendingVerificationFlow?.copy(windowId = expectedWindowId)
            expectedWindowId
        } else {
            verifiedPrimaryWindowId
        }
        pendingOcrConsentSnapshot = OcrConsentSnapshot(
            expectedWindowId = expectedWindowId,
            currentSource = currentSource,
            verifiedPrimaryWindowId = snapPrimaryWindowId,
            verifiedPrimaryWechatId = verifiedPrimaryWechatId,
            verifiedPrimaryWechatName = verifiedPrimaryWechatName,
            verifiedPrimaryAtMs = verifiedPrimaryAtMs,
            verifiedPrimaryByOcr = verifiedPrimaryByOcr,
            pendingVerificationFlow = pendingVerificationFlow,
            verifiedContactSession = verifiedContactSession,
            verifiedStableContactIdAvailable = verifiedStableContactIdAvailable,
            liveReceptionContinuityActive = liveReceptionContinuityActive,
            boundWechatId = config.boundWechatId.trim(),
            subscriptionId = config.subscriptionId.trim(),
            bindingVersion = config.bindingVersion,
            managedProfileActive = config.managedProfileActive,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + (if (ocrMode.trim() == "verify_step") 90_000L else 25_000L),
            verificationEpoch = contactVerificationEpoch,
            consentSessionId = nextSessionId,
            consentOcrMode = ocrMode.trim(),
        )
    }

    /**
     * Non-live verify_step receives explicit user confirmation (RESULT_OK) from Android's system
     * MediaProjectionAppSelectorActivity. Once the user chose the primary WeChat app and returned
     * RESULT_OK, clear any BRIDGE_TO_SYSTEM_PENDING marker left from the pre-selector transition so
     * post-return checks only verify the single expected primary WeChat window.
     */
    internal fun noteVerifyStepOcrSystemConsentResult(
        ocrMode: String,
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
        ownWindowId: Int = -1,
        expectedConsentSessionId: Long = -1L,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): Boolean = synchronized(lock) {
        val now = resolveWallNow(nowMs)
        val cleanMode = ocrMode.trim()
        if (cleanMode != "verify_step") return@synchronized false
        val snap = pendingOcrConsentSnapshot ?: return@synchronized false
        if (expectedConsentSessionId > 0L && snap.consentSessionId != expectedConsentSessionId) return@synchronized false
        if (now !in snap.createdAtMs..snap.expiresAtMs) return@synchronized false
        if (inAppAccountSwitched ||
            currentSource == WeChatWindowSource.CLONE_B ||
            currentSource == WeChatWindowSource.DUAL_APP_CHOOSER
        ) return@synchronized false
        val cleanFlow = expectedFlowId.trim()
        if (cleanFlow.isNotEmpty() && snap.pendingVerificationFlow?.flowId.orEmpty() != cleanFlow) return@synchronized false
        if (expectedVerificationEpoch >= 0L &&
            (snap.verificationEpoch != expectedVerificationEpoch || contactVerificationEpoch != expectedVerificationEpoch)
        ) return@synchronized false
        val bridgeMismatch = ownWindowId > 0 &&
            snap.consentActivityWindowId != null &&
            ownWindowId != snap.consentActivityWindowId &&
            ownWindowId !in snap.confirmedBridgeWindowIds
        if (bridgeMismatch) return@synchronized false
        if (snap.activeTransientOrigin == OcrTransientWindowOrigin.BRIDGE_TO_SYSTEM_PENDING &&
            !hasConfirmedSingleAppSelectorLocked(snap)
        ) return@synchronized false
        val floor = snap.transientMonotonicFloorMs?.let { maxOf(it, now) } ?: now
        pendingOcrConsentSnapshot = snap.copy(
            systemConsentConfirmed = true,
            consentResultAtMs = snap.consentResultAtMs ?: now,
            transientUnreadableStartedAtMs = null,
            transientUnreadableWindowId = null,
            activeTransientOrigin = OcrTransientWindowOrigin.NONE,
            transientMonotonicFloorMs = floor,
            preResultSelectorDisappearedWait = false,
            requiresSoleReadablePrimaryOnRestore = false,
            requiresConfirmedSystemProjectionOnRestore = false,
        )
        true
    }

    internal fun noteLiveOcrSystemConsentResult(
        ocrMode: String,
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
        ownWindowId: Int = -1,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
        expectedConsentSessionId: Long = -1L,
    ): Long = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        if (expectedConsentSessionId > 0L) {
            val activeSnap = pendingOcrConsentSnapshot
            if (activeSnap != null && activeSnap.consentSessionId != expectedConsentSessionId) {
                return@synchronized -1L
            }
            if (activeSnap == null &&
                liveTimingState.consentSessionId > 0L &&
                liveTimingState.consentSessionId != expectedConsentSessionId
            ) {
                return@synchronized -1L
            }
        }
        fun rejectResult(failure: LiveResultRegisterFailure): Long {
            liveTimingState = liveTimingState.copy(
                consentResultCallback = LiveConsentResultCallback.RESULT_OK,
                resultRegisterFailure = if (liveTimingState.resultRegisterFailure == LiveResultRegisterFailure.NONE) {
                    failure
                } else {
                    liveTimingState.resultRegisterFailure
                },
            )
            return -1L
        }
        val cleanMode = ocrMode.trim()
        if (!isLiveOcrConsentMode(cleanMode)) {
            return@synchronized rejectResult(LiveResultRegisterFailure.INVALID_MODE)
        }
        val snap = pendingOcrConsentSnapshot ?: return@synchronized rejectResult(LiveResultRegisterFailure.NO_SNAPSHOT)
        if (inAppAccountSwitched ||
            currentSource == WeChatWindowSource.CLONE_B ||
            currentSource == WeChatWindowSource.DUAL_APP_CHOOSER
        ) {
            return@synchronized rejectResult(LiveResultRegisterFailure.CLONE_OR_CHOOSER)
        }
        val cleanFlow = expectedFlowId.trim()
        val flowMismatch = (cleanFlow.isNotEmpty() && snap.pendingVerificationFlow?.flowId != cleanFlow) ||
            snap.pendingVerificationFlow?.flowId.orEmpty() != pendingVerificationFlow?.flowId.orEmpty()
        val epochMismatch = (expectedVerificationEpoch >= 0L &&
            (snap.verificationEpoch != expectedVerificationEpoch || contactVerificationEpoch != expectedVerificationEpoch)) ||
            snap.verificationEpoch != contactVerificationEpoch
        if (flowMismatch || epochMismatch) {
            return@synchronized rejectResult(LiveResultRegisterFailure.FLOW_OR_EPOCH_MISMATCH)
        }
        val expectedBoundId = config.boundWechatId.trim()
        val configMismatch = snap.boundWechatId != expectedBoundId ||
            snap.subscriptionId != config.subscriptionId.trim() ||
            snap.bindingVersion != config.bindingVersion ||
            snap.managedProfileActive != config.managedProfileActive ||
            (snap.verifiedPrimaryWechatId.isNotBlank() && snap.verifiedPrimaryWechatId != expectedBoundId)
        if (configMismatch) {
            return@synchronized rejectResult(LiveResultRegisterFailure.CONFIG_CHANGED)
        }
        val bridgeMismatch = ownWindowId > 0 &&
            snap.consentActivityWindowId != null &&
            ownWindowId != snap.consentActivityWindowId &&
            ownWindowId !in snap.confirmedBridgeWindowIds
        if (bridgeMismatch) {
            return@synchronized rejectResult(LiveResultRegisterFailure.OWN_WINDOW_CONFLICT)
        }
        if (snap.consentOcrMode.isNotBlank() && snap.consentOcrMode != cleanMode) {
            return@synchronized rejectResult(LiveResultRegisterFailure.MODE_MISMATCH)
        }
        val floor = snap.transientMonotonicFloorMs
        val transientStart = snap.transientUnreadableStartedAtMs
        if (nowMs < snap.createdAtMs ||
            (floor != null && nowMs < floor) ||
            (transientStart != null && nowMs < transientStart)
        ) {
            return@synchronized rejectResult(LiveResultRegisterFailure.CLOCK_ROLLBACK)
        }
        if (nowMs > snap.expiresAtMs) {
            return@synchronized rejectResult(LiveResultRegisterFailure.EXPIRED)
        }
        if (transientStart != null && (nowMs - transientStart) > transientGraceMsFor(snap)) {
            return@synchronized rejectResult(LiveResultRegisterFailure.TRANSIENT_TIMEOUT)
        }
        if (snap.activeTransientOrigin == OcrTransientWindowOrigin.BRIDGE_TO_SYSTEM_PENDING ||
            (snap.requiresConfirmedSystemProjectionOnRestore && snap.confirmedProjectionWindowIds.isEmpty())
        ) {
            return@synchronized rejectResult(LiveResultRegisterFailure.MODE_MISMATCH)
        }
        if ((snap.preResultSelectorDisappearedWait || snap.requiresSoleReadablePrimaryOnRestore) &&
            !hasConfirmedSingleAppSelectorLocked(snap)
        ) {
            return@synchronized rejectResult(LiveResultRegisterFailure.MODE_MISMATCH)
        }
        val confirmedAt = snap.consentResultAtMs ?: nowMs
        pendingOcrConsentSnapshot = snap.copy(
            systemConsentConfirmed = true,
            consentOcrMode = cleanMode,
            consentResultAtMs = confirmedAt,
            preResultSelectorDisappearedWait = false,
        )
        if (liveTimingState.consentSessionId == snap.consentSessionId) {
            liveTimingState = liveTimingState.copy(
                mode = mapLiveTimingMode(cleanMode),
                consentResultAtMs = liveTimingState.consentResultAtMs ?: confirmedAt,
                consentResultCallback = LiveConsentResultCallback.RESULT_OK,
                resultRegisterFailure = LiveResultRegisterFailure.NONE,
            )
        }
        snap.consentSessionId
    }

    internal fun noteLiveOcrSystemConsentCancelledOrEmpty(
        ocrMode: String,
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
        expectedConsentSessionId: Long = -1L,
    ) = synchronized(lock) {
        val cleanMode = ocrMode.trim()
        if (!isLiveOcrConsentMode(cleanMode)) return@synchronized
        val snap = pendingOcrConsentSnapshot
        if (expectedConsentSessionId > 0L) {
            if (snap != null && snap.consentSessionId != expectedConsentSessionId) return@synchronized
            if (snap == null &&
                liveTimingState.consentSessionId > 0L &&
                liveTimingState.consentSessionId != expectedConsentSessionId
            ) {
                return@synchronized
            }
        }
        if (snap != null) {
            val cleanFlow = expectedFlowId.trim()
            if (cleanFlow.isNotEmpty() && snap.pendingVerificationFlow?.flowId != cleanFlow) return@synchronized
            if (expectedVerificationEpoch >= 0L && snap.verificationEpoch != expectedVerificationEpoch) return@synchronized
            if (snap.consentOcrMode.isNotBlank() && snap.consentOcrMode != cleanMode) return@synchronized
        }
        if (liveTimingState.consentResultCallback == LiveConsentResultCallback.NONE) {
            liveTimingState = liveTimingState.copy(
                consentResultCallback = LiveConsentResultCallback.CANCELLED_OR_EMPTY,
            )
        }
    }

    internal fun currentPendingConsentSessionId(): Long = synchronized(lock) {
        pendingOcrConsentSnapshot?.consentSessionId ?: -1L
    }

    internal fun isLivePreResultTransientRecheckEligible(
        expectedConsentSessionId: Long = -1L,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): Boolean = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        val snap = pendingOcrConsentSnapshot ?: return@synchronized false
        if (expectedConsentSessionId > 0L && snap.consentSessionId != expectedConsentSessionId) {
            return@synchronized false
        }
        if (snap.systemConsentConfirmed) return@synchronized false
        val cleanMode = snap.consentOcrMode.trim()
        if (!isLiveOcrConsentMode(cleanMode)) return@synchronized false
        val hasBridge = snap.consentActivityWindowId != null || snap.confirmedBridgeWindowIds.isNotEmpty()
        val hasSysPicker = snap.confirmedProjectionWindowIds.isNotEmpty()
        if (!hasBridge || !hasSysPicker) return@synchronized false
        if (inAppAccountSwitched ||
            currentSource == WeChatWindowSource.CLONE_B ||
            currentSource == WeChatWindowSource.DUAL_APP_CHOOSER
        ) {
            return@synchronized false
        }
        if (nowMs < snap.createdAtMs || nowMs > snap.expiresAtMs) return@synchronized false
        if (snap.preResultSelectorDisappearedWait) {
            if (!hasConfirmedSingleAppSelectorLocked(snap)) return@synchronized false
            val floor = snap.transientMonotonicFloorMs
            return@synchronized floor == null || nowMs >= floor
        }
        val tStart = snap.transientUnreadableStartedAtMs ?: return@synchronized false
        if (nowMs < tStart) return@synchronized false
        (nowMs - tStart) <= transientGraceMsFor(snap)
    }

    internal fun isPreResultConsentMonitorNeeded(
        expectedConsentSessionId: Long,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): Boolean = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        if (expectedConsentSessionId <= 0L) return@synchronized false
        val snap = pendingOcrConsentSnapshot ?: return@synchronized false
        if (snap.consentSessionId != expectedConsentSessionId) return@synchronized false
        if (snap.systemConsentConfirmed) return@synchronized false
        val cleanMode = snap.consentOcrMode.trim()
        if (!isLiveOcrConsentMode(cleanMode)) return@synchronized false
        nowMs in snap.createdAtMs..snap.expiresAtMs
    }

    private fun clearTransientUnreadableToSystemWaitLocked(
        snap: OcrConsentSnapshot,
        nowMs: Long,
        stage: OcrConsentTransitionStage,
        sysPkg: String,
        sysActivity: String,
        sysWindowId: Int,
    ) {
        val floor = snap.transientMonotonicFloorMs?.let { maxOf(it, nowMs) } ?: nowMs
        pendingOcrConsentSnapshot = snap.copy(
            transientUnreadableStartedAtMs = null,
            transientUnreadableWindowId = null,
            activeTransientOrigin = OcrTransientWindowOrigin.NONE,
            transientMonotonicFloorMs = floor,
            preResultSelectorDisappearedWait = false,
        )
        consentTransitionStage = stage
        consentWindowOwnership = OcrConsentWindowOwnership.CONFIRMED_SYSTEM_ONLY
        clearPrimaryForTransientTransitionLocked()
        lastObservedNodes = emptyList()
        currentImeVisible = false
        currentFocusedEditable = false
        currentPkg = sysPkg
        if (sysActivity.isNotBlank()) {
            currentActivity = sysActivity
        }
        currentWindowId = sysWindowId
        currentSource = WeChatWindowSource.NON_WECHAT
    }

    /**
     * Pre-RESULT_OK short-window live verification when a transient unreadable deferral occurs while
     * the user is selecting on an already-confirmed system projection picker.
     * Never extends 1500ms or expiresAtMs, never restores primary identity, never triggers capture/reception,
     * and requires fresh live foreground proof (never empty fallback or bridge-only).
     */
    internal fun confirmLivePreResultWaitingWindowIfMatching(
        pkg: String,
        activity: String = "",
        windowTitle: String = "",
        windowId: Int,
        osWindowUserMatchPrimary: Boolean? = null,
        visibleWindows: List<VisibleWindowMeta> = emptyList(),
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
        expectedConsentSessionId: Long = -1L,
        sampleStartedAtMs: Long,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
        deviceUnlocked: Boolean = true,
        preSampleContext: OcrPreSampleContext? = null,
        conflictingEvidence: Boolean = false,
        probeErrorCode: String = "",
        nowMsProvider: (() -> Long)? = null,
    ): PreResultWaitRecheckOutcome = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = nowMsProvider?.invoke() ?: resolveWallNow(nowMs)
        val snap = pendingOcrConsentSnapshot
            ?: return@synchronized PreResultWaitRecheckOutcome(ok = false, eligible = false)
        if (expectedConsentSessionId > 0L && snap.consentSessionId != expectedConsentSessionId) {
            return@synchronized PreResultWaitRecheckOutcome(ok = false, eligible = false)
        }
        if (preSampleContext != null) {
            if (!preSampleContext.hadActiveSnapshot ||
                preSampleContext.consentSessionId != snap.consentSessionId ||
                preSampleContext.expectedWindowId != snap.expectedWindowId ||
                preSampleContext.flowId != snap.pendingVerificationFlow?.flowId.orEmpty() ||
                preSampleContext.verificationEpoch != snap.verificationEpoch
            ) {
                return@synchronized PreResultWaitRecheckOutcome(ok = false, eligible = false)
            }
        }
        val cleanMode = snap.consentOcrMode.trim()
        if (!isLiveOcrConsentMode(cleanMode)) {
            return@synchronized PreResultWaitRecheckOutcome(ok = false, eligible = false)
        }
        if (snap.systemConsentConfirmed) {
            return@synchronized PreResultWaitRecheckOutcome(ok = true, eligible = false)
        }
        val hasBridge = snap.consentActivityWindowId != null || snap.confirmedBridgeWindowIds.isNotEmpty()
        val hasSysPicker = snap.confirmedProjectionWindowIds.isNotEmpty()
        if (!hasBridge || !hasSysPicker) {
            return@synchronized PreResultWaitRecheckOutcome(ok = false, eligible = false)
        }
        if (snap.preResultSelectorDisappearedWait && !hasConfirmedSingleAppSelectorLocked(snap)) {
            return@synchronized PreResultWaitRecheckOutcome(ok = false, eligible = false)
        }
        val transientStart = snap.transientUnreadableStartedAtMs
        if (transientStart == null && !snap.preResultSelectorDisappearedWait) {
            return@synchronized PreResultWaitRecheckOutcome(ok = true, eligible = false)
        }

        if (preSampleContext != null &&
            (preSampleContext.transientStartedAtMs != transientStart ||
                preSampleContext.preResultSelectorDisappearedWait != snap.preResultSelectorDisappearedWait ||
                snap.transientDeferralSeq != preSampleContext.transientDeferralSeq)
        ) {
            return@synchronized PreResultWaitRecheckOutcome(
                ok = true,
                eligible = false,
                shouldContinue = true,
            )
        }

        fun markPreRecheckOutcome(outcome: LivePreResultRecheckOutcome) {
            if (liveTimingState.consentSessionId == snap.consentSessionId) {
                liveTimingState = liveTimingState.copy(preResultRecheckOutcome = outcome)
            }
        }

        val cleanFlow = expectedFlowId.trim()
        val curFlow = pendingVerificationFlow
        val flowMismatch = (cleanFlow.isNotEmpty() && snap.pendingVerificationFlow?.flowId != cleanFlow) ||
            snap.pendingVerificationFlow?.flowId.orEmpty() != curFlow?.flowId.orEmpty()
        val epochMismatch = (expectedVerificationEpoch >= 0L &&
            (snap.verificationEpoch != expectedVerificationEpoch || contactVerificationEpoch != expectedVerificationEpoch)) ||
            snap.verificationEpoch != contactVerificationEpoch
        val expectedBoundId = config.boundWechatId.trim()
        val configMismatch = snap.boundWechatId != expectedBoundId ||
            snap.subscriptionId != config.subscriptionId.trim() ||
            snap.bindingVersion != config.bindingVersion ||
            snap.managedProfileActive != config.managedProfileActive ||
            (snap.verifiedPrimaryWechatId.isNotBlank() && snap.verifiedPrimaryWechatId != expectedBoundId)
        if (flowMismatch || epochMismatch || configMismatch) {
            val code = when {
                configMismatch -> "CONFIG_CHANGED"
                cleanFlow.isNotEmpty() && snap.pendingVerificationFlow?.flowId != cleanFlow -> "STALE_FLOW"
                else -> "STALE_SESSION"
            }
            markPreRecheckOutcome(LivePreResultRecheckOutcome.REJECTED)
            discardConsentLocked(
                code = code,
                ownership = OcrConsentWindowOwnership.UNEXPECTED_APP,
                eventKind = OcrConsentEventKind.SUSPENSION_EXPIRY,
                triggerPath = OcrConsentTriggerPath.SUSPENSION_CHECK,
                visible = visibleWindows,
                eventWindowId = windowId,
                diagSnap = snap,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            markIsolationBlockedLocked(nowMs)
            currentSource = WeChatWindowSource.UNKNOWN
            return@synchronized PreResultWaitRecheckOutcome(
                ok = false,
                errorCode = "OCR_CONSENT_MISMATCH",
                reasonZh = "核验会话或绑定配置已变更，已中止等待授权",
            )
        }

        if (!deviceUnlocked) {
            markPreRecheckOutcome(LivePreResultRecheckOutcome.REJECTED)
            discardConsentLocked(
                code = "SCREEN_LOCKED",
                ownership = OcrConsentWindowOwnership.UNEXPECTED_APP,
                eventKind = OcrConsentEventKind.SUSPENSION_EXPIRY,
                triggerPath = OcrConsentTriggerPath.SUSPENSION_CHECK,
                visible = visibleWindows,
                eventWindowId = windowId,
                diagSnap = snap,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            markIsolationBlockedLocked(nowMs)
            currentSource = WeChatWindowSource.UNKNOWN
            return@synchronized PreResultWaitRecheckOutcome(
                ok = false,
                errorCode = "SCREEN_LOCKED",
                reasonZh = "屏幕已锁定或熄屏，已中止等待授权",
            )
        }

        val floorAtStart = preSampleContext?.floorAtSampleStartMs ?: snap.transientMonotonicFloorMs
        val timingFailure = classifyTimingFailureLocked(
            snap = snap,
            nowMs = nowMs,
            sampleStartedAtMs = sampleStartedAtMs,
            floorAtSampleStartMs = floorAtStart,
            transientStartAtSampleStartMs = transientStart,
        )
        if (timingFailure == OcrConsentTimingFailureKind.CLOCK_ROLLBACK) {
            markPreRecheckOutcome(LivePreResultRecheckOutcome.REJECTED)
            discardConsentLocked(
                code = "CLOCK_ROLLBACK",
                ownership = consentWindowOwnership,
                eventKind = OcrConsentEventKind.SUSPENSION_EXPIRY,
                triggerPath = OcrConsentTriggerPath.SUSPENSION_CHECK,
                visible = visibleWindows,
                eventWindowId = windowId,
                timingFailureKind = OcrConsentTimingFailureKind.CLOCK_ROLLBACK,
                diagSnap = snap,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            markIsolationBlockedLocked(nowMs)
            currentSource = WeChatWindowSource.UNKNOWN
            return@synchronized PreResultWaitRecheckOutcome(
                ok = false,
                errorCode = "CLOCK_ROLLBACK",
                reasonZh = "检测到系统时钟倒退，已拒绝继续等待",
            )
        }
        if (timingFailure == OcrConsentTimingFailureKind.TIMEOUT) {
            val ttlExpiredWhileTransientOk = nowMs > snap.expiresAtMs &&
                (transientStart == null || (nowMs - transientStart) <= transientGraceMsFor(snap))
            val failCode = if (ttlExpiredWhileTransientOk) {
                "EXPIRED"
            } else {
                transientDeferralFailureReasonLocked(snap)
            }
            markPreRecheckOutcome(LivePreResultRecheckOutcome.REJECTED)
            discardConsentLocked(
                code = failCode,
                ownership = if (failCode == "EXPIRED") consentWindowOwnership else OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE,
                eventKind = OcrConsentEventKind.SUSPENSION_EXPIRY,
                triggerPath = OcrConsentTriggerPath.SUSPENSION_CHECK,
                visible = visibleWindows,
                eventWindowId = windowId,
                timingFailureKind = OcrConsentTimingFailureKind.TIMEOUT,
                diagSnap = snap,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            markIsolationBlockedLocked(nowMs)
            currentSource = WeChatWindowSource.UNKNOWN
            return@synchronized PreResultWaitRecheckOutcome(
                ok = false,
                errorCode = "OCR_CONSENT_TIMEOUT",
                reasonZh = "单次屏幕识字授权或短暂不可读过渡已超时",
            )
        }

        if (osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(windowTitle) ||
            inAppAccountSwitched ||
            currentSource == WeChatWindowSource.CLONE_B ||
            currentSource == WeChatWindowSource.DUAL_APP_CHOOSER ||
            visibleWindows.any { isWindowCloneSignal(it) }
        ) {
            markPreRecheckOutcome(LivePreResultRecheckOutcome.REJECTED)
            discardConsentLocked(
                code = "CLONE",
                ownership = OcrConsentWindowOwnership.CLONE_OR_CHOOSER,
                eventKind = OcrConsentEventKind.SUSPENSION_EXPIRY,
                triggerPath = OcrConsentTriggerPath.SUSPENSION_CHECK,
                visible = visibleWindows,
                eventWindowId = windowId,
                diagSnap = snap,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            markIsolationBlockedLocked(nowMs)
            currentSource = WeChatWindowSource.CLONE_B
            return@synchronized PreResultWaitRecheckOutcome(
                ok = false,
                errorCode = "CLONE_WINDOW_FORBIDDEN",
                reasonZh = "检测到分身或切换账号风险，已中止等待授权",
            )
        }

        val singleIfAny = visibleWindows.singleOrNull()
        val preCleanPkg = pkg.trim()
        val cleanAct = activity.trim()
        val pkgConflictsWithSingle = singleIfAny != null &&
            preCleanPkg.isNotBlank() &&
            singleIfAny.pkg.trim().isNotBlank() &&
            preCleanPkg != singleIfAny.pkg.trim()
        val winIdConflictsWithSingle = singleIfAny != null &&
            windowId > 0 &&
            singleIfAny.windowId > 0 &&
            windowId != singleIfAny.windowId
        val multiWinMatchedTopMeta = if (visibleWindows.size > 1 && (preCleanPkg.isNotBlank() || windowId > 0)) {
            visibleWindows.singleOrNull { w ->
                (preCleanPkg.isBlank() || w.pkg.trim() == preCleanPkg) &&
                    (windowId <= 0 || w.windowId == windowId)
            }
        } else {
            null
        }
        val multiWinTopMetaConflict = visibleWindows.size > 1 && (
            ((preCleanPkg.isNotBlank() || windowId > 0) && multiWinMatchedTopMeta == null) ||
                (multiWinMatchedTopMeta != null && windowTitle.isNotBlank() &&
                    multiWinMatchedTopMeta.windowTitle.isNotBlank() &&
                    windowTitle != multiWinMatchedTopMeta.windowTitle) ||
                (multiWinMatchedTopMeta != null && osWindowUserMatchPrimary != null &&
                    multiWinMatchedTopMeta.osWindowUserMatchPrimary != null &&
                    osWindowUserMatchPrimary != multiWinMatchedTopMeta.osWindowUserMatchPrimary)
        )
        val unexpectedForeignPkgOnEmptyVisible = visibleWindows.isEmpty() &&
            preCleanPkg.isNotBlank() &&
            preCleanPkg != "com.android.systemui" &&
            preCleanPkg != WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE
        val midSampleWindowMutated = preSampleContext != null &&
            (preSampleContext.observedWindowIdAtStart != currentWindowId ||
                preSampleContext.observedPkgAtStart != currentPkg ||
                preSampleContext.transientUnreadableWindowIdAtStart != snap.transientUnreadableWindowId)
        if (conflictingEvidence ||
            probeErrorCode == "CONFLICTING_WINDOW_EVIDENCE" ||
            probeErrorCode == "WINDOW_CHANGED_DURING_PROBE" ||
            pkgConflictsWithSingle ||
            winIdConflictsWithSingle ||
            multiWinTopMetaConflict ||
            unexpectedForeignPkgOnEmptyVisible ||
            midSampleWindowMutated
        ) {
            markPreRecheckOutcome(LivePreResultRecheckOutcome.REJECTED)
            discardConsentLocked(
                code = "CONFLICTING_WINDOW_EVIDENCE",
                ownership = OcrConsentWindowOwnership.UNEXPECTED_APP,
                eventKind = OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT,
                triggerPath = OcrConsentTriggerPath.SUSPENSION_CHECK,
                visible = visibleWindows,
                eventWindowId = windowId,
                diagSnap = snap,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            markIsolationBlockedLocked(nowMs)
            currentSource = WeChatWindowSource.UNKNOWN
            return@synchronized PreResultWaitRecheckOutcome(
                ok = false,
                errorCode = "WECHAT_SOURCE_UNKNOWN",
                reasonZh = "采样期间窗口状态不一致或发生切换，已中止本轮等待授权",
            )
        }

        if (visibleWindows.isEmpty()) {
            if (!hasConfirmedSingleAppSelectorLocked(snap)) {
                val blockedPromptEmpty = WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(
                    activity = cleanAct,
                    windowTitle = windowTitle,
                ) || WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(windowTitle) ||
                    (preCleanPkg == "com.android.systemui" &&
                        windowId > 0 &&
                        windowId !in snap.confirmedProjectionWindowIds &&
                        windowId != snap.projectionDialogId) ||
                    (preCleanPkg == "" &&
                        windowId > 0 &&
                        windowId !in snap.confirmedProjectionWindowIds &&
                        windowId != snap.expectedWindowId) ||
                    preCleanPkg == WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE
                if (blockedPromptEmpty) {
                    markPreRecheckOutcome(LivePreResultRecheckOutcome.REJECTED)
                    discardConsentLocked(
                        code = if (preCleanPkg == "com.android.systemui") "SYSTEM_OTHER" else "UNEXPECTED_APP",
                        ownership = OcrConsentWindowOwnership.UNEXPECTED_APP,
                        eventKind = OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT,
                        triggerPath = OcrConsentTriggerPath.SUSPENSION_CHECK,
                        visible = visibleWindows,
                        eventWindowId = windowId,
                        diagSnap = snap,
                    )
                    invalidateContinuityVerificationLocked(bumpEpoch = true)
                    markIsolationBlockedLocked(nowMs)
                    currentSource = WeChatWindowSource.UNKNOWN
                    return@synchronized PreResultWaitRecheckOutcome(
                        ok = false,
                        errorCode = "WECHAT_SOURCE_UNKNOWN",
                        reasonZh = "系统提示期间窗口证据异常，已中止等待授权",
                    )
                }
                // Only prompt (no confirmed AppSelector): preserve 1500ms short protection without clearing timer or upgrading wait.
                markPreRecheckOutcome(LivePreResultRecheckOutcome.STILL_UNREADABLE)
                pendingOcrConsentSnapshot = snap.copy(
                    transientUnreadableStartedAtMs = transientStart ?: nowMs,
                    preResultSelectorDisappearedWait = false,
                    transientMonotonicFloorMs = snap.transientMonotonicFloorMs?.let { maxOf(it, nowMs) } ?: nowMs,
                )
                return@synchronized PreResultWaitRecheckOutcome(
                    ok = true,
                    shouldContinue = true,
                )
            }
            val validStage = consentTransitionStage == OcrConsentTransitionStage.SUSPENDED_SYSTEM_PICKER &&
                hasConfirmedSingleAppSelectorLocked(snap)
            val validEmptyMeta = when (preCleanPkg) {
                "com.android.systemui" ->
                    (windowId <= 0 || windowId in snap.confirmedAppSelectorWindowIds) &&
                        !WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(
                            activity = cleanAct,
                            windowTitle = windowTitle,
                        ) &&
                        !WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(windowTitle) &&
                        (cleanAct.isBlank() ||
                            ScopedMediaProjectionConsentHelper.isSystemAppSelectorComponent(
                                "com.android.systemui",
                                cleanAct,
                            ))
                "" ->
                    (windowId <= 0 ||
                        windowId in snap.confirmedAppSelectorWindowIds ||
                        windowId == snap.expectedWindowId) &&
                        !WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(
                            activity = cleanAct,
                            windowTitle = windowTitle,
                        ) &&
                        !WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(windowTitle) &&
                        (cleanAct.isBlank() ||
                            ScopedMediaProjectionConsentHelper.isSystemAppSelectorComponent(
                                "com.android.systemui",
                                cleanAct,
                            ))
                else -> false
            }
            if (!validStage || !validEmptyMeta) {
                markPreRecheckOutcome(LivePreResultRecheckOutcome.REJECTED)
                discardConsentLocked(
                    code = if (preCleanPkg == "com.android.systemui") "SYSTEM_OTHER" else "UNEXPECTED_APP",
                    ownership = OcrConsentWindowOwnership.UNEXPECTED_APP,
                    eventKind = OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT,
                    triggerPath = OcrConsentTriggerPath.SUSPENSION_CHECK,
                    visible = visibleWindows,
                    eventWindowId = windowId,
                    diagSnap = snap,
                )
                invalidateContinuityVerificationLocked(bumpEpoch = true)
                markIsolationBlockedLocked(nowMs)
                currentSource = WeChatWindowSource.UNKNOWN
                return@synchronized PreResultWaitRecheckOutcome(
                    ok = false,
                    errorCode = "WECHAT_SOURCE_UNKNOWN",
                    reasonZh = "系统单应用选择期间窗口证据异常，已中止等待授权",
                )
            }
            if (transientStart != null && sampleStartedAtMs < transientStart) {
                markPreRecheckOutcome(LivePreResultRecheckOutcome.STILL_UNREADABLE)
                pendingOcrConsentSnapshot = snap.copy(
                    transientMonotonicFloorMs = snap.transientMonotonicFloorMs?.let { maxOf(it, nowMs) } ?: nowMs,
                )
                return@synchronized PreResultWaitRecheckOutcome(
                    ok = true,
                    shouldContinue = true,
                )
            }
            // Confirmed bridge + confirmed system single-app selector in this session, clean vis=0/unread=0:
            // hold restricted suspension within original expiresAtMs while keeping primary/contact cleared.
            markPreRecheckOutcome(LivePreResultRecheckOutcome.STILL_UNREADABLE)
            val floor = snap.transientMonotonicFloorMs?.let { maxOf(it, nowMs) } ?: nowMs
            pendingOcrConsentSnapshot = snap.copy(
                transientUnreadableStartedAtMs = null,
                transientUnreadableWindowId = null,
                activeTransientOrigin = OcrTransientWindowOrigin.NONE,
                transientMonotonicFloorMs = floor,
                preResultSelectorDisappearedWait = true,
                requiresSoleReadablePrimaryOnRestore = true,
            )
            consentTransitionStage = OcrConsentTransitionStage.SUSPENDED_SYSTEM_PICKER
            consentWindowOwnership = OcrConsentWindowOwnership.CONFIRMED_SYSTEM_ONLY
            clearPrimaryVerificationLocked(preserveStepAnchorInFlow = true)
            lastObservedNodes = emptyList()
            currentImeVisible = false
            currentFocusedEditable = false
            currentSource = WeChatWindowSource.NON_WECHAT
            if (preCleanPkg == "com.android.systemui") {
                currentPkg = preCleanPkg
                if (cleanAct.isNotBlank()) currentActivity = cleanAct
                if (windowId > 0) currentWindowId = windowId
            }
            return@synchronized PreResultWaitRecheckOutcome(
                ok = true,
                shouldContinue = true,
            )
        }

        if (visibleWindows.size > 1) {
            val focusedWins = visibleWindows.filter { it.isFocused }
            val benignOverlayOverlap = if (visibleWindows.size == 2 &&
                visibleWindows.distinctBy { it.windowId }.size == 2 &&
                focusedWins.size == 1 &&
                visibleWindows.all { w ->
                    w.windowId > 0 &&
                        w.rootReadable &&
                        w.pkg.trim().isNotBlank() &&
                        w.osWindowUserMatchPrimary != false &&
                        !isWindowCloneSignal(w) &&
                        !WeChatInAppAccountDetector.hasCloneTitleMarker(w.windowTitle)
                } &&
                !WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(cleanAct, emptyList())
            ) {
                val focusedOverlay = focusedWins.single()
                val backgroundWin = visibleWindows.first { it !== focusedOverlay }
                val overlayPkg = focusedOverlay.pkg.trim()
                val validSysOverlay = overlayPkg == "com.android.systemui" &&
                    focusedOverlay.windowId != snap.expectedWindowId &&
                    focusedOverlay.windowId != snap.consentActivityWindowId &&
                    focusedOverlay.windowId !in snap.confirmedBridgeWindowIds &&
                    focusedOverlay.windowId in snap.confirmedProjectionWindowIds &&
                    (snap.projectionDialogId == null || focusedOverlay.windowId == snap.projectionDialogId) &&
                    !WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(focusedOverlay.windowTitle) &&
                    !WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(
                        activity = cleanAct,
                        windowTitle = focusedOverlay.windowTitle,
                    ) &&
                    (cleanAct.isBlank() ||
                        cleanAct == snap.projectionDialogActivity ||
                        WeChatInAppAccountDetector.isTrustedSystemProjectionConsentWindow(
                            pkg = "com.android.systemui",
                            activity = cleanAct,
                            windowTitle = focusedOverlay.windowTitle,
                            projectionControlsPresent = false,
                        ))
                val validOwnOverlay = overlayPkg == WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE &&
                    focusedOverlay.windowId != snap.expectedWindowId &&
                    ((snap.consentActivityWindowId != null && focusedOverlay.windowId == snap.consentActivityWindowId) ||
                        focusedOverlay.windowId in snap.confirmedBridgeWindowIds) &&
                    !WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(focusedOverlay.windowTitle) &&
                    (cleanAct.isBlank() ||
                        WeChatInAppAccountDetector.isTrustedOwnOcrConsentActivityWindow(
                            pkg = WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE,
                            activity = cleanAct,
                            windowTitle = focusedOverlay.windowTitle,
                            windowId = focusedOverlay.windowId,
                            expectedConsentWindowId = snap.consentActivityWindowId,
                        ))
                val validExpectedPrimaryBg = backgroundWin.pkg.trim() == WECHAT_PACKAGE &&
                    snap.expectedWindowId > 0 &&
                    backgroundWin.windowId == snap.expectedWindowId &&
                    backgroundWin.windowId != focusedOverlay.windowId &&
                    !backgroundWin.isFocused &&
                    !backgroundWin.isDialog &&
                    !WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(
                        windowTitle = backgroundWin.windowTitle,
                    )
                val topTitleConsistent = windowTitle.isBlank() ||
                    (!WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(windowTitle = windowTitle) &&
                        (multiWinMatchedTopMeta == backgroundWin ||
                            !WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(windowTitle)))
                (validSysOverlay || validOwnOverlay) && validExpectedPrimaryBg && topTitleConsistent
            } else {
                false
            }
            if (benignOverlayOverlap) {
                // Brief registered-overlay + primary-WeChat overlap: keep waiting within original 1500ms budget
                // without clearing transient deferral, claiming primary readable, or restoring identity.
                markPreRecheckOutcome(LivePreResultRecheckOutcome.STILL_UNREADABLE)
                pendingOcrConsentSnapshot = snap.copy(
                    transientUnreadableStartedAtMs = transientStart ?: nowMs,
                    preResultSelectorDisappearedWait = false,
                    transientMonotonicFloorMs = snap.transientMonotonicFloorMs?.let { maxOf(it, nowMs) } ?: nowMs,
                )
                return@synchronized PreResultWaitRecheckOutcome(
                    ok = true,
                    clearedToSystemWait = false,
                    clearedToPrimaryReturn = false,
                    shouldContinue = true,
                )
            }
            val unknownWins = visibleWindows.filter { !it.rootReadable || it.pkg.isBlank() }
            markPreRecheckOutcome(LivePreResultRecheckOutcome.REJECTED)
            discardConsentLocked(
                code = if (unknownWins.isNotEmpty()) "UNREADABLE_WINDOW" else "MULTIPLE_WINDOWS",
                ownership = if (unknownWins.isNotEmpty()) {
                    OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE
                } else {
                    OcrConsentWindowOwnership.UNEXPECTED_APP
                },
                eventKind = OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT,
                triggerPath = OcrConsentTriggerPath.SUSPENSION_CHECK,
                visible = visibleWindows,
                eventWindowId = windowId,
                diagSnap = snap,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            markIsolationBlockedLocked(nowMs)
            currentSource = WeChatWindowSource.UNKNOWN
            return@synchronized PreResultWaitRecheckOutcome(
                ok = false,
                errorCode = "WECHAT_SOURCE_UNKNOWN",
                reasonZh = "检测到多窗口或浮窗遮挡，已中止等待授权",
            )
        }

        val single = visibleWindows.single()
        val cleanPkg = preCleanPkg

        // 1. Fresh proof: exact registered confirmed system projection window still focused, readable, unique, risk-free.
        val matchesSameConfirmedSystemPicker = single.rootReadable &&
            single.pkg.trim() == "com.android.systemui" &&
            (cleanPkg.isBlank() || cleanPkg == "com.android.systemui") &&
            single.windowId > 0 &&
            single.windowId != snap.expectedWindowId &&
            single.windowId != snap.consentActivityWindowId &&
            single.windowId !in snap.confirmedBridgeWindowIds &&
            single.windowId in snap.confirmedProjectionWindowIds &&
            (snap.projectionDialogId == null || single.windowId == snap.projectionDialogId) &&
            (windowId <= 0 || windowId == single.windowId) &&
            single.isFocused &&
            !single.isDialog &&
            single.osWindowUserMatchPrimary != false &&
            !WeChatInAppAccountDetector.isWeChatPackage(single.pkg) &&
            !WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(single.windowTitle) &&
            !WeChatInAppAccountDetector.hasCloneTitleMarker(single.windowTitle) &&
            !WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(activity = cleanAct, windowTitle = single.windowTitle) &&
            (cleanAct.isBlank() ||
                cleanAct == snap.projectionDialogActivity ||
                WeChatInAppAccountDetector.isTrustedSystemProjectionConsentWindow(
                    pkg = "com.android.systemui",
                    activity = cleanAct,
                    windowTitle = single.windowTitle,
                    projectionControlsPresent = false,
                ))

        if (matchesSameConfirmedSystemPicker) {
            if (transientStart != null && sampleStartedAtMs < transientStart) {
                // Sample must have started during/after this transient interval to count as fresh proof.
                markPreRecheckOutcome(LivePreResultRecheckOutcome.STILL_UNREADABLE)
                return@synchronized PreResultWaitRecheckOutcome(ok = true, shouldContinue = true)
            }
            val effAct = cleanAct.ifBlank {
                if (single.windowId in snap.confirmedAppSelectorWindowIds) {
                    snap.confirmedAppSelectorActivity
                } else {
                    snap.projectionDialogActivity
                }
            }
            val nextStage = if (ScopedMediaProjectionConsentHelper.isSystemAppSelectorComponent(
                    "com.android.systemui",
                    effAct,
                )
            ) {
                OcrConsentTransitionStage.SUSPENDED_SYSTEM_PICKER
            } else {
                OcrConsentTransitionStage.SUSPENDED_SYSTEM_PROMPT
            }
            markPreRecheckOutcome(LivePreResultRecheckOutcome.CLEARED_SYSTEM_WAITING)
            clearTransientUnreadableToSystemWaitLocked(
                snap = snap,
                nowMs = nowMs,
                stage = nextStage,
                sysPkg = "com.android.systemui",
                sysActivity = effAct,
                sysWindowId = single.windowId,
            )
            return@synchronized PreResultWaitRecheckOutcome(
                ok = true,
                clearedToSystemWait = true,
                shouldContinue = false,
            )
        }

        // 2. Fresh proof: original primary WeChat window uniquely focused & readable (keep waiting for user consent without restoring identity).
        val matchesSolePrimaryWeChat = isSoleReadableExpectedPrimaryWindowLocked(
            snap = snap,
            pkg = if (cleanPkg.isNotBlank()) cleanPkg else single.pkg,
            windowTitle = windowTitle.ifBlank { single.windowTitle },
            windowId = if (windowId > 0) windowId else single.windowId,
            osWindowUserMatchPrimary = osWindowUserMatchPrimary ?: single.osWindowUserMatchPrimary,
            visibleWindows = visibleWindows,
            requireFocused = true,
            requireExactWeChatPkg = true,
        )
        if (matchesSolePrimaryWeChat && !single.isDialog && (transientStart == null || sampleStartedAtMs >= transientStart)) {
            markPreRecheckOutcome(LivePreResultRecheckOutcome.CLEARED_PRIMARY_READABLE)
            pendingOcrConsentSnapshot = clearTransientUnreadableWithPrimaryProofLocked(
                snap,
                nowMs,
                OcrConsentTriggerPath.SUSPENSION_CHECK,
            )
            consentTransitionStage = OcrConsentTransitionStage.SUSPENDED_RETURNING
            consentWindowOwnership = OcrConsentWindowOwnership.PRIMARY_SOLE_READABLE
            clearPrimaryForTransientTransitionLocked()
            currentPkg = WECHAT_PACKAGE
            currentWindowId = snap.expectedWindowId
            currentSource = WeChatWindowSource.UNKNOWN
            return@synchronized PreResultWaitRecheckOutcome(
                ok = true,
                clearedToPrimaryReturn = true,
                shouldContinue = false,
            )
        }

        // 3. Same transient unreadable primary WeChat or same unreadable confirmed system window within 1500ms -> keep waiting strictly within 1500ms.
        val stillExpectedTransientUnreadable = !single.rootReadable &&
            single.windowId > 0 &&
            !single.isDialog &&
            single.osWindowUserMatchPrimary != false &&
            !WeChatInAppAccountDetector.hasCloneTitleMarker(single.windowTitle) &&
            !WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(activity = cleanAct, windowTitle = single.windowTitle) &&
            ((single.windowId == snap.expectedWindowId &&
                (single.pkg.isBlank() || single.pkg.trim() == WECHAT_PACKAGE) &&
                (snap.transientUnreadableWindowId == null || snap.transientUnreadableWindowId == snap.expectedWindowId)) ||
                (single.windowId in snap.confirmedProjectionWindowIds &&
                    (single.pkg.isBlank() || single.pkg.trim() == "com.android.systemui") &&
                    (snap.transientUnreadableWindowId == null || snap.transientUnreadableWindowId == single.windowId)))

        if (stillExpectedTransientUnreadable) {
            markPreRecheckOutcome(LivePreResultRecheckOutcome.STILL_UNREADABLE)
            pendingOcrConsentSnapshot = snap.copy(
                transientUnreadableStartedAtMs = transientStart ?: nowMs,
                preResultSelectorDisappearedWait = false,
                transientMonotonicFloorMs = snap.transientMonotonicFloorMs?.let { maxOf(it, nowMs) } ?: nowMs,
            )
            return@synchronized PreResultWaitRecheckOutcome(
                ok = true,
                shouldContinue = true,
            )
        }

        // 4. Bridge alone, unfamiliar window, small dialog, wrong app, changed WeChat window, or contradiction -> reject immediately!
        val failCode = when {
            single.pkg.trim() == WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE ||
                single.windowId == snap.consentActivityWindowId ||
                single.windowId in snap.confirmedBridgeWindowIds -> "OWN_WINDOW_ONLY"
            WeChatInAppAccountDetector.isWeChatPackage(single.pkg) &&
                snap.expectedWindowId > 0 &&
                single.windowId != snap.expectedWindowId -> "RETURN_WINDOW_CHANGED"
            !single.rootReadable -> transientDeferralFailureReasonLocked(snap)
            else -> "UNEXPECTED_APP"
        }
        markPreRecheckOutcome(LivePreResultRecheckOutcome.REJECTED)
        discardConsentLocked(
            code = failCode,
            ownership = when (failCode) {
                "RETURN_WINDOW_CHANGED" -> OcrConsentWindowOwnership.CHANGED_PRIMARY_WINDOW
                transientDeferralFailureReasonLocked(snap) -> OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE
                else -> OcrConsentWindowOwnership.UNEXPECTED_APP
            },
            eventKind = OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT,
            triggerPath = OcrConsentTriggerPath.SUSPENSION_CHECK,
            visible = visibleWindows,
            eventWindowId = if (single.windowId > 0) single.windowId else windowId,
            diagSnap = snap,
        )
        invalidateContinuityVerificationLocked(bumpEpoch = true)
        markIsolationBlockedLocked(nowMs)
        currentSource = WeChatWindowSource.UNKNOWN
        PreResultWaitRecheckOutcome(
            ok = false,
            errorCode = "WECHAT_SOURCE_UNKNOWN",
            reasonZh = "系统选择弹窗状态异常或出现非预期窗口，已中止单次授权等待",
        )
    }

    internal fun noteLiveOcrForegroundServiceEntered(
        expectedConsentSessionId: Long = -1L,
        ocrMode: String,
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): Boolean = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        val cleanMode = ocrMode.trim()
        if (!isLiveOcrConsentMode(cleanMode)) {
            return@synchronized false
        }
        if (expectedConsentSessionId <= 0L) {
            return@synchronized false
        }
        val snap = pendingOcrConsentSnapshot ?: return@synchronized false
        if (snap.consentSessionId != expectedConsentSessionId) {
            return@synchronized false
        }
        if (!snap.systemConsentConfirmed) {
            return@synchronized false
        }
        if (snap.consentOcrMode.isNotBlank() && snap.consentOcrMode != cleanMode) {
            return@synchronized false
        }
        val cleanFlow = expectedFlowId.trim()
        val flowMismatch = (cleanFlow.isNotEmpty() && snap.pendingVerificationFlow?.flowId != cleanFlow) ||
            snap.pendingVerificationFlow?.flowId.orEmpty() != pendingVerificationFlow?.flowId.orEmpty()
        val epochMismatch = (expectedVerificationEpoch >= 0L &&
            (snap.verificationEpoch != expectedVerificationEpoch || contactVerificationEpoch != expectedVerificationEpoch)) ||
            snap.verificationEpoch != contactVerificationEpoch
        val expectedBoundId = config.boundWechatId.trim()
        val configMismatch = snap.boundWechatId != expectedBoundId ||
            snap.subscriptionId != config.subscriptionId.trim() ||
            snap.bindingVersion != config.bindingVersion ||
            snap.managedProfileActive != config.managedProfileActive ||
            (snap.verifiedPrimaryWechatId.isNotBlank() && snap.verifiedPrimaryWechatId != expectedBoundId)
        if (flowMismatch || epochMismatch || configMismatch) {
            return@synchronized false
        }
        if (liveTimingState.consentSessionId == snap.consentSessionId) {
            liveTimingState = liveTimingState.copy(
                mode = mapLiveTimingMode(cleanMode),
                foregroundServiceEnteredAtMs = liveTimingState.foregroundServiceEnteredAtMs ?: nowMs,
            )
        }
        true
    }

    internal fun isActiveConfirmedLiveConsentSession(
        expectedConsentSessionId: Long,
        ocrMode: String,
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
    ): Boolean = synchronized(lock) {
        if (expectedConsentSessionId <= 0L) return@synchronized false
        val cleanMode = ocrMode.trim()
        if (!isLiveOcrConsentMode(cleanMode)) return@synchronized false
        val snap = pendingOcrConsentSnapshot ?: return@synchronized false
        if (!snap.systemConsentConfirmed) return@synchronized false
        if (snap.consentSessionId != expectedConsentSessionId) return@synchronized false
        if (snap.consentOcrMode.isNotBlank() && snap.consentOcrMode != cleanMode) return@synchronized false
        if (inAppAccountSwitched ||
            currentSource == WeChatWindowSource.CLONE_B ||
            currentSource == WeChatWindowSource.DUAL_APP_CHOOSER
        ) {
            return@synchronized false
        }
        val cleanFlow = expectedFlowId.trim()
        val flowMismatch = (cleanFlow.isNotEmpty() && snap.pendingVerificationFlow?.flowId != cleanFlow) ||
            snap.pendingVerificationFlow?.flowId.orEmpty() != pendingVerificationFlow?.flowId.orEmpty()
        val epochMismatch = (expectedVerificationEpoch >= 0L &&
            (snap.verificationEpoch != expectedVerificationEpoch || contactVerificationEpoch != expectedVerificationEpoch)) ||
            snap.verificationEpoch != contactVerificationEpoch
        val expectedBoundId = config.boundWechatId.trim()
        val configMismatch = snap.boundWechatId != expectedBoundId ||
            snap.subscriptionId != config.subscriptionId.trim() ||
            snap.bindingVersion != config.bindingVersion ||
            snap.managedProfileActive != config.managedProfileActive ||
            (snap.verifiedPrimaryWechatId.isNotBlank() && snap.verifiedPrimaryWechatId != expectedBoundId)
        !flowMismatch && !epochMismatch && !configMismatch
    }

    internal fun isLiveTransientMetadataProbeEligible(
        expectedConsentSessionId: Long = -1L,
        ocrMode: String,
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
    ): Boolean = synchronized(lock) {
        if (!isActiveConfirmedLiveConsentSession(
                expectedConsentSessionId = expectedConsentSessionId,
                ocrMode = ocrMode,
                expectedFlowId = expectedFlowId,
                expectedVerificationEpoch = expectedVerificationEpoch,
            )
        ) {
            return@synchronized false
        }
        val snap = pendingOcrConsentSnapshot ?: return@synchronized false
        snap.transientUnreadableStartedAtMs != null &&
            snap.activeTransientOrigin == OcrTransientWindowOrigin.EXPECTED_PRIMARY
    }

    private var nextLiveCaptureProbeToken: Long = 1L
    private val activeLiveCaptureProbeTokens = LinkedHashSet<Long>()

    internal fun beginLiveCaptureProbeFence(): Long = synchronized(lock) {
        val token = nextLiveCaptureProbeToken++
        if (nextLiveCaptureProbeToken <= 0L) {
            nextLiveCaptureProbeToken = 1L
        }
        activeLiveCaptureProbeTokens.add(token)
        token
    }

    internal fun stopLiveCaptureProbeFence(token: Long): Unit = synchronized(lock) {
        if (token > 0L) {
            activeLiveCaptureProbeTokens.remove(token)
        }
    }

    internal fun noteOcrConsentActivityWindow(windowId: Int, nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS) {
        confirmAndNoteOcrConsentActivityWindow(windowId = windowId, nowMs = nowMs)
    }

    internal fun noteOcrConsentActivityWindowIfUnregistered(
        windowId: Int,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ) {
        val alreadyRegistered = synchronized(lock) {
            pendingOcrConsentSnapshot?.consentActivityWindowId != null
        }
        if (!alreadyRegistered) {
            confirmAndNoteOcrConsentActivityWindow(windowId = windowId, nowMs = nowMs)
        }
    }

    internal fun confirmAndNoteOcrConsentActivityWindow(
        windowId: Int,
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
        expectedPreviousBridgeWindowId: Int = -1,
        expectedConsentSessionId: Long = -1L,
    ): Boolean = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        val preCheckSnap = pendingOcrConsentSnapshot
        if (expectedConsentSessionId > 0L &&
            (preCheckSnap == null || preCheckSnap.consentSessionId != expectedConsentSessionId)
        ) {
            return@synchronized false
        }
        if (expireTransientDeferralIfNeededLocked(
                nowMs = nowMs,
                eventKind = OcrConsentEventKind.OWN_WINDOW_CONFIRM,
                triggerPath = OcrConsentTriggerPath.OWN_WINDOW_CONFIRM,
                eventWindowId = windowId,
            ) != null
        ) {
            return@synchronized false
        }
        val snap = pendingOcrConsentSnapshot ?: return@synchronized false
        if (nowMs !in snap.createdAtMs..snap.expiresAtMs) {
            discardConsentLocked(
                code = "EXPIRED",
                eventKind = OcrConsentEventKind.OWN_WINDOW_CONFIRM,
                triggerPath = OcrConsentTriggerPath.OWN_WINDOW_CONFIRM,
                eventWindowId = windowId,
            )
            return@synchronized false
        }
        if (currentSource == WeChatWindowSource.CLONE_B ||
            currentSource == WeChatWindowSource.DUAL_APP_CHOOSER ||
            inAppAccountSwitched
        ) {
            discardConsentLocked(
                code = "CLONE_OR_CHOOSER",
                ownership = OcrConsentWindowOwnership.CLONE_OR_CHOOSER,
                eventKind = OcrConsentEventKind.OWN_WINDOW_CONFIRM,
                triggerPath = OcrConsentTriggerPath.OWN_WINDOW_CONFIRM,
                eventWindowId = windowId,
            )
            return@synchronized false
        }
        val cleanExpectedFlow = expectedFlowId.trim()
        if (cleanExpectedFlow.isNotEmpty() && snap.pendingVerificationFlow?.flowId != cleanExpectedFlow) {
            return@synchronized false
        }
        if (expectedVerificationEpoch >= 0L && snap.verificationEpoch != expectedVerificationEpoch) {
            return@synchronized false
        }
        if (cleanExpectedFlow.isNotEmpty() && pendingVerificationFlow?.flowId != cleanExpectedFlow) {
            discardConsentLocked(
                code = "STALE_FLOW",
                ownership = OcrConsentWindowOwnership.UNEXPECTED_APP,
                eventKind = OcrConsentEventKind.OWN_WINDOW_CONFIRM,
                triggerPath = OcrConsentTriggerPath.OWN_WINDOW_CONFIRM,
                eventWindowId = windowId,
            )
            return@synchronized false
        }
        if (expectedVerificationEpoch >= 0L && contactVerificationEpoch != expectedVerificationEpoch) {
            discardConsentLocked(
                code = "STALE_SESSION",
                ownership = OcrConsentWindowOwnership.UNEXPECTED_APP,
                eventKind = OcrConsentEventKind.OWN_WINDOW_CONFIRM,
                triggerPath = OcrConsentTriggerPath.OWN_WINDOW_CONFIRM,
                eventWindowId = windowId,
            )
            return@synchronized false
        }
        if (snap.boundWechatId != config.boundWechatId.trim() ||
            snap.subscriptionId != config.subscriptionId.trim() ||
            snap.bindingVersion != config.bindingVersion ||
            snap.managedProfileActive != config.managedProfileActive
        ) {
            discardConsentLocked(
                code = "CONFIG_CHANGED",
                ownership = OcrConsentWindowOwnership.UNEXPECTED_APP,
                eventKind = OcrConsentEventKind.OWN_WINDOW_CONFIRM,
                triggerPath = OcrConsentTriggerPath.OWN_WINDOW_CONFIRM,
                eventWindowId = windowId,
            )
            return@synchronized false
        }
        if (windowId <= 0 || windowId == snap.expectedWindowId) {
            return@synchronized false
        }
        if (snap.consentActivityWindowId != null && snap.consentActivityWindowId != windowId) {
            val sameFlowForReattach = snap.pendingVerificationFlow?.flowId.orEmpty() == cleanExpectedFlow
            val validEpochForReattach = expectedVerificationEpoch >= 0L && snap.verificationEpoch == expectedVerificationEpoch
            val validPreviousBridge = expectedPreviousBridgeWindowId > 0 &&
                (expectedPreviousBridgeWindowId == snap.consentActivityWindowId ||
                    expectedPreviousBridgeWindowId in snap.confirmedBridgeWindowIds)
            val alreadyConfirmedForSnap = validPreviousBridge && windowId in snap.confirmedBridgeWindowIds
            if (!(sameFlowForReattach && validEpochForReattach && (validPreviousBridge || alreadyConfirmedForSnap))) {
                discardConsentLocked(
                    code = "OWN_WINDOW_CONFLICT",
                    ownership = OcrConsentWindowOwnership.UNEXPECTED_APP,
                    eventKind = OcrConsentEventKind.OWN_WINDOW_CONFIRM,
                    triggerPath = OcrConsentTriggerPath.OWN_WINDOW_CONFIRM,
                    eventWindowId = windowId,
                )
                return@synchronized false
            }
        }
        pendingOcrConsentSnapshot = snap.copy(
            consentActivityWindowId = windowId,
            confirmedBridgeWindowIds = snap.confirmedBridgeWindowIds + windowId,
            bridgeConfirmedAtMs = snap.bridgeConfirmedAtMs ?: nowMs,
        )
        if (consentTransitionStage == OcrConsentTransitionStage.SUSPENDED_PENDING) {
            consentTransitionStage = OcrConsentTransitionStage.SUSPENDED_BRIDGE
            consentWindowOwnership = OcrConsentWindowOwnership.REGISTERED_BRIDGE_ONLY
        }
        true
    }

    fun cancelOcrConsentSuspension(reasonCode: String = "OCR_CONSENT_CANCELLED") = synchronized(lock) {
        if (pendingOcrConsentSnapshot != null) {
            discardConsentLocked(
                code = reasonCode.ifBlank { "OCR_CONSENT_CANCELLED" },
                eventKind = OcrConsentEventKind.CANCEL,
                triggerPath = OcrConsentTriggerPath.CANCEL,
            )
        }
    }

    internal fun cancelOcrConsentSuspensionIfMatching(
        reasonCode: String = "OCR_CONSENT_CANCELLED",
        expectedConsentSessionId: Long = -1L,
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
    ): Boolean = synchronized(lock) {
        val snap = pendingOcrConsentSnapshot ?: return@synchronized false
        val cleanMode = snap.consentOcrMode.trim()
        val isLiveSnap = isLiveOcrConsentMode(cleanMode)
        if (expectedConsentSessionId > 0L) {
            if (snap.consentSessionId != expectedConsentSessionId) {
                return@synchronized false
            }
        } else if (isLiveSnap) {
            return@synchronized false
        }
        val cleanFlow = expectedFlowId.trim()
        if (cleanFlow.isNotEmpty() && snap.pendingVerificationFlow?.flowId != cleanFlow) {
            return@synchronized false
        }
        if (expectedVerificationEpoch >= 0L && snap.verificationEpoch != expectedVerificationEpoch) {
            return@synchronized false
        }
        discardConsentLocked(
            code = reasonCode.ifBlank { "OCR_CONSENT_CANCELLED" },
            eventKind = OcrConsentEventKind.CANCEL,
            triggerPath = OcrConsentTriggerPath.CANCEL,
        )
        true
    }

    private fun readableCheckBucketRelativeTo(
        transientStartMs: Long,
        nowMs: Long,
    ): OcrReadableCheckBucket {
        val delta = nowMs - transientStartMs
        return when {
            delta < 0L -> OcrReadableCheckBucket.BEFORE_START
            delta <= 500L -> OcrReadableCheckBucket.WITHIN_500MS
            delta <= OCR_CONSENT_TRANSIENT_UNREADABLE_GRACE_MS -> OcrReadableCheckBucket.WITHIN_1500MS
            else -> OcrReadableCheckBucket.AFTER_1500MS
        }
    }

    private fun withRecordedFirstReadableCheckLocked(
        snap: OcrConsentSnapshot,
        nowMs: Long,
        triggerPath: OcrConsentTriggerPath,
    ): OcrConsentSnapshot {
        val transientStart = snap.transientUnreadableStartedAtMs ?: return snap
        if (snap.firstReadableCheckBucket != OcrReadableCheckBucket.NONE) return snap
        return snap.copy(
            firstReadableCheckBucket = readableCheckBucketRelativeTo(transientStart, nowMs),
            firstReadableCheckTrigger = triggerPath,
        )
    }

    private fun clearTransientUnreadableWithPrimaryProofLocked(
        snap: OcrConsentSnapshot,
        nowMs: Long,
        triggerPath: OcrConsentTriggerPath,
    ): OcrConsentSnapshot {
        val recorded = withRecordedFirstReadableCheckLocked(snap, nowMs, triggerPath)
        val floor = recorded.transientMonotonicFloorMs?.let { maxOf(it, nowMs) } ?: nowMs
        return recorded.copy(
            transientUnreadableStartedAtMs = null,
            transientUnreadableWindowId = null,
            activeTransientOrigin = OcrTransientWindowOrigin.NONE,
            transientMonotonicFloorMs = floor,
            preResultSelectorDisappearedWait = false,
        )
    }

    private fun classifyTimingFailureLocked(
        snap: OcrConsentSnapshot,
        nowMs: Long,
        sampleStartedAtMs: Long? = null,
        floorAtSampleStartMs: Long? = snap.transientMonotonicFloorMs,
        transientStartAtSampleStartMs: Long? = snap.transientUnreadableStartedAtMs,
    ): OcrConsentTimingFailureKind {
        if (sampleStartedAtMs != null && (nowMs < sampleStartedAtMs || sampleStartedAtMs < snap.createdAtMs)) {
            return OcrConsentTimingFailureKind.CLOCK_ROLLBACK
        }
        if (nowMs < snap.createdAtMs) {
            return OcrConsentTimingFailureKind.CLOCK_ROLLBACK
        }
        if (floorAtSampleStartMs != null && sampleStartedAtMs != null && sampleStartedAtMs < floorAtSampleStartMs) {
            return OcrConsentTimingFailureKind.CLOCK_ROLLBACK
        }
        val currentFloor = snap.transientMonotonicFloorMs
        if (currentFloor != null && nowMs < currentFloor) {
            return OcrConsentTimingFailureKind.CLOCK_ROLLBACK
        }
        if (sampleStartedAtMs != null && transientStartAtSampleStartMs != null && sampleStartedAtMs < transientStartAtSampleStartMs) {
            return OcrConsentTimingFailureKind.CLOCK_ROLLBACK
        }
        val transientStart = snap.transientUnreadableStartedAtMs
        if (transientStart != null) {
            if (nowMs < transientStart) {
                return OcrConsentTimingFailureKind.CLOCK_ROLLBACK
            }
            if ((nowMs - transientStart) > transientGraceMsFor(snap)) {
                return OcrConsentTimingFailureKind.TIMEOUT
            }
        }
        if (nowMs > snap.expiresAtMs) {
            return OcrConsentTimingFailureKind.TIMEOUT
        }
        return OcrConsentTimingFailureKind.NONE
    }

    private fun isSoleReadableExpectedPrimaryWindowLocked(
        snap: OcrConsentSnapshot,
        pkg: String,
        windowTitle: String,
        windowId: Int,
        osWindowUserMatchPrimary: Boolean?,
        visibleWindows: List<VisibleWindowMeta>,
        requireFocused: Boolean = false,
        requireExactWeChatPkg: Boolean = false,
    ): Boolean {
        if (inAppAccountSwitched ||
            currentSource == WeChatWindowSource.CLONE_B ||
            currentSource == WeChatWindowSource.DUAL_APP_CHOOSER
        ) {
            return false
        }
        val pkgOk = if (requireExactWeChatPkg) pkg.trim() == WECHAT_PACKAGE else WeChatInAppAccountDetector.isWeChatPackage(pkg)
        if (!pkgOk ||
            osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(windowTitle)
        ) {
            return false
        }
        if (snap.expectedWindowId <= 0 || windowId != snap.expectedWindowId) {
            return false
        }
        if (visibleWindows.size != 1) return false
        if (visibleWindows.any { isWindowCloneSignal(it) }) return false
        val single = visibleWindows.single()
        val singlePkgOk = if (requireExactWeChatPkg) {
            single.pkg.trim() == WECHAT_PACKAGE
        } else {
            WeChatInAppAccountDetector.isWeChatPackage(single.pkg)
        }
        if (!single.rootReadable ||
            !singlePkgOk ||
            single.windowId <= 0 ||
            single.windowId != snap.expectedWindowId ||
            (requireFocused && !single.isFocused) ||
            single.osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(single.windowTitle) ||
            WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(windowTitle = single.windowTitle)
        ) {
            return false
        }
        if (snap.activeTransientOrigin == OcrTransientWindowOrigin.EXPECTED_PRIMARY &&
            snap.transientUnreadableWindowId != null &&
            snap.transientUnreadableWindowId != snap.expectedWindowId
        ) {
            return false
        }
        return true
    }

    private fun transientDeferralFailureReasonLocked(snap: OcrConsentSnapshot): String {
        val deferredId = snap.transientUnreadableWindowId
        return if (deferredId != null && deferredId > 0 && deferredId in snap.confirmedProjectionWindowIds) {
            "UNREADABLE_OVERLAY"
        } else {
            "UNREADABLE_WINDOW"
        }
    }

    private fun expireTransientDeferralIfNeededLocked(
        nowMs: Long,
        eventKind: OcrConsentEventKind,
        triggerPath: OcrConsentTriggerPath = OcrConsentTriggerPath.NONE,
        visible: List<VisibleWindowMeta> = emptyList(),
        eventWindowId: Int = -1,
    ): GuardDecision? {
        val snap = pendingOcrConsentSnapshot ?: return null
        val timingFailure = classifyTimingFailureLocked(snap, nowMs)
        val transientActive = snap.transientUnreadableStartedAtMs != null
        val transientExpired = transientActive &&
            (nowMs - snap.transientUnreadableStartedAtMs!!) > transientGraceMsFor(snap)
        if (timingFailure != OcrConsentTimingFailureKind.CLOCK_ROLLBACK && !transientExpired) {
            return null
        }
        val code = if (timingFailure == OcrConsentTimingFailureKind.CLOCK_ROLLBACK) {
            "CLOCK_ROLLBACK"
        } else {
            transientDeferralFailureReasonLocked(snap)
        }
        discardConsentLocked(
            code = code,
            ownership = if (timingFailure == OcrConsentTimingFailureKind.CLOCK_ROLLBACK && !transientActive) {
                consentWindowOwnership
            } else {
                OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE
            },
            eventKind = eventKind,
            triggerPath = triggerPath,
            visible = visible,
            eventWindowId = eventWindowId,
            timingFailureKind = timingFailure,
        )
        invalidateContinuityVerificationLocked(bumpEpoch = true)

        markIsolationBlockedLocked(nowMs)
        currentSource = WeChatWindowSource.UNKNOWN
        return GuardDecision(
            allowed = false,
            errorCode = "WECHAT_SOURCE_UNKNOWN",
            reasonZh = if (timingFailure == OcrConsentTimingFailureKind.CLOCK_ROLLBACK) {
                "系统时钟倒退，单次授权边界已重置，已在本地保守阻断"
            } else {
                "短暂不可读窗口过渡超时或时序异常，已在本地保守阻断"
            },
            source = WeChatWindowSource.UNKNOWN,
            activeCloneSlot = WeChatSlot.UNKNOWN.wire,
        )
    }

    internal fun captureOcrPreSampleContext(): OcrPreSampleContext = synchronized(lock) {
        val snap = pendingOcrConsentSnapshot ?: return@synchronized OcrPreSampleContext(hadActiveSnapshot = false)
        OcrPreSampleContext(
            hadActiveSnapshot = true,
            consentSessionId = snap.consentSessionId,
            transientDeferralSeq = snap.transientDeferralSeq,
            expectedWindowId = snap.expectedWindowId,
            flowId = snap.pendingVerificationFlow?.flowId.orEmpty(),
            verificationEpoch = snap.verificationEpoch,
            transientStartedAtMs = snap.transientUnreadableStartedAtMs,
            floorAtSampleStartMs = snap.transientMonotonicFloorMs,
            activeTransientOrigin = snap.activeTransientOrigin,
            observedPkgAtStart = currentPkg,
            observedWindowIdAtStart = currentWindowId,
            transientUnreadableWindowIdAtStart = snap.transientUnreadableWindowId,
            preResultSelectorDisappearedWait = snap.preResultSelectorDisappearedWait,
        )
    }

    internal fun confirmTransientPrimaryWechatReadableIfMatching(
        pkg: String,
        windowTitle: String,
        windowId: Int,
        osWindowUserMatchPrimary: Boolean? = null,
        visibleWindows: List<VisibleWindowMeta> = emptyList(),
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
        sampleStartedAtMs: Long,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
        triggerPath: OcrConsentTriggerPath,
        requireActiveConsent: Boolean = true,
        preSampleContext: OcrPreSampleContext? = null,
        timingSite: LiveTimingSite = LiveTimingSite.NONE,
        requireFocusedPrimaryForTransientClear: Boolean = false,
        requireConfirmedLiveConsent: Boolean = false,
        expectedOcrMode: String = "",
        expectedConsentSessionId: Long = -1L,
        deviceUnlocked: Boolean = true,
        requireActiveExpectedPrimaryOrigin: Boolean = false,
        expectedCaptureProbeToken: Long = -1L,
        nowMsProvider: (() -> Long)? = null,
    ): TransientReadableConfirmOutcome = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = nowMsProvider?.invoke() ?: resolveWallNow(nowMs)
        if (expectedCaptureProbeToken > 0L && expectedCaptureProbeToken !in activeLiveCaptureProbeTokens) {
            return@synchronized TransientReadableConfirmOutcome(
                ok = true,
                probeStopped = true,
            )
        }
        var snap = pendingOcrConsentSnapshot
        if (snap == null) {
            val alreadyFailed = firstConsentFailureAttribution != null ||
                consentRestoreState == LiveGuardRestoreState.FAILED
            if (!requireActiveConsent && !alreadyFailed) {
                return@synchronized TransientReadableConfirmOutcome(ok = true)
            }
            if (!alreadyFailed) {
                consentRestoreState = LiveGuardRestoreState.FAILED
                recordFirstFailureAttributionLocked(
                    snap = null,
                    stage = OcrConsentTransitionStage.FAILED,
                    ownership = consentWindowOwnership,
                    reason = consentFailureCode.ifBlank { "NO_SNAPSHOT" },
                    eventKind = OcrConsentEventKind.FOREGROUND_OR_WINDOW,
                    triggerPath = triggerPath,
                    visible = visibleWindows,
                    eventWindowId = windowId,
                )
            }
            val code = if (firstConsentFailureAttribution?.reason == "CLOCK_ROLLBACK") {
                "CLOCK_ROLLBACK"
            } else if (firstConsentFailureAttribution?.timingFailureKind == OcrConsentTimingFailureKind.TIMEOUT) {
                "OCR_CONSENT_TIMEOUT"
            } else {
                "WECHAT_SOURCE_UNKNOWN"
            }
            return@synchronized TransientReadableConfirmOutcome(
                ok = false,
                errorCode = code,
                reasonZh = "单次屏幕识字授权状态已失效，已中止本机识字",
            )
        }

        val effectiveSite = mapTriggerToTimingSite(triggerPath, timingSite)

        // Verify ownership BEFORE checking deviceUnlocked or mutating state so stale samples never touch newer sessions.
        if (expectedConsentSessionId > 0L && snap.consentSessionId != expectedConsentSessionId) {
            return@synchronized TransientReadableConfirmOutcome(
                ok = false,
                errorCode = "OCR_CONSENT_MISMATCH",
                reasonZh = "检测到新一轮单次授权会话，已忽略陈旧校验",
            )
        }

        if (preSampleContext != null) {
            if (!preSampleContext.hadActiveSnapshot || snap.consentSessionId != preSampleContext.consentSessionId) {
                // Stale sample from before a newer consent session must never clear, discard, or overwrite the newer session.
                return@synchronized TransientReadableConfirmOutcome(
                    ok = false,
                    errorCode = "OCR_CONSENT_MISMATCH",
                    reasonZh = "检测到新一轮单次授权会话，已忽略陈旧采样",
                )
            }
            if (snap.expectedWindowId != preSampleContext.expectedWindowId ||
                snap.pendingVerificationFlow?.flowId.orEmpty() != preSampleContext.flowId ||
                snap.verificationEpoch != preSampleContext.verificationEpoch
            ) {
                return@synchronized TransientReadableConfirmOutcome(
                    ok = false,
                    errorCode = "OCR_CONSENT_MISMATCH",
                    reasonZh = "核验会话标识在采样期间已变更，已忽略陈旧采样",
                )
            }
            val newUnreadableIntervalStarted = snap.transientUnreadableStartedAtMs != null &&
                snap.transientDeferralSeq != preSampleContext.transientDeferralSeq
            if (!requireActiveExpectedPrimaryOrigin && newUnreadableIntervalStarted) {
                // Never let a sample taken before a new unreadable interval began clear the new timer.
                return@synchronized TransientReadableConfirmOutcome(
                    ok = false,
                    errorCode = "WINDOW_CONTEXT_CHANGED",
                    reasonZh = "采样期间出现新的瞬时不可读过渡区间，已中止陈旧确认",
                )
            }
        }

        val cleanMode = expectedOcrMode.trim()
        if (requireConfirmedLiveConsent &&
            (!snap.systemConsentConfirmed ||
                (cleanMode.isNotEmpty() && snap.consentOcrMode.isNotBlank() && snap.consentOcrMode != cleanMode))
        ) {
            return@synchronized TransientReadableConfirmOutcome(
                ok = false,
                errorCode = "OCR_CONSENT_MISMATCH",
                reasonZh = "系统单次授权尚未确认或模式不匹配，保持原守卫逻辑",
            )
        }

        val cleanFlow = expectedFlowId.trim()
        val curFlow = pendingVerificationFlow
        val flowMismatch = (cleanFlow.isNotEmpty() && snap.pendingVerificationFlow?.flowId != cleanFlow) ||
            snap.pendingVerificationFlow?.flowId.orEmpty() != curFlow?.flowId.orEmpty()
        val epochMismatch = (expectedVerificationEpoch >= 0L &&
            (snap.verificationEpoch != expectedVerificationEpoch || contactVerificationEpoch != expectedVerificationEpoch)) ||
            snap.verificationEpoch != contactVerificationEpoch
        val expectedBoundId = config.boundWechatId.trim()
        val configMismatch = snap.boundWechatId != expectedBoundId ||
            snap.subscriptionId != config.subscriptionId.trim() ||
            snap.bindingVersion != config.bindingVersion ||
            snap.managedProfileActive != config.managedProfileActive ||
            (snap.verifiedPrimaryWechatId.isNotBlank() && snap.verifiedPrimaryWechatId != expectedBoundId)
        if (flowMismatch || epochMismatch || configMismatch) {
            val code = when {
                configMismatch -> "CONFIG_CHANGED"
                cleanFlow.isNotEmpty() && snap.pendingVerificationFlow?.flowId != cleanFlow -> "STALE_FLOW"
                else -> "STALE_SESSION"
            }
            recordLiveTimingCheckpointLocked(
                sessionId = snap.consentSessionId,
                site = effectiveSite,
                nowMs = nowMs,
                probeOutcome = if (effectiveSite == LiveTimingSite.LIVE_PROBE) LiveProbeOutcome.REJECTED else null,
            )
            discardConsentLocked(
                code = code,
                ownership = OcrConsentWindowOwnership.UNEXPECTED_APP,
                eventKind = OcrConsentEventKind.FOREGROUND_OR_WINDOW,
                triggerPath = triggerPath,
                visible = visibleWindows,
                eventWindowId = windowId,
                diagSnap = snap,
                timingSite = effectiveSite,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)

            markIsolationBlockedLocked(nowMs)
            currentSource = WeChatWindowSource.UNKNOWN
            return@synchronized TransientReadableConfirmOutcome(
                ok = false,
                errorCode = "OCR_CONSENT_MISMATCH",
                reasonZh = "核验会话或绑定配置已变更，已中止恢复",
            )
        }

        if (snap.activeTransientOrigin == OcrTransientWindowOrigin.BRIDGE_TO_SYSTEM_PENDING ||
            (snap.requiresConfirmedSystemProjectionOnRestore && snap.confirmedProjectionWindowIds.isEmpty())
        ) {
            if (requireActiveExpectedPrimaryOrigin) {
                return@synchronized TransientReadableConfirmOutcome(
                    ok = true,
                    staleExpectedPrimaryProbeIgnored = true,
                )
            }
            discardConsentLocked(
                code = "UNREADABLE_WINDOW",
                ownership = OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE,
                eventKind = OcrConsentEventKind.FOREGROUND_OR_WINDOW,
                triggerPath = triggerPath,
                visible = visibleWindows,
                eventWindowId = windowId,
                diagSnap = snap,
                timingSite = effectiveSite,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)

            markIsolationBlockedLocked(nowMs)
            currentSource = WeChatWindowSource.UNKNOWN
            return@synchronized TransientReadableConfirmOutcome(
                ok = false,
                errorCode = "WECHAT_SOURCE_UNKNOWN",
                reasonZh = "待证系统授权窗尚未完成强证据确认，已中止恢复",
            )
        }

        if (requireActiveExpectedPrimaryOrigin &&
            (snap.transientUnreadableStartedAtMs == null ||
                snap.activeTransientOrigin != OcrTransientWindowOrigin.EXPECTED_PRIMARY ||
                (preSampleContext != null &&
                    (preSampleContext.activeTransientOrigin != OcrTransientWindowOrigin.EXPECTED_PRIMARY ||
                        snap.transientDeferralSeq != preSampleContext.transientDeferralSeq)))
        ) {
            // Origin cleared or transitioned (e.g., to CONFIRMED_SYSTEM fade within 550ms); never treat as OTHER_APP or CLOCK_ROLLBACK.
            return@synchronized TransientReadableConfirmOutcome(
                ok = true,
                staleExpectedPrimaryProbeIgnored = true,
            )
        }

        if (!deviceUnlocked) {
            recordLiveTimingCheckpointLocked(
                sessionId = snap.consentSessionId,
                site = effectiveSite,
                nowMs = nowMs,
                probeOutcome = if (effectiveSite == LiveTimingSite.LIVE_PROBE) LiveProbeOutcome.REJECTED else null,
            )
            discardConsentLocked(
                code = "SCREEN_LOCKED",
                ownership = OcrConsentWindowOwnership.UNEXPECTED_APP,
                eventKind = OcrConsentEventKind.FOREGROUND_OR_WINDOW,
                triggerPath = triggerPath,
                visible = visibleWindows,
                eventWindowId = windowId,
                diagSnap = snap,
                timingSite = effectiveSite,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)

            markIsolationBlockedLocked(nowMs)
            currentSource = WeChatWindowSource.UNKNOWN
            return@synchronized TransientReadableConfirmOutcome(
                ok = false,
                errorCode = "SCREEN_LOCKED",
                reasonZh = "屏幕已锁定或熄屏，已中止本机识字",
            )
        }

        val hasSoleReadablePrimary = isSoleReadableExpectedPrimaryWindowLocked(
            snap = snap,
            pkg = pkg,
            windowTitle = windowTitle,
            windowId = windowId,
            osWindowUserMatchPrimary = osWindowUserMatchPrimary,
            visibleWindows = visibleWindows,
            requireFocused = requireFocusedPrimaryForTransientClear,
            requireExactWeChatPkg = requireFocusedPrimaryForTransientClear,
        )
        if (hasSoleReadablePrimary && snap.transientUnreadableStartedAtMs != null) {
            snap = withRecordedFirstReadableCheckLocked(snap, nowMs, triggerPath)
            pendingOcrConsentSnapshot = snap
        }
        recordLiveTimingCheckpointLocked(
            sessionId = snap.consentSessionId,
            site = effectiveSite,
            nowMs = nowMs,
            hasSoleReadablePrimary = hasSoleReadablePrimary,
        )

        val floorAtSampleStart = if (preSampleContext != null) {
            preSampleContext.floorAtSampleStartMs
        } else {
            snap.transientMonotonicFloorMs
        }
        val transientStartAtSampleStart = if (preSampleContext != null) {
            preSampleContext.transientStartedAtMs
        } else {
            snap.transientUnreadableStartedAtMs
        }
        val timingFailure = classifyTimingFailureLocked(
            snap = snap,
            nowMs = nowMs,
            sampleStartedAtMs = sampleStartedAtMs,
            floorAtSampleStartMs = floorAtSampleStart,
            transientStartAtSampleStartMs = transientStartAtSampleStart,
        )
        if (timingFailure == OcrConsentTimingFailureKind.CLOCK_ROLLBACK) {
            recordLiveTimingCheckpointLocked(
                sessionId = snap.consentSessionId,
                site = effectiveSite,
                nowMs = nowMs,
                probeOutcome = if (effectiveSite == LiveTimingSite.LIVE_PROBE) LiveProbeOutcome.REJECTED else null,
            )
            discardConsentLocked(
                code = "CLOCK_ROLLBACK",
                ownership = consentWindowOwnership,
                eventKind = OcrConsentEventKind.SUSPENSION_EXPIRY,
                triggerPath = triggerPath,
                visible = visibleWindows,
                eventWindowId = windowId,
                timingFailureKind = OcrConsentTimingFailureKind.CLOCK_ROLLBACK,
                diagSnap = snap,
                timingSite = effectiveSite,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)

            markIsolationBlockedLocked(nowMs)
            currentSource = WeChatWindowSource.UNKNOWN
            return@synchronized TransientReadableConfirmOutcome(
                ok = false,
                errorCode = "CLOCK_ROLLBACK",
                reasonZh = "检测到系统时钟倒退，已拒绝恢复单次识字授权",
            )
        }
        if (timingFailure == OcrConsentTimingFailureKind.TIMEOUT) {
            recordLiveTimingCheckpointLocked(
                sessionId = snap.consentSessionId,
                site = effectiveSite,
                nowMs = nowMs,
                probeOutcome = if (effectiveSite == LiveTimingSite.LIVE_PROBE) LiveProbeOutcome.REJECTED else null,
                timedOut = true,
            )
            val ttlExpiredWhileTransientOk = nowMs > snap.expiresAtMs &&
                (snap.transientUnreadableStartedAtMs == null ||
                    (nowMs - snap.transientUnreadableStartedAtMs) <= transientGraceMsFor(snap))
            val failCode = if (ttlExpiredWhileTransientOk) {
                "EXPIRED"
            } else {
                transientDeferralFailureReasonLocked(snap)
            }
            discardConsentLocked(
                code = failCode,
                ownership = if (failCode == "EXPIRED") consentWindowOwnership else OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE,
                eventKind = OcrConsentEventKind.SUSPENSION_EXPIRY,
                triggerPath = triggerPath,
                visible = visibleWindows,
                eventWindowId = windowId,
                timingFailureKind = OcrConsentTimingFailureKind.TIMEOUT,
                diagSnap = snap,
                timingSite = effectiveSite,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)

            markIsolationBlockedLocked(nowMs)
            currentSource = WeChatWindowSource.UNKNOWN
            return@synchronized TransientReadableConfirmOutcome(
                ok = false,
                errorCode = "OCR_CONSENT_TIMEOUT",
                reasonZh = "单次屏幕识字授权或短暂不可读过渡已超时，已中止本机识字",
            )
        }

        if (osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(windowTitle) ||
            inAppAccountSwitched ||
            currentSource == WeChatWindowSource.CLONE_B ||
            currentSource == WeChatWindowSource.DUAL_APP_CHOOSER ||
            visibleWindows.any { isWindowCloneSignal(it) }
        ) {
            recordLiveTimingCheckpointLocked(
                sessionId = snap.consentSessionId,
                site = effectiveSite,
                nowMs = nowMs,
                probeOutcome = if (effectiveSite == LiveTimingSite.LIVE_PROBE) LiveProbeOutcome.REJECTED else null,
            )
            discardConsentLocked(
                code = "CLONE",
                ownership = OcrConsentWindowOwnership.CLONE_OR_CHOOSER,
                eventKind = OcrConsentEventKind.FOREGROUND_OR_WINDOW,
                triggerPath = triggerPath,
                visible = visibleWindows,
                eventWindowId = windowId,
                diagSnap = snap,
                timingSite = effectiveSite,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)

            markIsolationBlockedLocked(nowMs)
            currentSource = WeChatWindowSource.CLONE_B
            return@synchronized TransientReadableConfirmOutcome(
                ok = false,
                errorCode = "CLONE_WINDOW_FORBIDDEN",
                reasonZh = "检测到分身微信窗口，已禁止本机识字读取",
            )
        }

        if (!WeChatInAppAccountDetector.isWeChatPackage(pkg) ||
            (snap.expectedWindowId > 0 && windowId > 0 && snap.expectedWindowId != windowId)
        ) {
            val mismatchCode = if (!WeChatInAppAccountDetector.isWeChatPackage(pkg)) {
                "OTHER_APP"
            } else {
                "RETURN_WINDOW_CHANGED"
            }
            val owner = if (mismatchCode == "RETURN_WINDOW_CHANGED") {
                OcrConsentWindowOwnership.CHANGED_PRIMARY_WINDOW
            } else {
                OcrConsentWindowOwnership.UNEXPECTED_APP
            }
            recordLiveTimingCheckpointLocked(
                sessionId = snap.consentSessionId,
                site = effectiveSite,
                nowMs = nowMs,
                probeOutcome = if (effectiveSite == LiveTimingSite.LIVE_PROBE) LiveProbeOutcome.REJECTED else null,
            )
            discardConsentLocked(
                code = mismatchCode,
                ownership = owner,
                eventKind = OcrConsentEventKind.FOREGROUND_OR_WINDOW,
                triggerPath = triggerPath,
                visible = visibleWindows,
                eventWindowId = windowId,
                diagSnap = snap,
                timingSite = effectiveSite,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)

            markIsolationBlockedLocked(nowMs)
            currentSource = WeChatWindowSource.UNKNOWN
            return@synchronized TransientReadableConfirmOutcome(
                ok = false,
                errorCode = "WECHAT_SOURCE_UNKNOWN",
                reasonZh = "主微信窗口身份未一致命中，已拒绝恢复",
            )
        }

        if (visibleWindows.isNotEmpty()) {
            val wechatWins = visibleWindows.filter { isWindowWeChatSignal(it) }
            val unknownWins = visibleWindows.filter { !it.rootReadable || it.pkg.isBlank() }
            if (visibleWindows.size > 1) {
                val multiCode = if (unknownWins.isNotEmpty()) "UNREADABLE_WINDOW" else "MULTIPLE_WINDOWS"
                val multiOwner = when {
                    unknownWins.isNotEmpty() -> OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE
                    wechatWins.size > 1 -> OcrConsentWindowOwnership.MULTIPLE_WECHAT
                    else -> OcrConsentWindowOwnership.UNEXPECTED_APP
                }
                recordLiveTimingCheckpointLocked(
                    sessionId = snap.consentSessionId,
                    site = effectiveSite,
                    nowMs = nowMs,
                    probeOutcome = if (effectiveSite == LiveTimingSite.LIVE_PROBE) LiveProbeOutcome.REJECTED else null,
                )
                discardConsentLocked(
                    code = multiCode,
                    ownership = multiOwner,
                    eventKind = OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT,
                    triggerPath = triggerPath,
                    visible = visibleWindows,
                    eventWindowId = windowId,
                    diagSnap = snap,
                    timingSite = effectiveSite,
                )
                invalidateContinuityVerificationLocked(bumpEpoch = true)

                markIsolationBlockedLocked(nowMs)
                currentSource = WeChatWindowSource.UNKNOWN
                return@synchronized TransientReadableConfirmOutcome(
                    ok = false,
                    errorCode = "WECHAT_SOURCE_UNKNOWN",
                    reasonZh = "检测到多窗口或悬浮遮挡，已禁止本机识字读取",
                )
            }
            val single = visibleWindows.single()
            if (single.rootReadable && !WeChatInAppAccountDetector.isWeChatPackage(single.pkg)) {
                recordLiveTimingCheckpointLocked(
                    sessionId = snap.consentSessionId,
                    site = effectiveSite,
                    nowMs = nowMs,
                    probeOutcome = if (effectiveSite == LiveTimingSite.LIVE_PROBE) LiveProbeOutcome.REJECTED else null,
                )
                discardConsentLocked(
                    code = "UNEXPECTED_APP",
                    ownership = OcrConsentWindowOwnership.UNEXPECTED_APP,
                    eventKind = OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT,
                    triggerPath = triggerPath,
                    visible = visibleWindows,
                    eventWindowId = windowId,
                    diagSnap = snap,
                    timingSite = effectiveSite,
                )
                invalidateContinuityVerificationLocked(bumpEpoch = true)

                markIsolationBlockedLocked(nowMs)
                currentSource = WeChatWindowSource.UNKNOWN
                return@synchronized TransientReadableConfirmOutcome(
                    ok = false,
                    errorCode = "NOT_IN_WECHAT",
                    reasonZh = "当前可见窗口不是主微信，已中止本机识字",
                )
            }
            if (single.windowId != snap.expectedWindowId && snap.expectedWindowId > 0) {
                recordLiveTimingCheckpointLocked(
                    sessionId = snap.consentSessionId,
                    site = effectiveSite,
                    nowMs = nowMs,
                    probeOutcome = if (effectiveSite == LiveTimingSite.LIVE_PROBE) LiveProbeOutcome.REJECTED else null,
                )
                discardConsentLocked(
                    code = "RETURN_WINDOW_CHANGED",
                    ownership = OcrConsentWindowOwnership.CHANGED_PRIMARY_WINDOW,
                    eventKind = OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT,
                    triggerPath = triggerPath,
                    visible = visibleWindows,
                    eventWindowId = windowId,
                    diagSnap = snap,
                    timingSite = effectiveSite,
                )
                invalidateContinuityVerificationLocked(bumpEpoch = true)

                markIsolationBlockedLocked(nowMs)
                currentSource = WeChatWindowSource.UNKNOWN
                return@synchronized TransientReadableConfirmOutcome(
                    ok = false,
                    errorCode = "WECHAT_SOURCE_UNKNOWN",
                    reasonZh = "可见微信窗口标识与授权起点不一致，已中止恢复",
                )
            }
        }

        // Only a real non-empty unique readable same Primary WeChat window ends transient deferral;
        // empty fallback or still-unreadable state keeps the existing transient timer untouched.
        if (snap.transientUnreadableStartedAtMs != null) {
            if (!hasSoleReadablePrimary) {
                val nonClearOutcome = when {
                    effectiveSite != LiveTimingSite.LIVE_PROBE -> null
                    visibleWindows.singleOrNull()?.let { it.rootReadable && !it.isFocused } == true ->
                        LiveProbeOutcome.UNFOCUSED
                    else -> LiveProbeOutcome.STILL_UNREADABLE
                }
                recordLiveTimingCheckpointLocked(
                    sessionId = snap.consentSessionId,
                    site = effectiveSite,
                    nowMs = nowMs,
                    probeOutcome = nonClearOutcome,
                )
                pendingOcrConsentSnapshot = snap.copy(
                    transientMonotonicFloorMs = snap.transientMonotonicFloorMs?.let { maxOf(it, nowMs) } ?: nowMs,
                )
                return@synchronized TransientReadableConfirmOutcome(ok = true, clearedTransientTimer = false)
            }
            recordLiveTimingCheckpointLocked(
                sessionId = snap.consentSessionId,
                site = effectiveSite,
                nowMs = nowMs,
                hasSoleReadablePrimary = true,
                probeOutcome = if (effectiveSite == LiveTimingSite.LIVE_PROBE) LiveProbeOutcome.CLEARED_READABLE else null,
            )
            pendingOcrConsentSnapshot = clearTransientUnreadableWithPrimaryProofLocked(snap, nowMs, triggerPath)
            consentTransitionStage = OcrConsentTransitionStage.SUSPENDED_RETURNING
            consentWindowOwnership = OcrConsentWindowOwnership.PRIMARY_SOLE_READABLE
            clearPrimaryForTransientTransitionLocked()
            currentPkg = WECHAT_PACKAGE
            currentWindowId = snap.expectedWindowId
            currentSource = WeChatWindowSource.UNKNOWN
            return@synchronized TransientReadableConfirmOutcome(ok = true, clearedTransientTimer = true)
        }

        if (hasSoleReadablePrimary) {
            pendingOcrConsentSnapshot = snap.copy(
                transientMonotonicFloorMs = snap.transientMonotonicFloorMs?.let { maxOf(it, nowMs) } ?: nowMs,
            )
        }
        TransientReadableConfirmOutcome(ok = true, clearedTransientTimer = false)
    }

    private fun hasConfirmedSingleAppSelectorLocked(snap: OcrConsentSnapshot): Boolean {
        val hasBridge = snap.consentActivityWindowId != null || snap.confirmedBridgeWindowIds.isNotEmpty()
        return hasBridge &&
            snap.confirmedAppSelectorWindowIds.isNotEmpty() &&
            ScopedMediaProjectionConsentHelper.isSystemAppSelectorComponent(
                "com.android.systemui",
                snap.confirmedAppSelectorActivity,
            )
    }

    internal fun hasPendingOcrConsentSnapshotReadOnly(nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS): Boolean = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        val snap = pendingOcrConsentSnapshot ?: return@synchronized false
        nowMs in snap.createdAtMs..snap.expiresAtMs
    }

    internal fun currentPendingConsentExpectedWindowIdReadOnly(
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): Int = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        val snap = pendingOcrConsentSnapshot ?: return@synchronized -1
        if (nowMs !in snap.createdAtMs..snap.expiresAtMs) return@synchronized -1
        snap.expectedWindowId
    }

    internal fun isConfirmedOwnBridgeAwaitingSystemDialogReadOnly(
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): Boolean = confirmOwnBridgeAwaitingSystemDialogExpectedWindowIdReadOnly(nowMs) > 0

    internal fun confirmOwnBridgeAwaitingSystemDialogExpectedWindowIdReadOnly(
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): Int = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        val snap = pendingOcrConsentSnapshot ?: return@synchronized -1
        val cleanMode = snap.consentOcrMode.trim()
        if (!isLiveOcrConsentMode(cleanMode)) return@synchronized -1
        if (nowMs !in snap.createdAtMs..snap.expiresAtMs) return@synchronized -1
        val floor = snap.transientMonotonicFloorMs
        if (floor != null && nowMs < floor) return@synchronized -1
        val confirmedAt = snap.bridgeConfirmedAtMs ?: return@synchronized -1
        if (nowMs < confirmedAt || (nowMs - confirmedAt) > OCR_CONSENT_TRANSIENT_UNREADABLE_GRACE_MS) {
            return@synchronized -1
        }
        if (consentTransitionStage != OcrConsentTransitionStage.SUSPENDED_BRIDGE) return@synchronized -1
        if (snap.systemConsentConfirmed || snap.consentResultAtMs != null || snap.preResultSelectorDisappearedWait) {
            return@synchronized -1
        }
        val bridgeId = snap.consentActivityWindowId ?: return@synchronized -1
        if (bridgeId <= 0 || bridgeId !in snap.confirmedBridgeWindowIds) return@synchronized -1
        if (snap.projectionDialogId != null ||
            snap.confirmedProjectionWindowIds.isNotEmpty() ||
            snap.confirmedAppSelectorWindowIds.isNotEmpty()
        ) {
            return@synchronized -1
        }
        if (snap.expectedWindowId <= 0) return@synchronized -1
        when (snap.activeTransientOrigin) {
            OcrTransientWindowOrigin.NONE -> {
                if (snap.transientUnreadableStartedAtMs != null || snap.transientUnreadableWindowId != null) {
                    return@synchronized -1
                }
            }
            OcrTransientWindowOrigin.EXPECTED_PRIMARY -> {
                val tStart = snap.transientUnreadableStartedAtMs ?: return@synchronized -1
                if (snap.transientUnreadableWindowId != snap.expectedWindowId ||
                    nowMs < tStart ||
                    (nowMs - tStart) > OCR_CONSENT_TRANSIENT_UNREADABLE_GRACE_MS
                ) {
                    return@synchronized -1
                }
            }
            OcrTransientWindowOrigin.BRIDGE_TO_SYSTEM_PENDING,
            OcrTransientWindowOrigin.CONFIRMED_SYSTEM -> return@synchronized -1
        }
        if (snap.currentSource != WeChatWindowSource.PRIMARY_VERIFIED || !snap.verifiedPrimaryByOcr) {
            return@synchronized -1
        }
        if (snap.verifiedPrimaryWindowId == null || snap.verifiedPrimaryWindowId != snap.expectedWindowId) {
            return@synchronized -1
        }
        val expectedBoundId = config.boundWechatId.trim()
        if (expectedBoundId.isBlank() ||
            snap.boundWechatId != expectedBoundId ||
            snap.verifiedPrimaryWechatId != expectedBoundId
        ) {
            return@synchronized -1
        }
        if (snap.subscriptionId != config.subscriptionId.trim() ||
            snap.bindingVersion != config.bindingVersion ||
            snap.managedProfileActive != config.managedProfileActive
        ) {
            return@synchronized -1
        }
        if (snap.pendingVerificationFlow?.flowId.orEmpty() != pendingVerificationFlow?.flowId.orEmpty()) {
            return@synchronized -1
        }
        if (snap.verificationEpoch != contactVerificationEpoch) return@synchronized -1
        val contact = snap.verifiedContactSession ?: return@synchronized -1
        if (contact.primaryWechatId != expectedBoundId) return@synchronized -1
        if (contact.windowId > 0 && contact.windowId != snap.expectedWindowId) return@synchronized -1
        if (contact.isLocalExpired(nowMs) || contact.isServerReceiptExpired(nowMs)) {
            return@synchronized -1
        }
        if (inAppAccountSwitched ||
            currentSource == WeChatWindowSource.CLONE_B ||
            currentSource == WeChatWindowSource.DUAL_APP_CHOOSER
        ) {
            return@synchronized -1
        }
        snap.expectedWindowId
    }

    internal fun isConfirmedOcrProjectionWindowId(windowId: Int): Boolean = synchronized(lock) {
        if (windowId <= 0) return@synchronized false
        val snap = pendingOcrConsentSnapshot ?: return@synchronized false
        windowId == snap.projectionDialogId || windowId in snap.confirmedProjectionWindowIds
    }

    fun hasActiveOcrConsentSuspension(nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS): Boolean = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        if (expireTransientDeferralIfNeededLocked(nowMs, OcrConsentEventKind.SUSPENSION_EXPIRY, OcrConsentTriggerPath.SUSPENSION_CHECK) != null) {
            return@synchronized false
        }
        val snap = pendingOcrConsentSnapshot ?: return@synchronized false
        if (nowMs > snap.expiresAtMs || nowMs < snap.createdAtMs) {
            val timing = if (nowMs < snap.createdAtMs) OcrConsentTimingFailureKind.CLOCK_ROLLBACK else OcrConsentTimingFailureKind.TIMEOUT
            discardConsentLocked(
                code = if (timing == OcrConsentTimingFailureKind.CLOCK_ROLLBACK) "CLOCK_ROLLBACK" else "EXPIRED",
                eventKind = OcrConsentEventKind.SUSPENSION_EXPIRY,
                triggerPath = OcrConsentTriggerPath.SUSPENSION_CHECK,
                timingFailureKind = timing,
            )
            return@synchronized false
        }
        true
    }

    internal fun isOcrConsentSupersededBySessionId(
        expectedConsentSessionId: Long,
    ): Boolean = synchronized(lock) {
        if (expectedConsentSessionId <= 0L) return@synchronized false
        val snap = pendingOcrConsentSnapshot ?: return@synchronized false
        snap.consentSessionId != expectedConsentSessionId
    }

    internal fun isOcrConsentSupersededByNewerSession(
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
        expectedConsentSessionId: Long = -1L,
    ): Boolean = synchronized(lock) {
        val snap = pendingOcrConsentSnapshot
        if (expectedConsentSessionId > 0L) {
            if (snap != null) {
                return@synchronized snap.consentSessionId != expectedConsentSessionId
            }
            if (liveTimingState.consentSessionId > 0L && liveTimingState.consentSessionId != expectedConsentSessionId) {
                return@synchronized true
            }
            return@synchronized false
        }
        if (snap == null) return@synchronized false
        val cleanFlow = expectedFlowId.trim()
        if (cleanFlow.isNotEmpty() && snap.pendingVerificationFlow?.flowId != cleanFlow) {
            return@synchronized true
        }
        if (expectedVerificationEpoch >= 0L && snap.verificationEpoch != expectedVerificationEpoch) {
            return@synchronized true
        }
        false
    }

    internal fun canLaunchStandaloneMeTabConsent(): Boolean = synchronized(lock) {
        currentSource != WeChatWindowSource.CLONE_B &&
            currentSource != WeChatWindowSource.DUAL_APP_CHOOSER &&
            !inAppAccountSwitched
    }

    internal fun hasActiveOcrConsentSuspensionFor(
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
        expectedConsentSessionId: Long = -1L,
    ): Boolean = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        if (expectedConsentSessionId > 0L) {
            val activeSnap = pendingOcrConsentSnapshot ?: return@synchronized false
            if (activeSnap.consentSessionId != expectedConsentSessionId) {
                return@synchronized false
            }
        }
        if (expireTransientDeferralIfNeededLocked(nowMs, OcrConsentEventKind.SUSPENSION_EXPIRY, OcrConsentTriggerPath.SUSPENSION_CHECK) != null) {
            return@synchronized false
        }
        val snap = pendingOcrConsentSnapshot ?: return@synchronized false
        if (nowMs > snap.expiresAtMs || nowMs < snap.createdAtMs) {
            val timing = if (nowMs < snap.createdAtMs) OcrConsentTimingFailureKind.CLOCK_ROLLBACK else OcrConsentTimingFailureKind.TIMEOUT
            discardConsentLocked(
                code = if (timing == OcrConsentTimingFailureKind.CLOCK_ROLLBACK) "CLOCK_ROLLBACK" else "EXPIRED",
                eventKind = OcrConsentEventKind.SUSPENSION_EXPIRY,
                triggerPath = OcrConsentTriggerPath.SUSPENSION_CHECK,
                timingFailureKind = timing,
            )
            return@synchronized false
        }
        val cleanFlow = expectedFlowId.trim()
        if (cleanFlow.isNotEmpty() &&
            (snap.pendingVerificationFlow?.flowId != cleanFlow || pendingVerificationFlow?.flowId != cleanFlow)
        ) {
            return@synchronized false
        }
        if (expectedVerificationEpoch >= 0L &&
            (snap.verificationEpoch != expectedVerificationEpoch || contactVerificationEpoch != expectedVerificationEpoch)
        ) {
            return@synchronized false
        }
        true
    }

    fun restoreOcrConsentIfMatching(
        pkg: String,
        windowTitle: String,
        windowId: Int,
        osWindowUserMatchPrimary: Boolean? = null,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
        visibleWindows: List<VisibleWindowMeta> = emptyList(),
    ): Boolean = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        var snap = pendingOcrConsentSnapshot
        pendingOcrConsentSnapshot = null
        fun failRestore(
            reason: String,
            ownership: OcrConsentWindowOwnership = consentWindowOwnership,
            timingFailureKind: OcrConsentTimingFailureKind = OcrConsentTimingFailureKind.NONE,
        ): Boolean {
            consentRestoreState = LiveGuardRestoreState.FAILED
            recordFirstFailureAttributionLocked(
                snap = snap,
                stage = OcrConsentTransitionStage.FAILED,
                ownership = ownership,
                reason = reason,
                eventKind = OcrConsentEventKind.RESTORE,
                triggerPath = OcrConsentTriggerPath.RESTORE,
                visible = visibleWindows,
                eventWindowId = windowId,
                timingFailureKind = timingFailureKind,
            )
            return false
        }
        if (snap == null) {
            return@synchronized failRestore(consentFailureCode.ifBlank { "NO_SNAPSHOT" })
        }
        val soleReadableAtRestore = isSoleReadableExpectedPrimaryWindowLocked(
            snap = snap,
            pkg = pkg,
            windowTitle = windowTitle,
            windowId = windowId,
            osWindowUserMatchPrimary = osWindowUserMatchPrimary,
            visibleWindows = visibleWindows,
        )
        if (snap.transientUnreadableStartedAtMs != null && soleReadableAtRestore) {
            snap = withRecordedFirstReadableCheckLocked(snap, nowMs, OcrConsentTriggerPath.RESTORE)
        }
        recordLiveTimingCheckpointLocked(
            sessionId = snap.consentSessionId,
            site = LiveTimingSite.RESTORE,
            nowMs = nowMs,
            hasSoleReadablePrimary = soleReadableAtRestore,
        )
        val timingFailure = classifyTimingFailureLocked(snap, nowMs)
        if (timingFailure == OcrConsentTimingFailureKind.CLOCK_ROLLBACK) {
            markIsolationBlockedLocked(nowMs)
            return@synchronized failRestore(
                reason = "CLOCK_ROLLBACK",
                ownership = if (snap.transientUnreadableStartedAtMs != null) {
                    OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE
                } else {
                    consentWindowOwnership
                },
                timingFailureKind = OcrConsentTimingFailureKind.CLOCK_ROLLBACK,
            )
        }
        val transientStart = snap.transientUnreadableStartedAtMs
        if (transientStart != null && (nowMs - transientStart) > transientGraceMsFor(snap)) {
            recordLiveTimingCheckpointLocked(
                sessionId = snap.consentSessionId,
                site = LiveTimingSite.RESTORE,
                nowMs = nowMs,
                timedOut = true,
            )
            markIsolationBlockedLocked(nowMs)
            return@synchronized failRestore(
                reason = transientDeferralFailureReasonLocked(snap),
                ownership = OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE,
                timingFailureKind = OcrConsentTimingFailureKind.TIMEOUT,
            )
        }
        if (nowMs > snap.expiresAtMs) {
            recordLiveTimingCheckpointLocked(
                sessionId = snap.consentSessionId,
                site = LiveTimingSite.RESTORE,
                nowMs = nowMs,
                timedOut = true,
            )
            return@synchronized failRestore("EXPIRED", timingFailureKind = OcrConsentTimingFailureKind.TIMEOUT)
        }
        if (snap.activeTransientOrigin == OcrTransientWindowOrigin.BRIDGE_TO_SYSTEM_PENDING &&
            !snap.systemConsentConfirmed
        ) {
            markIsolationBlockedLocked(nowMs)
            return@synchronized failRestore("UNREADABLE_WINDOW", OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE)
        }
        if (snap.requiresConfirmedSystemProjectionOnRestore) {
            val contact = snap.verifiedContactSession
            if (snap.confirmedProjectionWindowIds.isEmpty() ||
                contact == null ||
                contact.isLocalExpired(nowMs) ||
                contact.isServerReceiptExpired(nowMs)
            ) {
                markIsolationBlockedLocked(nowMs)
                return@synchronized failRestore("CONSENT_NOT_CONFIRMED", consentWindowOwnership)
            }
        }
        if ((transientStart != null || snap.requiresSoleReadablePrimaryOnRestore) && visibleWindows.isEmpty()) {
            markIsolationBlockedLocked(nowMs)
            return@synchronized failRestore(
                if (transientStart != null) transientDeferralFailureReasonLocked(snap) else "UNREADABLE_WINDOW",
                OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE,
            )
        }
        if (snap.requiresSoleReadablePrimaryOnRestore) {
            val cleanMode = snap.consentOcrMode.trim()
            val hasConfirmedLiveResult = snap.systemConsentConfirmed &&
                (isLiveOcrConsentMode(cleanMode)) &&
                snap.consentResultAtMs != null &&
                nowMs >= snap.consentResultAtMs &&
                snap.consentSessionId > 0L &&
                liveTimingState.consentSessionId == snap.consentSessionId &&
                liveTimingState.consentResultCallback == LiveConsentResultCallback.RESULT_OK &&
                liveTimingState.resultRegisterFailure == LiveResultRegisterFailure.NONE &&
                hasConfirmedSingleAppSelectorLocked(snap)
            if (!hasConfirmedLiveResult) {
                markIsolationBlockedLocked(nowMs)
                return@synchronized failRestore("CONSENT_NOT_CONFIRMED", consentWindowOwnership)
            }
            val single = visibleWindows.singleOrNull()
            val hasUserProof = osWindowUserMatchPrimary != false &&
                single?.osWindowUserMatchPrimary != false &&
                (osWindowUserMatchPrimary == null ||
                    single?.osWindowUserMatchPrimary == null ||
                    osWindowUserMatchPrimary == single.osWindowUserMatchPrimary) &&
                snap.currentSource == WeChatWindowSource.PRIMARY_VERIFIED &&
                snap.verifiedPrimaryByOcr &&
                snap.verifiedPrimaryWechatId.isNotBlank() &&
                snap.verifiedPrimaryWindowId != null &&
                snap.verifiedPrimaryWindowId == windowId
            val soleFocusedPrimary = single != null &&
                !single.isDialog &&
                hasUserProof &&
                isSoleReadableExpectedPrimaryWindowLocked(
                    snap = snap,
                    pkg = pkg,
                    windowTitle = windowTitle,
                    windowId = windowId,
                    osWindowUserMatchPrimary = osWindowUserMatchPrimary,
                    visibleWindows = visibleWindows,
                    requireFocused = true,
                    requireExactWeChatPkg = true,
                )
            if (!soleFocusedPrimary) {
                markIsolationBlockedLocked(nowMs)
                val own = when {
                    visibleWindows.any { isWindowCloneSignal(it) } ||
                        osWindowUserMatchPrimary == false ||
                        single?.osWindowUserMatchPrimary == false -> OcrConsentWindowOwnership.CLONE_OR_CHOOSER
                    visibleWindows.count { isWindowWeChatSignal(it) } > 1 -> OcrConsentWindowOwnership.MULTIPLE_WECHAT
                    visibleWindows.any { isWindowWeChatSignal(it) && it.windowId != snap.expectedWindowId } ->
                        OcrConsentWindowOwnership.CHANGED_PRIMARY_WINDOW
                    else -> OcrConsentWindowOwnership.UNEXPECTED_APP
                }
                val failReason = when {
                    visibleWindows.any { !it.rootReadable || it.pkg.isBlank() } -> "UNREADABLE_WINDOW"
                    visibleWindows.any { isWindowCloneSignal(it) } ||
                        osWindowUserMatchPrimary == false ||
                        single?.osWindowUserMatchPrimary == false -> "CLONE"
                    visibleWindows.size > 1 -> "MULTIPLE_WINDOWS"
                    single?.isDialog == true -> "UNEXPECTED_DIALOG"
                    single?.isFocused == false -> "UNFOCUSED_PRIMARY"
                    !hasUserProof -> "USER_PROOF_MISSING"
                    else -> "RETURN_WINDOW_CHANGED"
                }
                return@synchronized failRestore(failReason, own)
            }
        }
        if (visibleWindows.isNotEmpty()) {
            if (visibleWindows.any { isWindowCloneSignal(it) }) {
                markIsolationBlockedLocked(nowMs)
                return@synchronized failRestore("CLONE", OcrConsentWindowOwnership.CLONE_OR_CHOOSER)
            }
            val wechatWins = visibleWindows.filter { isWindowWeChatSignal(it) }
            val unknownWins = visibleWindows.filter { !it.rootReadable || it.pkg.isBlank() }
            if (unknownWins.isNotEmpty()) {
                markIsolationBlockedLocked(nowMs)
                return@synchronized failRestore("UNREADABLE_WINDOW", OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE)
            }
            if (wechatWins.size > 1) {
                markIsolationBlockedLocked(nowMs)
                return@synchronized failRestore("MULTIPLE_WINDOWS", OcrConsentWindowOwnership.MULTIPLE_WECHAT)
            }
            if (wechatWins.size != 1 || visibleWindows.size != 1) {
                markIsolationBlockedLocked(nowMs)
                return@synchronized failRestore("UNEXPECTED_APP", OcrConsentWindowOwnership.UNEXPECTED_APP)
            }
        }
        if (!WeChatInAppAccountDetector.isWeChatPackage(pkg) ||
            osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(windowTitle) ||
            inAppAccountSwitched
        ) {
            val own = if (osWindowUserMatchPrimary == false || WeChatInAppAccountDetector.hasCloneTitleMarker(windowTitle)) {
                OcrConsentWindowOwnership.CLONE_OR_CHOOSER
            } else {
                OcrConsentWindowOwnership.UNEXPECTED_APP
            }
            return@synchronized failRestore("RESTORE_REJECTED", own)
        }
        val crossWindowVerifyStepAllowed = run {
            val flow = pendingVerificationFlow ?: return@run false
            if (snap.consentOcrMode.trim() != "verify_step" || !snap.systemConsentConfirmed) return@run false
            if (isPendingVerificationFlowExpiredLocked(flow, nowMs)) return@run false
            val flowHasPrimary = flow.primaryWechatId == config.boundWechatId.trim() && flow.primaryWechatId.isNotBlank()
            val snapHasPrimary = snap.verifiedPrimaryByOcr && snap.verifiedPrimaryWechatId == config.boundWechatId.trim()
            if (!flowHasPrimary && !snapHasPrimary) return@run false
            if (windowId <= 0) return@run false
            if (visibleWindows.isEmpty()) return@run false
            // Exclude clone / second WeChat windows and unknown-root windows. Allow benign non-WeChat
            // transient companions (own TouchLink bridge/consent overlay or fading systemui selector
            // window) as long as the current target window is the sole primary WeChat window.
            if (visibleWindows.any { isWindowCloneSignal(it) }) return@run false
            if (visibleWindows.any { !it.rootReadable || it.pkg.isBlank() }) return@run false
            val wxWins = visibleWindows.filter { isWindowWeChatSignal(it) }
            if (wxWins.size != 1 || wxWins.single().windowId != windowId) return@run false
            val single = wxWins.single()
            if (!single.rootReadable || single.isDialog) return@run false
            if (single.osWindowUserMatchPrimary == false || osWindowUserMatchPrimary == false) return@run false
            if (WeChatInAppAccountDetector.hasCloneTitleMarker(windowTitle)) return@run false
            WeChatInAppAccountDetector.isWeChatPackage(pkg) && WeChatInAppAccountDetector.isWeChatPackage(single.pkg)
        }
        val visibleId = visibleWindows.singleOrNull()?.windowId
        val proofId = snap.verifiedPrimaryWindowId
        if (!crossWindowVerifyStepAllowed) {
            if ((snap.expectedWindowId > 0 && snap.expectedWindowId != windowId) ||
                (visibleId != null && visibleId != windowId) ||
                (proofId != null && (proofId <= 0 || proofId != windowId || snap.expectedWindowId != windowId))
            ) {
                return@synchronized failRestore("RETURN_WINDOW_CHANGED", OcrConsentWindowOwnership.CHANGED_PRIMARY_WINDOW)
            }
        }
        val expectedBoundId = config.boundWechatId.trim()
        if (snap.boundWechatId != expectedBoundId ||
            snap.subscriptionId != config.subscriptionId.trim() ||
            snap.bindingVersion != config.bindingVersion ||
            snap.managedProfileActive != config.managedProfileActive ||
            (snap.verifiedPrimaryWechatId.isNotBlank() && snap.verifiedPrimaryWechatId != expectedBoundId)
        ) {
            return@synchronized failRestore("CONFIG_CHANGED", OcrConsentWindowOwnership.UNEXPECTED_APP)
        }
        val curFlow = pendingVerificationFlow
        if (snap.verificationEpoch != contactVerificationEpoch ||
            snap.pendingVerificationFlow?.flowId.orEmpty() != curFlow?.flowId.orEmpty()
        ) {
            return@synchronized failRestore("STALE_SESSION", OcrConsentWindowOwnership.UNEXPECTED_APP)
        }
        currentPkg = pkg.trim()
        if (windowId > 0) currentWindowId = windowId
        consentFailureCode = ""
        firstConsentFailureAttribution = null
        consentTransitionStage = OcrConsentTransitionStage.RESTORED
        consentWindowOwnership = OcrConsentWindowOwnership.PRIMARY_SOLE_READABLE
        consentRestoreState = LiveGuardRestoreState.OK
        currentSource = if (crossWindowVerifyStepAllowed) WeChatWindowSource.PRIMARY_VERIFIED else snap.currentSource
        verifiedPrimaryWindowId = if (crossWindowVerifyStepAllowed && windowId > 0) windowId else snap.verifiedPrimaryWindowId
        verifiedPrimaryWechatId = if (crossWindowVerifyStepAllowed) {
            if (snap.verifiedPrimaryWechatId.isNotBlank()) snap.verifiedPrimaryWechatId else config.boundWechatId.trim()
        } else snap.verifiedPrimaryWechatId
        verifiedPrimaryWechatName = snap.verifiedPrimaryWechatName
        verifiedPrimaryAtMs = if (crossWindowVerifyStepAllowed && snap.verifiedPrimaryAtMs <= 0L) {
            snap.pendingVerificationFlow?.let { f -> nowMs - (nowMs - f.startedAtMs).coerceIn(0L, 300_000L) } ?: nowMs
        } else snap.verifiedPrimaryAtMs
        verifiedPrimaryByOcr = snap.verifiedPrimaryByOcr || crossWindowVerifyStepAllowed
        val restoredFlow = snap.pendingVerificationFlow
        if (restoredFlow != null) {
            if (isPendingVerificationFlowExpiredLocked(restoredFlow, nowMs)) {
                pendingVerificationFlow = null
                verifiedContactSession = null
                verifiedContactsByStableId.clear()
                verifiedStableContactIdAvailable = false
                liveReceptionContinuityActive = false
                pendingVerificationFlowExpired = true
                return@synchronized true
            }
            pendingVerificationFlow = if (crossWindowVerifyStepAllowed && windowId > 0) {
                restoredFlow.copy(
                    windowId = windowId,
                    primaryWechatId = if (restoredFlow.primaryWechatId.isBlank()) config.boundWechatId.trim() else restoredFlow.primaryWechatId,
                    primaryProofLost = false,
                )
            } else {
                restoredFlow
            }
            pendingVerificationFlowExpired = false
        }
        verifiedContactSession = snap.verifiedContactSession
        snap.verifiedContactSession?.let { verifiedContactsByStableId[it.stableContactId] = it }
        verifiedStableContactIdAvailable = snap.verifiedStableContactIdAvailable
        liveReceptionContinuityActive = snap.liveReceptionContinuityActive
        true
    }

    fun markActiveContactChatEnteredFromOcr(nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS) = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        val sess = verifiedContactSession ?: return@synchronized
        if (currentSource != WeChatWindowSource.PRIMARY_VERIFIED || inAppAccountSwitched) return@synchronized
        if (sess.isServerReceiptExpired(nowMs)) {
            clearContactVerificationLocked()
            return@synchronized
        }
        val hardCap = sess.effectiveServerExpiresAtMs()
        verifiedPrimaryAtMs = nowMs
        liveReceptionContinuityActive = true
        val updated = sess.copy(
            chatEntered = true,
            expiresAtMs = if (isPermanentVerificationExpiry(hardCap)) Long.MAX_VALUE else minOf(addVerificationTtlMs(nowMs, 300_000L), hardCap),
        )
        verifiedContactSession = updated
        verifiedContactsByStableId[updated.stableContactId] = updated
        recordPermanentVerifiedContactLocked(updated, nowMs)
    }

    private fun refreshOcrVerifiedSendContinuityLocked(nowMs: Long): Boolean {
        val sess = verifiedContactSession ?: return false
        val boundId = config.boundWechatId.trim()
        if (!verifiedPrimaryByOcr || currentSource != WeChatWindowSource.PRIMARY_VERIFIED ||
            inAppAccountSwitched || pendingVerificationFlow != null || activeContinuityVerification != null ||
            pendingOcrConsentSnapshot != null ||
            boundId.isBlank() || verifiedPrimaryWechatId != boundId || sess.primaryWechatId != boundId ||
            sess.sourceProof != SOURCE_PROOF_OCR_CONTACT_PROFILE || sess.serverVerificationId.isBlank()
        ) {
            return false
        }
        if (sess.windowId > 0) {
            val storedWinId = verifiedPrimaryWindowId ?: return false
            val curWinId = currentWindowId
            if (curWinId <= 0 || storedWinId <= 0 || storedWinId != curWinId || sess.windowId != curWinId) {
                return false
            }
        }
        if (sess.isServerReceiptExpired(nowMs)) {
            clearContactVerificationLocked()
            return false
        }
        val hardCap = sess.effectiveServerExpiresAtMs()
        verifiedPrimaryAtMs = nowMs
        liveReceptionContinuityActive = true
        val updated = sess.copy(
            chatEntered = true,
            expiresAtMs = if (isPermanentVerificationExpiry(hardCap)) Long.MAX_VALUE else minOf(addVerificationTtlMs(nowMs, 300_000L), hardCap),
        )
        verifiedContactSession = updated
        verifiedContactsByStableId[updated.stableContactId] = updated
        recordPermanentVerifiedContactLocked(updated, nowMs)
        return true
    }

    fun refreshOcrVerifiedSendContinuity(nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS): Boolean = synchronized(lock) {
        refreshOcrVerifiedSendContinuityLocked(resolveWallNow(nowMs))
    }

    internal data class ServerContactConfirmOutcome(
        val session: VerifiedContactSession? = null,
        val staleSessionIgnored: Boolean = false,
        val invalidated: Boolean = false,
        val errorCode: String = "",
        val reasonZh: String = "",
    )

    fun confirmServerContactVerification(
        localVerificationId: String,
        serverVerificationId: String,
        subscriptionId: String = "",
        bindingVersion: Int? = null,
        nowMs: Long? = null,
        serverTtlMsOverride: Long? = null,
    ): VerifiedContactSession? = confirmServerContactVerificationDetailed(
        localVerificationId = localVerificationId,
        serverVerificationId = serverVerificationId,
        subscriptionId = subscriptionId,
        bindingVersion = bindingVersion,
        nowMs = nowMs,
        fillMissingConfigBinding = false,
        serverTtlMsOverride = serverTtlMsOverride,
    ).session

    internal fun confirmServerContactVerificationDetailed(
        localVerificationId: String,
        serverVerificationId: String,
        subscriptionId: String = "",
        bindingVersion: Int? = null,
        nowMs: Long? = null,
        fillMissingConfigBinding: Boolean = false,
        serverTtlMsOverride: Long? = null,
    ): ServerContactConfirmOutcome = synchronized(lock) {
        val cleanServerId = serverVerificationId.trim()
        val cleanSub = subscriptionId.trim()
        val cleanVer = bindingVersion?.takeIf { it > 0 }
        val sess = verifiedContactSession
        if (sess == null || localVerificationId.isBlank() || sess.verificationId != localVerificationId) {
            return@synchronized ServerContactConfirmOutcome(
                staleSessionIgnored = true,
                errorCode = "STALE_SESSION_IGNORED",
            )
        }
        if (cleanServerId.isEmpty()) {
            return@synchronized ServerContactConfirmOutcome(
                errorCode = "CONTACT_VERIFICATION_ID_MISSING",
            )
        }
        val expectedBoundId = config.boundWechatId.trim()
        if (inAppAccountSwitched ||
            currentSource != WeChatWindowSource.PRIMARY_VERIFIED ||
            verifiedPrimaryWechatId.isBlank() ||
            expectedBoundId.isBlank() ||
            sess.primaryWechatId != verifiedPrimaryWechatId ||
            verifiedPrimaryWechatId != expectedBoundId
        ) {
            val accountSwitched = inAppAccountSwitched ||
                verifiedPrimaryWechatId != expectedBoundId ||
                sess.primaryWechatId != expectedBoundId
            if (accountSwitched) {
                clearPrimaryVerificationLocked()
                clearPermanentVerificationVaultLocked()
            } else {
                clearContactVerificationLocked()
            }
            return@synchronized ServerContactConfirmOutcome(
                invalidated = true,
                errorCode = if (accountSwitched) "WECHAT_ACCOUNT_CHANGED" else "WECHAT_PRIMARY_UNVERIFIED",
                reasonZh = "主微信账号或核验状态已变更，已使本次联系人回执失效，请重新核验",
            )
        }
        if (nowMs != null) {
            val proofWinId = verifiedPrimaryWindowId ?: sess.windowId
            val freshMe = hasFreshMeTabProofLocked(nowMs, proofWinId)
            if (!freshMe || sess.isLocalExpired(nowMs)) {
                if (!freshMe) {
                    clearPrimaryVerificationLocked()
                } else {
                    clearContactVerificationLocked()
                }
                return@synchronized ServerContactConfirmOutcome(
                    invalidated = true,
                    errorCode = "CONTACT_SESSION_EXPIRED",
                    reasonZh = "联系人本地核验会话已过期，请重新核验联系人资料页",
                )
            }
        }
        val cfgSub = config.subscriptionId.trim()
        val sessSub = sess.subscriptionId.trim()
        val cfgVer = config.bindingVersion?.takeIf { it > 0 }
        val sessVer = sess.bindingVersion?.takeIf { it > 0 }
        if ((sess.managedProfileActive && !config.managedProfileActive) ||
            sessSub != cfgSub ||
            sessVer != cfgVer
        ) {
            clearContactVerificationLocked()
            clearPermanentVerificationVaultLocked()
            return@synchronized ServerContactConfirmOutcome(
                invalidated = true,
                errorCode = if (sess.managedProfileActive && !config.managedProfileActive) "MANAGED_PROFILE_REQUIRED" else "CONTACT_BINDING_CONFLICT",
                reasonZh = "当前实例绑定配置已变更或丢失，已使本次核验失效，请重新同步并核验",
            )
        }
        if ((cfgSub.isNotEmpty() && cleanSub.isNotEmpty() && cleanSub != cfgSub) ||
            (sessSub.isNotEmpty() && cleanSub.isNotEmpty() && cleanSub != sessSub) ||
            (cfgVer != null && cleanVer != null && cleanVer != cfgVer) ||
            (sessVer != null && cleanVer != null && cleanVer != sessVer)
        ) {
            clearContactVerificationLocked()
            clearPermanentVerificationVaultLocked()
            return@synchronized ServerContactConfirmOutcome(
                invalidated = true,
                errorCode = "CONTACT_BINDING_CONFLICT",
                reasonZh = "服务端返回的实例绑定信息与当前已知配置冲突，已使本次核验失效，请重新同步并核验",
            )
        }
        val confirmNowMs = nowMs ?: sess.verifiedAtMs
        val effectiveTtlMs = serverTtlMsOverride ?: config.serverContactVerificationTtlMs
        val serverExpMs = addVerificationTtlMs(confirmNowMs, effectiveTtlMs)
        val nextSub = cfgSub.ifBlank { sessSub.ifBlank { cleanSub } }
        val nextVer = cfgVer ?: sessVer ?: cleanVer
        val updated = sess.copy(
            serverVerificationId = cleanServerId,
            subscriptionId = nextSub,
            bindingVersion = nextVer,
            serverVerifiedAtMs = confirmNowMs,
            serverExpiresAtMs = serverExpMs,
            expiresAtMs = serverExpMs,
        )
        verifiedContactSession = updated
        verifiedContactsByStableId[updated.stableContactId] = updated
        if (fillMissingConfigBinding) {
            val mergedCfgSub = cfgSub.ifBlank { nextSub }
            val mergedCfgVer = cfgVer ?: nextVer
            if (mergedCfgSub != cfgSub || mergedCfgVer != cfgVer) {
                config = config.copy(
                    subscriptionId = mergedCfgSub,
                    bindingVersion = mergedCfgVer,
                )
            }
        }
        recordPermanentVerifiedContactLocked(updated, confirmNowMs)
        ServerContactConfirmOutcome(session = updated)
    }

    internal fun invalidateCurrentContactSessionIfMatches(
        localVerificationId: String,
        clearPrimary: Boolean = false,
    ): Boolean = synchronized(lock) {
        val sess = verifiedContactSession ?: return@synchronized false
        if (localVerificationId.isBlank() || sess.verificationId != localVerificationId) {
            return@synchronized false
        }
        if (clearPrimary) {
            clearPrimaryVerificationLocked()
        } else {
            clearContactVerificationLocked()
        }
        true
    }

    internal fun fillMissingConfigBindingForConfirmedSession(
        localVerificationId: String,
        subscriptionId: String,
        bindingVersion: Int?,
    ): Boolean = synchronized(lock) {
        val sess = verifiedContactSession ?: return@synchronized false
        if (localVerificationId.isBlank() || sess.verificationId != localVerificationId || sess.serverVerificationId.isBlank()) {
            return@synchronized false
        }
        val cfgSub = config.subscriptionId.trim()
        val cfgVer = config.bindingVersion?.takeIf { it > 0 }
        val cleanSub = subscriptionId.trim()
        val cleanVer = bindingVersion?.takeIf { it > 0 }
        if ((cfgSub.isNotEmpty() && cleanSub.isNotEmpty() && cleanSub != cfgSub) ||
            (cfgVer != null && cleanVer != null && cleanVer != cfgVer)
        ) {
            return@synchronized false
        }
        val mergedSub = cfgSub.ifBlank { cleanSub }
        val mergedVer = cfgVer ?: cleanVer
        if (mergedSub != cfgSub || mergedVer != cfgVer) {
            config = config.copy(
                subscriptionId = mergedSub,
                bindingVersion = mergedVer,
            )
        }
        true
    }

    fun setOsWindowUserIsolationSupported(supported: Boolean) = synchronized(lock) {
        osWindowUserIsolationSupported = supported
    }

    fun setVerifiedStableContactIdAvailable(available: Boolean) = synchronized(lock) {
        verifiedStableContactIdAvailable = available
    }

    private fun isClosingConfirmedConsentWindowLocked(
        w: VisibleWindowMeta,
        snap: OcrConsentSnapshot,
        allowActiveWhenPrimaryFocused: Boolean = false,
    ): Boolean {
        if (w.windowId <= 0 || w.windowId == snap.expectedWindowId) return false
        if (w.isFocused || (!allowActiveWhenPrimaryFocused && w.isActive)) return false
        if (isWindowCloneSignal(w)) return false
        if (WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(w.windowTitle)) return false
        if (WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(windowTitle = w.windowTitle)) return false
        val isOwnBridge = (snap.consentActivityWindowId != null && w.windowId == snap.consentActivityWindowId) ||
            w.windowId in snap.confirmedBridgeWindowIds
        val isConfirmedSys = w.windowId in snap.confirmedProjectionWindowIds
        if (!isOwnBridge && !isConfirmedSys) return false
        if (w.rootReadable) return false
        return w.pkg.isBlank() ||
            (isOwnBridge && w.pkg == WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE) ||
            (isConfirmedSys && w.pkg == "com.android.systemui")
    }

    private fun observeReturningWeChatWithClosingConsentLocked(
        visible: List<VisibleWindowMeta>,
        windowId: Int,
        activity: String,
        windowTitle: String,
        osWindowUserMatchPrimary: Boolean?,
        nowMs: Long,
        passive: Boolean = false,
        triggerPath: OcrConsentTriggerPath = OcrConsentTriggerPath.NONE,
    ): GuardDecision? {
        val eventKind = if (passive) OcrConsentEventKind.PASSIVE_OBSERVATION else OcrConsentEventKind.FOREGROUND_OR_WINDOW
        expireTransientDeferralIfNeededLocked(nowMs, eventKind, triggerPath, visible, windowId)?.let { return it }
        val snap = pendingOcrConsentSnapshot ?: return null
        if (visible.size < 2) return null
        if (nowMs !in snap.createdAtMs..snap.expiresAtMs) return null
        if (osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(windowTitle) ||
            WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(activity, emptyList())
        ) {
            return null
        }
        val expected = snap.expectedWindowId
        if (expected <= 0 || (windowId > 0 && windowId != expected)) return null
        if (visible.distinctBy { it.windowId }.size != visible.size) return null
        if (visible.any { isWindowCloneSignal(it) }) return null
        val wechatWins = visible.filter { isWindowWeChatSignal(it) }
        val primaryWx = wechatWins.singleOrNull() ?: return null
        if (primaryWx.pkg != WECHAT_PACKAGE || !primaryWx.rootReadable ||
            primaryWx.windowId != expected || primaryWx.osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(primaryWx.windowTitle)
        ) {
            return null
        }
        val others = visible.filter { it.windowId != expected }
        if (others.isEmpty()) return null
        val allOthersRegistered = others.all { w ->
            w.windowId > 0 &&
                !WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(w.windowTitle) &&
                when {
                    isClosingConfirmedConsentWindowLocked(
                        w = w,
                        snap = snap,
                        allowActiveWhenPrimaryFocused = primaryWx.isFocused,
                    ) -> true
                    w.pkg == WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE && w.rootReadable ->
                        w.windowId == snap.consentActivityWindowId || w.windowId in snap.confirmedBridgeWindowIds
                    w.pkg == "com.android.systemui" && w.rootReadable &&
                        !WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(windowTitle = w.windowTitle) ->
                        w.windowId in snap.confirmedProjectionWindowIds
                    else -> false
                }
        }
        if (!allOthersRegistered) return null
        if (snap.activeTransientOrigin == OcrTransientWindowOrigin.BRIDGE_TO_SYSTEM_PENDING) {
            return null
        }
        if (snap.transientUnreadableStartedAtMs != null || snap.transientUnreadableWindowId != null) {
            recordLiveTimingCheckpointLocked(
                sessionId = snap.consentSessionId,
                site = mapTriggerToTimingSite(triggerPath),
                nowMs = nowMs,
                hasSoleReadablePrimary = true,
            )
            pendingOcrConsentSnapshot = clearTransientUnreadableWithPrimaryProofLocked(snap, nowMs, triggerPath)
        }
        consentTransitionStage = OcrConsentTransitionStage.SUSPENDED_RETURNING
        consentWindowOwnership = OcrConsentWindowOwnership.PRIMARY_WITH_CLOSING_REGISTERED
        clearPrimaryForTransientTransitionLocked()
        lastObservedNodes = emptyList()
        currentPkg = WECHAT_PACKAGE
        if (activity.isNotBlank()) currentActivity = activity
        currentWindowId = expected
        currentSource = WeChatWindowSource.UNKNOWN
        return suspendedDecisionLocked(nowMs)
    }

    private fun canMatchConfirmedSystemPassiveTransientWindowLocked(
        snap: OcrConsentSnapshot,
        sole: VisibleWindowMeta,
        pkg: String,
        activity: String,
        title: String,
        eventWindowId: Int,
        passive: Boolean,
        triggerPath: OcrConsentTriggerPath,
    ): Boolean {
        if (!passive || triggerPath != OcrConsentTriggerPath.PASSIVE_PROBE) return false
        if (pkg.isNotBlank() || activity.isNotBlank()) return false
        if (snap.activeTransientOrigin == OcrTransientWindowOrigin.BRIDGE_TO_SYSTEM_PENDING) return false
        if (consentTransitionStage != OcrConsentTransitionStage.SUSPENDED_SYSTEM_PROMPT &&
            consentTransitionStage != OcrConsentTransitionStage.SUSPENDED_SYSTEM_PICKER
        ) {
            return false
        }
        if (sole.rootReadable || sole.isDialog || !sole.isFocused) return false
        if (sole.windowId <= 0 ||
            sole.windowId == snap.expectedWindowId ||
            sole.windowId == snap.consentActivityWindowId ||
            sole.windowId in snap.confirmedBridgeWindowIds ||
            sole.windowId !in snap.confirmedProjectionWindowIds
        ) {
            return false
        }
        if (snap.projectionDialogId != null && sole.windowId != snap.projectionDialogId) return false
        if (consentTransitionStage == OcrConsentTransitionStage.SUSPENDED_SYSTEM_PICKER &&
            sole.windowId !in snap.confirmedAppSelectorWindowIds
        ) {
            return false
        }
        if (eventWindowId > 0 && eventWindowId != sole.windowId) return false
        val solePkg = sole.pkg.trim()
        if (solePkg.isNotEmpty() && solePkg != "com.android.systemui") return false
        if (sole.osWindowUserMatchPrimary == false || isWindowCloneSignal(sole)) return false
        if (WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(sole.windowTitle) ||
            WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(activity = activity, windowTitle = sole.windowTitle) ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(sole.windowTitle) ||
            WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(title) ||
            WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(activity = activity, windowTitle = title) ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(title)
        ) {
            return false
        }
        if (inAppAccountSwitched ||
            currentSource == WeChatWindowSource.CLONE_B ||
            currentSource == WeChatWindowSource.DUAL_APP_CHOOSER
        ) {
            return false
        }
        if (snap.transientUnreadableWindowId != null && snap.transientUnreadableWindowId != sole.windowId) {
            return false
        }
        return true
    }

    private fun deferConfirmedSystemPassiveTransientLocked(
        snap: OcrConsentSnapshot,
        soleClosingSys: VisibleWindowMeta,
        pkg: String,
        activity: String,
        effectiveEventId: Int,
        nowMs: Long,
        enforceLiveCustomerRestoreProof: Boolean = false,
    ): GuardDecision? {
        val transientStartMs = snap.transientUnreadableStartedAtMs ?: nowMs
        val withinTransientGrace = nowMs >= transientStartMs &&
            (nowMs - transientStartMs) <= OCR_CONSENT_TRANSIENT_UNREADABLE_GRACE_MS
        if (!withinTransientGrace) return null
        val isNewInterval = snap.transientUnreadableStartedAtMs == null
        val nextSeq = if (isNewInterval) snap.transientDeferralSeq + 1L else snap.transientDeferralSeq
        val currentIntervalOrigin = OcrTransientWindowOrigin.CONFIRMED_SYSTEM
        val diagOrigin = snap.transientUnreadableOrigin.takeIf { it != OcrTransientWindowOrigin.NONE }
            ?: currentIntervalOrigin
        val floor = snap.transientMonotonicFloorMs?.let { maxOf(it, nowMs) } ?: maxOf(transientStartMs, nowMs)
        if (isNewInterval && liveTimingState.consentSessionId == snap.consentSessionId && liveTimingState.firstTransientAtMs == null) {
            liveTimingState = liveTimingState.copy(firstTransientAtMs = transientStartMs)
        }
        val cleanMode = snap.consentOcrMode.trim()
        val enforceRestoreProof = enforceLiveCustomerRestoreProof &&
            snap.verifiedContactSession != null &&
            (isLiveOcrConsentMode(cleanMode))
        pendingOcrConsentSnapshot = snap.copy(
            transientUnreadableStartedAtMs = transientStartMs,
            transientUnreadableWindowId = soleClosingSys.windowId,
            activeTransientOrigin = currentIntervalOrigin,
            transientUnreadableOrigin = diagOrigin,
            transientMonotonicFloorMs = floor,
            transientDeferralSeq = nextSeq,
            requiresSoleReadablePrimaryOnRestore = snap.requiresSoleReadablePrimaryOnRestore || enforceRestoreProof,
            requiresConfirmedSystemProjectionOnRestore = snap.requiresConfirmedSystemProjectionOnRestore || enforceRestoreProof,
        )

        lastObservedNodes = emptyList()
        currentImeVisible = false
        currentFocusedEditable = false
        currentPkg = pkg.ifBlank { "com.android.systemui" }
        if (activity.isNotBlank()) currentActivity = activity
        currentWindowId = effectiveEventId
        currentSource = WeChatWindowSource.NON_WECHAT
        return suspendedDecisionLocked(nowMs)
    }

    // SystemUI may first report a titled Dialog, then a passive observation
    // without title or WeChat window id. Only the *same* foreground dialog
    // or a previously confirmed projection window of this session can keep the state.
    private fun observeConsentOverlayLocked(
        pkg: String,
        activity: String,
        title: String,
        windowId: Int,
        visible: List<VisibleWindowMeta>,
        nowMs: Long,
        passive: Boolean = false,
        projectionControlsPresent: Boolean = false,
        triggerPath: OcrConsentTriggerPath = OcrConsentTriggerPath.NONE,
        hasReadableNodes: Boolean = false,
    ): GuardDecision? {
        val snap = pendingOcrConsentSnapshot ?: return null
        if (WeChatInAppAccountDetector.isWeChatPackage(pkg)) return null
        val eventKind = if (passive) OcrConsentEventKind.PASSIVE_OBSERVATION else OcrConsentEventKind.FOREGROUND_OR_WINDOW
        expireTransientDeferralIfNeededLocked(nowMs, eventKind, triggerPath, visible, windowId)?.let { return it }
        if (nowMs !in snap.createdAtMs..snap.expiresAtMs) {
            discardConsentLocked("EXPIRED", eventKind = eventKind, triggerPath = triggerPath, visible = visible, eventWindowId = windowId)
            return null
        }
        if (pkg.isBlank() &&
            canDeferExpectedPrimaryUnreadableLocked(
                snap = snap,
                visibleWindows = visible,
                fallbackPkg = pkg,
                fallbackActivity = activity,
                fallbackWindowId = windowId,
                nowMs = nowMs,
                triggerPath = triggerPath,
                hasReadableNodes = hasReadableNodes,
            )
        ) {
            return null
        }
        val soleTransient = if (visible.size == 1) visible.singleOrNull() else null
        if (soleTransient != null &&
            !soleTransient.rootReadable &&
            (pkg.isBlank() || pkg == "com.android.systemui") &&
            !WeChatInAppAccountDetector.hasCloneTitleMarker(title) &&
            !WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(activity, title)
        ) {
            val canBridgePending = canEnterOrContinueBridgeToSystemPendingLocked(
                snap = snap,
                visibleWindows = visible,
                fallbackPkg = pkg,
                fallbackActivity = activity,
                fallbackWindowId = windowId,
                nowMs = nowMs,
                hasReadableNodes = false,
            )
            if (canBridgePending) {
                val transientStartMs = snap.transientUnreadableStartedAtMs ?: nowMs
                val withinTransientGrace = nowMs >= transientStartMs &&
                    (nowMs - transientStartMs) <= OCR_CONSENT_TRANSIENT_UNREADABLE_GRACE_MS
                if (withinTransientGrace) {
                    return deferBridgeToSystemPendingLocked(
                        snap = snap,
                        soleUnregCandidate = soleTransient,
                        nowMs = nowMs,
                        transientStartMs = transientStartMs,
                    )
                }
            }
            if (snap.activeTransientOrigin == OcrTransientWindowOrigin.BRIDGE_TO_SYSTEM_PENDING) {
                val failCode = if (soleTransient.windowId > 0 &&
                    snap.transientUnreadableWindowId != null &&
                    soleTransient.windowId != snap.transientUnreadableWindowId
                ) {
                    "WINDOW_ID_CONFLICT"
                } else {
                    "UNREADABLE_OVERLAY"
                }
                discardConsentLocked(
                    code = failCode,
                    ownership = OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE,
                    eventKind = eventKind,
                    triggerPath = triggerPath,
                    visible = visible,
                    eventWindowId = if (soleTransient.windowId > 0) soleTransient.windowId else windowId,
                )
                invalidateContinuityVerificationLocked(bumpEpoch = true)

                markIsolationBlockedLocked(nowMs)
                currentSource = WeChatWindowSource.UNKNOWN
                return null
            }
        }
        val soleConfirmedPassiveSysId = if (passive && pkg == "com.android.systemui" && windowId <= 0) {
            visible.singleOrNull()?.windowId?.takeIf {
                it > 0 && it != snap.expectedWindowId && it in snap.confirmedProjectionWindowIds
            } ?: -1
        } else {
            -1
        }
        val effectiveEventId = when {
            windowId > 0 -> windowId
            soleConfirmedPassiveSysId > 0 -> soleConfirmedPassiveSysId
            passive && pkg == "com.android.systemui" && currentPkg == pkg && currentWindowId > 0 -> currentWindowId
            else -> windowId
        }
        val sameConfirmedSystemWindow = pkg == "com.android.systemui" &&
            !WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(activity, title) &&
            !WeChatInAppAccountDetector.hasCloneTitleMarker(title) &&
            effectiveEventId > 0 &&
            (effectiveEventId == snap.projectionDialogId || effectiveEventId in snap.confirmedProjectionWindowIds) &&
            (activity.isBlank() || snap.projectionDialogActivity.isBlank() || activity == snap.projectionDialogActivity)
        val trustedNewSystemWindow = (!passive || windowId > 0) &&
            WeChatInAppAccountDetector.isTrustedSystemProjectionConsentWindow(pkg, activity, title, projectionControlsPresent)
        val system = sameConfirmedSystemWindow || trustedNewSystemWindow
        val own = WeChatInAppAccountDetector.isTrustedOwnOcrConsentActivityWindow(
            pkg = pkg,
            activity = activity,
            windowTitle = title,
            windowId = effectiveEventId,
            expectedConsentWindowId = snap.consentActivityWindowId,
        )
        val hasCloneSignal = WeChatInAppAccountDetector.hasCloneTitleMarker(title) ||
            visible.any { isWindowCloneSignal(it) }
        val soleBlankPkgSysTransient = if (!system && !own && !hasCloneSignal && visible.size == 1) {
            visible.singleOrNull()?.takeIf { sole ->
                canMatchConfirmedSystemPassiveTransientWindowLocked(
                    snap = snap,
                    sole = sole,
                    pkg = pkg,
                    activity = activity,
                    title = title,
                    eventWindowId = windowId,
                    passive = passive,
                    triggerPath = triggerPath,
                )
            }
        } else {
            null
        }
        if (soleBlankPkgSysTransient != null) {
            deferConfirmedSystemPassiveTransientLocked(
                snap = snap,
                soleClosingSys = soleBlankPkgSysTransient,
                pkg = pkg,
                activity = activity,
                effectiveEventId = soleBlankPkgSysTransient.windowId,
                nowMs = nowMs,
                enforceLiveCustomerRestoreProof = true,
            )?.let { return it }
            discardConsentLocked(
                code = "UNREADABLE_OVERLAY",
                ownership = OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE,
                eventKind = eventKind,
                triggerPath = triggerPath,
                visible = visible,
                eventWindowId = soleBlankPkgSysTransient.windowId,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)

            markIsolationBlockedLocked(nowMs)
            currentSource = WeChatWindowSource.UNKNOWN
            return null
        }
        if ((!system && !own) || hasCloneSignal) {
            discardConsentLocked(
                code = when {
                    hasCloneSignal -> "CLONE"
                    pkg != "com.android.systemui" -> "OTHER_APP"
                    activity.contains("Dialog") -> "SYSTEM_DIALOG"
                    else -> "SYSTEM_OTHER"
                },
                ownership = if (hasCloneSignal) {
                    OcrConsentWindowOwnership.CLONE_OR_CHOOSER
                } else {
                    OcrConsentWindowOwnership.UNEXPECTED_APP
                },
                eventKind = eventKind,
                triggerPath = triggerPath,
                visible = visible,
                eventWindowId = effectiveEventId,
            )
            if (snap.activeTransientOrigin == OcrTransientWindowOrigin.BRIDGE_TO_SYSTEM_PENDING) {
                invalidateContinuityVerificationLocked(bumpEpoch = true)

                markIsolationBlockedLocked(nowMs)
                currentSource = WeChatWindowSource.UNKNOWN
            }
            return null
        }

        val closing = visible.singleOrNull()
        val closingOwn = (system || own) && closing != null &&
            isClosingConfirmedConsentWindowLocked(closing, snap)

        val expected = snap.expectedWindowId
        var hasPrimaryWechatInVisible = false
        var hasClosingRegisteredInVisible = false
        val expectedOverlayPkg = if (own) {
            WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE
        } else {
            "com.android.systemui"
        }
        val activeOverlayPresentInVisible = (system || own) && effectiveEventId > 0 &&
            visible.any { cur ->
                cur.windowId == effectiveEventId &&
                    cur.rootReadable &&
                    cur.pkg == expectedOverlayPkg
            }
        val activeOwnBridgePresentInVisible = own && effectiveEventId > 0 &&
            visible.any { cur ->
                cur.windowId == effectiveEventId &&
                    cur.rootReadable &&
                    cur.pkg == WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE &&
                    (cur.isFocused || cur.isActive)
            }
        val valid = visible.size <= 4 && visible.distinctBy { it.windowId }.size == visible.size &&
            visible.all { w ->
                w.windowId > 0 && !isWindowCloneSignal(w) && when {
                    isWindowWeChatSignal(w) -> {
                        val ok = w.rootReadable && w.pkg == WECHAT_PACKAGE &&
                            w.windowId == expected && w.windowId != effectiveEventId &&
                            w.osWindowUserMatchPrimary != false &&
                            !WeChatInAppAccountDetector.hasCloneTitleMarker(w.windowTitle)
                        if (ok) hasPrimaryWechatInVisible = true
                        ok
                    }
                    isClosingConfirmedConsentWindowLocked(w, snap) -> {
                        val ok = activeOverlayPresentInVisible
                        if (ok) hasClosingRegisteredInVisible = true
                        ok
                    }
                    w.pkg == WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE && w.rootReadable -> {
                        (snap.consentActivityWindowId != null && w.windowId == snap.consentActivityWindowId ||
                            w.windowId in snap.confirmedBridgeWindowIds) &&
                            w.windowId != expected &&
                            !WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(w.windowTitle)
                    }
                    w.pkg == "com.android.systemui" && w.rootReadable -> {
                        val matchesActiveSystem = system &&
                            w.windowId != expected &&
                            (w.windowId == effectiveEventId || w.windowId in snap.confirmedProjectionWindowIds)
                        val isClosingConfirmedSelectorOverOwn = !system &&
                            activeOwnBridgePresentInVisible &&
                            w.windowId != expected &&
                            w.windowId in snap.confirmedProjectionWindowIds &&
                            !w.isActive &&
                            !w.isFocused
                        (matchesActiveSystem || isClosingConfirmedSelectorOverOwn) &&
                            !WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(w.windowTitle) &&
                            !WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(windowTitle = w.windowTitle)
                    }
                    else -> false
                }
            } &&
            visible.count { isWindowWeChatSignal(it) } <= 1

        if (!closingOwn && !valid) {
            val soleClosingSys = if (passive && system && visible.size == 1) visible.singleOrNull() else null
            val canDeferPassiveSystemFade = soleClosingSys != null &&
                soleClosingSys.windowId > 0 &&
                soleClosingSys.windowId != expected &&
                soleClosingSys.windowId == effectiveEventId &&
                soleClosingSys.windowId in snap.confirmedProjectionWindowIds &&
                !soleClosingSys.rootReadable &&
                !soleClosingSys.isDialog &&
                soleClosingSys.isFocused &&
                (soleClosingSys.pkg.isBlank() || soleClosingSys.pkg == "com.android.systemui") &&
                !isWindowCloneSignal(soleClosingSys) &&
                !WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(soleClosingSys.windowTitle) &&
                !WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(windowTitle = soleClosingSys.windowTitle) &&
                !WeChatInAppAccountDetector.hasCloneTitleMarker(soleClosingSys.windowTitle) &&
                !inAppAccountSwitched &&
                currentSource != WeChatWindowSource.CLONE_B &&
                currentSource != WeChatWindowSource.DUAL_APP_CHOOSER &&
                (snap.transientUnreadableWindowId == null || snap.transientUnreadableWindowId == soleClosingSys.windowId)
            if (canDeferPassiveSystemFade) {
                deferConfirmedSystemPassiveTransientLocked(
                    snap = snap,
                    soleClosingSys = soleClosingSys!!,
                    pkg = pkg,
                    activity = activity,
                    effectiveEventId = effectiveEventId,
                    nowMs = nowMs,
                )?.let { return it }
            }
            val ownership = when {
                visible.any { isWindowCloneSignal(it) } -> OcrConsentWindowOwnership.CLONE_OR_CHOOSER
                visible.count { isWindowWeChatSignal(it) } > 1 -> OcrConsentWindowOwnership.MULTIPLE_WECHAT
                visible.any { isWindowWeChatSignal(it) && it.windowId != expected } -> OcrConsentWindowOwnership.CHANGED_PRIMARY_WINDOW
                visible.any { !it.rootReadable } -> OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE
                else -> OcrConsentWindowOwnership.UNEXPECTED_APP
            }
            discardConsentLocked(
                code = when {
                    visible.any { isWindowCloneSignal(it) } -> "CLONE"
                    visible.any { !it.rootReadable } -> "UNREADABLE_OVERLAY"
                    else -> "UNEXPECTED_OVERLAY"
                },
                ownership = ownership,
                eventKind = eventKind,
                triggerPath = triggerPath,
                visible = visible,
                eventWindowId = effectiveEventId,
            )
            return null
        }

        val matchingSysInVisible = visible.none { it.pkg == "com.android.systemui" } ||
            visible.any { it.pkg == "com.android.systemui" && it.rootReadable && it.windowId == effectiveEventId }
        val passiveProvenProjection = windowId > 0 &&
            windowId == effectiveEventId &&
            windowId != expected &&
            windowId != snap.consentActivityWindowId &&
            !closingOwn &&
            matchingSysInVisible &&
            projectionControlsPresent &&
            WeChatInAppAccountDetector.isTrustedSystemProjectionConsentWindow(
                pkg = pkg,
                activity = activity,
                windowTitle = title,
                projectionControlsPresent = true,
            )
        val isConfirmedAppSelectorEvent = system &&
            (
                ScopedMediaProjectionConsentHelper.isSystemAppSelectorComponent(pkg, activity) ||
                    (activity.isBlank() && title.contains("分享") && (
                        title.contains("选择要分享") || title.contains("選擇要分享")
                    ))
            )
        if (snap.activeTransientOrigin == OcrTransientWindowOrigin.BRIDGE_TO_SYSTEM_PENDING) {
            val samePendingSystemFocus = system &&
                !own &&
                !closingOwn &&
                effectiveEventId > 0 &&
                effectiveEventId == snap.transientUnreadableWindowId &&
                visible.isNotEmpty() &&
                visible.any {
                    it.pkg == "com.android.systemui" &&
                        it.rootReadable &&
                        it.windowId == effectiveEventId &&
                        (it.isFocused || it.isActive)
                } &&
                (!passive || passiveProvenProjection || isConfirmedAppSelectorEvent)
            if (!samePendingSystemFocus) {
                val failCode = when {
                    own || closingOwn -> "OWN_WINDOW_CONFLICT"
                    effectiveEventId > 0 &&
                        snap.transientUnreadableWindowId != null &&
                        effectiveEventId != snap.transientUnreadableWindowId -> "WINDOW_ID_CONFLICT"
                    pkg == "com.android.systemui" && activity.contains("Dialog") -> "SYSTEM_DIALOG"
                    pkg == "com.android.systemui" -> "SYSTEM_OTHER"
                    else -> "UNEXPECTED_OVERLAY"
                }
                discardConsentLocked(
                    code = failCode,
                    ownership = if (failCode == "WINDOW_ID_CONFLICT") {
                        OcrConsentWindowOwnership.UNEXPECTED_APP
                    } else {
                        OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE
                    },
                    eventKind = eventKind,
                    triggerPath = triggerPath,
                    visible = visible,
                    eventWindowId = effectiveEventId,
                )
                invalidateContinuityVerificationLocked(bumpEpoch = true)

                markIsolationBlockedLocked(nowMs)
                currentSource = WeChatWindowSource.UNKNOWN
                return null
            }
        }
        val shouldClearTransient = !closingOwn && visible.any { it.rootReadable }
        val baseSnap = if (shouldClearTransient &&
            (snap.transientUnreadableStartedAtMs != null || snap.transientUnreadableWindowId != null)
        ) {
            val floor = snap.transientMonotonicFloorMs?.let { maxOf(it, nowMs) } ?: nowMs
            snap.copy(
                transientUnreadableStartedAtMs = null,
                transientUnreadableWindowId = null,
                activeTransientOrigin = OcrTransientWindowOrigin.NONE,
                transientMonotonicFloorMs = floor,
            )
        } else {
            snap
        }
        val sameAppSelectorWindowBlankActivity = system &&
            activity.isBlank() &&
            effectiveEventId > 0 &&
            effectiveEventId in baseSnap.confirmedAppSelectorWindowIds
        if (system && effectiveEventId > 0 && effectiveEventId != expected && effectiveEventId != snap.consentActivityWindowId &&
            matchingSysInVisible && (!passive || passiveProvenProjection || isConfirmedAppSelectorEvent)
        ) {
            val nextAppSelectorWindowIds = when {
                isConfirmedAppSelectorEvent -> baseSnap.confirmedAppSelectorWindowIds + effectiveEventId
                sameAppSelectorWindowBlankActivity -> baseSnap.confirmedAppSelectorWindowIds
                else -> emptySet()
            }
            val nextAppSelectorActivity = when {
                isConfirmedAppSelectorEvent && activity.isBlank() ->
                    ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY
                isConfirmedAppSelectorEvent -> activity.trim()
                sameAppSelectorWindowBlankActivity -> baseSnap.confirmedAppSelectorActivity
                else -> ""
            }
            pendingOcrConsentSnapshot = baseSnap.copy(
                projectionDialogId = effectiveEventId,
                projectionDialogActivity = activity.ifBlank { baseSnap.projectionDialogActivity },
                confirmedProjectionWindowIds = baseSnap.confirmedProjectionWindowIds + effectiveEventId,
                confirmedAppSelectorWindowIds = nextAppSelectorWindowIds,
                confirmedAppSelectorActivity = nextAppSelectorActivity,
            )
        } else if (own && baseSnap.bridgeConfirmedAtMs == null) {
            pendingOcrConsentSnapshot = baseSnap.copy(bridgeConfirmedAtMs = nowMs)
        } else if (baseSnap !== snap) {
            pendingOcrConsentSnapshot = baseSnap
        }
        consentTransitionStage = when {
            own -> OcrConsentTransitionStage.SUSPENDED_BRIDGE
            isConfirmedAppSelectorEvent || sameAppSelectorWindowBlankActivity ->
                OcrConsentTransitionStage.SUSPENDED_SYSTEM_PICKER
            else -> OcrConsentTransitionStage.SUSPENDED_SYSTEM_PROMPT
        }
        consentWindowOwnership = when {
            closingOwn || hasClosingRegisteredInVisible -> OcrConsentWindowOwnership.CONFIRMED_SYSTEM_WITH_CLOSING_BRIDGE
            own && hasPrimaryWechatInVisible -> OcrConsentWindowOwnership.REGISTERED_BRIDGE_AND_PRIMARY
            own -> OcrConsentWindowOwnership.REGISTERED_BRIDGE_ONLY
            system && hasPrimaryWechatInVisible -> OcrConsentWindowOwnership.CONFIRMED_SYSTEM_AND_PRIMARY
            else -> OcrConsentWindowOwnership.CONFIRMED_SYSTEM_ONLY
        }
        // Keep the snapshot only. No active account, contact or cached content
        // is available until the independent post-capture window check.
        clearPrimaryVerificationLocked()
        lastObservedNodes = emptyList()
        currentImeVisible = false
        currentFocusedEditable = false
        currentPkg = pkg
        currentActivity = activity
        currentWindowId = effectiveEventId
        currentSource = WeChatWindowSource.NON_WECHAT
        return GuardDecision(allowed = true, source = currentSource)
    }

    private fun detectWeChatWindowIdConflictLocked(
        rawPkg: String,
        cleanPkg: String,
        eventWindowId: Int,
        singleWeChatWin: VisibleWindowMeta?,
        nowMs: Long,
        visible: List<VisibleWindowMeta> = emptyList(),
        triggerPath: OcrConsentTriggerPath = OcrConsentTriggerPath.NONE,
    ): GuardDecision? {
        if (!WeChatInAppAccountDetector.isWeChatPackage(rawPkg) ||
            !WeChatInAppAccountDetector.isWeChatPackage(cleanPkg) ||
            singleWeChatWin == null ||
            eventWindowId <= 0 ||
            singleWeChatWin.windowId <= 0 ||
            eventWindowId == singleWeChatWin.windowId
        ) {
            return null
        }
        val storedWin = verifiedPrimaryWindowId
        val matchesStoredOrPickerOrigin = (storedWin != null && storedWin > 0 && eventWindowId == storedWin) ||
            (hasActiveAttachmentPickerOrReturnLocked(nowMs) && pickerOriginSession?.windowId == eventWindowId)
        if (matchesStoredOrPickerOrigin &&
            (!singleWeChatWin.isDialog || hasActiveAttachmentPickerOrReturnLocked(nowMs)) &&
            !isWindowCloneSignal(singleWeChatWin) &&
            singleWeChatWin.osWindowUserMatchPrimary != false &&
            (hasTransferableConfirmedOcrContactSessionLocked(nowMs) ||
                isActiveContactVerificationPrimaryFlowLocked(nowMs) ||
                hasActiveAttachmentPickerOrReturnLocked(nowMs) ||
                WeChatIsolationController.isPrepareFlowActive())
        ) {
            return null
        }
        discardConsentLocked(
            code = "WINDOW_ID_CONFLICT",
            ownership = OcrConsentWindowOwnership.CHANGED_PRIMARY_WINDOW,
            eventKind = OcrConsentEventKind.WINDOW_ID_CONFLICT,
            triggerPath = triggerPath,
            visible = visible,
            eventWindowId = eventWindowId,
        )
        if (firstConsentFailureAttribution == null) {
            consentTransitionStage = OcrConsentTransitionStage.FAILED
            consentWindowOwnership = OcrConsentWindowOwnership.CHANGED_PRIMARY_WINDOW
        }
        invalidateContinuityVerificationLocked(bumpEpoch = true)

        lastObservedNodes = emptyList()
        currentPkg = WECHAT_PACKAGE
        currentWindowId = -1
        currentSource = WeChatWindowSource.UNKNOWN
        markIsolationBlockedLocked(nowMs)
        return GuardDecision(
            allowed = false,
            errorCode = "WECHAT_SOURCE_UNKNOWN",
            reasonZh = "检测到当前微信窗口与可见主窗口标识冲突，已撤销主号凭据并阻断恢复",
            source = WeChatWindowSource.UNKNOWN,
            activeCloneSlot = WeChatSlot.UNKNOWN.wire,
        )
    }

    fun onForegroundOrWindowChanged(
        pkg: String,
        activity: String = "",
        windowId: Int = -1,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
        windowTitle: String = "",
        visibleWindows: List<VisibleWindowMeta> = emptyList(),
        projectionControlsPresent: Boolean = false,
    ): GuardDecision = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        val rawCleanPkg = pkg.trim()
        val hadPendingConsentAtEntry = pendingOcrConsentSnapshot != null
        observeConsentOverlayLocked(
            rawCleanPkg, activity, windowTitle, windowId, visibleWindows, nowMs,
            projectionControlsPresent = projectionControlsPresent,
            triggerPath = OcrConsentTriggerPath.FOREGROUND_OR_WINDOW,
        )?.let { return it }
        if (WeChatInAppAccountDetector.isWeChatPackage(rawCleanPkg)) {
            observeReturningWeChatWithClosingConsentLocked(
                visible = visibleWindows,
                windowId = windowId,
                activity = activity,
                windowTitle = windowTitle,
                osWindowUserMatchPrimary = visibleWindows.singleOrNull { isWindowWeChatSignal(it) }?.osWindowUserMatchPrimary,
                nowMs = nowMs,
                triggerPath = OcrConsentTriggerPath.FOREGROUND_OR_WINDOW,
            )?.let { return it }
        }
        val trustedProjection = WeChatInAppAccountDetector.isTrustedSystemProjectionConsentWindow(
            pkg = rawCleanPkg,
            activity = activity,
            windowTitle = windowTitle,
        )
        assessVisibleWindowsLocked(
            visibleWindows = visibleWindows,
            fallbackPkg = rawCleanPkg,
            nowMs = nowMs,
            fallbackActivity = activity,
            fallbackWindowId = windowId,
            allowTransientSuspensionDeferral = true,
            triggerPath = OcrConsentTriggerPath.FOREGROUND_OR_WINDOW,
        )?.let { blocked ->
            return blocked
        }

        if (visibleWindows.isEmpty()) {
            expireTransientDeferralIfNeededLocked(nowMs, OcrConsentEventKind.FOREGROUND_OR_WINDOW, OcrConsentTriggerPath.FOREGROUND_OR_WINDOW, visibleWindows, windowId)
                ?.let { return it }
        }

        val singleWeChatWin = visibleWindows.singleOrNull()?.takeIf { isWindowWeChatSignal(it) }
            ?: resolveTranslucentPickerWindowLocked(nowMs, visibleWindows, activity.ifBlank { currentActivity })
        val cleanPkg = if (!trustedProjection && singleWeChatWin != null) {
            singleWeChatWin.pkg.ifBlank { WECHAT_PACKAGE }
        } else {
            rawCleanPkg
        }
        if (!trustedProjection) {
            detectWeChatWindowIdConflictLocked(
                rawPkg = rawCleanPkg,
                cleanPkg = cleanPkg,
                eventWindowId = windowId,
                singleWeChatWin = singleWeChatWin,
                nowMs = nowMs,
                visible = visibleWindows,
                triggerPath = OcrConsentTriggerPath.FOREGROUND_OR_WINDOW,
            )?.let { blocked ->
                return blocked
            }
        }
        val effectiveWindowId = if (!trustedProjection && singleWeChatWin != null && singleWeChatWin.windowId > 0) {
            singleWeChatWin.windowId
        } else {
            windowId
        }
        val effectiveWindowTitle = if (!trustedProjection && singleWeChatWin != null && windowTitle.isBlank()) {
            singleWeChatWin.windowTitle
        } else {
            windowTitle
        }
        val pkgChanged = cleanPkg != currentPkg
        val winChanged = effectiveWindowId > 0 && currentWindowId > 0 && effectiveWindowId != currentWindowId
        val switchedScreen = WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(activity, emptyList())

        val snap = pendingOcrConsentSnapshot
        if (snap != null) {
            val expired = nowMs > snap.expiresAtMs || nowMs < snap.createdAtMs
            val validWeChat = WeChatInAppAccountDetector.isWeChatPackage(cleanPkg) &&
                !switchedScreen &&
                !WeChatInAppAccountDetector.hasCloneTitleMarker(effectiveWindowTitle) &&
                (snap.expectedWindowId <= 0 || effectiveWindowId <= 0 || snap.expectedWindowId == effectiveWindowId)
            if (expired || (!validWeChat && !trustedProjection)) {
                discardConsentLocked(
                    code = if (expired) "EXPIRED" else "FOREGROUND_CHANGED",
                    ownership = OcrConsentWindowOwnership.UNEXPECTED_APP,
                    eventKind = OcrConsentEventKind.FOREGROUND_OR_WINDOW,
                    triggerPath = OcrConsentTriggerPath.FOREGROUND_OR_WINDOW,
                    visible = visibleWindows,
                    eventWindowId = effectiveWindowId,
                )
            }
        }

        if (switchedScreen || WeChatInAppAccountDetector.hasCloneTitleMarker(effectiveWindowTitle)) {
            invalidateContinuityVerificationLocked(bumpEpoch = true)
        }
        val allowContactFlowTransfer = canTransferWithinContactVerificationFlowLocked(
            nowMs = nowMs,
            cleanPkg = cleanPkg,
            effectiveWindowId = effectiveWindowId,
            effectiveWindowTitle = effectiveWindowTitle,
            osWindowUserMatchPrimary = singleWeChatWin?.osWindowUserMatchPrimary,
            visibleWindows = visibleWindows,
            inChooser = false,
            switchedScreen = switchedScreen,
        )
        val allowOcrContactSessionTransfer = !allowContactFlowTransfer &&
            !pkgChanged &&
            canTransferConfirmedOcrContactSessionWindowLocked(
                nowMs = nowMs,
                cleanPkg = cleanPkg,
                effectiveWindowId = effectiveWindowId,
                effectiveWindowTitle = effectiveWindowTitle,
                effectiveActivity = activity,
                osWindowUserMatchPrimary = singleWeChatWin?.osWindowUserMatchPrimary,
                visibleWindows = visibleWindows,
                inChooser = false,
                switchedScreen = switchedScreen,
            )
        val allowAttachmentPickerTransfer = !allowContactFlowTransfer &&
            !allowOcrContactSessionTransfer &&
            !pkgChanged &&
            canTransferAttachmentPickerWindowLocked(
                nowMs = nowMs,
                cleanPkg = cleanPkg,
                effectiveWindowId = effectiveWindowId,
                effectiveWindowTitle = effectiveWindowTitle,
                effectiveActivity = activity,
                osWindowUserMatchPrimary = singleWeChatWin?.osWindowUserMatchPrimary,
                visibleWindows = visibleWindows,
                inChooser = false,
                switchedScreen = switchedScreen,
            )
        val canTransferPrimaryWindow = !pkgChanged &&
            winChanged &&
            (
                allowContactFlowTransfer ||
                    allowOcrContactSessionTransfer ||
                    allowAttachmentPickerTransfer ||
                    (
                        prepareWindowTransitionFromId > 0 &&
                            currentWindowId == prepareWindowTransitionFromId &&
                            verifiedPrimaryWindowId == prepareWindowTransitionFromId &&
                            WeChatInAppAccountDetector.isWeChatPackage(cleanPkg) &&
                            !switchedScreen &&
                            !inAppAccountSwitched &&
                            !verifiedPrimaryByOcr &&
                            verifiedPrimaryWechatId.isNotBlank() &&
                            verifiedPrimaryWechatId == config.boundWechatId.trim() &&
                            isMeTabProofWithinConfigTtlLocked(nowMs) &&
                            !WeChatInAppAccountDetector.hasCloneTitleMarker(effectiveWindowTitle) &&
                            singleWeChatWin?.osWindowUserMatchPrimary != false &&
                            visibleWindows.size <= 1
                    )
            )
        if (canTransferPrimaryWindow || allowOcrContactSessionTransfer || allowAttachmentPickerTransfer) {
            if (allowContactFlowTransfer) {
                transferContactVerificationFlowWindowLocked(effectiveWindowId)
            } else if (allowOcrContactSessionTransfer || allowAttachmentPickerTransfer) {
                transferAuthorizedPrimaryWindowLocked(effectiveWindowId)
                prepareWindowTransitionFromId = -1
                lastObservedPrimaryImeOrEditable = false
            } else {
                transferAuthorizedPrimaryWindowLocked(effectiveWindowId)
                prepareWindowTransitionFromId = -1
            }
        } else if (pkgChanged || winChanged || switchedScreen || !WeChatInAppAccountDetector.isWeChatPackage(cleanPkg)) {
            val deferOcrPrepareWindowCheck = WeChatIsolationController.isPrepareFlowActive() &&
                verifiedPrimaryByOcr &&
                !pkgChanged &&
                WeChatInAppAccountDetector.isWeChatPackage(cleanPkg) &&
                !switchedScreen &&
                !inAppAccountSwitched &&
                currentSource != WeChatWindowSource.CLONE_B &&
                currentSource != WeChatWindowSource.DUAL_APP_CHOOSER &&
                effectiveWindowId > 0 &&
                visibleWindows.size == 1 &&
                singleWeChatWin?.osWindowUserMatchPrimary != false &&
                !WeChatInAppAccountDetector.hasCloneTitleMarker(effectiveWindowTitle)
            if (deferOcrPrepareWindowCheck) {
                // Never implicitly bind an unconfirmed new window during profile recheck. Keep prior
                // currentWindowId/proof intact so beforeShotCheck(expectedWindowId) fails closed until
                // confirmAuthorizedProfileRecheckWindow() explicitly authorizes the chain transfer.
                return@synchronized GuardDecision(
                    allowed = false,
                    errorCode = "WECHAT_WINDOW_TRANSITION_UNVERIFIED",
                    reasonZh = "受控资料页复核期间出现待确认的窗口切换，已保留原主号核验绑定并拒绝本次未确认窗口事件",
                    source = WeChatWindowSource.UNKNOWN,
                    activeCloneSlot = WeChatSlot.PRIMARY.wire,
                )
            }
            prepareWindowTransitionFromId = -1
            lastObservedPrimaryImeOrEditable = false
            clearPrimaryForTransientTransitionLocked()
        }
        if (pkgChanged && !WeChatInAppAccountDetector.isWeChatPackage(cleanPkg)) {
            currentImeVisible = false
            currentFocusedEditable = false
            lastObservedNodes = emptyList()
        }
        currentPkg = cleanPkg
        if (activity.isNotBlank()) currentActivity = activity
        if (effectiveWindowId > 0) currentWindowId = effectiveWindowId

        if (!WeChatInAppAccountDetector.isWeChatPackage(cleanPkg)) {
            val overlayRejectedConsent = hadPendingConsentAtEntry && pendingOcrConsentSnapshot == null
            val isSystemOrOwnOverlayPkg = cleanPkg == "com.android.systemui" ||
                cleanPkg == WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE
            val hasReadableMatchingNonWeChat = visibleWindows.any {
                it.rootReadable && !isWindowCloneSignal(it) && it.pkg.trim() == cleanPkg
            }
            val keepUnknownGap = (cleanPkg.isBlank() && (hadPendingConsentAtEntry || currentSource != WeChatWindowSource.NON_WECHAT)) ||
                (overlayRejectedConsent && isSystemOrOwnOverlayPkg) ||
                (currentSource == WeChatWindowSource.UNKNOWN && isSystemOrOwnOverlayPkg && !hasReadableMatchingNonWeChat)
            if (keepUnknownGap) {
                if (currentSource != WeChatWindowSource.CLONE_B && currentSource != WeChatWindowSource.DUAL_APP_CHOOSER) {
                    currentSource = WeChatWindowSource.UNKNOWN
                }
                lastObservedNodes = emptyList()
                markIsolationBlockedLocked(nowMs)
                return GuardDecision(
                    allowed = false,
                    errorCode = "WECHAT_SOURCE_UNKNOWN",
                    reasonZh = "待证系统授权失败或窗口信息缺失，在重新观察到正常可信窗口前已在本地保守阻断",
                    source = currentSource,
                    activeCloneSlot = WeChatSlot.UNKNOWN.wire,
                )
            }
            currentSource = WeChatWindowSource.NON_WECHAT
            return GuardDecision(
                allowed = true,
                source = WeChatWindowSource.NON_WECHAT,
            )
        }
        // Preserve a fresh OCR-verified primary proof across passive window-state events on the same
        // verified window (e.g. switching from Me tab back to main list within LauncherUI).
        // Package/window transitions and clone/chooser signals have already cleared it above.
        currentSource = if (
            (verifiedPrimaryByOcr || hasActiveAttachmentPickerOrReturnLocked(nowMs)) &&
            !inAppAccountSwitched &&
            verifiedPrimaryWechatId == config.boundWechatId.trim() &&
            hasFreshMeTabProofLocked(nowMs, effectiveWindowId)
        ) {
            WeChatWindowSource.PRIMARY_VERIFIED
        } else {
            WeChatWindowSource.UNKNOWN
        }
        val decision = evaluateCurrentWindowDecisionLocked(nowMs)
        if (!decision.allowed) {
            lastObservedNodes = emptyList()
            markIsolationBlockedLocked(nowMs)
        }
        decision
    }

    fun onWeChatInputActivity(
        nowMs: Long = System.currentTimeMillis(),
        isEditable: Boolean = true,
    ) = synchronized(lock) {
        if (isEditable && WeChatInAppAccountDetector.isWeChatPackage(currentPkg)) {
            lastWeChatInputAtMs = nowMs
            lastWeChatInputSource = currentSource
            weChatInputGeneration++
        }
    }

    fun hasRecentUserInput(
        nowMs: Long = System.currentTimeMillis(),
        windowMs: Long = 3_000L,
    ): Boolean = synchronized(lock) {
        currentImeVisible || currentFocusedEditable ||
            (lastWeChatInputAtMs > 0L && (nowMs - lastWeChatInputAtMs) in 0L..windowMs)
    }

    fun lastWeChatInputTimestampMs(): Long = synchronized(lock) { lastWeChatInputAtMs }

    fun currentWeChatInputGeneration(): Long = synchronized(lock) { weChatInputGeneration }

    fun latestProofTimestampMs(): Long = synchronized(lock) {
        maxOf(verifiedPrimaryAtMs, verifiedContactSession?.verifiedAtMs ?: 0L)
    }

    fun hasActiveEditableDraft(): Boolean = synchronized(lock) {
        !WeChatInAppAccountDetector.isSearchScreenNodes(lastObservedNodes) &&
            lastObservedNodes.any { WeChatInAppAccountDetector.hasNonHintEditableDraft(it) }
    }

    fun clearContactVerificationForPrepare() = synchronized(lock) {
        prepareWindowTransitionFromId = -1
        invalidateContinuityVerificationLocked()
        clearContactVerificationLocked()
        pendingVerificationFlow = null
        pendingVerificationFlowExpired = false
        pendingOcrConsentSnapshot = null
        contactVerificationEpoch++
    }

    fun onUnverifiedA11yWeChatNotification(nowMs: Long = System.currentTimeMillis()): NotificationFilterResult {
        return NotificationFilterResult(
            allowed = false,
            dropReasonCode = "WECHAT_NOTIFICATION_SOURCE_UNKNOWN",
            dropReasonZh = "无障碍通知事件缺少系统 UserHandle 来源证明，禁止进入客服事件、日志或模型（ts=$nowMs）",
        )
    }

    fun onWindowObservation(
        input: WindowObservationInput,
        projectionControlsPresent: Boolean = false,
    ): GuardDecision = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val input = resolveInputLocked(input)
        val isChooser = WeChatInAppAccountDetector.isDualAppChooser(input.nodes)
        val hasReadableNodes = WeChatInAppAccountDetector.hasReadableUiNodes(input.nodes)
        val hadPendingConsentAtEntry = pendingOcrConsentSnapshot != null
        val verifySnap = pendingOcrConsentSnapshot?.takeIf { it.consentOcrMode.trim() == "verify_step" }
        // Passive verify_step consent must survive brief foreground focus handoffs (own activity closing,
        // SystemUI permission dialog closing, WeChat A11y root briefly unreadable). Actual capture still
        // requires the strict sole readable expected primary window via evaluateAndConfirmOcrWindowPrecondition.
        // Keep overlay observation registration working for SystemUI consent windows first.
        val isSafeVerifyStepPassiveInput = verifySnap != null &&
            input.nowMs in verifySnap.createdAtMs..verifySnap.expiresAtMs &&
            !isChooser &&
            input.osWindowUserMatchPrimary != false &&
            !WeChatInAppAccountDetector.hasCloneTitleMarker(input.windowTitle) &&
            !WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(input.activity, input.nodes) &&
            (input.pkg.isBlank() ||
                input.pkg.trim() == WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE ||
                input.pkg.trim() == "com.android.systemui" ||
                WeChatInAppAccountDetector.isWeChatPackage(input.pkg.trim())) &&
            input.visibleWindows.none { w -> isWindowCloneSignal(w) } &&
            input.visibleWindows.none { w ->
                w.rootReadable &&
                    w.pkg.isNotBlank() &&
                    w.pkg != WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE &&
                    w.pkg != "com.android.systemui" &&
                    !WeChatInAppAccountDetector.isWeChatPackage(w.pkg)
            } &&
            (
                verifySnap.systemConsentConfirmed ||
                    input.visibleWindows.none { w -> !w.rootReadable } ||
                    input.visibleWindows.all { w ->
                        w.rootReadable ||
                            w.windowId == verifySnap.expectedWindowId ||
                            w.windowId == verifySnap.consentActivityWindowId ||
                            w.windowId in verifySnap.confirmedBridgeWindowIds ||
                            w.windowId in verifySnap.confirmedProjectionWindowIds ||
                            w.windowId in verifySnap.confirmedAppSelectorWindowIds
                    }
            )
        if (isSafeVerifyStepPassiveInput) {
            val cur = pendingOcrConsentSnapshot
            if (cur != null && input.pkg.trim() == "com.android.systemui" && input.windowId > 0 &&
                input.windowId != cur.expectedWindowId &&
                !WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(input.activity, input.windowTitle)
            ) {
                val trustedSys = WeChatInAppAccountDetector.isTrustedSystemProjectionConsentWindow(
                    input.pkg, input.activity, input.windowTitle, projectionControlsPresent,
                )
                if (trustedSys) {
                    val isSelector = ScopedMediaProjectionConsentHelper.isSystemAppSelectorComponent(input.pkg, input.activity) ||
                        input.windowTitle.contains("选择要分享")
                    pendingOcrConsentSnapshot = cur.copy(
                        confirmedProjectionWindowIds = cur.confirmedProjectionWindowIds + input.windowId,
                        confirmedAppSelectorWindowIds = if (isSelector) {
                            cur.confirmedAppSelectorWindowIds + input.windowId
                        } else {
                            cur.confirmedAppSelectorWindowIds
                        },
                        confirmedAppSelectorActivity = if (isSelector && cur.confirmedAppSelectorActivity.isBlank()) {
                            ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY
                        } else {
                            cur.confirmedAppSelectorActivity
                        },
                    )
                }
            }
            suspendedDecisionLocked(input.nowMs)?.let { return it }
        }
        if (pendingOcrConsentSnapshot != null && (isChooser || input.osWindowUserMatchPrimary == false ||
                WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(input.activity, input.nodes))
        ) {
            discardConsentLocked(
                code = "ACCOUNT_OR_CHOOSER",
                ownership = OcrConsentWindowOwnership.CLONE_OR_CHOOSER,
                eventKind = OcrConsentEventKind.PASSIVE_OBSERVATION,
                triggerPath = OcrConsentTriggerPath.PASSIVE_PROBE,
                visible = input.visibleWindows,
                eventWindowId = input.windowId,
            )
        } else {
            observeConsentOverlayLocked(
                input.pkg, input.activity, input.windowTitle, input.windowId, input.visibleWindows, input.nowMs,
                passive = true,
                projectionControlsPresent = projectionControlsPresent,
                triggerPath = OcrConsentTriggerPath.PASSIVE_PROBE,
                hasReadableNodes = hasReadableNodes,
            )?.let { return it }
            if (WeChatInAppAccountDetector.isWeChatPackage(input.pkg)) {
                observeReturningWeChatWithClosingConsentLocked(
                    visible = input.visibleWindows,
                    windowId = input.windowId,
                    activity = input.activity,
                    windowTitle = input.windowTitle,
                    osWindowUserMatchPrimary = input.osWindowUserMatchPrimary,
                    nowMs = input.nowMs,
                    passive = true,
                    triggerPath = OcrConsentTriggerPath.PASSIVE_PROBE,
                )?.let { return it }
            }
        }
        assessVisibleWindowsLocked(
            visibleWindows = input.visibleWindows,
            fallbackPkg = input.pkg,
            nowMs = input.nowMs,
            isDualChooserNodes = isChooser,
            fallbackActivity = input.activity,
            fallbackWindowId = input.windowId,
            allowTransientSuspensionDeferral = true,
            triggerPath = OcrConsentTriggerPath.PASSIVE_PROBE,
            hasReadableNodes = WeChatInAppAccountDetector.hasReadableUiNodes(input.nodes),
        )?.let { blocked ->
            lastObservedNodes = emptyList()
            return blocked
        }
        if (input.visibleWindows.isEmpty()) {
            expireTransientDeferralIfNeededLocked(input.nowMs, OcrConsentEventKind.PASSIVE_OBSERVATION, OcrConsentTriggerPath.PASSIVE_PROBE, input.visibleWindows, input.windowId)
                ?.let { blocked ->
                    lastObservedNodes = emptyList()
                    return blocked
                }
        }

        val singleWeChatWin = input.visibleWindows.singleOrNull()?.takeIf { isWindowWeChatSignal(it) }
            ?: resolveTranslucentPickerWindowLocked(input.nowMs, input.visibleWindows, input.activity.ifBlank { currentActivity })
        val cleanPkg = if (singleWeChatWin != null) {
            singleWeChatWin.pkg.ifBlank { WECHAT_PACKAGE }
        } else {
            input.pkg.trim()
        }
        detectWeChatWindowIdConflictLocked(
            rawPkg = input.pkg.trim(),
            cleanPkg = cleanPkg,
            eventWindowId = input.windowId,
            singleWeChatWin = singleWeChatWin,
            nowMs = input.nowMs,
            visible = input.visibleWindows,
            triggerPath = OcrConsentTriggerPath.PASSIVE_PROBE,
        )?.let { blocked ->
            return blocked
        }
        val effectiveWindowId = if (singleWeChatWin != null && singleWeChatWin.windowId > 0) {
            singleWeChatWin.windowId
        } else if (input.windowId > 0) {
            input.windowId
        } else {
            -1
        }
        val effectiveWindowTitle = input.windowTitle.ifBlank { singleWeChatWin?.windowTitle.orEmpty() }
        val effectiveOsMatch = input.osWindowUserMatchPrimary ?: singleWeChatWin?.osWindowUserMatchPrimary

        val pkgChanged = cleanPkg != currentPkg
        val winChanged = effectiveWindowId > 0 && currentWindowId > 0 && effectiveWindowId != currentWindowId
        val hasReadableTreeForTransition = WeChatInAppAccountDetector.hasReadableUiNodes(input.nodes)
        val allowContactFlowTransfer = canTransferWithinContactVerificationFlowLocked(
            nowMs = input.nowMs,
            cleanPkg = cleanPkg,
            effectiveWindowId = effectiveWindowId,
            effectiveWindowTitle = effectiveWindowTitle,
            osWindowUserMatchPrimary = effectiveOsMatch,
            visibleWindows = input.visibleWindows,
            inChooser = isChooser,
            switchedScreen = WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(input.activity, input.nodes),
        )
        val allowOcrContactSessionTransfer = !allowContactFlowTransfer &&
            !pkgChanged &&
            canTransferConfirmedOcrContactSessionWindowLocked(
                nowMs = input.nowMs,
                cleanPkg = cleanPkg,
                effectiveWindowId = effectiveWindowId,
                effectiveWindowTitle = effectiveWindowTitle,
                effectiveActivity = input.activity,
                osWindowUserMatchPrimary = effectiveOsMatch,
                visibleWindows = input.visibleWindows,
                inChooser = isChooser,
                switchedScreen = WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(input.activity, input.nodes),
            )
        val allowAttachmentPickerTransfer = !allowContactFlowTransfer &&
            !allowOcrContactSessionTransfer &&
            !pkgChanged &&
            canTransferAttachmentPickerWindowLocked(
                nowMs = input.nowMs,
                cleanPkg = cleanPkg,
                effectiveWindowId = effectiveWindowId,
                effectiveWindowTitle = effectiveWindowTitle,
                effectiveActivity = input.activity,
                osWindowUserMatchPrimary = effectiveOsMatch,
                visibleWindows = input.visibleWindows,
                inChooser = isChooser,
                switchedScreen = WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(input.activity, input.nodes),
            )
        val canTransferPrimaryWindow = !pkgChanged &&
            winChanged &&
            (
                allowContactFlowTransfer ||
                    allowOcrContactSessionTransfer ||
                    allowAttachmentPickerTransfer ||
                    (
                        prepareWindowTransitionFromId > 0 &&
                            currentWindowId == prepareWindowTransitionFromId &&
                            verifiedPrimaryWindowId == prepareWindowTransitionFromId &&
                            WeChatInAppAccountDetector.isWeChatPackage(cleanPkg) &&
                            !isChooser &&
                            !WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(input.activity, input.nodes) &&
                            !inAppAccountSwitched &&
                            !verifiedPrimaryByOcr &&
                            verifiedPrimaryWechatId.isNotBlank() &&
                            verifiedPrimaryWechatId == config.boundWechatId.trim() &&
                            isMeTabProofWithinConfigTtlLocked(input.nowMs) &&
                            input.visibleWindows.size <= 1 &&
                            effectiveOsMatch != false &&
                            !WeChatInAppAccountDetector.hasCloneTitleMarker(effectiveWindowTitle) &&
                            hasReadableTreeForTransition
                    )
            )
        if (canTransferPrimaryWindow || allowOcrContactSessionTransfer || allowAttachmentPickerTransfer) {
            if (allowContactFlowTransfer) {
                transferContactVerificationFlowWindowLocked(effectiveWindowId)
            } else if (allowOcrContactSessionTransfer || allowAttachmentPickerTransfer) {
                transferAuthorizedPrimaryWindowLocked(effectiveWindowId)
                prepareWindowTransitionFromId = -1
                lastObservedPrimaryImeOrEditable = false
            } else {
                transferAuthorizedPrimaryWindowLocked(effectiveWindowId)
                prepareWindowTransitionFromId = -1
            }
        } else if (pkgChanged || winChanged) {
            val deferOcrPrepareWindowCheck = WeChatIsolationController.isPrepareFlowActive() &&
                verifiedPrimaryByOcr &&
                !pkgChanged &&
                !isChooser &&
                !inAppAccountSwitched &&
                WeChatInAppAccountDetector.isWeChatPackage(cleanPkg) &&
                effectiveWindowId > 0 &&
                input.visibleWindows.size == 1 &&
                effectiveOsMatch != false &&
                !WeChatInAppAccountDetector.hasCloneTitleMarker(effectiveWindowTitle)
            if (deferOcrPrepareWindowCheck) {
                return@synchronized GuardDecision(
                    allowed = false,
                    errorCode = "WECHAT_WINDOW_TRANSITION_UNVERIFIED",
                    reasonZh = "受控资料页复核期间出现待确认的窗口观察，已保留原主号核验绑定并拒绝本次未确认窗口事件",
                    source = WeChatWindowSource.UNKNOWN,
                    activeCloneSlot = WeChatSlot.PRIMARY.wire,
                )
            }
            prepareWindowTransitionFromId = -1
            lastObservedPrimaryImeOrEditable = false
            clearPrimaryForTransientTransitionLocked()
        }
        currentPkg = cleanPkg
        if (input.activity.isNotBlank()) currentActivity = input.activity
        if (effectiveWindowId > 0) currentWindowId = effectiveWindowId
        currentImeVisible = input.imeVisible
        currentFocusedEditable = input.hasFocusedEditable
        lastObservedNodes = input.nodes

        if (isChooser) {
            dualAppChooserObserved = true
            pendingOcrConsentSnapshot = null
            invalidateContinuityVerificationLocked(bumpEpoch = true)

            lastObservedNodes = emptyList()
            markIsolationBlockedLocked(input.nowMs)
            currentSource = WeChatWindowSource.DUAL_APP_CHOOSER
            return GuardDecision(
                allowed = false,
                errorCode = "DUAL_APP_CHOOSER_ACTIVE",
                reasonZh = "检测到系统应用分身选择器，禁止自动选择分身或未核验槽位",
                source = WeChatWindowSource.DUAL_APP_CHOOSER,
                activeCloneSlot = "unknown",
            )
        }

        if (!WeChatInAppAccountDetector.isWeChatPackage(cleanPkg)) {
            val overlayRejectedConsent = hadPendingConsentAtEntry && pendingOcrConsentSnapshot == null
            val isSystemOrOwnOverlayPkg = cleanPkg == "com.android.systemui" ||
                cleanPkg == WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE
            val hasReadableMatchingNonWeChat = input.visibleWindows.any {
                it.rootReadable && !isWindowCloneSignal(it) && it.pkg.trim() == cleanPkg
            }
            val keepUnknownGap = (cleanPkg.isBlank() && (hadPendingConsentAtEntry || currentSource != WeChatWindowSource.NON_WECHAT)) ||
                (overlayRejectedConsent && isSystemOrOwnOverlayPkg) ||
                (currentSource == WeChatWindowSource.UNKNOWN && isSystemOrOwnOverlayPkg && !hasReadableMatchingNonWeChat)
            discardConsentLocked(
                code = "OTHER_APP",
                ownership = OcrConsentWindowOwnership.UNEXPECTED_APP,
                eventKind = OcrConsentEventKind.PASSIVE_OBSERVATION,
                triggerPath = OcrConsentTriggerPath.PASSIVE_PROBE,
                visible = input.visibleWindows,
                eventWindowId = effectiveWindowId,
            )
            clearPrimaryForTransientTransitionLocked(input.nowMs)
            if (keepUnknownGap) {
                lastObservedNodes = emptyList()
                if (currentSource != WeChatWindowSource.CLONE_B && currentSource != WeChatWindowSource.DUAL_APP_CHOOSER) {
                    currentSource = WeChatWindowSource.UNKNOWN
                }
                markIsolationBlockedLocked(input.nowMs)
                return GuardDecision(
                    allowed = false,
                    errorCode = "WECHAT_SOURCE_UNKNOWN",
                    reasonZh = "当前未观察到可信正常窗口，已在本地保守阻断截图与操控",
                    source = currentSource,
                    activeCloneSlot = WeChatSlot.UNKNOWN.wire,
                )
            }
            currentSource = WeChatWindowSource.NON_WECHAT
            return GuardDecision(
                allowed = true,
                source = WeChatWindowSource.NON_WECHAT,
            )
        }
        val activeSnap = pendingOcrConsentSnapshot
        if (activeSnap != null &&
            (input.nowMs > activeSnap.expiresAtMs ||
                input.nowMs < activeSnap.createdAtMs ||
                (activeSnap.expectedWindowId > 0 && effectiveWindowId > 0 && activeSnap.expectedWindowId != effectiveWindowId))
        ) {
            discardConsentLocked(
                code = "OBSERVED_WINDOW_CHANGED",
                ownership = if (activeSnap.expectedWindowId > 0 && effectiveWindowId > 0 && activeSnap.expectedWindowId != effectiveWindowId) {
                    OcrConsentWindowOwnership.CHANGED_PRIMARY_WINDOW
                } else {
                    consentWindowOwnership
                },
                eventKind = OcrConsentEventKind.PASSIVE_OBSERVATION,
                triggerPath = OcrConsentTriggerPath.PASSIVE_PROBE,
                visible = input.visibleWindows,
                eventWindowId = effectiveWindowId,
            )
        }

        if (effectiveOsMatch == false || WeChatInAppAccountDetector.hasCloneTitleMarker(effectiveWindowTitle)) {
            if (input.imeVisible || input.hasFocusedEditable) {
                lastWeChatInputAtMs = input.nowMs
                weChatInputGeneration++
            }
            pendingOcrConsentSnapshot = null
            invalidateContinuityVerificationLocked(bumpEpoch = true)

            lastObservedNodes = emptyList()
            markIsolationBlockedLocked(input.nowMs)
            currentSource = WeChatWindowSource.CLONE_B
            if (input.imeVisible || input.hasFocusedEditable) {
                lastWeChatInputSource = WeChatWindowSource.CLONE_B
            }
            return GuardDecision(
                allowed = false,
                errorCode = if (isManagerTypingInCloneLocked(input.nowMs)) "MANAGER_CLONE_INPUT_ACTIVE" else "CLONE_WINDOW_FORBIDDEN",
                reasonZh = if (isManagerTypingInCloneLocked(input.nowMs)) {
                    "检测到经理正在分身微信 B 输入中，已拒绝切走、点击、截图或代发"
                } else {
                    "当前前台为经理分身微信 B（仅由经理手动操作），已在手机本地阻断客服采集与操控"
                },
                source = WeChatWindowSource.CLONE_B,
                activeCloneSlot = WeChatSlot.CLONE.wire,
            )
        }

        val isSearchScreenObs = WeChatInAppAccountDetector.isSearchScreenNodes(input.nodes)
        val hasNonSearchFocusedEditable = input.nodes.any { n ->
            WeChatInAppAccountDetector.isEditableUiNode(n) &&
                n.flags.contains("focused") &&
                (n.bounds.size != 4 || n.bounds[1] > 220)
        }
        val hasNonSearchDraft = input.nodes.any { n ->
            val isSearchBar = isSearchScreenObs && n.bounds.size == 4 && n.bounds[1] <= 220
            !isSearchBar && WeChatInAppAccountDetector.hasNonHintEditableDraft(n)
        }
        val primaryHumanImeOrFocus = if (isSearchScreenObs) {
            hasNonSearchFocusedEditable || hasNonSearchDraft
        } else {
            input.imeVisible || input.hasFocusedEditable
        }
        if (primaryHumanImeOrFocus && !lastObservedPrimaryImeOrEditable) {
            lastWeChatInputAtMs = input.nowMs
            weChatInputGeneration++
        }
        lastObservedPrimaryImeOrEditable = primaryHumanImeOrFocus

        val acct = WeChatInAppAccountDetector.detectInAppAccount(
            pkg = cleanPkg,
            activity = input.activity,
            nodes = input.nodes,
            expectedWechatId = config.boundWechatId,
        )
        when (acct.status) {
            InAppAccountStatus.SWITCH_UI_ACTIVE -> {
                pendingOcrConsentSnapshot = null
                invalidateContinuityVerificationLocked(bumpEpoch = true)
                clearPrimaryVerificationLocked()
                clearPermanentVerificationVaultLocked()
                lastObservedNodes = emptyList()
                markIsolationBlockedLocked(input.nowMs)
                currentSource = WeChatWindowSource.UNKNOWN
                return GuardDecision(
                    allowed = false,
                    errorCode = acct.errorCode,
                    reasonZh = acct.reasonZh,
                    source = WeChatWindowSource.UNKNOWN,
                    activeCloneSlot = WeChatSlot.UNKNOWN.wire,
                )
            }
            InAppAccountStatus.SWITCHED -> {
                pendingOcrConsentSnapshot = null
                invalidateContinuityVerificationLocked(bumpEpoch = true)
                clearPrimaryVerificationLocked()
                clearPermanentVerificationVaultLocked()
                lastObservedNodes = emptyList()
                markIsolationBlockedLocked(input.nowMs)
                inAppAccountSwitched = true
                switchedObservedWechatId = acct.observedWechatId
                currentSource = WeChatWindowSource.UNKNOWN
                return GuardDecision(
                    allowed = false,
                    errorCode = acct.errorCode,
                    reasonZh = acct.reasonZh,
                    source = WeChatWindowSource.UNKNOWN,
                    activeCloneSlot = WeChatSlot.UNKNOWN.wire,
                    observedWechatId = acct.observedWechatId,
                    observedWechatName = acct.observedNickname,
                    inAppAccountVerified = false,
                )
            }
            InAppAccountStatus.MATCHED -> {
                inAppAccountSwitched = false
                switchedObservedWechatId = ""
                if (effectiveWindowId > 0) {
                    verifiedPrimaryWindowId = effectiveWindowId
                } else {
                    verifiedPrimaryWindowId = 0
                }
                verifiedPrimaryWechatId = acct.observedWechatId
                verifiedPrimaryWechatName = acct.observedNickname
                verifiedPrimaryAtMs = input.nowMs
                verifiedPrimaryByOcr = false
                currentSource = WeChatWindowSource.PRIMARY_VERIFIED
                return GuardDecision(
                    allowed = true,
                    source = WeChatWindowSource.PRIMARY_VERIFIED,
                    activeCloneSlot = WeChatSlot.PRIMARY.wire,
                    observedWechatId = acct.observedWechatId,
                    observedWechatName = acct.observedNickname,
                    inAppAccountVerified = true,
                )
            }
            else -> Unit
        }

        val hasReadableTree = WeChatInAppAccountDetector.hasReadableUiNodes(input.nodes)
        if (!hasReadableTree && effectiveOsMatch != true) {
            val ocrWindowMatchesProof = effectiveWindowId > 0 &&
                verifiedPrimaryWindowId == effectiveWindowId &&
                (verifiedContactSession?.windowId?.let { it <= 0 || it == effectiveWindowId } ?: true)
            if (!pkgChanged && !winChanged && ocrWindowMatchesProof && input.visibleWindows.size <= 1 &&
                refreshOcrVerifiedSendContinuityLocked(input.nowMs)
            ) {
                currentSource = WeChatWindowSource.PRIMARY_VERIFIED
                return GuardDecision(
                    allowed = true,
                    source = WeChatWindowSource.PRIMARY_VERIFIED,
                    activeCloneSlot = WeChatSlot.PRIMARY.wire,
                    observedWechatId = verifiedPrimaryWechatId,
                    observedWechatName = verifiedPrimaryWechatName,
                    inAppAccountVerified = true,
                )
            }
            if (!inAppAccountSwitched && !hasFreshMeTabProofLocked(input.nowMs, effectiveWindowId)) {
                restorePermanentPrimaryOnSoleWindow(
                    windowId = effectiveWindowId,
                    osWindowUserMatchPrimary = effectiveOsMatch,
                    visibleWindows = input.visibleWindows,
                    nowMs = input.nowMs,
                )
            }
            if ((verifiedPrimaryByOcr || hasActiveAttachmentPickerOrReturnLocked(input.nowMs)) &&
                hasFreshMeTabProofLocked(input.nowMs, effectiveWindowId) &&
                !inAppAccountSwitched
            ) {
                currentSource = WeChatWindowSource.PRIMARY_VERIFIED
                validateActiveContactContinuityLocked(input.nodes, input.nowMs)
                return GuardDecision(
                    allowed = true,
                    source = WeChatWindowSource.PRIMARY_VERIFIED,
                    activeCloneSlot = WeChatSlot.PRIMARY.wire,
                    observedWechatId = verifiedPrimaryWechatId,
                    observedWechatName = verifiedPrimaryWechatName,
                    inAppAccountVerified = true,
                )
            }
            clearPrimaryForTransientTransitionLocked(input.nowMs)
            lastObservedNodes = emptyList()
            markIsolationBlockedLocked(input.nowMs)
            currentSource = WeChatWindowSource.UNKNOWN
            return GuardDecision(
                allowed = false,
                errorCode = "WECHAT_SOURCE_UNKNOWN",
                reasonZh = "当前微信窗口节点不可读或跨用户隔离，无法验证是否为主微信 A，已在本地阻断",
                source = WeChatWindowSource.UNKNOWN,
                activeCloneSlot = WeChatSlot.UNKNOWN.wire,
            )
        }

        if (effectiveOsMatch == true) {
            if (inAppAccountSwitched) {
                lastObservedNodes = emptyList()
                markIsolationBlockedLocked(input.nowMs)
                currentSource = WeChatWindowSource.UNKNOWN
                return GuardDecision(
                    allowed = false,
                    errorCode = "IN_APP_ACCOUNT_SWITCHED",
                    reasonZh = "检测到主微信应用内账号已切换（当前=$switchedObservedWechatId），请切回绑定客服号并重新核验",
                    source = WeChatWindowSource.UNKNOWN,
                    activeCloneSlot = WeChatSlot.PRIMARY.wire,
                    observedWechatId = switchedObservedWechatId,
                )
            }
            if (!hasFreshMeTabProofLocked(input.nowMs, effectiveWindowId)) {
                restorePermanentPrimaryOnSoleWindow(
                    windowId = effectiveWindowId,
                    osWindowUserMatchPrimary = effectiveOsMatch,
                    visibleWindows = input.visibleWindows,
                    nowMs = input.nowMs,
                )
            }
            currentSource = WeChatWindowSource.PRIMARY_VERIFIED
            validateActiveContactContinuityLocked(input.nodes, input.nowMs)
            return GuardDecision(
                allowed = true,
                source = WeChatWindowSource.PRIMARY_VERIFIED,
                activeCloneSlot = WeChatSlot.PRIMARY.wire,
                observedWechatId = if (hasFreshMeTabProofLocked(input.nowMs, effectiveWindowId)) verifiedPrimaryWechatId else "",
                observedWechatName = if (hasFreshMeTabProofLocked(input.nowMs, effectiveWindowId)) verifiedPrimaryWechatName else "",
                inAppAccountVerified = hasFreshMeTabProofLocked(input.nowMs, effectiveWindowId),
            )
        }

        if (!inAppAccountSwitched && !hasFreshMeTabProofLocked(input.nowMs, effectiveWindowId)) {
            restorePermanentPrimaryOnSoleWindow(
                windowId = effectiveWindowId,
                osWindowUserMatchPrimary = effectiveOsMatch,
                visibleWindows = input.visibleWindows,
                nowMs = input.nowMs,
            )
        }
        if (hasFreshMeTabProofLocked(input.nowMs, effectiveWindowId) && !inAppAccountSwitched) {
            currentSource = WeChatWindowSource.PRIMARY_VERIFIED
            validateActiveContactContinuityLocked(input.nodes, input.nowMs)
            return GuardDecision(
                allowed = true,
                source = WeChatWindowSource.PRIMARY_VERIFIED,
                activeCloneSlot = WeChatSlot.PRIMARY.wire,
                observedWechatId = verifiedPrimaryWechatId,
                observedWechatName = verifiedPrimaryWechatName,
                inAppAccountVerified = true,
            )
        }

        // During a pending contact verification flow on an already OCR-verified primary window,
        // passive accessibility polls (where osWindowUserMatchPrimary is null for TYPE_APPLICATION)
        // must preserve PRIMARY_VERIFIED instead of dropping to UNKNOWN between explicit steps.
        if (isActiveContactVerificationPrimaryFlowLocked(input.nowMs) &&
            verifiedPrimaryByOcr &&
            verifiedPrimaryWechatId == config.boundWechatId.trim() &&
            hasFreshMeTabProofLocked(input.nowMs, effectiveWindowId) &&
            !inAppAccountSwitched
        ) {
            currentSource = WeChatWindowSource.PRIMARY_VERIFIED
            return GuardDecision(
                allowed = true,
                source = WeChatWindowSource.PRIMARY_VERIFIED,
                activeCloneSlot = WeChatSlot.PRIMARY.wire,
                observedWechatId = verifiedPrimaryWechatId,
                observedWechatName = verifiedPrimaryWechatName,
                inAppAccountVerified = true,
            )
        }

        currentSource = WeChatWindowSource.UNKNOWN
        lastObservedNodes = emptyList()
        markIsolationBlockedLocked(input.nowMs)
        if (input.imeVisible || input.hasFocusedEditable) {
            lastWeChatInputAtMs = input.nowMs
            lastWeChatInputSource = WeChatWindowSource.UNKNOWN
            weChatInputGeneration++
        }
        return evaluateCurrentWindowDecisionLocked(input.nowMs)
    }

    fun verifyPrimaryFromLocalOcr(
        observedWechatId: String,
        windowId: Int = -1,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): GuardDecision = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        val cleanId = observedWechatId.trim()
        val expected = config.boundWechatId.trim()
        if (expected.isEmpty()) {
            clearPrimaryVerificationLocked()
            return GuardDecision(
                allowed = false,
                errorCode = "WECHAT_ID_UNCONFIGURED",
                reasonZh = "未配置绑定客服微信号（仅凭昵称不可核验身份）",
                source = currentSource,
            )
        }
        if (currentSource == WeChatWindowSource.CLONE_B || currentSource == WeChatWindowSource.DUAL_APP_CHOOSER) {
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            clearPrimaryVerificationLocked()
            return evaluateCurrentWindowDecisionLocked(nowMs)
        }
        if (cleanId != expected) {
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            clearPrimaryVerificationLocked()
            clearPermanentVerificationVaultLocked()
            inAppAccountSwitched = true
            switchedObservedWechatId = cleanId
            currentSource = WeChatWindowSource.UNKNOWN
            return GuardDecision(
                allowed = false,
                errorCode = "IN_APP_ACCOUNT_SWITCHED",
                reasonZh = "本机 OCR 检测到微信登录账号为「$cleanId」，与绑定客服微信号「$expected」不符，已阻断",
                source = WeChatWindowSource.UNKNOWN,
                activeCloneSlot = WeChatSlot.UNKNOWN.wire,
                observedWechatId = cleanId,
            )
        }
        inAppAccountSwitched = false
        switchedObservedWechatId = ""
        currentPkg = WECHAT_PACKAGE
        val resolvedWinId = when {
            windowId > 0 -> windowId
            currentWindowId > 0 -> currentWindowId
            else -> 0
        }
        if (resolvedWinId > 0) currentWindowId = resolvedWinId
        verifiedPrimaryWindowId = resolvedWinId
        verifiedPrimaryWechatId = cleanId
        verifiedPrimaryAtMs = nowMs
        verifiedPrimaryByOcr = true
        currentSource = WeChatWindowSource.PRIMARY_VERIFIED
        return GuardDecision(
            allowed = true,
            source = WeChatWindowSource.PRIMARY_VERIFIED,
            activeCloneSlot = WeChatSlot.PRIMARY.wire,
            observedWechatId = cleanId,
            observedWechatName = verifiedPrimaryWechatName,
            inAppAccountVerified = true,
        )
    }

    fun snapshotBackfillDedupKeys(): Set<String> = synchronized(lock) {
        localBackfillDedupKeys.toSet()
    }

    fun snapshotBackfillViewports(): Map<String, List<List<BackfillContextItem>>> = synchronized(lock) {
        localBackfillViewportsByScope.mapValues { (_, list) -> list.map { it.toList() } }
    }

    fun recordBackfillResult(extract: ChatBackfillExtractResult) = synchronized(lock) {
        recordBackfillDedupKeysLocked(extract.inboundMessages.map { it.dedupeKey })
        if (extract.ok && extract.scopeKey.isNotBlank() && extract.viewportItems.isNotEmpty()) {
            val list = localBackfillViewportsByScope.getOrPut(extract.scopeKey) { ArrayList() }
            list.add(extract.viewportItems.toList())
            while (list.size > 16) {
                list.removeAt(0)
            }
            while (localBackfillViewportsByScope.size > 32) {
                val oldest = localBackfillViewportsByScope.keys.firstOrNull { it != extract.scopeKey } ?: break
                localBackfillViewportsByScope.remove(oldest)
            }
        }
    }

    fun recordBackfillDedupKeys(keys: Collection<String>) = synchronized(lock) {
        recordBackfillDedupKeysLocked(keys)
    }

    private fun recordBackfillDedupKeysLocked(keys: Collection<String>) {
        for (k in keys) {
            if (k.isBlank()) continue
            localBackfillDedupKeys.add(k)
            while (localBackfillDedupKeys.size > 1024) {
                val it = localBackfillDedupKeys.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
        }
    }

    private fun expirePendingConsentOnGuardCheckLocked(nowMs: Long): GuardDecision? {
        expireTransientDeferralIfNeededLocked(
            nowMs = nowMs,
            eventKind = OcrConsentEventKind.SUSPENSION_EXPIRY,
            triggerPath = OcrConsentTriggerPath.SUSPENSION_CHECK,
        )?.let { return it }
        val snap = pendingOcrConsentSnapshot ?: return null
        if (nowMs > snap.expiresAtMs || nowMs < snap.createdAtMs) {
            val timing = if (nowMs < snap.createdAtMs) {
                OcrConsentTimingFailureKind.CLOCK_ROLLBACK
            } else {
                OcrConsentTimingFailureKind.TIMEOUT
            }
            discardConsentLocked(
                code = if (timing == OcrConsentTimingFailureKind.CLOCK_ROLLBACK) "CLOCK_ROLLBACK" else "EXPIRED",
                eventKind = OcrConsentEventKind.SUSPENSION_EXPIRY,
                triggerPath = OcrConsentTriggerPath.SUSPENSION_CHECK,
                timingFailureKind = timing,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            markIsolationBlockedLocked(nowMs)
            return GuardDecision(
                allowed = false,
                errorCode = "WECHAT_SOURCE_UNKNOWN",
                reasonZh = if (timing == OcrConsentTimingFailureKind.CLOCK_ROLLBACK) {
                    "系统时钟倒退，单次授权边界已重置，已在本地保守阻断"
                } else {
                    "单次识字授权已超时失效，在重新观察到正常可信窗口前已在本地保守阻断"
                },
                source = currentSource,
                activeCloneSlot = WeChatSlot.UNKNOWN.wire,
            )
        }
        return null
    }

    private fun suspendedDecisionLocked(nowMs: Long): GuardDecision? {
        val snap = pendingOcrConsentSnapshot ?: return null
        if (nowMs > snap.expiresAtMs) return null
        return GuardDecision(
            allowed = false, source = currentSource, errorCode = "OCR_CONSENT_SUSPENDED",
            reasonZh = "单次识字授权中，暂不可执行其他读取或操作",
        )
    }

    fun checkScreenshotAllowed(nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS): GuardDecision = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        expirePendingConsentOnGuardCheckLocked(nowMs)?.let { return it }
        suspendedDecisionLocked(nowMs)
            ?: continuityActiveBlockDecisionLocked()
            ?: evaluateCurrentWindowDecisionLocked(nowMs)
    }

    fun checkActionAllowed(
        action: JSONObject,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): GuardDecision = checkActionLocked(action, nowMs, null)

    /** Local picker permissions are never decoded from an RPC action or exposed to generic taps. */
    private var pickerSession: VerifiedContactSession? = null
    private var pickerDeadline = 0L
    private var pickerOriginSession: VerifiedContactSession? = null
    private var pickerReturnUntilMs = 0L
    private var pickerSheetWindowId = -1

    internal fun startAttachmentPicker(
        owner: VerifiedContactSession,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ) = synchronized(lock) {
        val now = resolveWallNow(nowMs)
        check(owner.role == ContactVerificationRole.CUSTOMER && owner.cloneSlot == "primary" &&
            VerifiedSendOcrPolicy.sameSession(owner, activeVerifiedContactForWindowLocked(now, currentWindowId, lastObservedNodes)))
        pickerSession = owner
        pickerDeadline = now + 60_000L
        pickerOriginSession = owner
        pickerReturnUntilMs = now + 60_000L
        pickerSheetWindowId = -1
    }

    internal fun finishAttachmentPicker(nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS) = synchronized(lock) {
        val now = resolveWallNow(nowMs)
        pickerSession = null
        pickerDeadline = 0L
        pickerSheetWindowId = -1
        pickerReturnUntilMs = if (pickerOriginSession != null) now + 10_000L else 0L
    }

    private fun hasActiveAttachmentPickerOrReturnLocked(nowMs: Long): Boolean {
        val activePicker = pickerSession != null && nowMs in (pickerDeadline - 60_000L)..pickerDeadline
        val activeReturn = pickerOriginSession != null && nowMs in (pickerReturnUntilMs - 60_000L)..pickerReturnUntilMs
        return activePicker || activeReturn
    }

    private fun canTransferAttachmentPickerWindowLocked(
        nowMs: Long,
        cleanPkg: String,
        effectiveWindowId: Int,
        effectiveWindowTitle: String,
        effectiveActivity: String,
        osWindowUserMatchPrimary: Boolean?,
        visibleWindows: List<VisibleWindowMeta>,
        inChooser: Boolean,
        switchedScreen: Boolean,
    ): Boolean {
        if (WeChatIsolationController.isPrepareFlowActive() ||
            pendingVerificationFlow != null ||
            pendingOcrConsentSnapshot != null ||
            activeContinuityVerification != null
        ) return false
        if (inAppAccountSwitched || currentSource != WeChatWindowSource.PRIMARY_VERIFIED) return false
        val boundId = config.boundWechatId.trim()
        if (boundId.isBlank() || verifiedPrimaryWechatId != boundId || !isMeTabProofWithinConfigTtlLocked(nowMs)) return false
        if (effectiveWindowId <= 0 || !WeChatInAppAccountDetector.isWeChatPackage(cleanPkg)) return false
        if (osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(effectiveWindowTitle) ||
            inChooser || switchedScreen ||
            WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(effectiveActivity, emptyList())
        ) return false
        val sess = verifiedContactSession ?: return false
        if (sess.primaryWechatId != boundId || sess.isLocalExpired(nowMs) || sess.isServerReceiptExpired(nowMs)) return false

        val pinned = pickerSession
        val enteringPicker = pinned != null &&
            nowMs in (pickerDeadline - 60_000L)..pickerDeadline &&
            AttachmentPolicy.isPicker(effectiveActivity) &&
            AttachmentPolicy.sameTarget(pinned, sess, picker = true)
        val origin = pickerOriginSession
        val returningToOriginChat = origin != null &&
            nowMs in (pickerReturnUntilMs - 60_000L)..pickerReturnUntilMs &&
            effectiveWindowId == origin.windowId &&
            !AttachmentPolicy.isPicker(effectiveActivity) &&
            AttachmentPolicy.sameTarget(origin, sess, picker = true)
        if (!enteringPicker && !returningToOriginChat) return false

        if (visibleWindows.isEmpty()) return true
        if (visibleWindows.any { w ->
                isWindowCloneSignal(w) ||
                    (!WeChatInAppAccountDetector.isWeChatPackage(w.pkg) && (w.isFocused || w.isActive || w.rootReadable))
            }
        ) return false
        val wxWins = visibleWindows.filter { isWindowWeChatSignal(it) }
        if (wxWins.size in 2..3 && enteringPicker && AttachmentPolicy.isTranslucentSheetPicker(effectiveActivity)) {
            val originId = pinned!!.windowId
            val sheet = wxWins.singleOrNull { it.windowId == effectiveWindowId && it.windowId != originId && it.isFocused }
                ?: return false
            val others = wxWins.filter { it.windowId != sheet.windowId }
            val validStack = if (AttachmentPolicy.isTranslucentPreviewPicker(effectiveActivity)) {
                val allowedBackdrop = buildSet {
                    add(originId)
                    if (pickerSheetWindowId > 0) add(pickerSheetWindowId)
                }
                others.isNotEmpty() && others.all { !it.isFocused && it.windowId in allowedBackdrop }
            } else {
                others.size == 1 && others.single().windowId == originId && !others.single().isFocused
            }
            if (validStack && !AttachmentPolicy.isTranslucentPreviewPicker(effectiveActivity)) {
                pickerSheetWindowId = sheet.windowId
            }
            return validStack
        }
        if (wxWins.size > 1) return false
        val soleOk = wxWins.singleOrNull()?.windowId == effectiveWindowId
        if (soleOk && enteringPicker && AttachmentPolicy.isTranslucentSheetPicker(effectiveActivity) &&
            !AttachmentPolicy.isTranslucentPreviewPicker(effectiveActivity)
        ) {
            pickerSheetWindowId = effectiveWindowId
        }
        return soleOk
    }

    private fun resolveTranslucentPickerWindowLocked(
        nowMs: Long,
        visibleWindows: List<VisibleWindowMeta>,
        activity: String,
    ): VisibleWindowMeta? {
        val pinned = pickerSession ?: return null
        if (nowMs !in (pickerDeadline - 60_000L)..pickerDeadline) return null
        if (!AttachmentPolicy.isTranslucentSheetPicker(activity)) return null
        if (pinned.windowId <= 0 || pinned.role != ContactVerificationRole.CUSTOMER ||
            pinned.cloneSlot != "primary" || pinned.androidUserId != 0
        ) return null
        if (inAppAccountSwitched || currentSource != WeChatWindowSource.PRIMARY_VERIFIED) return null
        val boundId = config.boundWechatId.trim()
        if (boundId.isBlank() || verifiedPrimaryWechatId != boundId || !isMeTabProofWithinConfigTtlLocked(nowMs)) return null
        val isPreview = AttachmentPolicy.isTranslucentPreviewPicker(activity)
        if (visibleWindows.size !in (if (isPreview) 2..3 else 2..2)) return null
        if (visibleWindows.any { w ->
                !isWindowWeChatSignal(w) ||
                    !w.rootReadable ||
                    isWindowCloneSignal(w) ||
                    w.osWindowUserMatchPrimary == false ||
                    WeChatInAppAccountDetector.hasCloneTitleMarker(w.windowTitle)
            }
        ) return null
        val focused = visibleWindows.singleOrNull { it.windowId > 0 && it.windowId != pinned.windowId && it.isFocused }
            ?: return null
        val others = visibleWindows.filter { it.windowId != focused.windowId }
        val allowedBackdrop = buildSet {
            add(pinned.windowId)
            if (isPreview && pickerSheetWindowId > 0) add(pickerSheetWindowId)
        }
        if (others.any { it.isFocused || it.windowId !in allowedBackdrop }) return null
        if (!isPreview && others.none { it.windowId == pinned.windowId }) return null
        return focused
    }

    internal fun isTranslucentAttachmentPicker(
        owner: VerifiedContactSession,
        windowId: Int,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): Boolean = synchronized(lock) {
        val now = resolveWallNow(nowMs)
        isAttachmentPicker(owner, windowId, now) && AttachmentPolicy.isTranslucentSheetPicker(currentActivity)
    }

    internal fun isKnownAttachmentPickerBackdrop(
        owner: VerifiedContactSession,
        windowId: Int,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): Boolean = synchronized(lock) {
        val now = resolveWallNow(nowMs)
        if (windowId == owner.windowId) return@synchronized true
        pickerSession == owner &&
            now in (pickerDeadline - 60_000L)..pickerDeadline &&
            AttachmentPolicy.isTranslucentPreviewPicker(currentActivity) &&
            pickerSheetWindowId > 0 &&
            windowId == pickerSheetWindowId
    }

    private fun pickerContactLocked(now: Long): VerifiedContactSession? {
        val pinned = pickerSession ?: return null
        if (now !in (pickerDeadline - 60_000L)..pickerDeadline || currentPkg != WECHAT_PACKAGE ||
            pendingVerificationFlow != null ||
            !AttachmentPolicy.isPicker(currentActivity)) return null
        val live = hasValidContactVerificationLocked(now, currentWindowId)
        return live?.takeIf { AttachmentPolicy.sameTarget(pinned, it, picker = true) }
    }

    internal fun isAttachmentPicker(
        owner: VerifiedContactSession,
        windowId: Int,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): Boolean = synchronized(lock) {
        val now = resolveWallNow(nowMs)
        currentWindowId == windowId && pickerSession == owner && pickerContactLocked(now) != null
    }

    internal fun currentActivityNameForDiag(): String = synchronized(lock) {
        currentActivity.substringAfterLast('.')
    }

    internal fun attachmentContact(nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS): VerifiedContactSession? = synchronized(lock) {
        val now = resolveWallNow(nowMs)
        pickerContactLocked(now) ?: activeVerifiedContactForWindowLocked(now, currentWindowId, lastObservedNodes)
    }

    internal fun allowAttachmentTap(
        owner: VerifiedContactSession,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): Boolean = checkActionLocked(
        JSONObject().put("type", "tap").put("require_verified_stable_contact", true)
            .put("expected_stable_contact_id", owner.stableContactId),
        nowMs,
        owner,
    ).allowed

    private fun checkActionLocked(action: JSONObject, nowMs: Long, picker: VerifiedContactSession?): GuardDecision = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        val requestedSlot = action.optString("clone_slot", "").trim().lowercase()
        if (requestedSlot == WeChatSlot.CLONE.wire) {
            return GuardDecision(
                allowed = false,
                errorCode = "CLONE_CONTROL_FORBIDDEN",
                reasonZh = "分身 B 仅由经理操作，禁止 TouchLink 启动或操控经理分身",
                source = currentSource,
                activeCloneSlot = if (currentSource == WeChatWindowSource.CLONE_B) "clone" else currentSource.wire,
            )
        }

        expirePendingConsentOnGuardCheckLocked(nowMs)
        suspendedDecisionLocked(nowMs)?.let { return it }
        continuityActiveBlockDecisionLocked()?.let { return it }
        val kind = classifyActionKind(action)
        if (kind == WeChatActionKind.SAFE_READONLY) {
            return GuardDecision(allowed = true, source = currentSource)
        }

        if (inAppAccountSwitched) {
            return GuardDecision(
                allowed = false,
                errorCode = "IN_APP_ACCOUNT_SWITCHED",
                reasonZh = "检测到当前微信应用内已切换为非绑定客服账号（$switchedObservedWechatId），已在手机本地阻断切换、点击与发信",
                source = currentSource,
                activeCloneSlot = WeChatSlot.UNKNOWN.wire,
                observedWechatId = switchedObservedWechatId,
            )
        }

        if (currentSource == WeChatWindowSource.CLONE_B) {
            val typing = isManagerTypingInCloneLocked(nowMs)
            return GuardDecision(
                allowed = false,
                errorCode = if (typing) "MANAGER_CLONE_INPUT_ACTIVE" else "CLONE_WINDOW_FORBIDDEN",
                reasonZh = if (typing) {
                    "检测到经理正在分身微信 B 输入中，已拒绝切走、点击或代发"
                } else {
                    "当前前台为分身微信 B（仅由经理操作），已拒绝切走、点击或代发"
                },
                source = WeChatWindowSource.CLONE_B,
                activeCloneSlot = WeChatSlot.CLONE.wire,
            )
        }

        if (currentSource == WeChatWindowSource.UNKNOWN ||
            (currentSource == WeChatWindowSource.NON_WECHAT && WeChatInAppAccountDetector.isWeChatPackage(currentPkg))
        ) {
            val typing = isManagerTypingInUnknownLocked(nowMs)
            return GuardDecision(
                allowed = false,
                errorCode = if (typing) "MANAGER_INPUT_SOURCE_UNKNOWN" else "WECHAT_SOURCE_UNKNOWN",
                reasonZh = if (typing) {
                    "当前微信窗口正在输入且来源未知（无法排除经理分身 B），已拒绝切走、点击或代发"
                } else if (WeChatInAppAccountDetector.isWeChatPackage(currentPkg)) {
                    "当前微信窗口仅见同包名或缺少主微信 A 来源证明，无法确认来源，已在手机本地阻断切换、点击与代发"
                } else {
                    "当前窗口处于待证失败、超时或取消后的未知状态，尚未重新观察到正常可信窗口，已在本地阻断切换、点击与代发"
                },
                source = WeChatWindowSource.UNKNOWN,
                activeCloneSlot = WeChatSlot.UNKNOWN.wire,
            )
        }

        if (currentSource == WeChatWindowSource.DUAL_APP_CHOOSER) {
            val selector = action.optJSONObject("selector")
            val selText = listOf(
                selector?.optString("text", "").orEmpty(),
                selector?.optString("text_contains", "").orEmpty(),
                selector?.optString("desc", "").orEmpty(),
            ).joinToString(" ")
            if (WeChatInAppAccountDetector.hasCloneTitleMarker(selText)) {
                return GuardDecision(
                    allowed = false,
                    errorCode = "CLONE_CONTROL_FORBIDDEN",
                    reasonZh = "检测到分身选择弹窗，禁止点击「分身/双开」微信",
                    source = WeChatWindowSource.DUAL_APP_CHOOSER,
                    activeCloneSlot = WeChatSlot.UNKNOWN.wire,
                )
            }
            if (kind == WeChatActionKind.INPUT_OR_SEND) {
                return GuardDecision(
                    allowed = false,
                    errorCode = "DUAL_APP_CHOOSER_ACTIVE",
                    reasonZh = "当前处于系统应用分身选择器，禁止输入或代发",
                    source = WeChatWindowSource.DUAL_APP_CHOOSER,
                    activeCloneSlot = WeChatSlot.UNKNOWN.wire,
                )
            }
        }

        if (WeChatInAppAccountDetector.isWeChatPackage(currentPkg)) {
            val targetName = extractTargetContactName(action)
            if (targetName.isNotEmpty()) {
                val dup = WeChatInAppAccountDetector.detectDuplicateContacts(lastObservedNodes, targetName)
                if (dup.ambiguous) {
                    return GuardDecision(
                        allowed = false,
                        errorCode = dup.errorCode,
                        reasonZh = dup.reasonZh,
                        source = currentSource,
                        activeCloneSlot = if (currentSource == WeChatWindowSource.PRIMARY_VERIFIED) "primary" else "unknown",
                    )
                }
            }
            val expectedStableId = action.optString("expected_stable_contact_id", "").trim()
            val requireVerifiedStable = action.optBoolean("require_verified_stable_contact", false) || expectedStableId.isNotEmpty()
            if (requireVerifiedStable) {
                if (kind == WeChatActionKind.INPUT_OR_SEND ||
                    (kind == WeChatActionKind.CLICK_OR_GESTURE && isVerifiedSendTapAction(action, requireVerifiedStable))
                ) {
                    val activeContact = activeVerifiedContactForWindowLocked(nowMs, currentWindowId, lastObservedNodes)
                        ?: picker?.let { owner -> pickerContactLocked(nowMs)?.takeIf { AttachmentPolicy.sameTarget(owner, it, picker = true) } }
                    if (activeContact == null) {
                        return GuardDecision(
                            allowed = false,
                            errorCode = "STABLE_CONTACT_UNVERIFIED",
                            reasonZh = "发送前未核对当前私聊联系人微信号，未知状态已阻断发出",
                            source = currentSource,
                            activeCloneSlot = if (currentSource == WeChatWindowSource.PRIMARY_VERIFIED) "primary" else "unknown",
                        )
                    }
                    if (expectedStableId.isNotEmpty() && activeContact.stableContactId != expectedStableId) {
                        return GuardDecision(
                            allowed = false,
                            errorCode = "STABLE_CONTACT_MISMATCH",
                            reasonZh = "当前已核验联系人(${activeContact.stableContactId})与目标($expectedStableId)不一致，已阻断发出",
                            source = currentSource,
                            activeCloneSlot = if (currentSource == WeChatWindowSource.PRIMARY_VERIFIED) "primary" else "unknown",
                        )
                    }
                } else if (kind == WeChatActionKind.CLICK_OR_GESTURE && expectedStableId.isNotEmpty()) {
                    val sr = WeChatInAppAccountDetector.detectSearchResultForWechatId(lastObservedNodes, expectedStableId)
                    if (sr.ambiguous) {
                        return GuardDecision(
                            allowed = false,
                            errorCode = "AMBIGUOUS_CONTACT_NAME",
                            reasonZh = "搜索结果中存在多个匹配微信号 $expectedStableId 的条目，已阻断点击",
                            source = currentSource,
                            activeCloneSlot = if (currentSource == WeChatWindowSource.PRIMARY_VERIFIED) "primary" else "unknown",
                        )
                    }
                    if (sr.mismatchWechatId.isNotEmpty() && sr.matchedWechatId.isEmpty()) {
                        return GuardDecision(
                            allowed = false,
                            errorCode = "STABLE_CONTACT_MISMATCH",
                            reasonZh = "搜索结果微信号(${sr.mismatchWechatId})与目标($expectedStableId)不符，已阻断点击",
                            source = currentSource,
                            activeCloneSlot = if (currentSource == WeChatWindowSource.PRIMARY_VERIFIED) "primary" else "unknown",
                        )
                    }
                }
            }
        }

        return GuardDecision(
            allowed = true,
            source = currentSource,
            activeCloneSlot = if (currentSource == WeChatWindowSource.PRIMARY_VERIFIED) "primary" else "",
        )
    }

    fun startContactVerificationFlow(
        role: ContactVerificationRole,
        targetDisplayName: String = "",
        pairingCode: String = "",
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
        expectedStableContactId: String = "",
    ): ContactVerificationResult = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        val boundId = config.boundWechatId.trim()
        if (boundId.isEmpty()) {
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "WECHAT_ID_UNCONFIGURED",
                reasonZh = "未配置绑定主微信客服微信号，请先填写并绑定客服微信号后再核验联系人",
            )
        }
        val snap = config.toBindingSnapshot()
        snap.validationError()?.let { (errCode, errReason) ->
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = errCode,
                reasonZh = errReason,
            )
        }
        val cleanTarget = targetDisplayName.trim()
        val cleanCode = if (role == ContactVerificationRole.MANAGER) pairingCode.trim().uppercase() else ""
        val cleanExpectedContactId = expectedStableContactId.trim()
        pendingVerificationFlowExpired = false
        pendingOcrConsentSnapshot = null
        invalidateContinuityVerificationLocked()
        contactVerificationEpoch++
        clearContactVerificationLocked()
        if (cleanExpectedContactId.isNotEmpty() && !WeChatInAppAccountDetector.isValidFullWechatId(cleanExpectedContactId)) {
            pendingVerificationFlow = null
            val roleLabel = if (role == ContactVerificationRole.MANAGER) "经理" else "客户"
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "CONTACT_WECHAT_ID_INVALID",
                reasonZh = "指定的${roleLabel}微信号格式无效，请输入完整微信号或留空由私聊与资料页核验",
            )
        }
        if (cleanExpectedContactId.isNotEmpty() && cleanExpectedContactId == boundId) {
            pendingVerificationFlow = null
            val roleLabel = if (role == ContactVerificationRole.MANAGER) "经理" else "客户"
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "CONTACT_IS_SELF_ACCOUNT",
                reasonZh = "不可将客服自身微信号作为${roleLabel}核验目标",
            )
        }
        val flowId = "vf_${nowMs}_${++verificationFlowSeq}_${role.wire}"
        pendingVerificationFlow = PendingVerificationFlow(
            flowId = flowId,
            role = role,
            targetDisplayName = cleanTarget,
            pairingCode = cleanCode,
            primaryWechatId = if (hasFreshMeTabProofLocked(nowMs, currentWindowId)) verifiedPrimaryWechatId else "",
            windowId = currentWindowId,
            startedAtMs = nowMs,
            expectedStableContactId = cleanExpectedContactId,
            subscriptionId = snap.cleanSubscriptionId,
            bindingVersion = snap.validBindingVersion,
            managedProfileActive = snap.managedProfileActive,
        )
        if (!hasFreshMeTabProofLocked(nowMs, currentWindowId) || currentSource != WeChatWindowSource.PRIMARY_VERIFIED) {
            return ContactVerificationResult(
                ok = false,
                step = "need_primary_me_tab",
                errorCode = "WECHAT_PRIMARY_UNVERIFIED",
                reasonZh = "已启动${if (role == ContactVerificationRole.MANAGER) "经理" else "客户"}核验：请先在主微信(u0)打开右下角「我」页核验主微信号",
            )
        }
        return ContactVerificationResult(
            ok = false,
            step = "need_private_chat",
            reasonZh = "主微信(u0)已核验(${verifiedPrimaryWechatId})，请打开目标单人私聊窗口",
        )
    }

    fun hasPendingContactVerification(): Boolean = synchronized(lock) {
        pendingVerificationFlow != null
    }

    fun hasActiveContinuityVerification(): Boolean = synchronized(lock) {
        activeContinuityVerification != null
    }

    internal fun currentContinuityVerificationSessionInfo(): ContinuityVerificationSessionInfo? = synchronized(lock) {
        activeContinuityVerification?.let {
            ContinuityVerificationSessionInfo(
                flowId = it.flowId,
                epoch = it.epoch,
                projectionSessionId = it.projectionSessionId,
                role = ContactVerificationRole.CUSTOMER,
                subscriptionId = it.bindingSnapshot.cleanSubscriptionId,
                bindingVersion = it.bindingSnapshot.validBindingVersion,
                stage = it.proof.currentStage(),
                startedAtMs = it.startedAtMs,
                ttlMs = it.ttlMs,
            )
        }
    }

    internal fun beginContinuityContactVerification(
        projectionSessionId: String,
        startedAtMs: Long,
        ttlMs: Long = ContinuitySessionConfig.DEFAULT_TTL_MS,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
        expectedFlowId: String? = null,
        expectedEpoch: Long? = null,
    ): ContinuityBeginOutcome = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        val cleanProjId = projectionSessionId.trim()
        if (cleanProjId.isEmpty()) {
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = "PROJECTION_SESSION_ID_REQUIRED",
                reasonZh = "缺少有效的单应用屏幕共享会话标识",
            )
        }
        val flow = pendingVerificationFlow ?: pendingFlowBlockedResultLocked().let { blocked ->
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = blocked.errorCode,
                reasonZh = blocked.reasonZh,
            )
        }
        if (isPendingVerificationFlowExpiredLocked(flow, nowMs)) {
            val expired = markPendingFlowExpiredLocked()
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = expired.errorCode,
                reasonZh = expired.reasonZh,
            )
        }
        val cleanExpectedFlowId = expectedFlowId?.trim().orEmpty()
        if ((cleanExpectedFlowId.isNotEmpty() && cleanExpectedFlowId != flow.flowId) ||
            (expectedEpoch != null && expectedEpoch >= 0L && expectedEpoch != contactVerificationEpoch)
        ) {
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = "CONTACT_VERIFICATION_SUPERSEDED",
                reasonZh = "核验流程或代际已更新，无法绑定过时会话",
            )
        }
        if (flow.role != ContactVerificationRole.CUSTOMER) {
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = "CONTINUITY_CUSTOMER_ONLY",
                reasonZh = "连续核验仅限客户角色，经理请使用原配对核验流程",
            )
        }
        val targetStableId = flow.expectedStableContactId.trim()
        if (targetStableId.isEmpty()) {
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = "TARGET_STABLE_ID_REQUIRED",
                reasonZh = "连续核验必须明确指定客户目标微信号",
            )
        }
        if (!WeChatInAppAccountDetector.isValidFullWechatId(targetStableId)) {
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = "CONTACT_WECHAT_ID_INVALID",
                reasonZh = "指定的客户目标微信号格式无效，已阻断发起连续核验",
            )
        }
        val boundId = config.boundWechatId.trim()
        if (boundId.isEmpty()) {
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = "WECHAT_ID_UNCONFIGURED",
                reasonZh = "未配置受管主微信客服微信号，无法发起连续核验",
            )
        }
        if (targetStableId == boundId) {
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = "CONTACT_IS_SELF_ACCOUNT",
                reasonZh = "不可将客服自身微信号作为客户核验目标",
            )
        }
        if (!config.managedProfileActive) {
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = "MANAGED_PROFILE_REQUIRED",
                reasonZh = "连续核验仅限已配置的托管主微信账号",
            )
        }
        if (config.normalizedCsSlot() != WeChatSlot.PRIMARY.wire) {
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = "PRIMARY_SLOT_REQUIRED",
                reasonZh = "连续核验仅允许托管主微信(u0)，禁止在分身槽位发起",
            )
        }
        val cfgSnap = config.toBindingSnapshot()
        cfgSnap.validationError()?.let { (errCode, errReason) ->
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = errCode,
                reasonZh = errReason,
            )
        }
        val flowSnap = WeChatBindingSnapshot(
            subscriptionId = flow.subscriptionId.trim(),
            bindingVersion = flow.bindingVersion?.takeIf { it > 0 },
            managedProfileActive = flow.managedProfileActive,
        )
        if (!flowSnap.matches(cfgSnap)) {
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            clearContactVerificationLocked()
            pendingVerificationFlow = null
            pendingVerificationFlowExpired = false
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = "BINDING_VERSION_CHANGED",
                reasonZh = "发起核验后实例绑定或受管主号配置已变更，请重新发起核验",
            )
        }
        if (inAppAccountSwitched) {
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = "IN_APP_ACCOUNT_SWITCHED",
                reasonZh = "检测到当前主微信应用内已切换账号，已阻断发起连续核验",
            )
        }
        if (currentSource == WeChatWindowSource.CLONE_B) {
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = "CLONE_WINDOW_FORBIDDEN",
                reasonZh = "当前前台为分身微信(u999)，禁止发起客服连续核验",
            )
        }
        if (currentSource == WeChatWindowSource.DUAL_APP_CHOOSER) {
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = "DUAL_APP_CHOOSER_ACTIVE",
                reasonZh = "当前处于系统双开选择器，禁止发起连续核验",
            )
        }
        if (activeContinuityVerification != null) {
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = "CONTINUITY_VERIFICATION_ACTIVE",
                reasonZh = "已有连续核验会话正在进行，请先完成或取消当前会话",
            )
        }

        clearContactVerificationLocked()
        pendingOcrConsentSnapshot = null
        val boundedTtlMs = ttlMs.coerceIn(ContinuitySessionConfig.MIN_TTL_MS, ContinuitySessionConfig.MAX_TTL_MS)
        val sessionEpoch = contactVerificationEpoch
        val proofConfig = ContinuitySessionConfig(
            flowId = flow.flowId,
            role = ContactVerificationRole.CUSTOMER,
            epoch = sessionEpoch,
            boundPrimaryWechatId = boundId,
            bindingSnapshot = cfgSnap,
            projectionSessionId = cleanProjId,
            startedAtMs = startedAtMs,
            ttlMs = boundedTtlMs,
            expectedTargetName = flow.targetDisplayName.trim(),
            pairingCode = "",
            expectedStableContactId = targetStableId,
        )
        val proof = WeChatProjectionContinuityProof(proofConfig)
        if (proof.currentStage() == ContinuityProofStage.INVALIDATED) {
            return@synchronized ContinuityBeginOutcome(
                ok = false,
                errorCode = proof.lastErrorCode().ifBlank { "INVALID_SESSION_CONFIG" },
                reasonZh = "连续核验会话初始化失败，请确认主微信与目标配置",
            )
        }
        activeContinuityVerification = ActiveContinuityVerification(
            flowId = flow.flowId,
            epoch = sessionEpoch,
            projectionSessionId = cleanProjId,
            boundPrimaryWechatId = boundId,
            bindingSnapshot = cfgSnap,
            expectedStableContactId = targetStableId,
            expectedTargetName = flow.targetDisplayName.trim(),
            proof = proof,
            startedAtMs = startedAtMs,
            ttlMs = boundedTtlMs,
        )
        ContinuityBeginOutcome(
            ok = true,
            reasonZh = continuityStageHintZh(proof.currentStage()),
            session = ContinuityVerificationSessionInfo(
                flowId = flow.flowId,
                epoch = sessionEpoch,
                projectionSessionId = cleanProjId,
                role = ContactVerificationRole.CUSTOMER,
                subscriptionId = cfgSnap.cleanSubscriptionId,
                bindingVersion = cfgSnap.validBindingVersion,
                stage = proof.currentStage(),
                startedAtMs = startedAtMs,
                ttlMs = boundedTtlMs,
            ),
        )
    }

    internal fun stepContinuityContactVerification(
        env: ContinuityEnvironmentSnapshot,
        ocrBlocks: List<OcrLineBlock>,
        nowMs: Long = System.currentTimeMillis(),
    ): ContinuityStepResult = synchronized(lock) {
        val active = activeContinuityVerification ?: return@synchronized run {
            val code = if (pendingVerificationFlowExpired) "CONTACT_SESSION_EXPIRED" else "CONTINUITY_NOT_STARTED"
            val msg = if (pendingVerificationFlowExpired) {
                "联系人连续核验流程已过期，请重新发起核验"
            } else {
                "连续核验会话尚未启动或已结束，请重新发起核验"
            }
            ContinuityStepResult(
                ok = false,
                stage = ContinuityProofStage.INVALIDATED,
                errorCode = code,
                reasonZh = msg,
                terminal = true,
                verificationResult = ContactVerificationResult(
                    ok = false,
                    step = "blocked",
                    errorCode = code,
                    reasonZh = msg,
                ),
            )
        }

        // Drop late deliveries from an older flow/epoch/projection BEFORE calling active.proof.step,
        // so stale async frames never mutate or invalidate the currently active continuity session.
        if (env.flowId != active.flowId ||
            env.epoch != active.epoch ||
            env.scopeSignals.projectionSessionId != active.projectionSessionId
        ) {
            return@synchronized ContinuityStepResult(
                ok = false,
                stage = active.proof.currentStage(),
                errorCode = "CONTACT_VERIFICATION_SUPERSEDED",
                reasonZh = "丢弃旧连续核验会话的迟到采集结果，当前核验不受影响",
                terminal = false,
                verified = false,
                flowId = active.flowId,
                epoch = active.epoch,
                projectionSessionId = active.projectionSessionId,
                anchorCount = 0,
                matchedReturnAnchorCount = 0,
                verificationResult = null,
            )
        }

        val flow = pendingVerificationFlow
        if (flow == null || flow.flowId != active.flowId || contactVerificationEpoch != active.epoch) {
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            val msg = "核验流程或代际已变更，已中止旧连续核验会话"
            return@synchronized ContinuityStepResult(
                ok = false,
                stage = ContinuityProofStage.INVALIDATED,
                errorCode = "CONTINUITY_SESSION_SUPERSEDED",
                reasonZh = msg,
                terminal = true,
                flowId = active.flowId,
                epoch = active.epoch,
                projectionSessionId = active.projectionSessionId,
                verificationResult = ContactVerificationResult(
                    ok = false,
                    step = "blocked",
                    errorCode = "CONTINUITY_SESSION_SUPERSEDED",
                    reasonZh = msg,
                ),
            )
        }
        if (isPendingVerificationFlowExpiredLocked(flow, nowMs)) {
            val expired = markPendingFlowExpiredLocked()
            return@synchronized ContinuityStepResult(
                ok = false,
                stage = ContinuityProofStage.INVALIDATED,
                errorCode = expired.errorCode,
                reasonZh = expired.reasonZh,
                terminal = true,
                flowId = active.flowId,
                epoch = active.epoch,
                projectionSessionId = active.projectionSessionId,
                verificationResult = expired,
            )
        }
        val cfgSnap = config.toBindingSnapshot()
        val boundId = config.boundWechatId.trim()
        val flowSnap = WeChatBindingSnapshot(
            subscriptionId = flow.subscriptionId.trim(),
            bindingVersion = flow.bindingVersion?.takeIf { it > 0 },
            managedProfileActive = flow.managedProfileActive,
        )
        if (!config.managedProfileActive ||
            config.normalizedCsSlot() != WeChatSlot.PRIMARY.wire ||
            boundId != active.boundPrimaryWechatId ||
            cfgSnap.validationError() != null ||
            !active.bindingSnapshot.matches(cfgSnap) ||
            !flowSnap.matches(cfgSnap) ||
            flow.role != ContactVerificationRole.CUSTOMER ||
            flow.expectedStableContactId.trim() != active.expectedStableContactId
        ) {
            val errCode = if (!config.managedProfileActive) {
                "MANAGED_PROFILE_REQUIRED"
            } else if (boundId != active.boundPrimaryWechatId) {
                "WECHAT_ACCOUNT_CHANGED"
            } else {
                "BINDING_VERSION_CHANGED"
            }
            val msg = "连续核验期间主微信、目标或实例绑定已变更，已中止核验"
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            clearContactVerificationLocked()
            return@synchronized ContinuityStepResult(
                ok = false,
                stage = ContinuityProofStage.INVALIDATED,
                errorCode = errCode,
                reasonZh = msg,
                terminal = true,
                flowId = active.flowId,
                epoch = active.epoch,
                projectionSessionId = active.projectionSessionId,
                verificationResult = ContactVerificationResult(
                    ok = false,
                    step = "blocked",
                    errorCode = errCode,
                    reasonZh = msg,
                ),
            )
        }
        if (inAppAccountSwitched ||
            currentSource == WeChatWindowSource.CLONE_B ||
            currentSource == WeChatWindowSource.DUAL_APP_CHOOSER
        ) {
            val errCode = when {
                inAppAccountSwitched -> "IN_APP_ACCOUNT_SWITCHED"
                currentSource == WeChatWindowSource.CLONE_B -> "CLONE_WINDOW_FORBIDDEN"
                else -> "DUAL_APP_CHOOSER_ACTIVE"
            }
            val msg = "检测到切号、分身或双开选择器状态异常，已立即中止连续核验"
            invalidateContinuityVerificationLocked(bumpEpoch = true)

            return@synchronized ContinuityStepResult(
                ok = false,
                stage = ContinuityProofStage.INVALIDATED,
                errorCode = errCode,
                reasonZh = msg,
                terminal = true,
                flowId = active.flowId,
                epoch = active.epoch,
                projectionSessionId = active.projectionSessionId,
                verificationResult = ContactVerificationResult(
                    ok = false,
                    step = "blocked",
                    errorCode = errCode,
                    reasonZh = msg,
                ),
            )
        }

        val stageBeforeStep = active.proof.currentStage()
        val outcome = active.proof.step(env, ocrBlocks)
        if (outcome.stage == ContinuityProofStage.INVALIDATED) {
            val errCode = outcome.errorCode.ifBlank { "SESSION_INVALIDATED" }
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            if (errCode == "IN_APP_ACCOUNT_SWITCH_UI" || errCode == "IN_APP_ACCOUNT_SWITCHED") {
                inAppAccountSwitched = true
                clearPrimaryVerificationLocked()
                clearPermanentVerificationVaultLocked()
            } else if (errCode == "CLONE_WINDOW_FORBIDDEN" || errCode == "CLONE_OR_CHOOSER_FORBIDDEN") {
                clearPrimaryVerificationLocked()
            } else if (errCode == "SESSION_EXPIRED") {
                pendingVerificationFlow = null
                pendingVerificationFlowExpired = true
                clearContactVerificationLocked()
            } else {
                clearContactVerificationLocked()
            }
            val msg = continuityFailureReasonZh(errCode)
            return@synchronized ContinuityStepResult(
                ok = false,
                stage = ContinuityProofStage.INVALIDATED,
                errorCode = errCode,
                reasonZh = msg,
                terminal = true,
                flowId = active.flowId,
                epoch = active.epoch,
                projectionSessionId = active.projectionSessionId,
                anchorCount = outcome.anchorCount,
                matchedReturnAnchorCount = outcome.matchedReturnAnchorCount,
                verificationResult = ContactVerificationResult(
                    ok = false,
                    step = "blocked",
                    errorCode = errCode,
                    reasonZh = msg,
                ),
                diagnosticDetail = outcome.diagnosticDetail,
            )
        }

        if (!outcome.verified || outcome.stage != ContinuityProofStage.VERIFIED) {
            // Mirror a freshly passed continuity Me-tab OCR proof (which already passed strict
            // single-app scope, focus, clone, and environment validation) onto the guard's primary
            // verification state so observation/reconcile and post-consent checks share the proof.
            if (
                stageBeforeStep == ContinuityProofStage.NEED_PRIMARY_ME_TAB &&
                outcome.ok &&
                outcome.stage == ContinuityProofStage.NEED_PRIVATE_CHAT
            ) {
                val proofWinId = when {
                    env.reportedWindowId > 0 -> env.reportedWindowId
                    else -> env.visibleWindows.singleOrNull()?.windowId ?: 0
                }
                inAppAccountSwitched = false
                switchedObservedWechatId = ""
                currentPkg = env.observedPkg.ifBlank { WECHAT_PACKAGE }
                if (proofWinId > 0) currentWindowId = proofWinId
                verifiedPrimaryWindowId = proofWinId
                verifiedPrimaryWechatId = config.boundWechatId.trim()
                verifiedPrimaryAtMs = nowMs
                verifiedPrimaryByOcr = true
                currentSource = WeChatWindowSource.PRIMARY_VERIFIED
            }
            val msg = if (outcome.ok) {
                continuityStageHintZh(outcome.stage)
            } else {
                continuityRetryReasonZh(outcome.errorCode, outcome.stage)
            }
            return@synchronized ContinuityStepResult(
                ok = outcome.ok,
                stage = outcome.stage,
                errorCode = outcome.errorCode,
                reasonZh = msg,
                terminal = false,
                verified = false,
                flowId = active.flowId,
                epoch = active.epoch,
                projectionSessionId = active.projectionSessionId,
                anchorCount = outcome.anchorCount,
                matchedReturnAnchorCount = outcome.matchedReturnAnchorCount,
                diagnosticDetail = outcome.diagnosticDetail,
            )
        }

        val receipt = outcome.receipt
        if (receipt == null ||
            receipt.flowId != active.flowId ||
            receipt.epoch != active.epoch ||
            receipt.projectionSessionId != active.projectionSessionId ||
            receipt.role != ContactVerificationRole.CUSTOMER ||
            receipt.stableContactId.isBlank() ||
            receipt.stableContactId != active.expectedStableContactId ||
            receipt.stableContactId == active.boundPrimaryWechatId
        ) {
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            clearContactVerificationLocked()
            val msg = "连续核验完成回执上下文不匹配，已拒绝上报"
            return@synchronized ContinuityStepResult(
                ok = false,
                stage = ContinuityProofStage.INVALIDATED,
                errorCode = "CONTINUITY_RECEIPT_INVALID",
                reasonZh = msg,
                terminal = true,
                flowId = active.flowId,
                epoch = active.epoch,
                projectionSessionId = active.projectionSessionId,
                verificationResult = ContactVerificationResult(
                    ok = false,
                    step = "blocked",
                    errorCode = "CONTINUITY_RECEIPT_INVALID",
                    reasonZh = msg,
                ),
            )
        }

        // All 6 continuity steps passed cleanly with unbroken primary MeTab + single-app scope + return chat match.
        inAppAccountSwitched = false
        switchedObservedWechatId = ""
        currentPkg = WECHAT_PACKAGE
        if (receipt.chatWindowId > 0) {
            currentWindowId = receipt.chatWindowId
        }
        verifiedPrimaryWindowId = receipt.chatWindowId
        verifiedPrimaryWechatId = active.boundPrimaryWechatId
        verifiedPrimaryAtMs = nowMs
        verifiedPrimaryByOcr = true
        currentSource = WeChatWindowSource.PRIMARY_VERIFIED
        activeContinuityVerification = null

        val verifiedRes = recordVerifiedContactSessionLocked(
            flow = flow,
            flowSnap = cfgSnap,
            observedPrimaryWechatId = active.boundPrimaryWechatId,
            stableContactId = receipt.stableContactId,
            displayTitle = receipt.contactDisplayName,
            profileDisplayTitle = receipt.contactProfileTitle,
            profileNickname = receipt.contactProfileNickname,
            inboundConfirmed = receipt.inboundConfirmed,
            observedPairingCode = "",
            windowId = receipt.chatWindowId,
            nowMs = nowMs,
            sourceProof = receipt.sourceProof,
            captureConsentMode = receipt.captureConsentMode,
            reasonZh = "已完成主微信(u0)六步连续核验，正在等待服务端回执确认",
        )
        ContinuityStepResult(
            ok = true,
            stage = ContinuityProofStage.VERIFIED,
            reasonZh = verifiedRes.reasonZh,
            terminal = true,
            verified = true,
            flowId = active.flowId,
            epoch = active.epoch,
            projectionSessionId = active.projectionSessionId,
            anchorCount = outcome.anchorCount,
            matchedReturnAnchorCount = outcome.matchedReturnAnchorCount,
            verificationResult = verifiedRes,
        )
    }

    internal fun invalidateOnConfirmedForegroundLeave(
        reasonCode: String,
        reasonZh: String,
    ): ContactVerificationResult? = synchronized(lock) {
        val hasContinuity = activeContinuityVerification != null
        val hadPrimaryProof = verifiedPrimaryWechatId.isNotBlank() ||
            currentSource == WeChatWindowSource.PRIMARY_VERIFIED
        if (!hasContinuity && !hadPrimaryProof) {
            supersedeUnstartedPendingEpoch()
            return@synchronized null
        }
        val cleanCode = reasonCode.ifBlank { "NOT_IN_WECHAT" }
        val cleanMsg = WeChatPrivacySanitizer.redactStrictWeChatMessage(
            reasonZh.ifBlank { "已离开主微信前台，单应用核验已释放，请回主微信重新点「核验」" }
        )
        if (hasContinuity) {
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            clearContactVerificationLocked()
        } else if (verifiedContactSession != null && pendingVerificationFlow == null) {
            supersedeUnstartedPendingEpoch()
            return@synchronized null
        } else {
            clearPrimaryVerificationLocked()
            supersedeUnstartedPendingEpoch()
        }
        if (cleanCode == "NOT_IN_WECHAT") {
            currentPkg = ""
            currentActivity = ""
            currentWindowId = -1
            currentSource = WeChatWindowSource.NON_WECHAT
            lastObservedNodes = emptyList()
        } else if (cleanCode == "CLONE_WINDOW_FORBIDDEN") {
            currentSource = WeChatWindowSource.CLONE_B
            lastObservedNodes = emptyList()
        } else if (cleanCode == "DUAL_APP_CHOOSER_ACTIVE") {
            currentSource = WeChatWindowSource.DUAL_APP_CHOOSER
            lastObservedNodes = emptyList()
        }
        ContactVerificationResult(
            ok = false,
            step = "blocked",
            errorCode = cleanCode,
            reasonZh = cleanMsg,
        )
    }

    internal fun supersedeUnstartedPendingEpoch(
        expectedFlowId: String = "",
        expectedEpoch: Long = -1L,
    ) = synchronized(lock) {
        val flow = pendingVerificationFlow ?: return@synchronized
        if (activeContinuityVerification != null) return@synchronized
        if (verifiedContactSession != null) return@synchronized
        val cleanFlow = expectedFlowId.trim()
        if (cleanFlow.isNotEmpty() && flow.flowId != cleanFlow) return@synchronized
        if (expectedEpoch >= 0L && contactVerificationEpoch != expectedEpoch) return@synchronized
        contactVerificationEpoch++
    }

    internal fun cancelContinuityIfMatchesProjection(
        projectionSessionId: String,
        expectedFlowId: String = "",
        expectedEpoch: Long = -1L,
    ): Boolean = synchronized(lock) {
        val cur = activeContinuityVerification ?: return@synchronized false
        if (cur.projectionSessionId != projectionSessionId.trim()) return@synchronized false
        val cleanFlow = expectedFlowId.trim()
        if (cleanFlow.isNotEmpty() && cur.flowId != cleanFlow) return@synchronized false
        if (expectedEpoch >= 0L && cur.epoch != expectedEpoch) return@synchronized false
        invalidateContinuityVerificationLocked(bumpEpoch = true)
        clearContactVerificationLocked()
        true
    }

    internal fun cancelContinuityContactVerification(
        reasonCode: String = "CONTINUITY_CANCELLED",
        reasonZh: String = "已取消客户连续核验，请重新发起核验",
        clearPendingFlow: Boolean = false,
    ): ContactVerificationResult = synchronized(lock) {
        val cleanCode = reasonCode.ifBlank { "CONTINUITY_CANCELLED" }
        val cleanMsg = WeChatPrivacySanitizer.redactStrictWeChatMessage(reasonZh.ifBlank { "已取消客户连续核验，请重新发起核验" })
        invalidateContinuityVerificationLocked(bumpEpoch = true)
        clearContactVerificationLocked()
        if (clearPendingFlow) {
            pendingVerificationFlow = null
            pendingVerificationFlowExpired = false
        }
        ContactVerificationResult(
            ok = false,
            step = "blocked",
            errorCode = cleanCode,
            reasonZh = cleanMsg,
        )
    }

    fun currentPendingVerificationFlowId(): String = synchronized(lock) {
        pendingVerificationFlow?.flowId.orEmpty()
    }

    internal data class PendingVerificationFlowMeta(
        val flowId: String,
        val role: ContactVerificationRole,
        val expectedStableContactId: String,
        val expired: Boolean,
        val primaryWechatId: String = "",
        val hasChatAnchor: Boolean = false,
        val primaryProofLost: Boolean = false,
        val windowId: Int = -1,
    )

    internal fun currentPendingVerificationFlowMeta(
        nowMs: Long = System.currentTimeMillis(),
    ): PendingVerificationFlowMeta? = synchronized(lock) {
        val flow = pendingVerificationFlow ?: return@synchronized null
        PendingVerificationFlowMeta(
            flowId = flow.flowId,
            role = flow.role,
            expectedStableContactId = flow.expectedStableContactId.trim(),
            expired = isPendingVerificationFlowExpiredLocked(flow, nowMs),
            primaryWechatId = flow.primaryWechatId,
            hasChatAnchor = flow.chatAnchorTitle.isNotBlank() && flow.chatInboundConfirmed,
            primaryProofLost = flow.primaryProofLost,
            windowId = flow.windowId,
        )
    }

    fun currentContactVerificationEpoch(): Long = synchronized(lock) {
        contactVerificationEpoch
    }

    fun isPendingContactVerificationExpired(): Boolean = synchronized(lock) {
        pendingVerificationFlow == null && pendingVerificationFlowExpired
    }

    fun expirePendingContactVerificationIfNeeded(nowMs: Long = System.currentTimeMillis()): ContactVerificationResult? =
        synchronized(lock) {
            val flow = pendingVerificationFlow ?: return@synchronized pendingFlowBlockedResultLocked()
            if (isPendingVerificationFlowExpiredLocked(flow, nowMs)) {
                return@synchronized markPendingFlowExpiredLocked()
            }
            null
        }

    fun cancelContactVerificationFlow() = synchronized(lock) {
        pendingVerificationFlow = null
        pendingVerificationFlowExpired = false
        pendingOcrConsentSnapshot = null
        invalidateContinuityVerificationLocked()
        contactVerificationEpoch++
    }

    private fun pendingFlowBlockedResultLocked(): ContactVerificationResult =
        if (pendingVerificationFlowExpired) {
            ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "CONTACT_SESSION_EXPIRED",
                reasonZh = "联系人核验流程已过期，请返回灵指重新发起核验",
            )
        } else {
            ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "VERIFICATION_NOT_STARTED",
                reasonZh = "请先返回灵指发起联系人核验流程",
            )
        }

    private fun markPendingFlowExpiredLocked(): ContactVerificationResult {
        pendingVerificationFlow = null
        invalidateContinuityVerificationLocked()
        clearPrimaryVerificationLocked()
        pendingVerificationFlowExpired = true
        pendingOcrConsentSnapshot = null
        contactVerificationEpoch++
        return pendingFlowBlockedResultLocked()
    }

    fun isCurrentContactSession(localVerificationId: String): Boolean = synchronized(lock) {
        localVerificationId.isNotBlank() && verifiedContactSession?.verificationId == localVerificationId
    }

    fun getActiveVerifiedContact(nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS): VerifiedContactSession? = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        activeVerifiedContactForWindowLocked(nowMs, currentWindowId, lastObservedNodes)
    }

    fun getVerifiedContactForCustomer(
        customerName: String,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): VerifiedContactSession? = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        val active = activeVerifiedContactForWindowLocked(nowMs, currentWindowId, lastObservedNodes) ?: return null
        val matchTitle = WeChatInAppAccountDetector.titlesMatch(active.displayTitle, customerName) ||
            WeChatInAppAccountDetector.titlesMatch(active.chatWindowTitle, customerName) ||
            (active.profileNickname.isNotBlank() && WeChatInAppAccountDetector.titlesMatch(active.profileNickname, customerName))
        if (matchTitle) active else null
    }

    private fun isPendingVerificationFlowExpiredLocked(flow: PendingVerificationFlow, nowMs: Long): Boolean {
        return nowMs < flow.startedAtMs || (nowMs - flow.startedAtMs) > PENDING_CONTACT_VERIFICATION_FLOW_TTL_MS
    }

    private fun matchesPendingFlowForReuseLocked(
        existing: VerifiedContactSession,
        flow: PendingVerificationFlow,
        observedPrimaryWechatId: String,
    ): Boolean {
        if (existing.role != flow.role) return false
        if (existing.primaryWechatId != observedPrimaryWechatId) return false
        if (existing.serverVerificationId.isBlank()) return false
        if (flow.expectedStableContactId.isNotBlank() && existing.stableContactId != flow.expectedStableContactId) {
            return false
        }
        if (flow.targetDisplayName.isNotBlank() && !matchesSessionTitle(flow.targetDisplayName, existing)) {
            return false
        }
        if (flow.role == ContactVerificationRole.MANAGER &&
            flow.pairingCode.isNotBlank() &&
            existing.pairingCode != flow.pairingCode
        ) {
            return false
        }
        return existing.subscriptionId.trim() == flow.subscriptionId.trim() &&
            existing.bindingVersion == flow.bindingVersion &&
            existing.managedProfileActive == flow.managedProfileActive
    }

    fun stepContactVerification(input: WindowObservationInput): ContactVerificationResult = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val input = resolveInputLocked(input)
        val decision = onWindowObservation(input)
        continuityActiveBlockDecisionLocked()?.let { blocked ->
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = blocked.errorCode,
                reasonZh = "正在执行客户连续核验，已禁用旧单步无障碍核验",
            )
        }
        val flow = pendingVerificationFlow ?: return pendingFlowBlockedResultLocked()
        if (isPendingVerificationFlowExpiredLocked(flow, input.nowMs)) {
            return markPendingFlowExpiredLocked()
        }

        if (decision.source == WeChatWindowSource.CLONE_B || input.osWindowUserMatchPrimary == false || WeChatInAppAccountDetector.hasCloneTitleMarker(input.windowTitle)) {
            clearPrimaryVerificationLocked()
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "CLONE_WINDOW_FORBIDDEN",
                reasonZh = "检测到分身微信(u999)，严禁在分身界面核验联系人，已清空核验状态",
            )
        }
        if (decision.source == WeChatWindowSource.DUAL_APP_CHOOSER) {
            clearPrimaryVerificationLocked()
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "DUAL_APP_CHOOSER_ACTIVE",
                reasonZh = "当前处于双开选择弹窗，无法确认主微信(u0)，已阻断核验",
            )
        }
        if (inAppAccountSwitched || decision.errorCode == "IN_APP_ACCOUNT_SWITCH_UI" || decision.errorCode == "IN_APP_ACCOUNT_SWITCHED") {
            clearPrimaryVerificationLocked()
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = decision.errorCode.ifBlank { "IN_APP_ACCOUNT_SWITCHED" },
                reasonZh = decision.reasonZh.ifBlank { "检测到切号或登录界面，历史核验已失效，请切回绑定主微信号后重试" },
            )
        }
        if (!decision.allowed || decision.source != WeChatWindowSource.PRIMARY_VERIFIED || !decision.inAppAccountVerified || decision.observedWechatId != config.boundWechatId.trim()) {
            return ContactVerificationResult(
                ok = false,
                step = "need_primary_me_tab",
                errorCode = "WECHAT_PRIMARY_UNVERIFIED",
                reasonZh = "请先在主微信(u0)打开右下角「我」页完成主微信号(${config.boundWechatId.trim()})核验",
            )
        }
        if (!WeChatInAppAccountDetector.hasReadableUiNodes(input.nodes)) {
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "A11Y_NODES_EMPTY",
                reasonZh = "当前微信页面公开无障碍节点为空，无法读取私聊或个人资料页微信号，请改用用户主动同意的本机识字核验",
            )
        }

        val chatAnchor = WeChatInAppAccountDetector.detectPrivateChatState(input.pkg, input.activity, input.nodes)
        if (chatAnchor.isGroup) {
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "GROUP_CHAT_FORBIDDEN",
                reasonZh = chatAnchor.reasonZh,
            )
        }
        if (chatAnchor.isPrivateChat) {
            if (flow.targetDisplayName.isNotEmpty() && !WeChatInAppAccountDetector.titlesMatch(chatAnchor.chatTitle, flow.targetDisplayName)) {
                return ContactVerificationResult(
                    ok = false,
                    step = "need_private_chat",
                    errorCode = "CHAT_TITLE_MISMATCH",
                    reasonZh = "当前私聊标题「${chatAnchor.chatTitle}」与目标「${flow.targetDisplayName}」不一致，请打开目标私聊",
                )
            }
            val notifCode = findPrimaryNotificationPairingCodeLocked(chatAnchor.chatTitle, input.nowMs)
            val resolvedCode = chatAnchor.inboundPairingCode.ifBlank { notifCode }
            val expectedCode = flow.pairingCode.trim().uppercase()
            if (flow.role == ContactVerificationRole.MANAGER && expectedCode.isNotEmpty() && resolvedCode != expectedCode) {
                return ContactVerificationResult(
                    ok = false,
                    step = "need_private_chat",
                    errorCode = "PAIRING_CODE_NOT_OBSERVED_IN_PRIVATE_CHAT",
                    reasonZh = "未在「${chatAnchor.chatTitle}」的主微信(u0)入站私聊消息中核实配对码「$expectedCode」，请在经理单人私聊收到该配对码后重试",
                )
            }
            val inboundOk = chatAnchor.inboundTexts.isNotEmpty() || notifCode.isNotEmpty() || flow.role == ContactVerificationRole.CUSTOMER
            val currentSession = verifiedContactSession
            if (currentSession != null && !matchesPendingFlowForReuseLocked(currentSession, flow, verifiedPrimaryWechatId)) {
                verifiedContactSession = null
                verifiedContactsByStableId.clear()
                verifiedStableContactIdAvailable = false
                liveReceptionContinuityActive = false
            }
            pendingVerificationFlow = flow.copy(
                primaryWechatId = decision.observedWechatId,
                windowId = input.windowId,
                chatAnchorTitle = chatAnchor.chatTitle,
                chatInboundConfirmed = inboundOk,
                observedPairingCode = if (flow.role == ContactVerificationRole.MANAGER && expectedCode.isBlank()) "" else resolvedCode,
            )
            val existing = activeVerifiedContactForWindowLocked(input.nowMs, input.windowId, input.nodes)
            if (existing != null && matchesPendingFlowForReuseLocked(existing, flow, decision.observedWechatId)) {
                pendingVerificationFlow = null
                pendingVerificationFlowExpired = false
                contactVerificationEpoch++
                return ContactVerificationResult(
                    ok = true,
                    step = "verified",
                    reasonZh = "已核验同一主微信私聊联系人",
                    session = existing,
                )
            }
            if (existing != null) {
                verifiedContactSession = null
                verifiedContactsByStableId.clear()
                verifiedStableContactIdAvailable = false
                liveReceptionContinuityActive = false
            }
            return ContactVerificationResult(
                ok = false,
                step = "need_contact_profile",
                reasonZh = "已锚定主微信(u0)私聊「${chatAnchor.chatTitle}」，请点击对方头像进入个人资料页（确保可见「微信号：」完整号码）",
            )
        }

        val profile = WeChatInAppAccountDetector.detectContactProfilePage(
            pkg = input.pkg,
            activity = input.activity,
            nodes = input.nodes,
            ownWechatId = config.boundWechatId,
        )
        if (!profile.found) {
            if (flow.chatAnchorTitle.isBlank() && profile.errorCode == "NOT_CONTACT_PROFILE_PAGE") {
                return ContactVerificationResult(
                    ok = false,
                    step = "need_private_chat",
                    reasonZh = "主微信(u0)已核验(${decision.observedWechatId})，请打开目标单人私聊窗口",
                )
            }
            val nextStep = if (profile.errorCode == "NOT_CONTACT_PROFILE_PAGE") "need_contact_profile" else "blocked"
            return ContactVerificationResult(
                ok = false,
                step = nextStep,
                errorCode = profile.errorCode,
                reasonZh = profile.reasonZh,
            )
        }

        return finalizeContactProfileVerificationLocked(
            flow = flow,
            profile = profile,
            observedPrimaryWechatId = decision.observedWechatId,
            windowId = input.windowId,
            nowMs = input.nowMs,
            sourceProof = SOURCE_PROOF_A11Y_CONTACT_PROFILE,
            captureConsentMode = "",
        )
    }

    fun stepContactVerificationFromOcr(
        ocrBlocks: List<OcrLineBlock>,
        input: WindowObservationInput,
        explicitOneTimeUserConsent: Boolean = false,
        expectedFlowId: String? = null,
        expectedVerificationEpoch: Long? = null,
    ): ContactVerificationResult = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val input = resolveInputLocked(input)
        continuityActiveBlockDecisionLocked()?.let { blocked ->
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = blocked.errorCode,
                reasonZh = "正在执行客户连续核验，已禁用旧单步识字核验",
            )
        }
        val cleanExpectedFlowId = expectedFlowId?.trim().orEmpty()
        if (cleanExpectedFlowId.isNotEmpty() || (expectedVerificationEpoch != null && expectedVerificationEpoch >= 0L)) {
            val active = pendingVerificationFlow
            if (active == null) {
                return pendingFlowBlockedResultLocked()
            }
            if ((cleanExpectedFlowId.isNotEmpty() && active.flowId != cleanExpectedFlowId) ||
                (expectedVerificationEpoch != null && expectedVerificationEpoch >= 0L && contactVerificationEpoch != expectedVerificationEpoch)
            ) {
                return ContactVerificationResult(
                    ok = false,
                    step = "blocked",
                    errorCode = "CONTACT_VERIFICATION_SUPERSEDED",
                    reasonZh = "核验目标或流程已更新，已丢弃过时的单次识字结果，请重新点核验",
                )
            }
        }
        val flow = pendingVerificationFlow ?: return pendingFlowBlockedResultLocked()
        if (isPendingVerificationFlowExpiredLocked(flow, input.nowMs)) {
            return markPendingFlowExpiredLocked()
        }
        if (!explicitOneTimeUserConsent) {
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "SCREEN_CONSENT_REQUIRED",
                reasonZh = "本机屏幕识字核验必须经过本次系统单次明确授权，已拒绝",
            )
        }
        assessVisibleWindowsLocked(
            visibleWindows = input.visibleWindows,
            fallbackPkg = input.pkg,
            nowMs = input.nowMs,
            fallbackWindowId = input.windowId,
            triggerPath = OcrConsentTriggerPath.VERIFY_STEP,
        )?.let { blocked ->
            lastObservedNodes = emptyList()
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = blocked.errorCode,
                reasonZh = blocked.reasonZh,
            )
        }
        if (!WeChatInAppAccountDetector.isWeChatPackage(input.pkg)) {
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "NOT_IN_WECHAT",
                reasonZh = "当前前台不是主微信窗口，请在主微信界面执行本机识字核验",
            )
        }
        if (input.osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(input.windowTitle) ||
            currentSource == WeChatWindowSource.CLONE_B
        ) {
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            clearPrimaryVerificationLocked()
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "CLONE_WINDOW_FORBIDDEN",
                reasonZh = "检测到分身微信(u999)，严禁在分身界面核验联系人，已清空核验状态",
            )
        }
        if (currentSource == WeChatWindowSource.DUAL_APP_CHOOSER) {
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            clearPrimaryVerificationLocked()
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "DUAL_APP_CHOOSER_ACTIVE",
                reasonZh = "当前处于双开选择弹窗，无法确认主微信(u0)，已阻断核验",
            )
        }
        WeChatChatBackfillVerifier.detectOcrContextBlock(ocrBlocks)?.let { (code, reason) ->
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            clearPrimaryVerificationLocked()
            if (code == "IN_APP_ACCOUNT_SWITCH_UI") {
                inAppAccountSwitched = true
                clearPermanentVerificationVaultLocked()
            }
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = code,
                reasonZh = reason,
            )
        }
        if (inAppAccountSwitched) {
            invalidateContinuityVerificationLocked(bumpEpoch = true)
            clearPrimaryVerificationLocked()
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "IN_APP_ACCOUNT_SWITCHED",
                reasonZh = "检测到主微信账号已切换，请切回绑定主微信号后重试",
            )
        }

        val boundId = config.boundWechatId.trim()
        if (boundId.isEmpty()) {
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "WECHAT_ID_UNCONFIGURED",
                reasonZh = "未配置绑定主微信客服微信号，请先填写并绑定客服微信号",
            )
        }

        // Align proof window binding to the freshly captured, explicit-consent primary WeChat window
        // when the user navigated to chat/profile and invoked verify before a passive probe ran.
        val storedWinBeforeStep = verifiedPrimaryWindowId ?: -1
        if (input.windowId > 0 && storedWinBeforeStep != input.windowId &&
            isActiveContactVerificationPrimaryFlowLocked(input.nowMs) &&
            verifiedPrimaryWechatId == boundId &&
            verifiedPrimaryByOcr &&
            WeChatInAppAccountDetector.isWeChatPackage(input.pkg) &&
            input.osWindowUserMatchPrimary != false &&
            !WeChatInAppAccountDetector.hasCloneTitleMarker(input.windowTitle) &&
            !WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(input.activity, input.nodes) &&
            (input.visibleWindows.isEmpty() ||
                (input.visibleWindows.size == 1 &&
                    WeChatInAppAccountDetector.isWeChatPackage(input.visibleWindows.single().pkg) &&
                    input.visibleWindows.single().osWindowUserMatchPrimary != false))
        ) {
            verifiedPrimaryWindowId = input.windowId
            adoptContactVerificationStepWindowLocked(input.windowId)
        }

        val currentInputIsVerifiedPrimaryWindow =
            WeChatInAppAccountDetector.isWeChatPackage(input.pkg) &&
                input.osWindowUserMatchPrimary != false &&
                !WeChatInAppAccountDetector.hasCloneTitleMarker(input.windowTitle) &&
                currentSource != WeChatWindowSource.CLONE_B &&
                currentSource != WeChatWindowSource.DUAL_APP_CHOOSER &&
                !inAppAccountSwitched &&
                (input.visibleWindows.isEmpty() || !input.visibleWindows.any { isWindowCloneSignal(it) })
        if (!currentSource.equals(WeChatWindowSource.PRIMARY_VERIFIED) &&
            currentInputIsVerifiedPrimaryWindow &&
            verifiedPrimaryByOcr &&
            verifiedPrimaryWechatId == boundId &&
            hasVerifiedStepAnchorInFlowLocked(input.nowMs)
        ) {
            if (input.windowId > 0) adoptContactVerificationStepWindowLocked(input.windowId)
            currentSource = WeChatWindowSource.PRIMARY_VERIFIED
        }
        val hasPrimaryNow = hasFreshMeTabProofLocked(input.nowMs, input.windowId) &&
            currentSource == WeChatWindowSource.PRIMARY_VERIFIED &&
            verifiedPrimaryWechatId == boundId
        if (!hasPrimaryNow) {
            val meRes = WeChatChatBackfillVerifier.verifyMeTabFromOcr(ocrBlocks, boundId)
            if (!meRes.ok) {
                if (flow.primaryProofLost && meRes.errorCode in setOf("NOT_ME_TAB_SCREEN", "OCR_ME_TAB_NOT_FOUND")) {
                    return ContactVerificationResult(
                        ok = false,
                        step = "need_primary_me_tab",
                        errorCode = "WINDOW_CONTEXT_CHANGED",
                        reasonZh = "主号核验已中断，请回主微信「我」页重验，共享时选当前主微信预览",
                    )
                }
                return ContactVerificationResult(
                    ok = false,
                    step = "need_primary_me_tab",
                    errorCode = meRes.errorCode,
                    reasonZh = meRes.reasonZh,
                )
            }
            inAppAccountSwitched = false
            switchedObservedWechatId = ""
            currentPkg = WECHAT_PACKAGE
            val resolvedWinId = when {
                input.windowId > 0 -> input.windowId
                currentWindowId > 0 -> currentWindowId
                else -> 0
            }
            if (resolvedWinId > 0) currentWindowId = resolvedWinId
            verifiedPrimaryWindowId = resolvedWinId
            verifiedPrimaryWechatId = meRes.observedWechatId
            verifiedPrimaryAtMs = input.nowMs
            verifiedPrimaryByOcr = true
            currentSource = WeChatWindowSource.PRIMARY_VERIFIED
            pendingVerificationFlow = flow.copy(
                primaryWechatId = meRes.observedWechatId,
                primaryProofLost = false,
                windowId = resolvedWinId,
            )
            return ContactVerificationResult(
                ok = false,
                step = "need_private_chat",
                reasonZh = "主微信本人(${meRes.observedWechatId})核验通过。下一步：请打开目标单人私聊窗口后再点「核验」",
            )
        }

        if (flow.windowId > 0 && input.windowId > 0 && flow.windowId != input.windowId &&
            !hasVerifiedStepAnchorInFlowLocked(input.nowMs) &&
            !canContinueContactVerificationStepWindowLocked(input.nowMs, input.windowId)
        ) {
            clearPrimaryVerificationLocked()
            return ContactVerificationResult(
                ok = false,
                step = "need_primary_me_tab",
                errorCode = "WINDOW_CONTEXT_CHANGED",
                reasonZh = "检测到窗口切换（win=${flow.windowId}->${input.windowId}），已清空旧核验，请从主微信「我」页重新核对",
            )
        }
        if (flow.windowId != input.windowId && input.windowId > 0) {
            adoptContactVerificationStepWindowLocked(input.windowId)
        }
        if (flow.primaryWechatId.isNotBlank() && flow.primaryWechatId != verifiedPrimaryWechatId) {
            clearPrimaryVerificationLocked()
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "IN_APP_ACCOUNT_SWITCHED",
                reasonZh = "主微信登录账号前后不一致，已中止核验",
            )
        }

        val profile = WeChatChatBackfillVerifier.detectContactProfileFromOcr(ocrBlocks, boundId)
        if (profile.found) {
            return finalizeContactProfileVerificationLocked(
                flow = flow,
                profile = profile,
                observedPrimaryWechatId = verifiedPrimaryWechatId,
                windowId = input.windowId,
                nowMs = input.nowMs,
                sourceProof = SOURCE_PROOF_OCR_CONTACT_PROFILE,
                captureConsentMode = if (explicitOneTimeUserConsent) "explicit_one_time_user_consent" else "",
            )
        }
        if (profile.errorCode != "NOT_CONTACT_PROFILE_PAGE" && profile.errorCode != "OCR_TEXT_EMPTY") {
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = profile.errorCode,
                reasonZh = profile.reasonZh,
            )
        }

        val chatAnchor = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(ocrBlocks)
        if (chatAnchor.isGroup) {
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "GROUP_CHAT_FORBIDDEN",
                reasonZh = chatAnchor.reasonZh,
            )
        }
        if (chatAnchor.isPrivateChat) {
            if (flow.targetDisplayName.isNotEmpty() && !WeChatInAppAccountDetector.titlesMatch(chatAnchor.chatTitle, flow.targetDisplayName)) {
                return ContactVerificationResult(
                    ok = false,
                    step = "need_private_chat",
                    errorCode = "CHAT_TITLE_MISMATCH",
                    reasonZh = "当前私聊标题「${chatAnchor.chatTitle}」与目标「${flow.targetDisplayName}」不一致，请打开目标私聊",
                )
            }
            val notifCode = findPrimaryNotificationPairingCodeLocked(chatAnchor.chatTitle, input.nowMs)
            val resolvedCode = chatAnchor.inboundPairingCode.ifBlank { notifCode }
            val expectedCode = flow.pairingCode.trim().uppercase()
            if (flow.role == ContactVerificationRole.MANAGER && expectedCode.isNotEmpty() && resolvedCode != expectedCode) {
                return ContactVerificationResult(
                    ok = false,
                    step = "need_private_chat",
                    errorCode = "PAIRING_CODE_NOT_OBSERVED_IN_PRIVATE_CHAT",
                    reasonZh = "未在「${chatAnchor.chatTitle}」的主微信(u0)入站私聊消息中核实配对码「$expectedCode」，请在经理单人私聊收到该配对码后重试",
                )
            }
            val inboundOk = chatAnchor.inboundTexts.isNotEmpty() || notifCode.isNotEmpty() || flow.role == ContactVerificationRole.CUSTOMER
            val currentSession = verifiedContactSession
            if (currentSession != null && !matchesPendingFlowForReuseLocked(currentSession, flow, verifiedPrimaryWechatId)) {
                verifiedContactSession = null
                verifiedContactsByStableId.clear()
                verifiedStableContactIdAvailable = false
                liveReceptionContinuityActive = false
            }
            pendingVerificationFlow = flow.copy(
                primaryWechatId = verifiedPrimaryWechatId,
                windowId = input.windowId,
                chatAnchorTitle = chatAnchor.chatTitle,
                chatInboundConfirmed = inboundOk,
                observedPairingCode = if (flow.role == ContactVerificationRole.MANAGER && expectedCode.isBlank()) "" else resolvedCode,
            )
            return ContactVerificationResult(
                ok = false,
                step = "need_contact_profile",
                reasonZh = "已锚定主微信(u0)私聊「${chatAnchor.chatTitle}」。下一步：请点击对方头像进入个人资料页（确保可见完整「微信号：」），再点「核验」",
            )
        }

        return if (flow.chatAnchorTitle.isBlank()) {
            ContactVerificationResult(
                ok = false,
                step = "need_private_chat",
                errorCode = chatAnchor.errorCode,
                reasonZh = "主微信(${verifiedPrimaryWechatId})已核验。下一步：请打开目标单人私聊窗口后再点「核验」（${chatAnchor.reasonZh}）",
            )
        } else {
            ContactVerificationResult(
                ok = false,
                step = "need_contact_profile",
                errorCode = profile.errorCode,
                reasonZh = "已锚定私聊「${flow.chatAnchorTitle}」。下一步：请进入对方个人资料页（可见完整「微信号：」）再点「核验」",
            )
        }
    }

    private fun finalizeContactProfileVerificationLocked(
        flow: PendingVerificationFlow,
        profile: ContactProfileCheckResult,
        observedPrimaryWechatId: String,
        windowId: Int,
        nowMs: Long,
        sourceProof: String,
        captureConsentMode: String = "",
    ): ContactVerificationResult {
        if (flow.chatAnchorTitle.isBlank()) {
            return ContactVerificationResult(
                ok = false,
                step = "need_private_chat",
                errorCode = "PRIVATE_CHAT_ANCHOR_MISSING",
                reasonZh = "请先打开与对方的单人私聊窗口确认聊天对象，再进入其个人资料页读取微信号",
            )
        }
        val effectiveFlow = pendingVerificationFlow?.takeIf { it.flowId == flow.flowId } ?: flow
        if (effectiveFlow.windowId > 0 && windowId > 0 && effectiveFlow.windowId != windowId &&
            !hasVerifiedStepAnchorInFlowLocked(nowMs) &&
            !canContinueContactVerificationStepWindowLocked(nowMs, windowId)
        ) {
            clearPrimaryVerificationLocked()
            return ContactVerificationResult(
                ok = false,
                step = "need_primary_me_tab",
                errorCode = "WINDOW_CONTEXT_CHANGED",
                reasonZh = "检测到窗口切换（win=${effectiveFlow.windowId}->$windowId），已清空旧核验，请从主微信「我」页重新核对",
            )
        }
        if (effectiveFlow.windowId != windowId && windowId > 0) {
            adoptContactVerificationStepWindowLocked(windowId)
        }
        val activeFlow = pendingVerificationFlow?.takeIf { it.flowId == flow.flowId } ?: effectiveFlow
        if (flow.primaryWechatId.isNotBlank() && flow.primaryWechatId != observedPrimaryWechatId) {
            clearPrimaryVerificationLocked()
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "IN_APP_ACCOUNT_SWITCHED",
                reasonZh = "主微信登录账号前后不一致，已中止核验",
            )
        }
        if (flow.expectedStableContactId.isNotBlank() && profile.wechatId != flow.expectedStableContactId) {
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "CONTACT_WECHAT_ID_MISMATCH",
                reasonZh = "资料页微信号与目标不一致，已阻断",
            )
        }
        val titleMatchesChat = WeChatInAppAccountDetector.titlesMatch(profile.displayTitle, flow.chatAnchorTitle) ||
            (profile.nickname.isNotBlank() && WeChatInAppAccountDetector.titlesMatch(profile.nickname, flow.chatAnchorTitle))
        if (!titleMatchesChat) {
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "CONTACT_PROFILE_TITLE_MISMATCH",
                reasonZh = "资料页联系人「${profile.displayTitle}」与私聊窗口「${flow.chatAnchorTitle}」不一致，已阻断",
            )
        }
        if (flow.targetDisplayName.isNotBlank()) {
            val titleMatchesTarget = WeChatInAppAccountDetector.titlesMatch(profile.displayTitle, flow.targetDisplayName) ||
                (profile.nickname.isNotBlank() && WeChatInAppAccountDetector.titlesMatch(profile.nickname, flow.targetDisplayName))
            if (!titleMatchesTarget) {
                return ContactVerificationResult(
                    ok = false,
                    step = "blocked",
                    errorCode = "CONTACT_PROFILE_TITLE_MISMATCH",
                    reasonZh = "资料页联系人「${profile.displayTitle}」与指定目标「${flow.targetDisplayName}」不一致",
                )
            }
        }
        val expectedCode = flow.pairingCode.trim().uppercase()
        if (flow.role == ContactVerificationRole.MANAGER && expectedCode.isNotEmpty() && flow.observedPairingCode != expectedCode) {
            return ContactVerificationResult(
                ok = false,
                step = "need_private_chat",
                errorCode = "PAIRING_CODE_NOT_OBSERVED_IN_PRIVATE_CHAT",
                reasonZh = "缺少经理私聊内一致的配对码入站证据，保持未验证状态",
            )
        }
        if (flow.observedPairingCode.isNotEmpty() && profile.wechatId.equals(flow.observedPairingCode, ignoreCase = true)) {
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "STABLE_CONTACT_EVIDENCE_INVALID",
                reasonZh = "微信号不可与配对码相同，已拒绝",
            )
        }

        val flowSnap = WeChatBindingSnapshot(
            subscriptionId = flow.subscriptionId.trim(),
            bindingVersion = flow.bindingVersion?.takeIf { it > 0 },
            managedProfileActive = flow.managedProfileActive,
        )
        val cfgSnap = config.toBindingSnapshot()
        if (!flowSnap.matches(cfgSnap)) {
            clearContactVerificationLocked()
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = "BINDING_VERSION_CHANGED",
                reasonZh = "核验期间实例绑定已变更，已中止上报旧绑定核验结果",
            )
        }
        flowSnap.validationError()?.let { (errCode, errReason) ->
            clearContactVerificationLocked()
            return ContactVerificationResult(
                ok = false,
                step = "blocked",
                errorCode = errCode,
                reasonZh = errReason,
            )
        }

        val reasonZh = "已完成主微信(u0)联系人核验：${flow.chatAnchorTitle}（微信号：${profile.wechatId}）。下一步：请返回对方私聊并点「接待」"
        return recordVerifiedContactSessionLocked(
            flow = flow,
            flowSnap = flowSnap,
            observedPrimaryWechatId = observedPrimaryWechatId,
            stableContactId = profile.wechatId,
            displayTitle = flow.chatAnchorTitle,
            profileDisplayTitle = profile.displayTitle,
            profileNickname = profile.nickname,
            inboundConfirmed = flow.chatInboundConfirmed,
            observedPairingCode = flow.observedPairingCode,
            windowId = windowId,
            nowMs = nowMs,
            sourceProof = sourceProof,
            captureConsentMode = captureConsentMode,
            reasonZh = reasonZh,
        )
    }

    private fun recordVerifiedContactSessionLocked(
        flow: PendingVerificationFlow,
        flowSnap: WeChatBindingSnapshot,
        observedPrimaryWechatId: String,
        stableContactId: String,
        displayTitle: String,
        profileDisplayTitle: String,
        profileNickname: String,
        inboundConfirmed: Boolean,
        observedPairingCode: String,
        windowId: Int,
        nowMs: Long,
        sourceProof: String,
        captureConsentMode: String,
        reasonZh: String,
    ): ContactVerificationResult {
        val resolvedConsentMode = if (
            sourceProof == SOURCE_PROOF_OCR_CONTACT_PROFILE &&
            captureConsentMode == "explicit_one_time_user_consent"
        ) {
            "explicit_one_time_user_consent"
        } else {
            ""
        }
        val verId = "ctv_${flow.flowId}_$stableContactId"
        val dedupeKey = "ctv:${flow.role.wire}:$observedPrimaryWechatId:$stableContactId:$observedPairingCode:${flow.flowId}"
        val session = VerifiedContactSession(
            verificationId = verId,
            role = flow.role,
            stableContactId = stableContactId,
            displayTitle = displayTitle,
            profileNickname = profileNickname,
            primaryWechatId = observedPrimaryWechatId,
            androidUserId = 0,
            cloneSlot = WeChatSlot.PRIMARY.wire,
            windowId = windowId,
            chatWindowTitle = displayTitle,
            inboundConfirmed = inboundConfirmed,
            pairingCode = observedPairingCode,
            sourceProof = sourceProof,
            verifiedAtMs = nowMs,
            expiresAtMs = addVerificationTtlMs(nowMs, 300_000L),
            dedupeKey = dedupeKey,
            subscriptionId = flowSnap.cleanSubscriptionId,
            bindingVersion = flowSnap.validBindingVersion,
            chatEntered = false,
            captureConsentMode = resolvedConsentMode,
            managedProfileActive = flowSnap.managedProfileActive,
        )
        verifiedContactSession = session
        verifiedContactsByStableId[session.stableContactId] = session
        verifiedStableContactIdAvailable = true
        if (windowId > 0) {
            verifiedPrimaryWindowId = windowId
        }
        verifiedPrimaryAtMs = nowMs
        pendingVerificationFlow = null
        pendingVerificationFlowExpired = false
        contactVerificationEpoch++

        val emitPayload = if (uploadedVerificationDedupeKeys.add(dedupeKey)) {
            while (uploadedVerificationDedupeKeys.size > 128) {
                val it = uploadedVerificationDedupeKeys.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
            JSONObject().apply {
                if (flowSnap.cleanSubscriptionId.isNotEmpty() && flowSnap.validBindingVersion != null) {
                    put("subscription_id", flowSnap.cleanSubscriptionId)
                    put("binding_version", flowSnap.validBindingVersion)
                }
                put("pkg", WECHAT_PACKAGE)
                put("role", session.role.wire)
                put("clone_slot", WeChatSlot.PRIMARY.wire)
                put("wechat_clone_slot", WeChatSlot.PRIMARY.wire)
                put("android_user_id", 0)
                put("is_clone", false)
                put("verified_wechat_id", session.primaryWechatId)
                put("stable_contact_id", session.stableContactId)
                put("stable_contact_id_verified", true)
                put("contact_display_name", session.displayTitle)
                put("contact_profile_title", profileDisplayTitle)
                if (session.profileNickname.isNotBlank()) put("contact_profile_nickname", session.profileNickname)
                if (session.pairingCode.isNotBlank()) put("pairing_code", session.pairingCode)
                put("inbound_confirmed", session.inboundConfirmed)
                put("source_proof", session.sourceProof)
                if (session.sourceProof == SOURCE_PROOF_OCR_CONTACT_PROFILE &&
                    session.captureConsentMode == "explicit_one_time_user_consent"
                ) {
                    put("capture_consent_mode", session.captureConsentMode)
                }
                put("identity_confidence", "verified_device")
                put("window_id", session.windowId)
                put("verification_id", session.verificationId)
                put("dedupe_key", session.dedupeKey)
                put("verified_at_ms", session.verifiedAtMs)
            }
        } else {
            null
        }

        return ContactVerificationResult(
            ok = true,
            step = "verified",
            reasonZh = reasonZh,
            session = session,
            eventPayload = emitPayload,
        )
    }

    private fun invalidateContinuityVerificationLocked(bumpEpoch: Boolean = false) {
        if (activeContinuityVerification != null) {
            activeContinuityVerification = null
            if (bumpEpoch) {
                contactVerificationEpoch++
            }
        }
    }

    private fun continuityActiveBlockDecisionLocked(): GuardDecision? {
        if (activeContinuityVerification == null) return null
        return GuardDecision(
            allowed = false,
            source = currentSource,
            errorCode = "CONTINUITY_VERIFICATION_ACTIVE",
            reasonZh = "连续核验跨窗进行中，已暂停其他采集、操作与旧单步流程",
        )
    }

    private fun continuityStageHintZh(stage: ContinuityProofStage): String = when (stage) {
        ContinuityProofStage.NEED_PRIMARY_ME_TAB -> "请切到主微信(u0)「我」页并点击核验"
        ContinuityProofStage.NEED_PRIVATE_CHAT -> "主微信身份已确认，请打开目标客户单人私聊并点击核验"
        ContinuityProofStage.NEED_CHAT_INFO -> "私聊已锚定，请进入右上角「聊天信息」页并点击核验"
        ContinuityProofStage.NEED_CONTACT_PROFILE -> "聊天信息已确认，请点击客户头像进入「个人资料」页并点击核验"
        ContinuityProofStage.NEED_RETURN_CHAT_INFO -> "资料页微信号已核对，请返回「聊天信息」页并点击核验"
        ContinuityProofStage.NEED_RETURN_PRIVATE_CHAT -> "请退回原客户单人私聊页并点击核验完成闭环"
        ContinuityProofStage.VERIFIED -> "已完成主微信(u0)六步连续核验，正在等待服务端回执确认"
        ContinuityProofStage.INVALIDATED -> "连续核验已中止，请重新发起核验"
    }

    private fun continuityRetryReasonZh(errorCode: String, stage: ContinuityProofStage): String = when (errorCode) {
        "NOT_ME_TAB_SCREEN", "OCR_ME_TAB_NOT_FOUND" -> "当前不是主微信「我」页，请切到「我」页后再点核验"
        else -> continuityStageHintZh(stage)
    }

    private fun continuityFailureReasonZh(errorCode: String): String = when (errorCode) {
        "SESSION_EXPIRED", "CONTACT_SESSION_EXPIRED" -> "连续核验超时失效，请重新发起核验"
        "WINDOW_ID_CONTRADICTION" -> "检测到前后台窗口标识冲突，已立即中止连续核验"
        "SINGLE_APP_SCOPE_UNCONFIRMED" -> "未确认系统单应用共享范围，已中止连续核验"
        "CONTACT_WECHAT_ID_MISMATCH" -> "资料页客户微信号与指定目标不一致，已阻断核验"
        "CHAT_TITLE_MISMATCH", "CONTACT_PROFILE_TITLE_MISMATCH", "CONTACT_PROFILE_TARGET_MISMATCH", "RETURN_CHAT_TITLE_MISMATCH" ->
            "跨窗过程中聊天标题或联系人目标不一致，已中止核验"
        "CHAT_MESSAGE_ANCHOR_MISMATCH", "CHAT_ANCHOR_INSUFFICIENT" ->
            "返回私聊消息锚点不匹配，无法排除同名联系人串号，已阻断"
        "GROUP_CHAT_FORBIDDEN" -> "连续核验仅支持客户单人私聊，禁止群聊"
        "CLONE_WINDOW_FORBIDDEN", "CLONE_OR_CHOOSER_FORBIDDEN", "DUAL_APP_CHOOSER_ACTIVE" ->
            "检测到分身微信或双开选择器，已中止客户连续核验"
        "IN_APP_ACCOUNT_SWITCHED", "IN_APP_ACCOUNT_SWITCH_UI", "WECHAT_ACCOUNT_MISMATCH" ->
            "检测到主微信登录账号不符或切号界面，已中止核验"
        "SCREEN_LOCKED" -> "屏幕锁定或熄屏，连续核验已自动中止"
        "MULTIPLE_OR_OVERLAY_WINDOWS_FORBIDDEN", "OVERLAY_DIALOG_FORBIDDEN" ->
            "检测到多窗口或浮窗遮挡，已中止连续核验"
        "NON_WECHAT_FOREGROUND" -> "已离开主微信前台，连续核验已中止"
        else -> "连续核验已中止（$errorCode），请回到客服应用重新发起"
    }

    fun evaluateNotification(signal: WeChatNotificationSignal): NotificationFilterResult = synchronized(lock) {
        if (!WeChatInAppAccountDetector.isWeChatPackage(signal.pkg)) {
            return NotificationFilterResult(allowed = true)
        }
        if (!signal.fromNotificationListener || signal.matchesPrimaryUserHandle == null) {
            return NotificationFilterResult(
                allowed = false,
                dropReasonCode = "WECHAT_NOTIFICATION_SOURCE_UNKNOWN",
                dropReasonZh = "通知事件缺少 NotificationListenerService UserHandle 来源证明，禁止进入客服事件、日志或模型",
            )
        }
        if (signal.matchesPrimaryUserHandle == false) {
            foreignNotificationObserved = true
            return NotificationFilterResult(
                allowed = false,
                dropReasonCode = "CLONE_NOTIFICATION_BLOCKED",
                dropReasonZh = "已拦截分身/非主用户微信通知（内容不读取、不记录、不入队）",
            )
        }
        if (inAppAccountSwitched) {
            return NotificationFilterResult(
                allowed = false,
                dropReasonCode = "IN_APP_ACCOUNT_SWITCHED",
                dropReasonZh = "检测到当前主微信应用内账号已切换（$switchedObservedWechatId），暂停转发通知入队",
            )
        }

        val effectiveText = signal.fullText.ifBlank { signal.text }.trim()
        val isGroupNotif = signal.isGroupConversation ?: WeChatInAppAccountDetector.isGroupChatTitle(signal.title)
        if (!isGroupNotif && signal.title.trim().isNotEmpty() && signal.title.trim() !in setOf("微信", "WeChat")) {
            recentPrimaryNotifications.addLast(signal)
            while (recentPrimaryNotifications.size > 16) {
                recentPrimaryNotifications.removeFirst()
            }
        }
        val pairingCode = WeChatInAppAccountDetector.parsePairingCode(effectiveText)
        if (pairingCode != null) {
            val pairGuard = evaluatePairingCandidateLocked(
                PairingCandidateInput(
                    rawText = effectiveText,
                    fromNotificationListener = signal.fromNotificationListener,
                    matchesPrimaryUserHandle = signal.matchesPrimaryUserHandle,
                    androidUserId = signal.androidUserId,
                    senderDisplayName = signal.title,
                    isGroupConversation = signal.isGroupConversation,
                    stableContactId = "",
                    duplicateNameDetected = false,
                )
            )
            if (!pairGuard.allowed) {
                return NotificationFilterResult(
                    allowed = false,
                    dropReasonCode = pairGuard.errorCode,
                    dropReasonZh = pairGuard.reasonZh,
                    isPairingCommand = true,
                    pairingBlocked = true,
                )
            }
        }

        val payload = JSONObject().apply {
            put("pkg", WECHAT_PACKAGE)
            put("title", signal.title.trim())
            put("text", signal.text.trim())
            put("full_text", effectiveText)
            put("ts_ms", signal.postTimeMs)
            put("clone_slot", WeChatSlot.PRIMARY.wire)
            put("wechat_clone_slot", WeChatSlot.PRIMARY.wire)
            put("android_user_id", signal.androidUserId ?: 0)
            put("is_clone", false)
            put("source_proof", "notification_listener_user_handle")
            put("is_group", isGroupNotif)
            put("stable_contact_id", "")
            put("stable_contact_id_verified", false)
            put("identity_confidence", "unverified")
            if (signal.sourceMsgId.isNotBlank()) put("source_msg_id", signal.sourceMsgId)
        }
        return NotificationFilterResult(
            allowed = true,
            isPairingCommand = pairingCode != null,
            eventPayload = payload,
        )
    }

    fun evaluatePairingCandidate(candidate: PairingCandidateInput): PairingGuardResult = synchronized(lock) {
        evaluatePairingCandidateLocked(candidate)
    }

    private fun evaluatePairingCandidateLocked(candidate: PairingCandidateInput): PairingGuardResult {
        val code = WeChatInAppAccountDetector.parsePairingCode(candidate.rawText)
            ?: return PairingGuardResult(
                allowed = false,
                errorCode = "PAIRING_CODE_MISSING",
                reasonZh = "消息不包含合法的一次性配对码指令（绑定 <CODE>）",
                lowestRiskWorkflow = defaultLowestRiskWorkflow(),
            )

        if (!candidate.fromNotificationListener || candidate.matchesPrimaryUserHandle == null) {
            return PairingGuardResult(
                allowed = false,
                pairingCode = code,
                errorCode = "WECHAT_SOURCE_UNKNOWN",
                reasonZh = "配对消息缺少系统 UserHandle 来源证明，无法确认来自主微信 A，已在手机本地阻断并保持未绑定",
                lowestRiskWorkflow = defaultLowestRiskWorkflow(),
            )
        }

        if (candidate.matchesPrimaryUserHandle == false || (candidate.androidUserId != null && candidate.androidUserId > 0)) {
            return PairingGuardResult(
                allowed = false,
                pairingCode = code,
                errorCode = "ACCOUNT_SLOT_MISMATCH",
                reasonZh = "配对消息来自系统分身 B（user!=0），仅允许经理在主微信 A 内的私聊配对，已阻断并保持未绑定",
                lowestRiskWorkflow = defaultLowestRiskWorkflow(),
            )
        }

        if (inAppAccountSwitched) {
            return PairingGuardResult(
                allowed = false,
                pairingCode = code,
                errorCode = "IN_APP_ACCOUNT_SWITCHED",
                reasonZh = "当前主微信应用内账号已切换为非绑定客服号（$switchedObservedWechatId），禁止配对并保持未绑定",
                lowestRiskWorkflow = defaultLowestRiskWorkflow(),
            )
        }

        val isGroup = candidate.isGroupConversation == true || WeChatInAppAccountDetector.isGroupChatTitle(candidate.senderDisplayName)
        if (isGroup || candidate.senderDisplayName.trim().isEmpty() || candidate.senderDisplayName.trim() in setOf("微信", "WeChat")) {
            return PairingGuardResult(
                allowed = false,
                pairingCode = code,
                errorCode = "PAIRING_NOT_PRIVATE_CHAT",
                reasonZh = "无法确认配对消息来自主微信 A 内的单人私聊（疑似群聊或泛化系统标题），已阻断并保持未绑定",
                lowestRiskWorkflow = defaultLowestRiskWorkflow(),
            )
        }

        if (candidate.duplicateNameDetected) {
            return PairingGuardResult(
                allowed = false,
                pairingCode = code,
                errorCode = "AMBIGUOUS_CONTACT_NAME",
                reasonZh = "存在同名联系人「${candidate.senderDisplayName}」，禁止仅凭显示名配对并保持未绑定",
                lowestRiskWorkflow = defaultLowestRiskWorkflow(),
            )
        }

        val stableId = candidate.stableContactId.trim()
        val display = candidate.senderDisplayName.trim()
        // Never allow nickname, remark, or pairing code to pose as stable_contact_id!
        val invalidAsStable = stableId.isEmpty() || stableId == display || stableId.equals(code, ignoreCase = true)
        if (invalidAsStable || !verifiedStableContactIdAvailable) {
            return PairingGuardResult(
                allowed = false,
                pairingCode = code,
                errorCode = "STABLE_CONTACT_EVIDENCE_MISSING",
                reasonZh = "仅有微信昵称/备注或一次性配对码，系统与微信聊天/通知未提供可持续核验的联系人稳定 ID（wechat_stable_contact_id），已阻断并保持未绑定",
                lowestRiskWorkflow = defaultLowestRiskWorkflow(),
            )
        }

        return PairingGuardResult(
            allowed = true,
            pairingCode = code,
            bindingState = "device_verified_candidate",
        )
    }

    fun filterObservationEnvelope(
        input: WindowObservationInput,
        rawEnvelope: JSONObject,
        rawScreenshotB64: String?,
    ): FilteredObservationResult = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val input = resolveInputLocked(input)
        val rawDecision = onWindowObservation(input)
        val decision = continuityActiveBlockDecisionLocked()?.let { blocked ->
            if (rawDecision.allowed) blocked else rawDecision
        } ?: rawDecision
        applyDecisionToObservationLocked(decision, rawEnvelope, rawScreenshotB64, input.nowMs)
    }

    fun applyDecisionToObservation(
        decision: GuardDecision,
        rawEnvelope: JSONObject,
        rawScreenshotB64: String?,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): FilteredObservationResult = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        applyDecisionToObservationLocked(decision, rawEnvelope, rawScreenshotB64, nowMs)
    }

    private fun applyDecisionToObservationLocked(
        decision: GuardDecision,
        rawEnvelope: JSONObject,
        rawScreenshotB64: String?,
        nowMs: Long,
    ): FilteredObservationResult {
        val out = JSONObject(rawEnvelope.toString())

        if (!decision.allowed) {
            out.put("activity", "")
            out.put("ime_visible", false)
            out.remove("ime_bounds")
            out.put("loading", false)
            out.remove("window_title")
            out.remove("title")
            out.remove("text")
            out.put("nodes", org.json.JSONArray())
            out.put("node_count", 0)
            out.put("truncated_nodes", 0)
            out.remove("recent_toasts")
            out.remove("last_action_events")
            out.remove("ui_diff")
            out.put("screenshot_b64", JSONObject.NULL)
            out.put("screenshot_source", "blocked_wechat_isolation")
            out.put("screenshot_blocked", true)
            out.put("som_overlay", false)
            out.put("visual_hash", "")
            out.put("isolation_blocked", true)
            out.put("wechat_window_source", decision.source.wire)
            out.put("active_clone_slot", decision.activeCloneSlot.ifBlank { WeChatSlot.UNKNOWN.wire })
            out.put("block_error_code", decision.errorCode)
            out.put("block_reason", decision.reasonZh)
            out.put("in_app_account_verified", false)
            out.put("stable_contact_id_verified", false)
            out.remove("verified_stable_contact_id")
            out.remove("verified_contact_display_name")
            out.remove("verified_contact_role")
            out.remove("logged_in_wechat_account_name")
            if (decision.observedWechatId.isNotBlank()) {
                out.put("logged_in_wechat_id", decision.observedWechatId)
            } else {
                out.remove("logged_in_wechat_id")
            }
            return FilteredObservationResult(
                decision = decision,
                envelope = out,
                screenshotB64 = null,
                screenshotBlocked = true,
            )
        }

        if (decision.source == WeChatWindowSource.NON_WECHAT) {
            out.put("wechat_window_source", decision.source.wire)
            out.put("isolation_blocked", false)
            return FilteredObservationResult(
                decision = decision,
                envelope = out,
                screenshotB64 = rawScreenshotB64,
                screenshotBlocked = out.optBoolean("screenshot_blocked", false),
            )
        }

        out.put("isolation_blocked", false)
        out.put("wechat_window_source", decision.source.wire)
        out.put("active_clone_slot", WeChatSlot.PRIMARY.wire)
        out.put("in_app_account_verified", decision.inAppAccountVerified)
        if (decision.observedWechatId.isNotBlank()) {
            out.put("logged_in_wechat_id", decision.observedWechatId)
        }
        if (decision.observedWechatName.isNotBlank()) {
            out.put("logged_in_wechat_account_name", decision.observedWechatName)
        }
        val activeContact = activeVerifiedContactForWindowLocked(nowMs, currentWindowId, lastObservedNodes)
        if (activeContact != null) {
            out.put("stable_contact_id_verified", true)
            out.put("verified_stable_contact_id", activeContact.stableContactId)
            out.put("verified_contact_display_name", activeContact.displayTitle)
            out.put("verified_contact_role", activeContact.role.wire)
        } else {
            out.put("stable_contact_id_verified", false)
            out.put("verified_stable_contact_id", "")
        }
        return FilteredObservationResult(
            decision = decision,
            envelope = out,
            screenshotB64 = rawScreenshotB64,
            screenshotBlocked = out.optBoolean("screenshot_blocked", false),
        )
    }

    fun evaluateCapabilities(
        a11yEnabled: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        managedProfileActive: Boolean = false,
        liveReceptionActive: Boolean = false,
        devicePaused: Boolean = false,
        screenUnlocked: Boolean = true,
    ): WeChatCapabilityReport = synchronized(lock) {
        val dualPresent = dualWeChatPresentLocked()
        val supportsNotifIsolation = notificationListenerConnected
        val supportsWinIsolation = osWindowUserIsolationSupported
        val supportsCloneIso = supportsNotifIsolation && supportsWinIsolation
        val supportsInAppCheck = a11yEnabled &&
            config.boundWechatId.isNotBlank() &&
            !inAppAccountSwitched &&
            currentSource == WeChatWindowSource.PRIMARY_VERIFIED &&
            hasFreshMeTabProofLocked(nowMs, currentWindowId)
        val supportsContactProfileVerify = a11yEnabled &&
            config.boundWechatId.isNotBlank() &&
            !inAppAccountSwitched
        val validContact = hasValidContactVerificationLocked(nowMs, currentWindowId)
        val supportsStableContact = verifiedStableContactIdAvailable && validContact != null

        val supportsA11yBackfill = a11yEnabled && config.boundWechatId.isNotBlank()
        val supportsLocalOcrBackfill = config.boundWechatId.isNotBlank()
        val hasReadableNodes = lastObservedNodes.isNotEmpty() &&
            WeChatInAppAccountDetector.hasReadableUiNodes(lastObservedNodes)
        val supportsScopedIngress = managedProfileActive &&
            config.subscriptionId.isNotBlank() &&
            (config.bindingVersion ?: 0) > 0 &&
            config.normalizedCsSlot() == "primary" &&
            config.boundWechatId.isNotBlank()
        val supportsVerifiedChatPrepareA11y = a11yEnabled &&
            !devicePaused &&
            screenUnlocked &&
            supportsScopedIngress &&
            !inAppAccountSwitched &&
            currentSource == WeChatWindowSource.PRIMARY_VERIFIED &&
            hasFreshMeTabProofLocked(nowMs, currentWindowId) &&
            verifiedPrimaryWechatId == config.boundWechatId.trim() &&
            !verifiedPrimaryByOcr &&
            liveReceptionActive &&
            hasReadableNodes
        val activeOcrContact = verifiedContactSession?.takeIf { s ->
            s.sourceProof == SOURCE_PROOF_OCR_CONTACT_PROFILE &&
                s.serverVerificationId.isNotBlank() &&
                !s.isServerReceiptExpired(nowMs) &&
                s.primaryWechatId == verifiedPrimaryWechatId &&
                (s.role == ContactVerificationRole.CUSTOMER || s.role == ContactVerificationRole.MANAGER) &&
                hasFreshMeTabProofLocked(nowMs, currentWindowId)
        }
        val hasPermanentOcrContact = hasPermanentVerifiedOcrContactLocked(nowMs)
        val supportsVerifiedChatPrepareOcr = a11yEnabled &&
            !devicePaused &&
            screenUnlocked &&
            supportsScopedIngress &&
            !inAppAccountSwitched &&
            currentSource != WeChatWindowSource.CLONE_B &&
            currentSource != WeChatWindowSource.DUAL_APP_CHOOSER &&
            (
                (currentSource == WeChatWindowSource.PRIMARY_VERIFIED && activeOcrContact != null) ||
                    hasPermanentOcrContact
            )
        val supportsVerifiedChatPrepare = supportsVerifiedChatPrepareA11y || supportsVerifiedChatPrepareOcr
        val supportsVerifiedChatFollow = supportsVerifiedChatPrepareA11y

        val caps = buildList {
            if (dualPresent) add("dual_wechat_present")
            if (supportsCloneIso) add("wechat_clone_isolation")
            if (supportsInAppCheck) add("wechat_in_app_account_check")
            if (supportsContactProfileVerify) add("wechat_contact_profile_verify")
            if (supportsStableContact) add("wechat_stable_contact_id")
            if (supportsA11yBackfill) add("wechat_a11y_chat_backfill")
            if (supportsLocalOcrBackfill) add("wechat_local_ocr_backfill")
            if (supportsScopedIngress) add(CAPABILITY_WECHAT_SCOPED_INGRESS_V1)
            if (supportsVerifiedChatPrepare) add("wechat_verified_chat_prepare_v1")
            if (supportsVerifiedChatFollow) add("wechat_verified_chat_follow_v1")
        }

        val blockers = buildList {
            if (!supportsNotifIsolation) {
                add("未开启通知使用权（NotificationListenerService），无法通过系统 UserHandle 区分主微信与分身通知")
            }
            if (!supportsWinIsolation) {
                add("公开 Android 无障碍 API（AccessibilityWindowInfo/AccessibilityEvent）未提供前台窗口的 Android UserHandle，无法在任意聊天页区分同包名主微信 A 与分身 B 窗口")
            }
            if (config.boundWechatId.isBlank()) {
                add("未配置绑定客服微信号（仅昵称不可用于应用内账号核验）")
            } else if (!supportsInAppCheck) {
                add("当前未在可信主微信「我」页面完成实时微信号核验，不支持聊天页持续应用内切号检测")
            }
            if (!supportsStableContact) {
                add("普通通知与聊天列表仅展示昵称/备注；需由用户在主微信(u0)打开对方个人资料页（可见「微信号：」）完成实证核验")
            }
        }

        WeChatCapabilityReport(
            capabilities = caps,
            dualWeChatPresent = dualPresent,
            supportsCloneIsolation = supportsCloneIso,
            supportsNotificationUserIsolation = supportsNotifIsolation,
            supportsWindowUserIsolation = supportsWinIsolation,
            supportsInAppAccountCheck = supportsInAppCheck,
            supportsStableContactId = supportsStableContact,
            supportsContactProfileVerification = supportsContactProfileVerify,
            supportsVerifiedChatPrepare = supportsVerifiedChatPrepare,
            supportsVerifiedChatFollow = supportsVerifiedChatFollow,
            blockers = blockers,
            lowestRiskWorkflow = defaultLowestRiskWorkflow(),
        )
    }

    fun classifyActionKind(action: JSONObject): WeChatActionKind {
        val type = action.optString("type", "").trim().lowercase()
        return when (type) {
            "wait", "wait_node", "list_packages", "clipboard_get", "wake_screen" -> WeChatActionKind.SAFE_READONLY
            "open_app", "open_uri", "global_action" -> WeChatActionKind.SWITCH_APP
            "press_key" -> {
                val key = action.optString("key", "").trim().lowercase()
                if (key in setOf("home", "back", "recents", "hide_keyboard")) {
                    WeChatActionKind.SWITCH_APP
                } else {
                    WeChatActionKind.INPUT_OR_SEND
                }
            }
            "set_text", "clipboard_set" -> WeChatActionKind.INPUT_OR_SEND
            else -> WeChatActionKind.CLICK_OR_GESTURE
        }
    }

    private fun extractTargetContactName(action: JSONObject): String {
        val explicit = action.optString("target_customer", "").trim()
        if (explicit.isNotEmpty()) return explicit
        val sel = action.optJSONObject("selector") ?: return ""
        return sel.optString("text", "").trim().ifEmpty { sel.optString("desc", "").trim() }
    }

    private fun isVerifiedSendTapAction(action: JSONObject, requireVerifiedStableFlag: Boolean): Boolean {
        val actionType = action.optString("type", "").trim().lowercase()
        if (actionType != "tap" && actionType != "tap_coord") return false
        if (actionType == "tap_coord") {
            val yCoord = action.optInt("y", -1)
            return yCoord !in 0 until 480
        }
        val selector = action.optJSONObject("selector")
        val label = listOf(
            action.optString("text", ""),
            action.optString("desc", ""),
            action.optString("content_desc", ""),
            selector?.optString("text", "").orEmpty(),
            selector?.optString("desc", "").orEmpty(),
        ).map { it.trim() }.filter { it.isNotEmpty() }
        if (label.any { it == "发送" || it.equals("Send", ignoreCase = true) }) {
            return true
        }
        val hasExplicitY = action.has("y")
        val y = action.optInt("y", -1)
        val hasBottomNavTab = lastObservedNodes.any { n ->
            n.bounds.size == 4 && n.bounds[1] >= 860 &&
                (n.text.trim() in setOf("微信", "通讯录", "发现", "我") ||
                    n.desc.trim() in setOf("微信", "通讯录", "发现", "我"))
        }
        val hitsInputBar = y in 480..1000 && (!hasBottomNavTab || y < 860)
        val isSearchResultTap = label.isNotEmpty() && !hitsInputBar
        if (isSearchResultTap) return false
        // Coordinate-only verified-send taps (x/y + expected_stable_contact_id) carry no label or search evidence.
        return requireVerifiedStableFlag || hitsInputBar
    }

    private fun evaluateCurrentWindowDecisionLocked(nowMs: Long): GuardDecision {
        if (currentSource == WeChatWindowSource.NON_WECHAT && !WeChatInAppAccountDetector.isWeChatPackage(currentPkg)) {
            return GuardDecision(allowed = true, source = WeChatWindowSource.NON_WECHAT)
        }
        if (inAppAccountSwitched) {
            return GuardDecision(
                allowed = false,
                errorCode = "IN_APP_ACCOUNT_SWITCHED",
                reasonZh = "检测到微信应用内已切换为非绑定客服账号（$switchedObservedWechatId），已阻断操作",
                source = currentSource,
                activeCloneSlot = WeChatSlot.UNKNOWN.wire,
                observedWechatId = switchedObservedWechatId,
            )
        }
        return when (currentSource) {
            WeChatWindowSource.PRIMARY_VERIFIED -> {
                if (!WeChatInAppAccountDetector.isWeChatPackage(currentPkg)) {
                    GuardDecision(
                        allowed = false,
                        errorCode = "WECHAT_SOURCE_UNKNOWN",
                        reasonZh = "当前窗口状态未知，无法确认主微信 A 来源，已在本地保守阻断截图、事件与操控",
                        source = WeChatWindowSource.UNKNOWN,
                        activeCloneSlot = WeChatSlot.UNKNOWN.wire,
                    )
                } else {
                    GuardDecision(
                        allowed = true,
                        source = WeChatWindowSource.PRIMARY_VERIFIED,
                        activeCloneSlot = WeChatSlot.PRIMARY.wire,
                        observedWechatId = verifiedPrimaryWechatId,
                        observedWechatName = verifiedPrimaryWechatName,
                        inAppAccountVerified = verifiedPrimaryWechatId.isNotBlank(),
                    )
                }
            }
            WeChatWindowSource.CLONE_B -> {
                val typing = isManagerTypingInCloneLocked(nowMs)
                GuardDecision(
                    allowed = false,
                    errorCode = if (typing) "MANAGER_CLONE_INPUT_ACTIVE" else "CLONE_WINDOW_FORBIDDEN",
                    reasonZh = if (typing) {
                        "检测到经理正在分身微信 B 输入中，已拒绝切走、点击、截图或代发"
                    } else {
                        "当前前台为分身微信 B（仅由经理操作），已拒绝截图、日志与操控"
                    },
                    source = WeChatWindowSource.CLONE_B,
                    activeCloneSlot = WeChatSlot.CLONE.wire,
                )
            }
            WeChatWindowSource.DUAL_APP_CHOOSER -> GuardDecision(
                allowed = false,
                errorCode = "DUAL_APP_CHOOSER_ACTIVE",
                reasonZh = "当前处于系统应用分身选择器，无法确认主微信 A 来源，已阻断采集",
                source = WeChatWindowSource.DUAL_APP_CHOOSER,
                activeCloneSlot = WeChatSlot.UNKNOWN.wire,
            )
            WeChatWindowSource.UNKNOWN -> GuardDecision(
                allowed = false,
                errorCode = if (isManagerTypingInUnknownLocked(nowMs)) "MANAGER_INPUT_SOURCE_UNKNOWN" else "WECHAT_SOURCE_UNKNOWN",
                reasonZh = if (WeChatInAppAccountDetector.isWeChatPackage(currentPkg)) {
                    "当前微信窗口缺少主微信 A 来源证明（同包名与角色配置不作为来源依据），已在手机本地阻断截图、事件与操控"
                } else {
                    "当前窗口处于待证失败、超时或取消后的未知状态，尚未重新观察到正常可信窗口，已在手机本地阻断截图、事件与操控"
                },
                source = WeChatWindowSource.UNKNOWN,
                activeCloneSlot = WeChatSlot.UNKNOWN.wire,
            )
            WeChatWindowSource.NON_WECHAT -> GuardDecision(
                allowed = false,
                errorCode = "WECHAT_SOURCE_UNKNOWN",
                reasonZh = "当前微信窗口缺少主微信 A 来源证明（同包名与角色配置不作为来源依据），已在手机本地阻断截图、事件与操控",
                source = WeChatWindowSource.UNKNOWN,
                activeCloneSlot = WeChatSlot.UNKNOWN.wire,
            )
        }
    }

    private fun markIsolationBlockedLocked(nowMs: Long) {
        if (nowMs > lastIsolationBlockedAtMs) {
            lastIsolationBlockedAtMs = nowMs
        }
    }

    private fun isWindowCloneSignal(w: VisibleWindowMeta): Boolean {
        val isWxPkg = WeChatInAppAccountDetector.isWeChatPackage(w.pkg)
        val isUnknownPkg = !w.rootReadable || w.pkg.isBlank()
        return w.osWindowUserMatchPrimary == false ||
            ((isWxPkg || isUnknownPkg) && WeChatInAppAccountDetector.hasCloneTitleMarker(w.windowTitle))
    }

    private fun isWindowWeChatSignal(w: VisibleWindowMeta): Boolean {
        val isWxPkg = WeChatInAppAccountDetector.isWeChatPackage(w.pkg)
        val isUnknownPkg = !w.rootReadable || w.pkg.isBlank()
        return isWxPkg || (isUnknownPkg && WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(w.windowTitle))
    }

    private fun isVerifiedCustomerLiveBaselineForBridgeTransitionLocked(
        snap: OcrConsentSnapshot,
        nowMs: Long,
    ): Boolean {
        if (snap.consentOcrMode.trim() != "live_baseline") return false
        if (snap.systemConsentConfirmed || snap.preResultSelectorDisappearedWait) return false
        val bridgeId = snap.consentActivityWindowId ?: return false
        if (bridgeId <= 0 || bridgeId !in snap.confirmedBridgeWindowIds) return false
        if (consentTransitionStage != OcrConsentTransitionStage.SUSPENDED_BRIDGE) return false
        if (snap.projectionDialogId != null || snap.confirmedProjectionWindowIds.isNotEmpty()) return false
        if (snap.expectedWindowId <= 0) return false
        if (snap.currentSource != WeChatWindowSource.PRIMARY_VERIFIED || !snap.verifiedPrimaryByOcr) return false
        if (snap.verifiedPrimaryWindowId == null || snap.verifiedPrimaryWindowId != snap.expectedWindowId) return false
        val expectedBoundId = config.boundWechatId.trim()
        if (expectedBoundId.isBlank() ||
            snap.boundWechatId != expectedBoundId ||
            snap.verifiedPrimaryWechatId != expectedBoundId
        ) {
            return false
        }
        if (snap.subscriptionId != config.subscriptionId.trim() ||
            snap.bindingVersion != config.bindingVersion ||
            snap.managedProfileActive != config.managedProfileActive
        ) {
            return false
        }
        if (snap.pendingVerificationFlow?.flowId.orEmpty() != pendingVerificationFlow?.flowId.orEmpty()) return false
        if (snap.verificationEpoch != contactVerificationEpoch) return false
        val contact = snap.verifiedContactSession ?: return false
        if (contact.primaryWechatId != expectedBoundId) return false
        if (contact.windowId > 0 && contact.windowId != snap.expectedWindowId) return false
        if (contact.isLocalExpired(nowMs) || contact.isServerReceiptExpired(nowMs)) {
            return false
        }
        if (inAppAccountSwitched ||
            currentSource == WeChatWindowSource.CLONE_B ||
            currentSource == WeChatWindowSource.DUAL_APP_CHOOSER
        ) {
            return false
        }
        if (nowMs < snap.createdAtMs || nowMs > snap.expiresAtMs) return false
        val floor = snap.transientMonotonicFloorMs
        if (floor != null && nowMs < floor) return false
        return true
    }

    private fun canEnterOrContinueBridgeToSystemPendingLocked(
        snap: OcrConsentSnapshot,
        visibleWindows: List<VisibleWindowMeta>,
        fallbackPkg: String,
        fallbackActivity: String,
        fallbackWindowId: Int,
        nowMs: Long,
        hasReadableNodes: Boolean,
    ): Boolean {
        if (!isVerifiedCustomerLiveBaselineForBridgeTransitionLocked(snap, nowMs)) return false
        if (hasReadableNodes || visibleWindows.size != 1) return false
        val sole = visibleWindows.single()
        if (sole.rootReadable || sole.windowId <= 0 || !sole.isFocused || sole.isDialog) return false
        if (sole.windowId == snap.expectedWindowId ||
            sole.windowId == snap.consentActivityWindowId ||
            sole.windowId in snap.confirmedBridgeWindowIds
        ) {
            return false
        }
        if (sole.osWindowUserMatchPrimary == false || isWindowCloneSignal(sole)) return false
        if (WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(sole.windowTitle) ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(sole.windowTitle) ||
            WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(
                activity = fallbackActivity,
                windowTitle = sole.windowTitle,
            )
        ) {
            return false
        }
        val solePkg = sole.pkg.trim()
        if (solePkg.isNotEmpty() && solePkg != "com.android.systemui") return false
        val cleanFallbackPkg = fallbackPkg.trim()
        if (cleanFallbackPkg.isNotEmpty() && cleanFallbackPkg != "com.android.systemui") return false
        if (fallbackWindowId > 0 && fallbackWindowId != sole.windowId) return false
        val cleanAct = fallbackActivity.trim()
        if (WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(cleanAct, emptyList())) return false
        if (cleanAct.isNotEmpty() &&
            !WeChatInAppAccountDetector.isTrustedSystemProjectionConsentWindow(
                pkg = "com.android.systemui",
                activity = cleanAct,
                windowTitle = sole.windowTitle,
                projectionControlsPresent = false,
            ) &&
            !cleanAct.contains("Dialog", ignoreCase = true)
        ) {
            return false
        }
        return when (snap.activeTransientOrigin) {
            OcrTransientWindowOrigin.NONE -> snap.transientUnreadableWindowId == null
            OcrTransientWindowOrigin.EXPECTED_PRIMARY -> snap.transientUnreadableWindowId == snap.expectedWindowId
            OcrTransientWindowOrigin.BRIDGE_TO_SYSTEM_PENDING -> snap.transientUnreadableWindowId == sole.windowId
            OcrTransientWindowOrigin.CONFIRMED_SYSTEM -> false
        }
    }

    private fun deferBridgeToSystemPendingLocked(
        snap: OcrConsentSnapshot,
        soleUnregCandidate: VisibleWindowMeta,
        nowMs: Long,
        transientStartMs: Long,
    ): GuardDecision? {
        val isNewInterval = snap.transientUnreadableStartedAtMs == null
        val isNewOrigin = snap.activeTransientOrigin != OcrTransientWindowOrigin.BRIDGE_TO_SYSTEM_PENDING
        val nextSeq = if (isNewInterval || isNewOrigin) snap.transientDeferralSeq + 1L else snap.transientDeferralSeq
        val currentIntervalOrigin = OcrTransientWindowOrigin.BRIDGE_TO_SYSTEM_PENDING
        val diagOrigin = if (snap.transientUnreadableOrigin == OcrTransientWindowOrigin.NONE) {
            currentIntervalOrigin
        } else {
            snap.transientUnreadableOrigin
        }
        val floor = snap.transientMonotonicFloorMs?.let { maxOf(it, nowMs) } ?: maxOf(transientStartMs, nowMs)
        if (isNewInterval && liveTimingState.consentSessionId == snap.consentSessionId && liveTimingState.firstTransientAtMs == null) {
            liveTimingState = liveTimingState.copy(firstTransientAtMs = transientStartMs)
        }
        pendingOcrConsentSnapshot = snap.copy(
            transientUnreadableStartedAtMs = transientStartMs,
            transientUnreadableWindowId = soleUnregCandidate.windowId,
            activeTransientOrigin = currentIntervalOrigin,
            transientUnreadableOrigin = diagOrigin,
            transientMonotonicFloorMs = floor,
            transientDeferralSeq = nextSeq,
            preResultSelectorDisappearedWait = false,
            requiresSoleReadablePrimaryOnRestore = true,
            requiresConfirmedSystemProjectionOnRestore = true,
        )
        clearPrimaryVerificationLocked()
        lastObservedNodes = emptyList()
        currentImeVisible = false
        currentFocusedEditable = false
        currentPkg = soleUnregCandidate.pkg.trim()
        currentActivity = ""
        currentWindowId = soleUnregCandidate.windowId
        currentSource = WeChatWindowSource.UNKNOWN
        return suspendedDecisionLocked(nowMs)
    }

    private fun canDeferExpectedPrimaryUnreadableLocked(
        snap: OcrConsentSnapshot?,
        visibleWindows: List<VisibleWindowMeta>,
        fallbackPkg: String,
        fallbackActivity: String,
        fallbackWindowId: Int,
        nowMs: Long,
        triggerPath: OcrConsentTriggerPath,
        hasReadableNodes: Boolean,
    ): Boolean {
        if (snap == null) return false
        if (snap.activeTransientOrigin == OcrTransientWindowOrigin.BRIDGE_TO_SYSTEM_PENDING) return false
        if (nowMs !in snap.createdAtMs..snap.expiresAtMs) return false
        val floor = snap.transientMonotonicFloorMs
        if (floor != null && nowMs < floor) return false
        if (snap.expectedWindowId <= 0) return false
        val sole = visibleWindows.singleOrNull() ?: return false
        if (sole.rootReadable || sole.isDialog || sole.windowId != snap.expectedWindowId) return false
        if (snap.consentActivityWindowId == null &&
            snap.confirmedBridgeWindowIds.isEmpty() &&
            snap.confirmedProjectionWindowIds.isEmpty()
        ) {
            return false
        }
        if (fallbackWindowId > 0 && fallbackWindowId != snap.expectedWindowId) return false
        val cleanFallbackPkg = fallbackPkg.trim()
        val pkgAllowed = when {
            WeChatInAppAccountDetector.isWeChatPackage(cleanFallbackPkg) -> true
            cleanFallbackPkg.isEmpty() -> {
                triggerPath == OcrConsentTriggerPath.PASSIVE_PROBE &&
                    !hasReadableNodes &&
                    sole.isFocused &&
                    snap.currentSource == WeChatWindowSource.PRIMARY_VERIFIED &&
                    snap.verifiedPrimaryWindowId == snap.expectedWindowId &&
                    snap.verifiedPrimaryWechatId.isNotBlank() &&
                    (snap.verifiedContactSession == null ||
                        snap.verifiedContactSession.windowId <= 0 ||
                        snap.verifiedContactSession.windowId == snap.expectedWindowId)
            }
            else -> false
        }
        if (!pkgAllowed) return false
        if (sole.pkg.isNotBlank() && !WeChatInAppAccountDetector.isWeChatPackage(sole.pkg)) return false
        if (sole.osWindowUserMatchPrimary == false || isWindowCloneSignal(sole)) return false
        if (WeChatInAppAccountDetector.hasCloneTitleMarker(sole.windowTitle)) return false
        if (WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(activity = fallbackActivity, windowTitle = sole.windowTitle)) {
            return false
        }
        if (WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(fallbackActivity, emptyList())) return false
        if (inAppAccountSwitched ||
            currentSource == WeChatWindowSource.CLONE_B ||
            currentSource == WeChatWindowSource.DUAL_APP_CHOOSER
        ) {
            return false
        }
        if (snap.transientUnreadableWindowId != null && snap.transientUnreadableWindowId != sole.windowId) {
            return false
        }
        return true
    }

    private fun assessVisibleWindowsLocked(
        visibleWindows: List<VisibleWindowMeta>,
        fallbackPkg: String,
        nowMs: Long,
        isDualChooserNodes: Boolean = false,
        fallbackActivity: String = "",
        fallbackWindowId: Int = -1,
        allowTransientSuspensionDeferral: Boolean = false,
        triggerPath: OcrConsentTriggerPath = OcrConsentTriggerPath.NONE,
        hasReadableNodes: Boolean = false,
    ): GuardDecision? {
        if (visibleWindows.isEmpty()) {
            val activeSnap = pendingOcrConsentSnapshot
            if (activeSnap != null && activeSnap.activeTransientOrigin == OcrTransientWindowOrigin.BRIDGE_TO_SYSTEM_PENDING) {
                discardConsentLocked(
                    code = "UNREADABLE_WINDOW",
                    ownership = OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE,
                    eventKind = OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT,
                    triggerPath = triggerPath,
                    visible = visibleWindows,
                    eventWindowId = fallbackWindowId,
                )
                invalidateContinuityVerificationLocked(bumpEpoch = true)

                clearPrimaryForTransientTransitionLocked(nowMs)

                lastObservedNodes = emptyList()
                currentSource = WeChatWindowSource.UNKNOWN
                markIsolationBlockedLocked(nowMs)
                return GuardDecision(
                    allowed = false,
                    errorCode = "WECHAT_SOURCE_UNKNOWN",
                    reasonZh = "待证系统授权窗消失且未完成同窗强证据确认，已中止本轮授权",
                    source = WeChatWindowSource.UNKNOWN,
                    activeCloneSlot = WeChatSlot.UNKNOWN.wire,
                )
            }
            return null
        }
        expireTransientDeferralIfNeededLocked(
            nowMs = nowMs,
            eventKind = OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT,
            triggerPath = triggerPath,
            visible = visibleWindows,
            eventWindowId = fallbackWindowId,
        )?.let { return it }
        if (visibleWindows.any { isWindowCloneSignal(it) }) {
            discardConsentLocked(
                code = "CLONE",
                ownership = OcrConsentWindowOwnership.CLONE_OR_CHOOSER,
                eventKind = OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT,
                triggerPath = triggerPath,
                visible = visibleWindows,
                eventWindowId = fallbackWindowId,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)

            clearPrimaryForTransientTransitionLocked(nowMs)

            currentPkg = WECHAT_PACKAGE
            currentSource = WeChatWindowSource.CLONE_B
            markIsolationBlockedLocked(nowMs)
            val typing = isManagerTypingInCloneLocked(nowMs)
            return GuardDecision(
                allowed = false,
                errorCode = if (typing) "MANAGER_CLONE_INPUT_ACTIVE" else "CLONE_WINDOW_FORBIDDEN",
                reasonZh = if (typing) {
                    "检测到经理正在分身微信 B 输入中，已拒绝切走、点击、截图或代发"
                } else {
                    "检测到分身微信 B 窗口可见（仅由经理手动操作），已在手机本地阻断客服采集与操控"
                },
                source = WeChatWindowSource.CLONE_B,
                activeCloneSlot = WeChatSlot.CLONE.wire,
            )
        }
        if (isDualChooserNodes) return null
        val wechatWindows = visibleWindows.filter { isWindowWeChatSignal(it) }
        val unknownWindows = visibleWindows.filter { !it.rootReadable || it.pkg.isBlank() }
        if (unknownWindows.isNotEmpty() && (
                wechatWindows.isNotEmpty() ||
                    visibleWindows.size > 1 ||
                    WeChatInAppAccountDetector.isWeChatPackage(fallbackPkg) ||
                    WeChatInAppAccountDetector.isWeChatPackage(currentPkg) ||
                    fallbackPkg.isBlank() ||
                    currentSource == WeChatWindowSource.UNKNOWN ||
                    dualWeChatPresentLocked() ||
                    pendingOcrConsentSnapshot != null
                )
        ) {
            val snap = pendingOcrConsentSnapshot
            val solePrimaryCandidate = if (allowTransientSuspensionDeferral && snap != null && visibleWindows.size == 1) {
                visibleWindows.singleOrNull()
            } else {
                null
            }
            val canDeferExpectedPrimaryUnreadable = allowTransientSuspensionDeferral &&
                canDeferExpectedPrimaryUnreadableLocked(
                    snap = snap,
                    visibleWindows = visibleWindows,
                    fallbackPkg = fallbackPkg,
                    fallbackActivity = fallbackActivity,
                    fallbackWindowId = fallbackWindowId,
                    nowMs = nowMs,
                    triggerPath = triggerPath,
                    hasReadableNodes = hasReadableNodes,
                )
            val transientStartMs = snap?.transientUnreadableStartedAtMs ?: nowMs
            val withinTransientGrace = snap != null &&
                nowMs >= transientStartMs &&
                (nowMs - transientStartMs) <= OCR_CONSENT_TRANSIENT_UNREADABLE_GRACE_MS
            if (canDeferExpectedPrimaryUnreadable && withinTransientGrace) {
                val isNewInterval = snap!!.transientUnreadableStartedAtMs == null
                val nextSeq = if (isNewInterval) snap.transientDeferralSeq + 1L else snap.transientDeferralSeq
                val currentIntervalOrigin = OcrTransientWindowOrigin.EXPECTED_PRIMARY
                val diagOrigin = snap.transientUnreadableOrigin.takeIf { it != OcrTransientWindowOrigin.NONE }
                    ?: currentIntervalOrigin
                val floor = snap.transientMonotonicFloorMs?.let { maxOf(it, nowMs) } ?: maxOf(transientStartMs, nowMs)
                if (isNewInterval && liveTimingState.consentSessionId == snap.consentSessionId && liveTimingState.firstTransientAtMs == null) {
                    liveTimingState = liveTimingState.copy(firstTransientAtMs = transientStartMs)
                }
                pendingOcrConsentSnapshot = snap.copy(
                    transientUnreadableStartedAtMs = transientStartMs,
                    transientUnreadableWindowId = solePrimaryCandidate!!.windowId,
                    activeTransientOrigin = currentIntervalOrigin,
                    transientUnreadableOrigin = diagOrigin,
                    transientMonotonicFloorMs = floor,
                    transientDeferralSeq = nextSeq,
                    preResultSelectorDisappearedWait = false,
                )
                clearPrimaryVerificationLocked()
                currentPkg = WECHAT_PACKAGE
                if (fallbackActivity.isNotBlank()) currentActivity = fallbackActivity
                currentWindowId = solePrimaryCandidate.windowId
                currentSource = WeChatWindowSource.UNKNOWN
                return suspendedDecisionLocked(nowMs)
            }
            val canDeferBridgePending = allowTransientSuspensionDeferral &&
                snap != null &&
                !canDeferExpectedPrimaryUnreadable &&
                withinTransientGrace &&
                canEnterOrContinueBridgeToSystemPendingLocked(
                    snap = snap,
                    visibleWindows = visibleWindows,
                    fallbackPkg = fallbackPkg,
                    fallbackActivity = fallbackActivity,
                    fallbackWindowId = fallbackWindowId,
                    nowMs = nowMs,
                    hasReadableNodes = hasReadableNodes,
                )
            if (canDeferBridgePending) {
                return deferBridgeToSystemPendingLocked(
                    snap = snap!!,
                    soleUnregCandidate = visibleWindows.single(),
                    nowMs = nowMs,
                    transientStartMs = transientStartMs,
                )
            }
            val deferUnreadableDuringOcrPrepare = WeChatIsolationController.isPrepareFlowActive() &&
                verifiedPrimaryByOcr &&
                !inAppAccountSwitched &&
                visibleWindows.size == 1 &&
                wechatWindows.size == 1 &&
                WeChatInAppAccountDetector.isWeChatPackage(wechatWindows.single().pkg) &&
                wechatWindows.single().osWindowUserMatchPrimary != false &&
                !WeChatInAppAccountDetector.hasCloneTitleMarker(wechatWindows.single().windowTitle) &&
                WeChatInAppAccountDetector.isWeChatPackage(fallbackPkg) &&
                !isDualChooserNodes
            if (deferUnreadableDuringOcrPrepare) {
                // Transient empty a11y root during WeChat activity transitions in controlled profile
                // recheck: keep original verified primary window binding and contact receipt intact,
                // never implicitly switch binding to this unreadable window, and still block actions
                // until confirmAuthorizedProfileRecheckWindow() explicitly confirms the new window.
                lastObservedNodes = emptyList()
                return GuardDecision(
                    allowed = false,
                    errorCode = "WECHAT_WINDOW_TRANSITION_UNVERIFIED",
                    reasonZh = "受控资料页复核转场中窗口无障碍节点暂不可读，已保留原主号核验绑定并暂停自动操作",
                    source = WeChatWindowSource.UNKNOWN,
                    activeCloneSlot = WeChatSlot.PRIMARY.wire,
                )
            }
            val soleUnreadableCandidate = visibleWindows.singleOrNull()
            val canDeferConfirmedOcrSessionTransition = soleUnreadableCandidate != null &&
                !isDualChooserNodes &&
                !soleUnreadableCandidate.isDialog &&
                !isWindowCloneSignal(soleUnreadableCandidate) &&
                soleUnreadableCandidate.osWindowUserMatchPrimary != false &&
                (WeChatInAppAccountDetector.isWeChatPackage(soleUnreadableCandidate.pkg) ||
                    (soleUnreadableCandidate.pkg.isBlank() && WeChatInAppAccountDetector.isWeChatPackage(fallbackPkg))) &&
                hasTransferableConfirmedOcrContactSessionLocked(nowMs)
            if (canDeferConfirmedOcrSessionTransition) {
                val startMs = if (ocrSessionUnreadableDeferStartMs > 0L) ocrSessionUnreadableDeferStartMs else nowMs
                if (nowMs >= startMs && (nowMs - startMs) <= 2_000L) {
                    ocrSessionUnreadableDeferStartMs = startMs
                    lastObservedNodes = emptyList()
                    return GuardDecision(
                        allowed = false,
                        errorCode = "WECHAT_WINDOW_TRANSITION_UNVERIFIED",
                        reasonZh = "主微信页面返回转场中窗口无障碍节点暂不可读，已保留原主号核验绑定并暂停当前帧自动操作",
                        source = WeChatWindowSource.UNKNOWN,
                        activeCloneSlot = WeChatSlot.PRIMARY.wire,
                    )
                }
            }
            ocrSessionUnreadableDeferStartMs = 0L
            val vsSnap = pendingOcrConsentSnapshot
            if (vsSnap != null && vsSnap.consentOcrMode.trim() == "verify_step" &&
                vsSnap.systemConsentConfirmed &&
                visibleWindows.size == 1 &&
                solePrimaryCandidate != null &&
                solePrimaryCandidate.windowId == vsSnap.expectedWindowId
            ) {
                lastObservedNodes = emptyList()
                return suspendedDecisionLocked(nowMs)
            }
            discardConsentLocked(
                code = "UNREADABLE_WINDOW",
                ownership = OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE,
                eventKind = OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT,
                triggerPath = triggerPath,
                visible = visibleWindows,
                eventWindowId = fallbackWindowId,
                nowMs = nowMs,
            )
            // Single unreadable window may be a legitimate WeChat activity transition;
            // multi-window / WeChat+overlay combinations must terminate active continuity immediately.
            if (visibleWindows.size > 1 || wechatWindows.size > 1) {
                invalidateContinuityVerificationLocked(bumpEpoch = true)
            }
            clearPrimaryForTransientTransitionLocked(nowMs)
            if (wechatWindows.isNotEmpty()) currentPkg = WECHAT_PACKAGE
            currentSource = WeChatWindowSource.UNKNOWN
            markIsolationBlockedLocked(nowMs)
            return GuardDecision(
                allowed = false,
                errorCode = "WECHAT_SOURCE_UNKNOWN",
                reasonZh = "检测到身份不明或跨用户隔离窗口，无法排除分身微信 B，已在本地保守阻断",
                source = WeChatWindowSource.UNKNOWN,
                activeCloneSlot = WeChatSlot.UNKNOWN.wire,
            )
        }
        if (wechatWindows.size > 1) {
            if (resolveTranslucentPickerWindowLocked(nowMs, visibleWindows, fallbackActivity.ifBlank { currentActivity }) != null) {
                return null
            }
            discardConsentLocked(
                code = "MULTIPLE_WINDOWS",
                ownership = OcrConsentWindowOwnership.MULTIPLE_WECHAT,
                eventKind = OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT,
                triggerPath = triggerPath,
                visible = visibleWindows,
                eventWindowId = fallbackWindowId,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)

            clearPrimaryForTransientTransitionLocked(nowMs)

            currentPkg = WECHAT_PACKAGE
            currentSource = WeChatWindowSource.UNKNOWN
            markIsolationBlockedLocked(nowMs)
            return GuardDecision(
                allowed = false,
                errorCode = "WECHAT_SOURCE_UNKNOWN",
                reasonZh = "检测到多个微信窗口同时可见，无法确认单一主微信 A，已在本地阻断采集与操控",
                source = WeChatWindowSource.UNKNOWN,
                activeCloneSlot = WeChatSlot.UNKNOWN.wire,
            )
        }
        if (wechatWindows.size == 1 && visibleWindows.size > 1) {
            discardConsentLocked(
                code = "MULTIPLE_WINDOWS",
                ownership = OcrConsentWindowOwnership.UNEXPECTED_APP,
                eventKind = OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT,
                triggerPath = triggerPath,
                visible = visibleWindows,
                eventWindowId = fallbackWindowId,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)

            clearPrimaryForTransientTransitionLocked(nowMs)

            currentPkg = WECHAT_PACKAGE
            currentSource = WeChatWindowSource.UNKNOWN
            markIsolationBlockedLocked(nowMs)
            return GuardDecision(
                allowed = false,
                errorCode = "WECHAT_SOURCE_UNKNOWN",
                reasonZh = "检测到多窗口或浮窗与微信同时可见，无法确认单一主微信 A 隔离边界，已在本地阻断采集与操控",
                source = WeChatWindowSource.UNKNOWN,
                activeCloneSlot = WeChatSlot.UNKNOWN.wire,
            )
        }
        val curSnap = pendingOcrConsentSnapshot
        if (curSnap != null && curSnap.activeTransientOrigin == OcrTransientWindowOrigin.BRIDGE_TO_SYSTEM_PENDING) {
            discardConsentLocked(
                code = "UNREADABLE_WINDOW",
                ownership = OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE,
                eventKind = OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT,
                triggerPath = triggerPath,
                visible = visibleWindows,
                eventWindowId = fallbackWindowId,
            )
            invalidateContinuityVerificationLocked(bumpEpoch = true)

            clearPrimaryForTransientTransitionLocked(nowMs)

            lastObservedNodes = emptyList()
            currentSource = WeChatWindowSource.UNKNOWN
            markIsolationBlockedLocked(nowMs)
            return GuardDecision(
                allowed = false,
                errorCode = "WECHAT_SOURCE_UNKNOWN",
                reasonZh = "待证系统授权窗未完成同窗强证据确认，已中止本轮授权",
                source = WeChatWindowSource.UNKNOWN,
                activeCloneSlot = WeChatSlot.UNKNOWN.wire,
            )
        }
        if (curSnap != null &&
            (curSnap.transientUnreadableStartedAtMs != null || curSnap.transientUnreadableWindowId != null) &&
            unknownWindows.isEmpty() &&
            wechatWindows.size == 1 &&
            visibleWindows.size == 1 &&
            wechatWindows.single().rootReadable &&
            wechatWindows.single().windowId == curSnap.expectedWindowId
        ) {
            pendingOcrConsentSnapshot = clearTransientUnreadableWithPrimaryProofLocked(curSnap, nowMs, triggerPath)
        }
        ocrSessionUnreadableDeferStartMs = 0L
        return null
    }

    private fun dualWeChatPresentLocked(): Boolean {
        return profileProbe.cloneProfileDetected ||
            profileProbe.profilesWithWeChatCount > 1 ||
            foreignNotificationObserved ||
            dualAppChooserObserved
    }

    private fun hasPermanentConfirmedPrimaryLocked(nowMs: Long): Boolean {
        val boundId = config.boundWechatId.trim()
        if (boundId.isBlank() || inAppAccountSwitched) return false
        val cfgSnap = config.toBindingSnapshot()
        if (permanentPrimaryWechatId != boundId || !permanentBindingSnapshot.matches(cfgSnap)) return false
        return permanentContactsByKey.values.any { s ->
            s.serverVerificationId.isNotBlank() &&
                s.primaryWechatId == boundId &&
                s.matchesBindingSnapshot(cfgSnap) &&
                !s.isServerReceiptExpired(nowMs)
        }
    }

    private fun isMeTabProofWithinConfigTtlLocked(nowMs: Long): Boolean {
        val elapsed = nowMs - verifiedPrimaryAtMs
        if (elapsed < 0L) return false
        if (isPermanentVerificationExpiry(config.meTabProofTtlMs) || elapsed <= config.meTabProofTtlMs) {
            return true
        }
        return hasPermanentConfirmedPrimaryLocked(nowMs)
    }

    private fun permanentContactKey(role: ContactVerificationRole, stableContactId: String): String =
        "${role.wire}:${stableContactId.trim()}"

    private fun clearPermanentVerificationVaultLocked() {
        permanentPrimaryWechatId = ""
        permanentPrimaryWechatName = ""
        permanentPrimaryByOcr = false
        permanentPrimaryVerifiedAtMs = 0L
        permanentBindingSnapshot = WeChatBindingSnapshot()
        permanentContactsByKey.clear()
        verifiedContactsByStableId.clear()
    }

    private fun recordPermanentVerifiedContactLocked(session: VerifiedContactSession, nowMs: Long) {
        if (session.serverVerificationId.isBlank() || session.stableContactId.isBlank()) return
        val boundId = config.boundWechatId.trim()
        if (boundId.isBlank() || session.primaryWechatId != boundId) return
        val snap = WeChatBindingSnapshot(
            subscriptionId = session.subscriptionId.trim(),
            bindingVersion = session.bindingVersion?.takeIf { it > 0 },
            managedProfileActive = session.managedProfileActive,
        )
        if (!snap.matches(config.toBindingSnapshot())) return
        if (permanentPrimaryWechatId != boundId || !permanentBindingSnapshot.matches(snap)) {
            permanentContactsByKey.clear()
        }
        permanentPrimaryWechatId = boundId
        if (verifiedPrimaryWechatName.isNotBlank()) {
            permanentPrimaryWechatName = verifiedPrimaryWechatName
        }
        permanentPrimaryByOcr = verifiedPrimaryByOcr || session.sourceProof == SOURCE_PROOF_OCR_CONTACT_PROFILE
        permanentPrimaryVerifiedAtMs = if (verifiedPrimaryAtMs > 0L) verifiedPrimaryAtMs else nowMs
        permanentBindingSnapshot = snap
        permanentContactsByKey[permanentContactKey(session.role, session.stableContactId)] = session.copy(windowId = -1)
    }

    private fun hasPermanentVerifiedOcrContactLocked(nowMs: Long): Boolean {
        val boundId = config.boundWechatId.trim()
        if (boundId.isBlank() || inAppAccountSwitched) return false
        val cfgSnap = config.toBindingSnapshot()
        if (permanentPrimaryWechatId != boundId || !permanentBindingSnapshot.matches(cfgSnap)) return false
        return permanentContactsByKey.values.any { s ->
            s.sourceProof == SOURCE_PROOF_OCR_CONTACT_PROFILE &&
                s.serverVerificationId.isNotBlank() &&
                s.primaryWechatId == boundId &&
                s.matchesBindingSnapshot(cfgSnap) &&
                !s.isServerReceiptExpired(nowMs)
        }
    }

    fun exportPermanentVerificationVault(): PermanentVerificationVaultSnapshot? = synchronized(lock) {
        val boundId = config.boundWechatId.trim()
        val cfgSnap = config.toBindingSnapshot()
        if (boundId.isBlank() || inAppAccountSwitched ||
            permanentPrimaryWechatId != boundId || !permanentBindingSnapshot.matches(cfgSnap)
        ) {
            return@synchronized null
        }
        val validContacts = permanentContactsByKey.values.filter { s ->
            s.serverVerificationId.isNotBlank() &&
                s.primaryWechatId == boundId &&
                s.matchesBindingSnapshot(cfgSnap)
        }
        PermanentVerificationVaultSnapshot(
            primaryWechatId = permanentPrimaryWechatId,
            primaryWechatName = permanentPrimaryWechatName,
            primaryByOcr = permanentPrimaryByOcr,
            primaryVerifiedAtMs = permanentPrimaryVerifiedAtMs,
            subscriptionId = cfgSnap.cleanSubscriptionId,
            bindingVersion = cfgSnap.validBindingVersion,
            managedProfileActive = cfgSnap.managedProfileActive,
            contacts = validContacts,
        )
    }

    fun hydratePermanentVerificationVault(vault: PermanentVerificationVaultSnapshot): Boolean = synchronized(lock) {
        val boundId = config.boundWechatId.trim()
        val cfgSnap = config.toBindingSnapshot()
        val vaultSnap = WeChatBindingSnapshot(
            subscriptionId = vault.subscriptionId.trim(),
            bindingVersion = vault.bindingVersion?.takeIf { it > 0 },
            managedProfileActive = vault.managedProfileActive,
        )
        if (boundId.isBlank() || inAppAccountSwitched ||
            vault.primaryWechatId.trim() != boundId || !vaultSnap.matches(cfgSnap)
        ) {
            return@synchronized false
        }
        permanentPrimaryWechatId = boundId
        permanentPrimaryWechatName = vault.primaryWechatName
        permanentPrimaryByOcr = vault.primaryByOcr
        permanentPrimaryVerifiedAtMs = vault.primaryVerifiedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        permanentBindingSnapshot = cfgSnap
        for (c in vault.contacts) {
            if (c.serverVerificationId.isNotBlank() &&
                c.primaryWechatId == boundId &&
                c.matchesBindingSnapshot(cfgSnap)
            ) {
                val key = permanentContactKey(c.role, c.stableContactId)
                if (!permanentContactsByKey.containsKey(key)) {
                    permanentContactsByKey[key] = c.copy(windowId = -1)
                }
            }
        }
        true
    }

    fun removePermanentVerifiedContact(
        role: ContactVerificationRole,
        stableContactId: String,
    ): Boolean = synchronized(lock) {
        val key = permanentContactKey(role, stableContactId)
        val removed = permanentContactsByKey.remove(key) != null
        verifiedContactsByStableId.remove(stableContactId.trim())
        if (verifiedContactSession?.role == role && verifiedContactSession?.stableContactId == stableContactId.trim()) {
            verifiedContactSession = null
            verifiedStableContactIdAvailable = false
            liveReceptionContinuityActive = false
        }
        removed
    }

    fun hasPermanentPrimaryProof(nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS): Boolean = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        hasPermanentConfirmedPrimaryLocked(nowMs)
    }

    fun hasAnyPermanentVerifiedContacts(nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS): Boolean = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        val boundId = config.boundWechatId.trim()
        val cfgSnap = config.toBindingSnapshot()
        if (boundId.isBlank() || inAppAccountSwitched ||
            permanentPrimaryWechatId != boundId || !permanentBindingSnapshot.matches(cfgSnap)
        ) {
            return@synchronized false
        }
        permanentContactsByKey.values.any { s ->
            s.serverVerificationId.isNotBlank() &&
                s.primaryWechatId == boundId &&
                s.matchesBindingSnapshot(cfgSnap) &&
                !s.isServerReceiptExpired(nowMs)
        }
    }

    fun findPermanentVerifiedContact(
        role: ContactVerificationRole,
        stableContactId: String,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): VerifiedContactSession? = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveWallNow(nowMs)
        val boundId = config.boundWechatId.trim()
        val cfgSnap = config.toBindingSnapshot()
        if (boundId.isBlank() || inAppAccountSwitched ||
            permanentPrimaryWechatId != boundId || !permanentBindingSnapshot.matches(cfgSnap)
        ) {
            return@synchronized null
        }
        val cand = permanentContactsByKey[permanentContactKey(role, stableContactId)] ?: return@synchronized null
        if (cand.serverVerificationId.isBlank() ||
            cand.primaryWechatId != boundId ||
            !cand.matchesBindingSnapshot(cfgSnap) ||
            cand.isServerReceiptExpired(nowMs)
        ) {
            return@synchronized null
        }
        cand
    }

    fun countPermanentContactsByDisplayTitle(
        displayTitle: String,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): Int = synchronized(lock) {
        val clean = displayTitle.trim()
        if (clean.isEmpty()) return@synchronized 0
        val resolvedNow = resolveWallNow(nowMs)
        val boundId = config.boundWechatId.trim()
        val cfgSnap = config.toBindingSnapshot()
        if (boundId.isBlank() || inAppAccountSwitched ||
            permanentPrimaryWechatId != boundId || !permanentBindingSnapshot.matches(cfgSnap)
        ) {
            return@synchronized 0
        }
        permanentContactsByKey.values.count { cand ->
            cand.serverVerificationId.isNotBlank() &&
                cand.primaryWechatId == boundId &&
                cand.matchesBindingSnapshot(cfgSnap) &&
                !cand.isServerReceiptExpired(resolvedNow) &&
                WeChatInAppAccountDetector.titlesMatch(cand.displayTitle, clean)
        }
    }

    fun isContactAlreadyPermanentlyVerified(
        role: ContactVerificationRole,
        expectedStableContactId: String,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): Boolean = synchronized(lock) {
        val sid = expectedStableContactId.trim()
        if (sid.isEmpty()) return@synchronized false
        val resolvedNow = resolveWallNow(nowMs)
        val boundId = config.boundWechatId.trim()
        val cfgSnap = config.toBindingSnapshot()
        if (boundId.isBlank() || inAppAccountSwitched ||
            permanentPrimaryWechatId != boundId || !permanentBindingSnapshot.matches(cfgSnap)
        ) {
            return@synchronized false
        }
        permanentContactsByKey.values.any { cand ->
            cand.role == role &&
                cand.stableContactId == sid &&
                cand.serverVerificationId.isNotBlank() &&
                cand.primaryWechatId == boundId &&
                cand.matchesBindingSnapshot(cfgSnap) &&
                !cand.isServerReceiptExpired(resolvedNow)
        }
    }

    fun findUniquePermanentContactByDisplayTitle(
        displayTitle: String,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): VerifiedContactSession? = synchronized(lock) {
        val clean = displayTitle.trim()
        if (clean.isEmpty()) return@synchronized null
        val resolvedNow = resolveWallNow(nowMs)
        val boundId = config.boundWechatId.trim()
        val cfgSnap = config.toBindingSnapshot()
        if (boundId.isBlank() || inAppAccountSwitched ||
            permanentPrimaryWechatId != boundId || !permanentBindingSnapshot.matches(cfgSnap)
        ) {
            return@synchronized null
        }
        val matches = permanentContactsByKey.values.filter { cand ->
            cand.serverVerificationId.isNotBlank() &&
                cand.primaryWechatId == boundId &&
                cand.matchesBindingSnapshot(cfgSnap) &&
                !cand.isServerReceiptExpired(resolvedNow) &&
                WeChatInAppAccountDetector.titlesMatch(cand.displayTitle, clean)
        }
        matches.singleOrNull()
    }

    fun restorePermanentPrimaryOnSoleWindow(
        windowId: Int,
        osWindowUserMatchPrimary: Boolean?,
        visibleWindows: List<VisibleWindowMeta>,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): Boolean = synchronized(lock) {
        val resolvedNow = resolveWallNow(nowMs)
        if (windowId <= 0 || inAppAccountSwitched || osWindowUserMatchPrimary == false ||
            currentSource == WeChatWindowSource.CLONE_B ||
            currentSource == WeChatWindowSource.DUAL_APP_CHOOSER ||
            pendingOcrConsentSnapshot != null || activeContinuityVerification != null
        ) {
            return@synchronized false
        }
        val single = visibleWindows.singleOrNull() ?: return@synchronized false
        if (visibleWindows.size != 1 || single.pkg != WECHAT_PACKAGE || single.windowId != windowId ||
            single.isDialog || !single.rootReadable || isWindowCloneSignal(single)
        ) {
            return@synchronized false
        }
        val boundId = config.boundWechatId.trim()
        val cfgSnap = config.toBindingSnapshot()
        if (boundId.isBlank() || permanentPrimaryWechatId != boundId || !permanentBindingSnapshot.matches(cfgSnap)) {
            return@synchronized false
        }
        if (!hasPermanentConfirmedPrimaryLocked(resolvedNow) &&
            !isPermanentVerificationExpiry(config.meTabProofTtlMs) &&
            (resolvedNow - permanentPrimaryVerifiedAtMs) !in 0..config.meTabProofTtlMs
        ) {
            return@synchronized false
        }
        currentPkg = WECHAT_PACKAGE
        currentWindowId = windowId
        verifiedPrimaryWindowId = windowId
        verifiedPrimaryWechatId = permanentPrimaryWechatId
        verifiedPrimaryWechatName = permanentPrimaryWechatName
        verifiedPrimaryAtMs = resolvedNow
        verifiedPrimaryByOcr = permanentPrimaryByOcr
        currentSource = WeChatWindowSource.PRIMARY_VERIFIED
        true
    }

    fun activatePermanentContactForSoleWindow(
        session: VerifiedContactSession,
        windowId: Int,
        osWindowUserMatchPrimary: Boolean?,
        visibleWindows: List<VisibleWindowMeta>,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): VerifiedContactSession? = synchronized(lock) {
        val resolvedNow = resolveWallNow(nowMs)
        if (!restorePermanentPrimaryOnSoleWindow(windowId, osWindowUserMatchPrimary, visibleWindows, resolvedNow)) {
            return@synchronized null
        }
        val boundId = config.boundWechatId.trim()
        val cfgSnap = config.toBindingSnapshot()
        if (session.serverVerificationId.isBlank() ||
            session.primaryWechatId != boundId ||
            !session.matchesBindingSnapshot(cfgSnap) ||
            session.isServerReceiptExpired(resolvedNow)
        ) {
            return@synchronized null
        }
        val hardCap = session.effectiveServerExpiresAtMs()
        val activated = session.copy(
            windowId = windowId,
            chatEntered = true,
            expiresAtMs = if (isPermanentVerificationExpiry(hardCap)) Long.MAX_VALUE else hardCap,
        )
        verifiedContactSession = activated
        verifiedContactsByStableId[activated.stableContactId] = activated
        verifiedStableContactIdAvailable = true
        activated
    }

    fun activatePermanentContactByChatTitleOnSoleWindow(
        chatTitle: String,
        windowId: Int,
        osWindowUserMatchPrimary: Boolean?,
        visibleWindows: List<VisibleWindowMeta>,
        preferredRole: ContactVerificationRole? = null,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): VerifiedContactSession? = synchronized(lock) {
        val cleanTitle = chatTitle.trim()
        val resolvedNow = resolveWallNow(nowMs)
        if (cleanTitle.isEmpty() || cleanTitle in setOf("微信", "WeChat") ||
            VerifiedSendOcrPolicy.hasGroupTitleMarker(cleanTitle)
        ) {
            return@synchronized null
        }
        val boundId = config.boundWechatId.trim()
        val cfgSnap = config.toBindingSnapshot()
        if (boundId.isBlank() || permanentPrimaryWechatId != boundId || !permanentBindingSnapshot.matches(cfgSnap)) {
            return@synchronized null
        }
        val allMatching = permanentContactsByKey.values.filter { cand ->
            cand.serverVerificationId.isNotBlank() &&
                cand.primaryWechatId == boundId &&
                cand.matchesBindingSnapshot(cfgSnap) &&
                !cand.isServerReceiptExpired(resolvedNow) &&
                matchesSessionTitle(cleanTitle, cand)
        }
        val candidates = if (preferredRole != null) {
            allMatching.filter { it.role == preferredRole }.ifEmpty { allMatching }
        } else {
            allMatching
        }
        val unique = candidates.singleOrNull() ?: return@synchronized null
        activatePermanentContactForSoleWindow(
            session = unique,
            windowId = windowId,
            osWindowUserMatchPrimary = osWindowUserMatchPrimary,
            visibleWindows = visibleWindows,
            nowMs = resolvedNow,
        )
    }

    private fun hasFreshMeTabProofLocked(nowMs: Long, windowId: Int): Boolean {
        if (windowId <= 0) return false
        val flow = pendingVerificationFlow
        // Once the private-chat inbound pairing anchor is confirmed for this active flow, the bound
        // primary WeChat account identity stays proven on the aligned primary u0 window (bounded by the
        // flow's own 10-min expiry) even if ColorOS system picker dialogs reset verifiedPrimaryWindowId.
        if (verifiedPrimaryByOcr &&
            verifiedPrimaryWechatId == config.boundWechatId.trim() &&
            flow != null &&
            !isPendingVerificationFlowExpiredLocked(flow, nowMs) &&
            flow.primaryWechatId == config.boundWechatId.trim() &&
            flow.chatInboundConfirmed &&
            flow.chatAnchorTitle.isNotBlank() &&
            !inAppAccountSwitched
        ) {
            return true
        }
        val storedWinId = verifiedPrimaryWindowId ?: return false
        if (storedWinId <= 0 || windowId != storedWinId) return false
        if (verifiedPrimaryWechatId.isBlank()) return false
        val baseFresh = isMeTabProofWithinConfigTtlLocked(nowMs)
        val flowGraceFresh = !baseFresh &&
            (nowMs - verifiedPrimaryAtMs) >= 0L &&
            (nowMs - verifiedPrimaryAtMs) <= PENDING_CONTACT_VERIFICATION_FLOW_TTL_MS &&
            isActiveContactVerificationPrimaryFlowLocked(nowMs)
        if (baseFresh || flowGraceFresh) {
            return true
        }
        // A server-confirmed OCR customer contact session continues to prove the bound
        // primary WeChat account on this exact window.
        val sess = verifiedContactSession
        if (verifiedPrimaryByOcr && sess != null &&
            sess.sourceProof == SOURCE_PROOF_OCR_CONTACT_PROFILE &&
            sess.serverVerificationId.isNotBlank() &&
            sess.primaryWechatId == verifiedPrimaryWechatId &&
            !sess.isServerReceiptExpired(nowMs) &&
            !sess.isLocalExpired(nowMs) &&
            (sess.windowId <= 0 || sess.windowId == windowId)
        ) {
            verifiedPrimaryAtMs = nowMs
            return true
        }
        return false
    }

    /**
     * True only while a pending contact verification flow (manager or customer) is unexpired and
     * has already bound to the configured primary WeChat account.
     */
    private fun isActiveContactVerificationPrimaryFlowLocked(nowMs: Long): Boolean {
        val flow = pendingVerificationFlow ?: return false
        if (isPendingVerificationFlowExpiredLocked(flow, nowMs)) return false
        if (flow.primaryWechatId.isBlank() || flow.primaryWechatId != config.boundWechatId.trim()) return false
        if (inAppAccountSwitched) return false
        return true
    }

    /**
     * Between explicit verification steps, WeChat opens private chat, chat info and contact profile
     * as distinct Activities (different Android accessibility windowIds). Allow primary proof to
     * follow those user-driven navigations inside primary WeChat u0 only.
     * NEVER applies during an active OCR consent suspension, MediaProjection continuation or continuity proof.
     */
    private fun canTransferWithinContactVerificationFlowLocked(
        nowMs: Long,
        cleanPkg: String,
        effectiveWindowId: Int,
        effectiveWindowTitle: String,
        osWindowUserMatchPrimary: Boolean?,
        visibleWindows: List<VisibleWindowMeta>,
        inChooser: Boolean,
        switchedScreen: Boolean,
    ): Boolean {
        if (!isActiveContactVerificationPrimaryFlowLocked(nowMs)) return false
        if (pendingOcrConsentSnapshot != null || activeContinuityVerification != null) return false
        if (currentSource != WeChatWindowSource.PRIMARY_VERIFIED || verifiedPrimaryWechatId != config.boundWechatId.trim()) return false
        val storedWin = verifiedPrimaryWindowId ?: return false
        val flowWin = pendingVerificationFlow?.windowId ?: -1
        val knownCurrentWin = currentWindowId == storedWin || (flowWin > 0 && flowWin == storedWin)
        if (storedWin <= 0 || !knownCurrentWin || effectiveWindowId <= 0 || effectiveWindowId == storedWin) return false
        if (!WeChatInAppAccountDetector.isWeChatPackage(cleanPkg)) return false
        if (osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(effectiveWindowTitle) ||
            inChooser || switchedScreen
        ) return false
        if (visibleWindows.isEmpty()) return true
        if (visibleWindows.any { w ->
                isWindowCloneSignal(w) ||
                    (!WeChatInAppAccountDetector.isWeChatPackage(w.pkg) && (w.isFocused || w.isActive || w.rootReadable))
            }
        ) return false
        val wxWins = visibleWindows.filter { isWindowWeChatSignal(it) }
        if (wxWins.size > 1) return false
        return wxWins.singleOrNull()?.windowId == effectiveWindowId
    }

    private fun transferContactVerificationFlowWindowLocked(newWindowId: Int) {
        if (newWindowId <= 0) return
        // Keep verifiedPrimaryAtMs from the original Me-tab OCR proof (no freshness extension).
        verifiedPrimaryWindowId = newWindowId
        pendingVerificationFlow = pendingVerificationFlow?.let { flow ->
            flow.copy(windowId = newWindowId)
        }
        verifiedContactSession = verifiedContactSession?.copy(windowId = newWindowId)
    }

    /**
     * After Step 2 finishes on ContactInfoUI (window A), the user or automation naturally navigates back
     * to private chat or into another primary u0 window (window B, e.g. LauncherUI) BEFORE calling
     * wechat.preparePrivateChat. Because pendingVerificationFlow was cleared when the profile session
     * was recorded, ordinary flow-transfer logic above does not apply and would drop the server-confirmed
     * OCR contact receipt.
     *
     * Narrowly carry the still-unexpired, server-confirmed OCR contact session onto a single sole foreground
     * primary u0 WeChat window. This only preserves local state for preparePrivateChat: prepareFromVerifiedOcrSession
     * and WeChatVerifiedSendOcr still require exact OCR header title == session.displayTitle and run an
     * independent in-chat profile WeChat ID recheck before any text is entered or sent.
     */
    private fun hasTransferableConfirmedOcrContactSessionLocked(nowMs: Long): Boolean {
        if (pendingVerificationFlow != null || pendingOcrConsentSnapshot != null || activeContinuityVerification != null) {
            return false
        }
        if (inAppAccountSwitched || currentSource != WeChatWindowSource.PRIMARY_VERIFIED || !verifiedPrimaryByOcr) {
            return false
        }
        val boundId = config.boundWechatId.trim()
        if (boundId.isBlank() || verifiedPrimaryWechatId != boundId) return false
        val storedWin = verifiedPrimaryWindowId ?: return false
        if (storedWin <= 0 || (currentWindowId > 0 && currentWindowId != storedWin)) return false
        val sess = verifiedContactSession
        if (sess == null) {
            return hasPermanentVerifiedOcrContactLocked(nowMs)
        }
        if (sess.sourceProof != SOURCE_PROOF_OCR_CONTACT_PROFILE || sess.serverVerificationId.isNotBlank().not()) return false
        if (sess.primaryWechatId != boundId || sess.isLocalExpired(nowMs) || sess.isServerReceiptExpired(nowMs)) return false
        val cfgSnap = config.toBindingSnapshot()
        if ((sess.subscriptionId.isNotBlank() && sess.subscriptionId != cfgSnap.cleanSubscriptionId) ||
            (sess.bindingVersion != null && sess.bindingVersion != cfgSnap.validBindingVersion)
        ) return false
        return true
    }

    private fun canTransferConfirmedOcrContactSessionWindowLocked(
        nowMs: Long,
        cleanPkg: String,
        effectiveWindowId: Int,
        effectiveWindowTitle: String,
        effectiveActivity: String,
        osWindowUserMatchPrimary: Boolean?,
        visibleWindows: List<VisibleWindowMeta>,
        inChooser: Boolean,
        switchedScreen: Boolean,
    ): Boolean {
        if (WeChatIsolationController.isPrepareFlowActive()) return false
        if (!hasTransferableConfirmedOcrContactSessionLocked(nowMs)) return false
        val storedWin = verifiedPrimaryWindowId ?: return false
        if (effectiveWindowId <= 0 || effectiveWindowId == storedWin) {
            return false
        }

        if (!WeChatInAppAccountDetector.isWeChatPackage(cleanPkg)) return false
        if (osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(effectiveWindowTitle) ||
            inChooser || switchedScreen ||
            WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(effectiveActivity, emptyList())
        ) return false

        val simpleAct = effectiveActivity.trim().substringAfterLast('.')
        if (simpleAct.contains("Chatroom", ignoreCase = true) ||
            simpleAct.contains("RoomChatting", ignoreCase = true) ||
            simpleAct.contains("FTS") || simpleAct.contains("Search", ignoreCase = true)
        ) return false

        if (visibleWindows.isEmpty()) return verifiedContactSession != null
        val single = visibleWindows.singleOrNull() ?: return false
        if (single.pkg != WECHAT_PACKAGE || single.windowId != effectiveWindowId || single.isDialog ||
            isWindowCloneSignal(single)
        ) return false
        return true
    }

    private fun canContinueContactVerificationStepWindowLocked(nowMs: Long, windowId: Int): Boolean {
        if (windowId <= 0 || !isActiveContactVerificationPrimaryFlowLocked(nowMs)) return false
        val flow = pendingVerificationFlow ?: return false
        if (pendingOcrConsentSnapshot != null) return false
        if (flow.windowId > 0 && flow.windowId == windowId) return true
        if (currentSource != WeChatWindowSource.PRIMARY_VERIFIED || inAppAccountSwitched) return false
        if (verifiedPrimaryWechatId != config.boundWechatId.trim()) return false
        if (!WeChatInAppAccountDetector.isWeChatPackage(currentPkg)) return false
        if (!hasFreshMeTabProofLocked(nowMs, windowId)) return false
        val storedWin = verifiedPrimaryWindowId ?: -1
        return storedWin == windowId
    }

    private fun adoptContactVerificationStepWindowLocked(windowId: Int) {
        if (windowId <= 0) return
        transferAuthorizedPrimaryWindowLocked(windowId)
        currentWindowId = windowId
        currentPkg = WECHAT_PACKAGE
        currentSource = WeChatWindowSource.PRIMARY_VERIFIED
        val flow = pendingVerificationFlow
        if (flow != null) {
            pendingVerificationFlow = flow.copy(windowId = windowId)
        }
    }

    private fun isManagerTypingInCloneLocked(nowMs: Long): Boolean {
        if (currentSource != WeChatWindowSource.CLONE_B) return false
        return currentImeVisible || currentFocusedEditable ||
            (lastWeChatInputSource == WeChatWindowSource.CLONE_B && (nowMs - lastWeChatInputAtMs) in 0..15_000L)
    }

    private fun isManagerTypingInUnknownLocked(nowMs: Long): Boolean {
        if (currentSource != WeChatWindowSource.UNKNOWN) return false
        return currentImeVisible || currentFocusedEditable ||
            (lastWeChatInputSource == WeChatWindowSource.UNKNOWN && (nowMs - lastWeChatInputAtMs) in 0..15_000L)
    }

    private fun transferAuthorizedPrimaryWindowLocked(newWindowId: Int) {
        if (newWindowId <= 0) return
        verifiedPrimaryWindowId = newWindowId
        pendingVerificationFlow = pendingVerificationFlow?.let { flow ->
            if (flow.windowId > 0) flow.copy(windowId = newWindowId) else flow
        }
        verifiedContactSession = verifiedContactSession?.copy(windowId = newWindowId)
        val curSess = verifiedContactSession
        if (curSess != null) {
            verifiedContactsByStableId[curSess.stableContactId] = curSess
        }
    }

    private val OCR_PROFILE_RECHECK_ALLOWED_ACTIVITIES = setOf(
        "LauncherUI",
        "SingleChatInfoUI",
        "ContactInfoUI",
        "ChattingUI",
        "ChattingInfoUI",
    )

    /**
     * Narrow, explicitly authorized window chain migration during OCR in-chat profile recheck
     * (LauncherUI -> SingleChatInfoUI -> ContactInfoUI and back). Never active outside prepareFlowActive
     * with a prior authorizePrepareWindowTransition() call for the exact current window.
     */
    private fun isAuthorizedOcrProfileRecheckTransferLocked(
        cleanPkg: String,
        activity: String,
        newWindowId: Int,
        visibleWindowCount: Int,
        inChooser: Boolean,
        hasReadableTree: Boolean,
    ): Boolean {
        if (!WeChatIsolationController.isPrepareFlowActive()) return false
        if (!verifiedPrimaryByOcr || inAppAccountSwitched) return false
        if (currentSource != WeChatWindowSource.PRIMARY_VERIFIED) return false
        val fromWin = prepareWindowTransitionFromId
        val storedWin = verifiedPrimaryWindowId ?: -1
        if (fromWin <= 0 || fromWin != storedWin || currentWindowId != fromWin) return false
        if (newWindowId <= 0 || newWindowId == fromWin) return false
        if (visibleWindowCount != 1 || inChooser) return false
        if (!WeChatInAppAccountDetector.isWeChatPackage(cleanPkg)) return false
        val simpleOrFull = activity.trim()
        if (simpleOrFull.isBlank()) return false
        val simple = simpleOrFull.substringAfterLast('.')
        if (simple in setOf("RoomChattingUI", "ChatroomUI") ||
            simple.contains("Chatroom", ignoreCase = true) ||
            simple.contains("Room", ignoreCase = true) ||
            simple.contains("FTS", ignoreCase = true) ||
            simple.contains("Search", ignoreCase = true)
        ) return false
        if (simple !in OCR_PROFILE_RECHECK_ALLOWED_ACTIVITIES) return false
        if (pendingOcrConsentSnapshot != null || activeContinuityVerification != null) return false
        if (WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(simpleOrFull, emptyList())) return false
        val sess = verifiedContactSession ?: return false
        if (sess.serverVerificationId.isBlank() || sess.isServerReceiptExpired(resolveWallNow(AUTO_LOCK_WALL_CLOCK_MS))) return false
        return true
    }

    /**
     * Actively confirms the Guard primary window binding after an authorized profile-recheck navigation
     * when WeChat keeps ColorOS accessibility tree empty (passive onWindowObservation skipped in prepareFlow).
     * Only allowed inside prepareFlowActive with matching authorized window chain; requires same source proof.
     */
    internal fun confirmAuthorizedProfileRecheckWindow(
        newWindowId: Int,
        activity: String,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): Boolean = synchronized(lock) {
        val resolvedNow = resolveWallNow(nowMs)
        if (newWindowId <= 0 || !WeChatIsolationController.isPrepareFlowActive()) return@synchronized false
        val simple = activity.trim().substringAfterLast('.')
        if (simple !in OCR_PROFILE_RECHECK_ALLOWED_ACTIVITIES) return@synchronized false
        if (!verifiedPrimaryByOcr || inAppAccountSwitched ||
            currentSource != WeChatWindowSource.PRIMARY_VERIFIED ||
            currentSource == WeChatWindowSource.CLONE_B || currentSource == WeChatWindowSource.DUAL_APP_CHOOSER ||
            pendingOcrConsentSnapshot != null || activeContinuityVerification != null
        ) return@synchronized false
        val storedWin = verifiedPrimaryWindowId ?: return@synchronized false
        val sess = verifiedContactSession ?: return@synchronized false
        if (sess.serverVerificationId.isBlank() || sess.isServerReceiptExpired(resolvedNow)) return@synchronized false
        if (newWindowId == storedWin) {
            prepareWindowTransitionFromId = -1
            currentWindowId = newWindowId
            currentPkg = WECHAT_PACKAGE
            if (activity.isNotBlank()) currentActivity = activity
            currentSource = WeChatWindowSource.PRIMARY_VERIFIED
            verifiedPrimaryAtMs = resolvedNow
            verifiedContactSession = sess.copy(windowId = newWindowId)
            verifiedContactsByStableId[sess.stableContactId] = verifiedContactSession!!
            refreshOcrVerifiedSendContinuityLocked(resolvedNow)
            return@synchronized true
        }
        val allowedChainTransfer = if (prepareWindowTransitionFromId > 0) {
            isAuthorizedOcrProfileRecheckTransferLocked(
                WECHAT_PACKAGE, activity, newWindowId, 1, inChooser = false, hasReadableTree = false,
            )
        } else {
            false
        }
        if (!allowedChainTransfer) {
            return@synchronized false
        }
        transferAuthorizedPrimaryWindowLocked(newWindowId)
        prepareWindowTransitionFromId = -1
        currentWindowId = newWindowId
        currentPkg = WECHAT_PACKAGE
        if (activity.isNotBlank()) currentActivity = activity
        currentSource = WeChatWindowSource.PRIMARY_VERIFIED
        verifiedPrimaryAtMs = resolvedNow
        return@synchronized true
    }

    /**
     * Restore a still-unexpired server-confirmed OCR contact receipt after an in-chat profile recheck
     * has explicitly verified profile.wechatId == session.stableContactId and returned to the same
     * private chat title on [windowId]. Never mints a new serverVerificationId.
     */
    internal fun restoreOcrContactSessionAfterProfileRecheck(
        saved: VerifiedContactSession,
        windowId: Int,
        nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS,
    ): Boolean = synchronized(lock) {
        val resolvedNow = resolveWallNow(nowMs)
        if (windowId <= 0 || currentWindowId != windowId || verifiedPrimaryWindowId != windowId) return@synchronized false
        if (!verifiedPrimaryByOcr || currentSource != WeChatWindowSource.PRIMARY_VERIFIED || inAppAccountSwitched) return@synchronized false
        val boundId = config.boundWechatId.trim()
        if (boundId.isBlank() || verifiedPrimaryWechatId != boundId || saved.primaryWechatId != boundId) return@synchronized false
        if (saved.serverVerificationId.isBlank() || saved.isServerReceiptExpired(resolvedNow) ||
            resolvedNow < saved.verifiedAtMs
        ) return@synchronized false
        if (saved.stableContactId.isBlank() || saved.sourceProof != SOURCE_PROOF_OCR_CONTACT_PROFILE) return@synchronized false
        val cfgSnap = config.toBindingSnapshot()
        if (cfgSnap.validationError() != null ||
            (saved.subscriptionId.isNotBlank() && saved.subscriptionId != cfgSnap.cleanSubscriptionId) ||
            (saved.bindingVersion != null && saved.bindingVersion != cfgSnap.validBindingVersion)
        ) return@synchronized false
        verifiedPrimaryAtMs = resolvedNow
        liveReceptionContinuityActive = true
        val hardCap = saved.effectiveServerExpiresAtMs()
        val restored = saved.copy(
            windowId = windowId,
            chatEntered = true,
            expiresAtMs = if (isPermanentVerificationExpiry(hardCap)) Long.MAX_VALUE else minOf(addVerificationTtlMs(resolvedNow, 300_000L), hardCap),
        )
        verifiedContactSession = restored
        verifiedContactsByStableId[restored.stableContactId] = restored
        recordPermanentVerifiedContactLocked(restored, resolvedNow)
        verifiedStableContactIdAvailable = true
        true
    }

    private fun hasVerifiedStepAnchorInFlowLocked(nowMs: Long): Boolean {
        val flow = pendingVerificationFlow ?: return false
        return !isPendingVerificationFlowExpiredLocked(flow, nowMs) &&
            flow.primaryWechatId == config.boundWechatId.trim() &&
            flow.primaryWechatId.isNotBlank() &&
            flow.chatInboundConfirmed &&
            flow.chatAnchorTitle.isNotBlank() &&
            !inAppAccountSwitched
    }

    /**
     * Non-security transient clearing (activity windowId change, unreadable a11y root mid-transition,
     * system prompt/overlay, fading sibling window during navigation). Preserves the already verified
     * primary WeChat id and the Step-1 private-chat inbound pairing anchor on flow so that once the user
     * returns to a sole primary u0 WeChat window via verify_step consent, Step 2 can verify the profile
     * directly without forcing a full restart from Me tab. Security events (clone, dual-app chooser,
     * in-app account switch, binding change, conflicting account) still call clearPrimaryVerificationLocked()
     * directly and wipe everything.
     */
    private fun clearPrimaryForTransientTransitionLocked(nowMs: Long = 0L) {
        val flowStart = pendingVerificationFlow?.startedAtMs ?: 0L
        val wallNow = System.currentTimeMillis()
        val effectiveNow = when {
            nowMs > 0L -> nowMs
            flowStart > 0L && kotlin.math.abs(wallNow - flowStart) > 3_600_000L -> flowStart
            else -> wallNow
        }
        clearPrimaryVerificationLocked(
            preserveStepAnchorInFlow = hasVerifiedStepAnchorInFlowLocked(effectiveNow) &&
                !pendingVerificationFlowExpired &&
                currentSource != WeChatWindowSource.CLONE_B &&
                currentSource != WeChatWindowSource.DUAL_APP_CHOOSER,
            nowMs = effectiveNow,
        )
    }

    private fun clearPrimaryVerificationLocked(
        preserveStepAnchorInFlow: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val flow = pendingVerificationFlow
        val keepAnchor = preserveStepAnchorInFlow &&
            flow != null &&
            !isPendingVerificationFlowExpiredLocked(flow, nowMs) &&
            flow.primaryWechatId == config.boundWechatId.trim() &&
            flow.primaryWechatId.isNotBlank() &&
            flow.chatInboundConfirmed &&
            flow.chatAnchorTitle.isNotBlank()
        prepareWindowTransitionFromId = -1
        ocrSessionUnreadableDeferStartMs = 0L
        verifiedPrimaryWindowId = null
        if (!keepAnchor) {
            verifiedPrimaryWechatId = ""
            verifiedPrimaryWechatName = ""
            verifiedPrimaryAtMs = 0L
            verifiedPrimaryByOcr = false
        }
        clearContactVerificationLocked(preserveVerifiedStepAnchor = keepAnchor)
    }

    private fun clearContactVerificationLocked(preserveVerifiedStepAnchor: Boolean = false) {
        pickerSession = null
        pickerDeadline = 0L
        pickerOriginSession = null
        pickerReturnUntilMs = 0L
        verifiedContactSession = null
        verifiedStableContactIdAvailable = false
        liveReceptionContinuityActive = false
        val flow = pendingVerificationFlow ?: return
        val keepAnchor = preserveVerifiedStepAnchor &&
            flow.primaryWechatId == config.boundWechatId.trim() &&
            flow.primaryWechatId.isNotBlank() &&
            flow.chatAnchorTitle.isNotBlank() &&
            flow.chatInboundConfirmed
        pendingVerificationFlow = if (keepAnchor) {
            flow.copy(primaryProofLost = false, windowId = -1)
        } else {
            flow.copy(
                primaryProofLost = flow.primaryProofLost || flow.primaryWechatId.isNotBlank(),
                primaryWechatId = "",
                windowId = -1,
                chatAnchorTitle = "",
                chatInboundConfirmed = false,
            )
        }
    }

    private fun matchesSessionTitle(title: String, session: VerifiedContactSession): Boolean {
        return WeChatInAppAccountDetector.titlesMatch(title, session.displayTitle) ||
            WeChatInAppAccountDetector.titlesMatch(title, session.chatWindowTitle) ||
            (session.profileNickname.isNotBlank() && WeChatInAppAccountDetector.titlesMatch(title, session.profileNickname))
    }

    private fun validateActiveContactContinuityLocked(nodes: List<UiNodeSummary>, nowMs: Long) {
        val session = verifiedContactSession ?: return
        if (pendingVerificationFlow != null) return
        if (session.isLocalExpired(nowMs) ||
            session.isServerReceiptExpired(nowMs) ||
            session.primaryWechatId != verifiedPrimaryWechatId
        ) {
            clearContactVerificationLocked()
            return
        }
        val hasOcrPrimaryProof = verifiedPrimaryByOcr
        val ocrContactWindowValid = when {
            !hasOcrPrimaryProof -> true
            currentWindowId <= 0 -> false
            verifiedPrimaryWindowId != currentWindowId -> false
            session.windowId > 0 && session.windowId != currentWindowId -> false
            else -> true
        }
        if (!ocrContactWindowValid && pendingOcrConsentSnapshot == null) {
            clearContactVerificationLocked()
            return
        }
        if (!ocrContactWindowValid) return
        if (pickerContactLocked(nowMs) != null) return
        if (!WeChatInAppAccountDetector.hasReadableUiNodes(nodes)) {
            if (hasOcrPrimaryProof && session.sourceProof == SOURCE_PROOF_OCR_CONTACT_PROFILE) {
                if (liveReceptionContinuityActive || session.serverVerificationId.isNotBlank()) {
                    refreshOcrVerifiedSendContinuityLocked(nowMs)
                }
            } else {
                clearContactVerificationLocked()
            }
            return
        }
        if (hasOcrPrimaryProof && session.sourceProof == SOURCE_PROOF_OCR_CONTACT_PROFILE &&
            session.serverVerificationId.isNotBlank() && !session.isServerReceiptExpired(nowMs) &&
            session.chatEntered
        ) {
            val bottomTabs = nodes.count { n ->
                n.bounds.size == 4 && n.bounds[1] >= 860 && n.text.trim() in setOf("微信", "通讯录", "发现", "我")
            }
            if (bottomTabs < 2) {
                val chat = WeChatInAppAccountDetector.detectPrivateChatState(currentPkg, currentActivity, nodes)
                val leftVerifiedChat = chat.isGroup ||
                    (chat.isPrivateChat && !matchesSessionTitle(chat.chatTitle, session)) ||
                    (chat.chatTitle.isNotBlank() && !chat.isGroup && !matchesSessionTitle(chat.chatTitle, session))
                if (leftVerifiedChat) {
                    clearContactVerificationLocked()
                    return
                }
                refreshOcrVerifiedSendContinuityLocked(nowMs)
                return
            }
        }
        val chat = WeChatInAppAccountDetector.detectPrivateChatState(currentPkg, currentActivity, nodes)
        if (chat.isGroup) {
            clearContactVerificationLocked()
            return
        }
        if (chat.isPrivateChat) {
            if (matchesSessionTitle(chat.chatTitle, session)) {
                if (session.isServerReceiptExpired(nowMs)) {
                    clearContactVerificationLocked()
                    return
                }
                val hardCap = session.effectiveServerExpiresAtMs()
                val refreshedExpires = if (isPermanentVerificationExpiry(hardCap)) {
                    Long.MAX_VALUE
                } else if (liveReceptionContinuityActive) {
                    if (session.serverVerificationId.isNotBlank()) minOf(addVerificationTtlMs(nowMs, 300_000L), hardCap) else addVerificationTtlMs(nowMs, 300_000L)
                } else {
                    if (session.serverVerificationId.isNotBlank()) minOf(session.expiresAtMs, hardCap) else session.expiresAtMs
                }
                if (liveReceptionContinuityActive) {
                    verifiedPrimaryAtMs = nowMs
                }
                verifiedContactSession = session.copy(
                    chatEntered = true,
                    expiresAtMs = refreshedExpires,
                )
            } else {
                clearContactVerificationLocked()
            }
            return
        }
        val profile = WeChatInAppAccountDetector.detectContactProfilePage(currentPkg, currentActivity, nodes, config.boundWechatId)
        if (profile.found) {
            if (session.chatEntered || profile.wechatId != session.stableContactId) {
                clearContactVerificationLocked()
            }
            return
        }
        if (session.chatEntered) {
            clearContactVerificationLocked()
            return
        }
        val bottomTabCount = nodes.count { n ->
            n.bounds.size == 4 && n.bounds[1] >= 860 && n.text.trim() in setOf("微信", "通讯录", "发现", "我")
        }
        val isSearchScreen = nodes.any { n ->
            (n.flags.contains("editable") && n.bounds.size == 4 && n.bounds[1] <= 180) ||
                n.text.trim() in setOf("联系人", "最常使用", "聊天记录", "通讯录")
        }
        if (bottomTabCount >= 2 || isSearchScreen) {
            clearContactVerificationLocked()
        }
    }

    private fun hasValidContactVerificationLocked(nowMs: Long, windowId: Int): VerifiedContactSession? {
        if (activeContinuityVerification != null) return null
        if (inAppAccountSwitched || currentSource != WeChatWindowSource.PRIMARY_VERIFIED) return null
        if (!hasFreshMeTabProofLocked(nowMs, windowId)) return null
        val session = verifiedContactSession ?: return null
        if (session.primaryWechatId != verifiedPrimaryWechatId) return null
        if (session.windowId > 0 && windowId != session.windowId) return null
        if (session.isLocalExpired(nowMs)) return null
        if (session.isServerReceiptExpired(nowMs)) return null
        return session
    }

    private fun activeVerifiedContactForWindowLocked(
        nowMs: Long,
        windowId: Int,
        nodes: List<UiNodeSummary>,
    ): VerifiedContactSession? {
        if (windowId <= 0 || AttachmentPolicy.isPicker(currentActivity)) return null
        val base = hasValidContactVerificationLocked(nowMs, windowId) ?: return null
        if (verifiedPrimaryByOcr && base.sourceProof == SOURCE_PROOF_OCR_CONTACT_PROFILE) {
            val storedWinId = verifiedPrimaryWindowId
            val primaryWindowOk = windowId > 0 && storedWinId != null && storedWinId > 0 &&
                storedWinId == windowId && (base.windowId <= 0 || base.windowId == windowId)
            if (!primaryWindowOk) return null
            if (!WeChatInAppAccountDetector.hasReadableUiNodes(nodes)) return base
            val bottomTabs = nodes.count { n ->
                n.bounds.size == 4 && n.bounds[1] >= 860 && n.text.trim() in setOf("微信", "通讯录", "发现", "我")
            }
            if (bottomTabs >= 2) return null
            val chat = WeChatInAppAccountDetector.detectPrivateChatState(currentPkg, currentActivity, nodes)
            if (chat.isGroup || (chat.chatTitle.isNotBlank() && !matchesSessionTitle(chat.chatTitle, base))) {
                return null
            }
            // Verified OCR contact session in the same verified window: single-window OCR corroboration
            // in prepare/set_text/tap/snapshot performs exact header title verification.
            return base
        }
        val chat = WeChatInAppAccountDetector.detectPrivateChatState(currentPkg, currentActivity, nodes)
        if (chat.isGroup) return null
        if (chat.isPrivateChat) {
            return if (matchesSessionTitle(chat.chatTitle, base)) base else null
        }
        val profile = WeChatInAppAccountDetector.detectContactProfilePage(currentPkg, currentActivity, nodes, config.boundWechatId)
        if (profile.found && profile.wechatId == base.stableContactId && !base.chatEntered) {
            return base
        }
        return null
    }

    private fun findPrimaryNotificationPairingCodeLocked(chatTitle: String, nowMs: Long): String {
        for (sig in recentPrimaryNotifications.reversed()) {
            if (!sig.fromNotificationListener || sig.matchesPrimaryUserHandle != true) continue
            if ((sig.androidUserId ?: 0) > 0) continue
            if (sig.isGroupConversation == true) continue
            if ((nowMs - sig.postTimeMs) !in -60_000L..600_000L) continue
            if (!WeChatInAppAccountDetector.titlesMatch(sig.title, chatTitle)) continue
            val code = WeChatInAppAccountDetector.parsePairingCode(sig.fullText.ifBlank { sig.text })
            if (code != null) return code
        }
        return ""
    }

    internal data class UnreadEvidenceEngineState(
        val boundWechatId: String,
        val verifiedPrimaryWechatId: String,
        val verifiedPrimaryWindowId: Int?,
        val freshPrimaryProof: Boolean,
        val currentSource: WeChatWindowSource,
        val currentWindowId: Int,
        val currentPkg: String,
        val currentActivity: String,
        val inAppAccountSwitched: Boolean,
        val hasOcrConsentSuspension: Boolean,
        val hasContinuityVerification: Boolean,
        val hasActiveInputting: Boolean,
        val cloneOrChooserActive: Boolean,
        val decision: GuardDecision,
    )

    internal fun snapshotUnreadEvidenceEngineState(nowMs: Long = AUTO_LOCK_WALL_CLOCK_MS): UnreadEvidenceEngineState =
        synchronized(lock) {
            @Suppress("NAME_SHADOWING")
            val nowMs = resolveWallNow(nowMs)
            UnreadEvidenceEngineState(
                boundWechatId = config.boundWechatId.trim(),
                verifiedPrimaryWechatId = verifiedPrimaryWechatId,
                verifiedPrimaryWindowId = verifiedPrimaryWindowId,
                freshPrimaryProof = hasFreshMeTabProofLocked(nowMs, currentWindowId),
                currentSource = currentSource,
                currentWindowId = currentWindowId,
                currentPkg = currentPkg,
                currentActivity = currentActivity,
                inAppAccountSwitched = inAppAccountSwitched,
                hasOcrConsentSuspension = pendingOcrConsentSnapshot != null,
                hasContinuityVerification = activeContinuityVerification != null,
                hasActiveInputting = currentImeVisible || currentFocusedEditable,
                cloneOrChooserActive = currentSource == WeChatWindowSource.CLONE_B ||
                    currentSource == WeChatWindowSource.DUAL_APP_CHOOSER,
                decision = suspendedDecisionLocked(nowMs)
                    ?: continuityActiveBlockDecisionLocked()
                    ?: evaluateCurrentWindowDecisionLocked(nowMs),
            )
        }

    private fun defaultLowestRiskWorkflow(): List<String> = listOf(
        "1. 开启 TouchLink 通知使用权，通过系统 StatusBarNotification.user(UserHandle) 严格过滤分身 B (user!=0) 通知，仅允许主微信 A (user==0) 通知进入本地判别",
        "2. 仅在主微信 A 打开经理「个人资料/微信号」页或「我」标签页核验微信号（不读取微信私有文件、不绕过安卓/微信限制），存在同名联系人或切号立即阻断",
        "3. 因公开 API 不提供聊天/通知级稳定联系人 ID 与跨窗口 UserHandle，自动绑定保持未绑定状态；若需可核验身份，建议改用官方企业微信「微信客服」通道或人工后台核验确认",
    )
}

internal class WeChatProgrammaticSearchTracker {
    private val lock = Any()
    private var searchOpenFocusPending: Boolean = false
    private var searchOpenFocusUntilMs: Long = 0L

    private var setTextWindowId: Int = -1
    private var setTextPendingEcho: Boolean = false
    private var setTextExpectedHash: String = ""
    private var setTextExpectedLen: Int = 0
    private var setTextArmedAtMs: Long = 0L
    private var setTextUntilMs: Long = 0L

    private var setTextFocusRemaining: Int = 0
    private var setTextFocusUntilMs: Long = 0L

    private var searchExitWindowId: Int = -1
    private var searchExitFocusRemaining: Int = 0
    private var searchExitFocusUntilMs: Long = 0L

    companion object {
        private const val SEARCH_OPEN_FOCUS_WINDOW_MS = 1_200L
        private const val SET_TEXT_ECHO_WINDOW_MS = 700L
        private const val SET_TEXT_FOCUS_WINDOW_MS = 450L
        private const val SEARCH_EXIT_FOCUS_WINDOW_MS = 700L

        internal fun digestQuery(text: String): String {
            val clean = text.trim()
            if (clean.isEmpty()) return ""
            val bytes = java.security.MessageDigest.getInstance("SHA-256")
                .digest(clean.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }

    fun armSearchOpenFocus(nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        searchOpenFocusPending = true
        searchOpenFocusUntilMs = nowMs + SEARCH_OPEN_FOCUS_WINDOW_MS
    }

    fun armSetText(
        windowId: Int,
        expectedText: String,
        nowMs: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        val clean = expectedText.trim()
        searchOpenFocusPending = false
        searchOpenFocusUntilMs = 0L
        setTextWindowId = windowId
        setTextPendingEcho = clean.isNotEmpty()
        setTextExpectedHash = digestQuery(clean)
        setTextExpectedLen = clean.length
        setTextArmedAtMs = nowMs
        setTextUntilMs = nowMs + SET_TEXT_ECHO_WINDOW_MS
        setTextFocusRemaining = 2
        setTextFocusUntilMs = nowMs + SET_TEXT_FOCUS_WINDOW_MS
        searchExitWindowId = -1
        searchExitFocusRemaining = 0
        searchExitFocusUntilMs = 0L
    }

    fun abortSetText() = synchronized(lock) {
        setTextWindowId = -1
        setTextPendingEcho = false
        setTextExpectedHash = ""
        setTextExpectedLen = 0
        setTextArmedAtMs = 0L
        setTextUntilMs = 0L
        setTextFocusRemaining = 0
        setTextFocusUntilMs = 0L
    }

    fun armSearchExitFocus(
        windowId: Int,
        nowMs: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        searchOpenFocusPending = false
        searchOpenFocusUntilMs = 0L
        setTextWindowId = -1
        setTextPendingEcho = false
        setTextExpectedHash = ""
        setTextExpectedLen = 0
        setTextArmedAtMs = 0L
        setTextUntilMs = 0L
        setTextFocusRemaining = 0
        setTextFocusUntilMs = 0L
        searchExitWindowId = windowId
        searchExitFocusRemaining = 2
        searchExitFocusUntilMs = nowMs + SEARCH_EXIT_FOCUS_WINDOW_MS
    }

    fun clear() = synchronized(lock) {
        searchOpenFocusPending = false
        searchOpenFocusUntilMs = 0L
        setTextWindowId = -1
        setTextPendingEcho = false
        setTextExpectedHash = ""
        setTextExpectedLen = 0
        setTextArmedAtMs = 0L
        setTextUntilMs = 0L
        setTextFocusRemaining = 0
        setTextFocusUntilMs = 0L
        searchExitWindowId = -1
        searchExitFocusRemaining = 0
        searchExitFocusUntilMs = 0L
    }

    fun hasRetainedQuery(): Boolean = synchronized(lock) {
        setTextExpectedHash.isNotEmpty() || setTextExpectedLen > 0 || setTextPendingEcho
    }

    fun onSearchEvent(
        prepareFlowActive: Boolean,
        primaryVerified: Boolean,
        isTopSearchEditable: Boolean,
        eventWindowId: Int,
        isTextChanged: Boolean,
        currentText: String,
        isShowingHint: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(lock) {
        if (!prepareFlowActive || !primaryVerified || !isTopSearchEditable) {
            return@synchronized false
        }
        val cleanText = currentText.trim()
        val hasRealText = !isShowingHint && cleanText.isNotEmpty()

        if (isTextChanged) {
            if (!setTextPendingEcho || nowMs !in setTextArmedAtMs..setTextUntilMs) {
                return@synchronized false
            }
            if (setTextWindowId > 0 && eventWindowId > 0 && eventWindowId != setTextWindowId) {
                return@synchronized false
            }
            if (!hasRealText) {
                return@synchronized false
            }
            val matches = cleanText.length == setTextExpectedLen && digestQuery(cleanText) == setTextExpectedHash
            if (!matches) {
                return@synchronized false
            }
            setTextPendingEcho = false
            setTextExpectedHash = ""
            setTextExpectedLen = 0
            setTextUntilMs = 0L
            setTextFocusRemaining = 0
            setTextFocusUntilMs = 0L
            return@synchronized true
        }

        if (searchOpenFocusPending && nowMs in 0L..searchOpenFocusUntilMs) {
            if (!hasRealText) {
                searchOpenFocusPending = false
                searchOpenFocusUntilMs = 0L
                return@synchronized true
            }
            return@synchronized false
        }

        if (setTextFocusRemaining > 0 && nowMs in setTextArmedAtMs..setTextFocusUntilMs) {
            if (setTextWindowId > 0 && eventWindowId > 0 && eventWindowId != setTextWindowId) {
                return@synchronized false
            }
            val matches = !hasRealText || (setTextExpectedHash.isNotEmpty() && cleanText.length == setTextExpectedLen && digestQuery(cleanText) == setTextExpectedHash)
            if (matches) {
                setTextFocusRemaining--
                return@synchronized true
            }
            return@synchronized false
        }

        if (searchExitFocusRemaining > 0 && nowMs in 0L..searchExitFocusUntilMs) {
            if (searchExitWindowId > 0 && eventWindowId > 0 && eventWindowId != searchExitWindowId) {
                return@synchronized false
            }
            searchExitFocusRemaining--
            return@synchronized true
        }

        false
    }
}
