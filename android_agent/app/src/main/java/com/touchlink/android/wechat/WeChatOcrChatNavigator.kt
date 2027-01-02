package com.touchlink.android.wechat

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Process
import android.os.UserManager
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.agent.AgentRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Zero-popup single-window OCR navigator and silent auto-verifier for Primary WeChat (Android 14+).
 *
 * Uses official `AccessibilityService.takeScreenshotOfWindow(windowId)` so NO `MediaProjection`
 * system recording dialog is ever shown and NO floating-bar button taps are needed.
 */
internal object WeChatOcrChatNavigator {
    private const val WECHAT_PKG = "com.tencent.mm"
    private val MAIN_TAB_NAMES = setOf("微信", "通讯录", "发现", "我")
    private val GROUP_SUFFIX_RE = Regex(""".*[\(（]\d+[\)）]$""")
    private val SEARCH_SECTION_CUTOFF_MARKERS = listOf(
        "公众号", "小程序", "聊天记录", "文章", "群聊", "视频号", "朋友圈", "查找手机",
        "查找账号",
        "查找微信号",
        "搜索网络结果",
        "搜一搜",
        "网络查找",
    )
    private val SEARCH_PAGE_BODY_LANDMARKS = listOf(
        "最近在搜",
        "按住说话 问AI",
        "按住说话问AI",
        "指定搜索内容",
        "搜索指定内容",
        "搜索网络结果",
        "查找账号:",
        "查找账号：",
        "查找微信号",
    )

    data class WindowOcrFrame(
        val windowId: Int,
        val windowTitle: String,
        val osWindowUserMatchPrimary: Boolean?,
        val visibleWindows: List<VisibleWindowMeta>,
        val blocks: List<OcrLineBlock>,
        val redBadgeTitles: Set<String> = emptySet(),
        val homePreviewByTitle: Map<String, String> = emptyMap(),
        val homeTimeByTitle: Map<String, String> = emptyMap(),
        val topHeaderCleanZeroUnread: Boolean = false,
        val activity: String = "",
        val replyScreenDigest: String? = null,
        val readAtElapsed: Long = 0L,
        val outgoingReadback: ReceiptReadback? = null,
    )

    data class ReceiptReadback(val name: String, val bounds: List<Int>, val text: String)

    data class UnreadHomeRowHit(
        val contact: VerifiedContactSession,
        val rowBoundsNorm: IntArray,
        val preview: String,
        val unreadCountHint: Int,
        val hasUnreadEvidence: Boolean = true,
    )

    sealed interface PrimaryScreenKind {
        data class PrivateChat(val chatTitle: String, val frame: WindowOcrFrame) : PrimaryScreenKind
        data class GroupChat(val chatTitle: String, val frame: WindowOcrFrame) : PrimaryScreenKind
        data class HomeList(val frame: WindowOcrFrame) : PrimaryScreenKind
        data class OtherMainTab(val frame: WindowOcrFrame) : PrimaryScreenKind
        data class SearchPage(val frame: WindowOcrFrame) : PrimaryScreenKind
        data class SubPage(val frame: WindowOcrFrame) : PrimaryScreenKind
    }

    data class NavigationOutcome(
        val ok: Boolean,
        val windowId: Int = -1,
        val frame: WindowOcrFrame? = null,
        val errorCode: String = "",
        val readCurrentChat: Boolean = false,
    )

    fun canUseSilentWindowOcr(svc: AgentAccessibilityService?): Boolean {
        return svc != null &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            svc.hasWindowScreenshotCapability()
    }

