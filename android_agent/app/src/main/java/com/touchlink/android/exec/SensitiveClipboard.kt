package com.touchlink.android.exec

import android.app.Activity
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.os.Build
import android.os.PersistableBundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.UUID

/** Inspect only ownership metadata. Never read or save the user's clipboard contents. */
internal interface PasteClipboard {
    suspend fun canCheckOwnership(): Boolean = true
    suspend fun writeIfEmpty(label: String, text: String): Boolean
    suspend fun owns(label: String): Boolean
    suspend fun clearIfOwned(label: String)
}

internal class AndroidPasteClipboard(private val context: Context) : PasteClipboard {
    private val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    // On API 29+ a background service can write while hasPrimaryClip() silently returns
    // false for an occupied clipboard. Only proceed with independent evidence of read access.
    // An AccessibilityService with FLAG_INPUT_METHOD_EDITOR is not the default keyboard.
    private fun hasReadAccess(): Boolean {
        val keyguard = context.getSystemService(KeyguardManager::class.java) ?: return false
        if (keyguard.isDeviceLocked) return false
        if (context is Activity && context.hasWindowFocus()) return true
        if (context.checkSelfPermission("android.permission.READ_CLIPBOARD_IN_BACKGROUND") ==
            PackageManager.PERMISSION_GRANTED
        ) return true
        val ime = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        return ime != null && ComponentName.unflattenFromString(ime)?.packageName == context.packageName
    }

    override suspend fun canCheckOwnership(): Boolean = withContext(Dispatchers.Main) {
        try { hasReadAccess() } catch (_: SecurityException) { false }
    }

    private fun matches(label: String): Boolean {
        if (!hasReadAccess()) throw SecurityException("Clipboard ownership unavailable")
        return cm.primaryClipDescription?.label?.toString() == label
    }

    override suspend fun writeIfEmpty(label: String, text: String): Boolean = withContext(Dispatchers.Main) {
        if (!hasReadAccess() || cm.hasPrimaryClip()) return@withContext false
        val clip = ClipData.newPlainText(label, text)
        clip.description.extras = PersistableBundle().apply {
            val sensitive = if (Build.VERSION.SDK_INT >= 33) ClipDescription.EXTRA_IS_SENSITIVE
                else "android.content.extra.IS_SENSITIVE"
            putBoolean(sensitive, true)
        }
        cm.setPrimaryClip(clip)
        true
    }

    override suspend fun owns(label: String): Boolean = withContext(Dispatchers.Main) { matches(label) }

    override suspend fun clearIfOwned(label: String) = withContext(Dispatchers.Main) {
        if (matches(label)) cm.clearPrimaryClip()
    }
}

internal suspend inline fun <T> PasteClipboard.withTemporaryText(
    text: String,
    focusDelayMs: Long,
    paste: () -> T,
): T? {
    if (!canCheckOwnership()) return null
    val label = "touchlink-" + UUID.randomUUID()
    val cleaned: Boolean
    val result = try {
        if (!writeIfEmpty(label, text)) return null
        delay(focusDelayMs)
        if (!owns(label)) return null
        paste().also { delay(120L) }
    } catch (_: SecurityException) {
        return null
    } finally {
        // Also runs if cancelled between the Binder write and return from Dispatchers.Main.
        cleaned = withContext(NonCancellable) {
            runCatching {
                clearIfOwned(label)
                !owns(label)
            }.getOrDefault(false)
        }
    }
    return result.takeIf { cleaned }
}
