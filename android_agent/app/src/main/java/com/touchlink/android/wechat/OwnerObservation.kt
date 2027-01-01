package com.touchlink.android.wechat

import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.util.UUID

/** A touch alone, text alone, or an already visible right bubble is never authorship evidence. */
internal object OwnerObservation {
    const val CAPABILITY = "wechat_owner_observation_v1"
    const val EVENT = "WECHAT_OWNER_OBSERVATION"

    // Keep an immutable report in memory through transient transport failures.
    // Never synthesize another observation or release the hold without its ACK.
    suspend fun deliver(
        report: JSONObject,
        current: () -> Boolean,
        send: suspend (JSONObject) -> JSONObject,
        wait: suspend (Long) -> Unit = { delay(it) },
    ): Boolean {
        val raw = report.toString()
        val deadline = report.getLong("occurredMs") + 30_000L
        for (backoff in listOf(0L, 200L, 500L, 1000L, 2000L, 4000L, 8000L, 8000L)) {
            if (backoff > 0) wait(backoff)
            if (!current() || System.currentTimeMillis() > deadline) return false
            try {
                val result = send(JSONObject(raw))
                if (result.optBoolean("ok") && result.optLong("seq") > 0) return true
                if (result.optString("error_code") == "OWNER_EVIDENCE_UNAVAILABLE") return false
            } catch (e: CancellationException) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
            } catch (_: Exception) {
                // A lost response can follow a successful commit. Retry the original identity only.
            }
        }
        return false
    }

    data class Frame(
        val session: VerifiedContactSession,
        val window: Int,
        val draft: String,
        val outgoing: List<String>,
        val uptime: Long,
        val edited: Boolean = false,
    )

    // Ordinary taps do not emit TYPE_TOUCH_INTERACTION_START. An actual
    // focused editor change arms a short-lived snapshot, never a bubble alone.
    fun edit(frame: Frame?, window: Int, value: String, focused: Boolean, action: Int): Frame? =
        frame?.takeIf {
            action == 0 && focused && window == it.window && value.isNotBlank() &&
                value.length <= 4096 && it.draft == value
        }?.copy(edited = true)

    fun sendClick(before: Frame, clicked: Long, window: Int, label: String?, action: Int): Boolean =
        action == 0 && before.window == window && label in listOf("发送", "Send") &&
            currentDraft(before, clicked)

    private fun currentDraft(before: Frame, clicked: Long) =
        clicked - before.uptime in 0L..(if (before.edited) 15_000L else 1_200L)

    fun produce(before: Frame, clicked: Long, first: Frame, second: Frame, wall: Long): JSONObject? {
        val c = before.session
        if (c.role != ContactVerificationRole.CUSTOMER || c.androidUserId != 0 || c.cloneSlot != "primary" ||
            c.serverVerificationId.isBlank() || c.stableContactId.isBlank() || c.primaryWechatId.isBlank() ||
            c.primaryWechatId == c.stableContactId || c.subscriptionId.isBlank() || (c.bindingVersion ?: 0) <= 0 ||
            c.isLocalExpired(wall) || c.isServerReceiptExpired(wall) ||
            before.window < 0 || c.windowId != before.window ||
            !currentDraft(before, clicked) || first.uptime - clicked !in 100..2000 ||
            second.uptime - first.uptime !in 100..1500 ||
            before.draft.isBlank() || before.draft.length > 4096 ||
            listOf(first, second).any {
                it.session != c || it.window != before.window || it.draft.isNotEmpty() ||
                    it.outgoing != before.outgoing + before.draft
            }
        ) return null
        return JSONObject().put("subscriptionId", c.subscriptionId).put("bindingVersion", c.bindingVersion)
            .put("contact", c.serverVerificationId).put("stable", c.stableContactId)
            .put("loginDigest", DispatchJournal.sha(c.primaryWechatId))
            .put("nativeRef", UUID.randomUUID().toString().replace("-", ""))
            .put("text", before.draft).put("occurredMs", wall - (second.uptime - clicked))
            .put("basis", if (before.edited) "edit_send_new_right_bubble" else "touch_send_new_right_bubble")
    }
}

/** A provisional frame check must finish even when it never yields a report.
 * Only a confirmed report survives its frame check and requires a matching ACK. */
internal class OwnerHolds {
    private val pending = java.util.concurrent.ConcurrentHashMap<String, String>()
    fun holds(contact: String) = contact.isNotBlank() && pending.containsValue(contact)

    fun begin(contact: String): String =
        UUID.randomUUID().toString().also { pending[it] = contact }

    fun finish(attempt: String, native: String? = null) {
        val contact = pending[attempt] ?: return
        if (native != null) pending[native] = contact
        pending.remove(attempt, contact)
    }

    fun acknowledge(contact: String, native: String) {
        pending.remove(native, contact)
    }
}
