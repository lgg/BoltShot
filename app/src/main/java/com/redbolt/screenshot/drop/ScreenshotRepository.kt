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
    val sourceUri: String? = null,
) {
    val originalFile: File get() = File(originalPath)
    val thumbnailFile: File get() = File(thumbnailPath)
    fun contentUri(context: Context): Uri = FileProvider.getUriForFile(context, "${context.packageName}.files", originalFile)
}

object ScreenshotStackLimit {
    fun apply(items: List<ScreenshotItem>, requestedLimit: Int): List<ScreenshotItem> =
        items.sortedBy(ScreenshotItem::createdAt).takeLast(requestedLimit.coerceIn(1, ScreenshotRepository.MAX_ITEMS))
}

/** Local-only durable screenshot storage. Index commits precede destructive cleanup. */
class ScreenshotRepository(context: Context) : ScreenshotStack {
    private val app = context.applicationContext
    private val resolver: ContentResolver = app.contentResolver
    private val root = File(app.filesDir, "screenshot-stack")
    private val originals = File(root, "originals")
    private val thumbnails = File(root, "thumbnails")
    private val manifest = android.util.AtomicFile(File(root, "items.json"))
    private val lock = locks.computeIfAbsent(root.absolutePath) { ReentrantLock() }

    override fun items(): List<ScreenshotItem> = lock.withLock {
        val saved = readManifest()
        val available = saved.filter { it.originalFile.isFile }
        if (available.size != saved.size) writeManifest(available)
        available
    }

    fun all(): List<ScreenshotItem> = items()

    /** Missing previews are regenerated lazily without discarding the original. */
    fun thumbnail(item: ScreenshotItem): Bitmap? = lock.withLock {
        if (!item.originalFile.isFile || readManifest().none { it.id == item.id }) return@withLock null
        if (!item.thumbnailFile.isFile) {
            runCatching { createThumbnail(item.originalFile, item.thumbnailFile) }.getOrElse { return@withLock null }
        }
        BitmapFactory.decodeFile(item.thumbnailPath)
    }

    fun trimToLimit(maxItems: Int): List<ScreenshotItem> = lock.withLock {
        val saved = readManifest()
        val bounded = ScreenshotStackLimit.apply(saved.filter { it.originalFile.isFile }, maxItems)
        writeManifest(bounded)
        val keep = bounded.map(ScreenshotItem::id).toSet()
        saved.filter { it.id !in keep }.forEach { it.thumbnailFile.delete() }
        bounded
    }

    override fun capture(uri: Uri, maxItems: Int): List<ScreenshotItem> = add(uri, maxItems)

    fun add(uri: Uri, maxItems: Int = DEFAULT_LIMIT): List<ScreenshotItem> = lock.withLock {
        val current = readManifest()
        // Recover idempotently if the process died after committing the index but before
        // updating the detector's separate capture ledger.
        if (current.any { it.sourceUri == uri.toString() && it.originalFile.isFile }) return@withLock trimToLimit(maxItems)
        val item = copyOriginal(uri).copy(sourceUri = uri.toString())
        try {
            createThumbnail(item.originalFile, item.thumbnailFile)
            val bounded = ScreenshotStackLimit.apply(current.filter { it.originalFile.isFile } + item, maxItems)
            ensureCapacity(current + item)
            writeManifest(bounded)
            val keep = bounded.map(ScreenshotItem::id).toSet()
            current.filter { it.id !in keep }.forEach { it.thumbnailFile.delete() }
            bounded
        } catch (error: Exception) {
            item.originalFile.delete()
            item.thumbnailFile.delete()
            throw error
        }
    }

    /** Independent copy for legacy copy-and-delete/share flows. */
    fun retainForTransfer(uri: Uri): Uri = lock.withLock {
        val active = readManifest()
        val item = copyOriginal(uri)
        try {
            ensureCapacity(active + item)
            item.contentUri(app)
        } catch (error: Exception) {
            item.originalFile.delete()
            throw error
        }
    }

    /** Update durable grace period before exporting a private URI; never touch unrelated providers. */
    fun protectUri(uri: Uri) = lock.withLock {
        if (uri.authority != "${app.packageName}.files") return@withLock
        val name = uri.lastPathSegment ?: return@withLock
        val file = File(originals, name)
        require(file.parentFile == originals && file.isFile) { "Screenshot unavailable" }
        check(file.setLastModified(System.currentTimeMillis())) { "Could not protect screenshot URI" }
    }

    override fun removeFromStack(id: String, deleteOriginal: Boolean): Boolean = remove(id, deleteOriginal)

    fun remove(id: String, deleteOriginal: Boolean = false): Boolean = lock.withLock {
        val before = readManifest()
        val removed = before.firstOrNull { it.id == id } ?: return@withLock false
        writeManifest(before.filterNot { it.id == id })
        removed.thumbnailFile.delete()
        // Even opt-in deletion must not immediately invalidate an exported URI.
        if (deleteOriginal && expired(removed.originalFile)) removed.originalFile.delete()
        true
    }

    fun clear() = lock.withLock { root.deleteRecursively() }

