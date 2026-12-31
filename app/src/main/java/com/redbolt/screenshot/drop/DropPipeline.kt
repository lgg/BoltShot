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
        runCatching { diagnostics.beginAttempt(request, enabledOrder) }.onFailure { FileDropDiagnostics.reportFailure(it) }
        if (!request.evidence.safeDestination) return result(DropOutcome.CANCELLED, request.evidence.reason, "custom").also {
            diagnostics.recordAttemptSafely(it, request, false)
        }
        if (enabledOrder.isEmpty()) return result(DropOutcome.UNSUPPORTED, "No insertion methods are enabled", "none").also {
            diagnostics.recordAttemptSafely(it, request, false)
        }
        val ordered = enabledOrder.distinct()
        var retainedTarget = request.target
        for ((index, id) in ordered.withIndex()) {
            val method = methods[id]
            if (method == null) {
                val unsupported = DropResult(DropOutcome.UNSUPPORTED, "Unknown insertion method", id)
                val fallback = index < ordered.lastIndex
                diagnostics.recordAttemptSafely(unsupported, request, fallback)
                if (fallback) continue
                return unsupported
            }
            if (request.evidence.observedAtMs > 0 && retainedTarget != null && id in setOf(DropMethodIds.SHARE, DropMethodIds.CLIPBOARD) &&
                runCatching { retainedTarget?.let { TargetAccessRegistry.active?.stillMatches(it) } }.getOrNull() != true) {
                val refused = DropResult(DropOutcome.CANCELLED, "Original editor or service changed; no further insertion", id)
                diagnostics.recordAttemptSafely(refused, request, false)
                return refused
            }
            if (!request.evidence.allowIndependent && id in setOf(DropMethodIds.SHARE, DropMethodIds.CLIPBOARD)) {
                val refused = DropResult(DropOutcome.UNSUPPORTED, "No verified destination; independent method not authorized by this drag", id)
                diagnostics.recordAttemptSafely(refused, request, index < ordered.lastIndex)
                if (index < ordered.lastIndex) continue
                return refused
            }
            if (method.requiresTarget && retainedTarget == null) retainedTarget =
                runCatching { TargetAccessRegistry.active?.resolveRequest(request) }.getOrNull()
            val actual = request.copy(target = retainedTarget)
            if (method.requiresTarget && actual.target == null && !method.handlesMissingTarget) {
                val unsupported = DropResult(DropOutcome.UNSUPPORTED, "No verified image target was detected", id)
                val fallback = index < ordered.lastIndex
                diagnostics.recordAttemptSafely(unsupported, request, fallback)
                if (fallback) continue
                return unsupported
            }
            val start = SystemClock.elapsedRealtime()
            val raw = runCatching { method.execute(context, actual) }
                .getOrElse { DropResult(DropOutcome.UNCERTAIN, "Insertion method threw ${it.javaClass.simpleName}", id) }
            val checked = if (raw.outcome == DropOutcome.SUCCESS) {
                runCatching { verifier.verify(context, actual, id, start) }
                    .getOrElse { DropResult(DropOutcome.UNCERTAIN, "Result verifier failed: ${it.javaClass.simpleName}", id) }
            } else raw
            val timed = checked.takeIf { it.elapsedMs > 0 }
                ?: checked.copy(elapsedMs = SystemClock.elapsedRealtime() - start)
            val fallback = index < ordered.lastIndex &&
                (timed.outcome == DropOutcome.FAILED || timed.outcome == DropOutcome.UNSUPPORTED)
            diagnostics.recordAttemptSafely(timed, actual, fallback)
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
    const val INPUT_CONNECTION = "input_connection"
    const val SHARE = "share"
    const val CLIPBOARD = "clipboard"
    val DEFAULT_ORDER = listOf(NATIVE, SMART, IME, GESTURE, INPUT_CONNECTION, IME_COMMIT, SHARE, CLIPBOARD)
    val DEFAULT_ENABLED = setOf(NATIVE, SMART)
    val TARGET_METHODS = setOf(SMART, IME, GESTURE, INPUT_CONNECTION, IME_COMMIT)

    /** Native is possible only as the first enabled method while the pointer is still down. */
    fun shouldStartNative(order: List<String>, forceTracking: Boolean): Boolean =
        !forceTracking && order.firstOrNull() == NATIVE
}
