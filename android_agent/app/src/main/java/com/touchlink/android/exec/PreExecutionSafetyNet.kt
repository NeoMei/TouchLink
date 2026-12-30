package com.touchlink.android.exec

import com.touchlink.android.a11y.NodeSelector
import com.touchlink.android.a11y.OcrTreeFuser
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.a11y.UiTreeSnapshot
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

sealed class SafetyNetVerdict {
    data class Pass(
        val action: JSONObject,
        val healedCenter: Pair<Int, Int>? = null,
        val wasShifted: Boolean = false,
        val note: String = "",
    ) : SafetyNetVerdict()

    data class Intercepted(
        val category: String, // "occupied" | "disappeared"
        val errorCode: String,
        val detail: String,
    ) : SafetyNetVerdict()
}

/**
 * Pre-execution UI Safety Net & Coordinate Drift Self-Healing engine.
 *
 * Adapted from Google ARTEMIS's `precondition_xml` & `pixel_safety_net` rules for TouchLink's
 * L2 A11y + L3 ESP32 physical HID router:
 * 1. Multi-signal weighted candidate scoring (`W_ID=0.50, W_TEXT=0.40, W_BOUNDS=0.30, W_COORD=0.30`)
 *    verifies that the target element from `refSnap` still exists on `liveSnap`.
 * 2. Coordinate Self-Healing (`shifted`): when the target control drifted due to list scrolling,
 *    banner insertion, or IME layout shift, heals target coordinates before firing ESP32 HID / A11y tap.
 * 3. Occlusion & Disappearance Interception (`SAFETY_NET_OCCUPIED` / `SAFETY_NET_DISAPPEARED`):
 *    blocks stale clicks when an unexpected `dialog` modal or foreground app switch covers the target,
 *    or when a specific control disappeared, respecting the Surface Rule for pure coordinate taps.
 */
object PreExecutionSafetyNet {
    private const val W_ID = 0.50f
    private const val W_TEXT = 0.40f
    private const val W_BOUNDS = 0.30f
    private const val W_COORD = 0.30f

    private const val PASS_SCORE_THRESHOLD = 0.64f
    private const val HEAL_SCORE_THRESHOLD = 0.70f
    private const val DISAPPEARED_SCORE_FLOOR = 0.45f
    private const val MIN_SHIFT_NORM_DIST = 18.0
    private const val MAX_HEAL_NORM_DIST = 440.0
    private const val DISTINCT_CONTROL_MAX_AREA = 220_000 // < 22% of screen area

    val VALIDATED_ACTIONS = setOf(
        "click_node",
        "long_click_node",
        "double_tap",
        "set_text",
        "set_checked",
        "tap_coord",
    )

    fun shouldValidate(action: JSONObject, policy: ExecPolicy): Boolean {
        if (!policy.safetyNet) return false
        val type = action.optString("type", "").trim().lowercase()
        if (type !in VALIDATED_ACTIONS) return false
        return !policy.snapshotId.isNullOrBlank() || action.optBoolean("enforce_safety_net", false)
    }

