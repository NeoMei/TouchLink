package com.touchlink.android.wechat

import android.graphics.Bitmap
import com.touchlink.android.a11y.AgentAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

internal data class ProfileRecheckOutcome(
    val ok: Boolean,
    val windowId: Int = -1,
    val hardIdentityMismatch: Boolean = false,
    val reasonCode: String = "",
)

/**
 * In-chat contact profile recheck for OCR private-chat prepare.
 * Chain: private chat (w1) -> SingleChatInfoUI -> ContactInfoUI (first member avatar) -> back -> back -> private chat.
 * Uses AccessibilityService.takeScreenshotOfWindow only (never MediaProjection, never pushes a new WECHAT_CONTACT_VERIFIED).
 */
internal object WeChatOcrProfileRecheck {
    private val GROUP_INFO_MARKERS = listOf("群聊名称", "群二维码", "群公告", "群管理", "我在本群的昵称", "群主")
    private val BOTTOM_TABS = setOf("微信", "通讯录", "发现", "我")

    private class RecheckAbort(val code: String, val hard: Boolean = false) : Exception(code)

    suspend fun verifySameNameContactByProfile(
        svc: AgentAccessibilityService,
        req: PreparePrivateChatRequest,
        saved: VerifiedContactSession,
        checkStop: suspend () -> String?,
    ): ProfileRecheckOutcome {
        val originWin = saved.windowId.takeIf { it > 0 } ?: return ProfileRecheckOutcome(
            false, reasonCode = "ORIGIN_WINDOW_MISSING",
        )
        var lastError = "PROFILE_RECHECK_FAILED"
        return try {
            withTimeoutOrNull(VerifiedSendOcrPolicy.PROFILE_RECHECK_BUDGET_MS) {
                runChain(svc, req, originWin, checkStop) { lastError = it }
            } ?: run {
                safeCleanupBackToChat(svc, originWin, checkStop)
                ProfileRecheckOutcome(false, windowId = originWin, reasonCode = "PROFILE_RECHECK_TIMEOUT")
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (abort: RecheckAbort) {
            safeCleanupBackToChat(svc, originWin, checkStop)
            ProfileRecheckOutcome(
                ok = false,
                windowId = originWin,
                hardIdentityMismatch = abort.hard,
                reasonCode = abort.code,
            )
        } catch (t: Throwable) {
            safeCleanupBackToChat(svc, originWin, checkStop)
            ProfileRecheckOutcome(
                ok = false,
                windowId = originWin,
                reasonCode = lastError.ifBlank { "PROFILE_RECHECK_ERROR" },
            )
        }
    }

    private suspend fun runChain(
        svc: AgentAccessibilityService,
        req: PreparePrivateChatRequest,
        originWin: Int,
        checkStop: suspend () -> String?,
        onError: (String) -> Unit,
    ): ProfileRecheckOutcome {
        val engine = WeChatIsolationController.engine

        // Step 0: confirm origin private chat and hide IME if visible.
        if (svc.inspectImeVisibleForReconcile()) {
            svc.performGlobalNamedAction("back")
            delay(800L)
        }
        abortIfStopped(checkStop)
        val originBlocks = captureFullOcr(
            svc = svc,
            expectedWindowId = originWin,
            recheckMeId = false,
            req = req,
            checkStop = checkStop,
        ) ?: throw RecheckAbort("ORIGIN_CHAT_OCR_EMPTY")
        abortIfStopped(checkStop)
        val originChat = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(originBlocks)
        if (!originChat.isPrivateChat || originChat.isGroup ||
            VerifiedSendOcrPolicy.hasGroupTitleMarker(originChat.chatTitle) ||
            !WeChatInAppAccountDetector.titlesMatch(originChat.chatTitle, req.displayName)
        ) {
            onError("ORIGIN_PRIVATE_CHAT_MISMATCH")
            throw RecheckAbort("ORIGIN_PRIVATE_CHAT_MISMATCH")
        }
        if (!confirmWin(svc, originWin, allowedActivities = setOf("LauncherUI", "ChattingUI"))) {
            throw RecheckAbort("ORIGIN_WINDOW_CONFIRM_FAILED")
        }

        // Step 1: open SingleChatInfoUI.
        val chatInfoEntry = originBlocks
            .filter { b ->
                if (b.boundsNorm.size != 4) return@filter false
                val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
                val cx = (b.boundsNorm[0] + b.boundsNorm[2]) / 2
                cy < 135 && cx > 780 && (b.text.contains("聊天信息") || b.descEqualsChatInfo())
            }
            .minByOrNull { it.boundsNorm[0] }
        val tapChatInfoX = chatInfoEntry?.let { ((it.boundsNorm[0] + it.boundsNorm[2]) / 2).coerceIn(840, 975) } ?: 929
        val tapChatInfoY = chatInfoEntry?.let { ((it.boundsNorm[1] + it.boundsNorm[3]) / 2).coerceIn(40, 130) } ?: 78
        engine.authorizePrepareWindowTransition(originWin)
        if (!svc.dispatchNormTap(tapChatInfoX, tapChatInfoY, durationMs = 80L)) {
            throw RecheckAbort("CHAT_INFO_TAP_DISPATCH_FAILED")
        }

        var infoWin = -1
        val infoDeadline = System.currentTimeMillis() + 4_500L
        var infoOcrTries = 0
        while (System.currentTimeMillis() < infoDeadline && infoWin < 0) {
            abortIfStopped(checkStop)
            val meta = singleWeChatMeta(svc)
            if (meta == null) {
                delay(600L)
                continue
            }
            if (meta.windowId != originWin) {
                engine.authorizePrepareWindowTransition(originWin)
            }
            val simple = activityFor(svc, meta.windowId).substringAfterLast('.')
            if (simple !in setOf("SingleChatInfoUI", "ChattingInfoUI")) {
                delay(600L)
                continue
            }
            if (!confirmWin(svc, meta.windowId, allowedActivities = setOf("SingleChatInfoUI", "ChattingInfoUI"))) {
                delay(600L)
                continue
            }
            if (infoOcrTries >= 3) {
                delay(500L)
                continue
            }
            infoOcrTries++
            val blocks = captureFullOcr(
                svc = svc,
                expectedWindowId = meta.windowId,
                recheckMeId = false,
                req = req,
                checkStop = checkStop,
            )
            if (blocks == null) {
                delay(600L)
                continue
            }
            val infoErr = singleChatInfoError(blocks)
            if (infoErr == null) {
                if (confirmWin(svc, meta.windowId, allowedActivities = setOf("SingleChatInfoUI", "ChattingInfoUI"))) {
                    infoWin = meta.windowId
                    break
                }
            } else if (infoErr == "GROUP_CHAT_FORBIDDEN") {
                throw RecheckAbort("GROUP_CHAT_FORBIDDEN", hard = true)
            }
            delay(600L)
        }
        if (infoWin < 0) {
            onError("CHAT_INFO_NOT_CONFIRMED")
            throw RecheckAbort("CHAT_INFO_NOT_CONFIRMED")
        }

        // Step 2: confirm SingleChatInfoUI texts once more and tap first member avatar.
        val infoPreTap = captureFullOcr(
            svc = svc,
            expectedWindowId = infoWin,
            recheckMeId = false,
            req = req,
            checkStop = checkStop,
        ) ?: throw RecheckAbort("CHAT_INFO_PRETAP_OCR_EMPTY")
        val preTapErr = singleChatInfoError(infoPreTap)
        if (preTapErr != null) {
            throw RecheckAbort(preTapErr, hard = preTapErr == "GROUP_CHAT_FORBIDDEN")
        }
        abortIfStopped(checkStop)
        engine.authorizePrepareWindowTransition(infoWin)
        if (!svc.dispatchNormTap(109, 167, durationMs = 80L)) {
            throw RecheckAbort("PROFILE_TAP_DISPATCH_FAILED")
        }

        var profileWin = -1
        var hardMismatch = false
        var lastProfileErr = "PROFILE_NOT_CONFIRMED"
        val profileDeadline = System.currentTimeMillis() + 5_000L
        var profileOcrTries = 0
        while (System.currentTimeMillis() < profileDeadline && profileWin < 0) {
            abortIfStopped(checkStop)
            val meta = singleWeChatMeta(svc)
            if (meta == null) {
                delay(600L)
                continue
            }
            if (meta.windowId != infoWin) {
                engine.authorizePrepareWindowTransition(infoWin)
            }
            val simple = activityFor(svc, meta.windowId).substringAfterLast('.')
            if (simple != "ContactInfoUI") {
                delay(600L)
                continue
            }
            if (!confirmWin(svc, meta.windowId, allowedActivities = setOf("ContactInfoUI"))) {
                delay(600L)
                continue
            }
            if (profileOcrTries >= 2) {
                delay(500L)
                continue
            }
            profileOcrTries++
            val blocks = captureFullOcr(
                svc = svc,
                expectedWindowId = meta.windowId,
                recheckMeId = true,
                req = req,
                checkStop = checkStop,
                ocrTimeoutMs = 6_500L,
            )
            if (blocks == null) {
                delay(500L)
                continue
            }
            val profile = WeChatChatBackfillVerifier.detectContactProfileFromOcr(
                blocks = blocks,
                ownWechatId = req.verifiedWechatId,
            )
            val (ok, hard) = VerifiedSendOcrPolicy.evaluateProfileIdentity(
                profileFound = profile.found,
                profileWechatId = profile.wechatId,
                profileIsOwnAccount = profile.isOwnAccount,
                profileDisplayTitle = profile.displayTitle,
                profileNickname = profile.nickname,
                expectedStableId = req.stableContactId,
                expectedDisplayName = req.displayName,
            )
            if (hard) {
                hardMismatch = true
                lastProfileErr = if (profile.isOwnAccount) "CONTACT_IS_SELF_ACCOUNT" else "CONTACT_WECHAT_ID_MISMATCH"
                break
            }
            if (ok) {
                val actNow = activityFor(svc, meta.windowId).substringAfterLast('.')
                if (actNow != "ContactInfoUI") {
                    lastProfileErr = "PROFILE_ACTIVITY_UNVERIFIED:$actNow"
                    continue
                }
                if (confirmWin(svc, meta.windowId, allowedActivities = setOf("ContactInfoUI"))) {
                    profileWin = meta.windowId
                    break
                }
            } else {
                lastProfileErr = profile.errorCode.ifBlank {
                    if (profile.found && profile.wechatId.isNotEmpty() && profile.wechatId == req.stableContactId)
                        "CONTACT_PROFILE_TITLE_MISMATCH" else "PROFILE_ID_NOT_CONFIRMED"
                }
            }
            delay(600L)
        }
        if (hardMismatch) {
            throw RecheckAbort(lastProfileErr, hard = true)
        }
        if (profileWin < 0) {
            onError(lastProfileErr)
            throw RecheckAbort(lastProfileErr)
        }

        // Step 3: return via SingleChatInfoUI back to private chat.
        abortIfStopped(checkStop)
        engine.authorizePrepareWindowTransition(profileWin)
        svc.performGlobalNamedAction("back")
        delay(800L)
        var backInfoWin = -1
        val backInfoDeadline = System.currentTimeMillis() + 3_500L
        while (System.currentTimeMillis() < backInfoDeadline && backInfoWin < 0) {
            abortIfStopped(checkStop)
            val meta = singleWeChatMeta(svc)
            if (meta == null) {
                delay(550L)
                continue
            }
            val simple = activityFor(svc, meta.windowId).substringAfterLast('.')
            if (simple != "SingleChatInfoUI" && simple != "ChattingInfoUI" && meta.windowId != infoWin) {
                delay(550L)
                continue
            }
            if (meta.windowId != profileWin) engine.authorizePrepareWindowTransition(profileWin)
            if (!confirmWin(svc, meta.windowId, allowedActivities = setOf("SingleChatInfoUI", "ChattingInfoUI", "LauncherUI"))) {
                delay(550L)
                continue
            }
            val blocks = captureFullOcr(
                svc = svc,
                expectedWindowId = meta.windowId,
                recheckMeId = false,
                req = req,
                checkStop = checkStop,
            )
            if (blocks != null && singleChatInfoError(blocks) == null) {
                backInfoWin = meta.windowId
                break
            }
            delay(550L)
        }
        if (backInfoWin < 0) {
            onError("RETURN_CHAT_INFO_FAILED")
            throw RecheckAbort("RETURN_CHAT_INFO_FAILED")
        }

        abortIfStopped(checkStop)
        engine.authorizePrepareWindowTransition(backInfoWin)
        svc.performGlobalNamedAction("back")
        delay(800L)
        var finalChatWin = -1
        val backChatDeadline = System.currentTimeMillis() + 4_000L
        while (System.currentTimeMillis() < backChatDeadline && finalChatWin < 0) {
            abortIfStopped(checkStop)
            val meta = singleWeChatMeta(svc)
            if (meta == null) {
                delay(550L)
                continue
            }
            val simple = activityFor(svc, meta.windowId).substringAfterLast('.')
            if (simple !in setOf("LauncherUI", "ChattingUI")) {
                delay(550L)
                continue
            }
            val fromWin = if (backInfoWin > 0) backInfoWin else infoWin
            if (meta.windowId != fromWin) engine.authorizePrepareWindowTransition(fromWin)
            if (!confirmWin(svc, meta.windowId, allowedActivities = setOf("LauncherUI", "ChattingUI"))) {
                delay(550L)
                continue
            }
            val snap = WeChatVerifiedSendOcr.captureSingleWindowForPrepare(
                svc,
                meta.windowId,
                req.displayName,
            )
            if (snap != null && snap.ok && snap.inputGeometry != null &&
                !VerifiedSendOcrPolicy.hasGroupTitleMarker(snap.titleText)
            ) {
                finalChatWin = meta.windowId
                break
            }
            delay(550L)
        }
        if (finalChatWin < 0) {
            onError("RETURN_PRIVATE_CHAT_FAILED")
            throw RecheckAbort("RETURN_PRIVATE_CHAT_FAILED")
        }
        abortIfStopped(checkStop)
        return ProfileRecheckOutcome(ok = true, windowId = finalChatWin)
    }

    private fun OcrLineBlock.descEqualsChatInfo(): Boolean =
        secondaryText.contains("聊天信息")

    private fun singleChatInfoError(blocks: List<OcrLineBlock>): String? {
        val raw = blocks.map { it.text.trim() }.filter { it.isNotEmpty() }
        if (raw.isEmpty()) return "OCR_TEXT_EMPTY"
        if (raw.any { t -> GROUP_INFO_MARKERS.any { m -> t.contains(m) } }) return "GROUP_CHAT_FORBIDDEN"
        val highConf = blocks.mapNotNull { b ->
            WeChatChatBackfillVerifier.resolveHighConfidenceLayoutText(
                b, WeChatChatBackfillVerifier.SINGLE_CHAT_INFO_LANDMARKS,
            ) ?: b.text.trim().takeIf {
                WeChatChatBackfillVerifier.hasValidHighConfidence(b.confidence) && it.isNotEmpty()
            }
        }
        if (highConf.any { t -> GROUP_INFO_MARKERS.any { m -> t.contains(m) } }) return "GROUP_CHAT_FORBIDDEN"
        if (highConf.any { t ->
                t.startsWith("微信号：") || t.startsWith("微信号:") || t == "发消息" || t == "朋友权限"
            }
        ) return "NOT_SINGLE_CHAT_INFO"
        val bottomTabs = blocks.count { b ->
            b.boundsNorm.size == 4 && b.boundsNorm[1] >= 860 && b.text.trim() in BOTTOM_TABS
        }
        if (bottomTabs >= 2) return "RETURNED_TO_CHAT_LIST"
        val hits = WeChatChatBackfillVerifier.SINGLE_CHAT_INFO_LANDMARKS.count { mark ->
            highConf.any { it.contains(mark) }
        }
        if (VerifiedSendOcrPolicy.validateSingleChatInfoTexts(raw, bottomTabs) == "GROUP_CHAT_FORBIDDEN") {
            return "GROUP_CHAT_FORBIDDEN"
        }
        return if (hits >= 2) null else "NOT_SINGLE_CHAT_INFO"
    }

    private fun singleWeChatMeta(svc: AgentAccessibilityService): VisibleWindowMeta? {
        val metas = svc.getVisibleAppWindowMetas()
        val m = metas.singleOrNull() ?: return null
        if (m.pkg != WECHAT_PACKAGE || m.windowId <= 0 || !m.isFocused || !m.isActive || m.isDialog) return null
        if (m.osWindowUserMatchPrimary == false || WeChatInAppAccountDetector.hasCloneTitleMarker(m.windowTitle)) return null
        return m
    }

    private fun activityFor(svc: AgentAccessibilityService, winId: Int): String {
        val tracked = svc.getObservedWeChatActivityForWindow(winId)
        if (tracked.isNotBlank() && !tracked.startsWith("android.widget.") && !tracked.startsWith("android.view.")) {
            return tracked
        }
        val engineAct = WeChatIsolationController.engine.snapshotUnreadEvidenceEngineState().currentActivity
        if (engineAct.isNotBlank() && !engineAct.startsWith("android.widget.") && !engineAct.startsWith("android.view.")) {
            return engineAct
        }
        val flowAct = AgentAccessibilityService.currentActivity.value
        return if (flowAct.startsWith("com.tencent.mm")) flowAct else ""
    }

    private fun confirmWin(
        svc: AgentAccessibilityService,
        winId: Int,
        allowedActivities: Set<String>,
    ): Boolean {
        if (winId <= 0 || !WeChatIsolationController.isPrepareFlowActive()) return false
        val meta = singleWeChatMeta(svc) ?: return false
        if (meta.windowId != winId) return false
        val act = activityFor(svc, winId)
        val simple = act.substringAfterLast('.')
        if (simple.isEmpty() || simple !in allowedActivities) return false
        val ok = WeChatIsolationController.engine.confirmAuthorizedProfileRecheckWindow(winId, act)
        if (ok) WeChatIsolationController.engine.revokePrepareWindowTransition()
        return ok
    }

    private suspend fun abortIfStopped(checkStop: suspend () -> String?) {
        currentCoroutineContext().ensureActive()
        val code = checkStop()
        if (code != null) throw RecheckAbort(code)
    }

    private suspend fun captureFullOcr(
        svc: AgentAccessibilityService,
        expectedWindowId: Int,
        recheckMeId: Boolean,
        req: PreparePrivateChatRequest,
        checkStop: suspend () -> String?,
        ocrTimeoutMs: Long = 5_500L,
    ): List<OcrLineBlock>? {
        abortIfStopped(checkStop)
        val engine = WeChatIsolationController.engine
        val beforeShot = shot@ {
            if (!WeChatIsolationController.isPrepareFlowActive() || !svc.isDeviceInteractiveAndUnlocked()) {
                return@shot false
            }
            val m = singleWeChatMeta(svc) ?: return@shot false
            if (m.windowId != expectedWindowId || !m.rootReadable) return@shot false
            val st = engine.snapshotUnreadEvidenceEngineState()
            if (st.inAppAccountSwitched || st.cloneOrChooserActive || st.hasOcrConsentSuspension ||
                st.hasContinuityVerification
            ) return@shot false
            val bound = engine.getConfig().boundWechatId.trim()
            if (bound.isBlank() || bound != req.verifiedWechatId) return@shot false
            val guard = engine.checkScreenshotAllowed()
            guard.allowed && guard.source == WeChatWindowSource.PRIMARY_VERIFIED
        }
        val blocks: List<OcrLineBlock>? = svc.withSingleWeChatWindowBitmap(
            expectedWindowId = expectedWindowId,
            overlayGate = null,
            beforeShotCheck = beforeShot,
        ) { bmp: Bitmap ->
            if (WeChatVerifiedSendOcr.isNearBlackFrame(bmp)) {
                throw RecheckAbort("WECHAT_FLAG_SECURE_BLOCKED")
            }
            val stop = checkStop()
            if (stop != null) throw RecheckAbort(stop)
            withTimeoutOrNull(ocrTimeoutMs) {
                LocalScreenOcrCapture.recognizeOnDevice(
                    bitmap = bmp,
                    widthPx = bmp.width,
                    heightPx = bmp.height,
                    appContext = svc.applicationContext,
                    recheckMeId = recheckMeId,
                )
            }
        }
        currentCoroutineContext().ensureActive()
        return blocks
    }

    private suspend fun safeCleanupBackToChat(
        svc: AgentAccessibilityService,
        originWin: Int,
        checkStop: suspend () -> String?,
    ) {
        try {
            if (!WeChatIsolationController.isPrepareFlowActive()) return
            val meta = singleWeChatMeta(svc) ?: return
            val simple = activityFor(svc, meta.windowId).substringAfterLast('.')
            if (simple !in setOf("ContactInfoUI", "SingleChatInfoUI", "ChattingInfoUI")) return
            val stopNow = try { checkStop() } catch (_: Throwable) { null }
            if (stopNow != null) {
                // Manual stop / user pause: still try a single bounded back to return to chat, never exit app.
                svc.performGlobalNamedAction("back")
                return
            }
            val maxBacks = if (simple == "ContactInfoUI") 2 else 1
            var backs = 0
            while (backs < maxBacks && WeChatIsolationController.isPrepareFlowActive()) {
                val cur = singleWeChatMeta(svc) ?: break
                val curSimple = activityFor(svc, cur.windowId).substringAfterLast('.')
                if (curSimple !in setOf("ContactInfoUI", "SingleChatInfoUI", "ChattingInfoUI")) break
                svc.performGlobalNamedAction("back")
                backs++
                delay(800L)
            }
        } catch (ce: CancellationException) {
            // Best-effort non-suspending state check only during cancellation.
            throw ce
        } catch (_: Throwable) {
            // Never throw during cleanup.
        }
    }
}

