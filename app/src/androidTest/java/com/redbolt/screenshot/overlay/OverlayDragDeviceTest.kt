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
    private val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

    @Test fun persistentBubbleCapturesPublishedScreenshotAndNativeDragTransfersToReceiver() {
        assertTrue("Overlay permission must be granted by CI", Settings.canDrawOverlays(context))
        val repository = ScreenshotRepository(context)
        repository.clear()
        ScreenshotPreferences(context).apply {
            isMonitorEnabled = false
            floatingPromptEnabled = true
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
        val published = mutableListOf<Uri>()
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
            drag(bubble.centerX().toFloat(), bubble.centerY().toFloat(),
                bubble.centerX().toFloat() - 100f, bubble.centerY().toFloat() + 100f, hold = false)
            SystemClock.sleep(300)
            val moved = awaitRect("moved collapsed bubble") { it.contentDescription?.toString()?.contains("BoltShot stack bubble") == true || it.text?.toString() == "B" }
            assertTrue("Collapsed B must move without expanding", moved.centerY() > bubble.centerY() + 40)
            assertTrue("Drag position is persisted", ScreenshotPreferences(context).stackPositionY > 80)
            tap(moved.centerX().toFloat(), moved.centerY().toFloat())
            awaitRect("empty stack") { it.text?.toString()?.contains("Waiting for screenshots") == true }
            val uri = makePendingScreenshot()
            published += uri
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
            assertEquals("Repository-level replay is idempotent even without the preference ledger",
                1, ScreenshotRepository(context).add(uri).size)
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
            SystemClock.sleep(1_500)
            shell("am force-stop com.lgg.boltshot.receiver")
            shell("am start -W -n com.lgg.boltshot.receiver/.DropReceiverActivity --ez accept false")
            val rejectionTarget = awaitRect("native rejecting receiver") { it.text?.toString() == "DROP TARGET READY" }
            val rejectionThumb = awaitRect("thumbnail retained for rejection") {
                it.contentDescription?.toString() == "Screenshot thumbnail — drag to attach"
            }
            drag(rejectionThumb.centerX().toFloat(), rejectionThumb.centerY().toFloat(),
                rejectionTarget.centerX().toFloat(), rejectionTarget.bottom - rejectionTarget.height() * 0.18f, hold = false)
            awaitRect("receiver read actual image but rejected native drop") { it.text?.toString() == "DROP IMAGE REJECTED" }
            SystemClock.sleep(1_500)
            assertEquals("Rejected native drop keeps stack", 1, repository.all().size)
            val close = awaitRect("close whole stack") { it.contentDescription?.toString() == "Hide screenshot stack" }
            tap(close.centerX().toFloat(), close.centerY().toFloat())
            instrumentation.runOnMainSync {
                assertFalse("Closing the widget hides it without deleting files", ScreenshotOverlay.isStackShowing())
                assertTrue("Dismissal must be persisted rather than process-local", ScreenshotPreferences(context).stackDismissed)
                assertFalse("Automatic persistent sync must not reopen an explicitly closed stack",
                    ScreenshotOverlay.ensureStack(context, explicit = false))
                assertTrue(ScreenshotOverlay.ensureStack(context))
            }
            assertEquals("Close and reopen must preserve stack items", 1, repository.all().size)
            instrumentation.runOnMainSync {
                ScreenshotPreferences(context).floatingPromptEnabled = false
                ScreenshotOverlay.hide(context)
                assertFalse("App switch off must prevent overlay despite granted permission", ScreenshotOverlay.ensureStack(context))
                ScreenshotPreferences(context).floatingPromptEnabled = true
            }
            // Real cross-package clipboard paste: accessibility must bind and the receiver
            // must read the actual private URI, not merely acknowledge an action.
            shell("settings put secure enabled_accessibility_services com.lgg.boltshot/com.redbolt.screenshot.accessibility.DropAccessibilityService")
            shell("settings put secure accessibility_enabled 1")
            val serviceDeadline = SystemClock.uptimeMillis() + 15_000
            while (!com.redbolt.screenshot.accessibility.DropAccessibilityService.isConnected() &&
                SystemClock.uptimeMillis() < serviceDeadline) SystemClock.sleep(150)
            assertTrue("Smart Drop service must actually bind", com.redbolt.screenshot.accessibility.DropAccessibilityService.isConnected())
            shell("am force-stop com.lgg.boltshot.receiver")
            shell("am start -W -n com.lgg.boltshot.receiver/.DropReceiverActivity --ez rich true")
            awaitRect("rich receiver") { it.text?.toString() == "RICH RECEIVER READY" }
            val field = awaitRect("rich editor") { it.contentDescription?.toString() == "Controlled image editor" }
            tap(field.centerX().toFloat(), field.centerY().toFloat())
            var focused = com.redbolt.screenshot.accessibility.DropAccessibilityService.focusedTarget()
            val focusDeadline = SystemClock.uptimeMillis() + 5_000
            while (focused == null && SystemClock.uptimeMillis() < focusDeadline) {
                SystemClock.sleep(150)
                focused = com.redbolt.screenshot.accessibility.DropAccessibilityService.focusedTarget()
            }
            assertNotNull("An actual focused editor must be discoverable", focused)
            assertEquals("Focused editor must belong to the separate receiver", "com.lgg.boltshot.receiver", focused?.packageName)
            instrumentation.runOnMainSync {
                val hit = com.redbolt.screenshot.drop.TargetAccessRegistry.active?.targetAtRelease(field.centerX().toFloat(), field.centerY().toFloat())
                assertNotNull("Release hit must resolve the actual editor", hit)
                assertEquals(focused?.windowId, hit?.windowId)
                assertNull("Release outside the editor must not target its focused field",
                    com.redbolt.screenshot.drop.TargetAccessRegistry.active?.targetAtRelease(field.centerX().toFloat(), field.bottom + 300f))
            }
            val item = repository.all().single()
            val paste = com.redbolt.screenshot.drop.SmartPasteMethod().execute(context,
                com.redbolt.screenshot.drop.DropRequest(item.contentUri(context), item.mimeType, focused))
            assertEquals("Smart paste must dispatch to the controlled editor: " + paste.reason,
                com.redbolt.screenshot.drop.DropOutcome.SUCCESS, paste.outcome)
            awaitRect("receiver verified clipboard image pixels") { it.text?.toString() == "RICH RECEIVED 1 48x32" }
            assertEquals("Clipboard dispatch alone must retain the stack", 1, repository.all().size)
            // Real tracked thumbnail gesture all the way through target detection,
            // configured pipeline and separate receiver decoding, not a direct method call.
            instrumentation.runOnMainSync {
                ScreenshotPreferences(context).apply {
                    useCustomTrackingDrag = true
                    stackPositionX = 8
                    stackPositionY = field.bottom + 100
                }
                DropSettings(context).setEnabled(com.redbolt.screenshot.drop.DropMethodIds.NATIVE, false)
                assertTrue(ScreenshotOverlay.ensureStack(context))
            }
            val trackedBubble = awaitRect("tracked mode bubble") { it.contentDescription?.toString() == "BoltShot stack bubble" }
            tap(trackedBubble.centerX().toFloat(), trackedBubble.centerY().toFloat())
            val trackedImage = awaitRect("tracked drag thumbnail") { it.contentDescription?.toString() == "Screenshot thumbnail — drag to attach" }
            SystemClock.sleep(700)
            drag(trackedImage.centerX().toFloat(), trackedImage.centerY().toFloat(),
                field.centerX().toFloat(), field.centerY().toFloat(), hold = false)
            awaitRect("tracked pipeline transferred real pixels") { it.text?.toString() == "RICH RECEIVED 2 48x32" }
            SystemClock.sleep(1_500)
            assertEquals("Tracked unverified dispatch retains stack", 1, repository.all().size)
            val retainedTrackedImage = awaitRect("tracked thumbnail still available") {
                it.contentDescription?.toString() == "Screenshot thumbnail — drag to attach"
            }
            drag(retainedTrackedImage.centerX().toFloat(), retainedTrackedImage.centerY().toFloat(), 30f, field.bottom + 30f, hold = false)
            SystemClock.sleep(1_000)
            assertNotNull("Off-target drag must not insert a third image",
                awaitRect("receiver unchanged after off-target release") { it.text?.toString() == "RICH RECEIVED 2 48x32" })
            assertEquals(1, repository.all().size)
            instrumentation.runOnMainSync { ScreenshotOverlay.hide(context) }
            shell("am force-stop com.lgg.boltshot.receiver")
            shell("am start -W -n com.lgg.boltshot.receiver/.DropReceiverActivity --ez rich true --ez accept false")
            awaitRect("rejecting rich receiver") { it.text?.toString() == "RICH RECEIVER READY" }
            val rejectField = awaitRect("rejecting editor") { it.contentDescription?.toString() == "Controlled image editor" }
            tap(rejectField.centerX().toFloat(), rejectField.centerY().toFloat())
            val rejectTarget = com.redbolt.screenshot.accessibility.DropAccessibilityService.focusedTarget()
            assertNotNull("Rejecting control exposes an editor as well", rejectTarget)
            val rejected = com.redbolt.screenshot.drop.DropPipelineProvider.create(
                com.redbolt.screenshot.drop.FileDropDiagnostics(context)).execute(context,
                com.redbolt.screenshot.drop.DropRequest(item.contentUri(context), item.mimeType, rejectTarget),
                listOf(com.redbolt.screenshot.drop.DropMethodIds.SMART))
            awaitRect("rejecting receiver actually received and rejected image") { it.text?.toString() == "RICH IMAGE REJECTED" }
            assertNotEquals("Rejected or ambiguous image paste must not claim verified attachment", com.redbolt.screenshot.drop.DropOutcome.SUCCESS, rejected.outcome)
            assertEquals("Rejected screenshot must remain", 1, repository.all().size)

            // The accessibility paste action is deliberately hidden, but the normal
            // Android editor context menu remains available. Verify a real paste
            // from that menu rather than trusting a click acknowledgement.
            shell("am force-stop com.lgg.boltshot.receiver")
            shell("am start -W -n com.lgg.boltshot.receiver/.DropReceiverActivity --ez rich true --ez hidePaste true")
            val gestureField = awaitRect("gesture receiver editor") { it.contentDescription?.toString() == "Controlled image editor" }
            tap(gestureField.centerX().toFloat(), gestureField.centerY().toFloat())
            val gestureTarget = com.redbolt.screenshot.accessibility.DropAccessibilityService.focusedTarget()
            assertNotNull("Gesture target must be an actual input editor", gestureTarget)
            val gestureDiagnostic = com.redbolt.screenshot.drop.FileDropDiagnostics(context)
            gestureDiagnostic.startCapture()
            try {
                val gesture = com.redbolt.screenshot.drop.DropPipelineProvider.create(gestureDiagnostic).execute(context,
                    com.redbolt.screenshot.drop.DropRequest(item.contentUri(context), item.mimeType, gestureTarget),
                    listOf(com.redbolt.screenshot.drop.DropMethodIds.SMART, com.redbolt.screenshot.drop.DropMethodIds.GESTURE))
                assertEquals("Missing ACTION_PASTE must fall through to Gesture Paste: " + gesture.reason,
                    com.redbolt.screenshot.drop.DropMethodIds.GESTURE, gesture.methodId)
                awaitRect("real contextual Paste decoded exact pixels: " + gesture.outcome + " / " + gesture.reason) {
                    it.text?.toString() == "RICH RECEIVED 1 48x32"
                }
            } finally {
                java.io.File(context.filesDir, "ci-gesture-diagnostics.json").writeText(gestureDiagnostic.report())
                gestureDiagnostic.stopCapture()
            }
            assertEquals("Unverified contextual paste retains screenshot", 1, repository.all().size)

            // App-defined Paste popup with no framework resource id, like the reported failure.
            shell("am force-stop com.lgg.boltshot.receiver")
            shell("am start -W -n com.lgg.boltshot.receiver/.DropReceiverActivity --ez rich true --ez hidePaste true --ez customPopup true")
            val customField = awaitRect("custom popup receiver editor") { it.contentDescription?.toString() == "Controlled image editor" }
            tap(customField.centerX().toFloat(), customField.centerY().toFloat())
            val customTarget = com.redbolt.screenshot.accessibility.DropAccessibilityService.focusedTarget()
            assertNotNull("Custom popup editor must be focused", customTarget)
            val customDiagnostic = com.redbolt.screenshot.drop.FileDropDiagnostics(context)
            customDiagnostic.startCapture()
            try {
                val customPaste = com.redbolt.screenshot.drop.DropPipelineProvider.create(customDiagnostic).execute(context,
                    com.redbolt.screenshot.drop.DropRequest(item.contentUri(context), item.mimeType, customTarget),
                    listOf(com.redbolt.screenshot.drop.DropMethodIds.GESTURE))
                awaitRect("custom popup Paste decoded exact pixels: " + customPaste.outcome + " / " + customPaste.reason) {
                    it.text?.toString() == "RICH RECEIVED 1 48x32"
                }
            } finally {
                java.io.File(context.filesDir, "ci-custom-diagnostics.json").writeText(customDiagnostic.report())
                customDiagnostic.stopCapture()
            }
            assertEquals("Custom popup keeps original screenshot", 1, repository.all().size)

            // Android 13 accessibility input connection can invoke the actual paste
            // command even with no verified accessibility target in the request.
            shell("am force-stop com.lgg.boltshot.receiver")
            shell("am start -W -n com.lgg.boltshot.receiver/.DropReceiverActivity --ez rich true --ez keyboard true --ez hideCaret true --ez hidePaste true")
            val directField = awaitRect("direct input connection editor") { it.contentDescription?.toString() == "Controlled image editor" }
            tap(directField.centerX().toFloat(), directField.centerY().toFloat())
            SystemClock.sleep(800)
            val directAccess = com.redbolt.screenshot.drop.TargetAccessRegistry.active
                ?: error("Accessibility must be connected")
            val inputReadyDeadline = SystemClock.elapsedRealtime() + 4_000L
            var directEvidence = directAccess.explicitEvidence(null)
            while (directEvidence.inputSessionGeneration == null && SystemClock.elapsedRealtime() < inputReadyDeadline) {
                SystemClock.sleep(100)
                directEvidence = directAccess.explicitEvidence(null)
            }
            assertEquals("Direct input evidence must match the receiver", "com.lgg.boltshot.receiver", directEvidence.packageName)
            assertNotNull("Active input session is captured at user INSERT", directEvidence.inputSessionGeneration)
            val directRequest = com.redbolt.screenshot.drop.DropRequest(item.contentUri(context), item.mimeType, null,
                directEvidence)
            // Exercise the truly independent route rather than letting the pipeline resolve a node first.
            val directPaste = com.redbolt.screenshot.drop.InputConnectionPasteMethod().execute(context, directRequest)
            assertEquals("Direct connection dispatch must remain uncertain: " + directPaste.reason,
                com.redbolt.screenshot.drop.DropOutcome.UNCERTAIN, directPaste.outcome)
            awaitRect("direct input connection pasted exact pixels") { it.text?.toString() == "RICH RECEIVED 1 48x32" }
            assertEquals("Direct input paste retains screenshot", 1, repository.all().size)
            // A stale captured input connection must not paste into a new session in
            // the same foreground application (including the same editor layout).
            shell("am force-stop com.lgg.boltshot.receiver")
            shell("am start -W -n com.lgg.boltshot.receiver/.DropReceiverActivity --ez rich true --ez keyboard true --ez hideCaret true --ez hidePaste true")
            val reopenedField = awaitRect("reopened direct input editor") { it.contentDescription?.toString() == "Controlled image editor" }
            tap(reopenedField.centerX().toFloat(), reopenedField.centerY().toFloat())
            SystemClock.sleep(800)
            val refusedOld = com.redbolt.screenshot.drop.InputConnectionPasteMethod().execute(context, directRequest)
            assertEquals("Stale explicit input session cannot dispatch", com.redbolt.screenshot.drop.DropOutcome.UNSUPPORTED, refusedOld.outcome)
            awaitRect("reopened receiver remains empty") { it.text?.toString() == "RICH RECEIVER READY" }
            val directTarget = directAccess.focusedTarget()
            assertNotNull("Reopened editor has an actual target for tracked mode", directTarget)
            val actualDirectTarget = requireNotNull(directTarget)
            val dragEvidence = directAccess.releaseEvidence((actualDirectTarget.left + actualDirectTarget.right) / 2f,
                (actualDirectTarget.top + actualDirectTarget.bottom) / 2f, actualDirectTarget)
            assertTrue("Real editor release is safe", dragEvidence.safeDestination)
            val dragDirect = com.redbolt.screenshot.drop.DropPipelineProvider.create(
                com.redbolt.screenshot.drop.FileDropDiagnostics(context)).execute(context,
                com.redbolt.screenshot.drop.DropRequest(item.contentUri(context), item.mimeType, directTarget, dragEvidence),
                listOf(com.redbolt.screenshot.drop.DropMethodIds.INPUT_CONNECTION))
            assertEquals("Direct connection tracked route dispatch", com.redbolt.screenshot.drop.DropOutcome.UNCERTAIN, dragDirect.outcome)
            awaitRect("direct tracked Paste decoded exact pixels") { it.text?.toString() == "RICH RECEIVED 1 48x32" }
            // Actual InputConnection.commitContent across separate UIDs, with the
            // optional keyboard explicitly selected on this disposable CI emulator.
            shell("ime enable com.lgg.boltshot/com.redbolt.screenshot.ime.BoltShotImageKeyboard")
            shell("ime set com.lgg.boltshot/com.redbolt.screenshot.ime.BoltShotImageKeyboard")
            shell("am force-stop com.lgg.boltshot.receiver")
            shell("am start -W -n com.lgg.boltshot.receiver/.DropReceiverActivity --ez rich true --ez keyboard true")
            val imeField = awaitRect("IME control editor") { it.contentDescription?.toString() == "Controlled image editor" }
            tap(imeField.centerX().toFloat(), imeField.centerY().toFloat())
            awaitRect("selected BoltShot keyboard") { it.text?.toString()?.contains("BoltShot Image Keyboard —") == true }
            val imeTarget = com.redbolt.screenshot.accessibility.DropAccessibilityService.focusedTarget()
            assertNotNull("IME receiver must be focused", imeTarget)
            val commit = com.redbolt.screenshot.drop.ImeCommitMethod().execute(context,
                com.redbolt.screenshot.drop.DropRequest(item.contentUri(context), item.mimeType, imeTarget))
            assertEquals("Actual commitContent must dispatch: " + commit.reason, com.redbolt.screenshot.drop.DropOutcome.SUCCESS, commit.outcome)
            awaitRect("receiver verified commitContent image pixels") { it.text?.toString() == "RICH RECEIVED 1 48x32" }
            assertEquals("Unverified commit must retain screenshot", 1, repository.all().size)

            // A real editor that omits caret metadata and ACTION_PASTE must not stop
            // the sequence before the independently selected image keyboard can attach.
            shell("am force-stop com.lgg.boltshot.receiver")
            shell("am start -W -n com.lgg.boltshot.receiver/.DropReceiverActivity --ez rich true --ez keyboard true --ez hideCaret true --ez hidePaste true")
            val hiddenField = awaitRect("editor with missing accessibility metadata") { it.contentDescription?.toString() == "Controlled image editor" }
            tap(hiddenField.centerX().toFloat(), hiddenField.centerY().toFloat())
            awaitRect("image keyboard active for missing-metadata editor") { it.text?.toString()?.contains("BoltShot Image Keyboard —") == true }
            val hiddenTarget = com.redbolt.screenshot.accessibility.DropAccessibilityService.focusedTarget()
            assertNotNull("Missing caret data is not a missing editor", hiddenTarget)
            val diagnostic = com.redbolt.screenshot.drop.FileDropDiagnostics(context)
            diagnostic.startCapture()
            val request = com.redbolt.screenshot.drop.DropRequest(item.contentUri(context), item.mimeType, hiddenTarget)
            val fallback = com.redbolt.screenshot.drop.DropPipelineProvider.create(diagnostic).execute(context, request,
                listOf(com.redbolt.screenshot.drop.DropMethodIds.SMART, com.redbolt.screenshot.drop.DropMethodIds.IME_COMMIT))
            assertEquals("Generic fallback must reach the keyboard", com.redbolt.screenshot.drop.DropMethodIds.IME_COMMIT, fallback.methodId)
            awaitRect("fallback receiver decoded the exact image") { it.text?.toString() == "RICH RECEIVED 1 48x32" }
            assertTrue(diagnostic.report().contains(request.attemptId))
            assertTrue(diagnostic.report().contains("editorCandidate"))
            assertFalse("Diagnostic export must omit the editor hint", diagnostic.report().contains("IMAGE EDITOR"))
            diagnostic.stopCapture()
            val explicit = com.redbolt.screenshot.drop.ImeCommitMethod().execute(context,
                request.copy(target = null, evidence = com.redbolt.screenshot.drop.DropEvidence("insert",
                    packageName = "com.lgg.boltshot.receiver")))
            assertEquals("Own IME can commit without a strict accessibility node", com.redbolt.screenshot.drop.DropOutcome.SUCCESS, explicit.outcome)
            awaitRect("independent IME route decoded the exact image") { it.text?.toString() == "RICH RECEIVED 2 48x32" }

            // Capture-only lifecycle with both independent appearance preferences.
            shell("ime reset")
            shell("am force-stop com.lgg.boltshot.receiver")
            shell("am start -W -n com.lgg.boltshot.receiver/.DropReceiverActivity")
            awaitRect("receiver after IME test") { it.text?.toString() == "DROP TARGET READY" }
            instrumentation.runOnMainSync {
                ScreenshotOverlay.hide(context)
                ScreenshotPreferences(context).apply {
                    alwaysShowStack = false
                    expandStackOnCapture = false
                    stackPositionX = 8
                    stackPositionY = 80
                }
                assertFalse("Capture-only mode must not open on automatic sync", ScreenshotOverlay.ensureStack(context, explicit = false))
            }
            val collapsedUri = makePendingScreenshot()
            published += collapsedUri
            assertEquals(1, context.contentResolver.update(collapsedUri, ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }, null, null))
            val collapsed = awaitRect("capture-only collapsed bubble") { it.contentDescription?.toString() == "BoltShot stack bubble" }
            awaitStackSize(repository, 2)
            // Collapse choice means only the bubble is visible, not the thumbnail.
            assertFalse("Capture-only collapsed mode must not expose thumbnails", hasNode("Screenshot thumbnail — drag to attach"))
            tap(collapsed.centerX().toFloat(), collapsed.centerY().toFloat())
            awaitRect("opening collapsed capture reveals thumbnails") { it.contentDescription?.toString() == "Screenshot thumbnail — drag to attach" }
            val hide = awaitRect("close capture-only widget") { it.contentDescription?.toString() == "Hide screenshot stack" }
            tap(hide.centerX().toFloat(), hide.centerY().toFloat())
            instrumentation.runOnMainSync {
                assertFalse(ScreenshotOverlay.isStackShowing())
                ScreenshotPreferences(context).expandStackOnCapture = true
            }
            assertEquals(2, repository.all().size)
            val expandedUri = makePendingScreenshot()
            published += expandedUri
            assertEquals(1, context.contentResolver.update(expandedUri, ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }, null, null))
            awaitRect("next capture reopens expanded widget") { it.contentDescription?.toString() == "Screenshot thumbnail — drag to attach" }
            awaitStackSize(repository, 3)
            assertFalse("New capture clears durable dismissal", ScreenshotPreferences(context).stackDismissed)
            // Ordered clear is queued after all previously queued captures.
            instrumentation.runOnMainSync { ScreenshotOverlay.clearStoredStack(context) }
            awaitStackSize(repository, 0)
            assertTrue("Clear removes only private files, not gallery originals",
                context.contentResolver.openInputStream(expandedUri)?.use { it.read() >= 0 } == true)
        } finally {
            shell("ime reset")
            shell("settings put secure enabled_accessibility_services ''")
            shell("settings put secure accessibility_enabled 0")
            instrumentation.runOnMainSync { detector.stop(); ScreenshotOverlay.hide(context) }
            published.forEach { runCatching { context.contentResolver.delete(it, null, null) } }
            repository.clear()
        }
    }

    private fun awaitStackSize(repository: ScreenshotRepository, expected: Int) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (repository.all().size != expected && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(150)
        assertEquals(expected, repository.all().size)
    }

    private fun hasNode(description: String): Boolean {
        val windows = automation.windows
        try {
            for (window in windows) {
                val root = window.root ?: continue
                try {
                    if (walk(root, { it.contentDescription?.toString() == description && it.isVisibleToUser }, mutableListOf())?.isEmpty == false) return true
                } finally { root.recycle() }
            }
        } finally { windows.forEach { it.recycle() } }
        return false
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
