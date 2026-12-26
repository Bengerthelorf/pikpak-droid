package com.snaix.pikpak.workspace

import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.cloud.ShareInput
import com.snaix.pikpak.drive.DriveSearch
import com.snaix.pikpak.library.LibraryBrowsePage
import com.snaix.pikpak.player.WatchHistory
import com.snaix.pikpak.settings.appString
import com.snaix.pikpak.ui.Symbol

internal enum class Page(val titleRes: Int, val icon: Symbol) {
    Files(R.string.drawer_files, Symbol.Folder), Tasks(R.string.drawer_tasks, Symbol.Download),
    Shares(R.string.drawer_shares, Symbol.Share), Account(R.string.drawer_account, Symbol.Person),
    Favorites(R.string.drawer_favorites, Symbol.Star), Trash(R.string.drawer_trash, Symbol.Trash),
    Recent(R.string.drawer_recent, Symbol.Clock), WatchHistory(R.string.watch_history, Symbol.Play),
    Library(R.string.library_title, Symbol.Movie),
    SharedFiles(R.string.shared_contents, Symbol.Folder);

    val isDrawerDestination: Boolean get() = this != SharedFiles
}

internal data class ShareBrowser(val id: String, val token: String, val input: ShareInput? = null)

internal data class WorkspaceLocation(
    val page: Page,
    val folder: Folder? = null,
    val share: ShareBrowser? = null,
    val parent: WorkspaceLocation? = null,
    val search: DriveSearch? = null,
    val returnTo: WorkspaceLocation? = null,
    val workspaceTabId: String? = null,
    val libraryFileId: String? = null,
    val libraryBrowse: LibraryBrowsePage? = null,
) {
    // Each window owns its selection so nested searches can return to the previous filters.
    var facets = com.snaix.pikpak.library.LibraryNsfwFilter()

    // The app bar belongs to the browsing session. A folder only owns its list anchor.
    // Search and a different tab still restore their own independent toolbar state.
    fun sharesDriveToolbar(previous: WorkspaceLocation?): Boolean =
        page == Page.Files && previous?.page == Page.Files &&
            search == null && previous.search == null && workspaceTabId == previous.workspaceTabId

    val drivePath: List<WorkspaceLocation> get() {
        val path = generateSequence(this) { it.parent }.toList().asReversed()
        return path.takeIf { it.all { node -> node.page == Page.Files && node.search == null } }.orEmpty()
    }
    val title: String get() = folder?.name ?: libraryBrowse?.title?.takeIf { libraryFileId == null } ?: appString(when {
        search != null -> R.string.search_drive_title
        libraryFileId != null -> R.string.library_work_details
        page == Page.Account -> R.string.my_account
        else -> page.titleRes
    })
    val showsUp: Boolean get() = folder != null || search != null || libraryFileId != null || libraryBrowse != null || !page.isDrawerDestination
    val drawerDestination: Page get() = when {
        page == Page.SharedFiles -> Page.Shares
        folder != null -> parent?.drawerDestination ?: Page.Files
        else -> page
    }
}

internal class FileReveal(val id: String)
