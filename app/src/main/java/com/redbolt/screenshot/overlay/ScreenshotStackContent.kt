package com.redbolt.screenshot.overlay

import android.content.Context
import android.view.View
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.layout.onGloballyPositioned
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.redbolt.screenshot.drop.DropDiagnostics
import com.redbolt.screenshot.drop.DropPipeline
import com.redbolt.screenshot.drop.DropPipelineProvider
import com.redbolt.screenshot.drop.DropRequest
import com.redbolt.screenshot.drop.DropSettings
import com.redbolt.screenshot.drop.FileDropDiagnostics
import com.redbolt.screenshot.drop.DropOutcome
import com.redbolt.screenshot.drop.DropResult
import com.redbolt.screenshot.drop.DropVerificationState
import com.redbolt.screenshot.drop.DropMethodIds
import com.redbolt.screenshot.drop.CustomTrackingDragController
import com.redbolt.screenshot.drop.NativeImageDragController
import com.redbolt.screenshot.drop.ScreenshotItem
import com.redbolt.screenshot.drop.ScreenshotRepository
import com.redbolt.screenshot.drop.TargetAccessRegistry
import com.redbolt.screenshot.drop.RegisteredTargetDetector
import com.redbolt.screenshot.drop.TargetHighlighterRegistry
import com.redbolt.screenshot.drop.TargetHighlighter
import com.redbolt.screenshot.handler.ScreenshotPreferences
import com.redbolt.screenshot.ui.theme.BoltTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.produceState
import androidx.compose.runtime.DisposableEffect
import com.redbolt.screenshot.drop.recordSafely

