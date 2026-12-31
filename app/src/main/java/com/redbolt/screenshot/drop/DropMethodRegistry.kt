package com.redbolt.screenshot.drop

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.update

private fun missingAccessibility(context: Context): String =
    com.redbolt.screenshot.accessibility.DropAccessibilityService.readiness(context)

class SmartPasteMethod : DropMethod {
    override val id = DropMethodIds.SMART
    override val handlesMissingTarget = true
    override fun execute(context: Context, request: DropRequest): DropResult {
        val access = TargetAccessRegistry.active
            ?: return DropResult(DropOutcome.UNSUPPORTED, missingAccessibility(context), id)
        val expected = request.target ?: return DropResult(DropOutcome.UNSUPPORTED, "No verified editor for Smart Paste", id)
        val attempt = access.pasteImage(request.copy(target = expected))
            ?: return DropResult(DropOutcome.UNSUPPORTED, "Target service timed out before paste could run", id)
        if (!attempt.dispatched) {
            val reason = attempt.reason ?: "Image copied; paste action unavailable or target changed. Paste manually if desired."
            val outcome = if (attempt.fallbackAllowed) DropOutcome.UNSUPPORTED else if (attempt.copied) DropOutcome.COPIED else DropOutcome.CANCELLED
            return DropResult(outcome, reason, id)
        }
        if (!attempt.accepted) return DropResult(DropOutcome.UNCERTAIN, attempt.reason ?: "Paste was dispatched but Android reported failure; no retry is safe", id)
        DropVerificationState.set(attempt.targetPackage, attempt.imageNodeCountBefore)
        return DropResult(DropOutcome.SUCCESS, "Paste action dispatched; awaiting attachment UI verification", id)
    }
}

class ClipboardOnlyMethod : DropMethod {
    override val id = DropMethodIds.CLIPBOARD
    override val requiresTarget = false
    override fun execute(context: Context, request: DropRequest): DropResult {
        if (!request.mimeType.startsWith("image/")) return DropResult(DropOutcome.UNSUPPORTED, "Only image clipboard content is supported", id)
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return DropResult(DropOutcome.FAILED, "Android clipboard service unavailable", id)
        ScreenshotRepository(context).protectUri(request.image)
        clipboard.setPrimaryClip(ClipData.newUri(context.contentResolver, "Screenshot", request.image))
        return DropResult(DropOutcome.COPIED, "Image copied; paste it manually. Copying is not attachment success.", id)
    }
}

class NativeDropMethod : DropMethod {
    override val id = DropMethodIds.NATIVE
    override val requiresTarget = false
    override fun execute(context: Context, request: DropRequest): DropResult =
        DropResult(DropOutcome.UNSUPPORTED, "Native drag must start from a thumbnail gesture", id)
}

/** Image chip from a supported, visible input method, never a blind tap. */
class KeyboardInsertMethod : DropMethod {
    override val id = DropMethodIds.IME
    override val handlesMissingTarget = true
    override fun execute(context: Context, request: DropRequest): DropResult {
        val access = TargetAccessRegistry.active
            ?: return DropResult(DropOutcome.UNSUPPORTED, missingAccessibility(context), id)
        val target = request.target ?: return DropResult(DropOutcome.UNSUPPORTED, "No verified keyboard target", id)
        return access.alternativePaste(request.copy(target = target), id)
    }
}

class GesturePasteMethod : DropMethod {
    override val id = DropMethodIds.GESTURE
    override val handlesMissingTarget = true
    override fun execute(context: Context, request: DropRequest): DropResult {
        val access = TargetAccessRegistry.active
            ?: return DropResult(DropOutcome.UNSUPPORTED, missingAccessibility(context), id)
        val target = request.target ?: return DropResult(DropOutcome.UNSUPPORTED, "No verified gesture target", id)
        return access.alternativePaste(request.copy(target = target), id)
    }
}

/** Direct editor context action (Android 13+); independent of menu-node detection or selected keyboard. */
class InputConnectionPasteMethod : DropMethod {
    override val id = DropMethodIds.INPUT_CONNECTION
    override val handlesMissingTarget = true
    override fun execute(context: Context, request: DropRequest): DropResult =
        TargetAccessRegistry.active?.inputConnectionPaste(request)
            ?: DropResult(DropOutcome.UNSUPPORTED, missingAccessibility(context), id)
}

