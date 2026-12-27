package com.redbolt.screenshot.overlay

import android.app.UiAutomation
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.accessibilityservice.AccessibilityServiceInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.redbolt.screenshot.detector.ScreenshotDetector
import com.redbolt.screenshot.drop.DropSettings
import com.redbolt.screenshot.drop.ScreenshotRepository
import com.redbolt.screenshot.handler.ScreenshotPreferences
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/** Real input events, real overlay, real MediaStore and a receiver in a different APK/UID. */
@RunWith(AndroidJUnit4::class)
class OverlayDragDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val automation = instrumentation.uiAutomation

    @Test fun persistentBubbleCapturesPublishedScreenshotAndNativeDragTransfersToReceiver() {
        assertTrue("Overlay permission must be granted by CI", Settings.canDrawOverlays(context))
        val repository = ScreenshotRepository(context)
        repository.clear()
        ScreenshotPreferences(context).apply {
            floatingStackEnabled = true
            alwaysShowStack = true
            useCustomTrackingDrag = false
            allowStackSwipeDismiss = true
            stackPositionX = 8
            stackPositionY = 80
        }
        DropSettings(context).reset()
        val seen = AtomicInteger()
        val detector = ScreenshotDetector(context) { uri ->
            seen.incrementAndGet()
            ScreenshotOverlay.show(context, uri)
        }
        var published: Uri? = null
        try {
            val info = automation.serviceInfo
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            automation.serviceInfo = info
            shell("am start -W -n com.lgg.boltshot.receiver/.DropReceiverActivity")
            awaitRect("receiver") { it.text?.toString() == "DROP TARGET READY" }
            instrumentation.runOnMainSync {
                assertTrue(ScreenshotOverlay.ensureStack(context))
                detector.start()
            }
            // The bubble exists before an image or MediaStore observer event.
            val bubble = awaitRect("persistent collapsed bubble") { it.contentDescription?.toString()?.contains("BoltShot stack bubble") == true || it.text?.toString() == "B" }
            tap(bubble.centerX().toFloat(), bubble.centerY().toFloat())
            awaitRect("empty stack") { it.text?.toString()?.contains("Waiting for screenshots") == true }
            val uri = makePendingScreenshot()
            published = uri
            SystemClock.sleep(800)
            assertEquals("Pending screenshot must not be captured", 0, seen.get())
            assertEquals(1, context.contentResolver.update(uri, ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }, null, null))
            val thumb = awaitRect("real screenshot drag surface") {
                it.contentDescription?.toString() == "Screenshot thumbnail — drag to attach"
            }
            assertEquals("Screenshot should be captured once", 1, seen.get())
            assertEquals("Parallel capture callbacks must not create duplicates", 1, repository.all().size)
            // Explicitly enqueue the same URI again; it must not change the stack.
            instrumentation.runOnMainSync { ScreenshotOverlay.show(context, uri) }
            // Wait for the native image bitmap to decode before injecting input.
            SystemClock.sleep(500)
            assertEquals("Duplicate capture is idempotent", 1, repository.all().size)
            val target = awaitRect("receiving view") { it.text?.toString() == "DROP TARGET READY" }
            val tx = target.centerX().toFloat()
            val ty = target.bottom - target.height() * 0.18f
            drag(thumb.centerX().toFloat(), thumb.centerY().toFloat(), tx, ty, hold = true)
            awaitRect("receiver verified native long-press drop") { it.text?.toString() == "RECEIVED 1 48x32" }
            SystemClock.sleep(500)
            assertEquals("OS acceptance must not delete an unverified screenshot", 1, repository.all().size)
            val again = awaitRect("thumbnail retained") {
                it.contentDescription?.toString() == "Screenshot thumbnail — drag to attach"
            }
            drag(again.centerX().toFloat(), again.centerY().toFloat(), tx, ty, hold = false)
            awaitRect("receiver verified direct move drop") { it.text?.toString() == "RECEIVED 2 48x32" }
            assertEquals("Repeated observer/poll must not duplicate storage", 1, repository.all().size)
        } finally {
            instrumentation.runOnMainSync { detector.stop(); ScreenshotOverlay.hide(context) }
            published?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            repository.clear()
        }
    }

    private fun makePendingScreenshot(): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "Screenshot_BoltShot_${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Screenshots/")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = requireNotNull(context.contentResolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values))
        val bitmap = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.MAGENTA)
            requireNotNull(context.contentResolver.openOutputStream(uri)).use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
        return uri
    }

    private fun shell(command: String) {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
    }

    private fun awaitRect(label: String, predicate: (AccessibilityNodeInfo) -> Boolean): Rect {
        val end = SystemClock.uptimeMillis() + 20_000
        var labels = emptyList<String>()
        while (SystemClock.uptimeMillis() < end) {
            val collected = mutableListOf<String>()
            val windows = automation.windows
            try {
                for (window in windows) {
                    val root = window.root ?: continue
                    try {
                        val rect = walk(root, predicate, collected)
                        if (rect != null && !rect.isEmpty) return rect
                    } finally { root.recycle() }
                }
            } finally { windows.forEach { it.recycle() } }
            labels = collected
            SystemClock.sleep(150)
        }
        throw AssertionError("Timed out waiting for $label. Visible labels: $labels")
    }

    private fun walk(node: AccessibilityNodeInfo, predicate: (AccessibilityNodeInfo) -> Boolean, labels: MutableList<String>): Rect? {
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let { labels.add(it.take(100)) }
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { labels.add(it.take(100)) }
        if (predicate(node)) return Rect().also(node::getBoundsInScreen)
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try { walk(child, predicate, labels)?.let { return it } } finally { child.recycle() }
        }
        return null
    }

    private fun tap(x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        inject(down, MotionEvent.ACTION_DOWN, x, y)
        SystemClock.sleep(60)
        inject(down, MotionEvent.ACTION_UP, x, y)
        SystemClock.sleep(250)
    }

    private fun drag(fromX: Float, fromY: Float, toX: Float, toY: Float, hold: Boolean) {
        val down = SystemClock.uptimeMillis()
        inject(down, MotionEvent.ACTION_DOWN, fromX, fromY)
        if (hold) SystemClock.sleep(450)
        for (step in 1..16) {
            val t = step / 16f
            inject(down, MotionEvent.ACTION_MOVE, fromX + (toX - fromX) * t, fromY + (toY - fromY) * t)
            SystemClock.sleep(45)
        }
        SystemClock.sleep(300)
        inject(down, MotionEvent.ACTION_UP, toX, toY)
    }

    private fun inject(down: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        try {
            assertTrue("Touch injection failed: $action at $x,$y", automation.injectInputEvent(event, true))
        } finally { event.recycle() }
    }
}
