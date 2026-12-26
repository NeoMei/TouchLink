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
import com.touchlink.android.wechat.WeChatInAppAccountDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class InstalledAppInfo(
    val packageName: String,
    val label: String,
)

internal interface IntentBridge {
    fun getLaunchableApps(forceRefresh: Boolean = false): List<InstalledAppInfo>
    fun isPackageInstalled(pkg: String): Boolean
    fun launchApp(resolvedPkg: String, activity: String, isWeChatPrimary: Boolean): Boolean
    fun openUri(uriStr: String, pkg: String)
    suspend fun setClipboard(text: String, beforeWriteCheck: () -> ExecResult?): ExecResult?
    suspend fun getClipboard(): String
    fun wakeScreen(): Boolean
}

private class DefaultIntentBridge(private val context: Context) : IntentBridge {
    @Volatile
    private var cachedLaunchableApps: List<InstalledAppInfo>? = null

    @Volatile
    private var cachedAtMs: Long = 0L

    override fun getLaunchableApps(forceRefresh: Boolean): List<InstalledAppInfo> {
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

    override fun isPackageInstalled(pkg: String): Boolean {
        return runCatching { context.packageManager.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
    }

    override fun launchApp(resolvedPkg: String, activity: String, isWeChatPrimary: Boolean): Boolean {
        if (isWeChatPrimary && activity.isEmpty()) {
            val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
            val myUser = Process.myUserHandle()
            val primaryAct = launcherApps?.getActivityList(resolvedPkg, myUser)?.firstOrNull()
            if (launcherApps != null && primaryAct != null) {
                launcherApps.startMainActivity(primaryAct.componentName, myUser, null, null)
                return true
            }
            if (com.touchlink.android.wechat.WeChatIsolationController.engine.getConfig().sameDeviceDualMode) {
                throw IllegalStateException("DUAL_WECHAT_LAUNCH_BLOCKED: primary WeChat user-handle launch unavailable in dual-WeChat mode")
            }
        }
        val pm = context.packageManager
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
        return false
    }

    override fun openUri(uriStr: String, pkg: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (pkg.isNotEmpty()) setPackage(pkg)
        }
        context.startActivity(intent)
    }

    override suspend fun setClipboard(text: String, beforeWriteCheck: () -> ExecResult?): ExecResult? =
        withContext(Dispatchers.Main) {
            beforeWriteCheck()?.let { return@withContext it }
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("agent", text))
            null
        }

    override suspend fun getClipboard(): String = withContext(Dispatchers.Main) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
    }

    @Suppress("DEPRECATION")
    override fun wakeScreen(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isInteractive) {
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "touchlink:wake"
            )
            wl.acquire(4_000L)
            if (wl.isHeld) wl.release()
        }
        return pm.isInteractive
    }
}

