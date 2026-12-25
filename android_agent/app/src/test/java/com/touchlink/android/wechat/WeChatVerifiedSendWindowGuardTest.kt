package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatVerifiedSendWindowGuardTest {
    private val boundWechatId = "neomei"
    private val subId = "svc_test_guard_window"

    private fun newEngine(): WeChatGuardEngine {
        val cfg = WeChatIsolationConfig(
            sameDeviceDualMode = true,
            csSlot = "primary",
            boundWechatId = boundWechatId,
            subscriptionId = subId,
            bindingVersion = 2,
            managedProfileActive = true,
        )
        return WeChatGuardEngine(cfg)
    }

    private fun nowWall(): Long = System.currentTimeMillis()

    private fun singleMeta(winId: Int) = VisibleWindowMeta(
        pkg = WECHAT_PACKAGE,
        windowId = winId,
        isDialog = false,
        isFocused = true,
        isActive = true,
        osWindowUserMatchPrimary = true,
        rootReadable = false,
    )

    private fun makeOcrSession(engine: WeChatGuardEngine, winId: Int = 101): VerifiedContactSession {
        val now = nowWall()
        engine.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "酷客",
            expectedStableContactId = "quukk2026",
            nowMs = now - 500L,
        )
        val meOk = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("梅雪峰", intArrayOf(240, 150, 520, 205)),
                OcrLineBlock("微信号：$boundWechatId", intArrayOf(240, 220, 690, 265)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = winId, nowMs = now - 400L),
            explicitOneTimeUserConsent = true,
        )
        assertEquals("need_private_chat", meOk.step)
        assertTrue(engine.isOcrPrimaryVerified())
        val chatOk = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("酷客", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("10:05", intArrayOf(440, 160, 560, 200)),
                OcrLineBlock("请问有现货吗？", intArrayOf(150, 230, 560, 290)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = winId, nowMs = now - 300L),
            explicitOneTimeUserConsent = true,
        )
        assertEquals("need_contact_profile", chatOk.step)
        val profileOk = engine.stepContactVerificationFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("酷客", intArrayOf(280, 150, 520, 200)),
                OcrLineBlock("微信号：quukk2026", intArrayOf(280, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = winId, nowMs = now - 200L),
            explicitOneTimeUserConsent = true,
        )
        assertTrue(profileOk.reasonZh, profileOk.ok)
        val localId = profileOk.session!!.verificationId
        val confirmed = engine.confirmServerContactVerification(
            localVerificationId = localId,
            serverVerificationId = "ctv_test_server_1",
            subscriptionId = subId,
            bindingVersion = 2,
            nowMs = now - 100L,
        )
        assertNotNull(confirmed)
        engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = winId,
                nodeCount = 2,
                nodes = listOf(
                    UiNodeSummary(1, "android.widget.TextView", "", "酷客", "", intArrayOf(200, 50, 400, 100), emptyList()),
                    UiNodeSummary(2, "android.widget.EditText", "", "", "", intArrayOf(100, 915, 800, 960), listOf("editable", "showing_hint")),
                ),
                visibleWindows = listOf(singleMeta(winId).copy(rootReadable = true)),
                nowMs = now,
            ),
        )
        val active = engine.getActiveVerifiedContact(now)
        val st = engine.snapshotUnreadEvidenceEngineState(now)
        assertNotNull(
            "state=" + st + " localExp=" + (confirmed?.expiresAtMs ?: -1) + " srvExp=" + (confirmed?.serverExpiresAtMs ?: -1),
            active,
        )
        return active!!
    }

    @Test
    fun unauthorizedWindowChangeDoesNotRebindOcrPrimaryOrClearProofDuringPrepare() {
        val engine = newEngine()
        val now = nowWall()
        engine.verifyPrimaryFromLocalOcr(boundWechatId, windowId = 101, nowMs = now)

        // Outside prepareFlowActive: window change clears/rejects proof, never transfers 101 -> 202 implicitly.
        val outside = engine.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = "com.tencent.mm.ui.SingleChatInfoUI",
                windowId = 202,
                nodes = emptyList(),
                visibleWindows = listOf(singleMeta(202)),
                nowMs = now + 10L,
            ),
        )
        val stOutside = engine.snapshotUnreadEvidenceEngineState(now + 20L)
        assertFalse(stOutside.verifiedPrimaryWindowId == 202)
        assertTrue(outside.errorCode.isNotBlank())

        // During prepareFlowActive: unauthorized new window is deferred, original binding preserved.
        engine.verifyPrimaryFromLocalOcr(boundWechatId, windowId = 101, nowMs = now + 30L)
        WeChatIsolationController.setPrepareFlowActive(true)
        try {
            val deferred = engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = "com.tencent.mm.ui.SingleChatInfoUI",
                    windowId = 202,
                    nodes = emptyList(),
                    visibleWindows = listOf(singleMeta(202)),
                    nowMs = now + 40L,
                ),
            )
            assertFalse(deferred.allowed)
            val st = engine.snapshotUnreadEvidenceEngineState(now + 50L)
            assertEquals(Integer.valueOf(101), st.verifiedPrimaryWindowId)
            assertEquals(101, st.currentWindowId)
        } finally {
            WeChatIsolationController.setPrepareFlowActive(false)
        }
    }

    @Test
    fun authorizedRecheckChainTransfersAndRestoresOriginalServerReceiptOnly() {
        val engine = newEngine()
        val now = nowWall()
        val saved = makeOcrSession(engine, 101)
        assertNotNull(engine.getActiveVerifiedContact(now))

        WeChatIsolationController.setPrepareFlowActive(true)
        try {
            // Unconfirmed jump to 102 without authorizePrepareWindowTransition must fail.
            assertFalse(engine.confirmAuthorizedProfileRecheckWindow(102, "com.tencent.mm.ui.SingleChatInfoUI", nowWall()))

            engine.authorizePrepareWindowTransition(101)
            assertTrue(engine.confirmAuthorizedProfileRecheckWindow(102, "com.tencent.mm.ui.SingleChatInfoUI", nowWall()))
            assertEquals(Integer.valueOf(102), engine.snapshotUnreadEvidenceEngineState().verifiedPrimaryWindowId)

            // Disallowed activity name must not confirm.
            assertFalse(engine.confirmAuthorizedProfileRecheckWindow(103, "com.tencent.mm.ui.FTS.FTSMainUI", nowWall()))
            assertEquals(Integer.valueOf(102), engine.snapshotUnreadEvidenceEngineState().verifiedPrimaryWindowId)

            engine.authorizePrepareWindowTransition(102)
            assertTrue(engine.confirmAuthorizedProfileRecheckWindow(103, "com.tencent.mm.ui.ContactInfoUI", nowWall()))
            engine.authorizePrepareWindowTransition(103)
            assertTrue(engine.confirmAuthorizedProfileRecheckWindow(102, "com.tencent.mm.ui.SingleChatInfoUI", nowWall()))
            engine.authorizePrepareWindowTransition(102)
            assertTrue(engine.confirmAuthorizedProfileRecheckWindow(101, "com.tencent.mm.ui.LauncherUI", nowWall()))
        } finally {
            WeChatIsolationController.setPrepareFlowActive(false)
        }

        assertTrue(
            engine.restoreOcrContactSessionAfterProfileRecheck(saved, 101, nowWall()),
        )
        assertTrue(engine.refreshOcrVerifiedSendContinuity(nowWall()))
        val restored = engine.getActiveVerifiedContact(nowWall())
        assertNotNull(restored)
        assertEquals("ctv_test_server_1", restored!!.serverVerificationId)
        assertEquals("quukk2026", restored.stableContactId)
        assertEquals(101, restored.windowId)

        // Wrong window restore must fail and never mint a new credential.
        assertFalse(engine.restoreOcrContactSessionAfterProfileRecheck(saved, 999, nowWall()))
        assertEquals("ctv_test_server_1", engine.getActiveVerifiedContact(nowWall())?.serverVerificationId)
    }

    @Test
    fun verifiedSendTapWithoutActiveContactIsRejectedByGuard() {
        val engine = newEngine()
        val now = nowWall()
        engine.verifyPrimaryFromLocalOcr(boundWechatId, windowId = 101, nowMs = now)
        val decision = engine.checkActionAllowed(
            JSONObject()
                .put("type", "tap")
                .put("x", 930)
                .put("y", 900)
                .put("require_verified_stable_contact", true)
                .put("expected_stable_contact_id", "quukk2026"),
            nowMs = now + 10L,
        )
        assertFalse(decision.allowed)
        assertEquals("STABLE_CONTACT_UNVERIFIED", decision.errorCode)
    }
}

