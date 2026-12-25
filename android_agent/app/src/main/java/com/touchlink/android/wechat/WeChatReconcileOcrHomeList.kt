package com.touchlink.android.wechat

import android.os.Build
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.overlay.CaptureOverlayGate
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Read-only, on-device OCR corroborator for `observe.snapshot(purpose=unread_reconcile)`
 * when WeChat's accessibility tree is empty (`ZERO_CHILD_ROOT` / zero extracted nodes).
 *
 * Security & privacy invariants:
 * - Runs ONLY for purpose `unread_reconcile` with `includeTree=true` and an empty node list.
 * - Requires an already allowed `PRIMARY_VERIFIED` guard decision with a fresh, matching
 *   primary WeChat identity proof (`guardDecision.observedWechatId == boundWechatId`, which
 *   the guard only emits when `verifiedPrimaryByOcr` has a fresh Me-tab proof for this window).
 * - Captures ONLY the single focused primary WeChat window via Android 14+
 *   `AccessibilityService.takeScreenshotOfWindow`, and sends ONLY small top/bottom strips
 *   to on-device ML Kit OCR. Bitmaps are always recycled and never uploaded.
 * - Never synthesizes unread badges or customer rows. Emits only OCR-verified structural
 *   landmarks (top title "微信" and bottom tabs 微信/通讯录/发现/我) in real pixel bounds.
 */
internal object WeChatReconcileOcrHomeList {
    internal const val TIMEOUT_MS = 14_000L

    private fun diagLog(msg: String) {
        val line = "[OCR_REC] " + msg.removePrefix("[OCR_REC] ")
        runCatching { android.util.Log.i("TouchLink", line) }
        runCatching { com.touchlink.android.agent.AgentRuntime.log("OCR_REC", line.removePrefix("[OCR_REC] ")) }
    }

    private val WRONG_TOP_TITLES = setOf(
        "通讯录", "发现", "我", "设置", "聊天信息", "添加朋友", "发起群聊", "小程序",
        "公众号", "视频号", "朋友圈", "支付与服务", "收藏", "卡包", "表情",
    )

    private val BOTTOM_LABELS = listOf("微信", "通讯录", "发现", "我")

    private val BLOCKED_OVERLAY_KEYWORDS = listOf(
        "选择分身", "应用分身", "微信分身", "多开", "双开",
        "切换帐号", "切换账号", "登录", "注册", "验证码",
        "立即开始", "始终允许", "屏幕共享", "投屏",
        "Cancel", "Allow", "Start now",
    )

    private val TOP_UNREAD_REGEX = Regex("^微信\\s*[\\(（]\\s*(\\d+|99\\+)\\s*[\\)）]$")
    private val TOP_UNREAD_SUFFIX_REGEX = Regex("^[\\(（]\\s*(\\d+|99\\+)\\s*[\\)）]$")

    internal data class EnvCheck(
        val eligible: Boolean,
        val reason: String,
    )

    internal data class WindowProbe(
        val windowId: Int,
        val windowTitle: String,
        val activity: String,
        val imeVisible: Boolean,
        val hasFocusedEditable: Boolean,
        val unexpectedOverlay: Boolean,
        val fullWidthPx: Int,
        val fullHeightPx: Int,
        val bottomPixelReader: (Int, Int) -> Int,
        val topPixelReader: (Int, Int) -> Int = { _, _ -> 0 },
        val topOcr: suspend () -> List<OcrLineBlock>,
        val bottomOcr: suspend () -> List<OcrLineBlock>,
        val bottomRoiOcr: suspend (IntArray) -> List<OcrLineBlock> = { emptyList() },
        val release: () -> Unit,
    )

    internal fun evaluateEnvironment(
        purpose: String,
        includeTree: Boolean,
        includeScreenshot: Boolean,
        currentNodeCount: Int,
        imeVisible: Boolean,
        screenUnlocked: Boolean,
        hasA11y: Boolean,
        pkg: String,
        activity: String,
        guardDecision: GuardDecision,
        expectedBoundWechatId: String,
        cloneSlotWire: String,
        inAppAccountSwitched: Boolean,
        cloneOrChooserActive: Boolean,
        hasOcrConsentOrContinuity: Boolean,
        visibleWindows: List<VisibleWindowMeta>,
        expectedWindowId: Int,
    ): EnvCheck {
        fun reject(r: String): EnvCheck {
            diagLog(
                "[OCR_REC] env_reject=$r pkg=$pkg act=$activity ime=$imeVisible unlocked=$screenUnlocked a11y=$hasA11y " +
                    "guard=${guardDecision.allowed}/${guardDecision.source}/${guardDecision.inAppAccountVerified}/${guardDecision.observedWechatId} " +
                    "expId=$expectedBoundWechatId slot=$cloneSlotWire switched=$inAppAccountSwitched clone=$cloneOrChooserActive " +
                    "consent=$hasOcrConsentOrContinuity wins=${visibleWindows.size} expWin=$expectedWindowId metas=" +
                    visibleWindows.joinToString(";") { "${it.windowId}:${it.pkg}:${it.isFocused}/${it.isActive}:dlg=${it.isDialog}:rr=${it.rootReadable}:u=${it.osWindowUserMatchPrimary}:t=${it.windowTitle}" },
            )
            return EnvCheck(false, r)
        }
        if (purpose.trim() != OBSERVE_PURPOSE_UNREAD_RECONCILE) return reject("purpose")
        if (!includeTree || includeScreenshot || currentNodeCount > 0) return reject("not_empty_tree_observe")
        if (!screenUnlocked) return reject("screen_locked")
        if (!hasA11y) return reject("a11y_disabled")
        if (pkg != WECHAT_PACKAGE) return reject("pkg_not_wechat")
        if (WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(activity, emptyList())) {
            return reject("login_screen")
        }
        if (imeVisible) return reject("ime_visible")
        if (!guardDecision.allowed || guardDecision.source != WeChatWindowSource.PRIMARY_VERIFIED) {
            return reject("guard_not_primary")
        }
        if (!guardDecision.inAppAccountVerified) return reject("guard_account_unverified")
        val expectedId = expectedBoundWechatId.trim()
        if (expectedId.isEmpty() || guardDecision.observedWechatId.trim() != expectedId) {
            return reject("account_mismatch")
        }
        if (cloneSlotWire != WeChatSlot.PRIMARY.wire || inAppAccountSwitched || cloneOrChooserActive) {
            return reject("slot_or_clone")
        }
        if (hasOcrConsentOrContinuity) return reject("consent_or_continuity")
        if (expectedWindowId <= 0 || visibleWindows.size != 1) return reject("window_count")
        val win = visibleWindows.single()
        if (win.windowId != expectedWindowId || !win.isFocused || !win.isActive) {
            return reject("window_not_focused")
        }
        if (win.pkg.trim() != WECHAT_PACKAGE || win.osWindowUserMatchPrimary == false || !win.rootReadable) {
            return reject("window_pkg_or_root")
        }
        if (win.isDialog || WeChatInAppAccountDetector.hasCloneTitleMarker(win.windowTitle) ||
            WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(win.windowTitle)
        ) {
            return reject("window_dialog_or_title")
        }
        return EnvCheck(true, "ok")
    }

