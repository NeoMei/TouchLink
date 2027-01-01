package com.touchlink.android.net

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.touchlink.android.BuildConfig
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.wechat.LoginVerification
import com.touchlink.android.wechat.ListenerReady
import com.touchlink.android.wechat.WeChatNotificationListenerService
import com.touchlink.android.wechat.WeChatOcrChatNavigator
import com.touchlink.android.wechat.WECHAT_PACKAGE
import com.touchlink.android.wechat.WeChatIsolationController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Local, explicit consent. Only this connection may show, read or remove its own prompt. */
internal class LoginVerificationController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val dispatcher: RpcDispatcher,
    private val settings: () -> AgentSettings,
    private val connected: (String) -> Boolean,
    private val send: (String, JSONObject) -> Boolean,
) {
    private class Pending(val connection: String, val check: LoginVerification) {
        val service = AgentAccessibilityService.instance
        val loginEpoch = service?.loginChangeEpoch
        val stopSeq = WeChatIsolationController.currentManualStopSeq()
        var panel: LinearLayout? = null
        var manager: WindowManager? = null
        var timer: Job? = null
        var confirming = false
        val reads = Mutex()
    }

    // Only touched on Dispatchers.Main. Keep cancelled IDs until their original deadlines.
    private var active: Pending? = null
    private val seen = mutableMapOf<String, Long>()

    private fun primaryProfile(): Boolean = runCatching {
        val users = context.getSystemService(UserManager::class.java)
        users.isSystemUser && users.userProfiles.singleOrNull() == Process.myUserHandle() &&
            context.packageManager.getLaunchIntentForPackage(WECHAT_PACKAGE)?.component?.packageName == WECHAT_PACKAGE
    }.getOrDefault(false)

    fun capabilities(): List<String> =
        if (BuildConfig.LOGIN_VERIFICATION && primaryProfile() && AgentAccessibilityService.connected.value) {
            buildList {
                add(LoginVerification.CAPABILITY)
                if (BuildConfig.OWNER_CONFIRMATION) add(LoginVerification.OWNER_CAPABILITY)
                if (BuildConfig.LISTENER_READY) add(ListenerReady.CAPABILITY)
            }
        } else emptyList()

    // This RPC only samples the existing listener and current foreground window.
    // It never shows the B06 prompt, launches WeChat or selects a conversation.
    fun ready(connection: String, device: String, rpcId: String, params: JSONObject) {
        if (!BuildConfig.LISTENER_READY) return
        scope.launch(Dispatchers.Main.immediate) {
            if (!connected(connection)) return@launch
            val result = runCatching { confirmListener(connection, device, params) }.getOrNull()
            if (connected(connection)) {
                send(connection, JSONObject().put("jsonrpc", "2.0").put("id", rpcId)
                    .put("result", result ?: JSONObject()))
            }
        }
    }

    private val listenerRead = Mutex()

    private suspend fun confirmListener(connection: String, device: String, params: JSONObject): JSONObject? {
        val check = ListenerReady.parse(params, device) ?: return null
        val service = AgentAccessibilityService.instance ?: return null
        val epoch = service.loginChangeEpoch
        val stopSeq = WeChatIsolationController.currentManualStopSeq()
        val token = settings().deviceToken
        val profile = WeChatIsolationController.getActiveManagedProfile()
        val prompt = active
        if (prompt != null && (prompt.connection != connection || prompt.check.seq != 3 ||
                !prompt.check.matchesListener(params) || !prompt.check.matchesAccount(profile.wechatId))) return null

        fun eligible(): Boolean {
            val cfg = settings()
            val current = WeChatIsolationController.getActiveManagedProfile()
            return connected(connection) && active === prompt && (prompt == null || blocker(prompt) == null) &&
                cfg.deviceId.trim() == device && token.isNotBlank() && cfg.deviceToken == token &&
                service === AgentAccessibilityService.instance && service.loginChangeEpoch == epoch &&
                AgentAccessibilityService.connected.value && service.isDeviceInteractiveAndUnlocked() &&
                AgentRuntime.remoteActive.value && !AgentRuntime.devicePaused.value &&
                !WeChatIsolationController.isManuallyStoppedSince(stopSeq) &&
                !WeChatIsolationController.isPrepareFlowActive() && primaryProfile() &&
                WeChatNotificationListenerService.connected.value &&
                WeChatIsolationController.isNotificationListenerEnabled(context) &&
                WeChatOcrChatNavigator.canUseSilentWindowOcr(service) &&
                profile.wechatId == current.wechatId && profile.reconcileEpoch == current.reconcileEpoch &&
                check.eligible(current, SystemClock.elapsedRealtime(), AgentRuntime.lastDutyTickElapsedMs,
                    AgentRuntime.lastWeChatScanElapsedMs)
        }

        // Share the confirmed prompt's read lock, or fence normal RPCs while
        // sampling. Failure to reserve immediately means this attempt is busy.
        val reads = prompt?.reads ?: listenerRead
        if (!reads.tryLock()) return null
        try {
            if (prompt == null && !dispatcher.reserveLoginPrompt(check)) return null
            if (!eligible()) return null
            val first = withContext(Dispatchers.Default) { service.readLoginWindow() } ?: return null
            if (!eligible()) return null
            delay(200)
            if (!eligible()) return null
            val last = withContext(Dispatchers.Default) { service.readLoginWindow() } ?: return null
            return check.confirm(profile, first, last)?.takeIf { eligible() }
        } finally {
            if (prompt == null) dispatcher.releaseLoginPrompt(check)
            reads.unlock()
        }
    }

    fun disconnected(connection: String?) {
        if (!BuildConfig.LOGIN_VERIFICATION) return
        scope.launch(Dispatchers.Main.immediate) {
            active?.takeIf { it.connection == connection }?.let { close(it) }
        }
    }

    fun receive(connection: String, device: String, rpcId: String?, params: JSONObject) {
        if (!BuildConfig.LOGIN_VERIFICATION) return
        scope.launch(Dispatchers.Main.immediate) {
            if (!connected(connection)) return@launch
            val current = active?.takeIf { it.connection == connection && it.check.matches(params) }
            when (params.optString("kind")) {
                "cancel" -> current?.let { close(it) }
                "recheck" -> if (rpcId != null) {
                    val result = JSONObject()
                    if (current != null && current.check.seq == 3) {
                        val reading = read(current, params.optString("challenge"))
                        if (active === current && reading.digest != null && blocker(current) == null) {
                            result.put("verificationId", current.check.id).put("observedDigest", reading.digest)
                        } else if (active === current) {
                            close(current)
                        }
                    }
                    send(connection, JSONObject().put("jsonrpc", "2.0").put("id", rpcId).put("result", result))
                }
                "verify", "verifyOwner" -> {
                    val now = SystemClock.elapsedRealtime()
                    val check = LoginVerification.parse(params, device, System.currentTimeMillis(), now, BuildConfig.OWNER_CONFIRMATION) ?: return@launch
                    seen.entries.removeAll { it.value <= now }
                    if (seen.putIfAbsent(check.id, now + 120_000) != null) return@launch
                    val p = Pending(connection, check)
                    val problem = blocker(p)
                    if (problem != null || active != null || !dispatcher.reserveLoginPrompt(p)) {
                        send(connection, check.event("rejected", problem ?: "BUSY"))
                        return@launch
                    }
                    active = p
                    runCatching { show(p) }.onFailure { reject(p, "UNAVAILABLE") }
                }
            }
        }
    }

    private fun blocker(p: Pending): String? {
        val svc = AgentAccessibilityService.instance
        val config = runCatching { settings() }.getOrNull()
        return when {
            !connected(p.connection) || config == null || config.deviceId.trim() != p.check.deviceId ||
                config.deviceToken.isBlank() || svc == null -> "UNAVAILABLE"
            p.check.expired(System.currentTimeMillis(), SystemClock.elapsedRealtime()) -> "TIMEOUT"
            svc !== p.service || svc.loginChangeEpoch != p.loginEpoch -> "IDENTITY_CHANGED"
            WeChatIsolationController.isManuallyStoppedSince(p.stopSeq) -> "UNAVAILABLE"
            !svc.isDeviceInteractiveAndUnlocked() -> "LOCKED"
            AgentRuntime.devicePaused.value || WeChatIsolationController.isPrepareFlowActive() -> "BUSY"
            !primaryProfile() -> "INSTANCE_UNCERTAIN"
            WeChatIsolationController.hasActiveManagedProfile(p.check.deviceId) &&
                !p.check.matchesAccount(WeChatIsolationController.effectiveBoundWechatId(config)) -> "IDENTITY_CHANGED"
            else -> null
        }
    }

    private suspend fun read(p: Pending, nonce: String): LoginVerification.Reading = p.reads.withLock {
        if (active !== p) return LoginVerification.Reading(error = "UNAVAILABLE")
        blocker(p)?.let { return LoginVerification.Reading(error = it) }
        withContext(Dispatchers.Default) {
            runCatching { p.check.read(AgentAccessibilityService.instance?.readLoginWindow(), nonce) }
                .getOrElse { LoginVerification.Reading(error = "UNREADABLE") }
        }
    }

    private fun close(p: Pending) {
        if (active !== p) return
        active = null
        p.timer?.cancel()
        runCatching { p.panel?.let { p.manager?.removeViewImmediate(it) } }
        dispatcher.releaseLoginPrompt(p)
    }

    private fun reject(p: Pending, reason: String) {
        if (active !== p) return
        val event = if (p.check.seq == 3) "invalidated" else "rejected"
        send(p.connection, p.check.event(event, reason))
        close(p)
    }

    private fun show(p: Pending) {
        val service = requireNotNull(AgentAccessibilityService.instance)
        val wm = service.getSystemService(WindowManager::class.java)
        val density = service.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val panel = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(19, 38, 46))
                cornerRadius = dp(16).toFloat()
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            filterTouchesWhenObscured = true
        }
        fun label(value: String, size: Float) = TextView(service).apply {
            text = value
            textSize = size
            setTextColor(Color.WHITE)
            panel.addView(this)
        }
        val owner = p.check.ownerContext
        val heading = if (owner != null) "授权本人回复 · ${p.check.maskedIdentity}" else "SuperBots 核验主微信 · ${p.check.maskedIdentity}"
        val title = label(heading, 17f)
        val instructions = if (owner != null)
            "请核对电脑上的确认码 ${owner.take(8)}，打开主微信「我」页。仅在你本人发起时，允许同一登录人在 SuperBots 用此微信号直接回复客户。本次不会发送消息。"
        else "请打开主微信「我」页，核对微信号后再确认。仅核验身份，不会发消息或开启接待。"
        val hint = label(instructions, 14f)
        val controls = LinearLayout(service).also { panel.addView(it) }
        fun button(value: String, click: (Button) -> Unit) = Button(service).apply {
            text = value
            textSize = 14f
            filterTouchesWhenObscured = true
            setOnTouchListener { _, event ->
                event.flags and MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED != 0
            }
            setOnClickListener { if (active === p) click(this) }
            controls.addView(this, LinearLayout.LayoutParams(0, dp(52), 1f))
        }
        val open = button("打开微信") { button ->
            if (p.confirming) return@button
            blocker(p)?.let { reject(p, it); return@button }
            button.isEnabled = false
            runCatching {
                val intent = requireNotNull(context.packageManager.getLaunchIntentForPackage(WECHAT_PACKAGE))
                require(intent.component?.packageName == WECHAT_PACKAGE)
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            hint.text = if (owner != null) instructions else "请手动进入主微信「我」页。若未打开，请从桌面进入主微信。"
        }
        val deny = button("拒绝") { reject(p, "USER_REJECTED") }
        button(if (owner != null) "授权本人回复" else "确认核验") { confirm ->
            if (p.confirming) return@button
            p.confirming = true
            confirm.isEnabled = false
            scope.launch(Dispatchers.Main.immediate) {
                val first = read(p, p.check.challenge)
                if (active !== p) return@launch
                if (first.digest == null) {
                    reject(p, first.error ?: "UNREADABLE")
                    return@launch
                }
                if (!send(p.connection, p.check.event("returning"))) {
                    close(p)
                    return@launch
                }
                hint.text = "正在复核当前微信号，请停留在「我」页。"
                delay(250)
                val last = read(p, p.check.challenge)
                if (active !== p) return@launch
                val failure = blocker(p) ?: last.error
                if (failure != null || first.digest != last.digest) {
                    reject(p, failure ?: "IDENTITY_CHANGED")
                    return@launch
                }
                if (!send(p.connection, p.check.event("confirmed", digest = last.digest))) {
                    close(p)
                    return@launch
                }
                hint.text = if (owner != null) "请停留在「我」页，在电脑完成本人授权。已生效的授权须在电脑撤销。"
                else "已回传，请留在「我」页并在电脑完成绑定。离开页面将使本次核验失效。"
                open.visibility = View.GONE
                confirm.visibility = View.GONE
                deny.text = if (owner != null) "结束本次确认" else "结束核验（不改变已有绑定）"
                // The proof still requires this Me tab. Only close() may resume RPCs and patrol.
            }
        }
        p.panel = panel
        p.manager = wm
        wm.addView(panel, WindowManager.LayoutParams(
            minOf(dp(368), service.getScreenSize().first - dp(24)),
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(78)
        })
        if (!send(p.connection, p.check.event("acknowledged"))) {
            close(p)
            return
        }
        p.timer = scope.launch(Dispatchers.Main.immediate) {
            try {
                while (active === p) {
                    val seconds = p.check.remainingSeconds(SystemClock.elapsedRealtime())
                    title.text = "$heading  ${seconds}s"
                    delay(1000)
                    blocker(p)?.let { reject(p, it); return@launch }
                    if (p.check.seq == 3) {
                        val evidence = read(p, p.check.challenge)
                        evidence.error?.let { reject(p, it); return@launch }
                    }
                }
            } finally {
                close(p)
            }
        }
    }
}
