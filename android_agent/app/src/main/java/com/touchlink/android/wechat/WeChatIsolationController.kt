package com.touchlink.android.wechat

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.os.Build
import android.os.Process
import android.os.UserManager
import android.provider.Settings
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.UiTreeSnapshot
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.net.WeChatCsBindingInfo
import org.json.JSONObject

object WeChatIsolationController {
    val engine = WeChatGuardEngine()
    val liveEngine = WeChatLiveReceptionEngine()

    private val managedLock = Any()

    @Volatile
    private var activeManagedProfile: WeChatManagedProfileState = WeChatManagedProfileState()

    @Volatile
    private var lastManualSettings: AgentSettings? = null

    data class ManagedApplyOutcome(
        val accepted: Boolean,
        val changed: Boolean,
        val verificationReset: Boolean,
        val errorCode: String = "",
    )

    @Volatile
    private var eventForwarder: ((eventType: String, payload: JSONObject) -> Unit)? = null

    @Volatile
    private var contactVerifyListener: ((ContactVerificationResult) -> Unit)? = null

    @Volatile
    private var liveStateListener: ((LiveReceptionStepResult) -> Unit)? = null

    @Volatile
    private var scopedConsentResultListener: ((ScopedConsentClaimHandle) -> Unit)? = null

    @Volatile
    private var scopedContinuityInvalidationListener: ((code: String, reasonZh: String) -> Unit)? = null

    @Volatile
    private var scopedCaptureActiveProbe: (() -> Boolean)? = null
    private var liveWatchLoopStopProbe: (() -> Unit)? = null

    internal val scopedConsentManager = ScopedConsentPromptSessionManager()
    internal val programmaticSearchTracker = WeChatProgrammaticSearchTracker()

    @Volatile
    private var prepareFlowActive: Boolean = false

    @Volatile
    private var prepareResumeOnly: Boolean = false

    private var liveSessionEpoch: Long = 0L

    private var manualStopSeq: Long = 0L

    private var continuityStateEpoch: Long = 0L

    private var lastNotifiedInvalidationEpoch: Long = -1L

    private data class ContinuityInvalidationNotice(
        val code: String,
        val reasonZh: String,
        val epochAtReset: Long,
    )

    private fun buildContinuityInvalidationNoticeLocked(
        code: String,
        reasonZh: String,
    ): ContinuityInvalidationNotice? {
        if (lastNotifiedInvalidationEpoch == continuityStateEpoch) {
            return null
        }
        lastNotifiedInvalidationEpoch = continuityStateEpoch
        return ContinuityInvalidationNotice(
            code = code,
            reasonZh = reasonZh,
            epochAtReset = continuityStateEpoch,
        )
    }

    private fun dispatchContinuityInvalidation(notice: ContinuityInvalidationNotice?) {
        if (notice == null) return
        val shouldInvoke = synchronized(managedLock) {
            continuityStateEpoch == notice.epochAtReset
        }
        if (!shouldInvoke) return
        scopedContinuityInvalidationListener?.invoke(notice.code, notice.reasonZh)
    }

    private var prepareFlowDepth: Int = 0

    // Guard callbacks can already hold the engine lock. Heartbeat updates take managedLock
    // then enter the engine, so this single volatile flag must be read without managedLock.
    // Depth changes and compound state checks remain serialized by managedLock.
    fun isPrepareFlowActive(): Boolean = prepareFlowActive

    fun currentSessionEpoch(): Long = synchronized(managedLock) { liveSessionEpoch }

    fun currentManualStopSeq(): Long = synchronized(managedLock) { manualStopSeq }

    fun isManuallyStoppedSince(seq: Long): Boolean = synchronized(managedLock) { manualStopSeq != seq }

    fun setPrepareFlowActive(active: Boolean) = synchronized(managedLock) {
        if (active) {
            prepareFlowDepth++
            prepareFlowActive = true
        } else {
            if (prepareFlowDepth > 0) prepareFlowDepth--
            if (prepareFlowDepth == 0) {
                prepareFlowActive = false
                prepareResumeOnly = false
                engine.revokePrepareWindowTransition()
                programmaticSearchTracker.clear()
            }
        }
    }

    fun finishControlledPrepareSwitch(succeeded: Boolean) {
        synchronized(managedLock) {
            prepareFlowDepth = 0
            prepareFlowActive = false
            prepareResumeOnly = false
            engine.revokePrepareWindowTransition()
            programmaticSearchTracker.clear()
        }
        if (!succeeded) {
            liveEngine.clearSwitchCheckpoints()
        }
    }

    internal data class ControlledSwitchOutOutcome(
        val ok: Boolean,
        val errorCode: String = "",
        val previousContact: VerifiedContactSession? = null,
        val previousLiveIdentity: WeChatLiveReceptionEngine.LiveReceptionIdentity? = null,
    )

    internal fun prepareControlledSwitchOut(
        expectedLiveIdentity: WeChatLiveReceptionEngine.LiveReceptionIdentity,
        expectedPrimaryWechatId: String,
        expectedSubscriptionId: String,
        expectedBindingVersion: Int,
        deviceId: String,
        nowMs: Long,
        reasonZh: String,
        isExternalUploadInFlight: () -> Boolean,
        stopLiveLoop: () -> Unit,
        extraPrecheck: (() -> String?)? = null,
        windowInput: WindowObservationInput? = null,
        resumeOnly: Boolean = false,
        targetStableContactId: String = "",
        targetRoleWire: String = "",
        targetDisplayName: String = "",
    ): ControlledSwitchOutOutcome {
        var liveSnapshotToPublish: LiveReceptionStepResult? = null
        val outcome = synchronized(managedLock) {
            if (prepareFlowActive) {
                return@synchronized ControlledSwitchOutOutcome(
                    ok = false,
                    errorCode = "BUSY",
                )
            }
            extraPrecheck?.invoke()?.let { err ->
                return@synchronized ControlledSwitchOutOutcome(
                    ok = false,
                    errorCode = err,
                )
            }
            if (!hasActiveManagedProfile(deviceId)) {
                return@synchronized ControlledSwitchOutOutcome(
                    ok = false,
                    errorCode = "MANAGED_PROFILE_REQUIRED",
                )
            }
            val managed = activeManagedProfile
            if (managed.subscriptionId != expectedSubscriptionId) {
                return@synchronized ControlledSwitchOutOutcome(
                    ok = false,
                    errorCode = "SUBSCRIPTION_MISMATCH",
                )
            }
            if (managed.bindingVersion != expectedBindingVersion) {
                return@synchronized ControlledSwitchOutOutcome(
                    ok = false,
                    errorCode = "BINDING_VERSION_MISMATCH",
                )
            }
            if (managed.wechatId != expectedPrimaryWechatId) {
                return@synchronized ControlledSwitchOutOutcome(
                    ok = false,
                    errorCode = "VERIFIED_WECHAT_ID_MISMATCH",
                )
            }
            val cfg = engine.getConfig()
            if (cfg.subscriptionId != expectedSubscriptionId ||
                cfg.bindingVersion != expectedBindingVersion ||
                cfg.boundWechatId.trim() != expectedPrimaryWechatId ||
                cfg.normalizedCsSlot() != "primary"
            ) {
                return@synchronized ControlledSwitchOutOutcome(
                    ok = false,
                    errorCode = "BINDING_IDENTITY_MISMATCH",
                )
            }
            val effectiveNowMs = maxOf(nowMs, engine.latestProofTimestampMs())
            if (engine.hasActiveOcrConsentSuspension(effectiveNowMs)) {
                return@synchronized ControlledSwitchOutOutcome(
                    ok = false,
                    errorCode = "CONSENT_DIALOG_ACTIVE",
                )
            }
            if (engine.hasActiveContinuityVerification()) {
                return@synchronized ControlledSwitchOutOutcome(
                    ok = false,
                    errorCode = "CONTINUITY_VERIFICATION_ACTIVE",
                )
            }
            val windowDraft = windowInput != null &&
                !WeChatInAppAccountDetector.isSearchScreenNodes(windowInput.nodes) &&
                windowInput.nodes.any { WeChatInAppAccountDetector.hasNonHintEditableDraft(it) }
            if (engine.hasRecentUserInput(effectiveNowMs) ||
                engine.hasActiveEditableDraft() ||
                windowInput?.imeVisible == true ||
                windowInput?.hasFocusedEditable == true ||
                windowDraft
            ) {
                return@synchronized ControlledSwitchOutOutcome(
                    ok = false,
                    errorCode = "USER_INPUT_ACTIVE",
                )
            }
            if (windowInput != null &&
                (engine.isOcrPrimaryVerified() || !WeChatInAppAccountDetector.hasReadableUiNodes(windowInput.nodes))
            ) {
                return@synchronized ControlledSwitchOutOutcome(
                    ok = false,
                    errorCode = "A11Y_NODES_EMPTY",
                )
            }
            val activeContact = engine.getActiveVerifiedContact(effectiveNowMs)
            if (activeContact == null ||
                activeContact.serverVerificationId.isBlank() ||
                activeContact.primaryWechatId != expectedPrimaryWechatId ||
                activeContact.stableContactId != expectedLiveIdentity.stableContactId ||
                activeContact.serverVerificationId != expectedLiveIdentity.serverVerificationId ||
                activeContact.role.liveWire() != expectedLiveIdentity.roleWire ||
                activeContact.subscriptionId != expectedSubscriptionId ||
                activeContact.bindingVersion != expectedBindingVersion
            ) {
                return@synchronized ControlledSwitchOutOutcome(
                    ok = false,
                    errorCode = "CONTROLLED_CHAT_REQUIRED",
                )
            }
            val followCheckReq = if (resumeOnly) {
                if (targetStableContactId == activeContact.stableContactId &&
                    targetRoleWire == activeContact.role.liveWire()
                ) {
                    val sameTargetTitleOk = WeChatInAppAccountDetector.titlesMatch(targetDisplayName, activeContact.displayTitle) ||
                        WeChatInAppAccountDetector.titlesMatch(targetDisplayName, activeContact.chatWindowTitle) ||
                        (activeContact.profileNickname.isNotBlank() &&
                            WeChatInAppAccountDetector.titlesMatch(targetDisplayName, activeContact.profileNickname))
                    if (!sameTargetTitleOk) {
                        return@synchronized ControlledSwitchOutOutcome(
                            ok = false,
                            errorCode = "FOLLOW_TARGET_MISMATCH",
                        )
                    }
                }
                WeChatLiveReceptionEngine.FollowTargetCheckRequest(
                    deviceId = deviceId,
                    subscriptionId = expectedSubscriptionId,
                    bindingVersion = expectedBindingVersion,
                    primaryWechatId = expectedPrimaryWechatId,
                    stableContactId = targetStableContactId,
                    roleWire = targetRoleWire,
                    displayName = targetDisplayName,
                    nowMs = nowMs,
                )
            } else {
                null
            }
            val switchRes = liveEngine.tryControlledSwitchOut(
                expectedIdentity = expectedLiveIdentity,
                isExternalUploadInFlight = isExternalUploadInFlight,
                reasonZh = reasonZh,
                checkpointInput = windowInput,
                checkpointContactSession = activeContact,
                checkpointManagedProfile = managed,
                checkpointIsOcrPrimaryVerified = engine.isOcrPrimaryVerified(),
                followTargetCheck = followCheckReq,
            )
            if (!switchRes.ok) {
                return@synchronized ControlledSwitchOutOutcome(
                    ok = false,
                    errorCode = switchRes.errorCode,
                    previousContact = activeContact,
                    previousLiveIdentity = switchRes.previousIdentity,
                )
            }
            prepareFlowActive = true
            prepareResumeOnly = resumeOnly
            programmaticSearchTracker.clear()
            liveSessionEpoch++
            engine.setLiveReceptionContinuity(false)
            engine.clearContactVerificationForPrepare()
            updateRuntimeVerification(engine.checkScreenshotAllowed(nowMs))
            liveSnapshotToPublish = liveEngine.snapshotState()
            ControlledSwitchOutOutcome(
                ok = true,
                previousContact = activeContact,
                previousLiveIdentity = switchRes.previousIdentity,
            )
        }
        if (outcome.ok) {
            stopLiveLoop()
            liveSnapshotToPublish?.let { snap ->
                AgentRuntime.setWechatLiveState(snap)
                liveStateListener?.invoke(snap)
            }
        }
        return outcome
    }

    fun clearContactVerificationForPrepare() = synchronized(managedLock) {
        engine.clearContactVerificationForPrepare()
        updateRuntimeVerification(engine.checkScreenshotAllowed())
    }

    fun stepContactVerificationForPrepare(windowInput: WindowObservationInput): ContactVerificationResult {
        val res = engine.stepContactVerification(windowInput)
        updateContactRuntimeState(res)
        return res
    }

    fun setNotificationForwarder(forwarder: ((eventType: String, payload: JSONObject) -> Unit)?) {
        eventForwarder = forwarder
    }

    fun setContactVerificationListener(listener: ((ContactVerificationResult) -> Unit)?) {
        contactVerifyListener = listener
    }

    fun setLiveStateListener(listener: ((LiveReceptionStepResult) -> Unit)?) {
        liveStateListener = listener
    }

    internal fun setScopedConsentResultListener(listener: ((ScopedConsentClaimHandle) -> Unit)?) {
        scopedConsentResultListener = listener
    }

    internal fun setScopedContinuityInvalidationListener(listener: ((code: String, reasonZh: String) -> Unit)?) {
        scopedContinuityInvalidationListener = listener
    }

    internal fun setScopedCaptureActiveProbe(probe: (() -> Boolean)?) {
        scopedCaptureActiveProbe = probe
    }

    internal fun setLiveWatchLoopStopProbe(probe: (() -> Unit)?) {
        liveWatchLoopStopProbe = probe
    }

    /**
     * A new (or cancelled) manual contact verification invalidates the previous contact receipt,
     * which liveEngine still references. Stop the old live session and watch loop up front so
     * scoped consent prompts cannot trigger a stale CONTACT_UNVERIFIED invalidation cascade.
     */
    fun resetLiveForContactVerificationStart(reasonZh: String = "重新发起联系人核验，已停止旧实时接待会话") {
        liveWatchLoopStopProbe?.invoke()
        val res = synchronized(managedLock) {
            liveSessionEpoch++
            liveEngine.clearSwitchCheckpoints()
            liveEngine.resetSession(
                reasonZh = reasonZh,
                preserveSwitchCheckpoints = false,
                clearHistoryScrollBlock = false,
            )
            engine.setLiveReceptionContinuity(false)
            liveEngine.snapshotState().also { AgentRuntime.setWechatLiveState(it) }
        }
        liveStateListener?.invoke(res)
        AgentRuntime.log("LIVE", reasonZh)
    }

    private fun isScopedConsentSurfaceWindow(windowInput: WindowObservationInput): Boolean {
        if (!engine.hasPendingContactVerification() &&
            !scopedConsentManager.hasAnyPendingPrompt() &&
            !engine.hasActiveContinuityVerification()
        ) {
            return false
        }
        if (windowInput.pkg.trim() == AgentAccessibilityService.OWN_PACKAGE &&
            (windowInput.activity.endsWith("OneShotOcrConsentActivity") ||
                windowInput.activity.contains("Floating", ignoreCase = true) ||
                windowInput.activity.contains("Overlay", ignoreCase = true))
        ) {
            return true
        }
        return WeChatInAppAccountDetector.isTrustedSystemProjectionConsentWindow(
            pkg = windowInput.pkg,
            activity = windowInput.activity,
            windowTitle = windowInput.windowTitle,
        )
    }

    internal fun hasActiveScopedCaptureOrContinuity(): Boolean =
        engine.hasActiveContinuityVerification() || (scopedCaptureActiveProbe?.invoke() == true)

    internal fun onLocalAppActivityForeground(
        activityClass: String,
        reasonZh: String = "已切回灵指主界面，单应用核验已释放，请切回主微信重新点「核验」",
    ): Boolean {
        val cleanAct = activityClass.trim()
        if (cleanAct.isEmpty()) return false
        if (cleanAct.endsWith("OneShotOcrConsentActivity") ||
            cleanAct.contains("Floating", ignoreCase = true) ||
            cleanAct.contains("Overlay", ignoreCase = true)
        ) {
            return false
        }
        return onConfirmedForegroundLeftWeChat(
            pkg = WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE,
            activity = cleanAct,
            reasonCode = "NOT_IN_WECHAT",
            reasonZh = reasonZh,
        )
    }

