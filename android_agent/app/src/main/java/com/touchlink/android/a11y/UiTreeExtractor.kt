package com.touchlink.android.a11y

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import com.touchlink.android.wechat.WECHAT_PACKAGE
import com.touchlink.android.wechat.WeChatInAppAccountDetector
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max

data class UiNodeSummary(
    val id: Int,
    val cls: String,
    val res: String,
    val text: String,
    val desc: String,
    val bounds: IntArray, // [x1, y1, x2, y2] normalized 0..1000
    val flags: List<String>,
    val win: String = "app", // "top" | "dialog" | "app"
    val hint: String = "",
    val stateDesc: String = "",
    val canScroll: List<String> = emptyList(),
    val depth: Int = 0,
    val src: String = "a11y",
) {
    fun centerNorm(): Pair<Int, Int> {
        val cx = ((bounds[0] + bounds[2]) / 2).coerceIn(0, 1000)
        val cy = ((bounds[1] + bounds[3]) / 2).coerceIn(0, 1000)
        return cx to cy
    }

    fun isInteractive(): Boolean = flags.any {
        it == "clickable" || it == "editable" || it == "checkable" || it == "long_clickable"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("cls", cls)
        if (res.isNotEmpty()) put("res", res)
        if (text.isNotEmpty()) put("text", text)
        if (desc.isNotEmpty()) put("desc", desc)
        if (hint.isNotEmpty()) put("hint", hint)
        if (stateDesc.isNotEmpty()) put("state_desc", stateDesc)
        put("bounds", JSONArray().apply {
            bounds.forEach { put(it) }
        })
        if (flags.isNotEmpty()) {
            put("flags", JSONArray().apply {
                flags.forEach { put(it) }
            })
        }
        if (canScroll.isNotEmpty()) {
            put("can_scroll", JSONArray().apply {
                canScroll.forEach { put(it) }
            })
        }
        if (win.isNotEmpty() && win != "app") {
            put("win", win)
        }
        if (depth > 0) put("depth", depth)
        if (src != "a11y") put("src", src)
    }
}

enum class ObserveTreeDiagStage {
    OK,
    EMPTY_WINDOWS,
    NO_APP_ROOT,
    ZERO_CHILD_ROOT,
    FILTERED_EMPTY,
    IME_OCCLUDED_ALL,
    IME_ABNORMAL_OCCLUDED_ALL,
    BLOCKED_EXTRACTOR,
    GUARD_BLOCKED,
    INCLUDE_TREE_FALSE,
    BRIDGE_NULL,
    RPC_EMPTY,
}

