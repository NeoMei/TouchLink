package com.touchlink.android.wechat

/**
 * Pure classification & safety helpers derived from the static reverse-engineering of
 * WeChat 8.0.80 `com.tencent.mm.accessibility.*` (`MMAccessibilityDelegateWrap`).
 *
 * WeChat's server-controlled policy (`acc_strike_newxml` / `clicfg_acc_strike_xml`) can apply three
 * distinct node corruptions to non-whitelisted accessibility services:
 * - Form A (`accinfo_clear_strike`): skip `super.onInitializeAccessibilityNodeInfo` -> empty shell root
 *   (childCount == 0, bounds == [0,0][0,0], className == null), cached for 5 seconds.
 * - Form B (`accinfo_random_strike` with small text pool): normal bounds/hierarchy, text/desc/id cleared.
 * - Form C (`accinfo_random_strike` with large text pool): normal bounds/hierarchy, text/desc/hint/resId
 *   replaced with another real control's text from the same Activity.
 *
 * Pure Kotlin only (no android.graphics types in signatures) so JVM unit tests run without Robolectric.
 */
internal object WeChatAccRiskGuard {

    enum class TreeHealth {
        HEALTHY,
        /** Form A: zero-child root with all-zero bounds in primary WeChat. */
        EMPTY_SHELL_ROOT,
        /** Form B: structure/bounds intact but text-like fields almost all empty. */
        TEXT_CLEARED,
        /** Form C (suspected): duplicated long labels or node text conflicts with OCR. */
        SUSPECTED_FAKE_TEXT,
        /** Non-WeChat or multi-window / blocked snapshot — not a corruption verdict. */
        NOT_APPLICABLE,
    }

    data class TreeSample(
        val pkg: String,
        val windowCount: Int,
        val extractorBlocked: Boolean,
        val nodes: List<NodeSample>,
        val rootZeroChildCount: Int = 0,
        val rootVisitedCount: Int = 0,
    )

    data class NodeSample(
        val bounds: IntArray,
        val text: String,
        val desc: String,
        val res: String,
        val flags: List<String> = emptyList(),
    )

