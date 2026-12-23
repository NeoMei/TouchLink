package com.touchlink.android.wechat

import com.touchlink.android.BuildConfig
import java.security.MessageDigest
import java.util.Locale

/**
 * Short-lived, wireable state machine for proving Primary WeChat (u0) contact verification
 * across distinct Android task windows on devices where A11y node trees may be empty and
 * `osWindowUserMatchPrimary` is null:
 *
 *   MeTab -> PrivateChat(LauncherUI, w1) -> ChatInfo(SingleChatInfoUI, w2)
 *   -> ContactProfile(ContactInfoUI, w3) -> ReturnChatInfo(SingleChatInfoUI, w2)
 *   -> ReturnPrivateChat(LauncherUI, w1) -> VERIFIED
 *
 * Security & privacy invariants:
 * - Requires positive public-API single-app projection scope proof (never visibility-only or resize-only).
 * - Requires unbroken single-app task visibility, same projection/session/role/subscription/bindingVersion/epoch.
 * - Preserves all clone, chooser, multi-window, overlay, account-switch, group, and contradiction guards.
 * - Retains NO raw chat message text or OCR blocks on state/outputs and performs ZERO disk I/O.
 * - Disallows all automation actions throughout verification.
 */
enum class ContinuityProofStage {
    NEED_PRIMARY_ME_TAB,
    NEED_PRIVATE_CHAT,
    NEED_CHAT_INFO,
    NEED_CONTACT_PROFILE,
    NEED_RETURN_CHAT_INFO,
    NEED_RETURN_PRIVATE_CHAT,
    VERIFIED,
    INVALIDATED,
}

data class ProjectionScopeSignals(
    val projectionSessionId: String,
    val userChoiceConfigUsed: Boolean,
    val callbackRegistered: Boolean,
    val projectionActive: Boolean,
    val projectionStopped: Boolean = false,
    val capturedContentVisible: Boolean,
    val occludedVisibilityDropObserved: Boolean,
    val unexpectedResizeObserved: Boolean = false,
    val systemAppSelectorSucceeded: Boolean = false,
    val selectorBackedOut: Boolean = false,
    val selectorActivityName: String = "",
    val selectorPromptFlowId: String = "",
    val selectorPromptEpoch: Long = -1L,
    val visibilityCallbackCount: Int = 0,
    val targetDisappearedObserved: Boolean = false,
    val continuousSurfaceVisibilityConfirmed: Boolean = false,
) {
    /**
     * Positive proof requires Android 14+ user-choice config, positive system single-app selector
     * completion bound to this authorization session, active callback, real visibility feedback,
     * current visibility = true, no target loss, no unexpected resize, and either continuous
     * positive surface visibility proof from [ScopedOcrCaptureSession] or observed initial occlusion drop.
     * None of the selector or visibility-feedback proofs may default to true.
     */
    fun isSingleAppScopePositivelyConfirmed(): Boolean =
        projectionSessionId.isNotBlank() &&
            userChoiceConfigUsed &&
            systemAppSelectorSucceeded &&
            !selectorBackedOut &&
            selectorActivityName == SYSTEM_APP_SELECTOR_ACTIVITY &&
            selectorPromptFlowId.isNotBlank() &&
            selectorPromptEpoch >= 0L &&
            callbackRegistered &&
            projectionActive &&
            !projectionStopped &&
            visibilityCallbackCount > 0 &&
            capturedContentVisible &&
            (occludedVisibilityDropObserved || continuousSurfaceVisibilityConfirmed) &&
            !targetDisappearedObserved &&
            !unexpectedResizeObserved

    companion object {
        const val SYSTEM_APP_SELECTOR_ACTIVITY =
            "com.android.systemui.mediaprojection.appselector.MediaProjectionAppSelectorActivity"
    }
}

data class ContinuityEnvironmentSnapshot(
    val nowMs: Long,
    val flowId: String,
    val role: ContactVerificationRole,
    val epoch: Long,
    val bindingSnapshot: WeChatBindingSnapshot,
    val scopeSignals: ProjectionScopeSignals,
    val screenInteractive: Boolean = true,
    val deviceLocked: Boolean = false,
    val observedPkg: String = WECHAT_PACKAGE,
    val observedActivity: String = "",
    val reportedWindowId: Int = -1,
    val taskId: Int = -1,
    val osWindowUserMatchPrimary: Boolean? = null,
    val windowTitle: String = "",
    val visibleWindows: List<VisibleWindowMeta> = emptyList(),
    val dualAppChooserActive: Boolean = false,
    val verifiedNotificationPairingCode: String = "",
) {
    override fun toString(): String =
        "ContinuityEnvironmentSnapshot(nowMs=$nowMs, flowId=$flowId, role=$role, epoch=$epoch, " +
            "subscriptionId=${bindingSnapshot.cleanSubscriptionId}, bindingVersion=${bindingSnapshot.validBindingVersion}, " +
            "scopeSignals=$scopeSignals, screenInteractive=$screenInteractive, deviceLocked=$deviceLocked, " +
            "observedPkg=$observedPkg, observedActivity=$observedActivity, reportedWindowId=$reportedWindowId, " +
            "taskId=$taskId, osWindowUserMatchPrimary=$osWindowUserMatchPrimary, windowTitle=[REDACTED], " +
            "visibleWindows=[${visibleWindows.joinToString { w -> "win(id=${w.windowId},pkg=${w.pkg},active=${w.isActive},focused=${w.isFocused},dlg=${w.isDialog},readable=${w.rootReadable})" }}], " +
            "dualAppChooserActive=$dualAppChooserActive, hasNotifPairingCode=${verifiedNotificationPairingCode.isNotBlank()})"
}

