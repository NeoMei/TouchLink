package com.touchlink.android.overlay

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

interface CaptureOverlayGate {
    suspend fun <T> withOverlayTemporarilyHidden(block: suspend () -> T): T
}

class CaptureOverlayVisibilityController(
    private val isMainThread: () -> Boolean,
    private val postToMain: (Runnable) -> Boolean,
    private val hasAttachedOverlay: () -> Boolean,
    private val readCurrentVisible: () -> Boolean,
    private val applyHidden: () -> Unit,
    private val applyVisible: (Boolean) -> Unit,
    private val awaitFrameDrawn: (onDone: () -> Unit) -> Unit,
) : CaptureOverlayGate {
    private val lock = Any()
    private var activeSuppressions: Int = 0
    private var savedWasVisible: Boolean? = null
    private var disposed: Boolean = false
    private var epoch: Long = 0L

    fun isSuppressed(): Boolean = synchronized(lock) { activeSuppressions > 0 && !disposed }

    fun onShowRequested() = synchronized(lock) {
        if (!disposed && activeSuppressions > 0) {
            savedWasVisible = true
        }
    }

    fun onOverlayHiddenOrRemoved() = synchronized(lock) {
        epoch++
        activeSuppressions = 0
        savedWasVisible = null
    }

    fun onServiceShutdown() = synchronized(lock) {
        disposed = true
        epoch++
        activeSuppressions = 0
        savedWasVisible = null
    }

    override suspend fun <T> withOverlayTemporarilyHidden(block: suspend () -> T): T {
        val acquiredEpoch = acquireAndAwaitDraw()
        return try {
            block()
        } finally {
            if (acquiredEpoch != null) {
                withContext(NonCancellable) {
                    releaseOnMain(acquiredEpoch)
                }
            }
        }
    }

    private suspend fun acquireAndAwaitDraw(): Long? {
        var acquiredEpoch: Long? = null
        try {
            val needDrawWait = suspendCancellableCoroutine<Boolean> { cont ->
                val cancelled = AtomicBoolean(false)
                val resumed = AtomicBoolean(false)
                cont.invokeOnCancellation {
                    cancelled.set(true)
                }
                val runAcquire = Runnable {
                    val waitDraw = synchronized(lock) {
                        if (cancelled.get() || !cont.isActive || disposed || !hasAttachedOverlay()) {
                            false
                        } else {
                            val myEpoch = epoch
                            val wasVisible = if (activeSuppressions == 0) {
                                val v = readCurrentVisible()
                                savedWasVisible = v
                                activeSuppressions = 1
                                if (v) {
                                    applyHidden()
                                }
                                v
                            } else {
                                activeSuppressions++
                                savedWasVisible == true
                            }
                            acquiredEpoch = myEpoch
                            wasVisible
                        }
                    }
                    if (resumed.compareAndSet(false, true) && cont.isActive) {
                        cont.resume(waitDraw)
                    }
                }
                if (isMainThread()) {
                    runAcquire.run()
                } else if (!postToMain(runAcquire)) {
                    if (resumed.compareAndSet(false, true) && cont.isActive) {
                        cont.resume(false)
                    }
                }
            }
            if (acquiredEpoch != null && needDrawWait) {
                awaitFrameDrawnOnMain()
            }
            return acquiredEpoch
        } catch (t: Throwable) {
            val ep = acquiredEpoch
            if (ep != null) {
                withContext(NonCancellable) {
                    releaseOnMain(ep)
                }
            }
            throw t
        }
    }

    private suspend fun awaitFrameDrawnOnMain() {
        suspendCancellableCoroutine<Unit> { cont ->
            val resumed = AtomicBoolean(false)
            val cancelled = AtomicBoolean(false)
            cont.invokeOnCancellation {
                cancelled.set(true)
            }
            val complete = {
                if (resumed.compareAndSet(false, true) && cont.isActive) {
                    cont.resume(Unit)
                }
            }
            val trigger = Runnable {
                if (cancelled.get() || !cont.isActive) return@Runnable
                val skipWait = synchronized(lock) { disposed || !hasAttachedOverlay() }
                if (skipWait) {
                    complete()
                    return@Runnable
                }
                awaitFrameDrawn(complete)
            }
            if (isMainThread()) {
                trigger.run()
            } else if (!postToMain(trigger)) {
                complete()
            }
        }
    }

    private suspend fun releaseOnMain(acquiredEpoch: Long) {
        suspendCancellableCoroutine<Unit> { cont ->
            val resumed = AtomicBoolean(false)
            val complete = {
                if (resumed.compareAndSet(false, true) && cont.isActive) {
                    cont.resume(Unit)
                }
            }
            val runRelease = Runnable {
                synchronized(lock) {
                    if (!disposed && epoch == acquiredEpoch && activeSuppressions > 0) {
                        activeSuppressions--
                        if (activeSuppressions == 0) {
                            val restoreVisible = savedWasVisible ?: false
                            savedWasVisible = null
                            if (hasAttachedOverlay()) {
                                applyVisible(restoreVisible)
                            }
                        }
                    }
                }
                complete()
            }
            if (isMainThread()) {
                runRelease.run()
            } else if (!postToMain(runRelease)) {
                complete()
            }
        }
    }
}
