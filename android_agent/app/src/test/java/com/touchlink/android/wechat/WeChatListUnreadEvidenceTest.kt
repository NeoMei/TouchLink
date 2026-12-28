package com.touchlink.android.wechat

import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.UiTreeExtractDiagStats
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.agent.UnreadReconcileRuntimeSync
import com.touchlink.android.exec.CollectedObservation
import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadEvidenceEnvironmentSnapshot
import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceDebugRecord
import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceOutcome
import com.touchlink.android.wechat.WeChatListUnreadEvidenceAnalyzer.UnreadListEvidenceReason
import com.touchlink.android.wechat.WeChatListUnreadEvidenceCoordinator.CapturedWindowBands
import com.touchlink.android.wechat.WeChatListUnreadEvidenceCoordinator.UserTapToken
import com.touchlink.android.wechat.WeChatListUnreadEvidenceCoordinator.WindowCaptureOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

class WeChatListUnreadEvidenceTest {

    private val widthPx = 1080
    private val heightPx = 2400

    private val defaultTabBounds = listOf(
        intArrayOf(90, 950, 180, 982),   // 微信 cx=135
        intArrayOf(325, 950, 445, 982),  // 通讯录 cx=385
        intArrayOf(590, 950, 680, 982),  // 发现 cx=635
        intArrayOf(855, 950, 915, 982),  // 我 cx=885
    )

    private fun defaultBottomTabBlocks(conf: Float = 0.96f): List<OcrLineBlock> = listOf(
        OcrLineBlock("微信", defaultTabBounds[0], confidence = conf),
        OcrLineBlock("通讯录", defaultTabBounds[1], confidence = conf),
        OcrLineBlock("发现", defaultTabBounds[2], confidence = conf),
        OcrLineBlock("我", defaultTabBounds[3], confidence = conf),
    )