    fun launchPrimaryWeChatHome(context: Context): Boolean {
        return runCatching {
            val launcherApps = context.getSystemService(android.content.pm.LauncherApps::class.java)
            val myUser = Process.myUserHandle()
            val acts = launcherApps?.getActivityList(WECHAT_PKG, myUser).orEmpty()
            if (acts.isNotEmpty()) {
                launcherApps.startMainActivity(acts.first().componentName, myUser, null, null)
                true
            } else {
                val intent = context.packageManager.getLaunchIntentForPackage(WECHAT_PKG)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                } ?: return false
                context.startActivity(intent)
                true
            }
        }.getOrDefault(false)
    }

    fun findSolePrimaryWeChatMeta(svc: AgentAccessibilityService): Pair<VisibleWindowMeta, List<VisibleWindowMeta>>? {
        if (!svc.isDeviceInteractiveAndUnlocked()) return null
        val metas = svc.getVisibleAppWindowMetas()
        val single = metas.singleOrNull() ?: return null
        if (single.pkg != WECHAT_PKG || !single.isFocused || !single.isActive || single.isDialog || !single.rootReadable) {
            return null
        }
        if (single.osWindowUserMatchPrimary == false ||
            WeChatInAppAccountDetector.hasCloneTitleMarker(single.windowTitle) ||
            WeChatInAppAccountDetector.hasBlockedSystemConsentMarker(single.windowTitle) ||
            single.windowId <= 0
        ) {
            return null
        }
        return single to metas
    }

    // A launched chat has no live contact at navigation start. Require a second,
    // independent primary window capture even when its OCR can be reused.
    internal fun canReuseNotificationRead(
        prior: WindowOcrFrame, window: Int, now: Long, newDigest: String?,
    ): Boolean = window > 0 && window == prior.windowId && prior.osWindowUserMatchPrimary != false &&
        prior.readAtElapsed > 0L && now - prior.readAtElapsed in 0L..PatrolRecovery.PATROL_OCR_MS &&
        !newDigest.isNullOrBlank() && prior.replyScreenDigest == newDigest

    suspend fun captureSilentPrimaryWindowOcr(
        svc: AgentAccessibilityService,
        recheckMeId: Boolean = false,
        requirePrimaryVerified: Boolean = true,
        ocrTimeoutMs: Long = 5_500L,
        contrastConflictRecheck: Boolean = !recheckMeId,
        recordReplyScreen: Boolean = false,
        compareArrival: InPlaceReply? = null,
        compareNotification: WindowOcrFrame? = null,
        reconcileReceiptName: String? = null,
    ): WindowOcrFrame? {
        if (!canUseSilentWindowOcr(svc)) return null
        val (single, metas) = findSolePrimaryWeChatMeta(svc) ?: return null
        val expectedWinId = single.windowId
        val engine = WeChatIsolationController.engine
        if (requirePrimaryVerified) {
            engine.restorePermanentPrimaryOnSoleWindow(
                windowId = expectedWinId,
                osWindowUserMatchPrimary = single.osWindowUserMatchPrimary,
                visibleWindows = metas,
            )
            val guard = engine.checkScreenshotAllowed()
            if (!guard.allowed || guard.source != WeChatWindowSource.PRIMARY_VERIFIED || !guard.inAppAccountVerified) {
                return null
            }
        }
        val beforeShot = shot@{
            val (cur, _) = findSolePrimaryWeChatMeta(svc) ?: return@shot false
            if (cur.windowId != expectedWinId) return@shot false
            val st = engine.snapshotUnreadEvidenceEngineState()
            if (st.inAppAccountSwitched || st.cloneOrChooserActive) return@shot false
            if (requirePrimaryVerified) {
                val gd = engine.checkScreenshotAllowed()
                gd.allowed && gd.source == WeChatWindowSource.PRIMARY_VERIFIED
            } else {
                true
            }
        }
        var readback: ReceiptReadback? = null
        var readAt = 0L
        var screenDigest: String? = null
        val captured = svc.withSingleWeChatWindowBitmap(
            expectedWindowId = expectedWinId,
            overlayGate = null,
            beforeShotCheck = beforeShot,
        ) { bmp: Bitmap ->
            if (WeChatVerifiedSendOcr.isNearBlackFrame(bmp)) {
                null
            } else {
                try {
                    readAt = android.os.SystemClock.elapsedRealtime()
                    if (compareArrival != null) {
                        screenDigest = InPlaceReply.fingerprint(bmp)
                        if (compareArrival.unchanged(screenDigest)) {
                            return@withSingleWeChatWindowBitmap Pair(
                                emptyList<OcrLineBlock>(), HomeUnreadSignals(emptySet(), emptyMap(), emptyMap(), false),
                            )
                        }
                    }
                    if (compareNotification != null && requirePrimaryVerified && contrastConflictRecheck &&
                        !recheckMeId && compareArrival == null && recordReplyScreen
                    ) {
                        screenDigest = InPlaceReply.fingerprint(bmp)
                        if (canReuseNotificationRead(compareNotification, expectedWinId, readAt, screenDigest)) {
                            AgentRuntime.log("AUTO_DUTY", "patrol_notification_ocr_reused")
                            return@withSingleWeChatWindowBitmap Pair(
                                compareNotification.blocks, HomeUnreadSignals(emptySet(), emptyMap(), emptyMap(), false),
                            )
                        }
                    }
                    val ocrBlocks = withTimeoutOrNull(ocrTimeoutMs) {
                        LocalScreenOcrCapture.recognizeOnDevice(
                            bitmap = bmp,
                            widthPx = bmp.width,
                            heightPx = bmp.height,
                            appContext = svc.applicationContext,
                            recheckMeId = recheckMeId,
                            contrastConflictRecheck = contrastConflictRecheck,
                            recycleBitmapOnExit = false,
                        )
                    }
                    if (ocrBlocks == null) {
                        null
                    } else {
                        // The crop must belong to this exact verified bitmap. Do not
                        // reuse a notification frame or a previous contact's readback.
                        if (requirePrimaryVerified && !reconcileReceiptName.isNullOrBlank() && !bmp.isRecycled) {
                            readback = WeChatVerifiedSendOcr.readOutgoingReceipt(bmp, ocrBlocks, reconcileReceiptName)
                        }
                        val signals = if (!bmp.isRecycled) {
                            analyzeHomeListUnreadSignals(bmp, ocrBlocks)
                        } else {
                            HomeUnreadSignals(emptySet(), emptyMap(), emptyMap(), false)
                        }
                        if (recordReplyScreen && screenDigest == null && !bmp.isRecycled && ocrBlocks.any { it.provenBubbleSide == 1 }) {
                            screenDigest = InPlaceReply.fingerprint(bmp)
                        }
                        Pair(ocrBlocks, signals)
                    }
                } finally {
                    if (!bmp.isRecycled) {
                        bmp.recycle()
                    }
                }
            }
        } ?: return null
        currentCoroutineContext().ensureActive()
        val (blocks, homeSignals) = captured
        return WindowOcrFrame(
            windowId = expectedWinId,
            activity = svc.getObservedWeChatActivityForWindow(expectedWinId),
            replyScreenDigest = screenDigest,
            readAtElapsed = readAt,
            outgoingReadback = readback,
            windowTitle = single.windowTitle,
            osWindowUserMatchPrimary = single.osWindowUserMatchPrimary,
            visibleWindows = metas,
            blocks = blocks,
            redBadgeTitles = homeSignals.redBadgeTitles,
            homePreviewByTitle = homeSignals.previewByTitle,
            homeTimeByTitle = homeSignals.timeByTitle,
            topHeaderCleanZeroUnread = homeSignals.topHeaderCleanZeroUnread,
        )
    }

    private data class HomeUnreadSignals(
        val redBadgeTitles: Set<String>,
        val previewByTitle: Map<String, String>,
        val timeByTitle: Map<String, String>,
        val topHeaderCleanZeroUnread: Boolean,
    )

    private fun analyzeHomeListUnreadSignals(
        bmp: Bitmap,
        blocks: List<OcrLineBlock>,
    ): HomeUnreadSignals {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0 || blocks.isEmpty()) {
            return HomeUnreadSignals(emptySet(), emptyMap(), emptyMap(), false)
        }
        val topClean = parseTopWeChatUnreadCount(blocks) == 0

        val redTitles = LinkedHashSet<String>()
        val previews = LinkedHashMap<String, String>()
        val rowTimes = LinkedHashMap<String, String>()
        val rowTitleCandidates = blocks.filter { b ->
            if (b.boundsNorm.size != 4) return@filter false
            val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
            val txt = b.text.trim()
            cy in 125..880 && b.boundsNorm[0] in 110..500 && txt.isNotEmpty() && !GROUP_SUFFIX_RE.matches(txt)
        }.sortedBy { it.boundsNorm[1] }

        val xStart = (w * 0.145f).toInt().coerceIn(0, w - 1)
        val xEnd = (w * 0.196f).toInt().coerceIn(xStart + 1, w)
        for (row in rowTitleCandidates) {
            val title = row.text.trim()
            val yStartNorm = (row.boundsNorm[1] - 32).coerceIn(80, 920)
            val yEndNorm = (row.boundsNorm[1] + 16).coerceIn(yStartNorm + 1, 930)
            val yStart = (yStartNorm / 1000f * h).toInt().coerceIn(0, h - 1)
            val yEnd = (yEndNorm / 1000f * h).toInt().coerceIn(yStart + 1, h)
            var redPixels = 0
            var nonRedPixels = 0
            var y = yStart
            while (y < yEnd) {
                var x = xStart
                while (x < xEnd) {
                    val c = bmp.getPixel(x, y)
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val bVal = Color.blue(c)
                    if (r >= 215 && g <= 98 && bVal <= 98 && (r - g) >= 125 && (r - bVal) >= 125) {
                        redPixels++
                    } else {
                        nonRedPixels++
                    }
                    x += 2
                }
                y += 2
            }
            // Require a localized red badge (not a solid full-bleed red avatar block filling the strip).
            if (redPixels >= 20 && nonRedPixels >= 16) {
                redTitles.add(title)
            }
            val subParts = blocks.filter { sub ->
                sub !== row &&
                    sub.boundsNorm.size == 4 &&
                    sub.boundsNorm[0] in 130..780 &&
                    sub.boundsNorm[2] < 845 &&
                    sub.boundsNorm[1] in (row.boundsNorm[3] - 8)..(row.boundsNorm[3] + 58) &&
                    sub.text.trim().isNotEmpty()
            }.sortedBy { it.boundsNorm[0] }
            val subLine = subParts.joinToString(" ") { it.text.trim() }.trim()
            if (subLine.isNotEmpty()) {
                previews[title] = subLine
            }
            val rightTime = blocks.firstOrNull { tb ->
                tb !== row &&
                    tb.boundsNorm.size == 4 &&
                    tb.boundsNorm[0] >= 750 &&
                    tb.boundsNorm[1] in (row.boundsNorm[1] - 18)..(row.boundsNorm[3] + 18) &&
                    tb.text.trim().isNotEmpty()
            }?.text?.trim().orEmpty()
            if (rightTime.isNotEmpty()) {
                rowTimes[title] = rightTime
            }
        }
        return HomeUnreadSignals(
            redBadgeTitles = redTitles,
            previewByTitle = previews,
            timeByTitle = rowTimes,
            topHeaderCleanZeroUnread = topClean,
        )
    }

    private val NOTIF_COUNT_PREFIX_RE = Regex("""^\[\d+条\]\s*""")
    private val NOTIF_BUNDLED_SENDER_RE = Regex("""^(?:\[\d+条\]\s*)?([^:：\n]{1,32})[:：]\s*.+$""")
    private val CLOCK_TIME_HOME_RE = Regex("""^(?:凌晨|早上|上午|中午|下午|晚上)?\s*\d{1,2}:\d{2}$""")

    internal fun extractNotificationSenderCandidates(title: String, fullText: String): List<String> {
        val cleanTitle = title.trim().replace(NOTIF_COUNT_PREFIX_RE, "").trim()
        if (GROUP_SUFFIX_RE.matches(cleanTitle)) return emptyList()
        val out = LinkedHashSet<String>()
        if (cleanTitle.isNotEmpty() &&
            !cleanTitle.equals("微信", ignoreCase = true) &&
            !cleanTitle.equals("WeChat", ignoreCase = true)
        ) {
            // A named group can omit its member count and the OS group flag. In that
            // case "member: body" belongs to the conversation, never to a second target.
            return listOf(cleanTitle)
        }
        if (cleanTitle.isEmpty()) return emptyList()
        for (line in fullText.lines()) {
            val m = NOTIF_BUNDLED_SENDER_RE.find(line.trim()) ?: continue
            val sender = m.groupValues.getOrNull(1)?.trim().orEmpty()
            if (sender.isNotEmpty() &&
                !sender.equals("微信", ignoreCase = true) &&
                !sender.equals("WeChat", ignoreCase = true) &&
                !GROUP_SUFFIX_RE.matches(sender)
            ) {
                out.add(sender)
            }
        }
        return out.toList()
    }

    internal fun isFreshClockRowTimeAdvance(prevTime: String?, curTime: String): Boolean {
        val prev = prevTime?.replace(Regex("""\s+"""), "")?.trim().orEmpty()
        val cur = curTime.replace(Regex("""\s+"""), "").trim()
        if (prev.isEmpty() || cur.isEmpty() || prev == cur) return false
        return CLOCK_TIME_HOME_RE.matches(cur)
    }

    private fun foldTraditionalGlyphsForKey(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            sb.append(
                when (ch) {
                    '別' -> '别'
                    '錯' -> '错'
                    '認' -> '认'
                    '請' -> '请'
                    '確' -> '确'
                    '戶' -> '户'
                    '讀' -> '读'
                    '執' -> '执'
                    '顯' -> '显'
                    '處' -> '处'
                    '隊' -> '队'
                    '復' -> '复'
                    '發' -> '发'
                    '動' -> '动'
                    '經' -> '经'
                    '著' -> '着'
                    '於' -> '于'
                    '臺' -> '台'
                    '裡' -> '里'
                    '羣' -> '群'
                    '門' -> '门'
                    '個' -> '个'
                    '見' -> '见'
                    '問' -> '问'
                    '說' -> '说'
                    '還' -> '还'
                    '這' -> '这'
                    '會' -> '会'
                    '時' -> '时'
                    '過' -> '过'
                    '長' -> '长'
                    '開' -> '开'
                    '關' -> '关'
                    else -> ch
                }
            )
        }
        return sb.toString()
    }

    private fun normalizePreviewKey(raw: String): String =
        foldTraditionalGlyphsForKey(
            raw.replace(NOTIF_COUNT_PREFIX_RE, "")
                .replace(Regex("""\s+"""), "")
                .trimEnd('.', '…')
        )

    private fun stripLeadingOcrEdgeBar(raw: String): String =
        raw.replace(Regex("""^[|｜](?=[\u4E00-\u9FFF])"""), "")

    internal fun normalizeBubbleKey(raw: String): String =
        foldTraditionalGlyphsForKey(stripLeadingOcrEdgeBar(raw.replace(Regex("""\s+"""), "").trim()))

    internal fun boundedEditDistanceForOcr(a: String, b: String, maxDist: Int): Int =
        boundedEditDistance(a, b, maxDist)

    private val POLLUTED_SHORT_WRAP_TAIL_RE = Regex("""^[|｜]?[(\[（【]?[A-Za-z0-9]{1,2}[)\]）】][.。!！?？,，、;；]?$""")

    internal fun isMeaningfulTailAnchor(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty()) return false
        return !POLLUTED_SHORT_WRAP_TAIL_RE.matches(t)
    }

    private fun boundedEditDistance(a: String, b: String, maxDist: Int): Int {
        if (kotlin.math.abs(a.length - b.length) > maxDist) return maxDist + 1
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            var rowMin = cur[0]
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                val v = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                cur[j] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin > maxDist) return maxDist + 1
            val tmp = prev; prev = cur; cur = tmp
        }
        return prev[b.length]
    }

    private val DIGIT_RUN_RE = Regex("""\d+""")
    private val FUZZY_SEMANTIC_GUARD_CHARS = charArrayOf('不', '无', '未', '非', '勿', '吗', '呢', '?', '？')
    private val FUZZY_SEMANTIC_GUARD_WORDS = listOf("取消", "退款", "退货", "不要", "不用")

    private fun extractDigitRuns(s: String): List<String> =
        DIGIT_RUN_RE.findAll(s).map { it.value }.toList()

    private fun hasFuzzySemanticMismatch(na: String, nb: String): Boolean {
        for (ch in FUZZY_SEMANTIC_GUARD_CHARS) {
            if (na.count { it == ch } != nb.count { it == ch }) return true
        }
        for (kw in FUZZY_SEMANTIC_GUARD_WORDS) {
            if (na.contains(kw) != nb.contains(kw)) return true
        }
        return false
    }

    internal fun bubblesMatchFuzzy(a: String, b: String): Boolean {
        val na = stripLeadingOcrEdgeBar(normalizePreviewKey(a))
        val nb = stripLeadingOcrEdgeBar(normalizePreviewKey(b))
        if (na.isEmpty() || nb.isEmpty()) return false
        if (VerifiedSendOcrPolicy.criticalTokens(a) != VerifiedSendOcrPolicy.criticalTokens(b)) return false
        if (VerifiedSendOcrPolicy.criticalHan(na) != VerifiedSendOcrPolicy.criticalHan(nb)) return false
        if (na == nb) return true
        val digitsA = extractDigitRuns(na)
        val digitsB = extractDigitRuns(nb)
        if (digitsA != digitsB) return false
        if (hasFuzzySemanticMismatch(na, nb)) return false
        if (kotlin.math.abs(na.length - nb.length) > 1) return false
        val maxLen = maxOf(na.length, nb.length)
        if (maxLen >= 4) {
            val allowed = if (na.length == nb.length && maxLen >= 10) 2 else 1
            if (boundedEditDistance(na, nb, allowed) <= allowed) return true
        }
        return false
    }

    data class InboundBubbleCandidate(
        val text: String,
        val normKey: String,
        val rightSelfAnchorKey: String,
        val occurrenceAfterRightSelf: Int,
        val dedupeNonce: String = "",
    )

    private val recentSelfRepliesByContact = java.util.concurrent.ConcurrentHashMap<String, java.util.ArrayDeque<String>>()

    @Volatile var recentArrival: InPlaceReply? = null

    /** Only a newly acknowledged, visible last incoming text can prime this shortcut. */
    internal fun rememberArrival(
        frame: WindowOcrFrame, contact: VerifiedContactSession, epoch: Long, text: String,
        tail: WeChatChatBackfillVerifier.ParsedChatItem?,
    ) {
        recentArrival = null
        val fingerprint = frame.replyScreenDigest ?: return
        if (frame.windowId != contact.windowId || frame.osWindowUserMatchPrimary == false ||
            contact.role != ContactVerificationRole.CUSTOMER || contact.androidUserId != 0 ||
            contact.cloneSlot != "primary" || frame.readAtElapsed <= 0L ||
            !confirmedArrivalTitle(frame, contact.displayTitle) ||
            WeChatChatBackfillVerifier.hasNotAtBottomOcrEvidence(frame.blocks) ||
            tail == null || tail.side != WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND ||
            !tail.hasBubbleContainerProof || !tail.hasCorroboratedConfidence ||
            tail.msgType != "text" || tail.text.trim() != text.trim() || text.isBlank()
        ) return
        recentArrival = InPlaceReply(contact, epoch, frame.readAtElapsed,
            VerifiedOperatorCommand.digest(text.trim()), fingerprint)
    }

    private data class SentProof(
        val session: VerifiedContactSession, val text: String, val atMs: Long, val epoch: Long,
    )
    private val confirmedTails = LinkedHashMap<String, SentProof>()

    internal fun recordConfirmedReply(contact: VerifiedContactSession, text: String, now: Long = System.currentTimeMillis()) {
        val proof = SentProof(contact, text, now, WeChatIsolationController.currentSessionEpoch())
        synchronized(confirmedTails) {
            confirmedTails.entries.removeAll { now - it.value.atMs !in 0L..60_000L }
            confirmedTails[contact.stableContactId] = proof
        }
    }

    internal fun verifiedTail(contact: VerifiedContactSession, now: Long = System.currentTimeMillis()): List<String> {
        val proof = synchronized(confirmedTails) { confirmedTails[contact.stableContactId] } ?: return emptyList()
        if (now - proof.atMs !in 0L..60_000L || proof.epoch != WeChatIsolationController.currentSessionEpoch() ||
            !VerifiedSendOcrPolicy.sameSession(proof.session, contact)
        ) return emptyList()
        return listOf(proof.text)
    }

    internal fun matchesVerifiedTail(text: String, confirmed: List<String>): Boolean {
        if (text.isBlank()) return false
        val expected = confirmed.lastOrNull()?.takeIf { it.isNotBlank() } ?: return false
        if (VerifiedSendOcrPolicy.criticalTokens(text) != VerifiedSendOcrPolicy.criticalTokens(expected)) return false
        val normObs = VerifiedSendOcrPolicy.canonicalForCompare(normalizeBubbleKey(text))
        val normExp = VerifiedSendOcrPolicy.canonicalForCompare(normalizeBubbleKey(expected))
        if (normObs.isEmpty() || normExp.isEmpty()) return false
        if (normObs == normExp) return true
        // Short generic phrases (<6 normalized chars, e.g. "收到", "好的", "已处理") require exact punctuation-canonical equality;
        // longer replies tolerate ML Kit punctuation/1-char OCR jitter while preserving strict criticalTokens & negation checks.
        if (normExp.length < 6) return false
        if (VerifiedSendOcrPolicy.criticalHan(normObs) != VerifiedSendOcrPolicy.criticalHan(normExp) ||
            hasFuzzySemanticMismatch(normObs, normExp)
        ) return false
        val obs = normObs.filter(Char::isLetterOrDigit)
        val exp = normExp.filter(Char::isLetterOrDigit)
        return exp.length >= 6 && boundedEditDistance(obs, exp, 1) <= 1
    }

    internal fun recordRecentSelfReply(stableContactId: String, replyText: String) {
        val sid = stableContactId.trim()
        val clean = replyText.trim()
        if (sid.isEmpty() || clean.isEmpty()) return
        val dq = recentSelfRepliesByContact.computeIfAbsent(sid) { java.util.ArrayDeque() }
        synchronized(dq) {
            dq.remove(clean)
            dq.addLast(clean)
            while (dq.size > 6) dq.removeFirst()
        }
    }

    internal fun getRecentSelfReplies(stableContactId: String): List<String> {
        val sid = stableContactId.trim()
        if (sid.isEmpty()) return emptyList()
        val dq = recentSelfRepliesByContact[sid] ?: return emptyList()
        return synchronized(dq) { dq.toList() }
    }

    private fun canonicalizePunctForShortTailEcho(raw: String): String =
        foldTraditionalGlyphsForKey(raw.trim())
            .replace(Regex("""\s+"""), "")
            .replace('（', '(')
            .replace('）', ')')
            .replace('【', '[')
            .replace('】', ']')
            .replace('。', '.')
            .replace('，', ',')
            .replace('！', '!')
            .replace('？', '?')
            .replace('：', ':')
            .replace('；', ';')
            .replace('～', '~')

    private fun stripForEchoCompare(raw: String): String =
        foldTraditionalGlyphsForKey(stripLeadingOcrEdgeBar(raw))
            .replace(Regex("""[\s|｜丨,，.。!！?？;；:：、~～·•\-—_()（）\[\]【】"“”'‘’]+"""), "")

    internal fun isLikelyWrappedSelfReplyEcho(
        candidateText: String,
        recentSelfReplies: List<String>,
    ): Boolean {
        if (recentSelfReplies.isEmpty()) return false
        val trimmedCand = candidateText.trim()
        val candNorm = stripForEchoCompare(trimmedCand)
        if (candNorm.isEmpty()) return false
        if (candNorm.length < 6) {
            // Short wrapped tail guard: only match parenthesized option/citation tails (e.g. "(A)。") or OCR wrap-bar fragments ("|好的。")
            val looksLikeWrappedShortFragment = POLLUTED_SHORT_WRAP_TAIL_RE.matches(trimmedCand) ||
                trimmedCand.startsWith("|") || trimmedCand.startsWith("｜") ||
                trimmedCand.startsWith(")") || trimmedCand.startsWith("）")
            if (!looksLikeWrappedShortFragment) return false
            val candRawCanon = canonicalizePunctForShortTailEcho(trimmedCand.trimStart('|', '｜'))
            if (candRawCanon.length < 2) return false
            return recentSelfReplies.any { selfRaw ->
                val selfRawCanon = canonicalizePunctForShortTailEcho(selfRaw)
                selfRawCanon.length >= candRawCanon.length + 4 && selfRawCanon.endsWith(candRawCanon)
            }
        }
        val tokens = VerifiedSendOcrPolicy.criticalTokens(trimmedCand)
        val critical = VerifiedSendOcrPolicy.criticalHan(candNorm)
        for (selfRaw in recentSelfReplies) {
            // The lossy punctuation stripper erases signs and decimal points. Never
            // use a sliding fuzzy window to suppress a changed amount or model.
            if (tokens.isNotEmpty() || VerifiedSendOcrPolicy.criticalTokens(selfRaw).isNotEmpty()) {
                val rawTail = canonicalizePunctForShortTailEcho(trimmedCand.trimStart('|', '｜'))
                val rawSelf = canonicalizePunctForShortTailEcho(selfRaw)
                if (!rawSelf.endsWith(rawTail)) continue
                val prefix = rawSelf.dropLast(rawTail.length)
                if (prefix.isNotEmpty() && prefix.last() in "￥¥$€£+＋-－−" && rawTail.first().isDigit()) continue
                if (VerifiedSendOcrPolicy.criticalTokens(rawSelf) ==
                    VerifiedSendOcrPolicy.criticalTokens(prefix) + tokens
                ) return true
                continue
            }
            val selfNorm = stripForEchoCompare(selfRaw)
            if (selfNorm.length < candNorm.length) continue
            if (selfNorm.contains(candNorm)) return true
            val maxDist = if (candNorm.length >= 10) 2 else 1
            // Check trailing and sliding windows against OCR char noise (e.g. 着→看, 接→按)
            val tailStart = (selfNorm.length - candNorm.length).coerceAtLeast(0)
            for (start in tailStart downTo 0) {
                val window = selfNorm.substring(start, start + candNorm.length)
                if (boundedEditDistance(candNorm, window, maxDist) <= maxDist &&
                    VerifiedSendOcrPolicy.criticalHan(window) == critical &&
                    !hasFuzzySemanticMismatch(candNorm, window)
                ) return true
            }
        }
        return false
    }

    internal fun collectNewInboundBubblesFromPrivateChat(
        visibleBubbles: List<WeChatChatBackfillVerifier.ParsedChatItem>,
        knownAnchors: List<String>,
        deliveredNormKeys: Set<String>,
        lastDeliveredRightSelfPair: Pair<String, Int>?,
        hasExplicitUnreadTrigger: Boolean,
        unreadCountHint: Int,
        recentSelfReplies: List<String> = emptyList(),
        verifiedSentSelfReplies: List<String>? = null,
    ): List<InboundBubbleCandidate> {
        val trustedSentSelfReplies = verifiedSentSelfReplies.orEmpty()
        val clean = visibleBubbles.filter { item ->
            !item.isSystemNotice &&
                item.text.trim().isNotEmpty() &&
                (item.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND ||
                    item.side == WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF)
        }
        if (clean.isEmpty()) return emptyList()
        val validAnchors = knownAnchors.map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.last().side == WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF) {
            return collectSandwichedInboundBeforeTrailingSelf(
                clean = clean,
                validAnchors = validAnchors,
                deliveredNormKeys = deliveredNormKeys,
                lastDeliveredRightSelfPair = lastDeliveredRightSelfPair,
                recentSelfReplies = recentSelfReplies,
                verifiedSentSelfReplies = trustedSentSelfReplies,
            )
        }

        val lastRightSelfIdx = clean.indexOfLast { it.side == WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF }

        if (lastRightSelfIdx >= 0) {
            val rightSelfRaw = clean[lastRightSelfIdx].text
            val rightSelfKey = normalizeBubbleKey(rightSelfRaw).take(48)
            val afterSelf = clean.subList(lastRightSelfIdx + 1, clean.size)
            if (afterSelf.isEmpty()) return emptyList()

            val trackedCount = if (lastDeliveredRightSelfPair != null &&
                bubblesMatchFuzzy(lastDeliveredRightSelfPair.first, rightSelfKey)
            ) {
                lastDeliveredRightSelfPair.second
            } else {
                0
            }
            val rightSelfIsVerifiedSessionAnchor =
                (lastDeliveredRightSelfPair != null && bubblesMatchFuzzy(lastDeliveredRightSelfPair.first, rightSelfKey)) ||
                    matchesVerifiedTail(rightSelfRaw, trustedSentSelfReplies)

            val matchesDeliveredOrAnchor: (String) -> Boolean = { rawText ->
                val nk = normalizeBubbleKey(rawText)
                nk in deliveredNormKeys ||
                    deliveredNormKeys.any { bubblesMatchFuzzy(nk, it) } ||
                    validAnchors.any { bubblesMatchFuzzy(rawText, it) }
            }

            val startIdxInAfter = when {
                trackedCount in 1 until afterSelf.size -> trackedCount
                trackedCount >= afterSelf.size && afterSelf.all { b -> matchesDeliveredOrAnchor(b.text) } -> return emptyList()
                trackedCount >= afterSelf.size && !hasExplicitUnreadTrigger &&
                    (!rightSelfIsVerifiedSessionAnchor || afterSelf.all { b -> matchesDeliveredOrAnchor(b.text) }) &&
                    matchesDeliveredOrAnchor(afterSelf.last().text) -> return emptyList()
                else -> {
                    val lastKnownInAfter = afterSelf.indexOfLast { b -> matchesDeliveredOrAnchor(b.text) }
                    lastKnownInAfter + 1
                }
            }

            val out = ArrayList<InboundBubbleCandidate>()
            // Rescue any earlier undelivered gap bubbles after a live-session verified RIGHT_SELF reply (P1-02)
            if (rightSelfIsVerifiedSessionAnchor && startIdxInAfter > 0) {
                // The contiguous ACK cursor already covers these positions, even when OCR
                // changes a Latin glyph. Rescue only gaps outside the proven prefix.
                for (gapIdx in trackedCount.coerceAtLeast(0) until minOf(startIdxInAfter, afterSelf.size)) {
                    if (afterSelf[gapIdx].side != WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND) continue
                    val gapTxt = afterSelf[gapIdx].text.trim()
                    val gapNk = normalizeBubbleKey(gapTxt)
                    if (gapNk.isNotEmpty() &&
                        !matchesDeliveredOrAnchor(gapTxt) &&
                        !isLikelyWrappedSelfReplyEcho(gapTxt, recentSelfReplies)
                    ) {
                        out.add(
                            InboundBubbleCandidate(
                                text = gapTxt,
                                normKey = gapNk,
                                rightSelfAnchorKey = rightSelfKey,
                                occurrenceAfterRightSelf = gapIdx + 1,
                            )
                        )
                    }
                }
            }
            for (idx in startIdxInAfter until afterSelf.size) {
                if (afterSelf[idx].side != WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND) continue
                val txt = afterSelf[idx].text.trim()
                val nk = normalizeBubbleKey(txt)
                if (nk.isNotEmpty() &&
                    (trackedCount > 0 || !matchesDeliveredOrAnchor(txt)) &&
                    !isLikelyWrappedSelfReplyEcho(txt, recentSelfReplies)
                ) {
                    out.add(
                        InboundBubbleCandidate(
                            text = txt,
                            normKey = nk,
                            rightSelfAnchorKey = rightSelfKey,
                            occurrenceAfterRightSelf = idx + 1,
                        )
                    )
                }
            }
            return out
        }

        // No RIGHT_SELF bubble visible on screen: anchor against deliveredNormKeys / knownAnchors
        val matchesNoSelfKnown: (String) -> Boolean = { rawText ->
            val nk = normalizeBubbleKey(rawText)
            nk in deliveredNormKeys ||
                deliveredNormKeys.any { bubblesMatchFuzzy(nk, it) } ||
                validAnchors.any { bubblesMatchFuzzy(rawText, it) }
        }
        val anchorIdx = clean.indexOfLast { b -> matchesNoSelfKnown(b.text) }
        val slice: List<WeChatChatBackfillVerifier.ParsedChatItem> = when {
            anchorIdx >= 0 -> clean.subList(anchorIdx + 1, clean.size)
            hasExplicitUnreadTrigger -> {
                var trailingLeft = 0
                for (i in clean.indices.reversed()) {
                    if (clean[i].side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND) {
                        trailingLeft++
                    } else {
                        break
                    }
                }
                val countToTake = if (validAnchors.isNotEmpty()) {
                    trailingLeft
                } else {
                    minOf(maxOf(1, unreadCountHint), trailingLeft)
                }
                if (countToTake > 0) clean.takeLast(countToTake) else emptyList()
            }
            else -> emptyList()
        }

        return slice.mapIndexedNotNull { idx, item ->
            if (item.side != WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND) return@mapIndexedNotNull null
            val txt = item.text.trim()
            val nk = normalizeBubbleKey(txt)
            if (nk.isEmpty() || matchesNoSelfKnown(txt) || isLikelyWrappedSelfReplyEcho(txt, recentSelfReplies)) {
                return@mapIndexedNotNull null
            }
            InboundBubbleCandidate(
                text = txt,
                normKey = nk,
                rightSelfAnchorKey = "",
                occurrenceAfterRightSelf = idx + 1,
            )
        }
    }

    private fun collectSandwichedInboundBeforeTrailingSelf(
        clean: List<WeChatChatBackfillVerifier.ParsedChatItem>,
        validAnchors: List<String>,
        deliveredNormKeys: Set<String>,
        lastDeliveredRightSelfPair: Pair<String, Int>? = null,
        recentSelfReplies: List<String> = emptyList(),
        verifiedSentSelfReplies: List<String> = emptyList(),
    ): List<InboundBubbleCandidate> {
        if (validAnchors.isEmpty() && deliveredNormKeys.isEmpty() && verifiedSentSelfReplies.isEmpty()) return emptyList()
        var trailingSelfStart = clean.size
        while (trailingSelfStart > 0 && clean[trailingSelfStart - 1].side == WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF) {
            trailingSelfStart--
        }
        if (trailingSelfStart <= 0) return emptyList()
        var prevSelfIdx = trailingSelfStart - 1
        while (prevSelfIdx >= 0 && clean[prevSelfIdx].side != WeChatChatBackfillVerifier.ChatBubbleSide.RIGHT_SELF) {
            prevSelfIdx--
        }
        val between = clean.subList(prevSelfIdx + 1, trailingSelfStart)
        if (between.isEmpty()) return emptyList()
        val matchesKnownBubble: (String) -> Boolean = { rawText ->
            val nk = normalizeBubbleKey(rawText)
            nk in deliveredNormKeys ||
                validAnchors.any { bubblesMatchFuzzy(rawText, it) } ||
                deliveredNormKeys.any { bubblesMatchFuzzy(nk, it) }
        }
        // Even a matching customer anchor may be a common historical phrase.
        if (!matchesVerifiedTail(clean.last().text, verifiedSentSelfReplies)) return emptyList()
        val lastKnownIdx = between.indexOfLast { b -> matchesKnownBubble(b.text) }
        val prevSelfIsVerifiedAnchor = prevSelfIdx >= 0 && (
            validAnchors.any { bubblesMatchFuzzy(clean[prevSelfIdx].text, it) } ||
                (lastDeliveredRightSelfPair != null && bubblesMatchFuzzy(clean[prevSelfIdx].text, lastDeliveredRightSelfPair.first))
            )
        if (lastKnownIdx >= between.lastIndex) return emptyList()
        if (lastKnownIdx < 0 && !prevSelfIsVerifiedAnchor) return emptyList()
        val startIdx = if (lastKnownIdx >= 0) lastKnownIdx + 1 else 0
        val prevSelfKey = if (prevSelfIdx >= 0) {
            normalizeBubbleKey(clean[prevSelfIdx].text).take(48)
        } else {
            ""
        }
        val out = ArrayList<InboundBubbleCandidate>()
        for (idx in startIdx until between.size) {
            val item = between[idx]
            if (item.side != WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND) continue
            val txt = item.text.trim()
            val nk = normalizeBubbleKey(txt)
            if (nk.isEmpty() || matchesKnownBubble(txt) || isLikelyWrappedSelfReplyEcho(txt, recentSelfReplies)) continue
            out.add(
                InboundBubbleCandidate(
                    text = txt,
                    normKey = nk,
                    rightSelfAnchorKey = prevSelfKey,
                    occurrenceAfterRightSelf = idx + 1,
                )
            )
        }
        return out
    }

    internal fun stripSyntheticInboundPrefix(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("客户发来消息：")) {
            trimmed.removePrefix("客户发来消息：").trim()
        } else {
            trimmed
        }
    }

    internal fun homePreviewMatchesTail(homePreview: String, knownTail: String): Boolean {
        val rawPreview = stripSyntheticInboundPrefix(homePreview)
        val rawTail = stripSyntheticInboundPrefix(knownTail)
        val cleanPreview = normalizePreviewKey(rawPreview)
        val cleanTail = normalizePreviewKey(rawTail)
        if (cleanPreview.isEmpty() || cleanTail.isEmpty()) return false
        if (cleanPreview == cleanTail) return true
        val previewEllipsized = rawPreview.endsWith("...") || rawPreview.endsWith("…")
        val tailEllipsized = rawTail.endsWith("...") || rawTail.endsWith("…")
        val minLen = minOf(cleanPreview.length, cleanTail.length)
        // Never allow a short reply ("好", "好的", "1") to falsely match a longer prior tail ("好的，马上帮您查").
        if (minLen < 10 && !previewEllipsized && !tailEllipsized) return false
        return cleanTail.startsWith(cleanPreview) || cleanPreview.startsWith(cleanTail)
    }

    private val MANAGER_CMD_HOME_PREVIEW_RE =
        Regex("""^(?:\[\d+条\]\s*)?(?:接管|回|回复|交还|记录|纪录)\s*(?:[Hh]\s*)?\d{1,6}""")
    private val TOP_WECHAT_UNREAD_RE = Regex("""^(?:微信|WeChat)\s*[（(]\s*(\d+)\s*[）)]$""", RegexOption.IGNORE_CASE)
    private val TOP_WECHAT_CLEAN_RE = Regex("""^(?:微信|WeChat)$""", RegexOption.IGNORE_CASE)

    internal fun parseTopWeChatUnreadCount(blocks: List<OcrLineBlock>): Int? {
        val header = blocks.filter { b ->
            b.boundsNorm.size == 4 && ((b.boundsNorm[1] + b.boundsNorm[3]) / 2) in 30..135
        }
        for (b in header) {
            val t = b.text.trim()
            TOP_WECHAT_UNREAD_RE.find(t)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        }
        var clean = false
        for (title in header.filter { TOP_WECHAT_CLEAN_RE.matches(it.text.trim()) }) {
            val cy = (title.boundsNorm[1] + title.boundsNorm[3]) / 2
            val suffix = header.filter {
                it.boundsNorm[0] >= title.boundsNorm[2] - 10 && it !== title &&
                    kotlin.math.abs((it.boundsNorm[1] + it.boundsNorm[3]) / 2 - cy) <= 16
            }.sortedBy { it.boundsNorm[0] }.joinToString("") { it.text.trim() }
            val count = Regex("""[（(]\s*(\d+)\s*[）)]""").find(suffix)?.groupValues?.get(1)?.toIntOrNull()
            if (count != null) return count
            if (suffix.any { it in "()（）" || it.isDigit() }) return null
            clean = true
        }
        return if (clean) 0 else null
    }

    internal fun canReportClean(frame: WindowOcrFrame, verifiedContactsClean: Boolean): Boolean =
        frame.topHeaderCleanZeroUnread && verifiedContactsClean && frame.redBadgeTitles.isEmpty()

    internal fun unreadJumpBudget(previous: Int?, current: Int, remaining: Int): Int = when {
        current == 0 -> 0
        previous == null || current > previous -> 4
        else -> remaining
    }

    // A double tap on 微信(N) in the toolbar returns to the newest conversations.
    // The bottom tab cycles through unread rows and can keep landing on an old one.
    internal fun recentRowsTitle(frame: WindowOcrFrame): OcrLineBlock? {
        val blocks = frame.blocks
        if (frame.windowId <= 0 || frame.osWindowUserMatchPrimary == false ||
            isFts(frame.activity) || classifyScreen(frame) !is PrimaryScreenKind.HomeList ||
            homeUnreadTab(blocks) == null || hasHomeListTopAnchor(blocks)
        ) return null
        val tabNames = blocks.filter {
            it.reliableLabel() && it.centerY() in 895..990 && it.text.trim() in MAIN_TAB_NAMES
        }.map { it.text.trim() }.distinct()
        if (tabNames.size < 3) return null
        val title = blocks.singleOrNull {
            val b = it.boundsNorm
            b.size == 4 && it.centerY() in 30..114 &&
                (TOP_WECHAT_UNREAD_RE.matches(it.text.trim()) || TOP_WECHAT_CLEAN_RE.matches(it.text.trim()))
        } ?: return null
        val b = title.boundsNorm
        return title.takeIf {
            it.reliableLabel() && b[0] in 300..499 && b[2] in 470..700 && b[0] < b[2] &&
                b[1] in 35..90 && b[3] in (b[1] + 1)..112 && (b[0] + b[2]) / 2 in 430..570 &&
                it.centerY() in 52..96
        }
    }

    internal class HomeUnreadJumps {
        private var window = -1
        private var previous: Int? = null
        private var remaining = 0
        private var checkRecent = false
        private var lastJumpMs: Long? = null

        fun cancel() {
            remaining = 0
            checkRecent = false
        }

        fun reset() {
            cancel()
            window = -1
            previous = null
            lastJumpMs = null
        }

        // A new count starts one bounded search. Pinned-list handling runs before
        // takeTarget, so defer consuming the search until that scan has finished.
        fun observe(windowId: Int, unread: Int): Boolean {
            if (window != windowId) {
                reset()
                window = windowId
            }
            val before = previous
            previous = unread
            remaining = unreadJumpBudget(before, unread, remaining)
            if (unread == 0) cancel()
            else if (before == null || unread > before) checkRecent = true
            return unread == 0 || unread != before
        }

        fun takeTarget(frame: WindowOcrFrame, nowMs: Long): OcrLineBlock? {
            if (window != frame.windowId || window <= 0 || frame.osWindowUserMatchPrimary == false ||
                lastJumpMs?.let { nowMs - it < 4_000L } == true
            ) return null
            val tab = homeUnreadTab(frame.blocks) ?: return null
            if (checkRecent) {
                checkRecent = false
                val title = recentRowsTitle(frame)
                if (title != null) {
                    lastJumpMs = nowMs
                    return title
                }
            }
            if (remaining <= 0) return null
            remaining--
            // Do not strand the next patrol on an unrelated, old unread row.
            checkRecent = remaining == 0
            lastJumpMs = nowMs
            return tab
        }
    }

    internal fun pinnedControl(blocks: List<OcrLineBlock>, expand: Boolean): IntArray? {
        val label = if (expand) {
            Regex("""^\d+个置顶聊天(?:[>＞vV∨⌄^∧⌃•·.]+)?$""")
        } else {
            Regex("""^(?:[>＞vV∨⌄^∧⌃•·.]+)?折叠置顶聊天(?:[>＞vV∨⌄^∧⌃•·.]+)?$""")
        }
        return blocks.singleOrNull {
            val b = it.boundsNorm
            b.size == 4 && (b[1] + b[3]) / 2 in 135..895 && b[0] in 80..620 && (b[0] + b[2]) / 2 in 160..820 &&
                label.matches(it.text.filterNot(Char::isWhitespace))
        }?.boundsNorm
    }

    internal fun canBackAfterIme(
        before: PrimaryScreenKind, after: PrimaryScreenKind?, originalWindow: Int,
        observedWindow: Int?, focusedWindow: Int?, paused: Boolean,
    ): Boolean = !paused && originalWindow > 0 && observedWindow == originalWindow && focusedWindow == originalWindow &&
        when (before) {
            is PrimaryScreenKind.GroupChat -> after is PrimaryScreenKind.GroupChat && before.chatTitle == after.chatTitle
            is PrimaryScreenKind.SearchPage -> after is PrimaryScreenKind.SearchPage
            is PrimaryScreenKind.SubPage -> after is PrimaryScreenKind.SubPage
            else -> false
        }

    internal fun canMergeCard(items: List<InboundBubbleCandidate>): Boolean =
        items.singleOrNull()?.text?.length?.let { it <= 240 } == true

    internal suspend fun withQueuedContact(requeue: () -> Unit, navigate: suspend () -> Boolean) {
        var completed = false
        try {
            completed = navigate()
        } finally {
            if (!completed) requeue()
        }
    }

    /**
     * When WeChat's "折叠置顶聊天" row is pushed down to the lower half of the screen (y >= 500),
     * many pinned chats are expanded and pushing active/new unpinned chats off the bottom edge.
     */
    internal fun findExpandedPinnedFoldRow(blocks: List<OcrLineBlock>): IntArray? {
        val hit = pinnedControl(blocks, expand = false) ?: return null
        return hit.takeIf { (it[1] + it[3]) / 2 >= 500 }?.copyOf()
    }

    private fun candidateTextsForRow(b: OcrLineBlock): List<String> {
        val pri = b.text.trim()
        val sec = if (b.secondaryConfidence.isFinite() &&
            b.secondaryConfidence >= WeChatChatBackfillVerifier.MIN_OCR_CONFIDENCE
        ) {
            b.secondaryText.trim()
        } else {
            ""
        }
        return listOf(pri, sec).filter { it.isNotEmpty() }.distinct()
    }

    internal fun hasHomeListTopAnchor(blocks: List<OcrLineBlock>): Boolean =
        blocks.any { b ->
            if (b.boundsNorm.size != 4) return@any false
            val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
            cy in 90..490 && candidateTextsForRow(b).any { t ->
                t.contains("折叠置顶聊天") ||
                    t.contains("个置顶聊天") ||
                    t.contains("Mac已登录") ||
                    t.contains("Windows已登录") ||
                    t.contains("iPad已登录")
            }
        }

    fun findFirstUnreadPermanentContactOnHomeList(
        frame: WindowOcrFrame,
        lastSeenPreviews: MutableMap<String, String>,
        knownServerTails: Map<String, String> = emptyMap(),
        checkedServerTailPairs: MutableMap<String, String> = LinkedHashMap(),
        lastSeenRowTimes: MutableMap<String, String> = LinkedHashMap(),
        allowClockTimeAdvance: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): UnreadHomeRowHit? {
        val engine = WeChatIsolationController.engine
        val rowBlocks = frame.blocks.filter { b ->
            if (b.boundsNorm.size != 4) return@filter false
            val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
            val cx = (b.boundsNorm[0] + b.boundsNorm[2]) / 2
            val txt = b.text.trim()
            cy in 125..880 &&
                b.boundsNorm[0] in 110..500 &&
                cx in 140..680 &&
                txt.isNotEmpty() &&
                !GROUP_SUFFIX_RE.matches(txt)
        }.sortedBy { it.boundsNorm[1] }

        for (row in rowBlocks) {
            val matchedPair = candidateTextsForRow(row).firstNotNullOfOrNull { candTitle ->
                engine.findUniquePermanentContactByDisplayTitle(candTitle, nowMs)?.let { candTitle to it }
            } ?: continue
            val title = matchedPair.first
            val matched = matchedPair.second
            val sid = matched.stableContactId
            val hasRedBadge = frame.redBadgeTitles.any { WeChatInAppAccountDetector.titlesMatch(it, title) }
            val preview = frame.homePreviewByTitle.entries
                .firstOrNull { WeChatInAppAccountDetector.titlesMatch(it.key, title) }
                ?.value
                .orEmpty()
            val rowTime = frame.homeTimeByTitle.entries
                .firstOrNull { WeChatInAppAccountDetector.titlesMatch(it.key, title) }
                ?.value
                .orEmpty()
            val prevPreview = lastSeenPreviews[sid]
            val prevRowTime = lastSeenRowTimes[sid]
            if (rowTime.isNotBlank()) {
                lastSeenRowTimes[sid] = rowTime
            }
            val serverTail = knownServerTails[sid].orEmpty().trim()
            val pairKey = "${normalizePreviewKey(serverTail)}|${normalizePreviewKey(preview)}"

            val previewChangedWhileWatching =
                prevPreview != null &&
                    preview.isNotBlank() &&
                    !homePreviewMatchesTail(preview, prevPreview) &&
                    (serverTail.isBlank() || !homePreviewMatchesTail(preview, serverTail))

            val unsyncedFromServerTail =
                preview.isNotBlank() &&
                    when (matched.role) {
                        ContactVerificationRole.CUSTOMER ->
                            serverTail.isNotBlank() &&
                                !homePreviewMatchesTail(preview, serverTail) &&
                                checkedServerTailPairs[sid] != pairKey
                        ContactVerificationRole.MANAGER ->
                            prevPreview == null && MANAGER_CMD_HOME_PREVIEW_RE.containsMatchIn(preview)
                    }

            val rowClockTimeAdvanced =
                allowClockTimeAdvance &&
                    isFreshClockRowTimeAdvance(prevRowTime, rowTime)

            if (hasRedBadge || previewChangedWhileWatching || unsyncedFromServerTail || rowClockTimeAdvanced) {
                if (preview.isNotBlank()) {
                    lastSeenPreviews[sid] = preview
                }
                if (serverTail.isNotBlank() && preview.isNotBlank()) {
                    checkedServerTailPairs[sid] = pairKey
                }
                val countHint = Regex("""^\[(\d+)条\]""").find(preview)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(1, 10) ?: 1
                val hasUnreadEvidence = hasRedBadge || previewChangedWhileWatching || rowClockTimeAdvanced
                return UnreadHomeRowHit(
                    contact = matched,
                    rowBoundsNorm = row.boundsNorm,
                    preview = preview,
                    unreadCountHint = countHint,
                    hasUnreadEvidence = hasUnreadEvidence,
                )
            } else if (prevPreview == null && preview.isNotBlank()) {
                lastSeenPreviews[sid] = preview
            }
        }
        return null
    }

    private fun OcrLineBlock.centerY() = (boundsNorm[1] + boundsNorm[3]) / 2

    private fun OcrLineBlock.reliableLabel(): Boolean =
        boundsNorm.size == 4 && WeChatChatBackfillVerifier.hasValidHighConfidence(confidence) &&
            text.isNotBlank() && candidateTextsForRow(this).size == 1 &&
            !hasBubbleContainerProof && provenBubbleSide == 0

    private fun OcrLineBlock.corroboratedLabel(allowWechatIdColonFold: Boolean = false): Boolean {
        if (boundsNorm.size != 4 || text.isBlank() || hasBubbleContainerProof || provenBubbleSide != 0) return false
        val cands = candidateTextsForRow(this)
        if (cands.isEmpty()) return false
        val idFoldConsensus = allowWechatIdColonFold &&
            cands.map { normalizedIdLabel(it) }.let { ids -> ids.all { !it.isNullOrBlank() } && ids.distinct().size == 1 }
        val confOk = WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(
            this,
            allowWechatIdLabelColonFold = allowWechatIdColonFold,
        ) || (idFoldConsensus &&
            WeChatChatBackfillVerifier.isEligibleForSecondPass(confidence) &&
            WeChatChatBackfillVerifier.hasValidHighConfidence(secondaryConfidence) &&
            normalizedIdLabel(text) != null && normalizedIdLabel(text) == normalizedIdLabel(secondaryText))
        if (!confOk) return false
        return cands.size == 1 || idFoldConsensus
    }

    private fun OcrLineBlock.corroboratedQueryFor(id: String, fts: Boolean): Boolean {
        if (boundsNorm.size != 4 || text.isBlank() || hasBubbleContainerProof || provenBubbleSide != 0) return false
        val allowBackChevron = fts && boundsNorm[0] < 95
        if (!matchesQuery(text, id, fts, allowCompactSecondaryQ = false, allowBackChevron = allowBackChevron)) return false
        val hasHighSec = secondaryConfidence.isFinite() &&
            secondaryConfidence >= WeChatChatBackfillVerifier.MIN_OCR_CONFIDENCE &&
            secondaryText.isNotBlank()
        if (hasHighSec && !matchesQuery(secondaryText, id, fts, allowCompactSecondaryQ = true, allowBackChevron = allowBackChevron)) return false
        if (WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(this)) return true
        return WeChatChatBackfillVerifier.isEligibleForSecondPass(confidence) &&
            hasHighSec &&
            matchesQuery(secondaryText, id, fts, allowCompactSecondaryQ = true, allowBackChevron = allowBackChevron)
    }

    private fun isFts(activity: String) = activity == "com.tencent.mm.plugin.fts.ui.FTSMainUI"

    private fun isSearchLayout(blocks: List<OcrLineBlock>, activity: String = ""): Boolean {
        // Android reports WeChat search as a separate Activity. Screen OCR sometimes
        // merges the magnifier into the placeholder or marks a history row as a bubble.
        val rows = blocks.filter { it.boundsNorm.size == 4 }
        if (isFts(activity)) {
            val field = rows.singleOrNull { it.centerY() in 45..115 && it.boundsNorm[0] in 20..290 &&
                it.boundsNorm[2] in 210..900 && it.text.isNotBlank() && it.provenBubbleSide == 0 &&
                !it.hasBubbleContainerProof &&
                !Regex("""^\d{1,2}:\d{2}$""").matches(it.text.trim()) } ?: return false
            val body = rows.filter { it.centerY() in 135..800 }
            val placeholder = candidateTextsForRow(field).any { it.contains("搜索本地") && it.contains("网络") }
            if (placeholder && body.any { b -> b.boundsNorm[0] < 150 && candidateTextsForRow(b).any { label ->
                    SEARCH_PAGE_BODY_LANDMARKS.any { label.startsWith(it) }
                } }) return true
            return body.any { b ->
                val id = candidateTextsForRow(b).firstNotNullOfOrNull { normalizedIdLabel(it) }
                !id.isNullOrBlank() && field.corroboratedQueryFor(id, true)
            }
        }
        if (blocks.any { b -> b.hasBubbleContainerProof || b.provenBubbleSide != 0 ||
                (b.boundsNorm.size == 4 && b.centerY() < 125 && GROUP_SUFFIX_RE.matches(b.text.trim()))
            }) return false
        val reliable = blocks.filter { it.corroboratedLabel() }
        val top = reliable.filter { it.centerY() in 30..120 }
        val cancel = top.any { it.boundsNorm[0] >= 790 && it.text.trim() == "取消" }
        val query = top.singleOrNull { it.boundsNorm[0] in 90..290 && it.boundsNorm[2] <= 885 }
            ?.text?.trim() ?: return false
        val body = reliable.filter { it.centerY() in 135..820 }
        val landmark = body.any { b -> SEARCH_PAGE_BODY_LANDMARKS.any { b.text.trim().startsWith(it) } }
        val emptySearch = query in setOf("搜索本地或网络结果", "搜索联系人") ||
            (cancel && query in setOf("搜索", "Search"))
        val idLabel = body.any { normalizedIdLabel(it.text) == query }
        val section = body.any { it.text.trim() == "联系人" && it.boundsNorm[0] < 150 }
        return (emptySearch && (landmark || cancel)) || (idLabel && (section || landmark || cancel)) ||
            (cancel && section)
    }

    private fun normalizedIdLabel(text: String): String? {
        val label = text.trim().replace('：', ':')
        if (label.startsWith("微信号:")) return label.substringAfter(':').trim().takeIf { it.isNotEmpty() }
        Regex("""^微信号\s+([A-Za-z][A-Za-z0-9_-]{3,63})$""").matchEntire(label)?.let { return it.groupValues[1] }
        Regex("""^微信号([A-Za-z][A-Za-z0-9_-]{3,63})$""").matchEntire(label)?.let { return it.groupValues[1] }
        return null
    }

    // ML Kit merges the back arrow (< / く), magnifier (Q / 🔍), and caret (|) into FTS queries.
    // Never accept a partial ID, case mismatch, or uncorroborated bare Q<id>.
    private fun matchesQuery(
        raw: String,
        id: String,
        fts: Boolean,
        allowCompactSecondaryQ: Boolean = false,
        allowBackChevron: Boolean = false,
    ): Boolean {
        val t = raw.trim()
        if (t == id) return true
        if (!fts) return false
        val core = t.removeSuffix(" 取消")
            .removeSuffix(" ×")
            .removeSuffix(" ⊗")
            .removeSuffix(" ✕")
            .removeSuffix("|")
            .trimEnd()
        if (core == id || core == "Q $id" || core == "🔍 $id" || core == "🔍$id") return true
        if (allowCompactSecondaryQ && core == "Q$id") return true
        if (allowBackChevron && core.isNotEmpty() && core[0] in setOf('<', 'く', '‹', '＜')) {
            val afterBack = core.drop(1).trimStart()
            if (afterBack == id || afterBack == "Q $id" || afterBack == "Q$id" ||
                afterBack == "🔍 $id" || afterBack == "🔍$id"
            ) return true
        }
        return false
    }

    private fun OcrLineBlock.searchTitleMatches(name: String, fts: Boolean): Boolean {
        if (text.trim() == name && corroboratedLabel()) return true
        // A short CJK title may be read with a stray vertical stroke on its left.
        // Require an independent exact high-confidence read and the paired exact ID below.
        return fts && !hasBubbleContainerProof && provenBubbleSide == 0 &&
            confidence in 0.5f..<WeChatChatBackfillVerifier.MIN_OCR_CONFIDENCE &&
            secondaryConfidence in 0.96f..1f && secondaryText.trim() == name &&
            (text.trim() == name || text.trim() == "|$name")
    }

    internal fun uniqueSearchResult(
        blocks: List<OcrLineBlock>, name: String, sid: String, activity: String = "",
    ): OcrLineBlock? {
        if (name.isBlank() || sid.isBlank() || !isSearchLayout(blocks, activity)) return null
        val rows = blocks.filter { it.boundsNorm.size == 4 }
        val fts = isFts(activity)
        val queryMinX = if (fts) 20 else 90
        val query = rows.singleOrNull {
            it.centerY() in 45..120 && it.boundsNorm[0] in queryMinX..290 &&
                it.boundsNorm[2] in 210..900 &&
                !Regex("""^\d{1,2}:\d{2}$""").matches(it.text.trim())
        } ?: return null
        if (!query.corroboratedQueryFor(sid, fts)) return null
        val cutoff = rows.filter { b ->
            b.centerY() >= 125 && candidateTextsForRow(b).any { label ->
                val text = label.replace('：', ':').trim()
                SEARCH_SECTION_CUTOFF_MARKERS.any { marker ->
                    // Left-aligned section labels and explicit search actions, never arbitrary substrings.
                    (text == marker && (b.boundsNorm[0] < 150 || text != name)) ||
                        text.startsWith("$marker:") || text.startsWith("$marker ") && text != name
                }
            }
        }.minOfOrNull { it.boundsNorm[1] } ?: 780
        val results = rows.filter { it.centerY() in 140 until cutoff && it.boundsNorm[0] in 110..450 }
        val title = results.singleOrNull { name in candidateTextsForRow(it) } ?: return null
        if (!title.searchTitleMatches(name, fts) || GROUP_SUFFIX_RE.matches(name)) return null
        val id = results.singleOrNull { row ->
            normalizedIdLabel(row.text) == sid ||
                (row.corroboratedLabel(allowWechatIdColonFold = true) &&
                    candidateTextsForRow(row).any { normalizedIdLabel(it) == sid })
        } ?: return null
        return title.takeIf { id.corroboratedLabel(allowWechatIdColonFold = true) && id.centerY() - title.centerY() in 12..56 &&
            kotlin.math.abs(id.boundsNorm[0] - title.boundsNorm[0]) <= 50 }
    }

    private fun uniqueSearchResultDiag(
        blocks: List<OcrLineBlock>, name: String, sid: String, activity: String,
    ): String {
        val rows = blocks.filter { it.boundsNorm.size == 4 }
        val fts = isFts(activity)
        val layout = isSearchLayout(blocks, activity)
        val queryMinX = if (fts) 20 else 90
        val qHits = rows.filter {
            it.centerY() in 45..120 && it.boundsNorm[0] in queryMinX..290 &&
                it.boundsNorm[2] in 210..900 && !Regex("""^\d{1,2}:\d{2}$""").matches(it.text.trim())
        }
        val q = qHits.singleOrNull()
        val qOk = q?.corroboratedQueryFor(sid, fts) == true
        val cutoff = rows.filter { b ->
            b.centerY() >= 125 && candidateTextsForRow(b).any { label ->
                val text = label.replace('：', ':').trim()
                SEARCH_SECTION_CUTOFF_MARKERS.any { marker ->
                    (text == marker && (b.boundsNorm[0] < 150 || text != name)) ||
                        text.startsWith("$marker:") || text.startsWith("$marker ") && text != name
                }
            }
        }.minOfOrNull { it.boundsNorm[1] } ?: 780
        val results = rows.filter { it.centerY() in 140 until cutoff && it.boundsNorm[0] in 110..450 }
        val t = results.singleOrNull { name in candidateTextsForRow(it) }
        val tOk = t?.searchTitleMatches(name, fts) == true
        val id = results.singleOrNull { row ->
            candidateTextsForRow(row).any { normalizedIdLabel(it) == sid }
        }
        val idOk = id?.corroboratedLabel(allowWechatIdColonFold = true) == true
        val dy = if (t != null && id != null) id.centerY() - t.centerY() else -1
        fun maskSid(raw: String): String {
            val s = raw.trim()
            if (s.isEmpty()) return "empty"
            if (sid.isNotEmpty() && s.contains(sid)) return s.replace(sid, "<ID>")
            return "len=${s.length}:no_id"
        }
        val qExtra = if (q != null && !qOk) {
            " qConf=${"%.2f".format(q.confidence)} qSecConf=${"%.2f".format(q.secondaryConfidence)} qCrop=${q.mlkitCropCorroborated} qBub=${q.hasBubbleContainerProof} qSide=${q.provenBubbleSide} qB=${q.boundsNorm.joinToString(".")} qShape=${maskSid(q.text)} qSecShape=${maskSid(q.secondaryText)}"
        } else ""
        return "fts=$fts layout=$layout qHits=${qHits.size} qOk=$qOk$qExtra cutoff=$cutoff res=${results.size} tHit=${t != null} tOk=$tOk idHit=${id != null} idOk=$idOk dy=$dy"
    }

    internal fun confirmedArrivalTitle(frame: WindowOcrFrame, name: String): Boolean {
        val header = frame.blocks.singleOrNull { b ->
            b.boundsNorm.size == 4 && b.centerY() in 30..114 &&
                (b.boundsNorm[0] + b.boundsNorm[2]) / 2 in 200..800 && b.text.isNotBlank()
        } ?: return false
        return header.text.trim() == name && !header.hasBubbleContainerProof && header.provenBubbleSide == 0 &&
            !VerifiedSendOcrPolicy.hasGroupTitleMarker(name) && candidateTextsForRow(header).size == 1 &&
            WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(header)
    }

    internal fun trustedTitle(frame: WindowOcrFrame, title: String, expected: String): Boolean =
        title.trim() == expected && !VerifiedSendOcrPolicy.hasGroupTitleMarker(expected) &&
            frame.blocks.count { b ->
                b.corroboratedLabel() && b.centerY() in 30..114 &&
                    (b.boundsNorm[0] + b.boundsNorm[2]) / 2 in 200..800 && b.text.trim() == expected
            } == 1

    // LauncherUI hosts both the chat list and the pull-down mini-program drawer.
    // In the drawer the single WeChat label is centered at the bottom, not on the left.
    internal fun isMiniProgramDrawer(blocks: List<OcrLineBlock>): Boolean =
        blocks.any { it.reliableLabel() && it.text.trim() == "最近使用的小程序" &&
            it.boundsNorm[0] in 0..150 && it.centerY() in 120..390 } &&
            blocks.any { it.reliableLabel() && it.text.trim() == "微信" && it.centerY() in 895..990 &&
                it.boundsNorm[0] >= 380 && it.boundsNorm[2] <= 620 }

    internal fun homeUnreadTab(blocks: List<OcrLineBlock>): OcrLineBlock? {
        if (isMiniProgramDrawer(blocks)) return null
        val tab = blocks.singleOrNull { it.boundsNorm.size == 4 && it.centerY() in 895..990 &&
            it.boundsNorm[0] in 10..190 && it.boundsNorm[2] in 100..245 &&
            it.text.trim() == "微信" } ?: return null
        return tab.takeIf { it.reliableLabel() && blocks.any { other ->
            other.reliableLabel() && other.boundsNorm[0] > 250 &&
                kotlin.math.abs(other.centerY() - it.centerY()) <= 25 &&
                other.text.trim() in setOf("通讯录", "发现", "我")
        } }
    }

    fun classifyScreen(
        frame: WindowOcrFrame,
        expectedTitleHint: String? = null,
    ): PrimaryScreenKind {
        val blocks = frame.blocks
        if (isMiniProgramDrawer(blocks)) return PrimaryScreenKind.SubPage(frame)
        val bottomTabHits = blocks.count { b ->
            b.boundsNorm.size == 4 && b.centerY() >= 885 && b.text.trim() in MAIN_TAB_NAMES
        }
        if (bottomTabHits == 0 && isSearchLayout(blocks, frame.activity)) return PrimaryScreenKind.SearchPage(frame)
        if (bottomTabHits >= 2) {
            val hasWeChatTopHeader = blocks.any { b ->
                if (b.boundsNorm.size != 4) return@any false
                val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
                val txt = b.text.trim()
                cy in 30..135 && (txt == "微信" || txt.startsWith("微信(") || txt.startsWith("微信（") || txt.equals("WeChat", ignoreCase = true))
            }
            val hasNonHomeLandmark = blocks.any { b ->
                val txt = b.text.trim()
                txt == "新的朋友" || txt == "朋友圈" || txt == "扫一扫" || txt.startsWith("微信号")
            }
            return if (hasWeChatTopHeader && !hasNonHomeLandmark) {
                PrimaryScreenKind.HomeList(frame)
            } else {
                PrimaryScreenKind.OtherMainTab(frame)
            }
        }
        val chat = WeChatChatBackfillVerifier.detectPrivateChatFromOcr(blocks)
        if (chat.isGroup) {
            return PrimaryScreenKind.GroupChat(chat.chatTitle.trim(), frame)
        }
        val hintClean = expectedTitleHint?.trim().orEmpty()
        val topActionBarCandidates = blocks
            .filter { b ->
                if (b.boundsNorm.size != 4) return@filter false
                val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
                val cx = (b.boundsNorm[0] + b.boundsNorm[2]) / 2
                val t = b.text.trim()
                cy in 30..114 && cx in 200..800 && t.isNotEmpty() &&
                    !WeChatChatBackfillVerifier.isTopLeftBackUnreadBadge(t, cx) &&
                    !GROUP_SUFFIX_RE.matches(t)
            }
            .sortedBy { kotlin.math.abs(((it.boundsNorm[0] + it.boundsNorm[2]) / 2) - 500) }
        val permanentMatchedHeader = topActionBarCandidates.filter { it.reliableLabel() }.firstNotNullOfOrNull { b ->
            candidateTextsForRow(b).firstOrNull { cand ->
                val perm = WeChatIsolationController.engine.findUniquePermanentContactByDisplayTitle(cand)
                perm != null && (hintClean.isEmpty() || WeChatInAppAccountDetector.titlesMatch(cand, hintClean))
            }
        }
        if (chat.isPrivateChat && !chat.isGroup && chat.chatTitle.isNotBlank()) {
            if (permanentMatchedHeader != null &&
                !WeChatInAppAccountDetector.titlesMatch(chat.chatTitle, permanentMatchedHeader)
            ) return PrimaryScreenKind.SubPage(frame)
            return PrimaryScreenKind.PrivateChat(chat.chatTitle.trim(), frame)
        }
        if (chat.errorCode == "OCR_LOW_CONFIDENCE" && !permanentMatchedHeader.isNullOrBlank()) {
            return PrimaryScreenKind.PrivateChat(permanentMatchedHeader, frame)
        }
        return PrimaryScreenKind.SubPage(frame)
    }

    internal fun matchesLatestIncoming(frame: WindowOcrFrame, name: String, digest: String?): Boolean {
        val chat = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(frame.blocks, name)
        val last = chat.items.lastOrNull() ?: return false
        return frame.osWindowUserMatchPrimary != false && !isSearchLayout(frame.blocks, frame.activity) &&
            !WeChatChatBackfillVerifier.hasNotAtBottomOcrEvidence(frame.blocks) &&
            chat.ok && !chat.isGroupDetected && chat.observedHeaderTitle == name &&
            last.side == WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND &&
            last.hasBubbleContainerProof && last.hasCorroboratedConfidence && last.msgType == "text" &&
            VerifiedOperatorCommand.digest(last.text.trim()) == digest
    }

    internal fun preparationProof(
        profile: WeChatManagedProfileState, req: PreparePrivateChatRequest, verificationId: String,
    ): String? {
        if (!profile.active || profile.needsUnreadReconcile || profile.cloneSlot != "primary" ||
            profile.subscriptionId != req.subscriptionId || profile.bindingVersion != req.bindingVersion ||
            profile.wechatId != req.verifiedWechatId || req.role != ContactVerificationRole.CUSTOMER ||
            verificationId.isBlank() || req.stableContactId.isBlank()) return null
        val seed = profile.permanentVerifiedContacts.singleOrNull {
            it.displayName == req.displayName || it.stableContactId == req.stableContactId
        } ?: return null
        if (seed.contactVerificationId != verificationId || seed.stableContactId != req.stableContactId ||
            seed.displayName != req.displayName || seed.liveRole != "customer") return null
        return profile.knownContactTailDigests[seed.stableContactId]
    }

    // Only after uniqueSearchResult verified the stable ID and display name.
    // Require two matching headers, a corroborated settled read and the exact server LIVE proof.
    internal fun confirmedSearchArrival(
        first: WindowOcrFrame, second: WindowOcrFrame, name: String, proof: String?,
    ): Boolean {
        if (proof.isNullOrBlank() || first.windowId <= 0 || first.windowId != second.windowId ||
            name.isBlank() || GROUP_SUFFIX_RE.matches(name)) return false
        var anchor: IntArray? = null
        return listOf(first, second).withIndex().all { (index, frame) ->
            if (frame.osWindowUserMatchPrimary == false || isSearchLayout(frame.blocks, frame.activity)) return@all false
            val header = frame.blocks.singleOrNull { b ->
                b.boundsNorm.size == 4 && b.centerY() in 48..104 &&
                    (b.boundsNorm[0] + b.boundsNorm[2]) / 2 in 370..630 && b.text.isNotBlank()
            } ?: return@all false
            if (header.text.trim() != name || header.hasBubbleContainerProof || header.provenBubbleSide != 0 ||
                header.confidence !in 0.50f..1.0f || candidateTextsForRow(header).size != 1 ||
                (index == 1 && !WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(header))
            ) return@all false
            val chat = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(frame.blocks, name)
            val last = chat.items.lastOrNull() ?: return@all false
            if (!chat.ok || chat.isGroupDetected || chat.observedHeaderTitle != name ||
                last.side != WeChatChatBackfillVerifier.ChatBubbleSide.LEFT_INBOUND ||
                !last.hasBubbleContainerProof || last.bounds.size != 4) return@all false
            if (index == 0) {
                anchor = last.bounds
                true
            } else {
                val prior = anchor ?: return@all false
                last.bounds.indices.all { kotlin.math.abs(last.bounds[it] - prior[it]) <= 8 } &&
                    PatrolRecovery.confirmedLiveText(chat, frame.blocks, last.text.trim(), proof)
            }
        }
    }

    // Navigation only. The patrol still verifies the current binding and reads the
    // visible bubbles independently before acknowledging any unread checkpoint.
    internal fun reconcileArrival(frame: WindowOcrFrame, name: String, digest: String?): Boolean =
        !digest.isNullOrBlank() && frame.windowId > 0 && confirmedArrivalTitle(frame, name) &&
            (classifyScreen(frame, name) as? PrimaryScreenKind.PrivateChat)?.chatTitle == name &&
            matchesLatestIncoming(frame, name, digest)

    internal fun reconcileHomeLabel(block: OcrLineBlock, name: String): Boolean =
        name.isNotBlank() && block.boundsNorm.size == 4 && !block.hasBubbleContainerProof &&
            block.provenBubbleSide == 0 && block.text.trim() == name &&
            candidateTextsForRow(block).size == 1 && !GROUP_SUFFIX_RE.matches(name) &&
            WeChatChatBackfillVerifier.hasCorroboratedTextConfidence(block)

    suspend fun ensureInTargetPrivateChat(
        svc: AgentAccessibilityService,
        targetDisplayName: String,
        targetStableContactId: String,
        expectedLiveDigest: String? = null,
        inPlace: InPlaceReply? = null,
        readCurrentChat: Boolean = false,
        notificationPost: Long? = null,
        openedFromNotification: Boolean = false,
        reconcileRead: Boolean = false,
        reconcileInboundDigest: String? = null,
        checkStop: suspend () -> String? = { null },
    ): NavigationOutcome {
        val cleanName = targetDisplayName.trim()
        val cleanStableId = targetStableContactId.trim()
        if (cleanName.isEmpty()) return NavigationOutcome(false, errorCode = "MISSING_DISPLAY_NAME")
        if (!canUseSilentWindowOcr(svc)) return NavigationOutcome(false, errorCode = "WINDOW_OCR_UNSUPPORTED")

        val engine = WeChatIsolationController.engine
        checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
        if (svc.inspectImeVisibleForReconcile()) {
            if (inPlace != null || openedFromNotification)
                return NavigationOutcome(false, errorCode = "WINDOW_CONTEXT_CHANGED")
            svc.performGlobalNamedAction("back")
            delay(650L)
        }
        checkStop()?.let { return NavigationOutcome(false, errorCode = it) }

        // Re-read the actual foreground window. If it changed, the same bitmap
        // goes through normal OCR without an extra screenshot or tap.
        val readForPatrol = readCurrentChat || notificationPost != null
        val reconcileProof = reconcileInboundDigest?.takeIf {
            reconcileRead && cleanStableId.isNotBlank() && !readForPatrol && inPlace == null &&
                !openedFromNotification && engine.findUniquePermanentContactByDisplayTitle(cleanName)?.let { contact ->
                    contact.stableContactId == cleanStableId && contact.role == ContactVerificationRole.CUSTOMER &&
                        contact.displayTitle == cleanName
                } == true
        }
        val compareTitle = readForPatrol || reconcileProof != null
        suspend fun readForNavigation(compare: InPlaceReply? = null) = captureSilentPrimaryWindowOcr(
            svc, contrastConflictRecheck = compareTitle || compare != null, recordReplyScreen = readForPatrol,
            ocrTimeoutMs = if (compareTitle || compare != null) PatrolRecovery.PATROL_OCR_MS else 5_500L,
            compareArrival = compare,
        )
        val first = readForNavigation(inPlace)
        checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
        if (first != null) {
            if (findSolePrimaryWeChatMeta(svc)?.first?.windowId != first.windowId)
                return NavigationOutcome(false, errorCode = "WINDOW_CONTEXT_CHANGED")
            if (inPlace != null && inPlace.unchanged(first.replyScreenDigest)) {
                AgentRuntime.log("AUTO_DUTY", "patrol_reply_in_place")
                return NavigationOutcome(true, windowId = first.windowId)
            }
            val kind = classifyScreen(first, expectedTitleHint = cleanName)
            if (kind is PrimaryScreenKind.PrivateChat && kind.chatTitle == cleanName &&
                (trustedTitle(first, kind.chatTitle, cleanName) ||
                    ((readForPatrol || inPlace != null) && confirmedArrivalTitle(first, cleanName)) ||
                    reconcileArrival(first, cleanName, reconcileProof))
            ) {
                if (inPlace != null && !matchesLatestIncoming(first, cleanName, expectedLiveDigest))
                    return NavigationOutcome(false, errorCode = "WINDOW_CONTEXT_CHANGED")
                return NavigationOutcome(true, windowId = first.windowId, frame = first, readCurrentChat = readCurrentChat)
            }
        }
        if (inPlace != null || openedFromNotification) {
            // A changed or unreadable window is not permission to press Back or reopen a conversation.
            return NavigationOutcome(false, errorCode = "WINDOW_CONTEXT_CHANGED")
        }

        // 1. If a fresh primary StatusBarNotification PendingIntent exists for this contact, fire it!
        if (WeChatNotificationListenerService.tryOpenRecentPrimaryChatIntent(cleanName, expectedPost = notificationPost)) {
            findSolePrimaryWeChatMeta(svc)?.first?.windowId?.let { engine.authorizePrepareWindowTransition(it) }
            delay(750L)
            checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
            readForNavigation()?.let { afterIntentFrame ->
                val kind = classifyScreen(afterIntentFrame)
                if (kind is PrimaryScreenKind.PrivateChat &&
                    kind.chatTitle == cleanName && (trustedTitle(afterIntentFrame, kind.chatTitle, cleanName) ||
                        (readForPatrol && confirmedArrivalTitle(afterIntentFrame, cleanName)))
                ) {
                    return NavigationOutcome(true, windowId = afterIntentFrame.windowId, frame = afterIntentFrame)
                }
            }
        }

        // 2. Navigate back to WeChat Home List (up to 4 bounded steps).
        var homeFrame: WindowOcrFrame? = null
        for (step in 0 until 4) {
            checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
            val frame = captureSilentPrimaryWindowOcr(svc, contrastConflictRecheck = reconcileRead)
            if (frame == null) {
                delay(450L)
                continue
            }
            when (classifyScreen(frame)) {
                is PrimaryScreenKind.HomeList -> {
                    homeFrame = frame
                    break
                }
                is PrimaryScreenKind.OtherMainTab -> {
                    engine.authorizePrepareWindowTransition(frame.windowId)
                    svc.dispatchNormTap(125, 952, durationMs = 70L)
                    delay(650L)
                }
                else -> {
                    engine.authorizePrepareWindowTransition(frame.windowId)
                    svc.performGlobalNamedAction("back")
                    delay(700L)
                }
            }
        }
        if (homeFrame == null) {
            captureSilentPrimaryWindowOcr(svc, contrastConflictRecheck = false)?.let { f ->
                if (classifyScreen(f) is PrimaryScreenKind.HomeList) {
                    homeFrame = f
                }
            }
        }
        val activeHome = homeFrame ?: return NavigationOutcome(false, errorCode = "HOME_LIST_NOT_REACHED")

        // 3. Direct unique row match on Home List (fast 1-tap entry when no duplicate displayName exists on screen & in vault).
        val duplicatePermanentName = engine.countPermanentContactsByDisplayTitle(cleanName) > 1
        if (!duplicatePermanentName) {
            val matchingRows = activeHome.blocks.filter { b ->
                if (b.boundsNorm.size != 4) return@filter false
                val cx = (b.boundsNorm[0] + b.boundsNorm[2]) / 2
                val cy = (b.boundsNorm[1] + b.boundsNorm[3]) / 2
                cy in 125..875 &&
                    b.boundsNorm[0] in 110..520 &&
                    cx in 140..680 &&
                    (if (reconcileRead) cleanName in candidateTextsForRow(b)
                    else b.corroboratedLabel() && !GROUP_SUFFIX_RE.matches(b.text.trim()) && b.text.trim() == cleanName)
            }
            val single = matchingRows.singleOrNull()
            if (reconcileRead) AgentRuntime.log("AUTO_DUTY",
                "patrol_home_target hits=${matchingRows.size} verified=${single != null && reconcileHomeLabel(single, cleanName)}")
            if (single != null && (!reconcileRead || reconcileHomeLabel(single, cleanName))) {
                checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
                if (findSolePrimaryWeChatMeta(svc)?.first?.windowId != activeHome.windowId)
                    return NavigationOutcome(false, errorCode = "WINDOW_CONTEXT_CHANGED")
                val row = single
                val tapX = ((row.boundsNorm[0] + row.boundsNorm[2]) / 2).coerceIn(200, 620)
                val tapY = ((row.boundsNorm[1] + row.boundsNorm[3]) / 2).coerceIn(135, 870)
                engine.authorizePrepareWindowTransition(activeHome.windowId)
                if (svc.dispatchNormTap(tapX, tapY, durationMs = 75L)) {
                    delay(750L)
                    checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
                    val firstOpened = readForNavigation()
                    val settledOpened = firstOpened?.let { cur ->
                        val curKind = classifyScreen(cur, expectedTitleHint = cleanName)
                        val alreadyOk = curKind is PrimaryScreenKind.PrivateChat &&
                            (trustedTitle(cur, curKind.chatTitle, cleanName) ||
                                confirmedArrivalTitle(cur, cleanName) ||
                                reconcileArrival(cur, cleanName, reconcileProof))
                        if (alreadyOk || curKind is PrimaryScreenKind.HomeList || curKind is PrimaryScreenKind.GroupChat ||
                            findSolePrimaryWeChatMeta(svc)?.first?.windowId != cur.windowId
                        ) {
                            cur
                        } else {
                            delay(350L)
                            checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
                            captureSilentPrimaryWindowOcr(
                                svc, contrastConflictRecheck = true, recordReplyScreen = readForPatrol,
                                ocrTimeoutMs = if (compareTitle) PatrolRecovery.PATROL_OCR_MS else 5_500L,
                            ) ?: cur
                        }
                    }
                    settledOpened?.let { opened ->
                        val kind = classifyScreen(opened, expectedTitleHint = cleanName)
                        if (reconcileRead) {
                            checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
                            if (findSolePrimaryWeChatMeta(svc)?.first?.windowId != opened.windowId)
                                return NavigationOutcome(false, errorCode = "WINDOW_CONTEXT_CHANGED")
                        }
                        if (kind is PrimaryScreenKind.PrivateChat &&
                            (trustedTitle(opened, kind.chatTitle, cleanName) ||
                                confirmedArrivalTitle(opened, cleanName) ||
                                reconcileArrival(opened, cleanName, reconcileProof))
                        ) {
                            return NavigationOutcome(true, windowId = opened.windowId, frame = opened)
                        }
                        if (reconcileRead && kind !is PrimaryScreenKind.HomeList) {
                            val chat = WeChatChatBackfillVerifier.parseVisiblePrivateChatFromOcr(opened.blocks, cleanName)
                            AgentRuntime.log("AUTO_DUTY", "patrol_arrival parsed=${chat.ok} " +
                                "matches=${chat.observedHeaderTitle == cleanName} proof=${reconcileProof != null} " +
                                "corroborated=${confirmedArrivalTitle(opened, cleanName)} " +
                                "tail=${matchesLatestIncoming(opened, cleanName, reconcileProof)} " +
                                "verified=${kind is PrimaryScreenKind.PrivateChat}")
                            if (findSolePrimaryWeChatMeta(svc)?.first?.windowId == opened.windowId &&
                                !svc.inspectImeVisibleForReconcile()
                            ) {
                                engine.authorizePrepareWindowTransition(opened.windowId)
                                svc.performGlobalNamedAction("back")
                                delay(650L)
                            }
                            return NavigationOutcome(false, errorCode = "CHAT_ARRIVAL_UNVERIFIED")
                        }
                    }
                }
            }
        }

        // 4. Universal search by immutable stable WeChat ID (handles scrolled-off chats & duplicate display names!).
        if (cleanStableId.isEmpty()) {
            return NavigationOutcome(false, errorCode = "TARGET_ROW_NOT_VISIBLE")
        }
        val preSearchFrame = captureSilentPrimaryWindowOcr(svc, contrastConflictRecheck = false)
            ?: return NavigationOutcome(false, errorCode = "HOME_LIST_NOT_REACHED")
        if (classifyScreen(preSearchFrame) !is PrimaryScreenKind.HomeList) {
            return NavigationOutcome(false, errorCode = "HOME_LIST_NOT_REACHED")
        }
        val searchEntryXCandidates = intArrayOf(828, 840, 862)
        var searchWindow: Int? = null
        for ((attemptIdx, sx) in searchEntryXCandidates.withIndex()) {
            if (attemptIdx > 0) {
                val recheck = captureSilentPrimaryWindowOcr(svc, contrastConflictRecheck = false)
                if (recheck == null) break
                if (classifyScreen(recheck) is PrimaryScreenKind.SearchPage) {
                    searchWindow = recheck.windowId
                    break
                }
                if (recheck.windowId != preSearchFrame.windowId || classifyScreen(recheck) !is PrimaryScreenKind.HomeList) break
            }
            checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
            val curWin = findSolePrimaryWeChatMeta(svc)?.first?.windowId ?: break
            if (curWin != preSearchFrame.windowId) break
            engine.authorizePrepareWindowTransition(curWin)
            svc.dispatchNormTap(sx, 78, durationMs = 75L)
            delay(850L)
            val sf = captureSilentPrimaryWindowOcr(svc, contrastConflictRecheck = false)
            if (sf != null && classifyScreen(sf) is PrimaryScreenKind.SearchPage) {
                searchWindow = sf.windowId
                break
            }
        }
        if (searchWindow == null || searchWindow <= 0) {
            return NavigationOutcome(false, errorCode = "SEARCH_OPEN_FAILED")
        }
        checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
        fun stillSearching() = !AgentRuntime.devicePaused.value &&
            findSolePrimaryWeChatMeta(svc)?.first?.windowId == searchWindow
        var committed = svc.commitTextToFocusedInput(cleanStableId, clearExisting = true, stillOwned = ::stillSearching)
        if (!committed.optBoolean("verifiedBySurrounding", false) &&
            committed.optBoolean("genChanged", false) &&
            stillSearching()
        ) {
            delay(350L)
            checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
            if (stillSearching()) {
                committed = svc.commitTextToFocusedInput(cleanStableId, clearExisting = true, stillOwned = ::stillSearching)
            }
        }
        if (!committed.optBoolean("verifiedBySurrounding", false)) {
            if (stillSearching()) {
                svc.performGlobalNamedAction("back")
            }
            return NavigationOutcome(false, errorCode = "SEARCH_INPUT_COMMIT_FAILED")
        }
        delay(900L)
        checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
        if (!stillSearching()) return NavigationOutcome(false, errorCode = "WINDOW_CONTEXT_CHANGED")
        if (svc.inspectImeVisibleForReconcile()) {
            svc.performGlobalNamedAction("back")
            delay(550L)
        }
        var searchFrame = captureSilentPrimaryWindowOcr(svc, contrastConflictRecheck = false)
            ?: return NavigationOutcome(false, errorCode = "SEARCH_OCR_EMPTY")
        if (!stillSearching() || searchFrame.windowId != searchWindow) {
            return NavigationOutcome(false, errorCode = "WINDOW_CONTEXT_CHANGED")
        }
        var targetResult = uniqueSearchResult(searchFrame.blocks, cleanName, cleanStableId, searchFrame.activity)
        val inSearchUi = isFts(searchFrame.activity) || isSearchLayout(searchFrame.blocks, searchFrame.activity)
        if (targetResult == null && inSearchUi) {
            // Results can settle after the IME closes. Never mix evidence across frames.
            delay(450L)
            checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
            if (!stillSearching() || svc.inspectImeVisibleForReconcile())
                return NavigationOutcome(false, errorCode = "WINDOW_CONTEXT_CHANGED")
            searchFrame = captureSilentPrimaryWindowOcr(svc, contrastConflictRecheck = true)
                ?: return NavigationOutcome(false, errorCode = "SEARCH_OCR_EMPTY")
            if (!stillSearching() || searchFrame.windowId != searchWindow ||
                (!isFts(searchFrame.activity) && !isSearchLayout(searchFrame.blocks, searchFrame.activity))
            ) {
                return NavigationOutcome(false, errorCode = "WINDOW_CONTEXT_CHANGED")
            }
            targetResult = uniqueSearchResult(searchFrame.blocks, cleanName, cleanStableId, searchFrame.activity)
            val diag = if (targetResult == null) " " + uniqueSearchResultDiag(searchFrame.blocks, cleanName, cleanStableId, searchFrame.activity) else ""
            AgentRuntime.log("AUTO_DUTY", "patrol_search_settled ok=${targetResult != null}$diag")
        }
        if (targetResult == null) {
            checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
            if (stillSearching() && (isFts(searchFrame.activity) || isSearchLayout(searchFrame.blocks, searchFrame.activity))) {
                engine.authorizePrepareWindowTransition(searchFrame.windowId)
                svc.performGlobalNamedAction("back")
            }
            return NavigationOutcome(false, errorCode = "SEARCH_CONTACT_NOT_FOUND")
        }
        val rx = ((targetResult.boundsNorm[0] + targetResult.boundsNorm[2]) / 2).coerceIn(200, 620)
        val ry = ((targetResult.boundsNorm[1] + targetResult.boundsNorm[3]) / 2).coerceIn(170, 775)
        checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
        if (!stillSearching()) return NavigationOutcome(false, errorCode = "WINDOW_CONTEXT_CHANGED")
        engine.authorizePrepareWindowTransition(searchFrame.windowId)
        if (!svc.dispatchNormTap(rx, ry, durationMs = 75L)) return NavigationOutcome(false, errorCode = "SEARCH_TAP_FAILED")
        delay(800L)
        checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
        val finalFrame = captureSilentPrimaryWindowOcr(svc, contrastConflictRecheck = false)
        if (finalFrame == null) {
            svc.performGlobalNamedAction("back")
            return NavigationOutcome(false, errorCode = "POST_SEARCH_OCR_EMPTY")
        }
        val finalKind = classifyScreen(finalFrame, expectedTitleHint = cleanName)
        return if (finalKind is PrimaryScreenKind.PrivateChat &&
            (trustedTitle(finalFrame, finalKind.chatTitle, cleanName) ||
                confirmedArrivalTitle(finalFrame, cleanName))
        ) {
            NavigationOutcome(true, windowId = finalFrame.windowId, frame = finalFrame)
        } else {
            // A media thumbnail can still be laying out on the first fast capture.
            // Give the normal contrast pass one chance in the same primary window.
            checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
            if (finalKind !is PrimaryScreenKind.GroupChat && finalFrame.windowId != searchWindow &&
                findSolePrimaryWeChatMeta(svc)?.first?.windowId == finalFrame.windowId
            ) {
                val settled = captureSilentPrimaryWindowOcr(svc,
                    ocrTimeoutMs = if (expectedLiveDigest != null) 12_000L else 5_500L)
                if (settled == null) AgentRuntime.log("AUTO_DUTY", "patrol_arrival err=RECHECK_UNAVAILABLE")
                checkStop()?.let { return NavigationOutcome(false, errorCode = it) }
                if (settled != null && settled.windowId == finalFrame.windowId &&
                    findSolePrimaryWeChatMeta(svc)?.first?.windowId == settled.windowId
                ) {
                    val kind = classifyScreen(settled, expectedTitleHint = cleanName)
                    val strict = kind is PrimaryScreenKind.PrivateChat &&
                        (trustedTitle(settled, kind.chatTitle, cleanName) ||
                            confirmedArrivalTitle(settled, cleanName))
                    val live = !strict && kind !is PrimaryScreenKind.GroupChat &&
                        confirmedSearchArrival(finalFrame, settled, cleanName, expectedLiveDigest)
                    if (!strict && expectedLiveDigest != null) {
                        AgentRuntime.log("AUTO_DUTY", "patrol_arrival private=${kind is PrimaryScreenKind.PrivateChat} live=$live")
                    }
                    if (strict || live) {
                        return NavigationOutcome(true, windowId = settled.windowId, frame = settled)
                    }
                }
            }
            if (findSolePrimaryWeChatMeta(svc)?.first?.windowId == finalFrame.windowId) {
                engine.authorizePrepareWindowTransition(finalFrame.windowId)
                svc.performGlobalNamedAction("back")
            }
            NavigationOutcome(false, errorCode = "POST_SEARCH_CHAT_MISMATCH")
        }
    }

    /**
     * Automatically navigates to primary WeChat's `我` tab via silent window OCR, verifies `expectedWechatId`,
     * and taps back to `微信` Home List without any human interaction or system popup.
     */
    suspend fun autoVerifyPrimaryMeTab(
        svc: AgentAccessibilityService,
        expectedWechatId: String,
    ): Pair<Boolean, String> {
        val cleanExpected = expectedWechatId.trim()
        if (cleanExpected.isEmpty() || !canUseSilentWindowOcr(svc)) return false to "PRECONDITION_UNMET"
        val firstFrame = captureSilentPrimaryWindowOcr(
            svc = svc,
            recheckMeId = true,
            requirePrimaryVerified = false,
        ) ?: return false to "OCR_UNAVAILABLE"

        // Already on Me tab?
        val directMe = WeChatChatBackfillVerifier.verifyMeTabFromOcr(firstFrame.blocks, cleanExpected)
        if (directMe.ok) {
            val dec = WeChatIsolationController.engine.verifyPrimaryFromLocalOcr(
                observedWechatId = directMe.observedWechatId,
                windowId = firstFrame.windowId,
            )
            WeChatIsolationController.updateRuntimeVerification(dec)
            if (dec.allowed) {
                svc.dispatchNormTap(125, 952, durationMs = 70L)
                return true to directMe.observedWechatId
            }
        }

        // Only auto-tap bottom-right `我` tab when sitting safely on main tab bar (HomeList or OtherMainTab)
        val kind = classifyScreen(firstFrame)
        if (kind !is PrimaryScreenKind.HomeList && kind !is PrimaryScreenKind.OtherMainTab) {
            return false to "NOT_ON_MAIN_TABS"
        }
        svc.dispatchNormTap(875, 952, durationMs = 70L)
        delay(750L)
        val meFrame = captureSilentPrimaryWindowOcr(
            svc = svc,
            recheckMeId = true,
            requirePrimaryVerified = false,
            ocrTimeoutMs = 6_500L,
        ) ?: return false to "ME_TAB_OCR_EMPTY"
        val meRes = WeChatChatBackfillVerifier.verifyMeTabFromOcr(meFrame.blocks, cleanExpected)
        if (!meRes.ok) {
            return false to meRes.errorCode
        }
        val dec = WeChatIsolationController.engine.verifyPrimaryFromLocalOcr(
            observedWechatId = meRes.observedWechatId,
            windowId = meFrame.windowId,
        )
        WeChatIsolationController.updateRuntimeVerification(dec)
        // Tap `微信` tab to return cleanly to Home List
        svc.dispatchNormTap(125, 952, durationMs = 70L)
        delay(350L)
        return dec.allowed to (if (dec.allowed) meRes.observedWechatId else dec.errorCode)
    }

    /**
     * When a contact verification flow is at `need_contact_profile` inside a private chat,
     * automatically opens `⋯ -> 头像 (ContactInfoUI)`, silently OCRs `微信号`, completes verification,
     * and presses Back twice to return to the private chat!
     */
    suspend fun autoCompleteProfileStepFromPrivateChat(
        svc: AgentAccessibilityService,
        chatFrame: WindowOcrFrame,
        expectedFlowId: String,
        expectedEpoch: Long,
    ): ContactVerificationResult? {
        if (!canUseSilentWindowOcr(svc)) return null
        val engine = WeChatIsolationController.engine
        if (svc.inspectImeVisibleForReconcile()) {
            svc.performGlobalNamedAction("back")
            delay(650L)
        }
        var enteredSubPages = 0
        return try {
            WeChatIsolationController.setPrepareFlowActive(true)
            engine.authorizePrepareWindowTransition(chatFrame.windowId)
            if (!svc.dispatchNormTap(929, 78, durationMs = 80L)) return null
            enteredSubPages = 1
            delay(900L)
            val infoMeta = findSolePrimaryWeChatMeta(svc)?.first ?: return null
            engine.authorizePrepareWindowTransition(infoMeta.windowId)
            if (!svc.dispatchNormTap(109, 167, durationMs = 80L)) return null
            enteredSubPages = 2
            delay(1000L)
            val profileFrame = captureSilentPrimaryWindowOcr(
                svc = svc,
                recheckMeId = true,
                requirePrimaryVerified = true,
                ocrTimeoutMs = 6_500L,
            ) ?: return null
            val windowInput = WindowObservationInput(
                pkg = WECHAT_PKG,
                windowTitle = profileFrame.windowTitle,
                windowId = profileFrame.windowId,
                nodeCount = 0,
                nodes = emptyList(),
                visibleWindows = profileFrame.visibleWindows,
                sampleGuardNowInsideLock = true,
            )
            WeChatIsolationController.onOcrContactVerificationStep(
                ocrBlocks = profileFrame.blocks,
                windowInput = windowInput,
                explicitOneTimeUserConsent = true,
                expectedFlowId = expectedFlowId,
                expectedVerificationEpoch = expectedEpoch,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } finally {
            repeat(enteredSubPages) {
                findSolePrimaryWeChatMeta(svc)?.first?.windowId?.let { engine.authorizePrepareWindowTransition(it) }
                runCatching { svc.performGlobalNamedAction("back") }
                delay(650L)
            }
            WeChatIsolationController.setPrepareFlowActive(false)
            engine.revokePrepareWindowTransition()
        }
    }
}
