package com.touchlink.android.net

import android.os.Build
import com.touchlink.android.model.AgentSettings
import com.touchlink.android.model.BlueprintItem
import com.touchlink.android.model.BountyItem
import com.touchlink.android.model.ExecutionItem
import com.touchlink.android.model.RecordedActionItem
import com.touchlink.android.model.StoreCheckoutResult
import com.touchlink.android.model.StoreSkuItem
import com.touchlink.android.model.WalletSummary
import com.touchlink.android.model.formatAuthStatusError
import com.touchlink.android.model.sanitizePlatformErrorMessage
import com.touchlink.android.wechat.WeChatPrivacySanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.TimeUnit

class PlatformAuthExpiredException(
    val statusCode: Int = 401,
    message: String = "灵指个人平台登录已过期，请重新登录",
) : IllegalStateException(message)

data class PlatformAuthConfig(
    val unihubEnabled: Boolean,
    val unihubOrigin: String,
    val unihubAppId: String,
    val devLoginEnabled: Boolean,
)

data class AuthLoginResult(
    val sessionJwt: String,
    val unihubAccessToken: String,
    val displayName: String,
    val role: String,
    val deviceId: String,
    val deviceToken: String,
    val wallet: WalletSummary,
)

data class UniHubSignInMethod(
    val identifier: String,
    val password: Boolean,
    val verificationCode: Boolean,
)

data class UniHubNativeMethods(
    val signInMethods: List<UniHubSignInMethod> = listOf(
        UniHubSignInMethod("email", password = true, verificationCode = true),
        UniHubSignInMethod("phone", password = true, verificationCode = true),
    ),
    val signUpEnabled: Boolean = true,
    val signUpIdentifiers: List<String> = listOf("email", "phone"),
    val signUpRequirePassword: Boolean = true,
    val forgotPasswordUrl: String = "",
    val passwordMinLength: Int = 8,
)

data class UniHubCodeSendResult(
    val verificationId: String,
    val resendAfterSec: Int = 60,
    val requirePassword: Boolean = false,
)

data class UniHubAccountCandidate(
    val id: String,
    val name: String,
    val kind: String,
)

sealed interface UniHubAuthStepResult {
    data class Completed(val auth: AuthLoginResult) : UniHubAuthStepResult
    data class MfaRequired(val authorizationId: String, val factors: List<String>) : UniHubAuthStepResult
    data class AccountSelectionRequired(
        val authorizationId: String,
        val accounts: List<UniHubAccountCandidate>,
    ) : UniHubAuthStepResult
}

data class UniHubTopupResult(
    val topupId: String,
    val provider: String,
    val codeUrl: String,
    val status: String,
)

data class WeChatCsBindingInfo(
    val accountName: String,
    val wechatId: String,
    val cloneSlot: String,
    val subscriptionId: String,
    val bindingVersion: Int?,
    val boundDeviceId: String = "",
)

data class WeChatCsBindResult(
    val message: String,
    val subscriptionId: String,
    val bindingVersion: Int?,
    val accountName: String = "",
    val wechatId: String = "",
    val cloneSlot: String = "primary",
    val boundDeviceId: String = "",
)

/**
 * Unified HTTP client for TouchLink Server platform APIs + UniHub Native Device Auth & Top-Up APIs.
 */