    internal fun onConfirmedForegroundLeftWeChat(
        pkg: String,
        activity: String = "",
        reasonCode: String = "NOT_IN_WECHAT",
        reasonZh: String = "已离开主微信前台，单应用核验已释放，请切回主微信重新点「核验」",
    ): Boolean {
        val cleanPkg = pkg.trim()
        val cleanCode = reasonCode.ifBlank { "NOT_IN_WECHAT" }
        val isRisk = cleanCode == "CLONE_WINDOW_FORBIDDEN" ||
            cleanCode == "DUAL_APP_CHOOSER_ACTIVE" ||
            cleanCode == "IN_APP_ACCOUNT_SWITCHED"
        val preserveUnreadDiagOnOwnReturn = cleanPkg == AgentAccessibilityService.OWN_PACKAGE &&
            !isRisk &&
            cleanCode == "NOT_IN_WECHAT"
        val liveCaptureActive = scopedCaptureActiveProbe?.invoke() == true
        var notice: ContinuityInvalidationNotice? = null
        var liveResToPublish: LiveReceptionStepResult? = null
        var handled = false
        synchronized(managedLock) {
            val hasContinuity = engine.hasActiveContinuityVerification()
            val hasStartedCapture = hasContinuity || liveCaptureActive
            val hasConsentPendingRisk = isRisk && scopedConsentManager.hasAnyPendingPrompt()
            if (!hasStartedCapture && !hasConsentPendingRisk) {
                return@synchronized
            }
            handled = true
            liveSessionEpoch++
            scopedConsentManager.invalidateAll()
            liveEngine.clearSwitchCheckpoints()
            engine.setLiveReceptionContinuity(false)
            engine.invalidateOnConfirmedForegroundLeave(cleanCode, reasonZh)
            updateRuntimeVerification(
                decision = engine.checkScreenshotAllowed(),
                preserveUnreadReconcileDiag = preserveUnreadDiagOnOwnReturn,
            )
            AgentRuntime.setWechatContactVerifyStatus(WeChatPrivacySanitizer.redactStrictWeChatMessage(reasonZh))
            notice = buildContinuityInvalidationNoticeLocked(cleanCode, reasonZh)
            if (liveEngine.getStatus() != LiveReceptionStatus.IDLE) {
                liveEngine.onSessionInvalidated(reasonZh, cleanCode)
                liveResToPublish = liveEngine.snapshotState().also { AgentRuntime.setWechatLiveState(it) }
            }
        }
        if (liveResToPublish != null) {
            liveStateListener?.invoke(liveResToPublish!!)
        }
        dispatchContinuityInvalidation(notice)
        return handled
    }

    internal fun evaluateContinuousCustomerOcrEligibility(
        apiLevel: Int = Build.VERSION.SDK_INT,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(managedLock) {
        if (apiLevel < ScopedMediaProjectionConsentHelper.MIN_SCOPED_API_LEVEL) {
            return@synchronized false
        }
        if (engine.hasActiveContinuityVerification()) {
            return@synchronized true
        }
        if (validateManagedPrimaryForContinuityLocked(deviceId = null) != null) {
            return@synchronized false
        }
        val meta = engine.currentPendingVerificationFlowMeta(nowMs) ?: return@synchronized false
        !meta.expired &&
            meta.role == ContactVerificationRole.CUSTOMER &&
            WeChatInAppAccountDetector.isValidFullWechatId(meta.expectedStableContactId)
    }

    internal fun validateManagedPrimaryForContinuity(deviceId: String? = null): Pair<String, String>? =
        synchronized(managedLock) { validateManagedPrimaryForContinuityLocked(deviceId) }

    internal fun beginScopedConsentPrompt(
        flowId: String,
        epoch: Long,
        subscriptionId: String,
        bindingVersion: Int?,
        apiLevel: Int = Build.VERSION.SDK_INT,
        deviceId: String? = null,
    ): Pair<ScopedConsentRequest?, ScopedConsentClaimHandle?> = synchronized(managedLock) {
        val guard = engine.checkScreenshotAllowed()
        if (guard.source == WeChatWindowSource.CLONE_B ||
            guard.source == WeChatWindowSource.DUAL_APP_CHOOSER ||
            guard.errorCode == "IN_APP_ACCOUNT_SWITCHED"
        ) {
            return@synchronized null to ScopedConsentClaimHandle(
                ok = false,
                flowId = flowId.trim(),
                epoch = epoch,
                subscriptionId = subscriptionId.trim(),
                bindingVersion = bindingVersion?.takeIf { it > 0 },
                errorCode = guard.errorCode.ifBlank { "WECHAT_SOURCE_UNSAFE" },
                reasonZh = guard.reasonZh.ifBlank { "当前微信隔离或切号状态异常，禁止发起单应用授权" },
            )
        }
        val cleanFlow = flowId.trim()
        val cleanSub = subscriptionId.trim()
        val validVer = bindingVersion?.takeIf { it > 0 }
        val activeFlow = engine.currentPendingVerificationFlowId()
        if (activeFlow.isNotBlank() && cleanFlow != activeFlow) {
            return@synchronized null to ScopedConsentClaimHandle(
                ok = false,
                flowId = cleanFlow,
                epoch = epoch,
                subscriptionId = cleanSub,
                bindingVersion = validVer,
                errorCode = "SCOPED_FLOW_MISMATCH",
                reasonZh = "待授权流程标识与当前引擎流程不一致，已拒绝发起",
            )
        }
        val cfg = engine.getConfig()
        val managed = activeManagedProfile
        if (managed.active) {
            if ((deviceId != null && deviceId.trim() != managed.deviceId) ||
                managed.cloneSlot != WeChatSlot.PRIMARY.wire ||
                managed.subscriptionId.trim() != cleanSub ||
                managed.bindingVersion != validVer
            ) {
                return@synchronized null to ScopedConsentClaimHandle(
                    ok = false,
                    flowId = cleanFlow,
                    epoch = epoch,
                    subscriptionId = cleanSub,
                    bindingVersion = validVer,
                    errorCode = "BINDING_VERSION_CHANGED",
                    reasonZh = "受管主微信绑定配置已变更，请重新同步后再发起单应用授权",
                )
            }
        } else if (cfg.subscriptionId.isNotBlank() || (cfg.bindingVersion ?: 0) > 0) {
            if (cfg.subscriptionId.trim() != cleanSub || cfg.bindingVersion != validVer) {
                return@synchronized null to ScopedConsentClaimHandle(
                    ok = false,
                    flowId = cleanFlow,
                    epoch = epoch,
                    subscriptionId = cleanSub,
                    bindingVersion = validVer,
                    errorCode = "BINDING_VERSION_CHANGED",
                    reasonZh = "当前实例绑定版本不匹配，已拒绝发起单应用授权",
                )
            }
        }
        val res = scopedConsentManager.beginScopedConsentRequest(
            flowId = cleanFlow,
            epoch = epoch,
            subscriptionId = cleanSub,
            bindingVersion = validVer,
            apiLevel = apiLevel,
        )
        if (res.first != null) {
            continuityStateEpoch++
        }
        res
    }

    internal fun isScopedConsentPromptActive(
        promptSeq: Long,
        promptNonce: String,
        flowId: String,
        epoch: Long,
        subscriptionId: String,
        bindingVersion: Int?,
        allowAlreadyLaunched: Boolean = false,
    ): Boolean = scopedConsentManager.isPendingRequestActive(
        promptSeq = promptSeq,
        promptNonce = promptNonce,
        flowId = flowId,
        epoch = epoch,
        subscriptionId = subscriptionId,
        bindingVersion = bindingVersion,
        allowAlreadyLaunched = allowAlreadyLaunched,
    )

    internal fun markScopedConsentUserChoiceLaunched(
        promptSeq: Long,
        promptNonce: String,
        flowId: String,
        epoch: Long,
        subscriptionId: String,
        bindingVersion: Int?,
    ): Boolean = scopedConsentManager.markUserChoiceConfigLaunched(
        promptSeq = promptSeq,
        promptNonce = promptNonce,
        flowId = flowId,
        epoch = epoch,
        subscriptionId = subscriptionId,
        bindingVersion = bindingVersion,
    )

    internal fun onScopedConsentForegroundEvent(
        pkg: String?,
        activity: String?,
        windowTitle: String = "",
        hasCloneOrChooser: Boolean = false,
        eventUptimeMs: Long? = null,
    ) {
        scopedConsentManager.onForegroundWindowEvent(
            pkg = pkg,
            activity = activity,
            windowTitle = windowTitle,
            hasCloneOrChooser = hasCloneOrChooser,
            eventUptimeMs = eventUptimeMs,
        )
    }

    internal fun completeScopedConsentPromptResult(
        promptSeq: Long,
        promptNonce: String,
        flowId: String,
        epoch: Long,
        subscriptionId: String,
        bindingVersion: Int?,
        resultCode: Int,
        projectionData: Intent?,
        notifyListener: Boolean = true,
    ): ScopedConsentClaimHandle {
        val handle = scopedConsentManager.completeConsentResult(
            promptSeq = promptSeq,
            promptNonce = promptNonce,
            flowId = flowId,
            epoch = epoch,
            subscriptionId = subscriptionId,
            bindingVersion = bindingVersion,
            resultCode = resultCode,
            projectionData = projectionData,
        )
        AgentRuntime.log(
            "VFY",
            "scoped_consent_complete ok=${handle.ok} seq=${handle.promptSeq} code=${handle.errorCode}",
        )
        if (notifyListener && handle.errorCode != "SCOPED_PROMPT_SUPERSEDED") {
            scopedConsentResultListener?.invoke(handle)
        }
        return handle
    }

    internal fun cancelScopedConsentPrompt(
        promptSeq: Long? = null,
        promptNonce: String? = null,
        flowId: String = "",
        epoch: Long = -1L,
        subscriptionId: String = "",
        bindingVersion: Int? = null,
        reasonCode: String = "OCR_CONSENT_CANCELLED",
        reasonZh: String = "已取消单应用屏幕共享授权",
        notifyListener: Boolean = false,
    ): Boolean {
        val cancelled = scopedConsentManager.cancelPendingPrompt(
            promptSeq = promptSeq,
            promptNonce = promptNonce,
        )
        if (cancelled) {
            AgentRuntime.log("VFY", "scoped_consent_cancelled seq=${promptSeq ?: -1L} code=$reasonCode")
            if (notifyListener) {
                scopedConsentResultListener?.invoke(
                    ScopedConsentClaimHandle(
                        ok = false,
                        promptSeq = promptSeq ?: -1L,
                        flowId = flowId.trim(),
                        epoch = epoch,
                        subscriptionId = subscriptionId.trim(),
                        bindingVersion = bindingVersion?.takeIf { it > 0 },
                        errorCode = reasonCode,
                        reasonZh = reasonZh,
                    )
                )
            }
        }
        return cancelled
    }

    internal fun notifyScopedConsentBusyIfIdle(
        promptSeq: Long,
        flowId: String,
        epoch: Long,
        subscriptionId: String,
        bindingVersion: Int?,
        reasonCode: String,
        reasonZh: String,
    ) {
        if (!scopedConsentManager.hasAnyPendingPrompt()) {
            scopedConsentResultListener?.invoke(
                ScopedConsentClaimHandle(
                    ok = false,
                    promptSeq = promptSeq,
                    flowId = flowId.trim(),
                    epoch = epoch,
                    subscriptionId = subscriptionId.trim(),
                    bindingVersion = bindingVersion?.takeIf { it > 0 },
                    errorCode = reasonCode,
                    reasonZh = reasonZh,
                )
            )
        }
    }

    internal fun claimScopedConsentGrant(
        claimToken: String,
        expectedFlowId: String,
        expectedEpoch: Long,
        expectedSubscriptionId: String,
        expectedBindingVersion: Int?,
    ): ClaimedScopedConsentGrant? = synchronized(managedLock) {
        val cfg = engine.getConfig()
        val managed = activeManagedProfile
        val cleanSub = expectedSubscriptionId.trim()
        val validVer = expectedBindingVersion?.takeIf { it > 0 } ?: return@synchronized null
        if (managed.active &&
            (managed.subscriptionId.trim() != cleanSub || managed.bindingVersion != validVer || managed.cloneSlot != WeChatSlot.PRIMARY.wire)
        ) {
            scopedConsentManager.invalidateAll()
            return@synchronized null
        }
        if (!managed.active && (cfg.subscriptionId.isNotBlank() || (cfg.bindingVersion ?: 0) > 0) &&
            (cfg.subscriptionId.trim() != cleanSub || cfg.bindingVersion != validVer)
        ) {
            scopedConsentManager.invalidateAll()
            return@synchronized null
        }
        scopedConsentManager.claimGrant(
            claimToken = claimToken,
            expectedFlowId = expectedFlowId,
            expectedEpoch = expectedEpoch,
            expectedSubscriptionId = cleanSub,
            expectedBindingVersion = validVer,
        )
    }

    fun pushDeviceEvent(eventType: String, payload: JSONObject) {
        eventForwarder?.invoke(eventType, payload)
    }

    fun updateRuntimeVerification(
        decision: GuardDecision,
        preserveUnreadReconcileDiag: Boolean = false,
    ) {
        AgentRuntime.setWechatVerification(
            verified = decision.allowed &&
                decision.source == WeChatWindowSource.PRIMARY_VERIFIED &&
                decision.inAppAccountVerified &&
                decision.observedWechatId.isNotBlank(),
            wechatId = decision.observedWechatId,
            preserveUnreadReconcileDiag = preserveUnreadReconcileDiag,
        )
        val activeContact = engine.getActiveVerifiedContact()
        AgentRuntime.setWechatContactVerification(
            verified = activeContact != null,
            stableId = activeContact?.stableContactId.orEmpty(),
            displayName = activeContact?.displayTitle.orEmpty(),
            serverConfirmed = activeContact?.serverVerificationId?.isNotBlank() == true,
            roleWire = activeContact?.role?.liveWire().orEmpty(),
        )
    }

    // A public AccessibilityWindowInfo has no UserHandle. A readable root may
    // expose only a tab label, or nothing at all. It cannot prove the account.
    // Only an explicit tap may use this result to ask for one-shot consent.
    internal fun needsVerificationOcr(input: WindowObservationInput, decision: GuardDecision): Boolean {
        if (!WeChatInAppAccountDetector.isWeChatPackage(input.pkg) ||
            input.osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(input.windowTitle) ||
            WeChatInAppAccountDetector.isDualAppChooser(input.nodes)
        ) return false
        if (input.visibleWindows.isNotEmpty()) {
            val only = input.visibleWindows.singleOrNull() ?: return false
            if (!only.rootReadable || !WeChatInAppAccountDetector.isWeChatPackage(only.pkg) ||
                only.osWindowUserMatchPrimary == false ||
                WeChatInAppAccountDetector.hasCloneTitleMarker(only.windowTitle) ||
                (only.windowId > 0 && input.windowId > 0 && only.windowId != input.windowId)
            ) return false
        }
        val missingProof = decision.source == WeChatWindowSource.UNKNOWN &&
            decision.errorCode == "WECHAT_SOURCE_UNKNOWN"
        val primary = decision.allowed && decision.source == WeChatWindowSource.PRIMARY_VERIFIED
        if (!missingProof && !primary) return false
        val pendingMeta = engine.currentPendingVerificationFlowMeta(
            nowMs = if (input.nowMs == WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS) System.currentTimeMillis() else input.nowMs,
        )
        val readable = WeChatInAppAccountDetector.hasReadableUiNodes(input.nodes)
        // Manager verification must produce media_projection_contact_profile evidence on private-chat & profile steps
        // (and whenever UI tree is empty); Step 1 (Me tab) may advance from readable A11y nodes when present.
        if (pendingMeta != null && !pendingMeta.expired && pendingMeta.role == ContactVerificationRole.MANAGER) {
            val pastMeTabStep = pendingMeta.primaryWechatId.isNotBlank() && !pendingMeta.primaryProofLost
            if (!readable || pastMeTabStep) {
                return true
            }
        }
        return !readable || (!decision.inAppAccountVerified && input.visibleWindows.size == 1)
    }

    fun onPassiveContactVerificationStep(windowInput: WindowObservationInput): ContactVerificationResult? {
        if (!engine.hasPendingContactVerification() && !engine.isPendingContactVerificationExpired()) {
            return null
        }
        val probed = processContactProbe(windowInput, engine.onWindowObservation(windowInput))
        if (probed != null) return probed
        val blocked = engine.expirePendingContactVerificationIfNeeded(windowInput.nowMs) ?: return null
        updateContactRuntimeState(blocked)
        contactVerifyListener?.invoke(blocked)
        return blocked
    }

    fun stepForegroundContactVerification(windowInput: WindowObservationInput): ContactVerificationResult? {
        val blocked = engine.expirePendingContactVerificationIfNeeded(windowInput.nowMs)
        if (blocked != null) {
            updateContactRuntimeState(blocked)
            contactVerifyListener?.invoke(blocked)
            return blocked
        }
        return onPassiveContactVerificationStep(windowInput)
    }

    private fun guardNowFor(windowInput: WindowObservationInput): Long =
        if (windowInput.sampleGuardNowInsideLock || windowInput.nowMs == WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS) {
            WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS
        } else {
            windowInput.nowMs
        }

    private fun processContactProbe(
        windowInput: WindowObservationInput,
        decision: GuardDecision,
        primaryLost: Boolean = false,
    ): ContactVerificationResult? {
        // The guard has already checked this observation. A temporary loss of
        // foreground during consent is not a new contact verification result.
        if (engine.hasActiveOcrConsentSuspension(guardNowFor(windowInput))) return null
        if (engine.hasActiveContinuityVerification()) return null
        if (!primaryLost && needsVerificationOcr(windowInput, decision)) {
            // The guard still runs and revokes invalid proofs. A passive probe
            // with no new evidence must not replace the last explicit result.
            return null
        }
        val res = engine.stepContactVerification(windowInput)
        updateContactRuntimeState(res)
        contactVerifyListener?.invoke(res)
        return res
    }

    fun beginOcrConsentSuspension(
        expectedWindowId: Int,
        nowMs: Long = WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS,
        ocrMode: String = "",
    ) {
        engine.beginOcrConsentSuspension(expectedWindowId, nowMs, ocrMode)
        liveEngine.beginOcrConsentSuspension(expectedWindowId, nowMs)
    }

    internal fun noteLiveOcrSystemConsentResult(
        ocrMode: String,
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
        ownWindowId: Int = -1,
        nowMs: Long = WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS,
        expectedConsentSessionId: Long = -1L,
    ): Long = engine.noteLiveOcrSystemConsentResult(
        ocrMode = ocrMode,
        expectedFlowId = expectedFlowId,
        expectedVerificationEpoch = expectedVerificationEpoch,
        ownWindowId = ownWindowId,
        nowMs = nowMs,
        expectedConsentSessionId = expectedConsentSessionId,
    )

    internal fun noteLiveOcrSystemConsentCancelledOrEmpty(
        ocrMode: String,
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
        expectedConsentSessionId: Long = -1L,
    ) = engine.noteLiveOcrSystemConsentCancelledOrEmpty(
        ocrMode = ocrMode,
        expectedFlowId = expectedFlowId,
        expectedVerificationEpoch = expectedVerificationEpoch,
        expectedConsentSessionId = expectedConsentSessionId,
    )

    internal fun currentPendingConsentSessionId(): Long = engine.currentPendingConsentSessionId()

    internal fun isLivePreResultTransientRecheckEligible(
        expectedConsentSessionId: Long = -1L,
        nowMs: Long = WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS,
    ): Boolean = engine.isLivePreResultTransientRecheckEligible(
        expectedConsentSessionId = expectedConsentSessionId,
        nowMs = nowMs,
    )

    internal fun isPreResultConsentMonitorNeeded(
        expectedConsentSessionId: Long,
        nowMs: Long = WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS,
    ): Boolean = engine.isPreResultConsentMonitorNeeded(
        expectedConsentSessionId = expectedConsentSessionId,
        nowMs = nowMs,
    )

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
        nowMs: Long = WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS,
        deviceUnlocked: Boolean = true,
        preSampleContext: WeChatGuardEngine.OcrPreSampleContext? = null,
        conflictingEvidence: Boolean = false,
        probeErrorCode: String = "",
        nowMsProvider: (() -> Long)? = null,
    ): WeChatGuardEngine.PreResultWaitRecheckOutcome = engine.confirmLivePreResultWaitingWindowIfMatching(
        pkg = pkg,
        activity = activity,
        windowTitle = windowTitle,
        windowId = windowId,
        osWindowUserMatchPrimary = osWindowUserMatchPrimary,
        visibleWindows = visibleWindows,
        expectedFlowId = expectedFlowId,
        expectedVerificationEpoch = expectedVerificationEpoch,
        expectedConsentSessionId = expectedConsentSessionId,
        sampleStartedAtMs = sampleStartedAtMs,
        nowMs = nowMs,
        deviceUnlocked = deviceUnlocked,
        preSampleContext = preSampleContext,
        conflictingEvidence = conflictingEvidence,
        probeErrorCode = probeErrorCode,
        nowMsProvider = nowMsProvider,
    )

