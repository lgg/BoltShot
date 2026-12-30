package com.redbolt.screenshot.drop

import android.net.Uri

/** Custom tracked gesture used only when explicitly selected. It never claims to be Android native drag. */
class CustomTrackingDragController(
    private val detector: TargetDetector,
    private val highlighter: TargetHighlighter,
) : PointerDragController {
    private var image: Uri? = null
    private var mimeType: String = "image/png"
    private var target: DropTarget? = null
    private var lastPoint: Pair<Float, Float>? = null

    override fun begin(image: Uri, mimeType: String) {
        cancel()
        this.image = image
        this.mimeType = mimeType.takeIf { it.startsWith("image/") } ?: "image/png"
    }

    override fun move(screenX: Float, screenY: Float) {
        if (image == null) return
        lastPoint = screenX to screenY
        target = detector.targetAt(screenX, screenY)
        highlighter.highlight(target)
    }

    // Snapshot on the UI thread, not after dispatching a background task.
    override fun takeRequest(): DropRequest? {
        val uri = image ?: return null
        val fresh = lastPoint?.let { detector.targetAtRelease(it.first, it.second) }
        val point = lastPoint
        val request = point?.let { DropRequest(uri, mimeType, fresh, detector.releaseEvidence(it.first, it.second, fresh)) }
        cancel()
        return request
    }

    override fun cancel() {
        highlighter.clear()
        image = null
        target = null
        lastPoint = null
    }
}
