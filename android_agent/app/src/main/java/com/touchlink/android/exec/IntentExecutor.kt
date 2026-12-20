package com.touchlink.android.exec

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.net.Uri
import android.os.PowerManager
import android.os.Process
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.wechat.WECHAT_PACKAGE
import com.touchlink.android.wechat.WeChatInAppAccountDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class InstalledAppInfo(
    val packageName: String,
    val label: String,
)

class IntentExecutor(private val context: Context) {

    @Volatile
    private var cachedLaunchableApps: List<InstalledAppInfo>? = null

    @Volatile
    private var cachedAtMs: Long = 0L

    fun canHandle(type: String): Boolean = type in setOf(
        "open_app",
        "open_uri",
        "clipboard_set",
        "clipboard_get",
        "wake_screen",
        "list_packages",
    )

    suspend fun execute(action: JSONObject): ExecResult {
        val t0 = System.currentTimeMillis()
        val type = action.optString("type", "").lowercase()
        return when (type) {
            "open_app" -> openApp(action, t0)
            "open_uri" -> openUri(action, t0)
            "clipboard_set" -> setClipboard(action.optString("text", ""), t0)
            "clipboard_get" -> getClipboard(t0)
            "wake_screen" -> wakeScreen(t0)
            "list_packages" -> listInstalledPackages(action, t0)
            else -> ExecResult(
                ok = false,
                executorActual = "intent",
                detail = "Unsupported intent action: $type",
                latencyMs = System.currentTimeMillis() - t0,
            )
        }
    }

    private fun openApp(action: JSONObject, t0: Long): ExecResult {
        val rawPkg = action.optString("package", action.optString("app_name", action.optString("app", ""))).trim()
        val cloneSlot = action.optString("clone_slot", "").trim().lowercase()
        val activity = action.optString("activity", "").trim()
        if (rawPkg.isEmpty()) {
            return ExecResult(false, "intent", detail = "missing package", latencyMs = System.currentTimeMillis() - t0)
        }
        if (cloneSlot == "clone") {
            return ExecResult(
                ok = false,
                executorActual = "intent",
                errorCode = "CLONE_CONTROL_FORBIDDEN",
                detail = "分身 B 仅由经理操作，禁止 TouchLink 启动或操控经理分身",
                latencyMs = System.currentTimeMillis() - t0,
            )
        }
        return runCatching {
            val pm = context.packageManager
            val resolvedPkg = if (rawPkg.contains('.') && isPackageInstalled(rawPkg)) {
                rawPkg
            } else {
                findPackageByLabel(rawPkg) ?: rawPkg
            }
            if (WeChatInAppAccountDetector.isWeChatPackage(resolvedPkg) && activity.isEmpty()) {
                val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
                val myUser = Process.myUserHandle()
                val primaryAct = launcherApps?.getActivityList(resolvedPkg, myUser)?.firstOrNull()
                if (launcherApps != null && primaryAct != null) {
                    launcherApps.startMainActivity(primaryAct.componentName, myUser, null, null)
                    AgentRuntime.log("L1", "open_app($resolvedPkg, user=primary)")
                    return ExecResult(
                        ok = true,
                        executorActual = "intent",
                        detail = "launched $resolvedPkg in primary user handle",
                        latencyMs = System.currentTimeMillis() - t0,
                        data = JSONObject().put("package", resolvedPkg).put("clone_slot", "primary"),
                    )
                }
            }
            val intent = if (activity.isNotEmpty()) {
                Intent(Intent.ACTION_MAIN).apply {
                    component = ComponentName(resolvedPkg, activity)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                }
            } else {
                pm.getLaunchIntentForPackage(resolvedPkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                } ?: error("App not installed or no launch intent: $resolvedPkg")
            }
            context.startActivity(intent)
            AgentRuntime.log("L1", "open_app($resolvedPkg)")
            ExecResult(
                ok = true,
                executorActual = "intent",
                detail = "launched $resolvedPkg",
                latencyMs = System.currentTimeMillis() - t0,
                data = JSONObject().put("package", resolvedPkg),
            )
        }.getOrElse { err ->
            AgentRuntime.log("L1", "open_app($rawPkg) 失败: ${err.message}")
            ExecResult(
                ok = false,
                executorActual = "intent",
                detail = err.message ?: "open_app failed",
                latencyMs = System.currentTimeMillis() - t0,
            )
        }
    }

