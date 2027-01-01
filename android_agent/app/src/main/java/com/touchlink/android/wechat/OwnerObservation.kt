package com.touchlink.android.wechat

import org.json.JSONObject
import java.util.UUID

/** A touch alone, text alone, or an already visible right bubble is never authorship evidence. */
internal object OwnerObservation {
    const val CAPABILITY = "wechat_owner_observation_v1"
    const val EVENT = "WECHAT_OWNER_OBSERVATION"

    data class Frame(
        val session: VerifiedContactSession,
        val window: Int,
        val draft: String,
        val outgoing: List<String>,
        val uptime: Long,
    )

    fun produce(before: Frame, clicked: Long, first: Frame, second: Frame, wall: Long): JSONObject? {
        val c = before.session
        if (c.role != ContactVerificationRole.CUSTOMER || c.androidUserId != 0 || c.cloneSlot != "primary" ||
            c.serverVerificationId.isBlank() || c.stableContactId.isBlank() || c.primaryWechatId.isBlank() ||
            c.primaryWechatId == c.stableContactId || c.subscriptionId.isBlank() || (c.bindingVersion ?: 0) <= 0 ||
            c.isLocalExpired(wall) || c.isServerReceiptExpired(wall) ||
            before.window < 0 || c.windowId != before.window ||
            clicked - before.uptime !in 0..1200 || first.uptime - clicked !in 100..2000 ||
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
            .put("basis", "touch_send_new_right_bubble")
    }
}
