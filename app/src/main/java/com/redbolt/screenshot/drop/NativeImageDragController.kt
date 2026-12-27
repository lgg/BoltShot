package com.redbolt.screenshot.drop

import android.content.ClipData
import android.content.ClipDescription
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.DragEvent
import android.view.View
import android.view.HapticFeedbackConstants

/** The actual native thumbnail view owns the listener and starts global URI drag.
 * A false start is safe to track manually; an ended/ambiguous drag is never retried. */
class NativeImageDragController : DragController {
    private var sourceView: View? = null
    private var finish: ((Boolean) -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    private val watchdog = Runnable { cancel() }
    private val detach = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) { if (sourceView === v) cancel() }
    }

    override fun start(view: View, image: Uri, mimeType: String, preview: android.graphics.Bitmap?, onFinished: (Boolean) -> Unit): Boolean {
        if (sourceView != null || !view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return false
        DropVerificationState.clearAll()
        TargetAccessRegistry.active?.beginNativeDrag()
        val type = mimeType.takeIf { it.startsWith("image/") } ?: "image/png"
        val clip = ClipData(ClipDescription("BoltShot screenshot", arrayOf(type)), ClipData.Item(image))
        sourceView = view
        finish = onFinished
        view.addOnAttachStateChangeListener(detach)
        view.setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> true
                DragEvent.ACTION_DRAG_ENTERED, DragEvent.ACTION_DRAG_LOCATION, DragEvent.ACTION_DRAG_EXITED -> true
                DragEvent.ACTION_DROP -> false // Dropping back onto BoltShot does not attach an image.
                DragEvent.ACTION_DRAG_ENDED -> {
                    complete(event.result)
                    true
                }
                else -> false
            }
        }
        val flags = View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ
        val shadow = if (preview != null) ThumbnailShadow(view, preview) else View.DragShadowBuilder(view)
        val started = try { view.startDragAndDrop(clip, shadow, null, flags) } catch (error: Exception) {
            // An exception is not proof that the OS did not start a drag; do not allow fallback.
            detachSource()
            runCatching { view.cancelDragAndDrop() }
            TargetAccessRegistry.active?.clearLastDragTarget()
            throw error
        }
        if (!started) {
            detachSource()
            TargetAccessRegistry.active?.clearLastDragTarget()
        } else {
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            // Release the operation even if an OEM loses the end event. Never paste from this path.
            if (sourceView === view) main.postDelayed(watchdog, 60_000L)
        }
        return started
    }

    private fun detachSource(): Pair<View, ((Boolean) -> Unit)?>? {
        val source = sourceView ?: return null
        val callback = finish
        sourceView = null
        finish = null
        main.removeCallbacks(watchdog)
        source.setOnDragListener(null)
        source.removeOnAttachStateChangeListener(detach)
        return source to callback
    }

    private fun complete(accepted: Boolean) {
        detachSource()?.second?.invoke(accepted)
    }

    private class ThumbnailShadow(view: View, private val bitmap: android.graphics.Bitmap) : View.DragShadowBuilder(view) {
        private val edge = (112 * view.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        private val width = (edge * bitmap.width.toFloat() / maxOf(bitmap.width, bitmap.height)).toInt().coerceAtLeast(1)
        private val height = (edge * bitmap.height.toFloat() / maxOf(bitmap.width, bitmap.height)).toInt().coerceAtLeast(1)
        private val bounds = android.graphics.Rect(0, 0, width, height)
        private val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        override fun onProvideShadowMetrics(size: android.graphics.Point, touch: android.graphics.Point) {
            size.set(width, height); touch.set(width / 2, height / 2)
        }
        override fun onDrawShadow(canvas: android.graphics.Canvas) {
            canvas.drawBitmap(bitmap, null, bounds, paint)
        }
    }

    override fun cancel() {
        val (source, callback) = detachSource() ?: return
        runCatching { source.cancelDragAndDrop() }
        TargetAccessRegistry.active?.clearLastDragTarget()
        callback?.invoke(false)
    }
}
