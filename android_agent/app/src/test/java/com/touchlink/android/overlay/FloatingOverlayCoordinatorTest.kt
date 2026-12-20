package com.touchlink.android.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
