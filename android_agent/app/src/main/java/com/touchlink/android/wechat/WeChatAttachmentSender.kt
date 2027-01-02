package com.touchlink.android.wechat

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.overlay.CaptureOverlayGate
import kotlinx.coroutines.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject
import kotlin.math.abs

/** Calls are serialized by RpcDispatcher. No chooser, cross-profile, clipboard or fixed-position sends. */
internal object WeChatAttachmentSender {
    private class State(val store: AttachmentStore, val owner: VerifiedContactSession, val notifications: Long, val dispatch: JSONObject?) {
        var touched = SystemClock.elapsedRealtime()
        var ticket = ""
        var clicked = false
        var window = -1
        var selected = ""
        var previous = 0
    }

    @Volatile private var active: State? = null
    fun busy(): Boolean = active?.let { SystemClock.elapsedRealtime() - it.touched < 90_000L } == true
    private val epoch = AtomicLong()
    fun interrupt() { epoch.incrementAndGet() }

    suspend fun handle(svc: AgentAccessibilityService, gate: CaptureOverlayGate?, p: JSONObject): JSONObject {
        val id = p.optString("transfer")
        val phase = p.optString("phase")
        val out = JSONObject().put("transfer", id)
        fun reject(code: String) = out.put("ok", false).put("error_code", code)
        if (!AttachmentPolicy.token.matches(id)) return reject("INVALID_TRANSFER")
        val tx = active
        if (tx != null && SystemClock.elapsedRealtime() - tx.touched > 90_000) {
            active = null
            WeChatIsolationController.engine.finishAttachmentPicker()
            tx.store.cleanup(tx.clicked)
        }
        if (active != null && active?.store?.id != id) return reject("ATTACHMENT_BUSY")
        if (phase == "abort") {
            WeChatIsolationController.engine.finishAttachmentPicker()
            active?.let { it.store.cleanup(it.clicked) }
            active = null
            return out.put("ok", true)
        }

        var preserve = false
        try {
            val engine = WeChatIsolationController.engine
            val live = (if (active == null) engine.getActiveVerifiedContact() else engine.attachmentContact())
                ?: return reject("STABLE_CONTACT_UNVERIFIED")
            if (live.role != ContactVerificationRole.CUSTOMER || live.cloneSlot != "primary" ||
                live.stableContactId != p.optString("expected_stable_contact_id") ||
                live.bindingVersion != p.optInt("expected_binding_version", -1) ||
                live.subscriptionId.isBlank() || live.subscriptionId != p.optString("expected_subscription_id") ||
                live.serverVerificationId.isBlank() || AgentRuntime.devicePaused.value
            ) return reject("ATTACHMENT_TARGET_UNVERIFIED")
            val job = active ?: run {
                if (phase != "chunk" || p.optInt("offset", -1) != 0) return reject("TRANSFER_MISSING")
                State(AttachmentStore(svc.applicationContext, id, p.getJSONObject("meta")), live, epoch.get(), p.optJSONObject("dispatch")).also { active = it }
            }
            if (job.dispatch?.toString() != p.optJSONObject("dispatch")?.toString()) return reject("TRANSFER_MISMATCH")
            if (phase == "commit" && SystemClock.elapsedRealtime() - job.touched > 8_000) return reject("TICKET_EXPIRED")
            job.touched = SystemClock.elapsedRealtime()
            val picker = Picker(svc, gate, job)
            if (!picker.valid()) return reject("ATTACHMENT_CONTEXT_CHANGED")
            val store = job.store
            when (phase) {
                "chunk" -> {
                    check(job.ticket.isEmpty())
                    val offset = withContext(Dispatchers.IO) { store.append(p) }
                    preserve = true
                    return out.put("ok", true).put("offset", offset)
                }
                "prepare" -> {
                    check(job.ticket.isEmpty())
                    if (store.kind != "file" && android.os.Build.VERSION.SDK_INT < 34)
                        return reject("MEDIA_PREVIEW_UNSUPPORTED")
                    if (!picker.readableChat()) return reject("ATTACHMENT_PICKER_UNAVAILABLE")
                    withContext(Dispatchers.IO) { store.publish() }
                    picker.select()
                    job.ticket = UUID.randomUUID().toString().replace("-", "")
                    job.touched = SystemClock.elapsedRealtime()
                    preserve = true
                    return out.put("ok", true).put("sha256", store.hash).put("ticket", job.ticket)
                }
                "commit" -> {
                    check(job.ticket.isNotEmpty() && job.ticket == p.getString("ticket"))
                    job.ticket = ""
                    picker.commit()
                    val confirmed = withTimeoutOrNull(45_000L) { picker.verify() } == true
                    if (confirmed) {
                        if (store.kind == "file") WeChatOcrChatNavigator.recordRecentSelfReply(live.stableContactId, store.display)
                    }
                    return out.put("ok", true).put("sha256", store.hash).put("tap_send_ok", true)
                        .put("binding_version", live.bindingVersion).put("stable_contact_id", live.stableContactId)
                        .put("new_outgoing_card", confirmed)
                        .put("post_send_ui_verdict", if (confirmed) "ui_displayed" else "unknown")
                }
                else -> return reject("INVALID_PHASE")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (phase == "commit" && active?.clicked == false) out.put("not_clicked", true)
            return reject(if (active?.clicked == true) "SEND_RESULT_UNKNOWN" else "ATTACHMENT_SELECTION_UNVERIFIED")
        } finally {
            if (!preserve) {
                val old = active
                active = null
                WeChatIsolationController.engine.finishAttachmentPicker()
                old?.store?.cleanup(old.clicked)
            }
        }
    }

    private class Picker(val svc: AgentAccessibilityService, val gate: CaptureOverlayGate?, val job: State) {
        val store = job.store
        val owner = job.owner
        val engine = WeChatIsolationController.engine
        val screen get() = svc.getScreenSize()
        fun valid(): Boolean = verifiedWindow() != null

        private fun verifiedWindow(): Int? {
            val m = svc.getVisibleAppWindowMetas().singleOrNull() ?: return null
            val picker = engine.isAttachmentPicker(owner, m.windowId)
            val live = engine.attachmentContact()
            if (AgentRuntime.devicePaused.value || !svc.isDeviceInteractiveAndUnlocked() ||
                !AttachmentPolicy.trustedWindow(m, owner.windowId, picker) || epoch.get() != job.notifications ||
                live?.windowId != m.windowId || !AttachmentPolicy.sameTarget(owner, live, picker)) return null
            val guard = engine.checkScreenshotAllowed()
            if (!guard.allowed || guard.source != WeChatWindowSource.PRIMARY_VERIFIED ||
                !engine.allowAttachmentTap(owner)) return null
            return m.windowId
        }

        private val AccessibilityNodeInfo.box get() = Rect().also { getBoundsInScreen(it) }
        private val AccessibilityNodeInfo.label get() =
            (text?.toString()?.takeIf { it.isNotBlank() } ?: contentDescription?.toString().orEmpty()).trim()

        private fun nodes(): List<AccessibilityNodeInfo> {
            check(valid())
            val root = requireNotNull(svc.rootInActiveWindow)
            check(root.windowId == verifiedWindow() && root.packageName == WECHAT_PACKAGE)
            val rows = mutableListOf<AccessibilityNodeInfo>()
            var count = 0
            fun visit(node: AccessibilityNodeInfo, depth: Int) {
                check(depth < 48 && ++count < 1200)
                if (node.isVisibleToUser && node.isEnabled && !node.box.isEmpty) rows += node
                for (i in 0 until node.childCount) node.getChild(i)?.let { visit(it, depth + 1) }
            }
            visit(root, 0)
            check(rows.isNotEmpty())
            return rows
        }

        private fun titleMatchesHeader(nodeLabel: String, expected: String): Boolean {
            val clean = nodeLabel.trim()
            return clean == expected || WeChatInAppAccountDetector.titlesMatch(clean, expected)
        }

        private fun hasVoiceComposerToggle(rows: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? =
            rows.firstOrNull {
                it.box.centerY() > screen.second * 3 / 4 &&
                    it.label in setOf("切换到键盘", "按住 说话", "按住说话")
            }

        private fun chat(rows: List<AccessibilityNodeInfo>): Boolean {
            val title = owner.chatWindowTitle.ifBlank { owner.displayTitle }
            return title.isNotBlank() &&
                rows.count { it.box.centerY() < screen.second / 6 && titleMatchesHeader(it.label, title) } == 1 &&
                rows.count { it.isEditable && (it.text.isNullOrBlank() || it.isShowingHintText) } == 1
        }

        private fun chatReadyOrVoiceClean(rows: List<AccessibilityNodeInfo>): Boolean {
            if (chat(rows)) return true
            val title = owner.chatWindowTitle.ifBlank { owner.displayTitle }
            if (title.isBlank() || rows.count { it.box.centerY() < screen.second / 6 && titleMatchesHeader(it.label, title) } != 1) {
                return false
            }
            if (rows.any { it.isEditable }) return false
            val hasPlus = rows.any {
                it.box.centerY() > screen.second * 2 / 3 &&
                    it.label in setOf("更多功能按钮，已折叠", "更多功能按钮,已折叠", "更多功能", "更多功能按钮", "加号")
            }
            return hasPlus && hasVoiceComposerToggle(rows) != null
        }

        private suspend fun waitSingleNode(
            timeoutMs: Long = 3_500L,
            predicate: (AccessibilityNodeInfo) -> Boolean,
        ): AccessibilityNodeInfo {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            var lastErr: Throwable? = null
            while (true) {
                val res = runCatching {
                    val hits = nodes().filter(predicate)
                    check(hits.size <= 1)
                    hits.single()
                }
                if (res.isSuccess) return res.getOrThrow()
                lastErr = res.exceptionOrNull()
                if (SystemClock.elapsedRealtime() >= deadline || !valid()) {
                    throw (lastErr ?: IllegalStateException("node not found"))
                }
                delay(250)
            }
        }

        private suspend fun waitForRows(
            timeoutMs: Long = 3_500L,
            condition: (List<AccessibilityNodeInfo>) -> Boolean,
        ): List<AccessibilityNodeInfo> {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (true) {
                val rows = runCatching { nodes() }.getOrNull()
                if (rows != null && condition(rows)) return rows
                if (SystemClock.elapsedRealtime() >= deadline || !valid()) {
                    return nodes().also { check(condition(it)) }
                }
                delay(250)
            }
        }

        private suspend fun click(n: AccessibilityNodeInfo, commit: Boolean = false) {
            val r = n.box
            val text = n.label
            check(n.refresh() && n.isVisibleToUser && n.isEnabled && n.label == text && r == n.box)
            var target = n
            repeat(2) { if (!target.isClickable) target = requireNotNull(target.parent) }
            check(target.isClickable && target.windowId == n.windowId && target.windowId == verifiedWindow() &&
                target.packageName == WECHAT_PACKAGE && target.isEnabled && target.isVisibleToUser)
            if (commit) check(target.box.width() < screen.first / 2 && target.box.height() < screen.second / 6)
            check(target.windowId == verifiedWindow())
            if (commit) {
                check(job.window == target.windowId && engine.isAttachmentPicker(owner, target.windowId))
                job.dispatch?.let {
                    check(System.currentTimeMillis() < it.optLong("expiresMs") &&
                        engine.attachmentContact()?.serverVerificationId == it.optString("contact"))
                }
                job.clicked = true
            }
            check(target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            delay(550)
        }

        private suspend fun choose(vararg titles: String) {
            click(waitSingleNode { it.label in titles })
        }

        private suspend fun matches(rect: Rect): Boolean {
            if (rect.width() <= 0 || rect.height() <= 0 || abs(rect.width().toFloat() / rect.height() - store.ratio) > .08f) return false
            val window = verifiedWindow() ?: return false
            return svc.withSingleWeChatWindowBitmap(window, gate, { verifiedWindow() == window }) { b: Bitmap ->
                b.width == screen.first && b.height == screen.second &&
                    AttachmentPolicy.matches(store.samples, AttachmentStore.sample(b, rect))
            } == true
        }

        private suspend fun preview() {
            val (w, h) = screen
            val width = minOf(w, (h * store.ratio).toInt())
            val height = minOf(h, (w / store.ratio).toInt())
            val left = (w - width) / 2
            val top = (h - height) / 2
            check(matches(Rect(left, top, left + width, top + height)))
        }

        private fun selected(rows: List<AccessibilityNodeInfo>): AccessibilityNodeInfo {
            if (store.kind == "file") {
                check(rows.count { it.label == store.display } == 1 && rows.any { it.label == store.folder })
            } else if (store.kind == "image") {
                val original = rows.single { it.label == "原图" }
                check(original.isCheckable && original.isChecked == store.original)
            }
            // An uncounted send button could be a text composer or a multi-selection.
            return rows.single {
                it.label.replace(" ", "") in setOf("发送(1)", "发送（1）") &&
                    it.box.centerX() > screen.first * 2 / 3
            }
        }

        fun readableChat(): Boolean = runCatching { chatReadyOrVoiceClean(nodes()) }.getOrDefault(false)

        suspend fun select() {
            var start = nodes()
            check(start.first().windowId == owner.windowId)
            check(chatReadyOrVoiceClean(start))
            if (!chat(start)) {
                val kbdBtn = start.firstOrNull {
                    it.box.centerY() > screen.second * 3 / 4 && it.label == "切换到键盘"
                } ?: start.first {
                    it.box.centerY() > screen.second * 3 / 4 && it.label in setOf("按住 说话", "按住说话")
                }
                click(kbdBtn)
                start = waitForRows(timeoutMs = 2_000L) { chat(it) }
            }
            engine.startAttachmentPicker(owner)
            job.previous = outgoing(start)
            check(job.previous == 0)
            click(start.single { it.box.centerY() > screen.second * 2 / 3 &&
                it.label in setOf("更多功能按钮，已折叠", "更多功能按钮,已折叠", "更多功能", "更多功能按钮", "加号") })
            if (store.kind == "file") {
                choose("文件")
                val fileStep = waitForRows { r ->
                    r.any { it.label in setOf("手机文件", "聊天中的文件", "微信中的文件") }
                }
                if (fileStep.none { it.label == "手机文件" }) choose("聊天中的文件", "微信中的文件")
                choose("手机文件")
                val folderStep = waitForRows { r ->
                    r.any { it.label == store.folder || it.label in setOf("Download", "下载") }
                }
                if (folderStep.none { it.label == store.folder }) choose("Download", "下载")
                choose(store.folder)
                val directory = waitForRows { it.any { n -> n.label == store.folder } && it.any { n -> n.label == store.display } }
                click(directory.single { it.label == store.display })
            } else {
                choose("相册")
                choose("图片和视频", "图片和视频，切换相册", "全部图片和视频", "所有图片")
                click(waitSingleNode { it.label.substringBefore(" (").substringBefore("（") == store.folder })
                val album = waitForRows { r ->
                    r.any { it.label == store.folder } && r.count {
                        it.className == "android.widget.ImageView" &&
                            it.box.width() >= screen.first / 6 && it.box.height() >= screen.first / 6 &&
                            it.box.top > screen.second / 14 && it.box.bottom < screen.second * 9 / 10
                    } == 1
                }
                val media = album.single { it.className == "android.widget.ImageView" &&
                    it.box.width() >= screen.first / 6 && it.box.height() >= screen.first / 6 &&
                    it.box.top > screen.second / 14 && it.box.bottom < screen.second * 9 / 10 }
                click(media)
                preview()
                if (store.kind == "image") {
                    val original = waitSingleNode { it.label == "原图" }
                    check(original.isCheckable)
                    if (original.isChecked != store.original) click(original)
                }
                val preSend = waitForRows { r ->
                    r.any { it.label.replace(" ", "") in setOf("发送(1)", "发送（1）") } ||
                        r.any { it.label in setOf("选择", "选中") }
                }
                if (preSend.none { it.label.replace(" ", "") in setOf("发送(1)", "发送（1）") }) choose("选择", "选中")
            }
            val send = waitForRows { r ->
                runCatching { selected(r) }.isSuccess
            }.let { selected(it) }
            check(engine.isAttachmentPicker(owner, send.windowId))
            job.selected = send.box.flattenToString()
            job.window = send.windowId
        }

        suspend fun commit() {
            check(job.window == verifiedWindow() && engine.isAttachmentPicker(owner, job.window))
            if (store.kind != "file") preview()
            val button = selected(nodes())
            check(button.box.flattenToString() == job.selected)
            click(button, commit = true)
            engine.finishAttachmentPicker()
        }

        private suspend fun outgoing(rows: List<AccessibilityNodeInfo>): Int {
            val (w, h) = screen
            val candidates = rows.filter {
                val r = it.box
                r.centerX() > w / 2 && r.centerY() in (h / 7)..(h * 9 / 10) &&
                    (if (store.kind == "file") it.label == store.display
                    else it.className == "android.widget.ImageView" && r.width() > w / 6 && r.height() > w / 8)
            }
            return candidates.count { store.kind == "file" || matches(it.box) }
        }

        private suspend fun ocrVerifyFileOutgoing(window: Int): Boolean {
            if (store.kind != "file") return false
            val title = owner.chatWindowTitle.ifBlank { owner.displayTitle }
            if (title.isBlank()) return false
            return svc.withSingleWeChatWindowBitmap(window, gate, { verifiedWindow() == window }) { bmp: Bitmap ->
                val scan = WeChatVerifiedSendOcr.scanBitmap(
                    bmp = bmp,
                    expectedDisplayName = title,
                    includeBubbles = true,
                    includeMessageBubbles = true,
                )
                if (!scan.ok || scan.inputText.isNotEmpty()) return@withSingleWeChatWindowBitmap false
                val msgTop = (bmp.height * 0.14f).toInt()
                val msgBottom = ((scan.inputGeometry?.boxNorm?.getOrNull(1) ?: 890) * bmp.height / 1000).coerceAtLeast(msgTop + 40)
                val blocks = WeChatVerifiedSendOcr.recognizeRegion(bmp, 0, msgTop, bmp.width, msgBottom, scale = 1)
                if (blocks.any {
                        val t = it.text.trim()
                        t.contains("发送失败") || t.contains("重新发送") || t.contains("发送中") || t.contains("上传中")
                    }
                ) return@withSingleWeChatWindowBitmap false
                val rightMatches = blocks.count { b ->
                    val cx = (b.boundsNorm[0] + b.boundsNorm[2]) / 2
                    val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
                    cx > 480 && cy in 140..890 && b.text.trim() == store.display
                }
                rightMatches == job.previous + 1
            } == true
        }

        suspend fun verify(): Boolean {
            var consistent = 0
            repeat(20) {
                delay(if (store.kind == "video") 1500 else 800)
                if (!valid()) return false
                val curWin = verifiedWindow()
                val rows = runCatching { nodes() }.getOrNull()
                if (rows != null) {
                    if (rows.any { it.label.contains("发送失败") || it.label.contains("重新发送") }) return false
                    val pending = rows.any { it.className == "android.widget.ProgressBar" ||
                        it.label.contains("发送中") || it.label.contains("上传中") }
                    if (!pending && curWin == owner.windowId && chat(rows) &&
                        VerifiedSendOcrPolicy.sameSession(owner, engine.getActiveVerifiedContact()) &&
                        outgoing(rows) == job.previous + 1
                    ) consistent++ else consistent = 0
                } else if (curWin == owner.windowId &&
                    VerifiedSendOcrPolicy.sameSession(owner, engine.getActiveVerifiedContact()) &&
                    ocrVerifyFileOutgoing(curWin)
                ) {
                    consistent++
                } else {
                    consistent = 0
                }
                if (consistent >= 2 && valid()) return true
            }
            return false
        }
    }
}
