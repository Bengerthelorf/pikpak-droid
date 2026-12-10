package com.snaix.pikpak.library

import android.os.SystemClock
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.FileCategory
import com.snaix.pikpak.cloud.Folder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class LibraryTreeResult(
    val snapshot: LibrarySnapshot,
    val files: Int,
    val pendingFolders: Int,
    val scanning: Boolean,
) {
    val complete: Boolean get() = !scanning && pendingFolders == 0
    val totalFiles: Int? get() = files.takeIf { complete }
}

/** Discover the visible part of a source from complete, shared local directory listings. */
internal suspend fun scanLibraryFileTree(
    folder: Folder,
    excludedFolderIds: Set<String> = emptySet(),
    readCached: suspend (String) -> List<CloudFile>?,
    onUpdate: (suspend (LibraryTreeResult) -> Unit)? = null,
): LibraryTreeResult {
    val coroutine = currentCoroutineContext()
    val tree = LibraryTreeCollector(folder, excludedFolderIds)
    var missing = 0
    var lastUpdate = SystemClock.elapsedRealtime()
    while (tree.pending.isNotEmpty()) {
        coroutine.ensureActive()
        val parent = tree.pending.removeFirst()
        val rows = readCached(parent)
        if (rows == null || !tree.add(parent, rows)) missing++
        val now = SystemClock.elapsedRealtime()
        if (onUpdate != null && tree.pending.isNotEmpty() && now - lastUpdate >= 175L) {
            lastUpdate = now
            onUpdate(tree.result(missing, scanning = true))
        }
    }
    return tree.result(missing, scanning = false).also { onUpdate?.invoke(it) }
}

private class LibraryTreeCollector(private val root: Folder, private val excluded: Set<String>) {
    val pending = ArrayDeque<String>().apply { if (root.id !in excluded) addLast(root.id) }
    private val seen = mutableSetOf(root.id)
    private val folderParents = linkedMapOf<String, String>()
    private val videos = mutableListOf<CloudFile>()
    private var fileCount = 0

    suspend fun add(parent: String, children: List<CloudFile>): Boolean = withContext(Dispatchers.Default) {
        val childIds = HashSet<String>()
        for (entry in children) {
            ensureActive()
            if (entry.folder && entry.id in excluded) continue
            if (entry.id.isBlank() || entry.name.isBlank() || entry.id in seen || !childIds.add(entry.id) ||
                entry.parentId?.let { it != parent } == true) return@withContext false
        }
        seen.addAll(childIds)
        for (entry in children) {
            ensureActive()
            if (entry.folder) {
                if (entry.id !in excluded) {
                    folderParents[entry.id] = parent
                    pending.addLast(entry.id)
                }
            } else {
                fileCount++
                if (entry.category == FileCategory.Video) videos += entry.copy(parentId = parent)
            }
        }
        true
    }

    suspend fun result(missing: Int, scanning: Boolean): LibraryTreeResult = withContext(Dispatchers.Default) {
        LibraryTreeResult(LibrarySnapshot(root, videos.toList(), folderParents.toMap()), fileCount,
            pending.size + missing, scanning)
    }
}
