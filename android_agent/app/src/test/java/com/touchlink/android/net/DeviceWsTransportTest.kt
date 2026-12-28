package com.touchlink.android.net

import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real OkHttp and a loopback-only peer. Never connects to TouchLink or an Android device. */
class DeviceWsTransportTest {
    private class Events : WebSocketListener() {
        val failed = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            failed.countDown()
        }
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (text == "ok") delivered.countDown()
        }
    }

    private fun peer(test: (Socket, Events) -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val client = newDeviceWsClient()
            val events = Events()
            val ws = client.newWebSocket(
                Request.Builder().url("ws://127.0.0.1:${server.localPort}/test").build(), events,
            )
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 26_000
                    test(socket, events)
                }
            } finally {
                ws.cancel()
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test fun silentPeerAfterTcpConnectCannotParkReconnectionIndefinitely() = peer { socket, events ->
        assertTrue(socket.getInputStream().read() >= 0)
        assertTrue("HTTP upgrade never timed out", events.failed.await(17, TimeUnit.SECONDS))
    }

    @Test fun delayedPongDoesNotDiscardARecoveringConnection() = peer { socket, events ->
        val input = socket.getInputStream()
        val headers = input.bufferedReader(Charsets.US_ASCII)
        val key = generateSequence { headers.readLine()?.takeIf { it.isNotEmpty() } }
            .first { it.startsWith("Sec-WebSocket-Key:", true) }.substringAfter(':').trim()
        val accept = (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encodeUtf8().sha1().base64()
        val output = socket.getOutputStream()
        output.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n" +
            "Connection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n").toByteArray())
        output.flush()
        // Empty masked ping, including its four-byte mask. This also exercises idle time
        // beyond the HTTP handshake budget on an already upgraded connection.
        assertEquals(0x89, input.read())
        assertEquals(0x80, input.read())
        repeat(4) { if (input.read() < 0) throw EOFException() }
        assertFalse("discarded before link recovered", events.failed.await(17, TimeUnit.SECONDS))
        output.write(byteArrayOf(0x8a.toByte(), 0, 0x81.toByte(), 2, 111, 107))
        output.flush()
        assertTrue("no reply after recovery", events.delivered.await(2, TimeUnit.SECONDS))
    }
}
