package com.touchlink.android.wechat

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Local, read-only visual & OCR corroborator for WeChat main chat-list unread indicators
 * when accessibility returns ZERO_CHILD_ROOT during manual unread reconciliation.
 *
 * Privacy & Safety invariants:
 * - Processes ONLY the small top header strip and small bottom navigation-bar strip in memory.
 * - Never sends the middle chat list region to OCR, never extracts chat lines, names, numbers, or counts.
 * - Never mutates WeChat state, never writes fake accessibility nodes, never dismisses unreads or clears blocks.
 * - Emits only enum + boolean debug records (no images, no OCR text, no raw numeric counts).
 */
internal object WeChatListUnreadEvidenceAnalyzer {

    const val TEXT_ACTION_CHECK_UNREAD_HINT = "查看未读提示"
    const val TEXT_CHECKING_UNREAD_HINT = "核查中…"
    const val TEXT_LOCAL_ONLY_DISCLOSURE = "仅在本机识别主微信顶栏和底栏，不上传"
    const val TEXT_RESULT_HAS_UNREAD = "主微信仍有未读，请在微信中核对。自动接待保持暂停"
    const val TEXT_RESULT_UNVERIFIED = "无法核实，请在主微信中核对。自动接待保持暂停"

    private const val REF_WIDTH_PX = 1080L
    private const val REF_HEIGHT_PX = 2376L
    private const val REF_TOP_LIMIT_PX = 258L
    private const val REF_BOTTOM_START_PX = 2120L
    private const val MIN_SUPPORTED_WIDTH_PX = 360
    private const val MIN_SUPPORTED_HEIGHT_PX = 720
    private const val MIN_PORTRAIT_ASPECT_RATIO = 1.95f
    private const val MAX_PORTRAIT_ASPECT_RATIO = 2.35f

    private const val TOP_HEADER_MIN_CY_NORM = 32
    private const val TOP_HEADER_MAX_CY_NORM = 110
    private const val TOP_HEADER_MIN_X1_NORM = 15
    private const val TOP_HEADER_MAX_X1_NORM = 650

    private const val BOTTOM_TAB_MIN_CY_NORM = 895
    private const val BOTTOM_TAB_MAX_CY_NORM = 995
    private const val BOTTOM_ROW_MAX_CY_SPREAD_NORM = 28

    private val BOTTOM_TAB_LABELS = listOf("微信", "通讯录", "发现", "我")
    private val TOP_UNREAD_SINGLE_REGEX = Regex("^微信\\s*[\\(（]\\s*(\\d+|99\\+)\\s*[\\)）]$")
    private val TOP_UNREAD_SUFFIX_REGEX = Regex("^[\\(（]\\s*(\\d+|99\\+)\\s*[\\)）]$")
    private val BOTTOM_BADGE_TOKEN_REGEX = Regex("^(\\d+|99\\+)$")

    private val WRONG_TOP_TITLES = setOf(
        "通讯录", "发现", "我", "设置", "聊天信息", "添加朋友", "发起群聊", "小程序",
        "公众号", "视频号", "朋友圈", "支付与服务", "收藏", "卡包", "表情",
    )

    private val BLOCKED_OVERLAY_KEYWORDS = listOf(
        "选择分身", "应用分身", "微信分身", "多开", "双开",
        "切换帐号", "切换账号", "登录", "注册", "验证码",
        "立即开始", "允许", "始终允许", "屏幕共享", "投屏",
        "Cancel", "Allow", "Start now",
    )

    internal enum class UnreadListEvidenceOutcome {
        NONE,
        CHECKING,
        HAS_UNREAD_EVIDENCE,
        UNVERIFIED,
        BLOCKED,
    }

    internal enum class UnreadListEvidenceReason {
        NONE,
        A11Y_DISABLED,
        DIAGNOSTIC_NOT_READY,
        USER_TAP_REQUIRED,
        UNSUPPORTED_OS_VERSION,
        CAPABILITY_DENIED,
        DUPLICATE_TAP_IGNORED,
        OVERLAY_EXITED,
        SERVICE_DESTROYED,
        IDENTITY_OR_BINDING_CHANGED,
        WINDOW_OR_FOCUS_CHANGED,
        WINDOW_OCCLUDED,
        UNSUPPORTED_LAYOUT_OR_ORIENTATION,
        CLONE_OR_CHOOSER,
        DEVICE_LOCKED,
        SESSION_OR_LOGIN_CHANGED,
        ACTIVE_CONSENT_OR_SHARING,
        ACTIVE_INPUTTING,
        CAPTURE_REJECTED,
        SCREENSHOT_UNAVAILABLE,
        OCR_FAILED,
        NO_TOP_UNREAD_HEADER,
        TOP_HEADER_AMBIGUOUS,
        BOTTOM_TABS_INCOMPLETE,
        BOTTOM_LAYOUT_INVALID,
        TAB_NOT_SELECTED,
        BOTTOM_BADGE_MISSING,
        BADGE_COUNT_MISMATCH,
        UNEXPECTED_PAGE_OR_OVERLAY,
    }