    private fun argb(a: Int, r: Int, g: Int, b: Int): Int =
        ((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun buildSyntheticBottomPixelReader(
        selectedTabIndex: Int = 0, // 0=微信, 1=通讯录, 2=发现, 3=我, -1=none, 99=multi
        includeBadgePill: Boolean = true,
        includeWhiteNumeralInBadge: Boolean = true,
        giantRedOverlay: Boolean = false,
    ): (Int, Int) -> Int {
        val green = argb(255, 7, 193, 96)
        val red = argb(255, 250, 81, 81)
        val white = argb(255, 255, 255, 255)
        val bg = argb(255, 247, 247, 247)
        val tabCxsNorm = listOf(135, 385, 635, 885)
        return { px, py ->
            val nx = (px * 1000) / widthPx
            val ny = (py * 1000) / heightPx
            when {
                giantRedOverlay && ny in 880..990 && nx in 50..950 -> red
                includeBadgePill && nx in 165..210 && ny in 895..922 -> {
                    if (includeWhiteNumeralInBadge && nx in 182..192 && ny in 903..915) white else red
                }
                selectedTabIndex == 99 && (nx in 105..165 || nx in 355..415) && ny in 900..940 -> green
                selectedTabIndex in 0..3 && nx in (tabCxsNorm[selectedTabIndex] - 35)..(tabCxsNorm[selectedTabIndex] + 35) &&
                    ny in 900..940 -> green
                else -> bg
            }
        }
    }

    private fun baseEnv(
        epoch: UnreadReconcileBindingEpoch = UnreadReconcileBindingEpoch(
            subscriptionId = "sub_case_A",
            deviceId = "dev_1",
            bindingVersion = 3,
            primaryWechatId = "WxId_CaseSensitive_01",
            bindingIdentityEpoch = 2L,
            wsSessionEpoch = 5L,
            loginEpoch = 4L,
        ),
        nowMs: Long = 100_000L,
    ): UnreadEvidenceEnvironmentSnapshot = UnreadEvidenceEnvironmentSnapshot(
        a11yEnabled = true,
        diagState = UnreadReconcileDiagState(
            kind = UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT,
            bindingEpoch = epoch,
            anchorPkg = WECHAT_PACKAGE,
            anchorWindowId = 23,
            anchorActivity = "com.tencent.mm.ui.LauncherUI",
            recordedAtMs = nowMs - 5_000L,
            expiresAtMs = nowMs + 55_000L,
        ),
        currentBindingEpoch = epoch,
        screenUnlocked = true,
        wsSessionActive = true,
        personalJwtExpired = false,
        activeTaskRunning = false,
        hasActiveOcrConsent = false,
        hasActiveMediaProjection = false,
        hasActiveContinuity = false,
        hasActiveInputting = false,
        imeVisible = false,
        expectedBoundWechatId = "WxId_CaseSensitive_01",
        verifiedPrimaryWechatId = "WxId_CaseSensitive_01",
        freshPrimaryProof = true,
        guardAllowed = true,
        guardSource = WeChatWindowSource.PRIMARY_VERIFIED,
        guardInAppVerified = true,
        guardObservedWechatId = "WxId_CaseSensitive_01",
        inAppAccountSwitched = false,
        cloneOrChooserActive = false,
        visibleWindows = listOf(
            VisibleWindowMeta(
                pkg = WECHAT_PACKAGE,
                windowTitle = "微信",
                windowId = 23,
                isFocused = true,
                isActive = true,
                osWindowUserMatchPrimary = true,
                rootReadable = true,
            )
        ),
        hasUnexpectedNonWeChatOverlay = false,
        observedActivity = "com.tencent.mm.ui.LauncherUI",
    )

    @Test
    fun testAnalyzerAcceptsStrictTopAndBottomMatchAndNeverInspectsListOrLogsPii() {
        for (topText in listOf("微信(3)", "微信（12）", "微信(99+)")) {
            val expectedBadgeTok = when {
                topText.contains("3") -> "3"
                topText.contains("12") -> "12"
                else -> "99+"
            }
            val topBlocks = listOf(
                OcrLineBlock(topText, intArrayOf(42, 65, 220, 108), confidence = 0.95f),
                // Decoy chat-list text outside top band MUST be ignored & never logged
                OcrLineBlock("张三 13800138000 微信号:wxid_secret_peer", intArrayOf(120, 420, 760, 470), confidence = 0.99f),
            )
            val bottomBlocks = defaultBottomTabBlocks() + listOf(
                OcrLineBlock(expectedBadgeTok, intArrayOf(165, 895, 210, 922), confidence = 0.94f),
            )
            val res = WeChatListUnreadEvidenceAnalyzer.analyze(
                widthPx = widthPx,
                heightPx = heightPx,
                topOcrBlocks = topBlocks,
                bottomOcrBlocks = bottomBlocks,
                bottomPixelReader = buildSyntheticBottomPixelReader(selectedTabIndex = 0, includeBadgePill = true),
            )
            assertEquals("failed for $topText: ${res.reason}", UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE, res.outcome)
            assertEquals(UnreadListEvidenceReason.NONE, res.reason)
            assertTrue(res.debugRecord.topTitleValid)
            assertTrue(res.debugRecord.topUnreadPositive)
            assertTrue(res.debugRecord.bottomTabsValid)
            assertTrue(res.debugRecord.wechatTabSelected)
            assertTrue(res.debugRecord.bottomBadgeValid)
            assertTrue(res.debugRecord.badgeMatchesTop)
            val log = res.debugRecord.toSafeDebugLogString()
            for (secret in listOf("张三", "13800138000", "wxid_secret_peer", "12", "99+", expectedBadgeTok)) {
                assertFalse("log leaked $secret: $log", log.contains(secret))
            }
        }

        // Split adjacent top blocks ["微信"] + ["(7)"] also works strictly
        val splitTopRes = WeChatListUnreadEvidenceAnalyzer.analyze(
            widthPx = widthPx,
            heightPx = heightPx,
            topOcrBlocks = listOf(
                OcrLineBlock("微信", intArrayOf(42, 65, 130, 108), confidence = 0.95f),
                OcrLineBlock("(7)", intArrayOf(136, 66, 200, 107), confidence = 0.92f),
            ),
            bottomOcrBlocks = defaultBottomTabBlocks() + listOf(
                OcrLineBlock("7", intArrayOf(165, 895, 210, 922), confidence = 0.93f),
            ),
            bottomPixelReader = buildSyntheticBottomPixelReader(),
        )
        assertEquals(UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE, splitTopRes.outcome)
    }

    @Test
    fun testAnalyzerRejectsMissingBadgeContradictionsWrongPageSelectionLayoutAndOcclusion() {
        val top3 = listOf(OcrLineBlock("微信(3)", intArrayOf(42, 65, 220, 108), confidence = 0.95f))
        val bottomWith3 = defaultBottomTabBlocks() + listOf(OcrLineBlock("3", intArrayOf(165, 895, 210, 922), confidence = 0.95f))

        // 1. Plain "微信" or "微信(0)" has NO unread evidence -> UNVERIFIED (never claims zero unread!)
        for (noUnread in listOf("微信", "微信(0)", "微信（0）")) {
            val res = WeChatListUnreadEvidenceAnalyzer.analyze(
                widthPx = widthPx, heightPx = heightPx,
                topOcrBlocks = listOf(OcrLineBlock(noUnread, intArrayOf(42, 65, 220, 108), confidence = 0.95f)),
                bottomOcrBlocks = bottomWith3,
                bottomPixelReader = buildSyntheticBottomPixelReader(),
            )
            assertEquals(UnreadListEvidenceOutcome.UNVERIFIED, res.outcome)
            assertEquals(UnreadListEvidenceReason.NO_TOP_UNREAD_HEADER, res.reason)
        }

        // 2. Count contradiction: top 微信(3) vs bottom badge 5 -> BADGE_COUNT_MISMATCH
        val mismatchRes = WeChatListUnreadEvidenceAnalyzer.analyze(
            widthPx = widthPx, heightPx = heightPx,
            topOcrBlocks = top3,
            bottomOcrBlocks = defaultBottomTabBlocks() + listOf(OcrLineBlock("5", intArrayOf(165, 895, 210, 922), confidence = 0.95f)),
            bottomPixelReader = buildSyntheticBottomPixelReader(),
        )
        assertEquals(UnreadListEvidenceOutcome.UNVERIFIED, mismatchRes.outcome)
        assertEquals(UnreadListEvidenceReason.BADGE_COUNT_MISMATCH, mismatchRes.reason)

        // 3. Missing bottom badge pixels or dot-only (no numeral interior) -> UNVERIFIED
        val missingBadgeRes = WeChatListUnreadEvidenceAnalyzer.analyze(
            widthPx = widthPx, heightPx = heightPx,
            topOcrBlocks = top3,
            bottomOcrBlocks = defaultBottomTabBlocks(),
            bottomPixelReader = buildSyntheticBottomPixelReader(includeBadgePill = false),
        )
        assertEquals(UnreadListEvidenceOutcome.UNVERIFIED, missingBadgeRes.outcome)
        assertEquals(UnreadListEvidenceReason.BOTTOM_BADGE_MISSING, missingBadgeRes.reason)

        val dotOnlyRes = WeChatListUnreadEvidenceAnalyzer.analyze(
            widthPx = widthPx, heightPx = heightPx,
            topOcrBlocks = top3,
            bottomOcrBlocks = defaultBottomTabBlocks(),
            bottomPixelReader = buildSyntheticBottomPixelReader(includeBadgePill = true, includeWhiteNumeralInBadge = false),
        )
        assertEquals(UnreadListEvidenceOutcome.UNVERIFIED, dotOnlyRes.outcome)
        assertEquals(UnreadListEvidenceReason.BADGE_COUNT_MISMATCH, dotOnlyRes.reason)

        // 4. Wrong tab selected ("通讯录" green or none green or multiple green) -> TAB_NOT_SELECTED
        for (sel in listOf(1, 2, 3, -1, 99)) {
            val badSel = WeChatListUnreadEvidenceAnalyzer.analyze(
                widthPx = widthPx, heightPx = heightPx,
                topOcrBlocks = top3,
                bottomOcrBlocks = bottomWith3,
                bottomPixelReader = buildSyntheticBottomPixelReader(selectedTabIndex = sel),
            )
            assertEquals("sel=$sel must reject", UnreadListEvidenceOutcome.UNVERIFIED, badSel.outcome)
            assertEquals(UnreadListEvidenceReason.TAB_NOT_SELECTED, badSel.reason)
        }

        // 5. Missing bottom tab or reversed tab order -> UNVERIFIED
        val missingTabRes = WeChatListUnreadEvidenceAnalyzer.analyze(
            widthPx = widthPx, heightPx = heightPx,
            topOcrBlocks = top3,
            bottomOcrBlocks = defaultBottomTabBlocks().dropLast(1),
            bottomPixelReader = buildSyntheticBottomPixelReader(),
        )
        assertEquals(UnreadListEvidenceOutcome.UNVERIFIED, missingTabRes.outcome)
        assertEquals(UnreadListEvidenceReason.BOTTOM_TABS_INCOMPLETE, missingTabRes.reason)

        val swappedOrderRes = WeChatListUnreadEvidenceAnalyzer.analyze(
            widthPx = widthPx, heightPx = heightPx,
            topOcrBlocks = top3,
            bottomOcrBlocks = listOf(
                OcrLineBlock("通讯录", defaultTabBounds[0], confidence = 0.96f),
                OcrLineBlock("微信", defaultTabBounds[1], confidence = 0.96f),
                OcrLineBlock("发现", defaultTabBounds[2], confidence = 0.96f),
                OcrLineBlock("我", defaultTabBounds[3], confidence = 0.96f),
            ),
            bottomPixelReader = buildSyntheticBottomPixelReader(),
        )
        assertEquals(UnreadListEvidenceOutcome.UNVERIFIED, swappedOrderRes.outcome)
        assertEquals(UnreadListEvidenceReason.BOTTOM_LAYOUT_INVALID, swappedOrderRes.reason)

        // 6. Wrong page / clone / consent text / giant overlay cover -> UNEXPECTED_PAGE_OR_OVERLAY
        val wrongPageRes = WeChatListUnreadEvidenceAnalyzer.analyze(
            widthPx = widthPx, heightPx = heightPx,
            topOcrBlocks = listOf(OcrLineBlock("< 张三", intArrayOf(42, 65, 220, 108), confidence = 0.96f)),
            bottomOcrBlocks = bottomWith3,
            bottomPixelReader = buildSyntheticBottomPixelReader(),
        )
        assertEquals(UnreadListEvidenceOutcome.UNVERIFIED, wrongPageRes.outcome)
        assertEquals(UnreadListEvidenceReason.UNEXPECTED_PAGE_OR_OVERLAY, wrongPageRes.reason)

        val overlayBannerRes = WeChatListUnreadEvidenceAnalyzer.analyze(
            widthPx = widthPx, heightPx = heightPx,
            topOcrBlocks = top3,
            bottomOcrBlocks = bottomWith3,
            bottomPixelReader = buildSyntheticBottomPixelReader(giantRedOverlay = true),
        )
        assertEquals(UnreadListEvidenceOutcome.UNVERIFIED, overlayBannerRes.outcome)
        assertEquals(UnreadListEvidenceReason.UNEXPECTED_PAGE_OR_OVERLAY, overlayBannerRes.reason)

        // 7. Low confidence top header -> UNVERIFIED
        val lowConfRes = WeChatListUnreadEvidenceAnalyzer.analyze(
            widthPx = widthPx, heightPx = heightPx,
            topOcrBlocks = listOf(OcrLineBlock("微信(3)", intArrayOf(42, 65, 220, 108), confidence = 0.45f)),
            bottomOcrBlocks = bottomWith3,
            bottomPixelReader = buildSyntheticBottomPixelReader(),
        )
        assertEquals(UnreadListEvidenceOutcome.UNVERIFIED, lowConfRes.outcome)
        assertEquals(UnreadListEvidenceReason.NO_TOP_UNREAD_HEADER, lowConfRes.reason)
    }

    @Test
    fun testCoordinatorEnforcesUserClickAuthGuardOsCaseSensitivityAndLifecycleInvalidation() {
        runBlocking {
            // 1. Unsolicited trigger without UserTapToken MUST block & never capture
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val env = baseEnv()
                val shots = AtomicInteger(0)
                val debugRecords = mutableListOf<UnreadListEvidenceDebugRecord>()
                val uiStates = mutableListOf<WeChatListUnreadEvidenceCoordinator.UnreadListEvidenceCoordinatorState>()
                val coord = WeChatListUnreadEvidenceCoordinator(
                    scope = scope,
                    clockMs = { 100_000L },
                    isAndroid14OrAbove = { true },
                    hasWindowScreenshotCapability = { true },
                    readEnvironmentSnapshot = { env },
                    captureWindowTopBottom = { _, _ ->
                        shots.incrementAndGet()
                        WindowCaptureOutcome.Failure(UnreadListEvidenceReason.SCREENSHOT_UNAVAILABLE)
                    },
                    recognizeBandsAndAnalyze = { error("must not analyze without tap token") },
                    onUiStateUpdated = { uiStates.add(it) },
                    onDebugRecord = { debugRecords.add(it) },
                )
                assertFalse(coord.triggerFromUserClick(null))
                assertEquals(0, shots.get())
                assertEquals(UnreadListEvidenceOutcome.BLOCKED, debugRecords.last().outcome)
                assertEquals(UnreadListEvidenceReason.USER_TAP_REQUIRED, debugRecords.last().reason)

                // 2. Android < 14 (SDK < 34) MUST stop cleanly without fallback full-screen capture
                val coordOldOs = WeChatListUnreadEvidenceCoordinator(
                    scope = scope,
                    clockMs = { 100_000L },
                    isAndroid14OrAbove = { false },
                    hasWindowScreenshotCapability = { true },
                    readEnvironmentSnapshot = { env },
                    captureWindowTopBottom = { _, _ ->
                        shots.incrementAndGet()
                        WindowCaptureOutcome.Failure(UnreadListEvidenceReason.SCREENSHOT_UNAVAILABLE)
                    },
                    recognizeBandsAndAnalyze = { error("must not analyze below Android 14") },
                    onUiStateUpdated = {},
                    onDebugRecord = { debugRecords.add(it) },
                )
                assertFalse(coordOldOs.triggerFromUserClick(UserTapToken()))
                assertEquals(0, shots.get())
                assertEquals(UnreadListEvidenceReason.UNSUPPORTED_OS_VERSION, debugRecords.last().reason)

                // 3. Missing window screenshot capability -> CAPABILITY_DENIED
                val coordNoCap = WeChatListUnreadEvidenceCoordinator(
                    scope = scope,
                    clockMs = { 100_000L },
                    isAndroid14OrAbove = { true },
                    hasWindowScreenshotCapability = { false },
                    readEnvironmentSnapshot = { env },
                    captureWindowTopBottom = { _, _ ->
                        shots.incrementAndGet()
                        WindowCaptureOutcome.Failure(UnreadListEvidenceReason.SCREENSHOT_UNAVAILABLE)
                    },
                    recognizeBandsAndAnalyze = { error("must not analyze without capability") },
                    onUiStateUpdated = {},
                    onDebugRecord = { debugRecords.add(it) },
                )
                assertFalse(coordNoCap.triggerFromUserClick(UserTapToken()))
                assertEquals(0, shots.get())
                assertEquals(UnreadListEvidenceReason.CAPABILITY_DENIED, debugRecords.last().reason)

                // 4. Case-sensitive account check: lowercase mismatch must reject
                val caseMismatchEnv = env.copy(verifiedPrimaryWechatId = "wxid_casesensitive_01")
                assertEquals(
                    UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED,
                    WeChatListUnreadEvidenceAnalyzer.verifyEnvironmentConsistency(null, caseMismatchEnv, 100_000L),
                )

                // 5. System refusal (CAPTURE_REJECTED / FLAG_SECURE) -> UNVERIFIED, no full-screen fallback
                val tapTok = UserTapToken()
                val captureWinId = AtomicInteger(-1)
                val coordRefused = WeChatListUnreadEvidenceCoordinator(
                    scope = scope,
                    clockMs = { 100_000L },
                    isAndroid14OrAbove = { true },
                    hasWindowScreenshotCapability = { true },
                    readEnvironmentSnapshot = { env },
                    captureWindowTopBottom = { winId, _ ->
                        captureWinId.set(winId)
                        WindowCaptureOutcome.Failure(UnreadListEvidenceReason.CAPTURE_REJECTED)
                    },
                    recognizeBandsAndAnalyze = { error("must not analyze when refused") },
                    onUiStateUpdated = {},
                )
                assertTrue(coordRefused.triggerFromUserClick(tapTok))
                delay(40L)
                assertEquals(23, captureWinId.get())
                assertEquals(UnreadListEvidenceOutcome.UNVERIFIED, coordRefused.snapshotState().outcome)
                assertEquals(UnreadListEvidenceReason.CAPTURE_REJECTED, coordRefused.snapshotState().reason)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun testCoordinatorDoubleTapOverlayExitServiceDestroyAndMidRunStateChangeDiscard() {
        runBlocking {
            val baseTime = 200_000L
            val epoch = UnreadReconcileBindingEpoch(
                subscriptionId = "sub_2",
                deviceId = "dev_2",
                bindingVersion = 7,
                primaryWechatId = "WxId_Primary_Exact",
                bindingIdentityEpoch = 1L,
                wsSessionEpoch = 2L,
                loginEpoch = 3L,
            )
            val validEnv = UnreadEvidenceEnvironmentSnapshot(
                a11yEnabled = true,
                diagState = UnreadReconcileDiagState(
                    kind = UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT,
                    bindingEpoch = epoch,
                    anchorPkg = WECHAT_PACKAGE,
                    anchorWindowId = 55,
                    anchorActivity = "com.tencent.mm.ui.LauncherUI",
                    recordedAtMs = baseTime - 2_000L,
                    expiresAtMs = baseTime + 58_000L,
                ),
                currentBindingEpoch = epoch,
                screenUnlocked = true,
                wsSessionActive = true,
                personalJwtExpired = false,
                activeTaskRunning = false,
                hasActiveOcrConsent = false,
                hasActiveMediaProjection = false,
                hasActiveContinuity = false,
                hasActiveInputting = false,
                imeVisible = false,
                expectedBoundWechatId = "WxId_Primary_Exact",
                verifiedPrimaryWechatId = "WxId_Primary_Exact",
                freshPrimaryProof = true,
                guardAllowed = true,
                guardSource = WeChatWindowSource.PRIMARY_VERIFIED,
                guardInAppVerified = true,
                guardObservedWechatId = "WxId_Primary_Exact",
                inAppAccountSwitched = false,
                cloneOrChooserActive = false,
                visibleWindows = listOf(
                    VisibleWindowMeta(
                        pkg = WECHAT_PACKAGE,
                        windowTitle = "微信",
                        windowId = 55,
                        isFocused = true,
                        isActive = true,
                        osWindowUserMatchPrimary = true,
                        rootReadable = true,
                    )
                ),
                hasUnexpectedNonWeChatOverlay = false,
                observedActivity = "com.tencent.mm.ui.LauncherUI",
            )

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                // 1. Double-tap debounced + resources released on completion + happy path succeeds
                var currentClock = baseTime
                var mutableEnv = validEnv
                val shotCalls = AtomicInteger(0)
                val releasedCount = AtomicInteger(0)
                val shotGate = CompletableDeferred<Unit>()
                val tapToken = UserTapToken()
                val coord = WeChatListUnreadEvidenceCoordinator(
                    scope = scope,
                    clockMs = { currentClock },
                    minTapIntervalMs = 1_500L,
                    isAndroid14OrAbove = { true },
                    hasWindowScreenshotCapability = { true },
                    readEnvironmentSnapshot = { mutableEnv },
                    captureWindowTopBottom = { _, beforeShotCheck ->
                        shotCalls.incrementAndGet()
                        assertTrue(beforeShotCheck())
                        shotGate.await()
                        WindowCaptureOutcome.Success(
                            CapturedWindowBands(
                                widthPx = widthPx,
                                heightPx = heightPx,
                                bottomPixelReader = buildSyntheticBottomPixelReader(),
                                topOcrBlocksProvider = {
                                    listOf(OcrLineBlock("微信(4)", intArrayOf(42, 65, 220, 108), confidence = 0.95f))
                                },
                                bottomOcrBlocksProvider = {
                                    defaultBottomTabBlocks() + listOf(OcrLineBlock("4", intArrayOf(165, 895, 210, 922), confidence = 0.95f))
                                },
                                release = { releasedCount.incrementAndGet() },
                            )
                        )
                    },
                    recognizeBandsAndAnalyze = { bands ->
                        WeChatListUnreadEvidenceAnalyzer.analyze(
                            widthPx = bands.widthPx,
                            heightPx = bands.heightPx,
                            topOcrBlocks = bands.topOcrBlocksProvider(),
                            bottomOcrBlocks = bands.bottomOcrBlocksProvider(),
                            bottomPixelReader = bands.bottomPixelReader,
                        )
                    },
                    onUiStateUpdated = {},
                )

                assertTrue(coord.triggerFromUserClick(tapToken))
                // Immediate second tap while in flight -> ignored!
                assertFalse(coord.triggerFromUserClick(tapToken))
                shotGate.complete(Unit)
                kotlinx.coroutines.withTimeout(1_000L) {
                    while (releasedCount.get() < 1) {
                        delay(10L)
                    }
                }
                // Rapid tap within 1500ms cooldown -> ignored!
                assertFalse(coord.triggerFromUserClick(tapToken))
                assertEquals(1, shotCalls.get())
                assertEquals(1, releasedCount.get())
                assertEquals(UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE, coord.snapshotState().outcome)
                assertEquals(WeChatListUnreadEvidenceAnalyzer.TEXT_RESULT_HAS_UNREAD, coord.snapshotState().statusText)

                // Overlay exit MUST immediately wipe prior result so stale prompt cannot show!
                coord.onOverlayExited()
                assertEquals(UnreadListEvidenceOutcome.NONE, coord.snapshotState().outcome)
                assertEquals("", coord.snapshotState().statusText)
                coord.onOverlayShown()

                // 2. State changes mid-round BEFORE pre-display commit MUST discard & never show HAS_UNREAD_EVIDENCE
                val mutations = listOf(
                    "case_id_changed" to validEnv.copy(guardObservedWechatId = "wxid_primary_exact"),
                    "window_changed" to validEnv.copy(
                        visibleWindows = listOf(validEnv.visibleWindows.single().copy(windowId = 99))
                    ),
                    "focus_lost" to validEnv.copy(
                        visibleWindows = listOf(validEnv.visibleWindows.single().copy(isFocused = false))
                    ),
                    "occluded" to validEnv.copy(hasUnexpectedNonWeChatOverlay = true),
                    "clone_present" to validEnv.copy(cloneOrChooserActive = true),
                    "locked" to validEnv.copy(screenUnlocked = false),
                    "jwt_expired" to validEnv.copy(personalJwtExpired = true),
                    "ws_dropped" to validEnv.copy(wsSessionActive = false),
                    "active_consent" to validEnv.copy(hasActiveOcrConsent = true),
                    "active_sharing" to validEnv.copy(hasActiveMediaProjection = true),
                    "active_ime" to validEnv.copy(imeVisible = true),
                )
                mutations.forEachIndexed { idx, (label, mutatedEnv) ->
                    currentClock += 5_000L
                    mutableEnv = validEnv
                    val gate = CompletableDeferred<Unit>()
                    val rel = AtomicInteger(0)
                    val released = CompletableDeferred<Unit>()
                    val c = WeChatListUnreadEvidenceCoordinator(
                        scope = scope,
                        clockMs = { currentClock },
                        isAndroid14OrAbove = { true },
                        hasWindowScreenshotCapability = { true },
                        readEnvironmentSnapshot = { mutableEnv },
                        captureWindowTopBottom = { _, _ ->
                            gate.await()
                            WindowCaptureOutcome.Success(
                                CapturedWindowBands(
                                    widthPx = widthPx,
                                    heightPx = heightPx,
                                    bottomPixelReader = buildSyntheticBottomPixelReader(),
                                    topOcrBlocksProvider = { emptyList() },
                                    bottomOcrBlocksProvider = { emptyList() },
                                    release = {
                                        rel.incrementAndGet()
                                        released.complete(Unit)
                                    },
                                )
                            )
                        },
                        recognizeBandsAndAnalyze = { bands ->
                            // Mutate environment before pre-display checkpoint!
                            mutableEnv = mutatedEnv
                            WeChatListUnreadEvidenceAnalyzer.analyze(
                                widthPx = bands.widthPx,
                                heightPx = bands.heightPx,
                                topOcrBlocks = listOf(OcrLineBlock("微信(2)", intArrayOf(42, 65, 220, 108), confidence = 0.95f)),
                                bottomOcrBlocks = defaultBottomTabBlocks() + listOf(OcrLineBlock("2", intArrayOf(165, 895, 210, 922), confidence = 0.95f)),
                                bottomPixelReader = bands.bottomPixelReader,
                            )
                        },
                        onUiStateUpdated = {},
                    )
                    assertTrue("$label should start", c.triggerFromUserClick(tapToken))
                    gate.complete(Unit)
                    kotlinx.coroutines.withTimeout(1_000L) { released.await() }
                    assertEquals("$label must release bands", 1, rel.get())
                    assertEquals("$label must discard", UnreadListEvidenceOutcome.UNVERIFIED, c.snapshotState().outcome)
                    assertTrue("$label must flag dropped", c.snapshotState().lastDebugRecord?.droppedByStateChange == true)
                    // Also check service destroyed cancels and clears
                    c.onServiceDestroyed()
                    assertEquals(UnreadListEvidenceOutcome.NONE, c.snapshotState().outcome)
                    assertFalse(c.triggerFromUserClick(tapToken))
                    assertTrue(idx >= 0)
                }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun testAgentRuntimeUnreadReconcileInvalidatesEvidenceOnResetEpochOrWindowMove() {
        AgentRuntime.resetUnreadReconcileDiag()
        AgentRuntime.setPersonalJwtExpired(false)
        AgentRuntime.setWechatManagedProfile(
            WeChatManagedProfileState(
                active = true,
                subscriptionId = "sub_rt_1",
                deviceId = "dev_rt_1",
                bindingVersion = 9,
                wechatId = "WxId_ExactCase",
            )
        )
        val epoch = AgentRuntime.captureUnreadReconcileBindingEpoch()
        val zeroObs = CollectedObservation(
            envelope = JSONObject()
                .put("pkg", WECHAT_PACKAGE)
                .put("activity", "com.tencent.mm.ui.LauncherUI")
                .put("wechat_window_source", "primary_verified")
                .put("isolation_blocked", false)
                .put("nodes", JSONArray()),
            snapshot = null,
            screenshotB64 = null,
            screenshotBlocked = false,
            somApplied = false,
            windowId = 71,
            treeDiagStats = UiTreeExtractDiagStats(
                rootNonNullCount = 1,
                rootZeroChildCount = 1,
                extractedNodeCount = 0,
            ),
        )
        assertTrue(
            AgentRuntime.recordUnreadReconcileObservation(
                purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                includeTree = true,
                hasA11y = true,
                obs = zeroObs,
                nowMs = 500_000L,
                expectedBindingEpoch = epoch,
            )
        )
        assertEquals(UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT, AgentRuntime.unreadReconcileDiag.value.kind)
        AgentRuntime.updateUnreadListEvidenceUiState(
            AgentRuntime.UnreadListEvidenceUiState(
                visible = true,
                outcome = UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE,
                resultText = WeChatListUnreadEvidenceAnalyzer.TEXT_RESULT_HAS_UNREAD,
            )
        )
        assertTrue(AgentRuntime.unreadListEvidenceUi.value.visible)

        // Window change clears BOTH reconcile diag and unreadListEvidenceUi
        AgentRuntime.onLiveWindowOrContentObserved(
            pkg = WECHAT_PACKAGE,
            activity = "com.tencent.mm.ui.chatting.ChattingUI",
            windowId = 71,
            nodeCount = 0,
            isWeChatAllowed = true,
            isOwnApp = false,
            nowMs = 501_000L,
        )
        assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)
        assertFalse(AgentRuntime.unreadListEvidenceUi.value.visible)
        assertEquals("", AgentRuntime.unreadListEvidenceUi.value.resultText)

        // Clean singleton state
        AgentRuntime.setWechatManagedProfile(WeChatManagedProfileState())
        AgentRuntime.resetUnreadReconcileDiag()
    }

    @Test
    fun testBitmapResourceLeaseDefersRecycleUntilAllInFlightRecognizersFinishExactlyOnce() {
        runBlocking {
            // 1. Cancel mid-flight while recognition driver is still reading pixels -> recycle happens ONLY when driver finishes, strictly once!
            run {
                val recycleCount = AtomicInteger(0)
                val closeCount = AtomicInteger(0)
                val driverStarted = CompletableDeferred<Unit>()
                var finishDriver: (() -> Unit)? = null
                val lease = WeChatListUnreadEvidenceCoordinator.BitmapResourceLease {
                    recycleCount.incrementAndGet()
                }
                val job = launch(Dispatchers.Default) {
                    try {
                        WeChatListUnreadEvidenceCoordinator.recognizeWithBitmapLease<List<OcrLineBlock>>(lease) { _, onTerminal ->
                            finishDriver = {
                                onTerminal(Result.success(emptyList())) {
                                    closeCount.incrementAndGet()
                                }
                            }
                            driverStarted.complete(Unit)
                        }
                    } finally {
                        // Even when coordinator/caller releases its owner ref in finally immediately on cancel,
                        // bitmap must stay alive while in-flight driver has not completed yet!
                        lease.release()
                    }
                }
                driverStarted.await()
                job.cancel()
                job.join()
                assertEquals("bitmap must NOT recycle while driver is still reading", 0, recycleCount.get())
                assertEquals(0, closeCount.get())

                // Driver finishes asynchronously later -> close & recycle execute strictly once
                finishDriver!!.invoke()
                // Duplicate callback -> ignored, never double-recycles or double-closes
                finishDriver!!.invoke()
                assertEquals(1, closeCount.get())
                assertEquals(1, recycleCount.get())
            }

            // 2. Concurrent readers (top + bottom strips) + cancel mid-flight -> waits until BOTH drivers finish -> exactly once!
            run {
                val recycleCount = AtomicInteger(0)
                val lease = WeChatListUnreadEvidenceCoordinator.BitmapResourceLease {
                    recycleCount.incrementAndGet()
                }
                val started1 = CompletableDeferred<Unit>()
                val started2 = CompletableDeferred<Unit>()
                var finish1: (() -> Unit)? = null
                var finish2: (() -> Unit)? = null
                val parent = launch(Dispatchers.Default) {
                    try {
                        val j1 = launch {
                            WeChatListUnreadEvidenceCoordinator.recognizeWithBitmapLease<Int>(lease) { _, onTerminal ->
                                finish1 = { onTerminal(Result.success(1)) {} }
                                started1.complete(Unit)
                            }
                        }
                        val j2 = launch {
                            WeChatListUnreadEvidenceCoordinator.recognizeWithBitmapLease<Int>(lease) { _, onTerminal ->
                                finish2 = { onTerminal(Result.success(2)) {} }
                                started2.complete(Unit)
                            }
                        }
                        j1.join()
                        j2.join()
                    } finally {
                        lease.release()
                    }
                }
                started1.await()
                started2.await()
                parent.cancel()
                parent.join()
                assertEquals(0, recycleCount.get())
                finish1!!.invoke()
                assertEquals("still held by reader 2", 0, recycleCount.get())
                finish2!!.invoke()
                finish1!!.invoke()
                finish2!!.invoke()
                assertEquals("recycled strictly once after all readers complete", 1, recycleCount.get())
            }

            // 3. Synchronous exception in startRecognition & async failure & pre-cancelled coroutine -> exactly once!
            run {
                val syncRecycle = AtomicInteger(0)
                val syncLease = WeChatListUnreadEvidenceCoordinator.BitmapResourceLease { syncRecycle.incrementAndGet() }
                try {
                    try {
                        WeChatListUnreadEvidenceCoordinator.recognizeWithBitmapLease<Int>(syncLease) { _, _ ->
                            error("sync MLKit init failure")
                        }
                    } finally {
                        syncLease.release()
                    }
                } catch (_: IllegalStateException) {
                    // expected
                }
                assertEquals(1, syncRecycle.get())

                val asyncRecycle = AtomicInteger(0)
                val asyncClose = AtomicInteger(0)
                val asyncLease = WeChatListUnreadEvidenceCoordinator.BitmapResourceLease { asyncRecycle.incrementAndGet() }
                try {
                    try {
                        WeChatListUnreadEvidenceCoordinator.recognizeWithBitmapLease<Int>(asyncLease) { _, onTerminal ->
                            onTerminal(Result.failure(RuntimeException("mlkit process failed"))) {
                                asyncClose.incrementAndGet()
                            }
                            // Duplicate callback on failure -> ignored
                            onTerminal(Result.failure(RuntimeException("dup"))) {
                                asyncClose.incrementAndGet()
                            }
                        }
                    } finally {
                        asyncLease.release()
                    }
                } catch (_: RuntimeException) {
                    // expected
                }
                assertEquals(1, asyncClose.get())
                assertEquals(1, asyncRecycle.get())

                val preRecycle = AtomicInteger(0)
                val preStarted = AtomicInteger(0)
                val preLease = WeChatListUnreadEvidenceCoordinator.BitmapResourceLease { preRecycle.incrementAndGet() }
                val preJob = launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    try {
                        WeChatListUnreadEvidenceCoordinator.recognizeWithBitmapLease<Int>(preLease) { _, _ ->
                            preStarted.incrementAndGet()
                        }
                    } finally {
                        preLease.release()
                    }
                }
                preJob.cancel()
                preJob.join()
                preLease.release() // caller fallback if never entered finally
                assertEquals(0, preStarted.get())
                assertEquals(1, preRecycle.get())
            }
        }
    }

    @Test
    fun testCoordinatorOrderedUiPublishNeverShowsStaleResultAfterClearOnExitBindingOrServiceStop() {
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val base = 300_000L
                val env = baseEnv(nowMs = base)
                val token = UserTapToken()

                // 1. Stale binding/invalidation DURING readEnvironmentSnapshot MUST prevent CHECKING or result from publishing!
                run {
                    val published = java.util.Collections.synchronizedList(mutableListOf<WeChatListUnreadEvidenceCoordinator.UnreadListEvidenceCoordinatorState>())
                    val envReadEntered = CompletableDeferred<Unit>()
                    val allowEnvReadReturn = CompletableDeferred<Unit>()
                    var firstRead = true
                    val coord = WeChatListUnreadEvidenceCoordinator(
                        scope = scope,
                        clockMs = { base },
                        isAndroid14OrAbove = { true },
                        hasWindowScreenshotCapability = { true },
                        readEnvironmentSnapshot = {
                            if (firstRead) {
                                firstRead = false
                                envReadEntered.complete(Unit)
                                runBlocking { allowEnvReadReturn.await() }
                            }
                            env
                        },
                        captureWindowTopBottom = { _, _ ->
                            WindowCaptureOutcome.Failure(UnreadListEvidenceReason.SCREENSHOT_UNAVAILABLE)
                        },
                        recognizeBandsAndAnalyze = { error("must not run after invalidation during snapshot") },
                        onUiStateUpdated = { published.add(it) },
                    )
                    val triggerThread = Thread {
                        coord.triggerFromUserClick(token)
                    }.apply { start() }
                    envReadEntered.await()
                    // Invalidate while trigger is mid-snapshot
                    coord.onBindingOrRoundInvalidated()
                    allowEnvReadReturn.complete(Unit)
                    triggerThread.join(2_000L)
                    delay(40L)
                    assertEquals(UnreadListEvidenceOutcome.NONE, coord.snapshotState().outcome)
                    assertFalse("stale CHECKING must never be published after invalidation", published.any { it.checking })
                    assertEquals(UnreadListEvidenceOutcome.NONE, published.last().outcome)
                }

                // 2. Exiting overlay / binding change / stopping service while CHECKING / analyzing NEVER blocks on capture and NEVER publishes stale result after cleared!
                val invalidations = listOf("overlay_exit", "binding_change", "service_stop")
                for ((idx, kind) in invalidations.withIndex()) {
                    val published = java.util.Collections.synchronizedList(mutableListOf<WeChatListUnreadEvidenceCoordinator.UnreadListEvidenceCoordinatorState>())
                    val analyzeEntered = CompletableDeferred<Unit>()
                    val releaseAnalyze = CompletableDeferred<Unit>()
                    var coordRef: WeChatListUnreadEvidenceCoordinator? = null
                    val coord = WeChatListUnreadEvidenceCoordinator(
                        scope = scope,
                        clockMs = { base + idx * 5_000L },
                        isAndroid14OrAbove = { true },
                        hasWindowScreenshotCapability = { true },
                        readEnvironmentSnapshot = { env.copy(diagState = env.diagState.copy(recordedAtMs = base - 10_000L, expiresAtMs = base + 100_000L)) },
                        captureWindowTopBottom = { _, _ ->
                            WindowCaptureOutcome.Success(
                                CapturedWindowBands(
                                    widthPx = widthPx,
                                    heightPx = heightPx,
                                    bottomPixelReader = buildSyntheticBottomPixelReader(),
                                    topOcrBlocksProvider = { emptyList() },
                                    bottomOcrBlocksProvider = { emptyList() },
                                    release = {},
                                )
                            )
                        },
                        recognizeBandsAndAnalyze = { bands ->
                            analyzeEntered.complete(Unit)
                            releaseAnalyze.await()
                            WeChatListUnreadEvidenceAnalyzer.analyze(
                                widthPx = bands.widthPx,
                                heightPx = bands.heightPx,
                                topOcrBlocks = listOf(OcrLineBlock("微信(3)", intArrayOf(42, 65, 220, 108), confidence = 0.95f)),
                                bottomOcrBlocks = defaultBottomTabBlocks() + listOf(OcrLineBlock("3", intArrayOf(165, 895, 210, 922), confidence = 0.95f)),
                                bottomPixelReader = bands.bottomPixelReader,
                            )
                        },
                        onUiStateUpdated = { published.add(it) },
                    )
                    coordRef = coord
                    assertTrue(coord.triggerFromUserClick(token))
                    analyzeEntered.await()
                    assertTrue(published.last().checking)

                    // Trigger invalidation on caller thread WHILE worker is stuck inside recognizeBandsAndAnalyze -> must return promptly without deadlock!
                    when (kind) {
                        "overlay_exit" -> coordRef.onOverlayExited()
                        "binding_change" -> coordRef.onBindingOrRoundInvalidated()
                        else -> coordRef.onServiceDestroyed()
                    }
                    // Allow worker to attempt final publish after clear
                    releaseAnalyze.complete(Unit)
                    delay(50L)

                    val snap = coord.snapshotState()
                    assertEquals("$kind cleared snapshot outcome", UnreadListEvidenceOutcome.NONE, snap.outcome)
                    assertEquals("$kind cleared snapshot text", "", snap.statusText)
                    assertFalse(snap.checking)
                    assertEquals("$kind last UI state MUST stay cleared", UnreadListEvidenceOutcome.NONE, published.last().outcome)
                    assertEquals("$kind last UI text MUST stay empty", "", published.last().statusText)
                    assertFalse(published.last().checking)
                }

                // 3. Stress concurrent finish vs onOverlayExited right around final UI emit -> cleared always stays final!
                repeat(25) { iter ->
                    val published = java.util.Collections.synchronizedList(mutableListOf<WeChatListUnreadEvidenceCoordinator.UnreadListEvidenceCoordinatorState>())
                    val gate = CompletableDeferred<Unit>()
                    val coord = WeChatListUnreadEvidenceCoordinator(
                        scope = scope,
                        clockMs = { base + 50_000L + iter * 5_000L },
                        isAndroid14OrAbove = { true },
                        hasWindowScreenshotCapability = { true },
                        readEnvironmentSnapshot = {
                            env.copy(diagState = env.diagState.copy(recordedAtMs = base, expiresAtMs = base + 500_000L))
                        },
                        captureWindowTopBottom = { _, _ ->
                            WindowCaptureOutcome.Success(
                                CapturedWindowBands(
                                    widthPx = widthPx,
                                    heightPx = heightPx,
                                    bottomPixelReader = buildSyntheticBottomPixelReader(),
                                    topOcrBlocksProvider = { emptyList() },
                                    bottomOcrBlocksProvider = { emptyList() },
                                    release = {},
                                )
                            )
                        },
                        recognizeBandsAndAnalyze = { bands ->
                            gate.await()
                            WeChatListUnreadEvidenceAnalyzer.analyze(
                                widthPx = bands.widthPx,
                                heightPx = bands.heightPx,
                                topOcrBlocks = listOf(OcrLineBlock("微信(3)", intArrayOf(42, 65, 220, 108), confidence = 0.95f)),
                                bottomOcrBlocks = defaultBottomTabBlocks() + listOf(OcrLineBlock("3", intArrayOf(165, 895, 210, 922), confidence = 0.95f)),
                                bottomPixelReader = bands.bottomPixelReader,
                            )
                        },
                        onUiStateUpdated = { published.add(it) },
                    )
                    assertTrue(coord.triggerFromUserClick(token))
                    gate.complete(Unit)
                    coord.onOverlayExited()
                    delay(15L)
                    assertEquals(UnreadListEvidenceOutcome.NONE, coord.snapshotState().outcome)
                    assertEquals(UnreadListEvidenceOutcome.NONE, published.last().outcome)
                    assertEquals("", published.last().statusText)
                    assertFalse(published.last().checking)
                }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun testBandSlicesStrictOnePlusBoundsAndLandscapeOrUnsupportedLayoutRejection() {
        // 1. OnePlus 1080x2376: top strictly y < 258, bottom strictly y >= 2120!
        val opSlices = WeChatListUnreadEvidenceAnalyzer.computeBandSlices(1080, 2376)!!
        assertEquals(0, opSlices.topBandTopPx)
        assertTrue("top must be strictly y < 258, got ${opSlices.topBandBottomPx}", opSlices.topBandBottomPx <= 258)
        assertTrue("bottom must be strictly y >= 2120, got ${opSlices.bottomBandTopPx}", opSlices.bottomBandTopPx >= 2120)
        assertEquals(2376, opSlices.bottomBandBottomPx)

        // Blocks inside old 333 / 2067 leak zone MUST be ignored and never parsed as header or bottom tabs/badges!
        // On 1080x2376, y=260..320 => norm ~109..135; y=2070..2115 => norm ~871..890
        val leakRes = WeChatListUnreadEvidenceAnalyzer.analyze(
            widthPx = 1080,
            heightPx = 2376,
            topOcrBlocks = listOf(
                // Inside leaked row y=262..310 (~110..130 norm): looks like "微信(9)" chat message from preview -> MUST reject!
                OcrLineBlock("微信(9)", intArrayOf(42, 110, 220, 130), confidence = 0.99f),
            ),
            bottomOcrBlocks = defaultBottomTabBlocks() + listOf(
                // Badge/text in leaked y=2070..2110 (~871..888 norm) -> MUST NOT be picked up!
                OcrLineBlock("9", intArrayOf(165, 872, 210, 888), confidence = 0.99f),
            ),
            bottomPixelReader = { px, py ->
                val nx = (px * 1000) / 1080
                val ny = (py * 1000) / 2376
                when {
                    nx in 165..210 && ny in 895..922 -> if (nx in 182..192 && ny in 903..915) argb(255, 255, 255, 255) else argb(255, 250, 81, 81)
                    nx in 100..170 && ny in 900..940 -> argb(255, 7, 193, 96)
                    else -> argb(255, 247, 247, 247)
                }
            },
        )
        assertEquals(UnreadListEvidenceOutcome.UNVERIFIED, leakRes.outcome)
        assertEquals(UnreadListEvidenceReason.NO_TOP_UNREAD_HEADER, leakRes.reason)

        // Valid blocks strictly inside OnePlus y<258 and y>=2120 succeed!
        val validOpRes = WeChatListUnreadEvidenceAnalyzer.analyze(
            widthPx = 1080,
            heightPx = 2376,
            topOcrBlocks = listOf(OcrLineBlock("微信(5)", intArrayOf(42, 65, 220, 106), confidence = 0.96f)),
            bottomOcrBlocks = defaultBottomTabBlocks() + listOf(OcrLineBlock("5", intArrayOf(165, 895, 210, 922), confidence = 0.96f)),
            bottomPixelReader = { px, py ->
                val nx = (px * 1000) / 1080
                val ny = (py * 1000) / 2376
                when {
                    nx in 165..210 && ny in 895..922 -> if (nx in 182..192 && ny in 903..915) argb(255, 255, 255, 255) else argb(255, 250, 81, 81)
                    nx in 100..170 && ny in 900..940 -> argb(255, 7, 193, 96)
                    else -> argb(255, 247, 247, 247)
                }
            },
        )
        assertEquals(UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE, validOpRes.outcome)

        // Badge count mismatch sitting at bottom border (norm 872..888, above bottomBandTopPx 2120) MUST NOT corrupt badge OCR,
        // while a block genuinely inside bottomBandTopPx..heightPx still validates normally, and pixelReader never gets called with py < 2120!
        WeChatListUnreadEvidenceAnalyzer.analyze(
            widthPx = 1080,
            heightPx = 2376,
            topOcrBlocks = listOf(OcrLineBlock("微信(5)", intArrayOf(42, 65, 220, 106), confidence = 0.96f)),
            bottomOcrBlocks = defaultBottomTabBlocks() + listOf(OcrLineBlock("5", intArrayOf(165, 895, 210, 922), confidence = 0.96f)),
            bottomPixelReader = { _, py ->
                assertTrue("bottomPixelReader MUST NOT be called above 2120, was py=$py", py >= 2120)
                argb(255, 247, 247, 247)
            },
        )

        // 2. Landscape, square, tablet/short portrait, ultra-narrow split-screen, and tiny sizes ALL rejected!
        val unsupportedDimensions = listOf(
            2376 to 1080, // landscape
            2400 to 1080, // landscape
            1080 to 1080, // square
            1080 to 1920, // 16:9 (1.778 < 1.95)
            1600 to 2000, // 4:5 foldable/tablet
            540 to 2376,  // half-width split screen (4.40 > 2.35)
            300 to 660,   // below min dimensions
        )
        for ((w, h) in unsupportedDimensions) {
            assertEquals("slices for ${w}x${h} must be null", null, WeChatListUnreadEvidenceAnalyzer.computeBandSlices(w, h))
            val res = WeChatListUnreadEvidenceAnalyzer.analyze(
                widthPx = w,
                heightPx = h,
                topOcrBlocks = listOf(OcrLineBlock("微信(3)", intArrayOf(42, 65, 220, 106), confidence = 0.96f)),
                bottomOcrBlocks = defaultBottomTabBlocks() + listOf(OcrLineBlock("3", intArrayOf(165, 895, 210, 922), confidence = 0.96f)),
                bottomPixelReader = { _, _ -> error("must not sample unsupported ${w}x${h}") },
            )
            assertEquals(UnreadListEvidenceOutcome.UNVERIFIED, res.outcome)
            assertEquals(UnreadListEvidenceReason.UNSUPPORTED_LAYOUT_OR_ORIENTATION, res.reason)
        }
    }

    @Test
    fun testServiceExpirySchedulerClearsDiagUiAndCoordinatorWithoutEventsOrPolling() {
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                AgentRuntime.resetUnreadReconcileDiag()
                AgentRuntime.setPersonalJwtExpired(false)
                val baseEpoch = UnreadReconcileBindingEpoch(
                    subscriptionId = "sub_exp",
                    deviceId = "dev_exp",
                    bindingVersion = 4,
                    primaryWechatId = "WxId_Exp_Exact",
                    bindingIdentityEpoch = 1L,
                    wsSessionEpoch = 2L,
                    loginEpoch = 3L,
                )
                AgentRuntime.setWechatManagedProfile(
                    WeChatManagedProfileState(
                        active = true,
                        subscriptionId = "sub_exp",
                        deviceId = "dev_exp",
                        bindingVersion = 4,
                        wechatId = "WxId_Exp_Exact",
                    )
                )
                val zeroObs = CollectedObservation(
                    envelope = JSONObject()
                        .put("pkg", WECHAT_PACKAGE)
                        .put("activity", "com.tencent.mm.ui.LauncherUI")
                        .put("wechat_window_source", "primary_verified")
                        .put("isolation_blocked", false)
                        .put("nodes", JSONArray()),
                    snapshot = null,
                    screenshotB64 = null,
                    screenshotBlocked = false,
                    somApplied = false,
                    windowId = 61,
                    treeDiagStats = UiTreeExtractDiagStats(
                        rootNonNullCount = 1,
                        rootZeroChildCount = 1,
                        extractedNodeCount = 0,
                    ),
                )

                fun recordDiagAt(tMs: Long): UnreadReconcileDiagState {
                    val epoch = AgentRuntime.captureUnreadReconcileBindingEpoch()
                    assertTrue(
                        AgentRuntime.recordUnreadReconcileObservation(
                            purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                            includeTree = true,
                            hasA11y = true,
                            obs = zeroObs,
                            nowMs = tMs,
                            expectedBindingEpoch = epoch,
                        )
                    )
                    return AgentRuntime.unreadReconcileDiag.value
                }

                // 1. Quiet WeChat after leaving MainActivity (no live reception, zero events) + in-flight CHECKING + completed UI:
                // Early wakeup re-waits exact remaining ms without polling; at expiresAtMs, clears diag, AgentRuntime UI, coordinator & floating hint!
                run {
                    var fakeNow = 100_000L
                    val diag1 = recordDiagAt(fakeNow)
                    val expiresAt = diag1.expiresAtMs // 160_000L

                    val delayCalls = java.util.Collections.synchronizedList(mutableListOf<Long>())
                    var wakeGate1 = CompletableDeferred<Unit>()
                    var delayWaiters = 0
                    val gateEntered1 = CompletableDeferred<Unit>()
                    val gateEntered2 = CompletableDeferred<Unit>()
                    val floatingHints = java.util.Collections.synchronizedList(mutableListOf<Triple<Boolean, Boolean, String>>())
                    val recognitionCancelled = CompletableDeferred<Unit>()
                    val recognitionStarted = CompletableDeferred<Unit>()

                    val env1 = baseEnv(epoch = AgentRuntime.captureUnreadReconcileBindingEpoch(), nowMs = fakeNow).copy(
                        diagState = diag1,
                        expectedBoundWechatId = "WxId_Exp_Exact",
                        verifiedPrimaryWechatId = "WxId_Exp_Exact",
                        guardObservedWechatId = "WxId_Exp_Exact",
                        visibleWindows = listOf(
                            VisibleWindowMeta(
                                pkg = WECHAT_PACKAGE,
                                windowTitle = "微信",
                                windowId = 61,
                                isFocused = true,
                                isActive = true,
                                osWindowUserMatchPrimary = true,
                                rootReadable = true,
                            )
                        ),
                    )
                    val coord = WeChatListUnreadEvidenceCoordinator(
                        scope = scope,
                        clockMs = { fakeNow },
                        isAndroid14OrAbove = { true },
                        hasWindowScreenshotCapability = { true },
                        readEnvironmentSnapshot = {
                            env1.copy(diagState = AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, fakeNow))
                        },
                        captureWindowTopBottom = { _, _ ->
                            WindowCaptureOutcome.Success(
                                CapturedWindowBands(
                                    widthPx = widthPx,
                                    heightPx = heightPx,
                                    bottomPixelReader = buildSyntheticBottomPixelReader(),
                                    topOcrBlocksProvider = { emptyList() },
                                    bottomOcrBlocksProvider = { emptyList() },
                                    release = {},
                                )
                            )
                        },
                        recognizeBandsAndAnalyze = {
                            recognitionStarted.complete(Unit)
                            try {
                                delay(60_000L)
                            } finally {
                                recognitionCancelled.complete(Unit)
                            }
                            error("unreachable")
                        },
                        onUiStateUpdated = { coordState ->
                            val active = AgentRuntime.unreadReconcileDiag.value.kind == UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT
                            val cleared = !coordState.checking && coordState.outcome == UnreadListEvidenceOutcome.NONE
                            AgentRuntime.updateUnreadListEvidenceUiState(
                                AgentRuntime.UnreadListEvidenceUiState(
                                    visible = active,
                                    checking = !cleared && coordState.checking,
                                    outcome = if (cleared) UnreadListEvidenceOutcome.NONE else coordState.outcome,
                                    reason = coordState.reason,
                                    resultText = if (cleared) "" else coordState.statusText,
                                )
                            )
                            floatingHints.add(Triple(active && !cleared, !cleared && coordState.checking, if (cleared) "" else coordState.statusText))
                        },
                    )
                    assertTrue(coord.triggerFromUserClick(UserTapToken()))
                    recognitionStarted.await()
                    assertTrue(AgentRuntime.unreadListEvidenceUi.value.checking)

                    lateinit var scheduler: WeChatListUnreadEvidenceCoordinator.UnreadReconcileExpiryScheduler
                    scheduler = WeChatListUnreadEvidenceCoordinator.UnreadReconcileExpiryScheduler(
                        scope = scope,
                        clockMs = { fakeNow },
                        delayFn = { ms ->
                            delayCalls.add(ms)
                            delayWaiters++
                            if (delayWaiters == 1) {
                                gateEntered1.complete(Unit)
                            } else {
                                gateEntered2.complete(Unit)
                            }
                            wakeGate1.await()
                        },
                        pruneIfExpired = { expectedDiag, nowMs ->
                            AgentRuntime.pruneExpiredUnreadReconcileDiagIfMatching(expectedDiag, nowMs)
                        },
                        onExpiredCleared = {
                            coord.onBindingOrRoundInvalidated()
                            floatingHints.add(Triple(false, false, ""))
                        },
                    )
                    scheduler.onDiagObserved(diag1)
                    gateEntered1.await()
                    assertEquals(listOf(60_000L), delayCalls)

                    // Early spurious wakeup at 140_000 (< 160_000) -> MUST NOT expire; schedules exact remaining 20_000ms (no polling)!
                    fakeNow = 140_000L
                    val prevGate = wakeGate1
                    wakeGate1 = CompletableDeferred()
                    prevGate.complete(Unit)
                    gateEntered2.await()
                    assertEquals(listOf(60_000L, 20_000L), delayCalls)
                    assertEquals(UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT, AgentRuntime.unreadReconcileDiag.value.kind)
                    assertTrue(coord.snapshotState().checking)

                    // Reach exact expiry without any WeChat accessibility events -> clears diag, entry UI, coordinator, floating hint & in-flight recognition!
                    fakeNow = expiresAt
                    wakeGate1.complete(Unit)
                    recognitionCancelled.await()
                    delay(30L)
                    assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)
                    assertFalse(AgentRuntime.unreadListEvidenceUi.value.visible)
                    assertFalse(AgentRuntime.unreadListEvidenceUi.value.checking)
                    assertEquals("", AgentRuntime.unreadListEvidenceUi.value.resultText)
                    assertEquals(UnreadListEvidenceOutcome.NONE, coord.snapshotState().outcome)
                    assertEquals("", coord.snapshotState().statusText)
                    assertEquals(Triple(false, false, ""), floatingHints.last())
                    // Only 2 waits total (60s + remainder after early wakeup), NO continuous polling!
                    assertEquals(2, delayCalls.size)
                    scheduler.shutdown()
                }

                // 2. Late expiry task from round 1 MUST NEVER clear round 2, AND shutdown prevents post-destroy clears!
                run {
                    var fakeNow = 300_000L
                    val diagRound1 = recordDiagAt(fakeNow) // expires 360_000
                    var clearedCount = 0
                    val gateRound1 = CompletableDeferred<Unit>()
                    val gateRound1Started = CompletableDeferred<Unit>()
                    val gateRound2Started = CompletableDeferred<Unit>()
                    val gateRound2 = CompletableDeferred<Unit>()
                    val delayArgs = java.util.Collections.synchronizedList(mutableListOf<Long>())
                    var callIdx = 0
                    val scheduler = WeChatListUnreadEvidenceCoordinator.UnreadReconcileExpiryScheduler(
                        scope = scope,
                        clockMs = { fakeNow },
                        delayFn = { ms ->
                            delayArgs.add(ms)
                            callIdx++
                            if (callIdx == 1) {
                                gateRound1Started.complete(Unit)
                                gateRound1.await()
                            } else {
                                gateRound2Started.complete(Unit)
                                gateRound2.await()
                            }
                        },
                        pruneIfExpired = { expectedDiag, nowMs ->
                            AgentRuntime.pruneExpiredUnreadReconcileDiagIfMatching(expectedDiag, nowMs)
                        },
                        onExpiredCleared = { clearedCount++ },
                    )
                    scheduler.onDiagObserved(diagRound1)
                    gateRound1Started.await()

                    // Advance to 320_000 & start round 2 (expires 380_000)
                    fakeNow = 320_000L
                    val diagRound2 = recordDiagAt(fakeNow)
                    scheduler.onDiagObserved(diagRound2)
                    gateRound2Started.await()
                    assertEquals(listOf(60_000L, 60_000L), delayArgs)

                    // Direct late expiry check for round 1 at 365_000 MUST NOT clear round 2!
                    fakeNow = 365_000L
                    assertFalse(AgentRuntime.pruneExpiredUnreadReconcileDiagIfMatching(diagRound1, fakeNow))
                    gateRound1.complete(Unit)
                    delay(20L)
                    assertEquals(0, clearedCount)
                    assertEquals(diagRound2, AgentRuntime.unreadReconcileDiag.value)

                    // Destroy/shutdown BEFORE round 2 gate fires -> no spurious expiry callback after destroy!
                    fakeNow = 385_000L
                    scheduler.shutdown()
                    gateRound2.complete(Unit)
                    delay(20L)
                    assertEquals(0, clearedCount)
                }

                // 3. Service restart picks up existing AgentRuntime diag:
                //    (a) future expiresAtMs schedules exact remaining time; (b) already expired prunes immediately!
                run {
                    var fakeNow = 500_000L
                    val diagRestart = recordDiagAt(fakeNow) // expires 560_000
                    fakeNow = 525_000L // service restarts 25s later -> only 35s left!
                    var cleared = 0
                    val restartDelay = java.util.Collections.synchronizedList(mutableListOf<Long>())
                    val restartGate = CompletableDeferred<Unit>()
                    val restartGateStarted = CompletableDeferred<Unit>()
                    val scheduler2 = WeChatListUnreadEvidenceCoordinator.UnreadReconcileExpiryScheduler(
                        scope = scope,
                        clockMs = { fakeNow },
                        delayFn = { ms ->
                            restartDelay.add(ms)
                            restartGateStarted.complete(Unit)
                            restartGate.await()
                        },
                        pruneIfExpired = { expectedDiag, nowMs ->
                            AgentRuntime.pruneExpiredUnreadReconcileDiagIfMatching(expectedDiag, nowMs)
                        },
                        onExpiredCleared = { cleared++ },
                    )
                    scheduler2.onDiagObserved(AgentRuntime.unreadReconcileDiag.value)
                    restartGateStarted.await()
                    assertEquals(listOf(35_000L), restartDelay)
                    scheduler2.shutdown()
                    restartGate.complete(Unit)

                    // Now simulate restart AFTER expiresAtMs (565_000 >= 560_000) -> immediate prune with 0 delay calls!
                    assertEquals(diagRestart, AgentRuntime.unreadReconcileDiag.value)
                    fakeNow = 565_000L
                    var immediateClears = 0
                    val immediateDelay = java.util.Collections.synchronizedList(mutableListOf<Long>())
                    val scheduler3 = WeChatListUnreadEvidenceCoordinator.UnreadReconcileExpiryScheduler(
                        scope = scope,
                        clockMs = { fakeNow },
                        delayFn = { ms -> immediateDelay.add(ms) },
                        pruneIfExpired = { expectedDiag, nowMs ->
                            AgentRuntime.pruneExpiredUnreadReconcileDiagIfMatching(expectedDiag, nowMs)
                        },
                        onExpiredCleared = { immediateClears++ },
                    )
                    scheduler3.onDiagObserved(AgentRuntime.unreadReconcileDiag.value)
                    assertTrue(immediateDelay.isEmpty())
                    assertEquals(1, immediateClears)
                    assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)
                    assertFalse(AgentRuntime.unreadListEvidenceUi.value.visible)
                    scheduler3.shutdown()
                    assertEquals(0, cleared)
                }
            } finally {
                AgentRuntime.setWechatManagedProfile(WeChatManagedProfileState())
                AgentRuntime.resetUnreadReconcileDiag()
                scope.cancel()
            }
        }
    }