data class ContinuitySessionConfig(
    val flowId: String,
    val role: ContactVerificationRole,
    val epoch: Long,
    val boundPrimaryWechatId: String,
    val bindingSnapshot: WeChatBindingSnapshot,
    val projectionSessionId: String,
    val startedAtMs: Long,
    val ttlMs: Long = DEFAULT_TTL_MS,
    val expectedTargetName: String = "",
    val pairingCode: String = "",
    val expectedStableContactId: String = "",
) {
    companion object {
        const val MIN_TTL_MS = 5_000L
        const val DEFAULT_TTL_MS = 120_000L
        const val MAX_TTL_MS = 300_000L
    }

    override fun toString(): String =
        "ContinuitySessionConfig(flowId=$flowId, role=$role, epoch=$epoch, " +
            "boundPrimaryWechatId=[REDACTED], subscriptionId=${bindingSnapshot.cleanSubscriptionId}, " +
            "bindingVersion=${bindingSnapshot.validBindingVersion}, projectionSessionId=$projectionSessionId, " +
            "startedAtMs=$startedAtMs, ttlMs=$ttlMs, expectedTargetName=[REDACTED], " +
            "hasPairingCode=${pairingCode.isNotBlank()}, hasExpectedStableContactId=${expectedStableContactId.isNotBlank()})"
}

data class VerifiedProjectionContinuityReceipt(
    val verificationId: String,
    val flowId: String,
    val role: ContactVerificationRole,
    val epoch: Long,
    val projectionSessionId: String,
    val subscriptionId: String,
    val bindingVersion: Int?,
    val primaryWechatIdHash: String,
    val stableContactId: String,
    val stableContactIdHash: String,
    val chatWindowId: Int,
    val chatInfoWindowId: Int,
    val profileWindowId: Int,
    val anchoredMessageCount: Int,
    val matchedReturnAnchorCount: Int,
    val verifiedAtMs: Long,
    val sourceProof: String = SOURCE_PROOF_OCR_CONTACT_PROFILE,
    val captureConsentMode: String = "explicit_one_time_user_consent",
    val contactDisplayName: String = "",
    val contactProfileTitle: String = "",
    val contactProfileNickname: String = "",
    val inboundConfirmed: Boolean = false,
) {
    override fun toString(): String =
        "VerifiedProjectionContinuityReceipt(verificationId=$verificationId, flowId=$flowId, role=$role, " +
            "epoch=$epoch, projectionSessionId=$projectionSessionId, subscriptionId=$subscriptionId, " +
            "bindingVersion=$bindingVersion, primaryWechatIdHash=$primaryWechatIdHash, " +
            "stableContactId=[REDACTED], stableContactIdHash=$stableContactIdHash, " +
            "contactDisplayName=[REDACTED], contactProfileTitle=[REDACTED], contactProfileNickname=[REDACTED], " +
            "inboundConfirmed=$inboundConfirmed, " +
            "chatWindowId=$chatWindowId, chatInfoWindowId=$chatInfoWindowId, profileWindowId=$profileWindowId, " +
            "anchoredMessageCount=$anchoredMessageCount, matchedReturnAnchorCount=$matchedReturnAnchorCount, " +
            "verifiedAtMs=$verifiedAtMs, sourceProof=$sourceProof, captureConsentMode=$captureConsentMode)"
}

/**
 * Redacted step outcome containing ONLY enums, status codes, counts, booleans, and hashes —
 * never raw OCR text, message bodies, titles, or credentials.
 */
data class ContinuityStepOutcome(
    val ok: Boolean,
    val stage: ContinuityProofStage,
    val errorCode: String = "",
    val actionsAllowed: Boolean = false,
    val verified: Boolean = false,
    val anchorCount: Int = 0,
    val matchedReturnAnchorCount: Int = 0,
    val receipt: VerifiedProjectionContinuityReceipt? = null,
    val diagnosticDetail: String = "",
) {
    override fun toString(): String =
        "ContinuityStepOutcome(ok=$ok, stage=$stage, errorCode=$errorCode, actionsAllowed=$actionsAllowed, " +
            "verified=$verified, anchorCount=$anchorCount, matchedReturnAnchorCount=$matchedReturnAnchorCount, " +
            "receipt=$receipt)"
}