    internal fun noteLiveOcrForegroundServiceEntered(
        expectedConsentSessionId: Long = -1L,
        ocrMode: String,
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
        nowMs: Long = WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS,
    ): Boolean = engine.noteLiveOcrForegroundServiceEntered(
        expectedConsentSessionId = expectedConsentSessionId,
        ocrMode = ocrMode,
        expectedFlowId = expectedFlowId,
        expectedVerificationEpoch = expectedVerificationEpoch,
        nowMs = nowMs,
    )

    internal fun isActiveConfirmedLiveConsentSession(
        expectedConsentSessionId: Long,
        ocrMode: String,
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
    ): Boolean = engine.isActiveConfirmedLiveConsentSession(
        expectedConsentSessionId = expectedConsentSessionId,
        ocrMode = ocrMode,
        expectedFlowId = expectedFlowId,
        expectedVerificationEpoch = expectedVerificationEpoch,
    )

    internal fun isLiveTransientMetadataProbeEligible(
        expectedConsentSessionId: Long = -1L,
        ocrMode: String,
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
    ): Boolean = engine.isLiveTransientMetadataProbeEligible(
        expectedConsentSessionId = expectedConsentSessionId,
        ocrMode = ocrMode,
        expectedFlowId = expectedFlowId,
        expectedVerificationEpoch = expectedVerificationEpoch,
    )

    internal fun beginLiveCaptureProbeFence(): Long = engine.beginLiveCaptureProbeFence()

    internal fun stopLiveCaptureProbeFence(token: Long) = engine.stopLiveCaptureProbeFence(token)

    fun confirmOcrConsentActivityWindow(
        windowId: Int,
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
        nowMs: Long = WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS,
        expectedPreviousBridgeWindowId: Int = -1,
        expectedConsentSessionId: Long = -1L,
    ): Boolean {
        val guardOk = engine.confirmAndNoteOcrConsentActivityWindow(
            windowId = windowId,
            expectedFlowId = expectedFlowId,
            expectedVerificationEpoch = expectedVerificationEpoch,
            nowMs = nowMs,
            expectedPreviousBridgeWindowId = expectedPreviousBridgeWindowId,
            expectedConsentSessionId = expectedConsentSessionId,
        )
        if (!guardOk) {
            return false
        }
        if (liveEngine.expireOcrConsentSuspensionIfNeeded(nowMs)) {
            engine.cancelOcrConsentSuspension("OCR_CONSENT_TIMEOUT")
            engine.setLiveReceptionContinuity(false)
            engine.onScreenLockedOrOff()
            updateRuntimeVerification(engine.checkScreenshotAllowed(nowMs))
            val res = liveEngine.snapshotState()
            AgentRuntime.setWechatLiveState(res)
            liveStateListener?.invoke(res)
            return false
        }
        return true
    }

    internal fun cancelOcrConsentSuspensionIfMatching(
        reasonZh: String = "用户取消单次屏幕识字授权，实时接待已暂停，请重新核验",
        errorCode: String = "OCR_CONSENT_CANCELLED",
        expectedConsentSessionId: Long = -1L,
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
    ): Boolean {
        val discarded = engine.cancelOcrConsentSuspensionIfMatching(
            reasonCode = errorCode,
            expectedConsentSessionId = expectedConsentSessionId,
            expectedFlowId = expectedFlowId,
            expectedVerificationEpoch = expectedVerificationEpoch,
        )
        if (!discarded) {
            return false
        }
        val invalidated = liveEngine.cancelOcrConsentSuspension(reasonZh, errorCode)
        if (invalidated) {
            engine.setLiveReceptionContinuity(false)
            engine.onScreenLockedOrOff()
            updateRuntimeVerification(engine.checkScreenshotAllowed())
            val res = liveEngine.snapshotState()
            AgentRuntime.setWechatLiveState(res)
            liveStateListener?.invoke(res)
        }
        return true
    }

    fun cancelOcrConsentSuspension(
        reasonZh: String = "用户取消单次屏幕识字授权，实时接待已暂停，请重新核验",
        errorCode: String = "OCR_CONSENT_CANCELLED",
    ) {
        engine.cancelOcrConsentSuspension(errorCode)
        val invalidated = liveEngine.cancelOcrConsentSuspension(reasonZh, errorCode)
        if (invalidated) {
            engine.setLiveReceptionContinuity(false)
            engine.onScreenLockedOrOff()
            updateRuntimeVerification(engine.checkScreenshotAllowed())
            val res = liveEngine.snapshotState()
            AgentRuntime.setWechatLiveState(res)
            liveStateListener?.invoke(res)
        }
    }

    fun expireOcrConsentSuspensionIfNeeded(nowMs: Long = WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS): Boolean {
        val expired = liveEngine.expireOcrConsentSuspensionIfNeeded(nowMs)
        if (expired) {
            engine.cancelOcrConsentSuspension()
            engine.setLiveReceptionContinuity(false)
            engine.onScreenLockedOrOff()
            updateRuntimeVerification(engine.checkScreenshotAllowed(nowMs))
            val res = liveEngine.snapshotState()
            AgentRuntime.setWechatLiveState(res)
            liveStateListener?.invoke(res)
        } else {
            engine.hasActiveOcrConsentSuspension(nowMs)
        }
        return expired
    }

    internal fun captureOcrPreSampleContext(): WeChatGuardEngine.OcrPreSampleContext =
        engine.captureOcrPreSampleContext()

    internal fun confirmTransientPrimaryWechatReadableIfMatching(
        pkg: String,
        windowTitle: String,
        windowId: Int,
        osWindowUserMatchPrimary: Boolean? = null,
        visibleWindows: List<VisibleWindowMeta> = emptyList(),
        expectedFlowId: String = "",
        expectedVerificationEpoch: Long = -1L,
        sampleStartedAtMs: Long = System.currentTimeMillis(),
        nowMs: Long = WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS,
        triggerPath: WeChatGuardEngine.OcrConsentTriggerPath,
        requireActiveConsent: Boolean = true,
        preSampleContext: WeChatGuardEngine.OcrPreSampleContext? = null,
        timingSite: WeChatGuardEngine.LiveTimingSite = WeChatGuardEngine.LiveTimingSite.NONE,
        requireFocusedPrimaryForTransientClear: Boolean = false,
        requireConfirmedLiveConsent: Boolean = false,
        expectedOcrMode: String = "",
        expectedConsentSessionId: Long = -1L,
        deviceUnlocked: Boolean = true,
        requireActiveExpectedPrimaryOrigin: Boolean = false,
        expectedCaptureProbeToken: Long = -1L,
        nowMsProvider: (() -> Long)? = null,
    ): WeChatGuardEngine.TransientReadableConfirmOutcome = engine.confirmTransientPrimaryWechatReadableIfMatching(
        pkg = pkg,
        windowTitle = windowTitle,
        windowId = windowId,
        osWindowUserMatchPrimary = osWindowUserMatchPrimary,
        visibleWindows = visibleWindows,
        expectedFlowId = expectedFlowId,
        expectedVerificationEpoch = expectedVerificationEpoch,
        sampleStartedAtMs = sampleStartedAtMs,
        nowMs = nowMs,
        triggerPath = triggerPath,
        requireActiveConsent = requireActiveConsent,
        preSampleContext = preSampleContext,
        timingSite = timingSite,
        requireFocusedPrimaryForTransientClear = requireFocusedPrimaryForTransientClear,
        requireConfirmedLiveConsent = requireConfirmedLiveConsent,
        expectedOcrMode = expectedOcrMode,
        expectedConsentSessionId = expectedConsentSessionId,
        deviceUnlocked = deviceUnlocked,
        requireActiveExpectedPrimaryOrigin = requireActiveExpectedPrimaryOrigin,
        expectedCaptureProbeToken = expectedCaptureProbeToken,
        nowMsProvider = nowMsProvider,
    )

    fun restoreOcrConsentIfMatching(
        pkg: String,
        windowTitle: String,
        windowId: Int,
        osWindowUserMatchPrimary: Boolean? = null,
        nowMs: Long = WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS,
        visibleWindows: List<VisibleWindowMeta> = emptyList(),
    ): Boolean {
        val guardRestored = engine.restoreOcrConsentIfMatching(
            pkg = pkg,
            windowTitle = windowTitle,
            windowId = windowId,
            osWindowUserMatchPrimary = osWindowUserMatchPrimary,
            nowMs = nowMs,
            visibleWindows = visibleWindows,
        )
        if (!guardRestored) {
            if (liveEngine.cancelOcrConsentSuspension("主微信、窗口或订阅配置已变更，实时接待已暂停，请重新核验", "OCR_CONSENT_MISMATCH")) {
                engine.setLiveReceptionContinuity(false)
                engine.onScreenLockedOrOff()
                updateRuntimeVerification(engine.checkScreenshotAllowed(nowMs))
                val res = liveEngine.snapshotState()
                AgentRuntime.setWechatLiveState(res)
                liveStateListener?.invoke(res)
            }
            return false
        }
        val decision = engine.checkScreenshotAllowed(nowMs)
        val cfg = engine.getConfig()
        val contact = engine.getActiveVerifiedContact(nowMs)
        val liveRestored = liveEngine.restoreOcrConsentIfMatching(
            pkg = pkg,
            windowTitle = windowTitle,
            windowId = windowId,
            osWindowUserMatchPrimary = osWindowUserMatchPrimary,
            nowMs = nowMs,
            expectedPrimaryWechatId = decision.observedWechatId.takeIf { it.isNotBlank() },
            expectedStableContactId = contact?.stableContactId,
            expectedServerVerificationId = contact?.serverVerificationId,
            expectedSubscriptionId = cfg.subscriptionId,
            expectedBindingVersion = cfg.bindingVersion,
            enforceSubscriptionMatch = true,
        )
        updateRuntimeVerification(decision)
        engine.setLiveReceptionContinuity(liveEngine.isActive())
        if (liveRestored || liveEngine.getStatus() != LiveReceptionStatus.IDLE) {
            val res = liveEngine.snapshotState()
            AgentRuntime.setWechatLiveState(res)
            liveStateListener?.invoke(res)
        }
        return guardRestored || liveRestored
    }

    fun onOcrContactVerificationStep(
        ocrBlocks: List<OcrLineBlock>,
        windowInput: WindowObservationInput,
        explicitOneTimeUserConsent: Boolean = false,
        expectedFlowId: String? = null,
        expectedVerificationEpoch: Long? = null,
    ): ContactVerificationResult {
        val res = engine.stepContactVerificationFromOcr(
            ocrBlocks = ocrBlocks,
            input = windowInput,
            explicitOneTimeUserConsent = explicitOneTimeUserConsent,
            expectedFlowId = expectedFlowId,
            expectedVerificationEpoch = expectedVerificationEpoch,
        )
        updateRuntimeVerification(engine.checkScreenshotAllowed(guardNowFor(windowInput)))
        updateContactRuntimeState(res)
        contactVerifyListener?.invoke(res)
        return res
    }

    internal fun beginContinuityContactVerification(
        projectionSessionId: String,
        startedAtMs: Long,
        ttlMs: Long = ContinuitySessionConfig.DEFAULT_TTL_MS,
        nowMs: Long = System.currentTimeMillis(),
        deviceId: String? = null,
        expectedFlowId: String? = null,
        expectedEpoch: Long? = null,
    ): WeChatGuardEngine.ContinuityBeginOutcome {
        val outcome = synchronized(managedLock) {
            val managedError = validateManagedPrimaryForContinuityLocked(deviceId)
            if (managedError != null) {
                WeChatGuardEngine.ContinuityBeginOutcome(
                    ok = false,
                    errorCode = managedError.first,
                    reasonZh = managedError.second,
                )
            } else {
                engine.beginContinuityContactVerification(
                    projectionSessionId = projectionSessionId,
                    startedAtMs = startedAtMs,
                    ttlMs = ttlMs,
                    nowMs = nowMs,
                    expectedFlowId = expectedFlowId,
                    expectedEpoch = expectedEpoch,
                ).also { res ->
                    if (res.ok) {
                        continuityStateEpoch++
                    }
                }
            }
        }
        AgentRuntime.setWechatContactVerifyStatus(
            WeChatPrivacySanitizer.redactStrictWeChatMessage(outcome.reasonZh)
        )
        updateRuntimeVerification(engine.checkScreenshotAllowed(nowMs))
        if (outcome.ok) {
            val sess = outcome.session
            AgentRuntime.log(
                "VFY",
                "continuity_begin flow=${sess?.flowId.orEmpty()} epoch=${sess?.epoch ?: -1L} stage=${sess?.stage?.name.orEmpty()}",
            )
        } else {
            AgentRuntime.log("VFY", "continuity_begin_blocked code=${outcome.errorCode}")
        }
        return outcome
    }