    /**
     * Pure black frame check (suspected `FLAG_SECURE` applied by `checkEvilServiceStatus`).
     * Samples every [stride]-th pixel; returns true when mean luminance <= maxMeanLuminance and
     * variance is near zero. Operates on a plain IntArray of packed RGB/ARGB colors.
     */
    fun isNearBlackPixelArray(
        pixels: IntArray,
        width: Int,
        height: Int,
        stride: Int = 16,
        maxMeanLuminance: Double = 6.0,
        maxStdDev: Double = 5.0,
    ): Boolean {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return false
        val step = stride.coerceAtLeast(1)
        var count = 0
        var sum = 0.0
        var sumSq = 0.0
        var y = 0
        while (y < height) {
            var x = 0
            val rowBase = y * width
            while (x < width) {
                val c = pixels[rowBase + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val lum = 0.299 * r + 0.587 * g + 0.114 * b
                sum += lum
                sumSq += lum * lum
                count++
                x += step
            }
            y += step
        }
        if (count == 0) return false
        val mean = sum / count
        val variance = (sumSq / count - mean * mean).coerceAtLeast(0.0)
        return mean <= maxMeanLuminance && kotlin.math.sqrt(variance) <= maxStdDev
    }

    fun classifyTree(sample: TreeSample): TreeHealth {
        if (sample.pkg.trim() != WECHAT_PACKAGE || sample.windowCount != 1 || sample.extractorBlocked) {
            return TreeHealth.NOT_APPLICABLE
        }
        if (sample.nodes.isEmpty()) {
            // Single primary WeChat window with no extracted nodes (Form A strips childCount/bounds).
            return if (sample.rootZeroChildCount > 0 || sample.rootVisitedCount > 0) {
                TreeHealth.EMPTY_SHELL_ROOT
            } else {
                TreeHealth.EMPTY_SHELL_ROOT
            }
        }
        val textBearing = sample.nodes.filter { n ->
            val hasText = n.text.isNotBlank() || n.desc.isNotBlank()
            hasText || n.flags.any { it == "editable" || it == "clickable" }
        }
        if (textBearing.size >= 8) {
            val nonEmptyText = textBearing.count { it.text.isNotBlank() || it.desc.isNotBlank() }
            if (nonEmptyText.toDouble() / textBearing.size < 0.12) {
                return TreeHealth.TEXT_CLEARED
            }
        }
        // Cheap Form C signal: >=5 distinct clickable nodes sharing one long non-label string.
        val clickableTexts = sample.nodes
            .filter { it.flags.contains("clickable") && it.text.trim().length >= 6 }
            .groupingBy { it.text.trim() }
            .eachCount()
        if (clickableTexts.values.any { it >= 5 }) {
            return TreeHealth.SUSPECTED_FAKE_TEXT
        }
        return TreeHealth.HEALTHY
    }

    /**
     * Cross-checks a11y text nodes against OCR lines overlapping their bounds (Form C defense).
     * Only flags inconsistency when >= [minOverlaps] overlapping text pairs exist and the mismatch
     * ratio reaches [maxMismatchRatio]. Conservative to avoid false positives on partial OCR.
     */
    fun isNodeTextInconsistentWithOcr(
        nodeSamples: List<Pair<IntArray, String>>,
        ocrLines: List<Pair<IntArray, String>>,
        minOverlaps: Int = 6,
        maxMismatchRatio: Double = 0.6,
    ): Boolean {
        var compared = 0
        var mismatch = 0
        for ((nb, ntext) in nodeSamples) {
            val cleanNode = compactAlnumCjk(ntext)
            if (cleanNode.length < 2) continue
            if (nb.size != 4 || nb[2] <= nb[0] || nb[3] <= nb[1]) continue
            val overlapping = ocrLines.filter { (ob, _) ->
                ob.size == 4 && rectOverlapRatio(nb, ob) >= 0.35
            }
            if (overlapping.isEmpty()) continue
            compared++
            val ocrBlob = overlapping.joinToString("") { compactAlnumCjk(it.second) }
            val probe = cleanNode.take(12)
            if (probe.isNotEmpty() && !ocrBlob.contains(probe)) {
                mismatch++
            }
        }
        if (compared < minOverlaps) return false
        return mismatch.toDouble() / compared >= maxMismatchRatio
    }

    /** Safe point for `dispatchNormTap` from normalized bounds [x1,y1,x2,y2]. */
    fun safeTapPointNorm(bounds: IntArray): Pair<Int, Int>? {
        if (bounds.size != 4) return null
        val w = bounds[2] - bounds[0]
        val h = bounds[3] - bounds[1]
        if (w <= 4 || h <= 4) return null
        val cx = bounds[0] + w / 2
        val cy = bounds[1] + h / 2
        if (cx !in 1..999 || cy !in 1..999) return null
        return cx to cy
    }

    /**
     * Backoff delays (ms) to step across WeChat's 5-second cached random roll for
     * `needClearNodeInfo` / `needUseFakeInfo` without hammering Binder queries.
     */
    fun cacheWindowBackoffDelaysMs(): List<Long> = listOf(5_450L, 5_650L)

    private fun compactAlnumCjk(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (ch.isLetterOrDigit() || ch.code in 0x4E00..0x9FFF) sb.append(ch)
        }
        return sb.toString()
    }

    private fun rectOverlapRatio(a: IntArray, b: IntArray): Double {
        val ix1 = maxOf(a[0], b[0])
        val iy1 = maxOf(a[1], b[1])
        val ix2 = minOf(a[2], b[2])
        val iy2 = minOf(a[3], b[3])
        if (ix2 <= ix1 || iy2 <= iy1) return 0.0
        val inter = (ix2 - ix1).toDouble() * (iy2 - iy1)
        val areaA = (a[2] - a[0]).toDouble() * (a[3] - a[1]).toDouble()
        val areaB = (b[2] - b[0]).toDouble() * (b[3] - b[1]).toDouble()
        val smaller = minOf(areaA, areaB)
        if (smaller <= 0.0) return 0.0
        return inter / smaller
    }
}
