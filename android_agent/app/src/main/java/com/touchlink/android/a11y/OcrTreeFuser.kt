package com.touchlink.android.a11y

import android.graphics.BitmapFactory
import android.util.Base64
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Normalized 0..1000 on-device OCR text detection box.
 */
data class OcrTextBox(
    val text: String,
    val bounds: IntArray, // [x1, y1, x2, y2] in 0..1000 normalized screen space
    val confidence: Float = 1.0f,
) {
    val width: Int
        get() = if (bounds.size == 4) max(0, bounds[2] - bounds[0]) else 0

    val height: Int
        get() = if (bounds.size == 4) max(0, bounds[3] - bounds[1]) else 0

    val area: Int
        get() = width * height

    val centerX: Int
        get() = if (bounds.size == 4) (bounds[0] + bounds[2]) / 2 else 500

    val centerY: Int
        get() = if (bounds.size == 4) (bounds[1] + bounds[3]) / 2 else 500
}

/**
 * Geometric fusion engine combining Android Accessibility UI trees with on-device offline OCR.
 *
 * Adapted from Google ARTEMIS's dual-perception XML+OCR fusion design for TouchLink's
 * 0..1000 normalized multi-window coordinate space and ML Kit offline Chinese OCR:
 * - Crops status-bar & active IME keyboard noise without leaking background text behind dialogs;
 * - Excludes giant container nodes (>10% screen area) unless text-centric;
 * - Uses dual-band overlap matching (>=0.90 / >=0.70, smallest area wins) + line-grouping
 *   aggregation to backfill unlabeled custom/icon A11y controls (`src="a11y+ocr"`);
 * - Synthesizes virtual interactive nodes (`src="ocr"`) for custom-drawn Canvas / Flutter /
 *   Compose / mini-program controls missing from the A11y hierarchy.
 */
object OcrTreeFuser {
    private const val NORM_SCREEN_AREA = 1_000_000
    private const val GIANT_NODE_AREA_THRESHOLD = 100_000 // 10% of 1000x1000 screen
    private const val DEFAULT_STATUS_BAR_BOTTOM = 40      // 4% of screen height
    private const val BAND1_OVERLAP = 0.90f
    private const val BAND2_OVERLAP = 0.70f
    private const val LINE_GROUP_VERTICAL_TOLERANCE = 12  // ~1.2% vertical center tolerance
    private const val VIRTUAL_ROW_VERTICAL_TOLERANCE = 10
    private const val VIRTUAL_ROW_MAX_HORIZONTAL_GAP = 26

    private val LOW_VALUE_MARKERS = setOf(
        "placeholder",
        "[icon]",
        "[image]",
        "[picture]",
    )

    private val TEXT_CENTRIC_CLASS_TOKENS = listOf(
        "text",
        "button",
        "edit",
        "search",
        "input",
        "chip",
        "tab",
    )

    fun isLowValueOcrText(raw: String): Boolean {
        val clean = raw.trim()
        if (clean.isEmpty()) return true
        if (clean.lowercase() in LOW_VALUE_MARKERS) return true
        if (clean.length == 1) {
            val ch = clean[0]
            val isCjk = ch in '\u4e00'..'\u9fff'
            val isDigit = ch.isDigit()
            if (!isCjk && !isDigit) return true
        }
        // Reject strings composed strictly of punctuation / symbols with zero letters or digits
        val hasSemanticChar = clean.any { ch ->
            ch.isLetterOrDigit() || ch in '\u4e00'..'\u9fff'
        }
        return !hasSemanticChar
    }

    fun normalizeText(raw: String?): String =
        raw.orEmpty().replace(Regex("\\s+"), " ").trim().lowercase()

