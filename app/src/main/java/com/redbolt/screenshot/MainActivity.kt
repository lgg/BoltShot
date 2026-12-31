package com.redbolt.screenshot

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.text.font.FontWeight
import com.redbolt.screenshot.ui.InsertionOrderList
import com.redbolt.screenshot.ui.BoltSwitch
import com.redbolt.screenshot.ui.SectionHeading
import com.redbolt.screenshot.ui.Description
import com.redbolt.screenshot.ui.DiagnosticsPanel
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.redbolt.screenshot.accessibility.DropAccessibilityService
import com.redbolt.screenshot.handler.BoltThemeId
import com.redbolt.screenshot.handler.PromptAction
import com.redbolt.screenshot.handler.PromptPosition
import com.redbolt.screenshot.handler.ScreenshotActions
import com.redbolt.screenshot.handler.ScreenshotPreferences
import com.redbolt.screenshot.handler.ScreenshotPromptLauncher
import com.redbolt.screenshot.drop.DropSettings
import com.redbolt.screenshot.drop.DropMethodSetting
import com.redbolt.screenshot.drop.DropMethodIds
import com.redbolt.screenshot.overlay.ScreenshotOverlay
import com.redbolt.screenshot.service.ScreenshotMonitorService
import com.redbolt.screenshot.ui.theme.BoltScreenshotTheme
import com.redbolt.screenshot.ui.theme.BoltTheme
import com.redbolt.screenshot.ui.theme.BoltThemePresets
import com.redbolt.screenshot.ui.theme.BodyFont
import com.redbolt.screenshot.ui.theme.DotoFont
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private val app by lazy { application as ScreenshotApplication }
    private val dropSettings by lazy { DropSettings(this) }

    private var monitorEnabled by mutableStateOf(true)
    private var instantPrompt by mutableStateOf(true)
    private var promptPosition by mutableStateOf(PromptPosition.CENTER)
    private var vibrateOnPrompt by mutableStateOf(true)
    private var tapOutsideToDismiss by mutableStateOf(true)
    private var detectionDelayMs by mutableFloatStateOf(
        ScreenshotPreferences.DEFAULT_DETECTION_DELAY_MS.toFloat(),
    )
    private var selectedTheme by mutableStateOf(BoltThemeId.BOLT_RED)
    private var copyRowOnTop by mutableStateOf(true)
    private var floatingStackEnabled by mutableStateOf(true)
    private var floatingPromptEnabled by mutableStateOf(true)
    private var awaitingOverlayGrant = false
    private var showStackAfterGrant = false
    private var alwaysShowStack by mutableStateOf(false)
    private var expandStackOnCapture by mutableStateOf(true)
    private var showUsageHints by mutableStateOf(true)
    private var resumeRevision by mutableStateOf(0)
    private var showStackCounter by mutableStateOf(true)
    private var allowStackDelete by mutableStateOf(true)
    private var allowStackSwipeDismiss by mutableStateOf(true)
    private var stackAutoDelete by mutableStateOf(false)
    private var confirmClearStack by mutableStateOf(false)
    private var stackItemLimit by mutableFloatStateOf(10f)
    private var useCustomTrackingDrag by mutableStateOf(false)
    private var targetDetectionMode by mutableStateOf("auto")
    private var dropMethods by mutableStateOf<List<DropMethodSetting>>(emptyList())
    private var hasMediaPermission by mutableStateOf(false)
    private var hasNotificationPermission by mutableStateOf(true)
    private var hasOverlayPermission by mutableStateOf(false)
    private var hasAllFilesAccess by mutableStateOf(false)
    private var hasDropAccessibility by mutableStateOf(false)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        hasMediaPermission = hasMediaAccess()
        hasNotificationPermission = hasNotificationAccess()
        syncMonitorState()
    }

    private val legacyWritePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        hasAllFilesAccess = ScreenshotActions.hasAllFilesAccess(this)
    }

    private fun requestInstantDeletePermission() {
        when {
            Build.VERSION.SDK_INT <= Build.VERSION_CODES.P ->
                legacyWritePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> ScreenshotActions.openAllFilesAccessSettings(this)
            else -> android.widget.Toast.makeText(this, "Android 10 requires per-image deletion confirmation",
                android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadPreferences()
        awaitingOverlayGrant = savedInstanceState?.getBoolean("awaitingOverlayGrant") ?: false
        showStackAfterGrant = savedInstanceState?.getBoolean("showStackAfterGrant") ?: false
        hasMediaPermission = hasMediaAccess()
        hasNotificationPermission = hasNotificationAccess()
        hasOverlayPermission = Settings.canDrawOverlays(this)
        hasAllFilesAccess = ScreenshotActions.hasAllFilesAccess(this)
        hasDropAccessibility = DropAccessibilityService.isEnabled(this)
        enableEdgeToEdge()

        if (!hasMediaPermission || !hasNotificationPermission) {
            requestNeededPermissions()
        } else if (monitorEnabled) {
            ScreenshotMonitorService.start(this)
        }

        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull()

        setContent {
            BoltScreenshotTheme(themeId = selectedTheme) {
                val colors = BoltTheme.colors
                var tab by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("General") }
                val stateHolder = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
                DisposableEffect(Unit) {
                    val observer = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
                        override fun onChange(selfChange: Boolean) {
                            hasDropAccessibility = DropAccessibilityService.isEnabled(this@MainActivity)
                            resumeRevision++
                        }
                    }
                    val keys = listOf(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        Settings.Secure.ACCESSIBILITY_ENABLED, Settings.Secure.DEFAULT_INPUT_METHOD)
                    keys.forEach { runCatching { contentResolver.registerContentObserver(Settings.Secure.getUriFor(it), false, observer) } }
                    onDispose { runCatching { contentResolver.unregisterContentObserver(observer) } }
                }
                val connection by DropAccessibilityService.connectionUpdates.collectAsState()
                // Resume updates the permission and selected keyboard; lifecycle changes trigger live recomposition.
                val readiness = remember(connection, hasDropAccessibility, resumeRevision) {
                    DropAccessibilityService.readiness(this@MainActivity)
                }
                Column(Modifier.fillMaxSize().background(colors.background).statusBarsPadding().navigationBarsPadding()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("BOLT", fontFamily = DotoFont, color = colors.accent, fontSize = 23.sp)
                        Text("SHOT", fontFamily = DotoFont, color = colors.textPrimary, fontSize = 23.sp)
                    }
                    val tabs = listOf("General", "Widget", "Insertion", "Diagnostics", "About")
                    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                        val fontScale = androidx.compose.ui.platform.LocalDensity.current.fontScale
                        val rows = if (maxWidth < 500.dp || fontScale > 1.2f) listOf(tabs.take(3), tabs.drop(3)) else listOf(tabs)
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            rows.forEach { row ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    row.forEach { name ->
                                        Box(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                                            .background(if (tab == name) colors.surface else colors.background)
                                            .selectable(selected = tab == name, role = androidx.compose.ui.semantics.Role.Tab, onClick = { tab = name })
                                            .heightIn(min = 48.dp).padding(horizontal = 6.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
                                            Text(name, fontSize = 14.sp, color = if (tab == name) colors.accent else colors.textPrimary,
                                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                                fontWeight = if (tab == name) FontWeight.Bold else FontWeight.Normal)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    stateHolder.SaveableStateProvider(tab) {
                        if (tab == "Insertion") {
                            InsertionOrderList(
                                methods = dropMethods,
                                onMove = ::moveDropMethod,
                                onToggle = { id, enabled ->
                                    dropSettings.setEnabled(id, enabled); dropMethods = dropSettings.methods()
                                    ScreenshotOverlay.refreshStack()
                                },
                                status = { method -> methodReadiness(method, readiness) },
                                header = {
                                    SectionHeading("Accessibility")
                                    Description(readiness)
                                    SettingsButton("Open Android accessibility settings", false) { DropAccessibilityService.openSettings(this@MainActivity) }
                                    SectionHeading("Insertion priority")
                                    Description("Drag the grip to change the order. Enabled methods run one at a time; a definite pre-insertion failure can advance to the next method. An uncertain dispatch stops the chain.")
                                },
                                footer = {
                                    if (dropMethods.any { it.id == DropMethodIds.IME_COMMIT && it.enabled }) {
                                        SettingsButton(
                                            label = getString(R.string.image_keyboard_enable),
                                            primary = false,
                                            onClick = { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) },
                                        )
                                        SettingsButton(
                                            label = getString(R.string.image_keyboard_select),
                                            primary = false,
                                            onClick = { getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.showInputMethodPicker() },
                                        )
                                    }

                                    SettingsButton(
                                        label = getString(R.string.drop_reset_button),
                                        primary = false,
                                        onClick = {
                                            dropSettings.reset()
                                            dropMethods = dropSettings.methods()
                                            ScreenshotOverlay.refreshStack()
                                        },
                                    )

                                    SectionHeading("Drag and target detection")
                                    SettingRow(
                                        title = getString(R.string.custom_drag_title),
                                        subtitle = getString(R.string.custom_drag_subtitle),
                                        checked = useCustomTrackingDrag,
                                        onCheckedChange = {
                                            useCustomTrackingDrag = it
                                            app.preferences.useCustomTrackingDrag = it
                                            ScreenshotOverlay.refreshStack()
                                        },
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text("TARGET DETECTION", fontFamily = BodyFont, color = colors.textPrimary, fontSize = 17.sp)
                                    listOf(
                                        Triple("auto", "Automatic", "Prefer input focus, then hit-test editable fields"),
                                        Triple("focus", "Input focus", "Only the focused editor under the release point"),
                                        Triple("hit", "Hit testing", "Find the editable field under the release point"),
                                    ).forEach { (id, title, description) ->
                                        ChoiceRow(title, description, targetDetectionMode == id) {
                                            targetDetectionMode = id
                                            app.preferences.targetDetectionMode = id
                                        }
                                    }

                                },
                            )
                        } else Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            when (tab) {
                                "General" -> {
                                    SectionHeading("Screenshot monitoring")
                                    SettingRow(
                                        title = "MONITOR SCREENSHOTS",
                                        subtitle = if (hasMediaPermission) "Full photo access granted" else "Allow ALL photos, not selected photos, to detect new screenshots",
                                        checked = monitorEnabled && hasMediaPermission,
                                        onCheckedChange = { enabled ->
                                            if (!hasMediaPermission) {
                                                requestNeededPermissions()
                                                return@SettingRow
                                            }
                                            monitorEnabled = enabled
                                            app.preferences.isMonitorEnabled = enabled
                                            syncMonitorState()
                                        },
                                    )
                                    Spacer(modifier = Modifier.height(16.dp))

                                    Description(if (hasNotificationPermission) "Notifications allowed" else "Notifications are not allowed")
                                    if (!hasNotificationPermission || !hasMediaPermission)
                                        SettingsButton("Manage screenshot permissions", false) { requestNeededPermissions() }
                                    Text(
                                        text = getString(R.string.detection_delay_title),
                                        fontFamily = BodyFont,
                                        color = colors.textPrimary,
                                        fontSize = 15.sp,
                                    )
                                    Text(
                                        text = getString(R.string.detection_delay_subtitle),
                                        fontFamily = BodyFont,
                                        color = colors.textMuted,
                                        fontSize = 13.sp,
                                    )
                                    Text(
                                        text = getString(
                                            R.string.detection_delay_value,
                                            detectionDelayMs.roundToInt(),
                                        ),
                                        fontFamily = BodyFont,
                                        color = colors.accent,
                                        fontSize = 14.sp,
                                        modifier = Modifier.padding(top = 6.dp),
                                    )
                                    Slider(
                                        value = detectionDelayMs,
                                        onValueChange = { detectionDelayMs = it },
                                        onValueChangeFinished = {
                                            app.preferences.detectionDelayMs = detectionDelayMs.roundToInt().toLong()
                                        },
                                        valueRange = 0f..1000f,
                                        steps = 19,
                                        colors = SliderDefaults.colors(
                                            thumbColor = colors.textPrimary,
                                            activeTrackColor = colors.accent,
                                            inactiveTrackColor = colors.surface,
                                        ),
                                    )

                                    SectionHeading("Gallery and deletion")
                                    SettingRow(
                                        title = getString(R.string.all_files_title),
                                        subtitle = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                                            "Android 10 requires per-image deletion confirmation"
                                        } else if (hasAllFilesAccess) {
                                            getString(R.string.all_files_subtitle_on)
                                        } else {
                                            getString(R.string.all_files_subtitle_off)
                                        },
                                        checked = hasAllFilesAccess,
                                        onCheckedChange = {
                                            requestInstantDeletePermission()
                                        },
                                    )
                                    if (!hasAllFilesAccess && Build.VERSION.SDK_INT != Build.VERSION_CODES.Q) {
                                        Spacer(modifier = Modifier.height(12.dp))
                                        SettingsButton(
                                            label = getString(R.string.enable_all_files),
                                            primary = false,
                                            onClick = { requestInstantDeletePermission() },
                                        )
                                    }


                                    SectionHeading("Appearance")
                                    Description(getString(R.string.theme_subtitle))
                                    BoltThemeId.entries.chunked(2).forEach { rowThemes ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            rowThemes.forEach { theme ->
                                                ThemeOptionCard(
                                                    themeId = theme,
                                                    selected = selectedTheme == theme,
                                                    onClick = {
                                                        selectedTheme = theme
                                                        app.preferences.themeId = theme
                                                        ScreenshotOverlay.refreshStack()
                                                    },
                                                    modifier = Modifier.weight(1f),
                                                )
                                            }
                                            if (rowThemes.size == 1) {
                                                Spacer(modifier = Modifier.weight(1f))
                                            }
                                        }
                                        Spacer(modifier = Modifier.height(8.dp))
                                    }


                                }
                                "Widget" -> {
                                    SectionHeading("Floating stack")
                                    SettingRow(
                                        title = getString(R.string.overlay_permission_title),
                                        subtitle = if (hasOverlayPermission) {
                                            getString(R.string.overlay_permission_subtitle_on)
                                        } else {
                                            getString(R.string.overlay_permission_subtitle_off)
                                        },
                                        checked = hasOverlayPermission && floatingPromptEnabled,
                                        onCheckedChange = { setFloatingPrompt(it) },
                                    )

                                    Description(if (hasOverlayPermission) "Android overlay permission granted" else "Android overlay permission required")
                                    SettingRow(
                                        title = getString(R.string.stack_mode_title),
                                        subtitle = getString(R.string.stack_mode_subtitle),
                                        checked = floatingStackEnabled,
                                        onCheckedChange = {
                                            floatingStackEnabled = it
                                            app.preferences.floatingStackEnabled = it
                                            if (it) { ScreenshotOverlay.resetDismissed(this@MainActivity); syncMonitorState() } else ScreenshotOverlay.hide(this@MainActivity)
                                        },
                                    )

                                    if (floatingPromptEnabled && hasOverlayPermission && floatingStackEnabled) {
                                        Spacer(modifier = Modifier.height(12.dp))
                                        Text("DISPLAY MODE", fontFamily = BodyFont, color = colors.textMuted, fontSize = 14.sp)
                                        ChoiceRow(
                                            title = getString(R.string.stack_after_capture_title),
                                            subtitle = getString(R.string.stack_after_capture_subtitle),
                                            selected = !alwaysShowStack,
                                            onClick = { setAlwaysShow(false) },
                                        )
                                        ChoiceRow(
                                            title = getString(R.string.stack_always_title),
                                            subtitle = getString(R.string.stack_always_subtitle),
                                            selected = alwaysShowStack,
                                            onClick = { setAlwaysShow(true) },
                                        )
                                        run {
                                            Spacer(modifier = Modifier.height(8.dp))
                                            SettingRow(
                                                title = getString(R.string.stack_expand_on_capture_title),
                                                subtitle = getString(R.string.stack_expand_on_capture_subtitle),
                                                checked = expandStackOnCapture,
                                                onCheckedChange = {
                                                    expandStackOnCapture = it
                                                    app.preferences.expandStackOnCapture = it
                                                },
                                            )
                                        }
                                    }

                                    if (floatingStackEnabled) {
                                        if (!floatingPromptEnabled || !hasOverlayPermission) Description("Enable Floating Prompt to configure when the stack appears.")
                                        SettingsButton(
                                            label = getString(R.string.stack_show_now),
                                            primary = false,
                                            onClick = {
                                                if (!Settings.canDrawOverlays(this@MainActivity)) {
                                                    showStackAfterGrant = true
                                                    setFloatingPrompt(true)
                                                } else {
                                                    if (!floatingPromptEnabled) setFloatingPrompt(true)
                                                    ScreenshotOverlay.ensureStack(this@MainActivity)
                                                }
                                            },
                                        )
                                        Spacer(modifier = Modifier.height(12.dp))

                                        SectionHeading("Stack controls")
                                        Text(
                                            text = getString(R.string.stack_limit_title, stackItemLimit.roundToInt()),
                                            fontFamily = BodyFont,
                                            color = colors.textPrimary,
                                            fontSize = 14.sp,
                                            modifier = Modifier.padding(top = 12.dp),
                                        )
                                        Slider(
                                            value = stackItemLimit,
                                            onValueChange = { stackItemLimit = it },
                                            onValueChangeFinished = {
                                                val limit = stackItemLimit.roundToInt()
                                                app.preferences.stackItemLimit = limit
                                                ScreenshotOverlay.trimStoredStack(this@MainActivity, limit)
                                            },
                                            valueRange = 1f..100f,
                                            steps = 98,
                                            colors = SliderDefaults.colors(thumbColor = colors.textPrimary, activeTrackColor = colors.accent, inactiveTrackColor = colors.surface),
                                        )

                                        SettingRow(
                                            title = getString(R.string.stack_counter_title),
                                            subtitle = getString(R.string.stack_counter_subtitle),
                                            checked = showStackCounter,
                                            onCheckedChange = { showStackCounter = it; app.preferences.showStackCounter = it; ScreenshotOverlay.refreshStack() },
                                        )
                                        Spacer(modifier = Modifier.height(12.dp))

                                        SettingRow("Show usage hints", "Show the idle tutorial in the floating stack. Progress and errors always appear.", showUsageHints) {
                                            showUsageHints = it; app.preferences.showUsageHints = it; ScreenshotOverlay.refreshStack()
                                        }
                                        SettingRow(
                                            title = getString(R.string.stack_delete_title),
                                            subtitle = getString(R.string.stack_delete_subtitle),
                                            checked = allowStackDelete,
                                            onCheckedChange = { allowStackDelete = it; app.preferences.allowStackDelete = it; ScreenshotOverlay.refreshStack() },
                                        )
                                        Spacer(modifier = Modifier.height(12.dp))
                                        SettingRow(
                                            title = getString(R.string.stack_swipe_title),
                                            subtitle = getString(R.string.stack_swipe_subtitle),
                                            checked = allowStackSwipeDismiss,
                                            onCheckedChange = { allowStackSwipeDismiss = it; app.preferences.allowStackSwipeDismiss = it; ScreenshotOverlay.refreshStack() },
                                        )
                                        Spacer(modifier = Modifier.height(12.dp))
                                        SettingRow(
                                            title = getString(R.string.stack_auto_delete_title),
                                            subtitle = getString(R.string.stack_auto_delete_subtitle),
                                            checked = stackAutoDelete,
                                            onCheckedChange = { stackAutoDelete = it; app.preferences.stackAutoDelete = it; ScreenshotOverlay.refreshStack() },
                                        )
                                        Spacer(modifier = Modifier.height(10.dp))
                                        SettingsButton(
                                            label = getString(R.string.stack_clear_button),
                                            primary = false,
                                            onClick = { confirmClearStack = true },
                                        )
                                        if (confirmClearStack) {
                                            androidx.compose.material3.AlertDialog(
                                                onDismissRequest = { confirmClearStack = false },
                                                title = { Text("Clear all stored screenshots?") },
                                                text = { Text("This also invalidates previously copied or shared BoltShot URIs. Gallery originals are not deleted.") },
                                                confirmButton = { androidx.compose.material3.TextButton(onClick = {
                                                    confirmClearStack = false
                                                    ScreenshotOverlay.clearStoredStack(this@MainActivity)
                                                }) { Text("Clear") } },
                                                dismissButton = { androidx.compose.material3.TextButton(onClick = { confirmClearStack = false }) { Text("Cancel") } },
                                            )
                                        }

                                    } else Description("Switch on the floating stack to configure stack controls.")
                                    SectionHeading("Classic prompt")
                                    SettingRow(
                                        title = "POP-UP PROMPT",
                                        subtitle = "Show chooser right after each screenshot",
                                        checked = instantPrompt,
                                        onCheckedChange = {
                                            instantPrompt = it
                                            app.preferences.showInstantPrompt = it
                                        },
                                    )
                                    Spacer(modifier = Modifier.height(16.dp))

                                    Text(
                                        text = getString(R.string.action_order_title),
                                        fontFamily = BodyFont,
                                        color = colors.textPrimary,
                                        fontSize = 15.sp,
                                    )
                                    Text(
                                        text = getString(R.string.action_order_subtitle),
                                        fontFamily = BodyFont,
                                        color = colors.textMuted,
                                        fontSize = 13.sp,
                                    )
                                    Spacer(modifier = Modifier.height(10.dp))
                                    PromptLayoutPreview(copyRowOnTop = copyRowOnTop)
                                    Spacer(modifier = Modifier.height(12.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        PositionChip(
                                            label = getString(R.string.copy_row_on_top),
                                            selected = copyRowOnTop,
                                            onClick = {
                                                copyRowOnTop = true
                                                app.preferences.copyRowOnTop = true
                                            },
                                            modifier = Modifier.weight(1f),
                                        )
                                        PositionChip(
                                            label = getString(R.string.share_row_on_top),
                                            selected = !copyRowOnTop,
                                            onClick = {
                                                copyRowOnTop = false
                                                app.preferences.copyRowOnTop = false
                                            },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(16.dp))
                                    Text(
                                        text = getString(R.string.dismiss_preview_title),
                                        fontFamily = BodyFont, color = colors.textPrimary, fontSize = 15.sp,
                                    )
                                    Text(
                                        text = getString(R.string.dismiss_preview_subtitle_off),
                                        fontFamily = BodyFont, color = colors.textMuted, fontSize = 13.sp,
                                    )
                                    Spacer(modifier = Modifier.height(16.dp))
                                    Text(
                                        text = getString(R.string.prompt_position_title),
                                        fontFamily = BodyFont,
                                        color = colors.textPrimary,
                                        fontSize = 15.sp,
                                    )
                                    Text(
                                        text = getString(R.string.prompt_position_subtitle),
                                        fontFamily = BodyFont,
                                        color = colors.textMuted,
                                        fontSize = 13.sp,
                                    )
                                    Spacer(modifier = Modifier.height(10.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        PositionChip(
                                            label = getString(R.string.position_top),
                                            selected = promptPosition == PromptPosition.TOP,
                                            onClick = {
                                                promptPosition = PromptPosition.TOP
                                                app.preferences.promptPosition = PromptPosition.TOP
                                            },
                                            modifier = Modifier.weight(1f),
                                        )
                                        PositionChip(
                                            label = getString(R.string.position_center),
                                            selected = promptPosition == PromptPosition.CENTER,
                                            onClick = {
                                                promptPosition = PromptPosition.CENTER
                                                app.preferences.promptPosition = PromptPosition.CENTER
                                            },
                                            modifier = Modifier.weight(1f),
                                        )
                                        PositionChip(
                                            label = getString(R.string.position_bottom),
                                            selected = promptPosition == PromptPosition.BOTTOM,
                                            onClick = {
                                                promptPosition = PromptPosition.BOTTOM
                                                app.preferences.promptPosition = PromptPosition.BOTTOM
                                            },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(16.dp))
                                    SettingRow(
                                        title = getString(R.string.vibrate_title),
                                        subtitle = getString(R.string.vibrate_subtitle),
                                        checked = vibrateOnPrompt,
                                        onCheckedChange = {
                                            vibrateOnPrompt = it
                                            app.preferences.vibrateOnPrompt = it
                                        },
                                    )
                                    Spacer(modifier = Modifier.height(16.dp))
                                    SettingRow(
                                        title = getString(R.string.tap_outside_title),
                                        subtitle = getString(R.string.tap_outside_subtitle),
                                        checked = tapOutsideToDismiss,
                                        onCheckedChange = {
                                            tapOutsideToDismiss = it
                                            app.preferences.tapOutsideToDismiss = it
                                        },
                                    )

                                    SettingsButton(
                                        label = getString(R.string.test_prompt),
                                        primary = true,
                                        onClick = { ScreenshotPromptLauncher.showTest(this@MainActivity) },
                                    )
                                    Text(
                                        text = getString(R.string.test_prompt_subtitle),
                                        fontFamily = BodyFont,
                                        color = colors.textMuted,
                                        fontSize = 13.sp,
                                        modifier = Modifier.padding(top = 8.dp),
                                    )


                                }
                                "Diagnostics" -> DiagnosticsPanel(readiness)
                                "About" -> {
                                    SectionHeading("BoltShot")
                                    Description("Version ${versionName ?: "unknown"}")
                                    Description("Copy or share screenshots — delete or save after each capture.")
                                    SettingsButton("Star on GitHub", true) { openLink("https://github.com/lgg/BoltShot") }
                                    SettingsButton("Fork repository · lgg/BoltShot", false) { openLink("https://github.com/lgg/BoltShot") }
                                    SettingsButton("Fork maintainer · lgg", false) { openLink("https://github.com/lgg") }
                                    SettingsButton("Original project · Red-Bolt-Design/BoltShot", false) { openLink("https://github.com/Red-Bolt-Design/BoltShot") }
                                    Description("MIT license. Original project and third-party credits are retained in the repository.")
                                }
                            }
                            Spacer(Modifier.height(16.dp))
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeRevision++
        hasMediaPermission = hasMediaAccess()
        hasNotificationPermission = hasNotificationAccess()
        hasOverlayPermission = Settings.canDrawOverlays(this)
        if (awaitingOverlayGrant) {
            awaitingOverlayGrant = false
            floatingPromptEnabled = hasOverlayPermission
            app.preferences.floatingPromptEnabled = floatingPromptEnabled
            if (floatingPromptEnabled) {
                ScreenshotOverlay.resetDismissed(this@MainActivity)
                if (showStackAfterGrant) ScreenshotOverlay.ensureStack(this)
            }
            showStackAfterGrant = false
        }
        if (!hasOverlayPermission || !floatingPromptEnabled) ScreenshotOverlay.hide(this)
        hasAllFilesAccess = ScreenshotActions.hasAllFilesAccess(this)
        hasDropAccessibility = DropAccessibilityService.isEnabled(this)
        syncMonitorState()
        ScreenshotActions.completePendingShareDelete(this)
    }

    private fun loadPreferences() {
        monitorEnabled = app.preferences.isMonitorEnabled
        instantPrompt = app.preferences.showInstantPrompt
        promptPosition = app.preferences.promptPosition
        vibrateOnPrompt = app.preferences.vibrateOnPrompt
        tapOutsideToDismiss = app.preferences.tapOutsideToDismiss
        detectionDelayMs = app.preferences.detectionDelayMs.toFloat()
        selectedTheme = app.preferences.themeId
        copyRowOnTop = app.preferences.copyRowOnTop
        floatingPromptEnabled = app.preferences.floatingPromptEnabled
        floatingStackEnabled = app.preferences.floatingStackEnabled
        alwaysShowStack = app.preferences.alwaysShowStack
        expandStackOnCapture = app.preferences.expandStackOnCapture
        showUsageHints = app.preferences.showUsageHints
        showStackCounter = app.preferences.showStackCounter
        allowStackDelete = app.preferences.allowStackDelete
        allowStackSwipeDismiss = app.preferences.allowStackSwipeDismiss
        stackAutoDelete = app.preferences.stackAutoDelete
        stackItemLimit = app.preferences.stackItemLimit.toFloat()
        useCustomTrackingDrag = app.preferences.useCustomTrackingDrag
        targetDetectionMode = app.preferences.targetDetectionMode
        dropMethods = dropSettings.methods()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("awaitingOverlayGrant", awaitingOverlayGrant)
        outState.putBoolean("showStackAfterGrant", showStackAfterGrant)
        super.onSaveInstanceState(outState)
    }

    private fun setFloatingPrompt(enabled: Boolean) {
        hasOverlayPermission = Settings.canDrawOverlays(this)
        if (enabled && !hasOverlayPermission) {
            floatingPromptEnabled = false
            app.preferences.floatingPromptEnabled = false
            ScreenshotOverlay.hide(this)
            awaitingOverlayGrant = true
            runCatching { openOverlaySettings() }.onFailure { awaitingOverlayGrant = false; showStackAfterGrant = false }
            return
        }
        floatingPromptEnabled = enabled
        app.preferences.floatingPromptEnabled = enabled
        if (enabled) ScreenshotOverlay.resetDismissed(this@MainActivity) else ScreenshotOverlay.hide(this)
        syncMonitorState()
    }

    private fun setAlwaysShow(enabled: Boolean) {
        alwaysShowStack = enabled
        app.preferences.alwaysShowStack = enabled
        ScreenshotOverlay.resetDismissed(this@MainActivity)
        if (enabled) syncMonitorState() else ScreenshotOverlay.hide(this)
    }

    private fun openOverlaySettings() {
        startActivity(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName"),
            ),
        )
    }

    private fun openLink(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { android.widget.Toast.makeText(this, "No browser available", android.widget.Toast.LENGTH_SHORT).show() }
    }

    private fun methodReadiness(method: DropMethodSetting, readiness: String): String {
        if (!method.enabled) return "Disabled — skipped"
        val first = dropMethods.firstOrNull { it.enabled }?.id
        if (method.id == DropMethodIds.NATIVE) return when {
            useCustomTrackingDrag -> "Skipped: turn off Custom Tracked Insert to use native drag"
            first != method.id -> "Unavailable: native requires first enabled priority, during live drag"
            else -> "Ready during live drag only; INSERT skips it"
        }
        if (method.id in DropMethodIds.TARGET_METHODS && method.id != DropMethodIds.IME_COMMIT && !DropAccessibilityService.isConnected()) return readiness
        if (method.id == DropMethodIds.INPUT_CONNECTION && android.os.Build.VERSION.SDK_INT < 33)
            return "Requires Android 13 or later"
        if (method.id == DropMethodIds.IME_COMMIT) {
            val selected = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            val component = android.content.ComponentName.unflattenFromString(selected.orEmpty())
            if (component != android.content.ComponentName(this, com.redbolt.screenshot.ime.BoltShotImageKeyboard::class.java))
                return "Select BoltShot Image Keyboard in Android first"
            if (!DropAccessibilityService.isConnected()) return "Selected keyboard: explicit INSERT available without Accessibility; drag needs a verified target"
        }
        if (method.id == DropMethodIds.IME && !Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD).orEmpty().startsWith("com.google.android.inputmethod.latin/"))
            return "Requires selected Gboard with an accessible image suggestion"
        return if (method.id in DropMethodIds.TARGET_METHODS) "Available when the target supports it" else "Available on deliberate request"
    }

    private fun moveDropMethod(from: Int, to: Int) {
        if (to !in dropMethods.indices || from !in dropMethods.indices) return
        val moved = dropMethods.toMutableList().apply { add(to, removeAt(from)) }
        dropSettings.setOrder(moved.map(DropMethodSetting::id))
        dropMethods = dropSettings.methods()
        ScreenshotOverlay.refreshStack()
    }

    private fun syncMonitorState() {
        if (monitorEnabled && hasMediaPermission) {
            ScreenshotMonitorService.start(this)
        } else {
            ScreenshotMonitorService.stop(this)
        }
    }

    private fun hasMediaAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasNotificationAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun requestNeededPermissions() {
        val permissions = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.READ_MEDIA_IMAGES)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                }
                add(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        permissionLauncher.launch(permissions.toTypedArray())
    }
}

@androidx.compose.runtime.Composable
private fun PromptLayoutPreview(copyRowOnTop: Boolean) {
    val colors = BoltTheme.colors
    val topRow = if (copyRowOnTop) PromptAction.COPY_ROW else PromptAction.SHARE_ROW
    val bottomRow = if (copyRowOnTop) PromptAction.SHARE_ROW else PromptAction.COPY_ROW
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, colors.border, RoundedCornerShape(12.dp))
            .background(colors.surface)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PreviewActionRow(actions = topRow)
        PreviewActionRow(actions = bottomRow)
    }
}

@androidx.compose.runtime.Composable
private fun PreviewActionRow(actions: List<PromptAction>) {
    val colors = BoltTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        actions.forEach { action ->
            androidx.compose.foundation.layout.Box(
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.background)
                    .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = androidx.compose.ui.res.stringResource(action.labelRes),
                    fontFamily = BodyFont,
                    color = colors.textPrimary,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    maxLines = 2,
                )
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun SettingRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = BoltTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, color = colors.textPrimary, fontSize = 15.sp, lineHeight = 19.sp)
            Text(text = subtitle, color = colors.textMuted, fontSize = 13.sp, lineHeight = 17.sp)
        }
        BoltSwitch(title, checked, onCheckedChange)
    }
}

