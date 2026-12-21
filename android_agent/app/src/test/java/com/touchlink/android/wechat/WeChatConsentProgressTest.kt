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

    private fun openPicker(noteActivity: Boolean = true): WeChatGuardEngine {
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
        guard.onForegroundOrWindowChanged(picker.pkg, "MediaProjectionPermissionActivity", 26, 11_500L)
        guard.onForegroundOrWindowChanged(picker.pkg, picker.activity, 27, 11_900L)
        return guard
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
