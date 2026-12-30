package com.redbolt.screenshot.drop

import android.content.Context
import android.net.Uri
import android.view.View

/** A result is deliberately richer than a Boolean: only SUCCESS may remove a stack item. */
enum class DropOutcome { SUCCESS, FAILED, UNSUPPORTED, UNCERTAIN, CANCELLED, COPIED, SHARE_STARTED }

data class DropResult(
    val outcome: DropOutcome,
    val reason: String,
    val methodId: String,
    val elapsedMs: Long = 0,
)

data class DropTarget(
    val packageName: String?,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val editable: Boolean,
    val focused: Boolean,
    val observedAtMs: Long,
    val windowId: Int = -1,
    val viewId: String? = null,
    val uniqueId: String? = null,
)

data class DropRequest(val image: Uri, val mimeType: String, val target: DropTarget?)
data class PasteAttempt(
    val accepted: Boolean,
    val imageNodeCountBefore: Int,
    val targetPackage: String,
    val clipboardLabel: String,
    val dispatched: Boolean = true,
    val fallbackAllowed: Boolean = false,
    val copied: Boolean = true,
    val reason: String? = null,
)

/** A resource id alone is not unique. Only callers that proved uniqueness may
 * accept a moved resource-id match; direct input focus must also overlap. */
fun sameDropTarget(a: DropTarget, b: DropTarget, uniqueResourceMatch: Boolean = false): Boolean {
    if (!a.editable || !b.editable || a.windowId != b.windowId || a.packageName != b.packageName) return false
    if (a.uniqueId != null || b.uniqueId != null) return a.uniqueId != null && a.uniqueId == b.uniqueId
    if (a.viewId != b.viewId) return false
    if (a.viewId != null && uniqueResourceMatch) return true
    val overlap = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0).toLong() *
        (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0)
    val smaller = minOf((a.right - a.left).toLong() * (a.bottom - a.top),
        (b.right - b.left).toLong() * (b.bottom - b.top))
    return smaller > 0 && overlap * 2 >= smaller
}

/** Do not inspect draft contents to decide whether an automatic action may replace text. */
fun safeCaret(start: Int, end: Int, showingHint: Boolean): Boolean =
    (start >= 0 && end >= 0 && start == end) || (start == -1 && end == -1 && showingHint)

/** Some virtual editors report password input type without isPassword. */
fun isPasswordInputType(inputType: Int): Boolean {
    val cls = inputType and android.text.InputType.TYPE_MASK_CLASS
    val variation = inputType and android.text.InputType.TYPE_MASK_VARIATION
    return (cls == android.text.InputType.TYPE_CLASS_TEXT && variation in setOf(
        android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD, android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)) ||
        (cls == android.text.InputType.TYPE_CLASS_NUMBER && variation == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD)
}

/** Target implementations can be replaced without coupling them to the stack UI. */
interface TargetDetector {
    fun targetAt(x: Float, y: Float): DropTarget?
    fun targetAtRelease(x: Float, y: Float): DropTarget? = targetAt(x, y)
}

/** Injectable target service; the stack and pipeline depend on this contract, not AccessibilityService. */
interface TargetAccess : TargetDetector {
    fun focusedTarget(): DropTarget?
    fun pasteImage(target: DropTarget, uri: Uri, mimeType: String): PasteAttempt?
    fun alternativePaste(target: DropTarget, uri: Uri, mimeType: String, methodId: String): DropResult =
        DropResult(DropOutcome.UNSUPPORTED, "Alternative paste is unavailable for this target service", methodId)
    fun currentImageNodeCount(packageName: String): Int?
    fun lastDragTarget(): DropTarget?
    fun clearLastDragTarget()
    fun beginNativeDrag() { clearLastDragTarget() }
}

object TargetAccessRegistry {
    @Volatile var active: TargetAccess? = null
}

object RegisteredTargetDetector : TargetDetector {
    override fun targetAt(x: Float, y: Float): DropTarget? = TargetAccessRegistry.active?.targetAt(x, y)
    override fun targetAtRelease(x: Float, y: Float): DropTarget? = TargetAccessRegistry.active?.targetAtRelease(x, y)
}

interface ScreenshotStack {
    fun items(): List<ScreenshotItem>
    fun capture(uri: Uri, maxItems: Int): List<ScreenshotItem>
    fun removeFromStack(id: String, deleteOriginal: Boolean = false): Boolean
}

interface TargetHighlighter {
    fun highlight(target: DropTarget?)
    fun clear()
}

object TargetHighlighterRegistry {
    @Volatile var factory: ((Context) -> TargetHighlighter)? = null
    fun create(context: Context): TargetHighlighter = object : TargetHighlighter {
        private var delegate: TargetHighlighter? = null
        private var previousFactory: ((Context) -> TargetHighlighter)? = null
        override fun highlight(target: DropTarget?) {
            val current = factory
            if (previousFactory !== current) {
                delegate?.clear()
                delegate = null
                previousFactory = current
            }
            val active = delegate ?: current?.invoke(context)?.also { delegate = it } ?: return
            active.highlight(target)
        }
        override fun clear() { delegate?.clear() }
    }
}

interface DragController {
    fun start(source: View, image: Uri, mimeType: String, preview: android.graphics.Bitmap?, onFinished: (Boolean) -> Unit): Boolean
    fun cancel()
}

interface PointerDragController {
    fun begin(image: Uri, mimeType: String)
    fun move(screenX: Float, screenY: Float)
    fun takeRequest(): DropRequest?
    fun cancel()
}

interface DropMethod {
    val id: String
    val requiresTarget: Boolean get() = true
    fun execute(context: Context, request: DropRequest): DropResult
}

interface ResultVerifier {
    fun verify(context: Context, request: DropRequest, methodId: String, startedAtMs: Long): DropResult
}

interface AppAdapter {
    fun supports(packageName: String): Boolean
}

class AppAdapterRegistry(private val adapters: List<AppAdapter> = emptyList()) {
    fun adapterFor(packageName: String?): AppAdapter? =
        packageName?.takeIf(String::isNotBlank)?.let { pkg -> adapters.firstOrNull { it.supports(pkg) } }
}

class GenericAndroidImageAdapter : AppAdapter {
    override fun supports(packageName: String): Boolean = packageName.isNotBlank()
}

class TargetDetectorRegistry(private val strategies: Map<String, TargetDetector>) {
    fun strategy(id: String): TargetDetector? = strategies[id]
    fun ids(): Set<String> = strategies.keys
}

interface PostDropAction {
    fun run(result: DropResult)
}

interface DropDiagnostics {
    fun record(result: DropResult, targetPackage: String?, usedFallback: Boolean)
}
