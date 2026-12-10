package com.snaix.pikpak.drive

import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.*
import com.snaix.pikpak.settings.appString
import com.snaix.pikpak.ui.Symbol
import com.snaix.pikpak.workspace.CloudModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

internal enum class DriveSpaceView(val wire: String, @StringRes val title: Int) {
    Tree("tree", R.string.space_tree),
    Largest("largest", R.string.space_largest),
    EmptyFolders("empty_folders", R.string.space_empty_folders),
}

internal enum class DriveSpaceCoverage { Complete, Partial, Unknown }

internal data class DriveSpaceRow(
    val id: String, val parent: String, val name: String, val folder: Boolean, val bytes: ULong, val empty: Boolean,
)

internal data class DriveSpacePage(
    val coverage: DriveSpaceCoverage = DriveSpaceCoverage.Unknown,
    val bytes: ULong? = null,
    val empty: Boolean? = null,
    val snapshot: String? = null,
    val next: Int? = null,
    val rows: List<DriveSpaceRow> = emptyList(),
    val restarted: Boolean = false,
)

internal fun Gateway.readDriveSpace(parent: String, view: DriveSpaceView, snapshot: String?, offset: Int): DriveSpacePage {
    if (!supportsDriveSpace) {
        val stats = (call("folder_stats_cached", "ids" to listOf(parent)) as? JSONObject)
            ?.optJSONObject(parent)?.let(FolderStats.Complete::from)
        return if (stats == null) DriveSpacePage()
        else DriveSpacePage(DriveSpaceCoverage.Partial, stats.bytes, stats.isEmpty)
    }
    fun fetch(expected: String?, start: Int) = call("drive_space", "parent" to parent, "view" to view.wire,
        "limit" to 40, "snapshot" to expected, "offset" to start) as JSONObject
    val first = fetch(snapshot, offset)
    val changed = first.optBoolean("snapshot_changed")
    val data = if (changed) fetch(null, 0) else first
    val coverage = DriveSpaceCoverage.entries.first { it.name.equals(data.getString("coverage"), ignoreCase = true) }
    val bytes = data.stringOrNull("bytes")?.toULong()
    val empty = if (data.isNull("empty")) null else data.getBoolean("empty")
    if (coverage != DriveSpaceCoverage.Complete) return DriveSpacePage(coverage, bytes, empty)
    val version = data.getString("snapshot")
    val next = if (data.isNull("next")) null else data.getInt("next")
    val rows = data.getJSONArray("rows").objects().map { row ->
        DriveSpaceRow(row.getString("id"), row.getString("parent"), row.getString("name"),
            row.getBoolean("folder"), row.getString("bytes").toULong(), row.getBoolean("empty"))
    }
    return DriveSpacePage(coverage, bytes, empty, version, next, rows, changed)
}

internal class DriveSpaceActions(
    private val context: AppCompatActivity,
    private val model: CloudModel,
    private val actions: CloudActions,
) {
    fun open() = show(model.currentFolderRoute() ?: FolderRoute(emptyList()), DriveSpaceView.Tree)

    private fun show(route: FolderRoute, view: DriveSpaceView, snapshot: String? = null, offset: Int = 0) {
        val owner = model.driveActivityOwner() ?: return
        val stamp = model.accountSession()
        val origin = model.location
        fun current() = owner == model.driveActivityOwner() && stamp == model.accountSession() && origin === model.location
        context.lifecycleScope.launch {
            val page = try {
                model.readDriveSpace(route.id, view, snapshot, offset)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (current()) actions.result(appString(R.string.space_title), appString(R.string.space_unknown))
                return@launch
            }
            if (page == null || !current()) return@launch
            val root = appString(R.string.ui_cloud_drive)
            val path = route.details(root)
            val coverage = appString(when (page.coverage) {
                DriveSpaceCoverage.Complete -> R.string.space_covered
                DriveSpaceCoverage.Partial -> R.string.space_partial
                DriveSpaceCoverage.Unknown -> R.string.space_unknown
            })
            val subtotal = page.bytes?.let(::readableBytes)
            val summary = listOfNotNull(path, coverage, subtotal, if (page.empty == true) appString(R.string.ui_empty_folder) else null,
                if (page.restarted) appString(R.string.space_restarted) else null).joinToString("\n")
            actions.choices(appString(view.title), buildList {
                add(Choice(subtotal ?: appString(R.string.space_title), Symbol.FileSize, coverage) {
                    if (current()) actions.result(appString(R.string.space_title), summary)
                })
                if (route.folders.isNotEmpty()) {
                    add(Choice(route.folders.last().name, Symbol.Folder, path) {
                        if (current()) model.openSpaceLocation(route.id)
                    })
                    add(Choice(appString(R.string.space_parent), Symbol.Back) {
                        if (current()) show(FolderRoute(route.folders.dropLast(1)), DriveSpaceView.Tree, page.snapshot)
                    })
                }
                if (page.coverage == DriveSpaceCoverage.Complete) {
                    DriveSpaceView.entries.filter { it != view }.forEach { mode ->
                        add(Choice(appString(mode.title), Symbol.FileSize) {
                            if (current()) show(route, mode, page.snapshot)
                        })
                    }
                    for (row in page.rows) {
                        val icon = if (row.folder) Symbol.Folder else Symbol.FileSize
                        val detail = if (row.empty) appString(R.string.ui_empty_folder_size) else readableBytes(row.bytes)
                        add(Choice(row.name, icon, detail) {
                            if (current()) when {
                                row.folder && view == DriveSpaceView.Tree ->
                                    show(FolderRoute(route.folders + Folder(row.id, row.name)), view, page.snapshot)
                                row.folder -> model.openSpaceLocation(row.id)
                                else -> model.openSpaceLocation(row.parent, row.id)
                            }
                        })
                    }
                    if (page.rows.isEmpty() && view != DriveSpaceView.Tree) {
                        add(Choice(appString(R.string.space_no_results), Symbol.FileSize) {
                            if (current()) show(route, DriveSpaceView.Tree, page.snapshot)
                        })
                    }
                    page.next?.let { more ->
                        add(Choice(appString(R.string.space_more), Symbol.More) {
                            if (current()) show(route, view, page.snapshot, more)
                        })
                    }
                }
            })
        }
    }
}
