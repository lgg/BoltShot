package com.redbolt.screenshot.handler

import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.redbolt.screenshot.ScreenshotPromptActivity

object ScreenshotActions {
    fun copyToClipboard(context: Context, uri: Uri): Boolean {
        val resolver = context.contentResolver
        val clip = runCatching { ClipData.newUri(resolver, "Screenshot", uri) }.getOrElse { return false }
        val clipboard = ContextCompat.getSystemService(context, android.content.ClipboardManager::class.java)
            ?: return false
        return runCatching { clipboard.setPrimaryClip(clip); true }.getOrDefault(false)
    }

    fun copyAndSave(context: Context, uri: Uri) {
        if (!copyToClipboard(context, uri)) {
            Toast.makeText(context, "Could not copy screenshot", Toast.LENGTH_SHORT).show()
            return
        }
        markHandled(context, uri)
        Toast.makeText(context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
    }

    fun dismissScreenshot(context: Context, uri: Uri) {
        markHandled(context, uri)
    }

    fun launchShareAndDelete(context: Context, uri: Uri) {
        launchShareFlow(context, uri, deleteAfterShare = true)
    }

    fun launchShareAndSave(context: Context, uri: Uri) {
        launchShareFlow(context, uri, deleteAfterShare = false)
    }

    private fun launchShareFlow(context: Context, uri: Uri, deleteAfterShare: Boolean) {
        val intent = Intent(context, ScreenshotPromptActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
            putExtra(ScreenshotPromptActivity.EXTRA_URI, uri.toString())
            putExtra(ScreenshotPromptActivity.EXTRA_SHARE_FLOW, deleteAfterShare)
        }
        runCatching { context.startActivity(intent) }.onFailure {
            Toast.makeText(context, "Could not open share chooser; original kept", Toast.LENGTH_SHORT).show()
        }
    }

    fun onShareCompleted(context: Context, uri: Uri, deleteAfterShare: Boolean) {
        acknowledgeScreenshot(context, uri)
        if (deleteAfterShare) {
            // A chooser selection is not evidence that a share succeeded; require explicit deletion confirmation.
            ScreenshotNotifier.showShareDeleteConfirmation(context, uri)
            return
        }
        Toast.makeText(context, "Share target selected; original kept", Toast.LENGTH_SHORT).show()
    }

    fun buildShareChooserIntent(
        context: Context,
        uri: Uri,
        deleteAfterShare: Boolean,
    ): Intent {
        // Give the receiver an independent private copy so deleting the MediaStore original cannot invalidate it.
        val retained = com.redbolt.screenshot.drop.ScreenshotRepository(context).retainForTransfer(uri)
        val share = Intent(Intent.ACTION_SEND).apply {
            type = context.contentResolver.getType(retained) ?: "image/*"
            putExtra(Intent.EXTRA_STREAM, retained)
            clipData = ClipData.newUri(context.contentResolver, "Screenshot", retained)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val callback = Intent(context, com.redbolt.screenshot.receiver.ScreenshotActionReceiver::class.java).apply {
            action = com.redbolt.screenshot.receiver.ScreenshotActionReceiver.ACTION_SHARE_SELECTED
            data = uri
            putExtra(com.redbolt.screenshot.receiver.ScreenshotActionReceiver.EXTRA_URI, uri.toString())
            putExtra("delete_after_share", deleteAfterShare)
        }
        // The system fills in the chosen component; the explicit private receiver cannot be called externally.
        val pending = android.app.PendingIntent.getBroadcast(context, (uri.toString() + deleteAfterShare).hashCode(), callback,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_ONE_SHOT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) android.app.PendingIntent.FLAG_MUTABLE else 0))
        return Intent.createChooser(share, null, pending.intentSender)
    }

    fun acknowledgeScreenshot(context: Context, uri: Uri) {
        markHandled(context, uri)
    }

