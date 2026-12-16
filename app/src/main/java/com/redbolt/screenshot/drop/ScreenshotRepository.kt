package com.redbolt.screenshot.drop

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class ScreenshotItem(
    val id: String,
    val originalPath: String,
    val thumbnailPath: String,
    val mimeType: String,
    val createdAt: Long,
) {
    val originalFile: File get() = File(originalPath)
    val thumbnailFile: File get() = File(thumbnailPath)
    fun contentUri(context: Context): Uri = FileProvider.getUriForFile(context, "${context.packageName}.files", originalFile)
}

object ScreenshotStackLimit {
    fun apply(items: List<ScreenshotItem>, requestedLimit: Int): List<ScreenshotItem> =
        items.sortedBy(ScreenshotItem::createdAt).takeLast(requestedLimit.coerceIn(1, ScreenshotRepository.MAX_ITEMS))
}

/** Local-only durable screenshot storage. Originals are copied before the source URI can expire. */
class ScreenshotRepository(context: Context) : ScreenshotStack {
    private val app = context.applicationContext
    private val resolver: ContentResolver = app.contentResolver
    private val root = File(app.filesDir, "screenshot-stack")
    private val originals = File(root, "originals")
    private val thumbnails = File(root, "thumbnails")
    private val manifest = File(root, "items.json")

    private val lock = locks.computeIfAbsent(root.absolutePath) { ReentrantLock() }

    override fun items(): List<ScreenshotItem> = lock.withLock {
        val saved = readManifest()
        val available = saved.filter { it.originalFile.isFile && it.thumbnailFile.isFile }
        if (available.size != saved.size) writeManifest(available)
        available
    }

    fun all(): List<ScreenshotItem> = items()

    fun trimToLimit(maxItems: Int): List<ScreenshotItem> = lock.withLock {
        val saved = readManifest()
        val bounded = ScreenshotStackLimit.apply(saved, maxItems)
        val keep = bounded.map(ScreenshotItem::id).toSet()
        writeManifest(bounded)
        saved.filter { it.id !in keep }.forEach(::retainOriginalWithoutThumbnail)
        pruneRetainedIfNeeded()
        bounded
    }

    override fun capture(uri: Uri, maxItems: Int): List<ScreenshotItem> = add(uri, maxItems)