@Composable
private fun ChoiceRow(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
    val colors = BoltTheme.colors
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick,
            colors = RadioButtonDefaults.colors(selectedColor = colors.accent, unselectedColor = colors.textMuted))
        Column(Modifier.weight(1f)) {
            Text(title, fontFamily = BodyFont, color = colors.textPrimary, fontSize = 15.sp)
            Text(subtitle, fontFamily = BodyFont, color = colors.textMuted, fontSize = 13.sp)
        }
    }
}

@androidx.compose.runtime.Composable
private fun SettingsButton(
    label: String,
    primary: Boolean,
    onClick: () -> Unit,
) {
    val colors = BoltTheme.colors
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (primary) colors.accent else colors.surface,
            contentColor = if (primary) colors.background else colors.textPrimary,
        ),
    ) {
        Text(label, fontFamily = BodyFont, fontSize = 14.sp)
    }
}

@androidx.compose.runtime.Composable
private fun PositionChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BoltTheme.colors
    val shape = RoundedCornerShape(10.dp)
    androidx.compose.foundation.layout.Box(
        modifier = modifier
            .clip(shape)
            .background(if (selected) colors.accent else colors.surface)
            .border(1.dp, colors.border, shape)
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp).padding(vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontFamily = BodyFont,
            color = if (selected) colors.background else colors.textMuted,
            fontSize = 14.sp,
        )
    }
}

@androidx.compose.runtime.Composable
private fun ThemeOptionCard(
    themeId: BoltThemeId,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val theme = BoltThemePresets.fromId(themeId)
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(if (selected) theme.surface else theme.background)
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) theme.accent else theme.border,
                shape = shape,
            )
            .clickable(onClick = onClick)
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.foundation.layout.Box(
                modifier = Modifier
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(theme.accent),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = themeId.displayName,
                fontFamily = BodyFont,
                color = if (selected) theme.textPrimary else theme.textMuted,
                fontSize = 13.sp,
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            androidx.compose.foundation.layout.Box(
                modifier = Modifier
                    .weight(1f)
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(theme.accent),
            )
            androidx.compose.foundation.layout.Box(
                modifier = Modifier
                    .weight(1f)
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(theme.surface),
            )
        }
    }
}
