package com.touchlink.android.wechat

/** No payload or contact identity is retained in the recovery policy. */
internal object PatrolRecovery {
    fun shouldRebind(enabled: Boolean, connected: Boolean, elapsedMs: Long, sinceAttemptMs: Long): Boolean =
        enabled && !connected && elapsedMs >= 4_500L && sinceAttemptMs >= 30_000L

    fun mayReturnHome(autoEntered: Boolean, needClean: Boolean, candidates: Int, accepted: Int): Boolean =
        autoEntered && needClean && candidates > 0 && accepted == candidates

    fun mayFlush(
        bindingCurrent: Boolean, verified: Boolean, sameWindow: Boolean, online: Boolean, interrupted: Boolean,
    ): Boolean = bindingCurrent && verified && sameWindow && online && !interrupted

    fun freshWake(nowMs: Long, receivedAtMs: Long): Boolean = nowMs - receivedAtMs in 0L..60_000L
}
