package com.touchlink.android.wechat

import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant

/** Wire context is immutable for the whole request. Never serialize the actual WeChat ID. */
internal class LoginVerification private constructor(
    private val identity: JSONObject,
    val deviceId: String,
    val maskedIdentity: String,
    val challenge: String,
    private val expectedDigest: String,
    private val expiresAt: Long,
    private val deadline: Long,
) {
    val id = identity.getString("verificationId")
    var seq = 0
        private set
    val ownerContext: String? = identity.opt("ownerContext") as? String
    private val reader = PrimaryAccountReader(ownerContext?.let { "owner-proof:$it" } ?: "proof", ::matchesAccount)

    fun remainingSeconds(elapsed: Long) = ((deadline - elapsed + 999) / 1000).coerceAtLeast(0)

    fun expired(wall: Long, elapsed: Long) = wall >= expiresAt || elapsed >= deadline

    fun matches(params: JSONObject): Boolean =
        params.optString("deviceId") == deviceId && params.optString("slot") == "primary" &&
            params.optString("app") == "wechat" && keys.all { identity.get(it) == params.opt(it) } &&
            params.opt("ownerContext") == ownerContext

    fun event(name: String, reason: String? = null, digest: String? = null): JSONObject {
        check(
            when (name) {
                "acknowledged" -> seq == 0
                "returning" -> seq == 1
                "confirmed" -> seq == 2 && digest != null && hex.matches(digest)
                "rejected" -> seq < 3
                "invalidated" -> seq == 3
                else -> false
            }
        )
        val params = JSONObject(identity.toString()).put("seq", ++seq).put("event", name)
        if (name == "confirmed" && ownerContext != null) params.put("ownerConsent", true)
        if (reason != null) params.put("reason", reason)
        if (digest != null) params.put("observedDigest", digest)
        return JSONObject().put("jsonrpc", "2.0").put("method", METHOD + "Event").put("params", params)
    }

    class Reading(val digest: String? = null, val error: String? = null)

    fun read(input: WindowObservationInput?, nonce: String) = reader.read(input, nonce)

    fun matchesListener(params: JSONObject): Boolean = listOf("deviceRef", "instanceRef", "authRev", "epoch")
        .all { identity.get(it) == params.opt(it) }

    fun matchesAccount(value: String) = sha256("match:$challenge:$value") == expectedDigest

    companion object {
        const val METHOD = "wechat.loginVerification"
        const val CAPABILITY = "wechat_login_verification_v1"
        const val OWNER_CAPABILITY = "wechat_owner_confirmation_v1"
        private val hex = Regex("[0-9a-f]{64}")
        private val refs = listOf("verificationId", "candidateId", "deviceRef", "instanceRef")
        private val versions = listOf("inventoryRev", "epoch", "authRev")
        private val keys = refs + versions
        internal fun sha256(value: String) = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        fun parse(params: JSONObject, deviceId: String, wall: Long, elapsed: Long, allowOwner: Boolean = false): LoginVerification? = runCatching {
            require(deviceId.isNotBlank() && params.getString("deviceId") == deviceId)
            val owner = params.getString("kind") == "verifyOwner"
            require(params.getString("app") == "wechat")
            if (owner) {
                require(allowOwner && Regex("own_[a-f0-9]{32}").matches(params.getString("verificationId")))
                require(hex.matches(params.getString("ownerContext")))
            } else {
                require(params.getString("kind") == "verify" && !params.has("ownerContext"))
                require(!params.getString("verificationId").startsWith("own_"))
            }
            require(params.getString("slot") == "primary")
            require(refs.all { Regex("[A-Za-z0-9_-]{1,128}").matches(params.getString(it)) })
            require(versions.all { (params.get(it) is Int || params.get(it) is Long) && params.getLong(it) > 0 })
            val expiry = Instant.parse(params.getString("expiresAt")).toEpochMilli()
            require(expiry - wall in 1..120_000L)
            val challenge = params.getString("challenge")
            val expected = params.getString("expectedDigest")
            val mask = params.getString("maskedIdentity")
            require(hex.matches(challenge) && hex.matches(expected))
            require(Regex("""[A-Za-z0-9]\*{3}[A-Za-z0-9_-]{2}""").matches(mask))
            LoginVerification(
                JSONObject().apply {
                    keys.forEach { put(it, params.get(it)) }
                    if (owner) put("ownerContext", params.getString("ownerContext"))
                },
                deviceId, mask, challenge, expected, expiry, elapsed + (expiry - wall),
            )
        }.getOrNull()
    }
}

/** Shared, read-only Me tab detector. Each challenge owns its own window continuity check. */
internal class PrimaryAccountReader(private val purpose: String, private val matchesAccount: (String) -> Boolean) {
    private var windowId: Int? = null
    private val hex = Regex("[0-9a-f]{64}")
    private val idLine = Regex("""(?:微信号|WeChat\s*ID)\s*[:：]\s*([A-Za-z0-9_-]{4,64})""", RegexOption.IGNORE_CASE)

    /** Require one explicit ID on the real Me tab. Never trust a nickname, cached ID or a chat bubble. */
    fun read(input: WindowObservationInput?, nonce: String): LoginVerification.Reading {
        val meta = input?.visibleWindows?.singleOrNull() ?: return LoginVerification.Reading(error = "INSTANCE_UNCERTAIN")
        if (!hex.matches(nonce) || input.pkg != WECHAT_PACKAGE || meta.pkg != WECHAT_PACKAGE ||
            meta.windowId <= 0 || meta.windowId != input.windowId || !meta.isFocused || meta.isDialog ||
            !meta.rootReadable || meta.osWindowUserMatchPrimary == false || input.osWindowUserMatchPrimary == false ||
            input.imeVisible || input.hasFocusedEditable || WeChatInAppAccountDetector.hasCloneTitleMarker(meta.windowTitle) ||
            WeChatInAppAccountDetector.isDualAppChooser(input.nodes)
        ) return LoginVerification.Reading(error = "INSTANCE_UNCERTAIN")
        if (windowId != null && windowId != meta.windowId) return LoginVerification.Reading(error = "IDENTITY_CHANGED")
        val observed = WeChatInAppAccountDetector.detectInAppAccount(input.pkg, input.activity, input.nodes, "")
        if (observed.status == InAppAccountStatus.SWITCH_UI_ACTIVE) return LoginVerification.Reading(error = "IDENTITY_CHANGED")
        val actual = observed.observedWechatId
        if (!observed.isMeTab || !WeChatInAppAccountDetector.isValidFullWechatId(actual)) {
            return LoginVerification.Reading(error = "UNREADABLE")
        }
        val inline = input.nodes.asSequence()
            .filter { "editable" !in it.flags && it.bounds[1] <= 460 }
            .flatMap { sequenceOf(it.text, it.desc) }
            .mapNotNull { idLine.matchEntire(it.trim())?.groupValues?.get(1) }.distinct().toList()
        if (inline != listOf(actual)) return LoginVerification.Reading(error = "UNREADABLE")
        if (!matchesAccount(actual)) return LoginVerification.Reading(error = "IDENTITY_CHANGED")
        windowId = meta.windowId
        return LoginVerification.Reading(digest = LoginVerification.sha256("$purpose:$nonce:$actual"))
    }
}
