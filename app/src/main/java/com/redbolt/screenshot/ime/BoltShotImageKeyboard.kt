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

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        editorPackage = attribute?.packageName
        active = this
    }

    override fun onFinishInput() {
        editorPackage = null
        if (active === this) active = null
        super.onFinishInput()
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
        ScreenshotRepository(this).protectUri(uri)
        val content = InputContentInfo(uri, ClipDescription("BoltShot screenshot", arrayOf(mimeType)), null)
        val accepted = connection.commitContent(content, InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null)
        return if (accepted) result(DropOutcome.SUCCESS, "Keyboard commitContent accepted; verifying attachment")
        else result(DropOutcome.UNCERTAIN, "Keyboard commitContent dispatched but rejected; no retry is safe")
    }

    companion object {
        @Volatile var active: BoltShotImageKeyboard? = null
            private set
    }
}