class ImeCommitMethod : DropMethod {
    override val id = DropMethodIds.IME_COMMIT
    override val handlesMissingTarget = true
    override fun execute(context: Context, request: DropRequest): DropResult {
        val access = TargetAccessRegistry.active
        val target = request.target
        if (access != null && target != null) return access.alternativePaste(request, id)
        if (request.evidence.action == "insert")
            return com.redbolt.screenshot.ime.BoltShotImageKeyboard.commitExplicitRequest(
                request.evidence.packageName, request.image, request.mimeType)
        return DropResult(DropOutcome.UNSUPPORTED, "Keyboard commit needs a verified drop target or explicit INSERT", id)
    }
}

class ShareImageMethod : DropMethod {
    override val id = DropMethodIds.SHARE
    override val requiresTarget = false
    override fun execute(context: Context, request: DropRequest): DropResult {
        if (!request.mimeType.startsWith("image/")) return DropResult(DropOutcome.UNSUPPORTED, "Not an image", id)
        ScreenshotRepository(context).protectUri(request.image)
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = request.mimeType
            putExtra(android.content.Intent.EXTRA_STREAM, request.image)
            clipData = ClipData.newUri(context.contentResolver, "BoltShot screenshot", request.image)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = android.content.Intent.createChooser(intent, null).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(chooser)
            DropResult(DropOutcome.SHARE_STARTED, "Share chooser requested; select a recipient. Attachment is not verified.", id)
        } catch (_: android.content.ActivityNotFoundException) {
            DropResult(DropOutcome.UNSUPPORTED, "No compatible Android share chooser", id)
        }
    }
}

class AccessibilityResultVerifier : ResultVerifier {
    override fun verify(context: Context, request: DropRequest, methodId: String, startedAtMs: Long): DropResult {
        val target = request.target ?: return DropResult(DropOutcome.UNCERTAIN, "Target was not retained for verification", methodId)
        val packageName = target.packageName
            ?: return DropResult(DropOutcome.UNCERTAIN, "Target package was not retained for verification", methodId)
        val before = DropVerificationState.get(packageName)
            ?: return DropResult(DropOutcome.UNCERTAIN, "No pre-insertion accessibility snapshot", methodId)
        val deadline = SystemClock.elapsedRealtime() + VERIFY_TIMEOUT_MS
        var after: Int? = null
        while (SystemClock.elapsedRealtime() < deadline) {
            after = TargetAccessRegistry.active?.currentImageNodeCount(packageName)
            if (after != null && after > before) {
                DropVerificationState.remove(packageName)
                return DropResult(DropOutcome.UNCERTAIN, "Receiving app exposed a new image node, but the attachment identity is unverified; screenshot retained", methodId, SystemClock.elapsedRealtime() - startedAtMs)
            }
            try { Thread.sleep(100) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                DropVerificationState.remove(packageName)
                return DropResult(DropOutcome.UNCERTAIN, "Verification wait interrupted", methodId)
            }
        }
        DropVerificationState.remove(packageName)
        return DropResult(
            DropOutcome.UNCERTAIN,
            if (after == null) "Receiving UI could not be inspected" else "No new image node was observable; screenshot retained",
            methodId,
            SystemClock.elapsedRealtime() - startedAtMs,
        )
    }

    companion object { private const val VERIFY_TIMEOUT_MS = 1_200L }
}

object DropVerificationState {
    private val baseline = ConcurrentHashMap<String, Int>()
    fun set(packageName: String, count: Int) { baseline[packageName] = count }
    fun setIfAbsent(packageName: String, count: Int) { baseline.putIfAbsent(packageName, count) }
    fun get(packageName: String?): Int? = packageName?.let(baseline::get)
    fun remove(packageName: String?) { packageName?.let(baseline::remove) }
    fun clearAll() = baseline.clear()
}

class DropMethodCatalog {
    private val methods: Map<String, DropMethod> = listOf(
        NativeDropMethod(), SmartPasteMethod(), KeyboardInsertMethod(), GesturePasteMethod(), InputConnectionPasteMethod(), ImeCommitMethod(), ShareImageMethod(), ClipboardOnlyMethod(),
    ).associateBy(DropMethod::id)
    fun get(id: String): DropMethod? = methods[id]
    fun all(): Map<String, DropMethod> = methods
}

object DropPipelineProvider {
    fun create(diagnostics: DropDiagnostics): DropPipeline =
        DropPipeline(DropMethodCatalog().all(), AccessibilityResultVerifier(), diagnostics)

