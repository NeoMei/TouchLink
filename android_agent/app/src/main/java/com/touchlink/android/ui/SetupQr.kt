package com.touchlink.android.ui

import java.net.URI
import java.net.URLDecoder

sealed interface QrProvisionPayload {
    data class WifiCredentials(val ssid: String, val password: String) : QrProvisionPayload
    data class EspPairTarget(val mac: String) : QrProvisionPayload
}

private val bluetoothAddress = Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")

/** A code locates a peripheral. Never import a server, account or permission from it. */
fun parseSetupAddress(raw: String): String? {
    if (raw.length > 512) return null
    val uri = runCatching { URI(raw) }.getOrNull() ?: return null
    if (uri.rawFragment != null || uri.rawUserInfo != null || uri.port != -1) return null
    val web = uri.scheme == "https" && uri.rawAuthority == "touchlink.quukk.com" &&
        uri.rawPath in setOf("/setup", "/setup/")
    val app = uri.scheme == "touchlink" && uri.rawAuthority == "setup" && uri.rawPath in setOf("", "/")
    if (!web && !app) return null
    val fields = uri.rawQuery?.split('&') ?: return null
    val mac = fields.singleOrNull { it.startsWith("mac=") }?.substringAfter('=') ?: return null
    if (fields.count { it.startsWith("ble=") } > 1 || fields.any { !it.startsWith("mac=") && it != "ble=TouchLink" }) return null
    val decoded = runCatching { URLDecoder.decode(mac, "UTF-8").uppercase() }.getOrNull()
    return decoded?.takeIf { bluetoothAddress.matches(it) && it != "00:00:00:00:00:00" && it != "FF:FF:FF:FF:FF:FF" }
}

fun parseProvisionQr(raw: String): QrProvisionPayload? {
    val text = raw.trim()
    if (!text.startsWith("WIFI:", ignoreCase = true)) {
        return parseSetupAddress(text)?.let { QrProvisionPayload.EspPairTarget(it) }
    }
    // Split on unescaped semicolons. Escaped punctuation and whitespace are part of the credential.
    val fields = mutableMapOf<String, String>()
    val token = StringBuilder()
    var escape = false
    for (c in text.drop(5) + ";") {
        when {
            escape -> { token.append(c); escape = false }
            c == '\\' -> escape = true
            c == ';' -> {
                val part = token.toString()
                if (':' in part) fields[part.substringBefore(':')] = part.substringAfter(':')
                token.clear()
            }
            else -> token.append(c)
        }
    }
    val ssid = fields["S"]?.takeIf { it.isNotBlank() } ?: return null
    return QrProvisionPayload.WifiCredentials(ssid, fields["P"].orEmpty())
}
