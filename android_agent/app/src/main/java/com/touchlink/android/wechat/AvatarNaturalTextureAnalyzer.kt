package com.touchlink.android.wechat

import kotlin.math.abs

data class AvatarDominantDispersedTextureProof(
    val dominantClusterPct: Int,
    val nonDomFgCount: Int,
    val nonDomClusterCount: Int,
    val nonDomSignificantClusterCount: Int,
    val nonDomTopOnePct: Int,
    val nonDomTopTwoPct: Int,
    val nonDomOpponentColorSpan: Int,
    val nonDomTextureCount: Int,
    val nonDomTextureClusterCount: Int,
    val nonDomTextureTopOnePct: Int,
    val nonDomTextureTopTwoPct: Int,
    val outerRingNonDomCount: Int,
    val outerRingNonDomClusterCount: Int,
    val outerActiveQuadrants: Int,
    val outerActiveDetailBlocks: Int,
    val nonDomSpanX: Int,
    val nonDomSpanY: Int,
    val nonDomCoherentPct: Int,
    val smoothNonDomCount: Int,
    val smoothClusterCount: Int,
    val smoothSignificantClusterCount: Int,
    val smoothNonDomClusterCount: Int,
    val smoothActiveQuadrants: Int,
    val smoothNonLinearTextureCount: Int,
    val maxNonDomPeriodicMatchPct: Int,
    val fgCoherentPct: Int = 100,
    val maxLargeShiftPeriodicMatchPct: Int = 100,
    val outerCornerDetailBlocks: Int = 0,
    val outermostRimNonDomCount: Int = 0,
    val maxNonDomOscPeriodicMatchPct: Int = 100,
    val maxNonDomHarmonicPeriodicMatchPct: Int = 100,
    val nonDomPeriodicDirCount: Int = 6,
    val hasOverlayTextBannerOrFlatCard: Boolean = true,
    val tailFgCount: Int = 0,
    val tailClusterCount: Int = 0,
    val tailSignificantClusterCount: Int = 0,
    val tailOpponentColorSpan: Int = 0,
    val tailActiveQuadrants: Int = 0,
    val tailOuterRingCount: Int = 0,
    val tailCoherentPct: Int = 0,
    val tailSmoothCount: Int = 0,
    val tailSmoothClusterCount: Int = 0,
    val tailSmoothActiveQuadrants: Int = 0,
    val hasAxisAlignedPeriodicPattern: Boolean = false,
    val maxLargeShiftOscPeriodicMatchPct: Int = 100,
) {
    fun hasSmoothMacroTexture(): Boolean =
        fgCoherentPct >= 55 &&
            smoothClusterCount >= 5 &&
            smoothSignificantClusterCount >= 3 &&
            smoothNonLinearTextureCount >= 5

    fun isValid(fullProof: AvatarSilhouetteProof): Boolean {
        val hasBalancedNonDom = nonDomTopOnePct <= 58 &&
            nonDomTopTwoPct <= 80 &&
            nonDomTextureTopOnePct <= 48 &&
            nonDomTextureTopTwoPct <= 72
        val hasSecondaryPlusDispersedTail = nonDomTopOnePct <= 76 &&
            nonDomTopTwoPct <= 90 &&
            nonDomTextureTopOnePct <= 78 &&
            nonDomTextureTopTwoPct <= 92 &&
            tailFgCount >= 12 &&
            tailClusterCount >= 4 &&
            tailSignificantClusterCount >= 2 &&
            tailOpponentColorSpan >= 30 &&
            tailActiveQuadrants >= 3 &&
            tailOuterRingCount >= 5 &&
            tailCoherentPct >= 55 &&
            tailSmoothCount >= 4 &&
            tailSmoothClusterCount >= 3 &&
            tailSmoothActiveQuadrants >= 2
        val nonDomPeriodicOk = maxNonDomOscPeriodicMatchPct <= 50 &&
            maxNonDomHarmonicPeriodicMatchPct <= 55 &&
            nonDomPeriodicDirCount < 3
        return fullProof.hasBaseOversizeNaturalTextureFields() &&
            !hasOverlayTextBannerOrFlatCard &&
            hasSmoothMacroTexture() &&
            dominantClusterPct <= 80 &&
            fullProof.fullGridTopTwoClustersPct <= 90 &&
            nonDomFgCount >= 24 &&
            nonDomClusterCount >= 6 &&
            nonDomSignificantClusterCount >= 4 &&
            (hasBalancedNonDom || hasSecondaryPlusDispersedTail) &&
            nonDomOpponentColorSpan >= 36 &&
            nonDomTextureCount >= 10 &&
            nonDomTextureClusterCount >= 6 &&
            outerRingNonDomCount >= 14 &&
            outerRingNonDomClusterCount >= 3 &&
            outerActiveQuadrants >= 3 &&
            outerActiveDetailBlocks >= 4 &&
            outerCornerDetailBlocks >= 2 &&
            outermostRimNonDomCount >= 6 &&
            nonDomSpanX >= 7 &&
            nonDomSpanY >= 7 &&
            nonDomCoherentPct >= 60 &&
            smoothNonDomCount >= 7 &&
            smoothClusterCount >= 5 &&
            smoothSignificantClusterCount >= 3 &&
            smoothNonDomClusterCount >= 3 &&
            smoothActiveQuadrants >= 3 &&
            smoothNonLinearTextureCount >= 5 &&
            maxLargeShiftPeriodicMatchPct <= 92 &&
            maxLargeShiftOscPeriodicMatchPct <= 55 &&
            nonDomPeriodicOk
    }
}

internal data class AvatarFullGridTextureAnalysis(
    val fullGridSampleCount: Int,
    val fullGridNonCanvasPct: Int,
    val fullGridMinQuadrantNonCanvasPct: Int,
    val fullGridActiveMultiToneQuadrants: Int,
    val fullGridClusterCount: Int,
    val fullGridSignificantClusterCount: Int,
    val fullGridDominantClusterPct: Int,
    val fullGridTopTwoClustersPct: Int,
    val fullGridOpponentColorSpan: Int,
    val fullGridFlatCount: Int,
    val fullGridSmoothLinearCount: Int,
    val fullGridNonLinearTextureCount: Int,
    val fullGridTextureClusterCount: Int,
    val fullGridTextureTopOnePct: Int,
    val fullGridTextureTopTwoPct: Int,
    val fullGridMaxPeriodicMatchPct: Int,
    val dominantDispersedProof: AvatarDominantDispersedTextureProof,
)