    internal fun stepContinuityContactVerification(
        env: ContinuityEnvironmentSnapshot,
        ocrBlocks: List<OcrLineBlock>,
        nowMs: Long = System.currentTimeMillis(),
        deviceId: String? = null,
    ): WeChatGuardEngine.ContinuityStepResult {
        var listenerResult: ContactVerificationResult? = null
        val stepRes = synchronized(managedLock) {
            val activeInfo = engine.currentContinuityVerificationSessionInfo()
            val managedError = if (activeInfo != null) validateManagedPrimaryForContinuityLocked(deviceId) else null
            val res = if (managedError != null) {
                val cancelled = engine.cancelContinuityContactVerification(
                    reasonCode = managedError.first,
                    reasonZh = managedError.second,
                    clearPendingFlow = false,
                )
                WeChatGuardEngine.ContinuityStepResult(
                    ok = false,
                    stage = ContinuityProofStage.INVALIDATED,
                    errorCode = cancelled.errorCode,
                    reasonZh = cancelled.reasonZh,
                    terminal = true,
                    verified = false,
                    flowId = activeInfo?.flowId.orEmpty(),
                    epoch = activeInfo?.epoch ?: -1L,
                    projectionSessionId = activeInfo?.projectionSessionId.orEmpty(),
                    verificationResult = cancelled,
                )
            } else {
                engine.stepContinuityContactVerification(
                    env = env,
                    ocrBlocks = ocrBlocks,
                    nowMs = nowMs,
                )
            }
            val verRes = res.verificationResult
            if (res.terminal && verRes != null) {
                updateContactRuntimeState(verRes)
                listenerResult = verRes
            } else if (res.errorCode != "CONTACT_VERIFICATION_SUPERSEDED") {
                AgentRuntime.setWechatContactVerifyStatus(
                    WeChatPrivacySanitizer.redactStrictWeChatMessage(res.reasonZh)
                )
            }
            updateRuntimeVerification(engine.checkScreenshotAllowed(nowMs))
            res
        }
        AgentRuntime.log(
            "VFY",
            "continuity_step ok=${stepRes.ok} stage=${stepRes.stage.name} code=${stepRes.errorCode} anchors=${stepRes.anchorCount} ret=${stepRes.matchedReturnAnchorCount}",
        )
        listenerResult?.let { contactVerifyListener?.invoke(it) }
        return stepRes
    }

    internal fun cancelContinuityContactVerification(
        reasonCode: String = "CONTINUITY_CANCELLED",
        reasonZh: String = "已取消客户连续核验，请重新发起核验",
        clearPendingFlow: Boolean = false,
        notifyListener: Boolean = true,
    ): ContactVerificationResult {
        val cancelled = synchronized(managedLock) {
            val res = engine.cancelContinuityContactVerification(
                reasonCode = reasonCode,
                reasonZh = reasonZh,
                clearPendingFlow = clearPendingFlow,
            )
            updateContactRuntimeState(res)
            updateRuntimeVerification(engine.checkScreenshotAllowed())
            res
        }
        AgentRuntime.log("VFY", "continuity_cancelled code=${cancelled.errorCode}")
        if (notifyListener) {
            contactVerifyListener?.invoke(cancelled)
        }
        return cancelled
    }

    internal fun supersedeUnstartedContinuityEpoch(
        expectedFlowId: String = "",
        expectedEpoch: Long = -1L,
    ) {
        synchronized(managedLock) {
            engine.supersedeUnstartedPendingEpoch(
                expectedFlowId = expectedFlowId,
                expectedEpoch = expectedEpoch,
            )
        }
    }

    internal fun cancelContinuityOrSupersedeEpoch(
        expectedFlowId: String = "",
        expectedEpoch: Long = -1L,
        reasonCode: String = "CONTINUITY_CANCELLED",
        reasonZh: String = "已取消客户连续核验，请重新发起核验",
        clearPendingFlow: Boolean = false,
        notifyListener: Boolean = true,
        cancelOnlyIfMatchesFlow: Boolean = false,
    ): ContactVerificationResult? {
        var toNotify: ContactVerificationResult? = null
        synchronized(managedLock) {
            val cur = engine.currentContinuityVerificationSessionInfo()
            val shouldCancelActive = cur != null && (
                !cancelOnlyIfMatchesFlow ||
                    (
                        (expectedFlowId.isBlank() || cur.flowId == expectedFlowId.trim()) &&
                            (expectedEpoch < 0L || cur.epoch == expectedEpoch)
                        )
                )
            if (shouldCancelActive) {
                val res = engine.cancelContinuityContactVerification(
                    reasonCode = reasonCode,
                    reasonZh = reasonZh,
                    clearPendingFlow = clearPendingFlow,
                )
                updateContactRuntimeState(res)
                updateRuntimeVerification(engine.checkScreenshotAllowed())
                toNotify = res
            } else {
                engine.supersedeUnstartedPendingEpoch(
                    expectedFlowId = expectedFlowId,
                    expectedEpoch = expectedEpoch,
                )
            }
        }
        toNotify?.let { cancelled ->
            AgentRuntime.log("VFY", "continuity_cancelled code=${cancelled.errorCode}")
            if (notifyListener) {
                contactVerifyListener?.invoke(cancelled)
            }
        }
        return toNotify
    }

    internal fun cancelOrphanContinuityIfMatches(
        projectionSessionId: String,
        flowId: String,
        epoch: Long,
        reasonZh: String,
    ): Boolean = synchronized(managedLock) {
        val cancelled = engine.cancelContinuityIfMatchesProjection(
            projectionSessionId = projectionSessionId,
            expectedFlowId = flowId,
            expectedEpoch = epoch,
        )
        if (cancelled) {
            updateRuntimeVerification(engine.checkScreenshotAllowed())
            AgentRuntime.setWechatContactVerifyStatus(
                WeChatPrivacySanitizer.redactStrictWeChatMessage(reasonZh)
            )
        }
        cancelled
    }

    private fun validateManagedPrimaryForContinuityLocked(deviceId: String?): Pair<String, String>? {
        val managed = activeManagedProfile
        if (!managed.active ||
            managed.subscriptionId.isBlank() ||
            managed.bindingVersion <= 0 ||
            managed.wechatId.isBlank() ||
            managed.cloneSlot != WeChatSlot.PRIMARY.wire
        ) {
            return "MANAGED_PROFILE_REQUIRED" to "连续核验仅限已配置的托管主微信账号"
        }
        if (deviceId != null && deviceId.trim() != managed.deviceId) {
            return "DEVICE_MISMATCH" to "设备与当前托管主微信配置不一致，已中止连续核验"
        }
        val settings = lastManualSettings
        if (settings != null && !hasValidManagedProfileLocked(settings)) {
            return "MANAGED_PROFILE_REQUIRED" to "当前设备受管配置已失效或变更，已中止连续核验"
        }
        val cfg = engine.getConfig()
        if (!cfg.managedProfileActive ||
            cfg.normalizedCsSlot() != WeChatSlot.PRIMARY.wire ||
            cfg.subscriptionId.trim() != managed.subscriptionId.trim() ||
            cfg.bindingVersion != managed.bindingVersion ||
            cfg.boundWechatId.trim() != managed.wechatId.trim()
        ) {
            return "BINDING_VERSION_CHANGED" to "实例绑定或受管主号配置已变更，已中止连续核验"
        }
        return null
    }

    fun updateContactRuntimeState(res: ContactVerificationResult) {
        val sess = res.session
        if (res.ok && sess != null) {
            AgentRuntime.setWechatContactVerification(
                verified = true,
                stableId = sess.stableContactId,
                displayName = sess.displayTitle,
                serverConfirmed = sess.serverVerificationId.isNotBlank(),
                roleWire = sess.role.liveWire(),
            )
            AgentRuntime.setWechatContactVerifyStatus(
                WeChatPrivacySanitizer.redactStrictWeChatMessage(res.reasonZh)
            )
        } else {
            val active = engine.getActiveVerifiedContact()
            AgentRuntime.setWechatContactVerification(
                verified = active != null,
                stableId = active?.stableContactId.orEmpty(),
                displayName = active?.displayTitle.orEmpty(),
                serverConfirmed = active?.serverVerificationId?.isNotBlank() == true,
                roleWire = active?.role?.liveWire().orEmpty(),
            )
            if (res.reasonZh.isNotBlank()) {
                AgentRuntime.setWechatContactVerifyStatus(
                    if (res.errorCode.isNotBlank()) "${res.errorCode}: ${res.reasonZh}" else res.reasonZh
                )
            }
        }
    }

    fun confirmContactVerificationFromServer(
        localVerificationId: String,
        ack: JSONObject?,
        error: Throwable?,
        loadSettings: (() -> AgentSettings)? = null,
        saveSettings: ((AgentSettings) -> Unit)? = null,
        nowMs: Long? = null,
    ): ContactVerifyAckEvaluation {
        var invalidationNotice: ContinuityInvalidationNotice? = null
        val evalResult = synchronized(managedLock) {
        val sess = engine.getContactSessionSnapshot(localVerificationId)
        if (sess == null) {
            return@synchronized ContactVerifyAckEvaluation(
                ok = false,
                errorCode = "STALE_SESSION_IGNORED",
                staleSessionIgnored = true,
            )
        }
        val eval = WeChatLiveReceptionEngine.evaluateContactVerifyAck(ack, error)
        if (!eval.ok) {
            if (!engine.isCurrentContactSession(localVerificationId)) {
                return@synchronized ContactVerifyAckEvaluation(
                    ok = false,
                    errorCode = "STALE_SESSION_IGNORED",
                    staleSessionIgnored = true,
                )
            }
            return@synchronized eval
        }

        val curSettings = loadSettings?.invoke()
        val managed = activeManagedProfile
        if (managed.active) {
            if (curSettings != null &&
                (curSettings.deviceId.trim() != managed.deviceId || curSettings.deviceToken.isBlank())
            ) {
                if (clearManagedProfileLocked("设备已更换或认证已失效，已清除受管配置并停止旧核验", curSettings)) {
                    invalidationNotice = buildContinuityInvalidationNoticeLocked(
                        "MANAGED_PROFILE_REQUIRED",
                        "设备已更换或认证已失效，已清除受管配置并停止旧核验",
                    )
                }
                return@synchronized ContactVerifyAckEvaluation(
                    ok = false,
                    errorCode = "DEVICE_MISMATCH",
                    reasonZh = "设备或认证状态已变更，已使本次核验失效",
                )
            }
            if (sess.subscriptionId.trim() != managed.subscriptionId.trim() ||
                sess.bindingVersion != managed.bindingVersion ||
                (eval.subscriptionId.isNotBlank() && eval.subscriptionId != managed.subscriptionId.trim()) ||
                (eval.bindingVersion != null && eval.bindingVersion != managed.bindingVersion)
            ) {
                engine.invalidateCurrentContactSessionIfMatches(localVerificationId)
                invalidateActiveLiveOnContactFailureLocked(
                    "服务端回执与当前受管实例绑定冲突，已使本次核验失效",
                    "CONTACT_BINDING_CONFLICT",
                )
                return@synchronized ContactVerifyAckEvaluation(
                    ok = false,
                    errorCode = "CONTACT_BINDING_CONFLICT",
                    reasonZh = "服务端回执与当前受管实例绑定冲突，已使本次核验失效",
                )
            }
        } else {
            if (sess.managedProfileActive) {
                engine.invalidateCurrentContactSessionIfMatches(localVerificationId)
                invalidateActiveLiveOnContactFailureLocked(
                    "受管主号配置已撤销或丢失，已使旧绑定核验失效",
                    "MANAGED_PROFILE_REQUIRED",
                )
                return@synchronized ContactVerifyAckEvaluation(
                    ok = false,
                    errorCode = "MANAGED_PROFILE_REQUIRED",
                    reasonZh = "受管主号配置已撤销或丢失，已使旧绑定核验失效",
                )
            }
            if (curSettings != null) {
                val cfg = engine.getConfig()
                val curBound = curSettings.wechatCsBoundId.trim()
                val curSlot = curSettings.wechatCsCloneSlot.trim().ifEmpty { "primary" }
                val cfgSlot = cfg.csSlot.trim().ifEmpty { "primary" }
                if (curBound.isBlank() ||
                    curBound != cfg.boundWechatId.trim() ||
                    curSettings.wechatDualModeSameDevice != cfg.sameDeviceDualMode ||
                    curSlot != cfgSlot
                ) {
                    engine.invalidateCurrentContactSessionIfMatches(localVerificationId, clearPrimary = true)
                    invalidateActiveLiveOnContactFailureLocked(
                        "本地微信绑定账号或配置已变更，已使本次核验失效",
                        "WECHAT_ACCOUNT_CHANGED",
                    )
                    return@synchronized ContactVerifyAckEvaluation(
                        ok = false,
                        errorCode = "WECHAT_ACCOUNT_CHANGED",
                        reasonZh = "本地微信绑定账号或配置已变更，已使本次核验失效",
                    )
                }
                val curSub = curSettings.wechatCsSubscriptionId.trim()
                val cfgSub = cfg.subscriptionId.trim()
                val curVer = curSettings.wechatCsBindingVersion.takeIf { it > 0 }
                val cfgVer = cfg.bindingVersion?.takeIf { it > 0 }
                if (curSub != cfgSub || curVer != cfgVer ||
                    sess.subscriptionId.trim() != curSub || sess.bindingVersion != curVer
                ) {
                    engine.invalidateCurrentContactSessionIfMatches(localVerificationId)
                    invalidateActiveLiveOnContactFailureLocked(
                        "本地实例绑定配置已变更，已使本次核验失效",
                        "CONTACT_BINDING_CONFLICT",
                    )
                    return@synchronized ContactVerifyAckEvaluation(
                        ok = false,
                        errorCode = "CONTACT_BINDING_CONFLICT",
                        reasonZh = "本地实例绑定配置已变更，已使本次核验失效",
                    )
                }
                if ((curSub.isNotEmpty() && eval.subscriptionId.isNotBlank() && eval.subscriptionId != curSub) ||
                    (curVer != null && eval.bindingVersion != null && eval.bindingVersion != curVer)
                ) {
                    engine.invalidateCurrentContactSessionIfMatches(localVerificationId)
                    invalidateActiveLiveOnContactFailureLocked(
                        "服务端返回的实例绑定信息与当前已知配置冲突，已使本次核验失效",
                        "CONTACT_BINDING_CONFLICT",
                    )
                    return@synchronized ContactVerifyAckEvaluation(
                        ok = false,
                        errorCode = "CONTACT_BINDING_CONFLICT",
                        reasonZh = "服务端返回的实例绑定信息与当前已知配置冲突，已使本次核验失效",
                    )
                }
            }
        }

        val outcome = engine.confirmServerContactVerificationDetailed(
            localVerificationId = localVerificationId,
            serverVerificationId = eval.contactVerificationId,
            subscriptionId = eval.subscriptionId,
            bindingVersion = eval.bindingVersion,
            nowMs = nowMs,
            fillMissingConfigBinding = !managed.active && saveSettings == null,
        )
        if (outcome.staleSessionIgnored) {
            return@synchronized ContactVerifyAckEvaluation(
                ok = false,
                errorCode = "STALE_SESSION_IGNORED",
                staleSessionIgnored = true,
            )
        }
        val updated = outcome.session
        if (updated == null) {
            if (outcome.invalidated) {
                invalidateActiveLiveOnContactFailureLocked(outcome.reasonZh, outcome.errorCode)
            }
            return@synchronized ContactVerifyAckEvaluation(
                ok = false,
                errorCode = outcome.errorCode.ifBlank { "CONTACT_SESSION_EXPIRED" },
                reasonZh = outcome.reasonZh.ifBlank { "联系人本地核验会话已失效，请重新核验联系人资料页" },
            )
        }

        if (!managed.active && curSettings != null && saveSettings != null) {
            val nextSub = curSettings.wechatCsSubscriptionId.trim().ifBlank { updated.subscriptionId.trim() }
            val nextVer = curSettings.wechatCsBindingVersion.takeIf { it > 0 } ?: updated.bindingVersion ?: 0
            val settingsChanged = nextSub != curSettings.wechatCsSubscriptionId.trim() ||
                nextVer != curSettings.wechatCsBindingVersion
            val updatedSettings = if (settingsChanged) {
                curSettings.copy(wechatCsSubscriptionId = nextSub, wechatCsBindingVersion = nextVer)
            } else {
                curSettings
            }
            if (settingsChanged) {
                try {
                    saveSettings.invoke(updatedSettings)
                } catch (t: Throwable) {
                    engine.invalidateCurrentContactSessionIfMatches(localVerificationId)
                    invalidateActiveLiveOnContactFailureLocked(
                        "保存实例绑定配置失败，已安全失效本次核验",
                        "SETTINGS_PERSIST_FAILED",
                    )
                    return@synchronized ContactVerifyAckEvaluation(
                        ok = false,
                        errorCode = "SETTINGS_PERSIST_FAILED",
                        reasonZh = "保存实例绑定配置失败，已安全失效本次核验",
                    )
                }
            }
            lastManualSettings = updatedSettings
            engine.fillMissingConfigBindingForConfirmedSession(
                localVerificationId = localVerificationId,
                subscriptionId = updated.subscriptionId,
                bindingVersion = updated.bindingVersion,
            )
            refreshSensitiveContextLocked(updatedSettings)
        }

        AgentRuntime.setWechatContactVerification(
            verified = true,
            stableId = updated.stableContactId,
            displayName = updated.displayTitle,
            serverConfirmed = true,
            roleWire = updated.role.liveWire(),
        )
        persistPermanentVaultLocked()
        eval
    }
        dispatchContinuityInvalidation(invalidationNotice)
        return evalResult
    }

