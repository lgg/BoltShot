package com.redbolt.screenshot.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Rect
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

/** Observes editable targets only while explicitly enabled by the user. It never reads node text. */
class DropAccessibilityService : AccessibilityService(), TargetAccess {
    @Volatile private var candidate: DropTarget? = null
    @Volatile private var dragCandidate: DropTarget? = null
    private var nativeDragActive = false
    private val main = Handler(Looper.getMainLooper())
    private var lastFocusScanAt = 0L
    private lateinit var highlighter: AccessibilityTargetHighlighter

    override fun onServiceConnected() {
        serviceInfo = serviceInfo.apply {
            eventTypes = AccessibilityEvent.TYPE_VIEW_FOCUSED or
                AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_WINDOWS_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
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
        val now = SystemClock.uptimeMillis()
        if (candidate == null || now - lastFocusScanAt >= FOCUS_SCAN_INTERVAL_MS) refreshFocusedCandidate()
        val target = candidate ?: return null
        if (now - target.observedAtMs > TARGET_MAX_AGE_MS) return null
        return target.takeIf { it.editable && it.focused && x >= it.left && x < it.right && y >= it.top && y < it.bottom }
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

    override fun pasteImage(target: DropTarget, uri: Uri, mimeType: String): PasteAttempt? = onServiceThread {
        if (!mimeType.startsWith("image/")) return@onServiceThread null
        val root = rootForPackage(target.packageName, target.windowId) ?: return@onServiceThread null
        try {
            if (root.packageName?.toString() != target.packageName) return@onServiceThread null
            val fresh = findMatchingEditable(root, target, 0, newScanBudget()) ?: return@onServiceThread null
            try {
                if (!fresh.isFocused || fresh.isPassword || isSensitive(fresh) || !fresh.isEditable || !fresh.isEnabled) return@onServiceThread null
                val selectionStart = fresh.textSelectionStart
                val selectionEnd = fresh.textSelectionEnd
                if (selectionStart < 0 || selectionEnd < 0 || selectionStart != selectionEnd) return@onServiceThread null
                val before = countImageNodes(root, 0, newScanBudget())
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return@onServiceThread null
                val label = "BoltShot-${java.util.UUID.randomUUID()}"
                com.redbolt.screenshot.drop.ScreenshotRepository(this).protectUri(uri)
                clipboard.setPrimaryClip(ClipData.newUri(contentResolver, label, uri))
                // Android widgets may expose ACTION_PASTE only after clipboard content exists.
                // Re-read the same node following the clipboard change; never paste into a new/selected field.
                val refreshedBounds = Rect()
                val valid = fresh.refresh() && fresh.isVisibleToUser && fresh.isFocused && fresh.isEditable &&
                    fresh.isEnabled && !fresh.isPassword && !isSensitive(fresh) &&
                    fresh.textSelectionStart >= 0 && fresh.textSelectionStart == fresh.textSelectionEnd &&
                    (target.viewId == null || target.viewId == fresh.viewIdResourceName) &&
                    fresh.windowId == target.windowId && fresh.packageName?.toString() == target.packageName
                if (valid) fresh.getBoundsInScreen(refreshedBounds)
                if (!valid || refreshedBounds != Rect(target.left, target.top, target.right, target.bottom) ||
                    fresh.actionList.none { it.id == AccessibilityNodeInfo.ACTION_PASTE }) {
                    return@onServiceThread PasteAttempt(false, before, target.packageName.orEmpty(), label, dispatched = false)
                }
                val accepted = fresh.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                PasteAttempt(accepted, before, target.packageName.orEmpty(), label)
            } finally { if (fresh !== root) fresh.recycle() }
        } finally { root.recycle() }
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
            for (window in openWindows) {
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION || !(window.isActive || window.isFocused) ||
                    (windowId != -1 && window.id != windowId)) continue
                val root = window.root ?: continue
                if (root.packageName?.toString() == packageName) return root
                root.recycle()
            }
            return null
        } finally { openWindows.forEach { it.recycle() } }
    }

    private fun findMatchingEditable(node: AccessibilityNodeInfo, target: DropTarget, depth: Int, budget: IntArray): AccessibilityNodeInfo? {
        if (depth > MAX_TREE_DEPTH || budget[0]-- <= 0 || !node.isVisibleToUser || isSensitive(node)) return null
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        val sameBounds = bounds.left == target.left && bounds.top == target.top && bounds.right == target.right && bounds.bottom == target.bottom
        if (sameBounds && (target.viewId == null || target.viewId == node.viewIdResourceName) && node.isEditable && node.isFocused && !node.isPassword && node.isEnabled) return node
        for (index in 0 until node.childCount.coerceAtMost(MAX_CHILDREN)) {
            val child = node.getChild(index) ?: continue
            var found: AccessibilityNodeInfo? = null
            try { found = findMatchingEditable(child, target, depth + 1, budget) } finally { if (found !== child) child.recycle() }
            if (found != null) return found
        }
        return null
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
            for (window in openWindows) {
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION || !(window.isActive || window.isFocused)) continue
                val root = window.root ?: continue
                try {
                    if (root.packageName?.toString() == packageName) continue
                    candidate = findFocusedEditableTarget(root, 0, budget)
                    if (candidate != null) return
                } finally { root.recycle() }
            }
        } finally { openWindows.forEach { it.recycle() } }
    }

    private fun findFocusedEditableTarget(node: AccessibilityNodeInfo, depth: Int, budget: IntArray): DropTarget? {
        if (depth > MAX_TREE_DEPTH || budget[0]-- <= 0 || !node.isVisibleToUser || isSensitive(node) || node.isPassword) return null
        if (node.isEditable && node.isEnabled && node.isFocused) {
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
        if (node.isEditable && !node.isPassword && node.isEnabled) {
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
            editable = isEditable && !isPassword,
            focused = isFocused,
            windowId = windowId,
            viewId = viewIdResourceName,
            observedAtMs = SystemClock.uptimeMillis(),
        )
    }

    private fun isSensitive(node: AccessibilityNodeInfo): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && node.isAccessibilityDataSensitive

    private fun newScanBudget() = intArrayOf(MAX_SCANNED_NODES)

    companion object {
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

