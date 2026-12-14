package com.touchlink.android.exec

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import com.touchlink.android.agent.AgentRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class IntentExecutor(private val context: Context) {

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
        val pkg = action.optString("package", "").trim()
        val activity = action.optString("activity", "").trim()
        if (pkg.isEmpty()) {
            return ExecResult(false, "intent", detail = "missing package", latencyMs = System.currentTimeMillis() - t0)
        }
        return runCatching {
            val intent = if (activity.isNotEmpty()) {
                Intent(Intent.ACTION_MAIN).apply {
                    component = ComponentName(pkg, activity)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                }
            } else {
                val pm = context.packageManager
                val resolvedPkg = if (pkg.contains('.')) pkg else findPackageByLabel(pkg) ?: pkg
                pm.getLaunchIntentForPackage(resolvedPkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                } ?: error("App not installed or no launch intent: $resolvedPkg")
            }
            context.startActivity(intent)
            AgentRuntime.log("L1", "open_app($pkg)")
            ExecResult(
                ok = true,
                executorActual = "intent",
                detail = "launched $pkg",
                latencyMs = System.currentTimeMillis() - t0,
            )
        }.getOrElse { err ->
            AgentRuntime.log("L1", "open_app($pkg) 失败: ${err.message}")
            ExecResult(
                ok = false,
                executorActual = "intent",
                detail = err.message ?: "open_app failed",
                latencyMs = System.currentTimeMillis() - t0,
            )
        }
    }

    private fun findPackageByLabel(label: String): String? {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = runCatching { pm.queryIntentActivities(mainIntent, 0) }.getOrNull().orEmpty()
        for (ri in apps) {
            val appLabel = ri.loadLabel(pm)?.toString().orEmpty()
            if (appLabel.equals(label, ignoreCase = true) || appLabel.contains(label, ignoreCase = true)) {
                return ri.activityInfo.packageName
            }
        }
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
        val pm = context.packageManager
        val installed = JSONArray()
        if (filterArr != null && filterArr.length() > 0) {
            for (i in 0 until filterArr.length()) {
                val p = filterArr.optString(i, "").trim()
                if (p.isNotEmpty() && runCatching { pm.getLaunchIntentForPackage(p) != null }.getOrDefault(false)) {
                    installed.put(p)
                }
            }
        }
        return ExecResult(
            ok = true,
            executorActual = "intent",
            detail = "found ${installed.length()} packages",
            latencyMs = System.currentTimeMillis() - t0,
            data = JSONObject().put("installed", installed),
        )
    }

    fun isPackageInstalled(pkg: String): Boolean {
        return runCatching { context.packageManager.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
    }
}
