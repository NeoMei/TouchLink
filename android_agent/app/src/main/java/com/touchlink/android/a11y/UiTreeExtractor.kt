package com.touchlink.android.a11y

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import kotlin.math.max

data class UiNodeSummary(
    val id: Int,
    val cls: String,
    val res: String,
    val text: String,
    val desc: String,
    val bounds: IntArray, // [x1, y1, x2, y2] normalized 0..1000
    val flags: List<String>,
) {
    fun centerNorm(): Pair<Int, Int> {
        val cx = ((bounds[0] + bounds[2]) / 2).coerceIn(0, 1000)
        val cy = ((bounds[1] + bounds[3]) / 2).coerceIn(0, 1000)
        return cx to cy
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("cls", cls)
        if (res.isNotEmpty()) put("res", res)
        if (text.isNotEmpty()) put("text", text)
        if (desc.isNotEmpty()) put("desc", desc)
        put("bounds", JSONArray().apply {
            bounds.forEach { put(it) }
        })
        if (flags.isNotEmpty()) {
            put("flags", JSONArray().apply {
                flags.forEach { put(it) }
            })
        }
    }
}

data class UiTreeSnapshot(
    val tsMs: Long,
    val pkg: String,
    val activity: String,
    val screenW: Int,
    val screenH: Int,
    val treeHash: String,
    val nodes: List<UiNodeSummary>,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ts_ms", tsMs)
        put("pkg", pkg)
        put("activity", activity)
        put("screen_w", screenW)
        put("screen_h", screenH)
        put("tree_hash", treeHash)
        put("node_count", nodes.size)
        put("nodes", JSONArray().apply {
            nodes.forEach { put(it.toJson()) }
        })
    }
}

object UiTreeExtractor {
    private const val OWN_PACKAGE = "com.touchlink.android"

    fun extract(
        root: AccessibilityNodeInfo?,
        screenW: Int,
        screenH: Int,
        fallbackPkg: String,
        activity: String,
        maxNodes: Int = 140,
        maskPasswords: Boolean = true,
    ): UiTreeSnapshot {
        val safeW = max(1, screenW)
        val safeH = max(1, screenH)
        val now = System.currentTimeMillis()
        if (root == null) {
            return UiTreeSnapshot(
                tsMs = now,
                pkg = fallbackPkg,
                activity = activity,
                screenW = safeW,
                screenH = safeH,
                treeHash = sha1Prefix("empty|$fallbackPkg|$activity"),
                nodes = emptyList(),
            )
        }

        val pkg = root.packageName?.toString().orEmpty().ifBlank { fallbackPkg }
        val nodes = ArrayList<UiNodeSummary>(64)
        val rect = Rect()

        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (nodes.size >= maxNodes || depth > 42) return

            val nodePkg = node.packageName?.toString().orEmpty()
            if (nodePkg == OWN_PACKAGE) return

            node.getBoundsInScreen(rect)
            val validBounds = rect.width() > 0 && rect.height() > 0 &&
                rect.right > 0 && rect.bottom > 0 &&
                rect.left < safeW && rect.top < safeH

            val rawCls = node.className?.toString().orEmpty()
            val cls = rawCls.substringAfterLast('.')
            val rawRes = node.viewIdResourceName.orEmpty()
            val res = rawRes.substringAfter(":id/", rawRes)

            val isPassword = node.isPassword
            val rawText = node.text?.toString()?.trim().orEmpty()
            val text = when {
                isPassword && maskPasswords && rawText.isNotEmpty() -> "***"
                rawText.length > 240 -> rawText.take(240)
                else -> rawText
            }
            val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
            val desc = if (rawDesc.length > 200) rawDesc.take(200) else rawDesc

            val flags = ArrayList<String>(6)
            if (node.isClickable) flags.add("clickable")
            if (node.isLongClickable) flags.add("long_clickable")
            if (node.isEditable) flags.add("editable")
            if (node.isScrollable) flags.add("scrollable")
            if (node.isCheckable) flags.add("checkable")
            if (node.isChecked) flags.add("checked")
            if (node.isSelected) flags.add("selected")
            if (node.isFocused) flags.add("focused")
            if (isPassword) flags.add("password")
            if (!node.isEnabled) flags.add("disabled")

            // Note: Do NOT early-return on !isVisibleToUser for container nodes (WeChat/ColorOS often mark
            // wrapper ViewGroups invisible while child TextViews are visible on screen).
            val meaningful = validBounds && (node.isVisibleToUser || text.isNotEmpty() || desc.isNotEmpty()) && (
                text.isNotEmpty() ||
                    desc.isNotEmpty() ||
                    node.isClickable ||
                    node.isEditable ||
                    node.isScrollable ||
                    node.isCheckable
                )

            if (meaningful) {
                val nx1 = ((rect.left.coerceIn(0, safeW) * 1000) / safeW).coerceIn(0, 1000)
                val ny1 = ((rect.top.coerceIn(0, safeH) * 1000) / safeH).coerceIn(0, 1000)
                val nx2 = ((rect.right.coerceIn(0, safeW) * 1000) / safeW).coerceIn(0, 1000)
                val ny2 = ((rect.bottom.coerceIn(0, safeH) * 1000) / safeH).coerceIn(0, 1000)
                nodes.add(
                    UiNodeSummary(
                        id = nodes.size + 1,
                        cls = cls,
                        res = res,
                        text = text,
                        desc = desc,
                        bounds = intArrayOf(nx1, ny1, nx2, ny2),
                        flags = flags,
                    )
                )
            }

            val childCount = node.childCount
            for (i in 0 until childCount) {
                if (nodes.size >= maxNodes) break
                val child = node.getChild(i) ?: continue
                try {
                    visit(child, depth + 1)
                } finally {
                    @Suppress("DEPRECATION")
                    runCatching { child.recycle() }
                }
            }
        }

        visit(root, 0)

        val hashInput = buildString {
            append(pkg).append('|').append(activity).append('|')
            for (n in nodes) {
                append(n.cls).append(':')
                append(n.res).append(':')
                append(n.text).append(':')
                append(n.desc).append(':')
                append(n.bounds[0]).append(',').append(n.bounds[1]).append(',')
                append(n.bounds[2]).append(',').append(n.bounds[3]).append(';')
            }
        }

        return UiTreeSnapshot(
            tsMs = now,
            pkg = pkg,
            activity = activity,
            screenW = safeW,
            screenH = safeH,
            treeHash = sha1Prefix(hashInput),
            nodes = nodes,
        )
    }

    private fun sha1Prefix(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(12)
        for (i in 0 until 6) {
            val b = digest[i].toInt() and 0xFF
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }
}