    fun verifyNative(context: Context, request: DropRequest, startedAtMs: Long): DropResult =
        AccessibilityResultVerifier().verify(context, request, DropMethodIds.NATIVE, startedAtMs)
}

/** Diagnostics are best-effort; a full disk must never change a drop outcome. */
fun DropDiagnostics.recordSafely(result: DropResult, targetPackage: String?, usedFallback: Boolean) {
    runCatching { record(result, targetPackage, usedFallback) }.onFailure { FileDropDiagnostics.reportFailure(it) }
}
fun DropDiagnostics.recordAttemptSafely(result: DropResult, request: DropRequest, usedFallback: Boolean) {
    runCatching { recordAttempt(result, request, usedFallback) }.onFailure { FileDropDiagnostics.reportFailure(it) }
}

/** Local, bounded diagnostic history. No image URI, payload or editor text is serialized. */
class FileDropDiagnostics(context: Context) : DropDiagnostics {
    private val app = context.applicationContext
    private val file = android.util.AtomicFile(java.io.File(app.filesDir, "drop-diagnostics.json"))
    private val lock = locks.computeIfAbsent(file.baseFile.absolutePath) { Any() }

    override fun record(result: DropResult, targetPackage: String?, usedFallback: Boolean) {
        append(entry(result, targetPackage, usedFallback))
    }

    override fun recordAttempt(result: DropResult, request: DropRequest, usedFallback: Boolean) {
        val report = entry(result, request.target?.packageName ?: request.evidence.packageName, usedFallback)
            .put("attempt", request.attemptId).put("action", request.evidence.action)
            .put("phase", when (result.outcome) {
                DropOutcome.UNSUPPORTED, DropOutcome.FAILED -> "no_insertion_dispatched"
                DropOutcome.CANCELLED -> "cancelled"
                DropOutcome.COPIED -> "clipboard_only"
                DropOutcome.SHARE_STARTED -> "chooser_requested"
                else -> "dispatched_or_uncertain"
            })
        if (result.methodId in DropMethodIds.TARGET_METHODS && capturedAttempt(request.attemptId)) {
            val tree = runCatching { TargetAccessRegistry.active?.captureDiagnostics(request) }
                .onFailure { reportFailure(it) }.getOrNull()
            report.put("captureAfterMethod", tree ?: JSONObject().put("unavailable", "Service disconnected or tree unavailable"))
        }
        append(report)
    }

    override fun beginAttempt(request: DropRequest, enabledOrder: List<String>) {
        val e = request.evidence
        val report = entry(DropResult(DropOutcome.UNSUPPORTED, e.reason, "request"), e.packageName, false)
            .put("attempt", request.attemptId).put("action", e.action)
            .put("phase", "request").put("enabledOrder", JSONArray(enabledOrder))
            .put("disabledMethods", JSONArray(DropMethodIds.DEFAULT_ORDER.filterNot { it in enabledOrder }))
            .put("windowId", e.windowId).put("releaseX", e.x?.toDouble()).put("releaseY", e.y?.toDouble())
            .put("safeDestination", e.safeDestination)
            .put("inputSessionCaptured", e.inputSessionGeneration != null)
            .put("service", com.redbolt.screenshot.accessibility.DropAccessibilityService.readiness(app))
            .put("keyboard", sanitizedIdentifier(android.provider.Settings.Secure.getString(app.contentResolver,
                android.provider.Settings.Secure.DEFAULT_INPUT_METHOD)))
        val target = request.target
        if (target != null) report.put("target", JSONObject().put("windowId", target.windowId)
            .put("bounds", JSONArray(listOf(target.left, target.top, target.right, target.bottom)))
            .put("focused", target.focused).put("viewId", sanitizedIdentifier(target.viewId)))
        if (e.action in setOf("drag", "insert", "native") && claimCapture(request.attemptId)) {
            val tree = runCatching { TargetAccessRegistry.active?.captureDiagnostics(request) }
                .onFailure { reportFailure(it) }.getOrNull()
            report.put("capture", tree ?: JSONObject().put("unavailable", "Service disconnected or tree unavailable"))
        }
        append(report)
    }

    private fun entry(result: DropResult, targetPackage: String?, usedFallback: Boolean) =
        JSONObject().put("at", System.currentTimeMillis()).put("method", result.methodId)
            .put("outcome", result.outcome.name).put("reason", result.reason.take(240))
            .put("elapsedMs", result.elapsedMs).put("targetPackage", sanitizedIdentifier(targetPackage)).put("fallback", usedFallback)

