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
        assertTrue(AttachmentPolicy.isPicker(".plugin.gallery.ui.MediaTabAlbumUI"))
        assertTrue(AttachmentPolicy.isPicker("com.tencent.mm.plugin.picker.LocalMediaPickerUI"))
        assertTrue(AttachmentPolicy.isPicker(".plugin.picker.preview.LocalMediaPreviewUI"))
        assertTrue(AttachmentPolicy.isPicker(".pluginsdk.ui.tools.FileSelectorUI"))
        assertTrue(AttachmentPolicy.isTranslucentSheetPicker(".plugin.picker.LocalMediaPickerUI"))
        assertTrue(AttachmentPolicy.isTranslucentSheetPicker("com.tencent.mm.plugin.picker.preview.LocalMediaPreviewUI"))
        assertTrue(AttachmentPolicy.isTranslucentPreviewPicker(".plugin.picker.preview.LocalMediaPreviewUI"))
        assertFalse(AttachmentPolicy.isTranslucentPreviewPicker(".plugin.picker.LocalMediaPickerUI"))
        assertFalse(AttachmentPolicy.isTranslucentSheetPicker(".plugin.gallery.ui.ImagePreviewUI"))
        assertTrue(AttachmentPolicy.matchesDownloadFolderLabel("Download"))
        assertTrue(AttachmentPolicy.matchesDownloadFolderLabel("Download (12)"))
        assertTrue(AttachmentPolicy.matchesDownloadFolderLabel("下载（3）"))
        assertFalse(AttachmentPolicy.matchesDownloadFolderLabel("Documents"))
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

    @Test fun ocrFolderAndSingleSendLabelsFailClosed() {
        val folder = "TL1234567890ab"
        assertTrue(AttachmentPolicy.matchesFolderLabel("TL1234567890ab", folder))
        assertTrue(AttachmentPolicy.matchesFolderLabel("TL1234567890ab (1)", folder))
        assertTrue(AttachmentPolicy.matchesFolderLabel("TL1234567890AB（1）", folder))
        assertTrue(AttachmentPolicy.matchesFolderLabel("TL1234567890ab 1", folder))
        assertFalse(AttachmentPolicy.matchesFolderLabel("TL1234567890ab (2)", folder))
        assertFalse(AttachmentPolicy.matchesFolderLabel("TL1234567890ac", folder))
        assertFalse(AttachmentPolicy.matchesFolderLabel("Download", folder))
        assertFalse(AttachmentPolicy.matchesFolderLabel("TL1234567890ab", "not-a-token"))

        assertTrue(AttachmentPolicy.isSingleSendLabel("发送(1)"))
        assertTrue(AttachmentPolicy.isSingleSendLabel("发送（1）"))
        assertTrue(AttachmentPolicy.isSingleSendLabel(" 发送 ( 1 ) "))
        assertFalse(AttachmentPolicy.isSingleSendLabel("发送"))
        assertFalse(AttachmentPolicy.isSingleSendLabel("发送(2)"))
        assertFalse(AttachmentPolicy.isSingleSendLabel("发送(10)"))

        assertEquals("聊天文件", AttachmentPolicy.stripChevronSuffix("聊天文件 ▾"))
        val inlinePt = AttachmentPolicy.findInlineLabelCenterNorm(
            "聊天文件 收藏文件 手机文件",
            intArrayOf(40, 120, 940, 160),
            "手机文件",
        )
        assertNotNull(inlinePt)
        assertTrue(inlinePt!!.first > 700 && inlinePt.second == 140)
        assertNull(AttachmentPolicy.findInlineLabelCenterNorm("手机文件 手机文件", intArrayOf(40, 120, 940, 160), "手机文件"))
        val slot0 = AttachmentPolicy.slot0PreviewTapCenterNorm(1080, 2376, 325)
        assertNotNull(slot0)
        assertEquals(110, slot0!!.first)
        assertTrue(slot0.second in 370..410)

        val origExact = AttachmentPolicy.findPreviewOriginalBoundsNorm("原图", intArrayOf(460, 915, 540, 950))
        assertArrayEquals(intArrayOf(460, 915, 540, 950), origExact)
        val origCircle = AttachmentPolicy.findPreviewOriginalBoundsNorm("○ 原图(34KB)", intArrayOf(410, 915, 590, 950))
        assertNotNull(origCircle)
        assertTrue(origCircle!![0] > 420 && origCircle[2] < 540)
        val origMerged = AttachmentPolicy.findPreviewOriginalBoundsNorm("编辑 ○原图 选择", intArrayOf(50, 915, 950, 950))
        assertNotNull(origMerged)
        assertTrue(origMerged!![0] in 350..500 && origMerged[2] in 500..700)
        assertNull(AttachmentPolicy.findPreviewOriginalBoundsNorm("这是一段包含原图字样的普通聊天文本", intArrayOf(50, 915, 950, 950)))

        val selRight = AttachmentPolicy.findPreviewSelectPointNorm("○ 选择", intArrayOf(780, 915, 940, 950))
        assertNotNull(selRight)
        assertTrue(selRight!!.first > 780)
        val selMerged = AttachmentPolicy.findPreviewSelectPointNorm("编辑 ○原图 选择", intArrayOf(50, 915, 950, 950))
        assertNotNull(selMerged)
        assertTrue(selMerged!!.first > 700)
        assertNull(AttachmentPolicy.findPreviewSelectPointNorm("选择", intArrayOf(100, 915, 220, 950)))

        val send1 = AttachmentPolicy.findSingleSendBoundsNorm("发送(1)", intArrayOf(780, 55, 950, 105))
        assertArrayEquals(intArrayOf(780, 55, 950, 105), send1)
        val send1Merged = AttachmentPolicy.findSingleSendBoundsNorm("○原图 发送（1）", intArrayOf(440, 915, 960, 955))
        assertNotNull(send1Merged)
        assertTrue((send1Merged!![0] + send1Merged[2]) / 2 > 700)
        assertNull(AttachmentPolicy.findSingleSendBoundsNorm("发送", intArrayOf(780, 55, 950, 105)))
        assertNull(AttachmentPolicy.findSingleSendBoundsNorm("发送(2)", intArrayOf(780, 55, 950, 105)))
        assertNull(AttachmentPolicy.findSingleSendBoundsNorm("发送(1)", intArrayOf(100, 55, 250, 105)))

        assertTrue(AttachmentPolicy.isStoragePermissionPromptText("请开启所有文件访问权限"))
        assertTrue(AttachmentPolicy.isStoragePermissionPromptText("去设置"))
        assertFalse(AttachmentPolicy.isStoragePermissionPromptText("Download"))
    }

    @Test fun visualLocatorsEnforceGeometryAndSingleItemConstraints() {
        // Plus button located right of white input bar [123, 925, 775, 970] at (905..972, 932..962)
        val plus = AttachmentPolicy.findPlusButtonCenterNorm(1080, 2376, intArrayOf(123, 925, 775, 970)) { x, y ->
            x in 978..1050 && y in 2215..2287
        }
        assertNotNull(plus)
        assertTrue(plus!!.first in 930..946 && plus.second in 940..954)
        assertNull(AttachmentPolicy.findPlusButtonCenterNorm(1080, 2376, intArrayOf(123, 925, 775, 970)) { _, _ -> false })

        // Single grid tile in slot 0 only (including sparse white card with an 80x80 dark square); rejects if slot 1 is also occupied
        val singleTile = AttachmentPolicy.findSingleGridTileCenterNorm(1080, 2376, 120) { x, y ->
            x in 10..260 && y in 290..540
        }
        assertNotNull(singleTile)
        assertEquals(110, singleTile!!.first)
        val sparseWhiteTile = AttachmentPolicy.findSingleGridTileCenterNorm(1080, 2376, 120) { x, y ->
            x in 40..119 && y in 330..409
        }
        assertNotNull(sparseWhiteTile)
        val multiTile = AttachmentPolicy.findSingleGridTileCenterNorm(1080, 2376, 120) { x, y ->
            (x in 10..260 || x in 280..530) && y in 290..540
        }
        assertNull(multiTile)

        // Dark backdrop preview rect with 1.5 ratio (900x600 scaled to 1080x720)
        val rect = AttachmentPolicy.findDarkBackdropMediaRect(1080, 2376, 1.5f) { x, y ->
            x in 0..1079 && y in 800..1520
        }
        assertNotNull(rect)
        // Wrong aspect ratio must fail closed
        assertNull(AttachmentPolicy.findDarkBackdropMediaRect(1080, 2376, 0.75f) { x, y ->
            x in 0..1079 && y in 800..1520
        })

        // Right-side outgoing image bubble detection ignores left-side bubbles
        val rightRects = AttachmentPolicy.findRightOutgoingImageRects(1080, 2376, 330, 2150) { x, y ->
            !(x in 520..900 && y in 1400..1650)
        }
        assertEquals(1, rightRects.size)
        val leftOnly = AttachmentPolicy.findRightOutgoingImageRects(1080, 2376, 330, 2150) { x, y ->
            !(x in 150..480 && y in 1400..1650)
        }
        assertTrue(leftOnly.isEmpty())
    }
}
