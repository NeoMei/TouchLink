package com.touchlink.android.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatAccRiskGuardTest {

    private fun node(
        bounds: IntArray = intArrayOf(40, 100, 960, 180),
        text: String = "",
        desc: String = "",
        res: String = "",
        flags: List<String> = listOf("clickable"),
    ) = WeChatAccRiskGuard.NodeSample(bounds, text, desc, res, flags)

    @Test
    fun formAZeroChildEmptyShellRootIsClassified() {
        val sample = WeChatAccRiskGuard.TreeSample(
            pkg = WECHAT_PACKAGE,
            windowCount = 1,
            extractorBlocked = false,
            nodes = emptyList(),
            rootZeroChildCount = 1,
            rootVisitedCount = 1,
        )
        assertEquals(WeChatAccRiskGuard.TreeHealth.EMPTY_SHELL_ROOT, WeChatAccRiskGuard.classifyTree(sample))
    }

    @Test
    fun multiWindowOrNonWeChatNeverFlaggedAsEmptyShell() {
        val multi = WeChatAccRiskGuard.TreeSample(
            pkg = WECHAT_PACKAGE,
            windowCount = 2,
            extractorBlocked = true,
            nodes = emptyList(),
            rootZeroChildCount = 1,
        )
        assertEquals(WeChatAccRiskGuard.TreeHealth.NOT_APPLICABLE, WeChatAccRiskGuard.classifyTree(multi))

        val otherPkg = WeChatAccRiskGuard.TreeSample(
            pkg = "com.android.systemui",
            windowCount = 1,
            extractorBlocked = false,
            nodes = emptyList(),
        )
        assertEquals(WeChatAccRiskGuard.TreeHealth.NOT_APPLICABLE, WeChatAccRiskGuard.classifyTree(otherPkg))
    }

    @Test
    fun formBTextClearedWithIntactBoundsIsDistinguishedFromHealthy() {
        val clearedNodes = (0 until 12).map { i ->
            node(
                bounds = intArrayOf(40, 200 + i * 60, 960, 250 + i * 60),
                text = if (i == 0) "微信" else "",
            )
        }
        val cleared = WeChatAccRiskGuard.TreeSample(WECHAT_PACKAGE, 1, false, clearedNodes)
        assertEquals(WeChatAccRiskGuard.TreeHealth.TEXT_CLEARED, WeChatAccRiskGuard.classifyTree(cleared))

        val healthyNodes = (0 until 12).map { i ->
            node(
                bounds = intArrayOf(40, 200 + i * 60, 960, 250 + i * 60),
                text = "联系人$i",
            )
        }
        val healthy = WeChatAccRiskGuard.TreeSample(WECHAT_PACKAGE, 1, false, healthyNodes)
        assertEquals(WeChatAccRiskGuard.TreeHealth.HEALTHY, WeChatAccRiskGuard.classifyTree(healthy))
    }

    @Test
    fun formCRepeatedFakeLabelsAreFlaggedAsSuspected() {
        val nodes = (0 until 6).map { i ->
            node(
                bounds = intArrayOf(40, 200 + i * 80, 960, 270 + i * 80),
                text = "这是一条被随机替换过来的聊天消息内容",
                flags = listOf("clickable"),
            )
        }
        val sample = WeChatAccRiskGuard.TreeSample(WECHAT_PACKAGE, 1, false, nodes)
        assertEquals(WeChatAccRiskGuard.TreeHealth.SUSPECTED_FAKE_TEXT, WeChatAccRiskGuard.classifyTree(sample))
    }

    @Test
    fun nodeTextCrossCheckFlagsMismatchOnlyWhenEnoughOverlapsExist() {
        val nodes = (0 until 8).map { i ->
            intArrayOf(50, 200 + i * 100, 500, 260 + i * 100) to "按钮文字${i}号"
        }
        val mismatchingOcr = (0 until 8).map { i ->
            intArrayOf(50, 200 + i * 100, 500, 260 + i * 100) to "完全不同的联系人昵称$i"
        }
        assertTrue(WeChatAccRiskGuard.isNodeTextInconsistentWithOcr(nodes, mismatchingOcr))

        val matchingOcr = nodes.map { it }
        assertFalse(WeChatAccRiskGuard.isNodeTextInconsistentWithOcr(nodes, matchingOcr))

        // Fewer than minOverlaps -> conservative false
        assertFalse(WeChatAccRiskGuard.isNodeTextInconsistentWithOcr(nodes.take(2), mismatchingOcr.take(2)))
    }

    @Test
    fun nearBlackPixelDetectionRejectsOnlyUniformDarkFrames() {
        val black = IntArray(64 * 64) { 0xFF000000.toInt() }
        assertTrue(WeChatAccRiskGuard.isNearBlackPixelArray(black, 64, 64, stride = 1))

        val white = IntArray(64 * 64) { 0xFFFFFFFF.toInt() }
        assertFalse(WeChatAccRiskGuard.isNearBlackPixelArray(white, 64, 64, stride = 1))

        // Dark chat with bright green bubbles: low-ish average is not pure uniform black.
        val bubbles = IntArray(64 * 64) { idx -> if (idx % 7 == 0) 0xFF95EC69.toInt() else 0xFF111111.toInt() }
        assertFalse(WeChatAccRiskGuard.isNearBlackPixelArray(bubbles, 64, 64, stride = 1))
    }

    @Test
    fun safeTapPointAndBackoffDelaysAreSane() {
        assertEquals(500 to 300, WeChatAccRiskGuard.safeTapPointNorm(intArrayOf(200, 250, 800, 350)))
        assertNull(WeChatAccRiskGuard.safeTapPointNorm(intArrayOf(0, 0, 0, 0)))
        assertNull(WeChatAccRiskGuard.safeTapPointNorm(intArrayOf(10, 20)))
        val delays = WeChatAccRiskGuard.cacheWindowBackoffDelaysMs()
        assertEquals(2, delays.size)
        assertTrue(delays.all { it in 5_200L..5_900L })
    }
}
