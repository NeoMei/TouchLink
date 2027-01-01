package com.touchlink.android.net

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import com.touchlink.android.a11y.AgentAccessibilityService
import com.touchlink.android.agent.AgentRuntime
import com.touchlink.android.wechat.WeChatIsolationController
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.security.MessageDigest
import java.util.ServiceLoader

/** Only compiled-in, single-provider platform integrations. No IPC, remote code or UI actions. */
internal fun <T> platformSource(type: Class<T>): T? = runCatching {
    ServiceLoader.load(type, type.classLoader).singleOrNull()
}.getOrNull()

internal fun digest(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

internal val digestPattern = Regex("[0-9a-f]{64}")

internal fun JSONObject.requiredString(key: String): String =
    (get(key) as String).also { require(it.isNotBlank()) }

internal fun JSONObject.sequence(key: String): Long {
    val value = get(key)
    require(value is Long || value is Int)
    return getLong(key).also { require(it in 0..9007199254740991L) }
}

internal abstract class PassiveReader(val method: String, val capability: String) {
    abstract fun available(): Boolean
    abstract fun read(params: JSONObject): JSONObject?

    suspend fun respond(
        context: Context, dispatcher: RpcDispatcher, id: String, deviceId: String,
        params: JSONObject, current: () -> Boolean,
    ): JSONObject {
        fun permitted() = current() && !AgentRuntime.devicePaused.value &&
            context.getSystemService(PowerManager::class.java).isInteractive &&
            !context.getSystemService(KeyguardManager::class.java).isDeviceLocked &&
            AgentAccessibilityService.connected.value && !WeChatIsolationController.isPrepareFlowActive()
        val reply = JSONObject().put("jsonrpc", "2.0").put("id", id)
        val result = runCatching {
            require(params.requiredString("deviceId") == deviceId && available() && permitted())
            require(params.requiredString("challenge").matches(digestPattern))
            val owner = Any()
            require(dispatcher.reserveLoginPrompt(owner))
            try {
                val first = requireNotNull(read(params))
                delay(120)
                require(permitted())
                val last = requireNotNull(read(params))
                require(first.toString() == last.toString() && permitted())
                last
            } finally {
                dispatcher.releaseLoginPrompt(owner)
            }
        }.getOrNull()
        return if (result != null) reply.put("result", result)
        else reply.put("error", JSONObject().put("code", -32009).put("message", "UNCONFIRMED"))
    }
}
