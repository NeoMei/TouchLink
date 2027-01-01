package com.touchlink.android.wechat

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Base64

internal class AttachmentStore(private val context: Context, val id: String, meta: JSONObject) {
    val kind = meta.getString("kind")
    val original = meta.getBoolean("original")
    val hash = meta.getString("sha256")
    private val mime = meta.getString("mime")
    private val size = meta.getInt("size")
    private val file = File(context.cacheDir, "tl-media-$id")
    val folder = "TL" + id.take(12)
    val display = meta.getString("name")
    var samples = intArrayOf()
    var ratio = 1f
    private var uri: Uri? = null
    private var received = 0

    init {
        require(AttachmentPolicy.token.matches(id) && AttachmentPolicy.digest.matches(hash))
        require(AttachmentPolicy.valid(meta.getString("name"), mime, kind, original, size))
    }

    fun append(p: JSONObject): Int {
        require(p.getInt("offset") == received && uri == null)
        val encoded = p.getString("data")
        require(encoded.length in 1..262144)
        val bytes = Base64.getDecoder().decode(encoded)
        require(bytes.isNotEmpty() && received + bytes.size <= size)
        if (received == 0) require(file.createNewFile())
        file.appendBytes(bytes)
        received += bytes.size
        return received
    }

    private fun getPreview(): Bitmap {
        if (kind == "video") {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(file.absolutePath)
                val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val duration = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                require(w in 1..4096 && h in 1..4096 && duration in 1..300_000)
                return requireNotNull(r.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 640, 640))
            } finally { r.release() }
        }
        // ImageDecoder applies the encoded EXIF rotation and mirror before returning the
        // preview. The original file is still streamed byte-for-byte into MediaStore.
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            require(info.mimeType == mime && !info.isAnimated)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE // required for getPixel()
            decoder.setTargetSampleSize(AttachmentPolicy.previewSampleSize(info.size.width, info.size.height))
        }
    }

    fun publish() {
        require(received == size && file.length() == size.toLong() && uri == null)
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        require(md.digest().joinToString("") { "%02x".format(it) } == hash)
        if (kind != "file") {
            val b = getPreview()
            try {
                samples = sample(b, Rect(0, 0, b.width, b.height))
                ratio = b.width.toFloat() / b.height
                require(AttachmentPolicy.matches(samples, samples))
            } finally { b.recycle() }
        }
        val (table, dir) = when (kind) {
            "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_PICTURES
            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_MOVIES
            else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_DOWNLOADS
        }
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, display)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$dir/$folder/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val entry = requireNotNull(resolver.insert(table, cv))
        uri = entry
        check(registry(context).edit().putLong(entry.toString(), System.currentTimeMillis() + TTL).commit())
        requireNotNull(resolver.openOutputStream(entry)).use { out -> file.inputStream().use { it.copyTo(out) } }
        // Verify the published row before making it visible to any picker.
        md.reset()
        requireNotNull(resolver.openInputStream(entry)).use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        require(md.digest().joinToString("") { "%02x".format(it) } == hash)
        cv.clear()
        cv.put(MediaStore.MediaColumns.IS_PENDING, 0)
        check(resolver.update(entry, cv, null, null) == 1)
        file.delete()
    }

    fun cleanup(afterTap: Boolean) {
        file.delete()
        val entry = uri ?: return
        if (!afterTap) remove(context, entry)
    }

    companion object {
        private const val TTL = 15 * 60_000L
        private fun registry(ctx: Context) = ctx.getSharedPreferences("outbound_media", Context.MODE_PRIVATE)
        private fun remove(ctx: Context, entry: Uri) {
            runCatching {
                ctx.contentResolver.delete(entry, null, null)
                registry(ctx).edit().remove(entry.toString()).apply()
            }
        }

        suspend fun reap(ctx: Context) = withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            for ((key, expires) in registry(ctx).all) {
                if (expires is Long && expires <= now) remove(ctx, Uri.parse(key))
            }
            ctx.cacheDir.listFiles()?.filter {
                it.name.matches(Regex("tl-media-[a-f0-9]{32}")) && now - it.lastModified() > TTL
            }?.forEach { it.delete() }
        }

        fun sample(b: Bitmap, rect: Rect): IntArray {
            if (rect.left < 0 || rect.top < 0 || rect.right > b.width || rect.bottom > b.height ||
                rect.width() < 16 || rect.height() < 16) return intArrayOf()
            return IntArray(256) { i ->
                b.getPixel(rect.left + (2 * (i % 16) + 1) * rect.width() / 32,
                    rect.top + (2 * (i / 16) + 1) * rect.height() / 32)
            }
        }
    }
}
