package com.touchlink.android.wechat

import android.graphics.Bitmap
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Navigation hint only. Never grants send permission or replaces verified_send_chat,
 * the final input/recipient checks, or the post-send bubble check.
 */
internal class InPlaceReply(
    private val session: VerifiedContactSession,
    private val epoch: Long,
    private val readAt: Long,
    private val tailDigest: String,
    private val screenDigest: String,
) {
    fun matches(contact: VerifiedContactSession?, currentEpoch: Long, now: Long, serverDigest: String?): Boolean =
        now - readAt in 0L..30_000L && epoch == currentEpoch &&
            contact != null && contact.role == ContactVerificationRole.CUSTOMER &&
            contact.cloneSlot == "primary" && contact.androidUserId == 0 &&
            contact.displayTitle == session.displayTitle && contact.verificationId.isNotBlank() &&
            VerifiedSendOcrPolicy.sameSession(session, contact) &&
            tailDigest.isNotBlank() && tailDigest == serverDigest && screenDigest.isNotBlank()

    fun unchanged(digest: String?) = screenDigest.isNotBlank() && screenDigest == digest

    companion object {
        // A vault record deliberately has no live window. Only an already
        // active session observed in the focused window permits a single read.
        fun canReadOpenContact(
            stored: VerifiedContactSession, active: VerifiedContactSession?, focusedId: Int?,
        ): Boolean = active != null && focusedId != null && focusedId > 0 && active.windowId == focusedId &&
            stored.role == ContactVerificationRole.CUSTOMER && stored.displayTitle == active.displayTitle &&
            stored.cloneSlot == "primary" && active.cloneSlot == "primary" &&
            stored.androidUserId == 0 && active.androidUserId == 0 &&
            (stored.windowId == -1 || stored.windowId == focusedId) &&
            VerifiedSendOcrPolicy.sameSession(stored.copy(windowId = focusedId), active)

        fun isFreshCustomerAck(ack: JSONObject?, contact: VerifiedContactSession): Boolean =
            ack != null && ack.opt("ok") == true && ack.opt("accepted") == true &&
                ack.opt("deduplicated") == false && ack.opt("auto_reply_allowed") == true &&
                ack.opt("human_takeover") == false && ack.opt("collect_only") == false &&
                ack.opt("role") == "customer" && ack.opt("customer_ref") == "stable:${contact.stableContactId}" &&
                ack.opt("subscription_id") == contact.subscriptionId &&
                ack.opt("binding_version") == contact.bindingVersion && contact.bindingVersion != null

        // Only a digest survives a read. Compare every pixel, including the title,
        // last bubble and input bar, since WeChat can reuse one window for many chats.
        fun fingerprint(bitmap: Bitmap): String = fingerprint(bitmap.width, bitmap.height) { pixels, y, h ->
            bitmap.getPixels(pixels, 0, bitmap.width, 0, y, bitmap.width, h)
        }

        internal fun fingerprint(w: Int, height: Int, read: (IntArray, Int, Int) -> Unit): String {
            val rows = 32
            val pixels = IntArray(w * rows)
            val bytes = ByteBuffer.allocate(pixels.size * 4)
            val ints = bytes.asIntBuffer()
            val md = MessageDigest.getInstance("SHA-256")
            md.update(ByteBuffer.allocate(8).putInt(w).putInt(height).array())
            for (y in 0 until height step rows) {
                val h = minOf(rows, height - y)
                read(pixels, y, h)
                ints.position(0)
                ints.put(pixels, 0, w * h)
                md.update(bytes.array(), 0, w * h * 4)
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
