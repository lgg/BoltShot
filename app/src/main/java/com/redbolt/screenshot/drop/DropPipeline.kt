package com.redbolt.screenshot.drop

import android.content.Context
import android.os.SystemClock

/** Executes configured methods once, stopping on ambiguous outcomes to prevent duplicate drops. */
class DropPipeline(
    private val methods: Map<String, DropMethod>,
    private val verifier: ResultVerifier,
    private val diagnostics: DropDiagnostics,
) {
    fun execute(context: Context, request: DropRequest, enabledOrder: List<String>): DropResult {
        if (enabledOrder.isEmpty()) return result(DropOutcome.UNSUPPORTED, "No insertion methods are enabled", "none").also {
            diagnostics.recordSafely(it, request.target?.packageName, false)
        }
        val ordered = enabledOrder.distinct()
        for ((index, id) in ordered.withIndex()) {
            val method = methods[id]
            if (method == null) {
                val unsupported = DropResult(DropOutcome.UNSUPPORTED, "Unknown insertion method", id)
                val fallback = index < ordered.lastIndex
                diagnostics.recordSafely(unsupported, request.target?.packageName, fallback)
                if (fallback) continue
                return unsupported
            }
            if (method.requiresTarget && request.target == null) {
                val unsupported = DropResult(DropOutcome.UNSUPPORTED, "No verified image target was detected", id)
                val fallback = index < ordered.lastIndex
                diagnostics.recordSafely(unsupported, null, fallback)
                if (fallback) continue
                return unsupported
            }
            val start = SystemClock.elapsedRealtime()
            val raw = runCatching { method.execute(context, request) }
                .getOrElse { DropResult(DropOutcome.UNCERTAIN, "Insertion method threw ${it.javaClass.simpleName}", id) }
            val checked = if (raw.outcome == DropOutcome.SUCCESS) {
                runCatching { verifier.verify(context, request, id, start) }
                    .getOrElse { DropResult(DropOutcome.UNCERTAIN, "Result verifier failed: ${it.javaClass.simpleName}", id) }
            } else raw
            val timed = checked.takeIf { it.elapsedMs > 0 }
                ?: checked.copy(elapsedMs = SystemClock.elapsedRealtime() - start)
            val fallback = index < ordered.lastIndex &&
                (timed.outcome == DropOutcome.FAILED || timed.outcome == DropOutcome.UNSUPPORTED)
            diagnostics.recordSafely(timed, request.target?.packageName, fallback)
            when (timed.outcome) {
                DropOutcome.SUCCESS, DropOutcome.UNCERTAIN, DropOutcome.CANCELLED, DropOutcome.COPIED, DropOutcome.SHARE_STARTED -> return timed
                DropOutcome.FAILED, DropOutcome.UNSUPPORTED -> if (!fallback) return timed
            }
        }
        return result(DropOutcome.UNSUPPORTED, "No configured insertion method is available", "none")
    }

    private fun result(outcome: DropOutcome, reason: String, method: String) =
        DropResult(outcome, reason, method)
}

object DropMethodIds {
    const val NATIVE = "native"
    const val SMART = "smart"
    const val IME = "ime" // Keep persisted keyboard setting id.
    const val GESTURE = "gesture"
    const val IME_COMMIT = "ime_commit"
    const val SHARE = "share"
    const val CLIPBOARD = "clipboard"
    val DEFAULT_ORDER = listOf(NATIVE, SMART, IME, GESTURE, IME_COMMIT, SHARE, CLIPBOARD)
    val DEFAULT_ENABLED = setOf(NATIVE, SMART)
    val TARGET_METHODS = setOf(SMART, IME, GESTURE, IME_COMMIT)

    /** Native is possible only as the first enabled method while the pointer is still down. */
    fun shouldStartNative(order: List<String>, forceTracking: Boolean): Boolean =
        !forceTracking && order.firstOrNull() == NATIVE
}
