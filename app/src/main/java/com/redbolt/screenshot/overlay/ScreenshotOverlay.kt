package com.redbolt.screenshot.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import android.view.Gravity
import android.graphics.Point
import android.view.WindowManager
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.redbolt.screenshot.handler.ScreenshotActions
import com.redbolt.screenshot.drop.ScreenshotRepository
import com.redbolt.screenshot.handler.ScreenshotPreferences
import com.redbolt.screenshot.handler.ScreenshotPromptLauncher
import com.redbolt.screenshot.ui.prompt.ScreenshotPromptContent
import com.redbolt.screenshot.ui.theme.BoltScreenshotTheme

object ScreenshotOverlay {
    private var composeView: ComposeView? = null
    private var lifecycleOwner: OverlayLifecycleOwner? = null
    private var stackRefresh: (() -> Unit)? = null
    private var stackParams: WindowManager.LayoutParams? = null
    private var stackRepository: ScreenshotRepository? = null
    private var dismissedByUser = false

    fun resetDismissed() { dismissedByUser = false }
    private fun dismissStack(context: Context) {
        dismissedByUser = true
        hide(context)
    }
    private val captureExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

    fun isShowing(): Boolean = composeView != null
    fun isStackShowing(): Boolean = composeView?.isAttachedToWindow == true && stackRefresh != null

    /** Keep the collapsed stack available before any screenshot is published. */
    fun ensureStack(context: Context, explicit: Boolean = true): Boolean {
        val prefs = ScreenshotPreferences(context)
        if (!prefs.floatingPromptEnabled || !prefs.floatingStackEnabled ||
            !android.provider.Settings.canDrawOverlays(context)) return false
        if (explicit) resetDismissed()
        if (dismissedByUser) return false
        return showStack(context.applicationContext, null)
    }

    fun refreshStack() { stackRefresh?.invoke() }

    /** Called on the main thread before an accessibility gesture. */
    fun coversPoint(x: Float, y: Float): Boolean {
        val view = composeView ?: return false
        if (!view.isAttachedToWindow) return false
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return x >= location[0] && x < location[0] + view.width &&
            y >= location[1] && y < location[1] + view.height
    }

    fun captureStackOnly(context: Context, uri: Uri, maxItems: Int) {
        val repository = ScreenshotRepository(context.applicationContext)
        captureExecutor.execute {
            val preferences = ScreenshotPreferences(context)
            if (preferences.isSaved(uri.toString())) return@execute
            runCatching { repository.add(uri, maxItems) }.onSuccess { preferences.markSaved(uri.toString()) }
                .onFailure { Handler(Looper.getMainLooper()).post { Toast.makeText(context, com.redbolt.screenshot.R.string.stack_capture_error, Toast.LENGTH_SHORT).show() } }
        }
    }

    fun show(context: Context, uri: Uri): Boolean {
        val preferences = ScreenshotPreferences(context)
        if (!preferences.floatingPromptEnabled || !android.provider.Settings.canDrawOverlays(context)) return false
        return if (preferences.floatingStackEnabled && uri != ScreenshotPromptLauncher.testUri) {
            if (preferences.isSaved(uri.toString()) && !isStackShowing()) return true
            resetDismissed()
            showStack(context, uri)
        } else showClassic(context, uri)
    }

    private fun showStack(context: Context, uri: Uri?): Boolean {
        val appContext = context.applicationContext
        val preferences = ScreenshotPreferences(appContext)
        if (isStackShowing()) {
            val repository = stackRepository ?: ScreenshotRepository(appContext).also { stackRepository = it }
            if (uri != null) enqueueCapture(appContext, repository, uri, preferences)
            return true
        }
        val repository = ScreenshotRepository(appContext)
        val items = runCatching { repository.all() }.getOrElse { emptyList() }
        hide(appContext)
        stackRepository = repository
        val windowManager = appContext.getSystemService(WindowManager::class.java) ?: return false
        return runCatching {
            val owner = OverlayLifecycleOwner()
            lifecycleOwner = owner
            owner.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            owner.handleLifecycleEvent(Lifecycle.Event.ON_START)
            owner.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

            val state = mutableStateOf(items)
            val refreshVersion = mutableIntStateOf(0)
            val view = ComposeView(appContext).apply {
                setViewTreeLifecycleOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                setContent {
                    BoltScreenshotTheme(themeId = preferences.themeId) {
                        ScreenshotStackContent(
                            context = appContext,
                            repository = repository,
                            preferences = preferences,
                            items = state.value,
                            refreshVersion = refreshVersion.intValue,
                            initiallyExpanded = uri != null && !preferences.alwaysShowStack && preferences.expandStackOnCapture,
                            onItemsChanged = { runCatching { repository.all() }.onSuccess { state.value = it } },
                            onDismiss = { dismissStack(appContext) },
                        )
                    }
                }
            }
            stackRefresh = { runCatching { repository.all() }.onSuccess { state.value = it }; refreshVersion.intValue++ }
            composeView = view
            val density = appContext.resources.displayMetrics.density
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = preferences.stackPositionX.takeIf { it >= 0 } ?: (8 * density).toInt()
                y = preferences.stackPositionY.takeIf { it >= 0 } ?: (32 * density).toInt()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            stackParams = params
            windowManager.addView(view, params)
            view.post {
                if (composeView === view) {
                    moveStackBy(appContext, 0f, 0f)
                    saveStackPosition(appContext)
                }
            }
            if (uri != null) enqueueCapture(appContext, repository, uri, preferences)
            true
        }.getOrElse {
            hide(appContext)
            false
        }
    }