    internal data class ListBandSlices(
        val topBandTopPx: Int,
        val topBandBottomPx: Int,
        val bottomBandTopPx: Int,
        val bottomBandBottomPx: Int,
    )

    internal data class UnreadEvidenceRoundAnchor(
        val diagRoundId: Long = 0L,
        val bindingEpoch: UnreadReconcileBindingEpoch,
        val expectedBoundWechatId: String,
        val verifiedPrimaryWechatId: String,
        val anchorPkg: String,
        val anchorWindowId: Int,
        val anchorActivity: String,
        val diagRecordedAtMs: Long,
        val diagExpiresAtMs: Long,
    )

    internal data class UnreadEvidenceEnvironmentSnapshot(
        val a11yEnabled: Boolean,
        val diagState: UnreadReconcileDiagState,
        val currentBindingEpoch: UnreadReconcileBindingEpoch,
        val screenUnlocked: Boolean,
        val wsSessionActive: Boolean,
        val personalJwtExpired: Boolean,
        val activeTaskRunning: Boolean,
        val hasActiveOcrConsent: Boolean,
        val hasActiveMediaProjection: Boolean,
        val hasActiveContinuity: Boolean,
        val hasActiveInputting: Boolean,
        val imeVisible: Boolean,
        val expectedBoundWechatId: String,
        val verifiedPrimaryWechatId: String,
        val freshPrimaryProof: Boolean,
        val guardAllowed: Boolean,
        val guardSource: WeChatWindowSource,
        val guardInAppVerified: Boolean,
        val guardObservedWechatId: String,
        val inAppAccountSwitched: Boolean,
        val cloneOrChooserActive: Boolean,
        val visibleWindows: List<VisibleWindowMeta>,
        val hasUnexpectedNonWeChatOverlay: Boolean,
        val observedActivity: String,
    )

    internal data class UnreadListEvidenceDebugRecord(
        val outcome: UnreadListEvidenceOutcome,
        val reason: UnreadListEvidenceReason,
        val topTitleValid: Boolean = false,
        val topUnreadPositive: Boolean = false,
        val bottomTabsValid: Boolean = false,
        val wechatTabSelected: Boolean = false,
        val bottomBadgeValid: Boolean = false,
        val badgeMatchesTop: Boolean = false,
        val usedWindowScreenshot: Boolean = false,
        val droppedByStateChange: Boolean = false,
    ) {
        fun toSafeDebugLogString(): String =
            "UNREAD_EVIDENCE outcome=${outcome.name} reason=${reason.name} " +
                "top_ok=$topTitleValid top_unread=$topUnreadPositive " +
                "tabs_ok=$bottomTabsValid wx_selected=$wechatTabSelected " +
                "badge_ok=$bottomBadgeValid badge_match=$badgeMatchesTop " +
                "win_shot=$usedWindowScreenshot dropped=$droppedByStateChange"
    }

    internal data class UnreadListEvidenceAnalysisResult(
        val outcome: UnreadListEvidenceOutcome,
        val reason: UnreadListEvidenceReason,
        val debugRecord: UnreadListEvidenceDebugRecord,
        val bottomBadgeRoINorm: IntArray? = null,
    )

    internal fun computeBandSlices(widthPx: Int, heightPx: Int): ListBandSlices? {
        if (widthPx <= 0 || heightPx <= 0 || widthPx >= heightPx) return null
        if (widthPx < MIN_SUPPORTED_WIDTH_PX || heightPx < MIN_SUPPORTED_HEIGHT_PX) return null
        val aspectRatio = heightPx.toFloat() / widthPx.toFloat()
        if (aspectRatio < MIN_PORTRAIT_ASPECT_RATIO || aspectRatio > MAX_PORTRAIT_ASPECT_RATIO) return null
        val topBottom = ((heightPx.toLong() * REF_TOP_LIMIT_PX) / REF_HEIGHT_PX).toInt()
        val bottomHeight = ((heightPx.toLong() * (REF_HEIGHT_PX - REF_BOTTOM_START_PX)) / REF_HEIGHT_PX).toInt()
        val bottomTop = heightPx - bottomHeight
        if (topBottom <= 0 || bottomHeight <= 0 || bottomTop <= topBottom || bottomTop >= heightPx) return null
        return ListBandSlices(
            topBandTopPx = 0,
            topBandBottomPx = topBottom,
            bottomBandTopPx = bottomTop,
            bottomBandBottomPx = heightPx,
        )
    }