data class UiTreeExtractDiagStats(
    val rawWindowCount: Int = 0,
    val appWindowCount: Int = 0,
    val visibleMetaCount: Int = 0,
    val readableMetaCount: Int = 0,
    val rootNonNullCount: Int = 0,
    val rootRefreshedCount: Int = 0,
    val rootZeroChildCount: Int = 0,
    val usedActiveRootFallback: Boolean = false,
    val visitedNodeCount: Int = 0,
    val validBoundsCount: Int = 0,
    val meaningfulCount: Int = 0,
    val imeEffective: Boolean = false,
    val imeAbnormalBounds: Boolean = false,
    val imeOccludedCount: Int = 0,
    val modalOccludedCount: Int = 0,
    val dedupedCount: Int = 0,
    val extractedNodeCount: Int = 0,
    val extractorBlocked: Boolean = false,
    val guardAllowed: Boolean = true,
    val postGuardAllowed: Boolean = true,
    val guardStrippedNodes: Boolean = false,
) {
    fun resolveStage(
        includeTree: Boolean,
        bridgeNull: Boolean,
        envelopeNodeCount: Int,
        rpcNodeCount: Int,
    ): ObserveTreeDiagStage = when {
        !includeTree -> ObserveTreeDiagStage.INCLUDE_TREE_FALSE
        bridgeNull -> ObserveTreeDiagStage.BRIDGE_NULL
        guardStrippedNodes || !guardAllowed || !postGuardAllowed -> ObserveTreeDiagStage.GUARD_BLOCKED
        extractorBlocked -> ObserveTreeDiagStage.BLOCKED_EXTRACTOR
        envelopeNodeCount > 0 && rpcNodeCount > 0 -> ObserveTreeDiagStage.OK
        rawWindowCount == 0 && appWindowCount == 0 && extractedNodeCount == 0 -> ObserveTreeDiagStage.EMPTY_WINDOWS
        (appWindowCount == 0 || rootNonNullCount == 0) && extractedNodeCount == 0 -> ObserveTreeDiagStage.NO_APP_ROOT
        rootZeroChildCount > 0 && visitedNodeCount <= rootNonNullCount -> ObserveTreeDiagStage.ZERO_CHILD_ROOT
        extractedNodeCount == 0 && imeEffective && imeOccludedCount > 0 && imeOccludedCount >= meaningfulCount ->
            if (imeAbnormalBounds) ObserveTreeDiagStage.IME_ABNORMAL_OCCLUDED_ALL else ObserveTreeDiagStage.IME_OCCLUDED_ALL
        extractedNodeCount == 0 -> ObserveTreeDiagStage.FILTERED_EMPTY
        envelopeNodeCount == 0 || rpcNodeCount == 0 -> ObserveTreeDiagStage.RPC_EMPTY
        else -> ObserveTreeDiagStage.OK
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
    val imeVisible: Boolean = false,
    val imeBounds: IntArray? = null,
    val windowCount: Int = 1,
    val snapshotId: String = "",
    val rotation: Int = 0,
    val loading: Boolean = false,
    val truncatedNodes: Int = 0,
    val preserveFullText: Boolean = false,
    internal val debugStats: UiTreeExtractDiagStats? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ts_ms", tsMs)
        if (snapshotId.isNotEmpty()) put("snapshot_id", snapshotId)
        put("pkg", pkg)
        put("activity", activity)
        put("screen_w", screenW)
        put("screen_h", screenH)
        put("rotation", rotation)
        put("tree_hash", treeHash)
        put("node_count", nodes.size)
        put("truncated_nodes", truncatedNodes)
        put("loading", loading)
        put("ime_visible", imeVisible)
        if (imeBounds != null && imeBounds.size == 4) {
            put("ime_bounds", JSONArray().apply { imeBounds.forEach { put(it) } })
        }
        put("window_count", windowCount)
        put("nodes", JSONArray().apply {
            nodes.forEach { put(it.toJson()) }
        })
    }
}

data class WindowRootEntry(
    val root: AccessibilityNodeInfo,
    val bounds: Rect,
    val label: String, // "dialog" | "top" | "app"
    val zOrder: Int,   // 0 = topmost
    val pkg: String = "",
    val windowTitle: String = "",
    val windowId: Int = -1,
    val osWindowUserMatchPrimary: Boolean? = null,
)

object UiTreeExtractor {
    private const val OWN_PACKAGE = "com.touchlink.android"
    private const val MAX_RAW_CANDIDATES = 1400
    private val snapshotSeq = AtomicLong(1L)

    internal fun extractNodeRawText(
        rawNodeText: CharSequence?,
        isEditable: Boolean,
    ): String {
        val raw = rawNodeText?.toString().orEmpty()
        return if (isEditable) raw else raw.trim()
    }

