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

/** Release evidence is kept even when strict editor matching fails. */
data class DropEvidence(
    val action: String = "insert",
    val x: Float? = null,
    val y: Float? = null,
    val packageName: String? = null,
    val windowId: Int? = null,
    val reason: String = "Explicit INSERT",
    val safeDestination: Boolean = true,
    val observedAtMs: Long = 0,
    val allowIndependent: Boolean = action == "insert" || safeDestination,
    // Captured at explicit INSERT; an unresolved request must not target a later editor.
    val inputSessionGeneration: Long? = null,
)

data class DropRequest(
    val image: Uri, val mimeType: String, val target: DropTarget?,
    val evidence: DropEvidence = DropEvidence(packageName = target?.packageName, windowId = target?.windowId),
    val attemptId: String = java.util.UUID.randomUUID().toString(),
)

enum class CaretEvidence { COLLAPSED, SELECTED, EMPTY_HINT, UNKNOWN }
fun caretEvidence(start: Int, end: Int, showingHint: Boolean): CaretEvidence = when {
    start >= 0 && end >= 0 && start != end -> CaretEvidence.SELECTED
    start >= 0 && start == end -> CaretEvidence.COLLAPSED
    start == -1 && end == -1 && showingHint -> CaretEvidence.EMPTY_HINT
    else -> CaretEvidence.UNKNOWN
}
/** Direct input selection query is authoritative; when unsupported, use only
 * a known report belonging to the same still-current input session. */
fun inputConnectionCaret(start: Int?, end: Int?, reported: CaretEvidence): CaretEvidence {
    if (reported == CaretEvidence.SELECTED) return CaretEvidence.SELECTED
    val queried = if (start != null && end != null) caretEvidence(start, end, false) else CaretEvidence.UNKNOWN
    return if (queried != CaretEvidence.UNKNOWN) queried
        else if (reported == CaretEvidence.COLLAPSED) reported else CaretEvidence.UNKNOWN
}

fun methodAllowsCaret(method: String, caret: CaretEvidence, establishedByTap: Boolean = false): Boolean =
    when (caret) {
        CaretEvidence.SELECTED -> false
        CaretEvidence.UNKNOWN -> establishedByTap && method in setOf(DropMethodIds.SMART, DropMethodIds.IME, DropMethodIds.GESTURE)
        else -> true
    }
/** A known label alone (e.g. "Image") may be a word suggestion rather than
 * the image clipboard control. Accept it only with explicit Paste semantics,
 * clipboard ancestry, or image-preview structure in the bounded control. */
fun keyboardImageControlEvidence(explicitPasteLabel: Boolean, clipboardAncestry: Boolean, imagePreview: Boolean): Boolean =
    explicitPasteLabel || clipboardAncestry || imagePreview

/** A reused chip must have disappeared or emitted a change scoped to its own control after our write. */
fun freshKeyboardChip(inOriginalBaseline: Boolean, priorDisappeared: Boolean, refreshedControl: Boolean = false): Boolean =
    !inOriginalBaseline || priorDisappeared || refreshedControl

/** Virtual input nodes may omit isEditable; positive editing actions are required. */
fun editorActionEvidence(editable: Boolean, className: String?, focusable: Boolean, focused: Boolean,
    textInputType: Boolean, actions: Set<Int>): Boolean {
    if (editable) return true
    if (!focusable && !focused) return false
    val editingAction = android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT in actions ||
        (focused && android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_SELECTION in actions &&
            android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE in actions)
    return editingAction || className?.endsWith("EditText") == true || (textInputType && focused)
}

/** Multiple accessibility nodes may describe the same physical control (for
 * example the floating toolbar's text and clickable parent). Do not merge
 * separate buttons, windows, owners or labels. Require strong geometric agreement. */
data class PasteControlIdentity(val windowId: Int, val packageName: String, val label: String,
    val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun sameLocation(other: PasteControlIdentity): Boolean {
        if (windowId != other.windowId || packageName != other.packageName || label != other.label) return false
        val w = (minOf(right, other.right) - maxOf(left, other.left)).coerceAtLeast(0).toLong()
        val h = (minOf(bottom, other.bottom) - maxOf(top, other.top)).coerceAtLeast(0).toLong()
        val area = (right - left).coerceAtLeast(0).toLong() * (bottom - top).coerceAtLeast(0)
        val otherArea = (other.right - other.left).coerceAtLeast(0).toLong() * (other.bottom - other.top).coerceAtLeast(0)
        return minOf(area, otherArea) > 0 && w * h * 5 >= maxOf(area, otherArea) * 4
    }
}

/** Match a known control label; never match arbitrary sentences containing "paste". */
fun knownControlLabel(value: String?, labels: Set<String>): String? {
    val normalized = value?.trim()?.lowercase(java.util.Locale.ROOT)?.replace(Regex("\\s+"), " ") ?: return null
    return normalized.takeIf { it in labels }
}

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
    fun releaseEvidence(x: Float, y: Float, target: DropTarget?): DropEvidence =
        DropEvidence("drag", x, y, target?.packageName, target?.windowId,
            if (target == null) "No evidenced editor at release" else "Editor at release", target != null,
            android.os.SystemClock.uptimeMillis())
}

/** Injectable target service; the stack and pipeline depend on this contract, not AccessibilityService. */
interface TargetAccess : TargetDetector {
    fun focusedTarget(): DropTarget?
    fun explicitEvidence(target: DropTarget?): DropEvidence = DropEvidence(packageName = target?.packageName, windowId = target?.windowId)
    fun resolveRequest(request: DropRequest): DropTarget? = request.target
    fun stillMatches(target: DropTarget): Boolean = true
    fun captureDiagnostics(request: DropRequest): org.json.JSONObject? = null
    fun pasteImage(target: DropTarget, uri: Uri, mimeType: String): PasteAttempt?
    fun pasteImage(request: DropRequest): PasteAttempt? = request.target?.let { pasteImage(it, request.image, request.mimeType) }
    fun alternativePaste(target: DropTarget, uri: Uri, mimeType: String, methodId: String): DropResult =
        DropResult(DropOutcome.UNSUPPORTED, "Alternative paste is unavailable for this target service", methodId)
    fun alternativePaste(request: DropRequest, methodId: String): DropResult =
        request.target?.let { alternativePaste(it, request.image, request.mimeType, methodId) }
            ?: DropResult(DropOutcome.UNSUPPORTED, "No verified target", methodId)
    fun inputConnectionPaste(request: DropRequest): DropResult =
        DropResult(DropOutcome.UNSUPPORTED, "Android input connection paste unavailable", DropMethodIds.INPUT_CONNECTION)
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
    override fun releaseEvidence(x: Float, y: Float, target: DropTarget?): DropEvidence =
        TargetAccessRegistry.active?.releaseEvidence(x, y, target)
            ?: DropEvidence("drag", x, y, reason = "Accessibility service unavailable; destination cannot be verified",
                safeDestination = false, observedAtMs = android.os.SystemClock.uptimeMillis())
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
    val handlesMissingTarget: Boolean get() = false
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
    fun recordAttempt(result: DropResult, request: DropRequest, usedFallback: Boolean) =
        record(result, request.target?.packageName ?: request.evidence.packageName, usedFallback)
    fun beginAttempt(request: DropRequest, enabledOrder: List<String>) {}
}
