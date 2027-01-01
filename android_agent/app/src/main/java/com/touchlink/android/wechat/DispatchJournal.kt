package com.touchlink.android.wechat

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject

/** One durable device claim per operation and part. No text, token or contact is persisted. */
internal class DispatchJournal(private val dir: File) {
    companion object {
        const val TEXT = "wechat.dispatchText"
        const val ATTACHMENT = "wechat.dispatchAttachment"
        const val LOOKUP = "wechat.dispatchLookup"
        const val CAPABILITY = "wechat_dispatch_v1"
        private val digest = Regex("[a-f0-9]{64}")
        private val native = Regex("[a-f0-9]{32}")

        fun sha(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

        fun current(p: JSONObject, live: VerifiedContactSession?, now: Long = System.currentTimeMillis()): Boolean {
            val d = p.optJSONObject("dispatch") ?: return false
            return live != null && now < d.optLong("expiresMs", 0) &&
                !live.isLocalExpired(now) && !live.isServerReceiptExpired(now) &&
                live.role == ContactVerificationRole.CUSTOMER && live.androidUserId == 0 && live.cloneSlot == "primary" &&
                live.serverVerificationId.isNotBlank() && live.serverVerificationId == d.optString("contact") &&
                live.stableContactId.isNotBlank() && live.stableContactId == p.optString("expected_stable_contact_id") &&
                live.primaryWechatId.isNotBlank() && sha(live.primaryWechatId) == d.optString("loginDigest") &&
                live.subscriptionId.isNotBlank() && live.subscriptionId == p.optString("expected_subscription_id") &&
                live.bindingVersion != null && live.bindingVersion == p.optInt("expected_binding_version", -1)
        }

        private fun matches(method: String, p: JSONObject, d: JSONObject): Boolean {
            val snapshot = d.optString("snapshotDigest")
            if (!digest.matches(snapshot)) return false
            if (method == TEXT) {
                val text = p.optString("target_text", "")
                return text.isNotBlank() && text == text.trim() && text.length <= 239 && sha(text) == snapshot &&
                    p.optBoolean("require_verified_stable_contact", false)
            }
            if (method != ATTACHMENT) return false
            return when (p.optString("phase")) {
                "chunk" -> {
                    val meta = p.optJSONObject("meta") ?: return false
                    val prefix = when (meta.optString("kind")) {
                        "file" -> "[文件] "
                        "image" -> "[图片] "
                        "video" -> "[视频] "
                        else -> return false
                    }
                    val canonical = JSONObject().put("assetId", d.getString("assetId"))
                        .put("label", prefix + meta.getString("name")).put("original", meta.getBoolean("original"))
                        .put("sha256", meta.getString("sha256"))
                    // org.json need not preserve insertion order. Use the SB canonical key order explicitly.
                    val encoded = listOf("assetId", "label", "original", "sha256").joinToString(",", "{", "}") {
                        JSONObject.quote(it) + ":" + if (it == "original") canonical.getBoolean(it).toString()
                        else JSONObject.quote(canonical.getString(it))
                    }
                    sha(encoded) == snapshot && meta.getString("sha256") == d.optString("sha256") &&
                        meta.getString("name") == d.optString("name") && meta.get("original") == d.opt("original")
                }
                "prepare", "commit", "abort" -> true
                else -> false
            }
        }
    }

    private fun reject() = JSONObject().put("ok", false).put("error_code", "DISPATCH_BLOCKED")

    private fun valid(d: JSONObject) = digest.matches(d.optString("key")) && digest.matches(d.optString("context"))

    /** No UI access, file creation, retry, or inference from a missing or torn record. */
    fun lookup(d: JSONObject): JSONObject {
        if (!valid(d)) return reject()
        val file = File(dir, d.getString("key"))
        val context = d.getString("context")
        val rec = runCatching { JSONObject(file.readText()) }.getOrNull()
        if (rec == null || rec.optString("context") != context) return reject()
        val answer = JSONObject().put("key", file.name).put("context", context)
        when (rec.optString("kind")) {
            "observed" -> {
                val ref = rec.optString("nativeRef")
                if (!native.matches(ref)) return reject()
                answer.put("kind", "observed").put("nativeRef", ref)
            }
            "not_executed" -> answer.put("kind", "not_executed")
            else -> answer.put("kind", "unknown")
        }
        return answer
    }

    private fun syncDir() = FileChannel.open(dir.toPath()).use { it.force(true) }

    private fun write(file: File, record: JSONObject) {
        FileOutputStream(file).use {
            it.write(record.toString().toByteArray())
            it.fd.sync()
        }
        syncDir()
    }

    suspend fun handle(
        method: String, params: JSONObject, enabled: Boolean, ready: () -> Boolean, drive: suspend () -> JSONObject,
    ): JSONObject {
        if (method == LOOKUP) return lookup(params)
        val d = params.optJSONObject("dispatch") ?: return reject()
        if (!enabled || !valid(d) || method !in listOf(TEXT, ATTACHMENT)) return reject()
        val phase = params.optString("phase")
        val file = File(dir, d.getString("key"))
        val attachment = method == ATTACHMENT
        if (attachment && phase == "abort") return drive()
        if (file.exists()) return JSONObject().put("receipt", lookup(d))
        val eligible = ready() && runCatching { matches(method, params, d) }.getOrDefault(false)
        if (attachment && phase != "commit") return if (eligible) drive() else reject()
        // CREATE_NEW is the cross-process fence. Even a crash during fsync consumes the claim.
        if (!dir.isDirectory) {
            dir.mkdirs()
            FileChannel.open(requireNotNull(dir.parentFile).toPath()).use { it.force(true) }
        }
        if (!file.createNewFile()) return JSONObject().put("receipt", lookup(d))
        val record = JSONObject().put("context", d.getString("context")).put("kind", "unknown")
        write(file, record)
        val result = if (eligible && ready()) drive() else reject().put("not_clicked", true)
        val observed = result.optBoolean("ok") && result.optBoolean("tap_send_ok") &&
            result.optString("post_send_ui_verdict") == "ui_displayed" &&
            if (attachment) {
                result.optBoolean("new_outgoing_card") && result.optString("sha256") == d.optString("sha256") &&
                    result.optString("transfer") == params.optString("transfer") &&
                    result.optString("stable_contact_id") == params.optString("expected_stable_contact_id") &&
                    result.optInt("binding_version") == params.optInt("expected_binding_version")
            } else {
                result.optBoolean("input_ok") && result.optBoolean("pre_tap_target_verified") &&
                    result.optBoolean("pre_tap_text_verified") && result.optBoolean("post_send_ui_visible")
            }
        if (observed) {
            record.put("kind", "observed").put("nativeRef", UUID.randomUUID().toString().replace("-", ""))
        } else if (!result.optBoolean("ok") && result.optBoolean("not_clicked") && !result.optBoolean("tap_send_ok")) {
            record.put("kind", "not_executed")
        } else {
            return result.put("receipt", lookup(d))
        }
        val replacement = File.createTempFile("receipt", ".tmp", dir)
        try {
            write(replacement, record)
            Files.move(replacement.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            syncDir()
        } finally {
            replacement.delete()
        }
        return result.put("receipt", lookup(d))
    }
}
