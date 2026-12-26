package com.snaix.pikpak.library.metatube

import android.text.InputFilter
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.snaix.pikpak.R
import com.snaix.pikpak.drive.Choice
import com.snaix.pikpak.drive.CloudActions
import com.snaix.pikpak.settings.metaTubeFailureText
import com.snaix.pikpak.settings.verifySite
import com.snaix.pikpak.ui.LoadingMessage
import com.snaix.pikpak.ui.Symbol
import com.snaix.pikpak.ui.dp
import com.snaix.pikpak.workspace.CloudModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal class MetaTubeLibraryActions(
    private val context: AppCompatActivity,
    private val model: CloudModel,
    private val actions: CloudActions,
) {
    fun match() {
        val scope = model.libraryMetaTubeScope() ?: return
        showSearch(scope)
    }

    private fun showSearch(scope: CloudModel.LibraryMetaTubeScope, previous: String? = null) {
        val work = scope.route.libraryFileId?.let { model.library?.workContaining(it) } ?: return
        val number = work.metaTubeNumber()
        val name = work.metaTubeTitleQuery()
        val field = actions.textField(context.getString(R.string.metatube_number), (previous ?: number ?: name).orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        field.edit.filters = arrayOf(InputFilter.LengthFilter(META_QUERY_LIMIT))
        field.edit.imeOptions = field.edit.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        field.edit.isSaveEnabled = false
        if (previous != null) {
            field.layout.error = context.getString(R.string.metatube_no_match)
            field.edit.doAfterTextChanged { field.layout.error = null }
        }
        val title = context.getString(R.string.metatube_match)
        val alternate = if (number != null && name != null && name != number) {
            AppCompatButton(context, null, android.R.attr.borderlessButtonStyle).apply {
                var useTitle = previous != name
                setText(if (useTitle) R.string.metatube_use_title else R.string.metatube_use_number)
                setOnClickListener {
                    field.edit.setText(if (useTitle) name else number)
                    field.edit.selectAll()
                    useTitle = !useTitle
                    setText(if (useTitle) R.string.metatube_use_title else R.string.metatube_use_number)
                }
            }
        } else null
        actions.editDialog(title, listOfNotNull(field.layout, alternate), context.getString(R.string.ui_search), listOf(field),
            valid = { metaTubeQuery(field.value) != null }) {
            val query = metaTubeQuery(field.value) ?: return@editDialog
            request(scope, R.string.metatube_searching, { model.searchMetaTube(scope, query) }) { results ->
                if (results.isEmpty()) showSearch(scope, query)
                else actions.choices(title, results.map { candidate ->
                    val source = if (candidate.local) SourceCatalog.entries(context).find { it.provider == candidate.provider } else null
                    Choice(candidate.title, Symbol.Movie, "${candidate.number} · ${source?.label ?: candidate.provider.removePrefix("Go_")}") {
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
                val site = (error as? MetaTubeFailure)?.challenge
                if (site != null && model.libraryMetaTubeCurrent(scope) &&
                    context.verifySite(site) { request(scope, label, action, complete) }) return@launch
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
