package com.touchlink.android.wechat

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.WsConnState
import com.touchlink.android.net.RpcDispatcher
import com.touchlink.android.wechat.WeChatOcrChatNavigator.WindowOcrFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** Opt-in local test build. No RPC, broadcast or message text can set its scope or its replies. */
internal object SocialTrial {
    @Volatile private var policy: TrialPolicy? = null
    private val latest = AtomicReference<GroupNotice?>()
    private var nextMoment = 0L
    private var inspected = false
    private var started = false

    private fun load(context: Context): TrialPolicy {
        val o = context.assets.open("social-test.json").bufferedReader().use { JSONObject(it.readText()) }
        return TrialPolicy(o.getString("binding"), o.getString("alias"), o.getString("group"),
            o.getInt("members"), o.getString("author"), o.getString("marker"), o.getLong("after"))
    }

    fun posted(signal: WeChatNotificationSignal) {
        val p = policy ?: return
        if (!p.bound(WeChatIsolationController.getActiveManagedProfile())) return
        val n = p.notice(signal, System.currentTimeMillis()) ?: return
        latest.updateAndGet { old -> if (old != null && old.posted >= n.posted) old else n }
        log(if (n.mention) "new_mention" else "read_only")
    }

    suspend fun visit(
        svc: AgentAccessibilityService, rpc: RpcDispatcher, home: WindowOcrFrame, available: () -> Boolean,
    ): Boolean {
        if (!started) {
            started = true
            policy = runCatching { load(svc) }.getOrNull()
            log(if (policy == null) "disabled" else "configured")
        }
        val p = policy ?: return false
        val profile = WeChatIsolationController.getActiveManagedProfile()
        if (!p.bound(profile) || profile.needsUnreadReconcile || !available()) return false
        val prefs = svc.getSharedPreferences("social-trial-" + p.binding, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val n = latest.get()
        if (n != null && (now - n.posted !in 0..90_000L || n.posted <= prefs.getLong("through", 0L) ||
                (n.fingerprint == prefs.getString("last", "") && n.posted - prefs.getLong("through", 0L) < 90_000L))) {
            latest.compareAndSet(n, null)
            return false
        }
        val group = n != null || !inspected
        val key = "moment-" + (p.author + "\n" + p.marker).trialDigest()
        if (!group && (prefs.contains(key) || now - p.after !in 0..86_400_000L ||
                SystemClock.elapsedRealtime() < nextMoment)) return false
        return rpc.tryLocalTrial {
            fun valid(): Boolean {
                val cur = WeChatIsolationController.getActiveManagedProfile()
                return !AgentRuntime.devicePaused.value && AgentRuntime.remoteActive.value &&
                    AgentRuntime.wsState.value == WsConnState.REGISTERED &&
                    AgentAccessibilityService.instance === svc && available() &&
                    !rpc.isBusy() && p.bound(cur) && !cur.needsUnreadReconcile &&
                    !WeChatIsolationController.engine.hasPendingContactVerification() &&
                    WeChatNotificationListenerService.connected.value && latest.get() === n
            }
            val run = Visit(svc, p, prefs, ::valid)
            try {
                withTimeoutOrNull(32_000) {
                    if (group) {
                        inspected = true
                        run.group(home, n)
                    } else {
                        nextMoment = SystemClock.elapsedRealtime() + if (now - p.after < 3_600_000) 120_000 else 900_000
                        run.moments(home, key)
                    }
                    true
                } ?: log("timeout")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                log("stopped_" + run.stage)
            } finally {
                latest.compareAndSet(n, null)
            }
        }
    }

    private fun log(code: String) = AgentRuntime.log("SOCIAL_TEST", code)

    private class Visit(
        val svc: AgentAccessibilityService, val p: TrialPolicy, val prefs: SharedPreferences, val valid: () -> Boolean,
    ) {
        var stage = "home"
        private val nav = WeChatOcrChatNavigator
        private val engine = WeChatIsolationController.engine

        private fun owned(id: Int): Boolean {
            if (!valid() || nav.findSolePrimaryWeChatMeta(svc)?.first?.windowId != id) return false
            val g = engine.checkScreenshotAllowed()
            val state = engine.snapshotUnreadEvidenceEngineState()
            return g.allowed && g.inAppAccountVerified && g.source == WeChatWindowSource.PRIMARY_VERIFIED &&
                g.observedWechatId == WeChatIsolationController.getActiveManagedProfile().wechatId &&
                !state.inAppAccountSwitched && !state.cloneOrChooserActive
        }

        private suspend fun frame(id: Int? = null): WindowOcrFrame {
            check(valid())
            val f = checkNotNull(nav.captureSilentPrimaryWindowOcr(svc))
            check((id == null || f.windowId == id) && owned(f.windowId))
            return f
        }

        private suspend fun tap(f: WindowOcrFrame, x: Int, y: Int, transition: Boolean = false) {
            check(owned(f.windowId) && SystemClock.elapsedRealtime() - f.readAtElapsed in 0..5_500L)
            if (transition) engine.authorizePrepareWindowTransition(f.windowId)
            try {
                check(svc.dispatchNormTap(x, y, durationMs = 72))
                delay(760)
            } finally {
                if (transition) engine.revokePrepareWindowTransition()
            }
        }

        private suspend fun back(id: Int) {
            check(owned(id) && !svc.inspectImeVisibleForReconcile())
            engine.authorizePrepareWindowTransition(id)
            try {
                svc.performGlobalNamedAction("back")
                delay(700)
            } finally {
                engine.revokePrepareWindowTransition()
            }
        }

        suspend fun group(home: WindowOcrFrame, n: GroupNotice?) {
            stage = "group_row"
            val row = checkNotNull(p.row(home.blocks))
            val second = frame(home.windowId)
            check(nav.classifyScreen(second) is WeChatOcrChatNavigator.PrimaryScreenKind.HomeList)
            val again = checkNotNull(p.row(second.blocks))
            check(abs(row.cy - again.cy) < 5)
            tap(second, again.cx, again.cy, true)
            stage = "group_title"
            val a = frame()
            check(p.isGroup(a.blocks))
            val b = frame(a.windowId)
            check(p.isGroup(b.blocks))
            val incoming = b.blocks.count { it.provenBubbleSide == 1 }
            log("group_read lines=$incoming")
            if (n == null || !n.mention || !p.matches(a.blocks, n) || !p.matches(b.blocks, n)) {
                if (n?.mention == true) log("notice_mismatch")
                back(b.windowId)
                return
            }
            stage = "group_editor"
            check(!svc.inspectImeVisibleForReconcile())
            val input = checkNotNull(svc.withSingleWeChatWindowBitmap(b.windowId, beforeShotCheck = { owned(b.windowId) }) {
                val box = WeChatVerifiedSendOcr.findWhiteInputBox(it) ?: return@withSingleWeChatWindowBitmap null
                (box[0] + box[2]) * 500 / it.width to (box[1] + box[3]) * 500 / it.height
            })
            check(input.first in 200..600 && input.second in 886..972)
            tap(b, input.first, input.second)
            val text = "收到，群聊测试成功"
            editAndSend(b.windowId, text, { p.matches(it.blocks, n) }, {
                System.currentTimeMillis() - n.posted in 0..90_000L &&
                    n.posted > prefs.getLong("through", 0L) &&
                    prefs.edit().putLong("through", n.posted).putString("last", n.fingerprint).commit()
            })
            val end = frame(b.windowId)
            check(p.isGroup(end.blocks))
            log(if (end.blocks.any { it.provenBubbleSide == 2 && it.label == text }) "group_visible" else "group_unknown")
            if (svc.inspectImeVisibleForReconcile() && owned(end.windowId)) {
                svc.performGlobalNamedAction("back")
                delay(620)
            }
            if (p.isGroup(frame(b.windowId).blocks)) back(b.windowId)
        }

        private fun timeline(f: WindowOcrFrame): Boolean = f.activity in setOf(
            "com.tencent.mm.plugin.sns.ui.improve.ImproveSnsTimelineUI", "com.tencent.mm.plugin.sns.ui.SnsTimeLineUI",
        )

        private fun discover(lines: Lines) = lines.count { it.label == "发现" && it.cy in 45..110 &&
            it.cx in 400..600 } == 1 && lines.any { it.label in listOf("扫一扫", "视频号") && it.cy in 168..780 }

        suspend fun moments(home: WindowOcrFrame, key: String) {
            stage = "discover"
            val tab = home.blocks.single { it.label == "发现" && it.cy in 899..992 && it.cx in 540..680 }
            tap(home, tab.cx, tab.cy)
            val menu = frame()
            check(discover(menu.blocks))
            val entry = menu.blocks.single { it.label == "朋友圈" && it.boundsNorm[0] in 95..221 && it.cy in 113..250 }
            stage = "timeline"
            tap(menu, entry.cx, entry.cy, true)
            val a = frame()
            check(timeline(a))
            val stamp = p.moment(a.blocks, System.currentTimeMillis())
            val times = a.blocks.count { it.label.endsWith("前") && it.boundsNorm[0] in 145..218 }
            log("moments_read times=$times match=" + (stamp != null))
            if (stamp != null) {
                stage = "verify_post"
                val b = frame(a.windowId)
                check(timeline(b))
                val stamp2 = checkNotNull(p.moment(b.blocks, System.currentTimeMillis()))
                check(abs(stamp.cy - stamp2.cy) < 5)
                check(dots(b, stamp2.cy))
                stage = "more"
                tap(b, 912, stamp2.cy)
                val c = frame(b.windowId)
                check(timeline(c) && c.blocks.any { it.label == p.marker.compactText() })
                val comment = checkNotNull(p.menu(c.blocks, stamp2.cy))
                stage = "comment"
                tap(c, comment.cx, comment.cy)
                val text = "收到，朋友圈测试成功"
                editAndSend(b.windowId, text, { timeline(it) && p.moment(it.blocks, System.currentTimeMillis()) != null }, {
                    !prefs.contains(key) && prefs.edit().putLong(key, System.currentTimeMillis()).commit()
                })
                val result = frame(b.windowId)
                check(timeline(result))
                log(if (result.blocks.any { it.label.contains(text) && it.label.startsWith(p.alias) })
                    "comment_visible" else "comment_unknown")
            }
            stage = "return"
            if (timeline(frame(a.windowId))) back(a.windowId)
            val main = frame()
            if (discover(main.blocks)) nav.homeUnreadTab(main.blocks)?.let { tap(main, it.cx, it.cy) }
        }

        // Require the two dark dots on the gray menu control, not an arbitrary point on a photo.
        private suspend fun dots(f: WindowOcrFrame, y: Int): Boolean =
            svc.withSingleWeChatWindowBitmap(f.windowId, beforeShotCheck = { owned(f.windowId) }) { bmp ->
                fun dark(x: Int, dy: Int): Boolean {
                    val c = bmp.getPixel(x * bmp.width / 1000, (y + dy) * bmp.height / 1000)
                    return android.graphics.Color.red(c) < 160 && android.graphics.Color.blue(c) > android.graphics.Color.red(c)
                }
                (-6..6).any { dy ->
                    (878..908).any { x ->
                        dark(x, dy) && !dark(x + 12, dy) && (20..37).any { dx -> dark(x + dx, dy) }
                    }
                }
            } == true

        private suspend fun editAndSend(
            id: Int, text: String, target: (WindowOcrFrame) -> Boolean, reserve: () -> Boolean,
        ) {
            stage = "focus"
            check(target(frame(id)) && svc.focusedInputExactlyMatches("") && owned(id))
            val edit = svc.commitTextToFocusedInput(text, requireEmpty = true, stillOwned = { owned(id) })
            stage = "input"
            check(edit.optBoolean("verifiedBySurrounding"))
            var attempted = false
            try {
                stage = "button"
                val a = frame(id)
                check(target(a))
                val first = checkNotNull(p.send(a.blocks, text))
                val b = frame(id)
                check(target(b))
                val button = checkNotNull(p.send(b.blocks, text))
                check(abs(button.cx - first.cx) < 4 && abs(button.cy - first.cy) < 4)
                val green = svc.withSingleWeChatWindowBitmap(id, beforeShotCheck = { owned(id) }) { bmp ->
                    (-52..52 step 4).count { dx ->
                        val pixel = bmp.getPixel((button.cx + dx) * bmp.width / 1000, button.cy * bmp.height / 1000)
                        android.graphics.Color.green(pixel) > 130 &&
                            android.graphics.Color.green(pixel) - android.graphics.Color.red(pixel) > 80
                    } >= 9
                }
                check(green == true && svc.focusedInputExactlyMatches(text) && owned(id))
                stage = "reserve"
                check(reserve())
                stage = "dispatch_unknown"
                attempted = true
                tap(b, button.cx, button.cy)
                log("tap_dispatched")
            } finally {
                if (!attempted && owned(id) && target(frame(id))) {
                    svc.clearFocusedInputAndVerify(text) { owned(id) }
                }
            }
        }
    }
}
