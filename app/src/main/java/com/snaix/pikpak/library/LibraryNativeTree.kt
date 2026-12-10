package com.snaix.pikpak.library

import com.snaix.pikpak.cloud.*
import com.snaix.pikpak.drive.DriveListingCache
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** A cursor belongs to the exact committed source snapshot. Never apply part of a paged delta. */
internal suspend fun Gateway.nativeLibraryTree(owner: String, source: LibrarySource,
    listings: DriveListingCache): LibraryTreeResult? {
    if (!supportsMediaIndex) return null
    val root = source.folder.id
    val version = (call("drive_media_index_version") as? JSONObject)?.stringOrNull("revision") ?: return null
    val prior = source.indexRevision.takeIf { source.files != null && (source.excludedFolderIds.isEmpty() || it == version) }
    val parents = linkedMapOf<String,String>()
    val videos = linkedMapOf<String,CloudFile>()
    val other = linkedMapOf<String,String>()
    suspend fun load(from: String?): Boolean {
        parents.clear()
        videos.clear()
        other.clear()
        if (from != null) {
            parents.putAll(source.folderParents)
            source.files.orEmpty().associateByTo(videos,CloudFile::id)
            other.putAll(source.otherParents)
            if (from == version) return true
        }
        var after: String? = null
        val cursors = hashSetOf<String>()
        do {
            currentCoroutineContext().ensureActive()
            val args = arrayOf("folder_id" to root,"revision" to version,"after" to after,"limit" to 500)
            val page = (if (from == null) call("drive_media_index_snapshot",*args)
                else call("drive_media_index_delta",*args,"from_revision" to from)) as? JSONObject ?: return false
            if (page.optString("state") != "ready" || page.stringOrNull("revision") != version) return false
            fun remove(id: String) { parents.remove(id); videos.remove(id); other.remove(id) }
            if (from != null) page.getJSONArray("removed_ids").let { ids ->
                repeat(ids.length()) { remove(ids.getString(it)) }
            }
            val entries = page.getJSONArray("entries")
            repeat(entries.length()) { index ->
                val row = CloudFile.from(entries.getJSONObject(index))
                val parent = row.parentId ?: return false
                if (row.id.isBlank() || row.id == root || row.name.isBlank()) return false
                remove(row.id)
                when {
                    row.folder -> parents[row.id] = parent
                    row.category == FileCategory.Video -> videos[row.id] = row
                    else -> other[row.id] = parent
                }
            }
            after = page.stringOrNull("next_after")
            if (after != null && !cursors.add(after)) return false
        } while (after != null)
        return true
    }
    if (!load(prior) && (prior == null || !load(null))) return null
    val children = parents.keys.groupBy { parents.getValue(it) }
    val byParent = videos.values.groupBy(CloudFile::parentId)
    val visible = linkedSetOf<String>()
    val pending = ArrayDeque<String>()
    pending.add(root)
    while (pending.isNotEmpty()) {
        currentCoroutineContext().ensureActive()
        val parent = pending.removeFirst()
        if (parent in source.excludedFolderIds) continue
        if (!visible.add(parent)) return null
        pending.addAll(children[parent].orEmpty())
        // A visit may be newer than Core. Fall back to the overlay-aware local walker if it differs.
        val saved = listings.readAfterIndex(owner,parent)
        if (saved != null) {
            val indexed = cachedDriveListing(parent) ?: return null
            if (!listings.retireEquivalent(owner,parent,indexed)) return null
        }
        listings.retireOlder(owner,parent)
        listings.trackIndexedFolder(owner,parent,children[parent].orEmpty(),byParent[parent].orEmpty())
    }
    if (source.excludedFolderIds.isEmpty() && (visible.size != parents.size + 1 ||
        videos.values.any { it.parentId !in visible } || other.values.any { it !in visible })) return null
    val files = videos.values.filter { it.parentId in visible }
    val remaining = other.filterValues { it in visible }
    val snapshot = LibrarySnapshot(source.folder,files,parents.filterKeys { it in visible },
        version,remaining)
    return LibraryTreeResult(snapshot,files.size + remaining.size,0,false)
}
