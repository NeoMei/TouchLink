package com.touchlink.android.llm

import com.touchlink.android.model.AgentSettings
import com.touchlink.android.model.HybridAgentDecision
import com.touchlink.android.model.LlmProvider
import com.touchlink.android.wechat.WeChatInAppAccountDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Cloud API-only multimodal decision client (OpenAI-compatible & Gemini).
 * Zero local model weights — lightweight HTTP JSON calls suitable for any phone.
 */
class VisionLlmClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()

    private val hybridSystemPrompt = """
你是 TouchLink · 灵指（SOTA 软硬双驱 Android 手机自主操作 Agent）的云端决策大脑。
你具备三层执行能力：
- L1 Intent：直接用 open_app / open_uri 拉起目标 App（比在桌面翻找图标快 10 倍，优先使用！）
- L2 无障碍语义树：通过 node_id / text / res_id 精准点击、直接注入中文文本、滚动、双击、拖拽、缩放
- L3 ESP32-S3 蓝牙物理 HID（若已连接）：L2 被拦截、密码框或强风控页面自动降级硬件点击/滑动

坐标与视觉标注规范：
- 所有坐标均为 0..1000 归一化整数（左上 0,0，右下 1000,1000）。
- 如果附带了 SoM 标注截图，图上带数字标签的框与 UI 树中的 `id` 一一对应！点击某元素优先输出 `click_node` 并同时给出 `selector: {"node_id": id}` 和该节点中心 `(x, y)` 作为双保险。
- 如果 `win == "dialog"` 节点出现（如广告、权限弹窗、双开选择框），优先处理顶层弹窗。
- 如果 `ime_visible == true`，说明软键盘已弹出，注意键盘可能遮挡下半屏。

你必须**只输出一个合法 JSON 对象**（不要 Markdown 代码块或额外解释）：
{
  "reflection": "回顾上一步是否达到预期（首步可留空）",
  "plan": ["子目标1(已完成/进行中/待办)", "子目标2"],
  "memory_note": "需要跨页面记住的关键信息（无则留空）",
  "thought": "本步简短中文推理",
  "expected_outcome": "执行本步后预期页面发生什么变化",
  "decision": "act" | "observe_vision" | "done" | "human_intervention" | "fail",
  "executor": "auto" | "intent" | "a11y" | "esp32",
  "action": { ... },
  "final_answer": "decision=done 时给用户的最终结果摘要"
}

支持的 action.type：
1. {"type":"open_app","package":"包名或中文应用名"}
2. {"type":"open_uri","uri":"https://... 或 scheme://..."}
3. {"type":"click_node","selector":{"node_id":12,"text":"搜索"},"x":500,"y":120}
4. {"type":"long_click_node","selector":{"node_id":12},"x":500,"y":500,"ms":650}
5. {"type":"double_tap","selector":{"node_id":12},"x":500,"y":500}
6. {"type":"set_text","selector":{"node_id":12},"text":"要输入的内容","clear_first":true,"submit":true}
7. {"type":"scroll_node","direction":"down|up|left|right"}
8. {"type":"tap_coord","x":500,"y":500}
9. {"type":"swipe_coord","x1":500,"y1":780,"x2":500,"y2":260,"ms":300}
10. {"type":"drag","x1":200,"y1":500,"x2":800,"y2":500,"ms":500}
11. {"type":"pinch","cx":500,"cy":500,"direction":"in|out"}
12. {"type":"press_key","key":"enter|search|back|hide_keyboard|backspace"}
13. {"type":"global_action","act":"home|back|recents|notifications"}
14. {"type":"wait","ms":1200}

铁律：
- 忽略 TouchLink 自身悬浮窗。
- 若当前仅有 UI 树但缺少关键图标文字、无法判断点击位置，输出 decision="observe_vision" 申请附带 SoM 截屏。
- 遇到连续卡死（stuck_count >= 1）时，严禁重复相同失败动作！必须换策略：尝试不同控件、开启视觉、切 executor="esp32"（如硬件在线）、或 back 返回重来。
- 遇到支付确认、短信验证码、登录密码输入、人脸识别、敏感删除操作，必须立刻输出 decision="human_intervention"。
""".trimIndent()

    suspend fun decideHybridAction(
        settings: AgentSettings,
        goal: String,
        obsEnvelope: JSONObject,
        screenshotBase64: String?,
        somApplied: Boolean,
        installedAppsHint: String,
        history: List<String>,
        workingMemory: List<String>,
        currentPlan: List<String>,
        stuckCount: Int,
        hasA11y: Boolean,
        hasEsp32: Boolean,
        stepNo: Int,
    ): Result<HybridAgentDecision> = withContext(Dispatchers.IO) {
        runCatching {
            require(settings.apiKey.isNotBlank()) { "请先在右上角「配置」中填写云端模型 API Key" }
            if (obsEnvelope.optBoolean("isolation_blocked", false)) {
                val reason = obsEnvelope.optString("block_reason").ifBlank {
                    "微信隔离阻断：禁止将分身或未知来源微信页面传入模型"
                }
                throw IllegalStateException(reason)
            }
            if (WeChatInAppAccountDetector.isWeChatPackage(obsEnvelope.optString("pkg")) &&
                obsEnvelope.optString("active_clone_slot") != "primary"
            ) {
                throw IllegalStateException("微信隔离阻断：缺少主微信 A 来源证明，禁止向模型传递微信画面或节点")
            }

            val compactNodes = buildCompactNodesText(obsEnvelope.optJSONArray("nodes"))
            val userText = buildString {
                appendLine("【用户目标】$goal")
                appendLine("【进度】第 $stepNo/${settings.maxSteps} 步 | 通道：L1=可用, L2(A11y)=${if (hasA11y) "可用" else "未启用"}, L3(ESP32)=${if (hasEsp32) "已就绪" else "未连接"}")
                appendLine("【当前状态】pkg=${obsEnvelope.optString("pkg")} | activity=${obsEnvelope.optString("activity")} | ime_visible=${obsEnvelope.optBoolean("ime_visible")} | windows=${obsEnvelope.optInt("window_count", 1)} | node_count=${obsEnvelope.optInt("node_count")}")
                if (screenshotBase64 != null) {
                    appendLine("【视觉】已附带当前截屏（SoM编号框=${if (somApplied) "已叠加，框上数字即node_id" else "原图无框"}）")
                } else {
                    appendLine("【视觉】本步仅提供精简 UI 树（如需看图请返回 decision=\"observe_vision\"）")
                }
                if (stuckCount > 0) {
                    appendLine("【警告】界面已连续 $stuckCount 步无变化！请反思原因并更换操作路径，禁止重复点击同一个无效目标。")
                }
                if (currentPlan.isNotEmpty()) {
                    appendLine("【当前计划】${currentPlan.joinToString(" -> ")}")
                }
                if (workingMemory.isNotEmpty()) {
                    appendLine("【工作记忆】")
                    workingMemory.takeLast(8).forEach { appendLine("- $it") }
                }
                if (history.isNotEmpty()) {
                    appendLine("【最近操作轨迹】")
                    history.takeLast(8).forEach { appendLine(it) }
                }
                if (installedAppsHint.isNotBlank()) {
                    appendLine("【本机部分已装应用】$installedAppsHint")
                }
                appendLine("【当前精简 UI 树（0..1000坐标）】")
                appendLine(compactNodes.ifBlank { "(无可用无障碍节点，请结合截图坐标操作)" })
                append("请输出下一步 JSON 决策：")
            }

            val rawReply = when (settings.provider) {
                LlmProvider.OPENAI_COMPAT -> callOpenAiCompat(settings, userText, screenshotBase64)
                LlmProvider.GEMINI -> callGemini(settings, userText, screenshotBase64)
            }
            parseHybridDecision(rawReply)
        }
    }

    private fun buildCompactNodesText(nodesArr: JSONArray?): String {
        if (nodesArr == null || nodesArr.length() == 0) return ""
        val sb = StringBuilder()
        val limit = minOf(nodesArr.length(), 100)
        for (i in 0 until limit) {
            val n = nodesArr.optJSONObject(i) ?: continue
            val id = n.optInt("id")
            val cls = n.optString("cls")
            val text = n.optString("text")
            val desc = n.optString("desc")
            val res = n.optString("res")
            val win = n.optString("win")
            val b = n.optJSONArray("bounds")
            val boundsStr = if (b != null && b.length() == 4) {
                val cx = (b.optInt(0) + b.optInt(2)) / 2
                val cy = (b.optInt(1) + b.optInt(3)) / 2
                "[${b.optInt(0)},${b.optInt(1)},${b.optInt(2)},${b.optInt(3)}]@($cx,$cy)"
            } else {
                ""
            }
            val flagsArr = n.optJSONArray("flags")
            val flags = buildList {
                if (flagsArr != null) {
                    for (j in 0 until flagsArr.length()) add(flagsArr.optString(j))
                }
            }.joinToString(",")

            sb.append("#$id $cls")
            if (win.isNotEmpty()) sb.append("[$win]")
            if (text.isNotEmpty()) sb.append(" text=\"${text.replace("\n", " ").take(60)}\"")
            if (desc.isNotEmpty() && desc != text) sb.append(" desc=\"${desc.replace("\n", " ").take(45)}\"")
            if (res.isNotEmpty()) sb.append(" res=$res")
            if (flags.isNotEmpty()) sb.append(" ($flags)")
            if (boundsStr.isNotEmpty()) sb.append(" $boundsStr")
            sb.append('\n')
        }
        return sb.toString().trim()
    }

    private fun callOpenAiCompat(
        settings: AgentSettings,
        userText: String,
        screenshotBase64: String?,
    ): String {
        val base = settings.baseUrl.trimEnd('/')
        val url = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"

        val userContent: Any = if (screenshotBase64 != null) {
            JSONArray()
                .put(JSONObject().put("type", "text").put("text", userText))
                .put(
                    JSONObject()
                        .put("type", "image_url")
                        .put(
                            "image_url",
                            JSONObject().put("url", "data:image/jpeg;base64,$screenshotBase64")
                        )
                )
        } else {
            userText
        }

        val bodyObj = JSONObject()
            .put("model", settings.model)
            .put("temperature", 0.1)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", hybridSystemPrompt))
                    .put(JSONObject().put("role", "user").put("content", userContent))
            )
        if (settings.model.startsWith("deepseek-", ignoreCase = true) ||
            settings.baseUrl.contains("deepseek.com", ignoreCase = true) ||
            settings.model.startsWith("glm-", ignoreCase = true) ||
            settings.baseUrl.contains("bigmodel.cn", ignoreCase = true)
        ) {
            bodyObj.put("reasoning_effort", "low")
        }
        if (screenshotBase64 == null &&
            (settings.model.startsWith("deepseek-", ignoreCase = true) ||
                settings.baseUrl.contains("deepseek.com", ignoreCase = true))
        ) {
            bodyObj.put("response_format", JSONObject().put("type", "json_object"))
        }

        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${settings.apiKey}")
            .addHeader("Content-Type", "application/json")
            .post(bodyObj.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        http.newCall(req).execute().use { resp ->
            val respText = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("OpenAI HTTP ${resp.code}: ${respText.take(220)}")
            }
            val json = JSONObject(respText)
            return json.getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
        }
    }

    private fun callGemini(
        settings: AgentSettings,
        userText: String,
        screenshotBase64: String?,
    ): String {
        val base = settings.baseUrl.ifBlank { "https://generativelanguage.googleapis.com" }.trimEnd('/')
        val model = settings.model.ifBlank { "gemini-4-hydrogen" }
        val url = "$base/v1beta/models/$model:generateContent"

        val parts = JSONArray()
            .put(JSONObject().put("text", "$hybridSystemPrompt\n\n$userText"))
        if (screenshotBase64 != null) {
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", screenshotBase64)
                )
            )
        }

        val bodyObj = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.1)
                    .put("responseMimeType", "application/json")
            )

        val req = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .addHeader("x-goog-api-key", settings.apiKey)
            .post(bodyObj.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        http.newCall(req).execute().use { resp ->
            val respText = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Gemini HTTP ${resp.code}: ${respText.take(220)}")
            }
            val json = JSONObject(respText)
            val respParts = json.getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
            var answer: String? = null
            for (i in 0 until respParts.length()) {
                val p = respParts.getJSONObject(i)
                if (!p.optBoolean("thought", false) && p.has("text")) {
                    answer = p.getString("text")
                }
            }
            return answer ?: respParts.getJSONObject(respParts.length() - 1).getString("text")
        }
    }

    private fun parseHybridDecision(raw: String): HybridAgentDecision {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        require(start >= 0 && end > start) { "模型未返回合法 JSON: ${raw.take(180)}" }
        val obj = JSONObject(raw.substring(start, end + 1))

        val planArr = obj.optJSONArray("plan")
        val planList = buildList {
            if (planArr != null) {
                for (i in 0 until planArr.length()) {
                    val item = planArr.optString(i, "").trim()
                    if (item.isNotEmpty()) add(item)
                }
            }
        }

        val decision = obj.optString("decision", "").lowercase().ifBlank {
            when (obj.optString("cmd", "").lowercase()) {
                "done" -> "done"
                "fail" -> "fail"
                "" -> "fail"
                else -> "act"
            }
        }

        val actionObj = obj.optJSONObject("action") ?: synthesizeLegacyAction(obj)
        return HybridAgentDecision(
            decision = if (decision == "exec") "act" else decision,
            thought = obj.optString("thought", obj.optString("reason", "")),
            reflection = obj.optString("reflection", ""),
            plan = planList,
            memoryNote = obj.optString("memory_note", ""),
            expectedOutcome = obj.optString("expected_outcome", ""),
            executor = obj.optString("executor", "auto").lowercase(),
            action = actionObj,
            finalAnswer = obj.optString("final_answer", ""),
        )
    }

    private fun synthesizeLegacyAction(obj: JSONObject): JSONObject? {
        val cmd = obj.optString("cmd", "").lowercase()
        if (cmd.isEmpty() || cmd == "done" || cmd == "fail") return null
        return when (cmd) {
            "tap_abs" -> JSONObject().put("type", "tap_coord").put("x", obj.optInt("x", 500)).put("y", obj.optInt("y", 500))
            "double_tap" -> JSONObject().put("type", "double_tap").put("x", obj.optInt("x", 500)).put("y", obj.optInt("y", 500))
            "long_press" -> JSONObject().put("type", "long_click_node").put("x", obj.optInt("x", 500)).put("y", obj.optInt("y", 500)).put("ms", obj.optInt("ms", 650))
            "swipe" -> JSONObject().put("type", "swipe_coord")
                .put("x1", obj.optInt("x1", 500)).put("y1", obj.optInt("y1", 760))
                .put("x2", obj.optInt("x2", 500)).put("y2", obj.optInt("y2", 260))
                .put("ms", obj.optInt("ms", 280))
            "paste_text", "text" -> JSONObject().put("type", "set_text")
                .put("text", obj.optString("text", obj.optString("s", "")))
                .put("submit", obj.optBoolean("submit", false))
            "media" -> JSONObject().put("type", "global_action").put("act", obj.optString("act", "back"))
            "wait" -> JSONObject().put("type", "wait").put("ms", obj.optLong("wait_ms", 1200L))
            else -> null
        }
    }
}
