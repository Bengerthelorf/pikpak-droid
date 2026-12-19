package com.snaix.pikpak.workspace

import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.library.LibraryBrowsePage
import com.snaix.pikpak.library.LibraryBrowseSort
import com.snaix.pikpak.library.LibraryCategory
import com.snaix.pikpak.library.LibraryNsfwFilter
import org.json.JSONArray
import org.json.JSONObject

/** Small, account-bound navigation state. Artwork, metadata and file listings stay in the library store. */
internal data class LibraryRouteState(
    val restoreId: String,
    val children: List<Child>,
    val season: Int?,
    val sort: LibraryBrowseSort,
    val descending: Boolean,
) {
    data class Child(val file: String?, val browse: LibraryBrowsePage?, val filter: LibraryNsfwFilter)

    fun applyTo(root: WorkspaceLocation): WorkspaceLocation = children.fold(root) { parent, child ->
        parent.copy(parent = parent, libraryFileId = child.file,
            libraryBrowse = if (child.file == null) child.browse else parent.libraryBrowse).apply {
                facets = child.filter
            }
    }

    fun encode(): String? {
        if (children.isEmpty() || children.size > MAX_DEPTH) return null
        val steps = JSONArray()
        for (child in children) {
            val step = JSONObject()
            if (child.file != null) step.put("file", child.file)
            else when (val browse = child.browse) {
                LibraryBrowsePage.Watching -> step.put("page", "watching")
                LibraryBrowsePage.Genres -> step.put("page", "genres")
                is LibraryBrowsePage.Genre -> step.put("genre", browse.title)
                is LibraryBrowsePage.Category -> step.put("category", browse.value.name)
                null -> return null
            }
            val facets = child.filter
            if (facets.active) step.put("actor", facets.actor).put("tags", JSONArray(facets.tags)).put("all", facets.requireAll)
            steps.put(step)
        }
        return JSONObject().put("selection", restoreId).put("route", steps).put("season", season)
            .put("sort", sort.name).put("descending", descending).toString().takeIf { it.length <= MAX_CHARS }
    }

    companion object {
        private const val MAX_DEPTH = 32
        private const val MAX_CHARS = 32 * 1024

        fun capture(model: CloudModel, route: WorkspaceLocation, restoreId: String): LibraryRouteState {
            val nodes = generateSequence(route) { it.parent }.takeWhile { it.page == Page.Library &&
                (it.libraryFileId != null || it.libraryBrowse != null) }.map { node ->
                val facets = if (node === model.location) model.libraryNsfwFilter else node.facets
                Child(node.libraryFileId, node.libraryBrowse.takeIf { node.libraryFileId == null }, facets)
            }.toList().asReversed()
            return LibraryRouteState(restoreId, nodes, model.librarySeason.takeIf { route === model.location },
                model.libraryBrowseSort, model.libraryBrowseDescending)
        }

        fun decode(value: String?, restoreId: String, detail: Boolean): LibraryRouteState? = runCatching {
            require(value != null && value.length <= MAX_CHARS)
            val json = JSONObject(value)
            require(json.getString("selection") == restoreId)
            val steps = json.getJSONArray("route")
            require(steps.length() in 1..MAX_DEPTH)
            val nodes = List(steps.length()) { index ->
                val step = steps.getJSONObject(index)
                val file = step.stringOrNull("file")?.also { require(it.isNotBlank() && it.length <= 512) }
                val browse = when {
                    file != null -> null
                    step.has("category") -> LibraryBrowsePage.Category(LibraryCategory.valueOf(step.getString("category")))
                    step.has("genre") -> LibraryBrowsePage.Genre(step.getString("genre").also { require(it.isNotBlank()) })
                    step.optString("page") == "watching" -> LibraryBrowsePage.Watching
                    step.optString("page") == "genres" -> LibraryBrowsePage.Genres
                    else -> error("Unknown library page")
                }
                val tags = step.optJSONArray("tags") ?: JSONArray()
                Child(file, browse, LibraryNsfwFilter(step.stringOrNull("actor"),
                    List(tags.length()) { tags.getString(it) }.toSet(), step.optBoolean("all")))
            }
            require((nodes.last().file != null) == detail)
            LibraryRouteState(restoreId, nodes, if (json.isNull("season")) null else json.getInt("season"),
                LibraryBrowseSort.valueOf(json.getString("sort")), json.getBoolean("descending"))
        }.getOrNull()
    }
}
