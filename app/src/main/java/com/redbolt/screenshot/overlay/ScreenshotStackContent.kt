package com.redbolt.screenshot.overlay

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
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
    var dragStatus by remember { mutableStateOf(context.getString(R.string.stack_drag_hint)) }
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
                        Text("⠿", color = colors.textMuted, fontSize = 18.sp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text("STACK", color = colors.textPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        if (preferences.showStackCounter) Text("${items.size} / ${preferences.stackItemLimit}", color = colors.textMuted, fontSize = 10.sp)
                    }
                    Box(Modifier.sizeIn(minWidth = 40.dp, minHeight = 48.dp).clickable {
                        if (!StackOperation.busy()) expanded = false
                    }, contentAlignment = Alignment.Center) { Text("⌄", color = colors.textPrimary, fontSize = 20.sp) }
                }
                Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .semantics { contentDescription = "Hide screenshot stack" }
                    .clickable { if (!StackOperation.busy()) onDismiss() },
                    contentAlignment = Alignment.Center) { Text("×", color = colors.textMuted, fontSize = 20.sp) }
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
                                    diagnostics, highlighter, { dragStatus = it }, onItemsChanged, refreshVersion)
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
                    Spacer(Modifier.height(6.dp))
                    Text(dragStatus, color = colors.textMuted, fontSize = 10.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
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
    onStatus: (String) -> Unit,
    onChanged: () -> Unit,
    refreshVersion: Int,
) {
    val colors = BoltTheme.colors
    val view = LocalView.current
    val customDragController = remember(item.id) { CustomTrackingDragController(RegisteredTargetDetector, highlighter) }
    val ghost = remember(item.id) { TrackedDragPreview(context) }
    var ownsTracking by remember(item.id) { mutableStateOf(false) }
    var gestureOrder by remember(item.id) { mutableStateOf(emptyList<String>()) }
    val bitmap by produceState<Bitmap?>(null, item.thumbnailPath) {
        value = withContext(Dispatchers.IO) { runCatching { repository.thumbnail(item) }.getOrNull() }
    }
    fun removeItem(deleteOriginal: Boolean = false) {
        runCatching { repository.remove(item.id, deleteOriginal) }.onSuccess { onChanged() }
            .onFailure { onStatus("Screenshot index could not be updated; image kept") }
    }
    fun cancelTracking() {
        if (!ownsTracking) return
        ownsTracking = false
        customDragController.cancel()
        ghost.clear()
        StackOperation.release()
        diagnostics.recordSafely(DropResult(DropOutcome.CANCELLED, "Tracked gesture cancelled", "custom"), null, false)
        onStatus("Drag cancelled. Screenshot kept.")
    }
    DisposableEffect(item.id) {
        onDispose { cancelTracking(); ghost.clear() }
    }
    fun runRequest(request: DropRequest, order: List<String> = dropSettings.enabledOrder()) {
        val pipeline = DropPipelineProvider.create(diagnostics)
        Thread {
            val result = runCatching { pipeline.execute(context, request, order) }.getOrElse {
                DropResult(DropOutcome.UNCERTAIN, "Insertion failed; screenshot kept", "pipeline")
            }
            Handler(Looper.getMainLooper()).post {
                try {
                    highlighter.clear()
                    onStatus("${result.outcome}: ${result.reason}")
                    if (result.outcome == DropOutcome.SUCCESS) removeItem(preferences.stackAutoDelete)
                } finally { StackOperation.release() }
            }
        }.start()
    }
    fun startGesture(source: ThumbnailDragView, x: Float, y: Float): ThumbnailDragView.Mode {
        if (bitmap == null) {
            onStatus("Image is still loading or unavailable. Try again.")
            return ThumbnailDragView.Mode.NONE
        }
        if (!StackOperation.acquire()) {
            onStatus("Another insertion is in progress.")
            return ThumbnailDragView.Mode.NONE
        }
        val uri = runCatching { item.contentUri(context).also { repository.protectUri(it) } }.getOrElse {
            StackOperation.release()
            onStatus("Screenshot unavailable; drag cancelled.")
            return ThumbnailDragView.Mode.NONE
        }
        val order = dropSettings.enabledOrder()
        gestureOrder = order
        if (DropMethodIds.shouldStartNative(order, preferences.useCustomTrackingDrag)) {
            val startedAt = SystemClock.elapsedRealtime()
            val started = runCatching {
                dragController.start(source, uri, item.mimeType, bitmap) { accepted ->
                    handleNativeDragResult(context, item, repository, preferences, accepted, startedAt, onStatus, onChanged)
                }
            }.getOrElse {
                StackOperation.release()
                diagnostics.recordSafely(DropResult(DropOutcome.UNCERTAIN, "Native drag start raised an error", DropMethodIds.NATIVE), null, false)
                onStatus("Native drag start failed. Screenshot kept; try again.")
                return ThumbnailDragView.Mode.NONE
            }
            if (started) {
                onStatus("Native image drag started. Release over the destination.")
                return ThumbnailDragView.Mode.NATIVE
            }
            diagnostics.recordSafely(DropResult(DropOutcome.UNSUPPORTED, "Android did not start native drag", DropMethodIds.NATIVE,
                SystemClock.elapsedRealtime() - startedAt), null, order.any { it != DropMethodIds.NATIVE } && TargetAccessRegistry.active != null)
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
            onStatus("Tracked drag: release over an editable field.")
            return ThumbnailDragView.Mode.TRACKED
        }
        StackOperation.release()
        onStatus(if (order.isEmpty()) "Enable an insertion method in settings."
        else "Tracked drag requires connected Smart Drop accessibility. Use INSERT for clipboard or share-only methods.")
        return ThumbnailDragView.Mode.NONE
    }

    Column(Modifier.width(136.dp).clip(RoundedCornerShape(14.dp)).background(colors.background.copy(alpha = 0.72f))) {
        // Buttons never cover the actual drag hit area. Native View touch handling owns the pointer.
        AndroidView(
            factory = { ThumbnailDragView(it) },
            update = { thumbnail ->
                thumbnail.setImageBitmap(bitmap)
                thumbnail.startGesture = ::startGesture
                thumbnail.tapHint = { onStatus(context.getString(R.string.stack_drag_hint)) }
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
                            customDragController.takeRequest()
                        }.getOrNull()
                        ownsTracking = false
                        ghost.clear()
                        if (request == null) {
                            customDragController.cancel()
                            StackOperation.release()
                            diagnostics.recordSafely(DropResult(DropOutcome.CANCELLED, "No target at release", "custom"), null, false)
                            onStatus("No accessible editable target at release. Screenshot kept.")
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
                    val result = ClipboardOnlyMethod().execute(context, DropRequest(uri, item.mimeType, null))
                    diagnostics.recordSafely(result.copy(elapsedMs = SystemClock.elapsedRealtime() - at), null, false)
                    onStatus(if (result.outcome == DropOutcome.COPIED) context.getString(R.string.stack_copied) else result.reason)
                } catch (_: Exception) {
                    diagnostics.recordSafely(DropResult(DropOutcome.UNCERTAIN, "Clipboard operation failed", DropMethodIds.CLIPBOARD), null, false)
                    onStatus("Clipboard operation failed; screenshot kept.")
                } finally { StackOperation.release() }
            }, contentAlignment = Alignment.Center) { Text("COPY", color = colors.textPrimary, fontSize = 10.sp, fontWeight = FontWeight.Bold) }
            Box(Modifier.weight(1f).fillMaxHeight().clickable {
                if (!StackOperation.acquire()) return@clickable
                try {
                    val order = dropSettings.enabledOrder()
                    if (order.isEmpty()) {
                        StackOperation.release()
                        onStatus("Enable an insertion method in settings.")
                        return@clickable
                    }
                    val target = if (order.any { it in DropMethodIds.TARGET_METHODS })
                        runCatching { TargetAccessRegistry.active?.focusedTarget() }.getOrNull() else null
                    val uri = item.contentUri(context)
                    repository.protectUri(uri)
                    if (target == null && order.none { it == DropMethodIds.CLIPBOARD || it == DropMethodIds.SHARE }) {
                        StackOperation.release()
                        val reason = if (order.all { it == DropMethodIds.NATIVE }) "Native drag requires dragging the thumbnail; INSERT cannot start native drag."
                        else if (TargetAccessRegistry.active == null) {
                            if (com.redbolt.screenshot.accessibility.DropAccessibilityService.isEnabled(context))
                                "Smart Drop is enabled in Android but the service is not connected."
                            else "Smart Drop accessibility is disabled in Android."
                        } else "No accessible editable target was found. Focus the field and retry."
                        diagnostics.recordSafely(DropResult(DropOutcome.UNSUPPORTED, reason, "insert"), null, false)
                        onStatus(reason)
                    } else {
                        highlighter.highlight(target)
                        runRequest(DropRequest(uri, item.mimeType, target), order)
                    }
                } catch (_: Exception) {
                    highlighter.clear()
                    StackOperation.release()
                    onStatus("Screenshot or target unavailable; image kept.")
                }
            }, contentAlignment = Alignment.Center) { Text("INSERT", color = colors.accent, fontSize = 10.sp, fontWeight = FontWeight.Bold) }
            if (preferences.allowStackDelete) Box(Modifier.width(34.dp).fillMaxHeight().clickable {
                if (!StackOperation.busy()) removeItem()
            }, contentAlignment = Alignment.Center) { Text("×", color = colors.textPrimary, fontSize = 20.sp) }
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
    onStatus: (String) -> Unit,
    onChanged: () -> Unit,
) {
    val target = TargetAccessRegistry.active?.lastDragTarget()
    TargetAccessRegistry.active?.clearLastDragTarget()
    if (!accepted) {
        DropVerificationState.clearAll()
        FileDropDiagnostics(context).recordSafely(
            DropResult(DropOutcome.UNCERTAIN, "Android reported unconsumed drag; cancellation and rejection are indistinguishable", DropMethodIds.NATIVE,
                SystemClock.elapsedRealtime() - startedAtMs),
            target?.packageName,
            false,
        )
        onStatus("Drop was rejected or cancelled; Android does not distinguish these outcomes. No paste fallback was run; screenshot kept.")
        StackOperation.release()
        return
    }
    if (target == null) {
        DropVerificationState.clearAll()
        FileDropDiagnostics(context).recordSafely(
            DropResult(DropOutcome.UNCERTAIN, "Android accepted drag without observable target evidence", DropMethodIds.NATIVE,
                SystemClock.elapsedRealtime() - startedAtMs),
            null,
            false,
        )
        onStatus("Android accepted the drop, but no target evidence was available. Screenshot kept.")
        StackOperation.release()
        return
    }
    Thread {
        val result = runCatching {
            DropPipelineProvider.verifyNative(context, DropRequest(item.contentUri(context), item.mimeType, target), startedAtMs)
        }.getOrElse { DropResult(DropOutcome.UNCERTAIN, "Verification failed; screenshot kept", DropMethodIds.NATIVE) }
        FileDropDiagnostics(context).recordSafely(result, target.packageName, false)
        Handler(Looper.getMainLooper()).post {
            try {
                onStatus("${result.outcome}: ${result.reason}")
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
