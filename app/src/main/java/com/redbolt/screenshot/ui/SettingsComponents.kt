package com.redbolt.screenshot.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.redbolt.screenshot.R
import com.redbolt.screenshot.drop.*
import com.redbolt.screenshot.overlay.StackIcon
import com.redbolt.screenshot.overlay.StackIconKind
import com.redbolt.screenshot.ui.theme.BoltTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BoltSwitch(title: String, checked: Boolean, change: (Boolean) -> Unit, enabled: Boolean = true) {
    val c = BoltTheme.colors
    // One explicit touch/accessibility target; the visual Switch must not handle
    // clicks itself or expose a second independently toggling region.
    Box(
        modifier = Modifier.sizeIn(minWidth = 56.dp, minHeight = 48.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = change)
            .semantics { contentDescription = title },
        contentAlignment = Alignment.Center,
    ) {
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = if (c.accent == c.textPrimary) c.background else c.textPrimary,
                checkedTrackColor = c.accent, checkedBorderColor = c.accent,
                uncheckedThumbColor = c.textMuted, uncheckedTrackColor = c.surface, uncheckedBorderColor = c.border,
                disabledCheckedThumbColor = c.textPrimary.copy(alpha = .4f), disabledCheckedTrackColor = c.accent.copy(alpha = .3f),
                disabledUncheckedThumbColor = c.textMuted.copy(alpha = .4f), disabledUncheckedTrackColor = c.surface,
            ),
        )
    }
}

@Composable
internal fun SectionHeading(title: String) {
    Text(title, color = BoltTheme.colors.textPrimary, fontSize = 19.sp, lineHeight = 24.sp,
        fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 16.dp, bottom = 8.dp))
}

@Composable
internal fun Description(text: String) {
    Text(text, color = BoltTheme.colors.textMuted, fontSize = 13.sp, lineHeight = 18.sp,
        modifier = Modifier.padding(bottom = 6.dp))
}

private fun methodTitle(id: String): Int = when (id) {
    DropMethodIds.NATIVE -> R.string.drop_native_title
    DropMethodIds.SMART -> R.string.drop_smart_title
    DropMethodIds.IME -> R.string.drop_ime_title
    DropMethodIds.GESTURE -> R.string.drop_gesture_title
    DropMethodIds.INPUT_CONNECTION -> R.string.drop_input_connection_title
    DropMethodIds.IME_COMMIT -> R.string.drop_ime_commit_title
    DropMethodIds.SHARE -> R.string.drop_share_title
    else -> R.string.drop_clipboard_title
}
private fun methodDescription(id: String): Int = when (id) {
    DropMethodIds.NATIVE -> R.string.drop_native_subtitle
    DropMethodIds.SMART -> R.string.drop_smart_subtitle_on
    DropMethodIds.IME -> R.string.drop_ime_subtitle
    DropMethodIds.GESTURE -> R.string.drop_gesture_subtitle
    DropMethodIds.INPUT_CONNECTION -> R.string.drop_input_connection_subtitle
    DropMethodIds.IME_COMMIT -> R.string.drop_ime_commit_subtitle
    DropMethodIds.SHARE -> R.string.drop_share_subtitle
    else -> R.string.drop_clipboard_subtitle
}

