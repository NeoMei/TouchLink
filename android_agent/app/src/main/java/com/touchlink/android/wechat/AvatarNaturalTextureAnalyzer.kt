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
) {
    fun hasSmoothMacroTexture(): Boolean =
        fgCoherentPct >= 55 &&
            smoothClusterCount >= 5 &&
            smoothSignificantClusterCount >= 3 &&
            smoothNonLinearTextureCount >= 5

    fun isValid(fullProof: AvatarSilhouetteProof): Boolean =
        fullProof.hasBaseOversizeNaturalTextureFields() &&
            hasSmoothMacroTexture() &&
            dominantClusterPct <= 80 &&
            fullProof.fullGridTopTwoClustersPct <= 90 &&
            nonDomFgCount >= 24 &&
            nonDomClusterCount >= 6 &&
            nonDomSignificantClusterCount >= 4 &&
            nonDomTopOnePct <= 58 &&
            nonDomTopTwoPct <= 80 &&
            nonDomOpponentColorSpan >= 36 &&
            nonDomTextureCount >= 10 &&
            nonDomTextureClusterCount >= 6 &&
            nonDomTextureTopOnePct <= 48 &&
            nonDomTextureTopTwoPct <= 72 &&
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
            maxLargeShiftPeriodicMatchPct <= 78 &&
            maxNonDomPeriodicMatchPct <= 58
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
        4 to 0, 5 to 0, 6 to 0, 7 to 0, 8 to 0, 9 to 0, 10 to 0, 12 to 0, 14 to 0, 15 to 0, 16 to 0,
        0 to 4, 0 to 5, 0 to 6, 0 to 7, 0 to 8, 0 to 9, 0 to 10, 0 to 12, 0 to 14, 0 to 15, 0 to 16,
        5 to 5, 6 to 6, 7 to 7, 8 to 8, 9 to 9, 10 to 10, 12 to 12,
        5 to -5, 6 to -6, 7 to -7, 8 to -8, 9 to -9, 10 to -10, 12 to -12,
        6 to 3, 6 to -3, 8 to 4, 8 to -4, 3 to 6, -3 to 6, 4 to 8, 4 to -8, -4 to 8,
    )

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
                if (coherent28Neighbors >= 2) fgCoherentCount++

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

        // Anti-periodicity over full and non-dominant points (H/V + diagonal + slanted)
        var maxPeriodicMatchPct = 0
        var maxLargeShiftPeriodicMatchPct = 0
        var maxNonDomPeriodicMatchPct = 0
        var sawNonDomPeriodicSample = false
        for ((sx, sy) in PERIODIC_SHIFT_PAIRS) {
            var tot = 0
            var hit = 0
            var nonDomTot = 0
            var nonDomHit = 0
            val isLargeShift = abs(sx) + abs(sy) >= 10
            for (iy in PERIODIC_GRID_INDICES) {
                for (ix in PERIODIC_GRID_INDICES) {
                    val idx = iy * 12 + ix
                    val nx = fullGridPx[idx] + sx
                    val ny = fullGridPy[idx] + sy
                    if (nx !in inL..inR || ny !in inT..inB) continue
                    val srcRgb = fullGridRgb[idx]
                    val dstRgb = pixelReader(nx, ny)
                    tot++
                    if (rgbDist(srcRgb, dstRgb) <= 10) hit++
                    if (isLargeShift && hasDom && fullGridIsFg[idx] && rgbDist(srcRgb, domRgb) > 20) {
                        nonDomTot++
                        if (rgbDist(srcRgb, dstRgb) <= 14) nonDomHit++
                    }
                }
            }
            if (tot >= 16) {
                val pct = (hit * 100) / tot
                maxPeriodicMatchPct = maxOf(maxPeriodicMatchPct, pct)
                if (isLargeShift) {
                    maxLargeShiftPeriodicMatchPct = maxOf(maxLargeShiftPeriodicMatchPct, pct)
                }
            }
            if (isLargeShift && nonDomTot >= 8) {
                sawNonDomPeriodicSample = true
                maxNonDomPeriodicMatchPct = maxOf(maxNonDomPeriodicMatchPct, (nonDomHit * 100) / nonDomTot)
            }
        }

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
        val nonDomTop1 = nonDomBucket.counts.maxOrNull() ?: nonDomCount
        if (nonDomTop1 * 100 > nonDomCount * 60) {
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
