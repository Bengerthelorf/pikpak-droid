package com.snaix.pikpak.library.ui

import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.objects
import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.library.*
import com.snaix.pikpak.library.cache.LibraryDatabase
import com.snaix.pikpak.library.tmdb.TmdbArt
import com.snaix.pikpak.library.tmdb.TmdbPoster
import com.snaix.pikpak.workspace.CloudModel
import com.snaix.pikpak.workspace.WorkspaceRow
import org.json.JSONArray
import org.json.JSONObject

/** Bounded first page, read before hydrating the account. Only retain public poster references.
 * Never serialize callback objects, cloud thumbnail URLs, credentials, or private artwork.
 */
internal class LibraryHomePage(val owner: String, private val shelves: JSONArray) {
    fun rows(model: CloudModel): List<WorkspaceRow> = shelves.objects().map { row ->
        val section = row.getString("section")
        val route = when (section) {
            "genres" -> LibraryBrowsePage.Genres
            "watching" -> LibraryBrowsePage.Watching
            else -> LibraryBrowsePage.Category(LibraryCategory.valueOf(section.removePrefix("category:")))
        }
        fun poster(path: String, type: TmdbArt = TmdbArt.Poster) = TmdbPoster(owner, path, model.tmdbClient, type)
        val cards = row.getJSONArray("cards").objects().map { card ->
            val title = card.getString("title")
            val detail = card.getString("detail")
            val genre = card.optJSONArray("posters")?.let { paths ->
                LibraryGenreCard(title, detail, List(paths.length()) { poster(paths.getString(it)) })
            }
            LibraryEpisodeCard(card.getString("id"), title, detail,
                card.stringOrNull("poster")?.let { poster(it, TmdbArt.valueOf(card.getString("type"))) },
                null, if (card.has("progress")) card.getInt("progress") else null,
                card.stringOrNull("label"), card.stringOrNull("accessibility"), genre = genre)
        }
        val title = row.getString("title")
        WorkspaceRow(title, libraryShelf = LibraryEpisodeShelf(
            key = "$owner:$section", cards = cards, title = title,
            layout = LibraryShelfLayout.valueOf(row.getString("layout")), allLabel = R.string.library_browse_all,
            open = { id ->
                if (section == "genres") model.openLibraryBrowse(LibraryBrowsePage.Genre(id))
                else model.openHomeWork(owner, id)
            },
            all = { model.openLibraryBrowse(route) },
        ))
    }

    companion object {
        private const val PAGE_FORMAT = 4

        fun read(db: LibraryDatabase, owner: String, locale: String): LibraryHomePage? {
            val row = db.records(owner, "home") { emptyList() }.get("page", "first") ?: return null
            if (row.optInt("version") != PAGE_FORMAT || row.optString("locale") != locale) return null
            return LibraryHomePage(owner, row.getJSONArray("shelves"))
        }

        // A first-page tap can race full hydration. Read only this work and its actual versions.
        fun work(db: LibraryDatabase, owner: String, file: String, bindings: Map<String, ScreenBinding>): LibraryWork? {
            val home = db.records(owner, "home") { emptyList() }
            val id = home.get("alias", file)?.getString("id") ?: return null
            val refs = home.get("versions", id)?.getJSONArray("keys") ?: return null
            val keys = List(refs.length()) { refs.getString(it) }
            val files = db.records(owner, "library") { error("Missing library") }.texts("video", keys)
                .values.map { JSONArray(it).libraryFile() }.associateBy(CloudFile::id)
            val row = db.records(owner, "groups") { emptyList() }.get("work", id) ?: return null
            return db.grouping.decode(row, files, bindings).takeIf { work -> work.media.any { it.file.id == file } }
        }

        fun save(db: LibraryDatabase, data: LibraryPresentation, locale: String, shelves: List<LibraryEpisodeShelf>) {
            val page = JSONArray()
            val aliases = linkedMapOf<String, String>()
            val versions = linkedMapOf<String, LibraryWork>()
            for (shelf in shelves) {
                val section = shelf.key.removePrefix(data.owner + ":")
                if (section == "category:Nsfw" || section == "category:Unclassified") continue
                val cards = JSONArray()
                for (card in shelf.cards.take(12)) {
                    if (card.genre == null) {
                        val work = data.workContaining(card.id) ?: continue
                        if (data.isNsfw(work) || data.tmdbIdentity(work) == null) continue
                        val id = work.media.first().file.id
                        aliases[card.id] = id
                        versions[id] = work
                    }
                    cards.put(JSONObject().put("id", card.id).put("title", card.title).put("detail", card.detail)
                        .put("poster", card.still?.path).put("type", card.still?.type?.name)
                        .put("progress", card.progress).put("label", card.progressLabel)
                        .put("accessibility", card.accessibilityLabel)
                        .put("posters", card.genre?.let { JSONArray(it.posters.map(TmdbPoster::path)) }))
                }
                if (cards.length() > 0) page.put(JSONObject().put("section", section).put("title", shelf.title)
                    .put("layout", shelf.layout.name).put("cards", cards))
            }
            val rows = db.records(data.owner, "home") { emptyList() }
            val body = JSONObject().put("version", PAGE_FORMAT).put("locale", locale).put("shelves", page)
            if (rows.get("page", "first")?.toString() == body.toString()) return
            val keys = versions.mapValues { (_, work) ->
                JSONArray(work.media.map { digestKey(it.file.libraryRecord().toString()) })
            }
            rows.edit {
                if (db.contentRevision.get() != data.contentRevision) return@edit
                deleteSection("alias")
                deleteSection("versions")
                aliases.forEach { (file, id) -> put("alias", file, JSONObject().put("id", id)) }
                keys.forEach { (id, values) -> put("versions", id, JSONObject().put("keys", values)) }
                if (page.length() == 0) remove("page", "first")
                else if (get("page", "first")?.toString() != body.toString()) put("page", "first", body)
            }
        }
    }
}