    /**
     * Sequence/character similarity in [0, 1] with substring boost for meaningful queries.
     */
    fun textSimilarity(a: String?, b: String?): Float {
        val na = normalizeText(a)
        val nb = normalizeText(b)
        if (na.isEmpty() || nb.isEmpty()) return 0f
        if (na == nb) return 1.0f

        val lcs = lcsLength(na, nb)
        var ratio = (2f * lcs) / (na.length + nb.length).toFloat()
        val shorter = min(na.length, nb.length)
        val hasCjk = na.any { it in '\u4e00'..'\u9fff' } || nb.any { it in '\u4e00'..'\u9fff' }
        val minSubLen = if (hasCjk) 2 else 3
        if (shorter >= minSubLen && (na.contains(nb) || nb.contains(na))) {
            ratio = max(ratio, 0.85f)
        }
        return ratio.coerceIn(0f, 1f)
    }

    fun countUnlabeledInteractiveNodes(nodes: List<UiNodeSummary>): Int {
        if (nodes.isEmpty()) return 0
        val labeledCenters = nodes.mapNotNull { n ->
            if ((n.text.isNotBlank() || n.desc.isNotBlank()) && n.bounds.size == 4) {
                n.centerNorm()
            } else {
                null
            }
        }
        var count = 0
        for (n in nodes) {
            if (!n.isInteractive() || n.text.isNotBlank() || n.desc.isNotBlank() || n.bounds.size != 4) {
                continue
            }
            val (x1, y1, x2, y2) = n.bounds
            val wrapsLabeledChild = labeledCenters.any { (cx, cy) -> cx in x1..x2 && cy in y1..y2 }
            if (!wrapsLabeledChild) {
                count++
            }
        }
        return count
    }

    fun shouldAutoFuseOcr(snapshot: UiTreeSnapshot?): Boolean {
        if (snapshot == null) return true
        if (snapshot.nodes.size < 8) return true
        return countUnlabeledInteractiveNodes(snapshot.nodes) >= 4
    }

    fun detectStatusBarBottomNorm(nodes: List<UiNodeSummary>): Int {
        for (n in nodes) {
            if (n.bounds.size != 4) continue
            val isTopSystemBar = n.bounds[1] == 0 &&
                n.bounds[3] in 15..75 &&
                (n.res.contains("status_bar", ignoreCase = true) || n.win == "top")
            if (isTopSystemBar) {
                return n.bounds[3]
            }
        }
        return DEFAULT_STATUS_BAR_BOTTOM
    }

    /**
     * Checks whether a cached/fused [UiNodeSummary] satisfies a semantic [NodeSelector].
     */
    fun matchesSelectorOnSummary(summary: UiNodeSummary, selector: NodeSelector): Boolean {
        if (selector.nodeId != null && summary.id != selector.nodeId) return false
        if (!selector.resId.isNullOrBlank() &&
            !summary.res.equals(selector.resId, ignoreCase = true) &&
            !summary.res.endsWith(":id/${selector.resId}", ignoreCase = true)
        ) {
            return false
        }
        if (!selector.cls.isNullOrBlank() && !summary.cls.contains(selector.cls, ignoreCase = true)) {
            return false
        }
        if (selector.clickableOnly && !summary.flags.contains("clickable")) return false
        if (selector.editableOnly && !summary.flags.contains("editable")) return false
        if (selector.scrollableOnly && !summary.flags.contains("scrollable") && summary.canScroll.isEmpty()) return false
        if (!selector.text.isNullOrBlank() && !summary.text.trim().equals(selector.text.trim(), ignoreCase = true)) {
            return false
        }
        if (!selector.textContains.isNullOrBlank() &&
            !summary.text.contains(selector.textContains, ignoreCase = true)
        ) {
            return false
        }
        if (!selector.desc.isNullOrBlank() && !summary.desc.trim().equals(selector.desc.trim(), ignoreCase = true)) {
            return false
        }
        if (!selector.descContains.isNullOrBlank() &&
            !summary.desc.contains(selector.descContains, ignoreCase = true)
        ) {
            return false
        }
        return selector.nodeId != null ||
            !selector.resId.isNullOrBlank() ||
            !selector.cls.isNullOrBlank() ||
            !selector.text.isNullOrBlank() ||
            !selector.textContains.isNullOrBlank() ||
            !selector.desc.isNullOrBlank() ||
            !selector.descContains.isNullOrBlank() ||
            selector.clickableOnly ||
            selector.editableOnly ||
            selector.scrollableOnly
    }

