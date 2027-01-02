package com.touchlink.android.wechat

import kotlin.math.abs

internal object AttachmentPolicy {
    const val LIMIT = 16 * 1024 * 1024
    val token = Regex("[0-9a-f]{32}")
    val digest = Regex("[0-9a-f]{64}")
    private val name = Regex("""[\p{L}\p{N}_][\p{L}\p{N}_ ()（）\-]{0,83}\.[A-Za-z0-9]+""")
    private val mime = mapOf(
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "mp4" to "video/mp4",
        "txt" to "text/plain", "pdf" to "application/pdf", "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    )

    fun isPicker(activity: String): Boolean {
        val clean = activity.trim()
        val normalized = if (clean.startsWith('.')) WECHAT_PACKAGE + clean else clean
        return normalized in setOf(
            "com.tencent.mm.plugin.gallery.ui.AlbumPreviewUI",
            "com.tencent.mm.plugin.gallery.ui.MediaTabAlbumUI",
            "com.tencent.mm.plugin.gallery.ui.ImagePreviewUI",
            "com.tencent.mm.plugin.gallery.ui.VideoPreviewUI",
            "com.tencent.mm.plugin.picker.LocalMediaPickerUI",
            "com.tencent.mm.plugin.picker.LocalMediaPreviewUI",
            "com.tencent.mm.plugin.picker.preview.LocalMediaPreviewUI",
            "com.tencent.mm.pluginsdk.ui.tools.FileSelectorUI",
            "com.tencent.mm.pluginsdk.ui.tools.NewFileSelectorUI",
        )
    }

    fun isTranslucentSheetPicker(activity: String): Boolean {
        val clean = activity.trim()
        val normalized = if (clean.startsWith('.')) WECHAT_PACKAGE + clean else clean
        return normalized in setOf(
            "com.tencent.mm.plugin.picker.LocalMediaPickerUI",
            "com.tencent.mm.plugin.picker.preview.LocalMediaPreviewUI",
        )
    }

    fun isTranslucentPreviewPicker(activity: String): Boolean {
        val clean = activity.trim()
        val normalized = if (clean.startsWith('.')) WECHAT_PACKAGE + clean else clean
        return normalized == "com.tencent.mm.plugin.picker.preview.LocalMediaPreviewUI"
    }

    private val DOWNLOAD_FOLDER_RE = Regex("""^(?:downloads?|下载)(?:\s*[\(（]\s*\d+\s*[\)）]|\s+\d+[项个]?)?$""", RegexOption.IGNORE_CASE)

    fun matchesDownloadFolderLabel(text: String): Boolean =
        DOWNLOAD_FOLDER_RE.matches(text.trim())

    private val FOLDER_SUFFIX_RE = Regex("""^(TL[0-9a-fA-F]{12})(?:\s*[\(（]\s*1\s*[\)）]|\s+1)?$""")

    fun normalizeOcrLabel(text: String): String =
        text.trim()
            .replace("（", "(")
            .replace("）", ")")
            .replace(Regex("\\s+"), "")

    fun stripChevronSuffix(text: String): String =
        normalizeOcrLabel(text).trimEnd('v', 'V', '∨', '▾', '▼', '>', '›', '»')

    fun findInlineLabelCenterNorm(text: String, boundsNorm: IntArray, target: String): Pair<Int, Int>? {
        if (boundsNorm.size != 4) return null
        val clean = normalizeOcrLabel(text)
        val t = normalizeOcrLabel(target)
        if (clean.isEmpty() || t.isEmpty()) return null
        val cy = (boundsNorm[1] + boundsNorm[3]) / 2
        if (clean == t || stripChevronSuffix(clean) == t) {
            return ((boundsNorm[0] + boundsNorm[2]) / 2) to cy
        }
        if (clean.length > 24) return null
        val idx = clean.indexOf(t)
        if (idx < 0 || clean.indexOf(t, idx + 1) >= 0) return null
        val cx = boundsNorm[0] + ((boundsNorm[2] - boundsNorm[0]) * (idx * 2 + t.length)) / (clean.length * 2)
        return cx.coerceIn(boundsNorm[0], boundsNorm[2]) to cy
    }

    fun slot0PreviewTapCenterNorm(w: Int, h: Int, gridTopNorm: Int): Pair<Int, Int>? {
        if (w < 200 || h < 400) return null
        val topNorm = gridTopNorm.coerceIn(95, 390)
        val tileHeightNorm = ((250f * w) / h).toInt().coerceIn(70, 180)
        return 110 to (topNorm + (tileHeightNorm * 58) / 100)
    }

    fun isSingleSendLabel(text: String): Boolean =
        normalizeOcrLabel(text) == "发送(1)"

    private val PREVIEW_ORIGINAL_STANDALONE_RE =
        Regex("""^[○◯◎〇Oo0●◉✓✔√]?原图(?:\([0-9.]+[KMGT]?B?\))?$""")

    private val PREVIEW_SELECT_STANDALONE_RE =
        Regex("""^[○◯◎〇Oo0●◉✓✔√]?选[择中]$""")

    private val PREVIEW_TOOLBAR_TOKENS = listOf("编辑", "原图", "选择", "选中", "发送(1)", "发送", "预览", "完成", "取消")

    private val STORAGE_PERMISSION_HINTS = listOf(
        "所有文件访问权限",
        "文件访问权限",
        "访问手机文件",
        "存储权限",
        "开启权限",
        "去设置",
        "允许微信访问",
    )

    fun isStoragePermissionPromptText(text: String): Boolean {
        val clean = normalizeOcrLabel(text)
        return clean.isNotEmpty() && STORAGE_PERMISSION_HINTS.any { clean.contains(it) }
    }

    /**
     * Locates the tight normalized [x1, y1, x2, y2] sub-box of "原图" inside a preview bottom-bar OCR block,
     * tolerating leading checkbox glyphs (○/O/0), size suffixes like "原图(34KB)", or merged short toolbar lines.
     */
    fun findPreviewOriginalBoundsNorm(text: String, boundsNorm: IntArray): IntArray? {
        if (boundsNorm.size != 4 || boundsNorm[2] <= boundsNorm[0] || boundsNorm[3] <= boundsNorm[1]) return null
        val clean = normalizeOcrLabel(text)
        if (clean.isEmpty() || clean.length > 24) return null
        val idx = clean.indexOf("原图")
        if (idx < 0 || clean.indexOf("原图", idx + 2) >= 0) return null
        val standalone = PREVIEW_ORIGINAL_STANDALONE_RE.matches(clean)
        if (!standalone) {
            val remainder = clean
                .replace(Regex("""\([0-9.]+[KMGT]?B?\)"""), "")
                .let { s -> PREVIEW_TOOLBAR_TOKENS.fold(s) { acc, tok -> acc.replace(tok, "") } }
                .trim { it in "○◯◎〇Oo0●◉✓✔√|·•/-" }
            if (remainder.isNotEmpty()) return null
        }
        val span = boundsNorm[2] - boundsNorm[0]
        val subX1 = (boundsNorm[0] + (span * idx) / clean.length).coerceIn(boundsNorm[0], boundsNorm[2] - 1)
        val subX2 = (boundsNorm[0] + (span * (idx + 2)) / clean.length).coerceIn(subX1 + 1, boundsNorm[2])
        return intArrayOf(subX1, boundsNorm[1], subX2, boundsNorm[3])
    }

    /**
     * Locates the tap center (cx, cy) for "选择"/"选中" on the right half (cx > 580) of a preview toolbar.
     */
    fun findPreviewSelectPointNorm(text: String, boundsNorm: IntArray): Pair<Int, Int>? {
        if (boundsNorm.size != 4 || boundsNorm[2] <= boundsNorm[0] || boundsNorm[3] <= boundsNorm[1]) return null
        val clean = normalizeOcrLabel(text)
        if (clean.isEmpty() || clean.length > 24) return null
        val cy = (boundsNorm[1] + boundsNorm[3]) / 2
        if (PREVIEW_SELECT_STANDALONE_RE.matches(clean)) {
            val cx = (boundsNorm[0] + boundsNorm[2]) / 2
            return if (cx > 580) cx to cy else null
        }
        val pt = findInlineLabelCenterNorm(clean, boundsNorm, "选择")
            ?: findInlineLabelCenterNorm(clean, boundsNorm, "选中")
            ?: return null
        return if (pt.first > 580) pt else null
    }

    /**
     * Locates the tight normalized [x1, y1, x2, y2] bounds of "发送(1)" on the right half (cx > 580)
     * of a preview or file-picker toolbar, strictly rejecting uncounted "发送" or multi-count "发送(2)".
     */
    fun findSingleSendBoundsNorm(text: String, boundsNorm: IntArray): IntArray? {
        if (boundsNorm.size != 4 || boundsNorm[2] <= boundsNorm[0] || boundsNorm[3] <= boundsNorm[1]) return null
        val clean = normalizeOcrLabel(text)
        if (clean.isEmpty() || clean.length > 24) return null
        val target = "发送(1)"
        if (clean == target) {
            val cx = (boundsNorm[0] + boundsNorm[2]) / 2
            return if (cx > 580) boundsNorm.copyOf() else null
        }
        val idx = clean.indexOf(target)
        if (idx < 0 || clean.indexOf(target, idx + target.length) >= 0) return null
        val span = boundsNorm[2] - boundsNorm[0]
        val subX1 = (boundsNorm[0] + (span * idx) / clean.length).coerceIn(boundsNorm[0], boundsNorm[2] - 1)
        val subX2 = (boundsNorm[0] + (span * (idx + target.length)) / clean.length).coerceIn(subX1 + 1, boundsNorm[2])
        val cx = (subX1 + subX2) / 2
        return if (cx > 580) intArrayOf(subX1, boundsNorm[1], subX2, boundsNorm[3]) else null
    }

    fun matchesFolderLabel(text: String, folder: String): Boolean {
        if (!Regex("""^TL[0-9a-f]{12}$""").matches(folder)) return false
        val m = FOLDER_SUFFIX_RE.matchEntire(text.trim()) ?: return false
        return m.groupValues[1].equals(folder, ignoreCase = true)
    }

    /**
     * Visually locates the dark circular '+' button to the right of the WeChat input box.
     * Returns normalized (cx, cy) in permille [0..1000], or null if no compact icon matches.
     */
    fun findPlusButtonCenterNorm(
        w: Int,
        h: Int,
        inputBoxNorm: IntArray?,
        isDarkPixel: (px: Int, py: Int) -> Boolean,
    ): Pair<Int, Int>? {
        if (w < 200 || h < 400) return null
        val xStartNorm = ((inputBoxNorm?.getOrNull(2) ?: 775) + 85).coerceIn(875, 920)
        val yTopNorm = ((inputBoxNorm?.getOrNull(1) ?: 920) - 18).coerceIn(840, 960)
        val yBotNorm = ((inputBoxNorm?.getOrNull(3) ?: 972) + 18).coerceIn(yTopNorm + 20, 995)
        val px1 = (xStartNorm * w / 1000).coerceIn(0, w - 1)
        val px2 = (990 * w / 1000).coerceIn(px1 + 1, w - 1)
        val py1 = (yTopNorm * h / 1000).coerceIn(0, h - 1)
        val py2 = (yBotNorm * h / 1000).coerceIn(py1 + 1, h - 1)
        var minX = Int.MAX_VALUE
        var maxX = -1
        var minY = Int.MAX_VALUE
        var maxY = -1
        var count = 0
        for (y in py1..py2 step 2) {
            for (x in px1..px2 step 2) {
                if (isDarkPixel(x, y)) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    count++
                }
            }
        }
        if (count < 20 || maxX <= minX || maxY <= minY) return null
        val bwNorm = (maxX - minX) * 1000 / w
        val bhNorm = (maxY - minY) * 1000 / h
        if (bwNorm !in 25..105 || bhNorm !in 12..65) return null
        val cx = ((minX + maxX) * 500) / w
        val cy = ((minY + maxY) * 500) / h
        return if (cx in 890..985 && cy in 850..985) cx to cy else null
    }

