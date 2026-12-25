package com.touchlink.android.a11y

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImeCommitPolicyTest {
    @Test
    fun retryAllowedOnlyWhenNothingWasCommittedOrInvoked() {
        assertTrue(ImeCommitPolicy.shouldRetryImeCommit(commitInvoked = false, committed = false, verifiedBySurrounding = false))
        assertFalse(ImeCommitPolicy.shouldRetryImeCommit(commitInvoked = true, committed = false, verifiedBySurrounding = false))
        assertFalse(ImeCommitPolicy.shouldRetryImeCommit(commitInvoked = true, committed = true, verifiedBySurrounding = false))
        assertFalse(ImeCommitPolicy.shouldRetryImeCommit(commitInvoked = false, committed = true, verifiedBySurrounding = false))
        assertFalse(ImeCommitPolicy.shouldRetryImeCommit(commitInvoked = false, committed = false, verifiedBySurrounding = true))
        assertFalse(ImeCommitPolicy.shouldRetryImeCommit(commitInvoked = true, committed = true, verifiedBySurrounding = true))
    }

    @Test
    fun exactSelectionEndUsesRealDocumentLengthsWithoutOvershoot() {
        assertEquals(1, ImeCommitPolicy.exactSelectionEnd(0, 0))
        assertEquals(12, ImeCommitPolicy.exactSelectionEnd(5, 7))
        assertEquals(3, ImeCommitPolicy.exactSelectionEnd(3, 0))
        assertEquals(2, ImeCommitPolicy.exactSelectionEnd(-4, 2))
    }

    @Test
    fun exactTextChecksRejectSubstringAndPrefixOnlyMatches() {
        assertTrue(ImeCommitPolicy.isExactCommittedText("你好酷客", "你好酷客"))
        assertFalse(ImeCommitPolicy.isExactCommittedText("前缀你好酷客", "你好酷客"))
        assertFalse(ImeCommitPolicy.isExactCommittedText("你好", "你好酷客"))
        assertFalse(ImeCommitPolicy.isExactCommittedText(null, "你好"))

        assertTrue(ImeCommitPolicy.nodeTextMatchesExact("测试微信号123", "测试微信号123"))
        assertFalse(ImeCommitPolicy.nodeTextMatchesExact("测试微信号1234", "测试微信号123"))
        assertFalse(ImeCommitPolicy.nodeTextMatchesExact("测试微信号", "测试微信号123"))

        assertTrue(ImeCommitPolicy.surroundingTextMatchesExact("quukk2026", 10, "quukk2026", true))
        assertFalse(ImeCommitPolicy.surroundingTextMatchesExact("搜索quukk2026", 11, "quukk2026", true))
        assertFalse(ImeCommitPolicy.surroundingTextMatchesExact("quukk", 5, "quukk2026", true))
        assertFalse(ImeCommitPolicy.surroundingTextMatchesExact("quukk2026", 10, "quukk2026", false))
    }

    @Test
    fun defaultInputConnectionSurroundingWithOffsetMinusOneIsAccepted() {
        // Default InputConnection.getSurroundingText: offset = -1, selectionStart relative to text
        val reply = "你好，酷客！我是梅雪峰客服，很高兴为你服务。请问有什么可以帮你的？"
        val slice = ImeCommitPolicy.parseSurroundingSlice(reply, offset = -1, selectionStart = reply.length)
        assertTrue(ImeCommitPolicy.isExactSurroundingMatch(slice, reply))
        assertEquals(reply, slice?.leftOfCaret)
        assertEquals("", slice?.rightOfCaret)

        // Empty editor
        val empty = ImeCommitPolicy.parseSurroundingSlice("", offset = -1, selectionStart = 0)
        assertTrue(ImeCommitPolicy.isExactSurroundingMatch(empty, reply).not())
        assertEquals("", empty?.leftOfCaret)
        assertEquals("", empty?.rightOfCaret)
    }

    @Test
    fun surroundingSliceRejectsLeftoverPrefixSuffixAndTruncation() {
        val reply = "你好酷客"
        val prefixLeftover = ImeCommitPolicy.parseSurroundingSlice("草稿" + reply, offset = -1, selectionStart = 2 + reply.length)
        assertFalse(ImeCommitPolicy.isExactSurroundingMatch(prefixLeftover, reply))

        val suffixLeftover = ImeCommitPolicy.parseSurroundingSlice(reply + "尾巴", offset = -1, selectionStart = reply.length)
        assertFalse(ImeCommitPolicy.isExactSurroundingMatch(suffixLeftover, reply))

        // BaseInputConnection style with non-zero offset (slice does not start at document start)
        val truncatedBase = ImeCommitPolicy.parseSurroundingSlice(reply, offset = 12, selectionStart = reply.length)
        assertFalse(ImeCommitPolicy.isExactSurroundingMatch(truncatedBase, reply))

        // BaseInputConnection style with offset == 0 (starts at document start)
        val fullBase = ImeCommitPolicy.parseSurroundingSlice(reply, offset = 0, selectionStart = reply.length)
        assertTrue(ImeCommitPolicy.isExactSurroundingMatch(fullBase, reply))

        // Invalid selection index
        assertEquals(null, ImeCommitPolicy.parseSurroundingSlice(reply, offset = -1, selectionStart = reply.length + 1))
        assertEquals(null, ImeCommitPolicy.parseSurroundingSlice(null, offset = -1, selectionStart = 0))
    }
}
