package com.redbolt.screenshot.overlay

import android.content.Context
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.ImageView
import kotlin.math.hypot

/** The picture is an actual Android View and owns exactly one pointer sequence.
 * Native drag takes the pointer away (ACTION_CANCEL); that is not cancellation of the OS drag. */
internal class ThumbnailDragView(context: Context) : ImageView(context) {
    enum class Mode { NONE, NATIVE, TRACKED }
    var startGesture: (ThumbnailDragView, Float, Float) -> Mode = { _, _, _ -> Mode.NONE }
    var moveTracked: (Float, Float) -> Unit = { _, _ -> }
    var finishTracked: (Float, Float) -> Unit = { _, _ -> }
    var cancelTracked: () -> Unit = {}
    var tapHint: () -> Unit = {}
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var touching = false
    private var attempted = false
    private var mode = Mode.NONE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private val hold = Runnable { if (touching && !attempted) lift() }

    init {
        scaleType = ScaleType.FIT_CENTER
        isClickable = true
        isFocusable = true
        contentDescription = "Screenshot thumbnail — drag to attach"
        setOnClickListener { tapHint() }
    }

    private fun lift() {
        attempted = true
        removeCallbacks(hold)
        if (!isAttachedToWindow) return
        mode = startGesture(this, lastX, lastY)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (touching && mode == Mode.TRACKED) cancelTracked()
                touching = true
                attempted = false
                mode = Mode.NONE
                downX = event.rawX; downY = event.rawY
                lastX = downX; lastY = downY
                parent?.requestDisallowInterceptTouchEvent(true)
                isPressed = true
                postDelayed(hold, HOLD_MS)
                return true
            }
            MotionEvent.ACTION_MOVE -> if (touching) {
                lastX = event.rawX; lastY = event.rawY
                if (!attempted && hypot(lastX - downX, lastY - downY) >= slop) lift()
                if (mode == Mode.TRACKED) moveTracked(lastX, lastY)
                return true
            }
            MotionEvent.ACTION_UP -> if (touching) {
                if (mode == Mode.TRACKED) finishTracked(event.rawX, event.rawY)
                else if (!attempted) performClick()
                resetTouch()
                return true
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                if (touching && mode == Mode.TRACKED) cancelTracked()
                // For native lift this is normal Android hand-off, not a rejected drop.
                resetTouch()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    private fun resetTouch() {
        removeCallbacks(hold)
        touching = false
        attempted = false
        mode = Mode.NONE
        isPressed = false
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    override fun onDetachedFromWindow() {
        if (touching && mode == Mode.TRACKED) cancelTracked()
        resetTouch()
        super.onDetachedFromWindow()
    }

    companion object { const val HOLD_MS = 280L }
}
