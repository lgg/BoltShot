package com.redbolt.screenshot.drop

import android.content.Context
import android.net.Uri

/** Custom tracked gesture used only when explicitly selected. It never claims to be Android native drag. */
class CustomTrackingDragController(
    private val detector: TargetDetector,
    private val highlighter: TargetHighlighter,
) : PointerDragController {
    private var image: Uri? = null
    private var mimeType: String = "image/png"
    private var target: DropTarget? = null

    override fun begin(image: Uri, mimeType: String) {
        cancel()
        this.image = image
        this.mimeType = mimeType.takeIf { it.startsWith("image/") } ?: "image/png"
    }

    override fun move(screenX: Float, screenY: Float) {
        target = detector.targetAt(screenX, screenY)
        highlighter.highlight(target)
    }

    override fun finish(context: Context, pipeline: DropPipeline, enabledOrder: List<String>): DropResult {
        val uri = image ?: return DropResult(DropOutcome.CANCELLED, "No active custom drag", "custom")
        val request = DropRequest(uri, mimeType, target)
        return try { pipeline.execute(context, request, enabledOrder) }
        finally { cancel() }
    }

    override fun cancel() {
        highlighter.clear()
        image = null
        target = null
    }
}