@Composable
fun ScreenshotStackContent(
    context: Context,
    repository: ScreenshotRepository,
    preferences: ScreenshotPreferences,
    items: List<ScreenshotItem>,
    refreshVersion: Int,
    onItemsChanged: () -> Unit,
    onDismiss: () -> Unit,
) {
    @Suppress("UNUSED_VARIABLE")
    val observedRefreshVersion = refreshVersion
    val colors = BoltTheme.colors
    val view = LocalView.current
    val expandedWidth = (LocalConfiguration.current.screenWidthDp - 16).coerceIn(160, 360).dp
    var expanded by remember { mutableStateOf(false) }
    var dragStatus by remember { mutableStateOf(context.getString(com.redbolt.screenshot.R.string.stack_drag_hint)) }
    val dragController = remember { NativeImageDragController() }
    val dropSettings = remember { DropSettings(context) }
    val diagnostics = remember { FileDropDiagnostics(context) }
    val highlighter = remember { TargetHighlighterRegistry.create(context) }
    DisposableEffect(Unit) {
        onDispose { dragController.cancel(); highlighter.clear() }
    }

    Surface(
        modifier = Modifier.width(if (expanded) expandedWidth else 80.dp).padding(8.dp)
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .clickable { expanded = !expanded },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.size(36.dp).clip(CircleShape).background(colors.accent), contentAlignment = Alignment.Center) {
                        Text("B", color = colors.background, fontWeight = FontWeight.Black, fontSize = 18.sp)
                    }
                    if (!expanded && preferences.showStackCounter) {
                        Text("${items.size}", color = colors.textPrimary, fontSize = 8.sp,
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
                                ScreenshotOverlay.moveStackBy(context, amount.x, amount.y)
                            },
                        )
                    }, contentAlignment = Alignment.Center) {
                        Text("⠿", color = colors.textMuted, fontSize = 18.sp)
                    }
                    Spacer(Modifier.width(4.dp))
                    Column(Modifier.weight(1f)) {
                        Text("STACK", color = colors.textPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        if (preferences.showStackCounter) {
                            Text("${items.size} / ${preferences.stackItemLimit}", color = colors.textMuted, fontSize = 10.sp)
                        }
                    }
                    Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).clickable { expanded = false }, contentAlignment = Alignment.Center) {
                        Text("⌄", color = colors.textPrimary, fontSize = 20.sp)
                    }
                    Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).clickable(onClick = onDismiss), contentAlignment = Alignment.Center) {
                        Text("×", color = colors.textMuted, fontSize = 20.sp)
                    }
                }
            }
            AnimatedVisibility(visible = expanded) {
                Column {
                    Spacer(Modifier.height(10.dp))
                    if (items.isEmpty()) {
                        Text(context.getString(com.redbolt.screenshot.R.string.stack_empty), color = colors.textMuted, fontSize = 11.sp)
                    } else {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(items, key = ScreenshotItem::id) { item ->
                                ScreenshotThumbnail(
                                    item = item,
                                    context = context,
                                    repository = repository,
                                    preferences = preferences,
                                    view = view,
                                    dragController = dragController,
                                    dropSettings = dropSettings,
                                    diagnostics = diagnostics,
                                    highlighter = highlighter,
                                    onStatus = { dragStatus = it },
                                    onChanged = onItemsChanged,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(dragStatus, color = colors.textMuted, fontSize = 9.sp)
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
    view: View,
    dragController: NativeImageDragController,
    dropSettings: DropSettings,
    diagnostics: DropDiagnostics,
    highlighter: TargetHighlighter,
    onStatus: (String) -> Unit,
    onChanged: () -> Unit,
) {
    val colors = BoltTheme.colors
    var dragY by remember(item.id) { mutableFloatStateOf(0f) }
    var swiped by remember(item.id) { mutableStateOf(false) }
    var coordinates by remember(item.id) { mutableStateOf<LayoutCoordinates?>(null) }
    val customDragController = remember(item.id) { CustomTrackingDragController(RegisteredTargetDetector, highlighter) }
    var ownsGesture by remember(item.id) { mutableStateOf(false) }
    DisposableEffect(item.id) {
        onDispose { if (ownsGesture) { customDragController.cancel(); StackOperation.release() } }
    }
    fun removeItem(deleteOriginal: Boolean = false) {
        runCatching { repository.remove(item.id, deleteOriginal) }.onSuccess { onChanged() }
            .onFailure { onStatus("Screenshot index could not be updated; image kept") }
    }
    fun runRequest(request: DropRequest) {
        val order = dropSettings.enabledOrder()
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
    val bitmap by produceState<android.graphics.Bitmap?>(initialValue = null, key1 = item.thumbnailPath) {
        value = withContext(Dispatchers.IO) { runCatching { repository.thumbnail(item) }.getOrNull() }
    }
    Box(
        modifier = Modifier
            .width(112.dp)
            .height(126.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(colors.background.copy(alpha = 0.72f))
            .onGloballyPositioned { coordinates = it }
            .pointerInput(item.id, preferences.allowStackSwipeDismiss) {
                if (preferences.allowStackSwipeDismiss) {
                    detectVerticalDragGestures(
                        onVerticalDrag = { change, amount ->
                            dragY += amount
                            if (dragY < -76f * view.resources.displayMetrics.density && !swiped && !StackOperation.busy()) {
                                swiped = true
                                change.consume()
                                removeItem()
                            }
                        },
                        onDragEnd = { dragY = 0f; swiped = false },
                        onDragCancel = { dragY = 0f; swiped = false },
                    )
                }
            }
            .pointerInput(item.id, item.mimeType, preferences.useCustomTrackingDrag, bitmap) {
                if (preferences.useCustomTrackingDrag) {
                    detectDragGesturesAfterLongPress(
                        onDragStart = { position ->
                            if (StackOperation.acquire()) {
                                ownsGesture = true
                                runCatching {
                                    val uri = item.contentUri(context)
                                    repository.protectUri(uri)
                                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                    customDragController.begin(uri, item.mimeType)
                                    coordinates?.toScreenCoordinates(view, position)?.let { customDragController.move(it.x, it.y) }
                                }.onFailure {
                                    ownsGesture = false
                                    StackOperation.release()
                                    onStatus("Screenshot unavailable; drag cancelled")
                                }
                            }
                        },
                        onDrag = { change, _ ->
                            if (ownsGesture) coordinates?.toScreenCoordinates(view, change.position)?.let { customDragController.move(it.x, it.y) }
                            change.consume()
                        },
                        onDragEnd = {
                            if (ownsGesture) {
                                ownsGesture = false
                                val request = runCatching { customDragController.takeRequest() }.getOrNull()
                                if (request == null) {
                                    customDragController.cancel()
                                    StackOperation.release()
                                    diagnostics.recordSafely(DropResult(DropOutcome.CANCELLED, "No target at release", "custom"), null, false)
                                    onStatus("No editable target at release; screenshot kept.")
                                } else runRequest(request)
                            }
                        },
                        onDragCancel = {
                            if (ownsGesture) {
                                ownsGesture = false
                                customDragController.cancel()
                                StackOperation.release()
                                diagnostics.recordSafely(DropResult(DropOutcome.CANCELLED, "Custom drag cancelled", "custom"), null, false)
                                onStatus("Custom drag cancelled. Screenshot kept.")
                            }
                        },
                    )
                } else {
                    detectTapGestures(onLongPress = {
                        if (DropMethodIds.NATIVE !in dropSettings.enabledOrder()) {
                            onStatus("Native image drag is disabled in Drop Pipeline settings")
                            return@detectTapGestures
                        }
                        if (!StackOperation.acquire()) return@detectTapGestures
                        val uri = runCatching { item.contentUri(context).also { repository.protectUri(it) } }.getOrElse {
                            StackOperation.release()
                            onStatus("Screenshot unavailable; drag cancelled")
                            return@detectTapGestures
                        }
                        val dragStartedAt = SystemClock.elapsedRealtime()
                        val started = dragController.start(view, uri, item.mimeType, bitmap) { accepted ->
                            handleNativeDragResult(context, item, repository, preferences, accepted, dragStartedAt, onStatus, onChanged)
                        }
                        if (!started) {
                            StackOperation.release()
                            diagnostics.recordSafely(DropResult(DropOutcome.UNSUPPORTED, "Native drag could not be started", DropMethodIds.NATIVE,
                                SystemClock.elapsedRealtime() - dragStartedAt), null, false)
                            onStatus("Native image drag is unavailable on this Android version")
                        }
                    })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(bitmap = bitmap!!.asImageBitmap(), contentDescription = "Screenshot thumbnail", modifier = Modifier.fillMaxWidth().height(126.dp))
        } else {
            Text("Image unavailable", color = colors.textMuted, fontSize = 9.sp, modifier = Modifier.padding(8.dp))
        }
        if (preferences.allowStackDelete) {
            Box(
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(44.dp)
                    .clip(CircleShape).background(colors.background.copy(alpha = 0.82f))
                                .clickable { if (!StackOperation.busy()) removeItem() },
                contentAlignment = Alignment.Center,
            ) { Text("×", color = colors.textPrimary, fontSize = 17.sp) }
        }
        Box(
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(44.dp)
                .background(colors.background.copy(alpha = 0.88f)).clickable {
                    if (!StackOperation.acquire()) return@clickable
                    val copyStartedAt = SystemClock.elapsedRealtime()
                    try {
                        val uri = item.contentUri(context)
                        repository.protectUri(uri)
                        val result = com.redbolt.screenshot.drop.ClipboardOnlyMethod().execute(context, DropRequest(uri, item.mimeType, null))
                        diagnostics.recordSafely(result.copy(elapsedMs = SystemClock.elapsedRealtime() - copyStartedAt), null, false)
                        onStatus(if (result.outcome == DropOutcome.COPIED) context.getString(com.redbolt.screenshot.R.string.stack_copied) else result.reason)
                    } catch (_: Exception) {
                        diagnostics.recordSafely(DropResult(DropOutcome.UNCERTAIN, "Clipboard operation failed", DropMethodIds.CLIPBOARD), null, false)
                        onStatus("Clipboard operation failed; screenshot kept")
                    } finally { StackOperation.release() }
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(context.getString(com.redbolt.screenshot.R.string.stack_copy), color = colors.textPrimary,
                fontSize = 8.sp, fontWeight = FontWeight.Bold)
        }
        Box(
            modifier = Modifier.align(Alignment.TopStart).padding(4.dp)
                .sizeIn(minWidth = 48.dp, minHeight = 44.dp)
                .clip(RoundedCornerShape(8.dp)).background(colors.accent)
                .clickable {
                    if (!StackOperation.acquire()) return@clickable
                    try {
                        val target = TargetAccessRegistry.active?.focusedTarget()
                        if (target != null) highlighter.highlight(target)
                        val uri = item.contentUri(context)
                        repository.protectUri(uri)
                        if (target == null) {
                            StackOperation.release()
                            onStatus("Focus an editable target before choosing INSERT. Use COPY for manual paste.")
                        } else runRequest(DropRequest(uri, item.mimeType, target))
                    } catch (_: Exception) {
                        highlighter.clear()
                        StackOperation.release()
                        onStatus("Screenshot or target unavailable; image kept")
                    }
                }.padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) { Text("INSERT", color = colors.background, fontSize = 8.sp, fontWeight = FontWeight.Bold) }
    }
}

private fun LayoutCoordinates.toScreenCoordinates(host: View, local: Offset): Offset {
    if (!isAttached) return Offset.Unspecified
    val window = localToWindow(local)
    val windowLocation = IntArray(2)
    val screenLocation = IntArray(2)
    host.getLocationInWindow(windowLocation)
    host.getLocationOnScreen(screenLocation)
    return Offset(
        window.x + screenLocation[0] - windowLocation[0],
        window.y + screenLocation[1] - windowLocation[1],
    )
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
