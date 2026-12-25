package com.redbolt.screenshot.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.redbolt.screenshot.accessibility.SystemPreviewDismissAccessibilityService
import com.redbolt.screenshot.detector.ScreenshotDetector
import com.redbolt.screenshot.handler.ScreenshotNotifier
import com.redbolt.screenshot.handler.ScreenshotPreferences
import com.redbolt.screenshot.handler.ScreenshotPromptLauncher
import com.redbolt.screenshot.overlay.ScreenshotOverlay
import android.provider.Settings

class ScreenshotMonitorService : LifecycleService() {
    private var detector: ScreenshotDetector? = null

    override fun onCreate() {
        super.onCreate()
        ScreenshotNotifier.ensureChannels(this)
        startForeground(
            ScreenshotNotifier.MONITOR_NOTIFICATION_ID,
            ScreenshotNotifier.buildMonitorNotification(this),
        )
        detector = ScreenshotDetector(this, ::onScreenshotDetected).also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return Service.START_STICKY
    }

    override fun onDestroy() {
        detector?.stop()
        detector = null
        ScreenshotOverlay.hide(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)

    private fun onScreenshotDetected(uri: Uri) {
        SystemPreviewDismissAccessibilityService.scheduleIfEnabled(this)
        val prefs = ScreenshotPreferences(this)
        if (prefs.floatingStackEnabled) {
            if (Settings.canDrawOverlays(this)) {
                ScreenshotPromptLauncher.show(this, uri)
                return
            }
            ScreenshotOverlay.captureStackOnly(this, uri, prefs.stackItemLimit)
            ScreenshotNotifier.showPrompt(this, uri)
            return
        }
        if (!prefs.showInstantPrompt) {
            ScreenshotNotifier.showPrompt(this, uri)
            return
        }
        ScreenshotPromptLauncher.show(this, uri)
    }

    companion object {
        fun start(context: Context) {
            val intent = Intent(context, ScreenshotMonitorService::class.java)
            val permission = if (android.os.Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_IMAGES else android.Manifest.permission.READ_EXTERNAL_STORAGE
            if (ContextCompat.checkSelfPermission(context, permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenshotMonitorService::class.java))
        }
    }
}