    fun evaluate(
        action: JSONObject,
        refSnap: UiTreeSnapshot?,
        liveSnap: UiTreeSnapshot?,
        humanize: HumanizeMode = HumanizeMode.STEALTH,
    ): SafetyNetVerdict {
        if (liveSnap == null) return SafetyNetVerdict.Pass(action = action)

        // 0. Unexpected foreground package hijack check (when reference package was known)
        if (refSnap != null &&
            refSnap.pkg.isNotBlank() &&
            liveSnap.pkg.isNotBlank() &&
            refSnap.pkg != liveSnap.pkg
        ) {
            return SafetyNetVerdict.Intercepted(
                category = "occupied",
                errorCode = "SAFETY_NET_OCCUPIED",
                detail = "Foreground package changed before execution: expected=${refSnap.pkg}, live=${liveSnap.pkg}",
            )
        }

        if (liveSnap.nodes.isEmpty()) return SafetyNetVerdict.Pass(action = action)
        val selObj = action.optJSONObject("selector")
        val selector = NodeSelector.fromJson(selObj)
        val refNodeFromId = if (selector.nodeId != null && refSnap != null) {
            refSnap.nodes.firstOrNull { it.id == selector.nodeId }
        } else {
            null
        }

        val explicitX = if (action.has("x")) action.optInt("x", -1) else -1
        val explicitY = if (action.has("y")) action.optInt("y", -1) else -1
        val hasExplicitCoord = explicitX in 0..1000 && explicitY in 0..1000

        // Resolve intended target coordinate & reference control (Surface Rule vs Specific Control Rule)
        val refNodeAtCoord = if (refNodeFromId == null && hasExplicitCoord && refSnap != null) {
            findSmallestControlContaining(refSnap.nodes, explicitX, explicitY)
        } else {
            null
        }
        val refNode = refNodeFromId ?: refNodeAtCoord

        val expectedCoord: Pair<Int, Int>? = when {
            refNodeFromId != null && refNodeFromId.bounds.size == 4 -> refNodeFromId.centerNorm()
            hasExplicitCoord -> explicitX to explicitY
            refNode != null && refNode.bounds.size == 4 -> refNode.centerNorm()
            else -> null
        }

        // 1. Unexpected Blocking Dialog / Modal Check (`SAFETY_NET_OCCUPIED`)
        val targetWasDialog = refNode?.win == "dialog" ||
            (refSnap != null && expectedCoord != null && refSnap.nodes.any {
                it.win == "dialog" && containsPoint(it.bounds, expectedCoord.first, expectedCoord.second, pad = 6)
            })
        if (!targetWasDialog) {
            val liveDialogs = liveSnap.nodes.filter { it.win == "dialog" && it.bounds.size == 4 }
            if (liveDialogs.isNotEmpty()) {
                val coversTarget = if (expectedCoord != null) {
                    val dialogUnion = intArrayOf(
                        liveDialogs.minOf { it.bounds[0] },
                        liveDialogs.minOf { it.bounds[1] },
                        liveDialogs.maxOf { it.bounds[2] },
                        liveDialogs.maxOf { it.bounds[3] },
                    )
                    containsPoint(dialogUnion, expectedCoord.first, expectedCoord.second, pad = 16)
                } else {
                    true
                }
                if (coversTarget) {
                    val dialogSample = liveDialogs
                        .mapNotNull { it.text.ifBlank { it.desc }.ifBlank { null } }
                        .take(2)
                        .joinToString("/")
                        .ifBlank { liveDialogs.first().cls }
                    return SafetyNetVerdict.Intercepted(
                        category = "occupied",
                        errorCode = "SAFETY_NET_OCCUPIED",
                        detail = "Unexpected modal dialog now covers target area ($dialogSample)",
                    )
                }
            }
        }

        // Build target specification from selector + reference node
        val targetRes = selector.resId?.ifBlank { null } ?: refNode?.res?.ifBlank { null }
        val targetText = selector.text?.ifBlank { null }
            ?: selector.textContains?.ifBlank { null }
            ?: refNode?.text?.ifBlank { null }
        val targetDesc = selector.desc?.ifBlank { null }
            ?: selector.descContains?.ifBlank { null }
            ?: refNode?.desc?.ifBlank { null }
        val targetBounds = refNode?.bounds?.takeIf { it.size == 4 }

        val hasSemanticIdentity = !targetRes.isNullOrBlank() ||
            !targetText.isNullOrBlank() ||
            !targetDesc.isNullOrBlank()

        // Surface Rule: pure coordinate tap on a non-control surface (video body, map, blank backdrop)
        if (!hasSemanticIdentity && refNodeFromId == null) {
            return SafetyNetVerdict.Pass(action = action)
        }

        // If snapshot hash did not change at all since observation, target is guaranteed in place
        if (refSnap != null && refSnap.treeHash.isNotBlank() && refSnap.treeHash == liveSnap.treeHash) {
            return SafetyNetVerdict.Pass(action = action)
        }

        // 2. Score all live candidates with ARTEMIS multi-signal weights
        data class ScoredCandidate(
            val node: UiNodeSummary,
            val totalScore: Float,
            val semanticScore: Float,
            val dist: Double,
        )

        var best: ScoredCandidate? = null
        for (cand in liveSnap.nodes) {
            if (cand.bounds.size != 4) continue
            if (!targetWasDialog && cand.win == "dialog") continue
            if (selector.editableOnly && !cand.flags.contains("editable")) continue

            var weightedSum = 0f
            var weightTotal = 0f
            var bestSemantic = 0f

            if (!targetRes.isNullOrBlank()) {
                weightTotal += W_ID
                val idMatch = when {
                    cand.res.isBlank() -> 0f
                    cand.res.equals(targetRes, ignoreCase = true) ||
                        cand.res.endsWith(":id/$targetRes", ignoreCase = true) ||
                        targetRes.endsWith(":id/${cand.res}", ignoreCase = true) -> 1.0f
                    else -> 0f
                }
                weightedSum += W_ID * idMatch
                bestSemantic = max(bestSemantic, idMatch)
            }

            val labelQuery = targetText ?: targetDesc
            if (!labelQuery.isNullOrBlank()) {
                weightTotal += W_TEXT
                val simText = OcrTreeFuser.textSimilarity(labelQuery, cand.text)
                val simDesc = OcrTreeFuser.textSimilarity(labelQuery, cand.desc)
                val simHint = OcrTreeFuser.textSimilarity(labelQuery, cand.hint)
                val labelScore = max(simText, max(simDesc, simHint * 0.9f))
                weightedSum += W_TEXT * labelScore
                bestSemantic = max(bestSemantic, labelScore)
            }

            if (targetBounds != null) {
                weightTotal += W_BOUNDS
                val bScore = boundsShapeSimilarity(targetBounds, cand.bounds)
                weightedSum += W_BOUNDS * bScore
            }

            val (cx, cy) = cand.centerNorm()
            val dist = if (expectedCoord != null) {
                hypot((cx - expectedCoord.first).toDouble(), (cy - expectedCoord.second).toDouble())
            } else {
                0.0
            }
            if (expectedCoord != null) {
                weightTotal += W_COORD
                val coordScore = exp(-dist / 180.0).toFloat().coerceIn(0f, 1f)
                weightedSum += W_COORD * coordScore
            }

            if (weightTotal <= 0f) continue
            val normScore = (weightedSum / weightTotal).coerceIn(0f, 1f)
            if (best == null || normScore > best.totalScore) {
                best = ScoredCandidate(
                    node = cand,
                    totalScore = normScore,
                    semanticScore = bestSemantic,
                    dist = dist,
                )
            }
        }

        if (best == null || (hasSemanticIdentity && best.totalScore < DISAPPEARED_SCORE_FLOOR) ||
            (hasSemanticIdentity && best.semanticScore < 0.55f)
        ) {
            val targetLabel = listOfNotNull(
                targetText?.let { "text='$it'" },
                targetDesc?.let { "desc='$it'" },
                targetRes?.let { "res='$it'" },
            ).joinToString(", ").ifBlank { "node_id=${selector.nodeId}" }
            return SafetyNetVerdict.Intercepted(
                category = "disappeared",
                errorCode = "SAFETY_NET_DISAPPEARED",
                detail = "Target control ($targetLabel) is no longer present on live screen",
            )
        }

        // Check if expected coordinate still lands inside the matched live element bounds
        val landsInside = expectedCoord == null ||
            containsPoint(best.node.bounds, expectedCoord.first, expectedCoord.second, pad = 12)

        if (landsInside && best.totalScore >= PASS_SCORE_THRESHOLD) {
            return SafetyNetVerdict.Pass(action = action)
        }

        // 3. Coordinate Self-Healing (`shifted`)
        if (best.semanticScore >= 0.75f &&
            (best.totalScore >= HEAL_SCORE_THRESHOLD || best.semanticScore >= 0.90f) &&
            best.dist in MIN_SHIFT_NORM_DIST..MAX_HEAL_NORM_DIST
        ) {
            val healedPt = Humanizer.jitterPointInBounds(best.node.bounds, humanize)
            val cloned = JSONObject(action.toString()).apply {
                put("x", healedPt.first)
                put("y", healedPt.second)
                val updatedSel = (optJSONObject("selector")?.let { JSONObject(it.toString()) } ?: JSONObject()).apply {
                    remove("node_id")
                    if (best.node.res.isNotBlank() && optString("res_id").isBlank()) {
                        put("res_id", best.node.res)
                    }
                    if (best.node.text.isNotBlank() && optString("text").isBlank() && optString("text_contains").isBlank()) {
                        // The extractor bounds labels. Preserve explicit user selectors, but
                        // do not require a truncated summary to equal the full live label.
                        val bounded = !liveSnap.preserveFullText && best.node.text.length == 240
                        put(if (bounded) "text_contains" else "text", best.node.text)
                    } else if (best.node.desc.isNotBlank() && optString("desc").isBlank() && optString("desc_contains").isBlank()) {
                        val bounded = !liveSnap.preserveFullText && best.node.desc.length == 200
                        put(if (bounded) "desc_contains" else "desc", best.node.desc)
                    }
                }
                if (updatedSel.length() > 0) {
                    put("selector", updatedSel)
                }
            }
            val oldStr = expectedCoord?.let { "(${it.first},${it.second})" } ?: "(unresolved)"
            return SafetyNetVerdict.Pass(
                action = cloned,
                healedCenter = healedPt,
                wasShifted = true,
                note = "shifted $oldStr -> (${healedPt.first},${healedPt.second})",
            )
        }

        if (!landsInside) {
            return SafetyNetVerdict.Intercepted(
                category = "disappeared",
                errorCode = "SAFETY_NET_DISAPPEARED",
                detail = "Target shifted too far or became ambiguous (score=${"%.2f".format(best.totalScore)}, dist=${best.dist.toInt()})",
            )
        }

        return SafetyNetVerdict.Pass(action = action)
    }