    @Test
    fun testConsecutiveZeroChildRoundsIsolateSameMsResultTtlLateOcrAndLateExpiry() {
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                AgentRuntime.resetUnreadReconcileDiag()
                AgentRuntime.setPersonalJwtExpired(false)
                AgentRuntime.setWechatManagedProfile(
                    WeChatManagedProfileState(
                        active = true,
                        subscriptionId = "sub_round",
                        deviceId = "dev_round",
                        bindingVersion = 7,
                        wechatId = "WxId_Round_Exact",
                    )
                )
                val zeroObs = CollectedObservation(
                    envelope = JSONObject()
                        .put("pkg", WECHAT_PACKAGE)
                        .put("activity", "com.tencent.mm.ui.LauncherUI")
                        .put("wechat_window_source", "primary_verified")
                        .put("isolation_blocked", false)
                        .put("nodes", JSONArray()),
                    snapshot = null,
                    screenshotB64 = null,
                    screenshotBlocked = false,
                    somApplied = false,
                    windowId = 61,
                    treeDiagStats = UiTreeExtractDiagStats(
                        rootNonNullCount = 1,
                        rootZeroChildCount = 1,
                        extractedNodeCount = 0,
                    ),
                )

                fun recordZeroChildAt(tMs: Long): UnreadReconcileDiagState {
                    val epoch = AgentRuntime.captureUnreadReconcileBindingEpoch()
                    assertTrue(
                        AgentRuntime.recordUnreadReconcileObservation(
                            purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                            includeTree = true,
                            hasA11y = true,
                            obs = zeroObs,
                            nowMs = tMs,
                            expectedBindingEpoch = epoch,
                        )
                    )
                    return AgentRuntime.unreadReconcileDiag.value
                }

                fun makeHasUnreadResult() = WeChatListUnreadEvidenceAnalyzer.analyze(
                    widthPx = 1080,
                    heightPx = 2376,
                    topOcrBlocks = listOf(OcrLineBlock("微信(4)", intArrayOf(42, 65, 220, 106), confidence = 0.96f)),
                    bottomOcrBlocks = defaultBottomTabBlocks() + listOf(
                        OcrLineBlock("4", intArrayOf(165, 895, 210, 922), confidence = 0.96f)
                    ),
                    bottomPixelReader = { px, py ->
                        val nx = (px * 1000) / 1080
                        val ny = (py * 1000) / 2376
                        when {
                            nx in 165..210 && ny in 895..922 ->
                                if (nx in 182..192 && ny in 903..915) argb(255, 255, 255, 255) else argb(255, 250, 81, 81)
                            nx in 100..170 && ny in 900..940 -> argb(255, 7, 193, 96)
                            else -> argb(255, 247, 247, 247)
                        }
                    },
                ).also {
                    assertEquals(UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE, it.outcome)
                }

                fun makeEnv(diag: UnreadReconcileDiagState, nowMs: Long) = baseEnv(
                    epoch = AgentRuntime.captureUnreadReconcileBindingEpoch(),
                    nowMs = nowMs,
                ).copy(
                    diagState = diag,
                    expectedBoundWechatId = "WxId_Round_Exact",
                    verifiedPrimaryWechatId = "WxId_Round_Exact",
                    guardObservedWechatId = "WxId_Round_Exact",
                    visibleWindows = listOf(
                        VisibleWindowMeta(
                            pkg = WECHAT_PACKAGE,
                            windowTitle = "微信",
                            windowId = 61,
                            isFocused = true,
                            isActive = true,
                            osWindowUserMatchPrimary = true,
                            rootReadable = true,
                        )
                    ),
                )

                var fakeNow = 700_000L
                val delayCalls = java.util.Collections.synchronizedList(mutableListOf<Long>())
                val roundGates = listOf(CompletableDeferred<Unit>(), CompletableDeferred<Unit>(), CompletableDeferred<Unit>())
                val delaySeq = AtomicInteger(0)
                val firstScheduledDone = CompletableDeferred<Unit>()
                val secondScheduledDone = CompletableDeferred<Unit>()
                val thirdScheduledDone = CompletableDeferred<Unit>()
                val schedulerEntered = listOf(firstScheduledDone, secondScheduledDone, thirdScheduledDone)

                var roundAInFlightGate: CompletableDeferred<Unit>? = null
                var roundAEntered: CompletableDeferred<Unit>? = null
                var roundBCompleted: CompletableDeferred<Unit>? = null
                val recognitionCalls = AtomicInteger(0)
                val publishedStates = java.util.Collections.synchronizedList(
                    mutableListOf<WeChatListUnreadEvidenceCoordinator.UnreadListEvidenceCoordinatorState>()
                )

                val coord = WeChatListUnreadEvidenceCoordinator(
                    scope = scope,
                    clockMs = { fakeNow },
                    minTapIntervalMs = 0L,
                    isAndroid14OrAbove = { true },
                    hasWindowScreenshotCapability = { true },
                    readEnvironmentSnapshot = {
                        makeEnv(AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, fakeNow), fakeNow)
                    },
                    captureWindowTopBottom = { _, _ ->
                        WindowCaptureOutcome.Success(
                            CapturedWindowBands(
                                widthPx = widthPx,
                                heightPx = heightPx,
                                bottomPixelReader = buildSyntheticBottomPixelReader(),
                                topOcrBlocksProvider = { emptyList() },
                                bottomOcrBlocksProvider = { emptyList() },
                                release = {},
                            )
                        )
                    },
                    recognizeBandsAndAnalyze = { _ ->
                        val callIndex = recognitionCalls.incrementAndGet()
                        if (callIndex == 2) {
                            roundAEntered?.complete(Unit)
                            roundAInFlightGate?.await()
                        }
                        makeHasUnreadResult().also {
                            if (callIndex == 3) {
                                roundBCompleted?.complete(Unit)
                            }
                        }
                    },
                    onUiStateUpdated = { coordState ->
                        publishedStates.add(coordState)
                        val diag = AgentRuntime.unreadReconcileDiag.value
                        val active = diag.kind == UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT &&
                            coordState.diagRoundId == diag.roundId
                        val cleared = !coordState.checking && coordState.outcome == UnreadListEvidenceOutcome.NONE
                        AgentRuntime.updateUnreadListEvidenceUiStateForRound(
                            expectedRoundId = coordState.diagRoundId,
                            expectedRecordedAtMs = coordState.diagRecordedAtMs,
                            state = AgentRuntime.UnreadListEvidenceUiState(
                                visible = active,
                                checking = !cleared && coordState.checking,
                                outcome = if (cleared) UnreadListEvidenceOutcome.NONE else coordState.outcome,
                                reason = coordState.reason,
                                resultText = if (cleared) "" else coordState.statusText,
                                diagRoundId = coordState.diagRoundId,
                            ),
                        )
                    },
                )

