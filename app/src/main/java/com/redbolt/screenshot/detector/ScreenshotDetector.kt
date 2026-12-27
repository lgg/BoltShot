package com.redbolt.screenshot.detector

import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import com.redbolt.screenshot.handler.ScreenshotActions
import com.redbolt.screenshot.handler.ScreenshotPreferences
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * MediaStore is authoritative for screenshots from other apps. Some OEMs publish them late or send
 * observer notifications only to a concrete volume. Observe all image volumes and reconcile on a
 * bounded foreground-service poll, so a missing notification cannot require opening the editor.
 */
class ScreenshotDetector(
    private val context: Context,
    private val onScreenshot: (Uri) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val preferences = ScreenshotPreferences(context)
    private val seen = LinkedHashSet<Uri>()
    private val queued = AtomicBoolean(false)
    private var startedAt = 0L
    @Volatile private var running = false
    private var volumes: List<Uri> = emptyList()
    private val checkRunnable = Runnable { enqueueScan() }
    private val poll = object : Runnable {
        override fun run() {
            if (!running) return
            enqueueScan()
            main.postDelayed(this, POLL_INTERVAL_MS)
        }
    }
    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) = scheduleScan()
        override fun onChange(selfChange: Boolean, uri: Uri?) = scheduleScan()
    }

    private fun scheduleScan() {
        if (!running) return
        main.removeCallbacks(checkRunnable)
        main.postDelayed(checkRunnable, preferences.detectionDelayMs)
    }

    fun start() {
        if (running) return
        startedAt = System.currentTimeMillis() / 1000
        running = true
        volumes = imageVolumes()
        (volumes + MediaStore.Images.Media.EXTERNAL_CONTENT_URI).distinct().forEach { uri ->
            runCatching { context.contentResolver.registerContentObserver(uri, true, observer) }
        }
        main.post(poll)
    }

    fun stop() {
        running = false
        main.removeCallbacks(checkRunnable)
        main.removeCallbacks(poll)
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
        worker.shutdownNow()
    }

    private fun imageVolumes(): List<Uri> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        runCatching { MediaStore.getExternalVolumeNames(context).map { MediaStore.Images.Media.getContentUri(it) } }
            .getOrDefault(emptyList()).ifEmpty { listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI) }
    } else listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI)

    private fun enqueueScan() {
        if (!running || !queued.compareAndSet(false, true)) return
        runCatching {
            worker.execute {
                try { scan() } finally { queued.set(false) }
            }
        }.onFailure { queued.set(false) }
    }

    private fun scan() {
        val projection = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME,
            if (Build.VERSION.SDK_INT >= 29) MediaStore.Images.Media.RELATIVE_PATH else "_data",
            MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media.DATE_MODIFIED)
        val since = maxOf(startedAt - 1, System.currentTimeMillis() / 1000 - RECENT_SECONDS)
        val detected = mutableListOf<Pair<Long, Uri>>()
        val added = MediaStore.Images.Media.DATE_ADDED
        val modified = MediaStore.Images.Media.DATE_MODIFIED
        val dates = "($added >= ? OR $modified >= ?)"
        val selection = if (Build.VERSION.SDK_INT >= 29)
            "$dates AND ${MediaStore.Images.Media.IS_PENDING} = 0" else dates
        for (media in imageVolumes()) {
            if (!running) break
            try {
                context.contentResolver.query(media, projection, selection,
                    arrayOf(since.toString(), since.toString()), "$added ASC, ${MediaStore.Images.Media._ID} ASC")?.use { cursor ->
                    while (cursor.moveToNext() && running) {
                        if (!ScreenshotActions.isScreenshot(cursor.getString(1), cursor.getString(2))) continue
                        val uri = ContentUris.withAppendedId(media, cursor.getLong(0))
                        if (uri in seen || preferences.isSaved(uri.toString())) continue
                        // A pending/temporarily inaccessible file is not marked handled; the next poll can retry it.
                        val readable = runCatching {
                            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize != 0L } == true
                        }.getOrDefault(false)
                        if (!readable) continue
                        seen.add(uri)
                        detected.add(maxOf(cursor.getLong(3), cursor.getLong(4)) to uri)
                    }
                }
            } catch (_: SecurityException) { /* revoked/limited access */ }
              catch (_: IllegalArgumentException) { /* volume removed or provider unsupported */ }
        }
        while (seen.size > 512) seen.remove(seen.first())
        if (detected.isNotEmpty()) main.post {
            if (running) detected.sortedBy { it.first }.forEach { onScreenshot(it.second) }
        }
    }

    companion object {
        private const val POLL_INTERVAL_MS = 4_000L
        private const val RECENT_SECONDS = 120L
    }
}