    /**
     * Locates the centered image rect on ImagePreviewUI's dark backdrop when toolbar insets shift it
     * from geometric screen center, enforcing exact aspect ratio against [expectedRatio].
     */
    fun findDarkBackdropMediaRect(
        w: Int,
        h: Int,
        expectedRatio: Float,
        isContentPixel: (px: Int, py: Int) -> Boolean,
    ): IntArray? {
        if (w < 200 || h < 400 || expectedRatio <= 0.1f || expectedRatio > 10f) return null
        val scanTop = (h * 90) / 1000
        val scanBot = (h * 860) / 1000
        val stepX = (w / 90).coerceAtLeast(4)
        val stepY = (h / 160).coerceAtLeast(4)
        var topRow = -1
        var botRow = -1
        val minRowHits = ((w / stepX) * 0.15f).toInt().coerceAtLeast(4)
        for (y in scanTop..scanBot step stepY) {
            var hits = 0
            for (x in 0 until w step stepX) {
                if (isContentPixel(x, y)) hits++
            }
            if (hits >= minRowHits) {
                if (topRow < 0) topRow = y
                botRow = y
            }
        }
        if (topRow < 0 || botRow - topRow < h / 10) return null
        var leftCol = -1
        var rightCol = -1
        val minColHits = (((botRow - topRow) / stepY) * 0.15f).toInt().coerceAtLeast(4)
        for (x in 0 until w step stepX) {
            var hits = 0
            for (y in topRow..botRow step stepY) {
                if (isContentPixel(x, y)) hits++
            }
            if (hits >= minColHits) {
                if (leftCol < 0) leftCol = x
                rightCol = x
            }
        }
        if (leftCol < 0 || rightCol - leftCol < w / 5) return null
        val rw = rightCol - leftCol
        val rh = botRow - topRow
        if (abs(rw.toFloat() / rh - expectedRatio) > 0.08f) return null
        return intArrayOf(leftCol, topRow, rightCol, botRow)
    }

