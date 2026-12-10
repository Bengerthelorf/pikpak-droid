package com.snaix.pikpak.ui

import android.text.InputType
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.widget.doAfterTextChanged
import com.snaix.pikpak.R

internal fun AlertDialog.Builder.positiveIntegerDialog(
    hint: Int,
    invalidMessage: Int,
    confirmLabel: Int,
    initial: Int? = null,
    validRange: IntRange = 1..Int.MAX_VALUE,
    confirm: (Int) -> Unit,
): AlertDialog {
    val input = AppCompatEditText(context).apply {
        id = android.R.id.edit
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_NUMBER or (if (validRange.first < 0) InputType.TYPE_NUMBER_FLAG_SIGNED else 0)
        imeOptions = EditorInfo.IME_ACTION_DONE
        setHint(hint)
        setText(initial?.toString().orEmpty())
        setSelectAllOnFocus(true)
    }
    fun value() = input.text?.toString()?.toIntOrNull()?.takeIf { it in validRange }
    val form = ScrollView(context).apply { addView(context.dialogForm(listOf(input))) }
    val dialog = setView(form)
        .setNegativeButton(R.string.ui_cancel, null)
        .setPositiveButton(confirmLabel, null)
        .create()
    dialog.setOnShowListener {
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        fun validate() {
            save.isEnabled = value() != null
            input.error = if (!save.isEnabled && !input.text.isNullOrEmpty()) context.getString(invalidMessage) else null
        }
        save.setOnClickListener {
            value()?.let {
                save.confirmHapticFeedback()
                confirm(it)
                dialog.dismiss()
            }
        }
        input.doAfterTextChanged { validate() }
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE && save.isEnabled) save.performClick() else false
        }
        validate()
        input.requestFocus()
    }
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    return dialog
}
