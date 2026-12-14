package com.snaix.pikpak.drive.preview

import android.content.Context
import com.snaix.pikpak.DroidApplication
import com.snaix.pikpak.cloud.CloudApi
import com.snaix.pikpak.cloud.CloudError
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.drive.DriveDirectoryQueue
import com.snaix.pikpak.drive.DriveListingCache
import com.snaix.pikpak.drive.DrivePresentation
import com.snaix.pikpak.drive.DriveSearchCache
import com.snaix.pikpak.drive.DriveSearchFilters
import com.snaix.pikpak.drive.DriveWorkspaceStore
import com.snaix.pikpak.drive.FolderShortcuts
import com.snaix.pikpak.drive.readIndexedMatches
import com.snaix.pikpak.library.MediaLibraryStore

/** Pre-portability preference keys were SHA-256(owner, folder). Only an exact match identifies a folder. */
internal fun recoverableCoverFolders(context: Context, owner: String, legacyKeys: Set<String>): Set<String> {
    val found = mutableSetOf<String>()
    val pending = DriveDirectoryQueue()
    fun consider(id: String) {
        if (id.isNotBlank() && digestKey(owner, id) in legacyKeys) found.add(id)
    }
    fun seed(id: String) {
        consider(id)
        if (id.isNotBlank()) pending.enqueue(id)
    }
    val library = MediaLibraryStore(context).read(owner)
    library.annotations.keys.forEach(::consider)
    for (source in library.sources) {
        seed(source.folder.id)
        source.folderParents.keys.forEach(::consider)
        source.folderParents.values.forEach(::consider)
        source.otherParents.values.forEach(::consider)
        source.excludedFolderIds.forEach(::consider)
        source.files?.forEach { it.parentId?.let(::consider) }
    }
    val shortcuts = FolderShortcuts(context).load(owner)
    (shortcuts.pinned + shortcuts.visited + shortcuts.targets).forEach { route -> route.folders.forEach { seed(it.id) } }
    DriveWorkspaceStore(context).load(owner).tabs.forEach { tab -> tab.route.folders.forEach { seed(it.id) } }

    val listings = DriveListingCache(context)
    listings.visitCachedFolderIds(owner, "", favorites = true, visit = ::seed)
    while (found.size < legacyKeys.size) {
        val parent = pending.takeNext() ?: break
        listings.visitCachedFolderIds(owner, parent, visit = ::seed)
    }
    if (found.size < legacyKeys.size) {
        DriveSearchCache(context).visitRows(owner, {}) { row ->
            if (row.optString("kind").endsWith("folder", ignoreCase = true)) consider(row.getString("id"))
        }
    }
    // Recent versions can hold the only full drive index in the account-bound native cache.
    val accounts = (context.applicationContext as? DroidApplication)?.accounts ?: return found
    val session = accounts.current.value?.takeIf { it.account.dataScope == owner } ?: return found
    val api = CloudApi(context, accounts).boundTo(session)
    try {
        if (found.size < legacyKeys.size && api.supportsFilteredDriveSearch) {
            var after: CloudFile? = null
            var snapshot: String? = null
            do {
                val page = api.readIndexedMatches("", DrivePresentation(), after, folderStats = false,
                    filters = DriveSearchFilters(directoriesOnly = true), snapshot = snapshot) ?: break
                if (page.snapshotChanged) break
                page.matches.files.forEach { consider(it.id) }
                snapshot = page.snapshot
                val next = page.matches.files.lastOrNull()
                if (!page.matches.hasNext || next == null || next.id == after?.id || snapshot == null) break
                after = next
            } while (found.size < legacyKeys.size)
        }
    } catch (error: CloudError) {
        if (error.code in setOf("auth", "owner_changed", "cancelled")) throw error
        // Missing indexes are normal. A later visit can still recover a matching legacy key.
    }
    return found
}