    private fun showClassic(context: Context, uri: Uri): Boolean {
        hide(context)
        val windowManager = context.getSystemService(WindowManager::class.java) ?: return false

        return runCatching {
            val owner = OverlayLifecycleOwner()
            lifecycleOwner = owner
            owner.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            owner.handleLifecycleEvent(Lifecycle.Event.ON_START)
            owner.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

            val view = ComposeView(context).apply {
                setViewTreeLifecycleOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                setContent {
                    val prefs = ScreenshotPreferences(context)
                    BoltScreenshotTheme(themeId = prefs.themeId) {
                        ScreenshotPromptContent(
                            uri = uri,
                            copyRowOnTop = prefs.copyRowOnTop,
                            overlayMode = true,
                            position = prefs.promptPosition,
                            tapOutsideToDismiss = prefs.tapOutsideToDismiss,
                            onCopyDelete = {
                                if (uri != ScreenshotPromptLauncher.testUri) {
                                    ScreenshotActions.copyAndDelete(context, uri)
                                }
                                hide(context)
                            },
                            onCopySave = {
                                if (uri != ScreenshotPromptLauncher.testUri) {
                                    ScreenshotActions.copyAndSave(context, uri)
                                }
                                hide(context)
                            },
                            onShareAndDelete = {
                                if (uri != ScreenshotPromptLauncher.testUri) {
                                    ScreenshotActions.launchShareAndDelete(context, uri)
                                }
                                hide(context)
                            },
                            onShareAndSave = {
                                if (uri != ScreenshotPromptLauncher.testUri) {
                                    ScreenshotActions.launchShareAndSave(context, uri)
                                }
                                hide(context)
                            },
                            onDismiss = { if (uri != ScreenshotPromptLauncher.testUri) ScreenshotActions.dismissScreenshot(context, uri); hide(context) },
                        )
                    }
                }
            }
            composeView = view

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT,
            ).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            windowManager.addView(view, params)
            true
        }.getOrElse {
            hide(context)
            false
        }
    }

    fun hide(context: Context) {
        val view = composeView
        composeView = null
        if (view != null) {
            runCatching {
                context.getSystemService(WindowManager::class.java)?.removeView(view)
            }
        }
        lifecycleOwner?.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        lifecycleOwner = null
        stackRefresh = null
        stackParams = null
        stackRepository = null
    }

    fun moveStackBy(context: Context, deltaX: Float, deltaY: Float) {
        val view = composeView ?: return
        val params = stackParams ?: return
        val manager = context.getSystemService(WindowManager::class.java) ?: return
        val display = Point()
        @Suppress("DEPRECATION")
        manager.defaultDisplay.getRealSize(display)
        val maxX = (display.x - view.width).coerceAtLeast(0)
        val maxY = (display.y - view.height).coerceAtLeast(0)
        val previousX = params.x
        val previousY = params.y
        params.x = (params.x - deltaX.toInt()).coerceIn(0, maxX)
        params.y = (params.y + deltaY.toInt()).coerceIn(0, maxY)
        if (previousX == params.x && previousY == params.y) return
        runCatching { manager.updateViewLayout(view, params) }
    }

    fun saveStackPosition(context: Context) {
        val params = stackParams ?: return
        val preferences = ScreenshotPreferences(context)
        preferences.stackPositionX = params.x
        preferences.stackPositionY = params.y
    }

    private fun enqueueCapture(
        context: Context,
        repository: ScreenshotRepository,
        uri: Uri,
        preferences: ScreenshotPreferences,
    ) {
        captureExecutor.execute {
            // Multiple monitor instances or observer callbacks may enqueue the same URI before the
            // first private copy commits. Deduplicate inside the serialized capture queue.
            if (preferences.isSaved(uri.toString())) return@execute
            runCatching { repository.add(uri, preferences.stackItemLimit) }
                .onSuccess {
                    preferences.markSaved(uri.toString())
                    Handler(Looper.getMainLooper()).post {
                        if (stackRepository === repository) stackRefresh?.invoke()
                    }
                }
                .onFailure {
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(context, com.redbolt.screenshot.R.string.stack_capture_error, Toast.LENGTH_SHORT).show()
                    }
                }
        }
    }
}

private class OverlayLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateController.savedStateRegistry

    init {
        savedStateController.performRestore(null)
    }

    fun handleLifecycleEvent(event: Lifecycle.Event) {
        lifecycleRegistry.handleLifecycleEvent(event)
    }
}
