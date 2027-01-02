package com.touchlink.android.wechat

import java.security.MessageDigest
import kotlin.math.abs

internal fun String.compactText() = filterNot { it.isWhitespace() || it == '\u2005' }
internal fun String.trialDigest() = MessageDigest.getInstance("SHA-256")
    .digest(toByteArray()).joinToString("") { "%02x".format(it) }

internal val OcrLineBlock.cx get() = (boundsNorm[0] + boundsNorm[2]) / 2
internal val OcrLineBlock.cy get() = (boundsNorm[1] + boundsNorm[3]) / 2
internal val OcrLineBlock.label get() = text.compactText()
internal typealias Lines = List<OcrLineBlock>

internal data class GroupNotice(
    val posted: Long, val sender: String, val body: String, val mention: Boolean,
) {
    val fingerprint = (sender + "\n" + body).trialDigest()
}

internal data class TrialPolicy(
    val binding: String, val alias: String, val group: String, val members: Int,
    val author: String, val marker: String, val after: Long,
    val detailAt: Long = 0L, val detailSignature: String = "", val detailRaster: String = "",
    val emptyEditorRaster: String = "", val filledEditorRasters: Set<String> = emptySet(),
) {
    init {
        require(binding.matches(Regex("[a-f0-9]{64}")) && members in 3..500 && after > 0)
        require(listOf(alias, group, author, marker).all { it.isNotBlank() && it.length <= 48 && it == it.trim() })
        require(marker.contains("测试") && marker.compactText().length >= 6)
    }
    // The operator verifies the original post in WeChat first. A detail pin is
    // local to the build, to this calendar day and to this exact rendered post.
    fun detailCandidate(lines: Lines, now: Long): Boolean {
        if (detailAt <= after || detailAt > now || now - after !in 0..86_400_000L ||
            !detailSignature.matches(Regex("[a-f0-9]{64}"))) return false
        val zone = java.time.ZoneId.systemDefault()
        val post = java.time.Instant.ofEpochMilli(detailAt).atZone(zone)
        if (post.toLocalDate() != java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()) return false
        if (lines.any { it.cy in 220..405 && it.boundsNorm[0] < 850 && it.label.isNotEmpty() }) return false
        if (detailRaster.isNotEmpty()) {
            // Candidate only. Never treat OCR geometry as proof of identity.
            return detailRaster.matches(Regex("[a-f0-9]{64}")) && lines.count { it.cy in 115..217 } >= 3
        }
        val time = java.time.format.DateTimeFormatter.ofPattern("HH:mm", java.util.Locale.ROOT).format(post)
        fun one(s: String, left: IntRange, y: IntRange) = lines.count {
            it.boundsNorm[0] in left && it.cy in y && it.label.replace('：', ':') == s
        } == 1
        return one("详情", 410..495, 58..95) && one(author.compactText(), 140..190, 119..148) &&
            one(marker.compactText(), 140..190, 150..179) && one(time, 140..190, 182..216)
    }

    // Read-only receipt for the first comment on a previously empty detail.
    // The detail UI puts the nickname and the comment on separate lines.
    fun detailCommentVisible(lines: Lines, text: String, reserved: Long, now: Long): Boolean {
        if (reserved <= 0 || now - reserved !in 0..32_000L) return false
        val post = lines.filter { it.cy in 115..177 && it.boundsNorm[0] in 135..195 }
        if (post.singleOrNull { it.cy in 119..148 }?.label != author.compactText() ||
            post.singleOrNull { it.cy in 150..177 }?.label != marker.compactText()) return false
        val first = lines.filter { it.cy in 220..310 && it.label.isNotEmpty() }
        val who = first.singleOrNull { it.cy in 236..268 && it.boundsNorm[0] in 215..290 } ?: return false
        val body = first.singleOrNull { it.cy - who.cy in 18..39 &&
            abs(it.boundsNorm[0] - who.boundsNorm[0]) < 18 } ?: return false
        if (who.label != alias.compactText() || body.label.replace('，', ',') != text.compactText().replace('，', ','))
            return false
        val stamp = first.singleOrNull { it.boundsNorm[0] in 775..890 && abs(it.cy - who.cy) < 12 } ?: return false
        val fmt = java.time.format.DateTimeFormatter.ofPattern("HH:mm", java.util.Locale.ROOT)
            .withZone(java.time.ZoneId.systemDefault())
        return first.size == 3 && listOf(reserved, now).any {
            fmt.format(java.time.Instant.ofEpochMilli(it)) == stamp.label.replace('：', ':')
        }
    }

    // A raster pin is a separate, exact local proof. It covers the entire strip,
    // including the original avatar, timestamp, and empty comment area.
    fun rasterDigest(width: Int, height: Int, argb: IntArray, editor: Boolean = false): String {
        val rows = if (editor) height * 977 / 1000 - height * 900 / 1000
            else height * 410 / 1000 - height * 55 / 1000
        require(width > 0 && height > 0 && argb.size == width * rows)
        val md = MessageDigest.getInstance("SHA-256")
        val domain = if (editor) "empty-editor-v1" else "detail-v1"
        for (field in listOf(domain, binding, author, marker, detailAt, detailSignature, width, height)) {
            val bytes = field.toString().toByteArray()
            md.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
            md.update(bytes)
        }
        val bytes = java.nio.ByteBuffer.allocate(argb.size * 4)
        bytes.asIntBuffer().put(argb)
        md.update(bytes.array())
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun pinnedDetail(lines: Lines, now: Long, observedRaster: String? = null): Boolean =
        detailCandidate(lines, now) && (detailRaster.isEmpty() || observedRaster == detailRaster)

    fun verifiedEmptyEditor(observed: String): Boolean =
        detailRaster.matches(Regex("[a-f0-9]{64}")) && emptyEditorRaster.matches(Regex("[a-f0-9]{64}")) &&
            observed == emptyEditorRaster

    // Both the text and the whole button (including its glyphs) have to
    // match one of the two checked cursor phases. No masked or ignored pixels.
    fun filledDigest(width: Int, height: Int, argb: IntArray, text: String): String {
        val rows = height * 608 / 1000 - height * 556 / 1000
        require(width > 0 && height > 0 && argb.size == width * rows)
        val md = MessageDigest.getInstance("SHA-256")
        for (field in listOf("filled-editor-v1", binding, detailRaster, emptyEditorRaster, text, width, height)) {
            val bytes = field.toString().toByteArray()
            md.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
            md.update(bytes)
        }
        val bytes = java.nio.ByteBuffer.allocate(argb.size * 4)
        bytes.asIntBuffer().put(argb)
        md.update(bytes.array())
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun filledButton(width: Int, height: Int, pixels: IntArray, text: String): Pair<Int, Int>? {
        if (detailRaster.isBlank() || emptyEditorRaster.isBlank() || filledEditorRasters.size !in 1..2 ||
            filledDigest(width, height, pixels, text) !in filledEditorRasters) return null
        val top = height * 556 / 1000
        val rows = pixels.size / width
        var x1 = width
        var y1 = rows
        var x2 = -1
        var y2 = -1
        var green = 0
        for (y in 0 until rows) for (x in width * 4 / 5 until width) {
            val c = pixels[y * width + x]
            val g = (c ushr 8) and 255
            if (g > 130 && g - ((c ushr 16) and 255) > 80) {
                x1 = minOf(x1, x)
                x2 = maxOf(x2, x)
                y1 = minOf(y1, y)
                y2 = maxOf(y2, y)
                green++
            }
        }
        if ((x2 - x1) * 1000 / width !in 110..180 || (y2 - y1) * 1000 / height !in 26..45 ||
            green * 10 < (x2 + 1 - x1) * (y2 + 1 - y1) * 6) return null
        val x = (x1 + x2) * 500 / width
        val y = (y1 + y2 + 2 * top) * 500 / height
        return if (x in 865..940 && y in 566..598) x to y else null
    }

    private val mention = Regex("(?:^|[\\s\\p{Z}])[@＠]" + Regex.escape(alias) + "(?=$|[\\s\\p{Z}，。！？、,!?：:])")
    private val name = group.compactText()
    private val groupTitle = "$name($members)"

    fun bound(p: WeChatManagedProfileState): Boolean = p.active && p.cloneSlot == "primary" &&
        p.deviceId.isNotBlank() && p.subscriptionId.isNotBlank() && p.wechatId.isNotBlank() &&
        p.wechatAccountName == alias && p.bindingVersion > 0 &&
        listOf(p.subscriptionId, p.deviceId, p.wechatId, p.bindingVersion, p.wechatAccountName)
            .joinToString("\n").trialDigest() == binding

    fun notice(s: WeChatNotificationSignal, now: Long): GroupNotice? {
        if (!s.fromNotificationListener || s.pkg != "com.tencent.mm" || s.matchesPrimaryUserHandle != true ||
            s.androidUserId != 0 || s.title != group || s.postTimeMs <= after ||
            now - s.postTimeMs !in 0..45_000L || s.sourceMsgId.isBlank()) return null
        val raw = s.fullText.ifBlank { s.text }
        val parts = Regex("""(?:\[[0-9]+条(?:消息)?])?([^:：\n]{1,32})[:：]\s*(.{1,200})""").matchEntire(raw) ?: return null
        val sender = parts.groupValues[1].trim()
        val body = parts.groupValues[2].trim()
        if (sender.isEmpty() || sender == alias || body.isEmpty()) return null
        return GroupNotice(s.postTimeMs, sender, body, mention.containsMatchIn(body))
    }

    fun entry(lines: Lines): OcrLineBlock? = lines.singleOrNull {
        it.label == "朋友圈" && it.boundsNorm[0] in 115..189 && it.boundsNorm[2] in 212..355 &&
            it.cy in 119..169 && it.provenBubbleSide == 0
    }

    fun row(lines: Lines): OcrLineBlock? = lines.singleOrNull {
        it.label == name && it.boundsNorm[0] in 155..240 && it.cy in 122..870
    }

    fun isGroup(lines: Lines): Boolean {
        val head = lines.filter { it.cy in 48..106 && it.cx in 250..750 }.sortedBy { it.cx }
        return head.isNotEmpty() && head.all { it.provenBubbleSide == 0 && abs(it.cy - head.first().cy) <= 9 } &&
            head.joinToString("") { it.label }.replace('（','(').replace('）',')') == groupTitle &&
            abs(head.first().boundsNorm[0] + head.last().boundsNorm[2] - 1000) < 100 &&
            lines.none { it.cy > 885 && it.label in listOf("通讯录", "发现") }
    }

    // Match the notification to a single incoming bubble and the sender immediately above it.
    // Never infer a new message from a scan alone, including after a restart.
    fun matches(lines: Lines, n: GroupNotice): Boolean {
        if (!isGroup(lines) || !n.mention) return false
        val body = lines.filter { it.cy in 120..908 && it.provenBubbleSide in 1..2 }.sortedBy { it.cy }
        val last = body.lastOrNull() ?: return false
        if (last.provenBubbleSide != 1 || last.boundsNorm[0] !in 135..255) return false
        val segments = body.filter { it === last || (it.bubbleId.isNotBlank() && it.bubbleId == last.bubbleId) }
        if (segments.any { it.provenBubbleSide != 1 } ||
            segments.joinToString("") { it.label }.replace('＠','@') != n.body.compactText().replace('＠','@')) return false
        val top = segments.first().cy
        return lines.count { top - it.cy in 13..65 && it.boundsNorm[0] in 125..225 &&
            it.provenBubbleSide == 0 && it.label == n.sender.compactText() } == 1
    }

    // The complete, short test post must be visible with its own author and time.
    // Use the oldest possible timestamp for a relative minute label.
    fun moment(lines: Lines, now: Long): OcrLineBlock? {
        val target = lines.singleOrNull { it.label == marker.compactText() && it.boundsNorm[0] in 145..218 &&
            it.cy in 140..895 } ?: return null
        val owner = lines.singleOrNull { it.label == author.compactText() && it.boundsNorm[0] in 145..218 &&
            target.cy - it.cy in 20..54 } ?: return null
        val stamp = lines.singleOrNull { it.cy - target.cy in 24..74 && it.boundsNorm[0] in 145..218 &&
            (it.label == "刚刚" || it.label.matches(Regex("[0-9]{1,2}分钟前"))) } ?: return null
        if (lines.any { it !== target && it.cy in (owner.cy + 8)..(stamp.cy - 8) &&
                it.boundsNorm[0] in 141..315 }) return null
        val minutes = if (stamp.label == "刚刚") 0 else stamp.label.removeSuffix("分钟前").toInt()
        return stamp.takeIf { now - (minutes + 1) * 60_000L >= after && it.cy < 955 }
    }

    fun menu(lines: Lines, y: Int): OcrLineBlock? {
        val comment = lines.singleOrNull { it.label == "评论" && it.cx in 620..858 && abs(it.cy - y) < 26 }
            ?: return null
        return comment.takeIf { lines.count { it.label in listOf("赞", "取消") &&
            it.cx in 270..650 && it.cx < comment.cx && abs(it.cy - comment.cy) < 12 } == 1 }
    }

    fun send(lines: Lines, text: String): OcrLineBlock? {
        val button = lines.singleOrNull { it.label == "发送" && it.cx in 805..978 && it.cy in 410..976 } ?: return null
        return button.takeIf { lines.count { b -> b.label == text.compactText() &&
            b.boundsNorm[0] in 15..320 && b.boundsNorm[2] < button.boundsNorm[0] && abs(b.cy - button.cy) < 20 } == 1 }
    }
}