class PlatformApiClient(
    private val installationKey: (() -> String)? = null,
    private val settingsProvider: () -> AgentSettings,
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun baseUrl(): String = settingsProvider().serverHttpBase()

    private suspend fun callJson(
        url: String,
        method: String = "GET",
        body: JSONObject? = null,
        bearer: String? = null,
    ): JSONObject = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url)
        if (!bearer.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $bearer")
        }
        when (method.uppercase()) {
            "POST" -> builder.post((body?.toString() ?: "{}").toRequestBody(jsonMedia))
            "PUT" -> builder.put((body?.toString() ?: "{}").toRequestBody(jsonMedia))
            else -> builder.get()
        }
        http.newCall(builder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty().trim()
            val obj = runCatching {
                when {
                    raw.startsWith("[") -> JSONObject().put("items", JSONArray(raw))
                    raw.startsWith("{") -> JSONObject(raw)
                    else -> JSONObject()
                }
            }.getOrDefault(JSONObject())
            if (!resp.isSuccessful) {
                if (resp.code in 500..599 && url.endsWith("/api/v1/auth/phone-enrollment")) {
                    throw java.io.IOException("暂时无法登记手机")
                }
                if (resp.code == 401 && !bearer.isNullOrBlank()) {
                    throw PlatformAuthExpiredException(resp.code)
                }
                val rawDetail = obj.opt("detail")
                val detailMsg = when (rawDetail) {
                    is JSONArray -> (0 until rawDetail.length()).mapNotNull { idx ->
                        when (val item = rawDetail.opt(idx)) {
                            is JSONObject -> item.optString("msg").ifBlank { item.optString("message") }
                            is String -> item
                            else -> null
                        }?.takeIf { it.isNotBlank() }
                    }.joinToString("；")
                    is JSONObject -> rawDetail.optString("message")
                        .ifBlank { rawDetail.optString("msg").ifBlank { rawDetail.optString("detail") } }
                    is String -> rawDetail
                    else -> ""
                }
                val msg = detailMsg.ifBlank {
                    obj.optString("message").ifBlank { obj.optString("error", "HTTP ${resp.code}") }
                }
                throw IllegalStateException(
                    sanitizePlatformErrorMessage(WeChatPrivacySanitizer.redactStrictWeChatMessage(msg))
                )
            }
            obj
        }
    }

    suspend fun fetchAuthConfig(): PlatformAuthConfig {
        val res = callJson("${baseUrl()}/api/v1/auth/unihub/config")
        return PlatformAuthConfig(
            unihubEnabled = res.optBoolean("unihub_enabled", false),
            unihubOrigin = res.optString("unihub_origin", ""),
            unihubAppId = res.optString("unihub_app_id", ""),
            devLoginEnabled = res.optBoolean("dev_login_enabled", true),
        )
    }

    suspend fun fetchUniHubNativeMethods(
        unihubOrigin: String,
        unihubAppId: String,
    ): UniHubNativeMethods {
        val origin = unihubOrigin.trimEnd('/')
        if (origin.isBlank() || unihubAppId.isBlank()) return UniHubNativeMethods()
        val encodedApp = URLEncoder.encode(unihubAppId.trim(), StandardCharsets.UTF_8.name())
        val res = callJson("$origin/api/device/native/methods?appId=$encodedApp")
        val signInObj = res.optJSONObject("signIn")
        val methodsArr = signInObj?.optJSONArray("methods")
        val parsedMethods = mutableListOf<UniHubSignInMethod>()
        if (methodsArr != null) {
            for (i in 0 until methodsArr.length()) {
                val m = methodsArr.optJSONObject(i) ?: continue
                val id = m.optString("identifier").trim()
                if (id.isNotBlank()) {
                    parsedMethods.add(
                        UniHubSignInMethod(
                            identifier = id,
                            password = m.optBoolean("password", true),
                            verificationCode = m.optBoolean("verificationCode", id == "email" || id == "phone"),
                        )
                    )
                }
            }
        }
        val signUpObj = res.optJSONObject("signUp")
        val signUpIdsArr = signUpObj?.optJSONArray("identifiers")
        val signUpIds = mutableListOf<String>()
        if (signUpIdsArr != null) {
            for (i in 0 until signUpIdsArr.length()) {
                val id = signUpIdsArr.optString(i).trim()
                if (id.isNotBlank()) signUpIds.add(id)
            }
        }
        val forgotObj = res.optJSONObject("forgotPassword")
        val policyObj = res.optJSONObject("passwordPolicy")
        return UniHubNativeMethods(
            signInMethods = parsedMethods.ifEmpty {
                listOf(
                    UniHubSignInMethod("email", password = true, verificationCode = true),
                    UniHubSignInMethod("phone", password = true, verificationCode = true),
                )
            },
            signUpEnabled = signUpObj?.optBoolean("enabled", true) ?: true,
            signUpIdentifiers = signUpIds.ifEmpty { listOf("email", "phone") },
            signUpRequirePassword = signUpObj?.optBoolean("password", true) ?: true,
            forgotPasswordUrl = forgotObj?.optString("url", "")?.trim().orEmpty(),
            passwordMinLength = (policyObj?.optInt("minLength", 8) ?: 8).coerceAtLeast(6),
        )
    }

    private suspend fun resolveUniHubNativeStep(
        origin: String,
        appId: String,
        res: JSONObject,
    ): UniHubAuthStepResult {
        val status = res.optString("status")
        val directToken = res.optString("accessToken")
        if (directToken.isNotBlank() && (status.isBlank() || status == "issued")) {
            return UniHubAuthStepResult.Completed(exchangeUniHubTokenWithServer(directToken))
        }
        return when (status) {
            "issued" -> {
                if (directToken.isBlank()) {
                    throw IllegalStateException("登录凭证签发为空，请重试")
                }
                UniHubAuthStepResult.Completed(exchangeUniHubTokenWithServer(directToken))
            }
            "mfa_required" -> {
                val authId = res.optString("authorizationId").trim()
                val factorsArr = res.optJSONArray("factors")
                val factors = mutableListOf<String>()
                if (factorsArr != null) {
                    for (i in 0 until factorsArr.length()) {
                        val f = factorsArr.optString(i).trim()
                        if (f.isNotBlank()) factors.add(f)
                    }
                }
                UniHubAuthStepResult.MfaRequired(
                    authorizationId = authId,
                    factors = factors.ifEmpty { listOf("Totp", "BackupCode") },
                )
            }
            "account_required" -> {
                val authId = res.optString("authorizationId").trim()
                val accountsArr = res.optJSONArray("accounts")
                val candidates = mutableListOf<UniHubAccountCandidate>()
                if (accountsArr != null) {
                    for (i in 0 until accountsArr.length()) {
                        val acc = accountsArr.optJSONObject(i) ?: continue
                        val id = acc.optString("id").trim()
                        if (id.isNotBlank()) {
                            candidates.add(
                                UniHubAccountCandidate(
                                    id = id,
                                    name = acc.optString("name", "灵指账户").trim().ifBlank { "灵指账户" },
                                    kind = acc.optString("kind", "personal").trim(),
                                )
                            )
                        }
                    }
                }
                if (candidates.size <= 1) {
                    val pickedId = candidates.firstOrNull()?.id.orEmpty()
                    UniHubAuthStepResult.Completed(authorizeUniHubAccount(origin, appId, authId, pickedId))
                } else {
                    UniHubAuthStepResult.AccountSelectionRequired(
                        authorizationId = authId,
                        accounts = candidates,
                    )
                }
            }
            else -> throw IllegalStateException(formatAuthStatusError(status))
        }
    }

    suspend fun authorizeUniHubAccount(
        unihubOrigin: String,
        unihubAppId: String,
        authorizationId: String,
        accountId: String,
    ): AuthLoginResult {
        val origin = unihubOrigin.trimEnd('/')
        val authRes = callJson(
            url = "$origin/api/device/native/authorize",
            method = "POST",
            body = JSONObject()
                .put("appId", unihubAppId)
                .put("authorizationId", authorizationId)
                .put("accountId", accountId)
                .put("shareProfile", true),
        )
        val uhToken = authRes.optString("accessToken").trim()
        if (uhToken.isBlank()) {
            throw IllegalStateException(formatAuthStatusError(authRes.optString("status")))
        }
        return exchangeUniHubTokenWithServer(uhToken)
    }

    suspend fun submitUniHubMfaStep(
        unihubOrigin: String,
        unihubAppId: String,
        authorizationId: String,
        factor: String,
        code: String,
    ): UniHubAuthStepResult {
        val origin = unihubOrigin.trimEnd('/')
        val res = callJson(
            url = "$origin/api/device/native/mfa",
            method = "POST",
            body = JSONObject()
                .put("appId", unihubAppId)
                .put("authorizationId", authorizationId)
                .put("factor", factor)
                .put("code", code.trim()),
        )
        return resolveUniHubNativeStep(origin, unihubAppId, res)
    }

    suspend fun loginWithUniHubPasswordStep(
        unihubOrigin: String,
        unihubAppId: String,
        identifierType: String,
        identifier: String,
        password: String,
    ): UniHubAuthStepResult {
        val origin = unihubOrigin.trimEnd('/')
        val loginRes = callJson(
            url = "$origin/api/device/native/login",
            method = "POST",
            body = JSONObject()
                .put("appId", unihubAppId)
                .put("identifierType", identifierType)
                .put("identifier", identifier.trim())
                .put("password", password),
        )
        return resolveUniHubNativeStep(origin, unihubAppId, loginRes)
    }

    suspend fun sendUniHubVerifyCodeEx(
        unihubOrigin: String,
        unihubAppId: String,
        identifierType: String,
        identifier: String,
        intent: String = "login",
    ): UniHubCodeSendResult {
        val origin = unihubOrigin.trimEnd('/')
        val res = callJson(
            url = "$origin/api/device/native/code/send",
            method = "POST",
            body = JSONObject()
                .put("appId", unihubAppId)
                .put("intent", intent)
                .put("identifierType", identifierType)
                .put("identifier", identifier.trim()),
        )
        val verifId = res.optString("verificationId").trim()
        if (verifId.isBlank()) {
            throw IllegalStateException("验证码发送失败，未返回验证会话")
        }
        return UniHubCodeSendResult(
            verificationId = verifId,
            resendAfterSec = res.optInt("resendAfter", 60).coerceIn(15, 300),
            requirePassword = res.optBoolean("requirePassword", intent == "register"),
        )
    }

    suspend fun resendUniHubVerifyCode(
        unihubOrigin: String,
        unihubAppId: String,
        verificationId: String,
    ): Int {
        val origin = unihubOrigin.trimEnd('/')
        val res = callJson(
            url = "$origin/api/device/native/code/resend",
            method = "POST",
            body = JSONObject()
                .put("appId", unihubAppId)
                .put("verificationId", verificationId.trim()),
        )
        return res.optInt("resendAfter", 60).coerceIn(15, 300)
    }

    suspend fun verifyUniHubCodeStep(
        unihubOrigin: String,
        unihubAppId: String,
        verificationId: String,
        code: String,
        password: String = "",
    ): UniHubAuthStepResult {
        val origin = unihubOrigin.trimEnd('/')
        val body = JSONObject()
            .put("appId", unihubAppId)
            .put("verificationId", verificationId.trim())
        if (code.isNotBlank()) {
            body.put("code", code.trim())
        }
        if (password.isNotBlank()) {
            body.put("password", password)
        }
        val res = callJson(
            url = "$origin/api/device/native/code/verify",
            method = "POST",
            body = body,
        )
        return resolveUniHubNativeStep(origin, unihubAppId, res)
    }

    private suspend fun extractOrAuthorizeDeviceToken(
        origin: String,
        appId: String,
        res: JSONObject,
    ): String {
        val status = res.optString("status")
        val directToken = res.optString("accessToken")
        if (directToken.isNotBlank() && (status.isBlank() || status == "issued")) {
            return directToken
        }
        return when (status) {
            "issued" -> directToken
            "account_required" -> {
                val authId = res.optString("authorizationId")
                val accounts = res.optJSONArray("accounts")
                var pickedAccountId = ""
                if (accounts != null && accounts.length() > 0) {
                    pickedAccountId = accounts.getJSONObject(0).optString("id")
                    for (i in 0 until accounts.length()) {
                        val acc = accounts.getJSONObject(i)
                        if (acc.optString("kind") == "personal") {
                            pickedAccountId = acc.optString("id")
                            break
                        }
                    }
                }
                val authRes = callJson(
                    url = "$origin/api/device/native/authorize",
                    method = "POST",
                    body = JSONObject()
                        .put("appId", appId)
                        .put("authorizationId", authId)
                        .put("accountId", pickedAccountId)
                        .put("shareProfile", true),
                )
                authRes.optString("accessToken")
            }
            else -> throw IllegalStateException(formatAuthStatusError(status))
        }
    }

    /**
     * Step 1+2 for UniHub Native Password Login (strictly follows UniHub /api/device/native/login).
     */
    suspend fun loginWithUniHubPassword(
        unihubOrigin: String,
        unihubAppId: String,
        identifierType: String,
        identifier: String,
        password: String,
    ): AuthLoginResult {
        val origin = unihubOrigin.trimEnd('/')
        val loginRes = callJson(
            url = "$origin/api/device/native/login",
            method = "POST",
            body = JSONObject()
                .put("appId", unihubAppId)
                .put("identifierType", identifierType)
                .put("identifier", identifier.trim())
                .put("password", password),
        )
        val uhToken = extractOrAuthorizeDeviceToken(origin, unihubAppId, loginRes)
        if (uhToken.isBlank()) {
            throw IllegalStateException(formatAuthStatusError(loginRes.optString("status")))
        }
        return exchangeUniHubTokenWithServer(uhToken)
    }

    suspend fun sendUniHubVerifyCode(
        unihubOrigin: String,
        unihubAppId: String,
        identifierType: String,
        identifier: String,
    ): String {
        val origin = unihubOrigin.trimEnd('/')
        val res = callJson(
            url = "$origin/api/device/native/code/send",
            method = "POST",
            body = JSONObject()
                .put("appId", unihubAppId)
                .put("intent", "login")
                .put("identifierType", identifierType)
                .put("identifier", identifier.trim()),
        )
        return res.optString("verificationId")
    }

    suspend fun verifyUniHubCodeAndLogin(
        unihubOrigin: String,
        unihubAppId: String,
        verificationId: String,
        code: String,
    ): AuthLoginResult {
        val origin = unihubOrigin.trimEnd('/')
        val res = callJson(
            url = "$origin/api/device/native/code/verify",
            method = "POST",
            body = JSONObject()
                .put("appId", unihubAppId)
                .put("verificationId", verificationId)
                .put("code", code.trim()),
        )
        val uhToken = extractOrAuthorizeDeviceToken(origin, unihubAppId, res)
        if (uhToken.isBlank()) {
            throw IllegalStateException(formatAuthStatusError(res.optString("status")))
        }
        return exchangeUniHubTokenWithServer(uhToken)
    }

    private fun setupBase(): String {
        val base = baseUrl()
        check(base == "https://touchlink.quukk.com" || Regex("http://127[.]0[.]0[.]1:[0-9]+").matches(base)) {
            "自建服务请使用原有的设备登录方式"
        }
        return base
    }

    suspend fun enrollPhone(): String {
        val key = checkNotNull(installationKey).invoke()
        val response = callJson(
            url = setupBase() + "/api/v1/auth/phone-enrollment", method = "POST",
            body = JSONObject().put("installation_key", key),
        )
        val id = response.optString("device_id")
        check(Regex("tl-qr-[0-9a-f]{32}").matches(id) &&
            response.optString("state") in setOf("pending_owner", "registered")) {
            "未收到有效的手机登记回执"
        }
        return id
    }

    suspend fun exchangeUniHubTokenWithServer(unihubAccessToken: String): AuthLoginResult {
        val cur = settingsProvider()
        val fromSetup = cur.deviceId.startsWith("tl-qr-")
        val base = if (fromSetup) setupBase() else baseUrl()
        if (fromSetup && cur.deviceToken.isBlank()) {
            // Refresh a receipt that might have expired while the phone was offline.
            check(enrollPhone() == cur.deviceId) { "请在原手机上重新扫码" }
        }
        val res = callJson(
            url = base + "/api/v1/auth/unihub/device-exchange",
            method = "POST",
            body = JSONObject()
                .put("unihub_access_token", unihubAccessToken)
                .apply { if (fromSetup) put("installation_key", checkNotNull(installationKey).invoke()) }
                .put("device_id", cur.deviceId)
                .put("model_name", "${Build.MANUFACTURER} ${Build.MODEL}")
                .put("auto_provision_device", true),
        )
        if (fromSetup) {
            val device = res.optJSONObject("device")
            check(device != null && device.optString("device_id") == cur.deviceId &&
                device.optString("device_token").isNotBlank() && res.optString("access_token").isNotBlank()) {
                "归属确认未完成，请重新登录"
            }
        }
        return parseAuthResult(res, unihubAccessToken)
    }

    suspend fun devLogin(username: String = "demo_admin"): AuthLoginResult {
        val cur = settingsProvider()
        val res = callJson(
            url = "${baseUrl()}/api/v1/auth/dev-login",
            method = "POST",
            body = JSONObject()
                .put("username", username)
                .put("role", if (username == "demo_admin") "admin" else "user")
                .put("device_id", cur.deviceId)
                .put("model_name", "${Build.MANUFACTURER} ${Build.MODEL}")
                .put("auto_provision_device", true),
        )
        return parseAuthResult(res, "")
    }

    private fun parseAuthResult(res: JSONObject, unihubTok: String): AuthLoginResult {
        val user = res.optJSONObject("user") ?: JSONObject()
        val dev = res.optJSONObject("device") ?: JSONObject()
        val w = res.optJSONObject("wallet") ?: JSONObject()
        return AuthLoginResult(
            sessionJwt = res.optString("access_token"),
            unihubAccessToken = unihubTok,
            displayName = user.optString("display_name", user.optString("username", "TouchLink 用户")),
            role = user.optString("role", "user"),
            deviceId = dev.optString("device_id", settingsProvider().deviceId),
            deviceToken = dev.optString("device_token", settingsProvider().deviceToken),
            wallet = WalletSummary(
                availableCents = w.optInt("available_cents", 0),
                frozenEscrowCents = w.optInt("frozen_escrow_cents", 0),
                pendingClaimCents = w.optInt("pending_claim_cents", 0),
            ),
        )
    }

    suspend fun listBlueprints(): List<BlueprintItem> {
        val res = callJson("${baseUrl()}/api/v1/blueprints", bearer = settingsProvider().sessionJwt)
        val arr = res.optJSONArray("items") ?: return emptyList()
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val pkgsArr = o.optJSONArray("target_packages")
            val pkgs = if (pkgsArr != null) (0 until pkgsArr.length()).map { pkgsArr.getString(it) } else emptyList()
            BlueprintItem(
                id = o.optString("id"),
                code = o.optString("code"),
                name = o.optString("name"),
                description = o.optString("description"),
                sourceType = o.optString("source_type"),
                visibility = o.optString("visibility"),
                targetPackages = pkgs,
            )
        }
    }

    suspend fun uploadRecording(
        name: String,
        description: String,
        visibility: String,
        events: List<RecordedActionItem>,
    ): BlueprintItem {
        val evArr = JSONArray()
        events.forEach { ev ->
            evArr.put(
                JSONObject()
                    .put("op", ev.op)
                    .put("name", ev.name)
                    .put("pkg", ev.pkg)
                    .put("text", ev.text)
                    .put("res_id", ev.resId)
                    .put("desc", ev.desc)
                    .put("cls", ev.cls)
                    .put("x", ev.x)
                    .put("y", ev.y)
                    .put("wait_after_ms", ev.waitAfterMs)
                    .put("is_variable", ev.isVariable)
                    .put("var_name", ev.varName)
                    .put("is_extract", ev.isExtract)
                    .put("extract_key", ev.extractKey)
            )
        }
        val o = callJson(
            url = "${baseUrl()}/api/v1/blueprints/recordings",
            method = "POST",
            bearer = settingsProvider().sessionJwt,
            body = JSONObject()
                .put("name", name)
                .put("description", description)
                .put("visibility", visibility)
                .put("events", evArr),
        )
        return BlueprintItem(
            id = o.optString("id"),
            code = o.optString("code"),
            name = o.optString("name"),
            description = o.optString("description"),
            sourceType = o.optString("source_type"),
            visibility = o.optString("visibility"),
            targetPackages = emptyList(),
        )
    }

    suspend fun listBounties(scope: String = "all"): List<BountyItem> {
        val cur = settingsProvider()
        val res = callJson(
            "${baseUrl()}/api/v1/bounties?scope=$scope&device_id=${cur.deviceId}",
            bearer = cur.sessionJwt,
        )
        val arr = res.optJSONArray("items") ?: return emptyList()
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            BountyItem(
                id = o.optString("id"),
                blueprintId = o.optString("blueprint_id"),
                blueprintName = o.optString("blueprint_name"),
                publisherName = o.optString("publisher_name"),
                title = o.optString("title"),
                description = o.optString("description"),
                visibility = o.optString("visibility"),
                dispatchMode = o.optString("dispatch_mode"),
                quotaTotal = o.optInt("quota_total", 1),
                quotaClaimed = o.optInt("quota_claimed", 0),
                quotaCompleted = o.optInt("quota_completed", 0),
                remainingQuota = o.optInt("remaining_quota", 0),
                rewardCents = o.optInt("reward_cents", 0),
                hwBonusCents = o.optInt("hw_bonus_cents", 0),
                verifyMode = o.optString("verify_mode", "auto"),
                status = o.optString("status"),
                deviceEligible = o.optBoolean("device_eligible", true),
                ineligibleReason = o.optString("ineligible_reason", ""),
            )
        }
    }

    suspend fun createBounty(
        blueprintId: String,
        title: String,
        description: String,
        visibility: String,
        quotaTotal: Int,
        rewardCents: Int,
        hwBonusCents: Int,
        inputPayload: JSONObject = JSONObject(),
    ): String {
        val res = callJson(
            url = "${baseUrl()}/api/v1/bounties",
            method = "POST",
            bearer = settingsProvider().sessionJwt,
            body = JSONObject()
                .put("blueprint_id", blueprintId)
                .put("title", title)
                .put("description", description)
                .put("visibility", visibility)
                .put("dispatch_mode", "pull_marketplace")
                .put("quota_total", quotaTotal)
                .put("reward_cents", rewardCents)
                .put("hw_bonus_cents", hwBonusCents)
                .put("verify_mode", "auto")
                .put("input_payload", inputPayload)
                .put("publish_immediately", true),
        )
        return res.optString("id")
    }

    suspend fun claimBounty(bountyId: String, startImmediately: Boolean = true): String {
        val cur = settingsProvider()
        val res = callJson(
            url = "${baseUrl()}/api/v1/bounties/$bountyId/claim",
            method = "POST",
            bearer = cur.sessionJwt,
            body = JSONObject()
                .put("device_id", cur.deviceId)
                .put("start_immediately", startImmediately),
        )
        return res.optString("task_id")
    }

    suspend fun listMyExecutions(): List<ExecutionItem> {
        val res = callJson("${baseUrl()}/api/v1/executions?mine_only=true&limit=40", bearer = settingsProvider().sessionJwt)
        val arr = res.optJSONArray("items") ?: return emptyList()
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val sub = o.optJSONObject("submission")
            ExecutionItem(
                id = o.optString("id"),
                bountyId = o.optString("bounty_id"),
                bountyTitle = o.optString("bounty_title"),
                status = o.optString("status"),
                stepCount = o.optInt("step_count", 0),
                maxSteps = o.optInt("max_steps", 0),
                rewardCents = o.optInt("reward_cents", 0),
                outputResultJson = o.optJSONObject("output_result")?.toString(2) ?: "{}",
                errorMessage = o.optString("error_message", ""),
                reviewStatus = sub?.optString("review_status").orEmpty(),
                rewardStatus = sub?.optString("reward_status").orEmpty(),
                rewardAmountCents = sub?.optInt("reward_amount_cents", 0) ?: 0,
            )
        }
    }

    suspend fun startExecution(taskId: String) {
        val cur = settingsProvider()
        callJson(
            url = "${baseUrl()}/api/v1/executions/$taskId/start",
            method = "POST",
            bearer = cur.sessionJwt,
            body = JSONObject().put("device_id", cur.deviceId),
        )
    }

    suspend fun submitExecution(taskId: String, note: String, extraResult: JSONObject = JSONObject()): JSONObject {
        return callJson(
            url = "${baseUrl()}/api/v1/executions/$taskId/submit",
            method = "POST",
            bearer = settingsProvider().sessionJwt,
            body = JSONObject()
                .put("worker_note", note)
                .put("result_payload", extraResult),
        )
    }

    suspend fun abandonExecution(taskId: String) {
        callJson(
            url = "${baseUrl()}/api/v1/executions/$taskId/abandon",
            method = "POST",
            bearer = settingsProvider().sessionJwt,
        )
    }

    suspend fun getWallet(): WalletSummary {
        val res = callJson("${baseUrl()}/api/v1/wallet", bearer = settingsProvider().sessionJwt)
        val w = res.optJSONObject("wallet") ?: JSONObject()
        val claimables = res.optJSONArray("claimable_submissions")
        return WalletSummary(
            availableCents = w.optInt("available_cents", 0),
            frozenEscrowCents = w.optInt("frozen_escrow_cents", 0),
            pendingClaimCents = w.optInt("pending_claim_cents", 0),
            totalEarnedCents = w.optInt("total_earned_cents", 0),
            claimableCount = claimables?.length() ?: 0,
            tokenCredits = w.optInt("token_credits", 0),
        )
    }

    suspend fun fetchStoreCatalog(): List<StoreSkuItem> {
        val res = callJson("${baseUrl()}/api/v1/store/catalog")
        val arr = res.optJSONArray("items") ?: return emptyList()
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            StoreSkuItem(
                skuId = o.optString("sku_id"),
                category = o.optString("category"),
                name = o.optString("name"),
                badge = o.optString("badge"),
                priceCents = o.optInt("price_cents", 0),
                originalPriceCents = o.optInt("original_price_cents", 0),
                highlight = o.optString("highlight"),
                description = o.optString("description"),
                requiresShipping = o.optBoolean("requires_shipping", false),
            )
        }
    }

    suspend fun createStoreOrder(
        skuId: String,
        provider: String,
        quantity: Int = 1,
        shipName: String = "",
        shipPhone: String = "",
        shipAddress: String = "",
    ): StoreCheckoutResult {
        val cur = settingsProvider()
        val body = JSONObject()
            .put("sku_id", skuId)
            .put("quantity", quantity)
            .put("provider", provider)
            .put("unihub_access_token", cur.unihubAccessToken)
        if (shipName.isNotBlank() || shipPhone.isNotBlank() || shipAddress.isNotBlank()) {
            body.put(
                "shipping",
                JSONObject()
                    .put("name", shipName.trim())
                    .put("phone", shipPhone.trim())
                    .put("address", shipAddress.trim())
            )
        }
        val res = callJson(
            url = "${baseUrl()}/api/v1/store/orders",
            method = "POST",
            bearer = cur.sessionJwt,
            body = body,
        )
        val ord = res.optJSONObject("order") ?: JSONObject()
        val pay = res.optJSONObject("payment") ?: JSONObject()
        return StoreCheckoutResult(
            orderId = ord.optString("id"),
            orderNo = ord.optString("order_no"),
            title = ord.optString("title"),
            totalCents = ord.optInt("total_cents", 0),
            provider = pay.optString("provider", provider),
            codeUrl = pay.optString("code_url"),
            canDevComplete = pay.optBoolean("can_dev_complete", false),
        )
    }

    suspend fun pollStoreOrder(orderId: String): Boolean {
        val cur = settingsProvider()
        val res = callJson(
            url = "${baseUrl()}/api/v1/store/orders/$orderId/poll",
            method = "POST",
            bearer = cur.sessionJwt,
            body = JSONObject().put("unihub_access_token", cur.unihubAccessToken),
        )
        return res.optBoolean("paid", false)
    }

    suspend fun devCompleteStoreOrder(orderId: String): Boolean {
        val cur = settingsProvider()
        val res = callJson(
            url = "${baseUrl()}/api/v1/store/orders/$orderId/dev-complete",
            method = "POST",
            bearer = cur.sessionJwt,
            body = JSONObject(),
        )
        return res.optBoolean("paid", false)
    }

    private fun optCleanString(obj: JSONObject, key: String): String {
        if (!obj.has(key) || obj.isNull(key)) return ""
        return obj.optString(key, "").trim()
    }

    private fun isInstanceActive(sub: JSONObject): Boolean {
        val status = optCleanString(sub, "status")
        val hasIsActive = sub.has("is_active") && !sub.isNull("is_active")
        val isActiveFlag = if (hasIsActive) sub.optBoolean("is_active", false) else true
        val statusOk = if (status.isNotEmpty()) status == "active" else hasIsActive
        return isActiveFlag && statusOk
    }

    private suspend fun resolveUniquePrimaryDeviceInstance(cur: AgentSettings): JSONObject {
        val deviceId = cur.deviceId.trim()
        if (deviceId.isBlank()) {
            throw IllegalStateException("设备 ID 为空，无法匹配本设备主微信客服实例")
        }
        val instancesRes = callJson(
            url = "${baseUrl()}/api/v1/services/wechat-cs/instances",
            bearer = cur.sessionJwt,
        )
        val items = instancesRes.optJSONArray("items") ?: JSONArray()
        val matches = mutableListOf<JSONObject>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val itemId = optCleanString(item, "id")
            val boundDev = optCleanString(item, "bound_device_id")
            val slot = optCleanString(item, "wechat_clone_slot")
            if (itemId.isNotEmpty() && boundDev == deviceId && slot == "primary" && isInstanceActive(item)) {
                matches.add(item)
            }
        }
        if (matches.isEmpty()) {
            throw IllegalStateException("未找到设备 $deviceId 主微信(primary)的有效客服实例，请先在控制台绑定本设备主微信后再重试")
        }
        if (matches.size > 1) {
            throw IllegalStateException("设备 $deviceId 主微信(primary)存在 ${matches.size} 个有效客服实例，归属不唯一，请先在控制台清理")
        }
        return matches[0]
    }

    private fun validatePrimaryDeviceSubscription(
        sub: JSONObject,
        expectedDeviceId: String,
        expectedSubscriptionId: String,
    ): Int {
        val retId = optCleanString(sub, "id")
        if (retId.isEmpty() || retId != expectedSubscriptionId) {
            throw IllegalStateException("服务端返回的客服实例 ID 不匹配")
        }
        val retDev = optCleanString(sub, "bound_device_id")
        if (retDev != expectedDeviceId) {
            throw IllegalStateException("服务端返回的绑定设备不匹配 (expected=$expectedDeviceId)")
        }
        val retSlot = optCleanString(sub, "wechat_clone_slot")
        if (retSlot != "primary") {
            throw IllegalStateException("服务端返回的微信槽位非主微信 primary")
        }
        if (!isInstanceActive(sub)) {
            throw IllegalStateException("服务端返回的客服实例未处于有效状态")
        }
        val hasVer = sub.has("binding_version") && !sub.isNull("binding_version")
        val retVer = if (hasVer) sub.optInt("binding_version", 0) else 0
        if (retVer <= 0) {
            throw IllegalStateException("服务端返回的绑定版本号无效")
        }
        return retVer
    }

    suspend fun getWeChatCsBinding(): WeChatCsBindingInfo {
        val cur = settingsProvider()
        val deviceId = cur.deviceId.trim()
        val target = resolveUniquePrimaryDeviceInstance(cur)
        val targetSubId = optCleanString(target, "id")
        val encodedSubId = URLEncoder.encode(targetSubId, StandardCharsets.UTF_8.name())
        val res = callJson(
            url = "${baseUrl()}/api/v1/services/wechat-cs?subscription_id=$encodedSubId",
            bearer = cur.sessionJwt,
        )
        val sub = res.optJSONObject("subscription")
            ?: throw IllegalStateException("服务端未返回客服实例详情")
        val verifiedVer = validatePrimaryDeviceSubscription(
            sub = sub,
            expectedDeviceId = deviceId,
            expectedSubscriptionId = targetSubId,
        )
        return WeChatCsBindingInfo(
            accountName = optCleanString(sub, "wechat_account_name"),
            wechatId = optCleanString(sub, "wechat_id"),
            cloneSlot = "primary",
            subscriptionId = targetSubId,
            bindingVersion = verifiedVer,
            boundDeviceId = deviceId,
        )
    }

    suspend fun bindWeChatCsAccount(
        accountName: String,
        wechatId: String,
        cloneSlot: String,
        confirmRebind: Boolean = false,
    ): WeChatCsBindResult {
        val cleanName = accountName.trim()
        val cleanWechatId = wechatId.trim()
        val cleanSlot = cloneSlot.trim()
        if (cleanSlot != "primary") {
            throw IllegalStateException("仅允许绑定本设备主微信(primary)，禁止绑定或读取分身(clone)")
        }
        if (cleanName.isBlank()) {
            throw IllegalStateException("客服昵称不能为空")
        }
        val cur = settingsProvider()
        val deviceId = cur.deviceId.trim()
        val target = resolveUniquePrimaryDeviceInstance(cur)
        val targetSubId = optCleanString(target, "id")
        val existingName = optCleanString(target, "wechat_account_name")
        val existingId = optCleanString(target, "wechat_id")
        val hasBoundAccount = existingName.isNotBlank() || existingId.isNotBlank()
        val nameConflict = existingName.isNotBlank() && existingName != cleanName
        val idConflict = existingId.isNotBlank() && existingId != cleanWechatId
        if (!confirmRebind && (nameConflict || idConflict)) {
            throw IllegalStateException(
                "服务端本设备主号已存在绑定配置，禁止隐式改绑；请同步服务端已绑定主号或先在控制台解绑"
            )
        }
        val prevVer = if (target.has("binding_version") && !target.isNull("binding_version")) {
            target.optInt("binding_version", 0)
        } else {
            0
        }
        val res = callJson(
            url = "${baseUrl()}/api/v1/services/wechat-cs/bind-account",
            method = "POST",
            bearer = cur.sessionJwt,
            body = JSONObject()
                .put("subscription_id", targetSubId)
                .put("wechat_account_name", cleanName)
                .put("wechat_id", cleanWechatId)
                .put("wechat_clone_slot", "primary")
                .put("device_id", deviceId),
        )
        val sub = res.optJSONObject("subscription")
            ?: throw IllegalStateException("服务端未返回绑定后的客服实例")
        val verifiedVer = validatePrimaryDeviceSubscription(
            sub = sub,
            expectedDeviceId = deviceId,
            expectedSubscriptionId = targetSubId,
        )
        val retName = optCleanString(sub, "wechat_account_name")
        val retWechatId = optCleanString(sub, "wechat_id")
        if (retName != cleanName || retWechatId != cleanWechatId) {
            throw IllegalStateException("服务端返回的绑定账号与提交不一致")
        }
        if (!confirmRebind && hasBoundAccount && existingName == cleanName && existingId == cleanWechatId && prevVer > 0 && verifiedVer != prevVer) {
            throw IllegalStateException("服务端绑定版本发生非预期变更")
        }
        return WeChatCsBindResult(
            message = optCleanString(res, "message").ifBlank { "已绑定微信客服账号" },
            subscriptionId = targetSubId,
            bindingVersion = verifiedVer,
            accountName = retName,
            wechatId = retWechatId,
            cloneSlot = "primary",
            boundDeviceId = deviceId,
        )
    }

    suspend fun claimRewards(): Pair<Int, Int> {
        val res = callJson(
            url = "${baseUrl()}/api/v1/wallet/claim-rewards",
            method = "POST",
            bearer = settingsProvider().sessionJwt,
            body = JSONObject(),
        )
        return res.optInt("claimed_count", 0) to res.optInt("claimed_total_cents", 0)
    }

    suspend fun createUniHubTopup(provider: String, amountCents: Int): UniHubTopupResult {
        val cur = settingsProvider()
        val res = callJson(
            url = "${baseUrl()}/api/v1/wallet/unihub/device-topup",
            method = "POST",
            bearer = cur.sessionJwt,
            body = JSONObject()
                .put("unihub_access_token", cur.unihubAccessToken)
                .put("provider", provider)
                .put("amount_cents", amountCents)
                .put("idempotency_key", UUID.randomUUID().toString()),
        )
        val session = res.optJSONObject("checkoutSession") ?: JSONObject()
        val topup = res.optJSONObject("topup") ?: res
        return UniHubTopupResult(
            topupId = topup.optString("id"),
            provider = session.optString("provider", provider),
            codeUrl = session.optString("codeUrl", ""),
            status = topup.optString("status", "pending"),
        )
    }

    suspend fun syncUniHubWallet(): Int {
        val cur = settingsProvider()
        val res = callJson(
            url = "${baseUrl()}/api/v1/wallet/unihub/sync",
            method = "POST",
            bearer = cur.sessionJwt,
            body = JSONObject().put("unihub_access_token", cur.unihubAccessToken),
        )
        return res.optInt("synced_total_cents", 0)
    }

    suspend fun devTopup(amountCents: Int) {
        callJson(
            url = "${baseUrl()}/api/v1/wallet/dev-topup",
            method = "POST",
            bearer = settingsProvider().sessionJwt,
            body = JSONObject().put("amount_cents", amountCents),
        )
    }
}
