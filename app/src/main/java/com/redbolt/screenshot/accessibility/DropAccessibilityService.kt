package com.redbolt.screenshot.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Rect
import android.graphics.Path
import android.accessibilityservice.GestureDescription
import android.view.ViewConfiguration
import com.redbolt.screenshot.drop.DropMethodIds
import com.redbolt.screenshot.drop.DropOutcome
import com.redbolt.screenshot.drop.DropResult
import com.redbolt.screenshot.drop.sameDropTarget
import com.redbolt.screenshot.drop.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import android.graphics.Region
import org.json.JSONArray
import org.json.JSONObject
import com.redbolt.screenshot.drop.ScreenshotRepository
import com.redbolt.screenshot.overlay.ScreenshotOverlay
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.redbolt.screenshot.drop.DropTarget
import com.redbolt.screenshot.drop.DropVerificationState
import com.redbolt.screenshot.drop.AccessibilityTargetHighlighter
import com.redbolt.screenshot.drop.TargetAccess
import com.redbolt.screenshot.drop.TargetAccessRegistry
import com.redbolt.screenshot.drop.PasteAttempt
import com.redbolt.screenshot.drop.TargetHighlighterRegistry
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Build
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Observes editable targets on user-initiated operations; only identified menu/IME control labels are inspected. */
class DropAccessibilityService : AccessibilityService(), TargetAccess {
    @Volatile private var candidate: DropTarget? = null
    @Volatile private var dragCandidate: DropTarget? = null
    private var nativeDragActive = false
    private val main = Handler(Looper.getMainLooper())
    private var lastFocusScanAt = 0L
    private var lastHitScanAt = 0L
    private val prefs by lazy { com.redbolt.screenshot.handler.ScreenshotPreferences(this) }
    private var hitCandidate: DropTarget? = null
    private lateinit var highlighter: AccessibilityTargetHighlighter
    private var detached = false
    private var inputGeneration = SystemClock.elapsedRealtimeNanos()
    private var selectionGeneration = 0L
    // Store only selection classification reported by the active input session.
    private var reportedInputCaret = CaretEvidence.UNKNOWN