    /**
     * Fuses normalized on-device [ocrBoxes] with [snapshot] and returns an enriched [UiTreeSnapshot].
     */
    fun fuse(
        snapshot: UiTreeSnapshot,
        ocrBoxes: List<OcrTextBox>,
        maxNodes: Int = 140,
    ): UiTreeSnapshot {
        if (ocrBoxes.isEmpty()) return snapshot

        val baseNodes = snapshot.nodes
        val statusBarBottom = detectStatusBarBottomNorm(baseNodes)
        val imeActive = snapshot.imeVisible &&
            snapshot.imeBounds != null &&
            snapshot.imeBounds.size == 4 &&
            !UiTreeExtractor.isAbnormalImeBounds(snapshot.imeVisible, snapshot.imeBounds)
        val imeRect = if (imeActive) snapshot.imeBounds else null

        // If an upper dialog window exists, restrict OCR fusion to dialog bounds so occluded background text isn't injected
        val dialogNodes = baseNodes.filter { it.win == "dialog" && it.bounds.size == 4 }
        val dialogUnion: IntArray? = if (dialogNodes.isNotEmpty()) {
            intArrayOf(
                dialogNodes.minOf { it.bounds[0] },
                dialogNodes.minOf { it.bounds[1] },
                dialogNodes.maxOf { it.bounds[2] },
                dialogNodes.maxOf { it.bounds[3] },
            )
        } else {
            null
        }

        val validOcrs = ocrBoxes.mapNotNull { box ->
            if (box.bounds.size != 4) return@mapNotNull null
            val cleanText = box.text.replace(Regex("\\s+"), " ").trim()
            if (isLowValueOcrText(cleanText)) return@mapNotNull null
            val x1 = box.bounds[0].coerceIn(0, 1000)
            val y1 = box.bounds[1].coerceIn(0, 1000)
            val x2 = box.bounds[2].coerceIn(0, 1000)
            val y2 = box.bounds[3].coerceIn(0, 1000)
            if (x2 - x1 < 6 || y2 - y1 < 6) return@mapNotNull null
            val cy = (y1 + y2) / 2
            val cx = (x1 + x2) / 2
            if (cy < statusBarBottom) return@mapNotNull null
            if (imeRect != null && cx in imeRect[0]..imeRect[2] && cy in imeRect[1]..imeRect[3]) {
                return@mapNotNull null
            }
            if (dialogUnion != null && (cx !in dialogUnion[0]..dialogUnion[2] || cy !in dialogUnion[1]..dialogUnion[3])) {
                return@mapNotNull null
            }
            OcrTextBox(text = cleanText, bounds = intArrayOf(x1, y1, x2, y2), confidence = box.confidence)
        }

        if (validOcrs.isEmpty()) return snapshot

        val nodeToOcrs = HashMap<Int, MutableList<OcrTextBox>>()
        val unmatchedOcrs = ArrayList<OcrTextBox>()

        for (ocr in validOcrs) {
            val band1 = ArrayList<Pair<Int, Int>>() // (nodeIdx, nodeArea)
            val band2 = ArrayList<Pair<Int, Int>>()

            for ((idx, node) in baseNodes.withIndex()) {
                if (node.bounds.size != 4) continue
                val nArea = max(1, (node.bounds[2] - node.bounds[0]) * (node.bounds[3] - node.bounds[1]))
                val clsLower = node.cls.lowercase()
                val isTextCentric = TEXT_CENTRIC_CLASS_TOKENS.any { clsLower.contains(it) }
                if (nArea > GIANT_NODE_AREA_THRESHOLD && !isTextCentric && NORM_SCREEN_AREA > 0) {
                    continue
                }
                val overlap = calculateOverlapRatio(ocr.bounds, node.bounds)
                if (overlap >= BAND1_OVERLAP) {
                    band1.add(idx to nArea)
                } else if (overlap >= BAND2_OVERLAP) {
                    band2.add(idx to nArea)
                }
            }

            val bestIdx = when {
                band1.isNotEmpty() -> band1.minByOrNull { it.second }?.first
                band2.isNotEmpty() -> band2.minByOrNull { it.second }?.first
                else -> null
            }
            if (bestIdx != null) {
                nodeToOcrs.getOrPut(bestIdx) { ArrayList() }.add(ocr)
            } else {
                unmatchedOcrs.add(ocr)
            }
        }

        // Enrich matched A11y nodes using line-grouped OCR text
        val updatedNodes = baseNodes.mapIndexed { idx, node ->
            val matched = nodeToOcrs[idx]
            if (matched.isNullOrEmpty()) {
                node
            } else {
                val aggregated = aggregateLines(matched)
                if (aggregated.isBlank()) {
                    node
                } else if (node.text.isBlank()) {
                    node.copy(
                        text = aggregated.take(240),
                        src = if (node.src == "a11y") "a11y+ocr" else node.src,
                    )
                } else if (node.desc.isBlank() && textSimilarity(node.text, aggregated) < 0.72f) {
                    node.copy(
                        desc = aggregated.take(200),
                        src = if (node.src == "a11y") "a11y+ocr" else node.src,
                    )
                } else {
                    node
                }
            }
        }

        // Merge horizontally adjacent unmatched OCR fragments & synthesize virtual interactive nodes
        val mergedUnmatched = mergeHorizontalVirtualBoxes(unmatchedOcrs)
        val activeWin = if (dialogUnion != null) "dialog" else "app"
        val virtualNodes = ArrayList<UiNodeSummary>()
        for (ocr in mergedUnmatched) {
            val duplicateOfExisting = updatedNodes.any { existing ->
                existing.bounds.size == 4 &&
                    iou(ocr.bounds, existing.bounds) >= 0.60f &&
                    (textSimilarity(ocr.text, existing.text) >= 0.80f || textSimilarity(ocr.text, existing.desc) >= 0.80f)
            }
            if (duplicateOfExisting) continue
            virtualNodes.add(
                UiNodeSummary(
                    id = 0,
                    cls = "OcrText",
                    res = "",
                    text = ocr.text.take(240),
                    desc = "",
                    bounds = ocr.bounds,
                    flags = listOf("clickable"),
                    win = activeWin,
                    depth = 1,
                    src = "ocr",
                )
            )
        }

        if (nodeToOcrs.isEmpty() && virtualNodes.isEmpty()) {
            return snapshot
        }

        val combined = ArrayList<UiNodeSummary>(updatedNodes.size + virtualNodes.size)
        combined.addAll(updatedNodes)
        combined.addAll(virtualNodes)

        // Prioritize interactive / dialog / semantic nodes if capping to maxNodes, then sort in natural z-order + reading order
        val safeMax = maxNodes.coerceAtLeast(1)
        val truncated = max(0, combined.size - safeMax)
        val capped = if (combined.size > safeMax) {
            combined.sortedByDescending { nodePriorityScore(it) }.take(safeMax)
        } else {
            combined
        }

        val ordered = capped.sortedWith(
            compareBy<UiNodeSummary>(
                { winZOrder(it.win) },
                { if (it.bounds.size == 4) it.bounds[1] / 24 else 40 },
                { if (it.bounds.size == 4) it.bounds[0] else 0 },
            )
        ).mapIndexed { i, n ->
            n.copy(id = i + 1)
        }

        val hashInput = buildString {
            append(snapshot.pkg).append('|').append(snapshot.activity).append('|').append(snapshot.imeVisible).append('|')
            for (n in ordered) {
                append(n.win).append(':').append(n.src).append(':')
                append(n.cls).append(':').append(n.res).append(':')
                append(n.text).append(':').append(n.desc).append(':')
                if (n.bounds.size == 4) {
                    append(n.bounds[0]).append(',').append(n.bounds[1]).append(',')
                    append(n.bounds[2]).append(',').append(n.bounds[3])
                }
                append(';')
            }
        }

        return snapshot.copy(
            treeHash = sha1Prefix12(hashInput),
            nodes = ordered,
            truncatedNodes = snapshot.truncatedNodes + truncated,
        )
    }

