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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

internal suspend fun cleanupTrialDraft(
    inserted: Boolean, attempted: Boolean, clearOwnedText: suspend () -> Boolean,
): Boolean? {
    if (!inserted || attempted) return null
    return withContext(NonCancellable) { withTimeoutOrNull(8_000) { clearOwnedText() } ?: false }
}

/** Opt-in local test build. No RPC, broadcast or message text can set its scope or its replies. */
internal object SocialTrial {
    @Volatile private var policy: TrialPolicy? = null
    private val latest = AtomicReference<GroupNotice?>()
    private var nextMoment = 0L
    private var lastDetailWindow = -1
    private var inspected = false
    private var started = false

    private fun load(context: Context): TrialPolicy {
        val o = context.assets.open("social-test.json").bufferedReader().use { JSONObject(it.readText()) }
        return TrialPolicy(o.getString("binding"), o.getString("alias"), o.getString("group"),
            o.getInt("members"), o.getString("author"), o.getString("marker"), o.getLong("after"),
            o.optLong("detailAt"), o.optString("detailSignature"), o.optString("detailRaster"),
            o.optString("emptyEditorRaster"),
            o.optString("filledEditorRasters").split(',').filter { it.isNotEmpty() }.toSet())
    }

    fun isDetail(activity: String) = activity == "com.tencent.mm.plugin.sns.ui.SnsCommentDetailUI"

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
        val detail = isDetail(home.activity)
        if (!detail) lastDetailWindow = -1
        val needsPinDetailAt = p.detailSignature.isNotEmpty() || p.detailRaster.isNotEmpty()
        if (detail && (n != null || (needsPinDetailAt && p.detailAt == 0L) || lastDetailWindow == home.windowId)) return false
        val group = !detail && (n != null || !inspected)
        val key = "moment-" + (p.author + "\n" + p.marker).trialDigest()
        if (!group && (prefs.contains(key) || now - p.after !in 0..86_400_000L ||
                (!detail && (p.detailAt != 0L || SystemClock.elapsedRealtime() < nextMoment)))) return false
        val detailMatches = if (needsPinDetailAt) p.detailCandidate(home.blocks, now) else p.semanticDetailCandidate(home.blocks, now)
        if (detail && !detailMatches) {
            log("detail_not_matched labels=" + home.blocks.count { it.cy in 115..217 })
            return false
        }
        return rpc.tryLocalTrial {
            fun ownership(): Boolean {
                val cur = WeChatIsolationController.getActiveManagedProfile()
                return !AgentRuntime.devicePaused.value && AgentRuntime.remoteActive.value &&
                    AgentRuntime.wsState.value == WsConnState.REGISTERED &&
                    AgentAccessibilityService.instance === svc && available() &&
                    !rpc.isBusy() && p.bound(cur) && !cur.needsUnreadReconcile &&
                    !WeChatIsolationController.engine.hasPendingContactVerification() &&
                    WeChatNotificationListenerService.connected.value
            }
            val run = Visit(svc, p, prefs, ::ownership) { latest.get() === n }
            try {
                withTimeoutOrNull(32_000) {
                    if (detail) {
                        lastDetailWindow = home.windowId
                        run.detail(home, key)
                    } else if (group) {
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
        val svc: AgentAccessibilityService, val p: TrialPolicy, val prefs: SharedPreferences,
        val ownership: () -> Boolean, val fresh: () -> Boolean,
    ) {
        var stage = "home"
        private val nav = WeChatOcrChatNavigator
        private val engine = WeChatIsolationController.engine

        private fun owned(id: Int, cleanup: Boolean = false): Boolean {
            if (!ownership() || (!cleanup && !fresh()) || nav.findSolePrimaryWeChatMeta(svc)?.first?.windowId != id) return false
            val g = engine.checkScreenshotAllowed()
            val state = engine.snapshotUnreadEvidenceEngineState()
            return g.allowed && g.inAppAccountVerified && g.source == WeChatWindowSource.PRIMARY_VERIFIED &&
                g.observedWechatId == WeChatIsolationController.getActiveManagedProfile().wechatId &&
                !state.inAppAccountSwitched && !state.cloneOrChooserActive
        }

        private suspend fun frame(id: Int? = null, cleanup: Boolean = false): WindowOcrFrame {
            check(ownership() && (cleanup || fresh()))
            val f = nav.captureSilentPrimaryWindowOcr(svc)
            if (f == null || (id != null && id != f.windowId) || !owned(f.windowId, cleanup)) {
                log("capture_" + when {
                    f == null -> "missing"
                    id != null && f.windowId != id -> "changed"
                    else -> "lost"
                })
                error("window not stable")
            }
            return f
        }

        // Require an exact full title including member count. Some full screen
        // OCR passes merge the title with the unread badge. Re-read the center
        // strip of the same verified window independently at two resolutions.
        private suspend fun groupFrame(id: Int? = null, cleanup: Boolean = false): WindowOcrFrame {
            val f = frame(id, cleanup)
            if (p.isGroup(f.blocks)) return f
            val header = svc.withSingleWeChatWindowBitmap(f.windowId,
                beforeShotCheck = { owned(f.windowId, cleanup) }) { bitmap ->
                for (scale in 1..2) {
                    val lines = WeChatVerifiedSendOcr.recognizeRegion(bitmap, bitmap.width / 5,
                        bitmap.height * 45 / 1000, bitmap.width * 4 / 5, bitmap.height * 109 / 1000, scale)
                    if (p.isGroup(lines)) return@withSingleWeChatWindowBitmap lines
                }
                emptyList()
            }.orEmpty()
            if (header.isEmpty()) {
                val center = f.blocks.filter { it.cy in 45..106 && it.cx in 250..750 }
                log("title_missing count=" + center.size + " width=" + center.sumOf { it.label.length })
                return f
            }
            check(owned(f.windowId, cleanup))
            return f.copy(blocks = f.blocks.filterNot { it.cy in 45..106 && it.cx in 250..750 } + header)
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
            val a = groupFrame()
            check(p.isGroup(a.blocks))
            val b = groupFrame(a.windowId)
            check(p.isGroup(b.blocks))
            val incoming = b.blocks.count { it.provenBubbleSide == 1 }
            val authors = b.blocks.count { it.label == p.author.compactText() && it.boundsNorm[0] in 125..225 }
            log("group_read lines=$incoming labels=$authors")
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
            editAndSend(b.windowId, text, true, { f, _ -> p.matches(f.blocks, n) }, {
                System.currentTimeMillis() - n.posted in 0..90_000L &&
                    n.posted > prefs.getLong("through", 0L) &&
                    prefs.edit().putLong("through", n.posted).putString("last", n.fingerprint).commit()
            })
            val end = groupFrame(b.windowId)
            check(p.isGroup(end.blocks))
            val rightBlocks = end.blocks.filter { it.provenBubbleSide == 2 }
            val rightGroups = WeChatVerifiedSendOcr.clusterRightBubbleGroups(rightBlocks)
            val groupVisible = rightBlocks.any { VerifiedSendOcrPolicy.rightBubbleMatchesText(it.label, text) } ||
                rightGroups.any { VerifiedSendOcrPolicy.rightBubbleMatchesText(it.text, text) }
            log(if (groupVisible) "group_visible" else "group_unknown")
            if (svc.inspectImeVisibleForReconcile() && owned(end.windowId)) {
                svc.performGlobalNamedAction("back")
                delay(620)
            }
            if (p.isGroup(groupFrame(b.windowId).blocks)) back(b.windowId)
        }

        private fun pinMatches(f: WindowOcrFrame, bmp: android.graphics.Bitmap): Boolean {
            if (p.detailSignature.isEmpty() && p.detailRaster.isEmpty()) {
                return p.semanticDetailCandidate(f.blocks, System.currentTimeMillis())
            }
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            for (y in 117 until 215 step 2) for (x in 20 until 850 step 2) {
                val v = bmp.getPixel(x * bmp.width / 1000, y * bmp.height / 1000)
                val rgb = android.graphics.Color.red(v) + android.graphics.Color.green(v) + android.graphics.Color.blue(v)
                digest.update((if (rgb < 550) 1 else 0).toByte())
            }
            if (digest.digest().joinToString("") { "%02x".format(it) } != p.detailSignature) {
                log("detail_signature_mismatch")
                return false
            }
            val raster = if (p.detailRaster.isNotEmpty()) {
                val top = bmp.height * 55 / 1000
                val rows = bmp.height * 410 / 1000 - top
                val pixels = IntArray(rows * bmp.width)
                bmp.getPixels(pixels, 0, bmp.width, 0, top, bmp.width, rows)
                p.rasterDigest(bmp.width, bmp.height, pixels)
            } else null
            return p.pinnedDetail(f.blocks, System.currentTimeMillis(), raster).also {
                if (!it) log("detail_raster_mismatch")
            }
        }

        private fun filledPoint(bmp: android.graphics.Bitmap, text: String): Pair<Int, Int>? {
            val top = bmp.height * 556 / 1000
            val rows = bmp.height * 608 / 1000 - top
            val pixels = IntArray(rows * bmp.width)
            bmp.getPixels(pixels, 0, bmp.width, 0, top, bmp.width, rows)
            return p.filledButton(bmp.width, bmp.height, pixels, text)
        }

        private suspend fun pinned(f: WindowOcrFrame, cleanup: Boolean = false): Boolean {
            if (!isDetail(f.activity)) return false
            if (p.detailSignature.isEmpty() && p.detailRaster.isEmpty()) {
                return p.semanticDetailCandidate(f.blocks, System.currentTimeMillis()) &&
                    owned(f.windowId, cleanup) && isDetail(svc.getObservedWeChatActivityForWindow(f.windowId))
            }
            if (!p.detailCandidate(f.blocks, System.currentTimeMillis())) return false
            val matches = svc.withSingleWeChatWindowBitmap(f.windowId,
                beforeShotCheck = { owned(f.windowId, cleanup) }) { bmp ->
                pinMatches(f, bmp)
            }
            return matches == true && owned(f.windowId, cleanup) && isDetail(svc.getObservedWeChatActivityForWindow(f.windowId))
        }

        private suspend fun emptyEditor(f: WindowOcrFrame): Pair<Int, Int> {
            if (p.emptyEditorRaster.isEmpty()) {
                val box = checkNotNull(f.blocks.singleOrNull {
                    it.label.trimEnd('：', ':') == "发表评论" && it.boundsNorm[0] in 40..120 && it.cy in 895..975
                })
                check(f.blocks.count { it.label == "发送" && it.cx in 810..960 && abs(it.cy - box.cy) < 16 } == 1)
                val greenAbsent = svc.withSingleWeChatWindowBitmap(f.windowId, beforeShotCheck = { owned(f.windowId) }) { bmp ->
                    WeChatVerifiedSendOcr.findGreenButtonRect(
                        bmp, bmp.width * 72 / 100, bmp.height * 88 / 100, bmp.width * 99 / 100, bmp.height * 98 / 100,
                    ) == null
                }
                check(greenAbsent == true)
                return box.cx to box.cy
            }
            val verified = svc.withSingleWeChatWindowBitmap(f.windowId, beforeShotCheck = { owned(f.windowId) }) { bmp ->
                val top = bmp.height * 900 / 1000
                val rows = bmp.height * 977 / 1000 - top
                val pixels = IntArray(rows * bmp.width)
                bmp.getPixels(pixels, 0, bmp.width, 0, top, bmp.width, rows)
                p.verifiedEmptyEditor(p.rasterDigest(bmp.width, bmp.height, pixels, editor = true))
            }
            check(verified == true && !svc.inspectImeVisibleForReconcile() &&
                isDetail(svc.getObservedWeChatActivityForWindow(f.windowId)))
            // Only focus the body of this exact locally pinned empty editor. This
            // point is never used for a send. The IME must independently report empty.
            return 274 to 948
        }

        suspend fun detail(first: WindowOcrFrame, key: String) {
            stage = "detail_proof"
            val id = first.windowId
            check(!prefs.contains(key) && !svc.inspectImeVisibleForReconcile() && pinned(first))
            val a = frame(id)
            check(pinned(a))
            stage = "detail_editor"
            val point = emptyEditor(a)
            log("detail_verified")
            tap(a, point.first, point.second)
            val text = "收到，朋友圈测试成功"
            editAndSend(id, text, false, ::pinned, {
                !prefs.contains(key) && prefs.edit().putLong(key, System.currentTimeMillis()).commit()
            })
            stage = "comment_readback"
            val result = frame(id)
            val visible = isDetail(result.activity) && p.detailCommentVisible(
                result.blocks, text, prefs.getLong(key, 0L), System.currentTimeMillis(),
            )
            log(if (visible) "comment_visible" else "comment_unknown")
        }

        private fun timeline(f: WindowOcrFrame): Boolean = f.activity in setOf(
            "com.tencent.mm.plugin.sns.ui.improve.ImproveSnsTimelineUI", "com.tencent.mm.plugin.sns.ui.SnsTimeLineUI",
        )

        private fun discover(lines: Lines) = lines.count { it.label == "发现" && it.cy in 45..110 &&
            it.cx in 400..600 } == 1 && lines.any { it.label in listOf("扫一扫", "视频号", "小程序", "看一看", "直播") && it.cy in 168..825 }

        private suspend fun timelineEntry(menu: WindowOcrFrame): OcrLineBlock {
            p.entry(menu.blocks)?.let { return it }
            // Icon and notification artwork can merge into the label. Restrict the
            // extra OCR to the first label, between the icon and preview thumbnail.
            val id = menu.windowId
            val hit = svc.withSingleWeChatWindowBitmap(id, beforeShotCheck = { owned(id) }) { bmp ->
                for (scale in 2 downTo 1) {
                    val crop = WeChatVerifiedSendOcr.recognizeRegion(bmp, bmp.width * 111 / 1000,
                        bmp.height * 105 / 1000, bmp.width * 38 / 100, bmp.height * 181 / 1000, scale)
                    p.entry(crop)?.let { return@withSingleWeChatWindowBitmap it }
                }
                null
            }
            log(if (hit != null) "entry_crop_verified" else "entry_crop_missing")
            check(owned(id))
            return checkNotNull(hit)
        }

        suspend fun moments(home: WindowOcrFrame, key: String) {
            stage = "discover"
            val tab = home.blocks.single { it.label == "发现" && it.cy in 899..992 && it.cx in 540..680 }
            tap(home, tab.cx, tab.cy)
            val menu = frame()
            stage = "discover_header"
            if (!discover(menu.blocks)) log("discover_labels tab=" +
                menu.blocks.count { it.label == "发现" } + " tools=" +
                menu.blocks.count { it.label in listOf("扫一扫","视频号","小程序","看一看","直播") })
            check(discover(menu.blocks))
            stage = "discover_entry"
            val entry = timelineEntry(menu)
            stage = "timeline"
            tap(menu, entry.cx, entry.cy, true)
            var curFrame = frame()
            stage = "timeline_activity"
            check(timeline(curFrame))
            var stamp = p.moment(curFrame.blocks, System.currentTimeMillis())
            var swipes = 0
            while (stamp == null && swipes < 3) {
                if (!owned(curFrame.windowId)) break
                check(svc.dispatchNormSwipe(500, 760, 500, 320, durationMs = 420))
                delay(650)
                curFrame = frame(curFrame.windowId)
                check(timeline(curFrame))
                stamp = p.moment(curFrame.blocks, System.currentTimeMillis())
                swipes++
            }
            val a = curFrame
            val times = a.blocks.count { it.label.endsWith("前") && it.boundsNorm[0] in 145..218 }
            log("moments_read times=$times swipes=$swipes match=" + (stamp != null))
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
                editAndSend(b.windowId, text, false, { f, _ -> timeline(f) && p.moment(f.blocks, System.currentTimeMillis()) != null }, {
                    !prefs.contains(key) && prefs.edit().putLong(key, System.currentTimeMillis()).commit()
                })
                val result = frame(b.windowId)
                check(timeline(result))
                val resultStampY = p.moment(result.blocks, System.currentTimeMillis())?.cy ?: stamp2.cy
                val visible = p.timelineCommentVisible(result.blocks, resultStampY, text)
                log(if (visible) "comment_visible" else "comment_unknown")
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
            id: Int, text: String, group: Boolean, target: suspend (WindowOcrFrame, Boolean) -> Boolean, reserve: () -> Boolean,
        ) {
            suspend fun editorFrame() = if (group) groupFrame(id) else frame(id)
            stage = "focus"
            check(target(editorFrame(), false))
            stage = "empty_input"
            check(svc.focusedInputExactlyMatches("") && owned(id))
            var attempted = false
            var inserted = false
            try {
                stage = "input"
                val parent = currentCoroutineContext()
                parent.ensureActive()
                // Record whether we wrote to the editor even when a timeout lands during IME readback.
                withContext(NonCancellable) {
                    val edit = svc.commitTextToFocusedInput(text, requireEmpty = true, stillOwned = {
                        parent[kotlinx.coroutines.Job]?.isActive == true && owned(id)
                    })
                    inserted = edit.optBoolean("commitInvoked")
                    check(edit.optBoolean("verifiedBySurrounding"))
                }
                parent.ensureActive()
                stage = "button"
                val a = editorFrame()
                check(target(a, false))
                suspend fun buttonFor(f: WindowOcrFrame): Pair<Int, Int>? {
                    if (!isDetail(f.activity)) {
                        return p.send(f.blocks, text)?.let { it.cx to it.cy }
                    }
                    if (!svc.focusedInputExactlyMatches(text)) return null
                    if (p.filledEditorRasters.isNotEmpty()) {
                        return svc.withSingleWeChatWindowBitmap(id, beforeShotCheck = { owned(id) }) { bmp ->
                            if (pinMatches(f, bmp)) filledPoint(bmp, text) else null
                        }
                    }
                    p.send(f.blocks, text)?.let { return it.cx to it.cy }
                    return svc.withSingleWeChatWindowBitmap(id, beforeShotCheck = { owned(id) }) { bmp ->
                        if (!pinMatches(f, bmp)) return@withSingleWeChatWindowBitmap null
                        val rect = WeChatVerifiedSendOcr.findGreenButtonRect(
                            bmp, bmp.width * 72 / 100, bmp.height * 40 / 100, bmp.width * 99 / 100, bmp.height * 98 / 100,
                        ) ?: return@withSingleWeChatWindowBitmap null
                        val pad = 8
                        val crop = WeChatVerifiedSendOcr.recognizeRegion(
                            bmp,
                            (rect[0] - pad).coerceAtLeast(0),
                            (rect[1] - pad).coerceAtLeast(0),
                            (rect[2] + pad).coerceAtMost(bmp.width),
                            (rect[3] + pad).coerceAtMost(bmp.height),
                            2,
                        )
                        if (crop.singleOrNull { it.label == "发送" } == null) return@withSingleWeChatWindowBitmap null
                        ((rect[0] + rect[2]) * 500 / bmp.width) to ((rect[1] + rect[3]) * 500 / bmp.height)
                    }
                }
                stage = "button_label"
                val first = checkNotNull(buttonFor(a))
                val b = editorFrame()
                check(target(b, false))
                val (cx, cy) = checkNotNull(buttonFor(b))
                stage = "button_color"
                check(abs(cx - first.first) < 4 && abs(cy - first.second) < 4)
                val green = svc.withSingleWeChatWindowBitmap(id, beforeShotCheck = { owned(id) }) { bmp ->
                    // Prove target, exact filled editor and button on this same last frame.
                    if (isDetail(b.activity) && (!pinMatches(b, bmp) ||
                        (p.filledEditorRasters.isNotEmpty() && filledPoint(bmp, text) != (cx to cy)))) {
                        return@withSingleWeChatWindowBitmap false
                    }
                    (-52..52 step 4).count { dx ->
                        val pixel = bmp.getPixel((cx + dx) * bmp.width / 1000, cy * bmp.height / 1000)
                        android.graphics.Color.green(pixel) > 130 &&
                            android.graphics.Color.green(pixel) - android.graphics.Color.red(pixel) > 80
                    } >= 9
                }
                check(green == true && svc.focusedInputExactlyMatches(text) && owned(id))
                if (isDetail(b.activity)) check(isDetail(svc.getObservedWeChatActivityForWindow(id)))
                stage = "reserve"
                parent.ensureActive()
                check(SystemClock.elapsedRealtime() - b.readAtElapsed in 0..5_500L && reserve())
                parent.ensureActive()
                check(owned(id) && svc.focusedInputExactlyMatches(text) && owned(id))
                stage = "dispatch_unknown"
                attempted = true
                check(svc.dispatchNormTap(cx, cy, durationMs = 72))
                log("tap_dispatched")
                delay(760)
            } finally {
                // A newer notification invalidates dispatch, not the editor we
                // already wrote. Only clear our exact text on the same verified target.
                cleanupTrialDraft(inserted, attempted) {
                    if (!owned(id, cleanup = true)) return@cleanupTrialDraft false
                    val stillTarget = if (group) p.isGroup(groupFrame(id, cleanup = true).blocks)
                        else target(frame(id, cleanup = true), true)
                    stillTarget && svc.clearFocusedInputAndVerify(text) { owned(id, cleanup = true) }
                }?.let { log(if (it) "draft_removed" else "draft_unverified") }
            }
        }
    }
}
