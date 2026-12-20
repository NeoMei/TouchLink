package com.touchlink.android.net

import com.touchlink.android.model.AgentSettings
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.Executors

class PlatformWeChatBindingTest {
    private lateinit var serverSocket: ServerSocket
    private val executor = Executors.newCachedThreadPool()
    private val requests = Collections.synchronizedList(mutableListOf<RecordedRequest>())
    @Volatile
    private var handler: (RecordedRequest) -> Pair<Int, String> = { 404 to "{}" }
    @Volatile
    private var running = true

    data class RecordedRequest(
        val method: String,
        val path: String,
        val query: String,
        val body: String,
    )

    @Before
    fun setUp() {
        requests.clear()
        running = true
        serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        executor.execute {
            while (running && !serverSocket.isClosed) {
                val sock = runCatching { serverSocket.accept() }.getOrNull() ?: break
                executor.execute { handleSocket(sock) }
            }
        }
    }

    private fun handleSocket(sock: Socket) {
        sock.use { s ->
            val input = BufferedInputStream(s.getInputStream())
            val headerBytes = ArrayList<Byte>()
            var prev3 = 0
            var prev2 = 0
            var prev1 = 0
            while (true) {
                val b = input.read()
                if (b < 0) return
                headerBytes.add(b.toByte())
                if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) break
                prev3 = prev2
                prev2 = prev1
                prev1 = b
            }
            val headerText = String(headerBytes.toByteArray(), StandardCharsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull().orEmpty().split(" ")
            val method = requestLine.getOrNull(0).orEmpty()
            val fullTarget = requestLine.getOrNull(1).orEmpty()
            val qIdx = fullTarget.indexOf('?')
            val path = if (qIdx >= 0) fullTarget.substring(0, qIdx) else fullTarget
            val query = if (qIdx >= 0) fullTarget.substring(qIdx + 1) else ""
            val contentLength = lines.drop(1)
                .firstOrNull { it.lowercase().startsWith("content-length:") }
                ?.substringAfter(':')
                ?.trim()
                ?.toIntOrNull() ?: 0
            val bodyBytes = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = input.read(bodyBytes, read, contentLength - read)
                if (n <= 0) break
                read += n
            }
            val rec = RecordedRequest(
                method = method,
                path = path,
                query = query,
                body = String(bodyBytes, 0, read, StandardCharsets.UTF_8),
            )
            requests.add(rec)
            val (code, resp) = handler(rec)
            val payload = resp.toByteArray(StandardCharsets.UTF_8)
            val statusText = if (code in 200..299) "OK" else "Error"
            val out = s.getOutputStream()
            val respHeaders = "HTTP/1.1 $code $statusText\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${payload.size}\r\n" +
                "Connection: close\r\n\r\n"
            out.write(respHeaders.toByteArray(StandardCharsets.ISO_8859_1))
            out.write(payload)
            out.flush()
        }
    }

    @After
    fun tearDown() {
        running = false
        runCatching { serverSocket.close() }
        executor.shutdownNow()
    }

    private fun client(deviceId: String = "dev_cur"): PlatformApiClient {
        val base = "http://127.0.0.1:${serverSocket.localPort}"
        return PlatformApiClient {
            AgentSettings(
                serverWsUrl = "$base/ws/v1/device",
                deviceId = deviceId,
                sessionJwt = "jwt_test",
            )
        }
    }

    private fun subJson(
        id: String,
        deviceId: String,
        slot: String,
        accountName: String = "",
        wechatId: String = "",
        bindingVersion: Int = 1,
        status: String = "active",
        isActive: Boolean = true,
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("bound_device_id", deviceId)
        .put("wechat_clone_slot", slot)
        .put("wechat_account_name", accountName)
        .put("wechat_id", wechatId)
        .put("binding_version", bindingVersion)
        .put("status", status)
        .put("is_active", isActive)

    @Test
    fun getWeChatCsBindingSelectsUniquePrimaryDeviceInstanceAndValidatesResponse() = runBlocking {
        val target = subJson(
            id = "sub_target",
            deviceId = "dev_cur",
            slot = "primary",
            accountName = "主号客服",
            wechatId = "wxid_primary_1",
            bindingVersion = 3,
        )
        val items = JSONArray()
            .put(subJson(id = "sub_other", deviceId = "dev_other", slot = "primary", accountName = "他设备", wechatId = "wxid_other", bindingVersion = 1))
            .put(subJson(id = "sub_clone", deviceId = "dev_cur", slot = "clone", accountName = "分身号", wechatId = "wxid_clone", bindingVersion = 2))
            .put(subJson(id = "sub_expired", deviceId = "dev_cur", slot = "primary", accountName = "过期", wechatId = "wxid_exp", bindingVersion = 1, status = "expired", isActive = false))
            .put(target)

        handler = { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/services/wechat-cs/instances" ->
                    200 to JSONObject().put("items", items).toString()
                req.method == "GET" && req.path == "/api/v1/services/wechat-cs" ->
                    200 to JSONObject().put("subscription", target).toString()
                else -> 500 to "{}"
            }
        }

        val info = client("dev_cur").getWeChatCsBinding()
        assertEquals("sub_target", info.subscriptionId)
        assertEquals(3, info.bindingVersion)
        assertEquals("primary", info.cloneSlot)
        assertEquals("dev_cur", info.boundDeviceId)
        assertEquals("主号客服", info.accountName)
        assertEquals("wxid_primary_1", info.wechatId)

        assertEquals(2, requests.size)
        assertEquals("/api/v1/services/wechat-cs/instances", requests[0].path)
        assertEquals("/api/v1/services/wechat-cs", requests[1].path)
        assertEquals("subscription_id=sub_target", URLDecoder.decode(requests[1].query, "UTF-8"))
    }

    @Test
    fun getWeChatCsBindingRejectsWhenOnlyOtherDeviceOrCloneOrMultipleMatches() = runBlocking {
        val noPrimaryMatch = JSONArray()
            .put(subJson(id = "sub_other", deviceId = "dev_other", slot = "primary"))
            .put(subJson(id = "sub_clone", deviceId = "dev_cur", slot = "clone"))

        handler = { req ->
            if (req.method == "GET" && req.path == "/api/v1/services/wechat-cs/instances") {
                200 to JSONObject().put("items", noPrimaryMatch).toString()
            } else {
                500 to "{}"
            }
        }

        try {
            client("dev_cur").getWeChatCsBinding()
            fail("Expected failure when no matching primary instance exists")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("dev_cur"))
        }
        assertEquals(1, requests.size)

        requests.clear()
        val duplicateMatches = JSONArray()
            .put(subJson(id = "sub_1", deviceId = "dev_cur", slot = "primary"))
            .put(subJson(id = "sub_2", deviceId = "dev_cur", slot = "primary"))
        handler = { _ -> 200 to JSONObject().put("items", duplicateMatches).toString() }

        try {
            client("dev_cur").getWeChatCsBinding()
            fail("Expected failure on ambiguous multiple primary instances")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("归属不唯一"))
        }
        assertEquals(1, requests.size)
    }

    @Test
    fun getWeChatCsBindingRejectsMismatchedReturnedSubscriptionMetadata() = runBlocking {
        val item = subJson(id = "sub_target", deviceId = "dev_cur", slot = "primary", bindingVersion = 2)
        val badReturned = subJson(id = "sub_target", deviceId = "dev_cur", slot = "clone", bindingVersion = 2)
        handler = { req ->
            when (req.path) {
                "/api/v1/services/wechat-cs/instances" ->
                    200 to JSONObject().put("items", JSONArray().put(item)).toString()
                "/api/v1/services/wechat-cs" ->
                    200 to JSONObject().put("subscription", badReturned).toString()
                else -> 500 to "{}"
            }
        }

        try {
            client("dev_cur").getWeChatCsBinding()
            fail("Expected failure when returned subscription slot is clone")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("primary"))
        }
    }

    @Test
    fun bindWeChatCsAccountTargetsUniqueInstanceAndRejectsImplicitRebindAndClone() = runBlocking {
        val unboundTarget = subJson(id = "sub_target", deviceId = "dev_cur", slot = "primary", bindingVersion = 1)
        val boundAfter = subJson(
            id = "sub_target",
            deviceId = "dev_cur",
            slot = "primary",
            accountName = "客服一号",
            wechatId = "wxid_cs_1",
            bindingVersion = 2,
        )
        val items = JSONArray()
            .put(subJson(id = "sub_other", deviceId = "dev_other", slot = "primary"))
            .put(unboundTarget)

        handler = { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/services/wechat-cs/instances" ->
                    200 to JSONObject().put("items", items).toString()
                req.method == "POST" && req.path == "/api/v1/services/wechat-cs/bind-account" ->
                    200 to JSONObject().put("ok", true).put("message", "已绑定").put("subscription", boundAfter).toString()
                else -> 500 to "{}"
            }
        }

        try {
            client("dev_cur").bindWeChatCsAccount("客服一号", "wxid_cs_1", "clone")
            fail("Expected rejection for clone slot")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("primary"))
        }
        assertEquals(0, requests.size)

        val res = client("dev_cur").bindWeChatCsAccount("客服一号", "wxid_cs_1", "primary")
        assertEquals("sub_target", res.subscriptionId)
        assertEquals(2, res.bindingVersion)
        assertEquals("primary", res.cloneSlot)
        assertEquals("dev_cur", res.boundDeviceId)
        assertEquals(2, requests.size)
        val postBody = JSONObject(requests[1].body)
        assertEquals("sub_target", postBody.getString("subscription_id"))
        assertEquals("dev_cur", postBody.getString("device_id"))
        assertEquals("primary", postBody.getString("wechat_clone_slot"))

        requests.clear()
        val alreadyBoundItems = JSONArray().put(boundAfter)
        handler = { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/services/wechat-cs/instances" ->
                    200 to JSONObject().put("items", alreadyBoundItems).toString()
                req.method == "POST" && req.path == "/api/v1/services/wechat-cs/bind-account" ->
                    200 to JSONObject().put("ok", true).put("message", "已绑定").put("subscription", boundAfter).toString()
                else -> 500 to "{}"
            }
        }
        try {
            client("dev_cur").bindWeChatCsAccount("另一个号", "wxid_other_2", "primary")
            fail("Expected rejection for implicit rebind")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("隐式改绑"))
        }
        assertEquals(1, requests.size)

        requests.clear()
        val sameRes = client("dev_cur").bindWeChatCsAccount("客服一号", "wxid_cs_1", "primary")
        assertEquals("sub_target", sameRes.subscriptionId)
        assertEquals(2, sameRes.bindingVersion)
    }

    @Test
    fun bindWeChatCsAccountRejectsMismatchedVersionOrDeviceInPostResponse() = runBlocking {
        val target = subJson(id = "sub_target", deviceId = "dev_cur", slot = "primary", bindingVersion = 1)
        val badPostResp = subJson(
            id = "sub_target",
            deviceId = "dev_other",
            slot = "primary",
            accountName = "客服一号",
            wechatId = "wxid_cs_1",
            bindingVersion = 2,
        )
        handler = { req ->
            when {
                req.method == "GET" && req.path == "/api/v1/services/wechat-cs/instances" ->
                    200 to JSONObject().put("items", JSONArray().put(target)).toString()
                req.method == "POST" && req.path == "/api/v1/services/wechat-cs/bind-account" ->
                    200 to JSONObject().put("ok", true).put("subscription", badPostResp).toString()
                else -> 500 to "{}"
            }
        }

        try {
            client("dev_cur").bindWeChatCsAccount("客服一号", "wxid_cs_1", "primary")
            fail("Expected rejection when POST response bound_device_id mismatches")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("dev_cur"))
        }
    }
}
