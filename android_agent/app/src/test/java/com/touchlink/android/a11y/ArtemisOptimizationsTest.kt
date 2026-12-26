package com.touchlink.android.a11y

import com.touchlink.android.exec.ExecPolicy
import com.touchlink.android.exec.HumanizeMode
import com.touchlink.android.exec.PreExecutionSafetyNet
import com.touchlink.android.exec.SafetyNetVerdict
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtemisOptimizationsTest {

    @Test
    fun `OcrTreeFuser filters status bar, IME keys, and low-value noise while keeping CJK single chars`() {
        assertTrue(OcrTreeFuser.isLowValueOcrText("|"))
        assertTrue(OcrTreeFuser.isLowValueOcrText("[Icon]"))
        assertTrue(OcrTreeFuser.isLowValueOcrText("..."))
        assertFalse(OcrTreeFuser.isLowValueOcrText("我"))
        assertFalse(OcrTreeFuser.isLowValueOcrText("8"))

        val baseSnap = UiTreeSnapshot(
            tsMs = 1000L,
            pkg = "com.demo.shop",
            activity = "MainActivity",
            screenW = 1080,
            screenH = 2400,
            treeHash = "h0",
            nodes = emptyList(),
            imeVisible = true,
            imeBounds = intArrayOf(0, 620, 1000, 1000),
            snapshotId = "snap_1",
        )

        val ocrs = listOf(
            // Status bar time (centerY = 18 < 40) -> filtered out
            OcrTextBox("10:15 5G", intArrayOf(30, 8, 200, 28)),
            // Active IME keyboard key (centerY = 780 inside imeBounds) -> filtered out
            OcrTextBox("空格", intArrayOf(350, 750, 650, 810)),
            // Valid custom-drawn Canvas button in app viewport -> kept as virtual OCR node
            OcrTextBox("立即", intArrayOf(680, 520, 760, 570)),
            OcrTextBox("抢购", intArrayOf(768, 520, 850, 570)),
        )

        val fused = OcrTreeFuser.fuse(baseSnap, ocrs)
        assertEquals(1, fused.nodes.size)
        val btn = fused.nodes.single()
        assertEquals("立即抢购", btn.text)
        assertEquals("ocr", btn.src)
        assertTrue(btn.flags.contains("clickable"))
        assertTrue(OcrTreeFuser.matchesSelectorOnSummary(btn, NodeSelector(textContains = "抢购")))
    }

    @Test
    fun `OcrTreeFuser excludes giant containers, backfills unlabeled icons, and synthesizes virtual nodes`() {
        val giantRoot = UiNodeSummary(
            id = 1,
            cls = "FrameLayout",
            res = "root_container",
            text = "",
            desc = "",
            bounds = intArrayOf(0, 40, 1000, 960), // 92% screen area -> giant node excluded
            flags = emptyList(),
        )
        val unlabeledIconBtn = UiNodeSummary(
            id = 2,
            cls = "View",
            res = "tab_coupon",
            text = "",
            desc = "",
            bounds = intArrayOf(80, 200, 260, 320), // Small clickable custom view
            flags = listOf("clickable"),
        )
        val existingLabeledBtn = UiNodeSummary(
            id = 3,
            cls = "TextView",
            res = "tv_title",
            text = "会员中心",
            desc = "",
            bounds = intArrayOf(360, 80, 640, 140),
            flags = listOf("clickable"),
        )

        val baseSnap = UiTreeSnapshot(
            tsMs = 1000L,
            pkg = "com.demo.flutterapp",
            activity = "FlutterActivity",
            screenW = 1080,
            screenH = 2400,
            treeHash = "base_hash",
            nodes = listOf(giantRoot, unlabeledIconBtn, existingLabeledBtn),
            snapshotId = "snap_2",
        )

        val ocrs = listOf(
            // Two stacked lines inside unlabeledIconBtn -> line-grouped & backfilled into #2
            OcrTextBox("领券", intArrayOf(110, 215, 230, 255)),
            OcrTextBox("中心", intArrayOf(110, 265, 230, 305)),
            // Duplicate of existingLabeledBtn -> not duplicated as virtual node
            OcrTextBox("会员中心", intArrayOf(365, 84, 635, 136)),
            // Pure Canvas button not covered by any small A11y node (only by giantRoot) -> virtual node
            OcrTextBox("签到领积分", intArrayOf(700, 220, 920, 300)),
        )

        val fused = OcrTreeFuser.fuse(baseSnap, ocrs)
        val backfilled = fused.nodes.firstOrNull { it.res == "tab_coupon" }
        assertNotNull(backfilled)
        assertEquals("领券 中心", backfilled!!.text)
        assertEquals("a11y+ocr", backfilled.src)

        val virtualCanvasBtn = fused.nodes.firstOrNull { it.text == "签到领积分" }
        assertNotNull(virtualCanvasBtn)
        assertEquals("ocr", virtualCanvasBtn!!.src)
        assertTrue(virtualCanvasBtn.isInteractive())

        // Duplicate "会员中心" must not create a second OCR duplicate node
        assertEquals(1, fused.nodes.count { it.text == "会员中心" })
    }

    @Test
    fun `OcrTreeFuser prevents background text outside modal dialog from leaking into dialog layer`() {
        val dialogBox = UiNodeSummary(
            id = 1,
            cls = "LinearLayout",
            res = "permission_dialog",
            text = "允许访问位置信息？",
            desc = "",
            bounds = intArrayOf(120, 360, 880, 640),
            flags = emptyList(),
            win = "dialog",
        )
        val dialogUnlabeledConfirm = UiNodeSummary(
            id = 2,
            cls = "ImageView",
            res = "btn_allow",
            text = "",
            desc = "",
            bounds = intArrayOf(540, 540, 820, 610),
            flags = listOf("clickable"),
            win = "dialog",
        )
        val snap = UiTreeSnapshot(
            tsMs = 1000L,
            pkg = "com.demo.app",
            activity = "HomeActivity",
            screenW = 1080,
            screenH = 2400,
            treeHash = "dlg_hash",
            nodes = listOf(dialogBox, dialogUnlabeledConfirm),
            snapshotId = "snap_dlg",
        )

        val ocrs = listOf(
            OcrTextBox("仅在使用中允许", intArrayOf(555, 552, 805, 598)),
            // Background page button outside dialog bounds -> must be ignored!
            OcrTextBox("立即支付999元", intArrayOf(200, 860, 800, 940)),
        )

        val fused = OcrTreeFuser.fuse(snap, ocrs)
        assertEquals("仅在使用中允许", fused.nodes.first { it.res == "btn_allow" }.text)
        assertFalse(fused.nodes.any { it.text.contains("立即支付") })
    }

    @Test
    fun `PreExecutionSafetyNet self-heals shifted target coordinates when layout drifts`() {
        val refSnap = UiTreeSnapshot(
            tsMs = 1000L,
            pkg = "com.demo.mall",
            activity = "CheckoutActivity",
            screenW = 1080,
            screenH = 2400,
            treeHash = "hash_before_banner",
            snapshotId = "s_before",
            nodes = listOf(
                UiNodeSummary(
                    id = 4,
                    cls = "Button",
                    res = "com.demo.mall:id/btn_confirm",
                    text = "提交订单",
                    desc = "",
                    bounds = intArrayOf(620, 360, 940, 440), // Center = (780, 400)
                    flags = listOf("clickable"),
                )
            ),
        )

        // While LLM was thinking, a banner pushed "提交订单" down by +240 norm units to y=[600..680]
        val liveSnap = UiTreeSnapshot(
            tsMs = 2400L,
            pkg = "com.demo.mall",
            activity = "CheckoutActivity",
            screenW = 1080,
            screenH = 2400,
            treeHash = "hash_after_banner",
            snapshotId = "s_live",
            nodes = listOf(
                UiNodeSummary(
                    id = 1,
                    cls = "ImageView",
                    res = "promo_banner",
                    text = "限时满减活动",
                    desc = "",
                    bounds = intArrayOf(40, 200, 960, 460), // Occupies old (780, 400)!
                    flags = listOf("clickable"),
                ),
                UiNodeSummary(
                    id = 9,
                    cls = "Button",
                    res = "com.demo.mall:id/btn_confirm",
                    text = "提交订单",
                    desc = "",
                    bounds = intArrayOf(620, 600, 940, 680), // Shifted center = (780, 640)
                    flags = listOf("clickable"),
                ),
            ),
        )

        val action = JSONObject()
            .put("type", "click_node")
            .put("x", 780)
            .put("y", 400)
            .put("selector", JSONObject().put("node_id", 4).put("text", "提交订单"))

        val policy = ExecPolicy(snapshotId = "s_before", safetyNet = true, humanize = HumanizeMode.OFF)
        assertTrue(PreExecutionSafetyNet.shouldValidate(action, policy))

        val verdict = PreExecutionSafetyNet.evaluate(action, refSnap, liveSnap, HumanizeMode.OFF)
        assertTrue(verdict is SafetyNetVerdict.Pass)
        val pass = verdict as SafetyNetVerdict.Pass
        assertTrue(pass.wasShifted)
        assertNotNull(pass.healedCenter)
        assertTrue(pass.healedCenter!!.first in 620..940)
        assertTrue(pass.healedCenter!!.second in 600..680)
        assertFalse(pass.action.optJSONObject("selector")!!.has("node_id"))
        assertEquals("提交订单", pass.action.optJSONObject("selector")!!.optString("text"))
    }

    @Test
    fun `PreExecutionSafetyNet intercepts unexpected modal dialog occlusion and disappeared controls while allowing surface taps`() {
        val refSnap = UiTreeSnapshot(
            tsMs = 1000L,
            pkg = "com.demo.video",
            activity = "PlayerActivity",
            screenW = 1080,
            screenH = 2400,
            treeHash = "h_ref",
            snapshotId = "s_ref",
            nodes = listOf(
                UiNodeSummary(
                    id = 2,
                    cls = "Button",
                    res = "btn_like",
                    text = "点赞",
                    desc = "",
                    bounds = intArrayOf(840, 500, 960, 600),
                    flags = listOf("clickable"),
                )
            ),
        )

        // Case 1: Pure coordinate surface tap on video center (500, 300) passes when no dialog blocks it
        val liveChangedSurfaceSnap = refSnap.copy(treeHash = "h_frame2")
        val surfaceTap = JSONObject().put("type", "tap_coord").put("x", 500).put("y", 300)
        val surfaceVerdict = PreExecutionSafetyNet.evaluate(surfaceTap, refSnap, liveChangedSurfaceSnap, HumanizeMode.OFF)
        assertTrue(surfaceVerdict is SafetyNetVerdict.Pass)

        // Case 2: Unexpected popup dialog covers (500, 300) -> intercepted as SAFETY_NET_OCCUPIED
        val liveWithPopup = refSnap.copy(
            treeHash = "h_popup",
            nodes = refSnap.nodes + UiNodeSummary(
                id = 3,
                cls = "FrameLayout",
                res = "ad_popup",
                text = "青少年模式提醒",
                desc = "",
                bounds = intArrayOf(150, 220, 850, 720),
                flags = listOf("clickable"),
                win = "dialog",
            ),
        )
        val popupVerdict = PreExecutionSafetyNet.evaluate(surfaceTap, refSnap, liveWithPopup, HumanizeMode.OFF)
        assertTrue(popupVerdict is SafetyNetVerdict.Intercepted)
        assertEquals("SAFETY_NET_OCCUPIED", (popupVerdict as SafetyNetVerdict.Intercepted).errorCode)

        // Case 3: Target control #2 ("点赞") disappeared completely on new page -> intercepted as SAFETY_NET_DISAPPEARED
        val liveWithoutLike = UiTreeSnapshot(
            tsMs = 2000L,
            pkg = "com.demo.video",
            activity = "FeedActivity",
            screenW = 1080,
            screenH = 2400,
            treeHash = "h_other",
            nodes = listOf(
                UiNodeSummary(
                    id = 1,
                    cls = "TextView",
                    res = "tv_empty",
                    text = "网络已断开",
                    desc = "",
                    bounds = intArrayOf(300, 460, 700, 540),
                    flags = emptyList(),
                )
            ),
        )
        val clickLike = JSONObject()
            .put("type", "click_node")
            .put("x", 900)
            .put("y", 550)
            .put("selector", JSONObject().put("node_id", 2).put("text", "点赞"))
        val goneVerdict = PreExecutionSafetyNet.evaluate(clickLike, refSnap, liveWithoutLike, HumanizeMode.OFF)
        assertTrue(goneVerdict is SafetyNetVerdict.Intercepted)
        assertEquals("SAFETY_NET_DISAPPEARED", (goneVerdict as SafetyNetVerdict.Intercepted).errorCode)
    }
}