    /**
     * Runs ML Kit Chinese Text Recognition strictly on-device on an in-memory JPEG Base64 frame.
     * Zero images or text leave the device during OCR extraction.
     */
    suspend fun recognizeJpegBase64OnDevice(jpegBase64: String): List<OcrTextBox> {
        if (jpegBase64.isBlank()) return emptyList()
        val cleanB64 = jpegBase64.substringAfter(',', jpegBase64)
        val bytes = runCatching { Base64.decode(cleanB64, Base64.DEFAULT) }.getOrNull() ?: return emptyList()
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return emptyList()
        val w = max(1, bmp.width)
        val h = max(1, bmp.height)

        return try {
            suspendCancellableCoroutine { cont ->
                val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                cont.invokeOnCancellation {
                    runCatching { recognizer.close() }
                }
                try {
                    recognizer.process(InputImage.fromBitmap(bmp, 0))
                        .addOnCompleteListener { task ->
                            runCatching { recognizer.close() }
                            if (!cont.isActive) return@addOnCompleteListener
                            if (!task.isSuccessful || task.result == null) {
                                cont.resume(emptyList())
                                return@addOnCompleteListener
                            }
                            val out = ArrayList<OcrTextBox>()
                            for (block in task.result.textBlocks) {
                                for (line in block.lines) {
                                    val bb = line.boundingBox ?: continue
                                    val text = line.text.trim()
                                    if (isLowValueOcrText(text)) continue
                                    val nx1 = ((bb.left.coerceIn(0, w) * 1000) / w).coerceIn(0, 1000)
                                    val ny1 = ((bb.top.coerceIn(0, h) * 1000) / h).coerceIn(0, 1000)
                                    val nx2 = ((bb.right.coerceIn(0, w) * 1000) / w).coerceIn(0, 1000)
                                    val ny2 = ((bb.bottom.coerceIn(0, h) * 1000) / h).coerceIn(0, 1000)
                                    if (nx2 > nx1 && ny2 > ny1) {
                                        out.add(
                                            OcrTextBox(
                                                text = text,
                                                bounds = intArrayOf(nx1, ny1, nx2, ny2),
                                                confidence = line.confidence ?: 1.0f,
                                            )
                                        )
                                    }
                                }
                            }
                            cont.resume(out)
                        }
                } catch (_: Throwable) {
                    runCatching { recognizer.close() }
                    if (cont.isActive) cont.resume(emptyList())
                }
            }
        } finally {
            if (!bmp.isRecycled) {
                runCatching { bmp.recycle() }
            }
        }
    }

