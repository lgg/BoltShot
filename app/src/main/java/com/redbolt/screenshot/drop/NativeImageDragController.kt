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

    override fun start(view: View, image: Uri, mimeType: String, onFinished: (Boolean) -> Unit): Boolean {
        cancel()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        DropVerificationState.clearAll()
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
        val started = runCatching { view.startDragAndDrop(clip, View.DragShadowBuilder(view), null, flags) }.getOrDefault(false)
        if (!started) cancel()
        return started
    }

    override fun cancel() {
        sourceView?.setOnDragListener(null)
        sourceView = null
        finish = null
    }
}
