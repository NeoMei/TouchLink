package com.touchlink.android.wechat

import kotlinx.coroutines.TimeoutCancellationException
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlin.math.abs

class WeChatLiveReceptionEngine(
    private val maxWireFrameBytes: Int = WECHAT_MAX_EVENT_FRAME_BYTES,
) {
    private data class AnchorToken(
        val side: WeChatChatBackfillVerifier.ChatBubbleSide,
        val textHash: String,
    )

    private data class ObservedAnchorItem(
        val token: AnchorToken,
        val bounds: IntArray,
    )

    private data class SwitchCheckpointKey(
        val controlledEpoch: Long,
        val subscriptionId: String,
        val bindingVersion: Int?,
        val deviceIdHash: String,
        val primaryWechatIdHash: String,
        val stableContactIdHash: String,
        val roleWire: String,
    )

    private data class SwitchTargetCheckpoint(
        val anchorHistory: List<AnchorToken>,
        val lastObservedAnchors: List<ObservedAnchorItem>,
        val occurrenceCounts: Map<String, Int>,
        val progressKeys: Set<String>,
        val savedAtMs: Long,
        val displayTitle: String = "",
        val chatWindowTitle: String = "",
        val profileNickname: String = "",
    )

    internal data class FollowCheckpointCheckResult(
        val ok: Boolean,
        val errorCode: String = "",
    )

    internal data class FollowTargetCheckRequest(
        val deviceId: String,
        val subscriptionId: String,
        val bindingVersion: Int,
        val primaryWechatId: String,
        val stableContactId: String,
        val roleWire: String,
        val displayName: String,
        val nowMs: Long,
    )

    private enum class AnchorMotion {
        STATIONARY,
        UNIFORM_UP,
        AMBIGUOUS_OR_DOWN,
        UNKNOWN,
    }

    private val lock = Any()

    private var status: LiveReceptionStatus = LiveReceptionStatus.IDLE
    private var statusMessageZh: String = "尚未开启当前会话实时接待"
    private var lastErrorCode: String = ""
    private var activePrimaryWechatId: String = ""
    private var activeStableContactId: String = ""
    private var activeServerVerificationId: String = ""
    private var activeServerExpiresAtMs: Long = 0L
    private var activeRoleWire: String = ""
    private var activeHeaderTitle: String = ""
    private var activeSubscriptionId: String = ""
    private var activeBindingVersion: Int? = null
    private var activeWindowId: Int = -1

    private val anchorHistory = ArrayList<AnchorToken>()
    private val lastObservedAnchors = ArrayList<ObservedAnchorItem>()
    private val occurrenceCounts = HashMap<String, Int>()
    private val progressKeys = LinkedHashSet<String>()
    private val pendingQueue = ArrayDeque<LiveInboundMessage>()
    private val assignedDedupeKeys = LinkedHashSet<String>()
    private val deliveredDedupeKeys = LinkedHashSet<String>()
    private val switchCheckpoints = LinkedHashMap<SwitchCheckpointKey, SwitchTargetCheckpoint>()
    private var nextControlledEpoch: Long = 1L
    private var controlledReceptionEpoch: Long = 0L
    private sealed class AnchorResolution {
        data class Matched(
            val items: List<Pair<AnchorToken, WeChatChatBackfillVerifier.ParsedChatItem>>,
        ) : AnchorResolution()

        data class Lost(
            val errorCode: String,
            val reasonZh: String,
        ) : AnchorResolution()
    }

    private data class ScrollUpOriginScope(
        val primaryWechatId: String,
        val stableContactId: String,
        val serverVerificationId: String,
    )

    private data class LatestBottomConfirmation(
        val primaryWechatId: String,
        val stableContactId: String,
        val serverVerificationId: String,
        val windowId: Int,
        val headerTitle: String,
        val confirmedAtMs: Long,
        val method: String,
    )

    private data class AwaitingBottomConfirmScope(
        val primaryWechatId: String,
        val stableContactId: String,
        val serverVerificationId: String,
        val windowId: Int,
        val verifiedAtMs: Long,
    )

    private var deliveredCount: Int = 0
    private var unconfirmedCountAtInterruption: Int = 0
    private var recentScrollUpAtMs: Long = 0L
    private var pendingScrollUpWarning: Boolean = false
    private var historyScrollBlockActive: Boolean = false
    private var historyScrollBlockAtMs: Long = 0L
    private var historyScrollBlockWindowId: Int = -1
    private var historyScrollBlockScope: ScrollUpOriginScope? = null
    private var awaitingLatestBottomConfirm: Boolean = false
    private var awaitingBottomConfirmScope: AwaitingBottomConfirmScope? = null
    private var latestBottomConfirmation: LatestBottomConfirmation? = null
    private var nextSessionToken: Long = 1L
    private var activeSessionToken: Long = 0L
    private var interruptedSessionToken: Long = 0L
    private var nextInvalidationSeq: Long = 1L
    private var activeInvalidationSeq: Long = 0L
    private var activeReceptionSessionId: String = ""

    private data class ActiveHistoryTrailingRow(
        val boundsPx: IntArray,
        val boundsNorm: IntArray,
        val textHash: String,
        val samples: IntArray,
        val meanLumaDiffFromCanvas: Int,
        val strokeDensityPct: Int,
        val canonicalTextHash: String = "",
    ) {
        fun deepCopy(): ActiveHistoryTrailingRow = ActiveHistoryTrailingRow(
            boundsPx = boundsPx.copyOf(),
            boundsNorm = boundsNorm.copyOf(),
            textHash = textHash,
            samples = samples.copyOf(),
            meanLumaDiffFromCanvas = meanLumaDiffFromCanvas,
            strokeDensityPct = strokeDensityPct,
            canonicalTextHash = canonicalTextHash,
        )
    }

    private data class ActiveHistoryMediaBoundary(
        val frameWidthPx: Int,
        val frameHeightPx: Int,
        val avatarBoundsPx: IntArray,
        val mediaBoundsPx: IntArray,
        val avatarBoundsNorm: IntArray,
        val mediaBoundsNorm: IntArray,
        val avatarInnerSamples: IntArray,
        val mediaInnerSamples: IntArray,
        val trailingRow: ActiveHistoryTrailingRow? = null,
        val requiresRoundedAvatarSilhouette: Boolean = false,
        val requiresOversizeNaturalAvatarTexture: Boolean = false,
    ) {
        fun deepCopy(): ActiveHistoryMediaBoundary = ActiveHistoryMediaBoundary(
            frameWidthPx = frameWidthPx,
            frameHeightPx = frameHeightPx,
            avatarBoundsPx = avatarBoundsPx.copyOf(),
            mediaBoundsPx = mediaBoundsPx.copyOf(),
            avatarBoundsNorm = avatarBoundsNorm.copyOf(),
            mediaBoundsNorm = mediaBoundsNorm.copyOf(),
            avatarInnerSamples = avatarInnerSamples.copyOf(),
            mediaInnerSamples = mediaInnerSamples.copyOf(),
            trailingRow = trailingRow?.deepCopy(),
            requiresRoundedAvatarSilhouette = requiresRoundedAvatarSilhouette,
            requiresOversizeNaturalAvatarTexture = requiresOversizeNaturalAvatarTexture,
        )
    }

    private data class OcrLiveConsentSnapshot(
        val expectedWindowId: Int,
        val sessionToken: Long,
        val receptionSessionId: String,
        val status: LiveReceptionStatus,
        val statusMessageZh: String,
        val lastErrorCode: String,
        val activePrimaryWechatId: String,
        val activeStableContactId: String,
        val activeServerVerificationId: String,
        val activeServerExpiresAtMs: Long = 0L,
        val activeRoleWire: String,
        val activeHeaderTitle: String,
        val activeSubscriptionId: String,
        val activeBindingVersion: Int?,
        val activeWindowId: Int,
        val activeSourceProof: String,
        val activeOcrMode: Boolean,
        val anchorHistory: List<AnchorToken>,
        val lastObservedAnchors: List<ObservedAnchorItem>,
        val activeHistoryMediaBoundary: ActiveHistoryMediaBoundary? = null,
        val occurrenceCounts: Map<String, Int>,
        val deliveredCount: Int,
        val recentScrollUpAtMs: Long,
        val pendingScrollUpWarning: Boolean,
        val createdAtMs: Long,
        val expiresAtMs: Long,
    )

    private var activeSourceProof: String = SOURCE_PROOF_A11Y_LIVE_CHAT
    private var activeOcrMode: Boolean = false
    private var activeHistoryMediaBoundary: ActiveHistoryMediaBoundary? = null
    private var pendingOcrConsentSnapshot: OcrLiveConsentSnapshot? = null

    fun isActive(): Boolean = synchronized(lock) { status == LiveReceptionStatus.ACTIVE }

    fun isOcrMode(): Boolean = synchronized(lock) { status != LiveReceptionStatus.IDLE && activeOcrMode }

    fun isAwaitingLatestBottomConfirm(): Boolean = synchronized(lock) { awaitingLatestBottomConfirm }

    fun isAwaitingLatestBottomConfirmFor(
        contactSession: VerifiedContactSession?,
        windowId: Int,
        requirePositiveWindowId: Boolean = true,
    ): Boolean = synchronized(lock) {
        if (!awaitingLatestBottomConfirm) return@synchronized false
        val scope = awaitingBottomConfirmScope ?: return@synchronized false
        val sess = contactSession ?: return@synchronized false
        if (requirePositiveWindowId && windowId <= 0) return@synchronized false
        val windowMatches = if (windowId > 0) {
            scope.windowId <= 0 || scope.windowId == windowId
        } else {
            true
        }
        scope.primaryWechatId == sess.primaryWechatId &&
            scope.stableContactId == sess.stableContactId &&
            scope.serverVerificationId == sess.serverVerificationId &&
            scope.verifiedAtMs == sess.verifiedAtMs &&
            windowMatches
    }

    internal fun currentHistoryScrollBlockAtMs(): Long = synchronized(lock) { historyScrollBlockAtMs }

    fun canResumeOcrIncrement(
        guardDecision: GuardDecision? = null,
        contactSession: VerifiedContactSession? = null,
    ): Boolean = synchronized(lock) {
        if (status == LiveReceptionStatus.IDLE || activeSessionToken <= 0L) {
            return@synchronized false
        }
        val recoverableStatus = status == LiveReceptionStatus.ACTIVE || (
            status == LiveReceptionStatus.PAUSED &&
                activeOcrMode &&
                (lastErrorCode in RECOVERABLE_OCR_PAUSE_CODES || lastErrorCode in RECOVERABLE_CONNECTION_PAUSE_CODES)
            )
        if (!recoverableStatus) {
            return@synchronized false
        }
        if (guardDecision != null) {
            if (!guardDecision.allowed ||
                guardDecision.source != WeChatWindowSource.PRIMARY_VERIFIED ||
                !guardDecision.inAppAccountVerified ||
                guardDecision.observedWechatId.isBlank() ||
                guardDecision.observedWechatId != activePrimaryWechatId
            ) {
                return@synchronized false
            }
            if (contactSession == null ||
                contactSession.stableContactId.isBlank() ||
                contactSession.serverVerificationId.isBlank() ||
                contactSession.primaryWechatId != activePrimaryWechatId ||
                contactSession.stableContactId != activeStableContactId ||
                contactSession.serverVerificationId != activeServerVerificationId ||
                contactSession.role.liveWire() != activeRoleWire
            ) {
                return@synchronized false
            }
        } else if (contactSession != null) {
            if (contactSession.stableContactId.isBlank() ||
                contactSession.serverVerificationId.isBlank() ||
                contactSession.primaryWechatId != activePrimaryWechatId ||
                contactSession.stableContactId != activeStableContactId ||
                contactSession.serverVerificationId != activeServerVerificationId ||
                contactSession.role.liveWire() != activeRoleWire
            ) {
                return@synchronized false
            }
        }
        true
    }

    private fun resolveLiveNowLocked(rawNowMs: Long, input: WindowObservationInput? = null): Long =
        if (rawNowMs == WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS || input?.sampleGuardNowInsideLock == true) {
            System.currentTimeMillis()
        } else {
            rawNowMs
        }

    fun currentSessionToken(): Long = synchronized(lock) { activeSessionToken }

    fun beginOcrConsentSuspension(
        expectedWindowId: Int,
        nowMs: Long = WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS,
    ) = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = if (nowMs == WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS) System.currentTimeMillis() else nowMs
        if (status == LiveReceptionStatus.IDLE || !activeOcrMode || activeSessionToken <= 0L) {
            pendingOcrConsentSnapshot = null
            return@synchronized
        }
        if (status == LiveReceptionStatus.PAUSED && lastErrorCode == "OCR_CONSENT_SUSPENDED" && pendingOcrConsentSnapshot != null) {
            return@synchronized
        }
        pendingOcrConsentSnapshot = OcrLiveConsentSnapshot(
            expectedWindowId = expectedWindowId,
            sessionToken = activeSessionToken,
            receptionSessionId = activeReceptionSessionId,
            status = status,
            statusMessageZh = statusMessageZh,
            lastErrorCode = lastErrorCode,
            activePrimaryWechatId = activePrimaryWechatId,
            activeStableContactId = activeStableContactId,
            activeServerVerificationId = activeServerVerificationId,
            activeServerExpiresAtMs = activeServerExpiresAtMs,
            activeRoleWire = activeRoleWire,
            activeHeaderTitle = activeHeaderTitle,
            activeSubscriptionId = activeSubscriptionId,
            activeBindingVersion = activeBindingVersion,
            activeWindowId = activeWindowId,
            activeSourceProof = activeSourceProof,
            activeOcrMode = activeOcrMode,
            anchorHistory = anchorHistory.toList(),
            lastObservedAnchors = lastObservedAnchors.map { it.copy(bounds = it.bounds.copyOf()) },
            activeHistoryMediaBoundary = activeHistoryMediaBoundary?.deepCopy(),
            occurrenceCounts = HashMap(occurrenceCounts),
            deliveredCount = deliveredCount,
            recentScrollUpAtMs = recentScrollUpAtMs,
            pendingScrollUpWarning = pendingScrollUpWarning,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + 25_000L,
        )
    }

    fun cancelOcrConsentSuspension(
        reasonZh: String = "用户取消单次屏幕识字授权，实时接待已暂停，请重新核验",
        errorCode: String = "OCR_CONSENT_CANCELLED",
    ): Boolean = synchronized(lock) {
        val hadSuspension = pendingOcrConsentSnapshot != null ||
            (status == LiveReceptionStatus.PAUSED && lastErrorCode == "OCR_CONSENT_SUSPENDED")
        pendingOcrConsentSnapshot = null
        if (hadSuspension && status != LiveReceptionStatus.IDLE) {
            pauseAndResetOnInvalidLocked(reasonZh, errorCode, invalidateSession = true)
            return@synchronized true
        }
        false
    }

    fun expireOcrConsentSuspensionIfNeeded(nowMs: Long = WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS): Boolean = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = if (nowMs == WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS) System.currentTimeMillis() else nowMs
        val snap = pendingOcrConsentSnapshot
        if (snap != null &&
            snap.activeServerExpiresAtMs > 0L &&
            snap.activeServerVerificationId.isNotBlank() &&
            nowMs >= snap.activeServerExpiresAtMs
        ) {
            pendingOcrConsentSnapshot = null
            if (status != LiveReceptionStatus.IDLE && activeSessionToken > 0L) {
                pauseAndResetOnInvalidLocked(
                    "联系人服务端核验回执已超过 900 秒有效期，实时接待已暂停，请重新核验同一客户并核对中断期间消息",
                    "CONTACT_SESSION_EXPIRED",
                    invalidateSession = true,
                )
                return@synchronized true
            }
        }
        if (snap != null && (nowMs > snap.expiresAtMs || nowMs < snap.createdAtMs)) {
            pendingOcrConsentSnapshot = null
            if (status != LiveReceptionStatus.IDLE) {
                pauseAndResetOnInvalidLocked(
                    "单次屏幕识字授权已超时失效，实时接待已暂停，请重新核验",
                    "OCR_CONSENT_TIMEOUT",
                    invalidateSession = true,
                )
                return@synchronized true
            }
        } else if (snap == null && status == LiveReceptionStatus.PAUSED && lastErrorCode == "OCR_CONSENT_SUSPENDED") {
            pauseAndResetOnInvalidLocked(
                "单次屏幕识字授权已失效，实时接待已暂停，请重新核验",
                "OCR_CONSENT_TIMEOUT",
                invalidateSession = true,
            )
            return@synchronized true
        }
        false
    }

    fun restoreOcrConsentIfMatching(
        pkg: String,
        windowTitle: String,
        windowId: Int,
        osWindowUserMatchPrimary: Boolean? = null,
        nowMs: Long = WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS,
        expectedPrimaryWechatId: String? = null,
        expectedStableContactId: String? = null,
        expectedServerVerificationId: String? = null,
        expectedSubscriptionId: String? = null,
        expectedBindingVersion: Int? = null,
        enforceSubscriptionMatch: Boolean = false,
    ): Boolean = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = if (nowMs == WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS) System.currentTimeMillis() else nowMs
        val snap = pendingOcrConsentSnapshot
        pendingOcrConsentSnapshot = null
        if (snap != null &&
            snap.activeServerExpiresAtMs > 0L &&
            snap.activeServerVerificationId.isNotBlank() &&
            nowMs >= snap.activeServerExpiresAtMs
        ) {
            if (status != LiveReceptionStatus.IDLE && activeSessionToken > 0L) {
                pauseAndResetOnInvalidLocked(
                    "联系人服务端核验回执已超过 900 秒有效期，实时接待已暂停，请重新核验同一客户并核对中断期间消息",
                    "CONTACT_SESSION_EXPIRED",
                    invalidateSession = true,
                )
            }
            return@synchronized false
        }
        if (snap == null || nowMs > snap.expiresAtMs || nowMs < snap.createdAtMs) {
            if (status != LiveReceptionStatus.IDLE && (snap != null || lastErrorCode == "OCR_CONSENT_SUSPENDED")) {
                pauseAndResetOnInvalidLocked(
                    "单次屏幕识字授权已超时或失效，实时接待已暂停，请重新核验",
                    "OCR_CONSENT_TIMEOUT",
                    invalidateSession = true,
                )
            }
            return@synchronized false
        }
        val identityMismatch = (expectedPrimaryWechatId != null && snap.activePrimaryWechatId != expectedPrimaryWechatId) ||
            (expectedStableContactId != null && snap.activeStableContactId != expectedStableContactId) ||
            (expectedServerVerificationId != null && snap.activeServerVerificationId != expectedServerVerificationId) ||
            (enforceSubscriptionMatch &&
                (snap.activeSubscriptionId != expectedSubscriptionId.orEmpty().trim() ||
                    snap.activeBindingVersion != expectedBindingVersion))
        if (!WeChatInAppAccountDetector.isWeChatPackage(pkg) ||
            osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(windowTitle) ||
            identityMismatch ||
            (snap.expectedWindowId > 0 && windowId > 0 && snap.expectedWindowId != windowId) ||
            snap.sessionToken <= 0L ||
            activeSessionToken != snap.sessionToken ||
            activeReceptionSessionId != snap.receptionSessionId
        ) {
            if (status != LiveReceptionStatus.IDLE) {
                pauseAndResetOnInvalidLocked(
                    "主微信、联系人或订阅状态已变更，实时接待已暂停，请重新核验",
                    "OCR_CONSENT_MISMATCH",
                    invalidateSession = true,
                )
            }
            return@synchronized false
        }
        activeSessionToken = snap.sessionToken
        activeReceptionSessionId = snap.receptionSessionId
        status = snap.status
        lastErrorCode = snap.lastErrorCode
        statusMessageZh = if (
            snap.status == LiveReceptionStatus.ACTIVE &&
            snap.lastErrorCode.isEmpty() &&
            deliveredCount > snap.deliveredCount
        ) {
            "实时接待中 · 已确认接收 $deliveredCount 条"
        } else {
            snap.statusMessageZh
        }
        activePrimaryWechatId = snap.activePrimaryWechatId
        activeStableContactId = snap.activeStableContactId
        activeServerVerificationId = snap.activeServerVerificationId
        activeServerExpiresAtMs = snap.activeServerExpiresAtMs
        activeRoleWire = snap.activeRoleWire
        activeHeaderTitle = snap.activeHeaderTitle
        activeSubscriptionId = snap.activeSubscriptionId
        activeBindingVersion = snap.activeBindingVersion
        activeWindowId = snap.activeWindowId
        activeSourceProof = snap.activeSourceProof
        activeOcrMode = snap.activeOcrMode
        anchorHistory.clear()
        anchorHistory.addAll(snap.anchorHistory)
        lastObservedAnchors.clear()
        snap.lastObservedAnchors.forEach { lastObservedAnchors.add(it.copy(bounds = it.bounds.copyOf())) }
        activeHistoryMediaBoundary = snap.activeHistoryMediaBoundary?.deepCopy()
        occurrenceCounts.clear()
        occurrenceCounts.putAll(snap.occurrenceCounts)
        val preservedRecentUp = if (historyScrollBlockActive && historyScrollBlockAtMs >= snap.createdAtMs) {
            recentScrollUpAtMs
        } else {
            snap.recentScrollUpAtMs
        }
        val preservedPendingUp = (historyScrollBlockActive && historyScrollBlockAtMs >= snap.createdAtMs) ||
            snap.pendingScrollUpWarning
        recentScrollUpAtMs = preservedRecentUp
        pendingScrollUpWarning = preservedPendingUp
        true
    }

    data class LiveReceptionIdentity(
        val status: LiveReceptionStatus,
        val sessionToken: Long,
        val primaryWechatId: String,
        val stableContactId: String,
        val serverVerificationId: String,
        val roleWire: String,
        val headerTitle: String,
        val subscriptionId: String,
        val bindingVersion: Int?,
    )

    fun snapshotIdentity(): LiveReceptionIdentity = synchronized(lock) {
        LiveReceptionIdentity(
            status = status,
            sessionToken = activeSessionToken,
            primaryWechatId = activePrimaryWechatId,
            stableContactId = activeStableContactId,
            serverVerificationId = activeServerVerificationId,
            roleWire = activeRoleWire,
            headerTitle = activeHeaderTitle,
            subscriptionId = activeSubscriptionId,
            bindingVersion = activeBindingVersion,
        )
    }

    fun getStatus(): LiveReceptionStatus = synchronized(lock) { status }

    fun getStatusMessageZh(): String = synchronized(lock) { statusMessageZh }

    fun getDeliveredCount(): Int = synchronized(lock) { deliveredCount }

    fun getPendingCount(): Int = synchronized(lock) { pendingQueue.size }

    internal data class ControlledSwitchOutResult(
        val ok: Boolean,
        val errorCode: String = "",
        val previousIdentity: LiveReceptionIdentity? = null,
    )

    internal fun tryControlledSwitchOut(
        expectedIdentity: LiveReceptionIdentity,
        isExternalUploadInFlight: () -> Boolean,
        reasonZh: String,
        checkpointInput: WindowObservationInput? = null,
        checkpointContactSession: VerifiedContactSession? = null,
        checkpointManagedProfile: WeChatManagedProfileState? = null,
        checkpointIsOcrPrimaryVerified: Boolean = false,
        followTargetCheck: FollowTargetCheckRequest? = null,
    ): ControlledSwitchOutResult = synchronized(lock) {
        if (status != LiveReceptionStatus.ACTIVE || activeSessionToken <= 0L) {
            return@synchronized ControlledSwitchOutResult(
                ok = false,
                errorCode = "LIVE_RECEPTION_NOT_ACTIVE",
            )
        }
        if (activeOcrMode || activeSourceProof != SOURCE_PROOF_A11Y_LIVE_CHAT) {
            return@synchronized ControlledSwitchOutResult(
                ok = false,
                errorCode = "LIVE_RECEPTION_NOT_ACTIVE",
            )
        }
        val currentIdentity = LiveReceptionIdentity(
            status = status,
            sessionToken = activeSessionToken,
            primaryWechatId = activePrimaryWechatId,
            stableContactId = activeStableContactId,
            serverVerificationId = activeServerVerificationId,
            roleWire = activeRoleWire,
            headerTitle = activeHeaderTitle,
            subscriptionId = activeSubscriptionId,
            bindingVersion = activeBindingVersion,
        )
        if (currentIdentity != expectedIdentity) {
            return@synchronized ControlledSwitchOutResult(
                ok = false,
                errorCode = "LIVE_SESSION_CHANGED",
                previousIdentity = currentIdentity,
            )
        }
        if (pendingQueue.isNotEmpty() || isExternalUploadInFlight()) {
            return@synchronized ControlledSwitchOutResult(
                ok = false,
                errorCode = "PENDING_LIVE_UPLOAD",
                previousIdentity = currentIdentity,
            )
        }
        val sameTargetFollow = followTargetCheck != null &&
            followTargetCheck.stableContactId == activeStableContactId &&
            followTargetCheck.roleWire == activeRoleWire
        if (followTargetCheck != null && !sameTargetFollow) {
            val followCheck = validateSwitchCheckpointForFollowLocked(
                deviceId = followTargetCheck.deviceId,
                subscriptionId = followTargetCheck.subscriptionId,
                bindingVersion = followTargetCheck.bindingVersion,
                primaryWechatId = followTargetCheck.primaryWechatId,
                stableContactId = followTargetCheck.stableContactId,
                roleWire = followTargetCheck.roleWire,
                displayName = followTargetCheck.displayName,
                nowMs = followTargetCheck.nowMs,
            )
            if (!followCheck.ok) {
                return@synchronized ControlledSwitchOutResult(
                    ok = false,
                    errorCode = followCheck.errorCode.ifBlank { "FOLLOW_CHECKPOINT_MISSING" },
                    previousIdentity = currentIdentity,
                )
            }
        }
        val saved = if (checkpointInput != null && checkpointManagedProfile != null) {
            saveSwitchCheckpointLocked(
                input = checkpointInput,
                contactSession = checkpointContactSession,
                managedProfile = checkpointManagedProfile,
                isOcrPrimaryVerified = checkpointIsOcrPrimaryVerified,
            )
        } else {
            false
        }
        if (followTargetCheck != null && !saved) {
            return@synchronized ControlledSwitchOutResult(
                ok = false,
                errorCode = "FOLLOW_CHECKPOINT_MISSING",
                previousIdentity = currentIdentity,
            )
        }
        clearStateLocked(
            LiveReceptionStatus.IDLE,
            "",
            reasonZh,
            clearCheckpoints = !saved,
        )
        ControlledSwitchOutResult(
            ok = true,
            previousIdentity = currentIdentity,
        )
    }

    fun resetSession(
        reasonZh: String = "实时接待已关闭",
        preserveSwitchCheckpoints: Boolean = false,
        clearHistoryScrollBlock: Boolean = true,
    ) = synchronized(lock) {
        clearStateLocked(
            LiveReceptionStatus.IDLE,
            "",
            reasonZh,
            clearCheckpoints = !preserveSwitchCheckpoints,
            clearHistoryScrollBlock = clearHistoryScrollBlock,
        )
    }

    fun clearSwitchCheckpoints() = synchronized(lock) {
        clearSwitchCheckpointsLocked()
    }

    fun hasSwitchCheckpointForTest(
        subscriptionId: String,
        bindingVersion: Int?,
        primaryWechatId: String,
        stableContactId: String,
        roleWire: String,
        deviceId: String? = null,
    ): Boolean = synchronized(lock) {
        if (controlledReceptionEpoch <= 0L) return@synchronized false
        val expectedSub = subscriptionId.trim()
        val expectedPrimaryHash = sha256Hex(primaryWechatId)
        val expectedContactHash = sha256Hex(stableContactId)
        val expectedDeviceHash = deviceId?.trim()?.let { sha256Hex(it) }
        switchCheckpoints.keys.any { k ->
            k.controlledEpoch == controlledReceptionEpoch &&
                k.subscriptionId == expectedSub &&
                k.bindingVersion == bindingVersion &&
                k.primaryWechatIdHash == expectedPrimaryHash &&
                k.stableContactIdHash == expectedContactHash &&
                k.roleWire == roleWire &&
                (expectedDeviceHash == null || k.deviceIdHash == expectedDeviceHash)
        }
    }

    internal fun validateSwitchCheckpointForFollow(
        deviceId: String,
        subscriptionId: String,
        bindingVersion: Int,
        primaryWechatId: String,
        stableContactId: String,
        roleWire: String,
        displayName: String,
        nowMs: Long,
    ): FollowCheckpointCheckResult = synchronized(lock) {
        validateSwitchCheckpointForFollowLocked(
            deviceId = deviceId,
            subscriptionId = subscriptionId,
            bindingVersion = bindingVersion,
            primaryWechatId = primaryWechatId,
            stableContactId = stableContactId,
            roleWire = roleWire,
            displayName = displayName,
            nowMs = nowMs,
        )
    }

    private fun validateSwitchCheckpointForFollowLocked(
        deviceId: String,
        subscriptionId: String,
        bindingVersion: Int,
        primaryWechatId: String,
        stableContactId: String,
        roleWire: String,
        displayName: String,
        nowMs: Long,
    ): FollowCheckpointCheckResult {
        if (status != LiveReceptionStatus.ACTIVE || activeSessionToken <= 0L || activeOcrMode) {
            return FollowCheckpointCheckResult(false, "LIVE_RECEPTION_NOT_ACTIVE")
        }
        if (controlledReceptionEpoch <= 0L) {
            return FollowCheckpointCheckResult(false, "FOLLOW_CHECKPOINT_MISSING")
        }
        val cleanDeviceId = deviceId.trim()
        if (cleanDeviceId.isEmpty() || subscriptionId.isBlank() || bindingVersion <= 0 || primaryWechatId.isBlank() || stableContactId.isBlank()) {
            return FollowCheckpointCheckResult(false, "FOLLOW_CHECKPOINT_MISSING")
        }
        val key = SwitchCheckpointKey(
            controlledEpoch = controlledReceptionEpoch,
            subscriptionId = subscriptionId.trim(),
            bindingVersion = bindingVersion,
            deviceIdHash = sha256Hex(cleanDeviceId),
            primaryWechatIdHash = sha256Hex(primaryWechatId),
            stableContactIdHash = sha256Hex(stableContactId),
            roleWire = roleWire,
        )
        val cp = switchCheckpoints[key]
            ?: return FollowCheckpointCheckResult(false, "FOLLOW_CHECKPOINT_MISSING")
        if (nowMs < cp.savedAtMs || (nowMs - cp.savedAtMs) > MAX_SWITCH_CHECKPOINT_AGE_MS) {
            switchCheckpoints.remove(key)
            return FollowCheckpointCheckResult(false, "FOLLOW_CHECKPOINT_EXPIRED")
        }
        if (cp.anchorHistory.isEmpty() || cp.lastObservedAnchors.isEmpty()) {
            switchCheckpoints.remove(key)
            return FollowCheckpointCheckResult(false, "LIVE_ANCHOR_LOST")
        }
        val titleMatches = WeChatInAppAccountDetector.titlesMatch(displayName, cp.displayTitle) ||
            WeChatInAppAccountDetector.titlesMatch(displayName, cp.chatWindowTitle) ||
            (cp.profileNickname.isNotBlank() && WeChatInAppAccountDetector.titlesMatch(displayName, cp.profileNickname))
        if (!titleMatches) {
            return FollowCheckpointCheckResult(false, "FOLLOW_TARGET_MISMATCH")
        }
        return FollowCheckpointCheckResult(true)
    }

    private fun saveSwitchCheckpointLocked(
        input: WindowObservationInput,
        contactSession: VerifiedContactSession?,
        managedProfile: WeChatManagedProfileState,
        isOcrPrimaryVerified: Boolean,
    ): Boolean {
        if (status != LiveReceptionStatus.ACTIVE || activeSessionToken <= 0L) {
            return false
        }
        if (activeOcrMode || activeSourceProof != SOURCE_PROOF_A11Y_LIVE_CHAT || isOcrPrimaryVerified) {
            return false
        }
        if (!WeChatInAppAccountDetector.hasReadableUiNodes(input.nodes)) {
            return false
        }
        val hasDraft = !WeChatInAppAccountDetector.isSearchScreenNodes(input.nodes) &&
            input.nodes.any { WeChatInAppAccountDetector.hasNonHintEditableDraft(it) }
        if (input.imeVisible || input.hasFocusedEditable || hasDraft) {
            return false
        }
        if (pendingQueue.isNotEmpty()) {
            return false
        }
        if (!managedProfile.active ||
            managedProfile.cloneSlot != "primary" ||
            managedProfile.deviceId.isBlank() ||
            managedProfile.subscriptionId.isBlank() ||
            managedProfile.bindingVersion <= 0 ||
            managedProfile.wechatId.isBlank()
        ) {
            return false
        }
        val sess = contactSession ?: return false
        if (sess.stableContactId.isBlank() ||
            sess.serverVerificationId.isBlank() ||
            sess.isServerReceiptExpired(input.nowMs) ||
            sess.primaryWechatId != managedProfile.wechatId ||
            sess.primaryWechatId != activePrimaryWechatId ||
            sess.stableContactId != activeStableContactId ||
            sess.serverVerificationId != activeServerVerificationId ||
            sess.role.liveWire() != activeRoleWire ||
            sess.subscriptionId != managedProfile.subscriptionId ||
            sess.bindingVersion != managedProfile.bindingVersion ||
            activeSubscriptionId != managedProfile.subscriptionId ||
            activeBindingVersion != managedProfile.bindingVersion
        ) {
            return false
        }
        if (controlledReceptionEpoch <= 0L) {
            controlledReceptionEpoch = nextControlledEpoch++
        }
        val key = SwitchCheckpointKey(
            controlledEpoch = controlledReceptionEpoch,
            subscriptionId = managedProfile.subscriptionId.trim(),
            bindingVersion = managedProfile.bindingVersion,
            deviceIdHash = sha256Hex(managedProfile.deviceId.trim()),
            primaryWechatIdHash = sha256Hex(activePrimaryWechatId),
            stableContactIdHash = sha256Hex(activeStableContactId),
            roleWire = activeRoleWire,
        )
        switchCheckpoints.remove(key)
        switchCheckpoints[key] = SwitchTargetCheckpoint(
            anchorHistory = anchorHistory.toList(),
            lastObservedAnchors = lastObservedAnchors.map { it.copy(bounds = it.bounds.copyOf()) },
            occurrenceCounts = HashMap(occurrenceCounts),
            progressKeys = LinkedHashSet(progressKeys),
            savedAtMs = input.nowMs,
            displayTitle = sess.displayTitle,
            chatWindowTitle = sess.chatWindowTitle,
            profileNickname = sess.profileNickname,
        )
        while (switchCheckpoints.size > MAX_SWITCH_CHECKPOINTS) {
            val eldest = switchCheckpoints.keys.firstOrNull() ?: break
            switchCheckpoints.remove(eldest)
        }
        return true
    }

    fun onScrollEvent(scrolledUp: Boolean, nowMs: Long = System.currentTimeMillis()) =
        onWeChatScrollEvent(scrolledUp = scrolledUp, windowId = -1, nowMs = nowMs)

    fun onWeChatScrollEvent(
        scrolledUp: Boolean,
        windowId: Int = -1,
        nowMs: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        if (scrolledUp) {
            recentScrollUpAtMs = nowMs
            pendingScrollUpWarning = true
            historyScrollBlockActive = true
            historyScrollBlockAtMs = nowMs
            historyScrollBlockWindowId = when {
                windowId > 0 -> windowId
                activeWindowId > 0 -> activeWindowId
                else -> -1
            }
            historyScrollBlockScope = if (status != LiveReceptionStatus.IDLE &&
                activeStableContactId.isNotBlank() &&
                activeServerVerificationId.isNotBlank()
            ) {
                ScrollUpOriginScope(
                    primaryWechatId = activePrimaryWechatId,
                    stableContactId = activeStableContactId,
                    serverVerificationId = activeServerVerificationId,
                )
            } else {
                null
            }
            latestBottomConfirmation = null
        }
    }

    fun confirmReturnedToLatestPosition(
        input: WindowObservationInput,
        guardDecision: GuardDecision,
        contactSession: VerifiedContactSession?,
        screenUnlocked: Boolean,
        ocrBlocks: List<OcrLineBlock>? = null,
        nowMs: Long = input.nowMs,
    ): LiveReceptionStepResult = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveLiveNowLocked(nowMs, input)
        fun rejectConfirm(
            code: String,
            msgZh: String,
        ): LiveReceptionStepResult {
            latestBottomConfirmation = null
            if (historyScrollBlockActive) {
                awaitingLatestBottomConfirm = true
            }
            return LiveReceptionStepResult(
                status = status,
                pendingCount = pendingQueue.size,
                deliveredCount = deliveredCount,
                errorCode = code,
                messageZh = msgZh,
                sessionToken = activeSessionToken,
                awaitingBottomConfirm = historyScrollBlockActive || awaitingLatestBottomConfirm,
            )
        }

        if (!screenUnlocked) {
            return@synchronized rejectConfirm(
                "SCREEN_LOCKED",
                "屏幕已锁定或熄屏，无法确认已回到最新位置，请在解锁后重试",
            )
        }
        val contErr = validateContinuityLocked(
            input = input,
            guardDecision = guardDecision,
            contactSession = contactSession,
            allowEmptyNodes = ocrBlocks != null,
            nowMs = nowMs,
        )
        if (contErr != null) {
            return@synchronized rejectConfirm(contErr.first, contErr.second)
        }
        if (!WeChatInAppAccountDetector.isWeChatPackage(input.pkg) ||
            input.osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(input.windowTitle)
        ) {
            return@synchronized rejectConfirm(
                "CLONE_WINDOW_FORBIDDEN",
                "当前窗口不是唯一主微信私聊窗口，已拒绝解除上翻历史限制",
            )
        }
        if (input.windowId <= 0) {
            return@synchronized rejectConfirm(
                "WINDOW_CONTEXT_CHANGED",
                "缺少有效的正数微信窗口编号，已拒绝解除上翻历史限制",
            )
        }
        if (WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(windowTitle = input.windowTitle)) {
            return@synchronized rejectConfirm(
                "WINDOW_CONTEXT_CHANGED",
                "检测到系统授权或异常窗口标记，已拒绝解除上翻历史限制",
            )
        }
        if (input.visibleWindows.isEmpty()) {
            return@synchronized rejectConfirm(
                "WINDOW_CONTEXT_CHANGED",
                "缺少当前可见主微信窗口证据，已拒绝解除上翻历史限制",
            )
        }
        val hasClone = input.visibleWindows.any {
            it.osWindowUserMatchPrimary == false || WeChatInAppAccountDetector.hasCloneTitleMarker(it.windowTitle)
        }
        if (hasClone) {
            return@synchronized rejectConfirm(
                "CLONE_WINDOW_FORBIDDEN",
                "检测到分身或异常窗口，已拒绝解除上翻历史限制",
            )
        }
        val hasUnreadable = input.visibleWindows.any { !it.rootReadable || it.pkg.isBlank() }
        if (hasUnreadable) {
            return@synchronized rejectConfirm(
                "UNREADABLE_WINDOW",
                "存在不可读或未知叠加窗口，已拒绝解除上翻历史限制",
            )
        }
        if (input.visibleWindows.size != 1) {
            return@synchronized rejectConfirm(
                "WINDOW_CONTEXT_CHANGED",
                "当前可见窗口不是唯一主微信窗口，已拒绝解除上翻历史限制",
            )
        }
        val soleWin = input.visibleWindows.single()
        if (!WeChatInAppAccountDetector.isWeChatPackage(soleWin.pkg)) {
            return@synchronized rejectConfirm(
                "WINDOW_CONTEXT_CHANGED",
                "当前可见窗口不是主微信窗口，已拒绝解除上翻历史限制",
            )
        }
        if (soleWin.windowId <= 0 || soleWin.windowId != input.windowId) {
            return@synchronized rejectConfirm(
                "WINDOW_CONTEXT_CHANGED",
                "可见主微信窗口编号缺失或不一致，已拒绝解除上翻历史限制",
            )
        }
        if (!soleWin.isFocused) {
            return@synchronized rejectConfirm(
                "WINDOW_CONTEXT_CHANGED",
                "当前主微信窗口未处于焦点状态，已拒绝解除上翻历史限制",
            )
        }
        if (soleWin.isDialog || WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(windowTitle = soleWin.windowTitle)) {
            return@synchronized rejectConfirm(
                "WINDOW_CONTEXT_CHANGED",
                "检测到对话框或弹窗遮挡，已拒绝解除上翻历史限制",
            )
        }
        val sess = contactSession!!
        if (sess.sourceProof != SOURCE_PROOF_OCR_CONTACT_PROFILE && sess.sourceProof != SOURCE_PROOF_A11Y_CONTACT_PROFILE) {
            return@synchronized rejectConfirm(
                "CONTACT_UNVERIFIED",
                "缺少有效的联系人资料页核验凭证，请先完成资料页微信号核验",
            )
        }
        if (sess.windowId > 0 && input.windowId > 0 && input.windowId != sess.windowId) {
            return@synchronized rejectConfirm(
                "WINDOW_CONTEXT_CHANGED",
                "当前微信窗口与已核验联系人窗口不一致，请切回原主微信私聊窗口后再确认",
            )
        }
        if (historyScrollBlockWindowId > 0 &&
            (sess.windowId <= 0 || historyScrollBlockWindowId == sess.windowId) &&
            input.windowId > 0 &&
            input.windowId != historyScrollBlockWindowId
        ) {
            return@synchronized rejectConfirm(
                "WINDOW_CONTEXT_CHANGED",
                "当前微信窗口与上翻历史时的会话窗口不一致，请切回原主微信私聊窗口后再确认",
            )
        }
        if (activeWindowId > 0 && input.windowId > 0 && input.windowId != activeWindowId) {
            return@synchronized rejectConfirm(
                "CONTACT_SESSION_CHANGED",
                "当前窗口与原实时接待会话窗口不一致，请重新核验当前私聊",
            )
        }
        val blockScope = historyScrollBlockScope
        if (blockScope != null &&
            (sess.primaryWechatId != blockScope.primaryWechatId ||
                sess.stableContactId != blockScope.stableContactId ||
                sess.serverVerificationId != blockScope.serverVerificationId)
        ) {
            if (sess.verifiedAtMs <= historyScrollBlockAtMs) {
                return@synchronized rejectConfirm(
                    "CONTACT_SESSION_CHANGED",
                    "当前联系会话与上翻记录会话不一致，请回到对应已核验私聊后再确认",
                )
            }
        }

        val observedHeaderTitle: String
        if (ocrBlocks != null) {
            val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
                blocks = ocrBlocks,
                conservativeManagerMode = sess.role == ContactVerificationRole.MANAGER,
            )
            if (!parsed.ok || parsed.isGroupDetected) {
                return@synchronized rejectConfirm(
                    parsed.errorCode.ifBlank { "NOT_IN_PRIVATE_CHAT" },
                    parsed.errorReasonZh.ifBlank { "当前画面不是已核验私聊页面，无法确认已回到最新位置" },
                )
            }
            if (!titlesMatchContact(parsed.observedHeaderTitle, sess)) {
                return@synchronized rejectConfirm(
                    "CHAT_CONTACT_MISMATCH",
                    "当前聊天标题「${parsed.observedHeaderTitle}」与已核验联系人「${sess.displayTitle}」不一致，请回到对方私聊底部",
                )
            }
            if (WeChatChatBackfillVerifier.hasNotAtBottomOcrEvidence(ocrBlocks) ||
                WeChatChatBackfillVerifier.hasNotAtBottomNodeEvidence(input.nodes)
            ) {
                return@synchronized rejectConfirm(
                    "CHAT_NOT_AT_BOTTOM",
                    "当前界面仍有未滑到底部的新消息提示，请继续手动滑到最底部后再确认",
                )
            }
            observedHeaderTitle = parsed.observedHeaderTitle
        } else if (WeChatInAppAccountDetector.hasReadableUiNodes(input.nodes)) {
            val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromNodes(input.nodes)
            if (!parsed.ok || parsed.isGroupDetected) {
                return@synchronized rejectConfirm(
                    parsed.errorCode.ifBlank { "NOT_IN_PRIVATE_CHAT" },
                    parsed.errorReasonZh.ifBlank { "当前窗口不是已核验私聊页面，无法确认已回到最新位置" },
                )
            }
            if (!titlesMatchContact(parsed.observedHeaderTitle, sess)) {
                return@synchronized rejectConfirm(
                    "CHAT_CONTACT_MISMATCH",
                    "当前聊天标题「${parsed.observedHeaderTitle}」与已核验联系人「${sess.displayTitle}」不一致，请回到对方私聊底部",
                )
            }
            if (WeChatChatBackfillVerifier.hasNotAtBottomNodeEvidence(input.nodes)) {
                return@synchronized rejectConfirm(
                    "CHAT_NOT_AT_BOTTOM",
                    "当前聊天列表尚未滚动到最底部，请手动滑回最新消息后再确认",
                )
            }
            observedHeaderTitle = parsed.observedHeaderTitle
        } else {
            return@synchronized rejectConfirm(
                "A11Y_NODES_EMPTY",
                "未能读取当前私聊画面，无法确认已回到最新消息底部，请重新点「接待/已到底」完成单次识字确认",
            )
        }

        val confirmed = LatestBottomConfirmation(
            primaryWechatId = sess.primaryWechatId,
            stableContactId = sess.stableContactId,
            serverVerificationId = sess.serverVerificationId,
            windowId = input.windowId,
            headerTitle = observedHeaderTitle,
            confirmedAtMs = nowMs,
            method = "user_confirmed_latest",
        )
        historyScrollBlockActive = false
        historyScrollBlockAtMs = 0L
        historyScrollBlockWindowId = -1
        historyScrollBlockScope = null
        pendingScrollUpWarning = false
        recentScrollUpAtMs = 0L
        awaitingLatestBottomConfirm = false
        awaitingBottomConfirmScope = null
        latestBottomConfirmation = confirmed

        if (status == LiveReceptionStatus.PAUSED &&
            lastErrorCode in setOf("LIVE_ANCHOR_LOST", "HISTORY_BASELINE_SCROLL_REJECTED", "CHAT_NOT_AT_BOTTOM")
        ) {
            clearStateLocked(
                newStatus = LiveReceptionStatus.IDLE,
                errorCode = "",
                msgZh = "已确认回到「$observedHeaderTitle」最新消息底部，请重新点「接待」建立基线",
                clearCheckpoints = true,
                clearHistoryScrollBlock = false,
            )
            latestBottomConfirmation = confirmed
        }

        LiveReceptionStepResult(
            status = status,
            pendingCount = pendingQueue.size,
            deliveredCount = deliveredCount,
            messageZh = "已确认回到「$observedHeaderTitle」最新消息底部，可以重试建立实时基线",
            sessionToken = activeSessionToken,
            awaitingBottomConfirm = false,
        )
    }

    fun enable(
        input: WindowObservationInput,
        guardDecision: GuardDecision,
        contactSession: VerifiedContactSession?,
        wsOnline: Boolean,
        screenUnlocked: Boolean,
        nowMs: Long = input.nowMs,
        allowSwitchCheckpointRestore: Boolean = false,
        requireSwitchCheckpointRestore: Boolean = false,
        expectedDeviceId: String = "",
    ): LiveReceptionStepResult = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveLiveNowLocked(nowMs, input)
        if (!screenUnlocked) {
            clearSwitchCheckpointsLocked()
            return if (requireSwitchCheckpointRestore) {
                pauseAndResetOnInvalidLocked(
                    "屏幕已锁定或熄屏，无法恢复实时接待，请在解锁并核验后重试",
                    "SCREEN_LOCKED",
                    invalidateSession = true,
                    clearCheckpoints = true,
                )
            } else if (status == LiveReceptionStatus.IDLE) {
                LiveReceptionStepResult(
                    status = LiveReceptionStatus.IDLE,
                    errorCode = "SCREEN_LOCKED",
                    messageZh = "屏幕已锁定或熄屏，无法开启实时接待，请在解锁并核验后重试",
                    sessionToken = activeSessionToken,
                )
            } else {
                pauseAndResetOnInvalidLocked(
                    "屏幕已锁定或熄屏，无法开启实时接待，请在解锁并核验后重试",
                    "SCREEN_LOCKED",
                    invalidateSession = true,
                    clearCheckpoints = true,
                )
            }
        }
        if (!wsOnline) {
            clearSwitchCheckpointsLocked()
            return if (requireSwitchCheckpointRestore) {
                pauseAndResetOnInvalidLocked(
                    "当前未连接服务端，实时接待已暂停，请上线并重新核验",
                    "WS_OFFLINE",
                    invalidateSession = true,
                    clearCheckpoints = true,
                )
            } else {
                LiveReceptionStepResult(
                    status = LiveReceptionStatus.IDLE,
                    errorCode = "WS_OFFLINE",
                    messageZh = "当前未连接服务端，请先上线后再开启接待当前会话",
                )
            }
        }
        val preErr = validateContinuityLocked(input, guardDecision, contactSession, nowMs = nowMs)
        if (preErr != null) {
            clearSwitchCheckpointsLocked()
            return if (requireSwitchCheckpointRestore) {
                pauseAndResetOnInvalidLocked(
                    preErr.second,
                    preErr.first,
                    invalidateSession = true,
                    clearCheckpoints = true,
                )
            } else {
                LiveReceptionStepResult(
                    status = LiveReceptionStatus.IDLE,
                    errorCode = preErr.first,
                    messageZh = preErr.second,
                )
            }
        }
        val sess = contactSession!!
        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromNodes(input.nodes)
        if (!parsed.ok || parsed.isGroupDetected) {
            if (allowSwitchCheckpointRestore || requireSwitchCheckpointRestore) {
                clearSwitchCheckpointsLocked()
            }
            val code = parsed.errorCode.ifBlank { "NOT_IN_PRIVATE_CHAT" }
            val msg = parsed.errorReasonZh.ifBlank { "当前窗口不是单人私聊，无法开启实时接待" }
            return if (requireSwitchCheckpointRestore) {
                pauseAndResetOnInvalidLocked(msg, code, invalidateSession = true, clearCheckpoints = true)
            } else {
                LiveReceptionStepResult(
                    status = LiveReceptionStatus.IDLE,
                    errorCode = code,
                    messageZh = msg,
                )
            }
        }
        if (parsed.hasUncertainNoticeOrBubble) {
            if (allowSwitchCheckpointRestore || requireSwitchCheckpointRestore) {
                clearSwitchCheckpointsLocked()
            }
            val msg = "当前画面存在系统通知或气泡归属不清，已保守中止建立基线，请确认画面清晰后重试"
            return if (requireSwitchCheckpointRestore) {
                pauseAndResetOnInvalidLocked(
                    msg,
                    "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                    invalidateSession = true,
                    clearCheckpoints = true,
                )
            } else {
                LiveReceptionStepResult(
                    status = LiveReceptionStatus.IDLE,
                    errorCode = "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                    messageZh = msg,
                )
            }
        }
        if (!titlesMatchContact(parsed.observedHeaderTitle, sess)) {
            if (allowSwitchCheckpointRestore || requireSwitchCheckpointRestore) {
                clearSwitchCheckpointsLocked()
            }
            val msg = "当前聊天标题与已核验联系人不一致，请先重新核验对方资料页"
            return if (requireSwitchCheckpointRestore) {
                pauseAndResetOnInvalidLocked(
                    msg,
                    "CHAT_CONTACT_MISMATCH",
                    invalidateSession = true,
                    clearCheckpoints = true,
                )
            } else {
                LiveReceptionStepResult(
                    status = LiveReceptionStatus.IDLE,
                    errorCode = "CHAT_CONTACT_MISMATCH",
                    messageZh = msg,
                )
            }
        }
        val baselineGuardRejection = evaluateBaselineScrollGuardLocked(
            input = input,
            sess = sess,
            observedHeaderTitle = parsed.observedHeaderTitle,
            ocrBlocks = null,
            nowMs = nowMs,
        )
        if (baselineGuardRejection != null) {
            if (allowSwitchCheckpointRestore || requireSwitchCheckpointRestore) {
                clearSwitchCheckpointsLocked()
            }
            val (code, msg, _) = baselineGuardRejection
            awaitingLatestBottomConfirm = true
            awaitingBottomConfirmScope = AwaitingBottomConfirmScope(
                primaryWechatId = sess.primaryWechatId,
                stableContactId = sess.stableContactId,
                serverVerificationId = sess.serverVerificationId,
                windowId = input.windowId,
                verifiedAtMs = sess.verifiedAtMs,
            )
            return if (requireSwitchCheckpointRestore) {
                pauseAndResetOnInvalidLocked(
                    reasonZh = msg,
                    errorCode = code,
                    invalidateSession = true,
                    clearCheckpoints = true,
                ).copy(awaitingBottomConfirm = true)
            } else if (status == LiveReceptionStatus.PAUSED) {
                lastErrorCode = code
                statusMessageZh = msg
                LiveReceptionStepResult(
                    status = LiveReceptionStatus.PAUSED,
                    newlyQueuedCount = 0,
                    pendingCount = pendingQueue.size,
                    deliveredCount = deliveredCount,
                    errorCode = code,
                    messageZh = msg,
                    contactSessionInvalidated = false,
                    sessionToken = activeSessionToken,
                    awaitingBottomConfirm = true,
                )
            } else if (status == LiveReceptionStatus.ACTIVE) {
                pauseAndResetOnInvalidLocked(
                    reasonZh = msg,
                    errorCode = code,
                    invalidateSession = false,
                    clearCheckpoints = true,
                ).copy(awaitingBottomConfirm = true)
            } else {
                LiveReceptionStepResult(
                    status = LiveReceptionStatus.IDLE,
                    newlyQueuedCount = 0,
                    pendingCount = 0,
                    deliveredCount = deliveredCount,
                    errorCode = code,
                    messageZh = msg,
                    awaitingBottomConfirm = true,
                )
            }
        }

        if (requireSwitchCheckpointRestore && !allowSwitchCheckpointRestore) {
            return pauseAndResetOnInvalidLocked(
                reasonZh = "跟进连续性前置条件失效，已拒绝退化为初次开启接待",
                errorCode = "FOLLOW_CHECKPOINT_MISSING",
                invalidateSession = true,
                clearCheckpoints = true,
            )
        }

        val cleanDeviceId = expectedDeviceId.trim()
        val checkpointKey = if (allowSwitchCheckpointRestore &&
            controlledReceptionEpoch > 0L &&
            sess.subscriptionId.isNotBlank() &&
            (sess.bindingVersion ?: 0) > 0
        ) {
            if (cleanDeviceId.isNotEmpty()) {
                SwitchCheckpointKey(
                    controlledEpoch = controlledReceptionEpoch,
                    subscriptionId = sess.subscriptionId.trim(),
                    bindingVersion = sess.bindingVersion,
                    deviceIdHash = sha256Hex(cleanDeviceId),
                    primaryWechatIdHash = sha256Hex(sess.primaryWechatId),
                    stableContactIdHash = sha256Hex(sess.stableContactId),
                    roleWire = sess.role.liveWire(),
                )
            } else {
                switchCheckpoints.keys.firstOrNull { k ->
                    k.controlledEpoch == controlledReceptionEpoch &&
                        k.subscriptionId == sess.subscriptionId.trim() &&
                        k.bindingVersion == sess.bindingVersion &&
                        k.primaryWechatIdHash == sha256Hex(sess.primaryWechatId) &&
                        k.stableContactIdHash == sha256Hex(sess.stableContactId) &&
                        k.roleWire == sess.role.liveWire()
                }
            }
        } else {
            null
        }
        val checkpoint = if (checkpointKey != null) switchCheckpoints.remove(checkpointKey) else null
        if (requireSwitchCheckpointRestore && (checkpoint == null || cleanDeviceId.isEmpty())) {
            return pauseAndResetOnInvalidLocked(
                reasonZh = "缺少有效的跟进连续性检查点，已拒绝退化为初次开启接待",
                errorCode = "FOLLOW_CHECKPOINT_MISSING",
                invalidateSession = true,
                clearCheckpoints = true,
            )
        }
        if (checkpoint != null) {
            if (nowMs < checkpoint.savedAtMs || (nowMs - checkpoint.savedAtMs) > MAX_SWITCH_CHECKPOINT_AGE_MS) {
                val expCode = if (requireSwitchCheckpointRestore) "FOLLOW_CHECKPOINT_EXPIRED" else "LIVE_ANCHOR_LOST"
                clearStateLocked(
                    LiveReceptionStatus.PAUSED,
                    expCode,
                    "切回会话临时记录已失效，为避免漏收或重放已暂停，请人工核对后再开启接待",
                    clearCheckpoints = true,
                )
                return LiveReceptionStepResult(
                    status = status,
                    pendingCount = pendingQueue.size,
                    deliveredCount = deliveredCount,
                    errorCode = lastErrorCode,
                    messageZh = statusMessageZh,
                    contactSessionInvalidated = true,
                    sessionToken = 0L,
                )
            }
            if (checkpoint.anchorHistory.isEmpty() || checkpoint.lastObservedAnchors.isEmpty()) {
                return pauseAndResetOnInvalidLocked(
                    reasonZh = "跟进连续性检查点缺少有效消息锚点证据，已暂停并禁止跳过连续性",
                    errorCode = "LIVE_ANCHOR_LOST",
                    invalidateSession = true,
                    clearCheckpoints = true,
                )
            }
            val cpTitleOk = !requireSwitchCheckpointRestore ||
                WeChatInAppAccountDetector.titlesMatch(parsed.observedHeaderTitle, checkpoint.displayTitle) ||
                WeChatInAppAccountDetector.titlesMatch(parsed.observedHeaderTitle, checkpoint.chatWindowTitle) ||
                (checkpoint.profileNickname.isNotBlank() && WeChatInAppAccountDetector.titlesMatch(parsed.observedHeaderTitle, checkpoint.profileNickname))
            if (!cpTitleOk) {
                return pauseAndResetOnInvalidLocked(
                    reasonZh = "跟进目标与检查点会话对象不一致，已拒绝跳过连续性",
                    errorCode = "FOLLOW_TARGET_MISMATCH",
                    invalidateSession = true,
                    clearCheckpoints = true,
                )
            }
            clearStateLocked(
                LiveReceptionStatus.ACTIVE,
                "",
                "已切回当前核验会话，正在核对离开期间消息",
                clearCheckpoints = false,
            )
            activeSessionToken = nextSessionToken++
            activeReceptionSessionId = newReceptionSessionId()
            activePrimaryWechatId = sess.primaryWechatId
            activeStableContactId = sess.stableContactId
            activeServerVerificationId = sess.serverVerificationId
            activeServerExpiresAtMs = if (sess.serverVerificationId.isNotBlank()) sess.effectiveServerExpiresAtMs() else 0L
            activeRoleWire = sess.role.liveWire()
            activeHeaderTitle = parsed.observedHeaderTitle
            activeSubscriptionId = sess.subscriptionId
            activeBindingVersion = sess.bindingVersion
            activeWindowId = input.windowId
            activeSourceProof = SOURCE_PROOF_A11Y_LIVE_CHAT
            activeOcrMode = false
            recentScrollUpAtMs = 0L
            pendingScrollUpWarning = false

            anchorHistory.addAll(checkpoint.anchorHistory)
            checkpoint.lastObservedAnchors.forEach {
                lastObservedAnchors.add(it.copy(bounds = it.bounds.copyOf()))
            }
            occurrenceCounts.putAll(checkpoint.occurrenceCounts)
            progressKeys.addAll(checkpoint.progressKeys)

            val stepRes = processParsedLiveItemsLocked(
                parsed = parsed,
                sess = sess,
                nowMs = nowMs,
                sourceProof = SOURCE_PROOF_A11Y_LIVE_CHAT,
                captureConsentMode = "",
            )
            if (stepRes.status != LiveReceptionStatus.ACTIVE) {
                val errCode = stepRes.errorCode.ifBlank { "LIVE_ANCHOR_LOST" }
                val errMsg = if (errCode == "EVENT_PAYLOAD_TOO_LARGE") {
                    stepRes.messageZh
                } else {
                    "切回已核验私聊时旧末尾连续证据不足，存在漏收风险，已暂停并请人工核对后再开启接待"
                }
                return pauseAndResetOnInvalidLocked(
                    reasonZh = errMsg,
                    errorCode = errCode,
                    invalidateSession = true,
                    clearCheckpoints = true,
                )
            }
            if (stepRes.newlyQueuedCount == 0) {
                statusMessageZh = "已切回当前核验会话，离开期间无新增入站消息（已接收消息未重放）"
                return stepRes.copy(
                    messageZh = statusMessageZh,
                    sessionToken = activeSessionToken,
                    restoredFromCheckpoint = true,
                )
            }
            return stepRes.copy(
                sessionToken = activeSessionToken,
                restoredFromCheckpoint = true,
            )
        }

        val preserveEpoch = allowSwitchCheckpointRestore && controlledReceptionEpoch > 0L
        clearStateLocked(
            LiveReceptionStatus.ACTIVE,
            "",
            "已开启当前会话实时接待，历史消息仅作基线不重复上报",
            clearCheckpoints = !preserveEpoch,
        )
        if (!preserveEpoch) {
            controlledReceptionEpoch = nextControlledEpoch++
        }
        activeSessionToken = nextSessionToken++
        activeReceptionSessionId = newReceptionSessionId()
        activePrimaryWechatId = sess.primaryWechatId
        activeStableContactId = sess.stableContactId
        activeServerVerificationId = sess.serverVerificationId
        activeServerExpiresAtMs = if (sess.serverVerificationId.isNotBlank()) sess.effectiveServerExpiresAtMs() else 0L
        activeRoleWire = sess.role.liveWire()
        activeHeaderTitle = parsed.observedHeaderTitle
        activeSubscriptionId = sess.subscriptionId
        activeBindingVersion = sess.bindingVersion
        activeWindowId = input.windowId
        activeSourceProof = SOURCE_PROOF_A11Y_LIVE_CHAT
        activeOcrMode = false
        recentScrollUpAtMs = 0L
        pendingScrollUpWarning = false

        recordBaselineItemsLocked(parsed.items)

        LiveReceptionStepResult(
            status = status,
            newlyQueuedCount = 0,
            pendingCount = pendingQueue.size,
            deliveredCount = deliveredCount,
            messageZh = statusMessageZh,
            sessionToken = activeSessionToken,
        )
    }

    internal enum class LiveDiagPhase {
        BASELINE,
        STEP,
    }

    internal enum class LiveDiagOutcome {
        OK,
        REJECT,
    }

    internal enum class LiveDiagDetail {
        BASELINE_SET,
        STEP_COLLECTED,
        LOW_CONF_TIME_BAR,
        RIGHT_SELF_LOW_CONF,
        CENTERED_NOTICE_UNCERTAIN,
        BUBBLE_SIDE_AMBIGUOUS,
        LEFT_INBOUND_LOW_CONF,
        MANAGER_BOUNDARY_UNCERTAIN,
        SCREEN_LOCKED,
        CONSENT_REQUIRED,
        WS_OFFLINE,
        CONTINUITY_INVALID,
        CONTACT_UNVERIFIED,
        PARSE_REJECTED,
        CONTACT_MISMATCH,
        SESSION_NOT_ACTIVE,
        SESSION_CHANGED,
        ANCHOR_LOST,
        HISTORY_SCROLL_UNRETURNED,
        NOT_AT_BOTTOM,
        OTHER,
    }

    internal enum class BaselineMediaDiagReason {
        NOT_ELIGIBLE_ROLE_OR_CONSENT,
        LOW_CONF_INBOUND_PRESENT,
        NO_UNCERTAIN_HISTORY,
        NO_MEDIA_OBS,
        NO_MEDIA_CANDIDATE,
        DUPLICATE_MEDIA,
        NO_INPUT_BAR,
        TRAILING_NO_TEXT,
        TRAILING_LOW_CONF,
        TRAILING_RISK_TEXT,
        TRAILING_MULTI_OR_AMBIGUOUS,
        TRAILING_MORPHOLOGY,
        OCR_BELOW_MEDIA,
        NO_BOTTOM_WHITESPACE,
        UNEXPLAINED_BELOW,
        ABOVE_NOT_ONLY_RIGHT_LOW_CONF,
        NO_BLURRED_RIGHT_ABOVE,
        RISK_SIGNAL_IN_BAND,
    }

    internal fun formatBaselineMediaRejectDiag(
        reason: BaselineMediaDiagReason,
        debugEnabled: Boolean = com.touchlink.android.BuildConfig.DEBUG,
    ): String = if (debugEnabled) {
        "LIVE_MEDIA_DIAG reason=${reason.name}"
    } else {
        ""
    }

    internal fun formatLiveMediaProbeDiag(
        probe: HistoryMediaBaselineProbe,
        delivery: MediaProbeEngineDelivery,
        debugEnabled: Boolean = com.touchlink.android.BuildConfig.DEBUG,
    ): String = if (debugEnabled) {
        "LIVE_MEDIA_PROBE stage=${probe.stage.name} reason=${probe.reason.name} " +
            "input_bar=${probe.inputBarCategory.name} input_top=${probe.inputTopBucket.name} " +
            "cands=${probe.candidateBucket.name} aspect=${probe.aspectBucket.name} " +
            "margin=${probe.marginBucket.name} delivery=${delivery.name}"
    } else {
        ""
    }

    private fun mapEngineRejectReason(reason: BaselineMediaDiagReason): MediaProbeRejectReason = when (reason) {
        BaselineMediaDiagReason.NOT_ELIGIBLE_ROLE_OR_CONSENT -> MediaProbeRejectReason.ENGINE_NOT_ELIGIBLE
        BaselineMediaDiagReason.LOW_CONF_INBOUND_PRESENT -> MediaProbeRejectReason.ENGINE_LOW_CONF_INBOUND
        BaselineMediaDiagReason.NO_UNCERTAIN_HISTORY -> MediaProbeRejectReason.ENGINE_NO_UNCERTAIN_HISTORY
        BaselineMediaDiagReason.NO_MEDIA_OBS -> MediaProbeRejectReason.ENGINE_NO_MEDIA_OBS
        BaselineMediaDiagReason.DUPLICATE_MEDIA -> MediaProbeRejectReason.MULTI_CANDIDATE
        BaselineMediaDiagReason.ABOVE_NOT_ONLY_RIGHT_LOW_CONF -> MediaProbeRejectReason.ENGINE_ABOVE_NOT_ONLY_RIGHT
        BaselineMediaDiagReason.NO_BLURRED_RIGHT_ABOVE -> MediaProbeRejectReason.ENGINE_NO_BLURRED_RIGHT_ABOVE
        BaselineMediaDiagReason.RISK_SIGNAL_IN_BAND -> MediaProbeRejectReason.ENGINE_RISK_SIGNAL
        BaselineMediaDiagReason.NO_MEDIA_CANDIDATE -> MediaProbeRejectReason.NO_COARSE_COMPONENT
        BaselineMediaDiagReason.NO_INPUT_BAR,
        BaselineMediaDiagReason.TRAILING_NO_TEXT,
        BaselineMediaDiagReason.TRAILING_LOW_CONF,
        BaselineMediaDiagReason.TRAILING_RISK_TEXT,
        BaselineMediaDiagReason.TRAILING_MULTI_OR_AMBIGUOUS,
        BaselineMediaDiagReason.TRAILING_MORPHOLOGY,
        BaselineMediaDiagReason.OCR_BELOW_MEDIA,
        BaselineMediaDiagReason.NO_BOTTOM_WHITESPACE,
        BaselineMediaDiagReason.UNEXPLAINED_BELOW -> MediaProbeRejectReason.TRAILING_OR_BOTTOM
    }

    private fun resolveBaselineMediaProbeDiag(
        ocrBlocks: List<OcrLineBlock>,
        rejectReason: BaselineMediaDiagReason?,
    ): String {
        if (!com.touchlink.android.BuildConfig.DEBUG || rejectReason == null) return ""
        val mediaObs = ocrBlocks.firstNotNullOfOrNull { it.historyMediaBoundaryObservation }
        val attachedProbe = mediaObs?.baselineProbe ?: ocrBlocks.firstNotNullOfOrNull { it.historyMediaBaselineProbe }
        val delivery = when {
            mediaObs != null -> MediaProbeEngineDelivery.ATTACHED_TO_ENGINE
            attachedProbe?.stage == MediaProbeStage.INPUT_BAR_MEASURE -> MediaProbeEngineDelivery.OBS_NULL_MEAS_FAILED
            else -> MediaProbeEngineDelivery.DROPPED_OR_UNATTACHED
        }
        val baseProbe = attachedProbe ?: if (mediaObs != null) {
            val candBucket = when {
                mediaObs.status == HistoryMediaBoundaryStatus.DUPLICATE_OR_AMBIGUOUS || mediaObs.candidateCount > 1 ->
                    MediaProbeCandidateBucket.VALID_2_PLUS
                mediaObs.status == HistoryMediaBoundaryStatus.UNIQUE_COMPLETE && mediaObs.candidateCount == 1 ->
                    MediaProbeCandidateBucket.VALID_1
                else -> MediaProbeCandidateBucket.ZERO
            }
            val topNorm = if (mediaObs.hasInputBarStructure && mediaObs.inputBarTopPx > 0 && mediaObs.frameHeightPx > 0) {
                ((mediaObs.inputBarTopPx * 1000) / mediaObs.frameHeightPx).coerceIn(0, 1000)
            } else {
                null
            }
            val topBucket = when {
                topNorm == null -> MediaProbeInputTopBucket.NONE
                topNorm < 865 -> MediaProbeInputTopBucket.LT_865
                topNorm <= 904 -> MediaProbeInputTopBucket.B865_904
                topNorm <= 965 -> MediaProbeInputTopBucket.B905_965
                else -> MediaProbeInputTopBucket.GT_965
            }
            HistoryMediaBaselineProbe(
                inputBarCategory = if (mediaObs.hasInputBarStructure) {
                    MediaProbeInputBarCategory.PIXEL_ONLY
                } else {
                    MediaProbeInputBarCategory.NONE_FALLBACK
                },
                inputTopBucket = topBucket,
                candidateBucket = candBucket,
                aspectBucket = LocalScreenOcrCapture.classifyFrameAspectBucket(mediaObs.frameWidthPx, mediaObs.frameHeightPx),
            )
        } else {
            HistoryMediaBaselineProbe()
        }
        val engineRejectedAfterComplete = rejectReason in setOf(
            BaselineMediaDiagReason.NOT_ELIGIBLE_ROLE_OR_CONSENT,
            BaselineMediaDiagReason.LOW_CONF_INBOUND_PRESENT,
            BaselineMediaDiagReason.NO_UNCERTAIN_HISTORY,
            BaselineMediaDiagReason.ABOVE_NOT_ONLY_RIGHT_LOW_CONF,
            BaselineMediaDiagReason.NO_BLURRED_RIGHT_ABOVE,
            BaselineMediaDiagReason.RISK_SIGNAL_IN_BAND,
        )
        val (resolvedStage, resolvedReason) = when {
            mediaObs == null -> {
                if (attachedProbe != null && attachedProbe.stage != MediaProbeStage.NONE) {
                    attachedProbe.stage to attachedProbe.reason
                } else {
                    MediaProbeStage.ENGINE_BASELINE to mapEngineRejectReason(rejectReason)
                }
            }
            mediaObs.status == HistoryMediaBoundaryStatus.UNIQUE_COMPLETE &&
                !mediaObs.hasUnexplainedContentBelowMedia &&
                mediaObs.hasNeutralBottomWhitespace &&
                engineRejectedAfterComplete -> {
                MediaProbeStage.ENGINE_BASELINE to mapEngineRejectReason(rejectReason)
            }
            attachedProbe != null && attachedProbe.stage != MediaProbeStage.NONE -> {
                attachedProbe.stage to attachedProbe.reason
            }
            else -> {
                val fallbackStage = when (mediaObs.status) {
                    HistoryMediaBoundaryStatus.DUPLICATE_OR_AMBIGUOUS -> MediaProbeStage.MULTI_CANDIDATE
                    HistoryMediaBoundaryStatus.UNIQUE_COMPLETE -> MediaProbeStage.TRAILING_OR_BOTTOM
                    HistoryMediaBoundaryStatus.NONE -> MediaProbeStage.COARSE_COMPONENT
                }
                fallbackStage to mapEngineRejectReason(rejectReason)
            }
        }
        return formatLiveMediaProbeDiag(
            probe = baseProbe.copy(stage = resolvedStage, reason = resolvedReason),
            delivery = delivery,
            debugEnabled = true,
        )
    }

    private fun LiveReceptionStepResult.withBaselineMediaRejectDiag(
        reason: BaselineMediaDiagReason?,
        probeDiag: String = "",
    ): LiveReceptionStepResult = if (reason != null && com.touchlink.android.BuildConfig.DEBUG) {
        copy(
            mediaBoundaryRejectDiag = formatBaselineMediaRejectDiag(reason, debugEnabled = true),
            mediaBoundaryProbeDiag = probeDiag,
        )
    } else {
        this
    }

    internal fun formatLiveDiagLine(
        phase: LiveDiagPhase,
        outcome: LiveDiagOutcome,
        detail: LiveDiagDetail,
        debugEnabled: Boolean = com.touchlink.android.BuildConfig.DEBUG,
    ): String = if (debugEnabled) {
        "LIVE_DIAG phase=${phase.name} result=${outcome.name} detail=${detail.name}"
    } else {
        ""
    }

    private fun LiveReceptionStepResult.withLiveDiag(
        phase: LiveDiagPhase,
        outcome: LiveDiagOutcome,
        detail: LiveDiagDetail,
    ): LiveReceptionStepResult = if (com.touchlink.android.BuildConfig.DEBUG) {
        copy(debugDiagnostic = formatLiveDiagLine(phase, outcome, detail, debugEnabled = true))
    } else {
        this
    }

    private fun resolveUncertainDiagDetail(
        parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen,
        isManager: Boolean,
    ): LiveDiagDetail = when {
        parsed.hasLowConfidenceInbound -> LiveDiagDetail.LEFT_INBOUND_LOW_CONF
        parsed.hasUncertainNoticeOrBubble -> when (parsed.uncertainDetail) {
            WeChatChatBackfillVerifier.PrivateChatUncertainDetail.LOW_CONF_TIME_BAR -> LiveDiagDetail.LOW_CONF_TIME_BAR
            WeChatChatBackfillVerifier.PrivateChatUncertainDetail.RIGHT_SELF_LOW_CONF -> LiveDiagDetail.RIGHT_SELF_LOW_CONF
            WeChatChatBackfillVerifier.PrivateChatUncertainDetail.CENTERED_NOTICE_UNCERTAIN -> LiveDiagDetail.CENTERED_NOTICE_UNCERTAIN
            WeChatChatBackfillVerifier.PrivateChatUncertainDetail.BUBBLE_SIDE_AMBIGUOUS -> LiveDiagDetail.BUBBLE_SIDE_AMBIGUOUS
            WeChatChatBackfillVerifier.PrivateChatUncertainDetail.LEFT_INBOUND_LOW_CONF -> LiveDiagDetail.LEFT_INBOUND_LOW_CONF
            WeChatChatBackfillVerifier.PrivateChatUncertainDetail.MANAGER_BOUNDARY_UNCERTAIN -> LiveDiagDetail.MANAGER_BOUNDARY_UNCERTAIN
            WeChatChatBackfillVerifier.PrivateChatUncertainDetail.NONE,
            WeChatChatBackfillVerifier.PrivateChatUncertainDetail.OTHER -> LiveDiagDetail.OTHER
        }
        isManager && parsed.hasUncertainInboundBoundary -> LiveDiagDetail.MANAGER_BOUNDARY_UNCERTAIN
        else -> LiveDiagDetail.OTHER
    }

    fun enableFromOcr(
        ocrBlocks: List<OcrLineBlock>,
        input: WindowObservationInput,
        guardDecision: GuardDecision,
        contactSession: VerifiedContactSession?,
        wsOnline: Boolean,
        screenUnlocked: Boolean,
        nowMs: Long = input.nowMs,
        explicitOneTimeUserConsent: Boolean = false,
    ): LiveReceptionStepResult = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveLiveNowLocked(nowMs, input)
        clearSwitchCheckpointsLocked()
        if (!screenUnlocked) {
            val res = if (status == LiveReceptionStatus.IDLE) {
                LiveReceptionStepResult(
                    status = LiveReceptionStatus.IDLE,
                    errorCode = "SCREEN_LOCKED",
                    messageZh = "屏幕已锁定或熄屏，无法开启实时接待，请在解锁并核验后重试",
                    sessionToken = activeSessionToken,
                )
            } else {
                pauseAndResetOnInvalidLocked(
                    "屏幕已锁定或熄屏，无法开启实时接待，请在解锁并核验后重试",
                    "SCREEN_LOCKED",
                    invalidateSession = true,
                )
            }
            return res.withLiveDiag(LiveDiagPhase.BASELINE, LiveDiagOutcome.REJECT, LiveDiagDetail.SCREEN_LOCKED)
        }
        if (!explicitOneTimeUserConsent) {
            return LiveReceptionStepResult(
                status = LiveReceptionStatus.IDLE,
                errorCode = "SCREEN_CONSENT_REQUIRED",
                messageZh = "本机屏幕识字建立实时基线必须经过本次系统单次明确授权",
            ).withLiveDiag(LiveDiagPhase.BASELINE, LiveDiagOutcome.REJECT, LiveDiagDetail.CONSENT_REQUIRED)
        }
        if (!wsOnline) {
            return LiveReceptionStepResult(
                status = LiveReceptionStatus.IDLE,
                errorCode = "WS_OFFLINE",
                messageZh = "当前未连接服务端，请先上线后再开启接待当前会话",
            ).withLiveDiag(LiveDiagPhase.BASELINE, LiveDiagOutcome.REJECT, LiveDiagDetail.WS_OFFLINE)
        }
        val preErr = validateContinuityLocked(input, guardDecision, contactSession, allowEmptyNodes = true, nowMs = nowMs)
        if (preErr != null) {
            return LiveReceptionStepResult(
                status = LiveReceptionStatus.IDLE,
                errorCode = preErr.first,
                messageZh = preErr.second,
            ).withLiveDiag(LiveDiagPhase.BASELINE, LiveDiagOutcome.REJECT, LiveDiagDetail.CONTINUITY_INVALID)
        }
        val sess = contactSession!!
        if (sess.sourceProof != SOURCE_PROOF_OCR_CONTACT_PROFILE && sess.sourceProof != SOURCE_PROOF_A11Y_CONTACT_PROFILE) {
            return LiveReceptionStepResult(
                status = LiveReceptionStatus.IDLE,
                errorCode = "CONTACT_UNVERIFIED",
                messageZh = "缺少有效的联系人资料页核验凭证，请先完成资料页微信号核验",
            ).withLiveDiag(LiveDiagPhase.BASELINE, LiveDiagOutcome.REJECT, LiveDiagDetail.CONTACT_UNVERIFIED)
        }
        val isManager = sess.role == ContactVerificationRole.MANAGER
        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
            blocks = ocrBlocks,
            conservativeManagerMode = isManager,
        )
        if (!parsed.ok || parsed.isGroupDetected) {
            return LiveReceptionStepResult(
                status = LiveReceptionStatus.IDLE,
                errorCode = parsed.errorCode.ifBlank { "NOT_IN_PRIVATE_CHAT" },
                messageZh = parsed.errorReasonZh.ifBlank { "当前窗口不是单人私聊，无法建立实时基线" },
            ).withLiveDiag(LiveDiagPhase.BASELINE, LiveDiagOutcome.REJECT, LiveDiagDetail.PARSE_REJECTED)
        }
        var baselineMediaBoundary: ActiveHistoryMediaBoundary? = null
        var baselineMediaRejectReason: BaselineMediaDiagReason? = null
        if (parsed.hasUncertainNoticeOrBubble || parsed.hasLowConfidenceInbound || (isManager && parsed.hasUncertainInboundBoundary)) {
            val matchedTitle = titlesMatchContact(parsed.observedHeaderTitle, sess)
            val resolvedOutcome = if (!isManager &&
                sess.role == ContactVerificationRole.CUSTOMER &&
                explicitOneTimeUserConsent &&
                matchedTitle
            ) {
                tryResolveHistoryMediaBaselineBoundary(
                    ocrBlocks = ocrBlocks,
                    parsed = parsed,
                )
            } else {
                BaselineMediaResolveOutcome.Rejected(BaselineMediaDiagReason.NOT_ELIGIBLE_ROLE_OR_CONSENT)
            }
            when (resolvedOutcome) {
                is BaselineMediaResolveOutcome.Resolved -> baselineMediaBoundary = resolvedOutcome.boundary
                is BaselineMediaResolveOutcome.Rejected -> baselineMediaRejectReason = resolvedOutcome.reason
            }
            if (baselineMediaBoundary == null) {
                val code = when {
                    parsed.hasLowConfidenceInbound -> "OCR_LOW_CONFIDENCE"
                    parsed.hasUncertainNoticeOrBubble -> "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN"
                    else -> "OCR_BUBBLE_BOUNDARY_UNCERTAIN"
                }
                val msg = when (code) {
                    "OCR_LOW_CONFIDENCE" -> "识字置信度不足，已保守拒绝建立基线，请确认画面清晰后重试"
                    "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN" -> "检测到消息气泡与系统通知归属或识字不清，已保守拒绝建立基线，请确认画面清晰后重试"
                    else -> "检测到经理指令存在邻近换行但缺少气泡边界结构证据，已保守拒绝建立基线，请确认画面清晰后重试"
                }
                return LiveReceptionStepResult(
                    status = LiveReceptionStatus.IDLE,
                    errorCode = code,
                    messageZh = msg,
                ).withLiveDiag(
                    LiveDiagPhase.BASELINE,
                    LiveDiagOutcome.REJECT,
                    resolveUncertainDiagDetail(parsed, isManager),
                ).withBaselineMediaRejectDiag(
                    reason = baselineMediaRejectReason,
                    probeDiag = resolveBaselineMediaProbeDiag(ocrBlocks, baselineMediaRejectReason),
                )
            }
        }
        if (!titlesMatchContact(parsed.observedHeaderTitle, sess)) {
            return LiveReceptionStepResult(
                status = LiveReceptionStatus.IDLE,
                errorCode = "CHAT_CONTACT_MISMATCH",
                messageZh = "当前聊天标题「${parsed.observedHeaderTitle}」与已核验联系人「${sess.displayTitle}」不一致，请回到对方私聊",
            ).withLiveDiag(LiveDiagPhase.BASELINE, LiveDiagOutcome.REJECT, LiveDiagDetail.CONTACT_MISMATCH)
        }
        val baselineGuardRejection = evaluateBaselineScrollGuardLocked(
            input = input,
            sess = sess,
            observedHeaderTitle = parsed.observedHeaderTitle,
            ocrBlocks = ocrBlocks,
            nowMs = nowMs,
        )
        if (baselineGuardRejection != null) {
            val (code, msg, detail) = baselineGuardRejection
            awaitingLatestBottomConfirm = true
            awaitingBottomConfirmScope = AwaitingBottomConfirmScope(
                primaryWechatId = sess.primaryWechatId,
                stableContactId = sess.stableContactId,
                serverVerificationId = sess.serverVerificationId,
                windowId = input.windowId,
                verifiedAtMs = sess.verifiedAtMs,
            )
            val rejectedRes = when (status) {
                LiveReceptionStatus.PAUSED -> {
                    lastErrorCode = code
                    statusMessageZh = msg
                    LiveReceptionStepResult(
                        status = LiveReceptionStatus.PAUSED,
                        newlyQueuedCount = 0,
                        pendingCount = pendingQueue.size,
                        deliveredCount = deliveredCount,
                        errorCode = code,
                        messageZh = msg,
                        contactSessionInvalidated = false,
                        sessionToken = activeSessionToken,
                        awaitingBottomConfirm = true,
                    )
                }
                LiveReceptionStatus.ACTIVE -> {
                    pauseAndResetOnInvalidLocked(
                        reasonZh = msg,
                        errorCode = code,
                        invalidateSession = false,
                        clearCheckpoints = true,
                    ).copy(awaitingBottomConfirm = true)
                }
                LiveReceptionStatus.IDLE -> {
                    LiveReceptionStepResult(
                        status = LiveReceptionStatus.IDLE,
                        newlyQueuedCount = 0,
                        pendingCount = 0,
                        deliveredCount = deliveredCount,
                        errorCode = code,
                        messageZh = msg,
                        awaitingBottomConfirm = true,
                    )
                }
            }
            return rejectedRes.withLiveDiag(LiveDiagPhase.BASELINE, LiveDiagOutcome.REJECT, detail)
        }

        clearStateLocked(
            LiveReceptionStatus.ACTIVE,
            "",
            "已通过本机识字建立「${parsed.observedHeaderTitle}」私聊基线（历史不重复上报），有新来信时请点「识字」采集可见增量",
            clearHistoryScrollBlock = true,
        )
        activeSessionToken = nextSessionToken++
        activeReceptionSessionId = newReceptionSessionId()
        activePrimaryWechatId = sess.primaryWechatId
        activeStableContactId = sess.stableContactId
        activeServerVerificationId = sess.serverVerificationId
        activeServerExpiresAtMs = if (sess.serverVerificationId.isNotBlank()) sess.effectiveServerExpiresAtMs() else 0L
        activeRoleWire = sess.role.liveWire()
        activeHeaderTitle = parsed.observedHeaderTitle
        activeSubscriptionId = sess.subscriptionId
        activeBindingVersion = sess.bindingVersion
        activeWindowId = input.windowId
        activeSourceProof = SOURCE_PROOF_OCR_LIVE_CHAT
        activeOcrMode = true
        recentScrollUpAtMs = 0L
        pendingScrollUpWarning = false

        if (baselineMediaBoundary != null) {
            activeHistoryMediaBoundary = baselineMediaBoundary
            val mediaObsForBaseline = ocrBlocks.firstNotNullOfOrNull { it.historyMediaBoundaryObservation }
            if (mediaObsForBaseline != null) {
                val (_, effectiveBaselineParsed) = resolveEffectiveOcrStateForMediaBoundary(
                    ocrBlocks = ocrBlocks,
                    parsed = parsed,
                    mediaObs = mediaObsForBaseline,
                    conservativeManagerMode = isManager,
                )
                val boundaryBottomNorm = baselineMediaBoundary.trailingRow?.boundsNorm?.getOrNull(3)
                    ?: baselineMediaBoundary.mediaBoundsNorm[3]
                val baselinePostMediaItems = effectiveBaselineParsed.items.filter {
                    it.bounds[1] >= boundaryBottomNorm - 6
                }
                if (baselinePostMediaItems.isNotEmpty()) {
                    recordBaselineItemsLocked(baselinePostMediaItems)
                }
            }
        } else {
            recordBaselineItemsLocked(parsed.items)
        }

        LiveReceptionStepResult(
            status = status,
            newlyQueuedCount = 0,
            pendingCount = pendingQueue.size,
            deliveredCount = deliveredCount,
            messageZh = statusMessageZh,
            sessionToken = activeSessionToken,
        ).withLiveDiag(LiveDiagPhase.BASELINE, LiveDiagOutcome.OK, LiveDiagDetail.BASELINE_SET)
    }

    fun step(
        input: WindowObservationInput,
        guardDecision: GuardDecision,
        contactSession: VerifiedContactSession?,
        wsOnline: Boolean,
        screenUnlocked: Boolean,
        nowMs: Long = input.nowMs,
    ): LiveReceptionStepResult = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveLiveNowLocked(nowMs, input)
        if (status == LiveReceptionStatus.IDLE) {
            return LiveReceptionStepResult(
                status = LiveReceptionStatus.IDLE,
                pendingCount = pendingQueue.size,
                deliveredCount = deliveredCount,
                messageZh = statusMessageZh,
            )
        }
        if (status == LiveReceptionStatus.PAUSED && activeSessionToken <= 0L) {
            return snapshotState()
        }

        if (!screenUnlocked) {
            return pauseAndResetOnInvalidLocked(
                "屏幕已熄屏或锁定，实时接待已暂停，解锁后请重新核验当前会话",
                "SCREEN_LOCKED",
                invalidateSession = true,
            )
        }

        if (guardDecision.source == WeChatWindowSource.CLONE_B ||
            guardDecision.source == WeChatWindowSource.DUAL_APP_CHOOSER ||
            input.osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(input.windowTitle)
        ) {
            return pauseAndResetOnInvalidLocked(
                "检测到分身或双开选择窗口，已停止读取并暂停实时接待",
                if (guardDecision.source == WeChatWindowSource.DUAL_APP_CHOOSER) "DUAL_APP_CHOOSER_ACTIVE" else "CLONE_WINDOW_FORBIDDEN",
                invalidateSession = true,
            )
        }

        if (!WeChatInAppAccountDetector.isWeChatPackage(input.pkg)) {
            val snap = pendingOcrConsentSnapshot
            val trustedConsentDialog = snap != null &&
                nowMs in snap.createdAtMs..snap.expiresAtMs &&
                activeOcrMode &&
                WeChatInAppAccountDetector.isTrustedSystemProjectionConsentWindow(
                    pkg = input.pkg,
                    activity = input.activity,
                    windowTitle = input.windowTitle,
                )
            if (trustedConsentDialog) {
                status = LiveReceptionStatus.PAUSED
                lastErrorCode = "OCR_CONSENT_SUSPENDED"
                statusMessageZh = "正在等待单次屏幕识字系统授权，请确认后自动恢复当前会话"
                return LiveReceptionStepResult(
                    status = status,
                    pendingCount = pendingQueue.size,
                    deliveredCount = deliveredCount,
                    errorCode = lastErrorCode,
                    messageZh = statusMessageZh,
                    contactSessionInvalidated = false,
                    sessionToken = activeSessionToken,
                )
            }
            return pauseAndResetOnInvalidLocked(
                "已离开微信前台窗口，实时接待已暂停，返回后请重新核验",
                "LEFT_WECHAT",
                invalidateSession = true,
            )
        }

        if (status == LiveReceptionStatus.PAUSED && lastErrorCode == "OCR_CONSENT_SUSPENDED") {
            val snap = pendingOcrConsentSnapshot
            if (snap == null || nowMs > snap.expiresAtMs || nowMs < snap.createdAtMs) {
                return pauseAndResetOnInvalidLocked(
                    "单次屏幕识字授权已超时或失效，实时接待已暂停，请重新核验",
                    "OCR_CONSENT_TIMEOUT",
                    invalidateSession = true,
                )
            }
            if (guardDecision.errorCode == "IN_APP_ACCOUNT_SWITCHED" ||
                guardDecision.errorCode == "IN_APP_ACCOUNT_SWITCH_UI" ||
                (snap.expectedWindowId > 0 && input.windowId > 0 && snap.expectedWindowId != input.windowId)
            ) {
                return pauseAndResetOnInvalidLocked(
                    "微信窗口或账号状态已变更，实时接待已暂停，请重新核验",
                    guardDecision.errorCode.ifBlank { "WINDOW_CONTEXT_CHANGED" },
                    invalidateSession = true,
                )
            }
            return LiveReceptionStepResult(
                status = status,
                pendingCount = pendingQueue.size,
                deliveredCount = deliveredCount,
                errorCode = lastErrorCode,
                messageZh = statusMessageZh,
                contactSessionInvalidated = false,
                sessionToken = activeSessionToken,
            )
        }

        val contErr = validateContinuityLocked(input, guardDecision, contactSession, allowEmptyNodes = activeOcrMode, nowMs = nowMs)
        if (contErr != null) {
            return pauseAndResetOnInvalidLocked(
                contErr.second,
                contErr.first,
                invalidateSession = true,
            )
        }

        val sess = contactSession!!
        if (sess.serverVerificationId != activeServerVerificationId ||
            sess.stableContactId != activeStableContactId ||
            sess.primaryWechatId != activePrimaryWechatId ||
            (activeWindowId > 0 && input.windowId > 0 && input.windowId != activeWindowId)
        ) {
            return pauseAndResetOnInvalidLocked(
                "会话窗口或联系人已变更，实时接待已暂停，请重新核验",
                "CONTACT_SESSION_CHANGED",
                invalidateSession = true,
            )
        }

        if (activeOcrMode) {
            if (!wsOnline) {
                status = LiveReceptionStatus.PAUSED
                lastErrorCode = "WS_OFFLINE"
                statusMessageZh = "网络或服务连接已断开，OCR 实时接待已暂停，恢复在线后可继续"
                return LiveReceptionStepResult(
                    status = status,
                    pendingCount = pendingQueue.size,
                    deliveredCount = deliveredCount,
                    errorCode = lastErrorCode,
                    messageZh = statusMessageZh,
                    contactSessionInvalidated = false,
                )
            }
            if (status == LiveReceptionStatus.PAUSED && lastErrorCode in RECOVERABLE_CONNECTION_PAUSE_CODES) {
                status = LiveReceptionStatus.ACTIVE
                lastErrorCode = ""
                statusMessageZh = "连接已恢复，可继续点击「识字」采集当前私聊可见增量"
            }
            return LiveReceptionStepResult(
                status = status,
                pendingCount = pendingQueue.size,
                deliveredCount = deliveredCount,
                errorCode = lastErrorCode,
                messageZh = statusMessageZh,
                sessionToken = activeSessionToken,
            )
        }

        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromNodes(input.nodes)
        if (!parsed.ok || parsed.isGroupDetected) {
            val code = parsed.errorCode.ifBlank { "NOT_IN_PRIVATE_CHAT" }
            val msg = if (parsed.isGroupDetected) {
                "检测到群聊窗口，已停止接待并清除会话凭证"
            } else {
                "已退出当前私聊页面，实时接待已暂停，请重新核验"
            }
            return pauseAndResetOnInvalidLocked(msg, code, invalidateSession = true)
        }

        if (!titlesMatchContact(parsed.observedHeaderTitle, sess)) {
            return pauseAndResetOnInvalidLocked(
                "当前聊天对象已切换，实时接待已暂停，请重新核验对方资料页",
                "CHAT_CONTACT_CHANGED",
                invalidateSession = true,
            )
        }

        if (parsed.hasUncertainNoticeOrBubble) {
            status = LiveReceptionStatus.PAUSED
            lastErrorCode = "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN"
            statusMessageZh = "检测到消息气泡与系统通知归属不清，已保守暂停而不误发送，请确认画面清晰后重试"
            return LiveReceptionStepResult(
                status = status,
                pendingCount = pendingQueue.size,
                deliveredCount = deliveredCount,
                errorCode = lastErrorCode,
                messageZh = statusMessageZh,
                contactSessionInvalidated = false,
                sessionToken = activeSessionToken,
            )
        }

        if (!wsOnline) {
            status = LiveReceptionStatus.PAUSED
            lastErrorCode = "WS_OFFLINE"
            statusMessageZh = "网络或服务连接已断开，实时接待已暂停，恢复在线后可继续"
            return LiveReceptionStepResult(
                status = status,
                pendingCount = pendingQueue.size,
                deliveredCount = deliveredCount,
                errorCode = lastErrorCode,
                messageZh = statusMessageZh,
                contactSessionInvalidated = false,
                sessionToken = activeSessionToken,
            )
        }

        if (status == LiveReceptionStatus.PAUSED) {
            if (lastErrorCode in RECOVERABLE_CONNECTION_PAUSE_CODES || lastErrorCode == "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN") {
                status = LiveReceptionStatus.ACTIVE
                lastErrorCode = ""
                statusMessageZh = "连接已恢复，正在继续接待当前会话"
            } else {
                return LiveReceptionStepResult(
                    status = status,
                    pendingCount = pendingQueue.size,
                    deliveredCount = deliveredCount,
                    errorCode = lastErrorCode,
                    messageZh = statusMessageZh,
                    contactSessionInvalidated = false,
                    sessionToken = activeSessionToken,
                )
            }
        }

        return processParsedLiveItemsLocked(
            parsed = parsed,
            sess = sess,
            nowMs = nowMs,
            sourceProof = SOURCE_PROOF_A11Y_LIVE_CHAT,
            captureConsentMode = "",
        )
    }

    fun stepFromOcr(
        ocrBlocks: List<OcrLineBlock>,
        input: WindowObservationInput,
        guardDecision: GuardDecision,
        contactSession: VerifiedContactSession?,
        wsOnline: Boolean,
        screenUnlocked: Boolean,
        nowMs: Long = input.nowMs,
        explicitOneTimeUserConsent: Boolean = false,
    ): LiveReceptionStepResult = synchronized(lock) {
        @Suppress("NAME_SHADOWING")
        val nowMs = resolveLiveNowLocked(nowMs, input)
        clearSwitchCheckpointsLocked()
        if (status == LiveReceptionStatus.IDLE) {
            return LiveReceptionStepResult(
                status = LiveReceptionStatus.IDLE,
                pendingCount = pendingQueue.size,
                deliveredCount = deliveredCount,
                errorCode = "LIVE_NOT_ACTIVE",
                messageZh = "尚未建立私聊实时基线，请先返回已核验私聊并点「接待」",
            ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.SESSION_NOT_ACTIVE)
        }
        if (status == LiveReceptionStatus.PAUSED && activeSessionToken <= 0L) {
            val detail = if (lastErrorCode in RECEIPT_INTERRUPTION_ERROR_CODES) {
                LiveDiagDetail.CONTINUITY_INVALID
            } else {
                LiveDiagDetail.SESSION_NOT_ACTIVE
            }
            return snapshotState().withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, detail)
        }
        if (!explicitOneTimeUserConsent) {
            return LiveReceptionStepResult(
                status = status,
                pendingCount = pendingQueue.size,
                deliveredCount = deliveredCount,
                errorCode = "SCREEN_CONSENT_REQUIRED",
                messageZh = "本机屏幕识字采集增量必须经过本次系统单次明确授权",
            ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.CONSENT_REQUIRED)
        }
        if (!screenUnlocked) {
            return pauseAndResetOnInvalidLocked(
                "屏幕已熄屏或锁定，实时接待已暂停，解锁后请重新核验当前会话",
                "SCREEN_LOCKED",
                invalidateSession = true,
            ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.SCREEN_LOCKED)
        }
        if (guardDecision.source == WeChatWindowSource.CLONE_B ||
            guardDecision.source == WeChatWindowSource.DUAL_APP_CHOOSER ||
            input.osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(input.windowTitle)
        ) {
            return pauseAndResetOnInvalidLocked(
                "检测到分身或双开选择窗口，已停止读取并暂停实时接待",
                if (guardDecision.source == WeChatWindowSource.DUAL_APP_CHOOSER) "DUAL_APP_CHOOSER_ACTIVE" else "CLONE_WINDOW_FORBIDDEN",
                invalidateSession = true,
            ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.CONTINUITY_INVALID)
        }
        if (!WeChatInAppAccountDetector.isWeChatPackage(input.pkg)) {
            val snap = pendingOcrConsentSnapshot
            val trustedConsentDialog = snap != null &&
                nowMs in snap.createdAtMs..snap.expiresAtMs &&
                activeOcrMode &&
                WeChatInAppAccountDetector.isTrustedSystemProjectionConsentWindow(
                    pkg = input.pkg,
                    activity = input.activity,
                    windowTitle = input.windowTitle,
                )
            if (trustedConsentDialog) {
                status = LiveReceptionStatus.PAUSED
                lastErrorCode = "OCR_CONSENT_SUSPENDED"
                statusMessageZh = "正在等待单次屏幕识字系统授权，请确认后自动恢复当前会话"
                return LiveReceptionStepResult(
                    status = status,
                    pendingCount = pendingQueue.size,
                    deliveredCount = deliveredCount,
                    errorCode = lastErrorCode,
                    messageZh = statusMessageZh,
                    contactSessionInvalidated = false,
                    sessionToken = activeSessionToken,
                ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.CONSENT_REQUIRED)
            }
            return pauseAndResetOnInvalidLocked(
                "已离开微信前台窗口，实时接待已暂停，返回后请重新核验",
                "LEFT_WECHAT",
                invalidateSession = true,
            ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.CONTINUITY_INVALID)
        }

        if (status == LiveReceptionStatus.PAUSED && lastErrorCode == "OCR_CONSENT_SUSPENDED") {
            val snap = pendingOcrConsentSnapshot
            if (snap == null || nowMs > snap.expiresAtMs || nowMs < snap.createdAtMs) {
                return pauseAndResetOnInvalidLocked(
                    "单次屏幕识字授权已超时或失效，实时接待已暂停，请重新核验",
                    "OCR_CONSENT_TIMEOUT",
                    invalidateSession = true,
                ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.CONSENT_REQUIRED)
            }
            if (guardDecision.errorCode == "IN_APP_ACCOUNT_SWITCHED" ||
                guardDecision.errorCode == "IN_APP_ACCOUNT_SWITCH_UI" ||
                (snap.expectedWindowId > 0 && input.windowId > 0 && snap.expectedWindowId != input.windowId)
            ) {
                return pauseAndResetOnInvalidLocked(
                    "微信窗口或账号状态已变更，实时接待已暂停，请重新核验",
                    guardDecision.errorCode.ifBlank { "WINDOW_CONTEXT_CHANGED" },
                    invalidateSession = true,
                ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.CONTINUITY_INVALID)
            }
            return LiveReceptionStepResult(
                status = status,
                pendingCount = pendingQueue.size,
                deliveredCount = deliveredCount,
                errorCode = lastErrorCode,
                messageZh = statusMessageZh,
                contactSessionInvalidated = false,
                sessionToken = activeSessionToken,
            ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.CONSENT_REQUIRED)
        }
        val contErr = validateContinuityLocked(input, guardDecision, contactSession, allowEmptyNodes = true, nowMs = nowMs)
        if (contErr != null) {
            return pauseAndResetOnInvalidLocked(
                contErr.second,
                contErr.first,
                invalidateSession = true,
            ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.CONTINUITY_INVALID)
        }
        val sess = contactSession!!
        if (sess.serverVerificationId != activeServerVerificationId ||
            sess.stableContactId != activeStableContactId ||
            sess.primaryWechatId != activePrimaryWechatId ||
            (activeWindowId > 0 && input.windowId > 0 && input.windowId != activeWindowId)
        ) {
            return pauseAndResetOnInvalidLocked(
                "会话窗口或联系人已变更，实时接待已暂停，请重新核验",
                "CONTACT_SESSION_CHANGED",
                invalidateSession = true,
            ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.SESSION_CHANGED)
        }

        val isManager = sess.role == ContactVerificationRole.MANAGER
        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
            blocks = ocrBlocks,
            conservativeManagerMode = isManager,
        )
        if (!parsed.ok || parsed.isGroupDetected) {
            val code = parsed.errorCode.ifBlank { "NOT_IN_PRIVATE_CHAT" }
            val msg = if (parsed.isGroupDetected) {
                "检测到群聊窗口，已停止接待并清除会话凭证"
            } else {
                parsed.errorReasonZh.ifBlank { "当前画面不是已核验私聊，实时接待已暂停，请重新核验" }
            }
            return pauseAndResetOnInvalidLocked(msg, code, invalidateSession = true)
                .withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.PARSE_REJECTED)
        }
        if (!titlesMatchContact(parsed.observedHeaderTitle, sess)) {
            return pauseAndResetOnInvalidLocked(
                "当前聊天对象已切换，实时接待已暂停，请重新核验对方资料页",
                "CHAT_CONTACT_CHANGED",
                invalidateSession = true,
            ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.CONTACT_MISMATCH)
        }
        val currentMediaBoundary = activeHistoryMediaBoundary
        if (currentMediaBoundary != null) {
            if (isManager || sess.role != ContactVerificationRole.CUSTOMER) {
                return pauseAndResetOnInvalidLocked(
                    "当前会话身份不符合本地历史媒体边界条件，实时接待已暂停，请重新核验",
                    "LIVE_ANCHOR_LOST",
                    invalidateSession = true,
                ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.ANCHOR_LOST)
            }
            if (status == LiveReceptionStatus.PAUSED &&
                lastErrorCode !in RECOVERABLE_CONNECTION_PAUSE_CODES &&
                lastErrorCode !in RECOVERABLE_OCR_PAUSE_CODES
            ) {
                return LiveReceptionStepResult(
                    status = status,
                    pendingCount = pendingQueue.size,
                    deliveredCount = deliveredCount,
                    errorCode = lastErrorCode,
                    messageZh = statusMessageZh,
                    contactSessionInvalidated = false,
                    sessionToken = activeSessionToken,
                ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.SESSION_NOT_ACTIVE)
            }
            val mediaObs = ocrBlocks.firstNotNullOfOrNull { it.historyMediaBoundaryObservation }
            if (mediaObs == null ||
                mediaObs.status != HistoryMediaBoundaryStatus.UNIQUE_COMPLETE ||
                mediaObs.candidateCount != 1 ||
                !matchesStableHistoryMediaBoundary(currentMediaBoundary, mediaObs)
            ) {
                status = LiveReceptionStatus.PAUSED
                lastErrorCode = "LIVE_ANCHOR_LOST"
                statusMessageZh = "本地历史媒体边界消失、重复、位移异常或内容变化，实时接待已暂停，请回到最新消息处重新核对"
                return LiveReceptionStepResult(
                    status = status,
                    newlyQueuedCount = 0,
                    pendingCount = pendingQueue.size,
                    deliveredCount = deliveredCount,
                    errorCode = lastErrorCode,
                    messageZh = statusMessageZh,
                    contactSessionInvalidated = false,
                    sessionToken = activeSessionToken,
                ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.ANCHOR_LOST)
            }
            val (effectiveBlocks, effectiveParsed) = resolveEffectiveOcrStateForMediaBoundary(
                ocrBlocks = ocrBlocks,
                parsed = parsed,
                mediaObs = mediaObs,
                conservativeManagerMode = false,
            )
            if (!effectiveParsed.ok || effectiveParsed.isGroupDetected) {
                return pauseAndResetOnInvalidLocked(
                    effectiveParsed.errorReasonZh.ifBlank { "当前画面不是已核验私聊，实时接待已暂停，请重新核验" },
                    effectiveParsed.errorCode.ifBlank { "NOT_IN_PRIVATE_CHAT" },
                    invalidateSession = true,
                ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.PARSE_REJECTED)
            }
            val boundaryReject = validateItemsAroundMatchedMediaBoundary(
                ocrBlocks = effectiveBlocks,
                parsed = effectiveParsed,
                mediaObs = mediaObs,
            )
            if (boundaryReject != null) {
                status = LiveReceptionStatus.PAUSED
                lastErrorCode = boundaryReject.errorCode
                statusMessageZh = boundaryReject.reasonZh
                return LiveReceptionStepResult(
                    status = status,
                    newlyQueuedCount = 0,
                    pendingCount = pendingQueue.size,
                    deliveredCount = deliveredCount,
                    errorCode = lastErrorCode,
                    messageZh = statusMessageZh,
                    contactSessionInvalidated = false,
                    sessionToken = activeSessionToken,
                ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, boundaryReject.diagDetail)
            }
            if (!wsOnline) {
                status = LiveReceptionStatus.PAUSED
                lastErrorCode = "WS_OFFLINE"
                statusMessageZh = "网络或服务连接已断开，实时接待已暂停，恢复在线后可继续"
                return LiveReceptionStepResult(
                    status = status,
                    pendingCount = pendingQueue.size,
                    deliveredCount = deliveredCount,
                    errorCode = lastErrorCode,
                    messageZh = statusMessageZh,
                    contactSessionInvalidated = false,
                    sessionToken = activeSessionToken,
                ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.WS_OFFLINE)
            }
            if (status == LiveReceptionStatus.PAUSED) {
                status = LiveReceptionStatus.ACTIVE
                lastErrorCode = ""
                statusMessageZh = "连接已恢复，正在采集可见新消息"
            }
            val boundaryBottomNorm = mediaObs.trailingRow?.boundsNorm?.getOrNull(3) ?: mediaObs.mediaBoundsNorm[3]
            val itemsBelowMedia = effectiveParsed.items.filter { it.bounds[1] >= boundaryBottomNorm - 6 }
            if (mediaObs.hasUnexplainedContentBelowMedia || !mediaObs.hasNeutralBottomWhitespace) {
                status = LiveReceptionStatus.PAUSED
                lastErrorCode = "LIVE_ANCHOR_LOST"
                statusMessageZh = "检测到历史媒体边界下方存在未识别的非空白内容，存在漏收风险，实时接待已暂停"
                return LiveReceptionStepResult(
                    status = status,
                    newlyQueuedCount = 0,
                    pendingCount = pendingQueue.size,
                    deliveredCount = deliveredCount,
                    errorCode = lastErrorCode,
                    messageZh = statusMessageZh,
                    contactSessionInvalidated = false,
                    sessionToken = activeSessionToken,
                ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.ANCHOR_LOST)
            }
            val postMediaPairs = itemsBelowMedia.mapNotNull { item ->
                toAnchorToken(item)?.let { tok -> tok to item }
            }
            val postResolution = resolvePostMediaAppendedItemsLocked(
                visiblePairs = postMediaPairs,
                nowMs = nowMs,
            )
            if (postResolution is AnchorResolution.Lost) {
                status = LiveReceptionStatus.PAUSED
                lastErrorCode = postResolution.errorCode
                statusMessageZh = postResolution.reasonZh
                return LiveReceptionStepResult(
                    status = status,
                    newlyQueuedCount = 0,
                    pendingCount = pendingQueue.size,
                    deliveredCount = deliveredCount,
                    errorCode = lastErrorCode,
                    messageZh = statusMessageZh,
                    contactSessionInvalidated = false,
                    sessionToken = activeSessionToken,
                ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.ANCHOR_LOST)
            }
            val matchedNewItems = (postResolution as AnchorResolution.Matched).items
            val stepRes = processParsedLiveItemsLocked(
                parsed = effectiveParsed,
                sess = sess,
                nowMs = nowMs,
                sourceProof = SOURCE_PROOF_OCR_LIVE_CHAT,
                captureConsentMode = if (explicitOneTimeUserConsent) "explicit_one_time_user_consent" else "",
                overrideVisiblePairs = postMediaPairs,
                overrideNewItems = matchedNewItems,
            )
            if (stepRes.status == LiveReceptionStatus.ACTIVE && stepRes.errorCode.isBlank()) {
                val prevTr = currentMediaBoundary.trailingRow
                val currTr = mediaObs.trailingRow
                val updatedTr = if (prevTr != null && currTr != null) {
                    prevTr.copy(
                        boundsPx = currTr.boundsPx.copyOf(),
                        boundsNorm = currTr.boundsNorm.copyOf(),
                    )
                } else {
                    prevTr
                }
                activeHistoryMediaBoundary = currentMediaBoundary.copy(
                    frameWidthPx = mediaObs.frameWidthPx,
                    frameHeightPx = mediaObs.frameHeightPx,
                    avatarBoundsPx = mediaObs.avatarBoundsPx.copyOf(),
                    mediaBoundsPx = mediaObs.mediaBoundsPx.copyOf(),
                    avatarBoundsNorm = mediaObs.avatarBoundsNorm.copyOf(),
                    mediaBoundsNorm = mediaObs.mediaBoundsNorm.copyOf(),
                    trailingRow = updatedTr,
                )
            }
            val stepDetail = when {
                stepRes.errorCode == "LIVE_ANCHOR_LOST" -> LiveDiagDetail.ANCHOR_LOST
                stepRes.errorCode.isNotBlank() -> LiveDiagDetail.OTHER
                else -> LiveDiagDetail.STEP_COLLECTED
            }
            val stepOutcome = if (stepRes.errorCode.isBlank()) LiveDiagOutcome.OK else LiveDiagOutcome.REJECT
            return stepRes.withLiveDiag(LiveDiagPhase.STEP, stepOutcome, stepDetail)
        }

        if (parsed.hasUncertainNoticeOrBubble || parsed.hasLowConfidenceInbound || (isManager && parsed.hasUncertainInboundBoundary)) {
            val code = when {
                parsed.hasLowConfidenceInbound -> "OCR_LOW_CONFIDENCE"
                parsed.hasUncertainNoticeOrBubble -> "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN"
                else -> "OCR_BUBBLE_BOUNDARY_UNCERTAIN"
            }
            val msg = when (code) {
                "OCR_LOW_CONFIDENCE" -> "识字置信度不足，已保守暂停而不自动入队，请确认画面清晰后重试"
                "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN" -> "检测到消息气泡与系统通知归属或识字不清，已保守暂停而不误发送，请确认画面清晰后重试"
                else -> "检测到经理指令存在邻近换行但缺少气泡边界结构证据，为防拆断或误并指令已保守暂停，请确认画面清晰后重试"
            }
            status = LiveReceptionStatus.PAUSED
            lastErrorCode = code
            statusMessageZh = msg
            return LiveReceptionStepResult(
                status = status,
                pendingCount = pendingQueue.size,
                deliveredCount = deliveredCount,
                errorCode = lastErrorCode,
                messageZh = statusMessageZh,
                contactSessionInvalidated = false,
                sessionToken = activeSessionToken,
            ).withLiveDiag(
                LiveDiagPhase.STEP,
                LiveDiagOutcome.REJECT,
                resolveUncertainDiagDetail(parsed, isManager),
            )
        }
        if (!wsOnline) {
            status = LiveReceptionStatus.PAUSED
            lastErrorCode = "WS_OFFLINE"
            statusMessageZh = "网络或服务连接已断开，实时接待已暂停，恢复在线后可继续"
            return LiveReceptionStepResult(
                status = status,
                pendingCount = pendingQueue.size,
                deliveredCount = deliveredCount,
                errorCode = lastErrorCode,
                messageZh = statusMessageZh,
                contactSessionInvalidated = false,
                sessionToken = activeSessionToken,
            ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.WS_OFFLINE)
        }
        if (status == LiveReceptionStatus.PAUSED) {
            if (lastErrorCode in RECOVERABLE_CONNECTION_PAUSE_CODES || lastErrorCode in RECOVERABLE_OCR_PAUSE_CODES) {
                status = LiveReceptionStatus.ACTIVE
                lastErrorCode = ""
                statusMessageZh = "连接已恢复，正在采集可见新消息"
            } else {
                return LiveReceptionStepResult(
                    status = status,
                    pendingCount = pendingQueue.size,
                    deliveredCount = deliveredCount,
                    errorCode = lastErrorCode,
                    messageZh = statusMessageZh,
                    contactSessionInvalidated = false,
                    sessionToken = activeSessionToken,
                ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, LiveDiagDetail.SESSION_NOT_ACTIVE)
            }
        }
        val stepRes = processParsedLiveItemsLocked(
            parsed = parsed,
            sess = sess,
            nowMs = nowMs,
            sourceProof = SOURCE_PROOF_OCR_LIVE_CHAT,
            captureConsentMode = if (explicitOneTimeUserConsent) "explicit_one_time_user_consent" else "",
        )
        val stepDetail = when {
            stepRes.errorCode == "LIVE_ANCHOR_LOST" -> LiveDiagDetail.ANCHOR_LOST
            stepRes.errorCode.isNotBlank() -> LiveDiagDetail.OTHER
            else -> LiveDiagDetail.STEP_COLLECTED
        }
        val stepOutcome = if (stepRes.errorCode.isBlank()) LiveDiagOutcome.OK else LiveDiagOutcome.REJECT
        stepRes.withLiveDiag(LiveDiagPhase.STEP, stepOutcome, stepDetail)
    }

    private fun recordBaselineItemsLocked(items: List<WeChatChatBackfillVerifier.ParsedChatItem>) {
        lastObservedAnchors.clear()
        for (item in items) {
            val token = toAnchorToken(item) ?: continue
            appendAnchorLocked(token)
            lastObservedAnchors.add(ObservedAnchorItem(token, item.bounds.copyOf()))
            if (token.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND) {
                val canonTime = WeChatChatBackfillVerifier.canonicalizeSectionTimeHintForAnchor(item.sectionTimeHint)
                val canonText = item.resolvedAnchorText()
                val occHash = sha256Hex("$canonTime|$canonText")
                val baseOcc = occurrenceCounts.getOrDefault(occHash, 0)
                occurrenceCounts[occHash] = baseOcc + 1
                progressKeys.add("${occHash.take(16)}:$baseOcc")
                trimKeySet(progressKeys, 512)
            }
        }
    }

    /**
     * Resumes live reception after an interrupted/expired session using a caller-verified prior baseline
     * tail bubble that is still visible on screen. Bubbles above and including the prior tail become the
     * new baseline (never queued), while LEFT_INBOUND bubbles strictly below the tail are queued through
     * the normal [processParsedLiveItemsLocked] pipeline under the fresh server contact receipt.
     * Any ambiguity (missing/duplicate anchor, uncertain new bubble, low-confidence new inbound) rejects
     * without mutating existing state.
     */
    fun resumeInterruptedOcrWithPriorTailAnchor(
        ocrBlocks: List<OcrLineBlock>,
        input: WindowObservationInput,
        guardDecision: GuardDecision,
        contactSession: VerifiedContactSession?,
        wsOnline: Boolean,
        screenUnlocked: Boolean,
        priorTailAnchorText: String,
        nowMs: Long = input.nowMs,
        explicitOneTimeUserConsent: Boolean = false,
        resolvedOperatorAnchor: WeChatChatBackfillVerifier.ParsedChatItem? = null,
    ): LiveReceptionStepResult = synchronized(lock) {
        val effectiveNow = resolveLiveNowLocked(nowMs, input)
        fun rejectStateless(code: String, msgZh: String, detail: LiveDiagDetail): LiveReceptionStepResult =
            LiveReceptionStepResult(
                status = LiveReceptionStatus.PAUSED,
                newlyQueuedCount = 0,
                pendingCount = pendingQueue.size,
                deliveredCount = deliveredCount,
                errorCode = code,
                messageZh = msgZh,
                contactSessionInvalidated = false,
                sessionToken = activeSessionToken,
            ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.REJECT, detail)

        if (!screenUnlocked) {
            return@synchronized rejectStateless("SCREEN_LOCKED", "屏幕已锁定或熄屏，已拒绝恢复实时增量", LiveDiagDetail.SCREEN_LOCKED)
        }
        if (!explicitOneTimeUserConsent) {
            return@synchronized rejectStateless("SCREEN_CONSENT_REQUIRED", "恢复中断实时增量必须经过本次系统单次明确授权", LiveDiagDetail.CONSENT_REQUIRED)
        }
        if (!wsOnline) {
            return@synchronized rejectStateless("WS_OFFLINE", "当前未连接服务端，已拒绝恢复实时增量", LiveDiagDetail.WS_OFFLINE)
        }
        if (guardDecision.source == WeChatWindowSource.CLONE_B ||
            guardDecision.source == WeChatWindowSource.DUAL_APP_CHOOSER ||
            input.osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(input.windowTitle)
        ) {
            return@synchronized rejectStateless("CLONE_WINDOW_FORBIDDEN", "检测到分身或双开选择窗口，禁止恢复实时增量", LiveDiagDetail.CONTINUITY_INVALID)
        }
        val preErr = validateContinuityLocked(input, guardDecision, contactSession, allowEmptyNodes = true, nowMs = effectiveNow)
        if (preErr != null) {
            return@synchronized rejectStateless(preErr.first, preErr.second, LiveDiagDetail.CONTINUITY_INVALID)
        }
        val sess = contactSession!!
        if (sess.sourceProof != SOURCE_PROOF_OCR_CONTACT_PROFILE && sess.sourceProof != SOURCE_PROOF_A11Y_CONTACT_PROFILE) {
            return@synchronized rejectStateless("CONTACT_UNVERIFIED", "缺少有效的联系人资料页核验凭证，不能恢复实时增量", LiveDiagDetail.CONTACT_UNVERIFIED)
        }
        val cleanAnchor = if (sess.role == ContactVerificationRole.MANAGER && resolvedOperatorAnchor != null) {
            // Already canonical, including the boundaries of the wrapped lines.
            resolvedOperatorAnchor.resolvedAnchorText()
        } else WeChatChatBackfillVerifier.canonicalizeMergedBubbleTextForAnchor(priorTailAnchorText)
        if (cleanAnchor.isBlank()) {
            return@synchronized rejectStateless("RESUME_ANCHOR_INVALID", "恢复基线锚点文本为空，已拒绝恢复", LiveDiagDetail.ANCHOR_LOST)
        }
        if (WeChatChatBackfillVerifier.hasNotAtBottomOcrEvidence(ocrBlocks)) {
            return@synchronized rejectStateless(
                "CHAT_NOT_AT_BOTTOM",
                "检测到当前会话不在最新消息底部，已保守拒绝恢复实时增量，请回到最新消息处后重试",
                LiveDiagDetail.NOT_AT_BOTTOM,
            )
        }

        val isManager = sess.role == ContactVerificationRole.MANAGER
        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
            blocks = ocrBlocks,
            conservativeManagerMode = isManager,
        )
        if (!parsed.ok || parsed.isGroupDetected) {
            return@synchronized rejectStateless(
                parsed.errorCode.ifBlank { "NOT_IN_PRIVATE_CHAT" },
                parsed.errorReasonZh.ifBlank { "当前画面不是已核验私聊，已拒绝恢复实时增量" },
                LiveDiagDetail.PARSE_REJECTED,
            )
        }
        if (!titlesMatchContact(parsed.observedHeaderTitle, sess)) {
            return@synchronized rejectStateless(
                "CHAT_CONTACT_MISMATCH",
                "当前聊天标题「${parsed.observedHeaderTitle}」与已核验联系人「${sess.displayTitle}」不一致，已拒绝恢复",
                LiveDiagDetail.CONTACT_MISMATCH,
            )
        }
        val visiblePairs = parsed.items.mapNotNull { item ->
            toAnchorToken(item)?.let { tok -> tok to item }
        }
        val anchorMatches = visiblePairs.withIndex().filter { (_, pair) ->
            pair.second.resolvedAnchorText() == cleanAnchor &&
                (resolvedOperatorAnchor == null || (pair.second.side == resolvedOperatorAnchor.side &&
                    pair.second.bounds.contentEquals(resolvedOperatorAnchor.bounds)))
        }
        if (anchorMatches.isEmpty()) {
            return@synchronized rejectStateless(
                "RESUME_ANCHOR_NOT_FOUND",
                "当前画面未找到指定的中断前基线锚点，已拒绝恢复",
                LiveDiagDetail.ANCHOR_LOST,
            )
        }
        if (anchorMatches.size != 1) {
            return@synchronized rejectStateless(
                "RESUME_ANCHOR_AMBIGUOUS",
                "中断前基线锚点在画面中重复出现，无法唯一确定新消息起点，已拒绝恢复",
                LiveDiagDetail.ANCHOR_LOST,
            )
        }
        val anchorIdx = anchorMatches.single().index
        val candidateItems = visiblePairs.subList(anchorIdx + 1, visiblePairs.size)
        for ((_, item) in candidateItems) {
            if (item.isSystemNotice ||
                (item.side != WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND &&
                    item.side != WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF)
            ) {
                android.util.Log.i(
                    "TouchLink",
                    "LIVE_RESUME_REJECT_ITEM side=" + item.side + " msgType=" + item.msgType +
                        " isSys=" + item.isSystemNotice + " conf=" + item.confidence +
                        " b=" + item.bounds.joinToString(","),
                )
                return@synchronized rejectStateless(
                    "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                    "锚点下方存在归属不明的文字或系统提示，已拒绝自动恢复",
                    LiveDiagDetail.CENTERED_NOTICE_UNCERTAIN,
                )
            }
            if (item.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND) {
                if (!WeChatChatBackfillVerifier.hasValidHighConfidence(item.confidence) && !item.hasCorroboratedConfidence) {
                    return@synchronized rejectStateless(
                        "OCR_LOW_CONFIDENCE",
                        "锚点下方存在低置信度来信，已保守拒绝恢复",
                        LiveDiagDetail.LEFT_INBOUND_LOW_CONF,
                    )
                }
                if (item.text.isBlank()) {
                    return@synchronized rejectStateless(
                        "OCR_EMPTY_INBOUND",
                        "锚点下方存在空文本来信，已保守拒绝恢复",
                        LiveDiagDetail.LEFT_INBOUND_LOW_CONF,
                    )
                }
            } else if (isManager && item.side != WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF) {
                return@synchronized rejectStateless(
                    "OCR_BUBBLE_BOUNDARY_UNCERTAIN",
                    "锚点下方存在经理指令归属不明的消息，已保守拒绝恢复",
                    LiveDiagDetail.MANAGER_BOUNDARY_UNCERTAIN,
                )
            }
        }

        clearStateLocked(
            LiveReceptionStatus.ACTIVE,
            "",
            "已按中断前基线锚点恢复「${parsed.observedHeaderTitle}」实时会话并绑定新核验回执",
            clearCheckpoints = true,
            clearHistoryScrollBlock = true,
        )
        activeSessionToken = nextSessionToken++
        activeReceptionSessionId = newReceptionSessionId()
        activePrimaryWechatId = sess.primaryWechatId
        activeStableContactId = sess.stableContactId
        activeServerVerificationId = sess.serverVerificationId
        activeServerExpiresAtMs = if (sess.serverVerificationId.isNotBlank()) sess.effectiveServerExpiresAtMs() else 0L
        activeRoleWire = sess.role.liveWire()
        activeHeaderTitle = parsed.observedHeaderTitle
        activeSubscriptionId = sess.subscriptionId
        activeBindingVersion = sess.bindingVersion
        activeWindowId = input.windowId
        activeSourceProof = SOURCE_PROOF_OCR_LIVE_CHAT
        activeOcrMode = true
        recentScrollUpAtMs = 0L
        pendingScrollUpWarning = false
        recordBaselineItemsLocked(visiblePairs.subList(0, anchorIdx + 1).map { it.second })
        return@synchronized processParsedLiveItemsLocked(
            parsed = parsed,
            sess = sess,
            nowMs = effectiveNow,
            sourceProof = SOURCE_PROOF_OCR_LIVE_CHAT,
            captureConsentMode = "explicit_one_time_user_consent",
            overrideVisiblePairs = visiblePairs,
            overrideNewItems = candidateItems,
        ).withLiveDiag(LiveDiagPhase.STEP, LiveDiagOutcome.OK, LiveDiagDetail.STEP_COLLECTED)
    }

    private fun processParsedLiveItemsLocked(
        parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen,
        sess: VerifiedContactSession,
        nowMs: Long,
        sourceProof: String,
        captureConsentMode: String = "",
        overrideVisiblePairs: List<Pair<AnchorToken, WeChatChatBackfillVerifier.ParsedChatItem>>? = null,
        overrideNewItems: List<Pair<AnchorToken, WeChatChatBackfillVerifier.ParsedChatItem>>? = null,
    ): LiveReceptionStepResult {
        val visiblePairs = overrideVisiblePairs ?: parsed.items.mapNotNull { item ->
            toAnchorToken(item)?.let { tok -> tok to item }
        }
        if (visiblePairs.isEmpty()) {
            if (anchorHistory.isNotEmpty()) {
                status = LiveReceptionStatus.PAUSED
                lastErrorCode = "LIVE_ANCHOR_LOST"
                statusMessageZh = "当前画面未找到连续基线锚点，实时接待已暂停，请回到最新消息处重新核对或手动补收历史"
                return LiveReceptionStepResult(
                    status = status,
                    newlyQueuedCount = 0,
                    pendingCount = pendingQueue.size,
                    deliveredCount = deliveredCount,
                    errorCode = lastErrorCode,
                    messageZh = statusMessageZh,
                    contactSessionInvalidated = false,
                    sessionToken = activeSessionToken,
                )
            }
            if (sourceProof == SOURCE_PROOF_OCR_LIVE_CHAT) {
                statusMessageZh = if (activeHistoryMediaBoundary != null) {
                    "当前画面无新增客户来信（基线已保持），有新消息时再点「识字」"
                } else {
                    "当前画面未发现新的可见来信，有新消息时再点「识字」"
                }
            }
            return LiveReceptionStepResult(
                status = status,
                pendingCount = pendingQueue.size,
                deliveredCount = deliveredCount,
                messageZh = statusMessageZh,
                sessionToken = activeSessionToken,
            )
        }

        val newItems = if (overrideNewItems != null) {
            overrideNewItems
        } else {
            when (val resolution = resolveNewlyAppendedItemsLocked(visiblePairs, nowMs)) {
                is AnchorResolution.Lost -> {
                    status = LiveReceptionStatus.PAUSED
                    lastErrorCode = resolution.errorCode
                    statusMessageZh = resolution.reasonZh
                    return LiveReceptionStepResult(
                        status = status,
                        newlyQueuedCount = 0,
                        pendingCount = pendingQueue.size,
                        deliveredCount = deliveredCount,
                        errorCode = lastErrorCode,
                        messageZh = statusMessageZh,
                        contactSessionInvalidated = false,
                        sessionToken = activeSessionToken,
                    )
                }
                is AnchorResolution.Matched -> resolution.items
            }
        }
        var newlyQueued = 0
        val accountHash = sha256Hex(sess.primaryWechatId).take(12)
        val contactHash = sha256Hex(sess.stableContactId).take(12)
        val verifyHash = sha256Hex(sess.serverVerificationId).take(8)
        val receptionId = activeReceptionSessionId.ifBlank {
            newReceptionSessionId().also { activeReceptionSessionId = it }
        }
        val occurredAtIso = Instant.ofEpochMilli(nowMs).toString()

        val resolvedConsentMode = if (
            sourceProof == SOURCE_PROOF_OCR_LIVE_CHAT &&
            captureConsentMode == "explicit_one_time_user_consent"
        ) {
            "explicit_one_time_user_consent"
        } else {
            ""
        }
        val stagedMessages = ArrayList<LiveInboundMessage>(newItems.size)
        val stagedTokens = ArrayList<Pair<AnchorToken, String>>(newItems.size)
        val stagedOccHashes = HashMap<String, Int>()
        for ((token, item) in newItems) {
            if (token.side != WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND) {
                stagedTokens.add(token to "")
                continue
            }
            val canonTime = WeChatChatBackfillVerifier.canonicalizeSectionTimeHintForAnchor(item.sectionTimeHint)
            val canonText = item.resolvedAnchorText()
            val occHash = sha256Hex("$canonTime|$canonText")
            val baseOcc = stagedOccHashes[occHash] ?: occurrenceCounts.getOrDefault(occHash, 0)
            stagedOccHashes[occHash] = baseOcc + 1

            val contentHash = occHash.take(16)
            val progressKey = "$contentHash:$baseOcc"
            val sourceMsgId = "live_${accountHash}_${contactHash}_${verifyHash}_${receptionId}_${contentHash}_$baseOcc"
            val dedupeKey = "live:primary:$accountHash:$contactHash:$verifyHash:$receptionId:$contentHash:$baseOcc"
            if (progressKey in progressKeys || dedupeKey in assignedDedupeKeys || dedupeKey in deliveredDedupeKeys) {
                stagedTokens.add(token to "")
                continue
            }
            val liveMsg = LiveInboundMessage(
                sourceMsgId = sourceMsgId,
                dedupeKey = dedupeKey,
                contentText = item.text,
                occurredAtIso = occurredAtIso,
                occurredAtMs = nowMs,
                observedHeaderTitle = parsed.observedHeaderTitle,
                verifiedWechatId = sess.primaryWechatId,
                stableContactId = sess.stableContactId,
                roleWire = sess.role.liveWire(),
                subscriptionId = sess.subscriptionId,
                bindingVersion = sess.bindingVersion,
                contactVerificationId = sess.serverVerificationId,
                delivered = false,
                sourceProof = sourceProof,
                captureConsentMode = resolvedConsentMode,
            )
            val wireErr = validateWeChatWireLimits(
                eventType = "WECHAT_CHAT_LIVE",
                payload = liveMsg.toWirePayload(),
                maxFrameBytes = maxWireFrameBytes,
            )
            if (wireErr != null) {
                status = LiveReceptionStatus.PAUSED
                lastErrorCode = wireErr.first
                statusMessageZh = wireErr.second
                return LiveReceptionStepResult(
                    status = status,
                    newlyQueuedCount = 0,
                    pendingCount = pendingQueue.size,
                    deliveredCount = deliveredCount,
                    errorCode = lastErrorCode,
                    messageZh = statusMessageZh,
                    contactSessionInvalidated = false,
                    sessionToken = activeSessionToken,
                )
            }
            stagedMessages.add(liveMsg)
            stagedTokens.add(token to occHash)
        }
        for ((token, occHash) in stagedTokens) {
            appendAnchorLocked(token)
            if (occHash.isNotEmpty()) {
                val nextOcc = occurrenceCounts.getOrDefault(occHash, 0)
                occurrenceCounts[occHash] = nextOcc + 1
                progressKeys.add("${occHash.take(16)}:$nextOcc")
                trimKeySet(progressKeys, 512)
            }
        }
        for (liveMsg in stagedMessages) {
            assignedDedupeKeys.add(liveMsg.dedupeKey)
            trimKeySet(assignedDedupeKeys, 512)
            pendingQueue.addLast(liveMsg)
            newlyQueued++
        }

        lastObservedAnchors.clear()
        for ((token, item) in visiblePairs) {
            lastObservedAnchors.add(ObservedAnchorItem(token, item.bounds.copyOf()))
        }

        if (newlyQueued > 0) {
            statusMessageZh = "已采集到 $newlyQueued 条新消息，等待服务端确认"
        } else if (sourceProof == SOURCE_PROOF_OCR_LIVE_CHAT) {
            statusMessageZh = "当前画面无新增客户来信（基线已保持），有新消息时再点「识字」"
        }

        return LiveReceptionStepResult(
            status = status,
            newlyQueuedCount = newlyQueued,
            pendingCount = pendingQueue.size,
            deliveredCount = deliveredCount,
            messageZh = statusMessageZh,
            sessionToken = activeSessionToken,
        )
    }

    fun onConnectionStateChanged(
        wsOnline: Boolean,
        expectedSessionToken: Long? = null,
    ): Boolean = synchronized(lock) {
        if (!wsOnline && (expectedSessionToken == null || (expectedSessionToken > 0L && expectedSessionToken == activeSessionToken))) {
            clearSwitchCheckpointsLocked()
        }
        if (expectedSessionToken != null && (expectedSessionToken <= 0L || expectedSessionToken != activeSessionToken)) {
            return@synchronized false
        }
        if (status == LiveReceptionStatus.IDLE || activeSessionToken <= 0L) {
            return@synchronized false
        }
        if (!wsOnline) {
            status = LiveReceptionStatus.PAUSED
            lastErrorCode = "WS_OFFLINE"
            statusMessageZh = "网络或服务连接已断开，实时接待已暂停，恢复在线后可继续"
            return@synchronized true
        }
        if (status == LiveReceptionStatus.PAUSED && lastErrorCode in RECOVERABLE_CONNECTION_PAUSE_CODES) {
            status = LiveReceptionStatus.ACTIVE
            lastErrorCode = ""
            statusMessageZh = if (pendingQueue.isNotEmpty()) {
                "服务连接已恢复，正在重试待确认消息"
            } else {
                "服务连接已恢复，继续接待当前会话"
            }
            return@synchronized true
        }
        false
    }

    fun resumeForManualRetry(): LiveReceptionStepResult = synchronized(lock) {
        if (status == LiveReceptionStatus.PAUSED &&
            activeSessionToken > 0L &&
            lastErrorCode in RECOVERABLE_CONNECTION_PAUSE_CODES
        ) {
            status = LiveReceptionStatus.ACTIVE
            lastErrorCode = ""
            statusMessageZh = if (pendingQueue.isNotEmpty()) "正在重试待确认消息" else "继续接待当前会话"
        }
        snapshotState()
    }

    fun onSessionInvalidated(reasonZh: String, errorCode: String) = synchronized(lock) {
        pendingOcrConsentSnapshot = null
        clearSwitchCheckpointsLocked()
        if (status == LiveReceptionStatus.IDLE) return@synchronized
        if (activeSessionToken <= 0L) {
            if (errorCode in BINDING_OR_ACCOUNT_RESET_CODES) {
                unconfirmedCountAtInterruption = 0
                interruptedSessionToken = 0L
                activeInvalidationSeq = 0L
                lastErrorCode = errorCode
                statusMessageZh = reasonZh
            }
            return@synchronized
        }
        pauseAndResetOnInvalidLocked(reasonZh, errorCode, invalidateSession = true)
    }

    internal data class LocalExpiryWithGeneration(
        val snapshot: LiveReceptionStepResult,
        val invalidationSeq: Long,
    )

    internal data class LivePushOutcomeWithGeneration(
        val evaluation: LiveAckEvaluation,
        val snapshot: LiveReceptionStepResult,
        val invalidationSeq: Long,
    )

    fun expireIfReceiptExpired(
        nowMs: Long = System.currentTimeMillis(),
        expectedSessionToken: Long? = null,
    ): LiveReceptionStepResult? = expireIfReceiptExpiredWithGeneration(nowMs, expectedSessionToken)?.snapshot

    internal fun expireIfReceiptExpiredWithGeneration(
        nowMs: Long = System.currentTimeMillis(),
        expectedSessionToken: Long? = null,
    ): LocalExpiryWithGeneration? = synchronized(lock) {
        if (status == LiveReceptionStatus.IDLE || activeSessionToken <= 0L) {
            return@synchronized null
        }
        if (expectedSessionToken != null && expectedSessionToken != activeSessionToken) {
            return@synchronized null
        }
        if (activeServerVerificationId.isBlank() ||
            activeServerExpiresAtMs <= 0L ||
            nowMs < activeServerExpiresAtMs
        ) {
            return@synchronized null
        }
        val expiredSnap = pauseAndResetOnInvalidLocked(
            reasonZh = "联系人服务端核验回执已超过 900 秒有效期，实时接待已暂停，请重新核验同一客户并核对中断期间消息",
            errorCode = "CONTACT_SESSION_EXPIRED",
            invalidateSession = true,
        )
        LocalExpiryWithGeneration(
            snapshot = expiredSnap,
            invalidationSeq = activeInvalidationSeq,
        )
    }

    internal fun matchesInvalidationGeneration(
        expectedSessionToken: Long,
        invalidationSeq: Long,
        expectedErrorCode: String,
    ): Boolean = synchronized(lock) {
        expectedSessionToken > 0L &&
            invalidationSeq > 0L &&
            status == LiveReceptionStatus.PAUSED &&
            activeSessionToken == 0L &&
            interruptedSessionToken == expectedSessionToken &&
            activeInvalidationSeq == invalidationSeq &&
            lastErrorCode == expectedErrorCode
    }

    fun peekNextPending(): LiveInboundMessage? = synchronized(lock) {
        if (status != LiveReceptionStatus.ACTIVE || activeSessionToken <= 0L) return@synchronized null
        pendingQueue.firstOrNull()
    }

    fun peekNextPendingWithToken(nowMs: Long? = null): Pair<Long, LiveInboundMessage>? = synchronized(lock) {
        if (status != LiveReceptionStatus.ACTIVE || activeSessionToken <= 0L) return@synchronized null
        if (nowMs != null &&
            activeServerVerificationId.isNotBlank() &&
            activeServerExpiresAtMs > 0L &&
            nowMs >= activeServerExpiresAtMs
        ) {
            return@synchronized null
        }
        val next = pendingQueue.firstOrNull() ?: return@synchronized null
        activeSessionToken to next
    }

    fun peekAllPending(): List<LiveInboundMessage> = synchronized(lock) {
        pendingQueue.toList()
    }

    fun onLivePushOutcome(
        dedupeKey: String,
        ack: JSONObject?,
        error: Throwable?,
        expectedSessionToken: Long? = null,
    ): LiveAckEvaluation = onLivePushOutcomeWithGeneration(
        dedupeKey = dedupeKey,
        ack = ack,
        error = error,
        expectedSessionToken = expectedSessionToken,
    ).evaluation

    internal fun onLivePushOutcomeWithGeneration(
        dedupeKey: String,
        ack: JSONObject?,
        error: Throwable?,
        expectedSessionToken: Long? = null,
    ): LivePushOutcomeWithGeneration = synchronized(lock) {
        if ((expectedSessionToken != null && (expectedSessionToken <= 0L || expectedSessionToken != activeSessionToken)) ||
            (expectedSessionToken == null && activeSessionToken <= 0L)
        ) {
            val staleEval = LiveAckEvaluation(
                accepted = false,
                errorCode = "STALE_SESSION_IGNORED",
                recoverableHintZh = "",
                shouldInvalidateContactSession = false,
                staleSessionIgnored = true,
            )
            return@synchronized LivePushOutcomeWithGeneration(
                evaluation = staleEval,
                snapshot = snapshotStateLocked(),
                invalidationSeq = 0L,
            )
        }
        val targetToken = activeSessionToken
        val eval = evaluateLiveAck(ack, error)
        if (eval.accepted) {
            val idx = pendingQueue.indexOfFirst { it.dedupeKey == dedupeKey }
            if (idx >= 0) {
                val list = pendingQueue.toMutableList()
                list.removeAt(idx)
                pendingQueue.clear()
                list.forEach { pendingQueue.addLast(it) }
                deliveredDedupeKeys.add(dedupeKey)
                trimKeySet(deliveredDedupeKeys, 512)
                deliveredCount++
            }
            if (status == LiveReceptionStatus.ACTIVE) {
                lastErrorCode = ""
                statusMessageZh = "实时接待中 · 已确认接收 $deliveredCount 条"
            }
            return@synchronized LivePushOutcomeWithGeneration(
                evaluation = eval,
                snapshot = snapshotStateLocked(),
                invalidationSeq = 0L,
            )
        }

        var seq = 0L
        if (eval.shouldInvalidateContactSession) {
            if (status != LiveReceptionStatus.IDLE && activeSessionToken > 0L) {
                pauseAndResetOnInvalidLocked(
                    reasonZh = eval.recoverableHintZh,
                    errorCode = eval.errorCode,
                    invalidateSession = true,
                )
                if (interruptedSessionToken == targetToken) {
                    seq = activeInvalidationSeq
                }
            }
        } else if (eval.errorCode == "EVENT_PAYLOAD_TOO_LARGE" && status != LiveReceptionStatus.IDLE) {
            status = LiveReceptionStatus.PAUSED
            lastErrorCode = eval.errorCode
            statusMessageZh = eval.recoverableHintZh
        } else if (status == LiveReceptionStatus.ACTIVE) {
            lastErrorCode = eval.errorCode
            statusMessageZh = eval.recoverableHintZh
        }
        LivePushOutcomeWithGeneration(
            evaluation = eval,
            snapshot = snapshotStateLocked(),
            invalidationSeq = seq,
        )
    }

    private fun snapshotStateLocked(): LiveReceptionStepResult = LiveReceptionStepResult(
        status = status,
        pendingCount = pendingQueue.size,
        deliveredCount = deliveredCount,
        errorCode = lastErrorCode,
        messageZh = statusMessageZh,
        sessionToken = activeSessionToken,
        awaitingBottomConfirm = awaitingLatestBottomConfirm,
        unconfirmedCountAtInterruption = unconfirmedCountAtInterruption,
    )

    fun snapshotState(): LiveReceptionStepResult = synchronized(lock) {
        snapshotStateLocked()
    }

    private fun isHistoryScrollBlockApplicableLocked(sess: VerifiedContactSession): Boolean {
        if (!historyScrollBlockActive && !pendingScrollUpWarning) return false
        val scope = historyScrollBlockScope
        if (scope != null &&
            sess.stableContactId != scope.stableContactId &&
            sess.serverVerificationId != scope.serverVerificationId &&
            sess.verifiedAtMs > historyScrollBlockAtMs
        ) {
            return false
        }
        return true
    }

    private fun hasMatchingBottomConfirmationLocked(
        sess: VerifiedContactSession,
        windowId: Int,
        observedHeaderTitle: String,
        nowMs: Long,
    ): Boolean {
        val conf = latestBottomConfirmation ?: return false
        if (conf.confirmedAtMs < historyScrollBlockAtMs) return false
        if (nowMs < conf.confirmedAtMs || (nowMs - conf.confirmedAtMs) > 60_000L) return false
        if (conf.primaryWechatId != sess.primaryWechatId ||
            conf.stableContactId != sess.stableContactId ||
            conf.serverVerificationId != sess.serverVerificationId
        ) {
            return false
        }
        if (conf.windowId <= 0 || windowId <= 0 || conf.windowId != windowId) {
            return false
        }
        return WeChatInAppAccountDetector.titlesMatch(observedHeaderTitle, conf.headerTitle)
    }

    private fun evaluateBaselineScrollGuardLocked(
        input: WindowObservationInput,
        sess: VerifiedContactSession,
        observedHeaderTitle: String,
        ocrBlocks: List<OcrLineBlock>?,
        nowMs: Long,
    ): Triple<String, String, LiveDiagDetail>? {
        val hasNotAtBottomOcr = ocrBlocks != null && WeChatChatBackfillVerifier.hasNotAtBottomOcrEvidence(ocrBlocks)
        val hasNotAtBottomNode = WeChatChatBackfillVerifier.hasNotAtBottomNodeEvidence(input.nodes)
        if (hasNotAtBottomOcr || hasNotAtBottomNode) {
            return Triple(
                "CHAT_NOT_AT_BOTTOM",
                "检测到聊天界面仍有未滑到底部的提示或未读新消息标记，已保守拒绝将历史画面设为基线，请手动滑回本私聊最新消息底部后重试",
                LiveDiagDetail.NOT_AT_BOTTOM,
            )
        }
        if (!isHistoryScrollBlockApplicableLocked(sess)) {
            return null
        }
        val windowMatchesBlock = input.windowId > 0 &&
            (historyScrollBlockWindowId <= 0 || input.windowId == historyScrollBlockWindowId)
        val hasBottomNodeProof = windowMatchesBlock &&
            WeChatChatBackfillVerifier.hasAtBottomScrollableNodeProof(input.nodes)
        val hasExplicitConfirm = hasMatchingBottomConfirmationLocked(sess, input.windowId, observedHeaderTitle, nowMs)
        if (hasBottomNodeProof || hasExplicitConfirm) {
            return null
        }
        return Triple(
            "HISTORY_BASELINE_SCROLL_REJECTED",
            "检测到曾向上翻看历史且尚未确认回到最新位置，已保守拒绝将历史画面设为基线；请手动滑回本私聊最新消息底部，再点「已到底」确认后重试",
            LiveDiagDetail.HISTORY_SCROLL_UNRETURNED,
        )
    }

    private fun validateContinuityLocked(
        input: WindowObservationInput,
        guardDecision: GuardDecision,
        contactSession: VerifiedContactSession?,
        allowEmptyNodes: Boolean = false,
        nowMs: Long = input.nowMs,
    ): Pair<String, String>? {
        if (guardDecision.errorCode == "IN_APP_ACCOUNT_SWITCHED" || guardDecision.errorCode == "IN_APP_ACCOUNT_SWITCH_UI") {
            return guardDecision.errorCode to "检测到微信账号已切换或进入切号界面，实时接待已暂停，请切回绑定微信并重新核验"
        }
        if (!guardDecision.allowed ||
            guardDecision.source != WeChatWindowSource.PRIMARY_VERIFIED ||
            !guardDecision.inAppAccountVerified ||
            guardDecision.observedWechatId.isBlank()
        ) {
            return guardDecision.errorCode.ifBlank { "WECHAT_PRIMARY_UNVERIFIED" } to "主微信账号尚未连续核验，请先在主微信「我」页确认身份后再继续"
        }
        if (!allowEmptyNodes && !WeChatInAppAccountDetector.hasReadableUiNodes(input.nodes)) {
            return "A11Y_NODES_EMPTY" to "当前微信窗口文本受系统限制不可读（无需重开无障碍）；请在目标私聊点「核验」/「接待」并按次选主微信同意单次识字"
        }
        if (status != LiveReceptionStatus.IDLE &&
            activeSessionToken > 0L &&
            activeServerVerificationId.isNotBlank() &&
            activeServerExpiresAtMs > 0L &&
            nowMs >= activeServerExpiresAtMs &&
            (contactSession == null ||
                (contactSession.stableContactId == activeStableContactId &&
                    contactSession.serverVerificationId == activeServerVerificationId))
        ) {
            return "CONTACT_SESSION_EXPIRED" to "联系人服务端核验回执已超过 900 秒有效期，实时接待已暂停，请重新核验同一客户并核对中断期间消息"
        }
        if (contactSession == null || contactSession.stableContactId.isBlank()) {
            return "CONTACT_UNVERIFIED" to "尚未核验当前聊天对方的微信号，请先打开对方个人资料页完成核验"
        }
        if (contactSession.primaryWechatId != guardDecision.observedWechatId) {
            return "IN_APP_ACCOUNT_SWITCHED" to "当前主微信账号与联系人核验时不一致，请重新核验"
        }
        if (contactSession.serverVerificationId.isBlank()) {
            return "CONTACT_SERVER_UNCONFIRMED" to "尚未取得服务端联系人核验凭证，请确认网络连接并重新核验联系人"
        }
        if (contactSession.isServerReceiptExpired(nowMs)) {
            return "CONTACT_SESSION_EXPIRED" to "联系人服务端核验回执已超过 900 秒有效期，请重新核验联系人资料页"
        }
        return null
    }

    private fun resolveNewlyAppendedItemsLocked(
        visiblePairs: List<Pair<AnchorToken, WeChatChatBackfillVerifier.ParsedChatItem>>,
        nowMs: Long,
    ): AnchorResolution {
        if (anchorHistory.isEmpty()) {
            return AnchorResolution.Matched(visiblePairs)
        }
        val visibleTokens = visiblePairs.map { it.first }
        val maxK = minOf(anchorHistory.size, visibleTokens.size)
        val recentlyScrolledUp = pendingScrollUpWarning || (nowMs - recentScrollUpAtMs) in 0L..1800L

        for (k in maxK downTo 1) {
            val suffixStart = anchorHistory.size - k
            val matchPositions = mutableListOf<Int>()
            for (p in 0..(visibleTokens.size - k)) {
                if (k < anchorHistory.size && p > 0) continue
                if (p > 0 && p + k < visibleTokens.size) continue
                if (recentlyScrolledUp && k == 1 && p > 0) continue
                var allMatch = true
                for (offset in 0 until k) {
                    if (anchorHistory[suffixStart + offset] != visibleTokens[p + offset]) {
                        allMatch = false
                        break
                    }
                }
                if (allMatch) {
                    matchPositions.add(p)
                }
            }
            if (matchPositions.isEmpty()) continue

            val chosenPos: Int
            if (matchPositions.size == 1) {
                chosenPos = matchPositions[0]
            } else {
                if (recentlyScrolledUp) {
                    return AnchorResolution.Lost(
                        errorCode = "LIVE_ANCHOR_LOST",
                        reasonZh = "检测到上滑历史且尾锚点存在重复消息歧义，无法唯一判定新旧消息位置，实时接待已暂停，请回到底部重新核对或手动补收历史",
                    )
                }
                val firstPos = matchPositions.first()
                val lastPos = matchPositions.last()
                val firstMotion = classifyCandidateMotionLocked(k, firstPos, visiblePairs)
                val lastMotion = classifyCandidateMotionLocked(k, lastPos, visiblePairs)
                val lastPrevBottom = lastObservedAnchors.lastOrNull()?.bounds?.getOrNull(3)
                val nextItemTop = visiblePairs.getOrNull(firstPos + k)?.second?.bounds?.getOrNull(1)
                val appendedBelowPrev = lastPrevBottom != null &&
                    nextItemTop != null &&
                    nextItemTop >= lastPrevBottom - ANCHOR_BOUNDS_JITTER_TOLERANCE
                if (firstPos == 0 &&
                    firstMotion == AnchorMotion.STATIONARY &&
                    lastMotion == AnchorMotion.AMBIGUOUS_OR_DOWN &&
                    appendedBelowPrev
                ) {
                    chosenPos = firstPos
                } else {
                    return AnchorResolution.Lost(
                        errorCode = "LIVE_ANCHOR_LOST",
                        reasonZh = "连续重复消息存在多种对齐方式，无法唯一判定是否产生新消息，实时接待已暂停，请回到最新消息处核对",
                    )
                }
            }

            if (chosenPos > 0) {
                return AnchorResolution.Lost(
                    errorCode = "LIVE_ANCHOR_LOST",
                    reasonZh = "检测到基线前出现更早消息，可能已向上滚动历史，实时接待已暂停，请回到底部核对",
                )
            }

            val startIdx = chosenPos + k
            if (recentlyScrolledUp && startIdx < visibleTokens.size) {
                return AnchorResolution.Lost(
                    errorCode = "LIVE_ANCHOR_LOST",
                    reasonZh = "检测到上滑历史且尾锚点存在同文或位移风险，实时接待已暂停，请回到底部重新核对或手动补收历史",
                )
            }
            if (startIdx >= visiblePairs.size) {
                if (k >= 2 || anchorHistory.size == 1) {
                    pendingScrollUpWarning = false
                }
                return AnchorResolution.Matched(emptyList())
            }

            val motion = classifyCandidateMotionLocked(k, chosenPos, visiblePairs)
            if (motion == AnchorMotion.AMBIGUOUS_OR_DOWN) {
                return AnchorResolution.Lost(
                    errorCode = "LIVE_ANCHOR_LOST",
                    reasonZh = "画面消息位置发生异常下移或错位，无法唯一判定连续性，实时接待已暂停，请回到底部核对",
                )
            }
            if (k == 1 && anchorHistory.size >= 2 && motion != AnchorMotion.STATIONARY) {
                return AnchorResolution.Lost(
                    errorCode = "LIVE_ANCHOR_LOST",
                    reasonZh = "仅剩单条尾锚点且画面已发生位移，无法确认是否发生上滑历史，实时接待已暂停，请回到底部核对",
                )
            }
            if (appearsEarlierInAnchorHistoryLocked(visibleTokens)) {
                return AnchorResolution.Lost(
                    errorCode = "LIVE_ANCHOR_LOST",
                    reasonZh = "当前画面与历史已收消息片段完全重合，无法唯一判定是否上滑回顾，实时接待已暂停，请回到底部核对",
                )
            }

            pendingScrollUpWarning = false
            return AnchorResolution.Matched(visiblePairs.subList(startIdx, visiblePairs.size))
        }
        return AnchorResolution.Lost(
            errorCode = "LIVE_ANCHOR_LOST",
            reasonZh = "当前画面未找到连续基线锚点，实时接待已暂停，请回到最新消息处重新核对或手动补收历史",
        )
    }

    private fun hasValidBounds(bounds: IntArray): Boolean =
        bounds.size == 4 && bounds[2] > bounds[0] && bounds[3] > bounds[1]

    private fun classifyCandidateMotionLocked(
        k: Int,
        p: Int,
        visiblePairs: List<Pair<AnchorToken, WeChatChatBackfillVerifier.ParsedChatItem>>,
    ): AnchorMotion {
        if (lastObservedAnchors.isEmpty()) return AnchorMotion.UNKNOWN
        val overlapLen = minOf(k, lastObservedAnchors.size)
        val prevStart = lastObservedAnchors.size - overlapLen
        val currStart = p + k - overlapLen
        var maxAbsDy = 0
        var minDy = Int.MAX_VALUE
        var maxDy = Int.MIN_VALUE
        for (i in 0 until overlapLen) {
            val prev = lastObservedAnchors[prevStart + i]
            val curr = visiblePairs[currStart + i]
            if (prev.token != curr.first) return AnchorMotion.UNKNOWN
            if (!hasValidBounds(prev.bounds) || !hasValidBounds(curr.second.bounds)) {
                return AnchorMotion.UNKNOWN
            }
            val dyTop = curr.second.bounds[1] - prev.bounds[1]
            val dyBottom = curr.second.bounds[3] - prev.bounds[3]
            maxAbsDy = maxOf(maxAbsDy, abs(dyTop), abs(dyBottom))
            minDy = minOf(minDy, dyTop, dyBottom)
            maxDy = maxOf(maxDy, dyTop, dyBottom)
        }
        if (maxAbsDy <= ANCHOR_BOUNDS_JITTER_TOLERANCE) {
            return AnchorMotion.STATIONARY
        }
        if (maxDy <= ANCHOR_BOUNDS_JITTER_TOLERANCE &&
            minDy < -ANCHOR_BOUNDS_JITTER_TOLERANCE &&
            (maxDy - minDy) <= ANCHOR_UNIFORM_SHIFT_SPREAD_TOLERANCE
        ) {
            return AnchorMotion.UNIFORM_UP
        }
        return AnchorMotion.AMBIGUOUS_OR_DOWN
    }

    private fun appearsEarlierInAnchorHistoryLocked(visibleTokens: List<AnchorToken>): Boolean {
        if (visibleTokens.size < 2 || visibleTokens.size >= anchorHistory.size) return false
        val maxStart = anchorHistory.size - visibleTokens.size - 1
        for (start in 0..maxStart) {
            var matches = true
            for (i in visibleTokens.indices) {
                if (anchorHistory[start + i] != visibleTokens[i]) {
                    matches = false
                    break
                }
            }
            if (matches) return true
        }
        return false
    }

    private fun toAnchorToken(item: WeChatChatBackfillVerifier.ParsedChatItem): AnchorToken? {
        if (item.isSystemNotice) return null
        if (item.side != WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND &&
            item.side != WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
        ) {
            return null
        }
        return AnchorToken(side = item.side, textHash = sha256Hex(item.resolvedAnchorText()))
    }

    private fun appendAnchorLocked(token: AnchorToken) {
        anchorHistory.add(token)
        while (anchorHistory.size > 240) {
            anchorHistory.removeAt(0)
        }
    }

    private fun titlesMatchContact(headerTitle: String, sess: VerifiedContactSession): Boolean {
        return WeChatInAppAccountDetector.titlesMatch(headerTitle, sess.displayTitle) ||
            WeChatInAppAccountDetector.titlesMatch(headerTitle, sess.chatWindowTitle) ||
            (sess.profileNickname.isNotBlank() && WeChatInAppAccountDetector.titlesMatch(headerTitle, sess.profileNickname))
    }

    private fun formatReceiptInterruptionMessageZh(
        errorCode: String,
        unconfirmedCount: Int,
    ): String {
        val isLocalExpiry = errorCode == "CONTACT_SESSION_EXPIRED"
        return if (unconfirmedCount > 0) {
            if (isLocalExpiry) {
                "联系人核验回执已超过 900 秒有效期，实时接待已暂停；中断前有 ${unconfirmedCount} 条消息尚未确认，请重新核验同一客户并核对中断期间消息"
            } else {
                "服务端校验联系回执已失效，实时接待已暂停；中断前有 ${unconfirmedCount} 条消息尚未确认，请重新核验同一客户并核对中断期间消息"
            }
        } else {
            if (isLocalExpiry) {
                "联系人服务端核验回执已超过 900 秒有效期，实时接待已暂停，请重新核验同一客户并核对中断期间消息"
            } else {
                "服务端校验联系会话已失效，实时接待已暂停，请重新核验同一客户并核对中断期间消息"
            }
        }
    }

    private fun pauseAndResetOnInvalidLocked(
        reasonZh: String,
        errorCode: String,
        invalidateSession: Boolean,
        clearCheckpoints: Boolean = invalidateSession,
    ): LiveReceptionStepResult {
        val previousSessionToken = activeSessionToken
        val wasValidSession = previousSessionToken > 0L
        val isReceiptInterruption = errorCode in RECEIPT_INTERRUPTION_ERROR_CODES
        val capturedUnconfirmed = if (invalidateSession && wasValidSession && isReceiptInterruption) {
            pendingQueue.size
        } else {
            0
        }
        val effectiveMsgZh = if (invalidateSession && wasValidSession && isReceiptInterruption) {
            formatReceiptInterruptionMessageZh(errorCode, capturedUnconfirmed)
        } else {
            reasonZh
        }
        status = LiveReceptionStatus.PAUSED
        lastErrorCode = errorCode
        statusMessageZh = effectiveMsgZh
        if (clearCheckpoints) {
            clearSwitchCheckpointsLocked()
        }
        if (invalidateSession) {
            unconfirmedCountAtInterruption = capturedUnconfirmed
            interruptedSessionToken = if (wasValidSession) previousSessionToken else 0L
            activeInvalidationSeq = if (wasValidSession) nextInvalidationSeq++ else 0L
            awaitingLatestBottomConfirm = false
            awaitingBottomConfirmScope = null
            latestBottomConfirmation = null
            activeSessionToken = 0L
            activeReceptionSessionId = ""
            pendingOcrConsentSnapshot = null
            activeHistoryMediaBoundary = null
            activePrimaryWechatId = ""
            activeStableContactId = ""
            activeServerVerificationId = ""
            activeServerExpiresAtMs = 0L
            activeRoleWire = ""
            activeHeaderTitle = ""
            activeSubscriptionId = ""
            activeBindingVersion = null
            activeWindowId = -1
            activeSourceProof = SOURCE_PROOF_A11Y_LIVE_CHAT
            activeOcrMode = false
            anchorHistory.clear()
            lastObservedAnchors.clear()
            occurrenceCounts.clear()
            progressKeys.clear()
            pendingQueue.clear()
            assignedDedupeKeys.clear()
            deliveredDedupeKeys.clear()
        }
        return LiveReceptionStepResult(
            status = status,
            pendingCount = pendingQueue.size,
            deliveredCount = deliveredCount,
            errorCode = errorCode,
            messageZh = effectiveMsgZh,
            contactSessionInvalidated = invalidateSession,
            sessionToken = activeSessionToken,
            unconfirmedCountAtInterruption = unconfirmedCountAtInterruption,
        )
    }

    private fun clearSwitchCheckpointsLocked() {
        switchCheckpoints.clear()
        controlledReceptionEpoch = 0L
    }

    private fun clearStateLocked(
        newStatus: LiveReceptionStatus,
        errorCode: String,
        msgZh: String,
        clearCheckpoints: Boolean = true,
        clearHistoryScrollBlock: Boolean = true,
    ) {
        status = newStatus
        lastErrorCode = errorCode
        statusMessageZh = msgZh
        if (clearCheckpoints) {
            clearSwitchCheckpointsLocked()
        }
        activeSessionToken = 0L
        interruptedSessionToken = 0L
        activeInvalidationSeq = 0L
        activeReceptionSessionId = ""
        pendingOcrConsentSnapshot = null
        activePrimaryWechatId = ""
        activeStableContactId = ""
        activeServerVerificationId = ""
        activeServerExpiresAtMs = 0L
        activeRoleWire = ""
        activeHeaderTitle = ""
        activeSubscriptionId = ""
        activeBindingVersion = null
        activeWindowId = -1
        activeSourceProof = SOURCE_PROOF_A11Y_LIVE_CHAT
        activeOcrMode = false
        activeHistoryMediaBoundary = null
        anchorHistory.clear()
        lastObservedAnchors.clear()
        occurrenceCounts.clear()
        progressKeys.clear()
        pendingQueue.clear()
        assignedDedupeKeys.clear()
        deliveredDedupeKeys.clear()
        deliveredCount = 0
        unconfirmedCountAtInterruption = 0
        awaitingLatestBottomConfirm = false
        awaitingBottomConfirmScope = null
        if (clearHistoryScrollBlock) {
            recentScrollUpAtMs = 0L
            pendingScrollUpWarning = false
            historyScrollBlockActive = false
            historyScrollBlockAtMs = 0L
            historyScrollBlockWindowId = -1
            historyScrollBlockScope = null
            latestBottomConfirmation = null
        }
    }

    private fun trimKeySet(set: LinkedHashSet<String>, maxSize: Int) {
        while (set.size > maxSize) {
            val it = set.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            } else {
                break
            }
        }
    }

    private data class MediaBoundaryStepRejection(
        val errorCode: String,
        val reasonZh: String,
        val diagDetail: LiveDiagDetail,
    )

    private sealed class BaselineMediaResolveOutcome {
        data class Resolved(val boundary: ActiveHistoryMediaBoundary) : BaselineMediaResolveOutcome()
        data class Rejected(val reason: BaselineMediaDiagReason) : BaselineMediaResolveOutcome()
    }

    private fun isMatchedTrailingRowItem(
        item: WeChatChatBackfillVerifier.ParsedChatItem,
        mediaBottomNorm: Int,
        trailingRow: TrailingHistoryRowObservation,
    ): Boolean {
        if (!hasValidBounds(item.bounds) || trailingRow.boundsNorm.size != 4) return false
        if (WeChatChatBackfillVerifier.isRiskSignalTextForMediaBypass(item.text)) return false
        if (WeChatChatBackfillVerifier.sha256TextForMediaBoundary(item.text) != trailingRow.textHash) return false
        val tb = trailingRow.boundsNorm
        return item.bounds[1] >= mediaBottomNorm - 4 &&
            item.bounds[3] <= tb[3] + 4 &&
            abs(item.bounds[0] - tb[0]) <= 35 &&
            abs(item.bounds[2] - tb[2]) <= 35 &&
            abs(item.bounds[1] - tb[1]) <= 8 &&
            abs(item.bounds[3] - tb[3]) <= 8
    }

    private fun mapMediaObsRejectReason(mediaObs: HistoryMediaBoundaryObservation): BaselineMediaDiagReason =
        when (mediaObs.rejectReasonCode) {
            "NO_MEDIA_CANDIDATE" -> BaselineMediaDiagReason.NO_MEDIA_CANDIDATE
            "DUPLICATE_MEDIA" -> BaselineMediaDiagReason.DUPLICATE_MEDIA
            "NO_INPUT_BAR" -> BaselineMediaDiagReason.NO_INPUT_BAR
            "TRAILING_NO_TEXT" -> BaselineMediaDiagReason.TRAILING_NO_TEXT
            "TRAILING_LOW_CONF" -> BaselineMediaDiagReason.TRAILING_LOW_CONF
            "TRAILING_RISK_TEXT" -> BaselineMediaDiagReason.TRAILING_RISK_TEXT
            "TRAILING_MULTI_OR_AMBIGUOUS" -> BaselineMediaDiagReason.TRAILING_MULTI_OR_AMBIGUOUS
            "TRAILING_MORPHOLOGY" -> BaselineMediaDiagReason.TRAILING_MORPHOLOGY
            "OCR_BELOW_MEDIA" -> BaselineMediaDiagReason.OCR_BELOW_MEDIA
            "NO_BOTTOM_WHITESPACE" -> BaselineMediaDiagReason.NO_BOTTOM_WHITESPACE
            "UNEXPLAINED_BELOW" -> BaselineMediaDiagReason.UNEXPLAINED_BELOW
            else -> when (mediaObs.status) {
                HistoryMediaBoundaryStatus.NONE -> BaselineMediaDiagReason.NO_MEDIA_CANDIDATE
                HistoryMediaBoundaryStatus.DUPLICATE_OR_AMBIGUOUS -> BaselineMediaDiagReason.DUPLICATE_MEDIA
                HistoryMediaBoundaryStatus.UNIQUE_COMPLETE ->
                    if (mediaObs.hasUnexplainedContentBelowMedia) BaselineMediaDiagReason.UNEXPLAINED_BELOW else BaselineMediaDiagReason.NO_BOTTOM_WHITESPACE
            }
        }

    private fun isValidatedAvatarTextureOcrMatch(
        blk: OcrLineBlock,
        mediaObs: HistoryMediaBoundaryObservation,
    ): Boolean {
        val targetBounds = mediaObs.ignoredAvatarTextureOcrBoundsNorm ?: return false
        val targetHash = mediaObs.ignoredAvatarTextureOcrTextHash
        if (targetBounds.size != 4 || targetHash.isBlank()) return false
        if (mediaObs.avatarBoundsNorm.size != 4) return false
        val ob = blk.boundsNorm
        if (ob.size != 4 || !ob.contentEquals(targetBounds)) return false
        val allowSilhouetteEdgeTouch = mediaObs.hasValidOutsideOcrRoundedAvatarSilhouetteProof()
        val allowOversizeNaturalTexture = mediaObs.hasValidOversizeNaturalAvatarSilhouetteProof()
        if (WeChatChatBackfillVerifier.classifyAvatarTextureOcrCandidate(
                blk = blk,
                avatarNorm = mediaObs.avatarBoundsNorm,
                allowSilhouetteEdgeTouch = allowSilhouetteEdgeTouch,
                allowOversizeNaturalTexture = allowOversizeNaturalTexture,
            ) != WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.NONE
        ) {
            return false
        }
        return WeChatChatBackfillVerifier.sha256TextForMediaBoundary(blk.text) == targetHash
    }

    private fun resolveEffectiveOcrStateForMediaBoundary(
        ocrBlocks: List<OcrLineBlock>,
        parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen,
        mediaObs: HistoryMediaBoundaryObservation,
        conservativeManagerMode: Boolean,
    ): Pair<List<OcrLineBlock>, WeChatChatBackfillVerifier.ParsedPrivateChatScreen> {
        if (mediaObs.status != HistoryMediaBoundaryStatus.UNIQUE_COMPLETE ||
            mediaObs.candidateCount != 1 ||
            mediaObs.hasUnexplainedContentBelowMedia ||
            !mediaObs.hasNeutralBottomWhitespace ||
            mediaObs.avatarBoundsNorm.size != 4 ||
            mediaObs.mediaBoundsNorm.size != 4 ||
            mediaObs.ignoredAvatarTextureOcrBoundsNorm == null ||
            mediaObs.ignoredAvatarTextureOcrTextHash.isBlank()
        ) {
            return ocrBlocks to parsed
        }
        val matchIndices = ocrBlocks.indices.filter { idx ->
            isValidatedAvatarTextureOcrMatch(ocrBlocks[idx], mediaObs)
        }
        if (matchIndices.size != 1) {
            return ocrBlocks to parsed
        }
        val dropIdx = matchIndices[0]
        val filtered = ArrayList<OcrLineBlock>(ocrBlocks.size - 1)
        for (i in ocrBlocks.indices) {
            if (i != dropIdx) filtered.add(ocrBlocks[i])
        }
        if (filtered.isEmpty()) {
            return ocrBlocks to parsed
        }
        if (dropIdx == 0) {
            val dropped = ocrBlocks[0]
            filtered[0] = filtered[0].copy(
                historyMediaBoundaryObservation = dropped.historyMediaBoundaryObservation,
                historyMediaBaselineProbe = dropped.historyMediaBaselineProbe,
            )
        }
        val effectiveParsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
            blocks = filtered,
            conservativeManagerMode = conservativeManagerMode,
        )
        return filtered to effectiveParsed
    }

    private fun tryResolveHistoryMediaBaselineBoundary(
        ocrBlocks: List<OcrLineBlock>,
        parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen,
    ): BaselineMediaResolveOutcome {
        val mediaObs = ocrBlocks.firstNotNullOfOrNull { it.historyMediaBoundaryObservation }
            ?: return BaselineMediaResolveOutcome.Rejected(BaselineMediaDiagReason.NO_MEDIA_OBS)
        if (mediaObs.status != HistoryMediaBoundaryStatus.UNIQUE_COMPLETE ||
            mediaObs.candidateCount != 1 ||
            mediaObs.hasUnexplainedContentBelowMedia ||
            !mediaObs.hasNeutralBottomWhitespace ||
            mediaObs.avatarBoundsNorm.size != 4 ||
            mediaObs.mediaBoundsNorm.size != 4 ||
            mediaObs.avatarInnerSamples.isEmpty() ||
            mediaObs.mediaInnerSamples.isEmpty()
        ) {
            return BaselineMediaResolveOutcome.Rejected(mapMediaObsRejectReason(mediaObs))
        }

        val (effectiveBlocks, effectiveParsed) = resolveEffectiveOcrStateForMediaBoundary(
            ocrBlocks = ocrBlocks,
            parsed = parsed,
            mediaObs = mediaObs,
            conservativeManagerMode = false,
        )
        if (!effectiveParsed.ok || effectiveParsed.isGroupDetected) {
            return BaselineMediaResolveOutcome.Rejected(BaselineMediaDiagReason.ABOVE_NOT_ONLY_RIGHT_LOW_CONF)
        }
        if (effectiveParsed.hasLowConfidenceInbound) {
            return BaselineMediaResolveOutcome.Rejected(BaselineMediaDiagReason.LOW_CONF_INBOUND_PRESENT)
        }
        val boundaryTopNorm = minOf(mediaObs.avatarBoundsNorm[1], mediaObs.mediaBoundsNorm[1])
        val mediaBottomNorm = mediaObs.mediaBoundsNorm[3]
        val trObs = mediaObs.trailingRow
        val boundaryBottomNorm = trObs?.boundsNorm?.getOrNull(3) ?: mediaBottomNorm
        val usedAvatarTextureDrop = effectiveBlocks.size < ocrBlocks.size
        val hasVerifiedCorroboratedLeftBelow = effectiveParsed.items.any { item ->
            hasValidBounds(item.bounds) &&
                !(trObs != null && isMatchedTrailingRowItem(item, mediaBottomNorm, trObs)) &&
                item.bounds[1] >= boundaryBottomNorm - 6 &&
                item.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND &&
                !item.isSystemNotice &&
                item.hasCorroboratedConfidence
        }
        if (!effectiveParsed.hasUncertainNoticeOrBubble && !(usedAvatarTextureDrop && hasVerifiedCorroboratedLeftBelow)) {
            return BaselineMediaResolveOutcome.Rejected(BaselineMediaDiagReason.NO_UNCERTAIN_HISTORY)
        }

        var matchedTrailingCount = 0
        var hasBlurredRightAboveBoundary = false
        var hasCorroboratedLeftBelow = false
        for (item in effectiveParsed.items) {
            if (!hasValidBounds(item.bounds)) {
                return BaselineMediaResolveOutcome.Rejected(BaselineMediaDiagReason.ABOVE_NOT_ONLY_RIGHT_LOW_CONF)
            }
            if (trObs != null && isMatchedTrailingRowItem(item, mediaBottomNorm, trObs)) {
                matchedTrailingCount++
                if (matchedTrailingCount > 1) {
                    return BaselineMediaResolveOutcome.Rejected(BaselineMediaDiagReason.TRAILING_MULTI_OR_AMBIGUOUS)
                }
                continue
            }
            if (item.side == WeChatChatBackfillVerifier.ChatBubbleSide.AMBIGUOUS) {
                return BaselineMediaResolveOutcome.Rejected(BaselineMediaDiagReason.ABOVE_NOT_ONLY_RIGHT_LOW_CONF)
            }
            val strictlyAbove = item.bounds[3] <= boundaryTopNorm + 4 && item.bounds[1] < boundaryTopNorm
            val strictlyBelow = item.bounds[1] >= boundaryBottomNorm - 6
            if (!strictlyAbove && !strictlyBelow) {
                return BaselineMediaResolveOutcome.Rejected(BaselineMediaDiagReason.ABOVE_NOT_ONLY_RIGHT_LOW_CONF)
            }
            if (strictlyBelow) {
                val isVerifiedSectionTimeBelow = item.side == WeChatChatBackfillVerifier.ChatBubbleSide.CENTER_SYSTEM &&
                    !item.isSystemNotice &&
                    item.hasCorroboratedConfidence &&
                    WeChatChatBackfillVerifier.isTimeBarTextForSampling(item.text)
                val isCorroboratedLeftBelow = item.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND &&
                    !item.isSystemNotice &&
                    item.hasCorroboratedConfidence
                if (!isVerifiedSectionTimeBelow && !isCorroboratedLeftBelow) {
                    return BaselineMediaResolveOutcome.Rejected(BaselineMediaDiagReason.ABOVE_NOT_ONLY_RIGHT_LOW_CONF)
                }
                if (isCorroboratedLeftBelow) {
                    hasCorroboratedLeftBelow = true
                }
                continue
            }
            if (!item.hasCorroboratedConfidence) {
                if (item.side != WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF ||
                    WeChatChatBackfillVerifier.isRiskSignalTextForMediaBypass(item.text)
                ) {
                    return BaselineMediaResolveOutcome.Rejected(BaselineMediaDiagReason.ABOVE_NOT_ONLY_RIGHT_LOW_CONF)
                }
                hasBlurredRightAboveBoundary = true
            }
        }
        if (!hasBlurredRightAboveBoundary && matchedTrailingCount == 0 && !(usedAvatarTextureDrop && hasCorroboratedLeftBelow)) {
            return BaselineMediaResolveOutcome.Rejected(BaselineMediaDiagReason.NO_BLURRED_RIGHT_ABOVE)
        }

        val measuredMaxBubbleY = if (mediaObs.hasInputBarStructure && mediaObs.inputBarTopPx > 0 && mediaObs.frameHeightPx > 0) {
            ((mediaObs.inputBarTopPx * 1000) / mediaObs.frameHeightPx) - 2
        } else {
            null
        }
        val parserMeasuredInputTopNorm = WeChatChatBackfillVerifier.resolveMeasuredInputBarTopNorm(effectiveBlocks)
        val parserOcrInputTopNorm = WeChatChatBackfillVerifier.findOcrInputTopNormFromBlocks(effectiveBlocks, parserMeasuredInputTopNorm)
        val credibleMaxBubbleY = WeChatChatBackfillVerifier.computeCredibleMaxMessageBottomNorm(
            measuredInputBarTopNorm = parserMeasuredInputTopNorm,
            ocrInputTopY = parserOcrInputTopNorm,
        )
        val parsedBelowItemTexts = effectiveParsed.items
            .filter { hasValidBounds(it.bounds) && it.bounds[1] >= boundaryBottomNorm - 6 }
            .map { it.text }
        if (hasLowConfRiskSignalInMessageBand(effectiveBlocks, measuredMaxBubbleY) { blk ->
                val isTrBlock = trObs != null &&
                    blk.boundsNorm.size == 4 &&
                    blk.boundsNorm[1] >= mediaBottomNorm - 4 &&
                    blk.boundsNorm[3] <= trObs.boundsNorm[3] + 4 &&
                    abs(blk.boundsNorm[0] - trObs.boundsNorm[0]) <= 35 &&
                    abs(blk.boundsNorm[2] - trObs.boundsNorm[2]) <= 35 &&
                    WeChatChatBackfillVerifier.sha256TextForMediaBoundary(blk.text) == trObs.textHash
                val trimmedText = blk.text.trim()
                val isCorroboratedPostMediaBlock = blk.boundsNorm.size == 4 &&
                    trimmedText.isNotEmpty() &&
                    blk.boundsNorm[1] >= maxOf(148, boundaryBottomNorm - 6) &&
                    blk.boundsNorm[3] <= credibleMaxBubbleY &&
                    !WeChatChatBackfillVerifier.isNonMessageChromeForSampling(blk, credibleMaxBubbleY, parserMeasuredInputTopNorm) &&
                    WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(blk) &&
                    parsedBelowItemTexts.any { it.contains(trimmedText) }
                !isTrBlock && !isCorroboratedPostMediaBlock && blk.boundsNorm[3] > boundaryTopNorm + 4
            }
        ) {
            return BaselineMediaResolveOutcome.Rejected(BaselineMediaDiagReason.RISK_SIGNAL_IN_BAND)
        }

        val usedAvatarSilhouetteRecovery = effectiveBlocks.size < ocrBlocks.size &&
            ocrBlocks.any { blk ->
                isValidatedAvatarTextureOcrMatch(blk, mediaObs) &&
                    WeChatChatBackfillVerifier.classifyAvatarTextureOcrCandidate(
                        blk = blk,
                        avatarNorm = mediaObs.avatarBoundsNorm,
                        allowSilhouetteEdgeTouch = false,
                        allowOversizeNaturalTexture = false,
                    ) != WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.NONE
            }
        val usedOversizeNaturalAvatarRecovery = effectiveBlocks.size < ocrBlocks.size &&
            ocrBlocks.any { blk ->
                isValidatedAvatarTextureOcrMatch(blk, mediaObs) &&
                    WeChatChatBackfillVerifier.classifyAvatarTextureOcrCandidate(
                        blk = blk,
                        avatarNorm = mediaObs.avatarBoundsNorm,
                        allowSilhouetteEdgeTouch = mediaObs.hasValidOutsideOcrRoundedAvatarSilhouetteProof(),
                        allowOversizeNaturalTexture = false,
                    ) != WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.NONE
            }
        return BaselineMediaResolveOutcome.Resolved(
            ActiveHistoryMediaBoundary(
                frameWidthPx = mediaObs.frameWidthPx,
                frameHeightPx = mediaObs.frameHeightPx,
                avatarBoundsPx = mediaObs.avatarBoundsPx.copyOf(),
                mediaBoundsPx = mediaObs.mediaBoundsPx.copyOf(),
                avatarBoundsNorm = mediaObs.avatarBoundsNorm.copyOf(),
                mediaBoundsNorm = mediaObs.mediaBoundsNorm.copyOf(),
                avatarInnerSamples = mediaObs.avatarInnerSamples.copyOf(),
                mediaInnerSamples = mediaObs.mediaInnerSamples.copyOf(),
                trailingRow = trObs?.let { tr ->
                    ActiveHistoryTrailingRow(
                        boundsPx = tr.boundsPx.copyOf(),
                        boundsNorm = tr.boundsNorm.copyOf(),
                        textHash = tr.textHash,
                        samples = tr.samples.copyOf(),
                        meanLumaDiffFromCanvas = tr.meanLumaDiffFromCanvas,
                        strokeDensityPct = tr.strokeDensityPct,
                        canonicalTextHash = tr.canonicalTextHash,
                    )
                },
                requiresRoundedAvatarSilhouette = usedAvatarSilhouetteRecovery,
                requiresOversizeNaturalAvatarTexture = usedOversizeNaturalAvatarRecovery,
            )
        )
    }

    private fun validateItemsAroundMatchedMediaBoundary(
        ocrBlocks: List<OcrLineBlock>,
        parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen,
        mediaObs: HistoryMediaBoundaryObservation,
    ): MediaBoundaryStepRejection? {
        if (parsed.hasLowConfidenceInbound) {
            return MediaBoundaryStepRejection(
                errorCode = "OCR_LOW_CONFIDENCE",
                reasonZh = "识字置信度不足，已保守暂停而不自动入队，请确认画面清晰后重试",
                diagDetail = LiveDiagDetail.LEFT_INBOUND_LOW_CONF,
            )
        }
        val boundaryTopNorm = minOf(mediaObs.avatarBoundsNorm[1], mediaObs.mediaBoundsNorm[1])
        val mediaBottomNorm = mediaObs.mediaBoundsNorm[3]
        val trObs = mediaObs.trailingRow
        val boundaryBottomNorm = trObs?.boundsNorm?.getOrNull(3) ?: mediaBottomNorm
        var matchedTrailingCount = 0
        for (item in parsed.items) {
            if (!hasValidBounds(item.bounds)) {
                return MediaBoundaryStepRejection(
                    errorCode = "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                    reasonZh = "检测到消息边界坐标异常，已保守暂停而不误发送",
                    diagDetail = LiveDiagDetail.OTHER,
                )
            }
            if (trObs != null && isMatchedTrailingRowItem(item, mediaBottomNorm, trObs)) {
                matchedTrailingCount++
                if (matchedTrailingCount > 1) {
                    return MediaBoundaryStepRejection(
                        errorCode = "LIVE_ANCHOR_LOST",
                        reasonZh = "检测到重复的媒体下方历史居中行，实时接待已暂停",
                        diagDetail = LiveDiagDetail.ANCHOR_LOST,
                    )
                }
                continue
            }
            val strictlyAbove = item.bounds[3] <= boundaryTopNorm + 4 && item.bounds[1] < boundaryTopNorm
            val strictlyBelow = item.bounds[1] >= boundaryBottomNorm - 6
            if (!strictlyAbove && !strictlyBelow) {
                return MediaBoundaryStepRejection(
                    errorCode = "LIVE_ANCHOR_LOST",
                    reasonZh = "检测到媒体锚点区域出现重叠文本或错位，实时接待已暂停",
                    diagDetail = LiveDiagDetail.ANCHOR_LOST,
                )
            }
            val isVerifiedSectionTimeBelow = item.side == WeChatChatBackfillVerifier.ChatBubbleSide.CENTER_SYSTEM &&
                !item.isSystemNotice &&
                item.hasCorroboratedConfidence &&
                WeChatChatBackfillVerifier.isTimeBarTextForSampling(item.text)
            if (strictlyBelow &&
                item.side != WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND &&
                !isVerifiedSectionTimeBelow
            ) {
                val detail = when (item.side) {
                    WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF -> LiveDiagDetail.RIGHT_SELF_LOW_CONF
                    WeChatChatBackfillVerifier.ChatBubbleSide.CENTER_SYSTEM -> LiveDiagDetail.CENTERED_NOTICE_UNCERTAIN
                    WeChatChatBackfillVerifier.ChatBubbleSide.AMBIGUOUS -> LiveDiagDetail.BUBBLE_SIDE_AMBIGUOUS
                    WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND -> LiveDiagDetail.LEFT_INBOUND_LOW_CONF
                }
                return MediaBoundaryStepRejection(
                    errorCode = "LIVE_ANCHOR_LOST",
                    reasonZh = "检测到历史边界下方存在非左气泡新增内容，实时接待已暂停",
                    diagDetail = detail,
                )
            }
            if (item.side == WeChatChatBackfillVerifier.ChatBubbleSide.AMBIGUOUS) {
                return MediaBoundaryStepRejection(
                    errorCode = "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                    reasonZh = "检测到消息气泡与系统通知归属或识字不清，已保守暂停而不误发送，请确认画面清晰后重试",
                    diagDetail = resolveUncertainDiagDetail(parsed, isManager = false),
                )
            }
            if (!item.hasCorroboratedConfidence) {
                if (strictlyBelow) {
                    val isLeft = item.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
                    return MediaBoundaryStepRejection(
                        errorCode = if (isLeft) "OCR_LOW_CONFIDENCE" else "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                        reasonZh = "媒体锚点下方增量消息识字不清，已保守暂停而不自动入队，请确认画面清晰后重试",
                        diagDetail = if (isLeft) LiveDiagDetail.LEFT_INBOUND_LOW_CONF else LiveDiagDetail.RIGHT_SELF_LOW_CONF,
                    )
                }
                if (item.side != WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF ||
                    WeChatChatBackfillVerifier.isRiskSignalTextForMediaBypass(item.text)
                ) {
                    val detail = when (item.side) {
                        WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND -> LiveDiagDetail.LEFT_INBOUND_LOW_CONF
                        WeChatChatBackfillVerifier.ChatBubbleSide.CENTER_SYSTEM -> LiveDiagDetail.LOW_CONF_TIME_BAR
                        WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF -> LiveDiagDetail.RIGHT_SELF_LOW_CONF
                        WeChatChatBackfillVerifier.ChatBubbleSide.AMBIGUOUS -> LiveDiagDetail.BUBBLE_SIDE_AMBIGUOUS
                    }
                    return MediaBoundaryStepRejection(
                        errorCode = if (detail == LiveDiagDetail.LEFT_INBOUND_LOW_CONF) "OCR_LOW_CONFIDENCE" else "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                        reasonZh = "检测到风险信号或非右侧历史识字不清，已保守暂停而不自动入队",
                        diagDetail = detail,
                    )
                }
            }
        }
        val measuredMaxBubbleY = if (mediaObs.hasInputBarStructure && mediaObs.inputBarTopPx > 0 && mediaObs.frameHeightPx > 0) {
            ((mediaObs.inputBarTopPx * 1000) / mediaObs.frameHeightPx) - 2
        } else {
            null
        }
        if (hasLowConfRiskSignalInMessageBand(ocrBlocks, measuredMaxBubbleY)) {
            return MediaBoundaryStepRejection(
                errorCode = "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                reasonZh = "检测到低置信风险提示内容，已保守暂停而不自动入队",
                diagDetail = LiveDiagDetail.RIGHT_SELF_LOW_CONF,
            )
        }
        return null
    }

    private fun hasLowConfRiskSignalInMessageBand(
        ocrBlocks: List<OcrLineBlock>,
        measuredMaxBubbleY: Int? = null,
        extraRejectPredicate: (OcrLineBlock) -> Boolean = { false },
    ): Boolean {
        val inputChromeTop = ocrBlocks.filter { b ->
            b.boundsNorm.size == 4 && b.boundsNorm[1] >= 520 &&
                WeChatChatBackfillVerifier.isChatInputChromeBlockForSampling(b)
        }.minOfOrNull { it.boundsNorm[1] } ?: 885
        val defaultMaxY = minOf(878, inputChromeTop - 6)
        val maxBubbleY = if (measuredMaxBubbleY != null) {
            maxOf(defaultMaxY, minOf(955, measuredMaxBubbleY))
        } else {
            defaultMaxY
        }
        for (blk in ocrBlocks) {
            if (blk.boundsNorm.size != 4 || blk.text.trim().isEmpty()) continue
            val cy = (blk.boundsNorm[1] + blk.boundsNorm[3]) / 2
            if (cy !in 148..maxBubbleY) continue
            if (WeChatChatBackfillVerifier.isChatInputChromeBlockForSampling(blk)) continue
            if (!WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(blk) &&
                (WeChatChatBackfillVerifier.isRiskSignalTextForMediaBypass(blk.text) ||
                    (blk.secondaryText.isNotEmpty() && WeChatChatBackfillVerifier.isRiskSignalTextForMediaBypass(blk.secondaryText)))
            ) {
                return true
            }
            if (extraRejectPredicate(blk)) return true
        }
        return false
    }

    private fun matchesStableHistoryMediaBoundary(
        prev: ActiveHistoryMediaBoundary,
        curr: HistoryMediaBoundaryObservation,
    ): Boolean {
        if (curr.status != HistoryMediaBoundaryStatus.UNIQUE_COMPLETE || curr.candidateCount != 1) return false
        if (prev.requiresRoundedAvatarSilhouette && !curr.hasValidRoundedAvatarSilhouetteProof()) return false
        if (prev.requiresOversizeNaturalAvatarTexture && !curr.hasValidOversizeNaturalAvatarSilhouetteProof()) return false
        if (curr.avatarBoundsNorm.size != 4 || curr.mediaBoundsNorm.size != 4) return false
        if (curr.avatarBoundsPx.size != 4 || curr.mediaBoundsPx.size != 4) return false

        val prevAvW = prev.avatarBoundsNorm[2] - prev.avatarBoundsNorm[0]
        val prevAvH = prev.avatarBoundsNorm[3] - prev.avatarBoundsNorm[1]
        val currAvW = curr.avatarBoundsNorm[2] - curr.avatarBoundsNorm[0]
        val currAvH = curr.avatarBoundsNorm[3] - curr.avatarBoundsNorm[1]
        if (abs(currAvW - prevAvW) > 8 || abs(currAvH - prevAvH) > 8) return false

        val prevMdW = prev.mediaBoundsNorm[2] - prev.mediaBoundsNorm[0]
        val prevMdH = prev.mediaBoundsNorm[3] - prev.mediaBoundsNorm[1]
        val currMdW = curr.mediaBoundsNorm[2] - curr.mediaBoundsNorm[0]
        val currMdH = curr.mediaBoundsNorm[3] - curr.mediaBoundsNorm[1]
        if (abs(currMdW - prevMdW) > 10 || abs(currMdH - prevMdH) > 10) return false

        if (prev.frameWidthPx == curr.frameWidthPx && prev.frameHeightPx == curr.frameHeightPx) {
            val prevAvWPx = prev.avatarBoundsPx[2] - prev.avatarBoundsPx[0] + 1
            val prevAvHPx = prev.avatarBoundsPx[3] - prev.avatarBoundsPx[1] + 1
            val currAvWPx = curr.avatarBoundsPx[2] - curr.avatarBoundsPx[0] + 1
            val currAvHPx = curr.avatarBoundsPx[3] - curr.avatarBoundsPx[1] + 1
            if (abs(currAvWPx - prevAvWPx) > 6 || abs(currAvHPx - prevAvHPx) > 6) return false

            val prevMdWPx = prev.mediaBoundsPx[2] - prev.mediaBoundsPx[0] + 1
            val prevMdHPx = prev.mediaBoundsPx[3] - prev.mediaBoundsPx[1] + 1
            val currMdWPx = curr.mediaBoundsPx[2] - curr.mediaBoundsPx[0] + 1
            val currMdHPx = curr.mediaBoundsPx[3] - curr.mediaBoundsPx[1] + 1
            if (abs(currMdWPx - prevMdWPx) > 8 || abs(currMdHPx - prevMdHPx) > 10) return false
        }

        if (abs(curr.avatarBoundsNorm[0] - prev.avatarBoundsNorm[0]) > 8 ||
            abs(curr.avatarBoundsNorm[2] - prev.avatarBoundsNorm[2]) > 8 ||
            abs(curr.mediaBoundsNorm[0] - prev.mediaBoundsNorm[0]) > 8 ||
            abs(curr.mediaBoundsNorm[2] - prev.mediaBoundsNorm[2]) > 8
        ) {
            return false
        }
        if (prev.frameWidthPx == curr.frameWidthPx &&
            (abs(curr.avatarBoundsPx[0] - prev.avatarBoundsPx[0]) > 6 ||
                abs(curr.mediaBoundsPx[0] - prev.mediaBoundsPx[0]) > 6 ||
                abs(curr.mediaBoundsPx[2] - prev.mediaBoundsPx[2]) > 6)
        ) {
            return false
        }

        val dyMdTop = curr.mediaBoundsNorm[1] - prev.mediaBoundsNorm[1]
        val dyMdBot = curr.mediaBoundsNorm[3] - prev.mediaBoundsNorm[3]
        val dyAvTop = curr.avatarBoundsNorm[1] - prev.avatarBoundsNorm[1]
        val dyAvBot = curr.avatarBoundsNorm[3] - prev.avatarBoundsNorm[3]
        if (dyMdTop > 8 || dyMdBot > 8 || dyAvTop > 8 || dyAvBot > 8) return false
        if (abs(dyMdTop - dyMdBot) > 10 || abs(dyAvTop - dyAvBot) > 10 || abs(dyMdTop - dyAvTop) > 10) return false
        if (prev.frameHeightPx == curr.frameHeightPx) {
            val dyMdTopPx = curr.mediaBoundsPx[1] - prev.mediaBoundsPx[1]
            val dyMdBotPx = curr.mediaBoundsPx[3] - prev.mediaBoundsPx[3]
            val dyAvTopPx = curr.avatarBoundsPx[1] - prev.avatarBoundsPx[1]
            if (dyMdTopPx > 10 || dyMdBotPx > 10 || dyAvTopPx > 10) return false
        }

        if (!pixelSamplesMatch(prev.avatarInnerSamples, curr.avatarInnerSamples, maxMismatchCount = 2)) return false
        if (!pixelSamplesMatch(prev.mediaInnerSamples, curr.mediaInnerSamples, maxMismatchCount = 3)) return false

        val pTr = prev.trailingRow
        val cTr = curr.trailingRow
        if ((pTr == null) != (cTr == null)) return false
        if (pTr != null && cTr != null) {
            val exactHashMatches = pTr.textHash == cTr.textHash
            val canonicalHashMatches = pTr.canonicalTextHash.isNotEmpty() &&
                cTr.canonicalTextHash.isNotEmpty() &&
                pTr.canonicalTextHash == cTr.canonicalTextHash
            if (!exactHashMatches && !canonicalHashMatches) return false
            if (pTr.boundsNorm.size != 4 || cTr.boundsNorm.size != 4 || pTr.boundsPx.size != 4 || cTr.boundsPx.size != 4) {
                return false
            }
            val pTrW = pTr.boundsNorm[2] - pTr.boundsNorm[0]
            val pTrH = pTr.boundsNorm[3] - pTr.boundsNorm[1]
            val cTrW = cTr.boundsNorm[2] - cTr.boundsNorm[0]
            val cTrH = cTr.boundsNorm[3] - cTr.boundsNorm[1]
            if (abs(cTrW - pTrW) > 10 || abs(cTrH - pTrH) > 6) return false
            if (abs(cTr.boundsNorm[0] - pTr.boundsNorm[0]) > 8 || abs(cTr.boundsNorm[2] - pTr.boundsNorm[2]) > 8) return false

            val dyTrTop = cTr.boundsNorm[1] - pTr.boundsNorm[1]
            val dyTrBot = cTr.boundsNorm[3] - pTr.boundsNorm[3]
            if (dyTrTop > 8 || dyTrBot > 8) return false
            if (abs(dyTrTop - dyMdTop) > 10 || abs(dyTrBot - dyMdBot) > 10) return false

            if (prev.frameWidthPx == curr.frameWidthPx && prev.frameHeightPx == curr.frameHeightPx) {
                val pWpx = pTr.boundsPx[2] - pTr.boundsPx[0] + 1
                val pHpx = pTr.boundsPx[3] - pTr.boundsPx[1] + 1
                val cWpx = cTr.boundsPx[2] - cTr.boundsPx[0] + 1
                val cHpx = cTr.boundsPx[3] - cTr.boundsPx[1] + 1
                if (abs(cWpx - pWpx) > 8 || abs(cHpx - pHpx) > 6) return false
                if (abs(cTr.boundsPx[0] - pTr.boundsPx[0]) > 8 || abs(cTr.boundsPx[2] - pTr.boundsPx[2]) > 8) return false
                val dyTrTopPx = cTr.boundsPx[1] - pTr.boundsPx[1]
                val dyMdTopPx = curr.mediaBoundsPx[1] - prev.mediaBoundsPx[1]
                if (dyTrTopPx > 10 || abs(dyTrTopPx - dyMdTopPx) > 12) return false
                val pGap = pTr.boundsPx[1] - prev.mediaBoundsPx[3]
                val cGap = cTr.boundsPx[1] - curr.mediaBoundsPx[3]
                if (abs(cGap - pGap) > 12) return false
            }
            if (abs(cTr.strokeDensityPct - pTr.strokeDensityPct) > 18 ||
                abs(cTr.meanLumaDiffFromCanvas - pTr.meanLumaDiffFromCanvas) > 18
            ) {
                return false
            }
            if (!pixelSamplesMatch(pTr.samples, cTr.samples, maxMismatchCount = 3)) return false
        }
        return true
    }

    private fun pixelSamplesMatch(
        prev: IntArray,
        curr: IntArray,
        maxMismatchCount: Int,
    ): Boolean {
        if (prev.isEmpty() || prev.size != curr.size) return false
        var totalDist = 0L
        var mismatchCount = 0
        for (i in prev.indices) {
            val c1 = prev[i]
            val c2 = curr[i]
            val dist = abs(((c1 shr 16) and 0xFF) - ((c2 shr 16) and 0xFF)) +
                abs(((c1 shr 8) and 0xFF) - ((c2 shr 8) and 0xFF)) +
                abs((c1 and 0xFF) - (c2 and 0xFF))
            totalDist += dist
            if (dist > 20) mismatchCount++
        }
        val meanDist = totalDist.toDouble() / prev.size.toDouble()
        return mismatchCount <= maxMismatchCount && meanDist <= 10.0
    }

    private fun resolvePostMediaAppendedItemsLocked(
        visiblePairs: List<Pair<AnchorToken, WeChatChatBackfillVerifier.ParsedChatItem>>,
        nowMs: Long,
    ): AnchorResolution {
        val recentlyScrolledUp = pendingScrollUpWarning || (nowMs - recentScrollUpAtMs) in 0L..1800L
        if (anchorHistory.isEmpty()) {
            if (recentlyScrolledUp && visiblePairs.isNotEmpty()) {
                return AnchorResolution.Lost(
                    errorCode = "LIVE_ANCHOR_LOST",
                    reasonZh = "检测到上滑历史且出现新增量，无法唯一判定位置，实时接待已暂停",
                )
            }
            if (visiblePairs.isNotEmpty()) {
                pendingScrollUpWarning = false
            }
            return AnchorResolution.Matched(visiblePairs)
        }
        if (visiblePairs.size < anchorHistory.size) {
            return AnchorResolution.Lost(
                errorCode = "LIVE_ANCHOR_LOST",
                reasonZh = "媒体锚点后的历史基准消息缺失，无法确认连续性，实时接待已暂停",
            )
        }
        for (i in anchorHistory.indices) {
            if (anchorHistory[i] != visiblePairs[i].first) {
                return AnchorResolution.Lost(
                    errorCode = "LIVE_ANCHOR_LOST",
                    reasonZh = "媒体锚点后的历史基准消息发生变化，实时接待已暂停",
                )
            }
        }
        if (recentlyScrolledUp && visiblePairs.size > anchorHistory.size) {
            return AnchorResolution.Lost(
                errorCode = "LIVE_ANCHOR_LOST",
                reasonZh = "检测到上滑历史且存在新增消息风险，实时接待已暂停",
            )
        }
        val motion = classifyCandidateMotionLocked(
            k = anchorHistory.size,
            p = 0,
            visiblePairs = visiblePairs,
        )
        if (motion == AnchorMotion.AMBIGUOUS_OR_DOWN) {
            return AnchorResolution.Lost(
                errorCode = "LIVE_ANCHOR_LOST",
                reasonZh = "媒体锚点后的消息位置发生异常下移或错位，实时接待已暂停",
            )
        }
        if (visiblePairs.size == anchorHistory.size) {
            pendingScrollUpWarning = false
            return AnchorResolution.Matched(emptyList())
        }
        pendingScrollUpWarning = false
        return AnchorResolution.Matched(visiblePairs.subList(anchorHistory.size, visiblePairs.size))
    }

    private fun newReceptionSessionId(): String =
        UUID.randomUUID().toString().replace("-", "").take(12)

    private fun sha256Hex(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val ANCHOR_BOUNDS_JITTER_TOLERANCE = 18
        private const val ANCHOR_UNIFORM_SHIFT_SPREAD_TOLERANCE = 48
        private const val MAX_SWITCH_CHECKPOINTS = 16
        private const val MAX_SWITCH_CHECKPOINT_AGE_MS = 1_800_000L

        private val RECEIPT_INTERRUPTION_ERROR_CODES = setOf(
            "CONTACT_SESSION_EXPIRED",
            "CONTACT_VERIFICATION_EXPIRED",
            "CONTACT_VERIFICATION_INVALID",
            "CONTACT_VERIFICATION_NOT_FOUND",
            "STABLE_CONTACT_MISMATCH",
            "BINDING_VERSION_MISMATCH",
        )

        private val BINDING_OR_ACCOUNT_RESET_CODES = setOf(
            "WECHAT_CONFIG_CHANGED",
            "PRIMARY_BINDING_EMPTY",
            "PRIMARY_SYNC_FAILED",
            "PERSONAL_AUTH_INVALID",
            "MANAGED_PROFILE_REQUIRED",
        )

        private val RECOVERABLE_OCR_PAUSE_CODES = setOf(
            "OCR_LOW_CONFIDENCE",
            "OCR_BUBBLE_BOUNDARY_UNCERTAIN",
            "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
        )

        private val RECOVERABLE_CONNECTION_PAUSE_CODES = setOf(
            "WS_OFFLINE",
            "ACK_RETRY_WAIT",
            "SERVER_ACK_TIMEOUT",
            "SERVER_ACK_UNSUPPORTED",
            "SERVER_ACK_MISSING",
            "SERVER_NOT_ACCEPTED",
            "SERVER_REJECTED",
        )

        private enum class AckFailureKind {
            TIMEOUT,
            UNSUPPORTED,
            NETWORK_OR_OTHER,
        }

        private fun classifyAckError(error: Throwable): AckFailureKind {
            val msg = error.message.orEmpty()
            return when {
                error is TimeoutCancellationException ||
                    msg.contains("SERVER_ACK_TIMEOUT") ||
                    msg.contains("timeout", ignoreCase = true) ||
                    msg.contains("Timed out", ignoreCase = true) -> AckFailureKind.TIMEOUT
                msg.contains("SERVER_ACK_MISSING") ||
                    msg.contains("SERVER_ACK_UNSUPPORTED") -> AckFailureKind.UNSUPPORTED
                else -> AckFailureKind.NETWORK_OR_OTHER
            }
        }

        private fun isPayloadTooLargeError(error: Throwable): Boolean =
            error.message.orEmpty().contains("EVENT_PAYLOAD_TOO_LARGE") ||
                error.message.orEmpty().contains("PAYLOAD_TOO_LARGE")

        fun evaluateContactVerifyAck(ack: JSONObject?, error: Throwable?): ContactVerifyAckEvaluation {
            if (error != null) {
                return when (classifyAckError(error)) {
                    AckFailureKind.TIMEOUT -> ContactVerifyAckEvaluation(
                        ok = false,
                        errorCode = "SERVER_ACK_TIMEOUT",
                        reasonZh = "等待服务端联系人核验回执超时（服务端可能暂不支持 event.push 回执），不可开启实时接待",
                    )
                    AckFailureKind.UNSUPPORTED -> ContactVerifyAckEvaluation(
                        ok = false,
                        errorCode = "SERVER_ACK_UNSUPPORTED",
                        reasonZh = "服务端暂不支持 event.push 核验回执，未确认联系会话，不可开启实时接待",
                    )
                    AckFailureKind.NETWORK_OR_OTHER -> ContactVerifyAckEvaluation(
                        ok = false,
                        errorCode = "CONTACT_VERIFY_ACK_ERROR",
                        reasonZh = "联系人核验上传未获服务端确认，请检查网络或服务端版本后重新核验",
                    )
                }
            }
            if (ack == null) {
                return ContactVerifyAckEvaluation(
                    ok = false,
                    errorCode = "SERVER_ACK_MISSING",
                    reasonZh = "服务端未返回联系人核验回执（服务端可能暂不支持 event.push 回执），无法开启实时接待",
                )
            }
            val ok = ack.optBoolean("ok", false)
            val acceptedOk = !ack.has("accepted") || ack.optBoolean("accepted", false)
            val serverCode = ack.optString("error_code", "").trim()
            val serverDetail = ack.optString("error_detail", ack.optString("message", "")).trim()
            if (!ok || !acceptedOk) {
                return ContactVerifyAckEvaluation(
                    ok = false,
                    errorCode = serverCode.ifBlank { "SERVER_REJECTED" },
                    reasonZh = if (serverDetail.isNotBlank()) {
                        "服务端未确认联系人核验：$serverDetail"
                    } else {
                        "服务端未确认联系人核验（旧版服务端暂不支持或核验未通过），请更新或重试"
                    },
                )
            }
            val verificationId = ack.optString("contact_verification_id", "").trim()
            if (verificationId.isEmpty()) {
                return ContactVerifyAckEvaluation(
                    ok = false,
                    errorCode = "CONTACT_VERIFICATION_ID_MISSING",
                    reasonZh = "服务端未返回联系会话核验编号（旧版服务端暂不支持 event.push 回执），不可开启实时接待",
                )
            }
            val subId = ack.optString("subscription_id", "").trim()
            val bindVer = parsePositiveBindingVersion(ack, "binding_version")
            return ContactVerifyAckEvaluation(
                ok = true,
                contactVerificationId = verificationId,
                subscriptionId = subId,
                bindingVersion = bindVer,
                reasonZh = "联系人核验已获服务端确认，返回私聊即可开启接待",
            )
        }

        fun evaluateLiveAck(ack: JSONObject?, error: Throwable?): LiveAckEvaluation {
            if (error != null) {
                if (isPayloadTooLargeError(error)) {
                    return LiveAckEvaluation(
                        accepted = false,
                        errorCode = "EVENT_PAYLOAD_TOO_LARGE",
                        recoverableHintZh = "实时消息超出服务端单帧上限，已拒绝截断上传",
                        shouldInvalidateContactSession = false,
                    )
                }
                return when (classifyAckError(error)) {
                    AckFailureKind.TIMEOUT -> LiveAckEvaluation(
                        accepted = false,
                        errorCode = "SERVER_ACK_TIMEOUT",
                        recoverableHintZh = "等待服务端回执超时（服务端可能暂不支持 event.push 回执），已保留原消息等待重试",
                        shouldInvalidateContactSession = false,
                    )
                    AckFailureKind.UNSUPPORTED -> LiveAckEvaluation(
                        accepted = false,
                        errorCode = "SERVER_ACK_UNSUPPORTED",
                        recoverableHintZh = "服务端暂不支持 event.push 回执，未确认接收，已保留原消息等待重试",
                        shouldInvalidateContactSession = false,
                    )
                    AckFailureKind.NETWORK_OR_OTHER -> LiveAckEvaluation(
                        accepted = false,
                        errorCode = "ACK_RETRY_WAIT",
                        recoverableHintZh = "网络异常未能送达服务端，已保留原消息等待重试",
                        shouldInvalidateContactSession = false,
                    )
                }
            }
            if (ack == null) {
                return LiveAckEvaluation(
                    accepted = false,
                    errorCode = "SERVER_ACK_MISSING",
                    recoverableHintZh = "服务端未返回确认回执（服务端可能暂不支持 event.push 回执），已保留原消息等待重试",
                    shouldInvalidateContactSession = false,
                )
            }
            val ok = ack.optBoolean("ok", false)
            val accepted = ack.optBoolean("accepted", false)
            if (ok && accepted) {
                return LiveAckEvaluation(accepted = true)
            }
            val code = ack.optString("error_code", "").trim()
            val detail = ack.optString("error_detail", ack.optString("message", "")).trim()
            val invalidate = code in setOf(
                "CONTACT_VERIFICATION_INVALID",
                "CONTACT_VERIFICATION_EXPIRED",
                "CONTACT_VERIFICATION_NOT_FOUND",
                "BINDING_VERSION_MISMATCH",
                "STABLE_CONTACT_MISMATCH",
            )
            val hint = when {
                invalidate -> "服务端校验联系会话已失效，实时接待已暂停，请重新核验联系人"
                ok && !accepted -> "服务端未确认接收实时消息（可能为旧版服务端未处理），已保留原消息等待重试或使用手动补收历史"
                detail.isNotBlank() -> "服务端拒绝接收实时消息：$detail（可重试或改用手动补收历史）"
                else -> "服务端未确认接收实时消息，已保留原消息等待重试"
            }
            return LiveAckEvaluation(
                accepted = false,
                errorCode = code.ifBlank { if (ok) "SERVER_NOT_ACCEPTED" else "SERVER_REJECTED" },
                recoverableHintZh = hint,
                shouldInvalidateContactSession = invalidate,
            )
        }

        fun evaluateBackfillAck(
            ack: JSONObject?,
            error: Throwable?,
            fallbackIngestedCount: Int,
        ): BackfillAckEvaluation {
            if (error != null) {
                if (isPayloadTooLargeError(error)) {
                    return BackfillAckEvaluation(
                        ok = false,
                        errorCode = "EVENT_PAYLOAD_TOO_LARGE",
                        reasonZh = "上传内容超出服务端单帧上限，已拒绝截断上传",
                    )
                }
                return when (classifyAckError(error)) {
                    AckFailureKind.TIMEOUT -> BackfillAckEvaluation(
                        ok = false,
                        errorCode = "SERVER_ACK_TIMEOUT",
                        reasonZh = "等待服务端历史补收回执超时（服务端可能暂不支持 event.push 回执），不可视作成功",
                    )
                    AckFailureKind.UNSUPPORTED -> BackfillAckEvaluation(
                        ok = false,
                        errorCode = "SERVER_ACK_UNSUPPORTED",
                        reasonZh = "服务端暂不支持 event.push 回执，历史补收未获确认",
                    )
                    AckFailureKind.NETWORK_OR_OTHER -> BackfillAckEvaluation(
                        ok = false,
                        errorCode = "BACKFILL_ACK_ERROR",
                        reasonZh = "历史补收上传未获服务端确认，请检查网络连接后重试",
                    )
                }
            }
            if (ack == null) {
                return BackfillAckEvaluation(
                    ok = false,
                    errorCode = "SERVER_ACK_MISSING",
                    reasonZh = "服务端未返回历史补收回执（服务端可能暂不支持 event.push 回执），不可视作成功",
                )
            }
            val ok = ack.optBoolean("ok", false)
            val acceptedOk = !ack.has("accepted") || ack.optBoolean("accepted", false)
            if (!ok || !acceptedOk) {
                val code = ack.optString("error_code", "").trim().ifBlank {
                    if (ok && !acceptedOk) "SERVER_NOT_ACCEPTED" else "SERVER_REJECTED"
                }
                val detail = ack.optString("error_detail", ack.optString("message", "")).trim().ifBlank {
                    if (ok && !acceptedOk) {
                        "服务端未确认接收历史补收（可能为旧版服务端暂不支持 event.push 回执）"
                    } else {
                        "服务端未确认历史补收"
                    }
                }
                return BackfillAckEvaluation(
                    ok = false,
                    errorCode = code,
                    reasonZh = detail,
                )
            }
            return BackfillAckEvaluation(
                ok = true,
                ingestedCount = ack.optInt("ingested_count", fallbackIngestedCount),
                deduplicatedCount = ack.optInt("deduplicated_count", 0),
                subscriptionId = ack.optString("subscription_id", "").trim(),
                bindingVersion = parsePositiveBindingVersion(ack, "binding_version"),
            )
        }
    }
}
