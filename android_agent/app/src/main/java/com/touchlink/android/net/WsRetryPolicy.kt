package com.touchlink.android.net

/** All calls are serialized by ServerWsClient.connectLock. Only one dial may consume a ticket. */
internal class WsRetryPolicy {
    class Ticket(val maxDelayMs: Long)

    private var pending: Ticket? = null
    private var validatedRoute: Long? = null
    private var openedAtMs: Long? = null
    private var backoffMs = INITIAL_MS

    fun reset() {
        pending = null
        validatedRoute = null
        openedAtMs = null
        backoffMs = INITIAL_MS
    }

    fun opened(nowMs: Long) {
        openedAtMs = nowMs
    }

    fun heartbeat(nowMs: Long) {
        val since = openedAtMs ?: return
        // A successful upgrade alone can be followed immediately by another failure.
        if (nowMs - since >= 45_000L) {
            backoffMs = INITIAL_MS
            openedAtMs = null
        }
    }

    fun draining() {
        backoffMs = 1_000L
    }

    fun schedule(): Ticket {
        openedAtMs = null
        return Ticket(backoffMs).also { pending = it }
    }

    fun take(ticket: Ticket): Boolean {
        if (pending !== ticket) return false
        pending = null
        backoffMs = minOf(15_000L, backoffMs * 18 / 10)
        return true
    }

    fun network(handle: Long, validated: Boolean): Boolean {
        if (!validated) {
            if (validatedRoute == handle) validatedRoute = null
            return false
        }
        if (validatedRoute == handle) return false
        validatedRoute = handle
        val ticket = pending ?: return false
        return take(ticket)
    }

    private companion object {
        const val INITIAL_MS = 1_500L
    }
}
