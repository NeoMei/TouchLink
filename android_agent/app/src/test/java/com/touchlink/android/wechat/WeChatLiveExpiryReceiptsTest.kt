package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.overlay.FloatingOverlayCoordinator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class WeChatLiveExpiryReceiptsTest {

    private fun node(
        id: Int,
        text: String = "",
        desc: String = "",
        hint: String = "",
        cls: String = "TextView",
        bounds: IntArray = intArrayOf(140, 260, 680, 340),
        flags: List<String> = emptyList(),
    ) = UiNodeSummary(
        id = id,
        cls = cls,
        res = "",
        text = text,
        desc = desc,
        bounds = bounds,
        flags = flags,
        hint = hint,
    )

    private fun meTabNodes(wechatId: String): List<UiNodeSummary> = listOf(
        node(1, text = "客服小助手", bounds = intArrayOf(220, 140, 620, 200)),
        node(2, text = "微信号：$wechatId", bounds = intArrayOf(220, 220, 760, 275)),
        node(3, text = "服务", bounds = intArrayOf(120, 420, 900, 500), flags = listOf("clickable")),
        node(4, text = "收藏", bounds = intArrayOf(120, 520, 900, 600), flags = listOf("clickable")),
        node(5, text = "朋友圈", bounds = intArrayOf(120, 620, 900, 700), flags = listOf("clickable")),
        node(6, text = "设置", bounds = intArrayOf(120, 800, 900, 880), flags = listOf("clickable")),
    )

    private fun profileNodes(displayTitle: String, wechatId: String): List<UiNodeSummary> = listOf(
        node(1, text = displayTitle, bounds = intArrayOf(260, 140, 740, 200)),
        node(2, text = "微信号：$wechatId", bounds = intArrayOf(260, 270, 820, 320)),
        node(3, text = "设置备注和标签", bounds = intArrayOf(120, 440, 900, 510), flags = listOf("clickable")),
        node(4, text = "朋友权限", bounds = intArrayOf(120, 530, 900, 600), flags = listOf("clickable")),
        node(5, text = "发消息", bounds = intArrayOf(200, 780, 800, 860), flags = listOf("clickable")),
    )

    private fun chatInputChrome(startId: Int = 90): List<UiNodeSummary> = listOf(
        node(startId, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
        node(startId + 1, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
    )

    private fun chatScreen(
        title: String,
        bodyNodes: List<UiNodeSummary>,
        windowId: Int = 101,
        nowMs: Long,
        windowTitle: String = "微信",
    ): WindowObservationInput {
        val all = buildList {
            add(node(1, text = title, bounds = intArrayOf(300, 60, 700, 120)))
            addAll(bodyNodes)
            addAll(chatInputChrome())
        }
        return WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            windowTitle = windowTitle,
            windowId = windowId,
            nodeCount = all.size,
            nodes = all,
            nowMs = nowMs,
        )
    }

    private fun verifyContact(
        guard: WeChatGuardEngine,
        primaryWechatId: String,
        chatTitle: String,
        contactWechatId: String,
        initialBody: List<UiNodeSummary>,
        serverVerificationId: String,
        subscriptionId: String = "sub_exp_1",
        bindingVersion: Int = 1,
        baseTimeMs: Long,
        windowId: Int = 101,
    ): VerifiedContactSession {
        guard.startContactVerificationFlow(
            role = ContactVerificationRole.CUSTOMER,
            targetDisplayName = "",
            pairingCode = "",
            nowMs = baseTimeMs,
        )
        guard.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = windowId,
                nodeCount = 6,
                nodes = meTabNodes(primaryWechatId),
                nowMs = baseTimeMs + 100L,
            )
        )
        guard.stepContactVerification(
            chatScreen(
                title = chatTitle,
                bodyNodes = initialBody,
                windowId = windowId,
                nowMs = baseTimeMs + 200L,
            )
        )
        val localRes = guard.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = windowId,
                nodeCount = 5,
                nodes = profileNodes(chatTitle, contactWechatId),
                nowMs = baseTimeMs + 300L,
            )
        )
        assertTrue(localRes.reasonZh, localRes.ok)
        val confirmed = guard.confirmServerContactVerification(
            localVerificationId = localRes.session!!.verificationId,
            serverVerificationId = serverVerificationId,
            subscriptionId = subscriptionId,
            bindingVersion = bindingVersion,
            nowMs = baseTimeMs + 400L,
            serverTtlMsOverride = 900_000L,
        )
        assertNotNull(confirmed)
        return confirmed!!
    }

    private fun keepGuardAliveUntil(
        guard: WeChatGuardEngine,
        title: String,
        body: List<UiNodeSummary>,
        startMs: Long,
        endMs: Long,
    ) {
        var t = startMs + 60_000L
        while (t < endMs) {
            val s = chatScreen(title, body, nowMs = t)
            assertTrue(guard.onWindowObservation(s).allowed)
            t += 60_000L
        }
    }

    private fun assertSafeGuidancePrompt(text: String, expectedCount: Int) {
        assertTrue("Expected count $expectedCount in: $text", text.contains("$expectedCount 条"))
        assertTrue("Expected same-customer reverify guidance in: $text", text.contains("重新核验同一客户"))
        assertTrue("Expected interruption check guidance in: $text", text.contains("核对中断期间消息"))
        assertFalse("Must not claim missed in: $text", text.contains("已漏收"))
        assertFalse("Must not claim succeeded in: $text", text.contains("已成功"))
        assertFalse("Must not claim ingested in: $text", text.contains("已入库"))
    }

    @Test
    fun expiryBoundary500msBeforeWith1PendingClearsOnTickAndBlocksLateAckFromNewSession() {
        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundWechatId = "wxid_cs_primary_01",
                subscriptionId = "sub_exp_1",
                bindingVersion = 1,
            )
        )
        val live = WeChatLiveReceptionEngine()
        val overlay = FloatingOverlayCoordinator()
        val initial = listOf(node(10, text = "基线消息", bounds = intArrayOf(145, 220, 480, 280)))
        val t0 = 1_000_000L
        val verified = verifyContact(
            guard = guard,
            primaryWechatId = "wxid_cs_primary_01",
            chatTitle = "客户甲",
            contactWechatId = "wxid_cust_a",
            initialBody = initial,
            serverVerificationId = "cv_exp_a1",
            baseTimeMs = t0,
        )
        val confirmMs = verified.serverVerifiedAtMs
        assertEquals(confirmMs + 900_000L, verified.effectiveServerExpiresAtMs())

        val enter = chatScreen("客户甲", initial, nowMs = confirmMs + 200L)
        val en = live.enable(enter, guard.onWindowObservation(enter), guard.getActiveVerifiedContact(enter.nowMs), true, true)
        assertEquals(LiveReceptionStatus.ACTIVE, en.status)
        guard.setLiveReceptionContinuity(true)
        val token1 = en.sessionToken
        assertTrue(token1 > 0L)

        keepGuardAliveUntil(guard, "客户甲", initial, confirmMs, confirmMs + 899_000L)

        val body1 = initial + listOf(node(11, text = "到期前500ms消息", bounds = intArrayOf(145, 320, 560, 380)))
        val beforeExpiry = chatScreen("客户甲", body1, nowMs = confirmMs + 899_500L)
        val preStep = live.step(
            beforeExpiry,
            guard.onWindowObservation(beforeExpiry),
            guard.getActiveVerifiedContact(beforeExpiry.nowMs),
            wsOnline = true,
            screenUnlocked = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, preStep.status)
        assertEquals(1, preStep.newlyQueuedCount)
        assertEquals(1, preStep.pendingCount)
        assertEquals(0, preStep.unconfirmedCountAtInterruption)
        val queuedOldMsg = live.peekNextPending()!!

        val justBefore = chatScreen("客户甲", body1, nowMs = confirmMs + 899_999L)
        val preTick = live.step(
            justBefore,
            guard.onWindowObservation(justBefore),
            guard.getActiveVerifiedContact(justBefore.nowMs),
            wsOnline = true,
            screenUnlocked = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, preTick.status)
        assertEquals(1, live.getPendingCount())

        // Exact 900s expiry tick: even after GuardEngine clears active contact to null, engine must classify CONTACT_SESSION_EXPIRED
        val atExpiry = chatScreen("客户甲", body1, nowMs = confirmMs + 900_000L)
        val expiryGuard = guard.onWindowObservation(atExpiry)
        assertNull(guard.getActiveVerifiedContact(atExpiry.nowMs))
        val expiredStep = live.step(
            atExpiry,
            expiryGuard,
            guard.getActiveVerifiedContact(atExpiry.nowMs),
            wsOnline = true,
            screenUnlocked = true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, expiredStep.status)
        assertEquals("CONTACT_SESSION_EXPIRED", expiredStep.errorCode)
        assertTrue(expiredStep.contactSessionInvalidated)
        assertEquals(0, expiredStep.pendingCount)
        assertEquals(0, live.getPendingCount())
        assertEquals(0L, expiredStep.sessionToken)
        assertEquals(0L, live.currentSessionToken())
        assertEquals(1, expiredStep.unconfirmedCountAtInterruption)
        assertSafeGuidancePrompt(expiredStep.messageZh, 1)

        val snap = live.snapshotState()
        assertEquals(LiveReceptionStatus.PAUSED, snap.status)
        assertEquals("CONTACT_SESSION_EXPIRED", snap.errorCode)
        assertEquals(0, snap.pendingCount)
        assertEquals(0L, snap.sessionToken)
        assertEquals(1, snap.unconfirmedCountAtInterruption)
        assertSafeGuidancePrompt(snap.messageZh, 1)

        AgentRuntime.setWechatLiveState(snap)
        assertEquals(LiveReceptionStatus.PAUSED, AgentRuntime.wechatLiveStatus.value)
        assertEquals(0, AgentRuntime.wechatLivePendingCount.value)
        assertEquals(1, AgentRuntime.wechatLiveInterruptedUnconfirmedCount.value)
        assertSafeGuidancePrompt(AgentRuntime.wechatLiveStatusText.value, 1)

        val render = overlay.onReceptionUpdate(
            title = "接待已暂停",
            subtitle = "${snap.errorCode}: ${snap.messageZh}",
            showBackfillActions = true,
            liveActive = false,
            unconfirmedCountAtInterruption = snap.unconfirmedCountAtInterruption,
        )!!
        assertSafeGuidancePrompt(render.subtitle, 1)

        // Re-verify the same customer and start a new round; late ACK for old frame cannot enter new session
        val reVerified = verifyContact(
            guard = guard,
            primaryWechatId = "wxid_cs_primary_01",
            chatTitle = "客户甲",
            contactWechatId = "wxid_cust_a",
            initialBody = body1,
            serverVerificationId = "cv_exp_a2",
            baseTimeMs = confirmMs + 910_000L,
        )
        val reEnter = chatScreen("客户甲", body1, nowMs = reVerified.serverVerifiedAtMs + 200L)
        val reEnabled = live.enable(
            reEnter,
            guard.onWindowObservation(reEnter),
            guard.getActiveVerifiedContact(reEnter.nowMs),
            wsOnline = true,
            screenUnlocked = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, reEnabled.status)
        assertTrue(reEnabled.sessionToken > token1)
        assertEquals(0, reEnabled.unconfirmedCountAtInterruption)
        assertEquals(0, reEnabled.pendingCount)
        assertEquals(0, reEnabled.deliveredCount)

        val lateAckOldToken = live.onLivePushOutcome(
            dedupeKey = queuedOldMsg.dedupeKey,
            ack = JSONObject().put("ok", true).put("accepted", true),
            error = null,
            expectedSessionToken = token1,
        )
        assertTrue(lateAckOldToken.staleSessionIgnored)
        assertEquals(0, live.getDeliveredCount())
        assertEquals(0, live.getPendingCount())
        assertEquals(reEnabled.sessionToken, live.currentSessionToken())

        // Even if someone tried to apply the old dedupeKey against the new token, it does not match pendingQueue
        live.onLivePushOutcome(
            dedupeKey = queuedOldMsg.dedupeKey,
            ack = JSONObject().put("ok", true).put("accepted", true),
            error = null,
            expectedSessionToken = reEnabled.sessionToken,
        )
        assertEquals(0, live.getDeliveredCount())
    }

    @Test
    fun zeroAndMultipleUnconfirmedCountsOnExpiryDoNotFalseReportZeroAndReportExactMultiCount() {
        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundWechatId = "wxid_cs_primary_01",
                subscriptionId = "sub_exp_2",
                bindingVersion = 2,
            )
        )
        val live = WeChatLiveReceptionEngine()
        val overlay = FloatingOverlayCoordinator()
        val initial = listOf(node(10, text = "初始基线", bounds = intArrayOf(145, 220, 480, 280)))

        // 0 unconfirmed at 900s expiry: must not false report 0 unconfirmed items
        val v0 = verifyContact(
            guard, "wxid_cs_primary_01", "零消息客户", "wxid_cust_zero",
            initial, "cv_zero_1", "sub_exp_2", 2, baseTimeMs = 2_000_000L,
        )
        val c0 = v0.serverVerifiedAtMs
        val enter0 = chatScreen("零消息客户", initial, nowMs = c0 + 200L)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            live.enable(enter0, guard.onWindowObservation(enter0), guard.getActiveVerifiedContact(enter0.nowMs), true, true).status,
        )
        guard.setLiveReceptionContinuity(true)
        keepGuardAliveUntil(guard, "零消息客户", initial, c0, c0 + 900_000L)
        val exp0Screen = chatScreen("零消息客户", initial, nowMs = c0 + 900_000L)
        val exp0Res = live.step(exp0Screen, guard.onWindowObservation(exp0Screen), guard.getActiveVerifiedContact(exp0Screen.nowMs), true, true)
        assertEquals(LiveReceptionStatus.PAUSED, exp0Res.status)
        assertEquals("CONTACT_SESSION_EXPIRED", exp0Res.errorCode)
        assertEquals(0, exp0Res.pendingCount)
        assertEquals(0, exp0Res.unconfirmedCountAtInterruption)
        assertFalse(exp0Res.messageZh.contains("0 条"))
        assertFalse(exp0Res.messageZh.contains("未确认"))
        assertFalse(exp0Res.messageZh.contains("已漏收"))
        assertFalse(exp0Res.messageZh.contains("已成功"))
        assertTrue(exp0Res.messageZh.contains("重新核验同一客户"))
        assertTrue(exp0Res.messageZh.contains("核对中断期间消息"))
        val render0 = overlay.onReceptionUpdate(
            title = "接待已暂停",
            subtitle = "${exp0Res.errorCode}: ${exp0Res.messageZh}",
            showBackfillActions = true,
            liveActive = false,
            unconfirmedCountAtInterruption = exp0Res.unconfirmedCountAtInterruption,
        )!!
        assertFalse(render0.subtitle.contains("0 条"))
        assertFalse(render0.subtitle.contains("未确认"))
        assertTrue(render0.subtitle.contains("重新核验同一客户"))
        assertTrue(render0.subtitle.contains("核对中断期间消息"))

        // 3 unconfirmed at 900s expiry
        val v3 = verifyContact(
            guard, "wxid_cs_primary_01", "多消息客户", "wxid_cust_multi",
            initial, "cv_multi_1", "sub_exp_2", 2, baseTimeMs = 4_000_000L,
        )
        val c3 = v3.serverVerifiedAtMs
        val enter3 = chatScreen("多消息客户", initial, nowMs = c3 + 200L)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            live.enable(enter3, guard.onWindowObservation(enter3), guard.getActiveVerifiedContact(enter3.nowMs), true, true).status,
        )
        guard.setLiveReceptionContinuity(true)
        keepGuardAliveUntil(guard, "多消息客户", initial, c3, c3 + 899_000L)
        val body3 = initial + listOf(
            node(11, text = "未确认一", bounds = intArrayOf(145, 310, 480, 360)),
            node(12, text = "未确认二", bounds = intArrayOf(145, 390, 480, 440)),
            node(13, text = "未确认三", bounds = intArrayOf(145, 470, 480, 520)),
        )
        val before3 = chatScreen("多消息客户", body3, nowMs = c3 + 899_500L)
        val q3 = live.step(before3, guard.onWindowObservation(before3), guard.getActiveVerifiedContact(before3.nowMs), true, true)
        assertEquals(3, q3.newlyQueuedCount)
        assertEquals(3, q3.pendingCount)

        val exp3Screen = chatScreen("多消息客户", body3, nowMs = c3 + 900_000L)
        val exp3Res = live.step(exp3Screen, guard.onWindowObservation(exp3Screen), guard.getActiveVerifiedContact(exp3Screen.nowMs), true, true)
        assertEquals(LiveReceptionStatus.PAUSED, exp3Res.status)
        assertEquals("CONTACT_SESSION_EXPIRED", exp3Res.errorCode)
        assertEquals(0, exp3Res.pendingCount)
        assertEquals(0L, exp3Res.sessionToken)
        assertEquals(3, exp3Res.unconfirmedCountAtInterruption)
        assertSafeGuidancePrompt(exp3Res.messageZh, 3)
        val render3 = overlay.onReceptionUpdate(
            title = "接待已暂停",
            subtitle = "${exp3Res.errorCode}: ${exp3Res.messageZh}",
            showBackfillActions = true,
            liveActive = false,
            unconfirmedCountAtInterruption = exp3Res.unconfirmedCountAtInterruption,
        )!!
        assertSafeGuidancePrompt(render3.subtitle, 3)
    }

    @Test
    fun inFlightUploadCrossingExpiryCountsInFlightOnceBlocksOldUploadAndIgnoresLateOutcomes() = runBlocking {
        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundWechatId = "wxid_cs_primary_01",
                subscriptionId = "sub_exp_3",
                bindingVersion = 3,
            )
        )
        val live = WeChatLiveReceptionEngine()
        val initial = listOf(node(10, text = "基线", bounds = intArrayOf(145, 220, 480, 280)))
        var fakeClockMs = 6_000_000L
        val snapshots = CopyOnWriteArrayList<LiveReceptionStepResult>()
        val invalidated = CopyOnWriteArrayList<String>()
        val pushCalls = AtomicInteger(0)
        var pushHandler: suspend (LiveInboundMessage) -> JSONObject = {
            JSONObject().put("ok", true).put("accepted", true)
        }
        val coordinator = LiveReceptionFlushCoordinator(
            liveEngine = live,
            isWsOnline = { true },
            pushLiveEvent = { msg ->
                pushCalls.incrementAndGet()
                pushHandler(msg)
            },
            onStateSnapshot = { snap ->
                snapshots.add(snap)
                AgentRuntime.setWechatLiveState(snap)
            },
            onSessionInvalidatedByServer = { eval ->
                invalidated.add(eval.errorCode)
            },
            onConnectionDropped = { token -> live.onConnectionStateChanged(false, expectedSessionToken = token) },
            retryDelayMs = 0L,
            nowMsProvider = { fakeClockMs },
        )

        // Part A: In-flight upload crosses 900s expiry while suspended (1 in-flight + 1 queued = 2 unconfirmed)
        val v1 = verifyContact(
            guard, "wxid_cs_primary_01", "上传跨期客户", "wxid_inflight_1",
            initial, "cv_inflight_1", "sub_exp_3", 3, baseTimeMs = fakeClockMs,
        )
        val c1 = v1.serverVerifiedAtMs
        fakeClockMs = c1 + 200L
        val enter1 = chatScreen("上传跨期客户", initial, nowMs = fakeClockMs)
        val token1 = live.enable(enter1, guard.onWindowObservation(enter1), guard.getActiveVerifiedContact(fakeClockMs), true, true).sessionToken
        assertTrue(token1 > 0L)
        guard.setLiveReceptionContinuity(true)

        keepGuardAliveUntil(guard, "上传跨期客户", initial, c1, c1 + 899_000L)
        fakeClockMs = c1 + 899_500L
        val body2 = initial + listOf(
            node(11, text = "上传中消息", bounds = intArrayOf(145, 310, 500, 360)),
            node(12, text = "排队中消息", bounds = intArrayOf(145, 390, 500, 440)),
        )
        val q2 = chatScreen("上传跨期客户", body2, nowMs = fakeClockMs)
        assertEquals(2, live.step(q2, guard.onWindowObservation(q2), guard.getActiveVerifiedContact(fakeClockMs), true, true).newlyQueuedCount)
        assertEquals(2, live.getPendingCount())

        val inFlightStarted = CompletableDeferred<Unit>()
        val inFlightGate = CompletableDeferred<JSONObject>()
        pushHandler = {
            inFlightStarted.complete(Unit)
            inFlightGate.await()
        }
        val flushJob = async { coordinator.flushSession(token1) }
        withTimeout(2_000L) { inFlightStarted.await() }
        assertEquals(1, pushCalls.get())

        // Expiry tick arrives while item 1 is still in-flight!
        fakeClockMs = c1 + 900_000L
        val expScreen = chatScreen("上传跨期客户", body2, nowMs = fakeClockMs)
        val expRes = live.step(expScreen, guard.onWindowObservation(expScreen), guard.getActiveVerifiedContact(fakeClockMs), true, true)
        assertEquals(LiveReceptionStatus.PAUSED, expRes.status)
        assertEquals("CONTACT_SESSION_EXPIRED", expRes.errorCode)
        assertEquals(0, expRes.pendingCount)
        assertEquals(0L, expRes.sessionToken)
        assertEquals(2, expRes.unconfirmedCountAtInterruption)
        assertSafeGuidancePrompt(expRes.messageZh, 2)

        // Late success from the old in-flight upload must NOT overwrite state or advance deliveredCount
        val snapCountBeforeLate = snapshots.size
        inFlightGate.complete(JSONObject().put("ok", true).put("accepted", true))
        withTimeout(2_000L) { flushJob.await() }
        assertEquals(snapCountBeforeLate, snapshots.size)
        assertEquals(0, invalidated.size)
        assertEquals(0, live.getDeliveredCount())
        assertEquals(0, live.getPendingCount())
        assertEquals(2, live.snapshotState().unconfirmedCountAtInterruption)
        assertEquals("CONTACT_SESSION_EXPIRED", live.snapshotState().errorCode)
        // Item 2 was NEVER uploaded after expiry!
        assertEquals(1, pushCalls.get())

        // Late rejection and late exception for old token must also be ignored
        assertTrue(
            live.onLivePushOutcome(
                dedupeKey = "any_old_key",
                ack = JSONObject().put("ok", false).put("accepted", false).put("error_code", "CONTACT_VERIFICATION_EXPIRED"),
                error = null,
                expectedSessionToken = token1,
            ).staleSessionIgnored
        )
        assertTrue(
            live.onLivePushOutcome(
                dedupeKey = "any_old_key_2",
                ack = null,
                error = IllegalStateException("late network error"),
                expectedSessionToken = token1,
            ).staleSessionIgnored
        )
        assertEquals(2, live.snapshotState().unconfirmedCountAtInterruption)

        // Part B: Expired before upload starts -> flush coordinator must forbid initiating old upload
        val baseB = 8_000_000L
        fakeClockMs = baseB
        val v2 = verifyContact(
            guard, "wxid_cs_primary_01", "过期禁传客户", "wxid_no_upload_2",
            initial, "cv_no_upload_2", "sub_exp_3", 3, baseTimeMs = fakeClockMs,
        )
        val c2 = v2.serverVerifiedAtMs
        fakeClockMs = c2 + 200L
        val enter2 = chatScreen("过期禁传客户", initial, nowMs = fakeClockMs)
        val token2 = live.enable(enter2, guard.onWindowObservation(enter2), guard.getActiveVerifiedContact(fakeClockMs), true, true).sessionToken
        guard.setLiveReceptionContinuity(true)
        keepGuardAliveUntil(guard, "过期禁传客户", initial, c2, c2 + 899_000L)
        fakeClockMs = c2 + 899_500L
        val bodyB = initial + listOf(node(11, text = "禁止过期上传消息", bounds = intArrayOf(145, 310, 520, 360)))
        val qB = chatScreen("过期禁传客户", bodyB, nowMs = fakeClockMs)
        assertEquals(1, live.step(qB, guard.onWindowObservation(qB), guard.getActiveVerifiedContact(fakeClockMs), true, true).newlyQueuedCount)

        // Cross 900s before flush starts
        fakeClockMs = c2 + 900_000L
        assertNull(live.peekNextPendingWithToken(fakeClockMs))
        val callsBeforeExpiredFlush = pushCalls.get()
        pushHandler = { JSONObject().put("ok", true).put("accepted", true) }
        withTimeout(2_000L) { coordinator.flushSession(token2) }
        assertEquals(callsBeforeExpiredFlush, pushCalls.get())
        assertEquals(listOf("CONTACT_SESSION_EXPIRED"), invalidated.toList())
        assertEquals(LiveReceptionStatus.PAUSED, live.getStatus())
        assertEquals(0, live.getPendingCount())
        assertEquals(0L, live.currentSessionToken())
        assertEquals(1, live.snapshotState().unconfirmedCountAtInterruption)
        assertSafeGuidancePrompt(live.snapshotState().messageZh, 1)

        // Part C: OCR mode consent suspension crossing 900s expiry
        val baseC = 10_000_000L
        fakeClockMs = baseC
        val v3 = verifyContact(
            guard, "wxid_cs_primary_01", "OCR跨期客户", "wxid_ocr_exp",
            initial, "cv_ocr_exp", "sub_exp_3", 3, baseTimeMs = fakeClockMs,
        )
        val c3 = v3.serverVerifiedAtMs
        val ocrObs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 101, nowMs = c3 + 200L)
        val ocrGuard = guard.onWindowObservation(chatScreen("OCR跨期客户", initial, nowMs = c3 + 200L))
        val ocrBase = listOf(
            OcrLineBlock("OCR跨期客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("基线", intArrayOf(150, 220, 400, 265)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            live.enableFromOcr(ocrBase, ocrObs, ocrGuard, guard.getActiveVerifiedContact(c3 + 200L), true, true, explicitOneTimeUserConsent = true).status,
        )
        guard.setLiveReceptionContinuity(true)
        keepGuardAliveUntil(guard, "OCR跨期客户", initial, c3, c3 + 899_000L)
        val ocrMsg = listOf(
            OcrLineBlock("OCR跨期客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("基线", intArrayOf(150, 220, 400, 265)),
            OcrLineBlock("OCR未确认增量", intArrayOf(150, 300, 460, 345)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val ocrStepTime = c3 + 899_500L
        assertEquals(
            1,
            live.stepFromOcr(
                ocrMsg,
                ocrObs.copy(nowMs = ocrStepTime),
                guard.onWindowObservation(chatScreen("OCR跨期客户", initial, nowMs = ocrStepTime)),
                guard.getActiveVerifiedContact(ocrStepTime),
                true,
                true,
                nowMs = ocrStepTime,
                explicitOneTimeUserConsent = true,
            ).newlyQueuedCount,
        )
        live.beginOcrConsentSuspension(expectedWindowId = 101, nowMs = c3 + 899_800L)
        assertTrue(live.expireOcrConsentSuspensionIfNeeded(nowMs = c3 + 900_000L))
        assertEquals(LiveReceptionStatus.PAUSED, live.getStatus())
        assertEquals("CONTACT_SESSION_EXPIRED", live.snapshotState().errorCode)
        assertEquals(0, live.getPendingCount())
        assertEquals(0L, live.currentSessionToken())
        assertEquals(1, live.snapshotState().unconfirmedCountAtInterruption)
        assertSafeGuidancePrompt(live.snapshotState().messageZh, 1)
    }

    @Test
    fun serverRejectionCountsOnceAndDuplicateCallbacksNeverSwallowOrDoubleCount() = runBlocking {
        val rejectionCodes = listOf(
            "CONTACT_VERIFICATION_EXPIRED",
            "CONTACT_VERIFICATION_INVALID",
            "CONTACT_VERIFICATION_NOT_FOUND",
            "STABLE_CONTACT_MISMATCH",
            "BINDING_VERSION_MISMATCH",
        )
        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundWechatId = "wxid_cs_primary_01",
                subscriptionId = "sub_srv_rej",
                bindingVersion = 4,
            )
        )
        val live = WeChatLiveReceptionEngine()
        val overlay = FloatingOverlayCoordinator()
        val initial = listOf(node(10, text = "基线", bounds = intArrayOf(145, 220, 480, 280)))

        var currentRejectCode = ""
        val snapshots = CopyOnWriteArrayList<LiveReceptionStepResult>()
        val coordinator = LiveReceptionFlushCoordinator(
            liveEngine = live,
            isWsOnline = { true },
            pushLiveEvent = {
                JSONObject()
                    .put("ok", false)
                    .put("accepted", false)
                    .put("error_code", currentRejectCode)
            },
            onStateSnapshot = { snap ->
                snapshots.add(snap)
                AgentRuntime.setWechatLiveState(snap)
            },
            onSessionInvalidatedByServer = {},
            onConnectionDropped = {},
            retryDelayMs = 0L,
        )

        for ((idx, code) in rejectionCodes.withIndex()) {
            val baseMs = 12_000_000L + idx * 100_000L
            val v = verifyContact(
                guard, "wxid_cs_primary_01", "服务端拒收客户$idx", "wxid_srv_$idx",
                initial, "cv_srv_$idx", "sub_srv_rej", 4, baseTimeMs = baseMs,
            )
            val enter = chatScreen("服务端拒收客户$idx", initial, nowMs = baseMs + 500L)
            val token = live.enable(enter, guard.onWindowObservation(enter), guard.getActiveVerifiedContact(enter.nowMs), true, true).sessionToken
            val body = initial + listOf(
                node(11, text = "未确认A_$idx", bounds = intArrayOf(145, 310, 500, 360)),
                node(12, text = "未确认B_$idx", bounds = intArrayOf(145, 390, 500, 440)),
            )
            val stepScreen = chatScreen("服务端拒收客户$idx", body, nowMs = baseMs + 1_000L)
            assertEquals(2, live.step(stepScreen, guard.onWindowObservation(stepScreen), guard.getActiveVerifiedContact(stepScreen.nowMs), true, true).newlyQueuedCount)

            currentRejectCode = code
            withTimeout(2_000L) { coordinator.flushSession(token) }

            val firstSnap = live.snapshotState()
            assertEquals(LiveReceptionStatus.PAUSED, firstSnap.status)
            assertEquals(code, firstSnap.errorCode)
            assertEquals(0, firstSnap.pendingCount)
            assertEquals(0L, firstSnap.sessionToken)
            assertEquals(2, firstSnap.unconfirmedCountAtInterruption)
            assertSafeGuidancePrompt(firstSnap.messageZh, 2)

            val render = overlay.onReceptionUpdate(
                title = "接待已暂停",
                subtitle = "${firstSnap.errorCode}: ${firstSnap.messageZh}",
                showBackfillActions = true,
                liveActive = false,
                unconfirmedCountAtInterruption = firstSnap.unconfirmedCountAtInterruption,
            )!!
            assertSafeGuidancePrompt(render.subtitle, 2)

            // Duplicate callbacks after first interruption must NOT swallow prompt or double count
            val dupStep = live.step(
                chatScreen("服务端拒收客户$idx", body, nowMs = baseMs + 1_500L),
                guard.onWindowObservation(chatScreen("服务端拒收客户$idx", body, nowMs = baseMs + 1_500L)),
                guard.getActiveVerifiedContact(baseMs + 1_500L),
                true,
                true,
            )
            assertEquals(code, dupStep.errorCode)
            assertEquals(2, dupStep.unconfirmedCountAtInterruption)
            assertEquals(firstSnap.messageZh, dupStep.messageZh)

            live.onSessionInvalidated("重复失效通知", "LEFT_WECHAT")
            assertEquals(code, live.snapshotState().errorCode)
            assertEquals(2, live.snapshotState().unconfirmedCountAtInterruption)
            assertEquals(firstSnap.messageZh, live.snapshotState().messageZh)

            assertFalse(live.onConnectionStateChanged(true))
            assertEquals(code, live.snapshotState().errorCode)
            assertEquals(2, live.snapshotState().unconfirmedCountAtInterruption)

            assertTrue(
                live.onLivePushOutcome(
                    dedupeKey = "dup_null_token",
                    ack = JSONObject().put("ok", false).put("accepted", false).put("error_code", "CONTACT_VERIFICATION_INVALID"),
                    error = null,
                    expectedSessionToken = null,
                ).staleSessionIgnored
            )
            assertEquals(code, live.snapshotState().errorCode)
            assertEquals(2, live.snapshotState().unconfirmedCountAtInterruption)
        }
    }

    @Test
    fun manualStopNewCustomerDifferentBindingAndTempDisconnectSemantics() = runBlocking {
        val initialSettings = AgentSettings(
            deviceId = "dev_exp_test",
            deviceToken = "tok_dev_exp",
            wechatDualModeSameDevice = true,
            wechatCsCloneSlot = "primary",
            wechatCsBoundName = "客服小助手",
            wechatCsBoundId = "wxid_cs_primary_01",
            wechatCsSubscriptionId = "sub_bind_1",
            wechatCsBindingVersion = 1,
        )
        WeChatIsolationController.clearManagedProfile(settings = initialSettings)
        WeChatIsolationController.syncSettings(initialSettings)
        WeChatIsolationController.disableLiveReception("reset")
        WeChatIsolationController.engine.resetAllVerificationForManagedChange()
        try {

        val initial = listOf(node(10, text = "基线", bounds = intArrayOf(145, 220, 480, 280)))
        val t0 = 20_000_000L
        val vA = verifyContact(
            WeChatIsolationController.engine,
            "wxid_cs_primary_01",
            "客户A",
            "wxid_cust_a",
            initial,
            "cv_ctrl_a",
            "sub_bind_1",
            1,
            baseTimeMs = t0,
        )
        val cA = vA.serverVerifiedAtMs
        val enterA = chatScreen("客户A", initial, nowMs = cA + 200L)
        val enA = WeChatIsolationController.enableLiveReception(
            enterA,
            WeChatIsolationController.engine.onWindowObservation(enterA),
            wsOnline = true,
            screenUnlocked = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, enA.status)

        // Normal temporary disconnect preserves pendingCount and keeps unconfirmedCountAtInterruption == 0
        val offlineBody = initial + listOf(node(11, text = "断网期间消息", bounds = intArrayOf(145, 310, 500, 360)))
        val onlineMsg = chatScreen("客户A", offlineBody, nowMs = cA + 1_000L)
        WeChatIsolationController.onWeChatWindowEvaluated(
            onlineMsg,
            WeChatIsolationController.engine.onWindowObservation(onlineMsg),
            wsOnline = true,
            screenUnlocked = true,
        )
        assertEquals(1, WeChatIsolationController.liveEngine.getPendingCount())
        assertEquals(0, AgentRuntime.wechatLiveInterruptedUnconfirmedCount.value)

        WeChatIsolationController.onConnectionStateChanged(false)
        assertEquals(LiveReceptionStatus.PAUSED, AgentRuntime.wechatLiveStatus.value)
        assertEquals(1, WeChatIsolationController.liveEngine.getPendingCount())
        assertEquals(1, AgentRuntime.wechatLivePendingCount.value)
        assertEquals(0, AgentRuntime.wechatLiveInterruptedUnconfirmedCount.value)
        assertTrue(WeChatIsolationController.liveEngine.currentSessionToken() > 0L)

        WeChatIsolationController.onConnectionStateChanged(true)
        assertEquals(LiveReceptionStatus.ACTIVE, AgentRuntime.wechatLiveStatus.value)
        assertEquals(1, WeChatIsolationController.liveEngine.getPendingCount())
        assertEquals(0, AgentRuntime.wechatLiveInterruptedUnconfirmedCount.value)

        // Now cross 900s expiry
        keepGuardAliveUntil(WeChatIsolationController.engine, "客户A", offlineBody, cA + 1_000L, cA + 899_000L)
        val expScreen = chatScreen("客户A", offlineBody, nowMs = cA + 900_000L)
        WeChatIsolationController.onWeChatWindowEvaluated(
            expScreen,
            WeChatIsolationController.engine.onWindowObservation(expScreen),
            wsOnline = true,
            screenUnlocked = true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, AgentRuntime.wechatLiveStatus.value)
        assertEquals(0, AgentRuntime.wechatLivePendingCount.value)
        assertEquals(1, AgentRuntime.wechatLiveInterruptedUnconfirmedCount.value)
        assertSafeGuidancePrompt(AgentRuntime.wechatLiveStatusText.value, 1)
        assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(cA + 900_000L))

        // 1. Manual stop clears old interrupted count
        val stopped = WeChatIsolationController.disableLiveReception("已手动停止接待当前会话")
        assertEquals(LiveReceptionStatus.IDLE, stopped.status)
        assertEquals(0, stopped.unconfirmedCountAtInterruption)
        assertEquals(0, AgentRuntime.wechatLiveInterruptedUnconfirmedCount.value)

        // 2. Re-trigger interruption on A, then verify new Customer B and start new round -> no old count leaked
        val vA2 = verifyContact(
            WeChatIsolationController.engine,
            "wxid_cs_primary_01",
            "客户A",
            "wxid_cust_a",
            offlineBody,
            "cv_ctrl_a2",
            "sub_bind_1",
            1,
            baseTimeMs = cA + 910_000L,
        )
        val cA2 = vA2.serverVerifiedAtMs
        val enterA2 = chatScreen("客户A", offlineBody, nowMs = cA2 + 200L)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            WeChatIsolationController.enableLiveReception(
                enterA2,
                WeChatIsolationController.engine.onWindowObservation(enterA2),
                wsOnline = true,
                screenUnlocked = true,
            ).status,
        )
        val bodyA2 = offlineBody + listOf(node(12, text = "第二轮未确认", bounds = intArrayOf(145, 390, 500, 440)))
        val msgA2 = chatScreen("客户A", bodyA2, nowMs = cA2 + 1_000L)
        WeChatIsolationController.onWeChatWindowEvaluated(
            msgA2,
            WeChatIsolationController.engine.onWindowObservation(msgA2),
            wsOnline = true,
            screenUnlocked = true,
        )
        assertTrue(
            WeChatIsolationController.liveEngine.onLivePushOutcome(
                dedupeKey = WeChatIsolationController.liveEngine.peekNextPending()!!.dedupeKey,
                ack = JSONObject().put("ok", false).put("accepted", false).put("error_code", "CONTACT_VERIFICATION_NOT_FOUND"),
                error = null,
            ).shouldInvalidateContactSession
        )
        val rejSnap = WeChatIsolationController.liveEngine.snapshotState()
        AgentRuntime.setWechatLiveState(rejSnap)
        assertEquals(1, AgentRuntime.wechatLiveInterruptedUnconfirmedCount.value)

        // Verify Customer B & start new round
        val vB = verifyContact(
            WeChatIsolationController.engine,
            "wxid_cs_primary_01",
            "客户B",
            "wxid_cust_b",
            initial,
            "cv_ctrl_b1",
            "sub_bind_1",
            1,
            baseTimeMs = cA2 + 20_000L,
        )
        val enterB = chatScreen("客户B", initial, nowMs = vB.serverVerifiedAtMs + 200L)
        val enB = WeChatIsolationController.enableLiveReception(
            enterB,
            WeChatIsolationController.engine.onWindowObservation(enterB),
            wsOnline = true,
            screenUnlocked = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, enB.status)
        assertEquals(0, enB.unconfirmedCountAtInterruption)
        assertEquals(0, AgentRuntime.wechatLiveInterruptedUnconfirmedCount.value)

        // 3. Interrupt on B, then switch binding -> old count must not carry to new binding
        val bodyB2 = initial + listOf(node(11, text = "B未确认", bounds = intArrayOf(145, 310, 500, 360)))
        val msgB2 = chatScreen("客户B", bodyB2, nowMs = vB.serverVerifiedAtMs + 1_000L)
        WeChatIsolationController.onWeChatWindowEvaluated(
            msgB2,
            WeChatIsolationController.engine.onWindowObservation(msgB2),
            wsOnline = true,
            screenUnlocked = true,
        )
        WeChatIsolationController.liveEngine.onLivePushOutcome(
            dedupeKey = WeChatIsolationController.liveEngine.peekNextPending()!!.dedupeKey,
            ack = JSONObject().put("ok", false).put("accepted", false).put("error_code", "CONTACT_VERIFICATION_INVALID"),
            error = null,
        )
        AgentRuntime.setWechatLiveState(WeChatIsolationController.liveEngine.snapshotState())
        assertEquals(1, AgentRuntime.wechatLiveInterruptedUnconfirmedCount.value)

        WeChatIsolationController.syncSettings(
            initialSettings.copy(
                wechatCsSubscriptionId = "sub_bind_2",
                wechatCsBindingVersion = 2,
            )
        )
        assertEquals(0, WeChatIsolationController.liveEngine.snapshotState().unconfirmedCountAtInterruption)
        assertEquals(0, AgentRuntime.wechatLiveInterruptedUnconfirmedCount.value)
        } finally {
            WeChatIsolationController.disableLiveReception("cleanup")
            WeChatIsolationController.clearManagedProfile()
        }
    }

    @Test
    fun interruptionPromptAndStateNeverLeakPlaintextIdentityImageQueueOrOldTokens() {
        AgentRuntime.clearLogs()
        val secretPrimary = "wxid_secret_cs_99"
        val secretContactId = "wxid_secret_cust_88"
        val secretName = "敏感客户张三"
        val secretToken = "cv_secret_tok_77"
        val secretSub = "sub_secret_55"
        val secretMsg = "客户银行卡号622200001234"

        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundWechatId = secretPrimary,
                subscriptionId = secretSub,
                bindingVersion = 7,
            )
        )
        val live = WeChatLiveReceptionEngine()
        val overlay = FloatingOverlayCoordinator()
        val initial = listOf(node(10, text = "初始普通句", bounds = intArrayOf(145, 220, 480, 280)))
        val t0 = 30_000_000L
        val v = verifyContact(
            guard, secretPrimary, secretName, secretContactId,
            initial, secretToken, secretSub, 7, baseTimeMs = t0,
        )
        val c = v.serverVerifiedAtMs
        val enter = chatScreen(secretName, initial, nowMs = c + 200L)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            live.enable(enter, guard.onWindowObservation(enter), guard.getActiveVerifiedContact(enter.nowMs), true, true).status,
        )
        guard.setLiveReceptionContinuity(true)
        keepGuardAliveUntil(guard, secretName, initial, c, c + 899_000L)
        val body = initial + listOf(node(11, text = secretMsg, bounds = intArrayOf(145, 310, 600, 360)))
        val msgScreen = chatScreen(secretName, body, nowMs = c + 899_500L)
        assertEquals(1, live.step(msgScreen, guard.onWindowObservation(msgScreen), guard.getActiveVerifiedContact(msgScreen.nowMs), true, true).newlyQueuedCount)

        val expScreen = chatScreen(secretName, body, nowMs = c + 900_000L)
        val expRes = live.step(expScreen, guard.onWindowObservation(expScreen), guard.getActiveVerifiedContact(expScreen.nowMs), true, true)
        val snap = live.snapshotState()
        AgentRuntime.setWechatLiveState(snap)
        val render = overlay.onReceptionUpdate(
            title = "接待已暂停",
            subtitle = "${snap.errorCode}: ${snap.messageZh}",
            showBackfillActions = true,
            liveActive = false,
            unconfirmedCountAtInterruption = snap.unconfirmedCountAtInterruption,
        )!!

        val forbidden = listOf(secretPrimary, secretContactId, secretName, secretToken, secretSub, secretMsg, "622200001234")
        val exposedTexts = listOf(
            expRes.messageZh,
            snap.messageZh,
            AgentRuntime.wechatLiveStatusText.value,
            render.title,
            render.subtitle,
        ) + AgentRuntime.logs.value.map { it.message }
        for (text in exposedTexts) {
            for (secret in forbidden) {
                assertFalse("Leaked $secret in $text", text.contains(secret))
            }
        }

        // Verify no old queue, identity, or token retained in engine
        assertTrue(live.peekAllPending().isEmpty())
        assertNull(live.peekNextPending())
        assertNull(live.peekNextPendingWithToken())
        assertEquals(0L, live.currentSessionToken())
        val idSnap = live.snapshotIdentity()
        assertEquals("", idSnap.primaryWechatId)
        assertEquals("", idSnap.stableContactId)
        assertEquals("", idSnap.serverVerificationId)
        assertEquals("", idSnap.headerTitle)
        assertEquals("", idSnap.subscriptionId)
        assertNull(idSnap.bindingVersion)
        assertNull(guard.getActiveVerifiedContact(c + 900_000L))
    }

    @Test
    fun flushCoordinatorLocalExpiryAndServerRejectionRespectGenerationOnRenewStopLogInterleaveAndSameReasonReInvalidation() = runBlocking {
        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundWechatId = "wxid_cs_primary_01",
                subscriptionId = "sub_gen_guard",
                bindingVersion = 9,
            )
        )
        val live = WeChatLiveReceptionEngine()
        val initial = listOf(node(10, text = "基线消息", bounds = intArrayOf(145, 220, 480, 280)))
        val modes = listOf("local", "localRenew", "localStop", "server", "serverRenew", "serverStop")

        for ((idx, mode) in modes.withIndex()) {
            val baseMs = 40_000_000L + idx * 2_000_000L
            val v1 = verifyContact(
                guard = guard,
                primaryWechatId = "wxid_cs_primary_01",
                chatTitle = "代际客户$mode",
                contactWechatId = "wxid_gen_$idx",
                initialBody = initial,
                serverVerificationId = "cv_gen_${idx}_1",
                subscriptionId = "sub_gen_guard",
                bindingVersion = 9,
                baseTimeMs = baseMs,
            )
            val c1 = v1.serverVerifiedAtMs
            val enter1 = chatScreen("代际客户$mode", initial, nowMs = c1 + 200L)
            val en1 = live.enable(enter1, guard.onWindowObservation(enter1), guard.getActiveVerifiedContact(enter1.nowMs), true, true)
            assertEquals(LiveReceptionStatus.ACTIVE, en1.status)
            val oldToken = en1.sessionToken
            guard.setLiveReceptionContinuity(true)

            val exp = v1.effectiveServerExpiresAtMs()
            keepGuardAliveUntil(guard, "代际客户$mode", initial, c1, exp - 1_000L)
            val body1 = initial + listOf(node(11, text = "代际消息_$mode", bounds = intArrayOf(145, 310, 520, 360)))
            val stepScreen = chatScreen("代际客户$mode", body1, nowMs = exp - 500L)
            assertEquals(1, live.step(stepScreen, guard.onWindowObservation(stepScreen), guard.getActiveVerifiedContact(stepScreen.nowMs), true, true).newlyQueuedCount)

            val isLocal = mode.startsWith("local")
            val pushed = AtomicInteger(0)
            val invalidations = AtomicInteger(0)
            val staleCallbacks = AtomicInteger(0)
            val renewed = AtomicInteger(0)
            var seenUnconfirmed = -1
            var newToken = 0L

            lateinit var coordinator: LiveReceptionFlushCoordinator
            coordinator = LiveReceptionFlushCoordinator(
                liveEngine = live,
                isWsOnline = { true },
                pushLiveEvent = {
                    pushed.incrementAndGet()
                    JSONObject()
                        .put("ok", false)
                        .put("accepted", false)
                        .put("error_code", "CONTACT_VERIFICATION_EXPIRED")
                },
                onStateSnapshot = { snap ->
                    if (snap.status == LiveReceptionStatus.PAUSED) {
                        seenUnconfirmed = snap.unconfirmedCountAtInterruption
                        if (mode.endsWith("Renew")) {
                            val v2 = verifyContact(
                                guard = guard,
                                primaryWechatId = "wxid_cs_primary_01",
                                chatTitle = "代际客户$mode",
                                contactWechatId = "wxid_gen_$idx",
                                initialBody = body1,
                                serverVerificationId = "cv_gen_${idx}_2",
                                subscriptionId = "sub_gen_guard",
                                bindingVersion = 9,
                                baseTimeMs = exp + 2_000L,
                            )
                            val reEnter = chatScreen("代际客户$mode", body1, nowMs = v2.serverVerifiedAtMs + 200L)
                            val fresh = live.enable(
                                reEnter,
                                guard.onWindowObservation(reEnter),
                                guard.getActiveVerifiedContact(reEnter.nowMs),
                                true,
                                true,
                            )
                            assertEquals(LiveReceptionStatus.ACTIVE, fresh.status)
                            assertTrue(fresh.sessionToken > oldToken)
                            guard.setLiveReceptionContinuity(true)
                            newToken = fresh.sessionToken
                            renewed.incrementAndGet()
                            assertEquals(!isLocal, coordinator.isFlushing())
                        } else if (mode.endsWith("Stop")) {
                            live.resetSession("已手动停止接待当前会话")
                        }
                    }
                },
                onSessionInvalidatedByServer = {
                    invalidations.incrementAndGet()
                    if (live.isActive() || live.snapshotState().status == LiveReceptionStatus.IDLE) {
                        staleCallbacks.incrementAndGet()
                    }
                    guard.onScreenLockedOrOff()
                },
                onConnectionDropped = { error("unexpected offline") },
                retryDelayMs = 0L,
                nowMsProvider = { if (isLocal) exp else exp - 1L },
            )

            withTimeout(2_000L) { coordinator.flushSession(oldToken) }
            val endState = live.snapshotState()
            assertEquals(if (isLocal) 0 else 1, pushed.get())
            assertEquals(1, seenUnconfirmed)
            assertEquals(0, live.getPendingCount())
            assertEquals(0, staleCallbacks.get())
            if (mode == "local" || mode == "server") {
                assertEquals(1, invalidations.get())
                assertEquals(LiveReceptionStatus.PAUSED, endState.status)
                assertEquals(1, endState.unconfirmedCountAtInterruption)
                assertNull(guard.getActiveVerifiedContact(exp + 1_000L))
            } else if (mode.endsWith("Renew")) {
                assertEquals(0, invalidations.get())
                assertEquals(1, renewed.get())
                assertEquals(LiveReceptionStatus.ACTIVE, endState.status)
                assertEquals(newToken, endState.sessionToken)
                assertEquals(0, endState.unconfirmedCountAtInterruption)
                assertNotNull(guard.getActiveVerifiedContact(exp + 3_000L))
                live.resetSession("cleanup")
            guard.setLiveReceptionContinuity(false)
            } else {
                assertEquals(0, invalidations.get())
                assertEquals(0, renewed.get())
                assertEquals(LiveReceptionStatus.IDLE, endState.status)
                assertEquals(0, endState.unconfirmedCountAtInterruption)
            }
        }

        // Log callback interleaving (renew, manual stop, and same-reason re-invalidation inside onLog)
        // + duplicate callbacks and same-reason re-invalidation inside onStateSnapshot for both local & server paths.
        val interleaveCases = listOf(
            "local_log_renew",
            "local_log_stop",
            "local_snapshot_same_reason_reinvalidate",
            "local_log_same_reason_reinvalidate",
            "server_log_renew",
            "server_log_stop",
            "server_snapshot_same_reason_reinvalidate",
            "server_log_same_reason_reinvalidate",
            "local_duplicate_callbacks",
        )
        for ((idx, scenario) in interleaveCases.withIndex()) {
            val baseMs = 60_000_000L + idx * 2_000_000L
            val isLocal = scenario.startsWith("local_")
            val v1 = verifyContact(
                guard = guard,
                primaryWechatId = "wxid_cs_primary_01",
                chatTitle = "交错客户$idx",
                contactWechatId = "wxid_inter_$idx",
                initialBody = initial,
                serverVerificationId = "cv_inter_${idx}_1",
                subscriptionId = "sub_gen_guard",
                bindingVersion = 9,
                baseTimeMs = baseMs,
            )
            val c1 = v1.serverVerifiedAtMs
            val exp1 = v1.effectiveServerExpiresAtMs()
            val enter1 = chatScreen("交错客户$idx", initial, nowMs = c1 + 200L)
            val en1 = live.enable(enter1, guard.onWindowObservation(enter1), guard.getActiveVerifiedContact(enter1.nowMs), true, true)
            val token1 = en1.sessionToken
            guard.setLiveReceptionContinuity(true)
            keepGuardAliveUntil(guard, "交错客户$idx", initial, c1, exp1 - 1_000L)
            val body1 = initial + listOf(node(11, text = "交错消息_$idx", bounds = intArrayOf(145, 310, 520, 360)))
            val step1 = chatScreen("交错客户$idx", body1, nowMs = exp1 - 500L)
            assertEquals(1, live.step(step1, guard.onWindowObservation(step1), guard.getActiveVerifiedContact(step1.nowMs), true, true).newlyQueuedCount)

            var clockMs = if (isLocal) exp1 else exp1 - 1L
            val invalidationCalls = AtomicInteger(0)
            val pushed = AtomicInteger(0)
            var handledOnce = false
            lateinit var coordinator: LiveReceptionFlushCoordinator

            fun renewAndOptionallyReInvalidate(sameReasonReInvalidate: Boolean) {
                val v2 = verifyContact(
                    guard = guard,
                    primaryWechatId = "wxid_cs_primary_01",
                    chatTitle = "交错客户$idx",
                    contactWechatId = "wxid_inter_$idx",
                    initialBody = body1,
                    serverVerificationId = "cv_inter_${idx}_2",
                    subscriptionId = "sub_gen_guard",
                    bindingVersion = 9,
                    baseTimeMs = exp1 + 2_000L,
                )
                val enter2 = chatScreen("交错客户$idx", body1, nowMs = v2.serverVerifiedAtMs + 200L)
                val en2 = live.enable(enter2, guard.onWindowObservation(enter2), guard.getActiveVerifiedContact(enter2.nowMs), true, true)
                assertEquals(LiveReceptionStatus.ACTIVE, en2.status)
                guard.setLiveReceptionContinuity(true)
                val token2 = en2.sessionToken
                if (sameReasonReInvalidate) {
                    val exp2 = v2.effectiveServerExpiresAtMs()
                    keepGuardAliveUntil(guard, "交错客户$idx", body1, v2.serverVerifiedAtMs, exp2 - 1_000L)
                    val body2 = body1 + listOf(node(12, text = "二次同因消息_$idx", bounds = intArrayOf(145, 390, 520, 440)))
                    val step2 = chatScreen("交错客户$idx", body2, nowMs = exp2 - 500L)
                    assertEquals(1, live.step(step2, guard.onWindowObservation(step2), guard.getActiveVerifiedContact(step2.nowMs), true, true).newlyQueuedCount)
                    if (isLocal) {
                        clockMs = exp2
                        assertNotNull(live.expireIfReceiptExpired(nowMs = exp2, expectedSessionToken = token2))
                    } else {
                        val pending2 = live.peekNextPending()!!
                        assertTrue(
                            live.onLivePushOutcome(
                                dedupeKey = pending2.dedupeKey,
                                ack = JSONObject().put("ok", false).put("accepted", false).put("error_code", "CONTACT_VERIFICATION_EXPIRED"),
                                error = null,
                                expectedSessionToken = token2,
                            ).shouldInvalidateContactSession
                        )
                    }
                }
            }

            coordinator = LiveReceptionFlushCoordinator(
                liveEngine = live,
                isWsOnline = { true },
                pushLiveEvent = {
                    pushed.incrementAndGet()
                    JSONObject()
                        .put("ok", false)
                        .put("accepted", false)
                        .put("error_code", "CONTACT_VERIFICATION_EXPIRED")
                },
                onStateSnapshot = { snap ->
                    if (!handledOnce && snap.status == LiveReceptionStatus.PAUSED) {
                        when (scenario) {
                            "local_snapshot_same_reason_reinvalidate",
                            "server_snapshot_same_reason_reinvalidate" -> {
                                handledOnce = true
                                renewAndOptionallyReInvalidate(sameReasonReInvalidate = true)
                            }
                            "local_duplicate_callbacks" -> {
                                handledOnce = true
                                // Simulate duplicate/re-entrant calls under callback without deadlock
                                assertNull(live.expireIfReceiptExpired(nowMs = exp1, expectedSessionToken = token1))
                                assertTrue(
                                    live.onLivePushOutcome(
                                        dedupeKey = "dup_key",
                                        ack = JSONObject().put("ok", false).put("accepted", false).put("error_code", "CONTACT_VERIFICATION_EXPIRED"),
                                        error = null,
                                        expectedSessionToken = token1,
                                    ).staleSessionIgnored
                                )
                                live.onSessionInvalidated("重复失效通知", "LEFT_WECHAT")
                                assertNull(coordinator.launchFlush(this, token1))
                            }
                        }
                    }
                },
                onSessionInvalidatedByServer = {
                    invalidationCalls.incrementAndGet()
                    coordinator.cancelActiveFlushes()
                },
                onConnectionDropped = { error("unexpected offline") },
                onLog = { _, _ ->
                    if (!handledOnce) {
                        when (scenario) {
                            "local_log_renew", "server_log_renew" -> {
                                handledOnce = true
                                renewAndOptionallyReInvalidate(sameReasonReInvalidate = false)
                            }
                            "local_log_stop", "server_log_stop" -> {
                                handledOnce = true
                                live.resetSession("日志回调交错手动停接")
                            }
                            "local_log_same_reason_reinvalidate",
                            "server_log_same_reason_reinvalidate" -> {
                                handledOnce = true
                                renewAndOptionallyReInvalidate(sameReasonReInvalidate = true)
                            }
                        }
                    } else if (scenario == "local_duplicate_callbacks") {
                        assertFalse(coordinator.isFlushing())
                    }
                },
                retryDelayMs = 0L,
                nowMsProvider = { clockMs },
            )

            withTimeout(2_000L) { coordinator.flushSession(token1) }
            if (scenario == "local_duplicate_callbacks") {
                // Re-invoking flushSession on the already-invalidated token must be a strict no-op
                withTimeout(2_000L) { coordinator.flushSession(token1) }
                assertEquals(0, pushed.get())
                assertEquals(1, invalidationCalls.get())
                assertEquals(1, live.snapshotState().unconfirmedCountAtInterruption)
                assertEquals("CONTACT_SESSION_EXPIRED", live.snapshotState().errorCode)
            } else {
                assertEquals(if (isLocal) 0 else 1, pushed.get())
                assertEquals(0, invalidationCalls.get())
                if (scenario.endsWith("_renew")) {
                    assertEquals(LiveReceptionStatus.ACTIVE, live.snapshotState().status)
                    assertEquals(0, live.snapshotState().unconfirmedCountAtInterruption)
                    assertTrue(live.currentSessionToken() > token1)
                } else if (scenario.endsWith("_stop")) {
                    assertEquals(LiveReceptionStatus.IDLE, live.snapshotState().status)
                    assertEquals(0, live.snapshotState().unconfirmedCountAtInterruption)
                } else {
                    assertEquals(LiveReceptionStatus.PAUSED, live.snapshotState().status)
                    assertEquals(0L, live.currentSessionToken())
                    assertEquals(1, live.snapshotState().unconfirmedCountAtInterruption)
                }
            }
            live.resetSession("cleanup")
            guard.setLiveReceptionContinuity(false)
        }
    }

    @Test
    fun flushCoordinatorOcrModeSixCasesAndBoundedGenerationDedupe() = runBlocking {
        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundWechatId = "wxid_cs_primary_01",
                subscriptionId = "sub_ocr_gen",
                bindingVersion = 10,
            )
        )
        val live = WeChatLiveReceptionEngine()
        val initial = listOf(node(10, text = "基线", bounds = intArrayOf(145, 220, 480, 280)))
        val ocrBase = listOf(
            OcrLineBlock("OCR代际客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("基线", intArrayOf(150, 220, 400, 265)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val ocrDelta = listOf(
            OcrLineBlock("OCR代际客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("基线", intArrayOf(150, 220, 400, 265)),
            OcrLineBlock("OCR增量消息", intArrayOf(150, 300, 460, 345)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val modes = listOf("local", "localRenew", "localStop", "server", "serverRenew", "serverStop")

        for ((idx, mode) in modes.withIndex()) {
            val baseMs = 90_000_000L + idx * 2_000_000L
            val v1 = verifyContact(
                guard, "wxid_cs_primary_01", "OCR代际客户", "wxid_ocr_gen_$idx",
                initial, "cv_ocr_gen_${idx}_1", "sub_ocr_gen", 10, baseTimeMs = baseMs,
            )
            val c1 = v1.serverVerifiedAtMs
            val exp1 = v1.effectiveServerExpiresAtMs()
            val obs1 = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 101, nowMs = c1 + 200L)
            val en1 = live.enableFromOcr(
                ocrBase, obs1, guard.onWindowObservation(chatScreen("OCR代际客户", initial, nowMs = c1 + 200L)),
                guard.getActiveVerifiedContact(c1 + 200L), true, true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, en1.status)
            val oldToken = en1.sessionToken
            guard.setLiveReceptionContinuity(true)
            keepGuardAliveUntil(guard, "OCR代际客户", initial, c1, exp1 - 1_000L)

            val stepT = exp1 - 500L
            assertEquals(
                1,
                live.stepFromOcr(
                    ocrDelta, obs1.copy(nowMs = stepT),
                    guard.onWindowObservation(chatScreen("OCR代际客户", initial, nowMs = stepT)),
                    guard.getActiveVerifiedContact(stepT), true, true, nowMs = stepT, explicitOneTimeUserConsent = true,
                ).newlyQueuedCount,
            )

            val isLocal = mode.startsWith("local")
            val pushed = AtomicInteger(0)
            val invalidations = AtomicInteger(0)
            val stale = AtomicInteger(0)
            var seenUnconfirmed = -1

            val coordinator = LiveReceptionFlushCoordinator(
                liveEngine = live,
                isWsOnline = { true },
                pushLiveEvent = {
                    pushed.incrementAndGet()
                    JSONObject().put("ok", false).put("accepted", false).put("error_code", "CONTACT_VERIFICATION_EXPIRED")
                },
                onStateSnapshot = { snap ->
                    if (snap.status == LiveReceptionStatus.PAUSED) {
                        seenUnconfirmed = snap.unconfirmedCountAtInterruption
                        if (mode.endsWith("Renew")) {
                            val v2 = verifyContact(
                                guard, "wxid_cs_primary_01", "OCR代际客户", "wxid_ocr_gen_$idx",
                                initial, "cv_ocr_gen_${idx}_2", "sub_ocr_gen", 10, baseTimeMs = exp1 + 2_000L,
                            )
                            val t2 = v2.serverVerifiedAtMs + 200L
                            val fresh = live.enableFromOcr(
                                ocrBase, obs1.copy(nowMs = t2),
                                guard.onWindowObservation(chatScreen("OCR代际客户", initial, nowMs = t2)),
                                guard.getActiveVerifiedContact(t2), true, true, nowMs = t2, explicitOneTimeUserConsent = true,
                            )
                            assertEquals(LiveReceptionStatus.ACTIVE, fresh.status)
                            assertTrue(fresh.sessionToken > oldToken)
                        } else if (mode.endsWith("Stop")) {
                            live.resetSession()
                        }
                    }
                },
                onSessionInvalidatedByServer = {
                    invalidations.incrementAndGet()
                    if (live.isActive() || live.snapshotState().status == LiveReceptionStatus.IDLE) {
                        stale.incrementAndGet()
                    }
                },
                onConnectionDropped = { error("unexpected offline") },
                retryDelayMs = 0L,
                nowMsProvider = { if (isLocal) exp1 else exp1 - 1L },
            )

            withTimeout(2_000L) { coordinator.flushSession(oldToken) }
            val end = live.snapshotState()
            assertEquals(if (isLocal) 0 else 1, pushed.get())
            assertEquals(1, seenUnconfirmed)
            assertEquals(0, live.getPendingCount())
            assertEquals(0, stale.get())
            if (mode == "local" || mode == "server") {
                assertEquals(1, invalidations.get())
                assertEquals(LiveReceptionStatus.PAUSED, end.status)
                assertEquals(1, end.unconfirmedCountAtInterruption)
            } else if (mode.endsWith("Renew")) {
                assertEquals(0, invalidations.get())
                assertEquals(LiveReceptionStatus.ACTIVE, end.status)
                assertEquals(0, end.unconfirmedCountAtInterruption)
            } else {
                assertEquals(0, invalidations.get())
                assertEquals(LiveReceptionStatus.IDLE, end.status)
                assertEquals(0, end.unconfirmedCountAtInterruption)
            }
            live.resetSession("cleanup")
            guard.setLiveReceptionContinuity(false)
        }

        // Verify bounded claimedInvalidations (> 64 sequential sessions) continues working without unbounded growth
        val boundedInvalidations = AtomicInteger(0)
        var boundedClock = 120_000_000L
        val boundedCoord = LiveReceptionFlushCoordinator(
            liveEngine = live,
            isWsOnline = { true },
            pushLiveEvent = { JSONObject().put("ok", true).put("accepted", true) },
            onStateSnapshot = {},
            onSessionInvalidatedByServer = { boundedInvalidations.incrementAndGet() },
            onConnectionDropped = {},
            retryDelayMs = 0L,
            nowMsProvider = { boundedClock },
        )
        for (i in 0 until 70) {
            val baseMs = 120_000_000L + i * 2_000_000L
            boundedClock = baseMs
            val v = verifyContact(
                guard, "wxid_cs_primary_01", "有界客户", "wxid_bound_$i",
                initial, "cv_bound_$i", "sub_ocr_gen", 10, baseTimeMs = baseMs,
            )
            val enter = chatScreen("有界客户", initial, nowMs = v.serverVerifiedAtMs + 200L)
            val en = live.enable(enter, guard.onWindowObservation(enter), guard.getActiveVerifiedContact(enter.nowMs), true, true)
            assertEquals(LiveReceptionStatus.ACTIVE, en.status)
            boundedClock = v.effectiveServerExpiresAtMs()
            withTimeout(2_000L) { boundedCoord.flushSession(en.sessionToken) }
            live.resetSession("cleanup")
        }
        assertEquals(70, boundedInvalidations.get())
    }
}
