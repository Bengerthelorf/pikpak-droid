package com.snaix.pikpak.drive

import android.content.Context
import android.util.AtomicFile
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.cloud.objects
import com.snaix.pikpak.drive.preview.digestKey
import java.io.File
import java.io.FileNotFoundException
import org.json.JSONArray
import org.json.JSONObject

internal data class FolderRoute(val folders: List<Folder>) {
    val id: String get() = folders.lastOrNull()?.id.orEmpty()
    fun details(root: String): String = (listOf(root) + folders.map(Folder::name)).joinToString(" / ")
}

internal data class FolderShortcutsSnapshot(
    val pinned: List<FolderRoute> = emptyList(),
    val visited: List<FolderRoute> = emptyList(),
    val targets: List<FolderRoute> = emptyList(),
)

internal data class FolderTargetCursor(val after: CloudFile? = null, val snapshot: String? = null, val offset: Int = 0)
internal data class FolderTarget(val file: CloudFile, val path: FolderRoute? = null)
internal data class FolderTargetPage(
    val files: List<FolderTarget>,
    val next: FolderTargetCursor?,
    val indexed: Boolean,
    val restarted: Boolean = false,
)

/** Account-scoped destination and breadcrumb history, including paths pinned by older builds. */
internal class FolderShortcuts(private val directory: File) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "folder-shortcuts-v1"))

    fun load(owner: String): FolderShortcutsSnapshot = synchronized(lock) { read(owner) }
    fun clear(owner: String) = synchronized(lock) { file(owner).delete() }

    fun visit(owner: String, route: FolderRoute) = update(owner) { saved ->
        saved.copy(pinned = saved.pinned.map { if (it.id == route.id) route else it },
            visited = saved.visited.remember(route))
    }

    fun rememberTarget(owner: String, route: FolderRoute) = update(owner) {
        it.copy(targets = it.targets.remember(route))
    }

    fun prune(owner: String, invalid: Set<String>) = update(owner) { saved ->
        fun List<FolderRoute>.remaining() = filterNot { route -> route.folders.any { it.id in invalid } }
        saved.copy(pinned = saved.pinned.remaining(), visited = saved.visited.remaining(),
            targets = saved.targets.remaining())
    }

    private fun List<FolderRoute>.remember(route: FolderRoute) =
        (listOf(route) + filterNot { it.id == route.id }).take(HISTORY_LIMIT)

    private fun file(owner: String) = AtomicFile(File(directory, digestKey(owner) + ".json"))

    private fun read(owner: String): FolderShortcutsSnapshot {
        val raw = try {
            file(owner).readFully()
        } catch (_: FileNotFoundException) {
            return FolderShortcutsSnapshot()
        }
        val root = JSONObject(raw.decodeToString())
        check(root.getString("owner") == owner)
        fun routes(key: String) = root.getJSONArray(key).let { values ->
            List(values.length()) { index ->
                FolderRoute(values.getJSONArray(index).objects().map { Folder(it.getString("id"), it.getString("name")) })
            }
        }
        return FolderShortcutsSnapshot(routes("pinned"), routes("visited"), routes("targets"))
    }

    private fun update(owner: String, change: (FolderShortcutsSnapshot) -> FolderShortcutsSnapshot) = synchronized(lock) {
        val previous = read(owner)
        val next = change(previous)
        if (previous == next) return@synchronized
        fun encode(routes: List<FolderRoute>) = JSONArray(routes.map { route ->
            JSONArray(route.folders.map { JSONObject().put("id", it.id).put("name", it.name) })
        })
        val data = JSONObject().put("owner", owner).put("pinned", encode(next.pinned))
            .put("visited", encode(next.visited)).put("targets", encode(next.targets))
        val target = file(owner)
        val stream = target.startWrite()
        try {
            stream.write(data.toString().encodeToByteArray())
            target.finishWrite(stream)
        } catch (failure: Exception) {
            target.failWrite(stream)
            throw failure
        }
    }

    private companion object {
        const val HISTORY_LIMIT = 12
        val lock = Any()
    }
}
