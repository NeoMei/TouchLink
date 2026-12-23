package com.touchlink.android.wechat

import android.os.Build
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.overlay.CaptureOverlayGate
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
        val topOcr: suspend () -> List<OcrLineBlock>,
        val bottomOcr: suspend () -> List<OcrLineBlock>,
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
        if (purpose.trim() != OBSERVE_PURPOSE_UNREAD_RECONCILE) return EnvCheck(false, "purpose")
        if (!includeTree || includeScreenshot || currentNodeCount > 0) return EnvCheck(false, "not_empty_tree_observe")
        if (!screenUnlocked) return EnvCheck(false, "screen_locked")
        if (!hasA11y) return EnvCheck(false, "a11y_disabled")
        if (pkg != WECHAT_PACKAGE) return EnvCheck(false, "pkg_not_wechat")
        if (WeChatInAppAccountDetector.isSwitchAccountOrLoginScreen(activity, emptyList())) {
            return EnvCheck(false, "login_screen")
        }
        if (imeVisible) return EnvCheck(false, "ime_visible")
        if (!guardDecision.allowed || guardDecision.source != WeChatWindowSource.PRIMARY_VERIFIED) {
            return EnvCheck(false, "guard_not_primary")
        }
        if (!guardDecision.inAppAccountVerified) return EnvCheck(false, "guard_account_unverified")
        val expectedId = expectedBoundWechatId.trim()
        if (expectedId.isEmpty() || guardDecision.observedWechatId.trim() != expectedId) {
            return EnvCheck(false, "account_mismatch")
        }
        if (cloneSlotWire != WeChatSlot.PRIMARY.wire || inAppAccountSwitched || cloneOrChooserActive) {
            return EnvCheck(false, "slot_or_clone")
        }
        if (hasOcrConsentOrContinuity) return EnvCheck(false, "consent_or_continuity")
        if (expectedWindowId <= 0 || visibleWindows.size != 1) return EnvCheck(false, "window_count")
        val win = visibleWindows.single()
        if (win.windowId != expectedWindowId || !win.isFocused || !win.isActive) {
            return EnvCheck(false, "window_not_focused")
        }
        if (win.pkg.trim() != WECHAT_PACKAGE || win.osWindowUserMatchPrimary == false || !win.rootReadable) {
            return EnvCheck(false, "window_pkg_or_root")
        }
        if (win.isDialog || WeChatInAppAccountDetector.hasCloneTitleMarker(win.windowTitle) ||
            WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(win.windowTitle)
        ) {
            return EnvCheck(false, "window_dialog_or_title")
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
    ): JSONArray? {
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

        return withTimeoutOrNull(TIMEOUT_MS) {
            val loaded: Pair<WindowProbe?, String>? = try {
                loadProbe(expectedWindowId)
            } catch (t: Throwable) {
                null
            }
            val probe: WindowProbe = loaded?.first ?: return@withTimeoutOrNull null
            try {
                if (probe.windowId != expectedWindowId || probe.imeVisible || probe.hasFocusedEditable || probe.unexpectedOverlay) {
                    return@withTimeoutOrNull null
                }
                val topBlocks: List<OcrLineBlock>
                val bottomBlocks: List<OcrLineBlock>
                try {
                    topBlocks = probe.topOcr()
                    bottomBlocks = probe.bottomOcr()
                } catch (t: Throwable) {
                    return@withTimeoutOrNull null
                }

                if (!postShotCheck(expectedWindowId, probe)) return@withTimeoutOrNull null
                val (ok, nodes) = matchHomeListNodes(
                    fullWidthPx = probe.fullWidthPx,
                    fullHeightPx = probe.fullHeightPx,
                    topOcrBlocks = topBlocks,
                    bottomOcrBlocks = bottomBlocks,
                    bottomPixelReader = probe.bottomPixelReader,
                )
                if (ok) JSONArray(nodes) else null
            } finally {
                runCatching { probe.release() }
            }
        }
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
        for (label in BOTTOM_LABELS) {
            val hits = labelCandidates.filter { reliableCompact(it) == label }
            if (hits.size != 1) return false to emptyList()
            matchedTabs[label] = hits.single()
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
        nodes.add(
            UiNodeSummary(
                id = 9001,
                cls = "android.widget.TextView",
                res = "",
                text = topHeader.text,
                desc = "",
                bounds = pxBoundsFromNorm(topHeader.bounds, fullWidthPx, fullHeightPx),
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
                    bounds = pxBoundsFromNorm(tabBlocks[idx].boundsNorm, fullWidthPx, fullHeightPx),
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
            topOcr = {
                recognizeStripToFullNorm(crops.topCropBitmap, cropsLease, 0, fullW, fullH)
            },
            bottomOcr = {
                recognizeStripToFullNorm(crops.bottomCropBitmap, cropsLease, bottomTopPx, fullW, fullH)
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

    fun annotateEnvelopeIfNeeded(envelope: JSONObject, nodes: JSONArray) {
        envelope.put("nodes", nodes)
        envelope.put("node_count", nodes.length())
    }
}
