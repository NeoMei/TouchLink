package com.touchlink.android.wechat

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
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
        var ocrMode = false
        var sendBoxNorm: IntArray? = null
        var step = "init"
    }

    private fun logAtt(msg: String) {
        runCatching { Log.i("TouchLink", "[ATT] $msg") }
        AgentRuntime.log("ATT", msg)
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
                    val a11yReady = picker.readableChat()
                    val ocrPlus = if (a11yReady) null else picker.ocrChatPlusCenter()
                    if (!a11yReady && ocrPlus == null) {
                        logAtt("prepare rejected: ATTACHMENT_PICKER_UNAVAILABLE act=${engine.currentActivityNameForDiag()}")
                        return reject("ATTACHMENT_PICKER_UNAVAILABLE")
                    }
                    withContext(Dispatchers.IO) { store.publish() }
                    if (a11yReady) {
                        job.ocrMode = false
                        logAtt("prepare start mode=a11y kind=${store.kind}")
                        picker.select()
                    } else {
                        job.ocrMode = true
                        logAtt("prepare start mode=ocr kind=${store.kind} plus=${ocrPlus!!.first},${ocrPlus.second}")
                        picker.selectOcr(ocrPlus)
                    }
                    job.ticket = UUID.randomUUID().toString().replace("-", "")
                    job.touched = SystemClock.elapsedRealtime()
                    preserve = true
                    logAtt("prepare ok mode=${if (job.ocrMode) "ocr" else "a11y"} win=${job.window} step=${job.step}")
                    return out.put("ok", true).put("sha256", store.hash).put("ticket", job.ticket)
                }
                "commit" -> {
                    check(job.ticket.isNotEmpty() && job.ticket == p.getString("ticket"))
                    job.ticket = ""
                    logAtt("commit start mode=${if (job.ocrMode) "ocr" else "a11y"} win=${job.window}")
                    if (job.ocrMode) picker.commitOcr() else picker.commit()
                    val confirmed = withTimeoutOrNull(45_000L) { picker.verify() } == true
                    logAtt("commit done mode=${if (job.ocrMode) "ocr" else "a11y"} clicked=${job.clicked} confirmed=$confirmed")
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
        } catch (e: Exception) {
            logAtt(
                "phase=$phase fail step=${active?.step} mode=${if (active?.ocrMode == true) "ocr" else "a11y"} " +
                    "clicked=${active?.clicked == true} act=${WeChatIsolationController.engine.currentActivityNameForDiag()} " +
                    "err=${e::class.java.simpleName}",
            )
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
            val metas = svc.getVisibleAppWindowMetas()
            val (m, allowSheet) = when (metas.size) {
                1 -> {
                    val sole = metas.single()
                    sole to engine.isTranslucentAttachmentPicker(owner, sole.windowId)
                }
                2, 3 -> {
                    if (metas.any {
                            it.pkg != WECHAT_PACKAGE ||
                                !it.rootReadable ||
                                it.osWindowUserMatchPrimary == false ||
                                WeChatInAppAccountDetector.hasCloneTitleMarker(it.windowTitle)
                        }
                    ) return null
                    val sheet = metas.singleOrNull {
                        it.windowId != owner.windowId && it.isFocused &&
                            engine.isTranslucentAttachmentPicker(owner, it.windowId)
                    } ?: return null
                    val backdrops = metas.filter { it.windowId != sheet.windowId }
                    if (backdrops.any { it.isFocused || !engine.isKnownAttachmentPickerBackdrop(owner, it.windowId) }) {
                        return null
                    }
                    sheet to true
                }
                else -> return null
            }
            val picker = engine.isAttachmentPicker(owner, m.windowId)
            val live = engine.attachmentContact()
            if (AgentRuntime.devicePaused.value || !svc.isDeviceInteractiveAndUnlocked() ||
                !AttachmentPolicy.trustedWindow(m, owner.windowId, picker, allowPickerSheet = allowSheet) ||
                epoch.get() != job.notifications ||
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
            if (matches(Rect(left, top, left + width, top + height))) return
            val window = verifiedWindow() ?: error("preview window invalid")
            val ok = svc.withSingleWeChatWindowBitmap(window, gate, { verifiedWindow() == window }) { b: Bitmap ->
                if (b.width != w || b.height != h) return@withSingleWeChatWindowBitmap false
                val detected = AttachmentPolicy.findDarkBackdropMediaRect(w, h, store.ratio) { px, py ->
                    val c = b.getPixel(px, py)
                    maxOf((c shr 16) and 255, (c shr 8) and 255, c and 255) > 28
                } ?: return@withSingleWeChatWindowBitmap false
                AttachmentPolicy.matches(
                    store.samples,
                    AttachmentStore.sample(b, Rect(detected[0], detected[1], detected[2], detected[3])),
                )
            } == true
            check(ok)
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

        private fun rgbDist(a: Int, b: Int): Int =
            abs(((a shr 16) and 255) - ((b shr 16) and 255)) +
                abs(((a shr 8) and 255) - ((b shr 8) and 255)) +
                abs((a and 255) - (b and 255))

        private fun sampleChatCanvasRgb(bmp: Bitmap, msgTopPx: Int, msgBottomPx: Int): Int {
            val w = bmp.width
            val xs = intArrayOf((w * 50) / 100, (w * 46) / 100, (w * 54) / 100, (w * 12) / 100, (w * 88) / 100)
            val ys = intArrayOf(
                (msgBottomPx - 8).coerceIn(msgTopPx, bmp.height - 1),
                (msgBottomPx - 24).coerceIn(msgTopPx, bmp.height - 1),
                (msgTopPx + 12).coerceIn(0, bmp.height - 1),
            )
            val rs = ArrayList<Int>(xs.size * ys.size)
            val gs = ArrayList<Int>(xs.size * ys.size)
            val bs = ArrayList<Int>(xs.size * ys.size)
            for (y in ys) {
                for (x in xs) {
                    val c = bmp.getPixel(x, y)
                    rs.add((c shr 16) and 255)
                    gs.add((c shr 8) and 255)
                    bs.add(c and 255)
                }
            }
            rs.sort(); gs.sort(); bs.sort()
            val mid = rs.size / 2
            return (0xFF shl 24) or (rs[mid] shl 16) or (gs[mid] shl 8) or bs[mid]
        }

        private suspend fun captureOcrBlocks(
            window: Int,
            y1Norm: Int = 0,
            y2Norm: Int = 1000,
            scale: Int = 1,
        ): List<OcrLineBlock> {
            val (sw, sh) = screen
            return svc.withSingleWeChatWindowBitmap(window, gate, { verifiedWindow() == window }) { bmp: Bitmap ->
                if (bmp.width != sw || bmp.height !in (sh / 2)..sh) return@withSingleWeChatWindowBitmap emptyList()
                val yOffsetPx = sh - bmp.height
                val reqTopPx = (y1Norm.coerceIn(0, 999) * sh) / 1000
                val reqBotPx = (y2Norm.coerceIn(y1Norm + 1, 1000) * sh) / 1000
                val py1 = (reqTopPx - yOffsetPx).coerceIn(0, bmp.height - 1)
                val py2 = (reqBotPx - yOffsetPx).coerceIn(py1 + 1, bmp.height)
                val raw = WeChatVerifiedSendOcr.recognizeRegion(bmp, 0, py1, bmp.width, py2, scale = scale)
                if (yOffsetPx == 0) {
                    raw
                } else {
                    raw.map { blk ->
                        val b = blk.boundsNorm
                        val sy1 = ((yOffsetPx + (b[1] * bmp.height) / 1000) * 1000 / sh).coerceIn(0, 1000)
                        val sy2 = ((yOffsetPx + (b[3] * bmp.height) / 1000) * 1000 / sh).coerceIn(sy1, 1000)
                        blk.copy(boundsNorm = intArrayOf(b[0], sy1, b[2], sy2))
                    }
                }
            }.orEmpty()
        }

        private suspend fun waitOcrBlock(
            window: Int,
            y1Norm: Int = 0,
            y2Norm: Int = 1000,
            timeoutMs: Long = 4_000L,
            predicate: (OcrLineBlock) -> Boolean,
        ): OcrLineBlock {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (true) {
                val curWin = verifiedWindow()
                check(curWin == window)
                val hits = captureOcrBlocks(window, y1Norm, y2Norm).filter(predicate)
                if (hits.size == 1) return hits.single()
                if (hits.size > 1) error("multiple OCR matches (${hits.size})")
                if (SystemClock.elapsedRealtime() >= deadline) error("OCR target not found")
                delay(280)
            }
        }

        private suspend fun tapNormVerified(
            normX: Int,
            normY: Int,
            expectedWindow: Int,
            commit: Boolean = false,
            settleMs: Long = 650L,
        ) {
            val curWin = verifiedWindow() ?: error("tap window invalid")
            check(curWin == expectedWindow)
            if (commit) {
                check(job.window == curWin && engine.isAttachmentPicker(owner, curWin))
                job.dispatch?.let {
                    check(System.currentTimeMillis() < it.optLong("expiresMs") &&
                        engine.attachmentContact()?.serverVerificationId == it.optString("contact"))
                }
                job.clicked = true
            }
            check(svc.dispatchNormTap(normX, normY, durationMs = 75L))
            delay(settleMs)
        }

        private suspend fun waitForPickerWindow(timeoutMs: Long = 5_500L): Int {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (true) {
                if (AgentRuntime.devicePaused.value || !svc.isDeviceInteractiveAndUnlocked() ||
                    epoch.get() != job.notifications
                ) error("picker interrupted")
                val w = verifiedWindow()
                if (w != null && engine.isAttachmentPicker(owner, w)) return w
                if (SystemClock.elapsedRealtime() >= deadline) {
                    error("picker window timeout act=${engine.currentActivityNameForDiag()}")
                }
                delay(250)
            }
        }

        private fun blockCenterNorm(b: OcrLineBlock): Pair<Int, Int> =
            ((b.boundsNorm[0] + b.boundsNorm[2]) / 2) to ((b.boundsNorm[1] + b.boundsNorm[3]) / 2)

        private suspend fun findAndTapScrollableOcr(
            window: Int,
            y1Norm: Int,
            y2Norm: Int,
            maxScrolls: Int = 5,
            predicate: (OcrLineBlock) -> Boolean,
        ): Boolean {
            repeat(maxScrolls + 1) { attempt ->
                val hits = captureOcrBlocks(window, y1Norm, y2Norm).filter(predicate)
                if (hits.size == 1) {
                    val (cx, cy) = blockCenterNorm(hits.single())
                    tapNormVerified(cx, cy, expectedWindow = window, settleMs = 750L)
                    return true
                }
                if (hits.size > 1) error("ambiguous scrollable OCR match")
                if (attempt < maxScrolls) {
                    check(verifiedWindow() == window)
                    check(svc.dispatchNormSwipe(500, 780, 500, 280, durationMs = 340L))
                    delay(600)
                }
            }
            return false
        }

        private suspend fun isOriginalCheckedOcr(window: Int, origBox: IntArray): Boolean {
            return svc.withSingleWeChatWindowBitmap(window, gate, { verifiedWindow() == window }) { bmp: Bitmap ->
                val w = bmp.width
                val h = bmp.height
                val x1 = ((origBox[0] - 64).coerceIn(0, 999) * w) / 1000
                val x2 = ((origBox[0] + 4).coerceIn(0, 999) * w) / 1000
                val y1 = ((origBox[1] - 12).coerceIn(0, 999) * h) / 1000
                val y2 = ((origBox[3] + 12).coerceIn(1, 1000) * h) / 1000
                if (x2 <= x1 + 4 || y2 <= y1 + 4) return@withSingleWeChatWindowBitmap false
                var total = 0
                var green = 0
                for (y in y1 until y2 step 2) {
                    for (x in x1 until x2 step 2) {
                        val c = bmp.getPixel(x, y)
                        val r = (c shr 16) and 255
                        val g = (c shr 8) and 255
                        val b = c and 255
                        total++
                        if (g > 150 && g - r > 45 && g - b > 45) green++
                    }
                }
                total > 0 && green * 100 >= total * 10
            } == true
        }

        private suspend fun findPreviewSingleSendBox(window: Int): IntArray? {
            val topHits = captureOcrBlocks(window, 35, 170, scale = 2).mapNotNull {
                AttachmentPolicy.findSingleSendBoundsNorm(it.text, it.boundsNorm)
            }
            val botHits = captureOcrBlocks(window, 800, 995, scale = 2).mapNotNull {
                AttachmentPolicy.findSingleSendBoundsNorm(it.text, it.boundsNorm)
            }
            val all = topHits + botHits
            return all.singleOrNull()
        }

        private suspend fun logPreviewToolbarDiag(tag: String, window: Int) {
            val chromeWhitelist = listOf("编辑", "原图", "选择", "选中", "发送(1)", "发送", "预览", "完成", "取消", "返回")
            val topBlocks = runCatching { captureOcrBlocks(window, 35, 170, scale = 2) }.getOrDefault(emptyList())
            val botBlocks = runCatching { captureOcrBlocks(window, 800, 995, scale = 2) }.getOrDefault(emptyList())
            fun extract(blocks: List<OcrLineBlock>): String =
                blocks.flatMap { blk ->
                    val n = AttachmentPolicy.normalizeOcrLabel(blk.text)
                    chromeWhitelist.filter { n.contains(it) }
                }.distinct().joinToString(",")
            logAtt("$tag topBlocks=${topBlocks.size} topChrome=${extract(topBlocks)} botBlocks=${botBlocks.size} botChrome=${extract(botBlocks)}")
        }

        suspend fun ocrChatPlusCenter(): Pair<Int, Int>? {
            val curWin = verifiedWindow() ?: return null
            if (curWin != owner.windowId) return null
            val title = owner.chatWindowTitle.ifBlank { owner.displayTitle }
            if (title.isBlank()) return null
            return svc.withSingleWeChatWindowBitmap(curWin, gate, { verifiedWindow() == curWin }) { bmp: Bitmap ->
                if (bmp.width != screen.first || bmp.height != screen.second) return@withSingleWeChatWindowBitmap null
                val scan = WeChatVerifiedSendOcr.scanBitmap(
                    bmp = bmp,
                    expectedDisplayName = title,
                    includeBubbles = false,
                    includeMessageBubbles = false,
                )
                if (!scan.ok || scan.inputText.isNotEmpty() || scan.hasSendButton) {
                    return@withSingleWeChatWindowBitmap null
                }
                AttachmentPolicy.findPlusButtonCenterNorm(bmp.width, bmp.height, scan.inputGeometry?.boxNorm) { px, py ->
                    val c = bmp.getPixel(px, py)
                    maxOf((c shr 16) and 255, (c shr 8) and 255, c and 255) < 130
                }
            }
        }

        private suspend fun ocrOutgoingCount(window: Int): Int {
            val title = owner.chatWindowTitle.ifBlank { owner.displayTitle }
            if (title.isBlank()) return -1
            return svc.withSingleWeChatWindowBitmap(window, gate, { verifiedWindow() == window }) { bmp: Bitmap ->
                if (bmp.width != screen.first || bmp.height != screen.second) return@withSingleWeChatWindowBitmap -1
                val scan = WeChatVerifiedSendOcr.scanBitmap(
                    bmp = bmp,
                    expectedDisplayName = title,
                    includeBubbles = false,
                    includeMessageBubbles = false,
                )
                if (!scan.ok || scan.inputText.isNotEmpty()) return@withSingleWeChatWindowBitmap -1
                val msgTop = (bmp.height * 0.12f).toInt()
                val msgBottom = ((scan.inputGeometry?.boxNorm?.getOrNull(1) ?: 905) * bmp.height / 1000)
                    .coerceAtLeast(msgTop + 60)
                if (store.kind == "file") {
                    val blocks = WeChatVerifiedSendOcr.recognizeRegion(bmp, 0, msgTop, bmp.width, msgBottom, scale = 1)
                    val targetNorm = AttachmentPolicy.normalizeOcrLabel(store.display)
                    blocks.count { b ->
                        val cx = (b.boundsNorm[0] + b.boundsNorm[2]) / 2
                        val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
                        cx > 480 && cy in 120..905 && AttachmentPolicy.normalizeOcrLabel(b.text) == targetNorm
                    }
                } else {
                    val canvasRgb = sampleChatCanvasRgb(bmp, msgTop, msgBottom)
                    val rects = AttachmentPolicy.findRightOutgoingImageRects(bmp.width, bmp.height, msgTop, msgBottom) { px, py ->
                        rgbDist(bmp.getPixel(px, py), canvasRgb) <= 24
                    }
                    rects.count { r ->
                        val inset = 4
                        val exact = Rect(r[0], r[1], r[2], r[3])
                        val shrunk = Rect(
                            (r[0] + inset).coerceAtMost(r[2] - 16),
                            (r[1] + inset).coerceAtMost(r[3] - 16),
                            (r[2] - inset).coerceAtLeast(r[0] + 16),
                            (r[3] - inset).coerceAtLeast(r[1] + 16),
                        )
                        AttachmentPolicy.matches(store.samples, AttachmentStore.sample(bmp, exact)) ||
                            AttachmentPolicy.matches(store.samples, AttachmentStore.sample(bmp, shrunk))
                    }
                }
            } ?: -1
        }

        suspend fun selectOcr(plusCenter: Pair<Int, Int>) {
            job.step = "ocr_prev_count"
            check(verifiedWindow() == owner.windowId)
            val prev = ocrOutgoingCount(owner.windowId)
            check(prev == 0)
            job.previous = prev

            job.step = "ocr_open_plus"
            engine.startAttachmentPicker(owner)
            tapNormVerified(plusCenter.first, plusCenter.second, expectedWindow = owner.windowId, settleMs = 700L)
            val trayLabels = setOf("相册", "拍摄", "视频通话", "位置", "文件")
            val trayBlocks = run {
                val deadline = SystemClock.elapsedRealtime() + 4_000L
                while (true) {
                    check(verifiedWindow() == owner.windowId)
                    val b = captureOcrBlocks(owner.windowId, 520, 995)
                    if (b.any { AttachmentPolicy.normalizeOcrLabel(it.text) in trayLabels }) break
                    if (SystemClock.elapsedRealtime() >= deadline) error("plus tray not opened")
                    delay(280)
                }
                captureOcrBlocks(owner.windowId, 520, 995)
            }

            if (store.kind == "file") {
                job.step = "ocr_tap_file"
                var fileBtn = trayBlocks.singleOrNull { AttachmentPolicy.normalizeOcrLabel(it.text) == "文件" }
                if (fileBtn == null) {
                    check(verifiedWindow() == owner.windowId)
                    check(svc.dispatchNormSwipe(820, 760, 180, 760, durationMs = 320L))
                    delay(600)
                    fileBtn = waitOcrBlock(owner.windowId, 520, 995) {
                        AttachmentPolicy.normalizeOcrLabel(it.text) == "文件"
                    }
                }
                val (fx, fy) = blockCenterNorm(fileBtn)
                tapNormVerified(fx, (fy - 18).coerceAtLeast(520), expectedWindow = owner.windowId, settleMs = 850L)

                job.step = "ocr_wait_file_picker"
                val fileWin = waitForPickerWindow()
                logAtt("ocr entered file picker win=$fileWin act=${engine.currentActivityNameForDiag()}")

                job.step = "ocr_phone_files"
                val fileSwitcherLabels = setOf("聊天中的文件", "微信中的文件", "聊天文件", "微信文件", "最近文件", "全部文件")
                val phoneFileLabels = listOf("手机文件", "本地文件")
                fun findPhoneFilePoint(blocks: List<OcrLineBlock>): Pair<Int, Int>? {
                    val exact = blocks.filter { AttachmentPolicy.stripChevronSuffix(it.text) in phoneFileLabels }
                    if (exact.size == 1) return blockCenterNorm(exact.single())
                    val inline = blocks.filter { it.boundsNorm[1] in 35..260 }.mapNotNull { blk ->
                        phoneFileLabels.firstNotNullOfOrNull { lbl ->
                            AttachmentPolicy.findInlineLabelCenterNorm(blk.text, blk.boundsNorm, lbl)
                        }
                    }
                    return inline.singleOrNull()
                }
                var initialFileBlocks: List<OcrLineBlock> = emptyList()
                var phonePt: Pair<Int, Int>? = null
                var switcherPt: Pair<Int, Int>? = null
                val initDeadline = SystemClock.elapsedRealtime() + 4_500L
                while (true) {
                    check(verifiedWindow() == fileWin)
                    initialFileBlocks = captureOcrBlocks(fileWin, 35, 920)
                    phonePt = findPhoneFilePoint(initialFileBlocks)
                    if (phonePt != null) break
                    switcherPt = initialFileBlocks.filter { it.boundsNorm[1] in 35..260 }.mapNotNull { blk ->
                        val stripped = AttachmentPolicy.stripChevronSuffix(blk.text)
                        if (stripped in fileSwitcherLabels) {
                            blockCenterNorm(blk)
                        } else {
                            fileSwitcherLabels.firstNotNullOfOrNull { lbl ->
                                AttachmentPolicy.findInlineLabelCenterNorm(blk.text, blk.boundsNorm, lbl)
                            }
                        }
                    }.singleOrNull()
                    if (switcherPt != null || SystemClock.elapsedRealtime() >= initDeadline) break
                    delay(280)
                }
                if (phonePt == null && switcherPt != null) {
                    tapNormVerified(switcherPt.first, switcherPt.second, expectedWindow = fileWin, settleMs = 700L)
                    val deadline = SystemClock.elapsedRealtime() + 4_000L
                    while (phonePt == null) {
                        check(verifiedWindow() == fileWin)
                        phonePt = findPhoneFilePoint(captureOcrBlocks(fileWin, 35, 920))
                        if (phonePt != null || SystemClock.elapsedRealtime() >= deadline) break
                        delay(280)
                    }
                }
                if (phonePt == null) {
                    val chromeWhitelist = listOf("聊天文件", "聊天中的文件", "微信文件", "微信中的文件", "最近文件", "收藏文件", "手机相册", "手机文件", "本地文件", "腾讯文档", "微云", "发送", "搜索", "全部", "文件")
                    val seenChrome = initialFileBlocks.filter { it.boundsNorm[1] in 35..260 }.flatMap { blk ->
                        val n = AttachmentPolicy.normalizeOcrLabel(blk.text)
                        chromeWhitelist.filter { n.contains(it) }
                    }.distinct()
                    logAtt("ocr_phone_files miss blocks=${initialFileBlocks.size} topChrome=${seenChrome.joinToString(",")}")
                    error("phone file tab not found")
                }
                tapNormVerified(phonePt.first, phonePt.second, expectedWindow = fileWin, settleMs = 750L)

                job.step = "ocr_download_dir"
                val curFileWin = waitForPickerWindow()
                delay(400)
                val visibleBeforeScroll = captureOcrBlocks(curFileWin, 90, 920)
                val directFolderHit = visibleBeforeScroll.singleOrNull {
                    AttachmentPolicy.matchesFolderLabel(it.text, store.folder)
                }
                var enteredFolder = if (directFolderHit != null) {
                    val (fx2, fy2) = blockCenterNorm(directFolderHit)
                    tapNormVerified(fx2, fy2, expectedWindow = curFileWin, settleMs = 750L)
                    true
                } else {
                    false
                }
                if (!enteredFolder) {
                    val hasStoragePrompt = visibleBeforeScroll.any { AttachmentPolicy.isStoragePermissionPromptText(it.text) }
                    val hasDownloadAlready = visibleBeforeScroll.any { AttachmentPolicy.matchesDownloadFolderLabel(it.text) }
                    if (hasStoragePrompt && !hasDownloadAlready) {
                        logAtt("ocr_download_dir storage_permission_prompt blocks=${visibleBeforeScroll.size}")
                        error("wechat storage permission required")
                    }
                    val storageHits = visibleBeforeScroll.filter {
                        AttachmentPolicy.stripChevronSuffix(it.text) in setOf("手机存储", "内部存储", "所有文件")
                    }
                    if (storageHits.size == 1 && !hasDownloadAlready) {
                        val (sx, sy) = blockCenterNorm(storageHits.single())
                        tapNormVerified(sx, sy, expectedWindow = curFileWin, settleMs = 800L)
                    }
                    val dlOk = findAndTapScrollableOcr(curFileWin, 90, 920, maxScrolls = 12) {
                        AttachmentPolicy.matchesDownloadFolderLabel(it.text)
                    }
                    if (!dlOk) {
                        val dirWhitelist = listOf("Download", "下载", "手机存储", "内部存储", "手机文件", "文档", "全部", "最近", "Android", "DCIM", "Pictures", "Documents", "Music", "Movies", "微信")
                        val seenDirs = visibleBeforeScroll.flatMap { blk ->
                            val n = blk.text.trim()
                            dirWhitelist.filter { n.contains(it, ignoreCase = true) }
                        }.distinct()
                        logAtt("ocr_download_dir miss blocks=${visibleBeforeScroll.size} dirs=${seenDirs.joinToString(",")}")
                    }
                    check(dlOk)
                    job.step = "ocr_enter_staging_folder"
                    enteredFolder = findAndTapScrollableOcr(curFileWin, 90, 920, maxScrolls = 12) {
                        AttachmentPolicy.matchesFolderLabel(it.text, store.folder)
                    }
                }
                check(enteredFolder)

                job.step = "ocr_select_file"
                val targetNameNorm = AttachmentPolicy.normalizeOcrLabel(store.display)
                val fileItem = waitOcrBlock(curFileWin, 100, 900, timeoutMs = 4_500L) {
                    AttachmentPolicy.normalizeOcrLabel(it.text) == targetNameNorm
                }
                val headerBlocks = captureOcrBlocks(curFileWin, 35, 160)
                check(headerBlocks.any { AttachmentPolicy.matchesFolderLabel(it.text, store.folder) })
                val (ix, iy) = blockCenterNorm(fileItem)
                tapNormVerified(ix, iy, expectedWindow = curFileWin, settleMs = 700L)

                job.step = "ocr_wait_file_send"
                val sendBlock = waitOcrBlock(curFileWin, 35, 995, timeoutMs = 4_000L) {
                    AttachmentPolicy.isSingleSendLabel(it.text) && (it.boundsNorm[0] + it.boundsNorm[2]) / 2 > 650
                }
                val confirmHeader = captureOcrBlocks(curFileWin, 35, 160)
                check(confirmHeader.any { AttachmentPolicy.matchesFolderLabel(it.text, store.folder) })
                val confirmBlocks = captureOcrBlocks(curFileWin, 100, 920)
                check(confirmBlocks.count { AttachmentPolicy.normalizeOcrLabel(it.text) == targetNameNorm } == 1)
                check(engine.isAttachmentPicker(owner, curFileWin))
                job.sendBoxNorm = sendBlock.boundsNorm.copyOf()
                job.selected = sendBlock.boundsNorm.joinToString(",")
                job.window = curFileWin
            } else {
                job.step = "ocr_tap_album"
                val albumBtn = trayBlocks.singleOrNull { AttachmentPolicy.normalizeOcrLabel(it.text) == "相册" }
                    ?: waitOcrBlock(owner.windowId, 520, 995) { AttachmentPolicy.normalizeOcrLabel(it.text) == "相册" }
                val (ax, ay) = blockCenterNorm(albumBtn)
                tapNormVerified(ax, (ay - 18).coerceAtLeast(520), expectedWindow = owner.windowId, settleMs = 900L)

                job.step = "ocr_wait_album_picker"
                val albumWin = waitForPickerWindow()
                logAtt("ocr entered album picker win=$albumWin act=${engine.currentActivityNameForDiag()}")

                job.step = "ocr_open_album_list"
                val switcher = waitOcrBlock(albumWin, 35, 360, timeoutMs = 4_500L) {
                    val norm = AttachmentPolicy.stripChevronSuffix(it.text)
                    norm in setOf("图片和视频", "全部图片和视频", "所有图片", "最近项目", "照片") ||
                        norm.startsWith("图片和视频")
                }
                if (engine.isTranslucentAttachmentPicker(owner, albumWin)) {
                    // WeChat 8.0.81 LocalMediaPickerUI displays newly published MediaStore items at slot 0
                    // under "最近项目" without a dropdown chevron. Tap slot 0 interior strictly to open the
                    // full-screen preview, where preview() enforces exact 256-point RGB + aspect-ratio proof
                    // before any selection or send tap is permitted.
                    job.step = "ocr_open_recent_slot0_preview"
                    val (sw, sh) = screen
                    val gridTopNorm = (switcher.boundsNorm[3] + 18).coerceIn(100, 380)
                    val tapPt = AttachmentPolicy.slot0PreviewTapCenterNorm(sw, sh, gridTopNorm)
                        ?: error("slot0 preview center unavailable")
                    tapNormVerified(tapPt.first, tapPt.second, expectedWindow = albumWin, settleMs = 950L)
                } else {
                    val (sx, sy) = blockCenterNorm(switcher)
                    tapNormVerified(sx, sy, expectedWindow = albumWin, settleMs = 750L)

                    job.step = "ocr_find_folder"
                    val foundFolder = findAndTapScrollableOcr(albumWin, 90, 940, maxScrolls = 5) {
                        AttachmentPolicy.matchesFolderLabel(it.text, store.folder)
                    }
                    check(foundFolder)

                    job.step = "ocr_open_single_tile"
                    val folderHeader = waitOcrBlock(albumWin, 35, 380, timeoutMs = 4_000L) {
                        AttachmentPolicy.matchesFolderLabel(it.text, store.folder)
                    }
                    val gridTopNorm = (folderHeader.boundsNorm[3] + 18).coerceIn(100, 380)
                    val (sw, sh) = screen
                    val tileCenter = svc.withSingleWeChatWindowBitmap(albumWin, gate, { verifiedWindow() == albumWin }) { bmp: Bitmap ->
                        if (bmp.width != sw || bmp.height !in (sh / 2)..sh) return@withSingleWeChatWindowBitmap null
                        val yOffsetPx = sh - bmp.height
                        val localTopNorm = (((gridTopNorm * sh) / 1000 - yOffsetPx).coerceAtLeast(0) * 1000 / bmp.height)
                            .coerceIn(95, 390)
                        val bgRgb = sampleChatCanvasRgb(bmp, (bmp.height * 55) / 100, (bmp.height * 75) / 100)
                        val localPt = AttachmentPolicy.findSingleGridTileCenterNorm(bmp.width, bmp.height, localTopNorm) { px, py ->
                            rgbDist(bmp.getPixel(px, py), bgRgb) > 24
                        } ?: return@withSingleWeChatWindowBitmap null
                        val screenY = ((yOffsetPx + (localPt.second * bmp.height) / 1000) * 1000 / sh).coerceIn(0, 1000)
                        localPt.first to screenY
                    } ?: error("single staging tile not verified")
                    tapNormVerified(tileCenter.first, tileCenter.second, expectedWindow = albumWin, settleMs = 950L)
                }

                job.step = "ocr_preview_verify"
                val previewDeadline = SystemClock.elapsedRealtime() + 5_500L
                var previewWin = -1
                while (true) {
                    val curWin = verifiedWindow()
                    if (curWin != null && engine.isAttachmentPicker(owner, curWin) && runCatching { preview() }.isSuccess) {
                        previewWin = curWin
                        break
                    }
                    if (SystemClock.elapsedRealtime() >= previewDeadline) {
                        previewWin = waitForPickerWindow(timeoutMs = 1_000L)
                        preview()
                        break
                    }
                    delay(300)
                }
                logAtt("ocr preview verified win=$previewWin act=${engine.currentActivityNameForDiag()}")

                if (store.kind == "image") {
                    job.step = "ocr_original_check"
                    val origDeadline = SystemClock.elapsedRealtime() + 3_500L
                    var origBox: IntArray? = null
                    while (true) {
                        check(verifiedWindow() == previewWin)
                        val hits = captureOcrBlocks(previewWin, 800, 995, scale = 2).mapNotNull {
                            AttachmentPolicy.findPreviewOriginalBoundsNorm(it.text, it.boundsNorm)
                        }
                        if (hits.size == 1) {
                            origBox = hits.single()
                            break
                        }
                        if (hits.size > 1) error("multiple original OCR matches (${hits.size})")
                        if (SystemClock.elapsedRealtime() >= origDeadline) {
                            logPreviewToolbarDiag("ocr_original_check miss", previewWin)
                            error("original label not found")
                        }
                        delay(280)
                    }
                    val resolvedOrigBox = requireNotNull(origBox)
                    if (isOriginalCheckedOcr(previewWin, resolvedOrigBox) != store.original) {
                        val ox = (resolvedOrigBox[0] + resolvedOrigBox[2]) / 2
                        val oy = (resolvedOrigBox[1] + resolvedOrigBox[3]) / 2
                        tapNormVerified(ox, oy, expectedWindow = previewWin, settleMs = 550L)
                        check(isOriginalCheckedOcr(previewWin, resolvedOrigBox) == store.original)
                    }
                }

                job.step = "ocr_select_and_send_btn"
                var sendBox = findPreviewSingleSendBox(previewWin)
                if (sendBox == null) {
                    val selDeadline = SystemClock.elapsedRealtime() + 3_500L
                    var selPt: Pair<Int, Int>? = null
                    while (true) {
                        check(verifiedWindow() == previewWin)
                        sendBox = findPreviewSingleSendBox(previewWin)
                        if (sendBox != null) break
                        val botSel = captureOcrBlocks(previewWin, 800, 995, scale = 2).mapNotNull {
                            AttachmentPolicy.findPreviewSelectPointNorm(it.text, it.boundsNorm)
                        }
                        val topSel = if (botSel.isEmpty()) {
                            captureOcrBlocks(previewWin, 35, 170, scale = 2).mapNotNull {
                                AttachmentPolicy.findPreviewSelectPointNorm(it.text, it.boundsNorm)
                            }
                        } else {
                            emptyList()
                        }
                        val hits = botSel + topSel
                        if (hits.size == 1) {
                            selPt = hits.single()
                            break
                        }
                        if (hits.size > 1) error("multiple select OCR matches (${hits.size})")
                        if (SystemClock.elapsedRealtime() >= selDeadline) {
                            logPreviewToolbarDiag("ocr_select_and_send_btn miss", previewWin)
                            error("select button not found")
                        }
                        delay(280)
                    }
                    if (sendBox == null && selPt != null) {
                        tapNormVerified(selPt.first, selPt.second, expectedWindow = previewWin, settleMs = 650L)
                        sendBox = findPreviewSingleSendBox(previewWin)
                        if (sendBox == null) {
                            tapNormVerified((selPt.first - 36).coerceAtLeast(580), selPt.second, expectedWindow = previewWin, settleMs = 650L)
                            val sendDeadline = SystemClock.elapsedRealtime() + 3_000L
                            while (sendBox == null) {
                                check(verifiedWindow() == previewWin)
                                sendBox = findPreviewSingleSendBox(previewWin)
                                if (sendBox != null || SystemClock.elapsedRealtime() >= sendDeadline) break
                                delay(280)
                            }
                        }
                    }
                }
                if (sendBox == null) {
                    logPreviewToolbarDiag("ocr_send_btn miss", previewWin)
                    error("single send button not found")
                }
                check(engine.isAttachmentPicker(owner, previewWin))
                job.sendBoxNorm = sendBox.copyOf()
                job.selected = sendBox.joinToString(",")
                job.window = previewWin
            }
        }

        suspend fun commitOcr() {
            job.step = "ocr_commit_reverify"
            val curWin = verifiedWindow() ?: error("commit window invalid")
            check(job.window == curWin && engine.isAttachmentPicker(owner, curWin))
            val expectedBox = requireNotNull(job.sendBoxNorm)
            if (store.kind != "file") {
                preview()
                if (store.kind == "image") {
                    val origDeadline = SystemClock.elapsedRealtime() + 2_500L
                    var origBox: IntArray? = null
                    while (true) {
                        check(verifiedWindow() == curWin)
                        val hits = captureOcrBlocks(curWin, 800, 995, scale = 2).mapNotNull {
                            AttachmentPolicy.findPreviewOriginalBoundsNorm(it.text, it.boundsNorm)
                        }
                        if (hits.size == 1) {
                            origBox = hits.single()
                            break
                        }
                        if (SystemClock.elapsedRealtime() >= origDeadline) error("commit original label not found")
                        delay(250)
                    }
                    check(isOriginalCheckedOcr(curWin, requireNotNull(origBox)) == store.original)
                }
            } else {
                val targetNorm = AttachmentPolicy.normalizeOcrLabel(store.display)
                val headerBlocks = captureOcrBlocks(curWin, 35, 160)
                check(headerBlocks.any { AttachmentPolicy.matchesFolderLabel(it.text, store.folder) })
                val fileBlocks = captureOcrBlocks(curWin, 100, 920)
                check(fileBlocks.count { AttachmentPolicy.normalizeOcrLabel(it.text) == targetNorm } == 1)
            }
            val sendDeadline = SystemClock.elapsedRealtime() + 2_500L
            var liveSendBox: IntArray? = null
            while (true) {
                check(verifiedWindow() == curWin)
                liveSendBox = findPreviewSingleSendBox(curWin)
                if (liveSendBox != null) break
                if (SystemClock.elapsedRealtime() >= sendDeadline) error("commit send button not found")
                delay(250)
            }
            val resolvedSendBox = requireNotNull(liveSendBox)
            val (expCx, expCy) = ((expectedBox[0] + expectedBox[2]) / 2) to ((expectedBox[1] + expectedBox[3]) / 2)
            val (liveCx, liveCy) = ((resolvedSendBox[0] + resolvedSendBox[2]) / 2) to ((resolvedSendBox[1] + resolvedSendBox[3]) / 2)
            check(abs(liveCx - expCx) <= 35 && abs(liveCy - expCy) <= 35)
            job.step = "ocr_commit_tap"
            tapNormVerified(liveCx, liveCy, expectedWindow = curWin, commit = true, settleMs = 700L)
            engine.finishAttachmentPicker()
        }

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
                val targetNorm = AttachmentPolicy.normalizeOcrLabel(store.display)
                val rightMatches = blocks.count { b ->
                    val cx = (b.boundsNorm[0] + b.boundsNorm[2]) / 2
                    val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
                    cx > 480 && cy in 140..890 && AttachmentPolicy.normalizeOcrLabel(b.text) == targetNorm
                }
                rightMatches == job.previous + 1
            } == true
        }

        private suspend fun ocrVerifyImageOutgoing(window: Int): Boolean {
            if (store.kind == "file") return false
            val title = owner.chatWindowTitle.ifBlank { owner.displayTitle }
            if (title.isBlank()) return false
            val hasFailureOrPending = svc.withSingleWeChatWindowBitmap(window, gate, { verifiedWindow() == window }) { bmp: Bitmap ->
                val scan = WeChatVerifiedSendOcr.scanBitmap(
                    bmp = bmp,
                    expectedDisplayName = title,
                    includeBubbles = false,
                    includeMessageBubbles = false,
                )
                if (!scan.ok || scan.inputText.isNotEmpty()) return@withSingleWeChatWindowBitmap true
                val msgTop = (bmp.height * 0.14f).toInt()
                val msgBottom = ((scan.inputGeometry?.boxNorm?.getOrNull(1) ?: 890) * bmp.height / 1000)
                    .coerceAtLeast(msgTop + 40)
                val blocks = WeChatVerifiedSendOcr.recognizeRegion(bmp, 0, msgTop, bmp.width, msgBottom, scale = 1)
                blocks.any {
                    val t = it.text.trim()
                    t.contains("发送失败") || t.contains("重新发送") || t.contains("发送中") || t.contains("上传中")
                }
            }
            if (hasFailureOrPending != false) return false
            return ocrOutgoingCount(window) == job.previous + 1
        }

        private fun isVerifyInterruptedOrForeign(): Boolean {
            if (AgentRuntime.devicePaused.value || !svc.isDeviceInteractiveAndUnlocked() ||
                epoch.get() != job.notifications
            ) return true
            val metas = svc.getVisibleAppWindowMetas()
            if (metas.isEmpty()) return false
            return metas.any {
                it.pkg != WECHAT_PACKAGE ||
                    it.osWindowUserMatchPrimary == false ||
                    WeChatInAppAccountDetector.hasCloneTitleMarker(it.windowTitle)
            }
        }

        suspend fun verify(): Boolean {
            var consistent = 0
            var lastCurWin: Int? = null
            repeat(20) {
                delay(if (store.kind == "video") 1500 else 800)
                if (isVerifyInterruptedOrForeign()) return false
                val curWin = verifiedWindow()
                lastCurWin = curWin
                if (curWin != owner.windowId) {
                    consistent = 0
                    return@repeat
                }
                val rows = if (job.ocrMode) null else runCatching { nodes() }.getOrNull()
                if (rows != null && chat(rows)) {
                    if (rows.any { it.label.contains("发送失败") || it.label.contains("重新发送") }) return false
                    val pending = rows.any { it.className == "android.widget.ProgressBar" ||
                        it.label.contains("发送中") || it.label.contains("上传中") }
                    if (!pending &&
                        VerifiedSendOcrPolicy.sameSession(owner, engine.getActiveVerifiedContact()) &&
                        outgoing(rows) == job.previous + 1
                    ) consistent++ else consistent = 0
                } else if (VerifiedSendOcrPolicy.sameSession(owner, engine.getActiveVerifiedContact()) &&
                    (if (store.kind == "file") ocrVerifyFileOutgoing(curWin) else ocrVerifyImageOutgoing(curWin))
                ) {
                    consistent++
                } else {
                    consistent = 0
                }
                if (consistent >= 2 && valid()) return true
            }
            logAtt("verify timeout curWin=$lastCurWin ownerWin=${owner.windowId} act=${engine.currentActivityNameForDiag()}")
            return false
        }
    }
}