/** One list owns scrolling, including controls on either side of the priority rows. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun InsertionOrderList(
    methods: List<DropMethodSetting>, onMove: (Int, Int) -> Unit,
    onToggle: (String, Boolean) -> Unit, status: (DropMethodSetting) -> String,
    header: @Composable () -> Unit, footer: @Composable () -> Unit,
) {
    val c = BoltTheme.colors
    val context = LocalContext.current
    val state = rememberLazyListState()
    val currentMethods by rememberUpdatedState(methods)
    val move by rememberUpdatedState(onMove)
    var dragged by remember { mutableStateOf<String?>(null) }
    var center by remember { mutableFloatStateOf(0f) }
    var lastMoveTo by remember { mutableStateOf<String?>(null) }
    var revealAfterDrag by remember { mutableStateOf<String?>(null) }
    val edge = with(LocalDensity.current) { 64.dp.toPx() }

    fun moveAcross() {
        val id = dragged ?: return
        val visible = state.layoutInfo.visibleItemsInfo
        val active = visible.firstOrNull { it.key == id } ?: return
        val current = currentMethods.indexOfFirst { it.id == id }
        if (current < 0) return
        val direction = center - (active.offset + active.size / 2f)
        val candidate = if (direction > 0) visible.lastOrNull { item ->
            val to = currentMethods.indexOfFirst { it.id == item.key }
            to > current && center > item.offset + item.size / 2f
        } else visible.firstOrNull { item ->
            val to = currentMethods.indexOfFirst { it.id == item.key }
            to in 0 until current && center < item.offset + item.size / 2f
        }
        val destination = candidate?.let { item -> currentMethods.indexOfFirst { it.id == item.key } } ?: -1
        if (candidate == null) { lastMoveTo = null; return }
        if (destination >= 0 && candidate.key != lastMoveTo) {
            lastMoveTo = candidate.key as String
            // LazyColumn normally anchors to its first visible *key*. A move
            // across that key must keep the viewport's numeric slot instead,
            // or the newly reordered card can jump outside the viewport.
            val first = state.firstVisibleItemIndex
            val offset = state.firstVisibleItemScrollOffset
            move(current, destination)
            if (first in (minOf(current, destination) + 1)..(maxOf(current, destination) + 1)) {
                state.requestScrollToItem(first, offset)
            }
        }
    }

    fun finishDrag() {
        revealAfterDrag = dragged
        dragged = null
        lastMoveTo = null
    }

    LaunchedEffect(revealAfterDrag) {
        val id = revealAfterDrag ?: return@LaunchedEffect
        // Let the final reordering and its new keyed layout settle first.
        withFrameNanos { }
        val index = currentMethods.indexOfFirst { it.id == id }
        if (index >= 0) {
            val info = state.layoutInfo
            val row = info.visibleItemsInfo.firstOrNull { it.key == id && it.index == index + 1 }
            val rowCenter = row?.let { it.offset + it.size / 2f }
            // The grip is vertically centered in the row. Only correct the
            // scroll if that grip would otherwise be outside the viewport.
            if (rowCenter == null || rowCenter < info.viewportStartOffset ||
                rowCenter >= info.viewportEndOffset
            ) {
                state.scrollToItem(index + 1)
            }
        }
        revealAfterDrag = null
    }

    LaunchedEffect(dragged) {
        while (dragged != null) {
            val info = state.layoutInfo
            val top = info.viewportStartOffset + edge
            val bottom = info.viewportEndOffset - edge
            val speed = when {
                center < top -> -((top - center) / 5f).coerceIn(2f, 26f)
                center > bottom -> ((center - bottom) / 5f).coerceIn(2f, 26f)
                else -> 0f
            }
            moveAcross()
            if (speed != 0f && state.layoutInfo.visibleItemsInfo.any { it.key == dragged }) state.scrollBy(speed)
            moveAcross()
            delay(16)
        }
    }

    LazyColumn(state = state, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item("header") { Column { header() } }
        itemsIndexed(methods, key = { _, method -> method.id }) { index, method ->
            val id = method.id
            val title = context.getString(methodTitle(id))
            val lifted = dragged == id
            val shape = RoundedCornerShape(14.dp)
            val item = state.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id }
            val translation = if (lifted && item != null) center - item.offset - item.size / 2f else 0f
            Row(
                Modifier.fillMaxWidth().then(if (lifted) Modifier.zIndex(2f).graphicsLayer {
                    translationY = translation; shadowElevation = 12.dp.toPx(); this.shape = shape; clip = false
                } else Modifier.animateItem()).clip(shape)
                    .background(c.surface).border(if (lifted) 2.dp else 1.dp, if (lifted) c.accent else c.border, shape)
                    .padding(vertical = 10.dp, horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(48.dp)
                    .semantics {
                        contentDescription = "Reorder $title, priority ${index + 1}"
                        customActions = buildList {
                            if (index > 0) add(CustomAccessibilityAction("Move earlier") { onMove(index, index - 1); true })
                            if (index < methods.lastIndex) add(CustomAccessibilityAction("Move later") { onMove(index, index + 1); true })
                        }
                    }
                    .pointerInput(id) {
                        detectDragGestures(
                            onDragStart = {
                                state.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id }?.let {
                                    revealAfterDrag = null
                                    center = it.offset + it.size / 2f; dragged = id; lastMoveTo = null
                                }
                            },
                            onDragEnd = { if (dragged == id) finishDrag() },
                            onDragCancel = { if (dragged == id) finishDrag() },
                            onDrag = { change, amount ->
                                if (dragged == id) { change.consume(); center += amount.y; moveAcross() }
                            },
                        )
                    }, contentAlignment = Alignment.Center) {
                    StackIcon(StackIconKind.GRIP, if (lifted) c.accent else c.textPrimary)
                }
                Column(Modifier.weight(1f).padding(end = 4.dp)) {
                    Text("${index + 1}. $title", color = c.textPrimary, fontSize = 15.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium)
                    Text(context.getString(methodDescription(id)), color = c.textMuted, fontSize = 13.sp, lineHeight = 17.sp)
                    Text(status(method), color = if (method.enabled) c.textPrimary else c.textMuted, fontSize = 12.sp,
                        lineHeight = 16.sp, modifier = Modifier.padding(top = 6.dp))
                }
                BoltSwitch(title, method.enabled, { onToggle(id, it) })
            }
        }
        item("footer") { Column { footer() } }
    }
}

@Composable
internal fun DiagnosticsPanel(readiness: String) {
    val context = LocalContext.current
    val c = BoltTheme.colors
    val diagnostics = remember(context) { FileDropDiagnostics(context) }
    val version by FileDropDiagnostics.changes.collectAsState()
    val storageError by FileDropDiagnostics.error.collectAsState()
    var entries by remember { mutableStateOf(emptyList<String>()) }
    var capturing by remember { mutableStateOf(diagnostics.captureActive()) }
    var notice by remember { mutableStateOf<String?>(null) }
    var clearConfirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    suspend fun refresh() { entries = withContext(Dispatchers.IO) { diagnostics.recentDescriptions() }; capturing = diagnostics.captureActive() }
    LaunchedEffect(version) { refresh() }
    LaunchedEffect(capturing) {
        while (capturing) { delay(1000); capturing = diagnostics.captureActive() }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            notice = withContext(Dispatchers.IO) {
                runCatching {
                    val report = diagnostics.report()
                    context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(report.toByteArray(Charsets.UTF_8)) }
                        ?: error("No output stream")
                    "Sanitized report exported"
                }.getOrElse { "Export failed: ${it.javaClass.simpleName}" }
            }
        }
    }
    SectionHeading("Service status")
    Description(readiness)
    SectionHeading("Diagnostic capture")
    Description("Capture the next five deliberate drag or INSERT attempts, up to five minutes. Structural window and node data only; no messages, screenshot pixels, clipboard payloads or private image paths. Stops on process restart.")
    DiagnosticButton(if (capturing) "Stop diagnostic capture" else "Start diagnostic capture") {
        if (capturing) diagnostics.stopCapture() else diagnostics.startCapture()
        capturing = diagnostics.captureActive()
    }
    Description(if (capturing) "Capture active — switch apps and reproduce the issue" else "Capture stopped")
    DiagnosticButton("Export sanitized JSON") { export.launch("BoltShot-diagnostics.json") }
    DiagnosticButton("Copy sanitized report") {
        scope.launch {
            notice = runCatching {
                val report = withContext(Dispatchers.IO) { diagnostics.report() }
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("BoltShot diagnostics", report))
                "Sanitized report copied"
            }.getOrElse { "Copy failed: ${it.javaClass.simpleName}" }
        }
    }
    DiagnosticButton("Refresh") { scope.launch { refresh() } }
    DiagnosticButton("Clear diagnostics") { clearConfirm = true }
    if (clearConfirm) AlertDialog(onDismissRequest = { clearConfirm = false },
        title = { Text("Clear diagnostics?") }, text = { Text("This clears local attempt history and stops the capture session.") },
        confirmButton = { TextButton(onClick = {
            clearConfirm = false
            scope.launch {
                notice = withContext(Dispatchers.IO) { runCatching { diagnostics.clear(); "Diagnostics cleared" }.getOrElse { "Clear failed: ${it.javaClass.simpleName}" } }
                refresh()
            }
        }) { Text("Clear") } },
        dismissButton = { TextButton(onClick = { clearConfirm = false }) { Text("Cancel") } })
    notice?.let { Description(it) }
    storageError?.let { Text(it, color = c.accent, fontSize = 14.sp) }
    SectionHeading("Attempt history")
    if (entries.isEmpty()) Description("No recorded attempts yet.")
    entries.forEach { entry ->
        var expanded by remember(entry) { mutableStateOf(false) }
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(c.surface)
            .clickable { expanded = !expanded }.padding(12.dp)) {
            Text(entry.substringBefore('\n'), color = c.textPrimary, fontSize = 13.sp, lineHeight = 17.sp)
            Text(entry.substringAfter('\n', ""), color = c.textMuted, fontSize = 13.sp, lineHeight = 17.sp,
                maxLines = if (expanded) Int.MAX_VALUE else 2)
        }
    }
}

@Composable
private fun DiagnosticButton(label: String, onClick: () -> Unit) {
    val c = BoltTheme.colors
    Button(onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        colors = ButtonDefaults.buttonColors(containerColor = c.surface, contentColor = c.textPrimary)) {
        Text(label, fontSize = 14.sp)
    }
}