    private fun calculateOverlapRatio(ocrBounds: IntArray, nodeBounds: IntArray): Float {
        val interLeft = max(ocrBounds[0], nodeBounds[0])
        val interTop = max(ocrBounds[1], nodeBounds[1])
        val interRight = min(ocrBounds[2], nodeBounds[2])
        val interBottom = min(ocrBounds[3], nodeBounds[3])
        if (interLeft >= interRight || interTop >= interBottom) return 0f
        val interArea = (interRight - interLeft) * (interBottom - interTop)
        val ocrArea = (ocrBounds[2] - ocrBounds[0]) * (ocrBounds[3] - ocrBounds[1])
        if (ocrArea <= 0) return 0f
        return interArea.toFloat() / ocrArea.toFloat()
    }

    private fun iou(a: IntArray, b: IntArray): Float {
        val interLeft = max(a[0], b[0])
        val interTop = max(a[1], b[1])
        val interRight = min(a[2], b[2])
        val interBottom = min(a[3], b[3])
        if (interLeft >= interRight || interTop >= interBottom) return 0f
        val inter = (interRight - interLeft) * (interBottom - interTop)
        val areaA = max(1, (a[2] - a[0]) * (a[3] - a[1]))
        val areaB = max(1, (b[2] - b[0]) * (b[3] - b[1]))
        val union = max(1, areaA + areaB - inter)
        return inter.toFloat() / union.toFloat()
    }