    fun getLaunchableApps(forceRefresh: Boolean = false): List<InstalledAppInfo> {
        val now = System.currentTimeMillis()
        val existing = cachedLaunchableApps
        if (!forceRefresh && existing != null && (now - cachedAtMs) < 120_000L) {
            return existing
        }
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(mainIntent, 0) }.getOrNull().orEmpty()
        val seen = LinkedHashMap<String, InstalledAppInfo>()
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
            if (pkg.isEmpty() || pkg == context.packageName) continue
            if (!seen.containsKey(pkg)) {
                val label = runCatching { ri.loadLabel(pm)?.toString()?.trim().orEmpty() }.getOrDefault("")
                seen[pkg] = InstalledAppInfo(pkg, label.ifEmpty { pkg })
            }
        }
        val list = seen.values.sortedBy { it.label.lowercase() }
        cachedLaunchableApps = list
        cachedAtMs = now
        return list
    }

    private fun findPackageByLabel(query: String): String? {
        val q = query.trim()
        if (q.isEmpty()) return null
        val apps = getLaunchableApps()
        // Exact label match first, then case-insensitive contains, then package suffix match
        apps.firstOrNull { it.label.equals(q, ignoreCase = true) }?.let { return it.packageName }
        apps.firstOrNull { it.label.contains(q, ignoreCase = true) }?.let { return it.packageName }
        apps.firstOrNull { it.packageName.contains(q, ignoreCase = true) }?.let { return it.packageName }
        return null
    }

    private fun openUri(action: JSONObject, t0: Long): ExecResult {
        val uriStr = action.optString("uri", "").trim()
        val pkg = action.optString("package", "").trim()
        if (uriStr.isEmpty()) {
            return ExecResult(false, "intent", detail = "missing uri", latencyMs = System.currentTimeMillis() - t0)
        }
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (pkg.isNotEmpty()) setPackage(pkg)
            }
            context.startActivity(intent)
            AgentRuntime.log("L1", "open_uri($uriStr)")
            ExecResult(
                ok = true,
                executorActual = "intent",
                detail = "opened $uriStr",
                latencyMs = System.currentTimeMillis() - t0,
            )
        }.getOrElse { err ->
            ExecResult(
                ok = false,
                executorActual = "intent",
                detail = err.message ?: "open_uri failed",
                latencyMs = System.currentTimeMillis() - t0,
            )
        }
    }

    private suspend fun setClipboard(text: String, t0: Long): ExecResult = withContext(Dispatchers.Main) {
        runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("agent", text))
            ExecResult(true, "intent", detail = "clipboard set (${text.length} chars)", latencyMs = System.currentTimeMillis() - t0)
        }.getOrElse { err ->
            ExecResult(false, "intent", detail = err.message ?: "clipboard_set failed", latencyMs = System.currentTimeMillis() - t0)
        }
    }

    private suspend fun getClipboard(t0: Long): ExecResult = withContext(Dispatchers.Main) {
        runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            ExecResult(
                ok = true,
                executorActual = "intent",
                detail = "clipboard read",
                latencyMs = System.currentTimeMillis() - t0,
                data = JSONObject().put("text", text),
            )
        }.getOrElse { err ->
            ExecResult(false, "intent", detail = err.message ?: "clipboard_get failed", latencyMs = System.currentTimeMillis() - t0)
        }
    }

    @Suppress("DEPRECATION")
    private fun wakeScreen(t0: Long): ExecResult {
        return runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isInteractive) {
                val wl = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "touchlink:wake"
                )
                wl.acquire(4_000L)
                if (wl.isHeld) wl.release()
            }
            ExecResult(true, "intent", detail = "screen interactive=${pm.isInteractive}", latencyMs = System.currentTimeMillis() - t0)
        }.getOrElse { err ->
            ExecResult(false, "intent", detail = err.message ?: "wake_screen failed", latencyMs = System.currentTimeMillis() - t0)
        }
    }

    private fun listInstalledPackages(action: JSONObject, t0: Long): ExecResult {
        val filterArr = action.optJSONArray("packages")
        val query = action.optString("query", "").trim()
        val limit = action.optInt("limit", 150).coerceIn(10, 400)
        val installed = JSONArray()
        val appsArr = JSONArray()

        if (filterArr != null && filterArr.length() > 0) {
            val pm = context.packageManager
            for (i in 0 until filterArr.length()) {
                val p = filterArr.optString(i, "").trim()
                if (p.isNotEmpty() && runCatching { pm.getLaunchIntentForPackage(p) != null }.getOrDefault(false)) {
                    installed.put(p)
                }
            }
        } else {
            val all = getLaunchableApps(forceRefresh = action.optBoolean("refresh", false))
            val filtered = if (query.isNotEmpty()) {
                all.filter {
                    it.label.contains(query, ignoreCase = true) ||
                        it.packageName.contains(query, ignoreCase = true)
                }
            } else {
                all
            }
            for (app in filtered.take(limit)) {
                installed.put(app.packageName)
                appsArr.put(
                    JSONObject()
                        .put("package", app.packageName)
                        .put("label", app.label)
                )
            }
        }

        return ExecResult(
            ok = true,
            executorActual = "intent",
            detail = "found ${installed.length()} packages",
            latencyMs = System.currentTimeMillis() - t0,
            data = JSONObject()
                .put("installed", installed)
                .put("apps", appsArr),
        )
    }

    fun isPackageInstalled(pkg: String): Boolean {
        return runCatching { context.packageManager.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
    }
}
