package com.touchlink.android.wechat

import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.agent.AgentForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
            isSessionActive = { requireSuspension ->
                if (requireSuspension) {
                    guard.hasActiveOcrConsentSuspensionFor(flowId, epoch, currentNow)
                } else {
                    guard.canLaunchStandaloneMeTabConsent()
                }
            },
            confirmWindowWithEngine = { winId, fid, ep, prevWinId ->
                events += "confirm:$winId"
                guard.confirmAndNoteOcrConsentActivityWindow(
                    windowId = winId,
                    expectedFlowId = fid,
                    expectedVerificationEpoch = ep,
                    nowMs = currentNow,
                    expectedPreviousBridgeWindowId = prevWinId,
                )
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
            isSessionActive = { requireSuspension ->
                if (requireSuspension) {
                    guard.hasActiveOcrConsentSuspensionFor(flowId, epoch, currentNow)
                } else {
                    guard.canLaunchStandaloneMeTabConsent()
                }
            },
            confirmWindowWithEngine = { winId, fid, ep, prevWinId ->
                events += "recreated_confirm:$winId"
                guard.confirmAndNoteOcrConsentActivityWindow(
                    windowId = winId,
                    expectedFlowId = fid,
                    expectedVerificationEpoch = ep,
                    nowMs = currentNow,
                    expectedPreviousBridgeWindowId = prevWinId,
                )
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
        // Recreated window assigned a different OS windowId MUST safely update engine without relaunching.
        assertEquals(ConfirmLaunchOutcome.NEED_RETRY_WINDOW_ID, recreated.tryConfirmAndLaunch(0))
        assertEquals(ConfirmLaunchOutcome.ALREADY_HANDLED, recreated.tryConfirmAndLaunch(25))
        assertEquals(25, recreated.registeredWindowId())
        // Repeated focus with same synced windowId must NOT call confirm or launch again.
        assertEquals(ConfirmLaunchOutcome.ALREADY_HANDLED, recreated.tryConfirmAndLaunch(25))
        recreated.onStoppedBeforeLaunch(isChangingConfigurations = false)
        assertEquals(listOf("confirm:24", "launch", "recreated_confirm:25"), events)

        // End-to-end return from SystemUI picker + closing recreated bridge(25) + old closing bridge(24) -> restores cleanly.
        val sysDialogMeta = VisibleWindowMeta(
            pkg = dialog.pkg,
            windowTitle = dialog.windowTitle,
            windowId = 26,
            isFocused = true,
            isActive = true,
        )
        val sysDialog = dialog.copy(nowMs = 11_400L, visibleWindows = listOf(sysDialogMeta, VisibleWindowMeta(windowId = 25, rootReadable = false), closing, wechat))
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
        assertEquals(listOf("confirm:24", "launch", "recreated_confirm:25"), events)
    }

    @Test
    fun `coordinator aborts pre-launch stop timeout and stale flow without clobbering superseding session`() {
        val guard = beforePrompt(noteActivity = false)
        val events = mutableListOf<String>()
        val coordTimeout = OneShotOcrConsentCoordinator(
            isSessionActive = { requireSuspension ->
                if (requireSuspension) guard.hasActiveOcrConsentSuspension(11_100L) else guard.canLaunchStandaloneMeTabConsent()
            },
            confirmWindowWithEngine = { w, f, e, prev ->
                guard.confirmAndNoteOcrConsentActivityWindow(w, f, e, 11_100L, prev)
            },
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
            isSessionActive = { requireSuspension ->
                if (requireSuspension) guard.hasActiveOcrConsentSuspension(11_200L) else guard.canLaunchStandaloneMeTabConsent()
            },
            confirmWindowWithEngine = { w, f, e, prev ->
                guard.confirmAndNoteOcrConsentActivityWindow(w, f, e, 11_200L, prev)
            },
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

    @Test
    fun `standalone me tab entry from main screen succeeds without pending suspension while preserving verification and non me_tab guards`() {
        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                boundWechatId = "wxid_cs_primary",
                subscriptionId = "sub_test",
                bindingVersion = 2,
            )
        )
        val events = mutableListOf<String>()
        fun makeCoord(): OneShotOcrConsentCoordinator = OneShotOcrConsentCoordinator(
            isSessionActive = { requireSuspension ->
                if (requireSuspension) {
                    guard.hasActiveOcrConsentSuspensionFor("", -1L, 10_000L)
                } else {
                    guard.canLaunchStandaloneMeTabConsent()
                }
            },
            confirmWindowWithEngine = { w, f, e, prev ->
                guard.confirmAndNoteOcrConsentActivityWindow(w, f, e, 10_000L, prev)
            },
            launchSystemConsent = { events += "launch_me_tab" },
            onAbortBeforeLaunch = { code, _ -> events += "abort:$code" },
        )

        // 1) Standalone "me_tab" from MainActivity (requireActiveSuspension = false, no pending snapshot) attaches and launches once.
        val meCoord = makeCoord()
        assertTrue(
            meCoord.onCreate(
                ocrMode = "me_tab",
                expectedFlowId = "",
                expectedVerificationEpoch = -1L,
                requireActiveSuspension = false,
            )
        )
        assertFalse(meCoord.requiresActiveSuspension())
        meCoord.onAttachedToWindow()
        assertEquals(ConfirmLaunchOutcome.NEED_RETRY_WINDOW_ID, meCoord.tryConfirmAndLaunch(0))
        assertEquals(ConfirmLaunchOutcome.LAUNCHED, meCoord.tryConfirmAndLaunch(41))
        assertEquals(ConfirmLaunchOutcome.ALREADY_HANDLED, meCoord.tryConfirmAndLaunch(41))
        assertEquals(listOf("launch_me_tab"), events)

        // Recreated standalone "me_tab" Activity syncs new windowId without relaunching.
        val meRecreated = makeCoord()
        assertTrue(
            meRecreated.onCreate(
                ocrMode = "me_tab",
                expectedFlowId = "",
                expectedVerificationEpoch = -1L,
                restoredLaunched = meCoord.hasLaunched(),
                restoredResolved = meCoord.isResolved(),
                restoredWindowId = meCoord.registeredWindowId(),
                requireActiveSuspension = false,
            )
        )
        meRecreated.onAttachedToWindow()
        assertEquals(ConfirmLaunchOutcome.ALREADY_HANDLED, meRecreated.tryConfirmAndLaunch(42))
        assertEquals(42, meRecreated.registeredWindowId())
        assertEquals(listOf("launch_me_tab"), events)

        // Original verification constraints on resulting Me-tab OCR still reject mismatched account and verify bound account.
        val wrongMe = guard.verifyPrimaryFromLocalOcr("wxid_wrong_other", 23, nowMs = 10_500L)
        assertFalse(wrongMe.allowed)
        assertFalse(guard.isOcrPrimaryVerified())
        val okMe = guard.verifyPrimaryFromLocalOcr("wxid_cs_primary", 23, nowMs = 10_600L)
        assertTrue(okMe.allowed)
        assertTrue(guard.isOcrPrimaryVerified())

        // 2) Non-"me_tab" modes or flow/epoch-scoped launches NEVER bypass active-suspension requirement.
        events.clear()
        for ((mode, fid, ep) in listOf(
            Triple("chat", "", -1L),
            Triple("verify_step", "", -1L),
            Triple("me_tab", "flow_1", -1L),
            Triple("me_tab", "", 0L),
        )) {
            val strictCoord = makeCoord()
            assertFalse(
                strictCoord.onCreate(
                    ocrMode = mode,
                    expectedFlowId = fid,
                    expectedVerificationEpoch = ep,
                    requireActiveSuspension = false,
                )
            )
            assertTrue(strictCoord.requiresActiveSuspension())
            assertTrue(strictCoord.isAborted())
            assertFalse(strictCoord.hasLaunched())
        }
        assertTrue(events.all { it == "abort:OCR_CONSENT_EXPIRED" })

        // 3) Clone / chooser state still blocks standalone "me_tab" upfront.
        events.clear()
        val cloneGuard = WeChatGuardEngine(WeChatIsolationConfig(boundWechatId = "wxid_cs_primary"))
        cloneGuard.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = 51,
                nowMs = 10_000L,
                osWindowUserMatchPrimary = false,
                visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 51, osWindowUserMatchPrimary = false)),
            )
        )
        val blockedCoord = OneShotOcrConsentCoordinator(
            isSessionActive = { req -> if (req) cloneGuard.hasActiveOcrConsentSuspension(10_050L) else cloneGuard.canLaunchStandaloneMeTabConsent() },
            confirmWindowWithEngine = { _, _, _, _ -> false },
            launchSystemConsent = { events += "should_not_launch" },
            onAbortBeforeLaunch = { c, _ -> events += "blocked:$c" },
        )
        assertFalse(blockedCoord.onCreate("me_tab", "", -1L, requireActiveSuspension = false))
        assertEquals(listOf("blocked:OCR_CONSENT_WINDOW_REJECTED"), events)
    }

    @Test
    fun `recreated bridge updates window on matching flow and epoch while rejecting wrong flow epoch or rogue previous window`() {
        val guard = beforePrompt(noteActivity = false)
        guard.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "林女士", nowMs = 11_000L)
        val flowA = guard.currentPendingVerificationFlowId()
        val epochA = guard.currentContactVerificationEpoch()
        guard.beginOcrConsentSuspension(23, 11_100L)

        // Initial confirm registers window 24.
        assertTrue(guard.confirmAndNoteOcrConsentActivityWindow(24, flowA, epochA, 11_150L))

        // Rogue wrong previous bridge window on same flow/epoch is rejected and marks OWN_WINDOW_CONFLICT.
        val rogueGuard = beforePrompt(noteActivity = false)
        rogueGuard.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "林女士", nowMs = 11_000L)
        val fRogue = rogueGuard.currentPendingVerificationFlowId()
        val eRogue = rogueGuard.currentContactVerificationEpoch()
        rogueGuard.beginOcrConsentSuspension(23, 11_100L)
        assertTrue(rogueGuard.confirmAndNoteOcrConsentActivityWindow(24, fRogue, eRogue, 11_150L))
        assertFalse(rogueGuard.confirmAndNoteOcrConsentActivityWindow(25, fRogue, eRogue, 11_200L, expectedPreviousBridgeWindowId = 99))
        assertEquals("OWN_WINDOW_CONFLICT", rogueGuard.lastOcrConsentFailureAttribution()?.reason)

        // Recreated A11y event for 25 before Activity attaches does not destroy 24; Activity update with prev=24 succeeds cleanly.
        guard.noteOcrConsentActivityWindowIfUnregistered(25, 11_180L)
        assertTrue(guard.hasActiveOcrConsentSuspensionFor(flowA, epochA, 11_190L))
        assertTrue(guard.confirmAndNoteOcrConsentActivityWindow(25, flowA, epochA, 11_200L, expectedPreviousBridgeWindowId = 24))

        // Supersede with new flow B & epoch B: stale recreated Activity (flowA, epochA) MUST fail without polluting flow B!
        guard.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "王经理", nowMs = 11_300L)
        val flowB = guard.currentPendingVerificationFlowId()
        val epochB = guard.currentContactVerificationEpoch()
        guard.beginOcrConsentSuspension(23, 11_350L)

        assertFalse(guard.confirmAndNoteOcrConsentActivityWindow(26, flowA, epochA, 11_400L, expectedPreviousBridgeWindowId = 25))
        assertFalse(guard.confirmAndNoteOcrConsentActivityWindow(26, "", epochA, 11_410L, expectedPreviousBridgeWindowId = 25))
        assertTrue(guard.hasActiveOcrConsentSuspensionFor(flowB, epochB, 11_420L))

        // New flow B registers cleanly on its own window 28 and restores cleanly.
        assertTrue(guard.confirmAndNoteOcrConsentActivityWindow(28, flowB, epochB, 11_450L))
        assertTrue(guard.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 11_500L))
    }

    @Test
    fun `passive fade of confirmed picker and brief primary unreadable defer safely while blocking actions and requiring readable restore`() {
        // 1) Confirmed SystemUI picker(27) transiently unreadable & focused during PASSIVE_OBSERVATION as sole window.
        val guardB = openPicker(noteActivity = true)
        val fadingSysSole = VisibleWindowMeta(
            pkg = "",
            windowId = 27,
            isFocused = true,
            isActive = true,
            rootReadable = false,
        )
        val passiveDecision = guardB.onWindowObservation(
            picker.copy(windowId = -1, nowMs = 12_100L, visibleWindows = listOf(fadingSysSole)),
            projectionControlsPresent = false,
        )
        assertFalse(passiveDecision.allowed)
        assertEquals("OCR_CONSENT_SUSPENDED", passiveDecision.errorCode)
        assertTrue(guardB.hasActiveOcrConsentSuspension(12_200L))
        assertFalse(guardB.isOcrPrimaryVerified())
        assertFalse(guardB.checkScreenshotAllowed(12_200L).allowed)
        assertFalse(guardB.checkActionAllowed(org.json.JSONObject().put("type", "click"), 12_200L).allowed)
        assertFalse(guardB.checkActionAllowed(org.json.JSONObject().put("type", "send_message"), 12_200L).allowed)

        // Cannot restore or verify identity while primary window is still unreadable.
        val guardLockedRestore = openPicker(noteActivity = true)
        guardLockedRestore.onWindowObservation(
            picker.copy(windowId = -1, nowMs = 12_100L, visibleWindows = listOf(fadingSysSole)),
            projectionControlsPresent = false,
        )
        assertFalse(
            guardLockedRestore.restoreOcrConsentIfMatching(
                WECHAT_PACKAGE,
                "微信",
                23,
                nowMs = 12_250L,
                visibleWindows = listOf(wechat.copy(rootReadable = false)),
            )
        )
        assertFalse(guardLockedRestore.isOcrPrimaryVerified())

        // Once readable primary window(23) returns within grace, restore succeeds and clears attribution.
        guardB.onWindowObservation(returning.copy(nowMs = 12_400L, visibleWindows = listOf(wechat)))
        assertTrue(guardB.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 12_450L, visibleWindows = listOf(wechat)))
        assertTrue(guardB.isOcrPrimaryVerified())
        assertEquals("stage=RESTORED ownership=PRIMARY_SOLE_READABLE reason=OK", guardB.lastOcrConsentDiagnosticSummary())

        // 2) Expected original primary window(23) briefly unreadable & focused as sole window during transition.
        val guardA = beforePrompt(noteActivity = true)
        val unreadablePrimary = VisibleWindowMeta(
            pkg = "",
            windowId = 23,
            isFocused = true,
            isActive = true,
            rootReadable = false,
        )
        val fgDefer = guardA.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.LauncherUI",
            windowId = 23,
            nowMs = 11_400L,
            visibleWindows = listOf(unreadablePrimary),
        )
        assertFalse(fgDefer.allowed)
        assertEquals("OCR_CONSENT_SUSPENDED", fgDefer.errorCode)
        assertTrue(guardA.hasActiveOcrConsentSuspension(11_600L))
        assertFalse(guardA.checkScreenshotAllowed(11_600L).allowed)
        assertFalse(guardA.checkActionAllowed(org.json.JSONObject().put("type", "click"), 11_600L).allowed)
        assertFalse(guardA.isOcrPrimaryVerified())

        // Readable primary(23) returns -> restore succeeds.
        assertTrue(guardA.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 11_800L, visibleWindows = listOf(wechat)))
        assertTrue(guardA.isOcrPrimaryVerified())
    }

    @Test
    fun `transient unreadable deferral fails on timeout explicit nonpassive other app clone suspicious title unknown id or multi window`() {
        val fadingSysSole = VisibleWindowMeta(pkg = "", windowId = 27, isFocused = true, isActive = true, rootReadable = false)
        val unreadablePrimary = VisibleWindowMeta(pkg = "", windowId = 23, isFocused = true, isActive = true, rootReadable = false)

        // 1) Transient grace timeout (> 1500ms) invalidates.
        val timeoutGuard = openPicker(noteActivity = true)
        timeoutGuard.onWindowObservation(picker.copy(nowMs = 12_100L, visibleWindows = listOf(fadingSysSole)))
        assertTrue(timeoutGuard.hasActiveOcrConsentSuspension(12_200L))
        timeoutGuard.onWindowObservation(picker.copy(nowMs = 13_700L, visibleWindows = listOf(fadingSysSole)))
        assertFalse(timeoutGuard.hasActiveOcrConsentSuspension(13_710L))

        // 2) Original suspension expiresAtMs (36_000L) is never extended by transient deferral.
        val ttlGuard = beforePrompt(noteActivity = true)
        ttlGuard.foreground(returning.copy(nowMs = 35_800L, visibleWindows = listOf(unreadablePrimary)))
        assertTrue(ttlGuard.hasActiveOcrConsentSuspension(35_900L))
        assertFalse(ttlGuard.hasActiveOcrConsentSuspension(36_100L))

        // 3) Explicit onForegroundOrWindowChanged (non-passive) of unreadable SystemUI MUST fail immediately.
        val explicitSysGuard = openPicker(noteActivity = true)
        explicitSysGuard.foreground(picker.copy(nowMs = 12_100L, visibleWindows = listOf(fadingSysSole)))
        assertFalse(explicitSysGuard.hasActiveOcrConsentSuspension(12_110L))
        assertEquals("UNREADABLE_OVERLAY", explicitSysGuard.lastOcrConsentFailureAttribution()?.reason)

        // 4) Explicit other foreground app invalidates immediately.
        val otherAppGuard = openPicker(noteActivity = true)
        otherAppGuard.onWindowObservation(picker.copy(nowMs = 12_100L, visibleWindows = listOf(fadingSysSole)))
        otherAppGuard.foreground(WindowObservationInput(pkg = "com.android.settings", windowId = 77, nowMs = 12_200L))
        assertFalse(otherAppGuard.hasActiveOcrConsentSuspension(12_210L))

        // 5) Clone, suspicious title, unknown windowId, multi-window, and switched unreadable ID all fail immediately.
        for (badVisible in listOf(
            listOf(fadingSysSole.copy(osWindowUserMatchPrimary = false)),
            listOf(fadingSysSole.copy(windowTitle = "微信分身")),
            listOf(fadingSysSole.copy(windowId = 99)),
            listOf(fadingSysSole, VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 23, rootReadable = true)),
        )) {
            val badGuard = openPicker(noteActivity = true)
            badGuard.onWindowObservation(picker.copy(nowMs = 12_100L, visibleWindows = badVisible))
            assertFalse(badGuard.hasActiveOcrConsentSuspension(12_110L))
        }

        // Changing unreadable primary ID from 23 to 44 fails immediately.
        val badPrimarySwitch = beforePrompt(noteActivity = true)
        badPrimarySwitch.foreground(returning.copy(windowId = 23, nowMs = 11_400L, visibleWindows = listOf(unreadablePrimary)))
        assertTrue(badPrimarySwitch.hasActiveOcrConsentSuspension(11_450L))
        badPrimarySwitch.foreground(returning.copy(windowId = 44, nowMs = 11_500L, visibleWindows = listOf(unreadablePrimary.copy(windowId = 44))))
        assertFalse(badPrimarySwitch.hasActiveOcrConsentSuspension(11_510L))
    }

    @Test
    fun `direct restore after deferral rejects elapsed grace clock regression and empty visibleWindows without breaking slow readable picker`() {
        val fadingSysSole = VisibleWindowMeta(pkg = "", windowId = 27, isFocused = true, isActive = true, rootReadable = false)
        val unreadablePrimary = VisibleWindowMeta(pkg = "", windowId = 23, isFocused = true, isActive = true, rootReadable = false)
        val readableSys = VisibleWindowMeta(pkg = "com.android.systemui", windowId = 27, isFocused = true, isActive = true, rootReadable = true)

        // 1) Scenario 12: deferred at 17_380ms, no intermediate callback, direct restore at +2875ms (>1500ms) MUST fail.
        val lateSys = openPicker(noteActivity = true)
        lateSys.onWindowObservation(picker.copy(nowMs = 17_380L, visibleWindows = listOf(fadingSysSole)))
        assertTrue(lateSys.hasActiveOcrConsentSuspension(17_399L))
        assertFalse(lateSys.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 20_255L, visibleWindows = listOf(wechat)))
        assertFalse(lateSys.isOcrPrimaryVerified())

        val latePrimary = beforePrompt(noteActivity = true)
        latePrimary.onWindowObservation(returning.copy(nowMs = 17_380L, visibleWindows = listOf(unreadablePrimary)))
        assertTrue(latePrimary.hasActiveOcrConsentSuspension(17_399L))
        assertFalse(latePrimary.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 20_255L, visibleWindows = listOf(wechat)))

        // 2) Scenario 13: deferred at 17_380ms, no intermediate callback, restore clock regressed (-101ms) MUST fail.
        val regressedSys = openPicker(noteActivity = true)
        regressedSys.onWindowObservation(picker.copy(nowMs = 17_380L, visibleWindows = listOf(fadingSysSole)))
        assertTrue(regressedSys.hasActiveOcrConsentSuspension(17_399L))
        assertFalse(regressedSys.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 17_279L, visibleWindows = listOf(wechat)))

        val regressedPrimary = beforePrompt(noteActivity = true)
        regressedPrimary.onWindowObservation(returning.copy(nowMs = 17_380L, visibleWindows = listOf(unreadablePrimary)))
        assertFalse(regressedPrimary.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 17_279L, visibleWindows = listOf(wechat)))

        // 3) Scenarios 14 & 15: deferred session MUST require non-empty sole readable original primary WeChat window (emptyList rejected).
        val emptySys = openPicker(noteActivity = true)
        emptySys.onWindowObservation(picker.copy(nowMs = 17_380L, visibleWindows = listOf(fadingSysSole)))
        assertFalse(emptySys.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 17_514L, visibleWindows = emptyList()))

        val emptyPrimary = beforePrompt(noteActivity = true)
        emptyPrimary.onWindowObservation(returning.copy(nowMs = 17_380L, visibleWindows = listOf(unreadablePrimary)))
        assertFalse(emptyPrimary.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 17_514L, visibleWindows = emptyList()))

        // 4) Later callback arriving after >1500ms or with empty visibleWindows MUST NOT wipe expiration fact.
        val lateCallbackSys = openPicker(noteActivity = true)
        lateCallbackSys.onWindowObservation(picker.copy(nowMs = 17_380L, visibleWindows = listOf(fadingSysSole)))
        lateCallbackSys.onWindowObservation(picker.copy(nowMs = 17_450L, visibleWindows = emptyList()))
        lateCallbackSys.onWindowObservation(returning.copy(nowMs = 20_210L, visibleWindows = listOf(wechat)))
        assertFalse(lateCallbackSys.hasActiveOcrConsentSuspension(20_215L))
        assertFalse(lateCallbackSys.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 20_255L, visibleWindows = listOf(wechat)))

        // 5) Genuine readable picker (either uninterrupted or quick <1500ms blink then readable for several seconds) succeeds.
        val realSlowPicker = openPicker(noteActivity = true)
        realSlowPicker.onWindowObservation(picker.copy(nowMs = 17_380L, visibleWindows = listOf(fadingSysSole)))
        realSlowPicker.onWindowObservation(picker.copy(nowMs = 17_460L, visibleWindows = listOf(readableSys)))
        assertTrue(realSlowPicker.hasActiveOcrConsentSuspension(22_000L))
        assertTrue(realSlowPicker.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 22_050L, visibleWindows = listOf(wechat)))
        assertTrue(realSlowPicker.isOcrPrimaryVerified())
    }

    @Test
    fun `confirmed single-app picker overlapping resuming consent bridge preserves verified contact session`() {
        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundWechatId = "wxid_cs_primary",
                subscriptionId = "sub_test",
                bindingVersion = 2,
                managedProfileActive = true,
            )
        )
        guard.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
        val started = guard.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "林女士",
            nowMs = 10_000L,
            expectedStableContactId = "wxid_cust_lin",
        )
        assertEquals("need_primary_me_tab", started.step)
        val flowId = guard.currentPendingVerificationFlowId()
        val epoch = guard.currentContactVerificationEpoch()
        val scope = ProjectionScopeSignals(
            projectionSessionId = "proj_consent_overlap_1",
            userChoiceConfigUsed = true,
            callbackRegistered = true,
            projectionActive = true,
            projectionStopped = false,
            capturedContentVisible = true,
            occludedVisibilityDropObserved = true,
            unexpectedResizeObserved = false,
            systemAppSelectorSucceeded = true,
            selectorBackedOut = false,
            selectorActivityName = ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY,
            selectorPromptFlowId = flowId,
            selectorPromptEpoch = epoch,
            visibilityCallbackCount = 1,
            targetDisappearedObserved = false,
        )
        val activeWechat = wechat.copy(isFocused = true, isActive = true)
        val env = ContinuityEnvironmentSnapshot(
            nowMs = 10_100L,
            flowId = flowId,
            role = ContactVerificationRole.CUSTOMER,
            epoch = epoch,
            bindingSnapshot = WeChatBindingSnapshot(
                subscriptionId = "sub_test",
                bindingVersion = 2,
                managedProfileActive = true,
            ),
            scopeSignals = scope,
            observedPkg = WECHAT_PACKAGE,
            reportedWindowId = 23,
            visibleWindows = listOf(activeWechat),
        )
        assertTrue(guard.beginContinuityContactVerification("proj_consent_overlap_1", 10_050L, nowMs = 10_100L).ok)
        val meTab = listOf(
            OcrLineBlock("客服主号", intArrayOf(220, 140, 560, 210)),
            OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 215, 760, 265)),
            OcrLineBlock("服务", intArrayOf(140, 420, 290, 470)),
            OcrLineBlock("收藏", intArrayOf(140, 520, 290, 570)),
            OcrLineBlock("微信", intArrayOf(70, 900, 190, 960)),
            OcrLineBlock("通讯录", intArrayOf(320, 900, 460, 960)),
            OcrLineBlock("发现", intArrayOf(560, 900, 700, 960)),
            OcrLineBlock("我", intArrayOf(800, 900, 920, 960)),
        )
        val chatAnchor = listOf(
            OcrLineBlock("林女士", intArrayOf(380, 60, 620, 110)),
            OcrLineBlock("15:10", intArrayOf(440, 170, 560, 205)),
            OcrLineBlock("首条消息", intArrayOf(150, 240, 640, 300), bubbleId = "b1", bubbleBoundsNorm = intArrayOf(130, 225, 660, 315), hasBubbleContainerProof = true),
            OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
        )
        val chatInfo = listOf(
            OcrLineBlock("聊天信息", intArrayOf(120, 55, 360, 105)),
            OcrLineBlock("林女士", intArrayOf(100, 180, 240, 225)),
            OcrLineBlock("查找聊天内容", intArrayOf(100, 360, 420, 410)),
            OcrLineBlock("消息免打扰", intArrayOf(100, 480, 380, 530)),
            OcrLineBlock("置顶聊天", intArrayOf(100, 560, 340, 610)),
        )
        val profileBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(260, 160, 560, 220)),
            OcrLineBlock("昵称：林女士", intArrayOf(260, 222, 580, 240)),
            OcrLineBlock("微信号：wxid_cust_lin", intArrayOf(260, 242, 760, 290)),
            OcrLineBlock("设置备注和标签", intArrayOf(100, 420, 480, 470)),
            OcrLineBlock("朋友权限", intArrayOf(100, 500, 340, 550)),
            OcrLineBlock("发消息", intArrayOf(360, 690, 640, 750)),
        )
        assertTrue(guard.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.LauncherUI"), meTab, nowMs = 10_100L).ok)
        assertTrue(guard.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = 10_200L), chatAnchor, nowMs = 10_200L).ok)
        assertTrue(guard.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 24, visibleWindows = listOf(activeWechat.copy(windowId = 24)), nowMs = 10_300L), chatInfo, nowMs = 10_300L).ok)
        assertTrue(guard.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 25, visibleWindows = listOf(activeWechat.copy(windowId = 25)), nowMs = 10_400L), profileBlocks, nowMs = 10_400L).ok)
        assertTrue(guard.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 24, visibleWindows = listOf(activeWechat.copy(windowId = 24)), nowMs = 10_500L), chatInfo, nowMs = 10_500L).ok)
        val step6 = guard.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = 10_600L), chatAnchor, nowMs = 10_600L)
        assertTrue(step6.verified)
        val confirmed = guard.confirmServerContactVerification(
            localVerificationId = step6.verificationResult!!.session!!.verificationId,
            serverVerificationId = "cv_srv_overlap_1",
            subscriptionId = "sub_test",
            bindingVersion = 2,
            nowMs = 11_000L,
        )
        assertNotNull(confirmed)

        // Launch live_baseline consent on empty-a11y returning chat -> bridge(24) -> permission(26) -> picker(27).
        val epochBeforeConsent = guard.currentContactVerificationEpoch()
        guard.beginOcrConsentSuspension(expectedWindowId = 23, nowMs = 45_000L)
        assertTrue(guard.confirmAndNoteOcrConsentActivityWindow(24, "", epochBeforeConsent, nowMs = 45_100L))
        guard.onForegroundOrWindowChanged(picker.pkg, "MediaProjectionPermissionActivity", 26, 45_200L)
        guard.onForegroundOrWindowChanged(picker.pkg, picker.activity, 27, 45_500L)
        // Passive observation with OEM picker title and blank activity MUST also remain valid once non-clone/non-blocked.
        guard.onWindowObservation(
            WindowObservationInput(
                pkg = picker.pkg,
                activity = "",
                windowTitle = "选择要共享的应用",
                windowId = 27,
                nowMs = 45_700L,
                visibleWindows = listOf(VisibleWindowMeta(pkg = picker.pkg, windowTitle = "选择要共享的应用", windowId = 27, isFocused = true, isActive = true), wechat),
            )
        )
        // Crucial race: when user selects WeChat, OneShotOcrConsentActivity(24) resumes BEFORE picker(27) vanishes!
        val ownMeta = VisibleWindowMeta(pkg = "com.touchlink.android", windowId = 24, isFocused = true, isActive = true, rootReadable = true)
        val pickerMeta = VisibleWindowMeta(pkg = "com.android.systemui", windowId = 27, rootReadable = true)
        guard.onForegroundOrWindowChanged(
            pkg = bridge.pkg,
            activity = bridge.activity,
            windowId = 24,
            nowMs = 57_000L,
            visibleWindows = listOf(ownMeta, pickerMeta, wechat),
        )
        assertTrue(guard.hasActiveOcrConsentSuspension(57_050L))

        // Strict projection signal boundary: titles alone or generic AppSelector/file-picker MUST stay rejected.
        assertFalse(
            WeChatInAppAccountDetector.isTrustedSystemProjectionConsentWindow(
                pkg = "com.android.systemui",
                activity = "",
                windowTitle = "录屏已停止",
                projectionControlsPresent = false,
            )
        )
        assertFalse(
            WeChatInAppAccountDetector.isTrustedSystemProjectionConsentWindow(
                pkg = "com.android.systemui",
                activity = "",
                windowTitle = "单个应用的通知",
                projectionControlsPresent = false,
            )
        )
        assertFalse(
            WeChatInAppAccountDetector.isTrustedSystemProjectionConsentWindow(
                pkg = "com.android.systemui",
                activity = "",
                windowTitle = "Single app battery usage",
                projectionControlsPresent = false,
            )
        )
        assertFalse(
            WeChatInAppAccountDetector.isTrustedSystemProjectionConsentWindow(
                pkg = "com.android.systemui",
                activity = "com.example.AppSelectorActivity",
                windowTitle = "选择单个应用来接收文件",
                projectionControlsPresent = false,
            )
        )

        // Strict overlap matrix: ONLY clean & closing-selector (not active, not focused) with active/focused own bridge restore!
        for (kind in listOf("clean", "closing", "active", "focused", "absent", "bridgeUnfocused", "unregistered", "changed", "multiple", "clone")) {
            val g = openPicker(noteActivity = true)
            val bridgeMeta = VisibleWindowMeta(
                pkg = "com.touchlink.android",
                windowId = 24,
                isActive = kind != "bridgeUnfocused",
                isFocused = kind != "bridgeUnfocused",
                rootReadable = true,
            )
            val selMeta = VisibleWindowMeta(
                pkg = "com.android.systemui",
                windowId = if (kind == "unregistered") 85 else 27,
                isActive = kind == "active",
                isFocused = kind == "focused",
                windowTitle = if (kind == "clone") "微信分身" else "",
                rootReadable = true,
            )
            val vis = when (kind) {
                "clean" -> listOf(bridgeMeta, wechat)
                "absent" -> listOf(selMeta, wechat)
                "changed" -> listOf(bridgeMeta, selMeta, wechat.copy(windowId = 45))
                "multiple" -> listOf(bridgeMeta, selMeta, wechat, wechat.copy(windowId = 45))
                else -> listOf(bridgeMeta, selMeta, wechat)
            }
            g.onForegroundOrWindowChanged(bridge.pkg, bridge.activity, 24, 15_000L, "", vis)
            g.onWindowObservation(returning.copy(nowMs = 15_050L))
            val res = g.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, true, 15_100L, listOf(wechat))
            assertEquals("overlap mismatch for $kind", kind == "clean" || kind == "closing", res)
        }

        // Return to the same primary WeChat window (23, empty a11y nodes), then restore & verify LIVE_GUARD + contact intact!
        guard.onWindowObservation(returning.copy(nowMs = 57_200L))
        assertTrue(guard.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 57_400L, visibleWindows = listOf(wechat)))
        val decAfter = guard.checkScreenshotAllowed(57_400L)
        val contactAfter = guard.getActiveVerifiedContact(57_400L)
        assertTrue(decAfter.allowed)
        assertEquals(WeChatWindowSource.PRIMARY_VERIFIED, decAfter.source)
        assertNotNull(contactAfter)
        assertEquals("cv_srv_overlap_1", contactAfter!!.serverVerificationId)
        val liveGuardDiag = guard.formatLiveGuardDiagnostic(nowMs = 57_400L, windowId = 23, debugEnabled = true)
        assertEquals(
            "LIVE_GUARD start_primary=true start_contact=true restored=OK stage=RESTORED owner=PRIMARY_SOLE_READABLE fail=NONE post_primary=true post_contact=true cause=OK",
            liveGuardDiag,
        )
    }

    @Test
    fun `closing confirmed window with lingering active flag is tolerated only when focused primary wechat returns and unregistered or focused unreadable still fails with pre_stage and trigger attribution`() {
        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                boundWechatId = "wxid_cs_primary",
                subscriptionId = "sub_close_attr",
                bindingVersion = 2,
            )
        )
        assertTrue(guard.verifyPrimaryFromLocalOcr(observedWechatId = "wxid_cs_primary", windowId = 23, nowMs = 10_000L).allowed)
        val wechatFocused = VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            isFocused = true,
            isActive = true,
            rootReadable = true,
        )
        val sysPicker = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowTitle = "共享一个应用",
            windowId = 27,
            isFocused = true,
            isActive = true,
            rootReadable = true,
        )

        fun setupPickerStage(tBase: Long) {
            guard.beginOcrConsentSuspension(expectedWindowId = 23, nowMs = tBase)
            assertTrue(guard.confirmAndNoteOcrConsentActivityWindow(windowId = 24, nowMs = tBase + 50L))
            guard.onForegroundOrWindowChanged(
                pkg = "com.android.systemui",
                activity = "com.android.systemui.mediaprojection.appselector.MediaProjectionAppSelectorActivity",
                windowId = 27,
                nowMs = tBase + 100L,
                windowTitle = "共享一个应用",
                visibleWindows = listOf(sysPicker, wechatFocused.copy(isFocused = false)),
                projectionControlsPresent = true,
            )
            assertEquals(WeChatGuardEngine.OcrConsentTransitionStage.SUSPENDED_SYSTEM_PICKER, guard.lastOcrConsentTransitionStage())
        }

        // 1) Positive: confirmed AppSelector window 27 closing (rootReadable=false, isFocused=false, lingering isActive=true)
        // alongside focused readable expected primary WeChat 23 -> safely returns and restores!
        setupPickerStage(20_000L)
        val closingSysLingeringActive = VisibleWindowMeta(
            pkg = "",
            windowTitle = "",
            windowId = 27,
            isFocused = false,
            isActive = true,
            rootReadable = false,
        )
        val decision = guard.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 23,
                nowMs = 20_300L,
                visibleWindows = listOf(closingSysLingeringActive, wechatFocused),
            )
        )
        assertFalse(decision.allowed)
        assertEquals(WeChatGuardEngine.OcrConsentTransitionStage.SUSPENDED_RETURNING, guard.lastOcrConsentTransitionStage())
        assertEquals(WeChatGuardEngine.OcrConsentWindowOwnership.PRIMARY_WITH_CLOSING_REGISTERED, guard.lastOcrConsentWindowOwnership())
        assertTrue(guard.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 20_400L, visibleWindows = listOf(wechatFocused)))

        // 2) Negative A: unregistered unreadable window (id=88) even when isActive=false MUST STILL reject & preserve first failure attribution!
        setupPickerStage(30_000L)
        guard.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 23,
                nowMs = 30_250L,
                visibleWindows = listOf(
                    VisibleWindowMeta(pkg = "", windowId = 88, isFocused = false, isActive = false, rootReadable = false),
                    wechatFocused,
                ),
            )
        )
        // Later restore/cancel/capture failures must NOT overwrite the first PASSIVE_PROBE attribution.
        assertFalse(guard.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 30_500L, visibleWindows = listOf(wechatFocused)))
        guard.recordCaptureCheckFailureIfNeeded("AFTER_FAIL", WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE, listOf(wechatFocused), 23)
        val attrA = guard.lastOcrConsentFailureAttribution()!!
        assertEquals(WeChatGuardEngine.OcrConsentTransitionStage.SUSPENDED_SYSTEM_PICKER, attrA.preFailureStage)
        assertEquals(WeChatGuardEngine.OcrConsentTriggerPath.PASSIVE_PROBE, attrA.triggerPath)
        assertEquals(WeChatGuardEngine.OcrConsentEventKind.VISIBLE_WINDOWS_ASSESSMENT, attrA.eventKind)
        assertEquals(WeChatGuardEngine.OcrConsentWindowOwnership.UNREGISTERED_UNREADABLE, attrA.ownership)
        assertEquals("UNREADABLE_WINDOW", attrA.reason)
        assertTrue(attrA.ownBridgeRegistered)
        assertEquals(1, attrA.confirmedBridgeCount)
        assertEquals(1, attrA.confirmedSystemCount)
        assertTrue(attrA.unreadableUnregistered)
        assertTrue(attrA.hasReadablePrimaryWechat)
        assertTrue(attrA.primaryWechatFocusedOrActive)

        val liveAttrLog = guard.formatLiveGuardAttributionDiagnostic(debugEnabled = true)
        assertTrue(liveAttrLog, liveAttrLog.contains("LIVE_GUARD_ATTR "))
        assertTrue(liveAttrLog, liveAttrLog.contains("pre_stage=SUSPENDED_SYSTEM_PICKER"))
        assertTrue(liveAttrLog, liveAttrLog.contains("confirmed_win=true"))
        assertTrue(liveAttrLog, liveAttrLog.contains("own_reg=true"))
        assertTrue(liveAttrLog, liveAttrLog.contains("prim_vis=true"))
        assertTrue(liveAttrLog, liveAttrLog.contains("prim_focus=true"))
        assertTrue(liveAttrLog, liveAttrLog.contains("first_fail=UNREADABLE_WINDOW"))
        assertTrue(liveAttrLog, liveAttrLog.contains("trigger=PASSIVE_PROBE"))
        assertEquals("", guard.formatLiveGuardAttributionDiagnostic(debugEnabled = false))
        for (secret in listOf("23", "24", "27", "88", "wxid", "com.", "sub_close")) {
            assertFalse("leaked $secret in $liveAttrLog", liveAttrLog.contains(secret))
        }

        // 3) Negative B: confirmed window 27 holding isFocused=true while unreadable MUST STILL reject!
        setupPickerStage(40_000L)
        guard.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            windowId = 23,
            nowMs = 40_250L,
            visibleWindows = listOf(
                VisibleWindowMeta(pkg = "", windowId = 27, isFocused = true, isActive = true, rootReadable = false),
                wechatFocused.copy(isFocused = false, isActive = false),
            ),
        )
        assertFalse(guard.hasActiveOcrConsentSuspension(40_300L))
        val attrB = guard.lastOcrConsentFailureAttribution()!!
        assertEquals(WeChatGuardEngine.OcrConsentTriggerPath.FOREGROUND_OR_WINDOW, attrB.triggerPath)
        assertTrue(attrB.unreadableHasFocusOrActive)
        assertTrue(attrB.unreadableMatchesConfirmedSystem)
        assertFalse(attrB.unreadableUnregistered)
        assertFalse(attrB.primaryWechatFocusedOrActive)
    }

    @Test
    fun `precondition readable primary within 1500ms ends transient timer without early identity and rejects timeout or clock rollback`() {
        val wechatFocused = wechat.copy(isFocused = true, isActive = true)
        val unreadablePrimary = VisibleWindowMeta(
            pkg = "",
            windowId = 23,
            isFocused = true,
            isActive = true,
            rootReadable = false,
        )

        fun setupTransientExpectedPrimary(
            baseMs: Long,
            asPickerStage: Boolean = false,
        ): WeChatGuardEngine {
            val g = WeChatGuardEngine(
                WeChatIsolationConfig(
                    boundWechatId = "wxid_cs_primary",
                    subscriptionId = "sub_trans",
                    bindingVersion = 3,
                    managedProfileActive = true,
                )
            )
            g.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
            g.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "林女士", nowMs = baseMs)
            val meRes = g.stepContactVerificationFromOcr(
                listOf(
                    OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 720, 270)),
                    OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
                ),
                returning.copy(nowMs = baseMs + 100L),
                true,
            )
            assertEquals("need_private_chat", meRes.step)
            g.beginOcrConsentSuspension(23, baseMs + 500L)
            assertTrue(g.confirmAndNoteOcrConsentActivityWindow(24, nowMs = baseMs + 600L))
            g.onForegroundOrWindowChanged(picker.pkg, "MediaProjectionPermissionActivity", 26, baseMs + 700L)
            if (asPickerStage) {
                g.onForegroundOrWindowChanged(picker.pkg, picker.activity, 27, baseMs + 800L)
            }
            val deferDec = g.onWindowObservation(
                returning.copy(nowMs = baseMs + 1_000L, visibleWindows = listOf(unreadablePrimary))
            )
            assertFalse(deferDec.allowed)
            assertEquals("OCR_CONSENT_SUSPENDED", deferDec.errorCode)
            return g
        }

        // 1) Positive A: expected primary transiently unreadable at +1_000ms (with pre_stage=SUSPENDED_SYSTEM_PROMPT),
        // BEFORE_CAPTURE precondition recovers within 500ms (+350ms), stays suspended until OCR completes >1500ms later.
        val posA = setupTransientExpectedPrimary(baseMs = 10_000L, asPickerStage = false)
        val confirmA = posA.confirmTransientPrimaryWechatReadableIfMatching(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            visibleWindows = listOf(wechatFocused),
            sampleStartedAtMs = 11_340L,
            nowMs = 11_350L,
            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
        )
        assertTrue(confirmA.ok)
        assertTrue(confirmA.clearedTransientTimer)
        // Must stay suspended — never verify identity or allow capture/send before final restore!
        assertTrue(posA.hasActiveOcrConsentSuspension(11_350L))
        assertFalse(posA.isOcrPrimaryVerified())
        assertFalse(posA.checkScreenshotAllowed(11_350L).allowed)
        assertFalse(posA.checkActionAllowed(org.json.JSONObject().put("type", "click"), 11_350L).allowed)
        assertFalse(posA.checkActionAllowed(org.json.JSONObject().put("type", "send_message"), 11_350L).allowed)
        val duringOcrAttr = posA.formatLiveGuardAttributionDiagnostic(debugEnabled = true)
        assertTrue(duringOcrAttr, duringOcrAttr.contains("trans_origin=EXPECTED_PRIMARY"))
        assertTrue(duringOcrAttr, duringOcrAttr.contains("first_read_bucket=WITHIN_500MS"))
        assertTrue(duringOcrAttr, duringOcrAttr.contains("first_read_trigger=BEFORE_CAPTURE"))
        // No new accessibility event arrives; OCR finishes > 1500ms after 11_000L while suspension check fires mid-OCR.
        assertTrue(posA.hasActiveOcrConsentSuspension(12_800L))
        val postCheckA = posA.confirmTransientPrimaryWechatReadableIfMatching(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            visibleWindows = listOf(wechatFocused),
            sampleStartedAtMs = 13_190L,
            nowMs = 13_200L,
            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.POST_CAPTURE_CHECK,
        )
        assertTrue(postCheckA.ok)
        assertTrue(posA.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 13_210L, visibleWindows = listOf(wechatFocused)))
        assertTrue(posA.isOcrPrimaryVerified())
        assertEquals("LIVE_GUARD start_primary=true start_contact=false restored=OK stage=RESTORED owner=PRIMARY_SOLE_READABLE fail=NONE post_primary=true post_contact=false cause=CONTACT_MISSING",
            posA.formatLiveGuardDiagnostic(nowMs = 13_210L, windowId = 23, debugEnabled = true))

        // 2) Positive B: empty visibleWindows fallback at BEFORE_CAPTURE does NOT end timer; AFTER_CAPTURE within 1500ms does.
        val posB = setupTransientExpectedPrimary(baseMs = 20_000L, asPickerStage = true)
        val emptyBefore = posB.confirmTransientPrimaryWechatReadableIfMatching(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            visibleWindows = emptyList(),
            sampleStartedAtMs = 21_290L,
            nowMs = 21_300L,
            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
        )
        assertTrue(emptyBefore.ok)
        assertFalse(emptyBefore.clearedTransientTimer)
        // Must NOT succeed restore directly on emptyList even after BEFORE_CAPTURE ran
        val afterCap = posB.confirmTransientPrimaryWechatReadableIfMatching(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            visibleWindows = listOf(wechatFocused),
            sampleStartedAtMs = 21_890L,
            nowMs = 21_900L, // +900ms from 21_000L -> WITHIN_1500MS
            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE,
        )
        assertTrue(afterCap.ok)
        assertTrue(afterCap.clearedTransientTimer)
        val midOcrAttrB = posB.formatLiveGuardAttributionDiagnostic(debugEnabled = true)
        assertTrue(midOcrAttrB, midOcrAttrB.contains("first_read_bucket=WITHIN_1500MS"))
        assertTrue(midOcrAttrB, midOcrAttrB.contains("first_read_trigger=AFTER_CAPTURE"))
        assertTrue(posB.hasActiveOcrConsentSuspension(23_200L))
        assertTrue(posB.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 23_300L, visibleWindows = listOf(wechatFocused)))

        // 3) Negative A: timeout BEFORE any readable evidence arrives -> SUSPENSION_CHECK fails with TIMEOUT & NONE bucket.
        val timeoutBefore = setupTransientExpectedPrimary(baseMs = 30_000L)
        assertFalse(timeoutBefore.hasActiveOcrConsentSuspension(32_600L))
        val timeoutAttr = timeoutBefore.formatLiveGuardAttributionDiagnostic(debugEnabled = true)
        assertTrue(timeoutAttr, timeoutAttr.contains("timing=TIMEOUT"))
        assertTrue(timeoutAttr, timeoutAttr.contains("trans_origin=EXPECTED_PRIMARY"))
        assertTrue(timeoutAttr, timeoutAttr.contains("first_read_bucket=NONE"))
        assertTrue(timeoutAttr, timeoutAttr.contains("first_read_trigger=NONE"))
        assertTrue(timeoutAttr, timeoutAttr.contains("first_fail=UNREADABLE_WINDOW"))
        assertTrue(timeoutAttr, timeoutAttr.contains("trigger=SUSPENSION_CHECK"))
        assertEquals("", timeoutBefore.formatLiveGuardAttributionDiagnostic(debugEnabled = false))
        for (secret in listOf("23", "24", "26", "27", "wxid", "sub_trans")) {
            assertFalse("leaked $secret in $timeoutAttr", timeoutAttr.contains(secret))
        }

        // 4) Negative B: readable BEFORE_CAPTURE arrives AFTER 1500ms -> TIMEOUT + AFTER_1500MS.
        val latePre = setupTransientExpectedPrimary(baseMs = 40_000L)
        val latePreRes = latePre.confirmTransientPrimaryWechatReadableIfMatching(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            visibleWindows = listOf(wechatFocused),
            sampleStartedAtMs = 42_590L,
            nowMs = 42_600L, // +1_600ms > 1500ms
            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
        )
        assertFalse(latePreRes.ok)
        assertEquals("OCR_CONSENT_TIMEOUT", latePreRes.errorCode)
        val latePreAttr = latePre.formatLiveGuardAttributionDiagnostic(debugEnabled = true)
        assertTrue(latePreAttr, latePreAttr.contains("timing=TIMEOUT"))
        assertTrue(latePreAttr, latePreAttr.contains("trans_origin=EXPECTED_PRIMARY"))
        assertTrue(latePreAttr, latePreAttr.contains("first_read_bucket=AFTER_1500MS"))
        assertTrue(latePreAttr, latePreAttr.contains("first_read_trigger=BEFORE_CAPTURE"))

        // 5) Negative C: clock rollback (before sampleStartedAtMs, before transientStart, and after recovery floor) -> CLOCK_ROLLBACK.
        val rbSample = setupTransientExpectedPrimary(baseMs = 50_000L)
        val rbSampleRes = rbSample.confirmTransientPrimaryWechatReadableIfMatching(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            visibleWindows = listOf(wechatFocused),
            sampleStartedAtMs = 51_400L,
            nowMs = 51_390L, // completed < started
            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
        )
        assertFalse(rbSampleRes.ok)
        assertEquals("CLOCK_ROLLBACK", rbSampleRes.errorCode)
        assertTrue(rbSample.formatLiveGuardAttributionDiagnostic(debugEnabled = true).contains("timing=CLOCK_ROLLBACK"))

        val rbBeforeStart = setupTransientExpectedPrimary(baseMs = 60_000L)
        val rbBeforeRes = rbBeforeStart.confirmTransientPrimaryWechatReadableIfMatching(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            visibleWindows = listOf(wechatFocused),
            sampleStartedAtMs = 60_900L,
            nowMs = 60_950L, // < transientStart (61_000L)
            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
        )
        assertFalse(rbBeforeRes.ok)
        assertEquals("CLOCK_ROLLBACK", rbBeforeRes.errorCode)
        val rbBeforeAttr = rbBeforeStart.formatLiveGuardAttributionDiagnostic(debugEnabled = true)
        assertTrue(rbBeforeAttr, rbBeforeAttr.contains("timing=CLOCK_ROLLBACK"))
        assertTrue(rbBeforeAttr, rbBeforeAttr.contains("first_read_bucket=BEFORE_START"))

        val rbAfterRecovery = setupTransientExpectedPrimary(baseMs = 70_000L)
        assertTrue(
            rbAfterRecovery.confirmTransientPrimaryWechatReadableIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = 23,
                visibleWindows = listOf(wechatFocused),
                sampleStartedAtMs = 71_290L,
                nowMs = 71_300L,
                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
            ).ok
        )
        // Wall clock rolls back between pre-capture recovery and restore
        assertFalse(rbAfterRecovery.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 71_250L, visibleWindows = listOf(wechatFocused)))
        val rbAfterAttr = rbAfterRecovery.formatLiveGuardAttributionDiagnostic(debugEnabled = true)
        assertTrue(rbAfterAttr, rbAfterAttr.contains("timing=CLOCK_ROLLBACK"))
        assertTrue(rbAfterAttr, rbAfterAttr.contains("first_fail=CLOCK_ROLLBACK"))

        // 6) Negative D: original consent TTL exceeded even within 1500ms of transient start -> NEVER extended!
        val ttlGuard = beforePrompt(noteActivity = true) // created=11_000, expires=36_000
        ttlGuard.onForegroundOrWindowChanged(WECHAT_PACKAGE, ".ui.LauncherUI", 23, 35_800L, visibleWindows = listOf(unreadablePrimary))
        val ttlRes = ttlGuard.confirmTransientPrimaryWechatReadableIfMatching(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            visibleWindows = listOf(wechatFocused),
            sampleStartedAtMs = 36_040L,
            nowMs = 36_050L, // only +250ms from 35_800, but > expiresAtMs 36_000!
            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
        )
        assertFalse(ttlRes.ok)
        assertEquals("OCR_CONSENT_TIMEOUT", ttlRes.errorCode)
        assertTrue(ttlGuard.formatLiveGuardAttributionDiagnostic(debugEnabled = true).contains("timing=TIMEOUT"))

        // 7) Negative E: wrong ID, clone, multi-window unknown overlay, system window, config change, and wrong flow/epoch all reject.
        val wrongFlowGuard = setupTransientExpectedPrimary(baseMs = 80_000L)
        assertFalse(
            wrongFlowGuard.confirmTransientPrimaryWechatReadableIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = 23,
                visibleWindows = listOf(wechatFocused),
                expectedVerificationEpoch = 999L,
                sampleStartedAtMs = 81_200L,
                nowMs = 81_210L,
                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
            ).ok
        )

        for (badCall in listOf(
            Pair(44, listOf(wechatFocused.copy(windowId = 44))),
            Pair(23, listOf(wechatFocused.copy(osWindowUserMatchPrimary = false))),
            Pair(23, listOf(wechatFocused.copy(windowTitle = "微信分身"))),
            Pair(23, listOf(wechatFocused, VisibleWindowMeta(pkg = "", windowId = 88, rootReadable = false))),
            Pair(27, listOf(VisibleWindowMeta(pkg = "com.android.systemui", windowId = 27, rootReadable = true))),
        )) {
            val badG = setupTransientExpectedPrimary(baseMs = 90_000L)
            val badPkg = if (badCall.second.singleOrNull()?.pkg == "com.android.systemui") "com.android.systemui" else WECHAT_PACKAGE
            val res = badG.confirmTransientPrimaryWechatReadableIfMatching(
                pkg = badPkg,
                windowTitle = "微信",
                windowId = badCall.first,
                visibleWindows = badCall.second,
                sampleStartedAtMs = 91_200L,
                nowMs = 91_210L,
                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
            )
            assertFalse("expected reject for $badCall", res.ok)
            assertFalse(badG.hasActiveOcrConsentSuspension(91_220L))
            assertFalse(badG.isOcrPrimaryVerified())
        }
    }

    @Test
    fun `concurrent readable callback during precondition sample is accepted while second confirmed system fade re-evaluates origin`() {
        val wechatFocused = wechat.copy(isFocused = true, isActive = true)
        val unreadablePrimary = VisibleWindowMeta(pkg = "", windowId = 23, isFocused = true, isActive = true, rootReadable = false)
        val fadingSysSole = VisibleWindowMeta(pkg = "", windowId = 27, isFocused = true, isActive = true, rootReadable = false)

        fun startWithSystemPickerAndPrimaryDeferral(baseMs: Long): WeChatGuardEngine {
            val g = WeChatGuardEngine(
                WeChatIsolationConfig(
                    boundWechatId = "wxid_cs_primary",
                    subscriptionId = "sub_c2",
                    bindingVersion = 4,
                    managedProfileActive = true,
                )
            )
            g.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
            g.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "林女士", nowMs = baseMs)
            val me = g.stepContactVerificationFromOcr(
                listOf(
                    OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 220, 720, 270)),
                    OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
                ),
                returning.copy(nowMs = baseMs + 100L),
                true,
            )
            assertEquals("need_private_chat", me.step)
            g.beginOcrConsentSuspension(23, baseMs + 500L)
            assertTrue(g.confirmAndNoteOcrConsentActivityWindow(24, nowMs = baseMs + 600L))
            g.onForegroundOrWindowChanged(picker.pkg, "MediaProjectionPermissionActivity", 26, baseMs + 700L)
            g.onForegroundOrWindowChanged(picker.pkg, picker.activity, 27, baseMs + 800L)
            // Phase 1: expected primary transiently unreadable at baseMs + 1_000
            val d1 = g.onWindowObservation(returning.copy(nowMs = baseMs + 1_000L, visibleWindows = listOf(unreadablePrimary)))
            assertEquals("OCR_CONSENT_SUSPENDED", d1.errorCode)
            return g
        }

        // 1) Concurrent callback race: +500 sample starts -> +501 readable a11y callback arrives -> +502 sample completes -> MUST NOT misclassify CLOCK_ROLLBACK
        val gConcurrent = startWithSystemPickerAndPrimaryDeferral(10_000L)
        val preToken = gConcurrent.captureOcrPreSampleContext()
        gConcurrent.onWindowObservation(returning.copy(nowMs = 11_501L, visibleWindows = listOf(wechatFocused)))
        val resConc = gConcurrent.confirmTransientPrimaryWechatReadableIfMatching(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            visibleWindows = listOf(wechatFocused),
            sampleStartedAtMs = 11_500L,
            nowMs = 11_502L,
            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
            preSampleContext = preToken,
        )
        assertTrue(resConc.ok)
        assertTrue(gConcurrent.hasActiveOcrConsentSuspension(12_800L))
        assertFalse(gConcurrent.isOcrPrimaryVerified())
        assertTrue(gConcurrent.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 12_900L, visibleWindows = listOf(wechatFocused)))
        assertTrue(gConcurrent.isOcrPrimaryVerified())

        // 2) Negative concurrency / real rollback cases with preSampleContext
        // 2a) End before latest observation (+500 start, +501 callback, +500 end) -> CLOCK_ROLLBACK
        val gEndBeforeCb = startWithSystemPickerAndPrimaryDeferral(20_000L)
        val tokEndBeforeCb = gEndBeforeCb.captureOcrPreSampleContext()
        gEndBeforeCb.onWindowObservation(returning.copy(nowMs = 21_501L, visibleWindows = listOf(wechatFocused)))
        val resEndBeforeCb = gEndBeforeCb.confirmTransientPrimaryWechatReadableIfMatching(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            visibleWindows = listOf(wechatFocused),
            sampleStartedAtMs = 21_500L,
            nowMs = 21_500L,
            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
            preSampleContext = tokEndBeforeCb,
        )
        assertFalse(resEndBeforeCb.ok)
        assertEquals("CLOCK_ROLLBACK", resEndBeforeCb.errorCode)

        // 2b) Stale sample taken BEFORE new consent session MUST NOT overwrite or clear the new session
        val gNewSession = startWithSystemPickerAndPrimaryDeferral(30_000L)
        val staleTok = gNewSession.captureOcrPreSampleContext()
        assertTrue(gNewSession.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 31_400L, visibleWindows = listOf(wechatFocused)))
        gNewSession.beginOcrConsentSuspension(23, 31_500L)
        assertTrue(gNewSession.confirmAndNoteOcrConsentActivityWindow(28, nowMs = 31_550L))
        val resStaleSession = gNewSession.confirmTransientPrimaryWechatReadableIfMatching(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            visibleWindows = listOf(wechatFocused),
            sampleStartedAtMs = 31_200L,
            nowMs = 31_600L,
            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
            preSampleContext = staleTok,
        )
        assertFalse(resStaleSession.ok)
        assertEquals("OCR_CONSENT_MISMATCH", resStaleSession.errorCode)
        // Newer session MUST remain alive & restorable!
        assertTrue(gNewSession.hasActiveOcrConsentSuspension(31_650L))
        assertTrue(gNewSession.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 31_700L, visibleWindows = listOf(wechatFocused)))

        // 2c) Stale sample started BEFORE a new unreadable interval MUST NOT clear the new unreadable timer
        val gNewUnreadable = startWithSystemPickerAndPrimaryDeferral(40_000L)
        gNewUnreadable.confirmTransientPrimaryWechatReadableIfMatching(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            visibleWindows = listOf(wechatFocused),
            sampleStartedAtMs = 41_200L,
            nowMs = 41_210L,
            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
        )
        val tokBeforeNewInterval = gNewUnreadable.captureOcrPreSampleContext()
        // New unreadable interval starts at 41_300L
        gNewUnreadable.onWindowObservation(picker.copy(windowId = 27, nowMs = 41_300L, visibleWindows = listOf(fadingSysSole)))
        val resStaleInterval = gNewUnreadable.confirmTransientPrimaryWechatReadableIfMatching(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            visibleWindows = listOf(wechatFocused),
            sampleStartedAtMs = 41_250L,
            nowMs = 41_350L,
            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE,
            preSampleContext = tokBeforeNewInterval,
        )
        assertFalse(resStaleInterval.ok)
        // New interval timer at 41_300L MUST remain intact (active within 1500ms, expires >1500ms)
        assertTrue(gNewUnreadable.hasActiveOcrConsentSuspension(42_500L))
        assertFalse(gNewUnreadable.hasActiveOcrConsentSuspension(42_850L))

        // 3) Same consent session, second transition: Phase 1 EXPECTED_PRIMARY cleared -> Phase 2 CONFIRMED_SYSTEM fade (+202ms, +1500ms succeed; +1501ms reject)
        for (fadeRecoveryOffsetMs in listOf(202L, 1_500L)) {
            val gFade = startWithSystemPickerAndPrimaryDeferral(50_000L)
            val pre1 = gFade.captureOcrPreSampleContext()
            assertTrue(
                gFade.confirmTransientPrimaryWechatReadableIfMatching(
                    pkg = WECHAT_PACKAGE,
                    windowTitle = "微信",
                    windowId = 23,
                    visibleWindows = listOf(wechatFocused),
                    sampleStartedAtMs = 51_200L,
                    nowMs = 51_210L,
                    triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                    preSampleContext = pre1,
                ).ok
            )
            // Phase 2: closing confirmed system picker(27) passively fades out alone at 51_500L
            val tFadeStart = 51_500L
            val fadeDec = gFade.onWindowObservation(
                picker.copy(windowId = 27, nowMs = tFadeStart, visibleWindows = listOf(fadingSysSole))
            )
            assertEquals("OCR_CONSENT_SUSPENDED", fadeDec.errorCode)
            val diagDuringFade = gFade.formatLiveGuardAttributionDiagnostic(debugEnabled = true)
            assertTrue("expected CONFIRMED_SYSTEM during 2nd interval, got $diagDuringFade", diagDuringFade.contains("trans_origin=CONFIRMED_SYSTEM"))
            assertTrue(diagDuringFade.contains("first_read_bucket=WITHIN_500MS"))
            assertTrue(diagDuringFade.contains("first_read_trigger=BEFORE_CAPTURE"))

            // Recover at +202ms or exact +1500ms -> keeps suspended and succeeds restore even >1500ms later!
            val pre2 = gFade.captureOcrPreSampleContext()
            val confirm2 = gFade.confirmTransientPrimaryWechatReadableIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = 23,
                visibleWindows = listOf(wechatFocused),
                sampleStartedAtMs = tFadeStart + fadeRecoveryOffsetMs - 5L,
                nowMs = tFadeStart + fadeRecoveryOffsetMs,
                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE,
                preSampleContext = pre2,
            )
            assertTrue("failed offset=$fadeRecoveryOffsetMs", confirm2.ok)
            assertTrue(gFade.hasActiveOcrConsentSuspension(tFadeStart + fadeRecoveryOffsetMs + 500L))
            assertFalse(gFade.isOcrPrimaryVerified())
            assertTrue(gFade.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = tFadeStart + fadeRecoveryOffsetMs + 600L, visibleWindows = listOf(wechatFocused)))
            assertTrue(gFade.isOcrPrimaryVerified())
        }

        // Phase 2 +1501ms MUST reject with TIMEOUT / UNREADABLE_OVERLAY / CONFIRMED_SYSTEM while preserving first readable timing diag!
        val gFadeLate = startWithSystemPickerAndPrimaryDeferral(60_000L)
        assertTrue(
            gFadeLate.confirmTransientPrimaryWechatReadableIfMatching(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = 23,
                visibleWindows = listOf(wechatFocused),
                sampleStartedAtMs = 61_200L,
                nowMs = 61_210L,
                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
            ).ok
        )
        val tLateStart = 61_500L
        gFadeLate.onWindowObservation(picker.copy(windowId = 27, nowMs = tLateStart, visibleWindows = listOf(fadingSysSole)))
        assertFalse(gFadeLate.hasActiveOcrConsentSuspension(tLateStart + 1_501L))
        val lateDiag = gFadeLate.formatLiveGuardAttributionDiagnostic(debugEnabled = true)
        assertTrue(lateDiag, lateDiag.contains("timing=TIMEOUT"))
        assertTrue(lateDiag, lateDiag.contains("first_fail=UNREADABLE_OVERLAY"))
        assertTrue(lateDiag, lateDiag.contains("trans_origin=CONFIRMED_SYSTEM"))
        assertTrue(lateDiag, lateDiag.contains("first_read_bucket=WITHIN_500MS"))
        assertTrue(lateDiag, lateDiag.contains("first_read_trigger=BEFORE_CAPTURE"))
    }

    @Test
    fun testBoundedLiveMetadataProbeRecoversTransientExpectedPrimaryWithoutRecoveryCallbackAndEmitsLiveTiming() {
        val wechatFocused = VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            isFocused = true,
            isActive = true,
            osWindowUserMatchPrimary = true,
            rootReadable = true,
        )
        val unreadablePrimary = VisibleWindowMeta(
            pkg = "",
            windowTitle = "",
            windowId = 23,
            isFocused = true,
            isActive = true,
            rootReadable = false,
        )
        val customerSess = VerifiedContactSession(
            verificationId = "vfy_cust_live_1",
            role = ContactVerificationRole.CUSTOMER,
            displayTitle = "林女士",
            stableContactId = "wxid_cust_live_1",
            primaryWechatId = "wxid_cs_primary",
            windowId = 23,
            sourceProof = SOURCE_PROOF_OCR_CONTACT_PROFILE,
            verifiedAtMs = 10_500L,
            expiresAtMs = 310_500L,
            subscriptionId = "sub_live_probe",
            bindingVersion = 2,
            managedProfileActive = true,
            serverVerificationId = "srv_cust_live_1",
            serverVerifiedAtMs = 10_600L,
            serverExpiresAtMs = 310_600L,
        )

        fun prepareControllerVerifiedPrimary(baseMs: Long) {
            val engine = WeChatIsolationController.engine
            engine.updateConfig(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    boundWechatId = "wxid_cs_primary",
                    subscriptionId = "sub_live_probe",
                    bindingVersion = 2,
                    managedProfileActive = true,
                )
            )
            engine.resetAllVerificationForManagedChange()
            engine.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
            engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowTitle = "微信",
                    windowId = 23,
                    nowMs = baseMs,
                    visibleWindows = listOf(wechatFocused),
                )
            )
            assertTrue(engine.verifyPrimaryFromLocalOcr("wxid_cs_primary", windowId = 23, nowMs = baseMs).allowed)
            engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI",
                    windowTitle = "微信",
                    windowId = 23,
                    nowMs = baseMs + 50L,
                    visibleWindows = listOf(wechatFocused),
                )
            )
            assertTrue(engine.isOcrPrimaryVerified())
        }

        try {
            // Case A: live_baseline, transient EXPECTED_PRIMARY starts BEFORE consent RESULT_OK,
            // zero A11y recovery callbacks arrive, bounded settle probe observes sole focused readable primary WeChat cleanly.
            runBlocking {
                prepareControllerVerifiedPrimary(10_000L)
                val g = WeChatIsolationController.engine
                var now = 11_000L
                WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 23, nowMs = now, ocrMode = "live_baseline")
                assertTrue(WeChatIsolationController.confirmOcrConsentActivityWindow(windowId = 24, nowMs = now + 200L))
                g.onWindowObservation(
                    picker.copy(
                        windowId = 27,
                        nowMs = now + 400L,
                        visibleWindows = listOf(VisibleWindowMeta(pkg = "com.android.systemui", windowId = 27, isFocused = true, isActive = true)),
                    )
                )
                // SystemUI closed while primary WeChat root briefly became unreadable BEFORE RESULT_OK returned.
                now = 19_000L // ~8s later
                g.onWindowObservation(
                    WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = 23,
                        nowMs = now,
                        visibleWindows = listOf(unreadablePrimary),
                    )
                )
                now = 19_080L
                val consentSid = WeChatIsolationController.noteLiveOcrSystemConsentResult(
                    ocrMode = "live_baseline",
                    ownWindowId = 24,
                    nowMs = now,
                )
                assertTrue(consentSid > 0L)
                now = 19_120L
                assertTrue(
                    WeChatIsolationController.noteLiveOcrForegroundServiceEntered(
                        expectedConsentSessionId = consentSid,
                        ocrMode = "live_baseline",
                        nowMs = now,
                    )
                )

                var probeReads = 0
                val result = AgentForegroundService.runBoundedLiveTransientSettleAndCapture(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        probeReads++
                        if (probeReads == 1) {
                            now += 150L
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = false,
                                visibleWindows = listOf(unreadablePrimary),
                                errorCode = "WECHAT_SOURCE_UNKNOWN",
                            )
                        } else {
                            now += 180L
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true,
                                pkg = WECHAT_PACKAGE,
                                windowTitle = "微信",
                                windowId = 23,
                                visibleWindows = listOf(wechatFocused),
                                osWindowUserMatchPrimary = true,
                            )
                        }
                    },
                    clockMs = { now },
                    expectedConsentSessionId = consentSid,
                    ocrMode = "live_baseline",
                    settleSliceMs = listOf(1L, 1L, 1L),
                    captureWaitProbeDelaysMs = listOf(1L, 1L),
                ) { stopProbe ->
                    // Identity MUST still be suspended before capture/restore!
                    assertFalse(g.isOcrPrimaryVerified())
                    assertFalse(g.checkScreenshotAllowed(now).allowed)
                    now += 50L
                    AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                        controller = WeChatIsolationController,
                        preconditionProvider = {
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                                visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                            )
                        },
                        clockMs = { now },
                        triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                        timingSite = WeChatGuardEngine.LiveTimingSite.BEFORE_CAPTURE_1,
                        expectedWindowId = 23,
                    )
                    now += 20L
                    AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                        controller = WeChatIsolationController,
                        preconditionProvider = {
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                                visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                            )
                        },
                        clockMs = { now },
                        triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                        timingSite = WeChatGuardEngine.LiveTimingSite.BEFORE_CAPTURE_2,
                        expectedWindowId = 23,
                    )
                    stopProbe()
                    now += 2_000L // past 1500ms since 19_000L — must survive because bounded probe already cleared timer!
                    AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                        controller = WeChatIsolationController,
                        preconditionProvider = {
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                                visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                            )
                        },
                        clockMs = { now },
                        triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE,
                        timingSite = WeChatGuardEngine.LiveTimingSite.AFTER_CAPTURE,
                        expectedWindowId = 23,
                    )
                    "CAPTURED_OK"
                }
                assertEquals("CAPTURED_OK", result)
                // Bounded probe stopped right after 2nd check cleared the transient timer (did NOT keep probing!)
                assertEquals(2, probeReads)
                now += 30L
                AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                    controller = WeChatIsolationController,
                    preconditionProvider = {
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                            visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                        )
                    },
                    clockMs = { now },
                    triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.POST_CAPTURE_CHECK,
                    timingSite = WeChatGuardEngine.LiveTimingSite.POST_CAPTURE_CHECK,
                    expectedWindowId = 23,
                )
                assertTrue(g.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = now + 10L, visibleWindows = listOf(wechatFocused)))
                assertTrue(g.isOcrPrimaryVerified())

                val timingDiag = g.formatLiveTimingDiagnostic(debugEnabled = true)
                assertTrue(timingDiag, timingDiag.startsWith("LIVE_TIMING "))
                assertTrue(timingDiag, timingDiag.contains("mode=LIVE_BASELINE"))
                assertTrue(timingDiag, timingDiag.contains("transient_vs_result=BEFORE_RESULT"))
                assertTrue(timingDiag, timingDiag.contains("fgs_vs_result=WITHIN_500MS"))
                assertTrue(timingDiag, timingDiag.contains("fgs_vs_transient=WITHIN_500MS"))
                assertTrue(timingDiag, timingDiag.contains("probe_outcome=CLEARED_READABLE"))
                assertTrue(timingDiag, timingDiag.contains("pre1=WITHIN_500MS"))
                assertTrue(timingDiag, timingDiag.contains("pre2=WITHIN_1500MS"))
                assertTrue(timingDiag, timingDiag.contains("after=AFTER_1500MS"))
                assertTrue(timingDiag, timingDiag.contains("post=AFTER_1500MS"))
                assertTrue(timingDiag, timingDiag.contains("timeout_site=NONE"))
                assertTrue(timingDiag, timingDiag.contains("readable_proof=true"))
                assertTrue(timingDiag, timingDiag.contains("readable_site=LIVE_PROBE"))
                // Release strip & zero PII/IDs
                assertEquals("", g.formatLiveTimingDiagnostic(debugEnabled = false))
                for (secret in listOf("23", "24", "27", "19000", "wxid", "sub_live", "微信")) {
                    assertFalse("leaked $secret in $timingDiag", timingDiag.contains(secret))
                }
            }

            // Case B: live_increment, transient starts AFTER RESULT_OK, fallback prechecks see empty visibleWindows,
            // bounded companion probe during capture recovers transient BEFORE 1500ms expires!
            runBlocking {
                prepareControllerVerifiedPrimary(30_000L)
                val g = WeChatIsolationController.engine
                WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 23, nowMs = 31_000L, ocrMode = "live_increment")
                assertTrue(WeChatIsolationController.confirmOcrConsentActivityWindow(windowId = 24, nowMs = 31_100L))
                val consentSid = WeChatIsolationController.noteLiveOcrSystemConsentResult(
                    ocrMode = "live_increment",
                    ownWindowId = 24,
                    nowMs = 32_000L,
                )
                assertTrue(consentSid > 0L)
                assertTrue(
                    WeChatIsolationController.noteLiveOcrForegroundServiceEntered(
                        expectedConsentSessionId = consentSid,
                        ocrMode = "live_increment",
                        nowMs = 32_040L,
                    )
                )
                // Transient unreadable starts AFTER consent result returned (32_200L > 32_000L)
                g.onWindowObservation(
                    WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = 23,
                        nowMs = 32_200L,
                        visibleWindows = listOf(unreadablePrimary),
                    )
                )
                var stepCount = 0
                var now = 32_250L
                val out = AgentForegroundService.runBoundedLiveTransientSettleAndCapture(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        stepCount++
                        now += 200L
                        if (stepCount <= 2) {
                            // Still falling back with empty visibleWindows
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23, visibleWindows = emptyList(),
                            )
                        } else {
                            // Companion probe during capture sees focused sole readable primary!
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                                visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                            )
                        }
                    },
                    clockMs = { now },
                    expectedConsentSessionId = consentSid,
                    ocrMode = "live_increment",
                    settleSliceMs = listOf(1L),
                    captureWaitProbeDelaysMs = listOf(10L, 10L),
                ) { stopProbe ->
                    now += 100L
                    AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                        controller = WeChatIsolationController,
                        preconditionProvider = {
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23, visibleWindows = emptyList(),
                            )
                        },
                        clockMs = { now },
                        triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                        timingSite = WeChatGuardEngine.LiveTimingSite.BEFORE_CAPTURE_1,
                        expectedWindowId = 23,
                    )
                    // Simulate capture waiting while companion probe recovers within 1500ms
                    delay(80L)
                    stopProbe()
                    now += 1_200L // past 1500ms after 32_200L — succeeds because companion probe cleared it!
                    "INC_OK"
                }
                assertEquals("INC_OK", out)
                assertTrue(g.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = now + 20L, visibleWindows = listOf(wechatFocused)))
                assertEquals(customerSess.role, ContactVerificationRole.CUSTOMER)
                val timingDiag = g.formatLiveTimingDiagnostic(debugEnabled = true)
                assertTrue(timingDiag, timingDiag.contains("mode=LIVE_INCREMENT"))
                assertTrue(timingDiag, timingDiag.contains("transient_vs_result=AFTER_RESULT"))
                assertTrue(timingDiag, timingDiag.contains("probe_outcome=CLEARED_READABLE"))
                assertTrue(timingDiag, timingDiag.contains("readable_proof=true"))
                assertTrue(timingDiag, timingDiag.contains("readable_site=LIVE_PROBE"))
                assertTrue(timingDiag, timingDiag.contains("timeout_site=NONE"))
            }
        } finally {
            WeChatIsolationController.engine.updateConfig(WeChatIsolationConfig())
            WeChatIsolationController.engine.resetAllVerificationForManagedChange()
        }
    }

    @Test
    fun testBoundedLiveMetadataProbeStrictlyEnforcesNegativeAndOldCallbackBoundaries() {
        val wechatFocused = VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            isFocused = true,
            isActive = true,
            osWindowUserMatchPrimary = true,
            rootReadable = true,
        )
        val wechatUnfocused = wechatFocused.copy(isFocused = false)
        val unreadablePrimary = VisibleWindowMeta(pkg = "", windowId = 23, isFocused = true, rootReadable = false)

        fun setupTransientLive(
            baseMs: Long,
            confirmResult: Boolean = true,
            mode: String = "live_baseline",
        ): Long {
            val engine = WeChatIsolationController.engine
            engine.updateConfig(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    boundWechatId = "wxid_cs_primary",
                    subscriptionId = "sub_neg",
                    bindingVersion = 3,
                    managedProfileActive = true,
                )
            )
            engine.resetAllVerificationForManagedChange()
            engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowTitle = "微信",
                    windowId = 23,
                    nowMs = baseMs,
                    visibleWindows = listOf(wechatFocused),
                )
            )
            assertTrue(engine.verifyPrimaryFromLocalOcr("wxid_cs_primary", windowId = 23, nowMs = baseMs).allowed)
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 23, nowMs = baseMs + 100L, ocrMode = mode)
            assertTrue(WeChatIsolationController.confirmOcrConsentActivityWindow(windowId = 24, nowMs = baseMs + 200L))
            engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    windowTitle = "微信",
                    windowId = 23,
                    nowMs = baseMs + 500L,
                    visibleWindows = listOf(unreadablePrimary),
                )
            )
            return if (confirmResult) {
                WeChatIsolationController.noteLiveOcrSystemConsentResult(
                    ocrMode = mode,
                    ownWindowId = 24,
                    nowMs = baseMs + 550L,
                )
            } else {
                -1L
            }
        }

        try {
            // 1. Unconfirmed system consent -> probe does NOT activate; original behavior preserved!
            setupTransientLive(10_000L, confirmResult = false)
            var preCallsUnconfirmed = 0
            val unconfirmedStep = AgentForegroundService.probeLiveTransientPrimaryMetadataOnce(
                controller = WeChatIsolationController,
                isUnlocked = { true },
                preconditionProvider = {
                    preCallsUnconfirmed++
                    AgentAccessibilityService.OcrWindowPrecondition(
                        ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23, visibleWindows = listOf(wechatFocused),
                    )
                },
                clockMs = { 10_600L },
                ocrMode = "live_baseline",
            )
            assertFalse(unconfirmedStep.eligible)
            assertEquals(0, preCallsUnconfirmed)

            // 2. Non-live mode (verify_step / chat) -> never uses live bounded probe!
            val sidVerify = setupTransientLive(20_000L, confirmResult = true, mode = "live_baseline")
            val nonLiveStep = AgentForegroundService.probeLiveTransientPrimaryMetadataOnce(
                controller = WeChatIsolationController,
                isUnlocked = { true },
                preconditionProvider = { error("must not probe non-live mode") },
                clockMs = { 20_600L },
                expectedConsentSessionId = sidVerify,
                ocrMode = "verify_step",
            )
            assertFalse(nonLiveStep.eligible)

            // 3. Unfocused primary WeChat (isFocused=false) MUST NOT clear transient timer -> expires at +1501ms
            val sidUnfocused = setupTransientLive(30_000L)
            val unfocusedStep = AgentForegroundService.probeLiveTransientPrimaryMetadataOnce(
                controller = WeChatIsolationController,
                isUnlocked = { true },
                preconditionProvider = {
                    AgentAccessibilityService.OcrWindowPrecondition(
                        ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                        visibleWindows = listOf(wechatUnfocused), osWindowUserMatchPrimary = true,
                    )
                },
                clockMs = { 30_700L },
                expectedConsentSessionId = sidUnfocused,
                ocrMode = "live_baseline",
            )
            assertTrue(unfocusedStep.ok)
            assertFalse(unfocusedStep.clearedTransientTimer)
            assertTrue(unfocusedStep.shouldContinue)
            assertTrue(WeChatIsolationController.engine.formatLiveTimingDiagnostic(debugEnabled = true).contains("probe_outcome=UNFOCUSED"))
            val unfocusedExpired = AgentForegroundService.probeLiveTransientPrimaryMetadataOnce(
                controller = WeChatIsolationController,
                isUnlocked = { true },
                preconditionProvider = {
                    AgentAccessibilityService.OcrWindowPrecondition(
                        ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                        visibleWindows = listOf(wechatUnfocused), osWindowUserMatchPrimary = true,
                    )
                },
                clockMs = { 32_001L }, // > 30_500L + 1500L
                expectedConsentSessionId = sidUnfocused,
                ocrMode = "live_baseline",
            )
            assertFalse(unfocusedExpired.ok)
            assertEquals("OCR_CONSENT_TIMEOUT", unfocusedExpired.errorCode)
            val timeoutTiming = WeChatIsolationController.engine.formatLiveTimingDiagnostic(debugEnabled = true)
            assertTrue(timeoutTiming, timeoutTiming.contains("timeout_site=LIVE_PROBE"))
            assertTrue(timeoutTiming, timeoutTiming.contains("readable_proof=false"))

            // 4. Negative rejections: extra occlusion, clone window, wrong app, changed window ID, locked screen, clock rollback
            val rejectCases = listOf(
                Triple("overlay", true, AgentAccessibilityService.OcrWindowPrecondition(
                    ok = false, visibleWindows = listOf(wechatFocused, VisibleWindowMeta(pkg = "com.android.systemui", windowId = 88, rootReadable = true)),
                    errorCode = "WECHAT_SOURCE_UNKNOWN",
                )) to "WECHAT_SOURCE_UNKNOWN",
                Triple("clone", true, AgentAccessibilityService.OcrWindowPrecondition(
                    ok = false, visibleWindows = listOf(wechatFocused.copy(osWindowUserMatchPrimary = false)),
                    errorCode = "CLONE_WINDOW_FORBIDDEN",
                )) to "CLONE_WINDOW_FORBIDDEN",
                Triple("other_app", true, AgentAccessibilityService.OcrWindowPrecondition(
                    ok = false,
                    visibleWindows = listOf(VisibleWindowMeta(pkg = "com.android.settings", windowId = 90, isFocused = true, rootReadable = true)),
                    errorCode = "NOT_IN_WECHAT",
                )) to "WECHAT_SOURCE_UNKNOWN",
                Triple("changed_win", true, AgentAccessibilityService.OcrWindowPrecondition(
                    ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 99,
                    visibleWindows = listOf(wechatFocused.copy(windowId = 99)), osWindowUserMatchPrimary = true,
                )) to "WECHAT_SOURCE_UNKNOWN",
                Triple("locked", false, AgentAccessibilityService.OcrWindowPrecondition(ok = true)) to "SCREEN_LOCKED",
            )
            rejectCases.forEachIndexed { idx, (triple, expectedErr) ->
                val (_, unlockedFlag, pre) = triple
                val base = 40_000L + idx * 5_000L
                val sid = setupTransientLive(base)
                val step = AgentForegroundService.probeLiveTransientPrimaryMetadataOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { unlockedFlag },
                    preconditionProvider = { pre },
                    clockMs = { base + 700L },
                    expectedConsentSessionId = sid,
                    ocrMode = "live_baseline",
                )
                assertFalse(triple.first, step.ok)
                assertEquals(triple.first, expectedErr, step.errorCode)
                assertFalse(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(base + 800L))
            }

            // Clock rollback strictly rejected
            val sidRb = setupTransientLive(70_000L)
            val rbStep = AgentForegroundService.probeLiveTransientPrimaryMetadataOnce(
                controller = WeChatIsolationController,
                isUnlocked = { true },
                preconditionProvider = {
                    AgentAccessibilityService.OcrWindowPrecondition(
                        ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                        visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                    )
                },
                clockMs = { 70_400L }, // earlier than transient start 70_500L!
                expectedConsentSessionId = sidRb,
                ocrMode = "live_baseline",
            )
            assertFalse(rbStep.ok)
            assertEquals("CLOCK_ROLLBACK", rbStep.errorCode)

            // 5. Stale old callback MUST NEVER cancel or corrupt a newer round!
            val oldSid = setupTransientLive(80_000L)
            WeChatIsolationController.cancelOcrConsentSuspension()
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 23, nowMs = 81_000L, ocrMode = "live_baseline")
            assertTrue(WeChatIsolationController.confirmOcrConsentActivityWindow(windowId = 25, nowMs = 81_050L))
            val newSid = WeChatIsolationController.noteLiveOcrSystemConsentResult(
                ocrMode = "live_baseline",
                ownWindowId = 25,
                nowMs = 81_100L,
            )
            assertTrue(newSid > oldSid)
            assertTrue(WeChatIsolationController.engine.isOcrConsentSupersededBySessionId(oldSid))
            assertFalse(
                WeChatIsolationController.noteLiveOcrForegroundServiceEntered(
                    expectedConsentSessionId = oldSid,
                    ocrMode = "live_baseline",
                    nowMs = 81_120L,
                )
            )
            val staleStep = AgentForegroundService.probeLiveTransientPrimaryMetadataOnce(
                controller = WeChatIsolationController,
                isUnlocked = { true },
                preconditionProvider = { error("must not run probe for superseded old session") },
                clockMs = { 81_150L },
                expectedConsentSessionId = oldSid,
                ocrMode = "live_baseline",
            )
            assertFalse(staleStep.eligible)
            // Newer round remains healthy & restorable!
            assertTrue(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(81_200L))
            assertTrue(WeChatIsolationController.engine.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 81_250L, visibleWindows = listOf(wechatFocused)))

            // 6. Wildcard session IDs (-1L and 0L) MUST NEVER probe, clear transient timer, or start capture
            for (badSid in listOf(-1L, 0L)) {
                val base = 90_000L + if (badSid == 0L) 2_000L else 0L
                val realSid = setupTransientLive(base, confirmResult = true, mode = "live_baseline")
                assertTrue(realSid > 0L)
                var wildcardProbeCalls = 0
                var wildcardCaptureStarted = false
                assertFalse(
                    WeChatIsolationController.noteLiveOcrForegroundServiceEntered(
                        expectedConsentSessionId = badSid,
                        ocrMode = "live_baseline",
                        nowMs = base + 560L,
                    )
                )
                val probeRes = AgentForegroundService.probeLiveTransientPrimaryMetadataOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        wildcardProbeCalls++
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                            visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                        )
                    },
                    clockMs = { base + 600L },
                    expectedConsentSessionId = badSid,
                    ocrMode = "live_baseline",
                )
                assertFalse("wildcard sid=$badSid must be ineligible", probeRes.eligible)
                assertEquals(0, wildcardProbeCalls)
                var threwMismatch = false
                try {
                    runBlocking {
                        AgentForegroundService.runBoundedLiveTransientSettleAndCapture(
                            controller = WeChatIsolationController,
                            isUnlocked = { true },
                            preconditionProvider = {
                                wildcardProbeCalls++
                                AgentAccessibilityService.OcrWindowPrecondition(
                                    ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                                    visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                                )
                            },
                            clockMs = { base + 610L },
                            expectedConsentSessionId = badSid,
                            ocrMode = "live_baseline",
                            settleSliceMs = listOf(1L, 1L, 1L),
                            captureWaitProbeDelaysMs = listOf(1L),
                        ) {
                            wildcardCaptureStarted = true
                            "BAD"
                        }
                    }
                } catch (e: IllegalStateException) {
                    threwMismatch = e.message?.startsWith("OCR_CONSENT_MISMATCH") == true
                }
                assertTrue("wildcard sid=$badSid must reject before capture", threwMismatch)
                assertFalse("wildcard sid=$badSid must not invoke captureBlock", wildcardCaptureStarted)
                assertEquals(0, wildcardProbeCalls)
                // Real session transient timer MUST remain untouched (still expires past 1500ms if unrecovered)
                assertTrue(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(base + 1_900L))
                assertFalse(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(base + 2_050L))
            }

            // 7. Mid-settle replacement (even after slice 1 cleared transient) MUST abort old task without running captureBlock or disturbing newer session
            run {
                var captureStartedOld = false
                var replacedDuringSettle = false
                var threwMidSettle = false
                val sidOld2 = setupTransientLive(105_000L, confirmResult = true, mode = "live_baseline")
                var newSidCreated = -1L
                var sliceProbeCount = 0
                try {
                    runBlocking {
                        AgentForegroundService.runBoundedLiveTransientSettleAndCapture(
                            controller = WeChatIsolationController,
                            isUnlocked = { true },
                            preconditionProvider = {
                                sliceProbeCount++
                                // Slice 1 clears transient timer; then immediately simulate newer session replacing old round mid-settle
                                val res = AgentAccessibilityService.OcrWindowPrecondition(
                                    ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                                    visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                                )
                                replacedDuringSettle = true
                                WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 23, nowMs = 105_700L, ocrMode = "live_baseline")
                                assertTrue(WeChatIsolationController.confirmOcrConsentActivityWindow(windowId = 25, nowMs = 105_720L))
                                newSidCreated = WeChatIsolationController.noteLiveOcrSystemConsentResult(
                                    ocrMode = "live_baseline",
                                    ownWindowId = 25,
                                    nowMs = 105_750L,
                                )
                                res
                            },
                            clockMs = { 105_650L },
                            expectedConsentSessionId = sidOld2,
                            ocrMode = "live_baseline",
                            settleSliceMs = listOf(5L, 5L),
                        ) {
                            captureStartedOld = true
                            "SHOULD_NOT_CAPTURE"
                        }
                    }
                } catch (e: IllegalStateException) {
                    threwMidSettle = e.message?.startsWith("OCR_CONSENT_MISMATCH") == true
                }
                assertTrue(replacedDuringSettle)
                assertTrue(newSidCreated > sidOld2)
                assertTrue("replaced mid-settle must abort", threwMidSettle)
                assertFalse("replaced old task must NOT start captureBlock", captureStartedOld)
                assertEquals(1, sliceProbeCount)
                assertTrue(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(105_800L))
                assertTrue(WeChatIsolationController.engine.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 105_850L, visibleWindows = listOf(wechatFocused)))
                assertTrue(WeChatIsolationController.engine.formatLiveTimingDiagnostic(debugEnabled = true).contains("mode=LIVE_BASELINE"))
            }

            // 8. Wrong mode consent result ("live_increment" when started as "live_baseline") MUST return -1L, keep unconfirmed, and preserve original round
            run {
                val g = WeChatIsolationController.engine
                val unconfSidCheck = setupTransientLive(110_000L, confirmResult = false, mode = "live_baseline")
                assertEquals(-1L, unconfSidCheck)
                val wrongModeSid = WeChatIsolationController.noteLiveOcrSystemConsentResult(
                    ocrMode = "live_increment",
                    ownWindowId = 24,
                    nowMs = 110_550L,
                )
                assertEquals(-1L, wrongModeSid)
                // Must still be UNCONFIRMED -> probe ineligible
                assertFalse(
                    AgentForegroundService.probeLiveTransientPrimaryMetadataOnce(
                        controller = WeChatIsolationController,
                        isUnlocked = { true },
                        preconditionProvider = { error("unconfirmed after wrong mode must not probe") },
                        clockMs = { 110_600L },
                        expectedConsentSessionId = 1L,
                        ocrMode = "live_increment",
                    ).eligible
                )
                assertTrue(g.formatLiveTimingDiagnostic(debugEnabled = true).contains("mode=LIVE_BASELINE"))
                // Original live_baseline confirmation STILL succeeds cleanly!
                val validSid = WeChatIsolationController.noteLiveOcrSystemConsentResult(
                    ocrMode = "live_baseline",
                    ownWindowId = 24,
                    nowMs = 110_620L,
                )
                assertTrue(validSid > 0L)
                val okStep = AgentForegroundService.probeLiveTransientPrimaryMetadataOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                            visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                        )
                    },
                    clockMs = { 110_650L },
                    expectedConsentSessionId = validSid,
                    ocrMode = "live_baseline",
                )
                assertTrue(okStep.ok)
                assertTrue(okStep.clearedTransientTimer)
            }

            // 9. Stale preSampleContext + deviceUnlocked=false MUST check ownership FIRST and NEVER discard newer round!
            run {
                val g = WeChatIsolationController.engine
                val oldSid = setupTransientLive(120_000L, confirmResult = true, mode = "live_baseline")
                val oldPreCtx = g.captureOcrPreSampleContext()
                assertTrue(oldPreCtx.hadActiveSnapshot)
                assertEquals(oldSid, oldPreCtx.consentSessionId)

                // Replace with a newer live_baseline session
                WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 23, nowMs = 121_000L, ocrMode = "live_baseline")
                assertTrue(WeChatIsolationController.confirmOcrConsentActivityWindow(windowId = 25, nowMs = 121_050L))
                val newSid = WeChatIsolationController.noteLiveOcrSystemConsentResult(
                    ocrMode = "live_baseline",
                    ownWindowId = 25,
                    nowMs = 121_100L,
                )
                assertTrue(newSid > oldSid)

                // Late lock sample from OLD round arrives -> MUST ignore without discarding new round!
                val staleLockRes = g.confirmTransientPrimaryWechatReadableIfMatching(
                    pkg = "",
                    windowTitle = "",
                    windowId = -1,
                    sampleStartedAtMs = 120_600L,
                    nowMs = 121_150L,
                    triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                    preSampleContext = oldPreCtx,
                    expectedConsentSessionId = oldSid,
                    deviceUnlocked = false,
                )
                assertFalse(staleLockRes.ok)
                assertEquals("OCR_CONSENT_MISMATCH", staleLockRes.errorCode)
                assertTrue("new session must survive stale lock", g.hasActiveOcrConsentSuspension(121_200L))
                val diagAfterStale = g.formatLiveTimingDiagnostic(debugEnabled = true)
                assertTrue(diagAfterStale, diagAfterStale.contains("mode=LIVE_BASELINE"))
                assertTrue(diagAfterStale, diagAfterStale.contains("timeout_site=NONE"))

                // Also verify evaluateAndConfirmOcrWindowPrecondition with old sid + locked MUST NOT discard new round
                var preCondThrew = ""
                try {
                    AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                        controller = WeChatIsolationController,
                        preconditionProvider = { error("must fail ownership/lock without probing") },
                        isUnlocked = { false },
                        clockMs = { 121_210L },
                        triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.POST_CAPTURE_CHECK,
                        expectedWindowId = 23,
                        expectedConsentSessionId = oldSid,
                        expectedOcrMode = "live_baseline",
                    )
                } catch (e: IllegalStateException) {
                    preCondThrew = e.message.orEmpty()
                }
                assertTrue(preCondThrew.startsWith("OCR_CONSENT_MISMATCH"))
                assertTrue("new session must still survive stale precondition lock", g.hasActiveOcrConsentSuspension(121_220L))

                // Current round's own real lock DOES terminate current round with SCREEN_LOCKED
                val curPreCtx = g.captureOcrPreSampleContext()
                val curLockRes = g.confirmTransientPrimaryWechatReadableIfMatching(
                    pkg = "",
                    windowTitle = "",
                    windowId = -1,
                    sampleStartedAtMs = 121_230L,
                    nowMs = 121_240L,
                    triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                    preSampleContext = curPreCtx,
                    expectedConsentSessionId = newSid,
                    deviceUnlocked = false,
                )
                assertFalse(curLockRes.ok)
                assertEquals("SCREEN_LOCKED", curLockRes.errorCode)
                assertFalse(g.hasActiveOcrConsentSuspension(121_250L))
            }
        } finally {
            WeChatIsolationController.engine.updateConfig(WeChatIsolationConfig())
            WeChatIsolationController.engine.resetAllVerificationForManagedChange()
        }
    }

    @Test
    fun testConfirmedSystemOriginSkipsEarlyProbeAndHandlesTwoPhaseOriginSwitches() {
        val wechatFocused = VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            isFocused = true,
            isActive = true,
            osWindowUserMatchPrimary = true,
            rootReadable = true,
        )
        val unreadablePrimary = VisibleWindowMeta(
            pkg = "",
            windowTitle = "",
            windowId = 23,
            isFocused = true,
            isActive = true,
            rootReadable = false,
        )
        val fadingConfirmedSys = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowId = 27,
            isFocused = true,
            isActive = true,
            rootReadable = false,
        )
        val unregisteredOverlay = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowId = 88,
            rootReadable = false,
        )

        fun prepareConfirmedSystemTransient(baseMs: Long): Long {
            val g = WeChatIsolationController.engine
            g.updateConfig(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    boundWechatId = "wxid_cs_primary",
                    subscriptionId = "sub_sys_fade",
                    bindingVersion = 4,
                    managedProfileActive = true,
                )
            )
            g.resetAllVerificationForManagedChange()
            g.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
            g.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowTitle = "微信",
                    windowId = 23,
                    nowMs = baseMs,
                    visibleWindows = listOf(wechatFocused),
                )
            )
            assertTrue(g.verifyPrimaryFromLocalOcr("wxid_cs_primary", windowId = 23, nowMs = baseMs).allowed)
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 23, nowMs = baseMs + 100L, ocrMode = "live_baseline")
            assertTrue(WeChatIsolationController.confirmOcrConsentActivityWindow(windowId = 24, nowMs = baseMs + 200L))
            // Register system picker window 27 into confirmedProjectionWindowIds
            g.onForegroundOrWindowChanged(picker.pkg, picker.activity, 27, baseMs + 300L)
            // Passive CONFIRMED_SYSTEM fade while SystemUI 27 closes
            val dec = g.onWindowObservation(
                picker.copy(
                    windowId = 27,
                    nowMs = baseMs + 400L,
                    visibleWindows = listOf(fadingConfirmedSys),
                )
            )
            assertEquals("OCR_CONSENT_SUSPENDED", dec.errorCode)
            val sid = WeChatIsolationController.noteLiveOcrSystemConsentResult(
                ocrMode = "live_baseline",
                ownWindowId = 24,
                nowMs = baseMs + 450L,
            )
            assertTrue(sid > 0L)
            assertTrue(
                WeChatIsolationController.noteLiveOcrForegroundServiceEntered(
                    expectedConsentSessionId = sid,
                    ocrMode = "live_baseline",
                    nowMs = baseMs + 480L,
                )
            )
            return sid
        }

        try {
            // 1. CONFIRMED_SYSTEM during settle wait MUST NOT probe early or cancel as OTHER_APP; recovers at BEFORE_CAPTURE!
            runBlocking {
                val sid = prepareConfirmedSystemTransient(10_000L)
                val g = WeChatIsolationController.engine
                var now = 10_500L
                val settleProbeCalls = AtomicInteger(0)
                assertFalse(
                    WeChatIsolationController.isLiveTransientMetadataProbeEligible(
                        expectedConsentSessionId = sid,
                        ocrMode = "live_baseline",
                    )
                )
                val out = AgentForegroundService.runBoundedLiveTransientSettleAndCapture(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        settleProbeCalls.incrementAndGet()
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = false,
                            pkg = "com.android.systemui",
                            windowId = 27,
                            visibleWindows = listOf(fadingConfirmedSys),
                            errorCode = "NOT_IN_WECHAT",
                        )
                    },
                    clockMs = { now },
                    expectedConsentSessionId = sid,
                    ocrMode = "live_baseline",
                    settleSliceMs = listOf(10L, 10L, 10L),
                    captureWaitProbeDelaysMs = listOf(5L),
                ) { stopProbe ->
                    assertEquals(0, settleProbeCalls.get())
                    assertTrue(g.hasActiveOcrConsentSuspension(now + 200L))
                    now = 10_950L // ~550ms settle completed; primary WeChat now back
                    AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                        controller = WeChatIsolationController,
                        preconditionProvider = {
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                                visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                            )
                        },
                        clockMs = { now },
                        triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                        timingSite = WeChatGuardEngine.LiveTimingSite.BEFORE_CAPTURE_1,
                        expectedWindowId = 23,
                        expectedConsentSessionId = sid,
                        expectedOcrMode = "live_baseline",
                    )
                    stopProbe()
                    now += 50L
                    AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                        controller = WeChatIsolationController,
                        preconditionProvider = {
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                                visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                            )
                        },
                        clockMs = { now },
                        triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE,
                        timingSite = WeChatGuardEngine.LiveTimingSite.AFTER_CAPTURE,
                        expectedWindowId = 23,
                        expectedConsentSessionId = sid,
                        expectedOcrMode = "live_baseline",
                    )
                    "SYS_SETTLED_OK"
                }
                assertEquals("SYS_SETTLED_OK", out)
                assertEquals(0, settleProbeCalls.get())
                assertTrue(g.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = now + 20L, visibleWindows = listOf(wechatFocused)))
                assertTrue(g.isOcrPrimaryVerified())
            }

            // 2. Unregistered overlay at BEFORE_CAPTURE (after CONFIRMED_SYSTEM 550ms wait) MUST still reject strictly!
            run {
                val sidUnreg = prepareConfirmedSystemTransient(20_000L)
                var threw = ""
                try {
                    runBlocking {
                        AgentForegroundService.runBoundedLiveTransientSettleAndCapture(
                            controller = WeChatIsolationController,
                            isUnlocked = { true },
                            preconditionProvider = { error("CONFIRMED_SYSTEM must not invoke settle probe") },
                            clockMs = { 20_500L },
                            expectedConsentSessionId = sidUnreg,
                            ocrMode = "live_baseline",
                            settleSliceMs = listOf(5L),
                        ) {
                            AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                                controller = WeChatIsolationController,
                                preconditionProvider = {
                                    AgentAccessibilityService.OcrWindowPrecondition(
                                        ok = false,
                                        visibleWindows = listOf(unregisteredOverlay),
                                        errorCode = "WECHAT_SOURCE_UNKNOWN",
                                    )
                                },
                                clockMs = { 20_950L },
                                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                                timingSite = WeChatGuardEngine.LiveTimingSite.BEFORE_CAPTURE_1,
                                expectedWindowId = 23,
                                expectedConsentSessionId = sidUnreg,
                                expectedOcrMode = "live_baseline",
                            )
                            "UNREACHABLE"
                        }
                    }
                } catch (e: IllegalStateException) {
                    threw = e.message.orEmpty()
                }
                assertTrue("unregistered overlay must reject: $threw", threw.startsWith("WECHAT_SOURCE_UNKNOWN"))
                assertFalse(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(20_960L))
            }

            // 3. Two-phase switch A: Phase 1 CONFIRMED_SYSTEM clears -> Phase 2 EXPECTED_PRIMARY becomes eligible and recovers!
            runBlocking(Dispatchers.Default) {
                val sidSwitchA = prepareConfirmedSystemTransient(30_000L)
                val g = WeChatIsolationController.engine
                var now = 30_500L
                val phase2ProbeReads = AtomicInteger(0)
                // Launch concurrent transition during settle window: CONFIRMED_SYSTEM clears -> EXPECTED_PRIMARY begins
                val switchJob = launch {
                    delay(15L)
                    g.confirmTransientPrimaryWechatReadableIfMatching(
                        pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                        visibleWindows = listOf(wechatFocused),
                        sampleStartedAtMs = 30_510L, nowMs = 30_520L,
                        triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                        expectedConsentSessionId = sidSwitchA,
                    )
                    g.onWindowObservation(
                        WindowObservationInput(
                            pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                            nowMs = 30_550L, visibleWindows = listOf(unreadablePrimary),
                        )
                    )
                    now = 30_580L
                }
                val res = AgentForegroundService.runBoundedLiveTransientSettleAndCapture(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        val n = phase2ProbeReads.incrementAndGet()
                        now += 50L
                        if (n == 1) {
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = false, visibleWindows = listOf(unreadablePrimary), errorCode = "WECHAT_SOURCE_UNKNOWN",
                            )
                        } else {
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                                visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                            )
                        }
                    },
                    clockMs = { now },
                    expectedConsentSessionId = sidSwitchA,
                    ocrMode = "live_baseline",
                    settleSliceMs = listOf(40L, 40L, 40L),
                    captureWaitProbeDelaysMs = listOf(10L),
                ) { stopProbe ->
                    switchJob.join()
                    stopProbe()
                    "SWITCH_A_OK"
                }
                assertEquals("SWITCH_A_OK", res)
                assertTrue("settle must transition to probing Phase 2 EXPECTED_PRIMARY", phase2ProbeReads.get() >= 2)
                assertTrue(g.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = now + 100L, visibleWindows = listOf(wechatFocused)))
                assertTrue(g.isOcrPrimaryVerified())
                // Drive explicit transition inside captureWaitProbeDelaysMs after CONFIRMED_SYSTEM finishes:
                val sidSwitchA2 = prepareConfirmedSystemTransient(35_000L)
                val g2 = WeChatIsolationController.engine
                var now2 = 35_500L
                val phase2Probes = AtomicInteger(0)
                val out2 = AgentForegroundService.runBoundedLiveTransientSettleAndCapture(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        val call = phase2Probes.incrementAndGet()
                        now2 += 40L
                        if (call == 1) {
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = false, visibleWindows = listOf(unreadablePrimary), errorCode = "WECHAT_SOURCE_UNKNOWN",
                            )
                        } else {
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                                visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                            )
                        }
                    },
                    clockMs = { now2 },
                    expectedConsentSessionId = sidSwitchA2,
                    ocrMode = "live_baseline",
                    settleSliceMs = listOf(5L, 5L, 5L),
                    captureWaitProbeDelaysMs = listOf(10L, 10L),
                ) { stopProbe ->
                    // During slice wait we didn't switch yet; now Phase 1 CONFIRMED_SYSTEM clears and Phase 2 EXPECTED_PRIMARY starts
                    g2.confirmTransientPrimaryWechatReadableIfMatching(
                        pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                        visibleWindows = listOf(wechatFocused),
                        sampleStartedAtMs = now2, nowMs = now2 + 10L,
                        triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                        expectedConsentSessionId = sidSwitchA2,
                    )
                    now2 += 20L
                    g2.onWindowObservation(
                        WindowObservationInput(
                            pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                            nowMs = now2, visibleWindows = listOf(unreadablePrimary),
                        )
                    )
                    // Wait for companion probe to pick up Phase 2 EXPECTED_PRIMARY and clear it
                    var waited = 0
                    while (g2.isLiveTransientMetadataProbeEligible(expectedConsentSessionId = sidSwitchA2, ocrMode = "live_baseline") && waited < 40) {
                        delay(10L)
                        waited++
                    }
                    stopProbe()
                    assertFalse(g2.isLiveTransientMetadataProbeEligible(expectedConsentSessionId = sidSwitchA2, ocrMode = "live_baseline"))
                    "SWITCH_A2_OK"
                }
                assertEquals("SWITCH_A2_OK", out2)
                assertEquals(2, phase2Probes.get())
                assertTrue(g2.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = now2 + 100L, visibleWindows = listOf(wechatFocused)))
                assertTrue(g2.isOcrPrimaryVerified())
            }

            // 4. Two-phase switch B (pre/post-sample origin recheck): Phase 1 EXPECTED_PRIMARY transitions mid-sample
            // to Phase 2 CONFIRMED_SYSTEM while preconditionProvider reads SystemUI -> MUST NOT cancel as OTHER_APP!
            run {
                val sidSwitchB = prepareConfirmedSystemTransient(40_000L)
                val g = WeChatIsolationController.engine
                // First clear initial CONFIRMED_SYSTEM cleanly, then start Phase 1 EXPECTED_PRIMARY
                assertTrue(
                    g.confirmTransientPrimaryWechatReadableIfMatching(
                        pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                        visibleWindows = listOf(wechatFocused),
                        sampleStartedAtMs = 40_500L, nowMs = 40_510L,
                        triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.LIVE_METADATA_PROBE,
                        expectedConsentSessionId = sidSwitchB,
                    ).clearedTransientTimer
                )
                g.onWindowObservation(
                    WindowObservationInput(
                        pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                        nowMs = 40_600L, visibleWindows = listOf(unreadablePrimary),
                    )
                )
                assertTrue(WeChatIsolationController.isLiveTransientMetadataProbeEligible(expectedConsentSessionId = sidSwitchB, ocrMode = "live_baseline"))

                var midSampleReads = 0
                val midStep = AgentForegroundService.probeLiveTransientPrimaryMetadataOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        midSampleReads++
                        // Concurrent transition during sampling: Phase 1 EXPECTED_PRIMARY clears -> Phase 2 CONFIRMED_SYSTEM fades!
                        assertTrue(
                            g.confirmTransientPrimaryWechatReadableIfMatching(
                                pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                                visibleWindows = listOf(wechatFocused),
                                sampleStartedAtMs = 40_620L, nowMs = 40_630L,
                                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                                expectedConsentSessionId = sidSwitchB,
                            ).ok
                        )
                        g.onWindowObservation(
                            picker.copy(
                                windowId = 27,
                                nowMs = 40_650L,
                                visibleWindows = listOf(fadingConfirmedSys),
                            )
                        )
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = false,
                            pkg = "com.android.systemui",
                            windowId = 27,
                            visibleWindows = listOf(fadingConfirmedSys),
                            errorCode = "NOT_IN_WECHAT",
                        )
                    },
                    clockMs = { 40_660L },
                    expectedConsentSessionId = sidSwitchB,
                    ocrMode = "live_baseline",
                )
                assertEquals(1, midSampleReads)
                assertTrue("mid-sample switch to CONFIRMED_SYSTEM must not cancel", midStep.ok)
                assertFalse("no longer eligible after switch to CONFIRMED_SYSTEM", midStep.eligible)
                assertFalse(midStep.shouldContinue)
                assertTrue("CONFIRMED_SYSTEM must remain suspended", g.hasActiveOcrConsentSuspension(40_700L))
                val diag = g.formatLiveGuardAttributionDiagnostic(debugEnabled = true)
                assertTrue(diag, diag.contains("first_fail=NONE"))
                assertTrue(diag, diag.contains("trans_origin=CONFIRMED_SYSTEM"))
            }
        } finally {
            WeChatIsolationController.engine.updateConfig(WeChatIsolationConfig())
            WeChatIsolationController.engine.resetAllVerificationForManagedChange()
        }
    }

    @Test
    fun testParallelCompanionProbeFencePreventsPostStopRollbackAndRejectsRealRollbackDeterministically() {
        val wechatFocused = VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            isFocused = true,
            isActive = true,
            osWindowUserMatchPrimary = true,
            rootReadable = true,
        )
        val unreadablePrimary = VisibleWindowMeta(
            pkg = "",
            windowTitle = "",
            windowId = 23,
            isFocused = true,
            isActive = true,
            rootReadable = false,
        )

        fun setupExpectedPrimaryLive(baseMs: Long, mode: String = "live_baseline"): Long {
            val g = WeChatIsolationController.engine
            g.updateConfig(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    boundWechatId = "wxid_cs_primary",
                    subscriptionId = "sub_fence",
                    bindingVersion = 5,
                    managedProfileActive = true,
                )
            )
            g.resetAllVerificationForManagedChange()
            g.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
            g.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowTitle = "微信",
                    windowId = 23,
                    nowMs = baseMs,
                    visibleWindows = listOf(wechatFocused),
                )
            )
            assertTrue(g.verifyPrimaryFromLocalOcr("wxid_cs_primary", windowId = 23, nowMs = baseMs).allowed)
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 23, nowMs = baseMs + 100L, ocrMode = mode)
            assertTrue(WeChatIsolationController.confirmOcrConsentActivityWindow(windowId = 24, nowMs = baseMs + 200L))
            g.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    windowTitle = "微信",
                    windowId = 23,
                    nowMs = baseMs + 400L,
                    visibleWindows = listOf(unreadablePrimary),
                )
            )
            val sid = WeChatIsolationController.noteLiveOcrSystemConsentResult(
                ocrMode = mode,
                ownWindowId = 24,
                nowMs = baseMs + 450L,
            )
            assertTrue(sid > 0L)
            assertTrue(
                WeChatIsolationController.noteLiveOcrForegroundServiceEntered(
                    expectedConsentSessionId = sid,
                    ocrMode = mode,
                    nowMs = baseMs + 480L,
                )
            )
            return sid
        }

        try {
            // 1. Frame arrives WHILE companionProbeJob is reading window; AFTER_CAPTURE advances monotonic floor
            // past probe's earlier timestamp. Stopped probe MUST commit neither CLOCK_ROLLBACK nor success!
            runBlocking(Dispatchers.Default) {
                val sid = setupExpectedPrimaryLive(10_000L)
                val g = WeChatIsolationController.engine
                val probeEnteredRead = CountDownLatch(1)
                val allowProbeFinishRead = CountDownLatch(1)
                val probeReads = AtomicInteger(0)
                val currentClockMs = AtomicLong(10_550L)

                val out = AgentForegroundService.runBoundedLiveTransientSettleAndCapture(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        probeReads.incrementAndGet()
                        probeEnteredRead.countDown()
                        assertTrue(allowProbeFinishRead.await(3, TimeUnit.SECONDS))
                        // Even returning unreadable/other or stale state AFTER stop must not fail the round!
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = false,
                            visibleWindows = listOf(unreadablePrimary),
                            errorCode = "WECHAT_SOURCE_UNKNOWN",
                        )
                    },
                    clockMs = { currentClockMs.get() },
                    expectedConsentSessionId = sid,
                    ocrMode = "live_baseline",
                    settleSliceMs = emptyList(),
                    captureWaitProbeDelaysMs = listOf(0L),
                ) { stopProbe ->
                    assertTrue(probeEnteredRead.await(3, TimeUnit.SECONDS))
                    // Frame arrives right now while companionProbeJob is inside preconditionProvider()!
                    stopProbe()
                    // AFTER_CAPTURE advances floor to 10_900L (> probe's 10_550L sampleStartedAtMs)
                    currentClockMs.set(10_900L)
                    AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                        controller = WeChatIsolationController,
                        preconditionProvider = {
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                                visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                            )
                        },
                        clockMs = { 10_900L },
                        triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE,
                        timingSite = WeChatGuardEngine.LiveTimingSite.AFTER_CAPTURE,
                        expectedWindowId = 23,
                        expectedConsentSessionId = sid,
                        expectedOcrMode = "live_baseline",
                    )
                    // Release blocked companionProbeJob while captureBlock completes cleanly
                    allowProbeFinishRead.countDown()
                    delay(30L)
                    "FRAME_WON_RACE_OK"
                }
                assertEquals("FRAME_WON_RACE_OK", out)
                assertEquals(1, probeReads.get())
                assertTrue(g.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 10_950L, visibleWindows = listOf(wechatFocused)))
                assertTrue(g.isOcrPrimaryVerified())
                val timingDiag = g.formatLiveTimingDiagnostic(debugEnabled = true)
                assertTrue(timingDiag, timingDiag.contains("timeout_site=NONE"))
                assertTrue(timingDiag, timingDiag.contains("readable_site=AFTER_CAPTURE"))
            }

            // 2. Probe already obtained both sampleStartedAtMs and sampleCompletedAtMs BEFORE stop; stopped right before commit!
            // Both a stopped failure commit AND a stopped clear commit must be no-ops (zero CLOCK_ROLLBACK, zero state write).
            run {
                val sid2 = setupExpectedPrimaryLive(20_000L)
                val g = WeChatIsolationController.engine
                val fence = WeChatIsolationController.beginLiveCaptureProbeFence()
                val preCtxBeforeStop = g.captureOcrPreSampleContext()
                val earlyStartMs = 20_550L
                val earlyCompleteMs = 20_560L

                // Frame arrives & stops fence, then AFTER_CAPTURE advances floor to 20_900L (> 20_560L!)
                WeChatIsolationController.stopLiveCaptureProbeFence(fence)
                assertTrue(
                    g.confirmTransientPrimaryWechatReadableIfMatching(
                        pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                        visibleWindows = listOf(wechatFocused),
                        sampleStartedAtMs = 20_890L, nowMs = 20_900L,
                        triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE,
                        expectedConsentSessionId = sid2,
                    ).ok
                )
                val stoppedClearedCommit = g.confirmTransientPrimaryWechatReadableIfMatching(
                    pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                    visibleWindows = listOf(wechatFocused),
                    sampleStartedAtMs = earlyStartMs, nowMs = earlyCompleteMs,
                    triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.LIVE_METADATA_PROBE,
                    preSampleContext = preCtxBeforeStop,
                    requireFocusedPrimaryForTransientClear = true,
                    requireConfirmedLiveConsent = true,
                    expectedOcrMode = "live_baseline",
                    expectedConsentSessionId = sid2,
                    requireActiveExpectedPrimaryOrigin = true,
                    expectedCaptureProbeToken = fence,
                )
                assertTrue(stoppedClearedCommit.ok)
                assertTrue(stoppedClearedCommit.probeStopped)
                assertFalse(stoppedClearedCommit.clearedTransientTimer)
                assertTrue(g.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 20_950L, visibleWindows = listOf(wechatFocused)))
                assertTrue(g.isOcrPrimaryVerified())
                // Now also verify stopped readable/error commits while EXPECTED_PRIMARY is STILL open & floor advanced to 25_900L:
                val sid2Open = setupExpectedPrimaryLive(25_000L)
                val gOpen = WeChatIsolationController.engine
                val openFence = WeChatIsolationController.beginLiveCaptureProbeFence()
                val preCtxOpen = gOpen.captureOcrPreSampleContext()
                // Empty fallback during AFTER_CAPTURE advances floor to 25_900L while EXPECTED_PRIMARY remains open!
                assertTrue(
                    gOpen.confirmTransientPrimaryWechatReadableIfMatching(
                        pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                        visibleWindows = emptyList(),
                        sampleStartedAtMs = 25_890L, nowMs = 25_900L,
                        triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE,
                        expectedConsentSessionId = sid2Open,
                    ).let { it.ok && !it.clearedTransientTimer }
                )
                WeChatIsolationController.stopLiveCaptureProbeFence(openFence)
                val stoppedReadableOpen = gOpen.confirmTransientPrimaryWechatReadableIfMatching(
                    pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                    visibleWindows = listOf(wechatFocused),
                    sampleStartedAtMs = 25_550L, nowMs = 25_560L,
                    triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.LIVE_METADATA_PROBE,
                    preSampleContext = preCtxOpen,
                    requireFocusedPrimaryForTransientClear = true,
                    requireConfirmedLiveConsent = true,
                    expectedOcrMode = "live_baseline",
                    expectedConsentSessionId = sid2Open,
                    requireActiveExpectedPrimaryOrigin = true,
                    expectedCaptureProbeToken = openFence,
                )
                assertTrue(stoppedReadableOpen.ok)
                assertTrue(stoppedReadableOpen.probeStopped)
                assertFalse(stoppedReadableOpen.clearedTransientTimer)

                // Stopped error/unreadable commit after floor advance MUST also neither commit CLOCK_ROLLBACK nor OTHER_APP!
                val stoppedErrCommit = gOpen.confirmTransientPrimaryWechatReadableIfMatching(
                    pkg = "com.android.settings", windowTitle = "设置", windowId = 99,
                    sampleStartedAtMs = 25_550L, nowMs = 25_560L,
                    triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.LIVE_METADATA_PROBE,
                    preSampleContext = preCtxOpen,
                    requireConfirmedLiveConsent = true,
                    expectedOcrMode = "live_baseline",
                    expectedConsentSessionId = sid2Open,
                    deviceUnlocked = false,
                    requireActiveExpectedPrimaryOrigin = true,
                    expectedCaptureProbeToken = openFence,
                )
                assertTrue(stoppedErrCommit.ok)
                assertTrue(stoppedErrCommit.probeStopped)
                assertTrue(gOpen.hasActiveOcrConsentSuspension(25_950L))
                assertTrue(gOpen.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 25_960L, visibleWindows = listOf(wechatFocused)))
                assertTrue(gOpen.isOcrPrimaryVerified())
            }

            // 3. Cancellation while companionProbeJob is reading window MUST NOT commit success/error after stop
            runBlocking(Dispatchers.Default) {
                val sidCancel = setupExpectedPrimaryLive(30_000L)
                val g = WeChatIsolationController.engine
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                var threwCancel = false
                val runner = launch {
                    AgentForegroundService.runBoundedLiveTransientSettleAndCapture(
                        controller = WeChatIsolationController,
                        isUnlocked = { true },
                        preconditionProvider = {
                            entered.countDown()
                            assertTrue(release.await(3, TimeUnit.SECONDS))
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = false, visibleWindows = listOf(unreadablePrimary), errorCode = "WECHAT_SOURCE_UNKNOWN",
                            )
                        },
                        clockMs = { 30_550L },
                        expectedConsentSessionId = sidCancel,
                        ocrMode = "live_baseline",
                        settleSliceMs = emptyList(),
                        captureWaitProbeDelaysMs = listOf(0L),
                    ) {
                        delay(5_000L)
                        "UNREACHABLE"
                    }
                }
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                runner.cancel(CancellationException("user cancelled live ocr"))
                // Allow captureDeferred cancellation + finally { stopProbe() } to clear fence BEFORE probe finishes read
                delay(30L)
                // Now release blocked preconditionProvider() -> stopped fence must ignore its delayed commit completely!
                release.countDown()
                runner.join()
                threwCancel = runner.isCancelled
                assertTrue(threwCancel)
                assertTrue("session still untouched by cancelled stopped probe", g.hasActiveOcrConsentSuspension(30_600L))
            }

            // 4. New-round replacement while old companionProbeJob is active -> old round aborts with OCR_CONSENT_MISMATCH
            // without touching new round, and if old round already stopped it commits neither success nor error!
            runBlocking(Dispatchers.Default) {
                val sidOld = setupExpectedPrimaryLive(40_000L)
                val g = WeChatIsolationController.engine
                val oldEntered = CountDownLatch(1)
                val releaseOld = CountDownLatch(1)
                var sidNew = -1L
                var oldThrew = ""
                val oldRunner = launch {
                    try {
                        AgentForegroundService.runBoundedLiveTransientSettleAndCapture(
                            controller = WeChatIsolationController,
                            isUnlocked = { true },
                            preconditionProvider = {
                                oldEntered.countDown()
                                assertTrue(releaseOld.await(3, TimeUnit.SECONDS))
                                AgentAccessibilityService.OcrWindowPrecondition(
                                    ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                                    visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                                )
                            },
                            clockMs = { 40_550L },
                            expectedConsentSessionId = sidOld,
                            ocrMode = "live_baseline",
                            settleSliceMs = emptyList(),
                            captureWaitProbeDelaysMs = listOf(0L),
                        ) {
                            delay(2_000L)
                            "OLD_UNREACHABLE"
                        }
                    } catch (e: IllegalStateException) {
                        oldThrew = e.message.orEmpty()
                    }
                }
                assertTrue(oldEntered.await(3, TimeUnit.SECONDS))
                // Replace with newer live_baseline round from a verified primary screen
                g.onWindowObservation(
                    WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        activity = "com.tencent.mm.ui.LauncherUI",
                        windowTitle = "微信",
                        windowId = 23,
                        nowMs = 40_950L,
                        visibleWindows = listOf(wechatFocused),
                    )
                )
                assertTrue(g.verifyPrimaryFromLocalOcr("wxid_cs_primary", windowId = 23, nowMs = 40_950L).allowed)
                WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 23, nowMs = 41_000L, ocrMode = "live_baseline")
                assertTrue(WeChatIsolationController.confirmOcrConsentActivityWindow(windowId = 25, nowMs = 41_050L))
                sidNew = WeChatIsolationController.noteLiveOcrSystemConsentResult(
                    ocrMode = "live_baseline", ownWindowId = 25, nowMs = 41_100L,
                )
                assertTrue(sidNew > sidOld)
                releaseOld.countDown()
                oldRunner.join()
                assertTrue("old round must abort cleanly on replacement: $oldThrew", oldThrew.startsWith("OCR_CONSENT_MISMATCH"))
                // New round MUST stay intact and restorable!
                assertTrue(g.hasActiveOcrConsentSuspension(41_200L))
                assertTrue(g.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = 41_250L, visibleWindows = listOf(wechatFocused)))
                assertTrue(g.isOcrPrimaryVerified())
            }

            // 5. Real clock rollback & real state change (unstopped) MUST still reject strictly!
            run {
                val sidReal = setupExpectedPrimaryLive(50_000L)
                val g = WeChatIsolationController.engine
                val activeFence = WeChatIsolationController.beginLiveCaptureProbeFence()
                val preCtx = g.captureOcrPreSampleContext()
                // Unstopped probe with rolled-back sampleCompletedAtMs (< transient start 50_400L) MUST reject with CLOCK_ROLLBACK
                val realRollback = AgentForegroundService.probeLiveTransientPrimaryMetadataOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                            visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                        )
                    },
                    clockMs = { 50_350L }, // real rollback before 50_400L!
                    expectedConsentSessionId = sidReal,
                    ocrMode = "live_baseline",
                    expectedCaptureProbeToken = activeFence,
                )
                WeChatIsolationController.stopLiveCaptureProbeFence(activeFence)
                assertFalse(realRollback.ok)
                assertEquals("CLOCK_ROLLBACK", realRollback.errorCode)
                assertFalse(g.hasActiveOcrConsentSuspension(50_500L))
                assertFalse(preCtx.consentSessionId == 0L)
            }
        } finally {
            WeChatIsolationController.engine.updateConfig(WeChatIsolationConfig())
            WeChatIsolationController.engine.resetAllVerificationForManagedChange()
        }
    }

    @Test
    fun testPreResultPickerReturnRecoversConfirmedSystemWaitFor8sAndPreservesStrictBoundaries() {
        val wechatFocused = VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = 23,
            isFocused = true,
            isActive = true,
            osWindowUserMatchPrimary = true,
            rootReadable = true,
        )
        val unreadablePrimary = VisibleWindowMeta(
            pkg = "",
            windowTitle = "",
            windowId = 23,
            isFocused = true,
            isActive = true,
            rootReadable = false,
        )
        val sysPickerReadable = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowTitle = "",
            windowId = 27,
            isFocused = true,
            isActive = true,
            rootReadable = true,
        )
        val bridgeOnlyWin = VisibleWindowMeta(
            pkg = WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE,
            windowTitle = "",
            windowId = 24,
            isFocused = true,
            isActive = true,
            rootReadable = true,
        )

        fun startPreResultLiveTransient(
            baseMs: Long,
            mode: String = "live_baseline",
            withBridge: Boolean = true,
            withSysPicker: Boolean = true,
        ): Long {
            val g = WeChatIsolationController.engine
            g.updateConfig(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    boundWechatId = "wxid_cs_primary",
                    subscriptionId = "sub_picker_ret",
                    bindingVersion = 6,
                    managedProfileActive = true,
                )
            )
            g.resetAllVerificationForManagedChange()
            g.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
            g.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowTitle = "微信",
                    windowId = 23,
                    nowMs = baseMs,
                    visibleWindows = listOf(wechatFocused),
                )
            )
            assertTrue(g.verifyPrimaryFromLocalOcr("wxid_cs_primary", windowId = 23, nowMs = baseMs).allowed)
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 23, nowMs = baseMs + 100L, ocrMode = mode)
            if (withBridge) {
                assertTrue(WeChatIsolationController.confirmOcrConsentActivityWindow(windowId = 24, nowMs = baseMs + 200L))
            }
            if (withSysPicker) {
                g.onForegroundOrWindowChanged(picker.pkg, "MediaProjectionPermissionActivity", 26, baseMs + 250L)
                g.onForegroundOrWindowChanged(picker.pkg, picker.activity, 27, baseMs + 300L)
            }
            val dec = g.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    windowTitle = "微信",
                    windowId = 23,
                    nowMs = baseMs + 400L,
                    visibleWindows = listOf(unreadablePrimary),
                )
            )
            assertEquals("OCR_CONSENT_SUSPENDED", dec.errorCode)
            return g.currentPendingConsentSessionId()
        }

        try {
            // 1. Both live_baseline & live_increment: pre-result transient happens while user picks app (~8s wait, NO new a11y events).
            // Monitor polls fresh foreground window within 1500ms, sees SAME confirmed system selector (27) focused & readable,
            // returns to waiting-for-consent WITHOUT restoring primary identity or extending 25s limit; 8s later RESULT_OK + FGS recover cleanly!
            for ((idx, mode) in listOf("live_baseline", "live_increment").withIndex()) {
                val baseMs = 10_000L + idx * 50_000L
                val sid = startPreResultLiveTransient(baseMs, mode = mode)
                assertTrue(sid > 0L)
                val g = WeChatIsolationController.engine
                val nowClock = AtomicLong(baseMs + 700L)
                var pollCount = 0

                runBlocking {
                    val mon = launch {
                        AgentForegroundService.runBoundedLivePreResultConsentMonitor(
                            controller = WeChatIsolationController,
                            isUnlocked = { true },
                            preconditionProvider = {
                                pollCount++
                                nowClock.addAndGet(50L)
                                AgentAccessibilityService.OcrWindowPrecondition(
                                    ok = true,
                                    pkg = "com.android.systemui",
                                    windowTitle = "",
                                    windowId = 27,
                                    visibleWindows = listOf(sysPickerReadable),
                                    observedActivity = picker.activity,
                                )
                            },
                            clockMs = { nowClock.get() },
                            expectedConsentSessionId = sid,
                            pollIntervalMs = 5L,
                        )
                    }
                    delay(40L)
                    // During 8-second wait on system picker:
                    // - transient cleared back to waiting (NOT timed out at +2000ms)
                    // - primary identity is STILL NOT restored, user consent still required!
                    nowClock.set(baseMs + 4_000L)
                    assertTrue(g.hasActiveOcrConsentSuspension(nowClock.get()))
                    assertFalse(g.isOcrPrimaryVerified())
                    assertFalse(g.checkScreenshotAllowed(nowClock.get()).allowed)

                    // ~8 seconds after start, user selects app -> RESULT_OK arrives at Activity!
                    nowClock.set(baseMs + 8_200L)
                    val confirmedSid = WeChatIsolationController.noteLiveOcrSystemConsentResult(
                        ocrMode = mode,
                        ownWindowId = 24,
                        nowMs = nowClock.get(),
                    )
                    assertEquals(sid, confirmedSid)
                    delay(20L)
                    mon.cancel()
                    mon.join()
                }
                assertTrue(pollCount >= 1)
                assertTrue(
                    WeChatIsolationController.noteLiveOcrForegroundServiceEntered(
                        expectedConsentSessionId = sid,
                        ocrMode = mode,
                        nowMs = baseMs + 8_240L,
                    )
                )
                runBlocking {
                    var capClock = baseMs + 8_260L
                    val out = AgentForegroundService.runBoundedLiveTransientSettleAndCapture(
                        controller = WeChatIsolationController,
                        isUnlocked = { true },
                        preconditionProvider = {
                            capClock += 20L
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                                visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                            )
                        },
                        clockMs = { capClock },
                        expectedConsentSessionId = sid,
                        ocrMode = mode,
                        settleSliceMs = listOf(1L),
                        captureWaitProbeDelaysMs = listOf(1L),
                    ) { stopProbe ->
                        AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                            controller = WeChatIsolationController,
                            preconditionProvider = {
                                AgentAccessibilityService.OcrWindowPrecondition(
                                    ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                                    visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                                )
                            },
                            clockMs = { capClock + 10L },
                            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                            timingSite = WeChatGuardEngine.LiveTimingSite.BEFORE_CAPTURE_1,
                            expectedWindowId = 23,
                            expectedConsentSessionId = sid,
                            expectedOcrMode = mode,
                        )
                        stopProbe()
                        AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                            controller = WeChatIsolationController,
                            preconditionProvider = {
                                AgentAccessibilityService.OcrWindowPrecondition(
                                    ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                                    visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                                )
                            },
                            clockMs = { capClock + 20L },
                            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE,
                            timingSite = WeChatGuardEngine.LiveTimingSite.AFTER_CAPTURE,
                            expectedWindowId = 23,
                            expectedConsentSessionId = sid,
                            expectedOcrMode = mode,
                        )
                        "RECOVERED_AFTER_8S"
                    }
                    assertEquals("RECOVERED_AFTER_8S", out)
                }
                assertTrue(g.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 23, nowMs = baseMs + 8_400L, visibleWindows = listOf(wechatFocused)))
                assertTrue(g.isOcrPrimaryVerified())
                val timingDiag = g.formatLiveTimingDiagnostic(debugEnabled = true)
                assertTrue(timingDiag, timingDiag.contains("result_cb=RESULT_OK"))
                assertTrue(timingDiag, timingDiag.contains("reg_fail=NONE"))
                assertTrue(timingDiag, timingDiag.contains("timeout_phase=NONE"))
                assertTrue(timingDiag, timingDiag.contains("pre_recheck=CLEARED_SYSTEM_WAITING"))
                // Total 25s limit NEVER extended even after clearing pre-result transient: expired past 25s!
                assertEquals("", g.formatLiveTimingDiagnostic(debugEnabled = false))
                for (secret in listOf("23", "24", "27", "8200", "wxid", "sub_picker", "微信")) {
                    assertFalse("leaked $secret in $timingDiag", timingDiag.contains(secret))
                }
            }

            // 2. Original 25s total deadline is NEVER extended or reset by clearing transient!
            run {
                val base = 120_000L
                val sidTtl = startPreResultLiveTransient(base)
                val g = WeChatIsolationController.engine
                val res = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = true, pkg = "com.android.systemui", windowId = 27,
                            visibleWindows = listOf(sysPickerReadable), observedActivity = picker.activity,
                        )
                    },
                    clockMs = { base + 700L },
                    expectedConsentSessionId = sidTtl,
                )
                assertTrue(res.ok && res.clearedToSystemWait)
                // Total snapshot deadline was (base + 100L) + 25_000L = base + 25_100L. At base + 25_101L it MUST expire!
                assertFalse(g.hasActiveOcrConsentSuspension(base + 25_101L))
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = base + 25_102L))
                val diag = g.formatLiveTimingDiagnostic(debugEnabled = true)
                assertTrue(diag, diag.contains("result_cb=RESULT_OK"))
                assertTrue(diag, diag.contains("reg_fail=NO_SNAPSHOT"))
                assertTrue(diag, diag.contains("timeout_phase=BEFORE_RESULT_CALLBACK"))
            }

            // 3. Original Primary WeChat uniquely focused & readable before RESULT_OK -> clears transient, keeps waiting without restoring identity!
            run {
                val base = 160_000L
                val sidPrim = startPreResultLiveTransient(base)
                val g = WeChatIsolationController.engine
                val res = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 23,
                            visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                        )
                    },
                    clockMs = { base + 700L },
                    expectedConsentSessionId = sidPrim,
                )
                assertTrue(res.ok && res.clearedToPrimaryReturn)
                assertFalse("must NOT restore identity before RESULT_OK", g.isOcrPrimaryVerified())
                assertTrue("must keep waiting for user consent", g.hasActiveOcrConsentSuspension(base + 2_500L))
                assertTrue(g.formatLiveTimingDiagnostic(debugEnabled = true).contains("pre_recheck=CLEARED_PRIMARY_READABLE"))
            }

            // 4. Without fresh proof (unreadable window / empty windows without confirmed system selector) -> NEVER clears 1500ms; expires strictly!
            run {
                val base = 200_000L
                val sidNoProof = startPreResultLiveTransient(base)
                val g = WeChatIsolationController.engine
                // Unreadable primary window (unread=1) must NOT clear!
                val unreadableRes = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = false, pkg = WECHAT_PACKAGE, windowId = 23, visibleWindows = listOf(unreadablePrimary),
                        )
                    },
                    clockMs = { base + 900L },
                    expectedConsentSessionId = sidNoProof,
                )
                assertTrue(unreadableRes.ok && unreadableRes.shouldContinue)
                assertTrue(g.formatLiveTimingDiagnostic(debugEnabled = true).contains("pre_recheck=STILL_UNREADABLE"))
                // Still expires at transientStart(base+400) + 1501 = base + 1901L!
                assertFalse(g.hasActiveOcrConsentSuspension(base + 1_901L))
                // Late RESULT_OK arrives after SUSPENSION_CHECK expiry -> logs NO_SNAPSHOT & BEFORE_RESULT_CALLBACK!
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = base + 8_000L))
                val diag = g.formatLiveTimingDiagnostic(debugEnabled = true)
                assertTrue(diag, diag.contains("timeout_site=SUSPENSION_CHECK"))
                assertTrue(diag, diag.contains("timeout_phase=BEFORE_RESULT_CALLBACK"))
                assertTrue(diag, diag.contains("result_cb=RESULT_OK"))
                assertTrue(diag, diag.contains("reg_fail=NO_SNAPSHOT"))

                // Missing confirmed system selector (sys_cnt=0) with empty windows also MUST expire at +1501ms!
                val baseNoSys = 210_000L
                startPreResultLiveTransient(baseNoSys, withSysPicker = false)
                assertFalse(g.hasActiveOcrConsentSuspension(baseNoSys + 1_901L))
            }

            // 5. Sample started BEFORE transient interval OR concurrent interval replacement MUST NOT clear!
            run {
                val base = 250_000L
                val g = WeChatIsolationController.engine
                g.updateConfig(
                    WeChatIsolationConfig(
                        sameDeviceDualMode = true,
                        boundWechatId = "wxid_cs_primary",
                        subscriptionId = "sub_picker_ret",
                        bindingVersion = 6,
                        managedProfileActive = true,
                    )
                )
                g.resetAllVerificationForManagedChange()
                g.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
                g.onWindowObservation(
                    WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        activity = "com.tencent.mm.ui.LauncherUI",
                        windowTitle = "微信",
                        windowId = 23,
                        nowMs = base,
                        visibleWindows = listOf(wechatFocused),
                    )
                )
                assertTrue(g.verifyPrimaryFromLocalOcr("wxid_cs_primary", windowId = 23, nowMs = base).allowed)
                WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = 23, nowMs = base + 100L, ocrMode = "live_baseline")
                assertTrue(WeChatIsolationController.confirmOcrConsentActivityWindow(windowId = 24, nowMs = base + 200L))
                g.onForegroundOrWindowChanged(picker.pkg, "MediaProjectionPermissionActivity", 26, base + 250L)
                g.onForegroundOrWindowChanged(picker.pkg, picker.activity, 27, base + 300L)
                val sidBefore = g.currentPendingConsentSessionId()
                val preSampleBeforeTransient = g.captureOcrPreSampleContext()
                // Transient interval begins at base + 400L AFTER sampleStartedAtMs (base + 350L)
                val dec = g.onWindowObservation(
                    WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = 23,
                        nowMs = base + 400L,
                        visibleWindows = listOf(unreadablePrimary),
                    )
                )
                assertEquals("OCR_CONSENT_SUSPENDED", dec.errorCode)
                // Sample started before transientStart(base + 400L) completes at base + 700L -> MUST NOT clear!
                val staleSampleRes = g.confirmLivePreResultWaitingWindowIfMatching(
                    pkg = "com.android.systemui", windowId = 27, visibleWindows = listOf(sysPickerReadable),
                    expectedConsentSessionId = sidBefore,
                    sampleStartedAtMs = base + 350L, nowMs = base + 700L,
                    preSampleContext = preSampleBeforeTransient,
                )
                assertTrue(staleSampleRes.ok && staleSampleRes.shouldContinue)
                assertFalse(staleSampleRes.clearedToSystemWait)
                // Concurrent expiry past 1500ms while probe completes -> strictly expires with OCR_CONSENT_TIMEOUT!
                val preSampleDuringTransient = g.captureOcrPreSampleContext()
                val lateComplete = g.confirmLivePreResultWaitingWindowIfMatching(
                    pkg = "com.android.systemui", windowId = 27, visibleWindows = listOf(sysPickerReadable),
                    expectedConsentSessionId = sidBefore,
                    sampleStartedAtMs = base + 600L, nowMs = base + 1_901L,
                    preSampleContext = preSampleDuringTransient,
                )
                assertFalse(lateComplete.ok)
                assertEquals("OCR_CONSENT_TIMEOUT", lateComplete.errorCode)
                assertFalse(g.hasActiveOcrConsentSuspension(base + 1_950L))
            }

            // 6. Strict negative & risk cases: non-live mode, missing bridge/sysPicker, bridge-only, unfamiliar win,
            // occlusion/multi-window, small dialog (isDialog=true), unfocused sys, locked screen, clone, unbind/config change, cancelled RESULT!
            run {
                // 6a. verify_step / missing bridge / missing sysPicker -> ineligible!
                val baseNonLive = 300_000L
                val sidChat = startPreResultLiveTransient(baseNonLive, mode = "verify_step")
                assertFalse(WeChatIsolationController.isLivePreResultTransientRecheckEligible(sidChat, baseNonLive + 500L))
                val sidNoBridge = startPreResultLiveTransient(310_000L, withBridge = false, withSysPicker = true)
                assertFalse(WeChatIsolationController.isLivePreResultTransientRecheckEligible(sidNoBridge, 310_500L))
                val sidNoPicker = startPreResultLiveTransient(320_000L, withBridge = true, withSysPicker = false)
                assertFalse(WeChatIsolationController.isLivePreResultTransientRecheckEligible(sidNoPicker, 320_500L))

                // 6b. Risky foreground observations MUST reject immediately!
                val riskySamples = listOf(
                    "bridge_alone" to Pair(true, AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE, windowId = 24, visibleWindows = listOf(bridgeOnlyWin),
                    )),
                    "other_app" to Pair(true, AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.settings", windowId = 90,
                        visibleWindows = listOf(VisibleWindowMeta(pkg = "com.android.settings", windowId = 90, isFocused = true, rootReadable = true)),
                    )),
                    "occlusion_multi" to Pair(true, AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, visibleWindows = listOf(sysPickerReadable, VisibleWindowMeta(pkg = "com.android.other", windowId = 91, rootReadable = true)),
                    )),
                    "small_dialog" to Pair(true, AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.systemui", windowId = 27, visibleWindows = listOf(sysPickerReadable.copy(isDialog = true)),
                    )),
                    "unfocused_sys" to Pair(true, AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.systemui", windowId = 27, visibleWindows = listOf(sysPickerReadable.copy(isFocused = false)),
                    )),
                    "clone_sys" to Pair(true, AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.systemui", windowId = 27, visibleWindows = listOf(sysPickerReadable.copy(osWindowUserMatchPrimary = false)),
                    )),
                    "locked" to Pair(false, AgentAccessibilityService.OcrWindowPrecondition(ok = true)),
                )
                riskySamples.forEachIndexed { idx, (label, pair) ->
                    val base = 350_000L + idx * 10_000L
                    val sid = startPreResultLiveTransient(base)
                    val out = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                        controller = WeChatIsolationController,
                        isUnlocked = { pair.first },
                        preconditionProvider = { pair.second },
                        clockMs = { base + 700L },
                        expectedConsentSessionId = sid,
                    )
                    assertFalse("$label must reject", out.ok)
                    assertFalse("$label must invalidate suspension", WeChatIsolationController.engine.hasActiveOcrConsentSuspension(base + 750L))
                    assertTrue(WeChatIsolationController.engine.formatLiveTimingDiagnostic(debugEnabled = true).contains("pre_recheck=REJECTED"))
                }

                // 6c. Unbind/config change during wait invalidates suspension immediately; epoch/session mismatch rejects cleanly & does NOT touch newer round
                val baseCfg = 450_000L
                val sidCfg = startPreResultLiveTransient(baseCfg)
                WeChatIsolationController.engine.updateConfig(
                    WeChatIsolationController.engine.getConfig().copy(bindingVersion = 99)
                )
                assertFalse(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(baseCfg + 700L))
                assertFalse(WeChatIsolationController.isPreResultConsentMonitorNeeded(sidCfg, baseCfg + 700L))
                assertFalse(WeChatIsolationController.isLivePreResultTransientRecheckEligible(sidCfg, baseCfg + 700L))
                val cfgOut = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = true, pkg = "com.android.systemui", windowId = 27, visibleWindows = listOf(sysPickerReadable),
                        )
                    },
                    clockMs = { baseCfg + 700L },
                    expectedConsentSessionId = sidCfg,
                )
                assertFalse(cfgOut.eligible)

                val sidEpoch = startPreResultLiveTransient(460_000L)
                val epochOut = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = true, pkg = "com.android.systemui", windowId = 27, visibleWindows = listOf(sysPickerReadable),
                        )
                    },
                    clockMs = { 460_700L },
                    expectedConsentSessionId = sidEpoch,
                    expectedVerificationEpoch = 999L,
                )
                assertFalse(epochOut.ok)
                assertEquals("OCR_CONSENT_MISMATCH", epochOut.errorCode)
                assertFalse(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(460_750L))
                assertTrue(WeChatIsolationController.engine.formatLiveTimingDiagnostic(debugEnabled = true).contains("pre_recheck=REJECTED"))

                // Concurrent session replacement while probing MUST NOT clear or abort the newer round!
                val sidOld = startPreResultLiveTransient(465_000L)
                val sidNew = startPreResultLiveTransient(466_000L)
                assertTrue(sidNew > sidOld)
                val staleSessRes = WeChatIsolationController.engine.confirmLivePreResultWaitingWindowIfMatching(
                    pkg = "com.android.systemui",
                    windowId = 27,
                    visibleWindows = listOf(sysPickerReadable),
                    expectedConsentSessionId = sidOld,
                    sampleStartedAtMs = 466_600L,
                    nowMs = 466_700L,
                )
                assertFalse(staleSessRes.ok)
                assertFalse(staleSessRes.eligible)
                // Newer round sidNew remains intact and eligible!
                assertTrue(WeChatIsolationController.isLivePreResultTransientRecheckEligible(sidNew, 466_750L))

                // 6d. Cancelled/empty RESULT_OK records result_cb=CANCELLED_OR_EMPTY cleanly
                val baseCan = 470_000L
                startPreResultLiveTransient(baseCan)
                WeChatIsolationController.noteLiveOcrSystemConsentCancelledOrEmpty("live_baseline")
                assertTrue(WeChatIsolationController.engine.formatLiveTimingDiagnostic(debugEnabled = true).contains("result_cb=CANCELLED_OR_EMPTY"))

                // 6e. Midway screen lock during probeLivePreResultWaitingWindowOnce MUST reject and NEVER clear or recover 8s later!
                val baseLockMid = 480_000L
                val sidLockMid = startPreResultLiveTransient(baseLockMid)
                var unlockChecks = 0
                val lockMidRes = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = {
                        unlockChecks++
                        unlockChecks == 1 // unlocked before sample, locked after sample!
                    },
                    preconditionProvider = {
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = true, pkg = "com.android.systemui", windowId = 27, visibleWindows = listOf(sysPickerReadable),
                        )
                    },
                    clockMs = { baseLockMid + 700L },
                    expectedConsentSessionId = sidLockMid,
                )
                assertFalse("midway screen lock must reject", lockMidRes.ok)
                assertEquals("SCREEN_LOCKED", lockMidRes.errorCode)
                assertFalse(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(baseLockMid + 750L))
                assertTrue(WeChatIsolationController.engine.formatLiveTimingDiagnostic(debugEnabled = true).contains("pre_recheck=REJECTED"))
                // 8 seconds later RESULT_OK MUST fail cleanly with NO_SNAPSHOT
                assertEquals(
                    -1L,
                    WeChatIsolationController.noteLiveOcrSystemConsentResult(
                        ocrMode = "live_baseline",
                        ownWindowId = 24,
                        nowMs = baseLockMid + 8_200L,
                        expectedConsentSessionId = sidLockMid,
                    ),
                )
                assertTrue(WeChatIsolationController.engine.formatLiveTimingDiagnostic(debugEnabled = true).contains("reg_fail=NO_SNAPSHOT"))

                // Midway lock on old round after newer session replaced it MUST NOT invalidate the newer round!
                val sidOldLock = startPreResultLiveTransient(490_000L)
                var sidNewLock = -1L
                var oldChecks = 0
                val oldReplacedLockRes = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = {
                        oldChecks++
                        oldChecks == 1
                    },
                    preconditionProvider = {
                        // Newer session starts concurrently during sampling, then lock flips false!
                        sidNewLock = startPreResultLiveTransient(491_000L)
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = true, pkg = "com.android.systemui", windowId = 27, visibleWindows = listOf(sysPickerReadable),
                        )
                    },
                    clockMs = { 491_700L },
                    expectedConsentSessionId = sidOldLock,
                )
                assertFalse(oldReplacedLockRes.ok)
                assertFalse(oldReplacedLockRes.eligible)
                assertTrue(sidNewLock > sidOldLock)
                assertTrue(
                    "newer session must stay intact despite old round lock",
                    WeChatIsolationController.isLivePreResultTransientRecheckEligible(sidNewLock, 491_750L),
                )

                // 6f. Two-read phone sampling consistency (combinePreResultWindowProbeSamples) & mid-sample window switch:
                // Read1=systemui#27 vs Read2=settings#90 MUST preserve settings#90 and reject (NEVER overwrite Read2 with Read1)!
                val sidConflict1 = startPreResultLiveTransient(500_000L)
                val conflictSample1 = AgentAccessibilityService.combinePreResultWindowProbeSamples(
                    metasBefore = listOf(sysPickerReadable),
                    fgPkg = "com.android.settings",
                    fgTitle = "设置",
                    fgWinId = 90,
                    metasAfter = listOf(sysPickerReadable),
                )
                assertTrue(conflictSample1.conflictingEvidence)
                assertFalse(conflictSample1.ok)
                assertEquals("com.android.settings", conflictSample1.pkg)
                assertEquals(90, conflictSample1.windowId)
                val conflictRes1 = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = { conflictSample1 },
                    clockMs = { 500_700L },
                    expectedConsentSessionId = sidConflict1,
                )
                assertFalse(conflictRes1.ok)
                assertFalse(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(500_750L))
                assertTrue(WeChatIsolationController.engine.formatLiveTimingDiagnostic(debugEnabled = true).contains("pre_recheck=REJECTED"))

                // Read1=empty vs Read2=settings#90 MUST reject immediately (NOT STILL_UNREADABLE)!
                val sidConflict2 = startPreResultLiveTransient(510_000L)
                val conflictSample2 = AgentAccessibilityService.combinePreResultWindowProbeSamples(
                    metasBefore = emptyList(),
                    fgPkg = "com.android.settings",
                    fgTitle = "设置",
                    fgWinId = 90,
                    metasAfter = emptyList(),
                )
                assertTrue(conflictSample2.conflictingEvidence)
                val conflictRes2 = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = { conflictSample2 },
                    clockMs = { 510_700L },
                    expectedConsentSessionId = sidConflict2,
                )
                assertFalse(conflictRes2.ok)
                assertFalse(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(510_750L))

                // Read1=systemui#27 vs Read3=changed window -> WINDOW_CHANGED_DURING_PROBE -> rejects!
                val sidConflict3 = startPreResultLiveTransient(520_000L)
                val otherWin = VisibleWindowMeta(pkg = "com.android.other", windowId = 91, isFocused = true, rootReadable = true)
                val conflictSample3 = AgentAccessibilityService.combinePreResultWindowProbeSamples(
                    metasBefore = listOf(sysPickerReadable),
                    fgPkg = "",
                    fgTitle = "",
                    fgWinId = -1,
                    metasAfter = listOf(otherWin),
                )
                assertEquals("WINDOW_CHANGED_DURING_PROBE", conflictSample3.errorCode)
                assertTrue(conflictSample3.conflictingEvidence)
                val conflictRes3 = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = { conflictSample3 },
                    clockMs = { 520_700L },
                    expectedConsentSessionId = sidConflict3,
                )
                assertFalse(conflictRes3.ok)
                assertFalse(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(520_750L))

                // Contradictory focus metadata (visibleWindows=systemui#27 vs pkg=com.tencent.mm / windowId=99) MUST reject!
                val sidConflictMeta = startPreResultLiveTransient(525_000L)
                val conflictMetaRes = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = true,
                            pkg = WECHAT_PACKAGE,
                            windowId = 99,
                            visibleWindows = listOf(sysPickerReadable),
                        )
                    },
                    clockMs = { 525_700L },
                    expectedConsentSessionId = sidConflictMeta,
                )
                assertFalse(conflictMetaRes.ok)
                assertFalse(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(525_750L))

                // Normal sole systemui#27 (where getForegroundAppWindowMeta(false) skips systemui) remains valid & clears!
                val sidConsistent = startPreResultLiveTransient(530_000L)
                val consistentSample = AgentAccessibilityService.combinePreResultWindowProbeSamples(
                    metasBefore = listOf(sysPickerReadable),
                    fgPkg = "",
                    fgTitle = "",
                    fgWinId = -1,
                    metasAfter = listOf(sysPickerReadable),
                )
                assertTrue(consistentSample.ok && !consistentSample.conflictingEvidence)
                val consistentRes = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = { consistentSample },
                    clockMs = { 530_700L },
                    expectedConsentSessionId = sidConsistent,
                )
                assertTrue(consistentRes.ok && consistentRes.clearedToSystemWait)

                // 6g. Stale async callbacks from old round MUST NOT mutate new round state or cancel new monitor!
                val sidFirst = startPreResultLiveTransient(540_000L)
                val sidSecond = startPreResultLiveTransient(541_000L)
                assertTrue(sidSecond > sidFirst)
                // Old RESULT_OK arrives late against sidFirst -> rejected without touching sidSecond's liveTimingState!
                assertEquals(
                    -1L,
                    WeChatIsolationController.noteLiveOcrSystemConsentResult(
                        ocrMode = "live_baseline",
                        ownWindowId = 24,
                        nowMs = 541_700L,
                        expectedConsentSessionId = sidFirst,
                    ),
                )
                val diagAfterStaleOk = WeChatIsolationController.engine.formatLiveTimingDiagnostic(debugEnabled = true)
                assertTrue(diagAfterStaleOk, diagAfterStaleOk.contains("result_cb=NONE"))
                assertTrue(diagAfterStaleOk, diagAfterStaleOk.contains("reg_fail=NONE"))
                // Old CANCELLED_OR_EMPTY arrives late against sidFirst -> does NOT touch sidSecond!
                WeChatIsolationController.noteLiveOcrSystemConsentCancelledOrEmpty(
                    ocrMode = "live_baseline",
                    expectedConsentSessionId = sidFirst,
                )
                assertTrue(WeChatIsolationController.engine.formatLiveTimingDiagnostic(debugEnabled = true).contains("result_cb=NONE"))
                // Old or untagged cancelOcrConsentSuspensionIfMatching -> does NOT discard sidSecond!
                assertFalse(
                    WeChatIsolationController.cancelOcrConsentSuspensionIfMatching(
                        expectedConsentSessionId = sidFirst,
                    )
                )
                assertFalse(
                    WeChatIsolationController.cancelOcrConsentSuspensionIfMatching(
                        expectedConsentSessionId = -1L,
                    )
                )
                assertTrue(WeChatIsolationController.isLivePreResultTransientRecheckEligible(sidSecond, 541_750L))

                // PreResultMonitorSlot ownership & cancellation guard
                runBlocking {
                    val slot = AgentForegroundService.PreResultMonitorSlot()
                    val j1 = slot.replaceAndTrack(sidFirst) {
                        launch { delay(5_000L) }
                    }
                    val j2 = slot.replaceAndTrack(sidSecond) {
                        launch { delay(5_000L) }
                    }
                    j1.join()
                    assertFalse("stale sidFirst must not cancel sidSecond monitor", slot.cancelIfMatches(sidFirst))
                    assertFalse("untracked -1 must not cancel sidSecond monitor", slot.cancelIfMatches(-1L))
                    assertFalse("superseded=true must not cancel sidSecond monitor", slot.cancelIfMatches(sidSecond, superseded = true))
                    assertTrue("sidSecond monitor must still be active", j2.isActive)
                    assertEquals(sidSecond, slot.currentSessionId())
                    assertTrue("matching sidSecond cancels cleanly", slot.cancelIfMatches(sidSecond, superseded = false))
                    j2.join()
                    assertFalse(j2.isActive)
                    assertEquals(-1L, slot.currentSessionId())
                }

                // 6h. Limited 2-window benign overlap ([sys(82, focused), wx(43, !focused)], reverse, [own(81, focused), wx(43, !focused)])
                // Keeps waiting WITHOUT clearing 1500ms or restoring primary; +500ms normal onForegroundOrWindowChanged & 8s RESULT_OK succeed!
                val wx43Focused = wechatFocused.copy(windowId = 43)
                val wx43Unreadable = unreadablePrimary.copy(windowId = 43)
                val wx43BgUnfocused = wx43Focused.copy(isFocused = false, isActive = false)
                val own81Focused = bridgeOnlyWin.copy(windowId = 81, isFocused = true, isActive = true)
                val sys82Focused = sysPickerReadable.copy(windowId = 82, isFocused = true, isActive = true)

                fun startOverlapScenario(baseMs: Long): Long {
                    val g = WeChatIsolationController.engine
                    g.updateConfig(
                        WeChatIsolationConfig(
                            sameDeviceDualMode = true,
                            boundWechatId = "wxid_cs_primary",
                            subscriptionId = "sub_picker_ret",
                            bindingVersion = 6,
                            managedProfileActive = true,
                        )
                    )
                    g.resetAllVerificationForManagedChange()
                    g.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
                    g.onWindowObservation(
                        WindowObservationInput(
                            pkg = WECHAT_PACKAGE,
                            activity = "com.tencent.mm.ui.LauncherUI",
                            windowTitle = "微信",
                            windowId = 43,
                            nowMs = baseMs,
                            visibleWindows = listOf(wx43Focused),
                        )
                    )
                    assertTrue(g.verifyPrimaryFromLocalOcr("wxid_cs_primary", windowId = 43, nowMs = baseMs).allowed)
                    WeChatIsolationController.beginOcrConsentSuspension(
                        expectedWindowId = 43,
                        nowMs = baseMs + 100L,
                        ocrMode = "live_baseline",
                    )
                    assertTrue(WeChatIsolationController.confirmOcrConsentActivityWindow(windowId = 81, nowMs = baseMs + 200L))
                    g.onForegroundOrWindowChanged(picker.pkg, "MediaProjectionPermissionActivity", 82, baseMs + 250L)
                    g.onForegroundOrWindowChanged(picker.pkg, picker.activity, 82, baseMs + 300L)
                    val dec = g.onWindowObservation(
                        WindowObservationInput(
                            pkg = WECHAT_PACKAGE,
                            windowTitle = "微信",
                            windowId = 43,
                            nowMs = baseMs + 400L,
                            visibleWindows = listOf(wx43Unreadable),
                        )
                    )
                    assertEquals("OCR_CONSENT_SUSPENDED", dec.errorCode)
                    return g.currentPendingConsentSessionId()
                }

                data class OverlapCase(
                    val label: String,
                    val visible: List<VisibleWindowMeta>,
                    val fgEventPkg: String,
                    val fgEventWindowId: Int,
                    val fgEventActivity: String,
                )
                val overlapCases = listOf(
                    OverlapCase(
                        label = "sys82_then_wx43",
                        visible = listOf(sys82Focused, wx43BgUnfocused),
                        fgEventPkg = "com.android.systemui",
                        fgEventWindowId = 82,
                        fgEventActivity = picker.activity,
                    ),
                    OverlapCase(
                        label = "wx43_then_sys82",
                        visible = listOf(wx43BgUnfocused, sys82Focused),
                        fgEventPkg = "com.android.systemui",
                        fgEventWindowId = 82,
                        fgEventActivity = picker.activity,
                    ),
                    OverlapCase(
                        label = "own81_then_wx43",
                        visible = listOf(own81Focused, wx43BgUnfocused),
                        fgEventPkg = WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE,
                        fgEventWindowId = 81,
                        fgEventActivity = "",
                    ),
                )
                overlapCases.forEachIndexed { idx, c ->
                    val base = 600_000L + idx * 30_000L
                    val sid = startOverlapScenario(base)
                    val g = WeChatIsolationController.engine
                    val sampledPre = AgentAccessibilityService.combinePreResultWindowProbeSamples(
                        metasBefore = c.visible,
                        fgPkg = WECHAT_PACKAGE,
                        fgTitle = "微信",
                        fgWinId = 43,
                        metasAfter = c.visible,
                    )
                    assertFalse(sampledPre.conflictingEvidence)
                    val probeRes = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                        controller = WeChatIsolationController,
                        isUnlocked = { true },
                        preconditionProvider = { sampledPre },
                        clockMs = { base + 480L },
                        expectedConsentSessionId = sid,
                    )
                    assertTrue("${c.label} probe must stay suspended ok", probeRes.ok && probeRes.shouldContinue)
                    assertFalse("${c.label} probe must NOT clear transient", probeRes.clearedToSystemWait)
                    assertFalse("${c.label} probe must NOT mark primary readable", probeRes.clearedToPrimaryReturn)
                    assertFalse("${c.label} must NOT verify primary during overlap", g.isOcrPrimaryVerified())
                    assertTrue("${c.label} must keep suspension waiting", g.hasActiveOcrConsentSuspension(base + 490L))

                    // +500ms normal same-round onForegroundOrWindowChanged with same visibleWindows settles cleanly
                    val fgDec = g.onForegroundOrWindowChanged(
                        pkg = c.fgEventPkg,
                        activity = c.fgEventActivity,
                        windowId = c.fgEventWindowId,
                        nowMs = base + 500L,
                        visibleWindows = c.visible,
                    )
                    assertTrue("${c.label} fg transition allowed", fgDec.allowed)
                    assertFalse("${c.label} still unverified before capture", g.isOcrPrimaryVerified())

                    // 8 seconds later real RESULT_OK recovers cleanly!
                    assertEquals(
                        sid,
                        WeChatIsolationController.noteLiveOcrSystemConsentResult(
                            ocrMode = "live_baseline",
                            ownWindowId = 81,
                            nowMs = base + 8_200L,
                            expectedConsentSessionId = sid,
                        ),
                    )
                    assertTrue(
                        WeChatIsolationController.noteLiveOcrForegroundServiceEntered(
                            expectedConsentSessionId = sid,
                            ocrMode = "live_baseline",
                            nowMs = base + 8_240L,
                        )
                    )
                    AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                        controller = WeChatIsolationController,
                        preconditionProvider = {
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 43,
                                visibleWindows = listOf(wx43Focused), osWindowUserMatchPrimary = true,
                            )
                        },
                        clockMs = { base + 8_270L },
                        triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                        timingSite = WeChatGuardEngine.LiveTimingSite.BEFORE_CAPTURE_1,
                        expectedWindowId = 43,
                        expectedConsentSessionId = sid,
                        expectedOcrMode = "live_baseline",
                    )
                    val postCap = AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                        controller = WeChatIsolationController,
                        preconditionProvider = {
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 43,
                                visibleWindows = listOf(wx43Focused), osWindowUserMatchPrimary = true,
                            )
                        },
                        clockMs = { base + 8_300L },
                        triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE,
                        timingSite = WeChatGuardEngine.LiveTimingSite.AFTER_CAPTURE,
                        expectedWindowId = 43,
                        expectedConsentSessionId = sid,
                        expectedOcrMode = "live_baseline",
                    )
                    assertEquals(WECHAT_PACKAGE, postCap.first.pkg)
                    assertTrue(g.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 43, nowMs = base + 8_350L, visibleWindows = listOf(wx43Focused)))
                    assertTrue("${c.label} recovered after 8s", g.isOcrPrimaryVerified())
                }

                // 6h-ttl. Overlap wait NEVER extends or resets the original 1500ms hard deadline!
                val baseOverlapTtl = 700_000L
                val sidOverlapTtl = startOverlapScenario(baseOverlapTtl)
                val overlapOnly = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = false, pkg = "com.android.systemui", windowId = 82,
                            visibleWindows = listOf(sys82Focused, wx43BgUnfocused),
                        )
                    },
                    clockMs = { baseOverlapTtl + 480L },
                    expectedConsentSessionId = sidOverlapTtl,
                )
                assertTrue(overlapOnly.ok && overlapOnly.shouldContinue && !overlapOnly.clearedToSystemWait)
                // Without +500ms foreground event, transient started at baseOverlapTtl + 400L MUST strictly expire at +1501ms!
                assertFalse(
                    WeChatIsolationController.engine.hasActiveOcrConsentSuspension(baseOverlapTtl + 1_901L)
                )

                // 6h-neg. Wrong identity / occlusion / unreadable / unknown / double focus / 0 focus / wrong focus / extra window / clone / sampler mismatch ALL MUST REJECT!
                val badOverlaps = listOf(
                    "wrong_sys_id" to AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.systemui", windowId = 999,
                        visibleWindows = listOf(sys82Focused.copy(windowId = 999), wx43BgUnfocused),
                    ),
                    "wrong_own_id" to AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE, windowId = 999,
                        visibleWindows = listOf(own81Focused.copy(windowId = 999), wx43BgUnfocused),
                    ),
                    "wrong_wx_id" to AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.systemui", windowId = 82,
                        visibleWindows = listOf(sys82Focused, wx43BgUnfocused.copy(windowId = 999)),
                    ),
                    "unreadable_wx_occlusion" to AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.systemui", windowId = 82,
                        visibleWindows = listOf(sys82Focused, wx43BgUnfocused.copy(rootReadable = false)),
                    ),
                    "unreadable_sys_occlusion" to AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.systemui", windowId = 82,
                        visibleWindows = listOf(sys82Focused.copy(rootReadable = false), wx43BgUnfocused),
                    ),
                    "small_dialog_wx" to AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.systemui", windowId = 82,
                        visibleWindows = listOf(sys82Focused, wx43BgUnfocused.copy(isDialog = true)),
                    ),
                    "unknown_foreign_window" to AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.systemui", windowId = 82,
                        visibleWindows = listOf(sys82Focused, VisibleWindowMeta(pkg = "com.android.settings", windowId = 90, rootReadable = true)),
                    ),
                    "double_focus_sys_wx" to AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.systemui", windowId = 82,
                        visibleWindows = listOf(sys82Focused, wx43BgUnfocused.copy(isFocused = true)),
                    ),
                    "double_focus_own_wx" to AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE, windowId = 81,
                        visibleWindows = listOf(own81Focused, wx43BgUnfocused.copy(isFocused = true)),
                    ),
                    "wrong_focus_on_wx" to AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = WECHAT_PACKAGE, windowId = 43,
                        visibleWindows = listOf(sys82Focused.copy(isFocused = false), wx43Focused),
                    ),
                    "zero_focus" to AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.systemui", windowId = 82,
                        visibleWindows = listOf(sys82Focused.copy(isFocused = false), wx43BgUnfocused),
                    ),
                    "extra_third_window" to AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.systemui", windowId = 82,
                        visibleWindows = listOf(sys82Focused, own81Focused.copy(isFocused = false), wx43BgUnfocused),
                    ),
                    "clone_wx_user_mismatch" to AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.systemui", windowId = 82,
                        visibleWindows = listOf(sys82Focused, wx43BgUnfocused.copy(osWindowUserMatchPrimary = false)),
                    ),
                    "clone_wx_title_marker" to AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.systemui", windowId = 82,
                        visibleWindows = listOf(sys82Focused, wx43BgUnfocused.copy(windowTitle = "微信(分身)")),
                    ),
                    "top_meta_mismatch_third_pkg" to AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.settings", windowId = 90,
                        visibleWindows = listOf(sys82Focused, wx43BgUnfocused),
                    ),
                    "sampler_fg_mismatch" to AgentAccessibilityService.combinePreResultWindowProbeSamples(
                        metasBefore = listOf(sys82Focused, wx43BgUnfocused),
                        fgPkg = "com.android.settings",
                        fgTitle = "设置",
                        fgWinId = 90,
                        metasAfter = listOf(sys82Focused, wx43BgUnfocused),
                    ),
                    "sampler_missing_fg_for_readable_wx" to AgentAccessibilityService.combinePreResultWindowProbeSamples(
                        metasBefore = listOf(sys82Focused, wx43BgUnfocused),
                        fgPkg = "",
                        fgTitle = "",
                        fgWinId = -1,
                        metasAfter = listOf(sys82Focused, wx43BgUnfocused),
                    ),
                )
                badOverlaps.forEachIndexed { idx, (label, preCond) ->
                    val base = 730_000L + idx * 10_000L
                    val sid = startOverlapScenario(base)
                    val out = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                        controller = WeChatIsolationController,
                        isUnlocked = { true },
                        preconditionProvider = { preCond },
                        clockMs = { base + 480L },
                        expectedConsentSessionId = sid,
                    )
                    assertFalse("$label overlap must reject", out.ok)
                    assertFalse("$label must invalidate suspension", WeChatIsolationController.engine.hasActiveOcrConsentSuspension(base + 500L))
                    assertTrue(WeChatIsolationController.engine.formatLiveTimingDiagnostic(debugEnabled = true).contains("pre_recheck=REJECTED"))
                }
            }
        } finally {
            WeChatIsolationController.engine.updateConfig(WeChatIsolationConfig())
            WeChatIsolationController.engine.resetAllVerificationForManagedChange()
        }
    }

    @Test
    fun testVerifiedCustomerLiveBaselineSelectorDisappearedPrimaryWindowRecoversAndInterceptsAllRisks() {
        val winId = 23
        val wechatFocused = VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = winId,
            isFocused = true,
            isActive = true,
            osWindowUserMatchPrimary = true,
            rootReadable = true,
        )
        val unreadablePrimary = VisibleWindowMeta(
            pkg = "",
            windowTitle = "",
            windowId = winId,
            isFocused = true,
            isActive = true,
            rootReadable = false,
        )
        val chatBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(380, 60, 620, 110)),
            OcrLineBlock("15:10", intArrayOf(440, 170, 560, 205)),
            OcrLineBlock("历史消息一条", intArrayOf(150, 240, 640, 300), bubbleId = "b_h1", bubbleBoundsNorm = intArrayOf(130, 225, 660, 315), hasBubbleContainerProof = true),
            OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
        )
        val wrongCustomerChatBlocks = listOf(
            OcrLineBlock("陈先生", intArrayOf(380, 60, 620, 110)),
            OcrLineBlock("15:11", intArrayOf(440, 170, 560, 205)),
            OcrLineBlock("你好", intArrayOf(150, 240, 640, 300), bubbleId = "b_h2", bubbleBoundsNorm = intArrayOf(130, 225, 660, 315), hasBubbleContainerProof = true),
            OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
        )

        fun setupVerifiedCustomerAndStartLiveSelector(
            baseMs: Long,
            mode: String = "live_baseline",
            withBridge: Boolean = true,
            sysWindowCount: Int = 2,
            useRealAppSelector: Boolean = true,
            followWithSameWindowBlankActivity: Boolean = true,
            secondPromptActivity: String = "MediaProjectionPermissionActivity",
        ): Long {
            val g = WeChatIsolationController.engine
            WeChatIsolationController.liveEngine.resetSession("selector_replay_reset")
            g.updateConfig(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    boundWechatId = "wxid_cs_primary",
                    subscriptionId = "sub_selector_replay",
                    bindingVersion = 7,
                    managedProfileActive = true,
                )
            )
            g.resetAllVerificationForManagedChange()
            g.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
            g.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowTitle = "微信",
                    windowId = winId,
                    nowMs = baseMs,
                    visibleWindows = listOf(wechatFocused),
                )
            )

            // 6-step primary + customer identity verification (matches event 381: verified=true, newMessage=false)
            assertEquals(
                "need_primary_me_tab",
                g.startContactVerificationFlow(
                    role = ContactVerificationRole.CUSTOMER,
                    targetDisplayName = "林女士",
                    nowMs = baseMs,
                    expectedStableContactId = "wxid_cust_lin",
                ).step,
            )
            val flowId = g.currentPendingVerificationFlowId()
            val epoch = g.currentContactVerificationEpoch()
            val scope = ProjectionScopeSignals(
                projectionSessionId = "proj_replay_$baseMs",
                userChoiceConfigUsed = true,
                callbackRegistered = true,
                projectionActive = true,
                projectionStopped = false,
                capturedContentVisible = true,
                occludedVisibilityDropObserved = true,
                unexpectedResizeObserved = false,
                systemAppSelectorSucceeded = true,
                selectorBackedOut = false,
                selectorActivityName = ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY,
                selectorPromptFlowId = flowId,
                selectorPromptEpoch = epoch,
                visibilityCallbackCount = 1,
                targetDisappearedObserved = false,
            )
            val baseEnv = ContinuityEnvironmentSnapshot(
                nowMs = baseMs + 20L,
                flowId = flowId,
                role = ContactVerificationRole.CUSTOMER,
                epoch = epoch,
                bindingSnapshot = WeChatBindingSnapshot(
                    subscriptionId = "sub_selector_replay",
                    bindingVersion = 7,
                    managedProfileActive = true,
                ),
                scopeSignals = scope,
                observedPkg = WECHAT_PACKAGE,
                reportedWindowId = winId,
                visibleWindows = listOf(wechatFocused),
            )
            assertTrue(g.beginContinuityContactVerification("proj_replay_$baseMs", baseMs + 10L, nowMs = baseMs + 20L).ok)
            val meTabBlocks = listOf(
                OcrLineBlock("客服主号", intArrayOf(220, 140, 560, 210)),
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 215, 760, 265)),
                OcrLineBlock("服务", intArrayOf(140, 420, 290, 470)),
                OcrLineBlock("收藏", intArrayOf(140, 520, 290, 570)),
                OcrLineBlock("微信", intArrayOf(70, 900, 190, 960)),
                OcrLineBlock("通讯录", intArrayOf(320, 900, 460, 960)),
                OcrLineBlock("发现", intArrayOf(560, 900, 700, 960)),
                OcrLineBlock("我", intArrayOf(800, 900, 920, 960)),
            )
            val chatInfoBlocks = listOf(
                OcrLineBlock("聊天信息", intArrayOf(120, 55, 360, 105)),
                OcrLineBlock("林女士", intArrayOf(100, 180, 240, 225)),
                OcrLineBlock("查找聊天内容", intArrayOf(100, 360, 420, 410)),
                OcrLineBlock("消息免打扰", intArrayOf(100, 480, 380, 530)),
                OcrLineBlock("置顶聊天", intArrayOf(100, 560, 340, 610)),
            )
            val profileBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(260, 160, 560, 220)),
                OcrLineBlock("昵称：林女士", intArrayOf(260, 222, 580, 240)),
                OcrLineBlock("微信号：wxid_cust_lin", intArrayOf(260, 242, 760, 290)),
                OcrLineBlock("设置备注和标签", intArrayOf(100, 420, 480, 470)),
                OcrLineBlock("朋友权限", intArrayOf(100, 500, 340, 550)),
                OcrLineBlock("发消息", intArrayOf(360, 690, 640, 750)),
            )
            assertTrue(g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.LauncherUI"), meTabBlocks, nowMs = baseMs + 20L).ok)
            assertTrue(g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = baseMs + 30L), chatBlocks, nowMs = baseMs + 30L).ok)
            assertTrue(g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 72, visibleWindows = listOf(wechatFocused.copy(windowId = 72)), nowMs = baseMs + 40L), chatInfoBlocks, nowMs = baseMs + 40L).ok)
            assertTrue(g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 73, visibleWindows = listOf(wechatFocused.copy(windowId = 73)), nowMs = baseMs + 50L), profileBlocks, nowMs = baseMs + 50L).ok)
            assertTrue(g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 72, visibleWindows = listOf(wechatFocused.copy(windowId = 72)), nowMs = baseMs + 60L), chatInfoBlocks, nowMs = baseMs + 60L).ok)
            val s6 = g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = baseMs + 70L), chatBlocks, nowMs = baseMs + 70L)
            assertTrue(s6.verified)
            assertNotNull(
                g.confirmServerContactVerification(
                    localVerificationId = s6.verificationResult!!.session!!.verificationId,
                    serverVerificationId = "cv_replay_srv_$baseMs",
                    subscriptionId = "sub_selector_replay",
                    bindingVersion = 7,
                    nowMs = baseMs + 80L,
                )
            )

            // User taps 接待 (live_baseline / live_increment) -> bridge(24) -> sys(26, 27) -> EXPECTED_PRIMARY transient
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = winId, nowMs = baseMs + 100L, ocrMode = mode)
            if (withBridge) {
                assertTrue(WeChatIsolationController.confirmOcrConsentActivityWindow(windowId = 24, nowMs = baseMs + 200L))
            }
            if (sysWindowCount >= 1) {
                g.onForegroundOrWindowChanged(picker.pkg, "MediaProjectionPermissionActivity", 26, baseMs + 250L)
            }
            if (sysWindowCount >= 2) {
                if (useRealAppSelector) {
                    g.onForegroundOrWindowChanged(
                        pkg = picker.pkg,
                        activity = ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY,
                        windowId = 27,
                        nowMs = baseMs + 300L,
                    )
                    if (followWithSameWindowBlankActivity) {
                        g.onWindowObservation(
                            WindowObservationInput(
                                pkg = picker.pkg,
                                activity = "",
                                windowTitle = "选择要共享的应用",
                                windowId = 27,
                                nowMs = baseMs + 350L,
                                visibleWindows = listOf(
                                    VisibleWindowMeta(
                                        pkg = picker.pkg,
                                        windowTitle = "选择要共享的应用",
                                        windowId = 27,
                                        isFocused = true,
                                        isActive = true,
                                        rootReadable = true,
                                    ),
                                    wechatFocused,
                                ),
                            )
                        )
                    }
                } else {
                    g.onForegroundOrWindowChanged(
                        pkg = picker.pkg,
                        activity = secondPromptActivity,
                        windowId = 27,
                        nowMs = baseMs + 300L,
                        windowTitle = if (secondPromptActivity == "android.app.Dialog") "共享单个应用" else "",
                        projectionControlsPresent = secondPromptActivity == "android.app.Dialog",
                    )
                }
            }
            val dec = g.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    windowTitle = "微信",
                    windowId = winId,
                    nowMs = baseMs + 400L,
                    visibleWindows = listOf(unreadablePrimary),
                )
            )
            assertEquals("OCR_CONSENT_SUSPENDED", dec.errorCode)
            return g.currentPendingConsentSessionId()
        }

        try {
            // 1. Exact f06320b failure replay -> MUST now preserve restricted suspension within 25s limit
            //    while disabling business ops, and recover to BASELINE_SET / ACTIVE upon RESULT_OK + same primary WeChat + same customer!
            for ((idx, mode) in listOf("live_baseline", "live_increment").withIndex()) {
                val baseMs = 1_000_000L + idx * 100_000L
                val sid = setupVerifiedCustomerAndStartLiveSelector(baseMs, mode = mode)
                assertTrue(sid > 0L)
                val g = WeChatIsolationController.engine

                // During single-app selection: original WeChat disappears & probe yields vis=0, unread=0 (clean empty sample).
                val emptyPrecond = AgentAccessibilityService.combinePreResultWindowProbeSamples(
                    metasBefore = emptyList(),
                    fgPkg = "",
                    fgTitle = "",
                    fgWinId = -1,
                    metasAfter = emptyList(),
                )
                val nowClock = AtomicLong(baseMs + 700L)
                val step1 = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = { emptyPrecond },
                    clockMs = { nowClock.get() },
                    expectedConsentSessionId = sid,
                )
                assertTrue("$mode vis=0 clean selector wait must succeed", step1.ok)

                // Past 1500ms (+2s, +5s, +8s, still < 25s total deadline): restricted suspension stays alive, business stays disabled!
                for (tOffset in listOf(2_000L, 5_000L, 8_000L)) {
                    nowClock.set(baseMs + tOffset)
                    assertTrue("$mode must stay suspended at +$tOffset", g.hasActiveOcrConsentSuspension(nowClock.get()))
                    assertFalse("$mode primary must stay revoked during selector wait", g.isOcrPrimaryVerified())
                    assertNull("$mode contact must stay revoked during selector wait", g.getActiveVerifiedContact(nowClock.get()))
                    assertFalse("$mode screenshot must be blocked", g.checkScreenshotAllowed(nowClock.get()).allowed)
                    assertFalse("$mode action must be blocked", g.checkActionAllowed(org.json.JSONObject().put("type", "click"), nowClock.get()).allowed)
                    // Monitor continues polling safely while vis=0 persists
                    val pollStep = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                        controller = WeChatIsolationController,
                        isUnlocked = { true },
                        preconditionProvider = { emptyPrecond },
                        clockMs = { nowClock.get() },
                        expectedConsentSessionId = sid,
                    )
                    assertTrue("$mode continued vis=0 poll at +$tOffset must succeed", pollStep.ok)
                }

                // RESULT_OK arrives at +8_200ms -> registers cleanly, settles & returns to SAME primary WeChat(23) + SAME customer!
                nowClock.set(baseMs + 8_200L)
                assertEquals(
                    sid,
                    WeChatIsolationController.noteLiveOcrSystemConsentResult(
                        ocrMode = mode,
                        ownWindowId = 24,
                        nowMs = nowClock.get(),
                        expectedConsentSessionId = sid,
                    ),
                )
                assertTrue(
                    WeChatIsolationController.noteLiveOcrForegroundServiceEntered(
                        expectedConsentSessionId = sid,
                        ocrMode = mode,
                        nowMs = baseMs + 8_240L,
                    )
                )
                runBlocking {
                    var capClock = baseMs + 8_260L
                    val out = AgentForegroundService.runBoundedLiveTransientSettleAndCapture(
                        controller = WeChatIsolationController,
                        isUnlocked = { true },
                        preconditionProvider = {
                            capClock += 20L
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true,
                                pkg = WECHAT_PACKAGE,
                                windowTitle = "微信",
                                windowId = winId,
                                visibleWindows = listOf(wechatFocused),
                                osWindowUserMatchPrimary = true,
                            )
                        },
                        clockMs = { capClock },
                        expectedConsentSessionId = sid,
                        ocrMode = mode,
                        settleSliceMs = listOf(1L),
                        captureWaitProbeDelaysMs = listOf(1L),
                    ) { stopProbe ->
                        AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                            controller = WeChatIsolationController,
                            preconditionProvider = {
                                AgentAccessibilityService.OcrWindowPrecondition(
                                    ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = winId,
                                    visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                                )
                            },
                            clockMs = { capClock + 10L },
                            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                            timingSite = WeChatGuardEngine.LiveTimingSite.BEFORE_CAPTURE_1,
                            expectedWindowId = winId,
                            expectedConsentSessionId = sid,
                            expectedOcrMode = mode,
                        )
                        stopProbe()
                        AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                            controller = WeChatIsolationController,
                            preconditionProvider = {
                                AgentAccessibilityService.OcrWindowPrecondition(
                                    ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = winId,
                                    visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                                )
                            },
                            clockMs = { capClock + 20L },
                            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE,
                            timingSite = WeChatGuardEngine.LiveTimingSite.AFTER_CAPTURE,
                            expectedWindowId = winId,
                            expectedConsentSessionId = sid,
                            expectedOcrMode = mode,
                        )
                        "OK"
                    }
                    assertEquals("OK", out)
                }
                val evalNow = baseMs + 8_400L
                assertTrue(
                    WeChatIsolationController.restoreOcrConsentIfMatching(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = winId,
                        osWindowUserMatchPrimary = true,
                        nowMs = evalNow,
                        visibleWindows = listOf(wechatFocused),
                    )
                )
                assertTrue(g.isOcrPrimaryVerified())
                assertNotNull(g.getActiveVerifiedContact(evalNow))
                if (mode == "live_baseline") {
                    val baselineRes = WeChatIsolationController.enableLiveReceptionFromOcr(
                        ocrBlocks = chatBlocks,
                        windowInput = WindowObservationInput(
                            pkg = WECHAT_PACKAGE,
                            windowTitle = "微信",
                            windowId = winId,
                            visibleWindows = listOf(wechatFocused),
                            nowMs = evalNow,
                        ),
                        guardDecision = g.checkScreenshotAllowed(evalNow),
                        wsOnline = true,
                        screenUnlocked = true,
                        explicitOneTimeUserConsent = true,
                    )
                    assertEquals(LiveReceptionStatus.ACTIVE, baselineRes.status)
                    assertEquals(if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=BASELINE result=OK detail=BASELINE_SET" else "", baselineRes.debugDiagnostic)
                }
                val timingDiag = g.formatLiveTimingDiagnostic(debugEnabled = true)
                assertTrue(timingDiag, timingDiag.contains("result_cb=RESULT_OK"))
                assertTrue(timingDiag, timingDiag.contains("reg_fail=NONE"))
                assertTrue(timingDiag, timingDiag.contains("timeout_phase=NONE"))
            }

            // 2. Negative: Missing bridge (own_reg=false) or missing system selector (sys_cnt=0) cannot sample at all;
            //    permissionOnly (single MediaProjectionPermissionActivity), twoPrompts (two permission prompts),
            //    and fuzzy Dialog title CAN briefly recheck within 1500ms, but empty vis=0 MUST NOT clear timer
            //    or enter extended wait and MUST expire strictly after 1500ms!
            data class MissingSelectorCase(
                val label: String,
                val withBridge: Boolean,
                val sysWindowCount: Int,
                val useRealAppSelector: Boolean,
                val secondPromptActivity: String = "MediaProjectionPermissionActivity",
                val expectShortRecheckSampling: Boolean,
            )
            val missingSelectorCases = listOf(
                MissingSelectorCase("no_bridge", withBridge = false, sysWindowCount = 2, useRealAppSelector = true, expectShortRecheckSampling = false),
                MissingSelectorCase("no_sys", withBridge = true, sysWindowCount = 0, useRealAppSelector = false, expectShortRecheckSampling = false),
                MissingSelectorCase("permissionOnly", withBridge = true, sysWindowCount = 1, useRealAppSelector = false, expectShortRecheckSampling = true),
                MissingSelectorCase("twoPrompts", withBridge = true, sysWindowCount = 2, useRealAppSelector = false, secondPromptActivity = "MediaProjectionPermissionActivity", expectShortRecheckSampling = true),
                MissingSelectorCase("dialogTitleOnly", withBridge = true, sysWindowCount = 2, useRealAppSelector = false, secondPromptActivity = "android.app.Dialog", expectShortRecheckSampling = true),
            )
            missingSelectorCases.forEachIndexed { idx, c ->
                val baseMs = 1_300_000L + idx * 50_000L
                val sid = setupVerifiedCustomerAndStartLiveSelector(
                    baseMs = baseMs,
                    withBridge = c.withBridge,
                    sysWindowCount = c.sysWindowCount,
                    useRealAppSelector = c.useRealAppSelector,
                    secondPromptActivity = c.secondPromptActivity,
                )
                val g = WeChatIsolationController.engine
                val emptyPrecond = AgentAccessibilityService.combinePreResultWindowProbeSamples(emptyList(), "", "", -1, emptyList())
                val res = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = { emptyPrecond },
                    clockMs = { baseMs + 700L },
                    expectedConsentSessionId = sid,
                )
                assertEquals("${c.label} short-recheck eligibility", c.expectShortRecheckSampling, res.eligible)
                assertFalse("${c.label} must not enter system wait on empty", res.clearedToSystemWait)
                assertFalse("${c.label} must not enter primary return on empty", res.clearedToPrimaryReturn)
                val directRes = g.confirmLivePreResultWaitingWindowIfMatching(
                    pkg = "",
                    windowId = -1,
                    visibleWindows = emptyList(),
                    expectedConsentSessionId = sid,
                    sampleStartedAtMs = baseMs + 700L,
                    nowMs = baseMs + 710L,
                )
                assertEquals("${c.label} direct pre-result recheck eligibility", c.expectShortRecheckSampling, directRes.eligible)
                assertFalse("${c.label} direct check must not clear system wait on empty", directRes.clearedToSystemWait)
                // Short-term 1500ms protection remains alive before 1500ms, then expires strictly after 1500ms (e.g. +8100ms)
                assertTrue("${c.label} short-term protection holds within 1500ms", g.hasActiveOcrConsentSuspension(baseMs + 900L))
                assertEquals("${c.label} short-recheck eligibility before 1500ms", c.expectShortRecheckSampling, g.isLivePreResultTransientRecheckEligible(sid, baseMs + 900L))
                assertFalse("${c.label} must expire after 1500ms", g.hasActiveOcrConsentSuspension(baseMs + 1_901L))
                assertFalse("${c.label} must not stay eligible after 1500ms", g.isLivePreResultTransientRecheckEligible(sid, baseMs + 1_901L))
                assertFalse("${c.label} must stay expired at +8100ms", g.hasActiveOcrConsentSuspension(baseMs + 8_500L))
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 8_525L, expectedConsentSessionId = sid))
                assertFalse(
                    "${c.label} must never restore after expiry",
                    WeChatIsolationController.restoreOcrConsentIfMatching(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = winId,
                        osWindowUserMatchPrimary = true,
                        nowMs = baseMs + 8_600L,
                        visibleWindows = listOf(wechatFocused),
                    )
                )
            }

            // 2b. Prompt-only (permissionOnly / dialogTitleOnly without AppSelector) retains 1500ms short foreground recheck:
            //     readable primary return, readable confirmed prompt return (without granting vis=0 wait), benign 2-window overlap, and immediate anomaly rejection!
            run {
                // Readable sole primary WeChat during permissionOnly recovers transient wait cleanly
                val basePrim = 1_450_000L
                val sidPrim = setupVerifiedCustomerAndStartLiveSelector(
                    baseMs = basePrim,
                    withBridge = true,
                    sysWindowCount = 1,
                    useRealAppSelector = false,
                )
                val g = WeChatIsolationController.engine
                val primRes = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = true,
                            pkg = WECHAT_PACKAGE,
                            windowTitle = "微信",
                            windowId = winId,
                            visibleWindows = listOf(wechatFocused),
                            osWindowUserMatchPrimary = true,
                        )
                    },
                    clockMs = { basePrim + 700L },
                    expectedConsentSessionId = sidPrim,
                )
                assertTrue(primRes.ok && primRes.eligible && primRes.clearedToPrimaryReturn)
                assertFalse(g.isOcrPrimaryVerified())
                assertTrue(g.hasActiveOcrConsentSuspension(basePrim + 2_500L))
                assertEquals(sidPrim, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = basePrim + 3_000L, expectedConsentSessionId = sidPrim))
                assertTrue(WeChatIsolationController.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", winId, osWindowUserMatchPrimary = true, nowMs = basePrim + 3_100L, visibleWindows = listOf(wechatFocused)))

                // Readable confirmed permission prompt clears transient to SUSPENDED_SYSTEM_PROMPT,
                // yet subsequent vis=0 still expires in 1500ms because no AppSelector was confirmed!
                val basePrompt = 1_460_000L
                val sidPrompt = setupVerifiedCustomerAndStartLiveSelector(
                    baseMs = basePrompt,
                    withBridge = true,
                    sysWindowCount = 1,
                    useRealAppSelector = false,
                )
                val promptWin = VisibleWindowMeta(
                    pkg = "com.android.systemui",
                    windowTitle = "",
                    windowId = 26,
                    isFocused = true,
                    isActive = true,
                    rootReadable = true,
                )
                val promptRes = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = true,
                            pkg = "com.android.systemui",
                            windowId = 26,
                            visibleWindows = listOf(promptWin),
                            observedActivity = "MediaProjectionPermissionActivity",
                        )
                    },
                    clockMs = { basePrompt + 700L },
                    expectedConsentSessionId = sidPrompt,
                )
                assertTrue(promptRes.ok && promptRes.eligible && promptRes.clearedToSystemWait)
                // Subsequent unreadable -> vis=0 still cannot enter extended wait without AppSelector
                val decAfterPrompt = g.onWindowObservation(
                    WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = winId,
                        nowMs = basePrompt + 1_000L,
                        visibleWindows = listOf(unreadablePrimary),
                    )
                )
                assertEquals("OCR_CONSENT_SUSPENDED", decAfterPrompt.errorCode)
                val emptyAfterPrompt = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = { AgentAccessibilityService.combinePreResultWindowProbeSamples(emptyList(), "", "", -1, emptyList()) },
                    clockMs = { basePrompt + 1_300L },
                    expectedConsentSessionId = sidPrompt,
                )
                assertTrue(emptyAfterPrompt.ok && emptyAfterPrompt.shouldContinue)
                assertFalse(g.hasActiveOcrConsentSuspension(basePrompt + 2_501L))

                // Prompt-only benign 2-window overlap keeps 1500ms wait, while foreign/multi/clone anomalies reject immediately!
                val wxBg = wechatFocused.copy(isFocused = false, isActive = false)
                val promptOverlapRes = setupVerifiedCustomerAndStartLiveSelector(
                    baseMs = 1_470_000L,
                    withBridge = true,
                    sysWindowCount = 1,
                    useRealAppSelector = false,
                ).let { sidOv ->
                    AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                        controller = WeChatIsolationController,
                        isUnlocked = { true },
                        preconditionProvider = {
                            AgentAccessibilityService.combinePreResultWindowProbeSamples(
                                metasBefore = listOf(promptWin, wxBg),
                                fgPkg = WECHAT_PACKAGE,
                                fgTitle = "微信",
                                fgWinId = winId,
                                metasAfter = listOf(promptWin, wxBg),
                            )
                        },
                        clockMs = { 1_470_700L },
                        expectedConsentSessionId = sidOv,
                    )
                }
                assertTrue(promptOverlapRes.ok && promptOverlapRes.eligible && promptOverlapRes.shouldContinue)
                assertFalse(promptOverlapRes.clearedToSystemWait)
                assertFalse(g.hasActiveOcrConsentSuspension(1_471_901L))

                val sidBadPrompt = setupVerifiedCustomerAndStartLiveSelector(
                    baseMs = 1_480_000L,
                    withBridge = true,
                    sysWindowCount = 1,
                    useRealAppSelector = false,
                )
                val badPromptOut = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { true },
                    preconditionProvider = {
                        AgentAccessibilityService.OcrWindowPrecondition(
                            ok = false,
                            pkg = "com.android.settings",
                            windowId = 90,
                            visibleWindows = listOf(VisibleWindowMeta(pkg = "com.android.settings", windowId = 90, isFocused = true, rootReadable = true)),
                        )
                    },
                    clockMs = { 1_480_700L },
                    expectedConsentSessionId = sidBadPrompt,
                )
                assertFalse(badPromptOut.ok)
                assertTrue(badPromptOut.eligible)
                assertFalse(g.hasActiveOcrConsentSuspension(1_480_750L))
            }

            // 3. Negative: Foreign app switch, unknown overlay, blocked SystemUI, clone, screen lock during vis=0 wait -> immediate reject!
            val riskPayloads = listOf(
                "switch_app_fg" to Pair(
                    true,
                    AgentAccessibilityService.combinePreResultWindowProbeSamples(
                        emptyList(), "com.android.settings", "设置", 90, emptyList(),
                    )
                ),
                "unknown_unregistered_id_on_empty" to Pair(
                    true,
                    AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "", windowId = 999, visibleWindows = emptyList(),
                    )
                ),
                "blocked_systemui_shade" to Pair(
                    true,
                    AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "com.android.systemui", windowId = 27,
                        observedActivity = "NotificationShadeDialog", visibleWindows = emptyList(),
                    )
                ),
                "unknown_overlay_win" to Pair(
                    true,
                    AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = "", windowId = 95,
                        visibleWindows = listOf(VisibleWindowMeta(pkg = "", windowId = 95, rootReadable = false)),
                    )
                ),
                "clone_window" to Pair(
                    true,
                    AgentAccessibilityService.OcrWindowPrecondition(
                        ok = false, pkg = WECHAT_PACKAGE, windowId = winId,
                        visibleWindows = listOf(wechatFocused.copy(osWindowUserMatchPrimary = false)),
                    )
                ),
                "locked" to Pair(false, AgentAccessibilityService.OcrWindowPrecondition(ok = true)),
            )
            riskPayloads.forEachIndexed { idx, (label, pair) ->
                val baseMs = 1_500_000L + idx * 50_000L
                val sid = setupVerifiedCustomerAndStartLiveSelector(baseMs)
                val g = WeChatIsolationController.engine
                val emptyPrecond = AgentAccessibilityService.combinePreResultWindowProbeSamples(emptyList(), "", "", -1, emptyList())
                assertTrue(
                    AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                        controller = WeChatIsolationController,
                        isUnlocked = { true },
                        preconditionProvider = { emptyPrecond },
                        clockMs = { baseMs + 700L },
                        expectedConsentSessionId = sid,
                    ).ok
                )
                // At +2500ms (during vis=0 restricted wait), risk occurs -> immediately intercepted!
                val riskStep = AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                    controller = WeChatIsolationController,
                    isUnlocked = { pair.first },
                    preconditionProvider = { pair.second },
                    clockMs = { baseMs + 2_500L },
                    expectedConsentSessionId = sid,
                )
                assertFalse("$label must reject during selector wait", riskStep.ok)
                assertFalse("$label must destroy suspension", g.hasActiveOcrConsentSuspension(baseMs + 2_550L))
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 2_600L, expectedConsentSessionId = sid))
            }

            // 4. Negative: Cancel, Total 25s Expiry, Stale Callback, Wrong Return Window, Wrong Customer, Empty Restore after RESULT_OK
            // 4a. Cancel during vis=0 wait
            run {
                val baseMs = 1_900_000L
                val sid = setupVerifiedCustomerAndStartLiveSelector(baseMs)
                val g = WeChatIsolationController.engine
                val emptyPrecond = AgentAccessibilityService.combinePreResultWindowProbeSamples(emptyList(), "", "", -1, emptyList())
                assertTrue(
                    AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                        controller = WeChatIsolationController,
                        isUnlocked = { true },
                        preconditionProvider = { emptyPrecond },
                        clockMs = { baseMs + 700L },
                        expectedConsentSessionId = sid,
                    ).ok
                )
                WeChatIsolationController.noteLiveOcrSystemConsentCancelledOrEmpty("live_baseline", expectedConsentSessionId = sid)
                assertTrue(WeChatIsolationController.cancelOcrConsentSuspensionIfMatching(expectedConsentSessionId = sid))
                assertFalse(g.hasActiveOcrConsentSuspension(baseMs + 2_000L))
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 2_100L, expectedConsentSessionId = sid))
            }

            // 4b. Total 25s deadline NEVER extended (expires at createdAt + 25_001 = base + 25_101L)
            run {
                val baseMs = 2_000_000L
                val sid = setupVerifiedCustomerAndStartLiveSelector(baseMs)
                val g = WeChatIsolationController.engine
                val emptyPrecond = AgentAccessibilityService.combinePreResultWindowProbeSamples(emptyList(), "", "", -1, emptyList())
                assertTrue(
                    AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                        controller = WeChatIsolationController,
                        isUnlocked = { true },
                        preconditionProvider = { emptyPrecond },
                        clockMs = { baseMs + 700L },
                        expectedConsentSessionId = sid,
                    ).ok
                )
                assertTrue(g.hasActiveOcrConsentSuspension(baseMs + 25_100L))
                assertFalse(g.hasActiveOcrConsentSuspension(baseMs + 25_101L))
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 25_200L, expectedConsentSessionId = sid))
            }

            // 4c. Stale callback from previous session must not hijack or cancel newer session
            run {
                val sidOld = setupVerifiedCustomerAndStartLiveSelector(2_100_000L)
                val sidNew = setupVerifiedCustomerAndStartLiveSelector(2_110_000L)
                assertTrue(sidNew > sidOld)
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = 2_110_800L, expectedConsentSessionId = sidOld))
                assertFalse(WeChatIsolationController.cancelOcrConsentSuspensionIfMatching(expectedConsentSessionId = sidOld))
                assertTrue(WeChatIsolationController.engine.hasActiveOcrConsentSuspension(2_110_850L))
            }

            // 4d. Premature restore BEFORE RESULT_OK MUST fail & block resurrection;
            //     After RESULT_OK: empty, dialog, unfocused, clone/user-mismatch, changed window, or wrong customer MUST fail!
            run {
                val baseMs = 2_150_000L
                val sid = setupVerifiedCustomerAndStartLiveSelector(baseMs)
                val emptyPrecond = AgentAccessibilityService.combinePreResultWindowProbeSamples(emptyList(), "", "", -1, emptyList())
                assertTrue(
                    AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                        controller = WeChatIsolationController,
                        isUnlocked = { true },
                        preconditionProvider = { emptyPrecond },
                        clockMs = { baseMs + 700L },
                        expectedConsentSessionId = sid,
                    ).ok
                )
                // Premature restore with clean focused primary WeChat BEFORE RESULT_OK -> MUST fail!
                assertFalse(
                    WeChatIsolationController.restoreOcrConsentIfMatching(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = winId,
                        osWindowUserMatchPrimary = true,
                        nowMs = baseMs + 8_200L,
                        visibleWindows = listOf(wechatFocused),
                    )
                )
                assertFalse(WeChatIsolationController.engine.isOcrPrimaryVerified())
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 8_225L, expectedConsentSessionId = sid))
            }

            for ((label, badTarget) in listOf(
                "dialog_primary" to listOf(wechatFocused.copy(isDialog = true)),
                "unfocused_primary" to listOf(wechatFocused.copy(isFocused = false)),
                "clone_user_mismatch" to listOf(wechatFocused.copy(osWindowUserMatchPrimary = false)),
                "empty_restore" to emptyList(),
            )) {
                val baseMs = 2_200_000L + label.hashCode().and(0xfff) * 10_000L
                val sid = setupVerifiedCustomerAndStartLiveSelector(baseMs)
                val emptyPrecond = AgentAccessibilityService.combinePreResultWindowProbeSamples(emptyList(), "", "", -1, emptyList())
                assertTrue(
                    AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                        controller = WeChatIsolationController,
                        isUnlocked = { true },
                        preconditionProvider = { emptyPrecond },
                        clockMs = { baseMs + 700L },
                        expectedConsentSessionId = sid,
                    ).ok
                )
                assertEquals(sid, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 8_200L, expectedConsentSessionId = sid))
                assertFalse(
                    "$label restore must reject",
                    WeChatIsolationController.restoreOcrConsentIfMatching(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = winId,
                        osWindowUserMatchPrimary = badTarget.singleOrNull()?.osWindowUserMatchPrimary ?: true,
                        nowMs = baseMs + 8_300L,
                        visibleWindows = badTarget,
                    )
                )
            }

            run {
                val baseMs = 2_300_000L
                val sid = setupVerifiedCustomerAndStartLiveSelector(baseMs)
                val emptyPrecond = AgentAccessibilityService.combinePreResultWindowProbeSamples(emptyList(), "", "", -1, emptyList())
                assertTrue(
                    AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                        controller = WeChatIsolationController,
                        isUnlocked = { true },
                        preconditionProvider = { emptyPrecond },
                        clockMs = { baseMs + 700L },
                        expectedConsentSessionId = sid,
                    ).ok
                )
                assertEquals(sid, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 8_200L, expectedConsentSessionId = sid))
                // Changed WeChat windowId=44 -> MUST reject!
                assertFalse(
                    WeChatIsolationController.restoreOcrConsentIfMatching(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = 44,
                        osWindowUserMatchPrimary = true,
                        nowMs = baseMs + 8_300L,
                        visibleWindows = listOf(wechatFocused.copy(windowId = 44)),
                    )
                )
            }

            run {
                val baseMs = 2_400_000L
                val sid = setupVerifiedCustomerAndStartLiveSelector(baseMs)
                val g = WeChatIsolationController.engine
                val emptyPrecond = AgentAccessibilityService.combinePreResultWindowProbeSamples(emptyList(), "", "", -1, emptyList())
                assertTrue(
                    AgentForegroundService.probeLivePreResultWaitingWindowOnce(
                        controller = WeChatIsolationController,
                        isUnlocked = { true },
                        preconditionProvider = { emptyPrecond },
                        clockMs = { baseMs + 700L },
                        expectedConsentSessionId = sid,
                    ).ok
                )
                assertEquals(sid, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 8_200L, expectedConsentSessionId = sid))
                val evalNow = baseMs + 8_300L
                assertTrue(
                    WeChatIsolationController.restoreOcrConsentIfMatching(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = winId,
                        osWindowUserMatchPrimary = true,
                        nowMs = evalNow,
                        visibleWindows = listOf(wechatFocused),
                    )
                )
                // Different customer chat screen ("陈先生" instead of verified "林女士") -> MUST reject baseline!
                val wrongCustomerRes = WeChatIsolationController.enableLiveReceptionFromOcr(
                    ocrBlocks = wrongCustomerChatBlocks,
                    windowInput = WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = winId,
                        visibleWindows = listOf(wechatFocused),
                        nowMs = evalNow,
                    ),
                    guardDecision = g.checkScreenshotAllowed(evalNow),
                    wsOnline = true,
                    screenUnlocked = true,
                    explicitOneTimeUserConsent = true,
                )
                assertNotEquals(LiveReceptionStatus.ACTIVE, wrongCustomerRes.status)
            }

            // 5. AgentAccessibilityService read-only inspection & non-app SystemUI selector inclusion checks
            run {
                val baseMs = 2_500_000L
                setupVerifiedCustomerAndStartLiveSelector(baseMs)
                val g = WeChatIsolationController.engine
                // Read-only check past 1500ms does NOT mutate or discard pending snapshot!
                assertTrue(g.hasPendingOcrConsentSnapshotReadOnly(baseMs + 2_000L))
                assertTrue(g.isConfirmedOcrProjectionWindowId(27))
                assertFalse(g.isConfirmedOcrProjectionWindowId(999))
                assertTrue(
                    AgentAccessibilityService.shouldIncludeNonAppSystemUiWindowForConsentInspection(
                        hasPendingConsentSnapshot = true,
                        pkg = "com.android.systemui",
                        windowId = 27,
                        windowTitle = "",
                        isFocused = true,
                        isConfirmedProjectionWindow = true,
                    )
                )
                assertFalse(
                    AgentAccessibilityService.shouldIncludeNonAppSystemUiWindowForConsentInspection(
                        hasPendingConsentSnapshot = true,
                        pkg = "com.android.systemui",
                        windowId = 27,
                        windowTitle = "notification shade",
                        isFocused = true,
                        isConfirmedProjectionWindow = true,
                    )
                )
                assertFalse(
                    AgentAccessibilityService.shouldIncludeNonAppSystemUiWindowForConsentInspection(
                        hasPendingConsentSnapshot = true,
                        pkg = "com.android.settings",
                        windowId = 27,
                        windowTitle = "",
                        isFocused = true,
                        isConfirmedProjectionWindow = false,
                    )
                )
                // Unconfirmed active/focused non-app occlusions MUST NOT be filtered out into a fake empty vis=0 scene
                assertTrue(
                    AgentAccessibilityService.shouldIncludeUnconfirmedNonAppOcclusionForConsentInspection(
                        hasPendingConsentSnapshot = true,
                        pkg = "com.android.systemui",
                        isFocused = true,
                        isActive = true,
                    )
                )
                assertTrue(
                    AgentAccessibilityService.shouldIncludeUnconfirmedNonAppOcclusionForConsentInspection(
                        hasPendingConsentSnapshot = true,
                        pkg = "org.example.overlay",
                        isFocused = false,
                        isActive = true,
                    )
                )
                assertTrue(
                    AgentAccessibilityService.shouldIncludeUnconfirmedNonAppOcclusionForConsentInspection(
                        hasPendingConsentSnapshot = true,
                        pkg = "",
                        isFocused = true,
                        isActive = false,
                    )
                )
                // Non-focused/non-active SystemUI bars and non-focused own FloatingBall remain excluded
                assertFalse(
                    AgentAccessibilityService.shouldIncludeUnconfirmedNonAppOcclusionForConsentInspection(
                        hasPendingConsentSnapshot = true,
                        pkg = "com.android.systemui",
                        isFocused = false,
                        isActive = false,
                    )
                )
                assertFalse(
                    AgentAccessibilityService.shouldIncludeUnconfirmedNonAppOcclusionForConsentInspection(
                        hasPendingConsentSnapshot = true,
                        pkg = AgentAccessibilityService.OWN_PACKAGE,
                        isFocused = false,
                        isActive = true,
                    )
                )
            }
        } finally {
            WeChatIsolationController.liveEngine.resetSession("selector_replay_cleanup")
            WeChatIsolationController.engine.updateConfig(WeChatIsolationConfig())
            WeChatIsolationController.engine.resetAllVerificationForManagedChange()
        }
    }

    @Test
    fun testAgentAccessibilityServicePassiveProbeEliminatesStaleWeChatTearingDuringBridgeTransition() {
        val unregFocused = VisibleWindowMeta(
            pkg = "",
            windowTitle = "",
            windowId = 26,
            isFocused = true,
            isActive = true,
            rootReadable = false,
        )
        val directPlan = AgentAccessibilityService.buildPassiveProbeObservationPlan(
            visibleMetas = listOf(unregFocused),
            hasAppWindows = false,
            hasActiveConsentSuspension = true,
        )
        assertFalse(directPlan.useOverlayObservation)
        assertTrue(directPlan.useDirectSuspendedWindowInput)
        assertEquals("", directPlan.pkg)
        assertEquals(26, directPlan.windowId)

        val readableSys = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowTitle = "",
            windowId = 26,
            isFocused = true,
            isActive = true,
            rootReadable = true,
        )
        val overlayPlan = AgentAccessibilityService.buildPassiveProbeObservationPlan(
            visibleMetas = listOf(readableSys),
            hasAppWindows = false,
            hasActiveConsentSuspension = true,
        )
        assertTrue(overlayPlan.useOverlayObservation)
        assertFalse(overlayPlan.useDirectSuspendedWindowInput)
        assertEquals("com.android.systemui", overlayPlan.pkg)
        assertEquals(26, overlayPlan.windowId)

        assertTrue(
            AgentAccessibilityService.shouldIncludeNonAppSystemUiWindowForConsentInspection(
                hasPendingConsentSnapshot = true,
                pkg = "com.android.systemui",
                windowId = 26,
                windowTitle = "",
                isFocused = true,
                isConfirmedProjectionWindow = false,
                projectionControlsPresent = true,
            )
        )
        assertFalse(
            AgentAccessibilityService.shouldIncludeNonAppSystemUiWindowForConsentInspection(
                hasPendingConsentSnapshot = true,
                pkg = "com.android.systemui",
                windowId = 26,
                windowTitle = "",
                isFocused = true,
                isConfirmedProjectionWindow = false,
                projectionControlsPresent = false,
            )
        )
        val (wxTitle, wxId) = AgentAccessibilityService.extractActiveWeChatWindowMeta(
            listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = 11, isFocused = true, isActive = true, rootReadable = true))
        )
        assertEquals("微信", wxTitle)
        assertEquals(11, wxId)
        val (noneTitle, noneId) = AgentAccessibilityService.extractActiveWeChatWindowMeta(listOf(unregFocused))
        assertEquals("", noneTitle)
        assertEquals(-1, noneId)
    }

    @Test
    fun testLiveBaselineBridgeToFirstSystemWindowRaceRecoversWithSameWindowProofAndSingleAppSelection() {
        val winId = 11
        val wechatFocused = VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = winId,
            isFocused = true,
            isActive = true,
            osWindowUserMatchPrimary = true,
            rootReadable = true,
        )
        val unreadablePrimary = VisibleWindowMeta(
            pkg = "",
            windowTitle = "",
            windowId = winId,
            isFocused = true,
            isActive = true,
            rootReadable = false,
        )
        val unregFirstSysFocused = VisibleWindowMeta(
            pkg = "",
            windowTitle = "",
            windowId = 26,
            isFocused = true,
            isActive = true,
            rootReadable = false,
        )
        val readableSysPrompt = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowTitle = "",
            windowId = 26,
            isFocused = true,
            isActive = true,
            rootReadable = true,
        )
        val readableSysSelector = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowTitle = "选择要共享的应用",
            windowId = 27,
            isFocused = true,
            isActive = true,
            rootReadable = true,
        )
        val chatBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(380, 60, 620, 110)),
            OcrLineBlock("15:10", intArrayOf(440, 170, 560, 205)),
            OcrLineBlock("历史消息一条", intArrayOf(150, 240, 640, 300), bubbleId = "b_h1", bubbleBoundsNorm = intArrayOf(130, 225, 660, 315), hasBubbleContainerProof = true),
            OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
        )

        fun setupVerifiedCustomerAndBridge(baseMs: Long, includeExpectedPrimaryBriefUnreadable: Boolean = false): Long {
            val g = WeChatIsolationController.engine
            WeChatIsolationController.liveEngine.resetSession("bridge_probe_reset")
            g.updateConfig(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    boundWechatId = "wxid_cs_primary",
                    subscriptionId = "sub_bridge_probe",
                    bindingVersion = 9,
                    managedProfileActive = true,
                )
            )
            g.resetAllVerificationForManagedChange()
            g.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
            g.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowTitle = "微信",
                    windowId = winId,
                    nowMs = baseMs,
                    visibleWindows = listOf(wechatFocused),
                )
            )
            assertEquals(
                "need_primary_me_tab",
                g.startContactVerificationFlow(
                    role = ContactVerificationRole.CUSTOMER,
                    targetDisplayName = "林女士",
                    nowMs = baseMs,
                    expectedStableContactId = "wxid_cust_lin",
                ).step,
            )
            val flowId = g.currentPendingVerificationFlowId()
            val epoch = g.currentContactVerificationEpoch()
            val scope = ProjectionScopeSignals(
                projectionSessionId = "proj_bp_$baseMs",
                userChoiceConfigUsed = true,
                callbackRegistered = true,
                projectionActive = true,
                projectionStopped = false,
                capturedContentVisible = true,
                occludedVisibilityDropObserved = true,
                unexpectedResizeObserved = false,
                systemAppSelectorSucceeded = true,
                selectorBackedOut = false,
                selectorActivityName = ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY,
                selectorPromptFlowId = flowId,
                selectorPromptEpoch = epoch,
                visibilityCallbackCount = 1,
                targetDisappearedObserved = false,
            )
            val baseEnv = ContinuityEnvironmentSnapshot(
                nowMs = baseMs + 20L,
                flowId = flowId,
                role = ContactVerificationRole.CUSTOMER,
                epoch = epoch,
                bindingSnapshot = WeChatBindingSnapshot(
                    subscriptionId = "sub_bridge_probe",
                    bindingVersion = 9,
                    managedProfileActive = true,
                ),
                scopeSignals = scope,
                observedPkg = WECHAT_PACKAGE,
                reportedWindowId = winId,
                visibleWindows = listOf(wechatFocused),
            )
            assertTrue(g.beginContinuityContactVerification("proj_bp_$baseMs", baseMs + 10L, nowMs = baseMs + 20L).ok)
            val meTabBlocks = listOf(
                OcrLineBlock("客服主号", intArrayOf(220, 140, 560, 210)),
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 215, 760, 265)),
                OcrLineBlock("服务", intArrayOf(140, 420, 290, 470)),
                OcrLineBlock("收藏", intArrayOf(140, 520, 290, 570)),
                OcrLineBlock("微信", intArrayOf(70, 900, 190, 960)),
                OcrLineBlock("通讯录", intArrayOf(320, 900, 460, 960)),
                OcrLineBlock("发现", intArrayOf(560, 900, 700, 960)),
                OcrLineBlock("我", intArrayOf(800, 900, 920, 960)),
            )
            val chatInfoBlocks = listOf(
                OcrLineBlock("聊天信息", intArrayOf(120, 55, 360, 105)),
                OcrLineBlock("林女士", intArrayOf(100, 180, 240, 225)),
                OcrLineBlock("查找聊天内容", intArrayOf(100, 360, 420, 410)),
                OcrLineBlock("消息免打扰", intArrayOf(100, 480, 380, 530)),
                OcrLineBlock("置顶聊天", intArrayOf(100, 560, 340, 610)),
            )
            val profileBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(260, 160, 560, 220)),
                OcrLineBlock("昵称：林女士", intArrayOf(260, 222, 580, 240)),
                OcrLineBlock("微信号：wxid_cust_lin", intArrayOf(260, 242, 760, 290)),
                OcrLineBlock("设置备注和标签", intArrayOf(100, 420, 480, 470)),
                OcrLineBlock("朋友权限", intArrayOf(100, 500, 340, 550)),
                OcrLineBlock("发消息", intArrayOf(360, 690, 640, 750)),
            )
            assertTrue(g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.LauncherUI"), meTabBlocks, nowMs = baseMs + 20L).ok)
            assertTrue(g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = baseMs + 30L), chatBlocks, nowMs = baseMs + 30L).ok)
            assertTrue(g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 72, visibleWindows = listOf(wechatFocused.copy(windowId = 72)), nowMs = baseMs + 40L), chatInfoBlocks, nowMs = baseMs + 40L).ok)
            assertTrue(g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 73, visibleWindows = listOf(wechatFocused.copy(windowId = 73)), nowMs = baseMs + 50L), profileBlocks, nowMs = baseMs + 50L).ok)
            assertTrue(g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 72, visibleWindows = listOf(wechatFocused.copy(windowId = 72)), nowMs = baseMs + 60L), chatInfoBlocks, nowMs = baseMs + 60L).ok)
            val s6 = g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = baseMs + 70L), chatBlocks, nowMs = baseMs + 70L)
            assertTrue(s6.verified)
            assertNotNull(
                g.confirmServerContactVerification(
                    localVerificationId = s6.verificationResult!!.session!!.verificationId,
                    serverVerificationId = "cv_bp_srv_$baseMs",
                    subscriptionId = "sub_bridge_probe",
                    bindingVersion = 9,
                    nowMs = baseMs + 80L,
                )
            )
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = winId, nowMs = baseMs + 100L, ocrMode = "live_baseline")
            assertTrue(WeChatIsolationController.confirmOcrConsentActivityWindow(windowId = 24, nowMs = baseMs + 150L))
            if (includeExpectedPrimaryBriefUnreadable) {
                val preBrief = g.onWindowObservation(
                    WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = winId,
                        nowMs = baseMs + 200L,
                        visibleWindows = listOf(unreadablePrimary),
                    )
                )
                assertEquals("OCR_CONSENT_SUSPENDED", preBrief.errorCode)
            }
            return g.currentPendingConsentSessionId()
        }

        try {
            // Case 1 & 2: Replay exact event 553 shape (direct BRIDGE_TO_SYSTEM_PENDING, and after EXPECTED_PRIMARY),
            // verify strict isolation during wait, same-window SystemUI confirmation, real single-app selector,
            // RESULT_OK, capture checks, restore on same primary window, and ACTIVE BASELINE_SET for same customer.
            for ((idx, withPrimaryBrief) in listOf(false, true).withIndex()) {
                val baseMs = 3_000_000L + idx * 100_000L
                val sid = setupVerifiedCustomerAndBridge(baseMs, includeExpectedPrimaryBriefUnreadable = withPrimaryBrief)
                val g = WeChatIsolationController.engine

                // Passive probe during bridge->first system dialog transition (vis=1, unread=1, unread_unreg=true, unread_focus=true, sys_cnt=0)
                val plan = AgentAccessibilityService.buildPassiveProbeObservationPlan(
                    visibleMetas = listOf(unregFirstSysFocused),
                    hasAppWindows = false,
                    hasActiveConsentSuspension = g.hasActiveOcrConsentSuspension(baseMs + 280L),
                )
                assertTrue(plan.useDirectSuspendedWindowInput)
                val dec1 = g.onWindowObservation(
                    WindowObservationInput(
                        pkg = plan.pkg,
                        windowTitle = plan.windowTitle,
                        windowId = plan.windowId,
                        osWindowUserMatchPrimary = plan.osWindowUserMatchPrimary,
                        nowMs = baseMs + 280L,
                        visibleWindows = listOf(unregFirstSysFocused),
                    )
                )
                assertEquals("OCR_CONSENT_SUSPENDED", dec1.errorCode)
                assertTrue(g.hasActiveOcrConsentSuspension(baseMs + 280L))
                assertFalse(g.isConfirmedOcrProjectionWindowId(26))
                assertFalse(g.isOcrPrimaryVerified())
                assertNull(g.getActiveVerifiedContact(baseMs + 280L))
                assertFalse(g.checkScreenshotAllowed(baseMs + 280L).allowed)
                assertFalse(g.checkActionAllowed(org.json.JSONObject().put("type", "click"), baseMs + 280L).allowed)
                val attrDiag = g.formatLiveGuardAttributionDiagnostic(debugEnabled = true)
                assertTrue(attrDiag, attrDiag.contains("trans_origin=BRIDGE_TO_SYSTEM_PENDING"))
                assertFalse(attrDiag.contains("林女士"))
                assertFalse(attrDiag.contains("wxid_"))

                // Repeated passive probe on same windowId=26 keeps pending state without granting trust
                val dec2 = g.onWindowObservation(
                    WindowObservationInput(
                        pkg = "com.android.systemui",
                        windowTitle = "",
                        windowId = 26,
                        nowMs = baseMs + 420L,
                        visibleWindows = listOf(unregFirstSysFocused.copy(pkg = "com.android.systemui")),
                    )
                )
                assertEquals("OCR_CONSENT_SUSPENDED", dec2.errorCode)
                assertFalse(g.isConfirmedOcrProjectionWindowId(26))

                // Same windowId=26 becomes readable with strong SystemUI projection proof
                val sysConfirmDec = g.onForegroundOrWindowChanged(
                    pkg = "com.android.systemui",
                    activity = "com.android.systemui.media.MediaProjectionPermissionActivity",
                    windowId = 26,
                    nowMs = baseMs + 550L,
                    visibleWindows = listOf(readableSysPrompt),
                )
                assertTrue(sysConfirmDec.allowed)
                assertTrue(g.isConfirmedOcrProjectionWindowId(26))
                assertEquals(WeChatGuardEngine.OcrConsentTransitionStage.SUSPENDED_SYSTEM_PROMPT, g.lastOcrConsentTransitionStage())

                // Real single-app selector window (27) confirmed -> vis=0 wait -> RESULT_OK -> capture -> restore -> ACTIVE
                val selDec = g.onForegroundOrWindowChanged(
                    pkg = "com.android.systemui",
                    activity = ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY,
                    windowId = 27,
                    nowMs = baseMs + 750L,
                    visibleWindows = listOf(readableSysSelector),
                )
                assertTrue(selDec.allowed)
                assertEquals(WeChatGuardEngine.OcrConsentTransitionStage.SUSPENDED_SYSTEM_PICKER, g.lastOcrConsentTransitionStage())
                assertEquals(sid, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 1_200L, expectedConsentSessionId = sid))
                assertTrue(WeChatIsolationController.noteLiveOcrForegroundServiceEntered(expectedConsentSessionId = sid, ocrMode = "live_baseline", nowMs = baseMs + 1_220L))

                runBlocking {
                    var capClock = baseMs + 1_250L
                    AgentForegroundService.runBoundedLiveTransientSettleAndCapture(
                        controller = WeChatIsolationController,
                        isUnlocked = { true },
                        preconditionProvider = {
                            capClock += 20L
                            AgentAccessibilityService.OcrWindowPrecondition(
                                ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = winId,
                                visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                            )
                        },
                        clockMs = { capClock },
                        expectedConsentSessionId = sid,
                        ocrMode = "live_baseline",
                        settleSliceMs = listOf(1L),
                        captureWaitProbeDelaysMs = listOf(1L),
                    ) { stopProbe ->
                        AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                            controller = WeChatIsolationController,
                            preconditionProvider = {
                                AgentAccessibilityService.OcrWindowPrecondition(
                                    ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = winId,
                                    visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                                )
                            },
                            clockMs = { capClock + 10L },
                            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                            timingSite = WeChatGuardEngine.LiveTimingSite.BEFORE_CAPTURE_1,
                            expectedWindowId = winId,
                            expectedConsentSessionId = sid,
                            expectedOcrMode = "live_baseline",
                        )
                        stopProbe()
                        AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                            controller = WeChatIsolationController,
                            preconditionProvider = {
                                AgentAccessibilityService.OcrWindowPrecondition(
                                    ok = true, pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = winId,
                                    visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true,
                                )
                            },
                            clockMs = { capClock + 20L },
                            triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE,
                            timingSite = WeChatGuardEngine.LiveTimingSite.AFTER_CAPTURE,
                            expectedWindowId = winId,
                            expectedConsentSessionId = sid,
                            expectedOcrMode = "live_baseline",
                        )
                        "OK"
                    }
                }
                val evalNow = baseMs + 1_350L
                assertTrue(
                    WeChatIsolationController.restoreOcrConsentIfMatching(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = winId,
                        osWindowUserMatchPrimary = true,
                        nowMs = evalNow,
                        visibleWindows = listOf(wechatFocused),
                    )
                )
                val baselineRes = WeChatIsolationController.enableLiveReceptionFromOcr(
                    ocrBlocks = chatBlocks,
                    windowInput = WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = winId,
                        visibleWindows = listOf(wechatFocused),
                        nowMs = evalNow,
                    ),
                    guardDecision = g.checkScreenshotAllowed(evalNow),
                    wsOnline = true,
                    screenUnlocked = true,
                    explicitOneTimeUserConsent = true,
                )
                assertEquals(LiveReceptionStatus.ACTIVE, baselineRes.status)
                assertEquals(if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=BASELINE result=OK detail=BASELINE_SET" else "", baselineRes.debugDiagnostic)
            }

            // Case 3: Direct passive confirmation via projectionControlsPresent on same windowId=26 (AppSelector) also recovers cleanly
            run {
                val baseMs = 3_300_000L
                val sid = setupVerifiedCustomerAndBridge(baseMs)
                val g = WeChatIsolationController.engine
                val d1 = g.onWindowObservation(
                    WindowObservationInput(
                        pkg = "",
                        windowId = 26,
                        nowMs = baseMs + 260L,
                        visibleWindows = listOf(unregFirstSysFocused),
                    )
                )
                assertEquals("OCR_CONSENT_SUSPENDED", d1.errorCode)
                // Same windowId=26 becomes readable SystemUI with projectionControlsPresent=true via PASSIVE_PROBE
                val d2 = g.onWindowObservation(
                    WindowObservationInput(
                        pkg = "com.android.systemui",
                        activity = ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY,
                        windowId = 26,
                        nowMs = baseMs + 420L,
                        visibleWindows = listOf(readableSysPrompt),
                    ),
                    projectionControlsPresent = true,
                )
                assertTrue(d2.allowed)
                assertTrue(g.isConfirmedOcrProjectionWindowId(26))
                assertEquals(WeChatGuardEngine.OcrConsentTransitionStage.SUSPENDED_SYSTEM_PICKER, g.lastOcrConsentTransitionStage())
                assertEquals(sid, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 900L, expectedConsentSessionId = sid))
                assertTrue(WeChatIsolationController.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", winId, osWindowUserMatchPrimary = true, nowMs = baseMs + 950L, visibleWindows = listOf(wechatFocused)))
            }
        } finally {
            WeChatIsolationController.liveEngine.resetSession("bridge_probe_cleanup")
            WeChatIsolationController.engine.updateConfig(WeChatIsolationConfig())
            WeChatIsolationController.engine.resetAllVerificationForManagedChange()
        }
    }

    @Test
    fun testLiveBaselineBridgeToSystemPendingRejectsAllDisallowedCasesAndRisks() {
        val winId = 11
        val wechatFocused = VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = winId,
            isFocused = true,
            isActive = true,
            osWindowUserMatchPrimary = true,
            rootReadable = true,
        )
        val unreadablePrimary = VisibleWindowMeta(
            pkg = "",
            windowTitle = "",
            windowId = winId,
            isFocused = true,
            isActive = true,
            rootReadable = false,
        )
        val unregFirstSysFocused = VisibleWindowMeta(
            pkg = "",
            windowTitle = "",
            windowId = 26,
            isFocused = true,
            isActive = true,
            rootReadable = false,
        )
        val readableSysPrompt = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowTitle = "",
            windowId = 26,
            isFocused = true,
            isActive = true,
            rootReadable = true,
        )
        val chatBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(380, 60, 620, 110)),
            OcrLineBlock("15:10", intArrayOf(440, 170, 560, 205)),
            OcrLineBlock("历史消息一条", intArrayOf(150, 240, 640, 300), bubbleId = "b_h1", bubbleBoundsNorm = intArrayOf(130, 225, 660, 315), hasBubbleContainerProof = true),
            OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
        )
        val wrongCustomerChatBlocks = listOf(
            OcrLineBlock("陈先生", intArrayOf(380, 60, 620, 110)),
            OcrLineBlock("15:11", intArrayOf(440, 170, 560, 205)),
            OcrLineBlock("你好", intArrayOf(150, 240, 640, 300), bubbleId = "b_h2", bubbleBoundsNorm = intArrayOf(130, 225, 660, 315), hasBubbleContainerProof = true),
            OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
        )

        fun setupSession(
            baseMs: Long,
            ocrMode: String = "live_baseline",
            withContact: Boolean = true,
            withBridge: Boolean = true,
        ): Long {
            val g = WeChatIsolationController.engine
            WeChatIsolationController.liveEngine.resetSession("bridge_neg_reset")
            g.updateConfig(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    boundWechatId = "wxid_cs_primary",
                    subscriptionId = "sub_bridge_neg",
                    bindingVersion = 5,
                    managedProfileActive = true,
                )
            )
            g.resetAllVerificationForManagedChange()
            g.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
            g.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowTitle = "微信",
                    windowId = winId,
                    nowMs = baseMs,
                    visibleWindows = listOf(wechatFocused),
                )
            )
            assertEquals(
                "need_primary_me_tab",
                g.startContactVerificationFlow(
                    role = ContactVerificationRole.CUSTOMER,
                    targetDisplayName = "林女士",
                    nowMs = baseMs,
                    expectedStableContactId = "wxid_cust_lin",
                ).step,
            )
            val flowId = g.currentPendingVerificationFlowId()
            val epoch = g.currentContactVerificationEpoch()
            val scope = ProjectionScopeSignals(
                projectionSessionId = "proj_bn_$baseMs",
                userChoiceConfigUsed = true,
                callbackRegistered = true,
                projectionActive = true,
                projectionStopped = false,
                capturedContentVisible = true,
                occludedVisibilityDropObserved = true,
                unexpectedResizeObserved = false,
                systemAppSelectorSucceeded = true,
                selectorBackedOut = false,
                selectorActivityName = ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY,
                selectorPromptFlowId = flowId,
                selectorPromptEpoch = epoch,
                visibilityCallbackCount = 1,
                targetDisappearedObserved = false,
            )
            val baseEnv = ContinuityEnvironmentSnapshot(
                nowMs = baseMs + 20L,
                flowId = flowId,
                role = ContactVerificationRole.CUSTOMER,
                epoch = epoch,
                bindingSnapshot = WeChatBindingSnapshot(
                    subscriptionId = "sub_bridge_neg",
                    bindingVersion = 5,
                    managedProfileActive = true,
                ),
                scopeSignals = scope,
                observedPkg = WECHAT_PACKAGE,
                reportedWindowId = winId,
                visibleWindows = listOf(wechatFocused),
            )
            assertTrue(g.beginContinuityContactVerification("proj_bn_$baseMs", baseMs + 10L, nowMs = baseMs + 20L).ok)
            val meTabBlocks = listOf(
                OcrLineBlock("客服主号", intArrayOf(220, 140, 560, 210)),
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 215, 760, 265)),
                OcrLineBlock("服务", intArrayOf(140, 420, 290, 470)),
                OcrLineBlock("收藏", intArrayOf(140, 520, 290, 570)),
                OcrLineBlock("微信", intArrayOf(70, 900, 190, 960)),
                OcrLineBlock("通讯录", intArrayOf(320, 900, 460, 960)),
                OcrLineBlock("发现", intArrayOf(560, 900, 700, 960)),
                OcrLineBlock("我", intArrayOf(800, 900, 920, 960)),
            )
            assertTrue(g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.LauncherUI"), meTabBlocks, nowMs = baseMs + 20L).ok)
            if (withContact) {
                val chatInfoBlocks = listOf(
                    OcrLineBlock("聊天信息", intArrayOf(120, 55, 360, 105)),
                    OcrLineBlock("林女士", intArrayOf(100, 180, 240, 225)),
                    OcrLineBlock("查找聊天内容", intArrayOf(100, 360, 420, 410)),
                    OcrLineBlock("消息免打扰", intArrayOf(100, 480, 380, 530)),
                    OcrLineBlock("置顶聊天", intArrayOf(100, 560, 340, 610)),
                )
                val profileBlocks = listOf(
                    OcrLineBlock("林女士", intArrayOf(260, 160, 560, 220)),
                    OcrLineBlock("昵称：林女士", intArrayOf(260, 222, 580, 240)),
                    OcrLineBlock("微信号：wxid_cust_lin", intArrayOf(260, 242, 760, 290)),
                    OcrLineBlock("设置备注和标签", intArrayOf(100, 420, 480, 470)),
                    OcrLineBlock("朋友权限", intArrayOf(100, 500, 340, 550)),
                    OcrLineBlock("发消息", intArrayOf(360, 690, 640, 750)),
                )
                assertTrue(g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = baseMs + 30L), chatBlocks, nowMs = baseMs + 30L).ok)
                assertTrue(g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 72, visibleWindows = listOf(wechatFocused.copy(windowId = 72)), nowMs = baseMs + 40L), chatInfoBlocks, nowMs = baseMs + 40L).ok)
                assertTrue(g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 73, visibleWindows = listOf(wechatFocused.copy(windowId = 73)), nowMs = baseMs + 50L), profileBlocks, nowMs = baseMs + 50L).ok)
                assertTrue(g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 72, visibleWindows = listOf(wechatFocused.copy(windowId = 72)), nowMs = baseMs + 60L), chatInfoBlocks, nowMs = baseMs + 60L).ok)
                val s6 = g.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = baseMs + 70L), chatBlocks, nowMs = baseMs + 70L)
                assertTrue(s6.verified)
                assertNotNull(
                    g.confirmServerContactVerification(
                        localVerificationId = s6.verificationResult!!.session!!.verificationId,
                        serverVerificationId = "cv_bn_srv_$baseMs",
                        subscriptionId = "sub_bridge_neg",
                        bindingVersion = 5,
                        nowMs = baseMs + 80L,
                    )
                )
            } else {
                g.onForegroundOrWindowChanged(WECHAT_PACKAGE, "com.tencent.mm.ui.LauncherUI", winId, baseMs + 80L, visibleWindows = listOf(wechatFocused))
                val meRes = g.verifyPrimaryFromLocalOcr("wxid_cs_primary", winId, baseMs + 85L)
                assertTrue(meRes.allowed)
            }
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = winId, nowMs = baseMs + 100L, ocrMode = ocrMode)
            if (withBridge) {
                assertTrue(WeChatIsolationController.confirmOcrConsentActivityWindow(windowId = 24, nowMs = baseMs + 150L))
            }
            return g.currentPendingConsentSessionId()
        }

        try {
            // 1. Disallowed entry prerequisites: non-live_baseline, unverified contact, missing bridge, unfocused unreadable
            for ((idx, mode) in listOf("verify_step", "chat", "me_tab", "live_increment").withIndex()) {
                val baseMs = 4_000_000L + idx * 20_000L
                setupSession(baseMs, ocrMode = mode)
                val g = WeChatIsolationController.engine
                val d = g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = baseMs + 250L, visibleWindows = listOf(unregFirstSysFocused)))
                assertFalse("$mode must reject", d.allowed)
                assertNotEquals("OCR_CONSENT_SUSPENDED", d.errorCode)
                assertFalse(g.hasActiveOcrConsentSuspension(baseMs + 260L))
            }
            run {
                val baseMs = 4_100_000L
                setupSession(baseMs, withContact = false)
                val g = WeChatIsolationController.engine
                val d = g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = baseMs + 250L, visibleWindows = listOf(unregFirstSysFocused)))
                assertFalse(d.allowed)
                assertFalse(g.hasActiveOcrConsentSuspension(baseMs + 260L))
            }
            run {
                val baseMs = 4_120_000L
                setupSession(baseMs, withBridge = false)
                val g = WeChatIsolationController.engine
                val d = g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = baseMs + 250L, visibleWindows = listOf(unregFirstSysFocused)))
                assertFalse(d.allowed)
                assertFalse(g.hasActiveOcrConsentSuspension(baseMs + 260L))
            }
            run {
                val baseMs = 4_140_000L
                setupSession(baseMs)
                val g = WeChatIsolationController.engine
                val d = g.onWindowObservation(
                    WindowObservationInput(
                        pkg = "",
                        windowId = 26,
                        nowMs = baseMs + 250L,
                        visibleWindows = listOf(unregFirstSysFocused.copy(isFocused = false)),
                    )
                )
                assertFalse(d.allowed)
                assertFalse(g.hasActiveOcrConsentSuspension(baseMs + 260L))
            }

            // 2. Different window ID rejections (different unreadable 28, different readable SystemUI 28, own bridge 24, direct return to WeChat 11 without confirming 26, vis=0)
            val diffWindowActions: List<Pair<String, (WeChatGuardEngine, Long) -> Unit>> = listOf(
                "diff_unreadable_28" to { g, ts ->
                    val d = g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 28, nowMs = ts, visibleWindows = listOf(unregFirstSysFocused.copy(windowId = 28))))
                    assertFalse(d.allowed)
                },
                "diff_readable_sys_28" to { g, ts ->
                    g.onForegroundOrWindowChanged("com.android.systemui", "com.android.systemui.media.MediaProjectionPermissionActivity", 28, ts, visibleWindows = listOf(readableSysPrompt.copy(windowId = 28)))
                },
                "own_bridge_24" to { g, ts ->
                    g.onForegroundOrWindowChanged(
                        WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE,
                        WeChatInAppAccountDetector.ONE_SHOT_OCR_CONSENT_ACTIVITY,
                        24,
                        ts,
                        visibleWindows = listOf(VisibleWindowMeta(pkg = WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE, windowId = 24, isFocused = true, isActive = true, rootReadable = true)),
                    )
                },
                "direct_return_wechat_11" to { g, ts ->
                    val d = g.onWindowObservation(WindowObservationInput(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = winId, nowMs = ts, visibleWindows = listOf(wechatFocused)))
                    assertFalse(d.allowed)
                },
                "vis_zero_empty_pkg" to { g, ts ->
                    val d = g.onWindowObservation(WindowObservationInput(pkg = "", windowId = -1, nowMs = ts, visibleWindows = emptyList()))
                    assertFalse(d.allowed)
                    assertEquals(WeChatWindowSource.UNKNOWN, d.source)
                },
                "vis_zero_wechat_pkg" to { g, ts ->
                    val d = g.onWindowObservation(WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = winId, nowMs = ts, visibleWindows = emptyList()))
                    assertFalse(d.allowed)
                },
            )
            diffWindowActions.forEachIndexed { idx, (label, action) ->
                val baseMs = 4_200_000L + idx * 20_000L
                val sid = setupSession(baseMs)
                val g = WeChatIsolationController.engine
                assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = baseMs + 250L, visibleWindows = listOf(unregFirstSysFocused))).errorCode)
                action(g, baseMs + 400L)
                assertFalse("$label must destroy suspension", g.hasActiveOcrConsentSuspension(baseMs + 420L))
                assertFalse("$label must block screenshot in gap", g.checkScreenshotAllowed(baseMs + 420L).allowed)
                assertFalse("$label must block click in gap", g.checkActionAllowed(org.json.JSONObject().put("type", "click"), baseMs + 420L).allowed)
                assertFalse("$label must not register 26", g.isConfirmedOcrProjectionWindowId(26))
                assertFalse("$label must not register 28", g.isConfirmedOcrProjectionWindowId(28))
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 500L, expectedConsentSessionId = sid))
            }

            // 3. Unconfirmed system window / RESULT_OK without AppSelector / RESULT_OK while pending -> fail
            run {
                val baseMs = 4_400_000L
                val sid = setupSession(baseMs)
                val g = WeChatIsolationController.engine
                assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = baseMs + 250L, visibleWindows = listOf(unregFirstSysFocused))).errorCode)
                // RESULT_OK before 26 is confirmed -> reject!
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 350L, expectedConsentSessionId = sid))
            }
            run {
                val baseMs = 4_420_000L
                val sid = setupSession(baseMs)
                val g = WeChatIsolationController.engine
                assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = baseMs + 250L, visibleWindows = listOf(unregFirstSysFocused))).errorCode)
                // Readable bare SystemUI Dialog without projection title or controls -> reject SYSTEM_DIALOG!
                g.onForegroundOrWindowChanged("com.android.systemui", "android.app.Dialog", 26, baseMs + 400L, visibleWindows = listOf(readableSysPrompt))
                assertFalse(g.hasActiveOcrConsentSuspension(baseMs + 420L))
                assertFalse(g.isConfirmedOcrProjectionWindowId(26))
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 500L, expectedConsentSessionId = sid))
            }
            run {
                val baseMs = 4_440_000L
                val sid = setupSession(baseMs)
                val g = WeChatIsolationController.engine
                assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = baseMs + 250L, visibleWindows = listOf(unregFirstSysFocused))).errorCode)
                // Confirmed permission prompt 26 ONLY (no single-app selector opened, e.g. user chose Entire Screen) -> RESULT_OK MUST reject!
                assertTrue(g.onForegroundOrWindowChanged("com.android.systemui", "com.android.systemui.media.MediaProjectionPermissionActivity", 26, baseMs + 400L, visibleWindows = listOf(readableSysPrompt)).allowed)
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 800L, expectedConsentSessionId = sid))
            }

            // 4. Timeout & repeated sampling NEVER extends (1500ms shared from EXPECTED_PRIMARY -> BRIDGE_TO_SYSTEM_PENDING)
            run {
                val baseMs = 4_500_000L
                val sid = setupSession(baseMs)
                val g = WeChatIsolationController.engine
                assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = winId, nowMs = baseMs + 200L, visibleWindows = listOf(unreadablePrimary))).errorCode)
                for (offset in listOf(350L, 700L, 1_100L, 1_650L)) {
                    assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = baseMs + offset, visibleWindows = listOf(unregFirstSysFocused))).errorCode)
                }
                // 1500ms from first unreadable (baseMs + 200L) expires strictly at baseMs + 1701L!
                assertTrue(g.hasActiveOcrConsentSuspension(baseMs + 1_700L))
                assertFalse(g.hasActiveOcrConsentSuspension(baseMs + 1_701L))
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 1_750L, expectedConsentSessionId = sid))
                assertFalse(WeChatIsolationController.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", winId, osWindowUserMatchPrimary = true, nowMs = baseMs + 1_800L, visibleWindows = listOf(wechatFocused)))
            }

            // 5. Occlusion, other app, cancel, screen lock, clone, account switch, wrong customer, stale callback
            run {
                // Occlusion vis=2
                val baseMs = 4_600_000L
                setupSession(baseMs)
                val g = WeChatIsolationController.engine
                assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = baseMs + 250L, visibleWindows = listOf(unregFirstSysFocused))).errorCode)
                assertFalse(g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = baseMs + 350L, visibleWindows = listOf(unregFirstSysFocused, VisibleWindowMeta(pkg = "com.android.settings", windowId = 90, rootReadable = true)))).allowed)
                assertFalse(g.hasActiveOcrConsentSuspension(baseMs + 360L))
            }
            run {
                // Other app
                val baseMs = 4_620_000L
                setupSession(baseMs)
                val g = WeChatIsolationController.engine
                assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = baseMs + 250L, visibleWindows = listOf(unregFirstSysFocused))).errorCode)
                g.onForegroundOrWindowChanged("com.android.settings", "com.android.settings.Settings", 90, baseMs + 350L, visibleWindows = listOf(VisibleWindowMeta(pkg = "com.android.settings", windowId = 90, isFocused = true, rootReadable = true)))
                assertFalse(g.hasActiveOcrConsentSuspension(baseMs + 360L))
            }
            run {
                // Cancel
                val baseMs = 4_640_000L
                val sid = setupSession(baseMs)
                val g = WeChatIsolationController.engine
                assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = baseMs + 250L, visibleWindows = listOf(unregFirstSysFocused))).errorCode)
                WeChatIsolationController.noteLiveOcrSystemConsentCancelledOrEmpty("live_baseline", expectedConsentSessionId = sid)
                assertTrue(WeChatIsolationController.cancelOcrConsentSuspensionIfMatching(expectedConsentSessionId = sid))
                assertFalse(g.hasActiveOcrConsentSuspension(baseMs + 300L))
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 350L, expectedConsentSessionId = sid))
            }
            run {
                // Screen lock
                val baseMs = 4_660_000L
                val sid = setupSession(baseMs)
                val g = WeChatIsolationController.engine
                assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = baseMs + 250L, visibleWindows = listOf(unregFirstSysFocused))).errorCode)
                g.onScreenLockedOrOff()
                assertFalse(g.hasActiveOcrConsentSuspension(baseMs + 300L))
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 350L, expectedConsentSessionId = sid))
            }
            run {
                // Clone window
                val baseMs = 4_680_000L
                setupSession(baseMs)
                val g = WeChatIsolationController.engine
                assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = baseMs + 250L, visibleWindows = listOf(unregFirstSysFocused))).errorCode)
                assertFalse(g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = baseMs + 350L, visibleWindows = listOf(unregFirstSysFocused.copy(osWindowUserMatchPrimary = false)))).allowed)
                assertFalse(g.hasActiveOcrConsentSuspension(baseMs + 360L))
            }
            run {
                // Config / account switch
                val baseMs = 4_700_000L
                val sid = setupSession(baseMs)
                val g = WeChatIsolationController.engine
                assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = baseMs + 250L, visibleWindows = listOf(unregFirstSysFocused))).errorCode)
                g.updateConfig(WeChatIsolationConfig(sameDeviceDualMode = true, boundWechatId = "wxid_other", subscriptionId = "sub_bridge_neg", bindingVersion = 5, managedProfileActive = true))
                assertFalse(g.hasActiveOcrConsentSuspension(baseMs + 300L))
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = baseMs + 350L, expectedConsentSessionId = sid))
            }
            run {
                // Stale callback from old session does not disturb new session, and wrong customer on restore fails
                val sidOld = setupSession(4_720_000L)
                val sidNew = setupSession(4_730_000L)
                val g = WeChatIsolationController.engine
                assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 26, nowMs = 4_730_250L, visibleWindows = listOf(unregFirstSysFocused))).errorCode)
                assertEquals(-1L, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = 4_730_300L, expectedConsentSessionId = sidOld))
                assertFalse(WeChatIsolationController.cancelOcrConsentSuspensionIfMatching(expectedConsentSessionId = sidOld))
                assertTrue(g.hasActiveOcrConsentSuspension(4_730_350L))
                assertTrue(g.onForegroundOrWindowChanged("com.android.systemui", ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY, 26, 4_730_450L, visibleWindows = listOf(readableSysPrompt)).allowed)
                assertEquals(sidNew, WeChatIsolationController.noteLiveOcrSystemConsentResult("live_baseline", ownWindowId = 24, nowMs = 4_730_800L, expectedConsentSessionId = sidNew))
                assertTrue(WeChatIsolationController.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", winId, osWindowUserMatchPrimary = true, nowMs = 4_730_900L, visibleWindows = listOf(wechatFocused)))
                val wrongCust = WeChatIsolationController.enableLiveReceptionFromOcr(
                    ocrBlocks = wrongCustomerChatBlocks,
                    windowInput = WindowObservationInput(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = winId, visibleWindows = listOf(wechatFocused), nowMs = 4_730_900L),
                    guardDecision = g.checkScreenshotAllowed(4_730_900L),
                    wsOnline = true,
                    screenUnlocked = true,
                    explicitOneTimeUserConsent = true,
                )
                assertNotEquals(LiveReceptionStatus.ACTIVE, wrongCust.status)
            }
        } finally {
            WeChatIsolationController.liveEngine.resetSession("bridge_neg_cleanup")
            WeChatIsolationController.engine.updateConfig(WeChatIsolationConfig())
            WeChatIsolationController.engine.resetAllVerificationForManagedChange()
        }
    }

    @Test
    fun testBothConsecutivePassiveProbesExpectedPrimaryThenBridgePendingRecoversCustomer() {
        val winId = 23
        val wechatFocused = VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = winId,
            isFocused = true,
            isActive = true,
            osWindowUserMatchPrimary = true,
            rootReadable = true,
        )
        val unreadPrimary = wechatFocused.copy(pkg = "", rootReadable = false)
        val unregSysCandidate = VisibleWindowMeta(
            pkg = "",
            windowTitle = "",
            windowId = 26,
            isFocused = true,
            isActive = true,
            rootReadable = false,
        )
        val sysReadable26 = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowTitle = "",
            windowId = 26,
            isFocused = true,
            isActive = true,
            rootReadable = true,
        )
        val sysSelector27 = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowTitle = "选择要共享的应用",
            windowId = 27,
            isFocused = true,
            isActive = true,
            rootReadable = true,
        )
        val chatAnchor = listOf(
            OcrLineBlock("林女士", intArrayOf(380, 60, 620, 110)),
            OcrLineBlock("15:10", intArrayOf(440, 170, 560, 205)),
            OcrLineBlock(
                "首条消息",
                intArrayOf(150, 240, 640, 300),
                bubbleId = "b1",
                bubbleBoundsNorm = intArrayOf(130, 225, 660, 315),
                hasBubbleContainerProof = true,
            ),
            OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
        )

        fun setupConfirmedCustomer(baseMs: Long, verifyPrimaryFirst: Boolean = true): Pair<WeChatGuardEngine, Long> {
            val g = WeChatGuardEngine(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    boundWechatId = "wxid_cs_primary",
                    subscriptionId = "sub_both_probes",
                    bindingVersion = 2,
                    managedProfileActive = true,
                )
            )
            g.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
            if (verifyPrimaryFirst) {
                assertEquals(
                    "need_primary_me_tab",
                    g.startContactVerificationFlow(
                        role = ContactVerificationRole.CUSTOMER,
                        targetDisplayName = "林女士",
                        nowMs = baseMs,
                        expectedStableContactId = "wxid_cust_lin",
                    ).step,
                )
                val flowId = g.currentPendingVerificationFlowId()
                val epoch = g.currentContactVerificationEpoch()
                val scope = ProjectionScopeSignals(
                    projectionSessionId = "proj_bp2_$baseMs",
                    userChoiceConfigUsed = true,
                    callbackRegistered = true,
                    projectionActive = true,
                    projectionStopped = false,
                    capturedContentVisible = true,
                    occludedVisibilityDropObserved = true,
                    unexpectedResizeObserved = false,
                    systemAppSelectorSucceeded = true,
                    selectorBackedOut = false,
                    selectorActivityName = ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY,
                    selectorPromptFlowId = flowId,
                    selectorPromptEpoch = epoch,
                    visibilityCallbackCount = 1,
                    targetDisappearedObserved = false,
                )
                val env = ContinuityEnvironmentSnapshot(
                    nowMs = baseMs + 20L,
                    flowId = flowId,
                    role = ContactVerificationRole.CUSTOMER,
                    epoch = epoch,
                    bindingSnapshot = WeChatBindingSnapshot(
                        subscriptionId = "sub_both_probes",
                        bindingVersion = 2,
                        managedProfileActive = true,
                    ),
                    scopeSignals = scope,
                    observedPkg = WECHAT_PACKAGE,
                    reportedWindowId = winId,
                    visibleWindows = listOf(wechatFocused),
                )
                assertTrue(g.beginContinuityContactVerification("proj_bp2_$baseMs", baseMs + 10L, nowMs = baseMs + 20L).ok)
                val meTab = listOf(
                    OcrLineBlock("客服主号", intArrayOf(220, 140, 560, 210)),
                    OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 215, 760, 265)),
                    OcrLineBlock("服务", intArrayOf(140, 420, 290, 470)),
                    OcrLineBlock("收藏", intArrayOf(140, 520, 290, 570)),
                    OcrLineBlock("微信", intArrayOf(70, 900, 190, 960)),
                    OcrLineBlock("通讯录", intArrayOf(320, 900, 460, 960)),
                    OcrLineBlock("发现", intArrayOf(560, 900, 700, 960)),
                    OcrLineBlock("我", intArrayOf(800, 900, 920, 960)),
                )
                val chatInfo = listOf(
                    OcrLineBlock("聊天信息", intArrayOf(120, 55, 360, 105)),
                    OcrLineBlock("林女士", intArrayOf(100, 180, 240, 225)),
                    OcrLineBlock("查找聊天内容", intArrayOf(100, 360, 420, 410)),
                    OcrLineBlock("消息免打扰", intArrayOf(100, 480, 380, 530)),
                    OcrLineBlock("置顶聊天", intArrayOf(100, 560, 340, 610)),
                )
                val profileBlocks = listOf(
                    OcrLineBlock("林女士", intArrayOf(260, 160, 560, 220)),
                    OcrLineBlock("昵称：林女士", intArrayOf(260, 222, 580, 240)),
                    OcrLineBlock("微信号：wxid_cust_lin", intArrayOf(260, 242, 760, 290)),
                    OcrLineBlock("设置备注和标签", intArrayOf(100, 420, 480, 470)),
                    OcrLineBlock("朋友权限", intArrayOf(100, 500, 340, 550)),
                    OcrLineBlock("发消息", intArrayOf(360, 690, 640, 750)),
                )
                assertTrue(g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.LauncherUI"), meTab, nowMs = baseMs + 20L).ok)
                assertTrue(g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = baseMs + 30L), chatAnchor, nowMs = baseMs + 30L).ok)
                assertTrue(g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 24, visibleWindows = listOf(wechatFocused.copy(windowId = 24)), nowMs = baseMs + 40L), chatInfo, nowMs = baseMs + 40L).ok)
                assertTrue(g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 25, visibleWindows = listOf(wechatFocused.copy(windowId = 25)), nowMs = baseMs + 50L), profileBlocks, nowMs = baseMs + 50L).ok)
                assertTrue(g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 24, visibleWindows = listOf(wechatFocused.copy(windowId = 24)), nowMs = baseMs + 60L), chatInfo, nowMs = baseMs + 60L).ok)
                val s6 = g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = baseMs + 70L), chatAnchor, nowMs = baseMs + 70L)
                assertTrue(s6.verified)
                assertNotNull(
                    g.confirmServerContactVerification(
                        localVerificationId = s6.verificationResult!!.session!!.verificationId,
                        serverVerificationId = "cv_bp_both_$baseMs",
                        subscriptionId = "sub_both_probes",
                        bindingVersion = 2,
                        nowMs = baseMs + 80L,
                    )
                )
            } else {
                g.onWindowObservation(
                    WindowObservationInput(
                        pkg = WECHAT_PACKAGE,
                        activity = "com.tencent.mm.ui.LauncherUI",
                        windowTitle = "微信",
                        windowId = winId,
                        nowMs = baseMs,
                        visibleWindows = listOf(wechatFocused.copy(osWindowUserMatchPrimary = null)),
                    )
                )
            }
            val ep = g.currentContactVerificationEpoch()
            g.beginOcrConsentSuspension(winId, baseMs + 100L, "live_baseline")
            val sid = g.currentPendingConsentSessionId()
            if (verifyPrimaryFirst) {
                assertTrue(sid > 0L)
                assertTrue(g.confirmAndNoteOcrConsentActivityWindow(24, "", ep, baseMs + 150L))
            }
            return g to sid
        }

        // 1) Consecutive two real buildPassiveProbeObservationPlan calls:
        //    first unreadable primary(23, pkg="") -> EXPECTED_PRIMARY, then unreadable system candidate(26, pkg="") -> BRIDGE_TO_SYSTEM_PENDING
        val (g, sid) = setupConfirmedCustomer(baseMs = 5_000_000L, verifyPrimaryFirst = true)
        val ep = g.currentContactVerificationEpoch()

        val plan1 = AgentAccessibilityService.buildPassiveProbeObservationPlan(
            visibleMetas = listOf(unreadPrimary),
            hasAppWindows = false,
            hasActiveConsentSuspension = g.hasActiveOcrConsentSuspension(5_000_200L),
        )
        assertTrue(plan1.useDirectSuspendedWindowInput)
        assertEquals("", plan1.pkg)
        assertEquals(23, plan1.windowId)
        val dec1 = g.onWindowObservation(
            WindowObservationInput(
                pkg = plan1.pkg,
                windowId = plan1.windowId,
                nowMs = 5_000_200L,
                visibleWindows = listOf(unreadPrimary),
            )
        )
        assertFalse(dec1.allowed)
        assertEquals("OCR_CONSENT_SUSPENDED", dec1.errorCode)
        assertTrue(g.hasActiveOcrConsentSuspension(5_000_205L))
        assertFalse(g.checkScreenshotAllowed(5_000_205L).allowed)
        assertFalse(g.checkActionAllowed(org.json.JSONObject().put("type", "click"), 5_000_205L).allowed)
        assertNull(g.getActiveVerifiedContact(5_000_205L))
        assertTrue(g.formatLiveGuardAttributionDiagnostic(debugEnabled = true).contains("trans_origin=EXPECTED_PRIMARY"))

        val plan2 = AgentAccessibilityService.buildPassiveProbeObservationPlan(
            visibleMetas = listOf(unregSysCandidate),
            hasAppWindows = false,
            hasActiveConsentSuspension = g.hasActiveOcrConsentSuspension(5_000_220L),
        )
        assertTrue(plan2.useDirectSuspendedWindowInput)
        assertEquals("", plan2.pkg)
        assertEquals(26, plan2.windowId)
        val dec2 = g.onWindowObservation(
            WindowObservationInput(
                pkg = plan2.pkg,
                windowId = plan2.windowId,
                nowMs = 5_000_220L,
                visibleWindows = listOf(unregSysCandidate),
            )
        )
        assertFalse(dec2.allowed)
        assertEquals("OCR_CONSENT_SUSPENDED", dec2.errorCode)
        assertTrue(g.hasActiveOcrConsentSuspension(5_000_230L))
        assertFalse(g.checkScreenshotAllowed(5_000_230L).allowed)
        assertFalse(g.checkActionAllowed(org.json.JSONObject().put("type", "click"), 5_000_230L).allowed)

        // System confirmation on 26 -> selector on 27 -> RESULT_OK -> FGS -> restore -> ACTIVE BASELINE_SET with 0 queued
        assertTrue(
            g.onForegroundOrWindowChanged(
                "com.android.systemui",
                "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity",
                26,
                5_000_350L,
                visibleWindows = listOf(sysReadable26),
            ).allowed
        )
        assertTrue(
            g.onForegroundOrWindowChanged(
                "com.android.systemui",
                ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY,
                27,
                5_000_600L,
                visibleWindows = listOf(sysSelector27),
            ).allowed
        )
        assertEquals(sid, g.noteLiveOcrSystemConsentResult("live_baseline", "", ep, 24, 5_010_025L, sid))
        assertTrue(g.noteLiveOcrForegroundServiceEntered(sid, "live_baseline", "", ep, 5_010_050L))
        assertTrue(g.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", winId, true, 5_010_150L, listOf(wechatFocused)))
        val contact = g.getActiveVerifiedContact(5_010_200L)
        assertEquals("cv_bp_both_5000000", contact?.serverVerificationId)
        val live = WeChatLiveReceptionEngine()
        val liveInput = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            windowId = winId,
            nowMs = 5_010_250L,
            visibleWindows = listOf(wechatFocused),
            osWindowUserMatchPrimary = true,
        )
        val decision = g.checkScreenshotAllowed(5_010_250L)
        val res = live.enableFromOcr(chatAnchor, liveInput, decision, contact, true, true, explicitOneTimeUserConsent = true)
        assertEquals(LiveReceptionStatus.ACTIVE, res.status)
        if (com.touchlink.android.BuildConfig.DEBUG) assertTrue(res.debugDiagnostic.contains("BASELINE_SET")) else assertEquals("", res.debugDiagnostic)
        assertEquals(0, res.newlyQueuedCount)
        repeat(2) { idx ->
            val step = live.stepFromOcr(chatAnchor, liveInput.copy(nowMs = 5_010_400L + idx * 500L), decision, contact, true, true, explicitOneTimeUserConsent = true)
            assertEquals(LiveReceptionStatus.ACTIVE, step.status)
            assertEquals(0, step.newlyQueuedCount + step.pendingCount)
        }

        // 2) Contradictory conflict (WECHAT_PACKAGE + expectedWindowId=23 vs visible candidate=26) MUST still reject
        val (gConflict, _) = setupConfirmedCustomer(baseMs = 5_100_000L, verifyPrimaryFirst = true)
        val conflictPlan = AgentAccessibilityService.buildPassiveProbeObservationPlan(
            visibleMetas = listOf(unreadPrimary),
            hasAppWindows = false,
            hasActiveConsentSuspension = gConflict.hasActiveOcrConsentSuspension(5_100_200L),
        )
        assertEquals("OCR_CONSENT_SUSPENDED", gConflict.onWindowObservation(WindowObservationInput(pkg = conflictPlan.pkg, windowId = conflictPlan.windowId, nowMs = 5_100_200L, visibleWindows = listOf(unreadPrimary))).errorCode)
        val conflictDec = gConflict.onWindowObservation(WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 23, nowMs = 5_100_220L, visibleWindows = listOf(unregSysCandidate)))
        assertFalse(conflictDec.allowed)
        assertFalse(gConflict.hasActiveOcrConsentSuspension(5_100_230L))
        assertFalse(gConflict.checkScreenshotAllowed(5_100_230L).allowed)
        assertFalse(gConflict.checkActionAllowed(org.json.JSONObject().put("type", "click"), 5_100_230L).allowed)

        // 3) Unproven primary / unfocused / clone / multi-window on blank-pkg probe MUST still reject
        val (gUnproven, _) = setupConfirmedCustomer(baseMs = 5_200_000L, verifyPrimaryFirst = false)
        assertTrue(gUnproven.confirmAndNoteOcrConsentActivityWindow(24, "", gUnproven.currentContactVerificationEpoch(), 5_200_150L))
        val unprovenPlan = AgentAccessibilityService.buildPassiveProbeObservationPlan(
            visibleMetas = listOf(unreadPrimary),
            hasAppWindows = false,
            hasActiveConsentSuspension = gUnproven.hasActiveOcrConsentSuspension(5_200_200L),
        )
        val unprovenDec = gUnproven.onWindowObservation(
            WindowObservationInput(
                pkg = unprovenPlan.pkg,
                windowId = unprovenPlan.windowId,
                nowMs = 5_200_200L,
                visibleWindows = listOf(unreadPrimary),
            )
        )
        assertFalse(unprovenDec.allowed)
        assertNotEquals("OCR_CONSENT_SUSPENDED", unprovenDec.errorCode)
        assertFalse(gUnproven.hasActiveOcrConsentSuspension(5_200_210L))
        assertFalse(gUnproven.checkScreenshotAllowed(5_200_210L).allowed)
        assertFalse(gUnproven.checkActionAllowed(org.json.JSONObject().put("type", "click"), 5_200_210L).allowed)
        for ((idx, badWins) in listOf(
            listOf(unreadPrimary.copy(isFocused = false, isActive = false)),
            listOf(unreadPrimary.copy(osWindowUserMatchPrimary = false)),
            listOf(unreadPrimary.copy(windowTitle = "微信分身")),
            listOf(unreadPrimary, wechatFocused),
        ).withIndex()) {
            val (gBad, _) = setupConfirmedCustomer(baseMs = 5_300_000L + idx * 10_000L, verifyPrimaryFirst = true)
            val badPlan = AgentAccessibilityService.buildPassiveProbeObservationPlan(
                visibleMetas = badWins,
                hasAppWindows = badWins.any { it.rootReadable },
                hasActiveConsentSuspension = gBad.hasActiveOcrConsentSuspension(5_300_200L + idx * 10_000L),
            )
            assertFalse(
                gBad.onWindowObservation(
                    WindowObservationInput(
                        pkg = badPlan.pkg,
                        windowId = badPlan.windowId,
                        nowMs = 5_300_200L + idx * 10_000L,
                        visibleWindows = badWins,
                    )
                ).allowed
            )
            assertFalse(gBad.hasActiveOcrConsentSuspension(5_300_210L + idx * 10_000L))
            assertFalse(gBad.checkScreenshotAllowed(5_300_210L + idx * 10_000L).allowed)
            assertFalse(gBad.checkActionAllowed(org.json.JSONObject().put("type", "click"), 5_300_210L + idx * 10_000L).allowed)
        }

        // 4) Runtime passive-probe gate during confirmed own-bridge -> SystemUI handoff (SUSPENDED_BRIDGE, sys_cnt=0):
        //    skips ONLY within the 1500ms bridge handoff grace window when sole visible window is the unfocused unreadable
        //    expected primary WeChat window; never skips unproven primary, after 1500ms grace, after SystemUI confirm,
        //    after BRIDGE_TO_SYSTEM_PENDING, on unregistered windowIds, clones, or multi-window.
        val (gUnprovenHandoff, _) = setupConfirmedCustomer(baseMs = 5_380_000L, verifyPrimaryFirst = false)
        assertTrue(gUnprovenHandoff.confirmAndNoteOcrConsentActivityWindow(24, "", gUnprovenHandoff.currentContactVerificationEpoch(), 5_380_150L))
        assertFalse(gUnprovenHandoff.isConfirmedOwnBridgeAwaitingSystemDialogReadOnly(5_380_180L))

        val (gHandoff, _) = setupConfirmedCustomer(baseMs = 5_400_000L, verifyPrimaryFirst = true)
        assertTrue(gHandoff.isConfirmedOwnBridgeAwaitingSystemDialogReadOnly(5_400_180L))
        assertFalse(gHandoff.isConfirmedOwnBridgeAwaitingSystemDialogReadOnly(5_401_651L))
        assertEquals(23, gHandoff.currentPendingConsentExpectedWindowIdReadOnly(5_400_180L))
        val unfocusedPrimarySole = listOf(unreadPrimary.copy(isFocused = false, isActive = false))
        val handoffPlan = AgentAccessibilityService.buildPassiveProbeObservationPlan(
            visibleMetas = unfocusedPrimarySole,
            hasAppWindows = false,
            hasActiveConsentSuspension = gHandoff.hasActiveOcrConsentSuspension(5_400_180L),
        )
        assertTrue(
            AgentAccessibilityService.shouldSkipUnfocusedBridgeHandoffDirectProbe(
                plan = handoffPlan,
                visibleMetas = unfocusedPrimarySole,
                isConfirmedOwnBridgeAwaitingSystemDialog = gHandoff.isConfirmedOwnBridgeAwaitingSystemDialogReadOnly(5_400_180L),
                expectedPrimaryWindowId = gHandoff.currentPendingConsentExpectedWindowIdReadOnly(5_400_180L),
            )
        )
        assertFalse(
            AgentAccessibilityService.shouldSkipUnfocusedBridgeHandoffDirectProbe(
                plan = handoffPlan,
                visibleMetas = unfocusedPrimarySole,
                isConfirmedOwnBridgeAwaitingSystemDialog = gHandoff.isConfirmedOwnBridgeAwaitingSystemDialogReadOnly(5_401_651L),
                expectedPrimaryWindowId = gHandoff.currentPendingConsentExpectedWindowIdReadOnly(5_401_651L),
            )
        )
        // Focused unreadable primary MUST NOT be skipped (it enters EXPECTED_PRIMARY transient deferral normally),
        // while a subsequent mid-handoff focus drop within 1500ms remains eligible until BRIDGE_TO_SYSTEM_PENDING or SystemUI:
        val focusedPrimarySole = listOf(unreadPrimary)
        val focusedPlan = AgentAccessibilityService.buildPassiveProbeObservationPlan(
            visibleMetas = focusedPrimarySole,
            hasAppWindows = false,
            hasActiveConsentSuspension = true,
        )
        assertFalse(
            AgentAccessibilityService.shouldSkipUnfocusedBridgeHandoffDirectProbe(
                plan = focusedPlan,
                visibleMetas = focusedPrimarySole,
                isConfirmedOwnBridgeAwaitingSystemDialog = true,
                expectedPrimaryWindowId = 23,
            )
        )
        assertEquals(
            "OCR_CONSENT_SUSPENDED",
            gHandoff.onWindowObservation(
                WindowObservationInput(
                    pkg = focusedPlan.pkg,
                    windowId = focusedPlan.windowId,
                    nowMs = 5_400_190L,
                    visibleWindows = focusedPrimarySole,
                )
            ).errorCode,
        )
        assertTrue(gHandoff.isConfirmedOwnBridgeAwaitingSystemDialogReadOnly(5_400_210L))
        // Unregistered windowId (26), clone marker, or post-SystemUI confirm MUST NOT be skipped:
        val unregUnfocused = listOf(unregSysCandidate.copy(isFocused = false, isActive = false))
        val unregPlan = AgentAccessibilityService.buildPassiveProbeObservationPlan(
            visibleMetas = unregUnfocused,
            hasAppWindows = false,
            hasActiveConsentSuspension = true,
        )
        assertFalse(
            AgentAccessibilityService.shouldSkipUnfocusedBridgeHandoffDirectProbe(
                plan = unregPlan,
                visibleMetas = unregUnfocused,
                isConfirmedOwnBridgeAwaitingSystemDialog = true,
                expectedPrimaryWindowId = 23,
            )
        )
        val cloneUnfocused = listOf(unreadPrimary.copy(isFocused = false, isActive = false, osWindowUserMatchPrimary = false))
        assertFalse(
            AgentAccessibilityService.shouldSkipUnfocusedBridgeHandoffDirectProbe(
                plan = handoffPlan,
                visibleMetas = cloneUnfocused,
                isConfirmedOwnBridgeAwaitingSystemDialog = true,
                expectedPrimaryWindowId = 23,
            )
        )
        assertEquals(
            "OCR_CONSENT_SUSPENDED",
            gHandoff.onWindowObservation(
                WindowObservationInput(
                    pkg = "",
                    windowId = 26,
                    nowMs = 5_400_215L,
                    visibleWindows = listOf(unregSysCandidate),
                )
            ).errorCode,
        )
        assertFalse(gHandoff.isConfirmedOwnBridgeAwaitingSystemDialogReadOnly(5_400_218L))
        gHandoff.onForegroundOrWindowChanged(
            "com.android.systemui",
            "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity",
            26,
            5_400_220L,
        )
        assertFalse(gHandoff.isConfirmedOwnBridgeAwaitingSystemDialogReadOnly(5_400_250L))
        assertFalse(gHandoff.isConfirmedOwnBridgeAwaitingSystemDialogReadOnly(5_410_000L))
    }

    @Test
    fun testPendingConsentFailureTimeoutCancelAndLockProtectGapUntilTrustedWindowReobserved() {
        val winId = 23
        val wechatFocused = VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = winId,
            isFocused = true,
            isActive = true,
            osWindowUserMatchPrimary = true,
            rootReadable = true,
        )
        val unreadPrimary = wechatFocused.copy(pkg = "", rootReadable = false)
        val unreg26 = VisibleWindowMeta(pkg = "", windowId = 26, isFocused = true, isActive = true, rootReadable = false)
        val unreg39 = VisibleWindowMeta(pkg = "", windowId = 39, isFocused = true, isActive = true, rootReadable = false)
        val settingsReadable = VisibleWindowMeta(pkg = "com.android.settings", windowId = 90, isFocused = true, isActive = true, rootReadable = true)

        fun enterBridgePendingWithTwoRealProbes(baseMs: Long): Pair<WeChatGuardEngine, Long> {
            val g = WeChatGuardEngine(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    boundWechatId = "wxid_cs_primary",
                    subscriptionId = "sub_gap",
                    bindingVersion = 2,
                    managedProfileActive = true,
                )
            )
            g.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
            assertEquals("need_primary_me_tab", g.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "林女士", nowMs = baseMs, expectedStableContactId = "wxid_cust_lin").step)
            val flowId = g.currentPendingVerificationFlowId()
            val epoch = g.currentContactVerificationEpoch()
            val scope = ProjectionScopeSignals(
                projectionSessionId = "proj_gap_$baseMs",
                userChoiceConfigUsed = true,
                callbackRegistered = true,
                projectionActive = true,
                capturedContentVisible = true,
                occludedVisibilityDropObserved = true,
                systemAppSelectorSucceeded = true,
                selectorActivityName = ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY,
                selectorPromptFlowId = flowId,
                selectorPromptEpoch = epoch,
                visibilityCallbackCount = 1,
            )
            val env = ContinuityEnvironmentSnapshot(
                nowMs = baseMs + 20L,
                flowId = flowId,
                role = ContactVerificationRole.CUSTOMER,
                epoch = epoch,
                bindingSnapshot = WeChatBindingSnapshot(subscriptionId = "sub_gap", bindingVersion = 2, managedProfileActive = true),
                scopeSignals = scope,
                observedPkg = WECHAT_PACKAGE,
                reportedWindowId = winId,
                visibleWindows = listOf(wechatFocused),
            )
            assertTrue(g.beginContinuityContactVerification("proj_gap_$baseMs", baseMs + 10L, nowMs = baseMs + 20L).ok)
            val meTab = listOf(
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 215, 760, 265)),
                OcrLineBlock("服务", intArrayOf(140, 420, 290, 470)),
                OcrLineBlock("微信", intArrayOf(70, 900, 190, 960)),
                OcrLineBlock("我", intArrayOf(800, 900, 920, 960)),
            )
            val chatAnchor = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 60, 620, 110)),
                OcrLineBlock("15:10", intArrayOf(440, 170, 560, 205)),
                OcrLineBlock("首条消息", intArrayOf(150, 240, 640, 300), bubbleId = "b1", bubbleBoundsNorm = intArrayOf(130, 225, 660, 315), hasBubbleContainerProof = true),
                OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
            )
            val chatInfo = listOf(
                OcrLineBlock("聊天信息", intArrayOf(120, 55, 360, 105)),
                OcrLineBlock("林女士", intArrayOf(100, 180, 240, 225)),
                OcrLineBlock("查找聊天内容", intArrayOf(100, 360, 420, 410)),
                OcrLineBlock("消息免打扰", intArrayOf(100, 480, 380, 530)),
                OcrLineBlock("置顶聊天", intArrayOf(100, 560, 340, 610)),
            )
            val profileBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(260, 160, 560, 220)),
                OcrLineBlock("昵称：林女士", intArrayOf(260, 222, 580, 240)),
                OcrLineBlock("微信号：wxid_cust_lin", intArrayOf(260, 242, 760, 290)),
                OcrLineBlock("设置备注和标签", intArrayOf(100, 420, 480, 470)),
                OcrLineBlock("朋友权限", intArrayOf(100, 500, 340, 550)),
                OcrLineBlock("发消息", intArrayOf(360, 690, 640, 750)),
            )
            assertTrue(g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.LauncherUI"), meTab, nowMs = baseMs + 20L).ok)
            assertTrue(g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = baseMs + 30L), chatAnchor, nowMs = baseMs + 30L).ok)
            assertTrue(g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 24, visibleWindows = listOf(wechatFocused.copy(windowId = 24)), nowMs = baseMs + 40L), chatInfo, nowMs = baseMs + 40L).ok)
            assertTrue(g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 25, visibleWindows = listOf(wechatFocused.copy(windowId = 25)), nowMs = baseMs + 50L), profileBlocks, nowMs = baseMs + 50L).ok)
            assertTrue(g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 24, visibleWindows = listOf(wechatFocused.copy(windowId = 24)), nowMs = baseMs + 60L), chatInfo, nowMs = baseMs + 60L).ok)
            val s6 = g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = baseMs + 70L), chatAnchor, nowMs = baseMs + 70L)
            assertTrue(s6.verified)
            assertNotNull(g.confirmServerContactVerification(s6.verificationResult!!.session!!.verificationId, "cv_gap_$baseMs", "sub_gap", 2, baseMs + 80L))

            g.beginOcrConsentSuspension(winId, baseMs + 100L, "live_baseline")
            val sid = g.currentPendingConsentSessionId()
            assertTrue(g.confirmAndNoteOcrConsentActivityWindow(24, "", g.currentContactVerificationEpoch(), baseMs + 150L))

            val p1 = AgentAccessibilityService.buildPassiveProbeObservationPlan(listOf(unreadPrimary), false, true)
            assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = p1.pkg, windowId = p1.windowId, nowMs = baseMs + 200L, visibleWindows = listOf(unreadPrimary))).errorCode)
            val p2 = AgentAccessibilityService.buildPassiveProbeObservationPlan(listOf(unreg26), false, true)
            assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = p2.pkg, windowId = p2.windowId, nowMs = baseMs + 220L, visibleWindows = listOf(unreg26))).errorCode)
            return g to sid
        }

        // 1) "another" (26 -> unknown 39) blocks immediately and stays blocked in the gap until trusted window observed
        run {
            val baseMs = 6_000_000L
            val (g, sid) = enterBridgePendingWithTwoRealProbes(baseMs)
            val p3 = AgentAccessibilityService.buildPassiveProbeObservationPlan(listOf(unreg39), false, true)
            val dec39 = g.onWindowObservation(WindowObservationInput(pkg = p3.pkg, windowId = p3.windowId, nowMs = baseMs + 240L, visibleWindows = listOf(unreg39)))
            assertFalse(dec39.allowed)
            assertEquals(WeChatWindowSource.UNKNOWN, dec39.source)
            assertFalse(g.hasActiveOcrConsentSuspension(baseMs + 245L))

            val shotGap = g.checkScreenshotAllowed(baseMs + 245L)
            val actGap = g.checkActionAllowed(org.json.JSONObject().put("type", "click"), baseMs + 245L)
            assertFalse(shotGap.allowed)
            assertEquals(WeChatWindowSource.UNKNOWN, shotGap.source)
            assertFalse(actGap.allowed)
            assertEquals(WeChatWindowSource.UNKNOWN, actGap.source)

            // Follow-up empty observation does NOT clear the UNKNOWN gap
            val emptyFollow = g.onWindowObservation(WindowObservationInput(pkg = "", windowId = -1, nowMs = baseMs + 260L, visibleWindows = emptyList()))
            assertFalse(emptyFollow.allowed)
            assertFalse(g.checkScreenshotAllowed(baseMs + 265L).allowed)
            assertFalse(g.checkActionAllowed(org.json.JSONObject().put("type", "click"), baseMs + 265L).allowed)
            assertEquals(-1L, g.noteLiveOcrSystemConsentResult("live_baseline", "", g.currentContactVerificationEpoch(), 24, baseMs + 300L, sid))

            // Normal trusted non-WeChat window cleanly exits gap
            val normalApp = g.onWindowObservation(WindowObservationInput(pkg = "com.android.settings", windowId = 90, nowMs = baseMs + 350L, visibleWindows = listOf(settingsReadable)))
            assertTrue(normalApp.allowed)
            assertEquals(WeChatWindowSource.NON_WECHAT, normalApp.source)
            assertTrue(g.checkScreenshotAllowed(baseMs + 360L).allowed)
            assertTrue(g.checkActionAllowed(org.json.JSONObject().put("type", "click"), baseMs + 360L).allowed)
        }

        // 2) Gap protection after transient timeout (>1500ms) and session expiry (>25000ms)
        for ((idx, expireOffsetMs) in listOf(1_800L, 30_000L).withIndex()) {
            val baseMs = 6_100_000L + idx * 50_000L
            val (g, _) = enterBridgePendingWithTwoRealProbes(baseMs)
            val checkAt = baseMs + 200L + expireOffsetMs
            val shot = g.checkScreenshotAllowed(checkAt)
            val act = g.checkActionAllowed(org.json.JSONObject().put("type", "click"), checkAt)
            assertFalse(shot.allowed)
            assertEquals(WeChatWindowSource.UNKNOWN, shot.source)
            assertFalse(act.allowed)
            assertEquals(WeChatWindowSource.UNKNOWN, act.source)

            // Trusted primary WeChat cleanly exits gap
            val primaryOk = g.onWindowObservation(WindowObservationInput(pkg = WECHAT_PACKAGE, windowTitle = "微信", windowId = winId, nowMs = checkAt + 50L, visibleWindows = listOf(wechatFocused)))
            assertTrue(primaryOk.allowed)
            assertEquals(WeChatWindowSource.PRIMARY_VERIFIED, primaryOk.source)
        }

        // 3) Gap protection after cancel, screen lock, and missingMeta
        val gapTriggers: List<(WeChatGuardEngine, Long, Long) -> Unit> = listOf(
            { g, _, _ -> g.cancelOcrConsentSuspension() },
            { g, _, sid -> assertTrue(g.cancelOcrConsentSuspensionIfMatching(expectedConsentSessionId = sid)) },
            { g, _, _ -> g.onScreenLockedOrOff() },
            { g, t, _ ->
                val mm = g.onForegroundOrWindowChanged(
                    "com.android.systemui",
                    "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity",
                    26,
                    t,
                    visibleWindows = emptyList(),
                )
                assertFalse(mm.allowed)
            },
        )
        gapTriggers.forEachIndexed { idx, trigger ->
            val baseMs = 6_300_000L + idx * 20_000L
            val (g, sid) = enterBridgePendingWithTwoRealProbes(baseMs)
            trigger(g, baseMs + 250L, sid)
            assertFalse(g.hasActiveOcrConsentSuspension(baseMs + 260L))
            val shot = g.checkScreenshotAllowed(baseMs + 260L)
            val act = g.checkActionAllowed(org.json.JSONObject().put("type", "click"), baseMs + 260L)
            assertFalse("trigger $idx must block screenshot", shot.allowed)
            assertEquals(WeChatWindowSource.UNKNOWN, shot.source)
            assertFalse("trigger $idx must block click", act.allowed)
            assertEquals(WeChatWindowSource.UNKNOWN, act.source)

            // Normal trusted non-WeChat app recovers cleanly
            val ok = g.onForegroundOrWindowChanged("com.android.settings", "com.android.settings.Settings", 90, baseMs + 320L, visibleWindows = listOf(settingsReadable))
            assertTrue(ok.allowed)
            assertEquals(WeChatWindowSource.NON_WECHAT, ok.source)
            assertTrue(g.checkScreenshotAllowed(baseMs + 330L).allowed)
            assertTrue(g.checkActionAllowed(org.json.JSONObject().put("type", "click"), baseMs + 330L).allowed)
        }
    }

    @Test
    fun `confirmed system prompt and picker passive blank-pkg transient probe preserves wait without relaxing timeout or guards`() {
        val winId = 23
        val wechatFocused = VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = winId,
            isFocused = true,
            isActive = true,
            osWindowUserMatchPrimary = true,
            rootReadable = true,
        )
        val unreadPrimary = wechatFocused.copy(pkg = "", rootReadable = false)
        val unreg26 = VisibleWindowMeta(pkg = "", windowId = 26, isFocused = true, isActive = true, rootReadable = false)
        val sys26Readable = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowId = 26,
            isFocused = true,
            isActive = true,
            rootReadable = true,
        )
        val sys27Readable = VisibleWindowMeta(
            pkg = "com.android.systemui",
            windowId = 27,
            isFocused = true,
            isActive = true,
            rootReadable = true,
        )
        val sys26UnreadBlank = sys26Readable.copy(pkg = "", rootReadable = false)
        val sys27UnreadBlank = sys27Readable.copy(pkg = "", rootReadable = false)

        fun setupSession(baseMs: Long): Triple<WeChatGuardEngine, Long, Long> {
            val g = WeChatGuardEngine(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    boundWechatId = "wxid_cs_primary",
                    subscriptionId = "sub_sys_blank",
                    bindingVersion = 2,
                    managedProfileActive = true,
                )
            )
            g.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))
            assertEquals(
                "need_primary_me_tab",
                g.startContactVerificationFlow(
                    ContactVerificationRole.CUSTOMER,
                    "林女士",
                    nowMs = baseMs,
                    expectedStableContactId = "wxid_cust_lin",
                ).step
            )
            val flowId = g.currentPendingVerificationFlowId()
            val epoch = g.currentContactVerificationEpoch()
            val scope = ProjectionScopeSignals(
                projectionSessionId = "proj_sys_blank_$baseMs",
                userChoiceConfigUsed = true,
                callbackRegistered = true,
                projectionActive = true,
                capturedContentVisible = true,
                occludedVisibilityDropObserved = true,
                systemAppSelectorSucceeded = true,
                selectorActivityName = ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY,
                selectorPromptFlowId = flowId,
                selectorPromptEpoch = epoch,
                visibilityCallbackCount = 1,
            )
            val env = ContinuityEnvironmentSnapshot(
                nowMs = baseMs + 20L,
                flowId = flowId,
                role = ContactVerificationRole.CUSTOMER,
                epoch = epoch,
                bindingSnapshot = WeChatBindingSnapshot(
                    subscriptionId = "sub_sys_blank",
                    bindingVersion = 2,
                    managedProfileActive = true,
                ),
                scopeSignals = scope,
                observedPkg = WECHAT_PACKAGE,
                reportedWindowId = winId,
                visibleWindows = listOf(wechatFocused),
            )
            assertTrue(g.beginContinuityContactVerification("proj_sys_blank_$baseMs", baseMs + 10L, nowMs = baseMs + 20L).ok)
            val meTab = listOf(
                OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 215, 760, 265)),
                OcrLineBlock("服务", intArrayOf(140, 420, 290, 470)),
                OcrLineBlock("微信", intArrayOf(70, 900, 190, 960)),
                OcrLineBlock("我", intArrayOf(800, 900, 920, 960)),
            )
            val chatAnchor = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 60, 620, 110)),
                OcrLineBlock("15:10", intArrayOf(440, 170, 560, 205)),
                OcrLineBlock("首条消息", intArrayOf(150, 240, 640, 300), bubbleId = "b1", bubbleBoundsNorm = intArrayOf(130, 225, 660, 315), hasBubbleContainerProof = true),
                OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
            )
            val chatInfo = listOf(
                OcrLineBlock("聊天信息", intArrayOf(120, 55, 360, 105)),
                OcrLineBlock("林女士", intArrayOf(100, 180, 240, 225)),
                OcrLineBlock("查找聊天内容", intArrayOf(100, 360, 420, 410)),
                OcrLineBlock("消息免打扰", intArrayOf(100, 480, 380, 530)),
                OcrLineBlock("置顶聊天", intArrayOf(100, 560, 340, 610)),
            )
            val profileBlocks = listOf(
                OcrLineBlock("林女士", intArrayOf(260, 160, 560, 220)),
                OcrLineBlock("昵称：林女士", intArrayOf(260, 222, 580, 240)),
                OcrLineBlock("微信号：wxid_cust_lin", intArrayOf(260, 242, 760, 290)),
                OcrLineBlock("设置备注和标签", intArrayOf(100, 420, 480, 470)),
                OcrLineBlock("朋友权限", intArrayOf(100, 500, 340, 550)),
                OcrLineBlock("发消息", intArrayOf(360, 690, 640, 750)),
            )
            assertTrue(g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.LauncherUI"), meTab, nowMs = baseMs + 20L).ok)
            assertTrue(g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = baseMs + 30L), chatAnchor, nowMs = baseMs + 30L).ok)
            assertTrue(g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 24, visibleWindows = listOf(wechatFocused.copy(windowId = 24)), nowMs = baseMs + 40L), chatInfo, nowMs = baseMs + 40L).ok)
            assertTrue(g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 25, visibleWindows = listOf(wechatFocused.copy(windowId = 25)), nowMs = baseMs + 50L), profileBlocks, nowMs = baseMs + 50L).ok)
            assertTrue(g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 24, visibleWindows = listOf(wechatFocused.copy(windowId = 24)), nowMs = baseMs + 60L), chatInfo, nowMs = baseMs + 60L).ok)
            val s6 = g.stepContinuityContactVerification(env.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = baseMs + 70L), chatAnchor, nowMs = baseMs + 70L)
            assertTrue(s6.verified)
            assertNotNull(g.confirmServerContactVerification(s6.verificationResult!!.session!!.verificationId, "cv_sys_blank_$baseMs", "sub_sys_blank", 2, baseMs + 80L))

            val ep = g.currentContactVerificationEpoch()
            g.beginOcrConsentSuspension(winId, baseMs + 100L, "live_baseline")
            val sid = g.currentPendingConsentSessionId()
            assertTrue(sid > 0L)
            assertTrue(g.confirmAndNoteOcrConsentActivityWindow(24, "", ep, baseMs + 150L))
            // Both passive probes before system confirmation
            val p1 = AgentAccessibilityService.buildPassiveProbeObservationPlan(listOf(unreadPrimary), false, true)
            assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = p1.pkg, windowId = p1.windowId, nowMs = baseMs + 160L, visibleWindows = listOf(unreadPrimary))).errorCode)
            val p2 = AgentAccessibilityService.buildPassiveProbeObservationPlan(listOf(unreg26), false, true)
            assertEquals("OCR_CONSENT_SUSPENDED", g.onWindowObservation(WindowObservationInput(pkg = p2.pkg, windowId = p2.windowId, nowMs = baseMs + 170L, visibleWindows = listOf(unreg26))).errorCode)
            return Triple(g, sid, ep)
        }

        fun runPlanProbe(g: WeChatGuardEngine, nowMs: Long, wins: List<VisibleWindowMeta>): GuardDecision {
            val plan = AgentAccessibilityService.buildPassiveProbeObservationPlan(
                visibleMetas = wins,
                hasAppWindows = wins.any { it.rootReadable },
                hasActiveConsentSuspension = g.hasActiveOcrConsentSuspension(nowMs),
            )
            if (wins.none { it.rootReadable }) assertTrue(plan.useDirectSuspendedWindowInput)
            return g.onWindowObservation(
                WindowObservationInput(
                    pkg = plan.pkg,
                    windowTitle = plan.windowTitle,
                    windowId = plan.windowId,
                    osWindowUserMatchPrimary = plan.osWindowUserMatchPrimary,
                    nowMs = nowMs,
                    visibleWindows = wins,
                )
            )
        }

        fun assertLiveRecovered(g: WeChatGuardEngine, sid: Long, ep: Long, baseMs: Long, restoreAtMs: Long) {
            assertEquals(sid, g.noteLiveOcrSystemConsentResult("live_baseline", "", ep, 24, restoreAtMs - 125L, sid))
            assertTrue(g.noteLiveOcrForegroundServiceEntered(sid, "live_baseline", "", ep, restoreAtMs - 100L))
            assertTrue(g.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", winId, true, restoreAtMs, listOf(wechatFocused)))
            val contact = g.getActiveVerifiedContact(restoreAtMs + 50L)
            assertEquals("cv_sys_blank_$baseMs", contact?.serverVerificationId)
            val chatAnchor = listOf(
                OcrLineBlock("林女士", intArrayOf(380, 60, 620, 110)),
                OcrLineBlock("15:10", intArrayOf(440, 170, 560, 205)),
                OcrLineBlock("首条消息", intArrayOf(150, 240, 640, 300), bubbleId = "b1", bubbleBoundsNorm = intArrayOf(130, 225, 660, 315), hasBubbleContainerProof = true),
                OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
            )
            val live = WeChatLiveReceptionEngine()
            val input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = winId, nowMs = restoreAtMs + 100L, visibleWindows = listOf(wechatFocused), osWindowUserMatchPrimary = true)
            val decision = g.checkScreenshotAllowed(restoreAtMs + 100L)
            val res = live.enableFromOcr(chatAnchor, input, decision, contact, true, true, explicitOneTimeUserConsent = true)
            assertEquals(LiveReceptionStatus.ACTIVE, res.status)
            if (com.touchlink.android.BuildConfig.DEBUG) assertTrue(res.debugDiagnostic.contains("BASELINE_SET")) else assertEquals("", res.debugDiagnostic)
            assertEquals(0, res.newlyQueuedCount)
            repeat(2) {
                val step = live.stepFromOcr(chatAnchor, input.copy(nowMs = restoreAtMs + 300L + it * 500L), decision, contact, true, true, explicitOneTimeUserConsent = true)
                assertEquals(LiveReceptionStatus.ACTIVE, step.status)
                assertEquals(0, step.newlyQueuedCount + step.pendingCount)
            }
        }

        // 1) knownSystem positive: confirmed 26 -> blank-pkg passive probe on 26 -> selector 27 -> RESULT_OK -> FGS -> restore
        run {
            val baseMs = 7_000_000L
            val (g, sid, ep) = setupSession(baseMs)
            assertTrue(g.onForegroundOrWindowChanged("com.android.systemui", "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity", 26, baseMs + 200L, visibleWindows = listOf(sys26Readable)).allowed)
            val dSys = runPlanProbe(g, baseMs + 300L, listOf(sys26UnreadBlank))
            assertFalse(dSys.allowed)
            assertEquals("OCR_CONSENT_SUSPENDED", dSys.errorCode)
            assertTrue(g.formatLiveGuardAttributionDiagnostic(debugEnabled = true).contains("trans_origin=CONFIRMED_SYSTEM"))
            assertTrue(g.hasActiveOcrConsentSuspension(baseMs + 310L))
            assertFalse(g.checkScreenshotAllowed(baseMs + 310L).allowed)
            assertFalse(g.checkActionAllowed(org.json.JSONObject().put("type", "click"), baseMs + 310L).allowed)
            assertNull(g.getActiveVerifiedContact(baseMs + 310L))

            assertTrue(g.onForegroundOrWindowChanged("com.android.systemui", ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY, 27, baseMs + 500L, visibleWindows = listOf(sys27Readable)).allowed)
            assertLiveRecovered(g, sid, ep, baseMs, baseMs + 10_250L)
        }

        // 2) knownPicker positive: confirmed 27 -> blank-pkg passive probe on 27 -> recover both within 1500ms and after readable 27 re-observation
        run {
            val baseMs = 7_100_000L
            val (gDirect, sidDirect, epDirect) = setupSession(baseMs)
            assertTrue(gDirect.onForegroundOrWindowChanged("com.android.systemui", "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity", 26, baseMs + 200L, visibleWindows = listOf(sys26Readable)).allowed)
            assertTrue(gDirect.onForegroundOrWindowChanged("com.android.systemui", ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY, 27, baseMs + 500L, visibleWindows = listOf(sys27Readable)).allowed)
            assertTrue(gDirect.onWindowObservation(WindowObservationInput(pkg = "com.android.systemui", windowTitle = "选择要共享的应用", windowId = 27, nowMs = baseMs + 700L, visibleWindows = listOf(sys27Readable.copy(windowTitle = "选择要共享的应用"), wechatFocused))).allowed)
            val dPick = runPlanProbe(gDirect, baseMs + 800L, listOf(sys27UnreadBlank))
            assertEquals("OCR_CONSENT_SUSPENDED", dPick.errorCode)
            assertTrue(gDirect.formatLiveGuardAttributionDiagnostic(debugEnabled = true).contains("trans_origin=CONFIRMED_SYSTEM"))
            assertFalse(gDirect.checkScreenshotAllowed(baseMs + 810L).allowed)
            assertFalse(gDirect.checkActionAllowed(org.json.JSONObject().put("type", "click"), baseMs + 810L).allowed)
            assertNull(gDirect.getActiveVerifiedContact(baseMs + 810L))
            // Recover directly within 1500ms transient grace
            assertLiveRecovered(gDirect, sidDirect, epDirect, baseMs, baseMs + 1_300L)

            val baseMs2 = 7_150_000L
            val (gSlow, sidSlow, epSlow) = setupSession(baseMs2)
            assertTrue(gSlow.onForegroundOrWindowChanged("com.android.systemui", "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity", 26, baseMs2 + 200L, visibleWindows = listOf(sys26Readable)).allowed)
            assertTrue(gSlow.onForegroundOrWindowChanged("com.android.systemui", ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY, 27, baseMs2 + 500L, visibleWindows = listOf(sys27Readable)).allowed)
            assertEquals("OCR_CONSENT_SUSPENDED", runPlanProbe(gSlow, baseMs2 + 800L, listOf(sys27UnreadBlank)).errorCode)
            // Pre-result readable recheck on 27 clears transient timer so later RESULT_OK within 25s succeeds
            val preCtx = gSlow.captureOcrPreSampleContext()
            val recheck = gSlow.confirmLivePreResultWaitingWindowIfMatching(
                pkg = "com.android.systemui",
                windowId = 27,
                visibleWindows = listOf(sys27Readable),
                expectedConsentSessionId = sidSlow,
                sampleStartedAtMs = baseMs2 + 1_050L,
                nowMs = baseMs2 + 1_100L,
                preSampleContext = preCtx,
            )
            assertTrue(recheck.ok && recheck.clearedToSystemWait)
            assertLiveRecovered(gSlow, sidSlow, epSlow, baseMs2, baseMs2 + 10_250L)
        }

        // 3) No timeout extension: >1500ms transient grace and >25s session TTL must expire
        run {
            val baseMs = 7_200_000L
            val (gTimeout, sidTimeout, epTimeout) = setupSession(baseMs)
            assertTrue(gTimeout.onForegroundOrWindowChanged("com.android.systemui", "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity", 26, baseMs + 200L, visibleWindows = listOf(sys26Readable)).allowed)
            assertTrue(gTimeout.onForegroundOrWindowChanged("com.android.systemui", ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY, 27, baseMs + 500L, visibleWindows = listOf(sys27Readable)).allowed)
            assertEquals("OCR_CONSENT_SUSPENDED", runPlanProbe(gTimeout, baseMs + 800L, listOf(sys27UnreadBlank)).errorCode)
            // Repeated blank probe within 1500ms keeps original transientStartMs (baseMs + 800L)
            assertEquals("OCR_CONSENT_SUSPENDED", runPlanProbe(gTimeout, baseMs + 1_500L, listOf(sys27UnreadBlank)).errorCode)
            assertFalse(gTimeout.hasActiveOcrConsentSuspension(baseMs + 2_301L))
            assertEquals(-1L, gTimeout.noteLiveOcrSystemConsentResult("live_baseline", "", epTimeout, 24, baseMs + 2_350L, sidTimeout))
            assertFalse(gTimeout.checkScreenshotAllowed(baseMs + 2_350L).allowed)
            assertFalse(gTimeout.checkActionAllowed(org.json.JSONObject().put("type", "click"), baseMs + 2_350L).allowed)

            val baseTtl = 7_300_000L
            val (gTtl, _, _) = setupSession(baseTtl)
            assertTrue(gTtl.onForegroundOrWindowChanged("com.android.systemui", "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity", 26, baseTtl + 200L, visibleWindows = listOf(sys26Readable)).allowed)
            assertTrue(gTtl.onForegroundOrWindowChanged("com.android.systemui", ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY, 27, baseTtl + 500L, visibleWindows = listOf(sys27Readable)).allowed)
            assertEquals("OCR_CONSENT_SUSPENDED", runPlanProbe(gTtl, baseTtl + 24_700L, listOf(sys27UnreadBlank)).errorCode)
            // Session expires at baseTtl + 100L + 25_000L = baseTtl + 25_100L (even though 401ms < 1500ms)
            assertFalse(gTtl.hasActiveOcrConsentSuspension(baseTtl + 25_101L))
        }

        // 4) Must still require selector, callback, and original primary window
        run {
            val baseMs = 7_400_000L
            val (gNoPick, sidNoPick, epNoPick) = setupSession(baseMs)
            assertTrue(gNoPick.onForegroundOrWindowChanged("com.android.systemui", "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity", 26, baseMs + 200L, visibleWindows = listOf(sys26Readable)).allowed)
            assertEquals("OCR_CONSENT_SUSPENDED", runPlanProbe(gNoPick, baseMs + 300L, listOf(sys26UnreadBlank)).errorCode)
            // No selector 27 -> callback rejected
            assertEquals(-1L, gNoPick.noteLiveOcrSystemConsentResult("live_baseline", "", epNoPick, 24, baseMs + 600L, sidNoPick))
            assertFalse(gNoPick.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", winId, true, baseMs + 700L, listOf(wechatFocused)))

            val baseMs2 = 7_450_000L
            val (gWrongRet, sidWrongRet, epWrongRet) = setupSession(baseMs2)
            assertTrue(gWrongRet.onForegroundOrWindowChanged("com.android.systemui", "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity", 26, baseMs2 + 200L, visibleWindows = listOf(sys26Readable)).allowed)
            assertTrue(gWrongRet.onForegroundOrWindowChanged("com.android.systemui", ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY, 27, baseMs2 + 500L, visibleWindows = listOf(sys27Readable)).allowed)
            assertEquals("OCR_CONSENT_SUSPENDED", runPlanProbe(gWrongRet, baseMs2 + 800L, listOf(sys27UnreadBlank)).errorCode)
            assertEquals(sidWrongRet, gWrongRet.noteLiveOcrSystemConsentResult("live_baseline", "", epWrongRet, 24, baseMs2 + 1_000L, sidWrongRet))
            assertTrue(gWrongRet.noteLiveOcrForegroundServiceEntered(sidWrongRet, "live_baseline", "", epWrongRet, baseMs2 + 1_050L))
            // Changed WeChat windowId (28 != 23) rejected
            assertFalse(gWrongRet.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 28, true, baseMs2 + 1_100L, listOf(wechatFocused.copy(windowId = 28))))
        }

        // 5) Negative invariants: unfocused, dialog, mismatched/unknown ID, multi-window, clone, readable-unknown, conflict, non-passive
        val negativeCases: List<Pair<String, (WeChatGuardEngine, Long) -> Unit>> = listOf(
            "unfocused" to { g, t -> runPlanProbe(g, t, listOf(sys27UnreadBlank.copy(isFocused = false, isActive = false))) },
            "dialog" to { g, t -> runPlanProbe(g, t, listOf(sys27UnreadBlank.copy(isDialog = true))) },
            "unknownId" to { g, t -> runPlanProbe(g, t, listOf(sys27UnreadBlank.copy(windowId = 39))) },
            "stalePromptIdInPickerStage" to { g, t -> runPlanProbe(g, t, listOf(sys26UnreadBlank)) },
            "invalidId" to { g, t -> runPlanProbe(g, t, listOf(sys27UnreadBlank.copy(windowId = -1))) },
            "multiWindow" to { g, t -> runPlanProbe(g, t, listOf(sys27UnreadBlank, wechatFocused)) },
            "cloneUser" to { g, t -> runPlanProbe(g, t, listOf(sys27UnreadBlank.copy(osWindowUserMatchPrimary = false))) },
            "cloneTitle" to { g, t -> runPlanProbe(g, t, listOf(sys27UnreadBlank.copy(windowTitle = "微信分身"))) },
            "readableBlankPkg" to { g, t -> runPlanProbe(g, t, listOf(sys27UnreadBlank.copy(rootReadable = true))) },
            "conflictWeChatPkg" to { g, t -> g.onWindowObservation(WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = winId, nowMs = t, visibleWindows = listOf(sys27UnreadBlank))) },
            "conflictEventId" to { g, t -> g.onWindowObservation(WindowObservationInput(pkg = "", windowId = 99, nowMs = t, visibleWindows = listOf(sys27UnreadBlank))) },
            "nonPassiveFg" to { g, t -> g.onForegroundOrWindowChanged("", "", 27, t, visibleWindows = listOf(sys27UnreadBlank)) },
        )
        negativeCases.forEachIndexed { idx, (label, trigger) ->
            val baseMs = 7_500_000L + idx * 20_000L
            val (g, sid, ep) = setupSession(baseMs)
            assertTrue(g.onForegroundOrWindowChanged("com.android.systemui", "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity", 26, baseMs + 200L, visibleWindows = listOf(sys26Readable)).allowed)
            assertTrue(g.onForegroundOrWindowChanged("com.android.systemui", ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY, 27, baseMs + 500L, visibleWindows = listOf(sys27Readable)).allowed)
            trigger(g, baseMs + 800L)
            assertFalse("$label must invalidate suspension", g.hasActiveOcrConsentSuspension(baseMs + 810L))
            assertFalse("$label must block screenshot", g.checkScreenshotAllowed(baseMs + 810L).allowed)
            assertFalse("$label must block action", g.checkActionAllowed(org.json.JSONObject().put("type", "click"), baseMs + 810L).allowed)
            assertEquals("$label must reject callback", -1L, g.noteLiveOcrSystemConsentResult("live_baseline", "", ep, 24, baseMs + 900L, sid))
            assertFalse("$label must reject restore", g.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", winId, true, baseMs + 950L, listOf(wechatFocused)))
        }
    }

    @Test
    fun lockSerializedWallClockSamplingPreventsPreIpcFalseClockRollbackWhilePreservingRealRollbackGuard() {
        val winId = 23
        val wechatFocused = VisibleWindowMeta(
            pkg = WECHAT_PACKAGE,
            windowTitle = "微信",
            windowId = winId,
            isFocused = true,
            isActive = true,
            osWindowUserMatchPrimary = true,
            rootReadable = true,
        )
        val bridgeMeta = VisibleWindowMeta(
            pkg = WeChatInAppAccountDetector.TOUCHLINK_APP_PACKAGE,
            windowTitle = "TouchLink",
            windowId = 24,
            isFocused = true,
            isActive = true,
            osWindowUserMatchPrimary = true,
            rootReadable = true,
        )
        try {
            WeChatIsolationController.engine.updateConfig(
                WeChatIsolationConfig(
                    boundWechatId = "wxid_cs_primary",
                    sameDeviceDualMode = true,
                    csSlot = WeChatSlot.PRIMARY.wire,
                    subscriptionId = "sub_clock_lock",
                    bindingVersion = 2,
                    managedProfileActive = true,
                )
            )
            val g = WeChatIsolationController.engine
            val preTapNowMs = System.currentTimeMillis()
            g.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowTitle = "微信",
                    windowId = winId,
                    nowMs = preTapNowMs,
                    visibleWindows = listOf(wechatFocused),
                )
            )
            assertTrue(g.verifyPrimaryFromLocalOcr("wxid_cs_primary", windowId = winId).allowed)
            Thread.sleep(5L)

            // Simulate user tapping =接待: consent suspension starts AFTER preTapNowMs was captured by A11y event entry,
            // while A11y IPC (getVisibleAppWindowMetas / collectInteractiveWindows) finishes later and calls guard APIs
            // using lock-serialized default wall-clock sampling + sampleGuardNowInsideLock = true.
            WeChatIsolationController.beginOcrConsentSuspension(expectedWindowId = winId, ocrMode = "live_baseline")
            val sid = g.currentPendingConsentSessionId()
            assertTrue(sid > 0L)

            // Post-IPC checkScreenshotAllowed() (default lock-sampled clock) MUST stay OCR_CONSENT_SUSPENDED, NOT CLOCK_ROLLBACK!
            val clickCheck = g.checkScreenshotAllowed()
            assertFalse(clickCheck.allowed)
            assertEquals("OCR_CONSENT_SUSPENDED", clickCheck.errorCode)
            assertTrue(g.hasActiveOcrConsentSuspension())

            // Post-IPC WindowObservationInput built with stale preTapNowMs (< createdAtMs) + sampleGuardNowInsideLock = true
            // MUST resample wall clock inside engine lock and NEVER trigger false CLOCK_ROLLBACK!
            g.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.LauncherUI",
                    windowTitle = "微信",
                    windowId = winId,
                    nowMs = preTapNowMs - 50L,
                    visibleWindows = listOf(wechatFocused),
                    sampleGuardNowInsideLock = true,
                )
            )
            assertTrue(g.hasActiveOcrConsentSuspension())

            // dispatchOwnPackageWindowStateChanged with default lock-sampled clock during IPC delay MUST confirm bridge cleanly!
            AgentAccessibilityService.dispatchOwnPackageWindowStateChanged(
                cls = WeChatInAppAccountDetector.ONE_SHOT_OCR_CONSENT_ACTIVITY,
                windowId = 24,
                visibleMetasProvider = {
                    Thread.sleep(3L)
                    listOf(bridgeMeta)
                },
            )
            assertTrue(g.hasActiveOcrConsentSuspension())

            // Transient unreadable primary after bridge confirmation with stale preTapNowMs + sampleGuardNowInsideLock = true
            // MUST stay OCR_CONSENT_SUSPENDED (never CLOCK_ROLLBACK) across both engine and onWeChatWindowEvaluated!
            val staleObsInput = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = winId,
                nowMs = preTapNowMs - 50L,
                visibleWindows = listOf(wechatFocused.copy(rootReadable = false)),
                sampleGuardNowInsideLock = true,
            )
            val obsUnreadDec = g.onWindowObservation(staleObsInput)
            assertFalse(obsUnreadDec.allowed)
            assertEquals("OCR_CONSENT_SUSPENDED", obsUnreadDec.errorCode)
            WeChatIsolationController.onWeChatWindowEvaluated(
                windowInput = staleObsInput,
                decision = obsUnreadDec,
                wsOnline = true,
                screenUnlocked = true,
            )
            assertTrue(g.hasActiveOcrConsentSuspension())
            assertFalse(g.formatLiveGuardAttributionDiagnostic(debugEnabled = true).contains("CLOCK_ROLLBACK"))

            // Conversely, a genuine OS wall-clock rollback (nowMs < createdAtMs) MUST still fail closed with CLOCK_ROLLBACK!
            val rolledBackDec = g.checkScreenshotAllowed(nowMs = preTapNowMs - 100L)
            assertFalse(rolledBackDec.allowed)
            assertEquals("WECHAT_SOURCE_UNKNOWN", rolledBackDec.errorCode)
            assertFalse(g.hasActiveOcrConsentSuspension())
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(g.formatLiveGuardAttributionDiagnostic().contains("CLOCK_ROLLBACK"))
            } else {
                assertEquals("", g.formatLiveGuardAttributionDiagnostic())
            }
        } finally {
            WeChatIsolationController.engine.updateConfig(WeChatIsolationConfig())
            WeChatIsolationController.engine.resetAllVerificationForManagedChange()
        }
    }
}
