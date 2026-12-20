package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.net.WsEventAckProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class WeChatLiveReceptionTest {

    private class SimulatedDeviceWsServer(
        private val expectedToken: String,
        private val onEventPush: (eventType: String, payload: JSONObject) -> Pair<Boolean, JSONObject?>,
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = serverSocket.localPort
        val receivedAuthHeaders = CopyOnWriteArrayList<String>()
        val receivedEvents = CopyOnWriteArrayList<Pair<String, JSONObject>>()

        @Volatile
        private var running = true
        private var workerThread: Thread? = null
        private var activeClientSocket: Socket? = null

        fun start() {
            workerThread = thread(isDaemon = true, name = "sim-ws-server") {
                while (running) {
                    val sock = runCatching { serverSocket.accept() }.getOrNull() ?: break
                    activeClientSocket = sock
                    thread(isDaemon = true, name = "sim-ws-conn") {
                        handleClient(sock)
                    }
                }
            }
        }

        private fun handleClient(sock: Socket) {
            try {
                val input = BufferedInputStream(sock.getInputStream())
                val output = sock.getOutputStream()
                val headers = readHttpHeaders(input)
                val auth = headers["authorization"].orEmpty()
                receivedAuthHeaders.add(auth)
                if (auth != "Bearer $expectedToken") {
                    output.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    output.flush()
                    sock.close()
                    return
                }
                val wsKey = headers["sec-websocket-key"].orEmpty()
                val accept = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1")
                        .digest("${wsKey}258EAFA5-E914-47DA-95CA-C5AB0DC85B11".toByteArray(Charsets.UTF_8))
                )
                val handshake = buildString {
                    append("HTTP/1.1 101 Switching Protocols\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Accept: $accept\r\n\r\n")
                }
                output.write(handshake.toByteArray(Charsets.US_ASCII))
                output.flush()

                while (running && !sock.isClosed) {
                    val text = readWsTextFrame(input) ?: break
                    val frame = JSONObject(text)
                    val id = if (frame.has("id") && !frame.isNull("id")) frame.optString("id") else null
                    val method = frame.optString("method", "")
                    val params = frame.optJSONObject("params") ?: JSONObject()
                    when (method) {
                        "device.register" -> {
                            if (id != null) {
                                val resp = JSONObject()
                                    .put("jsonrpc", "2.0")
                                    .put("id", id)
                                    .put("result", JSONObject().put("ok", true))
                                writeWsTextFrame(output, resp.toString())
                            }
                        }
                        "event.push" -> {
                            val evtType = params.optString("type", "")
                            val payload = params.optJSONObject("payload") ?: JSONObject()
                            receivedEvents.add(evtType to payload)
                            val (sendReply, resultObj) = onEventPush(evtType, payload)
                            if (sendReply && id != null) {
                                val resp = JSONObject()
                                    .put("jsonrpc", "2.0")
                                    .put("id", id)
                                if (resultObj != null) {
                                    resp.put("result", resultObj)
                                }
                                writeWsTextFrame(output, resp.toString())
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { sock.close() }
            }
        }

        private fun readHttpHeaders(input: InputStream): Map<String, String> {
            val buf = ByteArrayOutputStream()
            var state = 0
            while (true) {
                val b = input.read()
                if (b < 0) break
                buf.write(b)
                state = when {
                    state == 0 && b == '\r'.code -> 1
                    state == 1 && b == '\n'.code -> 2
                    state == 2 && b == '\r'.code -> 3
                    state == 3 && b == '\n'.code -> break
                    else -> 0
                }
            }
            val lines = buf.toString(Charsets.US_ASCII.name()).split("\r\n")
            val map = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    map[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }
            return map
        }

        private fun readWsTextFrame(input: InputStream): String? {
            val b0 = input.read()
            if (b0 < 0) return null
            val b1 = input.read()
            if (b1 < 0) return null
            val opcode = b0 and 0x0F
            if (opcode == 0x8) return null
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                val hi = input.read()
                val lo = input.read()
                if (hi < 0 || lo < 0) return null
                len = ((hi shl 8) or lo).toLong()
            } else if (len == 127L) {
                var acc = 0L
                for (i in 0 until 8) {
                    val v = input.read()
                    if (v < 0) return null
                    acc = (acc shl 8) or v.toLong()
                }
                len = acc
            }
            val mask = if (masked) ByteArray(4) { input.read().toByte() } else null
            val payload = ByteArray(len.toInt())
            var read = 0
            while (read < payload.size) {
                val n = input.read(payload, read, payload.size - read)
                if (n < 0) return null
                read += n
            }
            if (mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
            }
            return String(payload, Charsets.UTF_8)
        }

        @Synchronized
        private fun writeWsTextFrame(output: OutputStream, text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val header = ByteArrayOutputStream()
            header.write(0x81)
            when {
                bytes.size < 126 -> header.write(bytes.size)
                bytes.size <= 65535 -> {
                    header.write(126)
                    header.write((bytes.size shr 8) and 0xFF)
                    header.write(bytes.size and 0xFF)
                }
                else -> {
                    header.write(127)
                    val len = bytes.size.toLong()
                    for (shift in 56 downTo 0 step 8) {
                        header.write(((len shr shift) and 0xFFL).toInt())
                    }
                }
            }
            output.write(header.toByteArray())
            output.write(bytes)
            output.flush()
        }

        override fun close() {
            running = false
            runCatching { activeClientSocket?.close() }
            runCatching { serverSocket.close() }
        }
    }

    private class TestWsTransport(
        private val port: Int,
        private val deviceId: String,
        private val token: String,
    ) : Closeable {
        private val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        private val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
        private val ready = CompletableDeferred<Unit>()
        @Volatile
        private var ws: WebSocket? = null

        suspend fun connectAndRegister() {
            val req = Request.Builder()
                .url("ws://127.0.0.1:$port/ws/v1/device?device_id=$deviceId")
                .addHeader("Authorization", "Bearer $token")
                .build()
            ws = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val reg = JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", "reg_1")
                        .put("method", "device.register")
                        .put("params", JSONObject().put("device_id", deviceId))
                    webSocket.send(reg.toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val obj = JSONObject(text)
                    val id = obj.optString("id", "")
                    if (id == "reg_1") {
                        ready.complete(Unit)
                        return
                    }
                    pending.remove(id)?.complete(obj)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!ready.isCompleted) ready.completeExceptionally(t)
                    pending.keys.forEach { k -> pending.remove(k)?.completeExceptionally(t) }
                }
            })
            withTimeout(5_000L) { ready.await() }
        }

        suspend fun pushEventWithAck(
            reqId: String,
            eventType: String,
            payload: JSONObject,
            timeoutMs: Long = 3_000L,
        ): JSONObject {
            val active = ws ?: throw IllegalStateException("WS disconnected")
            val frame = WsEventAckProtocol.buildEventPushFrame(reqId, eventType, payload)
            return WsEventAckProtocol.awaitAck(
                pendingMap = pending,
                reqId = reqId,
                timeoutMs = timeoutMs,
                sendFrame = { active.send(frame.toString()) },
            )
        }

        override fun close() {
            runCatching { ws?.close(1000, "test done") }
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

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
        osMatch: Boolean? = null,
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
            osWindowUserMatchPrimary = osMatch,
            nowMs = nowMs,
        )
    }

    private fun verifyThroughContinuousFlow(
        guard: WeChatGuardEngine,
        role: ContactVerificationRole,
        primaryWechatId: String,
        chatTitle: String,
        contactWechatId: String,
        initialBody: List<UiNodeSummary>,
        pairingCode: String = "",
        windowId: Int = 101,
        baseTimeMs: Long = 1_766_220_000_000L,
    ): ContactVerificationResult {
        guard.startContactVerificationFlow(
            role = role,
            targetDisplayName = "",
            pairingCode = pairingCode,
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
        return guard.stepContactVerification(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".plugin.profile.ui.ContactInfoUI",
                windowId = windowId,
                nodeCount = 5,
                nodes = profileNodes(chatTitle, contactWechatId),
                nowMs = baseTimeMs + 300L,
            )
        )
    }

    @Test
    fun customerAndOperatorLiveReceptionVerifyFlowAndFullWireContract() = runBlocking {
        val server = SimulatedDeviceWsServer(expectedToken = "tok_test_123") { evtType, _ ->
            when (evtType) {
                "WECHAT_CONTACT_VERIFIED" -> true to JSONObject()
                    .put("ok", true)
                    .put("accepted", true)
                    .put("contact_verification_id", "cv_srv_9001")
                    .put("subscription_id", "sub_srv_77")
                    .put("binding_version", 4)
                "WECHAT_CHAT_LIVE" -> true to JSONObject()
                    .put("ok", true)
                    .put("accepted", true)
                else -> true to JSONObject().put("ok", true)
            }
        }
        server.start()
        val transport = TestWsTransport(server.port, "dev_test_1", "tok_test_123")
        try {
            transport.connectAndRegister()
            assertEquals("Bearer tok_test_123", server.receivedAuthHeaders.first())

            val guard = WeChatGuardEngine(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    boundAccountName = "客服小助手",
                    boundWechatId = "wxid_cs_primary_01",
                )
            )
            val live = WeChatLiveReceptionEngine()

            val initialCustomerBody = listOf(
                node(10, text = "14:20", bounds = intArrayOf(430, 175, 570, 215)),
                node(11, text = "历史问题1", bounds = intArrayOf(145, 240, 620, 310)),
                node(12, text = "历史客服回复", bounds = intArrayOf(320, 340, 860, 410)),
            )
            val custVerify = verifyThroughContinuousFlow(
                guard = guard,
                role = ContactVerificationRole.CUSTOMER,
                primaryWechatId = "wxid_cs_primary_01",
                chatTitle = "林女士",
                contactWechatId = "wxid_lin_88",
                initialBody = initialCustomerBody,
            )
            assertTrue(custVerify.ok)
            val ackCust = transport.pushEventWithAck("req_v_1", "WECHAT_CONTACT_VERIFIED", custVerify.eventPayload!!)
            val evalCust = WeChatLiveReceptionEngine.evaluateContactVerifyAck(ackCust, null)
            assertTrue(evalCust.ok)
            val confirmedCust = guard.confirmServerContactVerification(
                localVerificationId = custVerify.session!!.verificationId,
                serverVerificationId = evalCust.contactVerificationId,
                subscriptionId = evalCust.subscriptionId,
                bindingVersion = evalCust.bindingVersion,
            )
            assertNotNull(confirmedCust)

            val returnInput = chatScreen("林女士", initialCustomerBody, nowMs = 1_766_220_000_500L)
            val returnDecision = guard.onWindowObservation(returnInput)
            val enabled = live.enable(
                input = returnInput,
                guardDecision = returnDecision,
                contactSession = guard.getActiveVerifiedContact(returnInput.nowMs),
                wsOnline = true,
                screenUnlocked = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, enabled.status)
            assertEquals(0, enabled.newlyQueuedCount)
            assertNull(live.peekNextPending())

            val liveBody = initialCustomerBody + listOf(
                node(13, desc = "林女士头像", cls = "ImageView", bounds = intArrayOf(25, 440, 120, 520)),
                node(14, text = "请问今天能顺丰发货吗", bounds = intArrayOf(145, 440, 680, 520)),
                node(15, text = "可以的，今天发出", bounds = intArrayOf(320, 550, 860, 620)),
                node(16, text = "位置偏移有歧义气泡", bounds = intArrayOf(260, 640, 680, 710)),
            )
            val nextInput = chatScreen("林女士", liveBody, nowMs = 1_766_220_005_000L)
            val nextDecision = guard.onWindowObservation(nextInput)
            val stepRes = live.step(
                input = nextInput,
                guardDecision = nextDecision,
                contactSession = guard.getActiveVerifiedContact(nextInput.nowMs),
                wsOnline = true,
                screenUnlocked = true,
            )
            assertEquals(1, stepRes.newlyQueuedCount)
            val msg = live.peekNextPending()!!
            val ackLive = transport.pushEventWithAck("req_l_1", "WECHAT_CHAT_LIVE", msg.toWirePayload())
            val evalLive = live.onLivePushOutcome(msg.dedupeKey, ackLive, null)
            assertTrue(evalLive.accepted)
            assertEquals(0, live.getPendingCount())
            assertEquals(1, live.getDeliveredCount())

            val sentLive = server.receivedEvents.last { it.first == "WECHAT_CHAT_LIVE" }.second
            assertEquals("sub_srv_77", sentLive.getString("subscription_id"))
            assertEquals(4, sentLive.getInt("binding_version"))
            assertEquals("wxid_cs_primary_01", sentLive.getString("verified_wechat_id"))
            assertEquals("primary", sentLive.getString("wechat_clone_slot"))
            assertEquals(0, sentLive.getInt("android_user_id"))
            assertTrue(sentLive.getBoolean("stable_contact_id_verified"))
            assertEquals("verified_device", sentLive.getString("identity_confidence"))
            assertEquals("wxid_lin_88", sentLive.getString("stable_contact_id"))
            assertEquals("customer", sentLive.getString("role"))
            assertEquals("林女士", sentLive.getString("observed_header_title"))
            assertEquals("a11y_verified_live_chat", sentLive.getString("source_proof"))
            assertEquals("请问今天能顺丰发货吗", sentLive.getString("content_text"))
            assertEquals("inbound", sentLive.getString("direction"))
            assertFalse(sentLive.getBoolean("is_group"))
            assertEquals("cv_srv_9001", sentLive.getString("contact_verification_id"))
            assertTrue(sentLive.getString("source_msg_id").isNotBlank())
            assertTrue(sentLive.getString("dedupe_key").isNotBlank())
            val parsedInstant = Instant.parse(sentLive.getString("occurred_at"))
            assertEquals(1_766_220_005_000L, parsedInstant.toEpochMilli())

            live.resetSession()
            val mgrBody = listOf(node(10, text = "绑定 AB12CD", bounds = intArrayOf(145, 240, 560, 310)))
            val mgrVerify = verifyThroughContinuousFlow(
                guard = guard,
                role = ContactVerificationRole.MANAGER,
                primaryWechatId = "wxid_cs_primary_01",
                chatTitle = "王经理",
                contactWechatId = "wxid_wang_mgr",
                initialBody = mgrBody,
                pairingCode = "AB12CD",
                baseTimeMs = 1_766_220_100_000L,
            )
            assertTrue(mgrVerify.ok)
            val ackMgr = transport.pushEventWithAck("req_v_2", "WECHAT_CONTACT_VERIFIED", mgrVerify.eventPayload!!)
            val evalMgr = WeChatLiveReceptionEngine.evaluateContactVerifyAck(ackMgr, null)
            guard.confirmServerContactVerification(
                mgrVerify.session!!.verificationId,
                evalMgr.contactVerificationId,
                evalMgr.subscriptionId,
                evalMgr.bindingVersion,
            )
            val mgrReturn = chatScreen("王经理", mgrBody, nowMs = 1_766_220_100_500L)
            val mgrDec = guard.onWindowObservation(mgrReturn)
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                live.enable(mgrReturn, mgrDec, guard.getActiveVerifiedContact(mgrReturn.nowMs), true, true).status
            )
            val mgrNext = chatScreen(
                "王经理",
                mgrBody + listOf(node(11, text = "接管当前客户", bounds = intArrayOf(145, 340, 560, 410))),
                nowMs = 1_766_220_102_000L,
            )
            val mgrStep = live.step(
                mgrNext,
                guard.onWindowObservation(mgrNext),
                guard.getActiveVerifiedContact(mgrNext.nowMs),
                true,
                true,
            )
            assertEquals(1, mgrStep.newlyQueuedCount)
            val mgrMsg = live.peekNextPending()!!
            assertEquals("operator", mgrMsg.toWirePayload().getString("role"))
        } finally {
            transport.close()
            server.close()
        }
    }

    @Test
    fun missingBindingVersionIsNotFabricatedWhenAbsentInConfigAndVerifyAck() {
        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundWechatId = "wxid_cs_primary_01",
                subscriptionId = "",
                bindingVersion = null,
            )
        )
        val live = WeChatLiveReceptionEngine()
        val initialBody = listOf(node(10, text = "旧消息", bounds = intArrayOf(145, 240, 500, 310)))
        val verifyRes = verifyThroughContinuousFlow(
            guard = guard,
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_primary_01",
            chatTitle = "赵先生",
            contactWechatId = "wxid_zhao_99",
            initialBody = initialBody,
        )
        assertTrue(verifyRes.ok)
        val ackWithoutVer = JSONObject()
            .put("ok", true)
            .put("accepted", true)
            .put("contact_verification_id", "cv_no_ver")
        val eval = WeChatLiveReceptionEngine.evaluateContactVerifyAck(ackWithoutVer, null)
        assertTrue(eval.ok)
        assertNull(eval.bindingVersion)
        guard.confirmServerContactVerification(
            verifyRes.session!!.verificationId,
            eval.contactVerificationId,
            eval.subscriptionId,
            eval.bindingVersion,
        )

        val enter = chatScreen("赵先生", initialBody, nowMs = 1_766_220_000_500L)
        live.enable(enter, guard.onWindowObservation(enter), guard.getActiveVerifiedContact(enter.nowMs), true, true)
        val next = chatScreen(
            "赵先生",
            initialBody + listOf(node(11, text = "新来信", bounds = intArrayOf(145, 340, 500, 410))),
            nowMs = 1_766_220_001_000L,
        )
        live.step(next, guard.onWindowObservation(next), guard.getActiveVerifiedContact(next.nowMs), true, true)
        val payload = live.peekNextPending()!!.toWirePayload()
        assertFalse(payload.has("binding_version"))
        assertFalse(payload.has("subscription_id"))
        assertEquals("cv_no_ver", payload.getString("contact_verification_id"))
    }

    @Test
    fun scrollUpHistoryAndDuplicateLiveMessagesHandledDeterministically() {
        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundWechatId = "wxid_cs_primary_01",
                subscriptionId = "sub_1",
                bindingVersion = 2,
            )
        )
        val live = WeChatLiveReceptionEngine()
        val initial = listOf(
            node(10, text = "14:20", bounds = intArrayOf(430, 175, 570, 215)),
            node(11, text = "你好", bounds = intArrayOf(145, 240, 480, 310)),
            node(12, text = "在吗", bounds = intArrayOf(145, 340, 480, 410)),
        )
        val vRes = verifyThroughContinuousFlow(
            guard = guard,
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_primary_01",
            chatTitle = "周女士",
            contactWechatId = "wxid_zhou_1",
            initialBody = initial,
        )
        guard.confirmServerContactVerification(vRes.session!!.verificationId, "cv_scroll_1", "sub_1", 2)
        val enter = chatScreen("周女士", initial, nowMs = 1_766_220_000_500L)
        live.enable(enter, guard.onWindowObservation(enter), guard.getActiveVerifiedContact(enter.nowMs), true, true)

        live.onScrollEvent(scrolledUp = true, nowMs = 1_766_220_001_000L)
        val scrolledUpBody = listOf(
            node(8, text = "昨天", bounds = intArrayOf(430, 175, 570, 215)),
            node(9, text = "很早以前的老消息", bounds = intArrayOf(145, 240, 620, 310)),
            node(10, text = "14:20", bounds = intArrayOf(430, 340, 570, 380)),
            node(11, text = "你好", bounds = intArrayOf(145, 400, 480, 470)),
        )
        val upInput = chatScreen("周女士", scrolledUpBody, nowMs = 1_766_220_001_200L)
        val upStep = live.step(upInput, guard.onWindowObservation(upInput), guard.getActiveVerifiedContact(upInput.nowMs), true, true)
        assertEquals(0, upStep.newlyQueuedCount)
        assertEquals(0, live.getPendingCount())
        assertEquals(LiveReceptionStatus.PAUSED, upStep.status)
        assertEquals("LIVE_ANCHOR_LOST", upStep.errorCode)
        assertTrue(upStep.messageZh.contains("重新核对"))
        assertTrue(upStep.messageZh.contains("补收"))

        val reEnter = chatScreen("周女士", initial, nowMs = 1_766_220_003_000L)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            live.enable(reEnter, guard.onWindowObservation(reEnter), guard.getActiveVerifiedContact(reEnter.nowMs), true, true).status
        )

        val duplicateBody = listOf(
            node(11, text = "你好", bounds = intArrayOf(145, 240, 480, 310)),
            node(12, text = "在吗", bounds = intArrayOf(145, 340, 480, 410)),
            node(13, text = "在吗", bounds = intArrayOf(145, 440, 480, 510)),
        )
        val dupInput = chatScreen("周女士", duplicateBody, nowMs = 1_766_220_005_000L)
        val dupStep = live.step(dupInput, guard.onWindowObservation(dupInput), guard.getActiveVerifiedContact(dupInput.nowMs), true, true)
        assertEquals(1, dupStep.newlyQueuedCount)
        val firstNew = live.peekNextPending()!!
        assertEquals("在吗", firstNew.contentText)
        assertTrue(live.onLivePushOutcome(firstNew.dedupeKey, JSONObject().put("ok", true).put("accepted", true), null).accepted)

        val secondDuplicateBody = duplicateBody + listOf(
            node(14, text = "在吗", bounds = intArrayOf(145, 540, 480, 610)),
        )
        val dup2Input = chatScreen("周女士", secondDuplicateBody, nowMs = 1_766_220_008_000L)
        val dup2Step = live.step(dup2Input, guard.onWindowObservation(dup2Input), guard.getActiveVerifiedContact(dup2Input.nowMs), true, true)
        assertEquals(1, dup2Step.newlyQueuedCount)
        val secondNew = live.peekNextPending()!!
        assertEquals("在吗", secondNew.contentText)
        assertNotEquals(firstNew.sourceMsgId, secondNew.sourceMsgId)
        assertNotEquals(firstNew.dedupeKey, secondNew.dedupeKey)
    }

    @Test
    fun scrollUpWithSameTextTailAnchorPausesExplicitlyWithoutPushingHistory() {
        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundWechatId = "wxid_cs_primary_01",
                subscriptionId = "sub_1",
                bindingVersion = 2,
            )
        )
        val live = WeChatLiveReceptionEngine()
        val initial = listOf(
            node(10, text = "14:20", bounds = intArrayOf(430, 175, 570, 215)),
            node(11, text = "你好", bounds = intArrayOf(145, 240, 480, 310)),
            node(12, text = "在吗", bounds = intArrayOf(145, 340, 480, 410)),
        )
        val vRes = verifyThroughContinuousFlow(
            guard = guard,
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_primary_01",
            chatTitle = "周女士",
            contactWechatId = "wxid_zhou_1",
            initialBody = initial,
        )
        guard.confirmServerContactVerification(vRes.session!!.verificationId, "cv_scroll_same", "sub_1", 2)
        val enter = chatScreen("周女士", initial, nowMs = 1_766_220_000_500L)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            live.enable(enter, guard.onWindowObservation(enter), guard.getActiveVerifiedContact(enter.nowMs), true, true).status
        )

        live.onScrollEvent(scrolledUp = true, nowMs = 1_766_220_001_000L)
        val scrolledSameTailAtTop = listOf(
            node(8, text = "在吗", bounds = intArrayOf(145, 220, 480, 290)),
            node(9, text = "昨天旧消息1", bounds = intArrayOf(145, 320, 560, 390)),
            node(10, text = "昨天旧消息2", bounds = intArrayOf(145, 420, 560, 490)),
        )
        val upSameTailInput = chatScreen("周女士", scrolledSameTailAtTop, nowMs = 1_766_220_001_300L)
        val upSameTailStep = live.step(
            upSameTailInput,
            guard.onWindowObservation(upSameTailInput),
            guard.getActiveVerifiedContact(upSameTailInput.nowMs),
            true,
            true,
        )
        assertEquals(0, upSameTailStep.newlyQueuedCount)
        assertEquals(0, live.getPendingCount())
        assertEquals(LiveReceptionStatus.PAUSED, upSameTailStep.status)
        assertEquals("LIVE_ANCHOR_LOST", upSameTailStep.errorCode)
        assertTrue(upSameTailStep.messageZh.contains("重新核对"))
        assertTrue(upSameTailStep.messageZh.contains("补收"))

        live.enable(enter, guard.onWindowObservation(enter), guard.getActiveVerifiedContact(enter.nowMs), true, true)
        val shiftedMiddleSameTail = listOf(
            node(7, text = "昨天", bounds = intArrayOf(430, 175, 570, 215)),
            node(8, text = "在吗", bounds = intArrayOf(145, 240, 480, 310)),
            node(9, text = "昨天旧消息1", bounds = intArrayOf(145, 340, 560, 410)),
        )
        val shiftedInput = chatScreen("周女士", shiftedMiddleSameTail, nowMs = 1_766_220_005_000L)
        val shiftedStep = live.step(
            shiftedInput,
            guard.onWindowObservation(shiftedInput),
            guard.getActiveVerifiedContact(shiftedInput.nowMs),
            true,
            true,
        )
        assertEquals(0, shiftedStep.newlyQueuedCount)
        assertEquals(0, live.getPendingCount())
        assertEquals(LiveReceptionStatus.PAUSED, shiftedStep.status)
        assertEquals("LIVE_ANCHOR_LOST", shiftedStep.errorCode)
    }

    @Test
    fun unconfirmedAckOrOldServerNeverFalselySucceedsAndRetriesWithSameEventId() = runBlocking {
        var mode = "old_empty_result"
        val server = SimulatedDeviceWsServer(expectedToken = "tok_retry") { evtType, _ ->
            when (evtType) {
                "WECHAT_CONTACT_VERIFIED" -> when (mode) {
                    "old_empty_result" -> true to null
                    "old_verify_no_id" -> true to JSONObject().put("ok", true)
                    else -> true to JSONObject()
                        .put("ok", true)
                        .put("accepted", true)
                        .put("contact_verification_id", "cv_retry_1")
                        .put("subscription_id", "sub_r")
                        .put("binding_version", 3)
                }
                "WECHAT_CHAT_LIVE" -> when (mode) {
                    "old_live_no_accepted" -> true to JSONObject().put("ok", true)
                    "rejected_accepted_false" -> true to JSONObject().put("ok", true).put("accepted", false).put("error_detail", "暂不可入库")
                    else -> true to JSONObject().put("ok", true).put("accepted", true)
                }
                else -> true to JSONObject().put("ok", true)
            }
        }
        server.start()
        val transport = TestWsTransport(server.port, "dev_retry", "tok_retry")
        try {
            transport.connectAndRegister()
            val guard = WeChatGuardEngine(WeChatIsolationConfig(sameDeviceDualMode = true, boundWechatId = "wxid_cs_primary_01"))
            val live = WeChatLiveReceptionEngine()
            val initial = listOf(node(10, text = "你好", bounds = intArrayOf(145, 240, 480, 310)))
            val vRes = verifyThroughContinuousFlow(
                guard = guard,
                role = ContactVerificationRole.CUSTOMER,
                primaryWechatId = "wxid_cs_primary_01",
                chatTitle = "钱先生",
                contactWechatId = "wxid_qian_1",
                initialBody = initial,
            )
            assertTrue(vRes.ok)

            val oldVerifyFailure = runCatching {
                transport.pushEventWithAck("req_old_1", "WECHAT_CONTACT_VERIFIED", vRes.eventPayload!!)
            }.exceptionOrNull()
            val oldVerifyEval = WeChatLiveReceptionEngine.evaluateContactVerifyAck(null, oldVerifyFailure)
            assertFalse(oldVerifyEval.ok)

            mode = "old_verify_no_id"
            val noIdAck = transport.pushEventWithAck("req_old_2", "WECHAT_CONTACT_VERIFIED", vRes.eventPayload!!)
            val noIdEval = WeChatLiveReceptionEngine.evaluateContactVerifyAck(noIdAck, null)
            assertFalse(noIdEval.ok)
            assertEquals("CONTACT_VERIFICATION_ID_MISSING", noIdEval.errorCode)

            val blockedBeforeConfirm = live.enable(
                chatScreen("钱先生", initial, nowMs = 1_766_220_000_500L),
                guard.onWindowObservation(chatScreen("钱先生", initial, nowMs = 1_766_220_000_500L)),
                guard.getActiveVerifiedContact(1_766_220_000_500L),
                true,
                true,
            )
            assertEquals(LiveReceptionStatus.IDLE, blockedBeforeConfirm.status)

            mode = "ready"
            val goodVerifyAck = transport.pushEventWithAck("req_ok_v", "WECHAT_CONTACT_VERIFIED", vRes.eventPayload!!)
            val goodVerifyEval = WeChatLiveReceptionEngine.evaluateContactVerifyAck(goodVerifyAck, null)
            assertTrue(goodVerifyEval.ok)
            guard.confirmServerContactVerification(
                vRes.session!!.verificationId,
                goodVerifyEval.contactVerificationId,
                goodVerifyEval.subscriptionId,
                goodVerifyEval.bindingVersion,
            )
            val enter = chatScreen("钱先生", initial, nowMs = 1_766_220_000_600L)
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                live.enable(enter, guard.onWindowObservation(enter), guard.getActiveVerifiedContact(enter.nowMs), true, true).status
            )

            val next = chatScreen(
                "钱先生",
                initial + listOf(node(11, text = "我要下单", bounds = intArrayOf(145, 340, 480, 410))),
                nowMs = 1_766_220_002_000L,
            )
            live.step(next, guard.onWindowObservation(next), guard.getActiveVerifiedContact(next.nowMs), true, true)
            val originalMsg = live.peekNextPending()!!

            mode = "old_live_no_accepted"
            val noAccAck = transport.pushEventWithAck("req_live_1", "WECHAT_CHAT_LIVE", originalMsg.toWirePayload())
            val noAccEval = live.onLivePushOutcome(originalMsg.dedupeKey, noAccAck, null)
            assertFalse(noAccEval.accepted)
            assertTrue(noAccEval.recoverableHintZh.contains("未确认接收"))
            assertEquals(1, live.getPendingCount())
            assertEquals(0, live.getDeliveredCount())

            mode = "rejected_accepted_false"
            val retryMsg1 = live.peekNextPending()!!
            assertEquals(originalMsg.sourceMsgId, retryMsg1.sourceMsgId)
            assertEquals(originalMsg.dedupeKey, retryMsg1.dedupeKey)
            assertEquals(originalMsg.occurredAtIso, retryMsg1.occurredAtIso)
            val rejAck = transport.pushEventWithAck("req_live_2", "WECHAT_CHAT_LIVE", retryMsg1.toWirePayload())
            val rejEval = live.onLivePushOutcome(retryMsg1.dedupeKey, rejAck, null)
            assertFalse(rejEval.accepted)
            assertEquals(1, live.getPendingCount())

            mode = "ready"
            val retryMsg2 = live.peekNextPending()!!
            assertEquals(originalMsg.sourceMsgId, retryMsg2.sourceMsgId)
            assertEquals(originalMsg.dedupeKey, retryMsg2.dedupeKey)
            val okAck = transport.pushEventWithAck("req_live_3", "WECHAT_CHAT_LIVE", retryMsg2.toWirePayload())
            val okEval = live.onLivePushOutcome(retryMsg2.dedupeKey, okAck, null)
            assertTrue(okEval.accepted)
            assertEquals(0, live.getPendingCount())
            assertEquals(1, live.getDeliveredCount())

            val liveAttempts = server.receivedEvents.filter { it.first == "WECHAT_CHAT_LIVE" }.map { it.second }
            assertEquals(3, liveAttempts.size)
            assertEquals(1, liveAttempts.map { it.getString("source_msg_id") }.distinct().size)
            assertEquals(1, liveAttempts.map { it.getString("dedupe_key") }.distinct().size)
        } finally {
            transport.close()
            server.close()
        }
    }

    @Test
    fun leavingVerifiedChatDestroysContactSessionAndBlocksCachedTitleCollision() {
        val guard = WeChatGuardEngine(WeChatIsolationConfig(sameDeviceDualMode = true, boundWechatId = "wxid_cs_primary_01"))
        val live = WeChatLiveReceptionEngine()
        val initial = listOf(node(10, text = "原张三消息", bounds = intArrayOf(145, 240, 520, 310)))
        val vRes = verifyThroughContinuousFlow(
            guard = guard,
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_primary_01",
            chatTitle = "张三",
            contactWechatId = "wxid_zhang_real_1",
            initialBody = initial,
        )
        guard.confirmServerContactVerification(vRes.session!!.verificationId, "cv_zhang_1", "sub_1", 1)

        val enter = chatScreen("张三", initial, nowMs = 1_766_220_000_500L)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            live.enable(enter, guard.onWindowObservation(enter), guard.getActiveVerifiedContact(enter.nowMs), true, true).status
        )

        val homeListNodes = listOf(
            node(1, text = "微信", bounds = intArrayOf(40, 880, 220, 960)),
            node(2, text = "通讯录", bounds = intArrayOf(280, 880, 460, 960)),
            node(3, text = "发现", bounds = intArrayOf(520, 880, 700, 960)),
            node(4, text = "我", bounds = intArrayOf(760, 880, 940, 960)),
        )
        val homeObs = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            windowId = 101,
            nodeCount = homeListNodes.size,
            nodes = homeListNodes,
            nowMs = 1_766_220_001_000L,
        )
        val homeDecision = guard.onWindowObservation(homeObs)
        val homeStep = live.step(homeObs, homeDecision, guard.getActiveVerifiedContact(homeObs.nowMs), true, true)
        assertEquals(LiveReceptionStatus.PAUSED, homeStep.status)
        assertTrue(homeStep.contactSessionInvalidated)
        assertNull(guard.getActiveVerifiedContact(homeObs.nowMs))

        val imposterBody = listOf(node(10, text = "同名冒充者新消息", bounds = intArrayOf(145, 240, 620, 310)))
        val imposterInput = chatScreen("张三", imposterBody, nowMs = 1_766_220_002_000L)
        val imposterDec = guard.onWindowObservation(imposterInput)
        assertNull(guard.getActiveVerifiedContact(imposterInput.nowMs))
        val reEnable = live.enable(imposterInput, imposterDec, guard.getActiveVerifiedContact(imposterInput.nowMs), true, true)
        assertEquals(LiveReceptionStatus.IDLE, reEnable.status)
        assertEquals("CONTACT_UNVERIFIED", reEnable.errorCode)
    }

    @Test
    fun cloneWindowChooserGroupWindowSwitchOfflineAndLockscreenPauseAndDestroySession() {
        val guard = WeChatGuardEngine(WeChatIsolationConfig(sameDeviceDualMode = true, boundWechatId = "wxid_cs_primary_01"))
        val live = WeChatLiveReceptionEngine()
        val initial = listOf(node(10, text = "你好", bounds = intArrayOf(145, 240, 460, 310)))

        fun prepareActive(baseMs: Long, winId: Int = 101) {
            val vRes = verifyThroughContinuousFlow(
                guard = guard,
                role = ContactVerificationRole.CUSTOMER,
                primaryWechatId = "wxid_cs_primary_01",
                chatTitle = "李女士",
                contactWechatId = "wxid_li_2",
                initialBody = initial,
                windowId = winId,
                baseTimeMs = baseMs,
            )
            guard.confirmServerContactVerification(vRes.session!!.verificationId, "cv_$baseMs", "sub_1", 1)
            val enter = chatScreen("李女士", initial, windowId = winId, nowMs = baseMs + 500L)
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                live.enable(enter, guard.onWindowObservation(enter), guard.getActiveVerifiedContact(enter.nowMs), true, true).status
            )
        }

        prepareActive(1_000_000L)
        val offlineInput = chatScreen(
            "李女士",
            initial + listOf(node(11, text = "离线时到来的消息", bounds = intArrayOf(145, 340, 620, 410))),
            nowMs = 1_002_000L,
        )
        val offlineStep = live.step(offlineInput, guard.onWindowObservation(offlineInput), guard.getActiveVerifiedContact(offlineInput.nowMs), wsOnline = false, screenUnlocked = true)
        assertEquals(LiveReceptionStatus.PAUSED, offlineStep.status)
        assertFalse(offlineStep.contactSessionInvalidated)
        assertEquals(0, live.getPendingCount())

        val onlineAgain = live.step(offlineInput, guard.onWindowObservation(offlineInput), guard.getActiveVerifiedContact(offlineInput.nowMs), wsOnline = true, screenUnlocked = true)
        assertEquals(LiveReceptionStatus.ACTIVE, onlineAgain.status)
        assertEquals(1, onlineAgain.newlyQueuedCount)
        live.resetSession()

        prepareActive(2_000_000L)
        val cloneInput = chatScreen("李女士", initial, windowTitle = "微信(分身)", osMatch = false, nowMs = 2_002_000L)
        val cloneStep = live.step(cloneInput, guard.onWindowObservation(cloneInput), guard.getActiveVerifiedContact(cloneInput.nowMs), true, true)
        assertEquals(LiveReceptionStatus.PAUSED, cloneStep.status)
        assertTrue(cloneStep.contactSessionInvalidated)
        assertNull(guard.getActiveVerifiedContact(cloneInput.nowMs))
        live.resetSession()

        prepareActive(3_000_000L)
        val groupInput = chatScreen("李女士客服群(3)", initial, nowMs = 3_002_000L)
        val groupStep = live.step(groupInput, guard.onWindowObservation(groupInput), guard.getActiveVerifiedContact(groupInput.nowMs), true, true)
        assertEquals(LiveReceptionStatus.PAUSED, groupStep.status)
        assertTrue(groupStep.contactSessionInvalidated)
        assertNull(guard.getActiveVerifiedContact(groupInput.nowMs))
        live.resetSession()

        prepareActive(4_000_000L, winId = 101)
        val winChange = chatScreen("李女士", initial, windowId = 102, nowMs = 4_002_000L)
        val winStep = live.step(winChange, guard.onWindowObservation(winChange), guard.getActiveVerifiedContact(winChange.nowMs), true, true)
        assertEquals(LiveReceptionStatus.PAUSED, winStep.status)
        assertTrue(winStep.contactSessionInvalidated)
        live.resetSession()

        prepareActive(5_000_000L)
        guard.onScreenLockedOrOff()
        val lockedStep = live.step(
            chatScreen("李女士", initial, nowMs = 5_002_000L),
            guard.onWindowObservation(chatScreen("李女士", initial, nowMs = 5_002_000L)),
            guard.getActiveVerifiedContact(5_002_000L),
            wsOnline = true,
            screenUnlocked = false,
        )
        assertEquals(LiveReceptionStatus.PAUSED, lockedStep.status)
        assertTrue(lockedStep.contactSessionInvalidated)
        assertNull(guard.getActiveVerifiedContact(5_002_000L))
    }

    @Test
    fun privacySanitizerRedactsWechatIdsNamesBodiesNotificationsPairingCodesAndSecrets() {
        AgentRuntime.clearLogs()
        val sensitive = listOf("林女士", "这是秘密正文", "秘密通知内容")
        val raw = "wxid_secret_99 微信号：alice_88 客户「林女士」 正文「这是秘密正文」 配对码：AB12CD 绑定 XY99ZZ Bearer tok_secret_abc sk-secret12345678"
        val cleaned = WeChatPrivacySanitizer.redactStrictWeChatMessage(raw, sensitive)
        assertFalse(cleaned.contains("wxid_secret_99"))
        assertFalse(cleaned.contains("alice_88"))
        assertFalse(cleaned.contains("林女士"))
        assertFalse(cleaned.contains("这是秘密正文"))
        assertFalse(cleaned.contains("AB12CD"))
        assertFalse(cleaned.contains("XY99ZZ"))
        assertFalse(cleaned.contains("tok_secret_abc"))
        assertFalse(cleaned.contains("sk-secret12345678"))

        AgentRuntime.log("LIVE", raw)
        val logged = AgentRuntime.logs.value.last().message
        assertFalse(logged.contains("wxid_secret_99"))
        assertFalse(logged.contains("alice_88"))
        assertFalse(logged.contains("AB12CD"))
        assertFalse(logged.contains("tok_secret_abc"))
        assertFalse(logged.contains("sk-secret12345678"))
    }

    @Test
    fun unsupportedOrTimedOutEventPushAckNeverTreatsTimeoutAsSuccessAndShowsChineseHint() = runBlocking {
        var serverMode = "silent_no_ack"
        val server = SimulatedDeviceWsServer(expectedToken = "tok_ack_contract") { _, _ ->
            when (serverMode) {
                "silent_no_ack" -> false to null
                "missing_result" -> true to null
                else -> true to JSONObject().put("ok", true).put("accepted", true).put("ingested_count", 2)
            }
        }
        server.start()
        val transport = TestWsTransport(server.port, "dev_ack_1", "tok_ack_contract")
        try {
            transport.connectAndRegister()
            val guard = WeChatGuardEngine(WeChatIsolationConfig(sameDeviceDualMode = true, boundWechatId = "wxid_cs_primary_01"))
            val live = WeChatLiveReceptionEngine()
            val initial = listOf(node(10, text = "你好", bounds = intArrayOf(145, 240, 480, 310)))
            val vRes = verifyThroughContinuousFlow(
                guard = guard,
                role = ContactVerificationRole.CUSTOMER,
                primaryWechatId = "wxid_cs_primary_01",
                chatTitle = "陈先生",
                contactWechatId = "wxid_chen_1",
                initialBody = initial,
            )
            assertTrue(vRes.ok)

            val timeoutErr = runCatching {
                transport.pushEventWithAck("req_timeout_1", "WECHAT_CONTACT_VERIFIED", vRes.eventPayload!!, timeoutMs = 250L)
            }.exceptionOrNull()
            assertNotNull(timeoutErr)
            assertTrue(timeoutErr!!.message.orEmpty().contains("SERVER_ACK_TIMEOUT"))
            assertTrue(timeoutErr.message.orEmpty().contains("超时"))

            val verifyTimeoutEval = WeChatLiveReceptionEngine.evaluateContactVerifyAck(null, timeoutErr)
            assertFalse(verifyTimeoutEval.ok)
            assertEquals("SERVER_ACK_TIMEOUT", verifyTimeoutEval.errorCode)
            assertTrue(verifyTimeoutEval.reasonZh.contains("超时"))
            assertTrue(verifyTimeoutEval.reasonZh.contains("event.push"))
            assertNull(guard.getActiveVerifiedContact())

            val backfillTimeoutEval = WeChatLiveReceptionEngine.evaluateBackfillAck(null, timeoutErr, fallbackIngestedCount = 3)
            assertFalse(backfillTimeoutEval.ok)
            assertEquals("SERVER_ACK_TIMEOUT", backfillTimeoutEval.errorCode)
            assertTrue(backfillTimeoutEval.reasonZh.contains("超时"))
            assertTrue(backfillTimeoutEval.reasonZh.contains("event.push"))

            val methodNotFoundErr = runCatching {
                WsEventAckProtocol.extractEventPushResult(
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", "req_old")
                        .put("error", JSONObject().put("code", -32601).put("message", "Method not found"))
                )
            }.exceptionOrNull()
            val unsupportedVerify = WeChatLiveReceptionEngine.evaluateContactVerifyAck(null, methodNotFoundErr)
            assertFalse(unsupportedVerify.ok)
            assertEquals("SERVER_ACK_UNSUPPORTED", unsupportedVerify.errorCode)
            assertTrue(unsupportedVerify.reasonZh.contains("暂不支持"))

            val unsupportedLive = WeChatLiveReceptionEngine.evaluateLiveAck(null, methodNotFoundErr)
            assertFalse(unsupportedLive.accepted)
            assertEquals("SERVER_ACK_UNSUPPORTED", unsupportedLive.errorCode)
            assertTrue(unsupportedLive.recoverableHintZh.contains("暂不支持"))

            serverMode = "missing_result"
            val missingResultErr = runCatching {
                transport.pushEventWithAck("req_missing_1", "WECHAT_CHAT_BACKFILL", JSONObject().put("messages", emptyList<Any>()), timeoutMs = 1_000L)
            }.exceptionOrNull()
            val missingBackfillEval = WeChatLiveReceptionEngine.evaluateBackfillAck(null, missingResultErr, fallbackIngestedCount = 1)
            assertFalse(missingBackfillEval.ok)
            assertEquals("SERVER_ACK_UNSUPPORTED", missingBackfillEval.errorCode)
            assertTrue(missingBackfillEval.reasonZh.contains("暂不支持"))

            serverMode = "ok"
            val okBackfillAck = transport.pushEventWithAck("req_ok_bf", "WECHAT_CHAT_BACKFILL", JSONObject(), timeoutMs = 1_000L)
            val okBackfillEval = WeChatLiveReceptionEngine.evaluateBackfillAck(okBackfillAck, null, fallbackIngestedCount = 1)
            assertTrue(okBackfillEval.ok)
            assertEquals(2, okBackfillEval.ingestedCount)

            guard.confirmServerContactVerification(vRes.session!!.verificationId, "cv_ack_1", "sub_1", 1)
            val enter = chatScreen("陈先生", initial, nowMs = 1_766_220_000_500L)
            live.enable(enter, guard.onWindowObservation(enter), guard.getActiveVerifiedContact(enter.nowMs), true, true)
            val next = chatScreen(
                "陈先生",
                initial + listOf(node(11, text = "咨询价格", bounds = intArrayOf(145, 340, 480, 410))),
                nowMs = 1_766_220_002_000L,
            )
            live.step(next, guard.onWindowObservation(next), guard.getActiveVerifiedContact(next.nowMs), true, true)
            val pendingMsg = live.peekNextPending()!!
            serverMode = "silent_no_ack"
            val liveTimeoutErr = runCatching {
                transport.pushEventWithAck("req_live_timeout", "WECHAT_CHAT_LIVE", pendingMsg.toWirePayload(), timeoutMs = 250L)
            }.exceptionOrNull()
            val liveTimeoutOutcome = live.onLivePushOutcome(pendingMsg.dedupeKey, null, liveTimeoutErr)
            assertFalse(liveTimeoutOutcome.accepted)
            assertEquals("SERVER_ACK_TIMEOUT", liveTimeoutOutcome.errorCode)
            assertTrue(liveTimeoutOutcome.recoverableHintZh.contains("超时"))
            assertEquals(1, live.getPendingCount())
            assertEquals(0, live.getDeliveredCount())
        } finally {
            transport.close()
            server.close()
        }
    }
}