    private fun append(entry: JSONObject) = synchronized(lock) {
        val entries = (read() + entry).takeLast(MAX_ENTRIES).toMutableList()
        while (entries.size > 1 && entries.sumOf { it.toString().length } > MAX_REPORT_CHARS) entries.removeAt(0)
        write(entries)
        changes.update { it + 1 }
    }

    fun clear() = synchronized(lock) { file.delete(); error.value = null; stopCapture(); changes.update { it + 1 } }

    fun recentDescriptions(limit: Int = 100): List<String> = synchronized(lock) {
        read().takeLast(limit.coerceIn(1, MAX_ENTRIES)).asReversed().map { entry ->
            val at = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date(entry.optLong("at")))
            val target = entry.optString("targetPackage").takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()
            val fallback = if (entry.optBoolean("fallback")) " · next method" else ""
            val action = entry.optString("action").takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()
            val attempt = entry.optString("attempt").takeIf(String::isNotBlank)?.let { " · #${it.take(8)}" }.orEmpty()
            "$at$action$attempt · ${entry.optString("method").uppercase()} · ${entry.optString("outcome")} · ${entry.optLong("elapsedMs")} ms$target$fallback\n${entry.optString("reason")}"
        }
    }

    fun report(): String = synchronized(lock) {
        JSONObject().put("schema", 3).put("generatedAt", System.currentTimeMillis())
            .put("appVersion", app.packageManager.getPackageInfo(app.packageName, 0).versionName)
            .put("androidSdk", android.os.Build.VERSION.SDK_INT)
            .put("service", com.redbolt.screenshot.accessibility.DropAccessibilityService.readiness(app))
            .put("captureActive", captureActive()).put("storageError", error.value)
            .put("events", JSONArray(read())).toString(2)
    }

    fun startCapture() = synchronized(captureLock) {
        captureUntil = SystemClock.elapsedRealtime() + 5 * 60_000L
        remaining = 5
        capturedAttempts.clear()
        changes.update { it + 1 }
    }
    fun stopCapture() = synchronized(captureLock) { captureUntil = 0; remaining = 0; capturedAttempts.clear(); changes.update { it + 1 } }
    fun captureActive(): Boolean = synchronized(captureLock) { remaining > 0 && SystemClock.elapsedRealtime() < captureUntil }
    private fun claimCapture(attemptId: String): Boolean = synchronized(captureLock) {
        if (!captureActive()) false else {
            remaining--
            capturedAttempts.add(attemptId)
            changes.update { it + 1 }
            true
        }
    }
    private fun capturedAttempt(attemptId: String): Boolean = synchronized(captureLock) {
        SystemClock.elapsedRealtime() < captureUntil && attemptId in capturedAttempts
    }

    private fun read(): List<JSONObject> {
        if (!file.baseFile.exists() && !java.io.File(file.baseFile.path + ".bak").exists()) return emptyList()
        return try {
            val array = JSONArray(file.readFully().toString(Charsets.UTF_8))
            val now = System.currentTimeMillis()
            (0 until array.length()).mapNotNull(array::optJSONObject)
                .filter { now - it.optLong("at", 0) in 0..RETENTION_MS }.takeLast(MAX_ENTRIES)
        } catch (e: Exception) { reportFailure(e); emptyList() }
    }

    private fun write(entries: List<JSONObject>) {
        val stream = file.startWrite()
        try {
            stream.write(JSONArray(entries).toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    companion object {
        private val locks = ConcurrentHashMap<String, Any>()
        val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)
        val error = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
        private val captureLock = Any()
        private var captureUntil = 0L
        private var remaining = 0
        private val capturedAttempts = mutableSetOf<String>()
        private const val MAX_ENTRIES = 100
        private const val MAX_REPORT_CHARS = 650_000
        private const val RETENTION_MS = 7L * 24L * 60L * 60L * 1000L
        fun reportFailure(e: Throwable) { error.value = "Diagnostic storage failed: ${e.javaClass.simpleName}" }
    }
}

/** Only framework-shaped identifiers, never free-form labels or unique IDs. */
fun sanitizedIdentifier(value: String?): String? =
    value?.takeIf { it.length in 1..160 && (
        it.matches(Regex("[A-Za-z0-9_$]+(\\.[A-Za-z0-9_$]+)+")) ||
        it.matches(Regex("[A-Za-z0-9_.]+:id/[A-Za-z0-9_]+")) ||
        it.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+/[A-Za-z0-9_.$]+"))
    ) }
