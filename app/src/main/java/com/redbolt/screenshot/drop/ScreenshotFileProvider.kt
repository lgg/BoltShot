package com.redbolt.screenshot.drop

import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider

class ScreenshotFileProvider : FileProvider() {
    override fun getType(uri: Uri): String? {
        val extension = uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase()
        return when (extension) {
            "heic", "heif" -> "image/heic"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "avif" -> "image/avif"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension.orEmpty())
                ?: "application/octet-stream"
        }
    }
}