    internal fun shouldReportShowingHint(
        pkg: String?,
        isEditable: Boolean,
        isShowingHintText: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean = sdkInt >= Build.VERSION_CODES.O &&
        isEditable &&
        isShowingHintText &&
        WeChatInAppAccountDetector.isWeChatPackage(pkg)

    internal fun boundNodeText(
        rawText: String,
        isPassword: Boolean,
        maskPasswords: Boolean,
        preserveFullText: Boolean,
    ): String = when {
        isPassword && maskPasswords && rawText.isNotEmpty() -> "***"
        !preserveFullText && rawText.length > 240 -> rawText.take(240)
        else -> rawText
    }

    internal fun boundNodeDesc(
        rawDesc: String,
        preserveFullText: Boolean,
    ): String = if (!preserveFullText && rawDesc.length > 200) rawDesc.take(200) else rawDesc

    /**
     * Classifies full-screen or top-anchored IME bounds for debug diagnostics only.
     * Occlusion filtering MUST preserve standard IME bounds checks so actually occluded nodes
     * never become clickable.
     */
    internal fun isAbnormalImeBounds(
        imeVisible: Boolean,
        imeBounds: IntArray?,
    ): Boolean {
        if (!imeVisible || imeBounds == null || imeBounds.size != 4) return false
        val left = imeBounds[0]
        val top = imeBounds[1]
        val right = imeBounds[2]
        val bottom = imeBounds[3]
        if (right <= left || bottom <= top) return true
        return top < 200 || (bottom - top) > 780
    }

    internal fun isNodeOccludedByIme(
        nodeCenterYNorm: Int,
        isFocused: Boolean,
        imeVisible: Boolean,
        imeBounds: IntArray?,
    ): Boolean = imeVisible && imeBounds != null && imeBounds.size >= 4 &&
        nodeCenterYNorm >= imeBounds[1] + 10 && !isFocused

    fun nextSnapshotId(): String = "snap_${snapshotSeq.getAndIncrement()}"

    /**
     * Computes a compact semantic diff between two UI snapshots so the cloud brain
     * immediately sees what appeared, disappeared, or changed after the last action.
     */
    fun computeUiDiff(prev: UiTreeSnapshot?, curr: UiTreeSnapshot): JSONObject? {
        if (prev == null) return null
        val prevLabels = prev.nodes.mapNotNull { labelOf(it) }.toSet()
        val currLabels = curr.nodes.mapNotNull { labelOf(it) }.toSet()
        val added = (currLabels - prevLabels).take(8)
        val removed = (prevLabels - currLabels).take(8)
        val pkgChanged = prev.pkg != curr.pkg
        val hashChanged = prev.treeHash != curr.treeHash
        if (!pkgChanged && !hashChanged && added.isEmpty() && removed.isEmpty()) {
            return JSONObject().put("changed", false)
        }
        return JSONObject().apply {
            put("changed", true)
            if (pkgChanged) put("pkg_changed", "${prev.pkg} -> ${curr.pkg}")
            if (added.isNotEmpty()) put("added", JSONArray(added))
            if (removed.isNotEmpty()) put("removed", JSONArray(removed))
            put("node_delta", curr.nodes.size - prev.nodes.size)
        }
    }

    private fun labelOf(n: UiNodeSummary): String? {
        val raw = when {
            n.text.isNotEmpty() -> n.text
            n.desc.isNotEmpty() -> n.desc
            else -> ""
        }.trim()
        return raw.takeIf { it.isNotEmpty() }?.take(36)
    }

    private data class CandidateNode(
        val cls: String,
        val res: String,
        val text: String,
        val desc: String,
        val hint: String,
        val stateDesc: String,
        val bounds: IntArray,
        val flags: List<String>,
        val canScroll: List<String>,
        val win: String,
        val depth: Int,
        val zOrder: Int,
        val score: Int,
    )

    fun extract(
        root: AccessibilityNodeInfo?,
        screenW: Int,
        screenH: Int,
        fallbackPkg: String,
        activity: String,
        maxNodes: Int = 140,
        maskPasswords: Boolean = true,
        rotation: Int = 0,
    ): UiTreeSnapshot {
        val list = if (root != null) {
            val r = Rect()
            root.getBoundsInScreen(r)
            listOf(WindowRootEntry(root, r, "app", 0))
        } else {
            emptyList()
        }
        return extractMultiWindow(
            windows = list,
            screenW = screenW,
            screenH = screenH,
            fallbackPkg = fallbackPkg,
            activity = activity,
            maxNodes = maxNodes,
            maskPasswords = maskPasswords,
            imeVisible = false,
            imeBounds = null,
            rotation = rotation,
        )
    }

    fun extractMultiWindow(
        windows: List<WindowRootEntry>,
        screenW: Int,
        screenH: Int,
        fallbackPkg: String,
        activity: String,
        maxNodes: Int = 140,
        maskPasswords: Boolean = true,
        imeVisible: Boolean = false,
        imeBounds: IntArray? = null,
        rotation: Int = 0,
        preserveFullText: Boolean = false,
    ): UiTreeSnapshot {
        val safeW = max(1, screenW)
        val safeH = max(1, screenH)
        val now = System.currentTimeMillis()
        val snapId = nextSnapshotId()
        if (windows.isEmpty()) {
            return UiTreeSnapshot(
                tsMs = now,
                pkg = fallbackPkg,
                activity = activity,
                screenW = safeW,
                screenH = safeH,
                treeHash = sha1Prefix("empty|$fallbackPkg|$activity|$imeVisible"),
                nodes = emptyList(),
                imeVisible = imeVisible,
                imeBounds = imeBounds,
                windowCount = 0,
                snapshotId = snapId,
                rotation = rotation,
                debugStats = UiTreeExtractDiagStats(
                    appWindowCount = 0,
                    imeEffective = imeVisible && imeBounds != null,
                    imeAbnormalBounds = isAbnormalImeBounds(imeVisible, imeBounds),
                ),
            )
        }

        var hasCloneWindow = false
        var wechatWindowCount = 0
        var hasUnknownPkgWindow = false
        for (entry in windows) {
            val entryPkg = entry.pkg.ifBlank { entry.root.packageName?.toString().orEmpty() }.trim()
            val isWxPkg = WeChatInAppAccountDetector.isWeChatPackage(entryPkg)
            val isCloneTitle = WeChatInAppAccountDetector.hasCloneTitleMarker(entry.windowTitle)
            if (entry.osWindowUserMatchPrimary == false ||
                (isCloneTitle && (isWxPkg || entryPkg.isBlank()))
            ) {
                hasCloneWindow = true
            }
            if (isWxPkg || (entryPkg.isBlank() && WeChatInAppAccountDetector.hasWeChatOrCloneTitleHint(entry.windowTitle))) {
                wechatWindowCount++
            }
            if (entryPkg.isBlank()) {
                hasUnknownPkgWindow = true
            }
        }
        if (hasCloneWindow || (wechatWindowCount > 0 && (windows.size > 1 || hasUnknownPkgWindow))) {
            return blockedWeChatSnapshot(
                tsMs = now,
                screenW = safeW,
                screenH = safeH,
                windowCount = windows.size,
                snapshotId = snapId,
                rotation = rotation,
                debugStats = UiTreeExtractDiagStats(
                    appWindowCount = windows.size,
                    rootNonNullCount = windows.size,
                    extractorBlocked = true,
                ),
            )
        }

        val primaryPkg = windows.firstNotNullOfOrNull { w ->
            w.pkg.ifBlank { w.root.packageName?.toString().orEmpty() }
                .trim()
                .takeIf { it.isNotBlank() && it != OWN_PACKAGE }
        } ?: fallbackPkg

        val candidates = ArrayList<CandidateNode>(192)
        val rect = Rect()
        var loadingDetected = false
        var sawWeChatNode = false
        val imeActive = imeVisible && imeBounds != null && imeBounds.size >= 4
        val imeAbnormal = isAbnormalImeBounds(imeVisible, imeBounds)
        var visitedNodeCount = 0
        var validBoundsCount = 0
        var meaningfulCount = 0
        var imeOccludedCount = 0
        var modalOccludedCount = 0

        // Track normalized coverage rects of higher-Z modal/dialog windows for occlusion filtering
        val upperModalNormRects = ArrayList<IntArray>()

        for (entry in windows) {
            val entryPkg = entry.pkg.ifBlank { entry.root.packageName?.toString().orEmpty() }.trim()
            val winBoundsNorm = rectToNorm(entry.bounds, safeW, safeH)
            val isUpperModal = entry.zOrder == 0 && entry.label == "dialog"

            fun visit(node: AccessibilityNodeInfo, depth: Int) {
                if (candidates.size >= MAX_RAW_CANDIDATES || depth > 42) return

                visitedNodeCount++
                val nodePkg = node.packageName?.toString().orEmpty()
                if (nodePkg == OWN_PACKAGE) return
                if (WeChatInAppAccountDetector.isWeChatPackage(nodePkg)) {
                    sawWeChatNode = true
                }

                node.getBoundsInScreen(rect)
                val validBounds = rect.width() > 0 && rect.height() > 0 &&
                    rect.right > 0 && rect.bottom > 0 &&
                    rect.left < safeW && rect.top < safeH
                if (validBounds) validBoundsCount++

                val rawCls = node.className?.toString().orEmpty()
                val cls = rawCls.substringAfterLast('.')
                if (validBounds && node.isVisibleToUser && cls.contains("ProgressBar", ignoreCase = true)) {
                    loadingDetected = true
                }
                val rawRes = node.viewIdResourceName.orEmpty()
                val res = rawRes.substringAfter(":id/", rawRes)

                val isPassword = node.isPassword
                val rawText = extractNodeRawText(node.text, node.isEditable)
                var text = boundNodeText(rawText, isPassword, maskPasswords, preserveFullText)
                val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
                val desc = boundNodeDesc(rawDesc, preserveFullText)
                if (text.isEmpty() && desc.isEmpty() && !isPassword && !node.isEditable && validBounds &&
                    (node.isClickable || node.isCheckable) &&
                    !WeChatInAppAccountDetector.isWeChatPackage(nodePkg.ifBlank { entryPkg })
                ) {
                    val nbLookup = rectToNorm(rect, safeW, safeH)
                    val cachedEvtLabel = AgentAccessibilityService.Companion.EventTextCache.lookup(
                        nodePkg.ifBlank { entryPkg },
                        node.windowId,
                        nbLookup,
                        now,
                    )
                    if (!cachedEvtLabel.isNullOrBlank()) {
                        text = cachedEvtLabel
                    }
                }
                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    node.hintText?.toString()?.trim().orEmpty().take(64)
                } else ""
                val stateDesc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    node.stateDescription?.toString()?.trim().orEmpty().take(40)
                } else ""

                val flags = ArrayList<String>(6)
                if (node.isClickable) flags.add("clickable")
                if (node.isLongClickable) flags.add("long_clickable")
                if (node.isEditable) flags.add("editable")
                if (node.isScrollable) flags.add("scrollable")
                if (node.isCheckable) {
                    flags.add("checkable")
                    if (node.isChecked) flags.add("checked") else flags.add("unchecked")
                } else if (node.isChecked) {
                    flags.add("checked")
                }
                if (node.isSelected) flags.add("selected")
                if (node.isFocused) flags.add("focused")
                if (isPassword) flags.add("password")
                if (!node.isEnabled) flags.add("disabled")
                val effectiveNodePkg = nodePkg.ifBlank { entryPkg }
                val isShowingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText
                if (shouldReportShowingHint(effectiveNodePkg, node.isEditable, isShowingHint)) {
                    flags.add("showing_hint")
                }

                val canScroll = ArrayList<String>(2)
                if (node.isScrollable) {
                    val acts = runCatching { node.actionList }.getOrNull().orEmpty()
                    if (acts.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }) canScroll.add("fwd")
                    if (acts.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD }) canScroll.add("back")
                }

