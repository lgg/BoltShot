package com.redbolt.screenshot.service

import android.app.Service
import android.app.AppOpsManager
import android.os.Handler
import android.os.Looper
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
    private val main = Handler(Looper.getMainLooper())
    private var running = false
    private val overlayWatcher = AppOpsManager.OnOpChangedListener { op, pkg ->
        if (op == AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW && pkg == packageName) {
            main.post { if (running) syncStackVisibility() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        runCatching { getSystemService(AppOpsManager::class.java)?.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, packageName, overlayWatcher) }
        ScreenshotNotifier.ensureChannels(this)
        startForeground(
            ScreenshotNotifier.MONITOR_NOTIFICATION_ID,
            ScreenshotNotifier.buildMonitorNotification(this),
        )
        detector = ScreenshotDetector(this, ::onScreenshotDetected).also { it.start() }
        syncStackVisibility()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        syncStackVisibility(force = intent?.action == ACTION_SHOW_STACK)
        return Service.START_STICKY
    }

    private fun syncStackVisibility(force: Boolean = false) {
        val prefs = ScreenshotPreferences(this)
        if (!prefs.floatingPromptEnabled || !Settings.canDrawOverlays(this)) {
            ScreenshotOverlay.hide(this)
            return
        }
        if (!prefs.floatingStackEnabled) {
            if (ScreenshotOverlay.isStackShowing()) ScreenshotOverlay.hide(this)
            return
        }
        if (force || prefs.alwaysShowStack) ScreenshotOverlay.ensureStack(this, explicit = force)
    }

    override fun onDestroy() {
        running = false
        runCatching { getSystemService(AppOpsManager::class.java)?.stopWatchingMode(overlayWatcher) }
        main.removeCallbacksAndMessages(null)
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
            if (prefs.floatingPromptEnabled && Settings.canDrawOverlays(this)) {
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
        const val ACTION_SHOW_STACK = "com.redbolt.screenshot.SHOW_STACK"

        fun start(context: Context, showStack: Boolean = false) {
            val intent = Intent(context, ScreenshotMonitorService::class.java).apply {
                if (showStack) action = ACTION_SHOW_STACK
            }
            val permission = if (android.os.Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_IMAGES else android.Manifest.permission.READ_EXTERNAL_STORAGE
            if (ContextCompat.checkSelfPermission(context, permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenshotMonitorService::class.java))
        }
    }
}
