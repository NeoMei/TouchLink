package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.agent.AgentRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class LocalScreenOcrCaptureTest {

    @After
    fun tearDown() {
        WeChatIsolationController.setContactVerificationListener(null)
        WeChatIsolationController.engine.resetAllVerificationForManagedChange()
    }

    private fun packRgbaBytes(
        width: Int,
        height: Int,
        pixelStride: Int,
        rowStride: Int,
        includeLastRowPadding: Boolean,
        leadingOffset: Int = 0,
        trailingGarbage: Int = 0,
        pixelProvider: (x: Int, y: Int) -> IntArray,
    ): ByteBuffer {
        val lastRowBytes = (width - 1) * pixelStride + 4
        val frameBytes = if (includeLastRowPadding) {
            height * rowStride
        } else {
            (height - 1) * rowStride + lastRowBytes
        }
        val raw = ByteArray(leadingOffset + frameBytes + trailingGarbage) { 0x7E.toByte() }
        for (y in 0 until height) {
            val rowBase = leadingOffset + y * rowStride
            for (x in 0 until width) {
                val rgba = pixelProvider(x, y)
                val off = rowBase + x * pixelStride
                raw[off] = (rgba[0] and 0xFF).toByte()
                raw[off + 1] = (rgba[1] and 0xFF).toByte()
                raw[off + 2] = (rgba[2] and 0xFF).toByte()
                raw[off + 3] = (rgba[3] and 0xFF).toByte()
            }
        }
        val buf = ByteBuffer.wrap(raw)
        buf.position(leadingOffset)
        buf.limit(leadingOffset + frameBytes)
        return buf
    }

    private fun expectedArgb(rgba: IntArray): Int =
        ((rgba[3] and 0xFF) shl 24) or
            ((rgba[0] and 0xFF) shl 16) or
            ((rgba[1] and 0xFF) shl 8) or
            (rgba[2] and 0xFF)

    @Test
    fun decodesFullPaddedRgbaFrameWithExactArgbPixels() {
        val w = 4
        val h = 3
        val pixelStride = 4
        val rowStride = 24
        val buf = packRgbaBytes(w, h, pixelStride, rowStride, includeLastRowPadding = true) { x, y ->
            intArrayOf(10 + x * 20, 30 + y * 40, 50 + x + y, 255)
        }

        val res = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(
            buffer = buf,
            width = w,
            height = h,
            pixelFormat = LocalScreenOcrCapture.PIXEL_FORMAT_RGBA_8888,
            pixelStride = pixelStride,
            rowStride = rowStride,
        )

        assertTrue(res.ok)
        assertNull(res.failureCode)
        val pixels = res.pixels!!
        assertEquals(w * h, pixels.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val rgba = intArrayOf(10 + x * 20, 30 + y * 40, 50 + x + y, 255)
                assertEquals(expectedArgb(rgba), pixels[y * w + x])
            }
        }
        assertEquals(0, buf.position())
    }

    @Test
    fun decodesValidFrameWhenLastRowOmitsTrailingPaddingIncludingOnePlus1080x2376() {
        val w = 4
        val h = 3
        val pixelStride = 4
        val rowStride = 24
        val buf = packRgbaBytes(w, h, pixelStride, rowStride, includeLastRowPadding = false) { x, y ->
            intArrayOf(200 - x * 10, 120 + y * 15, 40 + x * 5, 255)
        }
        assertEquals(2 * 24 + 16, buf.remaining())

        val res = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(
            buffer = buf,
            width = w,
            height = h,
            pixelFormat = LocalScreenOcrCapture.PIXEL_FORMAT_RGBA_8888,
            pixelStride = pixelStride,
            rowStride = rowStride,
        )
        assertTrue(res.ok)
        val pixels = res.pixels!!
        assertEquals(
            expectedArgb(intArrayOf(200 - 30, 120 + 30, 40 + 15, 255)),
            pixels[(h - 1) * w + (w - 1)],
        )

        val hdW = 1080
        val hdH = 2376
        val hdRowStride = 4352
        val hdLastRowValidBytes = hdW * 4
        val hdSizeWithoutTrailingPadding = (hdH - 1) * hdRowStride + hdLastRowValidBytes
        val hdRaw = ByteArray(hdSizeWithoutTrailingPadding)
        val lastRowOffset = (hdH - 1) * hdRowStride + (hdW - 1) * 4
        hdRaw[lastRowOffset] = 0x12
        hdRaw[lastRowOffset + 1] = 0x34
        hdRaw[lastRowOffset + 2] = 0x56
        hdRaw[lastRowOffset + 3] = 0xFF.toByte()
        val hdBuf = ByteBuffer.wrap(hdRaw)

        val hdRes = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(
            buffer = hdBuf,
            width = hdW,
            height = hdH,
            pixelFormat = LocalScreenOcrCapture.PIXEL_FORMAT_RGBA_8888,
            pixelStride = 4,
            rowStride = hdRowStride,
        )
        assertTrue(hdRes.ok)
        assertEquals(hdW * hdH, hdRes.pixels!!.size)
        assertEquals(0xFF123456.toInt(), hdRes.pixels!![hdW * hdH - 1])
        assertTrue(LocalScreenOcrCapture.isNearlyBlackOrBlankPixels(hdRes.pixels!!, hdW, hdH))
        val nonBlack = IntArray(hdW * hdH) { 0xFF000000.toInt() }
        for (y in 200..400) {
            val rowBase = y * hdW
            for (x in 100..500) {
                nonBlack[rowBase + x] = 0xFFFFFFFF.toInt()
            }
        }
        assertFalse(LocalScreenOcrCapture.isNearlyBlackOrBlankPixels(nonBlack, hdW, hdH))
    }

    @Test
    fun darkScreenWithSparseBrightTextPassesWhileTransparentBrightAndBlackNoiseAreRejected() {
        val w = 1080
        val h = 2376

        val darkWithText = IntArray(w * h) { 0xFF000000.toInt() }
        for (y in listOf(232, 336, 630, 1032)) {
            for (dx in 0..7) {
                val x0 = 180 + dx * 52
                for (j in y..y + 36) {
                    for (i in x0..x0 + 32) {
                        if (i - x0 in listOf(0, 1, 2, 26, 27, 28) || j - y in listOf(0, 1, 2, 18, 19, 20, 34, 35, 36)) {
                            darkWithText[j * w + i] = -1
                        }
                    }
                }
            }
        }
        assertFalse(LocalScreenOcrCapture.isNearlyBlackOrBlankPixels(darkWithText, w, h))

        val transparentBright = IntArray(w * h) { 0x00FFFFFF }
        assertTrue(LocalScreenOcrCapture.isNearlyBlackOrBlankPixels(transparentBright, w, h))

        val smallTransparentBright = IntArray(100 * 120) { 0x00FFFFFF }
        assertTrue(LocalScreenOcrCapture.isNearlyBlackOrBlankPixels(smallTransparentBright, 100, 120))

        val blackWithNoise = IntArray(w * h) { 0xFF000000.toInt() }
        for (k in 0 until 40) {
            val nx = (k * 97 + 13) % w
            val ny = (k * 173 + 29) % h
            blackWithNoise[ny * w + nx] = 0xFFFFFFFF.toInt()
        }
        assertTrue(LocalScreenOcrCapture.isNearlyBlackOrBlankPixels(blackWithNoise, w, h))

        val smallBlackWithNoise = IntArray(100 * 120) { 0xFF010101.toInt() }
        smallBlackWithNoise[10 * 100 + 20] = 0xFFFFFFFF.toInt()
        smallBlackWithNoise[55 * 100 + 70] = 0xFFFFFFFF.toInt()
        assertTrue(LocalScreenOcrCapture.isNearlyBlackOrBlankPixels(smallBlackWithNoise, 100, 120))
    }

    @Test
    fun singleFrameCaptureStateAllowsOnlyOneHandoffAndClosesOnTimeoutOrCancel() {
        val state = LocalScreenOcrCapture.SingleFrameCaptureState<String>()
        val discarded = mutableListOf<String>()

        assertTrue(state.tryStore("frame1") { discarded.add(it) })
        assertFalse(state.tryStore("frame2") { discarded.add(it) })
        assertEquals(listOf("frame2"), discarded)

        assertEquals("frame1", state.closeAndTake())
        assertTrue(state.isClosed())
        assertNull(state.closeAndTake())
        assertFalse(state.tryStore("frame3") { discarded.add(it) })
        assertEquals(listOf("frame2", "frame3"), discarded)

        var callbackRanAfterClose = false
        state.withAcceptLock { canAccept ->
            if (canAccept) callbackRanAfterClose = true
        }
        assertFalse(callbackRanAfterClose)

        val cancelState = LocalScreenOcrCapture.SingleFrameCaptureState<String>()
        assertTrue(cancelState.tryStore("pending") { discarded.add(it) })
        cancelState.closeAndDiscard { discarded.add(it) }
        assertTrue(cancelState.isClosed())
        assertNull(cancelState.closeAndTake())
        assertEquals(listOf("frame2", "frame3", "pending"), discarded)
    }

    @Test
    fun decodesWithNonZeroBufferPositionAndRejectsLimitShortfallDespiteLargeCapacity() {
        val w = 3
        val h = 2
        val pixelStride = 4
        val rowStride = 16
        val buf = packRgbaBytes(
            width = w,
            height = h,
            pixelStride = pixelStride,
            rowStride = rowStride,
            includeLastRowPadding = false,
            leadingOffset = 24,
            trailingGarbage = 12,
        ) { x, y ->
            intArrayOf(80 + x, 90 + y, 100 + x + y, 255)
        }
        val expectedRemaining = 16 + 12
        assertEquals(24, buf.position())
        assertEquals(expectedRemaining, buf.remaining())

        val okRes = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(
            buffer = buf,
            width = w,
            height = h,
            pixelFormat = LocalScreenOcrCapture.PIXEL_FORMAT_RGBA_8888,
            pixelStride = pixelStride,
            rowStride = rowStride,
        )
        assertTrue(okRes.ok)
        assertEquals(expectedArgb(intArrayOf(80, 90, 100, 255)), okRes.pixels!![0])
        assertEquals(expectedArgb(intArrayOf(82, 91, 103, 255)), okRes.pixels!![5])
        assertEquals(24, buf.position())
        assertEquals(24 + expectedRemaining, buf.limit())

        buf.limit(24 + expectedRemaining - 1)
        val truncatedByLimit = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(
            buffer = buf,
            width = w,
            height = h,
            pixelFormat = LocalScreenOcrCapture.PIXEL_FORMAT_RGBA_8888,
            pixelStride = pixelStride,
            rowStride = rowStride,
        )
        assertFalse(truncatedByLimit.ok)
        assertEquals(LocalScreenOcrCapture.FrameDecodeFailureCode.BUFFER_TRUNCATED, truncatedByLimit.failureCode)
    }

    @Test
    fun rejectsTruncatedValidPixelsUnsupportedFormatIllegalStrideAndDimensionOverflow() {
        val w = 4
        val h = 3
        val validWithoutLastPadding = packRgbaBytes(w, h, 4, 24, includeLastRowPadding = false) { _, _ ->
            intArrayOf(50, 60, 70, 255)
        }
        validWithoutLastPadding.limit(validWithoutLastPadding.limit() - 1)

        val truncRes = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(
            buffer = validWithoutLastPadding,
            width = w,
            height = h,
            pixelFormat = LocalScreenOcrCapture.PIXEL_FORMAT_RGBA_8888,
            pixelStride = 4,
            rowStride = 24,
        )
        assertFalse(truncRes.ok)
        assertEquals(LocalScreenOcrCapture.FrameDecodeFailureCode.BUFFER_TRUNCATED, truncRes.failureCode)

        val nullBuf = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(
            buffer = null,
            width = w,
            height = h,
            pixelFormat = LocalScreenOcrCapture.PIXEL_FORMAT_RGBA_8888,
            pixelStride = 4,
            rowStride = 16,
        )
        assertEquals(LocalScreenOcrCapture.FrameDecodeFailureCode.BUFFER_TRUNCATED, nullBuf.failureCode)

        val badFmt = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(
            buffer = ByteBuffer.allocate(64),
            width = 2,
            height = 2,
            pixelFormat = 35,
            pixelStride = 4,
            rowStride = 8,
        )
        assertEquals(LocalScreenOcrCapture.FrameDecodeFailureCode.UNSUPPORTED_FORMAT, badFmt.failureCode)

        for (badPixelStride in listOf(0, -4, 1, 2, 3)) {
            val badPs = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(
                buffer = ByteBuffer.allocate(64),
                width = 2,
                height = 2,
                pixelFormat = LocalScreenOcrCapture.PIXEL_FORMAT_RGBA_8888,
                pixelStride = badPixelStride,
                rowStride = 16,
            )
            assertEquals(LocalScreenOcrCapture.FrameDecodeFailureCode.INVALID_STRIDE, badPs.failureCode)
        }

        val badRsTooSmall = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(
            buffer = ByteBuffer.allocate(64),
            width = 4,
            height = 2,
            pixelFormat = LocalScreenOcrCapture.PIXEL_FORMAT_RGBA_8888,
            pixelStride = 4,
            rowStride = 12,
        )
        assertEquals(LocalScreenOcrCapture.FrameDecodeFailureCode.INVALID_STRIDE, badRsTooSmall.failureCode)

        val badRsZero = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(
            buffer = ByteBuffer.allocate(64),
            width = 4,
            height = 2,
            pixelFormat = LocalScreenOcrCapture.PIXEL_FORMAT_RGBA_8888,
            pixelStride = 4,
            rowStride = 0,
        )
        assertEquals(LocalScreenOcrCapture.FrameDecodeFailureCode.INVALID_STRIDE, badRsZero.failureCode)

        val badDims = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(
            buffer = ByteBuffer.allocate(64),
            width = 0,
            height = 2,
            pixelFormat = LocalScreenOcrCapture.PIXEL_FORMAT_RGBA_8888,
            pixelStride = 4,
            rowStride = 8,
        )
        assertEquals(LocalScreenOcrCapture.FrameDecodeFailureCode.INVALID_DIMENSIONS, badDims.failureCode)

        val overflowA = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(
            buffer = ByteBuffer.allocate(64),
            width = 65536,
            height = 65536,
            pixelFormat = LocalScreenOcrCapture.PIXEL_FORMAT_RGBA_8888,
            pixelStride = 4,
            rowStride = 65536 * 4,
        )
        assertEquals(LocalScreenOcrCapture.FrameDecodeFailureCode.DIMENSION_OVERFLOW, overflowA.failureCode)

        val overflowB = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(
            buffer = ByteBuffer.allocate(64),
            width = 50000,
            height = 50000,
            pixelFormat = LocalScreenOcrCapture.PIXEL_FORMAT_RGBA_8888,
            pixelStride = 4,
            rowStride = 50000 * 4,
        )
        assertEquals(LocalScreenOcrCapture.FrameDecodeFailureCode.DIMENSION_OVERFLOW, overflowB.failureCode)
    }

    @Test
    fun supportsPixelStrideGreaterThanFourAndRejectsTruncatedLastPixel() {
        val w = 2
        val h = 2
        val pixelStride = 8
        val rowStride = 20
        val buf = packRgbaBytes(w, h, pixelStride, rowStride, includeLastRowPadding = false) { x, y ->
            intArrayOf(11 + x, 22 + y, 33 + x + y, 255)
        }
        assertEquals(20 + 12, buf.remaining())

        val okRes = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(
            buffer = buf,
            width = w,
            height = h,
            pixelFormat = LocalScreenOcrCapture.PIXEL_FORMAT_RGBA_8888,
            pixelStride = pixelStride,
            rowStride = rowStride,
        )
        assertTrue(okRes.ok)
        assertEquals(expectedArgb(intArrayOf(12, 23, 35, 255)), okRes.pixels!![3])

        buf.limit(buf.limit() - 1)
        val failRes = LocalScreenOcrCapture.decodeRgbaFrameToArgbPixels(
            buffer = buf,
            width = w,
            height = h,
            pixelFormat = LocalScreenOcrCapture.PIXEL_FORMAT_RGBA_8888,
            pixelStride = pixelStride,
            rowStride = rowStride,
        )
        assertFalse(failRes.ok)
        assertEquals(LocalScreenOcrCapture.FrameDecodeFailureCode.BUFFER_TRUNCATED, failRes.failureCode)
    }

    @Test
    fun classifiesBlackFramesTimeoutsAndSafeTelemetryWithoutSensitiveFields() {
        val black = IntArray(100 * 120) { 0xFF010101.toInt() }
        val transparentBlank = IntArray(100 * 120) { 0 }
        val visible = IntArray(100 * 120) { 0xFFEDEDED.toInt() }
        assertTrue(LocalScreenOcrCapture.isNearlyBlackOrBlankPixels(black, 100, 120))
        assertTrue(LocalScreenOcrCapture.isNearlyBlackOrBlankPixels(transparentBlank, 100, 120))
        assertFalse(LocalScreenOcrCapture.isNearlyBlackOrBlankPixels(visible, 100, 120))

        val noFrame = LocalScreenOcrCapture.classifyCaptureTimeoutOutcome(0, 0, 0, 0, false)
        assertEquals("OCR_NO_FRAME", noFrame.first)

        val cancelled = LocalScreenOcrCapture.classifyCaptureTimeoutOutcome(0, 0, 0, 0, true)
        assertEquals("OCR_CONSENT_CANCELLED", cancelled.first)

        val blankFrame = LocalScreenOcrCapture.classifyCaptureTimeoutOutcome(4, 4, 4, 0, false)
        assertEquals("OCR_BLANK_FRAME", blankFrame.first)

        val decodeFailed = LocalScreenOcrCapture.classifyCaptureTimeoutOutcome(5, 0, 0, 5, false)
        assertEquals("OCR_FRAME_DECODE_FAILED", decodeFailed.first)

        val telemetry = LocalScreenOcrCapture.formatSafeCaptureTelemetry("OCR_FRAME_DECODE_FAILED", 5, 0, 0, 5, false)
        assertEquals("status=OCR_FRAME_DECODE_FAILED avail=5 decoded=0 blank=0 decode_fail=5 proj_stop=0", telemetry)
        assertTrue(telemetry.matches(Regex("^status=[A-Z0-9_]+ avail=\\d+ decoded=\\d+ blank=\\d+ decode_fail=\\d+ proj_stop=[01]$")))
    }

    @Test
    fun passiveContactProbeDoesNotEmitGoToMeTabWhenPrimaryWeChatNodesAreUnreadable() {
        WeChatIsolationController.engine.updateConfig(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                csSlot = "primary",
                managerSlot = "clone",
                boundWechatId = "wxid_cs_primary",
                subscriptionId = "sub_1",
                bindingVersion = 1,
            )
        )
        val emitted = mutableListOf<ContactVerificationResult>()
        WeChatIsolationController.setContactVerificationListener { res -> emitted.add(res) }
        WeChatIsolationController.engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "林女士",
            nowMs = 10_000L,
        )

        val unreadablePrimary = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            windowTitle = "微信",
            windowId = 42,
            nodes = emptyList(),
            visibleWindows = listOf(
                VisibleWindowMeta(
                    pkg = WECHAT_PACKAGE,
                    windowTitle = "微信",
                    windowId = 42,
                    rootReadable = true,
                    osWindowUserMatchPrimary = true,
                    isActive = true,
                    isFocused = true,
                )
            ),
            nowMs = 10_500L,
        )
        val passiveRes = WeChatIsolationController.onPassiveContactVerificationStep(unreadablePrimary)
        assertNull(passiveRes)
        assertTrue(emitted.isEmpty())

        val cloneWindow = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            windowTitle = "微信(分身)",
            windowId = 99,
            nodes = emptyList(),
            osWindowUserMatchPrimary = false,
            nowMs = 11_000L,
        )
        val blockedRes = WeChatIsolationController.onPassiveContactVerificationStep(cloneWindow)
        assertNotNull(blockedRes)
        assertEquals("CLONE_WINDOW_FORBIDDEN", blockedRes!!.errorCode)
        assertEquals(1, emitted.size)
    }

    @Test
    fun passiveProbeWithNoOsUserSignalPreservesTheLastExplicitOcrFailure() {
        val controller = WeChatIsolationController
        controller.engine.updateConfig(WeChatIsolationConfig(boundWechatId = "wxid_test_01"))
        controller.engine.startContactVerificationFlow(ContactVerificationRole.CUSTOMER)
        val emitted = mutableListOf<ContactVerificationResult>()
        controller.setContactVerificationListener { emitted.add(it) }
        val window = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            windowId = 42,
            visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 42)),
        )
        AgentRuntime.setWechatVerification(false, "")
        val failure = "OCR_NO_FRAME: 未收到屏幕画面"
        AgentRuntime.setWechatContactVerifyStatus(failure)
        val decision = controller.engine.onWindowObservation(window)
        controller.onWeChatWindowEvaluated(window, decision, wsOnline = true, screenUnlocked = true)
        assertFalse(decision.allowed)
        assertEquals("WECHAT_SOURCE_UNKNOWN", decision.errorCode)
        assertFalse(AgentRuntime.wechatPrimaryVerified.value)
        assertEquals(failure, AgentRuntime.wechatContactVerifyStatus.value)
        assertTrue(emitted.isEmpty())
        // A real loss of previously verified identity still needs a new prompt.
        AgentRuntime.setWechatVerification(true, "wxid_test_01")
        controller.onWeChatWindowEvaluated(window, decision, wsOnline = true, screenUnlocked = true)
        assertFalse(AgentRuntime.wechatPrimaryVerified.value)
        assertEquals("WECHAT_PRIMARY_UNVERIFIED", emitted.single().errorCode)
        emitted.clear()
        val mixed = window.copy(visibleWindows = window.visibleWindows + VisibleWindowMeta(pkg = "other.app"))
        assertNotNull(controller.onPassiveContactVerificationStep(mixed))
        assertFalse(controller.engine.checkScreenshotAllowed().allowed)
        assertEquals(1, emitted.size)
    }

    @Test
    fun partialTreeNeedsExplicitOcrOnlyForAnIsolatedUnverifiedWeChatWindow() {
        val controller = WeChatIsolationController
        val win = VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 42)
        val partial = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            windowId = 42,
            visibleWindows = listOf(win),
            nodes = listOf(UiNodeSummary(
                id = 1, cls = "TextView", res = "", text = "我", desc = "",
                bounds = intArrayOf(750, 910, 950, 960), flags = emptyList(),
            )),
        )
        val unknown = WeChatGuardEngine(WeChatIsolationConfig(boundWechatId = "wxid_test_01"))
            .onWindowObservation(partial)
        assertFalse(unknown.allowed)
        assertTrue(controller.needsVerificationOcr(partial, unknown))
        val verified = GuardDecision(allowed = true, source = WeChatWindowSource.PRIMARY_VERIFIED,
            inAppAccountVerified = true)
        assertFalse(controller.needsVerificationOcr(partial, verified))
        assertTrue(controller.needsVerificationOcr(partial.copy(nodes = emptyList()), verified))
        for (unsafe in listOf(
            partial.copy(visibleWindows = listOf(win, win.copy(windowId = 99))),
            partial.copy(visibleWindows = listOf(win.copy(rootReadable = false))),
            partial.copy(visibleWindows = listOf(win.copy(windowId = 99))),
            partial.copy(visibleWindows = listOf(win.copy(osWindowUserMatchPrimary = false))),
            partial.copy(windowTitle = "微信(分身)"),
            partial.copy(osWindowUserMatchPrimary = false),
            partial.copy(pkg = "other.app"),
        )) assertFalse(controller.needsVerificationOcr(unsafe, unknown))
        for (code in listOf("IN_APP_ACCOUNT_SWITCH_UI", "IN_APP_ACCOUNT_SWITCHED", "MANAGER_INPUT_SOURCE_UNKNOWN")) {
            assertFalse(controller.needsVerificationOcr(partial, unknown.copy(errorCode = code)))
        }
    }

    @Test
    fun verificationPromptsShowProgressOrSpecificFailureWithoutIdentity() {
        fun prompt(step: String, code: String = "") = WeChatUiGuidance.verificationPrompt(
            ContactVerificationResult(false, step, code, "wxid_test_01")
        )
        assertEquals("已核主号，去私聊核验", prompt("need_private_chat"))
        assertEquals("点对方头像再核验", prompt("need_contact_profile"))
        assertEquals("未读到我页账号", prompt("need_primary_me_tab", "OCR_ME_TAB_NOT_FOUND"))
        assertEquals("识字不清，请重试", prompt("need_primary_me_tab", "OCR_LOW_CONFIDENCE"))
        assertEquals("请切回绑定的主号", prompt("need_primary_me_tab", "IN_APP_ACCOUNT_SWITCHED"))
        assertFalse(prompt("blocked", "BAD_INPUT").contains("wxid_test_01"))
    }

    @Test
    fun sanitizeConfidenceRejectsZeroInvalidOutOfRangeAndPreservesVerbatimAndDarkLightSegmentation() {
        assertEquals(0.0f, LocalScreenOcrCapture.sanitizeOcrConfidence(0.0f), 0.0f)
        assertEquals(0.0f, LocalScreenOcrCapture.sanitizeOcrConfidence(Float.NaN), 0.0f)
        assertEquals(0.0f, LocalScreenOcrCapture.sanitizeOcrConfidence(-0.25f), 0.0f)
        assertEquals(0.0f, LocalScreenOcrCapture.sanitizeOcrConfidence(1.2f), 0.0f)
        assertEquals(0.0f, LocalScreenOcrCapture.sanitizeOcrConfidence(Float.POSITIVE_INFINITY), 0.0f)
        assertEquals(0.0f, LocalScreenOcrCapture.sanitizeOcrConfidence(Float.NEGATIVE_INFINITY), 0.0f)
        assertEquals(0.699f, LocalScreenOcrCapture.sanitizeOcrConfidence(0.699f), 0.0001f)
        assertEquals(0.70f, LocalScreenOcrCapture.sanitizeOcrConfidence(0.70f), 0.0001f)
        assertEquals(0.95f, LocalScreenOcrCapture.sanitizeOcrConfidence(0.95f), 0.0001f)
        assertEquals(1.0f, LocalScreenOcrCapture.sanitizeOcrConfidence(1.0f), 0.0f)

        val verbatimText = "Blue XL-482 / 订单 #A-09 (测试)"
        val badScores = listOf(0.0f, Float.NaN, -0.1f, 1.2f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)
        for (score in badScores) {
            val blk = LocalScreenOcrCapture.toNormalizedLineBlock(
                rawText = "  $verbatimText  ",
                left = 140,
                top = 280,
                right = 560,
                bottom = 340,
                widthPx = 1000,
                heightPx = 1000,
                rawConfidence = score,
            )
            assertNotNull(blk)
            assertEquals(verbatimText, blk!!.text)
            assertEquals(0.0f, blk.confidence, 0.0f)
            assertFalse(WeChatChatBackfillVerifier.hasValidHighConfidence(blk.confidence))
        }

        val goodBlk = LocalScreenOcrCapture.toNormalizedLineBlock(
            rawText = "  $verbatimText  ",
            left = 140,
            top = 280,
            right = 560,
            bottom = 340,
            widthPx = 1000,
            heightPx = 1000,
            rawConfidence = 0.88f,
        )!!
        assertEquals(verbatimText, goodBlk.text)
        assertEquals(0.88f, goodBlk.confidence, 0.0001f)
        assertTrue(WeChatChatBackfillVerifier.hasValidHighConfidence(goodBlk.confidence))

        val themes = listOf(
            0xEDEDED to 0xFFFFFF,
            0x111111 to 0x2C2C2C,
        )
        for ((canvasRgb, bubbleRgb) in themes) {
            val segmented = LocalScreenOcrCapture.assignBubbleContainersFromSampler(
                blocks = listOf(
                    OcrLineBlock("李女士", intArrayOf(380, 55, 620, 110), 0.96f),
                    OcrLineBlock("蓝色 XL 482", intArrayOf(150, 220, 520, 260), 0.95f),
                    OcrLineBlock("已核对库存 #2", intArrayOf(150, 268, 500, 308), 0.91f),
                ),
                widthPx = 1000,
                heightPx = 1000,
                pixelReader = { px, py ->
                    if (px in 135..540 && py in 210..318) bubbleRgb else canvasRgb
                },
            )
            assertTrue(segmented[1].hasBubbleContainerProof)
            assertEquals(segmented[1].bubbleId, segmented[2].bubbleId)
            val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(segmented, "李女士")
            assertTrue(parsed.ok)
            assertEquals(listOf("蓝色 XL 482 已核对库存 #2"), parsed.items.map { it.text })
        }
    }

    @Test
    fun secondPassVerifierHandlesCorroborationConflictTimeoutCancelMissingModelAndCodec() = runBlocking {
        val rawLine = LocalScreenOcrCapture.toNormalizedLineBlock(
            rawText = "微信号:qa813567",
            left = 100,
            top = 200,
            right = 600,
            bottom = 260,
            widthPx = 1000,
            heightPx = 2000,
            rawConfidence = 0.58f,
        )!!
        val crop = PpOcrV4Codec.computeExpandedCropRect(rawLine.boundsNorm, 1000, 2000)!!
        val expectedPad = (60 * PpOcrV4Codec.DEFAULT_CROP_EXPAND_RATIO).toInt()
        assertEquals(100 - expectedPad, crop[0])
        assertEquals(200 - expectedPad, crop[1])
        assertEquals(600 + expectedPad, crop[2])
        assertEquals(260 + expectedPad, crop[3])

        val (paddedW, encoded) = PpOcrV4Codec.sampleAndEncodeBgrNchw(
            widthPx = 200,
            heightPx = 60,
            pixelReader = { px, py ->
                if (px in 20..120 && py in 10..40) 0xFF102030.toInt() else 0xFFFFFFFF.toInt()
            },
            cropRect = intArrayOf(10, 5, 190, 55),
        )!!
        assertEquals(320, paddedW)
        assertEquals(3 * 48 * 320, encoded.size)

        val dict = PpOcrV4Codec.parseCharacterDictionary("测\n试\n")
        assertEquals(listOf("", "测", "试", " "), dict)
        val logits = FloatArray(4 * 4) { 0.01f }
        logits[0 * 4 + 1] = 0.96f
        logits[1 * 4 + 0] = 0.99f
        logits[2 * 4 + 2] = 0.94f
        logits[3 * 4 + 3] = 0.90f
        val decoded = PpOcrV4Codec.decodeCtcGreedy(logits, timeSteps = 4, vocabSize = 4, dictionary = dict)
        assertEquals("测试 ", decoded.text)
        assertEquals((0.96f + 0.94f + 0.90f) / 3.0f, decoded.confidence, 0.001f)

        var closed = false
        var recycled = 0
        val secondPassCalls = mutableListOf<String>()
        val resultBlocks = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1000,
            heightPx = 1000,
            pixelReader = { _, _ -> 0xFFEDEDED.toInt() },
            recycleBitmap = { recycled++ },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(
                        widthPx: Int,
                        heightPx: Int,
                        pixelReader: (Int, Int) -> Int,
                        boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult {
                        assertEquals(0, recycled)
                        secondPassCalls.add(boundsNorm.joinToString(","))
                        return LocalScreenOcrCapture.SecondaryLineResult("离线测试", 0.98f)
                    }

                    override fun close() {
                        closed = true
                    }
                }
            },
            startRecognition = { _, onTerminal ->
                onTerminal(
                    Result.success(
                        listOf(
                            OcrLineBlock("离线测试", intArrayOf(180, 55, 620, 125), 0.55f),
                            OcrLineBlock("无效零分", intArrayOf(180, 200, 620, 260), 0.0f),
                            OcrLineBlock("高分消息", intArrayOf(180, 300, 620, 360), 0.95f),
                        )
                    ),
                ) {}
            },
        )
        assertTrue(closed)
        assertEquals(1, recycled)
        assertEquals(listOf("180,55,620,125"), secondPassCalls)
        assertEquals("离线测试", resultBlocks[0].text)
        assertEquals(0.55f, resultBlocks[0].confidence, 0.001f)
        assertEquals("离线测试", resultBlocks[0].secondaryText)
        assertEquals(0.98f, resultBlocks[0].secondaryConfidence, 0.001f)
        assertEquals("", resultBlocks[1].secondaryText)
        assertEquals(0.0f, resultBlocks[1].secondaryConfidence, 0.0f)
        assertEquals("", resultBlocks[2].secondaryText)

        var errClosed = 0
        var errRecycled = 0
        val throwingBlocks = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1000,
            heightPx = 1000,
            pixelReader = { _, _ -> 0xFF111111.toInt() },
            recycleBitmap = { errRecycled++ },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(
                        widthPx: Int,
                        heightPx: Int,
                        pixelReader: (Int, Int) -> Int,
                        boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult {
                        throw IllegalStateException("ort failure")
                    }

                    override fun close() {
                        errClosed++
                    }
                }
            },
            startRecognition = { _, onTerminal ->
                onTerminal(Result.success(listOf(OcrLineBlock("离线测试", intArrayOf(180, 55, 620, 125), 0.55f)))) {}
            },
        )
        assertEquals(1, errClosed)
        assertEquals(1, errRecycled)
        assertEquals(0.0f, throwingBlocks[0].secondaryConfidence, 0.0f)

        var missingRecycled = 0
        val missingModelBlocks = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1000,
            heightPx = 1000,
            pixelReader = { _, _ -> 0xFF111111.toInt() },
            recycleBitmap = { missingRecycled++ },
            secondPassFactory = { null },
            startRecognition = { _, onTerminal ->
                onTerminal(Result.success(listOf(OcrLineBlock("离线测试", intArrayOf(180, 55, 620, 125), 0.55f)))) {}
            },
        )
        assertEquals(1, missingRecycled)
        assertFalse(WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(missingModelBlocks[0]))
    }

    @Test
    fun secondPassHandlesNonCooperativeBlockingStartTimeoutCancelBacklogAndLateCompletionSafely() = runBlocking {
        // 1. Stuck in factory/startup (non-cooperative CountDownLatch), bounded return + late open cleanup + next request
        val startEntered = CountDownLatch(1)
        val releaseStart = CountDownLatch(1)
        val lateStartDone = CountDownLatch(1)
        val startOpenCloseCount = AtomicInteger(0)
        val startOpenRecognizeCount = AtomicInteger(0)
        val startOpenBitmapRecycle = AtomicInteger(0)
        val t0Start = System.currentTimeMillis()
        val stuckStartBlocks = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1000,
            heightPx = 1000,
            pixelReader = { _, _ -> 0xFFFFFFFF.toInt() },
            recycleBitmap = { startOpenBitmapRecycle.incrementAndGet() },
            secondPassFactory = {
                startEntered.countDown()
                releaseStart.await(5, TimeUnit.SECONDS)
                try {
                    object : LocalScreenOcrCapture.SecondaryLineVerifier {
                        override fun recognizeLine(
                            widthPx: Int,
                            heightPx: Int,
                            pixelReader: (Int, Int) -> Int,
                            boundsNorm: IntArray,
                        ): LocalScreenOcrCapture.SecondaryLineResult {
                            startOpenRecognizeCount.incrementAndGet()
                            return LocalScreenOcrCapture.SecondaryLineResult("离线测试", 0.99f)
                        }

                        override fun close() {
                            startOpenCloseCount.incrementAndGet()
                            lateStartDone.countDown()
                        }
                    }
                } finally {
                    // close() happens in worker finally; latch counts down after close()
                }
            },
            secondPassTimeoutMs = 35L,
            startRecognition = { _, onTerminal ->
                onTerminal(Result.success(listOf(OcrLineBlock("离线测试", intArrayOf(180, 55, 620, 125), 0.55f)))) {}
            },
        )
        val elapsedStart = System.currentTimeMillis() - t0Start
        assertTrue(startEntered.await(1, TimeUnit.SECONDS))
        assertTrue("bounded return expected, took=${elapsedStart}ms", elapsedStart < 1000L)
        assertEquals(0.0f, stuckStartBlocks[0].secondaryConfidence, 0.0f)
        assertEquals(0, startOpenBitmapRecycle.get())
        releaseStart.countDown()
        assertTrue(lateStartDone.await(2, TimeUnit.SECONDS))
        Thread.sleep(30L)
        assertEquals(0, startOpenRecognizeCount.get())
        assertEquals(1, startOpenCloseCount.get())
        assertEquals(1, startOpenBitmapRecycle.get())

        // 2. Stuck in non-cooperative recognizeLine + concurrent backlog rejection + late success discard + safe bitmap ownership + next request
        val recEntered = CountDownLatch(1)
        val releaseRec = CountDownLatch(1)
        val lateRecClosed = CountDownLatch(1)
        val recBitmapRecycled = AtomicInteger(0)
        val recPixelReadAfterRecycle = AtomicBoolean(false)
        val recCancelCount = AtomicInteger(0)
        val recCloseCount = AtomicInteger(0)
        val t0Rec = System.currentTimeMillis()
        val stuckRecBlocks = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1000,
            heightPx = 1000,
            pixelReader = { _, _ ->
                if (recBitmapRecycled.get() > 0) recPixelReadAfterRecycle.set(true)
                0xFFFFFFFF.toInt()
            },
            recycleBitmap = { recBitmapRecycled.incrementAndGet() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun cancel() {
                        recCancelCount.incrementAndGet()
                    }

                    override fun recognizeLine(
                        widthPx: Int,
                        heightPx: Int,
                        pixelReader: (Int, Int) -> Int,
                        boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult {
                        recEntered.countDown()
                        releaseRec.await(5, TimeUnit.SECONDS)
                        pixelReader(200, 80)
                        return LocalScreenOcrCapture.SecondaryLineResult("离线测试", 0.99f)
                    }

                    override fun close() {
                        recCloseCount.incrementAndGet()
                        lateRecClosed.countDown()
                    }
                }
            },
            secondPassTimeoutMs = 35L,
            startRecognition = { _, onTerminal ->
                onTerminal(Result.success(listOf(OcrLineBlock("离线测试", intArrayOf(180, 55, 620, 125), 0.55f)))) {}
            },
        )
        val elapsedRec = System.currentTimeMillis() - t0Rec
        assertTrue(recEntered.await(1, TimeUnit.SECONDS))
        assertTrue("bounded return expected, took=${elapsedRec}ms", elapsedRec < 1000L)
        assertEquals(0.0f, stuckRecBlocks[0].secondaryConfidence, 0.0f)
        assertEquals(1, recCancelCount.get())
        assertEquals(0, recBitmapRecycled.get())

        // Concurrent/backlog request while worker #1 is still blocked must immediately fail closed without spawning queued work
        val backlogFactoryCalled = AtomicInteger(0)
        val backlogRecycled = AtomicInteger(0)
        val backlogRes = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1000,
            heightPx = 1000,
            pixelReader = { _, _ -> 0xFFFFFFFF.toInt() },
            recycleBitmap = { backlogRecycled.incrementAndGet() },
            secondPassFactory = {
                backlogFactoryCalled.incrementAndGet()
                null
            },
            secondPassTimeoutMs = 500L,
            startRecognition = { _, onTerminal ->
                onTerminal(Result.success(listOf(OcrLineBlock("离线测试", intArrayOf(180, 55, 620, 125), 0.55f)))) {}
            },
        )
        assertEquals(0, backlogFactoryCalled.get())
        assertEquals(1, backlogRecycled.get())
        assertEquals(0.0f, backlogRes[0].secondaryConfidence, 0.0f)

        // Release worker #1 -> late success discarded, pixel read safe, single close & single recycle, then next request works!
        releaseRec.countDown()
        assertTrue(lateRecClosed.await(2, TimeUnit.SECONDS))
        Thread.sleep(30L)
        assertFalse(recPixelReadAfterRecycle.get())
        assertEquals(1, recCloseCount.get())
        assertEquals(1, recBitmapRecycled.get())

        val nextClosed = AtomicInteger(0)
        val nextRecycled = AtomicInteger(0)
        val nextBlocks = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1000,
            heightPx = 1000,
            pixelReader = { _, _ -> 0xFFEDEDED.toInt() },
            recycleBitmap = { nextRecycled.incrementAndGet() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(
                        widthPx: Int,
                        heightPx: Int,
                        pixelReader: (Int, Int) -> Int,
                        boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult =
                        LocalScreenOcrCapture.SecondaryLineResult("离线测试", 0.99f)

                    override fun close() {
                        nextClosed.incrementAndGet()
                    }
                }
            },
            startRecognition = { _, onTerminal ->
                onTerminal(Result.success(listOf(OcrLineBlock("离线测试", intArrayOf(180, 55, 620, 125), 0.55f)))) {}
            },
        )
        assertEquals("离线测试", nextBlocks[0].secondaryText)
        assertEquals(0.99f, nextBlocks[0].secondaryConfidence, 0.001f)
        assertEquals(1, nextClosed.get())
        assertEquals(1, nextRecycled.get())

        // 3. Cancellation during non-cooperative blocking recognizeLine
        val cancelEntered = CountDownLatch(1)
        val releaseCancel = CountDownLatch(1)
        val cancelDone = CountDownLatch(1)
        val cancelHookCalls = AtomicInteger(0)
        val cancelCloseCount = AtomicInteger(0)
        val cancelBitmapRecycled = AtomicInteger(0)
        val cancelReadAfterRecycle = AtomicBoolean(false)
        val cancelJob = launch(Dispatchers.Default) {
            LocalScreenOcrCapture.recognizeWithDriver(
                widthPx = 1000,
                heightPx = 1000,
                pixelReader = { _, _ ->
                    if (cancelBitmapRecycled.get() > 0) cancelReadAfterRecycle.set(true)
                    0xFFFFFFFF.toInt()
                },
                recycleBitmap = { cancelBitmapRecycled.incrementAndGet() },
                secondPassFactory = {
                    object : LocalScreenOcrCapture.SecondaryLineVerifier {
                        override fun cancel() {
                            cancelHookCalls.incrementAndGet()
                        }

                        override fun recognizeLine(
                            widthPx: Int,
                            heightPx: Int,
                            pixelReader: (Int, Int) -> Int,
                            boundsNorm: IntArray,
                        ): LocalScreenOcrCapture.SecondaryLineResult {
                            cancelEntered.countDown()
                            releaseCancel.await(5, TimeUnit.SECONDS)
                            pixelReader(200, 80)
                            return LocalScreenOcrCapture.SecondaryLineResult("离线测试", 0.99f)
                        }

                        override fun close() {
                            cancelCloseCount.incrementAndGet()
                            cancelDone.countDown()
                        }
                    }
                },
                secondPassTimeoutMs = 5000L,
                startRecognition = { _, onTerminal ->
                    onTerminal(Result.success(listOf(OcrLineBlock("离线测试", intArrayOf(180, 55, 620, 125), 0.55f)))) {}
                },
            )
        }
        assertTrue(cancelEntered.await(1, TimeUnit.SECONDS))
        cancelJob.cancel()
        cancelJob.join()
        assertTrue(cancelJob.isCancelled)
        assertEquals(1, cancelHookCalls.get())
        assertEquals(0, cancelBitmapRecycled.get())
        releaseCancel.countDown()
        assertTrue(cancelDone.await(2, TimeUnit.SECONDS))
        Thread.sleep(30L)
        assertFalse(cancelReadAfterRecycle.get())
        assertEquals(1, cancelCloseCount.get())
        assertEquals(1, cancelBitmapRecycled.get())

        // 4. Bounded preprocessing & line cap
        assertNull(
            PpOcrV4Codec.sampleAndEncodeBgrNchw(
                widthPx = 200,
                heightPx = 60,
                pixelReader = { _, _ -> 0xFFFFFFFF.toInt() },
                cropRect = intArrayOf(10, 5, 190, 55),
                shouldAbort = { true },
            )
        )
        val manyLowLines = (0 until 30).map { i ->
            OcrLineBlock("行$i", intArrayOf(150, 200 + i * 20, 450, 218 + i * 20), 0.55f)
        }
        val capCalls = AtomicInteger(0)
        LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1000,
            heightPx = 1000,
            pixelReader = { _, _ -> 0xFFFFFFFF.toInt() },
            recycleBitmap = {},
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(
                        widthPx: Int,
                        heightPx: Int,
                        pixelReader: (Int, Int) -> Int,
                        boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult {
                        capCalls.incrementAndGet()
                        return LocalScreenOcrCapture.SecondaryLineResult("行", 0.99f)
                    }

                    override fun close() {}
                }
            },
            startRecognition = { _, onTerminal ->
                onTerminal(Result.success(manyLowLines)) {}
            },
        )
        assertEquals(PpOcrV4Codec.MAX_SECOND_PASS_LINES, capCalls.get())
    }

    @Test
    fun slowColdInitDoesNotStarveMeTabOrProfileSecondPassWhileKeepingTimeoutsAndCancelSafe() = runBlocking {
        // Reproduces cold start from 088d416: Me-tab menu rows with ML Kit confidence < 0.70 get tagged
        // as chat bubbles (tags=3, menuRows=0 -> NOT_ME_TAB_SCREEN) if second-pass init exceeds timeout.
        val meBlocks = listOf(
            OcrLineBlock("微信号：qa_primary", intArrayOf(270, 130, 680, 155), 0.58f),
            OcrLineBlock("服务", intArrayOf(150, 310, 246, 330), 0.58f),
            OcrLineBlock("收藏", intArrayOf(150, 415, 246, 435), 0.58f),
            OcrLineBlock("设置", intArrayOf(150, 748, 246, 768), 0.58f),
            OcrLineBlock("微信", intArrayOf(90, 945, 160, 965), 0.92f),
            OcrLineBlock("通讯录", intArrayOf(315, 945, 435, 965), 0.92f),
            OcrLineBlock("发现", intArrayOf(590, 945, 660, 965), 0.92f),
            OcrLineBlock("我", intArrayOf(850, 945, 900, 965), 0.92f),
        )
        // Standard WeChat Me-tab styling: white full-width menu rows on #ededed canvas (x=920 has edge/arrow).
        val mePixelReader: (Int, Int) -> Int = { x, y ->
            val inRow = y in 295..355 || y in 400..460 || y in 730..790
            when {
                inRow && x in 913..928 -> 0xFFBBBBBB.toInt()
                inRow -> 0xFFFFFFFF.toInt()
                else -> 0xFFEDEDED.toInt()
            }
        }
        val slowInitDone = CountDownLatch(1)
        val coldTimedOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1000,
            heightPx = 1000,
            pixelReader = mePixelReader,
            recycleBitmap = {},
            secondPassTimeoutMs = 90L,
            secondPassFactory = {
                Thread.sleep(160L)
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(
                        widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult = LocalScreenOcrCapture.SecondaryLineResult("服务", 0.98f)
                    override fun close() {
                        slowInitDone.countDown()
                    }
                }
            },
            startRecognition = { _, onTerminal ->
                onTerminal(Result.success(meBlocks)) {}
            },
        )
        assertTrue(slowInitDone.await(2, TimeUnit.SECONDS))
        Thread.sleep(20L)
        assertEquals(0, WeChatChatBackfillVerifier.meMenuRows(coldTimedOut).size)
        assertEquals(3, coldTimedOut.count { it.hasBubbleContainerProof })
        val coldVerify = WeChatChatBackfillVerifier.verifyMeTabFromOcr(coldTimedOut, "qa_primary")
        assertFalse(coldVerify.ok)
        assertEquals("NOT_ME_TAB_SCREEN", coldVerify.errorCode)

        // 2. With bounded cold-init budget separated from inference budget, the same slow cold init (160ms)
        // + 30ms inference succeeds for Me tab without tagging menu rows as chat bubbles, and recycles cleanly.
        val meFixedRecycled = AtomicInteger(0)
        val meFixedClosed = AtomicInteger(0)
        val meFixed = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1000,
            heightPx = 1000,
            pixelReader = mePixelReader,
            recycleBitmap = { meFixedRecycled.incrementAndGet() },
            secondPassTimeoutMs = 90L,
            secondPassInitTimeoutMs = 280L,
            secondPassFactory = {
                Thread.sleep(160L)
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(
                        widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult {
                        val match = meBlocks.first { it.boundsNorm.contentEquals(boundsNorm) }
                        return LocalScreenOcrCapture.SecondaryLineResult(match.text, 0.98f)
                    }
                    override fun close() {
                        meFixedClosed.incrementAndGet()
                    }
                }
            },
            startRecognition = { _, onTerminal ->
                onTerminal(Result.success(meBlocks)) {}
            },
        )
        assertEquals(1, meFixedClosed.get())
        assertEquals(1, meFixedRecycled.get())
        assertEquals(3, WeChatChatBackfillVerifier.meMenuRows(meFixed).size)
        assertEquals(0, meFixed.count { it.hasBubbleContainerProof })
        assertTrue(WeChatChatBackfillVerifier.verifyMeTabFromOcr(meFixed, "qa_primary").ok)

        // 3. Contact profile cold start corroborates low-confidence profile landmarks and ID under slow init.
        val profileBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(280, 120, 480, 160), 0.94f),
            OcrLineBlock("微信号：wxid_customer_1", intArrayOf(280, 210, 690, 245), 0.58f),
            OcrLineBlock("朋友权限", intArrayOf(120, 420, 310, 460), 0.58f),
            OcrLineBlock("发消息", intArrayOf(380, 740, 560, 780), 0.58f),
        )
        val profileRecycled = AtomicInteger(0)
        val profileRes = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1000,
            heightPx = 1000,
            pixelReader = { _, _ -> 0xFFFFFFFF.toInt() },
            recycleBitmap = { profileRecycled.incrementAndGet() },
            secondPassTimeoutMs = 90L,
            secondPassInitTimeoutMs = 280L,
            secondPassFactory = {
                Thread.sleep(160L)
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(
                        widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult {
                        val match = profileBlocks.first { it.boundsNorm.contentEquals(boundsNorm) }
                        return LocalScreenOcrCapture.SecondaryLineResult(match.text, 0.98f)
                    }
                    override fun close() = Unit
                }
            },
            startRecognition = { _, onTerminal ->
                onTerminal(Result.success(profileBlocks)) {}
            },
        )
        assertEquals(1, profileRecycled.get())
        val profileCheck = WeChatChatBackfillVerifier.detectContactProfileFromOcr(profileRes, "qa_primary")
        assertTrue(profileCheck.errorCode, profileCheck.found)
        assertEquals("wxid_customer_1", profileCheck.wechatId)

        // 4. Init exceeding init timeout still fails cleanly without lowering thresholds, and cleans up resources.
        val overInitGate = CountDownLatch(1)
        val overInitClosed = CountDownLatch(1)
        val overInitRecognized = AtomicInteger(0)
        val overInitRecycled = AtomicInteger(0)
        val overInitBlocks = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1000,
            heightPx = 1000,
            pixelReader = mePixelReader,
            recycleBitmap = { overInitRecycled.incrementAndGet() },
            secondPassTimeoutMs = 90L,
            secondPassInitTimeoutMs = 50L,
            secondPassFactory = {
                overInitGate.await(3, TimeUnit.SECONDS)
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(
                        widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult {
                        overInitRecognized.incrementAndGet()
                        return LocalScreenOcrCapture.SecondaryLineResult("服务", 0.98f)
                    }
                    override fun close() {
                        overInitClosed.countDown()
                    }
                }
            },
            startRecognition = { _, onTerminal ->
                onTerminal(Result.success(meBlocks)) {}
            },
        )
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(overInitBlocks, "qa_primary").ok)
        assertEquals(0, overInitRecognized.get())
        overInitGate.countDown()
        assertTrue(overInitClosed.await(2, TimeUnit.SECONDS))
        Thread.sleep(20L)
        assertEquals(1, overInitRecycled.get())

        // 5. Fast init + slow inference still hits secondPassTimeoutMs bound (does NOT combine budgets).
        val inferCancelCount = AtomicInteger(0)
        val inferCloseLatch = CountDownLatch(1)
        val inferReleaseLatch = CountDownLatch(1)
        val inferRecycled = AtomicInteger(0)
        val t0Infer = System.currentTimeMillis()
        val inferTimedOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1000,
            heightPx = 1000,
            pixelReader = { _, _ -> 0xFFFFFFFF.toInt() },
            recycleBitmap = { inferRecycled.incrementAndGet() },
            secondPassTimeoutMs = 50L,
            secondPassInitTimeoutMs = 5000L,
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun cancel() {
                        inferCancelCount.incrementAndGet()
                    }
                    override fun recognizeLine(
                        widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult {
                        inferReleaseLatch.await(5, TimeUnit.SECONDS)
                        return LocalScreenOcrCapture.SecondaryLineResult("发消息", 0.99f)
                    }
                    override fun close() {
                        inferCloseLatch.countDown()
                    }
                }
            },
            startRecognition = { _, onTerminal ->
                onTerminal(Result.success(profileBlocks)) {}
            },
        )
        val inferElapsed = System.currentTimeMillis() - t0Infer
        assertTrue("inference timeout should not wait for init timeout, took=${inferElapsed}ms", inferElapsed < 800L)
        assertEquals(1, inferCancelCount.get())
        assertFalse(WeChatChatBackfillVerifier.detectContactProfileFromOcr(inferTimedOut, "qa_primary").found)
        inferReleaseLatch.countDown()
        assertTrue(inferCloseLatch.await(2, TimeUnit.SECONDS))
        Thread.sleep(20L)
        assertEquals(1, inferRecycled.get())

        // 6. Cancellation during slow cold init cancels cleanly, never infers, closes late verifier, recycles once.
        val cancelInitEntered = CountDownLatch(1)
        val cancelInitRelease = CountDownLatch(1)
        val cancelInitClosed = CountDownLatch(1)
        val cancelInitRecognized = AtomicInteger(0)
        val cancelInitRecycled = AtomicInteger(0)
        val cancelInitJob = launch(Dispatchers.Default) {
            LocalScreenOcrCapture.recognizeWithDriver(
                widthPx = 1000,
                heightPx = 1000,
                pixelReader = { _, _ -> 0xFFFFFFFF.toInt() },
                recycleBitmap = { cancelInitRecycled.incrementAndGet() },
                secondPassTimeoutMs = 5000L,
                secondPassInitTimeoutMs = 5000L,
                secondPassFactory = {
                    cancelInitEntered.countDown()
                    cancelInitRelease.await(5, TimeUnit.SECONDS)
                    object : LocalScreenOcrCapture.SecondaryLineVerifier {
                        override fun recognizeLine(
                            widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray,
                        ): LocalScreenOcrCapture.SecondaryLineResult {
                            cancelInitRecognized.incrementAndGet()
                            return LocalScreenOcrCapture.SecondaryLineResult("发消息", 0.99f)
                        }
                        override fun close() {
                            cancelInitClosed.countDown()
                        }
                    }
                },
                startRecognition = { _, onTerminal ->
                    onTerminal(Result.success(profileBlocks)) {}
                },
            )
        }
        assertTrue(cancelInitEntered.await(1, TimeUnit.SECONDS))
        cancelInitJob.cancel()
        cancelInitJob.join()
        assertTrue(cancelInitJob.isCancelled)
        cancelInitRelease.countDown()
        assertTrue(cancelInitClosed.await(2, TimeUnit.SECONDS))
        Thread.sleep(20L)
        assertEquals(0, cancelInitRecognized.get())
        assertEquals(1, cancelInitRecycled.get())
    }

    @Test
    fun recognizeWithDriverProfileIdRecheckRecoversMissedLabelOnVerifiedProfileSameFrame() = runBlocking {
        // Real ContactInfoUI geometry where primary MLKit drops the "微信号：..." row (~x=249..585, y=165..185)
        // while all remaining lines report high confidence (>0.95).
        val profileMissingWxid = listOf(
            OcrLineBlock("林女士", intArrayOf(249, 100, 380, 145), 0.99f),
            OcrLineBlock("地区：广东 深圳", intArrayOf(249, 198, 520, 222), 0.98f),
            OcrLineBlock("设置备注和标签", intArrayOf(85, 270, 390, 300), 0.98f),
            OcrLineBlock("朋友权限", intArrayOf(85, 330, 280, 360), 0.99f),
            OcrLineBlock("朋友圈", intArrayOf(85, 420, 240, 450), 0.98f),
            OcrLineBlock("发消息", intArrayOf(380, 690, 560, 735), 0.99f),
            OcrLineBlock("音视频通话", intArrayOf(350, 760, 590, 800), 0.99f),
        )
        assertEquals(
            "CONTACT_WECHAT_ID_LABEL_MISSING",
            WeChatChatBackfillVerifier.detectContactProfileFromOcr(profileMissingWxid, "qa_primary").errorCode,
        )

        // 1. Disabled meRowReader (recheckMeId=false) must NOT open secondPassFactory or recover.
        var opensWhenDisabled = 0
        val outDisabled = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2400,
            pixelReader = { _, _ -> 0xFFFFFFFF.toInt() },
            recycleBitmap = {},
            meRowReader = null,
            secondPassFactory = {
                opensWhenDisabled++
                null
            },
            startRecognition = { _, onTerminal -> onTerminal(Result.success(profileMissingWxid)) {} },
        )
        assertEquals(0, opensWhenDisabled)
        assertFalse(WeChatChatBackfillVerifier.detectContactProfileFromOcr(outDisabled, "qa_primary").found)

        // 2. Enabled meRowReader (recheckMeId=true) opens secondPassFactory ONCE, holds frame unrecycled
        //    throughout strip + multi-padding re-reads, and recovers case-exact full label + ID.
        var opens = 0
        var closes = 0
        var recycled = 0
        var calls = 0
        val observedWidths = mutableSetOf<Int>()
        val outEnabled = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2400,
            pixelReader = { _, _ -> 0xFFFFFFFF.toInt() },
            recycleBitmap = { recycled++ },
            meRowReader = { emptyList() },
            secondPassFactory = {
                opens++
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(
                        widthPx: Int,
                        heightPx: Int,
                        pixelReader: (Int, Int) -> Int,
                        boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult {
                        assertEquals("frame must stay alive until profile recheck completes", 0, recycled)
                        calls++
                        val overlapsTargetRow = boundsNorm[1] <= 178 && boundsNorm[3] >= 172 &&
                            boundsNorm[0] <= 249 && boundsNorm[2] >= 585
                        return if (overlapsTargetRow) {
                            observedWidths.add(boundsNorm[2] - boundsNorm[0])
                            LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_Pilot99Ab", 0.995f)
                        } else {
                            LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
                        }
                    }
                    override fun close() {
                        closes++
                    }
                }
            },
            startRecognition = { _, onTerminal -> onTerminal(Result.success(profileMissingWxid)) {} },
        )
        assertEquals(1, opens)
        assertEquals(1, closes)
        assertEquals(1, recycled)
        assertTrue("expected multiple padding widths sampled, got=$observedWidths", observedWidths.size >= 2)
        assertTrue("expected multi-strip + padding calls, got=$calls", calls >= 2)

        val checkExact = WeChatChatBackfillVerifier.detectContactProfileFromOcr(outEnabled, "qa_primary")
        assertTrue(checkExact.found)
        assertEquals("wxid_Pilot99Ab", checkExact.wechatId)
        assertEquals("林女士", checkExact.displayTitle)
        assertEquals("", checkExact.errorCode)
        // Must preserve exact case sensitivity — lowercase mismatch cannot pass continuity target matching.
        assertFalse(checkExact.wechatId == "wxid_pilot99ab")
    }

    @Test
    fun recheckProfileIdRejectsConflictsAmbiguityPseudoLabelsAndNonProfileLayouts() {
        val verifier = WeChatChatBackfillVerifier
        val baseProfile = listOf(
            OcrLineBlock("陈先生", intArrayOf(249, 100, 380, 145), 0.99f),
            OcrLineBlock("设置备注和标签", intArrayOf(85, 270, 390, 300), 0.98f),
            OcrLineBlock("发消息", intArrayOf(380, 690, 560, 735), 0.99f),
        )

        fun assertRejected(blocks: List<OcrLineBlock>, reader: (IntArray) -> LocalScreenOcrCapture.SecondaryLineResult?) {
            val out = verifier.recheckProfileId(blocks, reader)
            assertFalse(
                "expected no recovered profile ID for case",
                verifier.detectContactProfileFromOcr(out, "qa_primary").found,
            )
            assertTrue(out.none { it.recheckedProfileId.isNotEmpty() })
        }

        // 1. Single high-confidence read without multi-padding corroboration must be rejected.
        var singleReads = 0
        assertRejected(baseProfile) { bounds ->
            if (bounds[1] <= 175 && bounds[3] >= 170 && singleReads++ == 0) {
                LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_single_1", 0.99f)
            } else {
                LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
            }
        }

        // 2. Padding disagreement (ID differs or case differs or incomplete trailing) must be rejected.
        var padIndex = 0
        assertRejected(baseProfile) { bounds ->
            if (bounds[1] <= 175 && bounds[3] >= 170) {
                if (padIndex++ == 0) {
                    LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_Alpha_1", 0.99f)
                } else {
                    LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_alpha_1", 0.99f)
                }
            } else {
                LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
            }
        }

        // 3. Disjoint strips yielding two distinct valid IDs must be rejected as ambiguous.
        assertRejected(baseProfile) { bounds ->
            when {
                bounds[1] in 140..175 -> LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_first_1", 0.99f)
                bounds[1] in 210..245 -> LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_second_2", 0.99f)
                else -> LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
            }
        }

        // 4. Cross-line ("\n") and pseudo-labels ("备注：", "昵称：", bare ID without "微信号：") must be rejected.
        for (badText in listOf(
            "微信号：wxid_multi_1\n地区：上海",
            "备注：wxid_pseudo_1",
            "昵称：wxid_pseudo_1",
            "wxid_bare_only_1",
            "微信号：微信号",
        )) {
            assertRejected(baseProfile) { LocalScreenOcrCapture.SecondaryLineResult(badText, 0.99f) }
        }

        // 5. Disallowed screens (Me-tab, chat screen, missing profile landmarks, context-blocked, already-present primary ID)
        //    must NEVER invoke strip reader.
        val forbiddenLayouts = listOf(
            baseProfile + OcrLineBlock("设置", intArrayOf(130, 610, 235, 630)) + OcrLineBlock("服务", intArrayOf(130, 310, 235, 330)),
            baseProfile + OcrLineBlock("在吗", intArrayOf(150, 420, 240, 460), hasBubbleContainerProof = true),
            listOf(OcrLineBlock("陈先生", intArrayOf(249, 100, 380, 145), 0.99f)),
            baseProfile + OcrLineBlock("切换账号", intArrayOf(200, 500, 400, 540), 0.99f),
            baseProfile + OcrLineBlock("微信号：wxid_already_1", intArrayOf(249, 165, 585, 185), 0.99f),
        )
        for (layout in forbiddenLayouts) {
            verifier.recheckProfileId(layout) { error("strip reader must not run on forbidden/already-resolved layout") }
        }
    }
}
