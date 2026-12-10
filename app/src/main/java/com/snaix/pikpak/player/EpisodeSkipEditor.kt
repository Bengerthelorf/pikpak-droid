package com.snaix.pikpak.player

import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.snaix.pikpak.*
import com.snaix.pikpak.ui.*

internal fun Context.showSkipEditor(
    skipRules: EpisodeSkipRules,
    stillCurrent: () -> Boolean,
    skipOnce: () -> Unit,
    save: (EpisodeSkipRules) -> Unit,
) {
    val fields = listOf(
        R.string.skip_intro_start to skipRules.intro?.start, R.string.skip_intro_end to skipRules.intro?.end,
        R.string.skip_outro_start to skipRules.outro?.start, R.string.skip_outro_end to skipRules.outro?.end,
    ).map { (label, value) ->
        androidx.appcompat.widget.AppCompatEditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = getString(label)
            setText(value?.div(1000L)?.toString().orEmpty())
        }
    }
    val form = column().apply {
        setPaddingRelative(dp(20), dp(4), dp(20), 0)
        fields.forEach { addFullWidth(it) }
    }
    val dialog = AlertDialog.Builder(this).setTitle(R.string.skip_title)
        .setView(android.widget.ScrollView(this).apply { addView(form) })
        .setPositiveButton(R.string.ui_save, null)
        .setNeutralButton(R.string.skip_once) { _, _ -> if (stillCurrent()) skipOnce() }
        .setNegativeButton(R.string.ui_cancel, null).create()
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!stillCurrent()) { dialog.dismiss(); return@setOnClickListener }
            val values = fields.map { it.text.toString().trim() }
            val parsed = runCatching {
                fun read(index: Int): SkipInterval? {
                    if (values[index].isEmpty() && values[index + 1].isEmpty()) return null
                    val start = values[index].toLong()
                    val end = values[index + 1].toLong()
                    require(start in 0L..86_400L && end in 0L..86_400L)
                    return SkipInterval(start * 1_000, end * 1_000)
                }
                EpisodeSkipRules(read(0), read(2))
            }.getOrNull()
            if (parsed == null) {
                Toast.makeText(this, R.string.skip_invalid, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            save(parsed)
            dialog.dismiss()
        }
    }
    dialog.show()
}
