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
        // The shared engine retains its last window source across verification resets.
        // Leave the simulated clone window before another test starts OCR verification.
        WeChatIsolationController.engine.onForegroundOrWindowChanged(pkg = "fixture.launcher")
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
            assertEquals(listOf("蓝色 XL 482已核对库存 #2"), parsed.items.map { it.text })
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

    private fun buildSyntheticProfilePixelReader(
        widthPx: Int,
        heightPx: Int,
        darkMode: Boolean = false,
        titleNorm: IntArray = intArrayOf(255, 110, 408, 134),
        idRowsNorm: List<IntArray> = listOf(intArrayOf(256, 165, 583, 183)),
        denseBelowNorm: IntArray? = intArrayOf(256, 191, 510, 209),
        avatarNorm: IntArray? = intArrayOf(48, 96, 232, 224),
        rightIconNorm: IntArray? = intArrayOf(895, 163, 948, 186),
        dividerYNrom: Int? = 236,
    ): (Int, Int) -> Int {
        val bgColor = if (darkMode) 0xFF191919.toInt() else 0xFFFFFFFF.toInt()
        val inkColor = if (darkMode) 0xFFB8B8B8.toInt() else 0xFF4F4F4F.toInt()
        val avatarColor = if (darkMode) 0xFF4E6B8A.toInt() else 0xFF2B6CB0.toInt()
        val dividerColor = if (darkMode) 0xFF2B2B2B.toInt() else 0xFFEAEAEA.toInt()

        fun inNormRect(px: Int, py: Int, r: IntArray): Boolean {
            val nx1 = (r[0] * widthPx) / 1000
            val ny1 = (r[1] * heightPx) / 1000
            val nx2 = (r[2] * widthPx + 999) / 1000
            val ny2 = (r[3] * heightPx + 999) / 1000
            return px in nx1 until nx2 && py in ny1 until ny2
        }

        fun inTextStroke(px: Int, py: Int, r: IntArray): Boolean {
            val nx1 = (r[0] * widthPx) / 1000
            val ny1 = (r[1] * heightPx) / 1000
            val nx2 = (r[2] * widthPx + 999) / 1000
            val ny2 = (r[3] * heightPx + 999) / 1000
            if (px !in nx1 until nx2 || py !in ny1 until ny2) return false
            // Render crisp glyph-like vertical & horizontal strokes touching exact outer border pixels.
            if (px == nx1 || px == nx2 - 1 || py == ny1 || py == ny2 - 1) return true
            val relX = px - nx1
            val relY = py - ny1
            return (relX % 5 < 3) && (relY % 4 < 3)
        }

        return { px, py ->
            when {
                avatarNorm != null && inNormRect(px, py, avatarNorm) -> avatarColor
                rightIconNorm != null && inNormRect(px, py, rightIconNorm) -> avatarColor
                inTextStroke(px, py, titleNorm) -> inkColor
                idRowsNorm.any { inTextStroke(px, py, it) } -> inkColor
                denseBelowNorm != null && inTextStroke(px, py, denseBelowNorm) -> inkColor
                dividerYNrom != null && py == ((dividerYNrom * heightPx) / 1000) -> dividerColor
                else -> bgColor
            }
        }
    }

    @Test
    fun recognizeWithDriverProfileIdRecheckRecoversMissedLabelOnVerifiedProfileSameFrame() = runBlocking {
        // Test across multiple screen resolutions, dark/light themes, adjacent avatar, far icon, and dense lower line,
        // both WITH and WITHOUT an unlabelled/partial MLKit candidate at (256,165..583,183).
        data class Scenario(val w: Int, val h: Int, val dark: Boolean, val hasCandidateHint: Boolean)
        val scenarios = listOf(
            Scenario(1080, 2400, dark = false, hasCandidateHint = false),
            Scenario(1080, 2400, dark = true, hasCandidateHint = true),
            Scenario(720, 1600, dark = false, hasCandidateHint = false),
            Scenario(1440, 3200, dark = true, hasCandidateHint = true),
        )

        for (sc in scenarios) {
            val profileMissingWxid = buildList {
                add(OcrLineBlock("林女士", intArrayOf(255, 110, 408, 134), 0.99f))
                if (sc.hasCandidateHint) {
                    add(OcrLineBlock("wx*", intArrayOf(256, 165, 583, 183), 0.55f))
                }
                add(OcrLineBlock("地区：广东 深圳", intArrayOf(256, 191, 510, 209), 0.98f))
                add(OcrLineBlock("朋友资料", intArrayOf(85, 250, 280, 280), 0.98f))
                add(OcrLineBlock("发消息", intArrayOf(380, 690, 560, 735), 0.99f))
                add(OcrLineBlock("音视频通话", intArrayOf(350, 760, 590, 800), 0.99f))
            }
            val pixelReader = buildSyntheticProfilePixelReader(widthPx = sc.w, heightPx = sc.h, darkMode = sc.dark)

            // Verify disabled meRowReader (recheckMeId=false) must NOT open secondPassFactory.
            var opensWhenDisabled = 0
            val outDisabled = LocalScreenOcrCapture.recognizeWithDriver(
                widthPx = sc.w,
                heightPx = sc.h,
                pixelReader = pixelReader,
                recycleBitmap = {},
                meRowReader = null,
                secondPassFactory = {
                    opensWhenDisabled++
                    null
                },
                startRecognition = { _, onTerminal -> onTerminal(Result.success(profileMissingWxid)) {} },
            )
            assertEquals(if (sc.hasCandidateHint) 1 else 0, opensWhenDisabled)
            assertFalse(WeChatChatBackfillVerifier.detectContactProfileFromOcr(outDisabled, "qa_primary").found)

            // Enabled meRowReader: verifier inspects actual pixel crop and FAILS on wide crops, avatar, icons, or dense rows.
            var opens = 0
            var closes = 0
            var recycled = 0
            val probedTightAndSmallPads = ArrayList<IntArray>()
            val allExactProbes = ArrayList<List<Int>>()
            val outEnabled = LocalScreenOcrCapture.recognizeWithDriver(
                widthPx = sc.w,
                heightPx = sc.h,
                pixelReader = pixelReader,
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
                            // Low-confidence fragment (0.55) cropped with +12% could hit here; return empty to ensure
                            // recovery strictly comes from exact tight pixel ink extraction + small paddings.
                            return LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
                        }

                        override fun recognizeLineExact(
                            widthPx: Int,
                            heightPx: Int,
                            pixelReader: (Int, Int) -> Int,
                            boundsNorm: IntArray,
                        ): LocalScreenOcrCapture.SecondaryLineResult {
                            allExactProbes.add(boundsNorm.toList())
                            assertEquals("frame must stay alive during profile recheck", 0, recycled)
                            val cropRect = PpOcrV4Codec.computeExpandedCropRect(boundsNorm, widthPx, heightPx, 0.0f)
                                ?: return LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
                            val normW = boundsNorm[2] - boundsNorm[0]
                            val normH = boundsNorm[3] - boundsNorm[1]
                            // Enforce real crop discipline: wide ROIs (>390 norm) or touching avatar/icon/dense line fail.
                            val touchesAvatar = boundsNorm[0] <= 232
                            val touchesRightIcon = boundsNorm[2] >= 895
                            val touchesDenseLower = boundsNorm[3] >= 191
                            val touchesTitle = boundsNorm[1] <= 134
                            if (normW > 390 || normH > 32 || touchesAvatar || touchesRightIcon || touchesDenseLower || touchesTitle) {
                                return LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
                            }
                            // Verify cropped pixel box actually reads the candidate row pixels cleanly.
                            var inkPixels = 0
                            val bgRef = pixelReader(cropRect[0], cropRect[1])
                            for (py in cropRect[1] until cropRect[3]) {
                                for (px in cropRect[0] until cropRect[2]) {
                                    if (pixelReader(px, py) != bgRef) inkPixels++
                                }
                            }
                            if (inkPixels == 0) return LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
                            // If crop matches tight candidate row (256,165..583,183) with small padding (dx<=12, dy<=4).
                            if (boundsNorm[1] in 160..168 && boundsNorm[3] in 180..188 && boundsNorm[0] in 244..260 && boundsNorm[2] in 580..596) {
                                probedTightAndSmallPads.add(boundsNorm)
                                return LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_Pilot99Ab", 0.995f)
                            }
                            if (boundsNorm[1] >= 190 && boundsNorm[3] <= 214) {
                                return LocalScreenOcrCapture.SecondaryLineResult("地区：广东 深圳", 0.98f)
                            }
                            return LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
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
            assertTrue(
                "expected >= 3 tight small-pad reads on ${sc.w}x${sc.h} dark=${sc.dark} hint=${sc.hasCandidateHint}, got=${probedTightAndSmallPads.size} all=$allExactProbes",
                probedTightAndSmallPads.size >= 3,
            )
            // Verify zero-expand codec honors exact tight rect without 12% expansion.
            val tightPx = PpOcrV4Codec.computeExpandedCropRect(probedTightAndSmallPads.first(), sc.w, sc.h, 0.0f)!!
            assertTrue(tightPx[2] - tightPx[0] < (sc.w * 380) / 1000)

            val checkExact = WeChatChatBackfillVerifier.detectContactProfileFromOcr(outEnabled, "qa_primary")
            assertTrue("scenario ${sc.w}x${sc.h} dark=${sc.dark} hint=${sc.hasCandidateHint} should pass", checkExact.found)
            assertEquals("wxid_Pilot99Ab", checkExact.wechatId)
            assertEquals("林女士", checkExact.displayTitle)
            assertFalse(checkExact.wechatId == "wxid_pilot99ab")
        }
    }

    @Test
    fun recheckProfileIdRejectsConflictsLowConfDisagreementsAbortBudgetAndBoundaryCoerceIn() {
        val verifier = WeChatChatBackfillVerifier
        val w = 1080
        val h = 2400
        val baseProfile = listOf(
            OcrLineBlock("林女士", intArrayOf(255, 110, 408, 134), 0.99f),
            OcrLineBlock("朋友资料", intArrayOf(85, 250, 280, 280), 0.98f),
            OcrLineBlock("发消息", intArrayOf(380, 690, 560, 735), 0.99f),
            OcrLineBlock("音视频通话", intArrayOf(350, 760, 590, 800), 0.99f),
        )
        val singleRowPixels = buildSyntheticProfilePixelReader(
            widthPx = w,
            heightPx = h,
            denseBelowNorm = null,
        )
        val twoRowPixels = buildSyntheticProfilePixelReader(
            widthPx = w,
            heightPx = h,
            idRowsNorm = listOf(intArrayOf(256, 165, 583, 183), intArrayOf(256, 200, 570, 218)),
            denseBelowNorm = null,
        )

        // 1. Padding variants derived from hNorm=18 produce tight small offsets (0,0) (3,0) (6,1) (8,2) (9,3).
        val extracted = verifier.extractProfileIdInkCandidatesFromPixels(baseProfile, w, h, singleRowPixels)
        assertEquals(1, extracted.size)
        val variants = verifier.buildSmallProfilePaddingVariants(extracted.first())
        assertEquals(5, variants.size)
        val baseRect = variants[0]
        assertEquals(intArrayOf(0, 0).toList(), listOf(baseRect[0] - variants[0][0], baseRect[1] - variants[0][1]))
        assertEquals(listOf(3, 0, 3, 0), listOf(baseRect[0] - variants[1][0], baseRect[1] - variants[1][1], variants[1][2] - baseRect[2], variants[1][3] - baseRect[3]))
        assertEquals(listOf(6, 1, 6, 1), listOf(baseRect[0] - variants[2][0], baseRect[1] - variants[2][1], variants[2][2] - baseRect[2], variants[2][3] - baseRect[3]))
        assertEquals(listOf(8, 2, 8, 2), listOf(baseRect[0] - variants[3][0], baseRect[1] - variants[3][1], variants[3][2] - baseRect[2], variants[3][3] - baseRect[3]))
        assertEquals(listOf(9, 3, 9, 3), listOf(baseRect[0] - variants[4][0], baseRect[1] - variants[4][1], variants[4][2] - baseRect[2], variants[4][3] - baseRect[3]))

        // 2. Low-confidence (0.60) inline labeled ID OR split label + low-conf (0.60) different ID must NEVER be overwritten!
        val lowConfInlineConflict = baseProfile + OcrLineBlock("微信号：wxid_wrong_1", intArrayOf(256, 142, 560, 160), 0.60f)
        val lowConfSplitSameOrOtherRow = baseProfile + listOf(
            OcrLineBlock("微信号：", intArrayOf(256, 142, 350, 160), 0.99f),
            OcrLineBlock("wxid_wrong_1", intArrayOf(355, 142, 560, 160), 0.60f),
        )
        for (conflictLayout in listOf(lowConfInlineConflict, lowConfSplitSameOrOtherRow)) {
            val rechecked = verifier.recheckProfileId(conflictLayout, w, h, singleRowPixels) {
                WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                    LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_right_2", 0.99f),
                )
            }
            val res = verifier.detectContactProfileFromOcr(rechecked, "qa_primary")
            assertFalse("low-conf different labeled ID must block recheck override", res.found)
        }
        // Even if recheckProfileId block was already attached, detectContactProfileFromOcr still rejects contradiction.
        val forcedOverride = lowConfSplitSameOrOtherRow + OcrLineBlock(
            text = "",
            boundsNorm = intArrayOf(256, 165, 583, 183),
            confidence = 0.0f,
            secondaryText = "微信号：wxid_right_2",
            secondaryConfidence = 0.99f,
            recheckedProfileId = "wxid_right_2",
        )
        assertFalse(verifier.detectContactProfileFromOcr(forcedOverride, "qa_primary").found)

        // 3. Multiple candidates in frame where remaining candidate cannot be verified (interrupted / exhausted) must FAIL.
        var probeCounter = 0
        val abortedSecondCand = verifier.recheckProfileId(baseProfile, w, h, twoRowPixels) {
            probeCounter++
            if (probeCounter <= 5) {
                WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                    LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_first_1", 0.99f),
                )
            } else {
                WeChatChatBackfillVerifier.ProfileStripReadOutcome(interrupted = true)
            }
        }
        assertFalse(verifier.detectContactProfileFromOcr(abortedSecondCand, "qa_primary").found)
        assertTrue(abortedSecondCand.none { it.recheckedProfileId.isNotEmpty() })

        // 4. Two disjoint candidates returning two different valid IDs must FAIL as ambiguous.
        val conflictTwoRows = verifier.recheckProfileId(baseProfile, w, h, twoRowPixels) { bounds ->
            val msg = if (bounds[1] <= 190) "微信号：wxid_first_1" else "微信号：wxid_second_2"
            WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                LocalScreenOcrCapture.SecondaryLineResult(msg, 0.99f),
            )
        }
        assertFalse(verifier.detectContactProfileFromOcr(conflictTwoRows, "qa_primary").found)

        // 5. Reject single-only read, padding disagreement, signature/pseudo-label, multi-line, truncated/incomplete ID.
        var singleCount = 0
        assertTrue(
            verifier.recheckProfileId(baseProfile, w, h, singleRowPixels) {
                val res = if (singleCount++ == 0) LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_single_1", 0.99f)
                else LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
                WeChatChatBackfillVerifier.ProfileStripReadOutcome(res)
            }.none { it.recheckedProfileId.isNotEmpty() },
        )
        var padMismatchIdx = 0
        assertTrue(
            verifier.recheckProfileId(baseProfile, w, h, singleRowPixels) {
                val txt = if (padMismatchIdx++ == 0) "微信号：wxid_Alpha_1" else "微信号：wxid_alpha_1"
                WeChatChatBackfillVerifier.ProfileStripReadOutcome(LocalScreenOcrCapture.SecondaryLineResult(txt, 0.99f))
            }.none { it.recheckedProfileId.isNotEmpty() },
        )
        for (badText in listOf(
            "个性签名：微信号：wxid_fake_1",
            "备注：wxid_fake_1",
            "微信号：wxid_multi_1\n地区：上海",
            "wxid_bare_only_1",
            "微信号：abc",
        )) {
            assertTrue(
                verifier.recheckProfileId(baseProfile, w, h, singleRowPixels) {
                    WeChatChatBackfillVerifier.ProfileStripReadOutcome(LocalScreenOcrCapture.SecondaryLineResult(badText, 0.99f))
                }.none { it.recheckedProfileId.isNotEmpty() },
            )
        }

        // 6. Extreme coerceIn boundaries (near 1000, negative, inverted, zero-area) must NEVER throw.
        for (edge in listOf(
            intArrayOf(995, 995, 1000, 1000),
            intArrayOf(998, 998, 1005, 1005),
            intArrayOf(-20, -10, 1020, 1010),
            intArrayOf(500, 200, 100, 100),
            intArrayOf(256, 165, 256, 165),
        )) {
            val clamped = verifier.clampNormalizedRect(edge[0], edge[1], edge[2], edge[3])
            if (clamped != null) {
                verifier.buildSmallProfilePaddingVariants(
                    WeChatChatBackfillVerifier.ProfileInkStripCandidate(clamped, intArrayOf(0, 0, 1000, 1000)),
                )
            }
            PpOcrV4Codec.computeExpandedCropRect(edge, 1080, 2400, 0.0f)
            PpOcrV4Codec.computeExpandedCropRect(edge, 1080, 2400, 0.12f)
        }
    }

    @Test
    fun recheckProfileIdDeduplicatesRetryProbesPreservesVariant1ConflictCheckAndRejectsLowConfSecondPassConflicts() {
        val verifier = WeChatChatBackfillVerifier
        val baseProfile = listOf(
            OcrLineBlock("林女士", intArrayOf(255, 110, 408, 134), 0.99f),
            OcrLineBlock("朋友资料", intArrayOf(85, 250, 280, 280), 0.98f),
            OcrLineBlock("发消息", intArrayOf(380, 690, 560, 735), 0.99f),
            OcrLineBlock("音视频通话", intArrayOf(350, 760, 590, 800), 0.99f),
        )

        // Test across 1080x2400, 720x1600, 1440x3200 in both light and dark modes.
        for ((w, h, dark) in listOf(
            Triple(1080, 2400, false),
            Triple(720, 1600, true),
            Triple(1440, 3200, false),
        )) {
            val pixels = buildSyntheticProfilePixelReader(widthPx = w, heightPx = h, darkMode = dark, denseBelowNorm = null)
            val variants = verifier.buildSmallProfilePaddingVariants(
                verifier.extractProfileIdInkCandidatesFromPixels(baseProfile, w, h, pixels).single(),
            )
            assertEquals(5, variants.size)

            // 1. When idx=0 is blank, retryIdx=2 succeeds, and ONLY ONE other distinct rect (idx=1) succeeds
            //    while idx=3,4 are blank: idx=2 must NOT be double-counted; each variant is probed at most once,
            //    idx=1 is probed, and 2 distinct agreements (< 3 required for 5 variants) must REJECT.
            val probedWhenTwoValid = ArrayList<List<Int>>()
            val resTwoOnly = verifier.recheckProfileId(baseProfile, w, h, pixels) { bounds ->
                val rect = bounds.toList()
                probedWhenTwoValid.add(rect)
                when (rect) {
                    variants[1].toList(), variants[2].toList() ->
                        WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                            LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_unique_2", 0.99f),
                        )
                    else -> WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                        LocalScreenOcrCapture.SecondaryLineResult("", 0.0f),
                    )
                }
            }
            assertEquals("every variant must be probed once (no double read on retryIdx=2)", 5, probedWhenTwoValid.size)
            assertEquals(5, probedWhenTwoValid.toSet().size)
            assertTrue("variant[1] must still be probed after retryIdx=2", variants[1].toList() in probedWhenTwoValid)
            assertTrue(
                "only 2 distinct agreeing rects must not pass 3-rect threshold on $w x $h dark=$dark",
                resTwoOnly.none { it.recheckedProfileId.isNotEmpty() },
            )

            // 2. Conflict on variant[1] after idx=0 blank + retryIdx=2 success MUST still be caught and rejected!
            val resConflictVariant1 = verifier.recheckProfileId(baseProfile, w, h, pixels) { bounds ->
                val txt = when (bounds.toList()) {
                    variants[2].toList(), variants[3].toList(), variants[4].toList() -> "微信号：wxid_right_3"
                    variants[1].toList() -> "微信号：wxid_conflict_1"
                    else -> ""
                }
                WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                    LocalScreenOcrCapture.SecondaryLineResult(txt, if (txt.isEmpty()) 0.0f else 0.99f),
                )
            }
            assertTrue(resConflictVariant1.none { it.recheckedProfileId.isNotEmpty() })

            // 3. When idx=0 is blank and 3 DISTINCT variants (idx=2, idx=1, idx=3) agree at high confidence -> ACCEPT cleanly!
            val probedWhenThreeValid = ArrayList<List<Int>>()
            val resThreeOk = verifier.recheckProfileId(baseProfile, w, h, pixels) { bounds ->
                val rect = bounds.toList()
                probedWhenThreeValid.add(rect)
                when (rect) {
                    variants[1].toList(), variants[2].toList(), variants[3].toList() ->
                        WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                            LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_ThreeOk_1", 0.99f),
                        )
                    else -> WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                        LocalScreenOcrCapture.SecondaryLineResult("", 0.0f),
                    )
                }
            }
            assertEquals(5, probedWhenThreeValid.toSet().size)
            val checkedOk = verifier.detectContactProfileFromOcr(resThreeOk, "qa_primary")
            assertTrue(checkedOk.found)
            assertEquals("wxid_ThreeOk_1", checkedOk.wechatId)

            // 4. Low-confidence (0.55f) complete parseable DIFFERENT ID on idx=0 OR another variant MUST REJECT!
            val lowConfConflictOnIdx0 = verifier.recheckProfileId(baseProfile, w, h, pixels) { bounds ->
                when (bounds.toList()) {
                    variants[0].toList() -> WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                        LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_other_low", 0.55f),
                    )
                    else -> WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                        LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_main_99", 0.99f),
                    )
                }
            }
            assertTrue(lowConfConflictOnIdx0.none { it.recheckedProfileId.isNotEmpty() })

            val lowConfConflictOnVariant3 = verifier.recheckProfileId(baseProfile, w, h, pixels) { bounds ->
                when (bounds.toList()) {
                    variants[3].toList() -> WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                        LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_other_low", 0.58f),
                    )
                    else -> WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                        LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_main_99", 0.99f),
                    )
                }
            }
            assertTrue(lowConfConflictOnVariant3.none { it.recheckedProfileId.isNotEmpty() })
        }

        // 5. Low-confidence (0.55f) complete parseable different ID on a SECOND disjoint row MUST also REJECT!
        val twoRows = buildSyntheticProfilePixelReader(
            widthPx = 1080,
            heightPx = 2400,
            idRowsNorm = listOf(intArrayOf(256, 165, 583, 183), intArrayOf(256, 200, 570, 218)),
            denseBelowNorm = null,
        )
        val crossRowLowConfConflict = verifier.recheckProfileId(baseProfile, 1080, 2400, twoRows) { bounds ->
            if (bounds[1] <= 190) {
                WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                    LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_row1_ok", 0.99f),
                )
            } else {
                WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                    LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_row2_low", 0.55f),
                )
            }
        }
        assertTrue(crossRowLowConfConflict.none { it.recheckedProfileId.isNotEmpty() })
    }

    @Test
    fun detectAndDiagnoseProfileSplitLabelRequiresSameRowAndIgnoresRegionNicknameMenuEnglishTokens() {
        val verifier = WeChatChatBackfillVerifier
        val footerLandmarks = listOf(
            OcrLineBlock("朋友资料", intArrayOf(85, 310, 280, 340), 0.99f),
            OcrLineBlock("Moments", intArrayOf(85, 360, 240, 390), 0.99f),
            OcrLineBlock("发消息", intArrayOf(380, 690, 560, 735), 0.99f),
            OcrLineBlock("Audio/Video Call", intArrayOf(350, 760, 650, 800), 0.99f),
        )

        // 1. Valid split label + value on SAME row (y=165..183), with English region ("Shenzhen") on row below
        //    (y=191..209), English display title ("Tommy_Lee"), English nickname ("Nick_01"), and English signature
        //    ("DreamBig") must PASS cleanly and NOT trigger OCR_LOW_CONFIDENCE conflict.
        val validSplitWithRegion = listOf(
            OcrLineBlock("Tommy_Lee", intArrayOf(255, 110, 440, 134), 0.99f),
            OcrLineBlock("微信号：", intArrayOf(256, 165, 340, 183), 0.99f),
            OcrLineBlock("wxid_split_ok", intArrayOf(345, 165, 583, 183), 0.99f),
            OcrLineBlock("地区：", intArrayOf(256, 191, 340, 209), 0.99f),
            OcrLineBlock("Shenzhen", intArrayOf(345, 191, 490, 209), 0.99f),
            OcrLineBlock("昵称：", intArrayOf(256, 217, 340, 235), 0.99f),
            OcrLineBlock("Nick_01", intArrayOf(345, 217, 480, 235), 0.99f),
            OcrLineBlock("签名：", intArrayOf(256, 243, 340, 261), 0.99f),
            OcrLineBlock("DreamBig", intArrayOf(345, 243, 490, 261), 0.99f),
        ) + footerLandmarks
        val okRes = verifier.detectContactProfileFromOcr(validSplitWithRegion, "qa_primary")
        assertTrue("legal split row with adjacent region/title/nickname/menu must pass: ${okRes.errorCode}", okRes.found)
        assertEquals("wxid_split_ok", okRes.wechatId)
        assertEquals("Tommy_Lee", okRes.displayTitle)

        // 2. Standalone label on y=165..183 with candidate ID ONLY on the NEXT line (y=191..209) MUST be rejected
        //    (both detect and diagnose agree no valid ID was extracted).
        val nextLineOnlyValue = listOf(
            OcrLineBlock("Tommy_Lee", intArrayOf(255, 110, 440, 134), 0.99f),
            OcrLineBlock("微信号：", intArrayOf(256, 165, 340, 183), 0.99f),
            OcrLineBlock("wxid_next_row_1", intArrayOf(345, 191, 583, 209), 0.99f),
        ) + footerLandmarks
        val nextRowFail = verifier.detectContactProfileFromOcr(nextLineOnlyValue, "qa_primary")
        assertFalse(nextRowFail.found)
        assertEquals("CONTACT_WECHAT_ID_UNOBSERVABLE", nextRowFail.errorCode)
        val nextRowDiag = verifier.diagnoseContactProfileFailure(nextLineOnlyValue, nextRowFail.errorCode)
        assertTrue(nextRowDiag.contains("has_wxid_label=true"))
        assertTrue(nextRowDiag.contains("wxid_low_conf=false"))

        // 3. Two genuinely different valid IDs on the SAME row as the split label (even when one is 0.60 low-conf)
        //    MUST still be rejected as a conflict, with extract and diagnose agreeing.
        val sameRowDualConflict = listOf(
            OcrLineBlock("Tommy_Lee", intArrayOf(255, 110, 440, 134), 0.99f),
            OcrLineBlock("微信号：", intArrayOf(256, 165, 340, 183), 0.99f),
            OcrLineBlock("wxid_one_1", intArrayOf(345, 165, 480, 183), 0.99f),
            OcrLineBlock("wxid_two_2", intArrayOf(490, 165, 640, 183), 0.60f),
        ) + footerLandmarks
        val dualFail = verifier.detectContactProfileFromOcr(sameRowDualConflict, "qa_primary")
        assertFalse(dualFail.found)
        assertEquals("OCR_LOW_CONFIDENCE", dualFail.errorCode)
        val dualDiag = verifier.diagnoseContactProfileFailure(sameRowDualConflict, dualFail.errorCode)
        assertTrue(dualDiag.contains("has_wxid_label=true"))
        assertTrue(dualDiag.contains("wxid_low_conf=true"))
    }

    private fun buildSyntheticTitleWithAccentIconPixelReader(
        widthPx: Int,
        heightPx: Int,
        darkMode: Boolean = false,
        nameNorm: IntArray = intArrayOf(257, 128, 363, 152), // 1080x2376 -> x278..392, y304..360
        iconKind: String = "GENDER_BLUE", // GENDER_BLUE | GENDER_PINK | COLORED_CJK | COLORED_WORD | MULTICOLOR_EMOJI | NEUTRAL_SYMBOL | NONE
        iconStartNorm: Int = 381, // x=411 on 1080 (~18px gap after 392)
    ): (Int, Int) -> Int {
        val bgColor = if (darkMode) 0xFF191919.toInt() else 0xFFFFFFFF.toInt()
        val neutralInk = if (darkMode) 0xFFEBEBEB.toInt() else 0xFF222222.toInt()
        val avatarColor = if (darkMode) 0xFF4E6B8A.toInt() else 0xFF2B6CB0.toInt()
        // Measured BGR=(238,155,88) -> ARGB=(FF,58,9B,EE); Female pink ARGB=(FF,F2,76,9A)
        val blueAccent = 0xFF589BEE.toInt()
        val pinkAccent = 0xFFF2769A.toInt()
        val redAccent = 0xFFE53E3E.toInt()
        val yellowAccent = 0xFFECC94B.toInt()

        fun normToPxX(nx: Int) = (nx * widthPx) / 1000
        fun normToPxY(ny: Int) = (ny * heightPx) / 1000
        val nx1 = normToPxX(nameNorm[0])
        val ny1 = normToPxY(nameNorm[1])
        val nx2 = normToPxX(nameNorm[2])
        val ny2 = normToPxY(nameNorm[3])
        val nameH = (ny2 - ny1).coerceAtLeast(12)
        val nameCy = (ny1 + ny2) / 2

        val iconX1 = normToPxX(iconStartNorm)
        val iconSide = maxOf(10, (nameH * 38) / 56)
        val iconX2 = iconX1 + iconSide
        val iconY1 = nameCy - iconSide / 2
        val iconY2 = iconY1 + iconSide

        // Full-height colored CJK: spans full name height with 2 disconnected horizontal wood radicals
        val cjkX2 = iconX1 + nameH
        // Wide colored word: > 1.5x name height
        val wordX2 = iconX1 + (nameH * 8) / 5
        // Avatar to the left of name (separated cleanly, tall vertically) and back button in top bar
        val avX1 = maxOf(4, (widthPx * 48) / 1000)
        val avX2 = maxOf(avX1 + 20, nx1 - maxOf(12, widthPx / 36))
        val avY1 = maxOf(0, ny1 - nameH / 4)
        val avY2 = minOf(heightPx, ny2 + nameH)
        val backX1 = maxOf(4, (widthPx * 28) / 1000)
        val backX2 = maxOf(backX1 + 12, (widthPx * 65) / 1000)
        val backY1 = maxOf(4, (heightPx * 45) / 1000)
        val backY2 = maxOf(backY1 + 12, (heightPx * 85) / 1000)
        // WeChat ID row centered around (450, 416) on 1080x2376 -> norm y ~ 170..190
        val wxX1 = normToPxX(257)
        val wxX2 = normToPxX(580)
        val wxY1 = normToPxY(170)
        val wxY2 = normToPxY(189)

        return { px, py ->
            when {
                px in avX1 until avX2 && py in avY1 until avY2 -> avatarColor
                px in backX1 until backX2 && py in backY1 until backY2 -> neutralInk
                px in wxX1 until wxX2 && py in wxY1 until wxY2 && ((px - wxX1) % 4 < 3) -> neutralInk
                px in nx1 until nx2 && py in ny1 until ny2 && (
                    px == nx1 || px == nx2 - 1 || py == ny1 || py == ny2 - 1 ||
                        (((px - nx1) % 5 < 3) && ((py - ny1) % 4 < 3))
                    ) -> neutralInk
                iconKind == "GENDER_BLUE" && px in iconX1 until iconX2 && py in iconY1 until iconY2 -> {
                    // Single connected outline/glyph ring + diagonal shaft
                    val rx = px - iconX1
                    val ry = py - iconY1
                    val onRing = rx == 0 || rx == iconSide - 1 || ry == 0 || ry == iconSide - 1 || kotlin.math.abs(rx - ry) <= 1
                    if (onRing) blueAccent else bgColor
                }
                iconKind == "GENDER_PINK" && px in iconX1 until iconX2 && py in iconY1 until iconY2 -> {
                    val rx = px - iconX1
                    val ry = py - iconY1
                    val onGlyph = rx == 0 || rx == iconSide - 1 || ry == 0 || ry == iconSide - 1 || rx == iconSide / 2
                    if (onGlyph) pinkAccent else bgColor
                }
                iconKind == "COLORED_CJK" && px in iconX1 until cjkX2 && py in ny1 until ny2 -> {
                    // Full-height two separate vertical strokes (left radical + right radical, >1 component & full height)
                    val rx = px - iconX1
                    if (rx in 1..(nameH / 3) || rx in ((nameH * 2) / 3) until (nameH - 1)) blueAccent else bgColor
                }
                iconKind == "COLORED_WORD" && px in iconX1 until wordX2 && py in iconY1 until iconY2 -> {
                    val rx = px - iconX1
                    if ((rx % maxOf(6, nameH / 3)) < maxOf(3, nameH / 5)) blueAccent else bgColor
                }
                iconKind == "MULTICOLOR_EMOJI" && px in iconX1 until iconX2 && py in iconY1 until iconY2 -> {
                    val rx = px - iconX1
                    when {
                        rx < iconSide / 3 -> redAccent
                        rx < (iconSide * 2) / 3 -> yellowAccent
                        else -> blueAccent
                    }
                }
                iconKind == "NEUTRAL_SYMBOL" && px in iconX1 until iconX2 && py in iconY1 until iconY2 -> {
                    val rx = px - iconX1
                    val ry = py - iconY1
                    if (rx == 0 || rx == iconSide - 1 || ry == 0 || ry == iconSide - 1) neutralInk else bgColor
                }
                else -> bgColor
            }
        }
    }

    @Test
    fun recognizeWithDriverProfileTitleIconRecheckRecoversNameWithoutIconAndExcludesFalsePositives() = runBlocking {
        data class TitleScenario(val w: Int, val h: Int, val dark: Boolean, val kind: String, val primaryText: String, val primaryConf: Float)
        val positiveScenarios = listOf(
            // Exact 1080x2376 measured geometry with trailing icon junk in MLKit ("林女士Q")
            TitleScenario(1080, 2376, dark = false, kind = "GENDER_BLUE", primaryText = "林女士Q", primaryConf = 0.99f),
            // Exact 1080x2376 measured geometry with low-confidence dropped char in MLKit ("林")
            TitleScenario(1080, 2376, dark = false, kind = "GENDER_BLUE", primaryText = "林", primaryConf = 0.65f),
            // Dark mode 1440x3168 pink female icon with icon junk
            TitleScenario(1440, 3168, dark = true, kind = "GENDER_PINK", primaryText = "林女士♀", primaryConf = 0.98f),
            // 720x1584 compact screen with low-confidence dropped char ("林女")
            TitleScenario(720, 1584, dark = false, kind = "GENDER_BLUE", primaryText = "林女", primaryConf = 0.65f),
        )

        for (sc in positiveScenarios) {
            val profileBlocks = listOf(
                OcrLineBlock(sc.primaryText, intArrayOf(257, 128, 416, 152), sc.primaryConf),
                OcrLineBlock("微信号：wxid_Pilot99Ab", intArrayOf(257, 170, 580, 189), 0.99f),
                OcrLineBlock("朋友资料", intArrayOf(85, 250, 280, 280), 0.98f),
                OcrLineBlock("发消息", intArrayOf(380, 690, 560, 735), 0.99f),
                OcrLineBlock("音视频通话", intArrayOf(350, 760, 590, 800), 0.99f),
            )
            val pixels = buildSyntheticTitleWithAccentIconPixelReader(
                widthPx = sc.w,
                heightPx = sc.h,
                darkMode = sc.dark,
                iconKind = sc.kind,
            )

            // Disabled meRowReader must NOT run profile title recheck.
            var disabledOpens = 0
            val outDisabled = LocalScreenOcrCapture.recognizeWithDriver(
                widthPx = sc.w,
                heightPx = sc.h,
                pixelReader = pixels,
                recycleBitmap = {},
                meRowReader = null,
                secondPassFactory = {
                    disabledOpens++
                    object : LocalScreenOcrCapture.SecondaryLineVerifier {
                        override fun recognizeLine(w: Int, h: Int, pr: (Int, Int) -> Int, b: IntArray) =
                            LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
                        override fun close() = Unit
                    }
                },
                startRecognition = { _, onTerminal -> onTerminal(Result.success(profileBlocks)) {} },
            )
            assertEquals(if (sc.primaryConf <= 0.95f) 1 else 0, disabledOpens)
            assertEquals(
                WeChatChatBackfillVerifier.ProfileTitleRecheckState.NOT_ATTEMPTED,
                WeChatChatBackfillVerifier.resolveProfileTitleRecheckState(outDisabled),
            )

            // Enabled meRowReader: single recognizer open, frame stays unrecycled, rejects crop if any accent icon pixel
            // leaks into crop, and succeeds 0.999 only when tightly cropped before gutter & icon.
            var opens = 0
            var closes = 0
            var recycled = 0
            val titleExactCrops = ArrayList<IntArray>()
            val outEnabled = LocalScreenOcrCapture.recognizeWithDriver(
                widthPx = sc.w,
                heightPx = sc.h,
                pixelReader = pixels,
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
                        ): LocalScreenOcrCapture.SecondaryLineResult =
                            // Uncropped / +12% line read simulates 6/6 spurious icon artifact!
                            LocalScreenOcrCapture.SecondaryLineResult("林女士Q", 0.92f)

                        override fun recognizeLineExact(
                            widthPx: Int,
                            heightPx: Int,
                            pixelReader: (Int, Int) -> Int,
                            boundsNorm: IntArray,
                        ): LocalScreenOcrCapture.SecondaryLineResult {
                            assertEquals(0, recycled)
                            val crop = PpOcrV4Codec.computeExpandedCropRect(boundsNorm, widthPx, heightPx, 0.0f)
                                ?: return LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
                            // Scan actual cropped pixels: if ANY high-chroma icon pixel is inside crop, fail with artifact!
                            var sawAccent = false
                            var sawNeutral = false
                            for (py in crop[1] until crop[3]) {
                                for (px in crop[0] until crop[2]) {
                                    val c = pixelReader(px, py)
                                    val r = (c ushr 16) and 0xFF
                                    val g = (c ushr 8) and 0xFF
                                    val b = c and 0xFF
                                    val chroma = maxOf(r, g, b) - minOf(r, g, b)
                                    if (chroma >= 60) sawAccent = true
                                    if (chroma <= 20 && ((r + g + b) / 3).let { l -> if (sc.dark) l > 180 else l < 80 }) {
                                        sawNeutral = true
                                    }
                                }
                            }
                            if (sawAccent) {
                                return LocalScreenOcrCapture.SecondaryLineResult("林女士Q", 0.92f)
                            }
                            if (!sawNeutral) {
                                return LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
                            }
                            titleExactCrops.add(boundsNorm)
                            return LocalScreenOcrCapture.SecondaryLineResult("林女士", 0.999f)
                        }

                        override fun close() {
                            closes++
                        }
                    }
                },
                startRecognition = { _, onTerminal -> onTerminal(Result.success(profileBlocks)) {} },
            )
            assertEquals(1, opens)
            assertEquals(1, closes)
            assertEquals(1, recycled)
            assertTrue("expected >= 3 tight icon-free crops, got=${titleExactCrops.size}", titleExactCrops.size >= 3)
            assertEquals(
                WeChatChatBackfillVerifier.ProfileTitleRecheckState.CONFIRMED,
                WeChatChatBackfillVerifier.resolveProfileTitleRecheckState(outEnabled),
            )
            val checked = WeChatChatBackfillVerifier.detectContactProfileFromOcr(outEnabled, "qa_primary")
            assertTrue(checked.found)
            assertEquals("林女士", checked.displayTitle)
            assertEquals("wxid_Pilot99Ab", checked.wechatId)
        }
    }

    @Test
    fun profileTitleIconRecheckRejectsColoredTextEmojiSymbolsAndDistinguishesDiagnosticStates() {
        val verifier = WeChatChatBackfillVerifier
        val w = 1080
        val h = 2376

        // 1. Colored CJK, wide colored text, multicolor emoji, neutral symbol, and no-icon MUST NOT be treated as icon.
        for (forbiddenKind in listOf("COLORED_CJK", "COLORED_WORD", "MULTICOLOR_EMOJI", "NEUTRAL_SYMBOL", "NONE")) {
            val blocks = listOf(
                OcrLineBlock("张三风", intArrayOf(257, 128, 440, 152), 0.99f),
                OcrLineBlock("微信号：wxid_Pilot99Ab", intArrayOf(257, 170, 580, 189), 0.99f),
                OcrLineBlock("发消息", intArrayOf(380, 690, 560, 735), 0.99f),
            )
            val pixels = buildSyntheticTitleWithAccentIconPixelReader(w, h, iconKind = forbiddenKind)
            assertNull(
                "forbidden kind $forbiddenKind must NOT trigger icon truncation",
                verifier.detectProfileTitleIconSplitFromPixels(blocks, w, h, pixels),
            )
            val out = verifier.recheckProfileTitle(blocks, w, h, pixels) {
                error("should not re-read when $forbiddenKind is not a decorative icon")
            }
            assertEquals(
                WeChatChatBackfillVerifier.ProfileTitleRecheckState.NOT_ATTEMPTED,
                verifier.resolveProfileTitleRecheckState(out),
            )
            assertEquals("张三风", verifier.detectContactProfileFromOcr(out, "qa_primary").displayTitle)
            val noRecheckDiag = verifier.diagnoseContactProfileFailure(out, "CONTACT_PROFILE_TITLE_MISMATCH")
            assertTrue(noRecheckDiag, noRecheckDiag.contains("profile_detail=PROFILE_CHAT_TITLE_MISMATCH"))
            assertTrue(noRecheckDiag, noRecheckDiag.contains("title_recheck=NOT_ATTEMPTED"))
            assertFalse(noRecheckDiag.contains("张三风"))
        }

        // 2. When decorative icon IS detected and recheck fails/low-conf/interrupted -> RECHECK_FAILED diagnostic state.
        val iconBlocks = listOf(
            OcrLineBlock("林女士Q", intArrayOf(257, 128, 416, 152), 0.99f),
            OcrLineBlock("微信号：wxid_Pilot99Ab", intArrayOf(257, 170, 580, 189), 0.99f),
            OcrLineBlock("发消息", intArrayOf(380, 690, 560, 735), 0.99f),
        )
        val iconPixels = buildSyntheticTitleWithAccentIconPixelReader(w, h, iconKind = "GENDER_BLUE")
        val failedRecheck = verifier.recheckProfileTitle(iconBlocks, w, h, iconPixels) {
            WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                LocalScreenOcrCapture.SecondaryLineResult("林女士", 0.40f),
            )
        }
        assertEquals(
            WeChatChatBackfillVerifier.ProfileTitleRecheckState.RECHECK_FAILED,
            verifier.resolveProfileTitleRecheckState(failedRecheck),
        )
        // Must NOT blindly strip 'Q' when recheck failed.
        assertEquals("林女士Q", verifier.detectContactProfileFromOcr(failedRecheck, "qa_primary").displayTitle)
        val failedDiag = verifier.diagnoseContactProfileFailure(failedRecheck, "CONTACT_PROFILE_TITLE_MISMATCH")
        assertTrue(failedDiag, failedDiag.contains("title_recheck=RECHECK_FAILED"))
        assertFalse(failedDiag.contains("林女士"))

        // 3. When padding reads disagree OR irreconcilable primary title conflicts -> TITLE_CONFLICT & rejection.
        var padReadIdx = 0
        val conflictVariants = verifier.recheckProfileTitle(iconBlocks, w, h, iconPixels) {
            val txt = if (padReadIdx++ == 0) "林女士" else "王女士"
            WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                LocalScreenOcrCapture.SecondaryLineResult(txt, 0.999f),
            )
        }
        assertEquals(
            WeChatChatBackfillVerifier.ProfileTitleRecheckState.TITLE_CONFLICT,
            verifier.resolveProfileTitleRecheckState(conflictVariants),
        )
        val conflictCheck = verifier.detectContactProfileFromOcr(conflictVariants, "qa_primary")
        assertFalse(conflictCheck.found)
        assertEquals("OCR_LOW_CONFIDENCE", conflictCheck.errorCode)
        val conflictDiag = verifier.diagnoseContactProfileFailure(conflictVariants, conflictCheck.errorCode)
        assertTrue(conflictDiag, conflictDiag.contains("profile_detail=PROFILE_TITLE_LOW_CONFIDENCE"))
        assertTrue(conflictDiag, conflictDiag.contains("title_recheck=TITLE_CONFLICT"))
        val redactedConflictDiag = WeChatPrivacySanitizer.redactStrictWeChatMessage(conflictDiag)
        assertTrue(redactedConflictDiag, redactedConflictDiag.contains("profile_detail=PROFILE_TITLE_LOW_CONFIDENCE"))
        assertTrue(redactedConflictDiag, redactedConflictDiag.contains("title_recheck=TITLE_CONFLICT"))

        val unrelatedPrimary = listOf(
            OcrLineBlock("张四", intArrayOf(257, 128, 416, 152), 0.99f),
            OcrLineBlock("微信号：wxid_Pilot99Ab", intArrayOf(257, 170, 580, 189), 0.99f),
            OcrLineBlock("发消息", intArrayOf(380, 690, 560, 735), 0.99f),
        )
        val unrelatedConflict = verifier.recheckProfileTitle(unrelatedPrimary, w, h, iconPixels) {
            WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                LocalScreenOcrCapture.SecondaryLineResult("李五", 0.999f),
            )
        }
        assertEquals(
            WeChatChatBackfillVerifier.ProfileTitleRecheckState.TITLE_CONFLICT,
            verifier.resolveProfileTitleRecheckState(unrelatedConflict),
        )
        assertFalse(verifier.detectContactProfileFromOcr(unrelatedConflict, "qa_primary").found)

        // 4. Reject all fuzzy/generic matches on high-confidence primary titles:
        //    "样例男" (non-artifact trailing CJK), middle diff ("张四明" vs "张五明" with shared subsequence),
        //    same subsequence ("张三甲" vs "张三乙"), leading/trailing extra chars, high-conf incomplete ("林女" vs "林女士"),
        //    and trailing 'O' when primary box did NOT cover the separated blue icon!
        data class ConflictTitleCase(val primaryText: String, val primaryBounds: IntArray, val primaryConf: Float, val cleanRead: String)
        val fuzzyConflictCases = listOf(
            ConflictTitleCase("样例男", intArrayOf(255, 126, 418, 153), 0.99f, "样例"),
            ConflictTitleCase("张四明", intArrayOf(255, 126, 418, 153), 0.99f, "张五明"),
            ConflictTitleCase("张三甲", intArrayOf(255, 126, 418, 153), 0.99f, "张三乙"),
            ConflictTitleCase("李张三", intArrayOf(255, 126, 418, 153), 0.99f, "张三"),
            ConflictTitleCase("张三丰", intArrayOf(255, 126, 418, 153), 0.99f, "张三"),
            ConflictTitleCase("林女", intArrayOf(255, 126, 418, 153), 0.96f, "林女士"),
            // Primary box stops before icon (x=365) or only partially covers horizontally (x=398) or vertically (y=120..144)
            ConflictTitleCase("样例O", intArrayOf(255, 126, 365, 153), 0.99f, "样例"),
            ConflictTitleCase("样例&", intArrayOf(255, 126, 398, 153), 0.99f, "样例"),
            ConflictTitleCase("样例&", intArrayOf(255, 120, 418, 144), 0.99f, "样例"),
            // Generic punctuation / doubled ampersand conflicts stay rejected
            ConflictTitleCase("样例!", intArrayOf(255, 126, 418, 153), 0.99f, "样例"),
        )
        for (c in fuzzyConflictCases) {
            val cBlocks = listOf(
                OcrLineBlock(c.primaryText, c.primaryBounds, c.primaryConf),
                OcrLineBlock("微信号：wxid_Pilot99Ab", intArrayOf(257, 170, 580, 189), 0.99f),
                OcrLineBlock("发消息", intArrayOf(380, 690, 560, 735), 0.99f),
            )
            val cOut = verifier.recheckProfileTitle(cBlocks, w, h, iconPixels) {
                WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                    LocalScreenOcrCapture.SecondaryLineResult(c.cleanRead, 0.999f),
                )
            }
            assertEquals(
                "conflict expected for primary='${c.primaryText}' bounds=${c.primaryBounds.toList()} vs clean='${c.cleanRead}'",
                WeChatChatBackfillVerifier.ProfileTitleRecheckState.TITLE_CONFLICT,
                verifier.resolveProfileTitleRecheckState(cOut),
            )
            val cCheck = verifier.detectContactProfileFromOcr(cOut, "qa_primary")
            assertFalse(cCheck.found)
            assertEquals("OCR_LOW_CONFIDENCE", cCheck.errorCode)
        }

        // Literal '&' inside a real name WITHOUT any separated blue icon must NEVER have '&' stripped!
        val noIconPixels = buildSyntheticTitleWithAccentIconPixelReader(w, h, iconKind = "NONE")
        val literalAmpBlocks = listOf(
            OcrLineBlock("样例&", intArrayOf(255, 126, 365, 153), 0.99f),
            OcrLineBlock("微信号：wxid_Pilot99Ab", intArrayOf(257, 170, 580, 189), 0.99f),
            OcrLineBlock("发消息", intArrayOf(380, 690, 560, 735), 0.99f),
        )
        val literalAmpOut = verifier.recheckProfileTitle(literalAmpBlocks, w, h, noIconPixels) {
            error("literal '&' name with no icon must not trigger icon recheck")
        }
        assertEquals(WeChatChatBackfillVerifier.ProfileTitleRecheckState.NOT_ATTEMPTED, verifier.resolveProfileTitleRecheckState(literalAmpOut))
        assertEquals("样例&", verifier.detectContactProfileFromOcr(literalAmpOut, "qa_primary").displayTitle)

        // 5. Positive cases from offline model measurements (#228 / #230):
        //    primary [255,126,418,153] "样例O" and "样例&" covering separated blue icon, clean re-reads "样例" -> CONFIRMED!
        for (pollutedName in listOf("样例O", "样例&")) {
            val sampleBlocks = listOf(
                OcrLineBlock(pollutedName, intArrayOf(255, 126, 418, 153), 0.99f),
                OcrLineBlock("微信号：wxid_Pilot99Ab", intArrayOf(257, 170, 580, 189), 0.99f),
                OcrLineBlock("发消息", intArrayOf(380, 690, 560, 735), 0.99f),
            )
            val sampleConfirmed = verifier.recheckProfileTitle(sampleBlocks, w, h, iconPixels) {
                WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                    LocalScreenOcrCapture.SecondaryLineResult("样例", 0.999f),
                )
            }
            assertEquals(
                WeChatChatBackfillVerifier.ProfileTitleRecheckState.CONFIRMED,
                verifier.resolveProfileTitleRecheckState(sampleConfirmed),
            )
            val sampleCheck = verifier.detectContactProfileFromOcr(sampleConfirmed, "qa_primary")
            assertTrue(sampleCheck.found)
            assertEquals("样例", sampleCheck.displayTitle)
        }
    }

    @Test
    fun recognizeWithDriverHandlesSimultaneousMissingIdAndTitleIconRecheckWithinBudget() = runBlocking {
        val w = 1080
        val h = 2376
        val pixels = buildSyntheticTitleWithAccentIconPixelReader(
            widthPx = w,
            heightPx = h,
            darkMode = false,
            iconKind = "GENDER_BLUE",
        )
        // Profile has BOTH missing WeChat ID label AND "样例O" [255,126,418,153] covering separated blue icon.
        val bothNeedRecheckBlocks = listOf(
            OcrLineBlock("样例O", intArrayOf(255, 126, 418, 153), 0.99f),
            OcrLineBlock("朋友资料", intArrayOf(85, 250, 280, 280), 0.98f),
            OcrLineBlock("发消息", intArrayOf(380, 690, 560, 735), 0.99f),
            OcrLineBlock("音视频通话", intArrayOf(350, 760, 590, 800), 0.99f),
        )
        var exactProbeCalls = 0
        var opens = 0
        var closes = 0
        var recycled = 0
        val out = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = w,
            heightPx = h,
            pixelReader = pixels,
            recycleBitmap = { recycled++ },
            meRowReader = { emptyList() },
            secondPassFactory = {
                opens++
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray) =
                        LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)

                    override fun recognizeLineExact(
                        widthPx: Int,
                        heightPx: Int,
                        pixelReader: (Int, Int) -> Int,
                        boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult {
                        assertEquals(0, recycled)
                        exactProbeCalls++
                        return if (boundsNorm[3] <= 162 && boundsNorm[2] <= 379) {
                            LocalScreenOcrCapture.SecondaryLineResult("样例", 0.999f)
                        } else if (boundsNorm[1] >= 166 && boundsNorm[3] <= 194) {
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
            startRecognition = { _, onTerminal -> onTerminal(Result.success(bothNeedRecheckBlocks)) {} },
        )
        assertEquals(1, opens)
        assertEquals(1, closes)
        assertEquals(1, recycled)
        assertTrue(
            "simultaneous ID+title recheck must stay within MAX_SECOND_PASS_LINES=${PpOcrV4Codec.MAX_SECOND_PASS_LINES}, got=$exactProbeCalls",
            exactProbeCalls in 8..PpOcrV4Codec.MAX_SECOND_PASS_LINES,
        )
        val verified = WeChatChatBackfillVerifier.detectContactProfileFromOcr(out, "qa_primary")
        assertTrue(verified.found)
        assertEquals("样例", verified.displayTitle)
        assertEquals("wxid_Pilot99Ab", verified.wechatId)
    }

    @Test
    fun recognizeWithDriverMeTabPrioritizesIdAndLandmarksOverNoiseAndPreservesCompletedOnLateTimeout() = runBlocking {
        val wxid = "qa_oneplus_me"
        // 22 low-confidence noise blocks BEFORE the WeChat ID, menu landmarks, and bottom tabs (> 24 total lines).
        val noiseBlocks = (0 until 22).map { idx ->
            OcrLineBlock(
                text = "杂项状态_$idx",
                boundsNorm = intArrayOf(650, 30 + idx * 12, 950, 40 + idx * 12),
                confidence = 0.45f,
            )
        }
        val meCoreBlocks = listOf(
            OcrLineBlock("微信号：$wxid", intArrayOf(250, 161, 539, 181), confidence = 0.58f),
            OcrLineBlock("服务", intArrayOf(137, 287, 223, 307), confidence = 0.88f),
            OcrLineBlock("收藏", intArrayOf(137, 362, 223, 382), confidence = 0.51f),
            OcrLineBlock("表情", intArrayOf(140, 617, 226, 637), confidence = 0.52f),
            OcrLineBlock("设置", intArrayOf(140, 692, 226, 712), confidence = 0.50f),
            OcrLineBlock("微信", intArrayOf(90, 956, 160, 976), confidence = 0.54f),
            OcrLineBlock("通讯录", intArrayOf(315, 956, 435, 976), confidence = 0.54f),
            OcrLineBlock("发现", intArrayOf(590, 956, 660, 976), confidence = 0.54f),
            OcrLineBlock("我", intArrayOf(850, 956, 900, 976), confidence = 0.54f),
        )
        val combinedBlocks = noiseBlocks + meCoreBlocks
        val recognizedOrder = mutableListOf<String>()
        val mePixelReader: (Int, Int) -> Int = { px, py ->
            val inRow = py in 660..740 || py in 830..920 || py in 1440..1530 || py in 1620..1710
            when {
                inRow && px in 990..1015 -> 0xFF909090.toInt()
                inRow -> 0xFFFFFFFF.toInt()
                else -> 0xFFEDEDED.toInt()
            }
        }
        val stallRelease = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        val res = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2376,
            pixelReader = mePixelReader,
            recycleBitmap = {},
            secondPassTimeoutMs = 120L,
            secondPassInitTimeoutMs = 200L,
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(
                        widthPx: Int,
                        heightPx: Int,
                        pixelReader: (Int, Int) -> Int,
                        boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult {
                        val match = combinedBlocks.first { it.boundsNorm.contentEquals(boundsNorm) }
                        synchronized(recognizedOrder) { recognizedOrder.add(match.text) }
                        if (match.text.startsWith("杂项状态_")) {
                            stallRelease.await(2, TimeUnit.SECONDS)
                        }
                        return LocalScreenOcrCapture.SecondaryLineResult(match.text, 0.96f)
                    }

                    override fun close() {
                        closedLatch.countDown()
                    }
                }
            },
            startRecognition = { _, onTerminal -> onTerminal(Result.success(combinedBlocks)) {} },
        )
        stallRelease.countDown()
        assertTrue(closedLatch.await(2, TimeUnit.SECONDS))
        // Priority order MUST corroborate ID first, then Me landmarks/bottom tabs, BEFORE noise blocks!
        assertEquals("微信号：$wxid", recognizedOrder.first())
        assertTrue(
            "expected ID + Me landmarks before noise, got=$recognizedOrder",
            recognizedOrder.take(8).containsAll(listOf("微信号：$wxid", "收藏", "表情", "设置", "微信", "通讯录", "发现", "我")),
        )
        assertEquals(
            WeChatChatBackfillVerifier.OcrSecondPassDiagState.PARTIAL_TIMEOUT_INFERENCE,
            WeChatChatBackfillVerifier.resolveSecondPassDiagState(res),
        )
        val verified = WeChatChatBackfillVerifier.verifyMeTabFromOcr(res, wxid)
        assertTrue(verified.errorCode, verified.ok)
        assertEquals(wxid, verified.observedWechatId)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(res, "other_id").ok)

        // Negative: if ID row itself stalls and times out before completion, verification MUST STILL reject.
        val timeoutGate = CountDownLatch(1)
        val timeoutClosed = CountDownLatch(1)
        val idTimeoutRes = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2376,
            pixelReader = mePixelReader,
            recycleBitmap = {},
            secondPassTimeoutMs = 50L,
            secondPassInitTimeoutMs = 200L,
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(
                        widthPx: Int,
                        heightPx: Int,
                        pixelReader: (Int, Int) -> Int,
                        boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult {
                        timeoutGate.await(2, TimeUnit.SECONDS)
                        return LocalScreenOcrCapture.SecondaryLineResult("微信号：$wxid", 0.96f)
                    }

                    override fun close() {
                        timeoutClosed.countDown()
                    }
                }
            },
            startRecognition = { _, onTerminal -> onTerminal(Result.success(meCoreBlocks)) {} },
        )
        timeoutGate.countDown()
        assertTrue(timeoutClosed.await(2, TimeUnit.SECONDS))
        assertEquals(
            WeChatChatBackfillVerifier.OcrSecondPassDiagState.TIMEOUT_INFERENCE,
            WeChatChatBackfillVerifier.resolveSecondPassDiagState(idTimeoutRes),
        )
        val idTimeoutVerify = WeChatChatBackfillVerifier.verifyMeTabFromOcr(idTimeoutRes, wxid)
        assertFalse(idTimeoutVerify.ok)
        assertEquals("NOT_ME_TAB_SCREEN", idTimeoutVerify.errorCode)
        val idTimeoutDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(idTimeoutRes, idTimeoutVerify.errorCode, wxid)
        assertTrue(idTimeoutDiag, idTimeoutDiag.contains("second_pass=TIMEOUT_INFERENCE"))
        assertTrue(idTimeoutDiag, idTimeoutDiag.contains("me_layout=MENU_ROWS_INSUFFICIENT"))

        // And on uniform white background (bubble_zone=NONE), timeout STILL rejects with OCR_LOW_CONFIDENCE + ID_INCOMPLETE_LAYOUT + TIMEOUT_INFERENCE.
        val flatGate = CountDownLatch(1)
        val flatClosed = CountDownLatch(1)
        val flatTimeoutRes = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2376,
            pixelReader = { _, _ -> 0xFFFFFFFF.toInt() },
            recycleBitmap = {},
            secondPassTimeoutMs = 50L,
            secondPassInitTimeoutMs = 200L,
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(
                        widthPx: Int,
                        heightPx: Int,
                        pixelReader: (Int, Int) -> Int,
                        boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult {
                        flatGate.await(2, TimeUnit.SECONDS)
                        return LocalScreenOcrCapture.SecondaryLineResult("微信号：$wxid", 0.96f)
                    }

                    override fun close() {
                        flatClosed.countDown()
                    }
                }
            },
            startRecognition = { _, onTerminal -> onTerminal(Result.success(meCoreBlocks)) {} },
        )
        flatGate.countDown()
        assertTrue(flatClosed.await(2, TimeUnit.SECONDS))
        val flatVerify = WeChatChatBackfillVerifier.verifyMeTabFromOcr(flatTimeoutRes, wxid)
        assertFalse(flatVerify.ok)
        assertEquals("OCR_LOW_CONFIDENCE", flatVerify.errorCode)
        val flatDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(flatTimeoutRes, flatVerify.errorCode, wxid)
        assertTrue(flatDiag, flatDiag.contains("bubble_zone=NONE"))
        assertTrue(flatDiag, flatDiag.contains("recheck=ID_INCOMPLETE_LAYOUT"))
        assertTrue(flatDiag, flatDiag.contains("me_layout=MENU_ROWS_INSUFFICIENT"))
        assertTrue(flatDiag, flatDiag.contains("second_pass=TIMEOUT_INFERENCE"))
    }

    @Test
    fun recognizeWithDriverPartialTimeoutPreservesOnlyCompleteMeLayoutNeverIncompleteMenuChatOrProfile() = runBlocking {
        val acct = "sample_782503"
        fun blk(t: String, x: Int, y: Int, r: Int, score: Float = 0.46f) =
            OcrLineBlock(t, intArrayOf(x, y, r, y + 20), score)

        val core = listOf(
            blk("微信号：$acct", 254, 155, 531),
            blk("设置", 134, 692, 235),
            blk("服务", 137, 285, 227, 0.99f),
            blk("收藏", 136, 376, 208),
            blk("表情", 139, 617, 218),
            blk("微信", 90, 951, 155),
            blk("通讯录", 323, 950, 430),
            blk("我", 853, 958, 901),
        )
        val noise = (0..29).map { blk("样本杂项$it", 645, 275 + it * 19, 770) }
        val chat = listOf(blk("蓝色款", 165, 426, 282), blk("灰色款", 179, 574, 297))
        val profile = listOf(
            blk("微信号：$acct", 254, 155, 531),
            blk("服务", 137, 285, 227, 0.99f),
            blk("收藏", 136, 376, 208),
            blk("表情", 139, 617, 218),
            blk("设置", 134, 692, 235),
            blk("发消息", 380, 760, 560, 0.98f),
        ) + noise.take(2)

        for (k in listOf("healthy", "crowded", "timeoutId", "menuTimeout", "conflict", "lateOther", "mixed", "lateChat", "lateProfile")) {
            val isChat = k == "lateChat"
            val bs = when (k) {
                "crowded" -> noise + core
                "lateOther" -> core + noise.take(2)
                "mixed" -> core + listOf(blk("输入消息", 74, 833, 245, 0.98f)) + noise.take(2)
                "lateChat" -> chat
                "lateProfile" -> profile
                else -> core
            }
            val go = CountDownLatch(1)
            val closed = CountDownLatch(1)
            val out = LocalScreenOcrCapture.recognizeWithDriver(
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = { _, _ -> 0xFFFFFFFF.toInt() },
                recycleBitmap = {},
                secondPassTimeoutMs = 150L,
                secondPassInitTimeoutMs = 300L,
                meRowReader = if (isChat) null else { _ -> emptyList() },
                secondPassFactory = {
                    object : LocalScreenOcrCapture.SecondaryLineVerifier {
                        override fun recognizeLine(
                            widthPx: Int,
                            heightPx: Int,
                            pixelReader: (Int, Int) -> Int,
                            boundsNorm: IntArray,
                        ): LocalScreenOcrCapture.SecondaryLineResult {
                            val t = bs.single { it.boundsNorm.contentEquals(boundsNorm) }.text
                            if ((k == "timeoutId" && t.startsWith("微信号")) ||
                                (k == "menuTimeout" && t == "设置") ||
                                (k in listOf("lateOther", "mixed", "lateProfile") && t.contains("杂项")) ||
                                (k == "lateChat" && t == "灰色款")
                            ) {
                                go.await(2, TimeUnit.SECONDS)
                            }
                            val retText = if (k == "conflict" && t.startsWith("微信号")) "微信号：sample_002503" else t
                            return LocalScreenOcrCapture.SecondaryLineResult(retText, 0.98f)
                        }

                        override fun close() {
                            closed.countDown()
                        }
                    }
                },
                startRecognition = { _, done -> done(Result.success(bs)) {} },
            )
            go.countDown()
            assertTrue(k, closed.await(3, TimeUnit.SECONDS))

            val ownOk = WeChatChatBackfillVerifier.verifyMeTabFromOcr(out, acct).ok
            val wrongOk = WeChatChatBackfillVerifier.verifyMeTabFromOcr(out, "sample_002503").ok
            val confirmed = out.count { WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(it) }
            val spState = WeChatChatBackfillVerifier.resolveSecondPassDiagState(out)
            assertFalse(k, wrongOk)
            when (k) {
                "healthy" -> {
                    assertTrue(k, ownOk)
                    assertEquals(k, 8, confirmed)
                    assertEquals(k, WeChatChatBackfillVerifier.OcrSecondPassDiagState.COMPLETED, spState)
                }
                "crowded" -> {
                    assertTrue(k, ownOk)
                    assertEquals(k, WeChatChatBackfillVerifier.OcrSecondPassDiagState.LINE_BUDGET_CAP, spState)
                }
                "lateOther" -> {
                    assertTrue(k, ownOk)
                    assertEquals(k, 8, confirmed)
                    assertEquals(k, WeChatChatBackfillVerifier.OcrSecondPassDiagState.PARTIAL_TIMEOUT_INFERENCE, spState)
                }
                "menuTimeout" -> {
                    assertFalse("$k must NOT promote partial ID when menu is incomplete on timeout", ownOk)
                    assertEquals("$k must preserve only original high-conf landmarks", 1, confirmed)
                    assertEquals(k, WeChatChatBackfillVerifier.OcrSecondPassDiagState.TIMEOUT_INFERENCE, spState)
                }
                "lateChat" -> {
                    assertFalse(k, ownOk)
                    assertEquals("$k must NOT promote first chat line when second line times out", 0, confirmed)
                    assertEquals(k, WeChatChatBackfillVerifier.OcrSecondPassDiagState.TIMEOUT_INFERENCE, spState)
                }
                "mixed" -> {
                    assertFalse(k, ownOk)
                    assertEquals("$k must NOT preserve partial results when chat input is present", 2, confirmed)
                    assertEquals(k, WeChatChatBackfillVerifier.OcrSecondPassDiagState.TIMEOUT_INFERENCE, spState)
                }
                "lateProfile" -> {
                    assertFalse(k, ownOk)
                    assertEquals("$k must NOT preserve partial results when profile landmarks are present", 2, confirmed)
                    assertEquals(k, WeChatChatBackfillVerifier.OcrSecondPassDiagState.TIMEOUT_INFERENCE, spState)
                }
                "timeoutId", "conflict" -> {
                    assertFalse(k, ownOk)
                }
            }
        }
    }

    @Test
    fun meTabMenuRegionRecheckFixesIconSpaceAndMissedRowsWithoutWeakeningGuards() = runBlocking {
        val w = 1080
        val h = 2376
        val wxid = "wxid_oneplus_me9"
        val bgWhite = 0xFFFFFFFF.toInt()
        val inkDark = 0xFF1A1A1A.toInt()
        val iconBlue = 0xFF2B7DE9.toInt()
        val chevronGrey = 0xFF909090.toInt()
        val chatCanvasGrey = 0xFFEDEDED.toInt()
        val chatBubbleGreen = 0xFF95EC69.toInt()

        fun paintMeScreenPixel(
            px: Int,
            py: Int,
            rows: List<Pair<IntRange, IntRange>>,
            withIcons: Boolean = true,
            withChevron: Boolean = true,
        ): Int {
            val nx = (px * 1000) / w
            val ny = (py * 1000) / h
            for ((rx, ry) in rows) {
                if (nx in rx && ny in ry) return inkDark
                if (withIcons && nx in 55..98 && ny in (ry.first - 2)..(ry.last + 2)) return iconBlue
            }
            if (withChevron && px in 990..1010 && rows.any { (_, ry) -> ny in ry }) return chevronGrey
            return bgWhite
        }

        // Standard 1080x2376 OnePlus Me menu bands matching x=137..223/140..226, y=287,362,617,692
        val standardMenuBands = listOf(
            (137..222) to (287..306),
            (137..222) to (362..381),
            (140..225) to (617..636),
            (140..225) to (692..711),
        )
        val menuLabelsByTop = mapOf(
            287 to "服务",
            362 to "收藏",
            617 to "表情",
            692 to "设置",
        )
        fun labelForMappedBounds(b: IntArray): Pair<String, Float>? {
            val entry = menuLabelsByTop.entries.minByOrNull { kotlin.math.abs(it.key - b[1]) } ?: return null
            if (kotlin.math.abs(entry.key - b[1]) > 8) return null
            if (b[0] < 120 || b[2] > 260) return null
            return entry.value to 0.95f
        }

        // Positive: MLKit merged icon/space on 2 rows and completely missed 2 rows; bottom tabs missing.
        // Second pass reuses existing local verifier on clean icon-free mapped regions -> PASSES!
        val messyMlKitBlocks = listOf(
            OcrLineBlock("微信号：$wxid", intArrayOf(250, 161, 539, 181), confidence = 0.58f),
            OcrLineBlock("● 服务", intArrayOf(55, 287, 223, 307), confidence = 0.88f),
            OcrLineBlock("收 藏", intArrayOf(137, 362, 223, 382), confidence = 0.84f),
        )
        val exactCropAssertions = mutableListOf<IntArray>()
        val closedOk = CountDownLatch(1)
        val recovered = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMeScreenPixel(px, py, standardMenuBands) },
            recycleBitmap = {},
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(
                        widthPx: Int,
                        heightPx: Int,
                        pixelReader: (Int, Int) -> Int,
                        boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult? {
                        return if (boundsNorm[1] in 150..190) {
                            LocalScreenOcrCapture.SecondaryLineResult("微信号：$wxid", 0.96f)
                        } else {
                            null
                        }
                    }

                    override fun recognizeLineExact(
                        widthPx: Int,
                        heightPx: Int,
                        pixelReader: (Int, Int) -> Int,
                        boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult? {
                        exactCropAssertions.add(boundsNorm)
                        // Must NEVER include left icon area (x < 120) or right chevron (x > 510)
                        assertTrue("icon leaked into crop: ${boundsNorm.contentToString()}", boundsNorm[0] >= 125)
                        assertTrue("crop too wide: ${boundsNorm.contentToString()}", boundsNorm[2] <= 240)
                        val match = labelForMappedBounds(boundsNorm) ?: return null
                        return LocalScreenOcrCapture.SecondaryLineResult(match.first, match.second)
                    }

                    override fun close() {
                        closedOk.countDown()
                    }
                }
            },
            startRecognition = { _, done -> done(Result.success(messyMlKitBlocks)) {} },
        )
        assertTrue(closedOk.await(2, TimeUnit.SECONDS))
        assertTrue("expected exact region crops >= 4, got=${exactCropAssertions.size}", exactCropAssertions.size >= 4)
        assertDebugMenuStateOrReleaseHidden(recovered, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertFalse(recovered.any { it.hasBubbleContainerProof })
        assertTrue(WeChatChatBackfillVerifier.meMenuRows(recovered).size == 4)
        val okVerify = WeChatChatBackfillVerifier.verifyMeTabFromOcr(recovered, wxid)
        assertTrue("${okVerify.errorCode}: ${okVerify.reasonZh}", okVerify.ok)
        assertEquals(wxid, okVerify.observedWechatId)
        // Wrong bound account still rejected
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(recovered, "wxid_different_id").ok)

        // Positive even when ALL MLKit blocks already have >= 0.70 confidence (missed rows + space/icon noise)
        val allHighConfMissed = listOf(
            OcrLineBlock("微信号：$wxid", intArrayOf(250, 161, 539, 181), confidence = 0.93f),
            OcrLineBlock("● 服务", intArrayOf(55, 287, 223, 307), confidence = 0.91f),
        )
        val closedAllHigh = CountDownLatch(1)
        val recoveredAllHigh = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMeScreenPixel(px, py, standardMenuBands) },
            recycleBitmap = {},
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(
                        widthPx: Int,
                        heightPx: Int,
                        pixelReader: (Int, Int) -> Int,
                        boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult? = null

                    override fun recognizeLineExact(
                        widthPx: Int,
                        heightPx: Int,
                        pixelReader: (Int, Int) -> Int,
                        boundsNorm: IntArray,
                    ): LocalScreenOcrCapture.SecondaryLineResult? {
                        val match = labelForMappedBounds(boundsNorm) ?: return null
                        return LocalScreenOcrCapture.SecondaryLineResult(match.first, match.second)
                    }

                    override fun close() {
                        closedAllHigh.countDown()
                    }
                }
            },
            startRecognition = { _, done -> done(Result.success(allHighConfMissed)) {} },
        )
        assertTrue(closedAllHigh.await(2, TimeUnit.SECONDS))
        assertDebugMenuStateOrReleaseHidden(recoveredAllHigh, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertTrue(WeChatChatBackfillVerifier.verifyMeTabFromOcr(recoveredAllHigh, wxid).ok)

        // Negative 1: Non-Me context (meRowReader == null chat backfill mode, profile page, chat input) -> NOT_RUN
        val chatModeBlocks = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMeScreenPixel(px, py, standardMenuBands, withIcons = false, withChevron = false) },
            recycleBitmap = {},
            meRowReader = null,
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray) = null
                    override fun recognizeLineExact(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray): LocalScreenOcrCapture.SecondaryLineResult {
                        throw AssertionError("Menu region recheck must NEVER run during customer chat OCR")
                    }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(allHighConfMissed)) {} },
        )
        assertDebugMenuStateOrReleaseHidden(chatModeBlocks, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.NOT_RUN)

        val profileContext = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = allHighConfMissed + OcrLineBlock("发消息", intArrayOf(320, 760, 680, 810), 0.96f),
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMeScreenPixel(px, py, standardMenuBands) },
            readStrip = { throw AssertionError("Must not probe profile page") },
        )
        assertDebugMenuStateOrReleaseHidden(profileContext, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_PROFILE_CONTEXT)

        // Negative 2: Insufficient or conflicting WeChat ID label -> specific debug skip enums (NOT_RUN in release)
        val noIdLabel = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = listOf(OcrLineBlock("昵称", intArrayOf(250, 110, 420, 140), 0.95f)),
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMeScreenPixel(px, py, standardMenuBands) },
            readStrip = { throw AssertionError("Must not probe without sufficient WeChat ID label") },
        )
        assertDebugMenuStateOrReleaseHidden(noIdLabel, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_ID_LABEL_MISSING)

        val conflictingId = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = allHighConfMissed + OcrLineBlock("微信号：wxid_other_2", intArrayOf(250, 220, 540, 240), 0.45f),
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMeScreenPixel(px, py, standardMenuBands) },
            readStrip = { throw AssertionError("Must not probe on conflicting WeChat ID") },
        )
        assertDebugMenuStateOrReleaseHidden(conflictingId, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_ID_CONFLICT)

        // Negative 3: Chat bubble enclosure around menu text -> rejected as INVALID_POSITION + NOT_ME_TAB_SCREEN
        val bubbledOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py ->
                val nx = (px * 1000) / w
                val ny = (py * 1000) / h
                for ((rx, ry) in standardMenuBands) {
                    if (nx in rx && ny in ry) return@recognizeWithDriver inkDark
                    if (nx in 120..250 && ny in (ry.first - 6)..(ry.last + 6)) return@recognizeWithDriver chatBubbleGreen
                }
                chatCanvasGrey
            },
            recycleBitmap = {},
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray) = null
                    override fun recognizeLineExact(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray): LocalScreenOcrCapture.SecondaryLineResult? {
                        val m = labelForMappedBounds(boundsNorm) ?: return null
                        return LocalScreenOcrCapture.SecondaryLineResult(m.first, m.second)
                    }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(allHighConfMissed)) {} },
        )
        assertDebugMenuStateOrReleaseHidden(bubbledOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.INVALID_POSITION)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(bubbledOut, wxid).ok)

        // Negative 4: Misaligned / out-of-column menu strips -> INVALID_POSITION & rejected
        val misalignedBands = listOf(
            (40..120) to (287..306),
            (260..345) to (362..381),
            (40..120) to (617..636),
            (260..345) to (692..711),
        )
        val invalidPosRes = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = listOf(OcrLineBlock("微信号：$wxid", intArrayOf(250, 161, 539, 181), confidence = 0.93f)),
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMeScreenPixel(px, py, misalignedBands, withIcons = false, withChevron = false) },
            readStrip = { b -> WeChatChatBackfillVerifier.ProfileStripReadOutcome(LocalScreenOcrCapture.SecondaryLineResult("设置", 0.95f)) },
        )
        assertDebugMenuStateOrReleaseHidden(invalidPosRes, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.INVALID_POSITION)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(invalidPosRes, wxid).ok)

        // Negative 5: Valid candidates but low confidence (< 0.70) or non-whitelist substring ("服务中心") -> LOW_CONFIDENCE & rejected
        val lowConfRes = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = allHighConfMissed,
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMeScreenPixel(px, py, standardMenuBands) },
            readStrip = { b ->
                val txt = if (b[1] in 355..390) "服务中心" else (labelForMappedBounds(b)?.first ?: "")
                val score = if (b[1] in 355..390) 0.95f else 0.62f
                WeChatChatBackfillVerifier.ProfileStripReadOutcome(LocalScreenOcrCapture.SecondaryLineResult(txt, score))
            },
        )
        assertDebugMenuStateOrReleaseHidden(lowConfRes, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.LOW_CONFIDENCE)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(lowConfRes, wxid).ok)

        // Negative 6: Empty menu pixel region below valid WeChat ID -> MISSING_CANDIDATES & rejected
        val missingCandRes = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = listOf(OcrLineBlock("微信号：$wxid", intArrayOf(250, 161, 539, 181), confidence = 0.93f)),
            widthPx = w,
            heightPx = h,
            pixelReader = { _, _ -> bgWhite },
            readStrip = { WeChatChatBackfillVerifier.ProfileStripReadOutcome(null) },
        )
        assertDebugMenuStateOrReleaseHidden(missingCandRes, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.MISSING_CANDIDATES)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(missingCandRes, wxid).ok)

        // Negative 7: Timeout during menu region re-read cleanly aborts and reports TIMEOUT_INFERENCE
        val menuGate = CountDownLatch(1)
        val menuClosed = CountDownLatch(1)
        val menuTimeoutOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMeScreenPixel(px, py, standardMenuBands) },
            recycleBitmap = {},
            secondPassTimeoutMs = 50L,
            secondPassInitTimeoutMs = 200L,
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray) = null
                    override fun recognizeLineExact(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray): LocalScreenOcrCapture.SecondaryLineResult? {
                        menuGate.await(2, TimeUnit.SECONDS)
                        return labelForMappedBounds(boundsNorm)?.let { LocalScreenOcrCapture.SecondaryLineResult(it.first, it.second) }
                    }
                    override fun close() {
                        menuClosed.countDown()
                    }
                }
            },
            startRecognition = { _, done -> done(Result.success(allHighConfMissed)) {} },
        )
        menuGate.countDown()
        assertTrue(menuClosed.await(2, TimeUnit.SECONDS))
        assertEquals(
            WeChatChatBackfillVerifier.OcrSecondPassDiagState.TIMEOUT_INFERENCE,
            WeChatChatBackfillVerifier.resolveSecondPassDiagState(menuTimeoutOut),
        )
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(menuTimeoutOut, wxid).ok)
    }

    @Test
    fun recheckMeTabMenuRegionUsesIndependentConfirmedRowsAsAnchorAvoidsBudgetAndRejectsOverlapDuplicatesAndMisalignment() {
        val w = 1080
        val h = 2376
        val wxid = "wxid_anchor_me4"
        val bgWhite = 0xFFFFFFFF.toInt()
        val inkDark = 0xFF1A1A1A.toInt()
        val iconBlue = 0xFF2B7DE9.toInt()
        val chevronGrey = 0xFF909090.toInt()

        fun paintMenu(px: Int, py: Int, bands: List<Pair<IntRange, IntRange>>): Int {
            val nx = (px * 1000) / w
            val ny = (py * 1000) / h
            for ((rx, ry) in bands) {
                if (nx in rx && ny in ry) return inkDark
                if (nx in 55..98 && ny in (ry.first - 2)..(ry.last + 2)) return iconBlue
            }
            if (px in 990..1010 && bands.any { (_, ry) -> ny in ry }) return chevronGrey
            return bgWhite
        }

        val idBlock = OcrLineBlock("微信号：$wxid", intArrayOf(250, 161, 539, 181), confidence = 0.94f)
        val rowSvc = OcrLineBlock("服务", intArrayOf(137, 287, 223, 307), confidence = 0.92f)
        val rowFav = OcrLineBlock("收藏", intArrayOf(137, 362, 223, 382), confidence = 0.91f)
        val rowEmo = OcrLineBlock("表情", intArrayOf(140, 617, 226, 637), confidence = 0.90f)
        val fourBands = listOf(
            (137..222) to (287..306),
            (137..222) to (362..381),
            (140..225) to (617..636),
            (140..225) to (692..711),
        )
        val labelsByTop = mapOf(287 to "服务", 362 to "收藏", 617 to "表情", 692 to "设置")
        fun readAtBand(b: IntArray, customMap: Map<Int, String> = labelsByTop): WeChatChatBackfillVerifier.ProfileStripReadOutcome {
            val hit = customMap.entries.minByOrNull { kotlin.math.abs(it.key - b[1]) }
                ?.takeIf { kotlin.math.abs(it.key - b[1]) <= 8 }
            return WeChatChatBackfillVerifier.ProfileStripReadOutcome(
                hit?.let { LocalScreenOcrCapture.SecondaryLineResult(it.value, 0.95f) },
            )
        }

        // 0) Fail-closed invariant: meMenuRows() stays EMPTY on incomplete layouts (1 row or 3 rows without bottom tabs)
        val oneConfirmedBlocks = listOf(idBlock, rowSvc)
        val threeConfirmedNoTabs = listOf(idBlock, rowSvc, rowFav, rowEmo)
        assertTrue(WeChatChatBackfillVerifier.meMenuRows(oneConfirmedBlocks).isEmpty())
        assertTrue(WeChatChatBackfillVerifier.meMenuRows(threeConfirmedNoTabs).isEmpty())

        // 1) One confirmed row ("服务"@287): used as anchor & avoided cleanly without probing 287
        val probedOne = mutableListOf<IntArray>()
        val resOneConfirmed = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = oneConfirmedBlocks,
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMenu(px, py, fourBands) },
            readStrip = { b ->
                probedOne.add(b)
                readAtBand(b)
            },
        )
        assertDebugMenuStateOrReleaseHidden(resOneConfirmed, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertTrue("confirmed row @287 must NOT be re-probed", probedOne.none { it[1] in 275..315 })
        assertEquals(3, probedOne.size)
        assertTrue(WeChatChatBackfillVerifier.verifyMeTabFromOcr(resOneConfirmed, wxid).ok)

        // 2) No bottom tabs with 3 confirmed rows + 4 extra distractors before 4th row:
        // Previously 3 confirmed + 3 distractors exhausted 6-candidate budget before reaching @692.
        // Now the 3 confirmed rows consume 0 slots, leaving budget to reach and recover "设置"@692!
        val threePlusDistractorBands = listOf(
            (137..222) to (287..306), // confirmed 服务
            (137..222) to (362..381), // confirmed 收藏
            (138..224) to (420..438), // distractor 1
            (138..224) to (470..488), // distractor 2
            (138..224) to (520..538), // distractor 3
            (138..224) to (568..586), // distractor 4
            (140..225) to (617..636), // confirmed 表情
            (140..225) to (692..711), // missing 设置 (8th band on screen!)
        )
        val probedThreeBudget = mutableListOf<IntArray>()
        val resThreeBudget = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = threeConfirmedNoTabs,
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMenu(px, py, threePlusDistractorBands) },
            readStrip = { b ->
                probedThreeBudget.add(b)
                readAtBand(b)
            },
        )
        assertDebugMenuStateOrReleaseHidden(resThreeBudget, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertTrue(
            "3 confirmed rows (287,362,617) must consume ZERO probes",
            probedThreeBudget.none { it[1] in 275..315 || it[1] in 350..390 || it[1] in 605..645 },
        )
        assertTrue("expected 4th row @692 reached within unconfirmed budget", probedThreeBudget.any { it[1] in 682..720 })
        assertTrue(WeChatChatBackfillVerifier.verifyMeTabFromOcr(resThreeBudget, wxid).ok)

        // 3) 3 menu bands only: rejected without bottom tabs (no threshold weakening), accepted with bottom tabs
        val threeBandsOnly = fourBands.take(3)
        val resThreeNoTabs = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = oneConfirmedBlocks,
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMenu(px, py, threeBandsOnly) },
            readStrip = { b -> readAtBand(b) },
        )
        assertTrue(WeChatChatBackfillVerifier.meMenuRows(resThreeNoTabs).isEmpty())
        assertTrue(resThreeNoTabs.none { it.recheckedMeMenuLandmark.isNotEmpty() })
        assertDebugMenuStateOrReleaseHidden(resThreeNoTabs, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.MISSING_CANDIDATES)
        // Even on zero initial menu rows (pure 3-row scan), 3 rows without bottom tabs are rejected (threshold NOT lowered)
        val resPureThreeNoTabs = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = listOf(idBlock),
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMenu(px, py, threeBandsOnly) },
            readStrip = { b -> readAtBand(b) },
        )
        assertTrue(WeChatChatBackfillVerifier.meMenuRows(resPureThreeNoTabs).isEmpty())
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(resPureThreeNoTabs, wxid).ok)
        assertDebugMenuStateOrReleaseHidden(resPureThreeNoTabs, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.MISSING_CANDIDATES)

        val synthBottomTabs = listOf(
            OcrLineBlock("微信", intArrayOf(90, 956, 160, 976), confidence = 0.92f),
            OcrLineBlock("通讯录", intArrayOf(315, 956, 435, 976), confidence = 0.92f),
            OcrLineBlock("发现", intArrayOf(590, 956, 660, 976), confidence = 0.92f),
            OcrLineBlock("我", intArrayOf(850, 956, 900, 976), confidence = 0.92f),
        )
        val resThreeWithTabs = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = oneConfirmedBlocks + synthBottomTabs,
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMenu(px, py, threeBandsOnly) },
            readStrip = { b -> readAtBand(b) },
        )
        assertDebugMenuStateOrReleaseHidden(resThreeWithTabs, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertEquals(3, WeChatChatBackfillVerifier.meMenuRows(resThreeWithTabs).size)
        assertTrue(WeChatChatBackfillVerifier.verifyMeTabFromOcr(resThreeWithTabs, wxid).ok)

        // 4) Misaligned confirmed rows or pixel candidates anchored by confirmed row -> INVALID_POSITION
        val misalignedConfirmed = listOf(
            idBlock,
            OcrLineBlock("服务", intArrayOf(95, 287, 185, 307), confidence = 0.92f),
            OcrLineBlock("收藏", intArrayOf(185, 362, 275, 382), confidence = 0.91f),
        )
        val resMisalignedConfirmed = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = misalignedConfirmed,
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMenu(px, py, fourBands) },
            readStrip = { throw AssertionError("misaligned confirmed rows must fail before probing") },
        )
        assertTrue(WeChatChatBackfillVerifier.meMenuRows(resMisalignedConfirmed).isEmpty())
        assertDebugMenuStateOrReleaseHidden(resMisalignedConfirmed, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.INVALID_POSITION)

        val anchoredShiftedBands = listOf(
            (137..222) to (287..306), // matches confirmed 服务@137
            (200..285) to (362..381), // shifted +63 > 45 relative to anchor 137!
            (200..285) to (617..636),
            (200..285) to (692..711),
        )
        val resAnchorRejectedShift = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = oneConfirmedBlocks,
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMenu(px, py, anchoredShiftedBands) },
            readStrip = { b -> readAtBand(b) },
        )
        assertTrue(WeChatChatBackfillVerifier.meMenuRows(resAnchorRejectedShift).isEmpty())
        assertTrue(resAnchorRejectedShift.none { it.recheckedMeMenuLandmark.isNotEmpty() })
        assertDebugMenuStateOrReleaseHidden(resAnchorRejectedShift, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.INVALID_POSITION)

        // 5) Overlapping / crowded vertical spacing (< 35 norm gap) -> INVALID_POSITION
        val crowdedBands = listOf(
            (137..222) to (287..306), // 服务 confirmed
            (137..222) to (316..335), // 316 - 287 = 29 < 35!
            (140..225) to (617..636),
            (140..225) to (692..711),
        )
        val resCrowded = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = oneConfirmedBlocks,
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMenu(px, py, crowdedBands) },
            readStrip = { b -> readAtBand(b, mapOf(316 to "收藏", 617 to "表情", 692 to "设置")) },
        )
        assertTrue(WeChatChatBackfillVerifier.meMenuRows(resCrowded).isEmpty())
        assertTrue(resCrowded.none { it.recheckedMeMenuLandmark.isNotEmpty() })
        assertDebugMenuStateOrReleaseHidden(resCrowded, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.INVALID_POSITION)

        // 6) Duplicate landmark rejection: confirmed duplicate OR re-read candidate echoing confirmed label -> INVALID_POSITION
        val duplicateConfirmed = listOf(
            idBlock,
            rowSvc,
            OcrLineBlock("服务", intArrayOf(137, 362, 223, 382), confidence = 0.91f),
        )
        val resDupConfirmed = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = duplicateConfirmed,
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMenu(px, py, fourBands) },
            readStrip = { throw AssertionError("duplicate confirmed rows must fail before probing") },
        )
        assertDebugMenuStateOrReleaseHidden(resDupConfirmed, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.INVALID_POSITION)

        val resDupCandidate = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = oneConfirmedBlocks + synthBottomTabs,
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py -> paintMenu(px, py, fourBands) },
            readStrip = { b ->
                // @362 maliciously/erroneously reads duplicate "服务"
                readAtBand(b, mapOf(362 to "服务", 617 to "表情", 692 to "设置"))
            },
        )
        assertDebugMenuStateOrReleaseHidden(resDupCandidate, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.INVALID_POSITION)
    }

    private fun assertDebugMenuStateOrReleaseHidden(
        blocks: List<OcrLineBlock>,
        expectedDebugState: WeChatChatBackfillVerifier.MeMenuRegionRecheckState,
    ) {
        if (com.touchlink.android.BuildConfig.DEBUG) {
            assertEquals(
                expectedDebugState,
                WeChatChatBackfillVerifier.resolveMenuRegionRecheckState(blocks),
            )
            assertEquals(
                expectedDebugState,
                WeChatChatBackfillVerifier.resolveMenuRegionRecheckState(blocks, debugBuild = true),
            )
            assertEquals(
                WeChatChatBackfillVerifier.MeMenuRegionRecheckState.NOT_RUN,
                WeChatChatBackfillVerifier.resolveMenuRegionRecheckState(blocks, debugBuild = false),
            )
        } else {
            assertTrue(
                "Release build must not retain debug menuRegionRecheckState",
                blocks.all { it.menuRegionRecheckState.isEmpty() },
            )
            assertEquals(
                WeChatChatBackfillVerifier.MeMenuRegionRecheckState.NOT_RUN,
                WeChatChatBackfillVerifier.resolveMenuRegionRecheckState(blocks),
            )
            assertEquals(
                WeChatChatBackfillVerifier.MeMenuRegionRecheckState.NOT_RUN,
                WeChatChatBackfillVerifier.resolveMenuRegionRecheckState(blocks, debugBuild = true),
            )
        }
    }

    @Test
    fun meTabMenuRegionRecheckFixesRightSideCardTextLowConfIdAndPriorityStarvationWithoutWeakeningGuards() = runBlocking {
        val w = 1080
        val h = 2376
        val bgWhite = 0xFFFFFFFF.toInt()
        val inkDark = 0xFF1A1A1A.toInt()
        val iconBlue = 0xFF2B7DE9.toInt()
        val chevronGrey = 0xFF909090.toInt()
        val chatCanvasGrey = 0xFFEDEDED.toInt()
        val chatBubbleGreen = 0xFF95EC69.toInt()

        val standardMenuBands = listOf(
            (137..222) to (287..306),
            (137..222) to (362..381),
            (140..225) to (617..636),
            (140..225) to (692..711),
        )
        val menuLabelsByTop = mapOf(
            287 to "服务",
            362 to "收藏",
            617 to "表情",
            692 to "设置",
        )
        fun paintMePixel(px: Int, py: Int): Int {
            val nx = (px * 1000) / w
            val ny = (py * 1000) / h
            for ((rx, ry) in standardMenuBands) {
                if (nx in rx && ny in ry) return inkDark
                if (nx in 55..98 && ny in (ry.first - 2)..(ry.last + 2)) return iconBlue
            }
            if (px in 990..1010 && standardMenuBands.any { (_, ry) -> ny in ry }) return chevronGrey
            return bgWhite
        }
        fun labelForBand(b: IntArray): Pair<String, Float>? {
            val entry = menuLabelsByTop.entries.minByOrNull { kotlin.math.abs(it.key - b[1]) } ?: return null
            if (kotlin.math.abs(entry.key - b[1]) > 8) return null
            if (b[0] < 120 || b[2] > 260) return null
            return entry.value to 0.95f
        }

        // 1) Right-side non-bubble UI badge/subtitle on uniform full-width Me card row with landmarks=OK:
        // Previously blocked unconditionally by hasRightSelfMessage -> menu_recheck=NOT_RUN.
        val wxidRightBadge = "wxid_me_right1"
        val rightBadgeBlocks = listOf(
            OcrLineBlock("微信号：$wxidRightBadge", intArrayOf(250, 161, 539, 181), confidence = 0.56f),
            OcrLineBlock("服务", intArrayOf(137, 287, 223, 307), confidence = 0.92f),
            OcrLineBlock("去设置", intArrayOf(790, 692, 910, 711), confidence = 0.91f),
        )
        val rightBadgePixelReader: (Int, Int) -> Int = { px, py ->
            val nx = (px * 1000) / w
            val ny = (py * 1000) / h
            if (nx in 790..910 && ny in 692..711) inkDark else paintMePixel(px, py)
        }
        val rightBadgeOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = w,
            heightPx = h,
            pixelReader = rightBadgePixelReader,
            recycleBitmap = {},
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray) =
                        if (boundsNorm[1] in 150..190) LocalScreenOcrCapture.SecondaryLineResult("微信号：$wxidRightBadge", 0.96f) else null
                    override fun recognizeLineExact(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray) =
                        labelForBand(boundsNorm)?.let { LocalScreenOcrCapture.SecondaryLineResult(it.first, it.second) }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(rightBadgeBlocks)) {} },
        )
        assertDebugMenuStateOrReleaseHidden(rightBadgeOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertEquals(4, WeChatChatBackfillVerifier.meMenuRows(rightBadgeOut).size)
        assertTrue(WeChatChatBackfillVerifier.verifyMeTabFromOcr(rightBadgeOut, wxidRightBadge).ok)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(rightBadgeOut, "wxid_wrong_acct").ok)

        // Counter-guard: Real green chat bubble on right side MUST remain blocked (SKIPPED_NON_ME_CONTEXT)
        val rightBubbleOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py ->
                val nx = (px * 1000) / w
                val ny = (py * 1000) / h
                when {
                    nx in 790..910 && ny in 692..711 -> inkDark
                    nx in 760..940 && ny in 680..722 -> chatBubbleGreen
                    else -> chatCanvasGrey
                }
            },
            recycleBitmap = {},
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray) =
                        if (boundsNorm[1] in 150..190) LocalScreenOcrCapture.SecondaryLineResult("微信号：$wxidRightBadge", 0.96f) else null
                    override fun recognizeLineExact(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray): LocalScreenOcrCapture.SecondaryLineResult {
                        throw AssertionError("Must not probe menu when right-side chat bubble is present")
                    }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(rightBadgeBlocks)) {} },
        )
        assertDebugMenuStateOrReleaseHidden(rightBubbleOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT)
        assertTrue(WeChatChatBackfillVerifier.meMenuRows(rightBubbleOut).isEmpty())
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(rightBubbleOut, wxidRightBadge).ok)

        // 2) Eligible < 0.40f primary ID block on landmarks=OK frame:
        // Recovers menu layout cleanly, yet STILL rejects when ID corroboration stays below 0.70f!
        val wxidLowConf = "wxid_me_low31"
        val lowIdBlocks = listOf(
            OcrLineBlock("微信号：$wxidLowConf", intArrayOf(250, 161, 539, 181), confidence = 0.31f),
            OcrLineBlock("服务", intArrayOf(137, 287, 223, 307), confidence = 0.92f),
        )
        val lowIdStillFailOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = w,
            heightPx = h,
            pixelReader = ::paintMePixel,
            recycleBitmap = {},
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray) =
                        if (boundsNorm[1] in 150..190) LocalScreenOcrCapture.SecondaryLineResult("微信号：$wxidLowConf", 0.58f) else null
                    override fun recognizeLineExact(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray) =
                        labelForBand(boundsNorm)?.let { LocalScreenOcrCapture.SecondaryLineResult(it.first, it.second) }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(lowIdBlocks)) {} },
        )
        assertDebugMenuStateOrReleaseHidden(lowIdStillFailOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertEquals(4, WeChatChatBackfillVerifier.meMenuRows(lowIdStillFailOut).size)
        val lowIdVerify = WeChatChatBackfillVerifier.verifyMeTabFromOcr(lowIdStillFailOut, wxidLowConf)
        assertFalse("Menu HIT must NEVER substitute for ID confidence", lowIdVerify.ok)
        assertEquals("OCR_LOW_CONFIDENCE", lowIdVerify.errorCode)

        val lowIdCorroboratedOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = w,
            heightPx = h,
            pixelReader = ::paintMePixel,
            recycleBitmap = {},
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray) =
                        if (boundsNorm[1] in 150..190) LocalScreenOcrCapture.SecondaryLineResult("微信号：$wxidLowConf", 0.95f) else null
                    override fun recognizeLineExact(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray) =
                        labelForBand(boundsNorm)?.let { LocalScreenOcrCapture.SecondaryLineResult(it.first, it.second) }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(lowIdBlocks)) {} },
        )
        assertDebugMenuStateOrReleaseHidden(lowIdCorroboratedOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertEquals(4, WeChatChatBackfillVerifier.meMenuRows(lowIdCorroboratedOut).size)
        assertTrue(WeChatChatBackfillVerifier.verifyMeTabFromOcr(lowIdCorroboratedOut, wxidLowConf).ok)

        // 3) Low-confidence secondaryText matching PROFILE_ACTION_LANDMARKS must NOT hijack Me tab without exclusive landmarks
        val wxidHalluc = "wxid_me_halluc"
        val hallucProfileBlocks = listOf(
            OcrLineBlock("微信号：$wxidHalluc", intArrayOf(250, 161, 539, 181), confidence = 0.56f),
            OcrLineBlock("状态", intArrayOf(340, 220, 440, 240), confidence = 0.45f),
            OcrLineBlock("收藏", intArrayOf(137, 362, 223, 382), confidence = 0.91f),
            OcrLineBlock("朋友圈", intArrayOf(137, 460, 245, 480), confidence = 0.91f),
        )
        val hallucOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = w,
            heightPx = h,
            pixelReader = ::paintMePixel,
            recycleBitmap = {},
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray) = when (boundsNorm[1]) {
                        in 150..190 -> LocalScreenOcrCapture.SecondaryLineResult("微信号：$wxidHalluc", 0.95f)
                        in 215..245 -> LocalScreenOcrCapture.SecondaryLineResult("更多信息", 0.52f)
                        else -> null
                    }
                    override fun recognizeLineExact(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray) =
                        labelForBand(boundsNorm)?.let { LocalScreenOcrCapture.SecondaryLineResult(it.first, it.second) }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(hallucProfileBlocks)) {} },
        )
        assertDebugMenuStateOrReleaseHidden(hallucOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertTrue(WeChatChatBackfillVerifier.meMenuRows(hallucOut).size >= 4)
        assertTrue(WeChatChatBackfillVerifier.verifyMeTabFromOcr(hallucOut, wxidHalluc).ok)

        // 4) Priority-2 low-confidence noise lines must NOT starve menu region recheck past MAX_SECOND_PASS_LINES
        val wxidStarved = "wxid_me_starve"
        val noiseBlocks = (0 until 25).map { idx ->
            OcrLineBlock("杂项$idx", intArrayOf(640, 260 + idx * 20, 760, 278 + idx * 20), confidence = 0.52f)
        }
        val starvedBlocks = noiseBlocks + listOf(
            OcrLineBlock("微信号：$wxidStarved", intArrayOf(250, 161, 539, 181), confidence = 0.55f),
            OcrLineBlock("服务", intArrayOf(137, 287, 223, 307), confidence = 0.92f),
        )
        val starvedOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = w,
            heightPx = h,
            pixelReader = ::paintMePixel,
            recycleBitmap = {},
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray) =
                        if (boundsNorm[1] in 150..190) LocalScreenOcrCapture.SecondaryLineResult("微信号：$wxidStarved", 0.96f)
                        else LocalScreenOcrCapture.SecondaryLineResult("杂项", 0.90f)
                    override fun recognizeLineExact(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray) =
                        labelForBand(boundsNorm)?.let { LocalScreenOcrCapture.SecondaryLineResult(it.first, it.second) }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(starvedBlocks)) {} },
        )
        assertDebugMenuStateOrReleaseHidden(starvedOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertEquals(4, WeChatChatBackfillVerifier.meMenuRows(starvedOut).size)
        assertEquals(WeChatChatBackfillVerifier.OcrSecondPassDiagState.LINE_BUDGET_CAP, WeChatChatBackfillVerifier.resolveSecondPassDiagState(starvedOut))
        assertTrue(WeChatChatBackfillVerifier.verifyMeTabFromOcr(starvedOut, wxidStarved).ok)

        // 5) Single ID row primary/secondary disagreement -> SKIPPED_ID_CONFLICT in debug, NOT_RUN in release;
        //    probed non-Me token -> ABORTED_NON_ME_PROBE; budget exhaustion -> SKIPPED_BUDGET.
        val wxidDisagree = "wxid_me_disa1"
        val disagreeBlocks = listOf(
            OcrLineBlock("微信号：$wxidDisagree", intArrayOf(250, 161, 539, 181), confidence = 0.55f),
            OcrLineBlock("服务", intArrayOf(137, 287, 223, 307), confidence = 0.92f),
        )
        val disagreeOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = w,
            heightPx = h,
            pixelReader = ::paintMePixel,
            recycleBitmap = {},
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray) =
                        if (boundsNorm[1] in 150..190) LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_me_disa2", 0.92f) else null
                    override fun recognizeLineExact(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray): LocalScreenOcrCapture.SecondaryLineResult {
                        throw AssertionError("Must not probe menu when ID primary vs secondary disagrees")
                    }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(disagreeBlocks)) {} },
        )
        assertDebugMenuStateOrReleaseHidden(disagreeOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_ID_CONFLICT)
        val disagreeVerify = WeChatChatBackfillVerifier.verifyMeTabFromOcr(disagreeOut, wxidDisagree)
        assertFalse(disagreeVerify.ok)
        assertEquals("NOT_ME_TAB_SCREEN", disagreeVerify.errorCode)
        if (com.touchlink.android.BuildConfig.DEBUG) {
            val disagreeDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(disagreeOut, "OCR_LOW_CONFIDENCE", wxidDisagree, debugBuild = true)
            assertTrue(disagreeDiag, disagreeDiag.contains("menu_recheck=SKIPPED_ID_CONFLICT"))
            assertFalse(WeChatChatBackfillVerifier.diagnoseMeTabFailure(disagreeOut, "OCR_LOW_CONFIDENCE", wxidDisagree, debugBuild = false).contains("menu_recheck="))
        } else {
            assertFalse(WeChatChatBackfillVerifier.diagnoseMeTabFailure(disagreeOut, "OCR_LOW_CONFIDENCE", wxidDisagree).contains("menu_recheck="))
            val forcedDebugDiag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(disagreeOut, "OCR_LOW_CONFIDENCE", wxidDisagree, debugBuild = true)
            assertTrue(forcedDebugDiag, forcedDebugDiag.contains("menu_recheck=NOT_RUN"))
            assertFalse(forcedDebugDiag, forcedDebugDiag.contains("SKIPPED_ID_CONFLICT"))
        }

        val abortedProbeOut = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = listOf(
                OcrLineBlock("微信号：$wxidDisagree", intArrayOf(250, 161, 539, 181), confidence = 0.55f),
                OcrLineBlock("服务", intArrayOf(137, 287, 223, 307), confidence = 0.92f),
            ),
            widthPx = w,
            heightPx = h,
            pixelReader = ::paintMePixel,
            readStrip = { WeChatChatBackfillVerifier.ProfileStripReadOutcome(LocalScreenOcrCapture.SecondaryLineResult("发消息", 0.92f)) },
        )
        assertDebugMenuStateOrReleaseHidden(abortedProbeOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.ABORTED_NON_ME_PROBE)
        assertTrue(WeChatChatBackfillVerifier.meMenuRows(abortedProbeOut).isEmpty())
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(abortedProbeOut, wxidDisagree).ok)

        val budgetExhaustedOut = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = listOf(
                OcrLineBlock("微信号：$wxidDisagree", intArrayOf(250, 161, 539, 181), confidence = 0.55f),
                OcrLineBlock("服务", intArrayOf(137, 287, 223, 307), confidence = 0.92f),
            ),
            widthPx = w,
            heightPx = h,
            pixelReader = ::paintMePixel,
            readStrip = { WeChatChatBackfillVerifier.ProfileStripReadOutcome(interrupted = true, budgetExhausted = true) },
        )
        assertDebugMenuStateOrReleaseHidden(budgetExhaustedOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_BUDGET)
        assertTrue(WeChatChatBackfillVerifier.meMenuRows(budgetExhaustedOut).isEmpty())
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(budgetExhaustedOut, wxidDisagree).ok)

        // Low-confidence ID (< 0.40f) without landmarks=OK remains SKIPPED_ID_LOW_CONF in debug, NOT_RUN in release
        val lowIdNoLandmarksOut = WeChatChatBackfillVerifier.recheckMeTabMenuRegion(
            blocks = listOf(OcrLineBlock("微信号：$wxidDisagree", intArrayOf(250, 161, 539, 181), confidence = 0.31f)),
            widthPx = w,
            heightPx = h,
            pixelReader = ::paintMePixel,
            readStrip = { throw AssertionError("Must not probe without landmarks when ID confidence < 0.40f") },
        )
        assertDebugMenuStateOrReleaseHidden(lowIdNoLandmarksOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_ID_LOW_CONF)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(lowIdNoLandmarksOut, wxidDisagree).ok)

        // 6) QAFlatMenu.twoIds & order-independent ID conflict rejection must propagate all the way through
        //    verifyMeTabFromOcr and WeChatProjectionContinuityProof even in release mode (without debug menu_recheck state).
        val wxidPrimary = "wxid_oneplus_me9"
        val wxidOther = "qa_other_id"
        val twoIdsForward = listOf(
            OcrLineBlock("微信号：$wxidPrimary", intArrayOf(252, 155, 675, 174), confidence = 0.58f),
            OcrLineBlock("微信号：$wxidOther", intArrayOf(254, 183, 683, 202), confidence = 0.97f),
            OcrLineBlock("服务", intArrayOf(137, 287, 222, 306), confidence = 0.95f),
            OcrLineBlock("收 藏", intArrayOf(137, 362, 222, 381), confidence = 0.62f),
            OcrLineBlock("微信", intArrayOf(89, 956, 158, 975), confidence = 0.96f),
            OcrLineBlock("通讯录", intArrayOf(329, 956, 412, 975), confidence = 0.96f),
            OcrLineBlock("发现", intArrayOf(591, 956, 660, 975), confidence = 0.96f),
            OcrLineBlock("我", intArrayOf(855, 956, 895, 975), confidence = 0.96f),
        )
        val twoIdsReversed = listOf(twoIdsForward[1], twoIdsForward[0]) + twoIdsForward.drop(2)
        for ((label, rawInput) in listOf("forward" to twoIdsForward, "reversed" to twoIdsReversed)) {
            val outTwo = LocalScreenOcrCapture.recognizeWithDriver(
                widthPx = w,
                heightPx = h,
                pixelReader = { _, _ -> bgWhite },
                recycleBitmap = {},
                meRowReader = { emptyList() },
                secondPassFactory = {
                    object : LocalScreenOcrCapture.SecondaryLineVerifier {
                        override fun recognizeLine(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray) =
                            if (boundsNorm[1] in 150..190) LocalScreenOcrCapture.SecondaryLineResult("微信号：$wxidPrimary", 0.96f) else null
                        override fun recognizeLineExact(widthPx: Int, heightPx: Int, pixelReader: (Int, Int) -> Int, boundsNorm: IntArray): LocalScreenOcrCapture.SecondaryLineResult {
                            throw AssertionError("Must not probe menu when two conflicting IDs exist ($label)")
                        }
                        override fun close() {}
                    }
                },
                startRecognition = { _, done -> done(Result.success(rawInput)) {} },
            )
            assertDebugMenuStateOrReleaseHidden(outTwo, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_ID_CONFLICT)
            val resCurrent = WeChatChatBackfillVerifier.verifyMeTabFromOcr(outTwo, wxidPrimary)
            assertFalse("$label must reject", resCurrent.ok)
            assertEquals("OCR_LOW_CONFIDENCE", resCurrent.errorCode)

            // Strip debug-only menuRegionRecheckState to verify release equivalence even in debug test runs
            val releaseBlocks = outTwo.map { it.copy(menuRegionRecheckState = "") }
            val resRelease = WeChatChatBackfillVerifier.verifyMeTabFromOcr(releaseBlocks, wxidPrimary)
            assertFalse("$label release must reject without debug state", resRelease.ok)
            assertEquals("OCR_LOW_CONFIDENCE", resRelease.errorCode)
        }

        // Inline + split ID conflict must also trigger SKIPPED_ID_CONFLICT and fail verifyMeTabFromOcr
        val inlinePlusSplitConflict = listOf(
            OcrLineBlock("微信号：$wxidPrimary", intArrayOf(252, 155, 675, 174), confidence = 0.58f),
            OcrLineBlock("微信号：", intArrayOf(254, 183, 368, 202), confidence = 0.96f),
            OcrLineBlock(wxidOther, intArrayOf(374, 183, 683, 202), confidence = 0.97f),
            OcrLineBlock("服务", intArrayOf(137, 287, 222, 306), confidence = 0.95f),
            OcrLineBlock("微信", intArrayOf(89, 956, 158, 975), confidence = 0.96f),
            OcrLineBlock("我", intArrayOf(855, 956, 895, 975), confidence = 0.96f),
        )
        val splitConflictSkip = WeChatChatBackfillVerifier.classifyMeMenuRecheckSkipReason(inlinePlusSplitConflict, w, h) { _, _ -> bgWhite }
        assertEquals(WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_ID_CONFLICT, splitConflictSkip)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(inlinePlusSplitConflict, wxidPrimary).ok)
    }

    @Test
    fun deferredProfileActionRecoveryReevaluatesProfileIdAndTitleBoundedWithoutReopeningBudgetOrTimeoutReuse() = runBlocking {
        // Positive 1: Deferred truncated profile action ("发消…" 0.57) recovers to "发消息" 0.99 in Step C,
        // triggering bounded re-evaluation of profile ID tight-crop recheck without duplicate probes.
        data class IdScenario(val w: Int, val h: Int, val dark: Boolean, val hasCandidateHint: Boolean)
        for (sc in listOf(
            IdScenario(1080, 2400, dark = false, hasCandidateHint = false),
            IdScenario(1080, 2400, dark = true, hasCandidateHint = true),
            IdScenario(720, 1600, dark = false, hasCandidateHint = false),
            IdScenario(1440, 3200, dark = true, hasCandidateHint = true),
        )) {
            val profileBlocks = buildList {
                add(OcrLineBlock("林女士", intArrayOf(255, 110, 408, 134), 0.99f))
                if (sc.hasCandidateHint) {
                    add(OcrLineBlock("wx*", intArrayOf(256, 165, 583, 183), 0.55f))
                }
                add(OcrLineBlock("地区：广东 深圳", intArrayOf(256, 191, 510, 209), 0.98f))
                add(OcrLineBlock("发消…", intArrayOf(380, 690, 560, 735), 0.57f))
            }
            val pixelReader = buildSyntheticProfilePixelReader(widthPx = sc.w, heightPx = sc.h, darkMode = sc.dark)
            var opens = 0
            var closes = 0
            var recycled = 0
            val exactProbes = mutableListOf<List<Int>>()
            val out = LocalScreenOcrCapture.recognizeWithDriver(
                widthPx = sc.w,
                heightPx = sc.h,
                pixelReader = pixelReader,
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
                        ): LocalScreenOcrCapture.SecondaryLineResult =
                            if (boundsNorm[1] == 690) LocalScreenOcrCapture.SecondaryLineResult("发消息", 0.99f)
                            else LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)

                        override fun recognizeLineExact(
                            widthPx: Int,
                            heightPx: Int,
                            pixelReader: (Int, Int) -> Int,
                            boundsNorm: IntArray,
                        ): LocalScreenOcrCapture.SecondaryLineResult {
                            assertEquals(0, recycled)
                            exactProbes.add(boundsNorm.toList())
                            val normW = boundsNorm[2] - boundsNorm[0]
                            val normH = boundsNorm[3] - boundsNorm[1]
                            if (normW > 390 || normH > 32 || boundsNorm[0] <= 232 || boundsNorm[2] >= 895 ||
                                boundsNorm[3] >= 191 || boundsNorm[1] <= 134
                            ) {
                                return LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
                            }
                            return if (boundsNorm[1] in 160..168 && boundsNorm[3] in 180..188 &&
                                boundsNorm[0] in 244..260 && boundsNorm[2] in 580..596
                            ) {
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
                startRecognition = { _, onTerminal -> onTerminal(Result.success(profileBlocks)) {} },
            )
            assertEquals(1, opens)
            assertEquals(1, closes)
            assertEquals(1, recycled)
            assertTrue("expected non-empty tight ID probes", exactProbes.isNotEmpty())
            assertEquals("must never consume duplicate exact probes", exactProbes.size, exactProbes.toSet().size)
            val resolved = WeChatChatBackfillVerifier.detectContactProfileFromOcr(out, "qa_primary")
            assertTrue("${resolved.errorCode}: ${resolved.reasonZh}", resolved.found)
            assertEquals("wxid_Pilot99Ab", resolved.wechatId)
            assertEquals("林女士", resolved.displayTitle)
            assertDebugMenuStateOrReleaseHidden(out, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_PROFILE_CONTEXT)
        }

        // Positive 2: Deferred "发消…" (0.57) recovers to "发消息" (0.99), triggering profile title icon-strip cleanup.
        data class TitleScenario(val w: Int, val h: Int, val dark: Boolean, val kind: String, val primaryText: String, val primaryConf: Float)
        for (sc in listOf(
            TitleScenario(1080, 2376, dark = false, kind = "GENDER_BLUE", primaryText = "林女士Q", primaryConf = 0.99f),
            TitleScenario(1080, 2376, dark = false, kind = "GENDER_BLUE", primaryText = "林", primaryConf = 0.65f),
            TitleScenario(1440, 3168, dark = true, kind = "GENDER_PINK", primaryText = "林女士♀", primaryConf = 0.98f),
            TitleScenario(720, 1584, dark = false, kind = "GENDER_BLUE", primaryText = "林女", primaryConf = 0.65f),
        )) {
            val profileBlocks = listOf(
                OcrLineBlock(sc.primaryText, intArrayOf(257, 128, 416, 152), sc.primaryConf),
                OcrLineBlock("微信号：wxid_Pilot99Ab", intArrayOf(257, 170, 580, 189), 0.99f),
                OcrLineBlock("发消…", intArrayOf(380, 690, 560, 735), 0.57f),
            )
            val pixels = buildSyntheticTitleWithAccentIconPixelReader(widthPx = sc.w, heightPx = sc.h, darkMode = sc.dark, iconKind = sc.kind)
            var opens = 0
            var closes = 0
            var recycled = 0
            val exactProbes = mutableListOf<List<Int>>()
            val out = LocalScreenOcrCapture.recognizeWithDriver(
                widthPx = sc.w,
                heightPx = sc.h,
                pixelReader = pixels,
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
                        ): LocalScreenOcrCapture.SecondaryLineResult =
                            if (boundsNorm[1] == 690) LocalScreenOcrCapture.SecondaryLineResult("发消息", 0.99f)
                            else LocalScreenOcrCapture.SecondaryLineResult("林女士Q", 0.92f)

                        override fun recognizeLineExact(
                            widthPx: Int,
                            heightPx: Int,
                            pixelReader: (Int, Int) -> Int,
                            boundsNorm: IntArray,
                        ): LocalScreenOcrCapture.SecondaryLineResult {
                            assertEquals(0, recycled)
                            exactProbes.add(boundsNorm.toList())
                            val crop = PpOcrV4Codec.computeExpandedCropRect(boundsNorm, widthPx, heightPx, 0.0f)
                                ?: return LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
                            var sawAccent = false
                            var sawNeutral = false
                            for (py in crop[1] until crop[3]) {
                                for (px in crop[0] until crop[2]) {
                                    val c = pixelReader(px, py)
                                    val r = (c ushr 16) and 0xFF
                                    val g = (c ushr 8) and 0xFF
                                    val b = c and 0xFF
                                    val chroma = maxOf(r, g, b) - minOf(r, g, b)
                                    if (chroma >= 60) sawAccent = true
                                    if (chroma <= 20 && ((r + g + b) / 3).let { l -> if (sc.dark) l > 180 else l < 80 }) sawNeutral = true
                                }
                            }
                            if (sawAccent) return LocalScreenOcrCapture.SecondaryLineResult("林女士Q", 0.92f)
                            if (!sawNeutral) return LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
                            return LocalScreenOcrCapture.SecondaryLineResult("林女士", 0.999f)
                        }

                        override fun close() {
                            closes++
                        }
                    }
                },
                startRecognition = { _, onTerminal -> onTerminal(Result.success(profileBlocks)) {} },
            )
            assertEquals(1, opens)
            assertEquals(1, closes)
            assertEquals(1, recycled)
            assertTrue("expected non-empty tight title probes", exactProbes.isNotEmpty())
            assertEquals("must never consume duplicate exact probes", exactProbes.size, exactProbes.toSet().size)
            val resolved = WeChatChatBackfillVerifier.detectContactProfileFromOcr(out, "qa_primary")
            assertTrue("${resolved.errorCode}: ${resolved.reasonZh}", resolved.found)
            assertEquals("wxid_Pilot99Ab", resolved.wechatId)
            assertEquals("林女士", resolved.displayTitle)
        }

        // Negative 1: Low-confidence deferred recovery ("发消息" 0.55f < 0.70f) must NOT trigger profile ID/title recheck.
        val lowConfActionBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(255, 110, 408, 134), 0.99f),
            OcrLineBlock("地区：广东 深圳", intArrayOf(256, 191, 510, 209), 0.98f),
            OcrLineBlock("发消…", intArrayOf(380, 690, 560, 735), 0.57f),
        )
        val lowConfActionOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2400,
            pixelReader = buildSyntheticProfilePixelReader(widthPx = 1080, heightPx = 2400),
            recycleBitmap = {},
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray) =
                        LocalScreenOcrCapture.SecondaryLineResult("发消息", 0.55f)
                    override fun recognizeLineExact(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray): LocalScreenOcrCapture.SecondaryLineResult {
                        throw AssertionError("Low-confidence deferred action must NOT trigger profile exact probes")
                    }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(lowConfActionBlocks)) {} },
        )
        assertFalse(WeChatChatBackfillVerifier.detectContactProfileFromOcr(lowConfActionOut, "qa_primary").found)

        // Negative 2: Me-tab menu priority MUST win over deferred "发消息" recovery when Step B confirmed Me-tab menu.
        val w = 1080
        val h = 2376
        val mePriorityBands = listOf(
            (137..222) to (287..306),
            (137..222) to (362..381),
            (140..225) to (617..636),
            (140..225) to (692..711),
        )
        val meMenuLabels = mapOf(287 to "服务", 362 to "收藏", 617 to "表情", 692 to "设置")
        val mePriorityBlocks = listOf(
            OcrLineBlock("林女士Q", intArrayOf(257, 128, 416, 152), 0.99f),
            OcrLineBlock("微信号：wxid_me_prio", intArrayOf(250, 161, 539, 181), 0.56f),
            OcrLineBlock("服务", intArrayOf(137, 287, 223, 307), 0.92f),
            OcrLineBlock("杂项状态", intArrayOf(380, 690, 560, 735), 0.57f),
        )
        val mePriorityOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py ->
                val nx = (px * 1000) / w
                val ny = (py * 1000) / h
                when {
                    mePriorityBands.any { (rx, ry) -> nx in rx && ny in ry } -> 0xFF1A1A1A.toInt()
                    mePriorityBands.any { (_, ry) -> nx in 55..98 && ny in (ry.first - 2)..(ry.last + 2) } -> 0xFF2B7DE9.toInt()
                    px in 990..1010 && mePriorityBands.any { (_, ry) -> ny in ry } -> 0xFF909090.toInt()
                    else -> 0xFFFFFFFF.toInt()
                }
            },
            recycleBitmap = {},
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray) =
                        when (b[1]) {
                            161 -> LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_me_prio", 0.96f)
                            690 -> LocalScreenOcrCapture.SecondaryLineResult("发消息", 0.99f)
                            else -> null
                        }
                    override fun recognizeLineExact(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray): LocalScreenOcrCapture.SecondaryLineResult? {
                        assertTrue("Only Me menu bands may be probed, got=${b.contentToString()}", b[0] in 120..240 && b[1] >= 280)
                        val match = meMenuLabels.entries.minByOrNull { kotlin.math.abs(it.key - b[1]) }
                            ?.takeIf { kotlin.math.abs(it.key - b[1]) <= 8 } ?: return null
                        return LocalScreenOcrCapture.SecondaryLineResult(match.value, 0.95f)
                    }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(mePriorityBlocks)) {} },
        )
        assertEquals(4, WeChatChatBackfillVerifier.meMenuRows(mePriorityOut).size)
        assertDebugMenuStateOrReleaseHidden(mePriorityOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertEquals(WeChatChatBackfillVerifier.ProfileTitleRecheckState.NOT_ATTEMPTED, WeChatChatBackfillVerifier.resolveProfileTitleRecheckState(mePriorityOut))
        val mePriorityVerify = WeChatChatBackfillVerifier.verifyMeTabFromOcr(mePriorityOut, "wxid_me_prio")
        assertFalse(mePriorityVerify.ok)
        assertEquals("NOT_ME_TAB_SCREEN", mePriorityVerify.errorCode)

        // Negative 3: Must NOT re-run profile recheck or re-consume probes when Step B ALREADY ran profile recheck.
        val alreadyProfileWithDeferred = listOf(
            OcrLineBlock("林女士", intArrayOf(255, 110, 408, 134), 0.99f),
            OcrLineBlock("地区：广东 深圳", intArrayOf(256, 191, 510, 209), 0.98f),
            OcrLineBlock("音视频通话", intArrayOf(350, 760, 590, 800), 0.99f),
            OcrLineBlock("发消…", intArrayOf(380, 690, 560, 735), 0.57f),
        )
        val noDoubleProbeList = mutableListOf<List<Int>>()
        val noDoubleProbeOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2400,
            pixelReader = buildSyntheticProfilePixelReader(widthPx = 1080, heightPx = 2400),
            recycleBitmap = {},
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray) =
                        if (b[1] == 690) LocalScreenOcrCapture.SecondaryLineResult("发消息", 0.99f) else null
                    override fun recognizeLineExact(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray): LocalScreenOcrCapture.SecondaryLineResult {
                        noDoubleProbeList.add(b.toList())
                        return if (b[1] in 160..168 && b[3] in 180..188 && b[0] in 244..260 && b[2] in 580..596) {
                            LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_Pilot99Ab", 0.995f)
                        } else {
                            LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
                        }
                    }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(alreadyProfileWithDeferred)) {} },
        )
        assertTrue(WeChatChatBackfillVerifier.detectContactProfileFromOcr(noDoubleProbeOut, "qa_primary").found)
        assertEquals("must run each exact probe at most once", noDoubleProbeList.size, noDoubleProbeList.toSet().size)

        // Negative 4: Must NOT reopen MAX_SECOND_PASS_LINES budget when deferred lines exhaust remainingLines.
        val noise23 = (0 until 23).map { idx ->
            OcrLineBlock("杂项$idx", intArrayOf(640, 260 + idx * 20, 760, 278 + idx * 20), confidence = 0.52f)
        }
        val exhaustedBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(255, 110, 408, 134), 0.99f),
            OcrLineBlock("地区：广东 深圳", intArrayOf(256, 191, 510, 209), 0.98f),
        ) + noise23 + listOf(
            OcrLineBlock("发消…", intArrayOf(380, 690, 560, 735), 0.57f),
        )
        val totalCallsOnExhausted = AtomicInteger(0)
        val exhaustedOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2400,
            pixelReader = buildSyntheticProfilePixelReader(widthPx = 1080, heightPx = 2400),
            recycleBitmap = {},
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray): LocalScreenOcrCapture.SecondaryLineResult {
                        totalCallsOnExhausted.incrementAndGet()
                        return if (b[1] == 690) LocalScreenOcrCapture.SecondaryLineResult("发消息", 0.99f)
                        else LocalScreenOcrCapture.SecondaryLineResult("杂项", 0.90f)
                    }
                    override fun recognizeLineExact(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray): LocalScreenOcrCapture.SecondaryLineResult {
                        totalCallsOnExhausted.incrementAndGet()
                        throw AssertionError("Budget exhausted (24/24); must NOT reopen budget for profile probes")
                    }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(exhaustedBlocks)) {} },
        )
        assertEquals(PpOcrV4Codec.MAX_SECOND_PASS_LINES, totalCallsOnExhausted.get())
        assertEquals(WeChatChatBackfillVerifier.OcrSecondPassDiagState.LINE_BUDGET_CAP, WeChatChatBackfillVerifier.resolveSecondPassDiagState(exhaustedOut))
        assertFalse(WeChatChatBackfillVerifier.detectContactProfileFromOcr(exhaustedOut, "qa_primary").found)

        // Negative 4b: Partial remaining budget (21 lines used -> 3 left) bounds exact probes strictly within MAX_SECOND_PASS_LINES.
        val partialBudgetBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(255, 110, 408, 134), 0.99f),
            OcrLineBlock("地区：广东 深圳", intArrayOf(256, 191, 510, 209), 0.98f),
        ) + noise23.take(20) + listOf(
            OcrLineBlock("发消…", intArrayOf(380, 690, 560, 735), 0.57f),
        )
        val totalCallsPartial = AtomicInteger(0)
        val partialBudgetOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2400,
            pixelReader = buildSyntheticProfilePixelReader(widthPx = 1080, heightPx = 2400),
            recycleBitmap = {},
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray): LocalScreenOcrCapture.SecondaryLineResult {
                        totalCallsPartial.incrementAndGet()
                        return if (b[1] == 690) LocalScreenOcrCapture.SecondaryLineResult("发消息", 0.99f)
                        else LocalScreenOcrCapture.SecondaryLineResult("杂项", 0.90f)
                    }
                    override fun recognizeLineExact(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray): LocalScreenOcrCapture.SecondaryLineResult {
                        totalCallsPartial.incrementAndGet()
                        return LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_Pilot99Ab", 0.995f)
                    }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(partialBudgetBlocks)) {} },
        )
        assertTrue(
            "total verifier calls must never exceed MAX_SECOND_PASS_LINES, got=${totalCallsPartial.get()}",
            totalCallsPartial.get() <= PpOcrV4Codec.MAX_SECOND_PASS_LINES,
        )
        assertEquals(WeChatChatBackfillVerifier.OcrSecondPassDiagState.LINE_BUDGET_CAP, WeChatChatBackfillVerifier.resolveSecondPassDiagState(partialBudgetOut))
        assertFalse(WeChatChatBackfillVerifier.detectContactProfileFromOcr(partialBudgetOut, "qa_primary").found)

        // Negative 5: Timeout during post-Step-C profile recheck must NOT reuse timed-out frame; closes & recycles cleanly.
        val timeoutGate = CountDownLatch(1)
        val timeoutClosed = CountDownLatch(1)
        val timeoutRecycledLatch = CountDownLatch(1)
        val timeoutRecycled = java.util.concurrent.atomic.AtomicInteger(0)
        val timedOutInput = listOf(
            OcrLineBlock("林女士", intArrayOf(255, 110, 408, 134), 0.99f),
            OcrLineBlock("地区：广东 深圳", intArrayOf(256, 191, 510, 209), 0.98f),
            OcrLineBlock("发消…", intArrayOf(380, 690, 560, 735), 0.57f),
        )
        val timedOutResult = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2400,
            pixelReader = buildSyntheticProfilePixelReader(widthPx = 1080, heightPx = 2400),
            recycleBitmap = {
                timeoutRecycled.incrementAndGet()
                timeoutRecycledLatch.countDown()
            },
            secondPassTimeoutMs = 60L,
            secondPassInitTimeoutMs = 200L,
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray) =
                        if (b[1] == 690) LocalScreenOcrCapture.SecondaryLineResult("发消息", 0.99f) else null
                    override fun recognizeLineExact(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray): LocalScreenOcrCapture.SecondaryLineResult {
                        timeoutGate.await(2, TimeUnit.SECONDS)
                        return LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_Pilot99Ab", 0.995f)
                    }
                    override fun close() {
                        timeoutClosed.countDown()
                    }
                }
            },
            startRecognition = { _, done -> done(Result.success(timedOutInput)) {} },
        )
        timeoutGate.countDown()
        assertTrue(timeoutClosed.await(2, TimeUnit.SECONDS))
        assertTrue(timeoutRecycledLatch.await(2, TimeUnit.SECONDS))
        assertEquals(1, timeoutRecycled.get())
        assertEquals(WeChatChatBackfillVerifier.OcrSecondPassDiagState.TIMEOUT_INFERENCE, WeChatChatBackfillVerifier.resolveSecondPassDiagState(timedOutResult))
        assertTrue("timed-out frame must not leak recovered action or ID", timedOutResult.none { it.secondaryText.isNotEmpty() || it.recheckedProfileId.isNotEmpty() })
        assertFalse(WeChatChatBackfillVerifier.detectContactProfileFromOcr(timedOutResult, "qa_primary").found)

        // Negative 5b: Coroutine cancellation during post-Step-C profile recheck invokes cancel(), close(), and recycles bitmap.
        val cancelEntered = CountDownLatch(1)
        val cancelGate = CountDownLatch(1)
        val cancelClosed = CountDownLatch(1)
        val cancelRecycledLatch = CountDownLatch(1)
        val cancelSignaled = AtomicBoolean(false)
        val cancelRecycled = java.util.concurrent.atomic.AtomicInteger(0)
        val cancelJob = launch(Dispatchers.Default) {
            LocalScreenOcrCapture.recognizeWithDriver(
                widthPx = 1080,
                heightPx = 2400,
                pixelReader = buildSyntheticProfilePixelReader(widthPx = 1080, heightPx = 2400),
                recycleBitmap = {
                    cancelRecycled.incrementAndGet()
                    cancelRecycledLatch.countDown()
                },
                secondPassTimeoutMs = 2000L,
                secondPassInitTimeoutMs = 2000L,
                meRowReader = { emptyList() },
                secondPassFactory = {
                    object : LocalScreenOcrCapture.SecondaryLineVerifier {
                        override fun cancel() {
                            cancelSignaled.set(true)
                            cancelGate.countDown()
                        }
                        override fun recognizeLine(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray) =
                            if (b[1] == 690) LocalScreenOcrCapture.SecondaryLineResult("发消息", 0.99f) else null
                        override fun recognizeLineExact(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray): LocalScreenOcrCapture.SecondaryLineResult {
                            cancelEntered.countDown()
                            cancelGate.await(2, TimeUnit.SECONDS)
                            return LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
                        }
                        override fun close() {
                            cancelClosed.countDown()
                        }
                    }
                },
                startRecognition = { _, done -> done(Result.success(timedOutInput)) {} },
            )
        }
        assertTrue(cancelEntered.await(2, TimeUnit.SECONDS))
        cancelJob.cancel()
        cancelJob.join()
        assertTrue(cancelJob.isCancelled)
        assertTrue(cancelSignaled.get())
        assertTrue(cancelClosed.await(2, TimeUnit.SECONDS))
        assertTrue(cancelRecycledLatch.await(2, TimeUnit.SECONDS))
        assertEquals(1, cancelRecycled.get())

        // Negative 6: Privacy (meRowReader == null chat mode) & conflicting primary IDs must reject.
        val chatModeDeferredOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2400,
            pixelReader = buildSyntheticProfilePixelReader(widthPx = 1080, heightPx = 2400),
            recycleBitmap = {},
            meRowReader = null,
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray) =
                        if (b[1] == 690) LocalScreenOcrCapture.SecondaryLineResult("发消息", 0.99f) else null
                    override fun recognizeLineExact(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray): LocalScreenOcrCapture.SecondaryLineResult {
                        throw AssertionError("Chat mode (meRowReader=null) must NEVER run profile exact probes")
                    }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(timedOutInput)) {} },
        )
        assertTrue(chatModeDeferredOut.none { it.recheckedProfileId.isNotEmpty() })

        val conflictProfileBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(255, 110, 408, 134), 0.99f),
            OcrLineBlock("微信号：wxid_one", intArrayOf(256, 165, 583, 183), 0.95f),
            OcrLineBlock("微信号：wxid_two", intArrayOf(256, 191, 583, 209), 0.95f),
            OcrLineBlock("发消…", intArrayOf(380, 690, 560, 735), 0.57f),
        )
        val conflictOut = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2400,
            pixelReader = buildSyntheticProfilePixelReader(widthPx = 1080, heightPx = 2400),
            recycleBitmap = {},
            meRowReader = { emptyList() },
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray) =
                        if (b[1] == 690) LocalScreenOcrCapture.SecondaryLineResult("发消息", 0.99f) else null
                    override fun recognizeLineExact(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray): LocalScreenOcrCapture.SecondaryLineResult {
                        throw AssertionError("Conflicting IDs must NOT run profile ID exact probes")
                    }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(conflictProfileBlocks)) {} },
        )
        assertFalse(WeChatChatBackfillVerifier.detectContactProfileFromOcr(conflictOut, "qa_primary").found)
    }

    @Test
    fun meTabNonBubbleControlsAllowMenuRecheckWhileRealBubblesMarkersAndSamplingFailuresStillBlock() = runBlocking {
        val w = 1080
        val h = 2376
        val wxid = "wxid_oneplus_me9"
        val bgWhite = 0xFFFFFFFF.toInt()
        val inkDark = 0xFF1A1A1A.toInt()
        val iconBlue = 0xFF2B7DE9.toInt()
        val chevronGrey = 0xFF909090.toInt()
        val chatBubbleGreen = 0xFF95EC69.toInt()
        val standardMenuBands = listOf(
            (137..222) to (287..306),
            (137..222) to (362..381),
            (140..225) to (617..636),
            (140..225) to (692..711),
        )
        val menuLabelsByTop = mapOf(287 to "服务", 362 to "收藏", 617 to "表情", 692 to "设置")

        fun paintMeMenuPixel(px: Int, py: Int, bg: Int = bgWhite, ink: Int = inkDark): Int {
            val nx = (px * 1000) / w
            val ny = (py * 1000) / h
            for ((rx, ry) in standardMenuBands) {
                if (nx in rx && ny in ry) return ink
                if (nx in 55..98 && ny in (ry.first - 2)..(ry.last + 2)) return iconBlue
            }
            if (px in 990..1010 && standardMenuBands.any { (_, ry) -> ny in ry }) return chevronGrey
            return bg
        }

        fun labelForBand(b: IntArray): Pair<String, Float>? {
            val entry = menuLabelsByTop.entries.minByOrNull { kotlin.math.abs(it.key - b[1]) } ?: return null
            if (kotlin.math.abs(entry.key - b[1]) > 8) return null
            if (b[0] < 120 || b[2] > 260) return null
            return entry.value to 0.95f
        }

        fun row(t: String, x: Int, y: Int, r: Int, conf: Float = 0.96f) =
            OcrLineBlock(t, intArrayOf(x, y, r, y + 19), confidence = conf)

        fun buildScenarioBlocks(group: String, yy: Int): List<OcrLineBlock> {
            val raw = mutableListOf(
                row("微信号：$wxid", 252, 156, 667, 0.56f),
                row("服务", 137, 287, 222, 0.95f),
                row("收 藏", 137, 362, 222, 0.62f),
                row("微信", 89, 956, 158),
                row("通讯录", 329, 956, 412),
                row("发现", 591, 956, 660),
                row("我", 855, 956, 895),
            )
            val label = row("状态", if (group == "wide") 395 else 755, yy, 846)
            when (group) {
                "markerWeak" -> raw.add(row("其他", 160, 509, 360).copy(secondaryText = "聊天记录", secondaryConfidence = 0.21f))
                "markerStrong" -> raw.add(row("其他", 160, 509, 360).copy(secondaryText = "聊天记录", secondaryConfidence = 0.98f))
                "header" -> raw.add(row("聊天信息", 810, 128, 910))
                "send" -> raw.add(row("发送", 820, 918, 899))
                "conflict" -> raw.add(row("微信号：qa_other_id", 236, 183, 588))
                "spurious" -> raw.add(row("微信", 802, 713, 869))
                "lower" -> raw.add(row("附注", 764, 818, 899))
                "profile" -> raw.add(row("发消息", 428, 741, 603))
                "switch" -> {
                    raw.add(row("切换账号", 410, 530, 598))
                    raw.add(row("当前使用", 410, 565, 598))
                }
            }
            if (group == "bubble") {
                raw.add(label.copy(hasBubbleContainerProof = true, bubbleId = "g", bubbleBoundsNorm = intArrayOf(706, yy - 10, 882, yy + 32)))
            } else {
                raw.add(label)
            }
            return raw
        }

        fun paintScenario(group: String, yy: Int, withMenuPixels: Boolean, bg: Int = bgWhite, ink: Int = inkDark): (Int, Int) -> Int = { px, py ->
            val nx = (px * 1000) / w
            val ny = (py * 1000) / h
            when {
                group == "splitBg" && nx >= 950 -> 0xFFD0D8E0.toInt()
                group == "wide" && nx in 395..848 && ny in yy..yy + 18 && (nx % 4 == 0 || ny == yy + 9) -> ink
                group in setOf("adjacent", "conflict", "spurious", "lower", "combo") && nx in 708..748 && ny in yy - 2..yy + 21 -> iconBlue
                group == "top" && nx in 763..826 && ny in yy - 6..yy - 2 -> ink
                group == "badge" && (nx - 731) * (nx - 731) + 4 * (ny - yy - 9) * (ny - yy - 9) < 22 * 22 -> 0xFFE53528.toInt()
                group in setOf("divider", "combo") && ny in yy + 21..yy + 23 && nx >= 123 -> 0xFFCECECE.toInt()
                group == "side" && ny in yy - 8..yy + 21 && nx in 945..986 -> iconBlue
                group == "outer" && nx in 748..853 && ny in yy - 3..yy + 20 && nx % 3 == 0 -> ink
                group == "chip" && nx in 735..884 && ny in yy - 6..yy + 24 -> 0xFFEEEEEE.toInt()
                group == "red" && nx in 745..856 && ny in yy - 4..yy + 23 -> 0xFFE53528.toInt()
                group in setOf("arrows", "combo") && nx in 845..886 && ny in yy + 3..yy + 16 -> chevronGrey
                nx in 755..846 && ny in yy..yy + 18 && (nx % 7 == 0 || ny == yy + 10) -> ink
                nx in 720..886 && ny in yy - 15..yy + 34 && group in setOf("green", "bubble") -> chatBubbleGreen
                nx in 720..886 && ny in yy - 15..yy + 34 && group == "grey" -> 0xFFBABABA.toInt()
                withMenuPixels -> paintMeMenuPixel(px, py, bg = bg, ink = ink)
                else -> bg
            }
        }

        suspend fun runScenario(
            group: String,
            yy: Int,
            withMenuPixels: Boolean,
            forbidMenuProbe: Boolean = false,
            blocksOverride: List<OcrLineBlock>? = null,
            bg: Int = bgWhite,
            ink: Int = inkDark,
        ): List<OcrLineBlock> {
            val closed = CountDownLatch(1)
            val blocks = blocksOverride ?: buildScenarioBlocks(group, yy)
            val out = LocalScreenOcrCapture.recognizeWithDriver(
                widthPx = w,
                heightPx = h,
                pixelReader = paintScenario(group, yy, withMenuPixels, bg = bg, ink = ink),
                recycleBitmap = {},
                meRowReader = { listOf(row("微信号：$wxid", 10, 26, 880, 0.98f).copy(secondaryText = "微信号：$wxid", secondaryConfidence = 0.98f)) },
                secondPassFactory = {
                    object : LocalScreenOcrCapture.SecondaryLineVerifier {
                        override fun recognizeLine(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray) = null
                        override fun recognizeLineExact(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray): LocalScreenOcrCapture.SecondaryLineResult? {
                            if (forbidMenuProbe) {
                                throw AssertionError("Menu probe must not run for blocked group=$group y=$yy")
                            }
                            assertTrue("icon leaked into crop: ${b.contentToString()}", b[0] >= 125)
                            assertTrue("crop too wide: ${b.contentToString()}", b[2] <= 240)
                            return labelForBand(b)?.let { LocalScreenOcrCapture.SecondaryLineResult(it.first, it.second) }
                        }
                        override fun close() {
                            closed.countDown()
                        }
                    }
                },
                startRecognition = { _, done -> done(Result.success(blocks)) {} },
            )
            assertTrue(closed.await(2, TimeUnit.SECONDS))
            return out
        }

        // 1) Positive non-bubble Me controls across all 5 bands:
        //    - Flat blank background MUST enter recheck -> MISSING_CANDIDATES (NOT SKIPPED_NON_ME_CONTEXT) and STILL FAIL verifyMeTabFromOcr!
        //    - Menu-pixel background MUST HIT, never false-bubble, verifyMeTabFromOcr succeeds for own wxid, rejects wrong wxid!
        val nonBubbleGroups = listOf(
            "text", "adjacent", "wide", "top", "badge", "divider",
            "side", "outer", "arrows", "markerWeak", "lower", "spurious", "combo",
        )
        for (group in nonBubbleGroups) {
            for (yy in listOf(287, 362, 462, 617, 692)) {
                val flatOut = runScenario(group, yy, withMenuPixels = false)
                val expectedFlatState = if (group == "wide") {
                    WeChatChatBackfillVerifier.MeMenuRegionRecheckState.INVALID_POSITION
                } else {
                    WeChatChatBackfillVerifier.MeMenuRegionRecheckState.MISSING_CANDIDATES
                }
                assertDebugMenuStateOrReleaseHidden(flatOut, expectedFlatState)
                if (com.touchlink.android.BuildConfig.DEBUG) {
                    assertEquals(WeChatChatBackfillVerifier.MeNonMeContextSource.NONE, WeChatChatBackfillVerifier.resolveMenuNonMeContextSource(flatOut))
                }
                val flatRes = WeChatChatBackfillVerifier.verifyMeTabFromOcr(flatOut, wxid)
                assertFalse("Flat blank background without menu pixels must reject ($group/$yy)", flatRes.ok)
                assertEquals("OCR_LOW_CONFIDENCE", flatRes.errorCode)

                val menuOut = runScenario(group, yy, withMenuPixels = true)
                assertDebugMenuStateOrReleaseHidden(menuOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
                assertFalse("Non-bubble control must not get bubble proof ($group/$yy)", menuOut.any { it.hasBubbleContainerProof })
                assertEquals("Menu rows must reach 4 ($group/$yy)", 4, WeChatChatBackfillVerifier.meMenuRows(menuOut).size)
                val okRes = WeChatChatBackfillVerifier.verifyMeTabFromOcr(menuOut, wxid)
                assertTrue("Expected Me verification OK for $group/$yy, got ${okRes.errorCode}", okRes.ok)
                assertEquals(wxid, okRes.observedWechatId)
                assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(menuOut, "qa_unrelated_id").ok)
            }
        }

        // Dark mode combo check (adjacent icon + divider + chevron on dark full-width Me card)
        val darkComboOut = runScenario("combo", 362, withMenuPixels = true, bg = 0xFF202020.toInt(), ink = 0xFFEDEDED.toInt())
        assertDebugMenuStateOrReleaseHidden(darkComboOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertFalse(darkComboOut.any { it.hasBubbleContainerProof })
        assertTrue(WeChatChatBackfillVerifier.verifyMeTabFromOcr(darkComboOut, wxid).ok)

        // 2) Negative counter-guards and exact Debug-only SKIPPED_NON_ME_CONTEXT source classification:
        data class NonMeExpectation(
            val group: String,
            val expectedSource: WeChatChatBackfillVerifier.MeNonMeContextSource,
            val expectedErr: String,
            val blocksOverride: List<OcrLineBlock>? = null,
            val forbidProbe: Boolean = true,
            val withMenuPixels: Boolean = true,
        )
        val noLandmarkBlocks = listOf(
            row("微信号：$wxid", 252, 156, 667, 0.56f),
            row("收 藏", 137, 362, 222, 0.62f),
            row("状态", 755, 462, 846, 0.96f),
            row("微信", 89, 956, 158),
            row("通讯录", 329, 956, 412),
            row("发现", 591, 956, 660),
            row("我", 855, 956, 895),
        )
        val primaryMarkerBlocks = buildScenarioBlocks("text", 462) + row("聊天记录", 160, 509, 360, 0.96f)
        val nonMeCases = listOf(
            NonMeExpectation("green", WeChatChatBackfillVerifier.MeNonMeContextSource.RIGHT_SUSPECTED_BUBBLE, "NOT_ME_TAB_SCREEN"),
            NonMeExpectation("grey", WeChatChatBackfillVerifier.MeNonMeContextSource.RIGHT_SUSPECTED_BUBBLE, "NOT_ME_TAB_SCREEN"),
            NonMeExpectation("chip", WeChatChatBackfillVerifier.MeNonMeContextSource.RIGHT_SUSPECTED_BUBBLE, "NOT_ME_TAB_SCREEN"),
            NonMeExpectation("red", WeChatChatBackfillVerifier.MeNonMeContextSource.RIGHT_SUSPECTED_BUBBLE, "NOT_ME_TAB_SCREEN"),
            NonMeExpectation("bubble", WeChatChatBackfillVerifier.MeNonMeContextSource.REAL_BUBBLE, "NOT_ME_TAB_SCREEN"),
            NonMeExpectation("header", WeChatChatBackfillVerifier.MeNonMeContextSource.CHAT_CONTEXT, "NOT_ME_TAB_SCREEN"),
            NonMeExpectation("send", WeChatChatBackfillVerifier.MeNonMeContextSource.CHAT_CONTEXT, "NOT_ME_TAB_SCREEN"),
            NonMeExpectation("switch", WeChatChatBackfillVerifier.MeNonMeContextSource.CONTEXT_BLOCK, "IN_APP_ACCOUNT_SWITCH_UI", withMenuPixels = false),
            NonMeExpectation("markerStrong", WeChatChatBackfillVerifier.MeNonMeContextSource.SECONDARY_NON_ME_MARKER, "NOT_ME_TAB_SCREEN"),
            NonMeExpectation("primaryMarker", WeChatChatBackfillVerifier.MeNonMeContextSource.PRIMARY_NON_ME_MARKER, "NOT_ME_TAB_SCREEN", primaryMarkerBlocks),
            NonMeExpectation("noLandmarks", WeChatChatBackfillVerifier.MeNonMeContextSource.LANDMARKS_INSUFFICIENT, "NOT_ME_TAB_SCREEN", noLandmarkBlocks),
            NonMeExpectation("splitBg", WeChatChatBackfillVerifier.MeNonMeContextSource.RIGHT_CARD_SAMPLING_INSUFFICIENT, "OCR_LOW_CONFIDENCE", withMenuPixels = false),
        )
        for (c in nonMeCases) {
            val out = runScenario(c.group, 462, withMenuPixels = c.withMenuPixels, forbidMenuProbe = c.forbidProbe, blocksOverride = c.blocksOverride)
            assertDebugMenuStateOrReleaseHidden(out, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT)
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertEquals(
                    "Unexpected non_me_source for ${c.group}",
                    c.expectedSource,
                    WeChatChatBackfillVerifier.resolveMenuNonMeContextSource(out),
                )
                val diag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(out, c.expectedErr, wxid)
                assertTrue(diag, diag.contains("non_me_source=${c.expectedSource.name}"))
            } else {
                assertEquals(
                    WeChatChatBackfillVerifier.MeNonMeContextSource.NONE,
                    WeChatChatBackfillVerifier.resolveMenuNonMeContextSource(out),
                )
                val diag = WeChatChatBackfillVerifier.diagnoseMeTabFailure(out, c.expectedErr, wxid)
                assertFalse(diag, diag.contains("non_me_source="))
                assertFalse(diag, diag.contains("menu_recheck="))
            }
            val verify = WeChatChatBackfillVerifier.verifyMeTabFromOcr(out, wxid)
            assertFalse("${c.group} must reject", verify.ok)
            assertEquals("${c.group} errorCode", c.expectedErr, verify.errorCode)
        }

        // NO_PIXELS source check when pixel dimensions/reader unavailable
        val noPixelDecision = WeChatChatBackfillVerifier.classifyMeMenuRecheckSkipDecision(
            blocks = buildScenarioBlocks("text", 462),
            widthPx = 32,
            heightPx = 32,
            pixelReader = null,
        )!!
        assertEquals(WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT, noPixelDecision.state)
        assertEquals(WeChatChatBackfillVerifier.MeNonMeContextSource.NO_PIXELS, noPixelDecision.nonMeSource)

        // ID conflict with adjacent icon MUST route to SKIPPED_ID_CONFLICT (not SKIPPED_NON_ME_CONTEXT) and reject!
        val conflictOut = runScenario("conflict", 462, withMenuPixels = false, forbidMenuProbe = true)
        assertDebugMenuStateOrReleaseHidden(conflictOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_ID_CONFLICT)
        val conflictVerify = WeChatChatBackfillVerifier.verifyMeTabFromOcr(conflictOut, wxid)
        assertFalse(conflictVerify.ok)
        assertEquals("OCR_LOW_CONFIDENCE", conflictVerify.errorCode)

        val conflictMenuOut = runScenario("conflict", 462, withMenuPixels = true, forbidMenuProbe = true)
        assertDebugMenuStateOrReleaseHidden(conflictMenuOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_ID_CONFLICT)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(conflictMenuOut, wxid).ok)

        // Profile action MUST remain SKIPPED_PROFILE_CONTEXT and reject!
        val profileOut = runScenario("profile", 462, withMenuPixels = true, forbidMenuProbe = true)
        assertDebugMenuStateOrReleaseHidden(profileOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_PROFILE_CONTEXT)
        val profileVerify = WeChatChatBackfillVerifier.verifyMeTabFromOcr(profileOut, wxid)
        assertFalse(profileVerify.ok)
        assertEquals("NOT_ME_TAB_SCREEN", profileVerify.errorCode)

        // 3) Consistency: weak secondaryText matching PROFILE_ACTION_LANDMARKS or NON_CHAT_PAGE_MARKERS
        //    must NOT block recheckMeId when layout and crop are valid (while high-conf secondaryText MUST block).
        val idRow = row("微信号: $wxid", 252, 156, 667, 0.65f).copy(
            secondaryText = "微信号：$wxid",
            secondaryConfidence = 0.99f,
        )
        val completeMePage = listOf(
            idRow,
            row("服务", 137, 287, 222, 0.95f),
            row("收藏", 137, 362, 222, 0.95f),
            row("表情", 140, 617, 225, 0.95f),
            row("设置", 140, 692, 225, 0.95f),
            row("微信", 89, 956, 158),
            row("通讯录", 329, 956, 412),
            row("发现", 591, 956, 660),
            row("我", 855, 956, 895),
        )
        val weakProfileMarkerPage = completeMePage + row("状态", 755, 462, 846, 0.55f)
            .copy(secondaryText = "发消息", secondaryConfidence = 0.42f)
        val recheckedWeak = WeChatChatBackfillVerifier.recheckMeId(weakProfileMarkerPage) { listOf(idRow) }
        assertTrue(WeChatChatBackfillVerifier.verifyMeTabFromOcr(recheckedWeak, wxid).ok)

        val strongNonMeMarkerPage = completeMePage + row("状态", 755, 462, 846, 0.55f)
            .copy(secondaryText = "聊天记录", secondaryConfidence = 0.95f)
        val recheckedStrong = WeChatChatBackfillVerifier.recheckMeId(strongNonMeMarkerPage) {
            throw AssertionError("High-confidence NON_CHAT_PAGE_MARKERS must block recheckMeId")
        }
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(recheckedStrong, wxid).ok)

        // 4) Embedded 1:1 multi-tone photo/video cover thumbnail (e.g. Channels/Moments preview with caption text)
        //    on a full-width Me-tab menu row MUST allow bounded menu recheck and NOT get bubble container proof,
        //    whereas a 1-char square flat-solid chat bubble, blank canvas without menu pixels, or wide banner MUST reject.
        fun buildThumbnailRowPixels(
            withMenuRowPixels: Boolean,
            flatSolidBubbleFill: Int? = null,
            whiteFramedPoster: Boolean = false,
            whiteCaptionStrip: Boolean = false,
            longMenuStrokeAt250: Boolean = false,
            whiteFramedFlatFill: Int? = null,
            whiteFramedFlatCaptionRangeY: IntRange = 557..563,
            thumbLeftNorm: Int = 785,
            thumbRightNorm: Int = 875,
            rowBg: Int = 0xFFFFFFFF.toInt(),
            rowInk: Int = 0xFF1A1A1A.toInt(),
        ): (Int, Int) -> Int {
            val w = 1080
            val h = 2376
            val menuBands = listOf(
                (137..222) to (287..306),
                (137..222) to (362..381),
                (140..225) to (548..567),
                (140..225) to (617..636),
                (140..225) to (692..711),
            )
            return { px, py ->
                val nx = (px * 1000) / w
                val ny = (py * 1000) / h
                var color = rowBg
                if (withMenuRowPixels) {
                    for ((rx, ry) in menuBands) {
                        if (nx in rx && ny in ry) color = rowInk
                        if (nx in 58..96 && ny in (ry.first - 2)..(ry.last + 2)) color = 0xFFFA9D3B.toInt()
                    }
                    if (nx in 934..952 && menuBands.any { (_, ry) -> ny in (ry.first + 5)..(ry.last - 5) }) {
                        color = 0xFF909090.toInt()
                    }
                    if (longMenuStrokeAt250 && nx in 240..260 && ny == 551) {
                        color = 0xFF5A5A5A.toInt()
                    }
                    if (whiteCaptionStrip && nx in 560..768 && ny in 551..564) {
                        color = 0xFF888888.toInt()
                    }
                }
                if (nx in thumbLeftNorm..thumbRightNorm && ny in 538..578) {
                    val onThinBorder = nx <= thumbLeftNorm + 1 || nx >= thumbRightNorm - 1 || ny <= 539 || ny >= 577
                    if (whiteFramedFlatFill != null) {
                        color = when {
                            onThinBorder -> 0xFFD6D6D6.toInt()
                            nx in (thumbLeftNorm + 6)..(thumbRightNorm - 6) && ny in 542..576 -> {
                                if (nx in (thumbLeftNorm + 24)..(thumbRightNorm - 24) && ny in whiteFramedFlatCaptionRangeY) rowInk else whiteFramedFlatFill
                            }
                            else -> rowBg
                        }
                    } else if (whiteCaptionStrip) {
                        // Upper multi-tone photo + lower rowBg-colored white caption strip with inter-glyph whitespace
                        // and thin dark frame around caption (so ring (2,2) triggers SUSPECTED_BUBBLE unless expanded).
                        color = when {
                            onThinBorder -> 0xFF3A3A3A.toInt()
                            ny <= 557 && nx < (thumbLeftNorm + thumbRightNorm) / 2 -> 0xFF2E6BC6.toInt()
                            ny <= 557 -> 0xFFE68A2E.toInt()
                            ny in 563..575 && (nx in 796..799 || nx in 861..864 || ny == 563 || ny == 575) -> 0xFF3A3A3A.toInt()
                            ny in 566..572 && (nx in 805..819 || nx in 838..852) -> rowInk
                            else -> rowBg
                        }
                    } else if (whiteFramedPoster) {
                        // White-framed grayscale/dark-card poster cover with bottom-aligned caption band
                        color = when {
                            onThinBorder -> 0xFFD6D6D6.toInt()
                            nx < thumbLeftNorm + 5 || nx > thumbRightNorm - 5 || ny < 541 -> rowBg
                            ny in 541..552 && nx < (thumbLeftNorm + thumbRightNorm) / 2 -> 0xFF5A5A5A.toInt()
                            ny in 541..552 -> 0xFF9E9E9E.toInt()
                            else -> 0xFF222222.toInt()
                        }
                    } else if (flatSolidBubbleFill != null) {
                        color = if (nx in (thumbLeftNorm + 22)..(thumbRightNorm - 22) && ny in 550..566) {
                            rowInk
                        } else {
                            flatSolidBubbleFill
                        }
                    } else {
                        // Multi-tone photographic/poster cover thumbnail: upper photo + lower caption overlay around text
                        color = when {
                            ny < 550 && nx < (thumbLeftNorm + thumbRightNorm) / 2 -> 0xFF2E6BC6.toInt()
                            ny < 550 -> 0xFFE68A2E.toInt()
                            else -> 0xFF2A2438.toInt()
                        }
                    }
                }
                color
            }
        }
        suspend fun runMeThumbnailDriver(
            extraBlocks: List<OcrLineBlock>,
            pixelFn: (Int, Int) -> Int,
            forbidMenuProbe: Boolean = false,
        ): List<OcrLineBlock> {
            val startBlocks = listOf(
                row("微信号：$wxid", 252, 156, 667, 0.56f),
                row("服务", 137, 287, 222, 0.95f),
                row("收 藏", 137, 362, 222, 0.62f),
                row("朋友赞过", 560, 549, 695, 0.91f),
                row("微信", 89, 956, 158),
                row("通讯录", 329, 956, 412),
                row("发现", 591, 956, 660),
                row("我", 855, 956, 895),
            ) + extraBlocks
            return LocalScreenOcrCapture.recognizeWithDriver(
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = pixelFn,
                recycleBitmap = {},
                meRowReader = {
                    listOf(
                        row("微信号：$wxid", 10, 26, 880, 0.98f)
                            .copy(secondaryText = "微信号：$wxid", secondaryConfidence = 0.98f),
                    )
                },
                secondPassFactory = {
                    object : LocalScreenOcrCapture.SecondaryLineVerifier {
                        override fun recognizeLine(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray): LocalScreenOcrCapture.SecondaryLineResult? =
                            if (b[1] in 150..190) LocalScreenOcrCapture.SecondaryLineResult("微信号：$wxid", 0.97f) else null

                        override fun recognizeLineExact(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray): LocalScreenOcrCapture.SecondaryLineResult? {
                            if (forbidMenuProbe) {
                                throw AssertionError("Menu probe must not run on non-Me / bubble counterexample")
                            }
                            val hit = menuLabelsByTop.entries.minByOrNull { kotlin.math.abs(it.key - b[1]) } ?: return null
                            if (kotlin.math.abs(hit.key - b[1]) > 10) return null
                            return LocalScreenOcrCapture.SecondaryLineResult(hit.value, 0.96f)
                        }

                        override fun close() {}
                    }
                },
                startRecognition = { _, done -> done(Result.success(startBlocks)) {} },
            )
        }

        // Positive: light & dark full-width Me-tab rows with embedded multi-tone square cover thumbnail text
        for ((cardBg, cardInk) in listOf(0xFFFFFFFF.toInt() to 0xFF1A1A1A.toInt(), 0xFF202020.toInt() to 0xFFEDEDED.toInt())) {
            val thumbOkOut = runMeThumbnailDriver(
                extraBlocks = listOf(row("封面热词", 792, 554, 868, 0.89f)),
                pixelFn = buildThumbnailRowPixels(withMenuRowPixels = true, rowBg = cardBg, rowInk = cardInk),
            )
            assertDebugMenuStateOrReleaseHidden(thumbOkOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
            assertFalse(thumbOkOut.any { it.hasBubbleContainerProof })
            val thumbVerify = WeChatChatBackfillVerifier.verifyMeTabFromOcr(thumbOkOut, wxid)
            assertTrue("Expected embedded Me-row media thumbnail to pass, got ${thumbVerify.errorCode}", thumbVerify.ok)
            assertEquals(wxid, thumbVerify.observedWechatId)
            assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(thumbOkOut, "qa_other_id").ok)
        }

        // Positive 2: white-framed grayscale/dark-card poster thumbnail with bottom-edge caption below chevron midpoint
        val bottomCaptionPosterOut = runMeThumbnailDriver(
            extraBlocks = listOf(OcrLineBlock("视频热词", intArrayOf(796, 564, 864, 573), confidence = 0.89f)),
            pixelFn = buildThumbnailRowPixels(withMenuRowPixels = true, whiteFramedPoster = true),
        )
        assertDebugMenuStateOrReleaseHidden(bottomCaptionPosterOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertFalse(bottomCaptionPosterOut.any { it.hasBubbleContainerProof })
        val posterVerify = WeChatChatBackfillVerifier.verifyMeTabFromOcr(bottomCaptionPosterOut, wxid)
        assertTrue("Expected white-framed bottom-caption poster thumbnail to pass, got ${posterVerify.errorCode}", posterVerify.ok)
        assertEquals(wxid, posterVerify.observedWechatId)

        // Positive 3: thumbnail whose caption sits on a rowBg-colored white strip with inter-glyph whitespace
        val whiteCaptionStripOut = runMeThumbnailDriver(
            extraBlocks = listOf(OcrLineBlock("热 词", intArrayOf(800, 565, 860, 573), confidence = 0.90f)),
            pixelFn = buildThumbnailRowPixels(withMenuRowPixels = true, whiteCaptionStrip = true),
        )
        assertDebugMenuStateOrReleaseHidden(whiteCaptionStripOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertFalse(whiteCaptionStripOut.any { it.hasBubbleContainerProof })
        val whiteStripVerify = WeChatChatBackfillVerifier.verifyMeTabFromOcr(whiteCaptionStripOut, wxid)
        assertTrue("Expected white-caption-strip thumbnail to pass, got ${whiteStripVerify.errorCode}", whiteStripVerify.ok)
        assertEquals(wxid, whiteStripVerify.observedWechatId)

        // Positive 4: dark/grayscale poster beside a longer menu label stroke at x=240..260, y=551 (not a continuous divider)
        val longLabelPosterOut = runMeThumbnailDriver(
            extraBlocks = listOf(OcrLineBlock("视频热词", intArrayOf(796, 564, 864, 573), confidence = 0.89f)),
            pixelFn = buildThumbnailRowPixels(withMenuRowPixels = true, whiteFramedPoster = true, longMenuStrokeAt250 = true),
        )
        assertDebugMenuStateOrReleaseHidden(longLabelPosterOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertTrue(WeChatChatBackfillVerifier.verifyMeTabFromOcr(longLabelPosterOut, wxid).ok)

        // Counterexample A: compact 1:1 square FLAT-SOLID green chat bubble on a Me-tab row MUST still reject!
        val squareFlatBubbleOut = runMeThumbnailDriver(
            extraBlocks = listOf(row("好", 798, 554, 862, 0.93f)),
            pixelFn = buildThumbnailRowPixels(withMenuRowPixels = true, flatSolidBubbleFill = 0xFF95EC69.toInt()),
            forbidMenuProbe = true,
        )
        assertDebugMenuStateOrReleaseHidden(squareFlatBubbleOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT)
        if (com.touchlink.android.BuildConfig.DEBUG) {
            assertEquals(
                WeChatChatBackfillVerifier.MeNonMeContextSource.RIGHT_SUSPECTED_BUBBLE,
                WeChatChatBackfillVerifier.resolveMenuNonMeContextSource(squareFlatBubbleOut),
            )
        }
        val flatBubbleVerify = WeChatChatBackfillVerifier.verifyMeTabFromOcr(squareFlatBubbleOut, wxid)
        assertFalse(flatBubbleVerify.ok)
        assertEquals("NOT_ME_TAB_SCREEN", flatBubbleVerify.errorCode)

        // Counterexample B: blank white canvas without Me-tab row icon/title/chevron pixels MUST reject!
        val blankCanvasThumbOut = runMeThumbnailDriver(
            extraBlocks = listOf(row("封面热词", 792, 554, 868, 0.89f)),
            pixelFn = buildThumbnailRowPixels(withMenuRowPixels = false),
            forbidMenuProbe = true,
        )
        assertDebugMenuStateOrReleaseHidden(blankCanvasThumbOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(blankCanvasThumbOut, wxid).ok)

        // Counterexample C: wide non-square multi-tone banner (>144px wide) MUST reject!
        val wideBannerOut = runMeThumbnailDriver(
            extraBlocks = listOf(row("宽幅推广横条", 705, 554, 885, 0.91f)),
            pixelFn = buildThumbnailRowPixels(withMenuRowPixels = true, thumbLeftNorm = 690, thumbRightNorm = 895),
            forbidMenuProbe = true,
        )
        assertDebugMenuStateOrReleaseHidden(wideBannerOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(wideBannerOut, wxid).ok)

        // Counterexample D: thin-bordered white-framed flat-solid green fill MUST still reject (both compact and large caption)!
        for ((capBounds, capRangeY) in listOf(intArrayOf(802, 555, 858, 565) to (557..563), intArrayOf(802, 549, 858, 571) to (550..570))) {
            val whiteFramedFlatOut = runMeThumbnailDriver(
                extraBlocks = listOf(OcrLineBlock("好", capBounds, confidence = 0.92f)),
                pixelFn = buildThumbnailRowPixels(
                    withMenuRowPixels = true,
                    whiteFramedFlatFill = 0xFF95EC69.toInt(),
                    whiteFramedFlatCaptionRangeY = capRangeY,
                ),
                forbidMenuProbe = true,
            )
            assertDebugMenuStateOrReleaseHidden(whiteFramedFlatOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT)
            assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(whiteFramedFlatOut, wxid).ok)
        }

        // Positive 5: Two-line stacked right-side summary (x2 >= 720, RIGHT_SELF) sandwiched between a left friend
        // avatar icon (nx=522..552) and a right square video cover thumbnail (nx=780..872) + unread red dot,
        // with tight ML Kit glyph-clipping boxes on both summary lines.
        val baseThumbRowPixels = buildThumbnailRowPixels(withMenuRowPixels = true)
        val twoLineSummaryPixels: (Int, Int) -> Int = { px, py ->
            val nx = (px * 1000) / w
            val ny = (py * 1000) / h
            when {
                // Small friend avatar to the left of the 2-line summary
                nx in 522..552 && ny in 542..569 -> if ((nx + ny) % 2 == 0) 0xFF6B6B6B.toInt() else 0xFF4F78A8.toInt()
                // Red unread notification dot near top-right of thumbnail
                nx in 868..882 && ny in 534..543 -> 0xFFFA5151.toInt()
                // Sparse gray summary text strokes on line 1 (ny=543..554) and line 2 (ny=558..569) extending past tight OCR boxes
                nx in 556..776 && ny in 543..554 && (px % 4 == 0 || (py % 5 == 0 && px % 3 != 0)) -> 0xFF7A7A7A.toInt()
                nx in 556..776 && ny in 558..569 && (px % 4 == 1 || (py % 5 == 2 && px % 3 != 1)) -> 0xFF7A7A7A.toInt()
                else -> baseThumbRowPixels(px, py)
            }
        }
        val twoLineSummaryOut = runMeThumbnailDriver(
            extraBlocks = listOf(
                OcrLineBlock("好友动态第一行", intArrayOf(558, 545, 774, 553), confidence = 0.88f),
                OcrLineBlock("好友赞过视频", intArrayOf(558, 559, 774, 568), confidence = 0.87f),
                OcrLineBlock("封面热词", intArrayOf(792, 554, 868, 571), confidence = 0.89f),
            ),
            pixelFn = twoLineSummaryPixels,
        )
        assertDebugMenuStateOrReleaseHidden(twoLineSummaryOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertFalse(twoLineSummaryOut.any { it.hasBubbleContainerProof })
        val twoLineVerify = WeChatChatBackfillVerifier.verifyMeTabFromOcr(twoLineSummaryOut, wxid)
        assertTrue("Expected 2-line right summary beside avatar & thumbnail to pass, got ${twoLineVerify.errorCode}", twoLineVerify.ok)
        assertEquals(wxid, twoLineVerify.observedWechatId)

        // Counterexample E: 1px thin hollow/outlined pill border drawn on white rowBgRgb around right-side text MUST reject!
        val hollowPillPixels: (Int, Int) -> Int = { px, py ->
            val nx = (px * 1000) / w
            val ny = (py * 1000) / h
            val boxLx = (552 * w) / 1000
            val boxRx = (778 * w) / 1000
            val boxTy = (543 * h) / 1000
            val boxBy = (570 * h) / 1000
            when {
                (py == boxTy || py == boxBy) && px in boxLx..boxRx -> 0xFF9E9E9E.toInt()
                (px == boxLx || px == boxRx) && py in boxTy..boxBy -> 0xFF9E9E9E.toInt()
                nx in 564..766 && ny in 549..564 && px % 5 == 0 -> 0xFF4A4A4A.toInt()
                else -> baseThumbRowPixels(px, py)
            }
        }
        val hollowPillOut = runMeThumbnailDriver(
            extraBlocks = listOf(OcrLineBlock("边框胶囊标签", intArrayOf(560, 547, 770, 566), confidence = 0.91f)),
            pixelFn = hollowPillPixels,
            forbidMenuProbe = true,
        )
        assertDebugMenuStateOrReleaseHidden(hollowPillOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT)
        if (com.touchlink.android.BuildConfig.DEBUG) {
            assertEquals(
                WeChatChatBackfillVerifier.MeNonMeContextSource.RIGHT_SUSPECTED_BUBBLE,
                WeChatChatBackfillVerifier.resolveMenuNonMeContextSource(hollowPillOut),
            )
        }
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(hollowPillOut, wxid).ok)

        // Positive 6: 16:9 letterboxed landscape video cover (ny=546..570 -> ~100x57px, aspect ~1.75) inside the
        // square Channels thumbnail slot with a tight 4-norm-unit micro-caption (y2 - y1 = 4 < 6), top-right red dot,
        // left friend avatar matching cover dark tone (rgbDist <= 12, testing LocalScreenOcrCapture bubble sampler!),
        // dense 2-line Chinese text strokes with realistic inter-character kerning gaps, and merged composite variant.
        val landscape16x9Pixels: (Int, Int) -> Int = { px, py ->
            val nx = (px * 1000) / w
            val ny = (py * 1000) / h
            val inKerningGap = (px / 22) % 3 == 2 && (px % 22) in 0..3
            when {
                nx in 522..552 && ny in 542..569 -> 0xFF282636.toInt()
                nx in 874..888 && ny in 540..548 -> 0xFFFA5151.toInt()
                nx in 556..772 && ny in 543..553 && !inKerningGap && ((ny in setOf(545, 550) && px % 6 != 0) || px % 4 == 0) -> 0xFF7A7A7A.toInt()
                nx in 556..772 && ny in 558..568 && !inKerningGap && ((ny in setOf(560, 565) && px % 6 != 2) || px % 4 == 1) -> 0xFF7A7A7A.toInt()
                nx in 780..872 && (ny in 538..545 || ny in 571..578) -> 0xFFFFFFFF.toInt()
                nx in 780..872 && ny in 546..570 -> when {
                    ny < 558 && nx < 826 -> 0xFF2E6BC6.toInt()
                    ny < 558 -> 0xFFE68A2E.toInt()
                    else -> 0xFF2A2438.toInt()
                }
                else -> baseThumbRowPixels(px, py)
            }
        }
        for (extra in listOf(
            listOf(
                OcrLineBlock("动态首行密排文字", intArrayOf(558, 544, 770, 552), confidence = 0.88f),
                OcrLineBlock("动态次行密排文字", intArrayOf(558, 559, 770, 567), confidence = 0.87f),
                OcrLineBlock("微字封面", intArrayOf(794, 561, 862, 565), confidence = 0.89f),
            ),
            listOf(
                OcrLineBlock("合并摘要与微字封面", intArrayOf(558, 559, 862, 566), confidence = 0.86f),
            ),
        )) {
            val landscapeOkOut = runMeThumbnailDriver(extraBlocks = extra, pixelFn = landscape16x9Pixels)
            assertDebugMenuStateOrReleaseHidden(landscapeOkOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
            assertFalse(landscapeOkOut.any { it.hasBubbleContainerProof })
            assertTrue(WeChatChatBackfillVerifier.verifyMeTabFromOcr(landscapeOkOut, wxid).ok)
        }

        // Positive 7: Standalone right-side text with 1-2px clipped left/right vertical glyph stems (e.g. "[直播中]")
        // situated between real 1px full-width WeChat hairline menu dividers within 30px of tyPx/byPx MUST pass!
        val divTopPy = (534 * h) / 1000
        val divBotPy = (578 * h) / 1000
        val clippedGlyphsWithHairlineDividersPixels: (Int, Int) -> Int = { px, py ->
            val nx = (px * 1000) / w
            val ny = (py * 1000) / h
            val clipLx = (700 * w) / 1000
            val clipRx = (852 * w) / 1000
            val clipTy = (548 * h) / 1000
            val clipBy = (564 * h) / 1000
            val inKerning = (px / 22) % 3 == 2 && (px % 22) in 0..3
            when {
                (py == divTopPy || py == divBotPy) && nx in 140..999 -> 0xFFE5E5E5.toInt()
                py in clipTy..clipBy && (px in (clipLx - 2)..(clipLx - 1) || px in (clipRx + 1)..(clipRx + 2)) -> 0xFF7A7A7A.toInt()
                px in clipLx..clipRx && py in clipTy..clipBy && !inKerning && px % 4 == 0 -> 0xFF7A7A7A.toInt()
                else -> buildThumbnailRowPixels(withMenuRowPixels = true, thumbLeftNorm = 999, thumbRightNorm = 998)(px, py)
            }
        }
        val clippedGlyphsOut = runMeThumbnailDriver(
            extraBlocks = listOf(OcrLineBlock("[直播动态]", intArrayOf(700, 548, 852, 564), confidence = 0.89f)),
            pixelFn = clippedGlyphsWithHairlineDividersPixels,
        )
        assertDebugMenuStateOrReleaseHidden(clippedGlyphsOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
        assertFalse(clippedGlyphsOut.any { it.hasBubbleContainerProof })
        assertTrue(WeChatChatBackfillVerifier.verifyMeTabFromOcr(clippedGlyphsOut, wxid).ok)

        // Positive 8: 1px #E5E5E5-framed white-background friend avatar beside 2-line summary, plus short 2-3 char
        // summary [695..770] or left-aligned micro-caption [786..806] merged into composite Me-row block MUST pass!
        val whiteAvatarFramedPixels: (Int, Int) -> Int = { px, py ->
            val nx = (px * 1000) / w
            val ny = (py * 1000) / h
            val avLx = (522 * w) / 1000
            val avRx = (552 * w) / 1000
            val avTy = (542 * h) / 1000
            val avBy = (569 * h) / 1000
            when {
                px in avLx..avRx && py in avTy..avBy -> when {
                    px == avLx || px == avRx || py == avTy || py == avBy -> 0xFFE5E5E5.toInt()
                    nx in 531..543 && ny in 550..561 -> 0xFF3A7AFE.toInt()
                    else -> 0xFFFFFFFF.toInt()
                }
                else -> landscape16x9Pixels(px, py)
            }
        }
        for (extra in listOf(
            listOf(
                OcrLineBlock("白底头像首行", intArrayOf(558, 544, 770, 552), confidence = 0.88f),
                OcrLineBlock("白底头像次行", intArrayOf(558, 559, 770, 567), confidence = 0.87f),
                OcrLineBlock("微字封面", intArrayOf(794, 561, 862, 565), confidence = 0.89f),
            ),
            listOf(OcrLineBlock("新动态微字", intArrayOf(695, 559, 862, 566), confidence = 0.86f)),
            listOf(OcrLineBlock("长摘要左微字", intArrayOf(558, 559, 806, 566), confidence = 0.86f)),
        )) {
            val whiteAvatarOkOut = runMeThumbnailDriver(extraBlocks = extra, pixelFn = whiteAvatarFramedPixels)
            assertDebugMenuStateOrReleaseHidden(whiteAvatarOkOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.HIT)
            assertFalse(whiteAvatarOkOut.any { it.hasBubbleContainerProof })
            assertTrue(WeChatChatBackfillVerifier.verifyMeTabFromOcr(whiteAvatarOkOut, wxid).ok)
        }

        // Counterexample E2: 1px semicircle-capped hollow capsule with tight 3px inner white padding MUST still reject!
        val tightHollowCapsulePixels: (Int, Int) -> Int = { px, py ->
            val r = 19
            val cyCap = 1325
            val leftCx = 613 + r
            val rightCx = 831 - r
            val onStraightBorder = (py == cyCap - r || py == cyCap + r) && px in leftCx..rightCx
            val dxL = leftCx - px
            val dxR = px - rightCx
            val dy = py - cyCap
            val onLeftCap = px < leftCx && kotlin.math.abs(dxL * dxL + dy * dy - r * r) <= r
            val onRightCap = px > rightCx && kotlin.math.abs(dxR * dxR + dy * dy - r * r) <= r
            when {
                onStraightBorder || onLeftCap || onRightCap -> 0xFF9E9E9E.toInt()
                px in (leftCx - 4)..(rightCx + 4) && py in (cyCap - r + 4)..(cyCap + r - 4) &&
                    ((py in setOf(cyCap - r + 4, cyCap + r - 4) && px % 6 != 0) || px % 4 == 0) -> 0xFF4A4A4A.toInt()
                else -> baseThumbRowPixels(px, py)
            }
        }
        val tightHollowCapsuleOut = runMeThumbnailDriver(
            extraBlocks = listOf(OcrLineBlock("紧凑圆角空心胶囊", intArrayOf(568, 552, 770, 564), confidence = 0.91f)),
            pixelFn = tightHollowCapsulePixels,
            forbidMenuProbe = true,
        )
        assertDebugMenuStateOrReleaseHidden(tightHollowCapsuleOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(tightHollowCapsuleOut, wxid).ok)

        // Counterexample E3: 1px-bordered 308px wide composite card wrapping [text + gap + 16:9 thumbnail] MUST reject!
        val borderedCompositeCardPixels: (Int, Int) -> Int = { px, py ->
            val cardLx = (600 * w) / 1000
            val cardRx = (885 * w) / 1000
            val cardTy = (546 * h) / 1000
            val cardBy = (570 * h) / 1000
            when {
                (py == cardTy || py == cardBy) && px in cardLx..cardRx -> 0xFF9E9E9E.toInt()
                (px == cardLx || px == cardRx) && py in cardTy..cardBy -> 0xFF9E9E9E.toInt()
                else -> landscape16x9Pixels(px, py)
            }
        }
        val borderedCompositeOut = runMeThumbnailDriver(
            extraBlocks = listOf(OcrLineBlock("外框复合卡片", intArrayOf(604, 548, 881, 568), confidence = 0.88f)),
            pixelFn = borderedCompositeCardPixels,
            forbidMenuProbe = true,
        )
        assertDebugMenuStateOrReleaseHidden(borderedCompositeOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(borderedCompositeOut, wxid).ok)

        // Counterexample E4: 2-line tall narrow semicircle-capped hollow capsule (R_outer=39, R_inner=35) MUST reject!
        val tallTwoLineCapsulePixels: (Int, Int) -> Int = { px, py ->
            val rOut = 39
            val rIn = 35
            val cyCap = 1320
            val leftCx = 799
            val rightCx = 800
            val dx = when {
                px < leftCx -> leftCx - px
                px > rightCx -> px - rightCx
                else -> 0
            }
            val dy = py - cyCap
            val distSq = dx * dx + dy * dy
            val onBorder = distSq in (rIn * rIn)..(rOut * rOut)
            val inKerning = (px / 18) % 3 == 2 && (px % 18) in 0..2
            when {
                onBorder -> 0xFF9E9E9E.toInt()
                px in 771..828 && py in 1293..1313 && !inKerning && px % 3 == 0 -> 0xFF4A4A4A.toInt()
                px in 771..828 && py in 1327..1347 && !inKerning && px % 3 == 1 -> 0xFF4A4A4A.toInt()
                else -> baseThumbRowPixels(px, py)
            }
        }
        val tallTwoLineCapsuleOut = runMeThumbnailDriver(
            extraBlocks = listOf(
                OcrLineBlock("双行顶", intArrayOf(714, 544, 767, 553), confidence = 0.90f),
                OcrLineBlock("双行底", intArrayOf(714, 559, 767, 568), confidence = 0.90f),
            ),
            pixelFn = tallTwoLineCapsulePixels,
            forbidMenuProbe = true,
        )
        assertDebugMenuStateOrReleaseHidden(tallTwoLineCapsuleOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(tallTwoLineCapsuleOut, wxid).ok)

        // Counterexample F: 16:9 compact (100x57px, aspect ~1.75) flat-solid green/red pill with 4-norm-unit micro-caption MUST reject!
        val flatLandscapePillPixels: (Int, Int) -> Int = { px, py ->
            val nx = (px * 1000) / w
            val ny = (py * 1000) / h
            when {
                nx in 780..872 && (ny in 538..545 || ny in 571..578) -> 0xFFFFFFFF.toInt()
                nx in 780..872 && ny in 546..570 -> if (nx in 800..852 && ny in 556..562) 0xFF1A1A1A.toInt() else 0xFF95EC69.toInt()
                else -> baseThumbRowPixels(px, py)
            }
        }
        val flatLandscapePillOut = runMeThumbnailDriver(
            extraBlocks = listOf(OcrLineBlock("好", intArrayOf(796, 557, 856, 561), confidence = 0.92f)),
            pixelFn = flatLandscapePillPixels,
            forbidMenuProbe = true,
        )
        assertDebugMenuStateOrReleaseHidden(flatLandscapePillOut, WeChatChatBackfillVerifier.MeMenuRegionRecheckState.SKIPPED_NON_ME_CONTEXT)
        assertFalse(WeChatChatBackfillVerifier.verifyMeTabFromOcr(flatLandscapePillOut, wxid).ok)
    }

    @Test
    fun chatModeSecondPassPrioritizesHeaderAndBottomBandBeforeMidHistory() = runBlocking {
        val midHistory = (0 until 24).map { idx ->
            val y = 180 + idx * 18
            OcrLineBlock("历史消息$idx", intArrayOf(510, y, 860, y + 14), confidence = 0.45f)
        }
        val headerBlock = OcrLineBlock("目标客户", intArrayOf(380, 65, 620, 110), confidence = 0.55f)
        val bottomTrailingBlock = OcrLineBlock("把图片 添加到笔记", intArrayOf(356, 882, 642, 898), confidence = 0.52f)
        val inputBlocks = listOf(midHistory.first()) + midHistory.drop(1) + listOf(headerBlock, bottomTrailingBlock)

        val out = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2376,
            pixelReader = { _, _ -> 0xFFEDEDED.toInt() },
            recycleBitmap = {},
            meRowReader = null,
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray): LocalScreenOcrCapture.SecondaryLineResult =
                        when {
                            b[1] == 65 -> LocalScreenOcrCapture.SecondaryLineResult("目标客户", 0.99f)
                            b[1] == 882 -> LocalScreenOcrCapture.SecondaryLineResult("把图片添加到笔记", 0.99f)
                            else -> LocalScreenOcrCapture.SecondaryLineResult("历史", 0.90f)
                        }
                    override fun close() {}
                }
            },
            startRecognition = { _, done -> done(Result.success(inputBlocks)) {} },
        )

        val outHeader = out.single { it.boundsNorm[1] == 65 }
        val outBottom = out.single { it.boundsNorm[1] == 882 }
        assertEquals("目标客户", outHeader.secondaryText)
        assertEquals(0.99f, outHeader.secondaryConfidence, 0.0001f)
        assertEquals("把图片添加到笔记", outBottom.secondaryText)
        assertEquals(0.99f, outBottom.secondaryConfidence, 0.0001f)
    }

    @Test
    fun shouldRunContrastConflictMlKitRecheckIncludesBottomBubbleAtCy880() {
        val block = OcrLineBlock(
            text = "请确认设有错别字、(A)",
            boundsNorm = intArrayOf(189, 870, 675, 890),
            confidence = 0.465f,
            secondaryText = "请确认没有错别字ヽ(ˋД´)ノ",
            secondaryConfidence = 0.914f,
        )
        assertTrue(LocalScreenOcrCapture.shouldRunContrastConflictMlKitRecheck(block))
    }

    @Test
    fun canAdoptHighConfidenceSecondaryPreservesModelSuffixDigitsAndCommands() {
        assertFalse(
            LocalScreenOcrCapture.canAdoptHighConfidenceSecondaryOnLowPrimary(
                primaryRaw = "请确认设有错別字、(A)",
                primaryConf = 0.465f,
                secondaryRaw = "请确认没有错别字ヽ(ˋД´)ノ",
                secondaryConf = 0.914f,
                contrastRawSamples = emptyList(),
            )
        )
        assertFalse(
            LocalScreenOcrCapture.canAdoptHighConfidenceSecondaryOnLowPrimary(
                primaryRaw = "请确认设有错別字、(A)",
                primaryConf = 0.63f,
                secondaryRaw = "请确认没有错别字ヽ(ˋД´)ノ",
                secondaryConf = 0.914f,
                contrastRawSamples = listOf("请确认没有错別字、(A)"),
            )
        )
        // Digit mismatch must never be rewritten
        assertFalse(
            LocalScreenOcrCapture.canAdoptHighConfidenceSecondaryOnLowPrimary(
                primaryRaw = "订单编号1234请帮我查一下",
                primaryConf = 0.48f,
                secondaryRaw = "订单编号1235请帮我查一下",
                secondaryConf = 0.96f,
                contrastRawSamples = emptyList(),
            )
        )
        // Operator commands and WeChat ID lines must never bypass strict command/ID corroboration
        assertFalse(
            LocalScreenOcrCapture.canAdoptHighConfidenceSecondaryOnLowPrimary(
                primaryRaw = "接管 003 请马上处理",
                primaryConf = 0.50f,
                secondaryRaw = "接管 003 请立刻处理",
                secondaryConf = 0.96f,
                contrastRawSamples = listOf("接管 003 请立刻处理"),
            )
        )
        assertFalse(
            LocalScreenOcrCapture.canAdoptHighConfidenceSecondaryOnLowPrimary(
                primaryRaw = "微信号: neomei",
                primaryConf = 0.50f,
                secondaryRaw = "微信号: neome1",
                secondaryConf = 0.96f,
                contrastRawSamples = emptyList(),
            )
        )
    }

    @Test
    fun greenOutgoingBubbleWrappedShortTailMergesAsRightSelfNotLeftInbound() = kotlinx.coroutines.runBlocking {
        val w = 1080
        val h = 2376
        val canvasColor = 0xFFEDEDED.toInt()
        val greenFill = 0xFF95EC69.toInt()
        val avatarColor = 0xFF4A6B82.toInt()
        val inputBlocks = listOf(
            OcrLineBlock("酷客", intArrayOf(460, 58, 540, 96), confidence = 0.96f),
            OcrLineBlock(
                "您刚发的几条消息都收到了，最新这句确认没有其他问题，选项为",
                intArrayOf(171, 665, 819, 784),
                confidence = 0.92f,
            ),
            OcrLineBlock(
                "(A)。",
                intArrayOf(275, 802, 286, 807),
                confidence = 0.85f,
            ),
        )
        val out = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = w,
            heightPx = h,
            pixelReader = { px, py ->
                val nx = (px * 1000) / w
                val ny = (py * 1000) / h
                when {
                    nx in 148..842 && ny in 652..822 -> greenFill
                    nx in 882..962 && ny in 652..715 -> avatarColor
                    else -> canvasColor
                }
            },
            recycleBitmap = {},
            meRowReader = null,
            secondPassFactory = { null },
            startRecognition = { _, done -> done(Result.success(inputBlocks)) {} },
        )
        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
            blocks = out,
            requiredTargetName = "酷客",
        )
        assertTrue("Expected parsed ok, got error=${parsed.errorCode}", parsed.ok)
        val inbound = parsed.items.filter { it.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND }
        val selfBubbles = parsed.items.filter { it.side == WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF }
        assertTrue("Expected zero fake LEFT_INBOUND items from wrapped green bubble tail, got $inbound", inbound.isEmpty())
        assertEquals(1, selfBubbles.size)
        assertTrue(selfBubbles.single().text.contains("(A)。"))
    }
}