    private fun aggregateLines(items: List<OcrTextBox>): String {
        if (items.isEmpty()) return ""
        val sorted = items.sortedBy { it.bounds[1] }
        val lines = ArrayList<MutableList<OcrTextBox>>()
        for (item in sorted) {
            var placed = false
            for (line in lines) {
                val avgCy = line.sumOf { it.centerY } / line.size
                if (abs(avgCy - item.centerY) <= LINE_GROUP_VERTICAL_TOLERANCE) {
                    line.add(item)
                    placed = true
                    break
                }
            }
            if (!placed) {
                lines.add(mutableListOf(item))
            }
        }
        return lines.joinToString(" ") { line ->
            line.sortedBy { it.bounds[0] }.joinToString(" ") { it.text }.trim()
        }.replace(Regex("\\s+"), " ").trim()
    }

    private fun mergeHorizontalVirtualBoxes(items: List<OcrTextBox>): List<OcrTextBox> {
        if (items.size <= 1) return items
        val rows = ArrayList<MutableList<OcrTextBox>>()
        for (item in items.sortedWith(compareBy({ it.centerY }, { it.bounds[0] }))) {
            val row = rows.firstOrNull { r ->
                val avgCy = r.sumOf { it.centerY } / r.size
                abs(avgCy - item.centerY) <= VIRTUAL_ROW_VERTICAL_TOLERANCE
            }
            if (row != null) row.add(item) else rows.add(mutableListOf(item))
        }

        val merged = ArrayList<OcrTextBox>()
        for (row in rows) {
            val byX = row.sortedBy { it.bounds[0] }
            var cur = byX[0]
            for (i in 1 until byX.size) {
                val next = byX[i]
                val gap = next.bounds[0] - cur.bounds[2]
                if (gap <= VIRTUAL_ROW_MAX_HORIZONTAL_GAP) {
                    val joiner = if (shouldJoinWithoutSpace(cur.text, next.text)) "" else " "
                    cur = OcrTextBox(
                        text = "${cur.text}$joiner${next.text}".trim(),
                        bounds = intArrayOf(
                            min(cur.bounds[0], next.bounds[0]),
                            min(cur.bounds[1], next.bounds[1]),
                            max(cur.bounds[2], next.bounds[2]),
                            max(cur.bounds[3], next.bounds[3]),
                        ),
                        confidence = min(cur.confidence, next.confidence),
                    )
                } else {
                    merged.add(cur)
                    cur = next
                }
            }
            merged.add(cur)
        }
        return merged
    }

    private fun shouldJoinWithoutSpace(left: String, right: String): Boolean {
        if (left.isEmpty() || right.isEmpty()) return true
        val l = left.last()
        val r = right.first()
        return l in '\u4e00'..'\u9fff' && r in '\u4e00'..'\u9fff'
    }

    private fun winZOrder(win: String): Int = when (win) {
        "dialog" -> 0
        "top" -> 1
        else -> 2
    }

    private fun nodePriorityScore(n: UiNodeSummary): Int {
        var s = 0
        if (n.win == "dialog") s += 45
        if (n.flags.contains("editable")) s += 35
        if (n.isInteractive()) s += 25
        if (n.text.isNotBlank()) s += 20
        if (n.desc.isNotBlank()) s += 14
        if (n.src == "a11y+ocr") s += 10
        else if (n.src == "a11y") s += 6
        return s
    }

    private fun lcsLength(a: String, b: String): Int {
        val prev = IntArray(b.length + 1)
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr.fill(0)
            val ca = a[i - 1]
            for (j in 1..b.length) {
                curr[j] = if (ca == b[j - 1]) {
                    prev[j - 1] + 1
                } else {
                    max(prev[j], curr[j - 1])
                }
            }
            System.arraycopy(curr, 0, prev, 0, prev.size)
        }
        return prev[b.length]
    }

    private fun sha1Prefix12(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(12)
        for (i in 0 until 6) {
            sb.append(String.format("%02x", digest[i].toInt() and 0xFF))
        }
        return sb.toString()
    }
}