    @android.annotation.TargetApi(33)
    override fun onCreateInputMethod(): android.accessibilityservice.InputMethod =
        object : android.accessibilityservice.InputMethod(this) {
            override fun onStartInput(attribute: android.view.inputmethod.EditorInfo, restarting: Boolean) {
                inputGeneration++
                selectionGeneration++
                reportedInputCaret = caretEvidence(attribute.initialSelStart, attribute.initialSelEnd, false)
            }
            override fun onFinishInput() {
                inputGeneration++
                selectionGeneration++
                reportedInputCaret = CaretEvidence.UNKNOWN
                // No super call: do not clear another app's composing text.
            }
            override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
                candidatesStart: Int, candidatesEnd: Int) {
                selectionGeneration++
                reportedInputCaret = caretEvidence(newSelStart, newSelEnd, false)
            }
        }

    @android.annotation.TargetApi(33)
    private data class InputSession(val pkg: String, val fieldId: Int, val generation: Long, val selection: Long,
        val reportedCaret: CaretEvidence,
        val connection: android.accessibilityservice.InputMethod.AccessibilityInputConnection)

    @android.annotation.TargetApi(33)
    private fun activeInputSession(request: DropRequest): InputSession? {
        if (!isConnected() || !isEnabled(this) || !prefs.floatingPromptEnabled ||
            !android.provider.Settings.canDrawOverlays(this) || !request.evidence.safeDestination) return null
        val pkg = request.target?.packageName ?: request.evidence.packageName ?: return null
        if (request.evidence.action == "drag" && request.target == null) return null
        if (request.evidence.action == "insert" && request.evidence.inputSessionGeneration?.let { it != inputGeneration } == true)
            return null
        if (request.target == null && (request.evidence.action != "insert" ||
                request.evidence.inputSessionGeneration == null)) return null
        val ime = inputMethod ?: return null
        if (!ime.currentInputStarted) return null
        val info = ime.currentInputEditorInfo ?: return null
        if (pkg != info.packageName || info.inputType == android.text.InputType.TYPE_NULL ||
            isPasswordInputType(info.inputType)) return null
        val root = rootForPackage(pkg, request.target?.windowId ?: request.evidence.windowId ?: -1) ?: return null
        try {
            if (root.isPassword || isSensitive(root) || isPasswordInputType(root.inputType)) return null
            // An explicit INSERT permits the actual active input connection even when
            // the app's accessibility tree omits the editor. Known sensitive focus never qualifies.
            val focus = focusInWindow(root, root.windowId, requireEditor = false)
            if (focus != null) try {
                if (focus.isPassword || isSensitive(focus) || isPasswordInputType(focus.inputType) || !hasSafeAncestors(focus) ||
                    caret(focus) == CaretEvidence.SELECTED) return null
            } finally { if (focus !== root) focus.recycle() }
            val target = request.target
            if (target != null && !withMatching(target) { _, node -> inputFocused(node) && caret(node) != CaretEvidence.SELECTED }) return null
            return InputSession(pkg, info.fieldId, inputGeneration, selectionGeneration, reportedInputCaret, ime.currentInputConnection ?: return null)
        } finally { root.recycle() }
    }

    override fun inputConnectionPaste(request: DropRequest): DropResult {
        val id = DropMethodIds.INPUT_CONNECTION
        if (Build.VERSION.SDK_INT < 33) return DropResult(DropOutcome.UNSUPPORTED, "Input Connection Paste requires Android 13+", id)
        if (!request.mimeType.startsWith("image/")) return DropResult(DropOutcome.UNSUPPORTED, "Only image MIME types are supported", id)
        return directInputPaste(request)
    }

    @android.annotation.TargetApi(33)
    private fun directInputPaste(request: DropRequest): DropResult {
        val id = DropMethodIds.INPUT_CONNECTION
        fun result(outcome: DropOutcome, reason: String) = DropResult(outcome, reason, id)
        // A tracked drop on an unfocused but verified field may establish input
        // focus first; explicit INSERT never taps an unidentified screen position.
        val target = request.target
        var tapped = false
        if (target != null && !target.focused) {
            val problem = onServiceThread { focusProblem(target) ?: "" }
                ?: return result(DropOutcome.UNSUPPORTED, "Input focus inspection timed out; no paste dispatched")
            if (problem == "Editor contains selected text") return result(DropOutcome.CANCELLED, problem)
            if (problem.isNotEmpty() && problem != "Editor found but Android refused input focus")
                return result(DropOutcome.CANCELLED, problem)
            if (problem.isNotEmpty()) {
                tapped = tapVerifiedEditor(target, request.evidence)
                if (!tapped) return result(DropOutcome.UNSUPPORTED, "Could not safely focus verified editor")
            }
        }
        // Android may bind/restart the accessibility input connection asynchronously
        // when a verified editor receives focus. Wait only before dispatch.
        fun awaitSession(): InputSession? {
            val deadline = SystemClock.elapsedRealtime() + 1_200L
            var observed = onServiceThread { activeInputSession(request) }
            while (observed == null && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(100)
                observed = onServiceThread { activeInputSession(request) }
            }
            return observed
        }
        var observed = awaitSession()
        if (observed == null && target != null && !target.focused && !tapped &&
            tapVerifiedEditor(target, request.evidence)) observed = awaitSession()
        val session = observed ?: return result(DropOutcome.UNSUPPORTED, "No active, eligible input connection for this destination")
        if (session.reportedCaret == CaretEvidence.SELECTED) return result(DropOutcome.CANCELLED, "Editor contains selected text")
        // Zero characters before/after; inspect selection offsets only, never text.
        // Some virtual editors implement selection callbacks but not surrounding
        // text. Use their session-scoped callback evidence if the query is unavailable.
        val selection = runCatching { session.connection.getSurroundingText(0, 0, 0) }.getOrNull()
        val caret = inputConnectionCaret(selection?.selectionStart, selection?.selectionEnd, session.reportedCaret)
        if (caret == CaretEvidence.SELECTED) return result(DropOutcome.CANCELLED, "Editor contains selected text")
        if (caret != CaretEvidence.COLLAPSED)
            return result(DropOutcome.UNSUPPORTED, "Input connection selection is unavailable; no paste dispatched")
        fun sameSession(now: InputSession?) = now != null && now.pkg == session.pkg &&
            now.fieldId == session.fieldId && now.generation == session.generation && now.selection == session.selection
        return onServiceThread {
            if (!sameSession(activeInputSession(request)))
                return@onServiceThread result(DropOutcome.CANCELLED, "Input connection changed before paste")
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return@onServiceThread result(DropOutcome.UNSUPPORTED, "Clipboard unavailable")
            if (clipChangedDuringAttempt(request.attemptId, request.image))
                return@onServiceThread result(DropOutcome.CANCELLED, "Clipboard changed since the preceding method; not overwritten")
            val existing = recentClip(request.attemptId, request.image)
            val label = existing?.label ?: "BoltShot-" + java.util.UUID.randomUUID()
            ScreenshotRepository(this).protectUri(request.image)
            if (existing == null) {
                val prior = runCatching { findKeyboardChips() }.getOrNull()
                chipChanges.clear()
                val writeAt = SystemClock.uptimeMillis()
                clipboard.setPrimaryClip(ClipData.newUri(contentResolver, label, request.image))
                clipSession = ClipSession(request.attemptId, request.image, label, prior, SystemClock.elapsedRealtime(), writeAt)
            }
            val fresh = activeInputSession(request)
            if (!sameSession(fresh) || !clipboardUnchanged(label))
                return@onServiceThread result(DropOutcome.COPIED, "Editor or clipboard changed; image kept for manual paste")
            // Unlike ACTION_PASTE this is a direct editor command; Android returns no acknowledgement.
            // Dispatch through the captured connection, not a newly looked-up
            // wrapper that could belong to a changed editor.
            session.connection.performContextMenuAction(android.R.id.paste)
            result(DropOutcome.UNCERTAIN, "Direct Paste command sent to active editor; attachment unverified, screenshot kept")
        } ?: result(DropOutcome.CANCELLED, "Input connection paste timed out before dispatch")
    }

    override fun onServiceConnected() {
        detached = false
        lifecycle("CONNECTING", "Android called onServiceConnected")
        try {
            serviceInfo = serviceInfo.apply {
                eventTypes = AccessibilityEvent.TYPE_VIEW_FOCUSED or AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_WINDOWS_CHANGED
                feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
                flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                if (Build.VERSION.SDK_INT >= 33) flags = flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                notificationTimeout = 60
            }
            if (!::highlighter.isInitialized) highlighter = AccessibilityTargetHighlighter(this)
            current = this
            TargetAccessRegistry.active = this
            TargetHighlighterRegistry.factory = { highlighter }
            lifecycle("READY", "Accessibility service bound and initialized")
            runCatching { refreshFocusedCandidate() }
                .onFailure { lifecycle("READY", "Initial window scan unavailable: ${it.javaClass.simpleName}") }
        } catch (error: Exception) {
            detach("INITIALIZATION_ERROR", "Initialization failed: ${error.javaClass.simpleName}")
        }
    }

    private fun lifecycle(state: String, reason: String) {
        connectionState.value = state
        runCatching { FileDropDiagnostics(this).recordSafely(DropResult(DropOutcome.UNSUPPORTED, reason, "service_$state"), null, false) }
            .onFailure { FileDropDiagnostics.reportFailure(it) }
    }

    private fun detach(state: String, reason: String) {
        if (detached) return
        detached = true
        val ownsRegistration = current === this
        if (ownsRegistration) {
            current = null
            if (TargetAccessRegistry.active === this) TargetAccessRegistry.active = null
            TargetHighlighterRegistry.factory = null
            DropVerificationState.clearAll()
        }
        clearLastDragTarget()
        candidate = null
        hitCandidate = null
        clipSession = null
        chipChanges.clear()
        inputGeneration++
        selectionGeneration++
        reportedInputCaret = CaretEvidence.UNKNOWN
        if (ownsRegistration || current == null) lifecycle(state, reason)
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        detach("DISCONNECTED", "Android unbound the accessibility service")
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || current !== this || TargetAccessRegistry.active !== this) return
        trackChipChange(event)
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            (event.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_DRAG_CANCELLED) != 0) {
            dragCandidate?.packageName?.let(DropVerificationState::remove)
            dragCandidate = null
            nativeDragActive = false
            if (::highlighter.isInitialized) highlighter.clear()
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            candidate = null
            val target = dragCandidate
            if (target != null && rootForPackage(target.packageName, target.windowId)?.let { it.recycle(); true } != true) {
                dragCandidate = null
                highlighter.clear()
            }
        }
        // Only observe native drag evidence during our own gesture.
        if (nativeDragActive && event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            (event.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_DRAG_STARTED) != 0) {
            val source = event.source
            val target = source?.let { node ->
                try { findEditableTarget(node, 0, event.packageName?.toString(), newScanBudget()) }
                finally { node.recycle() }
            }
            if (target != null && target.packageName != packageName &&
                rootForPackage(target.packageName, target.windowId)?.let { it.recycle(); true } == true) {
                dragCandidate = target
                highlighter.highlight(target)
                target.packageName?.let { pkg ->
                    imageCountForPackage(pkg)?.let { DropVerificationState.setIfAbsent(pkg, it) }
                }
            }
        }
        // Refresh on demand rather than traversing a full tree on every content change.
        candidate = null
        hitCandidate = null
    }

    override fun onInterrupt() {
        candidate = null
        clearLastDragTarget()
        if (current === this) lifecycle("READY", "Android interrupted active accessibility feedback")
    }

    override fun onDestroy() {
        detach("DISCONNECTED", "Accessibility service destroyed")
        super.onDestroy()
    }

    private fun windowContains(window: AccessibilityWindowInfo, x: Float, y: Float): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Region().also(window::getRegionInScreen).contains(x.toInt(), y.toInt())
        else Rect().also(window::getBoundsInScreen).contains(x.toInt(), y.toInt())

    private fun frontWindow(open: List<AccessibilityWindowInfo>, x: Float, y: Float): AccessibilityWindowInfo? =
        open.sortedByDescending { it.layer }.firstOrNull { window ->
            if (!windowContains(window, x, y)) false
            else if (window.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) true
            else {
                // Our outline is non-touchable; overlays from other services are not a safe destination.
                val root = window.root
                try { root?.packageName?.toString()?.let { it != packageName } ?: false }
                finally { root?.recycle() }
            }
        }

    override fun releaseEvidence(x: Float, y: Float, target: DropTarget?): DropEvidence {
        val open = windows.orEmpty()
        try {
            val front = frontWindow(open, x, y)
            val root = front?.root
            val pkg = try { root?.packageName?.toString() } finally { root?.recycle() }
            val verified = target != null && target.windowId == front?.id && target.packageName == pkg &&
                !ScreenshotOverlay.coversPoint(x, y)
            val reason = when {
                ScreenshotOverlay.coversPoint(x, y) -> "Release over BoltShot"
                front == null -> "No foreground window at release"
                front.type != AccessibilityWindowInfo.TYPE_APPLICATION -> "Release over keyboard or system window"
                !verified -> "No evidenced editable target at release"
                else -> "Verified editor at release"
            }
            val potential = front?.type == AccessibilityWindowInfo.TYPE_APPLICATION && pkg != null && pkg != packageName &&
                applicationWindows(open).any { it.id == front?.id } && !ScreenshotOverlay.coversPoint(x, y)
            return DropEvidence("drag", x, y, pkg, front?.id, reason, verified || potential,
                SystemClock.uptimeMillis(), allowIndependent = verified)
        } finally { open.forEach { it.recycle() } }
    }

    override fun explicitEvidence(target: DropTarget?): DropEvidence = onServiceThread {
        val open = windows.orEmpty()
        try {
            val front = applicationWindows(open).firstOrNull()
            val root = front?.root
            val pkg = try { root?.packageName?.toString()?.takeUnless { it == packageName } } finally { root?.recycle() }
            val destination = target?.packageName ?: pkg
            val generation = if (target == null && Build.VERSION.SDK_INT >= 33 && destination != null &&
                inputMethod?.currentInputStarted == true && inputMethod?.currentInputEditorInfo?.packageName == destination)
                inputGeneration else null
            DropEvidence("insert", packageName = destination, windowId = target?.windowId ?: front?.id,
                reason = if (target == null) "Explicit INSERT; no accessible input-focused editor" else "Explicit INSERT at focused editor",
                observedAtMs = SystemClock.uptimeMillis(), inputSessionGeneration = generation)
        } finally { open.forEach { it.recycle() } }
    } ?: DropEvidence(reason = "Explicit INSERT; foreground inspection unavailable")

    override fun resolveRequest(request: DropRequest): DropTarget? = onServiceThread {
        val e = request.evidence
        if (!e.safeDestination) return@onServiceThread null
        if (e.action == "drag") {
            val x = e.x ?: return@onServiceThread null
            val y = e.y ?: return@onServiceThread null
            targetAtRelease(x, y)?.takeIf { it.packageName == e.packageName && it.windowId == e.windowId }
        } else {
            if (e.packageName == null || e.windowId == null) return@onServiceThread null
            refreshFocusedCandidate()
            candidate?.takeIf { it.packageName == e.packageName && it.windowId == e.windowId }
        }
    }

    override fun targetAt(x: Float, y: Float): DropTarget? {
        // The highlight and actual drop use the same foreground-window guard.
        if (!isConnected() || !isEnabled(this) || ScreenshotOverlay.coversPoint(x, y)) return null
        val open = windows.orEmpty()
        try {
            val front = frontWindow(open, x, y) ?: return null
            if (front.type != AccessibilityWindowInfo.TYPE_APPLICATION ||
                applicationWindows(open).none { it.id == front.id }) return null
            val now = SystemClock.uptimeMillis()
            val mode = prefs.targetDetectionMode
            if (mode != "hit") {
                if (candidate == null || now - lastFocusScanAt >= FOCUS_SCAN_INTERVAL_MS) refreshFocusedCandidate()
                candidate?.takeIf { it.windowId == front.id && contains(it, x, y) &&
                    now - it.observedAtMs <= TARGET_MAX_AGE_MS }?.let { return it }
                if (mode == "focus") return null
            }
            hitCandidate?.takeIf { it.windowId == front.id && contains(it, x, y) &&
                now - lastHitScanAt < FOCUS_SCAN_INTERVAL_MS }?.let { return it }
            if (now - lastHitScanAt < 90L) return null
            lastHitScanAt = now
            hitCandidate = null
            val root = front.root ?: return null
            try {
                if (root.packageName?.toString() == packageName) return null
                hitCandidate = findAt(root, x, y, 0, newScanBudget())
                return hitCandidate
            } finally { root.recycle() }
        } finally { open.forEach { it.recycle() } }
    }

    override fun targetAtRelease(x: Float, y: Float): DropTarget? {
        candidate = null
        hitCandidate = null
        lastHitScanAt = 0L
        val target = targetAt(x, y) ?: return null
        val root = rootForPackage(target.packageName, target.windowId) ?: return null
        try {
            if (hitBlocked(root, x, y, 0, newScanBudget(), target)) return null
        } finally { root.recycle() }
        return target
    }

    /** Do not route a drop through an unrelated clickable or protected descendant. */
    private fun hitBlocked(node: AccessibilityNodeInfo, x: Float, y: Float, depth: Int, budget: IntArray, target: DropTarget): Boolean {
        if (depth > MAX_TREE_DEPTH || budget[0]-- <= 0) return true
        if (!node.isVisibleToUser) return false
        val bounds = Rect().also(node::getBoundsInScreen)
        if (!bounds.isEmpty && !bounds.contains(x.toInt(), y.toInt())) return false
        if (node.isPassword || isSensitive(node) || isPasswordInputType(node.inputType)) return true
        val platformEditor = target.focused && isEditor(node, platformFocused = true) &&
            sameDropTarget(target, node.toDropTarget(target.packageName, platformFocused = true)) && inputFocused(node)
        if (isEditor(node) || platformEditor) {
            for (i in 0 until node.childCount.coerceAtMost(MAX_CHILDREN)) {
                val child = node.getChild(i) ?: continue
                try { if (hitBlocked(child, x, y, depth + 1, budget, target)) return true } finally { child.recycle() }
            }
            return false
        }
        // A noneditable clickable leaf within the release point is not a text input.
        if (node.isClickable && node.isEnabled && node.childCount == 0 && !bounds.isEmpty) return true
        for (i in 0 until node.childCount.coerceAtMost(MAX_CHILDREN)) {
            val child = node.getChild(i) ?: continue
            try { if (hitBlocked(child, x, y, depth + 1, budget, target)) return true } finally { child.recycle() }
        }
        return false
    }

    private fun contains(target: DropTarget, x: Float, y: Float): Boolean =
        x >= target.left && x < target.right && y >= target.top && y < target.bottom

    private fun findAt(node: AccessibilityNodeInfo, x: Float, y: Float, depth: Int, budget: IntArray): DropTarget? {
        if (depth > MAX_TREE_DEPTH || budget[0]-- <= 0 || !node.isVisibleToUser || isSensitive(node) || node.isPassword) return null
        val bounds = Rect().also(node::getBoundsInScreen)
        if (!bounds.isEmpty && !bounds.contains(x.toInt(), y.toInt())) return null
        for (index in (0 until node.childCount.coerceAtMost(MAX_CHILDREN)).reversed()) {
            val child = node.getChild(index) ?: continue
            val result = try { findAt(child, x, y, depth + 1, budget) } finally { child.recycle() }
            if (result != null) return result
        }
        return if (bounds.contains(x.toInt(), y.toInt()) && isEditor(node) && hasSafeAncestors(node))
            node.toDropTarget(node.packageName?.toString()) else null
    }

    override fun focusedTarget(): DropTarget? = onServiceThread {
        if (!isConnected() || !isEnabled(this)) return@onServiceThread null
        refreshFocusedCandidate()
        candidate?.takeIf { it.editable && it.focused }
    }

    override fun lastDragTarget(): DropTarget? {
        val target = dragCandidate ?: return null
        if (SystemClock.uptimeMillis() - target.observedAtMs > DRAG_TARGET_MAX_AGE_MS) return null
        return target
    }

    override fun clearLastDragTarget() {
        dragCandidate = null
        nativeDragActive = false
        if (::highlighter.isInitialized) highlighter.clear()
    }

    override fun beginNativeDrag() {
        clearLastDragTarget()
        nativeDragActive = true
    }

    private data class Prepared(val target: DropTarget, val before: Int, val label: String)
    private data class ActionRef(val windowId: Int, val packageName: String, val bounds: Rect, val viewId: String?,
        val label: String, val proof: String, val className: String?, val coordinateOnly: Boolean = false) {
        fun identity() = PasteControlIdentity(windowId, packageName, label, bounds.left, bounds.top, bounds.right, bounds.bottom)
        fun sameControl(other: ActionRef) = identity().sameLocation(other.identity())
    }

    /** Alias nodes may differ in proof/metadata. Collapse only overlapping
     * representations of one physical button, preferring a direct click. */
    private fun canonicalActions(refs: Set<ActionRef>): Set<ActionRef> {
        val groups = mutableListOf<MutableList<ActionRef>>()
        for (ref in refs) {
            val matching = groups.filter { group -> group.all { it.sameControl(ref) } }
            // Never merge across ambiguous overlapping groups.
            if (matching.size == 1) matching.single().add(ref) else groups.add(mutableListOf(ref))
        }
        fun proofRank(ref: ActionRef) = when (ref.proof) {
            "platform_menu" -> 0
            "context_popup", "keyboard_image" -> 1
            else -> 2
        }
        return groups.map { group ->
            val strongest = group.minBy(::proofRank)
            group.minWith(compareBy<ActionRef> { it.coordinateOnly }
                .thenBy(::proofRank)
                .thenBy { it.bounds.width().toLong() * it.bounds.height() })
                .copy(proof = strongest.proof)
        }.toSet()
    }
    // An attempt can visit Smart, Keyboard and Gesture sequentially. Retain the
    // first pre-write keyboard baseline so a fresh chip made by Smart remains
    // recognizable to Keyboard without overwriting the same clip again.
    private data class ClipSession(val attemptId: String, val uri: Uri, val label: String,
        val beforeChips: Set<ActionRef>?, val writtenAt: Long, val writtenAtUptime: Long)
    private var clipSession: ClipSession? = null
    private data class ChipChange(val windowId: Int, val bounds: Rect, val atUptime: Long)
    private val chipChanges = ArrayDeque<ChipChange>()

    /** Only leaf/control-local changes can prove a reused chip refreshed; whole IME events cannot. */
    private fun trackChipChange(event: AccessibilityEvent) {
        if (clipSession?.let { SystemClock.elapsedRealtime() - it.writtenAt < 15_000 } != true ||
            event.packageName?.toString() != GBOARD_PACKAGE ||
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        val source = event.source ?: return
        try {
            if (!source.isVisibleToUser || source.isPassword || isSensitive(source) || source.isEditable) return
            val bounds = Rect().also(source::getBoundsInScreen)
            if (bounds.isEmpty || bounds.width() > dp(360) || bounds.height() > dp(120)) return
            if (event.contentChangeTypes and (AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT or
                AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION or AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE) == 0) return
            if (chipChanges.size >= 32) chipChanges.removeFirst()
            chipChanges.addLast(ChipChange(source.windowId, bounds, event.eventTime))
        } finally { source.recycle() }
    }

    private fun refreshedChip(chip: ActionRef, writtenAtUptime: Long): Boolean =
        chipChanges.any { it.windowId == chip.windowId && it.atUptime >= writtenAtUptime && chip.bounds.contains(it.bounds) }


    private fun recentClip(attemptId: String, uri: Uri): ClipSession? =
        clipSession?.takeIf { it.attemptId == attemptId && it.uri == uri &&
            SystemClock.elapsedRealtime() - it.writtenAt < 15_000 && clipboardUnchanged(it.label) }

    private fun clipChangedDuringAttempt(attemptId: String, uri: Uri): Boolean =
        clipSession?.let { it.attemptId == attemptId && it.uri == uri && !clipboardUnchanged(it.label) } == true

    private fun refusal(target: DropTarget, reason: String, copied: Boolean = false, fallback: Boolean = false) =
        PasteAttempt(false, 0, target.packageName.orEmpty(), "", false, fallback, copied, reason)

    private fun caret(node: AccessibilityNodeInfo): CaretEvidence =
        caretEvidence(node.textSelectionStart, node.textSelectionEnd, node.isShowingHintText)

    // Inspect emptiness only; never export contents.
    private fun editorEmpty(node: AccessibilityNodeInfo): Boolean =
        node.isShowingHintText || node.text?.isEmpty() == true

    private fun methodSafe(node: AccessibilityNodeInfo, method: String, tapped: Boolean = false): Boolean =
        inputFocused(node) && (methodAllowsCaret(method, caret(node), tapped) ||
            (caret(node) == CaretEvidence.UNKNOWN && editorEmpty(node)))

    private fun currentCaret(target: DropTarget): CaretEvidence? = onServiceThread {
        var result: CaretEvidence? = null
        withMatching(target) { _, node -> result = caret(node); true }
        result
    }

    private fun withMatching(target: DropTarget, block: (AccessibilityNodeInfo, AccessibilityNodeInfo) -> Boolean): Boolean {
        if (TargetAccessRegistry.active !== this || !isConnected() || !isEnabled(this) || !prefs.floatingPromptEnabled ||
            !android.provider.Settings.canDrawOverlays(this)) return false
        val root = rootForPackage(target.packageName, target.windowId) ?: return false
        try {
            // Search the original window's platform input focus directly before tree
            // traversal; virtual editors are not always children of the reported root.
            val focused = focusInWindow(root, target.windowId)
            if (focused != null) {
                try {
                    // A distinct unique ID, or an overlapping resource/geometry match,
                    // is sufficient only for the actual platform input focus.
                    if (isEditor(focused, platformFocused = true) && hasSafeAncestors(focused) &&
                        sameDropTarget(target, focused.toDropTarget(root.packageName?.toString(), platformFocused = true)))
                        return block(root, focused)
                    // If the original target was focused but focus has moved, do not
                    // refocus a different field during an in-flight insertion.
                    if (target.focused) {
                        val match = findMatchingEditable(root, target, 0, newScanBudget())
                        try {
                            if (match != null && match == focused && inputFocused(match))
                                return block(root, match)
                            return false
                        } finally { match?.recycle() }
                    }
                } finally { if (focused !== root) focused.recycle() }
            }
            val node = findMatchingEditable(root, target, 0, newScanBudget()) ?: return false
            try {
                if (target.focused && !inputFocused(node)) return false
                return block(root, node)
            } finally { if (node !== root) node.recycle() }
        } finally { root.recycle() }
    }

    override fun stillMatches(target: DropTarget): Boolean = onServiceThread { withMatching(target) { _, node -> caret(node) != CaretEvidence.SELECTED } } == true

    private fun focusProblem(target: DropTarget): String? {
        var problem: String? = "Original editor could not be matched in its foreground window"
        withMatching(target) { _, node ->
            problem = when {
                node.textSelectionStart >= 0 && node.textSelectionEnd >= 0 &&
                    node.textSelectionStart != node.textSelectionEnd -> "Editor contains selected text"
                inputFocused(node) -> null
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) -> null
                else -> "Editor found but Android refused input focus"
            }
            true
        }
        return problem
    }

    private fun verifiedFocus(target: DropTarget, method: String = DropMethodIds.SMART, tapped: Boolean = false): Boolean =
        withMatching(target) { _, node -> methodSafe(node, method, tapped) }

    private fun prepare(target: DropTarget, uri: Uri, method: String = DropMethodIds.SMART, tapped: Boolean = false,
        attemptId: String): Prepared? {
        var result: Prepared? = null
        withMatching(target) { root, node ->
            if (!methodSafe(node, method, tapped)) return@withMatching false
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return@withMatching false
            if (clipChangedDuringAttempt(attemptId, uri)) return@withMatching false
            val existing = recentClip(attemptId, uri)
            val label = existing?.label ?: "BoltShot-" + java.util.UUID.randomUUID()
            ScreenshotRepository(this).protectUri(uri)
            val snapshot = node.toDropTarget(target.packageName, platformFocused = inputFocused(node))
            val before = countImageNodes(root, 0, newScanBudget())
            if (existing == null) {
                val prior = runCatching { findKeyboardChips() }.getOrNull()
                chipChanges.clear()
                val writeAt = SystemClock.uptimeMillis()
                clipboard.setPrimaryClip(ClipData.newUri(contentResolver, label, uri))
                clipSession = ClipSession(attemptId, uri, label, prior, SystemClock.elapsedRealtime(), writeAt)
            }
            result = Prepared(snapshot, before, label)
            true
        }
        return result
    }

    override fun pasteImage(target: DropTarget, uri: Uri, mimeType: String): PasteAttempt? =
        pasteImageInternal(target, uri, mimeType, java.util.UUID.randomUUID().toString(), null)

    override fun pasteImage(request: DropRequest): PasteAttempt? =
        request.target?.let { pasteImageInternal(it, request.image, request.mimeType, request.attemptId, request.evidence) }

    private fun pasteImageInternal(target: DropTarget, uri: Uri, mimeType: String, attemptId: String, evidence: DropEvidence?): PasteAttempt? {
        if (!mimeType.startsWith("image/")) return refusal(target, "Unsupported image MIME type", fallback = true)
        val focus = onServiceThread { focusProblem(target) ?: "" }
        if (focus == null) return refusal(target, "Timed out before requesting input focus")
        var tapped = false
        if (focus.isNotEmpty()) {
            if (focus != "Editor found but Android refused input focus") return refusal(target, focus)
            tapped = tapVerifiedEditor(target, evidence)
            if (!tapped) return refusal(target, "Could not focus editor; trying other methods", fallback = true)
        }
        if (!target.focused) Thread.sleep(120)
        if (currentCaret(target) == CaretEvidence.SELECTED) return refusal(target, "Editor contains selected text")
        if (onServiceThread { verifiedFocus(target, tapped = tapped) } != true) {
            tapped = tapVerifiedEditor(target, evidence)
            if (!tapped) return refusal(target, "Smart Paste could not establish a safe caret; trying other methods", fallback = true)
        }
        if (onServiceThread { verifiedFocus(target, tapped = tapped) && noObservedSelectionMenu(target) } != true)
            return refusal(target, "Smart Paste cannot rule out a selection; trying other methods", fallback = true)
        val prepared = onServiceThread { prepare(target, uri, tapped = tapped, attemptId = attemptId) }
            ?: return refusal(target, "Focused editor changed, selected text or clipboard unavailable before paste")
        // Receiving widgets update accessibility paste actions asynchronously after clipboard changes.
        // Discover the capability without dispatching until it is actually exposed.
        val actionDeadline = SystemClock.elapsedRealtime() + 1_000L
        while (SystemClock.elapsedRealtime() < actionDeadline) {
            val available = onServiceThread {
                var exposed = false
                val matched = withMatching(prepared.target) { _, fresh ->
                    if (!fresh.refresh() || !methodSafe(fresh, DropMethodIds.SMART, tapped) ||
                        !clipboardUnchanged(prepared.label)) return@withMatching false
                    exposed = fresh.actionList.any { it.id == AccessibilityNodeInfo.ACTION_PASTE }
                    true
                }
                if (!matched) null else exposed
            }
            if (available != false) break
            Thread.sleep(100)
        }
        return onServiceThread {
            var result: PasteAttempt? = null
            val valid = withMatching(prepared.target) { _, fresh ->
                if (!fresh.refresh() || !methodSafe(fresh, DropMethodIds.SMART, tapped) || !noObservedSelectionMenu(prepared.target)) return@withMatching false
                val label = runCatching { (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClipDescription?.label?.toString() }.getOrNull()
                if (label != null && label != prepared.label) return@withMatching false
                if (fresh.actionList.none { it.id == AccessibilityNodeInfo.ACTION_PASTE }) {
                    result = refusal(target, "Image copied; focused editor does not expose ACTION_PASTE", copied = true, fallback = true)
                    return@withMatching true
                }
                val accepted = fresh.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                result = PasteAttempt(accepted, prepared.before, target.packageName.orEmpty(), prepared.label)
                true
            }
            if (!valid) refusal(target, "Image copied but target or caret changed before ACTION_PASTE", copied = true)
            else result ?: refusal(target, "Image copied; paste action not available", copied = true, fallback = true)
        } ?: refusal(target, "Timed out after clipboard preparation; no further insertion is safe", copied = true)
    }

    override fun alternativePaste(target: DropTarget, uri: Uri, mimeType: String, methodId: String): DropResult =
        alternativePasteInternal(target, uri, mimeType, methodId, null, java.util.UUID.randomUUID().toString())

    override fun alternativePaste(request: DropRequest, methodId: String): DropResult {
        val target = request.target ?: return DropResult(DropOutcome.UNSUPPORTED, "No verified target", methodId)
        return alternativePasteInternal(target, request.image, request.mimeType, methodId, request.evidence, request.attemptId)
    }

    private fun alternativePasteInternal(target: DropTarget, uri: Uri, mimeType: String, methodId: String,
        evidence: DropEvidence?, attemptId: String): DropResult {
        fun result(outcome: DropOutcome, reason: String) = DropResult(outcome, reason, methodId)
        if (!mimeType.startsWith("image/")) return result(DropOutcome.UNSUPPORTED, "Unsupported image MIME type")
        if (methodId == DropMethodIds.IME && !gboardSelected()) return result(DropOutcome.UNSUPPORTED, "Select Gboard for Keyboard Paste")
        val focus = onServiceThread { focusProblem(target) ?: "" }
        if (focus == null) return result(DropOutcome.CANCELLED, "Timed out before requesting input focus")
        var tapped = false
        if (focus.isNotEmpty()) {
            if (focus != "Editor found but Android refused input focus") return result(DropOutcome.CANCELLED, focus)
            if (!tapVerifiedEditor(target, evidence)) return result(DropOutcome.UNSUPPORTED, "Could not focus verified editor")
            tapped = true
        }
        if (!target.focused) Thread.sleep(120)
        if (currentCaret(target) == CaretEvidence.SELECTED) return result(DropOutcome.CANCELLED, "Editor contains selected text")
        if (methodId == DropMethodIds.IME_COMMIT) {
            val dispatched = onServiceThread {
                if (!withMatching(target) { _, node -> inputFocused(node) && caret(node) != CaretEvidence.SELECTED })
                    return@onServiceThread result(DropOutcome.CANCELLED, "Original editor changed or selected text")
                val before = imageCountForPackage(target.packageName.orEmpty())
                    ?: return@onServiceThread result(DropOutcome.UNSUPPORTED, "Receiving window unavailable")
                val bridge = com.redbolt.screenshot.ime.BoltShotImageKeyboard.active
                    ?: return@onServiceThread result(DropOutcome.UNSUPPORTED, "Select BoltShot Image Keyboard in Android first")
                val response = bridge.commitImage(target.packageName.orEmpty(), target.viewId, uri, mimeType)
                if (response.outcome == DropOutcome.SUCCESS) DropVerificationState.set(target.packageName.orEmpty(), before)
                response
            }
            return dispatched ?: result(DropOutcome.UNCERTAIN, "Keyboard dispatch state unavailable; no retry")
        }
        if (onServiceThread { verifiedFocus(target, methodId, tapped) } != true ||
            methodId == DropMethodIds.IME && onServiceThread { keyboardVisible() } != true) {
            if (!tapVerifiedEditor(target, evidence)) return result(DropOutcome.UNSUPPORTED, "Could not safely establish editor caret; no paste dispatched")
            tapped = true
        }
        if (onServiceThread { verifiedFocus(target, methodId, tapped) && noObservedSelectionMenu(target) } != true)
            return result(DropOutcome.UNSUPPORTED, "Method cannot establish a safe caret; no paste dispatched")
        val prior = if (methodId == DropMethodIds.IME) {
            onServiceThread {
                val existing = recentClip(attemptId, uri)
                if (existing == null) findKeyboardChips() else existing.beforeChips
            }
                ?: return result(DropOutcome.UNSUPPORTED, "Could not inspect the current keyboard controls safely")
        } else emptySet()
        val priorMenus = if (methodId == DropMethodIds.GESTURE) {
            val menus = onServiceThread { findPasteMenus(target) }
                ?: return result(DropOutcome.UNSUPPORTED, "Could not inspect current context menus safely")
            if (menus.any { it.proof != "near_editor" }) return result(DropOutcome.UNSUPPORTED, "A pre-existing Paste menu cannot be attributed to this gesture; no insertion dispatched")
            menus
        } else emptySet()
        val prepared = onServiceThread { prepare(target, uri, methodId, tapped, attemptId) }
            ?: return result(DropOutcome.CANCELLED, "Editor focus or safe caret changed before copying")
        if (methodId == DropMethodIds.GESTURE) {
            val longClick = onServiceThread {
                var offered = false
                val matched = withMatching(prepared.target) { _, node ->
                    if (!methodSafe(node, methodId, tapped)) return@withMatching false
                    offered = node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }
                    if (offered) node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
                    true
                }
                if (matched) offered else null
            }
            if (longClick == null) return result(DropOutcome.CANCELLED, "Original editor could not be revalidated for long press")
            // Once an accessibility long-click was attempted, do not synthesize a
            // second long press just because its return value was false or a menu is late.
            if (!longClick) {
                val latch = CountDownLatch(1)
                val completed = java.util.concurrent.atomic.AtomicBoolean(false)
                val dispatched = onServiceThread {
                    if (!verifiedFocus(prepared.target, methodId, tapped)) return@onServiceThread false
                    val (x, y) = verifiedPoint(prepared.target, evidence)
                    val underFinger = targetAtRelease(x, y)
                    if (underFinger == null || !sameDropTarget(prepared.target, underFinger)) return@onServiceThread false
                    // Only initiate a long press at the already revalidated field.
                    val path = Path().apply { moveTo(x, y) }
                    val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(
                        path, 0L, ViewConfiguration.getLongPressTimeout().toLong() + 100L)).build()
                    dispatchGesture(gesture, object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) { completed.set(true); latch.countDown() }
                        override fun onCancelled(gestureDescription: GestureDescription?) { latch.countDown() }
                    }, main)
                }
                if (dispatched != true) {
                    return if (onServiceThread { verifiedFocus(prepared.target, methodId, tapped) && clipboardUnchanged(prepared.label) } == true)
                        result(DropOutcome.UNSUPPORTED, "Long press unavailable or editor obscured; no paste dispatched")
                    else result(DropOutcome.CANCELLED, "Editor or clipboard changed; no further insertion")
                }
                if (!latch.await(2, TimeUnit.SECONDS) || !completed.get())
                    return result(DropOutcome.CANCELLED, "Long press cancelled or timed out; image copied")
            }
        }
        var priorChipDisappeared = prior.isEmpty()
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            val action = onServiceThread {
                if (!verifiedFocus(prepared.target, methodId, tapped) || !noObservedSelectionMenu(prepared.target)) return@onServiceThread null
                val currentLabel = runCatching { (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClipDescription?.label?.toString() }.getOrNull()
                if (currentLabel != null && currentLabel != prepared.label) return@onServiceThread null
                if (methodId == DropMethodIds.IME) {
                    val chips = findKeyboardChips() ?: return@onServiceThread null
                    if (chips.isEmpty()) { priorChipDisappeared = true; return@onServiceThread null }
                    val chip = chips.singleOrNull() ?: return@onServiceThread null
                    val writtenAt = recentClip(attemptId, uri)?.writtenAtUptime ?: return@onServiceThread null
                    if (!freshKeyboardChip(prior.any { it.sameControl(chip) }, priorChipDisappeared, refreshedChip(chip, writtenAt))) return@onServiceThread null
                    chip
                } else {
                    if (!gestureMenuSafe(prepared.target)) return@onServiceThread null
                    findPasteMenu(prepared.target, priorMenus)
                }
            }
            if (action != null) {
                val clicked = onServiceThread {
                    if (!verifiedFocus(prepared.target, methodId, tapped) || !noObservedSelectionMenu(prepared.target)) return@onServiceThread null
                    val fresh = if (methodId == DropMethodIds.IME) findKeyboardChip() else {
                        if (!gestureMenuSafe(prepared.target)) return@onServiceThread null
                        findPasteMenu(prepared.target, priorMenus)
                    }
                    if (fresh == null || !fresh.sameControl(action)) return@onServiceThread null
                    val label = runCatching { (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClipDescription?.label?.toString() }.getOrNull()
                    if (label != null && label != prepared.label) return@onServiceThread null
                    clickAction(fresh, methodId)
                }
                if (clicked != null) {
                    if (!clicked.accepted()) return result(DropOutcome.UNCERTAIN, "Paste click dispatched but acknowledgement failed; no retry")
                    DropVerificationState.set(target.packageName.orEmpty(), prepared.before)
                    return result(DropOutcome.SUCCESS, "Paste control activated; verifying attachment")
                }
                // A stale control during redraw is not a dispatched click. Retry
                // discovery only while the same editor and clipboard remain valid.
                if (onServiceThread { verifiedFocus(prepared.target, methodId, tapped) &&
                        noObservedSelectionMenu(prepared.target) && clipboardUnchanged(prepared.label) } != true)
                    return result(DropOutcome.CANCELLED, "Paste control or original editor changed before click")
            }
            Thread.sleep(100)
        }
        return if (methodId == DropMethodIds.IME) {
            val reason = onServiceThread {
                if (!verifiedFocus(prepared.target, methodId, tapped) || !clipboardUnchanged(prepared.label))
                    return@onServiceThread null
                val chips = findKeyboardChips()
                when {
                    !keyboardVisible() -> "Gboard window is no longer visible"
                    chips == null -> "Gboard accessibility control scan incomplete"
                    chips.isEmpty() -> "Gboard exposes no recognized image clipboard control"
                    chips.size > 1 -> "Gboard exposes multiple possible image controls"
                    else -> "Image control found, but refresh after clipboard write could not be verified"
                }
            }
            if (reason != null) result(DropOutcome.UNSUPPORTED, "$reason; image copied, no action dispatched")
            else result(DropOutcome.CANCELLED, "Original editor or clipboard changed; image copied")
        } else {
            val reason = onServiceThread {
                if (!verifiedFocus(prepared.target, methodId, tapped) || !clipboardUnchanged(prepared.label) ||
                    !noObservedSelectionMenu(prepared.target)) return@onServiceThread null
                val menus = findPasteMenus(prepared.target)
                val eligible = menus?.let { freshPasteControls(it, priorMenus) }
                when {
                    !gestureMenuSafe(prepared.target) -> "Context menu did not establish a safe caret"
                    menus == null -> "Context menu accessibility scan incomplete"
                    menus.isEmpty() -> "No accessible Paste control exposed"
                    eligible.isNullOrEmpty() -> "Paste control matches the pre-gesture baseline"
                    (eligible?.size ?: 0) > 1 -> "Multiple distinct accessible Paste controls"
                    else -> "Paste control discovered but could not be revalidated for dispatch"
                }
            }
            // No Paste click was dispatched; retain the image and allow independently
            // configured methods to check their own prerequisites.
            if (reason != null) result(DropOutcome.UNSUPPORTED, "$reason; image copied, no insertion dispatched")
            else result(DropOutcome.CANCELLED, "Editor, selection or clipboard changed; image copied")
        }
    }

    /** A single user-initiated tap within an independently revalidated field; no blind coordinates. */
    private fun verifiedPoint(target: DropTarget, evidence: DropEvidence?): Pair<Float, Float> {
        val x = evidence?.x
        val y = evidence?.y
        return if (x != null && y != null && contains(target, x, y)) x to y
        else (target.left + target.right) / 2f to (target.top + target.bottom) / 2f
    }

    private fun tapVerifiedEditor(target: DropTarget, evidence: DropEvidence?): Boolean {
        val latch = CountDownLatch(1)
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        val dispatched = onServiceThread {
            if (!withMatching(target) { _, node -> caret(node) != CaretEvidence.SELECTED })
                return@onServiceThread false
            val (x, y) = verifiedPoint(target, evidence)
            val actual = targetAtRelease(x, y)
            if (actual == null || !sameDropTarget(target, actual)) return@onServiceThread false
            dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(
                Path().apply { moveTo(x, y) }, 0L, 70L)).build(), object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { completed.set(true); latch.countDown() }
                override fun onCancelled(gestureDescription: GestureDescription?) { latch.countDown() }
            }, main)
        }
        if (dispatched != true || !latch.await(1, TimeUnit.SECONDS) || !completed.get()) return false
        Thread.sleep(100)
        return onServiceThread { verifiedFocus(target, DropMethodIds.IME, true) && noObservedSelectionMenu(target) } == true
    }

    private fun clipboardUnchanged(label: String): Boolean {
        val current = runCatching { (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
            .primaryClipDescription?.label?.toString() }.getOrNull()
        return current == null || current == label
    }

    private fun findKeyboardChip(): ActionRef? = findKeyboardChips()?.singleOrNull()

    private fun gboardSelected(): Boolean = android.provider.Settings.Secure.getString(contentResolver,
        android.provider.Settings.Secure.DEFAULT_INPUT_METHOD).orEmpty().startsWith("com.google.android.inputmethod.latin/")

    private fun keyboardVisible(): Boolean {
        val open = windows.orEmpty()
        return try { open.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
        finally { open.forEach { it.recycle() } }
    }

    private fun findKeyboardChips(): Set<ActionRef>? {
        if (!gboardSelected()) return emptySet()
        return findActions(IMAGE_CHIP_LABELS, keyboard = true)
    }

    private fun noObservedSelectionMenu(target: DropTarget): Boolean =
        findSelectionMenus(target)?.any { it.proof != "near_editor" } != true

    private fun gestureMenuSafe(target: DropTarget): Boolean {
        var safe = false
        withMatching(target) { _, node ->
            safe = when (caret(node)) {
                CaretEvidence.SELECTED -> false
                CaretEvidence.UNKNOWN -> editorEmpty(node) || findSelectionMenus(target)?.isEmpty() == true
                else -> true
            }
            true
        }
        return safe
    }

    private fun findSelectionMenus(target: DropTarget): Set<ActionRef>? = findActions(
        setOf("cut", "copy", "вырезать", "копировать", getString(android.R.string.cut).trim().lowercase(),
            getString(android.R.string.copy).trim().lowercase()), keyboard = false, target = target)

    private fun freshPasteControls(menus: Set<ActionRef>, baseline: Set<ActionRef>): List<ActionRef> {
        val fresh = menus.filterNot { menu -> baseline.any { it.sameControl(menu) } }
        // A newly exposed platform/context popup is stronger evidence than a
        // generic nearby app label. Distinct verified popup buttons remain ambiguous.
        val popup = fresh.filter { it.proof != "near_editor" }
        return popup.ifEmpty { fresh }
    }

    private fun findPasteMenu(target: DropTarget, baseline: Set<ActionRef>): ActionRef? =
        findPasteMenus(target)?.let { freshPasteControls(it, baseline).singleOrNull() }

    private fun findPasteMenus(target: DropTarget): Set<ActionRef>? = findActions(
        setOf("paste", "вставить", getString(android.R.string.paste).trim().lowercase()),
        keyboard = false, target = target)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + .5f).toInt()

    private fun nearEditor(target: DropTarget): Rect = Rect(target.left, target.top, target.right, target.bottom).apply {
        inset(-dp(48), -dp(160))
    }

    private fun actionable(node: AccessibilityNodeInfo): Boolean =
        node.isClickable || node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }

    /**
     * Search the actual IME or contextual popup separately. The user's invoked
     * popup may be a custom layout, not Android's floating-toolbar resource IDs.
     * Same-window generic labels are candidates only after the long-press baseline.
     */
    private fun findActions(labels: Set<String>, keyboard: Boolean, target: DropTarget? = null): Set<ActionRef>? {
        val matches = linkedSetOf<ActionRef>()
        val open = windows.orEmpty()
        try {
            val area = target?.let(::nearEditor)
            val targetLayer = open.firstOrNull { it.id == target?.windowId }?.layer
            for (window in open.sortedByDescending { it.layer }) {
                if (keyboard && window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                if (!keyboard && (targetLayer == null || window.layer < targetLayer ||
                    window.type !in setOf(AccessibilityWindowInfo.TYPE_APPLICATION, AccessibilityWindowInfo.TYPE_SYSTEM))) continue
                val windowBounds = Rect().also(window::getBoundsInScreen)
                if (area != null && !Rect.intersects(area, windowBounds)) continue
                val root = window.root ?: continue
                try {
                    val pkg = root.packageName?.toString() ?: continue
                    if (keyboard && pkg != GBOARD_PACKAGE) continue
                    if (!keyboard && pkg != target?.packageName && pkg != "android") continue
                    val popup = !keyboard && window.id != target?.windowId &&
                        windowBounds.height() <= dp(300) && windowBounds.width() <= area!!.width() + dp(100)
                    val budget = newScanBudget()
                    scanAction(root, pkg, labels, keyboard, popup, area, 0, budget, matches)
                    // An incomplete search cannot prove uniqueness among matching controls.
                    if (budget[0] <= 0) return null
                } finally { root.recycle() }
            }
        } finally { open.forEach { it.recycle() } }
        return canonicalActions(matches)
    }

    private fun metadataId(node: AccessibilityNodeInfo): String = node.viewIdResourceName.orEmpty().lowercase(java.util.Locale.ROOT)

    private fun frameworkMenu(node: AccessibilityNodeInfo): Boolean {
        val id = metadataId(node)
        return id in setOf("android:id/paste", "android:id/cut", "android:id/copy", "android:id/menu_item_text") ||
            id.startsWith("android:id/floating_toolbar") || node.className?.toString()?.contains("MenuItem", true) == true
    }

    private fun imagePreview(node: AccessibilityNodeInfo, depth: Int = 0): Boolean {
        if (depth > 3 || !node.isVisibleToUser || node.isEditable || node.isPassword || isSensitive(node)) return false
        val id = metadataId(node)
        if (node.className?.toString()?.contains("Image", true) == true ||
            id.contains("thumbnail") || id.contains("preview") || id.contains("clipboard")) return true
        for (i in 0 until node.childCount.coerceAtMost(12)) {
            val child = node.getChild(i) ?: continue
            try { if (imagePreview(child, depth + 1)) return true } finally { child.recycle() }
        }
        return false
    }

    private fun scanAction(node: AccessibilityNodeInfo, pkg: String, labels: Set<String>, keyboard: Boolean,
        popup: Boolean, area: Rect?, depth: Int, budget: IntArray, matches: MutableSet<ActionRef>) {
        // A popup wrapper can be marked invisible while its child controls are
        // visible. Do not prune their subtree on the wrapper's visibility alone.
        if (isSensitive(node) || node.isPassword || isEditor(node) || isPasswordInputType(node.inputType)) return
        val nodeBounds = Rect().also(node::getBoundsInScreen)
        if (area != null && node.isVisibleToUser && !nodeBounds.isEmpty && !Rect.intersects(area, nodeBounds)) return
        if (depth > MAX_TREE_DEPTH || budget[0]-- <= 0 || node.childCount > MAX_CHILDREN) {
            budget[0] = 0
            return
        }
        val label = sequenceOf(node.contentDescription, node.text).mapNotNull { knownControlLabel(it?.toString(), labels) }.firstOrNull()
        if (label != null && node.isVisibleToUser && node.isEnabled && !nodeBounds.isEmpty) {
            var control: AccessibilityNodeInfo? = node
            var level = 0
            var platform = frameworkMenu(node)
            var clipboard = metadataId(node).contains("clipboard")
            var knownKeyboardLabelInChip = false
            try {
                while (control != null && level <= 4) {
                    val c = control
                    val bounds = Rect().also(c::getBoundsInScreen)
                    if (c.windowId != node.windowId || c.packageName?.toString() != pkg || !c.isVisibleToUser ||
                        !c.isEnabled || c.isEditable || c.isPassword || isSensitive(c) || isPasswordInputType(c.inputType)) break
                    platform = platform || frameworkMenu(c)
                    val id = metadataId(c)
                    clipboard = clipboard || id.contains("clipboard")
                    val bounded = !bounds.isEmpty && bounds.width() <= dp(360) && bounds.height() <= dp(120) &&
                        (area == null || Rect.intersects(area, bounds))
                    val keyboardProof = keyboard && bounded && keyboardImageControlEvidence(
                        label in EXPLICIT_IMAGE_PASTE_LABELS, clipboard,
                        label !in EXPLICIT_IMAGE_PASTE_LABELS && !clipboard && imagePreview(c))
                    if (keyboardProof && bounds.contains(nodeBounds)) knownKeyboardLabelInChip = true
                    if (bounded && actionable(c)) {
                        val proof = if (keyboard) {
                            if (keyboardProof) "keyboard_image" else null
                        } else if (platform) "platform_menu" else if (popup) "context_popup"
                        else if (bounds.width() <= dp(200) && bounds.height() <= dp(64)) "near_editor" else null
                        if (proof != null && hasSafeAncestors(c)) {
                            matches += ActionRef(c.windowId, pkg, bounds, c.viewIdResourceName, label, proof, c.className?.toString())
                            break
                        }
                        // A clickable label may lack image metadata while its enclosing
                        // clipboard chip contains the image preview. Keep inspecting parents.
                    }
                    val next = c.parent
                    if (c !== node) c.recycle()
                    control = next
                    level++
                }
                // A custom popup may expose a small, exact label but omit CLICK.
                // Its fresh, bounded popup window and visible label are evidence
                // for a coordinate tap; never do this for arbitrary app text or IME text.
                if ((if (keyboard) knownKeyboardLabelInChip else popup) &&
                    matches.none { it.windowId == node.windowId && it.label == label && Rect.intersects(it.bounds, nodeBounds) } &&
                    nodeBounds.width() <= dp(240) && nodeBounds.height() <= dp(96) && hasSafeAncestors(node)) {
                    matches += ActionRef(node.windowId, pkg, nodeBounds, node.viewIdResourceName, label,
                        if (keyboard) "keyboard_image" else "context_popup", node.className?.toString(), true)
                }
            } finally { if (control !== node) control?.recycle() }
        }
        for (index in 0 until node.childCount.coerceAtMost(MAX_CHILDREN)) {
            val child = node.getChild(index) ?: continue
            try { scanAction(child, pkg, labels, keyboard, popup, area, depth + 1, budget, matches) } finally { child.recycle() }
        }
    }

    private data class ClickDispatch(val direct: Boolean?, val latch: CountDownLatch? = null,
        val completed: java.util.concurrent.atomic.AtomicBoolean? = null) {
        fun accepted(): Boolean = direct ?: (latch?.await(2, TimeUnit.SECONDS) == true && completed?.get() == true)
    }

    private fun clickAction(expected: ActionRef, methodId: String): ClickDispatch? {
        val open = windows.orEmpty()
        try {
            val window = open.firstOrNull { it.id == expected.windowId &&
                (if (methodId == DropMethodIds.IME) it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD else
                    it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_SYSTEM) } ?: return null
            val root = window.root ?: return null
            try {
                if (root.packageName?.toString() != expected.packageName) return null
                val control = findActionNode(root, expected, 0, newScanBudget()) ?: return null
                try {
                    if (!control.refresh() || Rect().also(control::getBoundsInScreen) != expected.bounds ||
                        !control.isEnabled || !control.isVisibleToUser ||
                        (!actionable(control) && !expected.coordinateOnly) || control.isEditable || control.isPassword ||
                        isSensitive(control) || !hasSafeAncestors(control) || !hasControlLabel(control, expected.label)) return null
                    val x = expected.bounds.exactCenterX()
                    val y = expected.bounds.exactCenterY()
                    if (ScreenshotOverlay.coversPoint(x, y)) return null
                    if (control.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                        return ClickDispatch(control.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    if (frontWindow(open, x, y)?.id != expected.windowId) return null
                    val latch = CountDownLatch(1)
                    val completed = java.util.concurrent.atomic.AtomicBoolean(false)
                    val dispatched = dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(
                        Path().apply { moveTo(x, y) }, 0L, 70L)).build(), object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) { completed.set(true); latch.countDown() }
                        override fun onCancelled(gestureDescription: GestureDescription?) { latch.countDown() }
                    }, main)
                    return if (dispatched) ClickDispatch(null, latch, completed) else null
                }
                finally { if (control !== root) control.recycle() }
            } finally { root.recycle() }
        } finally { open.forEach { it.recycle() } }
    }

    /** Recheck the exact allow-listed label on the same bounded control immediately
     * before dispatch, including text exposed by a descendant of a clickable parent. */
    private fun hasControlLabel(node: AccessibilityNodeInfo, label: String, depth: Int = 0): Boolean {
        if (depth > 4 || node.isEditable || node.isPassword || isSensitive(node) ||
            isPasswordInputType(node.inputType)) return false
        if (node.isVisibleToUser && sequenceOf(node.text, node.contentDescription)
                .any { knownControlLabel(it?.toString(), setOf(label)) == label }) return true
        for (index in 0 until node.childCount.coerceAtMost(16)) {
            val child = node.getChild(index) ?: continue
            try { if (hasControlLabel(child, label, depth + 1)) return true } finally { child.recycle() }
        }
        return false
    }

    private fun findActionNode(node: AccessibilityNodeInfo, ref: ActionRef, depth: Int, budget: IntArray): AccessibilityNodeInfo? {
        val matches = mutableListOf<AccessibilityNodeInfo>()
        var truncated = false
        fun collect(current: AccessibilityNodeInfo, level: Int) {
            if (current.isEditable || current.isPassword || isSensitive(current) || isPasswordInputType(current.inputType)) return
            val bounds = Rect().also(current::getBoundsInScreen)
            if (current.isVisibleToUser && !bounds.isEmpty && !Rect.intersects(bounds, ref.bounds)) return
            if (level > MAX_TREE_DEPTH || budget[0]-- <= 0 || current.childCount > MAX_CHILDREN) {
                truncated = true
                return
            }
            if ((if (ref.coordinateOnly)
                sequenceOf(current.text, current.contentDescription).any { knownControlLabel(it?.toString(), setOf(ref.label)) == ref.label }
                else actionable(current)) &&
                current.isVisibleToUser && current.isEnabled && current.viewIdResourceName == ref.viewId && current.className?.toString() == ref.className &&
                current.packageName?.toString() == ref.packageName &&
                Rect().also(current::getBoundsInScreen) == ref.bounds &&
                hasControlLabel(current, ref.label)) {
                if (matches.none { it == current }) {
                    @Suppress("DEPRECATION")
                    matches.add(AccessibilityNodeInfo.obtain(current))
                }
            }
            if (matches.size > 1) return
            for (index in 0 until current.childCount) {
                val child = current.getChild(index) ?: continue
                try { collect(child, level + 1) } finally { child.recycle() }
                if (matches.size > 1) break
            }
        }
        try { collect(node, depth) } catch (error: Throwable) {
            matches.forEach { it.recycle() }
            throw error
        }
        val single = if (truncated) null else matches.singleOrNull()
        matches.filter { it !== single }.forEach { it.recycle() }
        return single
    }

    override fun currentImageNodeCount(packageName: String): Int? = onServiceThread {
        imageCountForPackage(packageName)
    }

    private fun imageCountForPackage(packageName: String): Int? {
        val root = rootForPackage(packageName) ?: return null
        try { return if (root.packageName?.toString() == packageName) countImageNodes(root, 0, newScanBudget()) else null }
        finally { root.recycle() }
    }

    private fun rootForPackage(packageName: String?, windowId: Int = -1): AccessibilityNodeInfo? {
        if (packageName == null || packageName == this.packageName) return null
        val openWindows = windows.orEmpty()
        try {
            val foreground = applicationWindows(openWindows)
            val packageInForeground = foreground.any { window ->
                val root = window.root ?: return@any false
                try { root.packageName?.toString() == packageName } finally { root.recycle() }
            }
            if (!packageInForeground) return null
            val candidates = if (windowId == -1) foreground else foreground.filter { it.id == windowId }
            for (window in candidates) {
                val root = window.root ?: continue
                if (root.packageName?.toString() == packageName) return root
                root.recycle()
            }
            return null
        } finally { openWindows.forEach { it.recycle() } }
    }

    private fun findMatchingEditable(node: AccessibilityNodeInfo, target: DropTarget, depth: Int, budget: IntArray): AccessibilityNodeInfo? {
        val matches = mutableListOf<AccessibilityNodeInfo>()
        var incomplete = false
        fun collect(current: AccessibilityNodeInfo, level: Int) {
            if (!current.isVisibleToUser || current.isPassword || isSensitive(current) || matches.size > 1) return
            if (level > MAX_TREE_DEPTH || budget[0]-- <= 0) { incomplete = true; return }
            if (current.childCount > MAX_CHILDREN) incomplete = true
            if (isEditor(current) && sameDropTarget(target, current.toDropTarget(target.packageName), uniqueResourceMatch = true)) {
                @Suppress("DEPRECATION")
                matches.add(AccessibilityNodeInfo.obtain(current))
            }
            for (index in 0 until current.childCount.coerceAtMost(MAX_CHILDREN)) {
                if (matches.size > 1) break
                val child = current.getChild(index) ?: continue
                try { collect(child, level + 1) } finally { child.recycle() }
            }
        }
        try { collect(node, depth) } catch (error: Throwable) {
            matches.forEach { it.recycle() }
            throw error
        }
        val single = if (incomplete) null else matches.singleOrNull()
        matches.filter { it !== single }.forEach { it.recycle() }
        return single
    }

    private fun countImageNodes(node: AccessibilityNodeInfo, depth: Int, budget: IntArray): Int {
        if (depth > MAX_TREE_DEPTH || budget[0]-- <= 0 || !node.isVisibleToUser || isSensitive(node) || node.isPassword) return 0
        var count = if (node.className?.toString()?.contains("Image", ignoreCase = true) == true) 1 else 0
        for (index in 0 until node.childCount.coerceAtMost(MAX_CHILDREN)) {
            val child = node.getChild(index) ?: continue
            count += try { countImageNodes(child, depth + 1, budget) } finally { child.recycle() }
        }
        return count
    }

    private fun <T> onServiceThread(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var result: T? = null
        var failure: Throwable? = null
        val latch = CountDownLatch(1)
        val state = AtomicInteger(0) // pending, running, or cancelled before execution
        main.post {
            if (!state.compareAndSet(0, 1)) {
                latch.countDown()
                return@post
            }
            try { result = block() } catch (error: Throwable) { failure = error } finally { latch.countDown() }
        }
        if (!latch.await(1, TimeUnit.SECONDS)) {
            if (state.compareAndSet(0, 2)) return null
            if (!latch.await(2, TimeUnit.SECONDS)) throw IllegalStateException("Accessibility action still running; outcome uncertain")
        }
        failure?.let { throw it }
        return result
    }

    private fun refreshFocusedCandidate() {
        lastFocusScanAt = SystemClock.uptimeMillis()
        candidate = null
        val budget = newScanBudget()
        val openWindows = windows.orEmpty()
        try {
            val allowed = applicationWindows(openWindows)
            val platform = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (platform != null) try {
                if (allowed.any { it.id == platform.windowId } &&
                    isEditor(platform, platformFocused = true) && hasSafeAncestors(platform)) {
                    candidate = platform.toDropTarget(platform.packageName?.toString(), platformFocused = true)
                    return
                }
            } finally { platform.recycle() }
            for (window in allowed) {
                val root = window.root ?: continue
                try {
                    if (root.packageName?.toString() == packageName) continue
                    val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    if (focused != null) {
                        try {
                            if (isEditor(focused, platformFocused = true) && hasSafeAncestors(focused))
                                candidate = focused.toDropTarget(root.packageName?.toString(), platformFocused = true)
                        } finally { if (focused !== root) focused.recycle() }
                    }
                    if (candidate == null) candidate = findFocusedEditableTarget(root, 0, budget)
                    if (candidate != null) return
                } finally { root.recycle() }
            }
        } finally { openWindows.forEach { it.recycle() } }
    }

    private fun findFocusedEditableTarget(node: AccessibilityNodeInfo, depth: Int, budget: IntArray): DropTarget? {
        if (depth > MAX_TREE_DEPTH || budget[0]-- <= 0 || !node.isVisibleToUser || isSensitive(node) || node.isPassword) return null
        if (isEditor(node) && node.isFocused && hasSafeAncestors(node)) {
            return node.toDropTarget(node.packageName?.toString())
        }
        for (index in 0 until node.childCount.coerceAtMost(MAX_CHILDREN)) {
            val child = node.getChild(index) ?: continue
            val found = try { findFocusedEditableTarget(child, depth + 1, budget) } finally { child.recycle() }
            if (found != null) return found
        }
        return null
    }

    private fun findEditableTarget(node: AccessibilityNodeInfo, depth: Int, packageHint: String?, budget: IntArray): DropTarget? {
        if (depth > MAX_TREE_DEPTH || budget[0]-- <= 0 || !node.isVisibleToUser || isSensitive(node)) return null
        if (isEditor(node)) {
            return node.toDropTarget(packageHint)
        }
        for (index in 0 until node.childCount.coerceAtMost(MAX_CHILDREN)) {
            val child = node.getChild(index) ?: continue
            val found = try { findEditableTarget(child, depth + 1, packageHint, budget) } finally { child.recycle() }
            if (found != null) return found
        }
        return null
    }

    private fun AccessibilityNodeInfo.toDropTarget(packageNameHint: String?, platformFocused: Boolean = false): DropTarget {
        val bounds = Rect().also(::getBoundsInScreen)
        return DropTarget(
            packageName = packageName?.toString() ?: packageNameHint,
            left = bounds.left, top = bounds.top, right = bounds.right, bottom = bounds.bottom,
            editable = isEditor(this, platformFocused),
            focused = platformFocused || isFocused,
            windowId = windowId,
            viewId = viewIdResourceName,
            uniqueId = if (Build.VERSION.SDK_INT >= 33) uniqueId else null,
            observedAtMs = SystemClock.uptimeMillis(),
        )
    }

    private fun applicationWindows(open: List<AccessibilityWindowInfo>): List<AccessibilityWindowInfo> {
        val sorted = open.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.sortedByDescending { it.layer }
        val primary = sorted.firstOrNull { it.isActive && it.isFocused } ?: sorted.firstOrNull { it.isFocused }
            ?: sorted.firstOrNull { it.isActive } ?: sorted.firstOrNull() ?: return emptyList()
        fun owner(window: AccessibilityWindowInfo): String? {
            val root = window.root ?: return null
            return try { root.packageName?.toString() } finally { root.recycle() }
        }
        // A contextual popup can take active-window state from its own editor.
        // Keep only windows of that foreground app, never a background package.
        val pkg = owner(primary) ?: return emptyList()
        if (pkg == packageName) return emptyList()
        return sorted.filter { owner(it) == pkg }
    }

    private fun isEditor(node: AccessibilityNodeInfo, platformFocused: Boolean = false): Boolean {
        if (!node.isVisibleToUser || !node.isEnabled || node.isPassword || isSensitive(node) ||
            isPasswordInputType(node.inputType)) return false
        return editorActionEvidence(node.isEditable, node.className?.toString(), node.isFocusable,
            platformFocused || node.isFocused,
            (node.inputType and android.text.InputType.TYPE_MASK_CLASS) == android.text.InputType.TYPE_CLASS_TEXT,
            node.actionList.map { it.id }.toSet()) ||
            (platformFocused && Build.VERSION.SDK_INT >= 33 && inputFieldMatches(node))
    }

    @android.annotation.TargetApi(33)
    private fun inputFieldMatches(node: AccessibilityNodeInfo): Boolean {
        val ime = inputMethod ?: return false
        if (!ime.currentInputStarted || ime.currentInputConnection == null) return false
        val info = ime.currentInputEditorInfo ?: return false
        if (info.packageName != node.packageName?.toString() || info.fieldId <= 0 ||
            info.inputType == android.text.InputType.TYPE_NULL || isPasswordInputType(info.inputType)) return false
        val resourceId = node.viewIdResourceName ?: return false
        val resolved = runCatching { packageManager.getResourcesForApplication(info.packageName)
            .getIdentifier(resourceId, null, null) }.getOrNull()
        return resolved == info.fieldId
    }

    private fun inputFocused(node: AccessibilityNodeInfo): Boolean {
        if (node.isFocused) return true
        val root = rootForPackage(node.packageName?.toString(), node.windowId) ?: return false
        try {
            val focused = focusInWindow(root, node.windowId) ?: return false
            return try { focused == node && focused.windowId == node.windowId }
            finally { if (focused !== node && focused !== root) focused.recycle() }
        } finally { if (root !== node) root.recycle() }
    }

    private fun focusInWindow(root: AccessibilityNodeInfo, windowId: Int, requireEditor: Boolean = true): AccessibilityNodeInfo? {
        val direct = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (direct != null) {
            if (direct.windowId == windowId && (!requireEditor || isEditor(direct, platformFocused = true))) return direct
            if (direct !== root) direct.recycle()
        }
        return root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
    }

    private fun hasSafeAncestors(node: AccessibilityNodeInfo): Boolean {
        var parent = node.parent
        var depth = 0
        while (parent != null) {
            val current = parent
            try {
                if (++depth > MAX_TREE_DEPTH || current.isPassword || isSensitive(current) ||
                    com.redbolt.screenshot.drop.isPasswordInputType(current.inputType)) return false
                parent = current.parent
            } finally { current.recycle() }
        }
        return true
    }

    private fun isSensitive(node: AccessibilityNodeInfo): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && node.isAccessibilityDataSensitive

    override fun captureDiagnostics(request: DropRequest): JSONObject? = onServiceThread {
        val result = JSONObject().put("service", readiness(this))
        if (Build.VERSION.SDK_INT >= 33) {
            val ime = inputMethod
            val info = ime?.currentInputEditorInfo
            result.put("activeInput", JSONObject().put("started", ime?.currentInputStarted == true)
                .put("connectionAvailable", ime?.currentInputConnection != null)
                .put("package", sanitizedIdentifier(info?.packageName))
                .put("fieldIdAvailable", (info?.fieldId ?: 0) > 0)
                .put("reportedCaret", if (info != null && !isPasswordInputType(info.inputType)) reportedInputCaret.name else "REDACTED")
                .put("protected", info?.let { isPasswordInputType(it.inputType) }))
        }
        val windowList = JSONArray()
        val open = windows.orEmpty()
        var truncated = false
        try {
            for (window in open.sortedByDescending { it.layer }.take(12)) {
                val bounds = Rect().also(window::getBoundsInScreen)
                val entry = JSONObject().put("id", window.id).put("type", window.type).put("layer", window.layer)
                    .put("active", window.isActive).put("focused", window.isFocused)
                    .put("bounds", rectJson(bounds))
                if (Build.VERSION.SDK_INT >= 30) {
                    val region = Region().also(window::getRegionInScreen)
                    val iterator = android.graphics.RegionIterator(region)
                    val parts = JSONArray()
                    val part = Rect()
                    while (parts.length() < 12 && iterator.next(part)) parts.put(rectJson(part))
                    entry.put("region", parts)
                }
                val root = window.root
                if (root != null) try {
                    entry.put("package", sanitizedIdentifier(root.packageName?.toString()))
                    if (window.type in setOf(AccessibilityWindowInfo.TYPE_APPLICATION,
                            AccessibilityWindowInfo.TYPE_INPUT_METHOD, AccessibilityWindowInfo.TYPE_SYSTEM)) {
                        val budget = intArrayOf(if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) 110 else 85)
                        entry.put("root", describeNode(root, 0, budget))
                        truncated = truncated || budget[0] <= 0
                        val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                        if (focus != null) try {
                            entry.put("inputFocus", if (hasSafeAncestors(focus)) describeNode(focus, 0, intArrayOf(12))
                                else JSONObject().put("redactedSensitiveBranch", true))
                        }
                        finally { if (focus !== root) focus.recycle() }
                    }
                } finally { root.recycle() }
                windowList.put(entry)
            }
            result.put("windows", windowList).put("truncated", truncated || open.size > 12)
        } finally { open.forEach { it.recycle() } }
        result
    }

    private fun rectJson(rect: Rect) = JSONArray(listOf(rect.left, rect.top, rect.right, rect.bottom))

    private fun describeNode(node: AccessibilityNodeInfo, depth: Int, budget: IntArray): JSONObject {
        if (depth > 14 || budget[0]-- <= 0) return JSONObject().put("truncated", true)
        if (node.isPassword || isSensitive(node) || isPasswordInputType(node.inputType))
            return JSONObject().put("redactedSensitiveBranch", true)
        val result = JSONObject().put("class", sanitizedIdentifier(node.className?.toString()))
            .put("resourceId", sanitizedIdentifier(node.viewIdResourceName))
            .put("bounds", rectJson(Rect().also(node::getBoundsInScreen)))
            .put("editable", node.isEditable).put("focusable", node.isFocusable)
            .put("inputFocused", node.isFocused).put("accessibilityFocused", node.isAccessibilityFocused)
            .put("clickable", node.isClickable).put("visible", node.isVisibleToUser).put("enabled", node.isEnabled)
            .put("editorCandidate", isEditor(node)).put("caret", caret(node).name)
            .put("hintAvailable", node.hintText != null)
            .put("emptyEditor", isEditor(node) && editorEmpty(node))
            .put("actionIds", JSONArray(node.actionList.map { it.id }))
        // Export only allow-listed control categories, never arbitrary labels or text.
        if (!isEditor(node) && (actionable(node) || frameworkMenu(node) ||
                node.packageName?.toString() == GBOARD_PACKAGE)) {
            val labels = IMAGE_CHIP_LABELS + setOf("paste", "вставить", "cut", "вырезать", "copy", "копировать",
                getString(android.R.string.paste).trim().lowercase(java.util.Locale.ROOT))
            sequenceOf(node.contentDescription, node.text).mapNotNull { knownControlLabel(it?.toString(), labels) }
                .firstOrNull()?.let { result.put("controlLabel", it) }
        }
        val children = JSONArray()
        for (i in 0 until node.childCount.coerceAtMost(32)) {
            if (budget[0] <= 0) break
            val child = node.getChild(i) ?: continue
            try { children.put(describeNode(child, depth + 1, budget)) } finally { child.recycle() }
        }
        if (children.length() > 0) result.put("children", children)
        if (node.childCount > 32 || budget[0] <= 0 || depth >= 14 && node.childCount > 0) result.put("truncated", true)
        return result
    }

    private fun newScanBudget() = intArrayOf(MAX_SCANNED_NODES)

    companion object {
        private const val GBOARD_PACKAGE = "com.google.android.inputmethod.latin"
        private val EXPLICIT_IMAGE_PASTE_LABELS = setOf("paste image", "paste screenshot", "paste image from clipboard",
            "paste screenshot from clipboard", "вставить изображение", "вставить скриншот",
            "вставить изображение из буфера обмена", "вставить скриншот из буфера обмена")
        private val IMAGE_CHIP_LABELS = EXPLICIT_IMAGE_PASTE_LABELS + setOf("image", "screenshot", "изображение", "скриншот", "photo", "фото")
        private const val TARGET_MAX_AGE_MS = 1_500L
        private const val FOCUS_SCAN_INTERVAL_MS = 250L
        private const val DRAG_TARGET_MAX_AGE_MS = 2_500L
        private const val MAX_TREE_DEPTH = 24
        private const val MAX_CHILDREN = 100
        private const val MAX_SCANNED_NODES = 2_000
        @Volatile private var current: DropAccessibilityService? = null

        private val connectionState = MutableStateFlow("DISCONNECTED")
        val connectionUpdates = connectionState.asStateFlow()
        fun isConnected(): Boolean = current != null && TargetAccessRegistry.active === current && connectionState.value == "READY"
        fun activeService(): DropAccessibilityService? = current?.takeIf { isConnected() }
        fun readiness(context: android.content.Context): String = when {
            !isEnabled(context) -> "Disabled in Android"
            isConnected() -> "Connected — ready"
            connectionState.value == "INITIALIZATION_ERROR" -> "Initialization failed — switch service off/on in Android"
            connectionState.value == "CONNECTING" -> "Connecting — waiting for Android"
            else -> "Enabled in Android, not connected — switch service off/on and return"
        }
        fun lastDragTarget(): DropTarget? = TargetAccessRegistry.active?.lastDragTarget()
        fun clearLastDragTarget() { TargetAccessRegistry.active?.clearLastDragTarget() }
        fun isEnabled(context: android.content.Context): Boolean {
            val enabled = android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
            val expected = android.content.ComponentName(context, DropAccessibilityService::class.java)
            val globallyEnabled = android.provider.Settings.Secure.getInt(context.contentResolver,
                android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
            return globallyEnabled && enabled.split(':').any { android.content.ComponentName.unflattenFromString(it) == expected }
        }
        fun focusedTarget(): DropTarget? = TargetAccessRegistry.active?.focusedTarget()
        fun openSettings(context: android.content.Context) {
            context.startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