                // Do NOT early-return on !isVisibleToUser for containers (WeChat/ColorOS quirk)
                val meaningful = validBounds && (node.isVisibleToUser || text.isNotEmpty() || desc.isNotEmpty()) && (
                    text.isNotEmpty() ||
                        desc.isNotEmpty() ||
                        hint.isNotEmpty() ||
                        node.isClickable ||
                        node.isEditable ||
                        node.isScrollable ||
                        node.isCheckable
                    )

                if (meaningful) {
                    meaningfulCount++
                    val nb = rectToNorm(rect, safeW, safeH)
                    val cx = (nb[0] + nb[2]) / 2
                    val cy = (nb[1] + nb[3]) / 2
                    val occludedByModal = entry.zOrder > 0 && upperModalNormRects.any { m ->
                        cx in m[0]..m[2] && cy in m[1]..m[3]
                    }
                    val occludedByIme = isNodeOccludedByIme(cy, node.isFocused, imeVisible, imeBounds)
                    if (occludedByModal) modalOccludedCount++
                    if (occludedByIme) imeOccludedCount++

                    if (!occludedByModal && !occludedByIme) {
                        var score = 0
                        if (entry.zOrder == 0) score += 25
                        if (entry.label == "dialog") score += 35
                        if (node.isEditable) score += 45
                        if (node.isClickable || node.isCheckable) score += 34
                        if (node.isLongClickable) score += 12
                        if (node.isScrollable) score += 16
                        if (text.isNotEmpty()) score += 18
                        if (desc.isNotEmpty()) score += 14
                        if (hint.isNotEmpty()) score += 6
                        if (res.isNotEmpty()) score += 6
                        if (node.isFocused || node.isSelected) score += 8
                        if (cy >= 880 || cy <= 130) score += 12
                        val area = (nb[2] - nb[0]) * (nb[3] - nb[1])
                        if (area > 600_000 && text.isEmpty() && desc.isEmpty()) score -= 25

                        candidates.add(
                            CandidateNode(
                                cls = cls,
                                res = res,
                                text = text,
                                desc = desc,
                                hint = hint,
                                stateDesc = stateDesc,
                                bounds = nb,
                                flags = flags,
                                canScroll = canScroll,
                                win = entry.label,
                                depth = (depth / 3).coerceIn(0, 5),
                                zOrder = entry.zOrder,
                                score = score,
                            )
                        )
                    }
                }

