package com.redbolt.screenshot.handler

import android.content.Context

class ScreenshotPreferences(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var isMonitorEnabled: Boolean
        get() = prefs.getBoolean(KEY_MONITOR_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_MONITOR_ENABLED, value).apply()

    var showInstantPrompt: Boolean
        get() = prefs.getBoolean(KEY_INSTANT_PROMPT, true)
        set(value) = prefs.edit().putBoolean(KEY_INSTANT_PROMPT, value).apply()

    var promptPosition: PromptPosition
        get() = PromptPosition.fromStorage(prefs.getString(KEY_PROMPT_POSITION, null))
        set(value) = prefs.edit().putString(KEY_PROMPT_POSITION, value.storageValue).apply()

    var vibrateOnPrompt: Boolean
        get() = prefs.getBoolean(KEY_VIBRATE_ON_PROMPT, true)
        set(value) = prefs.edit().putBoolean(KEY_VIBRATE_ON_PROMPT, value).apply()

    var tapOutsideToDismiss: Boolean
        get() = prefs.getBoolean(KEY_TAP_OUTSIDE_DISMISS, true)
        set(value) = prefs.edit().putBoolean(KEY_TAP_OUTSIDE_DISMISS, value).apply()

    var detectionDelayMs: Long
        get() = prefs.getLong(KEY_DETECTION_DELAY_MS, DEFAULT_DETECTION_DELAY_MS)
        set(value) = prefs.edit().putLong(KEY_DETECTION_DELAY_MS, value.coerceIn(0L, 1000L)).apply()

    var themeId: BoltThemeId
        get() = BoltThemeId.fromStorage(prefs.getString(KEY_THEME_ID, null))
        set(value) = prefs.edit().putString(KEY_THEME_ID, value.storageValue).apply()

    var copyRowOnTop: Boolean
        get() = prefs.getBoolean(KEY_COPY_ROW_ON_TOP, true)
        set(value) = prefs.edit().putBoolean(KEY_COPY_ROW_ON_TOP, value).apply()

    var dismissSystemPreview: Boolean
        get() = prefs.getBoolean(KEY_DISMISS_SYSTEM_PREVIEW, false)
        set(value) = prefs.edit().putBoolean(KEY_DISMISS_SYSTEM_PREVIEW, value).apply()

    // Independent of the system overlay grant; existing users retain the old enabled behavior.
    var floatingPromptEnabled: Boolean
        get() = prefs.getBoolean("floating_prompt_enabled", true)
        set(value) = prefs.edit().putBoolean("floating_prompt_enabled", value).apply()

    var stackDismissed: Boolean
        get() = prefs.getBoolean("stack_dismissed", false)
        set(value) = prefs.edit().putBoolean("stack_dismissed", value).apply()

    fun isStackCaptured(uriKey: String): Boolean =
        prefs.getString("stack_captured_uris", "").orEmpty().split('\n').contains(uriKey)

    fun markStackCaptured(uriKey: String) = synchronized(savedLock) {
        val recent = prefs.getString("stack_captured_uris", "").orEmpty().split('\n')
            .filter { it.isNotBlank() && it != uriKey }
        prefs.edit().putString("stack_captured_uris", (recent + uriKey).takeLast(512).joinToString("\n")).apply()
        markSaved(uriKey)
    }

    var expandStackOnCapture: Boolean
        get() = prefs.getBoolean("stack_expand_on_capture", true)
        set(value) = prefs.edit().putBoolean("stack_expand_on_capture", value).apply()

    var floatingStackEnabled: Boolean
        get() = prefs.getBoolean(KEY_STACK_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_STACK_ENABLED, value).apply()

    var alwaysShowStack: Boolean
        get() = prefs.getBoolean(KEY_STACK_ALWAYS_VISIBLE, false)
        set(value) = prefs.edit().putBoolean(KEY_STACK_ALWAYS_VISIBLE, value).apply()

    var showUsageHints: Boolean
        get() = prefs.getBoolean("show_usage_hints", true)
        set(value) = prefs.edit().putBoolean("show_usage_hints", value).apply()

    var showStackCounter: Boolean
        get() = prefs.getBoolean(KEY_STACK_COUNTER, true)
        set(value) = prefs.edit().putBoolean(KEY_STACK_COUNTER, value).apply()

    var allowStackDelete: Boolean
        get() = prefs.getBoolean(KEY_STACK_DELETE, true)
        set(value) = prefs.edit().putBoolean(KEY_STACK_DELETE, value).apply()

    var allowStackSwipeDismiss: Boolean
        get() = prefs.getBoolean(KEY_STACK_SWIPE, true)
        set(value) = prefs.edit().putBoolean(KEY_STACK_SWIPE, value).apply()

    var stackAutoDelete: Boolean
        get() = prefs.getBoolean(KEY_STACK_AUTO_DELETE, false)
        set(value) = prefs.edit().putBoolean(KEY_STACK_AUTO_DELETE, value).apply()

    var stackPositionX: Int
        get() = prefs.getInt(KEY_STACK_POSITION_X, -1)
        set(value) = prefs.edit().putInt(KEY_STACK_POSITION_X, value.coerceAtLeast(0)).apply()

    var stackPositionY: Int
        get() = prefs.getInt(KEY_STACK_POSITION_Y, -1)
        set(value) = prefs.edit().putInt(KEY_STACK_POSITION_Y, value.coerceAtLeast(0)).apply()

    var stackItemLimit: Int
        get() = prefs.getInt(KEY_STACK_LIMIT, 10).coerceIn(1, 100)
        set(value) = prefs.edit().putInt(KEY_STACK_LIMIT, value.coerceIn(1, 100)).apply()

    var targetDetectionMode: String
        get() = prefs.getString("target_detection_mode", "auto")?.takeIf { it in setOf("auto", "focus", "hit") } ?: "auto"
        set(value) = prefs.edit().putString("target_detection_mode", value.takeIf { it in setOf("auto", "focus", "hit") } ?: "auto").apply()

    var useCustomTrackingDrag: Boolean
        get() = prefs.getBoolean(KEY_CUSTOM_TRACKING_DRAG, false)
        set(value) = prefs.edit().putBoolean(KEY_CUSTOM_TRACKING_DRAG, value).apply()

    var systemPreviewDismissDelayMs: Long
        get() = prefs.getLong(KEY_SYSTEM_PREVIEW_DISMISS_DELAY_MS, DEFAULT_SYSTEM_PREVIEW_DISMISS_DELAY_MS)
        set(value) = prefs.edit()
            .putLong(KEY_SYSTEM_PREVIEW_DISMISS_DELAY_MS, value.coerceIn(500L, 3_000L))
            .apply()

    fun markSaved(uriKey: String) = synchronized(savedLock) {
        val saved = prefs.getStringSet(KEY_SAVED_URIS, emptySet()).orEmpty().toMutableSet()
        saved.add(uriKey)
        if (saved.size > 200) {
            saved.remove(saved.first())
        }
        prefs.edit().putStringSet(KEY_SAVED_URIS, saved).apply()
    }

    var pendingShareDeleteUri: String?
        get() = prefs.getString(KEY_PENDING_SHARE_DELETE_URI, null)
        set(value) = prefs.edit().apply {
            if (value == null) remove(KEY_PENDING_SHARE_DELETE_URI) else putString(KEY_PENDING_SHARE_DELETE_URI, value)
        }.apply()

    fun isSaved(uriKey: String): Boolean {
        return prefs.getStringSet(KEY_SAVED_URIS, emptySet()).orEmpty().contains(uriKey)
    }

    companion object {
        private val savedLock = Any()
        private const val PREFS_NAME = "bolt_screenshot_prefs"
        private const val KEY_MONITOR_ENABLED = "monitor_enabled"
        private const val KEY_INSTANT_PROMPT = "instant_prompt"
        private const val KEY_PROMPT_POSITION = "prompt_position"
        private const val KEY_VIBRATE_ON_PROMPT = "vibrate_on_prompt"
        private const val KEY_TAP_OUTSIDE_DISMISS = "tap_outside_dismiss"
        private const val KEY_DETECTION_DELAY_MS = "detection_delay_ms"
        private const val KEY_THEME_ID = "theme_id"
        private const val KEY_COPY_ROW_ON_TOP = "copy_row_on_top"
        private const val KEY_DISMISS_SYSTEM_PREVIEW = "dismiss_system_preview"
        private const val KEY_STACK_ENABLED = "floating_stack_enabled"
        private const val KEY_STACK_ALWAYS_VISIBLE = "stack_always_visible"
        private const val KEY_STACK_COUNTER = "stack_counter_enabled"
        private const val KEY_STACK_DELETE = "stack_delete_enabled"
        private const val KEY_STACK_SWIPE = "stack_swipe_enabled"
        private const val KEY_STACK_AUTO_DELETE = "stack_auto_delete"
        private const val KEY_STACK_POSITION_X = "stack_position_x"
        private const val KEY_STACK_POSITION_Y = "stack_position_y"
        private const val KEY_STACK_LIMIT = "stack_item_limit"
        private const val KEY_CUSTOM_TRACKING_DRAG = "custom_tracking_drag"
        private const val KEY_SYSTEM_PREVIEW_DISMISS_DELAY_MS = "system_preview_dismiss_delay_ms"
        private const val KEY_SAVED_URIS = "saved_uris"
        private const val KEY_PENDING_SHARE_DELETE_URI = "pending_share_delete_uri"
        const val DEFAULT_DETECTION_DELAY_MS = 300L
        const val DEFAULT_SYSTEM_PREVIEW_DISMISS_DELAY_MS = 2_000L
    }
}
