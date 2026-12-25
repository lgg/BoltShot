package com.redbolt.screenshot.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.redbolt.screenshot.ScreenshotApplication
import com.redbolt.screenshot.handler.ScreenshotActions
import com.redbolt.screenshot.handler.ScreenshotNotifier
import com.redbolt.screenshot.service.ScreenshotMonitorService

class ScreenshotActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val uriString = intent.getStringExtra(EXTRA_URI) ?: return
        val uri = Uri.parse(uriString)
        when (intent.action) {
            ACTION_SHARE_SELECTED -> {
                // Only a system chooser selection, not a lifecycle transition, reaches this path.
                if (shareTargetSelected(intent)) {
                    ScreenshotActions.onShareCompleted(context, uri, intent.getBooleanExtra("delete_after_share", false))
                }
                return
            }
            ACTION_COPY_DELETE -> ScreenshotActions.copyAndDelete(context, uri)
            ACTION_COPY_SAVE -> ScreenshotActions.copyAndSave(context, uri)
            ACTION_DISMISS -> ScreenshotActions.dismissScreenshot(context, uri)
            ACTION_SHARE_DELETE -> {
                ScreenshotActions.launchShareAndDelete(context, uri)
                return
            }
            ACTION_SHARE_SAVE -> {
                ScreenshotActions.launchShareAndSave(context, uri)
                return
            }
        }
        ScreenshotNotifier.cancelPrompt(context, uri)
    }

    companion object {
        const val ACTION_SHARE_SELECTED = "com.redbolt.screenshot.SHARE_SELECTED"
        const val ACTION_COPY_DELETE = "com.redbolt.screenshot.COPY_DELETE"
        const val ACTION_COPY_SAVE = "com.redbolt.screenshot.COPY_SAVE"
        const val ACTION_DISMISS = "com.redbolt.screenshot.DISMISS"
        const val ACTION_SHARE_DELETE = "com.redbolt.screenshot.SHARE_DELETE"
        const val ACTION_SHARE_SAVE = "com.redbolt.screenshot.SHARE_SAVE"
        const val EXTRA_URI = "extra_uri"
    }
}

/** Both legacy and Android 15+ Sharesheet callbacks; copy/edit/unknown results are not selections. */
internal fun shareTargetSelected(intent: Intent): Boolean {
    if (android.os.Build.VERSION.SDK_INT >= 35) {
        val result = intent.getParcelableExtra(Intent.EXTRA_CHOOSER_RESULT, android.service.chooser.ChooserResult::class.java)
        if (result != null) {
            return result.type == android.service.chooser.ChooserResult.CHOOSER_RESULT_SELECTED_COMPONENT &&
                result.selectedComponent != null
        }
    }
    val component = if (android.os.Build.VERSION.SDK_INT >= 33) {
        intent.getParcelableExtra(Intent.EXTRA_CHOSEN_COMPONENT, android.content.ComponentName::class.java)
    } else {
        @Suppress("DEPRECATION")
        intent.getParcelableExtra<android.content.ComponentName>(Intent.EXTRA_CHOSEN_COMPONENT)
    }
    return component != null
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext as ScreenshotApplication
        if (app.preferences.isMonitorEnabled) {
            ScreenshotMonitorService.start(context)
        }
    }
}
