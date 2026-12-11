package com.snaix.pikpak.library

import android.text.InputType
import android.widget.ArrayAdapter
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatSpinner
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.drive.Choice
import com.snaix.pikpak.drive.CloudActions
import com.snaix.pikpak.player.PlaybackAccess
import com.snaix.pikpak.ui.Symbol
import com.snaix.pikpak.ui.label
import com.snaix.pikpak.workspace.CloudModel
import com.snaix.pikpak.workspace.ScreenKind
import com.snaix.pikpak.workspace.ScreenPart
import com.snaix.pikpak.workspace.screenTitleKey

internal class ScreenCatalogActions(
    private val context: AppCompatActivity,
    private val model: CloudModel,
    private val actions: CloudActions,
    private val play: (CloudFile) -> Unit,
) {
    fun open(file: CloudFile) {
        val access = model.playbackAccess() ?: return
        val origin = model.location
        model.readScreenCatalog(file, access) { catalog ->
            if (model.location == origin) catalog.item(file.id)?.let { show(access, catalog, it) }
        }
    }

    private fun show(access: PlaybackAccess, catalog: ScreenCatalog, item: ScreenMedia) {
        if (model.playbackAccess() != access) return
        val versions = catalog.versions(item)
        actions.choices(text(R.string.screen_catalog), buildList {
            versions.sortedByDescending { it.file.id == item.file.id }.forEach { version ->
                add(Choice(version.file.name, Symbol.Play, version.summary(), opensSubmenu = true) {
                    showVersion(access, version)
                })
            }
            add(Choice(text(R.string.screen_edit), Symbol.Rename, opensSubmenu = true, separated = true) {
                edit(access, item)
            })
            if (catalog.media.size > 1) {
                add(Choice(text(R.string.screen_join), Symbol.Link, opensSubmenu = true) {
                    showCandidates(access, catalog, item)
                })
            }
            if (versions.size > 1 && item.binding != null) {
                add(Choice(text(R.string.screen_split), Symbol.Rename) {
                    save(access, item, item.binding?.copy(partition = ScreenMedia.partition(null, item.file.id)))
                })
            }
            if (item.manual != null) {
                add(Choice(text(R.string.screen_reset), Symbol.Refresh) { save(access, item, null) })
            }
        }, allowWhileBusy = true)
    }

    private fun showVersion(access: PlaybackAccess, item: ScreenMedia) {
        if (model.playbackAccess() != access) return
        actions.choices(item.file.name, listOf(
            Choice(text(R.string.screen_play_version), Symbol.Play) {
                if (model.playbackAccess() == access) play(item.file)
            },
            Choice(text(R.string.screen_file_details), Symbol.Info, item.summary()) {
                model.readScreenFileDetails(access, item.file) { details ->
                    val facts = buildList {
                        details?.height?.let { add(details.width?.let { width -> "$width × $it" } ?: "${it}p") }
                        details?.codec?.let(::add)
                    }
                    actions.result(item.file.name, listOf(item.summary(),
                        if (facts.isEmpty()) text(R.string.screen_original_unknown)
                        else text(R.string.screen_original_info, facts.joinToString(" · "))).joinToString("\n\n"))
                }
            },
        ))
    }

    private fun showCandidates(access: PlaybackAccess, catalog: ScreenCatalog, item: ScreenMedia, term: String = "") {
        if (model.playbackAccess() != access) return
        actions.choices(text(R.string.screen_join), buildList {
            add(Choice(text(R.string.screen_find), Symbol.Link, opensSubmenu = true) {
                val field = actions.textField(text(R.string.screen_query), term)
                actions.editDialog(text(R.string.screen_find), listOf(field.layout), text(R.string.ui_done), listOf(field),
                    valid = { screenTitleKey(field.value).isNotBlank() }) {
                    showCandidates(access, catalog, item, field.value)
                }
            })
            for (candidate in catalog.candidates(item, term)) {
                val target = candidate.binding ?: candidate.suggested ?: continue
                add(Choice(candidate.file.name, Symbol.Link, candidate.summary()) {
                    actions.confirm(text(R.string.screen_join), text(R.string.screen_join_confirm,
                        item.file.name, candidate.file.name, target.description()), text(R.string.ui_save)) {
                        model.saveScreenChanges(access, mapOf(
                            item.file.id to ScreenChange(item.manual, target),
                            candidate.file.id to ScreenChange(candidate.manual, target),
                        )) { context.window.decorView.post { if (model.playbackAccess() == access) open(item.file) } }
                    }
                })
            }
        })
    }

    private fun edit(access: PlaybackAccess, item: ScreenMedia) {
        if (model.playbackAccess() != access) return
        val existing = item.manual ?: item.suggested
        val title = actions.textField(text(R.string.screen_title), existing?.title ?: item.parsed.title)
        val numeric = InputType.TYPE_CLASS_NUMBER
        val year = actions.textField(text(R.string.screen_year), existing?.year?.toString().orEmpty(), numeric)
        val season = actions.textField(text(R.string.screen_season), existing?.part?.season?.toString().orEmpty(), numeric)
        val episode = actions.textField(text(R.string.screen_episode), existing?.part?.episode?.toString().orEmpty(), numeric)
        val last = actions.textField(text(R.string.screen_last), existing?.part?.lastEpisode?.toString().orEmpty(), numeric)
        val kind = AppCompatSpinner(context).apply {
            contentDescription = text(R.string.screen_type)
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, ScreenKind.entries.map { text(it.label) })
            setSelection((existing?.part?.kind ?: ScreenKind.Film).ordinal)
        }
        val caption = context.label(item.file.name, 14f)
        val fields = listOf(title, year, season, episode, last)
        fun binding(): ScreenBinding? {
            val name = title.value.trim()
            if (name.length !in 1..250 || screenTitleKey(name).isEmpty()) return null
            val release = year.value.toIntOrNull()
            if (year.value.isNotBlank() && (release == null || release !in 1800..2199)) return null
            val type = ScreenKind.entries[kind.selectedItemPosition.coerceAtLeast(0)]
            val seasonNumber = season.value.toIntOrNull()?.takeIf { it in 1..999 }
            val episodeNumber = episode.value.toIntOrNull()?.takeIf { it in 0..999 }
            val lastNumber = last.value.toIntOrNull()?.takeIf { episodeNumber != null && it > episodeNumber && it <= 999 }
            val part = when (type) {
                ScreenKind.Film -> ScreenPart(type)
                ScreenKind.Episode -> ScreenPart(type, seasonNumber, episodeNumber ?: return null)
                ScreenKind.Special, ScreenKind.Ova, ScreenKind.Oad -> ScreenPart(type, episode = episodeNumber)
                ScreenKind.Collection -> ScreenPart(type, seasonNumber, episodeNumber, lastNumber)
            }
            if (type in setOf(ScreenKind.Episode, ScreenKind.Collection) && season.value.isNotBlank() && seasonNumber == null ||
                type != ScreenKind.Film && episode.value.isNotBlank() && episodeNumber == null ||
                type == ScreenKind.Collection && last.value.isNotBlank() && lastNumber == null) return null
            val partition = existing?.partition ?: ScreenMedia.partition(item.file.parentId, item.file.id)
            return ScreenBinding(name, release, part, partition,
                existing?.local?.copy(title = name, release = release?.toString().orEmpty()), existing?.previous)
        }
        val dialog = actions.editDialog(text(R.string.screen_edit), listOf(caption, title.layout, year.layout,
            context.label(text(R.string.screen_type), 15f), kind, season.layout, episode.layout, last.layout),
            text(R.string.ui_save), fields, valid = { binding() != null }) {
            binding()?.let { save(access, item, it) }
        }
        kind.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                val type = ScreenKind.entries[position]
                season.layout.isEnabled = type == ScreenKind.Episode || type == ScreenKind.Collection
                episode.layout.isEnabled = type != ScreenKind.Film
                last.layout.isEnabled = type == ScreenKind.Collection
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).isEnabled = binding() != null
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
    }

    private fun save(access: PlaybackAccess, item: ScreenMedia, binding: ScreenBinding?) {
        model.saveScreenChanges(access, mapOf(item.file.id to ScreenChange(item.manual, binding))) {
            context.window.decorView.post { if (model.playbackAccess() == access) open(item.file) }
        }
    }

    private fun ScreenMedia.summary(): String {
        val identification = binding ?: suggested
        val name = identification?.description() ?: listOfNotNull(parsed.title, parsed.year?.toString()).joinToString(" · ")
        return listOfNotNull(name, text(when {
            manual != null -> R.string.screen_manual
            binding != null -> R.string.screen_filename
            else -> R.string.screen_unconfirmed
        }), parsed.height?.let { "${it}p" }, parsed.codec, parsed.releaseGroup?.let {
            text(R.string.screen_group, it)
        }).joinToString(" · ")
    }

    private fun ScreenBinding.description() = listOfNotNull(
        title, year?.toString(), text(part.kind.label),
        part.season?.let { text(R.string.screen_season_value, it) },
        part.episode?.let { start -> part.lastEpisode?.let { text(R.string.screen_episode_range, start, it) }
            ?: text(R.string.screen_episode_value, start) },
    ).joinToString(" · ")

    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)

    private val ScreenKind.label: Int
        get() = when (this) {
            ScreenKind.Film -> R.string.screen_film
            ScreenKind.Episode -> R.string.screen_episode
            ScreenKind.Special -> R.string.screen_special
            ScreenKind.Ova -> R.string.screen_ova
            ScreenKind.Oad -> R.string.screen_oad
            ScreenKind.Collection -> R.string.screen_collection
        }
}
