package com.snaix.pikpak.drive

import android.app.DatePickerDialog
import android.text.InputType
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.FileCategory
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.cloud.readableBytes
import com.snaix.pikpak.ui.Symbol
import com.snaix.pikpak.ui.label
import com.snaix.pikpak.workspace.CloudModel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal class DriveSearchActions(
    private val activity: AppCompatActivity,
    private val model: CloudModel,
    private val actions: CloudActions,
) {
    private inner class Target(val search: DriveSearch) {
        val owner = model.driveActivityOwner()
        private val session = model.accountSession()
        fun current() = model.signedIn && model.location.search === search &&
            model.accountSession() == session && model.driveActivityOwner() == owner

        fun apply(filters: DriveSearchFilters, scope: DriveSearchScope = search.scope) {
            if (!current()) return
            model.setSearchFilters(filters, scope)
            showFilters(this)
        }
    }

    private fun text(id: Int, vararg args: Any): String = activity.getString(id, *args)

    fun describe(scope: DriveSearchScope, origin: Folder, filters: DriveSearchFilters, supported: Boolean?): String {
        val scopeLabel = scopeLabel(scope, origin, filters.scope)
        val filterDetails = listOfNotNull(
            text(R.string.search_directories_only).takeIf { filters.directoriesOnly },
            typesLabel(filters).takeIf { filters.types.isNotEmpty() },
            sizeLabel(filters),
            timeLabel(filters),
        )
        val availability = when {
            supported != false -> null
            filters.isActive -> text(R.string.search_filters_unavailable)
            else -> text(R.string.search_names_only)
        }
        return (listOf(scopeLabel) + filterDetails + listOfNotNull(availability)).joinToString(" · ")
    }

    fun filters() {
        model.location.search?.let { showFilters(Target(it)) }
    }

    private fun showFilters(target: Target) {
        if (!target.current()) return
        val search = target.search
        val filters = search.filters
        val supported = model.searchFiltersSupported == true
        val rows = buildList {
            add(Choice(text(R.string.search_scope), Symbol.Folder, scopeLabel(search.scope, search.origin, filters.scope),
                opensSubmenu = true) { scope(target, supported) })
            if (supported) {
                add(Choice(text(R.string.search_filter_type), Symbol.FileKind, typesLabel(filters),
                    opensSubmenu = true) { types(target) })
                add(Choice(text(R.string.search_filter_size), Symbol.FileSize, sizeLabel(filters) ?: text(R.string.search_any_size),
                    opensSubmenu = true) { size(target) })
                add(Choice(text(R.string.search_filter_date), Symbol.DateModified, timeLabel(filters) ?: text(R.string.search_any_date),
                    opensSubmenu = true) { dates(target, filters.time?.field ?: DriveSearchTimeField.Modified) })
                add(Choice(text(R.string.search_directories_only), Symbol.FolderFilled, selected = filters.directoriesOnly) {
                    target.apply(filters.copy(directoriesOnly = !filters.directoriesOnly))
                })
            } else {
                add(Choice(text(R.string.search_names_only), Symbol.Info, text(R.string.search_filters_unavailable)) {
                    actions.result(text(R.string.search_names_only), text(R.string.search_legacy_explanation))
                })
            }
            if (filters.isActive || search.scope != DriveSearchScope.EntireDrive) {
                add(Choice(text(R.string.search_clear_filters), Symbol.Exit, separated = true) {
                    if (target.current()) model.setSearchFilters(DriveSearchFilters(), DriveSearchScope.EntireDrive)
                })
            }
        }
        actions.choices(text(R.string.search_filters), rows)
    }

    private fun scope(target: Target, supported: Boolean) {
        if (!target.current()) return
        val search = target.search
        val filters = search.filters
        actions.choices(text(R.string.search_scope), buildList {
            add(Choice(text(R.string.search_scope_all), Symbol.Search,
                selected = search.scope == DriveSearchScope.EntireDrive && filters.scope == null) {
                target.apply(filters.copy(scope = null), DriveSearchScope.EntireDrive)
            })
            add(Choice(text(R.string.search_scope_folder, search.origin.name), Symbol.Folder,
                selected = search.scope == DriveSearchScope.CurrentFolder) {
                target.apply(filters.copy(scope = null), DriveSearchScope.CurrentFolder)
            })
            if (supported) {
                add(Choice(text(R.string.search_choose_folder), Symbol.Folder, opensSubmenu = true) {
                    if (target.current()) actions.pickFolder(text(R.string.search_choose_folder), text(R.string.ui_select)) { folder ->
                        chooseFolderMode(target, folder)
                    }
                })
            }
        })
    }

    private fun chooseFolderMode(target: Target, folder: Folder) {
        if (!target.current()) return
        actions.choices(folder.name, listOf(
            Choice(text(R.string.search_folder_direct), Symbol.Folder) {
                target.apply(target.search.filters.copy(scope = DriveSearchDirectory(folder.id, name = folder.name)),
                    DriveSearchScope.EntireDrive)
            },
            Choice(text(R.string.search_folder_recursive), Symbol.FolderFilled) {
                target.apply(target.search.filters.copy(scope = DriveSearchDirectory(folder.id, recursive = true, name = folder.name)),
                    DriveSearchScope.EntireDrive)
            },
        ))
    }

    private fun types(target: Target) {
        if (!target.current()) return
        val choices = FileCategory.entries
        val checked = BooleanArray(choices.size) { choices[it] in target.search.filters.types }
        actions.show(AlertDialog.Builder(activity).setTitle(R.string.search_filter_type)
            .setMultiChoiceItems(choices.map { it.label }.toTypedArray(), checked) { _, at, enabled -> checked[at] = enabled }
            .setNegativeButton(R.string.ui_cancel) { _, _ -> showFilters(target) }
            .setPositiveButton(R.string.ui_done) { _, _ ->
                target.apply(target.search.filters.copy(types = choices.filterIndexed { index, _ -> checked[index] }.toSet()))
            }.create())
    }

    private fun size(target: Target) {
        if (!target.current()) return
        val filters = target.search.filters
        val low = actions.textField(text(R.string.search_size_min), filters.minBytes?.toString().orEmpty(), InputType.TYPE_CLASS_NUMBER)
        val high = actions.textField(text(R.string.search_size_max), filters.maxBytes?.toString().orEmpty(), InputType.TYPE_CLASS_NUMBER)
        fun read(): DriveSearchFilters? {
            val minimum = low.value.takeUnless(String::isBlank)?.toULongOrNull()
            val maximum = high.value.takeUnless(String::isBlank)?.toULongOrNull()
            if (minimum == null && low.value.isNotBlank() || maximum == null && high.value.isNotBlank() ||
                minimum != null && maximum != null && minimum > maximum) return null
            return filters.copy(minBytes = minimum, maxBytes = maximum)
        }
        actions.editDialog(text(R.string.search_filter_size), listOf(low.layout, high.layout,
            activity.label(text(R.string.search_size_hint), 14f, secondary = true)), text(R.string.ui_done),
            listOf(low, high), valid = { read() != null }) { read()?.let { target.apply(it) } }
    }

    private fun dates(target: Target, field: DriveSearchTimeField) {
        if (!target.current()) return
        val current = target.search.filters.time
        val zone = ZoneId.systemDefault()
        val from = current?.from?.atZone(zone)?.toLocalDate()
        val through = current?.through?.atZone(zone)?.toLocalDate()
        fun chooseBound(isStart: Boolean) {
            val initial = (if (isStart) from ?: through else through ?: from) ?: LocalDate.now(zone)
            val dialog = DatePickerDialog(activity, { _, year, month, day ->
                val date = LocalDate.of(year, month + 1, day)
                val lower = if (isStart) date.atStartOfDay(zone).toInstant() else current?.from
                val upper = if (isStart) current?.through else date.plusDays(1).atStartOfDay(zone).toInstant().minusNanos(1)
                if (lower != null && upper != null && lower > upper) {
                    actions.result(text(R.string.search_filter_date), text(R.string.search_date_order))
                } else {
                    target.apply(target.search.filters.copy(time = DriveSearchTimeRange(field, lower, upper)))
                }
            }, initial.year, initial.monthValue - 1, initial.dayOfMonth)
            dialog.setTitle(if (isStart) R.string.search_date_from else R.string.search_date_through)
            actions.show(dialog)
        }
        actions.choices(text(R.string.search_filter_date), buildList {
            add(Choice(dateField(field), Symbol.DateCreated, opensSubmenu = true) {
                if (target.current()) actions.choices(text(R.string.search_filter_date), DriveSearchTimeField.entries.map { choice ->
                    Choice(dateField(choice), Symbol.Clock, selected = field == choice) {
                        if (current == null) dates(target, choice)
                        else target.apply(target.search.filters.copy(time = current.copy(field = choice)))
                    }
                })
            })
            add(Choice(text(R.string.search_date_from), Symbol.DateCreated, from?.let(::dateLabel) ?: text(R.string.search_no_limit),
                opensSubmenu = true) { if (target.current()) chooseBound(true) })
            add(Choice(text(R.string.search_date_through), Symbol.DateModified, through?.let(::dateLabel) ?: text(R.string.search_no_limit),
                opensSubmenu = true) { if (target.current()) chooseBound(false) })
            if (current != null) add(Choice(text(R.string.search_clear_dates), Symbol.Exit, separated = true) {
                target.apply(target.search.filters.copy(time = null))
            })
        })
    }

    fun saved() {
        val search = model.location.search ?: return
        showSaved(Target(search))
    }

    private fun showSaved(target: Target) {
        if (target.owner == null) {
            actions.result(text(R.string.search_saved), text(R.string.search_saved_account_required))
            return
        }
        forAccount(target) {
            val entries = model.loadSavedDriveSearches()
            if (!target.current()) return@forAccount
            val search = target.search
            val current = SavedDriveSearch("", model.query.trim(), search.scope, search.filters)
            val rows = buildList {
                if (current.term.isNotEmpty() || current.filters.isActive) {
                    add(Choice(text(R.string.search_save_current), Symbol.Plus) { save(target, current) })
                }
                entries.forEach { preset ->
                    val detail = listOf(preset.term, describe(preset.scope, search.origin, preset.filters, model.searchFiltersSupported))
                        .filter(String::isNotBlank).joinToString(" · ")
                    add(Choice(preset.name, Symbol.Search, detail, opensSubmenu = true) { openPreset(target, preset) })
                }
            }
            if (rows.isEmpty()) actions.result(text(R.string.search_saved), text(R.string.search_saved_empty))
            else actions.choices(text(R.string.search_saved), rows)
        }
    }

    private fun save(target: Target, current: SavedDriveSearch) {
        if (!target.current()) return
        val name = actions.textField(text(R.string.ui_name), current.term)
        actions.editDialog(text(R.string.search_save_current), listOf(name.layout), text(R.string.ui_save), listOf(name),
            valid = { name.value.isNotBlank() }) {
            forAccount(target) {
                model.saveDriveSearch(current.copy(name = name.value.trim()))
                if (target.current()) showSaved(target)
            }
        }
    }

    private fun openPreset(target: Target, preset: SavedDriveSearch) {
        if (!target.current()) return
        actions.choices(preset.name, listOf(
            Choice(text(R.string.search_run_saved), Symbol.Search) {
                if (target.current()) model.applySavedDriveSearch(preset)
            },
            Choice(text(R.string.ui_delete), Symbol.Trash, dangerous = true, separated = true) {
                actions.confirm(preset.name, text(R.string.search_delete_saved), text(R.string.ui_delete), dangerous = true) {
                    forAccount(target) {
                        model.removeSavedDriveSearch(preset.id)
                        if (target.current()) showSaved(target)
                    }
                }
            },
        ))
    }

    private fun forAccount(target: Target, run: suspend () -> Unit) {
        if (!target.current()) return
        activity.lifecycleScope.launch {
            try {
                if (target.current()) run()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (target.current()) model.notice = text(R.string.search_saved_failed)
            }
        }
    }

    private fun scopeLabel(scope: DriveSearchScope, origin: Folder, directory: DriveSearchDirectory?): String = when {
        scope == DriveSearchScope.CurrentFolder -> text(R.string.search_scope_folder, origin.name)
        directory == null -> text(R.string.search_scope_all)
        else -> text(if (directory.recursive) R.string.search_scope_subtree else R.string.search_scope_named_folder,
            directory.name ?: if (directory.parent.isEmpty()) text(R.string.ui_cloud_drive) else directory.parent)
    }

    private fun typesLabel(filters: DriveSearchFilters) =
        if (filters.types.isEmpty()) text(R.string.search_any_type) else filters.types.joinToString(", ") { it.label }

    private fun sizeLabel(filters: DriveSearchFilters): String? =
        boundsLabel(filters.minBytes?.let(::readableBytes), filters.maxBytes?.let(::readableBytes))

    private fun dateField(field: DriveSearchTimeField) =
        text(if (field == DriveSearchTimeField.Created) R.string.search_date_created else R.string.search_date_modified)

    private fun dateLabel(value: LocalDate): String = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
        .withLocale(activity.resources.configuration.locales[0]).format(value)

    private fun timeLabel(filters: DriveSearchFilters): String? {
        val time = filters.time ?: return null
        val zone = ZoneId.systemDefault()
        fun label(value: Instant?) = value?.atZone(zone)?.toLocalDate()?.let(::dateLabel)
        return text(R.string.search_date_summary, dateField(time.field), boundsLabel(label(time.from), label(time.through)).orEmpty())
    }

    private fun boundsLabel(from: String?, through: String?): String? = when {
        from != null && through != null -> text(R.string.search_between, from, through)
        from != null -> text(R.string.search_from, from)
        through != null -> text(R.string.search_through, through)
        else -> null
    }
}
