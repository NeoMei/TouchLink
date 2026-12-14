package com.touchlink.android.llm

import com.touchlink.android.model.AgentAction
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.model.LlmProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class VisionLlmClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(28, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .build()

    private val systemPrompt = """
你是一个运行在 Android 手机上的视觉操控 Agent。你的操作命令会通过蓝牙发给 ESP32 硬件，由 ESP32 以物理触控屏/键盘的方式直接操作手机上的其他 App。

坐标规范：
- 屏幕左上角为 (0, 0)，右下角为 (1000, 1000)，均为 0~1000 的整数归一化坐标。

你必须**只输出一个合法的 JSON 对象**（不要输出多余解释或 markdown），包含 `thought`（简短中文推理）和 `cmd`：
1. 单击指定位置：{"thought":"点击搜索框","cmd":"tap_abs","x":500,"y":120}
2. 双击指定位置：{"thought":"双击点赞","cmd":"double_tap","x":500,"y":500}
3. 长按指定位置：{"thought":"长按菜单","cmd":"long_press","x":500,"y":500,"ms":650}
4. 滑动屏幕：{"thought":"向上滑动浏览","cmd":"swipe","x1":500,"y1":780,"x2":500,"y2":260,"ms":260}
5. 输入文本（支持中文和英文，submit=true 时自动按回车搜索）：{"thought":"输入搜索词并回车","cmd":"paste_text","text":"天气","submit":true}
6. 系统按键（home 或 back）：{"thought":"返回桌面找目标App","cmd":"media","act":"home"}
7. 等待界面加载：{"thought":"等待加载","cmd":"wait","wait_ms":1200}
8. 任务已完成：{"thought":"目标已达成","cmd":"done"}
9. 无法继续或需要人工介入（如密码/支付/验证码）：{"thought":"遇到登录验证，停止并交还用户","cmd":"fail"}

规则：
- 屏幕右侧边缘可能有一个半透明玻璃悬浮条（写着「TouchLink · 灵指」或「第 X 步」，右侧带绿色四格或红色停止圆图标），那是你自己的控制悬浮窗，请完全忽略不要点击它。
- 如果当前还在「TouchLink · 灵指」自身界面，先用 {"cmd":"media","act":"home"} 回到手机桌面，再点击目标 App。
- 每次只输出一个最稳妥的下一步原子动作。
- 遇到支付、短信验证码、敏感授权时必须立刻输出 cmd="fail"。
""".trimIndent()

    suspend fun decideNextAction(
        settings: AgentSettings,
        goal: String,
        screenshotBase64: String,
        history: List<String>,
    ): Result<AgentAction> = withContext(Dispatchers.IO) {
        runCatching {
            require(settings.apiKey.isNotBlank()) { "请先在右上角设置中填写 API Key" }
            val userText = buildString {
                appendLine("用户目标：$goal")
                if (history.isNotEmpty()) {
                    appendLine("已执行步骤：")
                    history.takeLast(6).forEachIndexed { idx, h -> appendLine("${idx + 1}. $h") }
                }
                append("请根据当前手机截图，输出下一步 JSON 动作：")
            }

            val rawReply = when (settings.provider) {
                LlmProvider.OPENAI_COMPAT -> callOpenAiCompat(settings, userText, screenshotBase64)
                LlmProvider.GEMINI -> callGemini(settings, userText, screenshotBase64)
            }
            parseAction(rawReply)
        }
    }

    private fun callOpenAiCompat(
        settings: AgentSettings,
        userText: String,
        screenshotBase64: String,
    ): String {
        val base = settings.baseUrl.trimEnd('/')
        val url = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"

        val userContent = JSONArray()
            .put(JSONObject().put("type", "text").put("text", userText))
            .put(
                JSONObject()
                    .put("type", "image_url")
                    .put(
                        "image_url",
                        JSONObject().put("url", "data:image/jpeg;base64,$screenshotBase64")
                    )
            )

        val bodyObj = JSONObject()
            .put("model", settings.model)
            .put("temperature", 0.1)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", systemPrompt))
                    .put(JSONObject().put("role", "user").put("content", userContent))
            )
        if (settings.model.startsWith("glm-", ignoreCase = true) ||
            settings.baseUrl.contains("bigmodel.cn", ignoreCase = true)
        ) {
            bodyObj.put("reasoning_effort", "low")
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
        screenshotBase64: String,
    ): String {
        val base = settings.baseUrl.ifBlank { "https://generativelanguage.googleapis.com" }.trimEnd('/')
        val model = settings.model.ifBlank { "gemini-4-hydrogen" }
        val url = "$base/v1beta/models/$model:generateContent"

        val parts = JSONArray()
            .put(JSONObject().put("text", "$systemPrompt\n\n$userText"))
            .put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", screenshotBase64)
                )
            )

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
            // Pick the non-thought answer part (Gemini 4 may include a leading thought part)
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

    private fun parseAction(raw: String): AgentAction {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        require(start >= 0 && end > start) { "模型未返回合法 JSON: ${raw.take(160)}" }
        val obj = JSONObject(raw.substring(start, end + 1))
        return AgentAction(
            thought = obj.optString("thought", ""),
            cmd = obj.optString("cmd", "fail"),
            x = obj.optInt("x", 500),
            y = obj.optInt("y", 500),
            x1 = obj.optInt("x1", 500),
            y1 = obj.optInt("y1", 750),
            x2 = obj.optInt("x2", 500),
            y2 = obj.optInt("y2", 250),
            ms = obj.optInt("ms", 260),
            text = obj.optString("text", obj.optString("s", "")),
            submit = obj.optBoolean("submit", false),
            act = obj.optString("act", ""),
            waitMs = obj.optLong("wait_ms", 1200L),
        )
    }
}