    internal suspend fun resolveStructuralNodes(
        purpose: String,
        includeTree: Boolean,
        includeScreenshot: Boolean,
        currentNodeCount: Int,
        imeVisible: Boolean,
        screenUnlocked: Boolean,
        hasA11y: Boolean,
        pkg: String,
        activity: String,
        guardDecision: GuardDecision,
        expectedBoundWechatId: String,
        cloneSlotWire: String,
        inAppAccountSwitched: Boolean,
        cloneOrChooserActive: Boolean,
        hasOcrConsentOrContinuity: Boolean,
        visibleWindows: List<VisibleWindowMeta>,
        expectedWindowId: Int,
        loadProbe: suspend (expectedWindowId: Int) -> Pair<WindowProbe?, String>,
        postShotCheck: (expectedWindowId: Int, probe: WindowProbe) -> Boolean,
    ): List<UiNodeSummary>? {
        val env = evaluateEnvironment(
            purpose = purpose,
            includeTree = includeTree,
            includeScreenshot = includeScreenshot,
            currentNodeCount = currentNodeCount,
            imeVisible = imeVisible,
            screenUnlocked = screenUnlocked,
            hasA11y = hasA11y,
            pkg = pkg,
            activity = activity,
            guardDecision = guardDecision,
            expectedBoundWechatId = expectedBoundWechatId,
            cloneSlotWire = cloneSlotWire,
            inAppAccountSwitched = inAppAccountSwitched,
            cloneOrChooserActive = cloneOrChooserActive,
            hasOcrConsentOrContinuity = hasOcrConsentOrContinuity,
            visibleWindows = visibleWindows,
            expectedWindowId = expectedWindowId,
        )
        if (!env.eligible) return null

        val result = withTimeoutOrNull(TIMEOUT_MS) {
            val loaded: Pair<WindowProbe?, String>? = try {
                loadProbe(expectedWindowId)
            } catch (t: Throwable) {
                diagLog("[OCR_REC] loadProbe threw ${t.javaClass.simpleName}: ${t.message}")
                null
            }
            diagLog("[OCR_REC] loadProbe result=${loaded?.second} hasProbe=${loaded?.first != null}")
            val probe: WindowProbe = loaded?.first ?: return@withTimeoutOrNull null
            try {
                diagLog("[OCR_REC] probe w=${probe.fullWidthPx}x${probe.fullHeightPx} ime=${probe.imeVisible} edit=${probe.hasFocusedEditable} overlay=${probe.unexpectedOverlay}")
                if (probe.windowId != expectedWindowId || probe.imeVisible || probe.hasFocusedEditable || probe.unexpectedOverlay) {
                    return@withTimeoutOrNull null
                }
                val rawTop: List<OcrLineBlock>
                val rawBottom: List<OcrLineBlock>
                try {
                    rawTop = probe.topOcr()
                    rawBottom = probe.bottomOcr()
                } catch (t: Throwable) {
                    diagLog("[OCR_REC] ocr threw ${t.javaClass.simpleName}: ${t.message}")
                    return@withTimeoutOrNull null
                }
                diagLog(
                    "[OCR_REC] rawTop=" + rawTop.joinToString("|") { "${it.text}@${it.boundsNorm.joinToString(",")}:${it.confidence}" } +
                        " rawBottom=" + rawBottom.joinToString("|") { "${it.text}@${it.boundsNorm.joinToString(",")}:${it.confidence}" },
                )

                if (!postShotCheck(expectedWindowId, probe)) {
                    diagLog("[OCR_REC] early postShotCheck=false")
                    return@withTimeoutOrNull null
                }

                val ctx = svcOrNullContext()
                val topBlocks = corroborateStripBlocks(
                    blocks = rawTop,
                    widthPx = probe.fullWidthPx,
                    heightPx = probe.fullHeightPx,
                    pixelReader = probe.topPixelReader,
                    context = ctx,
                )
                var bottomBlocks = corroborateStripBlocks(
                    blocks = rawBottom,
                    widthPx = probe.fullWidthPx,
                    heightPx = probe.fullHeightPx,
                    pixelReader = probe.bottomPixelReader,
                    context = ctx,
                )
                // ROI fallback for missing bottom tab labels (3x upscaled ML Kit + PP-OCR on slot label band)
                for ((label, roi) in BOTTOM_TAB_LABEL_ROIS) {
                    if (!probe.unexpectedOverlay && !hasUniqueLabelHit(bottomBlocks, label, probe.fullHeightPx)) {
                        val extra = runCatching { withTimeoutOrNull(3500L) { probe.bottomRoiOcr(roi) } ?: emptyList() }
                            .getOrDefault(emptyList())
                            .filter { b ->
                                b.boundsNorm.size == 4 &&
                                    b.boundsNorm[0] >= roi[0] - 20 && b.boundsNorm[2] <= roi[2] + 20 &&
                                    b.boundsNorm[1] >= roi[1] - 15 && b.boundsNorm[3] <= roi[3] + 15
                            }
                        val enrichedExtra = corroborateStripBlocks(
                            blocks = extra,
                            widthPx = probe.fullWidthPx,
                            heightPx = probe.fullHeightPx,
                            pixelReader = probe.bottomPixelReader,
                            context = ctx,
                        )
                        val best = enrichedExtra
                            .filter { (reliableCompact(it) ?: "") == label }
                            .maxByOrNull { effectiveConfidence(it) }
                        if (best != null) {
                            bottomBlocks = bottomBlocks.filterNot { overlapHorizAndVert(it.boundsNorm, best.boundsNorm) } + best
                            diagLog("[OCR_REC] roiFilled label=$label text=${best.text} conf=${effectiveConfidence(best)} b=${best.boundsNorm.joinToString(",")}")
                        }
                    }
                }
                diagLog(
                    "[OCR_REC] enrichedTop=" + topBlocks.joinToString("|") { "${it.text}/${it.secondaryText}@${it.boundsNorm.joinToString(",")}:${it.confidence}/${it.secondaryConfidence}" } +
                        " enrichedBottom=" + bottomBlocks.joinToString("|") { "${it.text}/${it.secondaryText}@${it.boundsNorm.joinToString(",")}:${it.confidence}/${it.secondaryConfidence}" },
                )

                if (!postShotCheck(expectedWindowId, probe)) {
                    diagLog("[OCR_REC] postShotCheck=false after enrichment")
                    return@withTimeoutOrNull null
                }
                val (ok, nodes) = matchHomeListNodes(
                    fullWidthPx = probe.fullWidthPx,
                    fullHeightPx = probe.fullHeightPx,
                    topOcrBlocks = topBlocks,
                    bottomOcrBlocks = bottomBlocks,
                    bottomPixelReader = probe.bottomPixelReader,
                )
                diagLog("[OCR_REC] matchHomeListNodes ok=$ok count=${nodes.size}")
                if (ok) nodes else null
            } finally {
                runCatching { probe.release() }
            }
        }
        if (result == null) diagLog("[OCR_REC] resolve result NULL (timeout or early return)")
        return result
    }