                val childCount = node.childCount
                for (i in 0 until childCount) {
                    if (candidates.size >= MAX_RAW_CANDIDATES) break
                    val child = node.getChild(i) ?: continue
                    try {
                        visit(child, depth + 1)
                    } finally {
                        @Suppress("DEPRECATION")
                        runCatching { child.recycle() }
                    }
                }
            }

            visit(entry.root, 0)
            if (isUpperModal) {
                upperModalNormRects.add(winBoundsNorm)
            }
        }

        if (sawWeChatNode && (windows.size > 1 || !WeChatInAppAccountDetector.isWeChatPackage(primaryPkg))) {
            return blockedWeChatSnapshot(
                tsMs = now,
                screenW = safeW,
                screenH = safeH,
                windowCount = windows.size,
                snapshotId = snapId,
                rotation = rotation,
                debugStats = UiTreeExtractDiagStats(
                    appWindowCount = windows.size,
                    rootNonNullCount = windows.size,
                    visitedNodeCount = visitedNodeCount,
                    validBoundsCount = validBoundsCount,
                    meaningfulCount = meaningfulCount,
                    imeEffective = imeActive,
                    imeAbnormalBounds = imeAbnormal,
                    imeOccludedCount = imeOccludedCount,
                    modalOccludedCount = modalOccludedCount,
                    extractorBlocked = true,
                ),
            )
        }

        // Deduplicate near-identical overlapping nodes
        val deduped = ArrayList<CandidateNode>(candidates.size)
        for (cand in candidates) {
            val dupIdx = deduped.indexOfFirst { existing ->
                existing.zOrder == cand.zOrder &&
                    abs(existing.bounds[0] - cand.bounds[0]) <= 5 &&
                    abs(existing.bounds[1] - cand.bounds[1]) <= 5 &&
                    abs(existing.bounds[2] - cand.bounds[2]) <= 5 &&
                    abs(existing.bounds[3] - cand.bounds[3]) <= 5 &&
                    existing.text == cand.text &&
                    existing.desc == cand.desc
            }
            if (dupIdx < 0) {
                deduped.add(cand)
            } else {
                val existing = deduped[dupIdx]
                val mergedFlags = (existing.flags + cand.flags).distinct()
                val mergedScroll = (existing.canScroll + cand.canScroll).distinct()
                val better = if (cand.score > existing.score) cand else existing
                deduped[dupIdx] = better.copy(
                    flags = mergedFlags,
                    canScroll = mergedScroll,
                    res = better.res.ifEmpty { if (better === cand) existing.res else cand.res },
                    hint = better.hint.ifEmpty { if (better === cand) existing.hint else cand.hint },
                )
            }
        }

        val truncatedCount = max(0, deduped.size - maxNodes)
        val selected = if (deduped.size > maxNodes) {
            deduped.sortedByDescending { it.score }.take(maxNodes)
        } else {
            deduped
        }.sortedWith(
            compareBy<CandidateNode>(
                { it.zOrder },
                { it.bounds[1] / 24 },
                { it.bounds[0] },
            )
        )

        val nodes = selected.mapIndexed { idx, c ->
            UiNodeSummary(
                id = idx + 1,
                cls = c.cls,
                res = c.res,
                text = c.text,
                desc = c.desc,
                bounds = c.bounds,
                flags = c.flags,
                win = c.win,
                hint = c.hint,
                stateDesc = c.stateDesc,
                canScroll = c.canScroll,
                depth = c.depth,
            )
        }

        val hashInput = buildString {
            append(primaryPkg).append('|').append(activity).append('|').append(imeVisible).append('|')
            for (n in nodes) {
                append(n.win).append(':')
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
            pkg = primaryPkg,
            activity = activity,
            screenW = safeW,
            screenH = safeH,
            treeHash = sha1Prefix(hashInput),
            nodes = nodes,
            imeVisible = imeVisible,
            imeBounds = imeBounds,
            windowCount = windows.size,
            snapshotId = snapId,
            rotation = rotation,
            loading = loadingDetected,
            truncatedNodes = truncatedCount,
            preserveFullText = preserveFullText,
            debugStats = UiTreeExtractDiagStats(
                appWindowCount = windows.size,
                rootNonNullCount = windows.size,
                visitedNodeCount = visitedNodeCount,
                validBoundsCount = validBoundsCount,
                meaningfulCount = meaningfulCount,
                imeEffective = imeActive,
                imeAbnormalBounds = imeAbnormal,
                imeOccludedCount = imeOccludedCount,
                modalOccludedCount = modalOccludedCount,
                dedupedCount = deduped.size,
                extractedNodeCount = nodes.size,
            ),
        )
    }

    private fun blockedWeChatSnapshot(
        tsMs: Long,
        screenW: Int,
        screenH: Int,
        windowCount: Int,
        snapshotId: String,
        rotation: Int,
        debugStats: UiTreeExtractDiagStats? = null,
    ): UiTreeSnapshot = UiTreeSnapshot(
        tsMs = tsMs,
        pkg = WECHAT_PACKAGE,
        activity = "",
        screenW = screenW,
        screenH = screenH,
        treeHash = "blocked_wechat_multi_window",
        nodes = emptyList(),
        imeVisible = false,
        imeBounds = null,
        windowCount = windowCount,
        snapshotId = snapshotId,
        rotation = rotation,
        loading = false,
        truncatedNodes = 0,
        debugStats = debugStats,
    )

    private fun rectToNorm(rect: Rect, safeW: Int, safeH: Int): IntArray {
        val nx1 = ((rect.left.coerceIn(0, safeW) * 1000) / safeW).coerceIn(0, 1000)
        val ny1 = ((rect.top.coerceIn(0, safeH) * 1000) / safeH).coerceIn(0, 1000)
        val nx2 = ((rect.right.coerceIn(0, safeW) * 1000) / safeW).coerceIn(0, 1000)
        val ny2 = ((rect.bottom.coerceIn(0, safeH) * 1000) / safeH).coerceIn(0, 1000)
        return intArrayOf(nx1, ny1, nx2, ny2)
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
