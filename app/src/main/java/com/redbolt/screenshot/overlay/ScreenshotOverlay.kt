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
    private var remainderX = 0f
    private var remainderY = 0f
    private val main = Handler(Looper.getMainLooper())

    fun resetDismissed(context: Context) { ScreenshotPreferences(context).stackDismissed = false }
    private fun dismissStack(context: Context) {
        ScreenshotPreferences(context).stackDismissed = true
        hide(context)
    }
    private val captureExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val inFlightCaptures = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun isShowing(): Boolean = composeView != null
    fun isStackShowing(): Boolean = composeView?.isAttachedToWindow == true && stackRefresh != null

    /** Keep the collapsed stack available before any screenshot is published. */
    fun ensureStack(context: Context, explicit: Boolean = true): Boolean {
        val prefs = ScreenshotPreferences(context)
        if (!prefs.floatingPromptEnabled || !prefs.floatingStackEnabled ||
            !android.provider.Settings.canDrawOverlays(context)) return false
        if (explicit) resetDismissed(context)
        if (prefs.stackDismissed || (!explicit && !prefs.alwaysShowStack)) return false
        return showStack(context.applicationContext, null)
    }

    fun refreshStack() { stackRefresh?.invoke() }

    /** Serialize settings mutations with already queued captures. */
    fun trimStoredStack(context: Context, limit: Int) {
        val app = context.applicationContext
        captureExecutor.execute {
            val result = runCatching { ScreenshotRepository(app).trimToLimit(limit) }
            main.post {
                if (result.isFailure) Toast.makeText(app, "Could not update stored stack limit", Toast.LENGTH_SHORT).show()
                refreshStack()
            }
        }
    }

    fun clearStoredStack(context: Context) {
        val app = context.applicationContext
        if (!StackOperation.acquire()) {
            Toast.makeText(app, "Finish the current stack action before clearing", Toast.LENGTH_SHORT).show()
            return
        }
        captureExecutor.execute {
            val cleared = runCatching { ScreenshotRepository(app).clear() }.getOrDefault(false)
            main.post {
                StackOperation.release()
                if (!cleared) Toast.makeText(app, "Some stored screenshots could not be cleared", Toast.LENGTH_SHORT).show()
                refreshStack()
            }
        }
    }

    /** Called on the main thread before an accessibility gesture. */
    fun coversPoint(x: Float, y: Float): Boolean {
        val view = composeView ?: return false
        if (!view.isAttachedToWindow) return false
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return x >= location[0] && x < location[0] + view.width &&
            y >= location[1] && y < location[1] + view.height
    }

    fun captureStackOnly(context: Context, uri: Uri) {
        val app = context.applicationContext
        val preferences = ScreenshotPreferences(app)
        if (preferences.isSaved(uri.toString())) return
        enqueueCapture(app, ScreenshotRepository(app), uri, preferences)
    }

    fun show(context: Context, uri: Uri): Boolean {
        val preferences = ScreenshotPreferences(context)
        if (!preferences.floatingPromptEnabled || !android.provider.Settings.canDrawOverlays(context)) return false
        return if (preferences.floatingStackEnabled && uri != ScreenshotPromptLauncher.testUri) {
            if (preferences.isSaved(uri.toString()) || uri.toString() in inFlightCaptures) return true
            resetDismissed(context)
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
        hide(appContext)
        stackRepository = repository
        val windowManager = appContext.getSystemService(WindowManager::class.java) ?: return false
        return runCatching {
            val owner = OverlayLifecycleOwner()
            lifecycleOwner = owner
            owner.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            owner.handleLifecycleEvent(Lifecycle.Event.ON_START)
            owner.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

            val state = mutableStateOf<List<com.redbolt.screenshot.drop.ScreenshotItem>>(emptyList())
            val refreshVersion = mutableIntStateOf(0)
            val view = ComposeView(appContext).apply {
                setViewTreeLifecycleOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                setContent {
                    val theme = refreshVersion.intValue.let { preferences.themeId }
                    BoltScreenshotTheme(themeId = theme) {
                        ScreenshotStackContent(
                            context = appContext,
                            repository = repository,
                            preferences = preferences,
                            items = state.value,
                            refreshVersion = refreshVersion.intValue,
                            initiallyExpanded = uri != null && preferences.expandStackOnCapture,
                            onItemsChanged = { refreshStack() },
                            onDismiss = { dismissStack(appContext) },
                        )
                    }
                }
            }
            stackRefresh = {
                refreshVersion.intValue++
                captureExecutor.execute {
                    val updated = runCatching { repository.all() }.getOrNull()
                    main.post { if (composeView === view && updated != null) state.value = updated }
                }
            }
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
                gravity = Gravity.TOP or Gravity.RIGHT
                x = preferences.stackPositionX.takeIf { it >= 0 } ?: (8 * density).toInt()
                y = preferences.stackPositionY.takeIf { it >= 0 } ?: (32 * density).toInt()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            stackParams = params
            windowManager.addView(view, params)
            refreshStack()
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
        remainderX = 0f
        remainderY = 0f
    }

    fun moveStackBy(context: Context, deltaX: Float, deltaY: Float) {
        val view = composeView ?: return
        val params = stackParams ?: return
        val manager = context.getSystemService(WindowManager::class.java) ?: return
        val display = Point()
        @Suppress("DEPRECATION")
        manager.defaultDisplay.getRealSize(display)
        val safe = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insets = manager.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            intArrayOf(insets.left, insets.top, insets.right, insets.bottom)
        } else intArrayOf(0, 0, 0, 0)
        val minX = safe[2]
        val minY = safe[1]
        val maxX = (display.x - view.width - safe[0]).coerceAtLeast(minX)
        val maxY = (display.y - view.height - safe[3]).coerceAtLeast(minY)
        val previousX = params.x
        val previousY = params.y
        val requestedX = previousX - deltaX + remainderX
        val requestedY = previousY + deltaY + remainderY
        params.x = requestedX.toInt().coerceIn(minX, maxX)
        params.y = requestedY.toInt().coerceIn(minY, maxY)
        remainderX = if (requestedX in minX.toFloat()..maxX.toFloat()) requestedX - params.x else 0f
        remainderY = if (requestedY in minY.toFloat()..maxY.toFloat()) requestedY - params.y else 0f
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
        val key = uri.toString()
        if (!inFlightCaptures.add(key)) return
        captureExecutor.execute {
            try {
                if (preferences.isStackCaptured(key)) return@execute
                // A notification dismissal is not evidence that the private copy was committed.
                runCatching { repository.add(uri, preferences.stackItemLimit) }
                    .onSuccess {
                        preferences.markStackCaptured(key)
                        main.post { refreshStack() }
                    }
                    .onFailure {
                        main.post {
                            Toast.makeText(context, com.redbolt.screenshot.R.string.stack_capture_error, Toast.LENGTH_SHORT).show()
                        }
                    }
            } finally { inFlightCaptures.remove(key) }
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
