package com.redbolt.screenshot

import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.redbolt.screenshot.handler.ScreenshotActions
import com.redbolt.screenshot.handler.ScreenshotNotifier
import com.redbolt.screenshot.handler.ScreenshotPreferences
import com.redbolt.screenshot.ui.prompt.ScreenshotPromptContent
import com.redbolt.screenshot.ui.theme.BoltScreenshotTheme

class ScreenshotPromptActivity : ComponentActivity() {
    private val deleteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        val uri = pendingUri
        if (result.resultCode == RESULT_OK && uri != null) {
            val deleted = Build.VERSION.SDK_INT != Build.VERSION_CODES.Q ||
                ScreenshotActions.deleteScreenshotSilently(this, uri)
            if (deleted) {
                ScreenshotNotifier.cancelPrompt(this, uri)
                ScreenshotPreferences(this).pendingShareDeleteUri = null
            }
            val message = if (deleted) intent.getStringExtra(EXTRA_DELETE_SUCCESS_MESSAGE) ?: "Screenshot deleted"
                else "Could not delete screenshot; original kept"
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        } else if (uri != null) {
            val message = intent.getStringExtra(EXTRA_DELETE_CANCEL_MESSAGE)
                ?: "Delete cancelled — screenshot copied to clipboard"
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    private val shareLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        // Returning from chooser (including cancellation) is not evidence of a completed share.
        if (shareOnlyMode) finish()
    }

    private var pendingUri: Uri? = null
    private var shareOnlyMode = false
    private var copyOnlyPending = false
    private var deleteOnlyPending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_ALLOW_LOCK_WHILE_SCREEN_ON,
        )
        enableEdgeToEdge()

        val uriString = intent.getStringExtra(EXTRA_URI)
        if (uriString == null) {
            finish()
            return
        }
        val uri = Uri.parse(uriString)
        pendingUri = uri

        val deleteOnly = intent.getBooleanExtra(EXTRA_DELETE_ONLY, false)
        shareOnlyMode = intent.hasExtra(EXTRA_SHARE_FLOW)
        val deleteSender = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_DELETE_INTENT, IntentSender::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DELETE_INTENT)
        }
        if (deleteOnly) {
            if (savedInstanceState == null) {
                if (deleteSender != null) deleteLauncher.launch(IntentSenderRequest.Builder(deleteSender).build())
                else deleteOnlyPending = true
            }
            return
        }
        if (intent.hasExtra(EXTRA_COPY_FLOW)) {
            // Wait until the activity is resumed before touching the clipboard.
            // A recreated activity must never repeat an already-dispatched copy/delete.
            copyOnlyPending = savedInstanceState == null
            return
        }
        if (shareOnlyMode) {
            if (savedInstanceState == null) launchShareChooser(uri, intent.getBooleanExtra(EXTRA_SHARE_FLOW, true))
            return
        }

        setContent {
            val prefs = ScreenshotPreferences(this)
            BoltScreenshotTheme(themeId = prefs.themeId) {
                ScreenshotPromptContent(
                    uri = uri,
                    copyRowOnTop = prefs.copyRowOnTop,
                    tapOutsideToDismiss = prefs.tapOutsideToDismiss,
                    onCopyDelete = {
                        copyDeleteOrFinish(uri)
                    },
                    onCopySave = {
                        ScreenshotActions.copyAndSave(this, uri)
                        finish()
                    },
                    onShareAndDelete = {
                        launchShareChooser(uri, deleteAfterShare = true)
                    },
                    onShareAndSave = {
                        launchShareChooser(uri, deleteAfterShare = false)
                    },
                    onDismiss = { ScreenshotActions.dismissScreenshot(this, uri); finish() },
                )
            }
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        if (deleteOnlyPending) {
            deleteOnlyPending = false
            val uri = pendingUri ?: run { finish(); return }
            if (ScreenshotActions.deleteScreenshotSilently(this, uri)) {
                Toast.makeText(this, "Original deleted", Toast.LENGTH_SHORT).show()
                finish()
            } else if (!ScreenshotActions.launchDeleteConfirmation(this, uri,
                    cancelMessage = "Original kept", successMessage = "Original deleted",
                    onConfirmation = { deleteLauncher.launch(IntentSenderRequest.Builder(it).build()) })) finish()
            return
        }
        if (!copyOnlyPending) return
        copyOnlyPending = false
        val uri = pendingUri ?: run { finish(); return }
        if (intent.getBooleanExtra(EXTRA_COPY_FLOW, false)) copyDeleteOrFinish(uri)
        else {
            ScreenshotActions.copyAndSave(this, uri)
            finish()
        }
    }

    private fun copyDeleteOrFinish(uri: Uri) {
        val waiting = ScreenshotActions.copyAndDelete(this, uri) { sender ->
            intent.putExtra(EXTRA_DELETE_SUCCESS_MESSAGE, "Copied and deleted")
            intent.putExtra(EXTRA_DELETE_CANCEL_MESSAGE, "Delete cancelled — screenshot copied to clipboard")
            deleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
        }
        if (!waiting) finish()
    }

    private fun launchShareChooser(uri: Uri, deleteAfterShare: Boolean) {
        val chooser = runCatching { ScreenshotActions.buildShareChooserIntent(this, uri, deleteAfterShare) }.getOrElse {
            Toast.makeText(this, "Could not prepare image; original kept", Toast.LENGTH_SHORT).show()
            if (shareOnlyMode) finish()
            return
        }
        shareLauncher.launch(chooser)
    }

    companion object {

        const val EXTRA_URI = "extra_uri"
        const val EXTRA_DELETE_ONLY = "extra_delete_only"
        const val EXTRA_DELETE_INTENT = "extra_delete_intent"
        const val EXTRA_DELETE_CANCEL_MESSAGE = "extra_delete_cancel_message"
        const val EXTRA_DELETE_SUCCESS_MESSAGE = "extra_delete_success_message"
        const val EXTRA_SHARE_FLOW = "extra_share_flow"
        const val EXTRA_COPY_FLOW = "extra_copy_flow"
        const val EXTRA_SHARE_AND_DELETE = "extra_share_and_delete"
    }
}