    /**
     * Inside a unique single-item staging album folder, verifies that ONLY grid slot 0 (top-left)
     * is occupied while slots 1..3 on the first row match the uniform empty backdrop.
     * Returns normalized (cx, cy) tap point inside slot 0 (away from the top-right checkbox), or null.
     */
    fun findSingleGridTileCenterNorm(
        w: Int,
        h: Int,
        gridTopNorm: Int,
        isNonBackground: (px: Int, py: Int) -> Boolean,
    ): Pair<Int, Int>? {
        if (w < 200 || h < 400) return null
        val topNorm = gridTopNorm.coerceIn(95, 390)
        val tileHeightNorm = ((250f * w) / h).toInt().coerceIn(70, 180)
        val y1 = ((topNorm + 12) * h / 1000).coerceIn(0, h - 1)
        val y2 = ((topNorm + tileHeightNorm - 12) * h / 1000).coerceIn(y1 + 10, (h * 680) / 1000)
        val occupied = BooleanArray(4)
        for (col in 0 until 4) {
            val x1 = ((col * 250 + 25) * w / 1000).coerceIn(0, w - 1)
            val x2 = (((col + 1) * 250 - 25) * w / 1000).coerceIn(x1 + 10, w - 1)
            var total = 0
            var nonBg = 0
            for (y in y1..y2 step 6) {
                for (x in x1..x2 step 6) {
                    total++
                    if (isNonBackground(x, y)) nonBg++
                }
            }
            occupied[col] = total > 0 && nonBg >= 8 && nonBg * 100 >= total * 3
        }
        if (!occupied[0] || occupied[1] || occupied[2] || occupied[3]) return null
        // Tap slightly below-left of slot 0 center to stay clear of the top-right selection circle.
        val cx = 110
        val cy = topNorm + (tileHeightNorm * 58) / 100
        return cx to cy
    }