    /**
     * Strictly verifies single-round identity, case-sensitive WeChat ID, single focused main WeChat
     * window, session/binding/login state, no clone, no occlusion, unlocked, and no active consent/sharing/input.
     * Returns null when all checks pass, otherwise the exact rejection reason.
     */
    internal fun verifyEnvironmentConsistency(
        anchor: UnreadEvidenceRoundAnchor?,
        env: UnreadEvidenceEnvironmentSnapshot,
        nowMs: Long,
    ): UnreadListEvidenceReason? {
        if (!env.a11yEnabled) return UnreadListEvidenceReason.A11Y_DISABLED
        val diag = env.diagState
        if (diag.kind != UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT ||
            diag.anchorWindowId <= 0 ||
            !WeChatInAppAccountDetector.isWeChatPackage(diag.anchorPkg) ||
            diag.anchorPkg.trim() != WECHAT_PACKAGE ||
            nowMs < diag.recordedAtMs ||
            nowMs >= diag.expiresAtMs
        ) {
            return UnreadListEvidenceReason.DIAGNOSTIC_NOT_READY
        }
        if (diag.bindingEpoch != env.currentBindingEpoch ||
            !env.wsSessionActive ||
            env.personalJwtExpired
        ) {
            return UnreadListEvidenceReason.SESSION_OR_LOGIN_CHANGED
        }
        if (!env.screenUnlocked) {
            return UnreadListEvidenceReason.DEVICE_LOCKED
        }
        if (env.cloneOrChooserActive || env.inAppAccountSwitched) {
            return UnreadListEvidenceReason.CLONE_OR_CHOOSER
        }
        if (env.hasActiveOcrConsent || env.hasActiveMediaProjection || env.hasActiveContinuity) {
            return UnreadListEvidenceReason.ACTIVE_CONSENT_OR_SHARING
        }
        if (env.hasActiveInputting || env.imeVisible || env.activeTaskRunning) {
            return UnreadListEvidenceReason.ACTIVE_INPUTTING
        }
        val expectedBound = env.expectedBoundWechatId.trim()
        val verifiedPrimary = env.verifiedPrimaryWechatId.trim()
        val observedId = env.guardObservedWechatId.trim()
        // Case-sensitive exact primary WeChat identity proof.
        if (expectedBound.isEmpty() ||
            verifiedPrimary.isEmpty() ||
            observedId.isEmpty() ||
            verifiedPrimary != expectedBound ||
            observedId != expectedBound ||
            (diag.bindingEpoch.primaryWechatId.isNotBlank() && diag.bindingEpoch.primaryWechatId != expectedBound)
        ) {
            return UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED
        }
        if (!env.freshPrimaryProof ||
            !env.guardAllowed ||
            env.guardSource != WeChatWindowSource.PRIMARY_VERIFIED ||
            !env.guardInAppVerified
        ) {
            return UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED
        }
        if (env.hasUnexpectedNonWeChatOverlay) {
            return UnreadListEvidenceReason.WINDOW_OCCLUDED
        }
        if (env.visibleWindows.size != 1) {
            return UnreadListEvidenceReason.WINDOW_OCCLUDED
        }
        val singleWin = env.visibleWindows.single()
        if (singleWin.osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(singleWin.windowTitle)
        ) {
            return UnreadListEvidenceReason.CLONE_OR_CHOOSER
        }
        if (singleWin.pkg.trim() != WECHAT_PACKAGE ||
            singleWin.windowId <= 0 ||
            singleWin.windowId != diag.anchorWindowId ||
            !singleWin.isFocused ||
            WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(windowTitle = singleWin.windowTitle)
        ) {
            return UnreadListEvidenceReason.WINDOW_OR_FOCUS_CHANGED
        }
        if (diag.anchorActivity.isNotBlank() &&
            env.observedActivity.isNotBlank() &&
            env.observedActivity != diag.anchorActivity
        ) {
            return UnreadListEvidenceReason.WINDOW_OR_FOCUS_CHANGED
        }
        if (anchor != null) {
            if (anchor.diagRoundId != diag.roundId ||
                anchor.bindingEpoch != env.currentBindingEpoch ||
                anchor.expectedBoundWechatId != expectedBound ||
                anchor.verifiedPrimaryWechatId != verifiedPrimary ||
                anchor.diagRecordedAtMs != diag.recordedAtMs ||
                anchor.diagExpiresAtMs != diag.expiresAtMs
            ) {
                return UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED
            }
            if (anchor.anchorWindowId != singleWin.windowId ||
                anchor.anchorPkg != WECHAT_PACKAGE ||
                (anchor.anchorActivity.isNotBlank() &&
                    env.observedActivity.isNotBlank() &&
                    anchor.anchorActivity != env.observedActivity)
            ) {
                return UnreadListEvidenceReason.WINDOW_OR_FOCUS_CHANGED
            }
        }
        return null
    }