                lateinit var scheduler: WeChatListUnreadEvidenceCoordinator.UnreadReconcileExpiryScheduler
                scheduler = WeChatListUnreadEvidenceCoordinator.UnreadReconcileExpiryScheduler(
                    scope = scope,
                    clockMs = { fakeNow },
                    delayFn = { ms ->
                        delayCalls.add(ms)
                        val idx = delaySeq.getAndIncrement()
                        schedulerEntered.getOrNull(idx)?.complete(Unit)
                        roundGates[idx].await()
                    },
                    pruneIfExpired = { expectedDiag, nowMs ->
                        AgentRuntime.pruneExpiredUnreadReconcileDiagIfMatching(expectedDiag, nowMs)
                    },
                    onExpiredCleared = {
                        coord.onBindingOrRoundInvalidated()
                    },
                )
                AgentRuntime.setUnreadReconcileRoundListener { observedDiag ->
                    coord.syncObservedDiagRound(observedDiag)
                    if (observedDiag.kind == UnreadReconcileDiagKind.WECHAT_ZERO_CHILD_ROOT) {
                        scheduler.onDiagObserved(observedDiag)
                    } else {
                        scheduler.onDiagObserved(UnreadReconcileDiagState(kind = UnreadReconcileDiagKind.NONE))
                    }
                }

