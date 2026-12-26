package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.a11y.UiTreeExtractor
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.net.WsEventAckProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
        val unconfirmedReEnable = live.enable(reEnter, guard.onWindowObservation(reEnter), guard.getActiveVerifiedContact(reEnter.nowMs), true, true)
        assertEquals(LiveReceptionStatus.PAUSED, unconfirmedReEnable.status)
        assertEquals("HISTORY_BASELINE_SCROLL_REJECTED", unconfirmedReEnable.errorCode)
        assertTrue(unconfirmedReEnable.awaitingBottomConfirm)
        val reEnterConfirm = reEnter.copy(
            osWindowUserMatchPrimary = true,
            visibleWindows = listOf(
                VisibleWindowMeta(
                    pkg = WECHAT_PACKAGE,
                    windowTitle = "微信",
                    windowId = reEnter.windowId,
                    isFocused = true,
                    isActive = true,
                    osWindowUserMatchPrimary = true,
                    rootReadable = true,
                )
            ),
        )
        val confirmReEnter = live.confirmReturnedToLatestPosition(reEnterConfirm, guard.onWindowObservation(reEnterConfirm), guard.getActiveVerifiedContact(reEnterConfirm.nowMs), true)
        assertEquals("", confirmReEnter.errorCode)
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

        val enterConfirm = enter.copy(
            osWindowUserMatchPrimary = true,
            visibleWindows = listOf(
                VisibleWindowMeta(
                    pkg = WECHAT_PACKAGE,
                    windowTitle = "微信",
                    windowId = enter.windowId,
                    isFocused = true,
                    isActive = true,
                    osWindowUserMatchPrimary = true,
                    rootReadable = true,
                )
            ),
        )
        assertEquals(
            "",
            live.confirmReturnedToLatestPosition(enterConfirm, guard.onWindowObservation(enterConfirm), guard.getActiveVerifiedContact(enterConfirm.nowMs), true).errorCode
        )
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

    @Test
    fun staleFlushAckErrorTimeoutCannotAffectNewSessionAndOfflineRetriesWithSameMessage() = runBlocking {
        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundWechatId = "wxid_cs_primary_01",
                subscriptionId = "sub_1",
                bindingVersion = 2,
            )
        )
        val live = WeChatLiveReceptionEngine()
        val initial = listOf(node(10, text = "你好", bounds = intArrayOf(145, 240, 480, 310)))

        fun startCustomerSession(baseMs: Long, title: String, wxid: String): Long {
            val v = verifyThroughContinuousFlow(
                guard = guard,
                role = ContactVerificationRole.CUSTOMER,
                primaryWechatId = "wxid_cs_primary_01",
                chatTitle = title,
                contactWechatId = wxid,
                initialBody = initial,
                baseTimeMs = baseMs,
            )
            assertTrue(v.ok)
            assertNotNull(guard.confirmServerContactVerification(v.session!!.verificationId, "cv_$baseMs", "sub_1", 2))
            val enter = chatScreen(title, initial, nowMs = baseMs + 500L)
            val en = live.enable(enter, guard.onWindowObservation(enter), guard.getActiveVerifiedContact(enter.nowMs), true, true)
            assertEquals(LiveReceptionStatus.ACTIVE, en.status)
            assertTrue(en.sessionToken > 0L)
            return en.sessionToken
        }

        val wsOnline = java.util.concurrent.atomic.AtomicBoolean(true)
        val invalidatedCallbacks = AtomicInteger(0)
        val pushedIds = CopyOnWriteArrayList<String>()
        val inFlightMax = AtomicInteger(0)
        val inFlightNow = AtomicInteger(0)
        var pushHandler: suspend (LiveInboundMessage) -> JSONObject = { _ ->
            JSONObject().put("ok", true).put("accepted", true)
        }
        val coordinator = LiveReceptionFlushCoordinator(
            liveEngine = live,
            isWsOnline = { wsOnline.get() },
            pushLiveEvent = { msg ->
                pushedIds.add(msg.sourceMsgId)
                val cur = inFlightNow.incrementAndGet()
                inFlightMax.updateAndGet { prev -> maxOf(prev, cur) }
                try {
                    pushHandler(msg)
                } finally {
                    inFlightNow.decrementAndGet()
                }
            },
            onStateSnapshot = { snap -> AgentRuntime.setWechatLiveState(snap) },
            onSessionInvalidatedByServer = { invalidatedCallbacks.incrementAndGet() },
            onConnectionDropped = { token -> live.onConnectionStateChanged(false, expectedSessionToken = token) },
            retryDelayMs = 0L,
        )

        val token1 = startCustomerSession(10_000L, "客户甲", "wxid_cust_a")
        val s1Step = live.step(
            chatScreen("客户甲", initial + listOf(node(11, text = "旧会话消息", bounds = intArrayOf(145, 340, 520, 410))), nowMs = 11_000L),
            guard.onWindowObservation(chatScreen("客户甲", initial + listOf(node(11, text = "旧会话消息", bounds = intArrayOf(145, 340, 520, 410))), nowMs = 11_000L)),
            guard.getActiveVerifiedContact(11_000L),
            true,
            true,
        )
        assertEquals(1, s1Step.newlyQueuedCount)
        val oldGate1 = CompletableDeferred<JSONObject>()
        val oldStarted1 = CompletableDeferred<Unit>()
        pushHandler = {
            oldStarted1.complete(Unit)
            oldGate1.await()
        }
        val oldFlush1 = async { coordinator.flushSession(token1) }
        withTimeout(2_000L) { oldStarted1.await() }

        live.resetSession("停止旧会话")
        assertEquals(0L, live.currentSessionToken())

        val token2 = startCustomerSession(20_000L, "客户乙", "wxid_cust_b")
        assertTrue(token2 > token1)
        val s2Next = chatScreen("客户乙", initial + listOf(node(11, text = "新会话消息1", bounds = intArrayOf(145, 340, 520, 410))), nowMs = 21_000L)
        val s2Step = live.step(s2Next, guard.onWindowObservation(s2Next), guard.getActiveVerifiedContact(s2Next.nowMs), true, true)
        assertEquals(1, s2Step.newlyQueuedCount)
        val s2MsgId = live.peekNextPending()!!.sourceMsgId

        pushHandler = { msg ->
            assertEquals(s2MsgId, msg.sourceMsgId)
            JSONObject().put("ok", true).put("accepted", true)
        }
        withTimeout(2_000L) { coordinator.flushSession(token2) }
        assertEquals(1, live.getDeliveredCount())
        assertEquals(0, live.getPendingCount())

        oldGate1.complete(JSONObject().put("ok", true).put("accepted", true))
        withTimeout(2_000L) { oldFlush1.await() }
        assertEquals(token2, live.currentSessionToken())
        assertEquals(LiveReceptionStatus.ACTIVE, live.getStatus())
        assertEquals(1, live.getDeliveredCount())
        assertEquals(0, live.getPendingCount())

        val s2Next2 = chatScreen(
            "客户乙",
            initial + listOf(
                node(11, text = "新会话消息1", bounds = intArrayOf(145, 340, 520, 410)),
                node(12, text = "待测旧失败消息", bounds = intArrayOf(145, 430, 540, 500)),
            ),
            nowMs = 22_000L,
        )
        live.step(s2Next2, guard.onWindowObservation(s2Next2), guard.getActiveVerifiedContact(s2Next2.nowMs), true, true)
        val oldGate2 = CompletableDeferred<JSONObject>()
        val oldStarted2 = CompletableDeferred<Unit>()
        pushHandler = {
            oldStarted2.complete(Unit)
            oldGate2.await()
        }
        val oldFlush2 = async { coordinator.flushSession(token2) }
        withTimeout(2_000L) { oldStarted2.await() }

        live.resetSession("停止会话2")
        val token3 = startCustomerSession(30_000L, "客户丙", "wxid_cust_c")
        assertTrue(token3 > token2)
        val s3Next = chatScreen("客户丙", initial + listOf(node(11, text = "会话丙消息", bounds = intArrayOf(145, 340, 540, 410))), nowMs = 31_000L)
        live.step(s3Next, guard.onWindowObservation(s3Next), guard.getActiveVerifiedContact(s3Next.nowMs), true, true)

        oldGate2.complete(
            JSONObject()
                .put("ok", false)
                .put("accepted", false)
                .put("error_code", "CONTACT_VERIFICATION_INVALID")
        )
        withTimeout(2_000L) { oldFlush2.await() }
        assertEquals(0, invalidatedCallbacks.get())
        assertEquals(token3, live.currentSessionToken())
        assertEquals(LiveReceptionStatus.ACTIVE, live.getStatus())
        assertEquals(1, live.getPendingCount())

        val oldGate3 = CompletableDeferred<JSONObject>()
        val oldStarted3 = CompletableDeferred<Unit>()
        val timeoutFlush = async {
            pushHandler = {
                oldStarted3.complete(Unit)
                oldGate3.await()
            }
            coordinator.flushSession(token3)
        }
        withTimeout(2_000L) { oldStarted3.await() }

        live.resetSession("停止会话3")
        val token4 = startCustomerSession(40_000L, "客户丁", "wxid_cust_d")
        assertTrue(token4 > token3)
        val s4Next = chatScreen("客户丁", initial + listOf(node(11, text = "会话丁消息", bounds = intArrayOf(145, 340, 540, 410))), nowMs = 41_000L)
        live.step(s4Next, guard.onWindowObservation(s4Next), guard.getActiveVerifiedContact(s4Next.nowMs), true, true)
        val s4Msg = live.peekNextPending()!!

        oldGate3.completeExceptionally(IllegalStateException("SERVER_ACK_TIMEOUT: 超时"))
        withTimeout(2_000L) { timeoutFlush.await() }
        assertEquals(token4, live.currentSessionToken())
        assertEquals(LiveReceptionStatus.ACTIVE, live.getStatus())
        assertEquals("", live.snapshotState().errorCode)
        assertEquals(1, live.getPendingCount())

        val sameSessionGate = CompletableDeferred<Unit>()
        var s4Attempts = 0
        pushHandler = { msg ->
            s4Attempts++
            sameSessionGate.await()
            assertEquals(s4Msg.sourceMsgId, msg.sourceMsgId)
            JSONObject().put("ok", true).put("accepted", true)
        }
        inFlightMax.set(0)
        val f4a = launch { coordinator.flushSession(token4) }
        val f4b = launch { coordinator.flushSession(token4) }
        sameSessionGate.complete(Unit)
        withTimeout(2_000L) {
            f4a.join()
            f4b.join()
        }
        assertEquals(1, inFlightMax.get())
        assertEquals(1, s4Attempts)
        assertEquals(0, live.getPendingCount())
        assertEquals(1, live.getDeliveredCount())

        val s4OfflineNext = chatScreen(
            "客户丁",
            initial + listOf(
                node(11, text = "会话丁消息", bounds = intArrayOf(145, 340, 540, 410)),
                node(12, text = "断网期间重试消息", bounds = intArrayOf(145, 430, 560, 500)),
            ),
            nowMs = 42_000L,
        )
        live.step(s4OfflineNext, guard.onWindowObservation(s4OfflineNext), guard.getActiveVerifiedContact(s4OfflineNext.nowMs), true, true)
        val offlineMsg = live.peekNextPending()!!

        val dropGate = CompletableDeferred<JSONObject>()
        val dropStarted = CompletableDeferred<Unit>()
        pushHandler = {
            dropStarted.complete(Unit)
            dropGate.await()
        }
        val droppingFlush = async { coordinator.flushSession(token4) }
        withTimeout(2_000L) { dropStarted.await() }
        wsOnline.set(false)
        assertTrue(live.onConnectionStateChanged(false))
        dropGate.completeExceptionally(IllegalStateException("WS_DISCONNECTED: 连接已断开"))
        withTimeout(2_000L) { droppingFlush.await() }

        assertEquals(token4, live.currentSessionToken())
        assertEquals(LiveReceptionStatus.PAUSED, live.getStatus())
        assertEquals("WS_OFFLINE", live.snapshotState().errorCode)
        assertEquals(1, live.getPendingCount())

        wsOnline.set(true)
        assertTrue(live.onConnectionStateChanged(true))
        assertEquals(LiveReceptionStatus.ACTIVE, live.getStatus())
        assertEquals(token4, live.currentSessionToken())

        var retriedMsg: LiveInboundMessage? = null
        pushHandler = { msg ->
            retriedMsg = msg
            JSONObject().put("ok", true).put("accepted", true)
        }
        withTimeout(2_000L) { coordinator.flushSession(token4) }
        assertNotNull(retriedMsg)
        assertEquals(offlineMsg.sourceMsgId, retriedMsg!!.sourceMsgId)
        assertEquals(offlineMsg.dedupeKey, retriedMsg!!.dedupeKey)
        assertEquals(0, live.getPendingCount())
        assertEquals(2, live.getDeliveredCount())
    }

    @Test
    fun ocrConsentSuspensionAndStaleContactVerifyAckNeverClobberNewerSession() {
        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundWechatId = "wxid_cs_primary_01",
            )
        )
        val live = WeChatLiveReceptionEngine()

        guard.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "客户A", nowMs = 60_000L)
        guard.stepContactVerificationFromOcr(
            listOf(
                OcrLineBlock("微信号：wxid_cs_primary_01", intArrayOf(240, 220, 690, 265)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 90, nowMs = 60_100L),
            explicitOneTimeUserConsent = true,
        )
        guard.stepContactVerificationFromOcr(
            listOf(
                OcrLineBlock("客户A", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("你好", intArrayOf(150, 230, 320, 280)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 90, nowMs = 60_200L),
            explicitOneTimeUserConsent = true,
        )
        val vA = guard.stepContactVerificationFromOcr(
            listOf(
                OcrLineBlock("客户A", intArrayOf(280, 150, 520, 200)),
                OcrLineBlock("微信号：wxid_cust_a", intArrayOf(280, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 90, nowMs = 60_300L),
            explicitOneTimeUserConsent = true,
        )
        assertTrue(vA.ok)
        assertNotNull(guard.confirmServerContactVerification(vA.session!!.verificationId, "cv_a", "sub_1", 1))

        val ocrEnter = live.enableFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("客户A", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("你好", intArrayOf(150, 230, 320, 280)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 90, nowMs = 60_400L),
            guardDecision = guard.checkScreenshotAllowed(60_400L),
            contactSession = guard.getActiveVerifiedContact(60_400L),
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 60_400L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, ocrEnter.status)
        live.beginOcrConsentSuspension(expectedWindowId = 90, nowMs = 60_500L)
        live.resetSession("已关闭")
        assertFalse(live.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 90, nowMs = 60_600L))
        assertEquals(LiveReceptionStatus.IDLE, live.getStatus())
        assertEquals(0L, live.currentSessionToken())

        WeChatIsolationController.engine.updateConfig(
            WeChatIsolationConfig(sameDeviceDualMode = true, boundWechatId = "wxid_cs_primary_01")
        )
        WeChatIsolationController.engine.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "客户A", nowMs = 70_000L)
        WeChatIsolationController.engine.stepContactVerificationFromOcr(
            listOf(
                OcrLineBlock("微信号：wxid_cs_primary_01", intArrayOf(240, 220, 690, 265)),
                OcrLineBlock("服务", intArrayOf(120, 420, 280, 470)),
            ),
            WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 70_100L),
            explicitOneTimeUserConsent = true,
        )
        WeChatIsolationController.engine.stepContactVerificationFromOcr(
            listOf(
                OcrLineBlock("客户A", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("在吗", intArrayOf(150, 230, 320, 280)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 70_200L),
            explicitOneTimeUserConsent = true,
        )
        val flowA = WeChatIsolationController.engine.stepContactVerificationFromOcr(
            listOf(
                OcrLineBlock("客户A", intArrayOf(280, 150, 520, 200)),
                OcrLineBlock("微信号：wxid_cust_a", intArrayOf(280, 220, 720, 270)),
                OcrLineBlock("发消息", intArrayOf(300, 620, 700, 680)),
            ),
            WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 91, nowMs = 70_300L),
            explicitOneTimeUserConsent = true,
        )
        assertTrue(flowA.ok)

        WeChatIsolationController.engine.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "客户B", nowMs = 70_400L)
        val staleConfirm = WeChatIsolationController.confirmContactVerificationFromServer(
            localVerificationId = flowA.session!!.verificationId,
            ack = JSONObject().put("ok", true).put("contact_verification_id", "cv_stale_a"),
            error = null,
        )
        assertTrue(staleConfirm.staleSessionIgnored)
        assertFalse(staleConfirm.ok)
    }

    @Test
    fun restartedReceptionGeneratesDistinctNonReusableMessageIdsWhileRetriesAndReconnectRemainStable() {
        val guard = WeChatGuardEngine(WeChatIsolationConfig(sameDeviceDualMode = true, boundWechatId = "wxid_cs_primary_01"))
        val live = WeChatLiveReceptionEngine()
        val initial = listOf(node(10, text = "初始基线", bounds = intArrayOf(145, 220, 480, 280)))
        val vRes = verifyThroughContinuousFlow(
            guard = guard,
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_primary_01",
            chatTitle = "周女士",
            contactWechatId = "wxid_zhou_reopen_1",
            initialBody = initial,
        )
        assertTrue(vRes.ok)
        guard.confirmServerContactVerification(vRes.session!!.verificationId, "cv_reopen_same", "sub_reopen", 2)

        val enter1 = chatScreen("周女士", initial, nowMs = 1_766_220_000_500L)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            live.enable(enter1, guard.onWindowObservation(enter1), guard.getActiveVerifiedContact(enter1.nowMs), true, true).status,
        )
        val firstSameMsgScreen = chatScreen(
            "周女士",
            initial + listOf(node(11, text = "你好", bounds = intArrayOf(145, 310, 380, 370))),
            nowMs = 1_766_220_001_000L,
        )
        val step1 = live.step(firstSameMsgScreen, guard.onWindowObservation(firstSameMsgScreen), guard.getActiveVerifiedContact(firstSameMsgScreen.nowMs), true, true)
        assertEquals(1, step1.newlyQueuedCount)
        val msg1 = live.peekNextPending()!!
        val wire1 = msg1.toWirePayload()
        assertEquals("cv_reopen_same", wire1.getString("contact_verification_id"))
        assertTrue(wire1.getString("source_msg_id").length <= 128)
        assertTrue(wire1.getString("dedupe_key").length <= 160)

        val timeoutEval = live.onLivePushOutcome(
            dedupeKey = msg1.dedupeKey,
            ack = null,
            error = IllegalStateException("SERVER_ACK_TIMEOUT"),
        )
        assertFalse(timeoutEval.accepted)
        val afterTimeout = live.peekNextPending()!!
        assertEquals(msg1.sourceMsgId, afterTimeout.sourceMsgId)
        assertEquals(msg1.dedupeKey, afterTimeout.dedupeKey)

        assertTrue(live.onConnectionStateChanged(false))
        assertEquals(LiveReceptionStatus.PAUSED, live.getStatus())
        val offlineStep = live.step(firstSameMsgScreen, guard.onWindowObservation(firstSameMsgScreen), guard.getActiveVerifiedContact(firstSameMsgScreen.nowMs), false, true)
        assertEquals(LiveReceptionStatus.PAUSED, offlineStep.status)
        assertTrue(live.onConnectionStateChanged(true))
        assertEquals(LiveReceptionStatus.ACTIVE, live.getStatus())

        val afterReconnect = live.peekNextPending()!!
        assertEquals(msg1.sourceMsgId, afterReconnect.sourceMsgId)
        assertEquals(msg1.dedupeKey, afterReconnect.dedupeKey)
        assertTrue(live.onLivePushOutcome(afterReconnect.dedupeKey, JSONObject().put("ok", true).put("accepted", true), null).accepted)

        val secondSameMsgInSameSessionScreen = chatScreen(
            "周女士",
            initial + listOf(
                node(11, text = "你好", bounds = intArrayOf(145, 310, 380, 370)),
                node(12, text = "你好", bounds = intArrayOf(145, 400, 380, 460)),
            ),
            nowMs = 1_766_220_002_000L,
        )
        val step1b = live.step(
            secondSameMsgInSameSessionScreen,
            guard.onWindowObservation(secondSameMsgInSameSessionScreen),
            guard.getActiveVerifiedContact(secondSameMsgInSameSessionScreen.nowMs),
            true,
            true,
        )
        assertEquals(1, step1b.newlyQueuedCount)
        val msg1b = live.peekNextPending()!!
        assertNotEquals(msg1.sourceMsgId, msg1b.sourceMsgId)
        assertNotEquals(msg1.dedupeKey, msg1b.dedupeKey)
        assertEquals(msg1.sourceMsgId.substringBeforeLast("_"), msg1b.sourceMsgId.substringBeforeLast("_"))
        assertEquals(msg1.dedupeKey.substringBeforeLast(":"), msg1b.dedupeKey.substringBeforeLast(":"))

        live.resetSession("手动停止接待")
        assertEquals(LiveReceptionStatus.IDLE, live.getStatus())

        val scrolledBaseline = listOf(node(20, text = "旧消息已滚出", bounds = intArrayOf(145, 220, 520, 280)))
        val enter2 = chatScreen("周女士", scrolledBaseline, nowMs = 1_766_220_010_000L)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            live.enable(enter2, guard.onWindowObservation(enter2), guard.getActiveVerifiedContact(enter2.nowMs), true, true).status,
        )
        val reopenedSameMsgScreen = chatScreen(
            "周女士",
            scrolledBaseline + listOf(node(21, text = "你好", bounds = intArrayOf(145, 310, 380, 370))),
            nowMs = 1_766_220_011_000L,
        )
        val step2 = live.step(reopenedSameMsgScreen, guard.onWindowObservation(reopenedSameMsgScreen), guard.getActiveVerifiedContact(reopenedSameMsgScreen.nowMs), true, true)
        assertEquals(1, step2.newlyQueuedCount)
        val msg2 = live.peekNextPending()!!
        assertEquals("你好", msg2.contentText)
        assertNotEquals(msg1.sourceMsgId, msg2.sourceMsgId)
        assertNotEquals(msg1.dedupeKey, msg2.dedupeKey)
        assertNotEquals(msg1b.sourceMsgId, msg2.sourceMsgId)
        assertNotEquals(msg1b.dedupeKey, msg2.dedupeKey)
        val wire2 = msg2.toWirePayload()
        assertEquals("cv_reopen_same", wire2.getString("contact_verification_id"))
        assertEquals(wire1.getString("stable_contact_id"), wire2.getString("stable_contact_id"))

        val freshEngine = WeChatLiveReceptionEngine()
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            freshEngine.enable(enter2, guard.onWindowObservation(enter2), guard.getActiveVerifiedContact(enter2.nowMs), true, true).status,
        )
        freshEngine.step(reopenedSameMsgScreen, guard.onWindowObservation(reopenedSameMsgScreen), guard.getActiveVerifiedContact(reopenedSameMsgScreen.nowMs), true, true)
        val msgFromFreshEngine = freshEngine.peekNextPending()!!
        assertNotEquals(msg1.sourceMsgId, msgFromFreshEngine.sourceMsgId)
        assertNotEquals(msg1.dedupeKey, msgFromFreshEngine.dedupeKey)
        assertNotEquals(msg2.sourceMsgId, msgFromFreshEngine.sourceMsgId)
        assertNotEquals(msg2.dedupeKey, msgFromFreshEngine.dedupeKey)

        val ocrLive = WeChatLiveReceptionEngine()
        val ocrBaseline = listOf(
            OcrLineBlock("客户OCR", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("初始基线", intArrayOf(150, 220, 400, 265)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val ocrSess = VerifiedContactSession(
            verificationId = "v_ocr_1",
            role = ContactVerificationRole.CUSTOMER,
            stableContactId = "wxid_ocr_reopen",
            displayTitle = "客户OCR",
            primaryWechatId = "wxid_cs_primary_01",
            chatWindowTitle = "客户OCR",
            sourceProof = SOURCE_PROOF_OCR_CONTACT_PROFILE,
            serverVerificationId = "cv_ocr_reopen_same",
            verifiedAtMs = 1_766_220_020_000L,
            expiresAtMs = 1_766_220_620_000L,
        )
        val ocrGuardDec = GuardDecision(
            allowed = true,
            source = WeChatWindowSource.PRIMARY_VERIFIED,
            activeCloneSlot = WeChatSlot.PRIMARY.wire,
            observedWechatId = "wxid_cs_primary_01",
            inAppAccountVerified = true,
        )
        val ocrObs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 95, nowMs = 1_766_220_021_000L)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            ocrLive.enableFromOcr(ocrBaseline, ocrObs, ocrGuardDec, ocrSess, wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true).status,
        )
        val ocrStep1 = ocrLive.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("客户OCR", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("初始基线", intArrayOf(150, 220, 400, 265)),
                OcrLineBlock("你好", intArrayOf(150, 300, 320, 345)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = ocrObs.copy(nowMs = 1_766_220_022_000L),
            guardDecision = ocrGuardDec,
            contactSession = ocrSess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 1_766_220_022_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(1, ocrStep1.newlyQueuedCount)
        val ocrMsg1 = ocrLive.peekNextPending()!!

        ocrLive.beginOcrConsentSuspension(expectedWindowId = 95, nowMs = 1_766_220_022_500L)
        assertTrue(ocrLive.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 95, nowMs = 1_766_220_023_000L))
        val ocrStep1b = ocrLive.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("客户OCR", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("初始基线", intArrayOf(150, 220, 400, 265)),
                OcrLineBlock("你好", intArrayOf(150, 300, 320, 345)),
                OcrLineBlock("你好", intArrayOf(150, 380, 320, 425)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = ocrObs.copy(nowMs = 1_766_220_023_500L),
            guardDecision = ocrGuardDec,
            contactSession = ocrSess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 1_766_220_023_500L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(1, ocrStep1b.newlyQueuedCount)
        val ocrMsg1b = ocrLive.peekAllPending()[1]
        assertEquals(ocrMsg1.sourceMsgId.substringBeforeLast("_"), ocrMsg1b.sourceMsgId.substringBeforeLast("_"))

        ocrLive.resetSession("手动停止 OCR 接待")
        val ocrBaseline2 = listOf(
            OcrLineBlock("客户OCR", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("新基线", intArrayOf(150, 220, 400, 265)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            ocrLive.enableFromOcr(ocrBaseline2, ocrObs.copy(nowMs = 1_766_220_030_000L), ocrGuardDec, ocrSess, wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true).status,
        )
        val ocrStep2 = ocrLive.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("客户OCR", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("新基线", intArrayOf(150, 220, 400, 265)),
                OcrLineBlock("你好", intArrayOf(150, 300, 320, 345)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = ocrObs.copy(nowMs = 1_766_220_031_000L),
            guardDecision = ocrGuardDec,
            contactSession = ocrSess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 1_766_220_031_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(1, ocrStep2.newlyQueuedCount)
        val ocrMsg2 = ocrLive.peekNextPending()!!
        assertNotEquals(ocrMsg1.sourceMsgId, ocrMsg2.sourceMsgId)
        assertNotEquals(ocrMsg1.dedupeKey, ocrMsg2.dedupeKey)
    }

    @Test
    fun coordinatorServerInvalidationPublishesPausedStateAndCleansCredentialsOnceWhileIgnoringStaleAndStoppedSessions() = runBlocking {
        val guard = WeChatGuardEngine(WeChatIsolationConfig(sameDeviceDualMode = true, boundWechatId = "wxid_cs_primary_01"))
        val live = WeChatLiveReceptionEngine()
        val initial = listOf(node(10, text = "初始基线", bounds = intArrayOf(145, 220, 480, 280)))

        fun startSession(baseMs: Long, title: String, wxid: String): Long {
            val v = verifyThroughContinuousFlow(
                guard = guard,
                role = ContactVerificationRole.CUSTOMER,
                primaryWechatId = "wxid_cs_primary_01",
                chatTitle = title,
                contactWechatId = wxid,
                initialBody = initial,
                baseTimeMs = baseMs,
            )
            assertTrue(v.ok)
            assertNotNull(guard.confirmServerContactVerification(v.session!!.verificationId, "cv_$baseMs", "sub_1", 2))
            val enter = chatScreen(title, initial, nowMs = baseMs + 500L)
            val en = live.enable(enter, guard.onWindowObservation(enter), guard.getActiveVerifiedContact(enter.nowMs), true, true)
            assertEquals(LiveReceptionStatus.ACTIVE, en.status)
            assertTrue(en.sessionToken > 0L)
            AgentRuntime.setWechatLiveState(en)
            return en.sessionToken
        }

        val wsOnline = java.util.concurrent.atomic.AtomicBoolean(true)
        val snapshots = CopyOnWriteArrayList<LiveReceptionStepResult>()
        val invalidatedCodes = CopyOnWriteArrayList<String>()
        var onSnapshotHook: (LiveReceptionStepResult) -> Unit = {}
        var pushHandler: suspend (LiveInboundMessage) -> JSONObject = { _ ->
            JSONObject().put("ok", true).put("accepted", true)
        }
        val coordinator = LiveReceptionFlushCoordinator(
            liveEngine = live,
            isWsOnline = { wsOnline.get() },
            pushLiveEvent = { msg -> pushHandler(msg) },
            onStateSnapshot = { snap ->
                snapshots.add(snap)
                AgentRuntime.setWechatLiveState(snap)
                onSnapshotHook(snap)
            },
            onSessionInvalidatedByServer = { eval ->
                invalidatedCodes.add(eval.errorCode)
                guard.onScreenLockedOrOff()
            },
            onConnectionDropped = { token -> live.onConnectionStateChanged(false, expectedSessionToken = token) },
            retryDelayMs = 0L,
        )

        val token1 = startSession(100_000L, "客户甲", "wxid_inv_a")
        val s1Msg = chatScreen("客户甲", initial + listOf(node(11, text = "触发过期", bounds = intArrayOf(145, 340, 520, 410))), nowMs = 101_000L)
        assertEquals(1, live.step(s1Msg, guard.onWindowObservation(s1Msg), guard.getActiveVerifiedContact(s1Msg.nowMs), true, true).newlyQueuedCount)
        pushHandler = {
            JSONObject()
                .put("ok", false)
                .put("accepted", false)
                .put("error_code", "CONTACT_VERIFICATION_EXPIRED")
        }
        withTimeout(2_000L) { coordinator.flushSession(token1) }
        assertEquals(listOf("CONTACT_VERIFICATION_EXPIRED"), invalidatedCodes.toList())
        assertEquals(1, snapshots.size)
        assertEquals(LiveReceptionStatus.PAUSED, snapshots.last().status)
        assertEquals("CONTACT_VERIFICATION_EXPIRED", snapshots.last().errorCode)
        assertEquals(0L, snapshots.last().sessionToken)
        assertEquals(LiveReceptionStatus.PAUSED, AgentRuntime.wechatLiveStatus.value)
        assertTrue(AgentRuntime.wechatLiveStatusText.value.contains("实时接待已暂停"))
        assertEquals(0L, live.currentSessionToken())
        assertEquals(0, live.getPendingCount())
        assertNull(guard.getActiveVerifiedContact(101_500L))
        assertFalse(guard.checkScreenshotAllowed(101_500L).inAppAccountVerified)

        val token2 = startSession(110_000L, "客户乙", "wxid_inv_b")
        val s2Msg = chatScreen("客户乙", initial + listOf(node(11, text = "触发版本失配", bounds = intArrayOf(145, 340, 540, 410))), nowMs = 111_000L)
        assertEquals(1, live.step(s2Msg, guard.onWindowObservation(s2Msg), guard.getActiveVerifiedContact(s2Msg.nowMs), true, true).newlyQueuedCount)
        pushHandler = {
            JSONObject()
                .put("ok", false)
                .put("accepted", false)
                .put("error_code", "BINDING_VERSION_MISMATCH")
        }
        val launchJob = coordinator.launchFlush(this, token2)
        assertNotNull(launchJob)
        withTimeout(2_000L) { launchJob!!.join() }
        assertEquals(listOf("CONTACT_VERIFICATION_EXPIRED", "BINDING_VERSION_MISMATCH"), invalidatedCodes.toList())
        assertEquals(2, snapshots.size)
        assertEquals(LiveReceptionStatus.PAUSED, snapshots.last().status)
        assertEquals("BINDING_VERSION_MISMATCH", snapshots.last().errorCode)
        assertEquals(0L, snapshots.last().sessionToken)
        assertEquals(LiveReceptionStatus.PAUSED, AgentRuntime.wechatLiveStatus.value)
        assertTrue(AgentRuntime.wechatLiveStatusText.value.contains("实时接待已暂停"))
        assertEquals(0L, live.currentSessionToken())
        assertNull(guard.getActiveVerifiedContact(111_500L))

        val token3 = startSession(120_000L, "客户丙", "wxid_inv_c")
        val s3Msg = chatScreen("客户丙", initial + listOf(node(11, text = "旧会话消息", bounds = intArrayOf(145, 340, 540, 410))), nowMs = 121_000L)
        assertEquals(1, live.step(s3Msg, guard.onWindowObservation(s3Msg), guard.getActiveVerifiedContact(s3Msg.nowMs), true, true).newlyQueuedCount)
        val staleGate = CompletableDeferred<JSONObject>()
        val staleStarted = CompletableDeferred<Unit>()
        pushHandler = {
            staleStarted.complete(Unit)
            staleGate.await()
        }
        val staleFlush = async { coordinator.flushSession(token3) }
        withTimeout(2_000L) { staleStarted.await() }

        live.resetSession("切换新会话")
        val token4 = startSession(130_000L, "客户丁", "wxid_inv_d")
        val snapCountBeforeStale = snapshots.size
        staleGate.complete(
            JSONObject()
                .put("ok", false)
                .put("accepted", false)
                .put("error_code", "CONTACT_VERIFICATION_EXPIRED")
        )
        withTimeout(2_000L) { staleFlush.await() }
        assertEquals(2, invalidatedCodes.size)
        assertEquals(snapCountBeforeStale, snapshots.size)
        assertEquals(token4, live.currentSessionToken())
        assertEquals(LiveReceptionStatus.ACTIVE, live.getStatus())
        assertEquals(LiveReceptionStatus.ACTIVE, AgentRuntime.wechatLiveStatus.value)
        assertEquals(0, AgentRuntime.wechatLivePendingCount.value)
        assertNotNull(guard.getActiveVerifiedContact(131_000L))

        val s4Msg = chatScreen("客户丁", initial + listOf(node(11, text = "显式停止竞争", bounds = intArrayOf(145, 340, 560, 410))), nowMs = 132_000L)
        assertEquals(1, live.step(s4Msg, guard.onWindowObservation(s4Msg), guard.getActiveVerifiedContact(s4Msg.nowMs), true, true).newlyQueuedCount)
        val stopGate = CompletableDeferred<JSONObject>()
        val stopStarted = CompletableDeferred<Unit>()
        pushHandler = {
            stopStarted.complete(Unit)
            stopGate.await()
        }
        val stoppedFlush = async { coordinator.flushSession(token4) }
        withTimeout(2_000L) { stopStarted.await() }
        live.resetSession("已手动停止接待当前会话")
        AgentRuntime.setWechatLiveState(live.snapshotState())
        stopGate.complete(
            JSONObject()
                .put("ok", false)
                .put("accepted", false)
                .put("error_code", "BINDING_VERSION_MISMATCH")
        )
        withTimeout(2_000L) { stoppedFlush.await() }
        assertEquals(2, invalidatedCodes.size)
        assertEquals(snapCountBeforeStale, snapshots.size)
        assertEquals(LiveReceptionStatus.IDLE, live.getStatus())
        assertEquals(LiveReceptionStatus.IDLE, AgentRuntime.wechatLiveStatus.value)

        val token5 = startSession(140_000L, "客户戊", "wxid_inv_e")
        val s5Msg = chatScreen("客户戊", initial + listOf(node(11, text = "新会话抢占竞争", bounds = intArrayOf(145, 340, 560, 410))), nowMs = 141_000L)
        assertEquals(1, live.step(s5Msg, guard.onWindowObservation(s5Msg), guard.getActiveVerifiedContact(s5Msg.nowMs), true, true).newlyQueuedCount)
        var token6 = 0L
        onSnapshotHook = {
            onSnapshotHook = {}
            token6 = startSession(150_000L, "客户己", "wxid_inv_f")
        }
        pushHandler = {
            JSONObject()
                .put("ok", false)
                .put("accepted", false)
                .put("error_code", "CONTACT_VERIFICATION_EXPIRED")
        }
        withTimeout(2_000L) { coordinator.flushSession(token5) }
        assertTrue(token6 > token5)
        assertEquals(2, invalidatedCodes.size)
        assertEquals(token6, live.currentSessionToken())
        assertEquals(LiveReceptionStatus.ACTIVE, live.getStatus())
        assertEquals(LiveReceptionStatus.ACTIVE, AgentRuntime.wechatLiveStatus.value)
        assertEquals(0, AgentRuntime.wechatLivePendingCount.value)
        assertNotNull(guard.getActiveVerifiedContact(151_000L))

        val s6Msg = chatScreen("客户己", initial + listOf(node(11, text = "可重试消息", bounds = intArrayOf(145, 340, 540, 410))), nowMs = 152_000L)
        assertEquals(1, live.step(s6Msg, guard.onWindowObservation(s6Msg), guard.getActiveVerifiedContact(s6Msg.nowMs), true, true).newlyQueuedCount)
        pushHandler = {
            JSONObject()
                .put("ok", false)
                .put("accepted", false)
                .put("error_code", "TEMPORARY_RETRY")
        }
        withTimeout(2_000L) { coordinator.flushSession(token6) }
        assertEquals(2, invalidatedCodes.size)
        assertEquals(token6, live.currentSessionToken())
        assertEquals(LiveReceptionStatus.ACTIVE, live.getStatus())
        assertEquals("TEMPORARY_RETRY", snapshots.last().errorCode)
        assertEquals(1, AgentRuntime.wechatLivePendingCount.value)
        assertEquals(1, live.getPendingCount())
        assertNotNull(guard.getActiveVerifiedContact(152_500L))

        pushHandler = {
            JSONObject().put("ok", true).put("accepted", true)
        }
        withTimeout(2_000L) { coordinator.flushSession(token6) }
        assertEquals(0, live.getPendingCount())
        assertEquals(1, live.getDeliveredCount())
        assertEquals(LiveReceptionStatus.ACTIVE, AgentRuntime.wechatLiveStatus.value)
        assertEquals(1, AgentRuntime.wechatLiveDeliveredCount.value)
        assertEquals("", snapshots.last().errorCode)
    }

    @Test
    fun pausedObservationPreservesPauseReasonOnDelayedPushOutcomesAndRecoversOnClearFrame() = runBlocking {
        val guard = WeChatGuardEngine(WeChatIsolationConfig(sameDeviceDualMode = true, boundWechatId = "wxid_cs_primary_01"))
        val live = WeChatLiveReceptionEngine()
        val initial = listOf(node(10, text = "初始基线", bounds = intArrayOf(145, 220, 480, 280)))

        fun startA11ySession(baseMs: Long, title: String, wxid: String): Long {
            val v = verifyThroughContinuousFlow(
                guard = guard,
                role = ContactVerificationRole.CUSTOMER,
                primaryWechatId = "wxid_cs_primary_01",
                chatTitle = title,
                contactWechatId = wxid,
                initialBody = initial,
                baseTimeMs = baseMs,
            )
            assertTrue(v.ok)
            assertNotNull(guard.confirmServerContactVerification(v.session!!.verificationId, "cv_$baseMs", "sub_pause", 3))
            val enter = chatScreen(title, initial, nowMs = baseMs + 500L)
            val en = live.enable(enter, guard.onWindowObservation(enter), guard.getActiveVerifiedContact(enter.nowMs), true, true)
            assertEquals(LiveReceptionStatus.ACTIVE, en.status)
            assertTrue(en.sessionToken > 0L)
            AgentRuntime.setWechatLiveState(en)
            return en.sessionToken
        }

        val wsOnline = java.util.concurrent.atomic.AtomicBoolean(true)
        val snapshots = CopyOnWriteArrayList<LiveReceptionStepResult>()
        val invalidatedCodes = CopyOnWriteArrayList<String>()
        var pushHandler: suspend (LiveInboundMessage) -> JSONObject = { _ ->
            JSONObject().put("ok", true).put("accepted", true)
        }
        val coordinator = LiveReceptionFlushCoordinator(
            liveEngine = live,
            isWsOnline = { wsOnline.get() },
            pushLiveEvent = { msg -> pushHandler(msg) },
            onStateSnapshot = { snap ->
                snapshots.add(snap)
                AgentRuntime.setWechatLiveState(snap)
            },
            onSessionInvalidatedByServer = { eval ->
                invalidatedCodes.add(eval.errorCode)
                guard.onScreenLockedOrOff()
            },
            onConnectionDropped = { token -> live.onConnectionStateChanged(false, expectedSessionToken = token) },
            retryDelayMs = 0L,
        )

        val token1 = startA11ySession(200_000L, "客户暂停甲", "wxid_pause_a")
        val msg1Body = initial + listOf(node(11, text = "咨询首单", bounds = intArrayOf(145, 340, 500, 400)))
        val msg1Screen = chatScreen("客户暂停甲", msg1Body, nowMs = 201_000L)
        val step1 = live.step(msg1Screen, guard.onWindowObservation(msg1Screen), guard.getActiveVerifiedContact(msg1Screen.nowMs), true, true)
        assertEquals(1, step1.newlyQueuedCount)

        val gate1 = CompletableDeferred<JSONObject>()
        val started1 = CompletableDeferred<Unit>()
        pushHandler = {
            started1.complete(Unit)
            gate1.await()
        }
        val flush1 = async { coordinator.flushSession(token1) }
        withTimeout(2_000L) { started1.await() }

        val uncertainScreen1 = chatScreen(
            "客户暂停甲",
            msg1Body + listOf(node(12, text = "拍了拍", bounds = intArrayOf(260, 430, 720, 480))),
            nowMs = 201_200L,
        )
        val pausedRes1 = live.step(
            uncertainScreen1,
            guard.onWindowObservation(uncertainScreen1),
            guard.getActiveVerifiedContact(uncertainScreen1.nowMs),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, pausedRes1.status)
        assertEquals("CHAT_NOTICE_OR_BUBBLE_UNCERTAIN", pausedRes1.errorCode)
        assertFalse(pausedRes1.contactSessionInvalidated)
        val uncertainMsg1 = pausedRes1.messageZh

        gate1.complete(JSONObject().put("ok", true).put("accepted", true))
        withTimeout(2_000L) { flush1.await() }
        assertEquals(0, live.getPendingCount())
        assertEquals(1, live.getDeliveredCount())
        assertEquals(LiveReceptionStatus.PAUSED, live.getStatus())
        assertEquals("CHAT_NOTICE_OR_BUBBLE_UNCERTAIN", live.snapshotState().errorCode)
        assertEquals(uncertainMsg1, live.getStatusMessageZh())
        assertEquals("CHAT_NOTICE_OR_BUBBLE_UNCERTAIN", snapshots.last().errorCode)
        assertEquals(uncertainMsg1, snapshots.last().messageZh)
        assertEquals(1, snapshots.last().deliveredCount)
        assertEquals(0, snapshots.last().pendingCount)
        assertFalse(live.onConnectionStateChanged(true))

        val clearBody2 = msg1Body + listOf(
            node(12, text = "\"客户暂停甲\" 拍了拍我", bounds = intArrayOf(320, 430, 680, 470)),
            node(13, text = "清晰恢复消息", bounds = intArrayOf(145, 500, 520, 560)),
        )
        val clearScreen2 = chatScreen("客户暂停甲", clearBody2, nowMs = 201_400L)
        val recoveredStep2 = live.step(
            clearScreen2,
            guard.onWindowObservation(clearScreen2),
            guard.getActiveVerifiedContact(clearScreen2.nowMs),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, recoveredStep2.status)
        assertEquals("", recoveredStep2.errorCode)
        assertEquals(1, recoveredStep2.newlyQueuedCount)
        assertEquals(1, recoveredStep2.pendingCount)
        assertEquals(1, recoveredStep2.deliveredCount)
        assertEquals(token1, recoveredStep2.sessionToken)

        pushHandler = { JSONObject().put("ok", true).put("accepted", true) }
        withTimeout(2_000L) { coordinator.flushSession(token1) }
        assertEquals(0, live.getPendingCount())
        assertEquals(2, live.getDeliveredCount())
        assertEquals(LiveReceptionStatus.ACTIVE, live.getStatus())
        assertEquals("", live.snapshotState().errorCode)

        val msg3Body = clearBody2 + listOf(node(14, text = "待重试暂停消息", bounds = intArrayOf(145, 590, 540, 650)))
        val msg3Screen = chatScreen("客户暂停甲", msg3Body, nowMs = 202_000L)
        val step3 = live.step(msg3Screen, guard.onWindowObservation(msg3Screen), guard.getActiveVerifiedContact(msg3Screen.nowMs), true, true)
        assertEquals(1, step3.newlyQueuedCount)
        val msg3 = live.peekNextPending()!!

        val gate3 = CompletableDeferred<JSONObject>()
        val started3 = CompletableDeferred<Unit>()
        pushHandler = {
            started3.complete(Unit)
            gate3.await()
        }
        val flush3 = async { coordinator.flushSession(token1) }
        withTimeout(2_000L) { started3.await() }

        val uncertainScreen3 = chatScreen(
            "客户暂停甲",
            msg3Body + listOf(node(15, text = "拍了拍", bounds = intArrayOf(260, 680, 720, 730))),
            nowMs = 202_200L,
        )
        val pausedRes3 = live.step(
            uncertainScreen3,
            guard.onWindowObservation(uncertainScreen3),
            guard.getActiveVerifiedContact(uncertainScreen3.nowMs),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, pausedRes3.status)
        assertEquals("CHAT_NOTICE_OR_BUBBLE_UNCERTAIN", pausedRes3.errorCode)
        val uncertainMsg3 = pausedRes3.messageZh

        gate3.complete(
            JSONObject()
                .put("ok", false)
                .put("accepted", false)
                .put("error_code", "TEMPORARY_RETRY")
        )
        withTimeout(2_000L) { flush3.await() }
        assertEquals(1, live.getPendingCount())
        assertEquals(2, live.getDeliveredCount())
        assertEquals(listOf(msg3.dedupeKey), live.peekAllPending().map { it.dedupeKey })
        assertEquals(LiveReceptionStatus.PAUSED, live.getStatus())
        assertEquals("CHAT_NOTICE_OR_BUBBLE_UNCERTAIN", live.snapshotState().errorCode)
        assertEquals(uncertainMsg3, live.getStatusMessageZh())
        assertEquals("CHAT_NOTICE_OR_BUBBLE_UNCERTAIN", snapshots.last().errorCode)
        assertEquals(uncertainMsg3, snapshots.last().messageZh)
        assertFalse(live.onConnectionStateChanged(true))

        val clearScreen3 = chatScreen("客户暂停甲", msg3Body, nowMs = 202_400L)
        val recoveredStep3 = live.step(
            clearScreen3,
            guard.onWindowObservation(clearScreen3),
            guard.getActiveVerifiedContact(clearScreen3.nowMs),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, recoveredStep3.status)
        assertEquals("", recoveredStep3.errorCode)
        assertEquals(0, recoveredStep3.newlyQueuedCount)
        assertEquals(1, recoveredStep3.pendingCount)
        assertEquals(2, recoveredStep3.deliveredCount)
        assertEquals(token1, recoveredStep3.sessionToken)

        var retriedMsg3: LiveInboundMessage? = null
        pushHandler = { msg ->
            retriedMsg3 = msg
            JSONObject().put("ok", true).put("accepted", true)
        }
        withTimeout(2_000L) { coordinator.flushSession(token1) }
        assertEquals(msg3.dedupeKey, retriedMsg3!!.dedupeKey)
        assertEquals(0, live.getPendingCount())
        assertEquals(3, live.getDeliveredCount())
        assertEquals(LiveReceptionStatus.ACTIVE, live.getStatus())
        assertEquals("", live.snapshotState().errorCode)

        val msg4Body = msg3Body + listOf(node(16, text = "锚点暂停前消息", bounds = intArrayOf(145, 680, 560, 740)))
        val msg4Screen = chatScreen("客户暂停甲", msg4Body, nowMs = 203_000L)
        assertEquals(1, live.step(msg4Screen, guard.onWindowObservation(msg4Screen), guard.getActiveVerifiedContact(msg4Screen.nowMs), true, true).newlyQueuedCount)
        val msg4 = live.peekNextPending()!!
        live.onScrollEvent(scrolledUp = true, nowMs = 203_100L)
        val historyScreen = chatScreen(
            "客户暂停甲",
            listOf(
                node(1, text = "更早历史1", bounds = intArrayOf(145, 220, 480, 280)),
                node(2, text = "更早历史2", bounds = intArrayOf(145, 310, 480, 370)),
            ),
            nowMs = 203_200L,
        )
        val anchorPaused = live.step(
            historyScreen,
            guard.onWindowObservation(historyScreen),
            guard.getActiveVerifiedContact(historyScreen.nowMs),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, anchorPaused.status)
        assertEquals("LIVE_ANCHOR_LOST", anchorPaused.errorCode)
        val anchorPausedMsg = anchorPaused.messageZh

        val anchorFailEval = live.onLivePushOutcome(
            dedupeKey = msg4.dedupeKey,
            ack = null,
            error = IllegalStateException("SERVER_ACK_TIMEOUT"),
            expectedSessionToken = token1,
        )
        assertFalse(anchorFailEval.accepted)
        assertEquals(1, live.getPendingCount())
        assertEquals(3, live.getDeliveredCount())
        assertEquals(LiveReceptionStatus.PAUSED, live.getStatus())
        assertEquals("LIVE_ANCHOR_LOST", live.snapshotState().errorCode)
        assertEquals(anchorPausedMsg, live.getStatusMessageZh())

        val anchorOkEval = live.onLivePushOutcome(
            dedupeKey = msg4.dedupeKey,
            ack = JSONObject().put("ok", true).put("accepted", true),
            error = null,
            expectedSessionToken = token1,
        )
        assertTrue(anchorOkEval.accepted)
        assertEquals(0, live.getPendingCount())
        assertEquals(4, live.getDeliveredCount())
        assertEquals(LiveReceptionStatus.PAUSED, live.getStatus())
        assertEquals("LIVE_ANCHOR_LOST", live.snapshotState().errorCode)
        assertEquals(anchorPausedMsg, live.getStatusMessageZh())
        assertFalse(live.onConnectionStateChanged(true))

        val token2 = startA11ySession(210_000L, "客户暂停乙", "wxid_pause_b")
        assertTrue(token2 > token1)
        val staleAfterReset = live.onLivePushOutcome(
            dedupeKey = msg4.dedupeKey,
            ack = JSONObject().put("ok", false).put("accepted", false).put("error_code", "CONTACT_VERIFICATION_EXPIRED"),
            error = null,
            expectedSessionToken = token1,
        )
        assertTrue(staleAfterReset.staleSessionIgnored)
        assertEquals(token2, live.currentSessionToken())
        assertEquals(LiveReceptionStatus.ACTIVE, live.getStatus())

        val msg5Body = initial + listOf(node(11, text = "断线与失效测试", bounds = intArrayOf(145, 340, 560, 400)))
        val msg5Screen = chatScreen("客户暂停乙", msg5Body, nowMs = 211_000L)
        assertEquals(1, live.step(msg5Screen, guard.onWindowObservation(msg5Screen), guard.getActiveVerifiedContact(msg5Screen.nowMs), true, true).newlyQueuedCount)
        val msg5 = live.peekNextPending()!!
        assertTrue(live.onConnectionStateChanged(false, expectedSessionToken = token2))
        val offlineMsg = live.getStatusMessageZh()
        assertEquals("WS_OFFLINE", live.snapshotState().errorCode)

        assertFalse(
            live.onLivePushOutcome(
                dedupeKey = msg5.dedupeKey,
                ack = JSONObject().put("ok", false).put("accepted", false).put("error_code", "TEMPORARY_RETRY"),
                error = null,
                expectedSessionToken = token2,
            ).accepted
        )
        assertEquals(1, live.getPendingCount())
        assertEquals(0, live.getDeliveredCount())
        assertEquals("WS_OFFLINE", live.snapshotState().errorCode)
        assertEquals(offlineMsg, live.getStatusMessageZh())

        assertTrue(
            live.onLivePushOutcome(
                dedupeKey = msg5.dedupeKey,
                ack = JSONObject().put("ok", true).put("accepted", true),
                error = null,
                expectedSessionToken = token2,
            ).accepted
        )
        assertEquals(0, live.getPendingCount())
        assertEquals(1, live.getDeliveredCount())
        assertEquals("WS_OFFLINE", live.snapshotState().errorCode)
        assertEquals(offlineMsg, live.getStatusMessageZh())
        assertTrue(live.onConnectionStateChanged(true, expectedSessionToken = token2))
        assertEquals(LiveReceptionStatus.ACTIVE, live.getStatus())

        val msg6Body = msg5Body + listOf(node(12, text = "暂停期间身份失效", bounds = intArrayOf(145, 430, 560, 490)))
        val msg6Screen = chatScreen("客户暂停乙", msg6Body, nowMs = 212_000L)
        assertEquals(1, live.step(msg6Screen, guard.onWindowObservation(msg6Screen), guard.getActiveVerifiedContact(msg6Screen.nowMs), true, true).newlyQueuedCount)
        val gate6 = CompletableDeferred<JSONObject>()
        val started6 = CompletableDeferred<Unit>()
        pushHandler = {
            started6.complete(Unit)
            gate6.await()
        }
        val flush6 = async { coordinator.flushSession(token2) }
        withTimeout(2_000L) { started6.await() }

        val uncertain6 = chatScreen(
            "客户暂停乙",
            msg6Body + listOf(node(13, text = "拍了拍", bounds = intArrayOf(260, 520, 720, 570))),
            nowMs = 212_200L,
        )
        assertEquals(
            "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
            live.step(uncertain6, guard.onWindowObservation(uncertain6), guard.getActiveVerifiedContact(uncertain6.nowMs), true, true).errorCode,
        )
        gate6.complete(
            JSONObject()
                .put("ok", false)
                .put("accepted", false)
                .put("error_code", "CONTACT_VERIFICATION_EXPIRED")
        )
        withTimeout(2_000L) { flush6.await() }
        assertEquals(listOf("CONTACT_VERIFICATION_EXPIRED"), invalidatedCodes.toList())
        assertEquals(0L, live.currentSessionToken())
        assertEquals(LiveReceptionStatus.PAUSED, live.getStatus())
        assertEquals("CONTACT_VERIFICATION_EXPIRED", live.snapshotState().errorCode)
        assertEquals(0, live.getPendingCount())

        val vOcr = verifyThroughContinuousFlow(
            guard = guard,
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_primary_01",
            chatTitle = "客户暂停OCR",
            contactWechatId = "wxid_pause_ocr",
            initialBody = initial,
            baseTimeMs = 220_000L,
        )
        assertTrue(vOcr.ok)
        assertNotNull(guard.confirmServerContactVerification(vOcr.session!!.verificationId, "cv_pause_ocr", "sub_pause", 4))
        val ocrObs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 96, nowMs = 220_500L)
        val ocrGuard = guard.onWindowObservation(chatScreen("客户暂停OCR", initial, nowMs = 220_500L))
        val ocrSess = guard.getActiveVerifiedContact(220_500L)
        val ocrBase = listOf(
            OcrLineBlock("客户暂停OCR", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("初始基线", intArrayOf(150, 220, 400, 265)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val ocrEnable = live.enableFromOcr(ocrBase, ocrObs, ocrGuard, ocrSess, wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true)
        assertEquals(LiveReceptionStatus.ACTIVE, ocrEnable.status)
        val token3 = ocrEnable.sessionToken
        assertTrue(token3 > token2)

        val ocrMsgBlocks = listOf(
            OcrLineBlock("客户暂停OCR", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("初始基线", intArrayOf(150, 220, 400, 265)),
            OcrLineBlock("OCR待确认消息", intArrayOf(150, 300, 460, 345)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val ocrStep1 = live.stepFromOcr(
            ocrBlocks = ocrMsgBlocks,
            input = ocrObs.copy(nowMs = 221_000L),
            guardDecision = ocrGuard,
            contactSession = ocrSess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 221_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(1, ocrStep1.newlyQueuedCount)
        val ocrMsg = live.peekNextPending()!!

        live.beginOcrConsentSuspension(expectedWindowId = 96, nowMs = 221_200L)
        val consentPause = live.step(
            input = WindowObservationInput(
                pkg = "com.android.systemui",
                activity = ".media.MediaProjectionPermissionActivity",
                windowTitle = "开始录制或投屏？",
                windowId = 999,
                nowMs = 221_300L,
            ),
            guardDecision = GuardDecision(allowed = false, source = WeChatWindowSource.NON_WECHAT),
            contactSession = ocrSess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 221_300L,
        )
        assertEquals(LiveReceptionStatus.PAUSED, consentPause.status)
        assertEquals("OCR_CONSENT_SUSPENDED", consentPause.errorCode)
        val consentPauseMsg = consentPause.messageZh

        assertFalse(
            live.onLivePushOutcome(
                dedupeKey = ocrMsg.dedupeKey,
                ack = null,
                error = IllegalStateException("SERVER_ACK_TIMEOUT"),
                expectedSessionToken = token3,
            ).accepted
        )
        assertEquals(1, live.getPendingCount())
        assertEquals(0, live.getDeliveredCount())
        assertEquals(LiveReceptionStatus.PAUSED, live.getStatus())
        assertEquals("OCR_CONSENT_SUSPENDED", live.snapshotState().errorCode)
        assertEquals(consentPauseMsg, live.getStatusMessageZh())

        assertTrue(
            live.onLivePushOutcome(
                dedupeKey = ocrMsg.dedupeKey,
                ack = JSONObject().put("ok", true).put("accepted", true),
                error = null,
                expectedSessionToken = token3,
            ).accepted
        )
        assertEquals(0, live.getPendingCount())
        assertEquals(1, live.getDeliveredCount())
        assertEquals(LiveReceptionStatus.PAUSED, live.getStatus())
        assertEquals("OCR_CONSENT_SUSPENDED", live.snapshotState().errorCode)
        assertEquals(consentPauseMsg, live.getStatusMessageZh())

        val staleOldAckOnOcr = live.onLivePushOutcome(
            dedupeKey = msg5.dedupeKey,
            ack = JSONObject().put("ok", true).put("accepted", true),
            error = null,
            expectedSessionToken = token2,
        )
        assertTrue(staleOldAckOnOcr.staleSessionIgnored)
        assertEquals(token3, live.currentSessionToken())
        assertEquals("OCR_CONSENT_SUSPENDED", live.snapshotState().errorCode)
        assertEquals(consentPauseMsg, live.getStatusMessageZh())

        assertTrue(live.cancelOcrConsentSuspension())
        val ocrEnable2 = live.enableFromOcr(
            ocrBase,
            ocrObs.copy(nowMs = 222_000L),
            ocrGuard,
            ocrSess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 222_000L,
            explicitOneTimeUserConsent = true,
        )
        val token4 = ocrEnable2.sessionToken
        assertTrue(token4 > token3)
        val ocrStep2 = live.stepFromOcr(
            ocrBlocks = ocrMsgBlocks,
            input = ocrObs.copy(nowMs = 222_500L),
            guardDecision = ocrGuard,
            contactSession = ocrSess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 222_500L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(1, ocrStep2.newlyQueuedCount)
        val ocrMsg2 = live.peekNextPending()!!
        val ocrLowConf = live.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("客户暂停OCR", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("初始基线", intArrayOf(150, 220, 400, 265)),
                OcrLineBlock("OCR待确认消息", intArrayOf(150, 300, 460, 345)),
                OcrLineBlock("模糊验证码", intArrayOf(150, 380, 360, 425), confidence = 0.4f),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = ocrObs.copy(nowMs = 222_700L),
            guardDecision = ocrGuard,
            contactSession = ocrSess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 222_700L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, ocrLowConf.status)
        assertEquals("OCR_LOW_CONFIDENCE", ocrLowConf.errorCode)
        val ocrLowConfMsg = ocrLowConf.messageZh

        assertTrue(
            live.onLivePushOutcome(
                dedupeKey = ocrMsg2.dedupeKey,
                ack = JSONObject().put("ok", true).put("accepted", true),
                error = null,
                expectedSessionToken = token4,
            ).accepted
        )
        assertEquals(0, live.getPendingCount())
        assertEquals(1, live.getDeliveredCount())
        assertEquals("OCR_LOW_CONFIDENCE", live.snapshotState().errorCode)
        assertEquals(ocrLowConfMsg, live.getStatusMessageZh())
        assertTrue(live.canResumeOcrIncrement(guardDecision = ocrGuard, contactSession = ocrSess))

        val ocrRecovered = live.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("客户暂停OCR", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("初始基线", intArrayOf(150, 220, 400, 265)),
                OcrLineBlock("OCR待确认消息", intArrayOf(150, 300, 460, 345)),
                OcrLineBlock("清晰验证码 8899", intArrayOf(150, 380, 460, 425)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = ocrObs.copy(nowMs = 223_000L),
            guardDecision = ocrGuard,
            contactSession = ocrSess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = 223_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, ocrRecovered.status)
        assertEquals("", ocrRecovered.errorCode)
        assertEquals(1, ocrRecovered.newlyQueuedCount)
        assertEquals(1, ocrRecovered.pendingCount)
        assertEquals(1, ocrRecovered.deliveredCount)
    }

    @Test
    fun repeatedIdenticalBaselineMessagesAndAmbiguousContinuityNeverSwallowOrResend() {
        val guard = WeChatGuardEngine(
            WeChatIsolationConfig(
                sameDeviceDualMode = true,
                boundWechatId = "wxid_cs_primary_01",
                subscriptionId = "sub_dup",
                bindingVersion = 2,
            )
        )
        val live = WeChatLiveReceptionEngine()
        val twoSameBaseline = listOf(
            node(10, text = "好的", bounds = intArrayOf(145, 240, 360, 310)),
            node(11, text = "好的", bounds = intArrayOf(145, 340, 360, 410)),
        )
        val vRes = verifyThroughContinuousFlow(
            guard = guard,
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_primary_01",
            chatTitle = "李女士",
            contactWechatId = "wxid_li_dup_1",
            initialBody = twoSameBaseline,
        )
        assertTrue(vRes.ok)
        assertNotNull(guard.confirmServerContactVerification(vRes.session!!.verificationId, "cv_dup_1", "sub_dup", 2))

        val enter = chatScreen("李女士", twoSameBaseline, nowMs = 1_766_220_000_500L)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            live.enable(enter, guard.onWindowObservation(enter), guard.getActiveVerifiedContact(enter.nowMs), true, true).status,
        )

        val unchangedStep = live.step(
            chatScreen("李女士", twoSameBaseline, nowMs = 1_766_220_001_000L),
            guard.onWindowObservation(enter.copy(nowMs = 1_766_220_001_000L)),
            guard.getActiveVerifiedContact(1_766_220_001_000L),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, unchangedStep.status)
        assertEquals(0, unchangedStep.newlyQueuedCount)
        assertEquals(0, live.getPendingCount())

        val threeSameBody = twoSameBaseline + listOf(
            node(12, text = "好的", bounds = intArrayOf(145, 440, 360, 510)),
        )
        val threeSameInput = chatScreen("李女士", threeSameBody, nowMs = 1_766_220_002_000L)
        val thirdStep = live.step(
            threeSameInput,
            guard.onWindowObservation(threeSameInput),
            guard.getActiveVerifiedContact(threeSameInput.nowMs),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, thirdStep.status)
        assertEquals(1, thirdStep.newlyQueuedCount)
        assertEquals(1, live.getPendingCount())
        val thirdMsg = live.peekNextPending()!!
        assertEquals("好的", thirdMsg.contentText)

        val unchangedAfterThird = live.step(
            threeSameInput.copy(nowMs = 1_766_220_002_500L),
            guard.onWindowObservation(threeSameInput.copy(nowMs = 1_766_220_002_500L)),
            guard.getActiveVerifiedContact(1_766_220_002_500L),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, unchangedAfterThird.status)
        assertEquals(0, unchangedAfterThird.newlyQueuedCount)
        assertEquals(1, live.getPendingCount())
        assertTrue(
            live.onLivePushOutcome(
                thirdMsg.dedupeKey,
                JSONObject().put("ok", true).put("accepted", true),
                null,
                expectedSessionToken = thirdStep.sessionToken,
            ).accepted
        )
        assertEquals(0, live.getPendingCount())
        assertEquals(1, live.getDeliveredCount())

        val fourSameBody = threeSameBody + listOf(
            node(13, text = "好的", bounds = intArrayOf(145, 540, 360, 610)),
        )
        val fourSameInput = chatScreen("李女士", fourSameBody, nowMs = 1_766_220_003_000L)
        val fourthStep = live.step(
            fourSameInput,
            guard.onWindowObservation(fourSameInput),
            guard.getActiveVerifiedContact(fourSameInput.nowMs),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, fourthStep.status)
        assertEquals(1, fourthStep.newlyQueuedCount)
        val fourthMsg = live.peekNextPending()!!
        assertEquals("好的", fourthMsg.contentText)
        assertNotEquals(thirdMsg.sourceMsgId, fourthMsg.sourceMsgId)
        assertNotEquals(thirdMsg.dedupeKey, fourthMsg.dedupeKey)
        assertTrue(
            live.onLivePushOutcome(
                fourthMsg.dedupeKey,
                JSONObject().put("ok", true).put("accepted", true),
                null,
                expectedSessionToken = fourthStep.sessionToken,
            ).accepted
        )

        val normalFollowupBody = fourSameBody + listOf(
            node(14, text = "收到请确认", bounds = intArrayOf(145, 640, 520, 710)),
        )
        val normalFollowupInput = chatScreen("李女士", normalFollowupBody, nowMs = 1_766_220_004_000L)
        val normalFollowupStep = live.step(
            normalFollowupInput,
            guard.onWindowObservation(normalFollowupInput),
            guard.getActiveVerifiedContact(normalFollowupInput.nowMs),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, normalFollowupStep.status)
        assertEquals(1, normalFollowupStep.newlyQueuedCount)
        assertEquals("收到请确认", live.peekNextPending()!!.contentText)
        assertTrue(
            live.onLivePushOutcome(
                live.peekNextPending()!!.dedupeKey,
                JSONObject().put("ok", true).put("accepted", true),
                null,
                expectedSessionToken = normalFollowupStep.sessionToken,
            ).accepted
        )

        val enterMulti = chatScreen("李女士", twoSameBaseline, nowMs = 1_766_220_010_000L)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            live.enable(enterMulti, guard.onWindowObservation(enterMulti), guard.getActiveVerifiedContact(enterMulti.nowMs), true, true).status,
        )
        val batchTwoDuplicates = twoSameBaseline + listOf(
            node(12, text = "好的", bounds = intArrayOf(145, 440, 360, 510)),
            node(13, text = "好的", bounds = intArrayOf(145, 540, 360, 610)),
        )
        val batchInput = chatScreen("李女士", batchTwoDuplicates, nowMs = 1_766_220_011_000L)
        val batchStep = live.step(
            batchInput,
            guard.onWindowObservation(batchInput),
            guard.getActiveVerifiedContact(batchInput.nowMs),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, batchStep.status)
        assertEquals(2, batchStep.newlyQueuedCount)
        val queuedBatch = live.peekAllPending()
        assertEquals(listOf("好的", "好的"), queuedBatch.map { it.contentText })
        assertNotEquals(queuedBatch[0].sourceMsgId, queuedBatch[1].sourceMsgId)
        assertNotEquals(queuedBatch[0].dedupeKey, queuedBatch[1].dedupeKey)

        val prefixedBaseline = listOf(
            node(9, text = "早安", bounds = intArrayOf(145, 160, 360, 220)),
            node(10, text = "好的", bounds = intArrayOf(145, 250, 360, 320)),
            node(11, text = "好的", bounds = intArrayOf(145, 350, 360, 420)),
        )
        val enterTrunc = chatScreen("李女士", prefixedBaseline, nowMs = 1_766_220_020_000L)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            live.enable(enterTrunc, guard.onWindowObservation(enterTrunc), guard.getActiveVerifiedContact(enterTrunc.nowMs), true, true).status,
        )
        val topTruncated = listOf(
            node(10, text = "好的", bounds = intArrayOf(145, 250, 360, 320)),
            node(11, text = "好的", bounds = intArrayOf(145, 350, 360, 420)),
        )
        val truncInput = chatScreen("李女士", topTruncated, nowMs = 1_766_220_021_000L)
        val truncStep = live.step(
            truncInput,
            guard.onWindowObservation(truncInput),
            guard.getActiveVerifiedContact(truncInput.nowMs),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, truncStep.status)
        assertEquals(0, truncStep.newlyQueuedCount)
        assertEquals(0, live.getPendingCount())

        val lowerTwoBaseline = listOf(
            node(10, text = "好的", bounds = intArrayOf(145, 500, 360, 570)),
            node(11, text = "好的", bounds = intArrayOf(145, 600, 360, 670)),
        )
        val enterLower = chatScreen("李女士", lowerTwoBaseline, nowMs = 1_766_220_030_000L)
        val enterLowerRes = live.enable(enterLower, guard.onWindowObservation(enterLower), guard.getActiveVerifiedContact(enterLower.nowMs), true, true)
        assertEquals(LiveReceptionStatus.ACTIVE, enterLowerRes.status)
        val normalPendingBeforePause = chatScreen(
            "李女士",
            lowerTwoBaseline + listOf(node(12, text = "待延迟回执消息", bounds = intArrayOf(145, 700, 520, 770))),
            nowMs = 1_766_220_030_500L,
        )
        assertEquals(
            1,
            live.step(
                normalPendingBeforePause,
                guard.onWindowObservation(normalPendingBeforePause),
                guard.getActiveVerifiedContact(normalPendingBeforePause.nowMs),
                true,
                true,
            ).newlyQueuedCount,
        )
        val delayedMsg = live.peekNextPending()!!

        val enterAmbiguousBase = chatScreen("李女士", lowerTwoBaseline, nowMs = 1_766_220_031_000L)
        val ambToken = live.enable(
            enterAmbiguousBase,
            guard.onWindowObservation(enterAmbiguousBase),
            guard.getActiveVerifiedContact(enterAmbiguousBase.nowMs),
            true,
            true,
        ).sessionToken
        val pendingBeforeAmbiguous = chatScreen(
            "李女士",
            lowerTwoBaseline + listOf(node(12, text = "确认下单", bounds = intArrayOf(145, 700, 480, 770))),
            nowMs = 1_766_220_031_200L,
        )
        assertEquals(
            1,
            live.step(
                pendingBeforeAmbiguous,
                guard.onWindowObservation(pendingBeforeAmbiguous),
                guard.getActiveVerifiedContact(pendingBeforeAmbiguous.nowMs),
                true,
                true,
            ).newlyQueuedCount,
        )
        val ambPendingMsg = live.peekNextPending()!!
        assertNotEquals(delayedMsg.dedupeKey, ambPendingMsg.dedupeKey)

        val enterPureAmbig = chatScreen("李女士", lowerTwoBaseline, nowMs = 1_766_220_032_000L)
        live.enable(enterPureAmbig, guard.onWindowObservation(enterPureAmbig), guard.getActiveVerifiedContact(enterPureAmbig.nowMs), true, true)
        val ambiguousShifted = listOf(
            node(9, text = "好的", bounds = intArrayOf(145, 400, 360, 470)),
            node(10, text = "好的", bounds = intArrayOf(145, 500, 360, 570)),
            node(11, text = "好的", bounds = intArrayOf(145, 600, 360, 670)),
        )
        val ambInput = chatScreen("李女士", ambiguousShifted, nowMs = 1_766_220_032_500L)
        val ambStep = live.step(
            ambInput,
            guard.onWindowObservation(ambInput),
            guard.getActiveVerifiedContact(ambInput.nowMs),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, ambStep.status)
        assertEquals("LIVE_ANCHOR_LOST", ambStep.errorCode)
        assertEquals(0, ambStep.newlyQueuedCount)
        assertEquals(0, live.getPendingCount())
        assertTrue(ambStep.messageZh.contains("核对"))
        assertFalse(ambStep.contactSessionInvalidated)

        live.enable(enterLower, guard.onWindowObservation(enterLower), guard.getActiveVerifiedContact(enterLower.nowMs), true, true)
        val scrollEventToken = live.currentSessionToken()
        assertEquals(
            1,
            live.step(
                normalPendingBeforePause,
                guard.onWindowObservation(normalPendingBeforePause),
                guard.getActiveVerifiedContact(normalPendingBeforePause.nowMs),
                true,
                true,
            ).newlyQueuedCount,
        )
        val pendingDelayed2 = live.peekNextPending()!!
        val scrolledBase = listOf(
            node(10, text = "好的", bounds = intArrayOf(145, 240, 360, 310)),
            node(11, text = "好的", bounds = intArrayOf(145, 340, 360, 410)),
        )
        live.enable(
            chatScreen("李女士", scrolledBase, nowMs = 1_766_220_040_000L),
            guard.onWindowObservation(chatScreen("李女士", scrolledBase, nowMs = 1_766_220_040_000L)),
            guard.getActiveVerifiedContact(1_766_220_040_000L),
            true,
            true,
        )
        val postToken = live.currentSessionToken()
        assertTrue(postToken > scrollEventToken)
        val msgForDelayedPause = live.step(
            chatScreen("李女士", scrolledBase + listOf(node(12, text = "待确认延迟消息", bounds = intArrayOf(145, 440, 540, 510))), nowMs = 1_766_220_040_500L),
            guard.onWindowObservation(chatScreen("李女士", scrolledBase, nowMs = 1_766_220_040_500L)),
            guard.getActiveVerifiedContact(1_766_220_040_500L),
            true,
            true,
        )
        assertEquals(1, msgForDelayedPause.newlyQueuedCount)
        val delayedPauseMsg = live.peekNextPending()!!
        live.onScrollEvent(scrolledUp = true, nowMs = 1_766_220_041_000L)
        val scrollDupInput = chatScreen(
            "李女士",
            scrolledBase + listOf(
                node(12, text = "待确认延迟消息", bounds = intArrayOf(145, 440, 540, 510)),
                node(13, text = "待确认延迟消息", bounds = intArrayOf(145, 540, 540, 610)),
            ),
            nowMs = 1_766_220_041_200L,
        )
        val scrollDupStep = live.step(
            scrollDupInput,
            guard.onWindowObservation(scrollDupInput),
            guard.getActiveVerifiedContact(scrollDupInput.nowMs),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, scrollDupStep.status)
        assertEquals("LIVE_ANCHOR_LOST", scrollDupStep.errorCode)
        assertEquals(0, scrollDupStep.newlyQueuedCount)
        val pausedMsgBeforeAck = live.getStatusMessageZh()
        assertTrue(
            live.onLivePushOutcome(
                delayedPauseMsg.dedupeKey,
                JSONObject().put("ok", true).put("accepted", true),
                null,
                expectedSessionToken = postToken,
            ).accepted
        )
        assertEquals(0, live.getPendingCount())
        assertEquals(1, live.getDeliveredCount())
        assertEquals(LiveReceptionStatus.PAUSED, live.getStatus())
        assertEquals("LIVE_ANCHOR_LOST", live.snapshotState().errorCode)
        assertEquals(pausedMsgBeforeAck, live.getStatusMessageZh())
        assertTrue(
            live.onLivePushOutcome(
                pendingDelayed2.dedupeKey,
                JSONObject().put("ok", true).put("accepted", true),
                null,
                expectedSessionToken = scrollEventToken,
            ).staleSessionIgnored
        )
        assertTrue(ambToken > 0L)

        val historyWithRepeat = listOf(
            node(1, text = "好的", bounds = intArrayOf(145, 160, 360, 220)),
            node(2, text = "好的", bounds = intArrayOf(145, 240, 360, 300)),
            node(3, text = "昨天旧消息1", bounds = intArrayOf(145, 320, 500, 380)),
            node(4, text = "昨天旧消息2", bounds = intArrayOf(145, 400, 500, 460)),
            node(5, text = "好的", bounds = intArrayOf(145, 480, 360, 540)),
            node(6, text = "好的", bounds = intArrayOf(145, 560, 360, 620)),
        )
        val enterHist = chatScreen("李女士", historyWithRepeat, nowMs = 1_766_220_050_000L)
        val enterHistConfirm = enterHist.copy(
            osWindowUserMatchPrimary = true,
            visibleWindows = listOf(
                VisibleWindowMeta(
                    pkg = WECHAT_PACKAGE,
                    windowTitle = "微信",
                    windowId = enterHist.windowId,
                    isFocused = true,
                    isActive = true,
                    osWindowUserMatchPrimary = true,
                    rootReadable = true,
                )
            ),
        )
        assertEquals(
            "",
            live.confirmReturnedToLatestPosition(enterHistConfirm, guard.onWindowObservation(enterHistConfirm), guard.getActiveVerifiedContact(enterHistConfirm.nowMs), true).errorCode,
        )
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            live.enable(enterHist, guard.onWindowObservation(enterHist), guard.getActiveVerifiedContact(enterHist.nowMs), true, true).status,
        )
        val scrolledToEarlierRepeat = listOf(
            node(1, text = "好的", bounds = intArrayOf(145, 160, 360, 220)),
            node(2, text = "好的", bounds = intArrayOf(145, 240, 360, 300)),
            node(3, text = "昨天旧消息1", bounds = intArrayOf(145, 320, 500, 380)),
            node(4, text = "昨天旧消息2", bounds = intArrayOf(145, 400, 500, 460)),
        )
        val scrolledHistInput = chatScreen("李女士", scrolledToEarlierRepeat, nowMs = 1_766_220_051_000L)
        val scrolledHistStep = live.step(
            scrolledHistInput,
            guard.onWindowObservation(scrolledHistInput),
            guard.getActiveVerifiedContact(scrolledHistInput.nowMs),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, scrolledHistStep.status)
        assertEquals("LIVE_ANCHOR_LOST", scrolledHistStep.errorCode)
        assertEquals(0, scrolledHistStep.newlyQueuedCount)
        assertEquals(0, live.getPendingCount())

        val singleTailBase = listOf(
            node(10, text = "你好", bounds = intArrayOf(145, 240, 360, 310)),
            node(11, text = "好的", bounds = intArrayOf(145, 340, 360, 410)),
        )
        val enterSingleTail = chatScreen("李女士", singleTailBase, nowMs = 1_766_220_055_000L)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            live.enable(enterSingleTail, guard.onWindowObservation(enterSingleTail), guard.getActiveVerifiedContact(enterSingleTail.nowMs), true, true).status,
        )
        val shiftedSingleTail = listOf(
            node(8, text = "好的", bounds = intArrayOf(145, 220, 360, 290)),
            node(9, text = "旧消息1", bounds = intArrayOf(145, 320, 500, 390)),
            node(10, text = "旧消息2", bounds = intArrayOf(145, 420, 500, 490)),
        )
        val singleTailStep = live.step(
            chatScreen("李女士", shiftedSingleTail, nowMs = 1_766_220_056_000L),
            guard.onWindowObservation(chatScreen("李女士", shiftedSingleTail, nowMs = 1_766_220_056_000L)),
            guard.getActiveVerifiedContact(1_766_220_056_000L),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, singleTailStep.status)
        assertEquals("LIVE_ANCHOR_LOST", singleTailStep.errorCode)
        assertEquals(0, singleTailStep.newlyQueuedCount)
        assertEquals(0, live.getPendingCount())

        val ocrSess = VerifiedContactSession(
            verificationId = "v_ocr_dup",
            role = ContactVerificationRole.CUSTOMER,
            stableContactId = "wxid_li_dup_1",
            displayTitle = "李女士",
            primaryWechatId = "wxid_cs_primary_01",
            chatWindowTitle = "李女士",
            sourceProof = SOURCE_PROOF_OCR_CONTACT_PROFILE,
            serverVerificationId = "cv_dup_1",
            verifiedAtMs = 1_766_220_060_000L,
            expiresAtMs = 1_766_220_660_000L,
        )
        val ocrGuard = GuardDecision(
            allowed = true,
            source = WeChatWindowSource.PRIMARY_VERIFIED,
            activeCloneSlot = WeChatSlot.PRIMARY.wire,
            observedWechatId = "wxid_cs_primary_01",
            inAppAccountVerified = true,
        )
        val ocrObs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 99, nowMs = 1_766_220_061_000L)
        val ocrTwoSame = listOf(
            OcrLineBlock("李女士", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("好的", intArrayOf(150, 230, 320, 280)),
            OcrLineBlock("好的", intArrayOf(150, 310, 320, 360)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            live.enableFromOcr(ocrTwoSame, ocrObs, ocrGuard, ocrSess, true, true, explicitOneTimeUserConsent = true).status,
        )
        val ocrThreeWithJitter = listOf(
            OcrLineBlock("李女士", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("好的", intArrayOf(152, 233, 322, 282)),
            OcrLineBlock("好的", intArrayOf(149, 308, 319, 358)),
            OcrLineBlock("好的", intArrayOf(150, 390, 320, 440)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val ocrThird = live.stepFromOcr(
            ocrThreeWithJitter,
            ocrObs.copy(nowMs = 1_766_220_062_000L),
            ocrGuard,
            ocrSess,
            true,
            true,
            nowMs = 1_766_220_062_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, ocrThird.status)
        assertEquals(1, ocrThird.newlyQueuedCount)
        assertEquals("好的", live.peekNextPending()!!.contentText)
    }

    @Test
    fun unmanagedFirstContactAckAtomicallySyncsGuardAndSettingsWhileConflictsExpireSwitchAndStaleFailSafely() {
        var stored = AgentSettings(
            deviceId = "dev_u1",
            deviceToken = "tok_u1",
            wechatDualModeSameDevice = true,
            wechatCsCloneSlot = "primary",
            wechatCsBoundName = "客服",
            wechatCsBoundId = "wxid_cs_primary_01",
            wechatCsSubscriptionId = "",
            wechatCsBindingVersion = 0,
        )
        fun resetController(settings: AgentSettings = stored) {
            WeChatIsolationController.clearManagedProfile(settings = settings)
            WeChatIsolationController.disableLiveReception()
            WeChatIsolationController.syncSettings(settings)
        }
        fun verifyContact(nowMs: Long, title: String = "林女士", wxid: String = "wxid_lin_1"): VerifiedContactSession {
            val res = verifyThroughContinuousFlow(
                guard = WeChatIsolationController.engine,
                role = ContactVerificationRole.CUSTOMER,
                primaryWechatId = "wxid_cs_primary_01",
                chatTitle = title,
                contactWechatId = wxid,
                initialBody = listOf(node(10, text = "你好", bounds = intArrayOf(145, 240, 420, 300))),
                baseTimeMs = nowMs,
            )
            assertTrue(res.reasonZh, res.ok)
            return res.session!!
        }

        try {
            resetController()
            val s1 = verifyContact(10_000L)
            val ack1 = JSONObject().put("ok", true).put("contact_verification_id", "cv_u1").put("subscription_id", "sub_u1").put("binding_version", 1)
            val eval1 = WeChatIsolationController.confirmContactVerificationFromServer(
                localVerificationId = s1.verificationId,
                ack = ack1,
                error = null,
                loadSettings = { stored },
                saveSettings = { stored = it },
                nowMs = 10_500L,
            )
            assertTrue(eval1.reasonZh, eval1.ok)
            assertEquals("sub_u1", stored.wechatCsSubscriptionId)
            assertEquals(1, stored.wechatCsBindingVersion)
            assertEquals("sub_u1", WeChatIsolationController.engine.getConfig().subscriptionId)
            assertEquals(1, WeChatIsolationController.engine.getConfig().bindingVersion)

            WeChatIsolationController.syncSettings(stored)
            val returnChat = chatScreen("林女士", listOf(node(10, text = "你好", bounds = intArrayOf(145, 240, 420, 300))), nowMs = 10_600L)
            val returnDec = WeChatIsolationController.engine.onWindowObservation(returnChat)
            val liveRes = WeChatIsolationController.enableLiveReception(returnChat, returnDec, wsOnline = true, screenUnlocked = true)
            assertEquals("${liveRes.errorCode}: ${liveRes.messageZh}", LiveReceptionStatus.ACTIVE, liveRes.status)

            val sConflict = verifyContact(20_000L, title = "王女士", wxid = "wxid_wang_1")
            val conflictAck = JSONObject().put("ok", true).put("contact_verification_id", "cv_c").put("subscription_id", "sub_other").put("binding_version", 2)
            val conflictEval = WeChatIsolationController.confirmContactVerificationFromServer(
                sConflict.verificationId, conflictAck, null, { stored }, { stored = it }, nowMs = 20_500L,
            )
            assertFalse(conflictEval.ok)
            assertEquals("CONTACT_BINDING_CONFLICT", conflictEval.errorCode)
            assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(20_510L))
            assertEquals("sub_u1", stored.wechatCsSubscriptionId)
            assertEquals(1, stored.wechatCsBindingVersion)

            val sExpired = verifyContact(30_000L, title = "周女士", wxid = "wxid_zhou_1")
            val expiredEval = WeChatIsolationController.confirmContactVerificationFromServer(
                sExpired.verificationId, ack1, null, { stored }, { stored = it }, nowMs = 30_000L + 400_000L,
            )
            assertFalse(expiredEval.ok)
            assertEquals("CONTACT_SESSION_EXPIRED", expiredEval.errorCode)
            assertNull(WeChatIsolationController.engine.getActiveVerifiedContact(30_400L))

            val sSwitch = verifyContact(40_000L, title = "赵女士", wxid = "wxid_zhao_1")
            stored = stored.copy(wechatCsBoundId = "wxid_other_cs")
            val switchEval = WeChatIsolationController.confirmContactVerificationFromServer(
                sSwitch.verificationId, ack1, null, { stored }, { stored = it }, nowMs = 40_500L,
            )
            assertFalse(switchEval.ok)
            assertEquals("WECHAT_ACCOUNT_CHANGED", switchEval.errorCode)
            assertEquals("sub_u1", stored.wechatCsSubscriptionId)
            stored = stored.copy(wechatCsBoundId = "wxid_cs_primary_01")

            resetController(stored)
            val sOld = verifyContact(50_000L, title = "陈女士", wxid = "wxid_chen_1")
            val sNew = verifyContact(51_000L, title = "刘女士", wxid = "wxid_liu_1")
            val staleEval = WeChatIsolationController.confirmContactVerificationFromServer(
                sOld.verificationId,
                JSONObject().put("ok", true).put("contact_verification_id", "cv_old").put("subscription_id", "sub_stale").put("binding_version", 9),
                null,
                { stored },
                { stored = it },
                nowMs = 51_500L,
            )
            assertTrue(staleEval.staleSessionIgnored)
            assertFalse(staleEval.ok)
            assertTrue(WeChatIsolationController.engine.isCurrentContactSession(sNew.verificationId))
            assertEquals("sub_u1", stored.wechatCsSubscriptionId)

            val managedBefore = stored.copy(wechatCsSubscriptionId = "sub_unmanaged_keep", wechatCsBindingVersion = 3)
            stored = managedBefore
            WeChatIsolationController.applyManagedProfile(
                WeChatManagedProfileState(
                    active = true,
                    deviceId = "dev_u1",
                    subscriptionId = "sub_managed_9",
                    bindingVersion = 9,
                    cloneSlot = "primary",
                    wechatId = "wxid_cs_primary_01",
                    wechatAccountName = "受管客服",
                ),
                settings = stored,
            )
            val sManaged = verifyContact(60_000L, title = "吴女士", wxid = "wxid_wu_1")
            val badManagedEval = WeChatIsolationController.confirmContactVerificationFromServer(
                sManaged.verificationId,
                JSONObject().put("ok", true).put("contact_verification_id", "cv_m_bad").put("subscription_id", "sub_evil").put("binding_version", 1),
                null,
                { stored },
                { stored = it },
                nowMs = 60_500L,
            )
            assertFalse(badManagedEval.ok)
            assertEquals("CONTACT_BINDING_CONFLICT", badManagedEval.errorCode)
            assertEquals(managedBefore, stored)
            assertEquals("sub_managed_9", WeChatIsolationController.getActiveManagedProfile().subscriptionId)
        } finally {
            WeChatIsolationController.disableLiveReception()
            WeChatIsolationController.clearManagedProfile()
        }
    }

    @Test
    fun localRawTextPreservesLongTailsForDedupAndRejectsOversizedPayloadsWithoutTruncation() {
        val prefix = "A".repeat(250)
        val longA = "${prefix}_TAIL_ALPHA"
        val longB = "${prefix}_TAIL_BETA"
        assertEquals(240, UiTreeExtractor.boundNodeText(longA, isPassword = false, maskPasswords = true, preserveFullText = false).length)
        assertEquals("***", UiTreeExtractor.boundNodeText(longA, isPassword = true, maskPasswords = true, preserveFullText = true))
        assertEquals(longA, UiTreeExtractor.boundNodeText(longA, isPassword = false, maskPasswords = true, preserveFullText = true))
        assertEquals(200, UiTreeExtractor.boundNodeDesc(longB, preserveFullText = false).length)
        assertEquals(longB, UiTreeExtractor.boundNodeDesc(longB, preserveFullText = true))

        val guard = WeChatGuardEngine(WeChatIsolationConfig(sameDeviceDualMode = true, boundWechatId = "wxid_cs_primary_01"))
        val meNodes = meTabNodes("wxid_cs_primary_01")
        val meDec = guard.onWindowObservation(
            WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                activity = ".ui.LauncherUI",
                windowId = 101,
                nodeCount = meNodes.size,
                nodes = meNodes,
                nowMs = 80_000L,
            )
        )
        assertTrue(meDec.allowed)

        val backfillInput = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            windowId = 101,
            nodeCount = 5,
            nodes = listOf(
                node(1, text = "长文客户", bounds = intArrayOf(300, 60, 700, 120)),
                node(2, text = longA, bounds = intArrayOf(145, 210, 780, 320)),
                UiNodeSummary(3, "TextView", "", "", longB, intArrayOf(145, 350, 780, 460), emptyList()),
                node(4, text = "", hint = "输入消息", cls = "EditText", bounds = intArrayOf(120, 880, 760, 960), flags = listOf("editable")),
                node(5, text = "发送", cls = "Button", bounds = intArrayOf(800, 880, 960, 960), flags = listOf("clickable")),
            ),
            nowMs = 80_100L,
        )
        val backfillRes = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = backfillInput,
            targetCustomerName = "长文客户",
            guardDecision = guard.onWindowObservation(backfillInput),
            expectedWechatId = "wxid_cs_primary_01",
        )
        assertTrue(backfillRes.errorReasonZh, backfillRes.ok)
        assertEquals(2, backfillRes.inboundMessages.size)
        assertEquals(longA, backfillRes.inboundMessages[0].text)
        assertEquals(longB, backfillRes.inboundMessages[1].text)
        assertNotEquals(backfillRes.inboundMessages[0].dedupeKey, backfillRes.inboundMessages[1].dedupeKey)
        assertNotEquals(backfillRes.inboundMessages[0].sourceMsgId, backfillRes.inboundMessages[1].sourceMsgId)
        val bkfWire = backfillRes.toWirePayload()
        assertEquals(longA, bkfWire.getJSONArray("messages").getJSONObject(0).getString("content_text"))
        assertEquals(longB, bkfWire.getJSONArray("messages").getJSONObject(1).getString("content_text"))

        val oversizedBackfill = WeChatChatBackfillVerifier.verifyAndExtractFromA11y(
            input = backfillInput,
            targetCustomerName = "长文客户",
            guardDecision = guard.onWindowObservation(backfillInput),
            expectedWechatId = "wxid_cs_primary_01",
            maxWireFrameBytes = 512,
        )
        assertFalse(oversizedBackfill.ok)
        assertEquals("EVENT_PAYLOAD_TOO_LARGE", oversizedBackfill.errorCode)
        assertTrue(oversizedBackfill.inboundMessages.isEmpty())

        val v = verifyThroughContinuousFlow(
            guard = guard,
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_primary_01",
            chatTitle = "长文客户",
            contactWechatId = "wxid_long_cust",
            initialBody = listOf(node(10, text = longA, bounds = intArrayOf(145, 220, 780, 320))),
            baseTimeMs = 90_000L,
        )
        assertTrue(v.ok)
        assertNotNull(guard.confirmServerContactVerification(v.session!!.verificationId, "cv_long_1", "sub_long", 1))
        val live = WeChatLiveReceptionEngine()
        val enterScreen = chatScreen("长文客户", listOf(node(10, text = longA, bounds = intArrayOf(145, 220, 780, 320))), nowMs = 90_500L)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            live.enable(enterScreen, guard.onWindowObservation(enterScreen), guard.getActiveVerifiedContact(enterScreen.nowMs), true, true).status,
        )
        val stepLong = live.step(
            chatScreen(
                "长文客户",
                listOf(
                    node(10, text = longA, bounds = intArrayOf(145, 220, 780, 320)),
                    node(11, text = longB, bounds = intArrayOf(145, 350, 780, 450)),
                ),
                nowMs = 90_800L,
            ),
            guard.onWindowObservation(enterScreen.copy(nowMs = 90_800L)),
            guard.getActiveVerifiedContact(90_800L),
            true,
            true,
        )
        assertEquals(1, stepLong.newlyQueuedCount)
        assertEquals(longB, live.peekNextPending()!!.contentText)

        val cappedLive = WeChatLiveReceptionEngine(maxWireFrameBytes = 512)
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            cappedLive.enable(enterScreen, guard.onWindowObservation(enterScreen), guard.getActiveVerifiedContact(enterScreen.nowMs), true, true).status,
        )
        val rejectedStep = cappedLive.step(
            chatScreen(
                "长文客户",
                listOf(
                    node(10, text = longA, bounds = intArrayOf(145, 220, 780, 320)),
                    node(11, text = longB, bounds = intArrayOf(145, 350, 780, 450)),
                ),
                nowMs = 91_000L,
            ),
            guard.onWindowObservation(enterScreen.copy(nowMs = 91_000L)),
            guard.getActiveVerifiedContact(91_000L),
            true,
            true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, rejectedStep.status)
        assertEquals("EVENT_PAYLOAD_TOO_LARGE", rejectedStep.errorCode)
        assertEquals(0, rejectedStep.newlyQueuedCount)
        assertEquals(0, cappedLive.getPendingCount())

        var threwFrameLimit = false
        try {
            WsEventAckProtocol.buildValidatedEventPushFrameText(
                reqId = "evt_oversize",
                eventType = "WECHAT_CHAT_LIVE",
                payload = JSONObject().put("content_text", longB),
                maxFrameBytes = 256,
            )
        } catch (e: IllegalStateException) {
            threwFrameLimit = e.message.orEmpty().contains("EVENT_PAYLOAD_TOO_LARGE")
        }
        assertTrue(threwFrameLimit)
    }

    private fun prepareVerifiedOcrSession(
        role: ContactVerificationRole,
        primaryWechatId: String,
        contactTitle: String,
        contactWechatId: String,
        verificationId: String,
        subscriptionId: String,
        baseTimeMs: Long,
    ): Pair<GuardDecision, VerifiedContactSession> {
        val guardDecision = GuardDecision(
            allowed = true,
            source = WeChatWindowSource.PRIMARY_VERIFIED,
            activeCloneSlot = WeChatSlot.PRIMARY.wire,
            observedWechatId = primaryWechatId,
            inAppAccountVerified = true,
        )
        val contactSession = VerifiedContactSession(
            verificationId = "v_$verificationId",
            role = role,
            stableContactId = contactWechatId,
            displayTitle = contactTitle,
            primaryWechatId = primaryWechatId,
            chatWindowTitle = contactTitle,
            sourceProof = SOURCE_PROOF_OCR_CONTACT_PROFILE,
            serverVerificationId = verificationId,
            subscriptionId = subscriptionId,
            verifiedAtMs = baseTimeMs,
            expiresAtMs = baseTimeMs + 600_000L,
        )
        return guardDecision to contactSession
    }

    private fun assertStrictLiveDiagFormatAndNoSensitiveText(
        diag: String,
        expectedPhase: String,
        expectedOutcome: String,
        expectedDetail: String,
        forbiddenLiterals: List<String>,
    ) {
        if (!com.touchlink.android.BuildConfig.DEBUG) {
            assertEquals("", diag)
            return
        }
        assertEquals(
            "LIVE_DIAG phase=$expectedPhase result=$expectedOutcome detail=$expectedDetail",
            diag,
        )
        assertTrue(
            Regex("^LIVE_DIAG phase=(BASELINE|STEP) result=(OK|REJECT) detail=[A-Z0-9_]+$").matches(diag)
        )
        for (secret in forbiddenLiterals) {
            assertFalse("LIVE_DIAG leaked forbidden literal '$secret': $diag", diag.contains(secret))
        }
    }

    @Test
    fun testOcrLiveDiagBaselineAndStepCoversUncertainCategoriesWithZeroEnqueueOnReject() {
        val (guardDec, sess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_diag_01",
            contactTitle = "诊断客户甲",
            contactWechatId = "wxid_diag_cust_a",
            verificationId = "cv_diag_1",
            subscriptionId = "sub_diag_1",
            baseTimeMs = 1_766_500_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 501, nowMs = 1_766_500_000_500L)
        val secrets = listOf(
            "诊断客户甲",
            "wxid_cs_diag_01",
            "wxid_diag_cust_a",
            "15:10",
            "右气泡低置",
            "居中验证提示",
            "模糊方向文本",
            "左气泡低置",
            "正常入站消息",
            "420",
        )

        val cases = listOf(
            Triple(
                "LOW_CONF_TIME_BAR",
                "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                listOf(
                    OcrLineBlock("诊断客户甲", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("15:10", intArrayOf(420, 175, 580, 210), confidence = 0.4f),
                    OcrLineBlock("正常入站消息", intArrayOf(150, 240, 480, 285)),
                    OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
                ),
            ),
            Triple(
                "RIGHT_SELF_LOW_CONF",
                "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                listOf(
                    OcrLineBlock("诊断客户甲", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("右气泡低置", intArrayOf(500, 320, 845, 365), confidence = 0.4f),
                    OcrLineBlock("正常入站消息", intArrayOf(150, 240, 480, 285)),
                    OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
                ),
            ),
            Triple(
                "CENTERED_NOTICE_UNCERTAIN",
                "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                listOf(
                    OcrLineBlock("诊断客户甲", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("居中验证提示", intArrayOf(320, 320, 680, 365), confidence = 0.4f),
                    OcrLineBlock("正常入站消息", intArrayOf(150, 240, 480, 285)),
                    OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
                ),
            ),
            Triple(
                "BUBBLE_SIDE_AMBIGUOUS",
                "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                listOf(
                    OcrLineBlock("诊断客户甲", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("模糊方向文本", intArrayOf(260, 320, 640, 365), confidence = 0.4f),
                    OcrLineBlock("正常入站消息", intArrayOf(150, 240, 480, 285)),
                    OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
                ),
            ),
            Triple(
                "LEFT_INBOUND_LOW_CONF",
                "OCR_LOW_CONFIDENCE",
                listOf(
                    OcrLineBlock("诊断客户甲", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("左气泡低置", intArrayOf(150, 320, 480, 365), confidence = 0.4f),
                    OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
                ),
            ),
        )

        // 1. BASELINE phase rejections
        for ((expectedDetail, expectedErrorCode, blocks) in cases) {
            val engine = WeChatLiveReceptionEngine()
            val res = engine.enableFromOcr(
                ocrBlocks = blocks,
                input = obs,
                guardDecision = guardDec,
                contactSession = sess,
                wsOnline = true,
                screenUnlocked = true,
                nowMs = obs.nowMs,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.IDLE, res.status)
            assertEquals(expectedErrorCode, res.errorCode)
            assertEquals(0, res.newlyQueuedCount)
            assertEquals(0, engine.getPendingCount())
            assertStrictLiveDiagFormatAndNoSensitiveText(
                diag = res.debugDiagnostic,
                expectedPhase = "BASELINE",
                expectedOutcome = "REJECT",
                expectedDetail = expectedDetail,
                forbiddenLiterals = secrets,
            )
        }

        // 2. Successful BASELINE -> STEP rejections -> Successful STEP
        val live = WeChatLiveReceptionEngine()
        val okBase = live.enableFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("诊断客户甲", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("初始清晰基线", intArrayOf(150, 220, 480, 265)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = obs,
            guardDecision = guardDec,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = obs.nowMs,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, okBase.status)
        assertEquals(0, live.getPendingCount())
        assertStrictLiveDiagFormatAndNoSensitiveText(
            diag = okBase.debugDiagnostic,
            expectedPhase = "BASELINE",
            expectedOutcome = "OK",
            expectedDetail = "BASELINE_SET",
            forbiddenLiterals = secrets,
        )

        for ((idx, caseTriple) in cases.withIndex()) {
            val (expectedDetail, expectedErrorCode, blocks) = caseTriple
            val stepRes = live.stepFromOcr(
                ocrBlocks = blocks,
                input = obs.copy(nowMs = obs.nowMs + (idx + 1) * 200L),
                guardDecision = guardDec,
                contactSession = sess,
                wsOnline = true,
                screenUnlocked = true,
                nowMs = obs.nowMs + (idx + 1) * 200L,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.PAUSED, stepRes.status)
            assertEquals(expectedErrorCode, stepRes.errorCode)
            assertEquals(0, stepRes.newlyQueuedCount)
            assertEquals(0, live.getPendingCount())
            assertStrictLiveDiagFormatAndNoSensitiveText(
                diag = stepRes.debugDiagnostic,
                expectedPhase = "STEP",
                expectedOutcome = "REJECT",
                expectedDetail = expectedDetail,
                forbiddenLiterals = secrets,
            )
        }

        val okStep = live.stepFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("诊断客户甲", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("初始清晰基线", intArrayOf(150, 220, 480, 265)),
                OcrLineBlock("正常入站消息", intArrayOf(150, 320, 480, 365)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = obs.copy(nowMs = obs.nowMs + 2_000L),
            guardDecision = guardDec,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = obs.nowMs + 2_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, okStep.status)
        assertEquals(1, okStep.newlyQueuedCount)
        assertEquals(1, live.getPendingCount())
        assertStrictLiveDiagFormatAndNoSensitiveText(
            diag = okStep.debugDiagnostic,
            expectedPhase = "STEP",
            expectedOutcome = "OK",
            expectedDetail = "STEP_COLLECTED",
            forbiddenLiterals = secrets,
        )
    }

    @Test
    fun testOcrLiveDiagManagerBoundaryUncertainInBaselineAndStepWithZeroEnqueue() {
        val (guardDec, sess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.MANAGER,
            primaryWechatId = "wxid_cs_diag_mgr",
            contactTitle = "值班经理",
            contactWechatId = "wxid_mgr_diag",
            verificationId = "cv_diag_mgr_1",
            subscriptionId = "sub_diag_mgr_1",
            baseTimeMs = 1_766_510_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 502, nowMs = 1_766_510_000_500L)
        val secrets = listOf("值班经理", "wxid_mgr_diag", "第一行经理指令", "第二行紧邻指令")
        val ambiguousMgrBlocks = listOf(
            OcrLineBlock("值班经理", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("第一行经理指令", intArrayOf(150, 290, 480, 335)),
            OcrLineBlock("第二行紧邻指令", intArrayOf(150, 345, 480, 390)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )

        val baseEngine = WeChatLiveReceptionEngine()
        val baseReject = baseEngine.enableFromOcr(
            ocrBlocks = ambiguousMgrBlocks,
            input = obs,
            guardDecision = guardDec,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = obs.nowMs,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.IDLE, baseReject.status)
        assertEquals("OCR_BUBBLE_BOUNDARY_UNCERTAIN", baseReject.errorCode)
        assertEquals(0, baseReject.newlyQueuedCount)
        assertEquals(0, baseEngine.getPendingCount())
        assertStrictLiveDiagFormatAndNoSensitiveText(
            diag = baseReject.debugDiagnostic,
            expectedPhase = "BASELINE",
            expectedOutcome = "REJECT",
            expectedDetail = "MANAGER_BOUNDARY_UNCERTAIN",
            forbiddenLiterals = secrets,
        )

        val stepEngine = WeChatLiveReceptionEngine()
        val baseOk = stepEngine.enableFromOcr(
            ocrBlocks = listOf(
                OcrLineBlock("值班经理", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("清晰经理基线", intArrayOf(150, 220, 480, 265)),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            ),
            input = obs,
            guardDecision = guardDec,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = obs.nowMs,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, baseOk.status)
        val stepReject = stepEngine.stepFromOcr(
            ocrBlocks = ambiguousMgrBlocks,
            input = obs.copy(nowMs = obs.nowMs + 500L),
            guardDecision = guardDec,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = obs.nowMs + 500L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, stepReject.status)
        assertEquals("OCR_BUBBLE_BOUNDARY_UNCERTAIN", stepReject.errorCode)
        assertEquals(0, stepReject.newlyQueuedCount)
        assertEquals(0, stepEngine.getPendingCount())
        assertStrictLiveDiagFormatAndNoSensitiveText(
            diag = stepReject.debugDiagnostic,
            expectedPhase = "STEP",
            expectedOutcome = "REJECT",
            expectedDetail = "MANAGER_BOUNDARY_UNCERTAIN",
            forbiddenLiterals = secrets,
        )
    }

    @Test
    fun testOcrLiveDiagStrippedInReleaseBuildAndPrechecksKeepRuntimeLogsClean() {
        val live = WeChatLiveReceptionEngine()
        assertEquals(
            "",
            live.formatLiveDiagLine(
                WeChatLiveReceptionEngine.LiveDiagPhase.BASELINE,
                WeChatLiveReceptionEngine.LiveDiagOutcome.REJECT,
                WeChatLiveReceptionEngine.LiveDiagDetail.LOW_CONF_TIME_BAR,
                debugEnabled = false,
            ),
        )
        assertEquals(
            "LIVE_DIAG phase=STEP result=REJECT detail=MANAGER_BOUNDARY_UNCERTAIN",
            live.formatLiveDiagLine(
                WeChatLiveReceptionEngine.LiveDiagPhase.STEP,
                WeChatLiveReceptionEngine.LiveDiagOutcome.REJECT,
                WeChatLiveReceptionEngine.LiveDiagDetail.MANAGER_BOUNDARY_UNCERTAIN,
                debugEnabled = true,
            ),
        )

        val (guardDec, sess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_diag_rel",
            contactTitle = "保密客户",
            contactWechatId = "wxid_secret_rel",
            verificationId = "cv_diag_rel_1",
            subscriptionId = "sub_diag_rel_1",
            baseTimeMs = 1_766_520_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 503, nowMs = 1_766_520_000_500L)
        val noConsent = live.enableFromOcr(
            ocrBlocks = listOf(OcrLineBlock("保密客户", intArrayOf(380, 55, 620, 110))),
            input = obs,
            guardDecision = guardDec,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = obs.nowMs,
            explicitOneTimeUserConsent = false,
        )
        assertEquals("SCREEN_CONSENT_REQUIRED", noConsent.errorCode)
        assertEquals(0, noConsent.newlyQueuedCount)
        assertEquals(0, live.getPendingCount())
        assertEquals(if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=BASELINE result=REJECT detail=CONSENT_REQUIRED" else "", noConsent.debugDiagnostic)

        val parseRejected = live.enableFromOcr(
            ocrBlocks = listOf(OcrLineBlock("普通群聊(12)", intArrayOf(380, 55, 620, 110))),
            input = obs,
            guardDecision = guardDec,
            contactSession = sess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = obs.nowMs,
            explicitOneTimeUserConsent = true,
        )
        assertEquals("GROUP_CHAT_FORBIDDEN", parseRejected.errorCode)
        assertEquals(0, live.getPendingCount())
        assertEquals(if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=BASELINE result=REJECT detail=PARSE_REJECTED" else "", parseRejected.debugDiagnostic)
    }

    @Test
    fun testIsolationControllerOcrLiveDiagRuntimePathLogsClosedSetOnly() {
        val controller = WeChatIsolationController
        controller.liveEngine.resetSession("test_reset")
        AgentRuntime.clearLogs()
        try {
            val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 504, nowMs = 1_766_530_000_000L)
            val guardDec = controller.engine.checkScreenshotAllowed(obs.nowMs)
            val res = controller.enableLiveReceptionFromOcr(
                ocrBlocks = listOf(
                    OcrLineBlock("未核实隐私客户", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("私密原文消息", intArrayOf(150, 240, 480, 285)),
                    OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
                ),
                windowInput = obs,
                guardDecision = guardDec,
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = false,
            )
            assertEquals("SCREEN_CONSENT_REQUIRED", res.errorCode)
            assertEquals(0, res.newlyQueuedCount)
            assertEquals(0, controller.liveEngine.getPendingCount())
            assertEquals(if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=BASELINE result=REJECT detail=CONSENT_REQUIRED" else "", res.debugDiagnostic)

            val liveLogs = AgentRuntime.logs.value.filter { it.tag == "LIVE" }
            if (com.touchlink.android.BuildConfig.DEBUG) assertTrue(liveLogs.any { it.message == "LIVE_DIAG phase=BASELINE result=REJECT detail=CONSENT_REQUIRED" }) else assertTrue(liveLogs.none { it.message.startsWith("LIVE_DIAG") })
            assertTrue(liveLogs.none { it.message.contains("未核实隐私客户") || it.message.contains("私密原文消息") })
        } finally {
            controller.liveEngine.resetSession("test_cleanup")
            AgentRuntime.clearLogs()
        }
    }

    @Test
    fun testSixStepVerifiedEmptyTreeLiveBaselineRestoreAndLiveGuardDiagnostics() {
        val controller = WeChatIsolationController
        val savedSettings = AgentSettings(
            deviceId = "dev_6step_live_1",
            deviceToken = "tok_6step_live_1",
            wechatDualModeSameDevice = true,
            wechatCsCloneSlot = "primary",
            wechatCsBoundId = "wxid_cs_6step",
            wechatCsBoundName = "客服主号",
            wechatCsSubscriptionId = "sub_6step_live",
            wechatCsBindingVersion = 3,
        )
        val managed = WeChatManagedProfileState(
            active = true,
            syncStatus = ManagedProfileSyncStatus.SYNCED_PENDING_VERIFY,
            deviceId = "dev_6step_live_1",
            subscriptionId = "sub_6step_live",
            bindingVersion = 3,
            cloneSlot = "primary",
            wechatId = "wxid_cs_6step",
            wechatAccountName = "客服主号",
            syncedAtMs = 1_766_599_990_000L,
        )
        controller.applyManagedProfile(managed, savedSettings)
        controller.liveEngine.resetSession("test_reset")
        AgentRuntime.clearLogs()
        try {
            val t0 = 1_766_600_000_000L
            val winId = 71
            val wechatMeta = VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = winId, rootReadable = true, isFocused = true, isActive = true)
            val emptyObs = WindowObservationInput(
                pkg = WECHAT_PACKAGE,
                windowId = winId,
                nodes = emptyList(),
                visibleWindows = listOf(wechatMeta),
                nowMs = t0,
            )

            // 1) Six-step verification (Me -> Chat -> ChatInfo -> Profile -> ChatInfo -> Chat) + server confirm
            val engine = controller.engine
            assertEquals(
                "need_primary_me_tab",
                engine.startContactVerificationFlow(
                    role = ContactVerificationRole.CUSTOMER,
                    targetDisplayName = "陈女士",
                    nowMs = t0,
                    expectedStableContactId = "wxid_cust_chen",
                ).step,
            )
            val flowId = engine.currentPendingVerificationFlowId()
            val epoch = engine.currentContactVerificationEpoch()
            val scope = ProjectionScopeSignals(
                projectionSessionId = "proj_6step_1",
                userChoiceConfigUsed = true,
                callbackRegistered = true,
                projectionActive = true,
                projectionStopped = false,
                capturedContentVisible = true,
                occludedVisibilityDropObserved = true,
                unexpectedResizeObserved = false,
                systemAppSelectorSucceeded = true,
                selectorBackedOut = false,
                selectorActivityName = ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY,
                selectorPromptFlowId = flowId,
                selectorPromptEpoch = epoch,
                visibilityCallbackCount = 1,
                targetDisappearedObserved = false,
            )
            val baseEnv = ContinuityEnvironmentSnapshot(
                nowMs = t0 + 100L,
                flowId = flowId,
                role = ContactVerificationRole.CUSTOMER,
                epoch = epoch,
                bindingSnapshot = WeChatBindingSnapshot(
                    subscriptionId = "sub_6step_live",
                    bindingVersion = 3,
                    managedProfileActive = true,
                ),
                scopeSignals = scope,
                observedPkg = WECHAT_PACKAGE,
                reportedWindowId = winId,
                visibleWindows = listOf(wechatMeta),
            )
            assertTrue(engine.beginContinuityContactVerification("proj_6step_1", t0 + 50L, nowMs = t0 + 100L).ok)
            val meTabBlocks = listOf(
                OcrLineBlock("客服主号", intArrayOf(220, 140, 560, 210)),
                OcrLineBlock("微信号：wxid_cs_6step", intArrayOf(220, 215, 760, 265)),
                OcrLineBlock("服务", intArrayOf(140, 420, 290, 470)),
                OcrLineBlock("收藏", intArrayOf(140, 520, 290, 570)),
                OcrLineBlock("微信", intArrayOf(70, 900, 190, 960)),
                OcrLineBlock("通讯录", intArrayOf(320, 900, 460, 960)),
                OcrLineBlock("发现", intArrayOf(560, 900, 700, 960)),
                OcrLineBlock("我", intArrayOf(800, 900, 920, 960)),
            )
            val chatBlocks = listOf(
                OcrLineBlock("陈女士", intArrayOf(380, 60, 620, 110)),
                OcrLineBlock("15:10", intArrayOf(440, 170, 560, 205)),
                OcrLineBlock("历史消息一条", intArrayOf(150, 240, 640, 300), bubbleId = "b_h1", bubbleBoundsNorm = intArrayOf(130, 225, 660, 315), hasBubbleContainerProof = true),
                OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
            )
            val chatInfoBlocks = listOf(
                OcrLineBlock("聊天信息", intArrayOf(120, 55, 360, 105)),
                OcrLineBlock("陈女士", intArrayOf(100, 180, 240, 225)),
                OcrLineBlock("查找聊天内容", intArrayOf(100, 360, 420, 410)),
                OcrLineBlock("消息免打扰", intArrayOf(100, 480, 380, 530)),
                OcrLineBlock("置顶聊天", intArrayOf(100, 560, 340, 610)),
            )
            val profileBlocks = listOf(
                OcrLineBlock("陈女士", intArrayOf(260, 160, 560, 220)),
                OcrLineBlock("昵称：陈女士", intArrayOf(260, 222, 580, 240)),
                OcrLineBlock("微信号：wxid_cust_chen", intArrayOf(260, 242, 760, 290)),
                OcrLineBlock("设置备注和标签", intArrayOf(100, 420, 480, 470)),
                OcrLineBlock("朋友权限", intArrayOf(100, 500, 340, 550)),
                OcrLineBlock("发消息", intArrayOf(360, 690, 640, 750)),
            )
            assertTrue(engine.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.LauncherUI"), meTabBlocks, nowMs = t0 + 100L).ok)
            assertTrue(engine.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = t0 + 200L), chatBlocks, nowMs = t0 + 200L).ok)
            assertTrue(engine.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 72, visibleWindows = listOf(wechatMeta.copy(windowId = 72)), nowMs = t0 + 300L), chatInfoBlocks, nowMs = t0 + 300L).ok)
            assertTrue(engine.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 73, visibleWindows = listOf(wechatMeta.copy(windowId = 73)), nowMs = t0 + 400L), profileBlocks, nowMs = t0 + 400L).ok)
            assertTrue(engine.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 72, visibleWindows = listOf(wechatMeta.copy(windowId = 72)), nowMs = t0 + 500L), chatInfoBlocks, nowMs = t0 + 500L).ok)
            val s6 = engine.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = t0 + 600L), chatBlocks, nowMs = t0 + 600L)
            assertTrue(s6.verified)
            assertNotNull(engine.confirmServerContactVerification(
                localVerificationId = s6.verificationResult!!.session!!.verificationId,
                serverVerificationId = "cv_6step_srv_1",
                subscriptionId = "sub_6step_live",
                bindingVersion = 3,
                nowMs = t0 + 1_000L,
            ))

            // 2) Scroll down in same empty-a11y chat, click 接待 -> OneShotOcrConsentActivity -> System Single-App Picker -> overlap -> return
            val tConsent = t0 + 36_000L
            assertTrue(engine.onWindowObservation(emptyObs.copy(nowMs = tConsent)).allowed)
            controller.beginOcrConsentSuspension(expectedWindowId = winId, nowMs = tConsent)
            val consentEpoch = engine.currentContactVerificationEpoch()
            assertTrue(controller.confirmOcrConsentActivityWindow(windowId = 801, expectedFlowId = "", expectedVerificationEpoch = consentEpoch, nowMs = tConsent + 100L))
            engine.onForegroundOrWindowChanged(
                pkg = "com.android.systemui",
                activity = "com.android.systemui.mediaprojection.appselector.MediaProjectionAppSelectorActivity",
                windowId = 802,
                nowMs = tConsent + 400L,
                visibleWindows = listOf(
                    VisibleWindowMeta(pkg = "com.android.systemui", windowId = 802, isFocused = true, isActive = true),
                    wechatMeta,
                ),
            )
            // Resuming consent activity while confirmed selector window still visible
            engine.onForegroundOrWindowChanged(
                pkg = "com.touchlink.android",
                activity = "com.touchlink.android.wechat.OneShotOcrConsentActivity",
                windowId = 801,
                nowMs = tConsent + 11_800L,
                visibleWindows = listOf(
                    VisibleWindowMeta(pkg = "com.touchlink.android", windowId = 801, isFocused = true, isActive = true),
                    VisibleWindowMeta(pkg = "com.android.systemui", windowId = 802),
                    wechatMeta,
                ),
            )
            val tReturn = t0 + 48_000L
            engine.onWindowObservation(emptyObs.copy(nowMs = tReturn - 100L))
            assertTrue(controller.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", winId, nowMs = tReturn, visibleWindows = listOf(wechatMeta)))
            val baselineRes = controller.enableLiveReceptionFromOcr(
                ocrBlocks = chatBlocks,
                windowInput = emptyObs.copy(nowMs = tReturn),
                guardDecision = engine.checkScreenshotAllowed(tReturn),
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, baselineRes.status)
            assertEquals(if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=BASELINE result=OK detail=BASELINE_SET" else "", baselineRes.debugDiagnostic)
            assertEquals(
                "LIVE_GUARD start_primary=true start_contact=true restored=OK stage=RESTORED owner=PRIMARY_SOLE_READABLE fail=NONE post_primary=true post_contact=true cause=OK",
                engine.formatLiveGuardDiagnostic(nowMs = tReturn, windowId = winId, debugEnabled = true),
            )

            // 3) Negative: unexpected SystemUI window breaks consent -> LIVE_GUARD distinguishes CONSENT_LOST & SYSTEM_OTHER on real reject path, release stripped!
            assertEquals("", engine.formatLiveGuardDiagnostic(nowMs = tReturn, windowId = winId, debugEnabled = false))
            controller.liveEngine.resetSession("neg_reset")
            AgentRuntime.clearLogs()
            controller.beginOcrConsentSuspension(expectedWindowId = winId, nowMs = tReturn + 100L)
            engine.onWindowObservation(
                WindowObservationInput(
                    pkg = "com.android.systemui",
                    activity = "",
                    windowTitle = "",
                    windowId = 899,
                    nowMs = tReturn + 200L,
                    visibleWindows = listOf(VisibleWindowMeta(pkg = "com.android.systemui", windowId = 899), wechatMeta),
                ),
                projectionControlsPresent = false,
            )
            assertFalse(controller.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", winId, nowMs = tReturn + 400L, visibleWindows = listOf(wechatMeta)))
            val rejRes = controller.enableLiveReceptionFromOcr(
                ocrBlocks = chatBlocks,
                windowInput = emptyObs.copy(nowMs = tReturn + 400L),
                guardDecision = engine.checkScreenshotAllowed(tReturn + 400L),
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.IDLE, rejRes.status)
            assertEquals(0, rejRes.newlyQueuedCount)
            assertEquals(if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=BASELINE result=REJECT detail=CONTINUITY_INVALID" else "", rejRes.debugDiagnostic)
            val expectedGuardRej =
                "LIVE_GUARD start_primary=true start_contact=true restored=FAILED stage=FAILED owner=UNEXPECTED_APP fail=SYSTEM_OTHER post_primary=false post_contact=false cause=CONSENT_LOST"
            assertEquals(expectedGuardRej, engine.formatLiveGuardDiagnostic(nowMs = tReturn + 400L, windowId = winId, debugEnabled = true))
            val liveLogs = AgentRuntime.logs.value.filter { it.tag == "LIVE" }.map { it.message }
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(liveLogs.contains("LIVE_DIAG phase=BASELINE result=REJECT detail=CONTINUITY_INVALID"))
                assertTrue(liveLogs.contains(expectedGuardRej))
            } else {
                assertTrue(liveLogs.none { it.startsWith("LIVE_DIAG") || it.startsWith("LIVE_GUARD") })
            }
            val attrLineRej = engine.formatLiveGuardAttributionDiagnostic(debugEnabled = true)
            assertTrue(attrLineRej, attrLineRej.startsWith("LIVE_GUARD_ATTR "))
            assertTrue(attrLineRej, attrLineRej.contains("first_fail=SYSTEM_OTHER"))
            assertTrue(attrLineRej, attrLineRej.contains("trigger=PASSIVE_PROBE"))
            if (com.touchlink.android.BuildConfig.DEBUG) assertTrue(attrLineRej, liveLogs.contains(attrLineRej)) else assertFalse(liveLogs.contains(attrLineRej))
            assertEquals("", engine.formatLiveGuardAttributionDiagnostic(debugEnabled = false))
            assertTrue(liveLogs.none {
                it.contains("陈女士") || it.contains("wxid_") || it.contains("sub_6step") || it.contains("71") || it.contains("899")
            })

            // 4) Negative on live_increment path: unregistered unreadable window on return preserves first failure & records increment LIVE_GUARD_ATTR
            AgentRuntime.clearLogs()
            controller.beginOcrConsentSuspension(expectedWindowId = winId, nowMs = tReturn + 1_000L)
            assertTrue(engine.confirmAndNoteOcrConsentActivityWindow(windowId = 72, nowMs = tReturn + 1_050L))
            engine.onWindowObservation(
                WindowObservationInput(
                    pkg = WECHAT_PACKAGE,
                    activity = ".ui.LauncherUI",
                    windowId = winId,
                    nowMs = tReturn + 1_150L,
                    visibleWindows = listOf(
                        VisibleWindowMeta(pkg = "", windowId = 991, isFocused = true, isActive = true, rootReadable = false),
                        wechatMeta,
                    ),
                ),
            )
            // Subsequent before/after capture checks must NOT overwrite the first PASSIVE_PROBE attribution
            engine.recordCaptureCheckFailureIfNeeded(
                reason = "WINDOW_CONTEXT_CHANGED",
                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE,
                visibleWindows = listOf(wechatMeta),
                windowId = winId,
            )
            assertFalse(controller.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", winId, nowMs = tReturn + 1_300L, visibleWindows = listOf(wechatMeta)))
            val incRej = controller.stepLiveReceptionFromOcr(
                ocrBlocks = chatBlocks,
                windowInput = emptyObs.copy(nowMs = tReturn + 1_300L),
                guardDecision = engine.checkScreenshotAllowed(tReturn + 1_300L),
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertTrue(incRej.errorCode.isNotBlank())
            val incLogs = AgentRuntime.logs.value.filter { it.tag == "LIVE" }.map { it.message }
            val incAttr = engine.formatLiveGuardAttributionDiagnostic(debugEnabled = true)
            assertTrue(incAttr, incAttr.contains("pre_stage=SUSPENDED_BRIDGE"))
            assertTrue(incAttr, incAttr.contains("own_reg=true"))
            assertTrue(incAttr, incAttr.contains("unread_unreg=true"))
            assertTrue(incAttr, incAttr.contains("unread_focus=true"))
            assertTrue(incAttr, incAttr.contains("first_fail=UNREADABLE_WINDOW"))
            assertTrue(incAttr, incAttr.contains("trigger=PASSIVE_PROBE"))
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(incLogs.contains(incAttr))
                assertTrue(incLogs.any { it.startsWith("LIVE_GUARD ") && it.contains("cause=CONSENT_LOST") })
            } else {
                assertFalse(incLogs.contains(incAttr))
                assertTrue(incLogs.none { it.startsWith("LIVE_GUARD ") })
            }
            assertTrue(incLogs.none {
                it.contains("陈女士") || it.contains("wxid_") || it.contains("sub_6step") || it.contains("71") || it.contains("72") || it.contains("991")
            })
        } finally {
            controller.applyManagedProfile(WeChatManagedProfileState(), AgentSettings())
            controller.engine.resetAllVerificationForManagedChange()
            controller.liveEngine.resetSession("test_cleanup")
            AgentRuntime.clearLogs()
        }
    }

    @Test
    fun testLiveBaselineAndIncrementTransientPrimaryRecoveryViaPreconditionAndTimeoutAndIsolationRegression() {
        val controller = WeChatIsolationController
        val engine = controller.engine
        val baseSettings = AgentSettings(
            deviceId = "dev_live_recovery",
            deviceToken = "tok_live_recovery",
            wechatDualModeSameDevice = true,
            wechatCsCloneSlot = "primary",
            wechatCsBoundId = "wxid_cs_primary",
            wechatCsBoundName = "客服主号",
            wechatCsSubscriptionId = "sub_rec",
            wechatCsBindingVersion = 4,
        )
        val managed = WeChatManagedProfileState(
            active = true,
            syncStatus = ManagedProfileSyncStatus.SYNCED_PENDING_VERIFY,
            deviceId = "dev_live_recovery",
            subscriptionId = "sub_rec",
            bindingVersion = 4,
            cloneSlot = "primary",
            wechatId = "wxid_cs_primary",
            wechatAccountName = "客服主号",
            syncedAtMs = 1_766_499_990_000L,
        )
        val t0 = 1_766_500_000_000L
        val winId = 71
        val wechatMeta = VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = winId, isFocused = true, isActive = true, rootReadable = true)
        val unreadablePrimary = VisibleWindowMeta(pkg = "", windowId = winId, isFocused = true, isActive = true, rootReadable = false)
        val emptyObs = WindowObservationInput(
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            windowTitle = "微信",
            windowId = winId,
            nodeCount = 0,
            nodes = emptyList(),
            nowMs = t0,
            visibleWindows = listOf(wechatMeta),
        )
        val meBlocks = listOf(
            OcrLineBlock("客服主号", intArrayOf(220, 140, 560, 210)),
            OcrLineBlock("微信号：wxid_cs_primary", intArrayOf(220, 215, 760, 265)),
            OcrLineBlock("服务", intArrayOf(140, 420, 290, 470)),
            OcrLineBlock("收藏", intArrayOf(140, 520, 290, 570)),
            OcrLineBlock("微信", intArrayOf(70, 900, 190, 960)),
            OcrLineBlock("通讯录", intArrayOf(320, 900, 460, 960)),
            OcrLineBlock("发现", intArrayOf(560, 900, 700, 960)),
            OcrLineBlock("我", intArrayOf(800, 900, 920, 960)),
        )
        val chatBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(380, 60, 620, 110)),
            OcrLineBlock("15:10", intArrayOf(440, 170, 560, 205)),
            OcrLineBlock("你好，咨询报价", intArrayOf(150, 240, 640, 300), bubbleId = "b_h1", bubbleBoundsNorm = intArrayOf(130, 225, 660, 315), hasBubbleContainerProof = true),
            OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
        )
        val chatInfoBlocks = listOf(
            OcrLineBlock("聊天信息", intArrayOf(120, 55, 360, 105)),
            OcrLineBlock("林女士", intArrayOf(100, 180, 240, 225)),
            OcrLineBlock("查找聊天内容", intArrayOf(100, 360, 420, 410)),
            OcrLineBlock("消息免打扰", intArrayOf(100, 480, 380, 530)),
            OcrLineBlock("置顶聊天", intArrayOf(100, 560, 340, 610)),
        )
        val profileBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(260, 160, 560, 220)),
            OcrLineBlock("昵称：林女士", intArrayOf(260, 222, 580, 240)),
            OcrLineBlock("微信号：wxid_cust_lin", intArrayOf(260, 242, 760, 290)),
            OcrLineBlock("设置备注和标签", intArrayOf(100, 420, 480, 470)),
            OcrLineBlock("朋友权限", intArrayOf(100, 500, 340, 550)),
            OcrLineBlock("发消息", intArrayOf(360, 690, 640, 750)),
        )
        val incChatBlocks = listOf(
            OcrLineBlock("林女士", intArrayOf(380, 60, 620, 110)),
            OcrLineBlock("15:10", intArrayOf(440, 170, 560, 205)),
            OcrLineBlock("你好，咨询报价", intArrayOf(150, 240, 640, 300), bubbleId = "b_h1", bubbleBoundsNorm = intArrayOf(130, 225, 660, 315), hasBubbleContainerProof = true),
            OcrLineBlock("请问今天能发货吗", intArrayOf(150, 360, 680, 420), bubbleId = "b_new1", bubbleBoundsNorm = intArrayOf(130, 345, 700, 435), hasBubbleContainerProof = true),
            OcrLineBlock("发送", intArrayOf(820, 900, 940, 950)),
        )

        try {
            controller.applyManagedProfile(managed, baseSettings)
            controller.liveEngine.resetSession("test_reset")
            AgentRuntime.clearLogs()
            engine.updateProfileProbe(ProfileProbeSnapshot(cloneProfileDetected = true))

            // Establish 6-step verified primary + customer contact session with server receipt.
            engine.onForegroundOrWindowChanged(WECHAT_PACKAGE, ".ui.LauncherUI", winId, t0, visibleWindows = listOf(wechatMeta))
            engine.onWindowObservation(emptyObs.copy(nowMs = t0 + 50L))
            assertEquals("need_primary_me_tab", engine.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "林女士", nowMs = t0 + 80L, expectedStableContactId = "wxid_cust_lin").step)
            val flowId = engine.currentPendingVerificationFlowId()
            val epoch = engine.currentContactVerificationEpoch()
            val scope = ProjectionScopeSignals(
                projectionSessionId = "proj_rec_1",
                userChoiceConfigUsed = true,
                callbackRegistered = true,
                projectionActive = true,
                projectionStopped = false,
                capturedContentVisible = true,
                occludedVisibilityDropObserved = true,
                unexpectedResizeObserved = false,
                systemAppSelectorSucceeded = true,
                selectorBackedOut = false,
                selectorActivityName = ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY,
                selectorPromptFlowId = flowId,
                selectorPromptEpoch = epoch,
                visibilityCallbackCount = 1,
                targetDisappearedObserved = false,
            )
            val baseEnv = ContinuityEnvironmentSnapshot(
                nowMs = t0 + 100L,
                flowId = flowId,
                role = ContactVerificationRole.CUSTOMER,
                epoch = epoch,
                bindingSnapshot = WeChatBindingSnapshot(
                    subscriptionId = "sub_rec",
                    bindingVersion = 4,
                    managedProfileActive = true,
                ),
                scopeSignals = scope,
                observedPkg = WECHAT_PACKAGE,
                reportedWindowId = winId,
                visibleWindows = listOf(wechatMeta),
            )
            assertTrue(engine.beginContinuityContactVerification("proj_rec_1", t0 + 90L, nowMs = t0 + 100L).ok)
            assertTrue(engine.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.LauncherUI"), meBlocks, nowMs = t0 + 100L).ok)
            assertTrue(engine.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = t0 + 200L), chatBlocks, nowMs = t0 + 200L).ok)
            assertTrue(engine.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 72, visibleWindows = listOf(wechatMeta.copy(windowId = 72)), nowMs = t0 + 300L), chatInfoBlocks, nowMs = t0 + 300L).ok)
            assertTrue(engine.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.plugin.profile.ui.ContactInfoUI", reportedWindowId = 73, visibleWindows = listOf(wechatMeta.copy(windowId = 73)), nowMs = t0 + 400L), profileBlocks, nowMs = t0 + 400L).ok)
            assertTrue(engine.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.chatting.SingleChatInfoUI", reportedWindowId = 72, visibleWindows = listOf(wechatMeta.copy(windowId = 72)), nowMs = t0 + 500L), chatInfoBlocks, nowMs = t0 + 500L).ok)
            val s6 = engine.stepContinuityContactVerification(baseEnv.copy(observedActivity = "com.tencent.mm.ui.LauncherUI", nowMs = t0 + 600L), chatBlocks, nowMs = t0 + 600L)
            assertTrue(s6.verified)
            assertNotNull(engine.confirmServerContactVerification(
                localVerificationId = s6.verificationResult!!.session!!.verificationId,
                serverVerificationId = "srv_rec_1",
                subscriptionId = "sub_rec",
                bindingVersion = 4,
                nowMs = t0 + 700L,
            ))

            // 1) live_baseline path: expected primary transiently unreadable at tB0, pre-capture evaluateOcrWindowPrecondition sees primary within 500ms,
            // OCR takes 2_400ms (>1500ms) with no further a11y event and mid-OCR suspension check -> recovers & sets baseline.
            val tB0 = t0 + 5_000L
            controller.beginOcrConsentSuspension(expectedWindowId = winId, nowMs = tB0)
            assertTrue(controller.confirmOcrConsentActivityWindow(windowId = 801, nowMs = tB0 + 100L))
            engine.onForegroundOrWindowChanged(
                "com.android.systemui",
                "com.android.systemui.media.MediaProjectionPermissionActivity",
                windowId = 802,
                nowMs = tB0 + 200L,
                windowTitle = "要与灵指共享您的屏幕吗？",
                projectionControlsPresent = true,
            )
            // Transiently unreadable expected primary window right after picker exit; pre_stage stays SUSPENDED_SYSTEM_PROMPT.
            val tTransB = tB0 + 500L
            val deferDecB = engine.onWindowObservation(emptyObs.copy(nowMs = tTransB, visibleWindows = listOf(unreadablePrimary)))
            assertEquals("OCR_CONSENT_SUSPENDED", deferDecB.errorCode)

            var mockClockB = tTransB + 350L
            val validPrecond = com.touchlink.android.a11y.AgentAccessibilityService.OcrWindowPrecondition(
                ok = true,
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = winId,
                visibleWindows = listOf(wechatMeta),
                osWindowUserMatchPrimary = true,
            )
            val (preResB, _) = com.touchlink.android.agent.AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                controller = controller,
                preconditionProvider = { validPrecond },
                clockMs = { mockClockB.also { mockClockB += 10L } },
                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
            )
            assertEquals(winId, preResB.windowId)
            // Must remain suspended before final restore!
            assertFalse(engine.isOcrPrimaryVerified())
            assertFalse(engine.checkScreenshotAllowed(tTransB + 400L).allowed)
            // Mid-OCR (>1500ms after tTransB) suspension check must NOT expire!
            assertFalse(controller.expireOcrConsentSuspensionIfNeeded(tTransB + 1_900L))
            assertTrue(engine.hasActiveOcrConsentSuspension(tTransB + 1_900L))

            mockClockB = tTransB + 2_300L
            com.touchlink.android.agent.AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                controller = controller,
                preconditionProvider = { validPrecond },
                clockMs = { mockClockB.also { mockClockB += 10L } },
                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.POST_CAPTURE_CHECK,
                expectedWindowId = winId,
            )
            val evalBaseMs = tTransB + 2_320L
            assertTrue(controller.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", winId, nowMs = evalBaseMs, visibleWindows = listOf(wechatMeta)))
            val baseRes = controller.enableLiveReceptionFromOcr(
                ocrBlocks = chatBlocks,
                windowInput = emptyObs.copy(nowMs = evalBaseMs),
                guardDecision = engine.checkScreenshotAllowed(evalBaseMs),
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, baseRes.status)
            assertEquals(if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=BASELINE result=OK detail=BASELINE_SET" else "", baseRes.debugDiagnostic)

            // 2) live_increment path: expected primary transiently unreadable, BEFORE_CAPTURE gets empty fallback (not cleared),
            // AFTER_CAPTURE gets sole readable primary at +900ms (WITHIN_1500MS), watch loop polls at +1800ms -> succeeds!
            val tI0 = evalBaseMs + 2_000L
            controller.beginOcrConsentSuspension(expectedWindowId = winId, nowMs = tI0)
            assertTrue(controller.confirmOcrConsentActivityWindow(windowId = 803, nowMs = tI0 + 100L))
            engine.onForegroundOrWindowChanged(
                "com.android.systemui",
                "com.android.systemui.media.MediaProjectionPermissionActivity",
                windowId = 804,
                nowMs = tI0 + 200L,
                windowTitle = "要与灵指共享您的屏幕吗？",
                projectionControlsPresent = true,
            )
            val tTransI = tI0 + 400L
            engine.onWindowObservation(emptyObs.copy(nowMs = tTransI, visibleWindows = listOf(unreadablePrimary)))

            val emptyFallbackPrecond = validPrecond.copy(visibleWindows = emptyList())
            var mockClockI = tTransI + 300L
            com.touchlink.android.agent.AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                controller = controller,
                preconditionProvider = { emptyFallbackPrecond },
                clockMs = { mockClockI.also { mockClockI += 10L } },
                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
            )
            mockClockI = tTransI + 900L
            com.touchlink.android.agent.AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                controller = controller,
                preconditionProvider = { validPrecond },
                clockMs = { mockClockI.also { mockClockI += 10L } },
                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.AFTER_CAPTURE,
                expectedWindowId = winId,
            )
            assertFalse(controller.expireOcrConsentSuspensionIfNeeded(tTransI + 1_800L))
            assertTrue(engine.hasActiveOcrConsentSuspension(tTransI + 1_800L))

            mockClockI = tTransI + 2_100L
            com.touchlink.android.agent.AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                controller = controller,
                preconditionProvider = { validPrecond },
                clockMs = { mockClockI.also { mockClockI += 10L } },
                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.POST_CAPTURE_CHECK,
                expectedWindowId = winId,
            )
            val evalIncMs = tTransI + 2_120L
            assertTrue(controller.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", winId, nowMs = evalIncMs, visibleWindows = listOf(wechatMeta)))
            val incRes = controller.stepLiveReceptionFromOcr(
                ocrBlocks = incChatBlocks,
                windowInput = emptyObs.copy(nowMs = evalIncMs),
                guardDecision = engine.checkScreenshotAllowed(evalIncMs),
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, incRes.status)
            assertEquals(1, incRes.newlyQueuedCount)
            assertEquals(if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=STEP result=OK detail=STEP_COLLECTED" else "", incRes.debugDiagnostic)

            // 2b) Real AgentForegroundService service-path concurrency regression: +500 sample start, +501 concurrent readable a11y callback, +502 sample finish
            controller.liveEngine.resetSession("test_reset_conc")
            val tC0 = evalIncMs + 2_000L
            controller.beginOcrConsentSuspension(expectedWindowId = winId, nowMs = tC0)
            assertTrue(controller.confirmOcrConsentActivityWindow(windowId = 807, nowMs = tC0 + 100L))
            engine.onForegroundOrWindowChanged(
                "com.android.systemui",
                "com.android.systemui.media.MediaProjectionPermissionActivity",
                windowId = 808,
                nowMs = tC0 + 200L,
                windowTitle = "要与灵指共享您的屏幕吗？",
                projectionControlsPresent = true,
            )
            val tConcStart = tC0 + 400L
            engine.onWindowObservation(emptyObs.copy(nowMs = tConcStart, visibleWindows = listOf(unreadablePrimary)))
            var clkSeq = 0
            val concTimes = longArrayOf(tConcStart + 500L, tConcStart + 502L)
            com.touchlink.android.agent.AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                controller = controller,
                preconditionProvider = {
                    // Concurrent a11y callback fires DURING precondition evaluation at +501ms!
                    engine.onWindowObservation(emptyObs.copy(nowMs = tConcStart + 501L, visibleWindows = listOf(wechatMeta)))
                    validPrecond
                },
                clockMs = { concTimes[clkSeq++] },
                triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
            )
            assertTrue(engine.hasActiveOcrConsentSuspension(tConcStart + 1_900L))
            assertTrue(controller.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", winId, nowMs = tConcStart + 2_000L, visibleWindows = listOf(wechatMeta)))
            val concBase = controller.enableLiveReceptionFromOcr(
                ocrBlocks = chatBlocks,
                windowInput = emptyObs.copy(nowMs = tConcStart + 2_000L),
                guardDecision = engine.checkScreenshotAllowed(tConcStart + 2_000L),
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, concBase.status)

            // 3) Negative on live_increment: timeout BEFORE any readable precondition check -> must reject & stop OCR!
            AgentRuntime.clearLogs()
            val tTO = tConcStart + 4_000L
            controller.beginOcrConsentSuspension(expectedWindowId = winId, nowMs = tTO)
            assertTrue(controller.confirmOcrConsentActivityWindow(windowId = 805, nowMs = tTO + 100L))
            engine.onForegroundOrWindowChanged(
                "com.android.systemui",
                "com.android.systemui.media.MediaProjectionPermissionActivity",
                windowId = 806,
                nowMs = tTO + 200L,
                windowTitle = "要与灵指共享您的屏幕吗？",
                projectionControlsPresent = true,
            )
            val tTransTO = tTO + 400L
            engine.onWindowObservation(emptyObs.copy(nowMs = tTransTO, visibleWindows = listOf(unreadablePrimary)))
            // Watch loop expires transient deferral at +1_650ms before any precondition check arrived
            controller.expireOcrConsentSuspensionIfNeeded(tTransTO + 1_650L)
            val beforeThrows = runCatching {
                var clk = tTransTO + 1_700L
                com.touchlink.android.agent.AgentForegroundService.evaluateAndConfirmOcrWindowPrecondition(
                    controller = controller,
                    preconditionProvider = { validPrecond },
                    clockMs = { clk.also { clk += 5L } },
                    triggerPath = WeChatGuardEngine.OcrConsentTriggerPath.BEFORE_CAPTURE,
                )
            }
            assertTrue(beforeThrows.isFailure)
            assertTrue(beforeThrows.exceptionOrNull()?.message.orEmpty().startsWith("OCR_CONSENT_TIMEOUT"))
            val toAttr = engine.formatLiveGuardAttributionDiagnostic(debugEnabled = true)
            assertTrue(toAttr, toAttr.contains("timing=TIMEOUT"))
            assertTrue(toAttr, toAttr.contains("trans_origin=EXPECTED_PRIMARY"))
            assertTrue(toAttr, toAttr.contains("first_read_bucket=NONE"))
            assertTrue(toAttr, toAttr.contains("first_read_trigger=NONE"))
            assertTrue(toAttr, toAttr.contains("first_fail=UNREADABLE_WINDOW"))
            assertTrue(toAttr, toAttr.contains("trigger=SUSPENSION_CHECK"))

            // 4) Old backfill & clone isolation regression: backfill refuses blocked decision & clone window even with valid contact.
            val badGuardDecision = engine.checkScreenshotAllowed(tTransTO + 1_710L)
            assertFalse(badGuardDecision.allowed)
            val blockedBackfill = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                ocrBlocks = incChatBlocks,
                targetCustomerName = "林女士",
                guardDecision = badGuardDecision,
                expectedWechatId = "wxid_cs_primary",
                pkgHint = WECHAT_PACKAGE,
                windowTitleHint = "微信",
                alreadyCapturedKeys = emptySet(),
                verifiedContact = engine.getActiveVerifiedContact(tTransTO + 1_710L),
                priorViewportsByScope = emptyMap(),
                visibleWindows = listOf(wechatMeta.copy(osWindowUserMatchPrimary = false)),
                bindingSnapshot = controller.captureBindingSnapshot(baseSettings),
            )
            assertFalse(blockedBackfill.ok)
            assertEquals("CLONE_WINDOW_FORBIDDEN", blockedBackfill.errorCode)
        } finally {
            controller.applyManagedProfile(WeChatManagedProfileState(), AgentSettings())
            controller.engine.resetAllVerificationForManagedChange()
            controller.liveEngine.resetSession("test_cleanup")
            AgentRuntime.clearLogs()
        }
    }

    private data class SyntheticRect(
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val fillRgb: Int,
        val stripeRgb: Int = fillRgb,
    ) {
        fun contains(px: Int, py: Int): Boolean = px in x until (x + w) && py in y until (y + h)
        fun colorAt(px: Int, py: Int): Int {
            val relY = py - y
            val relX = px - x
            return if ((relX + relY) % 32 < 12) stripeRgb else fillRgb
        }
    }

    private fun buildSyntheticMediaChatPixelReader(
        widthPx: Int = 1080,
        heightPx: Int = 2376,
        canvasRgb: Int = 0xFFEDEDED.toInt(),
        inputBarTopPx: Int = 2090,
        inputBarRgb: Int = 0xFFF7F7F7.toInt(),
        avatar: SyntheticRect? = SyntheticRect(32, 1512, 109, 109, 0xFF3A7BD5.toInt(), 0xFF2B5EA8.toInt()),
        media: SyntheticRect? = SyntheticRect(171, 1512, 300, 540, 0xFF2D6A4F.toInt(), 0xFF52B788.toInt()),
        extraRects: List<SyntheticRect> = emptyList(),
    ): (Int, Int) -> Int = { px, py ->
        when {
            py >= inputBarTopPx -> inputBarRgb
            avatar != null && avatar.contains(px, py) -> avatar.colorAt(px, py)
            media != null && media.contains(px, py) -> media.colorAt(px, py)
            else -> {
                val hit = extraRects.firstOrNull { it.contains(px, py) }
                hit?.colorAt(px, py) ?: canvasRgb
            }
        }
    }

    private fun recognizeSyntheticChatFrame(
        blocks: List<OcrLineBlock>,
        widthPx: Int = 1080,
        heightPx: Int = 2376,
        pixelReader: (Int, Int) -> Int,
    ): List<OcrLineBlock> = runBlocking {
        val recycled = AtomicBoolean(false)
        val readAfterRecycle = AtomicBoolean(false)
        val res = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = widthPx,
            heightPx = heightPx,
            pixelReader = { px, py ->
                if (recycled.get()) {
                    readAfterRecycle.set(true)
                    throw IllegalStateException("sampled after bitmap recycle")
                }
                pixelReader(px, py)
            },
            recycleBitmap = { recycled.set(true) },
            startRecognition = { _, onTerminal ->
                onTerminal(Result.success(blocks)) {}
            },
        )
        assertTrue(recycled.get())
        assertFalse(readAfterRecycle.get())
        res
    }

    @Test
    fun testHistoryMediaBoundaryCustomerLiveOcrFlowAndAllNegativePaths() {
        val (guardDec, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_media_01",
            contactTitle = "媒体客户",
            contactWechatId = "wxid_cust_media_1",
            verificationId = "cv_media_1",
            subscriptionId = "sub_media_1",
            baseTimeMs = 1_766_700_000_000L,
        )
        val (mgrGuard, mgrSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.MANAGER,
            primaryWechatId = "wxid_cs_media_01",
            contactTitle = "媒体经理",
            contactWechatId = "wxid_mgr_media_1",
            verificationId = "cv_media_mgr_1",
            subscriptionId = "sub_media_1",
            baseTimeMs = 1_766_700_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 601, nowMs = 1_766_700_001_000L)

        val rightCardRect = SyntheticRect(520, 760, 400, 260, 0xFFFFFFFF.toInt(), 0xFFD9E2EC.toInt())
        val rightAvatarRect = SyntheticRect(939, 760, 109, 109, 0xFF8C52FF.toInt())
        val baseOcrBlocks = listOf(
            OcrLineBlock("媒体客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val basePixels = buildSyntheticMediaChatPixelReader(
            extraRects = listOf(rightCardRect, rightAvatarRect),
        )
        val baselineSampled = recognizeSyntheticChatFrame(baseOcrBlocks, pixelReader = basePixels)

        // 1. Stationary -> BASELINE succeeds with zero enqueue, zero placeholder, and NO media/avatar/history reported
        val live = WeChatLiveReceptionEngine()
        val baseRes = live.enableFromOcr(
            ocrBlocks = baselineSampled,
            input = obs,
            guardDecision = guardDec,
            contactSession = custSess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = obs.nowMs,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, baseRes.status)
        assertEquals(0, baseRes.newlyQueuedCount)
        assertEquals(0, live.getPendingCount())
        assertEquals(if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=BASELINE result=OK detail=BASELINE_SET" else "", baseRes.debugDiagnostic)

        // Consent suspension + restore preserves active media boundary
        live.beginOcrConsentSuspension(expectedWindowId = 601, nowMs = obs.nowMs + 100L)
        assertTrue(live.restoreOcrConsentIfMatching(WECHAT_PACKAGE, "微信", 601, nowMs = obs.nowMs + 500L))

        // 2. Stationary repeat (不动) -> ACTIVE, 0 queued
        val stationaryStep = live.stepFromOcr(
            ocrBlocks = baselineSampled,
            input = obs.copy(nowMs = obs.nowMs + 1_000L),
            guardDecision = guardDec,
            contactSession = custSess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = obs.nowMs + 1_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, stationaryStep.status)
        assertEquals(0, stationaryStep.newlyQueuedCount)
        assertEquals(0, live.getPendingCount())
        assertEquals(if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=STEP result=OK detail=STEP_COLLECTED" else "", stationaryStep.debugDiagnostic)

        // 3. Append one new high-confidence customer message below media with upward shift (追加一条仅一次)
        val shiftUp = -160
        val newBubbleNormY1 = 815
        val newBubbleNormY2 = 855
        val newMsgBubbleRect = SyntheticRect(171, 1920, 420, 120, 0xFFFFFFFF.toInt())
        val newMsgAvatarRect = SyntheticRect(32, 1920, 109, 109, 0xFF3A7BD5.toInt(), 0xFF2B5EA8.toInt())
        val step1Blocks = listOf(
            OcrLineBlock("媒体客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 280, 845, 325), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 490, 560, 525), confidence = 0.96f),
            OcrLineBlock("请问这款还有黑色L码吗", intArrayOf(175, newBubbleNormY1, 530, newBubbleNormY2), confidence = 0.95f),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val step1Pixels = buildSyntheticMediaChatPixelReader(
            avatar = SyntheticRect(32, 1512 + shiftUp, 109, 109, 0xFF3A7BD5.toInt(), 0xFF2B5EA8.toInt()),
            media = SyntheticRect(171, 1512 + shiftUp, 300, 540, 0xFF2D6A4F.toInt(), 0xFF52B788.toInt()),
            extraRects = listOf(
                rightCardRect.copy(y = rightCardRect.y + shiftUp),
                rightAvatarRect.copy(y = rightAvatarRect.y + shiftUp),
                newMsgBubbleRect,
                newMsgAvatarRect,
            ),
        )
        val step1Sampled = recognizeSyntheticChatFrame(step1Blocks, pixelReader = step1Pixels)
        val appendRes = live.stepFromOcr(
            ocrBlocks = step1Sampled,
            input = obs.copy(nowMs = obs.nowMs + 2_000L),
            guardDecision = guardDec,
            contactSession = custSess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = obs.nowMs + 2_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, appendRes.status)
        assertEquals(1, appendRes.newlyQueuedCount)
        assertEquals(1, live.getPendingCount())
        val queued = live.peekNextPending()!!
        assertEquals("请问这款还有黑色L码吗", queued.contentText)
        assertEquals(SOURCE_PROOF_OCR_LIVE_CHAT, queued.sourceProof)
        assertEquals("explicit_one_time_user_consent", queued.captureConsentMode)
        assertFalse(queued.toWirePayload().toString().contains("右侧旧卡片模糊"))

        // 4. Repeat screen (重复) -> ACTIVE, 0 newly queued, pendingCount remains 1
        val repeatRes = live.stepFromOcr(
            ocrBlocks = step1Sampled,
            input = obs.copy(nowMs = obs.nowMs + 3_000L),
            guardDecision = guardDec,
            contactSession = custSess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = obs.nowMs + 3_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, repeatRes.status)
        assertEquals(0, repeatRes.newlyQueuedCount)
        assertEquals(1, live.getPendingCount())

        // 5. Duplicated anchor (重复媒体块) -> PAUSED, LIVE_ANCHOR_LOST, 0 queued
        run {
            val dupLive = WeChatLiveReceptionEngine()
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                dupLive.enableFromOcr(
                    baselineSampled, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
            val dupPixels = buildSyntheticMediaChatPixelReader(
                avatar = SyntheticRect(32, 420, 109, 109, 0xFF3A7BD5.toInt(), 0xFF2B5EA8.toInt()),
                media = SyntheticRect(171, 420, 300, 540, 0xFF2D6A4F.toInt(), 0xFF52B788.toInt()),
                extraRects = listOf(
                    SyntheticRect(32, 1512, 109, 109, 0xFF3A7BD5.toInt(), 0xFF2B5EA8.toInt()),
                    SyntheticRect(171, 1512, 300, 540, 0xFF2D6A4F.toInt(), 0xFF52B788.toInt()),
                ),
            )
            val dupSampled = recognizeSyntheticChatFrame(baseOcrBlocks, pixelReader = dupPixels)
            val dupRes = dupLive.stepFromOcr(
                dupSampled, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.PAUSED, dupRes.status)
            assertEquals("LIVE_ANCHOR_LOST", dupRes.errorCode)
            assertEquals(0, dupRes.newlyQueuedCount)
            assertEquals(0, dupLive.getPendingCount())
            assertEquals(if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=STEP result=REJECT detail=ANCHOR_LOST" else "", dupRes.debugDiagnostic)
        }

        // 6. Lost / Clipped / Moved down (丢失、剪裁、下移) -> PAUSED, LIVE_ANCHOR_LOST, 0 queued
        val lostCases = listOf(
            "lost" to buildSyntheticMediaChatPixelReader(avatar = null, media = null),
            "clipped_bottom" to buildSyntheticMediaChatPixelReader(
                avatar = SyntheticRect(32, 1650, 109, 109, 0xFF3A7BD5.toInt(), 0xFF2B5EA8.toInt()),
                media = SyntheticRect(171, 1650, 300, 440, 0xFF2D6A4F.toInt(), 0xFF52B788.toInt()),
            ),
            "moved_down" to buildSyntheticMediaChatPixelReader(
                avatar = SyntheticRect(32, 1545, 109, 109, 0xFF3A7BD5.toInt(), 0xFF2B5EA8.toInt()),
                media = SyntheticRect(171, 1545, 300, 540, 0xFF2D6A4F.toInt(), 0xFF52B788.toInt()),
            ),
        )
        for ((label, badPixels) in lostCases) {
            val e = WeChatLiveReceptionEngine()
            assertEquals(
                label,
                LiveReceptionStatus.ACTIVE,
                e.enableFromOcr(
                    baselineSampled, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
            val badSampled = recognizeSyntheticChatFrame(baseOcrBlocks, pixelReader = badPixels)
            val badRes = e.stepFromOcr(
                badSampled, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.PAUSED, badRes.status)
            assertEquals(label, "LIVE_ANCHOR_LOST", badRes.errorCode)
            assertEquals(label, 0, badRes.newlyQueuedCount)
            assertEquals(label, 0, e.getPendingCount())
        }

        // 7. Modified media, avatar, width/height, or horizontal alignment (改动) -> PAUSED, LIVE_ANCHOR_LOST, 0 queued
        val modifiedCases = listOf(
            "media_color_changed" to buildSyntheticMediaChatPixelReader(
                media = SyntheticRect(171, 1512, 300, 540, 0xFFC0392B.toInt(), 0xFFE74C3C.toInt()),
            ),
            "avatar_changed" to buildSyntheticMediaChatPixelReader(
                avatar = SyntheticRect(32, 1512, 109, 109, 0xFFD35400.toInt(), 0xFFF39C12.toInt()),
            ),
            "media_width_changed" to buildSyntheticMediaChatPixelReader(
                media = SyntheticRect(171, 1512, 350, 540, 0xFF2D6A4F.toInt(), 0xFF52B788.toInt()),
            ),
            "media_x_shifted" to buildSyntheticMediaChatPixelReader(
                media = SyntheticRect(205, 1512, 300, 540, 0xFF2D6A4F.toInt(), 0xFF52B788.toInt()),
            ),
        )
        for ((label, modPixels) in modifiedCases) {
            val e = WeChatLiveReceptionEngine()
            assertEquals(
                label,
                LiveReceptionStatus.ACTIVE,
                e.enableFromOcr(
                    baselineSampled, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
            val modSampled = recognizeSyntheticChatFrame(baseOcrBlocks, pixelReader = modPixels)
            val modRes = e.stepFromOcr(
                modSampled, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.PAUSED, modRes.status)
            assertEquals(label, "LIVE_ANCHOR_LOST", modRes.errorCode)
            assertEquals(label, 0, modRes.newlyQueuedCount)
            assertEquals(label, 0, e.getPendingCount())
        }

        // 8. Confusion / Scroll-up / Silent non-text / Risk signals / Scope boundaries (混淆)
        run {
            // 8a. Scroll-up event + new item below media -> PAUSED, LIVE_ANCHOR_LOST
            val scrollEngine = WeChatLiveReceptionEngine()
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                scrollEngine.enableFromOcr(
                    baselineSampled, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
            scrollEngine.onScrollEvent(scrolledUp = true, nowMs = obs.nowMs + 1_500L)
            val scrollBlocked = scrollEngine.stepFromOcr(
                step1Sampled, obs.copy(nowMs = obs.nowMs + 2_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.PAUSED, scrollBlocked.status)
            assertEquals("LIVE_ANCHOR_LOST", scrollBlocked.errorCode)
            assertEquals(0, scrollBlocked.newlyQueuedCount)
            assertEquals(0, scrollEngine.getPendingCount())

            // 8b. Silent non-text sticker below media -> PAUSED, LIVE_ANCHOR_LOST
            val silentStickerEngine = WeChatLiveReceptionEngine()
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                silentStickerEngine.enableFromOcr(
                    baselineSampled, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
            val stickerBelowPixels = buildSyntheticMediaChatPixelReader(
                avatar = SyntheticRect(32, 1350, 109, 109, 0xFF3A7BD5.toInt(), 0xFF2B5EA8.toInt()),
                media = SyntheticRect(171, 1350, 300, 540, 0xFF2D6A4F.toInt(), 0xFF52B788.toInt()),
                extraRects = listOf(
                    SyntheticRect(171, 1930, 110, 110, 0xFFE67E22.toInt()),
                ),
            )
            val stickerBelowSampled = recognizeSyntheticChatFrame(baseOcrBlocks, pixelReader = stickerBelowPixels)
            val stickerRes = silentStickerEngine.stepFromOcr(
                stickerBelowSampled, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.PAUSED, stickerRes.status)
            assertEquals("LIVE_ANCHOR_LOST", stickerRes.errorCode)
            assertEquals(0, stickerRes.newlyQueuedCount)

            // 8c. Low-confidence risk signal (验证码 / 订单) in RIGHT_SELF must NOT be ignored
            for (riskText in listOf("验证码 8842", "订单异常待处理")) {
                val riskSampled = recognizeSyntheticChatFrame(
                    listOf(
                        OcrLineBlock("媒体客户", intArrayOf(380, 55, 620, 110)),
                        OcrLineBlock(riskText, intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                        OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                        OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
                    ),
                    pixelReader = basePixels,
                )
                val riskEngine = WeChatLiveReceptionEngine()
                val riskRes = riskEngine.enableFromOcr(
                    riskSampled, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                )
                assertEquals(LiveReceptionStatus.IDLE, riskRes.status)
                assertEquals("CHAT_NOTICE_OR_BUBBLE_UNCERTAIN", riskRes.errorCode)
                assertEquals(0, riskEngine.getPendingCount())
            }

            // 8d. Backfill (非补收) still rejects the exact same media+blurred-right frame
            val backfillRes = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                ocrBlocks = baselineSampled,
                targetCustomerName = "媒体客户",
                guardDecision = guardDec,
                expectedWechatId = "wxid_cs_media_01",
            )
            assertFalse(backfillRes.ok)
            assertEquals("CHAT_NOTICE_OR_BUBBLE_UNCERTAIN", backfillRes.errorCode)

            // 8e. Identity verification (非身份验证) still rejects blurred/media-only frame
            val idGuard = WeChatGuardEngine(
                WeChatIsolationConfig(
                    sameDeviceDualMode = true,
                    boundWechatId = "wxid_cs_media_01",
                    subscriptionId = "sub_media_1",
                    bindingVersion = 2,
                ),
            )
            idGuard.startContactVerificationFlow(ContactVerificationRole.CUSTOMER, "媒体客户", nowMs = obs.nowMs)
            val meOk = idGuard.stepContactVerificationFromOcr(
                ocrBlocks = listOf(
                    OcrLineBlock("客服主号", intArrayOf(220, 140, 560, 210)),
                    OcrLineBlock("微信号：wxid_cs_media_01", intArrayOf(220, 215, 760, 265)),
                    OcrLineBlock("服务", intArrayOf(140, 420, 290, 470)),
                    OcrLineBlock("收藏", intArrayOf(140, 520, 290, 570)),
                    OcrLineBlock("微信", intArrayOf(70, 900, 190, 960)),
                    OcrLineBlock("通讯录", intArrayOf(320, 900, 460, 960)),
                    OcrLineBlock("发现", intArrayOf(560, 900, 700, 960)),
                    OcrLineBlock("我", intArrayOf(800, 900, 920, 960)),
                ),
                input = obs,
                explicitOneTimeUserConsent = true,
            )
            assertEquals("need_private_chat", meOk.step)
            val idStepRes = idGuard.stepContactVerificationFromOcr(
                ocrBlocks = baselineSampled,
                input = obs.copy(nowMs = obs.nowMs + 200L),
                explicitOneTimeUserConsent = true,
            )
            assertFalse(idStepRes.ok)
            assertNull(idStepRes.session)
            assertFalse(
                WeChatChatBackfillVerifier.detectContactProfileFromOcr(
                    baselineSampled,
                    ownWechatId = "wxid_cs_media_01",
                ).found,
            )

            // 8f. 6-step Continuity Proof (非身份验证) also rejects the media-only frame
            val flowId = "flow_media_id_test"
            val scopeSignals = ProjectionScopeSignals(
                projectionSessionId = "proj_media_id_1",
                userChoiceConfigUsed = true,
                callbackRegistered = true,
                projectionActive = true,
                projectionStopped = false,
                capturedContentVisible = true,
                occludedVisibilityDropObserved = true,
                unexpectedResizeObserved = false,
                systemAppSelectorSucceeded = true,
                selectorBackedOut = false,
                selectorActivityName = ProjectionScopeSignals.SYSTEM_APP_SELECTOR_ACTIVITY,
                selectorPromptFlowId = flowId,
                selectorPromptEpoch = 1L,
                visibilityCallbackCount = 1,
                targetDisappearedObserved = false,
            )
            val proofSession = WeChatProjectionContinuityProof(
                ContinuitySessionConfig(
                    flowId = flowId,
                    role = ContactVerificationRole.CUSTOMER,
                    epoch = 1L,
                    projectionSessionId = "proj_media_id_1",
                    boundPrimaryWechatId = "wxid_cs_media_01",
                    expectedTargetName = "媒体客户",
                    bindingSnapshot = WeChatBindingSnapshot("sub_media_1", 2, true),
                    startedAtMs = obs.nowMs,
                    ttlMs = 120_000L,
                )
            )
            val envMe = ContinuityEnvironmentSnapshot(
                nowMs = obs.nowMs,
                flowId = flowId,
                role = ContactVerificationRole.CUSTOMER,
                epoch = 1L,
                bindingSnapshot = WeChatBindingSnapshot("sub_media_1", 2, true),
                scopeSignals = scopeSignals,
                observedPkg = WECHAT_PACKAGE,
                observedActivity = "com.tencent.mm.ui.LauncherUI",
                reportedWindowId = 601,
                visibleWindows = listOf(VisibleWindowMeta(pkg = WECHAT_PACKAGE, windowId = 601, rootReadable = true, isFocused = true, isActive = true)),
            )
            assertTrue(
                proofSession.step(
                    envMe,
                    listOf(
                        OcrLineBlock("客服主号", intArrayOf(220, 140, 560, 210)),
                        OcrLineBlock("微信号：wxid_cs_media_01", intArrayOf(220, 215, 760, 265)),
                        OcrLineBlock("服务", intArrayOf(140, 420, 290, 470)),
                        OcrLineBlock("收藏", intArrayOf(140, 520, 290, 570)),
                        OcrLineBlock("微信", intArrayOf(70, 900, 190, 960)),
                        OcrLineBlock("通讯录", intArrayOf(320, 900, 460, 960)),
                        OcrLineBlock("发现", intArrayOf(560, 900, 700, 960)),
                        OcrLineBlock("我", intArrayOf(800, 900, 920, 960)),
                    ),
                ).ok,
            )
            val proofChatFail = proofSession.step(envMe.copy(nowMs = obs.nowMs + 100L), baselineSampled)
            assertFalse(proofChatFail.ok)
            assertEquals("CHAT_ANCHOR_INSUFFICIENT", proofChatFail.errorCode)
        }

        // 8g. Scaled & Dark-theme layout (720x1600, #111111, offset coords) proves zero hardcoded coordinates or colors
        run {
            val darkPixels = buildSyntheticMediaChatPixelReader(
                widthPx = 720,
                heightPx = 1600,
                canvasRgb = 0xFF111111.toInt(),
                inputBarTopPx = 1408,
                inputBarRgb = 0xFF1E1E1E.toInt(),
                avatar = SyntheticRect(24, 990, 74, 74, 0xFF4EA8DE.toInt(), 0xFF2B6CB0.toInt()),
                media = SyntheticRect(118, 990, 208, 360, 0xFF38A169.toInt(), 0xFF276749.toInt()),
                extraRects = listOf(
                    SyntheticRect(360, 510, 260, 170, 0xFF2C2C2C.toInt()),
                    SyntheticRect(630, 510, 74, 74, 0xFF805AD5.toInt()),
                ),
            )
            val darkBase = recognizeSyntheticChatFrame(baseOcrBlocks, widthPx = 720, heightPx = 1600, pixelReader = darkPixels)
            val darkLive = WeChatLiveReceptionEngine()
            val darkRes = darkLive.enableFromOcr(
                darkBase, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, darkRes.status)
            assertEquals(0, darkRes.newlyQueuedCount)

            val darkStepPixels = buildSyntheticMediaChatPixelReader(
                widthPx = 720,
                heightPx = 1600,
                canvasRgb = 0xFF111111.toInt(),
                inputBarTopPx = 1408,
                inputBarRgb = 0xFF1E1E1E.toInt(),
                avatar = SyntheticRect(24, 870, 74, 74, 0xFF4EA8DE.toInt(), 0xFF2B6CB0.toInt()),
                media = SyntheticRect(118, 870, 208, 360, 0xFF38A169.toInt(), 0xFF276749.toInt()),
                extraRects = listOf(
                    SyntheticRect(118, 1270, 280, 90, 0xFF2C2C2C.toInt()),
                    SyntheticRect(24, 1270, 74, 74, 0xFF4EA8DE.toInt(), 0xFF2B6CB0.toInt()),
                ),
            )
            val darkStepSampled = recognizeSyntheticChatFrame(
                step1Blocks,
                widthPx = 720,
                heightPx = 1600,
                pixelReader = darkStepPixels,
            )
            val darkStepRes = darkLive.stepFromOcr(
                darkStepSampled, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, darkStepRes.status)
            assertEquals(1, darkStepRes.newlyQueuedCount)
            assertEquals("请问这款还有黑色L码吗", darkLive.peekNextPending()!!.contentText)
        }

        // 8h. Uncertain increment below media in STEP (混淆增量) -> PAUSED, 0 queued
        run {
            val uncBlocks = listOf(
                OcrLineBlock("媒体客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 280, 845, 325), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 490, 560, 525), confidence = 0.96f),
                OcrLineBlock("模糊新来信", intArrayOf(175, newBubbleNormY1, 530, newBubbleNormY2), confidence = 0.41f),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            )
            val uncSampled = recognizeSyntheticChatFrame(uncBlocks, pixelReader = step1Pixels)
            val uncEngine = WeChatLiveReceptionEngine()
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                uncEngine.enableFromOcr(
                    baselineSampled, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
            val uncStepRes = uncEngine.stepFromOcr(
                uncSampled, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.PAUSED, uncStepRes.status)
            assertEquals("OCR_LOW_CONFIDENCE", uncStepRes.errorCode)
            assertEquals(if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=STEP result=REJECT detail=LEFT_INBOUND_LOW_CONF" else "", uncStepRes.debugDiagnostic)
            assertEquals(0, uncStepRes.newlyQueuedCount)
            assertEquals(0, uncEngine.getPendingCount())
        }

        // 9. Manager role (经理) -> NEVER uses media boundary compatibility path
        run {
            val mgrBlocks = listOf(
                OcrLineBlock("媒体经理", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            )
            val mgrSampled = recognizeSyntheticChatFrame(mgrBlocks, pixelReader = basePixels)
            val mgrEngine = WeChatLiveReceptionEngine()
            val mgrRes = mgrEngine.enableFromOcr(
                mgrSampled, obs, mgrGuard, mgrSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.IDLE, mgrRes.status)
            assertEquals("CHAT_NOTICE_OR_BUBBLE_UNCERTAIN", mgrRes.errorCode)
            assertEquals(if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=BASELINE result=REJECT detail=RIGHT_SELF_LOW_CONF" else "", mgrRes.debugDiagnostic)
            assertEquals(0, mgrEngine.getPendingCount())
        }

        // 10. No media (无图) -> maintains original RIGHT_SELF_LOW_CONF rejection
        run {
            val noMediaSampled = recognizeSyntheticChatFrame(
                baseOcrBlocks,
                pixelReader = buildSyntheticMediaChatPixelReader(avatar = null, media = null),
            )
            val noMediaEngine = WeChatLiveReceptionEngine()
            val noMediaRes = noMediaEngine.enableFromOcr(
                noMediaSampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.IDLE, noMediaRes.status)
            assertEquals("CHAT_NOTICE_OR_BUBBLE_UNCERTAIN", noMediaRes.errorCode)
            assertEquals(if (com.touchlink.android.BuildConfig.DEBUG) "LIVE_DIAG phase=BASELINE result=REJECT detail=RIGHT_SELF_LOW_CONF" else "", noMediaRes.debugDiagnostic)
            assertEquals(0, noMediaEngine.getPendingCount())
        }

        // 11. Original 5 rejection paths still reject even when unique media boundary is present
        run {
            val fiveRejects = listOf(
                Triple(
                    "LOW_CONF_TIME_BAR",
                    "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                    listOf(
                        OcrLineBlock("媒体客户", intArrayOf(380, 55, 620, 110)),
                        OcrLineBlock("15:10", intArrayOf(420, 560, 580, 595), confidence = 0.4f),
                        OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
                    ),
                ),
                Triple(
                    "RIGHT_SELF_LOW_CONF",
                    "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                    listOf(
                        OcrLineBlock("媒体客户", intArrayOf(380, 55, 620, 110)),
                        OcrLineBlock("右气泡无图", intArrayOf(500, 350, 845, 395), confidence = 0.4f),
                        OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
                    ),
                ),
                Triple(
                    "CENTERED_NOTICE_UNCERTAIN",
                    "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                    listOf(
                        OcrLineBlock("媒体客户", intArrayOf(380, 55, 620, 110)),
                        OcrLineBlock("居中验证提示", intArrayOf(320, 420, 680, 465), confidence = 0.4f),
                        OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
                    ),
                ),
                Triple(
                    "BUBBLE_SIDE_AMBIGUOUS",
                    "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
                    listOf(
                        OcrLineBlock("媒体客户", intArrayOf(380, 55, 620, 110)),
                        OcrLineBlock("模糊方向文本", intArrayOf(260, 420, 640, 465), confidence = 0.4f),
                        OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
                    ),
                ),
                Triple(
                    "LEFT_INBOUND_LOW_CONF",
                    "OCR_LOW_CONFIDENCE",
                    listOf(
                        OcrLineBlock("媒体客户", intArrayOf(380, 55, 620, 110)),
                        OcrLineBlock("左气泡低置", intArrayOf(150, 420, 480, 465), confidence = 0.4f),
                        OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
                    ),
                ),
            )
            for ((detail, code, blks) in fiveRejects) {
                val pixelsForCase = if (detail == "RIGHT_SELF_LOW_CONF") {
                    buildSyntheticMediaChatPixelReader(avatar = null, media = null)
                } else {
                    basePixels
                }
                val sampled = recognizeSyntheticChatFrame(blks, pixelReader = pixelsForCase)
                val e = WeChatLiveReceptionEngine()
                val res = e.enableFromOcr(
                    sampled, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                )
                assertEquals(detail, LiveReceptionStatus.IDLE, res.status)
                assertEquals(detail, code, res.errorCode)
                if (com.touchlink.android.BuildConfig.DEBUG) {
                    assertEquals(detail, "LIVE_DIAG phase=BASELINE result=REJECT detail=$detail", res.debugDiagnostic)
                } else {
                    assertEquals(detail, "", res.debugDiagnostic)
                }
                assertEquals(detail, 0, res.newlyQueuedCount)
                assertEquals(detail, 0, e.getPendingCount())
            }
        }
    }

    @Test
    fun testComplexPhotoTexturesAndInternalLightBandsReconstructWithoutMergingAcrossCleanGaps() {
        val (guardDec, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_media_tex",
            contactTitle = "纹理客户",
            contactWechatId = "wxid_cust_media_tex",
            verificationId = "cv_media_tex_1",
            subscriptionId = "sub_media_tex_1",
            baseTimeMs = 1_766_800_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 602, nowMs = 1_766_800_001_000L)
        val canvas = 0xFFEDEDED.toInt()
        val inputRgb = 0xFFF7F7F7.toInt()
        val avatarRect = SyntheticRect(32, 1512, 109, 109, 0xFF3A7BD5.toInt(), 0xFF9AC4F8.toInt())

        val headerOnlyBlocks = listOf(
            OcrLineBlock("纹理客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )

        // 1. Scattered light texture inside media (canvas-like speckles/streaks)
        val scatteredPixels: (Int, Int) -> Int = { px, py ->
            when {
                py >= 2090 -> inputRgb
                avatarRect.contains(px, py) -> avatarRect.colorAt(px, py)
                px in 171 until 471 && py in 1512 until 2052 -> {
                    val onBorder = px < 180 || px >= 462 || py < 1521 || py >= 2043
                    val textured = ((px * 7 + py * 13) % 11) < 5
                    if (onBorder || textured) 0xFF34495E.toInt() else canvas
                }
                else -> canvas
            }
        }

        // 2. Near-bottom light horizontal band with solid vertical side borders (70px band matching canvas)
        val lightBandPixels: (Int, Int) -> Int = { px, py ->
            when {
                py >= 2090 -> inputRgb
                avatarRect.contains(px, py) -> avatarRect.colorAt(px, py)
                px in 171 until 471 && py in 1512 until 2052 -> {
                    val inNearBottomBand = py in 1920..1990 && px in 182..459
                    if (inNearBottomBand) canvas else 0xFF2C5F2D.toInt()
                }
                else -> canvas
            }
        }

        // 3. Large internal light/white block inside media (covering middle 70% of interior)
        val internalWhiteBlockPixels: (Int, Int) -> Int = { px, py ->
            when {
                py >= 2090 -> inputRgb
                avatarRect.contains(px, py) -> avatarRect.colorAt(px, py)
                px in 171 until 471 && py in 1512 until 2052 -> {
                    val inWhiteBlock = px in 210..431 && py in 1620..1950
                    if (inWhiteBlock) canvas else 0xFF5D4037.toInt()
                }
                else -> canvas
            }
        }

        // 3b. Near-bottom light band with thin 3px vertical side borders & thin 5px bottom border
        val thinBorderLightBandPixels: (Int, Int) -> Int = { px, py ->
            when {
                py >= 2090 -> inputRgb
                avatarRect.contains(px, py) -> avatarRect.colorAt(px, py)
                px in 171 until 471 && py in 1512 until 2052 -> {
                    val inNearBottomBand = py in 2010..2046 && px in 174..467
                    if (inNearBottomBand) canvas else 0xFF2C5F2D.toInt()
                }
                else -> canvas
            }
        }

        for ((label, reader) in listOf(
            "scattered_light" to scatteredPixels,
            "near_bottom_light_band_with_vertical_sides" to lightBandPixels,
            "thin_border_near_bottom_light_band" to thinBorderLightBandPixels,
            "internal_white_block" to internalWhiteBlockPixels,
        )) {
            val directObs = LocalScreenOcrCapture.detectHistoryMediaBoundaryObservation(
                blocks = headerOnlyBlocks,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = reader,
            )
            assertNotNull(label, directObs)
            assertEquals(label, HistoryMediaBoundaryStatus.UNIQUE_COMPLETE, directObs!!.status)
            assertEquals(label, 1, directObs.candidateCount)
            assertTrue(label, directObs.hasNeutralBottomWhitespace)
            assertTrue(label, directObs.avatarBoundsPx[0] in 30..34)
            assertTrue(label, directObs.avatarBoundsPx[1] in 1510..1514)
            assertTrue(label, directObs.avatarBoundsPx[2] in 138..142)
            assertTrue(label, directObs.avatarBoundsPx[3] in 1618..1622)
            assertTrue(label, directObs.mediaBoundsPx[0] in 169..173)
            assertTrue(label, directObs.mediaBoundsPx[1] in 1510..1514)
            assertTrue(label, directObs.mediaBoundsPx[2] in 468..472)
            assertTrue(label, directObs.mediaBoundsPx[3] in 2049..2053)

            // Full baseline + append-one flow with blurred right history above
            val flowBaseBlocks = listOf(
                OcrLineBlock("纹理客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            )
            val sampledBase = recognizeSyntheticChatFrame(flowBaseBlocks, pixelReader = reader)
            val engine = WeChatLiveReceptionEngine()
            val baseRes = engine.enableFromOcr(
                sampledBase, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.ACTIVE, baseRes.status)
            assertEquals(label, 0, baseRes.newlyQueuedCount)

            val shift = -180
            val shiftedReader: (Int, Int) -> Int = { px, py ->
                when {
                    py >= 2090 -> inputRgb
                    px in 32 until 141 && py in 1920 until 2029 -> avatarRect.colorAt(px, py - 408)
                    px in 171 until 560 && py in 1920 until 2030 -> 0xFFFFFFFF.toInt()
                    py in 1332 until 1872 -> reader(px, py - shift)
                    else -> canvas
                }
            }
            val stepBlocks = listOf(
                OcrLineBlock("纹理客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 275, 845, 320), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 485, 560, 520), confidence = 0.96f),
                OcrLineBlock("纹理写真图已确认收到", intArrayOf(175, 815, 530, 855), confidence = 0.95f),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            )
            val sampledStep = recognizeSyntheticChatFrame(stepBlocks, pixelReader = shiftedReader)
            val stepRes = engine.stepFromOcr(
                sampledStep, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.ACTIVE, stepRes.status)
            assertEquals(label, 1, stepRes.newlyQueuedCount)
            assertEquals(label, "纹理写真图已确认收到", engine.peekNextPending()!!.contentText)
        }

        // 4. Negative: NEVER merge two distinct media blocks separated by a clean background gap (32px)
        val twoDistinctMediaPixels: (Int, Int) -> Int = { px, py ->
            when {
                py >= 2090 -> inputRgb
                px in 32 until 141 && py in 940 until 1049 -> avatarRect.colorAt(px, py)
                px in 171 until 471 && py in 940 until 1480 -> 0xFF3A5A40.toInt()
                px in 32 until 141 && py in 1512 until 1621 -> avatarRect.colorAt(px, py)
                px in 171 until 471 && py in 1512 until 2052 -> 0xFF2D6A4F.toInt()
                else -> canvas
            }
        }
        val twoObs = LocalScreenOcrCapture.detectHistoryMediaBoundaryObservation(
            blocks = headerOnlyBlocks,
            widthPx = 1080,
            heightPx = 2376,
            pixelReader = twoDistinctMediaPixels,
        )
        assertNotNull(twoObs)
        assertEquals(HistoryMediaBoundaryStatus.DUPLICATE_OR_AMBIGUOUS, twoObs!!.status)
        assertEquals(2, twoObs.candidateCount)

        // 5. Negative: even when upper media has NO avatar, clean 16px background gap MUST NOT merge it with lower media
        val unmergedUpperNoAvatarPixels: (Int, Int) -> Int = { px, py ->
            when {
                py >= 2090 -> inputRgb
                px in 171 until 471 && py in 1180 until 1496 -> 0xFF8D5524.toInt()
                px in 32 until 141 && py in 1512 until 1621 -> avatarRect.colorAt(px, py)
                px in 171 until 471 && py in 1512 until 2052 -> 0xFF2D6A4F.toInt()
                else -> canvas
            }
        }
        val unmergedObs = LocalScreenOcrCapture.detectHistoryMediaBoundaryObservation(
            blocks = headerOnlyBlocks,
            widthPx = 1080,
            heightPx = 2376,
            pixelReader = unmergedUpperNoAvatarPixels,
        )
        assertNotNull(unmergedObs)
        assertEquals(HistoryMediaBoundaryStatus.UNIQUE_COMPLETE, unmergedObs!!.status)
        assertTrue(unmergedObs.mediaBoundsPx[1] in 1510..1514)
        assertTrue(unmergedObs.mediaBoundsPx[3] in 2049..2053)
    }

    @Test
    fun testNarrowStickersAndMixedTextWithStickerBelowMediaRejectedWhileValidTextAndTextureControlsPass() {
        val (guardDec, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_sticker_01",
            contactTitle = "纹理客户",
            contactWechatId = "wxid_cust_sticker_1",
            verificationId = "cv_sticker_1",
            subscriptionId = "sub_sticker_1",
            baseTimeMs = 1_766_750_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 701, nowMs = 1_766_750_001_000L)
        val canvas = 0xFFEDEDED.toInt()
        val inputRgb = 0xFFF7F7F7.toInt()
        val avatarFill = 0xFF3A7BD5.toInt()
        val avatarStripe = 0xFF2B5EA8.toInt()
        val bubbleRgb = 0xFFFFFFFF.toInt()
        val mediaFill = 0xFF2D6A4F.toInt()
        val mediaStripe = 0xFF52B788.toInt()

        val headerOnlyBlocks = listOf(
            OcrLineBlock("纹理客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val rightCardRect = SyntheticRect(520, 620, 400, 260, 0xFFFFFFFF.toInt(), 0xFFD9E2EC.toInt())
        val rightAvatarRect = SyntheticRect(939, 620, 109, 109, 0xFF8C52FF.toInt())
        val baselineBlocks = listOf(
            OcrLineBlock("纹理客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 290, 845, 335), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 505, 560, 540), confidence = 0.96f),
            OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
        )
        val cleanBaselinePixels = buildSyntheticMediaChatPixelReader(
            avatar = SyntheticRect(32, 1350, 109, 109, avatarFill, avatarStripe),
            media = SyntheticRect(171, 1350, 300, 540, mediaFill, mediaStripe),
            extraRects = listOf(rightCardRect, rightAvatarRect),
        )
        val cleanBaselineSampled = recognizeSyntheticChatFrame(baselineBlocks, pixelReader = cleanBaselinePixels)

        // 1. Negative repro: narrow stickers (w = 36 / 60 / 110, white #FFFFFF & orange #E67E22) at left/center/right
        // below media MUST trigger hasUnexplainedContentBelowMedia and reject BASELINE & STEP.
        val stickerPositions = listOf(
            "left" to 32,
            "center" to 510,
            "right" to 960,
        )
        val stickerWidths = listOf(36, 60, 110)
        val stickerColors = listOf(
            "white" to 0xFFFFFFFF.toInt(),
            "orange" to 0xFFE67E22.toInt(),
        )
        for ((posLabel, sx) in stickerPositions) {
            for (sw in stickerWidths) {
                for ((colorLabel, sRgb) in stickerColors) {
                    val label = "sticker_${posLabel}_w${sw}_${colorLabel}"
                    val stickerRect = SyntheticRect(sx, 1930, sw, 110, sRgb)
                    val stickerPixels = buildSyntheticMediaChatPixelReader(
                        avatar = SyntheticRect(32, 1350, 109, 109, avatarFill, avatarStripe),
                        media = SyntheticRect(171, 1350, 300, 540, mediaFill, mediaStripe),
                        extraRects = listOf(rightCardRect, rightAvatarRect, stickerRect),
                    )
                    val rawObs = LocalScreenOcrCapture.detectHistoryMediaBoundaryObservation(
                        blocks = headerOnlyBlocks,
                        widthPx = 1080,
                        heightPx = 2376,
                        pixelReader = stickerPixels,
                    )
                    assertNotNull(label, rawObs)
                    assertEquals(
                        "$label status=${rawObs!!.status} cnt=${rawObs.candidateCount} bottomWs=${rawObs.bottomWhitespacePx}",
                        HistoryMediaBoundaryStatus.UNIQUE_COMPLETE,
                        rawObs.status,
                    )
                    assertTrue(
                        "$label status=${rawObs.status} unexplained=${rawObs.hasUnexplainedContentBelowMedia} neutral=${rawObs.hasNeutralBottomWhitespace} bottomWs=${rawObs.bottomWhitespacePx}",
                        rawObs.hasUnexplainedContentBelowMedia,
                    )
                    assertFalse(label, rawObs.hasNeutralBottomWhitespace)

                    val baseEngine = WeChatLiveReceptionEngine()
                    val baseSampled = recognizeSyntheticChatFrame(baselineBlocks, pixelReader = stickerPixels)
                    val baseRes = baseEngine.enableFromOcr(
                        ocrBlocks = baseSampled,
                        input = obs,
                        guardDecision = guardDec,
                        contactSession = custSess,
                        wsOnline = true,
                        screenUnlocked = true,
                        explicitOneTimeUserConsent = true,
                    )
                    assertEquals(label, LiveReceptionStatus.IDLE, baseRes.status)
                    assertEquals(label, 0, baseRes.newlyQueuedCount)
                    assertEquals(label, 0, baseEngine.getPendingCount())

                    val stepEngine = WeChatLiveReceptionEngine()
                    assertEquals(
                        label,
                        LiveReceptionStatus.ACTIVE,
                        stepEngine.enableFromOcr(
                            ocrBlocks = cleanBaselineSampled,
                            input = obs,
                            guardDecision = guardDec,
                            contactSession = custSess,
                            wsOnline = true,
                            screenUnlocked = true,
                            explicitOneTimeUserConsent = true,
                        ).status,
                    )
                    val stepSampled = recognizeSyntheticChatFrame(headerOnlyBlocks, pixelReader = stickerPixels)
                    val stepRes = stepEngine.stepFromOcr(
                        ocrBlocks = stepSampled,
                        input = obs.copy(nowMs = obs.nowMs + 1_000L),
                        guardDecision = guardDec,
                        contactSession = custSess,
                        wsOnline = true,
                        screenUnlocked = true,
                        nowMs = obs.nowMs + 1_000L,
                        explicitOneTimeUserConsent = true,
                    )
                    assertEquals(label, LiveReceptionStatus.PAUSED, stepRes.status)
                    assertEquals(label, "LIVE_ANCHOR_LOST", stepRes.errorCode)
                    assertEquals(label, 0, stepRes.newlyQueuedCount)
                    assertEquals(label, 0, stepEngine.getPendingCount())
                }
            }
        }

        // 2. Mixed frame in STEP: 1 corroborated new customer text bubble + paired avatar PLUS narrow sticker
        // either above the text, below the text, or on the right side MUST STILL reject (0 queued).
        data class MixedPlacement(
            val label: String,
            val mediaY: Int,
            val textBubbleY: Int,
            val stickerX: Int,
            val stickerY: Int,
        )
        val mixedPlacements = listOf(
            MixedPlacement("sticker_above_text", mediaY = 1150, textBubbleY = 1910, stickerX = 32, stickerY = 1720),
            MixedPlacement("sticker_below_text", mediaY = 1150, textBubbleY = 1720, stickerX = 510, stickerY = 1930),
            MixedPlacement("sticker_right_of_text", mediaY = 1150, textBubbleY = 1720, stickerX = 960, stickerY = 1930),
        )
        for (placement in mixedPlacements) {
            for (sw in stickerWidths) {
                for ((colorLabel, sRgb) in stickerColors) {
                    val label = "${placement.label}_w${sw}_${colorLabel}"
                    val textTopNorm = (placement.textBubbleY * 1000) / 2376 + 8
                    val textBottomNorm = ((placement.textBubbleY + 90) * 1000) / 2376 - 8
                    val mixedBlocks = listOf(
                        OcrLineBlock("纹理客户", intArrayOf(380, 55, 620, 110)),
                        OcrLineBlock("请问这款还有黑色L码吗", intArrayOf(185, textTopNorm, 610, textBottomNorm), confidence = 0.96f),
                        OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
                    )
                    val mixedPixels = buildSyntheticMediaChatPixelReader(
                        avatar = SyntheticRect(32, placement.mediaY, 109, 109, avatarFill, avatarStripe),
                        media = SyntheticRect(171, placement.mediaY, 300, 540, mediaFill, mediaStripe),
                        extraRects = listOf(
                            SyntheticRect(32, placement.textBubbleY, 109, 109, avatarFill, avatarStripe),
                            SyntheticRect(171, placement.textBubbleY, 520, 90, bubbleRgb),
                            SyntheticRect(placement.stickerX, placement.stickerY, sw, 110, sRgb),
                        ),
                    )
                    val e = WeChatLiveReceptionEngine()
                    assertEquals(
                        label,
                        LiveReceptionStatus.ACTIVE,
                        e.enableFromOcr(
                            ocrBlocks = cleanBaselineSampled,
                            input = obs,
                            guardDecision = guardDec,
                            contactSession = custSess,
                            wsOnline = true,
                            screenUnlocked = true,
                            explicitOneTimeUserConsent = true,
                        ).status,
                    )
                    val mixedSampled = recognizeSyntheticChatFrame(mixedBlocks, pixelReader = mixedPixels)
                    val stepRes = e.stepFromOcr(
                        ocrBlocks = mixedSampled,
                        input = obs.copy(nowMs = obs.nowMs + 1_000L),
                        guardDecision = guardDec,
                        contactSession = custSess,
                        wsOnline = true,
                        screenUnlocked = true,
                        nowMs = obs.nowMs + 1_000L,
                        explicitOneTimeUserConsent = true,
                    )
                    assertEquals(label, LiveReceptionStatus.PAUSED, stepRes.status)
                    assertEquals(label, "LIVE_ANCHOR_LOST", stepRes.errorCode)
                    assertEquals(label, 0, stepRes.newlyQueuedCount)
                    assertEquals(label, 0, e.getPendingCount())
                }
            }
        }

        // 3. Control A: Clean corroborated new text bubble + paired avatar + input bar (no extra sticker) MUST pass.
        run {
            val e = WeChatLiveReceptionEngine()
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                e.enableFromOcr(
                    ocrBlocks = cleanBaselineSampled,
                    input = obs,
                    guardDecision = guardDec,
                    contactSession = custSess,
                    wsOnline = true,
                    screenUnlocked = true,
                    explicitOneTimeUserConsent = true,
                ).status,
            )
            val textTopNorm = (1910 * 1000) / 2376 + 8
            val textBottomNorm = (2000 * 1000) / 2376 - 8
            val validTextBlocks = listOf(
                OcrLineBlock("纹理客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("请问这款还有黑色L码吗", intArrayOf(185, textTopNorm, 610, textBottomNorm), confidence = 0.96f),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            )
            val validTextPixels = buildSyntheticMediaChatPixelReader(
                avatar = SyntheticRect(32, 1350, 109, 109, avatarFill, avatarStripe),
                media = SyntheticRect(171, 1350, 300, 540, mediaFill, mediaStripe),
                extraRects = listOf(
                    SyntheticRect(32, 1910, 109, 109, avatarFill, avatarStripe),
                    SyntheticRect(171, 1910, 520, 90, bubbleRgb),
                ),
            )
            val sampled = recognizeSyntheticChatFrame(validTextBlocks, pixelReader = validTextPixels)
            val stepRes = e.stepFromOcr(
                ocrBlocks = sampled,
                input = obs.copy(nowMs = obs.nowMs + 2_000L),
                guardDecision = guardDec,
                contactSession = custSess,
                wsOnline = true,
                screenUnlocked = true,
                nowMs = obs.nowMs + 2_000L,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, stepRes.status)
            assertEquals(1, stepRes.newlyQueuedCount)
            assertEquals(1, e.getPendingCount())
            assertEquals("请问这款还有黑色L码吗", e.peekNextPending()?.contentText)
        }

        // 4. Control B: Complex photo with scattered internal light texture + valid text bubble + paired avatar MUST pass.
        run {
            val texturePhotoPixels: (Int, Int) -> Int = { px, py ->
                when {
                    py >= 2090 -> inputRgb
                    px in 520 until 920 && py in 620 until 880 -> rightCardRect.colorAt(px, py)
                    px in 939 until 1048 && py in 620 until 729 -> rightAvatarRect.colorAt(px, py)
                    px in 32 until 141 && py in 1350 until 1459 ->
                        if ((px + py) % 24 < 8) avatarStripe else avatarFill
                    px in 171 until 471 && py in 1350 until 1890 -> when {
                        px in 179..463 && (py in 1430..1465 || py in 1610..1650 || py in 1760..1788) ->
                            if ((px * 5 + py * 3) % 19 < 11) 0xFFEDEDED.toInt() else 0xFFD8E2DC.toInt()
                        (px * 7 + py * 11) % 37 < 7 -> 0xFFF4F1DE.toInt()
                        (px + py) % 29 < 10 -> mediaStripe
                        else -> mediaFill
                    }
                    else -> canvas
                }
            }
            val e = WeChatLiveReceptionEngine()
            val textureBaseSampled = recognizeSyntheticChatFrame(baselineBlocks, pixelReader = texturePhotoPixels)
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                e.enableFromOcr(
                    ocrBlocks = textureBaseSampled,
                    input = obs,
                    guardDecision = guardDec,
                    contactSession = custSess,
                    wsOnline = true,
                    screenUnlocked = true,
                    explicitOneTimeUserConsent = true,
                ).status,
            )
            val textTopNorm = (1910 * 1000) / 2376 + 8
            val textBottomNorm = (2000 * 1000) / 2376 - 8
            val textureStepBlocks = listOf(
                OcrLineBlock("纹理客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("请问这款还有黑色L码吗", intArrayOf(185, textTopNorm, 610, textBottomNorm), confidence = 0.96f),
                OcrLineBlock("按住 说话", intArrayOf(220, 900, 720, 960)),
            )
            val textureStepPixels: (Int, Int) -> Int = { px, py ->
                when {
                    px in 32 until 141 && py in 1910 until 2019 ->
                        if ((px + py) % 24 < 8) avatarStripe else avatarFill
                    px in 171 until 691 && py in 1910 until 2000 -> bubbleRgb
                    else -> texturePhotoPixels(px, py)
                }
            }
            val textureStepSampled = recognizeSyntheticChatFrame(textureStepBlocks, pixelReader = textureStepPixels)
            val stepRes = e.stepFromOcr(
                ocrBlocks = textureStepSampled,
                input = obs.copy(nowMs = obs.nowMs + 2_000L),
                guardDecision = guardDec,
                contactSession = custSess,
                wsOnline = true,
                screenUnlocked = true,
                nowMs = obs.nowMs + 2_000L,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, stepRes.status)
            assertEquals(1, stepRes.newlyQueuedCount)
            assertEquals(1, e.getPendingCount())
        }
    }

    @Test
    fun testTrailingCenteredGrayRowBoundaryRealAspectRatioAndAllGuards() {
        val (guardDec, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_trailing_01",
            contactTitle = "尾行客户",
            contactWechatId = "wxid_cust_trailing_1",
            verificationId = "cv_trailing_1",
            subscriptionId = "sub_trailing_1",
            baseTimeMs = 1_766_800_000_000L,
        )
        val (mgrGuard, mgrSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.MANAGER,
            primaryWechatId = "wxid_cs_trailing_01",
            contactTitle = "尾行经理",
            contactWechatId = "wxid_mgr_trailing_1",
            verificationId = "cv_trailing_mgr_1",
            subscriptionId = "sub_trailing_1",
            baseTimeMs = 1_766_800_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 801, nowMs = 1_766_800_001_000L)

        val canvas = 0xFFEDEDED.toInt()
        val dividerGray = 0xFFD9D9D9.toInt()
        val whiteBox = 0xFFFFFFFF.toInt()
        val iconDark = 0xFF333333.toInt()
        val textGray = 0xFF888888.toInt()
        val textGrayAlt = 0xFF909090.toInt()
        val avatarFill = 0xFF3A7BD5.toInt()
        val avatarStripe = 0xFF2B5EA8.toInt()
        val mediaFill = 0xFF2D6A4F.toInt()
        val mediaStripe = 0xFF52B788.toInt()
        val rightCard = SyntheticRect(520, 760, 400, 260, 0xFFFFFFFF.toInt(), 0xFFD9E2EC.toInt())
        val rightAv = SyntheticRect(939, 760, 109, 109, 0xFF8C52FF.toInt())

        fun isInCircle(px: Int, py: Int, cx: Int, cy: Int, r: Int): Boolean {
            val dx = px - cx
            val dy = py - cy
            return dx * dx + dy * dy <= r * r
        }

        fun glyphStrokePixel(px: Int, py: Int, rx: Int, ry: Int, rw: Int, rh: Int): Boolean {
            if (px !in rx until (rx + rw) || py !in ry until (ry + rh)) return false
            val gx = px - rx
            val gy = py - ry
            val charCell = gx % 24
            if (charCell >= 16) return false // character spacing gap
            val rowInGlyph = gy in 4 until (rh - 4)
            return rowInGlyph && ((charCell % 6 < 3) || (gy % 10 < 3))
        }

        fun buildRealLayoutPixels(
            widthPx: Int = 1080,
            heightPx: Int = 2376,
            shiftUpPx: Int = 0,
            includeTrailingGlyphs: Boolean = true,
            solidTrailingBlock: Boolean = false,
            trailingRgb: Int = textGray,
            trailingShiftY: Int = 0,
            extraStickers: List<SyntheticRect> = emptyList(),
            newBubble: SyntheticRect? = null,
            newAvatar: SyntheticRect? = null,
        ): (Int, Int) -> Int {
            val avRect = SyntheticRect(
                x = (32 * widthPx) / 1080,
                y = ((1512 * heightPx) / 2376) - shiftUpPx,
                w = (109 * widthPx) / 1080,
                h = (109 * widthPx) / 1080,
                fillRgb = avatarFill,
                stripeRgb = avatarStripe,
            )
            val mdRect = SyntheticRect(
                x = (171 * widthPx) / 1080,
                y = ((1512 * heightPx) / 2376) - shiftUpPx,
                w = (300 * widthPx) / 1080,
                h = (540 * heightPx) / 2376,
                fillRgb = mediaFill,
                stripeRgb = mediaStripe,
            )
            val trX = (384 * widthPx) / 1080
            val trW = (310 * widthPx) / 1080
            val trY = ((2096 * heightPx) / 2376) - shiftUpPx + trailingShiftY
            val trH = maxOf(18, (37 * heightPx) / 2376)

            val divY = (2174 * heightPx) / 2376
            val barTop = (2198 * heightPx) / 2376
            val barBot = (2304 * heightPx) / 2376
            val barMidY = (barTop + barBot) / 2
            val iconR = (38 * widthPx) / 1080
            val boxLeft = (156 * widthPx) / 1080
            val boxRight = (820 * widthPx) / 1080
            val leftIconCx = (82 * widthPx) / 1080
            val rightIcon1Cx = (882 * widthPx) / 1080
            val rightIcon2Cx = (990 * widthPx) / 1080

            return { px, py ->
                when {
                    py in divY until (divY + 2) -> dividerGray
                    py in barTop..barBot && px in boxLeft..boxRight -> whiteBox
                    isInCircle(px, py, leftIconCx, barMidY, iconR) -> iconDark
                    isInCircle(px, py, rightIcon1Cx, barMidY, iconR) -> iconDark
                    isInCircle(px, py, rightIcon2Cx, barMidY, iconR) -> iconDark
                    rightCard.contains(px, py - shiftUpPx) -> rightCard.colorAt(px, py - shiftUpPx)
                    rightAv.contains(px, py - shiftUpPx) -> rightAv.colorAt(px, py - shiftUpPx)
                    avRect.contains(px, py) -> avRect.colorAt(px, py)
                    mdRect.contains(px, py) -> mdRect.colorAt(px, py)
                    newAvatar != null && newAvatar.contains(px, py) -> newAvatar.colorAt(px, py)
                    newBubble != null && newBubble.contains(px, py) -> newBubble.colorAt(px, py)
                    extraStickers.any { it.contains(px, py) } ->
                        extraStickers.first { it.contains(px, py) }.colorAt(px, py)
                    solidTrailingBlock && px in trX until (trX + trW) && py in trY until (trY + trH) -> trailingRgb
                    includeTrailingGlyphs && glyphStrokePixel(px, py, trX, trY, trW, trH) -> trailingRgb
                    else -> canvas
                }
            }
        }

        val trailingText = "关于图片的历史说明"
        val baseOcrBlocksNoChrome = listOf(
            OcrLineBlock("尾行客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock(trailingText, intArrayOf(356, 882, 642, 898), confidence = 0.88f),
        )

        // 1. Repro 1080x2376 with no OCR input chrome: detects real input bar (2174 divider + 2198..2304 box/icons),
        // resolves media + trailing gray single row into BASELINE with 0 enqueued, 0 on stationary STEP,
        // and +1 ONLY on scrolled STEP with a complete high-confidence left customer bubble below the trailing row.
        val basePixels = buildRealLayoutPixels()
        val rawBaseObs = LocalScreenOcrCapture.detectHistoryMediaBoundaryObservation(
            blocks = baseOcrBlocksNoChrome,
            widthPx = 1080,
            heightPx = 2376,
            pixelReader = basePixels,
        )
        assertNotNull(rawBaseObs)
        assertEquals(HistoryMediaBoundaryStatus.UNIQUE_COMPLETE, rawBaseObs!!.status)
        assertTrue(rawBaseObs.hasInputBarStructure)
        assertTrue(rawBaseObs.inputBarTopPx in 2170..2178)
        assertFalse(rawBaseObs.hasUnexplainedContentBelowMedia)
        assertTrue(rawBaseObs.hasNeutralBottomWhitespace)
        assertNotNull(rawBaseObs.trailingRow)

        val sampledBase = recognizeSyntheticChatFrame(baseOcrBlocksNoChrome, pixelReader = basePixels)
        val live = WeChatLiveReceptionEngine()
        val baseRes = live.enableFromOcr(
            ocrBlocks = sampledBase,
            input = obs,
            guardDecision = guardDec,
            contactSession = custSess,
            wsOnline = true,
            screenUnlocked = true,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, baseRes.status)
        assertEquals(0, baseRes.newlyQueuedCount)
        assertEquals(0, live.getPendingCount())

        // Repeat same frame -> 0 newly queued
        val repeatRes = live.stepFromOcr(
            ocrBlocks = sampledBase,
            input = obs.copy(nowMs = obs.nowMs + 1_000L),
            guardDecision = guardDec,
            contactSession = custSess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = obs.nowMs + 1_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, repeatRes.status)
        assertEquals(0, repeatRes.newlyQueuedCount)
        assertEquals(0, live.getPendingCount())

        // Scrolled up STEP with complete high-confidence left bubble strictly below trailing row -> +1 queued once
        val stepShift = 220
        val newMsgY = 1970
        val stepOcrBlocks = listOf(
            OcrLineBlock("尾行客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 260, 845, 305), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 470, 560, 505), confidence = 0.96f),
            OcrLineBlock(trailingText, intArrayOf(356, 789, 642, 805), confidence = 0.88f),
            OcrLineBlock("请问这件有L码吗", intArrayOf(175, 835, 540, 868), confidence = 0.96f),
        )
        val stepPixels = buildRealLayoutPixels(
            shiftUpPx = stepShift,
            newBubble = SyntheticRect(171, newMsgY, 460, 100, whiteBox),
            newAvatar = SyntheticRect(32, newMsgY, 109, 109, avatarFill, avatarStripe),
        )
        val sampledStep = recognizeSyntheticChatFrame(stepOcrBlocks, pixelReader = stepPixels)
        val stepRes = live.stepFromOcr(
            ocrBlocks = sampledStep,
            input = obs.copy(nowMs = obs.nowMs + 2_000L),
            guardDecision = guardDec,
            contactSession = custSess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = obs.nowMs + 2_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, stepRes.status)
        assertEquals(1, stepRes.newlyQueuedCount)
        assertEquals(1, live.getPendingCount())
        assertEquals("请问这件有L码吗", live.peekNextPending()?.contentText)

        // Repeat same STEP frame -> deduplicated, 0 newly queued
        val stepRepeat = live.stepFromOcr(
            ocrBlocks = sampledStep,
            input = obs.copy(nowMs = obs.nowMs + 3_000L),
            guardDecision = guardDec,
            contactSession = custSess,
            wsOnline = true,
            screenUnlocked = true,
            nowMs = obs.nowMs + 3_000L,
            explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, stepRepeat.status)
        assertEquals(0, stepRepeat.newlyQueuedCount)
        assertEquals(1, live.getPendingCount())

        // 2. Different aspect-ratio / resolution (720x1600) works cleanly too without hardcoded coordinates
        run {
            val res720Pixels = buildRealLayoutPixels(widthPx = 720, heightPx = 1600)
            val obs720 = recognizeSyntheticChatFrame(baseOcrBlocksNoChrome, widthPx = 720, heightPx = 1600, pixelReader = res720Pixels)
            val eng720 = WeChatLiveReceptionEngine()
            val res720 = eng720.enableFromOcr(
                obs720, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, res720.status)
            assertEquals(0, res720.newlyQueuedCount)
        }

        // 3. All required baseline rejection paths + fixed DEBUG diagnostic codes (empty in release)
        val noTextBlocks = listOf(
            OcrLineBlock("尾行客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
        )
        val lowConfTrailingBlocks = listOf(
            OcrLineBlock("尾行客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock(trailingText, intArrayOf(356, 882, 642, 898), confidence = 0.42f),
        )
        val riskTrailingBlocks = listOf(
            OcrLineBlock("尾行客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock("验证码请勿泄露", intArrayOf(356, 882, 642, 898), confidence = 0.90f),
        )
        val baseRejectCases = listOf(
            Triple("no_ocr_text", noTextBlocks, basePixels) to "LIVE_MEDIA_DIAG reason=TRAILING_NO_TEXT",
            Triple("low_conf_ocr", lowConfTrailingBlocks, basePixels) to "LIVE_MEDIA_DIAG reason=TRAILING_LOW_CONF",
            Triple("risk_keyword", riskTrailingBlocks, basePixels) to "LIVE_MEDIA_DIAG reason=TRAILING_RISK_TEXT",
            Triple(
                "solid_gray_box",
                baseOcrBlocksNoChrome,
                buildRealLayoutPixels(includeTrailingGlyphs = false, solidTrailingBlock = true),
            ) to "LIVE_MEDIA_DIAG reason=TRAILING_MORPHOLOGY",
            Triple(
                "orange_sticker_at_row",
                baseOcrBlocksNoChrome,
                buildRealLayoutPixels(includeTrailingGlyphs = true, trailingRgb = 0xFFE67E22.toInt()),
            ) to "LIVE_MEDIA_DIAG reason=TRAILING_MORPHOLOGY",
            Triple(
                "extra_narrow_sticker_beside",
                baseOcrBlocksNoChrome,
                buildRealLayoutPixels(extraStickers = listOf(SyntheticRect(40, 2096, 36, 60, 0xFFE67E22.toInt()))),
            ) to "LIVE_MEDIA_DIAG reason=TRAILING_MORPHOLOGY",
            Triple(
                "extra_narrow_sticker_below_row",
                baseOcrBlocksNoChrome,
                buildRealLayoutPixels(extraStickers = listOf(SyntheticRect(510, 2142, 36, 28, 0xFFE67E22.toInt()))),
            ) to "LIVE_MEDIA_DIAG reason=UNEXPLAINED_BELOW",
        )
        for ((caseSpec, expectedMediaDiag) in baseRejectCases) {
            val (label, blks, pxReader) = caseSpec
            val sampled = recognizeSyntheticChatFrame(blks, pixelReader = pxReader)
            val e = WeChatLiveReceptionEngine()
            val res = e.enableFromOcr(
                sampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.IDLE, res.status)
            assertEquals(label, 0, res.newlyQueuedCount)
            assertEquals(label, 0, e.getPendingCount())
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertEquals(label, expectedMediaDiag, res.mediaBoundaryRejectDiag)
                assertTrue(Regex("^LIVE_MEDIA_DIAG reason=[A-Z0-9_]+$").matches(res.mediaBoundaryRejectDiag))
                assertFalse(res.mediaBoundaryRejectDiag.contains(trailingText))
                assertFalse(res.mediaBoundaryRejectDiag.contains("尾行客户"))
            }
            assertEquals(
                "",
                e.formatBaselineMediaRejectDiag(
                    WeChatLiveReceptionEngine.BaselineMediaDiagReason.TRAILING_NO_TEXT,
                    debugEnabled = false,
                ),
            )
        }

        // Manager role MUST still reject
        val mgrEng = WeChatLiveReceptionEngine()
        val mgrRes = mgrEng.enableFromOcr(
            sampledBase, obs, mgrGuard, mgrSess,
            wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.IDLE, mgrRes.status)
        assertEquals(0, mgrEng.getPendingCount())

        // 4. STEP negative checks: trailing row disappeared, text changed, moved down, or non-left bubble below -> PAUSED, 0 queued
        val stepRejectScenarios = listOf(
            "trailing_missing" to Pair(
                noTextBlocks,
                buildRealLayoutPixels(includeTrailingGlyphs = false),
            ),
            "trailing_text_changed" to Pair(
                listOf(
                    OcrLineBlock("尾行客户", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                    OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                    OcrLineBlock("被篡改的尾行说明", intArrayOf(356, 882, 642, 898), confidence = 0.88f),
                ),
                basePixels,
            ),
            "trailing_moved_down" to Pair(
                listOf(
                    OcrLineBlock("尾行客户", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                    OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                    OcrLineBlock(trailingText, intArrayOf(356, 892, 642, 908), confidence = 0.88f),
                ),
                buildRealLayoutPixels(trailingShiftY = 24),
            ),
            "right_bubble_below_trailing" to Pair(
                listOf(
                    OcrLineBlock("尾行客户", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 260, 845, 305), confidence = 0.42f),
                    OcrLineBlock("15:10", intArrayOf(440, 470, 560, 505), confidence = 0.96f),
                    OcrLineBlock(trailingText, intArrayOf(356, 789, 642, 805), confidence = 0.88f),
                    OcrLineBlock("客服自己回复右气泡", intArrayOf(540, 835, 900, 868), confidence = 0.96f),
                ),
                buildRealLayoutPixels(
                    shiftUpPx = stepShift,
                    newBubble = SyntheticRect(500, newMsgY, 420, 100, 0xFF95EC69.toInt()),
                    newAvatar = SyntheticRect(939, newMsgY, 109, 109, avatarFill, avatarStripe),
                ),
            ),
            "incomplete_left_bubble_no_avatar" to Pair(
                stepOcrBlocks,
                buildRealLayoutPixels(
                    shiftUpPx = stepShift,
                    newBubble = SyntheticRect(171, newMsgY, 460, 100, whiteBox),
                    newAvatar = null,
                ),
            ),
        )
        for ((label, framePair) in stepRejectScenarios) {
            val e = WeChatLiveReceptionEngine()
            assertEquals(
                label,
                LiveReceptionStatus.ACTIVE,
                e.enableFromOcr(
                    sampledBase, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
            val badSampled = recognizeSyntheticChatFrame(framePair.first, pixelReader = framePair.second)
            val badRes = e.stepFromOcr(
                badSampled, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.PAUSED, badRes.status)
            assertEquals(label, "LIVE_ANCHOR_LOST", badRes.errorCode)
            assertEquals(label, 0, badRes.newlyQueuedCount)
            assertEquals(label, 0, e.getPendingCount())
        }
    }

    @Test
    fun testMeasuredBottomBoundaryUnifiesSamplingClusteringAndUncertaintyForCustomerAndManager() {
        val canvas = 0xFFEEEEEE.toInt()
        val bubbleWhite = 0xFFFFFFFF.toInt()
        val dividerGray = 0xFFDADADA.toInt()
        val toolbarGray = 0xFFF7F7F7.toInt()
        val iconDark = 0xFF333333.toInt()
        val widthPx = 1080
        val heightPx = 2376

        fun isInCircle(px: Int, py: Int, cx: Int, cy: Int, r: Int): Boolean {
            val dx = px - cx
            val dy = py - cy
            return dx * dx + dy * dy <= r * r
        }

        fun buildToolbarPixels(bubbles: List<SyntheticRect>): (Int, Int) -> Int = { px, py ->
            when {
                py in 2174..2175 -> dividerGray
                py in 2176..2196 -> toolbarGray
                py == 2197 -> if (px in 133..837) canvas else toolbarGray
                py in 2198..2303 && px in 133..837 -> bubbleWhite
                py == 2304 -> if (px in 133..837) canvas else toolbarGray
                py in 2198..2309 -> when {
                    isInCircle(px, py, 82, 2251, 36) -> iconDark
                    isInCircle(px, py, 882, 2251, 36) -> iconDark
                    isInCircle(px, py, 990, 2251, 36) -> iconDark
                    else -> toolbarGray
                }
                py >= 2310 -> 0xFF000000.toInt()
                bubbles.any { it.contains(px, py) } -> bubbleWhite
                else -> canvas
            }
        }

        // Convert normalized [x1,y1,x2,y2] to padded bubble rect in px
        fun leftBubbleRect(y1Norm: Int, y2Norm: Int, x2Norm: Int = 520): SyntheticRect {
            val topPx = ((y1Norm - 6) * heightPx) / 1000
            val botPx = ((y2Norm + 6) * heightPx) / 1000
            val leftPx = (138 * widthPx) / 1000
            val rightPx = ((x2Norm + 12) * widthPx) / 1000
            return SyntheticRect(leftPx, topPx, rightPx - leftPx + 1, botPx - topPx + 1, bubbleWhite)
        }

        // 1. Two left lines inside one bubble below 865 (150,870,502,882) & (150,888,440,900) with 915‰ input bar
        run {
            val singleBubble = leftBubbleRect(870, 900, 502)
            val pixels = buildToolbarPixels(listOf(singleBubble))
            val blocks = listOf(
                OcrLineBlock("边界客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("第一行消息内容", intArrayOf(150, 870, 502, 882), confidence = 0.96f),
                OcrLineBlock("第二行续接内容", intArrayOf(150, 888, 440, 900), confidence = 0.96f),
                OcrLineBlock("按住 说话", intArrayOf(220, 922, 720, 958)),
                OcrLineBlock("微信", intArrayOf(60, 976, 150, 994)),
            )
            val sampled = recognizeSyntheticChatFrame(blocks, widthPx, heightPx, pixels)
            assertEquals("ocr_b_1", sampled[1].bubbleId)
            assertEquals("ocr_b_1", sampled[2].bubbleId)
            assertTrue(sampled[1].hasBubbleContainerProof)
            assertTrue(sampled[2].hasBubbleContainerProof)
            assertEquals("", sampled[3].bubbleId)
            assertFalse(sampled[3].hasBubbleContainerProof)
            assertEquals("", sampled[4].bubbleId)
            assertFalse(sampled[4].hasBubbleContainerProof)

            for (managerMode in listOf(false, true)) {
                val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
                    blocks = sampled,
                    requiredTargetName = "边界客户",
                    conservativeManagerMode = managerMode,
                )
                assertTrue("manager=$managerMode err=${parsed.errorCode}", parsed.ok)
                assertFalse("manager=$managerMode", parsed.hasUncertainInboundBoundary)
                assertEquals("manager=$managerMode", 1, parsed.items.size)
                assertEquals("第一行消息内容第二行续接内容", parsed.items[0].text)
            }
        }

        // 2. Two left lines straddling 865 (850..862 and 868..880) inside one bubble -> merged in both modes
        run {
            val straddleBubble = leftBubbleRect(850, 880, 502)
            val pixels = buildToolbarPixels(listOf(straddleBubble))
            val blocks = listOf(
                OcrLineBlock("边界客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("跨线第一句", intArrayOf(150, 850, 502, 862), confidence = 0.96f),
                OcrLineBlock("跨线第二句", intArrayOf(150, 868, 440, 880), confidence = 0.96f),
                OcrLineBlock("发送", intArrayOf(820, 922, 950, 958)),
            )
            val sampled = recognizeSyntheticChatFrame(blocks, widthPx, heightPx, pixels)
            assertTrue(sampled[1].hasBubbleContainerProof)
            assertEquals(sampled[1].bubbleId, sampled[2].bubbleId)
            for (managerMode in listOf(false, true)) {
                val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
                    blocks = sampled,
                    requiredTargetName = "边界客户",
                    conservativeManagerMode = managerMode,
                )
                assertTrue(parsed.ok)
                assertFalse(parsed.hasUncertainInboundBoundary)
                assertEquals(1, parsed.items.size)
                assertEquals("跨线第一句跨线第二句", parsed.items[0].text)
            }
        }

        // 3. Two separate left bubbles below 865 -> two distinct items, no merge, no uncertainInboundBoundary
        run {
            val b1 = leftBubbleRect(866, 878, 502)
            val b2 = leftBubbleRect(892, 904, 440)
            val pixels = buildToolbarPixels(listOf(b1, b2))
            val blocks = listOf(
                OcrLineBlock("边界客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("独立泡一", intArrayOf(150, 866, 502, 878), confidence = 0.96f),
                OcrLineBlock("独立泡二", intArrayOf(150, 892, 440, 904), confidence = 0.96f),
                OcrLineBlock("切换", intArrayOf(40, 924, 110, 955)),
            )
            val sampled = recognizeSyntheticChatFrame(blocks, widthPx, heightPx, pixels)
            assertTrue(sampled[1].hasBubbleContainerProof)
            assertTrue(sampled[2].hasBubbleContainerProof)
            assertNotEquals(sampled[1].bubbleId, sampled[2].bubbleId)
            assertEquals("", sampled[3].bubbleId)
            for (managerMode in listOf(false, true)) {
                val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
                    blocks = sampled,
                    requiredTargetName = "边界客户",
                    conservativeManagerMode = managerMode,
                )
                assertTrue(parsed.ok)
                assertFalse(parsed.hasUncertainInboundBoundary)
                assertEquals(2, parsed.items.size)
                assertEquals("独立泡一", parsed.items[0].text)
                assertEquals("独立泡二", parsed.items[1].text)
            }
        }

        // 4. Two adjacent left lines below 865 WITHOUT container proof (with 915‰ obs) -> unmerged AND uncertainInboundBoundary in both customer & manager
        run {
            val measuredObs = HistoryMediaBoundaryObservation(
                status = HistoryMediaBoundaryStatus.NONE,
                candidateCount = 0,
                frameWidthPx = widthPx,
                frameHeightPx = heightPx,
                avatarBoundsPx = IntArray(0),
                mediaBoundsPx = IntArray(0),
                avatarBoundsNorm = IntArray(0),
                mediaBoundsNorm = IntArray(0),
                hasNeutralBottomWhitespace = false,
                bottomWhitespacePx = 0,
                avatarInnerSamples = IntArray(0),
                mediaInnerSamples = IntArray(0),
                hasInputBarStructure = true,
                inputBarTopPx = 2174,
            )
            val unprovedBlocks = listOf(
                OcrLineBlock("边界客户", intArrayOf(380, 55, 620, 110), historyMediaBoundaryObservation = measuredObs),
                OcrLineBlock("无证明首行", intArrayOf(150, 870, 502, 882), confidence = 0.96f),
                OcrLineBlock("无证明次行", intArrayOf(150, 888, 440, 900), confidence = 0.96f),
                OcrLineBlock("底部导航按钮", intArrayOf(150, 920, 440, 945), confidence = 0.96f),
            )
            for (managerMode in listOf(false, true)) {
                val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
                    blocks = unprovedBlocks,
                    requiredTargetName = "边界客户",
                    conservativeManagerMode = managerMode,
                )
                assertTrue(parsed.ok)
                assertTrue("manager=$managerMode must flag uncertainInboundBoundary", parsed.hasUncertainInboundBoundary)
                assertEquals(2, parsed.items.size) // nav element at 920..945 excluded
                assertEquals("无证明首行", parsed.items[0].text)
                assertEquals("无证明次行", parsed.items[1].text)
            }
            // Also verify LiveReceptionEngine rejects manager conservative mode when unproved lines sit below 865
            val (mgrGuard, mgrSess) = prepareVerifiedOcrSession(
                role = ContactVerificationRole.MANAGER,
                primaryWechatId = "wxid_cs_band_01",
                contactTitle = "边界客户",
                contactWechatId = "wxid_mgr_band_1",
                verificationId = "cv_band_mgr_1",
                subscriptionId = "sub_band_1",
                baseTimeMs = 1_766_900_000_000L,
            )
            val mgrEngine = WeChatLiveReceptionEngine()
            val rej = mgrEngine.enableFromOcr(
                ocrBlocks = unprovedBlocks,
                input = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 901, nowMs = 1_766_900_001_000L),
                guardDecision = mgrGuard,
                contactSession = mgrSess,
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.IDLE, rej.status)
            assertEquals("OCR_BUBBLE_BOUNDARY_UNCERTAIN", rej.errorCode)
            assertEquals(0, mgrEngine.getPendingCount())
        }

        // 5. Unmeasured fallback preserves original 145..865/870 behavior
        run {
            val unmeasuredBlocks = listOf(
                OcrLineBlock("边界客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("越过未测量线", intArrayOf(150, 870, 502, 882), confidence = 0.96f),
                OcrLineBlock("紧邻下线", intArrayOf(150, 888, 440, 900), confidence = 0.96f),
            )
            val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
                blocks = unmeasuredBlocks,
                requiredTargetName = "边界客户",
                conservativeManagerMode = true,
            )
            assertTrue(parsed.ok)
            assertFalse(parsed.hasUncertainInboundBoundary)
            assertTrue(parsed.items.isEmpty())
        }

        // 6. Right-side chat bubble "发送" / "Send" at x>=700, y=600 MUST NOT override 915 input bar or drop y=800..825 customer message
        val (custGuard, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_band_01",
            contactTitle = "边界客户",
            contactWechatId = "wxid_cust_band_1",
            verificationId = "cv_band_cust_1",
            subscriptionId = "sub_band_1",
            baseTimeMs = 1_766_900_000_000L,
        )
        for (selfText in listOf("发送", "Send")) {
            val sendBubblePx = SyntheticRect(
                x = (700 * widthPx) / 1000,
                y = (594 * heightPx) / 1000,
                w = (152 * widthPx) / 1000,
                h = (44 * heightPx) / 1000,
                fillRgb = 0xFF95EC69.toInt(),
            )
            val custBubblePx = leftBubbleRect(800, 825, 520)
            val pixels = buildToolbarPixels(listOf(sendBubblePx, custBubblePx))
            val blocks = listOf(
                OcrLineBlock("边界客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock(selfText, intArrayOf(710, 600, 840, 632), confidence = 0.96f),
                OcrLineBlock("请问今天能发货吗", intArrayOf(150, 800, 520, 825), confidence = 0.96f),
                OcrLineBlock("发送", intArrayOf(820, 922, 950, 958)),
            )
            assertFalse(WeChatChatBackfillVerifier.isChatInputChromeBlockForSampling(blocks[1]))
            assertTrue(WeChatChatBackfillVerifier.isChatInputChromeBlockForSampling(blocks[3]))
            assertEquals(922, WeChatChatBackfillVerifier.findOcrInputTopNormFromBlocks(blocks))
            assertEquals(909, WeChatChatBackfillVerifier.computeCredibleMaxMessageBottomNorm(915, 855))

            val barMeas = LocalScreenOcrCapture.measureBottomInputBarForChat(blocks, widthPx, heightPx, pixels)
            assertNotNull(barMeas)
            assertTrue(barMeas!!.hasInputBarStructure)
            assertEquals(2174, barMeas.credibleInputTopPx)
            assertEquals((2174 * 1000) / 2376, barMeas.credibleInputTopNorm)

            val sampled = recognizeSyntheticChatFrame(blocks, widthPx, heightPx, pixels)
            assertTrue("$selfText bubble must keep proof", sampled[1].hasBubbleContainerProof)
            assertTrue("customer bubble 800..825 must keep proof", sampled[2].hasBubbleContainerProof)
            assertFalse("bottom Send chrome must stay unbubbled", sampled[3].hasBubbleContainerProof)

            val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
                blocks = sampled,
                requiredTargetName = "边界客户",
            )
            assertTrue(parsed.ok)
            assertEquals(2, parsed.items.size)
            assertEquals(WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF, parsed.items[0].side)
            assertEquals(selfText, parsed.items[0].text)
            assertEquals(WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND, parsed.items[1].side)
            assertEquals("请问今天能发货吗", parsed.items[1].text)

            val backfillRes = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                ocrBlocks = sampled,
                targetCustomerName = "边界客户",
                guardDecision = custGuard,
                expectedWechatId = "wxid_cs_band_01",
                verifiedContact = custSess,
            )
            assertTrue(backfillRes.errorCode, backfillRes.ok)
            assertEquals(1, backfillRes.inboundMessages.size)
            assertEquals("请问今天能发货吗", backfillRes.inboundMessages[0].text)

            // Unverified OCR-only "发送"/"Send" at x>=700, y=600 WITHOUT pixel toolbar MUST NOT synthesize an input bar
            val noToolbarPixels: (Int, Int) -> Int = { px, py ->
                if (sendBubblePx.contains(px, py) || custBubblePx.contains(px, py)) {
                    if (sendBubblePx.contains(px, py)) 0xFF95EC69.toInt() else bubbleWhite
                } else {
                    canvas
                }
            }
            val noBarBlocks = blocks.dropLast(1)
            assertNull(WeChatChatBackfillVerifier.findOcrInputTopNormFromBlocks(noBarBlocks))
            val noBarMeas = LocalScreenOcrCapture.measureBottomInputBarForChat(noBarBlocks, widthPx, heightPx, noToolbarPixels)
            assertNotNull(noBarMeas)
            assertFalse(noBarMeas!!.hasInputBarStructure)
            assertNull(noBarMeas.detectedPixelInputBarTopPx)
            assertNull(noBarMeas.ocrInputChromeTopNorm)
            assertNull(noBarMeas.credibleInputTopNorm)
        }

        // 7. Backfill extractVerifiedInbound MUST propagate measuredInputBarTopNorm to final parseVisiblePrivateChat:
        //    850..862 + 868..880 merged message above 915 bar is preserved, while unmeasured lacks proof and stays conservative.
        run {
            val straddleBubble = leftBubbleRect(850, 880, 502)
            val pixels = buildToolbarPixels(listOf(straddleBubble))
            val blocks = listOf(
                OcrLineBlock("边界客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("跨线第一句", intArrayOf(150, 850, 502, 862), confidence = 0.96f),
                OcrLineBlock("跨线第二句", intArrayOf(150, 868, 440, 880), confidence = 0.96f),
                OcrLineBlock("发送", intArrayOf(820, 922, 950, 958)),
            )
            val sampled = recognizeSyntheticChatFrame(blocks, widthPx, heightPx, pixels)
            val custBackfill = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                ocrBlocks = sampled,
                targetCustomerName = "边界客户",
                guardDecision = custGuard,
                expectedWechatId = "wxid_cs_band_01",
                conservativeManagerMode = false,
                verifiedContact = custSess,
            )
            assertTrue(custBackfill.errorCode, custBackfill.ok)
            assertEquals(1, custBackfill.inboundMessages.size)
            assertEquals("跨线第一句跨线第二句", custBackfill.inboundMessages[0].text)

            val (mgrGuard, mgrSess) = prepareVerifiedOcrSession(
                role = ContactVerificationRole.MANAGER,
                primaryWechatId = "wxid_cs_band_01",
                contactTitle = "边界客户",
                contactWechatId = "wxid_mgr_band_1",
                verificationId = "cv_band_mgr_2",
                subscriptionId = "sub_band_1",
                baseTimeMs = 1_766_900_000_000L,
            )
            val mgrBackfill = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                ocrBlocks = sampled,
                targetCustomerName = "边界客户",
                guardDecision = mgrGuard,
                expectedWechatId = "wxid_cs_band_01",
                conservativeManagerMode = true,
                verifiedContact = mgrSess,
            )
            assertTrue(mgrBackfill.errorCode, mgrBackfill.ok)
            assertEquals(1, mgrBackfill.inboundMessages.size)
            assertEquals("跨线第一句跨线第二句", mgrBackfill.inboundMessages[0].text)

            // Without measured 915 bar proof, 850..880 fallback stays conservative (not merged above 870)
            val unmeasuredBlocks = listOf(
                OcrLineBlock("边界客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("跨线第一句", intArrayOf(150, 850, 502, 862), confidence = 0.96f),
                OcrLineBlock("跨线第二句", intArrayOf(150, 868, 440, 880), confidence = 0.96f),
            )
            val custConservative = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                ocrBlocks = unmeasuredBlocks,
                targetCustomerName = "边界客户",
                guardDecision = custGuard,
                expectedWechatId = "wxid_cs_band_01",
                conservativeManagerMode = false,
                verifiedContact = custSess,
            )
            assertTrue(custConservative.ok)
            assertEquals(1, custConservative.inboundMessages.size)
            assertEquals("跨线第一句", custConservative.inboundMessages[0].text)
        }
    }

    private enum class BottomToolbarMode {
        MULTI_SEGMENT_HAIRLINES,
        MULTI_SEGMENT_WITH_BLACK_NAV,
        DIVIDER_AND_BOX_WITH_BLACK_NAV,
        BLACK_NAV_ONLY_NO_INPUT_BAR,
        BLACK_NAV_GESTURE_ONLY_NO_INPUT_BAR,
    }

    @Test
    fun testMultiSegmentHairlineToolbarAndBlackSystemNavBarCoexistence() {
        val (guardDec, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_ms_01",
            contactTitle = "多段客户",
            contactWechatId = "wxid_cust_ms_1",
            verificationId = "cv_ms_1",
            subscriptionId = "sub_ms_1",
            baseTimeMs = 1_766_950_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 951, nowMs = 1_766_950_001_000L)

        val canvas = 0xFFEEEEEE.toInt()
        val toolbarGray = 0xFFF7F7F7.toInt()
        val dividerGray = 0xFFCFCFCF.toInt()
        val whiteBox = 0xFFFFFFFF.toInt()
        val iconDark = 0xFF333333.toInt()
        val avatarFill = 0xFF3A7BD5.toInt()
        val avatarStripe = 0xFF2B5EA8.toInt()
        val mediaFill = 0xFF2D6A4F.toInt()
        val mediaStripe = 0xFF52B788.toInt()
        val textGray = 0xFF888888.toInt()
        val blackNav = 0xFF000000.toInt()

        fun isInCircle(px: Int, py: Int, cx: Int, cy: Int, r: Int): Boolean {
            val dx = px - cx
            val dy = py - cy
            return dx * dx + dy * dy <= r * r
        }

        fun glyphStrokePixel(px: Int, py: Int, bx: Int, by: Int, bw: Int, bh: Int): Boolean {
            if (px !in bx until (bx + bw) || py !in by until (by + bh)) return false
            val lx = px - bx
            val ly = py - by
            val cellW = maxOf(10, bw / 9)
            val colInCell = lx % cellW
            if (colInCell >= cellW - 4) return false
            val rowMod = ly % 6
            return rowMod < 3 || colInCell in 2..4
        }

        fun buildFramePixels(
            mode: BottomToolbarMode,
            widthPx: Int = 1080,
            heightPx: Int = 2376,
            shiftUpPx: Int = 0,
            extraStickers: List<SyntheticRect> = emptyList(),
            newBubble: SyntheticRect? = null,
            newAvatar: SyntheticRect? = null,
        ): (Int, Int) -> Int {
            fun sy(y: Int) = (y * heightPx) / 2376
            fun sx(x: Int) = (x * widthPx) / 1080

            val avRect = SyntheticRect(sx(32), sy(1512) - shiftUpPx, sx(109), sx(109), avatarFill, avatarStripe)
            val mdRect = SyntheticRect(sx(171), sy(1512) - shiftUpPx, sx(300), sy(540), mediaFill, mediaStripe)
            val rightCard = SyntheticRect(sx(520), sy(760) - shiftUpPx, sx(400), sy(260), whiteBox, 0xFFD9E2EC.toInt())
            val rightAv = SyntheticRect(sx(939), sy(760) - shiftUpPx, sx(109), sx(109), 0xFF8C52FF.toInt())

            val trX = sx(384)
            val trW = sx(310)
            val trY = sy(2096) - shiftUpPx
            val trH = maxOf(18, sy(37))

            val divTop = sy(2174)
            val divBot = maxOf(divTop + 1, sy(2176) - 1)
            val topPadBot = sy(2197) - 1
            val hairline1 = sy(2197)
            val boxTop = sy(2198)
            val boxBot = sy(2303)
            val hairline2 = sy(2304)
            val botPadTop = sy(2305)
            val navTop = sy(2310)
            val boxLeft = sx(133)
            val boxRight = sx(837)
            val barMidY = (boxTop + boxBot) / 2
            val iconR = maxOf(12, sx(36))

            return { px, py ->
                val inBottomToolbar = when (mode) {
                    BottomToolbarMode.MULTI_SEGMENT_HAIRLINES -> when {
                        py in divTop..divBot -> dividerGray
                        py in (divBot + 1)..topPadBot -> toolbarGray
                        py == hairline1 -> if (px in boxLeft..boxRight) canvas else toolbarGray
                        py in boxTop..boxBot -> when {
                            px in boxLeft..boxRight -> whiteBox
                            isInCircle(px, py, sx(66), barMidY, iconR) -> iconDark
                            isInCircle(px, py, sx(902), barMidY, iconR) -> iconDark
                            isInCircle(px, py, sx(1010), barMidY, iconR) -> iconDark
                            else -> toolbarGray
                        }
                        py == hairline2 -> if (px in boxLeft..boxRight) canvas else toolbarGray
                        py >= botPadTop -> toolbarGray
                        else -> null
                    }
                    BottomToolbarMode.MULTI_SEGMENT_WITH_BLACK_NAV -> when {
                        py >= navTop -> blackNav
                        py in divTop..divBot -> dividerGray
                        py in (divBot + 1)..topPadBot -> toolbarGray
                        py == hairline1 -> if (px in boxLeft..boxRight) canvas else toolbarGray
                        py in boxTop..boxBot -> when {
                            px in boxLeft..boxRight -> whiteBox
                            isInCircle(px, py, sx(66), barMidY, iconR) -> iconDark
                            isInCircle(px, py, sx(902), barMidY, iconR) -> iconDark
                            isInCircle(px, py, sx(1010), barMidY, iconR) -> iconDark
                            else -> toolbarGray
                        }
                        py == hairline2 -> if (px in boxLeft..boxRight) canvas else toolbarGray
                        py in botPadTop until navTop -> toolbarGray
                        else -> null
                    }
                    BottomToolbarMode.DIVIDER_AND_BOX_WITH_BLACK_NAV -> when {
                        py >= navTop -> blackNav
                        py in divTop..divBot -> dividerGray
                        py in boxTop..boxBot -> when {
                            px in boxLeft..boxRight -> whiteBox
                            isInCircle(px, py, sx(66), barMidY, iconR) -> iconDark
                            isInCircle(px, py, sx(902), barMidY, iconR) -> iconDark
                            isInCircle(px, py, sx(1010), barMidY, iconR) -> iconDark
                            else -> null
                        }
                        else -> null
                    }
                    BottomToolbarMode.BLACK_NAV_ONLY_NO_INPUT_BAR -> if (py >= navTop) blackNav else null
                    BottomToolbarMode.BLACK_NAV_GESTURE_ONLY_NO_INPUT_BAR -> when {
                        py in (navTop + (heightPx - navTop) / 2 - 4)..(navTop + (heightPx - navTop) / 2 + 4) &&
                            px in sx(360)..sx(720) -> whiteBox
                        py >= navTop -> blackNav
                        else -> null
                    }
                }
                inBottomToolbar ?: when {
                    rightCard.contains(px, py) -> rightCard.colorAt(px, py)
                    rightAv.contains(px, py) -> rightAv.colorAt(px, py)
                    avRect.contains(px, py) -> avRect.colorAt(px, py)
                    mdRect.contains(px, py) -> mdRect.colorAt(px, py)
                    newAvatar != null && newAvatar.contains(px, py) -> newAvatar.colorAt(px, py)
                    newBubble != null && newBubble.contains(px, py) -> newBubble.colorAt(px, py)
                    extraStickers.any { it.contains(px, py) } ->
                        extraStickers.first { it.contains(px, py) }.colorAt(px, py)
                    glyphStrokePixel(px, py, trX, trY, trW, trH) -> textGray
                    else -> canvas
                }
            }
        }

        val trailingText = "关于多段工具栏的说明"
        val baseOcrBlocks = listOf(
            OcrLineBlock("多段客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock(trailingText, intArrayOf(356, 882, 642, 898), confidence = 0.88f),
        )

        // 1. Both 1px-hairline multi-segment toolbar AND both black-nav coexistences MUST detect 2174 (not 2305, not 2310)
        for (mode in listOf(
            BottomToolbarMode.MULTI_SEGMENT_HAIRLINES,
            BottomToolbarMode.MULTI_SEGMENT_WITH_BLACK_NAV,
            BottomToolbarMode.DIVIDER_AND_BOX_WITH_BLACK_NAV,
        )) {
            val rawObs = LocalScreenOcrCapture.detectHistoryMediaBoundaryObservation(
                blocks = baseOcrBlocks,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildFramePixels(mode),
            )
            assertNotNull(mode.name, rawObs)
            assertTrue(mode.name, rawObs!!.hasInputBarStructure)
            assertTrue("${mode.name} inputBarTopPx=${rawObs.inputBarTopPx}", rawObs.inputBarTopPx in 2173..2175)
            assertFalse(mode.name, rawObs.hasUnexplainedContentBelowMedia)
            assertTrue(mode.name, rawObs.hasNeutralBottomWhitespace)
            assertEquals(mode.name, HistoryMediaBoundaryStatus.UNIQUE_COMPLETE, rawObs.status)
            assertNotNull(mode.name, rawObs.trailingRow)

            // Full BASELINE -> stationary STEP -> appended left message STEP
            val sampledBase = recognizeSyntheticChatFrame(baseOcrBlocks, pixelReader = buildFramePixels(mode))
            val engine = WeChatLiveReceptionEngine()
            val baseRes = engine.enableFromOcr(
                sampledBase, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(mode.name, LiveReceptionStatus.ACTIVE, baseRes.status)
            assertEquals(mode.name, 0, baseRes.newlyQueuedCount)

            val repeatRes = engine.stepFromOcr(
                sampledBase, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(mode.name, LiveReceptionStatus.ACTIVE, repeatRes.status)
            assertEquals(mode.name, 0, repeatRes.newlyQueuedCount)

            val stepShift = 220
            val newMsgY = 1995
            val stepOcrBlocks = listOf(
                OcrLineBlock("多段客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 260, 845, 305), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 470, 560, 505), confidence = 0.96f),
                OcrLineBlock(trailingText, intArrayOf(356, 789, 642, 805), confidence = 0.88f),
                OcrLineBlock("客户新增确认收到", intArrayOf(175, 846, 545, 875), confidence = 0.95f),
            )
            val stepPixels = buildFramePixels(
                mode = mode,
                shiftUpPx = stepShift,
                newBubble = SyntheticRect(171, newMsgY, 460, 100, whiteBox),
                newAvatar = SyntheticRect(32, newMsgY, 109, 109, avatarFill, avatarStripe),
            )
            val sampledStep = recognizeSyntheticChatFrame(stepOcrBlocks, pixelReader = stepPixels)
            val appendRes = engine.stepFromOcr(
                sampledStep, obs.copy(nowMs = obs.nowMs + 2_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(mode.name, LiveReceptionStatus.ACTIVE, appendRes.status)
            assertEquals(mode.name, 1, appendRes.newlyQueuedCount)
            assertEquals(mode.name, 1, engine.getPendingCount())
            assertEquals("客户新增确认收到", engine.peekNextPending()?.contentText)
        }

        // 2. Scaled aspect ratio (720x1600) preserves proportional hairline multi-segment detection
        run {
            val scaledObs = LocalScreenOcrCapture.detectHistoryMediaBoundaryObservation(
                blocks = baseOcrBlocks,
                widthPx = 720,
                heightPx = 1600,
                pixelReader = buildFramePixels(
                    mode = BottomToolbarMode.MULTI_SEGMENT_WITH_BLACK_NAV,
                    widthPx = 720,
                    heightPx = 1600,
                ),
            )
            assertNotNull(scaledObs)
            assertTrue(scaledObs!!.hasInputBarStructure)
            val expectedTop = (2174 * 1600) / 2376
            assertTrue("scaled inputBarTopPx=${scaledObs.inputBarTopPx} expected~$expectedTop", scaledObs.inputBarTopPx in (expectedTop - 2)..(expectedTop + 2))
            assertFalse(scaledObs.hasUnexplainedContentBelowMedia)
        }

        // 3. No input bar + standalone black system nav bar (plain or gesture bar) MUST NOT recognize nav bar as input bar
        for (noBarMode in listOf(
            BottomToolbarMode.BLACK_NAV_ONLY_NO_INPUT_BAR,
            BottomToolbarMode.BLACK_NAV_GESTURE_ONLY_NO_INPUT_BAR,
        )) {
            val noBarObs = LocalScreenOcrCapture.detectHistoryMediaBoundaryObservation(
                blocks = baseOcrBlocks,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildFramePixels(noBarMode),
            )
            assertNotNull(noBarMode.name, noBarObs)
            assertFalse("${noBarMode.name} must not mistake system nav bar as input bar", noBarObs!!.hasInputBarStructure)
            assertEquals(noBarMode.name, 0, noBarObs.inputBarTopPx)

            val sampledNoBar = recognizeSyntheticChatFrame(baseOcrBlocks, pixelReader = buildFramePixels(noBarMode))
            val noBarEng = WeChatLiveReceptionEngine()
            val noBarRes = noBarEng.enableFromOcr(
                sampledNoBar, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(noBarMode.name, LiveReceptionStatus.IDLE, noBarRes.status)
            assertEquals(noBarMode.name, 0, noBarEng.getPendingCount())
        }

        // 4. Negative control: separated wide card above 2174 across a 4px clean canvas gap MUST NOT merge into input bar
        run {
            val separatedCard = SyntheticRect(133, 2138, 704, 32, whiteBox)
            val gapPixels = buildFramePixels(
                mode = BottomToolbarMode.MULTI_SEGMENT_HAIRLINES,
                extraStickers = listOf(separatedCard),
            )
            val gapObs = LocalScreenOcrCapture.detectHistoryMediaBoundaryObservation(
                blocks = baseOcrBlocks,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = gapPixels,
            )
            assertNotNull(gapObs)
            assertTrue(gapObs!!.hasInputBarStructure)
            assertTrue("separated card must not pull inputBarTopPx up to 2138: ${gapObs.inputBarTopPx}", gapObs.inputBarTopPx in 2173..2175)
            assertTrue(gapObs.hasUnexplainedContentBelowMedia)
        }
    }

    @Test
    fun testTrailingImageHintWithGrayPrefixAndLinkBlueSuffixDualVerificationAndNegativeGuards() {
        val (guardDec, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_link_01",
            contactTitle = "图片提示客户",
            contactWechatId = "wxid_cust_link_1",
            verificationId = "cv_link_1",
            subscriptionId = "sub_link_1",
            baseTimeMs = 1_767_000_000_000L,
        )
        val (mgrGuard, mgrSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.MANAGER,
            primaryWechatId = "wxid_cs_link_01",
            contactTitle = "图片提示客户",
            contactWechatId = "wxid_mgr_link_1",
            verificationId = "cv_link_mgr_1",
            subscriptionId = "sub_link_1",
            baseTimeMs = 1_767_000_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 981, nowMs = 1_767_000_001_000L)

        val canvas = 0xFFEEEEEE.toInt()
        val toolbarGray = 0xFFF7F7F7.toInt()
        val dividerGray = 0xFFCFCFCF.toInt()
        val whiteBox = 0xFFFFFFFF.toInt()
        val iconDark = 0xFF333333.toInt()
        val avatarFill = 0xFF3A7BD5.toInt()
        val avatarStripe = 0xFF2B5EA8.toInt()
        val mediaFill = 0xFF2D6A4F.toInt()
        val mediaStripe = 0xFF52B788.toInt()
        val neutralGray = 0xFF888888.toInt()
        val wechatLinkBlue = 0xFF576B95.toInt()
        val wechatLinkAa = 0xFF9EB0CE.toInt()
        val vividBlue = 0xFF007AFF.toInt()
        val vividGreen = 0xFF07C160.toInt()

        fun isInCircle(px: Int, py: Int, cx: Int, cy: Int, r: Int): Boolean {
            val dx = px - cx
            val dy = py - cy
            return dx * dx + dy * dy <= r * r
        }

        // 8-char horizontal glyph pattern: returns (isGlyphPixel, charIndex 0..7, isEdgeAaPixel)
        fun glyphStrokeInfo(px: Int, py: Int, bx: Int, by: Int, bw: Int, bh: Int): Triple<Boolean, Int, Boolean> {
            if (px !in bx until (bx + bw) || py !in by until (by + bh)) return Triple(false, -1, false)
            val lx = px - bx
            val ly = py - by
            val cellW = bw / 8
            val charIdx = (lx / cellW).coerceIn(0, 7)
            val colInCell = lx % cellW
            if (colInCell >= cellW - 5) return Triple(false, charIdx, false)
            val rowMod = ly % 6
            val core = rowMod in 0..1 || colInCell in 2..4
            val edgeAa = rowMod == 2 || colInCell == 5
            return Triple(core || edgeAa, charIdx, edgeAa && !core)
        }

        fun buildLinkTrailingPixels(
            widthPx: Int = 1080,
            heightPx: Int = 2376,
            shiftUpPx: Int = 0,
            solidRow: Boolean = false,
            trailingBubbleBg: Boolean = false,
            extraStickers: List<SyntheticRect> = emptyList(),
            newBubble: SyntheticRect? = null,
            newAvatar: SyntheticRect? = null,
            charColorResolver: (charIdx: Int, isAa: Boolean) -> Int = { charIdx, isAa ->
                if (charIdx < 3) neutralGray else if (isAa) wechatLinkAa else wechatLinkBlue
            },
        ): (Int, Int) -> Int {
            fun sy(y: Int) = (y * heightPx) / 2376
            fun sx(x: Int) = (x * widthPx) / 1080

            val avRect = SyntheticRect(sx(32), sy(1512) - shiftUpPx, sx(109), sx(109), avatarFill, avatarStripe)
            val mdRect = SyntheticRect(sx(171), sy(1512) - shiftUpPx, sx(300), sy(540), mediaFill, mediaStripe)
            val rightCard = SyntheticRect(sx(520), sy(760) - shiftUpPx, sx(400), sy(260), whiteBox, 0xFFD9E2EC.toInt())
            val rightAv = SyntheticRect(sx(939), sy(760) - shiftUpPx, sx(109), sx(109), 0xFF8C52FF.toInt())

            val trX = sx(385)
            val trW = sx(309) // [385..693]
            val trY = sy(2096) - shiftUpPx
            val trH = maxOf(18, sy(37))

            val divTop = sy(2174)
            val divBot = maxOf(divTop + 1, sy(2176) - 1)
            val boxTop = sy(2198)
            val boxBot = sy(2303)
            val boxLeft = sx(133)
            val boxRight = sx(837)
            val barMidY = (boxTop + boxBot) / 2
            val iconR = maxOf(12, sx(36))

            return { px, py ->
                val hitInfo = glyphStrokeInfo(px, py, trX, trY, trW, trH)
                when {
                    py in divTop..divBot -> dividerGray
                    py in (divBot + 1)..(boxTop - 2) -> toolbarGray
                    py == boxTop - 1 || py == boxBot + 1 -> if (px in boxLeft..boxRight) canvas else toolbarGray
                    py in boxTop..boxBot -> when {
                        px in boxLeft..boxRight -> whiteBox
                        isInCircle(px, py, sx(66), barMidY, iconR) -> iconDark
                        isInCircle(px, py, sx(902), barMidY, iconR) -> iconDark
                        isInCircle(px, py, sx(1010), barMidY, iconR) -> iconDark
                        else -> toolbarGray
                    }
                    py > boxBot + 1 -> toolbarGray
                    rightCard.contains(px, py) -> rightCard.colorAt(px, py)
                    rightAv.contains(px, py) -> rightAv.colorAt(px, py)
                    avRect.contains(px, py) -> avRect.colorAt(px, py)
                    mdRect.contains(px, py) -> mdRect.colorAt(px, py)
                    newAvatar != null && newAvatar.contains(px, py) -> newAvatar.colorAt(px, py)
                    newBubble != null && newBubble.contains(px, py) -> newBubble.colorAt(px, py)
                    extraStickers.any { it.contains(px, py) } ->
                        extraStickers.first { it.contains(px, py) }.colorAt(px, py)
                    solidRow && px in trX until (trX + trW) && py in trY until (trY + trH) -> {
                        val charIdx = (((px - trX) * 8) / trW).coerceIn(0, 7)
                        charColorResolver(charIdx, false)
                    }
                    hitInfo.first -> charColorResolver(hitInfo.second, hitInfo.third)
                    trailingBubbleBg && px in (trX - 18)..(trX + trW + 18) && py in (trY - 12)..(trY + trH + 12) -> whiteBox
                    else -> canvas
                }
            }
        }

        val hintText = "查看图片操作提示" // 8 chars: 3 neutral gray + 5 WeChat link blue-gray (#576b95)
        val baseBlocks = listOf(
            OcrLineBlock("图片提示客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock(hintText, intArrayOf(356, 882, 642, 898), confidence = 0.92f),
        )

        // 1. Positive (1080x2376): gray prefix + #576b95 blue-gray suffix + image-hint OCR -> accepted into BASELINE (0 queued),
        // repeat STEP (0 queued), shifted STEP with 1 left bubble below -> +1 queued once (trailing hint NOT enqueued!)
        run {
            val basePixels = buildLinkTrailingPixels()
            val rawObs = LocalScreenOcrCapture.detectHistoryMediaBoundaryObservation(
                blocks = baseBlocks,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = basePixels,
            )
            assertNotNull(rawObs)
            assertEquals(HistoryMediaBoundaryStatus.UNIQUE_COMPLETE, rawObs!!.status)
            assertFalse(rawObs.rejectReasonCode, rawObs.hasUnexplainedContentBelowMedia)
            assertTrue(rawObs.hasNeutralBottomWhitespace)
            assertNotNull(rawObs.trailingRow)

            val sampledBase = recognizeSyntheticChatFrame(baseBlocks, pixelReader = basePixels)
            val eng = WeChatLiveReceptionEngine()
            val baseRes = eng.enableFromOcr(
                sampledBase, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, baseRes.status)
            assertEquals(0, baseRes.newlyQueuedCount)
            assertEquals(0, eng.getPendingCount())

            val repeatRes = eng.stepFromOcr(
                sampledBase, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, repeatRes.status)
            assertEquals(0, repeatRes.newlyQueuedCount)
            assertEquals(0, eng.getPendingCount())

            val stepShift = 220
            val newMsgY = 1970
            val stepBlocks = listOf(
                OcrLineBlock("图片提示客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 260, 845, 305), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 470, 560, 505), confidence = 0.96f),
                OcrLineBlock(hintText, intArrayOf(356, 789, 642, 805), confidence = 0.92f),
                OcrLineBlock("好的已查看这张图", intArrayOf(175, 835, 540, 868), confidence = 0.96f),
            )
            val stepPixels = buildLinkTrailingPixels(
                shiftUpPx = stepShift,
                newBubble = SyntheticRect(171, newMsgY, 460, 100, whiteBox),
                newAvatar = SyntheticRect(32, newMsgY, 109, 109, avatarFill, avatarStripe),
            )
            val sampledStep = recognizeSyntheticChatFrame(stepBlocks, pixelReader = stepPixels)
            val stepRes = eng.stepFromOcr(
                sampledStep, obs.copy(nowMs = obs.nowMs + 2_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, stepRes.status)
            assertEquals(1, stepRes.newlyQueuedCount)
            assertEquals(1, eng.getPendingCount())
            assertEquals("好的已查看这张图", eng.peekNextPending()?.contentText)
            assertFalse(eng.peekNextPending()?.contentText == hintText)

            // Manager role isolation: MUST still reject even when image hint is valid
            val mgrEng = WeChatLiveReceptionEngine()
            val mgrRes = mgrEng.enableFromOcr(
                sampledBase, obs, mgrGuard, mgrSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.IDLE, mgrRes.status)
            assertEquals(0, mgrEng.getPendingCount())
        }

        // 2. Positive scaled resolution (720x1600) & alternative WeChat expired-image hint wording
        run {
            val scaledBlocks = listOf(
                OcrLineBlock("图片提示客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                OcrLineBlock("当前图片已过期 查看", intArrayOf(356, 882, 642, 898), confidence = 0.91f),
            )
            val scaledPixels = buildLinkTrailingPixels(widthPx = 720, heightPx = 1600)
            val scaledObs = LocalScreenOcrCapture.detectHistoryMediaBoundaryObservation(
                blocks = scaledBlocks,
                widthPx = 720,
                heightPx = 1600,
                pixelReader = scaledPixels,
            )
            assertNotNull(scaledObs)
            assertEquals(HistoryMediaBoundaryStatus.UNIQUE_COMPLETE, scaledObs!!.status)
            assertFalse(scaledObs.hasUnexplainedContentBelowMedia)
            assertNotNull(scaledObs.trailingRow)
        }

        // 3. Negative pixel & morphology cases: all-blue, reversed, alternating gray/blue/gray, vivid blue, vivid green,
        // solid block, bubble behind row, and narrow sticker
        val negativePixelCases = listOf(
            "all_blue_link" to buildLinkTrailingPixels { _, isAa -> if (isAa) wechatLinkAa else wechatLinkBlue },
            "reversed_blue_then_gray" to buildLinkTrailingPixels { charIdx, isAa ->
                if (charIdx < 5) (if (isAa) wechatLinkAa else wechatLinkBlue) else neutralGray
            },
            "alternating_gray_blue_gray" to buildLinkTrailingPixels { charIdx, isAa ->
                if (charIdx in 2..4) (if (isAa) wechatLinkAa else wechatLinkBlue) else neutralGray
            },
            "vivid_blue_suffix" to buildLinkTrailingPixels { charIdx, _ ->
                if (charIdx < 3) neutralGray else vividBlue
            },
            "vivid_green_suffix" to buildLinkTrailingPixels { charIdx, _ ->
                if (charIdx < 3) neutralGray else vividGreen
            },
            "solid_badge" to buildLinkTrailingPixels(solidRow = true),
            "trailing_has_bubble_bg" to buildLinkTrailingPixels(trailingBubbleBg = true),
            "extra_sticker_beside" to buildLinkTrailingPixels(
                extraStickers = listOf(SyntheticRect(72, 2096, 54, 54, vividGreen)),
            ),
        )
        for ((label, badPixels) in negativePixelCases) {
            val badSampled = recognizeSyntheticChatFrame(baseBlocks, pixelReader = badPixels)
            val badObs = badSampled.firstNotNullOfOrNull { it.historyMediaBoundaryObservation }
            assertNotNull(label, badObs)
            assertTrue(label, badObs!!.hasUnexplainedContentBelowMedia)
            assertNull(label, badObs.trailingRow)

            val e = WeChatLiveReceptionEngine()
            val res = e.enableFromOcr(
                badSampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.IDLE, res.status)
            assertEquals(label, 0, res.newlyQueuedCount)
            assertEquals(label, 0, e.getPendingCount())
        }

        // 4. Negative OCR cases on valid dual-tone pixels: non-image text, risk text, low confidence, multi-line split, truncated (缺字)
        val validPixels = buildLinkTrailingPixels()
        val negativeOcrCases = listOf(
            "non_image_mixed_text" to listOf(
                OcrLineBlock("图片提示客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                OcrLineBlock("普通混色提示文本", intArrayOf(356, 882, 642, 898), confidence = 0.92f),
            ),
            "risk_word_in_image_hint" to listOf(
                OcrLineBlock("图片提示客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                OcrLineBlock("查看图片验证码", intArrayOf(356, 882, 642, 898), confidence = 0.95f),
            ),
            "low_conf_image_hint" to listOf(
                OcrLineBlock("图片提示客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                OcrLineBlock(hintText, intArrayOf(356, 882, 642, 898), confidence = 0.45f),
            ),
            "multiline_split_image_hint" to listOf(
                OcrLineBlock("图片提示客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                OcrLineBlock("查看图片", intArrayOf(356, 882, 470, 898), confidence = 0.92f),
                OcrLineBlock("操作提示", intArrayOf(475, 882, 642, 898), confidence = 0.92f),
            ),
            "truncated_missing_chars_suffix_only" to listOf(
                OcrLineBlock("图片提示客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                OcrLineBlock("图片操作提示", intArrayOf(465, 882, 642, 898), confidence = 0.92f),
            ),
            "bare_word_image_only" to listOf(
                OcrLineBlock("图片提示客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                OcrLineBlock("图片", intArrayOf(356, 882, 642, 898), confidence = 0.95f),
            ),
            "bare_word_add_only" to listOf(
                OcrLineBlock("图片提示客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                OcrLineBlock("添加", intArrayOf(356, 882, 642, 898), confidence = 0.95f),
            ),
            "loose_add_sentence" to listOf(
                OcrLineBlock("图片提示客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                OcrLineBlock("把图片发我再添加", intArrayOf(356, 882, 642, 898), confidence = 0.95f),
            ),
        )
        for ((label, badOcrBlocks) in negativeOcrCases) {
            val badSampled = recognizeSyntheticChatFrame(badOcrBlocks, pixelReader = validPixels)
            val badObs = badSampled.firstNotNullOfOrNull { it.historyMediaBoundaryObservation }
            assertNotNull(label, badObs)
            assertTrue(label, badObs!!.hasUnexplainedContentBelowMedia)
            assertNull(label, badObs.trailingRow)

            val e = WeChatLiveReceptionEngine()
            val res = e.enableFromOcr(
                badSampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.IDLE, res.status)
            assertEquals(label, 0, res.newlyQueuedCount)
            assertEquals(label, 0, e.getPendingCount())
        }

        // 5. Strict 8-char WeChat image add hints across 3 resolutions + exact solid #576b95 suffix block rejection
        val acceptedAddHints = listOf("将图片添加到相册", "把图片添加至收藏", "将图片添加为表情", "将图片 添加到相册")
        for (okText in acceptedAddHints) {
            assertTrue(okText, WeChatChatBackfillVerifier.isTrailingImageHintTextForMediaBoundary(okText))
        }
        val rejectedAddHints = listOf(
            "图片",
            "添加",
            "图片添加",
            "添加图片",
            "添加到相册",
            "把图片发我再添加",
            "我的图片可以添加至",
            "请把图片添加到相册",
            "将图片添加到订单",
            "把图片添加至群聊",
            "将图片添加为密码",
            "把图片添加给朋友",
            "把图片添加到相?",
        )
        for (badText in rejectedAddHints) {
            assertFalse(badText, WeChatChatBackfillVerifier.isTrailingImageHintTextForMediaBoundary(badText))
        }

        val addHintResolutions = listOf(
            Triple(720, 1600, "将图片添加到相册"),
            Triple(1080, 2376, "将图片添加到相册"),
            Triple(1440, 3200, "把图片添加至收藏"),
        )
        for ((wPx, hPx, addHintText) in addHintResolutions) {
            val resBlocks = listOf(
                OcrLineBlock("图片提示客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                OcrLineBlock(addHintText, intArrayOf(355, 882, 642, 898), confidence = 0.94f),
            )
            val resPixels = buildLinkTrailingPixels(widthPx = wPx, heightPx = hPx)
            val resObs = LocalScreenOcrCapture.detectHistoryMediaBoundaryObservation(
                blocks = resBlocks,
                widthPx = wPx,
                heightPx = hPx,
                pixelReader = resPixels,
            )
            assertNotNull("${wPx}x${hPx}", resObs)
            assertEquals("${wPx}x${hPx}", HistoryMediaBoundaryStatus.UNIQUE_COMPLETE, resObs!!.status)
            assertFalse("${wPx}x${hPx} ${resObs.rejectReasonCode}", resObs.hasUnexplainedContentBelowMedia)
            assertNotNull("${wPx}x${hPx}", resObs.trailingRow)

            val sampled = recognizeSyntheticChatFrame(resBlocks, pixelReader = resPixels, widthPx = wPx, heightPx = hPx)
            val e = WeChatLiveReceptionEngine()
            val enRes = e.enableFromOcr(
                sampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals("${wPx}x${hPx}", LiveReceptionStatus.ACTIVE, enRes.status)
            assertEquals("${wPx}x${hPx}", 0, enRes.newlyQueuedCount)
            assertEquals("${wPx}x${hPx}", 0, e.getPendingCount())

            val repRes = e.stepFromOcr(
                sampled, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals("${wPx}x${hPx}", LiveReceptionStatus.ACTIVE, repRes.status)
            assertEquals("${wPx}x${hPx}", 0, repRes.newlyQueuedCount)
        }

        // Exact 1080x2376 glyph geometry x384..693 y2096..2132 (gray prefix 384..503, #576b95 suffix from x504):
        // Normal glyphs PASS, while overlaying solid #576b95 rect x510..690 y2099..2131 MUST BE REJECTED!
        run {
            val baseGlyphPixels = buildLinkTrailingPixels(widthPx = 1080, heightPx = 2376)
            fun buildMeasuredGlyphPixels(withSolidSuffixBlock: Boolean): (Int, Int) -> Int {
                return { px, py ->
                    when {
                        py in 2096..2132 && px in 384..693 -> {
                            val inSolid = withSolidSuffixBlock && px in 510..690 && py in 2099..2131
                            if (inSolid) {
                                wechatLinkBlue
                            } else {
                                val hit = glyphStrokeInfo(px, py, 384, 2096, 310, 37)
                                if (hit.first) {
                                    if (px < 504) neutralGray else if (hit.third) wechatLinkAa else wechatLinkBlue
                                } else {
                                    canvas
                                }
                            }
                        }
                        else -> baseGlyphPixels(px, py)
                    }
                }
            }
            val measuredBlocks = listOf(
                OcrLineBlock("图片提示客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                OcrLineBlock("将图片添加到相册", intArrayOf(355, 882, 642, 898), confidence = 0.95f),
            )
            val normalObs = LocalScreenOcrCapture.detectHistoryMediaBoundaryObservation(
                blocks = measuredBlocks,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildMeasuredGlyphPixels(withSolidSuffixBlock = false),
            )
            assertNotNull(normalObs)
            assertEquals(HistoryMediaBoundaryStatus.UNIQUE_COMPLETE, normalObs!!.status)
            assertFalse(normalObs.hasUnexplainedContentBelowMedia)
            assertNotNull(normalObs.trailingRow)

            val solidSuffixPixels = buildMeasuredGlyphPixels(withSolidSuffixBlock = true)
            val solidSuffixObs = LocalScreenOcrCapture.detectHistoryMediaBoundaryObservation(
                blocks = measuredBlocks,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = solidSuffixPixels,
            )
            assertNotNull(solidSuffixObs)
            assertTrue(solidSuffixObs!!.hasUnexplainedContentBelowMedia)
            assertNull(solidSuffixObs.trailingRow)
            assertEquals("TRAILING_MORPHOLOGY", solidSuffixObs.rejectReasonCode)

            val solidSampled = recognizeSyntheticChatFrame(measuredBlocks, pixelReader = solidSuffixPixels)
            val solidEng = WeChatLiveReceptionEngine()
            val solidRes = solidEng.enableFromOcr(
                solidSampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.IDLE, solidRes.status)
            assertEquals(0, solidRes.newlyQueuedCount)
            assertEquals(0, solidEng.getPendingCount())
        }
    }

    @Test
    fun testLiveBaselineMediaProbeEnumsForAllRejectAndDeliveryPaths() {
        val (guardDec, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_probe_01",
            contactTitle = "诊断客户",
            contactWechatId = "wxid_cust_probe_1",
            verificationId = "cv_probe_1",
            subscriptionId = "sub_probe_1",
            baseTimeMs = 1_766_990_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 991, nowMs = 1_766_990_001_000L)
        val canvas = 0xFFEDEDED.toInt()
        val inputRgb = 0xFFF7F7F7.toInt()
        val black = 0xFF000000.toInt()
        val avatarFill = 0xFF3A7BD5.toInt()
        val avatarStripe = 0xFF2B5EA8.toInt()
        val mediaFill = 0xFF2D6A4F.toInt()
        val mediaStripe = 0xFF52B788.toInt()

        fun buildBasePixels(
            sideDarkPx: Int = 0,
            topDarkPx: Int = 0,
            botDarkPx: Int = 0,
            inputTopPx: Int = 2180,
            mediaTopPx: Int = 1511,
            mediaBotPx: Int = 2050,
            extraTopMedia: Boolean = false,
            dirtyRight: Boolean = false,
            hideAvatar: Boolean = false,
            unstableMargins: Boolean = false,
        ): (Int, Int) -> Int = { px, py ->
            when {
                topDarkPx > 0 && py < topDarkPx -> black
                botDarkPx > 0 && py >= 2376 - botDarkPx -> black
                sideDarkPx > 0 && (px < sideDarkPx || px >= 1080 - sideDarkPx) -> black
                unstableMargins && (px < 18 || px >= 1062) -> if ((py / 12) % 2 == 0) 0xFF1F7A8C.toInt() else 0xFFE67E22.toInt()
                py >= inputTopPx -> inputRgb
                !hideAvatar && px in 31..139 && py in mediaTopPx until (mediaTopPx + 109) ->
                    if ((px + py) % 6 < 3) avatarFill else avatarStripe
                px in 170..469 && py in mediaTopPx..mediaBotPx ->
                    if ((px - 170) % 24 < 12) mediaFill else mediaStripe
                extraTopMedia && px in 31..139 && py in 920 until 1029 ->
                    if ((px + py) % 6 < 3) avatarFill else avatarStripe
                extraTopMedia && px in 170..469 && py in 920..1440 ->
                    if ((px - 170) % 24 < 12) mediaFill else mediaStripe
                dirtyRight && px in 700..900 && py in mediaTopPx..mediaBotPx -> 0xFFE67E22.toInt()
                else -> canvas
            }
        }

        val baseBlocks = listOf(
            OcrLineBlock("诊断客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock("按住 说话", intArrayOf(220, 930, 720, 970)),
        )

        fun runBaseline(
            blocks: List<OcrLineBlock>,
            pixels: (Int, Int) -> Int,
            skipAttach: Boolean = false,
            widthPx: Int = 1080,
            heightPx: Int = 2376,
        ): LiveReceptionStepResult {
            val frame = if (skipAttach) {
                blocks
            } else {
                recognizeSyntheticChatFrame(blocks, widthPx = widthPx, heightPx = heightPx, pixelReader = pixels)
            }
            val eng = WeChatLiveReceptionEngine()
            return eng.enableFromOcr(
                ocrBlocks = frame,
                input = obs,
                guardDecision = guardDec,
                contactSession = custSess,
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
        }

        fun assertSafeProbeFormat(res: LiveReceptionStepResult) {
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(
                    "Unexpected probe format: ${res.mediaBoundaryProbeDiag}",
                    Regex(
                        "^LIVE_MEDIA_PROBE stage=[A-Z0-9_]+ reason=[A-Z0-9_]+ " +
                            "input_bar=[A-Z0-9_]+ input_top=[A-Z0-9_]+ cands=[A-Z0-9_]+ " +
                            "aspect=[A-Z0-9_]+ margin=[A-Z0-9_]+ delivery=[A-Z0-9_]+$"
                    ).matches(res.mediaBoundaryProbeDiag),
                )
                assertFalse(res.mediaBoundaryProbeDiag.contains("诊断客户"))
                assertFalse(res.mediaBoundaryProbeDiag.contains("右侧旧消息模糊"))
                assertFalse(res.mediaBoundaryProbeDiag.contains("wxid_"))
            } else {
                assertEquals("", res.mediaBoundaryProbeDiag)
            }
        }

        // 1. Positive baseline MUST NOT emit probe rejection diagnostic; stepFromOcr MUST NOT emit it either
        run {
            val okFrame = recognizeSyntheticChatFrame(baseBlocks, pixelReader = buildBasePixels())
            val eng = WeChatLiveReceptionEngine()
            val okRes = eng.enableFromOcr(
                okFrame, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, okRes.status)
            assertEquals("", okRes.mediaBoundaryProbeDiag)

            val stepRes = eng.stepFromOcr(
                baseBlocks, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.PAUSED, stepRes.status)
            assertEquals("", stepRes.mediaBoundaryProbeDiag)
        }

        // 2. Single-app side pillarbox (24px black borders) -> SIDE_DARK_PILLAR + full-chat blob rejected + PORTRAIT_TALL
        run {
            val res = runBaseline(baseBlocks, buildBasePixels(sideDarkPx = 24))
            assertEquals(LiveReceptionStatus.IDLE, res.status)
            assertSafeProbeFormat(res)
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(res.mediaBoundaryProbeDiag, res.mediaBoundaryProbeDiag.contains("stage=MEDIA_STRUCTURE"))
                assertTrue(res.mediaBoundaryProbeDiag, res.mediaBoundaryProbeDiag.contains("reason=MEDIA_NORM_BOUNDS_OUT"))
                assertTrue(res.mediaBoundaryProbeDiag, res.mediaBoundaryProbeDiag.contains("aspect=PORTRAIT_TALL"))
                assertTrue(res.mediaBoundaryProbeDiag, res.mediaBoundaryProbeDiag.contains("margin=SIDE_DARK_PILLAR"))
                assertTrue(res.mediaBoundaryProbeDiag, res.mediaBoundaryProbeDiag.contains("delivery=ATTACHED_TO_ENGINE"))
            }
        }

        // 3. Single-app top dark bar + side pillar -> TOP_AND_SIDE_DARK
        run {
            val res = runBaseline(baseBlocks, buildBasePixels(sideDarkPx = 20, topDarkPx = 40))
            assertEquals(LiveReceptionStatus.IDLE, res.status)
            assertSafeProbeFormat(res)
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(res.mediaBoundaryProbeDiag.contains("margin=TOP_AND_SIDE_DARK"))
            }
        }

        // 4. Input bar misestimation / high OCR input chrome (< 865) truncates media [636..863] -> TRUNCATED_BAND_OR_INPUT_BAR + LT_865
        run {
            val highInputBlocks = listOf(
                OcrLineBlock("诊断客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                OcrLineBlock("按住 说话", intArrayOf(220, 852, 720, 880)),
            )
            val res = runBaseline(highInputBlocks, buildBasePixels(inputTopPx = 2024))
            assertEquals(LiveReceptionStatus.IDLE, res.status)
            assertSafeProbeFormat(res)
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(res.mediaBoundaryProbeDiag.contains("stage=MEDIA_BOUNDS_OR_CLIP"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("reason=TRUNCATED_BAND_OR_INPUT_BAR"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("input_bar=PIXEL_AND_OCR"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("input_top=LT_865"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("cands=COARSE_1_VALID_0"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("delivery=ATTACHED_TO_ENGINE"))
            }
        }

        // 5. In-media high-conf OCR collision -> MEDIA_OCR_OVERLAP
        run {
            val mediaOverlapBlocks = baseBlocks + OcrLineBlock("图内误识别字", intArrayOf(210, 720, 380, 755), confidence = 0.95f)
            val res = runBaseline(mediaOverlapBlocks, buildBasePixels())
            assertEquals(LiveReceptionStatus.IDLE, res.status)
            assertSafeProbeFormat(res)
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(res.mediaBoundaryProbeDiag.contains("stage=MEDIA_OCR_OVERLAP"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("reason=MEDIA_OCR_OVERLAP"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("cands=COARSE_1_VALID_0"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("delivery=ATTACHED_TO_ENGINE"))
            }
        }

        // 6. Avatar high-conf large-box OCR collision -> AVATAR_OCR_OVERLAP / AVATAR_OCR_LARGE_BOX
        run {
            val avatarOverlapBlocks = baseBlocks + OcrLineBlock("头像字", intArrayOf(40, 645, 115, 675), confidence = 0.95f)
            val res = runBaseline(avatarOverlapBlocks, buildBasePixels())
            assertEquals(LiveReceptionStatus.IDLE, res.status)
            assertSafeProbeFormat(res)
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(res.mediaBoundaryProbeDiag.contains("stage=AVATAR_OCR_OVERLAP"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("reason=AVATAR_OCR_LARGE_BOX"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("cands=COARSE_1_VALID_0"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("delivery=ATTACHED_TO_ENGINE"))
            }
        }

        // 7. Structure rejections: dirty right canvas & missing avatar
        run {
            val resRight = runBaseline(baseBlocks, buildBasePixels(dirtyRight = true))
            assertEquals(LiveReceptionStatus.IDLE, resRight.status)
            assertSafeProbeFormat(resRight)
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(resRight.mediaBoundaryProbeDiag.contains("stage=MEDIA_STRUCTURE"))
                assertTrue(resRight.mediaBoundaryProbeDiag.contains("reason=MEDIA_RIGHT_NOT_CANVAS"))
            }

            val resNoAvatar = runBaseline(baseBlocks, buildBasePixels(hideAvatar = true))
            assertEquals(LiveReceptionStatus.IDLE, resNoAvatar.status)
            assertSafeProbeFormat(resNoAvatar)
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(resNoAvatar.mediaBoundaryProbeDiag.contains("stage=AVATAR_SEARCH"))
                assertTrue(resNoAvatar.mediaBoundaryProbeDiag.contains("reason=AVATAR_MISSING"))
            }
        }

        // 8. Multi-candidate rejection -> MULTI_CANDIDATE + VALID_2_PLUS
        run {
            val res = runBaseline(baseBlocks, buildBasePixels(extraTopMedia = true))
            assertEquals(LiveReceptionStatus.IDLE, res.status)
            assertSafeProbeFormat(res)
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(res.mediaBoundaryProbeDiag.contains("stage=MULTI_CANDIDATE"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("reason=MULTI_CANDIDATE"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("cands=VALID_2_PLUS"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("delivery=ATTACHED_TO_ENGINE"))
            }
        }

        // 9. Measurement failure -> MEAS_CANVAS_UNSTABLE + OBS_NULL_MEAS_FAILED
        run {
            val res = runBaseline(baseBlocks, buildBasePixels(unstableMargins = true))
            assertEquals(LiveReceptionStatus.IDLE, res.status)
            assertSafeProbeFormat(res)
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(res.mediaBoundaryProbeDiag.contains("stage=INPUT_BAR_MEASURE"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("reason=MEAS_CANVAS_UNSTABLE"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("margin=MARGIN_NON_UNIFORM"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("delivery=OBS_NULL_MEAS_FAILED"))
            }
        }

        // 10. Dropped/unattached observation -> DROPPED_OR_UNATTACHED + ENGINE_NO_MEDIA_OBS
        run {
            val res = runBaseline(baseBlocks, buildBasePixels(), skipAttach = true)
            assertEquals(LiveReceptionStatus.IDLE, res.status)
            assertSafeProbeFormat(res)
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(res.mediaBoundaryProbeDiag.contains("stage=ENGINE_BASELINE"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("reason=ENGINE_NO_MEDIA_OBS"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("cands=ZERO"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("input_bar=UNMEASURED"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("delivery=DROPPED_OR_UNATTACHED"))
            }
        }

        // 10b. Observation dropped in transit after valid sampling (stage=NONE, VALID_1) -> DROPPED_OR_UNATTACHED
        run {
            val sampled = recognizeSyntheticChatFrame(baseBlocks, pixelReader = buildBasePixels())
            assertNotNull(sampled.firstNotNullOfOrNull { it.historyMediaBoundaryObservation })
            val droppedBlocks = sampled.map { it.copy(historyMediaBoundaryObservation = null) }
            val res = runBaseline(droppedBlocks, buildBasePixels(), skipAttach = true)
            assertEquals(LiveReceptionStatus.IDLE, res.status)
            assertSafeProbeFormat(res)
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(res.mediaBoundaryProbeDiag, res.mediaBoundaryProbeDiag.contains("stage=ENGINE_BASELINE"))
                assertTrue(res.mediaBoundaryProbeDiag, res.mediaBoundaryProbeDiag.contains("reason=ENGINE_NO_MEDIA_OBS"))
                assertTrue(res.mediaBoundaryProbeDiag, res.mediaBoundaryProbeDiag.contains("cands=VALID_1"))
                assertTrue(res.mediaBoundaryProbeDiag, res.mediaBoundaryProbeDiag.contains("delivery=DROPPED_OR_UNATTACHED"))
                assertFalse(res.mediaBoundaryProbeDiag, res.mediaBoundaryProbeDiag.contains("OBS_NULL_MEAS_FAILED"))
            }
        }

        // 10c. Observation dropped in transit after candidate-rejected sampling (stage=MEDIA_OCR_OVERLAP) -> DROPPED_OR_UNATTACHED
        run {
            val mediaOverlapBlocks = baseBlocks + OcrLineBlock("图内误识别字", intArrayOf(210, 720, 380, 755), confidence = 0.95f)
            val sampled = recognizeSyntheticChatFrame(mediaOverlapBlocks, pixelReader = buildBasePixels())
            assertNotNull(sampled.firstNotNullOfOrNull { it.historyMediaBoundaryObservation })
            val droppedBlocks = sampled.map { it.copy(historyMediaBoundaryObservation = null) }
            val res = runBaseline(droppedBlocks, buildBasePixels(), skipAttach = true)
            assertEquals(LiveReceptionStatus.IDLE, res.status)
            assertSafeProbeFormat(res)
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(res.mediaBoundaryProbeDiag, res.mediaBoundaryProbeDiag.contains("stage=MEDIA_OCR_OVERLAP"))
                assertTrue(res.mediaBoundaryProbeDiag, res.mediaBoundaryProbeDiag.contains("reason=MEDIA_OCR_OVERLAP"))
                assertTrue(res.mediaBoundaryProbeDiag, res.mediaBoundaryProbeDiag.contains("cands=COARSE_1_VALID_0"))
                assertTrue(res.mediaBoundaryProbeDiag, res.mediaBoundaryProbeDiag.contains("delivery=DROPPED_OR_UNATTACHED"))
                assertFalse(res.mediaBoundaryProbeDiag, res.mediaBoundaryProbeDiag.contains("OBS_NULL_MEAS_FAILED"))
            }
        }

        // 11. Release build guard: debugEnabled = false MUST emit empty string
        run {
            val eng = WeChatLiveReceptionEngine()
            assertEquals(
                "",
                eng.formatLiveMediaProbeDiag(
                    probe = HistoryMediaBaselineProbe(
                        stage = MediaProbeStage.MEDIA_OCR_OVERLAP,
                        reason = MediaProbeRejectReason.MEDIA_OCR_OVERLAP,
                    ),
                    delivery = MediaProbeEngineDelivery.ATTACHED_TO_ENGINE,
                    debugEnabled = false,
                ),
            )
        }
    }

    @Test
    fun testAvatarSmallTextTextureCompatibilityAndStrictCollisionGuards() {
        val (guardDec, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_av_ocr_01",
            contactTitle = "头像纹理客户",
            contactWechatId = "wxid_cust_av_ocr_1",
            verificationId = "cv_av_ocr_1",
            subscriptionId = "sub_av_ocr_1",
            baseTimeMs = 1_767_100_000_000L,
        )
        val (mgrGuard, mgrSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.MANAGER,
            primaryWechatId = "wxid_cs_av_ocr_01",
            contactTitle = "头像纹理经理",
            contactWechatId = "wxid_mgr_av_ocr_1",
            verificationId = "cv_av_ocr_mgr_1",
            subscriptionId = "sub_av_ocr_1",
            baseTimeMs = 1_767_100_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 993, nowMs = 1_767_100_001_000L)
        val canvas = 0xFFEDEDED.toInt()
        val inputRgb = 0xFFF7F7F7.toInt()
        val dividerGray = 0xFFD9D9D9.toInt()
        val textGray = 0xFF888888.toInt()
        val avatarFill = 0xFF3A7BD5.toInt()
        val avatarStripe = 0xFF2B5EA8.toInt()
        val mediaFill = 0xFF2D6A4F.toInt()
        val mediaStripe = 0xFF52B788.toInt()

        fun glyphStrokePixel(px: Int, py: Int, rx: Int, ry: Int, rw: Int, rh: Int): Boolean {
            if (px !in rx until (rx + rw) || py !in ry until (ry + rh)) return false
            val gx = px - rx
            val gy = py - ry
            if (gx % 24 >= 16) return false
            return (gy in 4 until (rh - 4)) && ((gx % 6 < 3) || (gy % 10 < 3))
        }

        // Exact OnePlus 1080x2376 USB layout: media [158,636,436,863], avatar [29,636,130,682],
        // pixel-only input bar in B905_965 (y=2180 -> 917 norm), trailing gray hint below media.
        fun buildLayoutPixels(
            shiftUpPx: Int = 0,
            hideAvatar: Boolean = false,
            avatarBgOnlyCanvas: Boolean = false,
            solidAvatar: Boolean = false,
            extraMediaTop: Boolean = false,
            noInputBar: Boolean = false,
            stickerBelow: Boolean = false,
            newMsgBubble: SyntheticRect? = null,
            newMsgAvatar: SyntheticRect? = null,
        ): (Int, Int) -> Int {
            val avL = 32
            val avR = 140
            val avT = 1512 - shiftUpPx
            val avB = 1620 - shiftUpPx
            val mdL = 171
            val mdR = 470
            val mdT = 1512 - shiftUpPx
            val mdB = 2050 - shiftUpPx
            val trX = 384
            val trW = 310
            val trY = 2096 - shiftUpPx
            val trH = 37
            val inputTopPx = 2180
            return { px, py ->
                when {
                    !noInputBar && py in (inputTopPx - 4) until inputTopPx -> dividerGray
                    !noInputBar && py >= inputTopPx -> inputRgb
                    extraMediaTop && px in avL..avR && py in 980..1088 ->
                        if ((px + py) % 6 < 3) avatarFill else avatarStripe
                    extraMediaTop && px in mdL..mdR && py in 980..1300 ->
                        if ((px - mdL) % 24 < 12) mediaFill else mediaStripe
                    !hideAvatar && !avatarBgOnlyCanvas && px in avL..avR && py in avT..avB ->
                        if (solidAvatar || (px + py) % 6 < 3) avatarFill else avatarStripe
                    !hideAvatar && avatarBgOnlyCanvas && px in avL..avR && py in avT..avB ->
                        if (px in 56..103 && py in (avT + 30)..(avT + 66)) 0xFF1F2937.toInt() else canvas
                    px in mdL..mdR && py in mdT..mdB ->
                        if ((px - mdL) % 24 < 12) mediaFill else mediaStripe
                    newMsgAvatar != null && newMsgAvatar.contains(px, py) -> newMsgAvatar.colorAt(px, py)
                    newMsgBubble != null && newMsgBubble.contains(px, py) -> newMsgBubble.colorAt(px, py)
                    stickerBelow && px in 620..730 && py in 2070..2155 -> 0xFFE67E22.toInt()
                    glyphStrokePixel(px, py, trX, trY, trW, trH) -> textGray
                    else -> canvas
                }
            }
        }

        // Pixel-only input bar (no "按住 说话" OCR block) + top-right low-conf + trailing centered gray hint
        val trailingText = "长按图片可保存"
        val baseBlocks = listOf(
            OcrLineBlock("头像纹理客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock(trailingText, intArrayOf(356, 882, 642, 898), confidence = 0.93f),
        )

        // 1. Positive: strictly inset small avatar text (both high-conf and low-conf) -> baseline ACTIVE (0 queued),
        // stationary STEP ACTIVE (0 queued), shifted STEP with new customer bubble queues ONLY new msg once.
        for ((confLabel, avConf) in listOf("high_conf" to 0.94f, "low_conf" to 0.48f)) {
            val avSmallBlock = OcrLineBlock("微", intArrayOf(55, 650, 96, 666), confidence = avConf)
            val baseSampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks + avSmallBlock,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildLayoutPixels(),
            )
            val obsDet = baseSampled.firstNotNullOfOrNull { it.historyMediaBoundaryObservation }
            assertNotNull(confLabel, obsDet)
            assertEquals(confLabel, HistoryMediaBoundaryStatus.UNIQUE_COMPLETE, obsDet!!.status)
            assertEquals(confLabel, listOf(29, 636, 130, 682), obsDet.avatarBoundsNorm.toList())
            assertEquals(confLabel, listOf(158, 636, 436, 863), obsDet.mediaBoundsNorm.toList())

            val eng = WeChatLiveReceptionEngine()
            val baseRes = eng.enableFromOcr(
                ocrBlocks = baseSampled,
                input = obs,
                guardDecision = guardDec,
                contactSession = custSess,
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(confLabel, LiveReceptionStatus.ACTIVE, baseRes.status)
            assertEquals(confLabel, 0, baseRes.newlyQueuedCount)
            assertEquals(confLabel, 0, eng.getPendingCount())
            assertEquals(confLabel, "", baseRes.mediaBoundaryProbeDiag)

            val stationaryStep = eng.stepFromOcr(
                ocrBlocks = baseSampled,
                input = obs.copy(nowMs = obs.nowMs + 1_000L),
                guardDecision = guardDec,
                contactSession = custSess,
                wsOnline = true,
                screenUnlocked = true,
                nowMs = obs.nowMs + 1_000L,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(confLabel, LiveReceptionStatus.ACTIVE, stationaryStep.status)
            assertEquals(confLabel, 0, stationaryStep.newlyQueuedCount)
            assertEquals(confLabel, 0, eng.getPendingCount())

            // Shifted-up polling frame with a real new customer bubble below trailing row
            val shiftUpPx = 240
            val shiftNorm = (shiftUpPx * 1000) / 2376 // ~101
            val stepBlocks = listOf(
                OcrLineBlock("头像纹理客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 350 - shiftNorm, 845, 395 - shiftNorm), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560 - shiftNorm, 560, 595 - shiftNorm), confidence = 0.96f),
                OcrLineBlock("微", intArrayOf(55, 650 - shiftNorm, 96, 666 - shiftNorm), confidence = avConf),
                OcrLineBlock(trailingText, intArrayOf(356, 882 - shiftNorm, 642, 898 - shiftNorm), confidence = 0.93f),
                OcrLineBlock("请问这件还有现货吗", intArrayOf(180, 845, 520, 882), confidence = 0.96f),
            )
            val stepSampled = recognizeSyntheticChatFrame(
                blocks = stepBlocks,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildLayoutPixels(
                    shiftUpPx = shiftUpPx,
                    newMsgAvatar = SyntheticRect(32, 1980, 109, 109, avatarFill, avatarStripe),
                    newMsgBubble = SyntheticRect(171, 1980, 420, 120, 0xFFFFFFFF.toInt()),
                ),
            )
            val stepRes = eng.stepFromOcr(
                ocrBlocks = stepSampled,
                input = obs.copy(nowMs = obs.nowMs + 2_000L),
                guardDecision = guardDec,
                contactSession = custSess,
                wsOnline = true,
                screenUnlocked = true,
                nowMs = obs.nowMs + 2_000L,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(confLabel, LiveReceptionStatus.ACTIVE, stepRes.status)
            assertEquals(confLabel, 1, stepRes.newlyQueuedCount)
            assertEquals(confLabel, 1, eng.getPendingCount())
            assertEquals(confLabel, "请问这件还有现货吗", eng.peekNextPending()?.contentText)

            // Repeat frame -> 0 newly queued
            val repeatRes = eng.stepFromOcr(
                ocrBlocks = stepSampled,
                input = obs.copy(nowMs = obs.nowMs + 3_000L),
                guardDecision = guardDec,
                contactSession = custSess,
                wsOnline = true,
                screenUnlocked = true,
                nowMs = obs.nowMs + 3_000L,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(confLabel, LiveReceptionStatus.ACTIVE, repeatRes.status)
            assertEquals(confLabel, 0, repeatRes.newlyQueuedCount)
            assertEquals(confLabel, 1, eng.getPendingCount())

            // Backfill still rejects (never globally dropped OCR)
            val backfillRes = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                ocrBlocks = baseSampled,
                targetCustomerName = "头像纹理客户",
                guardDecision = guardDec,
                expectedWechatId = "wxid_cs_av_ocr_01",
            )
            assertFalse(confLabel, backfillRes.ok)
        }

        // 1b. Single CJK char "晴" inside solid-color avatar [29,636,130,682] at [57,652,85,666] MUST stay ACTIVE without synthetic bubble proof.
        run {
            val qingBlk = OcrLineBlock("晴", intArrayOf(57, 652, 85, 666), confidence = 0.94f)
            val qingSampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks + qingBlk,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildLayoutPixels(solidAvatar = true),
            )
            val sampledAvBlk = qingSampled.last()
            assertFalse(sampledAvBlk.hasBubbleContainerProof)
            assertEquals("", sampledAvBlk.bubbleId)
            assertNull(sampledAvBlk.bubbleBoundsNorm)
            val qingEng = WeChatLiveReceptionEngine()
            val qingRes = qingEng.enableFromOcr(
                ocrBlocks = qingSampled,
                input = obs,
                guardDecision = guardDec,
                contactSession = custSess,
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, qingRes.status)
            assertEquals(0, qingRes.newlyQueuedCount)
        }

        // 2. Sanitized debug-only enum distinctions for rejected avatar collisions (no text/image/id/coords)
        fun runRejectCase(
            label: String,
            extraBlocks: List<OcrLineBlock>,
            pixels: (Int, Int) -> Int = buildLayoutPixels(),
        ): LiveReceptionStepResult {
            val sampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks + extraBlocks,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = pixels,
            )
            val eng = WeChatLiveReceptionEngine()
            val res = eng.enableFromOcr(
                ocrBlocks = sampled,
                input = obs,
                guardDecision = guardDec,
                contactSession = custSess,
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.IDLE, res.status)
            assertEquals(label, 0, res.newlyQueuedCount)
            assertEquals(label, 0, eng.getPendingCount())
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(
                    "$label unexpected probe: ${res.mediaBoundaryProbeDiag}",
                    Regex(
                        "^LIVE_MEDIA_PROBE stage=[A-Z0-9_]+ reason=[A-Z0-9_]+ " +
                            "input_bar=[A-Z0-9_]+ input_top=[A-Z0-9_]+ cands=[A-Z0-9_]+ " +
                            "aspect=[A-Z0-9_]+ margin=[A-Z0-9_]+ delivery=[A-Z0-9_]+$"
                    ).matches(res.mediaBoundaryProbeDiag),
                )
                assertFalse(res.mediaBoundaryProbeDiag.contains("头像纹理客户"))
                assertFalse(res.mediaBoundaryProbeDiag.contains("wxid_"))
                assertFalse(res.mediaBoundaryProbeDiag.contains("636"))
                assertFalse(res.mediaBoundaryProbeDiag.contains("650"))
            }
            return res
        }

        val outerTouchRes = runRejectCase(
            "outer_pad_touch",
            listOf(OcrLineBlock("边字", intArrayOf(132, 650, 152, 668), confidence = 0.92f)),
        )
        if (com.touchlink.android.BuildConfig.DEBUG) {
            assertTrue(outerTouchRes.mediaBoundaryProbeDiag.contains("stage=AVATAR_OCR_OVERLAP"))
            assertTrue(outerTouchRes.mediaBoundaryProbeDiag.contains("reason=AVATAR_OCR_OUTER_TOUCH"))
        }

        val innerEdgeNoShapeCases = listOf(
            "inner_left_touch" to OcrLineBlock("贴左", intArrayOf(29, 650, 70, 666), confidence = 0.92f),
            "inner_right_touch" to OcrLineBlock("贴右", intArrayOf(85, 650, 129, 666), confidence = 0.92f),
            "inner_top_touch" to OcrLineBlock("贴顶", intArrayOf(55, 636, 95, 652), confidence = 0.92f),
            "inner_bot_touch" to OcrLineBlock("贴底", intArrayOf(55, 666, 95, 682), confidence = 0.92f),
        )
        for ((label, blk) in innerEdgeNoShapeCases) {
            val res = runRejectCase(label, listOf(blk))
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(label, res.mediaBoundaryProbeDiag.contains("stage=AVATAR_OCR_OVERLAP"))
                assertTrue(label, res.mediaBoundaryProbeDiag.contains("reason=AVATAR_OCR_INNER_NO_SILHOUETTE"))
            }
        }

        val crossCases = listOf(
            "cross_right_gap" to OcrLineBlock("跨右", intArrayOf(95, 650, 150, 666), confidence = 0.94f),
            "cross_left_margin" to OcrLineBlock("跨左", intArrayOf(12, 650, 70, 666), confidence = 0.94f),
            "span_across_avatar" to OcrLineBlock("横跨头像", intArrayOf(12, 650, 152, 666), confidence = 0.94f),
            "cross_top" to OcrLineBlock("跨顶", intArrayOf(55, 625, 95, 652), confidence = 0.94f),
            "cross_bottom" to OcrLineBlock("跨底", intArrayOf(55, 666, 95, 695), confidence = 0.94f),
        )
        for ((label, blk) in crossCases) {
            val res = runRejectCase(label, listOf(blk))
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(label, res.mediaBoundaryProbeDiag.contains("stage=AVATAR_OCR_OVERLAP"))
                assertTrue(label, res.mediaBoundaryProbeDiag.contains("reason=AVATAR_OCR_CROSS_OUT"))
            }
        }

        val largeBoxCases = listOf(
            "large_box" to OcrLineBlock("大框字", intArrayOf(40, 644, 118, 676), confidence = 0.95f),
            "tall_narrow_col" to OcrLineBlock("竖条", intArrayOf(68, 640, 88, 678), confidence = 0.95f),
        )
        for ((label, blk) in largeBoxCases) {
            val res = runRejectCase(label, listOf(blk))
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(label, res.mediaBoundaryProbeDiag.contains("stage=AVATAR_OCR_OVERLAP"))
                assertTrue(label, res.mediaBoundaryProbeDiag.contains("reason=AVATAR_OCR_LARGE_BOX"))
            }
        }

        val edgeOversizeRes = runRejectCase(
            "edge_oversize_non_silhouette",
            listOf(OcrLineBlock("大框", intArrayOf(29, 644, 118, 676), confidence = 0.95f)),
        )
        if (com.touchlink.android.BuildConfig.DEBUG) {
            assertTrue(edgeOversizeRes.mediaBoundaryProbeDiag.contains("stage=AVATAR_OCR_OVERLAP"))
            assertTrue(edgeOversizeRes.mediaBoundaryProbeDiag.contains("reason=AVATAR_OCR_EDGE_OVERSIZE"))
        }

        val longTextCases = listOf(
            "wide_short_line" to OcrLineBlock("太宽一行", intArrayOf(35, 652, 124, 664), confidence = 0.95f),
            "multiline_box" to OcrLineBlock("第一\n第二", intArrayOf(55, 648, 96, 668), confidence = 0.95f),
            "overlong_message_in_small_box" to OcrLineBlock("请问今天下午可以到吗", intArrayOf(57, 652, 85, 666), confidence = 0.94f),
            "overlong_legacy_token" to OcrLineBlock("私密定位标识abcxy", intArrayOf(57, 661, 86, 673), confidence = 0.94f),
            "overlong_secondary_text" to OcrLineBlock("晴", intArrayOf(57, 652, 85, 666), confidence = 0.48f, secondaryText = "请问今天下午可以到吗", secondaryConfidence = 0.92f),
            "whitespace_ambiguous_token" to OcrLineBlock("请 问", intArrayOf(57, 652, 85, 666), confidence = 0.94f),
            "format_char_token" to OcrLineBlock("晴\u200B", intArrayOf(57, 652, 85, 666), confidence = 0.94f),
            "secondary_format_char_token" to OcrLineBlock("晴", intArrayOf(57, 652, 85, 666), confidence = 0.48f, secondaryText = "晴\u200B", secondaryConfidence = 0.92f),
        )
        for ((label, blk) in longTextCases) {
            val res = runRejectCase(label, listOf(blk))
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(label, res.mediaBoundaryProbeDiag.contains("stage=AVATAR_OCR_OVERLAP"))
                assertTrue(label, res.mediaBoundaryProbeDiag.contains("reason=AVATAR_OCR_LONG_TEXT"))
                assertFalse(res.mediaBoundaryProbeDiag.contains("第一"))
            }
        }

        val degenerateCases = listOf(
            "degenerate_zero_width_in_avatar" to OcrLineBlock("晴", intArrayOf(57, 652, 57, 666), confidence = 0.94f),
            "degenerate_zero_height_in_avatar" to OcrLineBlock("晴", intArrayOf(57, 652, 85, 652), confidence = 0.94f),
        )
        for ((label, blk) in degenerateCases) {
            val res = runRejectCase(label, listOf(blk))
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(label, res.mediaBoundaryProbeDiag.contains("stage=AVATAR_OCR_OVERLAP"))
                assertTrue(label, res.mediaBoundaryProbeDiag.contains("reason=AVATAR_OCR_INTERNAL"))
            }
        }

        val riskBlocks = listOf(
            "risk_plain_code" to OcrLineBlock("验证码", intArrayOf(55, 650, 96, 666), confidence = 0.92f),
            "risk_plain_transfer" to OcrLineBlock("转账100", intArrayOf(55, 650, 96, 666), confidence = 0.92f),
            "risk_space_split_transfer" to OcrLineBlock("转 账", intArrayOf(57, 652, 85, 666), confidence = 0.94f),
            "risk_zwsp_split_pay" to OcrLineBlock("付\u200B款", intArrayOf(57, 652, 85, 666), confidence = 0.94f),
            "risk_secondary_space_split_login" to OcrLineBlock("晴", intArrayOf(57, 652, 85, 666), confidence = 0.48f, secondaryText = "登 录", secondaryConfidence = 0.92f),
        )
        for ((label, blk) in riskBlocks) {
            val res = runRejectCase(label, listOf(blk))
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(label, res.mediaBoundaryProbeDiag.contains("stage=AVATAR_OCR_OVERLAP"))
                assertTrue(label, res.mediaBoundaryProbeDiag.contains("reason=AVATAR_OCR_RISK"))
                assertFalse(res.mediaBoundaryProbeDiag.contains(blk.text.trim()))
            }
        }

        val bubbleEvidenceCases = listOf(
            "bubble_proof_with_id" to OcrLineBlock(
                "晴",
                intArrayOf(57, 652, 85, 666),
                confidence = 0.94f,
                bubbleId = "z",
                bubbleBoundsNorm = intArrayOf(33, 637, 402, 711),
                hasBubbleContainerProof = true,
            ),
            "bubble_proof_empty_id" to OcrLineBlock(
                "晴",
                intArrayOf(57, 652, 85, 666),
                confidence = 0.94f,
                bubbleId = "",
                bubbleBoundsNorm = intArrayOf(55, 650, 220, 669),
                hasBubbleContainerProof = true,
            ),
        )
        for ((label, blk) in bubbleEvidenceCases) {
            val sampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks + blk,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildLayoutPixels(solidAvatar = true),
            )
            val preserved = sampled.last()
            assertTrue(label, preserved.hasBubbleContainerProof)
            assertEquals(label, blk.bubbleId, preserved.bubbleId)
            assertEquals(label, blk.bubbleBoundsNorm!!.toList(), preserved.bubbleBoundsNorm!!.toList())
            val res = runRejectCase(label, listOf(blk), buildLayoutPixels(solidAvatar = true))
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(label, res.mediaBoundaryProbeDiag.contains("stage=AVATAR_OCR_OVERLAP"))
                assertTrue(label, res.mediaBoundaryProbeDiag.contains("reason=AVATAR_OCR_OVERLAP"))
            }
        }

        // Degenerate bounds inside media MUST still trigger MEDIA_OCR_OVERLAP (never bypassed)
        for ((label, blk) in listOf(
            "degenerate_zero_width_in_media" to OcrLineBlock("图", intArrayOf(250, 700, 250, 720), confidence = 0.94f),
            "degenerate_zero_height_in_media" to OcrLineBlock("图", intArrayOf(250, 700, 300, 700), confidence = 0.94f),
        )) {
            val res = runRejectCase(label, listOf(blk))
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(label, res.mediaBoundaryProbeDiag.contains("stage=MEDIA_OCR_OVERLAP"))
                assertTrue(label, res.mediaBoundaryProbeDiag.contains("reason=MEDIA_OCR_OVERLAP"))
            }
        }

        // Engine-level defense-in-depth MUST use the same validator even if a forged observation points at any rejected block
        run {
            val validObs = recognizeSyntheticChatFrame(
                blocks = baseBlocks + OcrLineBlock("晴", intArrayOf(57, 652, 85, 666), confidence = 0.94f),
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildLayoutPixels(solidAvatar = true),
            ).firstNotNullOf { it.historyMediaBoundaryObservation }
            val forgedCases = listOf(
                OcrLineBlock("请问今天下午可以到吗", intArrayOf(57, 652, 85, 666), confidence = 0.94f),
                OcrLineBlock("私密定位标识abcxy", intArrayOf(57, 661, 86, 673), confidence = 0.94f),
                OcrLineBlock("转 账", intArrayOf(57, 652, 85, 666), confidence = 0.94f),
                OcrLineBlock("付\u200B款", intArrayOf(57, 652, 85, 666), confidence = 0.94f),
                OcrLineBlock("晴", intArrayOf(57, 652, 85, 666), confidence = 0.48f, secondaryText = "登 录", secondaryConfidence = 0.92f),
                OcrLineBlock("晴", intArrayOf(57, 652, 85, 666), confidence = 0.94f, bubbleId = "z", bubbleBoundsNorm = intArrayOf(33, 637, 402, 711), hasBubbleContainerProof = true),
                OcrLineBlock("晴", intArrayOf(57, 652, 85, 666), confidence = 0.94f, bubbleId = "", bubbleBoundsNorm = intArrayOf(55, 650, 220, 669), hasBubbleContainerProof = true),
                OcrLineBlock("晴", intArrayOf(57, 652, 57, 666), confidence = 0.94f),
            )
            for (badBlk in forgedCases) {
                val forgedObs = validObs.copy(
                    ignoredAvatarTextureOcrBoundsNorm = badBlk.boundsNorm.copyOf(),
                    ignoredAvatarTextureOcrTextHash = WeChatChatBackfillVerifier.sha256TextForMediaBoundary(badBlk.text),
                )
                val forgedBlocks = baseBlocks.mapIndexed { idx, b ->
                    if (idx == 0) b.copy(historyMediaBoundaryObservation = forgedObs) else b
                } + badBlk
                val eng = WeChatLiveReceptionEngine()
                val res = eng.enableFromOcr(
                    ocrBlocks = forgedBlocks,
                    input = obs,
                    guardDecision = guardDec,
                    contactSession = custSess,
                    wsOnline = true,
                    screenUnlocked = true,
                    explicitOneTimeUserConsent = true,
                )
                assertEquals(LiveReceptionStatus.IDLE, res.status)
                assertEquals(0, eng.getPendingCount())
            }
        }

        run {
            val res = runRejectCase(
                "multiple_boxes",
                listOf(
                    OcrLineBlock("甲", intArrayOf(45, 648, 68, 662), confidence = 0.92f),
                    OcrLineBlock("乙", intArrayOf(84, 654, 110, 670), confidence = 0.92f),
                ),
            )
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertTrue(res.mediaBoundaryProbeDiag.contains("stage=AVATAR_OCR_OVERLAP"))
                assertTrue(res.mediaBoundaryProbeDiag.contains("reason=AVATAR_OCR_MULTIPLE"))
            }
        }

        // 3. Structural / role / real-text protections MUST still reject even when small avatar text is present
        val smallAvBlk = OcrLineBlock("微", intArrayOf(55, 650, 96, 666), confidence = 0.94f)
        runRejectCase("missing_avatar", listOf(smallAvBlk), buildLayoutPixels(hideAvatar = true))
        runRejectCase("floating_text_no_avatar_fill", listOf(smallAvBlk), buildLayoutPixels(avatarBgOnlyCanvas = true))
        runRejectCase("multi_media_candidates", listOf(smallAvBlk), buildLayoutPixels(extraMediaTop = true))
        runRejectCase("no_input_bar", listOf(smallAvBlk), buildLayoutPixels(noInputBar = true))
        runRejectCase("unexplained_sticker_below", listOf(smallAvBlk), buildLayoutPixels(stickerBelow = true))
        runRejectCase(
            "real_left_low_conf_above",
            listOf(smallAvBlk, OcrLineBlock("客户模糊问题", intArrayOf(175, 420, 520, 465), confidence = 0.42f)),
        )
        runRejectCase(
            "real_left_on_media_row",
            listOf(smallAvBlk, OcrLineBlock("真正左侧文本", intArrayOf(175, 700, 410, 745), confidence = 0.95f)),
        )
        run {
            val noRightBlurSampled = recognizeSyntheticChatFrame(
                blocks = listOf(
                    OcrLineBlock("头像纹理客户", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                    OcrLineBlock("微", intArrayOf(55, 650, 96, 666), confidence = 0.45f),
                    OcrLineBlock(trailingText, intArrayOf(356, 882, 642, 898), confidence = 0.93f),
                ),
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildLayoutPixels(),
            )
            val eng = WeChatLiveReceptionEngine()
            val res = eng.enableFromOcr(
                noRightBlurSampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.IDLE, res.status)
            assertEquals("OCR_LOW_CONFIDENCE", res.errorCode)
            assertEquals(0, eng.getPendingCount())
        }

        // Primary account isolation guard MUST still reject clone window
        run {
            val cloneSampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks + smallAvBlk,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildLayoutPixels(),
            )
            val cloneEng = WeChatLiveReceptionEngine()
            val cloneGuard = guardDec.copy(
                allowed = false,
                source = WeChatWindowSource.CLONE_B,
                errorCode = "CLONE_WINDOW_FORBIDDEN",
                reasonZh = "禁止分身窗口",
            )
            val cloneRes = cloneEng.enableFromOcr(
                cloneSampled, obs, cloneGuard, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.IDLE, cloneRes.status)
            assertEquals("CLONE_WINDOW_FORBIDDEN", cloneRes.errorCode)
        }

        // Manager role MUST still reject
        run {
            val mgrSampled = recognizeSyntheticChatFrame(
                blocks = listOf(
                    OcrLineBlock("头像纹理经理", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                    OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                    smallAvBlk,
                    OcrLineBlock(trailingText, intArrayOf(356, 882, 642, 898), confidence = 0.93f),
                ),
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildLayoutPixels(),
            )
            val mgrEng = WeChatLiveReceptionEngine()
            val mgrRes = mgrEng.enableFromOcr(
                mgrSampled, obs, mgrGuard, mgrSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.IDLE, mgrRes.status)
            assertEquals("CHAT_NOTICE_OR_BUBBLE_UNCERTAIN", mgrRes.errorCode)
        }

        // Bottom scroll confirm guard MUST still reject when history scroll block is active
        run {
            val scrollSampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks + smallAvBlk,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildLayoutPixels(),
            )
            val scrollEng = WeChatLiveReceptionEngine()
            scrollEng.onScrollEvent(scrolledUp = true, nowMs = obs.nowMs - 500L)
            val scrollRes = scrollEng.enableFromOcr(
                scrollSampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.IDLE, scrollRes.status)
            assertEquals("HISTORY_BASELINE_SCROLL_REJECTED", scrollRes.errorCode)
            assertTrue(scrollRes.awaitingBottomConfirm)
        }

        // Polling stepFromOcr MUST pause with LIVE_ANCHOR_LOST if avatar OCR turns into edge-touch / cross-out / large / multiple
        for (badPollBlk in listOf(
            OcrLineBlock("边字", intArrayOf(29, 650, 70, 666), confidence = 0.92f),
            OcrLineBlock("跨右", intArrayOf(95, 650, 150, 666), confidence = 0.94f),
            OcrLineBlock("大框字", intArrayOf(40, 644, 118, 676), confidence = 0.95f),
        )) {
            val goodBase = recognizeSyntheticChatFrame(
                blocks = baseBlocks + smallAvBlk,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildLayoutPixels(),
            )
            val eng = WeChatLiveReceptionEngine()
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                eng.enableFromOcr(
                    goodBase, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
            val badStep = recognizeSyntheticChatFrame(
                blocks = baseBlocks + badPollBlk,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildLayoutPixels(),
            )
            val stepRes = eng.stepFromOcr(
                badStep, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 1_000L, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.PAUSED, stepRes.status)
            assertEquals("LIVE_ANCHOR_LOST", stepRes.errorCode)
            assertEquals(0, stepRes.newlyQueuedCount)
        }
    }

    @Test
    fun testRoundedAvatarSilhouetteSafeRecoveryAndStrictCounterExamples() {
        val (guardDec, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_av_sil_01",
            contactTitle = "圆角轮廓客户",
            contactWechatId = "wxid_cust_av_sil_1",
            verificationId = "cv_av_sil_1",
            subscriptionId = "sub_av_sil_1",
            baseTimeMs = 1_767_200_000_000L,
        )
        val (mgrGuard, mgrSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.MANAGER,
            primaryWechatId = "wxid_cs_av_sil_01",
            contactTitle = "圆角轮廓经理",
            contactWechatId = "wxid_mgr_av_sil_1",
            verificationId = "cv_av_sil_mgr_1",
            subscriptionId = "sub_av_sil_1",
            baseTimeMs = 1_767_200_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 995, nowMs = 1_767_200_001_000L)
        val canvas = 0xFFEDEDED.toInt()
        val inputRgb = 0xFFF7F7F7.toInt()
        val dividerGray = 0xFFD9D9D9.toInt()
        val textGray = 0xFF888888.toInt()
        val avatarColors = intArrayOf(0xFF3A7BD5.toInt(), 0xFF2B5EA8.toInt(), 0xFFF4A261.toInt())
        val mediaFill = 0xFF2D6A4F.toInt()
        val mediaStripe = 0xFF52B788.toInt()

        fun glyphStrokePixel(px: Int, py: Int, rx: Int, ry: Int, rw: Int, rh: Int): Boolean {
            if (px !in rx until (rx + rw) || py !in ry until (ry + rh)) return false
            val gx = px - rx
            val gy = py - ry
            if (gx % 24 >= 16) return false
            return (gy in 4 until (rh - 4)) && ((gx % 6 < 3) || (gy % 10 < 3))
        }

        fun inRoundedSquare(px: Int, py: Int, l: Int, t: Int, r: Int, b: Int, radius: Int): Boolean {
            if (px !in l..r || py !in t..b) return false
            if (radius <= 0) return true
            val dx = when {
                px < l + radius -> (l + radius) - px
                px > r - radius -> px - (r - radius)
                else -> 0
            }
            val dy = when {
                py < t + radius -> (t + radius) - py
                py > b - radius -> py - (b - radius)
                else -> 0
            }
            if (dx == 0 || dy == 0) return true
            return dx * dx + dy * dy <= radius * radius
        }

        fun buildRoundedScenePixels(
            widthPx: Int = 1080,
            heightPx: Int = 2376,
            shiftUpPx: Int = 0,
            roundedAvatar: Boolean = true,
            circleAvatar: Boolean = false,
            solidAvatar: Boolean = false,
            hollowAvatar: Boolean = false,
            sparseInteriorAvatar: Boolean = false,
            dirtyOuterRing: Boolean = false,
            brokenTopEdge: Boolean = false,
            noInputBar: Boolean = false,
            extraMediaTop: Boolean = false,
            stickerBelow: Boolean = false,
            newMsgAvatar: SyntheticRect? = null,
            newMsgBubble: SyntheticRect? = null,
        ): (Int, Int) -> Int {
            val scaleX = widthPx / 1080.0
            val scaleY = heightPx / 2376.0
            val avL = (32 * scaleX).toInt()
            val avSize = (109 * scaleX).toInt()
            val avR = avL + avSize - 1
            val avT = (1512 * scaleY).toInt() - shiftUpPx
            val avB = avT + avSize - 1
            val cornerR = when {
                circleAvatar -> avSize / 2
                roundedAvatar -> maxOf(6, (avSize * 13) / 100)
                else -> 0
            }
            val mdL = (171 * scaleX).toInt()
            val mdR = (470 * scaleX).toInt()
            val mdT = avT
            val mdB = (2050 * scaleY).toInt() - shiftUpPx
            val trX = (384 * scaleX).toInt()
            val trW = (310 * scaleX).toInt()
            val trY = (2096 * scaleY).toInt() - shiftUpPx
            val trH = maxOf(20, (37 * scaleY).toInt())
            val inputTopPx = (2180 * scaleY).toInt()
            return { px, py ->
                when {
                    !noInputBar && py in (inputTopPx - 4) until inputTopPx -> dividerGray
                    !noInputBar && py >= inputTopPx -> inputRgb
                    extraMediaTop && inRoundedSquare(px, py, avL, (980 * scaleY).toInt(), avR, (980 * scaleY).toInt() + avSize - 1, cornerR) ->
                        avatarColors[((px + py) / 5) % avatarColors.size]
                    extraMediaTop && px in mdL..mdR && py in (980 * scaleY).toInt()..(1300 * scaleY).toInt() ->
                        if ((px - mdL) % 24 < 12) mediaFill else mediaStripe
                    dirtyOuterRing && px in (avR + 3)..(avR + 5) && py in (avT + 30)..(avT + 42) -> 0xFF1F2937.toInt()
                    brokenTopEdge && py in avT..(avT + 2) && px in (avL + avSize / 3)..(avL + (avSize * 2) / 3) -> canvas
                    inRoundedSquare(px, py, avL, avT, avR, avB, cornerR) -> {
                        val onBorder = px <= avL + 6 || px >= avR - 6 || py <= avT + 6 || py >= avB - 6
                        val sparseDot = ((px - avL) % 4 < 3) && ((py - avT) % 4 < 3)
                        when {
                            hollowAvatar && !onBorder -> canvas
                            sparseInteriorAvatar && !onBorder && !sparseDot -> canvas
                            solidAvatar -> avatarColors[0]
                            else -> avatarColors[(((px - avL) / 6) + ((py - avT) / 6)) % avatarColors.size]
                        }
                    }
                    px in mdL..mdR && py in mdT..mdB ->
                        if ((px - mdL) % 24 < 12) mediaFill else mediaStripe
                    newMsgAvatar != null && newMsgAvatar.contains(px, py) -> newMsgAvatar.colorAt(px, py)
                    newMsgBubble != null && newMsgBubble.contains(px, py) -> newMsgBubble.colorAt(px, py)
                    stickerBelow && px in (620 * scaleX).toInt()..(730 * scaleX).toInt() &&
                        py in (2070 * scaleY).toInt()..(2155 * scaleY).toInt() -> 0xFFE67E22.toInt()
                    glyphStrokePixel(px, py, trX, trY, trW, trH) -> textGray
                    else -> canvas
                }
            }
        }

        val trailingText = "长按图片可保存"
        val baseBlocks = listOf(
            OcrLineBlock("圆角轮廓客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock(trailingText, intArrayOf(356, 882, 642, 898), confidence = 0.93f),
        )

        // 1. Positive recovery: inner-edge-touching & 1-norm rounding-boundary short tokens on proven rounded silhouette
        val recoverableTokens = listOf(
            "inner_left" to OcrLineBlock("微", intArrayOf(29, 650, 68, 666), confidence = 0.94f),
            "inner_right" to OcrLineBlock("晴", intArrayOf(92, 650, 130, 666), confidence = 0.48f),
            "inner_top" to OcrLineBlock("山", intArrayOf(58, 636, 94, 652), confidence = 0.94f),
            "inner_bottom" to OcrLineBlock("水", intArrayOf(58, 666, 94, 682), confidence = 0.94f),
            "rounding_left_1norm" to OcrLineBlock("微", intArrayOf(28, 650, 66, 666), confidence = 0.94f),
            "rounding_right_1norm" to OcrLineBlock("晴", intArrayOf(92, 650, 131, 666), confidence = 0.94f),
            "rounding_top_1norm" to OcrLineBlock("山", intArrayOf(58, 635, 94, 651), confidence = 0.94f),
            "rounding_bottom_1norm" to OcrLineBlock("水", intArrayOf(58, 667, 94, 683), confidence = 0.94f),
        )
        for ((label, avBlk) in recoverableTokens) {
            val sampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks + avBlk,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildRoundedScenePixels(),
            )
            val obsDet = sampled.firstNotNullOfOrNull { it.historyMediaBoundaryObservation }
            assertNotNull(label, obsDet)
            assertEquals(label, HistoryMediaBoundaryStatus.UNIQUE_COMPLETE, obsDet!!.status)
            assertTrue(label, obsDet.hasValidRoundedAvatarSilhouetteProof())

            val eng = WeChatLiveReceptionEngine()
            val baseRes = eng.enableFromOcr(
                ocrBlocks = sampled,
                input = obs,
                guardDecision = guardDec,
                contactSession = custSess,
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.ACTIVE, baseRes.status)
            assertEquals(label, 0, baseRes.newlyQueuedCount)
            assertEquals(label, 0, eng.getPendingCount())
            assertEquals(label, "", baseRes.mediaBoundaryProbeDiag)

            val stationary = eng.stepFromOcr(
                ocrBlocks = sampled,
                input = obs.copy(nowMs = obs.nowMs + 1_000L),
                guardDecision = guardDec,
                contactSession = custSess,
                wsOnline = true,
                screenUnlocked = true,
                nowMs = obs.nowMs + 1_000L,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.ACTIVE, stationary.status)
            assertEquals(label, 0, stationary.newlyQueuedCount)
            assertEquals(label, 0, eng.getPendingCount())
        }

        // 1b. Shifted polling frame with new customer bubble queues ONLY new customer message, backfill still rejects
        run {
            val avTok = OcrLineBlock("微", intArrayOf(29, 650, 68, 666), confidence = 0.94f)
            val baseSampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks + avTok,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildRoundedScenePixels(),
            )
            val eng = WeChatLiveReceptionEngine()
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                eng.enableFromOcr(
                    baseSampled, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
            val shiftUpPx = 240
            val shiftNorm = (shiftUpPx * 1000) / 2376
            val stepBlocks = listOf(
                OcrLineBlock("圆角轮廓客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 350 - shiftNorm, 845, 395 - shiftNorm), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560 - shiftNorm, 560, 595 - shiftNorm), confidence = 0.96f),
                OcrLineBlock("微", intArrayOf(29, 650 - shiftNorm, 68, 666 - shiftNorm), confidence = 0.94f),
                OcrLineBlock(trailingText, intArrayOf(356, 882 - shiftNorm, 642, 898 - shiftNorm), confidence = 0.93f),
                OcrLineBlock("请问这个怎么发货", intArrayOf(180, 845, 520, 882), confidence = 0.96f),
            )
            val stepSampled = recognizeSyntheticChatFrame(
                blocks = stepBlocks,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildRoundedScenePixels(
                    shiftUpPx = shiftUpPx,
                    newMsgAvatar = SyntheticRect(32, 1980, 109, 109, avatarColors[0], avatarColors[1]),
                    newMsgBubble = SyntheticRect(171, 1980, 420, 120, 0xFFFFFFFF.toInt()),
                ),
            )
            val stepRes = eng.stepFromOcr(
                stepSampled, obs.copy(nowMs = obs.nowMs + 2_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 2_000L, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, stepRes.status)
            assertEquals(1, stepRes.newlyQueuedCount)
            assertEquals("请问这个怎么发货", eng.peekNextPending()?.contentText)

            val backfillRes = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                ocrBlocks = baseSampled,
                targetCustomerName = "圆角轮廓客户",
                guardDecision = guardDec,
                expectedWechatId = "wxid_cs_av_sil_01",
            )
            assertFalse(backfillRes.ok)
        }

        // 1c. Different resolution (720x1600) proportional check (no device-specific hardcoding)
        run {
            val avTok720 = OcrLineBlock("微", intArrayOf(29, 650, 68, 666), confidence = 0.94f)
            val sampled720 = recognizeSyntheticChatFrame(
                blocks = baseBlocks + avTok720,
                widthPx = 720,
                heightPx = 1600,
                pixelReader = buildRoundedScenePixels(widthPx = 720, heightPx = 1600),
            )
            val eng720 = WeChatLiveReceptionEngine()
            val res720 = eng720.enableFromOcr(
                sampled720, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, res720.status)
            assertEquals(0, res720.newlyQueuedCount)
        }

        // 2. Negative counter-examples with exact debug enum checks
        fun assertSilReject(
            label: String,
            extraBlocks: List<OcrLineBlock>,
            pixels: (Int, Int) -> Int = buildRoundedScenePixels(),
            expectedReason: MediaProbeRejectReason? = null,
            sess: VerifiedContactSession = custSess,
            guard: GuardDecision = guardDec,
        ) {
            val sampled = recognizeSyntheticChatFrame(
                blocks = (if (sess === mgrSess) {
                    listOf(OcrLineBlock("圆角轮廓经理", intArrayOf(380, 55, 620, 110))) + baseBlocks.drop(1)
                } else {
                    baseBlocks
                }) + extraBlocks,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = pixels,
            )
            val eng = WeChatLiveReceptionEngine()
            val res = eng.enableFromOcr(
                sampled, obs, guard, sess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.IDLE, res.status)
            assertEquals(label, 0, res.newlyQueuedCount)
            assertEquals(label, 0, eng.getPendingCount())
            if (com.touchlink.android.BuildConfig.DEBUG && expectedReason != null) {
                assertTrue(
                    "$label expected ${expectedReason.name} got ${res.mediaBoundaryProbeDiag}",
                    res.mediaBoundaryProbeDiag.contains("reason=${expectedReason.name}"),
                )
                assertTrue(
                    "$label unexpected format ${res.mediaBoundaryProbeDiag}",
                    Regex(
                        "^LIVE_MEDIA_PROBE stage=[A-Z0-9_]+ reason=[A-Z0-9_]+ " +
                            "input_bar=[A-Z0-9_]+ input_top=[A-Z0-9_]+ cands=[A-Z0-9_]+ " +
                            "aspect=[A-Z0-9_]+ margin=[A-Z0-9_]+ delivery=[A-Z0-9_]+$"
                    ).matches(res.mediaBoundaryProbeDiag),
                )
                assertFalse(res.mediaBoundaryProbeDiag.contains("圆角轮廓"))
                assertFalse(res.mediaBoundaryProbeDiag.contains("wxid_"))
                assertFalse(res.mediaBoundaryProbeDiag.contains("636"))
            }
        }

        val edgeTok = OcrLineBlock("微", intArrayOf(29, 650, 68, 666), confidence = 0.94f)
        // Missing silhouette conditions -> INNER_NO_SILHOUETTE
        assertSilReject("sharp_rect", listOf(edgeTok), buildRoundedScenePixels(roundedAvatar = false), MediaProbeRejectReason.AVATAR_OCR_INNER_NO_SILHOUETTE)
        assertSilReject("dirty_outer_ring", listOf(edgeTok), buildRoundedScenePixels(dirtyOuterRing = true), MediaProbeRejectReason.AVATAR_OCR_INNER_NO_SILHOUETTE)
        assertSilReject("broken_top_edge", listOf(edgeTok), buildRoundedScenePixels(brokenTopEdge = true), MediaProbeRejectReason.AVATAR_OCR_INNER_NO_SILHOUETTE)
        assertSilReject("solid_rounded_avatar", listOf(edgeTok), buildRoundedScenePixels(solidAvatar = true), MediaProbeRejectReason.AVATAR_OCR_INNER_NO_SILHOUETTE)
        assertSilReject("circle_avatar", listOf(OcrLineBlock("微", intArrayOf(32, 650, 68, 666), confidence = 0.94f)), buildRoundedScenePixels(circleAvatar = true), MediaProbeRejectReason.AVATAR_OCR_INNER_NO_SILHOUETTE)
        assertSilReject("hollow_avatar", listOf(edgeTok), buildRoundedScenePixels(hollowAvatar = true), MediaProbeRejectReason.AVATAR_ISOLATION_OR_FILL)
        assertSilReject("sparse_interior_avatar", listOf(edgeTok), buildRoundedScenePixels(sparseInteriorAvatar = true), MediaProbeRejectReason.AVATAR_OCR_INNER_NO_SILHOUETTE)

        // Large box inside proven rounded silhouette -> AVATAR_OCR_SILHOUETTE_LARGE_BOX
        assertSilReject(
            "silhouette_large_box_inset",
            listOf(OcrLineBlock("大框字", intArrayOf(40, 644, 118, 676), confidence = 0.95f)),
            expectedReason = MediaProbeRejectReason.AVATAR_OCR_SILHOUETTE_LARGE_BOX,
        )
        assertSilReject(
            "silhouette_large_box_edge",
            listOf(OcrLineBlock("大框", intArrayOf(29, 644, 118, 676), confidence = 0.95f)),
            expectedReason = MediaProbeRejectReason.AVATAR_OCR_SILHOUETTE_LARGE_BOX,
        )

        // Cross-out beyond 1-norm rounding, outer touch, long text, risk, bubble evidence, multiple, degenerate
        assertSilReject("cross_left_3", listOf(OcrLineBlock("跨", intArrayOf(26, 650, 68, 666), confidence = 0.94f)), expectedReason = MediaProbeRejectReason.AVATAR_OCR_CROSS_OUT)
        assertSilReject("cross_right_3", listOf(OcrLineBlock("跨", intArrayOf(92, 650, 133, 666), confidence = 0.94f)), expectedReason = MediaProbeRejectReason.AVATAR_OCR_CROSS_OUT)
        assertSilReject("outer_touch", listOf(OcrLineBlock("外", intArrayOf(132, 650, 152, 666), confidence = 0.94f)), expectedReason = MediaProbeRejectReason.AVATAR_OCR_OUTER_TOUCH)
        assertSilReject("long_text", listOf(OcrLineBlock("请问在吗", intArrayOf(29, 650, 75, 666), confidence = 0.94f)), expectedReason = MediaProbeRejectReason.AVATAR_OCR_LONG_TEXT)
        assertSilReject("risk_text", listOf(OcrLineBlock("付\u200B款", intArrayOf(29, 650, 68, 666), confidence = 0.94f)), expectedReason = MediaProbeRejectReason.AVATAR_OCR_RISK)
        assertSilReject(
            "secondary_risk",
            listOf(OcrLineBlock("微", intArrayOf(29, 650, 68, 666), confidence = 0.48f, secondaryText = "转 账", secondaryConfidence = 0.92f)),
            expectedReason = MediaProbeRejectReason.AVATAR_OCR_RISK,
        )
        assertSilReject(
            "bubble_proof",
            listOf(OcrLineBlock("微", intArrayOf(29, 650, 68, 666), confidence = 0.94f, bubbleId = "b1", hasBubbleContainerProof = true)),
            expectedReason = MediaProbeRejectReason.AVATAR_OCR_OVERLAP,
        )
        assertSilReject(
            "multiple_boxes",
            listOf(edgeTok, OcrLineBlock("信", intArrayOf(82, 650, 118, 666), confidence = 0.94f)),
            expectedReason = MediaProbeRejectReason.AVATAR_OCR_MULTIPLE,
        )
        assertSilReject("degenerate_box", listOf(OcrLineBlock("微", intArrayOf(29, 650, 29, 666), confidence = 0.94f)), expectedReason = MediaProbeRejectReason.AVATAR_OCR_INTERNAL)

        // Structural / role / real inbound protections with rounded avatar + edgeTok
        assertSilReject("manager_role", listOf(edgeTok), sess = mgrSess, guard = mgrGuard)
        assertSilReject("real_left_low_conf_above", listOf(edgeTok, OcrLineBlock("客户模糊提问", intArrayOf(175, 420, 520, 465), confidence = 0.42f)))
        assertSilReject("real_left_on_media_row", listOf(edgeTok, OcrLineBlock("真正左侧消息", intArrayOf(175, 700, 410, 745), confidence = 0.95f)))
        assertSilReject("no_input_bar", listOf(edgeTok), buildRoundedScenePixels(noInputBar = true))
        assertSilReject("unexplained_sticker", listOf(edgeTok), buildRoundedScenePixels(stickerBelow = true))
        assertSilReject("extra_media", listOf(edgeTok), buildRoundedScenePixels(extraMediaTop = true))

        // Engine defense-in-depth: forged observation pointing at large/cross/solid samples MUST reject
        run {
            val validSilObs = recognizeSyntheticChatFrame(
                blocks = baseBlocks + edgeTok,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildRoundedScenePixels(),
            ).firstNotNullOf { it.historyMediaBoundaryObservation }
            val forgedSolidSamples = IntArray(48) { avatarColors[0] }
            val forgedSolidObs = validSilObs.copy(avatarInnerSamples = forgedSolidSamples)
            val forgedSolidBlocks = baseBlocks.mapIndexed { i, b ->
                if (i == 0) b.copy(historyMediaBoundaryObservation = forgedSolidObs) else b
            } + edgeTok
            val engSolid = WeChatLiveReceptionEngine()
            assertEquals(
                LiveReceptionStatus.IDLE,
                engSolid.enableFromOcr(
                    forgedSolidBlocks, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )

            val forgedLargeBlk = OcrLineBlock("大框字", intArrayOf(40, 644, 118, 676), confidence = 0.95f)
            val forgedLargeObs = validSilObs.copy(
                ignoredAvatarTextureOcrBoundsNorm = forgedLargeBlk.boundsNorm.copyOf(),
                ignoredAvatarTextureOcrTextHash = WeChatChatBackfillVerifier.sha256TextForMediaBoundary(forgedLargeBlk.text),
            )
            val forgedLargeBlocks = baseBlocks.mapIndexed { i, b ->
                if (i == 0) b.copy(historyMediaBoundaryObservation = forgedLargeObs) else b
            } + forgedLargeBlk
            val engLarge = WeChatLiveReceptionEngine()
            assertEquals(
                LiveReceptionStatus.IDLE,
                engLarge.enableFromOcr(
                    forgedLargeBlocks, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
        }

        // Subsequent stepFromOcr losing silhouette (e.g., turns into sharp rect or dirty outer ring) -> PAUSED LIVE_ANCHOR_LOST
        for (badPixels in listOf(
            buildRoundedScenePixels(roundedAvatar = false),
            buildRoundedScenePixels(dirtyOuterRing = true),
            buildRoundedScenePixels(solidAvatar = true),
        )) {
            val goodBase = recognizeSyntheticChatFrame(
                blocks = baseBlocks + edgeTok,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildRoundedScenePixels(),
            )
            val eng = WeChatLiveReceptionEngine()
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                eng.enableFromOcr(
                    goodBase, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
            val badStep = recognizeSyntheticChatFrame(
                blocks = baseBlocks + edgeTok,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = badPixels,
            )
            val stepRes = eng.stepFromOcr(
                badStep, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 1_000L, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.PAUSED, stepRes.status)
            assertEquals("LIVE_ANCHOR_LOST", stepRes.errorCode)
            assertEquals(0, stepRes.newlyQueuedCount)
        }
    }

    @Test
    fun testDetachedAvatarSatelliteLinesAndRichMultiToneTexture() {
        val (guardDec, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_av_sat_01",
            contactTitle = "附属线客户",
            contactWechatId = "wxid_cust_av_sat_1",
            verificationId = "cv_av_sat_1",
            subscriptionId = "sub_av_sat_1",
            baseTimeMs = 1_767_210_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 996, nowMs = 1_767_210_001_000L)
        val canvas = 0xFFEDEDED.toInt()
        val inputRgb = 0xFFF7F7F7.toInt()
        val dividerGray = 0xFFD9D9D9.toInt()
        val textGray = 0xFF888888.toInt()
        val mediaFill = 0xFF2D6A4F.toInt()
        val mediaStripe = 0xFF52B788.toInt()
        val darkLineRgb = 0xFF1F2937.toInt()

        fun glyphStrokePixel(px: Int, py: Int, rx: Int, ry: Int, rw: Int, rh: Int): Boolean {
            if (px !in rx until (rx + rw) || py !in ry until (ry + rh)) return false
            val gx = px - rx
            val gy = py - ry
            if (gx % 24 >= 16) return false
            return (gy in 4 until (rh - 4)) && ((gx % 6 < 3) || (gy % 10 < 3))
        }

        fun inRoundedSquare(px: Int, py: Int, l: Int, t: Int, r: Int, b: Int, radius: Int): Boolean {
            if (px !in l..r || py !in t..b) return false
            if (radius <= 0) return true
            val dx = when {
                px < l + radius -> (l + radius) - px
                px > r - radius -> px - (r - radius)
                else -> 0
            }
            val dy = when {
                py < t + radius -> (t + radius) - py
                py > b - radius -> py - (b - radius)
                else -> 0
            }
            if (dx == 0 || dy == 0) return true
            return dx * dx + dy * dy <= radius * radius
        }

        fun richFormulaRgb(dx: Int, dy: Int): Int {
            val r = (dx * 3 + dy * 7) % 185 + 20
            val g = (dx * 2 + dy * 4) % 177 + 30
            val b = (dx * 19 + dy * 11) % 196 + 25
            return (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
        }

        fun buildScenePixels(
            shiftUpPx: Int = 0,
            richFormulaAvatar: Boolean = true,
            solidAvatarWithMinorNoise: Int = 0,
            leftLine: Pair<Int, Int>? = null, // dist to len (or yStart..yEnd if custom)
            rightLine: Pair<Int, Int>? = null,
            topLine: Pair<Int, Int>? = null,
            bottomLine: Pair<Int, Int>? = null,
            leftRightSpanRange: IntRange? = null,
            newMsgAvatar: SyntheticRect? = null,
            newMsgBubble: SyntheticRect? = null,
        ): (Int, Int) -> Int {
            val avL = 32
            val avR = 140
            val avT = 1512 - shiftUpPx
            val avB = 1620 - shiftUpPx
            val mdL = 171
            val mdR = 470
            val mdT = avT
            val mdB = 2050 - shiftUpPx
            val trX = 384
            val trW = 310
            val trY = 2096 - shiftUpPx
            val trH = 37
            val inputTopPx = 2180
            val palette = intArrayOf(0xFF3A7BD5.toInt(), 0xFF2B5EA8.toInt(), 0xFFF4A261.toInt())
            return { px, py ->
                val dx = px - avL
                val dy = py - avT
                val hitLeftLine = leftLine != null &&
                    dx in (-leftLine.first)..-2 &&
                    dy in (leftRightSpanRange ?: ((54 - leftLine.second / 2)..(54 + leftLine.second / 2)))
                val hitRightLine = rightLine != null &&
                    dx in 110..(108 + rightLine.first) &&
                    dy in (leftRightSpanRange ?: ((54 - rightLine.second / 2)..(54 + rightLine.second / 2)))
                val hitTopLine = topLine != null &&
                    dy in (-topLine.first)..-2 &&
                    dx in (54 - topLine.second / 2)..(54 + topLine.second / 2)
                val hitBottomLine = bottomLine != null &&
                    dy in 110..(108 + bottomLine.first) &&
                    dx in (54 - bottomLine.second / 2)..(54 + bottomLine.second / 2)
                when {
                    py in (inputTopPx - 4) until inputTopPx -> dividerGray
                    py >= inputTopPx -> inputRgb
                    hitLeftLine || hitRightLine || hitTopLine || hitBottomLine -> darkLineRgb
                    inRoundedSquare(px, py, avL, avT, avR, avB, 14) -> when {
                        solidAvatarWithMinorNoise > 0 -> {
                            when {
                                dx == 20 && dy == 20 -> 0xFF1F2937.toInt()
                                solidAvatarWithMinorNoise >= 2 && dx == 54 && dy == 54 -> 0xFFF4A261.toInt()
                                solidAvatarWithMinorNoise >= 3 && dx == 84 && dy == 84 -> 0xFF10B981.toInt()
                                else -> palette[0]
                            }
                        }
                        richFormulaAvatar -> richFormulaRgb(dx, dy)
                        else -> palette[((dx / 6) + (dy / 6)) % palette.size]
                    }
                    px in mdL..mdR && py in mdT..mdB ->
                        if ((px - mdL) % 24 < 12) mediaFill else mediaStripe
                    newMsgAvatar != null && newMsgAvatar.contains(px, py) -> newMsgAvatar.colorAt(px, py)
                    newMsgBubble != null && newMsgBubble.contains(px, py) -> newMsgBubble.colorAt(px, py)
                    glyphStrokePixel(px, py, trX, trY, trW, trH) -> textGray
                    else -> canvas
                }
            }
        }

        val trailingText = "长按图片可保存"
        val baseBlocks = listOf(
            OcrLineBlock("附属线客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock(trailingText, intArrayOf(356, 882, 642, 898), confidence = 0.93f),
        )

        // 1. Positive high-richness multi-tone r=14 rounded avatar with edge-touching "云" [31,650,68,666]
        run {
            val yunBlk = OcrLineBlock("云", intArrayOf(31, 650, 68, 666), confidence = 0.94f)
            val sampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks + yunBlk,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildScenePixels(richFormulaAvatar = true),
            )
            val obsDet = sampled.firstNotNullOfOrNull { it.historyMediaBoundaryObservation }
            assertNotNull("rich_formula_yun", obsDet)
            assertEquals(HistoryMediaBoundaryStatus.UNIQUE_COMPLETE, obsDet!!.status)
            assertTrue("rich_formula_yun proof", obsDet.hasValidRoundedAvatarSilhouetteProof())

            val eng = WeChatLiveReceptionEngine()
            val baseRes = eng.enableFromOcr(
                sampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, baseRes.status)
            assertEquals(0, baseRes.newlyQueuedCount)

            val stationary = eng.stepFromOcr(
                sampled, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 1_000L, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, stationary.status)
            assertEquals(0, stationary.newlyQueuedCount)

            val shiftUpPx = 240
            val shiftNorm = (shiftUpPx * 1000) / 2376
            val stepBlocks = listOf(
                OcrLineBlock("附属线客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 350 - shiftNorm, 845, 395 - shiftNorm), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560 - shiftNorm, 560, 595 - shiftNorm), confidence = 0.96f),
                OcrLineBlock("云", intArrayOf(31, 650 - shiftNorm, 68, 666 - shiftNorm), confidence = 0.94f),
                OcrLineBlock(trailingText, intArrayOf(356, 882 - shiftNorm, 642, 898 - shiftNorm), confidence = 0.93f),
                OcrLineBlock("发个定位看看", intArrayOf(180, 845, 520, 882), confidence = 0.96f),
            )
            val stepSampled = recognizeSyntheticChatFrame(
                blocks = stepBlocks,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = buildScenePixels(
                    shiftUpPx = shiftUpPx,
                    richFormulaAvatar = true,
                    newMsgAvatar = SyntheticRect(32, 1980, 109, 109, 0xFF3A7BD5.toInt(), 0xFF2B5EA8.toInt()),
                    newMsgBubble = SyntheticRect(171, 1980, 420, 120, 0xFFFFFFFF.toInt()),
                ),
            )
            val stepRes = eng.stepFromOcr(
                stepSampled, obs.copy(nowMs = obs.nowMs + 2_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 2_000L, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, stepRes.status)
            assertEquals(1, stepRes.newlyQueuedCount)
            assertEquals("发个定位看看", eng.peekNextPending()?.contentText)

            val backfillRes = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                ocrBlocks = sampled,
                targetCustomerName = "附属线客户",
                guardDecision = guardDec,
                expectedWechatId = "wxid_cs_av_sat_01",
            )
            assertFalse(backfillRes.ok)
        }

        fun assertRejected(
            label: String,
            extraBlocks: List<OcrLineBlock>,
            pixels: (Int, Int) -> Int,
            expectedReason: MediaProbeRejectReason? = null,
        ) {
            val sampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks + extraBlocks,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = pixels,
            )
            val eng = WeChatLiveReceptionEngine()
            val res = eng.enableFromOcr(
                sampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.IDLE, res.status)
            assertEquals(label, 0, res.newlyQueuedCount)
            assertEquals(label, 0, eng.getPendingCount())
            if (com.touchlink.android.BuildConfig.DEBUG && expectedReason != null) {
                assertTrue(
                    "$label expected ${expectedReason.name} got ${res.mediaBoundaryProbeDiag}",
                    res.mediaBoundaryProbeDiag.contains("reason=${expectedReason.name}"),
                )
            }
        }

        // Solid avatar with 1..3 minor noise pixels MUST still reject
        for (noiseCount in 1..3) {
            assertRejected(
                "solid_noise_$noiseCount",
                listOf(OcrLineBlock("云", intArrayOf(31, 650, 68, 666), confidence = 0.94f)),
                buildScenePixels(solidAvatarWithMinorNoise = noiseCount),
                MediaProbeRejectReason.AVATAR_OCR_INNER_NO_SILHOUETTE,
            )
        }

        // 2. All 36 detached-line counterexamples (4 sides x dist {3,4,5} x len {26,50,84}) MUST reject
        val dists = listOf(3, 4, 5)
        val lens = listOf(26, 50, 84)
        for (dist in dists) {
            for (len in lens) {
                assertRejected(
                    "left_d${dist}_l${len}",
                    listOf(OcrLineBlock("云", intArrayOf(30, 650, 68, 666), confidence = 0.94f)),
                    buildScenePixels(leftLine = dist to len),
                    MediaProbeRejectReason.AVATAR_OCR_INNER_NO_SILHOUETTE,
                )
                assertRejected(
                    "right_d${dist}_l${len}",
                    listOf(OcrLineBlock("云", intArrayOf(82, 650, 129, 666), confidence = 0.94f)),
                    buildScenePixels(rightLine = dist to len),
                    MediaProbeRejectReason.AVATAR_OCR_INNER_NO_SILHOUETTE,
                )
                assertRejected(
                    "top_d${dist}_l${len}",
                    listOf(OcrLineBlock("云", intArrayOf(48, 637, 89, 650), confidence = 0.94f)),
                    buildScenePixels(topLine = dist to len),
                    MediaProbeRejectReason.AVATAR_OCR_INNER_NO_SILHOUETTE,
                )
                assertRejected(
                    "bottom_d${dist}_l${len}",
                    listOf(OcrLineBlock("云", intArrayOf(48, 666, 89, 681), confidence = 0.94f)),
                    buildScenePixels(bottomLine = dist to len),
                    MediaProbeRejectReason.AVATAR_OCR_INNER_NO_SILHOUETTE,
                )
            }
        }

        // Double-sided detached lines [31,650,68,666] with left+right 2..4px (dist=4) y=20..70
        assertRejected(
            "double_side_left_right",
            listOf(OcrLineBlock("云", intArrayOf(31, 650, 68, 666), confidence = 0.94f)),
            buildScenePixels(leftLine = 4 to 50, rightLine = 4 to 50, leftRightSpanRange = 20..70),
            MediaProbeRejectReason.AVATAR_OCR_INNER_NO_SILHOUETTE,
        )

        // Strictly-inset OCR with detached line (both absorbed & unabsorbed) MUST also reject before allowing texture
        val insetBlk = OcrLineBlock("云", intArrayOf(57, 652, 85, 666), confidence = 0.94f)
        assertRejected(
            "inset_with_absorbed_line",
            listOf(insetBlk),
            buildScenePixels(leftLine = 4 to 50),
            MediaProbeRejectReason.AVATAR_ISOLATION_OR_FILL,
        )
        assertRejected(
            "inset_with_unabsorbed_line",
            listOf(insetBlk),
            buildScenePixels(leftLine = 3 to 26),
            MediaProbeRejectReason.AVATAR_ISOLATION_OR_FILL,
        )

        // Risk / bubble / cross-out / multiple precedence MUST stay intact when detached lines exist
        val linePixels = buildScenePixels(leftLine = 4 to 50)
        assertRejected(
            "detached_line_risk",
            listOf(OcrLineBlock("验证码", intArrayOf(30, 650, 68, 666), confidence = 0.94f)),
            linePixels,
            MediaProbeRejectReason.AVATAR_OCR_RISK,
        )
        assertRejected(
            "detached_line_bubble",
            listOf(OcrLineBlock("云", intArrayOf(30, 650, 68, 666), confidence = 0.94f, bubbleId = "b1", hasBubbleContainerProof = true)),
            linePixels,
            MediaProbeRejectReason.AVATAR_OCR_OVERLAP,
        )
        assertRejected(
            "detached_line_cross_left",
            listOf(OcrLineBlock("云", intArrayOf(26, 650, 68, 666), confidence = 0.94f)),
            linePixels,
            MediaProbeRejectReason.AVATAR_OCR_CROSS_OUT,
        )
        assertRejected(
            "detached_line_cross_top",
            listOf(OcrLineBlock("云", intArrayOf(48, 633, 89, 650), confidence = 0.94f)),
            buildScenePixels(topLine = 4 to 50),
            MediaProbeRejectReason.AVATAR_OCR_CROSS_OUT,
        )
        assertRejected(
            "detached_line_multiple",
            listOf(
                OcrLineBlock("云", intArrayOf(30, 650, 68, 666), confidence = 0.94f),
                OcrLineBlock("甲", intArrayOf(82, 650, 118, 666), confidence = 0.94f),
            ),
            linePixels,
            MediaProbeRejectReason.AVATAR_OCR_MULTIPLE,
        )

        // No-collision baseline MUST stay unaffected when there is no OCR block on avatar
        run {
            val noCollSampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = linePixels,
            )
            val eng = WeChatLiveReceptionEngine()
            val res = eng.enableFromOcr(
                noCollSampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, res.status)
            assertEquals(0, res.newlyQueuedCount)
        }
    }

    @Test
    fun testFullAvatarOversizeOcrRecoveryWithNaturalTextureAndStrictRejections() {
        val (guardDec, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_av_full_01",
            contactTitle = "整框自然纹理客户",
            contactWechatId = "wxid_cust_av_full_1",
            verificationId = "cv_av_full_1",
            subscriptionId = "sub_av_full_1",
            baseTimeMs = 1_767_220_000_000L,
        )
        val (mgrGuard, mgrSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.MANAGER,
            primaryWechatId = "wxid_cs_av_full_01",
            contactTitle = "整框自然纹理经理",
            contactWechatId = "wxid_mgr_av_full_1",
            verificationId = "cv_av_full_mgr_1",
            subscriptionId = "sub_av_full_1",
            baseTimeMs = 1_767_220_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 997, nowMs = 1_767_220_001_000L)
        val canvas = 0xFFEDEDED.toInt()
        val inputRgb = 0xFFF7F7F7.toInt()
        val dividerGray = 0xFFD9D9D9.toInt()
        val textGray = 0xFF888888.toInt()
        val mediaFill = 0xFF2D6A4F.toInt()
        val mediaStripe = 0xFF52B788.toInt()

        fun mkRgb(r: Int, g: Int, b: Int): Int =
            (0xFF shl 24) or ((r.coerceIn(0, 255) and 0xFF) shl 16) or ((g.coerceIn(0, 255) and 0xFF) shl 8) or (b.coerceIn(0, 255) and 0xFF)

        fun glyphStrokePixel(px: Int, py: Int, rx: Int, ry: Int, rw: Int, rh: Int): Boolean {
            if (px !in rx until (rx + rw) || py !in ry until (ry + rh)) return false
            val gx = px - rx
            val gy = py - ry
            if (gx % 24 >= 16) return false
            return (gy in 4 until (rh - 4)) && ((gx % 6 < 3) || (gy % 10 < 3))
        }

        fun inRoundedSquare(px: Int, py: Int, l: Int, t: Int, r: Int, b: Int, radius: Int): Boolean {
            if (px !in l..r || py !in t..b) return false
            if (radius <= 0) return true
            val dx = when {
                px < l + radius -> (l + radius) - px
                px > r - radius -> px - (r - radius)
                else -> 0
            }
            val dy = when {
                py < t + radius -> (t + radius) - py
                py > b - radius -> py - (b - radius)
                else -> 0
            }
            if (dx == 0 || dy == 0) return true
            return dx * dx + dy * dy <= radius * radius
        }

        fun naturalPortraitRgb(dx: Int, dy: Int, size: Int): Int {
            val sx = (dx * 109.0) / size.coerceAtLeast(1)
            val sy = (dy * 109.0) / size.coerceAtLeast(1)
            val hash = ((dx * 73 + dy * 139) xor (dx * 19 - dy * 47))
            val nr = ((hash and 7) - 3)
            val ng = (((hash shr 3) and 7) - 3)
            val nb = (((hash shr 6) and 7) - 3)
            var r = 190.0 + 22.0 * kotlin.math.sin(sx * 0.08 + sy * 0.05) + nr
            var g = 198.0 + 20.0 * kotlin.math.cos(sy * 0.07) + ng
            var b = 208.0 + 18.0 * kotlin.math.sin(sx * 0.05) + nb
            if (sy > 72.0 && kotlin.math.abs(sx - 54.0) < 42.0) {
                r = 45.0 + 18.0 * kotlin.math.sin(sx * 0.2) + nr
                g = 75.0 + 16.0 * kotlin.math.cos(sy * 0.2) + ng
                b = 120.0 + 20.0 * kotlin.math.sin(sx * 0.15) + nb
            }
            val dFace = kotlin.math.hypot((sx - 54.0) * 1.1, sy - 46.0)
            if (dFace < 28.0) {
                r = 220.0 - dFace * 1.1 + nr
                g = 175.0 - dFace * 1.0 + ng
                b = 148.0 - dFace * 0.9 + nb
                if (sy < 35.0 + 4.0 * kotlin.math.sin(sx * 0.25)) {
                    r = 42.0 + 12.0 * kotlin.math.sin(sx * 0.4) + nr
                    g = 32.0 + ng
                    b = 28.0 + nb
                }
                if (kotlin.math.hypot(sx - 44.0, sy - 44.0) < 4.0 || kotlin.math.hypot(sx - 64.0, sy - 44.0) < 4.0) {
                    r = 25.0 + nr
                    g = 22.0 + ng
                    b = 22.0 + nb
                }
            }
            return mkRgb(r.toInt(), g.toInt(), b.toInt())
        }

        fun buildFullBoxScenePixels(
            widthPx: Int = 1080,
            heightPx: Int = 2400,
            shiftUpPx: Int = 0,
            avatarFillMode: String = "natural_portrait",
            roundedAvatar: Boolean = true,
            dirtyOuterRing: Boolean = false,
            brokenTopEdge: Boolean = false,
            detachedLeftLine: Boolean = false,
            detachedRightLine: Boolean = false,
            noInputBar: Boolean = false,
            extraMediaTop: Boolean = false,
            stickerBelow: Boolean = false,
            newMsgAvatar: SyntheticRect? = null,
            newMsgBubble: SyntheticRect? = null,
        ): (Int, Int) -> Int {
            val scaleX = widthPx / 1080.0
            val scaleY = heightPx / 2400.0
            val avL = (32 * scaleX).toInt()
            val avSize = (109 * scaleX).toInt()
            val avR = avL + avSize - 1
            val avT = (1512 * scaleY).toInt() - shiftUpPx
            val avB = avT + avSize - 1
            val cornerR = if (roundedAvatar) maxOf(6, (avSize * 13) / 100) else 0
            val mdL = (171 * scaleX).toInt()
            val mdR = (470 * scaleX).toInt()
            val mdT = avT
            val mdB = (2050 * scaleY).toInt() - shiftUpPx
            val trX = (384 * scaleX).toInt()
            val trW = (310 * scaleX).toInt()
            val trY = (2096 * scaleY).toInt() - shiftUpPx
            val trH = maxOf(20, (37 * scaleY).toInt())
            val inputTopPx = (2200 * scaleY).toInt() // 916 norm -> B905_965
            val pal3 = intArrayOf(0xFF3A7BD5.toInt(), 0xFF2B5EA8.toInt(), 0xFFF4A261.toInt())
            val pal6 = intArrayOf(0xFF3A7BD5.toInt(), 0xFF2B5EA8.toInt(), 0xFFF4A261.toInt(), 0xFFE76F51.toInt(), 0xFF2A9D8F.toInt(), 0xFFE9C46A.toInt())
            return { px, py ->
                val dx = px - avL
                val dy = py - avT
                when {
                    !noInputBar && py in (inputTopPx - 4) until inputTopPx -> dividerGray
                    !noInputBar && py >= inputTopPx -> inputRgb
                    extraMediaTop && inRoundedSquare(px, py, avL, (980 * scaleY).toInt(), avR, (980 * scaleY).toInt() + avSize - 1, cornerR) ->
                        naturalPortraitRgb(dx, py - (980 * scaleY).toInt(), avSize)
                    extraMediaTop && px in mdL..mdR && py in (980 * scaleY).toInt()..(1300 * scaleY).toInt() ->
                        if ((px - mdL) % 24 < 12) mediaFill else mediaStripe
                    detachedLeftLine && dx in -5..-3 && dy in 25..75 -> 0xFF1F2937.toInt()
                    detachedRightLine && dx in 111..113 && dy in 25..75 -> 0xFF1F2937.toInt()
                    dirtyOuterRing && px in (avR + 3)..(avR + 5) && py in (avT + 30)..(avT + 42) -> 0xFF1F2937.toInt()
                    brokenTopEdge && py in avT..(avT + 2) && px in (avL + avSize / 3)..(avL + (avSize * 2) / 3) -> canvas
                    inRoundedSquare(px, py, avL, avT, avR, avB, cornerR) -> when (avatarFillMode) {
                        "solid" -> pal3[0]
                        "two_tone_text" -> {
                            val isStroke = kotlin.math.abs(dx - 32) <= 3 && dy in 24..84 ||
                                kotlin.math.abs(dy - 54) <= 3 && dx in 18..48 ||
                                kotlin.math.abs(dx - 75) <= 3 && dy in 24..84 ||
                                kotlin.math.abs(dy - 34) <= 3 && dx in 58..92 ||
                                kotlin.math.abs(dy - 74) <= 3 && dx in 58..92
                            if (isStroke) 0xFFFFFFFF.toInt() else pal3[0]
                        }
                        "checkerboard_3col" -> pal3[((dx / 6) + (dy / 6)) % pal3.size]
                        "checkerboard_6col" -> pal6[((dx / 8) + (dy / 8)) % pal6.size]
                        "linear_grad" -> mkRgb(30 + dx * 2, 80 + (dy * 3) / 2, 220 - (dx * 6) / 5)
                        "radial_grad" -> {
                            val dist = kotlin.math.hypot((dx - avSize / 2).toDouble(), (dy - avSize / 2).toDouble())
                            mkRgb((240 - dist * 3).toInt(), (100 + dist * 1.5).toInt(), 80 + dy)
                        }
                        "grad_plus_text" -> {
                            val isStroke = kotlin.math.abs(dx - 32) <= 3 && dy in 24..84 ||
                                kotlin.math.abs(dy - 54) <= 3 && dx in 18..48 ||
                                kotlin.math.abs(dx - 75) <= 3 && dy in 24..84 ||
                                kotlin.math.abs(dy - 34) <= 3 && dx in 58..92 ||
                                kotlin.math.abs(dy - 74) <= 3 && dx in 58..92
                            if (isStroke) 0xFF151515.toInt() else mkRgb(30 + dx * 2, 80 + (dy * 3) / 2, 220 - (dx * 6) / 5)
                        }
                        "multicolor_text_grad" -> when {
                            kotlin.math.abs(dx - 25) <= 4 && dy in 20..88 -> 0xFFD62828.toInt()
                            kotlin.math.abs(dx - 54) <= 4 && dy in 20..88 -> 0xFF003049.toInt()
                            kotlin.math.abs(dx - 82) <= 4 && dy in 20..88 -> 0xFF2A9D8F.toInt()
                            kotlin.math.abs(dy - 54) <= 4 && dx in 20..88 -> 0xFFF77F00.toInt()
                            else -> mkRgb(40 + (dx * 9) / 5, 90 + (dy * 13) / 10, 210 - (dx * 11) / 10)
                        }
                        "grayscale" -> {
                            val v = (120.0 + 40.0 * kotlin.math.sin(dx * 0.15) * kotlin.math.cos(dy * 0.12) +
                                30.0 * kotlin.math.sin(dx * 0.3 + dy * 0.2)).toInt()
                            mkRgb(v, v, v)
                        }
                        "half_solid_half_photo" -> {
                            if (dy < avSize / 2) pal3[0] else naturalPortraitRgb(dx, dy, avSize)
                        }
                        else -> naturalPortraitRgb(dx, dy, avSize)
                    }
                    px in mdL..mdR && py in mdT..mdB ->
                        if ((px - mdL) % 24 < 12) mediaFill else mediaStripe
                    newMsgAvatar != null && newMsgAvatar.contains(px, py) -> newMsgAvatar.colorAt(px, py)
                    newMsgBubble != null && newMsgBubble.contains(px, py) -> newMsgBubble.colorAt(px, py)
                    stickerBelow && px in (620 * scaleX).toInt()..(730 * scaleX).toInt() &&
                        py in (2070 * scaleY).toInt()..(2155 * scaleY).toInt() -> 0xFFE67E22.toInt()
                    glyphStrokePixel(px, py, trX, trY, trW, trH) -> textGray
                    else -> canvas
                }
            }
        }

        val trailingText = "长按图片可保存"
        val baseBlocks = listOf(
            OcrLineBlock("整框自然纹理客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock(trailingText, intArrayOf(356, 873, 642, 889), confidence = 0.93f),
        )
        // Avatar norm at 1080x2400 is [29, 630, 130, 675]; full-avatar OCR box covers the whole avatar strictly inside bounds.
        val fullAvatarBoxHigh = OcrLineBlock("微", intArrayOf(29, 630, 130, 675), confidence = 0.94f)
        val fullAvatarBoxLow = OcrLineBlock("晴", intArrayOf(29, 630, 130, 675), confidence = 0.48f)

        // 1. Positive E2E: 1080x2400 PORTRAIT_TALL PIXEL_ONLY B905_965 + full-avatar OCR box (high & low conf)
        for ((label, avBlk) in listOf("full_box_high_conf" to fullAvatarBoxHigh, "full_box_low_conf" to fullAvatarBoxLow)) {
            val sampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks + avBlk,
                widthPx = 1080,
                heightPx = 2400,
                pixelReader = buildFullBoxScenePixels(),
            )
            val obsDet = sampled.firstNotNullOfOrNull { it.historyMediaBoundaryObservation }
            assertNotNull(label, obsDet)
            assertEquals(label, HistoryMediaBoundaryStatus.UNIQUE_COMPLETE, obsDet!!.status)
            assertEquals(label, listOf(29, 630, 130, 675), obsDet.avatarBoundsNorm.toList())
            assertTrue(label, obsDet.hasValidOversizeNaturalAvatarSilhouetteProof())
            assertTrue(label, obsDet.hasValidRoundedAvatarSilhouetteProof())

            val eng = WeChatLiveReceptionEngine()
            val baseRes = eng.enableFromOcr(
                ocrBlocks = sampled,
                input = obs,
                guardDecision = guardDec,
                contactSession = custSess,
                wsOnline = true,
                screenUnlocked = true,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.ACTIVE, baseRes.status)
            assertEquals(label, 0, baseRes.newlyQueuedCount)
            assertEquals(label, 0, eng.getPendingCount())
            assertEquals(label, "", baseRes.mediaBoundaryProbeDiag)

            val stationary = eng.stepFromOcr(
                ocrBlocks = sampled,
                input = obs.copy(nowMs = obs.nowMs + 1_000L),
                guardDecision = guardDec,
                contactSession = custSess,
                wsOnline = true,
                screenUnlocked = true,
                nowMs = obs.nowMs + 1_000L,
                explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.ACTIVE, stationary.status)
            assertEquals(label, 0, stationary.newlyQueuedCount)

            val shiftUpPx = 240
            val shiftNorm = (shiftUpPx * 1000) / 2400 // 100
            val stepBlocks = listOf(
                OcrLineBlock("整框自然纹理客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 350 - shiftNorm, 845, 395 - shiftNorm), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560 - shiftNorm, 560, 595 - shiftNorm), confidence = 0.96f),
                avBlk.copy(boundsNorm = intArrayOf(29, 630 - shiftNorm, 130, 675 - shiftNorm)),
                OcrLineBlock(trailingText, intArrayOf(356, 873 - shiftNorm, 642, 889 - shiftNorm), confidence = 0.93f),
                OcrLineBlock("请发报价单", intArrayOf(180, 845, 520, 875), confidence = 0.96f),
            )
            val stepSampled = recognizeSyntheticChatFrame(
                blocks = stepBlocks,
                widthPx = 1080,
                heightPx = 2400,
                pixelReader = buildFullBoxScenePixels(
                    shiftUpPx = shiftUpPx,
                    newMsgAvatar = SyntheticRect(32, 2000, 109, 109, 0xFF3A7BD5.toInt(), 0xFF2B5EA8.toInt()),
                    newMsgBubble = SyntheticRect(171, 2000, 420, 120, 0xFFFFFFFF.toInt()),
                ),
            )
            val stepRes = eng.stepFromOcr(
                ocrBlocks = stepSampled,
                input = obs.copy(nowMs = obs.nowMs + 2_000L),
                guardDecision = guardDec,
                contactSession = custSess,
                wsOnline = true,
                screenUnlocked = true,
                nowMs = obs.nowMs + 2_000L,
                explicitOneTimeUserConsent = true,
            )
            val stepObs = stepSampled.firstNotNullOfOrNull { it.historyMediaBoundaryObservation }
            assertEquals(
                "$label step err=${stepRes.errorCode} msg=${stepRes.messageZh} obs=${stepObs?.status}/${stepObs?.rejectReasonCode}/${stepObs?.baselineProbe}",
                LiveReceptionStatus.ACTIVE,
                stepRes.status,
            )
            assertEquals(label, 1, stepRes.newlyQueuedCount)
            assertEquals(label, "请发报价单", eng.peekNextPending()?.contentText)

            val backfillRes = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                ocrBlocks = sampled,
                targetCustomerName = "整框自然纹理客户",
                guardDecision = guardDec,
                expectedWechatId = "wxid_cs_av_full_01",
            )
            assertFalse(label, backfillRes.ok)
        }

        // 1b. Different resolution (720x1600) proportional positive check + frame2 without avatar OCR stays ACTIVE
        run {
            val fullBox720 = OcrLineBlock("微", intArrayOf(29, 630, 129, 675), confidence = 0.94f)
            val sampled720 = recognizeSyntheticChatFrame(
                blocks = baseBlocks + fullBox720,
                widthPx = 720,
                heightPx = 1600,
                pixelReader = buildFullBoxScenePixels(widthPx = 720, heightPx = 1600),
            )
            val eng720 = WeChatLiveReceptionEngine()
            val res720 = eng720.enableFromOcr(
                sampled720, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, res720.status)
            assertEquals(0, res720.newlyQueuedCount)

            val stepNoBox720 = recognizeSyntheticChatFrame(
                blocks = baseBlocks,
                widthPx = 720,
                heightPx = 1600,
                pixelReader = buildFullBoxScenePixels(widthPx = 720, heightPx = 1600),
            )
            val stepRes720 = eng720.stepFromOcr(
                stepNoBox720, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 1_000L, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, stepRes720.status)
        }

        // 2. Negative counterexamples with sanitized enum assertions
        fun assertFullBoxReject(
            label: String,
            extraBlocks: List<OcrLineBlock>,
            pixels: (Int, Int) -> Int = buildFullBoxScenePixels(),
            expectedReason: MediaProbeRejectReason? = null,
            sess: VerifiedContactSession = custSess,
            guard: GuardDecision = guardDec,
        ) {
            val sampled = recognizeSyntheticChatFrame(
                blocks = (if (sess === mgrSess) {
                    listOf(OcrLineBlock("整框自然纹理经理", intArrayOf(380, 55, 620, 110))) + baseBlocks.drop(1)
                } else {
                    baseBlocks
                }) + extraBlocks,
                widthPx = 1080,
                heightPx = 2400,
                pixelReader = pixels,
            )
            val eng = WeChatLiveReceptionEngine()
            val res = eng.enableFromOcr(
                sampled, obs, guard, sess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.IDLE, res.status)
            assertEquals(label, 0, res.newlyQueuedCount)
            assertEquals(label, 0, eng.getPendingCount())
            if (com.touchlink.android.BuildConfig.DEBUG && expectedReason != null) {
                assertTrue(
                    "$label expected ${expectedReason.name} got ${res.mediaBoundaryProbeDiag}",
                    res.mediaBoundaryProbeDiag.contains("reason=${expectedReason.name}"),
                )
                assertTrue(
                    "$label unexpected probe format ${res.mediaBoundaryProbeDiag}",
                    Regex(
                        "^LIVE_MEDIA_PROBE stage=[A-Z0-9_]+ reason=[A-Z0-9_]+ " +
                            "input_bar=[A-Z0-9_]+ input_top=[A-Z0-9_]+ cands=[A-Z0-9_]+ " +
                            "aspect=[A-Z0-9_]+ margin=[A-Z0-9_]+ delivery=[A-Z0-9_]+$"
                    ).matches(res.mediaBoundaryProbeDiag),
                )
                assertFalse(res.mediaBoundaryProbeDiag.contains("整框自然纹理"))
                assertFalse(res.mediaBoundaryProbeDiag.contains("wxid_"))
                assertFalse(res.mediaBoundaryProbeDiag.contains("630"))
            }
        }

        // Strict containment: 1-norm protrusion on any side MUST reject as AVATAR_OCR_CROSS_OUT
        assertFullBoxReject("cross_left_1norm", listOf(OcrLineBlock("微", intArrayOf(28, 630, 130, 675), confidence = 0.94f)), expectedReason = MediaProbeRejectReason.AVATAR_OCR_CROSS_OUT)
        assertFullBoxReject("cross_right_1norm", listOf(OcrLineBlock("微", intArrayOf(29, 630, 131, 675), confidence = 0.94f)), expectedReason = MediaProbeRejectReason.AVATAR_OCR_CROSS_OUT)
        assertFullBoxReject("cross_top_1norm", listOf(OcrLineBlock("微", intArrayOf(29, 629, 130, 675), confidence = 0.94f)), expectedReason = MediaProbeRejectReason.AVATAR_OCR_CROSS_OUT)
        assertFullBoxReject("cross_bot_1norm", listOf(OcrLineBlock("微", intArrayOf(29, 630, 130, 676), confidence = 0.94f)), expectedReason = MediaProbeRejectReason.AVATAR_OCR_CROSS_OUT)

        // Low-texture / synthetic patterns with full-avatar OCR box MUST reject as AVATAR_OCR_SILHOUETTE_LOW_TEXTURE
        for (mode in listOf(
            "solid",
            "two_tone_text",
            "checkerboard_3col",
            "checkerboard_6col",
            "linear_grad",
            "radial_grad",
            "grad_plus_text",
            "multicolor_text_grad",
            "grayscale",
            "half_solid_half_photo",
        )) {
            assertFullBoxReject(
                "low_tex_$mode",
                listOf(fullAvatarBoxHigh),
                buildFullBoxScenePixels(avatarFillMode = mode),
                MediaProbeRejectReason.AVATAR_OCR_SILHOUETTE_LOW_TEXTURE,
            )
        }

        // Non-rounded / dirty outer ring / broken edge / detached satellite line MUST reject
        assertFullBoxReject("sharp_rect_full_box", listOf(fullAvatarBoxHigh), buildFullBoxScenePixels(roundedAvatar = false), MediaProbeRejectReason.AVATAR_OCR_EDGE_OVERSIZE)
        assertFullBoxReject("dirty_outer_ring_full_box", listOf(fullAvatarBoxHigh), buildFullBoxScenePixels(dirtyOuterRing = true), MediaProbeRejectReason.AVATAR_OCR_EDGE_OVERSIZE)
        assertFullBoxReject("broken_top_edge_full_box", listOf(fullAvatarBoxHigh), buildFullBoxScenePixels(brokenTopEdge = true), MediaProbeRejectReason.AVATAR_OCR_EDGE_OVERSIZE)
        assertFullBoxReject("detached_left_line_full_box", listOf(fullAvatarBoxHigh), buildFullBoxScenePixels(detachedLeftLine = true), MediaProbeRejectReason.AVATAR_ISOLATION_OR_FILL)
        assertFullBoxReject("detached_right_line_full_box", listOf(fullAvatarBoxHigh), buildFullBoxScenePixels(detachedRightLine = true), MediaProbeRejectReason.AVATAR_OCR_EDGE_OVERSIZE)

        // Risk / secondary OCR / bubble evidence / multiple boxes / long text MUST reject
        assertFullBoxReject("risk_full_box", listOf(OcrLineBlock("验证码", intArrayOf(29, 630, 130, 675), confidence = 0.94f)), expectedReason = MediaProbeRejectReason.AVATAR_OCR_RISK)
        assertFullBoxReject(
            "secondary_risk_full_box",
            listOf(OcrLineBlock("微", intArrayOf(29, 630, 130, 675), confidence = 0.48f, secondaryText = "转 账", secondaryConfidence = 0.92f)),
            expectedReason = MediaProbeRejectReason.AVATAR_OCR_RISK,
        )
        assertFullBoxReject(
            "secondary_long_full_box",
            listOf(OcrLineBlock("微", intArrayOf(29, 630, 130, 675), confidence = 0.48f, secondaryText = "请问在吗", secondaryConfidence = 0.92f)),
            expectedReason = MediaProbeRejectReason.AVATAR_OCR_LONG_TEXT,
        )
        assertFullBoxReject(
            "bubble_proof_full_box",
            listOf(OcrLineBlock("微", intArrayOf(29, 630, 130, 675), confidence = 0.94f, bubbleId = "b1", hasBubbleContainerProof = true)),
            expectedReason = MediaProbeRejectReason.AVATAR_OCR_OVERLAP,
        )
        assertFullBoxReject(
            "multiple_boxes_full_box",
            listOf(fullAvatarBoxHigh, OcrLineBlock("甲", intArrayOf(50, 645, 75, 662), confidence = 0.94f)),
            expectedReason = MediaProbeRejectReason.AVATAR_OCR_MULTIPLE,
        )

        // Manager / clone identity / bottom scroll / real inbound / structural guards MUST reject
        assertFullBoxReject("manager_role_full_box", listOf(fullAvatarBoxHigh), sess = mgrSess, guard = mgrGuard)
        assertFullBoxReject("real_left_low_conf_above", listOf(fullAvatarBoxHigh, OcrLineBlock("客户模糊问题", intArrayOf(175, 420, 520, 465), confidence = 0.42f)))
        assertFullBoxReject("real_left_on_media_row", listOf(fullAvatarBoxHigh, OcrLineBlock("真正客户提问", intArrayOf(175, 700, 410, 745), confidence = 0.95f)))
        assertFullBoxReject("no_input_bar_full_box", listOf(fullAvatarBoxHigh), buildFullBoxScenePixels(noInputBar = true))
        assertFullBoxReject("unexplained_sticker_full_box", listOf(fullAvatarBoxHigh), buildFullBoxScenePixels(stickerBelow = true))
        assertFullBoxReject("extra_media_full_box", listOf(fullAvatarBoxHigh), buildFullBoxScenePixels(extraMediaTop = true))

        run {
            val cloneSampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks + fullAvatarBoxHigh,
                widthPx = 1080,
                heightPx = 2400,
                pixelReader = buildFullBoxScenePixels(),
            )
            val cloneEng = WeChatLiveReceptionEngine()
            val cloneGuard = guardDec.copy(
                allowed = false,
                source = WeChatWindowSource.CLONE_B,
                errorCode = "CLONE_WINDOW_FORBIDDEN",
                reasonZh = "禁止分身窗口",
            )
            val cloneRes = cloneEng.enableFromOcr(
                cloneSampled, obs, cloneGuard, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.IDLE, cloneRes.status)
            assertEquals("CLONE_WINDOW_FORBIDDEN", cloneRes.errorCode)
        }

        run {
            val scrollSampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks + fullAvatarBoxHigh,
                widthPx = 1080,
                heightPx = 2400,
                pixelReader = buildFullBoxScenePixels(),
            )
            val scrollEng = WeChatLiveReceptionEngine()
            scrollEng.onScrollEvent(scrolledUp = true, nowMs = obs.nowMs - 500L)
            val scrollRes = scrollEng.enableFromOcr(
                scrollSampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.IDLE, scrollRes.status)
            assertEquals("HISTORY_BASELINE_SCROLL_REJECTED", scrollRes.errorCode)
            assertTrue(scrollRes.awaitingBottomConfirm)
        }

        // Engine-level forged observation defense-in-depth (forged samples or forged cross-out bounds)
        run {
            val validObs = recognizeSyntheticChatFrame(
                blocks = baseBlocks + fullAvatarBoxHigh,
                widthPx = 1080,
                heightPx = 2400,
                pixelReader = buildFullBoxScenePixels(),
            ).firstNotNullOf { it.historyMediaBoundaryObservation }

            val linearSamples = IntArray(48) { idx ->
                if (idx < 36) {
                    val ix = idx % 6
                    val iy = idx / 6
                    mkRgb(30 + ix * 30, 80 + iy * 25, 220 - ix * 20)
                } else {
                    0xFF3A7BD5.toInt()
                }
            }
            val checkerSamples = IntArray(48) { idx ->
                val pal = intArrayOf(0xFF3A7BD5.toInt(), 0xFF2B5EA8.toInt(), 0xFFF4A261.toInt())
                pal[idx % pal.size]
            }
            for (badSamples in listOf(linearSamples, checkerSamples)) {
                val forgedObs = validObs.copy(avatarInnerSamples = badSamples)
                val forgedBlocks = baseBlocks.mapIndexed { i, b ->
                    if (i == 0) b.copy(historyMediaBoundaryObservation = forgedObs) else b
                } + fullAvatarBoxHigh
                val eng = WeChatLiveReceptionEngine()
                assertEquals(
                    LiveReceptionStatus.IDLE,
                    eng.enableFromOcr(
                        forgedBlocks, obs, guardDec, custSess,
                        wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                    ).status,
                )
            }

            val crossBlk = OcrLineBlock("微", intArrayOf(28, 630, 130, 675), confidence = 0.94f)
            val forgedCrossObs = validObs.copy(
                ignoredAvatarTextureOcrBoundsNorm = crossBlk.boundsNorm.copyOf(),
                ignoredAvatarTextureOcrTextHash = WeChatChatBackfillVerifier.sha256TextForMediaBoundary(crossBlk.text),
            )
            val forgedCrossBlocks = baseBlocks.mapIndexed { i, b ->
                if (i == 0) b.copy(historyMediaBoundaryObservation = forgedCrossObs) else b
            } + crossBlk
            val engCross = WeChatLiveReceptionEngine()
            assertEquals(
                LiveReceptionStatus.IDLE,
                engCross.enableFromOcr(
                    forgedCrossBlocks, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
        }

        // Dual-frame polling: if frame 2 loses natural texture or rounded silhouette -> PAUSED LIVE_ANCHOR_LOST
        for (badPixels in listOf(
            buildFullBoxScenePixels(avatarFillMode = "solid"),
            buildFullBoxScenePixels(avatarFillMode = "linear_grad"),
            buildFullBoxScenePixels(avatarFillMode = "checkerboard_3col"),
            buildFullBoxScenePixels(roundedAvatar = false),
        )) {
            val goodBase = recognizeSyntheticChatFrame(
                blocks = baseBlocks + fullAvatarBoxHigh,
                widthPx = 1080,
                heightPx = 2400,
                pixelReader = buildFullBoxScenePixels(),
            )
            val eng = WeChatLiveReceptionEngine()
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                eng.enableFromOcr(
                    goodBase, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
            val badStep = recognizeSyntheticChatFrame(
                blocks = baseBlocks + fullAvatarBoxHigh,
                widthPx = 1080,
                heightPx = 2400,
                pixelReader = badPixels,
            )
            val stepRes = eng.stepFromOcr(
                badStep, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 1_000L, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.PAUSED, stepRes.status)
            assertEquals("LIVE_ANCHOR_LOST", stepRes.errorCode)
            assertEquals(0, stepRes.newlyQueuedCount)
        }
    }

    @Test
    fun testDominantBackgroundDispersedRichAvatarProofAndStrictRejections() {
        val (guardDec, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_av_dom_01",
            contactTitle = "主色散布细节客户",
            contactWechatId = "wxid_cust_av_dom_1",
            verificationId = "cv_av_dom_1",
            subscriptionId = "sub_av_dom_1",
            baseTimeMs = 1_767_230_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 998, nowMs = 1_767_230_001_000L)
        val canvas = 0xFFEDEDED.toInt()
        val inputRgb = 0xFFF7F7F7.toInt()
        val dividerGray = 0xFFD9D9D9.toInt()
        val textGray = 0xFF888888.toInt()
        val mediaFill = 0xFF2D6A4F.toInt()
        val mediaStripe = 0xFF52B788.toInt()

        fun mkRgb(r: Int, g: Int, b: Int): Int =
            (0xFF shl 24) or ((r.coerceIn(0, 255) and 0xFF) shl 16) or ((g.coerceIn(0, 255) and 0xFF) shl 8) or (b.coerceIn(0, 255) and 0xFF)

        fun glyphStrokePixel(px: Int, py: Int, rx: Int, ry: Int, rw: Int, rh: Int): Boolean {
            if (px !in rx until (rx + rw) || py !in ry until (ry + rh)) return false
            val gx = px - rx
            val gy = py - ry
            if (gx % 24 >= 16) return false
            return (gy in 4 until (rh - 4)) && ((gx % 6 < 3) || (gy % 10 < 3))
        }

        fun inRoundedSquare(px: Int, py: Int, l: Int, t: Int, r: Int, b: Int, radius: Int): Boolean {
            if (px !in l..r || py !in t..b) return false
            if (radius <= 0) return true
            val dx = when {
                px < l + radius -> (l + radius) - px
                px > r - radius -> px - (r - radius)
                else -> 0
            }
            val dy = when {
                py < t + radius -> (t + radius) - py
                py > b - radius -> py - (b - radius)
                else -> 0
            }
            if (dx == 0 || dy == 0) return true
            return dx * dx + dy * dy <= radius * radius
        }

        // Textured dominant backdrop (within one dominant cluster rgbDist <= 20, yet natural micro texture so flatCount <= 20).
        fun dominantBackdropRgb(sx: Double, sy: Double, hash: Int, baseR: Int, baseG: Int, baseB: Int): Int {
            val nr = ((hash and 3) - 1)
            val ng = (((hash shr 2) and 3) - 1)
            val nb = (((hash shr 4) and 3) - 1)
            val wave = 2.0 * kotlin.math.sin(sx * 0.28 + sy * 0.19) + 1.5 * kotlin.math.cos(sx * 0.15 - sy * 0.26)
            return mkRgb((baseR + wave + nr).toInt(), (baseG + wave * 0.8 + ng).toInt(), (baseB - wave * 0.6 + nb).toInt())
        }

        // Positive 1: Large dominant cool-blue backdrop (~58-68%) + spatially dispersed portrait & foliage/blossom details across 4 quadrants
        fun dominantDispersedPortraitRgb(dx: Int, dy: Int, size: Int): Int {
            val sx = (dx * 109.0) / size.coerceAtLeast(1)
            val sy = (dy * 109.0) / size.coerceAtLeast(1)
            val hash = ((dx * 73 + dy * 139) xor (dx * 19 - dy * 47))
            val nr = ((hash and 7) - 3)
            val ng = (((hash shr 3) and 7) - 3)
            val nb = (((hash shr 6) and 7) - 3)

            // Center subject: face + hair + shoulders
            val dFace = kotlin.math.hypot((sx - 54.0) * 1.15, (sy - 50.0) * 0.95)
            if (dFace < 16.0) {
                if (sy < 43.0 + 2.0 * kotlin.math.sin(sx * 0.3)) {
                    return mkRgb((46 + 6 * kotlin.math.sin(sx * 0.3) + nr).toInt(), 34 + ng, 30 + nb)
                }
                if (kotlin.math.hypot(sx - 48.0, sy - 49.0) < 3.0 || kotlin.math.hypot(sx - 60.0, sy - 49.0) < 3.0) {
                    return mkRgb(28 + nr, 24 + ng, 26 + nb)
                }
                return mkRgb((224 - dFace * 1.0 + nr).toInt(), (176 - dFace * 0.9 + ng).toInt(), (148 - dFace * 0.8 + nb).toInt())
            }
            if (sy > 70.0 && kotlin.math.abs(sx - 54.0) < 28.0) {
                return mkRgb((44 + 4 * kotlin.math.sin(sx * 0.25) + nr).toInt(), (86 + 3 * kotlin.math.cos(sy * 0.2) + ng).toInt(), (132 + 4 * kotlin.math.sin(sx * 0.18) + nb).toInt())
            }
            // Dispersed outer-quadrant rich botanical / ornament accents (Q0, Q1, Q2, Q3 outer regions)
            val dLeafQ0 = kotlin.math.hypot(sx - 20.0, sy - 20.0)
            if (dLeafQ0 < 10.5) {
                return if (sx + sy < 38.0) {
                    mkRgb((64 + dLeafQ0 * 2.0 + nr).toInt(), (138 - dLeafQ0 * 1.5 + ng).toInt(), (72 + nb).toInt())
                } else {
                    mkRgb((232 - dLeafQ0 * 1.8 + nr).toInt(), (122 + dLeafQ0 * 1.5 + ng).toInt(), (78 + nb).toInt())
                }
            }
            val dAccentQ1 = kotlin.math.hypot(sx - 89.0, sy - 22.0)
            if (dAccentQ1 < 10.5) {
                return if (sx > 88.0) {
                    mkRgb((235 - dAccentQ1 * 1.5 + nr).toInt(), (182 - dAccentQ1 * 1.2 + ng).toInt(), (68 + nb).toInt())
                } else {
                    mkRgb((132 + dAccentQ1 * 1.4 + nr).toInt(), (92 + ng).toInt(), (168 - dAccentQ1 * 1.2 + nb).toInt())
                }
            }
            val dAccentQ2 = kotlin.math.hypot(sx - 18.0, sy - 86.0)
            if (dAccentQ2 < 10.5) {
                return if (sy < 85.0) {
                    mkRgb((52 + nr).toInt(), (152 - dAccentQ2 * 1.8 + ng).toInt(), (142 + dAccentQ2 + nb).toInt())
                } else {
                    mkRgb((204 - dAccentQ2 * 1.6 + nr).toInt(), (82 + dAccentQ2 * 1.2 + ng).toInt(), (108 + nb).toInt())
                }
            }
            val dAccentQ3 = kotlin.math.hypot(sx - 88.0, sy - 86.0)
            if (dAccentQ3 < 10.5) {
                return if (sx < 87.0) {
                    mkRgb((188 - dAccentQ3 * 1.4 + nr).toInt(), (108 + dAccentQ3 * 1.5 + ng).toInt(), (56 + nb).toInt())
                } else {
                    mkRgb((88 + nr).toInt(), (142 - dAccentQ3 * 1.5 + ng).toInt(), (192 - dAccentQ3 * 1.0 + nb).toInt())
                }
            }
            return dominantBackdropRgb(sx, sy, hash, 208, 222, 236)
        }

        // Positive 2: Warm amber-cream dominant backdrop (~68-74%) + dispersed multi-tone scene details
        // (pushes both 12x12 dominantClusterPct > 55 and 36-sample secondary top1 > 16 / top2 > 24)
        fun dominantDispersedWarmSceneRgb(dx: Int, dy: Int, size: Int): Int {
            val sx = (dx * 109.0) / size.coerceAtLeast(1)
            val sy = (dy * 109.0) / size.coerceAtLeast(1)
            val hash = ((dx * 89 + dy * 151) xor (dx * 23 - dy * 53))
            val nr = ((hash and 3) - 1)
            val ng = (((hash shr 2) and 3) - 1)
            val nb = (((hash shr 4) and 3) - 1)
            return when {
                kotlin.math.hypot(sx - 20.0, sy - 22.0) < 13.0 ->
                    mkRgb((198 + 18 * kotlin.math.sin(sx * 0.25) + nr).toInt(), (72 + 12 * kotlin.math.cos(sy * 0.2) + ng).toInt(), (82 + nb).toInt())
                kotlin.math.hypot(sx - 88.0, sy - 22.0) < 13.0 ->
                    mkRgb((48 + nr).toInt(), (128 + 15 * kotlin.math.sin(sy * 0.25) + ng).toInt(), (138 + 15 * kotlin.math.cos(sx * 0.2) + nb).toInt())
                kotlin.math.hypot(sx - 22.0, sy - 86.0) < 13.0 ->
                    mkRgb((64 + 14 * kotlin.math.cos(sx * 0.2) + nr).toInt(), (142 + ng).toInt(), (78 + 12 * kotlin.math.sin(sy * 0.25) + nb).toInt())
                kotlin.math.hypot(sx - 88.0, sy - 86.0) < 13.0 ->
                    mkRgb((94 + nr).toInt(), (76 + 14 * kotlin.math.sin(sx * 0.2) + ng).toInt(), (166 + 14 * kotlin.math.cos(sy * 0.2) + nb).toInt())
                kotlin.math.hypot(sx - 54.0, sy - 54.0) < 15.5 ->
                    mkRgb((42 + 12 * kotlin.math.sin(sx * 0.3) + nr).toInt(), (66 + 14 * kotlin.math.cos(sy * 0.3) + ng).toInt(), (112 + nb).toInt())
                else -> dominantBackdropRgb(sx, sy, hash, 232, 214, 192)
            }
        }

        // Positive 3: Dominant backdrop + large smooth secondary-dominant object (causes single short-shift match
        // & high non-dom top1/top2) + dispersed rich multi-region details across 4 quadrants.
        fun dominantSecondarySmoothDispersedRgb(dx: Int, dy: Int, size: Int): Int {
            val sx = (dx * 109.0) / size.coerceAtLeast(1)
            val sy = (dy * 109.0) / size.coerceAtLeast(1)
            val hash = ((dx * 73 + dy * 139) xor (dx * 19 - dy * 47))
            val nr = ((hash and 3) - 1)
            val ng = (((hash shr 2) and 3) - 1)
            val nb = (((hash shr 4) and 3) - 1)

            // Large smooth secondary-dominant object (coat/torso/hair region ~34x34px -> single short shift matches inside!)
            if (sx in 32.0..66.0 && sy in 56.0..92.0) {
                return mkRgb(44 + nr, 56 + ng, 82 + nb)
            }
            if (sx in 66.0..76.0 && sy in 64.0..86.0) {
                return mkRgb(46 + nr, 58 + ng, 84 + nb)
            }
            // Central head/face features (tertiary + skin + eyes)
            val dFace = kotlin.math.hypot((sx - 50.0) * 1.1, (sy - 40.0) * 1.0)
            if (dFace < 14.0) {
                if (sy < 33.0) return mkRgb(44 + nr, 56 + ng, 82 + nb)
                if (kotlin.math.hypot(sx - 45.0, sy - 39.0) < 2.8 || kotlin.math.hypot(sx - 55.0, sy - 39.0) < 2.8) {
                    return mkRgb(22 + nr, 22 + ng, 28 + nb)
                }
                return mkRgb((226 - dFace + nr).toInt(), (174 - dFace + ng).toInt(), (142 - dFace * 0.6 + nb).toInt())
            }
            // Dispersed rich multi-tone outer details across Q0, Q1, Q2, Q3
            val dQ0 = kotlin.math.hypot(sx - 18.0, sy - 18.0)
            if (dQ0 < 10.0) {
                return if (sx < 18.0) mkRgb(58 + nr, 142 + ng, 76 + nb) else mkRgb(228 + nr, 118 + ng, 74 + nb)
            }
            val dQ1 = kotlin.math.hypot(sx - 90.0, sy - 20.0)
            if (dQ1 < 10.0) {
                return if (sy < 20.0) mkRgb(234 + nr, 184 + ng, 64 + nb) else mkRgb(142 + nr, 88 + ng, 174 + nb)
            }
            val dQ2 = kotlin.math.hypot(sx - 17.0, sy - 86.0)
            if (dQ2 < 10.0) {
                return if (sy < 86.0) mkRgb(48 + nr, 154 + ng, 148 + nb) else mkRgb(208 + nr, 82 + ng, 108 + nb)
            }
            val dQ3 = kotlin.math.hypot(sx - 89.0, sy - 86.0)
            if (dQ3 < 10.0) {
                return if (sx < 89.0) mkRgb(192 + nr, 112 + ng, 52 + nb) else mkRgb(82 + nr, 138 + ng, 196 + nb)
            }
            return dominantBackdropRgb(sx, sy, hash, 212, 224, 236)
        }

        // Negative: Central-only detail patch (dominant backdrop everywhere outside central circle)
        fun centralDetailOnlyRgb(dx: Int, dy: Int, size: Int, radiusPct: Double): Int {
            val sx = (dx * 109.0) / size.coerceAtLeast(1)
            val sy = (dy * 109.0) / size.coerceAtLeast(1)
            val hash = ((dx * 73 + dy * 139) xor (dx * 19 - dy * 47))
            val nr = ((hash and 7) - 3)
            val ng = (((hash shr 3) and 7) - 3)
            val nb = (((hash shr 6) and 7) - 3)
            val dCenter = kotlin.math.hypot(sx - 54.5, sy - 54.5)
            val maxR = (109.0 * radiusPct) / 100.0
            if (dCenter <= maxR) {
                return when {
                    dCenter < maxR * 0.35 -> mkRgb((212 - dCenter + nr).toInt(), (88 + dCenter + ng).toInt(), (96 + nb).toInt())
                    sx < 54.5 && sy < 54.5 -> mkRgb((58 + nr).toInt(), (138 + 18 * kotlin.math.sin(sx * 0.3) + ng).toInt(), (84 + nb).toInt())
                    sx >= 54.5 && sy < 54.5 -> mkRgb((224 + nr).toInt(), (168 + 16 * kotlin.math.cos(sy * 0.3) + ng).toInt(), (72 + nb).toInt())
                    sx < 54.5 -> mkRgb((72 + nr).toInt(), (122 + ng).toInt(), (186 + 16 * kotlin.math.sin(sy * 0.3) + nb).toInt())
                    else -> mkRgb((146 + nr).toInt(), (82 + ng).toInt(), (168 + 16 * kotlin.math.cos(sx * 0.3) + nb).toInt())
                }
            }
            return dominantBackdropRgb(sx, sy, hash, 208, 222, 236)
        }

        fun buildScenePixels(
            widthPx: Int = 1080,
            heightPx: Int = 2400,
            shiftUpPx: Int = 0,
            avatarFillMode: String = "dominant_dispersed_portrait",
            roundedAvatar: Boolean = true,
            dirtyOuterRing: Boolean = false,
            brokenTopEdge: Boolean = false,
            detachedLeftLine: Boolean = false,
            detachedRightLine: Boolean = false,
            newMsgAvatar: SyntheticRect? = null,
            newMsgBubble: SyntheticRect? = null,
        ): (Int, Int) -> Int {
            val scaleX = widthPx / 1080.0
            val scaleY = heightPx / 2400.0
            val avL = (32 * scaleX).toInt()
            val avSize = (109 * scaleX).toInt()
            val avR = avL + avSize - 1
            val avT = (1512 * scaleY).toInt() - shiftUpPx
            val avB = avT + avSize - 1
            val cornerR = if (roundedAvatar) maxOf(6, (avSize * 13) / 100) else 0
            val mdL = (171 * scaleX).toInt()
            val mdR = (470 * scaleX).toInt()
            val mdT = avT
            val mdB = (2050 * scaleY).toInt() - shiftUpPx
            val trX = (384 * scaleX).toInt()
            val trW = (310 * scaleX).toInt()
            val trY = (2096 * scaleY).toInt() - shiftUpPx
            val trH = maxOf(20, (37 * scaleY).toInt())
            val inputTopPx = (2200 * scaleY).toInt()
            val noisePal = intArrayOf(
                0xFFE63946.toInt(), 0xFF2A9D8F.toInt(), 0xFFE9C46A.toInt(),
                0xFF264653.toInt(), 0xFFF4A261.toInt(), 0xFF8338EC.toInt(),
            )
            return { px, py ->
                val dx = px - avL
                val dy = py - avT
                val sx = (dx * 109.0) / avSize.coerceAtLeast(1)
                val sy = (dy * 109.0) / avSize.coerceAtLeast(1)
                val hash = ((dx * 73 + dy * 139) xor (dx * 19 - dy * 47))
                when {
                    py in (inputTopPx - 4) until inputTopPx -> dividerGray
                    py >= inputTopPx -> inputRgb
                    detachedLeftLine && dx in -5..-3 && dy in 25..75 -> 0xFF1F2937.toInt()
                    detachedRightLine && dx in 111..113 && dy in 25..75 -> 0xFF1F2937.toInt()
                    dirtyOuterRing && px in (avR + 3)..(avR + 5) && py in (avT + 30)..(avT + 42) -> 0xFF1F2937.toInt()
                    brokenTopEdge && py in avT..(avT + 2) && px in (avL + avSize / 3)..(avL + (avSize * 2) / 3) -> canvas
                    inRoundedSquare(px, py, avL, avT, avR, avB, cornerR) -> when (avatarFillMode) {
                        "dominant_dispersed_portrait" -> dominantDispersedPortraitRgb(dx, dy, avSize)
                        "dominant_dispersed_warm_scene" -> dominantDispersedWarmSceneRgb(dx, dy, avSize)
                        "dominant_secondary_smooth_dispersed" -> dominantSecondarySmoothDispersedRgb(dx, dy, avSize)
                        "caption_banner_mid" -> {
                            if (sy in 29.0..75.0) {
                                val gx = dx - 12
                                val gy = dy - 33
                                val inTextRect = dx in 12..97 && dy in 33..70
                                val isStroke = inTextRect && (gx % 24 < 16) && (gy in 4..33) && ((gx % 6 < 3) || (gy % 10 < 3))
                                if (isStroke) 0xFF222222.toInt() else 0xFFFFFFFF.toInt()
                            } else {
                                dominantDispersedPortraitRgb(dx, dy, avSize)
                            }
                        }
                        "caption_banner_dark" -> {
                            if (sy in 30.0..74.0) {
                                val gx = dx - 12
                                val gy = dy - 34
                                val inTextRect = dx in 12..97 && dy in 34..70
                                val isStroke = inTextRect && (gx % 24 < 16) && (gy in 4..32) && ((gx % 6 < 3) || (gy % 10 < 3))
                                if (isStroke) 0xFFF8FAFC.toInt() else 0xFF1E293B.toInt()
                            } else {
                                dominantDispersedPortraitRgb(dx, dy, avSize)
                            }
                        }
                        "flat_text_card" -> {
                            if (sx in 6.0..102.0 && sy in 32.0..76.0) {
                                val gx = dx - 14
                                val gy = dy - 35
                                val inTextRect = dx in 14..95 && dy in 35..73
                                val isStroke = inTextRect && (gx % 24 < 16) && (gy in 4..34) && ((gx % 6 < 3) || (gy % 10 < 3))
                                if (isStroke) 0xFF1F2937.toInt() else 0xFFFFFFFF.toInt()
                            } else {
                                dominantDispersedPortraitRgb(dx, dy, avSize)
                            }
                        }
                        "blank_flat_mid_banner" -> {
                            if (sy in 30.0..74.0) 0xFFFFFFFF.toInt() else dominantDispersedPortraitRgb(dx, dy, avSize)
                        }
                        "central_detail_only" -> centralDetailOnlyRgb(dx, dy, avSize, radiusPct = 24.0)
                        "central_detail_large_62pct" -> centralDetailOnlyRgb(dx, dy, avSize, radiusPct = 31.0)
                        "dominant_plus_salt_pepper_noise" -> {
                            val pick = ((dx * 97 + dy * 193) xor (dx * 37 + dy * 11)) and 31
                            if (pick < 9) noisePal[(pick + dx + dy) % noisePal.size] else dominantBackdropRgb(sx, sy, hash, 208, 222, 236)
                        }
                        "dominant_plus_jitter_noise" -> {
                            val h = (((dx * 73856093) xor (dy * 19349663)) * 0x45d9f3b)
                            val jr = ((h ushr 2) and 63) - 31
                            val jg = ((h ushr 10) and 63) - 31
                            val jb = ((h ushr 18) and 63) - 31
                            mkRgb(180 + jr, 196 + jg, 214 + jb)
                        }
                        "dominant_plus_mild_jitter_noise" -> {
                            val h = (((dx * 73856093) xor (dy * 19349663)) * 0x45d9f3b)
                            val jr = ((h ushr 2) and 31) - 15
                            val jg = ((h ushr 10) and 31) - 15
                            val jb = ((h ushr 18) and 31) - 15
                            mkRgb(180 + jr, 196 + jg, 214 + jb)
                        }
                        "dominant_diagonal_periodic" -> {
                            val u = (dx + dy).mod(14)
                            val v = (dx - dy).mod(14)
                            when {
                                u < 3 && v < 3 -> 0xFFE63946.toInt()
                                u < 3 -> 0xFF2A9D8F.toInt()
                                v < 3 -> 0xFFF4A261.toInt()
                                else -> dominantBackdropRgb(sx, sy, hash, 208, 222, 236)
                            }
                        }
                        "dominant_slanted_periodic" -> {
                            when ((2 * dx + dy).mod(12)) {
                                in 0..1 -> 0xFFD62828.toInt()
                                in 2..3 -> 0xFF2A9D8F.toInt()
                                in 4..5 -> 0xFFE9C46A.toInt()
                                else -> dominantBackdropRgb(sx, sy, hash, 208, 222, 236)
                            }
                        }
                        "dominant_color_blocks" -> when {
                            dx in 14..32 && dy in 14..32 -> 0xFFE63946.toInt()
                            dx in 76..94 && dy in 14..32 -> 0xFF2A9D8F.toInt()
                            dx in 14..32 && dy in 76..94 -> 0xFFF4A261.toInt()
                            dx in 76..94 && dy in 76..94 -> 0xFF6D28D9.toInt()
                            dx in 44..64 && dy in 44..64 -> 0xFF1D4ED8.toInt()
                            else -> dominantBackdropRgb(sx, sy, hash, 208, 222, 236)
                        }
                        "dominant_two_tone_glyphs" -> {
                            val stroke = (kotlin.math.abs(dx - 24) <= 3 && dy in 16..42) ||
                                (kotlin.math.abs(dy - 28) <= 3 && dx in 14..34) ||
                                (kotlin.math.abs(dx - 84) <= 3 && dy in 16..42) ||
                                (kotlin.math.abs(dy - 28) <= 3 && dx in 74..94) ||
                                (kotlin.math.abs(dx - 24) <= 3 && dy in 68..94) ||
                                (kotlin.math.abs(dy - 82) <= 3 && dx in 14..34) ||
                                (kotlin.math.abs(dx - 84) <= 3 && dy in 68..94) ||
                                (kotlin.math.abs(dy - 82) <= 3 && dx in 74..94)
                            if (stroke) 0xFF1E293B.toInt() else dominantBackdropRgb(sx, sy, hash, 208, 222, 236)
                        }
                        "dominant_multicolor_glyphs" -> when {
                            kotlin.math.abs(dx - 24) <= 3 && dy in 14..42 -> 0xFFD62828.toInt()
                            kotlin.math.abs(dy - 28) <= 3 && dx in 72..96 -> 0xFF003049.toInt()
                            kotlin.math.abs(dx - 24) <= 3 && dy in 66..94 -> 0xFF2A9D8F.toInt()
                            kotlin.math.abs(dy - 80) <= 3 && dx in 72..96 -> 0xFFF77F00.toInt()
                            kotlin.math.abs(dx - 54) <= 3 && dy in 40..68 -> 0xFF6D28D9.toInt()
                            else -> dominantBackdropRgb(sx, sy, hash, 208, 222, 236)
                        }
                        "half_solid_half_dispersed" -> {
                            if (dy < avSize / 2) 0xFF3A7BD5.toInt() else dominantDispersedPortraitRgb(dx, dy, avSize)
                        }
                        "grad_plus_dispersed_text" -> when {
                            kotlin.math.abs(dx - 24) <= 3 && dy in 16..42 -> 0xFFD62828.toInt()
                            kotlin.math.abs(dy - 28) <= 3 && dx in 72..96 -> 0xFF003049.toInt()
                            kotlin.math.abs(dx - 24) <= 3 && dy in 68..94 -> 0xFF2A9D8F.toInt()
                            kotlin.math.abs(dy - 82) <= 3 && dx in 72..96 -> 0xFFF77F00.toInt()
                            else -> mkRgb(35 + dx * 2, 85 + (dy * 3) / 2, 220 - dx)
                        }
                        else -> 0xFF3A7BD5.toInt()
                    }
                    px in mdL..mdR && py in mdT..mdB ->
                        if ((px - mdL) % 24 < 12) mediaFill else mediaStripe
                    newMsgAvatar != null && newMsgAvatar.contains(px, py) -> newMsgAvatar.colorAt(px, py)
                    newMsgBubble != null && newMsgBubble.contains(px, py) -> newMsgBubble.colorAt(px, py)
                    glyphStrokePixel(px, py, trX, trY, trW, trH) -> textGray
                    else -> canvas
                }
            }
        }

        val trailingText = "长按图片可保存"
        val baseBlocks = listOf(
            OcrLineBlock("主色散布细节客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock(trailingText, intArrayOf(356, 873, 642, 889), confidence = 0.93f),
        )
        val fullAvatarBoxHigh = OcrLineBlock("微", intArrayOf(29, 630, 130, 675), confidence = 0.94f)
        val nearAvatarBoxLow = OcrLineBlock("晴", intArrayOf(30, 631, 128, 674), confidence = 0.48f)
        val near84AvatarBox = OcrLineBlock("云", intArrayOf(35, 632, 120, 670), confidence = 0.91f)

        // 1. Positive E2E: dominant-backdrop + spatially-dispersed rich details MUST fail the 4 Branch-A thresholds
        // yet pass the independent strict Branch-B proof + secondary sample check + dual-frame polling + scroll delivery.
        for ((label, mode, avBlk) in listOf(
            Triple("portrait_full", "dominant_dispersed_portrait", fullAvatarBoxHigh),
            Triple("portrait_near", "dominant_dispersed_portrait", nearAvatarBoxLow),
            Triple("portrait_near_84", "dominant_dispersed_portrait", near84AvatarBox),
            Triple("warm_scene_full", "dominant_dispersed_warm_scene", fullAvatarBoxHigh),
            Triple("secondary_smooth_dispersed_full", "dominant_secondary_smooth_dispersed", fullAvatarBoxHigh),
        )) {
            val sampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks + avBlk,
                widthPx = 1080,
                heightPx = 2400,
                pixelReader = buildScenePixels(avatarFillMode = mode),
            )
            val obsDet = sampled.firstNotNullOfOrNull { it.historyMediaBoundaryObservation }
            assertNotNull(label, obsDet)
            assertEquals(label, HistoryMediaBoundaryStatus.UNIQUE_COMPLETE, obsDet!!.status)
            val proof = obsDet.avatarSilhouetteProof!!
            assertFalse("$label expected Branch A to remain strict and reject", proof.hasOversizeNaturalTextureProofFields())
            assertFalse(
                "$label expected 36-sample balanced check to reject high-dominant sample distribution",
                AvatarNaturalTextureAnalyzer.hasValidBalancedSamples(obsDet.avatarInnerSamples),
            )
            assertTrue(
                "$label expected dominant/top2/texTop1/texTop2 to exceed Branch A limits: " +
                    "dom=${proof.fullGridDominantClusterPct} top2=${proof.fullGridTopTwoClustersPct} " +
                    "tex1=${proof.fullGridTextureTopOnePct} tex2=${proof.fullGridTextureTopTwoPct}",
                proof.fullGridDominantClusterPct > 42 &&
                    proof.fullGridTopTwoClustersPct > 65 &&
                    proof.fullGridTextureTopOnePct > 32 &&
                    proof.fullGridTextureTopTwoPct > 50,
            )
            assertTrue(label, proof.dominantDispersedProof?.isValid(proof) == true)
            assertTrue(label, obsDet.hasValidOversizeNaturalAvatarSilhouetteProof())
            assertTrue(label, obsDet.hasValidRoundedAvatarSilhouetteProof())

            val eng = WeChatLiveReceptionEngine()
            val baseRes = eng.enableFromOcr(
                sampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.ACTIVE, baseRes.status)
            assertEquals(label, 0, baseRes.newlyQueuedCount)

            val stationary = eng.stepFromOcr(
                sampled, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 1_000L, explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.ACTIVE, stationary.status)

            val shiftUpPx = 240
            val shiftNorm = (shiftUpPx * 1000) / 2400
            val stepBlocks = listOf(
                OcrLineBlock("主色散布细节客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 350 - shiftNorm, 845, 395 - shiftNorm), confidence = 0.42f),
                OcrLineBlock("15:10", intArrayOf(440, 560 - shiftNorm, 560, 595 - shiftNorm), confidence = 0.96f),
                avBlk.copy(boundsNorm = intArrayOf(avBlk.boundsNorm[0], avBlk.boundsNorm[1] - shiftNorm, avBlk.boundsNorm[2], avBlk.boundsNorm[3] - shiftNorm)),
                OcrLineBlock(trailingText, intArrayOf(356, 873 - shiftNorm, 642, 889 - shiftNorm), confidence = 0.93f),
                OcrLineBlock("报价发一下", intArrayOf(180, 845, 520, 875), confidence = 0.96f),
            )
            val stepSampled = recognizeSyntheticChatFrame(
                blocks = stepBlocks,
                widthPx = 1080,
                heightPx = 2400,
                pixelReader = buildScenePixels(
                    shiftUpPx = shiftUpPx,
                    avatarFillMode = mode,
                    newMsgAvatar = SyntheticRect(32, 2000, 109, 109, 0xFF3A7BD5.toInt(), 0xFF2B5EA8.toInt()),
                    newMsgBubble = SyntheticRect(171, 2000, 420, 120, 0xFFFFFFFF.toInt()),
                ),
            )
            val stepRes = eng.stepFromOcr(
                stepSampled, obs.copy(nowMs = obs.nowMs + 2_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 2_000L, explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.ACTIVE, stepRes.status)
            assertEquals(label, 1, stepRes.newlyQueuedCount)
            assertEquals(label, "报价发一下", eng.peekNextPending()?.contentText)

            val backfillRes = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                ocrBlocks = sampled,
                targetCustomerName = "主色散布细节客户",
                guardDecision = guardDec,
                expectedWechatId = "wxid_cs_av_dom_01",
            )
            assertFalse(label, backfillRes.ok)
        }

        // 1b. Different resolution (720x1600) + frame 2 without avatar OCR stays ACTIVE
        run {
            val fullBox720 = OcrLineBlock("微", intArrayOf(29, 630, 129, 675), confidence = 0.94f)
            val sampled720 = recognizeSyntheticChatFrame(
                blocks = baseBlocks + fullBox720,
                widthPx = 720,
                heightPx = 1600,
                pixelReader = buildScenePixels(widthPx = 720, heightPx = 1600, avatarFillMode = "dominant_dispersed_portrait"),
            )
            val eng720 = WeChatLiveReceptionEngine()
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                eng720.enableFromOcr(
                    sampled720, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
            val stepNoBox720 = recognizeSyntheticChatFrame(
                blocks = baseBlocks,
                widthPx = 720,
                heightPx = 1600,
                pixelReader = buildScenePixels(widthPx = 720, heightPx = 1600, avatarFillMode = "dominant_dispersed_portrait"),
            )
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                eng720.stepFromOcr(
                    stepNoBox720, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 1_000L, explicitOneTimeUserConsent = true,
                ).status,
            )
        }

        // 2. Strict negative rejections: central-only detail, noise, diagonal/slanted periodic, color blocks, glyphs, half-solid, grad+text
        fun assertDomReject(
            label: String,
            extraBlocks: List<OcrLineBlock>,
            pixels: (Int, Int) -> Int,
            expectedReason: MediaProbeRejectReason? = null,
        ) {
            val sampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks + extraBlocks,
                widthPx = 1080,
                heightPx = 2400,
                pixelReader = pixels,
            )
            val eng = WeChatLiveReceptionEngine()
            val res = eng.enableFromOcr(
                sampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.IDLE, res.status)
            assertEquals(label, 0, res.newlyQueuedCount)
            assertEquals(label, 0, eng.getPendingCount())
            if (com.touchlink.android.BuildConfig.DEBUG && expectedReason != null) {
                assertTrue(
                    "$label expected ${expectedReason.name} got ${res.mediaBoundaryProbeDiag}",
                    res.mediaBoundaryProbeDiag.contains("reason=${expectedReason.name}"),
                )
            }
        }

        for (badMode in listOf(
            "central_detail_only",
            "central_detail_large_62pct",
            "dominant_plus_salt_pepper_noise",
            "dominant_plus_jitter_noise",
            "dominant_plus_mild_jitter_noise",
            "dominant_diagonal_periodic",
            "dominant_slanted_periodic",
            "dominant_color_blocks",
            "dominant_two_tone_glyphs",
            "dominant_multicolor_glyphs",
            "half_solid_half_dispersed",
            "grad_plus_dispersed_text",
            "caption_banner_mid",
            "caption_banner_dark",
            "flat_text_card",
            "blank_flat_mid_banner",
        )) {
            assertDomReject(
                "dom_neg_$badMode",
                listOf(fullAvatarBoxHigh),
                buildScenePixels(avatarFillMode = badMode),
                MediaProbeRejectReason.AVATAR_OCR_SILHOUETTE_LOW_TEXTURE,
            )
        }

        // Shape/coverage gate: narrow/wide/flat/thin/partial boxes MUST still reject even on proven rich natural-texture avatars,
        // and oversize natural-texture proof MUST NEVER relax small-box inner-edge rules.
        for ((label, box) in listOf(
            "narrow_wide" to intArrayOf(30, 646, 116, 664),
            "narrow_tall" to intArrayOf(30, 636, 67, 668),
            "narrow_strip" to intArrayOf(30, 650, 128, 656),
            "narrow_pole" to intArrayOf(30, 631, 48, 674),
            "narrow_flat" to intArrayOf(30, 634, 122, 649),
            "narrow_thin" to intArrayOf(31, 631, 64, 673),
            "partial_63x71" to intArrayOf(30, 632, 94, 664),
        )) {
            assertDomReject(
                "shape_reject_$label",
                listOf(OcrLineBlock("云", box, confidence = 0.91f)),
                buildScenePixels(avatarFillMode = "dominant_dispersed_portrait"),
                MediaProbeRejectReason.AVATAR_OCR_SILHOUETTE_LARGE_BOX,
            )
            assertEquals(
                "shared_reject_$label",
                WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.SILHOUETTE_LARGE_BOX,
                WeChatChatBackfillVerifier.classifyAvatarTextureOcrCandidate(
                    blk = OcrLineBlock("云", box, confidence = 0.91f),
                    avatarNorm = intArrayOf(29, 630, 130, 675),
                    allowSilhouetteEdgeTouch = true,
                    allowOversizeNaturalTexture = true,
                ),
            )
        }
        assertEquals(
            "small_box_edge_not_relaxed_by_oversize_proof",
            WeChatChatBackfillVerifier.AvatarTextureOcrRejectKind.INNER_NO_SILHOUETTE,
            WeChatChatBackfillVerifier.classifyAvatarTextureOcrCandidate(
                blk = OcrLineBlock("云", intArrayOf(29, 645, 67, 660), confidence = 0.91f),
                avatarNorm = intArrayOf(29, 630, 130, 675),
                allowSilhouetteEdgeTouch = false,
                allowOversizeNaturalTexture = true,
            ),
        )

        // Strict containment 1-norm cross-out + strong isolation checks on dominant_dispersed_portrait
        assertDomReject("dom_cross_left_1norm", listOf(OcrLineBlock("微", intArrayOf(28, 630, 130, 675), confidence = 0.94f)), buildScenePixels(), MediaProbeRejectReason.AVATAR_OCR_CROSS_OUT)
        assertDomReject("dom_cross_right_1norm", listOf(OcrLineBlock("微", intArrayOf(29, 630, 131, 675), confidence = 0.94f)), buildScenePixels(), MediaProbeRejectReason.AVATAR_OCR_CROSS_OUT)
        assertDomReject("dom_cross_top_1norm", listOf(OcrLineBlock("微", intArrayOf(29, 629, 130, 675), confidence = 0.94f)), buildScenePixels(), MediaProbeRejectReason.AVATAR_OCR_CROSS_OUT)
        assertDomReject("dom_cross_bot_1norm", listOf(OcrLineBlock("微", intArrayOf(29, 630, 130, 676), confidence = 0.94f)), buildScenePixels(), MediaProbeRejectReason.AVATAR_OCR_CROSS_OUT)
        assertDomReject("dom_sharp_rect", listOf(fullAvatarBoxHigh), buildScenePixels(roundedAvatar = false), MediaProbeRejectReason.AVATAR_OCR_EDGE_OVERSIZE)
        assertDomReject("dom_dirty_ring", listOf(fullAvatarBoxHigh), buildScenePixels(dirtyOuterRing = true), MediaProbeRejectReason.AVATAR_OCR_EDGE_OVERSIZE)
        assertDomReject("dom_broken_edge", listOf(fullAvatarBoxHigh), buildScenePixels(brokenTopEdge = true), MediaProbeRejectReason.AVATAR_OCR_EDGE_OVERSIZE)
        assertDomReject("dom_detached_left", listOf(fullAvatarBoxHigh), buildScenePixels(detachedLeftLine = true), MediaProbeRejectReason.AVATAR_ISOLATION_OR_FILL)
        assertDomReject("dom_detached_right", listOf(fullAvatarBoxHigh), buildScenePixels(detachedRightLine = true), MediaProbeRejectReason.AVATAR_OCR_EDGE_OVERSIZE)

        // Secondary sample defense-in-depth: valid dominantDispersedProof paired with forged central-only / two-tone / linear / checker samples MUST reject
        run {
            val validObs = recognizeSyntheticChatFrame(
                blocks = baseBlocks + fullAvatarBoxHigh,
                widthPx = 1080,
                heightPx = 2400,
                pixelReader = buildScenePixels(avatarFillMode = "dominant_dispersed_portrait"),
            ).firstNotNullOf { it.historyMediaBoundaryObservation }

            val centralSamples = IntArray(48) { idx ->
                if (idx < 36) {
                    val ix = idx % 6
                    val iy = idx / 6
                    if (ix in 2..3 && iy in 2..3) {
                        intArrayOf(0xFFE63946.toInt(), 0xFF2A9D8F.toInt(), 0xFFF4A261.toInt(), 0xFF6D28D9.toInt())[(ix - 2) * 2 + (iy - 2)]
                    } else {
                        0xFFD0DEE8.toInt()
                    }
                } else 0xFFD0DEE8.toInt()
            }
            val twoToneSamples = IntArray(48) { idx ->
                if (idx < 36 && (idx % 3 == 0)) 0xFF1E293B.toInt() else 0xFFD0DEE8.toInt()
            }
            val threeToneSamples = IntArray(48) { idx ->
                when {
                    idx >= 36 -> 0xFFD0DEE8.toInt()
                    idx % 7 == 0 -> 0xFFE63946.toInt()
                    idx % 3 == 0 -> 0xFF1E293B.toInt()
                    else -> 0xFFD0DEE8.toInt()
                }
            }
            for (forgedSamples in listOf(centralSamples, twoToneSamples, threeToneSamples)) {
                val forgedObs = validObs.copy(avatarInnerSamples = forgedSamples)
                val forgedBlocks = baseBlocks.mapIndexed { i, b ->
                    if (i == 0) b.copy(historyMediaBoundaryObservation = forgedObs) else b
                } + fullAvatarBoxHigh
                val eng = WeChatLiveReceptionEngine()
                assertEquals(
                    LiveReceptionStatus.IDLE,
                    eng.enableFromOcr(
                        forgedBlocks, obs, guardDec, custSess,
                        wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                    ).status,
                )
            }
        }

        // Cross-frame polling: if frame 2 degrades to central-only / noise / diagonal periodic / glyphs / half-solid / sharp rect -> PAUSED LIVE_ANCHOR_LOST
        for (badPixels in listOf(
            buildScenePixels(avatarFillMode = "central_detail_only"),
            buildScenePixels(avatarFillMode = "dominant_plus_salt_pepper_noise"),
            buildScenePixels(avatarFillMode = "dominant_diagonal_periodic"),
            buildScenePixels(avatarFillMode = "dominant_multicolor_glyphs"),
            buildScenePixels(avatarFillMode = "half_solid_half_dispersed"),
            buildScenePixels(avatarFillMode = "caption_banner_mid"),
            buildScenePixels(roundedAvatar = false),
        )) {
            val goodBase = recognizeSyntheticChatFrame(
                blocks = baseBlocks + fullAvatarBoxHigh,
                widthPx = 1080,
                heightPx = 2400,
                pixelReader = buildScenePixels(avatarFillMode = "dominant_dispersed_portrait"),
            )
            val eng = WeChatLiveReceptionEngine()
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                eng.enableFromOcr(
                    goodBase, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
            val badStep = recognizeSyntheticChatFrame(
                blocks = baseBlocks + fullAvatarBoxHigh,
                widthPx = 1080,
                heightPx = 2400,
                pixelReader = badPixels,
            )
            val stepRes = eng.stepFromOcr(
                badStep, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 1_000L, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.PAUSED, stepRes.status)
            assertEquals("LIVE_ANCHOR_LOST", stepRes.errorCode)
            assertEquals(0, stepRes.newlyQueuedCount)
        }
    }

    @Test
    fun testLongPeriodTilingMatrixRejectionAndSmoothSecondaryHarmonicPositive() {
        val (guardDec, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_av_per_01",
            contactTitle = "周期平铺测试客户",
            contactWechatId = "wxid_cust_av_per_1",
            verificationId = "cv_av_per_1",
            subscriptionId = "sub_av_per_1",
            baseTimeMs = 1_767_240_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 999, nowMs = 1_767_240_001_000L)
        val canvas = 0xFFEDEDED.toInt()
        val inputRgb = 0xFFF7F7F7.toInt()
        val dividerGray = 0xFFD9D9D9.toInt()
        val textGray = 0xFF888888.toInt()
        val mediaFill = 0xFF2D6A4F.toInt()
        val mediaStripe = 0xFF52B788.toInt()

        fun mkRgb(r: Int, g: Int, b: Int): Int =
            (0xFF shl 24) or ((r.coerceIn(0, 255) and 0xFF) shl 16) or ((g.coerceIn(0, 255) and 0xFF) shl 8) or (b.coerceIn(0, 255) and 0xFF)

        fun glyphStrokePixel(px: Int, py: Int, rx: Int, ry: Int, rw: Int, rh: Int): Boolean {
            if (px !in rx until (rx + rw) || py !in ry until (ry + rh)) return false
            val gx = px - rx
            val gy = py - ry
            if (gx % 24 >= 16) return false
            return (gy in 4 until (rh - 4)) && ((gx % 6 < 3) || (gy % 10 < 3))
        }

        fun irregularRgb(dx: Int, dy: Int): Int {
            val jitter = ((dx * 15731 + dy * 71337 + dx * dy * 17) xor (dx * dy * 193)) and 31
            val f = (dx - 50) * (dx - 50) + (dy - 48) * (dy - 48)
            return when {
                f < 700 -> mkRgb(158 + dx / 4 + jitter, 118 + dy / 3 + jitter / 2, 47 + jitter + f / 12)
                dy > 66 + dx / 5 -> mkRgb(36 + jitter + dx / 3, 108 + jitter + dy / 2, 48 + jitter + dx / 2)
                else -> mkRgb(50 + jitter + dx / 2, 75 + jitter + dy, 198 - jitter - dx / 3)
            }
        }

        fun buildFramePixels(avatarColorAt: (Int, Int) -> Int): (Int, Int) -> Int {
            val avL = 32
            val avT = 1512
            val avSize = 109
            val avR = avL + avSize - 1
            val avB = avT + avSize - 1
            val mdL = 171
            val mdR = 470
            val mdT = 1512
            val mdB = 2051
            val trX = 384
            val trW = 310
            val trY = 2096
            val trH = 37
            val inputTopPx = 2198
            return { px, py ->
                val dx = px - avL
                val dy = py - avT
                val u = minOf(dx, 108 - dx)
                val v = minOf(dy, 108 - dy)
                val a = maxOf(0, 27 - 2 * u)
                val b = maxOf(0, 27 - 2 * v)
                when {
                    py in (inputTopPx - 4) until inputTopPx -> dividerGray
                    py >= inputTopPx -> inputRgb
                    dx in 0..108 && dy in 0..108 && a * a + b * b <= 784 -> avatarColorAt(dx, dy)
                    px in mdL..mdR && py in mdT..mdB -> if ((px - mdL) % 24 < 12) mediaFill else mediaStripe
                    glyphStrokePixel(px, py, trX, trY, trW, trH) -> textGray
                    else -> canvas
                }
            }
        }

        val trailingText = "长按图片可保存"
        val baseBlocks = listOf(
            OcrLineBlock("周期平铺测试客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock(trailingText, intArrayOf(356, 882, 642, 898), confidence = 0.93f),
        )
        val fullAvatarBox = OcrLineBlock("云", intArrayOf(30, 637, 130, 682), confidence = 0.92f)

        // 1. 13 periods x 7 modes (78 periodic patterns MUST reject; 13 natural mirror/perturbed controls MUST accept)
        val periods = intArrayOf(6, 8, 10, 11, 12, 14, 16, 18, 20, 22, 24, 28, 32)
        val modes = listOf("tile", "row", "col", "diagonal", "tileflip", "band", "natural")
        for (period in periods) {
            for (mode in modes) {
                val label = "${mode}_$period"
                val pixels = buildFramePixels { dx, dy ->
                    var sx = dx
                    var sy = dy
                    when (mode) {
                        "tile" -> {
                            sx = 31 + dx % period
                            sy = 28 + dy % period
                        }
                        "row" -> sy = 18 + dy % period
                        "col" -> sx = 28 + dx % period
                        "diagonal" -> {
                            sx = 34 + (dx + dy) % period
                            sy = 16 + (dx - dy + period * 50) % period
                        }
                        "tileflip" -> {
                            sx = 12 + kotlin.math.abs(2 * (dx % period) - period)
                            sy = 30 + kotlin.math.abs(2 * (dy % period) - period)
                        }
                        "band" -> sy = 10 + ((dy / period) % 2) * 30 + (dy % period)
                        "natural" -> sx = if (period % 4 == 0) dx else 108 - dx
                    }
                    var c = irregularRgb(sx, sy)
                    if (mode == "natural" && period > 8) {
                        c = (c and 0xFFFEFEFE.toInt()) + 0x010101
                    }
                    c
                }
                val sampled = recognizeSyntheticChatFrame(
                    blocks = baseBlocks + fullAvatarBox,
                    widthPx = 1080,
                    heightPx = 2376,
                    pixelReader = pixels,
                )
                val eng = WeChatLiveReceptionEngine()
                val res = eng.enableFromOcr(
                    sampled, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                )
                if (mode == "natural") {
                    assertEquals(label, LiveReceptionStatus.ACTIVE, res.status)
                    assertEquals(label, 0, res.newlyQueuedCount)
                } else {
                    assertEquals(label, LiveReceptionStatus.IDLE, res.status)
                    assertEquals(label, 0, res.newlyQueuedCount)
                    if (com.touchlink.android.BuildConfig.DEBUG) {
                        assertTrue(
                            "$label got ${res.mediaBoundaryProbeDiag}",
                            res.mediaBoundaryProbeDiag.contains("reason=AVATAR_OCR_SILHOUETTE_LOW_TEXTURE"),
                        )
                    }
                }
            }
        }

        // 2. Smooth local secondary-dominant patch (40x40 contiguous same-tone coat/hair where p == p+v == p+2v
        // along (10,0) and (5,5) with zero oscillation) + dispersed multi-tone details MUST pass!
        val smoothPatchDispersedPixels = buildFramePixels { dx, dy ->
            val hash = ((dx * 73 + dy * 139) xor (dx * 19 - dy * 47))
            val nr = ((hash and 3) - 1)
            val ng = (((hash shr 2) and 3) - 1)
            val nb = (((hash shr 4) and 3) - 1)
            val inSmoothCoat = dx in 30..72 && dy in 54..96
            val dFace = kotlin.math.hypot((dx - 50.0) * 1.1, (dy - 39.0) * 1.0)
            val dQ0 = kotlin.math.hypot(dx - 17.0, dy - 18.0)
            val dQ1 = kotlin.math.hypot(dx - 91.0, dy - 20.0)
            val dQ2 = kotlin.math.hypot(dx - 16.0, dy - 87.0)
            val dQ3 = kotlin.math.hypot(dx - 90.0, dy - 87.0)
            when {
                inSmoothCoat -> mkRgb(44 + nr * 2, 56 + ng * 2, 82 + nb * 2)
                dFace < 13.5 -> when {
                    dy < 32 -> mkRgb(44 + nr * 2, 56 + ng * 2, 82 + nb * 2)
                    kotlin.math.hypot(dx - 45.0, dy - 38.0) < 2.6 || kotlin.math.hypot(dx - 55.0, dy - 38.0) < 2.6 ->
                        mkRgb(20 + nr, 20 + ng, 26 + nb)
                    else -> mkRgb((226 - dFace + nr).toInt(), (174 - dFace + ng).toInt(), (142 - dFace * 0.6 + nb).toInt())
                }
                dQ0 < 10.5 -> if (dx < 17) mkRgb(56 + nr, 144 + ng, 74 + nb) else mkRgb(230 + nr, 118 + ng, 72 + nb)
                dQ1 < 10.5 -> if (dy < 20) mkRgb(236 + nr, 184 + ng, 62 + nb) else mkRgb(142 + nr, 86 + ng, 176 + nb)
                dQ2 < 10.5 -> if (dy < 87) mkRgb(48 + nr, 156 + ng, 148 + nb) else mkRgb(210 + nr, 82 + ng, 108 + nb)
                dQ3 < 10.5 -> if (dx < 90) mkRgb(194 + nr, 112 + ng, 50 + nb) else mkRgb(82 + nr, 138 + ng, 198 + nb)
                else -> mkRgb(214 + nr, 224 + ng, 236 + nb)
            }
        }
        val smoothSampled = recognizeSyntheticChatFrame(
            blocks = baseBlocks + fullAvatarBox,
            widthPx = 1080,
            heightPx = 2376,
            pixelReader = smoothPatchDispersedPixels,
        )
        val smoothObs = smoothSampled.firstNotNullOf { it.historyMediaBoundaryObservation }
        assertNotNull("probe=${smoothObs.baselineProbe} diag=${smoothObs.rejectReasonCode}", smoothObs.avatarSilhouetteProof)
        val smoothProof = smoothObs.avatarSilhouetteProof!!
        assertTrue(smoothProof.dominantDispersedProof?.isValid(smoothProof) == true)
        assertTrue(smoothObs.hasValidOversizeNaturalAvatarSilhouetteProof())
        val smoothEng = WeChatLiveReceptionEngine()
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            smoothEng.enableFromOcr(
                smoothSampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            ).status,
        )

        // 3. Tiling a real-style dominant-dispersed portrait by row_24 / col_24 / tile_24 / band_24 MUST still reject
        for (tMode in listOf("row", "col", "tile", "band")) {
            val tiledPixels = buildFramePixels { dx, dy ->
                val sx = if (tMode == "col" || tMode == "tile") 28 + dx % 24 else dx
                val sy = when (tMode) {
                    "row", "tile" -> 18 + dy % 24
                    "band" -> 10 + ((dy / 24) % 2) * 30 + (dy % 24)
                    else -> dy
                }
                val hash = ((sx * 73 + sy * 139) xor (sx * 19 - sy * 47))
                val nr = ((hash and 3) - 1)
                val ng = (((hash shr 2) and 3) - 1)
                val nb = (((hash shr 4) and 3) - 1)
                when {
                    sx in 30..72 && sy in 54..96 -> mkRgb(44, 56, 82)
                    kotlin.math.hypot(sx - 17.0, sy - 18.0) < 10.5 -> mkRgb(56 + nr, 144 + ng, 74 + nb)
                    kotlin.math.hypot(sx - 91.0, sy - 20.0) < 10.5 -> mkRgb(236 + nr, 184 + ng, 62 + nb)
                    kotlin.math.hypot(sx - 16.0, sy - 87.0) < 10.5 -> mkRgb(48 + nr, 156 + ng, 148 + nb)
                    kotlin.math.hypot(sx - 90.0, sy - 87.0) < 10.5 -> mkRgb(194 + nr, 112 + ng, 50 + nb)
                    else -> mkRgb(214 + nr, 224 + ng, 236 + nb)
                }
            }
            val sampled = recognizeSyntheticChatFrame(
                blocks = baseBlocks + fullAvatarBox,
                widthPx = 1080,
                heightPx = 2376,
                pixelReader = tiledPixels,
            )
            val eng = WeChatLiveReceptionEngine()
            assertEquals(
                "tiled_dom_$tMode",
                LiveReceptionStatus.IDLE,
                eng.enableFromOcr(
                    sampled, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
        }
    }

    @Test
    fun testDualToneTrailingImageHintSecondaryCorroborationAndCrossFrameContinuity() = kotlinx.coroutines.runBlocking {
        val (guardDec, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_dualtone_01",
            contactTitle = "双色提示客户",
            contactWechatId = "wxid_cust_dualtone_1",
            verificationId = "cv_dualtone_1",
            subscriptionId = "sub_dualtone_1",
            baseTimeMs = 1_766_900_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 905, nowMs = 1_766_900_001_000L)

        val canvas = 0xFFEDEDED.toInt()
        val dividerGray = 0xFFD9D9D9.toInt()
        val whiteBox = 0xFFFFFFFF.toInt()
        val iconDark = 0xFF333333.toInt()
        val textGray = 0xFF888888.toInt()
        val linkBlue = 0xFF576B95.toInt()
        val avatarFill = 0xFF3A7BD5.toInt()
        val avatarStripe = 0xFF2B5EA8.toInt()
        val mediaFill = 0xFF2D6A4F.toInt()
        val mediaStripe = 0xFF52B788.toInt()
        val rightCard = SyntheticRect(520, 760, 400, 260, 0xFFFFFFFF.toInt(), 0xFFD9E2EC.toInt())
        val rightAv = SyntheticRect(939, 760, 109, 109, 0xFF8C52FF.toInt())

        fun isInCircle(px: Int, py: Int, cx: Int, cy: Int, r: Int): Boolean {
            val dx = px - cx
            val dy = py - cy
            return dx * dx + dy * dy <= r * r
        }

        fun glyphStrokePixel(px: Int, py: Int, rx: Int, ry: Int, rw: Int, rh: Int): Boolean {
            if (px !in rx until (rx + rw) || py !in ry until (ry + rh)) return false
            val gx = px - rx
            val gy = py - ry
            val charCell = gx % 24
            if (charCell >= 16) return false
            val rowInGlyph = gy in 4 until (rh - 4)
            return rowInGlyph && ((charCell % 6 < 3) || (gy % 10 < 3))
        }

        fun buildDualToneLayoutPixels(
            shiftUpPx: Int = 0,
            newBubble: SyntheticRect? = null,
            newAvatar: SyntheticRect? = null,
        ): (Int, Int) -> Int {
            val widthPx = 1080
            val heightPx = 2376
            val avRect = SyntheticRect(32, 1512 - shiftUpPx, 109, 109, avatarFill, avatarStripe)
            val mdRect = SyntheticRect(171, 1512 - shiftUpPx, 300, 540, mediaFill, mediaStripe)
            val trX = 385
            val trW = 308
            val trSplitX = trX + 122
            val trY = 2096 - shiftUpPx
            val trH = 37
            val divY = 2174
            val barTop = 2198
            val barBot = 2304
            val barMidY = (barTop + barBot) / 2
            return { px, py ->
                when {
                    py in divY until (divY + 2) -> dividerGray
                    py in barTop..barBot && px in 156..820 -> whiteBox
                    isInCircle(px, py, 82, barMidY, 38) -> iconDark
                    isInCircle(px, py, 882, barMidY, 38) -> iconDark
                    isInCircle(px, py, 990, barMidY, 38) -> iconDark
                    rightCard.contains(px, py - shiftUpPx) -> rightCard.colorAt(px, py - shiftUpPx)
                    rightAv.contains(px, py - shiftUpPx) -> rightAv.colorAt(px, py - shiftUpPx)
                    avRect.contains(px, py) -> avRect.colorAt(px, py)
                    mdRect.contains(px, py) -> mdRect.colorAt(px, py)
                    newAvatar != null && newAvatar.contains(px, py) -> newAvatar.colorAt(px, py)
                    newBubble != null && newBubble.contains(px, py) -> newBubble.colorAt(px, py)
                    glyphStrokePixel(px, py, trX, trY, trW, trH) -> if (px < trSplitX) textGray else linkBlue
                    else -> canvas
                }
            }
        }

        val dualPixels = buildDualToneLayoutPixels()

        // 1) Whitespace-folded dual-tone corroboration ("把图片 添加到笔记" 0.52f + "把图片添加到笔记" 0.99f)
        //    + cross-frame whitespace fluctuation ("把图片添加到笔记" 0.95f) + new inbound message below
        val spaceSplitBlocks = listOf(
            OcrLineBlock("双色提示客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock(
                text = "把图片 添加到笔记",
                boundsNorm = intArrayOf(356, 882, 642, 898),
                confidence = 0.52f,
                secondaryText = "把图片添加到笔记",
                secondaryConfidence = 0.99f,
            ),
        )
        val sampledSpace = recognizeSyntheticChatFrame(spaceSplitBlocks, pixelReader = dualPixels)
        val engSpace = WeChatLiveReceptionEngine()
        val resSpace = engSpace.enableFromOcr(
            sampledSpace, obs, guardDec, custSess,
            wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, resSpace.status)
        assertEquals(0, resSpace.newlyQueuedCount)

        // Cross-frame STEP where ML Kit no longer inserts the space -> stays ACTIVE, 0 queued
        val noSpaceStepBlocks = listOf(
            OcrLineBlock("双色提示客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock("把图片添加到笔记", intArrayOf(356, 882, 642, 898), confidence = 0.95f),
        )
        val sampledNoSpaceStep = recognizeSyntheticChatFrame(noSpaceStepBlocks, pixelReader = dualPixels)
        val stepSame = engSpace.stepFromOcr(
            sampledNoSpaceStep, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
            wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 1_000L, explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, stepSame.status)
        assertEquals(0, stepSame.newlyQueuedCount)

        // Scrolled STEP with new inbound left bubble below trailing hint -> +1 queued
        val scrolledPixels = buildDualToneLayoutPixels(
            shiftUpPx = 220,
            newBubble = SyntheticRect(171, 1970, 460, 100, whiteBox),
            newAvatar = SyntheticRect(32, 1970, 109, 109, avatarFill, avatarStripe),
        )
        val scrolledBlocks = listOf(
            OcrLineBlock("双色提示客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 260, 845, 305), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 470, 560, 505), confidence = 0.96f),
            OcrLineBlock("把图片添加到笔记", intArrayOf(356, 789, 642, 805), confidence = 0.94f),
            OcrLineBlock("麻烦确认下发货时间", intArrayOf(175, 835, 540, 868), confidence = 0.97f),
        )
        val stepNew = engSpace.stepFromOcr(
            recognizeSyntheticChatFrame(scrolledBlocks, pixelReader = scrolledPixels),
            obs.copy(nowMs = obs.nowMs + 2_000L), guardDec, custSess,
            wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 2_000L, explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, stepNew.status)
        assertEquals(1, stepNew.newlyQueuedCount)
        assertEquals("麻烦确认下发货时间", engSpace.peekNextPending()?.contentText)

        // 2) 1-char faint gray primary misread ("吧图片 添加到笔记" 0.48f) corroborated by strict trailing hint ("把图片添加到笔记" 0.98f)
        //    AND clean high-confidence upper right bubble (matchedTrailingCount == 1 without blurred upper right)
        for (upperConf in listOf(0.42f, 0.95f)) {
            val oneCharDiffBlocks = listOf(
                OcrLineBlock("双色提示客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片内容", intArrayOf(500, 350, 845, 395), confidence = upperConf),
                OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
                OcrLineBlock(
                    text = "吧图片 添加到笔记",
                    boundsNorm = intArrayOf(356, 882, 642, 898),
                    confidence = 0.48f,
                    secondaryText = "把图片添加到笔记",
                    secondaryConfidence = 0.98f,
                ),
            )
            val e = WeChatLiveReceptionEngine()
            val r = e.enableFromOcr(
                recognizeSyntheticChatFrame(oneCharDiffBlocks, pixelReader = dualPixels),
                obs, guardDec, custSess, wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals("upperConf=$upperConf", LiveReceptionStatus.ACTIVE, r.status)
            assertEquals(0, r.newlyQueuedCount)
        }

        // 3) Bounded 1-shot pixel-row exact probe recovers clipped low-conf trailing hint in recognizeWithDriver
        var exactProbeCalls = 0
        val driverBlocks = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2376,
            pixelReader = dualPixels,
            recycleBitmap = {},
            meRowReader = null,
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray) =
                        if (b[1] >= 800) LocalScreenOcrCapture.SecondaryLineResult("图片添加到笔记", 0.61f) else null
                    override fun recognizeLineExact(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray): LocalScreenOcrCapture.SecondaryLineResult {
                        exactProbeCalls++
                        return LocalScreenOcrCapture.SecondaryLineResult("把图片添加到笔记", 0.98f)
                    }
                    override fun close() {}
                }
            },
            startRecognition = { _, done ->
                done(
                    Result.success(
                        listOf(
                            OcrLineBlock("双色提示客户", intArrayOf(380, 55, 620, 110), confidence = 0.96f),
                            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                            OcrLineBlock("图片 添加到笔记", intArrayOf(372, 882, 642, 898), confidence = 0.51f),
                        ),
                    ),
                ) {}
            },
        )
        assertEquals(1, exactProbeCalls)
        val engExact = WeChatLiveReceptionEngine()
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            engExact.enableFromOcr(
                driverBlocks, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            ).status,
        )

        // 4) Negative controls: uncorroborated low-conf, risk secondary, non-hint secondary chat text, unrelated hint, and changed step text MUST reject
        val negativeCases = listOf(
            "uncorroborated_low_conf" to Pair(
                OcrLineBlock("把图片 添加到笔记", intArrayOf(356, 882, 642, 898), confidence = 0.48f),
                "LIVE_MEDIA_DIAG reason=TRAILING_LOW_CONF",
            ),
            "risk_in_secondary" to Pair(
                OcrLineBlock(
                    text = "把图片 添加到笔记",
                    boundsNorm = intArrayOf(356, 882, 642, 898),
                    confidence = 0.48f,
                    secondaryText = "对方撤回了一条消息",
                    secondaryConfidence = 0.99f,
                ),
                "LIVE_MEDIA_DIAG reason=TRAILING_RISK_TEXT",
            ),
            "non_hint_chat_secondary" to Pair(
                OcrLineBlock(
                    text = "把图片 添加到笔记",
                    boundsNorm = intArrayOf(356, 882, 642, 898),
                    confidence = 0.48f,
                    secondaryText = "你好请问多少钱",
                    secondaryConfidence = 0.99f,
                ),
                "LIVE_MEDIA_DIAG reason=TRAILING_LOW_CONF",
            ),
            "unrelated_hint_low_overlap" to Pair(
                OcrLineBlock(
                    text = "今天天气真不错",
                    boundsNorm = intArrayOf(356, 882, 642, 898),
                    confidence = 0.48f,
                    secondaryText = "点击图片查看原图",
                    secondaryConfidence = 0.99f,
                ),
                "LIVE_MEDIA_DIAG reason=TRAILING_LOW_CONF",
            ),
        )
        for ((label, spec) in negativeCases) {
            val (trBlk, expectedDiag) = spec
            val blks = listOf(
                OcrLineBlock("双色提示客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
                trBlk,
            )
            val eNeg = WeChatLiveReceptionEngine()
            val rNeg = eNeg.enableFromOcr(
                recognizeSyntheticChatFrame(blks, pixelReader = dualPixels),
                obs, guardDec, custSess, wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(label, LiveReceptionStatus.IDLE, rNeg.status)
            assertEquals(label, 0, eNeg.getPendingCount())
            if (com.touchlink.android.BuildConfig.DEBUG) {
                assertEquals(label, expectedDiag, rNeg.mediaBoundaryRejectDiag)
            }
        }

        // Cross-frame trailing text change to a DIFFERENT valid hint MUST still pause with LIVE_ANCHOR_LOST and 0 queued
        val engChange = WeChatLiveReceptionEngine()
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            engChange.enableFromOcr(
                sampledSpace, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            ).status,
        )
        val changedStepBlocks = listOf(
            OcrLineBlock("双色提示客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 350, 845, 395), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock("把图片添加到收藏", intArrayOf(356, 882, 642, 898), confidence = 0.96f),
        )
        val stepChanged = engChange.stepFromOcr(
            recognizeSyntheticChatFrame(changedStepBlocks, pixelReader = dualPixels),
            obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
            wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 1_000L, explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, stepChanged.status)
        assertEquals("LIVE_ANCHOR_LOST", stepChanged.errorCode)
        assertEquals(0, stepChanged.newlyQueuedCount)

        // 5) Multi-line right-aligned rich card above media with shorter inner lines (x1=240..360, x2=540..680)
        //    resolves RIGHT_SELF via pixel card container extent, while centered uncontained notice pill / left card still block!
        val richRightCard = SyntheticRect(205, 680, 710, 340, 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt())
        fun buildRichRightCardPixels(): (Int, Int) -> Int {
            val base = buildDualToneLayoutPixels()
            return { px, py ->
                if (richRightCard.contains(px, py)) 0xFFFFFFFF.toInt() else base(px, py)
            }
        }
        val richCardBlocks = listOf(
            OcrLineBlock("双色提示客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("商品规格卡片长标题第一行", intArrayOf(225, 300, 820, 330), confidence = 0.92f),
            OcrLineBlock("短副标题说明", intArrayOf(255, 348, 560, 376), confidence = 0.45f),
            OcrLineBlock("规格摘要子项", intArrayOf(360, 392, 660, 420), confidence = 0.91f),
            OcrLineBlock("15:10", intArrayOf(440, 560, 560, 595), confidence = 0.96f),
            OcrLineBlock("把图片添加到笔记", intArrayOf(356, 882, 642, 898), confidence = 0.95f),
        )
        val engRich = WeChatLiveReceptionEngine()
        val sampledRich = recognizeSyntheticChatFrame(richCardBlocks, pixelReader = buildRichRightCardPixels())
        assertTrue(sampledRich[1].bubbleId.isNotBlank())
        assertEquals(sampledRich[1].bubbleId, sampledRich[2].bubbleId)
        assertEquals(sampledRich[2].bubbleId, sampledRich[3].bubbleId)
        val resRich = engRich.enableFromOcr(
            sampledRich,
            obs, guardDec, custSess, wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, resRich.status)
        assertEquals(0, resRich.newlyQueuedCount)

        // Risk keyword ("订单") inside a right-aligned card MUST still refuse card-side recovery and reject!
        val riskRightCardBlocks = richCardBlocks.map {
            if (it.text == "规格摘要子项") it.copy(text = "订单摘要子项", confidence = 0.55f) else it
        }
        val engRiskCard = WeChatLiveReceptionEngine()
        assertEquals(
            LiveReceptionStatus.IDLE,
            engRiskCard.enableFromOcr(
                recognizeSyntheticChatFrame(riskRightCardBlocks, pixelReader = buildRichRightCardPixels()),
                obs, guardDec, custSess, wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            ).status,
        )

        // Uncontained centered/ambiguous gray notice pill [360..640] above media MUST remain AMBIGUOUS and reject!
        val centerPill = SyntheticRect(388, 820, 304, 80, 0xFFDADADA.toInt(), 0xFFDADADA.toInt())
        val centerPillPixels: (Int, Int) -> Int = { px, py ->
            if (centerPill.contains(px, py)) 0xFFDADADA.toInt() else dualPixels(px, py)
        }
        val centerPillBlocks = listOf(
            OcrLineBlock("双色提示客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 310, 845, 338), confidence = 0.42f),
            OcrLineBlock("某条居中未知胶囊提示", intArrayOf(375, 350, 625, 374), confidence = 0.55f),
            OcrLineBlock("把图片添加到笔记", intArrayOf(356, 882, 642, 898), confidence = 0.95f),
        )
        val engPill = WeChatLiveReceptionEngine()
        val resPill = engPill.enableFromOcr(
            recognizeSyntheticChatFrame(centerPillBlocks, pixelReader = centerPillPixels),
            obs, guardDec, custSess, wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.IDLE, resPill.status)

        // Left-aligned card [171..771] at y=420..660 (clear right margin) with indented inner line [270..560]
        // MUST resolve LEFT_INBOUND and reject low-conf inbound with OCR_LOW_CONFIDENCE!
        val leftRichCard = SyntheticRect(171, 420, 600, 240, 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt())
        val leftRichAv = SyntheticRect(32, 420, 109, 109, avatarFill, avatarStripe)
        val leftCardPixels: (Int, Int) -> Int = { px, py ->
            when {
                leftRichCard.contains(px, py) -> 0xFFFFFFFF.toInt()
                leftRichAv.contains(px, py) -> leftRichAv.colorAt(px, py)
                else -> dualPixels(px, py)
            }
        }
        val leftCardBlocks = listOf(
            OcrLineBlock("双色提示客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("客户缩略图旁模糊短行", intArrayOf(270, 210, 560, 240), confidence = 0.45f),
            OcrLineBlock("把图片添加到笔记", intArrayOf(356, 882, 642, 898), confidence = 0.95f),
        )
        val engLeftCard = WeChatLiveReceptionEngine()
        val resLeftCard = engLeftCard.enableFromOcr(
            recognizeSyntheticChatFrame(leftCardBlocks, pixelReader = leftCardPixels),
            obs, guardDec, custSess, wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.IDLE, resLeftCard.status)
        assertEquals("OCR_LOW_CONFIDENCE", resLeftCard.errorCode)

        // Multi-line high-confidence incoming LEFT_INBOUND card [171..771] (normX ~158..714) with differently
        // indented lines (x=270..560, x=350..640, and footer x=185..330) MUST group into ONE container & ONE message!
        val multiLineLeftCard = SyntheticRect(171, 420, 600, 320, 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt())
        val multiLineLeftAv = SyntheticRect(32, 420, 109, 109, avatarFill, avatarStripe)
        val multiLineLeftPixels: (Int, Int) -> Int = { px, py ->
            when {
                multiLineLeftCard.contains(px, py) -> 0xFFFFFFFF.toInt()
                multiLineLeftAv.contains(px, py) -> multiLineLeftAv.colorAt(px, py)
                else -> dualPixels(px, py)
            }
        }
        val multiLineLeftBlocks = listOf(
            OcrLineBlock("双色提示客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("客户卡片缩进标题", intArrayOf(270, 192, 560, 220), confidence = 0.97f),
            OcrLineBlock("更深缩进规格详情", intArrayOf(350, 236, 640, 264), confidence = 0.96f),
            OcrLineBlock("卡片来源页脚", intArrayOf(185, 280, 330, 304), confidence = 0.95f),
        )
        val sampledMultiLeft = LocalScreenOcrCapture.assignBubbleContainersFromSampler(
            blocks = multiLineLeftBlocks,
            widthPx = 1080,
            heightPx = 2376,
            pixelReader = multiLineLeftPixels,
        )
        assertTrue(sampledMultiLeft[1].hasBubbleContainerProof)
        assertTrue(sampledMultiLeft[1].bubbleId.isNotBlank())
        assertEquals(sampledMultiLeft[1].bubbleId, sampledMultiLeft[2].bubbleId)
        assertEquals(sampledMultiLeft[2].bubbleId, sampledMultiLeft[3].bubbleId)
        val parsedMultiLeft = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
            blocks = sampledMultiLeft,
            requiredTargetName = "双色提示客户",
        )
        assertTrue(parsedMultiLeft.errorCode, parsedMultiLeft.ok)
        val inboundMultiLeft = parsedMultiLeft.items.filter {
            it.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
        }
        assertEquals(1, inboundMultiLeft.size)
        assertEquals("客户卡片缩进标题更深缩进规格详情卡片来源页脚", inboundMultiLeft[0].text)

        // Also verify through live reception step: incoming multi-line left card queues 1 message, NOT 2 fragments!
        val stepMultiCardPixels = buildDualToneLayoutPixels(
            shiftUpPx = 220,
            newBubble = SyntheticRect(171, 1945, 600, 195, whiteBox),
            newAvatar = SyntheticRect(32, 1945, 109, 109, avatarFill, avatarStripe),
        )
        val engStepMulti = WeChatLiveReceptionEngine()
        assertEquals(
            LiveReceptionStatus.ACTIVE,
            engStepMulti.enableFromOcr(
                sampledSpace, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            ).status,
        )
        val stepMultiBlocks = listOf(
            OcrLineBlock("双色提示客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 260, 845, 305), confidence = 0.42f),
            OcrLineBlock("15:10", intArrayOf(440, 470, 560, 505), confidence = 0.96f),
            OcrLineBlock("把图片添加到笔记", intArrayOf(356, 789, 642, 805), confidence = 0.95f),
            OcrLineBlock("客户卡片第一行", intArrayOf(270, 826, 560, 850), confidence = 0.97f),
            OcrLineBlock("客户卡片第二行", intArrayOf(350, 868, 640, 892), confidence = 0.96f),
        )
        val stepMultiRes = engStepMulti.stepFromOcr(
            recognizeSyntheticChatFrame(stepMultiBlocks, pixelReader = stepMultiCardPixels),
            obs.copy(nowMs = obs.nowMs + 1_500L), guardDec, custSess,
            wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 1_500L, explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, stepMultiRes.status)
        assertEquals(1, stepMultiRes.newlyQueuedCount)
        assertEquals("客户卡片第一行客户卡片第二行", engStepMulti.peekNextPending()?.contentText)

        // Multi-line incoming card with one low-confidence inner line MUST reject as low-conf, never emitting fragment 1!
        val mixedConfBlocks = listOf(
            OcrLineBlock("双色提示客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("客户卡片缩进标题", intArrayOf(270, 192, 560, 220), confidence = 0.97f),
            OcrLineBlock("模糊副标题", intArrayOf(350, 236, 640, 264), confidence = 0.44f),
            OcrLineBlock("把图片添加到笔记", intArrayOf(356, 882, 642, 898), confidence = 0.95f),
        )
        val mixedConfMultiLeft = recognizeSyntheticChatFrame(mixedConfBlocks, pixelReader = multiLineLeftPixels)
        val parsedMixedConfLeft = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
            blocks = mixedConfMultiLeft,
            requiredTargetName = "双色提示客户",
        )
        assertTrue(parsedMixedConfLeft.hasLowConfidenceInbound)
        val mixedInboundItems = parsedMixedConfLeft.items.filter {
            it.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND
        }
        assertEquals(1, mixedInboundItems.size)
        assertFalse(mixedInboundItems[0].hasCorroboratedConfidence)
        val engMixedConf = WeChatLiveReceptionEngine()
        val resMixedConf = engMixedConf.enableFromOcr(
            mixedConfMultiLeft, obs, guardDec, custSess,
            wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.IDLE, resMixedConf.status)
        assertEquals("OCR_LOW_CONFIDENCE", resMixedConf.errorCode)
        assertEquals(0, engMixedConf.getPendingCount())

        // Two separate stacked high-confidence LEFT_INBOUND cards separated by #EDEDED canvas MUST remain 2 messages!
        val stackedLeftCard1 = SyntheticRect(171, 420, 600, 130, 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt())
        val stackedLeftAv1 = SyntheticRect(32, 420, 109, 109, avatarFill, avatarStripe)
        val stackedLeftCard2 = SyntheticRect(171, 580, 600, 130, 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt())
        val stackedLeftAv2 = SyntheticRect(32, 580, 109, 109, avatarFill, avatarStripe)
        val twoCardsPixels: (Int, Int) -> Int = { px, py ->
            when {
                stackedLeftCard1.contains(px, py) || stackedLeftCard2.contains(px, py) -> 0xFFFFFFFF.toInt()
                stackedLeftAv1.contains(px, py) -> stackedLeftAv1.colorAt(px, py)
                stackedLeftAv2.contains(px, py) -> stackedLeftAv2.colorAt(px, py)
                else -> 0xFFEDEDED.toInt()
            }
        }
        val twoCardsSampled = LocalScreenOcrCapture.assignBubbleContainersFromSampler(
            blocks = listOf(
                OcrLineBlock("双色提示客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("第一张卡片短行", intArrayOf(270, 198, 560, 224), confidence = 0.97f),
                OcrLineBlock("第二张卡片缩进行", intArrayOf(350, 258, 640, 284), confidence = 0.96f),
            ),
            widthPx = 1080,
            heightPx = 2376,
            pixelReader = twoCardsPixels,
        )
        assertNotEquals(twoCardsSampled[1].bubbleId, twoCardsSampled[2].bubbleId)
        val parsedTwoCards = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(
            blocks = twoCardsSampled,
            requiredTargetName = "双色提示客户",
        )
        assertTrue(parsedTwoCards.errorCode, parsedTwoCards.ok)
        assertEquals(
            listOf("第一张卡片短行", "第二张卡片缩进行"),
            parsedTwoCards.items
                .filter { it.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND }
                .map { it.text },
        )
    }

    @Test
    fun testCompactAndSplitChineseTimeBarsCorroborateAndPreserveMediaBoundaryReception() = kotlinx.coroutines.runBlocking {
        val (guardDec, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_compact_tb",
            contactTitle = "紧凑时间客户",
            contactWechatId = "wxid_cust_compact_tb",
            verificationId = "cv_compact_tb",
            subscriptionId = "sub_compact_tb",
            baseTimeMs = 1_766_950_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 906, nowMs = 1_766_950_001_000L)

        val canvas = 0xFFEDEDED.toInt()
        val dividerGray = 0xFFD9D9D9.toInt()
        val whiteBox = 0xFFFFFFFF.toInt()
        val iconDark = 0xFF333333.toInt()
        val textGray = 0xFF888888.toInt()
        val linkBlue = 0xFF576B95.toInt()
        val avatarFill = 0xFF3A7BD5.toInt()
        val avatarStripe = 0xFF2B5EA8.toInt()
        val mediaFill = 0xFF2D6A4F.toInt()
        val mediaStripe = 0xFF52B788.toInt()
        val rightCard = SyntheticRect(205, 580, 710, 320, whiteBox, whiteBox)
        val rightAv = SyntheticRect(939, 580, 109, 109, 0xFF8C52FF.toInt())

        fun isInCircle(px: Int, py: Int, cx: Int, cy: Int, r: Int): Boolean {
            val dx = px - cx
            val dy = py - cy
            return dx * dx + dy * dy <= r * r
        }

        fun glyphStrokePixel(px: Int, py: Int, rx: Int, ry: Int, rw: Int, rh: Int): Boolean {
            if (px !in rx until (rx + rw) || py !in ry until (ry + rh)) return false
            val gx = px - rx
            val gy = py - ry
            val charCell = gx % 24
            if (charCell >= 16) return false
            return (gy in 4 until (rh - 4)) && ((charCell % 6 < 3) || (gy % 10 < 3))
        }

        fun buildCompactTimePixels(
            shiftUpPx: Int = 0,
            newBubble: SyntheticRect? = null,
            newAvatar: SyntheticRect? = null,
        ): (Int, Int) -> Int {
            val avRect = SyntheticRect(32, 1512 - shiftUpPx, 109, 109, avatarFill, avatarStripe)
            val mdRect = SyntheticRect(171, 1512 - shiftUpPx, 300, 540, mediaFill, mediaStripe)
            val trX = 385
            val trW = 308
            val trSplitX = trX + 122
            val trY = 2096 - shiftUpPx
            val trH = 37
            val divY = 2174
            val barTop = 2198
            val barBot = 2304
            val barMidY = (barTop + barBot) / 2
            val rcShifted = SyntheticRect(rightCard.x, rightCard.y - shiftUpPx, rightCard.w, rightCard.h, whiteBox, whiteBox)
            val raShifted = SyntheticRect(rightAv.x, rightAv.y - shiftUpPx, rightAv.w, rightAv.h, 0xFF8C52FF.toInt())
            return { px, py ->
                when {
                    py in divY until (divY + 2) -> dividerGray
                    py in barTop..barBot && px in 156..820 -> whiteBox
                    isInCircle(px, py, 82, barMidY, 38) -> iconDark
                    isInCircle(px, py, 882, barMidY, 38) -> iconDark
                    isInCircle(px, py, 990, barMidY, 38) -> iconDark
                    rcShifted.contains(px, py) -> whiteBox
                    raShifted.contains(px, py) -> 0xFF8C52FF.toInt()
                    avRect.contains(px, py) -> avRect.colorAt(px, py)
                    mdRect.contains(px, py) -> mdRect.colorAt(px, py)
                    newAvatar != null && newAvatar.contains(px, py) -> newAvatar.colorAt(px, py)
                    newBubble != null && newBubble.contains(px, py) -> newBubble.colorAt(px, py)
                    glyphStrokePixel(px, py, trX, trY, trW, trH) -> if (px < trSplitX) textGray else linkBlue
                    else -> canvas
                }
            }
        }

        val pixels = buildCompactTimePixels()

        // 1) Compact no-space Chinese date+time timestamps ("昨天15:10", "12月22日18:05", "星期一晚上19:20")
        //    above historical media + multi-line blurred right card -> ACTIVE baseline!
        for (compactTime in listOf("昨天15:10", "12月22日18:05", "星期一晚上19:20", "2026年12月22日09:05")) {
            val blocks = listOf(
                OcrLineBlock("紧凑时间客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("卡片主标题行", intArrayOf(225, 256, 820, 286), confidence = 0.94f),
                OcrLineBlock("卡片模糊短说明", intArrayOf(255, 304, 540, 332), confidence = 0.44f),
                OcrLineBlock(compactTime, intArrayOf(395, 550, 605, 582), confidence = 0.95f),
                OcrLineBlock("把图片添加到笔记", intArrayOf(356, 882, 642, 898), confidence = 0.95f),
            )
            val eng = WeChatLiveReceptionEngine()
            val res = eng.enableFromOcr(
                recognizeSyntheticChatFrame(blocks, pixelReader = pixels),
                obs, guardDec, custSess, wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals("compactTime=$compactTime", LiveReceptionStatus.ACTIVE, res.status)
            assertEquals(0, res.newlyQueuedCount)
        }

        // 2) ML Kit low-conf time bar with space/fullwidth colon ("12月22日 18：05" 0.54f) vs PP-OCRv4 compact
        //    secondary ("12月22日18:05" 0.98f), prioritized ahead of 8 low-conf right-card lines under MAX_SECOND_PASS_LINES!
        val crowdedDriverBlocks = LocalScreenOcrCapture.recognizeWithDriver(
            widthPx = 1080,
            heightPx = 2376,
            pixelReader = pixels,
            recycleBitmap = {},
            meRowReader = null,
            secondPassFactory = {
                object : LocalScreenOcrCapture.SecondaryLineVerifier {
                    override fun recognizeLine(wPx: Int, hPx: Int, pr: (Int, Int) -> Int, b: IntArray) =
                        when {
                            b[1] in 540..590 -> LocalScreenOcrCapture.SecondaryLineResult("12月22日18:05", 0.98f)
                            b[1] >= 800 -> LocalScreenOcrCapture.SecondaryLineResult("把图片添加到笔记", 0.99f)
                            else -> LocalScreenOcrCapture.SecondaryLineResult("模糊描述", 0.51f)
                        }
                    override fun close() {}
                }
            },
            startRecognition = { _, done ->
                val raw = mutableListOf(
                    OcrLineBlock("紧凑时间客户", intArrayOf(380, 55, 620, 110), confidence = 0.96f),
                )
                for (k in 0 until 8) {
                    val yTop = 252 + k * 14
                    raw.add(OcrLineBlock("卡片内短行$k", intArrayOf(255, yTop, 535, yTop + 12), confidence = 0.45f))
                }
                raw.add(OcrLineBlock("12月22日 18：05", intArrayOf(395, 550, 605, 582), confidence = 0.54f))
                raw.add(OcrLineBlock("把图片 添加到笔记", intArrayOf(356, 882, 642, 898), confidence = 0.52f))
                done(Result.success(raw)) {}
            },
        )
        val engCrowded = WeChatLiveReceptionEngine()
        val resCrowded = engCrowded.enableFromOcr(
            crowdedDriverBlocks, obs, guardDec, custSess,
            wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, resCrowded.status)
        assertEquals(0, resCrowded.newlyQueuedCount)

        // 3) Horizontally split centered date + time blocks (even when right "18:05" has y1 2 units higher!)
        //    above media on baseline AND below media on stepFromOcr!
        val splitAboveBlocks = listOf(
            OcrLineBlock("紧凑时间客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("卡片模糊短说明", intArrayOf(255, 304, 540, 332), confidence = 0.44f),
            OcrLineBlock("18:05", intArrayOf(515, 550, 612, 580), confidence = 0.96f),
            OcrLineBlock("12月22日", intArrayOf(385, 552, 498, 580), confidence = 0.95f),
            OcrLineBlock("把图片添加到笔记", intArrayOf(356, 882, 642, 898), confidence = 0.95f),
        )
        val engSplit = WeChatLiveReceptionEngine()
        val resSplit = engSplit.enableFromOcr(
            recognizeSyntheticChatFrame(splitAboveBlocks, pixelReader = pixels),
            obs, guardDec, custSess, wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, resSplit.status)

        val stepSplitPixels = buildCompactTimePixels(
            shiftUpPx = 220,
            newBubble = SyntheticRect(171, 2000, 460, 100, whiteBox),
            newAvatar = SyntheticRect(32, 2000, 109, 109, avatarFill, avatarStripe),
        )
        val stepSplitBlocks = listOf(
            OcrLineBlock("紧凑时间客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("卡片模糊短说明", intArrayOf(255, 211, 540, 239), confidence = 0.44f),
            OcrLineBlock("12月22日18:05", intArrayOf(395, 458, 605, 488), confidence = 0.95f),
            OcrLineBlock("把图片添加到笔记", intArrayOf(356, 789, 642, 805), confidence = 0.95f),
            OcrLineBlock("12月23日", intArrayOf(385, 816, 498, 836), confidence = 0.96f),
            OcrLineBlock("09:15", intArrayOf(515, 815, 612, 836), confidence = 0.96f),
            OcrLineBlock("好的麻烦今天发出", intArrayOf(175, 850, 520, 882), confidence = 0.97f),
        )
        val stepSplitRes = engSplit.stepFromOcr(
            recognizeSyntheticChatFrame(stepSplitBlocks, pixelReader = stepSplitPixels),
            obs.copy(nowMs = obs.nowMs + 2_000L), guardDec, custSess,
            wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 2_000L, explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, stepSplitRes.status)
        assertEquals(1, stepSplitRes.newlyQueuedCount)
        assertEquals("好的麻烦今天发出", engSplit.peekNextPending()?.contentText)

        // Centered system recall notice below trailing row MUST still pause with LIVE_ANCHOR_LOST!
        val recallBelowBlocks = listOf(
            OcrLineBlock("紧凑时间客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("卡片模糊短说明", intArrayOf(255, 211, 540, 239), confidence = 0.44f),
            OcrLineBlock("12月22日18:05", intArrayOf(395, 458, 605, 488), confidence = 0.95f),
            OcrLineBlock("把图片添加到笔记", intArrayOf(356, 789, 642, 805), confidence = 0.95f),
            OcrLineBlock("对方撤回了一条消息", intArrayOf(360, 825, 640, 850), confidence = 0.98f),
        )
        val recallStep = engSplit.stepFromOcr(
            recognizeSyntheticChatFrame(recallBelowBlocks, pixelReader = buildCompactTimePixels(shiftUpPx = 220)),
            obs.copy(nowMs = obs.nowMs + 3_000L), guardDec, custSess,
            wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 3_000L, explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, recallStep.status)
        assertEquals(0, recallStep.newlyQueuedCount)

        // 4) Negative controls: glued numeric ISO date "2026-12-2218:05", digit-mismatched secondary, and low-conf split half MUST reject!
        for ((negName, negBlocks) in listOf(
            "glued_iso" to listOf(
                OcrLineBlock("紧凑时间客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("卡片模糊短说明", intArrayOf(255, 304, 540, 332), confidence = 0.44f),
                OcrLineBlock("2026-12-2218:05", intArrayOf(390, 550, 610, 582), confidence = 0.96f),
                OcrLineBlock("把图片添加到笔记", intArrayOf(356, 882, 642, 898), confidence = 0.95f),
            ),
            "digit_mismatch_secondary" to listOf(
                OcrLineBlock("紧凑时间客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("卡片模糊短说明", intArrayOf(255, 304, 540, 332), confidence = 0.44f),
                OcrLineBlock(
                    "12月22日 18:05",
                    intArrayOf(395, 550, 605, 582),
                    confidence = 0.54f,
                    secondaryText = "12月22日18:06",
                    secondaryConfidence = 0.98f,
                ),
                OcrLineBlock("把图片添加到笔记", intArrayOf(356, 882, 642, 898), confidence = 0.95f),
            ),
            "low_conf_split_half" to listOf(
                OcrLineBlock("紧凑时间客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("卡片模糊短说明", intArrayOf(255, 304, 540, 332), confidence = 0.44f),
                OcrLineBlock("12月22日", intArrayOf(385, 552, 498, 580), confidence = 0.95f),
                OcrLineBlock("18:05", intArrayOf(515, 550, 612, 580), confidence = 0.48f),
                OcrLineBlock("把图片添加到笔记", intArrayOf(356, 882, 642, 898), confidence = 0.95f),
            ),
        )) {
            val eNeg = WeChatLiveReceptionEngine()
            val rNeg = eNeg.enableFromOcr(
                recognizeSyntheticChatFrame(negBlocks, pixelReader = pixels),
                obs, guardDec, custSess, wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(negName, LiveReceptionStatus.IDLE, rNeg.status)
        }
    }

    @Test
    fun testFullWidthPostMediaMultiLineInboundBaselineAndIncrementalContinuityGuards() {
        val (guardDec, custSess) = prepareVerifiedOcrSession(
            role = ContactVerificationRole.CUSTOMER,
            primaryWechatId = "wxid_cs_postmedia_01",
            contactTitle = "宽气泡客户",
            contactWechatId = "wxid_cust_postmedia_1",
            verificationId = "cv_postmedia_1",
            subscriptionId = "sub_postmedia_1",
            baseTimeMs = 1_767_500_000_000L,
        )
        val obs = WindowObservationInput(pkg = WECHAT_PACKAGE, windowId = 998, nowMs = 1_767_500_001_000L)
        val canvas = 0xFFEDEDED.toInt()
        val inputRgb = 0xFFF7F7F7.toInt()
        val dividerGray = 0xFFD9D9D9.toInt()
        val textGray = 0xFF888888.toInt()
        val whiteBubble = 0xFFFFFFFF.toInt()
        val greenBubble = 0xFF95EC69.toInt()
        val avatarFill = 0xFF3A7BD5.toInt()
        val avatarStripe = 0xFF2B5EA8.toInt()
        val mediaFill = 0xFF2D6A4F.toInt()
        val mediaStripe = 0xFF52B788.toInt()
        val widthPx = 1080
        val heightPx = 2376

        fun glyphStroke(px: Int, py: Int, rx: Int, ry: Int, rw: Int, rh: Int): Boolean {
            if (px !in rx until (rx + rw) || py !in ry until (ry + rh)) return false
            val gx = px - rx
            val gy = py - ry
            if (gx % 24 >= 16) return false
            return (gy in 4 until (rh - 4)) && ((gx % 6 < 3) || (gy % 10 < 3))
        }

        fun buildPostMediaPixels(
            shiftUpPx: Int = 0,
            includeTrailing: Boolean = true,
            includeTime1: Boolean = true,
            msg1Bubble: SyntheticRect? = null,
            msg1Avatar: SyntheticRect? = null,
            msg2Bubble: SyntheticRect? = null,
            msg2Avatar: SyntheticRect? = null,
            extraSticker: SyntheticRect? = null,
        ): (Int, Int) -> Int {
            val avL = 32
            val avR = 140
            val avT = 1160 - shiftUpPx
            val avB = 1268 - shiftUpPx
            val mdL = 171
            val mdR = 470
            val mdT = 1160 - shiftUpPx
            val mdB = 1698 - shiftUpPx
            val trX = 384
            val trW = 310
            val trY = 1744 - shiftUpPx
            val trH = 37
            val tbX = 486
            val tbW = 108
            val tbY = 1852 - shiftUpPx
            val tbH = 32
            val inputTopPx = 2180
            return { px, py ->
                when {
                    py in (inputTopPx - 4) until inputTopPx -> dividerGray
                    py >= inputTopPx -> inputRgb
                    px in avL..avR && py in avT..avB -> if ((px + py) % 6 < 3) avatarFill else avatarStripe
                    px in mdL..mdR && py in mdT..mdB -> if ((px - mdL) % 24 < 12) mediaFill else mediaStripe
                    extraSticker != null && extraSticker.contains(px, py) -> extraSticker.colorAt(px, py)
                    msg1Avatar != null && msg1Avatar.contains(px, py) -> msg1Avatar.colorAt(px, py)
                    msg1Bubble != null && msg1Bubble.contains(px, py) -> msg1Bubble.colorAt(px, py)
                    msg2Avatar != null && msg2Avatar.contains(px, py) -> msg2Avatar.colorAt(px, py)
                    msg2Bubble != null && msg2Bubble.contains(px, py) -> msg2Bubble.colorAt(px, py)
                    includeTrailing && glyphStroke(px, py, trX, trY, trW, trH) -> textGray
                    includeTime1 && glyphStroke(px, py, tbX, tbY, tbW, tbH) -> textGray
                    else -> canvas
                }
            }
        }

        // Real WeChat 8.x symmetric full-width left bubble on 1080x2376: lx=165 (152‰), rx=915 (847‰ -> ml=152‰, mr=153‰, |ml-mr|=1 < 24),
        // disambiguated exclusively by top-aligned square left customer avatar + empty right self-avatar slot!
        val fullWidthMsg1Bubble = SyntheticRect(165, 1940, 750, 168, whiteBubble)
        val fullWidthMsg1Avatar = SyntheticRect(36, 1940, 102, 102, avatarFill, avatarStripe)

        val baseBlocks = listOf(
            OcrLineBlock("宽气泡客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 260, 845, 295), confidence = 0.42f),
            OcrLineBlock("13:50", intArrayOf(445, 380, 555, 410), confidence = 0.96f),
            // Avatar texture low-conf OCR inside media avatar [32..140, 1160..1268] -> norm [29..130, 488..534]
            OcrLineBlock("微", intArrayOf(56, 502, 95, 518), confidence = 0.46f),
            // Trailing hint row at y=1744..1781 -> norm 734..750
            OcrLineBlock("查看原图提示", intArrayOf(356, 734, 642, 750), confidence = 0.94f),
            // Section time bar at y=1852..1884 -> norm 779..793
            OcrLineBlock("14:07", intArrayOf(450, 779, 550, 793), confidence = 0.97f),
            // 2-line full-width left bubble at y=1940..2108 -> line 1 spans 155..826 (centered-looking raw box!), line 2 spans 155..430
            OcrLineBlock("首行满宽客户咨询文本不会误判居中", intArrayOf(155, 828, 826, 848), confidence = 0.97f),
            OcrLineBlock("次行短尾续接", intArrayOf(155, 858, 430, 878), confidence = 0.97f),
        )
        val basePixels = buildPostMediaPixels(
            msg1Bubble = fullWidthMsg1Bubble,
            msg1Avatar = fullWidthMsg1Avatar,
        )
        val sampledBase = recognizeSyntheticChatFrame(baseBlocks, widthPx, heightPx, basePixels)
        val baseObs = sampledBase.firstNotNullOfOrNull { it.historyMediaBoundaryObservation }
        assertNotNull(baseObs)
        assertFalse(baseObs!!.rejectReasonCode, baseObs.hasUnexplainedContentBelowMedia)
        assertTrue(baseObs.rejectReasonCode, baseObs.hasNeutralBottomWhitespace)

        // 1. Enable baseline with existing post-media 2-line full-width inbound bubble -> ACTIVE, 0 queued (history NOT re-uploaded!)
        val live = WeChatLiveReceptionEngine()
        val baseRes = live.enableFromOcr(
            sampledBase, obs, guardDec, custSess,
            wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
        )
        assertEquals(baseRes.mediaBoundaryRejectDiag + " / " + baseRes.debugDiagnostic, LiveReceptionStatus.ACTIVE, baseRes.status)
        assertEquals(0, baseRes.newlyQueuedCount)
        assertEquals(0, live.getPendingCount())

        // 2. Stationary STEP on same screen -> ACTIVE, STEP_COLLECTED, 0 newly queued
        val sameStep = live.stepFromOcr(
            sampledBase, obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
            wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 1_000L, explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.ACTIVE, sameStep.status)
        assertEquals(0, sameStep.newlyQueuedCount)
        assertEquals(0, live.getPendingCount())

        // 2b. When a new post-media full-width inbound bubble auto-scrolls an old top blurred right bubble off-screen,
        // leaving only avatar-texture OCR noise + corroborated trailing row + corroborated post-media inbound bubble,
        // enableFromOcr + stepFromOcr MUST succeed (0 queued at baseline, 1 queued on next appended inbound),
        // while noRightBlur WITHOUT post-media inbound bubble (tested in avatar-noise suite above) still rejects!
        run {
            val scrolledOffTopRightBlocks = baseBlocks.filterNot { it.text == "右侧旧消息模糊" }
            val scrolledSampled = recognizeSyntheticChatFrame(scrolledOffTopRightBlocks, widthPx, heightPx, basePixels)
            val scrolledEng = WeChatLiveReceptionEngine()
            val scrolledRes = scrolledEng.enableFromOcr(
                scrolledSampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(
                scrolledRes.mediaBoundaryRejectDiag + " / " + scrolledRes.debugDiagnostic,
                LiveReceptionStatus.ACTIVE,
                scrolledRes.status,
            )
            assertEquals(0, scrolledRes.newlyQueuedCount)
            val scrolledSameStep = scrolledEng.stepFromOcr(
                scrolledSampled, obs.copy(nowMs = obs.nowMs + 500L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 500L, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, scrolledSameStep.status)
            assertEquals(0, scrolledSameStep.newlyQueuedCount)
        }

        // 3. Shifted-up STEP with a 2nd new full-width 2-line inbound bubble appended -> queues ONLY the 2nd bubble once!
        val shift = 210
        val shiftNorm = (shift * 1000) / heightPx // 88
        val shiftedMsg1Bubble = SyntheticRect(165, 1940 - shift, 750, 168, whiteBubble)
        val shiftedMsg1Avatar = SyntheticRect(36, 1940 - shift, 102, 102, avatarFill, avatarStripe)
        val msg2Bubble = SyntheticRect(165, 1960, 750, 168, whiteBubble)
        val msg2Avatar = SyntheticRect(36, 1960, 102, 102, avatarFill, avatarStripe)
        val step2Blocks = listOf(
            OcrLineBlock("宽气泡客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 260 - shiftNorm, 845, 295 - shiftNorm), confidence = 0.42f),
            OcrLineBlock("13:50", intArrayOf(445, 380 - shiftNorm, 555, 410 - shiftNorm), confidence = 0.96f),
            OcrLineBlock("微", intArrayOf(56, 502 - shiftNorm, 95, 518 - shiftNorm), confidence = 0.46f),
            OcrLineBlock("查看原图提示", intArrayOf(356, 734 - shiftNorm, 642, 750 - shiftNorm), confidence = 0.94f),
            OcrLineBlock("14:07", intArrayOf(450, 779 - shiftNorm, 550, 793 - shiftNorm), confidence = 0.97f),
            OcrLineBlock("首行满宽客户咨询文本不会误判居中", intArrayOf(155, 828 - shiftNorm, 826, 848 - shiftNorm), confidence = 0.97f),
            OcrLineBlock("次行短尾续接", intArrayOf(155, 858 - shiftNorm, 430, 878 - shiftNorm), confidence = 0.97f),
            OcrLineBlock("第二条满宽新消息首行文本完整拼接", intArrayOf(155, 837, 826, 857), confidence = 0.98f),
            OcrLineBlock("第二条短尾", intArrayOf(155, 867, 390, 887), confidence = 0.98f),
        )
        val step2Pixels = buildPostMediaPixels(
            shiftUpPx = shift,
            msg1Bubble = shiftedMsg1Bubble,
            msg1Avatar = shiftedMsg1Avatar,
            msg2Bubble = msg2Bubble,
            msg2Avatar = msg2Avatar,
        )
        val sampledStep2 = recognizeSyntheticChatFrame(step2Blocks, widthPx, heightPx, step2Pixels)
        val step2Res = live.stepFromOcr(
            sampledStep2, obs.copy(nowMs = obs.nowMs + 2_000L), guardDec, custSess,
            wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 2_000L, explicitOneTimeUserConsent = true,
        )
        assertEquals(step2Res.errorCode + " / " + step2Res.debugDiagnostic, LiveReceptionStatus.ACTIVE, step2Res.status)
        assertEquals(1, step2Res.newlyQueuedCount)
        assertEquals(1, live.getPendingCount())
        assertEquals("第二条满宽新消息首行文本完整拼接第二条短尾", live.peekNextPending()?.contentText)

        // 4. Symmetric full-width 2-line right-aligned green self bubble (lx=166 -> ml=153‰ in 145..169‰, rx=944 -> mr=125‰, ml-mr=28>=24) in normal chat
        run {
            val rightPixels: (Int, Int) -> Int = { px, py ->
                when {
                    py in 2176..2179 -> dividerGray
                    py >= 2180 -> inputRgb
                    px in 960..1055 && py in 900..995 -> avatarFill
                    px in 166..944 && py in 900..1068 -> greenBubble
                    else -> canvas
                }
            }
            val rightBlocks = listOf(
                OcrLineBlock("宽气泡客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("客服满宽自发首行不会误拆成居中提示", intArrayOf(182, 390, 852, 410), confidence = 0.97f),
                OcrLineBlock("客服自发次行", intArrayOf(580, 420, 852, 440), confidence = 0.97f),
            )
            val sampledRight = recognizeSyntheticChatFrame(rightBlocks, widthPx, heightPx, rightPixels)
            assertTrue(sampledRight[1].hasBubbleContainerProof)
            assertEquals(sampledRight[1].bubbleId, sampledRight[2].bubbleId)
            val eRight = WeChatLiveReceptionEngine()
            val rRight = eRight.enableFromOcr(
                sampledRight, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, rRight.status)
            assertEquals(0, rRight.newlyQueuedCount)
        }

        // 5. Counterexamples: symmetric centered card with non-square / misaligned / dual-sided flanking graphics, missing avatar,
        // right bubble below media (with or without trailing row), or mutated baseline history MUST fail-closed!
        // 5a. Symmetric wide card with non-square vertical left accent bar (w=24, h=168 -> NOT a square avatar!)
        val nonSquareLeftBarSampled = recognizeSyntheticChatFrame(
            baseBlocks, widthPx, heightPx,
            buildPostMediaPixels(
                msg1Bubble = SyntheticRect(165, 1940, 750, 168, whiteBubble),
                msg1Avatar = SyntheticRect(50, 1940, 24, 168, avatarFill),
            ),
        )
        assertEquals(
            LiveReceptionStatus.IDLE,
            WeChatLiveReceptionEngine().enableFromOcr(
                nonSquareLeftBarSampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            ).status,
        )

        // 5a2. Symmetric wide card with graphics in BOTH left and right slots (not an exclusive one-sided bubble!)
        val dualSlotSampled = recognizeSyntheticChatFrame(
            baseBlocks, widthPx, heightPx,
            buildPostMediaPixels(
                msg1Bubble = fullWidthMsg1Bubble,
                msg1Avatar = fullWidthMsg1Avatar,
                extraSticker = SyntheticRect(942, 1940, 102, 102, avatarFill),
            ),
        )
        assertEquals(
            LiveReceptionStatus.IDLE,
            WeChatLiveReceptionEngine().enableFromOcr(
                dualSlotSampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            ).status,
        )

        // 5b. Missing paired left avatar below media
        val noAvSampled = recognizeSyntheticChatFrame(
            baseBlocks, widthPx, heightPx,
            buildPostMediaPixels(msg1Bubble = fullWidthMsg1Bubble, msg1Avatar = null),
        )
        assertEquals(
            LiveReceptionStatus.IDLE,
            WeChatLiveReceptionEngine().enableFromOcr(
                noAvSampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            ).status,
        )

        // 5c. Right self bubble below media WITHOUT trailing row MUST also reject with UNEXPLAINED_BELOW!
        val rightBelowBlocksNoTr = listOf(
            OcrLineBlock("宽气泡客户", intArrayOf(380, 55, 620, 110)),
            OcrLineBlock("右侧旧卡片模糊", intArrayOf(500, 260, 845, 295), confidence = 0.42f),
            OcrLineBlock("客服下方回复", intArrayOf(560, 835, 860, 865), confidence = 0.97f),
        )
        val rightBelowPixelsNoTr = buildPostMediaPixels(
            includeTrailing = false,
            includeTime1 = false,
            msg1Bubble = SyntheticRect(540, 1960, 395, 105, greenBubble),
            msg1Avatar = SyntheticRect(955, 1960, 96, 96, avatarFill, avatarStripe),
        )
        val rightBelowSampled = recognizeSyntheticChatFrame(rightBelowBlocksNoTr, widthPx, heightPx, rightBelowPixelsNoTr)
        assertTrue(rightBelowSampled[0].historyMediaBoundaryObservation!!.hasUnexplainedContentBelowMedia)
        assertEquals(
            LiveReceptionStatus.IDLE,
            WeChatLiveReceptionEngine().enableFromOcr(
                rightBelowSampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            ).status,
        )

        // 5d. Mutating post-media baseline message text on later STEP -> LIVE_ANCHOR_LOST (PAUSED, 0 newly queued)
        val mutatedBlocks = baseBlocks.dropLast(1) + OcrLineBlock("被篡改的基线次行", intArrayOf(155, 858, 430, 878), confidence = 0.97f)
        val mutatedStep = live.stepFromOcr(
            recognizeSyntheticChatFrame(mutatedBlocks, widthPx, heightPx, basePixels),
            obs.copy(nowMs = obs.nowMs + 3_000L), guardDec, custSess,
            wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 3_000L, explicitOneTimeUserConsent = true,
        )
        assertEquals(LiveReceptionStatus.PAUSED, mutatedStep.status)
        assertEquals("LIVE_ANCHOR_LOST", mutatedStep.errorCode)
        assertEquals(0, mutatedStep.newlyQueuedCount)

        // 5e. Bottom-band clamping & wide-card disambiguation near input bar (measuredInputBarTopNorm=915, credibleMaxBubbleY=909):
        // - Real 1-line full-width left bubble at b=[155, 886, 826, 906] (b[3]+32=938 crosses input bar!) MUST clamp probes and pass.
        // - Post-media line crossing credibleMaxBubbleY (b[3]=912 > 909) MUST fail-closed (never silently dropped or replayed).
        // - Avatarless asymmetric wide card near bottom (lx=152, rx=825 -> ml=152, mr=175) MUST NOT mistake input bar for left avatar.
        // - Asymmetric wide card (lx=152, rx=822) with non-square 24x168 stripe or bottom-clipped continuous sidebar MUST fail-closed.
        // - trObs == null session receiving system notice below media on STEP MUST fail-closed with LIVE_ANCHOR_LOST.
        run {
            val nearBottomRealBlocks = listOf(
                OcrLineBlock("宽气泡客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 260, 845, 295), confidence = 0.42f),
                OcrLineBlock("查看原图提示", intArrayOf(356, 734, 642, 750), confidence = 0.94f),
                OcrLineBlock("14:07", intArrayOf(450, 779, 550, 793), confidence = 0.97f),
                OcrLineBlock("贴近底栏但完整在界内的满宽单行咨询", intArrayOf(155, 886, 826, 906), confidence = 0.97f),
            )
            val nearBottomRealPixels = buildPostMediaPixels(
                msg1Bubble = SyntheticRect(165, 2060, 750, 96, whiteBubble),
                msg1Avatar = SyntheticRect(36, 2060, 96, 96, avatarFill, avatarStripe),
            )
            val nearBottomSampled = recognizeSyntheticChatFrame(nearBottomRealBlocks, widthPx, heightPx, nearBottomRealPixels)
            assertEquals(1, nearBottomSampled.last().provenBubbleSide)
            val nearBottomEng = WeChatLiveReceptionEngine()
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                nearBottomEng.enableFromOcr(
                    nearBottomSampled, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )

            // Line crossing credibleMaxBubbleY (b[3]=912 > 909) -> IDLE at baseline (never dropped & replayed)
            val bandGapBlocks = nearBottomRealBlocks.dropLast(1) +
                OcrLineBlock("越过解析底界909的单行气泡", intArrayOf(180, 892, 430, 912), confidence = 0.97f)
            val bandGapSampled = recognizeSyntheticChatFrame(
                bandGapBlocks, widthPx, heightPx,
                buildPostMediaPixels(
                    msg1Bubble = SyntheticRect(165, 2068, 360, 100, whiteBubble),
                    msg1Avatar = SyntheticRect(36, 2068, 96, 96, avatarFill, avatarStripe),
                ),
            )
            assertEquals(
                LiveReceptionStatus.IDLE,
                WeChatLiveReceptionEngine().enableFromOcr(
                    bandGapSampled, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )

            // Avatarless asymmetric wide card near bottom (lx=164->151‰, rx=891->825‰ => ml=151, mr=175, mr-ml=24) -> MUST reject
            val avatarlessAsymNearBottom = recognizeSyntheticChatFrame(
                nearBottomRealBlocks.dropLast(1) +
                    OcrLineBlock("贴近底栏无头像宽卡片提示内容", intArrayOf(175, 886, 812, 906), confidence = 0.97f),
                widthPx, heightPx,
                buildPostMediaPixels(
                    msg1Bubble = SyntheticRect(164, 2060, 727, 96, whiteBubble),
                    msg1Avatar = null,
                ),
            )
            assertEquals(0, avatarlessAsymNearBottom.last().provenBubbleSide)
            assertEquals(
                LiveReceptionStatus.IDLE,
                WeChatLiveReceptionEngine().enableFromOcr(
                    avatarlessAsymNearBottom, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )

            // Asymmetric wide card (lx=164->151‰, rx=888->822‰) with non-square 24x168 vertical stripe -> MUST reject
            val asymNonSquareStripe = recognizeSyntheticChatFrame(
                baseBlocks, widthPx, heightPx,
                buildPostMediaPixels(
                    msg1Bubble = SyntheticRect(164, 1940, 724, 168, whiteBubble),
                    msg1Avatar = SyntheticRect(50, 1940, 24, 168, avatarFill),
                ),
            )
            assertEquals(0, asymNonSquareStripe[5].provenBubbleSide)
            assertEquals(
                LiveReceptionStatus.IDLE,
                WeChatLiveReceptionEngine().enableFromOcr(
                    asymNonSquareStripe, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )

            // Bottom-clipped continuous 96px vertical column running into input bar (y=2074..2180) -> MUST reject
            val bottomClippedSidebar = recognizeSyntheticChatFrame(
                nearBottomRealBlocks, widthPx, heightPx,
                buildPostMediaPixels(
                    msg1Bubble = SyntheticRect(165, 2068, 750, 96, whiteBubble),
                    msg1Avatar = SyntheticRect(36, 2074, 96, 108, avatarFill, avatarStripe),
                ),
            )
            assertEquals(0, bottomClippedSidebar.last().provenBubbleSide)
            assertEquals(
                LiveReceptionStatus.IDLE,
                WeChatLiveReceptionEngine().enableFromOcr(
                    bottomClippedSidebar, obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )

            // trObs == null session receiving centered system notice below media on STEP -> PAUSED (LIVE_ANCHOR_LOST)
            val noTrBaseBlocks = listOf(
                OcrLineBlock("宽气泡客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("右侧旧消息模糊", intArrayOf(500, 260, 845, 295), confidence = 0.42f),
                OcrLineBlock("13:50", intArrayOf(445, 380, 555, 410), confidence = 0.96f),
            )
            val noTrBasePixels = buildPostMediaPixels(includeTrailing = false, includeTime1 = false)
            val noTrEng = WeChatLiveReceptionEngine()
            assertEquals(
                LiveReceptionStatus.ACTIVE,
                noTrEng.enableFromOcr(
                    recognizeSyntheticChatFrame(noTrBaseBlocks, widthPx, heightPx, noTrBasePixels),
                    obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                ).status,
            )
            val noTrNoticeStep = noTrEng.stepFromOcr(
                recognizeSyntheticChatFrame(
                    noTrBaseBlocks + OcrLineBlock("对方撤回了一条消息", intArrayOf(340, 820, 660, 850), confidence = 0.97f),
                    widthPx, heightPx, noTrBasePixels,
                ),
                obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 1_000L, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.PAUSED, noTrNoticeStep.status)
            assertEquals("LIVE_ANCHOR_LOST", noTrNoticeStep.errorCode)
            assertEquals(0, noTrNoticeStep.newlyQueuedCount)

            // Post-media 2-line inbound bubble with CJK fullwidth <-> halfwidth punctuation width difference
            // between primary ML Kit (<0.70) and secondary PP-OCRv4 (>=0.70), plus cross-frame punctuation jitter
            val punctWidthBlocks = listOf(
                OcrLineBlock("宽气泡客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("13:50", intArrayOf(445, 380, 555, 410), confidence = 0.96f),
                OcrLineBlock("微", intArrayOf(56, 502, 95, 518), confidence = 0.46f),
                OcrLineBlock("查看原图提示", intArrayOf(356, 734, 642, 750), confidence = 0.94f),
                OcrLineBlock("16:10", intArrayOf(450, 779, 550, 793), confidence = 0.62f, secondaryText = "16：10", secondaryConfidence = 0.96f),
                OcrLineBlock(
                    text = "今天下午可以安排发货，顺丰特快",
                    boundsNorm = intArrayOf(155, 828, 826, 848),
                    confidence = 0.61f,
                    secondaryText = "今天下午可以安排发货,顺丰特快",
                    secondaryConfidence = 0.95f,
                ),
                OcrLineBlock(
                    text = "麻烦确认一下收货地址，可以吗？",
                    boundsNorm = intArrayOf(155, 858, 560, 878),
                    confidence = 0.58f,
                    secondaryText = "麻烦确认一下收货地址,可以吗?",
                    secondaryConfidence = 0.97f,
                ),
            )
            val punctSampled = recognizeSyntheticChatFrame(punctWidthBlocks, widthPx, heightPx, basePixels)
            val punctObs = punctSampled.firstNotNullOf { it.historyMediaBoundaryObservation }
            assertFalse("punctObs must not flag unexplained below", punctObs.hasUnexplainedContentBelowMedia)
            assertTrue("punctObs must keep neutral bottom whitespace", punctObs.hasNeutralBottomWhitespace)

            val punctEng = WeChatLiveReceptionEngine()
            val punctEnRes = punctEng.enableFromOcr(
                punctSampled, obs, guardDec, custSess,
                wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, punctEnRes.status)
            assertEquals("", punctEnRes.errorCode)
            assertEquals(0, punctEnRes.newlyQueuedCount)

            // Cross-frame STEP where ML Kit jitters fullwidth/halfwidth punctuation & post-comma bearing space -> stays ACTIVE, 0 queued
            val punctJitterStepBlocks = listOf(
                OcrLineBlock("宽气泡客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("13:50", intArrayOf(445, 380, 555, 410), confidence = 0.96f),
                OcrLineBlock("微", intArrayOf(56, 502, 95, 518), confidence = 0.46f),
                OcrLineBlock("查看原图提示", intArrayOf(356, 734, 642, 750), confidence = 0.94f),
                OcrLineBlock("16:10", intArrayOf(450, 779, 550, 793), confidence = 0.94f),
                OcrLineBlock("今天下午可以安排发货, 顺丰特快", intArrayOf(155, 828, 826, 848), confidence = 0.92f),
                OcrLineBlock("麻烦确认一下收货地址,可以吗?", intArrayOf(155, 858, 560, 878), confidence = 0.93f),
            )
            val punctStepSame = punctEng.stepFromOcr(
                recognizeSyntheticChatFrame(punctJitterStepBlocks, widthPx, heightPx, basePixels),
                obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 1_000L, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, punctStepSame.status)
            assertEquals("", punctStepSame.errorCode)
            assertEquals(0, punctStepSame.newlyQueuedCount)

            // Appended new inbound bubble with corroborated exclamation/period width difference -> +1 queued with verbatim text
            val punctAppendBlocks = listOf(
                OcrLineBlock("宽气泡客户", intArrayOf(380, 55, 620, 110)),
                OcrLineBlock("13:50", intArrayOf(445, 380 - shiftNorm, 555, 410 - shiftNorm), confidence = 0.96f),
                OcrLineBlock("微", intArrayOf(56, 502 - shiftNorm, 95, 518 - shiftNorm), confidence = 0.46f),
                OcrLineBlock("查看原图提示", intArrayOf(356, 734 - shiftNorm, 642, 750 - shiftNorm), confidence = 0.94f),
                OcrLineBlock("16:10", intArrayOf(450, 779 - shiftNorm, 550, 793 - shiftNorm), confidence = 0.94f),
                OcrLineBlock("今天下午可以安排发货, 顺丰特快", intArrayOf(155, 828 - shiftNorm, 826, 848 - shiftNorm), confidence = 0.92f),
                OcrLineBlock("麻烦确认一下收货地址,可以吗?", intArrayOf(155, 858 - shiftNorm, 560, 878 - shiftNorm), confidence = 0.93f),
                OcrLineBlock(
                    text = "地址没变，谢谢！",
                    boundsNorm = intArrayOf(155, 845, 480, 872),
                    confidence = 0.59f,
                    secondaryText = "地址没变,谢谢!",
                    secondaryConfidence = 0.96f,
                ),
            )
            val punctAppendPixels = buildPostMediaPixels(
                shiftUpPx = shift,
                msg1Bubble = shiftedMsg1Bubble,
                msg1Avatar = shiftedMsg1Avatar,
                msg2Bubble = SyntheticRect(165, 1970, 380, 108, whiteBubble),
                msg2Avatar = SyntheticRect(36, 1970, 102, 102, avatarFill, avatarStripe),
            )
            val punctStepNew = punctEng.stepFromOcr(
                recognizeSyntheticChatFrame(punctAppendBlocks, widthPx, heightPx, punctAppendPixels),
                obs.copy(nowMs = obs.nowMs + 2_000L), guardDec, custSess,
                wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 2_000L, explicitOneTimeUserConsent = true,
            )
            assertEquals(LiveReceptionStatus.ACTIVE, punctStepNew.status)
            assertEquals(1, punctStepNew.newlyQueuedCount)
            assertEquals("地址没变，谢谢！", punctEng.peekNextPending()?.contentText)

            // Multi-line bubble where sibling line mentions "微信号" + pure-numeric post-media time bar "16：10" <-> "16:10" jitter
            run {
                val siblingWxKeywordBase = listOf(
                    OcrLineBlock("宽气泡客户", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("13:50", intArrayOf(445, 380, 555, 410), confidence = 0.96f),
                    OcrLineBlock("微", intArrayOf(56, 502, 95, 518), confidence = 0.46f),
                    OcrLineBlock("查看原图提示", intArrayOf(356, 734, 642, 750), confidence = 0.94f),
                    OcrLineBlock("16：10", intArrayOf(450, 779, 550, 793), confidence = 0.62f, secondaryText = "16:10", secondaryConfidence = 0.96f),
                    OcrLineBlock("你好，帮我查一下今天发货进度", intArrayOf(155, 828, 826, 848), 0.60f, secondaryText = "你好,帮我查一下今天发货进度", secondaryConfidence = 0.96f),
                    OcrLineBlock("加我微信号发物流单号也可以", intArrayOf(155, 858, 560, 878), confidence = 0.95f),
                )
                val sibEng = WeChatLiveReceptionEngine()
                val sibEn = sibEng.enableFromOcr(
                    recognizeSyntheticChatFrame(siblingWxKeywordBase, widthPx, heightPx, basePixels),
                    obs, guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, explicitOneTimeUserConsent = true,
                )
                assertEquals(LiveReceptionStatus.ACTIVE, sibEn.status)
                assertEquals(0, sibEn.newlyQueuedCount)

                val siblingWxKeywordJitter = listOf(
                    OcrLineBlock("宽气泡客户", intArrayOf(380, 55, 620, 110)),
                    OcrLineBlock("13:50", intArrayOf(445, 380, 555, 410), confidence = 0.96f),
                    OcrLineBlock("微", intArrayOf(56, 502, 95, 518), confidence = 0.46f),
                    OcrLineBlock("查看原图提示", intArrayOf(356, 734, 642, 750), confidence = 0.94f),
                    OcrLineBlock("16:10", intArrayOf(450, 779, 550, 793), confidence = 0.95f),
                    OcrLineBlock("你好, 帮我查一下今天发货进度", intArrayOf(155, 828, 826, 848), confidence = 0.93f),
                    OcrLineBlock("加我微信号发物流单号也可以", intArrayOf(155, 858, 560, 878), confidence = 0.95f),
                )
                val sibStep = sibEng.stepFromOcr(
                    recognizeSyntheticChatFrame(siblingWxKeywordJitter, widthPx, heightPx, basePixels),
                    obs.copy(nowMs = obs.nowMs + 1_000L), guardDec, custSess,
                    wsOnline = true, screenUnlocked = true, nowMs = obs.nowMs + 1_000L, explicitOneTimeUserConsent = true,
                )
                assertEquals(LiveReceptionStatus.ACTIVE, sibStep.status)
                assertEquals("", sibStep.errorCode)
                assertEquals(0, sibStep.newlyQueuedCount)
            }

            // Multi-viewport historical backfill overlap & dedupe across CJK punctuation/time-colon jitter
            run {
                val vp1 = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                    ocrBlocks = listOf(
                        OcrLineBlock("宽气泡客户", intArrayOf(380, 55, 620, 110), 0.96f),
                        OcrLineBlock("16：10", intArrayOf(450, 220, 550, 250), 0.62f, secondaryText = "16:10", secondaryConfidence = 0.96f),
                        OcrLineBlock("今天下午可以安排发货，顺丰特快", intArrayOf(155, 310, 780, 355), 0.61f, secondaryText = "今天下午可以安排发货,顺丰特快", secondaryConfidence = 0.96f),
                        OcrLineBlock("麻烦确认一下收货地址，可以吗？", intArrayOf(155, 410, 720, 455), 0.59f, secondaryText = "麻烦确认一下收货地址,可以吗?", secondaryConfidence = 0.97f),
                    ),
                    targetCustomerName = "宽气泡客户",
                    guardDecision = guardDec,
                    expectedWechatId = custSess.primaryWechatId,
                    verifiedContact = custSess,
                )
                assertTrue(vp1.ok)
                assertEquals(2, vp1.inboundMessages.size)
                val captured = vp1.inboundMessages.mapTo(HashSet()) { it.dedupeKey }
                val priors = mapOf(vp1.scopeKey to listOf(vp1.viewportItems))

                val vp2 = WeChatChatBackfillVerifier.verifyAndExtractFromOcr(
                    ocrBlocks = listOf(
                        OcrLineBlock("宽气泡客户", intArrayOf(380, 55, 620, 110), 0.96f),
                        OcrLineBlock("16:10", intArrayOf(450, 190, 550, 220), 0.95f),
                        OcrLineBlock("今天下午可以安排发货, 顺丰特快", intArrayOf(155, 270, 780, 315), 0.94f),
                        OcrLineBlock("麻烦确认一下收货地址,可以吗?", intArrayOf(155, 360, 720, 405), 0.95f),
                        OcrLineBlock("我要拍下，2件顺丰！", intArrayOf(155, 460, 560, 505), 0.58f, secondaryText = "我要拍下, 2件顺丰!", secondaryConfidence = 0.96f),
                    ),
                    targetCustomerName = "宽气泡客户",
                    guardDecision = guardDec,
                    expectedWechatId = custSess.primaryWechatId,
                    alreadyCapturedKeys = captured,
                    verifiedContact = custSess,
                    priorViewportsByScope = priors,
                )
                assertTrue("vp2 must overlap cleanly: ${vp2.errorCode}", vp2.ok)
                assertEquals(listOf("我要拍下，2件顺丰！"), vp2.inboundMessages.map { it.text })
            }

            // Positive symmetry checks: curly apostrophe, CJK+pause+space+ASCII SKU/quantity, single-period space
            val positiveSymmetryBlocks = listOf(
                OcrLineBlock("请问iPhone’s手机壳有吗？", intArrayOf(182, 782, 620, 810), 0.59f, secondaryText = "请问iPhone's手机壳有吗?", secondaryConfidence = 0.96f),
                OcrLineBlock("我要拍下，2件顺丰", intArrayOf(182, 782, 560, 810), 0.59f, secondaryText = "我要拍下, 2件顺丰", secondaryConfidence = 0.96f),
                OcrLineBlock("尺码：XL码有货吗？", intArrayOf(182, 782, 560, 810), 0.59f, secondaryText = "尺码: XL码有货吗?", secondaryConfidence = 0.96f),
                OcrLineBlock("好的。 请问几点发货？", intArrayOf(182, 782, 560, 810), 0.59f, secondaryText = "好的. 请问几点发货?", secondaryConfidence = 0.96f),
            )
            for ((posIdx, posBlk) in positiveSymmetryBlocks.withIndex()) {
                assertTrue(
                    "positive symmetry case $posIdx must corroborate",
                    WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(posBlk, allowWechatIdLabelColonFold = false),
                )
            }

            // Strict negative corroboration guards: distinct punctuation, decimals, word-space, format chars, WeChat ID label, Hanzi diff, double-period/ASCII-space
            val negativeBlocks = listOf(
                OcrLineBlock("请问可以吗？", intArrayOf(182, 782, 520, 810), 0.58f, secondaryText = "请问可以吗!", secondaryConfidence = 0.97f),
                OcrLineBlock("你好、谢谢", intArrayOf(182, 782, 520, 810), 0.58f, secondaryText = "你好,谢谢", secondaryConfidence = 0.97f),
                OcrLineBlock("总价3。5元", intArrayOf(182, 782, 520, 810), 0.58f, secondaryText = "总价3.5元", secondaryConfidence = 0.97f),
                OcrLineBlock("好的...", intArrayOf(182, 782, 520, 810), 0.58f, secondaryText = "好的。", secondaryConfidence = 0.97f),
                OcrLineBlock("好的。。 好的", intArrayOf(182, 782, 520, 810), 0.58f, secondaryText = "好的.好的", secondaryConfidence = 0.97f),
                OcrLineBlock("时间12: 30送到", intArrayOf(182, 782, 520, 810), 0.58f, secondaryText = "时间12:30送到", secondaryConfidence = 0.97f),
                OcrLineBlock("选项A, B都可以", intArrayOf(182, 782, 520, 810), 0.58f, secondaryText = "选项A,B都可以", secondaryConfidence = 0.97f),
                OcrLineBlock("请问 有现货吗？", intArrayOf(182, 782, 520, 810), 0.58f, secondaryText = "请问有现货吗?", secondaryConfidence = 0.97f),
                OcrLineBlock("请问可以吗？\u200B", intArrayOf(182, 782, 520, 810), 0.58f, secondaryText = "请问可以吗?", secondaryConfidence = 0.97f),
                OcrLineBlock("微信号：客户甲", intArrayOf(182, 220, 520, 260), 0.58f, secondaryText = "微信号:客户甲", secondaryConfidence = 0.97f),
                OcrLineBlock("请问可以吗？", intArrayOf(182, 782, 520, 810), 0.58f, secondaryText = "清问可以吗?", secondaryConfidence = 0.97f),
            )
            for ((negIdx, negBlk) in negativeBlocks.withIndex()) {
                assertFalse(
                    "negative corroboration case $negIdx must remain rejected",
                    WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(negBlk, allowWechatIdLabelColonFold = false),
                )
            }
        }
    }
}
