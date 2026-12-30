package com.redbolt.screenshot.drop

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

private fun missingAccessibility(context: Context): String =
    if (com.redbolt.screenshot.accessibility.DropAccessibilityService.isEnabled(context))
        "Smart Drop accessibility is enabled in Android but not connected"
    else "Smart Drop accessibility is disabled in Android"

class SmartPasteMethod : DropMethod {
    override val id = DropMethodIds.SMART
    override fun execute(context: Context, request: DropRequest): DropResult {
        val expected = request.target ?: return DropResult(DropOutcome.UNSUPPORTED, "No verified drop target", id)
        val access = TargetAccessRegistry.active
            ?: return DropResult(DropOutcome.UNSUPPORTED, missingAccessibility(context), id)
        val attempt = access.pasteImage(expected, request.image, request.mimeType)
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
    override fun execute(context: Context, request: DropRequest): DropResult =
        DropResult(DropOutcome.UNSUPPORTED, "Native drag must start from a thumbnail gesture", id)
}

/** Image chip from a supported, visible input method, never a blind tap. */
class KeyboardInsertMethod : DropMethod {
    override val id = DropMethodIds.IME
    override fun execute(context: Context, request: DropRequest): DropResult {
        val target = request.target ?: return DropResult(DropOutcome.UNSUPPORTED, "No verified keyboard target", id)
        return TargetAccessRegistry.active?.alternativePaste(target, request.image, request.mimeType, id)
            ?: DropResult(DropOutcome.UNSUPPORTED, missingAccessibility(context), id)
    }
}

class GesturePasteMethod : DropMethod {
    override val id = DropMethodIds.GESTURE
    override fun execute(context: Context, request: DropRequest): DropResult {
        val target = request.target ?: return DropResult(DropOutcome.UNSUPPORTED, "No verified gesture target", id)
        return TargetAccessRegistry.active?.alternativePaste(target, request.image, request.mimeType, id)
            ?: DropResult(DropOutcome.UNSUPPORTED, missingAccessibility(context), id)
    }
}

class ImeCommitMethod : DropMethod {
    override val id = DropMethodIds.IME_COMMIT
    override fun execute(context: Context, request: DropRequest): DropResult {
        val target = request.target ?: return DropResult(DropOutcome.UNSUPPORTED, "No verified input connection target", id)
        return TargetAccessRegistry.active?.alternativePaste(target, request.image, request.mimeType, id)
            ?: DropResult(DropOutcome.UNSUPPORTED, missingAccessibility(context), id)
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
        NativeDropMethod(), SmartPasteMethod(), KeyboardInsertMethod(), GesturePasteMethod(), ImeCommitMethod(), ShareImageMethod(), ClipboardOnlyMethod(),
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
    runCatching { record(result, targetPackage, usedFallback) }
}

class FileDropDiagnostics(context: Context) : DropDiagnostics {
    private val file = android.util.AtomicFile(java.io.File(context.applicationContext.filesDir, "drop-diagnostics.json"))
    private val lock = locks.computeIfAbsent(file.baseFile.absolutePath) { Any() }

    override fun record(result: DropResult, targetPackage: String?, usedFallback: Boolean) = synchronized(lock) {
        val now = System.currentTimeMillis()
        val entries = read().toMutableList()
        entries += JSONObject().put("at", now).put("method", result.methodId).put("outcome", result.outcome.name)
            .put("reason", result.reason.take(160)).put("elapsedMs", result.elapsedMs)
            .put("targetPackage", targetPackage).put("fallback", usedFallback)
        write(entries.takeLast(MAX_ENTRIES))
    }

    fun clear() = synchronized(lock) { file.delete() }

    fun recentDescriptions(limit: Int = 20): List<String> = synchronized(lock) {
        read().takeLast(limit.coerceIn(1, MAX_ENTRIES)).asReversed().map { entry ->
            val target = entry.optString("targetPackage").takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()
            val fallback = if (entry.optBoolean("fallback")) " · fallback" else ""
            "${entry.optString("method").uppercase()} · ${entry.optString("outcome")} · ${entry.optLong("elapsedMs")} ms$target$fallback · ${entry.optString("reason")}"
        }
    }

    private fun read(): List<JSONObject> = runCatching {
        val array = JSONArray(file.readFully().toString(Charsets.UTF_8))
        val now = System.currentTimeMillis()
        (0 until array.length()).mapNotNull(array::optJSONObject)
            .filter { now - it.optLong("at", 0) in 0..RETENTION_MS }.takeLast(MAX_ENTRIES)
    }.getOrDefault(emptyList())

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
        private const val MAX_ENTRIES = 100
        private const val RETENTION_MS = 7L * 24L * 60L * 60L * 1000L
    }
}
