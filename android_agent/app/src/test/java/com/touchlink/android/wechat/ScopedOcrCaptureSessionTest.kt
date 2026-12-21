package com.touchlink.android.wechat

import com.touchlink.android.overlay.CaptureOverlayGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ScopedOcrCaptureSessionTest {

    private class FakeProjectionBackend(
        val callbacks: ScopedProjectionBackend.Callbacks,
        private val onReleaseHook: (() -> Unit)? = null,
    ) : ScopedProjectionBackend {
        var releasedCount = 0
        var attachCount = 0
        var currentlyAttached = false
        var decodedAttemptCount = 0
        var discardedBeforeVisibility = 0
        val scriptedAcquisitions = ArrayDeque<suspend (
            canAcceptFrames: () -> Boolean,
            minAcceptedNs: () -> Long,
            shouldAbort: () -> String?,
        ) -> ScopedFrameAcquisition>()

        override suspend fun acquireOneFreshFrame(
            timeoutMs: Long,
            canAcceptFrames: () -> Boolean,
            minAcceptedFrameNs: () -> Long,
            shouldAbort: () -> String?,
        ): ScopedFrameAcquisition {
            attachCount++
            currentlyAttached = true
            return try {
                val script = if (scriptedAcquisitions.isNotEmpty()) {
                    scriptedAcquisitions.removeFirst()
                } else {
                    { canAccept, minTs, _ ->
                        if (!canAccept()) {
                            discardedBeforeVisibility++
                            ScopedFrameAcquisition(null, "SCOPE_VISIBILITY_FEEDBACK_MISSING", discardedStaleFrames = 1)
                        } else {
                            decodedAttemptCount++
                            ScopedFrameAcquisition(
                                frame = ScopedDecodedFrame(
                                    width = 1080,
                                    height = 2400,
                                    pixels = IntArray(64) { 0xFF112233.toInt() },
                                    timestampNs = minTs() + 5_000_000L,
                                ),
                                availableFrames = 1,
                                decodedFrames = 1,
                            )
                        }
                    }
                }
                script(canAcceptFrames, minAcceptedFrameNs, shouldAbort)
            } finally {
                currentlyAttached = false
            }
        }

        override fun release() {
            releasedCount++
            currentlyAttached = false
            onReleaseHook?.invoke()
        }
    }

    private fun validConfig(ttlMs: Long = 120_000L) = ScopedOcrCaptureConfig(
        flowId = "flow_187",
        epoch = 4L,
        subscriptionId = "sub_187",
        bindingVersion = 2,
        widthPx = 1080,
        heightPx = 2400,
        densityDpi = 420,
        ttlMs = ttlMs,
    )

    private fun buildValidEvidence(nowMs: Long = 10_000L): ScopedConsentPromptEvidence {
        val tracker = ScopedConsentEvidenceTracker(clockMs = { nowMs })
        val seq = tracker.beginPrompt("flow_187", 4L, "sub_187", 2, apiLevel = 34, nowMs = nowMs)
        assertTrue(tracker.markUserChoiceConfigUsed(seq))
        tracker.onForegroundEvent(
            pkg = "com.android.systemui",
            activity = "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity",
            nowMs = nowMs + 100L,
        )
        tracker.onForegroundEvent(
            pkg = ScopedMediaProjectionConsentHelper.SYSTEM_UI_PACKAGE,
            activity = ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY,
            nowMs = nowMs + 250L,
        )
        return tracker.completeConsentResult(
            resultCodeOk = true,
            hasData = true,
            expectedSeq = seq,
            nowMs = nowMs + 600L,
        )!!
    }

    private fun fakeSampleBlocks(): List<OcrLineBlock> = listOf(
        OcrLineBlock("林女士", intArrayOf(380, 60, 620, 110), confidence = 0.96f),
        OcrLineBlock("你好，查看进度", intArrayOf(150, 240, 610, 290), confidence = 0.95f),
    )

    @Test
    fun `explicit triggers reuse one backend detach surface when idle release memory and expire at 120s`() = runBlocking {
        var nowMs = 20_000L
        var nanoNow = 1_000_000_000L
        val backendCreations = AtomicInteger(0)
        val recognizedFrames = mutableListOf<ScopedDecodedFrame>()
        lateinit var fakeBackend: FakeProjectionBackend
        var overlayHiddenDuringCapture = false
        var overlayHiddenDuringAcquire = false
        var overlayHiddenDuringOcr = false

        val overlayGate = object : CaptureOverlayGate {
            override suspend fun <T> withOverlayTemporarilyHidden(block: suspend () -> T): T {
                overlayHiddenDuringCapture = true
                return try {
                    block()
                } finally {
                    overlayHiddenDuringCapture = false
                }
            }
        }

        val session = ScopedOcrCaptureSession(
            config = validConfig(),
            promptEvidence = buildValidEvidence(nowMs = 10_000L),
            isDeviceLocked = { false },
            clockMs = { nowMs },
            nanoClock = { nanoNow },
            backendFactory = { cbs ->
                backendCreations.incrementAndGet()
                FakeProjectionBackend(cbs).also { fakeBackend = it }
            },
            frameRecognizer = { frame, recheckMeId ->
                overlayHiddenDuringOcr = overlayHiddenDuringCapture
                assertFalse(fakeBackend.currentlyAttached) // Surface already detached before OCR runs
                recognizedFrames.add(frame)
                if (recheckMeId) fakeSampleBlocks() else listOf(OcrLineBlock("聊天信息", intArrayOf(100, 60, 320, 100)))
            },
        )

        // Idle right after creation: ZERO surface attaches, NO background capture, no scope proof until visibility callback
        assertEquals(1, backendCreations.get())
        assertEquals(0, fakeBackend.attachCount)
        assertFalse(fakeBackend.currentlyAttached)
        assertFalse(session.hasPositiveScopeProof())

        // Simulate initial visibility drop while overlay dismisses, then target becomes visible
        fakeBackend.callbacks.onCapturedContentVisibilityChanged(false)
        assertFalse(session.hasPositiveScopeProof())
        fakeBackend.callbacks.onCapturedContentVisibilityChanged(true)
        assertTrue(session.hasPositiveScopeProof())

        // Script first step: receives a stale frame timestamp (< triggerNs) followed by a fresh frame
        fakeBackend.scriptedAcquisitions.addLast { canAccept, minTs, _ ->
            assertTrue(canAccept())
            overlayHiddenDuringAcquire = overlayHiddenDuringCapture
            val minTsNs = minTs()
            val staleFrameTs = minTsNs - 10_000L
            assertTrue(staleFrameTs < minTsNs)
            ScopedFrameAcquisition(
                frame = ScopedDecodedFrame(1080, 2400, IntArray(32) { 0xFF556677.toInt() }, minTsNs + 1_000L),
                availableFrames = 2,
                decodedFrames = 1,
                discardedStaleFrames = 1,
            )
        }

        nowMs += 5_000L
        nanoNow += 20_000_000L
        val step1 = session.captureAndRecognizeStep(overlayGate = overlayGate, recheckMeId = true)
        assertTrue(overlayHiddenDuringAcquire)
        assertFalse(overlayHiddenDuringOcr)
        assertEquals(2, step1.size)
        assertEquals(1, backendCreations.get())
        assertEquals(1, fakeBackend.attachCount)
        assertFalse(fakeBackend.currentlyAttached)
        assertFalse(overlayHiddenDuringCapture)
        assertTrue(recognizedFrames.last().pixels.all { it == 0 }) // Pixel memory wiped immediately

        // Second step reuses the SAME backend / projection / virtual display
        nowMs += 15_000L
        nanoNow += 50_000_000L
        val step2 = session.captureAndRecognizeStep(recheckMeId = false)
        assertEquals(1, step2.size)
        assertEquals(1, backendCreations.get())
        assertEquals(2, fakeBackend.attachCount)
        assertEquals(1, session.statusSnapshot().discardedStaleFrames)
        assertTrue(recognizedFrames.last().pixels.all { it == 0 })

        // Reaches 120s TTL -> expires and releases backend cleanly
        nowMs = 20_000L + 120_000L
        assertFalse(session.isActive())
        assertEquals(1, fakeBackend.releasedCount)
        try {
            session.captureAndRecognizeStep()
            fail("Expected SESSION_EXPIRED")
        } catch (ex: LocalScreenOcrCapture.OcrCaptureException) {
            assertEquals("SESSION_EXPIRED", ex.errorCode)
        }
        assertEquals(2, fakeBackend.attachCount) // Still 2; no surface attach after expiry
    }

    @Test
    fun `rejects capture without selector after current prompt or without real visibility feedback`() = runBlocking {
        // 1. User-choice config WITHOUT MediaProjectionAppSelectorActivity
        val noSelectorTracker = ScopedConsentEvidenceTracker(clockMs = { 10_000L })
        val seq1 = noSelectorTracker.beginPrompt("flow_187", 4L, "sub_187", 2, apiLevel = 34, nowMs = 10_000L)
        noSelectorTracker.markUserChoiceConfigUsed(seq1)
        assertNull(noSelectorTracker.completeConsentResult(resultCodeOk = true, hasData = true, expectedSeq = seq1, nowMs = 10_500L))

        // 2. Backed out from selector to PermissionActivity -> rejected
        val backTracker = ScopedConsentEvidenceTracker(clockMs = { 10_000L })
        val seq2 = backTracker.beginPrompt("flow_187", 4L, "sub_187", 2, apiLevel = 34, nowMs = 10_000L)
        backTracker.markUserChoiceConfigUsed(seq2)
        backTracker.onForegroundEvent("com.android.systemui", ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY, nowMs = 10_100L)
        backTracker.onForegroundEvent("com.android.systemui", "MediaProjectionPermissionActivity", nowMs = 10_200L)
        assertNull(backTracker.completeConsentResult(resultCodeOk = true, hasData = true, expectedSeq = seq2, nowMs = 10_300L))

        // 3. Stale selector evidence from wrong flowId or before prompt cannot open session
        val staleEvidence = buildValidEvidence(10_000L).copy(selectorObservedElapsedMs = 9_999L)
        try {
            ScopedOcrCaptureSession(
                config = validConfig(),
                promptEvidence = staleEvidence,
                isDeviceLocked = { false },
                clockMs = { 10_000L },
                nanoClock = { 1_000_000L },
                backendFactory = { FakeProjectionBackend(it) },
                frameRecognizer = { _, _ -> emptyList() },
            )
            fail("Expected SCOPE_CONSENT_EVIDENCE_MISSING")
        } catch (ex: LocalScreenOcrCapture.OcrCaptureException) {
            assertEquals("SCOPE_CONSENT_EVIDENCE_MISSING", ex.errorCode)
        }

        // 4. Resize callback alone or missing visibility callback MUST NEVER decode or recognize, and close is idempotent
        lateinit var backend: FakeProjectionBackend
        var ocrInvoked = false
        val session = ScopedOcrCaptureSession(
            config = validConfig(),
            promptEvidence = buildValidEvidence(10_000L),
            isDeviceLocked = { false },
            clockMs = { 11_000L },
            nanoClock = { 1_000_000L },
            backendFactory = { FakeProjectionBackend(it).also { b -> backend = b } },
            frameRecognizer = { _, _ -> ocrInvoked = true; fakeSampleBlocks() },
        )
        backend.callbacks.onCapturedContentResize(1080, 2400)
        assertFalse(session.hasPositiveScopeProof())
        try {
            session.captureAndRecognizeStep()
            fail("Expected SCOPE_VISIBILITY_FEEDBACK_MISSING")
        } catch (ex: LocalScreenOcrCapture.OcrCaptureException) {
            assertEquals("SCOPE_VISIBILITY_FEEDBACK_MISSING", ex.errorCode)
        }
        assertFalse(ocrInvoked)
        assertEquals(0, backend.decodedAttemptCount)
        assertFalse(backend.currentlyAttached)
        session.close()
        session.close()
        assertEquals(1, backend.releasedCount)
    }

    @Test
    fun `reclaims resources on lock target loss projection stop concurrent call cancellation and exception`() = runBlocking {
        // 1. Target disappears (visible=false after becoming visible) -> closes & releases backend
        lateinit var b1: FakeProjectionBackend
        val s1 = ScopedOcrCaptureSession(
            config = validConfig(),
            promptEvidence = buildValidEvidence(),
            isDeviceLocked = { false },
            clockMs = { 12_000L },
            nanoClock = { 1_000L },
            backendFactory = { FakeProjectionBackend(it).also { b1 = it } },
            frameRecognizer = { _, _ -> fakeSampleBlocks() },
        )
        b1.callbacks.onCapturedContentVisibilityChanged(true)
        b1.callbacks.onCapturedContentVisibilityChanged(false)
        assertFalse(s1.isActive())
        assertEquals(1, b1.releasedCount)
        assertEquals("TARGET_CONTENT_LOST", s1.statusSnapshot().closeReason)

        // 2. Projection revoked (onStop) & screen lock -> closes immediately & rejects capture without attaching
        lateinit var b2: FakeProjectionBackend
        var locked = false
        val s2 = ScopedOcrCaptureSession(
            config = validConfig(),
            promptEvidence = buildValidEvidence(),
            isDeviceLocked = { locked },
            clockMs = { 12_000L },
            nanoClock = { 1_000L },
            backendFactory = { FakeProjectionBackend(it).also { b2 = it } },
            frameRecognizer = { _, _ -> fakeSampleBlocks() },
        )
        b2.callbacks.onCapturedContentVisibilityChanged(true)
        locked = true
        assertFalse(s2.isActive())
        assertEquals("SCREEN_LOCKED", s2.statusSnapshot().closeReason)
        assertEquals(1, b2.releasedCount)

        // 3. Concurrent call rejected + cancellation cleans up + recognizer exception still clears pixel buffer
        lateinit var b3: FakeProjectionBackend
        val gate = CompletableDeferred<Unit>()
        var capturedFrameRef: ScopedDecodedFrame? = null
        val s3 = ScopedOcrCaptureSession(
            config = validConfig(),
            promptEvidence = buildValidEvidence(),
            isDeviceLocked = { false },
            clockMs = { 12_000L },
            nanoClock = { 1_000L },
            backendFactory = { FakeProjectionBackend(it).also { b3 = it } },
            frameRecognizer = { f, _ ->
                capturedFrameRef = f
                throw LocalScreenOcrCapture.OcrCaptureException("OCR_RECOGNITION_FAILED", "识别异常")
            },
        )
        b3.callbacks.onCapturedContentVisibilityChanged(true)
        b3.scriptedAcquisitions.addLast { _, minTs, _ ->
            gate.await()
            ScopedFrameAcquisition(
                frame = ScopedDecodedFrame(1080, 2400, IntArray(16) { 0xFF223344.toInt() }, minTs() + 10L),
                availableFrames = 1,
                decodedFrames = 1,
            )
        }
        val firstJob = async {
            try {
                s3.captureAndRecognizeStep()
                null
            } catch (ex: LocalScreenOcrCapture.OcrCaptureException) {
                ex.errorCode
            }
        }
        while (!b3.currentlyAttached) delay(5L)
        // Concurrent second call must be rejected cleanly
        try {
            s3.captureAndRecognizeStep()
            fail("Expected CAPTURE_CONCURRENT_REJECTED")
        } catch (ex: LocalScreenOcrCapture.OcrCaptureException) {
            assertEquals("CAPTURE_CONCURRENT_REJECTED", ex.errorCode)
        }
        gate.complete(Unit)
        assertEquals("OCR_RECOGNITION_FAILED", firstJob.await())
        assertFalse(b3.currentlyAttached)
        assertNotNull(capturedFrameRef)
        assertTrue(capturedFrameRef!!.pixels.all { it == 0 })

        // 4. Cancellation during acquisition safely detaches surface
        val cancelGate = CompletableDeferred<Unit>()
        b3.scriptedAcquisitions.addLast { _, _, _ ->
            cancelGate.await()
            ScopedFrameAcquisition(null, "CANCELLED")
        }
        val cancelJob = launch { s3.captureAndRecognizeStep() }
        while (!b3.currentlyAttached) delay(5L)
        cancelJob.cancel()
        cancelJob.join()
        assertFalse(b3.currentlyAttached)

        // 5. Revocation (onStop) cleanly sets revoked
        b3.callbacks.onStop()
        assertTrue(s3.statusSnapshot().revoked)
        assertEquals("PROJECTION_REVOKED", s3.statusSnapshot().closeReason)
        assertEquals(1, b3.releasedCount)

        // 6. Session context change invalidates and releases backend immediately
        lateinit var b4: FakeProjectionBackend
        val s4 = ScopedOcrCaptureSession(
            config = validConfig(),
            promptEvidence = buildValidEvidence(),
            isDeviceLocked = { false },
            clockMs = { 12_000L },
            nanoClock = { 1_000L },
            backendFactory = { FakeProjectionBackend(it).also { b4 = it } },
            frameRecognizer = { _, _ -> fakeSampleBlocks() },
        )
        b4.callbacks.onCapturedContentVisibilityChanged(true)
        s4.onSessionContextChanged(flowId = "flow_other", epoch = 4L, subscriptionId = "sub_187", bindingVersion = 2)
        assertFalse(s4.isActive())
        assertEquals("SESSION_CONTEXT_CHANGED", s4.statusSnapshot().closeReason)
        assertEquals(1, b4.releasedCount)
    }

    @Test
    fun `reuses LocalScreenOcrCapture confidence sanitization and second pass corroboration`() = runBlocking {
        val nanBlock = LocalScreenOcrCapture.toNormalizedLineBlock(
            rawText = "服务",
            left = 120,
            top = 420,
            right = 280,
            bottom = 470,
            widthPx = 1000,
            heightPx = 1000,
            rawConfidence = Float.NaN, // sanitized to 0.0f by LocalScreenOcrCapture
        )!!
        val rawBlocks = listOf(
            OcrLineBlock(
                text = "微信号：wxid_fake_typo",
                boundsNorm = intArrayOf(220, 220, 740, 270),
                confidence = 0.62f, // triggers second pass
            ),
            nanBlock,
        )
        var bitmapRecycled = false
        val verifier = object : LocalScreenOcrCapture.SecondaryLineVerifier {
            override fun recognizeLine(
                widthPx: Int,
                heightPx: Int,
                pixelReader: (px: Int, py: Int) -> Int,
                boundsNorm: IntArray,
            ) = LocalScreenOcrCapture.SecondaryLineResult("微信号：wxid_real_primary", 0.94f)

            override fun close() {}
        }

        val out = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1000,
            heightPx = 1000,
            pixelReader = { _, _ -> 0xFFFFFFFF.toInt() },
            recycleBitmap = { bitmapRecycled = true },
            secondPassFactory = { verifier },
            startRecognition = { _, onTerminal ->
                onTerminal(Result.success(rawBlocks)) {}
            },
        )
        assertTrue(bitmapRecycled)
        assertEquals("微信号：wxid_real_primary", out[0].secondaryText)
        assertEquals(0.94f, out[0].secondaryConfidence, 0.001f)
        assertEquals(0.0f, out[1].confidence, 0.001f)
        val snapString = buildValidEvidence().toString()
        assertFalse(snapString.contains("wxid_"))
    }

    @Test
    fun `rejects third party switch before selector suffix spoof duration overflow clock regression and callback mid-ocr invalidation`() = runBlocking {
        // 1. Third-party app before selector, suffix spoof, duration overflow, and clock regression all void prompt
        run {
            val tThird = ScopedConsentEvidenceTracker(clockMs = { 10_000L })
            val s = tThird.beginPrompt("flow_187", 4L, "sub_187", 2, apiLevel = 34, nowMs = 10_000L)
            assertTrue(tThird.markUserChoiceConfigUsed(s))
            tThird.onForegroundEvent("com.android.systemui", "MediaProjectionPermissionActivity", nowMs = 10_100L)
            tThird.onForegroundEvent("com.example.other", "OtherActivity", nowMs = 10_140L)
            tThird.onForegroundEvent("com.android.systemui", ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY, nowMs = 10_200L)
            assertNull(tThird.completeConsentResult(true, true, s, 10_700L))
        }
        run {
            val tSuffix = ScopedConsentEvidenceTracker(clockMs = { 10_000L })
            val s = tSuffix.beginPrompt("flow_187", 4L, "sub_187", 2, apiLevel = 34, nowMs = 10_000L)
            assertTrue(tSuffix.markUserChoiceConfigUsed(s))
            tSuffix.onForegroundEvent("com.android.systemui", "com.example.other.MediaProjectionAppSelectorActivity", nowMs = 10_200L)
            assertNull(tSuffix.completeConsentResult(true, true, s, 10_700L))
        }
        run {
            val tRel = ScopedConsentEvidenceTracker(clockMs = { 10_000L })
            val s = tRel.beginPrompt("flow_187", 4L, "sub_187", 2, apiLevel = 34, nowMs = 10_000L)
            assertTrue(tRel.markUserChoiceConfigUsed(s))
            tRel.onForegroundEvent("com.android.systemui", ".mediaprojection.appselector.MediaProjectionAppSelectorActivity", nowMs = 10_200L)
            assertNotNull(tRel.completeConsentResult(true, true, s, 10_700L))
        }
        run {
            val tLong = ScopedConsentEvidenceTracker(clockMs = { 10_000L })
            val s = tLong.beginPrompt("flow_187", 4L, "sub_187", 2, apiLevel = 34, nowMs = 10_000L)
            assertTrue(tLong.markUserChoiceConfigUsed(s))
            tLong.onForegroundEvent("com.android.systemui", ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY, nowMs = 10_200L)
            assertNull(tLong.completeConsentResult(true, true, s, 200_000L))
        }
        run {
            val tClock = ScopedConsentEvidenceTracker(clockMs = { 10_000L })
            val s = tClock.beginPrompt("flow_187", 4L, "sub_187", 2, apiLevel = 34, nowMs = 10_000L)
            assertTrue(tClock.markUserChoiceConfigUsed(s))
            tClock.onForegroundEvent("com.android.systemui", ScopedMediaProjectionConsentHelper.SYSTEM_APP_SELECTOR_ACTIVITY, nowMs = 10_200L)
            assertNull(tClock.completeConsentResult(true, true, s, 10_150L))
        }

        // 2. Callback invalidation during frameRecognizer must NEVER return blocks; close must remain idempotent
        for (caseIdx in 1..5) {
            var now = 20_000L
            var locked = false
            lateinit var backend: FakeProjectionBackend
            val session = ScopedOcrCaptureSession(
                config = validConfig(10_000L),
                promptEvidence = buildValidEvidence(),
                isDeviceLocked = { locked },
                clockMs = { now },
                nanoClock = { 1_000_000_000L },
                backendFactory = { FakeProjectionBackend(it).also { b -> backend = b } },
                frameRecognizer = { _, _ ->
                    when (caseIdx) {
                        1 -> backend.callbacks.onStop()
                        2 -> backend.callbacks.onCapturedContentVisibilityChanged(false)
                        3 -> locked = true
                        4 -> now = 35_000L
                        5 -> backend.callbacks.onCapturedContentResize(440, 880)
                    }
                    fakeSampleBlocks()
                },
            )
            backend.callbacks.onCapturedContentVisibilityChanged(true)
            backend.callbacks.onCapturedContentResize(1080, 2400)
            val res = runCatching { session.captureAndRecognizeStep() }.getOrNull()
            assertNull("caseIdx=$caseIdx must not expose OCR result", res)
            session.close()
            session.close()
            assertEquals(1, backend.releasedCount)
        }

        // 3. Proactive expiry timer releases idle session without any API call, and sync onStop during init does not leak
        lateinit var idleBackend: FakeProjectionBackend
        var idleNow = 20_000L
        val idleSession = ScopedOcrCaptureSession(
            config = validConfig(10_000L),
            promptEvidence = buildValidEvidence(),
            isDeviceLocked = { false },
            clockMs = { idleNow },
            nanoClock = { 1_000_000_000L },
            backendFactory = { FakeProjectionBackend(it).also { b -> idleBackend = b } },
            frameRecognizer = { _, _ -> fakeSampleBlocks() },
        )
        idleNow += 11_500L
        delay(10_400L)
        assertEquals(1, idleBackend.releasedCount)
        idleSession.close()
        assertEquals(1, idleBackend.releasedCount)

        lateinit var raceBackend: FakeProjectionBackend
        val raceSession = ScopedOcrCaptureSession(
            config = validConfig(10_000L),
            promptEvidence = buildValidEvidence(),
            isDeviceLocked = { false },
            clockMs = { 20_000L },
            nanoClock = { 1_000_000_000L },
            backendFactory = { cb -> FakeProjectionBackend(cb).also { raceBackend = it; cb.onStop() } },
            frameRecognizer = { _, _ -> fakeSampleBlocks() },
        )
        assertEquals(1, raceBackend.releasedCount)
        assertFalse(raceSession.isActive())
    }

    @Test
    fun `awaits first visibility callback after attach discards pre-callback frames and handles close race`() = runBlocking {
        // 1. Visibility callback fires ONLY AFTER first surface attach: pre-callback frames are discarded without decode/OCR
        var nanoNow = 2_000_000_000L
        lateinit var bFirst: FakeProjectionBackend
        var ocrCount = 0
        val sFirst = ScopedOcrCaptureSession(
            config = validConfig(),
            promptEvidence = buildValidEvidence(),
            isDeviceLocked = { false },
            clockMs = { 20_000L },
            nanoClock = { nanoNow },
            backendFactory = { FakeProjectionBackend(it).also { b -> bFirst = b } },
            frameRecognizer = { frame, _ ->
                ocrCount++
                assertTrue(frame.timestampNs > 2_010_000_000L)
                fakeSampleBlocks()
            },
        )
        assertFalse(sFirst.hasPositiveScopeProof())
        bFirst.scriptedAcquisitions.addLast { canAccept, minTs, _ ->
            // Frame arrives before visibility callback -> must NOT decode
            assertFalse(canAccept())
            nanoNow += 10_000_000L // 2_010_000_000L
            bFirst.callbacks.onCapturedContentVisibilityChanged(true)
            assertTrue(canAccept())
            val cutoff = minTs()
            assertEquals(nanoNow, cutoff)
            // Frame strictly after visibility callback is accepted
            ScopedFrameAcquisition(
                frame = ScopedDecodedFrame(1080, 2400, IntArray(16) { 0xFF112233.toInt() }, cutoff + 5_000_000L),
                availableFrames = 1,
                decodedFrames = 1,
                discardedStaleFrames = 1,
            )
        }
        val res = sFirst.captureAndRecognizeStep()
        assertEquals(2, res.size)
        assertEquals(1, ocrCount)
        assertTrue(sFirst.hasPositiveScopeProof())
        assertEquals(1, sFirst.statusSnapshot().discardedStaleFrames)
        sFirst.close()
        assertEquals(1, bFirst.releasedCount)

        // 2. Concurrent close() while awaiting first visibility callback on attached surface aborts cleanly & releases once
        lateinit var bRace: FakeProjectionBackend
        val attachEntered = CompletableDeferred<Unit>()
        val sRace = ScopedOcrCaptureSession(
            config = validConfig(),
            promptEvidence = buildValidEvidence(),
            isDeviceLocked = { false },
            clockMs = { 20_000L },
            nanoClock = { 3_000_000_000L },
            backendFactory = { FakeProjectionBackend(it).also { b -> bRace = b } },
            frameRecognizer = { _, _ -> fail("Must not invoke OCR when closed while awaiting visibility"); emptyList() },
        )
        bRace.scriptedAcquisitions.addLast { _, _, shouldAbort ->
            attachEntered.complete(Unit)
            while (shouldAbort() == null) delay(5L)
            ScopedFrameAcquisition(null, shouldAbort() ?: "SESSION_CLOSED")
        }
        val job = async { runCatching { sRace.captureAndRecognizeStep() }.exceptionOrNull() }
        attachEntered.await()
        sRace.close("USER_CANCELLED")
        val err = job.await() as? LocalScreenOcrCapture.OcrCaptureException
        assertEquals("USER_CANCELLED", err?.errorCode)
        assertFalse(bRace.currentlyAttached)
        assertEquals(1, bRace.releasedCount)
    }

    @Test
    fun `enforces monotonic lease against rollback or sleep and cleans up worker thread on projection service init failure`() = runBlocking {
        // 1. Clock rollback closes session immediately and refuses extension (and statusSnapshot never fakes wall-clock timestamps)
        var monoElapsed = 50_000L
        lateinit var bClock: FakeProjectionBackend
        val sClock = ScopedOcrCaptureSession(
            config = validConfig(20_000L),
            promptEvidence = buildValidEvidence(nowMs = 10_000L),
            isDeviceLocked = { false },
            clockMs = { monoElapsed },
            nanoClock = { 4_000_000_000L },
            backendFactory = { FakeProjectionBackend(it).also { b -> bClock = b } },
            frameRecognizer = { _, _ -> fakeSampleBlocks() },
        )
        bClock.callbacks.onCapturedContentVisibilityChanged(true)
        monoElapsed = 58_000L
        assertEquals(12_000L, sClock.statusSnapshot().remainingTtlMs)
        // Simulate clock rewind: 58_000 -> 52_000 MUST close cleanly instead of extending lease
        monoElapsed = 52_000L
        assertFalse(sClock.isActive())
        assertEquals("CLOCK_REGRESSION", sClock.statusSnapshot().closeReason)
        assertEquals(0L, sClock.statusSnapshot().remainingTtlMs)
        assertEquals(1, bClock.releasedCount)

        // 2. Simulating sleep advance: elapsedRealtime advances past expiresElapsedMs -> expires immediately
        var sleepElapsed = 10_000L
        lateinit var bSleep: FakeProjectionBackend
        val sSleep = ScopedOcrCaptureSession(
            config = validConfig(15_000L),
            promptEvidence = buildValidEvidence(nowMs = 5_000L),
            isDeviceLocked = { false },
            clockMs = { sleepElapsed },
            nanoClock = { 5_000_000_000L },
            backendFactory = { FakeProjectionBackend(it).also { b -> bSleep = b } },
            frameRecognizer = { _, _ -> fakeSampleBlocks() },
        )
        bSleep.callbacks.onCapturedContentVisibilityChanged(true)
        sleepElapsed += 15_001L // device slept past 15s lease
        assertFalse(sSleep.isActive())
        assertEquals("SESSION_EXPIRED", sSleep.statusSnapshot().closeReason)
        assertEquals(1, bSleep.releasedCount)

        // 3. Projection service unavailable or throwing during init releases any created worker thread cleanly
        var threadQuits = 0
        try {
            acquireProjectionWithLeakGuard<Unit>(
                getManager = { null },
                startWorkerThread = { null },
                quitWorkerThread = { threadQuits++ },
                createSessionResources = { _, _ -> Unit },
            )
            fail("Expected MEDIA_PROJECTION_SERVICE_UNAVAILABLE")
        } catch (ex: LocalScreenOcrCapture.OcrCaptureException) {
            assertEquals("MEDIA_PROJECTION_SERVICE_UNAVAILABLE", ex.errorCode)
        }
        assertEquals(1, threadQuits)

        var startedAndQuit = 0
        try {
            acquireProjectionWithLeakGuard<Unit>(
                getManager = { throw IllegalStateException("mgr_boom") },
                startWorkerThread = { null },
                quitWorkerThread = { startedAndQuit++ },
                createSessionResources = { _, _ -> Unit },
            )
            fail("Expected IllegalStateException")
        } catch (_: IllegalStateException) {}
        assertEquals(1, startedAndQuit)
    }

    @Test
    fun `deterministic two-thread lock-enclosed clock prevents false rollback and releases outside lock`() = runBlocking {
        // 1. Two threads hammering isActive() and statusSnapshot() concurrently with strictly monotonic clockMs():
        // clockMs() executes inside session.lock so thread interleaving cannot trigger spurious CLOCK_REGRESSION.
        val seqClock = AtomicLong(20_000L)
        lateinit var bConc: FakeProjectionBackend
        val sConc = ScopedOcrCaptureSession(
            config = validConfig(120_000L),
            promptEvidence = buildValidEvidence(nowMs = 10_000L),
            isDeviceLocked = { false },
            clockMs = { seqClock.incrementAndGet() },
            nanoClock = { 6_000_000_000L },
            backendFactory = { FakeProjectionBackend(it).also { b -> bConc = b } },
            frameRecognizer = { _, _ -> fakeSampleBlocks() },
        )
        bConc.callbacks.onCapturedContentVisibilityChanged(true)
        val barrier = CyclicBarrier(2)
        val failure = AtomicBoolean(false)
        val t1 = Thread {
            repeat(200) {
                barrier.await(2, TimeUnit.SECONDS)
                if (!sConc.isActive()) failure.set(true)
            }
        }
        val t2 = Thread {
            repeat(200) {
                barrier.await(2, TimeUnit.SECONDS)
                val snap = sConc.statusSnapshot()
                if (!snap.active || snap.closeReason.isNotEmpty()) failure.set(true)
            }
        }
        t1.start(); t2.start()
        t1.join(3000); t2.join(3000)
        assertFalse(t1.isAlive); assertFalse(t2.isAlive)
        assertFalse(failure.get())
        assertTrue(sConc.isActive())
        assertEquals(0, bConc.releasedCount)

        // 2. When acquireOneFreshFrame returns null due to expiry, release() runs OUTSIDE session lock (second thread acquires lock freely)
        var expClock = 20_000L
        lateinit var sReleaseOut: ScopedOcrCaptureSession
        val releaseSawOtherThreadComplete = AtomicBoolean(false)
        lateinit var bRel: FakeProjectionBackend
        sReleaseOut = ScopedOcrCaptureSession(
            config = validConfig(10_000L),
            promptEvidence = buildValidEvidence(nowMs = 10_000L),
            isDeviceLocked = { false },
            clockMs = { expClock },
            nanoClock = { 7_000_000_000L },
            backendFactory = { cb ->
                FakeProjectionBackend(
                    cb,
                    onReleaseHook = {
                        val probe = Thread {
                            val snap = sReleaseOut.statusSnapshot()
                            if (!snap.active && snap.closeReason == "SESSION_EXPIRED") {
                                releaseSawOtherThreadComplete.set(true)
                            }
                        }
                        probe.start()
                        probe.join(2000)
                    },
                ).also { bRel = it }
            },
            frameRecognizer = { _, _ -> fakeSampleBlocks() },
        )
        bRel.callbacks.onCapturedContentVisibilityChanged(true)
        bRel.scriptedAcquisitions.addLast { _, _, _ ->
            expClock = 35_000L // expire before frame returns
            ScopedFrameAcquisition(null, "OCR_NO_FRAME")
        }
        val err = runCatching { sReleaseOut.captureAndRecognizeStep() }.exceptionOrNull() as? LocalScreenOcrCapture.OcrCaptureException
        assertEquals("SESSION_EXPIRED", err?.errorCode)
        assertTrue(releaseSawOtherThreadComplete.get())
        assertEquals(1, bRel.releasedCount)
    }

    @Test
    fun `hasPositiveScopeProof releases backend outside lock exactly once across all first abort detections`() {
        for (abortMode in listOf("lock", "expiry", "clock_regress", "target_lost", "resize", "revoked")) {
            var now = 20_000L
            var locked = false
            lateinit var backend: FakeProjectionBackend
            lateinit var session: ScopedOcrCaptureSession
            val releasedOutsideLock = AtomicBoolean(false)
            session = ScopedOcrCaptureSession(
                config = validConfig(10_000L),
                promptEvidence = buildValidEvidence(nowMs = 10_000L),
                isDeviceLocked = { locked },
                clockMs = { now },
                nanoClock = { 8_000_000_000L },
                backendFactory = { cb ->
                    FakeProjectionBackend(
                        cb,
                        onReleaseHook = {
                            val probe = Thread {
                                if (!session.isActive()) {
                                    releasedOutsideLock.set(true)
                                }
                            }
                            probe.start()
                            probe.join(2000)
                        },
                    ).also { backend = it }
                },
                frameRecognizer = { _, _ -> fakeSampleBlocks() },
            )
            backend.callbacks.onCapturedContentVisibilityChanged(true)
            assertTrue("case=$abortMode should be positive before abort", session.hasPositiveScopeProof())
            assertEquals(0, backend.releasedCount)

            when (abortMode) {
                "lock" -> locked = true
                "expiry" -> now = 30_000L
                "clock_regress" -> now = 19_500L
                "target_lost" -> session.setBooleanFieldForTest("targetLost", true)
                "resize" -> session.setBooleanFieldForTest("unexpectedResize", true)
                "revoked" -> session.setBooleanFieldForTest("revoked", true)
            }

            assertFalse("case=$abortMode must return false", session.hasPositiveScopeProof())
            assertEquals("case=$abortMode must release backend once", 1, backend.releasedCount)
            assertTrue("case=$abortMode must release backend outside session lock", releasedOutsideLock.get())

            // Repeated queries and close() remain idempotent
            assertFalse(session.hasPositiveScopeProof())
            session.close()
            assertEquals("case=$abortMode must never release twice", 1, backend.releasedCount)
        }
    }

    private fun ScopedOcrCaptureSession.setBooleanFieldForTest(fieldName: String, value: Boolean) {
        // Flip internal flag directly so hasPositiveScopeProof() is the first path to hit abortCodeLocked().
        val f = ScopedOcrCaptureSession::class.java.getDeclaredField(fieldName).apply { isAccessible = true }
        f.setBoolean(this, value)
    }
}
