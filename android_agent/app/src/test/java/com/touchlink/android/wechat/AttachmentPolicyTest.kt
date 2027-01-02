package com.touchlink.android.wechat

import org.junit.Assert.*
import org.junit.Test

class AttachmentPolicyTest {
    @Test fun requiresExactTypeAndBoundedSize() {
        assertTrue(AttachmentPolicy.valid("蓝色款.jpg", "image/jpeg", "image", true, 10))
        assertTrue(AttachmentPolicy.valid("客户资料.txt", "text/plain", "file", false, 100))
        assertFalse(AttachmentPolicy.valid("客户资料.txt", "text/plain", "text", false, 100))
        assertTrue(AttachmentPolicy.valid("A17.pdf", "application/pdf", "file", false, 100))
        assertTrue(AttachmentPolicy.valid("介绍.mp4", "video/mp4", "video", false, AttachmentPolicy.LIMIT))
        for (bad in listOf("../隐私.pdf", "坏\u202E.pdf", "1.png.pdf", "a.docm", "/sdcard/name.pdf")) {
            assertFalse(AttachmentPolicy.valid(bad, "application/pdf", "file", false, 30))
        }
        assertFalse(AttachmentPolicy.valid("A.pdf", "image/png", "image", false, 10))
        assertFalse(AttachmentPolicy.valid("A.pdf", "application/pdf", "file", true, 10))
        assertFalse(AttachmentPolicy.valid("A.mp4", "video/mp4", "video", false, AttachmentPolicy.LIMIT + 1))
    }

    @Test fun restrictsPickerToKnownWeChatActivities() {
        assertTrue(AttachmentPolicy.isPicker("com.tencent.mm.plugin.gallery.ui.ImagePreviewUI"))
        assertTrue(AttachmentPolicy.isPicker(".plugin.gallery.ui.AlbumPreviewUI"))
        assertTrue(AttachmentPolicy.isPicker(".pluginsdk.ui.tools.FileSelectorUI"))
        assertFalse(AttachmentPolicy.isPicker("com.tencent.mm.ui.LauncherUI"))
        assertFalse(AttachmentPolicy.isPicker("com.android.documentsui.picker.PickActivity"))
        assertFalse(AttachmentPolicy.isPicker("other.plugin.gallery.ui.ImagePreviewUI"))
    }

    @Test fun onlyGuardVerifiedPrimaryPickerMayChangeWindows() {
        val owner = VerifiedContactSession("one", ContactVerificationRole.CUSTOMER, "wxid_client", "客户", primaryWechatId = "cs",
            windowId = 10, chatEntered = true, serverVerificationId = "proof", bindingVersion = 3, subscriptionId = "sub")
        val picker = owner.copy(windowId = 11)
        assertTrue(AttachmentPolicy.sameTarget(owner, picker, true))
        assertFalse(AttachmentPolicy.sameTarget(owner, picker, false))
        for (bad in listOf(picker.copy(serverVerificationId = "new"), picker.copy(stableContactId = "another"),
            picker.copy(subscriptionId = "sub2"), picker.copy(bindingVersion = 4), picker.copy(cloneSlot = "clone"),
            picker.copy(androidUserId = 999), picker.copy(role = ContactVerificationRole.MANAGER))) {
            assertFalse(AttachmentPolicy.sameTarget(owner, bad, true))
        }
        val window = VisibleWindowMeta(WECHAT_PACKAGE, windowId = 11, isFocused = true, osWindowUserMatchPrimary = true)
        assertTrue(AttachmentPolicy.trustedWindow(window, 10, true))
        assertTrue(AttachmentPolicy.trustedWindow(window.copy(osWindowUserMatchPrimary = null), 10, true))
        assertFalse(AttachmentPolicy.trustedWindow(window, 10, false))
        for (bad in listOf(window.copy(isDialog = true), window.copy(rootReadable = false),
            window.copy(osWindowUserMatchPrimary = false), window.copy(pkg = "com.android.documentsui"),
            window.copy(windowTitle = "微信分身"), window.copy(isFocused = false))) {
            assertFalse(AttachmentPolicy.trustedWindow(bad, 10, true))
        }
    }

    @Test fun previewDecodeLimitIsIndependentOfPhotoOrientation() {
        assertEquals(4, AttachmentPolicy.previewSampleSize(4032, 3024))
        assertEquals(4, AttachmentPolicy.previewSampleSize(3024, 4032))
        assertEquals(1, AttachmentPolicy.previewSampleSize(600, 1024))
        assertEquals(2, AttachmentPolicy.previewSampleSize(1025, 600))
        assertTrue(runCatching { AttachmentPolicy.previewSampleSize(0, 100) }.isFailure)
        assertTrue(runCatching { AttachmentPolicy.previewSampleSize(100, 16385) }.isFailure)
    }

    @Test fun rejectsBlankAndDifferentPreviews() {
        val pixels = IntArray(256) { it * 0x010101 }
        assertTrue(AttachmentPolicy.matches(pixels, pixels.copyOf()))
        assertFalse(AttachmentPolicy.matches(pixels, pixels.reversedArray()))
        assertFalse(AttachmentPolicy.matches(IntArray(256), IntArray(256)))
        assertFalse(AttachmentPolicy.matches(pixels, intArrayOf()))
    }
}
