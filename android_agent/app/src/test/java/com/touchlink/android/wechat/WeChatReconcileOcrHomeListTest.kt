package com.touchlink.android.wechat

import com.touchlink.android.a11y.UiNodeSummary
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class WeChatReconcileOcrHomeListTest {

    private fun block(text: String, x1: Int, y1: Int, x2: Int, y2: Int, conf: Float = 0.96f) = OcrLineBlock(
        text = text,
        boundsNorm = intArrayOf(x1, y1, x2, y2),
        confidence = conf,
    )

    private fun bottomTabs() = listOf(
        block("微信", 70, 948, 190, 982),
        block("通讯录", 310, 948, 445, 982),
        block("发现", 580, 948, 670, 982),
        block("我", 880, 948, 940, 982),
    )

    private fun bottomReaderWithGreenTab0(px: Int, py: Int): Int {
        val cx0 = (130 * 1080) / 1000
        return if (py in 2130..2200 && px in (cx0 - 40)..(cx0 + 40)) 0xFF07C160.toInt() else 0xFFFFFFFF.toInt()
    }

    private val primaryWin = VisibleWindowMeta(
        pkg = WECHAT_PACKAGE,
        windowTitle = "微信",
        windowId = 42,
        isFocused = true,
        isActive = true,
        rootReadable = true,
    )

    private val primaryGuard = GuardDecision(
        allowed = true,
        source = WeChatWindowSource.PRIMARY_VERIFIED,
        activeCloneSlot = WeChatSlot.PRIMARY.wire,
        observedWechatId = "neomei",
        observedWechatName = "梅雪峰",
        inAppAccountVerified = true,
    )

    private suspend fun runResolve(
        purpose: String = OBSERVE_PURPOSE_UNREAD_RECONCILE,
        includeTree: Boolean = true,
        includeScreenshot: Boolean = false,
        currentNodeCount: Int = 0,
        imeVisible: Boolean = false,
        screenUnlocked: Boolean = true,
        hasA11y: Boolean = true,
        pkg: String = WECHAT_PACKAGE,
        activity: String = "com.tencent.mm.ui.LauncherUI",
        guard: GuardDecision = primaryGuard,
        boundId: String = "neomei",
        slot: String = "primary",
        switched: Boolean = false,
        cloneActive: Boolean = false,
        consentOrContinuity: Boolean = false,
        wins: List<VisibleWindowMeta> = listOf(primaryWin),
        winId: Int = 42,
        topBlocks: List<OcrLineBlock> = listOf(block("微信", 38, 52, 175, 92)),
        bottomBlocks: List<OcrLineBlock> = bottomTabs(),
        bottomReader: (Int, Int) -> Int = ::bottomReaderWithGreenTab0,
        postShotOk: Boolean = true,
        onRelease: () -> Unit = {},
    ) = WeChatReconcileOcrHomeList.resolveStructuralNodes(
        purpose = purpose,
        includeTree = includeTree,
        includeScreenshot = includeScreenshot,
        currentNodeCount = currentNodeCount,
        imeVisible = imeVisible,
        screenUnlocked = screenUnlocked,
        hasA11y = hasA11y,
        pkg = pkg,
        activity = activity,
        guardDecision = guard,
        expectedBoundWechatId = boundId,
        cloneSlotWire = slot,
        inAppAccountSwitched = switched,
        cloneOrChooserActive = cloneActive,
        hasOcrConsentOrContinuity = consentOrContinuity,
        visibleWindows = wins,
        expectedWindowId = winId,
        loadProbe = { id ->
            WeChatReconcileOcrHomeList.WindowProbe(
                windowId = id,
                windowTitle = "微信",
                activity = activity,
                imeVisible = false,
                hasFocusedEditable = false,
                unexpectedOverlay = false,
                fullWidthPx = 1080,
                fullHeightPx = 2376,
                bottomPixelReader = bottomReader,
                topOcr = { topBlocks },
                bottomOcr = { bottomBlocks },
                release = onRelease,
            ) to "ok"
        },
        postShotCheck = { _, _ -> postShotOk },
    )

    @Test
    fun `plain header home list without unread produces only safe landmark nodes`() = runBlocking {
        val arr = runResolve()
        assertNotNull(arr)
        val nodes = arr!!
        assertEquals(5, nodes.size)
        val texts = nodes.map { it.text }
        assertEquals(listOf("微信", "微信", "通讯录", "发现", "我"), texts)
        for (n in nodes) {
            assertFalse(n.flags.any { it.contains("selected", true) })
            assertFalse("${n.text} ${n.desc}".contains("未读"))
            assertEquals(4, n.bounds.size)
            assertTrue(n.bounds[2] > n.bounds[0])
            assertTrue(n.bounds[3] > n.bounds[1])
            assertTrue(n.bounds[3] <= 1000)
        }
        assertTrue(nodes[1].bounds[1] in 880..1000)
        assertTrue(WeChatReconcileOcrHomeList.hasBottomHomeTabNodes(JSONObject().apply { WeChatReconcileOcrHomeList.annotateEnvelopeIfNeeded(this, nodes) }.getJSONArray("nodes")))
    }

    @Test
    fun `header with unread count and split header suffix are both accepted without unread labels`() = runBlocking {
        val withCount = runResolve(topBlocks = listOf(block("微信(12)", 38, 52, 250, 92)))
        assertNotNull(withCount)
        assertTrue(withCount!![0].text.startsWith("微信"))

        val split = runResolve(topBlocks = listOf(block("微信", 38, 52, 175, 92), block("(3)", 182, 54, 250, 90)))
        assertNotNull(split)
        assertEquals(5, split!!.size)
    }

    @Test
    fun `wrong pages and overlays are rejected`() = runBlocking {
        assertNull(runResolve(topBlocks = listOf(block("我", 38, 52, 110, 92))))
        assertNull(runResolve(topBlocks = listOf(block("通讯录", 38, 52, 220, 92))))
        assertNull(runResolve(topBlocks = listOf(block("发现", 38, 52, 175, 92))))
        assertNull(runResolve(topBlocks = listOf(block("库克", 420, 52, 620, 92))))
        assertNull(runResolve(topBlocks = emptyList()))
        // Even if the header OCR misses and only a chat row remains in body bands, bottom-only cannot pass.
        assertNull(runResolve(topBlocks = listOf(block("微信", 38, 52, 175, 92, conf = 0.2f))))
        assertNull(runResolve(bottomBlocks = bottomTabs() + block("选择分身", 100, 960, 400, 990)))
        assertNull(runResolve(bottomBlocks = bottomTabs().dropLast(1)))
        assertNull(runResolve(bottomBlocks = bottomTabs() + block("微信", 75, 948, 195, 982)))
    }

    @Test
    fun `unselected wechat tab green pixel check rejects non-selected list tabs`() = runBlocking {
        assertNull(runResolve(bottomReader = { _, _ -> 0xFFFFFFFF.toInt() }))
        val wrongGreen = { px: Int, py: Int ->
            val cx2 = (625 * 1080) / 1000
            if (py in 2130..2200 && px in (cx2 - 40)..(cx2 + 40)) 0xFF07C160.toInt() else 0xFFFFFFFF.toInt()
        }
        assertNull(runResolve(bottomReader = wrongGreen))
    }

    @Test
    fun `environment and guard invariants block OCR capture and release probe`() = runBlocking {
        val releaseCount = AtomicInteger(0)
        val onRel = { releaseCount.incrementAndGet(); Unit }

        assertNull(runResolve(purpose = "", onRelease = onRel))
        assertNull(runResolve(purpose = "manual", onRelease = onRel))
        assertNull(runResolve(includeTree = false, onRelease = onRel))
        assertNull(runResolve(includeScreenshot = true, onRelease = onRel))
        assertNull(runResolve(currentNodeCount = 3, onRelease = onRel))
        assertNull(runResolve(imeVisible = true, onRelease = onRel))
        assertNull(runResolve(screenUnlocked = false, onRelease = onRel))
        assertNull(runResolve(hasA11y = false, onRelease = onRel))
        assertNull(runResolve(pkg = "com.android.settings", onRelease = onRel))
        assertNull(runResolve(activity = "com.tencent.mm.ui.account.LoginUI", onRelease = onRel))
        assertNull(runResolve(guard = primaryGuard.copy(allowed = false), onRelease = onRel))
        assertNull(runResolve(guard = primaryGuard.copy(source = WeChatWindowSource.UNKNOWN), onRelease = onRel))
        assertNull(runResolve(guard = primaryGuard.copy(inAppAccountVerified = false), onRelease = onRel))
        assertNull(runResolve(guard = primaryGuard.copy(observedWechatId = ""), onRelease = onRel))
        assertNull(runResolve(guard = primaryGuard.copy(observedWechatId = "other_wxid"), onRelease = onRel))
        assertNull(runResolve(boundId = "", onRelease = onRel))
        assertNull(runResolve(slot = "clone", onRelease = onRel))
        assertNull(runResolve(switched = true, onRelease = onRel))
        assertNull(runResolve(cloneActive = true, onRelease = onRel))
        assertNull(runResolve(consentOrContinuity = true, onRelease = onRel))
        assertNull(runResolve(wins = emptyList(), onRelease = onRel))
        assertNull(runResolve(wins = listOf(primaryWin, primaryWin.copy(windowId = 99)), onRelease = onRel))
        assertNull(runResolve(wins = listOf(primaryWin.copy(isFocused = false)), onRelease = onRel))
        assertNull(runResolve(wins = listOf(primaryWin.copy(windowTitle = "微信分身")), onRelease = onRel))
        assertNull(runResolve(winId = -1, onRelease = onRel))
        assertEquals(0, releaseCount.get())

        // Post-shot context mismatch must release bitmaps and return null.
        assertNull(runResolve(postShotOk = false, onRelease = onRel))
        assertEquals(1, releaseCount.get())
    }

    @Test
    fun `post shot mismatch releases resources exactly once and annotate only updates nodes`() = runBlocking {
        var released = 0
        val ok = runResolve(onRelease = { released++ })
        assertNotNull(ok)
        assertEquals(1, released)

        val env = JSONObject()
            .put("pkg", WECHAT_PACKAGE)
            .put("wechat_window_source", "primary_verified")
            .put("logged_in_wechat_id", "neomei")
            .put("screenshot_b64", JSONObject.NULL)
            .put("nodes", org.json.JSONArray())
            .put("node_count", 0)
        val nodes = ok!!
        WeChatReconcileOcrHomeList.annotateEnvelopeIfNeeded(env, nodes)
        assertEquals(nodes.size, env.getInt("node_count"))
        assertEquals(nodes.size, env.getJSONArray("nodes").length())
        assertEquals("neomei", env.getString("logged_in_wechat_id"))
        assertEquals("primary_verified", env.getString("wechat_window_source"))
        assertTrue(env.isNull("screenshot_b64"))
    }

    @Test
    fun `accepts adjacent fragment split for Faxi`() {
        val bottom = listOf(
            block("微信", 96, 957, 152, 970),
            block("通讯录", 327, 957, 423, 970),
            block("发", 597, 957, 622, 970, conf = 0.82f),
            OcrLineBlock("现", intArrayOf(625, 958, 650, 970), confidence = 0.664f, secondaryText = "现", secondaryConfidence = 0.91f),
            block("我", 861, 957, 887, 970, conf = 0.88f),
        )
        val (ok, nodes) = WeChatReconcileOcrHomeList.matchHomeListNodes(
            fullWidthPx = 1080,
            fullHeightPx = 2376,
            topOcrBlocks = listOf(block("微信(5)", 430, 68, 566, 89, conf = 0.85f)),
            bottomOcrBlocks = bottom,
            bottomPixelReader = ::bottomReaderWithGreenTab0,
        )
        assertTrue(ok)
        assertEquals(5, nodes.size)
        assertEquals("发现", nodes[3].text)
    }

    @Test
    fun `accepts low mlkit confidence corroborated by high secondary confidence`() {
        val top = OcrLineBlock(
            text = "微信(5)",
            boundsNorm = intArrayOf(430, 68, 566, 89),
            confidence = 0.629f,
            secondaryText = "微信(5)",
            secondaryConfidence = 0.94f,
        )
        val bottom = listOf(
            block("微信", 96, 957, 152, 970, conf = 0.76f),
            OcrLineBlock("LO", intArrayOf(330, 957, 350, 970), confidence = 0.52f, secondaryText = "通讯录", secondaryConfidence = 0.92f),
            block("发", 597, 957, 622, 970, conf = 0.82f),
            OcrLineBlock("x", intArrayOf(625, 958, 650, 970), confidence = 0.4f, secondaryText = "现", secondaryConfidence = 0.91f),
            block("我", 861, 957, 887, 970, conf = 0.88f),
        )
        val (ok, nodes) = WeChatReconcileOcrHomeList.matchHomeListNodes(
            fullWidthPx = 1080,
            fullHeightPx = 2376,
            topOcrBlocks = listOf(top),
            bottomOcrBlocks = bottom,
            bottomPixelReader = ::bottomReaderWithGreenTab0,
        )
        assertTrue(ok)
        assertEquals(5, nodes.size)
        assertEquals("通讯录", nodes[2].text)
    }

    @Test
    fun `still rejects wrong slot position even if text matches`() {
        val bottom = listOf(
            block("微信", 96, 957, 152, 970),
            block("通讯录", 580, 948, 670, 982),
            block("发现", 327, 957, 423, 970),
            block("我", 861, 957, 887, 970),
        )
        val (ok, _) = WeChatReconcileOcrHomeList.matchHomeListNodes(
            fullWidthPx = 1080,
            fullHeightPx = 2376,
            topOcrBlocks = listOf(block("微信(5)", 430, 68, 566, 89)),
            bottomOcrBlocks = bottom,
            bottomPixelReader = ::bottomReaderWithGreenTab0,
        )
        assertFalse(ok)
    }

    @Test
    fun `hasBottomHomeTabNodes detects missing tab and accepts complete bottom bar`() {
        val full = bottomTabs().mapIndexed { i, b ->
            org.json.JSONObject().put("text", b.text).put("bounds", org.json.JSONArray().apply { b.boundsNorm.forEach { v -> put(v) } })
        }
        val arr = org.json.JSONArray()
        full.forEach { arr.put(it) }
        assertTrue(WeChatReconcileOcrHomeList.hasBottomHomeTabNodes(arr))
        assertFalse(WeChatReconcileOcrHomeList.hasBottomHomeTabNodes(org.json.JSONArray().put(full[0])))
    }
}