    private fun copyOriginal(uri: Uri): ScreenshotItem {
        root.mkdirs(); originals.mkdirs(); thumbnails.mkdirs()
        val id = UUID.randomUUID().toString()
        val temp = File(originals, "$id.part")
        var finalFile: File? = null
        try {
            resolver.openInputStream(uri)?.use { input ->
                temp.outputStream().buffered().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var written = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        written += count
                        require(written <= MAX_SINGLE_IMAGE_BYTES) { "Screenshot exceeds storage limit" }
                        output.write(buffer, 0, count)
                    }
                }
            } ?: error("Screenshot source could not be opened")
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(temp.path, bounds)
            require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Screenshot is not a readable image" }
            val mime = bounds.outMimeType?.lowercase() ?: error("Unknown image format")
            val extension = extensionFor(mime) ?: error("Unsupported image format")
            val original = File(originals, "$id$extension")
            check(temp.renameTo(original)) { "Could not store screenshot" }
            finalFile = original
            return ScreenshotItem(id, original.path, File(thumbnails, "$id.jpg").path, mime, System.currentTimeMillis())
        } catch (error: Exception) {
            temp.delete()
            finalFile?.delete()
            throw error
        }
    }

    private fun createThumbnail(original: File, thumb: File) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(original.path, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0)
        var sample = 1
        while (bounds.outWidth / sample > THUMB_EDGE * 2 || bounds.outHeight / sample > THUMB_EDGE * 2) sample *= 2
        val bitmap = BitmapFactory.decodeFile(original.path, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: error("Thumbnail could not be decoded")
        try {
            thumbnails.mkdirs()
            val atomic = android.util.AtomicFile(thumb)
            val stream = atomic.startWrite()
            try {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 78, stream)) { "Thumbnail encoding failed" }
                atomic.finishWrite(stream)
            } catch (error: Exception) {
                atomic.failWrite(stream)
                throw error
            }
        } finally { bitmap.recycle() }
    }

    private fun readManifest(): List<ScreenshotItem> {
        val bytes = try { manifest.readFully() } catch (error: java.io.FileNotFoundException) {
            if (!manifest.baseFile.exists()) return emptyList()
            throw error
        }
        // A damaged index is not equivalent to an empty one: never overwrite it on capture.
        val array = JSONArray(bytes.toString(Charsets.UTF_8))
        return (0 until array.length()).mapNotNull { index ->
            val obj = array.getJSONObject(index)
            val item = ScreenshotItem(obj.getString("id"), obj.getString("original"), obj.getString("thumbnail"),
                obj.getString("mime"), obj.getLong("createdAt"), obj.optString("sourceUri").takeIf { it.isNotBlank() && it != "null" })
            item.takeIf {
                it.originalFile.canonicalFile.parentFile == originals.canonicalFile &&
                    it.thumbnailFile.canonicalFile.parentFile == thumbnails.canonicalFile &&
                    it.mimeType.startsWith("image/")
            }
        }.distinctBy { it.id }.sortedBy { it.createdAt }
    }

    private fun writeManifest(items: List<ScreenshotItem>) {
        root.mkdirs()
        val array = JSONArray()
        items.forEach { item ->
            array.put(JSONObject().put("id", item.id).put("original", item.originalPath)
                .put("thumbnail", item.thumbnailPath).put("mime", item.mimeType).put("createdAt", item.createdAt)
                .apply { item.sourceUri?.let { put("sourceUri", it) } })
        }
        val stream = manifest.startWrite()
        try {
            stream.write(array.toString().toByteArray(Charsets.UTF_8))
            manifest.finishWrite(stream)
        } catch (error: Exception) {
            manifest.failWrite(stream)
            throw error
        }
    }

    private fun totalStoredBytes(): Long = originals.listFiles().orEmpty().filter(File::isFile).sumOf(File::length) +
        thumbnails.listFiles().orEmpty().filter(File::isFile).sumOf(File::length)

    private fun expired(file: File): Boolean = System.currentTimeMillis() - file.lastModified() > URI_GRACE_MS

    private fun ensureCapacity(active: List<ScreenshotItem>) {
        val activeOriginals = active.map { it.originalPath }.toSet()
        val activeThumbnails = active.map { it.thumbnailPath }.toSet()
        // The lock excludes concurrent thumbnail generation. Never prune an indexed
        // preview or a just-created preview before the manifest transaction commits.
        thumbnails.listFiles().orEmpty().filter {
            it.isFile && it.absolutePath.removeSuffix(".new").removeSuffix(".bak") !in activeThumbnails
        }.forEach { it.delete() }
        var excess = totalStoredBytes() - MAX_TOTAL_BYTES
        if (excess <= 0) return
        originals.listFiles().orEmpty().filter {
            it.isFile && it.absolutePath !in activeOriginals && expired(it)
        }.sortedBy(File::lastModified).forEach { file ->
            if (excess <= 0) return
            val bytes = file.length()
            if (file.delete()) excess -= bytes
        }
        check(excess <= 0) { "Screenshot storage full; clear old copies or try later" }
    }

    private fun extensionFor(mime: String): String? = when (mime) {
        "image/jpeg" -> ".jpg"
        "image/webp" -> ".webp"
        "image/heic", "image/heif" -> ".heic"
        "image/png" -> ".png"
        "image/gif" -> ".gif"
        "image/bmp" -> ".bmp"
        "image/avif" -> ".avif"
        else -> null
    }

    companion object {
        private val locks = ConcurrentHashMap<String, ReentrantLock>()
        const val DEFAULT_LIMIT = 10
        const val MAX_ITEMS = 100
        private const val THUMB_EDGE = 360
        private const val MAX_SINGLE_IMAGE_BYTES = 64L * 1024L * 1024L
        private const val MAX_TOTAL_BYTES = 512L * 1024L * 1024L
        private const val URI_GRACE_MS = 24L * 60L * 60L * 1000L
    }
}
