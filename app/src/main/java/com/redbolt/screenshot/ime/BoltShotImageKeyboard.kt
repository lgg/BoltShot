package com.redbolt.screenshot.ime

import android.content.ClipDescription
import android.inputmethodservice.InputMethodService
import android.net.Uri
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.redbolt.screenshot.drop.DropMethodIds
import com.redbolt.screenshot.drop.DropOutcome
import com.redbolt.screenshot.drop.DropResult
import com.redbolt.screenshot.drop.ScreenshotRepository

/**
 * Optional, manually selected image-only keyboard. Never changes the selected IME
 * or commits anything except after an explicit BoltShot drag/INSERT.
 */
class BoltShotImageKeyboard : InputMethodService() {
    private var editorPackage: String? = null
    private var selectionStart = -1
    private var selectionEnd = -1

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        editorPackage = attribute?.packageName
        selectionStart = attribute?.initialSelStart ?: -1
        selectionEnd = attribute?.initialSelEnd ?: -1
        active = this
    }

    override fun onFinishInput() {
        editorPackage = null
        selectionStart = -1
        selectionEnd = -1
        if (active === this) active = null
        super.onFinishInput()
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int, candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        selectionStart = newSelStart
        selectionEnd = newSelEnd
    }

    override fun onDestroy() {
        if (active === this) active = null
        super.onDestroy()
    }

    override fun onCreateInputView(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val pad = (12 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad, pad, pad)
        addView(TextView(context).apply {
            text = "BoltShot Image Keyboard — use the floating stack to attach an image. This keyboard does not type text."
        })
        addView(Button(context).apply {
            text = "Switch keyboard"
            setOnClickListener { getSystemService(InputMethodManager::class.java)?.showInputMethodPicker() }
        })
    }

    /** Must be called on the main thread, after the accessibility target is independently verified. */
    fun commitImage(expectedPackage: String, expectedViewId: String?, uri: Uri, mimeType: String): DropResult {
        fun result(outcome: DropOutcome, reason: String) = DropResult(outcome, reason, DropMethodIds.IME_COMMIT)
        val info = currentInputEditorInfo
        val connection = currentInputConnection
        if (!isInputViewShown || info == null || connection == null || editorPackage != expectedPackage ||
            info.packageName != expectedPackage || expectedPackage.isBlank())
            return result(DropOutcome.UNSUPPORTED, "BoltShot keyboard is not visible for the original editor")
        if (info.inputType == android.text.InputType.TYPE_NULL ||
            com.redbolt.screenshot.drop.isPasswordInputType(info.inputType))
            return result(DropOutcome.CANCELLED, "Input connection is not a safe text editor")
        // EditorInfo.fieldId, when exposed, must identify the same accessibility resource.
        if (expectedViewId != null && info.fieldId != View.NO_ID && info.fieldId != 0) {
            val field = runCatching {
                val other = packageManager.getResourcesForApplication(expectedPackage)
                other.getResourceName(info.fieldId)
            }.getOrNull()
            if (field != null && field != expectedViewId)
                return result(DropOutcome.CANCELLED, "Input connection belongs to another field")
        }
        if (!mimeType.startsWith("image/") || info.contentMimeTypes.orEmpty().none { ClipDescription.compareMimeTypes(mimeType, it) })
            return result(DropOutcome.UNSUPPORTED, "Editor does not advertise this image MIME type to the keyboard")
        // The selected IME owns the real input connection: independently verify
        // selection without relying on incomplete accessibility caret metadata.
        val selected = runCatching { connection.getSelectedText(0) }.getOrNull()
        if (!selected.isNullOrEmpty()) return result(DropOutcome.CANCELLED, "Input connection has selected text")
        if (selectionStart >= 0 && selectionEnd >= 0 && selectionStart != selectionEnd)
            return result(DropOutcome.CANCELLED, "Input connection reports selected text")
        if (selected == null && (selectionStart < 0 || selectionStart != selectionEnd))
            return result(DropOutcome.UNSUPPORTED, "Input connection did not expose a safe selection")
        ScreenshotRepository(this).protectUri(uri)
        val content = InputContentInfo(uri, ClipDescription("BoltShot screenshot", arrayOf(mimeType)), null)
        val accepted = connection.commitContent(content, InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null)
        return if (accepted) result(DropOutcome.SUCCESS, "Keyboard commitContent accepted; verifying attachment")
        else result(DropOutcome.UNCERTAIN, "Keyboard commitContent dispatched but rejected; no retry is safe")
    }

    /** Explicit INSERT only: our selected, visible IME has its own real input connection.
     * This route does not require the other app to expose a strict accessibility node. */
    private fun commitExplicit(expectedPackage: String?, uri: Uri, mimeType: String): DropResult {
        val pkg = editorPackage
        val selected = android.provider.Settings.Secure.getString(contentResolver,
            android.provider.Settings.Secure.DEFAULT_INPUT_METHOD)
        val component = android.content.ComponentName.unflattenFromString(selected.orEmpty())
        if (active !== this || pkg == null || pkg == packageName ||
            component != android.content.ComponentName(this, BoltShotImageKeyboard::class.java))
            return DropResult(DropOutcome.UNSUPPORTED, "BoltShot image keyboard is not the selected input connection", DropMethodIds.IME_COMMIT)
        if (expectedPackage != null && expectedPackage != pkg)
            return DropResult(DropOutcome.CANCELLED, "Input connection belongs to another app", DropMethodIds.IME_COMMIT)
        return commitImage(pkg, null, uri, mimeType)
    }

    companion object {
        fun commitExplicitRequest(expectedPackage: String?, uri: Uri, mimeType: String): DropResult {
            val bridge = active ?: return DropResult(DropOutcome.UNSUPPORTED, "Select BoltShot Image Keyboard in Android first", DropMethodIds.IME_COMMIT)
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
                return bridge.commitExplicit(expectedPackage, uri, mimeType)
            val state = java.util.concurrent.atomic.AtomicInteger(0)
            val latch = java.util.concurrent.CountDownLatch(1)
            var result: DropResult? = null
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (state.compareAndSet(0, 1)) {
                    try { result = bridge.commitExplicit(expectedPackage, uri, mimeType) }
                    catch (e: Exception) { result = DropResult(DropOutcome.UNCERTAIN, "Keyboard dispatch failed: ${e.javaClass.simpleName}", DropMethodIds.IME_COMMIT) }
                }
                latch.countDown()
            }
            if (!latch.await(2, java.util.concurrent.TimeUnit.SECONDS)) {
                if (state.compareAndSet(0, 2)) return DropResult(DropOutcome.UNSUPPORTED, "Keyboard dispatch did not start", DropMethodIds.IME_COMMIT)
                return DropResult(DropOutcome.UNCERTAIN, "Keyboard dispatch acknowledgement unavailable", DropMethodIds.IME_COMMIT)
            }
            return result ?: DropResult(DropOutcome.UNSUPPORTED, "Keyboard connection unavailable", DropMethodIds.IME_COMMIT)
        }

        @Volatile var active: BoltShotImageKeyboard? = null
            private set
    }
}
