package com.redbolt.screenshot.overlay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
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
import com.redbolt.screenshot.drop.AccessibilityTargetHighlighter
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
import com.redbolt.screenshot.handler.ScreenshotPreferences
import com.redbolt.screenshot.ui.theme.BoltTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.produceState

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
    val expandedWidth = (LocalConfiguration.current.screenWidthDp - 16).coerceIn(280, 360).dp
    var expanded by remember { mutableStateOf(false) }
    var dragStatus by remember { mutableStateOf(context.getString(com.redbolt.screenshot.R.string.stack_drag_hint)) }
    val dragController = remember { NativeImageDragController() }
    val dropSettings = remember { DropSettings(context) }
    val diagnostics = remember { FileDropDiagnostics(context) }
    val highlighter = remember { TargetHighlighterRegistry.create(context) }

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
    highlighter: AccessibilityTargetHighlighter,
    onStatus: (String) -> Unit,
    onChanged: () -> Unit,
) {
    val colors = BoltTheme.colors
    var dragY by remember(item.id) { mutableFloatStateOf(0f) }
    var swiped by remember(item.id) { mutableStateOf(false) }
    var coordinates by remember(item.id) { mutableStateOf<LayoutCoordinates?>(null) }
    val customDragController = remember(item.id) { CustomTrackingDragController(RegisteredTargetDetector, highlighter) }
    val bitmap by produceState<android.graphics.Bitmap?>(initialValue = null, key1 = item.thumbnailPath) {
        value = withContext(Dispatchers.IO) { if (item.thumbnailFile.isFile) BitmapFactory.decodeFile(item.thumbnailPath) else null }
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
                            if (dragY < -76f && !swiped) {
                                swiped = true
                                change.consume()
                                repository.remove(item.id)
                                onChanged()
                            }
                        },
                        onDragEnd = { dragY = 0f; swiped = false },
                        onDragCancel = { dragY = 0f; swiped = false },
                    )
                }
            }
            .pointerInput(item.id, item.mimeType, preferences.useCustomTrackingDrag) {
                if (preferences.useCustomTrackingDrag) {
                    detectDragGesturesAfterLongPress(
                        onDragStart = { position ->
                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            customDragController.begin(item.contentUri(context), item.mimeType)
                            coordinates?.toScreenCoordinates(view, position)?.let { customDragController.move(it.x, it.y) }
                        },
                        onDrag = { change, _ ->
                            coordinates?.toScreenCoordinates(view, change.position)?.let { customDragController.move(it.x, it.y) }
                            change.consume()
                        },
                        onDragEnd = {
                            val pipeline = DropPipelineProvider.create(diagnostics)
                            Thread {
                                val result = customDragController.finish(context, pipeline, dropSettings.enabledOrder())
                                Handler(Looper.getMainLooper()).post {
                                    highlighter.clear()
                                    onStatus("${result.outcome}: ${result.reason}")
                                    if (result.outcome == DropOutcome.SUCCESS) {
                                        repository.remove(item.id, deleteOriginal = preferences.stackAutoDelete)
                                        onChanged()
                                    }
                                }
                            }.start()
                        },
                        onDragCancel = {
                            customDragController.cancel()
                            onStatus("Custom drag cancelled. Screenshot kept.")
                        },
                    )
                } else {
                    detectTapGestures(onLongPress = {
                        if (DropMethodIds.NATIVE !in dropSettings.enabledOrder()) {
                            onStatus("Native image drag is disabled in Drop Pipeline settings")
                            return@detectTapGestures
                        }
                        TargetAccessRegistry.active?.clearLastDragTarget()
                        val uri = item.contentUri(context)
                        val dragStartedAt = SystemClock.elapsedRealtime()
                        val started = dragController.start(view, uri, item.mimeType) { accepted ->
                            handleNativeDragResult(context, item, repository, preferences, accepted, dragStartedAt, onStatus, onChanged)
                        }
                        if (!started) {
                            diagnostics.record(DropResult(DropOutcome.UNSUPPORTED, "Native drag could not be started", DropMethodIds.NATIVE,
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
                                .clickable { repository.remove(item.id); onChanged() },
                contentAlignment = Alignment.Center,
            ) { Text("×", color = colors.textPrimary, fontSize = 17.sp) }
        }
        Box(
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(44.dp)
                .background(colors.background.copy(alpha = 0.88f)).clickable {
                    val uri = item.contentUri(context)
                    val copyStartedAt = SystemClock.elapsedRealtime()
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newUri(context.contentResolver, "Screenshot", uri))
                    diagnostics.record(DropResult(DropOutcome.COPIED, "Image copied for manual paste", DropMethodIds.CLIPBOARD,
                        SystemClock.elapsedRealtime() - copyStartedAt), null, false)
                    onStatus(context.getString(com.redbolt.screenshot.R.string.stack_copied))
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
                    val target = TargetAccessRegistry.active?.focusedTarget()
                    if (target != null) highlighter.highlight(target)
                    val request = DropRequest(item.contentUri(context), item.mimeType, target)
                    val pipeline = DropPipelineProvider.create(diagnostics)
                    Thread {
                        val result = pipeline.execute(context, request, dropSettings.enabledOrder())
                        Handler(Looper.getMainLooper()).post {
                            highlighter.clear()
                            onStatus("${result.outcome}: ${result.reason}")
                            if (result.outcome == com.redbolt.screenshot.drop.DropOutcome.SUCCESS) {
                                repository.remove(item.id, deleteOriginal = preferences.stackAutoDelete)
                                onChanged()
                            }
                        }
                    }.start()
                }.padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) { Text("INSERT", color = colors.background, fontSize = 8.sp, fontWeight = FontWeight.Bold) }
    }
}

private fun LayoutCoordinates.toScreenCoordinates(host: View, local: Offset): Offset {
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
    if (!accepted) {
        val target = TargetAccessRegistry.active?.lastDragTarget()
        DropVerificationState.remove(target?.packageName)
        FileDropDiagnostics(context).record(
            DropResult(DropOutcome.UNCERTAIN, "Android reported unconsumed drag; cancellation and rejection are indistinguishable", DropMethodIds.NATIVE,
                SystemClock.elapsedRealtime() - startedAtMs),
            target?.packageName,
            false,
        )
        onStatus("Drop was rejected or cancelled; Android does not distinguish these outcomes. No paste fallback was run; screenshot kept.")
        return
    }
    val target = TargetAccessRegistry.active?.lastDragTarget()
    if (target == null) {
        FileDropDiagnostics(context).record(
            DropResult(DropOutcome.UNCERTAIN, "Android accepted drag without observable target evidence", DropMethodIds.NATIVE,
                SystemClock.elapsedRealtime() - startedAtMs),
            null,
            false,
        )
        onStatus("Android accepted the drop, but no target evidence was available. Screenshot kept.")
        return
    }
    Thread {
        val request = DropRequest(item.contentUri(context), item.mimeType, target)
        val result = DropPipelineProvider.verifyNative(context, request, startedAtMs)
        FileDropDiagnostics(context).record(result, target.packageName, false)
        Handler(Looper.getMainLooper()).post {
            onStatus("${result.outcome}: ${result.reason}")
            if (result.outcome == DropOutcome.SUCCESS) {
                repository.remove(item.id, deleteOriginal = preferences.stackAutoDelete)
                onChanged()
            }
        }
    }.start()
}