                // 1. Round 1 gets HAS_UNREAD_EVIDENCE at 700_000L; Round 2 arrives in the EXACT SAME ms (700_000L):
                // Round 2 MUST get a distinct roundId, clear Round 1's screenshot result, and arm a fresh TTL!
                val diag1 = recordZeroChildAt(fakeNow)
                firstScheduledDone.await()
                assertTrue(coord.triggerFromUserClick(UserTapToken()))
                withTimeout(2_000L) {
                    while (AgentRuntime.unreadListEvidenceUi.value.outcome != UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE) {
                        delay(10L)
                    }
                }
                assertEquals(diag1.roundId, AgentRuntime.unreadListEvidenceUi.value.diagRoundId)

                // Even at the exact same millisecond (700_000L -> 700_000L), Round 2 is distinct and clears Round 1 UI/coordinator
                val diag2 = recordZeroChildAt(fakeNow)
                assertTrue("roundId must advance across consecutive zero-child rounds", diag2.roundId > diag1.roundId)
                assertNotEquals("diag1 and diag2 must not compare equal even in same ms", diag1, diag2)
                assertEquals(diag2.roundId, AgentRuntime.unreadListEvidenceUi.value.diagRoundId)
                assertEquals(UnreadListEvidenceOutcome.NONE, AgentRuntime.unreadListEvidenceUi.value.outcome)
                assertFalse(AgentRuntime.unreadListEvidenceUi.value.checking)
                assertEquals("", AgentRuntime.unreadListEvidenceUi.value.resultText)
                val coordAfterRound2 = publishedStates.last()
                assertEquals(diag2.roundId, coordAfterRound2.diagRoundId)
                assertEquals(UnreadListEvidenceOutcome.NONE, coordAfterRound2.outcome)
                assertFalse(coordAfterRound2.checking)
                secondScheduledDone.await()
                assertEquals(listOf(60_000L, 60_000L), delayCalls)

