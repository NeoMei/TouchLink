package com.touchlink.android.a11y

/**
 * Pure Kotlin policy for IME InputConnection commit/clear decisions.
 * Never references Android framework classes so JVM unit tests can exercise it directly.
 */
internal object ImeCommitPolicy {
    /**
     * A retry via a fresh IME commit is only safe when NO commit/clear mutation was invoked at all
     * and nothing was verified. Once commitText was invoked (even if it threw or failed verification),
     * text may already sit in the editor: re-committing would duplicate text.
     */
    fun shouldRetryImeCommit(commitInvoked: Boolean, committed: Boolean, verifiedBySurrounding: Boolean): Boolean =
        !commitInvoked && !committed && !verifiedBySurrounding

    /** Exact selection end index given lengths read from getTextBeforeCursor/getTextAfterCursor. */
    fun exactSelectionEnd(beforeLength: Int, afterLength: Int): Int =
        (beforeLength.coerceAtLeast(0) + afterLength.coerceAtLeast(0)).coerceAtLeast(1)

    /** Exact match of the committed editor content before caret (no substring-only pass). */
    fun isExactCommittedText(leftOfCaret: String?, expected: String): Boolean {
        if (leftOfCaret == null) return false
        return leftOfCaret == expected
    }

    /** Exact node text match (trims outer accidental IME spaces equally on both sides). */
    fun nodeTextMatchesExact(nodeText: String?, expected: String): Boolean {
        if (nodeText == null) return false
        return nodeText == expected || nodeText.trim() == expected.trim()
    }

    /**
     * Surrounding-text confirmation for search-box commit: require full text equal to target OR
     * (caret-left ends with full target AND full text equals target) — never take(8) prefix matching.
     */
    fun surroundingTextMatchesExact(
        surroundingText: String?,
        selectionStart: Int,
        expected: String,
        verifiedBySurrounding: Boolean,
    ): Boolean {
        if (!verifiedBySurrounding || surroundingText == null || expected.isEmpty()) return false
        if (surroundingText == expected) return true
        val s = selectionStart.coerceIn(0, surroundingText.length)
        val left = surroundingText.substring(0, s)
        return left == expected
    }

    data class SurroundingSlice(
        val text: String,
        val offset: Int,
        val selectionStartInText: Int,
        val leftOfCaret: String,
        val rightOfCaret: String,
    )

    /**
     * Parses android.view.inputmethod.SurroundingText safely.
     *
     * Android's InputConnection.getSurroundingText default implementation returns
     * SurroundingText(before + selected + after, before.length, ..., offset = -1), where
     * selectionStart/selectionEnd are RELATIVE to the returned text, and offset = -1.
     * BaseInputConnection overrides it with offset = startPos (absolute document offset),
     * while selectionStart/selectionEnd remain relative to the returned slice.
     *
     * Callers previously treated offset == -1 as an error and selectionStart as absolute
     * (selectionStart - offset), which rejected every valid read from WeChat's editor.
     */
    fun parseSurroundingSlice(text: String?, offset: Int, selectionStart: Int): SurroundingSlice? {
        if (text == null || offset < -1 || selectionStart < 0 || selectionStart > text.length) return null
        val left = text.substring(0, selectionStart)
        val right = text.substring(selectionStart)
        return SurroundingSlice(text, offset, selectionStart, left, right)
    }

    /**
     * Whether [slice] provably covers the ENTIRE text before the caret without truncation.
     * - BaseInputConnection (offset >= 0): requires offset == 0 so no characters precede the slice.
     * - Default InputConnection (offset == -1): slice starts at beforeLength=0 relative to cursor;
     *   require a generous length headroom (slice shorter than [maxTrustedLength]) so it cannot be a
     *   fixed-cap window of a longer document.
     */
    fun sliceCoversFullLeftOfCaret(slice: SurroundingSlice, maxTrustedLength: Int = 2048): Boolean {
        if (slice.offset >= 0) return slice.offset == 0
        return slice.leftOfCaret.length < maxTrustedLength
    }

    /** A clipped or unknown slice cannot authorize a destructive search-field edit. */
    fun searchClearLengths(slice: SurroundingSlice?): Pair<Int, Int>? {
        if (slice == null || !sliceCoversFullLeftOfCaret(slice) || slice.text.length >= 2048) return null
        return slice.leftOfCaret.length to slice.rightOfCaret.length
    }

    fun isExactSurroundingMatch(slice: SurroundingSlice?, expected: String): Boolean {
        if (slice == null || !sliceCoversFullLeftOfCaret(slice)) return false
        return slice.leftOfCaret == expected && slice.rightOfCaret.isEmpty()
    }
}

internal fun isPasswordInputType(inputType: Int): Boolean {
    val variation = inputType and android.text.InputType.TYPE_MASK_VARIATION
    return when (inputType and android.text.InputType.TYPE_MASK_CLASS) {
        android.text.InputType.TYPE_CLASS_TEXT -> variation in setOf(
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
            android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        )
        android.text.InputType.TYPE_CLASS_NUMBER -> variation == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        else -> false
    }
}
