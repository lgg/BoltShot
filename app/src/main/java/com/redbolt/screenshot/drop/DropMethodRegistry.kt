package com.redbolt.screenshot.drop

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

class SmartPasteMethod : DropMethod {
    override val id = DropMethodIds.SMART
    override fun execute(context: Context, request: DropRequest): DropResult {
        val expected = request.target ?: return DropResult(DropOutcome.UNSUPPORTED, "No verified drop target", id)
        val access = TargetAccessRegistry.active
            ?: return DropResult(DropOutcome.UNSUPPORTED, "Accessibility target service is unavailable", id)
        val current = access.focusedTarget()
            ?: return DropResult(DropOutcome.UNSUPPORTED, "Enable BoltShot target detection and focus an editable image field", id)
        if (!sameTarget(expected, current)) return DropResult(DropOutcome.UNCERTAIN, "Focused target changed during drag", id)
        val attempt = access.pasteImage(current, request.image, request.mimeType)
            ?: return DropResult(DropOutcome.UNSUPPORTED, "Accessibility target service is unavailable", id)
        if (!attempt.dispatched) return DropResult(DropOutcome.COPIED, "Image copied; paste action unavailable or target changed. Paste manually if desired.", id)
        if (!attempt.accepted) return DropResult(DropOutcome.UNCERTAIN, "Paste was dispatched but Android reported failure; no retry is safe", id)
        DropVerificationState.set(attempt.targetPackage, attempt.imageNodeCountBefore)
        return DropResult(DropOutcome.SUCCESS, "Paste action dispatched; awaiting attachment UI verification", id)
    }

    private fun sameTarget(a: DropTarget, b: DropTarget): Boolean =
        a.editable && b.editable && b.focused && a.windowId == b.windowId && a.viewId == b.viewId &&
            a.packageName == b.packageName && a.left == b.left && a.top == b.top && a.right == b.right && a.bottom == b.bottom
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

class KeyboardInsertMethod : DropMethod {
    override val id = DropMethodIds.IME
    override fun execute(context: Context, request: DropRequest): DropResult =
        DropResult(DropOutcome.UNSUPPORTED, "No image-capable BoltShot IME is installed; enable an IME only when one is provided", id)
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
        NativeDropMethod(), SmartPasteMethod(), KeyboardInsertMethod(), ClipboardOnlyMethod(),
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