    fun captureBindingSnapshot(settings: AgentSettings? = null): WeChatBindingSnapshot = synchronized(managedLock) {
        if (settings != null) {
            syncSettingsLocked(settings)
        }
        val effective = effectiveConfigLocked(settings ?: lastManualSettings)
        effective.toBindingSnapshot()
    }

    fun isContactSessionValidBeforeSend(
        localVerificationId: String,
        loadSettings: (() -> AgentSettings)? = null,
    ): Boolean = synchronized(managedLock) {
        val sess = engine.getContactSessionSnapshot(localVerificationId) ?: return@synchronized false
        val curSettings = loadSettings?.invoke() ?: lastManualSettings
        if (sess.managedProfileActive && !hasValidManagedProfileLocked(curSettings)) {
            engine.invalidateCurrentContactSessionIfMatches(localVerificationId)
            return@synchronized false
        }
        val snap = WeChatBindingSnapshot(
            subscriptionId = sess.subscriptionId.trim(),
            bindingVersion = sess.bindingVersion?.takeIf { it > 0 },
            managedProfileActive = sess.managedProfileActive,
        )
        isBindingSnapshotMatchesCurrentLocked(snap, curSettings)
    }

    fun isBindingSnapshotStillCurrent(
        snapshot: WeChatBindingSnapshot,
        settings: AgentSettings? = null,
    ): Boolean = synchronized(managedLock) {
        isBindingSnapshotMatchesCurrentLocked(snapshot, settings ?: lastManualSettings)
    }

    fun confirmBackfillFromServer(
        extract: ChatBackfillExtractResult,
        ack: JSONObject?,
        error: Throwable?,
        loadSettings: (() -> AgentSettings)? = null,
    ): BackfillAckEvaluation = synchronized(managedLock) {
        val curSettings = loadSettings?.invoke() ?: lastManualSettings
        val snapshot = extract.bindingSnapshot()
        val effective = effectiveConfigLocked(curSettings)
        if (!isBindingSnapshotMatchesCurrentLocked(snapshot, curSettings) ||
            (extract.verifiedWechatId.isNotBlank() &&
                effective.boundWechatId.trim() != extract.verifiedWechatId.trim())
        ) {
            return@synchronized BackfillAckEvaluation(
                ok = false,
                staleSessionIgnored = true,
                errorCode = "STALE_SESSION_IGNORED",
                reasonZh = "实例绑定或主微信账号已变更，已忽略旧历史补收回执",
            )
        }
        val eval = WeChatLiveReceptionEngine.evaluateBackfillAck(
            ack = ack,
            error = error,
            fallbackIngestedCount = extract.inboundMessages.size,
        )
        if (!eval.ok) {
            if (!isBindingSnapshotMatchesCurrentLocked(snapshot, curSettings)) {
                return@synchronized BackfillAckEvaluation(
                    ok = false,
                    staleSessionIgnored = true,
                    errorCode = "STALE_SESSION_IGNORED",
                )
            }
            return@synchronized eval
        }
        if ((snapshot.cleanSubscriptionId.isNotEmpty() && eval.subscriptionId.isNotBlank() && eval.subscriptionId != snapshot.cleanSubscriptionId) ||
            (snapshot.validBindingVersion != null && eval.bindingVersion != null && eval.bindingVersion != snapshot.validBindingVersion)
        ) {
            return@synchronized BackfillAckEvaluation(
                ok = false,
                errorCode = "CONTACT_BINDING_CONFLICT",
                reasonZh = "服务端历史补收回执的实例绑定信息与当前会话冲突，已拒绝入账",
            )
        }
        engine.recordBackfillResult(extract)
        eval
    }

    private fun isBindingSnapshotMatchesCurrentLocked(
        snapshot: WeChatBindingSnapshot,
        settings: AgentSettings?,
    ): Boolean {
        val managedNow = hasValidManagedProfileLocked(settings)
        if (snapshot.managedProfileActive && !managedNow) {
            return false
        }
        if (managedNow && !snapshot.managedProfileActive) {
            return false
        }
        val effective = effectiveConfigLocked(settings)
        val curSnap = effective.toBindingSnapshot()
        if (!snapshot.matches(curSnap)) {
            return false
        }
        val engineSnap = engine.currentBindingSnapshot()
        return snapshot.matches(engineSnap)
    }

    private fun invalidateActiveLiveOnContactFailureLocked(reasonZh: String, errorCode: String) {
        liveSessionEpoch++
        liveEngine.clearSwitchCheckpoints()
        if (liveEngine.getStatus() != LiveReceptionStatus.IDLE) {
            liveEngine.onSessionInvalidated(reasonZh, errorCode)
            val res = liveEngine.snapshotState()
            AgentRuntime.setWechatLiveState(res)
            liveStateListener?.invoke(res)
        }
        updateRuntimeVerification(engine.checkScreenshotAllowed())
        AgentRuntime.setWechatContactVerifyStatus(WeChatPrivacySanitizer.redactStrictWeChatMessage(reasonZh))
    }

    fun resolveOcrTapMode(
        guardEngine: WeChatGuardEngine = engine,
        liveReceptionEngine: WeChatLiveReceptionEngine = liveEngine,
        primaryVerified: Boolean = AgentRuntime.wechatPrimaryVerified.value,
        nowMs: Long = WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS,
    ): String {
        val guardDecision = guardEngine.checkScreenshotAllowed(nowMs)
        val contactSession = guardEngine.getActiveVerifiedContact(nowMs)
        if (primaryVerified && liveReceptionEngine.canResumeOcrIncrement(guardDecision = guardDecision, contactSession = contactSession)) {
            return "live_increment"
        }
        val hasPermanentPrimary = guardEngine.hasPermanentPrimaryProof(nowMs)
        if ((!primaryVerified || !guardDecision.allowed || !guardDecision.inAppAccountVerified) && !hasPermanentPrimary) {
            return "me_tab"
        }
        if (guardEngine.hasPendingContactVerification()) {
            return "verify_step"
        }
        if (contactSession?.role == ContactVerificationRole.MANAGER && !liveReceptionEngine.isActive()) {
            return "operator_command"
        }
        return "chat"
    }

    fun enableLiveReception(
        windowInput: WindowObservationInput,
        guardDecision: GuardDecision,
        wsOnline: Boolean,
        screenUnlocked: Boolean,
        resumeOnly: Boolean = false,
    ): LiveReceptionStepResult {
        var roleWire = "none"
        val res = synchronized(managedLock) {
            val guardNowMs = guardNowFor(windowInput)
            val contact = engine.getActiveVerifiedContact(guardNowMs)
            roleWire = contact?.role?.liveWire() ?: "none"
            val requireRestore = (prepareFlowActive && prepareResumeOnly) || resumeOnly
            val managedDeviceId = if (hasValidManagedProfileLocked(lastManualSettings)) {
                activeManagedProfile.deviceId.trim()
            } else {
                ""
            }
            val allowRestore = prepareFlowActive &&
                contact != null &&
                managedDeviceId.isNotEmpty() &&
                !engine.isOcrPrimaryVerified() &&
                WeChatInAppAccountDetector.hasReadableUiNodes(windowInput.nodes)
            val stepRes = liveEngine.enable(
                input = windowInput,
                guardDecision = guardDecision,
                contactSession = contact,
                wsOnline = wsOnline,
                screenUnlocked = screenUnlocked,
                nowMs = windowInput.nowMs,
                allowSwitchCheckpointRestore = allowRestore,
                requireSwitchCheckpointRestore = requireRestore,
                expectedDeviceId = managedDeviceId,
            )
            if (stepRes.status == LiveReceptionStatus.ACTIVE) {
                liveSessionEpoch++
            }
            if (stepRes.contactSessionInvalidated) {
                engine.setLiveReceptionContinuity(false)
                if (!engine.hasPendingContactVerification()) {
                    engine.clearContactVerificationForPrepare()
                }
                updateRuntimeVerification(engine.checkScreenshotAllowed(guardNowMs))
            } else {
                engine.setLiveReceptionContinuity(stepRes.status == LiveReceptionStatus.ACTIVE)
            }
            AgentRuntime.setWechatLiveState(stepRes)
            stepRes
        }
        liveStateListener?.invoke(res)
        AgentRuntime.log(
            "LIVE",
            "开启当前会话接待 state=${res.status.name} role=$roleWire"
        )
        return res
    }

    fun confirmLiveReturnedToLatestPosition(
        windowInput: WindowObservationInput,
        guardDecision: GuardDecision,
        screenUnlocked: Boolean,
        ocrBlocks: List<OcrLineBlock>? = null,
    ): LiveReceptionStepResult {
        val guardNowMs = guardNowFor(windowInput)
        val contact = engine.getActiveVerifiedContact(guardNowMs)
        val res = liveEngine.confirmReturnedToLatestPosition(
            input = windowInput,
            guardDecision = guardDecision,
            contactSession = contact,
            screenUnlocked = screenUnlocked,
            ocrBlocks = ocrBlocks,
            nowMs = guardNowMs,
        )
        AgentRuntime.setWechatLiveState(res)
        liveStateListener?.invoke(res)
        return res
    }

    fun confirmAndEnableLiveReceptionFromOcr(
        ocrBlocks: List<OcrLineBlock>,
        windowInput: WindowObservationInput,
        guardDecision: GuardDecision,
        wsOnline: Boolean,
        screenUnlocked: Boolean,
        explicitOneTimeUserConsent: Boolean = false,
    ): LiveReceptionStepResult {
        if (!explicitOneTimeUserConsent) {
            return enableLiveReceptionFromOcr(
                ocrBlocks = ocrBlocks,
                windowInput = windowInput,
                guardDecision = guardDecision,
                wsOnline = wsOnline,
                screenUnlocked = screenUnlocked,
                explicitOneTimeUserConsent = false,
            )
        }
        val confirmRes = confirmLiveReturnedToLatestPosition(
            windowInput = windowInput,
            guardDecision = guardDecision,
            screenUnlocked = screenUnlocked,
            ocrBlocks = ocrBlocks,
        )
        if (confirmRes.errorCode.isNotBlank()) {
            return confirmRes
        }
        return enableLiveReceptionFromOcr(
            ocrBlocks = ocrBlocks,
            windowInput = windowInput,
            guardDecision = guardDecision,
            wsOnline = wsOnline,
            screenUnlocked = screenUnlocked,
            explicitOneTimeUserConsent = true,
        )
    }

    fun enableLiveReceptionFromOcr(
        ocrBlocks: List<OcrLineBlock>,
        windowInput: WindowObservationInput,
        guardDecision: GuardDecision,
        wsOnline: Boolean,
        screenUnlocked: Boolean,
        explicitOneTimeUserConsent: Boolean = false,
    ): LiveReceptionStepResult {
        val guardNowMs = guardNowFor(windowInput)
        val contact = engine.getActiveVerifiedContact(guardNowMs)
        val res = liveEngine.enableFromOcr(
            ocrBlocks = ocrBlocks,
            input = windowInput,
            guardDecision = guardDecision,
            contactSession = contact,
            wsOnline = wsOnline,
            screenUnlocked = screenUnlocked,
            nowMs = guardNowMs,
            explicitOneTimeUserConsent = explicitOneTimeUserConsent,
        )
        if (res.status == LiveReceptionStatus.ACTIVE) {
            engine.markActiveContactChatEnteredFromOcr(guardNowMs)
        }
        engine.setLiveReceptionContinuity(res.status == LiveReceptionStatus.ACTIVE)
        AgentRuntime.setWechatLiveState(res)
        liveStateListener?.invoke(res)
        if (com.touchlink.android.BuildConfig.DEBUG && res.debugDiagnostic.isNotBlank()) {
            AgentRuntime.log("LIVE", res.debugDiagnostic)
        }
        if (com.touchlink.android.BuildConfig.DEBUG && res.mediaBoundaryRejectDiag.isNotBlank()) {
            AgentRuntime.log("LIVE", res.mediaBoundaryRejectDiag)
        }
        if (com.touchlink.android.BuildConfig.DEBUG && res.mediaBoundaryProbeDiag.isNotBlank()) {
            AgentRuntime.log("LIVE", res.mediaBoundaryProbeDiag)
        }
        if (com.touchlink.android.BuildConfig.DEBUG &&
            (res.status != LiveReceptionStatus.ACTIVE || res.errorCode.isNotBlank())
        ) {
            val guardDiag = engine.formatLiveGuardDiagnostic(
                nowMs = guardNowMs,
                windowId = windowInput.windowId,
            )
            if (guardDiag.isNotBlank()) {
                AgentRuntime.log("LIVE", guardDiag)
            }
            val attrDiag = engine.formatLiveGuardAttributionDiagnostic()
            if (attrDiag.isNotBlank()) {
                AgentRuntime.log("LIVE", attrDiag)
            }
        }
        AgentRuntime.log(
            "LIVE",
            "开启本机识字实时接待基线 state=${res.status.name} role=${contact?.role?.liveWire() ?: "none"}"
        )
        return res
    }

    fun stepLiveReceptionFromOcr(
        ocrBlocks: List<OcrLineBlock>,
        windowInput: WindowObservationInput,
        guardDecision: GuardDecision,
        wsOnline: Boolean,
        screenUnlocked: Boolean,
        explicitOneTimeUserConsent: Boolean = false,
    ): LiveReceptionStepResult {
        val guardNowMs = guardNowFor(windowInput)
        val contact = engine.getActiveVerifiedContact(guardNowMs)
        val res = liveEngine.stepFromOcr(
            ocrBlocks = ocrBlocks,
            input = windowInput,
            guardDecision = guardDecision,
            contactSession = contact,
            wsOnline = wsOnline,
            screenUnlocked = screenUnlocked,
            nowMs = guardNowMs,
            explicitOneTimeUserConsent = explicitOneTimeUserConsent,
        )
        if (res.contactSessionInvalidated) {
            engine.setLiveReceptionContinuity(false)
            if (!engine.hasPendingContactVerification()) {
                engine.clearContactVerificationForPrepare()
            }
            if (!screenUnlocked) {
                engine.onScreenLockedOrOff()
            }
            updateRuntimeVerification(if (!screenUnlocked) engine.checkScreenshotAllowed(guardNowMs) else guardDecision)
            AgentRuntime.log("LIVE", "本机识字实时接待已暂停并销毁会话凭证 code=${res.errorCode}")
        } else {
            engine.setLiveReceptionContinuity(res.status == LiveReceptionStatus.ACTIVE)
            if (res.newlyQueuedCount > 0) {
                engine.markActiveContactChatEnteredFromOcr(guardNowMs)
                AgentRuntime.log("LIVE", "本机识字已采集可见增量 queued=${res.newlyQueuedCount} pending=${res.pendingCount}")
            }
        }
        AgentRuntime.setWechatLiveState(res)
        liveStateListener?.invoke(res)
        if (com.touchlink.android.BuildConfig.DEBUG && res.debugDiagnostic.isNotBlank()) {
            AgentRuntime.log("LIVE", res.debugDiagnostic)
        }
        if (com.touchlink.android.BuildConfig.DEBUG && res.mediaBoundaryRejectDiag.isNotBlank()) {
            AgentRuntime.log("LIVE", res.mediaBoundaryRejectDiag)
        }
        if (com.touchlink.android.BuildConfig.DEBUG && res.errorCode.isNotBlank()) {
            val guardDiag = engine.formatLiveGuardDiagnostic(
                nowMs = guardNowMs,
                windowId = windowInput.windowId,
            )
            if (guardDiag.isNotBlank()) {
                AgentRuntime.log("LIVE", guardDiag)
            }
            val attrDiag = engine.formatLiveGuardAttributionDiagnostic()
            if (attrDiag.isNotBlank()) {
                AgentRuntime.log("LIVE", attrDiag)
            }
        }
        return res
    }