internal object AvatarNaturalTextureAnalyzer {
    private val SUBGRID_6X6_INDICES = intArrayOf(1, 3, 5, 6, 8, 10)
    private val PERIODIC_GRID_INDICES = intArrayOf(1, 2, 4, 5, 7, 8, 10)
    private val PERIODIC_SHIFT_PAIRS = arrayOf(
        4 to 0, 6 to 0, 8 to 0, 10 to 0, 12 to 0, 14 to 0, 16 to 0,
        0 to 4, 0 to 6, 0 to 8, 0 to 10, 0 to 12, 0 to 14, 0 to 16,
        5 to 5, 6 to 6, 7 to 7, 8 to 8, 9 to 9, 10 to 10, 12 to 12,
        5 to -5, 6 to -6, 7 to -7, 8 to -8, 9 to -9, 10 to -10, 12 to -12,
        6 to 3, 6 to -3, 8 to 4, 8 to -4, 3 to 6, -3 to 6, 4 to 8, 4 to -8, -4 to 8,
    )

    private class OverlayAndScanResult(
        val hasOverlayTextBannerOrFlatCard: Boolean,
        val rowRgbGrid: Array<IntArray>,
        val rowColCounts: IntArray,
        val stepX: Int,
    )

    private fun periodicDirBucket(sx: Int, sy: Int): Int = when {
        sy == 0 -> 0
        sx == 0 -> 1
        sx > 0 && sy > 0 && abs(sx - sy) <= 1 -> 2
        sx > 0 && sy < 0 && abs(sx + sy) <= 1 -> 3
        sx * sy > 0 -> 4
        else -> 5
    }

    private fun detectOverlayTextBannerOrFlatCard(
        aLeft: Int,
        aTop: Int,
        aRight: Int,
        aBottom: Int,
        inL: Int,
        inT: Int,
        inR: Int,
        inB: Int,
        domRgb: Int,
        hasDom: Boolean,
        isCanvas: (Int) -> Boolean,
        pixelReader: (Int, Int) -> Int,
    ): OverlayAndScanResult {
        val inW = (inR - inL).coerceAtLeast(1)
        val inH = (inB - inT).coerceAtLeast(1)
        val rows = 24
        val stepX = maxOf(1, inW / 64)
        val maxCols = (inW / stepX) + 2
        val rowRgbGrid = Array(rows) { IntArray(maxCols) }
        val rowFlatGrid = Array(rows) { BooleanArray(maxCols) }
        val rowColCounts = IntArray(rows)
        val rowFgTotals = IntArray(rows)
        val rowFlatTotals = IntArray(rows)
        val globalFlatBucket = RgbClusterBucket(16, distThreshold = 10)

        for (ry in 0 until rows) {
            val py = inT + (inH * ry) / (rows - 1)
            var n = 0
            var px = inL
            while (px <= inR && n < maxCols) {
                rowRgbGrid[ry][n] = pixelReader(px, py)
                n++
                px += stepX
            }
            var fgTotal = 0
            var flatTotal = 0
            for (i in 0 until n) {
                val c = rowRgbGrid[ry][i]
                if (!isCanvas(c)) {
                    fgTotal++
                    val cNext = if (stepX == 1 && i + 1 < n) {
                        rowRgbGrid[ry][i + 1]
                    } else {
                        val nextX = (inL + i * stepX + 1).coerceAtMost(aRight)
                        pixelReader(nextX, py)
                    }
                    val isFlat = !isCanvas(cNext) && rgbDist(c, cNext) <= 6
                    rowFlatGrid[ry][i] = isFlat
                    if (isFlat) {
                        flatTotal++
                        globalFlatBucket.add(c)
                    }
                }
            }
            rowColCounts[ry] = n
            rowFgTotals[ry] = fgTotal
            rowFlatTotals[ry] = flatTotal
        }

        fun finish(detected: Boolean): OverlayAndScanResult = OverlayAndScanResult(
            hasOverlayTextBannerOrFlatCard = detected,
            rowRgbGrid = rowRgbGrid,
            rowColCounts = rowColCounts,
            stepX = stepX,
        )

        if (globalFlatBucket.centers.isEmpty()) return finish(false)
        val candidateBgCenters = globalFlatBucket.counts.indices
            .sortedByDescending { globalFlatBucket.counts[it] }
            .take(4)
            .map { globalFlatBucket.centers[it] }

        for (bandBg in candidateBgCenters) {
            val rowValid = BooleanArray(rows)
            val rowFlatBgCount = IntArray(rows)
            val rowBgMatchCount = IntArray(rows)
            val rowCrossings = IntArray(rows)
            val rowNarrowStrokes = IntArray(rows)
            val rowInkBucket = Array(rows) { RgbClusterBucket(6, distThreshold = 28) }

            for (ry in 0 until rows) {
                val n = rowColCounts[ry]
                if (n < 12) continue
                val rgbs = rowRgbGrid[ry]
                val flats = rowFlatGrid[ry]
                var flatBg = 0
                var bgMatch = 0
                var contrast = 0
                var crossings = 0
                var narrowRuns = 0
                var lastState = 0
                var curContrastRun = 0
                val maxNarrowRun = maxOf(3, n / 8)

                for (i in 0 until n) {
                    val c = rgbs[i]
                    val dist = rgbDist(c, bandBg)
                    if (flats[i] && dist <= 10) flatBg++
                    if (dist <= 10) {
                        bgMatch++
                        if (lastState == 2) {
                            crossings++
                            if (curContrastRun in 1..maxNarrowRun) narrowRuns++
                        }
                        curContrastRun = 0
                        lastState = 1
                    } else if (dist >= 45) {
                        contrast++
                        rowInkBucket[ry].add(c)
                        if (lastState == 1) crossings++
                        curContrastRun++
                        lastState = 2
                    } else {
                        if (lastState == 2 && curContrastRun in 1..maxNarrowRun) narrowRuns++
                        curContrastRun = 0
                        lastState = 0
                    }
                }
                if (lastState == 2 && curContrastRun in 1..maxNarrowRun) narrowRuns++

                rowFlatBgCount[ry] = flatBg
                rowBgMatchCount[ry] = bgMatch
                rowCrossings[ry] = crossings
                rowNarrowStrokes[ry] = narrowRuns
                rowValid[ry] = bgMatch * 100 >= n * 25 &&
                    (bgMatch + contrast) * 100 >= n * 80 &&
                    (flatBg * 100 >= n * 20 || rowFlatTotals[ry] * 100 >= n * 45)
            }

            var ry0 = 0
            while (ry0 < rows) {
                if (!rowValid[ry0]) {
                    ry0++
                    continue
                }
                var ry1 = ry0
                while (ry1 + 1 < rows && rowValid[ry1 + 1]) {
                    ry1++
                }
                val bandRows = ry1 - ry0 + 1
                if (bandRows >= 4) {
                    var strokeRows = 0
                    var solidFlatRows = 0
                    val bandInkBucket = RgbClusterBucket(12, distThreshold = 32)
                    var bandInkTotal = 0
                    for (r in ry0..ry1) {
                        if (rowCrossings[r] >= 6 && rowNarrowStrokes[r] >= 3) {
                            strokeRows++
                        }
                        for (ci in rowInkBucket[r].centers.indices) {
                            val cnt = rowInkBucket[r].counts[ci]
                            bandInkTotal += cnt
                            repeat(cnt) { bandInkBucket.add(rowInkBucket[r].centers[ci]) }
                        }
                        val rowN = rowColCounts[r]
                        if (rowFlatBgCount[r] * 100 >= rowN * 65 &&
                            rowBgMatchCount[r] * 100 >= rowN * 75
                        ) {
                            solidFlatRows++
                        }
                    }
                    val (inkTopOnePct, inkTopTwoPct) = bandInkBucket.topTwoPcts(bandInkTotal)
                    if (strokeRows >= 3 &&
                        (inkTopOnePct >= 55 || (bandInkBucket.centers.size <= 3 && inkTopTwoPct >= 80))
                    ) {
                        return finish(true)
                    }
                    if (bandRows >= 6 && solidFlatRows == bandRows && ry0 >= 2 && ry1 <= rows - 3) {
                        val prevN = rowColCounts[ry0 - 1]
                        val nextN = rowColCounts[ry1 + 1]
                        val prevDrop = prevN > 0 && rowBgMatchCount[ry0 - 1] * 100 <= prevN * 35
                        val nextDrop = nextN > 0 && rowBgMatchCount[ry1 + 1] * 100 <= nextN * 35
                        if ((prevDrop && nextDrop) || (!hasDom || rgbDist(bandBg, domRgb) > 20)) {
                            return finish(true)
                        }
                    }
                }
                ry0 = ry1 + 1
            }
        }
        return finish(false)
    }

