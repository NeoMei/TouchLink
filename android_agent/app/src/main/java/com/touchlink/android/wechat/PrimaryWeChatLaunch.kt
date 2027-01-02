package com.touchlink.android.wechat

import android.content.pm.ApplicationInfo
import android.os.Process
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.agent.AgentRuntime
import kotlinx.coroutines.delay

/** Only for a managed patrol starting from the launcher or TouchLink itself. */
internal object PrimaryWeChatLaunch {
    const val CHOOSER = "com.oplus.multiapp"
    private const val TIMEOUT_MS = 3_000L
    private const val POST_CLICK_TIMEOUT_MS = 5_000L
    enum class Result { NOTIFICATION, HOME, DEFERRED, BLOCKED }

    // The general observation API deliberately hides TouchLink's own windows.
    // Inspect the actual focused application here instead of treating an empty list as idle.
    // ColorOS shows the dual-app chooser as a focused TYPE_APPLICATION dialog over the idle host,
    // so during launch monitoring (`requireSingle = false`) select the topmost focused/active window.
    internal data class WindowEntry(
        val id: Int,
        val layer: Int,
        val isActive: Boolean,
        val isFocused: Boolean,
    )

    internal fun selectForegroundWindowId(entries: List<WindowEntry>, requireSingle: Boolean): Int? {
        val valid = entries.filter { it.id > 0 }
        val chosen = if (requireSingle) {
            valid.singleOrNull()
        } else {
            val top = valid.sortedByDescending { it.layer }.firstOrNull()
            top?.takeIf { topWin -> valid.none { it.id != topWin.id && (it.isFocused || it.isActive) } }
        } ?: return null
        return chosen.id.takeIf { chosen.isActive && chosen.isFocused && it > 0 }
    }

    private fun foreground(svc: AgentAccessibilityService, requireSingle: Boolean = true): AccessibilityNodeInfo? {
        val windows = svc.windows
        if (windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } &&
            svc.inspectImeVisibleForReconcile()
        ) return null
        val appWindows = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.id > 0 }
        val winId = selectForegroundWindowId(
            appWindows.map { WindowEntry(it.id, it.layer, it.isActive, it.isFocused) },
            requireSingle = requireSingle,
        ) ?: return null
        val win = appWindows.firstOrNull { it.id == winId } ?: return null
        return win.root?.takeIf { it.windowId == win.id }
    }

    fun idlePackages(svc: AgentAccessibilityService): List<String> =
        listOfNotNull(foreground(svc)?.packageName?.toString())

    internal data class Choice(val window: Int, val title: String, val labels: List<String>) {
        fun isPrimaryPair() = window > 0 && title == "选择打开的应用" && labels.size == 2 &&
            labels.first() == "微信" && labels.last().isNotBlank() &&
            labels.last().trim() != "微信" && !labels.last().trim().equals("WeChat", ignoreCase = true)
    }

    internal fun maySelect(
        prior: Choice?, current: Choice, originWindow: Int, elapsed: Long, systemApp: Boolean,
    ) = systemApp && originWindow > 0 && current.window != originWindow && elapsed in 0L..TIMEOUT_MS &&
        current.isPrimaryPair() && prior == current

    private fun primaryRow(root: AccessibilityNodeInfo): Pair<Choice, AccessibilityNodeInfo>? {
        fun AccessibilityNodeInfo.valid() = windowId == root.windowId &&
            packageName?.toString() == CHOOSER && isVisibleToUser && isEnabled
        fun unique(id: String) = root.findAccessibilityNodeInfosByViewId("$CHOOSER:id/$id")
            .singleOrNull()?.takeIf { it.valid() }
        val title = unique("alertTitle")?.text?.toString() ?: return null
        val list = unique("recycler_view") ?: return null
        if (list.childCount != 2) return null
        val rows = (0..1).map { list.getChild(it)?.takeIf { row -> row.valid() && row.isClickable } ?: return null }
        val labels = rows.map { row ->
            // ColorOS 16 spells this resource "lable". Never use a tap coordinate or a guessed row.
            row.findAccessibilityNodeInfosByViewId("$CHOOSER:id/info_lable")
                .singleOrNull()?.takeIf { it.valid() && it.parent == row }?.text?.toString() ?: return null
        }
        return Choice(root.windowId, title, labels) to rows.first()
    }

    // Click and text events are delivered even when touch exploration is off.
    // Only observe the event type. Do not read or retain the input.
    internal fun interruptsSelection(eventType: Int) = when (eventType) {
        AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
        AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> true
        else -> false
    }

    suspend fun open(
        svc: AgentAccessibilityService, home: String?, stillCurrent: () -> Boolean,
        notification: (() -> Boolean)? = null,
    ): Result {
        val input = svc.selectionInputVersion
        var clicked = false
        val start = SystemClock.elapsedRealtime()
        fun elapsed() = SystemClock.elapsedRealtime() - start
        fun limitMs() = if (clicked) POST_CLICK_TIMEOUT_MS else TIMEOUT_MS
        // Our own ACTION_CLICK can also emit VIEW_CLICKED. After the single click
        // we only observe the destination. There is no second selection attempt.
        fun allowed() = svc === AgentAccessibilityService.instance && (clicked || svc.selectionInputVersion == input) &&
            svc.isDeviceInteractiveAndUnlocked() && stillCurrent() && elapsed() in 0L..limitMs()
        if (Process.myUid() / 100_000 != 0 || !allowed()) return Result.BLOCKED
        val origin = foreground(svc, requireSingle = true) ?: return Result.DEFERRED
        val packages = listOf(origin.packageName?.toString().orEmpty())
        if (!PatrolRecovery.idleForeground(packages, svc.packageName, home) || !allowed()) return Result.DEFERRED
        var launched = false
        val chat = PatrolRecovery.openFromIdle(
            packages, svc.packageName, home, notification != null,
            openNotification = { notification?.invoke() == true },
            launchHome = { launched = WeChatOcrChatNavigator.launchPrimaryWeChatHome(svc) },
        )
        if (!chat && !launched) return Result.BLOCKED

        var prior: Choice? = null
        var sawWeChat = false
        while (elapsed() < limitMs()) {
            delay(150)
            if (!allowed()) return Result.BLOCKED
            if (WeChatOcrChatNavigator.findSolePrimaryWeChatMeta(svc) != null) {
                if (elapsed() < 750L) {
                    sawWeChat = true
                    continue
                }
                return if (chat) Result.NOTIFICATION else Result.HOME
            }
            val root = foreground(svc, requireSingle = false)
            if (root == null || root.windowId == origin.windowId) {
                if (prior != null && !clicked) return Result.BLOCKED
                continue
            }
            when (root.packageName?.toString()) {
                WECHAT_PACKAGE -> {
                    sawWeChat = true
                    continue
                }
                CHOOSER -> if (clicked || sawWeChat) continue
                else -> return Result.BLOCKED
            }
            val (choice, row) = primaryRow(root) ?: continue
            if (!choice.isPrimaryPair()) return Result.BLOCKED
            if (prior == null) {
                prior = choice
                continue
            }
            val systemApp = runCatching {
                svc.packageManager.getApplicationInfo(CHOOSER, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0
            }.getOrDefault(false)
            if (!maySelect(prior, choice, origin.windowId, elapsed(), systemApp) ||
                foreground(svc, requireSingle = false)?.windowId != choice.window || !allowed() ||
                !row.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ) return Result.BLOCKED
            clicked = true
            AgentRuntime.log("AUTO_DUTY", "patrol_primary_selected")
        }
        return Result.BLOCKED
    }
}
