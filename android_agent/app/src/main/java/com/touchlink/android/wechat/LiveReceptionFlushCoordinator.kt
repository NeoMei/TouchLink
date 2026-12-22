package com.touchlink.android.wechat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

class LiveReceptionFlushCoordinator(
    private val liveEngine: WeChatLiveReceptionEngine,
    private val isWsOnline: () -> Boolean,
    private val pushLiveEvent: suspend (LiveInboundMessage) -> JSONObject,
    private val onStateSnapshot: (LiveReceptionStepResult) -> Unit,
    private val onSessionInvalidatedByServer: (LiveAckEvaluation) -> Unit,
    private val onConnectionDropped: (Long) -> Unit,
    private val onLog: (String, String) -> Unit = { _, _ -> },
    private val retryDelayMs: Long = 1500L,
    private val nowMsProvider: (() -> Long)? = null,
) {
    private val stateLock = Any()
    private val sessionMutexes = LinkedHashMap<Long, Mutex>()
    private val activeJobs = LinkedHashMap<Long, Job>()
    private var inFlightUploadCount: Int = 0

    private fun mutexForSession(token: Long): Mutex = synchronized(stateLock) {
        val existing = sessionMutexes[token]
        if (existing != null) return@synchronized existing
        val created = Mutex()
        sessionMutexes[token] = created
        while (sessionMutexes.size > 12) {
            val oldestKey = sessionMutexes.keys.firstOrNull { it != token } ?: break
            sessionMutexes.remove(oldestKey)
        }
        created
    }

    fun launchFlush(
        scope: CoroutineScope,
        expectedSessionToken: Long = liveEngine.currentSessionToken(),
    ): Job? {
        if (expectedSessionToken <= 0L || expectedSessionToken != liveEngine.currentSessionToken()) {
            return null
        }
        return synchronized(stateLock) {
            val existing = activeJobs[expectedSessionToken]
            if (existing != null && existing.isActive) {
                return@synchronized existing
            }
            val staleTokens = activeJobs.keys.filter { it != expectedSessionToken }
            for (stale in staleTokens) {
                activeJobs.remove(stale)?.cancel()
            }
            val job = scope.launch {
                try {
                    flushSession(expectedSessionToken)
                } finally {
                    synchronized(stateLock) {
                        if (activeJobs[expectedSessionToken] === coroutineContext[Job]) {
                            activeJobs.remove(expectedSessionToken)
                        }
                    }
                }
            }
            activeJobs[expectedSessionToken] = job
            job
        }
    }

    fun isFlushing(): Boolean = synchronized(stateLock) {
        inFlightUploadCount > 0 || activeJobs.values.any { it.isActive }
    }

    fun cancelActiveFlushes() {
        val toCancel = synchronized(stateLock) {
            val list = activeJobs.values.toList()
            activeJobs.clear()
            list
        }
        for (job in toCancel) {
            job.cancel()
        }
    }

    suspend fun flushSession(expectedSessionToken: Long) {
        if (expectedSessionToken <= 0L || expectedSessionToken != liveEngine.currentSessionToken()) {
            return
        }
        val mutex = mutexForSession(expectedSessionToken)
        mutex.withLock {
            while (currentCoroutineContext().isActive &&
                liveEngine.currentSessionToken() == expectedSessionToken &&
                liveEngine.isActive()
            ) {
                if (!isWsOnline()) {
                    if (liveEngine.currentSessionToken() == expectedSessionToken) {
                        onConnectionDropped(expectedSessionToken)
                    }
                    break
                }
                val checkNowMs = nowMsProvider?.invoke()
                if (checkNowMs != null) {
                    val expiredSnap = liveEngine.expireIfReceiptExpired(
                        nowMs = checkNowMs,
                        expectedSessionToken = expectedSessionToken,
                    )
                    if (expiredSnap != null) {
                        onStateSnapshot(expiredSnap)
                        onLog("LIVE", "联系人核验回执已到期，已停止旧队列上传并销毁核验凭证 unconfirmed=${expiredSnap.unconfirmedCountAtInterruption}")
                        onSessionInvalidatedByServer(
                            LiveAckEvaluation(
                                accepted = false,
                                errorCode = expiredSnap.errorCode,
                                recoverableHintZh = expiredSnap.messageZh,
                                shouldInvalidateContactSession = true,
                            )
                        )
                        break
                    }
                }
                val peeked = liveEngine.peekNextPendingWithToken(checkNowMs) ?: break
                if (peeked.first != expectedSessionToken) {
                    break
                }
                val next = peeked.second
                synchronized(stateLock) { inFlightUploadCount++ }
                var ackObj: JSONObject? = null
                var errObj: Throwable? = null
                var shouldBreak = false
                var shouldDelayRetry = false
                try {
                    try {
                        ackObj = pushLiveEvent(next)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        errObj = t
                    }
                    val eval = liveEngine.onLivePushOutcome(
                        dedupeKey = next.dedupeKey,
                        ack = ackObj,
                        error = errObj,
                        expectedSessionToken = expectedSessionToken,
                    )
                    if (eval.staleSessionIgnored) {
                        shouldBreak = true
                    } else {
                        val snap = liveEngine.snapshotState()
                        if (eval.shouldInvalidateContactSession) {
                            if (snap.status == LiveReceptionStatus.PAUSED &&
                                snap.sessionToken == 0L &&
                                snap.errorCode == eval.errorCode
                            ) {
                                onStateSnapshot(snap)
                                val latest = liveEngine.snapshotState()
                                if (latest.status == LiveReceptionStatus.PAUSED &&
                                    latest.sessionToken == 0L &&
                                    latest.errorCode == eval.errorCode
                                ) {
                                    onLog("LIVE", "服务端校验会话失效，已销毁核验凭证 code=${eval.errorCode}")
                                    onSessionInvalidatedByServer(eval)
                                }
                            }
                            shouldBreak = true
                        } else if (liveEngine.currentSessionToken() != expectedSessionToken ||
                            snap.sessionToken != expectedSessionToken
                        ) {
                            shouldBreak = true
                        } else {
                            onStateSnapshot(snap)
                            if (!eval.accepted) {
                                if (!isWsOnline()) {
                                    onConnectionDropped(expectedSessionToken)
                                } else {
                                    onLog("LIVE", "实时消息待重试未丢弃 code=${eval.errorCode}")
                                    shouldDelayRetry = true
                                }
                                shouldBreak = true
                            } else {
                                onLog("LIVE", "实时消息已确认入库 role=${next.roleWire} count=${snap.deliveredCount}")
                            }
                        }
                    }
                } finally {
                    synchronized(stateLock) {
                        inFlightUploadCount = (inFlightUploadCount - 1).coerceAtLeast(0)
                    }
                }
                if (shouldDelayRetry && retryDelayMs > 0L) {
                    delay(retryDelayMs)
                }
                if (shouldBreak) {
                    break
                }
            }
        }
    }
}
