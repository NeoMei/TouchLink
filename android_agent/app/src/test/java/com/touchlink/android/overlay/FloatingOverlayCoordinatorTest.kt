package com.touchlink.android.overlay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class FloatingOverlayCoordinatorTest {

    @Test
    fun receptionUpdatesNeverOverwriteRunningTaskStopButtonAndRestoreOnTaskFinish() {
        val coordinator = FloatingOverlayCoordinator()

        val initial = coordinator.onReceptionUpdate(
            title = "接待中 · 已收 2 条",
            subtitle = "实时接待中",
            showBackfillActions = true,
            liveActive = true,
        )
        assertNotNull(initial)
        assertFalse(initial!!.running)
        assertTrue(initial.showBackfillActions)
        assertTrue(initial.liveActive)

        val taskStart = coordinator.onTaskUpdate(
            title = "远程任务执行中",
            subtitle = "动作: tap",
            running = true,
        )
        assertTrue(coordinator.isTaskRunning())
        assertTrue(taskStart.running)
        assertEquals("远程任务执行中", taskStart.title)

        val ignoredLivePause = coordinator.onReceptionUpdate(
            title = "接待已暂停",
            subtitle = "窗口切换已暂停",
            showBackfillActions = true,
            liveActive = false,
        )
        assertNull(ignoredLivePause)
        assertTrue(coordinator.isTaskRunning())

        val ignoredVerify = coordinator.onReceptionUpdate(
            title = "联系人核验",
            subtitle = "请打开对方资料页",
            showBackfillActions = true,
            liveActive = false,
        )
        assertNull(ignoredVerify)

        val ignoredStandby = coordinator.onStandbyShow(
            title = "TouchLink · 灵指 · 托管",
            subtitle = "实时接待与补收就绪",
            showBackfillActions = true,
            liveActive = false,
        )
        assertNull(ignoredStandby)
        assertTrue(coordinator.isTaskRunning())

        val restoredAfterTask = coordinator.onTaskUpdate(
            title = "TouchLink · 灵指 · 在线",
            subtitle = "等待 Server 下发任务",
            running = false,
        )
        assertFalse(coordinator.isTaskRunning())
        assertFalse(restoredAfterTask.running)
        assertEquals("联系人核验", restoredAfterTask.title)
        assertEquals("请打开对方资料页", restoredAfterTask.subtitle)
        assertTrue(restoredAfterTask.showBackfillActions)
        assertFalse(restoredAfterTask.liveActive)
    }

    @Test
    fun emergencyStopEndsTaskAndPreservesBackfillAndLiveFlags() {
        val coordinator = FloatingOverlayCoordinator()
        coordinator.onReceptionUpdate(
            title = "接待中 · 已收 5 条",
            subtitle = "实时接待中",
            showBackfillActions = true,
            liveActive = true,
        )
        coordinator.onTaskUpdate("TouchLink · 自主执行", "打开设置", running = true)
        assertTrue(coordinator.isTaskRunning())

        val stopped = coordinator.onEmergencyStop(
            reason = "悬浮球一键物理急停",
            fallbackShowBackfill = false,
            fallbackLiveActive = true,
        )
        assertFalse(coordinator.isTaskRunning())
        assertFalse(stopped.running)
        assertEquals("TouchLink · 已暂停", stopped.title)
        assertEquals("悬浮球一键物理急停", stopped.subtitle)
        assertTrue(stopped.showBackfillActions)
        assertTrue(stopped.liveActive)
    }

    @Test
    fun captureOverlayGateHidesBeforeDrawRestoresOnSuccessFailureCancelAndHandlesMissingOverlayOrShutdown() = runBlocking {
        val attached = AtomicBoolean(true)
        val visible = AtomicBoolean(true)
        val hideCalls = AtomicInteger(0)
        val showRestoreCalls = AtomicInteger(0)
        val drawWaitCalls = AtomicInteger(0)
        val timeline = mutableListOf<String>()
        val mainQueue = mutableListOf<Runnable>()

        fun drainMain() {
            while (mainQueue.isNotEmpty()) {
                mainQueue.removeAt(0).run()
            }
        }

        val controller = CaptureOverlayVisibilityController(
            isMainThread = { true },
            postToMain = { r ->
                mainQueue.add(r)
                true
            },
            hasAttachedOverlay = { attached.get() },
            readCurrentVisible = { visible.get() },
            applyHidden = {
                hideCalls.incrementAndGet()
                visible.set(false)
                timeline.add("hide")
            },
            applyVisible = { restore ->
                showRestoreCalls.incrementAndGet()
                visible.set(restore)
                timeline.add("restore:$restore")
            },
            awaitFrameDrawn = { onDone ->
                drawWaitCalls.incrementAndGet()
                timeline.add("draw")
                onDone()
            },
        )

        val result = controller.withOverlayTemporarilyHidden {
            assertFalse(visible.get())
            assertTrue(controller.isSuppressed())
            timeline.add("capture")
            "ok"
        }
        drainMain()
        assertEquals("ok", result)
        assertTrue(visible.get())
        assertFalse(controller.isSuppressed())
        assertEquals(listOf("hide", "draw", "capture", "restore:true"), timeline)

        timeline.clear()
        val failed = runCatching {
            controller.withOverlayTemporarilyHidden {
                assertFalse(visible.get())
                timeline.add("capture_fail")
                throw IllegalStateException("CAPTURE_BOOM")
            }
        }
        assertTrue(failed.isFailure)
        assertTrue(visible.get())
        assertFalse(controller.isSuppressed())
        assertEquals(listOf("hide", "draw", "capture_fail", "restore:true"), timeline)

        timeline.clear()
        val drawEntered = CompletableDeferred<Unit>()
        var pendingDrawCallback: (() -> Unit)? = null
        val asyncController = CaptureOverlayVisibilityController(
            isMainThread = { true },
            postToMain = { r ->
                r.run()
                true
            },
            hasAttachedOverlay = { attached.get() },
            readCurrentVisible = { visible.get() },
            applyHidden = {
                visible.set(false)
                timeline.add("hide")
            },
            applyVisible = { restore ->
                visible.set(restore)
                timeline.add("restore:$restore")
            },
            awaitFrameDrawn = { onDone ->
                pendingDrawCallback = onDone
                drawEntered.complete(Unit)
            },
        )
        val job = launch(Dispatchers.Unconfined) {
            asyncController.withOverlayTemporarilyHidden {
                timeline.add("unreachable")
            }
        }
        drawEntered.await()
        assertFalse(visible.get())
        job.cancel(CancellationException("ABORT_CAPTURE"))
        job.join()
        assertTrue(visible.get())
        assertFalse(asyncController.isSuppressed())
        assertEquals(listOf("hide", "restore:true"), timeline)
        assertNotNull(pendingDrawCallback)

        timeline.clear()
        visible.set(false)
        controller.withOverlayTemporarilyHidden {
            assertFalse(visible.get())
            timeline.add("capture_already_hidden")
        }
        assertFalse(visible.get())
        assertEquals(listOf("capture_already_hidden", "restore:false"), timeline)

        timeline.clear()
        attached.set(false)
        val hideBefore = hideCalls.get()
        val drawBefore = drawWaitCalls.get()
        val restoreBefore = showRestoreCalls.get()
        controller.withOverlayTemporarilyHidden {
            timeline.add("capture_no_overlay")
        }
        assertEquals(hideBefore, hideCalls.get())
        assertEquals(drawBefore, drawWaitCalls.get())
        assertEquals(restoreBefore, showRestoreCalls.get())
        assertEquals(listOf("capture_no_overlay"), timeline)

        attached.set(true)
        visible.set(true)
        timeline.clear()
        controller.withOverlayTemporarilyHidden {
            controller.onOverlayHiddenOrRemoved()
            attached.set(false)
            visible.set(false)
            timeline.add("capture_while_service_hides")
        }
        assertFalse(visible.get())
        assertEquals(listOf("hide", "draw", "capture_while_service_hides"), timeline)

        attached.set(true)
        visible.set(false)
        timeline.clear()
        controller.withOverlayTemporarilyHidden {
            controller.onShowRequested()
            assertFalse(visible.get())
            timeline.add("capture_show_requested_while_suppressed")
        }
        assertTrue(visible.get())
        assertEquals(listOf("capture_show_requested_while_suppressed", "restore:true"), timeline)

        attached.set(true)
        visible.set(true)
        timeline.clear()
        controller.withOverlayTemporarilyHidden {
            assertFalse(visible.get())
            controller.withOverlayTemporarilyHidden {
                assertFalse(visible.get())
                timeline.add("nested_inner")
            }
            assertFalse(visible.get())
            timeline.add("nested_outer")
        }
        assertTrue(visible.get())
        assertEquals(listOf("hide", "draw", "draw", "nested_inner", "nested_outer", "restore:true"), timeline)

        attached.set(true)
        visible.set(true)
        timeline.clear()
        controller.withOverlayTemporarilyHidden {
            controller.onServiceShutdown()
            timeline.add("capture_during_shutdown")
        }
        assertFalse(visible.get())
        assertEquals(listOf("hide", "draw", "capture_during_shutdown"), timeline)
    }
}
