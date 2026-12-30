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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.redbolt.screenshot.accessibility.SystemPreviewDismissAccessibilityService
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
import com.redbolt.screenshot.drop.FileDropDiagnostics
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
    private var dismissSystemPreview by mutableStateOf(false)
    private var floatingStackEnabled by mutableStateOf(true)
    private var floatingPromptEnabled by mutableStateOf(true)
    private var awaitingOverlayGrant = false
    private var showStackAfterGrant = false
    private var alwaysShowStack by mutableStateOf(false)
    private var expandStackOnCapture by mutableStateOf(true)
    private var showStackCounter by mutableStateOf(true)
    private var allowStackDelete by mutableStateOf(true)
    private var allowStackSwipeDismiss by mutableStateOf(true)
    private var stackAutoDelete by mutableStateOf(false)
    private var confirmClearStack by mutableStateOf(false)
    private var stackItemLimit by mutableFloatStateOf(10f)
    private var useCustomTrackingDrag by mutableStateOf(false)
    private var targetDetectionMode by mutableStateOf("auto")
    private var dropMethods by mutableStateOf<List<DropMethodSetting>>(emptyList())
    private var recentDropDiagnostics by mutableStateOf<List<String>>(emptyList())
    private var systemPreviewDismissDelayMs by mutableFloatStateOf(
        ScreenshotPreferences.DEFAULT_SYSTEM_PREVIEW_DISMISS_DELAY_MS.toFloat(),
    )
    private var hasMediaPermission by mutableStateOf(false)
    private var hasNotificationPermission by mutableStateOf(true)
    private var hasOverlayPermission by mutableStateOf(false)
    private var hasAllFilesAccess by mutableStateOf(false)
    private var hasAccessibilityDismiss by mutableStateOf(false)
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
        hasAccessibilityDismiss = SystemPreviewDismissAccessibilityService.isEnabled(this)
        hasDropAccessibility = DropAccessibilityService.isEnabled(this)
        recentDropDiagnostics = FileDropDiagnostics(this).recentDescriptions()
        enableEdgeToEdge()

        if (!hasMediaPermission || !hasNotificationPermission) {
            requestNeededPermissions()
        } else if (monitorEnabled) {
            ScreenshotMonitorService.start(this)
        }

        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrDefault("1.0.0")

        setContent {
            BoltScreenshotTheme(themeId = selectedTheme) {
                val colors = BoltTheme.colors
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.background)
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .verticalScroll(rememberScrollState())
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Top,
                ) {
                    Text(
                        text = "BOLT",
                        fontFamily = DotoFont,
                        color = colors.accent,
                        fontSize = 18.sp,
                    )
                    Text(
                        text = "SHOT",
                        fontFamily = DotoFont,
                        color = colors.textPrimary,
                        fontSize = 18.sp,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Copy or share — delete or save after each screenshot.",
                        fontFamily = BodyFont,
                        color = colors.textMuted,
                        fontSize = 10.sp,
                    )
                    Spacer(modifier = Modifier.height(32.dp))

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
                    if (floatingPromptEnabled && hasOverlayPermission && floatingStackEnabled) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Text("DISPLAY MODE", fontFamily = BodyFont, color = colors.textMuted, fontSize = 10.sp)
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
                    Spacer(modifier = Modifier.height(16.dp))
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

                    Spacer(modifier = Modifier.height(32.dp))
                    Text(
                        text = getString(R.string.section_theme),
                        fontFamily = DotoFont,
                        color = colors.accent,
                        fontSize = 11.sp,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = getString(R.string.theme_subtitle),
                        fontFamily = BodyFont,
                        color = colors.textMuted,
                        fontSize = 9.sp,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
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

                    Spacer(modifier = Modifier.height(24.dp))
                    Text(
                        text = getString(R.string.section_customization),
                        fontFamily = DotoFont,
                        color = colors.accent,
                        fontSize = 11.sp,
                    )
                    Spacer(modifier = Modifier.height(16.dp))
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
                    if (floatingStackEnabled) {
                        Spacer(modifier = Modifier.height(12.dp))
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
                        SettingRow(
                            title = getString(R.string.smart_drop_accessibility_title),
                            subtitle = if (hasDropAccessibility && DropAccessibilityService.isConnected()) getString(R.string.smart_drop_accessibility_on)
                            else if (hasDropAccessibility) "Enabled in Android, waiting for service connection"
                            else getString(R.string.smart_drop_accessibility_off),
                            checked = hasDropAccessibility,
                            onCheckedChange = { DropAccessibilityService.openSettings(this@MainActivity) },
                        )
                        Text(
                            text = getString(R.string.stack_limit_title, stackItemLimit.roundToInt()),
                            fontFamily = BodyFont,
                            color = colors.textPrimary,
                            fontSize = 10.sp,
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
                        if (!hasDropAccessibility) {
                            SettingsButton(
                                label = getString(R.string.smart_drop_enable),
                                primary = false,
                                onClick = { DropAccessibilityService.openSettings(this@MainActivity) },
                            )
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        SettingRow(
                            title = getString(R.string.stack_counter_title),
                            subtitle = getString(R.string.stack_counter_subtitle),
                            checked = showStackCounter,
                            onCheckedChange = { showStackCounter = it; app.preferences.showStackCounter = it; ScreenshotOverlay.refreshStack() },
                        )
                        Spacer(modifier = Modifier.height(12.dp))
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
                        Text("TARGET DETECTION", fontFamily = DotoFont, color = colors.accent, fontSize = 10.sp)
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
                        Text(
                            text = getString(R.string.drop_methods_title),
                            fontFamily = DotoFont,
                            color = colors.accent,
                            fontSize = 10.sp,
                            modifier = Modifier.padding(top = 18.dp, bottom = 8.dp),
                        )
                        Text(
                            text = getString(R.string.drop_methods_subtitle),
                            fontFamily = BodyFont,
                            color = colors.textMuted,
                            fontSize = 9.sp,
                        )
                        dropMethods.forEachIndexed { index, method ->
                            DropMethodSettingRow(
                                title = getString(when (method.id) {
                                    DropMethodIds.NATIVE -> R.string.drop_native_title
                                    DropMethodIds.SMART -> R.string.drop_smart_title
                                    DropMethodIds.IME -> R.string.drop_ime_title
                                    DropMethodIds.GESTURE -> R.string.drop_gesture_title
                                    DropMethodIds.IME_COMMIT -> R.string.drop_ime_commit_title
                                    DropMethodIds.SHARE -> R.string.drop_share_title
                                    else -> R.string.drop_clipboard_title
                                }),
                                subtitle = getString(when (method.id) {
                                    DropMethodIds.NATIVE -> R.string.drop_native_subtitle
                                    DropMethodIds.SMART -> if (hasDropAccessibility) R.string.drop_smart_subtitle_on else R.string.drop_smart_subtitle_off
                                    DropMethodIds.IME -> R.string.drop_ime_subtitle
                                    DropMethodIds.GESTURE -> R.string.drop_gesture_subtitle
                                    DropMethodIds.IME_COMMIT -> R.string.drop_ime_commit_subtitle
                                    DropMethodIds.SHARE -> R.string.drop_share_subtitle
                                    else -> R.string.drop_clipboard_subtitle
                                }),
                                checked = method.enabled,
                                available = true,
                                canMoveUp = index > 0,
                                canMoveDown = index < dropMethods.lastIndex,
                                onToggle = { enabled ->
                                    dropSettings.setEnabled(method.id, enabled)
                                    dropMethods = dropSettings.methods()
                                    ScreenshotOverlay.refreshStack()
                                },
                                onMoveUp = { moveDropMethod(index, index - 1) },
                                onMoveDown = { moveDropMethod(index, index + 1) },
                            )
                        }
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
                        Spacer(modifier = Modifier.height(12.dp))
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
                        Spacer(modifier = Modifier.height(10.dp))
                        SettingsButton(
                            label = getString(R.string.drop_reset_button),
                            primary = false,
                            onClick = {
                                dropSettings.reset()
                                dropMethods = dropSettings.methods()
                                ScreenshotOverlay.refreshStack()
                            },
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        SettingsButton(
                            label = getString(R.string.drop_diagnostics_clear_button),
                            primary = false,
                            onClick = {
                                FileDropDiagnostics(this@MainActivity).clear()
                                recentDropDiagnostics = emptyList()
                            },
                        )
                        Text(
                            text = if (recentDropDiagnostics.isEmpty()) getString(R.string.drop_diagnostics_empty) else recentDropDiagnostics.joinToString("\n"),
                            fontFamily = BodyFont,
                            color = colors.textMuted,
                            fontSize = 9.sp,
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        )
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = getString(R.string.action_order_title),
                        fontFamily = BodyFont,
                        color = colors.textPrimary,
                        fontSize = 11.sp,
                    )
                    Text(
                        text = getString(R.string.action_order_subtitle),
                        fontFamily = BodyFont,
                        color = colors.textMuted,
                        fontSize = 9.sp,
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
                        fontFamily = BodyFont, color = colors.textPrimary, fontSize = 11.sp,
                    )
                    Text(
                        text = getString(R.string.dismiss_preview_subtitle_off),
                        fontFamily = BodyFont, color = colors.textMuted, fontSize = 9.sp,
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = getString(R.string.prompt_position_title),
                        fontFamily = BodyFont,
                        color = colors.textPrimary,
                        fontSize = 11.sp,
                    )
                    Text(
                        text = getString(R.string.prompt_position_subtitle),
                        fontFamily = BodyFont,
                        color = colors.textMuted,
                        fontSize = 9.sp,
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
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = getString(R.string.detection_delay_title),
                        fontFamily = BodyFont,
                        color = colors.textPrimary,
                        fontSize = 11.sp,
                    )
                    Text(
                        text = getString(R.string.detection_delay_subtitle),
                        fontFamily = BodyFont,
                        color = colors.textMuted,
                        fontSize = 9.sp,
                    )
                    Text(
                        text = getString(
                            R.string.detection_delay_value,
                            detectionDelayMs.roundToInt(),
                        ),
                        fontFamily = BodyFont,
                        color = colors.accent,
                        fontSize = 10.sp,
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
                    Spacer(modifier = Modifier.height(8.dp))
                    SettingsButton(
                        label = getString(R.string.test_prompt),
                        primary = true,
                        onClick = { ScreenshotPromptLauncher.showTest(this@MainActivity) },
                    )
                    Text(
                        text = getString(R.string.test_prompt_subtitle),
                        fontFamily = BodyFont,
                        color = colors.textMuted,
                        fontSize = 9.sp,
                        modifier = Modifier.padding(top = 8.dp),
                    )

                    Spacer(modifier = Modifier.height(24.dp))
                    Text(
                        text = getString(R.string.system_preview_note),
                        fontFamily = BodyFont,
                        color = colors.textMuted,
                        fontSize = 9.sp,
                    )
                    if (!hasNotificationPermission && !instantPrompt) {
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "Enable notifications so the prompt can appear.",
                            fontFamily = BodyFont,
                            color = colors.accent,
                            fontSize = 9.sp,
                        )
                    }
                    Spacer(modifier = Modifier.height(24.dp))
                    Text(
                        text = getString(R.string.version_label, versionName),
                        fontFamily = BodyFont,
                        color = colors.textMuted,
                        fontSize = 9.sp,
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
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
        hasAccessibilityDismiss = SystemPreviewDismissAccessibilityService.isEnabled(this)
        hasDropAccessibility = DropAccessibilityService.isEnabled(this)
        recentDropDiagnostics = FileDropDiagnostics(this).recentDescriptions()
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
        dismissSystemPreview = app.preferences.dismissSystemPreview
        floatingPromptEnabled = app.preferences.floatingPromptEnabled
        floatingStackEnabled = app.preferences.floatingStackEnabled
        alwaysShowStack = app.preferences.alwaysShowStack
        expandStackOnCapture = app.preferences.expandStackOnCapture
        showStackCounter = app.preferences.showStackCounter
        allowStackDelete = app.preferences.allowStackDelete
        allowStackSwipeDismiss = app.preferences.allowStackSwipeDismiss
        stackAutoDelete = app.preferences.stackAutoDelete
        stackItemLimit = app.preferences.stackItemLimit.toFloat()
        useCustomTrackingDrag = app.preferences.useCustomTrackingDrag
        targetDetectionMode = app.preferences.targetDetectionMode
        dropMethods = dropSettings.methods()
        recentDropDiagnostics = FileDropDiagnostics(this).recentDescriptions()
        systemPreviewDismissDelayMs = app.preferences.systemPreviewDismissDelayMs.toFloat()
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

    private fun moveDropMethod(from: Int, to: Int) {
        if (to !in dropMethods.indices || from !in dropMethods.indices) return
        val moved = dropMethods.toMutableList().apply { add(to, removeAt(from)) }
        dropSettings.setOrder(moved.map(DropMethodSetting::id))
        dropMethods = dropSettings.methods()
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
                    fontFamily = DotoFont,
                    color = colors.textMuted,
                    fontSize = 7.sp,
                    lineHeight = 8.sp,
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
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, fontFamily = BodyFont, color = colors.textPrimary, fontSize = 11.sp)
            Text(text = subtitle, fontFamily = BodyFont, color = colors.textMuted, fontSize = 9.sp)
        }
        Switch(
            modifier = Modifier.semantics { contentDescription = title },
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = colors.textPrimary,
                checkedTrackColor = colors.accent,
            ),
        )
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
            Text(title, fontFamily = BodyFont, color = colors.textPrimary, fontSize = 11.sp)
            Text(subtitle, fontFamily = BodyFont, color = colors.textMuted, fontSize = 9.sp)
        }
    }
}

@Composable
private fun DropMethodSettingRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onToggle: (Boolean) -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    available: Boolean = true,
) {
    val colors = BoltTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, fontFamily = BodyFont, color = colors.textPrimary, fontSize = 10.sp)
            Text(subtitle, fontFamily = BodyFont, color = colors.textMuted, fontSize = 8.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("↑", color = if (canMoveUp) colors.accent else colors.textMuted.copy(alpha = 0.35f),
                    modifier = Modifier.clickable(enabled = canMoveUp, onClick = onMoveUp).padding(4.dp))
                Text("↓", color = if (canMoveDown) colors.accent else colors.textMuted.copy(alpha = 0.35f),
                    modifier = Modifier.clickable(enabled = canMoveDown, onClick = onMoveDown).padding(4.dp))
            }
        }
        Switch(checked = checked, onCheckedChange = onToggle, enabled = available)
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
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (primary) colors.accent else colors.surface,
            contentColor = if (primary) colors.background else colors.textPrimary,
        ),
    ) {
        Text(label, fontFamily = BodyFont, fontSize = 10.sp)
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
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontFamily = BodyFont,
            color = if (selected) colors.background else colors.textMuted,
            fontSize = 10.sp,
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
                fontSize = 9.sp,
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
