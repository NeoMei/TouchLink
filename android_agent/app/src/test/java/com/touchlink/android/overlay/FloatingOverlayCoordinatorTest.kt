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
    fun receptionSubtitleMapsPrimaryExpiredAndConsentErrorsBeforeCacheAndRender() {
        val coordinator = FloatingOverlayCoordinator()

        val primary = coordinator.onReceptionUpdate(
            title = "联系人核验",
            subtitle = "WECHAT_PRIMARY_UNVERIFIED: 已启动客户核验：请先在主微信(u0)打开右下角「我」页核验主微信号",
            showBackfillActions = true,
            liveActive = false,
            isShow = true,
        )
        assertNotNull(primary)
        assertEquals("联系人核验", primary!!.title)
        assertEquals("去我页核验主微信", primary.subtitle)
        assertTrue(primary.showBackfillActions)
        assertFalse(primary.liveActive)
        assertTrue(primary.isShow)
        assertFalse(primary.running)

        val primaryZh = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "主微信尚未核验，下一步请打开主微信「我」页并点「核验」",
            showBackfillActions = true,
            liveActive = false,
        )
        assertEquals("去我页核验主微信", primaryZh!!.subtitle)

        val expiredCode = coordinator.onReceptionUpdate(
            title = "联系人核验",
            subtitle = "CONTACT_SESSION_EXPIRED: 联系人本地核验会话已失效，请重新核验联系人资料页",
            showBackfillActions = true,
            liveActive = false,
        )
        assertEquals("重新核验联系人", expiredCode!!.subtitle)

        val expiredZh = coordinator.onReceptionUpdate(
            title = "接待已暂停",
            subtitle = "服务端校验联系会话已失效，实时接待已暂停，请重新核验联系人",
            showBackfillActions = true,
            liveActive = false,
        )
        assertEquals("重新核验联系人", expiredZh!!.subtitle)

        val consentCode = coordinator.onReceptionUpdate(
            title = "接待已暂停",
            subtitle = "OCR_CONSENT_SUSPENDED: 正在等待单次屏幕识字系统授权，请确认后自动恢复当前会话",
            showBackfillActions = true,
            liveActive = false,
        )
        assertEquals("请确认单次识别", consentCode!!.subtitle)

        val consentZh = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "请在弹窗同意单次本机识字，以建立当前私聊基线",
            showBackfillActions = true,
            liveActive = false,
        )
        assertEquals("请确认单次识别", consentZh!!.subtitle)

        coordinator.onTaskUpdate("远程任务执行中", "动作: click", running = true)
        val cachedWhileRunning = coordinator.onReceptionUpdate(
            title = "联系人核验",
            subtitle = "WECHAT_PRIMARY_UNVERIFIED: 已启动客户核验：",
            showBackfillActions = true,
            liveActive = true,
        )
        assertNull(cachedWhileRunning)

        val restored = coordinator.onTaskUpdate("待命", "完成", running = false)
        assertEquals("联系人核验", restored.title)
        assertEquals("去我页核验主微信", restored.subtitle)
        assertTrue(restored.showBackfillActions)
        assertTrue(restored.liveActive)
    }

    @Test
    fun receptionSubtitleStripsUppercaseCodesMasksExceptionsAndIdsAndKeepsChineseReadable() {
        val coordinator = FloatingOverlayCoordinator()

        val stripped = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "NOT_IN_PRIVATE_CHAT: 请打开目标单人私聊窗口",
            showBackfillActions = true,
            liveActive = false,
        )
        assertEquals("请打开目标单人私聊窗口", stripped!!.subtitle)

        val maskedId = coordinator.onReceptionUpdate(
            title = "联系人核验",
            subtitle = "CHAT_CONTACT_MISMATCH: 联系人 wxid_abc123 与 verification_id=ver_9988 不一致",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertFalse(maskedId.subtitle.contains("CHAT_CONTACT_MISMATCH"))
        assertFalse(maskedId.subtitle.contains("wxid_abc123"))
        assertFalse(maskedId.subtitle.contains("verification_id"))
        assertFalse(maskedId.subtitle.contains("ver_9988"))
        assertTrue(maskedId.subtitle.contains("***"))
        assertTrue(maskedId.subtitle.contains("联系人"))

        val maskedNetException = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "BACKFILL_ACK_ERROR: java.net.SocketTimeoutException: failed to connect to https://api.example.com/10.0.0.1:8080",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertFalse(maskedNetException.subtitle.contains("BACKFILL_ACK_ERROR"))
        assertFalse(maskedNetException.subtitle.contains("SocketTimeoutException"))
        assertFalse(maskedNetException.subtitle.contains("api.example.com"))
        assertFalse(maskedNetException.subtitle.contains("10.0.0.1"))
        assertTrue(maskedNetException.subtitle.any { it in '\u4e00'..'\u9fff' })

        val maskedStack = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "java.lang.IllegalStateException: boom at com.touchlink.android.Foo.bar(Foo.kt:12)",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertFalse(maskedStack.subtitle.contains("IllegalStateException"))
        assertFalse(maskedStack.subtitle.contains("com.touchlink"))
        assertFalse(maskedStack.subtitle.contains("Foo.kt"))
        assertEquals("系统异常，请重试", maskedStack.subtitle)

        val bareKnown = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "SERVER_ACK_TIMEOUT",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("服务暂未响应，请重试", bareKnown.subtitle)

        val bareUnknown = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "UNKNOWN_CUSTOM_CODE",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("操作失败，请重试", bareUnknown.subtitle)
    }

    @Test
    fun normalTasksEmergencyStopAndPlainReceptionPromptsRemainUnchanged() {
        val coordinator = FloatingOverlayCoordinator()

        val plainPrompts = listOf(
            "主微信已核验 · 打开对方资料页",
            "步骤1：请先在主微信打开「我」页",
            "缺少单次屏幕识字授权，请重试",
            "历史补收成功：入库 2 条，去重 1 条",
        )
        for (prompt in plainPrompts) {
            val state = coordinator.onReceptionUpdate(
                title = "微信实时接待",
                subtitle = prompt,
                showBackfillActions = true,
                liveActive = true,
            )!!
            assertEquals(prompt, state.subtitle)
        }

        val runningTask = coordinator.onTaskUpdate(
            title = "远程任务执行中",
            subtitle = "WECHAT_PRIMARY_UNVERIFIED: raw",
            running = true,
        )
        assertEquals("WECHAT_PRIMARY_UNVERIFIED: raw", runningTask.subtitle)
        assertTrue(coordinator.isTaskRunning())

        val stopped = coordinator.onEmergencyStop(
            reason = "WECHAT_PRIMARY_UNVERIFIED: 急停保留原原因",
            fallbackShowBackfill = false,
            fallbackLiveActive = true,
        )
        assertFalse(coordinator.isTaskRunning())
        assertEquals("WECHAT_PRIMARY_UNVERIFIED: 急停保留原原因", stopped.subtitle)

        coordinator.reset()
        val fallbackTask = coordinator.onTaskUpdate(
            title = "待命",
            subtitle = "java.lang.IllegalStateException",
            running = false,
        )
        assertEquals("java.lang.IllegalStateException", fallbackTask.subtitle)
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

    @Test
    fun ocrCaptureErrorsRenderDistinguishableChinesePromptsAndNeverFallbackToMeTab() {
        val coordinator = FloatingOverlayCoordinator()

        val noFrame = coordinator.onReceptionUpdate(
            title = "联系人核验",
            subtitle = "OCR_NO_FRAME: 未收到屏幕采集帧，请确认主微信画面可见后重试",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("未收到屏幕画面，请重试", noFrame.subtitle)

        val blankFrame = coordinator.onReceptionUpdate(
            title = "联系人核验",
            subtitle = "OCR_BLANK_FRAME: 采集到黑屏或空白画面，请确认主微信在前台后重试",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("黑屏，请查共享保护", blankFrame.subtitle)

        val decodeFailed = coordinator.onReceptionUpdate(
            title = "联系人核验",
            subtitle = "OCR_FRAME_DECODE_FAILED: 屏幕帧格式或缓冲区解码失败，请重试",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("屏幕帧解码失败，请重试", decodeFailed.subtitle)

        val cancelled = coordinator.onReceptionUpdate(
            title = "联系人核验",
            subtitle = "OCR_CONSENT_CANCELLED: 用户取消单次屏幕识字授权，未核验主微信",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("已取消单次识别", cancelled.subtitle)

        val projectionUnavailable = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "MEDIA_PROJECTION_UNAVAILABLE: 单次屏幕采集句柄获取失败，请重试",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("录屏授权初始化失败", projectionUnavailable.subtitle)

        val recFailed = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "OCR_RECOGNITION_FAILED: 本机屏幕识字识别失败，请重试",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("本机识字失败，请重试", recFailed.subtitle)

        val bareNoFrame = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "OCR_NO_FRAME",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("未收到屏幕画面，请重试", bareNoFrame.subtitle)

        val bareBlank = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "OCR_BLANK_FRAME",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("黑屏，请查共享保护", bareBlank.subtitle)

        val bareDecode = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "OCR_FRAME_DECODE_FAILED",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("屏幕帧解码失败，请重试", bareDecode.subtitle)
    }

    @Test
    fun a11yNodesEmptyGuidesOneShotOcrWithoutMisleadingToggleAndPreservesA11yDisabled() {
        val coordinator = FloatingOverlayCoordinator()

        val bareEmpty = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "A11Y_NODES_EMPTY",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("界面文本受限，改用单次识字", bareEmpty.subtitle)
        assertFalse(bareEmpty.subtitle.contains("开启无障碍"))

        val withDetailEmpty = coordinator.onReceptionUpdate(
            title = "联系人核验",
            subtitle = "A11Y_NODES_EMPTY: 当前微信窗口无障碍节点为空（一加 Android 16 常见系统限制）",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("界面文本受限，改用单次识字", withDetailEmpty.subtitle)
        assertFalse(withDetailEmpty.subtitle.contains("开启无障碍"))

        val a11yDisabled = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "A11Y_DISABLED",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("请开启无障碍服务", a11yDisabled.subtitle)
    }

    @Test
    fun uncertainChatNoticeOrBubbleFormatsConcisePromptWithoutTruncation() {
        val coordinator = FloatingOverlayCoordinator()

        val uncertainNotice = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN: 检测到消息气泡与系统通知混杂",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("气泡不清，调整后重试", uncertainNotice.subtitle)

        val bareUncertainNotice = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "CHAT_NOTICE_OR_BUBBLE_UNCERTAIN",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("气泡不清，调整后重试", bareUncertainNotice.subtitle)

        val legacyBody = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "检测到消息气泡与系统通知或低置信消息混合，请重试",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("气泡不清，调整后重试", legacyBody.subtitle)

        val managerBoundary = coordinator.onReceptionUpdate(
            title = "微信实时接待",
            subtitle = "OCR_BUBBLE_BOUNDARY_UNCERTAIN: 经理对话气泡边界不清",
            showBackfillActions = true,
            liveActive = false,
        )!!
        assertEquals("气泡边界不清，请重试", managerBoundary.subtitle)
    }
}
