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
        assertEquals(5, nodes.length())
        val texts = (0 until nodes.length()).map { nodes.getJSONObject(it).getString("text") }
        assertEquals(listOf("微信", "微信", "通讯录", "发现", "我"), texts)
        for (i in 0 until nodes.length()) {
            val o = nodes.getJSONObject(i)
            assertFalse(o.optBoolean("selected", false))
            val flags = o.optJSONArray("flags")
            if (flags != null) {
                for (j in 0 until flags.length()) assertFalse(flags.getString(j).contains("selected", true))
            }
            assertFalse("${o.getString("text")} ${o.getString("desc")}".contains("未读"))
            val b = o.getJSONArray("bounds")
            assertEquals(4, b.length())
            assertTrue(b.getInt(2) > b.getInt(0))
            assertTrue(b.getInt(3) > b.getInt(1))
        }
        val bottomTopPx = nodes.getJSONObject(1).getJSONArray("bounds").getInt(1)
        assertTrue(bottomTopPx > 2100)
    }

    @Test
    fun `header with unread count and split header suffix are both accepted without unread labels`() = runBlocking {
        val withCount = runResolve(topBlocks = listOf(block("微信(12)", 38, 52, 250, 92)))
        assertNotNull(withCount)
        assertTrue(withCount!!.getJSONObject(0).getString("text").startsWith("微信"))

        val split = runResolve(topBlocks = listOf(block("微信", 38, 52, 175, 92), block("(3)", 182, 54, 250, 90)))
        assertNotNull(split)
        assertEquals(5, split!!.length())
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
        assertEquals(nodes.length(), env.getInt("node_count"))
        assertEquals(nodes.length(), env.getJSONArray("nodes").length())
        assertEquals("neomei", env.getString("logged_in_wechat_id"))
        assertEquals("primary_verified", env.getString("wechat_window_source"))
        assertTrue(env.isNull("screenshot_b64"))
    }
}