    private val TAB_CX_BANDS: Map<String, IntRange> = mapOf(
        "微信" to 40..255,
        "通讯录" to 256..505,
        "发现" to 506..755,
        "我" to 756..965,
    )

    private val BOTTOM_TAB_LABEL_ROIS: List<Pair<String, IntArray>> = listOf(
        "微信" to intArrayOf(75, 944, 175, 982),
        "通讯录" to intArrayOf(320, 944, 430, 982),
        "发现" to intArrayOf(580, 944, 670, 982),
        "我" to intArrayOf(845, 944, 905, 982),
    )

    private fun svcOrNullContext(): android.content.Context? = runCatching {
        AgentAccessibilityService.instance?.applicationContext
    }.getOrNull()

    private fun effectiveConfidence(b: OcrLineBlock): Float = max(
        if (WeChatChatBackfillVerifier.hasValidHighConfidence(b.confidence)) b.confidence else 0f,
        if (WeChatChatBackfillVerifier.hasValidHighConfidence(b.secondaryConfidence)) b.secondaryConfidence else 0f,
    )

    private fun overlapHorizAndVert(a: IntArray, b: IntArray): Boolean {
        if (a.size != 4 || b.size != 4) return false
        val ox = min(a[2], b[2]) - max(a[0], b[0])
        val oy = min(a[3], b[3]) - max(a[1], b[1])
        return ox > 0 && oy > 0
    }

    private suspend fun corroborateStripBlocks(
        blocks: List<OcrLineBlock>,
        widthPx: Int,
        heightPx: Int,
        pixelReader: (Int, Int) -> Int,
        context: android.content.Context?,
    ): List<OcrLineBlock> {
        if (context == null || blocks.isEmpty()) return blocks
        val hasLow = blocks.any { b ->
            val pLow = !WeChatChatBackfillVerifier.hasValidHighConfidence(b.confidence)
            val sLow = !WeChatChatBackfillVerifier.hasValidHighConfidence(b.secondaryConfidence)
            pLow && sLow
        }
        if (!hasLow) return blocks
        return withTimeoutOrNull(3500L) {
            val verifier = LocalScreenOcrCapture.openOptionalSecondPassVerifier(context)
                ?: return@withTimeoutOrNull blocks
            try {
                LocalScreenOcrCapture.corroborateLowConfidenceBlocks(
                    blocks = blocks,
                    widthPx = widthPx,
                    heightPx = heightPx,
                    pixelReader = pixelReader,
                    verifier = verifier,
                    perStageTimeoutMs = 2500L,
                )
            } finally {
                runCatching { verifier.close() }
            }
        } ?: blocks
    }

