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
import com.redbolt.screenshot.drop.safeCaret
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

    override fun onServiceConnected() {
        serviceInfo = serviceInfo.apply {
            eventTypes = AccessibilityEvent.TYPE_VIEW_FOCUSED or
                AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_WINDOWS_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            notificationTimeout = 60
        }
        current = this
        TargetAccessRegistry.active = this
        highlighter = AccessibilityTargetHighlighter(this)
        TargetHighlighterRegistry.factory = { highlighter }
        refreshFocusedCandidate()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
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
    }

    override fun onDestroy() {
        if (current === this) {
            current = null
            TargetAccessRegistry.active = null
            TargetHighlighterRegistry.factory = null
        }
        clearLastDragTarget()
        DropVerificationState.clearAll()
        candidate = null
        super.onDestroy()
    }

    override fun targetAt(x: Float, y: Float): DropTarget? {
        // The highlight and actual drop use the same foreground-window guard.
        if (ScreenshotOverlay.coversPoint(x, y)) return null
        val open = windows.orEmpty()
        try {
            val front = open.filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
                .sortedByDescending { it.layer }.firstOrNull {
                    val bounds = Rect().also(it::getBoundsInScreen)
                    bounds.contains(x.toInt(), y.toInt())
                } ?: return null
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
        return targetAt(x, y)
    }

    private fun contains(target: DropTarget, x: Float, y: Float): Boolean =
        x >= target.left && x < target.right && y >= target.top && y < target.bottom

    private fun findAt(node: AccessibilityNodeInfo, x: Float, y: Float, depth: Int, budget: IntArray): DropTarget? {
        if (depth > MAX_TREE_DEPTH || budget[0]-- <= 0 || !node.isVisibleToUser || isSensitive(node) || node.isPassword) return null
        val bounds = Rect().also(node::getBoundsInScreen)
        if (!bounds.contains(x.toInt(), y.toInt())) return null
        for (index in (0 until node.childCount.coerceAtMost(MAX_CHILDREN)).reversed()) {
            val child = node.getChild(index) ?: continue
            val result = try { findAt(child, x, y, depth + 1, budget) } finally { child.recycle() }
            if (result != null) return result
        }
        return if (isEditor(node)) node.toDropTarget(node.packageName?.toString()) else null
    }

    override fun focusedTarget(): DropTarget? = onServiceThread {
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
    private data class ActionRef(val windowId: Int, val packageName: String, val bounds: Rect, val viewId: String?, val label: String)

    private fun refusal(target: DropTarget, reason: String, copied: Boolean = false, fallback: Boolean = false) =
        PasteAttempt(false, 0, target.packageName.orEmpty(), "", false, fallback, copied, reason)

    private fun selectionSafe(node: AccessibilityNodeInfo): Boolean =
        safeCaret(node.textSelectionStart, node.textSelectionEnd, node.isShowingHintText)

    private fun withMatching(target: DropTarget, block: (AccessibilityNodeInfo, AccessibilityNodeInfo) -> Boolean): Boolean {
        if (TargetAccessRegistry.active !== this || !prefs.floatingPromptEnabled ||
            !android.provider.Settings.canDrawOverlays(this)) return false
        val root = rootForPackage(target.packageName, target.windowId) ?: return false
        try {
            // Search the original window's platform input focus directly before tree
            // traversal; virtual editors are not always children of the reported root.
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null) {
                try {
                    // A distinct unique ID, or an overlapping resource/geometry match,
                    // is sufficient only for the actual platform input focus.
                    if (isEditor(focused) && hasSafeAncestors(focused) && focused.isFocused &&
                        sameDropTarget(target, focused.toDropTarget(root.packageName?.toString())))
                        return block(root, focused)
                    // If the original target was focused but focus has moved, do not
                    // refocus a different field during an in-flight insertion.
                    if (target.focused) {
                        val match = findMatchingEditable(root, target, 0, newScanBudget())
                        try {
                            if (match != null && match == focused && match.isFocused)
                                return block(root, match)
                            return false
                        } finally { match?.recycle() }
                    }
                } finally { if (focused !== root) focused.recycle() }
            }
            val node = findMatchingEditable(root, target, 0, newScanBudget()) ?: return false
            try {
                if (target.focused && !node.isFocused) return false
                return block(root, node)
            } finally { if (node !== root) node.recycle() }
        } finally { root.recycle() }
    }

    private fun focusProblem(target: DropTarget): String? {
        var problem: String? = "Original editor could not be matched in its foreground window"
        withMatching(target) { _, node ->
            problem = when {
                node.textSelectionStart >= 0 && node.textSelectionEnd >= 0 &&
                    node.textSelectionStart != node.textSelectionEnd -> "Editor contains selected text"
                node.isFocused && !selectionSafe(node) -> "Editor found but caret safety unavailable (selection range or hint not exposed)"
                node.isFocused -> null
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) -> null
                else -> "Editor found but Android refused input focus"
            }
            true
        }
        return problem
    }

    private fun verifiedFocus(target: DropTarget): Boolean = withMatching(target) { _, node ->
        node.isFocused && selectionSafe(node)
    }

    private fun prepare(target: DropTarget, uri: Uri): Prepared? {
        var result: Prepared? = null
        withMatching(target) { root, node ->
            if (!node.isFocused || !selectionSafe(node)) return@withMatching false
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return@withMatching false
            val label = "BoltShot-" + java.util.UUID.randomUUID()
            ScreenshotRepository(this).protectUri(uri)
            val snapshot = node.toDropTarget(target.packageName)
            val before = countImageNodes(root, 0, newScanBudget())
            clipboard.setPrimaryClip(ClipData.newUri(contentResolver, label, uri))
            result = Prepared(snapshot, before, label)
            true
        }
        return result
    }

    override fun pasteImage(target: DropTarget, uri: Uri, mimeType: String): PasteAttempt? {
        if (!mimeType.startsWith("image/")) return refusal(target, "Unsupported image MIME type", fallback = true)
        val focus = onServiceThread { focusProblem(target) ?: "" }
        if (focus == null) return refusal(target, "Timed out before requesting input focus")
        if (focus.isNotEmpty()) return refusal(target, focus)
        if (!target.focused) Thread.sleep(120)
        val prepared = onServiceThread { prepare(target, uri) }
            ?: return refusal(target, "Focused editor changed, selected text or clipboard unavailable before paste")
        // Receiving widgets update accessibility paste actions asynchronously after clipboard changes.
        Thread.sleep(100)
        return onServiceThread {
            var result: PasteAttempt? = null
            val valid = withMatching(prepared.target) { _, fresh ->
                if (!fresh.refresh() || !fresh.isFocused || !selectionSafe(fresh)) return@withMatching false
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
            if (!valid) refusal(target, "Image copied but target changed before ACTION_PASTE", copied = true)
            else result ?: refusal(target, "Image copied; paste action not available", copied = true, fallback = true)
        } ?: refusal(target, "Timed out after clipboard preparation; no further insertion is safe", copied = true)
    }

    override fun alternativePaste(target: DropTarget, uri: Uri, mimeType: String, methodId: String): DropResult {
        fun result(outcome: DropOutcome, reason: String) = DropResult(outcome, reason, methodId)
        if (!mimeType.startsWith("image/")) return result(DropOutcome.UNSUPPORTED, "Unsupported image MIME type")
        val focus = onServiceThread { focusProblem(target) ?: "" }
        if (focus == null) return result(DropOutcome.CANCELLED, "Timed out before requesting input focus")
        if (focus.isNotEmpty()) return result(DropOutcome.CANCELLED, focus)
        if (!target.focused) Thread.sleep(120)
        if (methodId == DropMethodIds.IME_COMMIT) {
            val dispatched = onServiceThread {
                if (!verifiedFocus(target)) return@onServiceThread result(DropOutcome.CANCELLED, "Original editor changed")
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
        val prior = if (methodId == DropMethodIds.IME) {
            onServiceThread { findKeyboardChips() }
                ?: return result(DropOutcome.UNSUPPORTED, "Could not inspect the current keyboard controls safely")
        } else emptySet()
        if (methodId == DropMethodIds.GESTURE) {
            val menus = onServiceThread { findPasteMenus(target) }
                ?: return result(DropOutcome.UNSUPPORTED, "Could not inspect current context menus safely")
            if (menus.isNotEmpty()) return result(DropOutcome.CANCELLED, "A Paste menu is already open; dismiss it before retrying")
        }
        val prepared = onServiceThread { prepare(target, uri) }
            ?: return result(DropOutcome.CANCELLED, "Editor focus or safe caret changed before copying")
        if (methodId == DropMethodIds.GESTURE) {
            val longClick = onServiceThread {
                var offered = false
                val matched = withMatching(prepared.target) { _, node ->
                    if (!node.isFocused || !selectionSafe(node)) return@withMatching false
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
                    if (!verifiedFocus(prepared.target)) return@onServiceThread false
                    val x = (prepared.target.left + prepared.target.right) / 2f
                    val y = (prepared.target.top + prepared.target.bottom) / 2f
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
                    return if (onServiceThread { verifiedFocus(prepared.target) && clipboardUnchanged(prepared.label) } == true)
                        result(DropOutcome.UNSUPPORTED, "Long press unavailable or editor obscured; no paste dispatched")
                    else result(DropOutcome.CANCELLED, "Editor or clipboard changed; no further insertion")
                }
                if (!latch.await(2, TimeUnit.SECONDS) || !completed.get())
                    return result(DropOutcome.CANCELLED, "Long press cancelled or timed out; image copied")
            }
        }
        val deadline = SystemClock.elapsedRealtime() + 1_600L
        while (SystemClock.elapsedRealtime() < deadline) {
            val action = onServiceThread {
                if (!verifiedFocus(prepared.target)) return@onServiceThread null
                val currentLabel = runCatching { (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClipDescription?.label?.toString() }.getOrNull()
                if (currentLabel != null && currentLabel != prepared.label) return@onServiceThread null
                if (methodId == DropMethodIds.IME) {
                    val chip = findKeyboardChip() ?: return@onServiceThread null
                    // A generic content-changed event (or an unchanged existing image chip)
                    // cannot prove that the suggestion represents the new clipboard image.
                    if (chip in prior) return@onServiceThread null
                    chip
                } else findPasteMenu(prepared.target)
            }
            if (action != null) {
                val clicked = onServiceThread {
                    if (!verifiedFocus(prepared.target)) return@onServiceThread null
                    val fresh = if (methodId == DropMethodIds.IME) findKeyboardChip() else findPasteMenu(prepared.target)
                    if (fresh != action) return@onServiceThread null
                    val label = runCatching { (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClipDescription?.label?.toString() }.getOrNull()
                    if (label != null && label != prepared.label) return@onServiceThread null
                    clickAction(action, methodId)
                }
                if (clicked != null) {
                    if (!clicked) return result(DropOutcome.UNCERTAIN, "Paste click dispatched but acknowledgement failed; no retry")
                    DropVerificationState.set(target.packageName.orEmpty(), prepared.before)
                    return result(DropOutcome.SUCCESS, "Paste control activated; verifying attachment")
                }
                return result(DropOutcome.CANCELLED, "Paste control or original editor changed before click")
            }
            Thread.sleep(100)
        }
        return if (methodId == DropMethodIds.IME) {
            if (onServiceThread { verifiedFocus(prepared.target) && clipboardUnchanged(prepared.label) } == true)
                result(DropOutcome.UNSUPPORTED, "No fresh accessible Gboard image chip; image copied, no action dispatched")
            else result(DropOutcome.CANCELLED, "Original editor changed; image copied")
        } else result(DropOutcome.COPIED, "No unique accessible Paste menu action; paste manually if desired")
    }

    private fun clipboardUnchanged(label: String): Boolean {
        val current = runCatching { (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
            .primaryClipDescription?.label?.toString() }.getOrNull()
        return current == null || current == label
    }

    private fun findKeyboardChip(): ActionRef? = findKeyboardChips()?.singleOrNull()

    private fun findKeyboardChips(): Set<ActionRef>? = findActions(
        windowAllowed = { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD },
        packageAllowed = { it == "com.google.android.inputmethod.latin" },
        labels = IMAGE_CHIP_LABELS,
        keyboard = true,
    )

    private fun findPasteMenu(target: DropTarget): ActionRef? = findPasteMenus(target)?.singleOrNull()

    private fun findPasteMenus(target: DropTarget): Set<ActionRef>? = findActions(
        windowAllowed = { it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_SYSTEM },
        packageAllowed = { it == target.packageName || it == "android" },
        labels = setOf("paste", "вставить", getString(android.R.string.paste).trim().lowercase()),
        keyboard = false,
    )

    /**
     * Only inspect control labels in an IME or contextual menu. No editable node text,
     * credentials or clipboard payload is read. Exactly one distinct clickable control
     * is required. IDs / labels are never written to diagnostics.
     */
    private fun findActions(
        windowAllowed: (AccessibilityWindowInfo) -> Boolean,
        packageAllowed: (String) -> Boolean,
        labels: Set<String>,
        keyboard: Boolean,
    ): Set<ActionRef>? {
        val matches = linkedSetOf<ActionRef>()
        val open = windows.orEmpty()
        try {
            for (window in open) {
                if (!windowAllowed(window)) continue
                val root = window.root ?: continue
                try {
                    val pkg = root.packageName?.toString() ?: continue
                    if (!packageAllowed(pkg)) continue
                    val budget = newScanBudget()
                    scanAction(root, pkg, labels, keyboard, 0, budget, matches)
                    if (budget[0] <= 0) return null
                } finally { root.recycle() }
            }
        } finally { open.forEach { it.recycle() } }
        return matches
    }

    private fun scanAction(node: AccessibilityNodeInfo, pkg: String, labels: Set<String>, keyboard: Boolean,
        depth: Int, budget: IntArray, matches: MutableSet<ActionRef>) {
        if (!node.isVisibleToUser || isSensitive(node) || node.isPassword || node.isEditable) return
        if (depth > MAX_TREE_DEPTH || budget[0]-- <= 0 || node.childCount > MAX_CHILDREN) {
            budget[0] = 0
            return
        }
        val id = node.viewIdResourceName.orEmpty().lowercase()
        val cls = node.className?.toString().orEmpty()
        // Restrict menu labels to recognizable controls, not arbitrary TextView/message content.
        val potential = if (keyboard) id.contains("clipboard") || id.contains("suggestion") ||
            (cls.contains("Button", true) && node.contentDescription?.toString()?.trim()?.lowercase() in EXPLICIT_IMAGE_PASTE_LABELS)
            else id == "android:id/paste" || id.startsWith("android:id/floating_toolbar") ||
                cls.contains("MenuItem", true)
        if (potential && node.isEnabled) {
            val label = sequenceOf(node.contentDescription, node.text).mapNotNull { it?.toString()?.trim()?.lowercase() }
                .firstOrNull { it in labels }
            if (label != null) {
                val parent = if (!node.isClickable) node.parent else null
                try {
                    val control = if (node.isClickable) node else parent
                    if (control != null && control.isClickable && control.isEnabled && control.isVisibleToUser &&
                        control.packageName?.toString() == pkg && !control.isEditable && !control.isPassword && !isSensitive(control)) {
                        val bounds = Rect().also(control::getBoundsInScreen)
                        if (!bounds.isEmpty) matches += ActionRef(control.windowId, pkg, bounds, control.viewIdResourceName, label)
                    }
                } finally { parent?.recycle() }
            }
        }
        for (index in 0 until node.childCount.coerceAtMost(MAX_CHILDREN)) {
            val child = node.getChild(index) ?: continue
            try { scanAction(child, pkg, labels, keyboard, depth + 1, budget, matches) } finally { child.recycle() }
        }
    }

    private fun clickAction(expected: ActionRef, methodId: String): Boolean? {
        val open = windows.orEmpty()
        try {
            val window = open.firstOrNull { it.id == expected.windowId &&
                (if (methodId == DropMethodIds.IME) it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD else
                    it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_SYSTEM) } ?: return null
            val root = window.root ?: return null
            try {
                if (root.packageName?.toString() != expected.packageName) return null
                val control = findActionNode(root, expected, 0, newScanBudget()) ?: return null
                try { return if (control.refresh() && control.isEnabled && control.isClickable &&
                    !control.isEditable && !control.isPassword && !isSensitive(control))
                    control.performAction(AccessibilityNodeInfo.ACTION_CLICK) else null }
                finally { if (control !== root) control.recycle() }
            } finally { root.recycle() }
        } finally { open.forEach { it.recycle() } }
    }

    private fun findActionNode(node: AccessibilityNodeInfo, ref: ActionRef, depth: Int, budget: IntArray): AccessibilityNodeInfo? {
        val matches = mutableListOf<AccessibilityNodeInfo>()
        var truncated = false
        fun collect(current: AccessibilityNodeInfo, level: Int) {
            if (!current.isVisibleToUser || current.isEditable || current.isPassword || isSensitive(current)) return
            if (level > MAX_TREE_DEPTH || budget[0]-- <= 0 || current.childCount > MAX_CHILDREN) {
                truncated = true
                return
            }
            if (current.isClickable && current.isEnabled && current.viewIdResourceName == ref.viewId &&
                current.packageName?.toString() == ref.packageName &&
                Rect().also(current::getBoundsInScreen) == ref.bounds) {
                @Suppress("DEPRECATION")
                matches.add(AccessibilityNodeInfo.obtain(current))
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
            for (window in applicationWindows(openWindows)) {
                val root = window.root ?: continue
                try {
                    if (root.packageName?.toString() == packageName) continue
                    val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    if (focused != null) {
                        try {
                            if (isEditor(focused) && hasSafeAncestors(focused) && focused.isFocused) candidate = focused.toDropTarget(root.packageName?.toString())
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
        if (isEditor(node) && node.isFocused) {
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

    private fun AccessibilityNodeInfo.toDropTarget(packageNameHint: String?): DropTarget {
        val bounds = Rect().also(::getBoundsInScreen)
        return DropTarget(
            packageName = packageName?.toString() ?: packageNameHint,
            left = bounds.left, top = bounds.top, right = bounds.right, bottom = bounds.bottom,
            editable = isEditor(this),
            focused = isFocused,
            windowId = windowId,
            viewId = viewIdResourceName,
            uniqueId = if (Build.VERSION.SDK_INT >= 33) uniqueId else null,
            observedAtMs = SystemClock.uptimeMillis(),
        )
    }

    private fun applicationWindows(open: List<AccessibilityWindowInfo>): List<AccessibilityWindowInfo> {
        val sorted = open.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.sortedByDescending { it.layer }
        val foreground = sorted.filter { it.isActive || it.isFocused }
        // IME / accessibility overlay can own active window; never search arbitrary background apps.
        return foreground.ifEmpty { sorted.take(1) }
    }

    private fun isEditor(node: AccessibilityNodeInfo): Boolean =
        node.isVisibleToUser && node.isEnabled && !node.isPassword && !isSensitive(node) &&
            !com.redbolt.screenshot.drop.isPasswordInputType(node.inputType) &&
            (node.isEditable || (node.isFocusable && node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }))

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

    private fun newScanBudget() = intArrayOf(MAX_SCANNED_NODES)

    companion object {
        private val EXPLICIT_IMAGE_PASTE_LABELS = setOf("paste image", "paste screenshot", "вставить изображение", "вставить скриншот")
        private val IMAGE_CHIP_LABELS = EXPLICIT_IMAGE_PASTE_LABELS + setOf("image", "screenshot", "изображение", "скриншот", "photo", "фото")
        private const val TARGET_MAX_AGE_MS = 1_500L
        private const val FOCUS_SCAN_INTERVAL_MS = 250L
        private const val DRAG_TARGET_MAX_AGE_MS = 2_500L
        private const val MAX_TREE_DEPTH = 24
        private const val MAX_CHILDREN = 100
        private const val MAX_SCANNED_NODES = 2_000
        @Volatile private var current: DropAccessibilityService? = null

        fun isConnected(): Boolean = current != null
        fun activeService(): DropAccessibilityService? = current
        fun lastDragTarget(): DropTarget? = TargetAccessRegistry.active?.lastDragTarget()
        fun clearLastDragTarget() { TargetAccessRegistry.active?.clearLastDragTarget() }
        fun isEnabled(context: android.content.Context): Boolean {
            val enabled = android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
            val expected = android.content.ComponentName(context, DropAccessibilityService::class.java)
            return enabled.split(':').any { android.content.ComponentName.unflattenFromString(it) == expected }
        }
        fun focusedTarget(): DropTarget? = TargetAccessRegistry.active?.focusedTarget()
        fun openSettings(context: android.content.Context) {
            context.startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

