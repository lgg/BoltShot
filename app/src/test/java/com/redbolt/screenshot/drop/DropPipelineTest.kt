package com.redbolt.screenshot.drop

import android.content.Context
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DropPipelineTest {
    private lateinit var context: Context
    private lateinit var target: DropTarget

    @Before fun setUp() {
        context = org.robolectric.RuntimeEnvironment.getApplication()
        java.io.File(context.filesDir, "screenshot-stack").deleteRecursively()
        target = DropTarget("test.receiver", 0, 0, 100, 100, editable = true, focused = true, observedAtMs = 1)
    }

    @Test fun definiteFailureFallsBackOnceAndStopsAtSuccess() {
        val first = FakeMethod("native", DropOutcome.FAILED)
        val second = FakeMethod("smart", DropOutcome.SUCCESS)
        val verify = FakeVerifier(DropOutcome.SUCCESS)
        val diagnostics = RecordingDiagnostics()
        val result = DropPipeline(mapOf(first.id to first, second.id to second), verify, diagnostics)
            .execute(context, request(), listOf("native", "smart"))

        assertEquals(DropOutcome.SUCCESS, result.outcome)
        assertEquals(1, first.calls)
        assertEquals(1, second.calls)
        assertEquals(1, verify.calls)
        assertEquals(2, diagnostics.results.size)
        assertTrue(diagnostics.results.first().third)
    }

    @Test fun uncertainResultStopsAndNeverDuplicatesInsertion() {
        val first = FakeMethod("native", DropOutcome.UNCERTAIN)
        val second = FakeMethod("smart", DropOutcome.SUCCESS)
        val result = DropPipeline(mapOf(first.id to first, second.id to second), FakeVerifier(DropOutcome.SUCCESS), RecordingDiagnostics())
            .execute(context, request(), listOf("native", "smart"))

        assertEquals(DropOutcome.UNCERTAIN, result.outcome)
        assertEquals(1, first.calls)
        assertEquals(0, second.calls)
    }

    @Test fun directInputMethodHasIndependentFallbackAndStopsAfterDispatch() {
        val old = TargetAccessRegistry.active
        var calls = 0
        var outcome = DropOutcome.UNSUPPORTED
        val access = object : TargetAccess {
            override fun targetAt(x: Float, y: Float): DropTarget? = null
            override fun focusedTarget(): DropTarget? = null
            override fun pasteImage(target: DropTarget, uri: Uri, mimeType: String): PasteAttempt? = null
            override fun currentImageNodeCount(packageName: String): Int? = null
            override fun lastDragTarget(): DropTarget? = null
            override fun clearLastDragTarget() = Unit
            override fun inputConnectionPaste(request: DropRequest): DropResult {
                calls++
                assertEquals(null, request.target)
                assertEquals(42L, request.evidence.inputSessionGeneration)
                return DropResult(outcome, "direct", DropMethodIds.INPUT_CONNECTION)
            }
        }
        try {
            TargetAccessRegistry.active = access
            val clipboard = FakeMethod(DropMethodIds.CLIPBOARD, DropOutcome.COPIED, false)
            val direct = InputConnectionPasteMethod()
            val pipeline = DropPipeline(mapOf(direct.id to direct, clipboard.id to clipboard),
                FakeVerifier(DropOutcome.SUCCESS), RecordingDiagnostics())
            val explicit = request(null).copy(evidence = DropEvidence("insert", packageName = "test.receiver", inputSessionGeneration = 42L))
            val order = listOf(direct.id, clipboard.id)
            assertEquals(DropOutcome.COPIED, pipeline.execute(context, explicit, order).outcome)
            assertEquals(1, clipboard.calls)
            outcome = DropOutcome.UNCERTAIN
            assertEquals(DropOutcome.UNCERTAIN, pipeline.execute(context, explicit, order).outcome)
            assertEquals(1, clipboard.calls)
            assertEquals(2, calls)
        } finally { TargetAccessRegistry.active = old }
    }

    @Test fun noEnabledMethodsHasNoSideEffects() {
        val method = FakeMethod("native", DropOutcome.SUCCESS)
        val result = DropPipeline(mapOf(method.id to method), FakeVerifier(DropOutcome.SUCCESS), RecordingDiagnostics())
            .execute(context, request(), emptyList())

        assertEquals(DropOutcome.UNSUPPORTED, result.outcome)
        assertEquals(0, method.calls)
    }

    @Test fun everyMethodEnableCombinationRunsOnlyEnabledMethodsInOrder() {
        val ids = DropMethodIds.DEFAULT_ORDER
        for (mask in 0 until (1 shl ids.size)) {
            val enabled = ids.filterIndexed { index, _ -> mask and (1 shl index) != 0 }
            val called = mutableListOf<String>()
            val methods = ids.associateWith { id ->
                object : DropMethod {
                    override val id = id
                    override val requiresTarget = id != DropMethodIds.CLIPBOARD
                    override fun execute(context: Context, request: DropRequest): DropResult {
                        called += id
                        val outcome = if (id == DropMethodIds.CLIPBOARD) DropOutcome.COPIED else DropOutcome.UNSUPPORTED
                        return DropResult(outcome, "test", id)
                    }
                }
            }
            val result = DropPipeline(methods, FakeVerifier(DropOutcome.SUCCESS), RecordingDiagnostics())
                .execute(context, request(), enabled)
            assertEquals(enabled.takeWhile { it != DropMethodIds.CLIPBOARD } +
                if (DropMethodIds.CLIPBOARD in enabled) listOf(DropMethodIds.CLIPBOARD) else emptyList(), called)
            assertEquals(if (DropMethodIds.CLIPBOARD in enabled) DropOutcome.COPIED else DropOutcome.UNSUPPORTED, result.outcome)
        }
    }

    @Test fun targetDependentMethodDoesNotRunWithoutVerifiedTarget() {
        val method = FakeMethod("smart", DropOutcome.SUCCESS)
        val result = DropPipeline(mapOf(method.id to method), FakeVerifier(DropOutcome.SUCCESS), RecordingDiagnostics())
            .execute(context, request(target = null), listOf("smart"))

        assertEquals(DropOutcome.UNSUPPORTED, result.outcome)
        assertEquals(0, method.calls)
    }

    @Test fun clipboardCopiedIsTerminalAndNotAttachmentSuccess() {
        val clipboard = FakeMethod("clipboard", DropOutcome.COPIED)
        val fallback = FakeMethod("smart", DropOutcome.SUCCESS)
        val result = DropPipeline(mapOf(clipboard.id to clipboard, fallback.id to fallback), FakeVerifier(DropOutcome.SUCCESS), RecordingDiagnostics())
            .execute(context, request(), listOf("clipboard", "smart"))

        assertEquals(DropOutcome.COPIED, result.outcome)
        assertEquals(0, fallback.calls)
    }

    @Test fun cancellationAndUncertaintyNeverTriggerAnotherInsertion() {
        for (outcome in listOf(DropOutcome.CANCELLED, DropOutcome.UNCERTAIN, DropOutcome.SHARE_STARTED)) {
            val first = FakeMethod("native", outcome)
            val second = FakeMethod("smart", DropOutcome.SUCCESS)
            val result = DropPipeline(mapOf(first.id to first, second.id to second), FakeVerifier(DropOutcome.SUCCESS), RecordingDiagnostics())
                .execute(context, request(), listOf("native", "smart"))
            assertEquals(outcome, result.outcome)
            assertEquals(0, second.calls)
        }
    }

    @Test fun verifierUncertaintyStopsPipelineWithoutRetry() {
        val first = FakeMethod("native", DropOutcome.SUCCESS)
        val second = FakeMethod("smart", DropOutcome.SUCCESS)
        val result = DropPipeline(mapOf(first.id to first, second.id to second), FakeVerifier(DropOutcome.UNCERTAIN), RecordingDiagnostics())
            .execute(context, request(), listOf("native", "smart"))
        assertEquals(DropOutcome.UNCERTAIN, result.outcome)
        assertEquals(1, first.calls)
        assertEquals(0, second.calls)
    }

    @Test fun methodExceptionIsUncertainAndCannotTriggerFallback() {
        val throwing = object : DropMethod {
            override val id = "native"
            override fun execute(context: Context, request: DropRequest): DropResult = error("after dispatch")
        }
        val second = FakeMethod("smart", DropOutcome.SUCCESS)
        val result = DropPipeline(mapOf(throwing.id to throwing, second.id to second), FakeVerifier(DropOutcome.SUCCESS), RecordingDiagnostics())
            .execute(context, request(), listOf("native", "smart"))
        assertEquals(DropOutcome.UNCERTAIN, result.outcome)
        assertEquals(0, second.calls)
    }

    @Test fun aGenericImageNodeIncreaseIsNotVerifiedAttachment() {
        val packageName = target.packageName!!
        val previous = TargetAccessRegistry.active
        val access = object : TargetAccess {
            override fun targetAt(x: Float, y: Float) = this@DropPipelineTest.target
            override fun focusedTarget() = this@DropPipelineTest.target
            override fun pasteImage(target: DropTarget, uri: Uri, mimeType: String): PasteAttempt? = null
            override fun currentImageNodeCount(packageName: String): Int? = 2
            override fun lastDragTarget() = this@DropPipelineTest.target
            override fun clearLastDragTarget() = Unit
        }
        try {
            TargetAccessRegistry.active = access
            DropVerificationState.set(packageName, 1)
            val result = AccessibilityResultVerifier().verify(context, request(), DropMethodIds.SMART, android.os.SystemClock.elapsedRealtime())
            assertEquals(DropOutcome.UNCERTAIN, result.outcome)
            assertEquals(null, DropVerificationState.get(packageName))
        } finally {
            TargetAccessRegistry.active = previous
            DropVerificationState.remove(packageName)
        }
    }

    @Test fun settingsPersistIndependentSwitchesAndOrder() {
        val settings = DropSettings(context)
        settings.reset()
        assertEquals(listOf("native", "smart"), settings.enabledOrder())
        settings.setEnabled("native", false)
        settings.setEnabled("clipboard", true)
        settings.setOrder(listOf("smart", "clipboard", "native", "ime"))
        assertEquals(listOf("smart", "clipboard"), settings.enabledOrder())
        assertEquals(listOf("smart", "clipboard", "native", "ime", "gesture", "input_connection", "ime_commit", "share"), settings.methods().map { it.id })
        settings.reset()
        assertTrue(settings.methods().first { it.id == "native" }.enabled)
        assertTrue(settings.methods().first { it.id == "smart" }.enabled)
    }

    @Test fun legacySevenMethodOrderIsPreservedAndNewMethodIsOptIn() {
        val settings = DropSettings(context)
        settings.reset()
        val legacy = listOf("gesture", "clipboard", "ime", "native", "smart", "ime_commit", "share")
        context.getSharedPreferences("smart_drop_settings", Context.MODE_PRIVATE).edit()
            .putString("method_order", legacy.joinToString(",")).putBoolean("enabled_gesture", true).apply()
        assertEquals(legacy + "input_connection", settings.methods().map { it.id })
        assertEquals(listOf("gesture", "native", "smart"), settings.enabledOrder())
        settings.setEnabled("input_connection", true)
        settings.setOrder(listOf("input_connection") + legacy)
        assertEquals(listOf("input_connection", "gesture", "native", "smart"), DropSettings(context).enabledOrder())
        settings.reset()
    }

    @Test fun controlAliasesAreNotMistakenForDistinctPasteButtons() {
        val paste = PasteControlIdentity(7, "receiver", "paste", 10, 10, 110, 60)
        assertTrue(paste.sameLocation(paste.copy(left = 12, right = 108)))
        assertTrue(paste.sameLocation(paste.copy(top = 12, bottom = 58)))
        assertFalse(paste.sameLocation(paste.copy(left = 111, right = 211)))
        assertFalse(paste.sameLocation(paste.copy(left = 35, right = 135)))
        assertFalse(paste.sameLocation(paste.copy(windowId = 8)))
        assertFalse(paste.sameLocation(paste.copy(packageName = "another")))
        assertFalse(paste.sameLocation(paste.copy(label = "copy")))
        assertFalse(paste.sameLocation(paste.copy(left = 20, right = 20)))
    }

    @Test fun keyboardImageLabelRequiresImageOrClipboardStructureUnlessExplicitPaste() {
        assertFalse(keyboardImageControlEvidence(false, false, false))
        assertTrue(keyboardImageControlEvidence(false, true, false))
        assertTrue(keyboardImageControlEvidence(false, false, true))
        assertTrue(keyboardImageControlEvidence(true, false, false))
    }

    @Test fun directInputSelectionUsesOnlyValidCurrentEvidence() {
        assertEquals(CaretEvidence.COLLAPSED, inputConnectionCaret(0, 0, CaretEvidence.UNKNOWN))
        assertEquals(CaretEvidence.COLLAPSED, inputConnectionCaret(null, null, CaretEvidence.COLLAPSED))
        assertEquals(CaretEvidence.UNKNOWN, inputConnectionCaret(null, null, CaretEvidence.UNKNOWN))
        assertEquals(CaretEvidence.UNKNOWN, inputConnectionCaret(-1, -1, CaretEvidence.EMPTY_HINT))
        assertEquals(CaretEvidence.SELECTED, inputConnectionCaret(0, 4, CaretEvidence.COLLAPSED))
        assertEquals(CaretEvidence.SELECTED, inputConnectionCaret(0, 0, CaretEvidence.SELECTED))
    }

    @Test fun stackLimitDefaultsToTenAndSupportsOneHundredWithoutUiChanges() {
        val items = (0 until 105).map { index ->
            ScreenshotItem("$index", "/original/$index.png", "/thumb/$index.jpg", "image/png", index.toLong())
        }
        assertEquals(10, ScreenshotStackLimit.apply(items, 10).size)
        assertEquals("95", ScreenshotStackLimit.apply(items, 10).first().id)
        assertEquals(100, ScreenshotStackLimit.apply(items, 100).size)
        assertEquals("5", ScreenshotStackLimit.apply(items, 100).first().id)
    }

    @Test fun repositoryPersistsItemsAndOmitsMissingOriginals() {
        val root = java.io.File(context.filesDir, "screenshot-stack")
        val originals = java.io.File(root, "originals").apply { mkdirs() }
        val thumbnails = java.io.File(root, "thumbnails").apply { mkdirs() }
        val original = java.io.File(originals, "kept.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val thumbnail = java.io.File(thumbnails, "kept.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val missing = ScreenshotItem("missing", "/no/such/original.png", "/no/such/thumb.jpg", "image/png", 1)
        root.resolve("items.json").writeText(
            org.json.JSONArray().put(org.json.JSONObject().put("id", "kept").put("original", original.path)
                .put("thumbnail", thumbnail.path).put("mime", "image/png").put("createdAt", 2))
                .put(org.json.JSONObject().put("id", missing.id).put("original", missing.originalPath)
                    .put("thumbnail", missing.thumbnailPath).put("mime", missing.mimeType).put("createdAt", missing.createdAt))
                .toString(),
        )

        val restored = ScreenshotRepository(context).all()
        assertEquals(listOf("kept"), restored.map(ScreenshotItem::id))
        assertEquals(original.path, restored.single().originalPath)
    }

    @Test fun committedSourceIdentitySurvivesProcessRestartBeforeDetectorLedgerUpdate() {
        val root = java.io.File(context.filesDir, "screenshot-stack")
        val original = java.io.File(root, "originals/kept.png").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1)) }
        val thumbnail = java.io.File(root, "thumbnails/kept.jpg").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(2)) }
        val source = Uri.parse("content://media/external/images/media/123")
        root.resolve("items.json").writeText(org.json.JSONArray().put(org.json.JSONObject()
            .put("id", "kept").put("original", original.path).put("thumbnail", thumbnail.path)
            .put("mime", "image/png").put("createdAt", 1).put("sourceUri", source.toString())).toString())
        // No provider for this URI in the unit test: a successful call must NOT reopen the source.
        val restored = ScreenshotRepository(context).add(source, 10)
        assertEquals(listOf("kept"), restored.map(ScreenshotItem::id))
        assertEquals(source.toString(), ScreenshotRepository(context).all().single().sourceUri)
        assertTrue(original.exists())
        assertTrue(thumbnail.exists())
    }

    @Test fun notificationActionsStartPrivateActivityAndHaveDistinctIdentity() {
        val first = Uri.parse("content://media/external/images/media/100")
        val second = Uri.parse("content://media/external/images/media/101")
        val actions = listOf(
            com.redbolt.screenshot.receiver.ScreenshotActionReceiver.ACTION_COPY_DELETE,
            com.redbolt.screenshot.receiver.ScreenshotActionReceiver.ACTION_COPY_SAVE,
            com.redbolt.screenshot.receiver.ScreenshotActionReceiver.ACTION_SHARE_DELETE,
            com.redbolt.screenshot.receiver.ScreenshotActionReceiver.ACTION_SHARE_SAVE,
        )
        val pending = listOf(first, second).flatMap { uri -> actions.map { action ->
            val pi = com.redbolt.screenshot.handler.ScreenshotNotifier.actionPendingIntent(context, uri, action)
            val shadow = org.robolectric.Shadows.shadowOf(pi)
            assertTrue(shadow.isActivity)
            assertEquals(uri, shadow.savedIntent.data)
            assertEquals(action, shadow.savedIntent.action)
            assertEquals(com.redbolt.screenshot.ScreenshotPromptActivity::class.java.name, shadow.savedIntent.component?.className)
            pi
        } }
        assertEquals(8, pending.toSet().size)
        val dismiss = com.redbolt.screenshot.handler.ScreenshotNotifier.actionPendingIntent(context, first,
            com.redbolt.screenshot.receiver.ScreenshotActionReceiver.ACTION_DISMISS)
        assertTrue(org.robolectric.Shadows.shadowOf(dismiss).isBroadcast)
    }

    @Test fun manualThumbnailRemovalRetainsOriginalByDefault() {
        val root = java.io.File(context.filesDir, "screenshot-stack")
        val originals = java.io.File(root, "originals").apply { mkdirs() }
        val thumbnails = java.io.File(root, "thumbnails").apply { mkdirs() }
        val original = java.io.File(originals, "kept.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val thumbnail = java.io.File(thumbnails, "kept.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        root.resolve("items.json").writeText(
            org.json.JSONArray().put(org.json.JSONObject().put("id", "kept").put("original", original.path)
                .put("thumbnail", thumbnail.path).put("mime", "image/png").put("createdAt", 2)).toString(),
        )

        val repository = ScreenshotRepository(context)
        val uriPathBeforeRemoval = ScreenshotItem("kept", original.path, thumbnail.path, "image/png", 2).originalPath
        assertTrue(repository.remove("kept"))
        assertFalse(thumbnail.exists())
        assertTrue(original.exists())
        assertEquals(uriPathBeforeRemoval, original.canonicalPath)
        assertEquals(byteArrayOf(1, 2, 3).toList(), original.readBytes().toList())
    }

    @Test fun diagnosticsFailureCannotChangeInsertionOutcomeOrCauseRetry() {
        val first = FakeMethod("smart", DropOutcome.SUCCESS)
        val second = FakeMethod("clipboard", DropOutcome.COPIED)
        val broken = object : DropDiagnostics {
            override fun record(result: DropResult, targetPackage: String?, usedFallback: Boolean) { error("Disk full") }
        }
        val result = DropPipeline(mapOf(first.id to first, second.id to second), FakeVerifier(DropOutcome.SUCCESS), broken)
            .execute(context, request(), listOf(first.id, second.id))
        assertEquals(DropOutcome.SUCCESS, result.outcome)
        assertEquals(0, second.calls)
    }

    @Test fun customDragRechecksTargetAtReleaseAndCancelsOffTarget() {
        var current: DropTarget? = target
        var highlighted: DropTarget? = null
        val detector = object : TargetDetector {
            override fun targetAt(x: Float, y: Float) = current
        }
        val highlighter = object : TargetHighlighter {
            override fun highlight(target: DropTarget?) { highlighted = target }
            override fun clear() { highlighted = null }
        }
        val controller = CustomTrackingDragController(detector, highlighter)
        controller.begin(request().image, "image/png")
        controller.move(40f, 60f)
        assertEquals(target, highlighted)
        current = null
        val refused = controller.takeRequest()
        assertEquals(null, refused?.target)
        assertFalse(requireNotNull(refused).evidence.safeDestination)
        assertEquals(null, highlighted)
        current = target
        controller.begin(request().image, "image/png")
        controller.move(10f, 20f)
        assertEquals(target, controller.takeRequest()?.target)
        assertEquals(null, controller.takeRequest())
    }

    @Test fun uncertainPasteDispatchDoesNotFallBack() {
        val old = TargetAccessRegistry.active
        val access = object : TargetAccess {
            override fun targetAt(x: Float, y: Float) = this@DropPipelineTest.target
            override fun focusedTarget() = this@DropPipelineTest.target
            override fun pasteImage(target: DropTarget, uri: Uri, mimeType: String) = PasteAttempt(false, 0, "test.receiver", "test")
            override fun currentImageNodeCount(packageName: String): Int? = null
            override fun lastDragTarget(): DropTarget? = null
            override fun clearLastDragTarget() = Unit
        }
        try {
            TargetAccessRegistry.active = access
            val smart = SmartPasteMethod()
            val fallback = FakeMethod("clipboard", DropOutcome.COPIED)
            val result = DropPipeline(mapOf(smart.id to smart, fallback.id to fallback), FakeVerifier(DropOutcome.SUCCESS), RecordingDiagnostics())
                .execute(context, request(), listOf(smart.id, fallback.id))
            assertEquals(DropOutcome.UNCERTAIN, result.outcome)
            assertEquals(0, fallback.calls)
        } finally { TargetAccessRegistry.active = old }
    }

    @Test fun corruptedManifestIsNotTreatedAsEmptyAndOverwritten() {
        val index = java.io.File(context.filesDir, "screenshot-stack/items.json")
        index.parentFile?.mkdirs()
        index.writeText("broken index")
        val repository = ScreenshotRepository(context)
        assertTrue(runCatching { repository.trimToLimit(10) }.isFailure)
        assertEquals("broken index", index.readText())
    }

    @Test fun missingThumbnailDoesNotRemoveOriginalFromStack() {
        val root = java.io.File(context.filesDir, "screenshot-stack")
        val original = java.io.File(root, "originals/kept.png").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }
        val thumbnail = java.io.File(root, "thumbnails/kept.jpg")
        root.resolve("items.json").writeText(org.json.JSONArray().put(org.json.JSONObject()
            .put("id", "kept").put("original", original.path).put("thumbnail", thumbnail.path)
            .put("mime", "image/png").put("createdAt", 2)).toString())
        assertEquals("kept", ScreenshotRepository(context).all().single().id)
        assertTrue(original.exists())
    }

    @Test fun allExperimentalMethodsCanBeToggledAndReorderedIndependently() {
        val settings = DropSettings(context)
        settings.reset()
        val custom = listOf(DropMethodIds.IME, DropMethodIds.GESTURE, DropMethodIds.INPUT_CONNECTION, DropMethodIds.IME_COMMIT, DropMethodIds.SHARE)
        custom.forEach { assertFalse(it in settings.enabledOrder()); settings.setEnabled(it, true) }
        settings.setOrder(custom + DropMethodIds.DEFAULT_ORDER)
        assertEquals(custom + listOf(DropMethodIds.NATIVE, DropMethodIds.SMART), DropSettings(context).enabledOrder())
        custom.forEach { settings.setEnabled(it, false) }
        assertEquals(listOf(DropMethodIds.NATIVE, DropMethodIds.SMART), settings.enabledOrder())
        assertEquals(DropMethodIds.DEFAULT_ORDER.toSet(), DropMethodCatalog().all().keys)
    }

    @Test fun nativeStartsOnlyInLiveGestureWhenRankedFirst() {
        assertTrue(DropMethodIds.shouldStartNative(listOf("native", "smart"), false))
        assertFalse(DropMethodIds.shouldStartNative(listOf("ime", "native", "gesture"), false))
        assertFalse(DropMethodIds.shouldStartNative(listOf("native", "smart"), true))
        assertFalse(DropMethodIds.shouldStartNative(emptyList(), false))
    }

    @Test fun stableFieldIdentitySurvivesKeyboardLayoutButNotOtherWindow() {
        val original = target.copy(viewId = "composer")
        assertFalse("Direct focus must not accept a distant duplicate resource id", sameDropTarget(original, original.copy(top = 400, bottom = 500)))
        assertTrue("A completed unique-resource traversal may accept layout movement", sameDropTarget(original, original.copy(top = 400, bottom = 500), uniqueResourceMatch = true))
        assertTrue(sameDropTarget(original.copy(uniqueId = "editor-1"), original.copy(uniqueId = "editor-1", top = 400, bottom = 500)))
        assertFalse(sameDropTarget(original.copy(uniqueId = "editor-1"), original.copy(uniqueId = "editor-2"), uniqueResourceMatch = true))
        assertFalse(sameDropTarget(original.copy(uniqueId = "editor-1"), original, uniqueResourceMatch = true))
        assertFalse(sameDropTarget(original, original.copy(windowId = 99)))
        assertFalse(sameDropTarget(original, original.copy(viewId = "different")))
        assertFalse(sameDropTarget(original.copy(viewId = null), original.copy(viewId = null, top = 400, bottom = 500)))
    }

    @Test fun explicitlyUndispatchedPasteCanAdvanceToNextMethod() {
        val old = TargetAccessRegistry.active
        val access = object : TargetAccess {
            override fun targetAt(x: Float, y: Float) = this@DropPipelineTest.target
            override fun focusedTarget() = this@DropPipelineTest.target
            override fun pasteImage(target: DropTarget, uri: Uri, mimeType: String) =
                PasteAttempt(false, 0, "test.receiver", "test", dispatched = false, fallbackAllowed = true,
                    reason = "ACTION_PASTE unavailable; editor still valid")
            override fun currentImageNodeCount(packageName: String): Int? = null
            override fun lastDragTarget(): DropTarget? = null
            override fun clearLastDragTarget() = Unit
        }
        try {
            TargetAccessRegistry.active = access
            val smart = SmartPasteMethod()
            val fallback = FakeMethod("gesture", DropOutcome.COPIED)
            val result = DropPipeline(mapOf(smart.id to smart, fallback.id to fallback),
                FakeVerifier(DropOutcome.SUCCESS), RecordingDiagnostics())
                .execute(context, request(), listOf(smart.id, fallback.id))
            assertEquals(DropOutcome.COPIED, result.outcome)
            assertEquals(1, fallback.calls)
        } finally { TargetAccessRegistry.active = old }
    }

    @Test fun screenshotClassifierUsesNameOrScreenshotDirectoryNotArbitraryPhotos() {
        assertTrue(com.redbolt.screenshot.handler.ScreenshotActions.isScreenshot("Screenshot_2026.png", "Pictures/"))
        assertTrue(com.redbolt.screenshot.handler.ScreenshotActions.isScreenshot("photo.png", "DCIM/Screenshots/"))
        assertFalse(com.redbolt.screenshot.handler.ScreenshotActions.isScreenshot("IMG_1234.jpg", "DCIM/Camera/"))
    }

    @Test fun chooserReturnOrEmptyCallbackDoesNotConfirmShareTarget() {
        val intent = android.content.Intent()
        assertFalse(com.redbolt.screenshot.receiver.shareTargetSelected(intent))
        intent.putExtra(android.content.Intent.EXTRA_CHOSEN_COMPONENT, android.content.ComponentName("test.receiver", "test.receiver.Activity"))
        assertTrue(com.redbolt.screenshot.receiver.shareTargetSelected(intent))
    }

    @Test fun smartClipboardWithoutDispatchIsCopiedAndCannotRetry() {
        val old = TargetAccessRegistry.active
        val access = object : TargetAccess {
            override fun targetAt(x: Float, y: Float) = this@DropPipelineTest.target
            override fun focusedTarget() = this@DropPipelineTest.target
            override fun pasteImage(target: DropTarget, uri: Uri, mimeType: String) =
                PasteAttempt(false, 0, "test.receiver", "test", dispatched = false)
            override fun currentImageNodeCount(packageName: String): Int? = null
            override fun lastDragTarget(): DropTarget? = null
            override fun clearLastDragTarget() = Unit
        }
        try {
            TargetAccessRegistry.active = access
            val smart = SmartPasteMethod()
            val fallback = FakeMethod("clipboard", DropOutcome.COPIED)
            val result = DropPipeline(mapOf(smart.id to smart, fallback.id to fallback),
                FakeVerifier(DropOutcome.SUCCESS), RecordingDiagnostics())
                .execute(context, request(), listOf(smart.id, fallback.id))
            assertEquals(DropOutcome.COPIED, result.outcome)
            assertEquals(0, fallback.calls)
        } finally { TargetAccessRegistry.active = old }
    }

    @Test fun overlayPreferencesAreIndependentAndPersist() {
        val preferences = com.redbolt.screenshot.handler.ScreenshotPreferences(context)
        context.getSharedPreferences("bolt_screenshot_prefs", Context.MODE_PRIVATE).edit()
            .remove("stack_always_visible").remove("stack_expand_on_capture").remove("floating_prompt_enabled").commit()
        assertFalse(preferences.alwaysShowStack)
        assertTrue(preferences.expandStackOnCapture)
        assertTrue(preferences.floatingPromptEnabled)
        preferences.alwaysShowStack = true
        preferences.expandStackOnCapture = false
        preferences.floatingPromptEnabled = false
        preferences.targetDetectionMode = "hit"
        preferences.stackDismissed = true
        val reloaded = com.redbolt.screenshot.handler.ScreenshotPreferences(context)
        assertTrue(reloaded.alwaysShowStack)
        assertFalse(reloaded.expandStackOnCapture)
        assertFalse(reloaded.floatingPromptEnabled)
        assertEquals("hit", reloaded.targetDetectionMode)
        assertTrue(reloaded.stackDismissed)
        reloaded.stackDismissed = false
        assertFalse(preferences.stackDismissed)
    }

    @Test fun unknownOrSelectedDraftCannotBeAutomaticallyReplaced() {
        assertTrue(safeCaret(0, 0, false))
        assertTrue(safeCaret(7, 7, false))
        assertTrue(safeCaret(-1, -1, true))
        assertFalse(safeCaret(-1, -1, false))
        assertFalse(safeCaret(2, 7, false))
        assertFalse(safeCaret(-1, 0, true))
        assertTrue(isPasswordInputType(android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD))
        assertTrue(isPasswordInputType(android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD))
        assertFalse(isPasswordInputType(android.text.InputType.TYPE_CLASS_TEXT))
    }

    @Test fun legacyNotificationHandledStateDoesNotProveStackCapture() {
        val prefs = com.redbolt.screenshot.handler.ScreenshotPreferences(context)
        val uri = "content://test/" + java.util.UUID.randomUUID()
        prefs.markSaved(uri)
        assertTrue(prefs.isSaved(uri))
        assertFalse(prefs.isStackCaptured(uri))
        prefs.markStackCaptured(uri)
        assertTrue(com.redbolt.screenshot.handler.ScreenshotPreferences(context).isStackCaptured(uri))
    }

    @Test fun unchangedKeyboardChipCannotBeMistakenForNewClipboardImage() {
        assertFalse(freshKeyboardChip(inOriginalBaseline = true, priorDisappeared = false))
        assertTrue(freshKeyboardChip(inOriginalBaseline = false, priorDisappeared = false))
        assertTrue(freshKeyboardChip(inOriginalBaseline = true, priorDisappeared = true))
        assertTrue(freshKeyboardChip(inOriginalBaseline = true, priorDisappeared = false, refreshedControl = true))
    }

    @Test fun virtualEditorRequiresActualEditingEvidence() {
        val setText = android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT
        assertTrue(editorActionEvidence(false, "android.view.View", true, true, false, setOf(setText)))
        assertTrue(editorActionEvidence(false, "android.view.View", false, true, true, emptySet()))
        assertFalse(editorActionEvidence(false, "android.widget.Button", true, true, false, emptySet()))
        assertFalse(editorActionEvidence(false, "android.view.View", true, false, false, emptySet()))
    }

    @Test fun controlLabelsMustMatchExactlyAndSupportRussian() {
        val labels = setOf("paste", "вставить", "изображение", "скриншот")
        assertEquals("paste", knownControlLabel(" Paste ", labels))
        assertEquals("изображение", knownControlLabel("ИЗОБРАЖЕНИЕ", labels))
        assertEquals("скриншот", knownControlLabel("Скриншот", labels))
        assertEquals(null, knownControlLabel("Tap to paste someone else's message", labels))
    }

    @Test fun unknownCaretIsMethodSpecificAndSelectedTextAlwaysBlocks() {
        val unknown = caretEvidence(-1, -1, false)
        assertEquals(CaretEvidence.UNKNOWN, unknown)
        assertFalse(methodAllowsCaret(DropMethodIds.SMART, unknown))
        assertTrue(methodAllowsCaret(DropMethodIds.SMART, unknown, true))
        assertFalse(methodAllowsCaret(DropMethodIds.IME, unknown))
        assertTrue(methodAllowsCaret(DropMethodIds.IME, unknown, true))
        assertTrue(methodAllowsCaret(DropMethodIds.GESTURE, unknown, true))
        for (id in DropMethodIds.TARGET_METHODS)
            assertFalse(methodAllowsCaret(id, caretEvidence(1, 3, false), true))
    }

    @Test fun unresolvedForegroundDragNeverCopiesOrSharesWithoutEvidence() {
        val clipboard = FakeMethod("clipboard", DropOutcome.COPIED, false)
        val share = FakeMethod("share", DropOutcome.SHARE_STARTED, false)
        val unresolved = request(null).copy(evidence = DropEvidence("drag", 50f, 60f, "test.receiver", 1,
            "No editor exposed", safeDestination = true, allowIndependent = false))
        val result = DropPipeline(mapOf(clipboard.id to clipboard, share.id to share), FakeVerifier(DropOutcome.SUCCESS), RecordingDiagnostics())
            .execute(context, unresolved, listOf("share", "clipboard"))
        assertEquals(DropOutcome.UNSUPPORTED, result.outcome)
        assertEquals(0, clipboard.calls)
        assertEquals(0, share.calls)
    }

    @Test fun explicitInsertWithoutServiceStillRunsIndependentConfiguredFallback() {
        val old = TargetAccessRegistry.active
        TargetAccessRegistry.active = null
        try {
            val clipboard = FakeMethod("clipboard", DropOutcome.COPIED, false)
            val diagnostics = RecordingDiagnostics()
            val result = DropPipeline(mapOf("smart" to SmartPasteMethod(), "ime" to KeyboardInsertMethod(), "clipboard" to clipboard),
                FakeVerifier(DropOutcome.SUCCESS), diagnostics).execute(context, request(null), listOf("smart", "ime", "clipboard"))
            assertEquals(DropOutcome.COPIED, result.outcome)
            assertEquals(listOf("smart", "ime", "clipboard"), diagnostics.results.map { it.first.methodId })
            assertEquals(1, clipboard.calls)
        } finally { TargetAccessRegistry.active = old }
    }

    @Test fun feedbackTimeoutAndHintsPersistIndependently() {
        val prefs = com.redbolt.screenshot.handler.ScreenshotPreferences(context)
        assertTrue(prefs.showUsageHints)
        prefs.showUsageHints = false
        assertFalse(com.redbolt.screenshot.handler.ScreenshotPreferences(context).showUsageHints)
        assertEquals(3_000L, com.redbolt.screenshot.overlay.feedbackKind(DropOutcome.SUCCESS).timeoutMs)
        assertEquals(10_000L, com.redbolt.screenshot.overlay.feedbackKind(DropOutcome.UNCERTAIN).timeoutMs)
        assertEquals(null, com.redbolt.screenshot.overlay.FeedbackKind.PROGRESS.timeoutMs)
        prefs.showUsageHints = true
    }

    @Test fun captureExportsOnlyStructuralMetadataAndBoundedSession() {
        val diagnostics = FileDropDiagnostics(context)
        diagnostics.clear()
        diagnostics.startCapture()
        val secret = "content://private/screenshot/secret"
        val req = request(null).copy(image = Uri.parse(secret))
        repeat(5) { diagnostics.beginAttempt(req.copy(attemptId = "attempt-$it"), listOf("smart", "clipboard")) }
        assertFalse(diagnostics.captureActive())
        val json = diagnostics.report()
        assertTrue(json.contains("attempt-4"))
        assertTrue(json.contains("enabledOrder"))
        diagnostics.recordAttempt(DropResult(DropOutcome.UNSUPPORTED, "No accessible Paste menu", "gesture"),
            req.copy(attemptId = "attempt-4"), true)
        assertTrue(diagnostics.report().contains("captureAfterMethod"))
        diagnostics.recordAttempt(DropResult(DropOutcome.UNSUPPORTED, "No accessible Paste menu", "gesture"),
            req.copy(attemptId = "not-captured"), false)
        val entries = org.json.JSONObject(diagnostics.report()).getJSONArray("events")
        assertFalse(entries.getJSONObject(entries.length() - 1).has("captureAfterMethod"))
        assertFalse(json.contains(secret))
        assertEquals(null, sanitizedIdentifier(secret))
        assertEquals(null, sanitizedIdentifier("/private/path"))
        assertEquals("com.example:id/editor", sanitizedIdentifier("com.example:id/editor"))
        diagnostics.clear()
    }

    private fun request(target: DropTarget? = this.target) = DropRequest(Uri.parse("content://test/image"), "image/png", target)

    private class FakeMethod(override val id: String, private val outcome: DropOutcome, override val requiresTarget: Boolean = true) : DropMethod {
        var calls = 0
        override fun execute(context: Context, request: DropRequest): DropResult {
            calls++
            return DropResult(outcome, "test", id)
        }
    }

    private class FakeVerifier(private val outcome: DropOutcome) : ResultVerifier {
        var calls = 0
        override fun verify(context: Context, request: DropRequest, methodId: String, startedAtMs: Long): DropResult {
            calls++
            return DropResult(outcome, "test verifier", methodId)
        }
    }

    private class RecordingDiagnostics : DropDiagnostics {
        val results = mutableListOf<Triple<DropResult, String?, Boolean>>()
        override fun record(result: DropResult, targetPackage: String?, usedFallback: Boolean) {
            results += Triple(result, targetPackage, usedFallback)
        }
    }
}
