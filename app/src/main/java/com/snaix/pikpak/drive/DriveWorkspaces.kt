package com.snaix.pikpak.drive

import android.content.Context
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.cloud.objects
import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.drive.preview.digestKey
import org.json.JSONArray
import org.json.JSONObject

internal data class DriveWorkspaceAnchor(val position: Int, val offset: Int, val fileId: String?)

internal data class DriveWorkspaceTab(
    val id: String,
    val route: FolderRoute,
    val presentation: DrivePresentation,
    val filter: String = "",
    val anchor: DriveWorkspaceAnchor? = null,
)

internal data class DriveWorkspaces(
    val tabs: List<DriveWorkspaceTab> = emptyList(),
    val active: String? = null,
) {
    fun activeTab() = tabs.firstOrNull { it.id == active }

    fun update(tab: DriveWorkspaceTab) = copy(tabs = tabs.map { if (it.id == tab.id) tab else it })

    companion object {
        const val LIMIT = 8
    }
}

/** Private Android preferences are flushed by the Activity's normal stop lifecycle. */
internal class DriveWorkspaceStore(context: Context) {
    private val prefs = context.getSharedPreferences("drive_workspaces_v1", Context.MODE_PRIVATE)

    fun load(owner: String): DriveWorkspaces {
        val raw = prefs.getString(digestKey(owner), null) ?: return DriveWorkspaces()
        return runCatching {
            val json = JSONObject(raw)
            val tabs = json.getJSONArray("tabs").objects().take(DriveWorkspaces.LIMIT).map { tab ->
                val route = tab.getJSONArray("folder_path").objects().map {
                    Folder(it.getString("id"), it.getString("name"))
                }
                require(route.all { it.id.isNotBlank() && it.id != "*" } && route.distinctBy(Folder::id).size == route.size)
                val presentation = DrivePresentation(
                    view = DriveView.valueOf(tab.getString("view")),
                    grouping = DriveGrouping.valueOf(tab.getString("group")),
                    sort = FileSort.valueOf(tab.getString("sort")),
                    descending = tab.getBoolean("descending"),
                )
                val anchor = tab.optJSONObject("anchor")?.let {
                    DriveWorkspaceAnchor(it.getInt("position").coerceAtLeast(0), it.getInt("offset"), it.stringOrNull("file"))
                }
                DriveWorkspaceTab(tab.getString("id"), FolderRoute(route), presentation, tab.optString("filter"), anchor)
            }.distinctBy(DriveWorkspaceTab::id)
            val active = json.optString("active").takeIf { id -> tabs.any { it.id == id } } ?: tabs.firstOrNull()?.id
            DriveWorkspaces(tabs, active)
        }.getOrDefault(DriveWorkspaces())
    }

    fun save(owner: String, value: DriveWorkspaces) {
        if (value.tabs.isEmpty()) {
            clear(owner)
            return
        }
        val tabs = value.tabs.map { tab ->
            val path = JSONArray(tab.route.folders.map { JSONObject().put("id", it.id).put("name", it.name) })
            val anchor = tab.anchor?.let {
                JSONObject().put("position", it.position).put("offset", it.offset).put("file", it.fileId)
            }
            JSONObject().put("id", tab.id).put("folder_path", path)
                .put("filter", tab.filter).put("anchor", anchor)
                .put("view", tab.presentation.view.name).put("group", tab.presentation.grouping.name)
                .put("sort", tab.presentation.sort.name).put("descending", tab.presentation.descending)
        }
        prefs.edit().putString(digestKey(owner), JSONObject().put("active", value.active).put("tabs", JSONArray(tabs)).toString())
            .apply()
    }

    fun clear(owner: String) {
        prefs.edit().remove(digestKey(owner)).apply()
    }
}
