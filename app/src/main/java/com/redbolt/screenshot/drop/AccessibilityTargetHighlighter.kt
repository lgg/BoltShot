package com.redbolt.screenshot.drop

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.animation.ValueAnimator

/** Non-intercepting neutral outline for a potential target; it is never green before verification. */
class AccessibilityTargetHighlighter(context: Context) : TargetHighlighter {
    private val main = Handler(Looper.getMainLooper())
    private val app = context.applicationContext
    private val windows = app.getSystemService(WindowManager::class.java)
    private var view: OutlineView? = null
    private var animator: ValueAnimator? = null
    private var previousTarget: DropTarget? = null

    override fun highlight(target: DropTarget?) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { highlight(target) }
            return
        }
        if (target == null || windows == null || target.right <= target.left || target.bottom <= target.top) {
            clear(); return
        }
        if (previousTarget?.let { it.packageName == target.packageName && it.left == target.left && it.top == target.top && it.right == target.right && it.bottom == target.bottom } == true) return
        clear()
        previousTarget = target
        val outline = OutlineView(app)
        view = outline
        val params = WindowManager.LayoutParams(
            target.right - target.left,
            target.bottom - target.top,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = target.left
            y = target.top
        }
        runCatching { windows.addView(outline, params) }.onFailure { view = null; return }
        animator = ValueAnimator.ofFloat(0.35f, 0.9f).apply {
            duration = 850L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = DecelerateInterpolator()
            addUpdateListener { outline.alpha = it.animatedValue as Float }
            start()
        }
    }

    override fun clear() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { clear() }
            return
        }
        animator?.cancel(); animator = null
        val old = view
        view = null
        previousTarget = null
        if (old != null) runCatching { windows?.removeView(old) }
    }

    private class OutlineView(context: Context) : View(context) {
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x22FFFFFF
            style = Paint.Style.FILL
            setShadowLayer(14f, 0f, 0f, 0x88FFFFFF.toInt())
        }
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val rect = RectF(4f, 4f, width - 4f, height - 4f)
            canvas.drawRoundRect(rect, 18f, 18f, glow)
            canvas.drawRoundRect(rect, 18f, 18f, edge)
        }
    }
}
