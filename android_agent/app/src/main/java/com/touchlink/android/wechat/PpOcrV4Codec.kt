package com.touchlink.android.wechat

import kotlin.math.ceil

internal object PpOcrV4Codec {

    const val ASSET_MODEL_PATH = "ocr_second_pass/ppocrv4_rec_infer.onnx"
    const val INPUT_HEIGHT = 48
    const val MIN_PADDED_WIDTH = 320
    const val MAX_RESIZED_WIDTH = 640
    const val DEFAULT_CROP_EXPAND_RATIO = 0.12f
    const val MAX_SECOND_PASS_LINES = 24

    fun computeExpandedCropRect(
        boundsNorm: IntArray,
        widthPx: Int,
        heightPx: Int,
        expandRatio: Float = DEFAULT_CROP_EXPAND_RATIO,
    ): IntArray? {
        if (boundsNorm.size != 4 || widthPx <= 0 || heightPx <= 0) return null
        val x1Px = ((boundsNorm[0].coerceIn(0, 1000) * widthPx) / 1000).coerceIn(0, widthPx - 1)
        val y1Px = ((boundsNorm[1].coerceIn(0, 1000) * heightPx) / 1000).coerceIn(0, heightPx - 1)
        val x2Px = ((boundsNorm[2].coerceIn(0, 1000) * widthPx) / 1000).coerceIn(0, widthPx)
        val y2Px = ((boundsNorm[3].coerceIn(0, 1000) * heightPx) / 1000).coerceIn(0, heightPx)
        if (x2Px <= x1Px || y2Px <= y1Px) return null
        val pad = if (expandRatio > 0.0f) ((y2Px - y1Px) * expandRatio).toInt() else 0
        val left = (x1Px - pad).coerceIn(0, widthPx - 1)
        val top = (y1Px - pad).coerceIn(0, heightPx - 1)
        val right = (x2Px + pad).coerceIn(left + 1, widthPx)
        val bottom = (y2Px + pad).coerceIn(top + 1, heightPx)
        return intArrayOf(left, top, right, bottom)
    }

    fun computeTargetWidth(cropW: Int, cropH: Int): Int {
        if (cropW <= 0 || cropH <= 0) return 1
        return ceil(INPUT_HEIGHT.toDouble() * cropW.toDouble() / cropH.toDouble())
            .toInt()
            .coerceIn(1, MAX_RESIZED_WIDTH)
    }

    fun sampleAndEncodeBgrNchw(
        widthPx: Int,
        heightPx: Int,
        pixelReader: (px: Int, py: Int) -> Int,
        cropRect: IntArray,
        shouldAbort: () -> Boolean = { false },
    ): Pair<Int, FloatArray>? {
        if (shouldAbort() || cropRect.size != 4 || widthPx <= 0 || heightPx <= 0) return null
        val left = cropRect[0].coerceIn(0, widthPx - 1)
        val top = cropRect[1].coerceIn(0, heightPx - 1)
        val right = cropRect[2].coerceIn(left + 1, widthPx)
        val bottom = cropRect[3].coerceIn(top + 1, heightPx)
        val cropW = right - left
        val cropH = bottom - top
        if (cropW <= 0 || cropH <= 0) return null

        val targetW = computeTargetWidth(cropW, cropH)
        val paddedW = maxOf(targetW, MIN_PADDED_WIDTH)
        val planeSize = INPUT_HEIGHT * paddedW
        val tensor = FloatArray(3 * planeSize)

        for (dy in 0 until INPUT_HEIGHT) {
            if (shouldAbort()) return null
            val srcYPos = ((dy + 0.5) * cropH / INPUT_HEIGHT - 0.5).coerceIn(0.0, (cropH - 1).toDouble())
            val y0 = top + srcYPos.toInt().coerceIn(0, cropH - 1)
            val y1 = (y0 + 1).coerceAtMost(bottom - 1)
            val fy = (srcYPos - srcYPos.toInt()).toFloat()
            val iy = 1.0f - fy
            val rowOffset = dy * paddedW

            for (dx in 0 until targetW) {
                val srcXPos = ((dx + 0.5) * cropW / targetW - 0.5).coerceIn(0.0, (cropW - 1).toDouble())
                val x0 = left + srcXPos.toInt().coerceIn(0, cropW - 1)
                val x1 = (x0 + 1).coerceAtMost(right - 1)
                val fx = (srcXPos - srcXPos.toInt()).toFloat()
                val ix = 1.0f - fx

                val c00 = pixelReader(x0, y0)
                val c10 = pixelReader(x1, y0)
                val c01 = pixelReader(x0, y1)
                val c11 = pixelReader(x1, y1)

                val w00 = ix * iy
                val w10 = fx * iy
                val w01 = ix * fy
                val w11 = fx * fy

                val b = ((c00 and 0xFF) * w00 +
                    (c10 and 0xFF) * w10 +
                    (c01 and 0xFF) * w01 +
                    (c11 and 0xFF) * w11) / 127.5f - 1.0f
                val g = (((c00 ushr 8) and 0xFF) * w00 +
                    ((c10 ushr 8) and 0xFF) * w10 +
                    ((c01 ushr 8) and 0xFF) * w01 +
                    ((c11 ushr 8) and 0xFF) * w11) / 127.5f - 1.0f
                val r = (((c00 ushr 16) and 0xFF) * w00 +
                    ((c10 ushr 16) and 0xFF) * w10 +
                    ((c01 ushr 16) and 0xFF) * w01 +
                    ((c11 ushr 16) and 0xFF) * w11) / 127.5f - 1.0f

                val idx = rowOffset + dx
                tensor[idx] = b
                tensor[planeSize + idx] = g
                tensor[2 * planeSize + idx] = r
            }
        }
        return paddedW to tensor
    }

    fun parseCharacterDictionary(characterMeta: String): List<String> {
        val cleaned = characterMeta.replace("\r\n", "\n").trimEnd('\n')
        val lines = if (cleaned.isEmpty()) emptyList() else cleaned.split('\n')
        return ArrayList<String>(lines.size + 2).apply {
            add("")
            addAll(lines)
            add(" ")
        }
    }

    fun decodeCtcGreedy(
        logits: FloatArray,
        timeSteps: Int,
        vocabSize: Int,
        dictionary: List<String>,
    ): LocalScreenOcrCapture.SecondaryLineResult {
        if (timeSteps <= 0 || vocabSize <= 0 || logits.size < timeSteps * vocabSize) {
            return LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
        }
        val sb = StringBuilder()
        var prevIdx = -1
        var probSum = 0.0
        var probCount = 0
        for (t in 0 until timeSteps) {
            val base = t * vocabSize
            var bestIdx = 0
            var bestProb = logits[base]
            for (v in 1 until vocabSize) {
                val p = logits[base + v]
                if (p.isFinite() && (!bestProb.isFinite() || p > bestProb)) {
                    bestProb = p
                    bestIdx = v
                }
            }
            val isDuplicate = t > 0 && bestIdx == prevIdx
            prevIdx = bestIdx
            if (bestIdx != 0 && !isDuplicate && bestIdx < dictionary.size && bestProb.isFinite()) {
                sb.append(dictionary[bestIdx])
                probSum += bestProb.toDouble()
                probCount++
            }
        }
        if (probCount == 0) {
            return LocalScreenOcrCapture.SecondaryLineResult("", 0.0f)
        }
        val avgConf = LocalScreenOcrCapture.sanitizeOcrConfidence((probSum / probCount).toFloat())
        return LocalScreenOcrCapture.SecondaryLineResult(sb.toString(), avgConf)
    }
}
