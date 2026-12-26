package com.snaix.pikpak.ui

import androidx.annotation.StringRes
import com.snaix.pikpak.R
import com.snaix.pikpak.drive.*
import com.snaix.pikpak.library.LibraryBrowseGrouping
import com.snaix.pikpak.library.LibraryBrowsePresentation
import com.snaix.pikpak.library.LibraryBrowseSort
import com.snaix.pikpak.settings.appString
import com.snaix.pikpak.workspace.CloudModel
import com.snaix.pikpak.workspace.Page

internal fun CloudActions.driveSortOptions(model: CloudModel) {
    val current = model.listingPresentation
    val options = FileSort.entries.filter { model.hasListingFolderStats || it != FileSort.ContentModified }.map { sort ->
        Choice(sort.label, sort.optionIcon, selected = sort == current.sort) {
            if (current.sort != sort) {
                model.applyPresentation(current.copy(sort = sort, descending = sort.defaultDescending))
            }
        }
    }
    choices(appString(R.string.ui_sort_by), options)
}

internal fun CloudActions.driveViewOptions(model: CloudModel) {
    val current = model.listingPresentation
    val options = buildList {
        if (model.page == Page.Files) {
            add(viewOption(R.string.ui_view, Symbol.ViewOptions, current.view, { DriveView.entries }, DriveView::label,
                { if (it == DriveView.Icons) Symbol.GridView else Symbol.ListView }) { view ->
                model.applyPresentation(current.copy(view = view))
            })
            add(viewOption(R.string.ui_group_by, Symbol.GroupBy, current.grouping,
                { DriveGrouping.entries.filter { model.hasListingFolderStats || it != DriveGrouping.ContentModified } },
                DriveGrouping::label, DriveGrouping::optionIcon) { grouping ->
                model.applyPresentation(current.copy(grouping = grouping))
            })
        }
        add(viewOption(R.string.ui_sort_by, Symbol.Sort, current.sort,
            { FileSort.entries.filter { model.hasListingFolderStats || it != FileSort.ContentModified } },
            FileSort::label, FileSort::optionIcon) { sort ->
            model.applyPresentation(current.copy(sort = sort,
                descending = if (sort == current.sort) current.descending else sort.defaultDescending))
        })
    }
    showViewOptions(options, current.descending) {
        model.applyPresentation(current.copy(descending = !current.descending))
    }
}

internal fun CloudActions.libraryOrganizationOptions(
    presentation: LibraryBrowsePresentation,
    nsfw: Boolean,
    allowGrouping: Boolean,
    apply: (LibraryBrowsePresentation) -> Unit,
) {
    val fields = LibraryBrowseSort.entries.filterNot {
        if (nsfw) it == LibraryBrowseSort.Rating else it == LibraryBrowseSort.Actor || it == LibraryBrowseSort.Tag
    }
    val options = buildList {
        if (allowGrouping) add(viewOption(R.string.ui_group_by, Symbol.GroupBy, presentation.grouping,
            { LibraryBrowseGrouping.entries }, LibraryBrowseGrouping::optionLabel, LibraryBrowseGrouping::optionIcon) { grouping ->
            apply(presentation.copy(grouping = grouping))
        })
        add(viewOption(R.string.ui_sort_by, Symbol.Sort, presentation.sort, { fields },
            { appString(it.label) }, LibraryBrowseSort::optionIcon) { sort ->
            apply(presentation.copy(sort = sort))
        })
    }
    showViewOptions(options, presentation.descending) {
        apply(presentation.copy(descending = !presentation.descending))
    }
}

private fun CloudActions.showViewOptions(options: List<Choice>, descending: Boolean, toggleOrder: () -> Unit) {
    val orderLabel = appString(if (descending) R.string.ui_descending else R.string.ui_ascending)
    val orderIcon = if (descending) Symbol.SortDown else Symbol.SortUp
    val order = Choice(appString(R.string.ui_sort_order), orderIcon, orderLabel, separated = true, action = toggleOrder)
    choices(appString(R.string.ui_view_options), options + order)
}

private fun <T> CloudActions.viewOption(
    @StringRes title: Int,
    icon: Symbol,
    current: T,
    options: () -> List<T>,
    label: (T) -> String,
    optionIcon: (T) -> Symbol,
    select: (T) -> Unit,
): Choice {
    return Choice(appString(title), icon, label(current), submenu = {
        options().map { option ->
            Choice(label(option), optionIcon(option), selected = option == current) { select(option) }
        }
    })
}

private val DriveGrouping.optionIcon: Symbol get() = when (this) {
    DriveGrouping.None -> Symbol.ListView
    DriveGrouping.Kind -> Symbol.FileKind
    DriveGrouping.Created -> Symbol.DateCreated
    DriveGrouping.Modified -> Symbol.DateModified
    DriveGrouping.ContentModified -> Symbol.Clock
    DriveGrouping.Size -> Symbol.FileSize
}

private val FileSort.optionIcon: Symbol get() = when (this) {
    FileSort.Name -> Symbol.FileName
    FileSort.Created -> Symbol.DateCreated
    FileSort.Recent -> Symbol.DateModified
    FileSort.ContentModified -> Symbol.Clock
    FileSort.Kind -> Symbol.FileKind
    FileSort.Size -> Symbol.FileSize
}

private val LibraryBrowseGrouping.optionLabel: String get() = appString(when (this) {
    LibraryBrowseGrouping.None -> R.string.ui_no_group
    LibraryBrowseGrouping.Released -> R.string.library_sort_year
    LibraryBrowseGrouping.Added -> R.string.library_sort_added
    LibraryBrowseGrouping.Actor -> R.string.library_sort_actor
    LibraryBrowseGrouping.Tag -> R.string.library_sort_tag
})

private val LibraryBrowseGrouping.optionIcon: Symbol get() = when (this) {
    LibraryBrowseGrouping.None -> Symbol.ListView
    LibraryBrowseGrouping.Released -> Symbol.CalendarYear
    LibraryBrowseGrouping.Added -> Symbol.DateCreated
    LibraryBrowseGrouping.Actor -> Symbol.Person
    LibraryBrowseGrouping.Tag -> Symbol.Tag
}

private val LibraryBrowseSort.optionIcon: Symbol get() = when (this) {
    LibraryBrowseSort.Added -> Symbol.DateCreated
    LibraryBrowseSort.Released -> Symbol.CalendarYear
    LibraryBrowseSort.Rating -> Symbol.Star
    LibraryBrowseSort.Title -> Symbol.FileName
    LibraryBrowseSort.Actor -> Symbol.Person
    LibraryBrowseSort.Tag -> Symbol.Tag
}