    private fun isLabelCandidateBlock(b: OcrLineBlock, minBottomNorm: Int): Boolean {
        if (b.boundsNorm.size != 4 || b.boundsNorm[1] < minBottomNorm || b.boundsNorm[3] > 1000) return false
        if (reliableCompact(b) == null) return false
        val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
        return cy in 895..995
    }

    private fun hasUniqueLabelHit(blocks: List<OcrLineBlock>, label: String, heightPx: Int): Boolean {
        val slices = WeChatListUnreadEvidenceAnalyzer.computeBandSlices((heightPx * 0.4545f).toInt().coerceAtLeast(1), heightPx)
        val minBottomNorm = slices?.let { (((it.bottomBandTopPx * 1000) + heightPx - 1) / heightPx).coerceIn(880, 930) } ?: 892
        val band = TAB_CX_BANDS[label] ?: return false
        val hits = mutableListOf<IntArray>()
        for (b in blocks.filter { isLabelCandidateBlock(it, minBottomNorm) }) {
            val cx = (b.boundsNorm[0] + b.boundsNorm[2]) / 2
            if (reliableCompact(b) == label && cx in band) hits.add(b.boundsNorm)
        }
        if (hits.isEmpty()) {
            hits += findFragmentMergedLabelBounds(
                blocks.filter { isLabelCandidateBlock(it, minBottomNorm) },
                label,
                band,
            )
        }
        return hits.size == 1
    }

    private fun findFragmentMergedLabelBounds(
        candidates: List<OcrLineBlock>,
        label: String,
        band: IntRange,
    ): List<IntArray> {
        val sorted = candidates.sortedBy { it.boundsNorm[0] }
        val out = mutableListOf<IntArray>()
        for (i in sorted.indices) {
            val a = sorted[i]
            val ta = reliableCompact(a) ?: continue
            val cyA = (a.boundsNorm[1] + a.boundsNorm[3]) / 2
            for (j in i + 1 until sorted.size) {
                val b = sorted[j]
                if (b.boundsNorm[0] - a.boundsNorm[2] > 40) break
                val tb = reliableCompact(b) ?: continue
                val cyB = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
                if (abs(cyA - cyB) > 18) continue
                if (b.boundsNorm[0] < a.boundsNorm[2] - 6) continue
                val merged = ta + tb
                val x1 = min(a.boundsNorm[0], b.boundsNorm[0])
                val x2 = max(a.boundsNorm[2], b.boundsNorm[2])
                val y1 = min(a.boundsNorm[1], b.boundsNorm[1])
                val y2 = max(a.boundsNorm[3], b.boundsNorm[3])
                val cx = (x1 + x2) / 2
                if (merged == label && cx in band) {
                    out.add(intArrayOf(x1, y1, x2, y2))
                }
            }
        }
        return out.distinctBy { it.joinToString(",") }
    }

    private fun reliableText(b: OcrLineBlock): String? {
        val primary = b.text.filterNot { it.isWhitespace() }
        if (WeChatChatBackfillVerifier.hasValidHighConfidence(b.confidence) && primary.isNotEmpty()) {
            return b.text.trim()
        }
        val secondary = b.secondaryText.filterNot { it.isWhitespace() }
        if (WeChatChatBackfillVerifier.hasValidHighConfidence(b.secondaryConfidence) && secondary.isNotEmpty()) {
            return b.secondaryText.trim()
        }
        return null
    }

    private fun reliableCompact(b: OcrLineBlock): String? = reliableText(b)?.filterNot { it.isWhitespace() }

    private fun isGreenPixel(argb: Int): Boolean {
        val alpha = (argb ushr 24) and 0xFF
        if (alpha < 128) return false
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return g >= 115 && (g - r) >= 35 && (g - b) >= 22
    }

    private fun isRedBadgePixel(argb: Int): Boolean {
        val alpha = (argb ushr 24) and 0xFF
        if (alpha < 128) return false
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return r >= 170 && (r - g) >= 55 && (r - b) >= 55
    }

    private fun pxBoundsFromNorm(b: IntArray, w: Int, h: Int): IntArray = intArrayOf(
        ((b[0].coerceIn(0, 1000) * w) / 1000).coerceIn(0, w - 1),
        ((b[1].coerceIn(0, 1000) * h) / 1000).coerceIn(0, h - 1),
        ((b[2].coerceIn(0, 1000) * w + 999) / 1000).coerceIn(1, w),
        ((b[3].coerceIn(0, 1000) * h + 999) / 1000).coerceIn(1, h),
    ).let { arr ->
        if (arr[2] <= arr[0]) arr[2] = (arr[0] + 1).coerceAtMost(w)
        if (arr[3] <= arr[1]) arr[3] = (arr[1] + 1).coerceAtMost(h)
        arr
    }

