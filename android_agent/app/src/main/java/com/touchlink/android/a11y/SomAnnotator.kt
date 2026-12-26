package com.touchlink.android.a11y

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.Base64
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Native Android Set-of-Mark (SoM) visual grounding renderer.
 * Draws color-coded bounding boxes and crisp numeric ID pills directly onto captured Bitmaps
 * so VLMs can visually ground both unlabeled icons and semantic UI nodes by exact `node_id`.
 */
object SomAnnotator {
    private val COLOR_EDITABLE = Color.parseColor("#F59E0B")   // Amber
    private val COLOR_CLICKABLE = Color.parseColor("#10B981")  // Emerald
    private val COLOR_SCROLLABLE = Color.parseColor("#38BDF8") // Sky
    private val COLOR_DIALOG = Color.parseColor("#F43F5E")     // Rose (modal/popup priority)

    fun annotateBitmap(source: Bitmap, nodes: List<UiNodeSummary>, maxMarks: Int = 65): Bitmap {
        val annotated = source.copy(Bitmap.Config.ARGB_8888, true)
        if (nodes.isEmpty()) return annotated

        val canvas = Canvas(annotated)
        val w = annotated.width.toFloat()
        val h = annotated.height.toFloat()
        val strokeWidth = max(2f, min(w, h) / 360f)
        val textSize = max(18f, min(w, h) / 42f)

        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.strokeWidth = strokeWidth
        }
        val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            this.textSize = textSize
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }

        // Prioritize interactive & dialog nodes; skip full-screen giant containers (> 80% screen)
        val targets = nodes.filter { n ->
            val bw = n.bounds[2] - n.bounds[0]
            val bh = n.bounds[3] - n.bounds[1]
            val area = bw * bh
            val sizeOk = bw >= 16 && bh >= 12 && area < 780_000
            sizeOk && (n.isInteractive() || n.flags.contains("scrollable") || n.win == "dialog")
        }.take(maxMarks)

        val placedPills = ArrayList<RectF>(targets.size)

        for (n in targets) {
            val left = (n.bounds[0] / 1000f) * w
            val top = (n.bounds[1] / 1000f) * h
            val right = (n.bounds[2] / 1000f) * w
            val bottom = (n.bounds[3] / 1000f) * h
            if (right - left < 6f || bottom - top < 6f) continue

            val accent = when {
                n.win == "dialog" -> COLOR_DIALOG
                n.flags.contains("editable") -> COLOR_EDITABLE
                n.isInteractive() -> COLOR_CLICKABLE
                else -> COLOR_SCROLLABLE
            }
            boxPaint.color = accent
            pillBgPaint.color = accent

            val boxRect = RectF(left, top, right, bottom)
            canvas.drawRoundRect(boxRect, 6f, 6f, boxPaint)

            val label = n.id.toString()
            val tw = textPaint.measureText(label)
            val padX = textSize * 0.34f
            val padY = textSize * 0.20f
            val pillW = tw + padX * 2
            val pillH = textSize + padY * 1.6f

            // Place pill at top-left of box, nudging right/down if overlapping an existing pill
            var px = left.coerceIn(2f, max(2f, w - pillW - 2f))
            var py = top.coerceIn(2f, max(2f, h - pillH - 2f))
            var pillRect = RectF(px, py, px + pillW, py + pillH)

            var tries = 0
            while (tries < 4 && placedPills.any { RectF.intersects(it, pillRect) }) {
                when (tries) {
                    0 -> px = (right - pillW).coerceIn(2f, max(2f, w - pillW - 2f))
                    1 -> {
                        px = left.coerceIn(2f, max(2f, w - pillW - 2f))
                        py = (bottom - pillH).coerceIn(2f, max(2f, h - pillH - 2f))
                    }
                    2 -> {
                        px = ((left + right - pillW) / 2f).coerceIn(2f, max(2f, w - pillW - 2f))
                        py = ((top + bottom - pillH) / 2f).coerceIn(2f, max(2f, h - pillH - 2f))
                    }
                    else -> py = (py + pillH + 2f).coerceIn(2f, max(2f, h - pillH - 2f))
                }
                pillRect = RectF(px, py, px + pillW, py + pillH)
                tries++
            }
            placedPills.add(pillRect)

            canvas.drawRoundRect(pillRect, 5f, 5f, pillBgPaint)
            val fm = textPaint.fontMetrics
            val baseline = pillRect.centerY() - (fm.ascent + fm.descent) / 2f
            canvas.drawText(label, pillRect.left + padX, baseline, textPaint)
        }

        return annotated
    }

    fun annotateJpegBase64(
        jpegBase64: String,
        nodes: List<UiNodeSummary>,
        quality: Int = 84,
    ): String {
        if (nodes.isEmpty()) return jpegBase64
        val rawBytes = Base64.decode(jpegBase64, Base64.DEFAULT)
        val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return jpegBase64
        val marked = annotateBitmap(bmp, nodes)
        bmp.recycle()
        return try {
            val baos = ByteArrayOutputStream()
            marked.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 95), baos)
            Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } finally {
            marked.recycle()
        }
    }

    /**
     * Crops a normalized [0..1000] sub-region `[x1, y1, x2, y2]` from [jpegBase64] for high-precision
     * regional visual grounding (`inspect_region`), enabling standard VLMs to resolve tiny controls.
     */
    fun cropNormalizedJpegBase64(
        jpegBase64: String,
        cropBox: IntArray,
        quality: Int = 88,
    ): String {
        if (cropBox.size != 4 || jpegBase64.isBlank()) return jpegBase64
        val nx1 = cropBox[0].coerceIn(0, 990)
        val ny1 = cropBox[1].coerceIn(0, 990)
        val nx2 = cropBox[2].coerceIn(nx1 + 10, 1000)
        val ny2 = cropBox[3].coerceIn(ny1 + 10, 1000)
        if (nx1 == 0 && ny1 == 0 && nx2 == 1000 && ny2 == 1000) return jpegBase64

        val rawBytes = runCatching { Base64.decode(jpegBase64, Base64.DEFAULT) }.getOrNull() ?: return jpegBase64
        val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return jpegBase64
        return try {
            val w = bmp.width
            val h = bmp.height
            val left = ((nx1 * w) / 1000).coerceIn(0, max(0, w - 2))
            val top = ((ny1 * h) / 1000).coerceIn(0, max(0, h - 2))
            val right = ((nx2 * w) / 1000).coerceIn(left + 1, w)
            val bottom = ((ny2 * h) / 1000).coerceIn(top + 1, h)
            val cropped = Bitmap.createBitmap(bmp, left, top, max(1, right - left), max(1, bottom - top))
            try {
                val baos = ByteArrayOutputStream()
                cropped.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(50, 95), baos)
                Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            } finally {
                if (cropped !== bmp) cropped.recycle()
            }
        } finally {
            bmp.recycle()
        }
    }
}