    internal fun buildRoundAnchor(env: UnreadEvidenceEnvironmentSnapshot): UnreadEvidenceRoundAnchor =
        UnreadEvidenceRoundAnchor(
            diagRoundId = env.diagState.roundId,
            bindingEpoch = env.currentBindingEpoch,
            expectedBoundWechatId = env.expectedBoundWechatId.trim(),
            verifiedPrimaryWechatId = env.verifiedPrimaryWechatId.trim(),
            anchorPkg = env.diagState.anchorPkg.trim(),
            anchorWindowId = env.diagState.anchorWindowId,
            anchorActivity = env.diagState.anchorActivity.ifBlank { env.observedActivity },
            diagRecordedAtMs = env.diagState.recordedAtMs,
            diagExpiresAtMs = env.diagState.expiresAtMs,
        )

    private fun hasReliableBlockConfidence(block: OcrLineBlock): Boolean =
        WeChatChatBackfillVerifier.hasValidHighConfidence(block.confidence) ||
            WeChatChatBackfillVerifier.hasValidHighConfidence(block.secondaryConfidence)

    internal fun parseTopUnreadToken(rawText: String): String? {
        val compact = rawText.trim()
        val m = TOP_UNREAD_SINGLE_REGEX.matchEntire(compact) ?: return null
        val tok = m.groupValues[1]
        if (tok == "99+") return "99+"
        val n = tok.toIntOrNull() ?: return null
        return if (n > 0) n.toString() else null
    }

    internal fun parseBottomBadgeToken(rawText: String): String? {
        val compact = rawText.trim()
        val m = BOTTOM_BADGE_TOKEN_REGEX.matchEntire(compact) ?: return null
        val tok = m.groupValues[1]
        if (tok == "99+") return "99+"
        val n = tok.toIntOrNull() ?: return null
        return if (n > 0) n.toString() else null
    }

    private fun isWeChatGreenPixel(argb: Int): Boolean {
        val alpha = (argb ushr 24) and 0xFF
        if (alpha < 128) return false
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return g >= 115 && (g - r) >= 35 && (g - b) >= 22
    }

    private fun isWeChatRedBadgePixel(argb: Int): Boolean {
        val alpha = (argb ushr 24) and 0xFF
        if (alpha < 128) return false
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return r >= 170 && (r - g) >= 55 && (r - b) >= 55
    }

    private fun isBrightInteriorPixel(argb: Int): Boolean {
        val alpha = (argb ushr 24) and 0xFF
        if (alpha < 128) return false
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return r >= 195 && g >= 195 && b >= 195
    }

    private fun containsBlockedOverlayText(blocks: List<OcrLineBlock>): Boolean =
        blocks.any { b ->
            val t = b.text.trim()
            BLOCKED_OVERLAY_KEYWORDS.any { kw -> t.contains(kw, ignoreCase = true) }
        }

