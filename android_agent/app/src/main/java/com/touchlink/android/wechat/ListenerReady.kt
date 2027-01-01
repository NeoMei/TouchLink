package com.touchlink.android.wechat

import org.json.JSONObject

/** No navigation or cached login state. Only the current primary Me tab can prove the account. */
internal class ListenerReady private constructor(
    private val context: JSONObject,
    private val device: String,
    private val subscription: String,
) {
    private val challenge = context.getString("challenge")
    private fun matches(profile: WeChatManagedProfileState): Boolean =
        profile.active && profile.deviceId == device && profile.subscriptionId == subscription &&
            profile.cloneSlot == "primary" && profile.bindingVersion.toLong() == context.getLong("authRev") &&
            !profile.needsUnreadReconcile && WeChatInAppAccountDetector.isValidFullWechatId(profile.wechatId)

    /** Check on both sides of every accessibility read, including after the last one. */
    fun eligible(profile: WeChatManagedProfileState, now: Long, tick: Long, scan: Long): Boolean =
        matches(profile) && tick in 1L..now && now - tick <= 60_000 && scan in 1L..now && now - scan <= 120_000

    fun confirm(
        profile: WeChatManagedProfileState,
        first: WindowObservationInput?,
        last: WindowObservationInput?,
    ): JSONObject? {
        if (!matches(profile)) return null
        val reader = PrimaryAccountReader("listener") { it == profile.wechatId }
        val digest = reader.read(first, challenge).digest ?: return null
        if (reader.read(last, challenge).digest != digest) return null
        return JSONObject(context.toString()).put("observedDigest", digest).put("listening", true)
    }

    companion object {
        const val METHOD = "wechat.listenerReady"
        const val CAPABILITY = "wechat_listener_ready_v1"
        private val refs = listOf("streamId", "activationId", "deviceRef", "instanceRef")
        private val numbers = listOf("epoch", "authRev", "grantRev", "startSeq")
        private val keys = refs + numbers + "challenge"
        private val identifier = Regex("[A-Za-z0-9_-]{1,128}")

        fun parse(params: JSONObject, device: String): ListenerReady? = runCatching {
            require(params.keys().asSequence().toSet() == (keys + listOf("app", "slot", "deviceId", "subscriptionId")).toSet())
            require(params.opt("app") == "wechat" && params.opt("slot") == "primary")
            require(device.isNotBlank() && device == params.opt("deviceId"))
            val subscription = params.get("subscriptionId") as String
            require(identifier.matches(subscription))
            require(refs.all { identifier.matches(params.get(it) as String) })
            require(numbers.all {
                (params.get(it) is Int || params.get(it) is Long) &&
                    params.getLong(it) in (if (it == "startSeq") 0L else 1L)..9007199254740991L
            })
            require(Regex("[0-9a-f]{64}").matches(params.get("challenge") as String))
            ListenerReady(JSONObject().apply { keys.forEach { put(it, params.get(it)) } }, device, subscription)
        }.getOrNull()
    }
}