    /**
     * Detects candidate right-side outgoing image bubble rects in [msgTopPx..msgBottomPx]
     * strictly left of the self avatar gutter (x in 38%..85.5% of screen width).
     */
    fun findRightOutgoingImageRects(
        w: Int,
        h: Int,
        msgTopPx: Int,
        msgBottomPx: Int,
        isCanvasPixel: (px: Int, py: Int) -> Boolean,
    ): List<IntArray> {
        if (w < 200 || h < 400 || msgBottomPx <= msgTopPx + w / 8) return emptyList()
        val rxStart = (w * 380) / 1000
        val rxEnd = (w * 855) / 1000
        val stepX = (w / 100).coerceAtLeast(4)
        val stepY = (h / 200).coerceAtLeast(4)
        val minRowNonCanvas = ((rxEnd - rxStart) / stepX / 5).coerceAtLeast(4)
        val bands = mutableListOf<Pair<Int, Int>>()
        var bandStart = -1
        var gapRows = 0
        for (y in msgTopPx..msgBottomPx step stepY) {
            var nonCanvas = 0
            for (x in rxStart..rxEnd step stepX) {
                if (!isCanvasPixel(x, y)) nonCanvas++
            }
            if (nonCanvas >= minRowNonCanvas) {
                if (bandStart < 0) bandStart = y
                gapRows = 0
            } else if (bandStart >= 0) {
                gapRows++
                if (gapRows >= 2) {
                    val bandEnd = y - gapRows * stepY
                    if (bandEnd - bandStart >= w / 8) bands += bandStart to bandEnd
                    bandStart = -1
                    gapRows = 0
                }
            }
        }
        if (bandStart >= 0 && msgBottomPx - bandStart >= w / 8) {
            bands += bandStart to msgBottomPx
        }
        val rects = mutableListOf<IntArray>()
        for ((by1, by2) in bands) {
            var left = -1
            var right = -1
            val minColHits = (((by2 - by1) / stepY) * 0.25f).toInt().coerceAtLeast(3)
            for (x in rxStart..rxEnd step stepX) {
                var hits = 0
                for (y in by1..by2 step stepY) {
                    if (!isCanvasPixel(x, y)) hits++
                }
                if (hits >= minColHits) {
                    if (left < 0) left = x
                    right = x
                }
            }
            if (left >= 0 && right - left >= w / 6 && (left + right) / 2 > w / 2) {
                rects += intArrayOf(left, by1, right, by2)
            }
        }
        return rects
    }