    /**
     * Pure top-bar + bottom-bar verification. Accepts ONLY top-band & bottom-band OCR blocks
     * (normalized 0..1000 against full window dimensions) and bottom-band pixel reader.
     */
    internal fun analyze(
        widthPx: Int,
        heightPx: Int,
        topOcrBlocks: List<OcrLineBlock>,
        bottomOcrBlocks: List<OcrLineBlock>,
        bottomPixelReader: (px: Int, py: Int) -> Int,
        badgeExtraOcrBlocks: List<OcrLineBlock> = emptyList(),
        usedWindowScreenshot: Boolean = true,
    ): UnreadListEvidenceAnalysisResult {
        val slices = computeBandSlices(widthPx, heightPx)
            ?: return UnreadListEvidenceAnalysisResult(
                outcome = UnreadListEvidenceOutcome.UNVERIFIED,
                reason = UnreadListEvidenceReason.UNSUPPORTED_LAYOUT_OR_ORIENTATION,
                debugRecord = UnreadListEvidenceDebugRecord(
                    outcome = UnreadListEvidenceOutcome.UNVERIFIED,
                    reason = UnreadListEvidenceReason.UNSUPPORTED_LAYOUT_OR_ORIENTATION,
                    usedWindowScreenshot = usedWindowScreenshot,
                ),
            )
        val maxTopNorm = ((slices.topBandBottomPx * 1000) / heightPx).coerceIn(80, 120)
        val minBottomNorm = (((slices.bottomBandTopPx * 1000) + heightPx - 1) / heightPx).coerceIn(880, 930)

        // Strictly reject any OCR block extending outside [0, topBandBottomPx) or [bottomBandTopPx, heightPx).
        val cleanTopBlocks = topOcrBlocks.filter { b ->
            b.boundsNorm.size == 4 &&
                b.boundsNorm[1] >= 0 &&
                b.boundsNorm[3] <= maxTopNorm &&
                hasReliableBlockConfidence(b)
        }
        val cleanBottomBlocks = bottomOcrBlocks.filter { b ->
            b.boundsNorm.size == 4 &&
                b.boundsNorm[1] >= minBottomNorm &&
                b.boundsNorm[3] <= 1000 &&
                hasReliableBlockConfidence(b)
        }

        if (containsBlockedOverlayText(cleanTopBlocks) || containsBlockedOverlayText(cleanBottomBlocks)) {
            return unverifiedResult(
                UnreadListEvidenceReason.UNEXPECTED_PAGE_OR_OVERLAY,
                usedWindowScreenshot = usedWindowScreenshot,
            )
        }

        // 1. Validate top header: must be WeChat main chat list title with positive unread count, e.g. "微信(3)".
        val headerBandBlocks = cleanTopBlocks.filter { b ->
            val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
            cy in TOP_HEADER_MIN_CY_NORM..TOP_HEADER_MAX_CY_NORM
        }
        if (headerBandBlocks.any { b ->
                val compact = b.text.filterNot { it.isWhitespace() }
                compact in WRONG_TOP_TITLES || compact.startsWith("<")
            }
        ) {
            return unverifiedResult(
                UnreadListEvidenceReason.UNEXPECTED_PAGE_OR_OVERLAY,
                usedWindowScreenshot = usedWindowScreenshot,
            )
        }

        data class ParsedTopHeader(
            val token: String,
            val cy: Int,
            val bounds: IntArray,
        )

        val matchedHeaders = mutableListOf<ParsedTopHeader>()
        for (b in headerBandBlocks) {
            val tok = parseTopUnreadToken(b.text)
            if (tok != null && b.boundsNorm[0] in TOP_HEADER_MIN_X1_NORM..TOP_HEADER_MAX_X1_NORM) {
                matchedHeaders.add(
                    ParsedTopHeader(
                        token = tok,
                        cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2,
                        bounds = b.boundsNorm,
                    )
                )
            }
        }
        // Also support adjacent split OCR blocks on same header baseline: ["微信"] + ["(3)"].
        if (matchedHeaders.isEmpty()) {
            val wxBlocks = headerBandBlocks.filter {
                it.text.trim() == "微信" && it.boundsNorm[0] in TOP_HEADER_MIN_X1_NORM..TOP_HEADER_MAX_X1_NORM
            }
            for (wx in wxBlocks) {
                val wxCy = (wx.boundsNorm[1] + wx.boundsNorm[3]) / 2
                val adjacent = headerBandBlocks.firstOrNull { suf ->
                    suf !== wx &&
                        abs(((suf.boundsNorm[1] + suf.boundsNorm[3]) / 2) - wxCy) <= 22 &&
                        suf.boundsNorm[0] >= wx.boundsNorm[2] - 8 &&
                        suf.boundsNorm[0] - wx.boundsNorm[2] <= 36 &&
                        TOP_UNREAD_SUFFIX_REGEX.matches(suf.text.trim())
                }
                if (adjacent != null) {
                    val tok = TOP_UNREAD_SUFFIX_REGEX.matchEntire(adjacent.text.trim())?.groupValues?.get(1)
                    val parsed = if (tok == "99+") "99+" else tok?.toIntOrNull()?.takeIf { it > 0 }?.toString()
                    if (parsed != null) {
                        matchedHeaders.add(
                            ParsedTopHeader(
                                token = parsed,
                                cy = wxCy,
                                bounds = intArrayOf(
                                    wx.boundsNorm[0],
                                    min(wx.boundsNorm[1], adjacent.boundsNorm[1]),
                                    adjacent.boundsNorm[2],
                                    max(wx.boundsNorm[3], adjacent.boundsNorm[3]),
                                ),
                            )
                        )
                    }
                }
            }
        }

        if (matchedHeaders.size > 1) {
            return unverifiedResult(
                UnreadListEvidenceReason.TOP_HEADER_AMBIGUOUS,
                usedWindowScreenshot = usedWindowScreenshot,
            )
        }
        val topHeader = matchedHeaders.singleOrNull()
            ?: return unverifiedResult(
                UnreadListEvidenceReason.NO_TOP_UNREAD_HEADER,
                usedWindowScreenshot = usedWindowScreenshot,
            )

        // 2. Validate 4 bottom navigation tabs & horizontal geometry.
        val labelCandidates = cleanBottomBlocks.filter { b ->
            val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
            cy in BOTTOM_TAB_MIN_CY_NORM..BOTTOM_TAB_MAX_CY_NORM
        }
        val matchedTabs = LinkedHashMap<String, OcrLineBlock>()
        for (label in BOTTOM_TAB_LABELS) {
            val hits = labelCandidates.filter { b ->
                b.text.filterNot { it.isWhitespace() } == label
            }
            if (hits.isEmpty()) {
                return unverifiedResult(
                    UnreadListEvidenceReason.BOTTOM_TABS_INCOMPLETE,
                    topTitleValid = true,
                    topUnreadPositive = true,
                    usedWindowScreenshot = usedWindowScreenshot,
                )
            }
            if (hits.size != 1) {
                return unverifiedResult(
                    UnreadListEvidenceReason.BOTTOM_LAYOUT_INVALID,
                    topTitleValid = true,
                    topUnreadPositive = true,
                    usedWindowScreenshot = usedWindowScreenshot,
                )
            }
            matchedTabs[label] = hits.single()
        }

        val tabBlocks = BOTTOM_TAB_LABELS.map { matchedTabs.getValue(it) }
        val tabCxs = tabBlocks.map { (it.boundsNorm[0] + it.boundsNorm[2]) / 2 }
        val tabCys = tabBlocks.map { (it.boundsNorm[1] + it.boundsNorm[3]) / 2 }
        val minBottomCy = tabCys.minOrNull() ?: 0
        val maxBottomCy = tabCys.maxOrNull() ?: 0
        if (maxBottomCy - minBottomCy > BOTTOM_ROW_MAX_CY_SPREAD_NORM || (minBottomCy - topHeader.cy) < 700) {
            return unverifiedResult(
                UnreadListEvidenceReason.BOTTOM_LAYOUT_INVALID,
                topTitleValid = true,
                topUnreadPositive = true,
                usedWindowScreenshot = usedWindowScreenshot,
            )
        }
        if (!(tabCxs[0] in 40..255 &&
                tabCxs[1] in 256..505 &&
                tabCxs[2] in 506..755 &&
                tabCxs[3] in 756..965 &&
                tabCxs[0] < tabCxs[1] &&
                tabCxs[1] < tabCxs[2] &&
                tabCxs[2] < tabCxs[3])
        ) {
            return unverifiedResult(
                UnreadListEvidenceReason.BOTTOM_LAYOUT_INVALID,
                topTitleValid = true,
                topUnreadPositive = true,
                usedWindowScreenshot = usedWindowScreenshot,
            )
        }
        val d1 = tabCxs[1] - tabCxs[0]
        val d2 = tabCxs[2] - tabCxs[1]
        val d3 = tabCxs[3] - tabCxs[2]
        val maxGap = maxOf(d1, d2, d3)
        val minGap = minOf(d1, d2, d3)
        if (minGap < 150 || maxGap > 350 || (maxGap - minGap) > 105) {
            return unverifiedResult(
                UnreadListEvidenceReason.BOTTOM_LAYOUT_INVALID,
                topTitleValid = true,
                topUnreadPositive = true,
                usedWindowScreenshot = usedWindowScreenshot,
            )
        }

        // Check unexpected full-bar red occlusion in bottom band before verifying tab selection & badge.
        var totalBottomRed = 0
        var totalBottomSamples = 0
        for (py in slices.bottomBandTopPx until heightPx step 2) {
            for (px in 0 until widthPx step 2) {
                totalBottomSamples++
                if (isWeChatRedBadgePixel(bottomPixelReader(px, py))) {
                    totalBottomRed++
                }
            }
        }
        if (totalBottomSamples > 0 && totalBottomRed * 5 > totalBottomSamples) {
            return unverifiedResult(
                UnreadListEvidenceReason.UNEXPECTED_PAGE_OR_OVERLAY,
                topTitleValid = true,
                topUnreadPositive = true,
                bottomTabsValid = true,
                wechatTabSelected = false,
                usedWindowScreenshot = usedWindowScreenshot,
            )
        }

        // 3. Check bottom-left "微信" tab selection (WeChat green icon + label) vs unselected 3 other tabs.
        val labelTopNorm = tabBlocks.minOf { it.boundsNorm[1] }
        val labelBottomNorm = tabBlocks.maxOf { it.boundsNorm[3] }
        val iconTopPx = max(slices.bottomBandTopPx, (((labelTopNorm - 75).coerceAtLeast(minBottomNorm)) * heightPx) / 1000)
        val tabBottomPx = min(heightPx - 1, (((labelBottomNorm + 6).coerceAtMost(998)) * heightPx) / 1000)
        val tabHalfWPx = max(12, (widthPx * 90) / 1000)

        val tabGreenCounts = IntArray(4)
        for (idx in 0 until 4) {
            val cxPx = (tabCxs[idx] * widthPx) / 1000
            val x1 = (cxPx - tabHalfWPx).coerceIn(0, widthPx - 1)
            val x2 = (cxPx + tabHalfWPx).coerceIn(x1, widthPx - 1)
            var green = 0
            for (py in iconTopPx..tabBottomPx) {
                for (px in x1..x2) {
                    if (isWeChatGreenPixel(bottomPixelReader(px, py))) {
                        green++
                    }
                }
            }
            tabGreenCounts[idx] = green
        }

        val tabBoxW = (tabHalfWPx * 2 + 1).coerceAtLeast(1)
        val tabBoxH = (tabBottomPx - iconTopPx + 1).coerceAtLeast(1)
        val minRequiredGreenPx = max(8, ((tabBoxW.toLong() * tabBoxH.toLong()) * 8L / 1000L).toInt())
        val maxOtherGreenPx = max(tabGreenCounts[1], max(tabGreenCounts[2], tabGreenCounts[3]))
        if (tabGreenCounts[0] < minRequiredGreenPx || maxOtherGreenPx > max(4, tabGreenCounts[0] / 4)) {
            return unverifiedResult(
                UnreadListEvidenceReason.TAB_NOT_SELECTED,
                topTitleValid = true,
                topUnreadPositive = true,
                bottomTabsValid = true,
                usedWindowScreenshot = usedWindowScreenshot,
            )
        }

        // 4. Locate and verify red unread badge on bottom-left "微信" icon corner.
        val labelTopPx = ((labelTopNorm * heightPx) / 1000).coerceIn(slices.bottomBandTopPx, heightPx - 1)
        val badgeRoIY1Px = max(slices.bottomBandTopPx, (((labelTopNorm - 88).coerceAtLeast(minBottomNorm)) * heightPx) / 1000)
        val badgeRoIY2Px = (labelTopPx - max(2, heightPx / 250)).coerceAtLeast(badgeRoIY1Px)
        val tab0CxPx = (tabCxs[0] * widthPx) / 1000
        val badgeRoIX1Px = (tab0CxPx - max(6, (widthPx * 15) / 1000)).coerceIn(0, widthPx - 1)
        val badgeRoIX2Px = (tab0CxPx + max(18, (widthPx * 115) / 1000)).coerceIn(badgeRoIX1Px, widthPx - 1)

        var redCount = 0
        var redMinX = Int.MAX_VALUE
        var redMinY = Int.MAX_VALUE
        var redMaxX = Int.MIN_VALUE
        var redMaxY = Int.MIN_VALUE
        for (py in badgeRoIY1Px..badgeRoIY2Px) {
            for (px in badgeRoIX1Px..badgeRoIX2Px) {
                if (isWeChatRedBadgePixel(bottomPixelReader(px, py))) {
                    redCount++
                    if (px < redMinX) redMinX = px
                    if (px > redMaxX) redMaxX = px
                    if (py < redMinY) redMinY = py
                    if (py > redMaxY) redMaxY = py
                }
            }
        }

        val minRedPixels = max(10, ((badgeRoIX2Px - badgeRoIX1Px + 1).toLong() * (badgeRoIY2Px - badgeRoIY1Px + 1).toLong() * 8L / 1000L).toInt())
        if (redCount < minRedPixels || redMaxX <= redMinX || redMaxY <= redMinY) {
            return unverifiedResult(
                UnreadListEvidenceReason.BOTTOM_BADGE_MISSING,
                topTitleValid = true,
                topUnreadPositive = true,
                bottomTabsValid = true,
                wechatTabSelected = true,
                usedWindowScreenshot = usedWindowScreenshot,
            )
        }

        val redBoxW = redMaxX - redMinX + 1
        val redBoxH = redMaxY - redMinY + 1
        val redBoxWNorm = (redBoxW * 1000) / widthPx
        val redBoxHNorm = (redBoxH * 1000) / heightPx
        if (redBoxWNorm > 110 || redBoxHNorm > 70 || redCount * 4 < redBoxW * redBoxH) {
            return unverifiedResult(
                UnreadListEvidenceReason.UNEXPECTED_PAGE_OR_OVERLAY,
                topTitleValid = true,
                topUnreadPositive = true,
                bottomTabsValid = true,
                wechatTabSelected = true,
                usedWindowScreenshot = usedWindowScreenshot,
            )
        }

        // Verify white numeral strokes exist inside the red pill (distinguishing numbered pill from unnumbered mute dot).
        var whiteInteriorCount = 0
        if (redBoxW >= 4 && redBoxH >= 4) {
            for (py in (redMinY + 1)..(redMaxY - 1)) {
                for (px in (redMinX + 1)..(redMaxX - 1)) {
                    if (isBrightInteriorPixel(bottomPixelReader(px, py))) {
                        whiteInteriorCount++
                    }
                }
            }
        }
        val redBboxNorm = intArrayOf(
            ((redMinX * 1000) / widthPx).coerceIn(0, 1000),
            (((redMinY * 1000) + heightPx - 1) / heightPx).coerceIn(minBottomNorm, 1000),
            (((redMaxX + 1) * 1000) / widthPx).coerceIn(0, 1000),
            (((redMaxY + 1) * 1000) / heightPx).coerceIn(minBottomNorm, 1000),
        )

        if (whiteInteriorCount < 2) {
            return UnreadListEvidenceAnalysisResult(
                outcome = UnreadListEvidenceOutcome.UNVERIFIED,
                reason = UnreadListEvidenceReason.BADGE_COUNT_MISMATCH,
                debugRecord = UnreadListEvidenceDebugRecord(
                    outcome = UnreadListEvidenceOutcome.UNVERIFIED,
                    reason = UnreadListEvidenceReason.BADGE_COUNT_MISMATCH,
                    topTitleValid = true,
                    topUnreadPositive = true,
                    bottomTabsValid = true,
                    wechatTabSelected = true,
                    bottomBadgeValid = false,
                    badgeMatchesTop = false,
                    usedWindowScreenshot = usedWindowScreenshot,
                ),
                bottomBadgeRoINorm = redBboxNorm,
            )
        }

        // 5. Cross-check bottom-left badge OCR (if readable) strictly against top unread token!
        val wxLabel = tabBlocks[0]
        val combinedBadgeAreaBlocks = buildList {
            for (b in cleanBottomBlocks) {
                if (b === wxLabel) continue
                val cx = (b.boundsNorm[0] + b.boundsNorm[2]) / 2
                val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
                if (cx in (tabCxs[0] - 60)..(tabCxs[0] + 145) && cy in (labelTopNorm - 95) until labelTopNorm) {
                    add(b)
                }
            }
            for (b in badgeExtraOcrBlocks) {
                if (b.boundsNorm.size == 4 &&
                    b.boundsNorm[1] >= minBottomNorm &&
                    b.boundsNorm[3] <= 1000 &&
                    hasReliableBlockConfidence(b)
                ) {
                    add(b)
                }
            }
        }

        if (combinedBadgeAreaBlocks.isNotEmpty()) {
            val parsedTokens = combinedBadgeAreaBlocks.mapNotNull { b ->
                val t = b.text.trim()
                if (t.isEmpty()) return@mapNotNull null
                parseBottomBadgeToken(t) ?: "__INVALID__"
            }.distinct()
            if (parsedTokens.size != 1 || parsedTokens.single() != topHeader.token) {
                return UnreadListEvidenceAnalysisResult(
                    outcome = UnreadListEvidenceOutcome.UNVERIFIED,
                    reason = UnreadListEvidenceReason.BADGE_COUNT_MISMATCH,
                    debugRecord = UnreadListEvidenceDebugRecord(
                        outcome = UnreadListEvidenceOutcome.UNVERIFIED,
                        reason = UnreadListEvidenceReason.BADGE_COUNT_MISMATCH,
                        topTitleValid = true,
                        topUnreadPositive = true,
                        bottomTabsValid = true,
                        wechatTabSelected = true,
                        bottomBadgeValid = true,
                        badgeMatchesTop = false,
                        usedWindowScreenshot = usedWindowScreenshot,
                    ),
                    bottomBadgeRoINorm = redBboxNorm,
                )
            }
        }

        return UnreadListEvidenceAnalysisResult(
            outcome = UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE,
            reason = UnreadListEvidenceReason.NONE,
            debugRecord = UnreadListEvidenceDebugRecord(
                outcome = UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE,
                reason = UnreadListEvidenceReason.NONE,
                topTitleValid = true,
                topUnreadPositive = true,
                bottomTabsValid = true,
                wechatTabSelected = true,
                bottomBadgeValid = true,
                badgeMatchesTop = true,
                usedWindowScreenshot = usedWindowScreenshot,
            ),
            bottomBadgeRoINorm = redBboxNorm,
        )
    }

    private fun unverifiedResult(
        reason: UnreadListEvidenceReason,
        topTitleValid: Boolean = false,
        topUnreadPositive: Boolean = false,
        bottomTabsValid: Boolean = false,
        wechatTabSelected: Boolean = false,
        bottomBadgeValid: Boolean = false,
        badgeMatchesTop: Boolean = false,
        usedWindowScreenshot: Boolean = true,
    ): UnreadListEvidenceAnalysisResult = UnreadListEvidenceAnalysisResult(
        outcome = UnreadListEvidenceOutcome.UNVERIFIED,
        reason = reason,
        debugRecord = UnreadListEvidenceDebugRecord(
            outcome = UnreadListEvidenceOutcome.UNVERIFIED,
            reason = reason,
            topTitleValid = topTitleValid,
            topUnreadPositive = topUnreadPositive,
            bottomTabsValid = bottomTabsValid,
            wechatTabSelected = wechatTabSelected,
            bottomBadgeValid = bottomBadgeValid,
            badgeMatchesTop = badgeMatchesTop,
            usedWindowScreenshot = usedWindowScreenshot,
        ),
    )
}