    fun resumeInterruptedLiveFromOcr(
        ocrBlocks: List<OcrLineBlock>,
        windowInput: WindowObservationInput,
        guardDecision: GuardDecision,
        wsOnline: Boolean,
        screenUnlocked: Boolean,
        priorTailAnchorText: String,
    ): LiveReceptionStepResult {
        val guardNowMs = guardNowFor(windowInput)
        val contact = engine.getActiveVerifiedContact(guardNowMs)
        val res = liveEngine.resumeInterruptedOcrWithPriorTailAnchor(
            ocrBlocks = ocrBlocks,
            input = windowInput,
            guardDecision = guardDecision,
            contactSession = contact,
            wsOnline = wsOnline,
            screenUnlocked = screenUnlocked,
            priorTailAnchorText = priorTailAnchorText,
            nowMs = guardNowMs,
            explicitOneTimeUserConsent = true,
        )
        if (res.status == LiveReceptionStatus.ACTIVE && res.errorCode.isBlank()) {
            engine.markActiveContactChatEnteredFromOcr(guardNowMs)
            engine.setLiveReceptionContinuity(true)
            AgentRuntime.log(
                "LIVE",
                "按中断前基线锚点恢复实时接待成功 queued=${res.newlyQueuedCount} pending=${res.pendingCount}",
            )
        } else {
            AgentRuntime.log(
                "LIVE",
                "按中断前基线锚点恢复实时接待未入队 code=${res.errorCode} detail=${res.messageZh}",
            )
        }
        AgentRuntime.setWechatLiveState(res)
        liveStateListener?.invoke(res)
        if (com.touchlink.android.BuildConfig.DEBUG && res.debugDiagnostic.isNotBlank()) {
            AgentRuntime.log("LIVE", res.debugDiagnostic)
        }
        if (com.touchlink.android.BuildConfig.DEBUG && res.errorCode.isNotBlank()) {
            val guardDiag = engine.formatLiveGuardDiagnostic(
                nowMs = guardNowMs,
                windowId = windowInput.windowId,
            )
            if (guardDiag.isNotBlank()) {
                AgentRuntime.log("LIVE", guardDiag)
            }
        }
        return res
    }

    fun disableLiveReception(reasonZh: String = "已手动停止接待当前会话"): LiveReceptionStepResult {
        val res = synchronized(managedLock) {
            manualStopSeq++
            liveSessionEpoch++
            engine.setLiveReceptionContinuity(false)
            liveEngine.resetSession(reasonZh, preserveSwitchCheckpoints = false, clearHistoryScrollBlock = false)
            liveEngine.snapshotState().also { AgentRuntime.setWechatLiveState(it) }
        }
        liveStateListener?.invoke(res)
        AgentRuntime.log("LIVE", "已手动停止当前会话接待")
        return res
    }

    fun onAccessibilityAuthorizationLost() {
        var notice: ContinuityInvalidationNotice? = null
        val resToPublish = synchronized(managedLock) {
            liveSessionEpoch++
            AgentRuntime.onAccessibilityConnectedChanged(false)
            scopedConsentManager.invalidateAll()
            liveEngine.clearSwitchCheckpoints()
            engine.setLiveReceptionContinuity(false)
            engine.onScreenLockedOrOff()
            val wasIdle = liveEngine.getStatus() == LiveReceptionStatus.IDLE
            liveEngine.onSessionInvalidated("无障碍授权已断开，实时接待已暂停，请重新核验", "A11Y_DISABLED")
            updateRuntimeVerification(engine.checkScreenshotAllowed())
            AgentRuntime.setWechatVerification(false, "")
            AgentRuntime.setWechatContactVerifyStatus("无障碍授权已断开，请开启无障碍后重新核验")
            notice = buildContinuityInvalidationNoticeLocked("A11Y_DISABLED", "无障碍授权已断开，请开启无障碍后重新核验")
            if (!wasIdle) {
                liveEngine.snapshotState().also { AgentRuntime.setWechatLiveState(it) }
            } else {
                null
            }
        }
        if (resToPublish != null) {
            liveStateListener?.invoke(resToPublish)
        }
        dispatchContinuityInvalidation(notice)
    }

    fun onWeChatWindowEvaluated(
        windowInput: WindowObservationInput,
        decision: GuardDecision,
        wsOnline: Boolean,
        screenUnlocked: Boolean,
        expectedSessionEpoch: Long? = null,
    ) {
        val liveCaptureActive = scopedCaptureActiveProbe?.invoke() == true
        var leaveNotice: ContinuityInvalidationNotice? = null
        val liveResToPublish = synchronized(managedLock) {
            if (prepareFlowActive) {
                return@synchronized null
            }
            if (expectedSessionEpoch != null && expectedSessionEpoch != liveSessionEpoch) {
                return@synchronized null
            }
            val cleanEvalPkg = windowInput.pkg.trim()
            val cloneOrChooserRisk = decision.source == WeChatWindowSource.CLONE_B ||
                decision.source == WeChatWindowSource.DUAL_APP_CHOOSER ||
                decision.errorCode == "IN_APP_ACCOUNT_SWITCHED" ||
                decision.errorCode == "IN_APP_ACCOUNT_SWITCH_UI" ||
                decision.errorCode == "CLONE_WINDOW_FORBIDDEN" ||
                decision.errorCode == "DUAL_APP_CHOOSER_ACTIVE" ||
                windowInput.osWindowUserMatchPrimary == false ||
                WeChatInAppAccountDetector.hasCloneTitleMarker(windowInput.windowTitle) ||
                WeChatInAppAccountDetector.isDualAppChooser(windowInput.nodes)
            val hasVisibleWindowConflict = windowInput.visibleWindows.any { win ->
                val winPkg = win.pkg.trim()
                win.osWindowUserMatchPrimary == false ||
                    WeChatInAppAccountDetector.hasCloneTitleMarker(win.windowTitle) ||
                    WeChatInAppAccountDetector.isWeChatPackage(winPkg) ||
                    !win.rootReadable ||
                    winPkg.isBlank() ||
                    (winPkg != AgentAccessibilityService.OWN_PACKAGE &&
                        winPkg != ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE) ||
                    (winPkg == ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE &&
                        (win.isFocused || win.isActive))
            }
            val isScopedConsentSurface = isScopedConsentSurfaceWindow(windowInput)
            val isLegitimateTouchLinkForeground = cleanEvalPkg == AgentAccessibilityService.OWN_PACKAGE &&
                decision.source == WeChatWindowSource.NON_WECHAT &&
                decision.errorCode.isBlank() &&
                !cloneOrChooserRisk &&
                !hasVisibleWindowConflict
            val wasVerified = AgentRuntime.wechatPrimaryVerified.value
            updateRuntimeVerification(
                decision = decision,
                preserveUnreadReconcileDiag = isLegitimateTouchLinkForeground,
            )
            val guardNowMs = guardNowFor(windowInput)
            val runtimeObservedNowMs = if (windowInput.sampleGuardNowInsideLock || windowInput.nowMs == WeChatGuardEngine.AUTO_LOCK_WALL_CLOCK_MS) {
                System.currentTimeMillis()
            } else {
                windowInput.nowMs
            }
            AgentRuntime.onLiveWindowOrContentObserved(
                pkg = cleanEvalPkg,
                activity = windowInput.activity,
                windowId = windowInput.windowId,
                nodeCount = windowInput.nodes.size,
                isWeChatAllowed = decision.allowed && decision.source == WeChatWindowSource.PRIMARY_VERIFIED,
                isOwnApp = isLegitimateTouchLinkForeground,
                nowMs = runtimeObservedNowMs,
            )
            val confirmedNonWeChatForeground = decision.source == WeChatWindowSource.NON_WECHAT &&
                windowInput.pkg.trim() != ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE &&
                windowInput.visibleWindows.isNotEmpty() &&
                windowInput.visibleWindows.none {
                    WeChatInAppAccountDetector.isWeChatPackage(it.pkg) || !it.rootReadable || it.pkg.isBlank()
                } &&
                windowInput.visibleWindows.any {
                    (it.isFocused || it.isActive) &&
                        it.rootReadable &&
                        it.pkg.isNotBlank() &&
                        it.pkg != ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE
                }
            if ((cloneOrChooserRisk && (engine.hasActiveContinuityVerification() || liveCaptureActive || scopedConsentManager.hasAnyPendingPrompt())) ||
                (confirmedNonWeChatForeground && !isScopedConsentSurface &&
                    (engine.hasActiveContinuityVerification() || liveCaptureActive || engine.hasPendingContactVerification()))
            ) {
                val leaveCode = when {
                    decision.source == WeChatWindowSource.DUAL_APP_CHOOSER -> "DUAL_APP_CHOOSER_ACTIVE"
                    decision.errorCode == "IN_APP_ACCOUNT_SWITCHED" -> "IN_APP_ACCOUNT_SWITCHED"
                    cloneOrChooserRisk -> "CLONE_WINDOW_FORBIDDEN"
                    else -> "NOT_IN_WECHAT"
                }
                val leaveReason = decision.reasonZh.ifBlank {
                    if (cloneOrChooserRisk) "检测到分身微信或切换账号风险，已中止连续核验" else "已离开主微信前台，单应用核验已释放，请切回主微信重新点「核验」"
                }
                scopedConsentManager.invalidateAll()
                engine.invalidateOnConfirmedForegroundLeave(leaveCode, leaveReason)
                updateRuntimeVerification(
                    decision = engine.checkScreenshotAllowed(guardNowMs),
                    preserveUnreadReconcileDiag = isLegitimateTouchLinkForeground,
                )
                leaveNotice = buildContinuityInvalidationNoticeLocked(leaveCode, leaveReason)
            }
            if (!screenUnlocked ||
                !wsOnline ||
                !WeChatInAppAccountDetector.isWeChatPackage(windowInput.pkg) ||
                decision.source == WeChatWindowSource.NON_WECHAT ||
                decision.source == WeChatWindowSource.CLONE_B ||
                decision.source == WeChatWindowSource.DUAL_APP_CHOOSER ||
                windowInput.osWindowUserMatchPrimary == false ||
                WeChatInAppAccountDetector.hasCloneTitleMarker(windowInput.windowTitle) ||
                !decision.allowed ||
                decision.source != WeChatWindowSource.PRIMARY_VERIFIED ||
                !decision.inAppAccountVerified
            ) {
                liveEngine.clearSwitchCheckpoints()
            }
            if (engine.hasPendingContactVerification() && !isScopedConsentSurface) {
                processContactProbe(windowInput, decision, primaryLost = wasVerified && !AgentRuntime.wechatPrimaryVerified.value)
            }
            if (!engine.hasPendingContactVerification() &&
                liveEngine.getStatus() != LiveReceptionStatus.IDLE &&
                liveEngine.currentSessionToken() > 0L
            ) {
                val contact = engine.getActiveVerifiedContact(guardNowMs)
                val res = liveEngine.step(
                    input = windowInput,
                    guardDecision = decision,
                    contactSession = contact,
                    wsOnline = wsOnline,
                    screenUnlocked = screenUnlocked,
                    nowMs = guardNowMs,
                )
                if (res.contactSessionInvalidated) {
                    engine.setLiveReceptionContinuity(false)
                    if (!screenUnlocked) {
                        engine.onScreenLockedOrOff()
                    }
                    if (!engine.hasPendingContactVerification()) {
                        engine.clearContactVerificationForPrepare()
                    }
                    updateRuntimeVerification(if (!screenUnlocked) engine.checkScreenshotAllowed(guardNowMs) else decision)
                    AgentRuntime.log("LIVE", "实时接待已暂停并销毁会话凭证 code=${res.errorCode}")
                } else {
                    engine.setLiveReceptionContinuity(res.status == LiveReceptionStatus.ACTIVE)
                    if (res.newlyQueuedCount > 0) {
                        AgentRuntime.log("LIVE", "已增量采集新消息 queued=${res.newlyQueuedCount} pending=${res.pendingCount}")
                    }
                }
                AgentRuntime.setWechatLiveState(res)
                res
            } else {
                null
            }
        }
        if (liveResToPublish != null) {
            liveStateListener?.invoke(liveResToPublish)
        }
        dispatchContinuityInvalidation(leaveNotice)
    }

    fun onConnectionStateChanged(
        wsOnline: Boolean,
        expectedSessionToken: Long? = null,
    ) {
        val applied = liveEngine.onConnectionStateChanged(wsOnline, expectedSessionToken)
        if (applied) {
            val res = liveEngine.snapshotState()
            AgentRuntime.setWechatLiveState(res)
            liveStateListener?.invoke(res)
            AgentRuntime.log(
                "LIVE",
                if (wsOnline) "网络已恢复，实时接待恢复就绪" else "网络或服务已断开，实时接待已暂停"
            )
        }
    }

    fun expireLiveSessionIfReceiptExpired(nowMs: Long = System.currentTimeMillis()): Boolean {
        val res = synchronized(managedLock) {
            val expired = liveEngine.expireIfReceiptExpired(nowMs) ?: return@synchronized null
            liveSessionEpoch++
            engine.setLiveReceptionContinuity(false)
            if (!engine.hasPendingContactVerification()) {
                engine.clearContactVerificationForPrepare()
            }
            updateRuntimeVerification(engine.checkScreenshotAllowed(nowMs))
            AgentRuntime.setWechatLiveState(expired)
            expired
        } ?: return false
        liveStateListener?.invoke(res)
        AgentRuntime.log("LIVE", "联系人核验回执已到期，实时接待已暂停并销毁会话凭证 unconfirmed=${res.unconfirmedCountAtInterruption}")
        return true
    }

    fun onScreenLockedOrOff() {
        var notice: ContinuityInvalidationNotice? = null
        val resToPublish = synchronized(managedLock) {
            liveSessionEpoch++
            AgentRuntime.onAccessibilityConnectedChanged(false)
            scopedConsentManager.invalidateAll()
            engine.onScreenLockedOrOff()
            liveEngine.clearSwitchCheckpoints()
            val wasIdle = liveEngine.getStatus() == LiveReceptionStatus.IDLE
            liveEngine.onSessionInvalidated(
                "屏幕已熄屏或锁定，实时接待已暂停，解锁后请重新核验当前会话",
                "SCREEN_LOCKED",
            )
            AgentRuntime.setWechatVerification(false, "")
            AgentRuntime.setWechatContactVerifyStatus("屏幕已锁定，请解锁后重新核验")
            notice = buildContinuityInvalidationNoticeLocked("SCREEN_LOCKED", "屏幕已锁定或熄屏，请解锁后重新核验")
            if (!wasIdle) {
                liveEngine.snapshotState().also { AgentRuntime.setWechatLiveState(it) }
            } else {
                null
            }
        }
        if (resToPublish != null) {
            liveStateListener?.invoke(resToPublish)
            AgentRuntime.log("LIVE", "屏幕已锁定或熄屏，已暂停实时接待并销毁会话凭证")
        }
        dispatchContinuityInvalidation(notice)
    }

    fun onWeChatScroll(scrolledUp: Boolean) {
        liveEngine.onScrollEvent(scrolledUp)
    }

    fun onWeChatScroll(scrolledUp: Boolean, windowId: Int) {
        liveEngine.onWeChatScrollEvent(scrolledUp = scrolledUp, windowId = windowId)
    }

    fun getActiveManagedProfile(): WeChatManagedProfileState = activeManagedProfile

    fun hasActiveManagedProfile(currentDeviceId: String): Boolean {
        val cur = activeManagedProfile
        val cleanId = currentDeviceId.trim()
        return cur.active &&
            cleanId.isNotEmpty() &&
            cur.deviceId == cleanId &&
            cur.subscriptionId.isNotBlank() &&
            cur.bindingVersion > 0 &&
            cur.cloneSlot == "primary" &&
            cur.wechatId.isNotBlank()
    }

    private fun hasValidManagedProfileLocked(settings: AgentSettings?): Boolean {
        val managed = activeManagedProfile
        return managed.active &&
            managed.deviceId.isNotBlank() &&
            managed.subscriptionId.isNotBlank() &&
            managed.bindingVersion > 0 &&
            managed.cloneSlot == "primary" &&
            managed.wechatId.isNotBlank() &&
            (settings == null ||
                (settings.deviceId.trim() == managed.deviceId && settings.deviceToken.isNotBlank()))
    }

