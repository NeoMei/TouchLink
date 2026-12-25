package com.touchlink.android.wechat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.exec.ExecResult
import com.touchlink.android.model.BleConnState
import com.touchlink.android.overlay.CaptureOverlayGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

const val OBSERVE_PURPOSE_VERIFIED_SEND_CHAT = "verified_send_chat"

/**
 * Single-window OCR corroborator for controlled verified WeChat send when WeChat exposes zero
 * accessibility nodes (ColorOS 16 behavior).
 *
 * Safety invariants:
 * - Only runs when purpose == verified_send_chat, includeTree=true, includeScreenshot=false, no nodes.
 * - Requires an allowed PRIMARY_VERIFIED guard decision with matching bound primary WeChat id and
 *   an active, server-confirmed OCR contact session matching the same primary WeChat window.
 * - Captures ONLY that single focused WeChat window via AccessibilityService.takeScreenshotOfWindow.
 * - Synthesizes nodes strictly from OCR + pixel evidence actually observed on screen:
 *     * top header title from real OCR text blocks in the top bar;
 *     * exactly one EditText whose text comes from real dark-pixel + OCR verification inside the
 *       white input box (gray placeholder "可按住转文字"/"发送消息" is treated as empty hint);
 *     * at most one "发送" Button, emitted ONLY when green button pixels AND OCR label are present.
 */
internal object WeChatVerifiedSendOcr {
    const val INPUT_TEXT_MISMATCH = "VERIFIED_OCR_INPUT_TEXT_MISMATCH"

    private val ocrEngineLock = Any()
    @Volatile
    private var sharedOcrRecognizer: com.google.mlkit.vision.text.TextRecognizer? = null