    internal fun matchHomeListNodes(
        fullWidthPx: Int,
        fullHeightPx: Int,
        topOcrBlocks: List<OcrLineBlock>,
        bottomOcrBlocks: List<OcrLineBlock>,
        bottomPixelReader: (Int, Int) -> Int,
    ): Pair<Boolean, List<UiNodeSummary>> {
        val slices = WeChatListUnreadEvidenceAnalyzer.computeBandSlices(fullWidthPx, fullHeightPx)
            ?: return false to emptyList()
        val maxTopNorm = ((slices.topBandBottomPx * 1000) / fullHeightPx).coerceIn(80, 120)
        val minBottomNorm = (((slices.bottomBandTopPx * 1000) + fullHeightPx - 1) / fullHeightPx).coerceIn(880, 930)

        val cleanTop = topOcrBlocks.filter { b ->
            b.boundsNorm.size == 4 && b.boundsNorm[1] >= 0 && b.boundsNorm[3] <= maxTopNorm && reliableText(b) != null
        }
        val cleanBottom = bottomOcrBlocks.filter { b ->
            b.boundsNorm.size == 4 && b.boundsNorm[1] >= minBottomNorm && b.boundsNorm[3] <= 1000 && reliableText(b) != null
        }
        val hasBlocked = (cleanTop + cleanBottom).any { b ->
            val t = reliableText(b).orEmpty()
            BLOCKED_OVERLAY_KEYWORDS.any { kw -> t.contains(kw, ignoreCase = true) }
        }
        if (hasBlocked) return false to emptyList()

        val headerBlocks = cleanTop.filter { b ->
            val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
            cy in 32..110
        }
        if (headerBlocks.any { b ->
                val c = reliableCompact(b).orEmpty()
                c in WRONG_TOP_TITLES || c.startsWith("<") || c.startsWith("返回")
            }
        ) {
            return false to emptyList()
        }

        data class TopHit(val text: String, val cy: Int, val bounds: IntArray)
        val topHits = mutableListOf<TopHit>()
        for (b in headerBlocks) {
            val txt = reliableText(b).orEmpty()
            val compact = txt.filterNot { it.isWhitespace() }
            val isPlain = compact == "微信"
            val isUnread = TOP_UNREAD_REGEX.matches(compact)
            if ((isPlain || isUnread) && b.boundsNorm[0] in 15..650) {
                topHits.add(TopHit(if (isPlain) "微信" else compact, (b.boundsNorm[1] + b.boundsNorm[3]) / 2, b.boundsNorm))
            }
        }
        if (topHits.isEmpty()) {
            for (wx in headerBlocks.filter { reliableCompact(it) == "微信" && it.boundsNorm[0] in 15..650 }) {
                val wxCy = (wx.boundsNorm[1] + wx.boundsNorm[3]) / 2
                val adj = headerBlocks.firstOrNull { suf ->
                    suf !== wx &&
                        abs(((suf.boundsNorm[1] + suf.boundsNorm[3]) / 2) - wxCy) <= 22 &&
                        suf.boundsNorm[0] >= wx.boundsNorm[2] - 8 &&
                        suf.boundsNorm[0] - wx.boundsNorm[2] <= 36 &&
                        TOP_UNREAD_SUFFIX_REGEX.matches(reliableCompact(suf).orEmpty())
                }
                if (adj != null) {
                    topHits.add(
                        TopHit(
                            text = "微信",
                            cy = wxCy,
                            bounds = intArrayOf(
                                wx.boundsNorm[0],
                                min(wx.boundsNorm[1], adj.boundsNorm[1]),
                                max(wx.boundsNorm[2], adj.boundsNorm[2]),
                                max(wx.boundsNorm[3], adj.boundsNorm[3]),
                            ),
                        )
                    )
                }
            }
        }
        if (topHits.size != 1) return false to emptyList()
        val topHeader = topHits.single()

        val labelCandidates = cleanBottom.filter { b ->
            val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
            cy in 895..995
        }
        val matchedTabs = LinkedHashMap<String, OcrLineBlock>()
        val usedBounds = mutableListOf<IntArray>()
        for (label in BOTTOM_LABELS) {
            val band = TAB_CX_BANDS[label] ?: return false to emptyList()
            data class Cand(val text: String, val bounds: IntArray)
            val cands = mutableListOf<Cand>()
            for (b in labelCandidates) {
                val cx = (b.boundsNorm[0] + b.boundsNorm[2]) / 2
                if (reliableCompact(b) == label && cx in band) {
                    cands.add(Cand(b.text.trim(), b.boundsNorm))
                }
            }
            if (cands.isEmpty()) {
                for (bounds in findFragmentMergedLabelBounds(labelCandidates, label, band)) {
                    cands.add(Cand(label, bounds))
                }
            }
            val valid = cands.filter { c ->
                usedBounds.none { u -> overlapHorizAndVert(c.bounds, u) }
            }
            if (valid.size != 1) {
                diagLog("[OCR_REC] tabMatchFail label=$label valid=${valid.size} allCands=${cands.size}")
                return false to emptyList()
            }
            val cb = valid.single().bounds
            usedBounds.add(cb)
            matchedTabs[label] = OcrLineBlock(text = valid.single().text, boundsNorm = cb)
        }
        val tabBlocks = BOTTOM_LABELS.map { matchedTabs.getValue(it) }
        val tabCxs = tabBlocks.map { (it.boundsNorm[0] + it.boundsNorm[2]) / 2 }
        val tabCys = tabBlocks.map { (it.boundsNorm[1] + it.boundsNorm[3]) / 2 }
        if ((tabCys.max() - tabCys.min()) > 28 || (tabCys.min() - topHeader.cy) < 700) {
            return false to emptyList()
        }
        if (!(tabCxs[0] in 40..255 && tabCxs[1] in 256..505 && tabCxs[2] in 506..755 && tabCxs[3] in 756..965 &&
                tabCxs[0] < tabCxs[1] && tabCxs[1] < tabCxs[2] && tabCxs[2] < tabCxs[3])) {
            return false to emptyList()
        }
        val gaps = listOf(tabCxs[1] - tabCxs[0], tabCxs[2] - tabCxs[1], tabCxs[3] - tabCxs[2])
        if (gaps.min() < 150 || gaps.max() > 350 || (gaps.max() - gaps.min()) > 105) {
            return false to emptyList()
        }

        var totalRed = 0
        var totalSamples = 0
        for (py in slices.bottomBandTopPx until fullHeightPx step 2) {
            for (px in 0 until fullWidthPx step 2) {
                totalSamples++
                if (isRedBadgePixel(bottomPixelReader(px, py))) totalRed++
            }
        }
        if (totalSamples > 0 && totalRed * 5 > totalSamples) return false to emptyList()

        val labelTopNorm = tabBlocks.minOf { it.boundsNorm[1] }
        val labelBottomNorm = tabBlocks.maxOf { it.boundsNorm[3] }
        val iconTopPx = max(slices.bottomBandTopPx, (((labelTopNorm - 75).coerceAtLeast(minBottomNorm)) * fullHeightPx) / 1000)
        val tabBottomPx = min(fullHeightPx - 1, (((labelBottomNorm + 6).coerceAtMost(998)) * fullHeightPx) / 1000)
        val tabHalfWPx = max(12, (fullWidthPx * 90) / 1000)
        val greenCounts = IntArray(4)
        for (idx in 0 until 4) {
            val cxPx = (tabCxs[idx] * fullWidthPx) / 1000
            val x1 = (cxPx - tabHalfWPx).coerceIn(0, fullWidthPx - 1)
            val x2 = (cxPx + tabHalfWPx).coerceIn(x1, fullWidthPx - 1)
            var g = 0
            for (py in iconTopPx..tabBottomPx) {
                for (px in x1..x2) {
                    if (isGreenPixel(bottomPixelReader(px, py))) g++
                }
            }
            greenCounts[idx] = g
        }
        val boxW = (tabHalfWPx * 2 + 1).coerceAtLeast(1)
        val boxH = (tabBottomPx - iconTopPx + 1).coerceAtLeast(1)
        val minGreen = max(8, ((boxW.toLong() * boxH.toLong()) * 8L / 1000L).toInt())
        val maxOtherGreen = max(greenCounts[1], max(greenCounts[2], greenCounts[3]))
        if (greenCounts[0] < minGreen || maxOtherGreen > max(4, greenCounts[0] / 4)) {
            return false to emptyList()
        }

        val nodes = ArrayList<UiNodeSummary>(5)
        // UiNodeSummary.bounds is normalized 0..1000 (matching UiTreeExtractor.rectToNorm)
        nodes.add(
            UiNodeSummary(
                id = 9001,
                cls = "android.widget.TextView",
                res = "",
                text = topHeader.text,
                desc = "",
                bounds = topHeader.bounds.copyOf(),
                flags = emptyList(),
                src = "ocr",
            )
        )
        BOTTOM_LABELS.forEachIndexed { idx, label ->
            nodes.add(
                UiNodeSummary(
                    id = 9002 + idx,
                    cls = "android.widget.TextView",
                    res = "",
                    text = label,
                    desc = "",
                    bounds = tabBlocks[idx].boundsNorm.copyOf(),
                    flags = emptyList(),
                    src = "ocr",
                )
            )
        }
        return true to nodes
    }

