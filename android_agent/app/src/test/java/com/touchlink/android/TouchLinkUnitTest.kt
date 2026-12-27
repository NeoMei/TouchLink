package com.touchlink.android

import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.ObserveTreeDiagStage
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.a11y.UiTreeExtractDiagStats
import com.touchlink.android.a11y.UiTreeExtractor
import com.touchlink.android.a11y.UiTreeSnapshot
import com.touchlink.android.exec.ExecPolicy
import com.touchlink.android.exec.HumanizeMode
import com.touchlink.android.exec.Humanizer
import com.touchlink.android.exec.ListReader
import com.touchlink.android.exec.SafetyGate
import com.touchlink.android.wechat.GuardDecision
import com.touchlink.android.wechat.WECHAT_PACKAGE
import com.touchlink.android.wechat.WeChatGuardEngine
import com.touchlink.android.wechat.WeChatIsolationConfig
import com.touchlink.android.wechat.WeChatWindowSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class TouchLinkUnitTest {

    @Test
    fun minimumJerkIsMonotonicAndSmoothAtEndpoints() {
        assertEquals(0.0, Humanizer.minimumJerk(0.0), 1e-9)
        assertEquals(0.5, Humanizer.minimumJerk(0.5), 1e-9)
        assertEquals(1.0, Humanizer.minimumJerk(1.0), 1e-9)
        var prev = -1.0
        for (i in 0..20) {
            val v = Humanizer.minimumJerk(i / 20.0)
            assertTrue("Expected monotonic progression at step $i", v >= prev)
            prev = v
        }
        // Slow start & slow end compared to mid-swipe
        val dStart = Humanizer.minimumJerk(0.1) - Humanizer.minimumJerk(0.0)
        val dMid = Humanizer.minimumJerk(0.55) - Humanizer.minimumJerk(0.45)
        val dEnd = Humanizer.minimumJerk(1.0) - Humanizer.minimumJerk(0.9)
        assertTrue(dMid > dStart * 3.0)
        assertTrue(dMid > dEnd * 3.0)
    }

    @Test
    fun trajectorySynthesisIsMonotonicBoundedAndSupportsPreciseStop() {
        Humanizer.resetSession(Random(42))
        val pts = Humanizer.synthesizeSwipeTrajectory(
            x1 = 500, y1 = 800, x2 = 500, y2 = 200,
            requestedMs = 400L, mode = HumanizeMode.STEALTH,
            segments = 8, preciseEndStop = true,
        )
        // start + 8 segments + precise dwell + finger up = 11 points
        assertEquals(11, pts.size)
        assertTrue(pts.first().down)
        assertFalse(pts.last().down)
        // Precise dwell point repeats destination coordinates (>=180ms zero-fling dwell) before lift
        assertEquals(pts[pts.size - 3].x, pts[pts.size - 2].x)
        assertEquals(pts[pts.size - 3].y, pts[pts.size - 2].y)
        assertTrue(pts[pts.size - 2].tMs - pts[pts.size - 3].tMs >= 180L)

        for (i in 1 until pts.size) {
            assertTrue(pts[i].tMs >= pts[i - 1].tMs)
            assertTrue(pts[i].x in 0..1000)
            assertTrue(pts[i].y in 0..1000)
        }
    }

    @Test
    fun uiDiffDetectsAddedRemovedAndUnchangedStates() {
        val n1 = UiNodeSummary(1, "TextView", "", "首页", "", intArrayOf(0, 0, 100, 100), listOf("clickable"))
        val n2 = UiNodeSummary(2, "TextView", "", "消息", "", intArrayOf(100, 0, 200, 100), listOf("clickable"))
        val n3 = UiNodeSummary(3, "TextView", "", "提交成功", "", intArrayOf(100, 200, 400, 300), emptyList())

        val s1 = UiTreeSnapshot(100L, "com.demo", "Main", 1080, 2400, "hash1", listOf(n1, n2), snapshotId = "snap_1")
        val s1Same = UiTreeSnapshot(200L, "com.demo", "Main", 1080, 2400, "hash1", listOf(n1, n2), snapshotId = "snap_2")
        val s2 = UiTreeSnapshot(300L, "com.demo", "Detail", 1080, 2400, "hash2", listOf(n1, n3), snapshotId = "snap_3")

        val noChange = UiTreeExtractor.computeUiDiff(s1, s1Same)
        assertNotNull(noChange)
        assertFalse(noChange!!.getBoolean("changed"))

        val diff = UiTreeExtractor.computeUiDiff(s1, s2)
        assertNotNull(diff)
        assertTrue(diff!!.getBoolean("changed"))
        assertEquals("提交成功", diff.getJSONArray("added").getString(0))
        assertEquals("消息", diff.getJSONArray("removed").getString(0))
    }

    @Test
    fun execPolicyParsesSnapshotIdIdempotentAndExpect() {
        val raw = JSONObject(
            """
            {
              "executor": "auto",
              "fallback": "esp32",
              "snapshot_id": "snap_19",
              "idempotent": false,
              "deadline_ms": 25000,
              "expect": {"type": "node_appears", "selector": {"text": "已发送"}, "timeout_ms": 3000}
            }
            """.trimIndent()
        )
        val policy = ExecPolicy.fromJson(raw)
        assertEquals("snap_19", policy.snapshotId)
        assertFalse(policy.idempotent)
        assertEquals(25000L, policy.deadlineMs)
        assertNotNull(policy.expect)
        assertEquals("node_appears", policy.expect!!.getString("type"))
    }

    @Test
    fun wechatEditableInputPreservesRawWhitespaceFlagsAndSerializationPassthrough() {
        assertTrue(UiTreeExtractor.shouldReportShowingHint(WECHAT_PACKAGE, isEditable = true, isShowingHintText = true, sdkInt = 26))
        assertTrue(UiTreeExtractor.shouldReportShowingHint("$WECHAT_PACKAGE:tools", isEditable = true, isShowingHintText = true, sdkInt = 29))
        assertFalse(UiTreeExtractor.shouldReportShowingHint(WECHAT_PACKAGE, isEditable = true, isShowingHintText = true, sdkInt = 25))
        assertFalse(UiTreeExtractor.shouldReportShowingHint(WECHAT_PACKAGE, isEditable = false, isShowingHintText = true, sdkInt = 29))
        assertFalse(UiTreeExtractor.shouldReportShowingHint(WECHAT_PACKAGE, isEditable = true, isShowingHintText = false, sdkInt = 29))
        assertFalse(UiTreeExtractor.shouldReportShowingHint("com.android.settings", isEditable = true, isShowingHintText = true, sdkInt = 29))

        val rawWhitespace = " \n "
        val rawSurrounding = "  草稿  "
        val raw240 = "测".repeat(239) + " "
        val raw241 = " " + "测".repeat(240)
        assertEquals(rawWhitespace, UiTreeExtractor.extractNodeRawText(rawWhitespace, isEditable = true))
        assertEquals(rawSurrounding, UiTreeExtractor.extractNodeRawText(rawSurrounding, isEditable = true))
        assertEquals(raw240, UiTreeExtractor.boundNodeText(UiTreeExtractor.extractNodeRawText(raw240, isEditable = true), isPassword = false, maskPasswords = true, preserveFullText = false))
        assertEquals(" " + "测".repeat(239), UiTreeExtractor.boundNodeText(UiTreeExtractor.extractNodeRawText(raw241, isEditable = true), isPassword = false, maskPasswords = true, preserveFullText = false))
        assertEquals("***", UiTreeExtractor.boundNodeText(UiTreeExtractor.extractNodeRawText("   ", isEditable = true), isPassword = true, maskPasswords = true, preserveFullText = false))
        assertEquals("", UiTreeExtractor.boundNodeText(UiTreeExtractor.extractNodeRawText("", isEditable = true), isPassword = true, maskPasswords = true, preserveFullText = false))
        assertEquals("发送", UiTreeExtractor.extractNodeRawText("  发送  ", isEditable = false))
        assertEquals("", UiTreeExtractor.extractNodeRawText(rawWhitespace, isEditable = false))

        val snap = UiTreeSnapshot(
            tsMs = 1000L,
            pkg = WECHAT_PACKAGE,
            activity = ".ui.LauncherUI",
            screenW = 1080,
            screenH = 2400,
            treeHash = "hash_input",
            nodes = listOf(
                UiNodeSummary(1, "EditText", "", rawWhitespace, "", intArrayOf(120, 880, 760, 960), listOf("editable"), hint = "输入消息"),
                UiNodeSummary(2, "EditText", "", "输入消息", "", intArrayOf(120, 880, 760, 960), listOf("editable", "showing_hint"), hint = "输入消息"),
                UiNodeSummary(3, "Button", "", "发送", "", intArrayOf(800, 880, 960, 960), listOf("clickable")),
            ),
            snapshotId = "snap_input_1",
        )
        val rawEnvelope = snap.toJson()
        val guard = WeChatGuardEngine(WeChatIsolationConfig(boundWechatId = "wxid_cs_1"))
        val filtered = guard.applyDecisionToObservation(
            decision = GuardDecision(
                allowed = true,
                source = WeChatWindowSource.PRIMARY_VERIFIED,
                activeCloneSlot = "primary",
                observedWechatId = "wxid_cs_1",
                inAppAccountVerified = true,
            ),
            rawEnvelope = rawEnvelope,
            rawScreenshotB64 = null,
        )
        val outNodes = filtered.envelope.getJSONArray("nodes")
        assertEquals(3, outNodes.length())
        assertEquals(rawWhitespace, outNodes.getJSONObject(0).getString("text"))
        assertEquals(listOf("editable"), List(outNodes.getJSONObject(0).getJSONArray("flags").length()) { outNodes.getJSONObject(0).getJSONArray("flags").getString(it) })
        assertEquals("输入消息", outNodes.getJSONObject(1).getString("text"))
        assertEquals(listOf("editable", "showing_hint"), List(outNodes.getJSONObject(1).getJSONArray("flags").length()) { outNodes.getJSONObject(1).getJSONArray("flags").getString(it) })
        assertEquals("发送", outNodes.getJSONObject(2).getString("text"))
    }

    @Test
    fun imeOcclusionPreservesFullScreenAndTallImeSafetyWhileClassifyingAbnormalBounds() {
        val fullScreenIme = intArrayOf(0, 0, 1000, 1000)
        val topAnchoredIme = intArrayOf(0, 60, 1000, 990)
        val realKeyboard = intArrayOf(0, 560, 1000, 1000)

        // Abnormal full-screen / top-anchored IME bounds MUST still keep unfocused covered nodes occluded
        assertTrue(UiTreeExtractor.isAbnormalImeBounds(true, fullScreenIme))
        assertTrue(UiTreeExtractor.isAbnormalImeBounds(true, topAnchoredIme))
        assertFalse(UiTreeExtractor.isAbnormalImeBounds(true, realKeyboard))
        assertFalse(UiTreeExtractor.isAbnormalImeBounds(false, fullScreenIme))

        assertTrue(UiTreeExtractor.isNodeOccludedByIme(920, isFocused = false, imeVisible = true, imeBounds = fullScreenIme))
        assertTrue(UiTreeExtractor.isNodeOccludedByIme(450, isFocused = false, imeVisible = true, imeBounds = fullScreenIme))
        assertTrue(UiTreeExtractor.isNodeOccludedByIme(620, isFocused = false, imeVisible = true, imeBounds = topAnchoredIme))
        assertFalse(UiTreeExtractor.isNodeOccludedByIme(450, isFocused = true, imeVisible = true, imeBounds = fullScreenIme))
        assertFalse(UiTreeExtractor.isNodeOccludedByIme(450, isFocused = false, imeVisible = false, imeBounds = fullScreenIme))

        // Real bottom keyboard (e.g. y=560..1000) occludes unfocused bottom nodes while keeping top/mid nodes
        assertTrue(UiTreeExtractor.isNodeOccludedByIme(620, isFocused = false, imeVisible = true, imeBounds = realKeyboard))
        assertFalse(UiTreeExtractor.isNodeOccludedByIme(620, isFocused = true, imeVisible = true, imeBounds = realKeyboard))
        assertFalse(UiTreeExtractor.isNodeOccludedByIme(540, isFocused = false, imeVisible = true, imeBounds = realKeyboard))
    }

    @Test
    fun staleEmptyRootRecoveryRequiresExactSameSinglePositiveWeChatWindowAndRefreshedActiveRoot() {
        fun check(
            singleWindowPkg: String = WECHAT_PACKAGE,
            primaryRootPkg: String = WECHAT_PACKAGE,
            primaryRootChildCount: Int = 0,
            singleWindowId: Int = 41,
            primaryRootWindowId: Int = 41,
            activeRootPkg: String = WECHAT_PACKAGE,
            activeRootWindowId: Int = 41,
            activeRootChildCount: Int = 6,
            activeRootRefreshed: Boolean = true,
            isFocusedOrActive: Boolean = true,
            visibleWindowCount: Int = 1,
            appWindowCount: Int = 1,
            hasCloneOrUncertainIdentity: Boolean = false,
            isOccluded: Boolean = false,
        ): Boolean = AgentAccessibilityService.shouldRecoverStaleEmptyRoot(
            singleWindowPkg = singleWindowPkg,
            primaryRootPkg = primaryRootPkg,
            primaryRootChildCount = primaryRootChildCount,
            singleWindowId = singleWindowId,
            primaryRootWindowId = primaryRootWindowId,
            activeRootPkg = activeRootPkg,
            activeRootWindowId = activeRootWindowId,
            activeRootChildCount = activeRootChildCount,
            activeRootRefreshed = activeRootRefreshed,
            isFocusedOrActive = isFocusedOrActive,
            visibleWindowCount = visibleWindowCount,
            appWindowCount = appWindowCount,
            hasCloneOrUncertainIdentity = hasCloneOrUncertainIdentity,
            isOccluded = isOccluded,
        )

        // Positive: single unobstructed non-clone focused WeChat window, refreshed active root, exact positive IDs
        assertTrue(check())

        // Non-empty primary root -> no swap needed
        assertFalse(check(primaryRootChildCount = 3))

        // Invalid / non-positive window IDs must NEVER match or bypass identity checks
        val invalidIdPairs = listOf(
            41 to -1,
            -1 to 41,
            -1 to -1,
            0 to 41,
            41 to 0,
            0 to 0,
        )
        for ((singleId, activeId) in invalidIdPairs) {
            assertFalse(check(singleWindowId = singleId, primaryRootWindowId = singleId, activeRootWindowId = activeId))
            assertFalse(check(singleWindowId = singleId, primaryRootWindowId = activeId, activeRootWindowId = activeId))
        }
        assertFalse(check(primaryRootWindowId = -1))
        assertFalse(check(primaryRootWindowId = 0))
        assertFalse(check(primaryRootWindowId = 42))

        // Mismatched windowId or package, non-WeChat, failed refresh, unfocused, occluded, multi-window, clone, empty active
        assertFalse(check(singleWindowId = 41, activeRootWindowId = 42))
        assertFalse(check(activeRootPkg = "com.android.settings"))
        assertFalse(check(primaryRootPkg = "com.android.settings"))
        assertFalse(check(singleWindowPkg = "com.android.settings", primaryRootPkg = "com.android.settings", activeRootPkg = "com.android.settings"))
        assertFalse(check(activeRootRefreshed = false))
        assertFalse(check(isFocusedOrActive = false))
        assertFalse(check(visibleWindowCount = 2))
        assertFalse(check(appWindowCount = 2))
        assertFalse(check(hasCloneOrUncertainIdentity = true))
        assertFalse(check(isOccluded = true))
        assertFalse(check(activeRootChildCount = 0))
    }

    @Test
    fun safetyGateBlocksPasswordManagersPaymentsAndDisguisesWithToctou() {
        // Password manager & dangerous URI schemes are hard-blocked even in OFF mode
        assertFalse(
            SafetyGate.evaluate(
                JSONObject().put("type", "open_app").put("package", "com.x8bit.bitwarden"),
                snapshot = null,
                mode = SafetyGate.Mode.OFF,
            ).allowed
        )
        assertFalse(
            SafetyGate.evaluate(
                JSONObject().put("type", "open_uri").put("uri", "javascript:alert(1)"),
                snapshot = null,
                mode = SafetyGate.Mode.OFF,
            ).allowed
        )

        val cashierSnap = UiTreeSnapshot(
            tsMs = 500L,
            pkg = "com.taobao.taobao",
            activity = "OrderConfirmActivity",
            screenW = 1080,
            screenH = 2400,
            treeHash = "hash_pay_42",
            nodes = listOf(
                UiNodeSummary(1, "Button", "btn_pay", "立即免密支付 ¥59.9", "", intArrayOf(100, 820, 900, 920), listOf("clickable")),
                UiNodeSummary(2, "TextView", "pay_method", "支付方式", "", intArrayOf(80, 420, 920, 500), listOf("clickable")),
                UiNodeSummary(3, "Button", "ok_btn", "确认", "", intArrayOf(560, 700, 880, 780), listOf("clickable")),
                UiNodeSummary(4, "TextView", "", "应付金额：$19.99", "", intArrayOf(80, 700, 420, 780), emptyList()),
            ),
            snapshotId = "snap_cashier",
        )

        assertFalse(SafetyGate.evaluate(JSONObject("""{"type":"click_node","selector":{"node_id":1}}"""), cashierSnap).allowed)
        assertTrue(SafetyGate.evaluate(JSONObject("""{"type":"click_node","selector":{"node_id":2}}"""), cashierSnap).allowed)
        assertFalse(SafetyGate.evaluate(JSONObject("""{"type":"click_node","selector":{"node_id":3}}"""), cashierSnap).allowed)
        // Disguised short-swipe over payment button
        assertFalse(SafetyGate.evaluate(JSONObject("""{"type":"swipe_coord","x1":490,"y1":860,"x2":505,"y2":870}"""), cashierSnap).allowed)
        // TOCTOU approval hash check
        assertFalse(
            SafetyGate.evaluate(
                JSONObject("""{"type":"click_node","selector":{"node_id":1}}"""),
                cashierSnap,
                approvalTreeHash = "wrong_hash",
            ).allowed
        )
        assertTrue(
            SafetyGate.evaluate(
                JSONObject("""{"type":"click_node","selector":{"node_id":1}}"""),
                cashierSnap,
                approvalTreeHash = "hash_pay_42",
            ).allowed
        )

        val (masked, didMask) = SafetyGate.maskSensitiveOtpText("【支付宝】您的验证码为 384920，5分钟内有效")
        assertTrue(didMask)
        assertFalse(masked.contains("384920"))
    }

    @Test
    fun listReaderClustersRowsAndSkipsFixedHeaderFooterBars() {
        val snap = UiTreeSnapshot(
            tsMs = 1000L,
            pkg = "com.sankuai.meituan",
            activity = "ShopActivity",
            screenW = 1080,
            screenH = 2400,
            treeHash = "hash_shop",
            nodes = listOf(
                UiNodeSummary(1, "TextView", "", "店铺顶部导航", "", intArrayOf(100, 30, 600, 80), emptyList()),
                UiNodeSummary(2, "TextView", "", "生椰拿铁", "", intArrayOf(280, 240, 560, 280), listOf("clickable")),
                UiNodeSummary(3, "TextView", "", "¥14.9", "", intArrayOf(720, 244, 880, 282), listOf("clickable"), src = "ocr"),
                UiNodeSummary(4, "TextView", "", "丝绒美式", "", intArrayOf(280, 420, 560, 460), listOf("clickable")),
                UiNodeSummary(5, "TextView", "", "去结算", "", intArrayOf(700, 930, 950, 980), listOf("clickable")),
            ),
            snapshotId = "snap_shop_1",
        )
        val rows = ListReader.extractRowsFromSnapshot(snap, minY = 95, maxY = 905)
        assertEquals(2, rows.size)
        assertEquals("生椰拿铁 | ¥14.9", rows[0].getString("text"))
        assertEquals("ocr", rows[0].getString("src"))
        assertEquals("丝绒美式", rows[1].getString("text"))
    }
}
