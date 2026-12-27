package com.redbolt.screenshot.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView

/** Visual feedback for an explicitly tracked gesture; never receives touches or pastes by itself. */
internal class TrackedDragPreview(private val context: Context) {
    private val manager = context.getSystemService(WindowManager::class.java)
    private var image: ImageView? = null
    private var params: WindowManager.LayoutParams? = null

    fun show(bitmap: Bitmap?, x: Float, y: Float) {
        clear()
        if (bitmap == null || manager == null) return
        val edge = (96 * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val width = (edge * bitmap.width.toFloat() / maxOf(bitmap.width, bitmap.height)).toInt().coerceAtLeast(1)
        val height = (edge * bitmap.height.toFloat() / maxOf(bitmap.width, bitmap.height)).toInt().coerceAtLeast(1)
        val view = ImageView(context).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val layout = WindowManager.LayoutParams(width, height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            alpha = 0.6f
        }
        position(layout, x, y)
        if (runCatching { manager.addView(view, layout) }.isSuccess) {
            image = view; params = layout
        }
    }

    fun move(x: Float, y: Float) {
        val view = image ?: return
        val layout = params ?: return
        position(layout, x, y)
        runCatching { manager?.updateViewLayout(view, layout) }
    }

    private fun position(layout: WindowManager.LayoutParams, x: Float, y: Float) {
        layout.x = (x - layout.width / 2f).toInt().coerceAtLeast(0)
        layout.y = (y - layout.height - 8 * context.resources.displayMetrics.density).toInt().coerceAtLeast(0)
    }

    fun clear() {
        image?.let { runCatching { manager?.removeViewImmediate(it) } }
        image = null; params = null
    }
}