    suspend fun captureLiveProbe(
        svc: AgentAccessibilityService,
        overlayGate: CaptureOverlayGate?,
        expectedWindowId: Int,
        activity: String,
    ): Pair<WindowProbe?, String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || expectedWindowId <= 0) {
            return null to "unsupported_or_bad_window"
        }
        fun overlayOk(): Boolean {
            val (sw, sh) = svc.getScreenSize()
            return !svc.hasUnexpectedOverlayForOcrReconcile(sw, sh)
        }
        val (reason, crops) = svc.capturePrimaryWeChatWindowForUnreadEvidence(
            expectedWindowId = expectedWindowId,
            overlayGate = overlayGate,
            beforeShotCheck = {
                val liveMetas = svc.getVisibleAppWindowMetas()
                val lSingle = liveMetas.singleOrNull()
                svc.isDeviceInteractiveAndUnlocked() &&
                    liveMetas.size == 1 &&
                    lSingle != null &&
                    lSingle.windowId == expectedWindowId &&
                    lSingle.pkg == WECHAT_PACKAGE &&
                    lSingle.isFocused &&
                    lSingle.isActive &&
                    !lSingle.isDialog &&
                    !WeChatInAppAccountDetector.hasCloneTitleMarker(lSingle.windowTitle) &&
                    !WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(lSingle.windowTitle) &&
                    !svc.inspectImeVisibleForReconcile() &&
                    overlayOk()
            },
        )
        if (reason != null || crops == null) {
            crops?.recycle()
            return null to (reason?.name ?: "no_crops")
        }
        val cropsLease = WeChatListUnreadEvidenceCoordinator.BitmapResourceLease { crops.recycle() }
        val fullW = crops.fullWidthPx
        val fullH = crops.fullHeightPx
        val bottomTopPx = crops.bottomBandTopPx
        val freshMetas = svc.getVisibleAppWindowMetas()
        val freshSingle = freshMetas.singleOrNull()
        val probe = WindowProbe(
            windowId = expectedWindowId,
            windowTitle = freshSingle?.windowTitle.orEmpty(),
            activity = activity,
            imeVisible = svc.inspectImeVisibleForReconcile(),
            hasFocusedEditable = svc.hasFocusedEditableInput(),
            unexpectedOverlay = !overlayOk(),
            fullWidthPx = fullW,
            fullHeightPx = fullH,
            bottomPixelReader = { px, py -> crops.readBottomPixel(px, py) },
            topPixelReader = { px, py ->
                if (crops.topCropBitmap.isRecycled || px !in 0 until fullW || py !in 0 until crops.topBandBottomPx) 0
                else runCatching { crops.topCropBitmap.getPixel(px, py) }.getOrDefault(0)
            },
            topOcr = {
                recognizeStripToFullNorm(crops.topCropBitmap, cropsLease, 0, fullW, fullH)
            },
            bottomOcr = {
                recognizeStripToFullNorm(crops.bottomCropBitmap, cropsLease, bottomTopPx, fullW, fullH)
            },
            bottomRoiOcr = { roiNorm ->
                recognizeBottomLabelRoiUpscaled(crops.bottomCropBitmap, bottomTopPx, fullW, fullH, roiNorm)
            },
            release = { cropsLease.release() },
        )
        return probe to "ok"
    }

    fun verifyLivePostShot(
        svc: AgentAccessibilityService,
        engine: WeChatGuardEngine,
        expectedBoundWechatId: String,
        preGuard: GuardDecision,
        expectedWindowId: Int,
        probe: WindowProbe,
    ): Boolean {
        val liveMetas = svc.getVisibleAppWindowMetas()
        val lSingle = liveMetas.singleOrNull()
        val (sw, sh) = svc.getScreenSize()
        val liveGuard = engine.checkScreenshotAllowed()
        val curEngine = engine.snapshotUnreadEvidenceEngineState()
        diagLog(
            "[OCR_REC] postDetail unlocked=${svc.isDeviceInteractiveAndUnlocked()} wins=${liveMetas.size} " +
                "winOk=${lSingle != null && lSingle.windowId == expectedWindowId && lSingle.pkg == WECHAT_PACKAGE && lSingle.isFocused && lSingle.isActive && !lSingle.isDialog && lSingle.osWindowUserMatchPrimary != false} " +
                "titleBad=${lSingle != null && (WeChatInAppAccountDetector.hasCloneTitleMarker(lSingle.windowTitle) || WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(lSingle.windowTitle))} " +
                "ime=${svc.inspectImeVisibleForReconcile()} edit=${svc.hasFocusedEditableInput()} overlay=${svc.hasUnexpectedOverlayForOcrReconcile(sw, sh)} " +
                "consent=${curEngine.hasOcrConsentSuspension} cont=${curEngine.hasContinuityVerification} sw=${curEngine.inAppAccountSwitched} clone=${curEngine.cloneOrChooserActive} " +
                "liveGuard=${liveGuard.allowed}/${liveGuard.source}/${liveGuard.inAppAccountVerified}/${liveGuard.observedWechatId} preId=${preGuard.observedWechatId} expId=$expectedBoundWechatId",
        )
        return svc.isDeviceInteractiveAndUnlocked() &&
            liveMetas.size == 1 &&
            lSingle != null &&
            lSingle.windowId == expectedWindowId &&
            lSingle.pkg == WECHAT_PACKAGE &&
            lSingle.isFocused &&
            lSingle.isActive &&
            !lSingle.isDialog &&
            lSingle.osWindowUserMatchPrimary != false &&
            !WeChatInAppAccountDetector.hasCloneTitleMarker(lSingle.windowTitle) &&
            !WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(lSingle.windowTitle) &&
            !svc.inspectImeVisibleForReconcile() &&
            !svc.hasFocusedEditableInput() &&
            !svc.hasUnexpectedOverlayForOcrReconcile(sw, sh) &&
            !curEngine.hasOcrConsentSuspension &&
            !curEngine.hasContinuityVerification &&
            !curEngine.inAppAccountSwitched &&
            !curEngine.cloneOrChooserActive &&
            liveGuard.allowed &&
            liveGuard.source == WeChatWindowSource.PRIMARY_VERIFIED &&
            liveGuard.inAppAccountVerified &&
            liveGuard.observedWechatId.trim() == expectedBoundWechatId.trim() &&
            liveGuard.observedWechatId.trim() == preGuard.observedWechatId.trim() &&
            probe.fullWidthPx > 0 && probe.fullHeightPx > 0
    }

    private suspend fun recognizeBottomLabelRoiUpscaled(
        bottomCrop: android.graphics.Bitmap,
        bottomBandTopPx: Int,
        fullW: Int,
        fullH: Int,
        roiNorm: IntArray,
    ): List<OcrLineBlock> {
        if (bottomCrop.isRecycled || roiNorm.size != 4 || fullW <= 0 || fullH <= 0) return emptyList()
        var rawPatch: android.graphics.Bitmap? = null
        var scaled: android.graphics.Bitmap? = null
        return try {
            val padX = (fullW * 12) / 1000
            val x1 = ((roiNorm[0] * fullW) / 1000 - padX).coerceIn(0, bottomCrop.width - 1)
            val x2 = ((roiNorm[2] * fullW) / 1000 + padX).coerceIn(x1 + 1, bottomCrop.width)
            val y1Global = ((roiNorm[1] * fullH) / 1000).coerceIn(bottomBandTopPx, fullH - 2)
            val y2Global = ((roiNorm[3] * fullH) / 1000).coerceIn(y1Global + 2, fullH)
            val localY1 = (y1Global - bottomBandTopPx).coerceIn(0, bottomCrop.height - 2)
            val localY2 = (y2Global - bottomBandTopPx).coerceIn(localY1 + 2, bottomCrop.height)
            val roiW = (x2 - x1).coerceAtLeast(1)
            val roiH = (localY2 - localY1).coerceAtLeast(1)
            val patch = android.graphics.Bitmap.createBitmap(bottomCrop, x1, localY1, roiW, roiH)
            rawPatch = patch
            val sBmp = android.graphics.Bitmap.createScaledBitmap(
                patch,
                (roiW * 3).coerceAtMost(480),
                (roiH * 3).coerceAtMost(240),
                true,
            )
            scaled = sBmp
            val sW = sBmp.width.coerceAtLeast(1)
            val sH = sBmp.height.coerceAtLeast(1)
            withTimeoutOrNull(3000L) {
                suspendCancellableCoroutine<List<OcrLineBlock>> { cont ->
                    val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                    cont.invokeOnCancellation { runCatching { recognizer.close() } }
                    runCatching {
                        recognizer.process(InputImage.fromBitmap(sBmp, 0)).addOnCompleteListener { task ->
                            val out = ArrayList<OcrLineBlock>()
                            if (task.isSuccessful && !task.isCanceled) {
                                for (b in task.result.textBlocks) {
                                    for (line in b.lines) {
                                        val box = line.boundingBox ?: continue
                                        val left = x1 + ((box.left * roiW) / sW)
                                        val right = x1 + ((box.right * roiW) / sW)
                                        val top = y1Global + ((box.top * roiH) / sH)
                                        val bottom = y1Global + ((box.bottom * roiH) / sH)
                                        LocalScreenOcrCapture.toNormalizedLineBlock(
                                            rawText = line.text,
                                            left = left,
                                            top = top,
                                            right = right,
                                            bottom = bottom,
                                            widthPx = fullW,
                                            heightPx = fullH,
                                            rawConfidence = line.confidence,
                                        )?.let { out.add(it) }
                                    }
                                }
                            }
                            runCatching { recognizer.close() }
                            if (cont.isActive) cont.resume(out) {}
                        }
                    }.onFailure {
                        runCatching { recognizer.close() }
                        if (cont.isActive) cont.resume(emptyList()) {}
                    }
                }
            } ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        } finally {
            runCatching { scaled?.let { if (!it.isRecycled) it.recycle() } }
            runCatching { rawPatch?.let { if (!it.isRecycled) it.recycle() } }
        }
    }

    private suspend fun recognizeStripToFullNorm(
        stripBitmap: android.graphics.Bitmap,
        lease: WeChatListUnreadEvidenceCoordinator.BitmapResourceLease,
        stripTopPx: Int,
        fullW: Int,
        fullH: Int,
    ): List<OcrLineBlock> {
        if (stripBitmap.isRecycled || fullW <= 0 || fullH <= 0) return emptyList()
        return runCatching {
            WeChatListUnreadEvidenceCoordinator.recognizeWithBitmapLease<List<OcrLineBlock>>(lease = lease) { isSubscribed, onTerminal ->
                if (stripBitmap.isRecycled) {
                    onTerminal(Result.success(emptyList())) {}
                    return@recognizeWithBitmapLease
                }
                val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                try {
                    recognizer.process(InputImage.fromBitmap(stripBitmap, 0)).addOnCompleteListener { task ->
                        if (!task.isSuccessful || task.isCanceled || !isSubscribed()) {
                            onTerminal(Result.success(emptyList())) { recognizer.close() }
                            return@addOnCompleteListener
                        }
                        val parsed = runCatching {
                            val out = ArrayList<OcrLineBlock>()
                            for (b in task.result.textBlocks) {
                                for (line in b.lines) {
                                    val box = line.boundingBox ?: continue
                                    LocalScreenOcrCapture.toNormalizedLineBlock(
                                        rawText = line.text,
                                        left = box.left,
                                        top = stripTopPx + box.top,
                                        right = box.right,
                                        bottom = stripTopPx + box.bottom,
                                        widthPx = fullW,
                                        heightPx = fullH,
                                        rawConfidence = line.confidence,
                                    )?.let { out.add(it) }
                                }
                            }
                            out
                        }
                        onTerminal(parsed) { recognizer.close() }
                    }
                } catch (t: Throwable) {
                    runCatching { recognizer.close() }
                    onTerminal(Result.success(emptyList())) {}
                }
            }
        }.getOrDefault(emptyList())
    }

    fun annotateEnvelopeIfNeeded(envelope: JSONObject, nodeModels: List<UiNodeSummary>) {
        val arr = JSONArray()
        nodeModels.forEach { arr.put(it.toJson()) }
        envelope.put("nodes", arr)
        envelope.put("node_count", nodeModels.size)
        envelope.put("truncated_nodes", 0)
        envelope.remove("ui_diff")
    }

    internal fun hasBottomHomeTabNodes(nodesJson: JSONArray?): Boolean {
        if (nodesJson == null || nodesJson.length() == 0) return false
        var hasWx = false
        var hasOtherTab = false
        for (i in 0 until nodesJson.length()) {
            val n = nodesJson.optJSONObject(i) ?: continue
            val t = n.optString("text", "").trim()
            val b = n.optJSONArray("bounds")
            val cy = if (b != null && b.length() == 4) {
                val y1 = b.optInt(1, -1)
                val y2 = b.optInt(3, -1)
                if (y2 > 1000) ((y1 + y2) * 500) / 2376 else (y1 + y2) / 2
            } else -1
            if (cy >= 860) {
                if (t == "微信") hasWx = true
                if (t in listOf("通讯录", "发现", "我")) hasOtherTab = true
            }
        }
        return hasWx && hasOtherTab
    }
}