    private fun hasAxisAlignedPeriodicScanlineRepetition(
        aTop: Int,
        aBottom: Int,
        inL: Int,
        inR: Int,
        scanResult: OverlayAndScanResult,
        isCanvas: (Int) -> Boolean,
        pixelReader: (Int, Int) -> Int,
    ): Boolean {
        fun checkLinesForPeriodicity(
            lines: Array<IntArray>,
            lineLens: IntArray,
            minShiftIdx: Int,
        ): Boolean {
            if (lines.isEmpty()) return false
            val refLen = lineLens.minOrNull() ?: 0
            val maxShift = (refLen * 70) / 100
            if (refLen < 16 || maxShift < minShiftIdx) return false
            val minTot = maxOf(60, (lines.size * refLen) / 5)
            val mediumLimit = (refLen * 45) / 100

            for (d in minShiftIdx..maxShift) {
                var tot = 0
                var matchHit = 0
                var oscHit = 0
                var edgeHit = 0
                val matchedBucket = RgbClusterBucket(12, distThreshold = 24)
                val halfD = d / 2
                for (li in lines.indices) {
                    val arr = lines[li]
                    val len = lineLens[li]
                    if (d >= len) continue
                    for (i in 0 until (len - d)) {
                        val c0 = arr[i]
                        if (isCanvas(c0)) continue
                        val c1 = arr[i + d]
                        tot++
                        if (rgbDist(c0, c1) <= 12) {
                            matchHit++
                            matchedBucket.add(c0)
                            if (rgbDist(c0, arr[i + halfD]) > 16) {
                                oscHit++
                            }
                            if (i + 1 < len && rgbDist(c0, arr[i + 1]) >= 10) {
                                edgeHit++
                            }
                        }
                    }
                }
                if (tot < minTot || matchHit <= 0) continue
                val matchPct = (matchHit * 100) / tot
                val oscPct = (oscHit * 100) / tot
                val edgePct = (edgeHit * 100) / matchHit
                val clusters = matchedBucket.centers.size
                if (d <= mediumLimit) {
                    if (clusters >= 2 && ((matchPct >= 75 && oscPct >= 25) || (matchPct >= 85 && oscPct >= 18))) {
                        return true
                    }
                } else {
                    if (clusters >= 3 && matchPct >= 88 && oscPct >= 30 && edgePct >= 15) {
                        return true
                    }
                }
            }
            return false
        }

        // 1. Check horizontal periodicity on 12 already-cached rows (0 extra pixelReader calls)
        val hRows = Array(12) { idx -> scanResult.rowRgbGrid[idx * 2 + 1] }
        val hLens = IntArray(12) { idx -> scanResult.rowColCounts[idx * 2 + 1] }
        val minHIdx = maxOf(2, 4 / scanResult.stepX)
        if (checkLinesForPeriodicity(hRows, hLens, minHIdx)) {
            return true
        }

        // 2. Check vertical periodicity on 10 columns across [aTop + trim, aBottom - trim]
        val aH = (aBottom - aTop + 1).coerceAtLeast(1)
        val trimY = maxOf(3, aH / 28)
        val scanT = (aTop + trimY).coerceAtMost(aBottom)
        val scanB = (aBottom - trimY).coerceAtLeast(scanT)
        val scanH = (scanB - scanT).coerceAtLeast(1)
        val stepY = maxOf(1, scanH / 96)
        val maxColLen = (scanH / stepY) + 2
        val inW = (inR - inL).coerceAtLeast(1)
        val cols = 10
        val vCols = Array(cols) { IntArray(maxColLen) }
        val vLens = IntArray(cols)
        for (ci in 0 until cols) {
            val px = inL + (inW * ci) / (cols - 1)
            var n = 0
            var py = scanT
            while (py <= scanB && n < maxColLen) {
                vCols[ci][n] = pixelReader(px, py)
                n++
                py += stepY
            }
            vLens[ci] = n
        }
        val minVIdx = maxOf(2, 4 / stepY)
        return checkLinesForPeriodicity(vCols, vLens, minVIdx)
    }

    private class RgbClusterBucket(capacity: Int, private val distThreshold: Int = 20) {
        val centers = ArrayList<Int>(capacity)
        val counts = ArrayList<Int>(capacity)

        fun add(rgb: Int) {
            for (i in centers.indices) {
                if (rgbDist(rgb, centers[i]) <= distThreshold) {
                    counts[i] = counts[i] + 1
                    return
                }
            }
            centers.add(rgb)
            counts.add(1)
        }

        fun topTwoPcts(total: Int): Pair<Int, Int> {
            if (total <= 0 || counts.isEmpty()) return 100 to 100
            val sorted = counts.sortedDescending()
            val top1 = sorted[0]
            val top2 = top1 + sorted.getOrElse(1) { 0 }
            return ((top1 * 100) / total) to ((top2 * 100) / total)
        }

        fun significantCount(minCount: Int = 2): Int = counts.count { it >= minCount }
    }

    private class OpponentSpanTracker {
        private var minRG = 255
        private var maxRG = -255
        private var minGB = 255
        private var maxGB = -255
        private var minRB = 255
        private var maxRB = -255
        private var hasValue = false