    fun launchDeleteConfirmation(
        context: Context,
        uri: Uri,
        cancelMessage: String = "Delete cancelled — screenshot copied to clipboard",
        successMessage: String = "Screenshot deleted",
        onConfirmation: ((android.content.IntentSender) -> Unit)? = null,
    ): Boolean {
        val sender = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { MediaStore.createDeleteRequest(context.contentResolver, listOf(uri)).intentSender }.getOrNull()
        } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            // Android 10 grants write access to this item; the activity must retry
            // the deletion after approval rather than interpreting consent as deletion.
            try {
                if (context.contentResolver.delete(uri, null, null) > 0) {
                    ScreenshotNotifier.cancelPrompt(context, uri)
                    Toast.makeText(context, successMessage, Toast.LENGTH_SHORT).show()
                    return false
                }
                null
            } catch (error: android.app.RecoverableSecurityException) {
                error.userAction.actionIntent.intentSender
            } catch (_: Exception) { null }
        } else null
        if (sender == null) {
            Toast.makeText(context, "Could not request deletion; original kept", Toast.LENGTH_SHORT).show()
            return false
        }
        if (onConfirmation != null) {
            return runCatching { onConfirmation(sender); true }.getOrElse {
                Toast.makeText(context, "Could not open deletion confirmation; original kept", Toast.LENGTH_SHORT).show()
                false
            }
        }
        val intent = Intent(context, ScreenshotPromptActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
            putExtra(ScreenshotPromptActivity.EXTRA_URI, uri.toString())
            putExtra(ScreenshotPromptActivity.EXTRA_DELETE_ONLY, true)
            putExtra(ScreenshotPromptActivity.EXTRA_DELETE_INTENT, sender)
            putExtra(ScreenshotPromptActivity.EXTRA_DELETE_CANCEL_MESSAGE, cancelMessage)
            putExtra(ScreenshotPromptActivity.EXTRA_DELETE_SUCCESS_MESSAGE, successMessage)
        }
        return runCatching { context.startActivity(intent); true }.getOrElse {
            Toast.makeText(context, "Could not open deletion confirmation; original kept", Toast.LENGTH_SHORT).show()
            false
        }
    }

    fun completePendingShareDelete(context: Context): Boolean {
        val prefs = ScreenshotPreferences(context)
        if (prefs.pendingShareDeleteUri == null) return false
        // Discard legacy scheduled operations on upgrade, never delete after unrelated launch.
        prefs.pendingShareDeleteUri = null
        return true
    }

    /** Returns true only if an explicit deletion confirmation is pending. */
    fun copyAndDelete(context: Context, uri: Uri, onConfirmation: ((android.content.IntentSender) -> Unit)? = null): Boolean {
        val retained = runCatching { com.redbolt.screenshot.drop.ScreenshotRepository(context).retainForTransfer(uri) }.getOrNull()
        if (retained == null || !copyToClipboard(context, retained)) {
            Toast.makeText(context, "Could not safely copy screenshot; original kept", Toast.LENGTH_SHORT).show()
            return false
        }
        markHandled(context, uri)
        if (deleteScreenshotSilently(context, uri)) {
            Toast.makeText(context, "Copied and deleted", Toast.LENGTH_SHORT).show()
            return false
        }
        return launchDeleteConfirmation(context, uri, successMessage = "Copied and deleted", onConfirmation = onConfirmation)
    }

    fun deleteScreenshotSilently(context: Context, uri: Uri): Boolean {
        val deleted = tryDirectDelete(context.contentResolver, uri)
        if (deleted) {
            ScreenshotNotifier.cancelPrompt(context, uri)
        }
        return deleted
    }

    fun deleteScreenshot(context: Context, uri: Uri) {
        if (deleteScreenshotSilently(context, uri)) {
            Toast.makeText(context, "Screenshot deleted", Toast.LENGTH_SHORT).show()
            return
        }
        requestDeleteWithSystemDialog(context, uri)
    }

    fun hasAllFilesAccess(context: Context): Boolean {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> Environment.isExternalStorageManager()
            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> false
            else -> ContextCompat.checkSelfPermission(context, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }

    fun openAllFilesAccessSettings(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val intent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }.onFailure {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    private fun requestDeleteWithSystemDialog(
        context: Context,
        uri: Uri,
        deleteOnlyMessage: String = "Delete cancelled — screenshot copied to clipboard",
        successMessage: String = "Screenshot deleted",
    ) {
        launchDeleteConfirmation(context, uri, cancelMessage = deleteOnlyMessage, successMessage = successMessage)
    }

    private fun tryDirectDelete(resolver: ContentResolver, uri: Uri): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            !Environment.isExternalStorageManager()
        ) {
            return false
        }
        return runCatching { resolver.delete(uri, null, null) }.getOrDefault(0) > 0
    }

    private fun markHandled(context: Context, uri: Uri) {
        ScreenshotPreferences(context).markSaved(uri.toString())
        ScreenshotNotifier.cancelPrompt(context, uri)
    }

    fun isScreenshot(displayName: String?, relativePath: String?): Boolean {
        val name = displayName.orEmpty().lowercase()
        val path = relativePath.orEmpty().lowercase()
        return name.contains("screenshot") ||
            path.contains("screenshot") ||
            path.contains("screen_shot") ||
            name.startsWith("scr_")
    }

    fun queryDisplayName(resolver: ContentResolver, uri: Uri): Pair<String?, String?> {
        resolver.query(
            uri,
            arrayOf(
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.RELATIVE_PATH,
            ),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                return cursor.getString(0) to cursor.getString(1)
            }
        }
        return null to null
    }


}
