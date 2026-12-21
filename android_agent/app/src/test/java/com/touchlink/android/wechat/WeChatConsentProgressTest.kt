package com.touchlink.android.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatConsentProgressTest {
    private val wechat = VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 23)
    private val returning = WindowObservationInput(
        pkg = WECHAT_PACKAGE, windowId = 23, nowMs = 15_000L, visibleWindows = listOf(wechat),
    )
    private val picker = WindowObservationInput(
        pkg = "com.android.systemui",
        activity = "com.android.systemui.mediaprojection.appselector.MediaProjectionAppSelectorActivity",
        windowId = 27, nowMs = 12_000L,
    )
    private val closing = VisibleWindowMeta(windowId = 24, rootReadable = false)
    private val chat = listOf(
        OcrLineBlock("林女士", intArrayOf(380, 55, 620, 110)),
        OcrLineBlock("你好", intArrayOf(150, 230, 560, 290)),
    )

    private fun beforePrompt(noteActivity: Boolean = true): WeChatGuardEngine {
        val guard = WeChatGuardEngine(WeChatIsolationConfig(
            boundWechatId = "wxid_cs_primary", subscriptionId = "sub_test", bindingVersion = 2,
        ))
        guard.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
        guard.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "林女士", nowMs = 10_000L)
        val me = guard.stepContactVerificationFromOcr(
            listOf(
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 720, 270)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            returning.copy(nowMs = 10_100L), true,
        )
        assertEquals("need_private_chat", me.step)
        guard.beginOcrConsentSuspension(23, 11_000L)
        if (noteActivity) guard.noteOcrConsentActivityWindow(24, 11_300L)
        return guard
    }

    private fun openPicker(noteActivity: Boolean = true): WeChatGuardEngine {
        val guard = beforePrompt(noteActivity)
        guard.onForegroundOrWindowChanged(picker.pkg, "MediaProjectionPermissionActivity", 26, 11_500L)
        guard.onForegroundOrWindowChanged(picker.pkg, picker.activity, 27, 11_900L)
        return guard
    }

    private val bridge = WindowObservationInput(
        pkg = "com.touchlink.android", activity = "com.touchlink.android.wechat.OneShotOcrConsentActivity",
        windowId = 24, nowMs = 11_400L,
    )
    private val dialog = picker.copy(
        activity = "android.app.Dialog", windowTitle = "要与灵指共享您的屏幕吗？",
        windowId = 26, nowMs = 11_500L,
    )

    private fun WeChatGuardEngine.foreground(event: WindowObservationInput) = onForegroundOrWindowChanged(
        event.pkg, event.activity, event.windowId, event.nowMs, event.windowTitle, event.visibleWindows,
    )

    private fun WeChatGuardEngine.resumeChat() {
        onWindowObservation(returning)
        assertTrue(restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 15_100L,
            visibleWindows = listOf(wechat)))
        val step = stepContactVerificationFromOcr(chat, returning.copy(nowMs = 15_200L), true)
        assertEquals("need_contact_profile", step.step)
        assertEquals(null, step.eventPayload)
    }

    @Test
    fun onlyThisConsentActivityAndTheSystemPickerMayOverlapTheOriginalChat() {
        for (event in listOf(bridge, picker)) {
            val overlay = VisibleWindowMeta(pkg = event.pkg, windowId = event.windowId, isFocused = true)
            for (windows in listOf(listOf(overlay), listOf(overlay, wechat))) {
                val guard = beforePrompt()
                val observation = event.copy(visibleWindows = windows)
                guard.foreground(observation)
                guard.onWindowObservation(observation)
                guard.stepContactVerification(observation)
                assertFalse(guard.isOcrPrimaryVerified())
                assertTrue(guard.hasActiveOcrConsentSuspension(12_500L))
                assertFalse(guard.checkScreenshotAllowed(12_500L).allowed)
                assertFalse(guard.checkActionAllowed(org.json.JSONObject().put("type", "click"), 12_500L).allowed)
                guard.resumeChat()
            }
        }
    }

    @Test
    fun systemDialogWithProjectionTextCanBeReobservedWithoutItsTitle() {
        val guard = beforePrompt()
        guard.foreground(dialog)
        assertFalse(guard.isOcrPrimaryVerified())
        guard.onWindowObservation(dialog.copy(windowTitle = "", windowId = -1))
        guard.foreground(picker)
        guard.onWindowObservation(picker.copy(visibleWindows = listOf(closing)))
        guard.resumeChat()
    }

    @Test
    fun projectionControlsOnlyIdentifyTheCurrentSystemPrompt() {
        val guard = beforePrompt()
        guard.onForegroundOrWindowChanged(dialog.pkg, dialog.activity, dialog.windowId, 11_500L,
            projectionControlsPresent = true)
        assertTrue(guard.hasActiveOcrConsentSuspension(11_550L))
        guard.onWindowObservation(dialog.copy(windowTitle = "", nowMs = 11_600L))
        guard.resumeChat()

        for (event in listOf(
            dialog.copy(activity = "NotificationShadeDialog"),
            dialog.copy(pkg = "com.example.other"),
            dialog.copy(windowTitle = "微信分身"),
        )) {
            val rejected = beforePrompt()
            rejected.onForegroundOrWindowChanged(event.pkg, event.activity, event.windowId, 11_500L,
                event.windowTitle, projectionControlsPresent = true)
            assertFalse(rejected.hasActiveOcrConsentSuspension(12_500L))
        }
    }

    @Test
    fun newDialogDoesNotInheritOldTitleAndTheClosingWindowCannotOverrideCloneEvidence() {
        val guard = beforePrompt()
        guard.foreground(dialog)
        guard.foreground(dialog.copy(windowId = 31, windowTitle = "", nowMs = 11_700L))
        assertFalse(guard.hasActiveOcrConsentSuspension(12_500L))
        assertEquals("SYSTEM_DIALOG", guard.lastOcrConsentFailureCode())

        val clone = openPicker()
        clone.onWindowObservation(picker.copy(visibleWindows = listOf(closing.copy(osWindowUserMatchPrimary = false))))
        assertFalse(clone.hasActiveOcrConsentSuspension(12_500L))
        assertEquals("CLONE", clone.lastOcrConsentFailureCode())
    }

    @Test
    fun untrustedOrConflictingOverlayInvalidatesEvenWhenTheOriginalChatReturns() {
        val overlay = VisibleWindowMeta(pkg = picker.pkg, windowId = picker.windowId)
        for (event in listOf(
            bridge.copy(windowId = 99),
            bridge.copy(activity = "com.touchlink.android.MainActivity"),
            bridge.copy(pkg = "com.example.other"),
            bridge.copy(pkg = "com.example.other", visibleWindows = listOf(wechat)),
            picker.copy(visibleWindows = listOf(overlay.copy(windowId = 94), wechat)),
            picker.copy(visibleWindows = listOf(overlay, wechat.copy(windowId = 94))),
            picker.copy(visibleWindows = listOf(overlay, wechat.copy(osWindowUserMatchPrimary = false))),
            picker.copy(visibleWindows = listOf(overlay, wechat.copy(windowTitle = "微信分身"))),
            picker.copy(visibleWindows = listOf(overlay, wechat, wechat.copy(windowId = 94))),
            picker.copy(visibleWindows = listOf(VisibleWindowMeta(pkg = "com.example.other", windowId = 92))),
            dialog.copy(windowTitle = ""),
            dialog.copy(windowTitle = "通知设置"),
            dialog.copy(activity = "NotificationShadeDialog"),
        )) {
            for (passive in listOf(false, true)) {
                val guard = beforePrompt()
                if (passive) guard.onWindowObservation(event) else guard.foreground(event)
                assertFalse("unexpected retention for $event", guard.hasActiveOcrConsentSuspension(13_000L))
                assertFalse(guard.isOcrPrimaryVerified())
                assertFalse(guard.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 15_100L))
            }
        }
    }

    @Test
    fun closingConsentActivityInPickerDoesNotSendSameWindowChatBackToMe() {
        val guard = openPicker()
        val observed = picker.copy(visibleWindows = listOf(closing))
        guard.onWindowObservation(observed)
        guard.stepContactVerification(observed)
        assertFalse(guard.isOcrPrimaryVerified())
        guard.onWindowObservation(returning)
        val restored = guard.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 15_100L,
            visibleWindows = listOf(wechat))
        val result = guard.stepContactVerificationFromOcr(chat, returning.copy(nowMs = 15_200L), true)
        assertEquals("need_contact_profile", result.step)
        assertTrue(restored)
    }

    @Test
    fun missingOrStaleOwnWindowEvidenceIsNotTrusted() {
        val guard = openPicker(false)
        guard.onWindowObservation(picker.copy(visibleWindows = listOf(closing)))
        assertFalse(guard.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 15_100L))

        val expired = openPicker()
        expired.onWindowObservation(picker.copy(nowMs = 40_000L, visibleWindows = listOf(closing)))
        assertFalse(expired.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 40_100L))
    }

    @Test
    fun unexpectedWindowsStillInvalidateProgress() {
        for (input in listOf(
            picker.copy(visibleWindows = listOf(closing.copy(windowId = 99))),
            picker.copy(visibleWindows = listOf(closing.copy(isFocused = true))),
            picker.copy(visibleWindows = listOf(closing.copy(windowTitle = "微信分身"))),
            picker.copy(visibleWindows = listOf(closing, wechat)),
            picker.copy(activity = "NotificationShade", visibleWindows = listOf(closing)),
        )) {
            val guard = openPicker()
            guard.onWindowObservation(input)
            assertFalse(guard.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 15_100L))
            assertFalse(guard.isOcrPrimaryVerified())
        }
    }

    @Test
    fun resumedPrimaryProofRequiresPositiveMatchingIdAndVisibleWindow() {
        for ((id, visible) in listOf(-1 to wechat, 23 to wechat.copy(windowId = 99), 23 to wechat.copy(windowId = -1))) {
            val guard = openPicker()
            assertFalse(guard.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", id, nowMs = 15_100L,
                visibleWindows = listOf(visible)))
        }
    }

    @Test
    fun actualWindowChangeExplainsLostProgressAndNeverVerifiesChat() {
        val guard = openPicker()
        val changed = returning.copy(windowId = 33, visibleWindows = listOf(wechat.copy(windowId = 33)))
        guard.onWindowObservation(changed)
        assertFalse(guard.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 33, nowMs = 15_100L))
        val result = guard.stepContactVerificationFromOcr(chat, changed.copy(nowMs = 15_200L), true)
        assertFalse(result.ok)
        assertEquals("WINDOW_CONTEXT_CHANGED", result.errorCode)
        assertFalse(guard.isOcrPrimaryVerified())
    }

    @Test
    fun asyncConsentOverlapAndReturningWeChatWithClosingRegisteredWindowsRestoreWithoutWeakeningGuards() {
        val ownMeta = VisibleWindowMeta(
            pkg = "com.touchlink.android",
            windowId = 24,
            isActive = false,
            isFocused = false,
            rootReadable = true,
        )
        val dlgMeta = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowId = 26,
            isActive = true,
            isFocused = true,
            rootReadable = true,
        )
        val closingDlg = VisibleWindowMeta(windowId = 26, rootReadable = false)

        // 1) Bridge -> System dialog over [sys(26), closingOwn(24), wechat(23)] -> returning [wechat(23), closingDlg(26)] -> clean [wechat(23)].
        val guard = beforePrompt()
        guard.foreground(bridge.copy(visibleWindows = listOf(ownMeta, wechat)))
        assertEquals(
            WeChatGuardEngine.OcrConsentTransitionStage.SUSPENDED_BRIDGE,
            guard.lastOcrConsentTransitionStage(),
        )
        assertEquals(
            WeChatGuardEngine.OcrConsentWindowOwnership.REGISTERED_BRIDGE_AND_PRIMARY,
            guard.lastOcrConsentWindowOwnership(),
        )

        // System dialog with OEM screen-share controls (no title) + detaching registered bridge + primary chat.
        guard.onForegroundOrWindowChanged(
            pkg = dlgMeta.pkg,
            activity = "com.android.systemui.media.ShareHostActivity",
            windowId = dlgMeta.windowId,
            nowMs = 11_600L,
            visibleWindows = listOf(dlgMeta, closing, wechat),
            projectionControlsPresent = true,
        )
        assertEquals(
            WeChatGuardEngine.OcrConsentTransitionStage.SUSPENDED_SYSTEM_PROMPT,
            guard.lastOcrConsentTransitionStage(),
        )
        assertEquals(
            WeChatGuardEngine.OcrConsentWindowOwnership.CONFIRMED_SYSTEM_WITH_CLOSING_BRIDGE,
            guard.lastOcrConsentWindowOwnership(),
        )

        // All 3 readable windows present simultaneously ([sys(26), own(24), wechat(23)]) on TYPE_WINDOWS_CHANGED.
        guard.onWindowObservation(
            WindowObservationInput(
                pkg = dlgMeta.pkg,
                windowId = dlgMeta.windowId,
                nowMs = 11_700L,
                visibleWindows = listOf(dlgMeta, ownMeta, wechat),
            )
        )
        assertTrue(guard.hasActiveOcrConsentSuspension(11_750L))
        assertFalse(guard.isOcrPrimaryVerified())
        assertFalse(guard.checkScreenshotAllowed(11_750L).allowed)

        // Original primary WeChat reappears BEFORE closing registered bridge(24) & dialog(26) finish vanishing.
        for (closingWindows in listOf(
            listOf(wechat, closing),
            listOf(wechat, closingDlg),
            listOf(wechat, closing, closingDlg),
            listOf(wechat, dlgMeta.copy(isFocused = false, isActive = false)),
        )) {
            val returningDecision = guard.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = ".ui.LauncherUI",
                    windowId = 23,
                    nowMs = 12_000L,
                    visibleWindows = closingWindows,
                    nodes = listOf(com.touchlink.android.a11y.UiNodeSummary(1, "TextView", "", "林女士", "", intArrayOf(100, 100, 400, 160), emptyList())),
                )
            )
            assertFalse(returningDecision.allowed)
            assertEquals("OCR_CONSENT_SUSPENDED", returningDecision.errorCode)
            assertEquals(
                WeChatGuardEngine.OcrConsentTransitionStage.SUSPENDED_RETURNING,
                guard.lastOcrConsentTransitionStage(),
            )
            assertEquals(
                WeChatGuardEngine.OcrConsentWindowOwnership.PRIMARY_WITH_CLOSING_REGISTERED,
                guard.lastOcrConsentWindowOwnership(),
            )
            assertFalse(guard.isOcrPrimaryVerified())
            assertFalse(guard.checkActionAllowed(org.json.JSONObject().put("type", "click"), 12_050L).allowed)
        }

        // Previously confirmed dialog window (26) remains recognized even after intermediate WeChat passive observation.
        guard.onWindowObservation(
            WindowObservationInput(
                pkg = dlgMeta.pkg,
                windowId = dlgMeta.windowId,
                nowMs = 12_100L,
                visibleWindows = listOf(dlgMeta, wechat),
            )
        )
        assertTrue(guard.hasActiveOcrConsentSuspension(12_150L))

        guard.resumeChat()
        assertEquals(WeChatGuardEngine.OcrConsentTransitionStage.RESTORED, guard.lastOcrConsentTransitionStage())
        assertEquals(WeChatGuardEngine.OcrConsentWindowOwnership.PRIMARY_SOLE_READABLE, guard.lastOcrConsentWindowOwnership())
        assertEquals("stage=RESTORED ownership=PRIMARY_SOLE_READABLE reason=OK", guard.lastOcrConsentDiagnosticSummary())

        // Negative controls: unregistered closing window alongside WeChat or changed WeChat ID must NEVER survive.
        val unregistered = beforePrompt()
        unregistered.foreground(bridge.copy(visibleWindows = listOf(ownMeta, wechat)))
        unregistered.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 23,
                nowMs = 12_000L,
                visibleWindows = listOf(wechat, closing.copy(windowId = 99)),
            )
        )
        assertFalse(unregistered.hasActiveOcrConsentSuspension(12_100L))
        assertEquals(
            WeChatGuardEngine.OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE,
            unregistered.lastOcrConsentWindowOwnership(),
        )
        val diag = unregistered.lastOcrConsentDiagnosticSummary()
        assertFalse(diag.contains("wxid"))
        assertFalse(diag.contains("23"))
        assertFalse(diag.contains("com."))

        val wrongWxReturn = beforePrompt()
        wrongWxReturn.foreground(bridge.copy(visibleWindows = listOf(ownMeta, wechat)))
        wrongWxReturn.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 44,
                nowMs = 12_000L,
                visibleWindows = listOf(wechat.copy(windowId = 44), closing),
            )
        )
        assertFalse(wrongWxReturn.hasActiveOcrConsentSuspension(12_100L))
    }

    @Test
    fun contradictoryWechatWindowIdImmediatelyDiscardsConsentAndRevokesPrimary() {
        // Negative: passive observation with windowId=23 while sole visible WeChat window reports id=96 (scenario18).
        val passiveConflict = openPicker()
        val passiveDec = passiveConflict.onWindowObservation(
            returning.copy(nowMs = 14_000L, windowId = 23, visibleWindows = listOf(wechat.copy(windowId = 96)))
        )
        assertFalse(passiveDec.allowed)
        assertEquals("WECHAT_SOURCE_UNKNOWN", passiveDec.errorCode)
        assertFalse(passiveConflict.hasActiveOcrConsentSuspension(14_010L))
        assertFalse(passiveConflict.isOcrPrimaryVerified())
        assertEquals("WINDOW_ID_CONFLICT", passiveConflict.lastOcrConsentFailureCode())
        assertEquals(
            WeChatGuardEngine.OcrConsentWindowOwnership.CHANGED_PRIMARY_WINDOW,
            passiveConflict.lastOcrConsentWindowOwnership(),
        )

        // Even if the next frame returns to windowId=23, recovery MUST remain blocked.
        passiveConflict.onWindowObservation(returning.copy(nowMs = 14_500L))
        assertFalse(
            passiveConflict.restoreOcrConsentIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = 23,
                osWindowUserMatchPrimary = true,
                nowMs = 15_100L,
                visibleWindows = listOf(wechat),
            )
        )
        val blockedStep = passiveConflict.stepContactVerificationFromOcr(chat, returning.copy(nowMs = 15_200L), true)
        assertFalse(blockedStep.ok)
        assertNotEquals("need_contact_profile", blockedStep.step)
        assertEquals(null, blockedStep.eventPayload)

        // Foreground conflict check as well (windowId=96 while visibleWindows=[wechat(23)]).
        val fgConflict = openPicker()
        val fgDec = fgConflict.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            windowId = 96,
            nowMs = 14_000L,
            visibleWindows = listOf(wechat),
        )
        assertFalse(fgDec.allowed)
        assertEquals("WECHAT_SOURCE_UNKNOWN", fgDec.errorCode)
        assertFalse(fgConflict.hasActiveOcrConsentSuspension(14_010L))
        assertFalse(fgConflict.isOcrPrimaryVerified())
        assertEquals("WINDOW_ID_CONFLICT", fgConflict.lastOcrConsentFailureCode())
    }

    @Test
    fun consistentWechatWindowIdAcrossBridgePickerAndReturnSucceeds() {
        val guard = beforePrompt()
        guard.onForegroundOrWindowChanged(
            pkg = bridge.pkg,
            activity = bridge.activity,
            windowId = 24,
            nowMs = 11_400L,
        )
        guard.onForegroundOrWindowChanged(
            pkg = "com.android.systemui",
            activity = "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity",
            windowId = 26,
            nowMs = 11_500L,
            visibleWindows = listOf(VisibleWindowMeta(pkg = "com.android.systemui", windowId = 26, isActive = true, isFocused = true)),
        )
        guard.onForegroundOrWindowChanged(
            pkg = picker.pkg,
            activity = picker.activity,
            windowId = 27,
            nowMs = 11_800L,
            visibleWindows = listOf(VisibleWindowMeta(pkg = picker.pkg, windowId = 27, isActive = true, isFocused = true)),
        )
        // Return cleanly on the exact same original primary WeChat windowId=23 before restore.
        guard.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            windowId = 23,
            nowMs = 14_000L,
            visibleWindows = listOf(wechat),
        )
        assertTrue(guard.hasActiveOcrConsentSuspension(14_050L))
        guard.resumeChat()
        assertEquals(WeChatGuardEngine.OcrConsentTransitionStage.RESTORED, guard.lastOcrConsentTransitionStage())
        assertEquals(WeChatGuardEngine.OcrConsentWindowOwnership.PRIMARY_SOLE_READABLE, guard.lastOcrConsentWindowOwnership())
    }

    @Test
    fun passiveProjectionControlsRegisterWindowForUntitledFollowUpAndClosingReturn() {
        val ownMeta = VisibleWindowMeta(
            pkg = "com.touchlink.android",
            windowId = 24,
            isActive = false,
            isFocused = false,
            rootReadable = true,
        )
        val dlgMeta = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowId = 26,
            isActive = true,
            isFocused = true,
            rootReadable = true,
        )
        val closingDlg = VisibleWindowMeta(windowId = 26, rootReadable = false)

        val guard = beforePrompt()
        guard.foreground(bridge.copy(visibleWindows = listOf(ownMeta, wechat)))

        // TYPE_WINDOWS_CHANGED passive probe arrives first with hasProjectionControls independent proof.
        val firstPassive = guard.onWindowObservation(
            WindowObservationInput(
                pkg = dlgMeta.pkg,
                activity = "",
                windowTitle = "",
                windowId = 26,
                nowMs = 11_600L,
                visibleWindows = listOf(dlgMeta, closing, wechat),
            ),
            projectionControlsPresent = true,
        )
        assertTrue(firstPassive.allowed)
        assertTrue(guard.hasActiveOcrConsentSuspension(11_620L))
        assertFalse(guard.isOcrPrimaryVerified())
        assertFalse(guard.checkScreenshotAllowed(11_620L).allowed)
        assertFalse(guard.checkActionAllowed(org.json.JSONObject().put("type", "click"), 11_620L).allowed)

        // Follow-up passive observation on the SAME window without title and without projection controls must stay suspended.
        val followUpNoControls = guard.onWindowObservation(
            WindowObservationInput(
                pkg = dlgMeta.pkg,
                activity = "",
                windowTitle = "",
                windowId = 26,
                nowMs = 11_700L,
                visibleWindows = listOf(dlgMeta, wechat),
            ),
            projectionControlsPresent = false,
        )
        assertTrue(followUpNoControls.allowed)
        assertTrue(guard.hasActiveOcrConsentSuspension(11_720L))
        assertFalse(guard.isOcrPrimaryVerified())
        assertFalse(guard.checkScreenshotAllowed(11_720L).allowed)
        assertFalse(guard.checkActionAllowed(org.json.JSONObject().put("type", "click"), 11_720L).allowed)

        // Follow-up observation missing explicit windowId while still on same SystemUI window keeps suspension.
        val followUpMissingId = guard.onWindowObservation(
            WindowObservationInput(
                pkg = dlgMeta.pkg,
                activity = "",
                windowTitle = "",
                windowId = -1,
                nowMs = 11_800L,
                visibleWindows = listOf(dlgMeta, wechat),
            ),
            projectionControlsPresent = false,
        )
        assertTrue(followUpMissingId.allowed)
        assertTrue(guard.hasActiveOcrConsentSuspension(11_820L))

        // Returning to primary WeChat while that passively-registered SystemUI window is closing & unreadable stays valid.
        val returningClosing = guard.onWindowObservation(
            returning.copy(
                nowMs = 12_000L,
                visibleWindows = listOf(wechat, closingDlg),
            )
        )
        assertFalse(returningClosing.allowed)
        assertEquals("OCR_CONSENT_SUSPENDED", returningClosing.errorCode)
        assertTrue(guard.hasActiveOcrConsentSuspension(12_020L))
        assertEquals(
            WeChatGuardEngine.OcrConsentTransitionStage.SUSPENDED_RETURNING,
            guard.lastOcrConsentTransitionStage(),
        )
        assertEquals(
            WeChatGuardEngine.OcrConsentWindowOwnership.PRIMARY_WITH_CLOSING_REGISTERED,
            guard.lastOcrConsentWindowOwnership(),
        )
        assertFalse(guard.isOcrPrimaryVerified())
        assertFalse(guard.checkActionAllowed(org.json.JSONObject().put("type", "click"), 12_020L).allowed)

        guard.resumeChat()
        val diag = guard.lastOcrConsentDiagnosticSummary()
        assertFalse(diag.contains("wxid"))
        assertFalse(diag.contains("23"))
        assertFalse(diag.contains("26"))
        assertFalse(diag.contains("林女士"))
        assertFalse(diag.contains("你好"))
    }

    @Test
    fun passiveUntitledOrConflictingSystemWindowIsStrictlyRejected() {
        val dlgMeta = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowId = 26,
            isActive = true,
            isFocused = true,
            rootReadable = true,
        )
        val closingDlg = VisibleWindowMeta(windowId = 26, rootReadable = false)

        // 1) Untitled unknown SystemUI window WITHOUT projection controls must NOT register or survive.
        val untitledNoControls = beforePrompt()
        untitledNoControls.onWindowObservation(
            WindowObservationInput(
                pkg = dlgMeta.pkg,
                activity = "",
                windowTitle = "",
                windowId = 26,
                nowMs = 11_600L,
                visibleWindows = listOf(dlgMeta, wechat),
            ),
            projectionControlsPresent = false,
        )
        assertFalse(untitledNoControls.hasActiveOcrConsentSuspension(11_620L))
        assertFalse(untitledNoControls.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 15_100L))
        assertFalse(untitledNoControls.isOcrPrimaryVerified())

        // 2) Passive observation with projection controls but missing/non-positive windowId must NOT register or survive.
        val nonPositiveId = beforePrompt()
        nonPositiveId.onWindowObservation(
            WindowObservationInput(
                pkg = dlgMeta.pkg,
                activity = "",
                windowTitle = "",
                windowId = -1,
                nowMs = 11_600L,
                visibleWindows = listOf(dlgMeta, wechat),
            ),
            projectionControlsPresent = true,
        )
        assertFalse(nonPositiveId.hasActiveOcrConsentSuspension(11_620L))
        assertFalse(nonPositiveId.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 15_100L))

        // 3) Contradictory SystemUI windowId between event and visibleWindows must be rejected.
        val mismatchSysId = beforePrompt()
        mismatchSysId.onWindowObservation(
            WindowObservationInput(
                pkg = dlgMeta.pkg,
                activity = "",
                windowTitle = "",
                windowId = 26,
                nowMs = 11_600L,
                visibleWindows = listOf(dlgMeta.copy(windowId = 99), wechat),
            ),
            projectionControlsPresent = true,
        )
        assertFalse(mismatchSysId.hasActiveOcrConsentSuspension(11_620L))

        // 4) After passive registration of 26, switching to wrong SystemUI window 31 (no controls) or wrong closing 99 or wrong WeChat 44 must fail.
        val wrongFollowUpSys = beforePrompt()
        wrongFollowUpSys.onWindowObservation(
            WindowObservationInput(
                pkg = dlgMeta.pkg,
                windowId = 26,
                nowMs = 11_600L,
                visibleWindows = listOf(dlgMeta, wechat),
            ),
            projectionControlsPresent = true,
        )
        wrongFollowUpSys.onWindowObservation(
            WindowObservationInput(
                pkg = dlgMeta.pkg,
                windowId = 31,
                nowMs = 11_700L,
                visibleWindows = listOf(dlgMeta.copy(windowId = 31), wechat),
            ),
            projectionControlsPresent = false,
        )
        assertFalse(wrongFollowUpSys.hasActiveOcrConsentSuspension(11_720L))

        val wrongClosing = beforePrompt()
        wrongClosing.onWindowObservation(
            WindowObservationInput(
                pkg = dlgMeta.pkg,
                windowId = 26,
                nowMs = 11_600L,
                visibleWindows = listOf(dlgMeta, wechat),
            ),
            projectionControlsPresent = true,
        )
        wrongClosing.onWindowObservation(
            returning.copy(
                nowMs = 12_000L,
                visibleWindows = listOf(wechat, VisibleWindowMeta(windowId = 99, rootReadable = false)),
            )
        )
        assertFalse(wrongClosing.hasActiveOcrConsentSuspension(12_020L))

        val wrongWxReturn = beforePrompt()
        wrongWxReturn.onWindowObservation(
            WindowObservationInput(
                pkg = dlgMeta.pkg,
                windowId = 26,
                nowMs = 11_600L,
                visibleWindows = listOf(dlgMeta, wechat),
            ),
            projectionControlsPresent = true,
        )
        wrongWxReturn.onWindowObservation(
            returning.copy(
                windowId = 44,
                nowMs = 12_000L,
                visibleWindows = listOf(wechat.copy(windowId = 44), closingDlg),
            )
        )
        assertFalse(wrongWxReturn.hasActiveOcrConsentSuspension(12_020L))

        // 5) Clone / unknown unreadable / expired rejections even when projectionControlsPresent = true.
        for (badInput in listOf(
            WindowObservationInput(
                pkg = dlgMeta.pkg,
                windowId = 26,
                nowMs = 11_600L,
                visibleWindows = listOf(dlgMeta, wechat.copy(osWindowUserMatchPrimary = false)),
            ),
            WindowObservationInput(
                pkg = dlgMeta.pkg,
                windowId = 26,
                nowMs = 11_600L,
                visibleWindows = listOf(dlgMeta, wechat.copy(windowTitle = "微信分身")),
            ),
            WindowObservationInput(
                pkg = dlgMeta.pkg,
                windowId = 26,
                nowMs = 11_600L,
                visibleWindows = listOf(dlgMeta, VisibleWindowMeta(windowId = 99, rootReadable = false), wechat),
            ),
            WindowObservationInput(
                pkg = dlgMeta.pkg,
                windowId = 26,
                nowMs = 40_000L,
                visibleWindows = listOf(dlgMeta, wechat),
            ),
        )) {
            val badGuard = beforePrompt()
            badGuard.onWindowObservation(badInput, projectionControlsPresent = true)
            assertFalse(badGuard.hasActiveOcrConsentSuspension(badInput.nowMs + 10L))
            assertFalse(badGuard.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = badInput.nowMs + 50L))
            assertFalse(badGuard.isOcrPrimaryVerified())
        }
    }

    @Test
    fun `coordinator confirms own bridge window with engine before launching consent and handles stop timeout recreation and concurrency`() {
        val events = mutableListOf<String>()
        val guard = WeChatGuardEngine(WeChatIsolationConfig(
            boundWechatId = "wxid_cs_primary", subscriptionId = "sub_test", bindingVersion = 2,
        ))
        guard.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
        guard.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "林女士", nowMs = 9_900L)
        val me = guard.stepContactVerificationFromOcr(
            listOf(
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 720, 270)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            returning.copy(nowMs = 10_000L), true,
        )
        assertEquals("need_private_chat", me.step)
        val flowId = guard.currentPendingVerificationFlowId()
        val epoch = guard.currentContactVerificationEpoch()
        guard.beginOcrConsentSuspension(23, 11_000L)

        var currentNow = 11_100L
        val coordinator = OneShotOcrConsentCoordinator(
            isSessionActive = {
                guard.hasActiveOcrConsentSuspensionFor(flowId, epoch, currentNow)
            },
            confirmWindowWithEngine = { winId, fid, ep ->
                events += "confirm:$winId"
                guard.confirmAndNoteOcrConsentActivityWindow(winId, fid, ep, currentNow)
            },
            launchSystemConsent = {
                events += "launch"
            },
            onAbortBeforeLaunch = { code, _ ->
                events += "abort:$code"
                guard.cancelOcrConsentSuspension(code)
            },
        )

        assertTrue(coordinator.onCreate("verify_step", flowId, epoch))
        // Before onAttachedToWindow, no launch may happen.
        assertEquals(ConfirmLaunchOutcome.NOT_READY_OR_STOPPED, coordinator.tryConfirmAndLaunch(24))
        assertFalse(coordinator.hasLaunched())

        coordinator.onAttachedToWindow()
        // Zero / non-positive windowId triggers retry without aborting or launching.
        assertEquals(ConfirmLaunchOutcome.NEED_RETRY_WINDOW_ID, coordinator.tryConfirmAndLaunch(-1))
        assertEquals(ConfirmLaunchOutcome.NEED_RETRY_WINDOW_ID, coordinator.tryConfirmAndLaunch(0))
        assertTrue(events.isEmpty())

        // Positive own windowId confirms with engine FIRST, then launches consent ONCE.
        assertEquals(ConfirmLaunchOutcome.LAUNCHED, coordinator.tryConfirmAndLaunch(24))
        assertEquals(listOf("confirm:24", "launch"), events)
        assertTrue(coordinator.hasLaunched())
        assertEquals(24, coordinator.registeredWindowId())

        // Duplicate focus/post callback or config-change recreation must NOT re-launch or cancel.
        assertEquals(ConfirmLaunchOutcome.ALREADY_HANDLED, coordinator.tryConfirmAndLaunch(24))
        coordinator.onStoppedBeforeLaunch(isChangingConfigurations = true)
        coordinator.onDestroy(isFinishing = false)
        assertFalse(coordinator.isAborted())
        assertEquals(listOf("confirm:24", "launch"), events)

        val recreated = OneShotOcrConsentCoordinator(
            isSessionActive = {
                guard.hasActiveOcrConsentSuspensionFor(flowId, epoch, currentNow)
            },
            confirmWindowWithEngine = { winId, fid, ep ->
                events += "recreated_confirm:$winId"
                guard.confirmAndNoteOcrConsentActivityWindow(winId, fid, ep, currentNow)
            },
            launchSystemConsent = { events += "recreated_launch" },
            onAbortBeforeLaunch = { code, _ -> events += "recreated_abort:$code" },
        )
        assertTrue(
            recreated.onCreate(
                ocrMode = "verify_step",
                expectedFlowId = flowId,
                expectedVerificationEpoch = epoch,
                restoredLaunched = coordinator.hasLaunched(),
                restoredResolved = coordinator.isResolved(),
                restoredWindowId = coordinator.registeredWindowId(),
            )
        )
        recreated.onAttachedToWindow()
        // Recreated window assigned a different OS windowId must NOT conflict or relaunch.
        assertEquals(ConfirmLaunchOutcome.ALREADY_HANDLED, recreated.tryConfirmAndLaunch(25))
        recreated.onStoppedBeforeLaunch(isChangingConfigurations = false)
        assertEquals(listOf("confirm:24", "launch"), events)

        // End-to-end return from SystemUI picker + closing own bridge -> WeChat primary restores cleanly.
        val sysDialogMeta = VisibleWindowMeta(
            pkg = dialog.pkg,
            windowTitle = dialog.windowTitle,
            windowId = 26,
            isFocused = true,
            isActive = true,
        )
        val sysDialog = dialog.copy(nowMs = 11_400L, visibleWindows = listOf(sysDialogMeta, closing, wechat))
        guard.foreground(sysDialog)
        guard.onWindowObservation(sysDialog, projectionControlsPresent = true)
        val closingDlg = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowId = 26,
            isActive = false,
            isFocused = false,
            rootReadable = false,
        )
        guard.foreground(returning.copy(nowMs = 11_800L, visibleWindows = listOf(wechat, closingDlg)))
        assertTrue(guard.hasActiveOcrConsentSuspension(11_820L))
        assertTrue(guard.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 11_850L))
        assertEquals("stage=RESTORED ownership=PRIMARY_SOLE_READABLE reason=OK", guard.lastOcrConsentDiagnosticSummary())
        val step = guard.stepContactVerificationFromOcr(chat, returning.copy(nowMs = 11_900L), true)
        assertEquals("need_contact_profile", step.step)

        // Simulate receiving result then finishing: onDestroy must NOT emit duplicate cancel.
        recreated.onActivityResultReceived()
        recreated.onDestroy(isFinishing = true)
        assertTrue(recreated.isResolved())
        assertEquals(listOf("confirm:24", "launch"), events)
    }

    @Test
    fun `coordinator aborts pre-launch stop timeout and stale flow without clobbering superseding session`() {
        val guard = beforePrompt(noteActivity = false)
        val events = mutableListOf<String>()
        val coordTimeout = OneShotOcrConsentCoordinator(
            isSessionActive = { guard.hasActiveOcrConsentSuspension(11_100L) },
            confirmWindowWithEngine = { w, f, e -> guard.confirmAndNoteOcrConsentActivityWindow(w, f, e, 11_100L) },
            launchSystemConsent = { events += "launch_timeout" },
            onAbortBeforeLaunch = { c, _ -> events += "abort_timeout:$c" },
        )
        coordTimeout.onCreate("chat", "", -1L)
        coordTimeout.onAttachedToWindow()
        coordTimeout.abortWindowAttachTimeout()
        assertTrue(coordTimeout.isAborted())
        assertFalse(coordTimeout.hasLaunched())
        assertEquals(listOf("abort_timeout:OCR_CONSENT_WINDOW_UNATTACHED"), events)

        events.clear()
        val coordStop = OneShotOcrConsentCoordinator(
            isSessionActive = { guard.hasActiveOcrConsentSuspension(11_200L) },
            confirmWindowWithEngine = { w, f, e -> guard.confirmAndNoteOcrConsentActivityWindow(w, f, e, 11_200L) },
            launchSystemConsent = { events += "launch_stop" },
            onAbortBeforeLaunch = { c, _ -> events += "abort_stop:$c" },
        )
        coordStop.onCreate("chat", "", -1L)
        coordStop.onStoppedBeforeLaunch(isChangingConfigurations = false)
        assertEquals(ConfirmLaunchOutcome.ALREADY_HANDLED, coordStop.tryConfirmAndLaunch(24))
        assertFalse(coordStop.hasLaunched())
        assertEquals(listOf("abort_stop:OCR_CONSENT_CANCELLED"), events)

        // Superseding flow & epoch: stale Activity must fail confirmation AND must not wipe new session.
        guard.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "王经理", nowMs = 11_300L)
        val flowNewId = guard.currentPendingVerificationFlowId()
        val epochNew = guard.currentContactVerificationEpoch()
        guard.beginOcrConsentSuspension(23, 11_350L)

        assertTrue(guard.isOcrConsentSupersededByNewerSession(expectedFlowId = "stale_flow", expectedVerificationEpoch = 1L))
        assertFalse(guard.confirmAndNoteOcrConsentActivityWindow(24, "stale_flow", 1L, 11_400L))
        assertTrue(guard.hasActiveOcrConsentSuspensionFor(flowNewId, epochNew, 11_410L))
        assertTrue(guard.confirmAndNoteOcrConsentActivityWindow(25, flowNewId, epochNew, 11_420L))

        // Clone / dual-app switch rejects confirmation even with valid flow/epoch.
        val cloneGuard = beforePrompt(noteActivity = false)
        cloneGuard.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 31,
                nowMs = 11_450L,
                osWindowUserMatchPrimary = false,
                visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 31, osWindowUserMatchPrimary = false)),
            )
        )
        assertFalse(cloneGuard.confirmAndNoteOcrConsentActivityWindow(24, nowMs = 11_460L))
        assertEquals("ACCOUNT_OR_CHOOSER", cloneGuard.lastOcrConsentFailureAttribution()?.reason)
    }

    @Test
    fun `confirmed unreadable system dialog or bridge transitions survive while unknown focused or missing-overlay fail`() {
        val guard = openPicker(noteActivity = true)
        val closingDlg = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowId = 26,
            isActive = false,
            isFocused = false,
            rootReadable = false,
        )
        val activePicker = VisibleWindowMeta(
            pkg = picker.pkg,
            windowId = 27,
            isActive = true,
            isFocused = true,
            rootReadable = true,
        )

        // Confirmed dialog(26) briefly unreadable beneath active picker(27) + primary wechat(23) survives.
        guard.onWindowObservation(
            picker.copy(nowMs = 12_100L, visibleWindows = listOf(activePicker, closingDlg, wechat)),
            projectionControlsPresent = true,
        )
        assertTrue(guard.hasActiveOcrConsentSuspension(12_120L))

        // Confirmed dialog(26) briefly unreadable beneath active picker(27) while WeChat settles survives.
        guard.onWindowObservation(
            picker.copy(nowMs = 12_200L, visibleWindows = listOf(activePicker, closingDlg)),
            projectionControlsPresent = true,
        )
        assertTrue(guard.hasActiveOcrConsentSuspension(12_220L))

        // Returning to own confirmed bridge(24) while confirmed dialog(26) closes unreadable + primary wechat(23) survives.
        val activeBridge = VisibleWindowMeta(
            pkg = "com.touchlink.android",
            windowId = 24,
            isActive = true,
            isFocused = true,
            rootReadable = true,
        )
        guard.foreground(bridge.copy(nowMs = 12_300L, visibleWindows = listOf(activeBridge, closingDlg, wechat)))
        assertTrue(guard.hasActiveOcrConsentSuspension(12_320L))
        assertTrue(guard.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 12_400L))

        // Negative 1: focused/active unreadable dialog(26) under picker(27) MUST still fail.
        val focusedBad = openPicker(noteActivity = true)
        focusedBad.onWindowObservation(
            picker.copy(
                nowMs = 12_100L,
                visibleWindows = listOf(activePicker, closingDlg.copy(isFocused = true), wechat),
            ),
            projectionControlsPresent = true,
        )
        assertFalse(focusedBad.hasActiveOcrConsentSuspension(12_120L))

        // Negative 2: unregistered unreadable window(99) MUST still fail.
        val unknownBad = openPicker(noteActivity = true)
        unknownBad.onWindowObservation(
            picker.copy(
                nowMs = 12_100L,
                visibleWindows = listOf(activePicker, VisibleWindowMeta(windowId = 99, rootReadable = false), wechat),
            ),
            projectionControlsPresent = true,
        )
        assertFalse(unknownBad.hasActiveOcrConsentSuspension(12_120L))
    }

    @Test
    fun `first rejection attribution records root cause without overwrite or sensitive leakage`() {
        val guard = beforePrompt(noteActivity = false)
        // Own bridge window 24 was NOT registered yet; closing own bridge appears unreadable beneath WeChat.
        guard.foreground(
            returning.copy(
                nowMs = 11_400L,
                visibleWindows = listOf(wechat, closing),
            )
        )
        assertFalse(guard.hasActiveOcrConsentSuspension(11_410L))

        val firstAttr = guard.lastOcrConsentFailureAttribution()
        assertNotNull(firstAttr)
        assertEquals(WeChatGuardEngine.OcrConsentTransitionStage.FAILED, firstAttr!!.stage)
        assertEquals(WeChatGuardEngine.OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE, firstAttr.ownership)
        assertEquals("UNREADABLE_WINDOW", firstAttr.reason)
        assertEquals(WeChatGuardEngine.OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT, firstAttr.eventKind)
        assertFalse(firstAttr.ownBridgeRegistered)
        assertEquals(0, firstAttr.confirmedSystemCount)
        assertEquals(2, firstAttr.visibleCount)
        assertEquals(1, firstAttr.unreadableCount)
        assertFalse(firstAttr.unreadableMatchesExpectedPrimary)
        assertFalse(firstAttr.unreadableMatchesOwnBridge)
        assertFalse(firstAttr.unreadableMatchesConfirmedSystem)
        assertTrue(firstAttr.unreadableUnregistered)
        assertTrue(firstAttr.hasReadablePrimaryWechat)

        val summary = guard.lastOcrConsentDiagnosticSummary()
        assertTrue(summary.contains("stage=FAILED"))
        assertTrue(summary.contains("ownership=UNREGISTERED_UNREADABLE"))
        assertTrue(summary.contains("reason=UNREADABLE_WINDOW"))
        assertTrue(summary.contains("own_reg=false"))
        assertTrue(summary.contains("unread_unreg=true"))
        for (forbidden in listOf("23", "24", "26", "99", "wxid", "com.", "林女士", "sub_test")) {
            assertFalse("summary leaked $forbidden: $summary", summary.contains(forbidden))
        }

        // Subsequent events / cancel / restore / prepare clear must NOT overwrite first failure attribution.
        guard.foreground(returning.copy(windowId = 44, nowMs = 11_500L))
        guard.cancelOcrConsentSuspension("OCR_CONSENT_CANCELLED")
        assertFalse(guard.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 11_600L))
        guard.clearContactVerificationForPrepare()
        assertEquals(firstAttr, guard.lastOcrConsentFailureAttribution())
        assertEquals(summary, guard.lastOcrConsentDiagnosticSummary())

        // Fresh suspension clears previous failure attribution.
        guard.beginOcrConsentSuspension(23, 12_000L)
        assertNull(guard.lastOcrConsentFailureAttribution())
    }
}
