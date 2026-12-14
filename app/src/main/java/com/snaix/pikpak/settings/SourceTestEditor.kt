package com.snaix.pikpak.settings

import android.content.Context
import android.text.InputType
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import com.snaix.pikpak.R
import com.snaix.pikpak.library.metatube.SourceTest
import com.snaix.pikpak.library.metatube.metaTubeNumber
import com.snaix.pikpak.library.metatube.metaTubeQuery
import com.snaix.pikpak.ui.dialogForm
import com.snaix.pikpak.ui.label

internal fun Context.testEditor(current: SourceTest?, bundled: SourceTest?, save: (SourceTest?) -> Unit): AlertDialog {
    fun field(hint: Int, value: String?) = metadataConnectionField(InputType.TYPE_TEXT_VARIATION_NORMAL, hint).apply {
        id = android.view.View.generateViewId()
        setText(value)
        this.hint = null
    }
    val query = field(R.string.test_query, current?.query)
    val expected = field(R.string.test_expected, current?.expectedNumber?.takeUnless { it == current.query })
    val backup = field(R.string.test_backup, current?.fallback?.query)
    val alternate = field(R.string.test_backup_expected, current?.fallback?.let {
        it.expectedNumber.takeUnless { number -> number == it.query }
    })
    val form = dialogForm(listOf(
        query to R.string.test_query, expected to R.string.test_expected,
        backup to R.string.test_backup, alternate to R.string.test_backup_expected
    ).flatMap { (input, title) ->
        listOf(label(getString(title), size = 13f, secondary = true).apply { labelFor = input.id }, input)
    })
    val box = AlertDialog.Builder(this).setTitle(R.string.test_sample)
        .setView(ScrollView(this).apply { addView(form) })
        .setNegativeButton(R.string.ui_cancel, null)
        .setNeutralButton(if (bundled == null) R.string.test_clear else R.string.test_default) { _, _ -> save(bundled) }
        .setPositiveButton(R.string.ui_save, null).show()
    box.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val q = query.text.toString().trim()
        val n = expected.text.toString().trim().ifEmpty { q }
        val q2 = backup.text.toString().trim()
        val n2 = alternate.text.toString().trim().ifEmpty { q2 }
        val invalid = getString(R.string.test_invalid)
        when {
            metaTubeQuery(q) == null -> query.error = invalid
            metaTubeNumber(n) == null -> expected.error = invalid
            q2 == q || (q2.isNotEmpty() || n2.isNotEmpty()) && metaTubeQuery(q2) == null -> backup.error = invalid
            q2.isNotEmpty() && metaTubeNumber(n2) == null -> alternate.error = invalid
            else -> {
                save(SourceTest(q, n, if (q2.isEmpty()) null else SourceTest(q2, n2)))
                box.dismiss()
            }
        }
    }
    return box
}