    fun add(uri: Uri, maxItems: Int = DEFAULT_LIMIT): List<ScreenshotItem> = lock.withLock {
        root.mkdirs(); originals.mkdirs(); thumbnails.mkdirs()
        val id = UUID.randomUUID().toString()
        val mime = resolver.getType(uri)?.takeIf { it.startsWith("image/") } ?: "image/png"
        val original = File(originals, "$id${extensionFor(mime)}")
        try {
            resolver.openInputStream(uri)?.use { input -> original.outputStream().buffered().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var written = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    written += count
                    if (written > MAX_SINGLE_IMAGE_BYTES) throw IllegalArgumentException("Screenshot exceeds the local storage limit")
                    output.write(buffer, 0, count)
                }
            } }
                ?: throw IllegalStateException("Screenshot source could not be opened")
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(original.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalArgumentException("Screenshot is not a readable image")
            val thumb = File(thumbnails, "$id.jpg")
            val sample = sampleSize(bounds.outWidth, bounds.outHeight, THUMB_EDGE)
            val bitmap = BitmapFactory.decodeFile(original.path, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: throw IllegalArgumentException("Screenshot thumbnail could not be decoded")
            try {
                FileOutputStream(thumb).use {
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 78, it)) throw IllegalStateException("Thumbnail encoding failed")
                }
            } finally { bitmap.recycle() }
            val current = readManifest().toMutableList()
            current += ScreenshotItem(id, original.path, thumb.path, mime, System.currentTimeMillis())
            var bounded = ScreenshotStackLimit.apply(current, maxItems)
            val keep = bounded.map { it.id }.toSet()
            writeManifest(bounded)
            current.filter { it.id !in keep }.forEach(::retainOriginalWithoutThumbnail)
            pruneRetainedIfNeeded()
            while (bounded.size > 1 && totalStoredBytes() > MAX_TOTAL_BYTES) {
                bounded.firstOrNull()?.let(::retainOriginalWithoutThumbnail)
                bounded = bounded.drop(1)
                writeManifest(bounded)
                pruneRetainedIfNeeded()
            }
            bounded
        } catch (error: Throwable) {
            original.delete()
            File(thumbnails, "$id.jpg").delete()
            throw error
        }
    }

    override fun removeFromStack(id: String, deleteOriginal: Boolean): Boolean = remove(id, deleteOriginal)

    fun remove(id: String, deleteOriginal: Boolean = false): Boolean = lock.withLock {
        val before = readManifest()
        val removed = before.firstOrNull { it.id == id } ?: return@withLock false
        writeManifest(before.filterNot { it.id == id })
        removed.thumbnailFile.delete()
        if (deleteOriginal) removed.originalFile.delete()
        pruneRetainedIfNeeded()
        true
    }

    fun clear() = lock.withLock {
        root.deleteRecursively()
    }

    private fun readManifest(): List<ScreenshotItem> = runCatching {
        if (!manifest.isFile) return emptyList()
        val array = JSONArray(manifest.readText())
        (0 until array.length()).mapNotNull { index ->
            val obj = array.optJSONObject(index) ?: return@mapNotNull null
            runCatching {
                ScreenshotItem(
                    obj.getString("id"), obj.getString("original"), obj.getString("thumbnail"),
                    obj.optString("mime", "image/png"), obj.getLong("createdAt"),
                )
            }.getOrNull()
        }.sortedBy { it.createdAt }
    }.getOrDefault(emptyList())

    private fun writeManifest(items: List<ScreenshotItem>) {
        root.mkdirs()
        val array = JSONArray()
        items.forEach { item ->
            array.put(JSONObject().put("id", item.id).put("original", item.originalPath)
                .put("thumbnail", item.thumbnailPath).put("mime", item.mimeType).put("createdAt", item.createdAt))
        }
        val temp = File(root, "items.json.tmp")
        temp.writeText(array.toString())
        try {
            java.nio.file.Files.move(
                temp.toPath(), manifest.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            if (manifest.exists() && !manifest.delete()) throw IllegalStateException("Could not replace screenshot index")
            if (!temp.renameTo(manifest)) throw IllegalStateException("Could not save screenshot index")
        }
    }

    /** Keep the original in place so outstanding FileProvider URI grants remain valid. */
    private fun retainOriginalWithoutThumbnail(item: ScreenshotItem) {
        item.thumbnailFile.delete()
    }

    private fun totalStoredBytes(): Long = originals.listFiles().orEmpty()
        .filter(File::isFile).sumOf(File::length)

    private fun pruneRetainedIfNeeded() {
        var excess = totalStoredBytes() - MAX_TOTAL_BYTES
        if (excess <= 0) return
        val active = readManifest().mapTo(mutableSetOf()) { it.originalPath }
        originals.listFiles().orEmpty().filter { it.isFile && it.absolutePath !in active }
            .sortedBy(File::lastModified).forEach { file ->
            if (excess <= 0) return
            val size = file.length()
            file.delete()
            excess -= size
        }
    }

    private fun extensionFor(mime: String): String = when (mime.lowercase()) {
        "image/jpeg", "image/jpg" -> ".jpg"
        "image/webp" -> ".webp"
        "image/heic", "image/heif" -> ".heic"
        else -> ".png"
    }

    private fun sampleSize(width: Int, height: Int, edge: Int): Int {
        var sample = 1
        while (width / sample > edge * 2 || height / sample > edge * 2) sample *= 2
        return sample
    }

    companion object {
        private val locks = ConcurrentHashMap<String, ReentrantLock>()
        const val DEFAULT_LIMIT = 10
        const val MAX_ITEMS = 100
        private const val THUMB_EDGE = 360
        private const val MAX_SINGLE_IMAGE_BYTES = 64L * 1024L * 1024L
        private const val MAX_TOTAL_BYTES = 512L * 1024L * 1024L
    }
}
