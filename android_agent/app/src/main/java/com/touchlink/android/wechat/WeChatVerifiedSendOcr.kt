package com.touchlink.android.wechat

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.ImeCommitPolicy
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.exec.ExecResult
import com.touchlink.android.model.BleConnState
import com.touchlink.android.overlay.CaptureOverlayGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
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

    private val VOICE_MODE_PHRASES = listOf(
        "按住说话", "HoldtoTalk",
    )

    internal fun isVoiceModeInputText(raw: String): Boolean {
        val compact = raw.filterNot { it.isWhitespace() }
        if (compact.isEmpty()) return false
        return VOICE_MODE_PHRASES.any { compact.equals(it, ignoreCase = true) }
    }

    private val BLOCKED_SCREEN_KEYWORDS = listOf(
        "选择分身", "应用分身", "微信分身", "多开", "双开", "切换帐号", "切换账号",
        "登录密码", "验证码登录", "紧急联系人", "账号找回", "登录设备",
    )

    private data class CachedSnapshotEntry(
        val stableContactId: String,
        val serverVerificationId: String,
        val windowId: Int,
        val scan: SnapshotScan,
        val capturedAtMs: Long,
    )

    private const val PRE_INPUT_CACHE_TTL_MS = 2_500L
    private const val PRE_TAP_CACHE_TTL_MS = 2_200L

    private val sendStateLock = Any()

    @Volatile
    private var lastVerifiedExactInput: VerifiedSendOcrPolicy.ExactInputCache? = null

    @Volatile
    private var pendingPostSend: VerifiedSendOcrPolicy.PendingPostSendVerification? = null

    @Volatile
    private var confirmedBubbleCredential: VerifiedSendOcrPolicy.ConfirmedBubbleCredential? = null

    @Volatile
    private var lastPreInputScanCache: CachedSnapshotEntry? = null

    @Volatile
    private var lastPreTapScanCache: CachedSnapshotEntry? = null

    private fun clearSendInputAndBubbleState() = synchronized(sendStateLock) {
        lastVerifiedExactInput = null
        pendingPostSend = null
        confirmedBubbleCredential = null
        lastPreInputScanCache = null
        lastPreTapScanCache = null
    }

    private fun pruneExpiredSendState(nowMs: Long) = synchronized(sendStateLock) {
        val e = lastVerifiedExactInput
        if (e != null && (nowMs < e.verifiedAtMs || nowMs - e.verifiedAtMs > VerifiedSendOcrPolicy.EXACT_INPUT_TTL_MS)) {
            lastVerifiedExactInput = null
        }
        val pi = lastPreInputScanCache
        if (pi != null && (nowMs < pi.capturedAtMs || nowMs - pi.capturedAtMs > PRE_INPUT_CACHE_TTL_MS)) {
            lastPreInputScanCache = null
        }
        val pt = lastPreTapScanCache
        if (pt != null && (nowMs < pt.capturedAtMs || nowMs - pt.capturedAtMs > PRE_TAP_CACHE_TTL_MS)) {
            lastPreTapScanCache = null
        }
        val pend = pendingPostSend
        if (pend != null && (nowMs < pend.createdAtMs || nowMs - pend.createdAtMs > VerifiedSendOcrPolicy.POST_SEND_PENDING_TTL_MS)) {
            pendingPostSend = null
            confirmedBubbleCredential = null
        }
        val cred = confirmedBubbleCredential
        if (cred != null && (nowMs < cred.createdAtMs || nowMs - cred.createdAtMs > VerifiedSendOcrPolicy.CONFIRMED_BUBBLE_TTL_MS)) {
            confirmedBubbleCredential = null
        }
    }

    private fun titleBoundsForEnvelope(raw: IntArray): IntArray {
        val b = raw.copyOf()
        if (b.size != 4) return intArrayOf(180, 45, 420, 90)
        val h = (b[3] - b[1]).coerceIn(24, 70)
        val cy = (b[1] + b[3]) / 2
        val targetCy = cy.coerceIn(45, 100)
        b[1] = (targetCy - h / 2).coerceAtLeast(12)
        b[3] = (b[1] + h).coerceAtMost(124)
        return b
    }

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
        val nowBeforeScan = System.currentTimeMillis()
        pruneExpiredSendState(nowBeforeScan)
        if (!guardDecision.allowed || guardDecision.source != WeChatWindowSource.PRIMARY_VERIFIED ||
            !guardDecision.inAppAccountVerified
        ) return false
        val boundId = WeChatIsolationController.engine.getConfig().boundWechatId.trim()
        if (boundId.isBlank() || guardDecision.observedWechatId.trim() != boundId) return false
        if (expectedWindowId <= 0 || contact.windowId != expectedWindowId) {
            logDiag("reject window/prepare context mismatch win=" + expectedWindowId + " contactWin=" + contact.windowId)
            return false
        }
        if (contact.primaryWechatId != boundId || contact.serverVerificationId.isBlank() ||
            contact.sourceProof != SOURCE_PROOF_OCR_CONTACT_PROFILE || contact.isServerReceiptExpired(nowBeforeScan)
        ) {
            logDiag("reject contact proof incomplete")
            return false
        }
        var envReady = false
        for (attempt in 0..2) {
            val checkNow = System.currentTimeMillis()
            if (contact.isServerReceiptExpired(checkNow)) {
                logDiag("reject contact receipt expired during pre-shot settle")
                return false
            }
            val singleWin = currentSinglePrimaryWinId(svc)
            val prepareBusy = WeChatIsolationController.isPrepareFlowActive()
            if (singleWin == expectedWindowId && !prepareBusy && isPrimaryWindowEnvOk(svc, expectedWindowId, allowIme = true)) {
                envReady = true
                break
            }
            if (attempt < 2) {
                delay(180L)
            } else {
                logDiag("reject transient env not ready win=$expectedWindowId curWin=$singleWin prepareBusy=$prepareBusy")
            }
        }
        if (!envReady) return false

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
            if (WeChatIsolationController.isPrepareFlowActive()) return false
        }

        val activePending = synchronized(sendStateLock) {
            VerifiedSendOcrPolicy.validPendingFor(
                pendingPostSend, contact.stableContactId, contact.serverVerificationId, expectedWindowId, nowBeforeScan, contact,
            )
        }
        val cachedConfirmedBubble = if (activePending != null) {
            synchronized(sendStateLock) {
                VerifiedSendOcrPolicy.validConfirmedBubbleFor(confirmedBubbleCredential, activePending, nowBeforeScan)
            }
        } else {
            null
        }
        val cachedPreTapForEnvelope = if (activePending == null && !svc.inspectImeVisibleForReconcile()) {
            synchronized(sendStateLock) {
                val exact = VerifiedSendOcrPolicy.validExactInputFor(
                    lastVerifiedExactInput, contact.stableContactId, contact.serverVerificationId, expectedWindowId, nowBeforeScan, contact,
                )
                val pt = lastPreTapScanCache
                if (exact != null && pt != null &&
                    pt.stableContactId == contact.stableContactId &&
                    pt.serverVerificationId == contact.serverVerificationId &&
                    pt.windowId == expectedWindowId &&
                    nowBeforeScan >= pt.capturedAtMs && nowBeforeScan - pt.capturedAtMs <= PRE_TAP_CACHE_TTL_MS &&
                    pt.scan.ok && pt.scan.inputGeometry != null && pt.scan.hasSendButton && pt.scan.sendBoundsNorm != null
                ) {
                    pt.scan
                } else {
                    null
                }
            }
        } else {
            null
        }
        val scan = when {
            cachedConfirmedBubble != null && activePending != null -> {
                logDiag("envelope fast-path: reusing confirmed post-send bubble cache")
                SnapshotScan(
                    ok = true,
                    titleText = contact.displayTitle.trim(),
                    inputGeometry = InputGeometry(
                        boxNorm = intArrayOf(170, 912, 790, 962),
                        textBoundsNorm = intArrayOf(190, 920, 770, 954),
                        imeVisible = false,
                    ),
                    inputText = "",
                    hasSendButton = false,
                    sendBoundsNorm = null,
                )
            }
            cachedPreTapForEnvelope != null -> {
                logDiag("envelope fast-path: reusing verified pre-tap scan cache")
                cachedPreTapForEnvelope
            }
            else -> {
                captureSingleWindow(svc, overlayGate, expectedWindowId, allowIme = true) { bmp ->
                    scanBitmap(
                        bmp, contact.displayTitle,
                        includeBubbles = activePending != null,
                        includeMessageBubbles = activePending != null,
                    )
                } ?: run {
                    logDiag("capture failed or env not ok")
                    return false
                }
            }
        }
        if (activePending == null && cachedPreTapForEnvelope == null &&
            scan.ok && scan.inputGeometry != null && scan.inputText.isEmpty()
        ) {
            synchronized(sendStateLock) {
                lastPreInputScanCache = CachedSnapshotEntry(
                    stableContactId = contact.stableContactId,
                    serverVerificationId = contact.serverVerificationId,
                    windowId = expectedWindowId,
                    scan = scan,
                    capturedAtMs = System.currentTimeMillis(),
                )
            }
        }

        val nowMs = System.currentTimeMillis()
        val currentContact = WeChatIsolationController.engine.getActiveVerifiedContact(nowMs)
        val postGuard = WeChatIsolationController.engine.checkScreenshotAllowed(nowMs)
        val curSingleWin = currentSinglePrimaryWinId(svc)
        if (!postGuard.allowed || postGuard.source != WeChatWindowSource.PRIMARY_VERIFIED ||
            !postGuard.inAppAccountVerified || postGuard.observedWechatId.trim() != boundId ||
            !VerifiedSendOcrPolicy.sameSession(contact, currentContact) ||
            contact.windowId != expectedWindowId || curSingleWin != expectedWindowId ||
            WeChatIsolationController.isPrepareFlowActive()
        ) {
            logDiag("post-shot guard/contact/window check failed curWin=$curSingleWin")
            return false
        }
        if (!scan.ok || scan.inputGeometry == null || VerifiedSendOcrPolicy.hasGroupTitleMarker(scan.titleText)) {
            logDiag("scan rejected reason=" + scan.reason)
            return false
        }
        WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()

        val nodes = ArrayList<UiNodeSummary>()
        nodes.add(
            UiNodeSummary(
                id = 9101,
                cls = "android.widget.TextView",
                res = "",
                text = contact.displayTitle.trim().ifBlank { scan.titleText },
                desc = "",
                bounds = titleBoundsForEnvelope(scan.titleBoundsNorm),
                flags = emptyList(),
                src = "ocr",
            ),
        )
        val geom = scan.inputGeometry
        val inputFlags = mutableListOf("editable")
        val effectiveInputText = synchronized(sendStateLock) {
            val cached = VerifiedSendOcrPolicy.validExactInputFor(
                lastVerifiedExactInput, contact.stableContactId, contact.serverVerificationId, expectedWindowId, nowMs, contact,
            )
            when {
                cached != null && VerifiedSendOcrPolicy.inputTextSufficientlyMatches(scan.inputText, cached.text) -> cached.text
                else -> {
                    if (scan.inputText.isEmpty()) lastVerifiedExactInput = null
                    scan.inputText
                }
            }
        }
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
            ),
        )
        if (scan.hasSendButton && scan.sendBoundsNorm != null && scan.inputText.isNotEmpty()) {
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
                ),
            )
        }

        if (activePending != null) {
            var foundBounds: IntArray? = null
            synchronized(sendStateLock) {
                val cachedCred = VerifiedSendOcrPolicy.validConfirmedBubbleFor(
                    confirmedBubbleCredential, activePending, nowMs,
                )
                if (cachedCred != null && scan.inputText.isEmpty()) {
                    foundBounds = cachedCred.boundsNorm.copyOf()
                } else if (scan.bubbleBlocks.isNotEmpty()) {
                    val groups = clusterRightBubbleGroups(scan.bubbleBlocks).map {
                        VerifiedSendOcrPolicy.BubbleGroupView(it.text, it.bounds)
                    }
                    val found = VerifiedSendOcrPolicy.findConfirmedNewBottomBubble(
                        activePending.baselineBottomBounds,
                        activePending.baselineBottomText,
                        activePending.baselineMatchCount,
                        groups,
                        scan.inputText,
                        activePending.replyText,
                    )
                    if (found != null) {
                        foundBounds = found.bounds.copyOf()
                    }
                }
                if (foundBounds != null && scan.inputText.isEmpty()) {
                    pendingPostSend = null
                    confirmedBubbleCredential = null
                    lastVerifiedExactInput = null
                }
            }
            val fb = foundBounds
            if (fb != null && scan.inputText.isEmpty()) {
                WeChatOcrChatNavigator.recordConfirmedReply(contact, activePending.replyText)
                nodes.add(
                    UiNodeSummary(
                        id = 9199,
                        cls = "android.widget.TextView",
                        res = "",
                        text = activePending.replyText,
                        desc = "",
                        bounds = toRemoteWindowBounds(fb),
                        flags = emptyList(),
                        src = "ocr",
                    ),
                )
                logDiag("envelope confirmed NEW bottom bubble bounds=" + fb.joinToString(","))
            } else {
                logDiag("envelope post-send bubble not yet confirmed; reporting unknown safely")
            }
        }

        val arr = JSONArray()
        nodes.forEach { arr.put(it.toJson()) }
        envelope.put("pkg", WECHAT_PACKAGE)
        envelope.remove("android_user_id")
        envelope.remove("user_id")
        envelope.remove("is_clone")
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
            "snapshot ok win=" + expectedWindowId + " title=" + scan.titleText + " inputLen=" + effectiveInputText.length +
                " send=" + scan.hasSendButton + " pending=" + (activePending != null) + " nodes=" + nodes.size,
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

        // OCR top bar (2x for crisp header title) and bottom input region (1x on crisp 1080p+, cropped tightly).
        // Skip full message-list OCR unless bubble confirmation is requested.
        val topBottomPx = (h * 0.135f).toInt().coerceIn(80, h)
        val bottomStartPx = (h * 0.72f).toInt().coerceIn(topBottomPx + 10, h - 1)
        var topLines = recognizeRegion(bmp, 0, 0, w, topBottomPx, scale = 2)
        val bottomLines = recognizeRegion(bmp, 0, bottomStartPx, w, h, scale = 1)
        val allLines = topLines + bottomLines

        if (allLines.any { b -> BLOCKED_SCREEN_KEYWORDS.any { kw -> b.text.contains(kw) } }) {
            return SnapshotScan(false, "blocked_keyword_on_screen")
        }

        // 1. Header title candidates: TextView-like OCR blocks in top strip with norm cy in 30..135, cx in 100..860
        val expectedClean = expectedDisplayName.trim()
        fun extractHeaderCandidates(lines: List<OcrLineBlock>): List<OcrLineBlock> {
            val raw = lines.filter { b ->
                val bNorm = b.boundsNorm
                val cy = (bNorm[1] + bNorm[3]) / 2
                val cx = (bNorm[0] + bNorm[2]) / 2
                val t = b.text.trim()
                cy in 30..135 && cx in 100..860 && t.isNotEmpty() &&
                    !WeChatChatBackfillVerifier.isTopLeftBackUnreadBadge(t, cx) &&
                    t !in setOf("返回", "更多", "Back", "返回聊天") &&
                    !Regex("^\\d{1,2}:\\d{2}$").matches(t)
            }
            return mergeSameLineBlocks(raw)
        }
        fun matchesExpectedTitle(rawTitle: String): Boolean {
            val t = rawTitle.trim().trimStart { ch -> ch in "|｜丨/•·-—_[]【】()（）" }.trim()
            return !VerifiedSendOcrPolicy.hasGroupTitleMarker(t) &&
                (t == expectedClean || WeChatInAppAccountDetector.titlesMatch(t, expectedClean))
        }

        var titleCandidates = extractHeaderCandidates(topLines)
        var matchedTitle = titleCandidates.firstOrNull { b -> matchesExpectedTitle(b.text) }

        // Fallback 1: Native 1x ML Kit on top strip (avoids 2x bilinear blur turning `酷` into `西`)
        if (matchedTitle == null) {
            val topLines1x = recognizeRegion(bmp, 0, 0, w, topBottomPx, scale = 1)
            if (topLines1x.isNotEmpty()) {
                val cands1x = extractHeaderCandidates(topLines1x)
                val hit1x = cands1x.firstOrNull { b -> matchesExpectedTitle(b.text) }
                if (hit1x != null) {
                    topLines = topLines1x
                    titleCandidates = cands1x
                    matchedTitle = hit1x
                    logDiag("header title matched via 1x native ML Kit fallback: '${hit1x.text.trim()}'")
                } else if (titleCandidates.isEmpty()) {
                    titleCandidates = cands1x
                }
            }
        }

        // Fallback 2: PP-OCR second-pass (`PpOcrV4LineVerifier`) on header candidate bounding boxes
        if (matchedTitle == null && titleCandidates.isNotEmpty()) {
            val ctx = AgentAccessibilityService.instance
            val verifier = if (ctx != null) LocalScreenOcrCapture.openOptionalSecondPassVerifier(ctx) else null
            if (verifier != null) {
                try {
                    val reader: (Int, Int) -> Int = { px, py ->
                        bmp.getPixel(px.coerceIn(0, w - 1), py.coerceIn(0, h - 1))
                    }
                    for (cand in titleCandidates) {
                        val sec = runCatching { verifier.recognizeLine(w, h, reader, cand.boundsNorm) }.getOrNull()
                        val secTxt = sec?.text?.trim().orEmpty()
                        val secConf = sec?.confidence ?: 0f
                        if (secTxt.isNotEmpty() &&
                            secConf >= WeChatChatBackfillVerifier.MIN_OCR_CONFIDENCE &&
                            matchesExpectedTitle(secTxt)
                        ) {
                            matchedTitle = cand.copy(text = secTxt)
                            logDiag("header title corroborated by PP-OCR second pass: '${cand.text.trim()}' -> '$secTxt' conf=$secConf")
                            break
                        }
                    }
                } finally {
                    runCatching { verifier.close() }
                }
            }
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
        val mb = matchedTitle.boundsNorm
        val detachedMemberCount = topLines.any { frag ->
            Regex("""\(\d+\)$""").matches(frag.text.trim()) &&
                (frag.boundsNorm[0] - mb[2]) in 0..180 &&
                abs(((frag.boundsNorm[1] + frag.boundsNorm[3]) / 2) - ((mb[1] + mb[3]) / 2)) <= 24
        }
        if (detachedMemberCount) return SnapshotScan(false, "group_member_count_in_header")

        // 2. Input bar geometry. Caller hides IME before verified_send_chat snapshot so input bar is in bottom band.
        val inputBox = findWhiteInputBox(bmp) ?: return SnapshotScan(false, "input_box_not_found")
        val msgBottomPx = (inputBox[1] - (h * 0.006f).toInt()).coerceAtLeast(topBottomPx + 40)
        // Post-send verification checks the newly appended bottom bubble; bottom 78% covers tall multi-line replies up to 240 chars.
        val msgTopPx = (msgBottomPx - (h * 0.78f).toInt()).coerceAtLeast(topBottomPx + 8)
        val midLines = if (includeBubbles && includeMessageBubbles) {
            recognizeRegion(bmp, 0, msgTopPx, w, msgBottomPx, scale = 1)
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
        if (rightStartX < w && sy2 > sy1 && w - rightStartX > 20) {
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

    internal data class BubbleGroup(val text: String, val bounds: IntArray)
    private fun findOutgoingBubbleRectsNorm(bmp: Bitmap): List<IntArray> {
        val w = bmp.width
        val h = bmp.height
        val cell = 12
        val xStart = (w * 0.12f).toInt()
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
                val isLightOutgoingGreen = r in 105..190 && g >= 185 && b in 65..145 && (g - r) >= 40 && (g - b) >= 55
                val isDarkOutgoingGreen = g in 70..195 && r <= 95 && (g - r) >= 25 && (g - b) >= 30
                if (isLightOutgoingGreen || isDarkOutgoingGreen) {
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

    internal fun clusterRightBubbleGroups(blocks: List<OcrLineBlock>): List<BubbleGroup> {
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
                val lastH = max(1, last.boundsNorm[3] - last.boundsNorm[1])
                val curH = max(1, b.boundsNorm[3] - b.boundsNorm[1])
                // Same-bubble wrapped lines sit ~7-12 norm units apart (line height ~17-22);
                // separate chat bubbles sit ~35-45 norm units apart and MUST NOT be glued together.
                val maxIntraBubbleGapY = max(20, ((lastH + curH) * 0.65f).toInt())
                val leftAlignDiff = abs(last.boundsNorm[0] - b.boundsNorm[0])
                val rightAlignDiff = abs(last.boundsNorm[2] - b.boundsNorm[2])
                val containedInWidePrev = (last.boundsNorm[2] - last.boundsNorm[0]) >= 240 &&
                    b.boundsNorm[0] >= last.boundsNorm[0] - 20 &&
                    b.boundsNorm[2] <= last.boundsNorm[2] + 20
                if (gapY in -10..maxIntraBubbleGapY && (leftAlignDiff <= 55 || rightAlignDiff <= 55 || containedInWidePrev)) {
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
        return VerifiedSendOcrPolicy.rightBubbleMatchesText(ocrGroupText, expectedReply)
    }

    /**
     * Compound single-RPC verified send flow (`wechat.verifiedSendReply`).
     * Eliminates 4-5 redundant server<->device WS roundtrips while keeping every
     * safety gate intact (window/contact proof, empty input check, A11Y_IME
     * surround verification, single-BACK IME hide, caret-left check, and post-send
     * OCR bubble confirmation).
     */
    internal suspend fun executeVerifiedSendReplyCompound(
        svc: AgentAccessibilityService,
        overlayGate: CaptureOverlayGate?,
        params: JSONObject,
        verifyGuard: () -> ExecResult?,
        nowMsProvider: () -> Long = { System.currentTimeMillis() },
    ): JSONObject {
        val t0 = System.currentTimeMillis()
        val expectedStable = params.optString("expected_stable_contact_id", "").trim()
        val targetText = params.optString("target_text", "")
        val reqVerified = params.optBoolean("require_verified_stable_contact", true)

        var enteredTap = false
        fun fail(code: String, detail: String, inputOk: Boolean = false, preTargetOk: Boolean = false, preTextOk: Boolean = false): JSONObject =
            JSONObject()
                .put("ok", false)
                .put("send_driver", "controlled_a11y_ime")
                .put("input_ok", inputOk)
                .put("pre_tap_target_verified", preTargetOk)
                .put("pre_tap_text_verified", preTextOk)
                .put("tap_send_ok", false)
                .apply { if (params.has("dispatch") && !enteredTap) put("not_clicked", true) }
                .put("post_send_ui_verdict", "not_sent")
                .put("post_send_ui_visible", false)
                .put("error_code", code)
                .put("error_detail", detail)
                .put("latency_ms", System.currentTimeMillis() - t0)

        if (targetText.isEmpty()) return fail("EMPTY_REPLY_TEXT", "待发送内容为空")
        verifyGuard()?.let { return fail(it.errorCode.orEmpty().ifBlank { "GUARD_BLOCKED" }, it.detail) }
        val contact = WeChatIsolationController.engine.getActiveVerifiedContact(nowMsProvider())
            ?: return fail("STABLE_CONTACT_UNVERIFIED", "当前未处于已核验单聊窗口")
        if (reqVerified && (contact.stableContactId.isBlank() || (expectedStable.isNotEmpty() && contact.stableContactId != expectedStable))) {
            return fail("STABLE_CONTACT_MISMATCH", "目标客户微信号不一致，已中止发送")
        }
        val winId = contact.windowId
        if (winId <= 0 || currentSinglePrimaryWinId(svc) != winId) {
            return fail("WINDOW_CONTEXT_CHANGED", "当前窗口已切换，已中止发送")
        }

        if (params.has("expected_binding_version") && params.optInt("expected_binding_version") != contact.bindingVersion) {
            return fail("BINDING_VERSION_MISMATCH", "账号绑定版本已变化")
        }
        fun sessionGuard(): ExecResult? {
            verifyGuard()?.let { return it }
            val live = WeChatIsolationController.engine.getActiveVerifiedContact(nowMsProvider())
            if (AgentRuntime.devicePaused.value || !VerifiedSendOcrPolicy.sameSession(contact, live)) {
                return ExecResult(false, "ocr_verified", errorCode = "STABLE_CONTACT_MISMATCH", detail = "会话已切换或暂停")
            }
            return null
        }

        // Step 1: initial verified snapshot (also seeds preInput cache!)
        val initEnv = JSONObject()
        val gd = WeChatIsolationController.engine.checkScreenshotAllowed(nowMsProvider())
        val envOk = captureAndBuildEnvelope(svc, overlayGate, initEnv, gd, winId, contact)
        if (!envOk) {
            return fail("PRE_SEND_TARGET_MISMATCH", "发送前未能核验目标单聊窗口")
        }
        val initNodes = initEnv.optJSONArray("nodes")
        if (initNodes != null) {
            for (i in 0 until initNodes.length()) {
                val n = initNodes.optJSONObject(i) ?: continue
                if (n.optString("cls") == "android.widget.EditText") {
                    val flags = n.optJSONArray("flags")
                    var isHint = false
                    if (flags != null) {
                        for (j in 0 until flags.length()) if (flags.optString(j) == "showing_hint") isHint = true
                    }
                    if (!isHint && n.optString("text", "").isNotEmpty()) {
                        if (!isVoiceModeInputText(n.optString("text", ""))) {
                            return fail("CUSTOMER_INPUT_DRAFT_PRESENT", "当前聊天输入框已有未发送草稿，已中止发送以避免覆盖或误发原草稿")
                        }
                    }
                }
            }
        }

        // Step 2: A11Y_IME commit + single-BACK hide + merged postScan (bubbles included!)
        val setAction = JSONObject()
            .put("type", "set_text")
            .put("text", targetText)
            .put("expected_stable_contact_id", contact.stableContactId)
            .put("require_verified_stable_contact", reqVerified)
        val setRes = executeVerifiedOcrSetText(svc, overlayGate, setAction, ::sessionGuard, nowMsProvider)
        if (!setRes.ok) {
            return fail(setRes.errorCode.orEmpty().ifBlank { INPUT_TEXT_MISMATCH }, setRes.detail)
        }

        val sendBounds = synchronized(sendStateLock) {
            lastPreTapScanCache?.scan?.sendBoundsNorm?.copyOf()
        } ?: return fail("PRE_SEND_TARGET_UNCONFIRMED", "写入后未能确认绿色发送按钮位置", inputOk = true)
        val scx = (sendBounds[0] + sendBounds[2]) / 2
        val scy = (sendBounds[1] + sendBounds[3]) / 2

        // Step 3: caret-left check + tap send + poll OCR for NEW bottom bubble + recordRecentSelfReply
        val tapAction = JSONObject()
            .put("type", "tap")
            .put("x", scx)
            .put("y", scy)
            .put("expected_stable_contact_id", contact.stableContactId)
            .put("require_verified_stable_contact", reqVerified)
        enteredTap = true
        val tapRes = executeVerifiedOcrTap(svc, overlayGate, tapAction, ::sessionGuard, nowMsProvider)
        if (!tapRes.ok) {
            return fail(tapRes.errorCode.orEmpty().ifBlank { "PRE_SEND_TARGET_UNCONFIRMED" }, tapRes.detail, inputOk = true, preTargetOk = false, preTextOk = false)
        }
        val confirmed = tapRes.detail == "verified_ocr_send_tap_confirmed"
        // Clear pending credential cleanly when confirmed so next message starts fresh.
        if (confirmed) {
            synchronized(sendStateLock) {
                pendingPostSend = null
                confirmedBubbleCredential = null
                lastVerifiedExactInput = null
            }
        }
        return JSONObject()
            .put("ok", true)
            .put("send_driver", "controlled_a11y_ime")
            .put("input_ok", true)
            .put("pre_tap_target_verified", true)
            .put("pre_tap_text_verified", true)
            .put("tap_send_ok", true)
            .put("takeover_version", params.opt("expected_takeover_version"))
            .put("post_send_ui_verdict", if (confirmed) "ui_displayed" else "unknown")
            .put("post_send_ui_visible", if (confirmed) true else JSONObject.NULL)
            .put("post_send_ui_detail", if (confirmed) "聊天界面气泡已显示发送内容（未确认对方终端送达回执）" else "点击发送后未能明确确认新气泡显示，结果未知（禁止盲目重发）")
            .put("error_code", if (confirmed) "" else "POST_SEND_VERIFY_INCONCLUSIVE")
            .put("error_detail", if (confirmed) "" else "发送后未获取到有效界面节点，无法确认是否已上屏")
            .put("latency_ms", System.currentTimeMillis() - t0)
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

        val preContact = WeChatIsolationController.engine.getActiveVerifiedContact(nowMsProvider())
            ?: return ExecResult(false, "ocr_verified", errorCode = "STABLE_CONTACT_UNVERIFIED", detail = "active OCR contact session missing")
        if (preContact.sourceProof != SOURCE_PROOF_OCR_CONTACT_PROFILE || preContact.serverVerificationId.isBlank() ||
            preContact.isServerReceiptExpired(nowMsProvider()) ||
            (expectedStable.isNotEmpty() && preContact.stableContactId != expectedStable)
        ) {
            return ExecResult(false, "ocr_verified", errorCode = "STABLE_CONTACT_MISMATCH", detail = "OCR contact session mismatch")
        }
        val winId = preContact.windowId
        if (winId <= 0 || currentSinglePrimaryWinId(svc) != winId || WeChatIsolationController.isPrepareFlowActive()) {
            clearSendInputAndBubbleState()
            return ExecResult(false, "ocr_verified", errorCode = "WINDOW_CONTEXT_CHANGED", detail = "window mismatch or prepare flow active")
        }

        val cachedPreInput = synchronized(sendStateLock) {
            val nowPre = nowMsProvider()
            val pi = lastPreInputScanCache
            if (pi != null &&
                pi.stableContactId == preContact.stableContactId &&
                pi.serverVerificationId == preContact.serverVerificationId &&
                pi.windowId == winId &&
                nowPre >= pi.capturedAtMs && nowPre - pi.capturedAtMs <= PRE_INPUT_CACHE_TTL_MS &&
                pi.scan.ok && pi.scan.inputGeometry != null && pi.scan.inputText.isEmpty()
            ) {
                lastPreInputScanCache = null
                pi.scan
            } else {
                null
            }
        }
        var preScan = if (cachedPreInput != null) {
            logDiag("set_text fast-path: reusing fresh pre-input snapshot cache")
            cachedPreInput
        } else {
            captureSingleWindow(svc, overlayGate, winId, allowIme = true) { bmp ->
                scanBitmap(bmp, preContact.displayTitle, includeBubbles = false, includeMessageBubbles = false)
            }
        }
        if (preScan == null || !preScan.ok || preScan.inputGeometry == null) {
            return ExecResult(
                false, "ocr_verified",
                errorCode = preScan?.reason?.substringBefore(":") ?: "PRE_SET_TEXT_OCR_FAILED",
                detail = "pre set_text scan failed: " + (preScan?.reason ?: "null"),
            )
        }
        if (preScan.inputText.isNotEmpty() && isVoiceModeInputText(preScan.inputText)) {
            val vBox = preScan.inputGeometry.boxNorm
            val toggleX = (vBox[0] - 65).coerceIn(32, 110)
            val toggleY = (vBox[1] + vBox[3]) / 2
            logDiag("WeChat input bar in voice mode ('按住说话'); tapping left keyboard toggle at ($toggleX,$toggleY)")
            svc.dispatchNormTap(toggleX, toggleY, durationMs = 70L)
            delay(500L)
            if (svc.inspectImeVisibleForReconcile()) {
                svc.performGlobalNamedAction("back")
                delay(350L)
            }
            val rescanned = captureSingleWindow(svc, overlayGate, winId, allowIme = false) { bmp ->
                scanBitmap(bmp, preContact.displayTitle, includeBubbles = false, includeMessageBubbles = false)
            }
            if (rescanned == null || !rescanned.ok || rescanned.inputGeometry == null) {
                return ExecResult(
                    false, "ocr_verified",
                    errorCode = "VOICE_INPUT_MODE_ACTIVE",
                    detail = "WeChat chat is in voice mode and failed to switch back to text input",
                )
            }
            preScan = rescanned
            if (preScan.inputText.isNotEmpty() && isVoiceModeInputText(preScan.inputText)) {
                return ExecResult(
                    false, "ocr_verified",
                    errorCode = "VOICE_INPUT_MODE_ACTIVE",
                    detail = "WeChat chat remained in voice mode ('按住说话') after keyboard toggle",
                )
            }
        }
        if (preScan.inputText.isNotEmpty()) {
            return ExecResult(
                false, "ocr_verified",
                errorCode = "CUSTOMER_INPUT_DRAFT_PRESENT",
                detail = "input box already has draft text before set_text",
            )
        }

        val box = preScan.inputGeometry!!.boxNorm
        val tapX = (box[0] + box[2]) / 2
        val tapY = (box[1] + box[3]) / 2
        WeChatIsolationController.setPrepareFlowActive(true)
        try {
            verifyGuard()?.let { return it }
            clearSendInputAndBubbleState()

            val tapLeftX = box[0] + 70
            val tapMidY = (box[1] + box[3]) / 2
            svc.dispatchNormTap(tapLeftX, tapMidY, durationMs = 70L)
            delay(650L)
            fun canCommit() = !AgentRuntime.devicePaused.value && currentSinglePrimaryWinId(svc) == winId &&
                VerifiedSendOcrPolicy.sameSession(preContact, WeChatIsolationController.engine.getActiveVerifiedContact(nowMsProvider()))
            if (!canCommit()) return ExecResult(false, "ocr_verified", errorCode = "WINDOW_CONTEXT_CHANGED", detail = "输入前会话已改变")
            var imeRes = svc.commitTextToFocusedInput(text, requireEmpty = true, stillOwned = ::canCommit)
            if (imeRes.optString("reason") == "input_not_started" && canCommit() && ImeCommitPolicy.shouldRetryImeCommit(
                    imeRes.optBoolean("commitInvoked", false),
                    imeRes.optBoolean("committed", false),
                    imeRes.optBoolean("verifiedBySurrounding", false),
                ) && !imeRes.optBoolean("clearInvoked", false)
            ) {
                logDiag("IME session not started yet (commitInvoked=false); re-tapping input once and retrying once")
                svc.dispatchNormTap(tapLeftX, tapMidY, durationMs = 70L)
                delay(900L)
                if (!canCommit()) return ExecResult(false, "ocr_verified", errorCode = "WINDOW_CONTEXT_CHANGED", detail = "重试前会话已改变")
                imeRes = svc.commitTextToFocusedInput(text, requireEmpty = true, stillOwned = ::canCommit)
            }
            val surroundVerified = imeRes.optBoolean("verifiedBySurrounding", false)
            logDiag("IME commitToFocusedInput ok=" + imeRes.optBoolean("ok") + " surroundVerified=" + surroundVerified)

            if (!surroundVerified) {
                synchronized(sendStateLock) { lastVerifiedExactInput = null }
                if (imeRes.optBoolean("commitInvoked", false) || imeRes.optBoolean("clearInvoked", false)) {
                    val cleaned = canCommit() && clearDraftOnlyIfProvenOwnText(
                        svc, winId, preContact.stableContactId, preContact.serverVerificationId, text, nowMsProvider(),
                    )
                    logDiag("IME unverified after commitInvoked=true -> cleanup cleared=" + cleaned)
                    if (canCommit() && svc.inspectImeVisibleForReconcile()) {
                        svc.performGlobalNamedAction("back")
                        delay(450L)
                    }
                }
                return ExecResult(
                    false, "ocr_verified",
                    errorCode = INPUT_TEXT_MISMATCH,
                    detail = "IME commitText not verified by surrounding text (commitInvoked=" +
                        imeRes.optBoolean("commitInvoked") + ", reason=" + imeRes.optString("reason") + "); refusing paste fallback",
                )
            }

            // Send BACK at most ONCE to dismiss the soft keyboard, then poll until IME is actually gone.
            // A blind second BACK during ColorOS's close animation exits the chat back to HomeList.
            if (svc.inspectImeVisibleForReconcile()) {
                val fg = svc.getVisibleAppWindowMetas().singleOrNull()
                if (fg != null && fg.pkg == WECHAT_PACKAGE && fg.isFocused) {
                    svc.performGlobalNamedAction("back")
                    val waitDeadline = System.currentTimeMillis() + 1_200L
                    while (svc.inspectImeVisibleForReconcile() && System.currentTimeMillis() < waitDeadline) {
                        delay(120L)
                    }
                    delay(180L)
                }
            }
            WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()

            val postScan = captureSingleWindow(svc, overlayGate, winId, allowIme = true) { bmp ->
                scanBitmap(bmp, preContact.displayTitle, includeBubbles = true, includeMessageBubbles = true)
            }
            val hasSend = postScan != null && postScan.ok && postScan.hasSendButton && postScan.sendBoundsNorm != null
            val postImeCheck = svc.inspectFocusedInputMatch(text)
            val textOk = postScan != null && isPostHideInputVerified(
                imeCheck = postImeCheck,
                ocrInputText = postScan.inputText,
                expectedText = text,
                surroundProvenAtCommit = surroundVerified,
            )
            logDiag("IME commit post-hide scan ok=${postScan?.ok} reason=${postScan?.reason} hasSend=$hasSend textOk=$textOk inputLen=${postScan?.inputText?.length}")
            if (!canCommit()) return ExecResult(false, "ocr_verified", errorCode = "WINDOW_CONTEXT_CHANGED", detail = "输入后会话已改变")
            if (!hasSend || !textOk) {
                synchronized(sendStateLock) {
                    lastVerifiedExactInput = null
                    lastPreTapScanCache = null
                }
                clearDraftOnlyIfProvenOwnText(
                    svc = svc,
                    expectedWinId = winId,
                    expectedStableContactId = preContact.stableContactId,
                    expectedServerVerificationId = preContact.serverVerificationId,
                    expectedText = text,
                    nowMs = nowMsProvider(),
                    refocusBoxNorm = box,
                )
                return ExecResult(
                    false, "ocr_verified",
                    errorCode = INPUT_TEXT_MISMATCH,
                    detail = "post-commit input box OCR verification failed (hasSend=$hasSend, inputLen=${postScan?.inputText?.length}); refusing fallback",
                )
            }

            val verifiedNowMs = nowMsProvider()
            synchronized(sendStateLock) {
                lastVerifiedExactInput = VerifiedSendOcrPolicy.ExactInputCache(
                    stableContactId = preContact.stableContactId,
                    serverVerificationId = preContact.serverVerificationId,
                    windowId = winId,
                    text = text,
                    verifiedAtMs = verifiedNowMs,
                    surroundProven = surroundVerified,
                    session = preContact,
                )
                lastPreTapScanCache = CachedSnapshotEntry(
                    stableContactId = preContact.stableContactId,
                    serverVerificationId = preContact.serverVerificationId,
                    windowId = winId,
                    scan = postScan,
                    capturedAtMs = verifiedNowMs,
                )
            }
            WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()
            return ExecResult(
                true, "ocr_verified",
                detail = "a11y_ime_commit_verified_ok(len=${text.length},surround=$surroundVerified)",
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
        val winId = contact.windowId
        if (winId <= 0 || currentSinglePrimaryWinId(svc) != winId || WeChatIsolationController.isPrepareFlowActive()) {
            return ExecResult(false, "ocr_verified", errorCode = "WINDOW_CONTEXT_CHANGED", detail = "window mismatch or prepare flow active before tap")
        }

        val reqX = action.optInt("x", -1)
        val reqY = action.optInt("y", -1)
        // Always rescan the actual chat at the tap boundary, including compound RPCs.
        val scan = captureSingleWindow(svc, overlayGate, winId, allowIme = true) { bmp ->
            scanBitmap(bmp, contact.displayTitle, includeBubbles = true, includeMessageBubbles = true)
        }
        val cachedExact = synchronized(sendStateLock) {
            VerifiedSendOcrPolicy.validExactInputFor(
                lastVerifiedExactInput, contact.stableContactId, contact.serverVerificationId, winId, nowMsProvider(), contact,
            )
        }
        val initialImeCheck = cachedExact?.let { svc.inspectFocusedInputMatch(it.text) }
            ?: AgentAccessibilityService.FocusedInputCheck.MISMATCH
        val preTapTextOk = cachedExact != null && scan != null && isPostHideInputVerified(
            imeCheck = initialImeCheck,
            ocrInputText = scan.inputText,
            expectedText = cachedExact.text,
            surroundProvenAtCommit = cachedExact.surroundProven,
        )
        if (scan == null || !scan.ok || !scan.hasSendButton || scan.sendBoundsNorm == null || !preTapTextOk) {
            logDiag("pre-tap scan rejected ok=${scan?.ok} reason=${scan?.reason} hasSend=${scan?.hasSendButton} inputLen=${scan?.inputText?.length} cachedExact=${cachedExact != null}")
            synchronized(sendStateLock) {
                if (lastVerifiedExactInput === cachedExact) {
                    lastVerifiedExactInput = null
                    lastPreTapScanCache = null
                }
            }
            if (cachedExact != null) {
                clearDraftOnlyIfProvenOwnText(
                    svc = svc,
                    expectedWinId = winId,
                    expectedStableContactId = contact.stableContactId,
                    expectedServerVerificationId = contact.serverVerificationId,
                    expectedText = cachedExact.text,
                    nowMs = nowMsProvider(),
                )
            }
            return ExecResult(false, "ocr_verified", errorCode = "PRE_SEND_INPUT_TEXT_MISMATCH", detail = "pre-tap exact committed text or green send button not verified")
        }
        val exactReply = cachedExact.text
        var activeScan = scan
        var sb = activeScan.sendBoundsNorm!!
        var scx = (sb[0] + sb[2]) / 2
        var scy = (sb[1] + sb[3]) / 2
        if (reqX in 0..1000 && reqY in 0..1000 && (abs(scx - reqX) > 45 || abs(scy - reqY) > 45)) {
            synchronized(sendStateLock) {
                if (lastVerifiedExactInput === cachedExact) {
                    lastVerifiedExactInput = null
                    lastPreTapScanCache = null
                }
            }
            clearDraftOnlyIfProvenOwnText(
                svc = svc,
                expectedWinId = winId,
                expectedStableContactId = contact.stableContactId,
                expectedServerVerificationId = contact.serverVerificationId,
                expectedText = exactReply,
                nowMs = nowMsProvider(),
            )
            return ExecResult(
                false, "ocr_verified", errorCode = "SEND_BUTTON_POSITION_CHANGED",
                detail = "send button moved ($reqX,$reqY -> $scx,$scy)",
            )
        }

        WeChatIsolationController.setPrepareFlowActive(true)
        try {
            verifyGuard()?.let { return it }
            if (svc.inspectImeVisibleForReconcile()) {
                val fg = svc.getVisibleAppWindowMetas().singleOrNull()
                if (fg != null && fg.pkg == WECHAT_PACKAGE && fg.isFocused) {
                    svc.performGlobalNamedAction("back")
                    delay(700L)
                }
                val rescanAfterIme = captureSingleWindow(svc, overlayGate, winId, allowIme = false) { bmp ->
                    scanBitmap(bmp, contact.displayTitle, includeBubbles = true, includeMessageBubbles = true)
                }
                val rescanSendBounds = rescanAfterIme?.sendBoundsNorm
                val rescanImeCheck = svc.inspectFocusedInputMatch(exactReply)
                val rescanTextOk = rescanAfterIme != null && rescanAfterIme.ok && rescanAfterIme.hasSendButton &&
                    rescanSendBounds != null && isPostHideInputVerified(
                        imeCheck = rescanImeCheck,
                        ocrInputText = rescanAfterIme.inputText,
                        expectedText = exactReply,
                        surroundProvenAtCommit = cachedExact.surroundProven,
                    )
                if (!rescanTextOk) {
                    synchronized(sendStateLock) { lastVerifiedExactInput = null }
                    return ExecResult(
                        false, "ocr_verified",
                        errorCode = "PRE_SEND_INPUT_TEXT_MISMATCH",
                        detail = "post-IME-hide send button or input text re-verification failed",
                    )
                }
                val verifiedRescan = rescanAfterIme!!
                activeScan = verifiedRescan
                sb = rescanSendBounds!!
                scx = (sb[0] + sb[2]) / 2
                scy = (sb[1] + sb[3]) / 2
            }
            if (currentSinglePrimaryWinId(svc) != winId) {
                return ExecResult(false, "ocr_verified", errorCode = "WINDOW_CONTEXT_CHANGED", detail = "window changed immediately before tap")
            }
            verifyGuard()?.let { return it }

            val finalImeCheck = svc.inspectFocusedInputMatch(exactReply)
            if (!isPostHideInputVerified(
                    imeCheck = finalImeCheck,
                    ocrInputText = activeScan.inputText,
                    expectedText = exactReply,
                    surroundProvenAtCommit = cachedExact.surroundProven,
                )
            ) {
                synchronized(sendStateLock) { lastVerifiedExactInput = null }
                return ExecResult(false, "ocr_verified", errorCode = "PRE_SEND_INPUT_TEXT_MISMATCH", detail = "完整输入内容不可读或已变化")
            }
            val live = WeChatIsolationController.engine.getActiveVerifiedContact(nowMsProvider())
            if (AgentRuntime.devicePaused.value || !VerifiedSendOcrPolicy.sameSession(contact, live) ||
                currentSinglePrimaryWinId(svc) != winId
            ) return ExecResult(false, "ocr_verified", errorCode = "WINDOW_CONTEXT_CHANGED", detail = "发送前会话已改变")

            val baselineGroups = clusterRightBubbleGroups(activeScan.bubbleBlocks)
                .map { VerifiedSendOcrPolicy.BubbleGroupView(it.text, it.bounds) }
                .filter { VerifiedSendOcrPolicy.isRightBubbleGroup(it.bounds) }
                .sortedBy { it.bounds[3] }
            val baselineBottom = baselineGroups.lastOrNull()
            val baselineMatchCount = baselineGroups.count { VerifiedSendOcrPolicy.rightBubbleMatchesText(it.text, exactReply) }
            verifyGuard()?.let { return it }
            val nowMs = System.currentTimeMillis()
            synchronized(sendStateLock) {
                confirmedBubbleCredential = null
                lastVerifiedExactInput = null
                pendingPostSend = VerifiedSendOcrPolicy.PendingPostSendVerification(
                    stableContactId = contact.stableContactId,
                    serverVerificationId = contact.serverVerificationId,
                    windowId = winId,
                    replyText = exactReply,
                    baselineBottomBounds = baselineBottom?.bounds?.copyOf(),
                    baselineBottomText = baselineBottom?.text.orEmpty(),
                    baselineMatchCount = baselineMatchCount,
                    createdAtMs = nowMs,
                    session = contact,
                )
            }

            val dispatched = svc.dispatchNormTap(scx, scy, durationMs = 85L)
            if (!dispatched) {
                logDiag("dispatchNormTap returned false after pending recorded; reporting send_dispatched_unconfirmed (never re-tap)")
                return ExecResult(
                    true, "ocr_verified",
                    detail = "send_dispatched_unconfirmed",
                    latencyMs = System.currentTimeMillis() - t0,
                    resolvedCenterNorm = scx to scy,
                )
            }
            // Record immediately on tap dispatch so wrapped self-reply tails are echo-filtered even if post-send UI verification is inconclusive
            WeChatOcrChatNavigator.recordRecentSelfReply(contact.stableContactId, exactReply)
            delay(450L)
            WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()

            val confirmDeadline = t0 + 9_000L
            var confirmedSeen = false
            var attempt = 0
            while (!confirmedSeen && attempt < 3 && System.currentTimeMillis() < confirmDeadline) {
                attempt++
                val pollScan = captureSingleWindow(svc, overlayGate, winId, allowIme = true) { bmp ->
                    scanBitmap(bmp, contact.displayTitle, includeBubbles = true, includeMessageBubbles = true)
                }
                if (pollScan != null && pollScan.ok && pollScan.inputText.isEmpty() &&
                    currentSinglePrimaryWinId(svc) == winId &&
                    VerifiedSendOcrPolicy.sameSession(contact, WeChatIsolationController.engine.getActiveVerifiedContact())
                ) {
                    val groups = clusterRightBubbleGroups(pollScan.bubbleBlocks).map {
                        VerifiedSendOcrPolicy.BubbleGroupView(it.text, it.bounds)
                    }
                    val found = VerifiedSendOcrPolicy.findConfirmedNewBottomBubble(
                        baselineBottom?.bounds, baselineBottom?.text.orEmpty(), baselineMatchCount,
                        groups, pollScan.inputText, exactReply,
                    )
                    if (found != null) {
                        confirmedSeen = true
                        WeChatOcrChatNavigator.recordConfirmedReply(contact, exactReply)
                        synchronized(sendStateLock) {
                            confirmedBubbleCredential = VerifiedSendOcrPolicy.ConfirmedBubbleCredential(
                                stableContactId = contact.stableContactId,
                                serverVerificationId = contact.serverVerificationId,
                                windowId = winId,
                                text = exactReply,
                                boundsNorm = found.bounds.copyOf(),
                                createdAtMs = System.currentTimeMillis(),
                            )
                        }
                        logDiag("post-tap real OCR new bottom bubble confirmed bounds=" + found.bounds.joinToString(","))
                    } else {
                        val rightCount = groups.count { VerifiedSendOcrPolicy.isRightBubbleGroup(it.bounds) }
                        val maxLen = groups.maxOfOrNull { it.text.length } ?: 0
                        logDiag("post-tap poll $attempt no new bottom bubble yet groups=${groups.size} right=$rightCount maxLen=$maxLen")
                    }
                } else {
                    logDiag("post-tap poll $attempt state ok=${pollScan?.ok} inputLen=${pollScan?.inputText?.length}")
                }
                if (!confirmedSeen) delay(500L)
            }
            return ExecResult(
                true, "ocr_verified",
                detail = if (confirmedSeen) "verified_ocr_send_tap_confirmed" else "send_dispatched_unconfirmed",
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

    // Hardware typing has no commitText proof. Require an exact visual match
    // when the editor has disconnected after hiding the keyboard.
    internal fun isHardwareDraftVerified(
        imeCheck: AgentAccessibilityService.FocusedInputCheck, observed: String, expected: String,
    ): Boolean = when (imeCheck) {
        AgentAccessibilityService.FocusedInputCheck.MISMATCH -> false
        AgentAccessibilityService.FocusedInputCheck.EXACT_MATCH -> observed.isNotBlank()
        AgentAccessibilityService.FocusedInputCheck.UNAVAILABLE ->
            observed.isNotBlank() && canonicalForCompare(observed) == canonicalForCompare(expected) &&
                VerifiedSendOcrPolicy.criticalTokens(observed) == VerifiedSendOcrPolicy.criticalTokens(expected)
    }

    internal fun isPostHideInputVerified(
        imeCheck: AgentAccessibilityService.FocusedInputCheck,
        ocrInputText: String,
        expectedText: String,
        surroundProvenAtCommit: Boolean,
    ): Boolean = when (imeCheck) {
        AgentAccessibilityService.FocusedInputCheck.MISMATCH -> false
        AgentAccessibilityService.FocusedInputCheck.EXACT_MATCH -> ocrInputText.isNotEmpty()
        AgentAccessibilityService.FocusedInputCheck.UNAVAILABLE ->
            // Hiding IME via BACK on Android/ColorOS ends currentInputStarted (UNAVAILABLE); rely on fresh OCR
            // only after this commit was proven by surrounding text. Allow scrolled suffix match for long/multi-line replies.
            surroundProvenAtCommit && (
                VerifiedSendOcrPolicy.inputTextSufficientlyMatches(ocrInputText, expectedText) ||
                    VerifiedSendOcrPolicy.scrolledMultiLineSuffixMatches(ocrInputText, expectedText)
            )
    }

    /**
     * Finds WeChat's black horizontal input context menu bar (黑底白字工具条) above the input box.
     * Returns IntArray(leftPx, topPx, rightPx, bottomPx) or null.
     */

    internal fun canonicalForCompare(raw: String): String {
        return VerifiedSendOcrPolicy.canonicalForCompare(raw)
    }

    private fun pxRectToNorm(r: IntArray, w: Int, h: Int): IntArray = intArrayOf(
        (r[0] * 1000 / w).coerceIn(0, 1000),
        (r[1] * 1000 / h).coerceIn(0, 1000),
        (r[2] * 1000 / w).coerceIn(0, 1000),
        (r[3] * 1000 / h).coerceIn(0, 1000),
    )

    internal suspend fun clearDraftOnlyIfProvenOwnText(
        svc: AgentAccessibilityService,
        expectedWinId: Int,
        expectedStableContactId: String,
        expectedServerVerificationId: String,
        expectedText: String,
        nowMs: Long,
        refocusBoxNorm: IntArray? = null,
    ): Boolean {
        if (expectedWinId <= 0 || expectedText.isBlank() || expectedServerVerificationId.isBlank()) return false
        val original = WeChatIsolationController.engine.getActiveVerifiedContact(nowMs) ?: return false
        if (original.windowId != expectedWinId || original.stableContactId != expectedStableContactId ||
            original.serverVerificationId != expectedServerVerificationId
        ) return false
        val stillOwned: () -> Boolean = {
            !AgentRuntime.devicePaused.value && currentSinglePrimaryWinId(svc) == expectedWinId &&
                VerifiedSendOcrPolicy.sameSession(original, WeChatIsolationController.engine.getActiveVerifiedContact())
        }
        if (svc.clearFocusedInputAndVerify(expectedText, stillOwned)) return true
        // After dismissing IME via BACK, currentInputStarted becomes false; re-tap input box once to reconnect IME
        // and cleanly delete only our own proven draft so it never blocks subsequent sends.
        if (refocusBoxNorm != null && refocusBoxNorm.size == 4 && stillOwned()) {
            val rx = refocusBoxNorm[0] + 70
            val ry = (refocusBoxNorm[1] + refocusBoxNorm[3]) / 2
            if (svc.dispatchNormTap(rx, ry, durationMs = 70L)) {
                delay(650L)
                val cleared = stillOwned() && svc.clearFocusedInputAndVerify(expectedText, stillOwned)
                if (stillOwned() && svc.inspectImeVisibleForReconcile()) {
                    svc.performGlobalNamedAction("back")
                    delay(400L)
                }
                return cleared
            }
        }
        return false
    }

    private fun isNearWhite(c: Int): Boolean {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return r >= 253 && g >= 253 && b >= 253
    }

    private fun isDarkInputBoxFill(c: Int): Boolean {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return r in 38..64 && abs(r - g) <= 6 && abs(g - b) <= 6
    }

    private fun isDarkInputBarSurrounding(c: Int): Boolean {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return maxOf(r, maxOf(g, b)) <= 34
    }

    private fun findInputBoxWithPredicates(
        bmp: Bitmap,
        isBoxInterior: (Int) -> Boolean,
        isBoxExterior: (Int) -> Boolean,
    ): IntArray? {
        val w = bmp.width
        val h = bmp.height
        val minY = (h * 0.62f).toInt()
        val maxY = (h * 0.985f).toInt()
        // Support standard AND large-font WeChat layouts (right edge down to ~0.60w when Send button expands).
        data class RowEdge(val y: Int, val left: Int, val right: Int)
        val edges = ArrayList<RowEdge>()
        var y = minY
        while (y < maxY) {
            var left = -1
            var lx = (w * 0.095f).toInt().coerceAtLeast(2)
            val lxEnd = (w * 0.16f).toInt()
            while (lx < lxEnd) {
                if (isBoxInterior(bmp.getPixel(lx, y)) &&
                    isBoxExterior(bmp.getPixel(lx - 2, y)) &&
                    isBoxInterior(bmp.getPixel((lx + 8).coerceAtMost(w - 1), y))
                ) {
                    left = lx
                    break
                }
                lx++
            }
            if (left >= 0) {
                var right = -1
                var rx = (w * 0.825f).toInt().coerceAtMost(w - 3)
                val rxEnd = (w * 0.58f).toInt()
                while (rx > rxEnd) {
                    if (isBoxInterior(bmp.getPixel(rx, y)) &&
                        isBoxExterior(bmp.getPixel((rx + 2).coerceAtMost(w - 1), y)) &&
                        isBoxInterior(bmp.getPixel((rx - 8).coerceAtLeast(0), y))
                    ) {
                        right = rx
                        break
                    }
                    rx--
                }
                if (right > left && (right - left) >= (w * 0.46f).toInt()) {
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
        val validRuns = runs.filter { it.last().y - it.first().y >= 40 }
        if (validRuns.isEmpty()) return null
        val run = validRuns.last()
        val lefts = run.map { it.left }.sorted()
        val rights = run.map { it.right }.sorted()
        val x1 = lefts[lefts.size / 2]
        val x2 = rights[rights.size / 2]
        val y1 = run.first().y
        val y2 = run.last().y
        if (x2 - x1 < w * 0.45f) return null
        return intArrayOf(x1, y1, x2, y2)
    }

    internal fun findWhiteInputBox(bmp: Bitmap): IntArray? {
        return findInputBoxWithPredicates(
            bmp = bmp,
            isBoxInterior = { isNearWhite(it) },
            isBoxExterior = { !isNearWhite(it) },
        ) ?: findInputBoxWithPredicates(
            bmp = bmp,
            isBoxInterior = { isDarkInputBoxFill(it) },
            isBoxExterior = { isDarkInputBarSurrounding(it) },
        )
    }

    private suspend fun readInputBoxText(bmp: Bitmap, textRoiPx: IntArray, bottomLines: List<OcrLineBlock>): String {
        val w = bmp.width
        val h = bmp.height
        val x1 = textRoiPx[0].coerceIn(0, w - 1)
        val x2 = textRoiPx[2].coerceIn(x1 + 1, w)
        val y1 = textRoiPx[1].coerceIn(0, h - 1)
        val y2 = textRoiPx[3].coerceIn(y1 + 1, h)

        // Ink-pixel evidence (light mode: near-black #191919 <95 on #FFFFFF; dark mode: light ink >140 on #2C2C2C)
        val cornerSample = bmp.getPixel((x1 + 2).coerceAtMost(w - 1), (y1 + 2).coerceAtMost(h - 1))
        val cornerGray = (((cornerSample shr 16) and 0xFF) + ((cornerSample shr 8) and 0xFF) + (cornerSample and 0xFF)) / 3
        val isDarkBox = cornerGray < 90
        var darkPixels = 0
        var darkCols = 0
        for (x in x1 until x2) {
            var colDark = 0
            for (y in y1 until y2) {
                val c = bmp.getPixel(x, y)
                val g = (((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)) / 3
                val isInk = if (isDarkBox) g > 140 else g < 95
                if (isInk) {
                    darkPixels++
                    colDark++
                }
            }
            // Text strokes span at least 3 rows of dark pixels in a column
            if (colDark >= 3) darkCols++
        }
        if (darkCols < 2 || darkPixels < 12) return ""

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

    internal fun findGreenButtonRect(bmp: Bitmap, x1: Int, y1: Int, x2: Int, y2: Int): IntArray? {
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

    // Full-frame recognition can consistently misread characters in a wrapped
    // outgoing bubble. Read just the proven terminal region at 2x on this bitmap.
    internal suspend fun readOutgoingReceipt(
        bmp: Bitmap, blocks: List<OcrLineBlock>, name: String,
    ): WeChatOcrChatNavigator.ReceiptReadback? {
        val parsed = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(blocks, name)
        val last = parsed.items.lastOrNull() ?: return null
        val box = last.bounds
        if (!parsed.ok || parsed.isGroupDetected || parsed.observedHeaderTitle.trim() != name ||
            last.isSystemNotice || last.side != WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF ||
            !last.hasBubbleContainerProof || last.msgType != "text" || box.size != 4 ||
            box[0] !in 16..960 || box[2] !in (box[0] + 1)..984 ||
            box[3] !in 865..895 || box[1] !in 145 until box[3]
        ) return null
        val rows = recognizeRegion(
            bmp, (box[0] - 16) * bmp.width / 1000, (box[1] - 10) * bmp.height / 1000,
            (box[2] + 16) * bmp.width / 1000, (box[3] + 10) * bmp.height / 1000, scale = 2,
        )
        if (rows.isEmpty()) return null
        val text = rows.sortedBy { it.boundsNorm[1] }.joinToString("") { it.text }
        return WeChatOcrChatNavigator.ReceiptReadback(name, box.toList(), text)
    }

    internal suspend fun recognizeRegion(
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
        var bitmapsOwnedByCallback = false
        try {
            return withTimeoutOrNull(4500L) {
                suspendCancellableCoroutine<List<OcrLineBlock>> { cont ->
                    val recognizer = getSharedOcrRecognizer()
                    runCatching {
                        val task = recognizer.process(InputImage.fromBitmap(scaled, 0))
                        bitmapsOwnedByCallback = true
                        task.addOnCompleteListener { completedTask ->
                            try {
                                val out = ArrayList<OcrLineBlock>()
                                if (completedTask.isSuccessful && !completedTask.isCanceled) {
                                    for (b in completedTask.result.textBlocks) {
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
                            } finally {
                                runCatching { if (scaled !== crop && !scaled.isRecycled) scaled.recycle() }
                                runCatching { if (!crop.isRecycled) crop.recycle() }
                            }
                        }
                    }.onFailure {
                        if (cont.isActive) cont.resume(emptyList()) {}
                    }
                }
            } ?: emptyList()
        } finally {
            if (!bitmapsOwnedByCallback) {
                runCatching { if (scaled !== crop && !scaled.isRecycled) scaled.recycle() }
                runCatching { if (!crop.isRecycled) crop.recycle() }
            }
        }
    }

    internal fun createEsp32PinyinDraftEnvironment(
        svc: AgentAccessibilityService,
        overlayGate: CaptureOverlayGate?,
        esp32Bridge: com.touchlink.android.exec.Esp32Bridge,
        cancelledChecker: () -> Boolean = { false },
    ): WeChatEsp32PinyinDraftController.DraftEnvironment {
        return object : WeChatEsp32PinyinDraftController.DraftEnvironment {
            override val esp32: com.touchlink.android.exec.Esp32Bridge = esp32Bridge

            override fun isCancelled(): Boolean = cancelledChecker()

            override fun setControlledHardwareInputActive(active: Boolean) {
                WeChatIsolationController.setPrepareFlowActive(active)
                if (!active) {
                    WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()
                }
            }

            override fun checkPreconditions(expectedStableContactId: String): Pair<VerifiedContactSession?, String> {
                val now = System.currentTimeMillis()
                if (AgentRuntime.devicePaused.value) {
                    return null to "DEVICE_PAUSED: 设备已暂停"
                }
                if (!svc.isDeviceInteractiveAndUnlocked()) {
                    return null to "SCREEN_LOCKED: 屏幕已锁定或熄屏"
                }
                val liveWinId = currentSinglePrimaryWinId(svc) ?: -1
                if (liveWinId > 0 && isPrimaryWindowEnvOk(svc, liveWinId, allowIme = true)) {
                    val pre = svc.evaluateOcrWindowPrecondition()
                    if (pre.ok && WeChatInAppAccountDetector.isWeChatPackage(pre.pkg) && pre.windowId == liveWinId) {
                        val cachedCustomer = if (expectedStableContactId.isNotBlank()) {
                            WeChatIsolationController.engine.findPermanentVerifiedContact(
                                role = ContactVerificationRole.CUSTOMER,
                                stableContactId = expectedStableContactId.trim(),
                                nowMs = now,
                            )
                        } else {
                            null
                        }
                        if (cachedCustomer != null) {
                            WeChatIsolationController.engine.activatePermanentContactForSoleWindow(
                                session = cachedCustomer,
                                windowId = pre.windowId,
                                osWindowUserMatchPrimary = pre.osWindowUserMatchPrimary,
                                visibleWindows = pre.visibleWindows,
                                nowMs = now,
                            )
                        }
                        WeChatIsolationController.engine.onWindowObservation(
                            WindowObservationInput(
                                pkg = pre.pkg,
                                activity = pre.observedActivity,
                                windowTitle = pre.windowTitle,
                                windowId = pre.windowId,
                                osWindowUserMatchPrimary = pre.osWindowUserMatchPrimary,
                                visibleWindows = pre.visibleWindows,
                                sampleGuardNowInsideLock = true,
                            ),
                        )
                    }
                    WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()
                }
                val guard = WeChatIsolationController.engine.checkScreenshotAllowed()
                if (!guard.allowed || guard.source != WeChatWindowSource.PRIMARY_VERIFIED || !guard.inAppAccountVerified) {
                    return null to "${guard.errorCode.ifBlank { "WECHAT_PRIMARY_UNVERIFIED" }}: 主微信未核验"
                }
                val contact = WeChatIsolationController.engine.getActiveVerifiedContact(now)
                    ?: return null to "CONTACT_UNVERIFIED: 客户联系人未核验"
                if (contact.role != ContactVerificationRole.CUSTOMER ||
                    contact.androidUserId != 0 ||
                    contact.cloneSlot != "primary" ||
                    contact.sourceProof != SOURCE_PROOF_OCR_CONTACT_PROFILE ||
                    contact.serverVerificationId.isBlank() ||
                    contact.isServerReceiptExpired(now)
                ) {
                    return null to "CUSTOMER_CONTACT_REQUIRED: 当前未处于已核验主微信客户单聊"
                }
                if (expectedStableContactId.isNotBlank() && contact.stableContactId != expectedStableContactId.trim()) {
                    return null to "STABLE_CONTACT_MISMATCH: 目标客户微信号不匹配"
                }
                if (contact.windowId <= 0 || currentSinglePrimaryWinId(svc) != contact.windowId) {
                    return null to "WINDOW_CONTEXT_CHANGED: 前台不是已核验客户窗口"
                }
                if (!isPrimaryWindowEnvOk(svc, contact.windowId, allowIme = true)) {
                    return null to "WINDOW_ENV_BLOCKED: 存在异常覆盖窗或账号环境失配"
                }
                return contact to ""
            }

            override suspend fun inspectChatDraft(
                contact: VerifiedContactSession,
                hideImeFirst: Boolean,
            ): WeChatEsp32PinyinDraftController.ChatDraftSnapshot {
                val surroundingBeforeHide = svc.readFocusedLeftOfCaret().orEmpty()
                fun isFullSoftwareKeyboardVisible(): Boolean {
                    val info = svc.inspectImeWindowBounds()
                    val b = info.boundsNorm ?: return false
                    return info.visible && (b[3] - b[1]) > 220
                }
                if (hideImeFirst && isFullSoftwareKeyboardVisible()) {
                    WeChatIsolationController.setPrepareFlowActive(true)
                    try {
                        var tries = 0
                        while (tries < 2 && isFullSoftwareKeyboardVisible()) {
                            val fg = svc.getVisibleAppWindowMetas().singleOrNull()
                            if (fg == null || fg.pkg != WECHAT_PACKAGE || !fg.isFocused) break
                            svc.performGlobalNamedAction("back")
                            delay(750L)
                            tries++
                        }
                    } finally {
                        WeChatIsolationController.setPrepareFlowActive(false)
                        WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()
                    }
                }
                val scan = captureSingleWindow(svc, overlayGate, contact.windowId, allowIme = true) { bmp ->
                    scanBitmap(bmp, contact.displayTitle, includeBubbles = false, includeMessageBubbles = false)
                } ?: return WeChatEsp32PinyinDraftController.ChatDraftSnapshot(
                    ok = false,
                    reason = "CAPTURE_FAILED",
                )
                val surroundingAfter = svc.readFocusedLeftOfCaret().orEmpty().ifBlank { surroundingBeforeHide }
                return WeChatEsp32PinyinDraftController.ChatDraftSnapshot(
                    ok = scan.ok,
                    reason = scan.reason,
                    titleText = scan.titleText,
                    inputBoxNorm = scan.inputGeometry?.boxNorm,
                    inputText = scan.inputText,
                    surroundingText = surroundingAfter,
                    hasSendButton = scan.hasSendButton,
                    sendBoundsNorm = scan.sendBoundsNorm,
                    imeVisible = svc.inspectImeVisibleForReconcile(),
                )
            }

            override suspend fun captureCandidateBlocks(contact: VerifiedContactSession): List<OcrLineBlock> {
                return withTimeoutOrNull(8_000L) {
                    svc.withActiveImeWindowBitmap(
                        overlayGate = null,
                        beforeShotCheck = { isPrimaryWindowEnvOk(svc, contact.windowId, allowIme = true) },
                    ) { imeBmp, imeBoundsNorm ->
                        val iw = imeBmp.width
                        val ih = imeBmp.height
                        if (iw <= 0 || ih <= 0) return@withActiveImeWindowBitmap emptyList()
                        // Detect top of visible IME UI inside translucent full-height InputMethod surfaces (e.g. ColorOS 1080x2256).
                        var firstVisibleY = -1
                        val sampleXs = IntArray(8) { idx -> ((iw * (idx + 1)) / 9).coerceIn(0, iw - 1) }
                        var scanY = 0
                        while (scanY < ih && firstVisibleY < 0) {
                            for (sx in sampleXs) {
                                val alpha = (imeBmp.getPixel(sx, scanY) ushr 24) and 0xFF
                                if (alpha > 24) {
                                    firstVisibleY = (scanY - 8).coerceAtLeast(0)
                                    break
                                }
                            }
                            scanY += 8
                        }
                        if (firstVisibleY < 0) return@withActiveImeWindowBitmap emptyList()
                        val visibleHeight = (ih - firstVisibleY).coerceAtLeast(1)
                        if (visibleHeight < 48) return@withActiveImeWindowBitmap emptyList()
                        val stripBottomPx = if (visibleHeight <= 520) {
                            ih
                        } else {
                            (firstVisibleY + (visibleHeight * 0.40f).toInt()).coerceIn(firstVisibleY + 96, ih)
                        }
                        val rawBlocks = recognizeRegion(imeBmp, 0, firstVisibleY, iw, stripBottomPx, scale = 2)
                        val gx1 = imeBoundsNorm[0]
                        val gy1 = imeBoundsNorm[1]
                        val gw = (imeBoundsNorm[2] - imeBoundsNorm[0]).coerceAtLeast(1)
                        val gh = (imeBoundsNorm[3] - imeBoundsNorm[1]).coerceAtLeast(1)
                        rawBlocks.map { b ->
                            val mapped = intArrayOf(
                                (gx1 + (b.boundsNorm[0] * gw / 1000)).coerceIn(0, 1000),
                                (gy1 + (b.boundsNorm[1] * gh / 1000)).coerceIn(0, 1000),
                                (gx1 + (b.boundsNorm[2] * gw / 1000)).coerceIn(0, 1000),
                                (gy1 + (b.boundsNorm[3] * gh / 1000)).coerceIn(0, 1000),
                            )
                            b.copy(boundsNorm = mapped)
                        }
                    }
                } ?: emptyList()
            }

            override suspend fun readSurroundingLeftText(): String = svc.readFocusedLeftOfCaret().orEmpty()

            override suspend fun clearInputDraft(draft: WeChatEsp32PinyinDraftController.StagedHardwareDraft): Boolean =
                clearDraftOnlyIfProvenOwnText(
                    svc, draft.windowId, draft.stableContactId, draft.serverVerificationId,
                    draft.targetText, System.currentTimeMillis(),
                )

            override suspend fun tapSendAndConfirmBubble(
                contact: VerifiedContactSession,
                expectedText: String,
                sendCenterNorm: Pair<Int, Int>,
            ): Pair<Boolean, String> {
                val winId = contact.windowId
                val preScan = captureSingleWindow(svc, overlayGate, winId, allowIme = true) { bmp ->
                    scanBitmap(bmp, contact.displayTitle, includeBubbles = true, includeMessageBubbles = true)
                } ?: return false to "PRE_TAP_CAPTURE_FAILED"

                val baselineGroups = clusterRightBubbleGroups(preScan.bubbleBlocks)
                    .map { VerifiedSendOcrPolicy.BubbleGroupView(it.text, it.bounds) }
                    .filter { VerifiedSendOcrPolicy.isRightBubbleGroup(it.bounds) }
                    .sortedBy { it.bounds[3] }
                val baselineBottom = baselineGroups.lastOrNull()
                val baselineMatchCount = baselineGroups.count { VerifiedSendOcrPolicy.rightBubbleMatchesText(it.text, expectedText) }

                WeChatIsolationController.setPrepareFlowActive(true)
                try {
                    val bounds = preScan.sendBoundsNorm
                    if (bounds == null || bounds.size != 4 || sendCenterNorm.first !in bounds[0]..bounds[2] ||
                        sendCenterNorm.second !in bounds[1]..bounds[3]
                    ) return false to "SEND_BUTTON_POSITION_CHANGED"
                    val tapCmd = JSONObject()
                        .put("cmd", "tap_abs")
                        .put("x", sendCenterNorm.first)
                        .put("y", sendCenterNorm.second)
                        .toString()
                    val hwImeCheck = svc.inspectFocusedInputMatch(expectedText)
                    if (!preScan.ok || !preScan.hasSendButton ||
                        !isHardwareDraftVerified(hwImeCheck, preScan.inputText, expectedText) ||
                        AgentRuntime.devicePaused.value || currentSinglePrimaryWinId(svc) != contact.windowId ||
                        !VerifiedSendOcrPolicy.sameSession(contact, WeChatIsolationController.engine.getActiveVerifiedContact())
                    ) return false to "PRE_SEND_INPUT_TEXT_MISMATCH"
                    val tapAck = esp32Bridge.sendCommandAndWait(tapCmd, timeoutMs = 3500L)
                    WeChatOcrChatNavigator.recordRecentSelfReply(contact.stableContactId, expectedText)
                    val tapAckOk = !tapAck.isNullOrBlank() && !tapAck.contains("\"ok\":false")
                    if (!tapAckOk) {
                        return false to "ESP32_SEND_TAP_ACK_UNKNOWN"
                    }
                    delay(1200L)
                    WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()

                    val deadline = System.currentTimeMillis() + 8_500L
                    var attempt = 0
                    while (attempt < 3 && System.currentTimeMillis() < deadline) {
                        attempt++
                        val pollScan = captureSingleWindow(svc, overlayGate, winId, allowIme = true) { bmp ->
                            scanBitmap(bmp, contact.displayTitle, includeBubbles = true, includeMessageBubbles = true)
                        }
                        if (pollScan != null && pollScan.ok && pollScan.inputText.isEmpty() &&
                            currentSinglePrimaryWinId(svc) == winId &&
                            VerifiedSendOcrPolicy.sameSession(contact, WeChatIsolationController.engine.getActiveVerifiedContact())
                        ) {
                            val groups = clusterRightBubbleGroups(pollScan.bubbleBlocks).map {
                                VerifiedSendOcrPolicy.BubbleGroupView(it.text, it.bounds)
                            }
                            val found = VerifiedSendOcrPolicy.findConfirmedNewBottomBubble(
                                baselineBottom?.bounds,
                                baselineBottom?.text.orEmpty(),
                                baselineMatchCount,
                                groups,
                                pollScan.inputText,
                                expectedText,
                            )
                            if (found != null) {
                                WeChatOcrChatNavigator.recordConfirmedReply(contact, expectedText)
                                return true to "verified_ocr_send_tap_confirmed"
                            }
                        }
                        delay(500L)
                    }
                    return false to "SEND_BUBBLE_UNCONFIRMED"
                } finally {
                    WeChatIsolationController.setPrepareFlowActive(false)
                    WeChatIsolationController.engine.refreshOcrVerifiedSendContinuity()
                }
            }
        }
    }
}
