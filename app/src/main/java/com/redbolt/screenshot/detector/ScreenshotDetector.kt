package com.redbolt.screenshot.detector

import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import com.redbolt.screenshot.handler.ScreenshotActions
import com.redbolt.screenshot.handler.ScreenshotPreferences
import java.util.concurrent.Executors

/** Debounce notifications, but scan all newly-added screenshots, not just the newest media row. */
class ScreenshotDetector(
    private val context: Context,
    private val onScreenshot: (Uri) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val preferences = ScreenshotPreferences(context)
    private val seen = LinkedHashSet<Uri>()
    private var startedAt = 0L
    @Volatile private var running = false
    private val checkRunnable = Runnable {
        if (running) worker.execute { scan() }
    }
    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            main.removeCallbacks(checkRunnable)
            main.postDelayed(checkRunnable, preferences.detectionDelayMs)
        }
    }

    fun start() {
        if (running) return
        startedAt = System.currentTimeMillis() / 1000
        running = true
        try {
            context.contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer)
        } catch (_: SecurityException) { running = false }
    }

    fun stop() {
        running = false
        main.removeCallbacks(checkRunnable)
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
        worker.shutdownNow()
    }

    private fun scan() {
        val media = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME,
            if (android.os.Build.VERSION.SDK_INT >= 29) MediaStore.Images.Media.RELATIVE_PATH else "_data", MediaStore.Images.Media.DATE_ADDED)
        val since = maxOf(startedAt, System.currentTimeMillis() / 1000 - 30)
        val detected = mutableListOf<Uri>()
        try {
            context.contentResolver.query(media, projection,
                if (android.os.Build.VERSION.SDK_INT >= 29) "${MediaStore.Images.Media.DATE_ADDED} >= ? AND ${MediaStore.Images.Media.IS_PENDING} = 0" else "${MediaStore.Images.Media.DATE_ADDED} >= ?",
                arrayOf(since.toString()), "${MediaStore.Images.Media.DATE_ADDED} ASC, ${MediaStore.Images.Media._ID} ASC")?.use { cursor ->
                while (cursor.moveToNext() && running) {
                    if (!ScreenshotActions.isScreenshot(cursor.getString(1), cursor.getString(2))) continue
                    val uri = ContentUris.withAppendedId(media, cursor.getLong(0))
                    if (uri in seen || preferences.isSaved(uri.toString())) continue
                    seen.add(uri)
                    detected.add(uri)
                }
            }
        } catch (_: SecurityException) { return } catch (_: IllegalArgumentException) { return }
        while (seen.size > 512) seen.remove(seen.first())
        if (detected.isNotEmpty()) main.post {
            if (running) detected.forEach(onScreenshot)
        }
    }
}
