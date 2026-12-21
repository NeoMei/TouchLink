package com.touchlink.android.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