    fun effectiveBoundWechatId(settings: AgentSettings): String {
        val cur = activeManagedProfile
        return if (cur.active &&
            cur.deviceId == settings.deviceId.trim() &&
            settings.deviceToken.isNotBlank() &&
            cur.subscriptionId.isNotBlank() &&
            cur.bindingVersion > 0 &&
            cur.cloneSlot == "primary" &&
            cur.wechatId.isNotBlank()
        ) {
            cur.wechatId
        } else {
            settings.wechatCsBoundId.trim()
        }
    }

    fun effectiveBoundAccountName(settings: AgentSettings): String {
        val cur = activeManagedProfile
        return if (cur.active &&
            cur.deviceId == settings.deviceId.trim() &&
            settings.deviceToken.isNotBlank() &&
            cur.subscriptionId.isNotBlank() &&
            cur.bindingVersion > 0 &&
            cur.cloneSlot == "primary" &&
            cur.wechatId.isNotBlank()
        ) {
            cur.wechatAccountName
        } else {
            settings.wechatCsBoundName.trim()
        }
    }

    fun applyManagedProfile(
        profile: WeChatManagedProfileState,
        settings: AgentSettings? = null,
    ): ManagedApplyOutcome {
        var notice: ContinuityInvalidationNotice? = null
        val outcome = synchronized(managedLock) {
            if (settings != null) {
                lastManualSettings = settings
            }
            val effectiveSettings = settings ?: lastManualSettings
            if (!profile.active ||
                profile.deviceId.isBlank() ||
                profile.subscriptionId.isBlank() ||
                profile.bindingVersion <= 0 ||
                profile.cloneSlot != "primary" ||
                profile.wechatId.isBlank()
            ) {
                if (clearManagedProfileLocked("受管主微信配置参数无效，已停止旧核验", effectiveSettings)) {
                    notice = buildContinuityInvalidationNoticeLocked(
                        "MANAGED_PROFILE_REQUIRED",
                        "受管主微信配置参数无效，已停止旧核验",
                    )
                }
                return@synchronized ManagedApplyOutcome(
                    accepted = false,
                    changed = false,
                    verificationReset = true,
                    errorCode = "INVALID_MANAGED_PROFILE",
                )
            }
            if (effectiveSettings != null &&
                (effectiveSettings.deviceId.trim() != profile.deviceId || effectiveSettings.deviceToken.isBlank())
            ) {
                if (clearManagedProfileLocked("当前设备与受管配置不匹配，已停止旧核验", effectiveSettings)) {
                    notice = buildContinuityInvalidationNoticeLocked(
                        "MANAGED_PROFILE_REQUIRED",
                        "当前设备与受管配置不匹配，已停止旧核验",
                    )
                }
                return@synchronized ManagedApplyOutcome(
                    accepted = false,
                    changed = false,
                    verificationReset = true,
                    errorCode = "DEVICE_MISMATCH",
                )
            }

            val prev = activeManagedProfile
            if (prev.active &&
                prev.deviceId == profile.deviceId &&
                prev.subscriptionId == profile.subscriptionId &&
                prev.bindingVersion == profile.bindingVersion &&
                prev.cloneSlot == profile.cloneSlot &&
                prev.wechatId == profile.wechatId &&
                prev.wechatAccountName == profile.wechatAccountName
            ) {
                val permContactsChanged = profile.permanentVerifiedContacts != prev.permanentVerifiedContacts
                val reconcileStateChanged = profile.needsUnreadReconcile != prev.needsUnreadReconcile ||
                    profile.reconcileEpoch != prev.reconcileEpoch || profile.reconcileTailProofs != prev.reconcileTailProofs
                if (profile.knownContactTails != prev.knownContactTails ||
                    profile.knownContactTailDigests != prev.knownContactTailDigests || permContactsChanged || reconcileStateChanged
                ) {
                    activeManagedProfile = prev.copy(
                        knownContactTails = profile.knownContactTails,
                        knownContactTailDigests = profile.knownContactTailDigests,
                        permanentVerifiedContacts = profile.permanentVerifiedContacts,
                        needsUnreadReconcile = profile.needsUnreadReconcile,
                        reconcileEpoch = profile.reconcileEpoch,
                        reconcileTailProofs = profile.reconcileTailProofs,
                    )
                    AgentRuntime.setWechatManagedProfile(activeManagedProfile)
                }
                engine.updateConfig(effectiveConfigLocked(effectiveSettings))
                if (permContactsChanged || profile.reconcileEpoch.isNotBlank()) {
                    mergeServerPermanentContactsIntoVaultLocked(activeManagedProfile)
                }
                hydratePermanentVaultLocked()
                syncRuntimeBindingEpochLocked(effectiveSettings)
                refreshSensitiveContextLocked(effectiveSettings)
                return@synchronized ManagedApplyOutcome(
                    accepted = true,
                    changed = false,
                    verificationReset = false,
                )
            }

            val hadContinuityOrPrompt = prev.active &&
                (engine.hasActiveContinuityVerification() || scopedConsentManager.hasAnyPendingPrompt())
            val candidateVault = engine.exportPermanentVerificationVault() ?: loadStoredPermanentVaultLocked()
            val prevWasSameIdentity = !prev.active &&
                candidateVault?.let { v ->
                    v.primaryWechatId == profile.wechatId &&
                        v.subscriptionId == profile.subscriptionId &&
                        v.bindingVersion == profile.bindingVersion &&
                        v.managedProfileActive
                } == true
            if (!prevWasSameIdentity) {
                stopAndClearVerificationLocked("受管主微信配置已同步更新，请打开主微信「我」页完成核验")
            }
            val normalized = profile.copy(
                active = true,
                syncStatus = ManagedProfileSyncStatus.SYNCED_PENDING_VERIFY,
            )
            activeManagedProfile = normalized
            AgentRuntime.setWechatManagedProfile(normalized)
            syncRuntimeBindingEpochLocked(effectiveSettings)
            if (!prevWasSameIdentity) {
                AgentRuntime.bumpLoginEpoch()
            }
            engine.updateConfig(effectiveConfigLocked(effectiveSettings))
            mergeServerPermanentContactsIntoVaultLocked(normalized)
            hydratePermanentVaultLocked()
            refreshSensitiveContextLocked(effectiveSettings)
            continuityStateEpoch++
            if (hadContinuityOrPrompt) {
                notice = buildContinuityInvalidationNoticeLocked(
                    "WECHAT_CONFIG_CHANGED",
                    "受管主微信配置已同步更新，请重新发起核验",
                )
            }
            ManagedApplyOutcome(
                accepted = true,
                changed = true,
                verificationReset = !prevWasSameIdentity,
            )
        }
        dispatchContinuityInvalidation(notice)
        return outcome
    }

    fun knownManagedContactTails(): Map<String, String> = synchronized(managedLock) {
        if (activeManagedProfile.active) activeManagedProfile.knownContactTails else emptyMap()
    }

    fun managedNeedsUnreadReconcile(): Boolean = synchronized(managedLock) {
        activeManagedProfile.active && activeManagedProfile.needsUnreadReconcile
    }

    fun managedReconcileEpoch(): String = synchronized(managedLock) {
        if (activeManagedProfile.active) activeManagedProfile.reconcileEpoch else ""
    }

    fun managedPermanentContacts(): List<ManagedPermanentContactSeed> = synchronized(managedLock) {
        if (activeManagedProfile.active) activeManagedProfile.permanentVerifiedContacts else emptyList()
    }

    fun clearManagedProfile(
        reasonZh: String = "受管主微信状态已清除，请重新核验",
        settings: AgentSettings? = null,
    ): Boolean {
        var notice: ContinuityInvalidationNotice? = null
        val cleared = synchronized(managedLock) {
            if (settings != null) {
                lastManualSettings = settings
            }
            clearManagedProfileLocked(reasonZh, settings ?: lastManualSettings).also { wasActive ->
                if (wasActive) {
                    notice = buildContinuityInvalidationNoticeLocked("MANAGED_PROFILE_REQUIRED", reasonZh)
                }
            }
        }
        dispatchContinuityInvalidation(notice)
        return cleared
    }

    private fun clearManagedProfileLocked(
        reasonZh: String,
        effectiveSettings: AgentSettings?,
    ): Boolean {
        val wasActive = activeManagedProfile.active
        activeManagedProfile = WeChatManagedProfileState()
        AgentRuntime.setWechatManagedProfile(activeManagedProfile)
        if (wasActive) {
            stopAndClearVerificationLocked(reasonZh)
            AgentRuntime.bumpLoginEpoch()
        }
        syncRuntimeBindingEpochLocked(effectiveSettings)
        engine.updateConfig(effectiveConfigLocked(effectiveSettings))
        refreshSensitiveContextLocked(effectiveSettings)
        return wasActive
    }

    @Volatile
    private var permanentVaultLoadHook: (() -> PermanentVerificationVaultSnapshot?)? = null
    @Volatile
    private var permanentVaultSaveHook: ((PermanentVerificationVaultSnapshot?) -> Unit)? = null

    fun installPermanentVaultStore(
        load: () -> PermanentVerificationVaultSnapshot?,
        save: (PermanentVerificationVaultSnapshot?) -> Unit,
    ) = synchronized(managedLock) {
        permanentVaultLoadHook = load
        permanentVaultSaveHook = save
        hydratePermanentVaultLocked()
    }

    fun removePermanentVerifiedContact(
        role: ContactVerificationRole,
        stableContactId: String,
    ) = synchronized(managedLock) {
        if (engine.removePermanentVerifiedContact(role, stableContactId)) {
            persistPermanentVaultLocked()
        }
    }

    private fun loadStoredPermanentVaultLocked(): PermanentVerificationVaultSnapshot? {
        val loader = permanentVaultLoadHook ?: return null
        return runCatching { loader.invoke() }.getOrNull()
    }

    private fun persistPermanentVaultLocked() {
        val saver = permanentVaultSaveHook ?: return
        runCatching { saver.invoke(engine.exportPermanentVerificationVault()) }
    }

    private fun mergeServerPermanentContactsIntoVaultLocked(profile: WeChatManagedProfileState) {
        if (!profile.active || profile.wechatId.isBlank() || profile.subscriptionId.isBlank() || profile.bindingVersion <= 0) {
            return
        }
        val authoritative = profile.reconcileEpoch.isNotBlank()
        if (!authoritative && profile.permanentVerifiedContacts.isEmpty()) return
        val saver = permanentVaultSaveHook
        val existing = (loadStoredPermanentVaultLocked() ?: engine.exportPermanentVerificationVault())?.takeIf { v ->
            v.primaryWechatId == profile.wechatId &&
                v.subscriptionId == profile.subscriptionId &&
                v.bindingVersion == profile.bindingVersion &&
                v.managedProfileActive
        }
        val nowMs = System.currentTimeMillis()
        val mergedByKey = LinkedHashMap<String, VerifiedContactSession>()
        val keep = { c: VerifiedContactSession ->
            !authoritative || profile.permanentVerifiedContacts.any { seed ->
                seed.stableContactId == c.stableContactId && seed.contactVerificationId == c.serverVerificationId &&
                    seed.displayName == c.displayTitle &&
                    (seed.liveRole == "operator") == (c.role == ContactVerificationRole.MANAGER)
            }
        }
        val removed = (existing?.contacts.orEmpty() + engine.exportPermanentVerificationVault()?.contacts.orEmpty())
            .filterNot(keep)
        for (c in removed) engine.removePermanentVerifiedContact(c.role, c.stableContactId)
        if (removed.isNotEmpty()) {
            liveSessionEpoch++
            scopedConsentManager.invalidateAll()
            liveEngine.resetSession("受管联系人核验已变更")
            AgentRuntime.setWechatContactVerification(false, "", "", false, "")
        }
        existing?.contacts?.filter(keep)?.forEach { c ->
            mergedByKey["${c.role.wire}:${c.stableContactId}"] = c
        }
        if (existing == null && profile.permanentVerifiedContacts.isEmpty()) return
        var addedAny = false
        for (seed in profile.permanentVerifiedContacts) {
            val role = if (seed.liveRole == "operator") ContactVerificationRole.MANAGER else ContactVerificationRole.CUSTOMER
            val key = "${role.wire}:${seed.stableContactId}"
            if (!mergedByKey.containsKey(key)) {
                mergedByKey[key] = VerifiedContactSession(
                    verificationId = seed.contactVerificationId,
                    role = role,
                    stableContactId = seed.stableContactId,
                    displayTitle = seed.displayName,
                    profileNickname = seed.displayName,
                    primaryWechatId = profile.wechatId,
                    androidUserId = 0,
                    cloneSlot = "primary",
                    windowId = -1,
                    chatWindowTitle = seed.displayName,
                    inboundConfirmed = true,
                    pairingCode = "",
                    sourceProof = seed.sourceProof,
                    verifiedAtMs = nowMs,
                    expiresAtMs = Long.MAX_VALUE,
                    dedupeKey = seed.dedupeKey,
                    serverVerificationId = seed.contactVerificationId,
                    subscriptionId = profile.subscriptionId,
                    bindingVersion = profile.bindingVersion,
                    chatEntered = true,
                    captureConsentMode = "explicit_one_time_user_consent",
                    serverVerifiedAtMs = nowMs,
                    serverExpiresAtMs = Long.MAX_VALUE,
                    managedProfileActive = true,
                )
                addedAny = true
            }
        }
        if (existing == null || addedAny || removed.isNotEmpty()) {
            val updatedVault = PermanentVerificationVaultSnapshot(
                primaryWechatId = profile.wechatId,
                primaryWechatName = profile.wechatAccountName.ifBlank { existing?.primaryWechatName.orEmpty() },
                primaryByOcr = existing?.primaryByOcr ?: true,
                primaryVerifiedAtMs = existing?.primaryVerifiedAtMs?.takeIf { it > 0L } ?: nowMs,
                subscriptionId = profile.subscriptionId,
                bindingVersion = profile.bindingVersion,
                managedProfileActive = true,
                contacts = mergedByKey.values.toList(),
            )
            runCatching { saver?.invoke(updatedVault) }
            engine.hydratePermanentVerificationVault(updatedVault)
        }
    }

    private fun hydratePermanentVaultLocked() {
        val loader = permanentVaultLoadHook ?: return
        val vault = runCatching { loader.invoke() }.getOrNull() ?: return
        val profile = activeManagedProfile
        if (profile.active && profile.reconcileEpoch.isNotBlank() && vault.contacts.any { contact ->
                profile.permanentVerifiedContacts.none { it.contactVerificationId == contact.serverVerificationId &&
                    it.stableContactId == contact.stableContactId && it.displayName == contact.displayTitle &&
                    (it.liveRole == "operator") == (contact.role == ContactVerificationRole.MANAGER) }
            }) return
        if (engine.hydratePermanentVerificationVault(vault) && engine.hasPermanentPrimaryProof()) {
            val wxId = vault.primaryWechatId.trim()
            if (wxId.isNotEmpty()) {
                AgentRuntime.setWechatVerification(true, wxId)
            }
            val firstContact = vault.contacts.firstOrNull()
            if (firstContact != null) {
                AgentRuntime.setWechatContactVerification(
                    true,
                    firstContact.stableContactId,
                    firstContact.displayTitle,
                    firstContact.serverVerificationId.isNotBlank(),
                    firstContact.serverVerificationId,
                )
            }
        }
    }

    private fun stopAndClearVerificationLocked(reasonZh: String) {
        liveSessionEpoch++
        scopedConsentManager.invalidateAll()
        engine.resetAllVerificationForManagedChange()
        persistPermanentVaultLocked()
        val wasLiveIdle = liveEngine.getStatus() == LiveReceptionStatus.IDLE
        liveEngine.resetSession(reasonZh)
        AgentRuntime.setWechatVerification(false, "")
        AgentRuntime.setWechatContactVerification(false, "", "", false, "")
        AgentRuntime.setWechatContactVerifyStatus(WeChatPrivacySanitizer.redactStrictWeChatMessage(reasonZh))
        if (!wasLiveIdle) {
            val res = liveEngine.snapshotState()
            AgentRuntime.setWechatLiveState(res)
            liveStateListener?.invoke(res)
        }
    }

    fun invalidateIssuedWeChatIdentity(
        reasonZh: String = "主微信核验身份已失效，请重新核验",
        errorCode: String = "WECHAT_PRIMARY_UNVERIFIED",
    ) {
        val notice = synchronized(managedLock) {
            invalidateIssuedPersonalIdentityLocked(reasonZh, errorCode)
            buildContinuityInvalidationNoticeLocked(errorCode, reasonZh)
        }
        dispatchContinuityInvalidation(notice)
    }