    private fun findSmallestControlContaining(
        nodes: List<UiNodeSummary>,
        x: Int,
        y: Int,
    ): UiNodeSummary? {
        return nodes
            .filter { n ->
                n.bounds.size == 4 &&
                    n.isInteractive() &&
                    (n.text.isNotBlank() || n.desc.isNotBlank() || n.res.isNotBlank()) &&
                    containsPoint(n.bounds, x, y, pad = 4) &&
                    rectArea(n.bounds) <= DISTINCT_CONTROL_MAX_AREA
            }
            .minByOrNull { rectArea(it.bounds) }
    }

    private fun containsPoint(bounds: IntArray, x: Int, y: Int, pad: Int = 0): Boolean {
        if (bounds.size != 4) return false
        return x in (bounds[0] - pad)..(bounds[2] + pad) &&
            y in (bounds[1] - pad)..(bounds[3] + pad)
    }

    private fun rectArea(b: IntArray): Int {
        if (b.size != 4) return Int.MAX_VALUE
        return max(1, b[2] - b[0]) * max(1, b[3] - b[1])
    }

    private fun boundsShapeSimilarity(a: IntArray, b: IntArray): Float {
        val wa = max(1, a[2] - a[0]).toFloat()
        val ha = max(1, a[3] - a[1]).toFloat()
        val wb = max(1, b[2] - b[0]).toFloat()
        val hb = max(1, b[3] - b[1]).toFloat()
        val wRatio = min(wa, wb) / max(wa, wb)
        val hRatio = min(ha, hb) / max(ha, hb)
        return ((wRatio + hRatio) * 0.5f).coerceIn(0f, 1f)
    }
}
