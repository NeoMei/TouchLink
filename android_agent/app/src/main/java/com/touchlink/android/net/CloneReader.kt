package com.touchlink.android.net

import android.content.Context
import android.content.pm.LauncherApps
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import com.touchlink.android.wechat.WeChatNotificationListenerService
import org.json.JSONObject

/** OEM evidence must include the OS owner of the focused window. Never infer it from the label. */
interface CloneWindowSource {
    fun current(userId: Int, uid: Int, serial: Long, operationId: String?, afterSeq: Long?): CloneWindow?
}

data class CloneWindow(
    val uid: Int, val serial: Long, val windowId: Int, val account: String,
    val loginGeneration: String, val listening: Boolean, val text: Boolean, val attachment: Boolean,
    val privateContact: String? = null, val receipt: CloneReceipt? = null,
    val latestSeq: Long = 0, val inbound: CloneInbound? = null,
)

data class CloneInbound(val seq: Long, val origin: String, val contact: String, val text: String, val live: Boolean)

data class CloneReceipt(val operationId: String, val contact: String, val kind: String, val platformId: String)

internal data class CloneInstallation(val user: Int, val uid: Int, val serial: Long)

internal class CloneReader(private val context: Context) :
    PassiveReader("wechat.cloneObservation", "passive_wechat_clone_v1") {
    private val source by lazy { platformSource(CloneWindowSource::class.java) }
    override fun available() = source != null

    override fun read(params: JSONObject): JSONObject? {
        require(WeChatNotificationListenerService.connected.value)
        val userId = params.sequence("systemUser")
        require(userId in 1L..21473L && Process.myUid() / 100000 == 0)
        val users = context.getSystemService(UserManager::class.java)
        val handle = users.userProfiles.single { it == UserHandle.getUserHandleForUid(userId.toInt() * 100000) && it != Process.myUserHandle() }
        require(users.isUserUnlocked(handle) && !users.isQuietModeEnabled(handle))
        val launcher = context.getSystemService(LauncherApps::class.java)
        val info = launcher.getApplicationInfo("com.tencent.mm", 0, handle)
        require(info.enabled && info.packageName == "com.tencent.mm" && UserHandle.getUserHandleForUid(info.uid) == handle)
        val install = CloneInstallation(userId.toInt(), info.uid, users.getSerialNumberForUser(handle))
        val window = source?.current(install.user, install.uid, install.serial,
            if (params.has("operationId")) params.requiredString("operationId") else null,
            if (params.has("afterSeq")) params.sequence("afterSeq") else null) ?: return null
        return evidence(params, install, window)
    }

    companion object {
        fun evidence(p: JSONObject, app: CloneInstallation, w: CloneWindow): JSONObject {
            require(p.requiredString("slot") == "clone" && p.requiredString("app") == "wechat")
            require(app.user > 0 && p.sequence("systemUser") == app.user.toLong() && app.uid / 100000 == app.user)
            require(w.uid == app.uid && w.serial == app.serial && w.serial > 0 && w.windowId > 0)
            require(w.account.isNotBlank() && w.loginGeneration.isNotBlank() && w.listening)
            val challenge = p.requiredString("challenge")
            val login = digest("clone:" + w.serial + ":" + w.uid + ":" + w.loginGeneration)
            val result = JSONObject().put("challenge", challenge)
                .put("observedDigest", digest("clone:" + challenge + ":" + w.account))
                .put("loginRef", login).put("systemUser", app.user).put("windowId", w.windowId)
                .put("text", w.text).put("attachment", w.attachment).put("listening", w.listening)
            val action = p.requiredString("action")
            result.put("latestSeq", w.latestSeq)
            if (action == "verify") return result
            require(p.requiredString("loginRef") == login)
            if (action == "pull") {
                val after = p.sequence("afterSeq")
                if (after == w.latestSeq) return result
                val item = requireNotNull(w.inbound)
                require(item.seq == after + 1 && item.seq <= w.latestSeq && item.contact.isNotBlank() &&
                    item.origin.isNotBlank() && item.text.isNotBlank() && item.text.length <= 4096)
                val stream = p.requiredString("streamId")
                return result.put("event", JSONObject().put("seq", item.seq).put("live", item.live)
                    .put("originDigest", digest(stream + ":origin:" + item.origin))
                    .put("targetRef", digest(stream + ":stable:" + item.contact)).put("text", item.text))
            }
            val contact = requireNotNull(w.privateContact).also { require(it.isNotBlank()) }
            val target = digest(p.requiredString("streamId") + ":stable:" + contact)
            result.put("targetRef", target)
            if (action == "inspect") return result
            require(p.requiredString("targetRef") == target)
            val kind = p.requiredString("kind")
            require(kind == "text" || kind == "attachment")
            if (action == "receipt") {
                val r = requireNotNull(w.receipt)
                require(r.contact == contact && r.operationId == p.requiredString("operationId") &&
                    r.kind == kind && r.platformId.isNotBlank())
                result.put("operationId", r.operationId).put("kind", r.kind)
                    .put("receiptDigest", digest(login + ":receipt:" + r.platformId))
            } else {
                require(action == "preflight" && if (kind == "text") w.text else w.attachment)
                result.put("kind", kind)
            }
            return result
        }
    }
}