    private fun invalidateIssuedPersonalIdentityLocked(
        reasonZh: String,
        errorCode: String,
    ) {
        liveSessionEpoch++
        scopedConsentManager.invalidateAll()
        engine.onScreenLockedOrOff()
        liveEngine.clearSwitchCheckpoints()
        val wasLiveIdle = liveEngine.getStatus() == LiveReceptionStatus.IDLE
        liveEngine.onSessionInvalidated(reasonZh, errorCode)
        updateRuntimeVerification(engine.checkScreenshotAllowed())
        AgentRuntime.setWechatContactVerifyStatus(WeChatPrivacySanitizer.redactStrictWeChatMessage(reasonZh))
        if (!wasLiveIdle) {
            val res = liveEngine.snapshotState()
            AgentRuntime.setWechatLiveState(res)
            liveStateListener?.invoke(res)
        }
    }

    fun clearPersonalBindingOnAuthFailure(
        previous: AgentSettings,
        reasonZh: String = "个人平台登录已过期或退出，已清除原个人账号与核验身份",
        errorCode: String = "PERSONAL_AUTH_INVALID",
    ): AgentSettings {
        var notice: ContinuityInvalidationNotice? = null
        val cleared = synchronized(managedLock) {
            val res = previous.copy(
                wechatCsCloneSlot = "primary",
                wechatCsBoundName = "",
                wechatCsBoundId = "",
                wechatCsSubscriptionId = "",
                wechatCsBindingVersion = 0,
            )
            lastManualSettings = res
            AgentRuntime.bumpLoginEpoch()
            val storedManagedVault = loadStoredPermanentVaultLocked()?.managedProfileActive == true ||
                previous.wechatCsSubscriptionId.isNotBlank()
            if (!hasValidManagedProfileLocked(res) && !storedManagedVault) {
                invalidateIssuedPersonalIdentityLocked(reasonZh, errorCode)
                notice = buildContinuityInvalidationNoticeLocked(errorCode, reasonZh)
            }
            val syncNotice = syncSettingsLocked(res)
            if (notice == null) {
                notice = syncNotice
            }
            res
        }
        dispatchContinuityInvalidation(notice)
        return cleared
    }

    fun syncPrimaryBindingFromPlatform(
        previous: AgentSettings,
        synced: WeChatCsBindingInfo?,
    ): AgentSettings {
        var notice: ContinuityInvalidationNotice? = null
        val result = synchronized(managedLock) {
            if (synced == null) {
                val cleared = previous.copy(
                    wechatCsCloneSlot = "primary",
                    wechatCsBoundName = "",
                    wechatCsBoundId = "",
                    wechatCsSubscriptionId = "",
                    wechatCsBindingVersion = 0,
                )
                lastManualSettings = cleared
                if (!hasValidManagedProfileLocked(cleared)) {
                    invalidateIssuedPersonalIdentityLocked(
                        "同步服务端主号失败，已清空本地缓存与核验身份",
                        "PRIMARY_SYNC_FAILED",
                    )
                    notice = buildContinuityInvalidationNoticeLocked(
                        "PRIMARY_SYNC_FAILED",
                        "同步服务端主号失败，已清空本地缓存与核验身份",
                    )
                }
                val syncNotice = syncSettingsLocked(cleared)
                if (notice == null) {
                    notice = syncNotice
                }
                return@synchronized cleared
            }
            val cleanName = synced.accountName.trim()
            val cleanId = synced.wechatId.trim()
            val cleanSub = synced.subscriptionId.trim()
            val cleanVer = synced.bindingVersion?.takeIf { it > 0 } ?: 0
            val missingIdentity = cleanId.isEmpty() || cleanSub.isEmpty() || cleanVer <= 0
            val updated = previous.copy(
                wechatCsCloneSlot = "primary",
                wechatCsBoundName = if (missingIdentity) "" else cleanName,
                wechatCsBoundId = if (missingIdentity) "" else cleanId,
                wechatCsSubscriptionId = if (cleanSub.isEmpty() || (cleanId.isNotEmpty() && cleanVer <= 0)) "" else cleanSub,
                wechatCsBindingVersion = if (missingIdentity) 0 else cleanVer,
            )
            val changed = updated.wechatCsBoundName != previous.wechatCsBoundName.trim() ||
                updated.wechatCsBoundId != previous.wechatCsBoundId.trim() ||
                updated.wechatCsSubscriptionId != previous.wechatCsSubscriptionId.trim() ||
                updated.wechatCsBindingVersion != previous.wechatCsBindingVersion
            lastManualSettings = updated
            if (!hasValidManagedProfileLocked(updated) && (missingIdentity || changed)) {
                val msg = if (missingIdentity) "服务端主号字段为空，已清空本地缓存与核验身份" else "服务端主号配置已更新，请重新核验当前微信身份"
                val code = if (missingIdentity) "PRIMARY_BINDING_EMPTY" else "WECHAT_CONFIG_CHANGED"
                invalidateIssuedPersonalIdentityLocked(msg, code)
                notice = buildContinuityInvalidationNoticeLocked(code, msg)
            }
            val syncNotice = syncSettingsLocked(updated)
            if (notice == null) {
                notice = syncNotice
            }
            updated
        }
        dispatchContinuityInvalidation(notice)
        return result
    }

    private fun syncRuntimeBindingEpochLocked(settings: AgentSettings?) {
        val managed = activeManagedProfile
        val effDeviceId = if (managed.active && managed.deviceId.isNotBlank()) {
            managed.deviceId
        } else {
            settings?.deviceId.orEmpty()
        }
        val cfg = effectiveConfigLocked(settings)
        AgentRuntime.updateBindingEpochIdentity(
            subscriptionId = cfg.subscriptionId,
            deviceId = effDeviceId,
            bindingVersion = cfg.bindingVersion ?: 0,
            primaryWechatId = cfg.boundWechatId,
        )
    }

    private fun effectiveConfigLocked(settings: AgentSettings?): WeChatIsolationConfig {
        if (hasValidManagedProfileLocked(settings)) {
            val managed = activeManagedProfile
            return WeChatIsolationConfig(
                sameDeviceDualMode = true,
                csSlot = "primary",
                managerSlot = "clone",
                boundAccountName = managed.wechatAccountName,
                boundWechatId = managed.wechatId,
                managerDisplayName = settings?.wechatManagerDisplayName.orEmpty(),
                subscriptionId = managed.subscriptionId,
                bindingVersion = managed.bindingVersion.takeIf { it > 0 },
                managedProfileActive = true,
            )
        }
        return if (settings != null) {
            WeChatIsolationConfig(
                sameDeviceDualMode = settings.wechatDualModeSameDevice,
                csSlot = settings.wechatCsCloneSlot,
                managerSlot = "clone",
                boundAccountName = settings.wechatCsBoundName,
                boundWechatId = settings.wechatCsBoundId,
                managerDisplayName = settings.wechatManagerDisplayName,
                subscriptionId = settings.wechatCsSubscriptionId,
                bindingVersion = settings.wechatCsBindingVersion.takeIf { it > 0 },
                managedProfileActive = false,
            )
        } else {
            WeChatIsolationConfig()
        }
    }

    private fun refreshSensitiveContextLocked(settings: AgentSettings?) {
        val managed = activeManagedProfile
        AgentRuntime.updateSensitiveContext(
            settings?.deviceToken.orEmpty(),
            settings?.sessionJwt.orEmpty(),
            settings?.unihubAccessToken.orEmpty(),
            settings?.userDisplayName.orEmpty(),
            settings?.wechatCsBoundId.orEmpty(),
            settings?.wechatCsBoundName.orEmpty(),
            managed.wechatId,
            managed.wechatAccountName,
        )
    }

    fun syncSettings(settings: AgentSettings) {
        val notice = synchronized(managedLock) {
            syncSettingsLocked(settings)
        }
        dispatchContinuityInvalidation(notice)
    }

    private fun syncSettingsLocked(settings: AgentSettings): ContinuityInvalidationNotice? {
        lastManualSettings = settings
        val managed = activeManagedProfile
        if (managed.active &&
            (settings.deviceId.trim() != managed.deviceId || settings.deviceToken.isBlank())
        ) {
            val cleared = clearManagedProfileLocked("设备已更换或认证已失效，已清除受管配置并停止旧核验", settings)
            return if (cleared) {
                buildContinuityInvalidationNoticeLocked(
                    "MANAGED_PROFILE_REQUIRED",
                    "设备已更换或认证已失效，已清除受管配置并停止旧核验",
                )
            } else {
                null
            }
        }
        val invalidated = engine.updateConfig(effectiveConfigLocked(settings))
        hydratePermanentVaultLocked()
        syncRuntimeBindingEpochLocked(settings)
        refreshSensitiveContextLocked(settings)
        val preservePendingManagedVault = !activeManagedProfile.active &&
            settings.wechatCsBoundId.trim().isEmpty() &&
            loadStoredPermanentVaultLocked()?.managedProfileActive == true
        if (invalidated) {
            if (!preservePendingManagedVault) {
                persistPermanentVaultLocked()
            }
            AgentRuntime.bumpLoginEpoch()
            scopedConsentManager.invalidateAll()
            val wasLiveIdle = liveEngine.getStatus() == LiveReceptionStatus.IDLE
            liveEngine.onSessionInvalidated("主微信配置已变更，实时接待已暂停，请重新核验", "WECHAT_CONFIG_CHANGED")
            updateRuntimeVerification(engine.checkScreenshotAllowed())
            if (!wasLiveIdle) {
                val res = liveEngine.snapshotState()
                AgentRuntime.setWechatLiveState(res)
                liveStateListener?.invoke(res)
            }
            return buildContinuityInvalidationNoticeLocked("WECHAT_CONFIG_CHANGED", "主微信配置已变更，请重新发起核验")
        }
        return null
    }

    fun refreshSystemProbe(context: Context): ProfileProbeSnapshot {
        val myUser = Process.myUserHandle()
        val myUserId = runCatching { Process.myUid() / 100_000 }.getOrDefault(0)
        val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
        val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager

        val profiles = runCatching {
            launcherApps?.profiles ?: userManager?.userProfiles ?: listOf(myUser)
        }.getOrDefault(listOf(myUser))

        var wechatProfiles = 0
        var cloneDetected = false
        val details = mutableListOf<String>()

        for (profile in profiles) {
            val hasWeChat = runCatching {
                launcherApps?.getActivityList(WECHAT_PACKAGE, profile)?.isNotEmpty() == true
            }.getOrDefault(false)
            if (hasWeChat) {
                wechatProfiles++
            }
            val userType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && launcherApps != null) {
                runCatching { launcherApps.getLauncherUserInfo(profile)?.userType.orEmpty() }.getOrDefault("")
            } else {
                ""
            }
            val isCloneType = userType == UserManager.USER_TYPE_PROFILE_CLONE
            if (hasWeChat && (profile != myUser || isCloneType)) {
                cloneDetected = true
            }
            details.add("${profile}(wx=$hasWeChat${if (userType.isNotEmpty()) ",type=$userType" else ""})")
        }

        val listenerEnabledInSettings = isNotificationListenerEnabled(context)
        if (!listenerEnabledInSettings && !WeChatNotificationListenerService.connected.value) {
            engine.setNotificationListenerConnected(false)
        } else if (WeChatNotificationListenerService.connected.value) {
            engine.setNotificationListenerConnected(true)
        }

        val probe = ProfileProbeSnapshot(
            profilesWithWeChatCount = wechatProfiles,
            cloneProfileDetected = cloneDetected,
            primaryUserId = myUserId,
            probeMethod = if (launcherApps != null) "launcher_apps" else "unavailable",
            probeDetail = details.joinToString("; "),
        )
        engine.updateProfileProbe(probe)
        return probe
    }

    fun isNotificationListenerEnabled(context: Context): Boolean {
        val enabled = runCatching {
            Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
        }.getOrDefault("")
        val flat = ComponentName(context, WeChatNotificationListenerService::class.java).flattenToString()
        val shortFlat = ComponentName(context, WeChatNotificationListenerService::class.java).flattenToShortString()
        return enabled.split(':').any { it == flat || it == shortFlat }
    }

    fun onNotificationListenerStateChanged(connected: Boolean) {
        engine.setNotificationListenerConnected(connected)
        AgentRuntime.log("ISO", if (connected) "微信通知 UserHandle 隔离监听已连接" else "微信通知 UserHandle 隔离监听已断开")
    }

    fun onStatusBarWeChatNotification(signal: WeChatNotificationSignal) {
        val res = engine.evaluateNotification(signal)
        if (!res.allowed) {
            AgentRuntime.log("ISO", "[${res.dropReasonCode}] ${WeChatPrivacySanitizer.redactStrictWeChatMessage(res.dropReasonZh)}")
            return
        }
        val payload = res.eventPayload ?: return
        SocialTrial.posted(signal)
        eventForwarder?.invoke("NOTIFICATION_RECEIVED", payload)
        primaryNotificationWakeListener?.invoke(signal)
    }

    fun onPrimaryNotificationWakeOnly(signal: WeChatNotificationSignal) {
        if (!signal.fromNotificationListener || signal.matchesPrimaryUserHandle != true) return
        if (engine.snapshotUnreadEvidenceEngineState().inAppAccountSwitched) return
        primaryNotificationWakeListener?.invoke(signal)
    }

    @Volatile
    private var primaryNotificationWakeListener: ((WeChatNotificationSignal) -> Unit)? = null

    fun setPrimaryNotificationWakeListener(listener: ((WeChatNotificationSignal) -> Unit)?) {
        primaryNotificationWakeListener = listener
    }

    fun onA11yNotificationDropped(nowMs: Long) {
        val res = engine.onUnverifiedA11yWeChatNotification(nowMs)
        AgentRuntime.log("ISO", "[${res.dropReasonCode}] ${WeChatPrivacySanitizer.redactStrictWeChatMessage(res.dropReasonZh)}")
    }

    fun evaluateCapabilities(
        context: Context,
        a11yEnabled: Boolean,
        devicePaused: Boolean = AgentRuntime.devicePaused.value,
        screenUnlocked: Boolean = AgentAccessibilityService.instance?.isDeviceInteractiveAndUnlocked() ?: true,
    ): WeChatCapabilityReport {
        refreshSystemProbe(context)
        val svc = AgentAccessibilityService.instance
        val singleWindowOk = if (svc == null) {
            true
        } else {
            val metas = svc.getVisibleAppWindowMetas()
            metas.isEmpty() || (
                metas.size == 1 && metas.single().let { w ->
                    w.rootReadable &&
                        WeChatInAppAccountDetector.isWeChatPackage(w.pkg) &&
                        w.osWindowUserMatchPrimary != false &&
                        !WeChatInAppAccountDetector.hasCloneTitleMarker(w.windowTitle) &&
                        !w.isDialog
                }
            )
        }
        val settings = lastManualSettings
        val managedOk = settings?.let { hasActiveManagedProfile(it.deviceId) }
            ?: activeManagedProfile.let {
                it.active && it.subscriptionId.isNotBlank() && it.bindingVersion > 0 &&
                    it.cloneSlot == "primary" && it.wechatId.isNotBlank()
            }
        return engine.evaluateCapabilities(
            a11yEnabled = a11yEnabled,
            managedProfileActive = managedOk,
            liveReceptionActive = liveEngine.isActive() && !liveEngine.isOcrMode(),
            devicePaused = devicePaused,
            screenUnlocked = screenUnlocked && singleWindowOk,
        )
    }

    fun toWindowInput(
        snapshot: UiTreeSnapshot?,
        fallbackPkg: String,
        fallbackActivity: String,
        windowTitle: String,
        windowId: Int,
        hasFocusedEditable: Boolean,
        visibleWindows: List<VisibleWindowMeta> = emptyList(),
    ): WindowObservationInput {
        return WindowObservationInput(
            pkg = snapshot?.pkg?.ifBlank { fallbackPkg } ?: fallbackPkg,
            activity = snapshot?.activity?.ifBlank { fallbackActivity } ?: fallbackActivity,
            windowTitle = windowTitle,
            windowId = windowId,
            nodeCount = snapshot?.nodes?.size ?: 0,
            imeVisible = snapshot?.imeVisible ?: false,
            hasFocusedEditable = hasFocusedEditable,
            nodes = snapshot?.nodes ?: emptyList(),
            osWindowUserMatchPrimary = null, // Public AccessibilityWindowInfo does not expose UserHandle
            visibleWindows = visibleWindows,
            sampleGuardNowInsideLock = true,
        )
    }
}
