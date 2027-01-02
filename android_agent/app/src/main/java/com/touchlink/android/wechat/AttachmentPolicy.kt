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
            "com.tencent.mm.plugin.gallery.ui.ImagePreviewUI",
            "com.tencent.mm.plugin.gallery.ui.VideoPreviewUI",
            "com.tencent.mm.pluginsdk.ui.tools.FileSelectorUI",
            "com.tencent.mm.pluginsdk.ui.tools.NewFileSelectorUI",
        )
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

    fun trustedWindow(meta: VisibleWindowMeta, ownerWindow: Int, picker: Boolean): Boolean =
        meta.pkg == WECHAT_PACKAGE && meta.windowId > 0 && meta.rootReadable && meta.isFocused &&
            !meta.isDialog && meta.osWindowUserMatchPrimary != false &&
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
