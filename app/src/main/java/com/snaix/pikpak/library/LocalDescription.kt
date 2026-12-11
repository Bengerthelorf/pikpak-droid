package com.snaix.pikpak.library

import android.content.Context
import android.text.InputType
import android.widget.ArrayAdapter
import androidx.appcompat.widget.AppCompatSpinner
import com.snaix.pikpak.R
import com.snaix.pikpak.drive.CloudActions
import com.snaix.pikpak.ui.label
import com.snaix.pikpak.workspace.ScreenKind
import com.snaix.pikpak.workspace.ScreenPart
import org.json.JSONObject

internal data class LocalDescription(
    val category: LibraryCategory,
    override val title: String,
    override val release: String,
    override val summary: String,
    override val cast: List<String>,
    override val genres: List<String>,
) : AdultLibraryMetadata {
    override val number = ""
    override val duration: Int? = null
    override val studio = ""

    fun json() = JSONObject().put("category", category.name).put("title", title).put("year", release)
        .put("summary", summary).put("cast", cast.joinToString(", ")).put("tags", genres.joinToString(", "))

    companion object {
        fun names(input: String) = input.split(',', '，', '、', '\n').map(String::trim)
            .filter(String::isNotEmpty).distinctBy { it.lowercase() }

        fun read(row: JSONObject) = LocalDescription(LibraryCategory.valueOf(row.getString("category")),
            row.getString("title"), row.optString("year"), row.optString("summary"),
            names(row.optString("cast")), names(row.optString("tags")))
    }
}

internal fun editLocalDescription(context: Context, actions: CloudActions, work: LibraryWork,
    save: (Map<String, ScreenChange>) -> Unit) {
    val local = work.local
    val categories = LibraryCategory.publicShelves + LibraryCategory.Nsfw
    val category = AppCompatSpinner(context).apply {
        adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, categories.map { context.getString(it.label) })
        setSelection(categories.indexOf(local?.category ?: work.category).coerceAtLeast(0))
    }
    val title = actions.textField(context.getString(R.string.screen_title), work.title)
    val year = actions.textField(context.getString(R.string.screen_year), work.year?.toString().orEmpty(), InputType.TYPE_CLASS_NUMBER)
    val actors = actions.textField(context.getString(R.string.tmdb_cast), local?.cast.orEmpty().joinToString(", "))
    val tags = actions.textField(context.getString(R.string.library_nsfw_tags_title), local?.genres.orEmpty().joinToString(", "))
    val summary = actions.textField(context.getString(R.string.library_synopsis), local?.summary.orEmpty())
    summary.edit.setSingleLine(false)
    actions.editDialog(context.getString(R.string.library_edit_local), listOf(
        title.layout, year.layout, context.label(context.getString(R.string.library_category)), category,
        context.label(context.getString(R.string.library_names_hint), 14f, true), actors.layout, tags.layout, summary.layout,
    ), context.getString(R.string.ui_save), listOf(title, year, actors, tags, summary),
        valid = { title.value.trim().length in 1..250 && (year.value.isBlank() || year.value.toIntOrNull() in 1800..2200) },
        neutral = if (local == null) null else R.string.library_reset_local to {
            save(work.media.associate { it.file.id to ScreenChange(it.manual, it.manual?.previous) })
        }) {
        val entry = LocalDescription(categories[category.selectedItemPosition], title.value.trim(), year.value,
            summary.value.trim(), LocalDescription.names(actors.value), LocalDescription.names(tags.value))
        val partition = "local:" + work.media.first().file.id
        save(work.media.associate { item ->
            val part = item.binding?.part ?: item.parsed.part ?: ScreenPart(ScreenKind.Film)
            item.file.id to ScreenChange(item.manual, ScreenBinding(entry.title, entry.release.toIntOrNull(), part, partition, entry,
                if (item.manual?.local == null) item.manual else item.manual.previous))
        })
    }
}