                // 2. Round 2 starts CHECKING; Round 3 arrives in the EXACT SAME ms (700_000L) while Round 2 OCR is in-flight!
                val anchor2 = WeChatListUnreadEvidenceAnalyzer.buildRoundAnchor(makeEnv(diag2, fakeNow))
                roundAInFlightGate = CompletableDeferred()
                roundAEntered = CompletableDeferred()
                assertTrue(coord.triggerFromUserClick(UserTapToken()))
                roundAEntered!!.await()
                assertTrue(AgentRuntime.unreadListEvidenceUi.value.checking)
                assertEquals(diag2.roundId, AgentRuntime.unreadListEvidenceUi.value.diagRoundId)

                // Round 3 arrives at exact same 700_000L!
                val diag3 = recordZeroChildAt(fakeNow)
                assertTrue(diag3.roundId > diag2.roundId)
                // Environment consistency rejects old anchor2 against diag3 even though account/window/ms match
                assertEquals(
                    UnreadListEvidenceReason.IDENTITY_OR_BINDING_CHANGED,
                    WeChatListUnreadEvidenceAnalyzer.verifyEnvironmentConsistency(anchor2, makeEnv(diag3, fakeNow), fakeNow),
                )
                // Late UI write for diag2 is rejected by AgentRuntime
                assertFalse(
                    AgentRuntime.updateUnreadListEvidenceUiStateForRound(
                        expectedRoundId = diag2.roundId,
                        expectedRecordedAtMs = diag2.recordedAtMs,
                        state = AgentRuntime.UnreadListEvidenceUiState(
                            visible = true,
                            checking = false,
                            outcome = UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE,
                            resultText = "stale-round-2",
                            diagRoundId = diag2.roundId,
                        ),
                    )
                )
                // Immediately release Round 2's in-flight OCR returning HAS_UNREAD_EVIDENCE -> MUST abort/drop silently without UNVERIFIED or HAS_UNREAD_EVIDENCE leak!
                roundAInFlightGate!!.complete(Unit)
                withTimeout(2_000L) {
                    while (publishedStates.lastOrNull()?.checking == true) {
                        delay(10L)
                    }
                }
                delay(50L)
                val coordAfterRound3Drop = publishedStates.last()
                assertEquals(diag3.roundId, coordAfterRound3Drop.diagRoundId)
                assertEquals(UnreadListEvidenceOutcome.NONE, coordAfterRound3Drop.outcome)
                assertEquals("", coordAfterRound3Drop.statusText)
                assertEquals(diag3.roundId, AgentRuntime.unreadListEvidenceUi.value.diagRoundId)
                assertEquals(UnreadListEvidenceOutcome.NONE, AgentRuntime.unreadListEvidenceUi.value.outcome)
                assertEquals("", AgentRuntime.unreadListEvidenceUi.value.resultText)
                assertTrue(
                    "Superseded round 2 must never leak UNVERIFIED or HAS_UNREAD_EVIDENCE for diag3",
                    publishedStates.none {
                        it.diagRoundId == diag3.roundId &&
                            it.outcome != UnreadListEvidenceOutcome.NONE
                    },
                )

                // 3. Round 3 finishes its own user-tap check; late expiry task for diag1/diag2 MUST NOT clear diag3!
                thirdScheduledDone.await()
                roundBCompleted = CompletableDeferred()
                assertTrue(coord.triggerFromUserClick(UserTapToken()))
                roundBCompleted!!.await()
                withTimeout(2_000L) {
                    while (AgentRuntime.unreadListEvidenceUi.value.outcome != UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE) {
                        delay(10L)
                    }
                }
                assertEquals(diag3.roundId, AgentRuntime.unreadListEvidenceUi.value.diagRoundId)

                // Simulate late expiry tasks for old diag1 & diag2 (same 700_000L timestamp!) firing at 760_000L:
                fakeNow = diag1.expiresAtMs
                assertFalse(AgentRuntime.pruneExpiredUnreadReconcileDiagIfMatching(diag1, fakeNow))
                assertFalse(AgentRuntime.pruneExpiredUnreadReconcileDiagIfMatching(diag2, fakeNow))
                // Stale diag1 re-observation in scheduler must also be ignored cleanly
                scheduler.onDiagObserved(diag1)
                assertEquals(diag3.roundId, AgentRuntime.unreadReconcileDiag.value.roundId)
                assertEquals(UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE, AgentRuntime.unreadListEvidenceUi.value.outcome)

