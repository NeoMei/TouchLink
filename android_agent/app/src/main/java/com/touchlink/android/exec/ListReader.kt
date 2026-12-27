package com.touchlink.android.exec

import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.a11y.UiNodeSummary
import com.touchlink.android.a11y.UiTreeSnapshot
import com.touchlink.android.agent.AgentRuntime
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/**
 * Single-RPC multi-page list collector (`action.read_list` / `type="read_list"`).
 *
 * Scrolls a list with zero-fling end-stop braking (`precise = true`), optionally fuses sparse/empty
 * Accessibility trees with on-device Chinese OCR (`fuseOcr`), clusters row text while ignoring fixed
 * top headers and bottom navigation bars, deduplicates across pages, and stops early at end-of-list.
 */
class ListReader(
    private val router: HybridActionRouter,
    private val observer: ObservationCollector,
) {
    companion object {
        /** Groups visible nodes on one page into logical row entries, skipping fixed header/footer bars. */
        fun extractRowsFromSnapshot(
            snap: UiTreeSnapshot,
            minY: Int = 95,
            maxY: Int = 905,
            filterQuery: String = "",
        ): List<JSONObject> {
            val usable = snap.nodes.filter { n ->
                val txt = n.text.ifBlank { n.desc }.trim()
                if (txt.isEmpty() || txt == "***") return@filter false
                if (n.bounds.size != 4) return@filter false
                val cy = (n.bounds[1] + n.bounds[3]) / 2
                cy in minY..maxY
            }
            if (usable.isEmpty()) return emptyList()

            // Cluster nodes whose vertical centers lie within ~28 normalized units (same visual row)
            val sorted = usable.sortedWith(compareBy<UiNodeSummary>({ (it.bounds[1] + it.bounds[3]) / 2 }, { it.bounds[0] }))
            val rows = ArrayList<MutableList<UiNodeSummary>>()
            for (n in sorted) {
                val cy = (n.bounds[1] + n.bounds[3]) / 2
                val lastRow = rows.lastOrNull()
                if (lastRow == null) {
                    rows.add(mutableListOf(n))
                } else {
                    val rowCy = lastRow.map { (it.bounds[1] + it.bounds[3]) / 2 }.average()
                    if (kotlin.math.abs(cy - rowCy) <= 28.0) {
                        lastRow.add(n)
                    } else {
                        rows.add(mutableListOf(n))
                    }
                }
            }

            val q = filterQuery.trim()
            val result = ArrayList<JSONObject>(rows.size)
            for (row in rows) {
                row.sortBy { it.bounds[0] }
                val parts = ArrayList<String>(row.size)
                for (n in row) {
                    val t = n.text.ifBlank { n.desc }.trim()
                    if (t.isNotEmpty() && parts.none { it.contains(t) || (t.contains(it) && kotlin.math.abs(it.length - t.length) <= 2) }) {
                        parts.add(t)
                    }
                }
                val combined = parts.joinToString(" | ").trim()
                if (combined.isEmpty()) continue
                if (q.isNotEmpty() && !combined.contains(q, ignoreCase = true)) continue

                val x1 = row.minOf { it.bounds[0] }
                val y1 = row.minOf { it.bounds[1] }
                val x2 = row.maxOf { it.bounds[2] }
                val y2 = row.maxOf { it.bounds[3] }
                result.add(
                    JSONObject().apply {
                        put("text", combined)
                        put("cx", (x1 + x2) / 2)
                        put("cy", (y1 + y2) / 2)
                        put("bounds", JSONArray().put(x1).put(y1).put(x2).put(y2))
                        put("src", if (row.any { it.src == "ocr" || it.src == "a11y+ocr" }) "ocr" else "a11y")
                    }
                )
            }
            return result
        }

        fun normalizeFingerprint(text: String): String =
            text.lowercase().replace(Regex("""\s+"""), " ").trim()
    }

    suspend fun readList(params: JSONObject): JSONObject {
        val t0 = System.currentTimeMillis()
        val direction = params.optString("direction", "down").lowercase()
        val maxScrolls = params.optInt("max_scrolls", 5).coerceIn(0, 15)
        val maxItems = params.optInt("max_items", 80).coerceIn(5, 250)
        val minY = params.optInt("min_y", 95).coerceIn(0, 450)
        val maxY = params.optInt("max_y", 905).coerceIn(550, 1000)
        val filterQuery = params.optString("query", "").trim()
        val fuseOcr = params.optBoolean("fuse_ocr", params.optBoolean("include_ocr", true))
        val returnFinalObserve = params.optBoolean("return_observe", true)
        val selector = params.optJSONObject("selector")

        val basePolicy = ExecPolicy.fromJson(params.optJSONObject("policy") ?: params).copy(
            verifyChange = false,
            safetyNet = false,
            safetyMode = SafetyGate.Mode.OFF,
        )

        val collectedItems = JSONArray()
        val seenFingerprints = LinkedHashSet<String>()
        var pagesVisited = 0
        var stopReason = "max_scrolls_reached"
        var lastTreeHash = ""
        var lastVisualHash = ""
        var stagnantPages = 0
        var lastObsEnvelope: JSONObject? = null

        for (page in 0..maxScrolls) {
            currentCoroutineContext().ensureActive()
            val detailed = observer.collectDetailed(
                includeTree = true,
                includeScreenshot = false,
                fuseOcr = fuseOcr,
                maxNodes = 150,
            )
            lastObsEnvelope = detailed.envelope
            val snap = detailed.snapshot
            pagesVisited = page + 1

            var newOnThisPage = 0
            if (snap != null) {
                val rows = extractRowsFromSnapshot(snap, minY = minY, maxY = maxY, filterQuery = filterQuery)
                for (row in rows) {
                    val fp = normalizeFingerprint(row.optString("text", ""))
                    if (fp.isNotEmpty() && seenFingerprints.add(fp)) {
                        row.put("page", page + 1)
                        collectedItems.put(row)
                        newOnThisPage++
                        if (collectedItems.length() >= maxItems) break
                    }
                }
            }

            if (collectedItems.length() >= maxItems) {
                stopReason = "max_items_reached"
                break
            }

            val currTreeHash = snap?.treeHash.orEmpty()
            val currVisHash = detailed.envelope.optString("visual_hash", "")
            if (page > 0) {
                val sameHash = (currTreeHash.isNotEmpty() && currTreeHash == lastTreeHash) &&
                    (currVisHash.isEmpty() || currVisHash == lastVisualHash)
                if (newOnThisPage == 0 || sameHash) {
                    stagnantPages++
                    if ((stagnantPages >= 1 && sameHash) || stagnantPages >= 2) {
                        stopReason = "end_of_list"
                        break
                    }
                } else {
                    stagnantPages = 0
                }
            }
            lastTreeHash = currTreeHash
            lastVisualHash = currVisHash

            if (page == maxScrolls) {
                stopReason = "max_scrolls_reached"
                break
            }

            // Perform zero-inertia precise scroll to next page
            val scrollAct = JSONObject()
                .put("type", "scroll_node")
                .put("direction", direction)
                .put("precise", true)
                .put("ms", 460)
            if (selector != null) scrollAct.put("selector", selector)

            val scrollRes = router.execute(scrollAct, basePolicy)
            if (!scrollRes.ok) {
                stopReason = "scroll_failed"
                break
            }
            AgentAccessibilityService.instance?.waitForUiSettled(minWaitMs = 260L, quietMs = 280L, maxWaitMs = 1100L)
                ?: delay(420L)
        }

        AgentRuntime.log("LST", "read_list 完成: ${collectedItems.length()} 条 ($pagesVisited 页, $stopReason)")
        return JSONObject().apply {
            put("ok", true)
            put("executor_actual", "list_reader")
            put("pages_visited", pagesVisited)
            put("item_count", collectedItems.length())
            put("stop_reason", stopReason)
            put("items", collectedItems)
            put("latency_ms", System.currentTimeMillis() - t0)
            if (returnFinalObserve && lastObsEnvelope != null) {
                put("observation", lastObsEnvelope)
            }
        }
    }
}