class IntentExecutor internal constructor(
    private val guard: ActionIsolationGuard,
    private val bridge: IntentBridge,
) {
    constructor(context: Context) : this(ActionIsolationGuard(), DefaultIntentBridge(context))

    fun canHandle(type: String): Boolean = type in setOf(
        "open_app",
        "open_uri",
        "clipboard_set",
        "clipboard_get",
        "wake_screen",
        "list_packages",
    )

    suspend fun execute(action: JSONObject): ExecResult = executeWithGuard(action, null)

    internal suspend fun executeWithGuard(
        action: JSONObject,
        guardCheck: (() -> ExecResult?)? = null,
    ): ExecResult {
        val t0 = System.currentTimeMillis()
        val verifyGuard: () -> ExecResult? = { guardCheck?.invoke() ?: guard.verify(action) }
        verifyGuard()?.let { return it }
        val type = action.optString("type", "").lowercase()
        return when (type) {
            "open_app" -> openApp(action, t0, verifyGuard)
            "open_uri" -> openUri(action, t0, verifyGuard)
            "clipboard_set" -> setClipboard(action.optString("text", ""), t0, verifyGuard)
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

    private fun openApp(action: JSONObject, t0: Long, verifyGuard: () -> ExecResult?): ExecResult {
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
            val resolvedPkg = if (rawPkg.contains('.') && bridge.isPackageInstalled(rawPkg)) {
                rawPkg
            } else {
                findPackageByLabel(rawPkg) ?: rawPkg
            }
            verifyGuard()?.let { return it }
            val isWeChatPrimary = WeChatInAppAccountDetector.isWeChatPackage(resolvedPkg)
            if (isWeChatPrimary && activity.isEmpty() && cloneSlot != "clone" && guard.isVerifiedPrimaryWeChatForeground()) {
                AgentRuntime.log("L1", "open_app($resolvedPkg, reused_verified_primary_foreground)")
                return ExecResult(
                    ok = true,
                    executorActual = "intent",
                    detail = "reused verified primary WeChat foreground window",
                    latencyMs = System.currentTimeMillis() - t0,
                    data = JSONObject().put("package", resolvedPkg).put("clone_slot", "primary").put("reused_foreground", true),
                )
            }
            val launchedPrimary = bridge.launchApp(
                resolvedPkg = resolvedPkg,
                activity = activity,
                isWeChatPrimary = isWeChatPrimary,
            )
            if (launchedPrimary) {
                AgentRuntime.log("L1", "open_app($resolvedPkg, user=primary)")
                ExecResult(
                    ok = true,
                    executorActual = "intent",
                    detail = "launched $resolvedPkg in primary user handle",
                    latencyMs = System.currentTimeMillis() - t0,
                    data = JSONObject().put("package", resolvedPkg).put("clone_slot", "primary"),
                )
            } else {
                AgentRuntime.log("L1", "open_app($resolvedPkg)")
                ExecResult(
                    ok = true,
                    executorActual = "intent",
                    detail = "launched $resolvedPkg",
                    latencyMs = System.currentTimeMillis() - t0,
                    data = JSONObject().put("package", resolvedPkg),
                )
            }
        }.getOrElse { err ->
            val msg = err.message ?: "open_app failed"
            val explicitCode = when {
                msg.startsWith("DUAL_WECHAT_LAUNCH_BLOCKED:") -> "DUAL_WECHAT_LAUNCH_BLOCKED"
                WeChatInAppAccountDetector.isWeChatPackage(rawPkg) -> "WECHAT_OPEN_APP_FAILED"
                else -> "OPEN_APP_FAILED"
            }
            AgentRuntime.log("L1", "open_app($rawPkg) 失败 [$explicitCode]: $msg")
            ExecResult(
                ok = false,
                executorActual = "intent",
                errorCode = explicitCode,
                detail = msg,
                latencyMs = System.currentTimeMillis() - t0,
            )
        }
    }

    fun getLaunchableApps(forceRefresh: Boolean = false): List<InstalledAppInfo> =
        bridge.getLaunchableApps(forceRefresh)

    private fun findPackageByLabel(query: String): String? {
        val q = query.trim()
        if (q.isEmpty()) return null
        val apps = getLaunchableApps()
        apps.firstOrNull { it.label.equals(q, ignoreCase = true) }?.let { return it.packageName }
        apps.firstOrNull { it.label.contains(q, ignoreCase = true) }?.let { return it.packageName }
        apps.firstOrNull { it.packageName.contains(q, ignoreCase = true) }?.let { return it.packageName }
        return null
    }

    private fun openUri(action: JSONObject, t0: Long, verifyGuard: () -> ExecResult?): ExecResult {
        val uriStr = action.optString("uri", "").trim()
        val pkg = action.optString("package", "").trim()
        if (uriStr.isEmpty()) {
            return ExecResult(false, "intent", detail = "missing uri", latencyMs = System.currentTimeMillis() - t0)
        }
        return runCatching {
            verifyGuard()?.let { return it }
            bridge.openUri(uriStr, pkg)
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

    private suspend fun setClipboard(text: String, t0: Long, verifyGuard: () -> ExecResult?): ExecResult {
        return runCatching {
            val blocked = bridge.setClipboard(text, verifyGuard)
            if (blocked != null) return blocked
            ExecResult(true, "intent", detail = "clipboard set (${text.length} chars)", latencyMs = System.currentTimeMillis() - t0)
        }.getOrElse { err ->
            ExecResult(false, "intent", detail = err.message ?: "clipboard_set failed", latencyMs = System.currentTimeMillis() - t0)
        }
    }

    private suspend fun getClipboard(t0: Long): ExecResult {
        return runCatching {
            val text = bridge.getClipboard()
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

    private fun wakeScreen(t0: Long): ExecResult {
        return runCatching {
            val interactive = bridge.wakeScreen()
            ExecResult(true, "intent", detail = "screen interactive=$interactive", latencyMs = System.currentTimeMillis() - t0)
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
            for (i in 0 until filterArr.length()) {
                val p = filterArr.optString(i, "").trim()
                if (p.isNotEmpty() && bridge.isPackageInstalled(p)) {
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

    fun isPackageInstalled(pkg: String): Boolean = bridge.isPackageInstalled(pkg)
}
