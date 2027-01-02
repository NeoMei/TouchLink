package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatAttachmentPickerWindowTest {
    private val boundWechatId = "neomei"
    private val subId = "svc_test_picker_window"

    private fun newEngine(): WeChatGuardEngine = WeChatGuardEngine(
        WeChatIsolationConfig(
            sameDeviceDualMode = true,
            csSlot = "primary",
            boundWechatId = boundWechatId,
            subscriptionId = subId,
            bindingVersion = 2,
            managedProfileActive = true,
        )
    )

    private fun winMeta(
        winId: Int,
        osMatch: Boolean? = null,
        title: String = "",
        rootReadable: Boolean = true,
    ) = VisibleWindowMeta(
        pkg = WECHAT_PACKAGE,
        windowTitle = title,
        windowId = winId,
        isDialog = false,
        isFocused = true,
        isActive = true,
        osWindowUserMatchPrimary = osMatch,
        rootReadable = rootReadable,
    )

    private fun setupVerifiedCustomerChat(engine: WeChatGuardEngine, baseMs: Long, chatWinId: Int = 101): VerifiedContactSession {
        engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "酷客",
            expectedStableContactId = "quukk2026",
            nowMs = baseMs,
        )
        assertEquals(
            "need_private_chat",
            engine.stepContactVerificationFromOcr(
                ocrBlocks = listOf(
                    OcrLineBlock("梅雪峰", intArrayOf(240, 150, 520, 205)),
                    OcrLineBlock("微信号：$boundWechatId", intArrayOf(240, 220, 690, 265)),
                    OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
                ),
                input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = chatWinId, nowMs = baseMs + 100),
                explicitOneTimeUserConsent = true,
            ).step,
        )
        assertEquals(
            "need_contact_profile",
            engine.stepContactVerificationFromOcr(
                ocrBlocks = listOf(
                    OcrLineBlock("酷客", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("请问有现货吗？", intArrayOf(150, 230, 560, 290)),
                ),
                input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = chatWinId, nowMs = baseMs + 200),
                explicitOneTimeUserConsent = true,
            ).step,
        )
        val profileOk = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("酷客", intArrayOf(280, 150, 520, 200)),
                OcrLineBlock("微信号：quukk2026", intArrayOf(280, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = chatWinId, nowMs = baseMs + 300),
            explicitOneTimeUserConsent = true,
        )
        assertTrue(profileOk.ok)
        assertNotNull(
            engine.confirmServerContactVerification(
                localVerificationId = profileOk.session!!.verificationId,
                serverVerificationId = "ctv_picker_test_1",
                subscriptionId = subId,
                bindingVersion = 2,
                nowMs = baseMs + 400,
            ),
        )
        engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.LauncherUI",
                windowId = chatWinId,
                nodeCount = 2,
                nodes = listOf(
                    UiNodeSummary(1, "android.widget.TextView", "", "酷客", "", intArrayOf(200, 50, 400, 100), emptyList()),
                    UiNodeSummary(2, "android.widget.EditText", "", "", "", intArrayOf(100, 915, 800, 960), listOf("editable", "showing_hint")),
                ),
                visibleWindows = listOf(winMeta(chatWinId)),
                nowMs = baseMs + 500,
            ),
        )
        return engine.getActiveVerifiedContact(baseMs + 500)!!
    }

    @Test
    fun attachmentPickerTransfersAcrossAlbumPreviewFileSelectorAndReturnsToOriginChat() {
        val engine = newEngine()
        val now = System.currentTimeMillis()
        val owner = setupVerifiedCustomerChat(engine, baseMs = now - 2_000L, chatWinId = 101)
        assertEquals(101, owner.windowId)

        engine.startAttachmentPicker(owner, nowMs = now)

        // 1. LauncherUI (101) -> AlbumPreviewUI (201) with real null osWindowUserMatchPrimary
        val albumDecision = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.plugin.gallery.ui.AlbumPreviewUI",
                windowId = 201,
                nodes = listOf(UiNodeSummary(1, "android.widget.TextView", "", "图片和视频", "", intArrayOf(100, 80, 400, 130), emptyList())),
                visibleWindows = listOf(winMeta(201, osMatch = null)),
                nowMs = now + 200L,
            ),
        )
        assertTrue(albumDecision.reasonZh, albumDecision.allowed)
        assertTrue(engine.isAttachmentPicker(owner, 201, now + 250L))
        assertNull(engine.getActiveVerifiedContact(now + 250L))
        assertTrue(AttachmentPolicy.trustedWindow(winMeta(201, osMatch = null), owner.windowId, picker = true))
        val liveInAlbum = engine.attachmentContact(now + 250L)
        assertNotNull(liveInAlbum)
        assertEquals(201, liveInAlbum!!.windowId)
        assertTrue(AttachmentPolicy.sameTarget(owner, liveInAlbum, picker = true))
        assertTrue(engine.allowAttachmentTap(owner, now + 250L))

        // 2. Trailing event from closing 101 while 201 is sole visible does not trigger WINDOW_ID_CONFLICT
        val trailingOrigin = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.plugin.gallery.ui.AlbumPreviewUI",
                windowId = 101,
                nodes = emptyList(),
                visibleWindows = listOf(winMeta(201)),
                nowMs = now + 300L,
            ),
        )
        assertTrue(trailingOrigin.allowed)
        assertTrue(engine.isAttachmentPicker(owner, 201, now + 300L))

        // 3. AlbumPreviewUI (201) -> ImagePreviewUI (202)
        val previewDecision = engine.onForegroundOrWindowChanged(
            pkg = WECHAT_PACKAGE,
            activity = ".plugin.gallery.ui.ImagePreviewUI",
            windowId = 202,
            nowMs = now + 500L,
            visibleWindows = listOf(winMeta(202)),
        )
        assertTrue(previewDecision.reasonZh, previewDecision.allowed)
        assertTrue(engine.isAttachmentPicker(owner, 202, now + 550L))
        assertEquals(202, engine.attachmentContact(now + 550L)?.windowId)

        // 4. Commit taps 发送(1) -> finishAttachmentPicker() -> returns to LauncherUI (101)
        engine.finishAttachmentPicker(now + 700L)
        val returnDecision = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.LauncherUI",
                windowId = 101,
                nodes = listOf(
                    UiNodeSummary(1, "android.widget.TextView", "", "酷客", "", intArrayOf(200, 50, 400, 100), emptyList()),
                    UiNodeSummary(2, "android.widget.EditText", "", "", "", intArrayOf(100, 915, 800, 960), listOf("editable", "showing_hint")),
                ),
                visibleWindows = listOf(winMeta(101)),
                nowMs = now + 1_100L,
            ),
        )
        assertTrue(returnDecision.reasonZh, returnDecision.allowed)
        assertFalse(engine.isAttachmentPicker(owner, 101, now + 1_150L))
        val returnedContact = engine.getActiveVerifiedContact(now + 1_150L)
        assertNotNull(returnedContact)
        assertEquals(owner.windowId, returnedContact!!.windowId)
        assertTrue(VerifiedSendOcrPolicy.sameSession(owner, returnedContact))
    }

    @Test
    fun attachmentPickerRejectsNonPickerActivityCloneChooserAndExpiredWindow() {
        val engine = newEngine()
        val now = System.currentTimeMillis()
        val owner = setupVerifiedCustomerChat(engine, baseMs = now - 2_000L, chatWinId = 101)
        engine.startAttachmentPicker(owner, nowMs = now)

        // Opening another non-picker UI (e.g. group chat) during picker clears picker proof immediately.
        engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.chatting.ChatroomUI",
                windowId = 301,
                nodes = emptyList(),
                visibleWindows = listOf(winMeta(301)),
                nowMs = now + 200L,
            ),
        )
        assertFalse(engine.isAttachmentPicker(owner, 301, now + 210L))
        assertNull(engine.attachmentContact(now + 210L))
        assertFalse(engine.allowAttachmentTap(owner, now + 210L))

        // Re-verify, enter FileSelectorUI, then observe clone marker -> must block immediately.
        val owner2 = setupVerifiedCustomerChat(engine, baseMs = now + 1_000L, chatWinId = 102)
        engine.startAttachmentPicker(owner2, nowMs = now + 2_000L)
        assertTrue(
            engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.pluginsdk.ui.tools.FileSelectorUI",
                    windowId = 401,
                    nodes = emptyList(),
                    visibleWindows = listOf(winMeta(401)),
                    nowMs = now + 2_200L,
                ),
            ).allowed,
        )
        assertTrue(engine.isAttachmentPicker(owner2, 401, now + 2_250L))

        // Expired picker deadline (> 60s) must fail closed even on FileSelectorUI.
        assertFalse(engine.isAttachmentPicker(owner2, 401, now + 65_000L))
        assertFalse(engine.allowAttachmentTap(owner2, now + 65_000L))

        // Clone marker during active picker clears both picker and origin return proofs.
        val owner3 = setupVerifiedCustomerChat(engine, baseMs = now + 70_000L, chatWinId = 103)
        engine.startAttachmentPicker(owner3, nowMs = now + 71_000L)
        val cloneBlocked = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.plugin.gallery.ui.AlbumPreviewUI",
                windowTitle = "微信分身",
                windowId = 501,
                nodes = emptyList(),
                visibleWindows = listOf(winMeta(501, title = "微信分身")),
                nowMs = now + 71_200L,
            ),
        )
        assertFalse(cloneBlocked.allowed)
        assertFalse(engine.isAttachmentPicker(owner3, 501, now + 71_250L))
        assertNull(engine.attachmentContact(now + 71_250L))
        assertFalse(engine.allowAttachmentTap(owner3, now + 71_250L))
    }

    @Test
    fun translucentLocalMediaPickerSheetPreservesOriginAndRejectsForeignOrCloneStack() {
        val engine = newEngine()
        val now = System.currentTimeMillis()
        val owner = setupVerifiedCustomerChat(engine, baseMs = now - 2_000L, chatWinId = 601)
        engine.startAttachmentPicker(owner, nowMs = now)

        // Two-window stack: unfocused origin chat (601) behind focused LocalMediaPickerUI sheet (602, isDialog=true)
        val sheetMeta = winMeta(602).copy(isDialog = true, isFocused = true, isActive = true)
        val originBehind = winMeta(601).copy(isFocused = false, isActive = false)
        val enterSheet = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.plugin.picker.LocalMediaPickerUI",
                windowId = 602,
                nodes = emptyList(),
                visibleWindows = listOf(sheetMeta, originBehind),
                nowMs = now + 200L,
            ),
        )
        assertTrue(enterSheet.allowed)
        assertTrue(engine.isAttachmentPicker(owner, 602, now + 220L))
        assertTrue(engine.isTranslucentAttachmentPicker(owner, 602, now + 220L))
        assertTrue(engine.allowAttachmentTap(owner, now + 220L))

        // Translucent 3-window stack: LocalMediaPreviewUI (603) over LocalMediaPickerUI (602) over origin chat (601)
        val enterTranslucentPreview = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.plugin.picker.preview.LocalMediaPreviewUI",
                windowId = 603,
                nodes = emptyList(),
                visibleWindows = listOf(
                    winMeta(603).copy(isFocused = true, isActive = true),
                    winMeta(602).copy(isDialog = true, isFocused = false, isActive = false),
                    winMeta(601).copy(isFocused = false, isActive = false),
                ),
                nowMs = now + 350L,
            ),
        )
        assertTrue(enterTranslucentPreview.allowed)
        assertTrue(engine.isAttachmentPicker(owner, 603, now + 360L))
        assertTrue(engine.isTranslucentAttachmentPicker(owner, 603, now + 360L))
        assertTrue(engine.isKnownAttachmentPickerBackdrop(owner, 601, now + 360L))
        assertTrue(engine.isKnownAttachmentPickerBackdrop(owner, 602, now + 360L))
        assertFalse(engine.isKnownAttachmentPickerBackdrop(owner, 999, now + 360L))

        // Fullscreen ImagePreviewUI transition from sheet stays verified
        val enterPreview = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.plugin.gallery.ui.ImagePreviewUI",
                windowId = 604,
                nodes = emptyList(),
                visibleWindows = listOf(winMeta(604)),
                nowMs = now + 400L,
            ),
        )
        assertTrue(enterPreview.allowed)
        assertTrue(engine.isAttachmentPicker(owner, 604, now + 420L))
        assertFalse(engine.isTranslucentAttachmentPicker(owner, 604, now + 420L))

        // 3-window stack with an unknown 3rd window (999) instead of known picker sheet must fail closed!
        val owner3 = setupVerifiedCustomerChat(engine, baseMs = now + 10_000L, chatWinId = 801)
        engine.startAttachmentPicker(owner3, nowMs = now + 11_000L)
        assertTrue(
            engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.plugin.picker.LocalMediaPickerUI",
                    windowId = 802,
                    nodes = emptyList(),
                    visibleWindows = listOf(
                        winMeta(802).copy(isDialog = true, isFocused = true),
                        winMeta(801).copy(isFocused = false),
                    ),
                    nowMs = now + 11_100L,
                ),
            ).allowed,
        )
        val badThreeWin = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.plugin.picker.preview.LocalMediaPreviewUI",
                windowId = 803,
                nodes = emptyList(),
                visibleWindows = listOf(
                    winMeta(803).copy(isFocused = true),
                    winMeta(999).copy(isFocused = false),
                    winMeta(801).copy(isFocused = false),
                ),
                nowMs = now + 11_200L,
            ),
        )
        assertFalse(badThreeWin.allowed)
        assertFalse(engine.isAttachmentPicker(owner3, 803, now + 11_220L))

        // Two-window stack with a non-origin WeChat window (e.g. split screen or second chat) must fail closed!
        val owner2 = setupVerifiedCustomerChat(engine, baseMs = now + 20_000L, chatWinId = 701)
        engine.startAttachmentPicker(owner2, nowMs = now + 21_000L)
        val badTwoWin = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.plugin.picker.LocalMediaPickerUI",
                windowId = 702,
                nodes = emptyList(),
                visibleWindows = listOf(
                    winMeta(702).copy(isDialog = true, isFocused = true),
                    winMeta(999).copy(isFocused = false),
                ),
                nowMs = now + 21_200L,
            ),
        )
        assertFalse(badTwoWin.allowed)
        assertFalse(engine.isAttachmentPicker(owner2, 702, now + 21_220L))
    }
}
