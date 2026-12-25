package com.redbolt.screenshot.drop

import android.content.ClipData
import android.content.ClipDescription
import android.net.Uri
import android.os.Build
import android.view.DragEvent
import android.view.View
import android.view.HapticFeedbackConstants

/** Starts a real Android global URI drag. ACTION_DRAG_ENDED is only OS-level acceptance, not proof
 * that the receiving app attached the image; callers must retain the stack item until verified. */
class NativeImageDragController : DragController {
    private var sourceView: View? = null
    private var finish: ((Boolean) -> Unit)? = null

    override fun start(view: View, image: Uri, mimeType: String, preview: android.graphics.Bitmap?, onFinished: (Boolean) -> Unit): Boolean {
        if (sourceView != null) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        DropVerificationState.clearAll()
        TargetAccessRegistry.active?.beginNativeDrag()
        val source = view.rootView ?: view
        val type = mimeType.takeIf { it.startsWith("image/") } ?: "image/png"
        val clip = ClipData(ClipDescription("BoltShot screenshot", arrayOf(type)), ClipData.Item(image))
        sourceView = source
        finish = onFinished
        source.setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED,
                DragEvent.ACTION_DRAG_LOCATION -> true
                // A drop back onto BoltShot is not a receiving-app attachment.
                DragEvent.ACTION_DROP -> false
                DragEvent.ACTION_DRAG_ENDED -> {
                    val callback = finish
                    source.setOnDragListener(null)
                    sourceView = null
                    finish = null
                    callback?.invoke(event.result)
                    true
                }
                else -> false
            }
        }
        val flags = View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val started = runCatching { view.startDragAndDrop(clip, if (preview != null) ThumbnailShadow(view, preview) else View.DragShadowBuilder(view), null, flags) }.getOrDefault(false)
        if (!started) {
            source.setOnDragListener(null)
            sourceView = null
            finish = null
            TargetAccessRegistry.active?.clearLastDragTarget()
        }
        return started
    }

    private class ThumbnailShadow(view: View, private val bitmap: android.graphics.Bitmap) : View.DragShadowBuilder(view) {
        private val edge = (112 * view.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        private val width = (edge * bitmap.width.toFloat() / maxOf(bitmap.width, bitmap.height)).toInt().coerceAtLeast(1)
        private val height = (edge * bitmap.height.toFloat() / maxOf(bitmap.width, bitmap.height)).toInt().coerceAtLeast(1)
        override fun onProvideShadowMetrics(size: android.graphics.Point, touch: android.graphics.Point) {
            size.set(width, height)
            touch.set(width / 2, height / 2)
        }
        override fun onDrawShadow(canvas: android.graphics.Canvas) {
            canvas.drawBitmap(bitmap, null, android.graphics.Rect(0, 0, width, height), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        }
    }

    override fun cancel() {
        val source = sourceView ?: return
        val callback = finish
        sourceView = null
        finish = null
        source.setOnDragListener(null)
        runCatching { source.cancelDragAndDrop() }
        TargetAccessRegistry.active?.clearLastDragTarget()
        callback?.invoke(false)
    }
}