        fun add(rgb: Int) {
            val r = (rgb shr 16) and 0xFF
            val g = (rgb shr 8) and 0xFF
            val b = rgb and 0xFF
            minRG = minOf(minRG, r - g)
            maxRG = maxOf(maxRG, r - g)
            minGB = minOf(minGB, g - b)
            maxGB = maxOf(maxGB, g - b)
            minRB = minOf(minRB, r - b)
            maxRB = maxOf(maxRB, r - b)
            hasValue = true
        }

        fun span(): Int = if (!hasValue) 0 else (maxRG - minRG) + (maxGB - minGB) + (maxRB - minRB)
    }

    private fun rgbDist(c1: Int, c2: Int): Int =
        abs(((c1 shr 16) and 0xFF) - ((c2 shr 16) and 0xFF)) +
            abs(((c1 shr 8) and 0xFF) - ((c2 shr 8) and 0xFF)) +
            abs((c1 and 0xFF) - (c2 and 0xFF))

    private fun rgbLuma(c: Int): Int =
        (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000

    private fun laplacianMax(c: Int, cL: Int, cR: Int, cT: Int, cB: Int): Int {
        val lapX = abs(((cL shr 16) and 0xFF) - 2 * ((c shr 16) and 0xFF) + ((cR shr 16) and 0xFF)) +
            abs(((cL shr 8) and 0xFF) - 2 * ((c shr 8) and 0xFF) + ((cR shr 8) and 0xFF)) +
            abs((cL and 0xFF) - 2 * (c and 0xFF) + (cR and 0xFF))
        val lapY = abs(((cT shr 16) and 0xFF) - 2 * ((c shr 16) and 0xFF) + ((cB shr 16) and 0xFF)) +
            abs(((cT shr 8) and 0xFF) - 2 * ((c shr 8) and 0xFF) + ((cB shr 8) and 0xFF)) +
            abs((cT and 0xFF) - 2 * (c and 0xFF) + (cB and 0xFF))
        return maxOf(lapX, lapY)
    }

    fun analyzeFullGrid(
        aLeft: Int,
        aTop: Int,
        aRight: Int,
        aBottom: Int,
        inL: Int,
        inT: Int,
        inR: Int,
        inB: Int,
        isCanvas: (Int) -> Boolean,
        pixelReader: (Int, Int) -> Int,
    ): AvatarFullGridTextureAnalysis {
        val inW = (inR - inL).coerceAtLeast(1)
        val inH = (inB - inT).coerceAtLeast(1)
        val fullGridRgb = IntArray(144)
        val fullGridPx = IntArray(144)
        val fullGridPy = IntArray(144)
        val fullGridIsFg = BooleanArray(144)

        val fullBucket = RgbClusterBucket(24)
        val quadBuckets = Array(4) { RgbClusterBucket(12) }
        val quadFg = IntArray(4)
        val quadMinLuma = IntArray(4) { 255 }
        val quadMaxLuma = IntArray(4)
        val quadMinR = IntArray(4) { 255 }
        val quadMaxR = IntArray(4)
        val quadMinG = IntArray(4) { 255 }
        val quadMaxG = IntArray(4)
        val quadMinB = IntArray(4) { 255 }
        val quadMaxB = IntArray(4)
        val fullOppSpan = OpponentSpanTracker()
        var fullFgTotal = 0

        for (iy in 0 until 12) {
            val py = inT + (inH * iy) / 11
            for (ix in 0 until 12) {
                val px = inL + (inW * ix) / 11
                val idx = iy * 12 + ix
                val rgb = pixelReader(px, py)
                fullGridRgb[idx] = rgb
                fullGridPx[idx] = px
                fullGridPy[idx] = py
                if (!isCanvas(rgb)) {
                    fullGridIsFg[idx] = true
                    fullFgTotal++
                    val qi = (if (iy < 6) 0 else 2) + (if (ix < 6) 0 else 1)
                    quadFg[qi]++
                    val r = (rgb shr 16) and 0xFF
                    val g = (rgb shr 8) and 0xFF
                    val b = rgb and 0xFF
                    fullOppSpan.add(rgb)
                    val luma = rgbLuma(rgb)
                    quadMinLuma[qi] = minOf(quadMinLuma[qi], luma)
                    quadMaxLuma[qi] = maxOf(quadMaxLuma[qi], luma)
                    quadMinR[qi] = minOf(quadMinR[qi], r)
                    quadMaxR[qi] = maxOf(quadMaxR[qi], r)
                    quadMinG[qi] = minOf(quadMinG[qi], g)
                    quadMaxG[qi] = maxOf(quadMaxG[qi], g)
                    quadMinB[qi] = minOf(quadMinB[qi], b)
                    quadMaxB[qi] = maxOf(quadMaxB[qi], b)
                    fullBucket.add(rgb)
                    quadBuckets[qi].add(rgb)
                }
            }
        }

        val domIdx = fullBucket.counts.indices.maxByOrNull { fullBucket.counts[it] } ?: -1
        val domRgb = if (domIdx >= 0) fullBucket.centers[domIdx] else 0
        val hasDom = fullFgTotal > 0 && domIdx >= 0

        // Secondary color distribution, spatial outer dispersion, and 1px neighbor coherence
        val nonDomBucket = RgbClusterBucket(20)
        val nonDomOppSpan = OpponentSpanTracker()
        val outerNonDomBucket = RgbClusterBucket(16)
        val outerQuadNonDom = IntArray(4)
        val blockNonDom = IntArray(16)
        val fgCoherentFlags = BooleanArray(144)
        var nonDomFgCount = 0
        var outerRingNonDomCount = 0
        var outermostRimNonDomCount = 0
        var nonDomCoherentCount = 0
        var fgCoherentCount = 0
        var minNonDomIx = 12
        var maxNonDomIx = -1
        var minNonDomIy = 12
        var maxNonDomIy = -1

        for (iy in 0 until 12) {
            for (ix in 0 until 12) {
                val idx = iy * 12 + ix
                if (!fullGridIsFg[idx] || !hasDom) continue
                val rgb = fullGridRgb[idx]
                val px = fullGridPx[idx]
                val py = fullGridPy[idx]
                val nL = pixelReader((px - 1).coerceAtLeast(aLeft), py)
                val nR = pixelReader((px + 1).coerceAtMost(aRight), py)
                val nT = pixelReader(px, (py - 1).coerceAtLeast(aTop))
                val nB = pixelReader(px, (py + 1).coerceAtMost(aBottom))
                var coherent28Neighbors = 0
                if (!isCanvas(nL) && rgbDist(nL, rgb) <= 28) coherent28Neighbors++
                if (!isCanvas(nR) && rgbDist(nR, rgb) <= 28) coherent28Neighbors++
                if (!isCanvas(nT) && rgbDist(nT, rgb) <= 28) coherent28Neighbors++
                if (!isCanvas(nB) && rgbDist(nB, rgb) <= 28) coherent28Neighbors++
                if (coherent28Neighbors >= 2) {
                    fgCoherentCount++
                    fgCoherentFlags[idx] = true
                }

                if (rgbDist(rgb, domRgb) <= 20) continue

                nonDomFgCount++
                nonDomBucket.add(rgb)
                nonDomOppSpan.add(rgb)
                minNonDomIx = minOf(minNonDomIx, ix)
                maxNonDomIx = maxOf(maxNonDomIx, ix)
                minNonDomIy = minOf(minNonDomIy, iy)
                maxNonDomIy = maxOf(maxNonDomIy, iy)

                val bi = (iy / 3) * 4 + (ix / 3)
                blockNonDom[bi]++

                val isOuterRing = ix <= 2 || ix >= 9 || iy <= 2 || iy >= 9
                if (isOuterRing) {
                    outerRingNonDomCount++
                    outerNonDomBucket.add(rgb)
                    val qi = (if (iy < 6) 0 else 2) + (if (ix < 6) 0 else 1)
                    outerQuadNonDom[qi]++
                    if (ix <= 1 || ix >= 10 || iy <= 1 || iy >= 10) {
                        outermostRimNonDomCount++
                    }
                }

                if (coherent28Neighbors >= 2) nonDomCoherentCount++
            }
        }

        // Residual tail details (excluding both primary dominant and secondary dominant clusters)
        val secDomIdx = nonDomBucket.counts.indices.maxByOrNull { nonDomBucket.counts[it] } ?: -1
        val secDomRgb = if (secDomIdx >= 0) nonDomBucket.centers[secDomIdx] else 0
        val hasSecDom = hasDom && secDomIdx >= 0
        val tailBucket = RgbClusterBucket(20)
        val tailOppSpan = OpponentSpanTracker()
        val tailQuads = IntArray(4)
        var tailFgCount = 0
        var tailOuterRingCount = 0
        var tailCoherentCount = 0
        if (hasSecDom) {
            for (iy in 0 until 12) {
                for (ix in 0 until 12) {
                    val idx = iy * 12 + ix
                    if (!fullGridIsFg[idx]) continue
                    val rgb = fullGridRgb[idx]
                    if (rgbDist(rgb, domRgb) <= 20 || rgbDist(rgb, secDomRgb) <= 20) continue
                    tailFgCount++
                    tailBucket.add(rgb)
                    tailOppSpan.add(rgb)
                    val qi = (if (iy < 6) 0 else 2) + (if (ix < 6) 0 else 1)
                    tailQuads[qi]++
                    if (ix <= 2 || ix >= 9 || iy <= 2 || iy >= 9) {
                        tailOuterRingCount++
                    }
                    if (fgCoherentFlags[idx]) tailCoherentCount++
                }
            }
        }

        // 10x10 interior Laplacian & texture color analysis
        val texStride = maxOf(2, minOf(inW, inH) / 24)
        val texBucket = RgbClusterBucket(24)
        val detailTexBucket = RgbClusterBucket(24)
        val texQuadHits = IntArray(4)
        val outerQuadTexHits = IntArray(4)
        var fullFlatCount = 0
        var fullSmoothLinearCount = 0
        var fullNonLinearTexCount = 0
        var nonDomTextureCount = 0
        var detailTexCount = 0

        for (iy in 1 until 11) {
            for (ix in 1 until 11) {
                val idx = iy * 12 + ix
                val px = fullGridPx[idx]
                val py = fullGridPy[idx]
                val c = fullGridRgb[idx]
                val cL = pixelReader((px - texStride).coerceAtLeast(aLeft), py)
                val cR = pixelReader((px + texStride).coerceAtMost(aRight), py)
                val cT = pixelReader(px, (py - texStride).coerceAtLeast(aTop))
                val cB = pixelReader(px, (py + texStride).coerceAtMost(aBottom))
                val dS = maxOf(rgbDist(c, cL), rgbDist(c, cR), rgbDist(c, cT), rgbDist(c, cB))
                val lapMax = laplacianMax(c, cL, cR, cT, cB)
                if (dS <= 4) {
                    fullFlatCount++
                } else if (lapMax <= 6) {
                    fullSmoothLinearCount++
                }
                if (lapMax >= 8) {
                    fullNonLinearTexCount++
                    val qi = (if (iy < 6) 0 else 2) + (if (ix < 6) 0 else 1)
                    texQuadHits[qi]++
                    if (ix !in 3..8 || iy !in 3..8) {
                        outerQuadTexHits[qi]++
                    }
                    texBucket.add(c)

                    if (hasDom) {
                        val cIsNonDom = !isCanvas(c) && rgbDist(c, domRgb) > 20
                        if (cIsNonDom) {
                            nonDomTextureCount++
                            detailTexCount++
                            detailTexBucket.add(c)
                        } else {
                            var bestNb = 0
                            var bestDist = 20
                            val nbs = intArrayOf(cL, cR, cT, cB)
                            for (nb in nbs) {
                                if (!isCanvas(nb)) {
                                    val d = rgbDist(nb, domRgb)
                                    if (d > bestDist) {
                                        bestDist = d
                                        bestNb = nb
                                    }
                                }
                            }
                            if (bestDist > 20) {
                                detailTexCount++
                                detailTexBucket.add(bestNb)
                            }
                        }
                    }
                }
            }
        }

        // 3x3 local-mean 6x6 subgrid to reject pixel noise and verify macro non-linear structure
        val smoothRgb = IntArray(36)
        val smoothBucket = RgbClusterBucket(16)
        val smoothNonDomBucket = RgbClusterBucket(16)
        val smoothQuadBuckets = Array(4) { RgbClusterBucket(8) }
        val smoothQuadNonDom = IntArray(4)
        var smoothNonDomCount = 0
        val tailSmoothBucket = RgbClusterBucket(16)
        val tailSmoothQuads = IntArray(4)
        var tailSmoothCount = 0

        for (sy in 0 until 6) {
            val iy = SUBGRID_6X6_INDICES[sy]
            for (sx in 0 until 6) {
                val ix = SUBGRID_6X6_INDICES[sx]
                val idx = iy * 12 + ix
                val px = fullGridPx[idx]
                val py = fullGridPy[idx]
                val c0 = fullGridRgb[idx]
                var sumR = (c0 shr 16) and 0xFF
                var sumG = (c0 shr 8) and 0xFF
                var sumB = c0 and 0xFF
                for (dy in -1..1) {
                    val ny = (py + dy).coerceIn(aTop, aBottom)
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = (px + dx).coerceIn(aLeft, aRight)
                        val nc = pixelReader(nx, ny)
                        sumR += (nc shr 16) and 0xFF
                        sumG += (nc shr 8) and 0xFF
                        sumB += nc and 0xFF
                    }
                }
                val sRgb = (0xFF shl 24) or ((sumR / 9) shl 16) or ((sumG / 9) shl 8) or (sumB / 9)
                smoothRgb[sy * 6 + sx] = sRgb
                if (!isCanvas(sRgb)) {
                    smoothBucket.add(sRgb)
                    val qi = (if (sy < 3) 0 else 2) + (if (sx < 3) 0 else 1)
                    smoothQuadBuckets[qi].add(sRgb)
                    if (hasDom && rgbDist(sRgb, domRgb) > 20) {
                        smoothNonDomCount++
                        smoothQuadNonDom[qi]++
                        smoothNonDomBucket.add(sRgb)
                        if (hasSecDom && rgbDist(sRgb, secDomRgb) > 20) {
                            tailSmoothCount++
                            tailSmoothBucket.add(sRgb)
                            tailSmoothQuads[qi]++
                        }
                    }
                }
            }
        }

        var smoothActiveQuadrants = 0
        for (qi in 0 until 4) {
            if (smoothQuadNonDom[qi] >= 2 || smoothQuadBuckets[qi].centers.size >= 2) {
                smoothActiveQuadrants++
            }
        }
        var smoothNonLinearTexCount = 0
        for (sy in 1..4) {
            for (sx in 1..4) {
                val lap = laplacianMax(
                    smoothRgb[sy * 6 + sx],
                    smoothRgb[sy * 6 + (sx - 1)],
                    smoothRgb[sy * 6 + (sx + 1)],
                    smoothRgb[(sy - 1) * 6 + sx],
                    smoothRgb[(sy + 1) * 6 + sx],
                )
                if (lap >= 8) smoothNonLinearTexCount++
            }
        }

        // Anti-periodicity over full and non-dominant points (H/V + diagonal + slanted),
        // distinguishing true oscillatory/harmonic/multi-directional tiling from smooth local patches.
        var maxPeriodicMatchPct = 0
        var maxLargeShiftPeriodicMatchPct = 0
        var maxLargeShiftOscPeriodicMatchPct = 0
        var maxNonDomPeriodicMatchPct = 0
        var maxNonDomOscPeriodicMatchPct = 0
        var maxNonDomHarmonicPeriodicMatchPct = 0
        var nonDomPeriodicDirMask = 0
        var sawNonDomPeriodicSample = false
        for ((sx, sy) in PERIODIC_SHIFT_PAIRS) {
            var tot = 0
            var hit = 0
            var fullOscHit = 0
            var nonDomTot = 0
            var nonDomHit = 0
            var nonDomOscHit = 0
            var nonDomHarmonicTot = 0
            var nonDomHarmonicOscHit = 0
            val matchedNonDomBucket = RgbClusterBucket(8)
            val harmonicOscBucket = RgbClusterBucket(8)
            val isLargeShift = abs(sx) + abs(sy) >= 10
            val dirBucket = periodicDirBucket(sx, sy)
            for (iy in PERIODIC_GRID_INDICES) {
                for (ix in PERIODIC_GRID_INDICES) {
                    val idx = iy * 12 + ix
                    val px = fullGridPx[idx]
                    val py = fullGridPy[idx]
                    val nx = px + sx
                    val ny = py + sy
                    if (nx !in inL..inR || ny !in inT..inB) continue
                    val srcRgb = fullGridRgb[idx]
                    val dstRgb = pixelReader(nx, ny)
                    tot++
                    val fullMatched = rgbDist(srcRgb, dstRgb) <= 10
                    if (fullMatched) {
                        hit++
                        if (isLargeShift && rgbDist(srcRgb, pixelReader(px + sx / 2, py + sy / 2)) > 16) {
                            fullOscHit++
                        }
                    }
                    if (isLargeShift && hasDom && fullGridIsFg[idx] && rgbDist(srcRgb, domRgb) > 20) {
                        nonDomTot++
                        val matched = rgbDist(srcRgb, dstRgb) <= 14
                        val hx = px + 2 * sx
                        val hy = py + 2 * sy
                        val hasHarmonic = hx in inL..inR && hy in inT..inB
                        if (hasHarmonic) nonDomHarmonicTot++
                        if (matched) {
                            nonDomHit++
                            matchedNonDomBucket.add(srcRgb)
                            val midRgb1 = pixelReader(px + sx / 2, py + sy / 2)
                            val oscHalf1 = rgbDist(srcRgb, midRgb1) > 16
                            if (oscHalf1) {
                                nonDomOscHit++
                            }
                            if (hasHarmonic && rgbDist(srcRgb, pixelReader(hx, hy)) <= 16) {
                                val oscHalf2 = rgbDist(srcRgb, pixelReader(px + (3 * sx) / 2, py + (3 * sy) / 2)) > 16
                                if (oscHalf1 || oscHalf2) {
                                    nonDomHarmonicOscHit++
                                    harmonicOscBucket.add(srcRgb)
                                }
                            }
                        }
                    }
                }
            }
            if (tot >= 16) {
                val pct = (hit * 100) / tot
                maxPeriodicMatchPct = maxOf(maxPeriodicMatchPct, pct)
                if (isLargeShift) {
                    maxLargeShiftPeriodicMatchPct = maxOf(maxLargeShiftPeriodicMatchPct, pct)
                    maxLargeShiftOscPeriodicMatchPct = maxOf(maxLargeShiftOscPeriodicMatchPct, (fullOscHit * 100) / tot)
                }
            }
            if (isLargeShift && nonDomTot >= 8) {
                sawNonDomPeriodicSample = true
                val nonDomMatchPct = (nonDomHit * 100) / nonDomTot
                val nonDomOscPct = (nonDomOscHit * 100) / nonDomTot
                val validHarmonic = nonDomHarmonicTot >= 8 && harmonicOscBucket.centers.size >= 2
                val nonDomHarmonicPct = if (validHarmonic) (nonDomHarmonicOscHit * 100) / nonDomHarmonicTot else 0
                maxNonDomPeriodicMatchPct = maxOf(maxNonDomPeriodicMatchPct, nonDomMatchPct)
                maxNonDomOscPeriodicMatchPct = maxOf(maxNonDomOscPeriodicMatchPct, nonDomOscPct)
                maxNonDomHarmonicPeriodicMatchPct = maxOf(maxNonDomHarmonicPeriodicMatchPct, nonDomHarmonicPct)
                if (nonDomMatchPct >= 58 &&
                    (nonDomOscHit >= maxOf(2, nonDomHit / 4) ||
                        (validHarmonic && nonDomHarmonicPct >= 50) ||
                        (matchedNonDomBucket.significantCount(minCount = 2) >= 2 && nonDomOscHit >= 2))
                ) {
                    nonDomPeriodicDirMask = nonDomPeriodicDirMask or (1 shl dirBucket)
                }
            }
        }
        val nonDomPeriodicDirCount = Integer.bitCount(nonDomPeriodicDirMask)
        val scanResult = detectOverlayTextBannerOrFlatCard(
            aLeft = aLeft,
            aTop = aTop,
            aRight = aRight,
            aBottom = aBottom,
            inL = inL,
            inT = inT,
            inR = inR,
            inB = inB,
            domRgb = domRgb,
            hasDom = hasDom,
            isCanvas = isCanvas,
            pixelReader = pixelReader,
        )
        val hasOverlayTextBannerOrFlatCard = scanResult.hasOverlayTextBannerOrFlatCard
        val hasAxisAlignedPeriodicPattern = hasAxisAlignedPeriodicScanlineRepetition(
            aTop = aTop,
            aBottom = aBottom,
            inL = inL,
            inR = inR,
            scanResult = scanResult,
            isCanvas = isCanvas,
            pixelReader = pixelReader,
        )

        val fullNonCanvasPct = (fullFgTotal * 100) / 144
        val minQuadNonCanvasPct = ((quadFg.minOrNull() ?: 0) * 100) / 36
        var activeMultiToneQuadrants = 0
        for (qi in 0 until 4) {
            val qMaxC = quadBuckets[qi].counts.maxOrNull() ?: 0
            val qNonDom = (quadFg[qi] - qMaxC).coerceAtLeast(0)
            val qLumaSpread = if (quadFg[qi] > 0) quadMaxLuma[qi] - quadMinLuma[qi] else 0
            val qColorSpan = if (quadFg[qi] > 0) {
                (quadMaxR[qi] - quadMinR[qi]) + (quadMaxG[qi] - quadMinG[qi]) + (quadMaxB[qi] - quadMinB[qi])
            } else {
                0
            }
            if (quadFg[qi] >= 20 &&
                quadBuckets[qi].centers.size >= 3 &&
                qNonDom >= 8 &&
                (qLumaSpread >= 12 || qColorSpan >= 20) &&
                texQuadHits[qi] >= 5
            ) {
                activeMultiToneQuadrants++
            }
        }

        var outerActiveQuadrants = 0
        for (qi in 0 until 4) {
            if (outerQuadNonDom[qi] >= 3 && outerQuadTexHits[qi] >= 2) {
                outerActiveQuadrants++
            }
        }
        var outerActiveDetailBlocks = 0
        var outerCornerDetailBlocks = 0
        for (by in 0..3) {
            for (bx in 0..3) {
                if (bx in 1..2 && by in 1..2) continue
                if (blockNonDom[by * 4 + bx] >= 2) {
                    outerActiveDetailBlocks++
                    if ((bx == 0 || bx == 3) && (by == 0 || by == 3)) {
                        outerCornerDetailBlocks++
                    }
                }
            }
        }

        val (fullDominantClusterPct, fullTopTwoClustersPct) = fullBucket.topTwoPcts(fullFgTotal)
        val (texTopOnePct, texTopTwoPct) = texBucket.topTwoPcts(fullNonLinearTexCount)
        val (nonDomTopOnePct, nonDomTopTwoPct) = nonDomBucket.topTwoPcts(nonDomFgCount)
        val (detailTexTopOnePct, detailTexTopTwoPct) = detailTexBucket.topTwoPcts(detailTexCount)
        val nonDomSpanX = if (maxNonDomIx >= minNonDomIx) maxNonDomIx - minNonDomIx else 0
        val nonDomSpanY = if (maxNonDomIy >= minNonDomIy) maxNonDomIy - minNonDomIy else 0
        val nonDomCoherentPct = if (nonDomFgCount > 0) (nonDomCoherentCount * 100) / nonDomFgCount else 0
        val fgCoherentPct = if (fullFgTotal > 0) (fgCoherentCount * 100) / fullFgTotal else 0
        val tailActiveQuadrants = tailQuads.count { it >= 2 }
        val tailCoherentPct = if (tailFgCount > 0) (tailCoherentCount * 100) / tailFgCount else 0
        val tailSmoothActiveQuadrants = tailSmoothQuads.count { it >= 1 }

        return AvatarFullGridTextureAnalysis(
            fullGridSampleCount = 144,
            fullGridNonCanvasPct = fullNonCanvasPct,
            fullGridMinQuadrantNonCanvasPct = minQuadNonCanvasPct,
            fullGridActiveMultiToneQuadrants = activeMultiToneQuadrants,
            fullGridClusterCount = fullBucket.centers.size,
            fullGridSignificantClusterCount = fullBucket.significantCount(),
            fullGridDominantClusterPct = fullDominantClusterPct,
            fullGridTopTwoClustersPct = fullTopTwoClustersPct,
            fullGridOpponentColorSpan = fullOppSpan.span(),
            fullGridFlatCount = fullFlatCount,
            fullGridSmoothLinearCount = fullSmoothLinearCount,
            fullGridNonLinearTextureCount = fullNonLinearTexCount,
            fullGridTextureClusterCount = texBucket.centers.size,
            fullGridTextureTopOnePct = texTopOnePct,
            fullGridTextureTopTwoPct = texTopTwoPct,
            fullGridMaxPeriodicMatchPct = maxPeriodicMatchPct,
            dominantDispersedProof = AvatarDominantDispersedTextureProof(
                dominantClusterPct = fullDominantClusterPct,
                nonDomFgCount = nonDomFgCount,
                nonDomClusterCount = nonDomBucket.centers.size,
                nonDomSignificantClusterCount = nonDomBucket.significantCount(),
                nonDomTopOnePct = nonDomTopOnePct,
                nonDomTopTwoPct = nonDomTopTwoPct,
                nonDomOpponentColorSpan = nonDomOppSpan.span(),
                nonDomTextureCount = nonDomTextureCount,
                nonDomTextureClusterCount = detailTexBucket.centers.size,
                nonDomTextureTopOnePct = detailTexTopOnePct,
                nonDomTextureTopTwoPct = detailTexTopTwoPct,
                outerRingNonDomCount = outerRingNonDomCount,
                outerRingNonDomClusterCount = outerNonDomBucket.centers.size,
                outerActiveQuadrants = outerActiveQuadrants,
                outerActiveDetailBlocks = outerActiveDetailBlocks,
                nonDomSpanX = nonDomSpanX,
                nonDomSpanY = nonDomSpanY,
                nonDomCoherentPct = nonDomCoherentPct,
                smoothNonDomCount = smoothNonDomCount,
                smoothClusterCount = smoothBucket.centers.size,
                smoothSignificantClusterCount = smoothBucket.significantCount(),
                smoothNonDomClusterCount = smoothNonDomBucket.centers.size,
                smoothActiveQuadrants = smoothActiveQuadrants,
                smoothNonLinearTextureCount = smoothNonLinearTexCount,
                maxNonDomPeriodicMatchPct = if (sawNonDomPeriodicSample) maxNonDomPeriodicMatchPct else 100,
                fgCoherentPct = fgCoherentPct,
                maxLargeShiftPeriodicMatchPct = maxLargeShiftPeriodicMatchPct,
                outerCornerDetailBlocks = outerCornerDetailBlocks,
                outermostRimNonDomCount = outermostRimNonDomCount,
                maxNonDomOscPeriodicMatchPct = if (sawNonDomPeriodicSample) maxNonDomOscPeriodicMatchPct else 100,
                maxNonDomHarmonicPeriodicMatchPct = if (sawNonDomPeriodicSample) maxNonDomHarmonicPeriodicMatchPct else 100,
                nonDomPeriodicDirCount = if (sawNonDomPeriodicSample) nonDomPeriodicDirCount else 6,
                hasOverlayTextBannerOrFlatCard = hasOverlayTextBannerOrFlatCard,
                tailFgCount = tailFgCount,
                tailClusterCount = tailBucket.centers.size,
                tailSignificantClusterCount = tailBucket.significantCount(),
                tailOpponentColorSpan = tailOppSpan.span(),
                tailActiveQuadrants = tailActiveQuadrants,
                tailOuterRingCount = tailOuterRingCount,
                tailCoherentPct = tailCoherentPct,
                tailSmoothCount = tailSmoothCount,
                tailSmoothClusterCount = tailSmoothBucket.centers.size,
                tailSmoothActiveQuadrants = tailSmoothActiveQuadrants,
                hasAxisAlignedPeriodicPattern = hasAxisAlignedPeriodicPattern,
                maxLargeShiftOscPeriodicMatchPct = maxLargeShiftOscPeriodicMatchPct,
            ),
        )
    }