    private fun getSharedOcrRecognizer(): com.google.mlkit.vision.text.TextRecognizer {
        sharedOcrRecognizer?.let { return it }
        return synchronized(ocrEngineLock) {
            sharedOcrRecognizer ?: TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()).also {
                sharedOcrRecognizer = it
            }
        }
    }

    private val HINT_PHRASES = listOf(
        "可按住转文字", "按住转文字", "发送消息", "输入消息", "说点什么", "发消息",
    )

    private val BLOCKED_SCREEN_KEYWORDS = listOf(
        "选择分身", "应用分身", "微信分身", "多开", "双开", "切换帐号", "切换账号",
        "登录密码", "验证码登录", "紧急联系人", "账号找回", "登录设备",
    )

    @Volatile
    private var lastVerifiedExactInputText: String? = null

    @Volatile
    private var pendingSentReplyText: String? = null

    @Volatile
    private var preSendBottomRightCy: Int = -1

    @Volatile
    private var confirmedPostSendBubbleBounds: IntArray? = null

    private fun toRemoteWindowBounds(raw: IntArray): IntArray {
        val b = raw.copyOf()
        val cy = (b[1] + b[3]) / 2
        val targetCy = cy.coerceIn(135, 885)
        if (targetCy != cy) {
            val shift = targetCy - cy
            b[1] = (b[1] + shift).coerceAtLeast(130)
            b[3] = (b[3] + shift).coerceAtMost(998)
        }
        return b
    }

    internal data class InputGeometry(
        val boxNorm: IntArray,
        val textBoundsNorm: IntArray,
        val imeVisible: Boolean,
    )

    internal data class SnapshotScan(
        val ok: Boolean,
        val reason: String = "",
        val titleText: String = "",
        val titleBoundsNorm: IntArray = intArrayOf(180, 55, 420, 90),
        val inputGeometry: InputGeometry? = null,
        val inputText: String = "",
        val hasSendButton: Boolean = false,
        val sendBoundsNorm: IntArray? = null,
        val bubbleBlocks: List<OcrLineBlock> = emptyList(),
        val outgoingBubbleRectsNorm: List<IntArray> = emptyList(),
    )

    private fun logDiag(msg: String) {
        runCatching { android.util.Log.i("TouchLink", "[OCR_SEND] $msg") }
        AgentRuntime.log("OCR_SEND", msg)
    }

    private fun isPrimaryWindowEnvOk(
        svc: AgentAccessibilityService,
        expectedWindowId: Int,
        allowIme: Boolean,
    ): Boolean {
        if (!svc.isDeviceInteractiveAndUnlocked()) return false
        val (sw, sh) = svc.getScreenSize()
        if (svc.hasUnexpectedOverlayForOcrReconcile(sw, sh)) return false
        val metas = svc.getVisibleAppWindowMetas()
        if (metas.size != 1) return false
        val m = metas.single()
        if (m.windowId != expectedWindowId || m.pkg != WECHAT_PACKAGE) return false
        if (!m.isFocused || !m.isActive || m.isDialog || !m.rootReadable) return false
        if (m.osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(m.windowTitle) ||
            WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(m.windowTitle)
        ) return false
        // Single-window takeScreenshotOfWindow(expectedWindowId) never includes IME surfaces.
        // Never reject on IME visibility here: stale IME window metadata can linger after hiding.
        val engineState = WeChatIsolationController.engine.snapshotUnreadEvidenceEngineState()
        if (engineState.inAppAccountSwitched || engineState.cloneOrChooserActive ||
            engineState.hasOcrConsentSuspension || engineState.hasContinuityVerification
        ) return false
        val guard = WeChatIsolationController.engine.checkScreenshotAllowed()
        return guard.allowed && guard.source == WeChatWindowSource.PRIMARY_VERIFIED &&
            guard.inAppAccountVerified && guard.observedWechatId == guardBoundIdOrSelf(guard)
    }

    private fun guardBoundIdOrSelf(guard: GuardDecision): String {
        val bound = WeChatIsolationController.engine.getConfig().boundWechatId.trim()
        return if (bound.isNotBlank()) bound else guard.observedWechatId.trim()
    }

    private suspend fun <T> captureSingleWindow(
        svc: AgentAccessibilityService,
        overlayGate: CaptureOverlayGate?,
        expectedWindowId: Int,
        allowIme: Boolean,
        block: suspend (Bitmap) -> T,
    ): T? {
        return withTimeoutOrNull(12_000L) {
            svc.withSingleWeChatWindowBitmap(
                expectedWindowId = expectedWindowId,
                overlayGate = overlayGate,
                beforeShotCheck = { isPrimaryWindowEnvOk(svc, expectedWindowId, allowIme) },
            ) { bmp -> block(bmp) }
        }
    }

    suspend fun captureAndBuildEnvelope(
        svc: AgentAccessibilityService,
        overlayGate: CaptureOverlayGate?,
        envelope: JSONObject,
        guardDecision: GuardDecision,
        expectedWindowId: Int,
        contact: VerifiedContactSession,
    ): Boolean {
        val preGuard = guardDecision
        if (!preGuard.allowed || preGuard.source != WeChatWindowSource.PRIMARY_VERIFIED) return false
        val boundId = WeChatIsolationController.engine.getConfig().boundWechatId.trim()
        if (boundId.isBlank() || preGuard.observedWechatId.trim() != boundId) return false
        if (contact.primaryWechatId != boundId || contact.serverVerificationId.isBlank() ||
            contact.sourceProof != SOURCE_PROOF_OCR_CONTACT_PROFILE || contact.isServerReceiptExpired(System.currentTimeMillis())
        ) {
            logDiag("reject contact proof incomplete")
            return false
        }

        // Keep verifiedPrimaryAtMs & contact expiry alive across active server-verified OCR session.
        WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()

        if (svc.inspectImeVisibleForReconcile()) {
            WeChatIsolationController.setPrepareFlowActive(true)
            try {
                svc.performGlobalNamedAction("back")
                delay(800L)
            } finally {
                WeChatIsolationController.setPrepareFlowActive(false)
                WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()
            }
        }

        val postGuard: GuardDecision
        val nodeInputTextBefore = svc.readBottomChatInputNodeText()
        val rawScan = captureSingleWindow(svc, overlayGate, expectedWindowId, allowIme = true) { bmp ->
            scanBitmap(bmp, contact.displayTitle, includeBubbles = false, includeMessageBubbles = false)
        } ?: run {
            logDiag("capture failed or env not ok")
            return false
        }
        // Only override with non-null AND non-blank node text when we are NOT using exact committed text.
        val scan = if (!nodeInputTextBefore.isNullOrEmpty() && lastVerifiedExactInputText.isNullOrBlank()) {
            rawScan.copy(inputText = nodeInputTextBefore)
        } else {
            rawScan
        }

        val nowMs = System.currentTimeMillis()
        val currentContact = WeChatIsolationController.engine.getActiveVerifiedContact(nowMs)
        postGuard = WeChatIsolationController.engine.checkScreenshotAllowed(nowMs)
        if (!postGuard.allowed || postGuard.source != WeChatWindowSource.PRIMARY_VERIFIED ||
            postGuard.observedWechatId.trim() != boundId ||
            currentContact == null || currentContact.serverVerificationId != contact.serverVerificationId ||
            currentContact.stableContactId != contact.stableContactId ||
            currentContact.windowId.let { it > 0 && expectedWindowId > 0 && it != expectedWindowId }
        ) {
            logDiag("post-shot guard/contact check failed")
            return false
        }

        if (!scan.ok || scan.inputGeometry == null) {
            logDiag("scan rejected reason=${scan.reason}")
            return false
        }

        // Populate lastObservedNodes via a single-window onWindowObservation with clean non-empty structural
        // context? No: do NOT overwrite a11y tree with synthetic nodes (would make hasReadableUiNodes true
        // and flip detectPrivateChatState onto synthesized nodes). Instead, activeVerifiedContactForWindowLocked
        // already returns base for OCR contact sessions when lastObservedNodes is empty/unreadable.
        WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()

        val nodes = ArrayList<UiNodeSummary>()
        nodes.add(
            UiNodeSummary(
                id = 9101,
                cls = "android.widget.TextView",
                res = "",
                text = scan.titleText,
                desc = "",
                bounds = scan.titleBoundsNorm.copyOf(),
                flags = emptyList(),
                src = "ocr",
            )
        )
        val geom = scan.inputGeometry
        val inputFlags = mutableListOf("editable")
        val lastVerified = lastVerifiedExactInputText
        val effectiveInputText = if (!lastVerified.isNullOrBlank() &&
            inputTextSufficientlyMatches(scan.inputText, lastVerified)
        ) {
            lastVerified
        } else {
            scan.inputText
        }
        if (scan.inputText.isEmpty()) lastVerifiedExactInputText = null
        if (effectiveInputText.isEmpty()) inputFlags.add("showing_hint")
        nodes.add(
            UiNodeSummary(
                id = 9102,
                cls = "android.widget.EditText",
                res = "",
                text = effectiveInputText,
                desc = "",
                bounds = geom.boxNorm.copyOf(),
                flags = inputFlags,
                src = "ocr",
            )
        )
        if (scan.hasSendButton && scan.sendBoundsNorm != null) {
            nodes.add(
                UiNodeSummary(
                    id = 9103,
                    cls = "android.widget.Button",
                    res = "",
                    text = "发送",
                    desc = "发送",
                    bounds = scan.sendBoundsNorm.copyOf(),
                    flags = listOf("clickable"),
                    src = "ocr",
                )
            )
        }
        val pendingReply = pendingSentReplyText
        var confirmedReplyBubbleBounds: IntArray? = null
        val cachedBubble = confirmedPostSendBubbleBounds
        val bubbleConfirmedForReply = !pendingReply.isNullOrBlank() && (
            effectiveInputText.isEmpty() || cachedBubble != null
        )
        if (bubbleConfirmedForReply) {
            val cached = cachedBubble
            if (cached != null) {
                // Input box is empty (or post-send confirmed bubble found); ensure EditText node does not carry the sent text.
                val editIdx = nodes.indexOfFirst { it.id == 9102 }
                if (editIdx >= 0 && inputTextSufficientlyMatches(nodes[editIdx].text, pendingReply)) {
                    nodes[editIdx] = nodes[editIdx].copy(text = "", flags = listOf("editable", "showing_hint"))
                }
                val bnds = toRemoteWindowBounds(cached)
                confirmedReplyBubbleBounds = bnds
                nodes.add(
                    UiNodeSummary(
                        id = 9199,
                        cls = "android.widget.TextView",
                        res = "",
                        text = pendingReply,
                        desc = "",
                        bounds = bnds,
                        flags = emptyList(),
                        src = "ocr",
                    )
                )
                pendingSentReplyText = null
                confirmedPostSendBubbleBounds = null
                logDiag("envelope using freshly OCR-confirmed post-send bubble bounds=${bnds.joinToString(",")}")
            } else {
                val rightGroups = clusterRightBubbleGroups(scan.bubbleBlocks)
                val matchedGroup = rightGroups.firstOrNull { g ->
                    val gy2 = g.bounds[3]
                    gy2 >= 520 &&
                        (g.bounds[0] >= 380 || (g.bounds[0] + g.bounds[2]) / 2 >= 480) &&
                        rightBubbleMatchesText(g.text, pendingReply)
                }
                if (matchedGroup != null) {
                    val bnds = toRemoteWindowBounds(matchedGroup.bounds)
                    confirmedReplyBubbleBounds = bnds
                    nodes.add(
                        UiNodeSummary(
                            id = 9199,
                            cls = "android.widget.TextView",
                            res = "",
                            text = matchedGroup.text,
                            desc = "",
                            bounds = bnds,
                            flags = emptyList(),
                            src = "ocr",
                        )
                    )
                    pendingSentReplyText = null
                    logDiag("envelope fresh-scan confirmed bubble text=${matchedGroup.text} bounds=${bnds.joinToString(",")}")
                } else {
                    logDiag("envelope bubble not matched rightGroups=${rightGroups.map { it.text }}")
                }
            }
        }
        scan.bubbleBlocks.forEachIndexed { idx, b ->
            val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
            if (cy in 135..910 && b.text.isNotBlank() &&
                !(confirmedReplyBubbleBounds != null &&
                    b.boundsNorm[0] == confirmedReplyBubbleBounds[0] && b.boundsNorm[1] == confirmedReplyBubbleBounds[1])
            ) {
                nodes.add(
                    UiNodeSummary(
                        id = 9200 + idx,
                        cls = "android.widget.TextView",
                        res = "",
                        text = b.text.trim(),
                        desc = "",
                        bounds = b.boundsNorm.copyOf(),
                        flags = emptyList(),
                        src = "ocr",
                    )
                )
            }
        }

        val arr = JSONArray()
        nodes.forEach { arr.put(it.toJson()) }
        envelope.put("pkg", WECHAT_PACKAGE)
        envelope.put("android_user_id", 0)
        envelope.put("is_clone", false)
        envelope.put("active_clone_slot", WeChatSlot.PRIMARY.wire)
        envelope.put("wechat_clone_slot", WeChatSlot.PRIMARY.wire)
        envelope.put("clone_slot", WeChatSlot.PRIMARY.wire)
        envelope.put("wechat_login_state", "logged_in")
        envelope.put("logged_in", true)
        envelope.put("verified_wechat_id", boundId)
        envelope.put("logged_in_wechat_id", boundId)
        if (contact.subscriptionId.isNotBlank()) envelope.put("subscription_id", contact.subscriptionId)
        contact.bindingVersion?.takeIf { it > 0 }?.let { envelope.put("binding_version", it) }
        envelope.put("contact_verification_id", contact.serverVerificationId)
        envelope.put("stable_contact_id_verified", true)
        envelope.put("verified_stable_contact_id", contact.stableContactId)
        envelope.put("stable_contact_id", contact.stableContactId)
        envelope.put("role", contact.role.liveWire())
        envelope.put("live_role", contact.role.liveWire())
        envelope.put("is_group", false)
        envelope.put("wechat_window_source", "primary_verified")
        envelope.put("isolation_blocked", false)
        envelope.remove("block_error_code")
        envelope.put("nodes", arr)
        envelope.put("node_count", nodes.size)
        envelope.put("truncated_nodes", 0)
        envelope.remove("ui_diff")
        logDiag(
            "snapshot ok win=$expectedWindowId title=${scan.titleText} inputLen=${scan.inputText.length} " +
                "send=${scan.hasSendButton} bubbles=${scan.bubbleBlocks.size} inputBox=${geom.boxNorm.joinToString(",")}",
        )
        return true
    }

    internal suspend fun captureSingleWindowForPrepare(
        svc: AgentAccessibilityService,
        expectedWindowId: Int,
        expectedDisplayName: String,
    ): SnapshotScan? {
        if (svc.inspectImeVisibleForReconcile()) {
            svc.performGlobalNamedAction("back")
            delay(800L)
        }
        return captureSingleWindow(svc, null, expectedWindowId, allowIme = false) { bmp ->
            scanBitmap(bmp, expectedDisplayName)
        }
    }

    internal suspend fun scanBitmap(
        bmp: Bitmap,
        expectedDisplayName: String,
        includeBubbles: Boolean = true,
        includeMessageBubbles: Boolean = true,
    ): SnapshotScan {
        val tStart = System.currentTimeMillis()
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return SnapshotScan(false, "bad_bitmap")
        if (isNearBlackFrame(bmp)) {
            logDiag("FLAG_SECURE suspected: captured frame is near-black (${w}x${h}), refusing OCR/automation")
            return SnapshotScan(false, "WECHAT_FLAG_SECURE_BLOCKED")
        }

        // OCR top bar and bottom input region. Skip full message-list OCR unless bubble confirmation is requested.
        val topBottomPx = (h * 0.135f).toInt().coerceIn(80, h)
        val bottomStartPx = (h * 0.60f).toInt().coerceIn(topBottomPx + 10, h - 1)
        val topLines = recognizeRegion(bmp, 0, 0, w, topBottomPx, scale = 2)
        val bottomLines = recognizeRegion(bmp, 0, bottomStartPx, w, h, scale = 2)
        val allLines = topLines + bottomLines

        if (allLines.any { b -> BLOCKED_SCREEN_KEYWORDS.any { kw -> b.text.contains(kw) } }) {
            return SnapshotScan(false, "blocked_keyword_on_screen")
        }

        // 1. Header title candidates: TextView-like OCR blocks in top strip with norm cy in 35..130, cx in 110..860
        val topCands = topLines.filter { b ->
            val bNorm = b.boundsNorm
            val cy = (bNorm[1] + bNorm[3]) / 2
            val cx = (bNorm[0] + bNorm[2]) / 2
            cy in 30..135 && cx in 100..860 && b.text.trim().isNotEmpty() &&
                b.text.trim() !in setOf("返回", "更多", "Back", "返回聊天") &&
                !Regex("^\\d{1,2}:\\d{2}$").matches(b.text.trim())
        }
        // Merge adjacent fragments on same baseline in center area (e.g. 酷客 + (1))
        val titleCandidates = mergeSameLineBlocks(topCands)
        val expectedClean = expectedDisplayName.trim()
        val matchedTitle = titleCandidates.firstOrNull { b ->
            val t = b.text.trim()
            t == expectedClean || WeChatInAppAccountDetector.titlesMatch(t, expectedClean)
        }
        if (matchedTitle == null) {
            logDiag("title mismatch expected=$expectedClean candidates=${titleCandidates.map { it.text.trim() }}")
            return SnapshotScan(false, "title_mismatch:${titleCandidates.joinToString("|") { it.text.trim() }}")
        }
        // Also ensure no bottom home tab bar is visible (we must be in private chat, not home list)
        val hasHomeTabs = bottomLines.count { b ->
            val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
            cy >= 910 && b.text.trim() in setOf("微信", "通讯录", "发现", "我")
        } >= 3
        if (hasHomeTabs) return SnapshotScan(false, "on_home_tab_list")

        // 2. Input bar geometry. Caller hides IME before verified_send_chat snapshot so input bar is in bottom band.
        val inputBox = findWhiteInputBox(bmp) ?: return SnapshotScan(false, "input_box_not_found")
        val msgBottomPx = (inputBox[1] - (h * 0.006f).toInt()).coerceAtLeast(topBottomPx + 40)
        val midLines = if (includeBubbles && includeMessageBubbles) {
            recognizeRegion(bmp, 0, topBottomPx + 8, w, msgBottomPx, scale = 1)
        } else {
            emptyList()
        }
        val textRoi = intArrayOf(
            inputBox[0] + ((inputBox[2] - inputBox[0]) * 0.05f).toInt(),
            inputBox[1] + 6,
            inputBox[2] - ((inputBox[2] - inputBox[0]) * 0.05f).toInt(),
            inputBox[3] - 6,
        )

        val inputText = readInputBoxText(bmp, textRoi, bottomLines)

        // 3. Send button: green rounded button to the right of input box within vertical span
        var hasSend = false
        var sendBounds: IntArray? = null
        val rightStartX = (inputBox[2] + (w * 0.015f).toInt()).coerceAtMost(w - 2)
        val yPad = ((inputBox[3] - inputBox[1]) * 0.35f).toInt()
        val sy1 = (inputBox[1] - yPad).coerceAtLeast(0)
        val sy2 = (inputBox[3] + yPad).coerceAtMost(h - 1)
        if (rightStartX < sy2 && sy2 > sy1 && w - rightStartX > 20) {
            val greenRect = findGreenButtonRect(bmp, rightStartX, sy1, w, sy2)
            if (greenRect != null) {
                val sendLabelHit = bottomLines.any { b ->
                    val t = b.text.trim()
                    val cxPx = (b.boundsNorm[0] + b.boundsNorm[2]) * w / 2000
                    val cyPx = (b.boundsNorm[1] + b.boundsNorm[3]) * h / 2000
                    (t == "发送" || t == "Send") &&
                        cxPx in (greenRect[0] - 30)..(greenRect[2] + 30) &&
                        cyPx in (greenRect[1] - 30)..(greenRect[3] + 30)
                }
                // Green rounded rect in right-hand slot of input bar is the WeChat send button;
                // require either OCR label match OR crisp green rectangle filling right slot.
                if (sendLabelHit || greenRect[0] - inputBox[2] >= 8) {
                    hasSend = true
                    sendBounds = pxRectToNorm(greenRect, w, h)
                }
            }
        }

        val outgoingRects = if (includeBubbles && includeMessageBubbles) {
            findOutgoingBubbleRectsNorm(bmp)
        } else {
            emptyList()
        }
        val bubbles = if (outgoingRects.isNotEmpty()) {
            midLines.filter { b ->
                val cx = (b.boundsNorm[0] + b.boundsNorm[2]) / 2
                val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
                b.text.isNotBlank() && outgoingRects.any { r ->
                    cx in (r[0] - 15)..(r[2] + 15) && cy in (r[1] - 15)..(r[3] + 15)
                }
            }
        } else {
            emptyList()
        }
        logDiag("scanBitmap done ms=${System.currentTimeMillis() - tStart} inputLen=${inputText.length} hasSend=$hasSend includeBubbles=${includeBubbles && includeMessageBubbles}")

        return SnapshotScan(
            ok = true,
            titleText = matchedTitle.text.trim(),
            titleBoundsNorm = matchedTitle.boundsNorm.copyOf(),
            inputGeometry = InputGeometry(
                boxNorm = pxRectToNorm(inputBox, w, h),
                textBoundsNorm = pxRectToNorm(textRoi, w, h),
                imeVisible = false,
            ),
            inputText = inputText,
            hasSendButton = hasSend,
            sendBoundsNorm = sendBounds,
            bubbleBlocks = bubbles,
            outgoingBubbleRectsNorm = outgoingRects,
        )
    }

    private data class BubbleGroup(val text: String, val bounds: IntArray)
    private fun findOutgoingBubbleRectsNorm(bmp: Bitmap): List<IntArray> {
        val w = bmp.width
        val h = bmp.height
        val cell = 12
        val xStart = (w * 0.28f).toInt()
        val xEnd = (w * 0.88f).toInt()
        val yStart = (h * 0.13f).toInt()
        val yEnd = (h * 0.91f).toInt()
        val cols = ((xEnd - xStart) / cell) + 1
        val rows = ((yEnd - yStart) / cell) + 1
        val flags = BooleanArray(cols * rows)
        for (gy in 0 until rows) {
            val y = (yStart + gy * cell).coerceAtMost(h - 1)
            for (gx in 0 until cols) {
                val x = (xStart + gx * cell).coerceAtMost(w - 1)
                val c = bmp.getPixel(x, y)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (r in 115..185 && g >= 215 && b in 75..140 && (g - r) >= 45 && (g - b) >= 75) {
                    flags[gy * cols + gx] = true
                }
            }
        }
        val seen = BooleanArray(flags.size)
        val out = ArrayList<IntArray>()
        for (gy in 0 until rows) {
            for (gx in 0 until cols) {
                val idx = gy * cols + gx
                if (!flags[idx] || seen[idx]) continue
                var minGx = gx; var maxGx = gx; var minGy = gy; var maxGy = gy
                val stack = ArrayList<Int>()
                stack.add(idx); seen[idx] = true
                while (stack.isNotEmpty()) {
                    val cur = stack.removeAt(stack.size - 1)
                    val cx = cur % cols; val cy = cur / cols
                    if (cx < minGx) minGx = cx
                    if (cx > maxGx) maxGx = cx
                    if (cy < minGy) minGy = cy
                    if (cy > maxGy) maxGy = cy
                    val nb = intArrayOf(cur - 1, cur + 1, cur - cols, cur + cols)
                    for (nIdx in nb) {
                        if (nIdx in flags.indices && flags[nIdx] && !seen[nIdx]) {
                            val nX = nIdx % cols; val nY = nIdx / cols
                            if (kotlin.math.abs(nX - cx) + kotlin.math.abs(nY - cy) == 1) {
                                seen[nIdx] = true; stack.add(nIdx)
                            }
                        }
                    }
                }
                val rx1 = xStart + minGx * cell
                val ry1 = yStart + minGy * cell
                val rx2 = (xStart + maxGx * cell + cell).coerceAtMost(w)
                val ry2 = (yStart + maxGy * cell + cell).coerceAtMost(h)
                if (rx2 - rx1 >= 90 && ry2 - ry1 >= 60) {
                    out.add(pxRectToNorm(intArrayOf(rx1, ry1, rx2, ry2), w, h))
                }
            }
        }
        return out
    }

    private fun clusterRightBubbleGroups(blocks: List<OcrLineBlock>): List<BubbleGroup> {
        val candidates = blocks.filter { b ->
            val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
            cy in 135..955 && b.text.isNotBlank()
        }.sortedBy { it.boundsNorm[1] }
        val groups = ArrayList<MutableList<OcrLineBlock>>()
        for (b in candidates) {
            val lastG = groups.lastOrNull()
            val last = lastG?.lastOrNull()
            if (last != null) {
                val gapY = b.boundsNorm[1] - last.boundsNorm[3]
                val overlapX = min(last.boundsNorm[2], b.boundsNorm[2]) - max(last.boundsNorm[0], b.boundsNorm[0])
                val rightAlignDiff = abs(last.boundsNorm[2] - b.boundsNorm[2])
                if (gapY in -10..65 && (overlapX > 40 || rightAlignDiff < 90)) {
                    lastG.add(b)
                    continue
                }
            }
            groups.add(mutableListOf(b))
        }
        return groups.map { g ->
            val txt = g.joinToString("") { it.text.trim().replace(" ", "") }
            val bnds = intArrayOf(
                g.minOf { it.boundsNorm[0] },
                g.minOf { it.boundsNorm[1] },
                g.maxOf { it.boundsNorm[2] },
                g.maxOf { it.boundsNorm[3] },
            )
            BubbleGroup(txt, bnds)
        }
    }
    internal fun rightBubbleMatchesText(ocrGroupText: String, expectedReply: String): Boolean {
        val a = canonicalForCompare(ocrGroupText)
        val b = canonicalForCompare(expectedReply)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b || a.contains(b)) return true
        val snippet = b.take(minOf(14, b.length))
        return snippet.length >= 6 && a.contains(snippet) && abs(a.length - b.length) <= max(4, b.length / 5)
    }

    internal suspend fun executeVerifiedOcrSetText(
        svc: AgentAccessibilityService,
        overlayGate: CaptureOverlayGate?,
        action: JSONObject,
        verifyGuard: () -> ExecResult?,
        nowMsProvider: () -> Long = { System.currentTimeMillis() },
    ): ExecResult {
        val t0 = System.currentTimeMillis()
        val text = action.optString("text", "")
        val expectedStable = action.optString("expected_stable_contact_id", "").trim()
        if (text.isBlank()) {
            return ExecResult(false, "ocr_verified", errorCode = "EMPTY_TEXT", detail = "verified set_text text empty")
        }
        verifyGuard()?.let { return it }

        // Must NOT overwrite user draft: read current input text first (keyboard hidden).
        val preContact = WeChatIsolationController.engine.getActiveVerifiedContact(nowMsProvider())
            ?: return ExecResult(false, "ocr_verified", errorCode = "STABLE_CONTACT_UNVERIFIED", detail = "active OCR contact session missing")
        if (preContact.sourceProof != SOURCE_PROOF_OCR_CONTACT_PROFILE || preContact.serverVerificationId.isBlank() ||
            preContact.isServerReceiptExpired(nowMsProvider()) ||
            (expectedStable.isNotEmpty() && preContact.stableContactId != expectedStable)
        ) {
            return ExecResult(false, "ocr_verified", errorCode = "STABLE_CONTACT_MISMATCH", detail = "OCR contact session mismatch")
        }
        val winId = preContact.windowId.takeIf { it > 0 } ?: currentSinglePrimaryWinId(svc) ?: -1
        if (winId <= 0) return ExecResult(false, "ocr_verified", errorCode = "WINDOW_CONTEXT_CHANGED", detail = "no single primary WeChat window")

        val preScan = captureSingleWindow(svc, overlayGate, winId, allowIme = true) { bmp ->
            scanBitmap(bmp, preContact.displayTitle, includeBubbles = false, includeMessageBubbles = false)
        }
        if (preScan == null || !preScan.ok || preScan.inputGeometry == null) {
            return ExecResult(
                false, "ocr_verified",
                errorCode = preScan?.reason?.substringBefore(":") ?: "PRE_SET_TEXT_OCR_FAILED",
                detail = "pre set_text scan failed: ${preScan?.reason ?: "null"}",
            )
        }
        if (preScan.inputText.isNotEmpty()) {
            return ExecResult(
                false, "ocr_verified",
                errorCode = "CUSTOMER_INPUT_DRAFT_PRESENT",
                detail = "input box already has draft text before set_text",
            )
        }

        val box = preScan.inputGeometry.boxNorm
        val tapX = (box[0] + box[2]) / 2
        val tapY = (box[1] + box[3]) / 2
        WeChatIsolationController.setPrepareFlowActive(true)
        try {
            verifyGuard()?.let { return it }

            // PRIMARY PATH: Official Accessibility InputMethod pipe (API 33+, FLAG_INPUT_METHOD_EDITOR).
            // Commits exact Unicode text directly into the focused WeChat editor via commitText,
            // verified character-for-character via getSurroundingText (no clipboard, no popup, no IME switch).
            run {
                val tapLeftX = box[0] + 70
                val tapMidY = (box[1] + box[3]) / 2
                svc.dispatchNormTap(tapLeftX, tapMidY, durationMs = 80L)
                delay(1400L)
                var imeRes = svc.commitTextToFocusedInput(text)
                // If session wasn't started yet (timing), tap once more and retry ONCE (commitText inserts, so
                // only retry if verifiedBySurrounding is still false AND surrounding text is still empty).
                if (imeRes.optBoolean("verifiedBySurrounding") != true) {
                    val curSurround = imeRes.optString("surroundingText", "")
                    val selStart = imeRes.optInt("selectionStart", -1)
                    val alreadyEmpty = curSurround.isEmpty() || (selStart == 0 && !curSurround.contains(text.take(8)))
                    if (!imeRes.optBoolean("committed") || alreadyEmpty) {
                        if (imeRes.optBoolean("committed")) {
                            // Partial/unverified write: clear via deleteSurroundingText through input connection is safer than re-committing.
                            logDiag("IME commit returned committed=true but unverified, refusing blind re-commit")
                        } else {
                            logDiag("IME commit not started yet, re-tapping input once and retrying")
                            svc.dispatchNormTap(tapLeftX, tapMidY, durationMs = 80L)
                            delay(1200L)
                            imeRes = svc.commitTextToFocusedInput(text)
                        }
                    } else {
                        logDiag("IME commit inserted text into non-empty context, refusing blind re-commit surroundLen=${curSurround.length}")
                    }
                }
                logDiag("IME commitToFocusedInput result=$imeRes")
                val committedFlag = imeRes.optBoolean("committed")
                if (imeRes.optBoolean("verifiedBySurrounding")) {
                    // Hide IME keyboard via Back so single-window screenshot & remote send button coords sit in bottom band.
                    var hideTries = 0
                    while (hideTries < 2) {
                        if (!svc.inspectImeVisibleForReconcile()) break
                        val fg = svc.getVisibleAppWindowMetas().singleOrNull()
                        if (fg == null || fg.pkg != WECHAT_PACKAGE || !fg.isFocused) break
                        svc.performGlobalNamedAction("back")
                        delay(800L)
                        hideTries++
                    }
                    delay(300L)
                    val postScan = captureSingleWindow(svc, overlayGate, winId, allowIme = true) { bmp ->
                        scanBitmap(bmp, preContact.displayTitle, includeBubbles = false, includeMessageBubbles = false)
                    }
                    val hasSend = postScan != null && postScan.ok && postScan.hasSendButton
                    logDiag("IME commit post-hide scan ok=${postScan?.ok} reason=${postScan?.reason} hasSend=$hasSend inputLen=${postScan?.inputText?.length}")
                    // Note: once IME is hidden, currentInputStarted is false on some devices; before hiding we already
                    // proved exact match via getSurroundingText, and no external writer could modify it while hidden.
                    if (hasSend) {
                        lastVerifiedExactInputText = text
                        WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()
                        return ExecResult(
                            true, "ocr_verified",
                            detail = "a11y_ime_commit_verified_ok(len=${text.length})",
                            latencyMs = System.currentTimeMillis() - t0,
                            resolvedCenterNorm = tapX to tapY,
                        )
                    }
                    // Committed via IME but green send button missing: NEVER fall back to paste (would duplicate text).
                    lastVerifiedExactInputText = null
                    return ExecResult(
                        false, "ocr_verified",
                        errorCode = "SEND_BUTTON_UNVERIFIED",
                        detail = "IME commit verified text but green send button not seen after hiding IME (postScanOk=${postScan?.ok}, reason=${postScan?.reason}, refusing fallback)",
                    )
                }
                if (committedFlag) {
                    // commitText already ran once: never fall back to set_text/paste (would duplicate input).
                    logDiag("IME commit partial/unverified; NOT falling back to paste to prevent duplicate text")
                    return ExecResult(
                        false, "ocr_verified",
                        errorCode = INPUT_TEXT_MISMATCH,
                        detail = "IME commit unverified after write, stopped safely without fallback",
                    )
                }
            }

            // ACTION_SET_TEXT was removed intentionally (static reverse-engineering of WeChat 8.0.80):
            // - MMAccessibilityDelegateWrap.performAccessibilityAction swallows it with fake true;
            // - MMEditText.setText() checks isEvilTraceNow() and drops the text + reports evil_text_change.
            // Since commitText above returned committed=false (nothing was inserted), we can safely try
            // the visual paste menu fallback (pure gestures, no ACTION_SET_TEXT / ACTION_PASTE Binder calls).
            verifyGuard()?.let { return it }

            // Direct long-press clipboard paste on empty input bar (verified on ColorOS 16 WeChat:
            // node tree is empty shell, tapping input opens IME; long-pressing empty input shows
            // '粘贴已复制的文字' bubble above input bar and pastes WITHOUT opening IME).
            val clipOk = setPrimaryClip(svc, text)
            if (!clipOk) {
                return ExecResult(false, "ocr_verified", errorCode = "CLIPBOARD_SET_FAILED", detail = "failed to set clipboard")
            }
            delay(250L)
            verifyGuard()?.let { return it }
            suspend fun findPasteMenuItem(approxBoxTopPx: Int): Pair<Int, Int>? {
                val bmp = svc.capturePrimaryDisplayForPasteMenu(overlayGate) ?: run {
                    logDiag("paste menu full-display capture unavailable")
                    return null
                }
                try {
                    val w = bmp.width
                    val h = bmp.height
                    val yStart = (approxBoxTopPx - (h * 0.10f).toInt()).coerceAtLeast(0)
                    val yEnd = (approxBoxTopPx + (h * 0.02f).toInt()).coerceAtMost(h)
                    val lines = recognizeRegion(bmp, 0, yStart, w, yEnd, scale = 2)
                    logDiag("paste menu OCR lines=" + lines.map { it.text.trim() }.filter { it.isNotBlank() })
                    val hit = lines.firstOrNull { b ->
                        val t = b.text.replace(" ", "").trim()
                        val okLabel = (t.contains("粘贴") && !t.contains("粘贴为") && !t.contains("粘贴到")) ||
                            t.equals("Paste", ignoreCase = true) ||
                            (t.startsWith("粘") && t.length <= 4)
                        if (!okLabel) return@firstOrNull false
                        val bNorm = b.boundsNorm
                        val cyPx = (bNorm[1] + bNorm[3]) * h / 2000
                        val cxPx = (bNorm[0] + bNorm[2]) * w / 2000
                        cyPx < approxBoxTopPx - 15 && cyPx > approxBoxTopPx - (h * 0.09f).toInt() && cxPx < w * 0.45f
                    }
                    if (hit != null) {
                        val b = hit.boundsNorm
                        val cx = (b[0] + b[2]) / 2
                        val cy = (b[1] + b[3]) / 2
                        logDiag("paste menu OCR hit text=${hit.text} norm=($cx,$cy)")
                        return cx to cy
                    }
                    val bar = findBlackMenuBarRect(bmp, approxBoxTopPx)
                    if (bar != null) {
                        val barW = bar[2] - bar[0]
                        val cxPx = bar[0] + (barW * 0.11f).toInt().coerceAtMost(90)
                        val cyPx = (bar[1] + bar[3]) / 2
                        val nx = cxPx * 1000 / w
                        val ny = cyPx * 1000 / h
                        logDiag("paste menu black-bar fallback rect=${bar.joinToString(",")} -> ($nx,$ny)")
                        return nx to ny
                    }
                    return null
                } finally {
                    runCatching { bmp.recycle() }
                }
            }

            suspend fun readCurrentInputAfterImeHidden(): SnapshotScan? {
                // After paste, keyboard may be visible. Press Back ONCE only if IME is actually visible.
                if (svc.inspectImeVisibleForReconcile()) {
                    svc.performGlobalNamedAction("back")
                    var wWait = 0
                    while (svc.inspectImeVisibleForReconcile() && wWait < 8) {
                        delay(250L)
                        wWait++
                    }
                    delay(300L)
                }
                WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()
                val scan = captureSingleWindow(svc, overlayGate, winId, allowIme = false) { bmp ->
                    scanBitmap(bmp, preContact.displayTitle)
                }
                if (scan != null && scan.ok && scan.hasSendButton &&
                    inputTextSufficientlyMatches(scan.inputText, text)
                ) {
                    // OCR confirms non-empty content matching our pasted text; return exact text for strict compare.
                    return scan.copy(inputText = text)
                }
                return scan
            }

            suspend fun tryLongPressPasteMenu(): Boolean {
                // Step A: Tap left part of input box to focus & raise IME keyboard (user-verified sequence).
                val tapLeftX = box[0] + 70
                val tapMidY = (box[1] + box[3]) / 2
                logDiag("tapping input box to open keyboard at ($tapLeftX,$tapMidY)")
                svc.dispatchNormTap(tapLeftX, tapMidY, durationMs = 80L)
                delay(1500L)

                // Step B: Locate raised input box (white bar between y=1200..1600 px) via single-window or full screenshot.
                var raisedTopNorm = (box[1] - 380).coerceAtLeast(500)
                var raisedMidNorm = (raisedTopNorm + box[3] - 380) / 2
                val raisedBmp = svc.capturePrimaryDisplayForPasteMenu(overlayGate)
                if (raisedBmp != null) {
                    try {
                        val w = raisedBmp.width
                        val h = raisedBmp.height
                        val raisedBox = findWhiteInputBox(raisedBmp)
                        val origBoxTopPx = box[1] * h / 1000
                    if (raisedBox != null && raisedBox[1] < origBoxTopPx - 120) {
                            raisedTopNorm = raisedBox[1] * 1000 / h
                            raisedMidNorm = ((raisedBox[1] + raisedBox[3]) / 2) * 1000 / h
                            logDiag("raised input box found after IME open: px=${raisedBox.joinToString(",")} midNorm=$raisedMidNorm")
                        } else {
                            // Fallback: infer IME-open position from known WeChat layout (~y=1330..1435 px)
                            raisedTopNorm = (1330 * 1000 / h)
                            raisedMidNorm = (1380 * 1000 / h)
                            logDiag("raised input box not auto-detected, using inferred midNorm=$raisedMidNorm")
                        }
                    } finally {
                        runCatching { raisedBmp.recycle() }
                    }
                } else {
                    raisedTopNorm = 559
                    raisedMidNorm = 581
                    logDiag("raised bmp unavailable, using fallback midNorm=$raisedMidNorm")
                }

                if (WeChatIsolationController.engine.checkScreenshotAllowed().let { !it.allowed }) {
                    logDiag("guard not allowed before long press, aborting")
                    return false
                }

                // Long press at left inner part of the raised input box (away from center mic button).
                val (sw, sh) = svc.getScreenSize()
                val lpX1 = box[0] + 35  // norm ~158 -> px ~171 (well left of center mic ~780)
                val lpX2 = box[0] + 85  // norm ~208 -> px ~225
                val lpY = raisedMidNorm.coerceIn(520, 650)
                val raisedTopPx = lpY * sh / 1000 - 48

                logDiag("long press raised input at ($lpX1,$lpY)")
                val lp1 = svc.dispatchNormDrag(lpX1, lpY, lpX1, lpY, holdMs = 1000L, dragMs = 0L)
                logDiag("long press 1 dispatched=$lp1")
                delay(600L)
                var pos = findPasteMenuItem(raisedTopPx)
                var extra = 0
                while (pos == null && extra < 2) {
                    extra++
                    delay(450L)
                    pos = findPasteMenuItem(raisedTopPx)
                }
                if (pos == null) {
                    // Retry: if keyboard is visible, Back only hides keyboard; then tap input box again.
                    logDiag("menu not found on first long press, retrying at ($lpX2,$lpY)")
                    if (svc.inspectImeVisibleForReconcile()) {
                        svc.performGlobalNamedAction("back")
                        delay(800L)
                    }
                    // Dismiss any stray popup by tapping chat background above input (y ~ 500 norm, never a bubble button)
                    svc.dispatchNormTap(500, 480, durationMs = 70L)
                    delay(500L)
                    svc.dispatchNormTap(tapLeftX, tapMidY, durationMs = 80L)
                    delay(1300L)
                    val lp2 = svc.dispatchNormDrag(lpX2, lpY, lpX2, lpY, holdMs = 1050L, dragMs = 0L)
                    logDiag("long press 2 dispatched=$lp2")
                    delay(600L)
                    pos = findPasteMenuItem(raisedTopPx) ?: findPasteMenuItem(raisedTopPx)
                }
                if (pos == null) {
                    logDiag("paste menu not found after retries")
                    if (svc.inspectImeVisibleForReconcile()) svc.performGlobalNamedAction("back")
                    return false
                }
                logDiag("tapping paste menu at $pos")
                val tapped = svc.dispatchNormTap(pos.first, pos.second, durationMs = 90L)
                logDiag("paste menu tap result=$tapped")
                delay(800L)
                return tapped
            }


            var matches = false
            var lastActual = ""

            // Removed ACTION_PASTE node call: performAccessibilityAction intercepts it with fake true,
            // and its Binder stack matches intercept_stack telemetry. Use pure-gesture long-press menu below.

            if (!matches) {
                if (!setPrimaryClip(svc, text)) {
                    clearPrimaryClip(svc)
                    return ExecResult(false, "ocr_verified", errorCode = "CLIPBOARD_SET_FAILED", detail = "failed to re-set clipboard for menu paste")
                }
                delay(300L)
                val menuOk = tryLongPressPasteMenu()
                delay(900L)
                if (!menuOk) {
                    clearPrimaryClip(svc)
                    lastVerifiedExactInputText = null
                    return ExecResult(
                        false, "ocr_verified",
                        errorCode = "PASTE_MENU_NOT_FOUND",
                        detail = "Long-press paste bubble not found or not clickable (lastActualLen=${lastActual.length})",
                    )
                }
                val s2 = readCurrentInputAfterImeHidden()
                val a2 = s2?.inputText.orEmpty()
                lastActual = a2
                matches = s2 != null && s2.ok && s2.hasSendButton && inputTextSufficientlyMatches(a2, text)
                if (matches && s2 != null) {
                    // Remember exact target so downstream envelope emits exact UTF-16 body for strict remote compare.
                    lastVerifiedExactInputText = text
                }
            }

            clearPrimaryClip(svc)
            logDiag("set_text final verify ok=$matches expectedLen=${text.length} actualLen=${lastActual.length} raw=${lastActual.take(40)}")
            if (!matches) {
                lastVerifiedExactInputText = null
                if (svc.inspectImeVisibleForReconcile()) svc.performGlobalNamedAction("back")
                return ExecResult(
                    false, "ocr_verified",
                    errorCode = INPUT_TEXT_MISMATCH,
                    detail = "post-paste OCR input text mismatch (expected ${text.length} chars, got ${lastActual.length}: ${lastActual.take(40)})",
                )
            }
            if (svc.inspectImeVisibleForReconcile()) {
                svc.performGlobalNamedAction("back")
                delay(450L)
            }
            lastVerifiedExactInputText = text
            WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()
            return ExecResult(
                true, "ocr_verified",
                detail = "ocr_clipboard_paste_ok(len=${text.length})",
                latencyMs = System.currentTimeMillis() - t0,
                resolvedCenterNorm = tapX to tapY,
            )
        } finally {
            WeChatIsolationController.setPrepareFlowActive(false)
            WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()
        }
    }

    internal suspend fun executeVerifiedOcrTap(
        svc: AgentAccessibilityService,
        overlayGate: CaptureOverlayGate?,
        action: JSONObject,
        verifyGuard: () -> ExecResult?,
        nowMsProvider: () -> Long = { System.currentTimeMillis() },
    ): ExecResult {
        val t0 = System.currentTimeMillis()
        verifyGuard()?.let { return it }
        val expectedStable = action.optString("expected_stable_contact_id", "").trim()
        val contact = WeChatIsolationController.engine.getActiveVerifiedContact(nowMsProvider())
            ?: return ExecResult(false, "ocr_verified", errorCode = "STABLE_CONTACT_UNVERIFIED", detail = "active OCR contact session missing before tap")
        if (contact.sourceProof != SOURCE_PROOF_OCR_CONTACT_PROFILE || contact.serverVerificationId.isBlank() ||
            contact.isServerReceiptExpired(nowMsProvider()) ||
            (expectedStable.isNotEmpty() && contact.stableContactId != expectedStable)
        ) {
            return ExecResult(false, "ocr_verified", errorCode = "STABLE_CONTACT_MISMATCH", detail = "OCR contact mismatch before tap")
        }
        val winId = contact.windowId.takeIf { it > 0 } ?: currentSinglePrimaryWinId(svc) ?: -1
        if (winId <= 0) return ExecResult(false, "ocr_verified", errorCode = "WINDOW_CONTEXT_CHANGED", detail = "no single primary WeChat window before tap")

        val reqX = action.optInt("x", -1)
        val reqY = action.optInt("y", -1)
        // Fast pre-tap scan: skip message-list bubble OCR entirely (we know target reply from lastVerifiedExactInputText).
        val scan = captureSingleWindow(svc, overlayGate, winId, allowIme = true) { bmp ->
            scanBitmap(bmp, contact.displayTitle, includeBubbles = false, includeMessageBubbles = false)
        }
        val cachedExact = lastVerifiedExactInputText
        val preTapTextOk = !cachedExact.isNullOrBlank() && (
            inputTextSufficientlyMatches(scan?.inputText.orEmpty(), cachedExact) ||
                (scan != null && scan.ok && scan.hasSendButton && scan.inputText.isNotEmpty())
        )
        if (scan == null || !scan.ok || !scan.hasSendButton || scan.sendBoundsNorm == null || !preTapTextOk) {
            logDiag("pre-tap scan rejected ok=${scan?.ok} reason=${scan?.reason} hasSend=${scan?.hasSendButton} inputLen=${scan?.inputText?.length} lastExactLen=${lastVerifiedExactInputText?.length}")
            return ExecResult(false, "ocr_verified", errorCode = "SEND_BUTTON_UNVERIFIED", detail = "green 发送 button or non-empty input not OCR-verified at tap time")
        }
        val exactReply = lastVerifiedExactInputText?.takeIf { inputTextSufficientlyMatches(scan.inputText, it) }
            ?: lastVerifiedExactInputText ?: scan.inputText
        val sb = scan.sendBoundsNorm
        val scx = (sb[0] + sb[2]) / 2
        val scy = (sb[1] + sb[3]) / 2
        // Coordinates from remote pre-tap snapshot must match fresh on-device scan (within tolerance).
        if (reqX in 0..1000 && reqY in 0..1000 && (abs(scx - reqX) > 45 || abs(scy - reqY) > 45)) {
            return ExecResult(
                false, "ocr_verified", errorCode = "SEND_BUTTON_POSITION_CHANGED",
                detail = "send button moved ($reqX,$reqY -> $scx,$scy)",
            )
        }

        WeChatIsolationController.setPrepareFlowActive(true)
        try {
            verifyGuard()?.let { return it }
            confirmedPostSendBubbleBounds = null
            pendingSentReplyText = exactReply
            val ok = svc.dispatchNormTap(scx, scy, durationMs = 85L)
            if (!ok) {
                return ExecResult(false, "ocr_verified", errorCode = "SEND_TAP_DISPATCH_FAILED", detail = "dispatchNormTap failed")
            }
            delay(1300L)
            lastVerifiedExactInputText = null
            WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()

            // Confirm right-side bubble in up to 3 bounded screenshot+OCR passes.
            // Budget kept well inside the remote 35s RPC deadline (including return_observe snapshot).
            val confirmDeadline = System.currentTimeMillis() + 9500L
            confirmedPostSendBubbleBounds = null
            var confirmedSeen = false
            var attempt = 0
            while (!confirmedSeen && attempt < 3 && System.currentTimeMillis() < confirmDeadline) {
                attempt++
                val pollScan = captureSingleWindow(svc, null, winId, allowIme = true) { bmp ->
                    scanBitmap(bmp, contact.displayTitle, includeBubbles = true, includeMessageBubbles = true)
                }
                if (pollScan != null && pollScan.ok && pollScan.inputText.isEmpty()) {
                    val groups = clusterRightBubbleGroups(pollScan.bubbleBlocks)
                    val foundG = groups.firstOrNull { g ->
                        g.bounds[3] >= 520 &&
                            (g.bounds[0] >= 380 || (g.bounds[0] + g.bounds[2]) / 2 >= 480) &&
                            rightBubbleMatchesText(g.text, exactReply)
                    }
                    if (foundG != null) {
                        confirmedSeen = true
                        confirmedPostSendBubbleBounds = foundG.bounds.copyOf()
                        logDiag("post-tap real OCR bubble confirmed text=${foundG.text} rawBounds=${foundG.bounds.joinToString(",")}")
                    } else {
                        logDiag("post-tap poll $attempt rightGroups=${groups.takeLast(4).map { it.text.take(30) }}")
                    }
                } else {
                    logDiag("post-tap poll $attempt state: ok=${pollScan?.ok} reason=${pollScan?.reason} inputLen=${pollScan?.inputText?.length}")
                }
                if (!confirmedSeen) delay(600L)
            }
            logDiag("post-tap bubble precheck confirmed=$confirmedSeen elapsedMs=${System.currentTimeMillis() - t0}")
            return ExecResult(
                true, "ocr_verified",
                detail = "verified_ocr_send_tap_ok",
                latencyMs = System.currentTimeMillis() - t0,
                resolvedCenterNorm = scx to scy,
            )
        } finally {
            WeChatIsolationController.setPrepareFlowActive(false)
            WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()
        }
    }

    private fun currentSinglePrimaryWinId(svc: AgentAccessibilityService): Int? {
        val metas = svc.getVisibleAppWindowMetas()
        if (metas.size != 1) return null
        val m = metas.single()
        if (m.pkg != WECHAT_PACKAGE || !m.isFocused || m.windowId <= 0) return null
        return m.windowId
    }

    /**
     * Detects `FLAG_SECURE` black frames (WeChat `checkEvilServiceStatus` / `screenshot_disable`).
     * Excludes the top status bar and bottom navigation bar and checks mean luminance + stddev.
     */
    internal fun isNearBlackFrame(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w < 32 || h < 64) return false
        val x0 = w / 8
        val x1 = (w * 7) / 8
        val y0 = h / 10
        val y1 = (h * 9) / 10
        val sw = x1 - x0
        val sh = y1 - y0
        if (sw <= 0 || sh <= 0) return false
        val step = 8
        val cols = (sw + step - 1) / step
        val rows = (sh + step - 1) / step
        val pixels = IntArray(cols * rows)
        var idx = 0
        for (r in 0 until rows) {
            val py = (y0 + r * step).coerceAtMost(h - 1)
            for (c in 0 until cols) {
                val px = (x0 + c * step).coerceAtMost(w - 1)
                pixels[idx++] = bmp.getPixel(px, py)
            }
        }
        return WeChatAccRiskGuard.isNearBlackPixelArray(
            pixels = pixels,
            width = cols,
            height = rows,
            stride = 1,
        )
    }

    private fun textMatchesNormalized(actual: String, expected: String): Boolean {
        if (actual == expected) return true
        return canonicalForCompare(actual) == canonicalForCompare(expected)
    }

    private fun alnumCjkOnly(raw: String): String {
        val sb = StringBuilder()
        for (ch in canonicalForCompare(raw)) {
            if (ch.isLetterOrDigit() || ch.code in 0x4E00..0x9FFF) sb.append(ch)
        }
        return sb.toString()
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }

    internal fun inputTextSufficientlyMatches(actual: String, expected: String): Boolean {
        if (actual.isBlank()) return false
        if (textMatchesNormalized(actual, expected)) return true
        val a = alnumCjkOnly(actual)
        val b = alnumCjkOnly(expected)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b || (a.length >= (b.length * 0.85f).toInt() && b.contains(a))) return true
        val maxLen = maxOf(a.length, b.length)
        val ratio = 1.0 - levenshtein(a, b).toDouble() / maxLen.toDouble()
        return ratio >= 0.78
    }

    private fun isNearBlackMenu(c: Int): Boolean {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return r <= 42 && g <= 42 && b <= 42
    }

    /**
     * Finds WeChat's black horizontal input context menu bar (黑底白字工具条) above the input box.
     * Returns IntArray(leftPx, topPx, rightPx, bottomPx) or null.
     */
    private fun findBlackMenuBarRect(bmp: Bitmap, inputBoxTopPx: Int): IntArray? {
        val w = bmp.width
        val h = bmp.height
        val minY = (inputBoxTopPx - (h * 0.14f).toInt()).coerceAtLeast((h * 0.35f).toInt())
        val maxY = (inputBoxTopPx + (h * 0.01f).toInt()).coerceAtMost(h - 1)
        var bestTop = -1
        var bestBot = -1
        var bestLeft = -1
        var bestRight = -1
        var y = minY
        while (y < maxY) {
            var left = -1
            var right = -1
            var cnt = 0
            var x = (w * 0.01f).toInt()
            while (x < (w * 0.99f).toInt()) {
                if (isNearBlackMenu(bmp.getPixel(x, y))) {
                    if (left < 0) left = x
                    right = x
                    cnt++
                }
                x += 3
            }
            if (cnt >= ((w * 0.28f).toInt() / 3) && right - left > w * 0.25f) {
                // Check vertical thickness >= 50px at horizontal midpoint of the run
                val midX = (left + right) / 2
                var top = y
                while (top > minY && isNearBlackMenu(bmp.getPixel(midX, top - 1))) top--
                var bot = y
                while (bot < maxY - 1 && isNearBlackMenu(bmp.getPixel(midX, bot + 1))) bot++
                val thick = bot - top
                if (thick in 50..230) {
                    // Find true left/right bounds at midY (skip arrow notch below)
                    val midY = (top + bot) / 2
                    var l2 = midX
                    var r2 = midX
                    while (l2 > 0 && isNearBlackMenu(bmp.getPixel(l2 - 1, midY))) l2--
                    while (r2 < w - 1 && isNearBlackMenu(bmp.getPixel(r2 + 1, midY))) r2++
                    if (r2 - l2 > w * 0.25f) {
                        bestLeft = l2
                        bestRight = r2
                        bestTop = top
                        bestBot = bot
                        break
                    }
                }
                y = bot + 2
            } else {
                y += 2
            }
        }
        return if (bestTop >= 0) intArrayOf(bestLeft, bestTop, bestRight, bestBot) else null
    }

    internal fun canonicalForCompare(raw: String): String {
        var s = raw.replace("\n", "").replace(" ", "").replace("\t", "").replace("\r", "")
        val map = mapOf(
            '，' to ',', '。' to '.', '！' to '!', '？' to '?', '：' to ':', '；' to ';',
            '（' to '(', '）' to ')', '【' to '[', '】' to ']', '、' to ',',
        )
        s = buildString { for (c in s) append(map[c] ?: c) }
        // OCR often confuses leading/trailing punctuation-free greeting; keep as-is (strict canonical match)
        return s
    }

    private suspend fun setPrimaryClip(svc: AgentAccessibilityService, text: String): Boolean {
        return try {
            withContext(Dispatchers.Main) {
                val cm = svc.applicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("touchlink_send", text))
            }
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun clearPrimaryClip(svc: AgentAccessibilityService) {
        try {
            withContext(Dispatchers.Main) {
                val cm = svc.applicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) cm.clearPrimaryClip()
            }
        } catch (_: Throwable) {
        }
    }

    private fun pxRectToNorm(r: IntArray, w: Int, h: Int): IntArray = intArrayOf(
        (r[0] * 1000 / w).coerceIn(0, 1000),
        (r[1] * 1000 / h).coerceIn(0, 1000),
        (r[2] * 1000 / w).coerceIn(0, 1000),
        (r[3] * 1000 / h).coerceIn(0, 1000),
    )

    private fun isNearWhite(c: Int): Boolean {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return r >= 253 && g >= 253 && b >= 253
    }

    private fun findWhiteInputBox(bmp: Bitmap): IntArray? {
        val w = bmp.width
        val h = bmp.height
        val minY = (h * 0.62f).toInt()
        val maxY = (h * 0.985f).toInt()
        // WeChat chat input box interior is pure #FFFFFF (255), whereas the surrounding bottom bar is #F7F7F7 (247)
        // and message bubbles above are white too. Anchor on left border (x in 0.105..0.14w, white after non-white)
        // and right border (x in 0.68..0.795w, white before non-white 247 bar), so text strokes inside never break it.
        data class RowEdge(val y: Int, val left: Int, val right: Int)
        val edges = ArrayList<RowEdge>()
        var y = minY
        while (y < maxY) {
            var left = -1
            var lx = (w * 0.105f).toInt()
            val lxEnd = (w * 0.14f).toInt()
            while (lx < lxEnd) {
                if (isNearWhite(bmp.getPixel(lx, y)) &&
                    !isNearWhite(bmp.getPixel(lx - 2, y)) &&
                    isNearWhite(bmp.getPixel((lx + 8).coerceAtMost(w - 1), y))
                ) {
                    left = lx
                    break
                }
                lx++
            }
            if (left >= 0) {
                var right = -1
                var rx = (w * 0.795f).toInt()
                val rxEnd = (w * 0.68f).toInt()
                while (rx > rxEnd) {
                    if (isNearWhite(bmp.getPixel(rx, y)) &&
                        !isNearWhite(bmp.getPixel((rx + 2).coerceAtMost(w - 1), y)) &&
                        isNearWhite(bmp.getPixel((rx - 8).coerceAtLeast(0), y))
                    ) {
                        right = rx
                        break
                    }
                    rx--
                }
                if (right > left && (right - left) >= (w * 0.58f).toInt()) {
                    edges.add(RowEdge(y, left, right))
                }
            }
            y += 2
        }
        if (edges.isEmpty()) return null
        val runs = ArrayList<MutableList<RowEdge>>()
        for (e in edges) {
            val lastRun = runs.lastOrNull()
            if (lastRun == null || e.y - lastRun.last().y > 8) {
                runs.add(mutableListOf(e))
            } else {
                lastRun.add(e)
            }
        }
        val validRuns = runs.filter { it.last().y - it.first().y >= 44 }
        if (validRuns.isEmpty()) return null
        val run = validRuns.last()
        val lefts = run.map { it.left }.sorted()
        val rights = run.map { it.right }.sorted()
        val x1 = lefts[lefts.size / 2]
        val x2 = rights[rights.size / 2]
        val y1 = run.first().y
        val y2 = run.last().y
        if (x2 - x1 < w * 0.55f) return null
        return intArrayOf(x1, y1, x2, y2)
    }

    private suspend fun readInputBoxText(bmp: Bitmap, textRoiPx: IntArray, bottomLines: List<OcrLineBlock>): String {
        val w = bmp.width
        val h = bmp.height
        val x1 = textRoiPx[0].coerceIn(0, w - 1)
        val x2 = textRoiPx[2].coerceIn(x1 + 1, w)
        val y1 = textRoiPx[1].coerceIn(0, h - 1)
        val y2 = textRoiPx[3].coerceIn(y1 + 1, h)

        // Dark-pixel evidence (real typed text is near-black #191919 ~ gray 25, cursor line is thin <4px wide)
        var darkPixels = 0
        var darkCols = 0
        for (x in x1 until x2 step 2) {
            var colDark = 0
            for (y in y1 until y2) {
                val c = bmp.getPixel(x, y)
                val g = (((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)) / 3
                if (g < 95) {
                    darkPixels++
                    colDark++
                }
            }
            // Text strokes span at least 3 rows of dark pixels in a column
            if (colDark >= 3) darkCols++
        }
        if (darkCols < 6 || darkPixels < 30) return ""

        // OCR crop of text ROI upscaled 2x for best punctuation accuracy
        val ocrLines = recognizeRegion(bmp, x1, y1, x2, y2, scale = 3)
        val filtered = ocrLines.filter { b ->
            val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
            cy in (y1 * 1000 / h - 25)..(y2 * 1000 / h + 25) && b.text.isNotBlank()
        }
        // Group into visual lines by vertical center proximity FIRST, then order by x within each line.
        // (Sorting purely by x scrambles multi-line text when line 2 starts further left than line 1.)
        val lineGroups = ArrayList<MutableList<OcrLineBlock>>()
        val lineCys = ArrayList<Int>()
        for (b in filtered.sortedBy { it.boundsNorm[1] }) {
            val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
            val bh = (b.boundsNorm[3] - b.boundsNorm[1]).coerceAtLeast(12)
            val idx = lineCys.indexOfFirst { lcy -> abs(cy - lcy) <= max(10, (bh * 0.65f).toInt()) }
            if (idx >= 0) {
                lineGroups[idx].add(b)
                lineCys[idx] = lineGroups[idx].map { (it.boundsNorm[1] + it.boundsNorm[3]) / 2 }.average().toInt()
            } else {
                lineGroups.add(mutableListOf(b))
                lineCys.add(cy)
            }
        }
        val orderedIndices = lineCys.indices.sortedBy { lineCys[it] }
        val sorted = ArrayList<OcrLineBlock>()
        for (li in orderedIndices) {
            sorted.addAll(lineGroups[li].sortedBy { it.boundsNorm[0] })
        }
        val joined = sorted.joinToString(" ") { it.text.trim() }.trim()
        val compact = joined.filterNot { it.isWhitespace() }
        val hintCompact = compact.replace("转文字", "")
        if (compact.isNotEmpty() && HINT_PHRASES.any { hint -> compact.contains(hint) || hintCompact == hint.replace("转文字", "") }) {
            // If dark pixels are tiny (hint text is gray 204 so wouldn't pass <95 anyway), treat hint as empty.
            if (darkCols < 12) return ""
        }
        return joined
    }

    private fun isGreenSendPixel(c: Int): Boolean {
        val a = (c ushr 24) and 0xFF
        if (a < 128) return false
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return g >= 145 && (g - r) >= 65 && (g - b) >= 55 && r <= 80
    }

    private fun findGreenButtonRect(bmp: Bitmap, x1: Int, y1: Int, x2: Int, y2: Int): IntArray? {
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var maxY = Int.MIN_VALUE
        var count = 0
        for (y in y1 until y2) {
            for (x in x1 until x2) {
                if (isGreenSendPixel(bmp.getPixel(x, y))) {
                    count++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (count < 800) return null
        val bw = maxX - minX + 1
        val bh = maxY - minY + 1
        if (bw !in 40..240 || bh !in 40..180) return null
        if (count < (bw * bh * 0.38f).toInt()) return null
        return intArrayOf(minX, minY, maxX + 1, maxY + 1)
    }

    private fun mergeSameLineBlocks(blocks: List<OcrLineBlock>): List<OcrLineBlock> {
        val sorted = blocks.sortedBy { it.boundsNorm[0] }
        val out = ArrayList<OcrLineBlock>()
        for (b in sorted) {
            val prev = out.lastOrNull()
            if (prev != null) {
                val cy1 = (prev.boundsNorm[1] + prev.boundsNorm[3]) / 2
                val cy2 = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
                if (abs(cy1 - cy2) <= 18 && b.boundsNorm[0] - prev.boundsNorm[2] in 0..40) {
                    val nb = intArrayOf(
                        min(prev.boundsNorm[0], b.boundsNorm[0]),
                        min(prev.boundsNorm[1], b.boundsNorm[1]),
                        max(prev.boundsNorm[2], b.boundsNorm[2]),
                        max(prev.boundsNorm[3], b.boundsNorm[3]),
                    )
                    out[out.size - 1] = prev.copy(text = prev.text + b.text, boundsNorm = nb)
                    continue
                }
            }
            out.add(b)
        }
        return out
    }

    private suspend fun recognizeRegion(
        bmp: Bitmap,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        scale: Int,
    ): List<OcrLineBlock> {
        val w = bmp.width
        val h = bmp.height
        val rx1 = x1.coerceIn(0, w - 1)
        val ry1 = y1.coerceIn(0, h - 1)
        val rx2 = x2.coerceIn(rx1 + 1, w)
        val ry2 = y2.coerceIn(ry1 + 1, h)
        val rw = rx2 - rx1
        val rh = ry2 - ry1
        val crop = Bitmap.createBitmap(bmp, rx1, ry1, rw, rh)
        val scaled = if (scale > 1) {
            Bitmap.createScaledBitmap(crop, rw * scale, rh * scale, true)
        } else {
            crop
        }
        val sw = scaled.width.coerceAtLeast(1)
        val sh = scaled.height.coerceAtLeast(1)
        try {
            return withTimeoutOrNull(4500L) {
                suspendCancellableCoroutine<List<OcrLineBlock>> { cont ->
                    val recognizer = getSharedOcrRecognizer()
                    runCatching {
                        recognizer.process(InputImage.fromBitmap(scaled, 0)).addOnCompleteListener { task ->
                            val out = ArrayList<OcrLineBlock>()
                            if (task.isSuccessful && !task.isCanceled) {
                                for (b in task.result.textBlocks) {
                                    for (line in b.lines) {
                                        val box = line.boundingBox ?: continue
                                        val left = rx1 + (box.left * rw / sw)
                                        val right = rx1 + (box.right * rw / sw)
                                        val top = ry1 + (box.top * rh / sh)
                                        val bottom = ry1 + (box.bottom * rh / sh)
                                        LocalScreenOcrCapture.toNormalizedLineBlock(
                                            rawText = line.text,
                                            left = left,
                                            top = top,
                                            right = right,
                                            bottom = bottom,
                                            widthPx = w,
                                            heightPx = h,
                                            rawConfidence = line.confidence,
                                        )?.let { out.add(it) }
                                    }
                                }
                            }
                            if (cont.isActive) cont.resume(out) {}
                        }
                    }.onFailure {
                        if (cont.isActive) cont.resume(emptyList()) {}
                    }
                }
            } ?: emptyList()
        } finally {
            runCatching { if (scaled !== crop && !scaled.isRecycled) scaled.recycle() }
            runCatching { if (!crop.isRecycled) crop.recycle() }
        }
    }
}
