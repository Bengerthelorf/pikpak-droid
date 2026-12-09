package com.snaix.pikpak

import android.text.InputFilter
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal class MetaTubeLibraryActions(
    private val context: AppCompatActivity,
    private val model: CloudModel,
    private val actions: CloudActions,
) {
    fun match() {
        val scope = model.libraryMetaTubeScope() ?: return
        val work = scope.route.libraryFileId?.let { model.library?.workContaining(it) } ?: return
        val suggested = work.metaTubeNumber()
        val field = actions.textField(context.getString(R.string.metatube_number), suggested.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        field.edit.filters = arrayOf(InputFilter.LengthFilter(28))
        field.edit.imeOptions = field.edit.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        field.edit.isSaveEnabled = false
        val title = context.getString(R.string.metatube_match)
        actions.editDialog(title, listOf(field.layout), context.getString(R.string.ui_search), listOf(field),
            valid = { metaTubeNumber(field.value) != null }) {
            val number = metaTubeNumber(field.value) ?: return@editDialog
            request(scope, R.string.metatube_searching, { model.searchMetaTube(scope, number) }) { results ->
                if (results.isEmpty()) actions.result(title, context.getString(R.string.metatube_no_match))
                else actions.choices(title, results.map { candidate ->
                    Choice(candidate.title, Symbol.Movie, "${candidate.number} · ${candidate.provider}") {
                        request(scope, R.string.metatube_applying,
                            { model.applyMetaTube(scope, candidate) }) {}
                    }
                })
            }
        }
    }

    fun remove() {
        val scope = model.libraryMetaTubeScope() ?: return
        val title = context.getString(R.string.metatube_remove_match)
        actions.confirm(title, context.getString(R.string.metatube_remove_message), title) {
            request(scope, R.string.metatube_applying, { model.removeMetaTube(scope) }) {}
        }
    }

    private fun <T> request(scope: CloudModel.LibraryMetaTubeScope, label: Int,
                            action: suspend () -> T, complete: (T) -> Unit) {
        if (!model.libraryMetaTubeCurrent(scope)) return
        val status = LoadingMessage(context).apply {
            setPaddingRelative(context.dp(24), context.dp(12), context.dp(24), context.dp(12))
            display(context.getText(label), loading = true)
        }
        val dialog = AlertDialog.Builder(context).setTitle(R.string.metatube_match).setView(status)
            .setNegativeButton(R.string.ui_cancel, null).create()
        actions.show(dialog)
        val job = context.lifecycleScope.launch {
            try {
                val result = action()
                dialog.dismiss()
                if (!context.isDestroyed && model.libraryMetaTubeCurrent(scope)) complete(result)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                dialog.dismiss()
                if (!context.isDestroyed && model.libraryMetaTubeCurrent(scope)) actions.result(
                    context.getString(R.string.metatube_match), context.getString(metaTubeFailureText(error)))
            } finally {
                dialog.dismiss()
            }
        }
        dialog.setOnCancelListener { job.cancel() }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { dialog.cancel() }
    }
}