                // Round 3's own expiry at 760_000L wakes up and clears diag3 + Round 3 UI cleanly!
                roundGates[2].complete(Unit)
                withTimeout(2_000L) {
                    while (AgentRuntime.unreadReconcileDiag.value.kind != UnreadReconcileDiagKind.NONE) {
                        delay(10L)
                    }
                }
                assertEquals(UnreadListEvidenceOutcome.NONE, AgentRuntime.unreadListEvidenceUi.value.outcome)
                assertFalse(AgentRuntime.unreadListEvidenceUi.value.visible)
                assertEquals(UnreadListEvidenceOutcome.NONE, publishedStates.last().outcome)
                scheduler.shutdown()
            } finally {
                AgentRuntime.setUnreadReconcileRoundListener(null)
                AgentRuntime.setWechatManagedProfile(WeChatManagedProfileState())
                AgentRuntime.resetUnreadReconcileDiag()
                scope.cancel()
            }
        }
    }

    @Test
    fun testRoundCutoverIsolatesPostPruneStaleNoneInvalidNonEmptyAndLateUiClearAndPreservesRealClear() {
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                AgentRuntime.resetUnreadReconcileDiag()
                AgentRuntime.setPersonalJwtExpired(false)
                AgentRuntime.setWechatVerification(true, "WxId_Cutover_Exact")
                AgentRuntime.setWechatManagedProfile(
                    WeChatManagedProfileState(
                        active = true,
                        subscriptionId = "sub_cutover",
                        deviceId = "dev_cutover",
                        bindingVersion = 9,
                        wechatId = "WxId_Cutover_Exact",
                    )
                )
                val zeroObs = CollectedObservation(
                    envelope = JSONObject()
                        .put("pkg", WECHAT_PACKAGE)
                        .put("activity", "com.tencent.mm.ui.LauncherUI")
                        .put("wechat_window_source", "primary_verified")
                        .put("isolation_blocked", false)
                        .put("nodes", JSONArray()),
                    snapshot = null,
                    screenshotB64 = null,
                    screenshotBlocked = false,
                    somApplied = false,
                    windowId = 61,
                    treeDiagStats = UiTreeExtractDiagStats(
                        rootNonNullCount = 1,
                        rootZeroChildCount = 1,
                        extractedNodeCount = 0,
                    ),
                )
                val nonEmptyObs = CollectedObservation(
                    envelope = JSONObject()
                        .put("pkg", WECHAT_PACKAGE)
                        .put("activity", "com.tencent.mm.ui.LauncherUI")
                        .put("wechat_window_source", "primary_verified")
                        .put("isolation_blocked", false)
                        .put("nodes", JSONArray().put(JSONObject().put("text", "会话1"))),
                    snapshot = null,
                    screenshotB64 = null,
                    screenshotBlocked = false,
                    somApplied = false,
                    windowId = 61,
                    treeDiagStats = UiTreeExtractDiagStats(
                        rootNonNullCount = 1,
                        rootZeroChildCount = 0,
                        extractedNodeCount = 1,
                    ),
                )

                fun recordZeroChildAt(tMs: Long): UnreadReconcileDiagState {
                    val epoch = AgentRuntime.captureUnreadReconcileBindingEpoch()
                    assertTrue(
                        AgentRuntime.recordUnreadReconcileObservation(
                            purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                            includeTree = true,
                            hasA11y = true,
                            obs = zeroObs,
                            nowMs = tMs,
                            expectedBindingEpoch = epoch,
                        )
                    )
                    return AgentRuntime.unreadReconcileDiag.value
                }

                fun makeHasUnreadResult() = WeChatListUnreadEvidenceAnalyzer.analyze(
                    widthPx = 1080,
                    heightPx = 2376,
                    topOcrBlocks = listOf(OcrLineBlock("微信(4)", intArrayOf(42, 65, 220, 106), confidence = 0.96f)),
                    bottomOcrBlocks = defaultBottomTabBlocks() + listOf(
                        OcrLineBlock("4", intArrayOf(165, 895, 210, 922), confidence = 0.96f)
                    ),
                    bottomPixelReader = { px, py ->
                        val nx = (px * 1000) / 1080
                        val ny = (py * 1000) / 2376
                        when {
                            nx in 165..210 && ny in 895..922 ->
                                if (nx in 182..192 && ny in 903..915) argb(255, 255, 255, 255) else argb(255, 250, 81, 81)
                            nx in 100..170 && ny in 900..940 -> argb(255, 7, 193, 96)
                            else -> argb(255, 247, 247, 247)
                        }
                    },
                )

                fun makeEnv(diag: UnreadReconcileDiagState, nowMs: Long) = baseEnv(
                    epoch = AgentRuntime.captureUnreadReconcileBindingEpoch(),
                    nowMs = nowMs,
                ).copy(
                    diagState = diag,
                    expectedBoundWechatId = "WxId_Cutover_Exact",
                    verifiedPrimaryWechatId = "WxId_Cutover_Exact",
                    guardObservedWechatId = "WxId_Cutover_Exact",
                    visibleWindows = listOf(
                        VisibleWindowMeta(
                            pkg = WECHAT_PACKAGE,
                            windowTitle = "微信",
                            windowId = 61,
                            isFocused = true,
                            isActive = true,
                            osWindowUserMatchPrimary = true,
                            rootReadable = true,
                        )
                    ),
                )

                data class FloatingHintRecord(
                    val visible: Boolean,
                    val checking: Boolean,
                    val resultText: String,
                    val stateSeq: Long,
                )

                // 1. Both immediate-prune and coroutine-prune races: new round inserted AFTER pruneIfExpired(old) == true
                //    MUST keep its coordinator state, UI state, floating hint, and active expiry timer.
                for (useCoroutinePrune in listOf(false, true)) {
                    AgentRuntime.resetUnreadReconcileDiag()
                    var fakeNow = if (useCoroutinePrune) 900_000L else 700_000L
                    val a11yFlow = MutableStateFlow(true)
                    val gates = mutableListOf<CompletableDeferred<Unit>>()
                    val floatingHistory = mutableListOf<FloatingHintRecord>()
                    lateinit var runtimeSync: UnreadReconcileRuntimeSync

                    val coord = WeChatListUnreadEvidenceCoordinator(
                        scope = scope,
                        clockMs = { fakeNow },
                        minTapIntervalMs = 0L,
                        isAndroid14OrAbove = { true },
                        hasWindowScreenshotCapability = { true },
                        readEnvironmentSnapshot = {
                            makeEnv(AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, fakeNow), fakeNow)
                        },
                        captureWindowTopBottom = { _, _ ->
                            WindowCaptureOutcome.Success(
                                CapturedWindowBands(
                                    widthPx = 1080,
                                    heightPx = 2376,
                                    bottomPixelReader = buildSyntheticBottomPixelReader(),
                                    topOcrBlocksProvider = { emptyList() },
                                    bottomOcrBlocksProvider = { emptyList() },
                                    release = {},
                                )
                            )
                        },
                        recognizeBandsAndAnalyze = { _ -> makeHasUnreadResult() },
                        onUiStateUpdated = { coordState ->
                            runtimeSync.onCoordinatorUiStateUpdated(coordState)
                        },
                    )
                    var insertNewAfterPrune = true
                    lateinit var second: UnreadReconcileDiagState
                    val scheduler = WeChatListUnreadEvidenceCoordinator.UnreadReconcileExpiryScheduler(
                        scope = scope,
                        clockMs = { fakeNow },
                        delayFn = {
                            val gate = CompletableDeferred<Unit>()
                            gates.add(gate)
                            gate.await()
                        },
                        pruneIfExpired = { expectedDiag, nowMs ->
                            val pruned = AgentRuntime.pruneExpiredUnreadReconcileDiagIfMatching(expectedDiag, nowMs)
                            if (pruned && insertNewAfterPrune) {
                                insertNewAfterPrune = false
                                second = recordZeroChildAt(fakeNow)
                                assertTrue(coord.triggerFromUserClick(UserTapToken()))
                            }
                            pruned
                        },
                        onExpiredCleared = {},
                        onExpiredDiagCleared = { expiredDiag ->
                            runtimeSync.onExpiredDiagCleared(expiredDiag)
                        },
                    )
                    runtimeSync = UnreadReconcileRuntimeSync(
                        scope = scope,
                        a11yConnectedFlow = a11yFlow,
                        coordinator = coord,
                        scheduler = scheduler,
                        publishFloatingHint = { visible, checking, _, resultText, seq ->
                            floatingHistory.add(FloatingHintRecord(visible, checking, resultText, seq))
                        },
                    )
                    runtimeSync.start()

                    val oldEmpty = AgentRuntime.unreadReconcileDiag.value
                    val first = recordZeroChildAt(fakeNow)
                    assertEquals(1, gates.size)

                    fakeNow = first.expiresAtMs
                    if (useCoroutinePrune) {
                        gates.first().complete(Unit)
                    } else {
                        scheduler.onDiagObserved(first)
                    }
                    assertFalse(insertNewAfterPrune)
                    assertTrue(second.roundId > first.roundId)
                    assertEquals(second, AgentRuntime.unreadReconcileDiag.value)
                    assertEquals(UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE, coord.snapshotState().outcome)
                    assertEquals(second.roundId, coord.snapshotState().diagRoundId)
                    assertEquals(UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE, AgentRuntime.unreadListEvidenceUi.value.outcome)
                    assertTrue(floatingHistory.last().visible)
                    assertEquals(WeChatListUnreadEvidenceAnalyzer.TEXT_RESULT_HAS_UNREAD, floatingHistory.last().resultText)
                    assertEquals(2, gates.size)

                    // 2. Stale NONE (roundId=0 and older non-zero NONE), stale invalid non-empty rounds
                    //    (WINDOW_OR_ACCOUNT_SWITCHED, A11Y_DISABLED, anchorWindowId<=0), and stale UI clear
                    //    MUST NOT cancel round 2's timer, clear coordinator/UI, or hide floating hint.
                    assertFalse(
                        AgentRuntime.updateUnreadListEvidenceUiStateForRound(
                            expectedRoundId = first.roundId,
                            expectedRecordedAtMs = first.recordedAtMs,
                            state = AgentRuntime.UnreadListEvidenceUiState(),
                        )
                    )
                    assertFalse(
                        AgentRuntime.updateUnreadListEvidenceUiStateForRound(
                            expectedRoundId = 0L,
                            expectedRecordedAtMs = 0L,
                            state = AgentRuntime.UnreadListEvidenceUiState(),
                        )
                    )
                    val staleCandidates = listOf(
                        oldEmpty,
                        UnreadReconcileDiagState(kind = UnreadReconcileDiagKind.NONE, roundId = first.roundId),
                        UnreadReconcileDiagState(
                            kind = UnreadReconcileDiagKind.WINDOW_OR_ACCOUNT_SWITCHED,
                            roundId = first.roundId,
                            recordedAtMs = first.recordedAtMs,
                            expiresAtMs = first.expiresAtMs,
                        ),
                        UnreadReconcileDiagState(
                            kind = UnreadReconcileDiagKind.A11Y_DISABLED,
                            roundId = 0L,
                            recordedAtMs = first.recordedAtMs,
                            expiresAtMs = first.expiresAtMs,
                        ),
                        first.copy(anchorWindowId = -1),
                        first,
                    )
                    for (stale in staleCandidates) {
                        scheduler.onDiagObserved(stale)
                        coord.syncObservedDiagRound(stale)
                    }
                    coord.onBindingOrRoundInvalidatedForRound(first.roundId)
                    runtimeSync.onExpiredDiagCleared(first)

                    assertEquals(second, AgentRuntime.unreadReconcileDiag.value)
                    assertEquals(UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE, AgentRuntime.unreadListEvidenceUi.value.outcome)
                    assertEquals(second.roundId, coord.snapshotState().diagRoundId)
                    assertEquals(UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE, coord.snapshotState().outcome)
                    assertTrue(floatingHistory.last().visible)
                    assertEquals(WeChatListUnreadEvidenceAnalyzer.TEXT_RESULT_HAS_UNREAD, floatingHistory.last().resultText)

                    // 3. Round 2's own expiry still clears everything cleanly and produces monotonic NONE roundId!
                    fakeNow = second.expiresAtMs
                    gates.last().complete(Unit)
                    val clearedDiag = AgentRuntime.unreadReconcileDiag.value
                    assertEquals(UnreadReconcileDiagKind.NONE, clearedDiag.kind)
                    assertTrue("cleared NONE must advance monotonic roundId", clearedDiag.roundId > second.roundId)
                    assertEquals(UnreadListEvidenceOutcome.NONE, AgentRuntime.unreadListEvidenceUi.value.outcome)
                    assertEquals(UnreadListEvidenceOutcome.NONE, coord.snapshotState().outcome)
                    assertFalse(floatingHistory.last().visible)
                    assertEquals("", floatingHistory.last().resultText)

                    runtimeSync.stop()
                }

                // 4. Verify legitimate current-round invalidations (listener nodeCount>0, combine live window leave, a11y off)
                //    still cancel timer, clear coordinator, clear UI, and hide floating hint immediately.
                run {
                    var fakeNow = 1_200_000L
                    val a11yFlow = MutableStateFlow(true)
                    val gates = mutableListOf<CompletableDeferred<Unit>>()
                    val floatingHistory = mutableListOf<FloatingHintRecord>()
                    lateinit var runtimeSync: UnreadReconcileRuntimeSync
                    val coord = WeChatListUnreadEvidenceCoordinator(
                        scope = scope,
                        clockMs = { fakeNow },
                        minTapIntervalMs = 0L,
                        isAndroid14OrAbove = { true },
                        hasWindowScreenshotCapability = { true },
                        readEnvironmentSnapshot = {
                            makeEnv(AgentRuntime.resolveEffectiveUnreadReconcileDiag(true, fakeNow), fakeNow)
                        },
                        captureWindowTopBottom = { _, _ ->
                            WindowCaptureOutcome.Success(
                                CapturedWindowBands(
                                    widthPx = 1080,
                                    heightPx = 2376,
                                    bottomPixelReader = buildSyntheticBottomPixelReader(),
                                    topOcrBlocksProvider = { emptyList() },
                                    bottomOcrBlocksProvider = { emptyList() },
                                    release = {},
                                )
                            )
                        },
                        recognizeBandsAndAnalyze = { _ -> makeHasUnreadResult() },
                        onUiStateUpdated = { coordState -> runtimeSync.onCoordinatorUiStateUpdated(coordState) },
                    )
                    val scheduler = WeChatListUnreadEvidenceCoordinator.UnreadReconcileExpiryScheduler(
                        scope = scope,
                        clockMs = { fakeNow },
                        delayFn = {
                            val gate = CompletableDeferred<Unit>()
                            gates.add(gate)
                            gate.await()
                        },
                        pruneIfExpired = { expectedDiag, nowMs ->
                            AgentRuntime.pruneExpiredUnreadReconcileDiagIfMatching(expectedDiag, nowMs)
                        },
                        onExpiredCleared = {},
                        onExpiredDiagCleared = { expiredDiag -> runtimeSync.onExpiredDiagCleared(expiredDiag) },
                    )
                    runtimeSync = UnreadReconcileRuntimeSync(
                        scope = scope,
                        a11yConnectedFlow = a11yFlow,
                        coordinator = coord,
                        scheduler = scheduler,
                        publishFloatingHint = { visible, checking, _, resultText, seq ->
                            floatingHistory.add(FloatingHintRecord(visible, checking, resultText, seq))
                        },
                    )
                    runtimeSync.start()

                    // 4a) Listener path: nodeCount > 0 clears active round
                    val r1 = recordZeroChildAt(fakeNow)
                    assertTrue(coord.triggerFromUserClick(UserTapToken()))
                    assertEquals(UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE, AgentRuntime.unreadListEvidenceUi.value.outcome)
                    assertTrue(
                        AgentRuntime.recordUnreadReconcileObservation(
                            purpose = OBSERVE_PURPOSE_UNREAD_RECONCILE,
                            includeTree = true,
                            hasA11y = true,
                            obs = nonEmptyObs,
                            nowMs = fakeNow,
                        )
                    )
                    assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)
                    assertTrue(AgentRuntime.unreadReconcileDiag.value.roundId > r1.roundId)
                    assertEquals(UnreadListEvidenceOutcome.NONE, coord.snapshotState().outcome)
                    assertFalse(floatingHistory.last().visible)

                    // 4b) Combine path: leaving WeChat via onLiveWindowOrContentObserved clears active round
                    val r2 = recordZeroChildAt(fakeNow)
                    assertTrue(coord.triggerFromUserClick(UserTapToken()))
                    assertEquals(UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE, AgentRuntime.unreadListEvidenceUi.value.outcome)
                    AgentRuntime.onLiveWindowOrContentObserved(
                        pkg = "com.android.settings",
                        activity = ".Settings",
                        windowId = 99,
                        nodeCount = 5,
                        isWeChatAllowed = false,
                        isOwnApp = false,
                        nowMs = fakeNow,
                    )
                    assertEquals(UnreadReconcileDiagKind.NONE, AgentRuntime.unreadReconcileDiag.value.kind)
                    assertTrue(AgentRuntime.unreadReconcileDiag.value.roundId > r2.roundId)
                    assertEquals(UnreadListEvidenceOutcome.NONE, coord.snapshotState().outcome)
                    assertFalse(floatingHistory.last().visible)

                    // 4c) Current-round UI clear returns true and resets UI state cleanly
                    val r3 = recordZeroChildAt(fakeNow)
                    assertTrue(coord.triggerFromUserClick(UserTapToken()))
                    assertEquals(UnreadListEvidenceOutcome.HAS_UNREAD_EVIDENCE, AgentRuntime.unreadListEvidenceUi.value.outcome)
                    assertTrue(
                        AgentRuntime.updateUnreadListEvidenceUiStateForRound(
                            expectedRoundId = r3.roundId,
                            expectedRecordedAtMs = r3.recordedAtMs,
                            state = AgentRuntime.UnreadListEvidenceUiState(visible = true),
                        )
                    )
                    assertEquals(UnreadListEvidenceOutcome.NONE, AgentRuntime.unreadListEvidenceUi.value.outcome)
                    assertTrue(AgentRuntime.unreadListEvidenceUi.value.visible)

                    // 4d) A11y disconnect clears active round via combine
                    a11yFlow.value = false
                    assertEquals(UnreadListEvidenceOutcome.NONE, coord.snapshotState().outcome)
                    assertFalse(floatingHistory.last().visible)

                    runtimeSync.stop()
                }
            } finally {
                AgentRuntime.setUnreadReconcileRoundListener(null)
                AgentRuntime.setWechatManagedProfile(WeChatManagedProfileState())
                AgentRuntime.setWechatVerification(false, "")
                AgentRuntime.resetUnreadReconcileDiag()
                scope.cancel()
            }
        }
    }

    @Test
    fun testAwaitSingleWindowCropsCaptureRecyclesUndeliveredCropsOnceAcrossCancelRaces() {
        class QueuedTestDispatcher : CoroutineDispatcher() {
            private val queue = ArrayDeque<Runnable>()

            override fun dispatch(context: CoroutineContext, block: Runnable) {
                synchronized(queue) {
                    queue.addLast(block)
                }
            }

            fun pendingCount(): Int = synchronized(queue) { queue.size }

            fun runAll() {
                while (true) {
                    val next = synchronized(queue) {
                        if (queue.isEmpty()) null else queue.removeFirst()
                    } ?: break
                    next.run()
                }
            }
        }

        class FakeTwoCropResource {
            val topRecycleCount = AtomicInteger(0)
            val bottomRecycleCount = AtomicInteger(0)
            fun recycleBoth() {
                topRecycleCount.incrementAndGet()
                bottomRecycleCount.incrementAndGet()
            }
        }

        runBlocking {
            // 1. Cancellation BEFORE callback arrives -> callback later invokes onCancellation, recycling both crops once
            run {
                val dispatcher = QueuedTestDispatcher()
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                val crops = FakeTwoCropResource()
                var callback: ((Pair<UnreadListEvidenceReason?, FakeTwoCropResource?>) -> Unit)? = null
                var delivered: Pair<UnreadListEvidenceReason?, FakeTwoCropResource?>? = null
                var caughtCancel = false

                val job = scope.launch {
                    try {
                        delivered = AgentAccessibilityService.awaitSingleWindowCropsCapture(
                            recycleResource = { it.recycleBoth() },
                        ) { onOutcome ->
                            callback = onOutcome
                        }
                    } catch (_: CancellationException) {
                        caughtCancel = true
                    }
                }

                dispatcher.runAll()
                assertTrue(callback != null)
                assertTrue(job.isActive)

                job.cancel()
                dispatcher.runAll()
                job.join()
                assertTrue(caughtCancel)
                assertEquals(null, delivered)
                assertEquals(0, crops.topRecycleCount.get())
                assertEquals(0, crops.bottomRecycleCount.get())

                callback!!.invoke(null to crops)
                callback!!.invoke(null to crops)
                assertEquals(1, crops.topRecycleCount.get())
                assertEquals(1, crops.bottomRecycleCount.get())
                scope.cancel()
            }

            // 2. Cancellation AFTER cont.resume while active, BEFORE dispatcher delivers -> onCancellation recycles once
            run {
                val dispatcher = QueuedTestDispatcher()
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                val crops = FakeTwoCropResource()
                var callback: ((Pair<UnreadListEvidenceReason?, FakeTwoCropResource?>) -> Unit)? = null
                var delivered: Pair<UnreadListEvidenceReason?, FakeTwoCropResource?>? = null
                var caughtCancel = false

                val job = scope.launch {
                    try {
                        delivered = AgentAccessibilityService.awaitSingleWindowCropsCapture(
                            recycleResource = { it.recycleBoth() },
                        ) { onOutcome ->
                            callback = onOutcome
                        }
                    } catch (_: CancellationException) {
                        caughtCancel = true
                    }
                }

                dispatcher.runAll()
                assertTrue(job.isActive)
                assertEquals(0, dispatcher.pendingCount())

                // Callback resumes continuation while active; resumed dispatch is queued on dispatcher
                callback!!.invoke(null to crops)
                assertEquals(1, dispatcher.pendingCount())
                assertEquals(null, delivered)
                assertEquals(0, crops.topRecycleCount.get())
                assertEquals(0, crops.bottomRecycleCount.get())

                // Round is cancelled before dispatcher runs the queued delivery
                job.cancel()
                dispatcher.runAll()
                job.join()

                assertTrue(caughtCancel)
                assertEquals(null, delivered)
                assertEquals(1, crops.topRecycleCount.get())
                assertEquals(1, crops.bottomRecycleCount.get())
                scope.cancel()
            }

            // 2b. Coordinator integration: round cancelled between cont.resume and dispatcher delivery never loses crops
            run {
                val dispatcher = QueuedTestDispatcher()
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                val crops = FakeTwoCropResource()
                var callback: ((Pair<UnreadListEvidenceReason?, FakeTwoCropResource?>) -> Unit)? = null
                val analyzerInvocations = AtomicInteger(0)

                val coord = WeChatListUnreadEvidenceCoordinator(
                    scope = scope,
                    clockMs = { 100_000L },
                    minTapIntervalMs = 0L,
                    isAndroid14OrAbove = { true },
                    hasWindowScreenshotCapability = { true },
                    readEnvironmentSnapshot = { baseEnv(nowMs = 100_000L) },
                    captureWindowTopBottom = { _, _ ->
                        val (err, res) = AgentAccessibilityService.awaitSingleWindowCropsCapture(
                            recycleResource = { it.recycleBoth() },
                        ) { onOutcome ->
                            callback = onOutcome
                        }
                        if (err != null || res == null) {
                            res?.recycleBoth()
                            WindowCaptureOutcome.Failure(err ?: UnreadListEvidenceReason.SCREENSHOT_UNAVAILABLE)
                        } else {
                            val lease = WeChatListUnreadEvidenceCoordinator.BitmapResourceLease {
                                res.recycleBoth()
                            }
                            WindowCaptureOutcome.Success(
                                CapturedWindowBands(
                                    widthPx = 1080,
                                    heightPx = 2400,
                                    bottomPixelReader = { _, _ -> 0 },
                                    topOcrBlocksProvider = { emptyList() },
                                    bottomOcrBlocksProvider = { emptyList() },
                                    release = { lease.release() },
                                )
                            )
                        }
                    },
                    recognizeBandsAndAnalyze = { _ ->
                        analyzerInvocations.incrementAndGet()
                        WeChatListUnreadEvidenceAnalyzer.analyze(
                            widthPx = 1080,
                            heightPx = 2400,
                            topOcrBlocks = emptyList(),
                            bottomOcrBlocks = defaultBottomTabBlocks(),
                            bottomPixelReader = buildSyntheticBottomPixelReader(includeBadgePill = false),
                        )
                    },
                    onUiStateUpdated = {},
                )

                assertTrue(coord.triggerFromUserClick(UserTapToken()))
                dispatcher.runAll()
                assertTrue(callback != null)

                // Callback resumes continuation while coordinator round is still active
                callback!!.invoke(null to crops)
                assertEquals(1, dispatcher.pendingCount())
                assertEquals(0, crops.topRecycleCount.get())

                // Coordinator cancels in-flight round before dispatcher delivers crops
                coord.onBindingOrRoundInvalidated()
                dispatcher.runAll()

                assertEquals(0, analyzerInvocations.get())
                assertEquals(1, crops.topRecycleCount.get())
                assertEquals(1, crops.bottomRecycleCount.get())
                scope.cancel()
            }

            // 3. Successful delivery preserves normal outcome and BitmapResourceLease single-release semantics
            run {
                val dispatcher = QueuedTestDispatcher()
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                val crops = FakeTwoCropResource()
                var callback: ((Pair<UnreadListEvidenceReason?, FakeTwoCropResource?>) -> Unit)? = null
                var delivered: Pair<UnreadListEvidenceReason?, FakeTwoCropResource?>? = null

                val job = scope.launch {
                    delivered = AgentAccessibilityService.awaitSingleWindowCropsCapture(
                        recycleResource = { it.recycleBoth() },
                    ) { onOutcome ->
                        callback = onOutcome
                    }
                }

                dispatcher.runAll()
                callback!!.invoke(null to crops)
                dispatcher.runAll()
                job.join()

                assertEquals(null, delivered?.first)
                assertEquals(crops, delivered?.second)
                assertEquals(0, crops.topRecycleCount.get())
                assertEquals(0, crops.bottomRecycleCount.get())

                val lease = WeChatListUnreadEvidenceCoordinator.BitmapResourceLease {
                    delivered!!.second!!.recycleBoth()
                }
                assertTrue(lease.tryRetain())
                lease.release() // owner release deferred while reader holds lease
                assertEquals(0, crops.topRecycleCount.get())
                lease.release() // reader release -> recycled strictly once
                lease.release() // duplicate release -> no-op
                assertEquals(1, crops.topRecycleCount.get())
                assertEquals(1, crops.bottomRecycleCount.get())
                scope.cancel()
            }

            // 4. Failure without resources (onFailure, cancel-on-null, sync throw, callback-then-throw)
            run {
                val dispatcher = QueuedTestDispatcher()
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                val noResourceRecycleCalls = AtomicInteger(0)

                // 4a. Normal failure outcome (null crops)
                var cb1: ((Pair<UnreadListEvidenceReason?, FakeTwoCropResource?>) -> Unit)? = null
                var res1: Pair<UnreadListEvidenceReason?, FakeTwoCropResource?>? = null
                val j1 = scope.launch {
                    res1 = AgentAccessibilityService.awaitSingleWindowCropsCapture(
                        recycleResource = { noResourceRecycleCalls.incrementAndGet() },
                    ) { cb1 = it }
                }
                dispatcher.runAll()
                cb1!!.invoke(UnreadListEvidenceReason.CAPTURE_REJECTED to null)
                dispatcher.runAll()
                j1.join()
                assertEquals(UnreadListEvidenceReason.CAPTURE_REJECTED, res1?.first)
                assertEquals(null, res1?.second)
                assertEquals(0, noResourceRecycleCalls.get())

                // 4b. Failure outcome cancelled after resume (null crops)
                var cb2: ((Pair<UnreadListEvidenceReason?, FakeTwoCropResource?>) -> Unit)? = null
                var res2: Pair<UnreadListEvidenceReason?, FakeTwoCropResource?>? = null
                var cancel2 = false
                val j2 = scope.launch {
                    try {
                        res2 = AgentAccessibilityService.awaitSingleWindowCropsCapture(
                            recycleResource = { noResourceRecycleCalls.incrementAndGet() },
                        ) { cb2 = it }
                    } catch (_: CancellationException) {
                        cancel2 = true
                    }
                }
                dispatcher.runAll()
                cb2!!.invoke(UnreadListEvidenceReason.SCREENSHOT_UNAVAILABLE to null)
                j2.cancel()
                dispatcher.runAll()
                j2.join()
                assertTrue(cancel2)
                assertEquals(null, res2)
                assertEquals(0, noResourceRecycleCalls.get())

                // 4c. Synchronous exception before callback
                var res3: Pair<UnreadListEvidenceReason?, FakeTwoCropResource?>? = null
                val j3 = scope.launch {
                    res3 = AgentAccessibilityService.awaitSingleWindowCropsCapture(
                        recycleResource = { noResourceRecycleCalls.incrementAndGet() },
                    ) {
                        throw SecurityException("boom")
                    }
                }
                dispatcher.runAll()
                j3.join()
                assertEquals(UnreadListEvidenceReason.SCREENSHOT_UNAVAILABLE, res3?.first)
                assertEquals(null, res3?.second)
                assertEquals(0, noResourceRecycleCalls.get())

                // 4d. Callback invokes resume with resource synchronously and then throws -> no Already-resumed crash, delivers cleanly
                val crops4d = FakeTwoCropResource()
                var res4d: Pair<UnreadListEvidenceReason?, FakeTwoCropResource?>? = null
                val j4 = scope.launch {
                    res4d = AgentAccessibilityService.awaitSingleWindowCropsCapture(
                        recycleResource = { it.recycleBoth() },
                    ) { onOutcome ->
                        onOutcome(null to crops4d)
                        throw IllegalStateException("post-callback throw")
                    }
                }
                dispatcher.runAll()
                j4.join()
                assertEquals(null, res4d?.first)
                assertEquals(crops4d, res4d?.second)
                assertEquals(0, crops4d.topRecycleCount.get())
                res4d!!.second!!.recycleBoth()
                assertEquals(1, crops4d.topRecycleCount.get())
                assertEquals(1, crops4d.bottomRecycleCount.get())

                scope.cancel()
            }
        }
    }
}
