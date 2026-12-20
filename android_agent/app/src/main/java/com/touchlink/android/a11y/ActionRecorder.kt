package com.touchlink.android.a11y

import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.RecordedActionItem
import com.touchlink.android.wechat.WeChatInAppAccountDetector
import com.touchlink.android.wechat.WeChatIsolationController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * Multi-signal Accessibility Action Recorder for TouchLink Studio.
 * Captures app switches, clicks, long-clicks, text input (with password privacy masking),
 * and scrolls with both semantic selectors and normalized 0..1000 coordinates.
 */
object ActionRecorder {
    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _events = MutableStateFlow<List<RecordedActionItem>>(emptyList())
    val events: StateFlow<List<RecordedActionItem>> = _events.asStateFlow()

    private var lastEventTs = 0L
    private var lastPkg = ""

    fun startRecording() {
        _events.value = emptyList()
        lastEventTs = System.currentTimeMillis()
        lastPkg = ""
        _isRecording.value = true
        AgentAccessibilityService.recorderCallback = { ev, w, h -> onAccessibilityEvent(ev, w, h) }
        AgentRuntime.log("REC", "已开始录制任务操作，请切到目标 App 示范操作一遍")
    }

    fun stopRecording() {
        _isRecording.value = false
        AgentAccessibilityService.recorderCallback = null
        AgentRuntime.log("REC", "录制已停止，共捕获 ${_events.value.size} 步操作")
    }

    fun clear() {
        _events.value = emptyList()
    }

    fun removeAt(index: Int) {
        val list = _events.value.toMutableList()
        if (index in list.indices) {
            list.removeAt(index)
            _events.value = list
        }
    }

    fun toggleVariable(index: Int) {
        val list = _events.value.toMutableList()
        if (index in list.indices) {
            val item = list[index]
            val next = !item.isVariable
            list[index] = item.copy(
                isVariable = next,
                varName = if (next && item.varName.isBlank()) "param_${index + 1}" else item.varName,
            )
            _events.value = list
        }
    }

    fun appendExtractStep(op: String = "extract_text", key: String = "captured_result") {
        val pkg = AgentAccessibilityService.currentPackage.value
        val item = RecordedActionItem(
            id = UUID.randomUUID().toString().take(8),
            op = op,
            name = if (op == "clipboard_get") "读取剪贴板作为结果" else "采集当前页面文本作为结果",
            pkg = pkg,
            isExtract = true,
            extractKey = key,
        )
        _events.value = _events.value + item
    }

    private fun onAccessibilityEvent(event: AccessibilityEvent, screenW: Int, screenH: Int) {
        if (!_isRecording.value) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isBlank() || pkg == "com.touchlink.android" || pkg == "com.android.systemui") return

        val now = System.currentTimeMillis()
        if (WeChatInAppAccountDetector.isWeChatPackage(pkg) &&
            !WeChatIsolationController.engine.checkScreenshotAllowed(now).allowed
        ) {
            return
        }
        val deltaWait = (now - lastEventTs).coerceIn(300L, 4000L).toInt()

        val src = event.source
        val rect = Rect()
        var cx = 500
        var cy = 500
        var resId = ""
        var desc = event.contentDescription?.toString().orEmpty().take(60)
        var cls = event.className?.toString()?.substringAfterLast('.').orEmpty()
        var isPassword = event.isPassword

        if (src != null) {
            try {
                src.getBoundsInScreen(rect)
                if (!rect.isEmpty) {
                    cx = ((rect.centerX().toFloat() / screenW) * 1000f).toInt().coerceIn(0, 1000)
                    cy = ((rect.centerY().toFloat() / screenH) * 1000f).toInt().coerceIn(0, 1000)
                }
                resId = src.viewIdResourceName?.substringAfterLast('/').orEmpty().take(64)
                if (desc.isBlank()) desc = src.contentDescription?.toString().orEmpty().take(60)
                isPassword = isPassword || src.isPassword
            } finally {
                @Suppress("DEPRECATION")
                runCatching { src.recycle() }
            }
        }

        val text = event.text?.firstOrNull()?.toString().orEmpty().trim().take(80)

        val item: RecordedActionItem? = when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (pkg != lastPkg) {
                    lastPkg = pkg
                    RecordedActionItem(
                        id = UUID.randomUUID().toString().take(8),
                        op = "open_app",
                        name = "打开应用 $pkg",
                        pkg = pkg,
                        waitAfterMs = 1500,
                    )
                } else null
            }

            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val label = text.ifBlank { desc }.ifBlank { resId }.ifBlank { "($cx,$cy)" }
                RecordedActionItem(
                    id = UUID.randomUUID().toString().take(8),
                    op = "tap",
                    name = "点击 $label",
                    pkg = pkg,
                    text = text,
                    resId = resId,
                    desc = desc,
                    cls = cls,
                    x = cx,
                    y = cy,
                    waitAfterMs = deltaWait,
                )
            }

            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                val label = text.ifBlank { desc }.ifBlank { "($cx,$cy)" }
                RecordedActionItem(
                    id = UUID.randomUUID().toString().take(8),
                    op = "long_click",
                    name = "长按 $label",
                    pkg = pkg,
                    text = text,
                    resId = resId,
                    desc = desc,
                    cls = cls,
                    x = cx,
                    y = cy,
                    waitAfterMs = deltaWait,
                )
            }

            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                if (isPassword || text.isBlank()) {
                    null // Privacy guard: never record password plaintexts!
                } else {
                    // Debounce consecutive keystrokes into one set_text step
                    val cur = _events.value.toMutableList()
                    val last = cur.lastOrNull()
                    if (last != null && last.op == "set_text" && last.pkg == pkg && (now - lastEventTs) < 2500L) {
                        cur[cur.lastIndex] = last.copy(text = text, name = "输入「${text.take(18)}」")
                        _events.value = cur
                        lastEventTs = now
                        return
                    }
                    RecordedActionItem(
                        id = UUID.randomUUID().toString().take(8),
                        op = "set_text",
                        name = "输入「${text.take(18)}」",
                        pkg = pkg,
                        text = text,
                        resId = resId,
                        cls = cls,
                        x = cx,
                        y = cy,
                        waitAfterMs = 900,
                    )
                }
            }

            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if ((now - lastEventTs) < 800L) null else RecordedActionItem(
                    id = UUID.randomUUID().toString().take(8),
                    op = "swipe",
                    name = "滑动页面",
                    pkg = pkg,
                    x = 500,
                    y = 740,
                    waitAfterMs = 700,
                )
            }

            else -> null
        }

        if (item != null && _events.value.size < 60) {
            lastEventTs = now
            _events.value = _events.value + item
        }
    }
}
