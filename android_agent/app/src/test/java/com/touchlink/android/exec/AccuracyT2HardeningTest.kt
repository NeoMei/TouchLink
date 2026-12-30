package com.touchlink.android.exec

import com.touchlink.android.a11y.EventDrivenTreeCache
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.a11y.UiTreeSnapshot
import com.touchlink.android.wechat.WECHAT_PACKAGE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccuracyT2HardeningTest {

    // ==================== TL-08: Event-Driven Short-TTL A11y Tree Cache ====================

    @Test
    fun `EventDrivenTreeCache hits when static, invalidates on mutation or TTL, and always bypasses forceFresh and WeChat`() {
        val cache = EventDrivenTreeCache(ttlMs = 1200L)
        val demoSnap = UiTreeSnapshot(
            tsMs = 10_000L,
            pkg = "com.demo.shop",
            activity = "HomeActivity",
            screenW = 1080,
            screenH = 2400,
            treeHash = "h_demo",
            nodes = listOf(UiNodeSummary(1, "TextView", "", "首页", "", intArrayOf(0, 0, 200, 80), emptyList())),
            snapshotId = "snap_demo",
        )

        val epoch0 = cache.currentEpoch()
        cache.put(demoSnap, epochBeforeCapture = epoch0, nowMs = 10_000L, maxNodes = 140, maskPasswords = true)

        // 1. Fresh static read within TTL -> HIT
        val hit = cache.getIfFresh(nowMs = 10_500L, maxNodes = 120, maskPasswords = true, forceFresh = false)
        assertNotNull(hit)
        assertEquals("snap_demo", hit!!.snapshotId)

        // 2. forceFresh = true (SafetyGate / PreExecutionSafetyNet / post-action verify) -> ALWAYS bypass
        assertNull(cache.getIfFresh(nowMs = 10_500L, maxNodes = 120, maskPasswords = true, forceFresh = true))

        // 3. Requesting more nodes than cached -> bypass
        assertNull(cache.getIfFresh(nowMs = 10_500L, maxNodes = 180, maskPasswords = true, forceFresh = false))

        // 4. Past TTL (> 1200ms) -> expired
        assertNull(cache.getIfFresh(nowMs = 11_300L, maxNodes = 120, maskPasswords = true, forceFresh = false))

        // 5. Any accessibility mutation event immediately invalidates cache
        cache.markMutated()
        assertNull(cache.getIfFresh(nowMs = 10_500L, maxNodes = 120, maskPasswords = true, forceFresh = false))

        // 6. Mid-traversal mutation prevents stale snapshot from entering cache
        val epochBefore = cache.currentEpoch()
        cache.markMutated()
        cache.put(demoSnap, epochBeforeCapture = epochBefore, nowMs = 12_000L, maxNodes = 140, maskPasswords = true)
        assertNull(cache.getIfFresh(nowMs = 12_100L, maxNodes = 120, maskPasswords = true, forceFresh = false))

        // 7. WeChat snapshots are NEVER cached
        val wxSnap = demoSnap.copy(pkg = WECHAT_PACKAGE, snapshotId = "snap_wx")
        val wxEpoch = cache.currentEpoch()
        cache.put(wxSnap, epochBeforeCapture = wxEpoch, nowMs = 13_000L, maxNodes = 140, maskPasswords = true)
        assertNull(cache.getIfFresh(nowMs = 13_100L, maxNodes = 120, maskPasswords = true, forceFresh = false))
    }

    // ==================== TL-09: Bounded 20-Step Sanitized Diagnostics Ring ====================

    @Test
    fun `ActionDiagnosticsRing enforces capacity 20 and redacts OTP and quoted input text`() {
        assertEquals("", ActionDiagnosticsRing.sanitizeDetail("Snapshot node #1 (private label)"))
        assertEquals("", ActionDiagnosticsRing.sanitizeDetail("https://example.org/private"))
        assertTrue(runCatching { ActionDiagnosticsRing(21) }.isFailure)
        val ring = ActionDiagnosticsRing(capacity = 20)
        for (i in 1..25) {
            ring.record(
                actionType = "click_node",
                result = ExecResult(
                    ok = i % 2 == 0,
                    executorActual = if (i % 3 == 0) "esp32" else "a11y",
                    errorCode = if (i % 2 == 0) null else "STALE_REF",
                    detail = "step=$i 验证码 849201 text=\"secret_draft_$i\"",
                    latencyMs = (20 + i).toLong(),
                    resolvedCenterNorm = 500 to 600,
                ),
                tsMs = 1000L + i,
                frameAgeMs = 350L,
            )
        }

        val items = ring.snapshot()
        assertEquals(20, items.size)
        // Oldest 5 (1..5) evicted -> first entry is step=6, last is step=25
        assertTrue(items.first().detail.startsWith("step=6"))
        assertTrue(items.last().detail.startsWith("step=25"))
        // OTP and quoted text must be redacted
        assertFalse(items.last().detail.contains("849201"))
        assertFalse(items.last().detail.contains("secret_draft_25"))
        assertTrue(items.last().detail.contains("text=***"))

        val payload = ring.toJsonPayload()
        assertEquals(true, payload.optBoolean("ok"))
        assertEquals(20, payload.optInt("count"))
        assertEquals(20, payload.optJSONArray("entries")?.length())

        ring.clear()
        assertEquals(0, ring.snapshot().size)
    }
}