    fun hasValidBalancedSamples(avatarInnerSamples: IntArray): Boolean {
        if (avatarInnerSamples.size < 36) return false
        val bucket = RgbClusterBucket(16)
        val oppSpan = OpponentSpanTracker()
        for (i in 0 until 36) {
            val rgb = avatarInnerSamples[i]
            bucket.add(rgb)
            oppSpan.add(rgb)
        }
        val sortedCounts = bucket.counts.sortedDescending()
        val top1 = sortedCounts.getOrElse(0) { 36 }
        val top2 = top1 + sortedCounts.getOrElse(1) { 0 }
        val innerLapHits = countInnerSampleLapHits(avatarInnerSamples)
        return bucket.centers.size >= 6 &&
            top1 <= 16 &&
            top2 <= 24 &&
            oppSpan.span() >= 48 &&
            innerLapHits >= 5
    }

    fun hasValidDominantDispersedSamples(avatarInnerSamples: IntArray): Boolean {
        if (avatarInnerSamples.size < 36) return false
        val bucket = RgbClusterBucket(16)
        val oppSpan = OpponentSpanTracker()
        for (i in 0 until 36) {
            val rgb = avatarInnerSamples[i]
            bucket.add(rgb)
            oppSpan.add(rgb)
        }
        val domIdx = bucket.counts.indices.maxByOrNull { bucket.counts[it] } ?: return false
        val domRgb = bucket.centers[domIdx]
        val top1 = bucket.counts[domIdx]
        val innerLapHits = countInnerSampleLapHits(avatarInnerSamples)
        if (bucket.centers.size < 6 || top1 > 28 || oppSpan.span() < 48 || innerLapHits < 5) {
            return false
        }

        val nonDomBucket = RgbClusterBucket(12)
        val nonDomOppSpan = OpponentSpanTracker()
        val outerRingQuads = BooleanArray(4)
        val nonCenterQuadCounts = IntArray(4)
        var nonDomCount = 0
        var outerRingNonDom = 0
        var minIx = 6
        var maxIx = -1
        var minIy = 6
        var maxIy = -1

        for (iy in 0 until 6) {
            for (ix in 0 until 6) {
                val rgb = avatarInnerSamples[iy * 6 + ix]
                if (rgbDist(rgb, domRgb) <= 20) continue
                nonDomCount++
                nonDomBucket.add(rgb)
                nonDomOppSpan.add(rgb)
                minIx = minOf(minIx, ix)
                maxIx = maxOf(maxIx, ix)
                minIy = minOf(minIy, iy)
                maxIy = maxOf(maxIy, iy)
                val qi = (if (iy < 3) 0 else 2) + (if (ix < 3) 0 else 1)
                if (ix == 0 || ix == 5 || iy == 0 || iy == 5) {
                    outerRingNonDom++
                    outerRingQuads[qi] = true
                }
                if (ix !in 2..3 || iy !in 2..3) {
                    nonCenterQuadCounts[qi]++
                }
            }
        }
        if (nonDomCount < 8 || nonDomBucket.centers.size < 4 || nonDomOppSpan.span() < 32) {
            return false
        }
        val secDomIdx = nonDomBucket.counts.indices.maxByOrNull { nonDomBucket.counts[it] } ?: return false
        val secDomRgb = nonDomBucket.centers[secDomIdx]
        val nonDomTop1 = nonDomBucket.counts[secDomIdx]
        val distributionOk = if (nonDomTop1 * 100 <= nonDomCount * 60) {
            true
        } else if (nonDomTop1 * 100 <= nonDomCount * 78) {
            val tailBucket = RgbClusterBucket(12)
            val tailOppSpan = OpponentSpanTracker()
            val tailQuads = BooleanArray(4)
            var tailCount = 0
            for (iy in 0 until 6) {
                for (ix in 0 until 6) {
                    val rgb = avatarInnerSamples[iy * 6 + ix]
                    if (rgbDist(rgb, domRgb) <= 20 || rgbDist(rgb, secDomRgb) <= 20) continue
                    tailCount++
                    tailBucket.add(rgb)
                    tailOppSpan.add(rgb)
                    val qi = (if (iy < 3) 0 else 2) + (if (ix < 3) 0 else 1)
                    tailQuads[qi] = true
                }
            }
            tailCount >= 4 &&
                tailBucket.centers.size >= 3 &&
                tailOppSpan.span() >= 24 &&
                tailQuads.count { it } >= 2
        } else {
            false
        }
        if (!distributionOk) {
            return false
        }
        val outerRingQuadsHit = outerRingQuads.count { it }
        val nonCenterQuadsHit = nonCenterQuadCounts.count { it >= 2 }
        val spanX = if (maxIx >= minIx) maxIx - minIx else 0
        val spanY = if (maxIy >= minIy) maxIy - minIy else 0
        return outerRingNonDom >= 4 &&
            outerRingQuadsHit >= 2 &&
            nonCenterQuadsHit >= 3 &&
            spanX >= 3 &&
            spanY >= 3
    }

    private fun countInnerSampleLapHits(samples: IntArray): Int {
        var hits = 0
        for (iy in 1..4) {
            for (ix in 1..4) {
                val lap = laplacianMax(
                    samples[iy * 6 + ix],
                    samples[iy * 6 + (ix - 1)],
                    samples[iy * 6 + (ix + 1)],
                    samples[(iy - 1) * 6 + ix],
                    samples[(iy + 1) * 6 + ix],
                )
                if (lap >= 12) hits++
            }
        }
        return hits
    }
}