    fun valid(filename: String, type: String, kind: String, original: Boolean, size: Int): Boolean =
        name.matches(filename) && mime[filename.substringAfterLast('.').lowercase()] == type &&
            (if (type.startsWith("application/") || type == "text/plain") "file" else type.substringBefore('/')) == kind &&
            (!original || kind == "image") && size in 1..LIMIT

    // The guard may already have transferred an OCR verification to a new WeChat Activity.
    // Only the native picker may inherit it, never a second chat, a chooser or an external window.
    fun sameTarget(owner: VerifiedContactSession, live: VerifiedContactSession?, picker: Boolean): Boolean {
        if (live == null || owner.windowId <= 0 || live.windowId <= 0 ||
            owner.cloneSlot != "primary" || live.cloneSlot != "primary" ||
            owner.androidUserId != 0 || live.androidUserId != 0 || !owner.chatEntered) return false
        return VerifiedSendOcrPolicy.sameSession(if (picker) owner.copy(windowId = live.windowId) else owner, live)
    }

    fun trustedWindow(
        meta: VisibleWindowMeta,
        ownerWindow: Int,
        picker: Boolean,
        allowPickerSheet: Boolean = false,
    ): Boolean =
        meta.pkg == WECHAT_PACKAGE && meta.windowId > 0 && meta.rootReadable && meta.isFocused &&
            (!meta.isDialog || (picker && allowPickerSheet)) && meta.osWindowUserMatchPrimary != false &&
            (meta.windowId == ownerWindow || picker) &&
            !WeChatInAppAccountDetector.hasCloneTitleMarker(meta.windowTitle)

    fun previewSampleSize(width: Int, height: Int): Int {
        require(width in 1..16384 && height in 1..16384)
        var sampleSize = 1
        while (maxOf(width, height) > 1024 * sampleSize) sampleSize *= 2
        return sampleSize
    }

    // Compare RGB samples, ignoring the border, compression noise and the centre video play button.
    fun matches(ref: IntArray, dst: IntArray): Boolean {
        if (ref.size != 256 || dst.size != ref.size) return false
        var sum = 0
        var outliers = 0
        var low = 255
        var high = 0
        for (i in ref.indices) {
            if (i % 16 in 6..9 && i / 16 in 6..9) continue
            var err = 0
            val brightness = ((ref[i] shr 16 and 255) + (ref[i] shr 8 and 255) + (ref[i] and 255)) / 3
            low = minOf(low, brightness)
            high = maxOf(high, brightness)
            for (shift in 0..16 step 8) {
                val a = (ref[i] shr shift) and 255
                val b = (dst[i] shr shift) and 255
                err += abs(a - b)
            }
            sum += err
            if (err > 90) outliers++
        }
        return high - low >= 40 && outliers <= 14 && sum <= 240 * 3 * 12
    }
}
