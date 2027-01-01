package com.touchlink.android.wechat

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.touchlink.android.a11y.AgentAccessibilityService
import org.json.JSONObject

/** Passive observation only. Runs on the accessibility thread; never acts on the window. */
internal class OwnerObserver(
    private val available: () -> Boolean,
    private val submit: (JSONObject) -> Unit,
) {
    companion object {
        @Volatile var active: OwnerObserver? = null
    }
    private val handler = Handler(Looper.getMainLooper())
    private var draft: OwnerObservation.Frame? = null
    private var generation = 0L
    private val pending = OwnerHolds()
    fun holds(contact: String) = pending.holds(contact)
    fun acknowledge(contact: String, native: String) = pending.acknowledge(contact, native)

    fun event(svc: AgentAccessibilityService, ev: AccessibilityEvent) {
        when (ev.eventType) {
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                if (ev.packageName?.toString() != WECHAT_PACKAGE) return
                val value = ev.text.singleOrNull()?.toString()
                // WeChat may clear the composer just before delivering the
                // correlated click. Do not invalidate an already-running check.
                if (value.isNullOrEmpty() && ev.addedCount == 0) {
                    val previous = draft ?: return
                    val version = generation
                    if (ev.windowId != previous.window || ev.beforeText?.toString() != previous.draft ||
                        ev.action != 0 || ev.isPassword) {
                        draft = null
                    } else {
                        handler.postDelayed({ if (generation == version) draft = null }, 350L)
                    }
                    return
                }
                draft = null
                val version = ++generation
                if (value == null || ev.isPassword || ev.action != 0 || !available()) return
                val focused = runCatching {
                    val source = ev.source ?: return@runCatching false
                    try {
                        source.isEditable && source.isFocused && !source.isPassword &&
                            source.windowId == ev.windowId && source.packageName?.toString() == WECHAT_PACKAGE
                    } finally {
                        @Suppress("DEPRECATION")
                        source.recycle()
                    }
                }.getOrDefault(false)
                if (!focused) return
                draft = OwnerObservation.edit(runCatching { frame(svc) }.getOrNull(),
                    ev.windowId, value, focused, ev.action) ?: return
                handler.postDelayed({ if (generation == version) draft = null }, 15_000L)
            }
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> {
                generation++
                draft = null
                val next = runCatching { frame(svc) }.getOrNull() ?: return
                if (next.draft.isNotBlank()) draft = next
                val version = generation
                handler.postDelayed({ if (generation == version) draft = null }, 1300L)
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                generation++
                draft = null
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val before = draft ?: return
                draft = null
                val clicked = ev.eventTime
                val label = ev.text.singleOrNull()?.toString() ?: ev.contentDescription?.toString()
                if (ev.packageName?.toString() != WECHAT_PACKAGE || !available() ||
                    !OwnerObservation.sendClick(before, clicked, ev.windowId, label, ev.action)) return
                val version = ++generation
                val attempt = pending.begin(before.session.serverVerificationId)
                fun currentFrame() = if (active === this && generation == version) {
                    runCatching { frame(svc) }.getOrNull()
                } else null
                val scheduled = handler.postDelayed(firstFrame@{
                    val first = currentFrame() ?: return@firstFrame pending.finish(attempt)
                    val second = handler.postDelayed({
                        val report = runCatching {
                            currentFrame()?.let { last ->
                                OwnerObservation.produce(before, clicked, first, last, System.currentTimeMillis())
                            }
                        }.getOrNull()
                        pending.finish(attempt, report?.getString("nativeRef"))
                        if (report != null) submit(report)
                    }, 320L)
                    if (!second) pending.finish(attempt)
                }, 420L)
                if (!scheduled) pending.finish(attempt)
            }
        }
    }

    private fun frame(svc: AgentAccessibilityService): OwnerObservation.Frame? {
        if (!available() || !svc.isDeviceInteractiveAndUnlocked()) return null
        val engine = WeChatIsolationController.engine
        val c = engine.getActiveVerifiedContact() ?: return null
        if (c.role != ContactVerificationRole.CUSTOMER || !c.managedProfileActive ||
            !WeChatIsolationController.isContactSessionValidBeforeSend(c.verificationId) ||
            engine.hasActiveOcrConsentSuspension() || engine.hasActiveContinuityVerification() ||
            WeChatIsolationController.scopedConsentManager.hasAnyPendingPrompt()) return null
        val win = svc.getVisibleAppWindowMetas().singleOrNull() ?: return null
        if (win.pkg != WECHAT_PACKAGE || !win.isFocused || win.isDialog || win.osWindowUserMatchPrimary != true ||
            win.windowId != c.windowId || WeChatInAppAccountDetector.hasCloneTitleMarker(win.windowTitle)) return null
        val root = svc.rootInActiveWindow ?: return null
        val (width, height) = svc.getScreenSize()
        val title = c.chatWindowTitle.ifBlank { c.displayTitle }
        val editors = mutableListOf<String>()
        val rows = mutableListOf<Pair<Int,String>>()
        var headers = 0
        var count = 0
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            try {
                check(++count <= 320 && depth < 32 && n.windowId == win.windowId && n.packageName?.toString() == WECHAT_PACKAGE)
                if (!n.isVisibleToUser) return
                val r = Rect().also(n::getBoundsInScreen)
                val text = n.text?.toString().orEmpty()
                when {
                    n.isEditable && !n.isPassword && r.centerY() > height / 2 -> editors.add(text)
                    text == title && title.isNotBlank() && r.centerY() < height / 6 -> headers++
                    n.className?.toString() == "android.widget.TextView" && text.isNotBlank() &&
                        r.centerY() in height / 6..height * 9 / 10 && r.right in width * 65 / 100..width * 93 / 100 &&
                        r.centerX() > width / 2 && !n.isClickable -> rows.add(r.top to text)
                }
                for (i in 0 until n.childCount) walk(checkNotNull(n.getChild(i)), depth + 1)
            } finally {
                @Suppress("DEPRECATION")
                n.recycle()
            }
        }
        walk(root, 0)
        if (headers != 1 || editors.size != 1 || !available() || engine.getActiveVerifiedContact() != c) return null
        return OwnerObservation.Frame(c, win.windowId, editors.single(), rows.sortedBy { it.first }.map { it.second },
            SystemClock.uptimeMillis())
    }
}