class WeChatProjectionContinuityProof(
    private val config: ContinuitySessionConfig,
) {
    private val boundedTtlMs: Long =
        config.ttlMs.coerceIn(ContinuitySessionConfig.MIN_TTL_MS, ContinuitySessionConfig.MAX_TTL_MS)

    private var stage: ContinuityProofStage = ContinuityProofStage.NEED_PRIMARY_ME_TAB
    private var lastErrorCode: String = ""
    private var lastObservedAtMs: Long = config.startedAtMs
    private var taskId: Int = -1
    private var meWindowId: Int = -1
    private var chatWindowId: Int = -1
    private var chatInfoWindowId: Int = -1
    private var profileWindowId: Int = -1

    private data class MessageAnchor(
        val hash: String,
        val cleanLength: Int,
        val isGeneric: Boolean,
    )

    // Sensitive matching values live strictly inside private session memory and are cleared on exit;
    // diagnostic/step interfaces never expose raw chat text or titles.
    private var anchoredChatTitle: String = ""
    private var anchoredTitleHash: String = ""
    private var anchoredMessageAnchors: List<MessageAnchor> = emptyList()
    private var anchoredMessageHashes: Set<String> = emptySet()
    private var anchoredPairingCodeMatched: Boolean = false
    private var anchoredInboundConfirmed: Boolean = false
    private var provisionalStableContactId: String = ""
    private var provisionalStableContactIdHash: String = ""
    private var provisionalProfileDisplayTitle: String = ""
    private var provisionalProfileNickname: String = ""
    private var emittedReceipt: VerifiedProjectionContinuityReceipt? = null

    init {
        val bindErr = config.bindingSnapshot.validationError()
        val invalidInit = config.flowId.isBlank() ||
            config.epoch < 0L ||
            config.boundPrimaryWechatId.trim().isBlank() ||
            config.projectionSessionId.isBlank() ||
            bindErr != null ||
            (config.role == ContactVerificationRole.MANAGER && config.pairingCode.trim().length < 4)
        if (invalidInit) {
            invalidate(bindErr?.first ?: "INVALID_SESSION_CONFIG")
        }
    }

    fun currentStage(): ContinuityProofStage = stage
    fun lastErrorCode(): String = lastErrorCode
    fun allowAutomationAction(): Boolean = false

    fun checkPrecondition(env: ContinuityEnvironmentSnapshot): ContinuityStepOutcome {
        val err = validateEnvironment(env)
        if (err != null) return failAndInvalidate(err)
        lastObservedAtMs = maxOf(lastObservedAtMs, env.nowMs)
        return ContinuityStepOutcome(
            ok = true,
            stage = stage,
            actionsAllowed = false,
            verified = stage == ContinuityProofStage.VERIFIED,
            anchorCount = anchoredMessageHashes.size,
        )
    }

    fun step(
        env: ContinuityEnvironmentSnapshot,
        ocrBlocks: List<OcrLineBlock>,
    ): ContinuityStepOutcome {
        if (stage == ContinuityProofStage.INVALIDATED) {
            return outcome(ok = false, err = lastErrorCode.ifBlank { "SESSION_INVALIDATED" })
        }
        if (stage == ContinuityProofStage.VERIFIED) {
            return outcome(ok = false, err = "SESSION_ALREADY_COMPLETED")
        }

        val envErr = validateEnvironment(env)
        if (envErr != null) {
            return failAndInvalidate(envErr, envFailureDiag(envErr))
        }
        lastObservedAtMs = maxOf(lastObservedAtMs, env.nowMs)

        val effectiveWinId = resolveEffectiveWindowId(env)
        if (effectiveWinId <= 0) {
            return failAndInvalidate("WINDOW_ID_REQUIRED", envFailureDiag("WINDOW_ID_REQUIRED"))
        }

        WeChatChatBackfillVerifier.detectOcrContextBlock(ocrBlocks)?.let { (code, _) ->
            return failAndInvalidate(code, contextFailureDiag(code))
        }

        return when (stage) {
            ContinuityProofStage.NEED_PRIMARY_ME_TAB -> handleMeTab(env, effectiveWinId, ocrBlocks)
            ContinuityProofStage.NEED_PRIVATE_CHAT -> handlePrivateChat(env, effectiveWinId, ocrBlocks)
            ContinuityProofStage.NEED_CHAT_INFO -> handleChatInfo(env, effectiveWinId, ocrBlocks)
            ContinuityProofStage.NEED_CONTACT_PROFILE -> handleContactProfile(env, effectiveWinId, ocrBlocks)
            ContinuityProofStage.NEED_RETURN_CHAT_INFO -> handleReturnChatInfo(env, effectiveWinId, ocrBlocks)
            ContinuityProofStage.NEED_RETURN_PRIVATE_CHAT -> handleReturnPrivateChat(env, effectiveWinId, ocrBlocks)
            ContinuityProofStage.VERIFIED, ContinuityProofStage.INVALIDATED ->
                outcome(ok = false, err = "SESSION_TERMINAL")
        }
    }

    private fun handleMeTab(
        env: ContinuityEnvironmentSnapshot,
        winId: Int,
        ocrBlocks: List<OcrLineBlock>,
    ): ContinuityStepOutcome {
        activityClassRejection(env.observedActivity, expectedSimpleNames = setOf("LauncherUI"))?.let {
            return failAndInvalidate(it, envFailureDiag(activityRejectionDiagCode(env.observedActivity)))
        }
        val meRes = WeChatChatBackfillVerifier.verifyMeTabFromOcr(ocrBlocks, config.boundPrimaryWechatId.trim())
        if (!meRes.ok) {
            val err = meRes.errorCode.ifBlank { "NOT_ME_TAB_SCREEN" }
            val diag = if (BuildConfig.DEBUG) {
                WeChatChatBackfillVerifier.diagnoseMeTabFailure(
                    blocks = ocrBlocks,
                    errorCode = err,
                    expectedWechatId = config.boundPrimaryWechatId.trim(),
                )
            } else {
                ""
            }
            val hardErr = meRes.errorCode in setOf("IN_APP_ACCOUNT_SWITCHED", "IN_APP_ACCOUNT_SWITCH_UI", "WECHAT_ACCOUNT_MISMATCH")
            return if (hardErr) {
                failAndInvalidate(meRes.errorCode, diag)
            } else {
                outcome(ok = false, err = err, diag = diag)
            }
        }
        if (meRes.observedWechatId != config.boundPrimaryWechatId.trim()) {
            val diag = if (BuildConfig.DEBUG) {
                WeChatChatBackfillVerifier.diagnoseMeTabFailure(
                    blocks = ocrBlocks,
                    errorCode = "WECHAT_ACCOUNT_MISMATCH",
                    expectedWechatId = config.boundPrimaryWechatId.trim(),
                )
            } else {
                ""
            }
            return failAndInvalidate("WECHAT_ACCOUNT_MISMATCH", diag)
        }
        if (env.taskId > 0) {
            taskId = env.taskId
        }
        meWindowId = winId
        stage = ContinuityProofStage.NEED_PRIVATE_CHAT
        lastErrorCode = ""
        return outcome(ok = true)
    }

    private fun handlePrivateChat(
        env: ContinuityEnvironmentSnapshot,
        winId: Int,
        ocrBlocks: List<OcrLineBlock>,
    ): ContinuityStepOutcome {
        val managerMode = config.role == ContactVerificationRole.MANAGER
        fun failChat(code: String): ContinuityStepOutcome = failAndInvalidate(
            code,
            if (BuildConfig.DEBUG) {
                WeChatChatBackfillVerifier.diagnosePrivateChatFailure(
                    blocks = ocrBlocks,
                    errorCode = code,
                    conservativeManagerMode = managerMode,
                )
            } else {
                ""
            },
        )
        activityClassRejection(env.observedActivity, expectedSimpleNames = setOf("LauncherUI"))?.let {
            return failAndInvalidate(it, envFailureDiag(activityRejectionDiagCode(env.observedActivity)))
        }
        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
            blocks = ocrBlocks,
            conservativeManagerMode = managerMode,
        )
        if (!parsed.ok) {
            if (parsed.isGroupDetected) return failChat("GROUP_CHAT_FORBIDDEN")
            if (parsed.errorCode in HARD_CONTEXT_BLOCK_CODES) return failChat(parsed.errorCode)
            return failChat(parsed.errorCode.ifBlank { "NOT_IN_PRIVATE_CHAT" })
        }
        val chatTitle = parsed.observedHeaderTitle.trim()
        if (chatTitle.isBlank()) return failChat("CHAT_TITLE_MISSING")
        if (config.expectedTargetName.isNotBlank() &&
            !WeChatInAppAccountDetector.titlesMatch(chatTitle, config.expectedTargetName)
        ) {
            return failChat("CHAT_TITLE_MISMATCH")
        }

        val anchorRes = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(ocrBlocks)
        if (!anchorRes.isPrivateChat || anchorRes.isGroup) {
            return failChat(if (anchorRes.isGroup) "GROUP_CHAT_FORBIDDEN" else "NOT_IN_PRIVATE_CHAT")
        }
        val expectedCode = config.pairingCode.trim().uppercase(Locale.ROOT)
        val observedCode = anchorRes.inboundPairingCode
            .ifBlank { env.verifiedNotificationPairingCode.trim().uppercase(Locale.ROOT) }
        if (config.role == ContactVerificationRole.MANAGER) {
            if (expectedCode.isBlank() || observedCode != expectedCode) {
                return failChat("PAIRING_CODE_MISMATCH_OR_MISSING")
            }
            anchoredPairingCodeMatched = true
        }

        val anchors = extractMessageAnchors(parsed)
        if (anchors.isEmpty()) {
            return failChat("CHAT_ANCHOR_INSUFFICIENT")
        }

        chatWindowId = winId
        if (env.taskId > 0 && taskId <= 0) {
            taskId = env.taskId
        }
        anchoredChatTitle = chatTitle
        anchoredTitleHash = sha256Short(normalizeForHash(chatTitle))
        anchoredMessageAnchors = anchors
        anchoredMessageHashes = anchors.map { it.hash }.toSet()
        anchoredInboundConfirmed = parsed.items.any {
            it.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND && it.hasCorroboratedConfidence
        }
        stage = ContinuityProofStage.NEED_CHAT_INFO
        lastErrorCode = ""
        return outcome(ok = true)
    }

    private fun handleChatInfo(
        env: ContinuityEnvironmentSnapshot,
        winId: Int,
        ocrBlocks: List<OcrLineBlock>,
    ): ContinuityStepOutcome {
        fun failInfo(code: String): ContinuityStepOutcome = failAndInvalidate(
            code,
            if (BuildConfig.DEBUG) {
                WeChatChatBackfillVerifier.diagnoseSingleChatInfoFailure(ocrBlocks, code)
            } else {
                ""
            },
        )
        activityClassRejection(env.observedActivity, expectedSimpleNames = setOf("SingleChatInfoUI"))?.let {
            return failAndInvalidate(it, envFailureDiag(activityRejectionDiagCode(env.observedActivity)))
        }
        if (winId == chatWindowId) {
            return failInfo("WINDOW_NOT_ADVANCED_TO_CHAT_INFO")
        }
        val infoErr = validateSingleChatInfoOcr(ocrBlocks)
        if (infoErr != null) {
            return failInfo(infoErr)
        }
        chatInfoWindowId = winId
        stage = ContinuityProofStage.NEED_CONTACT_PROFILE
        lastErrorCode = ""
        return outcome(ok = true)
    }

    private fun handleContactProfile(
        env: ContinuityEnvironmentSnapshot,
        winId: Int,
        ocrBlocks: List<OcrLineBlock>,
    ): ContinuityStepOutcome {
        fun failProfile(code: String): ContinuityStepOutcome = failAndInvalidate(
            code,
            if (BuildConfig.DEBUG) {
                WeChatChatBackfillVerifier.diagnoseContactProfileFailure(ocrBlocks, code)
            } else {
                ""
            },
        )
        activityClassRejection(env.observedActivity, expectedSimpleNames = setOf("ContactInfoUI"))?.let {
            return failAndInvalidate(it, envFailureDiag(activityRejectionDiagCode(env.observedActivity)))
        }
        if (winId == chatWindowId || winId == chatInfoWindowId) {
            return failProfile("WINDOW_NOT_ADVANCED_TO_PROFILE")
        }
        val profile = WeChatChatBackfillVerifier.detectContactProfileFromOcr(
            blocks = ocrBlocks,
            ownWechatId = config.boundPrimaryWechatId.trim(),
        )
        if (!profile.found || profile.isOwnAccount) {
            return failProfile(profile.errorCode.ifBlank { "CONTACT_PROFILE_INVALID" })
        }
        if (config.expectedStableContactId.isNotBlank() &&
            profile.wechatId != config.expectedStableContactId.trim()
        ) {
            return failProfile("CONTACT_WECHAT_ID_MISMATCH")
        }
        if (config.pairingCode.isNotBlank() &&
            profile.wechatId.equals(config.pairingCode.trim(), ignoreCase = true)
        ) {
            return failProfile("STABLE_CONTACT_EVIDENCE_INVALID")
        }
        val titleMatch = WeChatInAppAccountDetector.titlesMatch(profile.displayTitle, anchoredChatTitle) ||
            (profile.nickname.isNotBlank() && WeChatInAppAccountDetector.titlesMatch(profile.nickname, anchoredChatTitle))
        if (!titleMatch) {
            return failProfile("CONTACT_PROFILE_TITLE_MISMATCH")
        }
        if (config.expectedTargetName.isNotBlank()) {
            val targetMatch = WeChatInAppAccountDetector.titlesMatch(profile.displayTitle, config.expectedTargetName) ||
                (profile.nickname.isNotBlank() && WeChatInAppAccountDetector.titlesMatch(profile.nickname, config.expectedTargetName))
            if (!targetMatch) {
                return failProfile("CONTACT_PROFILE_TARGET_MISMATCH")
            }
        }
        profileWindowId = winId
        provisionalStableContactId = profile.wechatId
        provisionalStableContactIdHash = sha256Short(profile.wechatId)
        provisionalProfileDisplayTitle = profile.displayTitle.trim()
        provisionalProfileNickname = profile.nickname.trim()
        stage = ContinuityProofStage.NEED_RETURN_CHAT_INFO
        lastErrorCode = ""
        return outcome(ok = true)
    }

    private fun handleReturnChatInfo(
        env: ContinuityEnvironmentSnapshot,
        winId: Int,
        ocrBlocks: List<OcrLineBlock>,
    ): ContinuityStepOutcome {
        fun failReturnInfo(code: String): ContinuityStepOutcome = failAndInvalidate(
            code,
            if (BuildConfig.DEBUG) {
                WeChatChatBackfillVerifier.diagnoseSingleChatInfoFailure(ocrBlocks, code)
            } else {
                ""
            },
        )
        activityClassRejection(env.observedActivity, expectedSimpleNames = setOf("SingleChatInfoUI"))?.let {
            return failAndInvalidate(it, envFailureDiag(activityRejectionDiagCode(env.observedActivity)))
        }
        if (winId != chatInfoWindowId || winId == profileWindowId || winId == chatWindowId) {
            return failReturnInfo("RETURN_CHAT_INFO_WINDOW_MISMATCH")
        }
        val infoErr = validateSingleChatInfoOcr(ocrBlocks)
        if (infoErr != null) {
            return failReturnInfo(infoErr)
        }
        stage = ContinuityProofStage.NEED_RETURN_PRIVATE_CHAT
        lastErrorCode = ""
        return outcome(ok = true)
    }

    private fun handleReturnPrivateChat(
        env: ContinuityEnvironmentSnapshot,
        winId: Int,
        ocrBlocks: List<OcrLineBlock>,
    ): ContinuityStepOutcome {
        val managerMode = config.role == ContactVerificationRole.MANAGER
        fun failReturnChat(
            code: String,
            overlapDetail: WeChatChatBackfillVerifier.PrivateChatFailureDetail? = null,
        ): ContinuityStepOutcome = failAndInvalidate(
            code,
            if (BuildConfig.DEBUG) {
                WeChatChatBackfillVerifier.diagnosePrivateChatFailure(
                    blocks = ocrBlocks,
                    errorCode = code,
                    conservativeManagerMode = managerMode,
                    returnOverlapDetail = overlapDetail,
                )
            } else {
                ""
            },
        )
        activityClassRejection(env.observedActivity, expectedSimpleNames = setOf("LauncherUI"))?.let {
            return failAndInvalidate(it, envFailureDiag(activityRejectionDiagCode(env.observedActivity)))
        }
        if (winId != chatWindowId) {
            return failReturnChat("RETURN_CHAT_WINDOW_MISMATCH")
        }
        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
            blocks = ocrBlocks,
            conservativeManagerMode = managerMode,
        )
        if (!parsed.ok) {
            return failReturnChat(if (parsed.isGroupDetected) "GROUP_CHAT_FORBIDDEN" else parsed.errorCode.ifBlank { "NOT_IN_PRIVATE_CHAT" })
        }
        val returnTitle = parsed.observedHeaderTitle.trim()
        if (returnTitle.isBlank() ||
            sha256Short(normalizeForHash(returnTitle)) != anchoredTitleHash ||
            !WeChatInAppAccountDetector.titlesMatch(returnTitle, anchoredChatTitle)
        ) {
            return failReturnChat("RETURN_CHAT_TITLE_MISMATCH")
        }
        if (config.role == ContactVerificationRole.MANAGER) {
            if (!anchoredPairingCodeMatched) return failReturnChat("PAIRING_CODE_MISMATCH_OR_MISSING")
            val expectedCode = config.pairingCode.trim().uppercase(Locale.ROOT)
            val returnAnchor = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(ocrBlocks)
            if (returnAnchor.inboundPairingCode.isNotBlank() && returnAnchor.inboundPairingCode != expectedCode) {
                return failReturnChat("RETURN_PAIRING_CODE_MISMATCH")
            }
        }
        val returnHashes = extractMessageAnchorHashes(parsed)
        val matchedAnchors = anchoredMessageAnchors.filter { it.hash in returnHashes }
        val distinctiveMatches = matchedAnchors.filter { !it.isGeneric && it.cleanLength >= 4 }
        // Even multiple overlapping anchors require at least one conversation-distinguishing non-generic phrase.
        val hasStrongDistinctiveOverlap =
            distinctiveMatches.isNotEmpty() && (
                matchedAnchors.size >= 2 ||
                    distinctiveMatches.any { it.cleanLength >= 6 } ||
                    anchoredMessageAnchors.size == 1
                )
        if (!hasStrongDistinctiveOverlap) {
            val overlapDetail = when {
                returnHashes.isEmpty() -> WeChatChatBackfillVerifier.PrivateChatFailureDetail.RETURN_NO_QUALIFYING_ANCHORS
                matchedAnchors.isEmpty() -> WeChatChatBackfillVerifier.PrivateChatFailureDetail.RETURN_ZERO_OVERLAP
                distinctiveMatches.isEmpty() -> WeChatChatBackfillVerifier.PrivateChatFailureDetail.RETURN_GENERIC_ONLY_OVERLAP
                else -> WeChatChatBackfillVerifier.PrivateChatFailureDetail.RETURN_WEAK_DISTINCTIVE_OVERLAP
            }
            return failReturnChat("CHAT_MESSAGE_ANCHOR_MISMATCH", overlapDetail = overlapDetail)
        }
        val overlapCount = matchedAnchors.size

        val stableId = provisionalStableContactId
        val stableHash = provisionalStableContactIdHash
        if (stableId.isBlank() || stableHash.isBlank()) {
            return failAndInvalidate("PROVISIONAL_PROFILE_MISSING")
        }
        val expectedStableId = config.expectedStableContactId.trim()
        if (expectedStableId.isNotEmpty() && stableId != expectedStableId) {
            return failAndInvalidate("CONTACT_WECHAT_ID_MISMATCH")
        }
        val returnInboundConfirmed = parsed.items.any {
            it.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND && it.hasCorroboratedConfidence
        }
        val finalInboundConfirmed = anchoredInboundConfirmed || returnInboundConfirmed
        val resolvedProfileTitle = provisionalProfileDisplayTitle.ifBlank { anchoredChatTitle }
        val resolvedProfileNickname = provisionalProfileNickname

        val receipt = VerifiedProjectionContinuityReceipt(
            verificationId = "vcp_${config.flowId}_${config.epoch}",
            flowId = config.flowId,
            role = config.role,
            epoch = config.epoch,
            projectionSessionId = config.projectionSessionId,
            subscriptionId = config.bindingSnapshot.cleanSubscriptionId,
            bindingVersion = config.bindingSnapshot.validBindingVersion,
            primaryWechatIdHash = sha256Short(config.boundPrimaryWechatId.trim()),
            stableContactId = stableId,
            stableContactIdHash = stableHash,
            chatWindowId = chatWindowId,
            chatInfoWindowId = chatInfoWindowId,
            profileWindowId = profileWindowId,
            anchoredMessageCount = anchoredMessageHashes.size,
            matchedReturnAnchorCount = overlapCount,
            verifiedAtMs = env.nowMs,
            contactDisplayName = anchoredChatTitle,
            contactProfileTitle = resolvedProfileTitle,
            contactProfileNickname = resolvedProfileNickname,
            inboundConfirmed = finalInboundConfirmed,
        )
        emittedReceipt = receipt
        provisionalStableContactId = ""
        provisionalStableContactIdHash = ""
        provisionalProfileDisplayTitle = ""
        provisionalProfileNickname = ""
        anchoredChatTitle = ""
        anchoredInboundConfirmed = false
        stage = ContinuityProofStage.VERIFIED
        lastErrorCode = ""
        return ContinuityStepOutcome(
            ok = true,
            stage = stage,
            actionsAllowed = false,
            verified = true,
            anchorCount = anchoredMessageHashes.size,
            matchedReturnAnchorCount = overlapCount,
            receipt = receipt,
        )
    }

    private fun validateEnvironment(env: ContinuityEnvironmentSnapshot): String? {
        if (stage == ContinuityProofStage.INVALIDATED) {
            return lastErrorCode.ifBlank { "SESSION_INVALIDATED" }
        }
        if (env.nowMs < config.startedAtMs || (env.nowMs - config.startedAtMs) > boundedTtlMs) {
            return "SESSION_EXPIRED"
        }
        if (env.nowMs < lastObservedAtMs) {
            return "TIMESTAMP_REGRESSION"
        }
        if (env.flowId != config.flowId ||
            env.role != config.role ||
            env.epoch != config.epoch ||
            !env.bindingSnapshot.matches(config.bindingSnapshot)
        ) {
            return "SESSION_CONTEXT_MISMATCH"
        }
        if (env.scopeSignals.projectionSessionId != config.projectionSessionId ||
            env.scopeSignals.projectionStopped ||
            !env.scopeSignals.projectionActive
        ) {
            return "PROJECTION_STOPPED_OR_CHANGED"
        }
        if (env.scopeSignals.unexpectedResizeObserved) {
            return "MULTI_WINDOW_OR_RESIZE_FORBIDDEN"
        }
        if (env.scopeSignals.targetDisappearedObserved || !env.scopeSignals.capturedContentVisible) {
            return "SHARED_TASK_NOT_VISIBLE"
        }
        if (env.scopeSignals.selectorPromptFlowId != config.flowId ||
            env.scopeSignals.selectorPromptEpoch != config.epoch ||
            !env.scopeSignals.isSingleAppScopePositivelyConfirmed()
        ) {
            return "SINGLE_APP_SCOPE_UNCONFIRMED"
        }
        if (!env.screenInteractive || env.deviceLocked) {
            return "SCREEN_LOCKED"
        }
        if (env.taskId > 0 && taskId > 0 && env.taskId != taskId) {
            return "TASK_ID_MISMATCH"
        }
        if (env.dualAppChooserActive ||
            env.osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(env.windowTitle)
        ) {
            return "CLONE_OR_CHOOSER_FORBIDDEN"
        }
        if (!WeChatInAppAccountDetector.isWeChatPackage(env.observedPkg)) {
            return "NON_WECHAT_FOREGROUND"
        }
        if (env.observedActivity.isBlank()) {
            return "OBSERVED_ACTIVITY_REQUIRED"
        }

        val visible = env.visibleWindows
        if (visible.isEmpty()) {
            return "VISIBLE_WINDOW_REQUIRED"
        }
        if (visible.any {
                it.osWindowUserMatchPrimary == false ||
                    WeChatInAppAccountDetector.hasCloneTitleMarker(it.windowTitle)
            }
        ) {
            return "CLONE_OR_CHOOSER_FORBIDDEN"
        }
        if (visible.any { it.isDialog }) {
            return "OVERLAY_DIALOG_FORBIDDEN"
        }
        if (visible.size > 1) {
            return "MULTIPLE_OR_OVERLAY_WINDOWS_FORBIDDEN"
        }
        val single = visible.single()
        if (single.windowId <= 0) {
            return "WINDOW_ID_REQUIRED"
        }
        if (single.pkg.isNotBlank() && !WeChatInAppAccountDetector.isWeChatPackage(single.pkg)) {
            return "NON_WECHAT_FOREGROUND"
        }
        // Contradiction check (qapicker scenario 18): input windowId != sole visible positive WeChat windowId.
        if (env.reportedWindowId > 0 && single.windowId != env.reportedWindowId) {
            return "WINDOW_ID_CONTRADICTION"
        }
        if (!single.isActive && !single.isFocused) {
            return "WINDOW_NOT_ACTIVE_OR_FOCUSED"
        }
        return null
    }

    private fun resolveEffectiveWindowId(env: ContinuityEnvironmentSnapshot): Int {
        val visibleWinId = env.visibleWindows.singleOrNull()?.windowId ?: -1
        return when {
            env.reportedWindowId > 0 -> env.reportedWindowId
            visibleWinId > 0 -> visibleWinId
            else -> -1
        }
    }

    private fun activityClassRejection(
        observedActivity: String,
        expectedSimpleNames: Set<String>,
    ): String? {
        val raw = observedActivity.trim()
        if (raw.isEmpty()) return "OBSERVED_ACTIVITY_REQUIRED"
        val simple = raw.substringAfterLast('.')
        if (simple.contains("Chatroom", ignoreCase = true) ||
            simple.contains("Room", ignoreCase = true)
        ) {
            return "GROUP_CHAT_FORBIDDEN"
        }
        if (simple.contains("FTS", ignoreCase = true) ||
            simple.contains("Search", ignoreCase = true)
        ) {
            return "SEARCH_OR_LIST_FORBIDDEN"
        }
        return if (simple in expectedSimpleNames) null else "UNEXPECTED_ACTIVITY_ORDER"
    }

    private fun validateSingleChatInfoOcr(blocks: List<OcrLineBlock>): String? {
        if (blocks.isEmpty()) return "OCR_TEXT_EMPTY"
        val rawTexts = blocks.mapNotNull { it.text.trim().takeIf(String::isNotEmpty) }
        if (rawTexts.any { t -> GROUP_INFO_MARKERS.any { t.contains(it) } }) {
            return "GROUP_CHAT_FORBIDDEN"
        }
        val highConfidenceTexts = blocks.mapNotNull { b ->
            WeChatChatBackfillVerifier.resolveHighConfidenceLayoutText(b, SINGLE_CHAT_INFO_LANDMARKS)
                ?: b.text.trim().takeIf {
                    WeChatChatBackfillVerifier.hasValidHighConfidence(b.confidence) && it.isNotEmpty()
                }
        }
        if (highConfidenceTexts.isEmpty()) return "OCR_LOW_CONFIDENCE"
        if (highConfidenceTexts.any { t -> GROUP_INFO_MARKERS.any { t.contains(it) } }) {
            return "GROUP_CHAT_FORBIDDEN"
        }
        if (highConfidenceTexts.any { t ->
                t.startsWith("微信号：") || t.startsWith("微信号:") || t == "发消息" || t == "朋友权限"
            }
        ) {
            return "NOT_SINGLE_CHAT_INFO"
        }
        val bottomTabs = blocks.count { b ->
            b.boundsNorm.size == 4 && b.boundsNorm[1] >= 860 && b.text.trim() in setOf("微信", "通讯录", "发现", "我")
        }
        if (bottomTabs >= 2) return "RETURNED_TO_CHAT_LIST"

        val hits = SINGLE_CHAT_INFO_LANDMARKS.count { mark ->
            highConfidenceTexts.any { it.contains(mark) }
        }
        return if (hits >= 2) null else "NOT_SINGLE_CHAT_INFO"
    }

    private fun extractMessageAnchors(parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen): List<MessageAnchor> {
        val seen = LinkedHashSet<String>()
        val anchors = ArrayList<MessageAnchor>()
        for (item in parsed.items) {
            if (!item.hasCorroboratedConfidence) continue
            if (item.side != WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND &&
                item.side != WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF
            ) {
                continue
            }
            val clean = normalizeForHash(item.resolvedAnchorText())
            if (clean.length < 2) continue
            val hash = sha256Short("${item.side.name}:$clean")
            if (!seen.add(hash)) continue
            val stripped = clean.trim(' ', '，', ',', '。', '.', '！', '!', '？', '?', '～', '~')
            val isGeneric = item.msgType != "text" ||
                clean in GENERIC_CHAT_PHRASES ||
                stripped in GENERIC_CHAT_PHRASES ||
                clean.length <= 3 ||
                stripped.all { it.isDigit() || it == ':' || it == '-' }
            anchors.add(MessageAnchor(hash = hash, cleanLength = clean.length, isGeneric = isGeneric))
        }
        return anchors
    }

    private fun extractMessageAnchorHashes(parsed: WeChatChatBackfillVerifier.ParsedPrivateChatScreen): Set<String> =
        extractMessageAnchors(parsed).mapTo(LinkedHashSet()) { it.hash }

    private enum class ContinuityEnvDiagDetail {
        SESSION_INVALIDATED,
        SESSION_EXPIRED,
        TIMESTAMP_REGRESSION,
        SESSION_CONTEXT_MISMATCH,
        PROJECTION_STOPPED_OR_CHANGED,
        MULTI_WINDOW_OR_RESIZE_FORBIDDEN,
        SHARED_TASK_NOT_VISIBLE,
        SINGLE_APP_SCOPE_UNCONFIRMED,
        SCREEN_LOCKED,
        TASK_ID_MISMATCH,
        CLONE_OR_CHOOSER_FORBIDDEN,
        NON_WECHAT_FOREGROUND,
        OBSERVED_ACTIVITY_REQUIRED,
        VISIBLE_WINDOW_REQUIRED,
        OVERLAY_DIALOG_FORBIDDEN,
        MULTIPLE_OR_OVERLAY_WINDOWS_FORBIDDEN,
        WINDOW_ID_REQUIRED,
        WINDOW_ID_CONTRADICTION,
        WINDOW_NOT_ACTIVE_OR_FOCUSED,
        ACTIVITY_EMPTY,
        ACTIVITY_GROUP_OR_ROOM,
        ACTIVITY_SEARCH_OR_LIST,
        ACTIVITY_MISMATCH,
        ENV_CHECK_FAILED,
    }

    private enum class ContinuityContextDiagDetail {
        IN_APP_ACCOUNT_SWITCH_UI,
        DUAL_APP_CHOOSER_ACTIVE,
        CONTEXT_BLOCKED,
    }

    private fun envFailureDiag(code: String): String {
        if (!BuildConfig.DEBUG) return ""
        val detail = when (code) {
            "SESSION_INVALIDATED" -> ContinuityEnvDiagDetail.SESSION_INVALIDATED
            "SESSION_EXPIRED" -> ContinuityEnvDiagDetail.SESSION_EXPIRED
            "TIMESTAMP_REGRESSION" -> ContinuityEnvDiagDetail.TIMESTAMP_REGRESSION
            "SESSION_CONTEXT_MISMATCH" -> ContinuityEnvDiagDetail.SESSION_CONTEXT_MISMATCH
            "PROJECTION_STOPPED_OR_CHANGED" -> ContinuityEnvDiagDetail.PROJECTION_STOPPED_OR_CHANGED
            "MULTI_WINDOW_OR_RESIZE_FORBIDDEN" -> ContinuityEnvDiagDetail.MULTI_WINDOW_OR_RESIZE_FORBIDDEN
            "SHARED_TASK_NOT_VISIBLE" -> ContinuityEnvDiagDetail.SHARED_TASK_NOT_VISIBLE
            "SINGLE_APP_SCOPE_UNCONFIRMED" -> ContinuityEnvDiagDetail.SINGLE_APP_SCOPE_UNCONFIRMED
            "SCREEN_LOCKED" -> ContinuityEnvDiagDetail.SCREEN_LOCKED
            "TASK_ID_MISMATCH" -> ContinuityEnvDiagDetail.TASK_ID_MISMATCH
            "CLONE_OR_CHOOSER_FORBIDDEN" -> ContinuityEnvDiagDetail.CLONE_OR_CHOOSER_FORBIDDEN
            "NON_WECHAT_FOREGROUND" -> ContinuityEnvDiagDetail.NON_WECHAT_FOREGROUND
            "OBSERVED_ACTIVITY_REQUIRED" -> ContinuityEnvDiagDetail.OBSERVED_ACTIVITY_REQUIRED
            "VISIBLE_WINDOW_REQUIRED" -> ContinuityEnvDiagDetail.VISIBLE_WINDOW_REQUIRED
            "OVERLAY_DIALOG_FORBIDDEN" -> ContinuityEnvDiagDetail.OVERLAY_DIALOG_FORBIDDEN
            "MULTIPLE_OR_OVERLAY_WINDOWS_FORBIDDEN" -> ContinuityEnvDiagDetail.MULTIPLE_OR_OVERLAY_WINDOWS_FORBIDDEN
            "WINDOW_ID_REQUIRED" -> ContinuityEnvDiagDetail.WINDOW_ID_REQUIRED
            "WINDOW_ID_CONTRADICTION" -> ContinuityEnvDiagDetail.WINDOW_ID_CONTRADICTION
            "WINDOW_NOT_ACTIVE_OR_FOCUSED" -> ContinuityEnvDiagDetail.WINDOW_NOT_ACTIVE_OR_FOCUSED
            "ACTIVITY_EMPTY" -> ContinuityEnvDiagDetail.ACTIVITY_EMPTY
            "ACTIVITY_GROUP_OR_ROOM" -> ContinuityEnvDiagDetail.ACTIVITY_GROUP_OR_ROOM
            "ACTIVITY_SEARCH_OR_LIST" -> ContinuityEnvDiagDetail.ACTIVITY_SEARCH_OR_LIST
            "ACTIVITY_MISMATCH" -> ContinuityEnvDiagDetail.ACTIVITY_MISMATCH
            else -> ContinuityEnvDiagDetail.ENV_CHECK_FAILED
        }
        return "env_detail=${detail.name}"
    }

    private fun contextFailureDiag(code: String): String {
        if (!BuildConfig.DEBUG) return ""
        val detail = when (code) {
            "IN_APP_ACCOUNT_SWITCH_UI" -> ContinuityContextDiagDetail.IN_APP_ACCOUNT_SWITCH_UI
            "DUAL_APP_CHOOSER_ACTIVE" -> ContinuityContextDiagDetail.DUAL_APP_CHOOSER_ACTIVE
            else -> ContinuityContextDiagDetail.CONTEXT_BLOCKED
        }
        return "context_detail=${detail.name}"
    }

    private fun activityRejectionDiagCode(observedActivity: String): String {
        val raw = observedActivity.trim()
        if (raw.isEmpty()) return "ACTIVITY_EMPTY"
        val simple = raw.substringAfterLast('.')
        return when {
            simple.contains("Chatroom", ignoreCase = true) || simple.contains("Room", ignoreCase = true) ->
                "ACTIVITY_GROUP_OR_ROOM"
            simple.contains("FTS", ignoreCase = true) || simple.contains("Search", ignoreCase = true) ->
                "ACTIVITY_SEARCH_OR_LIST"
            else -> "ACTIVITY_MISMATCH"
        }
    }

    private fun failAndInvalidate(code: String, diag: String = ""): ContinuityStepOutcome {
        invalidate(code)
        return outcome(ok = false, err = lastErrorCode, diag = diag)
    }

    private fun invalidate(code: String) {
        stage = ContinuityProofStage.INVALIDATED
        lastErrorCode = code.ifBlank { "SESSION_INVALIDATED" }
        anchoredChatTitle = ""
        anchoredTitleHash = ""
        anchoredMessageAnchors = emptyList()
        anchoredMessageHashes = emptySet()
        anchoredPairingCodeMatched = false
        anchoredInboundConfirmed = false
        provisionalStableContactId = ""
        provisionalStableContactIdHash = ""
        provisionalProfileDisplayTitle = ""
        provisionalProfileNickname = ""
        emittedReceipt = null
    }

    private fun outcome(ok: Boolean, err: String = "", diag: String = ""): ContinuityStepOutcome = ContinuityStepOutcome(
        ok = ok,
        stage = stage,
        errorCode = err,
        actionsAllowed = false,
        verified = false,
        anchorCount = anchoredMessageHashes.size,
        matchedReturnAnchorCount = 0,
        receipt = null,
        diagnosticDetail = diag,
    )

    companion object {
        private val HARD_CONTEXT_BLOCK_CODES = setOf(
            "IN_APP_ACCOUNT_SWITCHED",
            "IN_APP_ACCOUNT_SWITCH_UI",
            "CLONE_WINDOW_FORBIDDEN",
        )
        private val GROUP_INFO_MARKERS = setOf(
            "群聊名称",
            "群公告",
            "群二维码",
            "我在本群的昵称",
            "群管理",
            "查看全部群成员",
        )
        private val SINGLE_CHAT_INFO_LANDMARKS = WeChatChatBackfillVerifier.SINGLE_CHAT_INFO_LANDMARKS
        private val GENERIC_CHAT_PHRASES = setOf(
            "好",
            "好的",
            "好哒",
            "好嘞",
            "收到",
            "嗯",
            "嗯嗯",
            "行",
            "可以",
            "明白",
            "了解",
            "谢谢",
            "感谢",
            "你好",
            "您好",
            "在吗",
            "在的",
            "稍等",
            "马上",
            "没事",
            "不客气",
            "ok",
            "okay",
            "yes",
            "no",
            "hi",
            "hello",
            "thanks",
            "thank you",
        )

        private fun normalizeForHash(text: String): String =
            text.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)

        private fun sha256Short(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }
    }
}
