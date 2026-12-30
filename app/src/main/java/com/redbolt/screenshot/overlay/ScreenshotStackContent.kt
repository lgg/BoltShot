package com.redbolt.screenshot.overlay

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.delay
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.redbolt.screenshot.R
import com.redbolt.screenshot.drop.*
import com.redbolt.screenshot.handler.ScreenshotPreferences
import com.redbolt.screenshot.ui.theme.BoltTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ScreenshotStackContent(
    context: Context,
    repository: ScreenshotRepository,
    preferences: ScreenshotPreferences,
    items: List<ScreenshotItem>,
    refreshVersion: Int,
    initiallyExpanded: Boolean,
    onItemsChanged: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = BoltTheme.colors
    val expandedWidth = (LocalConfiguration.current.screenWidthDp - 16).coerceIn(160, 360).dp
    var expanded by remember { mutableStateOf(initiallyExpanded) }
    var feedback by remember { mutableStateOf<StackFeedback?>(null) }
    var sequence by remember { mutableStateOf(0L) }
    val hint = context.getString(R.string.stack_drag_hint)
    val showStatus: (String, FeedbackKind) -> Unit = { message, kind ->
        sequence++
        feedback = StackFeedback(message, kind, sequence)
    }
    LaunchedEffect(feedback?.sequence) {
        val current = feedback ?: return@LaunchedEffect
        val timeout = current.kind.timeoutMs
        if (timeout != null) {
            delay(timeout)
            if (feedback?.sequence == current.sequence) feedback = null
        }
    }
    val dragController = remember { NativeImageDragController() }
    val dropSettings = remember { DropSettings(context) }
    val diagnostics = remember { FileDropDiagnostics(context) }
    val highlighter = remember { TargetHighlighterRegistry.create(context) }
    val listState = rememberLazyListState()
    val scrollScope = rememberCoroutineScope()
    val newestFirst = remember(items) { items.asReversed() }
    LaunchedEffect(newestFirst.firstOrNull()?.id) {
        if (newestFirst.isNotEmpty() && !StackOperation.busy()) listState.scrollToItem(0)
    }
    DisposableEffect(Unit) {
        onDispose { dragController.cancel(); highlighter.clear() }
    }

    Surface(
        modifier = Modifier.width(if (expanded) expandedWidth else 128.dp).padding(8.dp)
            .onGloballyPositioned {
                Handler(Looper.getMainLooper()).post {
                    ScreenshotOverlay.moveStackBy(context, 0f, 0f)
                    ScreenshotOverlay.saveStackPosition(context)
                }
            },
        shape = RoundedCornerShape(24.dp),
        color = colors.surface.copy(alpha = 0.96f),
        shadowElevation = 14.dp,
    ) {
        Column(Modifier.padding(if (expanded) 12.dp else 8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .semantics { contentDescription = "BoltShot stack bubble" }
                        .clickable { if (!StackOperation.busy()) expanded = !expanded }
                        .pointerInput(expanded) {
                            if (!expanded) detectDragGestures(
                                onDragEnd = { ScreenshotOverlay.saveStackPosition(context) },
                                onDragCancel = { ScreenshotOverlay.saveStackPosition(context) },
                                onDrag = { change, amount ->
                                    change.consume()
                                    if (!StackOperation.busy()) ScreenshotOverlay.moveStackBy(context, amount.x, amount.y)
                                },
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.size(36.dp).clip(CircleShape).background(colors.accent), contentAlignment = Alignment.Center) {
                        Text("B", color = colors.background, fontWeight = FontWeight.Black, fontSize = 18.sp)
                    }
                    if (!expanded && preferences.showStackCounter) {
                        Text("${items.size}", color = colors.textPrimary, fontSize = 10.sp,
                            modifier = Modifier.align(Alignment.BottomEnd).clip(CircleShape)
                                .background(colors.surface).padding(horizontal = 4.dp, vertical = 2.dp))
                    }
                }
                if (expanded) {
                    Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).pointerInput(Unit) {
                        detectDragGestures(
                            onDragEnd = { ScreenshotOverlay.saveStackPosition(context) },
                            onDrag = { change, amount ->
                                change.consume()
                                if (!StackOperation.busy()) ScreenshotOverlay.moveStackBy(context, amount.x, amount.y)
                            },
                        )
                    }, contentAlignment = Alignment.Center) {
                        StackIcon(StackIconKind.GRIP, colors.textMuted)
                    }
                    Column(Modifier.weight(1f)) {
                        Text("STACK", color = colors.textPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        if (preferences.showStackCounter) Text("${items.size} / ${preferences.stackItemLimit}", color = colors.textMuted, fontSize = 10.sp)
                    }
                    Box(Modifier.size(48.dp).semantics { contentDescription = "Collapse screenshot stack" }.clickable {
                        if (!StackOperation.busy()) expanded = false
                    }, contentAlignment = Alignment.Center) { StackIcon(StackIconKind.CHEVRON, colors.textPrimary) }
                }
                Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .semantics { contentDescription = "Hide screenshot stack" }
                    .clickable { if (!StackOperation.busy()) onDismiss() },
                    contentAlignment = Alignment.Center) { StackIcon(StackIconKind.CLOSE, colors.textPrimary) }
            }
            AnimatedVisibility(visible = expanded) {
                Column {
                    Spacer(Modifier.height(8.dp))
                    if (items.isEmpty()) {
                        Text(context.getString(R.string.stack_empty), color = colors.textMuted, fontSize = 11.sp)
                    } else {
                        LazyRow(state = listState, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(newestFirst, key = ScreenshotItem::id) { item ->
                                ScreenshotThumbnail(item, context, repository, preferences, dragController, dropSettings,
                                    diagnostics, highlighter, showStatus, onItemsChanged, refreshVersion)
                            }
                        }
                        if (items.size > 2) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("‹ Previous", color = colors.textMuted, fontSize = 11.sp,
                                    modifier = Modifier.clickable {
                                        if (!StackOperation.busy()) scrollScope.launch {
                                            listState.animateScrollToItem((listState.firstVisibleItemIndex - 1).coerceAtLeast(0))
                                        }
                                    }.padding(8.dp))
                                Text("Next ›", color = colors.textMuted, fontSize = 11.sp,
                                    modifier = Modifier.clickable {
                                        if (!StackOperation.busy()) scrollScope.launch {
                                            listState.animateScrollToItem((listState.firstVisibleItemIndex + 1).coerceAtMost(items.lastIndex))
                                        }
                                    }.padding(8.dp))
                            }
                        }
                    }
                    val visibleFeedback = feedback?.message ?: hint.takeIf { preferences.showUsageHints }
                    if (visibleFeedback != null) {
                        Spacer(Modifier.height(6.dp))
                        Text(visibleFeedback, color = colors.textPrimary, fontSize = 11.sp, lineHeight = 14.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun ScreenshotThumbnail(
    item: ScreenshotItem,
    context: Context,
    repository: ScreenshotRepository,
    preferences: ScreenshotPreferences,
    dragController: NativeImageDragController,
    dropSettings: DropSettings,
    diagnostics: DropDiagnostics,
    highlighter: TargetHighlighter,
    publishStatus: (String, FeedbackKind) -> Unit,
    onChanged: () -> Unit,
    refreshVersion: Int,
) {
    val colors = BoltTheme.colors
    fun onStatus(message: String, kind: FeedbackKind = FeedbackKind.ERROR) = publishStatus(message, kind)
    val view = LocalView.current
    val customDragController = remember(item.id) { CustomTrackingDragController(RegisteredTargetDetector, highlighter) }
    val ghost = remember(item.id) { TrackedDragPreview(context) }
    var ownsTracking by remember(item.id) { mutableStateOf(false) }
    var gestureOrder by remember(item.id) { mutableStateOf(emptyList<String>()) }
    var gestureAttemptId by remember(item.id) { mutableStateOf("") }
    val bitmap by produceState<Bitmap?>(null, item.thumbnailPath) {
        value = withContext(Dispatchers.IO) { runCatching { repository.thumbnail(item) }.getOrNull() }
    }
    fun removeItem(deleteOriginal: Boolean = false) {
        runCatching { repository.remove(item.id, deleteOriginal) }.onSuccess { onChanged() }
            .onFailure { onStatus("Screenshot index could not be updated; image kept") }
    }
    fun logEarly(reason: String, action: String, order: List<String> = dropSettings.enabledOrder(), id: String = java.util.UUID.randomUUID().toString()) {
        val request = DropRequest(android.net.Uri.EMPTY, item.mimeType, null,
            DropEvidence(action, reason = reason, safeDestination = false), id)
        runCatching { diagnostics.beginAttempt(request, order) }.onFailure { FileDropDiagnostics.reportFailure(it) }
        diagnostics.recordAttemptSafely(DropResult(DropOutcome.CANCELLED, reason, action), request, false)
    }
    fun cancelTracking() {
        if (!ownsTracking) return
        ownsTracking = false
        customDragController.cancel()
        ghost.clear()
        StackOperation.release()
        logEarly("Tracked gesture cancelled", "drag", gestureOrder, gestureAttemptId)
        onStatus("Drag cancelled. Screenshot kept.")
    }
    DisposableEffect(item.id) {
        onDispose { cancelTracking(); ghost.clear() }
    }
    fun runRequest(request: DropRequest, order: List<String> = dropSettings.enabledOrder()) {
        val pipeline = DropPipelineProvider.create(diagnostics)
        onStatus("Trying configured insertion methods…", FeedbackKind.PROGRESS)
        Thread {
            val result = runCatching { pipeline.execute(context, request, order) }.getOrElse {
                DropResult(DropOutcome.UNCERTAIN, "Insertion failed; screenshot kept", "pipeline")
                    .also { diagnostics.recordAttemptSafely(it, request, false) }
            }
            Handler(Looper.getMainLooper()).post {
                try {
                    highlighter.clear()
                    onStatus("${result.outcome}: ${result.reason}", feedbackKind(result.outcome))
                    if (result.outcome == DropOutcome.SUCCESS) removeItem(preferences.stackAutoDelete)
                } finally { StackOperation.release() }
            }
        }.start()
    }
    fun startGesture(source: ThumbnailDragView, x: Float, y: Float): ThumbnailDragView.Mode {
        if (bitmap == null) {
            logEarly("Image loading or unavailable", "drag")
            onStatus("Image is still loading or unavailable. Try again.")
            return ThumbnailDragView.Mode.NONE
        }
        if (!StackOperation.acquire()) {
            // Do not replace active operation feedback with a competing gesture.
            return ThumbnailDragView.Mode.NONE
        }
        val uri = runCatching { item.contentUri(context).also { repository.protectUri(it) } }.getOrElse {
            StackOperation.release()
            logEarly("Screenshot unavailable before drag", "drag")
            onStatus("Screenshot unavailable; drag cancelled.")
            return ThumbnailDragView.Mode.NONE
        }
        val order = dropSettings.enabledOrder()
        gestureOrder = order
        gestureAttemptId = java.util.UUID.randomUUID().toString()
        if (DropMethodIds.shouldStartNative(order, preferences.useCustomTrackingDrag)) {
            val startedAt = SystemClock.elapsedRealtime()
            val started = runCatching {
                dragController.start(source, uri, item.mimeType, bitmap) { accepted ->
                    handleNativeDragResult(context, item, repository, preferences, accepted, startedAt, gestureAttemptId, order, publishStatus, onChanged)
                }
            }.getOrElse {
                StackOperation.release()
                val failed = DropRequest(uri, item.mimeType, null, DropEvidence("native", x, y,
                    reason = "Native drag start raised an error", safeDestination = false), gestureAttemptId)
                runCatching { diagnostics.beginAttempt(failed, order) }.onFailure { FileDropDiagnostics.reportFailure(it) }
                diagnostics.recordAttemptSafely(DropResult(DropOutcome.UNCERTAIN, "Native drag start raised an error", DropMethodIds.NATIVE), failed, false)
                onStatus("Native drag start failed. Screenshot kept; try again.")
                return ThumbnailDragView.Mode.NONE
            }
            if (started) {
                onStatus("Native image drag started. Release over the destination.", FeedbackKind.PROGRESS)
                return ThumbnailDragView.Mode.NATIVE
            }
            val failed = DropRequest(uri, item.mimeType, null, DropEvidence("native", x, y,
                reason = "Android did not start native drag", safeDestination = false), gestureAttemptId)
            diagnostics.recordAttemptSafely(DropResult(DropOutcome.UNSUPPORTED, "Android did not start native drag", DropMethodIds.NATIVE,
                SystemClock.elapsedRealtime() - startedAt), failed, order.any { it != DropMethodIds.NATIVE } && TargetAccessRegistry.active != null)
        }
        // Fallback is allowed only before native drag has actually started.
        if (order.any { it != DropMethodIds.NATIVE } && TargetAccessRegistry.active != null) {
            ownsTracking = true
            runCatching {
                customDragController.begin(uri, item.mimeType)
                customDragController.move(x, y)
                ghost.show(bitmap, x, y)
                source.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }.onFailure { cancelTracking(); return ThumbnailDragView.Mode.NONE }
            onStatus("Tracked drag: release over an editable field.", FeedbackKind.PROGRESS)
            return ThumbnailDragView.Mode.TRACKED
        }
        StackOperation.release()
        val refused = if (order.isEmpty()) "Enable an insertion method in settings."
        else "Tracked drag requires connected Smart Drop accessibility. Use INSERT for clipboard or share-only methods."
        val rejected = DropRequest(uri, item.mimeType, null, DropEvidence("drag", x, y, reason = refused, safeDestination = false), gestureAttemptId)
        runCatching { diagnostics.beginAttempt(rejected, order) }.onFailure { FileDropDiagnostics.reportFailure(it) }
        diagnostics.recordAttemptSafely(DropResult(DropOutcome.UNSUPPORTED, refused, "custom"), rejected, false)
        onStatus(refused)
        return ThumbnailDragView.Mode.NONE
    }

    Column(Modifier.width(152.dp).clip(RoundedCornerShape(14.dp)).background(colors.background.copy(alpha = 0.72f))) {
        // Buttons never cover the actual drag hit area. Native View touch handling owns the pointer.
        AndroidView(
            factory = { ThumbnailDragView(it) },
            update = { thumbnail ->
                thumbnail.setImageBitmap(bitmap)
                thumbnail.startGesture = ::startGesture
                thumbnail.tapHint = { if (preferences.showUsageHints && !StackOperation.busy()) onStatus(context.getString(R.string.stack_drag_hint), FeedbackKind.COMPLETED) }
                thumbnail.moveTracked = { x, y ->
                    if (ownsTracking) {
                        runCatching {
                            customDragController.move(x, y)
                            ghost.move(x, y)
                        }.onFailure { cancelTracking() }
                    }
                }
                thumbnail.finishTracked = { x, y ->
                    if (ownsTracking) {
                        val request = runCatching {
                            // Remove our preview before querying the actual frontmost window.
                            ghost.clear()
                            customDragController.move(x, y)
                            customDragController.takeRequest()?.copy(attemptId = gestureAttemptId)
                        }.getOrNull()
                        ownsTracking = false
                        ghost.clear()
                        if (request == null) {
                            customDragController.cancel()
                            StackOperation.release()
                            logEarly("Release inspection failed", "drag", gestureOrder, gestureAttemptId)
                            onStatus("Release inspection failed. Screenshot kept.")
                        } else runRequest(request, gestureOrder)
                    }
                }
                thumbnail.cancelTracked = ::cancelTracking
            },
            modifier = Modifier.fillMaxWidth().height(100.dp),
        )
        var swipeDistance by remember(item.id) { mutableFloatStateOf(0f) }
        Row(
            Modifier.fillMaxWidth().height(48.dp)
                .pointerInput(item.id, preferences.allowStackSwipeDismiss, refreshVersion) {
                    if (preferences.allowStackSwipeDismiss) {
                        detectVerticalDragGestures(
                            onDragStart = { swipeDistance = 0f },
                            onVerticalDrag = { change, amount -> change.consume(); swipeDistance += amount },
                            onDragEnd = {
                                if (swipeDistance < -76f * view.resources.displayMetrics.density && !StackOperation.busy()) removeItem()
                                swipeDistance = 0f
                            },
                            onDragCancel = { swipeDistance = 0f },
                        )
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f).fillMaxHeight().clickable {
                if (!StackOperation.acquire()) return@clickable
                val at = SystemClock.elapsedRealtime()
                try {
                    val uri = item.contentUri(context)
                    repository.protectUri(uri)
                    val request = DropRequest(uri, item.mimeType, null, DropEvidence("copy", reason = "Explicit COPY"))
                    val result = ClipboardOnlyMethod().execute(context, request)
                    diagnostics.recordAttemptSafely(result.copy(elapsedMs = SystemClock.elapsedRealtime() - at), request, false)
                    onStatus(if (result.outcome == DropOutcome.COPIED) context.getString(R.string.stack_copied) else result.reason, feedbackKind(result.outcome))
                } catch (_: Exception) {
                    diagnostics.recordSafely(DropResult(DropOutcome.UNCERTAIN, "Clipboard operation failed", DropMethodIds.CLIPBOARD), null, false)
                    onStatus("Clipboard operation failed; screenshot kept.")
                } finally { StackOperation.release() }
            }, contentAlignment = Alignment.Center) { Text("COPY", color = colors.textPrimary, fontSize = 10.sp, fontWeight = FontWeight.Bold) }
            Box(Modifier.weight(1f).fillMaxHeight().clickable {
                if (!StackOperation.acquire()) return@clickable
                try {
                    val order = dropSettings.enabledOrder()
                    val target = runCatching { TargetAccessRegistry.active?.focusedTarget() }.getOrNull()
                    val uri = item.contentUri(context)
                    repository.protectUri(uri)
                    highlighter.highlight(target)
                    runRequest(DropRequest(uri, item.mimeType, target,
                        TargetAccessRegistry.active?.explicitEvidence(target) ?: DropEvidence("insert",
                            packageName = target?.packageName, windowId = target?.windowId,
                            reason = "Explicit INSERT; accessibility service unavailable",
                            observedAtMs = SystemClock.uptimeMillis())), order)
                } catch (_: Exception) {
                    highlighter.clear()
                    StackOperation.release()
                    logEarly("Screenshot or target unavailable before INSERT", "insert")
                    onStatus("Screenshot or target unavailable; image kept.")
                }
            }, contentAlignment = Alignment.Center) { Text("INSERT", color = colors.accent, fontSize = 10.sp, fontWeight = FontWeight.Bold) }
            if (preferences.allowStackDelete) Box(Modifier.width(48.dp).fillMaxHeight().clickable {
                if (!StackOperation.busy()) removeItem()
            }.semantics { contentDescription = "Remove screenshot" }, contentAlignment = Alignment.Center) { StackIcon(StackIconKind.CLOSE, colors.textPrimary) }
        }
    }
}

private fun handleNativeDragResult(
    context: Context,
    item: ScreenshotItem,
    repository: ScreenshotRepository,
    preferences: ScreenshotPreferences,
    accepted: Boolean,
    startedAtMs: Long,
    attemptId: String,
    order: List<String>,
    onStatus: (String, FeedbackKind) -> Unit,
    onChanged: () -> Unit,
) {
    val target = TargetAccessRegistry.active?.lastDragTarget()
    TargetAccessRegistry.active?.clearLastDragTarget()
    val diagnostics = FileDropDiagnostics(context)
    val request = runCatching { DropRequest(item.contentUri(context), item.mimeType, target,
        DropEvidence("native", packageName = target?.packageName, windowId = target?.windowId,
            reason = "Native drag completed", safeDestination = target != null), attemptId) }.getOrNull()
    if (request != null) runCatching { diagnostics.beginAttempt(request, order) }
        .onFailure { FileDropDiagnostics.reportFailure(it) }
    fun record(result: DropResult) {
        if (request != null) diagnostics.recordAttemptSafely(result, request, false)
        else diagnostics.recordSafely(result, target?.packageName, false)
    }
    if (!accepted) {
        DropVerificationState.clearAll()
        record(
            DropResult(DropOutcome.UNCERTAIN, "Android reported unconsumed drag; cancellation and rejection are indistinguishable", DropMethodIds.NATIVE,
                SystemClock.elapsedRealtime() - startedAtMs),
        )
        onStatus("Drop was rejected or cancelled; Android does not distinguish these outcomes. No paste fallback was run; screenshot kept.", FeedbackKind.ERROR)
        StackOperation.release()
        return
    }
    if (target == null) {
        DropVerificationState.clearAll()
        record(DropResult(DropOutcome.UNCERTAIN, "Android accepted drag without observable target evidence", DropMethodIds.NATIVE,
                SystemClock.elapsedRealtime() - startedAtMs))
        onStatus("Android accepted the drop, but no target evidence was available. Screenshot kept.", FeedbackKind.ERROR)
        StackOperation.release()
        return
    }
    Thread {
        val result = runCatching {
            DropPipelineProvider.verifyNative(context, DropRequest(item.contentUri(context), item.mimeType, target), startedAtMs)
        }.getOrElse { DropResult(DropOutcome.UNCERTAIN, "Verification failed; screenshot kept", DropMethodIds.NATIVE) }
        record(result)
        Handler(Looper.getMainLooper()).post {
            try {
                onStatus("${result.outcome}: ${result.reason}", feedbackKind(result.outcome))
                if (result.outcome == DropOutcome.SUCCESS) {
                    runCatching { repository.remove(item.id, deleteOriginal = preferences.stackAutoDelete) }.onSuccess { onChanged() }
                }
            } finally { StackOperation.release() }
        }
    }.start()
}

/** One insertion at a time, including verification and native gesture lifetime. */
internal object StackOperation {
    private val active = java.util.concurrent.atomic.AtomicBoolean(false)
    fun acquire() = active.compareAndSet(false, true)
    fun busy() = active.get()
    fun release() { active.set(false) }
}


internal enum class FeedbackKind(val timeoutMs: Long?) { PROGRESS(null), COMPLETED(3_000), ERROR(10_000) }
internal data class StackFeedback(val message: String, val kind: FeedbackKind, val sequence: Long)
internal fun feedbackKind(outcome: DropOutcome): FeedbackKind = when (outcome) {
    DropOutcome.SUCCESS, DropOutcome.COPIED, DropOutcome.SHARE_STARTED -> FeedbackKind.COMPLETED
    else -> FeedbackKind.ERROR
}

internal enum class StackIconKind { CLOSE, CHEVRON, GRIP }
@Composable
internal fun StackIcon(kind: StackIconKind, color: Color) {
    Canvas(Modifier.size(20.dp)) {
        val stroke = 2.dp.toPx()
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(color,
            Offset(size.width * x1, size.height * y1), Offset(size.width * x2, size.height * y2),
            strokeWidth = stroke, cap = StrokeCap.Round)
        when (kind) {
            StackIconKind.CLOSE -> { line(.27f,.27f,.73f,.73f); line(.73f,.27f,.27f,.73f) }
            StackIconKind.CHEVRON -> { line(.25f,.40f,.50f,.65f); line(.50f,.65f,.75f,.40f) }
            StackIconKind.GRIP -> for (x in listOf(.34f,.66f)) for (y in listOf(.22f,.50f,.78f))
                drawCircle(color, 1.65.dp.toPx(), Offset(size.width * x, size.height * y))
        }
    }
}
